package chat.simplex.p2p.mail

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
  val processedUids: MutableSet<Long> = mutableSetOf()
)

object AirMailManager {
  const val INVITE_PREFIX = "airmail://v1#"
  private const val POLL_INTERVAL_MS = 15_000L

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutex = Mutex()
  private var pollingJob: Job? = null
  private var loaded = false

  private var diskState = AirMailDiskState()

  private val _chatsFlow = MutableStateFlow<List<AirMailChatSummary>>(emptyList())
  val chatsFlow: StateFlow<List<AirMailChatSummary>> = _chatsFlow

  private val _messagesFlow = MutableStateFlow>>(emptyMap())
  val messagesFlow: StateFlow>> = _messagesFlow

  private val _configuredFlow = MutableStateFlow(false)
  val configuredFlow: StateFlow<Boolean> = _configuredFlow

  private fun storageDir(): File = File(getAppFilePath("flex_settings_dir/airmail")).apply { mkdirs() }
  private fun stateFile(): File = File(storageDir(), "airmail_state.json")

  fun isAirMailInviteUri(raw: String?): Boolean =
    raw != null && raw.trim().startsWith(INVITE_PREFIX, ignoreCase = true)

  fun ensureLoaded() {
    if (loaded) return
    loaded = true
    runCatching {
      val f = stateFile()
      if (f.exists()) {
        diskState = json.decodeFromString(AirMailDiskState.serializer(), f.readText())
      }
    }
    publishFlows()
  }

  fun configureAccount(
    account: AirMailAccountConfig,
    displayName: String,
    regenerateKeys: Boolean = false
  ): Result<AirMailLocalIdentity> = runCatching {
    ensureLoaded()
    val existingId = diskState.identity
    val identity = if (existingId != null && !regenerateKeys && existingId.email.equals(account.email, ignoreCase = true)) {
      existingId.copy(displayName = displayName.trim().ifEmpty { existingId.displayName })
    } else {
      AirMailCryptoEngine.generateLocalIdentity(account.email, displayName)
    }
    diskState = diskState.copy(account = account, identity = identity)
    persist()
    publishFlows()
    startPolling()
    identity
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

    // Reuse existing session with the same peer email if already established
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

  fun sendMessage(
    sessionId: String,
    text: String,
    onResult: (Result<AirMailMessage>) -> Unit = {}
  ) {
    scope.launch {
      val result = mutex.withLock {
        runCatching {
          ensureLoaded()
          val account = diskState.account ?: error("AirMessage Mail account is not configured")
          val local = diskState.identity ?: error("Local identity missing")
          val session = diskState.sessions[sessionId] ?: error("Session $sessionId not found")

          val envelope = AirMailCryptoEngine.encryptMessage(
            local = local,
            session = session,
            plaintext = text.toByteArray(Charsets.UTF_8)
          )
          AirMailTransport.sendEnvelope(account, session.peerEmail, envelope)

          val msg = AirMailMessage(
            id = "out_${System.currentTimeMillis()}_${session.sendCount}",
            sessionId = sessionId,
            outgoing = true,
            text = text,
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
          }
          changed = true
        }
      }
      if (changed || fetched.isNotEmpty()) {
        // Keep processed UID set bounded
        if (diskState.processedUids.size > 2000) {
          val keep = diskState.processedUids.sorted().takeLast(1000).toSet()
          diskState.processedUids.clear()
          diskState.processedUids.addAll(keep)
        }
        persist()
        publishFlows()
      }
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
        lastMessage = last?.text.orEmpty(),
        lastTimestampMs = last?.sentAtMs ?: 0L,
        unreadCount = 0
      )
    }.sortedByDescending { it.lastTimestampMs }
  }
}
