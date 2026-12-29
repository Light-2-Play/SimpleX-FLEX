package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
enum class AirMailStealthPreset(val displayName: String) {
  OFF("Off"),
  STEALTH_L1("Stealth L1")
}

data class StealthL1CoverMail(
  val subject: String,
  val messageId: String,
  val plainBody: String,
  val htmlBody: String,
  val carrierFileName: String,
  val carrierMimeType: String,
  val carrierPngBytes: ByteArray
)

object AirMailStealthL1 {
  private val PNG_SIGNATURE = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
  )
  private const val STEALTH_CHUNK_KEYWORD = "Raw profile type xmp"
  private const val MAX_EXTRACTED_ENVELOPE_BYTES = 512 * 1024
  private const val MAX_UNWRAP_BLOB_BYTES = 32L * 1024L * 1024L
  private const val MAX_PNG_CHUNKS = 128
  private const val STREAM_BUF_SIZE = 64 * 1024
  private val rng = SecureRandom()

  private val SUBJECT_TEMPLATES = listOf(
    "Quick update on the notes",
    "Updated draft preview",
    "Notes from earlier today",
    "Small layout preview",
    "Following up on our plan",
    "Checklist and quick snapshot",
    "Summary for this week",
    "Reference image attached"
  )

  private val GREETINGS = listOf(
    "Hi,",
    "Hello,",
    "Hey,",
    "Good afternoon,"
  )

  private val BODY_LINES = listOf(
    "Attaching the updated preview we talked about earlier.",
    "Here is the quick snapshot from the latest notes.",
    "Sending over the small reference image from today's draft.",
    "Sharing the current summary and preview image.",
    "Put together a quick update with the latest preview attached."
  )

  private val SIGNOFFS = listOf(
    "Best,",
    "Thanks,",
    "Cheers,",
    "Talk soon,"
  )

  private val FILE_PREFIXES = listOf(
    "preview",
    "snapshot",
    "img",
    "draft",
    "scan"
  )

  private fun utcTimestampStamp(): String =
    SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())

  fun buildNeutralThreadId(sessionId: String, senderEmail: String): String {
    val domain = senderEmail.substringAfter("@", "mail.local")
      .ifBlank { "mail.local" }
    val seed = ("stealth-l1-tid|" + sessionId).toByteArray(Charsets.UTF_8)
    val digest = AirMailPrimitives.sha256(seed)
    val hex = digest.take(16).joinToString("") { "%02x".format(it) }
    return hex.substring(0, 8) + "-" +
      hex.substring(8, 12) + "-" +
      hex.substring(12, 16) + "-" +
      hex.substring(16, 20) + "-" +
      hex.substring(20, 32) + "@" + domain
  }

  fun buildMessageId(senderEmail: String): String {
    val domain = senderEmail.substringAfter("@", "mail.local")
      .ifBlank { "mail.local" }
    return UUID.randomUUID().toString() + "@" + domain
  }

  fun pickNeutralSubject(sessionId: String, isReply: Boolean): String {
    val idx = (sessionId.hashCode() and 0x7FFFFFFF) % SUBJECT_TEMPLATES.size
    val base = SUBJECT_TEMPLATES[idx]
    return if (isReply) "Re: " + base else base
  }

  fun buildCoverMail(
    sessionId: String,
    senderEmail: String,
    senderName: String,
    isReply: Boolean,
    envelopeBytes: ByteArray
  ): StealthL1CoverMail {
    val subject = pickNeutralSubject(sessionId, isReply)
    val greeting = GREETINGS[rng.nextInt(GREETINGS.size)]
    val body = BODY_LINES[rng.nextInt(BODY_LINES.size)]
    val signoff = SIGNOFFS[rng.nextInt(SIGNOFFS.size)]
    val cleanName = senderName.trim()
      .ifEmpty { senderEmail.substringBefore("@") }

    val plainBody = greeting + "\n\n" + body + "\n\n" + signoff + "\n" + cleanName
    val escapedName = escapeHtml(cleanName)
    val htmlBody = buildString {
      append("<!DOCTYPE html><html>")
      append("<body style='font-family:sans-serif;font-size:14px;color:#222;'>")
      append("<p>").append(greeting).append("</p>")
      append("<p>").append(body).append("</p>")
      append("<p>").append(signoff).append("<br/>")
      append(escapedName).append("</p>")
      append("</body></html>")
    }

    val ts = utcTimestampStamp()
    val prefix = FILE_PREFIXES[rng.nextInt(FILE_PREFIXES.size)]
    val suffix = (100 + rng.nextInt(900)).toString()
    val carrierFileName = prefix + "_" + ts + "_" + suffix + ".png"
    val pngBytes = encodePayloadIntoPng(envelopeBytes)

    return StealthL1CoverMail(
      subject = subject,
      messageId = buildMessageId(senderEmail),
      plainBody = plainBody,
      htmlBody = htmlBody,
      carrierFileName = carrierFileName,
      carrierMimeType = "image/png",
      carrierPngBytes = pngBytes
    )
  }

  fun encodePayloadIntoPng(payload: ByteArray): ByteArray {
    val width = 48 + rng.nextInt(49)
    val height = 48 + rng.nextInt(49)

    val r1 = 40 + rng.nextInt(160)
    val g1 = 40 + rng.nextInt(160)
    val b1 = 40 + rng.nextInt(160)
    val r2 = 40 + rng.nextInt(160)
    val g2 = 40 + rng.nextInt(160)
    val b2 = 40 + rng.nextInt(160)

    val rawPixels = ByteArrayOutputStream(height * (1 + width * 3))
    for (y in 0 until height) {
      rawPixels.write(0)
      val ty = y.toFloat() / (height - 1).coerceAtLeast(1)
      for (x in 0 until width) {
        val tx = x.toFloat() / (width - 1).coerceAtLeast(1)
        val t = (tx * 0.55f + ty * 0.45f)
        val r = (r1 + ((r2 - r1) * t).toInt()).coerceIn(0, 255)
        val g = (g1 + ((g2 - g1) * t).toInt()).coerceIn(0, 255)
        val b = (b1 + ((b2 - b1) * t).toInt()).coerceIn(0, 255)
        rawPixels.write(r)
        rawPixels.write(g)
        rawPixels.write(b)
      }
    }

    val ihdr = ByteBuffer.allocate(13).apply {
      putInt(width)
      putInt(height)
      put(8)
      put(2)
      put(0)
      put(0)
      put(0)
    }.array()

    val idat = zlibCompress(rawPixels.toByteArray(), Deflater.BEST_SPEED)

    val kwBytes = STEALTH_CHUNK_KEYWORD.toByteArray(Charsets.ISO_8859_1)
    // Use standard zlib compression to avoid anomalous uncompressed-zlib DPI fingerprints
    val zPayload = zlibCompress(payload, Deflater.DEFAULT_COMPRESSION)
    val zTxtData = ByteArrayOutputStream(kwBytes.size + 2 + zPayload.size).apply {
      write(kwBytes)
      write(0)
      write(0)
      write(zPayload)
    }.toByteArray()

    val out = ByteArrayOutputStream(1024 + zTxtData.size)
    out.write(PNG_SIGNATURE)
    writePngChunk(out, "IHDR", ihdr)
    writePngChunk(out, "zTXt", zTxtData)
    writePngChunk(out, "IDAT", idat)
    writePngChunk(out, "IEND", ByteArray(0))
    return out.toByteArray()
  }

  fun tryExtractPayloadFromPng(bytes: ByteArray): ByteArray? {
    if (bytes.size < 33) return null
    for (i in PNG_SIGNATURE.indices) {
      if (bytes[i] != PNG_SIGNATURE[i]) return null
    }

    var pos = PNG_SIGNATURE.size
    var chunksSeen = 0
    while (pos + 12 <= bytes.size && chunksSeen < MAX_PNG_CHUNKS) {
      chunksSeen++
      val len = ByteBuffer.wrap(bytes, pos, 4).int
      if (len < 0 || pos + 12L + len > bytes.size) return null
      val typeStart = pos + 4
      val dataStart = pos + 8
      val dataEnd = dataStart + len
      val type = String(bytes, typeStart, 4, Charsets.ISO_8859_1)

      if (type == "zTXt" && len > STEALTH_CHUNK_KEYWORD.length + 2) {
        val storedCrc = ByteBuffer.wrap(bytes, dataEnd, 4).int
        val computedCrc = CRC32().apply {
          update(bytes, typeStart, 4 + len)
        }.value.toInt()
        if (storedCrc != computedCrc) return null

        var nul = -1
        for (i in dataStart until dataEnd) {
          if (bytes[i] == 0.toByte()) {
            nul = i
            break
          }
        }
        if (nul > dataStart && nul + 2 < dataEnd) {
          val kw = String(bytes, dataStart, nul - dataStart, Charsets.ISO_8859_1)
          val compMethod = bytes[nul + 1].toInt() and 0xFF
          if (kw == STEALTH_CHUNK_KEYWORD && compMethod == 0) {
            val compSlice = bytes.copyOfRange(nul + 2, dataEnd)
            val decompressed = zlibDecompressBounded(compSlice, MAX_EXTRACTED_ENVELOPE_BYTES)
            if (decompressed != null && decompressed.isNotEmpty()) {
              return decompressed
            }
          }
        }
      } else if (type == "IEND") {
        break
      }

      pos = dataEnd + 4
    }
    return null
  }

  /**
   * Streams [rawBlobFile] into a STORED ZIP container without loading the full blob into RAM.
   */
  fun wrapBlobAsStealthZip(rawBlobFile: File, workDir: File): Pair<String, File> {
    val ts = utcTimestampStamp()
    val suffix = (100 + rng.nextInt(900)).toString()
    val zipName = "archive_" + ts + "_" + suffix + ".zip"
    val destZip = File(workDir, "stl1_" + UUID.randomUUID().toString() + ".zip")

    val fileLen = rawBlobFile.length()
    val crc = CRC32()
    val buf = ByteArray(STREAM_BUF_SIZE)
    BufferedInputStream(rawBlobFile.inputStream(), STREAM_BUF_SIZE).use { inp ->
      while (true) {
        val r = inp.read(buf)
        if (r <= 0) break
        crc.update(buf, 0, r)
      }
    }

    ZipOutputStream(BufferedOutputStream(destZip.outputStream(), STREAM_BUF_SIZE)).use { zos ->
      zos.setMethod(ZipOutputStream.STORED)
      val entry = ZipEntry("document_data.dat").apply {
        size = fileLen
        compressedSize = fileLen
        this.crc = crc.value
      }
      zos.putNextEntry(entry)
      BufferedInputStream(rawBlobFile.inputStream(), STREAM_BUF_SIZE).use { inp ->
        while (true) {
          val r = inp.read(buf)
          if (r <= 0) break
          zos.write(buf, 0, r)
        }
      }
      zos.closeEntry()
    }
    return zipName to destZip
  }

  /**
   * Bounded ZIP unwrapper with zip-bomb protection ([MAX_UNWRAP_BLOB_BYTES]) and cleanup on failure.
   */
  fun unwrapStealthZipIfNeeded(downloadedFile: File, destFile: File): File {
    if (!downloadedFile.exists() || downloadedFile.length() < 30L) return downloadedFile
    val header = ByteArray(4)
    downloadedFile.inputStream().use { if (it.read(header) < 4) return downloadedFile }
    val isZip = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
      header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
    if (!isZip) return downloadedFile

    var ok = false
    return try {
      ZipInputStream(BufferedInputStream(downloadedFile.inputStream(), STREAM_BUF_SIZE)).use { zis ->
        val entry = zis.nextEntry ?: return downloadedFile
        if (entry.isDirectory || entry.name != "document_data.dat") {
          return downloadedFile
        }
        destFile.parentFile?.mkdirs()
        var totalWritten = 0L
        BufferedOutputStream(destFile.outputStream(), STREAM_BUF_SIZE).use { out ->
          val buf = ByteArray(STREAM_BUF_SIZE)
          while (true) {
            val r = zis.read(buf)
            if (r <= 0) break
            totalWritten += r
            if (totalWritten > MAX_UNWRAP_BLOB_BYTES) {
              error("Stealth L1 ZIP payload exceeds max allowed size")
            }
            out.write(buf, 0, r)
          }
          out.flush()
        }
        zis.closeEntry()
        ok = totalWritten > 0L
        if (ok) destFile else downloadedFile
      }
    } catch (_: Throwable) {
      downloadedFile
    } finally {
      if (!ok) runCatching { destFile.delete() }
    }
  }

  private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
    val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
    out.write(ByteBuffer.allocate(4).putInt(data.size).array())
    out.write(typeBytes)
    out.write(data)
    val crc = CRC32().apply {
      update(typeBytes)
      update(data)
    }.value.toInt()
    out.write(ByteBuffer.allocate(4).putInt(crc).array())
  }

  private fun zlibCompress(input: ByteArray, level: Int): ByteArray {
    val deflater = Deflater(level)
    try {
      deflater.setInput(input)
      deflater.finish()
      val out = ByteArrayOutputStream(input.size + 64)
      val buf = ByteArray(4096)
      while (!deflater.finished()) {
        val count = deflater.deflate(buf)
        if (count > 0) out.write(buf, 0, count)
      }
      return out.toByteArray()
    } finally {
      deflater.end()
    }
  }

  private fun zlibDecompressBounded(input: ByteArray, maxBytes: Int): ByteArray? {
    val inflater = Inflater()
    return try {
      inflater.setInput(input)
      val out = ByteArrayOutputStream()
      val buf = ByteArray(4096)
      while (!inflater.finished()) {
        val count = inflater.inflate(buf)
        if (count == 0) {
          if (inflater.needsInput() || inflater.needsDictionary()) break
        } else {
          if (out.size() + count > maxBytes) return null
          out.write(buf, 0, count)
        }
      }
      out.toByteArray()
    } catch (_: Throwable) {
      null
    } finally {
      inflater.end()
    }
  }

  private fun escapeHtml(s: String): String =
    s.replace("&", "&" + "amp;")
      .replace("<", "&" + "lt;")
      .replace(">", "&" + "gt;")
      .replace(34.toChar().toString(), "&" + "quot;")
}
