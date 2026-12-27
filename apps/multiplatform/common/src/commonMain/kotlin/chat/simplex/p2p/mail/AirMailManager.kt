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
  val isMuted: Boolean = false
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
  val isMuted: Boolean = false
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
private data class AirMailDiskState(
  val account: AirMailAccountConfig? = null,
  val identity: AirMailLocalIdentity? = null,
  val sessions: MutableMap<String, AirMailRatchetSession> = mutableMapOf(),
  val messagesBySession: MutableMap<String, MutableList<AirMailMessage>> = mutableMapOf(),
  val unreadBySession: MutableMap<String, Int> = mutableMapOf(),
  val metaBySession: MutableMap<String, AirMailChatMeta> = mutableMapOf(),
  val processedUids: MutableSet<Long> = mutableSetOf()
)

object AirMailManager {
  const val INVITE_PREFIX = "airmail://v1#"
  const val KIND_NONE: Byte = 0
  const val KIND_IMAGE: Byte = 2
  const val KIND_VOICE: Byte = 3
  const val KIND_FILE: Byte = 4
  const val KIND_VIDEO: Byte = 5

  private const val FRAME_BATCH_PREFIX = "AMF2|"
  private const val FOREGROUND_POLL_INTERVAL_MS = 15_000L
  private const val BACKGROUND_POLL_INTERVAL_MS = 45_000L
  private const val POLL_SLICE_MS = 3_000L
  private const val CONTROL_COALESCE_MS = 3_000L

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
  private val pollingNow = AtomicBoolean(false)
  private var pollingJob: Job? = null
  @Volatile private var loaded = false
  @Volatile private var openSessionId: String? = null
  @Volatile private var appInForeground: Boolean = true
  @Volatile private var localProfileProvider: (() -> AirMailProfilePayload)? = null
  @Volatile private var incomingNotificationListener: ((AirMailIncomingNotification) -> Unit)? = null
  @Volatile private var sessionOpenedListener: ((String) -> Unit)? = null

  private val pendingControlFrames = ConcurrentHashMap<String, MutableList<AirMailWireFrame>>()
  private val controlFlushJobs = ConcurrentHashMap<String, Job>()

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

  fun setAppInForeground(inForeground: Boolean) {
    val changed = appInForeground != inForeground
    appInForeground = inForeground
    if (inForeground && changed) {
      openSessionId?.let { sid -> setOpenSession(sid) }
      if (diskState.account != null && diskState.identity != null) {
        pollNow()
      }
    }
  }

  fun currentLocalProfile(): AirMailProfilePayload {
    val provided = runCatching { localProfileProvider?.invoke() }.getOrNull()
    if (provided != null) return provided
    return AirMailProfilePayload(displayName = diskState.identity?.displayName ?: "SimpleX User")
  }

  fun isAirMailInviteUri(raw: String?): Boolean =
    raw != null && raw.trim().startsWith(INVITE_PREFIX, ignoreCase = true)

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
        _syncStatusFlow.value = "Active • ${diskState.identity?.pq1Algo} + ${diskState.identity?.pq2Algo}"
      }
      publishFlows()
      if (diskState.account != null && diskState.identity != null) {
        ensurePollingStarted()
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
      setSyncStatus("Verifying IMAP credentials...")
      val verifyRes = AirMailTransport.verifyAccount(account)
      val finalRes = if (verifyRes.isFailure) {
        setSyncStatus("Auth failed: ${verifyRes.exceptionOrNull()?.message}")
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
            _syncStatusFlow.value = "Active • ${identity.pq1Algo} + ${identity.pq2Algo}"
            publishFlows()
            startPolling()
            identity
          }
        }
      }
      withContext(Dispatchers.Main) { onComplete(finalRes) }
    }
  }

  fun exportInviteUri(): String? {
    ensureLoaded()
    val id = diskState.identity ?: return null
    val bundleJson = json.encodeToString(id.toPublicBundle()).toByteArray(Charsets.UTF_8)
    return INVITE_PREFIX + AirMailPrimitives.b64Encode(bundleJson)
  }

  fun connectFromInviteUri(rawUri: String): Result<AirMailRatchetSession> = runCatching {
    ensureLoaded()
    val local = diskState.identity ?: error("Configure AirMessage Mail account first")
    val payload = rawUri.trim().removePrefix(INVITE_PREFIX)
    val decoded = String(AirMailPrimitives.b64Decode(payload), Charsets.UTF_8)
    val peerBundle = json.decodeFromString(AirMailPublicBundle.serializer(), decoded)

    val existing = diskState.sessions.values.firstOrNull {
      it.peerEmail.equals(peerBundle.email, ignoreCase = true)
    }
    if (existing != null) return@runCatching existing

    val session = AirMailCryptoEngine.initSessionAsInitiator(local, peerBundle)
    diskState.sessions[session.sessionId] = session
    diskState.messagesBySession.getOrPut(session.sessionId) { mutableListOf() }
    diskState.metaBySession.getOrPut(session.sessionId) { AirMailChatMeta() }
    persist()
    publishFlows()
    queueLocalProfileFrame(session.sessionId)
    session
  }

  fun setOpenSession(sessionId: String?) {
    openSessionId = sessionId
    if (sessionId == null) return
    runCatching { sessionOpenedListener?.invoke(sessionId) }
    scope.launch {
      var readIds: List<String> = emptyList()
      mutex.withLock {
        val hadUnread = (diskState.unreadBySession[sessionId] ?: 0) > 0
        if (hadUnread) {
          diskState.unreadBySession[sessionId] = 0
          persist()
          publishFlows()
        }
        readIds = diskState.messagesBySession[sessionId]
          .orEmpty()
          .filter { !it.outgoing && !it.isDeleted }
          .takeLast(24)
          .map { it.id }
      }
      if (readIds.isNotEmpty()) {
        queueControlFrame(
          sessionId = sessionId,
          frame = AirMailWireFrame(type = "RECEIPT", receiptType = "READ", msgIds = readIds)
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

    scope.launch {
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
      val sendRes = sendFramesNow(sessionId, listOf(wireFrame))
      updateOutgoingMessageStatus(sessionId, prepared.id, sendRes.isSuccess)
    }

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
      val encryptedTmp = File(tempBlobDir(), "enc_${prepared.id}.bin")
      val sendRes = try {
        val desc = AirMailFileCrypto.encryptFile(
          sourceFile = appFile,
          encryptedDestFile = encryptedTmp,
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
        sendFramesNow(sessionId, listOf(wireFrame), blobName = desc.blobName, encryptedBlobFile = encryptedTmp)
      } catch (t: Throwable) {
        Result.failure(t)
      } finally {
        runCatching { encryptedTmp.delete() }
      }
      updateOutgoingMessageStatus(sessionId, prepared.id, sendRes.isSuccess)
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
        sendFramesNow(sessionId, listOf(AirMailWireFrame(type = "EDIT", msgId = msgId, text = clean, ts = now)))
      }
    }
  }

  fun deleteMessages(sessionId: String, msgIds: Set<String>, forEveryone: Boolean) {
    if (msgIds.isEmpty()) return
    scope.launch {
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
        val frames = msgIds.map { AirMailWireFrame(type = "DELETE", msgId = it) }
        sendFramesNow(sessionId, frames)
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
          AirMailWireFrame(type = "REACT", msgId = msgId, emoji = emoji, added = add)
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
      sendFramesNow(sessionId, listOf(AirMailWireFrame(type = "TTL", ttlSeconds = clamped)))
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
    scope.launch {
      sendFramesNow(
        sessionId,
        listOf(
          AirMailWireFrame(
            type = "PROFILE",
            displayName = profile.displayName,
            fullName = profile.fullName,
            avatar = profile.avatar?.takeIf { it.length <= 24_000 }
          )
        )
      )
    }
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
      controlFlushJobs.remove(sessionId)?.cancel()
      pendingControlFrames.remove(sessionId)
      mutex.withLock {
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
        pollOnceInternal()
        var elapsed = 0L
        while (isActive) {
          val targetInterval = if (appInForeground) FOREGROUND_POLL_INTERVAL_MS else BACKGROUND_POLL_INTERVAL_MS
          if (elapsed >= targetInterval) break
          val step = minOf(POLL_SLICE_MS, targetInterval - elapsed)
          delay(step)
          elapsed += step
        }
      }
    }
  }

  fun stopPolling() {
    pollingJob?.cancel()
    pollingJob = null
  }

  fun pollNow() {
    scope.launch { pollOnceInternal() }
  }

  /**
   * Executes a single IMAP sync cycle and returns the count of newly received messages.
   * Safe to call from Android SimpleX Chat Service / WorkManager wake-up workers.
   */
  suspend fun pollOnceNow(): Int = withContext(Dispatchers.IO) {
    ensureLoaded()
    pollOnceInternal()
  }

  private suspend fun updateOutgoingMessageStatus(sessionId: String, msgId: String, ok: Boolean) {
    mutex.withLock {
      val list = diskState.messagesBySession[sessionId] ?: return@withLock
      val idx = list.indexOfFirst { it.id == msgId }
      if (idx >= 0) {
        val cur = list[idx]
        val nextStatus = if (ok) {
          if (cur.status == AirMailDeliveryStatus.DELIVERED || cur.status == AirMailDeliveryStatus.READ) cur.status
          else AirMailDeliveryStatus.SENT
        } else {
          AirMailDeliveryStatus.FAILED
        }
        list[idx] = cur.copy(delivered = ok, status = nextStatus)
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
      )
    )
  }

  private fun queueControlFrame(sessionId: String, frame: AirMailWireFrame) {
    val queue = pendingControlFrames.computeIfAbsent(sessionId) { mutableListOf() }
    synchronized(queue) { queue.add(frame) }
    controlFlushJobs.remove(sessionId)?.cancel()
    controlFlushJobs[sessionId] = scope.launch {
      delay(CONTROL_COALESCE_MS)
      val drained = drainPendingControlFrames(sessionId)
      if (drained.isNotEmpty()) {
        sendFramesNow(sessionId, drained)
      }
    }
  }

  private fun drainPendingControlFrames(sessionId: String): List<AirMailWireFrame> {
    val queue = pendingControlFrames.remove(sessionId) ?: return emptyList()
    synchronized(queue) { return queue.toList() }
  }

  private suspend fun sendFramesNow(
    sessionId: String,
    primaryFrames: List<AirMailWireFrame>,
    blobName: String? = null,
    encryptedBlobFile: File? = null
  ): Result<Unit> = mutex.withLock {
    runCatching {
      ensureLoaded()
      val account = diskState.account ?: error("AirMessage Mail account is not configured")
      val local = diskState.identity ?: error("Local identity missing")
      val session = diskState.sessions[sessionId] ?: error("Session not found")

      controlFlushJobs.remove(sessionId)?.cancel()
      val piggyback = drainPendingControlFrames(sessionId)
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

      val envelope = AirMailCryptoEngine.encryptMessage(
        local = local,
        session = session,
        plaintext = batchPayload
      )
      AirMailTransport.sendEnvelopeWithBlob(
        cfg = account,
        toEmail = session.peerEmail,
        envelope = envelope,
        blobName = blobName,
        encryptedBlobFile = encryptedBlobFile
      )
      persist()
    }
  }

  private suspend fun pollOnceInternal(): Int {
    if (!pollingNow.compareAndSet(false, true)) return 0
    val receiptsToQueue = mutableListOf<Pair<String, Pair<String, List<String>>>>()
    val notificationsToDispatch = mutableListOf<AirMailIncomingNotification>()
    var newMessageCount = 0

    try {
      mutex.withLock {
        val account = diskState.account ?: return@withLock
        val local = diskState.identity ?: return@withLock

        var changed = pruneExpiredMessagesLocked()
        setSyncStatus("Syncing ${account.imapHost}...")

        runCatching {
          val fetched = AirMailTransport.fetchIncomingEnvelopes(
            cfg = account,
            knownProcessedUids = diskState.processedUids,
            blobDir = tempBlobDir(),
            onProcessedUidAck = { uid -> diskState.processedUids.add(uid) }
          )
          for (item in fetched) {
            try {
              runCatching {
                val (session, decoded) = AirMailCryptoEngine.decryptEnvelope(
                  local = local,
                  envelope = item.envelope,
                  existingSessionLookup = { sid, senderEmail ->
                    diskState.sessions[sid] ?: diskState.sessions.values.firstOrNull {
                      it.peerEmail.equals(senderEmail, ignoreCase = true)
                    }
                  }
                )
                val (inner, plaintextBytes) = decoded
                val isBrandNewSession = !diskState.sessions.containsKey(session.sessionId)
                diskState.sessions[session.sessionId] = session
                diskState.metaBySession.getOrPut(session.sessionId) { AirMailChatMeta() }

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
                    newMessageCount++
                  }
                }

                val isActivelyViewing = appInForeground && openSessionId == session.sessionId
                if (newIncomingMsgIds.isNotEmpty()) {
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

                if (isBrandNewSession) {
                  queueLocalProfileFrame(session.sessionId)
                }
                changed = true
              }
            } finally {
              item.attachmentBlobFile?.let { runCatching { it.delete() } }
            }
          }

          if (changed || fetched.isNotEmpty()) {
            if (diskState.processedUids.size > 2000) {
              val keep = diskState.processedUids.sorted().takeLast(1000).toSet()
              diskState.processedUids.clear()
              diskState.processedUids.addAll(keep)
            }
            persist()
            publishFlows()
          }
          setSyncStatus("Active • ${local.pq1Algo} + ${local.pq2Algo}")
        }.onFailure { e ->
          setSyncStatus("Sync error: ${e.message ?: "network"}")
        }
      }

      for ((sid, pair) in receiptsToQueue) {
        queueControlFrame(
          sid,
          AirMailWireFrame(type = "RECEIPT", receiptType = pair.first, msgIds = pair.second)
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
    }

    return newMessageCount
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
          if (AirMailFileCrypto.decryptFile(blobFile, desc, destFile)) {
            attPath = destFile.absolutePath
            attName = desc.originalFileName
            attMime = desc.mimeType
            attKind = wireLabelToKind(desc.kind)
            attDurationMs = desc.durationSec * 1000
            attPreview = desc.previewBase64
          }
        }

        val ts = frame.ts.takeIf { it > 0L } ?: inner.sentAtMs
        val msg = AirMailMessage(
          id = msgId,
          sessionId = sid,
          outgoing = false,
          text = frame.text.orEmpty(),
          sentAtMs = ts,
          delivered = true,
          status = AirMailDeliveryStatus.DELIVERED,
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
        if (!(appInForeground && openSessionId == sid)) {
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
        for (i in list.indices) {
          val m = list[i]
          if (m.outgoing && m.id in ids) {
            if (m.status != AirMailDeliveryStatus.READ) {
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
    runCatching {
      stateFile().writeText(json.encodeToString(diskState))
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
        isMuted = meta.isMuted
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
