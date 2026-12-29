package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.security.MessageDigest

@Serializable
data class AirMailChunkMeta(
  val transferId: String,
  val chunkIndex: Int,
  val totalChunks: Int,
  val chunkSha256: String,
  val fullBlobSha256: String,
  val totalBlobBytes: Long
)

@Serializable
data class AirMailPendingChunkMessage(
  val msgId: String,
  val text: String = "",
  val sentAtMs: Long = 0L,
  val replyToId: String? = null,
  val replyToText: String? = null,
  val replyToSender: String? = null,
  val ttlSeconds: Int = 0,
  val fileDescriptor: AirMailFileDescriptor,
  val totalChunks: Int,
  val fullBlobSha256: String
)

data class SlicedChunkFile(
  val meta: AirMailChunkMeta,
  val file: File
)

data class AssembledChunkTransfer(
  val pendingMsg: AirMailPendingChunkMessage,
  val assembledBlobFile: File,
  val transferDir: File
)

object AirMailChunker {
  const val DEFAULT_RAW_CHUNK_BYTES = 3 * 1024 * 1024 // 3 MiB raw -> ~4 MiB Base64 MIME
  const val MIN_RAW_CHUNK_BYTES = 256 * 1024
  const val MAX_CHUNKED_FILE_BYTES = 128 * 1024 * 1024 // 128 MiB per file

  // Anti-DoS bounds (128 MiB / 256 KiB = 512 chunks + FXQ1 container header margin)
  private const val MAX_TOTAL_CHUNKS = 520
  private const val MAX_SINGLE_CHUNK_BYTES = 16L * 1024L * 1024L
  private const val MAX_ASSEMBLED_BLOB_BYTES = MAX_CHUNKED_FILE_BYTES.toLong() + 2L * 1024L * 1024L
  private const val MAX_PENDING_TRANSFERS = 64
  private const val MAX_TRANSFER_ID_LEN = 64

  private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

  private val metaJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private fun sanitizeTransferId(raw: String): String? {
    val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_-]"), "").take(MAX_TRANSFER_ID_LEN)
    return cleaned.takeIf { it.isNotEmpty() }
  }

  private fun isChildDirectory(parent: File, child: File): Boolean = runCatching {
    val p = parent.canonicalPath
    val c = child.canonicalPath
    c.startsWith(p + File.separator)
  }.getOrDefault(false)

  /**
   * Computes a safe raw chunk size that fits cleanly inside the server's IMAP APPENDLIMIT
   * after Base64 (+33%) and MIME/Stealth framing overhead.
   */
  fun computeSafeChunkSize(serverAppendLimitBytes: Long, preferredMaxBytes: Int = DEFAULT_RAW_CHUNK_BYTES): Int {
    val preferred = preferredMaxBytes.coerceIn(MIN_RAW_CHUNK_BYTES, 8 * 1024 * 1024)
    if (serverAppendLimitBytes <= 0L) return preferred
    val usableMimeBytes = (serverAppendLimitBytes - 512L * 1024L).coerceAtLeast(512L * 1024L)
    val maxRawFromServer = ((usableMimeBytes * 3L) / 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return minOf(preferred, maxRawFromServer).coerceAtLeast(MIN_RAW_CHUNK_BYTES)
  }

  fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    BufferedInputStream(file.inputStream(), 64 * 1024).use { inp ->
      val buf = ByteArray(64 * 1024)
      while (true) {
        val n = inp.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  /**
   * Splits an already-encrypted blob file into sequential chunk files on disk without loading the file into RAM.
   */
  fun splitEncryptedBlob(
    encryptedBlobFile: File,
    transferId: String,
    outDir: File,
    chunkSizeBytes: Int
  ): List<SlicedChunkFile> {
    val totalBytes = encryptedBlobFile.length()
    require(totalBytes in 1L..MAX_ASSEMBLED_BLOB_BYTES) {
      "Encrypted blob size out of bounds ($totalBytes bytes)"
    }
    val safeId = sanitizeTransferId(transferId) ?: error("Invalid transferId")

    val safeChunkSize = chunkSizeBytes.coerceIn(MIN_RAW_CHUNK_BYTES, 8 * 1024 * 1024)
    val fullHash = sha256Hex(encryptedBlobFile)
    val totalChunksL = (totalBytes + safeChunkSize - 1L) / safeChunkSize
    require(totalChunksL in 1L..MAX_TOTAL_CHUNKS.toLong()) {
      "Chunk count exceeds safety limit ($totalChunksL)"
    }
    val totalChunks = totalChunksL.toInt()
    outDir.mkdirs()
    val txDir = File(outDir, "tx_$safeId")
    require(isChildDirectory(outDir, txDir)) { "Invalid chunk output directory" }
    txDir.mkdirs()

    val result = ArrayList<SlicedChunkFile>(totalChunks)

    BufferedInputStream(encryptedBlobFile.inputStream(), 64 * 1024).use { inp ->
      val buf = ByteArray(64 * 1024)
      for (idx in 0 until totalChunks) {
        val partFile = File(txDir, "chunk_%04d.bin".format(idx))
        val md = MessageDigest.getInstance("SHA-256")
        var remaining = safeChunkSize.toLong()
        BufferedOutputStream(partFile.outputStream(), 64 * 1024).use { out ->
          while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = inp.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            md.update(buf, 0, n)
            remaining -= n
          }
          out.flush()
        }
        val chunkHash = md.digest().joinToString("") { "%02x".format(it) }
        result.add(
          SlicedChunkFile(
            meta = AirMailChunkMeta(
              transferId = safeId,
              chunkIndex = idx,
              totalChunks = totalChunks,
              chunkSha256 = chunkHash,
              fullBlobSha256 = fullHash,
              totalBlobBytes = totalBytes
            ),
            file = partFile
          )
        )
      }
    }
    return result
  }

  /**
   * Stores an incoming verified chunk on disk (supports out-of-order arrival).
   * Enforces strict chunk-count, per-chunk, total-size, and transfer-slot DoS bounds.
   */
  fun ingestIncomingChunk(
    rxRootDir: File,
    meta: AirMailChunkMeta,
    chunkBlobFile: File,
    pendingMessageMeta: AirMailPendingChunkMessage? = null
  ): Pair<Boolean, AssembledChunkTransfer?> {
    if (meta.totalChunks !in 1..MAX_TOTAL_CHUNKS || meta.chunkIndex !in 0 until meta.totalChunks) {
      return false to null
    }
    if (meta.totalBlobBytes !in 1L..MAX_ASSEMBLED_BLOB_BYTES) {
      return false to null
    }
    if (!SHA256_HEX_REGEX.matches(meta.chunkSha256) || !SHA256_HEX_REGEX.matches(meta.fullBlobSha256)) {
      return false to null
    }
    if (!chunkBlobFile.exists() || chunkBlobFile.length() !in 1L..MAX_SINGLE_CHUNK_BYTES) {
      return false to null
    }
    if (pendingMessageMeta != null) {
      if (pendingMessageMeta.totalChunks != meta.totalChunks ||
        !pendingMessageMeta.fullBlobSha256.equals(meta.fullBlobSha256, ignoreCase = true)
      ) {
        return false to null
      }
    }

    val safeId = sanitizeTransferId(meta.transferId) ?: return false to null

    val actualHash = runCatching { sha256Hex(chunkBlobFile) }.getOrNull() ?: return false to null
    if (!actualHash.equals(meta.chunkSha256, ignoreCase = true)) {
      return false to null
    }

    rxRootDir.mkdirs()
    val trDir = File(rxRootDir, "rx_$safeId")
    if (!isChildDirectory(rxRootDir, trDir)) {
      return false to null
    }

    if (!trDir.exists()) {
      enforcePendingTransferCap(rxRootDir)
      trDir.mkdirs()
    }

    val partFile = File(trDir, "chunk_%04d.part".format(meta.chunkIndex))
    val partTmp = File(trDir, "chunk_%04d.tmp".format(meta.chunkIndex))

    runCatching {
      var copied = 0L
      BufferedInputStream(chunkBlobFile.inputStream(), 64 * 1024).use { inp ->
        BufferedOutputStream(partTmp.outputStream(), 64 * 1024).use { out ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            copied += n
            if (copied > MAX_SINGLE_CHUNK_BYTES) error("Chunk exceeds safety bound")
            out.write(buf, 0, n)
          }
          out.flush()
        }
      }
      if (partFile.exists()) partFile.delete()
      if (!partTmp.renameTo(partFile)) {
        partTmp.copyTo(partFile, overwrite = true)
        partTmp.delete()
      }
    }.onFailure {
      runCatching { partTmp.delete() }
      return false to null
    }

    val msgMetaFile = File(trDir, "pending_msg.json")
    if (pendingMessageMeta != null) {
      val msgMetaTmp = File(trDir, "pending_msg.json.tmp")
      runCatching {
        msgMetaTmp.writeText(metaJson.encodeToString(AirMailPendingChunkMessage.serializer(), pendingMessageMeta))
        if (msgMetaFile.exists()) msgMetaFile.delete()
        if (!msgMetaTmp.renameTo(msgMetaFile)) {
          msgMetaFile.writeText(msgMetaTmp.readText())
          msgMetaTmp.delete()
        }
      }.onFailure {
        runCatching { msgMetaTmp.delete() }
      }
    }

    if (!msgMetaFile.exists()) {
      return true to null
    }

    val loadedMeta = runCatching {
      metaJson.decodeFromString(AirMailPendingChunkMessage.serializer(), msgMetaFile.readText())
    }.getOrNull() ?: return true to null

    if (loadedMeta.totalChunks != meta.totalChunks ||
      !loadedMeta.fullBlobSha256.equals(meta.fullBlobSha256, ignoreCase = true)
    ) {
      return false to null
    }

    for (i in 0 until loadedMeta.totalChunks) {
      if (!File(trDir, "chunk_%04d.part".format(i)).exists()) {
        return true to null
      }
    }

    val assembled = File(trDir, "assembled.bin")
    val assembleOk = runCatching {
      val md = MessageDigest.getInstance("SHA-256")
      var totalWritten = 0L
      val buf = ByteArray(64 * 1024)
      BufferedOutputStream(assembled.outputStream(), 64 * 1024).use { out ->
        for (i in 0 until loadedMeta.totalChunks) {
          val p = File(trDir, "chunk_%04d.part".format(i))
          BufferedInputStream(p.inputStream(), 64 * 1024).use { inp ->
            while (true) {
              val n = inp.read(buf)
              if (n <= 0) break
              totalWritten += n
              if (totalWritten > MAX_ASSEMBLED_BLOB_BYTES || totalWritten > meta.totalBlobBytes) {
                error("Assembled blob exceeds declared/max size")
              }
              md.update(buf, 0, n)
              out.write(buf, 0, n)
            }
          }
        }
        out.flush()
      }
      val actualFullHash = md.digest().joinToString("") { "%02x".format(it) }
      totalWritten == meta.totalBlobBytes && actualFullHash.equals(loadedMeta.fullBlobSha256, ignoreCase = true)
    }.getOrDefault(false)

    if (!assembleOk) {
      runCatching { assembled.delete() }
      return false to null
    }

    return true to AssembledChunkTransfer(
      pendingMsg = loadedMeta,
      assembledBlobFile = assembled,
      transferDir = trDir
    )
  }

  private fun enforcePendingTransferCap(rxRootDir: File) {
    pruneStaleTransfers(rxRootDir)
    val dirs = rxRootDir.listFiles()
      ?.filter { it.isDirectory && it.name.startsWith("rx_") }
      ?: return
    if (dirs.size < MAX_PENDING_TRANSFERS) return
    val toEvict = dirs.sortedBy { it.lastModified() }.take(dirs.size - MAX_PENDING_TRANSFERS + 1)
    toEvict.forEach { runCatching { it.deleteRecursively() } }
  }

  fun pruneStaleTransfers(rxRootDir: File, maxAgeMs: Long = 48L * 3600L * 1000L) {
    if (!rxRootDir.exists()) return
    val cutoff = System.currentTimeMillis() - maxAgeMs
    rxRootDir.listFiles()?.forEach { dir ->
      if (dir.isDirectory && dir.name.startsWith("rx_") && dir.lastModified() < cutoff) {
        runCatching { dir.deleteRecursively() }
      }
    }
  }
}
