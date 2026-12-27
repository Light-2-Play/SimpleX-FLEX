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
  val envelope: AirMailOuterEnvelope
)

object AirMailTransport {
  private const val CONNECT_TIMEOUT_MS = 12_000
  private const val READ_TIMEOUT_MS = 15_000
  private val UID_REGEX = Regex("\\b\\d+\\b")
  private val LITERAL_REGEX = Regex("\\{(\\d+)\\}$")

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
