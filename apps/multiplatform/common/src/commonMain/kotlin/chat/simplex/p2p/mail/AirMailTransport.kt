package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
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
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.io.File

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
  val socksPort: Int = 20808
)

data class FetchedMailItem(
  val uid: Long,
  val envelope: AirMailOuterEnvelope,
  val attachmentBlobFile: File? = null,
  val attachmentBlobName: String? = null
)


object AirMailTransport {
  private const val CONNECT_TIMEOUT_MS = 12_000
  private const val READ_TIMEOUT_MS = 15_000
  private val UID_REGEX = Regex("\\b\\d+\\b")
  private val LITERAL_REGEX = Regex("\\{(\\d+)\\}$")
  private val BLOB_START_MARKER = "-----BEGIN AIRMAIL BLOB:"
  private val BLOB_END_MARKER = "-----END AIRMAIL BLOB-----"

  fun sendEnvelopeWithBlob(
    cfg: AirMailAccountConfig,
    toEmail: String,
    envelope: AirMailOuterEnvelope,
    blobName: String?,
    encryptedBlobFile: File?
  ) {
    if (blobName.isNullOrBlank() || encryptedBlobFile == null || !encryptedBlobFile.exists()) {
      sendEnvelope(cfg, toEmail, envelope)
      return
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
          if (!resp.startsWith(expectedPrefix)) error("SMTP error (expected $expectedPrefix): $resp")
          return
        }
      }

      expectCode("220")
      writeLine("EHLO airmail.local")
      expectCode("250")

      if (!cfg.smtpImplicitTls) {
        writeLine("STARTTLS")
        expectCode("220")
        activeSock = wrapTls(activeSock, cfg.smtpHost, cfg.smtpPort)
        reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
        out = BufferedOutputStream(activeSock.getOutputStream())
        writeLine("EHLO airmail.local")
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
      val msgId = "<${UUID.randomUUID()}@${cfg.email.substringAfter("@", "airmail.local")}>"
      val boundary = "AM_BND_${UUID.randomUUID().toString().replace("-", "")}"
      val armored = AirMailCryptoEngine.armorEnvelope(envelope)

      writeLine("From: <${cfg.email}>")
      writeLine("To: <$toEmail>")
      writeLine("Date: ${dateFmt.format(Date())}")
      writeLine("Message-ID: $msgId")
      writeLine("Subject: Ref [AM:${envelope.blindTag}]")
      writeLine("MIME-Version: 1.0")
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

      // Stream encrypted file into 72-char Base64 lines without loading the whole file into memory
      val enc = Base64.getEncoder()
      BufferedInputStream(encryptedBlobFile.inputStream(), 54 * 1024).use { fis ->
        val chunk = ByteArray(54 * 1024) // divisible by 3 -> clean Base64 chunks with no mid-stream padding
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
      writeLine(".")
      expectCode("250")

      runCatching {
        writeLine("QUIT")
        out.flush()
      }
    } finally {
      runCatching { activeSock.close() }
      runCatching { raw.close() }
    }
  }

  /**
   * Extracts an optional encrypted AirMail binary blob from a fetched IMAP message body.
   */
  fun extractBlobFromBody(rawBody: String, targetDir: File): Pair<String, File>? {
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

  // =====================================================================
  // SMTP SENDER (SMTPS 465 + STARTTLS 587)
  // =====================================================================

  fun sendEnvelope(
    cfg: AirMailAccountConfig,
    toEmail: String,
    envelope: AirMailOuterEnvelope
  ) {
    val raw = openRawSocket(cfg, cfg.smtpHost, cfg.smtpPort)
    var activeSock: Socket = if (cfg.smtpImplicitTls) wrapTls(raw, cfg.smtpHost, cfg.smtpPort) else raw

    try {
      var reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
      var out = BufferedOutputStream(activeSock.getOutputStream())

      fun writeLine(line: String) {
        out.write((line + "\r\n").toByteArray(StandardCharsets.UTF_8))
        out.flush()
      }

      fun expectCode(expectedPrefix: String) {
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
      writeLine("EHLO airmail.local")
      expectCode("250")

      if (!cfg.smtpImplicitTls) {
        writeLine("STARTTLS")
        expectCode("220")
        activeSock = wrapTls(activeSock, cfg.smtpHost, cfg.smtpPort)
        reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
        out = BufferedOutputStream(activeSock.getOutputStream())
        writeLine("EHLO airmail.local")
        expectCode("250")
      }

      val b64User = Base64.getEncoder().encodeToString(cfg.username.toByteArray(StandardCharsets.UTF_8))
      val b64Pass = Base64.getEncoder().encodeToString(cfg.appPassword.toByteArray(Charsets.UTF_8))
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
      val msgId = "<${UUID.randomUUID()}@${cfg.email.substringAfter("@", "airmail.local")}>"
      val armored = AirMailCryptoEngine.armorEnvelope(envelope)
      val subject = "Ref [AM:${envelope.blindTag}]"

      val bodyBuilder = StringBuilder().apply {
        append("From: <${cfg.email}>\r\n")
        append("To: <$toEmail>\r\n")
        append("Date: ${dateFmt.format(Date())}\r\n")
        append("Message-ID: $msgId\r\n")
        append("Subject: $subject\r\n")
        append("MIME-Version: 1.0\r\n")
        append("Content-Type: text/plain; charset=UTF-8\r\n")
        append("Content-Transfer-Encoding: 7bit\r\n")
        append("\r\n")
        // RFC 5321 dot-stuffing
        for (line in armored.split("\r\n")) {
          if (line.startsWith(".")) append(".")
          append(line).append("\r\n")
        }
        append(".\r\n")
      }
      out.write(bodyBuilder.toString().toByteArray(StandardCharsets.UTF_8))
      out.flush()
      expectCode("250")

      runCatching { writeLine("QUIT") }
    } finally {
      runCatching { activeSock.close() }
      runCatching { raw.close() }
    }
  }

  // =====================================================================
  // IMAP RECEIVER (IMAPS 993)
  // =====================================================================

  fun fetchIncomingEnvelopes(
    cfg: AirMailAccountConfig,
    knownProcessedUids: Set<Long>,
    onProcessedUidAck: (Long) -> Unit
  ): List<FetchedMailItem> {
    val raw = openRawSocket(cfg, cfg.imapHost, cfg.imapPort)
    val ssl = wrapTls(raw, cfg.imapHost, cfg.imapPort)
    val results = mutableListOf<FetchedMailItem>()
    var tagCounter = 1

    try {
      val reader = LineByteReader(BufferedInputStream(ssl.getInputStream()))
      val out = BufferedOutputStream(ssl.getOutputStream())

      fun nextTag(): String = "A%03d".format(tagCounter++)

      fun sendCmd(cmd: String): Pair<String, List<String>> {
        val tag = nextTag()
        out.write("$tag $cmd\r\n".toByteArray(StandardCharsets.UTF_8))
        out.flush()
        val lines = mutableListOf<String>()
        while (true) {
          val line = reader.readLineAscii() ?: error("IMAP unexpected EOF")
          val litMatch = LITERAL_REGEX.find(line)
          if (litMatch != null) {
            val size = litMatch.groupValues[1].toIntOrNull() ?: 0
            val litBytes = if (size > 0) reader.readExactBytes(size) else ByteArray(0)
            lines.add(line)
            lines.add(String(litBytes, StandardCharsets.UTF_8))
            continue
          }
          if (line.startsWith("$tag ")) {
            if (!line.startsWith("$tag OK", ignoreCase = true)) {
              error("IMAP command failed ($cmd): $line")
            }
            return line to lines
          }
          lines.add(line)
        }
      }

      // Greeting
      reader.readLineAscii() ?: error("IMAP no greeting")

      sendCmd("LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}")
      sendCmd("SELECT \"INBOX\"")

      // Fast server-side search for AirMessage Mail packets only
      val (_, searchLines) = sendCmd("UID SEARCH SUBJECT \"[AM:\"")
      val candidateUids = mutableListOf<Long>()
      for (line in searchLines) {
        if (line.startsWith("* SEARCH", ignoreCase = true)) {
          UID_REGEX.findAll(line.substring(8)).forEach { m ->
            m.value.toLongOrNull()?.let { uid ->
              if (uid !in knownProcessedUids) candidateUids.add(uid)
            }
          }
        }
      }

      var deletedAny = false
      for (uid in candidateUids.sorted()) {
        val (_, fetchLines) = sendCmd("UID FETCH $uid BODY.PEEK[TEXT]")
        val combinedBody = fetchLines.joinToString("\n")
       val envelope = AirMailCryptoEngine.unarmorEnvelope(combinedBody)
        if (envelope != null) {
          val extractedBlob = if (blobDir != null) extractBlobFromBody(combinedBody, blobDir) else null
          results.add(
            FetchedMailItem(
              uid = uid,
              envelope = envelope,
              attachmentBlobFile = extractedBlob?.second,
              attachmentBlobName = extractedBlob?.first
            )
          )
          results.add(FetchedMailItem(uid, envelope))
          onProcessedUidAck(uid)
          runCatching {
            val flags = if (cfg.deleteProcessedMail) "(\\Seen \\Deleted)" else "(\\Seen)"
            sendCmd("UID STORE $uid +FLAGS.SILENT $flags")
            if (cfg.deleteProcessedMail) deletedAny = true
          }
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

  /**
   * Quick connectivity & credential check for the account setup screen.
   */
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
