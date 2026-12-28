package chat.simplex.p2p.mail

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

@Serializable
enum class AirMailDeliveryStatus {
  SENDING,
  SENT,
  DELIVERED,
  READ,
  FAILED
}

@Serializable
data class AirMailProfilePayload(
  val displayName: String,
  val fullName: String = "",
  val avatar: String? = null
)

@Serializable
data class AirMailMessage(
  val id: String,
  val sessionId: String,
  val outgoing: Boolean,
  val text: String,
  val sentAtMs: Long,
  val delivered: Boolean = true,
  val status: AirMailDeliveryStatus = AirMailDeliveryStatus.DELIVERED,
  val replyToId: String? = null,
  val replyToText: String? = null,
  val replyToSender: String? = null,
  val editedAtMs: Long? = null,
  val isDeleted: Boolean = false,
  val myReactions: Set<String> = emptySet(),
  val peerReactions: Set<String> = emptySet(),
  val attachmentPath: String? = null,
  val attachmentName: String? = null,
  val attachmentMime: String? = null,
  val attachmentKind: Byte = 0, // 0=none, 2=IMAGE, 3=VOICE, 4=FILE, 5=VIDEO
  val attachmentDurationMs: Int = 0,
  val attachmentPreview: String? = null,
  val ttlSeconds: Int = 0
)

@Serializable
data class AirMailChatMeta(
  val localAlias: String = "",
  val peerFullName: String = "",
  val peerAvatar: String? = null,
  val disappearingSeconds: Int = 0,
  val isVerified: Boolean = false,
  val isMuted: Boolean = false,
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF
)

@Serializable
data class AirMailChatSummary(
  val sessionId: String,
  val peerEmail: String,
  val peerDisplayName: String,
  val localAlias: String = "",
  val peerFullName: String = "",
  val peerAvatar: String? = null,
  val peerPq1Algo: String,
  val peerPq2Algo: String,
  val lastMessage: String,
  val lastTimestampMs: Long,
  val unreadCount: Int,
  val disappearingSeconds: Int = 0,
  val isVerified: Boolean = false,
  val isMuted: Boolean = false,
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF
) {
  val effectiveName: String
    get() = localAlias.trim().ifEmpty { peerDisplayName }
}

data class AirMailIncomingNotification(
  val sessionId: String,
  val senderName: String,
  val peerEmail: String,
  val previewText: String,
  val unreadCount: Int,
  val sentAtMs: Long
)

data class AirMailGeneratedInvite(
  val inviteId: String,
  val uri: String,
  val inviteSafetyCode: String,
  val createdAtMs: Long
)

typealias AirMailMessagesBySession = Map<String, List<AirMailMessage>>

data class AirMailSnapshot(
  val configured: Boolean = false,
  val syncStatus: String = "Not configured",
  val chats: List<AirMailChatSummary> = emptyList(),
  val messagesBySession: AirMailMessagesBySession = emptyMap()
)

@Serializable
private data class AirMailWireFrame(
  val type: String, // MSG | EDIT | DELETE | REACT | RECEIPT | PROFILE | TTL
  val msgId: String? = null,
  val text: String? = null,
  val replyToId: String? = null,
  val replyToText: String? = null,
  val replyToSender: String? = null,
  val ts: Long = 0L,
  val ttlSeconds: Int = 0,
  val emoji: String? = null,
  val added: Boolean = true,
  val receiptType: String? = null, // DELIVERED | READ
  val msgIds: List<String> = emptyList(),
  val displayName: String? = null,
  val fullName: String? = null,
  val avatar: String? = null,
  val fileDescriptor: AirMailFileDescriptor? = null
)

@Serializable
private data class AirMailFrameBatch(
  val v: Int = 2,
  val frames: List<AirMailWireFrame>
)

@Serializable
private data class AirMailOutboxEntry(
  val id: String,
  val sessionId: String,
  val toEmail: String,
  val envelope: AirMailOuterEnvelope,
  val subjectPrefix: String,
  val threadId: String,
  val blobName: String? = null,
  val blobFilePath: String? = null,
  val trackedMsgIds: List<String> = emptyList(),
  val createdAtMs: Long = 0L,
  val attempts: Int = 0,
  val nextRetryAtMs: Long = 0L,
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF
)

@Serializable
private data class AirMailDiskState(
  val account: AirMailAccountConfig? = null,
  val identity: AirMailLocalIdentity? = null,
  val sessions: MutableMap<String, AirMailRatchetSession> = mutableMapOf(),
  val messagesBySession: MutableMap<String, MutableList<AirMailMessage>> = mutableMapOf(),
  val unreadBySession: MutableMap<String, Int> = mutableMapOf(),
  val metaBySession: MutableMap<String, AirMailChatMeta> = mutableMapOf(),
  val processedUids: MutableSet<Long> = mutableSetOf(),
  val processedMailKeys: MutableSet<String> = mutableSetOf(),
  val pendingInvites: MutableMap<String, AirMailPendingInvite> = mutableMapOf(),
  val pendingOutbox: MutableList<AirMailOutboxEntry> = mutableListOf()
)

private data class QueuedOutgoingItem(
  val frame: AirMailWireFrame,
  val trackedMsgId: String? = null
)

object AirMailManager {
  const val INVITE_PREFIX = "airmail://v1#"
  const val INVITE_PREFIX_V2 = "airmail://v2#"
  const val KIND_NONE: Byte = 0
  const val KIND_IMAGE: Byte = 2
  const val KIND_VOICE: Byte = 3
  const val KIND_FILE: Byte = 4
  const val KIND_VIDEO: Byte = 5

  private const val FRAME_BATCH_PREFIX = "AMF2|"

  // Adaptive IMAP polling intervals
  private const val ACTIVE_CHAT_POLL_MS = 18_000L
  private const val FOREGROUND_POLL_MS = 40_000L
  private const val BACKGROUND_POLL_MS = 75_000L
  private const val IDLE_BACKGROUND_POLL_MS = 150_000L
  private const val IDLE_THRESHOLD_MS = 10L * 60L * 1000L
  private const val POLL_SLICE_MS = 3_000L

  // Anti-spam outgoing burst coalescing & SMTP pacing
  private const val BURST_DEBOUNCE_MS = 2_000L
  private const val MAX_BURST_HOLD_MS = 8_000L
  private const val CONTROL_COALESCE_MS = 10_000L
  private const val RECEIPT_COALESCE_MS = 4_000L
  private const val MIN_SMTP_GAP_MS = 10_000L
  private const val SMTP_JITTER_MS = 3_000L
  private const val MAX_EMAILS_PER_HOUR = 45
  private const val HIGH_VOLUME_GAP_MS = 60_000L
  private const val MAX_OUTBOX_ATTEMPTS = 12

  private val THREAD_TOPICS = listOf(
    "Sync notes",
    "Project backup",
    "Status log",
    "Draft archive",
    "Schedule update",
    "Document copy",
    "Workspace sync",
    "Activity summary"
  )

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
  }

  private val wireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  private val mutex = Mutex()
  private val smtpSendMutex = Mutex()
  private val persistLock = Any()
  private val pollingNow = AtomicBoolean(false)
  private var pollingJob: Job? = null

  @Volatile private var loaded = false
  @Volatile private var openSessionId: String? = null
  @Volatile private var appInForeground: Boolean = true
  @Volatile private var localProfileProvider: (() -> AirMailProfilePayload)? = null
  @Volatile private var incomingNotificationListener: ((AirMailIncomingNotification) -> Unit)? = null
  @Volatile private var sessionOpenedListener: ((String) -> Unit)? = null
  @Volatile private var wakeLockAcquirer: ((tag: String, timeoutMs: Long) -> (() -> Unit)?)? = null
  @Volatile private var outboxChangedListener: ((hasPending: Boolean) -> Unit)? = null

  private val pendingOutgoing = ConcurrentHashMap<String, MutableList<QueuedOutgoingItem>>()
  private val outgoingFirstQueuedAt = ConcurrentHashMap<String, Long>()
  private val outgoingFlushJobs = ConcurrentHashMap<String, Job>()

  private val pendingControlFrames = ConcurrentHashMap<String, MutableList<AirMailWireFrame>>()
  private val controlFlushJobs = ConcurrentHashMap<String, Job>()

  private val decryptFailureCounts = ConcurrentHashMap<String, Int>()

  private val smtpSendTimestamps = ArrayDeque<Long>()
  private val lastSmtpSentAtMs = AtomicLong(0L)
  private val smtpBackoffUntilMs = AtomicLong(0L)
  private val smtpConsecutiveErrors = AtomicInteger(0)

  private val lastMailActivityAtMs = AtomicLong(System.currentTimeMillis())
  private val lastPollCompletedAtMs = AtomicLong(0L)
  private val imapBackoffUntilMs = AtomicLong(0L)
  private val imapConsecutiveErrors = AtomicInteger(0)

  private var diskState = AirMailDiskState()

  private val _snapshotFlow = MutableStateFlow(AirMailSnapshot())
  val snapshotFlow: StateFlow<AirMailSnapshot> = _snapshotFlow.asStateFlow()

  private val _chatsFlow = MutableStateFlow<List<AirMailChatSummary>>(emptyList())
  val chatsFlow: StateFlow<List<AirMailChatSummary>> = _chatsFlow.asStateFlow()

  private val _messagesFlow = MutableStateFlow<AirMailMessagesBySession>(emptyMap())
  val messagesFlow: StateFlow<AirMailMessagesBySession> = _messagesFlow.asStateFlow()

  private val _configuredFlow = MutableStateFlow(false)
  val configuredFlow: StateFlow<Boolean> = _configuredFlow.asStateFlow()

  private val _syncStatusFlow = MutableStateFlow("Not configured")
  val syncStatusFlow: StateFlow<String> = _syncStatusFlow.asStateFlow()

  private fun storageDir(): File = File(getAppFilePath("flex_settings_dir/airmail")).apply { mkdirs() }
  private fun tempBlobDir(): File = File(storageDir(), "tmp_blobs").apply { mkdirs() }
  private fun outboxBlobDir(): File = File(storageDir(), "outbox_blobs").apply { mkdirs() }
  private fun stateFile(): File = File(storageDir(), "airmail_state.json")

  fun setLocalProfileProvider(provider: () -> AirMailProfilePayload) {
    localProfileProvider = provider
  }

  fun setIncomingNotificationListener(listener: ((AirMailIncomingNotification) -> Unit)?) {
    incomingNotificationListener = listener
  }

  fun setSessionOpenedListener(listener: ((String) -> Unit)?) {
    sessionOpenedListener = listener
  }

  /**
   * Platform hook (Android) to hold a short PARTIAL_WAKE_LOCK during active IMAP/SMTP I/O
   * so background sends and file uploads never stall when the screen turns off.
   */
  fun setWakeLockAcquirer(acquirer: ((tag: String, timeoutMs: Long) -> (() -> Unit)?)?) {
    wakeLockAcquirer = acquirer
  }

  fun setOutboxChangedListener(listener: ((hasPending: Boolean) -> Unit)?) {
    outboxChangedListener = listener
  }

  fun hasPendingOutbox(): Boolean = synchronized(persistLock) {
    diskState.pendingOutbox.isNotEmpty() ||
      pendingOutgoing.values.any { q -> synchronized(q) { q.isNotEmpty() } } ||
      pendingControlFrames.values.any { q -> synchronized(q) { q.isNotEmpty() } }
  }

  fun isRecentlyActive(): Boolean =
    (System.currentTimeMillis() - lastMailActivityAtMs.get()) < IDLE_THRESHOLD_MS

  fun setAppInForeground(inForeground: Boolean) {
    val changed = appInForeground != inForeground
    appInForeground = inForeground
    if (inForeground && changed) {
      lastMailActivityAtMs.set(System.currentTimeMillis())
      imapBackoffUntilMs.set(0L)
      openSessionId?.let { sid -> setOpenSession(sid) }
      if (diskState.account != null && diskState.identity != null) {
        ensurePollingStarted()
        triggerBackgroundSyncAsync(forceOutbox = true)
      }
    } else if (!inForeground && changed) {
      // Immediately commit & send any messages/receipts queued right before minimizing the app
      scope.launch {
        flushAllBurstQueuesToOutbox()
        if (hasPendingOutbox()) {
          flushPendingOutbox(allowPacingWait = true)
        }
      }
    }
  }

  fun currentLocalProfile(): AirMailProfilePayload {
    val provided = runCatching { localProfileProvider?.invoke() }.getOrNull()
    if (provided != null) return provided
    return AirMailProfilePayload(displayName = diskState.identity?.displayName ?: "SimpleX User")
  }

  fun isAirMailInviteUri(raw: String?): Boolean {
    val t = raw?.trim() ?: return false
    return t.startsWith(INVITE_PREFIX_V2, ignoreCase = true) ||
      t.startsWith(INVITE_PREFIX, ignoreCase = true)
  }

  fun ensureLoaded() {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      loaded = true
      runCatching {
        val f = stateFile()
        if (f.exists()) {
          diskState = json.decodeFromString(AirMailDiskState.serializer(), f.readText())
        }
      }
      pruneExpiredMessagesLocked()
      if (diskState.account != null && diskState.identity != null) {
        _syncStatusFlow.value = "Active • FLEX Q1"
      }
      publishFlows()
      if (diskState.account != null && diskState.identity != null) {
        ensurePollingStarted()
        if (diskState.pendingOutbox.isNotEmpty()) {
          scope.launch { flushPendingOutbox(allowPacingWait = false) }
        }
      }
    }
  }

  fun currentAccount(): AirMailAccountConfig? {
    ensureLoaded()
    return diskState.account
  }

  fun currentIdentity(): AirMailLocalIdentity? {
    ensureLoaded()
    return diskState.identity
  }

  fun safetyFingerprintFor(sessionId: String): String? {
    ensureLoaded()
    val local = diskState.identity ?: return null
    val session = diskState.sessions[sessionId] ?: return null
    return AirMailCryptoEngine.computeSafetyFingerprint(local, session)
  }

  fun testAndConfigureAccount(
    account: AirMailAccountConfig,
    displayName: String,
    regenerateKeys: Boolean = false,
    onComplete: (Result<AirMailLocalIdentity>) -> Unit
  ) {
    scope.launch {
      setSyncStatus("Verifying IMAP & SMTP credentials...")
      val verifyRes = AirMailTransport.verifyAccount(account)
      val finalRes = if (verifyRes.isFailure) {
        setSyncStatus("Auth failed: ${verifyRes.exceptionOrNull()?.message}")
        Result.failure(verifyRes.exceptionOrNull() ?: IllegalStateException("Auth failed"))
      } else {
        mutex.withLock {
          runCatching {
            ensureLoaded()
            val existingId = diskState.identity
            val identity = if (
              existingId != null &&
              !regenerateKeys &&
              existingId.email.equals(account.email, ignoreCase = true)
            ) {
              existingId.copy(displayName = displayName.trim().ifEmpty { existingId.displayName })
            } else {
              AirMailCryptoEngine.generateLocalIdentity(account.email, displayName)
            }
            diskState = diskState.copy(account = account, identity = identity)
            persist()
            smtpBackoffUntilMs.set(0L)
            smtpConsecutiveErrors.set(0)
            imapBackoffUntilMs.set(0L)
            imapConsecutiveErrors.set(0)
            decryptFailureCounts.clear()
            _syncStatusFlow.value = "Active • FLEX Q1"
            publishFlows()
            startPolling()
            identity
          }
        }
      }
      withContext(Dispatchers.Main) { onComplete(finalRes) }
    }
  }

  fun generateNewInvite(): AirMailGeneratedInvite? {
    ensureLoaded()
    val local = diskState.identity ?: return null
    val pending = AirMailCryptoEngine.generatePendingInvite()
    synchronized(persistLock) {
      diskState.pendingInvites[pending.inviteId] = pending
      if (diskState.pendingInvites.size > 64) {
        val oldest = diskState.pendingInvites.values.minByOrNull { it.createdAtMs }
        if (oldest != null) diskState.pendingInvites.remove(oldest.inviteId)
      }
      persist()
    }
    val compact = AirMailCryptoEngine.buildCompactInvite(
      local = local,
      invite = pending,
      displayNameOverride = currentLocalProfile().displayName
    )
    val compactBytes = wireJson.encodeToString(AirMailCompactInvite.serializer(), compact)
      .toByteArray(Charsets.UTF_8)
    val uri = INVITE_PREFIX_V2 + AirMailPrimitives.b64Encode(compactBytes)
    val code = AirMailCryptoEngine.computeInviteSafetyCode(local, pending)
    return AirMailGeneratedInvite(
      inviteId = pending.inviteId,
      uri = uri,
      inviteSafetyCode = code,
      createdAtMs = pending.createdAtMs
    )
  }

  fun exportInviteUri(): String? = generateNewInvite()?.uri

  fun connectFromInviteUri(rawUri: String): Result<AirMailRatchetSession> = runCatching {
    ensureLoaded()
    val local = diskState.identity ?: error("Configure AirMessage Mail account first")
    val trimmed = rawUri.trim()

    val (peerEmail, session) = when {
      trimmed.startsWith(INVITE_PREFIX_V2, ignoreCase = true) -> {
        val payload = trimmed.substring(INVITE_PREFIX_V2.length)
        val decoded = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
        val compact = wireJson.decodeFromString(AirMailCompactInvite.serializer(), decoded)
        compact.e to AirMailCryptoEngine.initSessionFromCompactInvite(local, compact)
      }
      trimmed.startsWith(INVITE_PREFIX, ignoreCase = true) -> {
        val payload = trimmed.substring(INVITE_PREFIX.length)
        val decoded = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
        val peerBundle = json.decodeFromString(AirMailPublicBundle.serializer(), decoded)
        peerBundle.email to AirMailCryptoEngine.initSessionAsInitiator(local, peerBundle)
      }
      else -> error("Not a valid AirMessage Mail invite link")
    }

    synchronized(persistLock) {
      val existing = diskState.sessions.values.firstOrNull {
        it.peerEmail.equals(peerEmail, ignoreCase = true)
      }
      if (existing != null) {
        migrateSessionDataLocked(oldSessionId = existing.sessionId, newSession = session)
      } else {
        diskState.sessions[session.sessionId] = session
        diskState.messagesBySession.getOrPut(session.sessionId) { mutableListOf() }
        diskState.metaBySession.getOrPut(session.sessionId) {
          AirMailChatMeta(stealthPreset = AirMailStealthPreset.OFF)
        }
      }
      persist()
    }
    publishFlows()
    queueLocalProfileFrame(session.sessionId)
    session
  }

  fun setOpenSession(sessionId: String?) {
    openSessionId = sessionId
    if (sessionId == null) return
    lastMailActivityAtMs.set(System.currentTimeMillis())
    runCatching { sessionOpenedListener?.invoke(sessionId) }
    scope.launch {
      var readIds: List<String> = emptyList()
      mutex.withLock {
        var changed = false
        if ((diskState.unreadBySession[sessionId] ?: 0) > 0) {
          diskState.unreadBySession[sessionId] = 0
          changed = true
        }
        val list = diskState.messagesBySession[sessionId]
        if (list != null) {
          val newlyRead = mutableListOf<String>()
          for (i in list.indices) {
            val m = list[i]
            if (!m.outgoing && !m.isDeleted && m.status != AirMailDeliveryStatus.READ) {
              list[i] = m.copy(status = AirMailDeliveryStatus.READ)
              newlyRead.add(m.id)
            }
          }
          if (newlyRead.isNotEmpty()) {
            readIds = newlyRead.takeLast(48)
            changed = true
          }
        }
        if (changed) {
          persist()
          publishFlows()
        }
      }
      if (readIds.isNotEmpty()) {
        queueControlFrame(
          sessionId = sessionId,
          frame = AirMailWireFrame(type = "RECEIPT", receiptType = "READ", msgIds = readIds),
          delayMs = RECEIPT_COALESCE_MS
        )
      }
    }
  }

  suspend fun sendTextMessage(
    sessionId: String,
    text: String,
    replyToId: String? = null,
    ttlSeconds: Int? = null
  ): AirMailMessage? {
    val clean = text.trim()
    if (clean.isEmpty()) return null
    lastMailActivityAtMs.set(System.currentTimeMillis())

    val prepared = mutex.withLock {
      ensureLoaded()
      val session = diskState.sessions[sessionId] ?: return@withLock null
      val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
      val msgs = diskState.messagesBySession.getOrPut(sessionId) { mutableListOf() }
      val replyTarget = replyToId?.let { rid -> msgs.firstOrNull { it.id == rid } }
      val replySender = when {
        replyTarget == null -> null
        replyTarget.outgoing -> currentLocalProfile().displayName
        else -> meta.localAlias.ifBlank { session.peerDisplayName }
      }
      val replySnippet = replyTarget?.let {
        it.text.ifBlank { it.attachmentName ?: "Attachment" }.take(120)
      }
      val effectiveTtl = (ttlSeconds?.takeIf { it > 0 } ?: meta.disappearingSeconds).coerceAtLeast(0)
      val msg = AirMailMessage(
        id = UUID.randomUUID().toString(),
        sessionId = sessionId,
        outgoing = true,
        text = clean,
        sentAtMs = System.currentTimeMillis(),
        delivered = false,
        status = AirMailDeliveryStatus.SENDING,
        replyToId = replyTarget?.id,
        replyToText = replySnippet,
        replyToSender = replySender,
        ttlSeconds = effectiveTtl
      )
      msgs.add(msg)
      persist()
      publishFlows()
      msg
    } ?: return null

    val wireFrame = AirMailWireFrame(
      type = "MSG",
      msgId = prepared.id,
      text = prepared.text,
      replyToId = prepared.replyToId,
      replyToText = prepared.replyToText,
      replyToSender = prepared.replyToSender,
      ts = prepared.sentAtMs,
      ttlSeconds = prepared.ttlSeconds
    )
    enqueueOutgoingFrame(sessionId, QueuedOutgoingItem(wireFrame, trackedMsgId = prepared.id))

    return prepared
  }

  suspend fun sendBinaryAttachment(
    sessionId: String,
    kind: Byte,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
    caption: String = "",
    durationMs: Int = 0,
    previewBase64: String? = null,
    replyToId: String? = null,
    ttlSeconds: Int? = null
  ): AirMailMessage? {
    if (bytes.isEmpty() || bytes.size > AirMailFileCrypto.MAX_SINGLE_MAIL_FILE_BYTES) return null
    lastMailActivityAtMs.set(System.currentTimeMillis())

    val msgId = UUID.randomUUID().toString()
    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "attachment.bin" }
    val appFile = File(getAppFilePath("airmail_${msgId}_$safeName"))
    runCatching { appFile.writeBytes(bytes) }.getOrNull() ?: return null

    val prepared = mutex.withLock {
      ensureLoaded()
      val session = diskState.sessions[sessionId] ?: return@withLock null
      val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
      val msgs = diskState.messagesBySession.getOrPut(sessionId) { mutableListOf() }
      val replyTarget = replyToId?.let { rid -> msgs.firstOrNull { it.id == rid } }
      val replySender = when {
        replyTarget == null -> null
        replyTarget.outgoing -> currentLocalProfile().displayName
        else -> meta.localAlias.ifBlank { session.peerDisplayName }
      }
      val replySnippet = replyTarget?.let {
        it.text.ifBlank { it.attachmentName ?: "Attachment" }.take(120)
      }
      val effectiveTtl = (ttlSeconds?.takeIf { it > 0 } ?: meta.disappearingSeconds).coerceAtLeast(0)
      val msg = AirMailMessage(
        id = msgId,
        sessionId = sessionId,
        outgoing = true,
        text = caption.trim(),
        sentAtMs = System.currentTimeMillis(),
        delivered = false,
        status = AirMailDeliveryStatus.SENDING,
        replyToId = replyTarget?.id,
        replyToText = replySnippet,
        replyToSender = replySender,
        attachmentPath = appFile.absolutePath,
        attachmentName = fileName,
        attachmentMime = mimeType,
        attachmentKind = kind,
        attachmentDurationMs = durationMs.coerceAtLeast(0),
        attachmentPreview = previewBase64,
        ttlSeconds = effectiveTtl
      )
      msgs.add(msg)
      persist()
      publishFlows()
      msg
    } ?: return null

    scope.launch {
      val releaseLock = acquireWakeLock("AirMailFileTx", 120_000L)
      val encryptedOutboxBlob = File(outboxBlobDir(), "enc_${prepared.id}.bin")
      try {
        val desc = AirMailFileCrypto.encryptFile(
          sourceFile = appFile,
          encryptedDestFile = encryptedOutboxBlob,
          originalFileName = fileName,
          mimeType = mimeType,
          kind = kindToWireLabel(kind),
          durationSec = (durationMs / 1000).coerceAtLeast(0),
          previewBase64 = previewBase64
        )
        val wireFrame = AirMailWireFrame(
          type = "MSG",
          msgId = prepared.id,
          text = prepared.text,
          replyToId = prepared.replyToId,
          replyToText = prepared.replyToText,
          replyToSender = prepared.replyToSender,
          ts = prepared.sentAtMs,
          ttlSeconds = prepared.ttlSeconds,
          fileDescriptor = desc
        )
        outgoingFlushJobs.remove(sessionId)?.cancel()
        outgoingFirstQueuedAt.remove(sessionId)
        val queuedText = drainPendingOutgoing(sessionId)
        val itemsToSend = queuedText + QueuedOutgoingItem(wireFrame, trackedMsgId = prepared.id)
        val committed = commitItemsToOutbox(
          sessionId = sessionId,
          items = itemsToSend,
          blobName = desc.blobName,
          persistentBlobFile = encryptedOutboxBlob
        )
        if (committed) {
          flushPendingOutbox(allowPacingWait = true)
        } else {
          runCatching { encryptedOutboxBlob.delete() }
          updateOutgoingMessageStatuses(sessionId, itemsToSend.mapNotNull { it.trackedMsgId }, ok = false)
        }
      } catch (t: Throwable) {
        setSyncStatus("File send err: ${t.message ?: "io"}")
        updateOutgoingMessageStatuses(sessionId, listOf(prepared.id), ok = false)
        runCatching { encryptedOutboxBlob.delete() }
      } finally {
        releaseLock?.invoke()
      }
    }

    return prepared
  }

  fun editMessage(sessionId: String, msgId: String, newText: String) {
    val clean = newText.trim()
    if (clean.isEmpty()) return
    scope.launch {
      val now = System.currentTimeMillis()
      val updated = mutex.withLock {
        val list = diskState.messagesBySession[sessionId] ?: return@withLock false
        val idx = list.indexOfFirst { it.id == msgId && it.outgoing && !it.isDeleted }
        if (idx < 0) return@withLock false
        list[idx] = list[idx].copy(text = clean, editedAtMs = now)
        persist()
        publishFlows()
        true
      }
      if (updated) {
        enqueueOutgoingFrame(
          sessionId,
          QueuedOutgoingItem(AirMailWireFrame(type = "EDIT", msgId = msgId, text = clean, ts = now))
        )
      }
    }
  }

  fun deleteMessages(sessionId: String, msgIds: Set<String>, forEveryone: Boolean) {
    if (msgIds.isEmpty()) return
    scope.launch {
      val q = pendingOutgoing[sessionId]
      val removedFromQueue = mutableSetOf<String>()
      if (q != null) {
        synchronized(q) {
          val it = q.iterator()
          while (it.hasNext()) {
            val item = it.next()
            if (item.trackedMsgId != null && item.trackedMsgId in msgIds) {
              removedFromQueue.add(item.trackedMsgId)
              it.remove()
            }
          }
        }
      }

      mutex.withLock {
        val list = diskState.messagesBySession[sessionId] ?: return@withLock
        if (forEveryone) {
          for (i in list.indices) {
            val m = list[i]
            if (m.id in msgIds) {
              m.attachmentPath?.let { runCatching { File(it).delete() } }
              list[i] = m.copy(
                text = "",
                isDeleted = true,
                myReactions = emptySet(),
                peerReactions = emptySet(),
                attachmentPath = null,
                attachmentName = null,
                attachmentMime = null,
                attachmentKind = KIND_NONE,
                attachmentPreview = null
              )
            }
          }
        } else {
          list.filter { it.id in msgIds }.forEach { m ->
            m.attachmentPath?.let { runCatching { File(it).delete() } }
          }
          list.removeAll { it.id in msgIds }
        }
        persist()
        publishFlows()
      }
      if (forEveryone) {
        val remoteIds = msgIds - removedFromQueue
        remoteIds.forEach { id ->
          enqueueOutgoingFrame(sessionId, QueuedOutgoingItem(AirMailWireFrame(type = "DELETE", msgId = id)))
        }
      }
    }
  }

  fun setReaction(sessionId: String, msgId: String, emoji: String, add: Boolean) {
    scope.launch {
      val changed = mutex.withLock {
        val list = diskState.messagesBySession[sessionId] ?: return@withLock false
        val idx = list.indexOfFirst { it.id == msgId && !it.isDeleted }
        if (idx < 0) return@withLock false
        val cur = list[idx]
        val next = if (add) cur.myReactions + emoji else cur.myReactions - emoji
        if (next == cur.myReactions) return@withLock false
        list[idx] = cur.copy(myReactions = next)
        persist()
        publishFlows()
        true
      }
      if (changed) {
        queueControlFrame(
          sessionId,
          AirMailWireFrame(type = "REACT", msgId = msgId, emoji = emoji, added = add),
          delayMs = CONTROL_COALESCE_MS
        )
      }
    }
  }

  fun setDisappearingTimer(sessionId: String, seconds: Int) {
    val clamped = seconds.coerceAtLeast(0)
    scope.launch {
      mutex.withLock {
        val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
        diskState.metaBySession[sessionId] = meta.copy(disappearingSeconds = clamped)
        persist()
        publishFlows()
      }
      enqueueOutgoingFrame(sessionId, QueuedOutgoingItem(AirMailWireFrame(type = "TTL", ttlSeconds = clamped)))
    }
  }

  fun setLocalAlias(sessionId: String, alias: String) {
    scope.launch {
      mutex.withLock {
        val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
        diskState.metaBySession[sessionId] = meta.copy(localAlias = alias.trim())
        persist()
        publishFlows()
      }
    }
  }

  fun setVerified(sessionId: String, verified: Boolean) {
    scope.launch {
      mutex.withLock {
        val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
        diskState.metaBySession[sessionId] = meta.copy(isVerified = verified)
        persist()
        publishFlows()
      }
    }
  }

  fun setStealthPreset(sessionId: String, preset: AirMailStealthPreset) {
    scope.launch {
      mutex.withLock {
        val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
        diskState.metaBySession[sessionId] = meta.copy(stealthPreset = preset)
        persist()
        publishFlows()
      }
    }
  }

  fun setMuted(sessionId: String, muted: Boolean) {
    scope.launch {
      mutex.withLock {
        val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
        diskState.metaBySession[sessionId] = meta.copy(isMuted = muted)
        persist()
        publishFlows()
      }
    }
  }

  fun syncLocalProfile(sessionId: String) {
    val profile = currentLocalProfile()
    queueControlFrame(
      sessionId,
      AirMailWireFrame(
        type = "PROFILE",
        displayName = profile.displayName,
        fullName = profile.fullName,
        avatar = profile.avatar?.takeIf { it.length <= 24_000 }
      ),
      delayMs = BURST_DEBOUNCE_MS
    )
  }

  fun clearHistory(sessionId: String) {
    scope.launch {
      mutex.withLock {
        diskState.messagesBySession[sessionId]?.forEach { m ->
          m.attachmentPath?.let { runCatching { File(it).delete() } }
        }
        diskState.messagesBySession[sessionId] = mutableListOf()
        diskState.unreadBySession[sessionId] = 0
        persist()
        publishFlows()
      }
    }
  }

  fun deleteSession(sessionId: String) {
    scope.launch {
      outgoingFlushJobs.remove(sessionId)?.cancel()
      outgoingFirstQueuedAt.remove(sessionId)
      pendingOutgoing.remove(sessionId)
      controlFlushJobs.remove(sessionId)?.cancel()
      pendingControlFrames.remove(sessionId)
      mutex.withLock {
        diskState.pendingOutbox.filter { it.sessionId == sessionId }.forEach { entry ->
          entry.blobFilePath?.let { runCatching { File(it).delete() } }
        }
        diskState.pendingOutbox.removeAll { it.sessionId == sessionId }
        diskState.messagesBySession[sessionId]?.forEach { m ->
          m.attachmentPath?.let { runCatching { File(it).delete() } }
        }
        diskState.sessions.remove(sessionId)
        diskState.messagesBySession.remove(sessionId)
        diskState.unreadBySession.remove(sessionId)
        diskState.metaBySession.remove(sessionId)
        persist()
        publishFlows()
      }
      notifyOutboxState()
    }
  }

  fun ensurePollingStarted() {
    ensureLoaded()
    if (diskState.account == null || diskState.identity == null) return
    if (pollingJob?.isActive == true) return
    startPolling()
  }

  fun startPolling() {
    ensureLoaded()
    if (diskState.account == null || diskState.identity == null) return
    pollingJob?.cancel()
    pollingJob = scope.launch {
      while (isActive) {
        val now = System.currentTimeMillis()
        if (hasPendingOutbox()) {
          flushAllBurstQueuesToOutbox()
          flushPendingOutbox(allowPacingWait = false)
        }
        if (now >= imapBackoffUntilMs.get()) {
          pollOnceInternal()
        }
        var elapsed = 0L
        val jitter = Random.nextLong(0L, 4_000L)
        while (isActive) {
          val baseInterval = computePollIntervalMs()
          val targetInterval = baseInterval + jitter
          if (elapsed >= targetInterval) break
          val step = minOf(POLL_SLICE_MS, targetInterval - elapsed)
          delay(step)
          elapsed += step
        }
      }
    }
  }

  private fun computePollIntervalMs(): Long {
    val now = System.currentTimeMillis()
    val backoffLeft = imapBackoffUntilMs.get() - now
    if (backoffLeft > 0L) return backoffLeft.coerceAtMost(600_000L)
    return when {
      appInForeground && openSessionId != null -> ACTIVE_CHAT_POLL_MS
      appInForeground -> FOREGROUND_POLL_MS
      hasPendingOutbox() -> 45_000L
      (now - lastMailActivityAtMs.get()) > IDLE_THRESHOLD_MS -> IDLE_BACKGROUND_POLL_MS
      else -> BACKGROUND_POLL_MS
    }
  }

  fun stopPolling() {
    pollingJob?.cancel()
    pollingJob = null
  }

  fun pollNow() {
    imapBackoffUntilMs.set(0L)
    decryptFailureCounts.clear()
    triggerBackgroundSyncAsync(forceOutbox = true)
  }

  fun triggerBackgroundSyncAsync(forceOutbox: Boolean = false) {
    scope.launch {
      syncAndFlushBackground(forceOutbox = forceOutbox)
    }
  }

  suspend fun pollOnceNow(): Int = withContext(Dispatchers.IO) {
    syncAndFlushBackground(forceOutbox = false).second
  }

  /**
   * Complete background cycle safe for AlarmManager / WorkManager / NetworkCallback:
   * 1. Flushes any in-memory burst & control queues to persistent disk outbox.
   * 2. Delivers due persistent outbox messages/files/receipts over SMTP.
   * 3. Polls IMAP (INBOX + Spam) for incoming messages/files/receipts.
   * Returns (sentCount to receivedCount).
   */
  suspend fun syncAndFlushBackground(forceOutbox: Boolean = false): Pair<Int, Int> = withContext(Dispatchers.IO) {
    ensureLoaded()
    if (diskState.account == null || diskState.identity == null) return@withContext (0 to 0)

    val releaseLock = acquireWakeLock("AirMailBgSync", 90_000L)
    try {
      flushAllBurstQueuesToOutbox()
      val sent = flushPendingOutbox(allowPacingWait = forceOutbox, forceIgnoreRetryTime = forceOutbox)
      val received = if (forceOutbox || (System.currentTimeMillis() - lastPollCompletedAtMs.get()) >= 10_000L) {
        pollOnceInternal()
      } else {
        0
      }
      sent to received
    } finally {
      releaseLock?.invoke()
    }
  }

  private fun acquireWakeLock(tag: String, timeoutMs: Long): (() -> Unit)? =
    runCatching { wakeLockAcquirer?.invoke(tag, timeoutMs) }.getOrNull()

  private fun notifyOutboxState() {
    val pending = hasPendingOutbox()
    runCatching { outboxChangedListener?.invoke(pending) }
  }

  private fun migrateSessionDataLocked(oldSessionId: String, newSession: AirMailRatchetSession) {
    if (oldSessionId == newSession.sessionId) {
      diskState.sessions[newSession.sessionId] = newSession
      return
    }
    val oldMsgs = diskState.messagesBySession.remove(oldSessionId).orEmpty()
      .map { it.copy(sessionId = newSession.sessionId) }
    val oldUnread = diskState.unreadBySession.remove(oldSessionId) ?: 0
    val oldMeta = diskState.metaBySession.remove(oldSessionId) ?: AirMailChatMeta()
    diskState.sessions.remove(oldSessionId)

    diskState.sessions[newSession.sessionId] = newSession
    val targetMsgs = diskState.messagesBySession.getOrPut(newSession.sessionId) { mutableListOf() }
    val existingIds = targetMsgs.mapTo(HashSet()) { it.id }
    oldMsgs.forEach { if (it.id !in existingIds) targetMsgs.add(it) }
    targetMsgs.sortBy { it.sentAtMs }

    diskState.unreadBySession[newSession.sessionId] = (diskState.unreadBySession[newSession.sessionId] ?: 0) + oldUnread
    diskState.metaBySession[newSession.sessionId] = oldMeta.copy(isVerified = false)
  }

  private fun enqueueOutgoingFrame(sessionId: String, item: QueuedOutgoingItem) {
    val queue = pendingOutgoing.computeIfAbsent(sessionId) { mutableListOf() }
    synchronized(queue) { queue.add(item) }
    notifyOutboxState()

    val now = System.currentTimeMillis()
    val firstAt = outgoingFirstQueuedAt.putIfAbsent(sessionId, now) ?: now
    val alreadyWaited = (now - firstAt).coerceAtLeast(0L)
    val delayMs = if (!appInForeground) {
      250L
    } else {
      minOf(BURST_DEBOUNCE_MS, (MAX_BURST_HOLD_MS - alreadyWaited).coerceAtLeast(250L))
    }

    outgoingFlushJobs.remove(sessionId)?.cancel()
    outgoingFlushJobs[sessionId] = scope.launch {
      delay(delayMs)
      outgoingFirstQueuedAt.remove(sessionId)
      val drained = drainPendingOutgoing(sessionId)
      if (drained.isNotEmpty()) {
        val committed = commitItemsToOutbox(sessionId, drained)
        if (committed) {
          flushPendingOutbox(allowPacingWait = true)
        } else {
          updateOutgoingMessageStatuses(sessionId, drained.mapNotNull { it.trackedMsgId }, ok = false)
        }
      }
    }
  }

  private suspend fun flushAllBurstQueuesToOutbox() {
    val sessionIds = pendingOutgoing.keys.toList()
    for (sid in sessionIds) {
      outgoingFlushJobs.remove(sid)?.cancel()
      outgoingFirstQueuedAt.remove(sid)
      val drained = drainPendingOutgoing(sid)
      if (drained.isNotEmpty()) {
        val ok = commitItemsToOutbox(sid, drained)
        if (!ok) {
          updateOutgoingMessageStatuses(sid, drained.mapNotNull { it.trackedMsgId }, ok = false)
        }
      }
    }
    val controlSessionIds = pendingControlFrames.keys.toList()
    for (sid in controlSessionIds) {
      controlFlushJobs.remove(sid)?.cancel()
      val drained = drainPendingControlFrames(sid)
      if (drained.isNotEmpty()) {
        commitItemsToOutbox(sid, drained.map { QueuedOutgoingItem(it) })
      }
    }
  }

  private fun drainPendingOutgoing(sessionId: String): List<QueuedOutgoingItem> {
    val queue = pendingOutgoing.remove(sessionId) ?: return emptyList()
    synchronized(queue) { return queue.toList() }
  }

  private suspend fun updateOutgoingMessageStatuses(sessionId: String, msgIds: List<String>, ok: Boolean) {
    if (msgIds.isEmpty()) return
    val idSet = msgIds.toSet()
    mutex.withLock {
      val list = diskState.messagesBySession[sessionId] ?: return@withLock
      var changed = false
      for (i in list.indices) {
        val cur = list[i]
        if (cur.id in idSet) {
          val nextStatus = if (ok) {
            if (cur.status == AirMailDeliveryStatus.DELIVERED || cur.status == AirMailDeliveryStatus.READ) cur.status
            else AirMailDeliveryStatus.SENT
          } else {
            AirMailDeliveryStatus.FAILED
          }
          list[i] = cur.copy(delivered = ok, status = nextStatus)
          changed = true
        }
      }
      if (changed) {
        persist()
        publishFlows()
      }
    }
  }

  private fun queueLocalProfileFrame(sessionId: String) {
    val profile = currentLocalProfile()
    queueControlFrame(
      sessionId,
      AirMailWireFrame(
        type = "PROFILE",
        displayName = profile.displayName,
        fullName = profile.fullName,
        avatar = profile.avatar?.takeIf { it.length <= 24_000 }
      ),
      delayMs = CONTROL_COALESCE_MS
    )
  }

  private fun queueControlFrame(sessionId: String, frame: AirMailWireFrame, delayMs: Long = CONTROL_COALESCE_MS) {
    val queue = pendingControlFrames.computeIfAbsent(sessionId) { mutableListOf() }
    synchronized(queue) {
      when (frame.type) {
        "RECEIPT" -> {
          // If READ is queued for msgIds, drop redundant DELIVERED entries for the same IDs
          if (frame.receiptType == "READ") {
            val readSet = frame.msgIds.toSet()
            val delivIdx = queue.indexOfFirst { it.type == "RECEIPT" && it.receiptType == "DELIVERED" }
            if (delivIdx >= 0) {
              val remaining = queue[delivIdx].msgIds.filterNot { it in readSet }
              if (remaining.isEmpty()) queue.removeAt(delivIdx)
              else queue[delivIdx] = queue[delivIdx].copy(msgIds = remaining)
            }
          }
          val existingIdx = queue.indexOfFirst { it.type == "RECEIPT" && it.receiptType == frame.receiptType }
          if (existingIdx >= 0) {
            val mergedIds = (queue[existingIdx].msgIds + frame.msgIds).distinct().takeLast(48)
            queue[existingIdx] = queue[existingIdx].copy(msgIds = mergedIds)
          } else {
            queue.add(frame)
          }
        }
        "PROFILE" -> {
          queue.removeAll { it.type == "PROFILE" }
          queue.add(frame)
        }
        else -> queue.add(frame)
      }
    }
    notifyOutboxState()

    controlFlushJobs.remove(sessionId)?.cancel()
    controlFlushJobs[sessionId] = scope.launch {
      delay(delayMs)
      val drained = drainPendingControlFrames(sessionId)
      if (drained.isNotEmpty()) {
        val committed = commitItemsToOutbox(sessionId, drained.map { QueuedOutgoingItem(it) })
        if (committed) {
          flushPendingOutbox(allowPacingWait = true)
        }
      }
    }
  }

  private fun drainPendingControlFrames(sessionId: String): List<AirMailWireFrame> {
    val queue = pendingControlFrames.remove(sessionId) ?: return emptyList()
    synchronized(queue) { return queue.toList() }
  }

  private fun isLikelySpamOrRateLimitError(msg: String?): Boolean {
    val m = msg?.lowercase().orEmpty()
    return m.contains("421") ||
      m.contains("450") ||
      m.contains("451") ||
      m.contains("452") ||
      m.contains("550") ||
      m.contains("554") ||
      m.contains("spam") ||
      m.contains("limit") ||
      m.contains("too many") ||
      m.contains("rate") ||
      m.contains("try again") ||
      m.contains("throttl")
  }

  /**
   * Encrypts a batch once (advancing Double Ratchet atomically) and persists it into [diskState.pendingOutbox]
   * so delivery survives background throttling, network drops, and app restarts.
   */
  private suspend fun commitItemsToOutbox(
    sessionId: String,
    items: List<QueuedOutgoingItem>,
    blobName: String? = null,
    persistentBlobFile: File? = null
  ): Boolean {
    val extraOutgoing = if (persistentBlobFile == null) drainPendingOutgoing(sessionId) else emptyList()
    controlFlushJobs.remove(sessionId)?.cancel()
    val piggyback = drainPendingControlFrames(sessionId)

    val combinedItems = items + extraOutgoing
    val trackedIds = combinedItems.mapNotNull { it.trackedMsgId }
    val primaryFrames = combinedItems.map { it.frame }

    val committed = mutex.withLock {
      ensureLoaded()
      val account = diskState.account ?: return@withLock false
      val local = diskState.identity ?: return@withLock false
      val session = diskState.sessions[sessionId] ?: return@withLock false

      val allFrames = buildList {
        if (session.pendingInitialHandshake && piggyback.none { it.type == "PROFILE" } && primaryFrames.none { it.type == "PROFILE" }) {
          val p = currentLocalProfile()
          add(
            AirMailWireFrame(
              type = "PROFILE",
              displayName = p.displayName,
              fullName = p.fullName,
              avatar = p.avatar?.takeIf { it.length <= 24_000 }
            )
          )
        }
        addAll(primaryFrames)
        addAll(piggyback)
      }

      val batchPayload = (FRAME_BATCH_PREFIX + wireJson.encodeToString(AirMailFrameBatch.serializer(), AirMailFrameBatch(frames = allFrames)))
        .toByteArray(Charsets.UTF_8)

      val stealthPreset = diskState.metaBySession[sessionId]?.stealthPreset ?: AirMailStealthPreset.OFF
      val isInitial = session.pendingInitialHandshake
      val subjectPrefix: String
      val threadId: String
      if (stealthPreset == AirMailStealthPreset.STEALTH_L1) {
        subjectPrefix = AirMailStealthL1.pickNeutralSubject(sessionId, isReply = !isInitial)
        threadId = AirMailStealthL1.buildNeutralThreadId(sessionId, account.email)
      } else {
        val topic = THREAD_TOPICS[(sessionId.hashCode() and 0x7FFFFFFF) % THREAD_TOPICS.size]
        subjectPrefix = if (isInitial) topic else "Re: $topic"
        val senderDomain = account.email.substringAfter("@", "airmail.local").ifBlank { "airmail.local" }
        threadId = "am.${sessionId.filter { it.isLetterOrDigit() }.take(20).lowercase()}@$senderDomain"
      }

      val envelope = AirMailCryptoEngine.encryptMessage(
        local = local,
        session = session,
        plaintext = batchPayload
      )
      val entry = AirMailOutboxEntry(
        id = UUID.randomUUID().toString(),
        sessionId = sessionId,
        toEmail = session.peerEmail,
        envelope = envelope,
        subjectPrefix = subjectPrefix,
        threadId = threadId,
        blobName = blobName,
        blobFilePath = persistentBlobFile?.absolutePath,
        trackedMsgIds = trackedIds,
        createdAtMs = System.currentTimeMillis(),
        attempts = 0,
        nextRetryAtMs = 0L,
        stealthPreset = stealthPreset
      )
      diskState.pendingOutbox.add(entry)
      persist()
      true
    }

    if (committed) {
      notifyOutboxState()
    }
    return committed
  }

  /**
   * Sends all due persisted outbox entries over SMTP under a WakeLock with anti-spam pacing.
   */
  private suspend fun flushPendingOutbox(
    allowPacingWait: Boolean,
    forceIgnoreRetryTime: Boolean = false
  ): Int {
    var sentCount = 0
    val releaseLock = acquireWakeLock("AirMailOutbox", 90_000L)
    try {
      smtpSendMutex.withLock {
        while (true) {
          val now = System.currentTimeMillis()
          val (account, entry) = mutex.withLock {
            val acc = diskState.account ?: return@withLock (null to null)
            val next = diskState.pendingOutbox.firstOrNull { e ->
              forceIgnoreRetryTime || e.nextRetryAtMs <= now
            }
            acc to next
          }
          if (account == null || entry == null) break

          val slotWaitMs = computeSmtpWaitMs()
          if (slotWaitMs > 0L) {
            if (!allowPacingWait || slotWaitMs > 30_000L) {
              // Don't hold background WakeLock during long cooldowns; next alarm/worker will send it
              val sec = ((slotWaitMs + 999L) / 1000L).coerceAtLeast(1L)
              setSyncStatus("Outbox queued (${sec}s cooldown)")
              break
            }
            waitForSmtpSlot(queuedCount = diskState.pendingOutbox.size)
          }

          val blobFile = entry.blobFilePath?.let { File(it) }?.takeIf { it.exists() }
          val res = runCatching {
            AirMailTransport.sendEnvelopeWithBlob(
              cfg = account,
              toEmail = entry.toEmail,
              envelope = entry.envelope,
              blobName = entry.blobName,
              encryptedBlobFile = blobFile,
              subjectPrefix = entry.subjectPrefix,
              threadMessageId = entry.threadId,
              workDir = tempBlobDir(),
              stealthPreset = entry.stealthPreset,
              senderDisplayName = currentLocalProfile().displayName
            )
          }

          if (res.isSuccess) {
            recordSmtpSuccess()
            sentCount++
            mutex.withLock {
              diskState.pendingOutbox.removeAll { it.id == entry.id }
              persist()
            }
            entry.blobFilePath?.let { runCatching { File(it).delete() } }
            updateOutgoingMessageStatuses(entry.sessionId, entry.trackedMsgIds, ok = true)
          } else {
            val errMsg = res.exceptionOrNull()?.message ?: "SMTP failed"
            val errCount = smtpConsecutiveErrors.incrementAndGet()
            val nextAttempts = entry.attempts + 1
            val backoffSec = when {
              isLikelySpamOrRateLimitError(errMsg) -> when (errCount) {
                1 -> 60L
                2 -> 180L
                else -> 600L
              }
              else -> (15L * nextAttempts).coerceAtMost(120L)
            }
            val retryAt = System.currentTimeMillis() + backoffSec * 1000L
            smtpBackoffUntilMs.set(retryAt)

            if (nextAttempts >= MAX_OUTBOX_ATTEMPTS) {
              mutex.withLock {
                diskState.pendingOutbox.removeAll { it.id == entry.id }
                persist()
              }
              entry.blobFilePath?.let { runCatching { File(it).delete() } }
              updateOutgoingMessageStatuses(entry.sessionId, entry.trackedMsgIds, ok = false)
              setSyncStatus("Send failed: ${errMsg.take(65)}")
            } else {
              mutex.withLock {
                val idx = diskState.pendingOutbox.indexOfFirst { it.id == entry.id }
                if (idx >= 0) {
                  diskState.pendingOutbox[idx] = entry.copy(
                    attempts = nextAttempts,
                    nextRetryAtMs = retryAt
                  )
                  persist()
                }
              }
              setSyncStatus("Retry in ${backoffSec}s: ${errMsg.take(55)}")
            }
            break
          }
        }
      }
    } finally {
      notifyOutboxState()
      releaseLock?.invoke()
    }
    return sentCount
  }

  private fun computeSmtpWaitMs(): Long {
    val now = System.currentTimeMillis()
    val hourAgo = now - 3_600_000L
    while (smtpSendTimestamps.isNotEmpty() && smtpSendTimestamps.first() < hourAgo) {
      smtpSendTimestamps.removeFirst()
    }
    val backoffWait = (smtpBackoffUntilMs.get() - now).coerceAtLeast(0L)
    val requiredGap = if (smtpSendTimestamps.size >= MAX_EMAILS_PER_HOUR) {
      HIGH_VOLUME_GAP_MS
    } else {
      MIN_SMTP_GAP_MS + Random.nextLong(0L, SMTP_JITTER_MS)
    }
    val lastSent = lastSmtpSentAtMs.get()
    val gapWait = if (lastSent > 0L) ((lastSent + requiredGap) - now).coerceAtLeast(0L) else 0L
    return maxOf(backoffWait, gapWait)
  }

  private suspend fun waitForSmtpSlot(queuedCount: Int) {
    while (true) {
      val waitMs = computeSmtpWaitMs()
      if (waitMs <= 0L) break
      val waitSec = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
      if (waitSec >= 4L) {
        setSyncStatus("Anti-spam pacing (${waitSec}s) • $queuedCount queued")
      }
      delay(minOf(waitMs, 5_000L))
    }
  }

  private fun recordSmtpSuccess() {
    val now = System.currentTimeMillis()
    lastSmtpSentAtMs.set(now)
    lastMailActivityAtMs.set(now)
    smtpSendTimestamps.addLast(now)
    smtpConsecutiveErrors.set(0)
    smtpBackoffUntilMs.set(0L)
    if (diskState.identity != null) {
      setSyncStatus("Active • FLEX Q1")
    }
  }

  private suspend fun pollOnceInternal(): Int {
    if (!pollingNow.compareAndSet(false, true)) return 0
    val receiptsToQueue = mutableListOf<Pair<String, Pair<String, List<String>>>>()
    val notificationsToDispatch = mutableListOf<AirMailIncomingNotification>()
    var newMessageCount = 0
    var lastDecryptErr: String? = null
    var lastScanDiag = ""

    val releaseLock = acquireWakeLock("AirMailImapPoll", 60_000L)
    try {
      val (account, local, knownUids, knownKeys) = mutex.withLock {
        val acc = diskState.account ?: return 0
        val id = diskState.identity ?: return 0
        val pruned = pruneExpiredMessagesLocked()
        if (pruned) {
          persist()
          publishFlows()
        }
        Quad(
          acc,
          id,
          diskState.processedUids.toSet(),
          diskState.processedMailKeys.toSet()
        )
      }

      setSyncStatus("Syncing ${account.imapHost}...")

      val pollRes = runCatching {
        AirMailTransport.fetchIncomingEnvelopes(
          cfg = account,
          knownProcessedUids = knownUids,
          knownProcessedKeys = knownKeys,
          blobDir = tempBlobDir(),
          onDiagnostic = { diag -> lastScanDiag = diag },
          onItemReady = { item ->
            val priorFails = decryptFailureCounts[item.mailKey] ?: 0
            if (priorFails >= 2) {
              false
            } else {
              handleFetchedItem(item, local, receiptsToQueue, notificationsToDispatch).fold(
                onSuccess = { addedCount ->
                  newMessageCount += addedCount
                  decryptFailureCounts.remove(item.mailKey)
                  true
                },
                onFailure = { err ->
                  decryptFailureCounts[item.mailKey] = priorFails + 1
                  lastDecryptErr = err.message ?: err.javaClass.simpleName
                  false
                }
              )
            }
          }
        )
      }

      lastPollCompletedAtMs.set(System.currentTimeMillis())

      pollRes.onSuccess {
        imapConsecutiveErrors.set(0)
        imapBackoffUntilMs.set(0L)
        if (lastDecryptErr != null) {
          setSyncStatus("Decrypt err: ${lastDecryptErr!!.take(55)}")
        } else if (lastScanDiag.isNotBlank()) {
          setSyncStatus("Active • $lastScanDiag")
        } else {
          setSyncStatus("Active • FLEX Q1")
        }
      }.onFailure { e ->
        val errs = imapConsecutiveErrors.incrementAndGet()
        val backoffSec = when (errs) {
          1 -> 30L
          2 -> 90L
          else -> 240L
        }
        imapBackoffUntilMs.set(System.currentTimeMillis() + backoffSec * 1000L)
        setSyncStatus("IMAP err (${backoffSec}s): ${(e.message ?: "network").take(55)}")
      }

      for ((sid, pair) in receiptsToQueue) {
        queueControlFrame(
          sid,
          AirMailWireFrame(type = "RECEIPT", receiptType = pair.first, msgIds = pair.second),
          delayMs = RECEIPT_COALESCE_MS
        )
      }

      val ntfListener = incomingNotificationListener
      if (ntfListener != null) {
        for (ntf in notificationsToDispatch) {
          runCatching { ntfListener.invoke(ntf) }
        }
      }
    } finally {
      pollingNow.set(false)
      releaseLock?.invoke()
    }

    return newMessageCount
  }

  private suspend fun handleFetchedItem(
    item: FetchedMailItem,
    local: AirMailLocalIdentity,
    receiptsToQueue: MutableList<Pair<String, Pair<String, List<String>>>>,
    notificationsToDispatch: MutableList<AirMailIncomingNotification>
  ): Result<Int> = mutex.withLock {
    runCatching {
      val inviteLookup: (String) -> AirMailPendingInvite? = { invId ->
        synchronized(persistLock) { diskState.pendingInvites[invId] }
      }
      val (session, decoded) = runCatching {
        AirMailCryptoEngine.decryptEnvelope(
          local = local,
          envelope = item.envelope,
          existingSessionLookup = { sid, _ -> diskState.sessions[sid] },
          pendingInviteLookup = inviteLookup
        )
      }.recoverCatching {
        AirMailCryptoEngine.decryptEnvelope(
          local = local,
          envelope = item.envelope,
          existingSessionLookup = { sid, senderEmail ->
            diskState.sessions[sid] ?: diskState.sessions.values.firstOrNull {
              it.peerEmail.equals(senderEmail, ignoreCase = true)
            }
          },
          pendingInviteLookup = inviteLookup
        )
      }.getOrThrow()

      val (inner, plaintextBytes) = decoded
      val isBrandNewSession = !diskState.sessions.containsKey(session.sessionId)

      val staleSamePeer = if (isBrandNewSession) {
        diskState.sessions.values.firstOrNull {
          it.peerEmail.equals(session.peerEmail, ignoreCase = true) && it.sessionId != session.sessionId
        }
      } else null

      if (staleSamePeer != null) {
        migrateSessionDataLocked(staleSamePeer.sessionId, session)
      } else {
        diskState.sessions[session.sessionId] = session
        diskState.metaBySession.getOrPut(session.sessionId) {
          AirMailChatMeta(stealthPreset = AirMailStealthPreset.OFF)
        }
      }

      val plainStr = String(plaintextBytes, Charsets.UTF_8)
      val frames = if (plainStr.startsWith(FRAME_BATCH_PREFIX)) {
        runCatching {
          wireJson.decodeFromString(
            AirMailFrameBatch.serializer(),
            plainStr.removePrefix(FRAME_BATCH_PREFIX)
          ).frames
        }.getOrElse {
          listOf(AirMailWireFrame(type = "MSG", msgId = "in_${item.uid}_${inner.n}", text = plainStr, ts = inner.sentAtMs))
        }
      } else {
        listOf(AirMailWireFrame(type = "MSG", msgId = "in_${item.uid}_${inner.n}", text = plainStr, ts = inner.sentAtMs))
      }

      val newIncomingMsgIds = mutableListOf<String>()
      var lastNewMsg: AirMailMessage? = null
      for (frame in frames) {
        val appliedMsg = applyIncomingFrameLocked(session, inner, item, frame)
        if (appliedMsg != null) {
          newIncomingMsgIds.add(appliedMsg.id)
          lastNewMsg = appliedMsg
        }
      }

      val isActivelyViewing = appInForeground && openSessionId == session.sessionId
      if (newIncomingMsgIds.isNotEmpty()) {
        lastMailActivityAtMs.set(System.currentTimeMillis())
        val rType = if (isActivelyViewing) "READ" else "DELIVERED"
        receiptsToQueue.add(session.sessionId to (rType to newIncomingMsgIds))

        val latestSession = diskState.sessions[session.sessionId] ?: session
        val meta = diskState.metaBySession[session.sessionId] ?: AirMailChatMeta()
        if (!isActivelyViewing && !meta.isMuted && lastNewMsg != null) {
          val senderName = meta.localAlias.trim().ifEmpty { latestSession.peerDisplayName }
          val preview = when (lastNewMsg.attachmentKind) {
            KIND_IMAGE -> if (lastNewMsg.text.isBlank()) "Photo" else "Photo: ${lastNewMsg.text}"
            KIND_VIDEO -> if (lastNewMsg.text.isBlank()) "Video" else "Video: ${lastNewMsg.text}"
            KIND_VOICE -> "Voice message"
            KIND_FILE -> lastNewMsg.attachmentName ?: "File"
            else -> lastNewMsg.text
          }
          notificationsToDispatch.add(
            AirMailIncomingNotification(
              sessionId = session.sessionId,
              senderName = senderName,
              peerEmail = latestSession.peerEmail,
              previewText = preview,
              unreadCount = diskState.unreadBySession[session.sessionId] ?: 1,
              sentAtMs = lastNewMsg.sentAtMs
            )
          )
        }
      }

      if (isBrandNewSession || session.sendOwnPqUpgrade) {
        queueLocalProfileFrame(session.sessionId)
      }

      diskState.processedMailKeys.add(item.mailKey)
      if (item.folder.equals("INBOX", ignoreCase = true)) {
        diskState.processedUids.add(item.uid)
      }
      if (diskState.processedMailKeys.size > 3000) {
        val keep = diskState.processedMailKeys.toList().takeLast(1500)
        diskState.processedMailKeys.clear()
        diskState.processedMailKeys.addAll(keep)
      }
      if (diskState.processedUids.size > 2000) {
        val keep = diskState.processedUids.sorted().takeLast(1000)
        diskState.processedUids.clear()
        diskState.processedUids.addAll(keep)
      }

      persist()
      publishFlows()
      newIncomingMsgIds.size
    }
  }

  private fun applyIncomingFrameLocked(
    session: AirMailRatchetSession,
    inner: AirMailInnerPacket,
    fetched: FetchedMailItem,
    frame: AirMailWireFrame
  ): AirMailMessage? {
    val sid = session.sessionId
    val list = diskState.messagesBySession.getOrPut(sid) { mutableListOf() }

    return when (frame.type) {
      "MSG" -> {
        val msgId = frame.msgId?.takeIf { it.isNotBlank() } ?: "in_${fetched.uid}_${inner.n}"
        if (list.any { it.id == msgId }) return null

        var attPath: String? = null
        var attName: String? = null
        var attMime: String? = null
        var attKind: Byte = KIND_NONE
        var attDurationMs = 0
        var attPreview: String? = null

        val desc = frame.fileDescriptor
        val blobFile = fetched.attachmentBlobFile
        if (desc != null && blobFile != null && blobFile.exists()) {
          val safeName = desc.originalFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
          val destFile = File(getAppFilePath("airmail_${msgId}_$safeName"))
          val unwrappedTmp = File(tempBlobDir(), "unwrapped_${msgId}.bin")
          val effectiveBlob = AirMailStealthL1.unwrapStealthZipIfNeeded(blobFile, unwrappedTmp)
          try {
            if (AirMailFileCrypto.decryptFile(effectiveBlob, desc, destFile)) {
              attPath = destFile.absolutePath
              attName = desc.originalFileName
              attMime = desc.mimeType
              attKind = wireLabelToKind(desc.kind)
              attDurationMs = desc.durationSec * 1000
              attPreview = desc.previewBase64
            }
          } finally {
            if (effectiveBlob == unwrappedTmp) runCatching { unwrappedTmp.delete() }
          }
        }

        val isActivelyViewing = appInForeground && openSessionId == sid
        val ts = frame.ts.takeIf { it > 0L } ?: inner.sentAtMs
        val msg = AirMailMessage(
          id = msgId,
          sessionId = sid,
          outgoing = false,
          text = frame.text.orEmpty(),
          sentAtMs = ts,
          delivered = true,
          status = if (isActivelyViewing) AirMailDeliveryStatus.READ else AirMailDeliveryStatus.DELIVERED,
          replyToId = frame.replyToId?.ifBlank { null },
          replyToText = frame.replyToText?.ifBlank { null },
          replyToSender = frame.replyToSender?.ifBlank { null },
          attachmentPath = attPath,
          attachmentName = attName,
          attachmentMime = attMime,
          attachmentKind = attKind,
          attachmentDurationMs = attDurationMs,
          attachmentPreview = attPreview,
          ttlSeconds = frame.ttlSeconds.coerceAtLeast(0)
        )
        list.add(msg)
        list.sortBy { it.sentAtMs }
        if (!isActivelyViewing) {
          diskState.unreadBySession[sid] = (diskState.unreadBySession[sid] ?: 0) + 1
        }
        msg
      }

      "EDIT" -> {
        val targetId = frame.msgId ?: return null
        val idx = list.indexOfFirst { it.id == targetId && !it.isDeleted }
        if (idx >= 0) {
          list[idx] = list[idx].copy(
            text = frame.text.orEmpty(),
            editedAtMs = frame.ts.takeIf { it > 0L } ?: System.currentTimeMillis()
          )
        }
        null
      }

      "DELETE" -> {
        val targetId = frame.msgId ?: return null
        val idx = list.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
          val old = list[idx]
          old.attachmentPath?.let { runCatching { File(it).delete() } }
          list[idx] = old.copy(
            text = "",
            isDeleted = true,
            myReactions = emptySet(),
            peerReactions = emptySet(),
            attachmentPath = null,
            attachmentName = null,
            attachmentMime = null,
            attachmentKind = KIND_NONE,
            attachmentPreview = null
          )
        }
        null
      }

      "REACT" -> {
        val targetId = frame.msgId ?: return null
        val emoji = frame.emoji?.takeIf { it.isNotBlank() } ?: return null
        val idx = list.indexOfFirst { it.id == targetId && !it.isDeleted }
        if (idx >= 0) {
          val cur = list[idx]
          val next = if (frame.added) cur.peerReactions + emoji else cur.peerReactions - emoji
          list[idx] = cur.copy(peerReactions = next)
        }
        null
      }

      "RECEIPT" -> {
        val ids = frame.msgIds.toSet()
        val targetStatus = if (frame.receiptType == "READ") AirMailDeliveryStatus.READ else AirMailDeliveryStatus.DELIVERED
        val maxReadTs = if (targetStatus == AirMailDeliveryStatus.READ) {
          list.filter { it.outgoing && it.id in ids }.maxOfOrNull { it.sentAtMs } ?: Long.MIN_VALUE
        } else {
          Long.MIN_VALUE
        }
        for (i in list.indices) {
          val m = list[i]
          if (!m.outgoing) continue
          val matched = m.id in ids || (
            targetStatus == AirMailDeliveryStatus.READ &&
              m.sentAtMs <= maxReadTs &&
              m.status != AirMailDeliveryStatus.FAILED
            )
          if (matched) {
            val shouldUpgrade = when (targetStatus) {
              AirMailDeliveryStatus.READ -> m.status != AirMailDeliveryStatus.READ
              AirMailDeliveryStatus.DELIVERED ->
                m.status == AirMailDeliveryStatus.SENDING || m.status == AirMailDeliveryStatus.SENT
              else -> false
            }
            if (shouldUpgrade) {
              list[i] = m.copy(delivered = true, status = targetStatus)
            }
          }
        }
        null
      }

      "PROFILE" -> {
        val meta = diskState.metaBySession[sid] ?: AirMailChatMeta()
        val cleanName = frame.displayName?.trim().orEmpty()
        if (cleanName.isNotEmpty()) {
          diskState.sessions[sid] = session.copy(peerDisplayName = cleanName)
        }
        diskState.metaBySession[sid] = meta.copy(
          peerFullName = frame.fullName?.trim().orEmpty().ifEmpty { meta.peerFullName },
          peerAvatar = frame.avatar?.takeIf { it.isNotBlank() } ?: meta.peerAvatar
        )
        null
      }

      "TTL" -> {
        val meta = diskState.metaBySession[sid] ?: AirMailChatMeta()
        diskState.metaBySession[sid] = meta.copy(disappearingSeconds = frame.ttlSeconds.coerceAtLeast(0))
        null
      }

      else -> null
    }
  }

  private fun kindToWireLabel(kind: Byte): String = when (kind) {
    KIND_IMAGE -> "IMAGE"
    KIND_VIDEO -> "VIDEO"
    KIND_VOICE -> "VOICE"
    else -> "FILE"
  }

  private fun wireLabelToKind(label: String): Byte = when (label.uppercase()) {
    "IMAGE" -> KIND_IMAGE
    "VIDEO" -> KIND_VIDEO
    "VOICE" -> KIND_VOICE
    else -> KIND_FILE
  }

  private fun pruneExpiredMessagesLocked(): Boolean {
    val now = System.currentTimeMillis()
    var removedAny = false
    for ((sid, list) in diskState.messagesBySession) {
      val chatTtl = diskState.metaBySession[sid]?.disappearingSeconds ?: 0
      val iter = list.iterator()
      while (iter.hasNext()) {
        val m = iter.next()
        val effTtl = when {
          m.ttlSeconds > 0 && chatTtl > 0 -> minOf(m.ttlSeconds, chatTtl)
          m.ttlSeconds > 0 -> m.ttlSeconds
          else -> chatTtl
        }
        if (effTtl > 0 && m.sentAtMs < now - effTtl * 1000L) {
          m.attachmentPath?.let { runCatching { File(it).delete() } }
          iter.remove()
          removedAny = true
        }
      }
    }
    return removedAny
  }

  private fun setSyncStatus(status: String) {
    _syncStatusFlow.value = status
    _snapshotFlow.value = _snapshotFlow.value.copy(syncStatus = status)
  }

  private fun persist() {
    synchronized(persistLock) {
      runCatching {
        val tmp = File(storageDir(), "airmail_state.json.tmp")
        tmp.writeText(json.encodeToString(diskState))
        val target = stateFile()
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
          target.writeText(tmp.readText())
          tmp.delete()
        }
      }
    }
  }

  private fun publishFlows() {
    val isConfigured = diskState.account != null && diskState.identity != null
    _configuredFlow.value = isConfigured
    val msgMap = diskState.messagesBySession.mapValues { it.value.toList() }
    _messagesFlow.value = msgMap
    val chats = diskState.sessions.values.map { s ->
      val meta = diskState.metaBySession[s.sessionId] ?: AirMailChatMeta()
      val msgs = msgMap[s.sessionId].orEmpty()
      val last = msgs.lastOrNull()
      val preview = when {
        last == null -> ""
        last.isDeleted -> "Message deleted"
        last.attachmentKind == KIND_IMAGE -> if (last.text.isBlank()) "Photo" else "Photo • ${last.text}"
        last.attachmentKind == KIND_VIDEO -> if (last.text.isBlank()) "Video" else "Video • ${last.text}"
        last.attachmentKind == KIND_VOICE -> "Voice message"
        last.attachmentKind == KIND_FILE -> last.attachmentName ?: "File"
        else -> last.text
      }
      AirMailChatSummary(
        sessionId = s.sessionId,
        peerEmail = s.peerEmail,
        peerDisplayName = s.peerDisplayName,
        localAlias = meta.localAlias,
        peerFullName = meta.peerFullName,
        peerAvatar = meta.peerAvatar,
        peerPq1Algo = s.peerPq1Algo,
        peerPq2Algo = s.peerPq2Algo,
        lastMessage = preview,
        lastTimestampMs = last?.sentAtMs ?: 0L,
        unreadCount = diskState.unreadBySession[s.sessionId] ?: 0,
        disappearingSeconds = meta.disappearingSeconds,
        isVerified = meta.isVerified,
        isMuted = meta.isMuted,
        stealthPreset = meta.stealthPreset
      )
    }.sortedByDescending { it.lastTimestampMs }
    _chatsFlow.value = chats
    _snapshotFlow.value = AirMailSnapshot(
      configured = isConfigured,
      syncStatus = _syncStatusFlow.value,
      chats = chats,
      messagesBySession = msgMap
    )
  }

  private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
