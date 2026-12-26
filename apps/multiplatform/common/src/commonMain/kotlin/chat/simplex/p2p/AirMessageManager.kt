package chat.simplex.p2p

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.net.InetSocketAddress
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
  val externalAddr: String? = null,
  val natType: AirNatType = AirNatType.UNKNOWN,
  val mappedPortInfo: String? = null,
  val selectedRegion: AirCountryRegion = AirCountryRegion.AUTO,
  val customRelays: List<String> = emptyList(),
  val chats: List<AirMessageChat> = emptyList()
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
  private const val CHUNK_SIZE_BYTES = 8 * 1024

  private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

  private fun resolveBaseDir(): File =
    File(getAppFilePath("flex_settings_dir"), "air_message").apply { mkdirs() }

  private val identityFile get() = File(resolveBaseDir(), "identity_v2.bin")
  private val chatsFile get() = File(resolveBaseDir(), "chats_v2.bin")
  private val dhtNodesFile get() = File(resolveBaseDir(), "dht_nodes.bin")
  private val regionFile get() = File(resolveBaseDir(), "region.txt")
  private val relaysFile get() = File(resolveBaseDir(), "relays.txt")

  private val _state = MutableStateFlow(AirMessageState())
  val state: StateFlow<AirMessageState> = _state.asStateFlow()

  @Volatile private var loaded = false
  @Volatile private var identity: FlexPqeCrypto.NodeIdentity? = null
  @Volatile private var transport: FlexUdpTransport? = null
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
    val ttlSeconds: Int
  ) {
    val parts = arrayOfNulls<ByteArray>(totalChunks)
    var receivedCount = 0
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
          val savedRegion = runCatching {
            if (regionFile.exists()) AirCountryRegion.fromCode(regionFile.readText())
            else AirCountryRegion.AUTO
          }.getOrDefault(AirCountryRegion.AUTO)
          val savedRelays = runCatching {
            if (relaysFile.exists()) relaysFile.readLines().map { it.trim() }.filter { it.contains(":") }
            else emptyList()
          }.getOrDefault(emptyList())

          identity = id
          _state.update { cur ->
            val existingIds = cur.chats.map { it.id }.toSet()
            cur.copy(
              selectedRegion = savedRegion,
              customRelays = savedRelays,
              chats = cur.chats + savedChats.filterNot { it.id in existingIds }
            )
          }

          if (savedChats.isNotEmpty()) {
            runCatching { startNodeInternal(id, savedChats) }
          }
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
      val secret = FlexPqeCrypto.generateOneTimeSecret()
      val inviteUri = id.exportOneTimeInvite(secret)

      if (replaceChatId != null) {
        val old = _state.value.chats.firstOrNull { it.id == replaceChatId }
        if (old != null && old.isHost && !old.isConnected && old.messages.isEmpty()) {
          transport?.unregisterHostChannel(replaceChatId)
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
        statusLabel = "Publishing AirMessage beacon..."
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

      val node = runCatching { startNodeInternal(id, updatedSnapshot) }.getOrNull()
      if (node != null) {
        runCatching { node.registerHostChannel(chat.id, secret) }

        scope.launch {
          runCatching {
            val (endpoints, delta) = node.collectSelfEndpoints(tryRouterPortMap = true)
            val ok = runCatching {
              node.dht.publishMultiEndpointBeacon(id.ed25519Pub, id.ed25519Priv, secret, endpoints, delta)
            }.getOrDefault(false)
            runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
            val wanEp = endpoints.firstOrNull { it.kind == EndpointKind.WAN_DIRECT }
            val extStr = wanEp?.addr?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
            val mapLabel = node.lastMappedPort?.let { "${it.protocol} :${it.externalAddr.port}" }
            _state.update { cur ->
              cur.copy(
                externalAddr = extStr ?: cur.externalAddr,
                natType = node.lastStunProbe?.natType ?: cur.natType,
                mappedPortInfo = mapLabel ?: cur.mappedPortInfo,
                chats = cur.chats.map { c ->
                  if (c.id == chat.id && !c.isConnected) {
                    c.copy(
                      statusLabel = if (ok && extStr != null) "Hosting (${endpoints.size} paths • $extStr)"
                      else "Listening on UDP :${node.localPort}"
                    )
                  } else c
                }
              )
            }
          }
        }
      } else {
        updateChat(chat.id) { it.copy(statusLabel = "UDP transport unavailable") }
      }

      chat
    }
  }

  fun connectFromInviteUri(
    inviteUri: String,
    directHostPort: String = "",
    onChatReady: ((chatId: String) -> Unit)? = null
  ) {
    scope.launch {
      runCatching {
        awaitLoaded()
        val parsed = runCatching { FlexPqeCrypto.parseInvite(inviteUri) }.getOrNull() ?: return@launch
        val id = identity ?: loadOrCreateIdentity().also { identity = it }

        val existing = _state.value.chats.firstOrNull { it.dhtSecret.contentEquals(parsed.dhtSecret) }
        val chat = if (existing != null) {
          existing
        } else {
          val idx = _state.value.chats.size + 1
          val created = AirMessageChat(
            displayName = "Air Peer #$idx",
            isHost = false,
            inviteUri = inviteUri.trim(),
            dhtSecret = parsed.dhtSecret,
            peerEd25519Pub = parsed.ed25519Pub,
            peerX25519Pub = parsed.x25519Pub,
            isConnecting = true,
            statusLabel = "Connecting via AirMessage..."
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
          connectClientChannel(node, chat, parsed, directHostPort)
        } else {
          val th = activeTranscriptHashes[chat.id] ?: node.getSessionTranscriptHash(chat.id)
          if (th != null) sendIdentityProof(node, chat.id, th)
          sendLocalProfile(node, chat.id)
        }
      }
    }
  }

  fun reconnectChat(chatId: String, directHostPort: String = "") {
    scope.launch {
      runCatching {
        awaitLoaded()
        val chat = _state.value.chats.firstOrNull { it.id == chatId } ?: return@launch
        val id = identity ?: loadOrCreateIdentity().also { identity = it }
        val node = startNodeInternal(id, _state.value.chats)

        if (chat.isHost) {
          updateChat(chatId) { it.copy(isConnecting = true, statusLabel = "Refreshing AirMessage beacon...") }
          val (endpoints, delta) = node.collectSelfEndpoints(tryRouterPortMap = true)
          runCatching {
            node.dht.publishMultiEndpointBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret, endpoints, delta)
          }
          runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
          val rvInfo = runCatching { node.dht.pollRendezvousBeaconInfo(chat.dhtSecret) }
            .getOrDefault(Bep44DhtClient.BeaconInfo(emptyList(), 0))
          for (rvEp in rvInfo.endpoints) {
            node.punchBurst(rvEp, chat.dhtSecret, rvInfo.natPortDelta)
          }
          val wanEp = endpoints.firstOrNull { it.kind == EndpointKind.WAN_DIRECT }
          val extStr = wanEp?.addr?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
          val mapLabel = node.lastMappedPort?.let { "${it.protocol} :${it.externalAddr.port}" }
          _state.update { cur ->
            cur.copy(
              externalAddr = extStr ?: cur.externalAddr,
              natType = node.lastStunProbe?.natType ?: cur.natType,
              mappedPortInfo = mapLabel ?: cur.mappedPortInfo
            )
          }
          updateChat(chatId) {
            if (it.isConnected) it
            else it.copy(
              isConnecting = false,
              statusLabel = if (extStr != null) "Hosting (${endpoints.size} paths • $extStr)"
              else "Listening on UDP :${node.localPort}"
            )
          }
        } else {
          val parsed = runCatching { FlexPqeCrypto.parseInvite(chat.inviteUri) }.getOrNull() ?: return@launch
          connectClientChannel(node, chat, parsed, directHostPort)
        }
      }
    }
  }

  fun setRegion(region: AirCountryRegion) {
    _state.update { it.copy(selectedRegion = region) }
    scope.launch {
      runCatching { regionFile.writeText(region.code) }
      val node = transport ?: return@launch
      val id = identity ?: return@launch
      node.dht.clearRoutingCache()
      val (endpoints, delta) = node.collectSelfEndpoints(tryRouterPortMap = true)
      val wanEp = endpoints.firstOrNull { it.kind == EndpointKind.WAN_DIRECT }
      val extStr = wanEp?.addr?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
      _state.update {
        it.copy(
          externalAddr = extStr ?: it.externalAddr,
          natType = node.lastStunProbe?.natType ?: it.natType,
          mappedPortInfo = node.lastMappedPort?.let { m -> "${m.protocol} :${m.externalAddr.port}" } ?: it.mappedPortInfo
        )
      }
      for (chat in _state.value.chats) {
        if (chat.isHost) {
          runCatching {
            node.dht.publishMultiEndpointBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret, endpoints, delta)
          }
        } else if (!node.hasActiveSession(chat.id)) {
          reconnectNextAtMs[chat.id] = 0L
          reconnectAttempts[chat.id] = 0
        }
      }
    }
  }

  fun setCustomRelays(entries: List<String>) {
    val clean = entries.map { it.trim() }.filter { it.contains(":") }.distinct()
    _state.update { it.copy(customRelays = clean) }
    scope.launch {
      runCatching { relaysFile.writeText(clean.joinToString("\n")) }
      val node = transport ?: return@launch
      node.setRelayEndpoints(parseHostPortList(clean))
      val id = identity ?: return@launch
      val (endpoints, delta) = node.collectSelfEndpoints(tryRouterPortMap = true)
      for (chat in _state.value.chats) {
        if (chat.isHost) {
          runCatching {
            node.dht.publishMultiEndpointBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret, endpoints, delta)
          }
        }
      }
    }
  }

  private fun parseHostPortList(raw: List<String>): List<InetSocketAddress> =
    raw.mapNotNull { entry ->
      val idx = entry.lastIndexOf(':')
      if (idx <= 0) return@mapNotNull null
      val host = entry.substring(0, idx).trim().trim('[', ']')
      val port = entry.substring(idx + 1).trim().toIntOrNull() ?: return@mapNotNull null
      if (port !in 1..65535) return@mapNotNull null
      runCatching { InetSocketAddress(host, port) }.getOrNull()
    }

  fun syncLocalProfile(chatId: String) {
    val node = transport ?: return
    scope.launch { sendLocalProfile(node, chatId) }
  }

  fun syncLocalProfileToAll() {
    val node = transport ?: return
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
    val node = transport ?: return null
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
    val node = transport ?: return
    val msg = _state.value.chats.firstOrNull { it.id == chatId }
      ?.messages?.firstOrNull { it.id == msgId && it.isOutgoing } ?: return

    updateChat(chatId, persist = true) { cur ->
      cur.copy(messages = cur.messages.map { if (it.id == msgId) it.copy(status = AirDeliveryStatus.SENDING) else it })
    }

    scope.launch {
      val ok = if (msg.attachmentKind != 0.toByte() && !msg.attachmentPath.isNullOrEmpty()) {
        val bytes = runCatching { File(msg.attachmentPath).readBytes() }.getOrNull()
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
    val node = transport ?: return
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
    updateChat(chatId, persist = true) { cur ->
      val updatedMsgs = if (forEveryone) {
        cur.messages.map { m ->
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
      } else {
        cur.messages.filterNot { it.id == msgId }
      }
      cur.copy(messages = updatedMsgs)
    }

    if (forEveryone) {
      val node = transport ?: return
      scope.launch {
        val payload = encodeFrame(FRAME_DELETE) { out ->
          writeString(out, msgId)
        }
        runCatching { node.sendReliableMessage(chatId, payload) }
      }
    }
  }

  fun deleteMessages(chatId: String, msgIds: Set<String>, forEveryone: Boolean) {
    if (msgIds.isEmpty()) return
    updateChat(chatId, persist = true) { cur ->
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
    if (forEveryone) {
      val node = transport ?: return
      scope.launch {
        for (id in msgIds) {
          val payload = encodeFrame(FRAME_DELETE) { out -> writeString(out, id) }
          runCatching { node.sendReliableMessage(chatId, payload) }
        }
      }
    }
  }

  fun toggleReaction(chatId: String, msgId: String, emoji: String) {
    val node = transport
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
    val node = transport ?: return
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
    val node = transport ?: return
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
    val node = transport ?: return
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
    updateChat(chatId, persist = true) { it.copy(messages = emptyList(), unreadCount = 0) }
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
        ?: transport?.getSessionTranscriptHash(chat.id)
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
    val node = transport ?: return null
    if (bytes.isEmpty() || bytes.size > MAX_ATTACHMENT_BYTES) return null
    val msgId = UUID.randomUUID().toString()
    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "attachment" }
    val savedFile = File(getAppFilePath("air_${msgId}_$safeName"))
    runCatching { savedFile.writeBytes(bytes) }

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
    transport?.unregisterHostChannel(chatId)
    activeTranscriptHashes.remove(chatId)
    reconnectAttempts.remove(chatId)
    reconnectNextAtMs.remove(chatId)
    val updated = _state.value.chats.filterNot { it.id == chatId }
    _state.update { it.copy(chats = updated) }
    scope.launch { saveChats(updated) }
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
    val node = transport ?: return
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

  private suspend fun sendIdentityProof(node: FlexUdpTransport, chatId: String, transcriptHash: ByteArray) {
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

  private suspend fun sendLocalProfile(node: FlexUdpTransport, chatId: String) {
    val profile = currentLocalProfile()
    val payload = encodeFrame(FRAME_PROFILE) { out ->
      writeString(out, profile.displayName)
      writeString(out, profile.fullName)
      val img = profile.image.orEmpty()
      if (img.length <= 4096) writeString(out, img) else writeString(out, "")
    }
    runCatching { node.sendReliableMessage(chatId, payload) }

    val img = profile.image
    if (!img.isNullOrEmpty() && img.length > 4096 && img.length <= 256 * 1024) {
      val bytes = img.toByteArray(Charsets.UTF_8)
      sendChunkedBytes(node, chatId, CHUNK_AVATAR, "avatar", "avatar.txt", "text/plain", bytes)
    }
  }

  private suspend fun sendChunkedBytes(
    node: FlexUdpTransport,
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
    node: FlexUdpTransport,
    chat: AirMessageChat,
    peer: FlexPqeCrypto.AirInvite,
    directHostPort: String
  ) {
    if (!connectingChatIds.add(chat.id)) return
    try {
      updateChat(chat.id) {
        it.copy(
          isConnecting = true,
          statusLabel = if (directHostPort.isNotBlank()) "Connecting to $directHostPort..."
          else "Probing NAT & searching LAN / WAN (${_state.value.selectedRegion.code})..."
        )
      }

      runCatching {
        val candidates = ArrayList<ExternalEndpoint>()
        var peerNatDelta = 0

        if (directHostPort.isNotBlank()) {
          val idx = directHostPort.lastIndexOf(':')
          require(idx > 0) { "Expected host:port" }
          val host = directHostPort.substring(0, idx).trim().trim('[', ']')
          val port = directHostPort.substring(idx + 1).trim().toInt()
          candidates.add(ExternalEndpoint(InetSocketAddress(host, port), EndpointKind.WAN_DIRECT))
        } else {
          val lanDeferred = scope.async { node.discoverPeerOnLan(peer.dhtSecret, timeoutMs = 1300L) }
          val selfDeferred = scope.async { node.collectSelfEndpoints(tryRouterPortMap = false) }
          val dhtDeferred = scope.async {
            runCatching { node.dht.resolvePeerBeaconInfo(peer.ed25519Pub, peer.dhtSecret) }
              .getOrDefault(Bep44DhtClient.BeaconInfo(emptyList(), 0))
          }

          val lanHit = lanDeferred.await()
          if (lanHit != null) {
            val lanEp = ExternalEndpoint(lanHit, EndpointKind.LAN_DIRECT)
            val quickRes = runCatching { node.connectAny(chat.id, peer, listOf(lanEp), 0) }.getOrNull()
            if (quickRes != null) {
              dhtDeferred.cancel()
              selfDeferred.cancel()
              return@runCatching quickRes
            }
            candidates.add(lanEp)
          }

          val (selfEndpoints, selfDelta) = selfDeferred.await()
          node.lastStunProbe?.let { st ->
            val extStr = "${st.externalAddr.address?.hostAddress ?: st.externalAddr.hostString}:${st.externalAddr.port}"
            _state.update { it.copy(externalAddr = extStr, natType = st.natType) }
          }

          val rvJob = scope.launch {
            runCatching {
              node.dht.publishRendezvousEndpoints(peer.dhtSecret, selfEndpoints, selfDelta)
            }
          }

          val beaconInfo = dhtDeferred.await()
          peerNatDelta = beaconInfo.natPortDelta
          candidates.addAll(beaconInfo.endpoints)

          chat.peerAddr?.let { saved ->
            val idx = saved.lastIndexOf(':')
            if (idx > 0) {
              val h = saved.substring(0, idx).trim().trim('[', ']')
              val p = saved.substring(idx + 1).trim().toIntOrNull()
              if (p != null && p in 1..65535) {
                runCatching { InetSocketAddress(h, p) }.getOrNull()?.let { addr ->
                  candidates.add(ExternalEndpoint(addr, EndpointKind.WAN_DIRECT))
                }
              }
            }
          }

          rvJob.join()
          runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
          if (candidates.isEmpty()) error("Peer not found on LAN or DHT")
        }

        val firstAddr = candidates.first().addr
        val firstStr = "${firstAddr.address?.hostAddress ?: firstAddr.hostString}:${firstAddr.port}"
        updateChat(chat.id) {
          it.copy(statusLabel = "WAN ML-KEM-768 handshake (${candidates.size} paths • $firstStr)...")
        }
        node.connectAny(chat.id, peer, candidates, peerNatDelta)
      }.onSuccess { (connectedAddr, session) ->
        reconnectAttempts.remove(chat.id)
        reconnectNextAtMs.remove(chat.id)
        val addrStr = "${connectedAddr.address?.hostAddress ?: connectedAddr.hostString}:${connectedAddr.port}"
        val modeTag = if (node.isChannelRelayed(chat.id)) "PQE via AirRelay" else "PQE encrypted"
        activeTranscriptHashes[chat.id] = session.transcriptHash
        updateChat(chat.id, persist = true) {
          it.copy(
            isConnecting = false,
            isConnected = true,
            peerAddr = addrStr,
            statusLabel = "$modeTag ($addrStr)"
          )
        }
        sendIdentityProof(node, chat.id, session.transcriptHash)
        sendLocalProfile(node, chat.id)
      }.onFailure { err ->
        val attempts = (reconnectAttempts[chat.id] ?: 0) + 1
        reconnectAttempts[chat.id] = attempts
        val backoffMs = when {
          attempts <= 1 -> 4_000L
          attempts == 2 -> 8_000L
          attempts == 3 -> 15_000L
          else -> 25_000L
        }
        reconnectNextAtMs[chat.id] = System.currentTimeMillis() + backoffMs
        updateChat(chat.id) {
          it.copy(
            isConnecting = false,
            isConnected = false,
            statusLabel = "Reconnecting (${err.message ?: "offline"})..."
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
  ): FlexUdpTransport {
    transport?.let { existing ->
      chats.filter { it.isHost }.forEach { existing.registerHostChannel(it.id, it.dhtSecret) }
      return existing
    }

    val node = FlexUdpTransport(
      identity = id,
      regionProvider = { _state.value.selectedRegion },
      onPeerConnected = { channelId, from, session ->
        reconnectAttempts.remove(channelId)
        reconnectNextAtMs.remove(channelId)
        val addrStr = "${from.address?.hostAddress ?: from.hostString}:${from.port}"
        val modeTag = if (transport?.isChannelRelayed(channelId) == true) "PQE via AirRelay" else "PQE encrypted"
        activeTranscriptHashes[channelId] = session.transcriptHash
        updateChat(channelId, persist = true) {
          it.copy(
            isConnected = true,
            isConnecting = false,
            peerAddr = addrStr,
            statusLabel = "$modeTag ($addrStr)"
          )
        }
        scope.launch {
          val activeNode = transport ?: return@launch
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
            statusLabel = if (it.isHost) "Peer disconnected • Waiting for reconnect..."
            else "Disconnected ($reason) • Reconnecting..."
          )
        }
        if (chat != null && !chat.isHost) {
          reconnectAttempts[channelId] = 0
          reconnectNextAtMs[channelId] = System.currentTimeMillis() + 1_500L
        }
      },
      onMessageReceived = { channelId, from, raw ->
        if (raw.isEmpty()) return@FlexUdpTransport
        val addrStr = "${from.address?.hostAddress ?: from.hostString}:${from.port}"
        runCatching { handleIncomingFrame(channelId, addrStr, raw) }
      }
    )

    runCatching { loadDhtNodes()?.let { node.dht.importKnownNodes(it) } }
    node.setRelayEndpoints(parseHostPortList(_state.value.customRelays))
    chats.filter { it.isHost }.forEach { node.registerHostChannel(it.id, it.dhtSecret) }
    node.start()
    transport = node

    _state.update {
      it.copy(
        isNodeRunning = true,
        localPort = node.localPort
      )
    }

    backgroundJob?.cancel()
    backgroundJob = scope.launch {
      var tick = 0
      var lastPublishedExt: String? = null
      while (isActive) {
        runCatching {
          pruneExpiredMessages()

          val currentChats = _state.value.chats
          val hostChats = currentChats.filter { it.isHost }

          var ipChanged = false
          var freshEndpoints: List<ExternalEndpoint>? = null
          var freshDelta = 0
          if (tick % 6 == 0) {
            val (eps, delta) = node.collectSelfEndpoints(tryRouterPortMap = hostChats.isNotEmpty())
            freshEndpoints = eps
            freshDelta = delta
            val wanEp = eps.firstOrNull { it.kind == EndpointKind.WAN_DIRECT }
            val extStr = wanEp?.addr?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
            if (extStr != null && extStr != lastPublishedExt) {
              ipChanged = true
            }
            _state.update {
              it.copy(
                externalAddr = extStr ?: it.externalAddr,
                natType = node.lastStunProbe?.natType ?: it.natType,
                mappedPortInfo = node.lastMappedPort?.let { m -> "${m.protocol} :${m.externalAddr.port}" } ?: it.mappedPortInfo
              )
            }
          }

          if (hostChats.isNotEmpty() && (tick % 36 == 0 || ipChanged)) {
            val (eps, delta) = freshEndpoints?.let { it to freshDelta }
              ?: node.collectSelfEndpoints(tryRouterPortMap = true)
            var publishedAny = false
            for (chat in hostChats) {
              node.registerHostChannel(chat.id, chat.dhtSecret)
              val ok = runCatching {
                node.dht.publishMultiEndpointBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret, eps, delta)
              }.getOrDefault(false)
              if (ok) publishedAny = true
            }
            val wanEp = eps.firstOrNull { it.kind == EndpointKind.WAN_DIRECT }
            val latestExt = wanEp?.addr?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
            if (publishedAny && latestExt != null) {
              lastPublishedExt = latestExt
              runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
              _state.update { cur ->
                cur.copy(
                  externalAddr = latestExt,
                  chats = cur.chats.map { c ->
                    if (c.isHost && !c.isConnected) c.copy(statusLabel = "Hosting (${eps.size} paths • $latestExt)")
                    else c
                  }
                )
              }
            }
          }

          for (chat in hostChats) {
            if (!node.hasActiveSession(chat.id)) {
              val rvInfo = runCatching { node.dht.pollRendezvousBeaconInfo(chat.dhtSecret) }
                .getOrDefault(Bep44DhtClient.BeaconInfo(emptyList(), 0))
              for (rvEp in rvInfo.endpoints) {
                node.punchBurst(rvEp, chat.dhtSecret, rvInfo.natPortDelta)
              }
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

        tick++
        delay(5_000L)
      }
    }

    return node
  }

  private fun handleIncomingFrame(channelId: String, addrStr: String, raw: ByteArray) {
    val modeTag = if (transport?.isChannelRelayed(channelId) == true) "PQE via AirRelay" else "PQE encrypted"
    when (raw[0]) {
      FRAME_TEXT -> {
        val text = raw.copyOfRange(1, raw.size).toString(Charsets.UTF_8)
        val msg = AirMessageItem(text = text, isOutgoing = false)
        val addUnread = if (openChatId == channelId) 0 else 1
        updateChat(channelId, persist = true) {
          it.copy(
            isConnected = true,
            isPeerTyping = false,
            peerAddr = addrStr,
            statusLabel = "$modeTag ($addrStr)",
            unreadCount = it.unreadCount + addUnread,
            updatedAtMs = msg.timestampMs,
            messages = it.messages + msg
          )
        }
      }

      FRAME_RENAME -> {
        val name = raw.copyOfRange(1, raw.size).toString(Charsets.UTF_8).trim()
        if (name.isNotEmpty()) {
          updateChat(channelId, persist = true) { it.copy(displayName = name) }
        }
      }

      FRAME_IDENTITY_PROOF -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val remoteEd = readBytes(inp)
          val remoteX = readBytes(inp)
          val sig = readBytes(inp)
          val transcriptHash = activeTranscriptHashes[channelId]
            ?: transport?.getSessionTranscriptHash(channelId)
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
          val remoteName = readString(inp).trim()
          val remoteFullName = readString(inp).trim()
          val remoteAvatar = readString(inp).ifEmpty { null }
          updateChat(channelId, persist = true) { cur ->
            cur.copy(
              isConnected = true,
              peerAddr = addrStr,
              statusLabel = "$modeTag ($addrStr)",
              displayName = remoteName.ifEmpty { cur.displayName },
              peerFullName = remoteFullName,
              peerAvatar = remoteAvatar ?: cur.peerAvatar
            )
          }
        }
      }

      FRAME_MSG_V2 -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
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
              peerAddr = addrStr,
              statusLabel = "$modeTag ($addrStr)",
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
                if (m.id == msgId && !m.isDeleted) m.copy(text = newText, editedAtMs = editedAt) else m
              }
            )
          }
        }
      }

      FRAME_DELETE -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
          updateChat(channelId, persist = true) { cur ->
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
        }
      }

      FRAME_REACTION -> {
        DataInputStream(ByteArrayInputStream(raw, 1, raw.size - 1)).use { inp ->
          val msgId = readString(inp)
          val emoji = readString(inp)
          val added = inp.readBoolean()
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
          val transferId = readString(inp)
          val kind = inp.readByte()
          val msgId = readString(inp)
          val fileName = readString(inp)
          val mimeType = readString(inp)
          val chunkIdx = inp.readInt()
          val totalChunks = inp.readInt().coerceIn(1, 2048)
          val slice = readBytes(inp)
          val caption = if (inp.available() >= 4) readString(inp) else ""
          val durationMs = if (inp.available() >= 4) inp.readInt().coerceAtLeast(0) else 0
          val ttl = if (inp.available() >= 4) inp.readInt().coerceAtLeast(0) else 0

          val buf = incomingChunks.computeIfAbsent(transferId) {
            ChunkBuffer(totalChunks, kind, msgId, fileName, mimeType, caption, durationMs, ttl)
          }
          if (chunkIdx in 0 until buf.totalChunks && buf.parts[chunkIdx] == null) {
            buf.parts[chunkIdx] = slice
            buf.receivedCount++
          }
          if (buf.receivedCount >= buf.totalChunks) {
            incomingChunks.remove(transferId)
            val baos = ByteArrayOutputStream()
            for (part in buf.parts) {
              if (part != null) baos.write(part)
            }
            val fullBytes = baos.toByteArray()
            if (buf.kind == CHUNK_AVATAR) {
              val avatarStr = fullBytes.toString(Charsets.UTF_8)
              updateChat(channelId, persist = true) { it.copy(peerAvatar = avatarStr) }
            } else {
              val safeName = buf.fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file" }
              val outFile = File(getAppFilePath("air_${buf.msgId}_$safeName"))
              runCatching { outFile.writeBytes(fullBytes) }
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
                  peerAddr = addrStr,
                  statusLabel = "$modeTag ($addrStr)",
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
    _state.update { cur ->
      val updated = cur.chats.map { c ->
        val kept = c.messages.filter { m ->
          val effTtl = when {
            m.ttlSeconds > 0 && c.disappearingSeconds > 0 -> minOf(m.ttlSeconds, c.disappearingSeconds)
            m.ttlSeconds > 0 -> m.ttlSeconds
            else -> c.disappearingSeconds
          }
          effTtl <= 0 || m.timestampMs >= now - effTtl * 1000L
        }
        if (kept.size != c.messages.size) {
          changed = true
          c.copy(messages = kept)
        } else c
      }
      snapshot = updated
      if (changed) cur.copy(chats = updated) else cur
    }
    if (changed) {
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

  private fun loadOrCreateIdentity(): FlexPqeCrypto.NodeIdentity {
    val existing = runCatching {
      val f = identityFile
      if (!f.exists() || f.length() == 0L) return@runCatching null
      DataInputStream(BufferedInputStream(f.inputStream())).use { inp ->
        if (inp.readByte().toInt() != 2) return@use null
        FlexPqeCrypto.NodeIdentity(
          x25519Pub = readBytes(inp),
          x25519Priv = readBytes(inp),
          ed25519Pub = readBytes(inp),
          ed25519Priv = readBytes(inp)
        )
      }
    }.getOrNull()
    if (existing != null) return existing

    val fresh = FlexPqeCrypto.generateIdentity()
    runCatching {
      val tmp = File(resolveBaseDir(), "identity_v2.bin.tmp")
      DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
        out.writeByte(2)
        writeBytes(out, fresh.x25519Pub)
        writeBytes(out, fresh.x25519Priv)
        writeBytes(out, fresh.ed25519Pub)
        writeBytes(out, fresh.ed25519Priv)
      }
      if (identityFile.exists()) identityFile.delete()
      tmp.renameTo(identityFile)
    }
    return fresh
  }

  private fun loadChats(): List<AirMessageChat> = runCatching {
    val f = chatsFile
    if (!f.exists() || f.length() == 0L) return@runCatching emptyList()
    DataInputStream(BufferedInputStream(f.inputStream())).use { inp ->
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
            statusLabel = if (isHost) "Waiting for peer..." else "Tap reconnect to open PQE channel",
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
  }.getOrDefault(emptyList())

  @Synchronized
  private fun saveChats(chats: List<AirMessageChat>) {
    runCatching {
      val tmp = File(resolveBaseDir(), "chats_v2.bin.tmp")
      DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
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
          writeString(out, c.peerAvatar.orEmpty())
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
      if (chatsFile.exists()) chatsFile.delete()
      tmp.renameTo(chatsFile)
    }
  }

  private fun loadDhtNodes(): ByteArray? = runCatching {
    val f = dhtNodesFile
    if (f.exists() && f.length() > 0L) f.readBytes() else null
  }.getOrNull()

  private fun saveDhtNodes(raw: ByteArray) {
    if (raw.isEmpty()) return
    runCatching { dhtNodesFile.writeBytes(raw) }
  }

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
