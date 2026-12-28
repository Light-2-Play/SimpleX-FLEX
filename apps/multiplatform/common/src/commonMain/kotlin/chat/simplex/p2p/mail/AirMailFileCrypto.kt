package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Encrypted file descriptor placed ONLY inside the Double Ratchet + 2-Tier PQE inner packet.
 * Mail servers never see the real filename, MIME type, media duration, or keys.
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
  val innerKeyB64: String,
  val outerKeyB64: String,
  val saltB64: String
)

object AirMailFileCrypto {
  private val MAGIC = byteArrayOf('A'.code.toByte(), 'M'.code.toByte(), 'F'.code.toByte(), 0x02)
  const val DEFAULT_CHUNK_SIZE = 64 * 1024 // 64 KB streaming crypto blocks
  const val MAX_SINGLE_MAIL_FILE_BYTES = AirMailChunker.MAX_CHUNKED_FILE_BYTES // 128 MiB via IMAP APPEND chunking

  /**
   * Streams sourceFile -> encryptedDestFile with 2-Tier Chunked AEAD:
   *   Tier 1 (Inner): AES-256-GCM per block
   *   Tier 2 (Outer): ChaCha20-Poly1305 per block (independent key & cipher family)
   */
  fun encryptFile(
    sourceFile: File,
    encryptedDestFile: File,
    originalFileName: String,
    mimeType: String,
    kind: String,
    durationSec: Int = 0,
    previewBase64: String? = null
  ): AirMailFileDescriptor {
    require(sourceFile.exists() && sourceFile.isFile) { "Source file does not exist: ${sourceFile.absolutePath}" }
    val plainSize = sourceFile.length()
    require(plainSize in 1L..MAX_SINGLE_MAIL_FILE_BYTES) {
      "File size ($plainSize bytes) exceeds max limit ($MAX_SINGLE_MAIL_FILE_BYTES bytes)"
    }

    val fileId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(12))
    val blobName = "blob_${fileId.take(10).lowercase()}.bin"
    val innerKey = AirMailPrimitives.randomBytes(32)
    val outerKey = AirMailPrimitives.randomBytes(32)
    val salt = AirMailPrimitives.randomBytes(32)

    val sha256 = MessageDigest.getInstance("SHA-256")
    val chunkCount = ((plainSize + DEFAULT_CHUNK_SIZE - 1) / DEFAULT_CHUNK_SIZE).toInt()
    encryptedDestFile.parentFile?.mkdirs()
    val tmpOut = File(encryptedDestFile.parentFile, "${encryptedDestFile.name}.tmp")

    try {
      BufferedInputStream(sourceFile.inputStream(), DEFAULT_CHUNK_SIZE).use { input ->
        DataOutputStream(BufferedOutputStream(tmpOut.outputStream(), DEFAULT_CHUNK_SIZE)).use { out ->
          out.write(MAGIC)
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
            sha256.update(plainChunk)
            remaining -= readTotal
            val isFinal = remaining == 0L

            val (innerChunkKey, innerNonce) = deriveChunkKeyNonce(innerKey, salt, "AM-FILE-L1", fileId, chunkIdx)
            val innerAad = buildChunkAad("L1", fileId, chunkIdx, isFinal)
            val tier1Ct = AirMailPrimitives.aesGcmEncrypt(innerChunkKey, innerNonce, plainChunk, innerAad)

            val (outerChunkKey, outerNonce) = deriveChunkKeyNonce(outerKey, salt, "AM-FILE-L2", fileId, chunkIdx)
            val outerAad = buildChunkAad("L2", fileId, chunkIdx, isFinal)
            val tier2Ct = AirMailPrimitives.chachaEncrypt(outerChunkKey, outerNonce, tier1Ct, outerAad)

            out.writeInt(tier2Ct.size)
            out.write(tier2Ct)
            chunkIdx++
          }

          check(chunkIdx == chunkCount) { "Chunk count mismatch during file encryption" }
        }
      }

      if (encryptedDestFile.exists()) encryptedDestFile.delete()
      if (!tmpOut.renameTo(encryptedDestFile)) {
        tmpOut.copyTo(encryptedDestFile, overwrite = true)
        tmpOut.delete()
      }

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
        sha256B64 = AirMailPrimitives.b64Encode(sha256.digest()),
        innerKeyB64 = AirMailPrimitives.b64Encode(innerKey),
        outerKeyB64 = AirMailPrimitives.b64Encode(outerKey),
        saltB64 = AirMailPrimitives.b64Encode(salt)
      )
    } catch (t: Throwable) {
      runCatching { tmpOut.delete() }
      throw t
    }
  }

  /**
   * Streams encryptedFile -> plainDestFile, unwrapping Tier-2 ChaCha20-Poly1305 and Tier-1 AES-256-GCM
   * per block, and verifies the full SHA-256 digest before publishing the decrypted file.
   */
  fun decryptFile(
    encryptedFile: File,
    descriptor: AirMailFileDescriptor,
    plainDestFile: File
  ): Boolean {
    if (!encryptedFile.exists() || encryptedFile.length() < 8L) return false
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
        check(magic.contentEquals(MAGIC)) { "Invalid AirMail file blob header" }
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
            val outerAad = buildChunkAad("L2", descriptor.fileId, chunkIdx, isFinal)
            val tier1Ct = AirMailPrimitives.chachaDecrypt(outerChunkKey, outerNonce, tier2Ct, outerAad)

            val (innerChunkKey, innerNonce) = deriveChunkKeyNonce(innerKey, salt, "AM-FILE-L1", descriptor.fileId, chunkIdx)
            val innerAad = buildChunkAad("L1", descriptor.fileId, chunkIdx, isFinal)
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

  private fun buildChunkAad(tier: String, fileId: String, chunkIdx: Int, isFinal: Boolean): ByteArray {
    val prefix = "$tier|$fileId|".toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(prefix.size + 5)
      .put(prefix)
      .putInt(chunkIdx)
      .put(if (isFinal) 1.toByte() else 0.toByte())
      .array()
  }
}
