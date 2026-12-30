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
  private const val MIN_CRYPTO_CHUNK_SIZE = 4 * 1024
  private const val MAX_CRYPTO_CHUNK_SIZE = 256 * 1024
  private const val MAX_CHUNK_COUNT = 16_384
  private const val MAX_DECRYPT_FILE_BYTES = AirMailFileTransportServer.MAX_CLOUD_FILE_BYTES

  // Legacy AMF\x02 format kept read-only for backward compatibility with older chat history
  private val LEGACY_MAGIC = byteArrayOf('A'.code.toByte(), 'M'.code.toByte(), 'F'.code.toByte(), 0x02)

  const val DEFAULT_CHUNK_SIZE = 64 * 1024 // 64 KB streaming crypto blocks
  const val MAX_SINGLE_MAIL_FILE_BYTES: Long = AirMailChunker.MAX_CHUNKED_FILE_BYTES.toLong()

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
   *   3. Verifies pass-2 SHA-256 against pass-1 (guards against TOCTOU file modification) and wipes RAM secrets.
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
    require(plainSize in 1L..minOf(maxFileSizeBytes, MAX_DECRYPT_FILE_BYTES)) {
      "File size ($plainSize bytes) exceeds max limit ($maxFileSizeBytes bytes)"
    }

    // Pass 1 (streaming, no RAM spike): compute plaintext SHA-256 before stepping the PQE+DR ratchet
    val plainShaBytes = computeFileSha256(sourceFile)
    val plainShaB64 = AirMailPrimitives.b64Encode(plainShaBytes)

    val fileId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))
    val blobName = "dat_${fileId.replace(Regex("[^a-zA-Z0-9]"), "").take(12).lowercase()}.bin"
    val innerRootKey = AirMailPrimitives.randomBytes(32)
    val outerRootKey = AirMailPrimitives.randomBytes(32)
    val fileSalt = AirMailPrimitives.randomBytes(32)
    val chunkCount = ((plainSize + DEFAULT_CHUNK_SIZE - 1L) / DEFAULT_CHUNK_SIZE).toInt()
    require(chunkCount in 1..MAX_CHUNK_COUNT) { "Chunk count out of bounds ($chunkCount)" }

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

    var boundSalt: ByteArray? = null
    encryptedDestFile.parentFile?.mkdirs()
    val tmpOut = File(encryptedDestFile.parentFile, "${encryptedDestFile.name}.tmp")

    try {
      // Step the actual 2-Tier PQE + Double Ratchet session (AirMailCryptoEngine.encryptMessage)
      val outerEnvelope = sealFlexQ1Envelope(headerPlainBytes)
      val envelopeBytes = headerJson.encodeToString(AirMailOuterEnvelope.serializer(), outerEnvelope)
        .toByteArray(Charsets.UTF_8)
      require(envelopeBytes.size in 16..MAX_ENVELOPE_BYTES) {
        "Unexpected FLEX Q1 envelope size: ${envelopeBytes.size}"
      }
      val envelopeHash = AirMailPrimitives.sha256(envelopeBytes)
      boundSalt = fileSalt + envelopeHash

      val pass2Sha = MessageDigest.getInstance("SHA-256")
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

          try {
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
              pass2Sha.update(plainChunk, 0, readTotal)
              remaining -= readTotal
              val isFinal = remaining == 0L

              var innerKey: ByteArray? = null
              var innerNonce: ByteArray? = null
              var outerKey: ByteArray? = null
              var outerNonce: ByteArray? = null
              try {
                val l1 = deriveChunkKeyNonce(innerRootKey, boundSalt, "FLEX-Q1-FILE-L1", fileId, chunkIdx)
                innerKey = l1.first
                innerNonce = l1.second
                val innerAad = buildBoundChunkAad("FXQ1-L1", fileId, envelopeHash, chunkIdx, isFinal)
                val tier1Ct = AirMailPrimitives.aesGcmEncrypt(innerKey, innerNonce, plainChunk, innerAad)

                val l2 = deriveChunkKeyNonce(outerRootKey, boundSalt, "FLEX-Q1-FILE-L2", fileId, chunkIdx)
                outerKey = l2.first
                outerNonce = l2.second
                val outerAad = buildBoundChunkAad("FXQ1-L2", fileId, envelopeHash, chunkIdx, isFinal)
                val tier2Ct = AirMailPrimitives.chachaEncrypt(outerKey, outerNonce, tier1Ct, outerAad)

                out.writeInt(tier2Ct.size)
                out.write(tier2Ct)
                chunkIdx++
              } finally {
                FlexMemory.zeroize(innerKey, innerNonce, outerKey, outerNonce)
                if (plainChunk !== buf) FlexMemory.zeroize(plainChunk)
              }
            }
          } finally {
            FlexMemory.zeroize(buf)
          }

          out.flush()
          check(remaining == 0L && chunkIdx == chunkCount) {
            "Source file size changed during FLEX Q1 encryption"
          }
          check(MessageDigest.isEqual(pass2Sha.digest(), plainShaBytes)) {
            "Source file modified during FLEX Q1 encryption (TOCTOU mismatch)"
          }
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
    } finally {
      FlexMemory.zeroize(innerRootKey, outerRootKey, fileSalt, boundSalt, headerPlainBytes)
    }
  }

  /**
   * Decrypts a FLEX Q1 (FXQ1) file container using the real 2-Tier PQE + Double Ratchet engine
   * ([unsealFlexQ1Envelope]), verifies envelope binding on every block, rejects trailing bytes,
   * and verifies full SHA-256 and descriptor consistency.
   * Refuses silent downgrade to legacy AMF\x02 when [descriptor.encryptionScheme] is FLEX Q1.
   */
  suspend fun decryptFileFlexQ1(
    encryptedFile: File,
    descriptor: AirMailFileDescriptor,
    plainDestFile: File,
    unsealFlexQ1Envelope: suspend (envelope: AirMailOuterEnvelope) -> ByteArray
  ): Boolean {
    if (!encryptedFile.exists() || !encryptedFile.isFile || encryptedFile.length() < 16L) return false

    if (descriptor.encryptionScheme == AirMailFileDescriptor.SCHEME_FLEX_Q1_PQE_DR) {
      if (!isFlexQ1Container(encryptedFile)) return false
    } else if (!isFlexQ1Container(encryptedFile)) {
      return decryptLegacyFile(encryptedFile, descriptor, plainDestFile)
    }

    plainDestFile.parentFile?.mkdirs()
    val tmpPlain = File(plainDestFile.parentFile, "${plainDestFile.name}.tmp")
    val sha256 = MessageDigest.getInstance("SHA-256")

    var headerPlainBytes: ByteArray? = null
    var innerRootKey: ByteArray? = null
    var outerRootKey: ByteArray? = null
    var fileSalt: ByteArray? = null
    var boundSalt: ByteArray? = null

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
        headerPlainBytes = unsealFlexQ1Envelope(outerEnvelope)
        val header = headerJson.decodeFromString(
          AirMailFlexQ1FileHeader.serializer(),
          String(headerPlainBytes!!, Charsets.UTF_8)
        )

        check(header.v == 1) { "Unsupported FXQ1 header version: ${header.v}" }
        check(header.fileId.isNotBlank() && header.fileId.length <= 64) { "Invalid FXQ1 fileId" }
        if (descriptor.fileId.isNotBlank()) {
          check(header.fileId == descriptor.fileId) { "FXQ1 fileId mismatch against descriptor" }
        }
        check(header.plainSizeBytes in 1L..MAX_DECRYPT_FILE_BYTES) {
          "FXQ1 plainSizeBytes out of bounds (${header.plainSizeBytes})"
        }
        if (descriptor.plainSizeBytes > 0L) {
          check(header.plainSizeBytes == descriptor.plainSizeBytes) { "FXQ1 size mismatch against descriptor" }
        }
        check(header.chunkSize in MIN_CRYPTO_CHUNK_SIZE..MAX_CRYPTO_CHUNK_SIZE) {
          "FXQ1 chunkSize out of bounds (${header.chunkSize})"
        }

        val expectedChunkCount = ((header.plainSizeBytes + header.chunkSize - 1L) / header.chunkSize).toInt()
        check(header.chunkCount == expectedChunkCount && header.chunkCount in 1..MAX_CHUNK_COUNT) {
          "FXQ1 header chunkCount inconsistent (${header.chunkCount} != $expectedChunkCount)"
        }

        innerRootKey = AirMailPrimitives.b64Decode(header.innerRootKeyB64)
        outerRootKey = AirMailPrimitives.b64Decode(header.outerRootKeyB64)
        fileSalt = AirMailPrimitives.b64Decode(header.fileSaltB64)
        val expectedSha = AirMailPrimitives.b64Decode(header.sha256B64)
        check(innerRootKey!!.size == 32 && outerRootKey!!.size == 32 && fileSalt!!.size == 32 && expectedSha.size == 32) {
          "Invalid FXQ1 key/salt/hash material size"
        }

        val envelopeHash = AirMailPrimitives.sha256(envelopeBytes)
        boundSalt = fileSalt!! + envelopeHash

        val chunkCount = inp.readInt()
        check(chunkCount == header.chunkCount) {
          "FXQ1 chunk count mismatch ($chunkCount != ${header.chunkCount})"
        }

        var totalWritten = 0L
        BufferedOutputStream(tmpPlain.outputStream(), DEFAULT_CHUNK_SIZE).use { out ->
          for (chunkIdx in 0 until chunkCount) {
            val isFinal = chunkIdx == chunkCount - 1
            val ctLen = inp.readInt()
            check(ctLen in 32..(header.chunkSize + 64)) { "Invalid FXQ1 block size: $ctLen" }
            val tier2Ct = ByteArray(ctLen)
            inp.readFully(tier2Ct)

            var outerKey: ByteArray? = null
            var outerNonce: ByteArray? = null
            var innerKey: ByteArray? = null
            var innerNonce: ByteArray? = null
            var tier1Ct: ByteArray? = null
            var plainChunk: ByteArray? = null
            try {
              val l2 = deriveChunkKeyNonce(outerRootKey!!, boundSalt!!, "FLEX-Q1-FILE-L2", header.fileId, chunkIdx)
              outerKey = l2.first
              outerNonce = l2.second
              val outerAad = buildBoundChunkAad("FXQ1-L2", header.fileId, envelopeHash, chunkIdx, isFinal)
              tier1Ct = AirMailPrimitives.chachaDecrypt(outerKey, outerNonce, tier2Ct, outerAad)

              val l1 = deriveChunkKeyNonce(innerRootKey!!, boundSalt!!, "FLEX-Q1-FILE-L1", header.fileId, chunkIdx)
              innerKey = l1.first
              innerNonce = l1.second
              val innerAad = buildBoundChunkAad("FXQ1-L1", header.fileId, envelopeHash, chunkIdx, isFinal)
              plainChunk = AirMailPrimitives.aesGcmDecrypt(innerKey, innerNonce, tier1Ct, innerAad)

              totalWritten += plainChunk.size
              check(totalWritten <= header.plainSizeBytes) { "FXQ1 decrypted stream exceeded declared size" }
              sha256.update(plainChunk)
              out.write(plainChunk)
            } finally {
              FlexMemory.zeroize(outerKey, outerNonce, innerKey, innerNonce, tier1Ct, plainChunk)
            }
          }
          out.flush()
        }

        // Reject any unauthenticated trailing bytes appended after the final block
        check(inp.read() == -1) { "Unexpected trailing bytes in FXQ1 container" }

        val actualSha = sha256.digest()
        check(MessageDigest.isEqual(actualSha, expectedSha)) { "FXQ1 decrypted SHA-256 mismatch" }
        check(totalWritten == header.plainSizeBytes && tmpPlain.length() == header.plainSizeBytes) {
          "FXQ1 decrypted size mismatch"
        }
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
    } finally {
      FlexMemory.zeroize(headerPlainBytes, innerRootKey, outerRootKey, fileSalt, boundSalt)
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
    if (!encryptedFile.exists() || !encryptedFile.isFile || encryptedFile.length() < 8L) return false
    if (descriptor.innerKeyB64.isBlank() || descriptor.outerKeyB64.isBlank() || descriptor.saltB64.isBlank()) {
      return false
    }
    if (descriptor.plainSizeBytes !in 1L..MAX_SINGLE_MAIL_FILE_BYTES) return false
    if (descriptor.chunkSize !in MIN_CRYPTO_CHUNK_SIZE..MAX_CRYPTO_CHUNK_SIZE) return false

    val innerKey = runCatching { AirMailPrimitives.b64Decode(descriptor.innerKeyB64) }.getOrNull() ?: return false
    val outerKey = runCatching { AirMailPrimitives.b64Decode(descriptor.outerKeyB64) }.getOrNull() ?: return false
    val salt = runCatching { AirMailPrimitives.b64Decode(descriptor.saltB64) }.getOrNull() ?: return false
    val expectedSha = runCatching { AirMailPrimitives.b64Decode(descriptor.sha256B64) }.getOrNull() ?: return false

    plainDestFile.parentFile?.mkdirs()
    val tmpPlain = File(plainDestFile.parentFile, "${plainDestFile.name}.tmp")
    val sha256 = MessageDigest.getInstance("SHA-256")

    return try {
      check(innerKey.size == 32 && outerKey.size == 32 && salt.size == 32 && expectedSha.size == 32) {
        "Invalid legacy key/salt/hash material size"
      }

      var totalWritten = 0L
      DataInputStream(BufferedInputStream(encryptedFile.inputStream(), DEFAULT_CHUNK_SIZE)).use { inp ->
        val magic = ByteArray(4)
        inp.readFully(magic)
        check(magic.contentEquals(LEGACY_MAGIC)) { "Invalid legacy AirMail file header" }
        val chunkCount = inp.readInt()
        check(chunkCount == descriptor.chunkCount && chunkCount in 1..MAX_CHUNK_COUNT) {
          "Chunk count mismatch ($chunkCount != ${descriptor.chunkCount})"
        }

        BufferedOutputStream(tmpPlain.outputStream(), DEFAULT_CHUNK_SIZE).use { out ->
          for (chunkIdx in 0 until chunkCount) {
            val isFinal = chunkIdx == chunkCount - 1
            val ctLen = inp.readInt()
            check(ctLen in 32..(descriptor.chunkSize + 64)) { "Invalid block size: $ctLen" }
            val tier2Ct = ByteArray(ctLen)
            inp.readFully(tier2Ct)

            var outerChunkKey: ByteArray? = null
            var outerNonce: ByteArray? = null
            var innerChunkKey: ByteArray? = null
            var innerNonce: ByteArray? = null
            var tier1Ct: ByteArray? = null
            var plainChunk: ByteArray? = null
            try {
              val l2 = deriveChunkKeyNonce(outerKey, salt, "AM-FILE-L2", descriptor.fileId, chunkIdx)
              outerChunkKey = l2.first
              outerNonce = l2.second
              val outerAad = buildLegacyChunkAad("L2", descriptor.fileId, chunkIdx, isFinal)
              tier1Ct = AirMailPrimitives.chachaDecrypt(outerChunkKey, outerNonce, tier2Ct, outerAad)

              val l1 = deriveChunkKeyNonce(innerKey, salt, "AM-FILE-L1", descriptor.fileId, chunkIdx)
              innerChunkKey = l1.first
              innerNonce = l1.second
              val innerAad = buildLegacyChunkAad("L1", descriptor.fileId, chunkIdx, isFinal)
              plainChunk = AirMailPrimitives.aesGcmDecrypt(innerChunkKey, innerNonce, tier1Ct, innerAad)

              totalWritten += plainChunk.size
              check(totalWritten <= descriptor.plainSizeBytes) { "Legacy decrypted stream exceeded declared size" }
              sha256.update(plainChunk)
              out.write(plainChunk)
            } finally {
              FlexMemory.zeroize(outerChunkKey, outerNonce, innerChunkKey, innerNonce, tier1Ct, plainChunk)
            }
          }
          out.flush()
        }

        check(inp.read() == -1) { "Unexpected trailing bytes in legacy container" }
      }

      val actualSha = sha256.digest()
      check(MessageDigest.isEqual(actualSha, expectedSha)) { "Decrypted file SHA-256 integrity mismatch" }
      check(totalWritten == descriptor.plainSizeBytes && tmpPlain.length() == descriptor.plainSizeBytes) {
        "Decrypted file size mismatch"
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
    } finally {
      FlexMemory.zeroize(innerKey, outerKey, salt)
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
    try {
      return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 44)
    } finally {
      FlexMemory.zeroize(derived)
    }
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
