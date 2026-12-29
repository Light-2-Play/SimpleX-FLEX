package chat.simplex.p2p.mail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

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
  val smtpHost: String = "",
  val smtpPort: Int = 465,
  val smtpImplicitTls: Boolean = true,
  val deleteProcessedMail: Boolean = true,
  val useSocksProxy: Boolean = false,
  val socksHost: String = "127.0.0.1",
  val socksPort: Int = 20808,
  val stealthMode: AirMailStealthMode = AirMailStealthMode.OFF,
  val draftsFolderOverride: String = "",
  val maxChunkBytes: Int = AirMailChunker.DEFAULT_RAW_CHUNK_BYTES,
  val ownDraftTtlHours: Int = 24,
  val strictPeerDraftIsolation: Boolean = true
)

@Serializable
data class AirMailOwnDraftRecord(
  val folder: String,
  val uidValidity: Long = 0L,
  val uid: Long = 0L,
  val messageId: String,
  val createdAtMs: Long = System.currentTimeMillis()
)

data class AppendDraftResult(
  val folder: String,
  val uidValidity: Long,
  val uid: Long,
  val messageId: String,
  val mimeBytes: Long
)

data class DraftOutgoingRequest(
  val entryId: String,
  val envelope: AirMailOuterEnvelope,
  val messageId: String,
  val subjectPrefix: String,
  val threadMessageId: String?,
  val blobName: String?,
  val encryptedBlobFile: File?,
  val stealthPreset: AirMailStealthPreset,
  val senderDisplayName: String,
  val isChunk: Boolean
)

data class FetchedMailItem(
  val uid: Long,
  val envelope: AirMailOuterEnvelope,
  val attachmentBlobFile: File? = null,
  val attachmentBlobName: String? = null,
  val folder: String = "Drafts",
  val uidValidity: Long = 0L,
  val messageId: String? = null
) {
  val mailKey: String get() = "$folder:$uidValidity:$uid"
}

/**
 * Anti-ban rate limiter & quota guard for pure IMAP IDLE + APPEND transport:
 * - Caps LOGIN frequency (prevents brute-force / reconnect-storm bans).
 * - Paces APPEND commands with randomized jitter (separately for chunks vs messages).
 * - Tracks rolling 24h uploaded bytes (protects against Gmail 2.5 GB/day IMAP cap).
 */
internal object AirMailAntiBanGuard {
  private const val MAX_LOGINS_PER_HOUR = 15
  private const val SOFT_APPENDS_PER_HOUR = 120
  private const val DAILY_SOFT_UPLOAD_BYTES = 1_800L * 1024L * 1024L // 1.8 GiB safety margin
  private const val DAILY_HARD_UPLOAD_BYTES = 2_300L * 1024L * 1024L // 2.3 GiB pause threshold

  private val lock = Any()
  private val loginTimestamps = ArrayDeque<Long>()
  private val appendTimestamps = ArrayDeque<Long>()
  private val uploadByteEvents = ArrayDeque<Pair<Long, Long>>()
  private val lastAppendAtMs = AtomicLong(0L)
  private val throttleUntilMs = AtomicLong(0L)

  fun resetThrottle() {
    throttleUntilMs.set(0L)
  }

  fun noteServerThrottle(backoffSec: Long) {
    val until = System.currentTimeMillis() + backoffSec.coerceIn(15L, 900L) * 1000L
    throttleUntilMs.set(maxOf(throttleUntilMs.get(), until))
  }

  fun isThrottleError(msg: String?): Boolean {
    val m = msg?.lowercase(Locale.US).orEmpty()
    return m.contains("throttl") ||
      m.contains("overquota") ||
      m.contains("limit") ||
      m.contains("too many") ||
      m.contains("unavailable") ||
      m.contains("rate") ||
      m.contains("try again") ||
      m.contains("blocked") ||
      m.contains("quota")
  }

  fun isTooBigError(msg: String?): Boolean {
    val m = msg?.lowercase(Locale.US).orEmpty()
    return m.contains("toobig") || m.contains("message size") || m.contains("too large") || m.contains("exceeds")
  }

  fun computeLoginWaitMs(): Long {
    val now = System.currentTimeMillis()
    val throttleWait = (throttleUntilMs.get() - now).coerceAtLeast(0L)
    synchronized(lock) {
      val hourAgo = now - 3_600_000L
      while (loginTimestamps.isNotEmpty() && loginTimestamps.first() < hourAgo) {
        loginTimestamps.removeFirst()
      }
      val loginWait = if (loginTimestamps.size >= MAX_LOGINS_PER_HOUR) {
        ((loginTimestamps.first() + 3_600_000L) - now).coerceAtLeast(15_000L)
      } else {
        0L
      }
      return maxOf(throttleWait, loginWait)
    }
  }

  fun recordLogin() {
    synchronized(lock) {
      loginTimestamps.addLast(System.currentTimeMillis())
    }
  }

  fun computeAppendWaitMs(isChunk: Boolean): Long {
    val now = System.currentTimeMillis()
    val throttleWait = (throttleUntilMs.get() - now).coerceAtLeast(0L)
    synchronized(lock) {
      val hourAgo = now - 3_600_000L
      val dayAgo = now - 86_400_000L
      while (appendTimestamps.isNotEmpty() && appendTimestamps.first() < hourAgo) {
        appendTimestamps.removeFirst()
      }
      while (uploadByteEvents.isNotEmpty() && uploadByteEvents.first().first < dayAgo) {
        uploadByteEvents.removeFirst()
      }

      val dailyBytes = uploadByteEvents.sumOf { it.second }
      val requiredGap = when {
        dailyBytes >= DAILY_HARD_UPLOAD_BYTES -> 60_000L + Random.nextLong(0L, 15_000L)
        dailyBytes >= DAILY_SOFT_UPLOAD_BYTES -> 15_000L + Random.nextLong(0L, 5_000L)
        appendTimestamps.size >= SOFT_APPENDS_PER_HOUR -> 8_000L + Random.nextLong(0L, 6_000L)
        isChunk -> 1_400L + Random.nextLong(0L, 1_400L)
        else -> 2_500L + Random.nextLong(0L, 2_000L)
      }
      val last = lastAppendAtMs.get()
      val gapWait = if (last > 0L) ((last + requiredGap) - now).coerceAtLeast(0L) else 0L
      return maxOf(throttleWait, gapWait)
    }
  }

  fun recordAppend(mimeBytes: Long) {
    val now = System.currentTimeMillis()
    lastAppendAtMs.set(now)
    synchronized(lock) {
      appendTimestamps.addLast(now)
      uploadByteEvents.addLast(now to mimeBytes.coerceAtLeast(0L))
    }
  }
}

object AirMailTransport {
  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 35_000
  private const val IDLE_SLICE_TIMEOUT_MS = 12_000
  private const val IDLE_REFRESH_MIN_MS = 480_000L // 8 min
  private const val IDLE_REFRESH_MAX_MS = 580_000L // 9.6 min (randomized jitter)
  private const val RECENT_SCAN_LIMIT = 80
  private const val MAX_STEALTH_L1_ENVELOPE_BYTES = 512 * 1024
  private const val MAX_IMAP_LINE_BYTES = 256 * 1024
  private const val MAX_IMAP_LITERAL_BYTES = 32 * 1024 * 1024
  private const val MAX_DECODED_ATTACHMENT_BYTES = 24 * 1024 * 1024
  private const val MAX_MIME_PARTS = 16
  private const val BLOB_START_MARKER = "-----BEGIN AIRMAIL BLOB:"
  private const val BLOB_END_MARKER = "-----END AIRMAIL BLOB-----"

  private val stealthJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val UID_FIELD_REGEX = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE)
  private val RFC822_SIZE_REGEX = Regex("\\bRFC822\\.SIZE\\s+(\\d+)", RegexOption.IGNORE_CASE)
  private val EXISTS_REGEX = Regex("^\\*\\s+(\\d+)\\s+EXISTS\\b", RegexOption.IGNORE_CASE)
  private val UIDVALIDITY_REGEX = Regex("\\[UIDVALIDITY\\s+(\\d+)\\]", RegexOption.IGNORE_CASE)
  private val APPENDUID_REGEX = Regex("\\[APPENDUID\\s+(\\d+)\\s+(\\d+)\\]", RegexOption.IGNORE_CASE)
  private val APPENDLIMIT_REGEX = Regex("\\bAPPENDLIMIT=(\\d+)", RegexOption.IGNORE_CASE)
  private val LITERAL_REGEX = Regex("\\{(\\d+)\\}\\s*$")
  private val BOUNDARY_REGEX = Regex("boundary\\s*=\\s*(?:\"([^\"]+)\"|([^\\s;]+))", RegexOption.IGNORE_CASE)
  private val FILENAME_REGEX = Regex("(?:filename|name)\\s*=\\s*(?:\"([^\"]+)\"|([^\\s;]+))", RegexOption.IGNORE_CASE)
  private val MESSAGE_ID_HEADER_REGEX = Regex("(?im)^Message-ID:\\s*<?([^>\\r\\n]+)>?")

  private val PNG_MAGIC = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
  )

  private val DRAFT_FOLDER_FALLBACKS = setOf(
    "drafts",
    "draft",
    "[gmail]/drafts",
    "inbox.drafts",
    "&bccenqrabd0epgqybdgeogq4-" // IMAP modified UTF-7 for "Черновики"
  )

  private val ignoredNonAirMailKeys = ConcurrentHashMap.newKeySet<String>()
  @Volatile private var lastScannedAccount: String = ""
  @Volatile private var activeIdleSession: ImapDraftSession? = null
  @Volatile var lastKnownAppendLimitBytes: Long = 20L * 1024L * 1024L
    private set

  private val sessionRunning = AtomicBoolean(false)

  fun isIdleSessionActive(): Boolean = sessionRunning.get() && activeIdleSession != null

  /**
   * Immediately wakes an active IMAP IDLE connection (sends DONE cleanly) so queued outgoing
   * drafts/chunks are appended within ~100ms without opening a second IMAP connection.
   */
  fun wakeUpIdleSession() {
    activeIdleSession?.requestWakeUp()
  }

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
    require(host.isNotBlank() && host.none { it.isWhitespace() || it.code < 0x20 }) {
      "Invalid IMAP host"
    }
    require(port in 1..65535) { "Invalid IMAP port ($port)" }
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

  /**
   * Wraps the TCP socket in TLS with SNI and strict RFC 2818 hostname verification
   * to prevent MITM attacks on IMAP credentials.
   */
  private fun wrapTls(raw: Socket, host: String, port: Int): SSLSocket {
    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
    val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
    ssl.soTimeout = READ_TIMEOUT_MS
    try {
      runCatching {
        val params = ssl.sslParameters
        params.serverNames = listOf(SNIHostName(host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
      }
      ssl.startHandshake()
      check(HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
        "TLS hostname verification failed for $host"
      }
      return ssl
    } catch (t: Throwable) {
      runCatching { ssl.close() }
      throw t
    }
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

  /**
   * Persistent single-connection IMAP IDLE + APPEND loop.
   * Handles real-time incoming drafts, outgoing APPEND queue, and safe own-draft TTL cleanup.
   */
  suspend fun runIdleSessionLoop(
    cfgProvider: () -> AirMailAccountConfig?,
    workDir: File,
    hasPendingOutgoing: () -> Boolean,
    nextOutgoing: suspend () -> DraftOutgoingRequest?,
    onOutgoingSuccess: suspend (entryId: String, result: AppendDraftResult) -> Unit,
    onOutgoingFailure: suspend (entryId: String, errorMsg: String, isTooBig: Boolean, isThrottle: Boolean) -> Unit,
    isOwnDraft: (folder: String, uidValidity: Long, uid: Long, messageId: String?) -> Boolean,
    isAlreadyProcessed: (folder: String, uidValidity: Long, uid: Long) -> Boolean,
    onRememberOwnDraftUid: (folder: String, uidValidity: Long, uid: Long, messageId: String) -> Unit,
    onIncomingItem: suspend (FetchedMailItem) -> Boolean,
    expiredOwnDraftsProvider: () -> List<AirMailOwnDraftRecord>,
    onExpiredOwnDraftCleaned: (messageId: String) -> Unit,
    onStatus: (String) -> Unit
  ) {
    if (!sessionRunning.compareAndSet(false, true)) return
    var consecutiveErrors = 0

    try {
      while (currentCoroutineContext().isActive) {
        val cfg = cfgProvider() ?: break
        val loginWait = AirMailAntiBanGuard.computeLoginWaitMs()
        if (loginWait > 0L) {
          val sec = ((loginWait + 999L) / 1000L).coerceAtLeast(1L)
          onStatus("Anti-ban cooldown (${sec}s)")
          delay(minOf(loginWait, 10_000L))
          continue
        }

        var session: ImapDraftSession? = null
        try {
          onStatus("Connecting IMAP ${cfg.imapHost}...")
          session = ImapDraftSession(cfg, workDir)
          session.connectAndSelectDrafts()
          activeIdleSession = session
          consecutiveErrors = 0
          lastKnownAppendLimitBytes = session.appendLimitBytes

          val modeLabel = if (session.supportsIdle) "IMAP IDLE" else "IMAP Poll"
          onStatus("Active • $modeLabel • FLEX Q1")

          var lastCleanupAtMs = 0L

          while (currentCoroutineContext().isActive && cfgProvider()?.email.equals(cfg.email, ignoreCase = true)) {
            // 1. Scan for incoming peer drafts (never touches own or foreign drafts)
            session.scanDrafts(
              isOwnDraft = isOwnDraft,
              isAlreadyProcessed = isAlreadyProcessed,
              onRememberOwnDraftUid = onRememberOwnDraftUid,
              onIncomingItem = onIncomingItem
            )

            // 2. Flush pending outgoing drafts/chunks via IMAP APPEND with anti-ban pacing
            while (currentCoroutineContext().isActive) {
              val req = nextOutgoing() ?: break
              val waitMs = AirMailAntiBanGuard.computeAppendWaitMs(req.isChunk)
              if (waitMs > 0L) {
                delay(waitMs)
              }
              val appendRes = runCatching { session.appendDraft(req) }
              if (appendRes.isSuccess) {
                val res = appendRes.getOrThrow()
                AirMailAntiBanGuard.recordAppend(res.mimeBytes)
                onOutgoingSuccess(req.entryId, res)
              } else {
                val errMsg = appendRes.exceptionOrNull()?.message ?: "IMAP APPEND failed"
                val isTooBig = AirMailAntiBanGuard.isTooBigError(errMsg)
                val isThrottle = AirMailAntiBanGuard.isThrottleError(errMsg)
                if (isThrottle) {
                  AirMailAntiBanGuard.noteServerThrottle(90L)
                }
                onOutgoingFailure(req.entryId, errMsg, isTooBig, isThrottle)
                break
              }
            }

            // 3. Periodically garbage-collect ONLY expired own drafts (never touches peer drafts)
            val now = System.currentTimeMillis()
            if (now - lastCleanupAtMs >= 10L * 60L * 1000L) {
              lastCleanupAtMs = now
              val expired = expiredOwnDraftsProvider()
              if (expired.isNotEmpty()) {
                session.cleanupExpiredOwnDrafts(expired, onExpiredOwnDraftCleaned)
              }
            }

            if (hasPendingOutgoing()) {
              delay(400L)
              continue
            }

            // 4. Enter IMAP IDLE (or jittered fallback sleep if server lacks IDLE)
            if (session.supportsIdle) {
              onStatus("Active • IMAP IDLE • FLEX Q1")
              val refreshMs = Random.nextLong(IDLE_REFRESH_MIN_MS, IDLE_REFRESH_MAX_MS)
              session.awaitIdleEventOrWakeup(refreshMs, hasPendingOutgoing)
            } else {
              val pollWait = Random.nextLong(15_000L, 25_000L)
              var waited = 0L
              while (waited < pollWait && currentCoroutineContext().isActive && !hasPendingOutgoing()) {
                delay(1_000L)
                waited += 1_000L
              }
              session.sendNoop()
            }
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          consecutiveErrors++
          val errMsg = t.message ?: t.javaClass.simpleName
          val backoffSec = when {
            AirMailAntiBanGuard.isThrottleError(errMsg) -> (60L * consecutiveErrors).coerceAtMost(600L)
            consecutiveErrors == 1 -> 15L
            consecutiveErrors == 2 -> 35L
            consecutiveErrors == 3 -> 75L
            else -> 180L
          } + Random.nextLong(0L, 8L)
          if (AirMailAntiBanGuard.isThrottleError(errMsg)) {
            AirMailAntiBanGuard.noteServerThrottle(backoffSec)
          }
          onStatus("IMAP reconnect (${backoffSec}s): ${errMsg.take(50)}")
          delay(backoffSec * 1000L)
        } finally {
          if (activeIdleSession === session) {
            activeIdleSession = null
          }
          runCatching { session?.close() }
        }
      }
    } finally {
      activeIdleSession = null
      sessionRunning.set(false)
    }
  }

  /**
   * One-shot sync cycle for Android background workers / alarms when the live IDLE session is not running.
   * Performs: connect -> scan incoming peer drafts -> append due outgoing drafts -> logout.
   */
  suspend fun runOneShotDraftSync(
    cfg: AirMailAccountConfig,
    workDir: File,
    nextOutgoing: suspend () -> DraftOutgoingRequest?,
    onOutgoingSuccess: suspend (entryId: String, result: AppendDraftResult) -> Unit,
    onOutgoingFailure: suspend (entryId: String, errorMsg: String, isTooBig: Boolean, isThrottle: Boolean) -> Unit,
    isOwnDraft: (folder: String, uidValidity: Long, uid: Long, messageId: String?) -> Boolean,
    isAlreadyProcessed: (folder: String, uidValidity: Long, uid: Long) -> Boolean,
    onRememberOwnDraftUid: (folder: String, uidValidity: Long, uid: Long, messageId: String) -> Unit,
    onIncomingItem: suspend (FetchedMailItem) -> Boolean
  ): Pair<Int, Int> {
    if (AirMailAntiBanGuard.computeLoginWaitMs() > 0L) return 0 to 0

    var sent = 0
    var received = 0
    val session = ImapDraftSession(cfg, workDir)
    try {
      session.connectAndSelectDrafts()
      lastKnownAppendLimitBytes = session.appendLimitBytes

      received = session.scanDrafts(
        isOwnDraft = isOwnDraft,
        isAlreadyProcessed = isAlreadyProcessed,
        onRememberOwnDraftUid = onRememberOwnDraftUid,
        onIncomingItem = onIncomingItem
      )

      var batchLimit = 6
      while (batchLimit-- > 0) {
        val req = nextOutgoing() ?: break
        val waitMs = AirMailAntiBanGuard.computeAppendWaitMs(req.isChunk)
        if (waitMs > 12_000L) break
        if (waitMs > 0L) delay(waitMs)

        val res = runCatching { session.appendDraft(req) }
        if (res.isSuccess) {
          val ok = res.getOrThrow()
          AirMailAntiBanGuard.recordAppend(ok.mimeBytes)
          onOutgoingSuccess(req.entryId, ok)
          sent++
        } else {
          val errMsg = res.exceptionOrNull()?.message ?: "IMAP APPEND failed"
          val isTooBig = AirMailAntiBanGuard.isTooBigError(errMsg)
          val isThrottle = AirMailAntiBanGuard.isThrottleError(errMsg)
          if (isThrottle) AirMailAntiBanGuard.noteServerThrottle(90L)
          onOutgoingFailure(req.entryId, errMsg, isTooBig, isThrottle)
          break
        }
      }
    } finally {
      runCatching { session.close() }
    }
    return sent to received
  }

  /**
   * Verifies pure IMAP credentials, discovers Drafts folder, and detects IDLE + APPENDLIMIT capabilities.
   * No SMTP verification required.
   */
  fun verifyAccount(cfg: AirMailAccountConfig): Result<Unit> = runCatching {
    val session = ImapDraftSession(cfg, safeWorkDir(null, "airmail_verify"))
    try {
      session.connectAndSelectDrafts()
      lastKnownAppendLimitBytes = session.appendLimitBytes
    } finally {
      runCatching { session.close() }
    }
  }

  private class ImapDraftSession(
    private val cfg: AirMailAccountConfig,
    private val workDir: File
  ) {
    private var rawSock: Socket? = null
    private var sslSock: SSLSocket? = null
    private lateinit var reader: LineByteReader
    private lateinit var out: BufferedOutputStream

    private val writeLock = Any()
    private val inIdle = AtomicBoolean(false)
    private val wakeRequested = AtomicBoolean(false)

    private var tagCounter = 1
    var draftsFolder: String = "Drafts"
      private set
    var uidValidity: Long = 0L
      private set
    var existsCount: Int = 0
      private set
    var supportsUidPlus: Boolean = false
      private set
    var supportsIdle: Boolean = false
      private set
    var appendLimitBytes: Long = 20L * 1024L * 1024L
      private set

    fun connectAndSelectDrafts() {
      if (!lastScannedAccount.equals(cfg.email, ignoreCase = true)) {
        ignoredNonAirMailKeys.clear()
        lastScannedAccount = cfg.email
      } else if (ignoredNonAirMailKeys.size > 4000) {
        ignoredNonAirMailKeys.clear()
      }

      val raw = openRawSocket(cfg, cfg.imapHost.trim(), cfg.imapPort)
      val ssl = wrapTls(raw, cfg.imapHost.trim(), cfg.imapPort)
      rawSock = raw
      sslSock = ssl
      reader = LineByteReader(BufferedInputStream(ssl.getInputStream(), 64 * 1024))
      out = BufferedOutputStream(ssl.getOutputStream(), 64 * 1024)

      val greeting = reader.readLineAscii() ?: error("IMAP no greeting")
      parseCapabilitiesFromText(greeting)

      runCatching {
        val capResp = sendCmd("CAPABILITY", logLabel = "CAPABILITY")
        capResp.lines.forEach { parseCapabilitiesFromText(it) }
      }

      AirMailAntiBanGuard.recordLogin()
      val loginResp = sendCmd(
        cmd = "LOGIN ${imapQuote(cfg.username)} ${imapQuote(cfg.appPassword)}",
        logLabel = "LOGIN"
      )
      parseCapabilitiesFromText(loginResp.statusLine)
      loginResp.lines.forEach { parseCapabilitiesFromText(it) }

      // Refresh post-auth capabilities (many servers only advertise APPENDLIMIT/IDLE after LOGIN)
      runCatching {
        val capResp = sendCmd("CAPABILITY", logLabel = "CAPABILITY")
        capResp.lines.forEach { parseCapabilitiesFromText(it) }
      }

      draftsFolder = discoverDraftsFolder()
      val selectResp = sendCmd("SELECT ${imapQuote(draftsFolder)}", logLabel = "SELECT")
      updateMailboxMeta(selectResp.lines)
    }

    /**
     * Uses RFC 4315 UID EXPUNGE so ONLY the exact verified UIDs are removed.
     * Other users' drafts or personal drafts marked \Deleted elsewhere are never affected.
     */
    private fun expungeExactUids(uids: List<Long>) {
      if (uids.isEmpty()) return
      runCatching {
        if (supportsUidPlus) {
          val resp = sendCmd("UID EXPUNGE ${uids.joinToString(",")}", logLabel = "UID EXPUNGE")
          updateMailboxMeta(resp.lines)
        } else if (!cfg.strictPeerDraftIsolation) {
          val resp = sendCmd("EXPUNGE", logLabel = "EXPUNGE")
          updateMailboxMeta(resp.lines)
        }
      }
    }

    private fun parseCapabilitiesFromText(text: String) {
      val upper = text.uppercase(Locale.US)
      if (upper.contains(" IDLE") || upper.endsWith("IDLE")) {
        supportsIdle = true
      }
      if (upper.contains(" UIDPLUS") || upper.endsWith("UIDPLUS")) {
        supportsUidPlus = true
      }
      APPENDLIMIT_REGEX.find(text)?.groupValues?.get(1)?.toLongOrNull()?.let { lim ->
        if (lim > 0L) appendLimitBytes = lim
      }
    }

    private fun updateMailboxMeta(lines: List<String>) {
      for (line in lines) {
        EXISTS_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { existsCount = it }
        UIDVALIDITY_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { uidValidity = it }
      }
    }

    private fun discoverDraftsFolder(): String {
      val override = cfg.draftsFolderOverride.trim()
      if (override.isNotEmpty()) {
        require(override.none { it == '\r' || it == '\n' || it == '\u0000' }) {
          "Invalid characters in Drafts folder override"
        }
        return override
      }

      var specialUseDrafts: String? = null
      var fallbackDrafts: String? = null
      runCatching {
        val listResp = sendCmd("LIST \"\" \"*\"", logLabel = "LIST")
        for (line in listResp.lines) {
          if (!line.startsWith("* LIST ", ignoreCase = true)) continue
          val closeParen = line.indexOf(')')
          if (closeParen < 0) continue
          val flags = line.substring(0, closeParen + 1).lowercase(Locale.US)
          if (flags.contains("\\noselect")) continue

          val rest = line.substring(closeParen + 1).trim()
          val folderName = extractImapListFolderName(rest) ?: continue
          if (folderName.any { it == '\r' || it == '\n' || it == '\u0000' }) continue

          if (flags.contains("\\drafts")) {
            specialUseDrafts = folderName
            break
          }
          if (fallbackDrafts == null && folderName.lowercase(Locale.US) in DRAFT_FOLDER_FALLBACKS) {
            fallbackDrafts = folderName
          }
        }
      }
      return specialUseDrafts ?: fallbackDrafts ?: "Drafts"
    }

    fun sendNoop() {
      val resp = sendCmd("NOOP", logLabel = "NOOP")
      updateMailboxMeta(resp.lines)
    }

    fun requestWakeUp() {
      wakeRequested.set(true)
      if (inIdle.compareAndSet(true, false)) {
        runCatching {
          synchronized(writeLock) {
            out.write("DONE\r\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
          }
        }
      }
    }

    fun awaitIdleEventOrWakeup(maxDurationMs: Long, hasPendingOutgoing: () -> Boolean) {
      val ssl = sslSock ?: return
      wakeRequested.set(false)
      val tag = nextTag()

      synchronized(writeLock) {
        out.write("$tag IDLE\r\n".toByteArray(StandardCharsets.UTF_8))
        out.flush()
      }

      val ack = reader.readLineAscii() ?: error("IMAP EOF entering IDLE")
      if (!ack.startsWith("+")) {
        if (!ack.startsWith("$tag ")) {
          while (true) {
            val l = reader.readLineAscii() ?: error("IMAP EOF after IDLE reject")
            if (l.startsWith("$tag ")) break
          }
        }
        supportsIdle = false
        return
      }

      inIdle.set(true)
      val idleStartedAt = System.currentTimeMillis()
      ssl.soTimeout = IDLE_SLICE_TIMEOUT_MS
      var timeoutsAfterDone = 0

      try {
        while (true) {
          if (wakeRequested.get() || hasPendingOutgoing() || (System.currentTimeMillis() - idleStartedAt) >= maxDurationMs) {
            sendDoneOnce()
          }

          val line = try {
            reader.readLineAscii() ?: error("IMAP EOF during IDLE")
          } catch (_: SocketTimeoutException) {
            if (!inIdle.get()) {
              timeoutsAfterDone++
              if (timeoutsAfterDone >= 2) error("IMAP timeout waiting for IDLE DONE")
            }
            continue
          }

          if (line.startsWith("$tag ")) {
            inIdle.set(false)
            if (!line.startsWith("$tag OK", ignoreCase = true)) {
              error("IMAP IDLE ended with error: $line")
            }
            return
          }

          EXISTS_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { newCount ->
            existsCount = newCount
            sendDoneOnce()
          }
          if (line.startsWith("* BYE", ignoreCase = true)) {
            error("IMAP server closed session: $line")
          }
        }
      } finally {
        inIdle.set(false)
        runCatching { ssl.soTimeout = READ_TIMEOUT_MS }
      }
    }

    private fun sendDoneOnce() {
      if (inIdle.compareAndSet(true, false)) {
        synchronized(writeLock) {
          out.write("DONE\r\n".toByteArray(StandardCharsets.UTF_8))
          out.flush()
        }
      }
    }

    /**
     * Appends an immutable encrypted draft via IMAP APPEND (never overwrites existing drafts).
     */
    fun appendDraft(req: DraftOutgoingRequest): AppendDraftResult {
      val txDir = safeWorkDir(workDir, "airmail_tx")
      val mimeFile = File(txDir, "draft_${UUID.randomUUID()}.eml")
      var tempStealthZip: File? = null

      try {
        tempStealthZip = buildDraftMimeFile(cfg, req, mimeFile, txDir)
        val totalBytes = mimeFile.length()
        require(totalBytes > 0L) { "Generated MIME draft is empty" }

        val tag = nextTag()
        synchronized(writeLock) {
          out.write("$tag APPEND ${imapQuote(draftsFolder)} (\\Draft) {$totalBytes}\r\n".toByteArray(StandardCharsets.UTF_8))
          out.flush()
        }

        val readyLine = reader.readLineAscii() ?: error("IMAP EOF waiting for APPEND ready")
        if (!readyLine.startsWith("+")) {
          if (readyLine.startsWith("$tag ")) {
            error("IMAP APPEND rejected: $readyLine")
          }
          var errLine = readyLine
          while (true) {
            val l = reader.readLineAscii() ?: error("IMAP EOF during APPEND reject")
            if (l.startsWith("$tag ")) {
              errLine = l
              break
            }
          }
          error("IMAP APPEND rejected: $errLine")
        }

        synchronized(writeLock) {
          BufferedInputStream(mimeFile.inputStream(), 64 * 1024).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
              val n = fis.read(buf)
              if (n <= 0) break
              out.write(buf, 0, n)
            }
          }
          out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
          out.flush()
        }

        var respUidValidity = uidValidity
        var respUid = 0L
        while (true) {
          val line = reader.readLineAscii() ?: error("IMAP EOF after APPEND payload")
          EXISTS_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { existsCount = it }
          if (line.startsWith("$tag ")) {
            if (!line.startsWith("$tag OK", ignoreCase = true)) {
              error("IMAP APPEND failed: $line")
            }
            APPENDUID_REGEX.find(line)?.let { m ->
              respUidValidity = m.groupValues[1].toLongOrNull() ?: uidValidity
              respUid = m.groupValues[2].toLongOrNull() ?: 0L
            }
            break
          }
        }

        return AppendDraftResult(
          folder = draftsFolder,
          uidValidity = respUidValidity,
          uid = respUid,
          messageId = req.messageId,
          mimeBytes = totalBytes
        )
      } finally {
        runCatching { mimeFile.delete() }
        tempStealthZip?.let { runCatching { it.delete() } }
      }
    }

    /**
     * Scans recent Drafts headers with BODY.PEEK (never sets \Seen on foreign drafts).
     * Skips oversized drafts (> 32 MiB) before fetching body to prevent OOM.
     * Deletes a peer draft ONLY after [onIncomingItem] confirms decryption + disk save.
     */
    suspend fun scanDrafts(
      isOwnDraft: (folder: String, uidValidity: Long, uid: Long, messageId: String?) -> Boolean,
      isAlreadyProcessed: (folder: String, uidValidity: Long, uid: Long) -> Boolean,
      onRememberOwnDraftUid: (folder: String, uidValidity: Long, uid: Long, messageId: String) -> Unit,
      onIncomingItem: suspend (FetchedMailItem) -> Boolean
    ): Int {
      val noopResp = sendCmd("NOOP", logLabel = "NOOP")
      updateMailboxMeta(noopResp.lines)
      if (existsCount <= 0) return 0

      val effectiveBlobDir = safeWorkDir(workDir, "airmail_rx")
      val startSeq = (existsCount - RECENT_SCAN_LIMIT + 1).coerceAtLeast(1)

      val hdrResp = runCatching {
        sendCmd(
          cmd = "FETCH $startSeq:$existsCount (UID RFC822.SIZE BODY.PEEK[HEADER.FIELDS (MESSAGE-ID SUBJECT REFERENCES X-AM-TAG CONTENT-TYPE)])",
          logLabel = "FETCH HEADERS"
        )
      }.getOrNull() ?: return 0

      val candidates = ArrayList<Pair<Long, String?>>()
      for (lit in hdrResp.literals) {
        val uid = UID_FIELD_REGEX.find(lit.beforeLine)?.groupValues?.get(1)?.toLongOrNull()
          ?: UID_FIELD_REGEX.find(lit.afterLine)?.groupValues?.get(1)?.toLongOrNull()
          ?: continue

        val hdrText = String(lit.bytes, StandardCharsets.UTF_8)
        val msgId = MESSAGE_ID_HEADER_REGEX.find(hdrText)?.groupValues?.get(1)?.trim()

        // Peer-Draft & Own-Draft protection: skip our own drafts immediately
        if (isOwnDraft(draftsFolder, uidValidity, uid, msgId)) {
          if (!msgId.isNullOrBlank()) {
            onRememberOwnDraftUid(draftsFolder, uidValidity, uid, msgId)
          }
          continue
        }
        if (isAlreadyProcessed(draftsFolder, uidValidity, uid)) continue

        val ignKey = "${cfg.email.lowercase(Locale.US)}|$draftsFolder:$uidValidity:$uid"
        if (ignKey in ignoredNonAirMailKeys) continue

        // Skip abnormally large drafts before downloading BODY.PEEK[] (OOM protection)
        val rfc822Size = RFC822_SIZE_REGEX.find(lit.beforeLine)?.groupValues?.get(1)?.toLongOrNull()
          ?: RFC822_SIZE_REGEX.find(lit.afterLine)?.groupValues?.get(1)?.toLongOrNull()
          ?: 0L
        if (rfc822Size > MAX_IMAP_LITERAL_BYTES.toLong()) {
          ignoredNonAirMailKeys.add(ignKey)
          continue
        }

        val looksRelevant = hdrText.contains("ref.am.", ignoreCase = true) ||
          hdrText.contains("x-am-tag", ignoreCase = true) ||
          hdrText.contains("[AM:", ignoreCase = true) ||
          hdrText.contains("multipart/mixed", ignoreCase = true) ||
          hdrText.contains("multipart/related", ignoreCase = true) ||
          hdrText.contains("image/png", ignoreCase = true) ||
          hdrText.contains("application/zip", ignoreCase = true) ||
          hdrText.contains("text/plain", ignoreCase = true)

        if (looksRelevant) {
          candidates.add(uid to msgId)
        } else {
          ignoredNonAirMailKeys.add(ignKey)
        }
      }

      if (candidates.isEmpty()) return 0

      var acceptedCount = 0
      val deletedUids = mutableListOf<Long>()

      for ((uid, headerMsgId) in candidates.sortedBy { it.first }) {
        val fetchResp = runCatching {
          sendCmd("UID FETCH $uid BODY.PEEK[]", logLabel = "UID FETCH")
        }.getOrNull() ?: continue
        val rawMessage = fetchResp.largestLiteralAsString() ?: fetchResp.lines.joinToString("\n")
        val extracted = extractFetchedItem(uid, draftsFolder, uidValidity, rawMessage, effectiveBlobDir, headerMsgId)

        if (extracted == null) {
          ignoredNonAirMailKeys.add("${cfg.email.lowercase(Locale.US)}|$draftsFolder:$uidValidity:$uid")
          continue
        }

        val accepted = try {
          onIncomingItem(extracted)
        } finally {
          extracted.attachmentBlobFile?.let { runCatching { it.delete() } }
        }

        // Strict safety rule: ONLY delete a peer draft after authenticated FLEX Q1 decryption & disk save
        if (accepted) {
          acceptedCount++
          if (cfg.deleteProcessedMail) {
            runCatching {
              sendCmd("UID STORE $uid +FLAGS.SILENT (\\Deleted)", logLabel = "UID STORE")
              deletedUids.add(uid)
            }
          }
        }
      }

      expungeExactUids(deletedUids)
      return acceptedCount
    }

    /**
     * Garbage-collects ONLY expired drafts authored by this local device.
     * Double-checks Message-ID before marking \Deleted so a peer's draft can NEVER be harmed.
     */
    fun cleanupExpiredOwnDrafts(
      expired: List<AirMailOwnDraftRecord>,
      onCleaned: (messageId: String) -> Unit
    ) {
      val deletedUids = mutableListOf<Long>()
      for (rec in expired) {
        if (!rec.folder.equals(draftsFolder, ignoreCase = true)) {
          onCleaned(rec.messageId)
          continue
        }
        if (rec.uid <= 0L || (rec.uidValidity != 0L && rec.uidValidity != uidValidity)) {
          onCleaned(rec.messageId)
          continue
        }
        val hdrResp = runCatching {
          sendCmd("UID FETCH ${rec.uid} (BODY.PEEK[HEADER.FIELDS (MESSAGE-ID)])", logLabel = "UID FETCH MSGID")
        }.getOrNull()
        val hdrText = hdrResp?.largestLiteralAsString().orEmpty()
        val actualMsgId = MESSAGE_ID_HEADER_REGEX.find(hdrText)?.groupValues?.get(1)?.trim()

        if (actualMsgId == null) {
          onCleaned(rec.messageId)
        } else if (actualMsgId.equals(rec.messageId, ignoreCase = true)) {
          runCatching {
            sendCmd("UID STORE ${rec.uid} +FLAGS.SILENT (\\Deleted)", logLabel = "UID STORE")
            deletedUids.add(rec.uid)
            onCleaned(rec.messageId)
          }
        } else {
          // Safety guard: UID belongs to a different Message-ID -> never delete!
          onCleaned(rec.messageId)
        }
      }
      expungeExactUids(deletedUids)
    }

    private fun nextTag(): String = "A%04d".format(tagCounter++)

    private fun sendCmd(cmd: String, logLabel: String = cmd.substringBefore(' ')): ImapResponse {
      val tag = nextTag()
      synchronized(writeLock) {
        out.write("$tag $cmd\r\n".toByteArray(StandardCharsets.UTF_8))
        out.flush()
      }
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
          val sizeL = litMatch.groupValues[1].toLongOrNull() ?: 0L
          require(sizeL in 0L..MAX_IMAP_LITERAL_BYTES.toLong()) {
            "IMAP literal exceeds safety limit ($sizeL bytes)"
          }
          val size = sizeL.toInt()
          val litBytes = if (size > 0) reader.readExactBytes(size) else ByteArray(0)
          lines.add(line)
          val litObj = ImapLiteral(beforeLine = line, bytes = litBytes)
          literals.add(litObj)
          pendingAfterLiteral = litObj
          continue
        }
        if (line.startsWith("$tag ")) {
          if (!line.startsWith("$tag OK", ignoreCase = true)) {
            // Never leak command arguments (such as LOGIN password) in exception messages
            error("IMAP $logLabel failed: $line")
          }
          return ImapResponse(line, lines, literals)
        }
        lines.add(line)
      }
    }

    fun close() {
      inIdle.set(false)
      runCatching {
        synchronized(writeLock) {
          out.write("${nextTag()} LOGOUT\r\n".toByteArray(StandardCharsets.UTF_8))
          out.flush()
        }
      }
      runCatching { sslSock?.close() }
      runCatching { rawSock?.close() }
      sslSock = null
      rawSock = null
    }
  }

  private fun sanitizeHeaderToken(raw: String, fallback: String = ""): String =
    raw.replace(Regex("[\\r\\n\\u0000<>\"\\\\]"), "").trim().ifEmpty { fallback }

  /**
   * Builds a clean RFC 5322 draft MIME file on disk for streaming IMAP APPEND.
   * Returns a temporary ZIP file if Stealth L1 wrapped a chunk blob (caller deletes it).
   */
  private fun buildDraftMimeFile(
    cfg: AirMailAccountConfig,
    req: DraftOutgoingRequest,
    destMimeFile: File,
    txDir: File
  ): File? {
    val hasBlob = !req.blobName.isNullOrBlank() && req.encryptedBlobFile != null && req.encryptedBlobFile.exists()
    var tempStealthZip: File? = null

    val safeEmail = sanitizeHeaderToken(cfg.email, "user@mail.local")
    val safeMessageId = sanitizeHeaderToken(req.messageId, "${UUID.randomUUID()}@mail.local")
    val safeBlindTag = sanitizeHeaderToken(req.envelope.blindTag, "0000000000")
    val safeBlobName = req.blobName?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.ifBlank { "blob.bin" } ?: "blob.bin"

    BufferedOutputStream(destMimeFile.outputStream(), 64 * 1024).use { out ->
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

      fun writeBase64File(file: File, lineLen: Int = 76) {
        val enc = Base64.getEncoder()
        val chunkSize = if (lineLen == 72) 54 * 1024 else 57 * 1024
        BufferedInputStream(file.inputStream(), chunkSize).use { fis ->
          val chunk = ByteArray(chunkSize)
          while (true) {
            val read = fis.read(chunk)
            if (read <= 0) break
            val slice = if (read == chunk.size) chunk else chunk.copyOf(read)
            val b64 = enc.encodeToString(slice)
            var pos = 0
            while (pos < b64.length) {
              val end = minOf(pos + lineLen, b64.length)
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
            writeLine(line)
          }
        } else {
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          writeBase64Bytes(content.toByteArray(StandardCharsets.UTF_8))
        }
      }

      val dateFmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
      }
      val isReply = req.subjectPrefix.startsWith("Re:", ignoreCase = true)

      if (req.stealthPreset == AirMailStealthPreset.STEALTH_L1) {
        val packedEnvelope = packStealthL1Envelope(req.envelope)
        val cover = AirMailStealthL1.buildCoverMail(
          sessionId = req.threadMessageId ?: safeMessageId,
          senderEmail = safeEmail,
          senderName = req.senderDisplayName,
          isReply = isReply,
          envelopeBytes = packedEnvelope
        )
        val cleanSubject = req.subjectPrefix.replace("\r", " ").replace("\n", " ").trim().ifBlank { cover.subject }
        val outerBoundary = "----=_Part_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val altBoundary = "----=_Alt_${UUID.randomUUID().toString().replace("-", "").take(20)}"

        writeLine("From: ${formatFromHeader(req.senderDisplayName, safeEmail)}")
        writeLine("Date: ${dateFmt.format(Date())}")
        writeLine("Message-ID: <$safeMessageId>")
        writeLine("Subject: ${encodeHeaderIfNeeded(cleanSubject)}")
        writeLine("MIME-Version: 1.0")
        writeLine("Content-Type: multipart/mixed; boundary=\"$outerBoundary\"")
        writeLine("")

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

        writeLine("--$outerBoundary")
        writeLine("Content-Type: ${cover.carrierMimeType}; name=\"${cover.carrierFileName}\"")
        writeLine("Content-Disposition: attachment; filename=\"${cover.carrierFileName}\"")
        writeLine("Content-Transfer-Encoding: base64")
        writeLine("")
        writeBase64Bytes(cover.carrierPngBytes)
        writeLine("")

        if (hasBlob) {
          val (zipName, zipFile) = AirMailStealthL1.wrapBlobAsStealthZip(req.encryptedBlobFile!!, txDir)
          tempStealthZip = zipFile
          writeLine("--$outerBoundary")
          writeLine("Content-Type: application/zip; name=\"$zipName\"")
          writeLine("Content-Disposition: attachment; filename=\"$zipName\"")
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          writeBase64File(zipFile, lineLen = 76)
          writeLine("")
        }

        writeLine("--$outerBoundary--")
      } else {
        // Default OFF mode: clean pure-IMAP draft with FLEX Q1 armor and optional chunk attachment
        val senderDomain = sanitizeHeaderToken(safeEmail.substringAfter("@", "mail.local"), "mail.local")
        val refTag = "ref.am.$safeBlindTag@$senderDomain"
        val armored = AirMailCryptoEngine.armorEnvelope(req.envelope)
        val cleanPrefix = req.subjectPrefix.replace("\r", " ").replace("\n", " ").trim().ifBlank { "Sync notes" }

        writeLine("From: <$safeEmail>")
        writeLine("Date: ${dateFmt.format(Date())}")
        writeLine("Message-ID: <$safeMessageId>")
        writeLine("References: <$refTag>")
        writeLine("Subject: ${encodeHeaderIfNeeded("$cleanPrefix [AM:$safeBlindTag]")}")
        writeLine("MIME-Version: 1.0")

        if (!hasBlob) {
          writeLine("Content-Type: text/plain; charset=UTF-8")
          writeLine("Content-Transfer-Encoding: 7bit")
          writeLine("")
          for (line in armored.split("\r\n")) {
            writeLine(line)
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
            writeLine(line)
          }
          writeLine("")
          writeLine("--$boundary")
          writeLine("Content-Type: application/octet-stream; name=\"$safeBlobName\"")
          writeLine("Content-Disposition: attachment; filename=\"$safeBlobName\"")
          writeLine("Content-Transfer-Encoding: base64")
          writeLine("")
          writeBase64File(req.encryptedBlobFile!!, lineLen = 76)
          writeLine("")
          writeLine("--$boundary--")
        }
      }
      out.flush()
    }

    return tempStealthZip
  }

  private fun extractFetchedItem(
    uid: Long,
    folder: String,
    uidValidity: Long,
    rawMessage: String,
    blobDir: File,
    messageId: String?
  ): FetchedMailItem? {
    // 1. Stealth L1 (procedural PNG zTXt carrier + optional STORED ZIP chunk/blob)
    extractStealthL1FromRawMessage(uid, folder, uidValidity, rawMessage, blobDir, messageId)?.let { return it }

    // 2. Legacy Stealth container
    val stealthMail = AirMailStealth.extractFromRawBody(rawMessage, blobDir)
    if (stealthMail != null) {
      return FetchedMailItem(
        uid = uid,
        envelope = stealthMail.envelope,
        attachmentBlobFile = stealthMail.attachmentBlobFile,
        attachmentBlobName = stealthMail.attachmentBlobName,
        folder = folder,
        uidValidity = uidValidity,
        messageId = messageId
      )
    }

    // 3. Classic OFF mode (plain, Quoted-Printable, or Base64 text/plain) + standard Base64 or legacy marker blob
    val classicEnv = AirMailCryptoEngine.unarmorEnvelope(rawMessage)
      ?: AirMailCryptoEngine.unarmorEnvelope(decodeQuotedPrintableSoft(rawMessage))
      ?: extractClassicArmorFromBase64TextPart(rawMessage)

    if (classicEnv != null) {
      val classicBlob = extractBinaryAttachmentPart(uid, rawMessage, blobDir)
        ?: extractLegacyMarkerBlob(rawMessage, blobDir)
      return FetchedMailItem(
        uid = uid,
        envelope = classicEnv,
        attachmentBlobFile = classicBlob?.second,
        attachmentBlobName = classicBlob?.first,
        folder = folder,
        uidValidity = uidValidity,
        messageId = messageId
      )
    }
    return null
  }

  private fun decodeBase64Bounded(b64: String, maxDecodedBytes: Int): ByteArray? {
    // Base64 expands data by ~4/3; reject obviously oversized bodies before allocating
    val maxEncodedChars = ((maxDecodedBytes.toLong() * 4L) / 3L) + (maxDecodedBytes.toLong() / 16L) + 1024L
    if (b64.length.toLong() > maxEncodedChars) return null
    val bytes = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull() ?: return null
    return bytes.takeIf { it.isNotEmpty() && it.size <= maxDecodedBytes }
  }

  private fun extractBinaryAttachmentPart(uid: Long, rawMessage: String, blobDir: File): Pair<String, File>? {
    val leafParts = mutableListOf<MimeLeafPart>()
    collectBase64LeafParts(rawMessage, leafParts, depth = 0)
    for (part in leafParts) {
      val ct = part.contentType.lowercase(Locale.US)
      if (ct.startsWith("text/")) continue
      val bytes = decodeBase64Bounded(part.base64Body, MAX_DECODED_ATTACHMENT_BYTES) ?: continue
      blobDir.mkdirs()
      val safeName = (part.fileName ?: "blob_${uid}.bin").replace(Regex("[^a-zA-Z0-9._-]"), "_")
      val dest = File(blobDir, "bin_rx_${uid}_$safeName")
      return runCatching {
        dest.writeBytes(bytes)
        (part.fileName ?: safeName) to dest
      }.getOrNull()
    }
    return null
  }

  private fun extractStealthL1FromRawMessage(
    uid: Long,
    folder: String,
    uidValidity: Long,
    rawMessage: String,
    blobDir: File,
    messageId: String?
  ): FetchedMailItem? {
    val leafParts = mutableListOf<MimeLeafPart>()
    collectBase64LeafParts(rawMessage, leafParts, depth = 0)
    if (leafParts.isEmpty()) return null

    var foundEnvelope: AirMailOuterEnvelope? = null
    var carrierIndex = -1

    // Pass 1: find the small PNG carrier without holding large attachment byte arrays in RAM
    for (i in leafParts.indices) {
      val part = leafParts[i]
      val ct = part.contentType.lowercase(Locale.US)
      if (ct.startsWith("text/")) continue
      val bytes = decodeBase64Bounded(part.base64Body, 2 * 1024 * 1024) ?: continue
      if (isPngBytes(bytes)) {
        val rawPayload = AirMailStealthL1.tryExtractPayloadFromPng(bytes)
        if (rawPayload != null) {
          val env = unpackStealthL1Envelope(rawPayload)
          if (env != null) {
            foundEnvelope = env
            carrierIndex = i
            break
          }
        }
      }
    }

    val envelope = foundEnvelope ?: return null

    // Pass 2: decode at most one companion binary attachment
    var blobFile: File? = null
    var blobName: String? = null
    for (i in leafParts.indices) {
      if (i == carrierIndex) continue
      val part = leafParts[i]
      val ct = part.contentType.lowercase(Locale.US)
      if (ct.startsWith("text/")) continue
      val bytes = decodeBase64Bounded(part.base64Body, MAX_DECODED_ATTACHMENT_BYTES) ?: continue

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
      uidValidity = uidValidity,
      messageId = messageId
    )
  }

  private fun collectBase64LeafParts(rawPart: String, out: MutableList<MimeLeafPart>, depth: Int) {
    if (depth > 6 || out.size >= MAX_MIME_PARTS) return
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
      while (searchPos >= 0 && out.size < MAX_MIME_PARTS) {
        val afterDelim = searchPos + delimiter.length
        if (afterDelim + 1 < bodyBlock.length && bodyBlock[afterDelim] == '-' && bodyBlock[afterDelim + 1] == '-') {
          break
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
    val clean = displayName.replace(Regex("[\\r\\n\\u0000\"<>]"), " ").trim()
    val safeEmail = sanitizeHeaderToken(email, "user@mail.local")
    if (clean.isEmpty()) return "<$safeEmail>"
    return if (clean.all { it.code in 32..126 }) {
      "\"$clean\" <$safeEmail>"
    } else {
      val b64 = Base64.getEncoder().encodeToString(clean.toByteArray(StandardCharsets.UTF_8))
      "=?UTF-8?B?$b64?= <$safeEmail>"
    }
  }

  private fun encodeHeaderIfNeeded(value: String): String {
    val clean = value.replace(Regex("[\\r\\n\\u0000]"), " ").trim()
    return if (clean.all { it.code in 32..126 }) {
      clean
    } else {
      val b64 = Base64.getEncoder().encodeToString(clean.toByteArray(StandardCharsets.UTF_8))
      "=?UTF-8?B?$b64?="
    }
  }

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
          if (sb.length in 65..1_048_576) {
            val decoded = runCatching { String(Base64.getDecoder().decode(sb.toString()), StandardCharsets.UTF_8) }.getOrNull()
            if (decoded != null) {
              AirMailCryptoEngine.unarmorEnvelope(decoded)?.let { return it }
            }
          }
          sb.setLength(0)
          inB64 = false
        } else if (sb.length < 1_048_576 &&
          t.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
        ) {
          sb.append(t)
        }
      }
    }
    if (sb.length in 65..1_048_576) {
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

  private fun extractLegacyMarkerBlob(rawBody: String, targetDir: File): Pair<String, File>? {
    val sIdx = rawBody.indexOf(BLOB_START_MARKER)
    if (sIdx < 0) return null
    val headerEnd = rawBody.indexOf("-----", sIdx + BLOB_START_MARKER.length)
    if (headerEnd < 0) return null
    val blobName = rawBody.substring(sIdx + BLOB_START_MARKER.length, headerEnd).trim()
    val eIdx = rawBody.indexOf(BLOB_END_MARKER, headerEnd + 5)
    if (eIdx < 0) return null

    val cleanB64 = rawBody.substring(headerEnd + 5, eIdx).replace(Regex("\\s"), "")
    if (cleanB64.isEmpty()) return null
    val bytes = decodeBase64Bounded(cleanB64, MAX_DECODED_ATTACHMENT_BYTES) ?: return null

    targetDir.mkdirs()
    val safeName = blobName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "blob_${System.currentTimeMillis()}.bin" }
    val dest = File(targetDir, safeName)
    return runCatching {
      dest.writeBytes(bytes)
      blobName to dest
    }.getOrNull()
  }

  private fun imapQuote(s: String): String {
    require(s.none { it == '\r' || it == '\n' || it == '\u0000' }) {
      "Invalid control characters in IMAP quoted string"
    }
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  }

  private class LineByteReader(private val input: BufferedInputStream) {
    fun readLineAscii(): String? {
      val baos = ByteArrayOutputStream(128)
      while (true) {
        val b = input.read()
        if (b == -1) {
          return if (baos.size() == 0) null else String(baos.toByteArray(), StandardCharsets.UTF_8)
        }
        if (b == '\n'.code) break
        if (b != '\r'.code) {
          if (baos.size() >= MAX_IMAP_LINE_BYTES) {
            error("IMAP response line exceeds safety limit")
          }
          baos.write(b)
        }
      }
      return String(baos.toByteArray(), StandardCharsets.UTF_8)
    }

    fun readExactBytes(count: Int): ByteArray {
      require(count in 0..MAX_IMAP_LITERAL_BYTES) { "IMAP literal size out of bounds ($count)" }
      val buf = ByteArray(count)
      var offset = 0
      while (offset < count) {
        val read = input.read(buf, offset, count - offset)
        if (read == -1) error("IMAP unexpected EOF in literal ($offset/$count)")
        offset += read
      }
      return buf
    }
  }
}
