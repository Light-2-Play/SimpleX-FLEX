package chat.simplex.p2p

import chat.simplex.common.platform.getAppFilePath
import chat.simplex.p2p.mail.AirMailLocalStateCrypto
import chat.simplex.p2p.mail.FlexMemory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.*
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class AirDeliveryStatus {
  SENDING,
  DELIVERED,
  READ,
  FAILED
}

data class AirProfile(
  val displayName: String,
  val fullName: String = "",
  val image: String? = null
)

data class AirMessageItem(
  val id: String = UUID.randomUUID().toString(),
  val text: String,
  val isOutgoing: Boolean,
  val timestampMs: Long = System.currentTimeMillis(),
  val status: AirDeliveryStatus = AirDeliveryStatus.DELIVERED,
  val replyToId: String? = null,
  val replyToText: String? = null,
  val replyToSender: String? = null,
  val editedAtMs: Long? = null,
  val isDeleted: Boolean = false,
  val myReactions: Set<String> = emptySet(),
  val peerReactions: Set<String> = emptySet(),
  val attachmentName: String? = null,
  val attachmentMime: String? = null,
  val attachmentPath: String? = null,
  val attachmentKind: Byte = 0,
  val attachmentDurationMs: Int = 0,
  val ttlSeconds: Int = 0
)

data class AirMessageChat(
  val id: String = UUID.randomUUID().toString(),
  val displayName: String,
  val isHost: Boolean,
  val inviteUri: String,
  val dhtSecret: ByteArray,
  val peerEd25519Pub: ByteArray = ByteArray(0),
  val peerX25519Pub: ByteArray = ByteArray(0),
  val isConnected: Boolean = false,
  val isConnecting: Boolean = false,
  val peerAddr: String? = null,
  val statusLabel: String = "Waiting for peer...",
  val unreadCount: Int = 0,
  val updatedAtMs: Long = System.currentTimeMillis(),
  val messages: List<AirMessageItem> = emptyList(),
  val peerFullName: String = "",
  val peerAvatar: String? = null,
  val isPeerTyping: Boolean = false,
  val disappearingSeconds: Int = 0,
  val isVerified: Boolean = false,
  val isMuted: Boolean = false,
  val keyChangedWarning: Boolean = false
)

data class AirMessageState(
  val isNodeRunning: Boolean = false,
  val localPort: Int = 0,
  val onionAddress: String? = null,
  val torStatus: String = "Checking Tor daemon...",
  val torSocksPort: Int = 0,
  val torControlPort: Int = 0,
  val chats: List<AirMessageChat> = emptyList()
)

@Serializable
private data class EncryptedBinaryEnvelope(
  val v: Int = 1,
  val b: String
)

object AirMessageManager {
  private const val FRAME_TEXT: Byte = 0x01
  private const val FRAME_RENAME: Byte = 0x02
  private const val FRAME_PROFILE: Byte = 0x03
  private const val FRAME_MSG_V2: Byte = 0x04
  private const val FRAME_EDIT: Byte = 0x05
  private const val FRAME_DELETE: Byte = 0x06
  private const val FRAME_REACTION: Byte = 0x07
  private const val FRAME_RECEIPT: Byte = 0x08
  private const val FRAME_TYPING: Byte = 0x09
  private const val FRAME_CHUNK: Byte = 0x0A
  private const val FRAME_DISAPPEARING: Byte = 0x0B
  private const val FRAME_IDENTITY_PROOF: Byte = 0x0C

  private const val RECEIPT_DELIVERED: Byte = 1
  private const val RECEIPT_READ: Byte = 2

  const val CHUNK_AVATAR: Byte = 1
  const val CHUNK_IMAGE: Byte = 2
  const val CHUNK_VOICE: Byte = 3
  const val CHUNK_FILE: Byte = 4
  const val CHUNK_VIDEO: Byte = 5
  const val MAX_ATTACHMENT_BYTES: Long = 8L * 1024L * 1024L
  private const val MAX_AVATAR_BYTES: Int = 256 * 1024
  private const val CHUNK_SIZE_BYTES = 16 * 1024
  private const val MAX_INCOMING_CHUNK_SLICE_BYTES = 64 * 1024
  private const val MAX_INCOMING_CHUNKS_COUNT = 540
  private const val MAX_CONCURRENT_CHUNK_TRANSFERS = 16
  private const val STALE_CHUNK_TRANSFER_MS = 5L * 60L * 1000L

  private val storageJson = Json { ignoreUnknownKeys = true }
  private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

  private val appFilesCanonicalRoot: String by lazy {
    runCatching { File(getAppFilePath("")).canonicalPath }.getOrDefault("")
  }

  private fun isInsideAppDir(file: File): Boolean {
    val root = appFilesCanonicalRoot
    if (root.isEmpty()) return false
    return runCatching {
      val path = file.canonicalPath
      path == root || path.startsWith(root + File.separator)
    }.getOrDefault(false)
  }

  private fun deleteAttachmentIfSafe(path: String?) {
    if (path.isNullOrBlank()) return
    runCatching {
      val f = File(path)
      if (f.exists() && f.isFile && isInsideAppDir(f)) {
        f.delete()
      }
    }
  }

  private fun resolveBaseDir(): File =
    File(getAppFilePath("flex_settings_dir"), "air_message").apply { mkdirs() }

  private val identityFile get() = File(resolveBaseDir(), "identity_v2.bin")
  private val chatsFile get() = File(resolveBaseDir(), "chats_v2.bin")
  private val onionKeyFile get() = File(resolveBaseDir(), "onion_v3.key")
  private val torPortsFile get() = File(resolveBaseDir(), "tor_ports.txt")

  private val _state = MutableStateFlow(AirMessageState())
  val state: StateFlow<AirMessageState> = _state.asStateFlow()

  @Volatile private var loaded = false
  @Volatile private var identity: FlexPqeCrypto.NodeIdentity? = null
  @Volatile private var torTransport: FlexTorTransport? = null
  @Volatile private var openChatId: String? = null
  @Volatile private var localProfileProvider: (() -> AirProfile)? = null
  private var backgroundJob: Job? = null
  private val typingClearJobs = ConcurrentHashMap<String, Job>()
  private val incomingChunks = ConcurrentHashMap<String, ChunkBuffer>()
  private val activeTranscriptHashes = ConcurrentHashMap<String, ByteArray>()
  private val reconnectNextAtMs = ConcurrentHashMap<String, Long>()
  private val reconnectAttempts = ConcurrentHashMap<String, Int>()
  private val connectingChatIds = ConcurrentHashMap.newKeySet<String>()

  private val initDeferred = CompletableDeferred<Unit>()
  private val createInviteMutex = Mutex()

  private class ChunkBuffer(
    val totalChunks: Int,
    val kind: Byte,
    val msgId: String,
    val fileName: String,
    val mimeType: String,
    val caption: String,
    val durationMs: Int,
    val ttlSeconds: Int,
    val maxTotalBytes: Long,
    @Volatile var lastUpdatedMs: Long = System.currentTimeMillis()
  ) {
    val parts = arrayOfNulls<ByteArray>(totalChunks)
    var receivedCount = 0
    var receivedBytes = 0L
  }

  fun setLocalProfileProvider(provider: () -> AirProfile) {
    localProfileProvider = provider
  }

  fun currentLocalProfile(): AirProfile =
    runCatching { localProfileProvider?.invoke() }.getOrNull()
      ?: AirProfile(displayName = "SimpleX User")

  fun ensureLoaded() {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      loaded = true
    }
    scope.launch {
      try {
        runCatching {
          val id = loadOrCreateIdentity()
          val savedChats = loadChats()
          val (socksPort, controlPort) = loadTorPorts()
          identity = id
          _state.update { cur ->
            val existingIds = cur.chats.map { it.id }.toSet()
            cur.copy(
              torSocksPort = socksPort,
              torControlPort = controlPort,
              chats = cur.chats + savedChats.filterNot { it.id in existingIds }
            )
          }
          startNodeInternal(id, savedChats)
        }
      } finally {
        if (!initDeferred.isCompleted) {
          initDeferred.complete(Unit)
        }
      }
    }
  }

  private suspend fun awaitLoaded() {
    ensureLoaded()
    initDeferred.await()
  }

  fun setTorPorts(socksPort: Int, controlPort: Int) {
    val s = if (socksPort in 1..65535) socksPort else 0
    val c = if (controlPort in 1..65535) controlPort else 0
    _state.update { it.copy(torSocksPort = s, torControlPort = c) }
    scope.launch {
      runCatching { torPortsFile.writeText("$s:$c") }
      val node = torTransport ?: return@launch
      val onion = node.ensureOnionServiceHosted(s, c)
      refreshTorStateLabel(node, onion)
    }
  }

  suspend fun createOneTimeInvite(
    contactName: String = "",
    replaceChatId: String? = null
  ): AirMessageChat = withContext(Dispatchers.IO) {
    awaitLoaded()
    createInviteMutex.withLock {
      val now = System.currentTimeMillis()
      if (replaceChatId == null) {
        val recentDraft = _state.value.chats.firstOrNull { c ->
          c.isHost && !c.isConnected && c.messages.isEmpty() && (now - c.updatedAtMs) in 0L..5_000L
        }
        if (recentDraft != null) return@withLock recentDraft
      }

      val id = identity ?: loadOrCreateIdentity().also { identity = it }
      val node = startNodeInternal(id, _state.value.chats)
      val onion = node.ensureOnionServiceHosted(_state.value.torSocksPort, _state.value.torControlPort)
      refreshTorStateLabel(node, onion)

      if (onion.isNullOrBlank()) {
        error(
          node.lastControlError
            ?: "Tor ControlPort unavailable. Start Orbot (Android) or Tor (Windows) on 127.0.0.1:9050/9051."
        )
      }

      val secret = FlexPqeCrypto.generateOneTimeSecret()
      val inviteUri = id.exportOneTimeInvite(secret, onionAddress = onion)

      if (replaceChatId != null) {
        val old = _state.value.chats.firstOrNull { it.id == replaceChatId }
        if (old != null && old.isHost && !old.isConnected && old.messages.isEmpty()) {
          node.unregisterHostChannel(replaceChatId)
          activeTranscriptHashes.remove(replaceChatId)
        }
      }

      val baseChats = _state.value.chats.filterNot { c ->
        replaceChatId != null && c.id == replaceChatId && c.isHost && !c.isConnected && c.messages.isEmpty()
      }
      val index = baseChats.size + 1
      val cleanName = contactName.trim().ifEmpty { "Air Peer #$index" }

      val chat = AirMessageChat(
        displayName = cleanName,
        isHost = true,
        inviteUri = inviteUri,
        dhtSecret = secret,
        updatedAtMs = now,
        statusLabel = "Hosting Onion v3 (${onion.take(16)}...)"
      )

      var updatedSnapshot: List<AirMessageChat> = emptyList()
      _state.update { cur ->
        val filtered = cur.chats.filterNot { c ->
          c.id == chat.id ||
            (replaceChatId != null && c.id == replaceChatId && c.isHost && !c.isConnected && c.messages.isEmpty())
        }
        val next = listOf(chat) + filtered
        updatedSnapshot = next
        cur.copy(chats = next)
      }
      saveChats(updatedSnapshot)
      node.registerHostChannel(chat.id, secret)

      chat
    }
  }

  fun connectFromInviteUri(
    inviteUri: String,
    directOnionOverride: String = "",
    onChatReady: ((chatId: String) -> Unit)? = null
  ) {
    scope.launch {
      runCatching {
        awaitLoaded()
        val parsed = runCatching { FlexPqeCrypto.parseInvite(inviteUri) }.getOrNull() ?: return@launch
        val id = identity ?: loadOrCreateIdentity().also { identity = it }

        val existing = _state.value.chats.firstOrNull { it.dhtSecret.contentEquals(parsed.channelSecret) }
        val chat = if (existing != null) {
          existing
        } else {
          val idx = _state.value.chats.size + 1
          val created = AirMessageChat(
            displayName = "Air Peer #$idx",
            isHost = false,
            inviteUri = inviteUri.trim(),
            dhtSecret = parsed.channelSecret,
            peerEd25519Pub = parsed.ed25519Pub,
            peerX25519Pub = parsed.x25519Pub,
            isConnecting = true,
            statusLabel = "Building Tor Onion v3 circuit..."
          )
          val updated = listOf(created) + _state.value.chats
          _state.update { it.copy(chats = updated) }
          saveChats(updated)
          created
        }

        if (onChatReady != null) {
          withContext(Dispatchers.Main) {
            onChatReady(chat.id)
          }
        }

        val node = startNodeInternal(id, _state.value.chats)
        if (!node.hasActiveSession(chat.id)) {
          connectClientChannel(node, chat, parsed, directOnionOverride)
        } else {
          val th = activeTranscriptHashes[chat.id] ?: node.getSessionTranscriptHash(chat.id)
          if (th != null) sendIdentityProof(node, chat.id, th)
          sendLocalProfile(node, chat.id)
        }
      }
    }
  }

  fun reconnectChat(chatId: String, directOnionOverride: String = "") {
    scope.launch {
      runCatching {
        awaitLoaded()
        val chat = _state.value.chats.firstOrNull { it.id == chatId } ?: return@launch
        val id = identity ?: loadOrCreateIdentity().also { identity = it }
        val node = startNodeInternal(id, _state.value.chats)

        if (chat.isHost) {
          updateChat(chatId) { it.copy(isConnecting = true, statusLabel = "Checking Tor Onion v3 service...") }
          node.registerHostChannel(chat.id, chat.dhtSecret)
          val onion = node.ensureOnionServiceHosted(_state.value.torSocksPort, _state.value.torControlPort)
          refreshTorStateLabel(node, onion)
          updateChat(chatId) {
            if (it.isConnected) it
            else it.copy(
              isConnecting = false,
              statusLabel = if (onion != null) "Hosting Onion v3 (${onion.take(16)}...)"
              else (node.lastControlError ?: "Tor ControlPort unavailable")
            )
          }
        } else {
          val parsed = runCatching { FlexPqeCrypto.parseInvite(chat.inviteUri) }.getOrNull() ?: return@launch
          connectClientChannel(node, chat, parsed, directOnionOverride)
        }
      }
    }
  }

  fun syncLocalProfile(chatId: String) {
    val node = torTransport ?: return
    scope.launch { sendLocalProfile(node, chatId) }
  }

  fun syncLocalProfileToAll() {
    val node = torTransport ?: return
    val connected = _state.value.chats.filter { it.isConnected }
    scope.launch {
      for (c in connected) {
        sendLocalProfile(node, c.id)
      }
    }
  }

  fun sendMessage(
    chatId: String,
    text: String,
    replyToId: String? = null,
    ttlSeconds: Int = 0
  ): AirMessageItem? {
    val clean = text.trim()
    val node = torTransport ?: return null
    if (clean.isEmpty()) return null

    val chat = _state.value.chats.firstOrNull { it.id == chatId }
    val replyTarget = replyToId?.let { rid -> chat?.messages?.firstOrNull { it.id == rid } }
    val replySender = when {
      replyTarget == null -> null
      replyTarget.isOutgoing -> currentLocalProfile().displayName
      else -> chat?.displayName ?: "Peer"
    }
    val replySnippet = replyTarget?.let {
      it.text.ifBlank { it.attachmentName ?: "Attachment" }.take(120)
    }
    val effectiveTtl = ttlSeconds.coerceAtLeast(0)

    val msg = AirMessageItem(
      text = clean,
      isOutgoing = true,
      status = AirDeliveryStatus.SENDING,
      replyToId = replyTarget?.id,
      replyToText = replySnippet,
      replyToSender = replySender,
      ttlSeconds = effectiveTtl
    )
    updateChat(chatId, persist = true) {
      it.copy(
        messages = it.messages + msg,
        updatedAtMs = msg.timestampMs
      )
    }

    sendTyping(chatId, false)
    scope.launch {
      val payload = encodeFrame(FRAME_MSG_V2) { out ->
        writeString(out, msg.id)
        writeString(out, msg.text)
        writeString(out, msg.replyToId.orEmpty())
        writeString(out, msg.replyToText.orEmpty())
        writeString(out, msg.replyToSender.orEmpty())
        out.writeLong(msg.timestampMs)
        out.writeInt(msg.ttlSeconds)
      }
      val ok = runCatching { node.sendReliableMessage(chatId, payload) }.getOrDefault(false)
      val finalStatus = if (ok) AirDeliveryStatus.DELIVERED else AirDeliveryStatus.FAILED
      updateChat(chatId, persist = true) { cur ->
        cur.copy(
          messages = cur.messages.map { m ->
            if (m.id == msg.id && m.status != AirDeliveryStatus.READ) m.copy(status = finalStatus) else m
          }
        )
      }
    }
    return msg
  }

  fun retryMessage(chatId: String, msgId: String) {
    val node = torTransport ?: return
    val msg = _state.value.chats.firstOrNull { it.id == chatId }
      ?.messages?.firstOrNull { it.id == msgId && it.isOutgoing } ?: return

    updateChat(chatId, persist = true) { cur ->
      cur.copy(messages = cur.messages.map { if (it.id == msgId) it.copy(status = AirDeliveryStatus.SENDING) else it })
    }

    scope.launch {
      val ok = if (msg.attachmentKind != 0.toByte() && !msg.attachmentPath.isNullOrEmpty()) {
        val f = File(msg.attachmentPath)
        val bytes = if (f.exists() && f.isFile && isInsideAppDir(f) && f.length() in 1L..MAX_ATTACHMENT_BYTES) {
          runCatching { f.readBytes() }.getOrNull()
        } else null
        if (bytes != null && bytes.isNotEmpty()) {
          sendChunkedBytes(
            node = node,
            chatId = chatId,
            kind = msg.attachmentKind,
            msgId = msg.id,
            fileName = msg.attachmentName ?: "file",
            mimeType = msg.attachmentMime ?: "application/octet-stream",
            bytes = bytes,
            caption = msg.text,
            durationMs = msg.attachmentDurationMs,
            ttlSeconds = msg.ttlSeconds
          )
        } else false
      } else {
        val payload = encodeFrame(FRAME_MSG_V2) { out ->
          writeString(out, msg.id)
          writeString(out, msg.text)
          writeString(out, msg.replyToId.orEmpty())
          writeString(out, msg.replyToText.orEmpty())
          writeString(out, msg.replyToSender.orEmpty())
          out.writeLong(msg.timestampMs)
          out.writeInt(msg.ttlSeconds)
        }
        runCatching { node.sendReliableMessage(chatId, payload) }.getOrDefault(false)
      }
      val finalStatus = if (ok) AirDeliveryStatus.DELIVERED else AirDeliveryStatus.FAILED
      updateChat(chatId, persist = true) { cur ->
        cur.copy(messages = cur.messages.map { if (it.id == msgId) it.copy(status = finalStatus) else it })
      }
    }
  }

  fun editMessage(chatId: String, msgId: String, newText: String) {
    val clean = newText.trim()
    val node = torTransport ?: return
    if (clean.isEmpty()) return
    val now = System.currentTimeMillis()

    updateChat(chatId, persist = true) { cur ->
      cur.copy(
        messages = cur.messages.map { m ->
          if (m.id == msgId && m.isOutgoing && !m.isDeleted) m.copy(text = clean, editedAtMs = now) else m
        }
      )
    }

    scope.launch {
      val payload = encodeFrame(FRAME_EDIT) { out ->
        writeString(out, msgId)
        writeString(out, clean)
        out.writeLong(now)
      }
      runCatching { node.sendReliableMessage(chatId, payload) }
    }
  }

  fun deleteMessage(chatId: String, msgId: String, forEveryone: Boolean) {
    deleteMessages(chatId, setOf(msgId), forEveryone)
  }

  fun deleteMessages(chatId: String, msgIds: Set<String>, forEveryone: Boolean) {
    if (msgIds.isEmpty()) return
    val pathsToDelete = mutableListOf<String?>()
    updateChat(chatId, persist = true) { cur ->
      cur.messages.filter { it.id in msgIds }.forEach { pathsToDelete.add(it.attachmentPath) }
      val updatedMsgs = if (forEveryone) {
        cur.messages.map { m ->
          if (m.id in msgIds) m.copy(
            text = "",
            isDeleted = true,
            myReactions = emptySet(),
            peerReactions = emptySet(),
            attachmentName = null,
            attachmentPath = null,
            attachmentKind = 0
          ) else m
        }
      } else {
        cur.messages.filterNot { it.id in msgIds }
      }
      cur.copy(messages = updatedMsgs)
    }
    scope.launch { pathsToDelete.forEach { deleteAttachmentIfSafe(it) } }
    if (forEveryone) {
      val node = torTransport ?: return
      scope.launch {
        for (id in msgIds) {
          val payload = encodeFrame(FRAME_DELETE) { out -> writeString(out, id) }
          runCatching { node.sendReliableMessage(chatId, payload) }
        }
      }
    }
  }

  fun toggleReaction(chatId: String, msgId: String, emoji: String) {
    val node = torTransport
    var added = true
    updateChat(chatId, persist = true) { cur ->
      cur.copy(
        messages = cur.messages.map { m ->
          if (m.id == msgId && !m.isDeleted) {
            val next = if (emoji in m.myReactions) {
              added = false
              m.myReactions - emoji
            } else {
              added = true
              m.myReactions + emoji
            }
            m.copy(myReactions = next)
          } else m
        }
      )
    }

    if (node != null) {
      scope.launch {
        val payload = encodeFrame(FRAME_REACTION) { out ->
          writeString(out, msgId)
          writeString(out, emoji)
          out.writeBoolean(added)
        }
        runCatching { node.sendReliableMessage(chatId, payload) }
      }
    }
  }

  fun setReaction(chatId: String, msgId: String, emoji: String, add: Boolean) {
    updateChat(chatId, persist = true) { cur ->
      cur.copy(
        messages = cur.messages.map { m ->
          if (m.id == msgId && !m.isDeleted) {
            val next = if (add) m.myReactions + emoji else m.myReactions - emoji
            m.copy(myReactions = next)
          } else m
        }
      )
    }
    val node = torTransport ?: return
    scope.launch {
      val payload = encodeFrame(FRAME_REACTION) { out ->
        writeString(out, msgId)
        writeString(out, emoji)
        out.writeBoolean(add)
      }
      runCatching { node.sendReliableMessage(chatId, payload) }
    }
  }

  fun sendTyping(chatId: String, isTyping: Boolean) {
    val node = torTransport ?: return
    val chat = _state.value.chats.firstOrNull { it.id == chatId } ?: return
    if (!chat.isConnected) return
    scope.launch {
      val payload = encodeFrame(FRAME_TYPING) { out ->
        out.writeBoolean(isTyping)
      }
      runCatching { node.sendReliableMessage(chatId, payload) }
    }
  }

  fun setDisappearingTimer(chatId: String, seconds: Int) {
    val clamped = seconds.coerceAtLeast(0)
    updateChat(chatId, persist = true) { it.copy(disappearingSeconds = clamped) }
    val node = torTransport ?: return
    scope.launch {
      val payload = encodeFrame(FRAME_DISAPPEARING) { out ->
        out.writeInt(clamped)
      }
      runCatching { node.sendReliableMessage(chatId, payload) }
    }
  }

  fun setVerified(chatId: String, verified: Boolean) {
    updateChat(chatId, persist = true) {
      it.copy(isVerified = verified, keyChangedWarning = if (verified) false else it.keyChangedWarning)
    }
  }

  fun toggleMute(chatId: String) {
    updateChat(chatId, persist = true) { it.copy(isMuted = !it.isMuted) }
  }

  fun setMuted(chatId: String, muted: Boolean) {
    updateChat(chatId, persist = true) { it.copy(isMuted = muted) }
  }

  fun clearHistory(chatId: String) {
    val paths = _state.value.chats.firstOrNull { it.id == chatId }?.messages?.mapNotNull { it.attachmentPath }.orEmpty()
    updateChat(chatId, persist = true) { it.copy(messages = emptyList(), unreadCount = 0) }
    scope.launch { paths.forEach { deleteAttachmentIfSafe(it) } }
  }

  fun safetyCodeFor(chat: AirMessageChat): AirMessageSecurity.SafetyCode? {
    val id = identity ?: return null
    return AirMessageSecurity.computeSafetyCode(
      myEd25519Pub = id.ed25519Pub,
      myX25519Pub = id.x25519Pub,
      peerEd25519Pub = chat.peerEd25519Pub,
      peerX25519Pub = chat.peerX25519Pub,
      dhtSecret = chat.dhtSecret,
      sessionTranscriptHash = activeTranscriptHashes[chat.id]
        ?: torTransport?.getSessionTranscriptHash(chat.id)
    )
  }

  fun verifySafetyCodeInput(chatId: String, input: String): Boolean {
    val chat = _state.value.chats.firstOrNull { it.id == chatId } ?: return false
    val localCode = safetyCodeFor(chat) ?: return false
    val ok = AirMessageSecurity.verifyScannedCode(localCode, input)
    if (ok) {
      updateChat(chatId, persist = true) {
        it.copy(isVerified = true, keyChangedWarning = false)
      }
    }
    return ok
  }

  fun dismissKeyChangedWarning(chatId: String) {
    updateChat(chatId, persist = true) { it.copy(keyChangedWarning = false) }
  }

  fun securityFingerprint(chat: AirMessageChat): String =
    safetyCodeFor(chat)?.hexFingerprint ?: "Waiting for peer handshake..."

  fun sendBinaryAttachment(
    chatId: String,
    kind: Byte,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
    caption: String = "",
    durationMs: Int = 0,
    ttlSeconds: Int = 0
  ): AirMessageItem? {
    val node = torTransport ?: return null
    if (bytes.isEmpty() || bytes.size > MAX_ATTACHMENT_BYTES) return null
    val msgId = UUID.randomUUID().toString()
    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80).ifBlank { "attachment" }
    val savedFile = File(getAppFilePath("air_${msgId}_$safeName"))
    if (!isInsideAppDir(savedFile)) return null
    runCatching { savedFile.writeBytes(bytes) }.onFailure { return null }

    val cleanCaption = caption.trim()
    val msg = AirMessageItem(
      id = msgId,
      text = cleanCaption,
      isOutgoing = true,
      status = AirDeliveryStatus.SENDING,
      attachmentName = fileName,
      attachmentMime = mimeType,
      attachmentPath = savedFile.absolutePath,
      attachmentKind = kind,
      attachmentDurationMs = durationMs,
      ttlSeconds = ttlSeconds.coerceAtLeast(0)
    )
    updateChat(chatId, persist = true) {
      it.copy(messages = it.messages + msg, updatedAtMs = msg.timestampMs)
    }

    sendTyping(chatId, false)
    scope.launch {
      val ok = sendChunkedBytes(
        node = node,
        chatId = chatId,
        kind = kind,
        msgId = msgId,
        fileName = fileName,
        mimeType = mimeType,
        bytes = bytes,
        caption = cleanCaption,
        durationMs = durationMs,
        ttlSeconds = msg.ttlSeconds
      )
      val status = if (ok) AirDeliveryStatus.DELIVERED else AirDeliveryStatus.FAILED
      updateChat(chatId, persist = true) { cur ->
        cur.copy(messages = cur.messages.map { if (it.id == msgId) it.copy(status = status) else it })
      }
    }
    return msg
  }

  fun renameChat(chatId: String, newName: String) {
    val clean = newName.trim()
    if (clean.isEmpty()) return
    updateChat(chatId, persist = true) { it.copy(displayName = clean) }
  }

  fun deleteChat(chatId: String) {
    val paths = _state.value.chats.firstOrNull { it.id == chatId }?.messages?.mapNotNull { it.attachmentPath }.orEmpty()
    torTransport?.unregisterHostChannel(chatId)
    activeTranscriptHashes.remove(chatId)
    reconnectAttempts.remove(chatId)
    reconnectNextAtMs.remove(chatId)
    incomingChunks.keys.removeAll { it.startsWith("$chatId|") }
    val updated = _state.value.chats.filterNot { it.id == chatId }
    _state.update { it.copy(chats = updated) }
    scope.launch {
      paths.forEach { deleteAttachmentIfSafe(it) }
      saveChats(updated)
    }
  }

  fun setOpenChat(chatId: String?) {
    openChatId = chatId
    if (chatId != null) {
      val chat = _state.value.chats.firstOrNull { it.id == chatId }
      val unreadIncoming = chat?.messages?.filter { !it.isOutgoing }?.takeLast(30)?.map { it.id }.orEmpty()
      updateChat(chatId) { it.copy(unreadCount = 0) }
      if (unreadIncoming.isNotEmpty() && chat?.isConnected == true) {
        sendReceipt(chatId, RECEIPT_READ, unreadIncoming)
      }
    }
  }

  private fun sendReceipt(chatId: String, type: Byte, msgIds: List<String>) {
    val node = torTransport ?: return
    if (msgIds.isEmpty()) return
    scope.launch {
      val payload = encodeFrame(FRAME_RECEIPT) { out ->
        out.writeByte(type.toInt())
        val limited = msgIds.takeLast(32)
        out.writeInt(limited.size)
        for (id in limited) writeString(out, id)
      }
      runCatching { node.sendReliableMessage(chatId, payload) }
    }
  }

  private suspend fun sendIdentityProof(node: FlexTorTransport, chatId: String, transcriptHash: ByteArray) {
    val id = identity ?: return
    val signData = "AMSS-v1:bind".toByteArray(Charsets.US_ASCII) + transcriptHash + id.x25519Pub
    val sig = FlexPqeCrypto.ed25519Sign(id.ed25519Priv, signData)
    val payload = encodeFrame(FRAME_IDENTITY_PROOF) { out ->
      writeBytes(out, id.ed25519Pub)
      writeBytes(out, id.x25519Pub)
      writeBytes(out, sig)
    }
    runCatching { node.sendReliableMessage(chatId, payload) }
  }

  private suspend fun sendLocalProfile(node: FlexTorTransport, chatId: String) {
    val profile = currentLocalProfile()
    val payload = encodeFrame(FRAME_PROFILE) { out ->
      writeString(out, profile.displayName)
      writeString(out, profile.fullName)
      val img = profile.image.orEmpty()
      if (img.length <= 4096) writeString(out, img) else writeString(out, "")
    }
    runCatching { node.sendReliableMessage(chatId, payload) }

    val img = profile.image
    if (!img.isNullOrEmpty() && img.length > 4096 && img.length <= MAX_AVATAR_BYTES) {
      val bytes = img.toByteArray(Charsets.UTF_8)
      if (bytes.size <= MAX_AVATAR_BYTES) {
        sendChunkedBytes(node, chatId, CHUNK_AVATAR, "avatar", "avatar.txt", "text/plain", bytes)
      }
    }
  }

  private suspend fun sendChunkedBytes(
    node: FlexTorTransport,
    chatId: String,
    kind: Byte,
    msgId: String,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
    caption: String = "",
    durationMs: Int = 0,
    ttlSeconds: Int = 0
  ): Boolean {
    val totalChunks = ((bytes.size + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES).coerceAtLeast(1)
    val transferId = UUID.randomUUID().toString()
    for (idx in 0 until totalChunks) {
      val start = idx * CHUNK_SIZE_BYTES
      val end = minOf(bytes.size, start + CHUNK_SIZE_BYTES)
      val slice = bytes.copyOfRange(start, end)
      val payload = encodeFrame(FRAME_CHUNK) { out ->
        writeString(out, transferId)
        out.writeByte(kind.toInt())
        writeString(out, msgId)
        writeString(out, fileName)
        writeString(out, mimeType)
        out.writeInt(idx)
        out.writeInt(totalChunks)
        writeBytes(out, slice)
        writeString(out, if (idx == 0) caption else "")
        out.writeInt(durationMs)
        out.writeInt(ttlSeconds)
      }
      val ok = runCatching { node.sendReliableMessage(chatId, payload) }.getOrDefault(false)
      if (!ok) return false
    }
    return true
  }

  private suspend fun connectClientChannel(
    node: FlexTorTransport,
    chat: AirMessageChat,
    peer: FlexPqeCrypto.AirInvite,
    directOnionOverride: String
  ) {
    if (!connectingChatIds.add(chat.id)) return
    try {
      updateChat(chat.id) {
        it.copy(
          isConnecting = true,
          statusLabel = "Connecting via Tor Onion v3..."
        )
      }

      runCatching {
        node.connectToOnion(
          channelId = chat.id,
          peer = peer,
          overrideOnionHostPort = directOnionOverride,
          customSocksPort = _state.value.torSocksPort
        )
      }.onSuccess { (remoteLabel, session) ->
        reconnectAttempts.remove(chat.id)
        reconnectNextAtMs.remove(chat.id)
        activeTranscriptHashes[chat.id] = session.transcriptHash
        updateChat(chat.id, persist = true) {
          it.copy(
            isConnecting = false,
            isConnected = true,
            peerAddr = remoteLabel,
            statusLabel = "PQE Onion v3 ($remoteLabel)"
          )
        }
        sendIdentityProof(node, chat.id, session.transcriptHash)
        sendLocalProfile(node, chat.id)
      }.onFailure { err ->
        val attempts = (reconnectAttempts[chat.id] ?: 0) + 1
        reconnectAttempts[chat.id] = attempts
        val backoffMs = when {
          attempts <= 1 -> 5_000L
          attempts == 2 -> 10_000L
          attempts == 3 -> 20_000L
          else -> 30_000L
        }
        reconnectNextAtMs[chat.id] = System.currentTimeMillis() + backoffMs
        updateChat(chat.id) {
          it.copy(
            isConnecting = false,
            isConnected = false,
            statusLabel = "Tor retry (${err.message ?: "circuit pending"})..."
          )
        }
      }
    } finally {
      connectingChatIds.remove(chat.id)
    }
  }

  private fun startNodeInternal(
    id: FlexPqeCrypto.NodeIdentity,
    chats: List<AirMessageChat>
  ): FlexTorTransport {
    torTransport?.let { existing ->
      chats.filter { it.isHost }.forEach { existing.registerHostChannel(it.id, it.dhtSecret) }
      return existing
    }

    val node = FlexTorTransport(
      identity = id,
      onionKeyFile = onionKeyFile,
      onPeerConnected = { channelId, remoteLabel, session ->
        reconnectAttempts.remove(channelId)
        reconnectNextAtMs.remove(channelId)
        activeTranscriptHashes[channelId] = session.transcriptHash
        updateChat(channelId, persist = true) {
          it.copy(
            isConnected = true,
            isConnecting = false,
            peerAddr = remoteLabel,
            statusLabel = "PQE Onion v3 ($remoteLabel)"
          )
        }
        scope.launch {
          val activeNode = torTransport ?: return@launch
          sendIdentityProof(activeNode, channelId, session.transcriptHash)
          sendLocalProfile(activeNode, channelId)
        }
      },
      onPeerDisconnected = { channelId, reason ->
        val chat = _state.value.chats.firstOrNull { it.id == channelId }
        updateChat(channelId) {
          it.copy(
            isConnected = false,
            isConnecting = false,
            isPeerTyping = false,
            statusLabel = if (it.isHost) "Peer disconnected • Listening on Onion v3..."
            else "Disconnected ($reason) • Reconnecting via Tor..."
          )
        }
        if (chat != null && !chat.isHost) {
          reconnectAttempts[channelId] = 0
          reconnectNextAtMs[channelId] = System.currentTimeMillis() + 2_000L
        }
      },
      onMessageReceived = { channelId, remoteLabel, raw ->
        if (raw.isEmpty()) return@FlexTorTransport
        runCatching { handleIncomingFrame(channelId, remoteLabel, raw) }
      }
    )

    chats.filter { it.isHost }.forEach { node.registerHostChannel(it.id, it.dhtSecret) }
    node.start()
    torTransport = node

    _state.update {
      it.copy(
        isNodeRunning = true,
        localPort = node.localTcpPort
      )
    }

    backgroundJob?.cancel()
    backgroundJob = scope.launch {
      while (isActive) {
        runCatching {
          pruneExpiredMessages()
          pruneStaleIncomingChunks()

          val currentChats = _state.value.chats
          val hostChats = currentChats.filter { it.isHost }
          hostChats.forEach { node.registerHostChannel(it.id, it.dhtSecret) }

          val onion = node.ensureOnionServiceHosted(_state.value.torSocksPort, _state.value.torControlPort)
          refreshTorStateLabel(node, onion)

          if (onion != null && hostChats.isNotEmpty()) {
            _state.update { cur ->
              cur.copy(
                chats = cur.chats.map { c ->
                  if (c.isHost && !c.isConnected) c.copy(statusLabel = "Hosting Onion v3 (${onion.take(16)}...)")
                  else c
                }
              )
            }
          }

          val now = System.currentTimeMillis()
          val clientChats = currentChats.filter { !it.isHost }
          for (chat in clientChats) {
            if (!node.hasActiveSession(chat.id) && !connectingChatIds.contains(chat.id)) {
              val nextAt = reconnectNextAtMs[chat.id] ?: 0L
              if (now >= nextAt) {
                val parsed = runCatching { FlexPqeCrypto.parseInvite(chat.inviteUri) }.getOrNull()
                if (parsed != null) {
                  launch { connectClientChannel(node, chat, parsed, "") }
                }
              }
            }
          }
        }
        delay(6_000L)
      }
    }

    return node
  }

  private fun refreshTorStateLabel(node: FlexTorTransport, onion: String?) {
    val tor = node.detectedTor ?: node.detectLocalTor(_state.value.torSocksPort, _state.value.torControlPort)
    val statusText = when {
      onion != null && tor != null -> "Tor Onion v3 active (SOCKS5 :${tor.socksPort})"
      tor != null && tor.controlPort <= 0 -> "Tor SOCKS5 :${tor.socksPort} (Client-only; enable ControlPort 9051 to host)"
      tor != null -> node.lastControlError ?: "Tor detected on :${tor.socksPort}, waiting for ADD_ONION..."
      else -> "Tor not running (start Orbot / Tor on 127.0.0.1:9050)"
    }
    _state.update {
      it.copy(
        onionAddress = onion ?: it.onionAddress,
        torStatus = statusText
      )
    }
  }

  private fun pruneStaleIncomingChunks() {
    val cutoff = System.currentTimeMillis() - STALE_CHUNK_TRANSFER_MS
    incomingChunks.entries.removeAll { it.value.lastUpdatedMs < cutoff }
  }

  private fun handleIncomingFrame(channelId: String, remoteLabel: String, raw: ByteArray) {
    val statusStr = "PQE Onion v3 ($remoteLabel)"
    when (raw[0]) {
      FRAME_TEXT -> {
        val text = raw.copyOfRange(1, raw.size).toString(Charsets.UTF_8)
        val msg = AirMessageItem(text = text, isOutgoing = false)
        val addUnread = if (openChatId == channelId) 0 else 1
        updateChat(channelId, persist = true) {
          it.copy(
            isConnected = true,
            isPeerTyping = false,
            peerAddr = remoteLabel,
            statusLabel = statusStr,
            unreadCount = it.unreadCount + addUnread,
            updatedAtMs = msg.timestampMs,
            messages = it.messages + msg
          )
        }
      }

      FRAME_RENAME -> {
        val name = raw.copyOfRange(1, raw.size).toString(Charsets.UTF_8).trim().take(128)
        if (name.isNotEmpty()) {
          updateChat(channelId, persist = true) { it.copy(displayName = name) }
        }
      }

      FRAME_IDENTITY_PROOF -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val remoteEd = readBytes(inp)
          val remoteX = readBytes(inp)
          val sig = readBytes(inp)
          if (remoteEd.size != 32 || remoteX.size != 32 || sig.size != 64) return
          val transcriptHash = activeTranscriptHashes[channelId]
            ?: torTransport?.getSessionTranscriptHash(channelId)
            ?: return
          val signData = "AMSS-v1:bind".toByteArray(Charsets.US_ASCII) + transcriptHash + remoteX
          if (!FlexPqeCrypto.ed25519Verify(remoteEd, signData, sig)) return

          updateChat(channelId, persist = true) { cur ->
            val check = AirMessageSecurity.checkPinnedKeys(
              savedEd25519Pub = cur.peerEd25519Pub,
              savedX25519Pub = cur.peerX25519Pub,
              incomingEd25519Pub = remoteEd,
              incomingX25519Pub = remoteX
            )
            when (check) {
              AirMessageSecurity.KeyPinCheck.FIRST_SEEN -> cur.copy(
                peerEd25519Pub = remoteEd,
                peerX25519Pub = remoteX,
                keyChangedWarning = false
              )
              AirMessageSecurity.KeyPinCheck.MATCHED -> cur.copy(
                keyChangedWarning = false
              )
              AirMessageSecurity.KeyPinCheck.CHANGED -> cur.copy(
                peerEd25519Pub = remoteEd,
                peerX25519Pub = remoteX,
                isVerified = false,
                keyChangedWarning = true
              )
            }
          }
        }
      }

      FRAME_PROFILE -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val remoteName = readString(inp).trim().take(128)
          val remoteFullName = readString(inp).trim().take(128)
          val remoteAvatar = readString(inp).takeIf { it.isNotEmpty() && it.length <= MAX_AVATAR_BYTES }
          updateChat(channelId, persist = true) { cur ->
            cur.copy(
              isConnected = true,
              peerAddr = remoteLabel,
              statusLabel = statusStr,
              displayName = remoteName.ifEmpty { cur.displayName },
              peerFullName = remoteFullName,
              peerAvatar = remoteAvatar ?: cur.peerAvatar
            )
          }
        }
      }

      FRAME_MSG_V2 -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp).take(128)
          if (msgId.isBlank()) return
          val text = readString(inp)
          val replyId = readString(inp).ifEmpty { null }
          val replyText = readString(inp).ifEmpty { null }
          val replySender = readString(inp).ifEmpty { null }
          val ts = inp.readLong()
          val ttl = if (inp.available() >= 4) inp.readInt().coerceAtLeast(0) else 0
          val msg = AirMessageItem(
            id = msgId,
            text = text,
            isOutgoing = false,
            timestampMs = ts,
            replyToId = replyId,
            replyToText = replyText,
            replyToSender = replySender,
            ttlSeconds = ttl
          )
          val isOpen = openChatId == channelId
          updateChat(channelId, persist = true) { cur ->
            if (cur.messages.any { it.id == msgId }) return@updateChat cur
            cur.copy(
              isConnected = true,
              isPeerTyping = false,
              peerAddr = remoteLabel,
              statusLabel = statusStr,
              unreadCount = cur.unreadCount + (if (isOpen) 0 else 1),
              updatedAtMs = maxOf(cur.updatedAtMs, ts),
              messages = cur.messages + msg
            )
          }
          sendReceipt(channelId, if (isOpen) RECEIPT_READ else RECEIPT_DELIVERED, listOf(msgId))
        }
      }

      FRAME_EDIT -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
          val newText = readString(inp)
          val editedAt = inp.readLong()
          updateChat(channelId, persist = true) { cur ->
            cur.copy(
              messages = cur.messages.map { m ->
                // Peer can only edit their own incoming messages
                if (m.id == msgId && !m.isOutgoing && !m.isDeleted) m.copy(text = newText, editedAtMs = editedAt) else m
              }
            )
          }
        }
      }

      FRAME_DELETE -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
          val pathsToDelete = mutableListOf<String?>()
          updateChat(channelId, persist = true) { cur ->
            cur.messages.filter { it.id == msgId }.forEach { pathsToDelete.add(it.attachmentPath) }
            cur.copy(
              messages = cur.messages.map { m ->
                if (m.id == msgId) m.copy(
                  text = "",
                  isDeleted = true,
                  myReactions = emptySet(),
                  peerReactions = emptySet(),
                  attachmentName = null,
                  attachmentPath = null,
                  attachmentKind = 0
                ) else m
              }
            )
          }
          pathsToDelete.forEach { deleteAttachmentIfSafe(it) }
        }
      }

      FRAME_REACTION -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
          val emoji = readString(inp).take(16)
          val added = inp.readBoolean()
          if (emoji.isEmpty()) return
          updateChat(channelId, persist = true) { cur ->
            cur.copy(
              messages = cur.messages.map { m ->
                if (m.id == msgId && !m.isDeleted) {
                  val next = if (added) m.peerReactions + emoji else m.peerReactions - emoji
                  m.copy(peerReactions = next)
                } else m
              }
            )
          }
        }
      }

      FRAME_RECEIPT -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val receiptType = inp.readByte()
          val count = inp.readInt().coerceIn(0, 64)
          val ids = HashSet<String>(count)
          repeat(count) { ids.add(readString(inp)) }
          val targetStatus = if (receiptType == RECEIPT_READ) AirDeliveryStatus.READ else AirDeliveryStatus.DELIVERED
          updateChat(channelId, persist = true) { cur ->
            cur.copy(
              messages = cur.messages.map { m ->
                if (m.isOutgoing && m.id in ids) {
                  if (m.status == AirDeliveryStatus.READ) m else m.copy(status = targetStatus)
                } else m
              }
            )
          }
        }
      }

      FRAME_TYPING -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val typing = inp.readBoolean()
          updateChat(channelId) { it.copy(isPeerTyping = typing) }
          typingClearJobs.remove(channelId)?.cancel()
          if (typing) {
            typingClearJobs[channelId] = scope.launch {
              delay(4_500L)
              updateChat(channelId) { it.copy(isPeerTyping = false) }
            }
          }
        }
      }

      FRAME_DISAPPEARING -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val secs = inp.readInt().coerceAtLeast(0)
          updateChat(channelId, persist = true) { it.copy(disappearingSeconds = secs) }
        }
      }

      FRAME_CHUNK -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val transferId = readString(inp).take(128)
          val kind = inp.readByte()
          val msgId = readString(inp).take(128)
          val fileName = readString(inp).take(160)
          val mimeType = readString(inp).take(128)
          val chunkIdx = inp.readInt()
          val totalChunks = inp.readInt()
          val slice = readBytes(inp)
          val caption = if (inp.available() >= 4) readString(inp) else ""
          val durationMs = if (inp.available() >= 4) inp.readInt().coerceAtLeast(0) else 0
          val ttl = if (inp.available() >= 4) inp.readInt().coerceAtLeast(0) else 0

          if (transferId.isBlank() || msgId.isBlank()) return
          if (totalChunks !in 1..MAX_INCOMING_CHUNKS_COUNT || chunkIdx !in 0 until totalChunks) return
          if (slice.size > MAX_INCOMING_CHUNK_SLICE_BYTES) return

          val maxAllowedBytes = if (kind == CHUNK_AVATAR) MAX_AVATAR_BYTES.toLong() else MAX_ATTACHMENT_BYTES
          val scopedKey = "$channelId|$transferId"

          if (!incomingChunks.containsKey(scopedKey)) {
            pruneStaleIncomingChunks()
            if (incomingChunks.size >= MAX_CONCURRENT_CHUNK_TRANSFERS) {
              val oldestKey = incomingChunks.entries.minByOrNull { it.value.lastUpdatedMs }?.key
              if (oldestKey != null) incomingChunks.remove(oldestKey)
            }
          }

          val buf = incomingChunks.computeIfAbsent(scopedKey) {
            ChunkBuffer(totalChunks, kind, msgId, fileName, mimeType, caption, durationMs, ttl, maxAllowedBytes)
          }

          val assembledBytes: ByteArray? = synchronized(buf) {
            if (buf.totalChunks != totalChunks || buf.kind != kind) return
            buf.lastUpdatedMs = System.currentTimeMillis()
            if (buf.parts[chunkIdx] == null) {
              if (buf.receivedBytes + slice.size > buf.maxTotalBytes) {
                incomingChunks.remove(scopedKey, buf)
                return
              }
              buf.parts[chunkIdx] = slice
              buf.receivedCount++
              buf.receivedBytes += slice.size
            }
            if (buf.receivedCount >= buf.totalChunks) {
              incomingChunks.remove(scopedKey, buf)
              val baos = ByteArrayOutputStream(buf.receivedBytes.toInt().coerceAtLeast(0))
              for (part in buf.parts) {
                if (part != null) baos.write(part)
              }
              baos.toByteArray()
            } else {
              null
            }
          }

          if (assembledBytes != null) {
            if (buf.kind == CHUNK_AVATAR) {
              if (assembledBytes.size <= MAX_AVATAR_BYTES) {
                val avatarStr = assembledBytes.toString(Charsets.UTF_8)
                updateChat(channelId, persist = true) { it.copy(peerAvatar = avatarStr) }
              }
            } else {
              // Sanitize BOTH msgId and fileName + verify canonicalPath stays inside app storage
              val safeMsgId = buf.msgId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
                .ifBlank { UUID.randomUUID().toString() }
              val safeName = buf.fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
                .ifBlank { "file.bin" }
              val outFile = File(getAppFilePath("air_${safeMsgId}_$safeName"))
              if (!isInsideAppDir(outFile)) return
              runCatching { outFile.writeBytes(assembledBytes) }.onFailure { return }

              val msg = AirMessageItem(
                id = buf.msgId,
                text = buf.caption,
                isOutgoing = false,
                attachmentName = buf.fileName,
                attachmentMime = buf.mimeType,
                attachmentPath = outFile.absolutePath,
                attachmentKind = buf.kind,
                attachmentDurationMs = buf.durationMs,
                ttlSeconds = buf.ttlSeconds
              )
              val isOpen = openChatId == channelId
              updateChat(channelId, persist = true) { cur ->
                if (cur.messages.any { it.id == buf.msgId }) return@updateChat cur
                cur.copy(
                  isConnected = true,
                  isPeerTyping = false,
                  peerAddr = remoteLabel,
                  statusLabel = statusStr,
                  unreadCount = cur.unreadCount + (if (isOpen) 0 else 1),
                  updatedAtMs = msg.timestampMs,
                  messages = cur.messages + msg
                )
              }
              sendReceipt(channelId, if (isOpen) RECEIPT_READ else RECEIPT_DELIVERED, listOf(buf.msgId))
            }
          }
        }
      }
    }
  }

  private fun pruneExpiredMessages() {
    val now = System.currentTimeMillis()
    var changed = false
    var snapshot: List<AirMessageChat>? = null
    val expiredPaths = mutableListOf<String?>()

    _state.update { cur ->
      val updated = cur.chats.map { c ->
        val kept = ArrayList<AirMessageItem>(c.messages.size)
        for (m in c.messages) {
          val effTtl = when {
            m.ttlSeconds > 0 && c.disappearingSeconds > 0 -> minOf(m.ttlSeconds, c.disappearingSeconds)
            m.ttlSeconds > 0 -> m.ttlSeconds
            else -> c.disappearingSeconds
          }
          if (effTtl > 0 && m.timestampMs < now - effTtl * 1000L) {
            changed = true
            expiredPaths.add(m.attachmentPath)
          } else {
            kept.add(m)
          }
        }
        if (kept.size != c.messages.size) c.copy(messages = kept) else c
      }
      snapshot = updated
      if (changed) cur.copy(chats = updated) else cur
    }
    if (changed) {
      expiredPaths.forEach { deleteAttachmentIfSafe(it) }
      snapshot?.let { saveChats(it) }
    }
  }

  private fun updateChat(
    chatId: String,
    persist: Boolean = false,
    transform: (AirMessageChat) -> AirMessageChat
  ) {
    var snapshot: List<AirMessageChat>? = null
    _state.update { cur ->
      val updated = cur.chats.map { if (it.id == chatId) transform(it) else it }
      snapshot = updated
      cur.copy(chats = updated)
    }
    if (persist) {
      snapshot?.let { list -> scope.launch { saveChats(list) } }
    }
  }

  private inline fun encodeFrame(type: Byte, block: (DataOutputStream) -> Unit): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.writeByte(type.toInt())
      block(out)
    }
    return baos.toByteArray()
  }

  private fun readEncryptedBinaryBlob(file: File, purpose: String): Pair<ByteArray, Boolean>? {
    if (!file.exists() || file.length() == 0L) return null
    val decryptedJson = AirMailLocalStateCrypto.readStateText(file, purpose)
    if (!decryptedJson.isNullOrBlank()) {
      val env = runCatching {
        storageJson.decodeFromString(EncryptedBinaryEnvelope.serializer(), decryptedJson)
      }.getOrNull()
      if (env != null) {
        val raw = runCatching { Base64.getDecoder().decode(env.b) }.getOrNull()
        if (raw != null && raw.isNotEmpty()) return raw to false
      }
    }
    // Seamless migration from legacy plaintext binary file
    val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
    if (raw.isEmpty() || AirMailLocalStateCrypto.isEncryptedContainer(raw)) return null
    return raw to true
  }

  private fun writeEncryptedBinaryBlob(file: File, purpose: String, plainBinary: ByteArray) {
    val encoded = Base64.getEncoder().encodeToString(plainBinary)
    val payloadJson = storageJson.encodeToString(EncryptedBinaryEnvelope(b = encoded))
    AirMailLocalStateCrypto.writeStateText(file, purpose, payloadJson)
  }

  private fun loadOrCreateIdentity(): FlexPqeCrypto.NodeIdentity {
    val loadedPair = readEncryptedBinaryBlob(identityFile, purpose = "airmsg_identity_v2.bin")
    if (loadedPair != null) {
      val (raw, needsMigration) = loadedPair
      val existing = runCatching {
        DataInputStream(ByteArrayInputStream(raw)).use { inp ->
          if (inp.readByte().toInt() != 2) return@use null
          FlexPqeCrypto.NodeIdentity(
            x25519Pub = readBytes(inp),
            x25519Priv = readBytes(inp),
            ed25519Pub = readBytes(inp),
            ed25519Priv = readBytes(inp)
          )
        }
      }.getOrNull()
      if (existing != null) {
        if (needsMigration) {
          runCatching { writeEncryptedBinaryBlob(identityFile, "airmsg_identity_v2.bin", raw) }
        }
        FlexMemory.zeroize(raw)
        return existing
      }
      FlexMemory.zeroize(raw)
    }

    val fresh = FlexPqeCrypto.generateIdentity()
    runCatching {
      val baos = ByteArrayOutputStream()
      DataOutputStream(baos).use { out ->
        out.writeByte(2)
        writeBytes(out, fresh.x25519Pub)
        writeBytes(out, fresh.x25519Priv)
        writeBytes(out, fresh.ed25519Pub)
        writeBytes(out, fresh.ed25519Priv)
      }
      val bytes = baos.toByteArray()
      try {
        writeEncryptedBinaryBlob(identityFile, "airmsg_identity_v2.bin", bytes)
      } finally {
        FlexMemory.zeroize(bytes)
      }
    }
    return fresh
  }

  private fun loadChats(): List<AirMessageChat> = runCatching {
    val loadedPair = readEncryptedBinaryBlob(chatsFile, purpose = "airmsg_chats_v2.bin")
      ?: return@runCatching emptyList()
    val (raw, needsMigration) = loadedPair
    try {
      val parsed = DataInputStream(ByteArrayInputStream(raw)).use { inp ->
        val version = inp.readByte().toInt()
        if (version !in 2..6) return@use emptyList()
        val count = inp.readInt().coerceIn(0, 500)
        val result = ArrayList<AirMessageChat>(count)
        repeat(count) {
          val id = readString(inp)
          val displayName = readString(inp)
          val isHost = inp.readBoolean()
          val inviteUri = readString(inp)
          val dhtSecret = readBytes(inp)
          val peerEd = readBytes(inp)
          val peerX = readBytes(inp)
          val peerAddr = readString(inp).ifEmpty { null }
          val updatedAtMs = inp.readLong()
          val peerFullName = if (version >= 3) readString(inp) else ""
          val peerAvatar = if (version >= 3) readString(inp).ifEmpty { null } else null
          val disappearingSeconds = if (version >= 3) inp.readInt().coerceAtLeast(0) else 0
          val isVerified = if (version >= 5) inp.readBoolean() else false
          val isMuted = if (version >= 5) inp.readBoolean() else false
          val keyChangedWarning = if (version >= 6) inp.readBoolean() else false

          val msgCount = inp.readInt().coerceIn(0, 5000)
          val messages = ArrayList<AirMessageItem>(msgCount)
          repeat(msgCount) {
            val mId = readString(inp)
            val mText = readString(inp)
            val mOut = inp.readBoolean()
            val mTs = inp.readLong()
            val mStatus = AirDeliveryStatus.entries.getOrElse(inp.readByte().toInt()) { AirDeliveryStatus.DELIVERED }
            if (version >= 3) {
              val replyId = readString(inp).ifEmpty { null }
              val replyText = readString(inp).ifEmpty { null }
              val replySender = readString(inp).ifEmpty { null }
              val editedAt = inp.readLong().takeIf { it > 0L }
              val isDeleted = inp.readBoolean()
              val myReactCount = inp.readInt().coerceIn(0, 32)
              val myReacts = LinkedHashSet<String>(myReactCount)
              repeat(myReactCount) { myReacts.add(readString(inp)) }
              val peerReactCount = inp.readInt().coerceIn(0, 32)
              val peerReacts = LinkedHashSet<String>(peerReactCount)
              repeat(peerReactCount) { peerReacts.add(readString(inp)) }
              val attName = readString(inp).ifEmpty { null }
              val attMime = readString(inp).ifEmpty { null }
              val attPath = readString(inp).ifEmpty { null }
              val attKind = inp.readByte()
              val attDur = if (version >= 4) inp.readInt().coerceAtLeast(0) else 0
              val ttlSec = if (version >= 4) inp.readInt().coerceAtLeast(0) else 0
              messages.add(
                AirMessageItem(
                  id = mId,
                  text = mText,
                  isOutgoing = mOut,
                  timestampMs = mTs,
                  status = mStatus,
                  replyToId = replyId,
                  replyToText = replyText,
                  replyToSender = replySender,
                  editedAtMs = editedAt,
                  isDeleted = isDeleted,
                  myReactions = myReacts,
                  peerReactions = peerReacts,
                  attachmentName = attName,
                  attachmentMime = attMime,
                  attachmentPath = attPath,
                  attachmentKind = attKind,
                  attachmentDurationMs = attDur,
                  ttlSeconds = ttlSec
                )
              )
            } else {
              messages.add(
                AirMessageItem(
                  id = mId,
                  text = mText,
                  isOutgoing = mOut,
                  timestampMs = mTs,
                  status = mStatus
                )
              )
            }
          }
          result.add(
            AirMessageChat(
              id = id,
              displayName = displayName,
              isHost = isHost,
              inviteUri = inviteUri,
              dhtSecret = dhtSecret,
              peerEd25519Pub = peerEd,
              peerX25519Pub = peerX,
              peerAddr = peerAddr,
              statusLabel = if (isHost) "Waiting for peer on Onion v3..." else "Reconnecting via Tor Onion v3...",
              updatedAtMs = updatedAtMs,
              messages = messages,
              peerFullName = peerFullName,
              peerAvatar = peerAvatar,
              disappearingSeconds = disappearingSeconds,
              isVerified = isVerified,
              isMuted = isMuted,
              keyChangedWarning = keyChangedWarning
            )
          )
        }
        result
      }
      if (needsMigration) {
        runCatching { writeEncryptedBinaryBlob(chatsFile, "airmsg_chats_v2.bin", raw) }
      }
      parsed
    } finally {
      FlexMemory.zeroize(raw)
    }
  }.getOrDefault(emptyList())

  @Synchronized
  private fun saveChats(chats: List<AirMessageChat>) {
    runCatching {
      val baos = ByteArrayOutputStream()
      DataOutputStream(baos).use { out ->
        out.writeByte(6)
        out.writeInt(chats.size)
        for (c in chats) {
          writeString(out, c.id)
          writeString(out, c.displayName)
          out.writeBoolean(c.isHost)
          writeString(out, c.inviteUri)
          writeBytes(out, c.dhtSecret)
          writeBytes(out, c.peerEd25519Pub)
          writeBytes(out, c.peerX25519Pub)
          writeString(out, c.peerAddr.orEmpty())
          out.writeLong(c.updatedAtMs)
          writeString(out, c.peerFullName)
          val safeAvatar = c.peerAvatar?.takeIf { it.length <= MAX_AVATAR_BYTES }.orEmpty()
          writeString(out, safeAvatar)
          out.writeInt(c.disappearingSeconds)
          out.writeBoolean(c.isVerified)
          out.writeBoolean(c.isMuted)
          out.writeBoolean(c.keyChangedWarning)

          val recentMsgs = c.messages.takeLast(500)
          out.writeInt(recentMsgs.size)
          for (m in recentMsgs) {
            writeString(out, m.id)
            writeString(out, m.text)
            out.writeBoolean(m.isOutgoing)
            out.writeLong(m.timestampMs)
            out.writeByte(m.status.ordinal)
            writeString(out, m.replyToId.orEmpty())
            writeString(out, m.replyToText.orEmpty())
            writeString(out, m.replyToSender.orEmpty())
            out.writeLong(m.editedAtMs ?: 0L)
            out.writeBoolean(m.isDeleted)
            out.writeInt(m.myReactions.size)
            for (r in m.myReactions) writeString(out, r)
            out.writeInt(m.peerReactions.size)
            for (r in m.peerReactions) writeString(out, r)
            writeString(out, m.attachmentName.orEmpty())
            writeString(out, m.attachmentMime.orEmpty())
            writeString(out, m.attachmentPath.orEmpty())
            out.writeByte(m.attachmentKind.toInt())
            out.writeInt(m.attachmentDurationMs)
            out.writeInt(m.ttlSeconds)
          }
        }
      }
      val rawBytes = baos.toByteArray()
      try {
        writeEncryptedBinaryBlob(chatsFile, "airmsg_chats_v2.bin", rawBytes)
      } finally {
        FlexMemory.zeroize(rawBytes)
      }
    }
  }

  private fun loadTorPorts(): Pair<Int, Int> = runCatching {
    val f = torPortsFile
    if (!f.exists()) return@runCatching 0 to 0
    val parts = f.readText().trim().split(":")
    val s = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val c = parts.getOrNull(1)?.toIntOrNull() ?: 0
    s to c
  }.getOrDefault(0 to 0)

  private fun writeBytes(out: DataOutputStream, bytes: ByteArray) {
    out.writeInt(bytes.size)
    out.write(bytes)
  }

  private fun readBytes(inp: DataInputStream): ByteArray {
    val len = inp.readInt()
    require(len in 0..1_048_576) { "Invalid binary length: $len" }
    return ByteArray(len).also { inp.readFully(it) }
  }

  private fun writeString(out: DataOutputStream, text: String) {
    writeBytes(out, text.toByteArray(Charsets.UTF_8))
  }

  private fun readString(inp: DataInputStream): String =
    readBytes(inp).toString(Charsets.UTF_8)
}
