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

@Serializable
data class AirMailMessage(
  val id: String,
  val sessionId: String,
  val outgoing: Boolean,
  val text: String,
  val sentAtMs: Long,
  val delivered: Boolean = true
)

@Serializable
data class AirMailChatSummary(
  val sessionId: String,
  val peerEmail: String,
  val peerDisplayName: String,
  val peerPq1Algo: String,
  val peerPq2Algo: String,
  val lastMessage: String,
  val lastTimestampMs: Long,
  val unreadCount: Int
)

@Serializable
private data class AirMailDiskState(
  val account: AirMailAccountConfig? = null,
  val identity: AirMailLocalIdentity? = null,
  val sessions: MutableMap<String, AirMailRatchetSession> = mutableMapOf(),
  val messagesBySession: MutableMap<String, MutableList<AirMailMessage>> = mutableMapOf(),
  val unreadBySession: MutableMap<String, Int> = mutableMapOf(),
  val processedUids: MutableSet<Long> = mutableSetOf()
)

typealias AirMailMessagesBySession = Map<String, List<AirMailMessage>>
object AirMailManager {
  const val INVITE_PREFIX = "airmail://v1#"
  private const val POLL_INTERVAL_MS = 15_000L

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
  }

 private val _messagesFlow = MutableStateFlow<AirMailMessagesBySession>(emptyMap())
  val messagesFlow: StateFlow<AirMailMessagesBySession> = _messagesFlow.asStateFlow()

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutex = Mutex()
  private var pollingJob: Job? = null
  @Volatile private var loaded = false
  @Volatile private var openSessionId: String? = null

  private var diskState = AirMailDiskState()

  private val _chatsFlow = MutableStateFlow<List<AirMailChatSummary>>(emptyList())
  val chatsFlow: StateFlow<List<AirMailChatSummary>> = _chatsFlow.asStateFlow()

  private val _messagesFlow = MutableStateFlow<AirMailMessagesBySession>(emptyMap())
  val messagesFlow: StateFlow<AirMailMessagesBySession> = _messagesFlow.asStateFlow()

  private val _configuredFlow = MutableStateFlow(false)
  val configuredFlow: StateFlow<Boolean> = _configuredFlow.asStateFlow()

  private val _syncStatusFlow = MutableStateFlow("Not configured")
  val syncStatusFlow: StateFlow<String> = _syncStatusFlow.asStateFlow()

  private fun storageDir(): File = File(getAppFilePath("flex_settings_dir/airmail")).apply { mkdirs() }
  private fun stateFile(): File = File(storageDir(), "airmail_state.json")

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
      publishFlows()
      if (diskState.account != null && diskState.identity != null) {
        _syncStatusFlow.value = "Ready (${diskState.identity?.pq1Algo} + ${diskState.identity?.pq2Algo})"
        startPolling()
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
      _syncStatusFlow.value = "Verifying IMAP credentials..."
      val verifyRes = AirMailTransport.verifyAccount(account)
      val finalRes = if (verifyRes.isFailure) {
        _syncStatusFlow.value = "Auth failed: ${verifyRes.exceptionOrNull()?.message}"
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
            publishFlows()
            _syncStatusFlow.value = "Connected • ${identity.pq1Algo} + ${identity.pq2Algo}"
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
    persist()
    publishFlows()
    session
  }

  fun setOpenSession(sessionId: String?) {
    openSessionId = sessionId
    if (sessionId != null && (diskState.unreadBySession[sessionId] ?: 0) > 0) {
      diskState.unreadBySession[sessionId] = 0
      scope.launch {
        mutex.withLock {
          persist()
          publishFlows()
        }
      }
    }
  }

  fun deleteSession(sessionId: String) {
    scope.launch {
      mutex.withLock {
        diskState.sessions.remove(sessionId)
        diskState.messagesBySession.remove(sessionId)
        diskState.unreadBySession.remove(sessionId)
        persist()
        publishFlows()
      }
    }
  }

  fun sendMessage(
    sessionId: String,
    text: String,
    onResult: (Result<AirMailMessage>) -> Unit = {}
  ) {
    val clean = text.trim()
    if (clean.isEmpty()) return
    scope.launch {
      val result = mutex.withLock {
        runCatching {
          ensureLoaded()
          val account = diskState.account ?: error("AirMessage Mail account is not configured")
          val local = diskState.identity ?: error("Local identity missing")
          val session = diskState.sessions[sessionId] ?: error("Session not found")

          val envelope = AirMailCryptoEngine.encryptMessage(
            local = local,
            session = session,
            plaintext = clean.toByteArray(Charsets.UTF_8)
          )
          AirMailTransport.sendEnvelope(account, session.peerEmail, envelope)

          val msg = AirMailMessage(
            id = "out_${System.currentTimeMillis()}_${session.sendCount}",
            sessionId = sessionId,
            outgoing = true,
            text = clean,
            sentAtMs = System.currentTimeMillis(),
            delivered = true
          )
          diskState.messagesBySession.getOrPut(sessionId) { mutableListOf() }.add(msg)
          persist()
          publishFlows()
          msg
        }
      }
      withContext(Dispatchers.Main) { onResult(result) }
    }
  }

  fun startPolling() {
    ensureLoaded()
    if (diskState.account == null || diskState.identity == null) return
    pollingJob?.cancel()
    pollingJob = scope.launch {
      while (isActive) {
        pollOnceInternal()
        delay(POLL_INTERVAL_MS)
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

  private suspend fun pollOnceInternal() = mutex.withLock {
    val account = diskState.account ?: return@withLock
    val local = diskState.identity ?: return@withLock

    _syncStatusFlow.value = "Syncing ${account.imapHost}..."
    runCatching {
      val fetched = AirMailTransport.fetchIncomingEnvelopes(
        cfg = account,
        knownProcessedUids = diskState.processedUids,
        onProcessedUidAck = { uid -> diskState.processedUids.add(uid) }
      )
      var changed = false
      for (item in fetched) {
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
          diskState.sessions[session.sessionId] = session
          val msg = AirMailMessage(
            id = "in_${item.uid}_${inner.n}",
            sessionId = session.sessionId,
            outgoing = false,
            text = String(plaintextBytes, Charsets.UTF_8),
            sentAtMs = inner.sentAtMs
          )
          val list = diskState.messagesBySession.getOrPut(session.sessionId) { mutableListOf() }
          if (list.none { it.id == msg.id }) {
            list.add(msg)
            list.sortBy { it.sentAtMs }
            if (openSessionId != session.sessionId) {
              diskState.unreadBySession[session.sessionId] =
                (diskState.unreadBySession[session.sessionId] ?: 0) + 1
            }
            changed = true
          }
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
      _syncStatusFlow.value = "Active • ${local.pq1Algo} + ${local.pq2Algo}"
    }.onFailure { e ->
      _syncStatusFlow.value = "Sync error: ${e.message ?: "network"}"
    }
  }

  private fun persist() {
    runCatching {
      stateFile().writeText(json.encodeToString(diskState))
    }
  }

  private fun publishFlows() {
    _configuredFlow.value = diskState.account != null && diskState.identity != null
    val msgMap = diskState.messagesBySession.mapValues { it.value.toList() }
    _messagesFlow.value = msgMap
    _chatsFlow.value = diskState.sessions.values.map { s ->
      val msgs = msgMap[s.sessionId].orEmpty()
      val last = msgs.lastOrNull()
      AirMailChatSummary(
        sessionId = s.sessionId,
        peerEmail = s.peerEmail,
        peerDisplayName = s.peerDisplayName,
        peerPq1Algo = s.peerPq1Algo,
        peerPq2Algo = s.peerPq2Algo,
        lastMessage = last?.text.orEmpty(),
        lastTimestampMs = last?.sentAtMs ?: 0L,
        unreadCount = diskState.unreadBySession[s.sessionId] ?: 0
      )
    }.sortedByDescending { it.lastTimestampMs }
  }
}
