package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class AirMailProviderPreset(
  val displayName: String,
  val imapHost: String,
  val imapPort: Int,
  val smtpHost: String,
  val smtpPort: Int,
  val smtpImplicitTls: Boolean
) {
  YANDEX("Yandex Mail", "imap.yandex.ru", 993, "smtp.yandex.ru", 465, true),
  MAIL_RU("Mail.ru", "imap.mail.ru", 993, "smtp.mail.ru", 465, true),
  GMAIL("Gmail (App Password)", "imap.gmail.com", 993, "smtp.gmail.com", 465, true),
  OUTLOOK("Outlook / Office365", "outlook.office365.com", 993, "smtp.office365.com", 587, false),
  FASTMAIL("Fastmail", "imap.fastmail.com", 993, "smtp.fastmail.com", 465, true),
  CUSTOM("Custom IMAP / SMTP", "", 993, "", 465, true)
}

@Serializable
data class AirMailAccountConfig(
  val email: String,
  val username: String = email,
  val appPassword: String,
  val imapHost: String,
  val imapPort: Int = 993,
  val smtpHost: String,
  val smtpPort: Int = 465,
  val smtpImplicitTls: Boolean = true,
  val deleteProcessedMail: Boolean = true,
  val useSocksProxy: Boolean = false,
  val socksHost: String = "127.0.0.1",
  val socksPort: Int = 20808,
  val stealthMode: AirMailStealthMode = AirMailStealthMode.PDF_DOCUMENT
)

data class FetchedMailItem(
  val uid: Long,
  val envelope: AirMailOuterEnvelope,
  val attachmentBlobFile: File? = null,
  val attachmentBlobName: String? = null
)

object AirMailTransport {
  private const val CONNECT_TIMEOUT_MS = 12_000
  private const val READ_TIMEOUT_MS = 25_000
  private const val RECENT_FALLBACK_SCAN_LIMIT = 25
  private const val BLOB_START_MARKER = "-----BEGIN AIRMAIL BLOB:"
  private const val BLOB_END_MARKER = "-----END AIRMAIL BLOB-----"
  private val UID_REGEX = Regex("\\b\\d+\\b")
  private val LITERAL_REGEX = Regex("\\{(\\d+)\\}$")

  // Regular (non-AirMail) UIDs skipped during recent-INBOX fallback scans so they are never re-downloaded or touched
  private val ignoredNonAirMailUids = ConcurrentHashMap.newKeySet<Long>()
  @Volatile private var lastScannedAccount: String = ""

  private data class ImapResponse(
    val statusLine: String,
    val lines: List<String>,
    val literals: List<ByteArray>
  ) {
    fun largestLiteralAsString(): String? =
      literals.maxByOrNull { it.size }?.let { String(it, StandardCharsets.UTF_8) }
  }

  private fun openRawSocket(cfg: AirMailAccountConfig, host: String, port: Int): Socket {
    val sock = if (cfg.useSocksProxy) {
      Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(cfg.socksHost, cfg.socksPort)))
    } else {
      Socket(Proxy.NO_PROXY)
    }
    sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
    sock.soTimeout = READ_TIMEOUT_MS
    return sock
  }

  private fun wrapTls(raw: Socket, host: String, port: Int): SSLSocket {
    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
    val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
    ssl.soTimeout = READ_TIMEOUT_MS
    runCatching {
      val params = ssl.sslParameters
      params.serverNames = listOf(SNIHostName(host))
      ssl.sslParameters = params
    }
    ssl.startHandshake()
    return ssl
  }

  fun sendEnvelope(
    cfg: AirMailAccountConfig,
    toEmail: String,
    envelope: AirMailOuterEnvelope
  ) {
    sendEnvelopeWithBlob(cfg, toEmail, envelope, null, null)
  }

  fun sendEnvelopeWithBlob(
    cfg: AirMailAccountConfig,
    toEmail: String,
    envelope: AirMailOuterEnvelope,
    blobName: String? = null,
    encryptedBlobFile: File? = null,
    subjectPrefix: String = "Sync notes",
    threadMessageId: String? = null
  ) {
    val stealth = cfg.stealthMode
    val tempWorkDir = File(System.getProperty("java.io.tmpdir", "."), "airmail_stealth_tx").apply { mkdirs() }
    val stealthParts = if (stealth != AirMailStealthMode.OFF) {
      AirMailStealth.packageForTransport(
        mode = stealth,
        envelope = envelope,
        blobName = blobName,
        encryptedBlobFile = encryptedBlobFile,
        workDir = tempWorkDir
      )
    } else {
      emptyList()
    }

    val raw = openRawSocket(cfg, cfg.smtpHost, cfg.smtpPort)
    var activeSock: Socket = if (cfg.smtpImplicitTls) wrapTls(raw, cfg.smtpHost, cfg.smtpPort) else raw

    try {
      var reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
      var out = BufferedOutputStream(activeSock.getOutputStream())

      fun writeLine(line: String) {
        out.write((line + "\r\n").toByteArray(StandardCharsets.UTF_8))
      }

      fun expectCode(expectedPrefix: String) {
        out.flush()
        while (true) {
          val resp = reader.readLineAscii() ?: error("SMTP unexpected EOF")
          if (resp.length >= 4 && resp[3] == '-') continue
          if (!resp.startsWith(expectedPrefix)) {
            error("SMTP error (expected $expectedPrefix): $resp")
          }
          return
        }
      }

      expectCode("220")
      val senderDomain = cfg.email.substringAfter("@", "localhost").ifBlank { "localhost" }
      writeLine("EHLO $senderDomain")
      expectCode("250")

      if (!cfg.smtpImplicitTls) {
        writeLine("STARTTLS")
        expectCode("220")
        activeSock = wrapTls(activeSock, cfg.smtpHost, cfg.smtpPort)
        reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
        out = BufferedOutputStream(activeSock.getOutputStream())
        writeLine("EHLO $senderDomain")
        expectCode("250")
      }

      val b64User = Base64.getEncoder().encodeToString(cfg.username.toByteArray(StandardCharsets.UTF_8))
      val b64Pass = Base64.getEncoder().encodeToString(cfg.appPassword.toByteArray(StandardCharsets.UTF_8))
      writeLine("AUTH LOGIN")
      expectCode("334")
      writeLine(b64User)
      expectCode("334")
      writeLine(b64Pass)
      expectCode("235")

      writeLine("MAIL FROM:<${cfg.email}>")
      expectCode("250")
      writeLine("RCPT TO:<$toEmail>")
      expectCode("250")
      writeLine("DATA")
      expectCode("354")

      val dateFmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
      }
      val msgId = "<${UUID.randomUUID()}@$senderDomain>"
      val refTag = "ref.am.${envelope.blindTag}@$senderDomain"

      writeLine("From: <${cfg.email}>")
      writeLine("To: <$toEmail>")
      writeLine("Date: ${dateFmt.format(Date())}")
      writeLine("Message-ID: $msgId")
      writeLine("User-Agent: Mozilla Thunderbird 128.4.0")

      if (!threadMessageId.isNullOrBlank()) {
        val cleanThread = threadMessageId.trim().trim('<', '>')
        writeLine("In-Reply-To: <$cleanThread>")
        writeLine("References: <$cleanThread> <$refTag>")
      } else {
        writeLine("References: <$refTag>")
      }

      val isReply = subjectPrefix.startsWith("Re:", ignoreCase = true)
      if (stealth != AirMailStealthMode.OFF) {
        val decoySubject = AirMailStealth.buildDecoySubject(
          mode = stealth,
          seed = threadMessageId ?: toEmail,
          isReply = isReply
        )
        // Clean RFC2046 boundary without leading hyphens
        val boundary = "AMPart_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        writeLine("Subject: $decoySubject")
        writeLine("MIME-Version: 1.0")
        writeLine("Content-Type: multipart/mixed; boundary=\"$boundary\"")
        writeLine("")
        writeLine("This is a multi-part message in MIME format.")
        writeLine("--$boundary")
        writeLine("Content-Type: text/plain; charset=UTF-8; format=flowed")
        writeLine("Content-Transfer-Encoding: 7bit")
        writeLine("")
        for (bodyLine in AirMailStealth.buildDecoyBody(stealth).split("\r\n")) {
          writeLine(if (bodyLine.startsWith(".")) ".$bodyLine" else bodyLine)
        }
        writeLine("")

        val enc = Base64.getEncoder()
        for (part in stealthParts) {
          writeLine("--$boundary")
          writeLine("Content-Type: ${part.mimeType}; name=\"${part.fileName}\"")
          writeLine("Content-Disposition: attachment; filename=\"${part.fileName}\"")
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          BufferedInputStream(part.file.inputStream(), 57 * 1024).use { fis ->
            val chunk = ByteArray(57 * 1024)
            while (true) {
              val read = fis.read(chunk)
              if (read <= 0) break
              val slice = if (read == chunk.size) chunk else chunk.copyOf(read)
              val b64 = enc.encodeToString(slice)
              var pos = 0
              while (pos < b64.length) {
                val end = minOf(pos + 76, b64.length)
                writeLine(b64.substring(pos, end))
                pos = end
              }
            }
          }
          writeLine("")
        }
        writeLine("--$boundary--")
      } else {
        val hasBlob = !blobName.isNullOrBlank() && encryptedBlobFile != null && encryptedBlobFile.exists()
        val armored = AirMailCryptoEngine.armorEnvelope(envelope)
        val cleanPrefix = subjectPrefix.replace("\r", " ").replace("\n", " ").trim().ifBlank { "Sync notes" }
        writeLine("Subject: $cleanPrefix [AM:${envelope.blindTag}]")
        writeLine("MIME-Version: 1.0")

        if (!hasBlob) {
          writeLine("Content-Type: text/plain; charset=UTF-8")
          writeLine("Content-Transfer-Encoding: 7bit")
          writeLine("")
          for (line in armored.split("\r\n")) {
            writeLine(if (line.startsWith(".")) ".$line" else line)
          }
        } else {
          val boundary = "AM_BND_${UUID.randomUUID().toString().replace("-", "")}"
          writeLine("Content-Type: multipart/mixed; boundary=\"$boundary\"")
          writeLine("")
          writeLine("--$boundary")
          writeLine("Content-Type: text/plain; charset=UTF-8")
          writeLine("Content-Transfer-Encoding: 7bit")
          writeLine("")
          for (line in armored.split("\r\n")) {
            writeLine(if (line.startsWith(".")) ".$line" else line)
          }
          writeLine("")
          writeLine("--$boundary")
          writeLine("Content-Type: application/octet-stream; name=\"$blobName\"")
          writeLine("Content-Disposition: attachment; filename=\"$blobName\"")
          writeLine("Content-Transfer-Encoding: 7bit")
          writeLine("")
          writeLine("$BLOB_START_MARKER$blobName-----")

          val enc = Base64.getEncoder()
          BufferedInputStream(encryptedBlobFile!!.inputStream(), 54 * 1024).use { fis ->
            val chunk = ByteArray(54 * 1024)
            while (true) {
              val read = fis.read(chunk)
              if (read <= 0) break
              val slice = if (read == chunk.size) chunk else chunk.copyOf(read)
              val b64 = enc.encodeToString(slice)
              var pos = 0
              while (pos < b64.length) {
                val end = minOf(pos + 72, b64.length)
                writeLine(b64.substring(pos, end))
                pos = end
              }
            }
          }
          writeLine(BLOB_END_MARKER)
          writeLine("--$boundary--")
        }
      }

      writeLine(".")
      expectCode("250")

      runCatching {
        writeLine("QUIT")
        out.flush()
      }
    } finally {
      stealthParts.forEach { runCatching { it.file.delete() } }
      runCatching { activeSock.close() }
      runCatching { raw.close() }
    }
  }

  fun fetchIncomingEnvelopes(
    cfg: AirMailAccountConfig,
    knownProcessedUids: Set<Long>,
    blobDir: File? = null,
    onProcessedUidAck: (Long) -> Unit
  ): List<FetchedMailItem> {
    if (!lastScannedAccount.equals(cfg.email, ignoreCase = true)) {
      ignoredNonAirMailUids.clear()
      lastScannedAccount = cfg.email
    } else if (ignoredNonAirMailUids.size > 4000) {
      ignoredNonAirMailUids.clear()
    }

    val raw = openRawSocket(cfg, cfg.imapHost, cfg.imapPort)
    val ssl = wrapTls(raw, cfg.imapHost, cfg.imapPort)
    val results = mutableListOf<FetchedMailItem>()
    var tagCounter = 1

    try {
      val reader = LineByteReader(BufferedInputStream(ssl.getInputStream()))
      val out = BufferedOutputStream(ssl.getOutputStream())

      fun nextTag(): String = "A%03d".format(tagCounter++)

      fun sendCmd(cmd: String): ImapResponse {
        val tag = nextTag()
        out.write("$tag $cmd\r\n".toByteArray(StandardCharsets.UTF_8))
        out.flush()
        val lines = mutableListOf<String>()
        val literals = mutableListOf<ByteArray>()
        while (true) {
          val line = reader.readLineAscii() ?: error("IMAP unexpected EOF")
          val litMatch = LITERAL_REGEX.find(line)
          if (litMatch != null) {
            val size = litMatch.groupValues[1].toIntOrNull() ?: 0
            val litBytes = if (size > 0) reader.readExactBytes(size) else ByteArray(0)
            lines.add(line)
            literals.add(litBytes)
            continue
          }
          if (line.startsWith("$tag ")) {
            if (!line.startsWith("$tag OK", ignoreCase = true)) {
              error("IMAP command failed ($cmd): $line")
            }
            return ImapResponse(line, lines, literals)
          }
          lines.add(line)
        }
      }

      fun parseSearchUids(resp: ImapResponse): List<Long> {
        val outUids = mutableListOf<Long>()
        for (line in resp.lines) {
          if (line.startsWith("* SEARCH", ignoreCase = true)) {
            UID_REGEX.findAll(line.substring(8)).forEach { m ->
              m.value.toLongOrNull()?.let { outUids.add(it) }
            }
          }
        }
        return outUids
      }

      reader.readLineAscii() ?: error("IMAP no greeting")
      sendCmd("LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}")
      sendCmd("SELECT \"INBOX\"")

      val candidateUids = linkedSetOf<Long>()

      // 1. Direct IMAP searches (fast path)
      runCatching {
        parseSearchUids(sendCmd("UID SEARCH HEADER References \"ref.am.\"")).forEach { uid ->
          if (uid !in knownProcessedUids) candidateUids.add(uid)
        }
      }
      runCatching {
        parseSearchUids(sendCmd("UID SEARCH SUBJECT \"[AM:\"")).forEach { uid ->
          if (uid !in knownProcessedUids) candidateUids.add(uid)
        }
      }

      // 2. Fallback scan of recent INBOX messages (handles servers that don't index substring References)
      runCatching {
        val recentUids = parseSearchUids(sendCmd("UID SEARCH ALL"))
          .asSequence()
          .sortedDescending()
          .filter { it !in knownProcessedUids && it !in ignoredNonAirMailUids && it !in candidateUids }
          .take(RECENT_FALLBACK_SCAN_LIMIT)
          .toList()

        for (uid in recentUids) {
          val hdrResp = runCatching {
            sendCmd("UID FETCH $uid BODY.PEEK[HEADER.FIELDS (SUBJECT REFERENCES CONTENT-TYPE)]")
          }.getOrNull() ?: continue
          val hdrText = hdrResp.largestLiteralAsString() ?: hdrResp.lines.joinToString("\n")
          val looksRelevant = hdrText.contains("ref.am.", ignoreCase = true) ||
            hdrText.contains("[AM:", ignoreCase = true) ||
            hdrText.contains("multipart/mixed", ignoreCase = true) ||
            hdrText.contains("application/pdf", ignoreCase = true) ||
            hdrText.contains("application/zip", ignoreCase = true) ||
            hdrText.contains("image/png", ignoreCase = true)

          if (looksRelevant) {
            candidateUids.add(uid)
          } else {
            ignoredNonAirMailUids.add(uid)
          }
        }
      }

      val effectiveBlobDir = blobDir ?: File(System.getProperty("java.io.tmpdir", "."), "airmail_stealth_rx").apply { mkdirs() }
      var deletedAny = false

      for (uid in candidateUids.sorted()) {
        // Fetch complete RFC822 message as an exact literal so MIME boundaries & headers are intact
        val fetchResp = sendCmd("UID FETCH $uid BODY.PEEK[]")
        val rawMessage = fetchResp.largestLiteralAsString() ?: fetchResp.lines.joinToString("\n")

        val stealthMail = AirMailStealth.extractFromRawBody(rawMessage, effectiveBlobDir)
        val itemToAdd: FetchedMailItem? = if (stealthMail != null) {
          FetchedMailItem(
            uid = uid,
            envelope = stealthMail.envelope,
            attachmentBlobFile = stealthMail.attachmentBlobFile,
            attachmentBlobName = stealthMail.attachmentBlobName
          )
        } else {
          val classicEnv = AirMailCryptoEngine.unarmorEnvelope(rawMessage)
            ?: AirMailCryptoEngine.unarmorEnvelope(decodeQuotedPrintableSoft(rawMessage))
          if (classicEnv != null) {
            val classicBlob = extractBlobFromBody(rawMessage, effectiveBlobDir)
            FetchedMailItem(
              uid = uid,
              envelope = classicEnv,
              attachmentBlobFile = classicBlob?.second,
              attachmentBlobName = classicBlob?.first
            )
          } else {
            null
          }
        }

        if (itemToAdd != null) {
          results.add(itemToAdd)
          onProcessedUidAck(uid)
          runCatching {
            val flags = if (cfg.deleteProcessedMail) "(\\Seen \\Deleted)" else "(\\Seen)"
            sendCmd("UID STORE $uid +FLAGS.SILENT $flags")
            if (cfg.deleteProcessedMail) deletedAny = true
          }
        } else {
          // Ordinary email (not AirMessage Mail) — remember UID so we never re-fetch or alter it
          ignoredNonAirMailUids.add(uid)
        }
      }

      if (deletedAny) {
        runCatching { sendCmd("EXPUNGE") }
      }
      runCatching { sendCmd("LOGOUT") }
    } finally {
      runCatching { ssl.close() }
      runCatching { raw.close() }
    }

    return results
  }

  private fun decodeQuotedPrintableSoft(raw: String): String =
    raw.replace("=\r\n", "").replace("=\n", "").replace("=3D", "=")

  private fun extractBlobFromBody(rawBody: String, targetDir: File): Pair<String, File>? {
    val sIdx = rawBody.indexOf(BLOB_START_MARKER)
    if (sIdx < 0) return null
    val headerEnd = rawBody.indexOf("-----", sIdx + BLOB_START_MARKER.length)
    if (headerEnd < 0) return null
    val blobName = rawBody.substring(sIdx + BLOB_START_MARKER.length, headerEnd).trim()
    val eIdx = rawBody.indexOf(BLOB_END_MARKER, headerEnd + 5)
    if (eIdx < 0) return null

    val cleanB64 = rawBody.substring(headerEnd + 5, eIdx).replace(Regex("\\s"), "")
    if (cleanB64.isEmpty()) return null

    targetDir.mkdirs()
    val safeName = blobName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "blob_${System.currentTimeMillis()}.bin" }
    val dest = File(targetDir, safeName)
    return runCatching {
      val bytes = Base64.getDecoder().decode(cleanB64)
      dest.writeBytes(bytes)
      blobName to dest
    }.getOrNull()
  }

  fun verifyAccount(cfg: AirMailAccountConfig): Result<Unit> = runCatching {
    val raw = openRawSocket(cfg, cfg.imapHost, cfg.imapPort)
    val ssl = wrapTls(raw, cfg.imapHost, cfg.imapPort)
    try {
      val reader = LineByteReader(BufferedInputStream(ssl.getInputStream()))
      val out = BufferedOutputStream(ssl.getOutputStream())
      reader.readLineAscii() ?: error("No IMAP greeting")
      out.write("A001 LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}\r\n".toByteArray(StandardCharsets.UTF_8))
      out.flush()
      while (true) {
        val line = reader.readLineAscii() ?: error("EOF during login")
        if (line.startsWith("A001 ")) {
          if (!line.startsWith("A001 OK", ignoreCase = true)) error(line)
          break
        }
      }
      out.write("A002 LOGOUT\r\n".toByteArray(StandardCharsets.UTF_8))
      out.flush()
    } finally {
      runCatching { ssl.close() }
      runCatching { raw.close() }
    }
  }

  private fun imapQuote(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private class LineByteReader(private val input: BufferedInputStream) {
    fun readLineAscii(): String? {
      val baos = ByteArrayOutputStream(128)
      while (true) {
        val b = input.read()
        if (b == -1) {
          return if (baos.size() == 0) null else String(baos.toByteArray(), StandardCharsets.UTF_8)
        }
        if (b == '\n'.code) break
        if (b != '\r'.code) baos.write(b)
      }
      return String(baos.toByteArray(), StandardCharsets.UTF_8)
    }

    fun readExactBytes(count: Int): ByteArray {
      val buf = ByteArray(count)
      var offset = 0
      while (offset < count) {
        val read = input.read(buf, offset, count - offset)
        if (read == -1) break
        offset += read
      }
      return if (offset == count) buf else buf.copyOf(offset)
    }
  }
}
