package chat.simplex.p2p.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
import java.util.zip.Deflater
import java.util.zip.Inflater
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
  val stealthMode: AirMailStealthMode = AirMailStealthMode.OFF
)

data class FetchedMailItem(
  val uid: Long,
  val envelope: AirMailOuterEnvelope,
  val attachmentBlobFile: File? = null,
  val attachmentBlobName: String? = null,
  val folder: String = "INBOX",
  val uidValidity: Long = 0L
) {
  val mailKey: String get() = "$folder:$uidValidity:$uid"
}

object AirMailTransport {
  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 30_000
  private const val RECENT_SCAN_LIMIT = 35
  private const val MAX_STEALTH_L1_ENVELOPE_BYTES = 512 * 1024
  private const val BLOB_START_MARKER = "-----BEGIN AIRMAIL BLOB:"
  private const val BLOB_END_MARKER = "-----END AIRMAIL BLOB-----"

  private val stealthJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val UID_REGEX = Regex("\\b\\d+\\b")
  private val UID_FIELD_REGEX = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE)
  private val EXISTS_REGEX = Regex("^\\*\\s+(\\d+)\\s+EXISTS\\b", RegexOption.IGNORE_CASE)
  private val UIDVALIDITY_REGEX = Regex("\\[UIDVALIDITY\\s+(\\d+)\\]", RegexOption.IGNORE_CASE)
  private val LITERAL_REGEX = Regex("\\{(\\d+)\\}\\s*$")
  private val BOUNDARY_REGEX = Regex("boundary\\s*=\\s*(?:\"([^\"]+)\"|([^\\s;]+))", RegexOption.IGNORE_CASE)
  private val FILENAME_REGEX = Regex("(?:filename|name)\\s*=\\s*(?:\"([^\"]+)\"|([^\\s;]+))", RegexOption.IGNORE_CASE)

  private val PNG_MAGIC = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
  )

  private val SPAM_FOLDER_NAMES = setOf(
    "spam",
    "junk",
    "junk email",
    "junk e-mail",
    "[gmail]/spam",
    "bulk",
    "bulk mail",
    "&bceepwqwbdw-" // IMAP modified UTF-7 for "Спам"
  )

  private val ignoredNonAirMailKeys = ConcurrentHashMap.newKeySet<String>()
  @Volatile private var lastScannedAccount: String = ""

  private data class ImapLiteral(
    val beforeLine: String,
    val bytes: ByteArray,
    var afterLine: String = ""
  )

  private data class ImapResponse(
    val statusLine: String,
    val lines: List<String>,
    val literals: List<ImapLiteral>
  ) {
    fun largestLiteralAsString(): String? =
      literals.maxByOrNull { it.bytes.size }?.let { String(it.bytes, StandardCharsets.UTF_8) }
  }

  private data class MimeLeafPart(
    val contentType: String,
    val fileName: String?,
    val base64Body: String
  )

  private fun isLocalSocksReachable(host: String, port: Int): Boolean = runCatching {
    Socket().use { s ->
      s.connect(InetSocketAddress(host, port), 400)
      true
    }
  }.getOrDefault(false)

  private fun openRawSocket(cfg: AirMailAccountConfig, host: String, port: Int): Socket {
    val useProxy = cfg.useSocksProxy && isLocalSocksReachable(cfg.socksHost, cfg.socksPort)
    val sock = if (useProxy) {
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

  private fun safeWorkDir(provided: File?, subName: String): File {
    val dir = if (provided != null) {
      File(provided, subName)
    } else {
      File(System.getProperty("java.io.tmpdir", "."), subName)
    }
    dir.mkdirs()
    return dir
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
    threadMessageId: String? = null,
    workDir: File? = null,
    stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF,
    senderDisplayName: String = ""
  ) {
    val txDir = safeWorkDir(workDir, "airmail_tx")
    val hasBlob = !blobName.isNullOrBlank() && encryptedBlobFile != null && encryptedBlobFile.exists()
    var tempStealthZip: File? = null

    val raw = openRawSocket(cfg, cfg.smtpHost, cfg.smtpPort)
    var activeSock: Socket = if (cfg.smtpImplicitTls) wrapTls(raw, cfg.smtpHost, cfg.smtpPort) else raw

    try {
      var reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
      var out = BufferedOutputStream(activeSock.getOutputStream())

      fun writeLine(line: String) {
        out.write((line + "\r\n").toByteArray(StandardCharsets.UTF_8))
      }

      fun writeBase64Bytes(bytes: ByteArray) {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        var pos = 0
        while (pos < b64.length) {
          val end = minOf(pos + 76, b64.length)
          writeLine(b64.substring(pos, end))
          pos = end
        }
      }

      fun writeBase64File(file: File) {
        val enc = Base64.getEncoder()
        BufferedInputStream(file.inputStream(), 57 * 1024).use { fis ->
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
      }

      fun writeTextMimePart(mimeType: String, content: String) {
        val pureAscii = content.all { it.code in 0..127 }
        writeLine("Content-Type: $mimeType; charset=UTF-8")
        if (pureAscii) {
          writeLine("Content-Transfer-Encoding: 7bit")
          writeLine("")
          for (line in content.replace("\r\n", "\n").split('\n')) {
            writeLine(if (line.startsWith(".")) ".$line" else line)
          }
        } else {
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          writeBase64Bytes(content.toByteArray(StandardCharsets.UTF_8))
        }
      }

      fun expectCode(expectedPrefix: String): List<String> {
        out.flush()
        val respLines = mutableListOf<String>()
        while (true) {
          val resp = reader.readLineAscii() ?: error("SMTP unexpected EOF")
          respLines.add(resp)
          if (resp.length >= 4 && resp[3] == '-') continue
          if (!resp.startsWith(expectedPrefix)) {
            error("SMTP error (expected $expectedPrefix): $resp")
          }
          return respLines
        }
      }

      expectCode("220")
      val senderDomain = cfg.email.substringAfter("@", "localhost").ifBlank { "localhost" }
      writeLine("EHLO $senderDomain")
      var ehloLines = expectCode("250")

      if (!cfg.smtpImplicitTls) {
        writeLine("STARTTLS")
        expectCode("220")
        activeSock = wrapTls(activeSock, cfg.smtpHost, cfg.smtpPort)
        reader = LineByteReader(BufferedInputStream(activeSock.getInputStream()))
        out = BufferedOutputStream(activeSock.getOutputStream())
        writeLine("EHLO $senderDomain")
        ehloLines = expectCode("250")
      }

      val authCaps = ehloLines.joinToString(" ").uppercase(Locale.US)
      if (authCaps.contains("PLAIN")) {
        val plainRaw = "\u0000${cfg.username}\u0000${cfg.appPassword}".toByteArray(StandardCharsets.UTF_8)
        val b64Plain = Base64.getEncoder().encodeToString(plainRaw)
        writeLine("AUTH PLAIN $b64Plain")
        expectCode("235")
      } else {
        val b64User = Base64.getEncoder().encodeToString(cfg.username.toByteArray(StandardCharsets.UTF_8))
        val b64Pass = Base64.getEncoder().encodeToString(cfg.appPassword.toByteArray(StandardCharsets.UTF_8))
        writeLine("AUTH LOGIN")
        expectCode("334")
        writeLine(b64User)
        expectCode("334")
        writeLine(b64Pass)
        expectCode("235")
      }

      writeLine("MAIL FROM:<${cfg.email}>")
      expectCode("250")
      writeLine("RCPT TO:<$toEmail>")
      expectCode("250")
      writeLine("DATA")
      expectCode("354")

      val dateFmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
      }
      val isReply = subjectPrefix.startsWith("Re:", ignoreCase = true)

      if (stealthPreset == AirMailStealthPreset.STEALTH_L1) {
        // Stealth L1: zero custom X-* headers, zero "ref.am." tags, natural multipart/mixed + alternative + valid PNG
        val packedEnvelope = packStealthL1Envelope(envelope)
        val seed = threadMessageId ?: toEmail
        val cover = AirMailStealthL1.buildCoverMail(
          sessionId = seed,
          senderEmail = cfg.email,
          senderName = senderDisplayName,
          isReply = isReply,
          envelopeBytes = packedEnvelope
        )
        val cleanSubject = subjectPrefix.replace("\r", " ").replace("\n", " ").trim().ifBlank { cover.subject }
        val cleanThread = threadMessageId?.trim()?.trim('<', '>')?.takeIf { it.isNotBlank() }
        val messageId = if (!isReply && cleanThread != null) cleanThread else cover.messageId

        val outerBoundary = "----=_Part_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val altBoundary = "----=_Alt_${UUID.randomUUID().toString().replace("-", "").take(20)}"

        writeLine("From: ${formatFromHeader(senderDisplayName, cfg.email)}")
        writeLine("To: <$toEmail>")
        writeLine("Date: ${dateFmt.format(Date())}")
        writeLine("Message-ID: <$messageId>")
        if (isReply && cleanThread != null) {
          writeLine("In-Reply-To: <$cleanThread>")
          writeLine("References: <$cleanThread>")
        }
        writeLine("Subject: ${encodeHeaderIfNeeded(cleanSubject)}")
        writeLine("MIME-Version: 1.0")
        writeLine("Content-Type: multipart/mixed; boundary=\"$outerBoundary\"")
        writeLine("")

        // Part 1: Natural multipart/alternative (plain + HTML)
        writeLine("--$outerBoundary")
        writeLine("Content-Type: multipart/alternative; boundary=\"$altBoundary\"")
        writeLine("")
        writeLine("--$altBoundary")
        writeTextMimePart("text/plain", cover.plainBody)
        writeLine("")
        writeLine("--$altBoundary")
        writeTextMimePart("text/html", cover.htmlBody)
        writeLine("")
        writeLine("--$altBoundary--")
        writeLine("")

        // Part 2: Valid procedural PNG carrying encrypted FLEX Q1 envelope in zTXt
        writeLine("--$outerBoundary")
        writeLine("Content-Type: ${cover.carrierMimeType}; name=\"${cover.carrierFileName}\"")
        writeLine("Content-Disposition: attachment; filename=\"${cover.carrierFileName}\"")
        writeLine("Content-Transfer-Encoding: base64")
        writeLine("")
        writeBase64Bytes(cover.carrierPngBytes)
        writeLine("")

        // Part 3 (optional): Attachment blob wrapped in a valid STORED ZIP
        if (hasBlob) {
          val (zipName, zipFile) = AirMailStealthL1.wrapBlobAsStealthZip(encryptedBlobFile!!, txDir)
          tempStealthZip = zipFile
          writeLine("--$outerBoundary")
          writeLine("Content-Type: application/zip; name=\"$zipName\"")
          writeLine("Content-Disposition: attachment; filename=\"$zipName\"")
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          writeBase64File(zipFile)
          writeLine("")
        }

        writeLine("--$outerBoundary--")
      } else {
        // Default OFF mode: direct classic FLEX Q1 transport
        val msgId = "<${UUID.randomUUID()}@$senderDomain>"
        val refTag = "ref.am.${envelope.blindTag}@$senderDomain"

        writeLine("From: <${cfg.email}>")
        writeLine("To: <$toEmail>")
        writeLine("Date: ${dateFmt.format(Date())}")
        writeLine("Message-ID: $msgId")
        writeLine("X-AM-Tag: ${envelope.blindTag}")

        if (!threadMessageId.isNullOrBlank()) {
          val cleanThread = threadMessageId.trim().trim('<', '>')
          writeLine("In-Reply-To: <$cleanThread>")
          writeLine("References: <$cleanThread> <$refTag>")
        } else {
          writeLine("References: <$refTag>")
        }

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
      tempStealthZip?.let { runCatching { it.delete() } }
      runCatching { activeSock.close() }
      runCatching { raw.close() }
    }
  }

  /**
   * Scans INBOX and Spam/Junk folder in a single IMAP session.
   * Uses two-phase acknowledgment via [onItemReady]: an email is only marked Seen/Deleted
   * after the caller successfully decrypts and persists it.
   */
  suspend fun fetchIncomingEnvelopes(
    cfg: AirMailAccountConfig,
    knownProcessedUids: Set<Long>,
    knownProcessedKeys: Set<String> = emptySet(),
    blobDir: File? = null,
    onItemReady: suspend (FetchedMailItem) -> Boolean,
    onDiagnostic: (String) -> Unit = {}
  ): Int {
    if (!lastScannedAccount.equals(cfg.email, ignoreCase = true)) {
      ignoredNonAirMailKeys.clear()
      lastScannedAccount = cfg.email
    } else if (ignoredNonAirMailKeys.size > 4000) {
      ignoredNonAirMailKeys.clear()
    }

    val raw = openRawSocket(cfg, cfg.imapHost, cfg.imapPort)
    val ssl = wrapTls(raw, cfg.imapHost, cfg.imapPort)
    var processedCount = 0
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
        val literals = mutableListOf<ImapLiteral>()
        var pendingAfterLiteral: ImapLiteral? = null

        while (true) {
          val line = reader.readLineAscii() ?: error("IMAP unexpected EOF")
          if (pendingAfterLiteral != null) {
            pendingAfterLiteral.afterLine = line
            pendingAfterLiteral = null
          }
          val litMatch = LITERAL_REGEX.find(line)
          if (litMatch != null) {
            val size = litMatch.groupValues[1].toIntOrNull() ?: 0
            val litBytes = if (size > 0) reader.readExactBytes(size) else ByteArray(0)
            lines.add(line)
            val litObj = ImapLiteral(beforeLine = line, bytes = litBytes)
            literals.add(litObj)
            pendingAfterLiteral = litObj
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

      fun discoverFoldersToScan(): List<String> {
        val folders = linkedSetOf("INBOX")
        runCatching {
          val listResp = sendCmd("LIST \"\" \"*\"")
          for (line in listResp.lines) {
            if (!line.startsWith("* LIST ", ignoreCase = true)) continue
            val closeParen = line.indexOf(')')
            if (closeParen < 0) continue
            val flags = line.substring(0, closeParen + 1).lowercase(Locale.US)
            if (flags.contains("\\noselect")) continue

            val rest = line.substring(closeParen + 1).trim()
            val folderName = extractImapListFolderName(rest) ?: continue
            if (folderName.equals("INBOX", ignoreCase = true)) continue

            val isJunk = flags.contains("\\junk") ||
              flags.contains("\\spam") ||
              folderName.lowercase(Locale.US) in SPAM_FOLDER_NAMES
            if (isJunk) {
              folders.add(folderName)
              if (folders.size >= 2) break
            }
          }
        }
        return folders.toList()
      }

      reader.readLineAscii() ?: error("IMAP no greeting")
      sendCmd("LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}")

      val folders = discoverFoldersToScan()
      val effectiveBlobDir = safeWorkDir(blobDir, "airmail_rx")
      val scanSummary = mutableListOf<String>()

      for (folder in folders) {
        val selectResp = runCatching { sendCmd("SELECT ${imapQuote(folder)}") }.getOrNull() ?: continue

        var existsCount = 0
        var uidValidity = 0L
        for (line in selectResp.lines) {
          EXISTS_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { existsCount = it }
          UIDVALIDITY_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { uidValidity = it }
        }
        if (existsCount <= 0) {
          scanSummary.add("$folder(0)")
          continue
        }

        fun isAlreadyKnown(uid: Long): Boolean {
          val key = "$folder:$uidValidity:$uid"
          if (key in knownProcessedKeys) return true
          if (folder.equals("INBOX", ignoreCase = true) && uid in knownProcessedUids) return true
          val ignKey = "${cfg.email.lowercase(Locale.US)}|$key"
          return ignKey in ignoredNonAirMailKeys
        }

        val candidateUids = linkedSetOf<Long>()

        // 1. Targeted fast searches for OFF / legacy messages
        runCatching {
          parseSearchUids(sendCmd("UID SEARCH HEADER References \"ref.am.\"")).forEach { uid ->
            if (!isAlreadyKnown(uid)) candidateUids.add(uid)
          }
        }
        runCatching {
          parseSearchUids(sendCmd("UID SEARCH SUBJECT \"[AM:\"")).forEach { uid ->
            if (!isAlreadyKnown(uid)) candidateUids.add(uid)
          }
        }

        // 2. O(1) recent window header scan (covers Stealth L1, legacy stealth, and OFF)
        val startSeq = (existsCount - RECENT_SCAN_LIMIT + 1).coerceAtLeast(1)
        runCatching {
          val hdrResp = sendCmd(
            "FETCH $startSeq:$existsCount (UID BODY.PEEK[HEADER.FIELDS (SUBJECT REFERENCES X-AM-TAG CONTENT-TYPE)])"
          )
          for (lit in hdrResp.literals) {
            val uid = UID_FIELD_REGEX.find(lit.beforeLine)?.groupValues?.get(1)?.toLongOrNull()
              ?: UID_FIELD_REGEX.find(lit.afterLine)?.groupValues?.get(1)?.toLongOrNull()
              ?: continue
            if (uid in candidateUids || isAlreadyKnown(uid)) continue

            val hdrText = String(lit.bytes, StandardCharsets.UTF_8)
            val looksRelevant = hdrText.contains("ref.am.", ignoreCase = true) ||
              hdrText.contains("x-am-tag", ignoreCase = true) ||
              hdrText.contains("[AM:", ignoreCase = true) ||
              hdrText.contains("multipart/mixed", ignoreCase = true) ||
              hdrText.contains("multipart/related", ignoreCase = true) ||
              hdrText.contains("application/pdf", ignoreCase = true) ||
              hdrText.contains("application/zip", ignoreCase = true) ||
              hdrText.contains("image/png", ignoreCase = true)

            if (looksRelevant) {
              candidateUids.add(uid)
            } else {
              ignoredNonAirMailKeys.add("${cfg.email.lowercase(Locale.US)}|$folder:$uidValidity:$uid")
            }
          }
        }

        var deletedAny = false
        var folderNew = 0

        for (uid in candidateUids.sorted()) {
          val fetchResp = runCatching { sendCmd("UID FETCH $uid BODY.PEEK[]") }.getOrNull() ?: continue
          val rawMessage = fetchResp.largestLiteralAsString() ?: fetchResp.lines.joinToString("\n")
          val extracted = extractFetchedItem(uid, folder, uidValidity, rawMessage, effectiveBlobDir)

          if (extracted == null) {
            ignoredNonAirMailKeys.add("${cfg.email.lowercase(Locale.US)}|$folder:$uidValidity:$uid")
            continue
          }

          val accepted = try {
            onItemReady(extracted)
          } finally {
            extracted.attachmentBlobFile?.let { runCatching { it.delete() } }
          }

          if (accepted) {
            processedCount++
            folderNew++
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
        scanSummary.add("$folder($existsCount/$folderNew)")
      }

      onDiagnostic(scanSummary.joinToString(" "))
      runCatching { sendCmd("LOGOUT") }
    } finally {
      runCatching { ssl.close() }
      runCatching { raw.close() }
    }

    return processedCount
  }

  private fun extractFetchedItem(
    uid: Long,
    folder: String,
    uidValidity: Long,
    rawMessage: String,
    blobDir: File
  ): FetchedMailItem? {
    // 1. Stealth L1 (procedural PNG zTXt carrier + optional STORED ZIP attachment)
    extractStealthL1FromRawMessage(uid, folder, uidValidity, rawMessage, blobDir)?.let { return it }

    // 2. Legacy Stealth PDF / PNG / ZIP container
    val stealthMail = AirMailStealth.extractFromRawBody(rawMessage, blobDir)
    if (stealthMail != null) {
      return FetchedMailItem(
        uid = uid,
        envelope = stealthMail.envelope,
        attachmentBlobFile = stealthMail.attachmentBlobFile,
        attachmentBlobName = stealthMail.attachmentBlobName,
        folder = folder,
        uidValidity = uidValidity
      )
    }

    // 3. Classic OFF armor (plain, Quoted-Printable, or Base64 text/plain)
    val classicEnv = AirMailCryptoEngine.unarmorEnvelope(rawMessage)
      ?: AirMailCryptoEngine.unarmorEnvelope(decodeQuotedPrintableSoft(rawMessage))
      ?: extractClassicArmorFromBase64TextPart(rawMessage)

    if (classicEnv != null) {
      val classicBlob = extractBlobFromBody(rawMessage, blobDir)
      return FetchedMailItem(
        uid = uid,
        envelope = classicEnv,
        attachmentBlobFile = classicBlob?.second,
        attachmentBlobName = classicBlob?.first,
        folder = folder,
        uidValidity = uidValidity
      )
    }
    return null
  }

  private fun extractStealthL1FromRawMessage(
    uid: Long,
    folder: String,
    uidValidity: Long,
    rawMessage: String,
    blobDir: File
  ): FetchedMailItem? {
    val leafParts = mutableListOf<MimeLeafPart>()
    collectBase64LeafParts(rawMessage, leafParts, depth = 0)
    if (leafParts.isEmpty()) return null

    var foundEnvelope: AirMailOuterEnvelope? = null
    var carrierIndex = -1
    val decodedParts = ArrayList<Pair<MimeLeafPart, ByteArray>>(leafParts.size)

    for (i in leafParts.indices) {
      val part = leafParts[i]
      val bytes = runCatching { Base64.getMimeDecoder().decode(part.base64Body) }.getOrNull() ?: continue
      decodedParts.add(part to bytes)
      if (foundEnvelope == null && isPngBytes(bytes)) {
        val rawPayload = AirMailStealthL1.tryExtractPayloadFromPng(bytes)
        if (rawPayload != null) {
          val env = unpackStealthL1Envelope(rawPayload)
          if (env != null) {
            foundEnvelope = env
            carrierIndex = decodedParts.lastIndex
          }
        }
      }
    }

    val envelope = foundEnvelope ?: return null

    var blobFile: File? = null
    var blobName: String? = null
    for (i in decodedParts.indices) {
      if (i == carrierIndex) continue
      val (part, bytes) = decodedParts[i]
      val ct = part.contentType.lowercase(Locale.US)
      if (ct.startsWith("text/")) continue
      if (bytes.isEmpty()) continue

      blobDir.mkdirs()
      val safeName = (part.fileName ?: "blob_${System.currentTimeMillis()}.bin")
        .replace(Regex("[^a-zA-Z0-9._-]"), "_")
      val dest = File(blobDir, "stl1_rx_${uid}_$safeName")
      runCatching {
        dest.writeBytes(bytes)
        blobFile = dest
        blobName = part.fileName ?: safeName
      }
      if (blobFile != null) break
    }

    return FetchedMailItem(
      uid = uid,
      envelope = envelope,
      attachmentBlobFile = blobFile,
      attachmentBlobName = blobName,
      folder = folder,
      uidValidity = uidValidity
    )
  }

  private fun collectBase64LeafParts(rawPart: String, out: MutableList<MimeLeafPart>, depth: Int) {
    if (depth > 6) return
    val sepIdxCrlf = rawPart.indexOf("\r\n\r\n")
    val sepIdxLf = rawPart.indexOf("\n\n")
    val (headerBlock, bodyBlock) = when {
      sepIdxCrlf >= 0 && (sepIdxLf < 0 || sepIdxCrlf < sepIdxLf) ->
        rawPart.substring(0, sepIdxCrlf) to rawPart.substring(sepIdxCrlf + 4)
      sepIdxLf >= 0 ->
        rawPart.substring(0, sepIdxLf) to rawPart.substring(sepIdxLf + 2)
      else -> return
    }

    val unfolded = headerBlock
      .replace("\r\n", "\n")
      .replace(Regex("\n[ \t]+"), " ")

    var contentType = ""
    var transferEncoding = ""
    var contentDisposition = ""

    for (line in unfolded.split('\n')) {
      val colon = line.indexOf(':')
      if (colon <= 0) continue
      val name = line.substring(0, colon).trim().lowercase(Locale.US)
      val value = line.substring(colon + 1).trim()
      when (name) {
        "content-type" -> contentType = value
        "content-transfer-encoding" -> transferEncoding = value
        "content-disposition" -> contentDisposition = value
      }
    }

    if (contentType.startsWith("multipart/", ignoreCase = true)) {
      val match = BOUNDARY_REGEX.find(contentType) ?: return
      val boundary = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
      if (boundary.isEmpty()) return

      val delimiter = "--$boundary"
      var searchPos = bodyBlock.indexOf(delimiter)
      while (searchPos >= 0) {
        val afterDelim = searchPos + delimiter.length
        if (afterDelim + 1 < bodyBlock.length && bodyBlock[afterDelim] == '-' && bodyBlock[afterDelim + 1] == '-') {
          break // closing boundary
        }
        val partStart = when {
          bodyBlock.startsWith("\r\n", afterDelim) -> afterDelim + 2
          bodyBlock.startsWith("\n", afterDelim) -> afterDelim + 1
          else -> afterDelim
        }
        val nextDelim = bodyBlock.indexOf(delimiter, partStart)
        if (nextDelim < 0) break
        val childPart = bodyBlock.substring(partStart, nextDelim).trimEnd('\r', '\n')
        collectBase64LeafParts(childPart, out, depth + 1)
        searchPos = nextDelim
      }
      return
    }

    if (transferEncoding.contains("base64", ignoreCase = true)) {
      val fnMatch = FILENAME_REGEX.find(contentDisposition) ?: FILENAME_REGEX.find(contentType)
      val fileName = fnMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
      val trimmedBody = bodyBlock.trim()
      if (trimmedBody.isNotEmpty()) {
        out.add(MimeLeafPart(contentType = contentType, fileName = fileName, base64Body = trimmedBody))
      }
    }
  }

  private fun isPngBytes(bytes: ByteArray): Boolean {
    if (bytes.size < PNG_MAGIC.size) return false
    for (i in PNG_MAGIC.indices) {
      if (bytes[i] != PNG_MAGIC[i]) return false
    }
    return true
  }

  private fun packStealthL1Envelope(envelope: AirMailOuterEnvelope): ByteArray {
    val jsonBytes = stealthJson.encodeToString(AirMailOuterEnvelope.serializer(), envelope)
      .toByteArray(StandardCharsets.UTF_8)
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
    try {
      deflater.setInput(jsonBytes)
      deflater.finish()
      val out = ByteArrayOutputStream(jsonBytes.size)
      val buf = ByteArray(4096)
      while (!deflater.finished()) {
        val n = deflater.deflate(buf)
        if (n > 0) out.write(buf, 0, n)
      }
      return out.toByteArray()
    } finally {
      deflater.end()
    }
  }

  private fun unpackStealthL1Envelope(bytes: ByteArray): AirMailOuterEnvelope? {
    val decompressed = inflateBounded(bytes, MAX_STEALTH_L1_ENVELOPE_BYTES)
    if (decompressed != null) {
      val s = String(decompressed, StandardCharsets.UTF_8)
      runCatching { stealthJson.decodeFromString(AirMailOuterEnvelope.serializer(), s) }.getOrNull()?.let { return it }
      AirMailCryptoEngine.unarmorEnvelope(s)?.let { return it }
    }
    val rawStr = String(bytes, StandardCharsets.UTF_8)
    runCatching { stealthJson.decodeFromString(AirMailOuterEnvelope.serializer(), rawStr) }.getOrNull()?.let { return it }
    return AirMailCryptoEngine.unarmorEnvelope(rawStr)
  }

  private fun inflateBounded(input: ByteArray, maxBytes: Int): ByteArray? {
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
      out.toByteArray().takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
      null
    } finally {
      inflater.end()
    }
  }

  private fun formatFromHeader(displayName: String, email: String): String {
    val clean = displayName.replace(Regex("[\\r\\n\"<>]"), " ").trim()
    if (clean.isEmpty()) return "<$email>"
    return if (clean.all { it.code in 32..126 }) {
      "\"$clean\" <$email>"
    } else {
      val b64 = Base64.getEncoder().encodeToString(clean.toByteArray(StandardCharsets.UTF_8))
      "=?UTF-8?B?$b64?= <$email>"
    }
  }

  private fun encodeHeaderIfNeeded(value: String): String {
    val clean = value.replace("\r", " ").replace("\n", " ").trim()
    return if (clean.all { it.code in 32..126 }) {
      clean
    } else {
      val b64 = Base64.getEncoder().encodeToString(clean.toByteArray(StandardCharsets.UTF_8))
      "=?UTF-8?B?$b64?="
    }
  }

  /**
   * Handles providers that re-encode a classic 7bit text/plain AirMail message into Base64.
   */
  private fun extractClassicArmorFromBase64TextPart(rawMessage: String): AirMailOuterEnvelope? {
    if (!rawMessage.contains("base64", ignoreCase = true)) return null
    val lines = rawMessage.split('\n')
    var inB64 = false
    val sb = StringBuilder()
    for (raw in lines) {
      val t = raw.trim()
      if (!inB64) {
        if (t.startsWith("Content-Transfer-Encoding:", ignoreCase = true) && t.contains("base64", ignoreCase = true)) {
          inB64 = true
        }
      } else {
        if (t.isEmpty()) continue
        if (t.startsWith("--")) {
          if (sb.length > 64) {
            val decoded = runCatching { String(Base64.getDecoder().decode(sb.toString()), StandardCharsets.UTF_8) }.getOrNull()
            if (decoded != null) {
              AirMailCryptoEngine.unarmorEnvelope(decoded)?.let { return it }
            }
          }
          sb.setLength(0)
          inB64 = false
        } else if (t.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }) {
          sb.append(t)
        }
      }
    }
    if (sb.length > 64) {
      val decoded = runCatching { String(Base64.getDecoder().decode(sb.toString()), StandardCharsets.UTF_8) }.getOrNull()
      if (decoded != null) {
        return AirMailCryptoEngine.unarmorEnvelope(decoded)
      }
    }
    return null
  }

  private fun extractImapListFolderName(afterFlags: String): String? {
    val trimmed = afterFlags.trim()
    val afterDelim = when {
      trimmed.startsWith("\"") -> {
        val endQuote = trimmed.indexOf('"', 1)
        if (endQuote < 0) return null
        trimmed.substring(endQuote + 1).trim()
      }
      trimmed.startsWith("NIL", ignoreCase = true) -> trimmed.substring(3).trim()
      else -> {
        val sp = trimmed.indexOf(' ')
        if (sp < 0) return null
        trimmed.substring(sp + 1).trim()
      }
    }
    if (afterDelim.isEmpty()) return null
    return if (afterDelim.startsWith("\"") && afterDelim.endsWith("\"") && afterDelim.length >= 2) {
      afterDelim.substring(1, afterDelim.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
    } else {
      afterDelim
    }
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

  /**
   * Verifies both IMAP login and SMTP login so misconfigured outgoing ports/passwords are caught immediately.
   */
  fun verifyAccount(cfg: AirMailAccountConfig): Result<Unit> = runCatching {
    // 1. Verify IMAP
    val rawImap = openRawSocket(cfg, cfg.imapHost, cfg.imapPort)
    val sslImap = wrapTls(rawImap, cfg.imapHost, cfg.imapPort)
    try {
      val reader = LineByteReader(BufferedInputStream(sslImap.getInputStream()))
      val out = BufferedOutputStream(sslImap.getOutputStream())
      reader.readLineAscii() ?: error("No IMAP greeting")
      out.write("A001 LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}\r\n".toByteArray(StandardCharsets.UTF_8))
      out.flush()
      while (true) {
        val line = reader.readLineAscii() ?: error("IMAP EOF during login")
        if (line.startsWith("A001 ")) {
          if (!line.startsWith("A001 OK", ignoreCase = true)) error("IMAP: $line")
          break
        }
      }
      out.write("A002 LOGOUT\r\n".toByteArray(StandardCharsets.UTF_8))
      out.flush()
    } finally {
      runCatching { sslImap.close() }
      runCatching { rawImap.close() }
    }

    // 2. Verify SMTP
    val rawSmtp = openRawSocket(cfg, cfg.smtpHost, cfg.smtpPort)
    var activeSmtp: Socket = if (cfg.smtpImplicitTls) wrapTls(rawSmtp, cfg.smtpHost, cfg.smtpPort) else rawSmtp
    try {
      var reader = LineByteReader(BufferedInputStream(activeSmtp.getInputStream()))
      var out = BufferedOutputStream(activeSmtp.getOutputStream())
      fun writeLine(s: String) = out.write((s + "\r\n").toByteArray(StandardCharsets.UTF_8))
      fun expect(code: String): List<String> {
        out.flush()
        val ls = mutableListOf<String>()
        while (true) {
          val r = reader.readLineAscii() ?: error("SMTP EOF")
          ls.add(r)
          if (r.length >= 4 && r[3] == '-') continue
          if (!r.startsWith(code)) error("SMTP: $r")
          return ls
        }
      }
      expect("220")
      val dom = cfg.email.substringAfter("@", "localhost").ifBlank { "localhost" }
      writeLine("EHLO $dom")
      var ehlo = expect("250")
      if (!cfg.smtpImplicitTls) {
        writeLine("STARTTLS")
        expect("220")
        activeSmtp = wrapTls(activeSmtp, cfg.smtpHost, cfg.smtpPort)
        reader = LineByteReader(BufferedInputStream(activeSmtp.getInputStream()))
        out = BufferedOutputStream(activeSmtp.getOutputStream())
        writeLine("EHLO $dom")
        ehlo = expect("250")
      }
      val caps = ehlo.joinToString(" ").uppercase(Locale.US)
      if (caps.contains("PLAIN")) {
        val p = Base64.getEncoder().encodeToString("\u0000${cfg.username}\u0000${cfg.appPassword}".toByteArray(StandardCharsets.UTF_8))
        writeLine("AUTH PLAIN $p")
        expect("235")
      } else {
        writeLine("AUTH LOGIN")
        expect("334")
        writeLine(Base64.getEncoder().encodeToString(cfg.username.toByteArray(StandardCharsets.UTF_8)))
        expect("334")
        writeLine(Base64.getEncoder().encodeToString(cfg.appPassword.toByteArray(StandardCharsets.UTF_8)))
        expect("235")
      }
      runCatching {
        writeLine("QUIT")
        out.flush()
      }
    } finally {
      runCatching { activeSmtp.close() }
      runCatching { rawSmtp.close() }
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
