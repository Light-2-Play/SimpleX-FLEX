package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Metadata descriptor carried in the chat wire frame.
 * For FLEX Q1 (FXQ1) files, innerKeyB64 / outerKeyB64 / saltB64 are ALWAYS empty —
 * all encryption keys live exclusively inside the file's embedded 2-Tier PQE + Double Ratchet envelope.
 */
@Serializable
data class AirMailFileDescriptor(
  val fileId: String,
  val blobName: String,
  val originalFileName: String,
  val mimeType: String,
  val kind: String, // IMAGE | VIDEO | VOICE | FILE
  val plainSizeBytes: Long,
  val encryptedSizeBytes: Long,
  val chunkSize: Int,
  val chunkCount: Int,
  val durationSec: Int = 0,
  val previewBase64: String? = null,
  val sha256B64: String,
  val innerKeyB64: String = "",
  val outerKeyB64: String = "",
  val saltB64: String = "",
  val encryptionScheme: String = SCHEME_LEGACY_AEAD
) {
  companion object {
    const val SCHEME_LEGACY_AEAD = "LEGACY-AEAD"
    const val SCHEME_FLEX_Q1_PQE_DR = "FLEX-Q1-PQE-DR"
  }
}

/**
 * Sealed strictly inside the embedded AirMailOuterEnvelope (2-Tier PQE + Double Ratchet).
 */
@Serializable
private data class AirMailFlexQ1FileHeader(
  val v: Int = 1,
  val fileId: String,
  val originalFileName: String,
  val mimeType: String,
  val kind: String,
  val plainSizeBytes: Long,
  val chunkSize: Int,
  val chunkCount: Int,
  val sha256B64: String,
  val innerRootKeyB64: String,
  val outerRootKeyB64: String,
  val fileSaltB64: String
)

object AirMailFileCrypto {
  // Streaming FLEX Q1 container magic: embedded 2-Tier PQE + Double Ratchet envelope + bound 2-Tier AEAD blocks
  val FLEX_Q1_MAGIC = byteArrayOf('F'.code.toByte(), 'X'.code.toByte(), 'Q'.code.toByte(), '1'.code.toByte())
  private const val FLEX_Q1_FORMAT_VERSION: Byte = 0x01
  private const val MAX_ENVELOPE_BYTES = 512 * 1024

  // Legacy AMF\x02 format kept read-only for backward compatibility with older chat history
  private val LEGACY_MAGIC = byteArrayOf('A'.code.toByte(), 'M'.code.toByte(), 'F'.code.toByte(), 0x02)

  const val DEFAULT_CHUNK_SIZE = 64 * 1024 // 64 KB streaming crypto blocks
  const val MAX_SINGLE_MAIL_FILE_BYTES = AirMailChunker.MAX_CHUNKED_FILE_BYTES // 128 MiB for IMAP chunks

  private val headerJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun isFlexQ1Container(file: File): Boolean {
    if (!file.exists() || !file.isFile || file.length() < 16L) return false
    val magic = ByteArray(4)
    return runCatching {
      file.inputStream().use { inp -> inp.read(magic) == 4 && magic.contentEquals(FLEX_Q1_MAGIC) }
    }.getOrDefault(false)
  }

  /**
   * Encrypts [sourceFile] into a self-contained FLEX Q1 (FXQ1) container:
   *   1. Seals file root keys & integrity hash using the real 2-Tier PQE + Double Ratchet engine ([sealFlexQ1Envelope]).
   *   2. Binds SHA-256(envelopeBytes) into every 64 KB block's HKDF key derivation and AEAD AAD
   *      (Inner: AES-256-GCM, Outer: ChaCha20-Poly1305).
   *   3. Returns a key-less [AirMailFileDescriptor] for UI/preview only.
   */
  suspend fun encryptFileFlexQ1(
    sourceFile: File,
    encryptedDestFile: File,
    originalFileName: String,
    mimeType: String,
    kind: String,
    durationSec: Int = 0,
    previewBase64: String? = null,
    maxFileSizeBytes: Long = MAX_SINGLE_MAIL_FILE_BYTES,
    sealFlexQ1Envelope: suspend (headerPlaintext: ByteArray) -> AirMailOuterEnvelope
  ): AirMailFileDescriptor {
    require(sourceFile.exists() && sourceFile.isFile) { "Source file does not exist: ${sourceFile.absolutePath}" }
    val plainSize = sourceFile.length()
    require(plainSize in 1L..maxFileSizeBytes) {
      "File size ($plainSize bytes) exceeds max limit ($maxFileSizeBytes bytes)"
    }

    // Pass 1 (streaming, no RAM spike): compute plaintext SHA-256 before stepping the PQE+DR ratchet
    val plainShaBytes = computeFileSha256(sourceFile)
    val plainShaB64 = AirMailPrimitives.b64Encode(plainShaBytes)

    val fileId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))
    val blobName = "fxq1_${fileId.replace(Regex("[^a-zA-Z0-9]"), "").take(10).lowercase()}.bin"
    val innerRootKey = AirMailPrimitives.randomBytes(32)
    val outerRootKey = AirMailPrimitives.randomBytes(32)
    val fileSalt = AirMailPrimitives.randomBytes(32)
    val chunkCount = ((plainSize + DEFAULT_CHUNK_SIZE - 1) / DEFAULT_CHUNK_SIZE).toInt()

    val header = AirMailFlexQ1FileHeader(
      v = 1,
      fileId = fileId,
      originalFileName = originalFileName,
      mimeType = mimeType,
      kind = kind,
      plainSizeBytes = plainSize,
      chunkSize = DEFAULT_CHUNK_SIZE,
      chunkCount = chunkCount,
      sha256B64 = plainShaB64,
      innerRootKeyB64 = AirMailPrimitives.b64Encode(innerRootKey),
      outerRootKeyB64 = AirMailPrimitives.b64Encode(outerRootKey),
      fileSaltB64 = AirMailPrimitives.b64Encode(fileSalt)
    )
    val headerPlainBytes = headerJson.encodeToString(AirMailFlexQ1FileHeader.serializer(), header)
      .toByteArray(Charsets.UTF_8)

    // Step the actual 2-Tier PQE + Double Ratchet session (AirMailCryptoEngine.encryptMessage)
    val outerEnvelope = sealFlexQ1Envelope(headerPlainBytes)
    val envelopeBytes = headerJson.encodeToString(AirMailOuterEnvelope.serializer(), outerEnvelope)
      .toByteArray(Charsets.UTF_8)
    require(envelopeBytes.size in 16..MAX_ENVELOPE_BYTES) {
      "Unexpected FLEX Q1 envelope size: ${envelopeBytes.size}"
    }
    val envelopeHash = AirMailPrimitives.sha256(envelopeBytes)
    val boundSalt = fileSalt + envelopeHash

    encryptedDestFile.parentFile?.mkdirs()
    val tmpOut = File(encryptedDestFile.parentFile, "${encryptedDestFile.name}.tmp")

    try {
      BufferedInputStream(sourceFile.inputStream(), DEFAULT_CHUNK_SIZE).use { input ->
        DataOutputStream(BufferedOutputStream(tmpOut.outputStream(), DEFAULT_CHUNK_SIZE)).use { out ->
          out.write(FLEX_Q1_MAGIC)
          out.writeByte(FLEX_Q1_FORMAT_VERSION.toInt())
          out.writeInt(envelopeBytes.size)
          out.write(envelopeBytes)
          out.writeInt(chunkCount)

          val buf = ByteArray(DEFAULT_CHUNK_SIZE)
          var chunkIdx = 0
          var remaining = plainSize

          while (remaining > 0L) {
            val toRead = minOf(remaining, DEFAULT_CHUNK_SIZE.toLong()).toInt()
            var readTotal = 0
            while (readTotal < toRead) {
              val r = input.read(buf, readTotal, toRead - readTotal)
              if (r <= 0) break
              readTotal += r
            }
            if (readTotal <= 0) break

            val plainChunk = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
            remaining -= readTotal
            val isFinal = remaining == 0L

            val (innerKey, innerNonce) = deriveChunkKeyNonce(innerRootKey, boundSalt, "FLEX-Q1-FILE-L1", fileId, chunkIdx)
            val innerAad = buildBoundChunkAad("FXQ1-L1", fileId, envelopeHash, chunkIdx, isFinal)
            val tier1Ct = AirMailPrimitives.aesGcmEncrypt(innerKey, innerNonce, plainChunk, innerAad)

            val (outerKey, outerNonce) = deriveChunkKeyNonce(outerRootKey, boundSalt, "FLEX-Q1-FILE-L2", fileId, chunkIdx)
            val outerAad = buildBoundChunkAad("FXQ1-L2", fileId, envelopeHash, chunkIdx, isFinal)
            val tier2Ct = AirMailPrimitives.chachaEncrypt(outerKey, outerNonce, tier1Ct, outerAad)

            out.writeInt(tier2Ct.size)
            out.write(tier2Ct)
            chunkIdx++
          }

          check(chunkIdx == chunkCount) { "Chunk count mismatch during FLEX Q1 file encryption" }
        }
      }

      if (encryptedDestFile.exists()) encryptedDestFile.delete()
      if (!tmpOut.renameTo(encryptedDestFile)) {
        tmpOut.copyTo(encryptedDestFile, overwrite = true)
        tmpOut.delete()
      }

      // Return key-less descriptor (zero secret keys carried outside the FXQ1 file container)
      return AirMailFileDescriptor(
        fileId = fileId,
        blobName = blobName,
        originalFileName = originalFileName,
        mimeType = mimeType,
        kind = kind,
        plainSizeBytes = plainSize,
        encryptedSizeBytes = encryptedDestFile.length(),
        chunkSize = DEFAULT_CHUNK_SIZE,
        chunkCount = chunkCount,
        durationSec = durationSec,
        previewBase64 = previewBase64,
        sha256B64 = plainShaB64,
        innerKeyB64 = "",
        outerKeyB64 = "",
        saltB64 = "",
        encryptionScheme = AirMailFileDescriptor.SCHEME_FLEX_Q1_PQE_DR
      )
    } catch (t: Throwable) {
      runCatching { tmpOut.delete() }
      throw t
    }
  }

  /**
   * Decrypts a FLEX Q1 (FXQ1) file container using the real 2-Tier PQE + Double Ratchet engine
   * ([unsealFlexQ1Envelope]), verifies envelope binding on every block, and checks full SHA-256.
   * Automatically falls back to legacy AMF\x02 if reading an old message from history.
   */
  suspend fun decryptFileFlexQ1(
    encryptedFile: File,
    descriptor: AirMailFileDescriptor,
    plainDestFile: File,
    unsealFlexQ1Envelope: suspend (envelope: AirMailOuterEnvelope) -> ByteArray
  ): Boolean {
    if (!encryptedFile.exists() || encryptedFile.length() < 16L) return false

    if (!isFlexQ1Container(encryptedFile)) {
      return decryptLegacyFile(encryptedFile, descriptor, plainDestFile)
    }

    plainDestFile.parentFile?.mkdirs()
    val tmpPlain = File(plainDestFile.parentFile, "${plainDestFile.name}.tmp")
    val sha256 = MessageDigest.getInstance("SHA-256")

    return try {
      DataInputStream(BufferedInputStream(encryptedFile.inputStream(), DEFAULT_CHUNK_SIZE)).use { inp ->
        val magic = ByteArray(4)
        inp.readFully(magic)
        check(magic.contentEquals(FLEX_Q1_MAGIC)) { "Invalid FXQ1 magic" }
        val version = inp.readByte()
        check(version == FLEX_Q1_FORMAT_VERSION) { "Unsupported FXQ1 version: $version" }

        val envLen = inp.readInt()
        check(envLen in 16..MAX_ENVELOPE_BYTES) { "Invalid FXQ1 envelope length: $envLen" }
        val envelopeBytes = ByteArray(envLen)
        inp.readFully(envelopeBytes)

        val outerEnvelope = headerJson.decodeFromString(
          AirMailOuterEnvelope.serializer(),
          String(envelopeBytes, Charsets.UTF_8)
        )
        // Decrypt embedded 2-Tier PQE + Double Ratchet envelope
        val headerPlainBytes = unsealFlexQ1Envelope(outerEnvelope)
        val header = headerJson.decodeFromString(
          AirMailFlexQ1FileHeader.serializer(),
          String(headerPlainBytes, Charsets.UTF_8)
        )

        val innerRootKey = AirMailPrimitives.b64Decode(header.innerRootKeyB64)
        val outerRootKey = AirMailPrimitives.b64Decode(header.outerRootKeyB64)
        val fileSalt = AirMailPrimitives.b64Decode(header.fileSaltB64)
        val expectedSha = AirMailPrimitives.b64Decode(header.sha256B64)
        val envelopeHash = AirMailPrimitives.sha256(envelopeBytes)
        val boundSalt = fileSalt + envelopeHash

        val chunkCount = inp.readInt()
        check(chunkCount == header.chunkCount && chunkCount in 1..16384) {
          "FXQ1 chunk count mismatch ($chunkCount != ${header.chunkCount})"
        }

        BufferedOutputStream(tmpPlain.outputStream(), DEFAULT_CHUNK_SIZE).use { out ->
          for (chunkIdx in 0 until chunkCount) {
            val isFinal = chunkIdx == chunkCount - 1
            val ctLen = inp.readInt()
            check(ctLen in 32..(header.chunkSize + 128)) { "Invalid FXQ1 block size: $ctLen" }
            val tier2Ct = ByteArray(ctLen)
            inp.readFully(tier2Ct)

            val (outerKey, outerNonce) = deriveChunkKeyNonce(outerRootKey, boundSalt, "FLEX-Q1-FILE-L2", header.fileId, chunkIdx)
            val outerAad = buildBoundChunkAad("FXQ1-L2", header.fileId, envelopeHash, chunkIdx, isFinal)
            val tier1Ct = AirMailPrimitives.chachaDecrypt(outerKey, outerNonce, tier2Ct, outerAad)

            val (innerKey, innerNonce) = deriveChunkKeyNonce(innerRootKey, boundSalt, "FLEX-Q1-FILE-L1", header.fileId, chunkIdx)
            val innerAad = buildBoundChunkAad("FXQ1-L1", header.fileId, envelopeHash, chunkIdx, isFinal)
            val plainChunk = AirMailPrimitives.aesGcmDecrypt(innerKey, innerNonce, tier1Ct, innerAad)

            sha256.update(plainChunk)
            out.write(plainChunk)
          }
        }

        val actualSha = sha256.digest()
        check(MessageDigest.isEqual(actualSha, expectedSha)) { "FXQ1 decrypted SHA-256 mismatch" }
        check(tmpPlain.length() == header.plainSizeBytes) { "FXQ1 decrypted size mismatch" }
        if (descriptor.sha256B64.isNotBlank()) {
          val descSha = AirMailPrimitives.b64Decode(descriptor.sha256B64)
          check(MessageDigest.isEqual(actualSha, descSha)) { "Descriptor SHA-256 mismatch" }
        }
      }

      if (plainDestFile.exists()) plainDestFile.delete()
      if (!tmpPlain.renameTo(plainDestFile)) {
        tmpPlain.copyTo(plainDestFile, overwrite = true)
        tmpPlain.delete()
      }
      true
    } catch (_: Throwable) {
      runCatching { tmpPlain.delete() }
      false
    }
  }

  /**
   * Read-only legacy AMF\x02 decryptor for backward compatibility with older messages.
   */
  fun decryptLegacyFile(
    encryptedFile: File,
    descriptor: AirMailFileDescriptor,
    plainDestFile: File
  ): Boolean {
    if (!encryptedFile.exists() || encryptedFile.length() < 8L) return false
    if (descriptor.innerKeyB64.isBlank() || descriptor.outerKeyB64.isBlank() || descriptor.saltB64.isBlank()) {
      return false
    }
    val innerKey = AirMailPrimitives.b64Decode(descriptor.innerKeyB64)
    val outerKey = AirMailPrimitives.b64Decode(descriptor.outerKeyB64)
    val salt = AirMailPrimitives.b64Decode(descriptor.saltB64)
    val expectedSha = AirMailPrimitives.b64Decode(descriptor.sha256B64)

    plainDestFile.parentFile?.mkdirs()
    val tmpPlain = File(plainDestFile.parentFile, "${plainDestFile.name}.tmp")
    val sha256 = MessageDigest.getInstance("SHA-256")

    return try {
      DataInputStream(BufferedInputStream(encryptedFile.inputStream(), DEFAULT_CHUNK_SIZE)).use { inp ->
        val magic = ByteArray(4)
        inp.readFully(magic)
        check(magic.contentEquals(LEGACY_MAGIC)) { "Invalid legacy AirMail file header" }
        val chunkCount = inp.readInt()
        check(chunkCount == descriptor.chunkCount && chunkCount in 1..16384) {
          "Chunk count mismatch ($chunkCount != ${descriptor.chunkCount})"
        }

        BufferedOutputStream(tmpPlain.outputStream(), DEFAULT_CHUNK_SIZE).use { out ->
          for (chunkIdx in 0 until chunkCount) {
            val isFinal = chunkIdx == chunkCount - 1
            val ctLen = inp.readInt()
            check(ctLen in 32..(descriptor.chunkSize + 128)) { "Invalid block size: $ctLen" }
            val tier2Ct = ByteArray(ctLen)
            inp.readFully(tier2Ct)

            val (outerChunkKey, outerNonce) = deriveChunkKeyNonce(outerKey, salt, "AM-FILE-L2", descriptor.fileId, chunkIdx)
            val outerAad = buildLegacyChunkAad("L2", descriptor.fileId, chunkIdx, isFinal)
            val tier1Ct = AirMailPrimitives.chachaDecrypt(outerChunkKey, outerNonce, tier2Ct, outerAad)

            val (innerChunkKey, innerNonce) = deriveChunkKeyNonce(innerKey, salt, "AM-FILE-L1", descriptor.fileId, chunkIdx)
            val innerAad = buildLegacyChunkAad("L1", descriptor.fileId, chunkIdx, isFinal)
            val plainChunk = AirMailPrimitives.aesGcmDecrypt(innerChunkKey, innerNonce, tier1Ct, innerAad)

            sha256.update(plainChunk)
            out.write(plainChunk)
          }
        }
      }

      val actualSha = sha256.digest()
      check(MessageDigest.isEqual(actualSha, expectedSha)) { "Decrypted file SHA-256 integrity mismatch" }
      check(tmpPlain.length() == descriptor.plainSizeBytes) { "Decrypted file size mismatch" }

      if (plainDestFile.exists()) plainDestFile.delete()
      if (!tmpPlain.renameTo(plainDestFile)) {
        tmpPlain.copyTo(plainDestFile, overwrite = true)
        tmpPlain.delete()
      }
      true
    } catch (_: Throwable) {
      runCatching { tmpPlain.delete() }
      false
    }
  }

  private fun computeFileSha256(file: File): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    BufferedInputStream(file.inputStream(), DEFAULT_CHUNK_SIZE).use { inp ->
      val buf = ByteArray(DEFAULT_CHUNK_SIZE)
      while (true) {
        val n = inp.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    }
    return md.digest()
  }

  private fun deriveChunkKeyNonce(
    masterKey: ByteArray,
    salt: ByteArray,
    tierLabel: String,
    fileId: String,
    chunkIndex: Int
  ): Pair<ByteArray, ByteArray> {
    val info = "$tierLabel|$fileId|$chunkIndex".toByteArray(Charsets.UTF_8)
    val derived = AirMailPrimitives.hkdfSha512(masterKey, salt, info, 44)
    return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 44)
  }

  private fun buildBoundChunkAad(
    tier: String,
    fileId: String,
    envelopeHash: ByteArray,
    chunkIdx: Int,
    isFinal: Boolean
  ): ByteArray {
    val prefix = "$tier|$fileId|".toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(prefix.size + envelopeHash.size + 5)
      .put(prefix)
      .put(envelopeHash)
      .putInt(chunkIdx)
      .put(if (isFinal) 1.toByte() else 0.toByte())
      .array()
  }

  private fun buildLegacyChunkAad(tier: String, fileId: String, chunkIdx: Int, isFinal: Boolean): ByteArray {
    val prefix = "$tier|$fileId|".toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(prefix.size + 5)
      .put(prefix)
      .putInt(chunkIdx)
      .put(if (isFinal) 1.toByte() else 0.toByte())
      .array()
  }
}
