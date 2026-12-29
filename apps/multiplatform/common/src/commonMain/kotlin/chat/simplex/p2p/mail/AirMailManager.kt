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
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF,
  val channelScopeId: String = "",
  val joinedViaInvite: Boolean = false,
  val fileTransportServer: AirMailFileTransportServerConfig = AirMailFileTransportServerConfig()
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
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF,
  val fileTransportServer: AirMailFileTransportServerConfig = AirMailFileTransportServerConfig()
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
  val createdAtMs: Long,
  val unlockCode: String? = null,
  val includesImapCreds: Boolean = false,
  val expiresAtMs: Long = 0L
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
  val type: String, // MSG | FILE_CHUNK | EDIT | DELETE | REACT | RECEIPT | PROFILE | TTL | FTS_ACK | FTS_CFG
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
  val fileDescriptor: AirMailFileDescriptor? = null,
  val chunkMeta: AirMailChunkMeta? = null,
  val cloudFilePointer: AirMailCloudFilePointer? = null,
  val ftsDeleteUrl: String? = null,
  val ftsConfigSync: AirMailFileTransportServerConfig? = null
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
  val messageId: String = "",
  val blobName: String? = null,
  val blobFilePath: String? = null,
  val trackedMsgIds: List<String> = emptyList(),
  val createdAtMs: Long = 0L,
  val attempts: Int = 0,
  val nextRetryAtMs: Long = 0L,
  val stealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF,
  val isChunk: Boolean = false,
  val chunkIndex: Int = -1,
  val totalChunks: Int = 0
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
  val pendingOutbox: MutableList<AirMailOutboxEntry> = mutableListOf(),
  val ownDrafts: MutableList<AirMailOwnDraftRecord> = mutableListOf(),
  val pendingCloudDownloads: MutableList<AirMailPendingCloudDownload> = mutableListOf(),
  val uploadedCloudUrls: MutableMap<String, String> = mutableMapOf() // remoteUrl -> sessionId (prevents FTS_ACK SSRF/cred leak)
)

private data class QueuedOutgoingItem(
  val frame: AirMailWireFrame,
  val trackedMsgId: String? = null
)

object AirMailManager {
  const val INVITE_PREFIX = "airmail://v1#"
  const val INVITE_PREFIX_V2 = "airmail://v2#"
  const val INVITE_PREFIX_V3 = "airmail://v3#"
  const val KIND_NONE: Byte = 0
  const val KIND_IMAGE: Byte = 2
  const val KIND_VOICE: Byte = 3
  const val KIND_FILE: Byte = 4
  const val KIND_VIDEO: Byte = 5

  private const val FRAME_BATCH_PREFIX = "AMF2|"
  private const val IDLE_THRESHOLD_MS = 10L * 60L * 1000L
  private const val PENDING_INVITE_MAX_AGE_MS = 7L * 24L * 3_600_000L

  // Outgoing burst coalescing (reduces total IMAP APPEND count -> stronger anti-ban)
  private const val BURST_DEBOUNCE_MS = 1_200L
  private const val MAX_BURST_HOLD_MS = 5_000L
  private const val CONTROL_COALESCE_MS = 6_000L
  private const val RECEIPT_COALESCE_MS = 2_500L
  private const val MAX_OUTBOX_ATTEMPTS = 12

  private val IPV4_LITERAL_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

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
  private val oneShotSyncMutex = Mutex()
  private val persistLock = Any()
  private var idleLoopJob: Job? = null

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
  private val lastMailActivityAtMs = AtomicLong(System.currentTimeMillis())
  private val adaptiveChunkCapBytes = AtomicLong(AirMailChunker.DEFAULT_RAW_CHUNK_BYTES.toLong())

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
  private fun rxChunkDir(): File = File(storageDir(), "rx_chunks").apply { mkdirs() }
  private fun stateFile(): File = File(storageDir(), "airmail_state.json")

  /**
   * Enforces HTTPS-only Cloud Storage URLs and blocks loopback / private-LAN / link-local SSRF targets.
   */
  private fun isSafeHttpsCloudUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true)) return false
    if (trimmed.contains("..")) return false
    val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
    if (!parsed.protocol.equals("https", ignoreCase = true)) return false
    if (!parsed.userInfo.isNullOrEmpty()) return false
    val host = parsed.host.trim().lowercase(Locale.US).trim('[', ']')
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
      return false
    }
    // Block IPv6 loopback / link-local / unique-local literals
    if (host.contains(':')) {
      if (host == "::1" || host == "::" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
        return false
      }
      return true
    }
    // Block IPv4 private / loopback / link-local / CGNAT literals
    val m = IPV4_LITERAL_REGEX.matchEntire(host)
    if (m != null) {
      val a = m.groupValues[1].toIntOrNull() ?: return false
      val b = m.groupValues[2].toIntOrNull() ?: return false
      val c = m.groupValues[3].toIntOrNull() ?: return false
      val d = m.groupValues[4].toIntOrNull() ?: return false
      if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
      if (a == 0 || a == 10 || a == 127) return false
      if (a == 169 && b == 254) return false
      if (a == 172 && b in 16..31) return false
      if (a == 192 && b == 168) return false
      if (a == 100 && b in 64..127) return false
    }
    return true
  }

  fun setLocalProfileProvider(provider: () -> AirMailProfilePayload) {
    localProfileProvider = provider
  }

  fun setIncomingNotificationListener(listener: ((AirMailIncomingNotification) -> Unit)?) {
    incomingNotificationListener = listener
  }

  fun setSessionOpenedListener(listener: ((String) -> Unit)?) {
    sessionOpenedListener = listener
  }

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
      AirMailAntiBanGuard.resetThrottle()
      openSessionId?.let { sid -> setOpenSession(sid) }
      if (diskState.account != null && diskState.identity != null) {
        ensurePollingStarted()
        AirMailTransport.wakeUpIdleSession()
        if (diskState.pendingCloudDownloads.isNotEmpty()) {
          scope.launch { resumePendingCloudDownloads() }
        }
      }
    } else if (!inForeground && changed) {
      scope.launch {
        flushAllBurstQueuesToOutbox()
        if (hasPendingOutbox()) {
          AirMailTransport.wakeUpIdleSession()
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
    return t.startsWith(INVITE_PREFIX_V3, ignoreCase = true) ||
      t.startsWith(INVITE_PREFIX_V2, ignoreCase = true) ||
      t.startsWith(INVITE_PREFIX, ignoreCase = true)
  }

  fun isInvitePassphraseRequired(rawUri: String?): Boolean {
    val t = rawUri?.trim() ?: return false
    val pipeIdx = t.indexOf('|')
    if (pipeIdx > 0 && t.substring(pipeIdx + 1).trim().isNotEmpty()) return false
    val cleanUri = if (pipeIdx > 0) t.substring(0, pipeIdx).trim() else t
    return cleanUri.startsWith(INVITE_PREFIX_V3, ignoreCase = true) &&
      AirMailInviteCrypto.requiresPassphrase(cleanUri)
  }

  fun ensureLoaded() {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      loaded = true
      runCatching {
        val f = stateFile()
        if (f.exists()) {
          val decrypted = AirMailLocalStateCrypto.readStateText(f, purpose = "airmail_state.json")
          if (!decrypted.isNullOrBlank()) {
            diskState = json.decodeFromString(AirMailDiskState.serializer(), decrypted)
          }
        }
      }
      val prunedMsgs = pruneExpiredMessagesLocked()
      val prunedInvites = pruneExpiredPendingInvitesLocked()
      if (prunedMsgs || prunedInvites) {
        persist()
      }
      AirMailChunker.pruneStaleTransfers(rxChunkDir())
      if (diskState.account != null && diskState.identity != null) {
        _syncStatusFlow.value = "Active • IMAP IDLE • FLEX Q1"
      }
      publishFlows()
      if (diskState.account != null && diskState.identity != null) {
        ensurePollingStarted()
        if (diskState.pendingCloudDownloads.isNotEmpty()) {
          scope.launch { resumePendingCloudDownloads() }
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
      setSyncStatus("Verifying IMAP Drafts & IDLE...")
      val verifyRes = AirMailTransport.verifyAccount(account)
      val finalRes = if (verifyRes.isFailure) {
        setSyncStatus("IMAP auth failed: ${verifyRes.exceptionOrNull()?.message}")
        Result.failure(verifyRes.exceptionOrNull() ?: IllegalStateException("IMAP auth failed"))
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
            AirMailAntiBanGuard.resetThrottle()
            decryptFailureCounts.clear()
            adaptiveChunkCapBytes.set(account.maxChunkBytes.toLong())
            _syncStatusFlow.value = "Active • IMAP IDLE • FLEX Q1"
            publishFlows()
            startPolling()
            identity
          }
        }
      }
      withContext(Dispatchers.Main) { onComplete(finalRes) }
    }
  }

  /**
   * Generates a FLEX SQ1 / Q1 protected v3 invite link containing IMAP Dead-Drop credentials.
   * - If [passphrase] is null and [requireUnlockCode] is true, auto-generates an 8-char unlock code
   *   (send it out-of-band separately from the link).
   * - If [requireUnlockCode] is false and [passphrase] is blank, produces a 1-click authenticated link.
   */
  fun generateProtectedInvite(
    passphrase: String? = null,
    includeImapCredentials: Boolean = true,
    requireUnlockCode: Boolean = true,
    ttlHours: Int = 24,
    defaultStealthPreset: AirMailStealthPreset = AirMailStealthPreset.OFF
  ): AirMailGeneratedInvite? {
    ensureLoaded()
    val local = diskState.identity ?: return null
    val account = diskState.account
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

    val imapBootstrap = if (includeImapCredentials && account != null) {
      AirMailInviteImapBootstrap(
        email = account.email,
        username = account.username,
        appPassword = account.appPassword,
        imapHost = account.imapHost,
        imapPort = account.imapPort,
        draftsFolderOverride = account.draftsFolderOverride,
        maxChunkBytes = account.maxChunkBytes
      )
    } else {
      null
    }

    val now = System.currentTimeMillis()
    val expiresAtMs = if (ttlHours > 0) now + ttlHours * 3_600_000L else 0L
    val scopeId = AirMailPrimitives.b64Encode(AirMailPrimitives.randomBytes(16))

    val effectiveSecret = when {
      !passphrase.isNullOrBlank() -> passphrase.trim()
      requireUnlockCode && imapBootstrap != null -> AirMailInviteCrypto.generateUnlockCode()
      else -> null
    }

    val v3Payload = AirMailInviteV3Payload(
      v = 3,
      compactInvite = compact,
      imap = imapBootstrap,
      channelScopeId = scopeId,
      defaultStealthPreset = defaultStealthPreset,
      createdAtMs = now,
      expiresAtMs = expiresAtMs
    )

    val (uri, unlockCode) = AirMailInviteCrypto.sealInviteV3(v3Payload, effectiveSecret)
    val code = AirMailCryptoEngine.computeInviteSafetyCode(local, pending)
    return AirMailGeneratedInvite(
      inviteId = pending.inviteId,
      uri = uri,
      inviteSafetyCode = code,
      createdAtMs = pending.createdAtMs,
      unlockCode = unlockCode,
      includesImapCreds = imapBootstrap != null,
      expiresAtMs = expiresAtMs
    )
  }

  fun generateNewInvite(): AirMailGeneratedInvite? =
    generateProtectedInvite(
      passphrase = null,
      includeImapCredentials = true,
      requireUnlockCode = false,
      ttlHours = 24
    )

  fun exportInviteUri(): String? = generateNewInvite()?.uri

  fun connectFromInviteUri(
    rawUri: String,
    passphrase: String? = null,
    replaceExistingAccount: Boolean = false
  ): Result<AirMailRatchetSession> = runCatching {
    ensureLoaded()
    val rawTrimmed = rawUri.trim()
    val pipeIdx = rawTrimmed.indexOf('|')
    val trimmed = if (pipeIdx > 0) rawTrimmed.substring(0, pipeIdx).trim() else rawTrimmed
    val effectivePassphrase = passphrase?.takeIf { it.isNotBlank() }
      ?: if (pipeIdx > 0) rawTrimmed.substring(pipeIdx + 1).trim().ifEmpty { null } else null

    var channelScopeId = ""
    var initialStealth = AirMailStealthPreset.OFF
    var joinedViaV3 = false
    var shouldStartPolling = false

    val (peerEmail, session) = when {
      trimmed.startsWith(INVITE_PREFIX_V3, ignoreCase = true) -> {
        val v3 = AirMailInviteCrypto.unsealInviteV3(trimmed, effectivePassphrase)
        joinedViaV3 = true
        channelScopeId = v3.channelScopeId
        initialStealth = v3.defaultStealthPreset

        // Automatically bootstrap IMAP Dead-Drop account from the FLEX SQ1/Q1 invite
        val bootstrap = v3.imap
        var local = diskState.identity
        if (bootstrap != null) {
          val existingAcc = diskState.account
          val differentMailbox = existingAcc != null &&
            (!existingAcc.email.equals(bootstrap.email, ignoreCase = true) ||
              !existingAcc.imapHost.equals(bootstrap.imapHost, ignoreCase = true))

          if (differentMailbox && !replaceExistingAccount && diskState.sessions.isNotEmpty()) {
            error("Another AirMessage Mail mailbox (${existingAcc!!.email}) is active. Confirm switching mailbox to accept this invite.")
          }

          val newAccount = AirMailAccountConfig(
            email = bootstrap.email,
            username = bootstrap.username,
            appPassword = bootstrap.appPassword,
            imapHost = bootstrap.imapHost,
            imapPort = bootstrap.imapPort,
            deleteProcessedMail = true,
            useSocksProxy = existingAcc?.useSocksProxy ?: false,
            socksHost = existingAcc?.socksHost ?: "127.0.0.1",
            socksPort = existingAcc?.socksPort ?: 20808,
            draftsFolderOverride = bootstrap.draftsFolderOverride,
            maxChunkBytes = bootstrap.maxChunkBytes,
            ownDraftTtlHours = existingAcc?.ownDraftTtlHours ?: 24,
            strictPeerDraftIsolation = true
          )

          val nextIdentity = if (local != null && local.email.equals(bootstrap.email, ignoreCase = true)) {
            local
          } else {
            AirMailCryptoEngine.generateLocalIdentity(
              bootstrap.email,
              currentLocalProfile().displayName
            )
          }

          synchronized(persistLock) {
            diskState = diskState.copy(account = newAccount, identity = nextIdentity)
            persist()
          }
          local = nextIdentity
          shouldStartPolling = true
        }

        val readyLocal = local ?: error("Configure AirMessage Mail account first")
        v3.compactInvite.e to AirMailCryptoEngine.initSessionFromCompactInvite(readyLocal, v3.compactInvite)
      }

      trimmed.startsWith(INVITE_PREFIX_V2, ignoreCase = true) -> {
        val local = diskState.identity ?: error("Configure AirMessage Mail account first")
        val payload = trimmed.substring(INVITE_PREFIX_V2.length)
        val decoded = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
        val compact = wireJson.decodeFromString(AirMailCompactInvite.serializer(), decoded)
        compact.e to AirMailCryptoEngine.initSessionFromCompactInvite(local, compact)
      }

      trimmed.startsWith(INVITE_PREFIX, ignoreCase = true) -> {
        val local = diskState.identity ?: error("Configure AirMessage Mail account first")
        val payload = trimmed.substring(INVITE_PREFIX.length)
        val decoded = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
        val peerBundle = json.decodeFromString(AirMailPublicBundle.serializer(), decoded)
        peerBundle.email to AirMailCryptoEngine.initSessionAsInitiator(local, peerBundle)
      }

      else -> error("Not a valid AirMessage Mail invite link")
    }

    val activeLocal = diskState.identity ?: error("Local identity unavailable")
    synchronized(persistLock) {
      val isSharedDeadDrop = peerEmail.equals(activeLocal.email, ignoreCase = true)
      val existing = diskState.sessions[session.sessionId] ?: if (!isSharedDeadDrop) {
        diskState.sessions.values.firstOrNull { it.peerEmail.equals(peerEmail, ignoreCase = true) }
      } else {
        null
      }

      if (existing != null) {
        migrateSessionDataLocked(oldSessionId = existing.sessionId, newSession = session)
      } else {
        diskState.sessions[session.sessionId] = session
        diskState.messagesBySession.getOrPut(session.sessionId) { mutableListOf() }
        diskState.metaBySession.getOrPut(session.sessionId) {
          AirMailChatMeta(
            stealthPreset = initialStealth,
            channelScopeId = channelScopeId,
            joinedViaInvite = joinedViaV3
          )
        }
      }
      persist()
    }
    publishFlows()
    if (shouldStartPolling) {
      AirMailAntiBanGuard.resetThrottle()
      startPolling()
    }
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

  /**
   * Sends ANY file (photo, video, voice, document) encrypted strictly with FLEX Q1 (2-Tier PQE + Double Ratchet),
   * routed either through the chat's Cloud Storage File Transport Server (with auto-delete) or IMAP Drafts chunks.
   */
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
    val cloudActive = synchronized(persistLock) {
      diskState.metaBySession[sessionId]?.fileTransportServer?.isCloudStorageActive() == true
    }
    val maxAllowed = if (cloudActive) {
      AirMailFileTransportServer.MAX_CLOUD_FILE_BYTES
    } else {
      AirMailChunker.MAX_CHUNKED_FILE_BYTES.toLong()
    }
    if (bytes.isEmpty() || bytes.size.toLong() > maxAllowed) return null
    val msgId = UUID.randomUUID().toString()
    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "attachment.bin" }
    val appFile = File(getAppFilePath("airmail_${msgId}_$safeName"))
    runCatching { appFile.writeBytes(bytes) }.getOrNull() ?: return null
    return sendPreparedFileAttachment(
      sessionId = sessionId,
      msgId = msgId,
      appFile = appFile,
      kind = kind,
      fileName = fileName,
      mimeType = mimeType,
      caption = caption,
      durationMs = durationMs,
      previewBase64 = previewBase64,
      replyToId = replyToId,
      ttlSeconds = ttlSeconds
    )
  }

  /**
   * Streaming variant for large files directly from disk without loading the full file into memory.
   */
  suspend fun sendFileFromPath(
    sessionId: String,
    kind: Byte,
    sourceFile: File,
    fileName: String = sourceFile.name,
    mimeType: String = "application/octet-stream",
    caption: String = "",
    durationMs: Int = 0,
    previewBase64: String? = null,
    replyToId: String? = null,
    ttlSeconds: Int? = null
  ): AirMailMessage? {
    val cloudActive = synchronized(persistLock) {
      diskState.metaBySession[sessionId]?.fileTransportServer?.isCloudStorageActive() == true
    }
    val maxAllowed = if (cloudActive) {
      AirMailFileTransportServer.MAX_CLOUD_FILE_BYTES
    } else {
      AirMailChunker.MAX_CHUNKED_FILE_BYTES.toLong()
    }
    if (!sourceFile.exists() || sourceFile.length() <= 0L || sourceFile.length() > maxAllowed) return null
    val msgId = UUID.randomUUID().toString()
    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "attachment.bin" }
    val appFile = File(getAppFilePath("airmail_${msgId}_$safeName"))
    runCatching { sourceFile.copyTo(appFile, overwrite = true) }.getOrNull() ?: return null
    return sendPreparedFileAttachment(
      sessionId = sessionId,
      msgId = msgId,
      appFile = appFile,
      kind = kind,
      fileName = fileName,
      mimeType = mimeType,
      caption = caption,
      durationMs = durationMs,
      previewBase64 = previewBase64,
      replyToId = replyToId,
      ttlSeconds = ttlSeconds
    )
  }

  private suspend fun sendPreparedFileAttachment(
    sessionId: String,
    msgId: String,
    appFile: File,
    kind: Byte,
    fileName: String,
    mimeType: String,
    caption: String,
    durationMs: Int,
    previewBase64: String?,
    replyToId: String?,
    ttlSeconds: Int?
  ): AirMailMessage? {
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
      val releaseLock = acquireWakeLock("AirMailFileTx", 240_000L)
      val fullEncryptedBlob = File(tempBlobDir(), "enc_full_${prepared.id}.bin")
      try {
        val ftsCfg = mutex.withLock {
          diskState.metaBySession[sessionId]?.fileTransportServer ?: AirMailFileTransportServerConfig()
        }
        val useCloudStorage = ftsCfg.isCloudStorageActive() && isSafeHttpsCloudUrl(ftsCfg.effectiveBaseUrl())
        val maxFileBytes = if (useCloudStorage) {
          AirMailFileTransportServer.MAX_CLOUD_FILE_BYTES
        } else {
          AirMailFileCrypto.MAX_SINGLE_MAIL_FILE_BYTES.toLong()
        }

        // Ensure the initial 2-Tier PQE handshake is sent over IMAP first on a brand-new chat
        val needsInitialHandshake = mutex.withLock {
          diskState.sessions[sessionId]?.pendingInitialHandshake == true
        }
        if (needsInitialHandshake) {
          val p = currentLocalProfile()
          commitItemsToOutbox(
            sessionId = sessionId,
            items = listOf(
              QueuedOutgoingItem(
                AirMailWireFrame(
                  type = "PROFILE",
                  displayName = p.displayName,
                  fullName = p.fullName,
                  avatar = p.avatar?.takeIf { it.length <= 24_000 }
                )
              )
            )
          )
        }

        // Encrypt EVERY file strictly with the real FLEX Q1 engine (2-Tier PQE + Double Ratchet)
        val desc = AirMailFileCrypto.encryptFileFlexQ1(
          sourceFile = appFile,
          encryptedDestFile = fullEncryptedBlob,
          originalFileName = fileName,
          mimeType = mimeType,
          kind = kindToWireLabel(kind),
          durationSec = (durationMs / 1000).coerceAtLeast(0),
          previewBase64 = previewBase64,
          maxFileSizeBytes = maxFileBytes,
          sealFlexQ1Envelope = { headerPlainBytes ->
            mutex.withLock {
              val local = diskState.identity ?: error("AirMessage identity not configured")
              val session = diskState.sessions[sessionId] ?: error("Session not found: $sessionId")
              val env = AirMailCryptoEngine.encryptMessage(
                local = local,
                session = session,
                plaintext = headerPlainBytes
              )
              persist()
              env
            }
          }
        )

        outgoingFlushJobs.remove(sessionId)?.cancel()
        outgoingFirstQueuedAt.remove(sessionId)
        val queuedText = drainPendingOutgoing(sessionId)

        if (useCloudStorage) {
          setSyncStatus("Uploading FLEX Q1 file to ${ftsCfg.preset.displayName}...")
          val pointer = AirMailFileTransportServer.uploadFlexQ1File(
            cfg = ftsCfg,
            encryptedFlexQ1File = fullEncryptedBlob,
            proxyAccount = diskState.account
          )
          runCatching { fullEncryptedBlob.delete() }

          // Track exact uploaded URL so FTS_ACK can ONLY purge files actually uploaded by this device
          mutex.withLock {
            diskState.uploadedCloudUrls[pointer.remoteUrl] = sessionId
            if (diskState.uploadedCloudUrls.size > 500) {
              val oldest = diskState.uploadedCloudUrls.keys.firstOrNull()
              if (oldest != null) diskState.uploadedCloudUrls.remove(oldest)
            }
            persist()
          }

          val wireFrame = AirMailWireFrame(
            type = "MSG",
            msgId = prepared.id,
            text = prepared.text,
            replyToId = prepared.replyToId,
            replyToText = prepared.replyToText,
            replyToSender = prepared.replyToSender,
            ts = prepared.sentAtMs,
            ttlSeconds = prepared.ttlSeconds,
            fileDescriptor = desc,
            cloudFilePointer = pointer
          )
          val itemsToSend = queuedText + QueuedOutgoingItem(wireFrame, trackedMsgId = prepared.id)
          val committed = commitItemsToOutbox(sessionId = sessionId, items = itemsToSend)
          if (committed) {
            ensurePollingStarted()
            AirMailTransport.wakeUpIdleSession()
          } else {
            AirMailFileTransportServer.deleteRemoteFile(pointer, diskState.account)
            mutex.withLock {
              diskState.uploadedCloudUrls.remove(pointer.remoteUrl)
              persist()
            }
            updateOutgoingMessageStatuses(sessionId, itemsToSend.mapNotNull { it.trackedMsgId }, ok = false)
          }
          return@launch
        }

        // Default IMAP Drafts chunking path when File Transport Server is set to IMAP_CHUNKS
        val account = diskState.account
        val preferredChunk = minOf(
          account?.maxChunkBytes ?: AirMailChunker.DEFAULT_RAW_CHUNK_BYTES,
          adaptiveChunkCapBytes.get().toInt()
        )
        val chunkSize = AirMailChunker.computeSafeChunkSize(
          serverAppendLimitBytes = AirMailTransport.lastKnownAppendLimitBytes,
          preferredMaxBytes = preferredChunk
        )

        val transferId = prepared.id.replace("-", "").take(16)
        val chunks = AirMailChunker.splitEncryptedBlob(
          encryptedBlobFile = fullEncryptedBlob,
          transferId = transferId,
          outDir = outboxBlobDir(),
          chunkSizeBytes = chunkSize
        )
        runCatching { fullEncryptedBlob.delete() }

        var allCommitted = true
        for (idx in chunks.indices) {
          val slice = chunks[idx]
          val isLastChunk = idx == chunks.lastIndex
          val frame = if (isLastChunk) {
            AirMailWireFrame(
              type = "MSG",
              msgId = prepared.id,
              text = prepared.text,
              replyToId = prepared.replyToId,
              replyToText = prepared.replyToText,
              replyToSender = prepared.replyToSender,
              ts = prepared.sentAtMs,
              ttlSeconds = prepared.ttlSeconds,
              fileDescriptor = desc,
              chunkMeta = slice.meta
            )
          } else {
            AirMailWireFrame(
              type = "FILE_CHUNK",
              msgId = prepared.id,
              ts = prepared.sentAtMs,
              chunkMeta = slice.meta
            )
          }

          val itemsForDraft = if (isLastChunk) {
            queuedText + QueuedOutgoingItem(frame, trackedMsgId = prepared.id)
          } else {
            listOf(QueuedOutgoingItem(frame, trackedMsgId = null))
          }

          val committed = commitItemsToOutbox(
            sessionId = sessionId,
            items = itemsForDraft,
            blobName = "c_${transferId}_${idx}.bin",
            persistentBlobFile = slice.file,
            isChunk = chunks.size > 1,
            chunkIndex = idx,
            totalChunks = chunks.size
          )
          if (!committed) {
            allCommitted = false
            runCatching { slice.file.delete() }
          }
        }

        if (allCommitted) {
          ensurePollingStarted()
          AirMailTransport.wakeUpIdleSession()
        } else {
          updateOutgoingMessageStatuses(sessionId, listOf(prepared.id), ok = false)
        }
      } catch (t: Throwable) {
        setSyncStatus("File send err: ${t.message ?: "io"}")
        updateOutgoingMessageStatuses(sessionId, listOf(prepared.id), ok = false)
        runCatching { fullEncryptedBlob.delete() }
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

  fun setFileTransportServer(
    sessionId: String,
    config: AirMailFileTransportServerConfig,
    verifyBeforeSave: Boolean = true,
    onComplete: (Result<Unit>) -> Unit = {}
  ) {
    scope.launch {
      val verifyRes = if (config.isCloudStorageActive()) {
        if (!isSafeHttpsCloudUrl(config.effectiveBaseUrl())) {
          Result.failure(IllegalArgumentException("Cloud Storage URL must be a public HTTPS address"))
        } else if (verifyBeforeSave) {
          AirMailFileTransportServer.verifyServer(config, diskState.account)
        } else {
          Result.success(Unit)
        }
      } else {
        Result.success(Unit)
      }
      if (verifyRes.isSuccess) {
        mutex.withLock {
          val meta = diskState.metaBySession[sessionId] ?: AirMailChatMeta()
          diskState.metaBySession[sessionId] = meta.copy(fileTransportServer = config)
          persist()
          publishFlows()
        }
        if (config.syncConfigWithPeer) {
          queueControlFrame(
            sessionId = sessionId,
            frame = AirMailWireFrame(type = "FTS_CFG", ftsConfigSync = config),
            delayMs = BURST_DEBOUNCE_MS
          )
        }
      }
      withContext(Dispatchers.Main) { onComplete(verifyRes) }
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
        diskState.pendingCloudDownloads.removeAll { it.sessionId == sessionId }
        diskState.uploadedCloudUrls.entries.removeAll { it.value == sessionId }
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
    if (idleLoopJob?.isActive == true) return
    startPolling()
  }

  fun startPolling() {
    ensureLoaded()
    if (diskState.account == null || diskState.identity == null) return
    idleLoopJob?.cancel()
    idleLoopJob = scope.launch {
      AirMailTransport.runIdleSessionLoop(
        cfgProvider = { diskState.account },
        workDir = tempBlobDir(),
        hasPendingOutgoing = { hasDueOutboxEntry() },
        nextOutgoing = { nextDueOutboxRequest(forceIgnoreRetryTime = false) },
        onOutgoingSuccess = { entryId, res -> handleOutgoingAppendSuccess(entryId, res) },
        onOutgoingFailure = { entryId, err, tooBig, throttle -> handleOutgoingAppendFailure(entryId, err, tooBig, throttle) },
        isOwnDraft = { folder, uv, uid, msgId -> isOwnDraftLocked(folder, uv, uid, msgId) },
        isAlreadyProcessed = { folder, uv, uid -> isAlreadyProcessedLocked(folder, uv, uid) },
        onRememberOwnDraftUid = { folder, uv, uid, msgId -> rememberOwnDraftUid(folder, uv, uid, msgId) },
        onIncomingItem = { item -> processIncomingDraftItem(item) },
        expiredOwnDraftsProvider = { collectExpiredOwnDrafts() },
        onExpiredOwnDraftCleaned = { msgId -> removeOwnDraftRecord(msgId) },
        onStatus = { status -> setSyncStatus(status) }
      )
    }
  }

  fun stopPolling() {
    idleLoopJob?.cancel()
    idleLoopJob = null
  }

  fun pollNow() {
    AirMailAntiBanGuard.resetThrottle()
    decryptFailureCounts.clear()
    scope.launch {
      flushAllBurstQueuesToOutbox()
      if (AirMailTransport.isIdleSessionActive()) {
        AirMailTransport.wakeUpIdleSession()
      } else {
        ensurePollingStarted()
      }
      if (diskState.pendingCloudDownloads.isNotEmpty()) {
        resumePendingCloudDownloads()
      }
    }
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
   * Background cycle for WorkManager / AlarmManager / NetworkCallback:
   * - If live IMAP IDLE session is already active, flushes burst queues & wakes IDLE (no extra connection!).
   * - Otherwise opens a single short-lived IMAP Drafts session, fetches peer drafts, appends due outbox, closes cleanly.
   */
  suspend fun syncAndFlushBackground(forceOutbox: Boolean = false): Pair<Int, Int> = withContext(Dispatchers.IO) {
    ensureLoaded()
    val account = diskState.account ?: return@withContext (0 to 0)
    if (diskState.identity == null) return@withContext (0 to 0)

    val releaseLock = acquireWakeLock("AirMailBgSync", 90_000L)
    try {
      flushAllBurstQueuesToOutbox()
      if (AirMailTransport.isIdleSessionActive()) {
        AirMailTransport.wakeUpIdleSession()
        return@withContext (0 to 0)
      }
      oneShotSyncMutex.withLock {
        AirMailTransport.runOneShotDraftSync(
          cfg = account,
          workDir = tempBlobDir(),
          nextOutgoing = { nextDueOutboxRequest(forceIgnoreRetryTime = forceOutbox) },
          onOutgoingSuccess = { entryId, res -> handleOutgoingAppendSuccess(entryId, res) },
          onOutgoingFailure = { entryId, err, tooBig, throttle -> handleOutgoingAppendFailure(entryId, err, tooBig, throttle) },
          isOwnDraft = { folder, uv, uid, msgId -> isOwnDraftLocked(folder, uv, uid, msgId) },
          isAlreadyProcessed = { folder, uv, uid -> isAlreadyProcessedLocked(folder, uv, uid) },
          onRememberOwnDraftUid = { folder, uv, uid, msgId -> rememberOwnDraftUid(folder, uv, uid, msgId) },
          onIncomingItem = { item -> processIncomingDraftItem(item) }
        )
      }
    } finally {
      releaseLock?.invoke()
    }
  }

  private fun hasDueOutboxEntry(): Boolean = synchronized(persistLock) {
    val now = System.currentTimeMillis()
    diskState.pendingOutbox.any { it.nextRetryAtMs <= now }
  }

  private suspend fun nextDueOutboxRequest(forceIgnoreRetryTime: Boolean): DraftOutgoingRequest? = mutex.withLock {
    val now = System.currentTimeMillis()
    val entry = diskState.pendingOutbox.firstOrNull { forceIgnoreRetryTime || it.nextRetryAtMs <= now }
      ?: return@withLock null
    val msgId = entry.messageId.ifBlank {
      val dom = diskState.account?.email?.substringAfter("@", "mail.local")?.ifBlank { "mail.local" } ?: "mail.local"
      "${UUID.randomUUID()}@$dom"
    }
    if (entry.isChunk && entry.totalChunks > 1) {
      setSyncStatus("Uploading chunk ${entry.chunkIndex + 1}/${entry.totalChunks}...")
    }
    val blobFile = entry.blobFilePath?.let { File(it) }?.takeIf { it.exists() }
    DraftOutgoingRequest(
      entryId = entry.id,
      envelope = entry.envelope,
      messageId = msgId,
      subjectPrefix = entry.subjectPrefix,
      threadMessageId = entry.threadId,
      blobName = entry.blobName,
      encryptedBlobFile = blobFile,
      stealthPreset = entry.stealthPreset,
      senderDisplayName = currentLocalProfile().displayName,
      isChunk = entry.isChunk
    )
  }

  private suspend fun handleOutgoingAppendSuccess(entryId: String, res: AppendDraftResult) {
    var sessionIdToUpdate: String? = null
    var trackedIdsToUpdate: List<String> = emptyList()
    var blobToDelete: String? = null

    mutex.withLock {
      val idx = diskState.pendingOutbox.indexOfFirst { it.id == entryId }
      if (idx >= 0) {
        val entry = diskState.pendingOutbox.removeAt(idx)
        sessionIdToUpdate = entry.sessionId
        trackedIdsToUpdate = entry.trackedMsgIds
        blobToDelete = entry.blobFilePath
      }

      // Record UID + Message-ID in ownDrafts so this device NEVER treats its own draft as a peer draft
      val existingOwn = diskState.ownDrafts.indexOfFirst { it.messageId.equals(res.messageId, ignoreCase = true) }
      val rec = AirMailOwnDraftRecord(
        folder = res.folder,
        uidValidity = res.uidValidity,
        uid = res.uid,
        messageId = res.messageId,
        createdAtMs = System.currentTimeMillis()
      )
      if (existingOwn >= 0) {
        diskState.ownDrafts[existingOwn] = rec
      } else {
        diskState.ownDrafts.add(rec)
      }
      if (diskState.ownDrafts.size > 2000) {
        val keep = diskState.ownDrafts.takeLast(1200)
        diskState.ownDrafts.clear()
        diskState.ownDrafts.addAll(keep)
      }
      persist()
    }

    blobToDelete?.let { path ->
      val f = File(path)
      runCatching { f.delete() }
      f.parentFile?.let { parent ->
        if (parent.name.startsWith("tx_") && parent.listFiles().isNullOrEmpty()) {
          runCatching { parent.delete() }
        }
      }
    }

    lastMailActivityAtMs.set(System.currentTimeMillis())
    sessionIdToUpdate?.let { sid ->
      updateOutgoingMessageStatuses(sid, trackedIdsToUpdate, ok = true)
    }
    notifyOutboxState()
  }

  private suspend fun handleOutgoingAppendFailure(
    entryId: String,
    errMsg: String,
    isTooBig: Boolean,
    isThrottle: Boolean
  ) {
    if (isTooBig) {
      val cur = adaptiveChunkCapBytes.get()
      val shrunk = (cur / 2L).coerceAtLeast(AirMailChunker.MIN_RAW_CHUNK_BYTES.toLong())
      adaptiveChunkCapBytes.set(shrunk)
    }

    var failedSessionId: String? = null
    var failedMsgIds: List<String> = emptyList()
    var blobToDelete: String? = null

    mutex.withLock {
      val idx = diskState.pendingOutbox.indexOfFirst { it.id == entryId }
      if (idx < 0) return@withLock
      val entry = diskState.pendingOutbox[idx]
      val nextAttempts = entry.attempts + 1
      val backoffSec = when {
        isThrottle -> (60L * nextAttempts).coerceAtMost(600L)
        else -> (15L * nextAttempts).coerceAtMost(120L)
      }
      val retryAt = System.currentTimeMillis() + backoffSec * 1000L

      if (nextAttempts >= MAX_OUTBOX_ATTEMPTS || isTooBig) {
        diskState.pendingOutbox.removeAt(idx)
        failedSessionId = entry.sessionId
        failedMsgIds = entry.trackedMsgIds
        blobToDelete = entry.blobFilePath
        setSyncStatus("Draft failed: ${errMsg.take(55)}")
      } else {
        diskState.pendingOutbox[idx] = entry.copy(attempts = nextAttempts, nextRetryAtMs = retryAt)
        setSyncStatus("Retry in ${backoffSec}s: ${errMsg.take(50)}")
      }
      persist()
    }

    blobToDelete?.let { runCatching { File(it).delete() } }
    failedSessionId?.let { sid ->
      updateOutgoingMessageStatuses(sid, failedMsgIds, ok = false)
    }
    notifyOutboxState()
  }

  private fun isOwnDraftLocked(folder: String, uidValidity: Long, uid: Long, messageId: String?): Boolean =
    synchronized(persistLock) {
      diskState.ownDrafts.any { rec ->
        (!messageId.isNullOrBlank() && rec.messageId.equals(messageId, ignoreCase = true)) ||
          (rec.uid > 0L && rec.uid == uid && rec.uidValidity == uidValidity && rec.folder.equals(folder, ignoreCase = true))
      }
    }

  private fun isAlreadyProcessedLocked(folder: String, uidValidity: Long, uid: Long): Boolean =
    synchronized(persistLock) {
      val key = "$folder:$uidValidity:$uid"
      key in diskState.processedMailKeys
    }

  private fun rememberOwnDraftUid(folder: String, uidValidity: Long, uid: Long, messageId: String) {
    synchronized(persistLock) {
      val idx = diskState.ownDrafts.indexOfFirst { it.messageId.equals(messageId, ignoreCase = true) }
      if (idx >= 0 && diskState.ownDrafts[idx].uid == 0L) {
        diskState.ownDrafts[idx] = diskState.ownDrafts[idx].copy(
          folder = folder,
          uidValidity = uidValidity,
          uid = uid
        )
        persist()
      }
    }
  }

  private fun collectExpiredOwnDrafts(): List<AirMailOwnDraftRecord> = synchronized(persistLock) {
    val ttlHours = (diskState.account?.ownDraftTtlHours ?: 24).coerceAtLeast(1)
    val cutoff = System.currentTimeMillis() - ttlHours * 3_600_000L
    diskState.ownDrafts.filter { it.createdAtMs in 1L until cutoff }
  }

  private fun removeOwnDraftRecord(messageId: String) {
    synchronized(persistLock) {
      if (diskState.ownDrafts.removeAll { it.messageId.equals(messageId, ignoreCase = true) }) {
        persist()
      }
    }
  }

  private suspend fun processIncomingDraftItem(item: FetchedMailItem): Boolean {
    val local = diskState.identity ?: return false
    val priorFails = decryptFailureCounts[item.mailKey] ?: 0
    if (priorFails >= 2) return false

    val receiptsToQueue = mutableListOf<Pair<String, Pair<String, List<String>>>>()
    val notificationsToDispatch = mutableListOf<AirMailIncomingNotification>()

    val res = handleFetchedItem(item, local, receiptsToQueue, notificationsToDispatch)
    val accepted = res.fold(
      onSuccess = {
        decryptFailureCounts.remove(item.mailKey)
        true
      },
      onFailure = {
        decryptFailureCounts[item.mailKey] = priorFails + 1
        false
      }
    )

    if (accepted) {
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
    }

    return accepted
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
      200L
    } else {
      minOf(BURST_DEBOUNCE_MS, (MAX_BURST_HOLD_MS - alreadyWaited).coerceAtLeast(200L))
    }

    outgoingFlushJobs.remove(sessionId)?.cancel()
    outgoingFlushJobs[sessionId] = scope.launch {
      delay(delayMs)
      outgoingFirstQueuedAt.remove(sessionId)
      val drained = drainPendingOutgoing(sessionId)
      if (drained.isNotEmpty()) {
        val committed = commitItemsToOutbox(sessionId, drained)
        if (committed) {
          ensurePollingStarted()
          AirMailTransport.wakeUpIdleSession()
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
        "FTS_CFG" -> {
          queue.removeAll { it.type == "FTS_CFG" }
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
          ensurePollingStarted()
          AirMailTransport.wakeUpIdleSession()
        }
      }
    }
  }

  private fun drainPendingControlFrames(sessionId: String): List<AirMailWireFrame> {
    val queue = pendingControlFrames.remove(sessionId) ?: return emptyList()
    synchronized(queue) { return queue.toList() }
  }

  /**
   * Encrypts a batch once (advancing Double Ratchet atomically), pre-registers its unique Message-ID
   * in [diskState.ownDrafts] (peer-draft overwrite/echo protection), and persists to [diskState.pendingOutbox].
   */
  private suspend fun commitItemsToOutbox(
    sessionId: String,
    items: List<QueuedOutgoingItem>,
    blobName: String? = null,
    persistentBlobFile: File? = null,
    isChunk: Boolean = false,
    chunkIndex: Int = -1,
    totalChunks: Int = 0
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
      val senderDomain = account.email.substringAfter("@", "mail.local").ifBlank { "mail.local" }
      val uniqueMessageId = "${UUID.randomUUID()}@$senderDomain"

      val subjectPrefix: String
      val threadId: String
      if (stealthPreset == AirMailStealthPreset.STEALTH_L1) {
        subjectPrefix = AirMailStealthL1.pickNeutralSubject(sessionId, isReply = !isInitial)
        threadId = AirMailStealthL1.buildNeutralThreadId(sessionId, account.email)
      } else {
        val topic = THREAD_TOPICS[(sessionId.hashCode() and 0x7FFFFFFF) % THREAD_TOPICS.size]
        subjectPrefix = if (isInitial) topic else "Re: $topic"
        threadId = "am.${sessionId.filter { it.isLetterOrDigit() }.take(20).lowercase()}@$senderDomain"
      }

      val envelope = AirMailCryptoEngine.encryptMessage(
        local = local,
        session = session,
        plaintext = batchPayload
      )

      // Pre-register Message-ID BEFORE APPEND so even a mid-upload crash never causes self-delete or echo
      diskState.ownDrafts.add(
        AirMailOwnDraftRecord(
          folder = account.draftsFolderOverride.ifBlank { "Drafts" },
          uidValidity = 0L,
          uid = 0L,
          messageId = uniqueMessageId,
          createdAtMs = System.currentTimeMillis()
        )
      )

      val entry = AirMailOutboxEntry(
        id = UUID.randomUUID().toString(),
        sessionId = sessionId,
        toEmail = session.peerEmail,
        envelope = envelope,
        subjectPrefix = subjectPrefix,
        threadId = threadId,
        messageId = uniqueMessageId,
        blobName = blobName,
        blobFilePath = persistentBlobFile?.absolutePath,
        trackedMsgIds = trackedIds,
        createdAtMs = System.currentTimeMillis(),
        attempts = 0,
        nextRetryAtMs = 0L,
        stealthPreset = stealthPreset,
        isChunk = isChunk,
        chunkIndex = chunkIndex,
        totalChunks = totalChunks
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
   * Unseals a file's embedded FLEX Q1 (2-Tier PQE + Double Ratchet) envelope.
   * Caller MUST already hold [mutex].
   */
  private fun unsealFileFlexQ1EnvelopeLocked(
    envelope: AirMailOuterEnvelope,
    local: AirMailLocalIdentity
  ): ByteArray {
    val inviteLookup: (String) -> AirMailPendingInvite? = { invId ->
      synchronized(persistLock) { diskState.pendingInvites[invId] }
    }
    val (updatedSession, decoded) = runCatching {
      AirMailCryptoEngine.decryptEnvelope(
        local = local,
        envelope = envelope,
        existingSessionLookup = { sid, _ -> diskState.sessions[sid] },
        pendingInviteLookup = inviteLookup
      )
    }.recoverCatching {
      AirMailCryptoEngine.decryptEnvelope(
        local = local,
        envelope = envelope,
        existingSessionLookup = { sid, senderEmail ->
          val sharedMailbox = senderEmail.equals(local.email, ignoreCase = true)
          diskState.sessions[sid] ?: if (!sharedMailbox) {
            diskState.sessions.values.firstOrNull { it.peerEmail.equals(senderEmail, ignoreCase = true) }
          } else {
            null
          }
        },
        pendingInviteLookup = inviteLookup
      )
    }.getOrThrow()

    diskState.sessions[updatedSession.sessionId] = updatedSession
    if (!updatedSession.sendOwnPqUpgrade && updatedSession.inviteId.isNotBlank()) {
      diskState.pendingInvites.remove(updatedSession.inviteId)
    }
    persist()
    return decoded.second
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
            val sharedMailbox = senderEmail.equals(local.email, ignoreCase = true)
            diskState.sessions[sid] ?: if (!sharedMailbox) {
              diskState.sessions.values.firstOrNull { it.peerEmail.equals(senderEmail, ignoreCase = true) }
            } else {
              null
            }
          },
          pendingInviteLookup = inviteLookup
        )
      }.getOrThrow()

      val (inner, plaintextBytes) = decoded
      val isBrandNewSession = !diskState.sessions.containsKey(session.sessionId)
      val isSharedDeadDrop = session.peerEmail.equals(local.email, ignoreCase = true)

      val staleSamePeer = if (isBrandNewSession && !isSharedDeadDrop) {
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

      // Burn one-time invite once full Tier-2 PQ handshake upgrade has completed
      if (!session.sendOwnPqUpgrade && session.inviteId.isNotBlank()) {
        diskState.pendingInvites.remove(session.inviteId)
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
        val (frameOk, appliedMsg) = applyIncomingFrameLocked(session, inner, item, frame)
        if (!frameOk) error("Corrupted chunk payload; keeping draft for retry")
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
      if (diskState.processedMailKeys.size > 3000) {
        val keep = diskState.processedMailKeys.toList().takeLast(1500)
        diskState.processedMailKeys.clear()
        diskState.processedMailKeys.addAll(keep)
      }

      persist()
      publishFlows()
      newIncomingMsgIds.size
    }
  }

  /**
   * Returns Pair(ok, newlyMaterializedMessage). If ok == false (e.g. corrupt chunk SHA-256),
   * the draft is NOT deleted from IMAP.
   */
  private suspend fun applyIncomingFrameLocked(
    session: AirMailRatchetSession,
    inner: AirMailInnerPacket,
    fetched: FetchedMailItem,
    frame: AirMailWireFrame
  ): Pair<Boolean, AirMailMessage?> {
    val sid = session.sessionId
    val list = diskState.messagesBySession.getOrPut(sid) { mutableListOf() }

    return when (frame.type) {
      "FILE_CHUNK" -> {
        val cMeta = frame.chunkMeta ?: return true to null
        val blobFile = fetched.attachmentBlobFile ?: return false to null
        val unwrappedTmp = File(tempBlobDir(), "unwrapped_c_${fetched.uid}.bin")
        val effectiveBlob = AirMailStealthL1.unwrapStealthZipIfNeeded(blobFile, unwrappedTmp)
        try {
          if (cMeta.totalChunks > 1) {
            setSyncStatus("Receiving chunk ${cMeta.chunkIndex + 1}/${cMeta.totalChunks}...")
          }
          val (chunkOk, assembled) = AirMailChunker.ingestIncomingChunk(
            rxRootDir = rxChunkDir(),
            meta = cMeta,
            chunkBlobFile = effectiveBlob,
            pendingMessageMeta = null
          )
          if (!chunkOk) return false to null
          if (assembled != null) {
            return true to materializeAssembledFileMessageLocked(sid, list, assembled)
          }
          true to null
        } finally {
          if (effectiveBlob == unwrappedTmp) runCatching { unwrappedTmp.delete() }
        }
      }

      "MSG" -> {
        val msgId = frame.msgId?.takeIf { it.isNotBlank() } ?: "in_${fetched.uid}_${inner.n}"
        if (list.any { it.id == msgId }) return true to null

        val pointer = frame.cloudFilePointer
        val cMeta = frame.chunkMeta
        val desc = frame.fileDescriptor
        val blobFile = fetched.attachmentBlobFile

        // Cloud Storage File Transport Server path (strict HTTPS + anti-SSRF + FLEX Q1 + immediate auto-delete)
        if (pointer != null && desc != null) {
          if (!isSafeHttpsCloudUrl(pointer.remoteUrl)) {
            return true to null
          }
          val isActivelyViewing = appInForeground && openSessionId == sid
          val ts = frame.ts.takeIf { it > 0L } ?: inner.sentAtMs
          val placeholderMsg = AirMailMessage(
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
            attachmentPath = null,
            attachmentName = desc.originalFileName,
            attachmentMime = desc.mimeType,
            attachmentKind = wireLabelToKind(desc.kind),
            attachmentDurationMs = desc.durationSec * 1000,
            attachmentPreview = desc.previewBase64,
            ttlSeconds = frame.ttlSeconds.coerceAtLeast(0)
          )
          list.add(placeholderMsg)
          list.sortBy { it.sentAtMs }
          if (!isActivelyViewing) {
            diskState.unreadBySession[sid] = (diskState.unreadBySession[sid] ?: 0) + 1
          }
          val dlTask = AirMailPendingCloudDownload(
            id = UUID.randomUUID().toString(),
            sessionId = sid,
            msgId = msgId,
            fileDescriptor = desc,
            pointer = pointer
          )
          diskState.pendingCloudDownloads.add(dlTask)
          scope.launch { downloadDecryptAndAutoDelete(dlTask.id) }
          return true to placeholderMsg
        }

        // Unified IMAP chunked file path (handles 1..N chunks & out-of-order assembly)
        if (cMeta != null && desc != null && blobFile != null && blobFile.exists()) {
          val unwrappedTmp = File(tempBlobDir(), "unwrapped_${msgId}.bin")
          val effectiveBlob = AirMailStealthL1.unwrapStealthZipIfNeeded(blobFile, unwrappedTmp)
          try {
            val pendingMeta = AirMailPendingChunkMessage(
              msgId = msgId,
              text = frame.text.orEmpty(),
              sentAtMs = frame.ts.takeIf { it > 0L } ?: inner.sentAtMs,
              replyToId = frame.replyToId?.ifBlank { null },
              replyToText = frame.replyToText?.ifBlank { null },
              replyToSender = frame.replyToSender?.ifBlank { null },
              ttlSeconds = frame.ttlSeconds.coerceAtLeast(0),
              fileDescriptor = desc,
              totalChunks = cMeta.totalChunks,
              fullBlobSha256 = cMeta.fullBlobSha256
            )
            val (chunkOk, assembled) = AirMailChunker.ingestIncomingChunk(
              rxRootDir = rxChunkDir(),
              meta = cMeta,
              chunkBlobFile = effectiveBlob,
              pendingMessageMeta = pendingMeta
            )
            if (!chunkOk) return false to null
            if (assembled != null) {
              return true to materializeAssembledFileMessageLocked(sid, list, assembled)
            }
            return true to null
          } finally {
            if (effectiveBlob == unwrappedTmp) runCatching { unwrappedTmp.delete() }
          }
        }

        // Direct text message or single-blob attachment (FXQ1 or legacy AMF\x02)
        var attPath: String? = null
        var attName: String? = null
        var attMime: String? = null
        var attKind: Byte = KIND_NONE
        var attDurationMs = 0
        var attPreview: String? = null

        if (desc != null && blobFile != null && blobFile.exists()) {
          val safeName = desc.originalFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
          val destFile = File(getAppFilePath("airmail_${msgId}_$safeName"))
          val unwrappedTmp = File(tempBlobDir(), "unwrapped_${msgId}.bin")
          val effectiveBlob = AirMailStealthL1.unwrapStealthZipIfNeeded(blobFile, unwrappedTmp)
          try {
            val local = diskState.identity
            if (local != null && AirMailFileCrypto.decryptFileFlexQ1(
                encryptedFile = effectiveBlob,
                descriptor = desc,
                plainDestFile = destFile,
                unsealFlexQ1Envelope = { env -> unsealFileFlexQ1EnvelopeLocked(env, local) }
              )
            ) {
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
        true to msg
      }

      "FTS_ACK" -> {
        val url = frame.ftsDeleteUrl?.takeIf { it.isNotBlank() } ?: return true to null
        val ftsCfg = diskState.metaBySession[sid]?.fileTransportServer ?: return true to null
        val expectedPrefix = "${ftsCfg.effectiveBaseUrl()}${ftsCfg.normalizedRemoteDir()}/"
        val uploadedForSession = diskState.uploadedCloudUrls[url] == sid

        // Strict guard: only send credentials + DELETE for exact URLs uploaded by this device for this chat
        if (ftsCfg.isCloudStorageActive() &&
          uploadedForSession &&
          isSafeHttpsCloudUrl(url) &&
          url.startsWith(expectedPrefix)
        ) {
          diskState.uploadedCloudUrls.remove(url)
          scope.launch {
            AirMailFileTransportServer.deleteRemoteFile(
              remoteUrl = url,
              authUsername = ftsCfg.username,
              authPassword = ftsCfg.appPassword,
              proxyAccount = diskState.account
            )
          }
        }
        true to null
      }

      "FTS_CFG" -> {
        val synced = frame.ftsConfigSync ?: return true to null
        // Reject non-HTTPS or private/loopback Cloud Storage endpoints from peer
        if (synced.mode == AirMailFileTransportMode.CLOUD_STORAGE &&
          !isSafeHttpsCloudUrl(synced.effectiveBaseUrl())
        ) {
          return true to null
        }
        val meta = diskState.metaBySession[sid] ?: AirMailChatMeta()
        diskState.metaBySession[sid] = meta.copy(fileTransportServer = synced)
        true to null
      }

      "EDIT" -> {
        val targetId = frame.msgId ?: return true to null
        val idx = list.indexOfFirst { it.id == targetId && !it.isDeleted }
        if (idx >= 0) {
          list[idx] = list[idx].copy(
            text = frame.text.orEmpty(),
            editedAtMs = frame.ts.takeIf { it > 0L } ?: System.currentTimeMillis()
          )
        }
        true to null
      }

      "DELETE" -> {
        val targetId = frame.msgId ?: return true to null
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
        true to null
      }

      "REACT" -> {
        val targetId = frame.msgId ?: return true to null
        val emoji = frame.emoji?.takeIf { it.isNotBlank() } ?: return true to null
        val idx = list.indexOfFirst { it.id == targetId && !it.isDeleted }
        if (idx >= 0) {
          val cur = list[idx]
          val next = if (frame.added) cur.peerReactions + emoji else cur.peerReactions - emoji
          list[idx] = cur.copy(peerReactions = next)
        }
        true to null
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
        true to null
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
        true to null
      }

      "TTL" -> {
        val meta = diskState.metaBySession[sid] ?: AirMailChatMeta()
        diskState.metaBySession[sid] = meta.copy(disappearingSeconds = frame.ttlSeconds.coerceAtLeast(0))
        true to null
      }

      else -> true to null
    }
  }

  private suspend fun materializeAssembledFileMessageLocked(
    sid: String,
    list: MutableList<AirMailMessage>,
    assembled: AssembledChunkTransfer
  ): AirMailMessage? {
    val pm = assembled.pendingMsg
    if (list.any { it.id == pm.msgId }) {
      runCatching { assembled.transferDir.deleteRecursively() }
      return null
    }
    val desc = pm.fileDescriptor
    val safeName = desc.originalFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
    val destFile = File(getAppFilePath("airmail_${pm.msgId}_$safeName"))
    val local = diskState.identity ?: return null

    val decryptedOk = try {
      AirMailFileCrypto.decryptFileFlexQ1(
        encryptedFile = assembled.assembledBlobFile,
        descriptor = desc,
        plainDestFile = destFile,
        unsealFlexQ1Envelope = { env -> unsealFileFlexQ1EnvelopeLocked(env, local) }
      )
    } finally {
      runCatching { assembled.transferDir.deleteRecursively() }
    }
    if (!decryptedOk) return null

    val isActivelyViewing = appInForeground && openSessionId == sid
    val msg = AirMailMessage(
      id = pm.msgId,
      sessionId = sid,
      outgoing = false,
      text = pm.text,
      sentAtMs = pm.sentAtMs,
      delivered = true,
      status = if (isActivelyViewing) AirMailDeliveryStatus.READ else AirMailDeliveryStatus.DELIVERED,
      replyToId = pm.replyToId,
      replyToText = pm.replyToText,
      replyToSender = pm.replyToSender,
      attachmentPath = destFile.absolutePath,
      attachmentName = desc.originalFileName,
      attachmentMime = desc.mimeType,
      attachmentKind = wireLabelToKind(desc.kind),
      attachmentDurationMs = desc.durationSec * 1000,
      attachmentPreview = desc.previewBase64,
      ttlSeconds = pm.ttlSeconds
    )
    list.add(msg)
    list.sortBy { it.sentAtMs }
    if (!isActivelyViewing) {
      diskState.unreadBySession[sid] = (diskState.unreadBySession[sid] ?: 0) + 1
    }
    return msg
  }

  private suspend fun resumePendingCloudDownloads() {
    val ids = mutex.withLock { diskState.pendingCloudDownloads.map { it.id } }
    for (id in ids) {
      downloadDecryptAndAutoDelete(id)
    }
  }

  private suspend fun downloadDecryptAndAutoDelete(taskId: String) {
    val task = mutex.withLock {
      diskState.pendingCloudDownloads.firstOrNull { it.id == taskId }
    } ?: return

    if (!isSafeHttpsCloudUrl(task.pointer.remoteUrl)) {
      mutex.withLock {
        diskState.pendingCloudDownloads.removeAll { it.id == taskId }
        persist()
      }
      return
    }

    val releaseLock = acquireWakeLock("AirMailCloudRx", 180_000L)
    val encTmp = File(tempBlobDir(), "cloud_rx_${task.msgId}.bin")
    try {
      setSyncStatus("Downloading FLEX Q1 file from Cloud Storage...")
      val downloaded = AirMailFileTransportServer.downloadFlexQ1File(
        pointer = task.pointer,
        destFile = encTmp,
        proxyAccount = diskState.account
      )
      if (!downloaded) {
        retryOrDropCloudDownload(taskId)
        return
      }

      val desc = task.fileDescriptor
      val safeName = desc.originalFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
      val plainDest = File(getAppFilePath("airmail_${task.msgId}_$safeName"))

      // Strict FLEX Q1 (2-Tier PQE + Double Ratchet) decryption + full SHA-256 verification
      val decryptedOk = AirMailFileCrypto.decryptFileFlexQ1(
        encryptedFile = encTmp,
        descriptor = desc,
        plainDestFile = plainDest,
        unsealFlexQ1Envelope = { env ->
          mutex.withLock {
            val local = diskState.identity ?: error("Local identity unavailable")
            unsealFileFlexQ1EnvelopeLocked(env, local)
          }
        }
      )
      if (!decryptedOk) {
        retryOrDropCloudDownload(taskId)
        return
      }

      // Publish decrypted file in chat BEFORE deleting cloud copy
      mutex.withLock {
        val list = diskState.messagesBySession[task.sessionId]
        if (list != null) {
          val idx = list.indexOfFirst { it.id == task.msgId }
          if (idx >= 0) {
            list[idx] = list[idx].copy(attachmentPath = plainDest.absolutePath)
          }
        }
        diskState.pendingCloudDownloads.removeAll { it.id == taskId }
        persist()
        publishFlows()
      }

      // Immediately delete encrypted file from Cloud Storage
      if (task.pointer.autoDeleteOnReceive) {
        val deleted = AirMailFileTransportServer.deleteRemoteFile(task.pointer, diskState.account)
        if (!deleted) {
          // Fallback: instruct sender to purge the file over FLEX Q1 IMAP IDLE
          queueControlFrame(
            sessionId = task.sessionId,
            frame = AirMailWireFrame(type = "FTS_ACK", ftsDeleteUrl = task.pointer.remoteUrl),
            delayMs = BURST_DEBOUNCE_MS
          )
        }
      }
      setSyncStatus("Active • IMAP IDLE • FLEX Q1")
    } finally {
      runCatching { encTmp.delete() }
      releaseLock?.invoke()
    }
  }

  private suspend fun retryOrDropCloudDownload(taskId: String) {
    val shouldRetry = mutex.withLock {
      val idx = diskState.pendingCloudDownloads.indexOfFirst { it.id == taskId }
      if (idx < 0) return@withLock false
      val cur = diskState.pendingCloudDownloads[idx]
      val next = cur.attempts + 1
      if (next >= 5) {
        diskState.pendingCloudDownloads.removeAt(idx)
        persist()
        false
      } else {
        diskState.pendingCloudDownloads[idx] = cur.copy(attempts = next)
        persist()
        true
      }
    }
    if (shouldRetry) {
      delay(15_000L)
      downloadDecryptAndAutoDelete(taskId)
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

  private fun pruneExpiredPendingInvitesLocked(): Boolean {
    val cutoff = System.currentTimeMillis() - PENDING_INVITE_MAX_AGE_MS
    return diskState.pendingInvites.entries.removeAll { it.value.createdAtMs in 1L until cutoff }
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
        AirMailLocalStateCrypto.writeStateText(
          target = stateFile(),
          purpose = "airmail_state.json",
          plaintextJson = json.encodeToString(diskState)
        )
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
        stealthPreset = meta.stealthPreset,
        fileTransportServer = meta.fileTransportServer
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
}
