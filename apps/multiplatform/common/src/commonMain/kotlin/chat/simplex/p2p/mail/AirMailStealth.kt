package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
enum class AirMailStealthMode(val displayName: String) {
  PDF_DOCUMENT("PDF Document"),
  PNG_IMAGE("PNG Image"),
  ZIP_ARCHIVE("ZIP Archive"),
  OFF("Off (Classic)")
}

data class StealthAttachmentPart(
  val fileName: String,
  val mimeType: String,
  val file: File
)

data class ExtractedStealthMail(
  val envelope: AirMailOuterEnvelope,
  val attachmentBlobFile: File? = null,
  val attachmentBlobName: String? = null
)

object AirMailStealth {
  private const val KIND_ENVELOPE: Byte = 1
  private const val KIND_FILE_BLOB: Byte = 2
  private const val FOOTER_SIZE = 24
  private const val STREAM_BUF_SIZE = 64 * 1024
  private const val ZIP_ENVELOPE_ENTRY = "meta/index.dat"
  private const val ZIP_BLOB_PREFIX = "data/"

  // Anti-zip-bomb & disk-exhaustion bounds
  private const val MAX_ZIP_ENTRIES = 16
  private const val MAX_ZIP_ENVELOPE_BYTES = 512 * 1024
  private const val MAX_ZIP_BLOB_BYTES = 32L * 1024L * 1024L
  private const val MAX_MIME_PART_BYTES = 32L * 1024L * 1024L

  private val MAGIC = byteArrayOf(0x53, 0x54, 0x4C, 0x32) // "STL2" (XORed with random mask)
  private val BOUNDARY_REGEX = Regex("""boundary\s*=\s*"?([^"\s;]+)"?""", RegexOption.IGNORE_CASE)
  private val rng = SecureRandom()

  private val PDF_SUBJECTS = listOf(
    "Project summary",
    "Updated notes",
    "Document copy",
    "Status report",
    "Meeting minutes",
    "Schedule draft"
  )

  private val PNG_SUBJECTS = listOf(
    "Screenshots from today",
    "Updated preview",
    "Layout capture",
    "Quick snapshot",
    "Draft visual",
    "Reference image"
  )

  private val ZIP_SUBJECTS = listOf(
    "Workspace backup",
    "Export archive",
    "Project bundle",
    "Sync snapshot",
    "Config archive",
    "Session files"
  )

  private val PDF_BODIES = listOf(
    "Hi,\r\n\r\nAttached is the updated document from today's session. Let me know once you've reviewed it.\r\n\r\nBest regards.",
    "Hello,\r\n\r\nSending over the latest revision as requested. Everything is included in the attached PDF.\r\n\r\nThanks!",
    "Hi,\r\n\r\nPlease find the current notes attached for reference.\r\n\r\nRegards."
  )

  private val PNG_BODIES = listOf(
    "Hi,\r\n\r\nSharing the latest capture from earlier. Let me know how it looks on your side.\r\n\r\nThanks!",
    "Hello,\r\n\r\nAttached the updated image preview for review.\r\n\r\nBest.",
    "Hi,\r\n\r\nHere is the snapshot we discussed.\r\n\r\nCheers."
  )

  private val ZIP_BODIES = listOf(
    "Hi,\r\n\r\nAttached the latest archive snapshot from the workspace.\r\n\r\nRegards.",
    "Hello,\r\n\r\nHere is the exported bundle with the updated files.\r\n\r\nThanks!",
    "Hi,\r\n\r\nSending the backup archive for safekeeping.\r\n\r\nBest regards."
  )

  fun buildDecoySubject(mode: AirMailStealthMode, seed: String, isReply: Boolean): String {
    val list = when (mode) {
      AirMailStealthMode.PDF_DOCUMENT -> PDF_SUBJECTS
      AirMailStealthMode.PNG_IMAGE -> PNG_SUBJECTS
      AirMailStealthMode.ZIP_ARCHIVE -> ZIP_SUBJECTS
      AirMailStealthMode.OFF -> PDF_SUBJECTS
    }
    val topic = list[(seed.hashCode() and 0x7FFFFFFF) % list.size]
    return if (isReply) "Re: $topic" else topic
  }

  fun buildDecoyBody(mode: AirMailStealthMode): String {
    val list = when (mode) {
      AirMailStealthMode.PDF_DOCUMENT -> PDF_BODIES
      AirMailStealthMode.PNG_IMAGE -> PNG_BODIES
      AirMailStealthMode.ZIP_ARCHIVE -> ZIP_BODIES
      AirMailStealthMode.OFF -> PDF_BODIES
    }
    return list[rng.nextInt(list.size)]
  }

  fun packageForTransport(
    mode: AirMailStealthMode,
    envelope: AirMailOuterEnvelope,
    blobName: String?,
    encryptedBlobFile: File?,
    workDir: File
  ): List<StealthAttachmentPart> {
    workDir.mkdirs()
    val armoredBytes = AirMailCryptoEngine.armorEnvelope(envelope).toByteArray(StandardCharsets.UTF_8)
    val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val shortCode = "%04x".format(rng.nextInt(0x10000))
    val hasBlob = !blobName.isNullOrBlank() && encryptedBlobFile != null && encryptedBlobFile.exists()

    return when (mode) {
      AirMailStealthMode.ZIP_ARCHIVE -> {
        val zipName = "archive_${dateStamp}_$shortCode.zip"
        val outFile = File(workDir, "st_${System.nanoTime()}_$zipName")
        packZipContainer(
          destZip = outFile,
          envelopeBytes = armoredBytes,
          blobName = if (hasBlob) blobName else null,
          blobFile = if (hasBlob) encryptedBlobFile else null,
          dateStamp = dateStamp
        )
        listOf(StealthAttachmentPart(zipName, "application/zip", outFile))
      }

      AirMailStealthMode.PNG_IMAGE -> {
        val parts = mutableListOf<StealthAttachmentPart>()
        val envName = "IMG_${dateStamp}_$shortCode.png"
        val envFile = File(workDir, "st_${System.nanoTime()}_$envName")
        wrapBytesIntoDecoyFile(
          decoyBytes = buildDecoyPng(),
          payloadBytes = armoredBytes,
          kind = KIND_ENVELOPE,
          embeddedName = "",
          destFile = envFile
        )
        parts.add(StealthAttachmentPart(envName, "image/png", envFile))

        if (hasBlob) {
          val short2 = "%04x".format(rng.nextInt(0x10000))
          val attName = "IMG_${dateStamp}_$short2.png"
          val attFile = File(workDir, "st_${System.nanoTime()}_$attName")
          wrapFileIntoDecoyFile(
            decoyBytes = buildDecoyPng(),
            sourceFile = encryptedBlobFile!!,
            kind = KIND_FILE_BLOB,
            embeddedName = blobName!!,
            destFile = attFile
          )
          parts.add(StealthAttachmentPart(attName, "image/png", attFile))
        }
        parts
      }

      AirMailStealthMode.PDF_DOCUMENT, AirMailStealthMode.OFF -> {
        val parts = mutableListOf<StealthAttachmentPart>()
        val envName = "Document_${dateStamp}_$shortCode.pdf"
        val envFile = File(workDir, "st_${System.nanoTime()}_$envName")
        wrapBytesIntoDecoyFile(
          decoyBytes = buildDecoyPdf(docId = "REF-${shortCode.uppercase()}", dateStr = dateStamp),
          payloadBytes = armoredBytes,
          kind = KIND_ENVELOPE,
          embeddedName = "",
          destFile = envFile
        )
        parts.add(StealthAttachmentPart(envName, "application/pdf", envFile))

        if (hasBlob) {
          val short2 = "%04x".format(rng.nextInt(0x10000))
          val attName = "Appendix_${dateStamp}_$short2.pdf"
          val attFile = File(workDir, "st_${System.nanoTime()}_$attName")
          wrapFileIntoDecoyFile(
            decoyBytes = buildDecoyPdf(docId = "APP-${short2.uppercase()}", dateStr = dateStamp),
            sourceFile = encryptedBlobFile!!,
            kind = KIND_FILE_BLOB,
            embeddedName = blobName!!,
            destFile = attFile
          )
          parts.add(StealthAttachmentPart(attName, "application/pdf", attFile))
        }
        parts
      }
    }
  }

  fun extractFromRawBody(rawMessage: String, targetDir: File): ExtractedStealthMail? {
    targetDir.mkdirs()
    val decodedParts = extractBase64MimePartsToFiles(rawMessage, targetDir)
    if (decodedParts.isEmpty()) return null

    var envelope: AirMailOuterEnvelope? = null
    var blobFile: File? = null
    var blobName: String? = null

    try {
      for (partFile in decodedParts) {
        if (isZipFile(partFile)) {
          val zipRes = unpackZipContainer(partFile, targetDir)
          if (zipRes != null) {
            if (envelope == null && zipRes.envelope != null) envelope = zipRes.envelope
            if (blobFile == null && zipRes.blobFile != null) {
              blobFile = zipRes.blobFile
              blobName = zipRes.blobName
            }
          }
        } else {
          val binRes = unwrapDecoyFile(partFile, targetDir)
          if (binRes != null) {
            if (binRes.envelope != null && envelope == null) {
              envelope = binRes.envelope
            }
            if (binRes.blobFile != null && blobFile == null) {
              blobFile = binRes.blobFile
              blobName = binRes.blobName
            }
          }
        }
      }
    } finally {
      decodedParts.forEach { runCatching { it.delete() } }
    }

    val env = envelope
    if (env == null) {
      blobFile?.let { runCatching { it.delete() } }
      return null
    }
    return ExtractedStealthMail(
      envelope = env,
      attachmentBlobFile = blobFile,
      attachmentBlobName = blobName
    )
  }

  private fun wrapBytesIntoDecoyFile(
    decoyBytes: ByteArray,
    payloadBytes: ByteArray,
    kind: Byte,
    embeddedName: String,
    destFile: File
  ) {
    val mask = ByteArray(8).also { rng.nextBytes(it) }
    val nameBytes = embeddedName.toByteArray(StandardCharsets.UTF_8).let {
      if (it.size > 250) it.copyOf(250) else it
    }
    val crc = CRC32().apply { update(payloadBytes) }.value.toInt()

    val maskedPayload = payloadBytes.copyOf()
    XorKeystream(mask, "PAY").xorInPlace(maskedPayload)

    val maskedName = nameBytes.copyOf()
    XorKeystream(mask, "NAM").xorInPlace(maskedName)

    val footer = buildFooter(kind, nameBytes.size, payloadBytes.size, crc, mask)

    BufferedOutputStream(FileOutputStream(destFile), STREAM_BUF_SIZE).use { out ->
      out.write(decoyBytes)
      out.write(maskedPayload)
      out.write(maskedName)
      out.write(footer)
    }
  }

  private fun wrapFileIntoDecoyFile(
    decoyBytes: ByteArray,
    sourceFile: File,
    kind: Byte,
    embeddedName: String,
    destFile: File
  ) {
    val mask = ByteArray(8).also { rng.nextBytes(it) }
    val nameBytes = embeddedName.toByteArray(StandardCharsets.UTF_8).let {
      if (it.size > 250) it.copyOf(250) else it
    }
    val payloadLen = sourceFile.length().toInt()
    val crc = CRC32()
    val ksPayload = XorKeystream(mask, "PAY")

    BufferedOutputStream(FileOutputStream(destFile), STREAM_BUF_SIZE).use { out ->
      out.write(decoyBytes)
      BufferedInputStream(FileInputStream(sourceFile), STREAM_BUF_SIZE).use { inp ->
        val buf = ByteArray(STREAM_BUF_SIZE)
        while (true) {
          val r = inp.read(buf)
          if (r <= 0) break
          crc.update(buf, 0, r)
          ksPayload.xorInPlace(buf, r)
          out.write(buf, 0, r)
        }
      }
      val maskedName = nameBytes.copyOf()
      XorKeystream(mask, "NAM").xorInPlace(maskedName)
      out.write(maskedName)
      out.write(buildFooter(kind, nameBytes.size, payloadLen, crc.value.toInt(), mask))
    }
  }

  private fun buildFooter(
    kind: Byte,
    nameLen: Int,
    payloadLen: Int,
    plainCrc32: Int,
    mask: ByteArray
  ): ByteArray {
    val hdr = ByteBuffer.allocate(12)
      .put(kind)
      .put((nameLen and 0xFF).toByte())
      .putShort(0)
      .putInt(payloadLen)
      .putInt(plainCrc32)
      .array()

    XorKeystream(mask, "HDR").xorInPlace(hdr)

    val maskedMagic = ByteArray(4) { i ->
      (MAGIC[i].toInt() xor mask[i].toInt()).toByte()
    }

    return ByteBuffer.allocate(FOOTER_SIZE)
      .put(hdr)
      .put(mask)
      .put(maskedMagic)
      .array()
  }

  private data class UnwrapPiece(
    val envelope: AirMailOuterEnvelope? = null,
    val blobFile: File? = null,
    val blobName: String? = null
  )

  private fun unwrapDecoyFile(partFile: File, targetDir: File): UnwrapPiece? {
    val fileLen = partFile.length()
    if (fileLen < FOOTER_SIZE) return null

    return runCatching {
      RandomAccessFile(partFile, "r").use { raf ->
        raf.seek(fileLen - FOOTER_SIZE)
        val footer = ByteArray(FOOTER_SIZE)
        raf.readFully(footer)

        val mask = footer.copyOfRange(12, 20)
        for (i in 0 until 4) {
          val unmasked = (footer[20 + i].toInt() xor mask[i].toInt()).toByte()
          if (unmasked != MAGIC[i]) return null
        }

        val hdr = footer.copyOfRange(0, 12)
        XorKeystream(mask, "HDR").xorInPlace(hdr)
        val bb = ByteBuffer.wrap(hdr)
        val kind = bb.get()
        val nameLen = bb.get().toInt() and 0xFF
        bb.short // reserved
        val payloadLen = bb.int
        val expectedCrc = bb.int

        val maxLen = if (kind == KIND_ENVELOPE) MAX_ZIP_ENVELOPE_BYTES else 24 * 1024 * 1024
        if ((kind != KIND_ENVELOPE && kind != KIND_FILE_BLOB) || payloadLen <= 0 || payloadLen > maxLen) {
          return null
        }
        val dataStart = fileLen - FOOTER_SIZE - nameLen.toLong() - payloadLen.toLong()
        if (dataStart < 0L) return null

        raf.seek(dataStart)
        val ksPayload = XorKeystream(mask, "PAY")
        val crc = CRC32()

        if (kind == KIND_ENVELOPE) {
          val payload = ByteArray(payloadLen)
          raf.readFully(payload)
          ksPayload.xorInPlace(payload)
          crc.update(payload)
          if (crc.value.toInt() != expectedCrc) return null

          val armoredText = String(payload, StandardCharsets.UTF_8)
          val env = AirMailCryptoEngine.unarmorEnvelope(armoredText) ?: return null
          UnwrapPiece(envelope = env)
        } else {
          val outBlob = File(targetDir, "unwrapped_${System.nanoTime()}.bin")
          var ok = false
          try {
            BufferedOutputStream(FileOutputStream(outBlob), STREAM_BUF_SIZE).use { out ->
              val buf = ByteArray(STREAM_BUF_SIZE)
              var remaining = payloadLen
              while (remaining > 0) {
                val toRead = minOf(remaining, buf.size)
                raf.readFully(buf, 0, toRead)
                ksPayload.xorInPlace(buf, toRead)
                crc.update(buf, 0, toRead)
                out.write(buf, 0, toRead)
                remaining -= toRead
              }
            }
            val nameBytes = ByteArray(nameLen)
            if (nameLen > 0) {
              raf.readFully(nameBytes)
              XorKeystream(mask, "NAM").xorInPlace(nameBytes)
            }
            if (crc.value.toInt() != expectedCrc) return null
            ok = true
            val origName = String(nameBytes, StandardCharsets.UTF_8).ifBlank { "blob.bin" }
            UnwrapPiece(blobFile = outBlob, blobName = origName)
          } finally {
            if (!ok) runCatching { outBlob.delete() }
          }
        }
      }
    }.getOrNull()
  }

  private fun packZipContainer(
    destZip: File,
    envelopeBytes: ByteArray,
    blobName: String?,
    blobFile: File?,
    dateStamp: String
  ) {
    ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip), STREAM_BUF_SIZE)).use { zos ->
      val readme = "Archive generated: $dateStamp\nContents: synchronized snapshot data.\n".toByteArray(StandardCharsets.UTF_8)
      zos.putNextEntry(ZipEntry("README.txt"))
      zos.write(readme)
      zos.closeEntry()

      val envMask = ByteArray(8).also { rng.nextBytes(it) }
      val maskedEnv = envelopeBytes.copyOf()
      XorKeystream(envMask, "ZENV").xorInPlace(maskedEnv)
      zos.putNextEntry(ZipEntry(ZIP_ENVELOPE_ENTRY))
      zos.write(envMask)
      zos.write(maskedEnv)
      zos.closeEntry()

      if (!blobName.isNullOrBlank() && blobFile != null && blobFile.exists()) {
        val safeName = blobName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "blob.bin" }
        val blobMask = ByteArray(8).also { rng.nextBytes(it) }
        val ks = XorKeystream(blobMask, "ZBLB")
        zos.putNextEntry(ZipEntry("$ZIP_BLOB_PREFIX$safeName"))
        zos.write(blobMask)
        BufferedInputStream(FileInputStream(blobFile), STREAM_BUF_SIZE).use { inp ->
          val buf = ByteArray(STREAM_BUF_SIZE)
          while (true) {
            val r = inp.read(buf)
            if (r <= 0) break
            ks.xorInPlace(buf, r)
            zos.write(buf, 0, r)
          }
        }
        zos.closeEntry()
      }
    }
  }

  private fun readZipEntryBounded(zis: ZipInputStream, maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
    val buf = ByteArray(8 * 1024)
    var total = 0
    while (true) {
      val r = zis.read(buf)
      if (r <= 0) break
      total += r
      if (total > maxBytes) return null
      out.write(buf, 0, r)
    }
    return out.toByteArray()
  }

  private fun unpackZipContainer(zipFile: File, targetDir: File): UnwrapPiece? {
    var env: AirMailOuterEnvelope? = null
    var blobFile: File? = null
    var blobName: String? = null

    return runCatching {
      ZipInputStream(BufferedInputStream(FileInputStream(zipFile), STREAM_BUF_SIZE)).use { zis ->
        var entriesSeen = 0
        while (entriesSeen < MAX_ZIP_ENTRIES) {
          val entry = zis.nextEntry ?: break
          entriesSeen++
          val name = entry.name
          if (name == ZIP_ENVELOPE_ENTRY && env == null) {
            val all = readZipEntryBounded(zis, MAX_ZIP_ENVELOPE_BYTES)
            if (all != null && all.size > 8) {
              val mask = all.copyOfRange(0, 8)
              val payload = all.copyOfRange(8, all.size)
              XorKeystream(mask, "ZENV").xorInPlace(payload)
              val armored = String(payload, StandardCharsets.UTF_8)
              env = AirMailCryptoEngine.unarmorEnvelope(armored)
            }
          } else if (name.startsWith(ZIP_BLOB_PREFIX) && !entry.isDirectory && blobFile == null) {
            val mask = ByteArray(8)
            var mOff = 0
            while (mOff < 8) {
              val r = zis.read(mask, mOff, 8 - mOff)
              if (r <= 0) break
              mOff += r
            }
            if (mOff == 8) {
              val ks = XorKeystream(mask, "ZBLB")
              val outFile = File(targetDir, "zipblob_${System.nanoTime()}.bin")
              var exceeded = false
              var totalWritten = 0L
              BufferedOutputStream(FileOutputStream(outFile), STREAM_BUF_SIZE).use { out ->
                val buf = ByteArray(STREAM_BUF_SIZE)
                while (true) {
                  val r = zis.read(buf)
                  if (r <= 0) break
                  totalWritten += r
                  if (totalWritten > MAX_ZIP_BLOB_BYTES) {
                    exceeded = true
                    break
                  }
                  ks.xorInPlace(buf, r)
                  out.write(buf, 0, r)
                }
              }
              if (exceeded || totalWritten == 0L) {
                runCatching { outFile.delete() }
                if (exceeded) return@use
              } else {
                blobFile = outFile
                blobName = name.removePrefix(ZIP_BLOB_PREFIX)
              }
            }
          }
          zis.closeEntry()
        }
      }
      if (env == null && blobFile == null) {
        null
      } else {
        UnwrapPiece(env, blobFile, blobName)
      }
    }.getOrElse {
      blobFile?.let { runCatching { it.delete() } }
      null
    }
  }

  private fun isZipFile(f: File): Boolean {
    if (f.length() < 4) return false
    return runCatching {
      FileInputStream(f).use { inp ->
        val h = ByteArray(4)
        inp.read(h) == 4 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() && h[2] == 0x03.toByte() && h[3] == 0x04.toByte()
      }
    }.getOrDefault(false)
  }

  /**
   * Extracts all Base64-encoded MIME attachment parts from a clean RFC822 message (BODY.PEEK[]).
   * Bounded to [MAX_MIME_PART_BYTES] per part to prevent disk exhaustion.
   */
  private fun extractBase64MimePartsToFiles(rawMessage: String, targetDir: File): List<File> {
    val result = mutableListOf<File>()
    val knownBoundaries = LinkedHashSet<String>()
    for (m in BOUNDARY_REGEX.findAll(rawMessage)) {
      val b = m.groupValues[1].trim()
      if (b.isNotEmpty()) knownBoundaries.add(b)
    }

    fun isBoundaryLine(trimmed: String): Boolean {
      if (!trimmed.startsWith("--") || trimmed.length < 4) return false
      if (trimmed.startsWith("-----BEGIN ") || trimmed.startsWith("-----END ")) return false
      if (knownBoundaries.isNotEmpty()) {
        for (b in knownBoundaries) {
          if (trimmed == "--$b" || trimmed == "--$b--") return true
        }
      }
      return knownBoundaries.isEmpty() && !trimmed.contains(' ') && trimmed.length in 8..100
    }

    val lines = rawMessage.split('\n')
    var state = 1
    var partIsBase64 = false
    var currentFile: File? = null
    var currentOut: BufferedOutputStream? = null
    var currentPartBytes = 0L
    var currentPartExceeded = false
    val b64Buf = StringBuilder(16 * 1024)
    val decoder = Base64.getDecoder()

    fun flushB64(finalFlush: Boolean) {
      val out = currentOut ?: return
      if (currentPartExceeded || b64Buf.isEmpty()) {
        b64Buf.setLength(0)
        return
      }
      val usableLen = if (finalFlush) {
        val rem = b64Buf.length % 4
        if (rem != 0) b64Buf.append("=".repeat(4 - rem))
        b64Buf.length
      } else {
        (b64Buf.length / 4) * 4
      }
      if (usableLen <= 0) return
      val chunkStr = b64Buf.substring(0, usableLen)
      b64Buf.delete(0, usableLen)
      runCatching {
        val bytes = decoder.decode(chunkStr)
        if (bytes.isNotEmpty()) {
          currentPartBytes += bytes.size
          if (currentPartBytes > MAX_MIME_PART_BYTES) {
            currentPartExceeded = true
          } else {
            out.write(bytes)
          }
        }
      }
    }

    fun closeCurrentPart() {
      if (currentOut != null) {
        flushB64(finalFlush = true)
        runCatching { currentOut?.close() }
        val f = currentFile
        if (!currentPartExceeded && f != null && f.exists() && f.length() > 0L) {
          result.add(f)
        } else {
          f?.let { runCatching { it.delete() } }
        }
      }
      currentOut = null
      currentFile = null
      currentPartBytes = 0L
      currentPartExceeded = false
      b64Buf.setLength(0)
      partIsBase64 = false
    }

    try {
      for (rawLine in lines) {
        val line = rawLine.trimEnd('\r')
        val trimmed = line.trim()

        if (isBoundaryLine(trimmed)) {
          closeCurrentPart()
          state = if (trimmed.endsWith("--")) 0 else 1
          continue
        }

        when (state) {
          0 -> {}
          1 -> {
            if (trimmed.isEmpty()) {
              if (partIsBase64) {
                val f = File(targetDir, "mimepart_${System.nanoTime()}.bin")
                currentFile = f
                currentOut = BufferedOutputStream(FileOutputStream(f), STREAM_BUF_SIZE)
                currentPartBytes = 0L
                currentPartExceeded = false
                state = 2
              } else {
                state = 0
              }
            } else {
              if (trimmed.startsWith("Content-Transfer-Encoding:", ignoreCase = true) &&
                trimmed.contains("base64", ignoreCase = true)
              ) {
                partIsBase64 = true
              }
              BOUNDARY_REGEX.find(trimmed)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                knownBoundaries.add(it)
              }
            }
          }
          2 -> {
            if (!currentPartExceeded && trimmed.isNotEmpty()) {
              for (ch in trimmed) {
                if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '=') {
                  b64Buf.append(ch)
                }
              }
              if (b64Buf.length >= 16 * 1024) {
                flushB64(finalFlush = false)
              }
            }
          }
        }
      }
      closeCurrentPart()
    } catch (_: Throwable) {
      closeCurrentPart()
    }

    return result
  }

  private fun buildDecoyPdf(docId: String, dateStr: String): ByteArray {
    val out = ByteArrayOutputStream(1024)
    val offsets = mutableListOf<Int>()

    fun writeAscii(s: String) {
      out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
    }

    writeAscii("%PDF-1.4\n")
    out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

    offsets.add(out.size())
    writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

    offsets.add(out.size())
    writeAscii("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")

    offsets.add(out.size())
    writeAscii("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n")

    val streamContent = "BT\n/F1 12 Tf\n72 760 Td\n(Reference: $docId) Tj\n0 -20 Td\n(Date: $dateStr) Tj\n0 -20 Td\n(Status: Synchronized) Tj\nET\n"
    val streamBytes = streamContent.toByteArray(StandardCharsets.ISO_8859_1)
    offsets.add(out.size())
    writeAscii("4 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n")
    out.write(streamBytes)
    writeAscii("endstream\nendobj\n")

    offsets.add(out.size())
    writeAscii("5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n")

    val xrefOffset = out.size()
    writeAscii("xref\n0 ${offsets.size + 1}\n")
    writeAscii("0000000000 65535 f \n")
    for (off in offsets) {
      writeAscii("%010d 00000 n \n".format(Locale.US, off))
    }
    writeAscii("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
    return out.toByteArray()
  }

  private fun buildDecoyPng(): ByteArray {
    val w = 64
    val h = 64
    val rawScanlines = ByteArray(h * (1 + w * 3))
    val baseR = 40 + rng.nextInt(140)
    val baseG = 40 + rng.nextInt(140)
    val baseB = 40 + rng.nextInt(140)

    var p = 0
    for (y in 0 until h) {
      rawScanlines[p++] = 0
      for (x in 0 until w) {
        rawScanlines[p++] = ((baseR + x) and 0xFF).toByte()
        rawScanlines[p++] = ((baseG + y) and 0xFF).toByte()
        rawScanlines[p++] = ((baseB + ((x + y) / 2)) and 0xFF).toByte()
      }
    }

    val compressed = ByteArrayOutputStream(1024)
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
    deflater.setInput(rawScanlines)
    deflater.finish()
    val tmp = ByteArray(1024)
    while (!deflater.finished()) {
      val n = deflater.deflate(tmp)
      if (n > 0) compressed.write(tmp, 0, n)
    }
    deflater.end()

    val png = ByteArrayOutputStream(2048)
    png.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

    fun writeChunk(type: String, data: ByteArray) {
      val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
      val crc = CRC32().apply {
        update(typeBytes)
        update(data)
      }.value.toInt()
      png.write(ByteBuffer.allocate(4).putInt(data.size).array())
      png.write(typeBytes)
      png.write(data)
      png.write(ByteBuffer.allocate(4).putInt(crc).array())
    }

    val ihdr = ByteBuffer.allocate(13)
      .putInt(w)
      .putInt(h)
      .put(8.toByte())
      .put(2.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .array()

    writeChunk("IHDR", ihdr)
    writeChunk("IDAT", compressed.toByteArray())
    writeChunk("IEND", ByteArray(0))
    return png.toByteArray()
  }

  private class XorKeystream(mask: ByteArray, domain: String) {
    private val md = MessageDigest.getInstance("SHA-256")
    private val base = domain.toByteArray(Charsets.UTF_8) + mask
    private var counter = 0
    private var block = ByteArray(0)
    private var pos = 0

    private fun refill() {
      md.reset()
      md.update(base)
      md.update((counter ushr 24).toByte())
      md.update((counter ushr 16).toByte())
      md.update((counter ushr 8).toByte())
      md.update(counter.toByte())
      block = md.digest()
      counter++
      pos = 0
    }

    fun xorInPlace(buf: ByteArray, len: Int = buf.size) {
      for (i in 0 until len) {
        if (pos >= block.size) refill()
        buf[i] = (buf[i].toInt() xor block[pos++].toInt()).toByte()
      }
    }
  }
}
