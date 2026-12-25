package chat.simplex.p2p

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.*
import java.net.InetSocketAddress
import java.util.UUID

enum class AirDeliveryStatus {
  SENDING,
  DELIVERED,
  FAILED
}

data class AirMessageItem(
  val id: String = UUID.randomUUID().toString(),
  val text: String,
  val isOutgoing: Boolean,
  val timestampMs: Long = System.currentTimeMillis(),
  val status: AirDeliveryStatus = AirDeliveryStatus.DELIVERED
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
  val messages: List<AirMessageItem> = emptyList()
)

data class AirMessageState(
  val isNodeRunning: Boolean = false,
  val localPort: Int = 0,
  val externalAddr: String? = null,
  val chats: List<AirMessageChat> = emptyList()
)

object AirMessageManager {
  private const val FRAME_TEXT: Byte = 0x01
  private const val FRAME_RENAME: Byte = 0x02

  private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

  private fun resolveBaseDir(): File =
    File(getAppFilePath("flex_settings_dir"), "air_message").apply { mkdirs() }

  private val identityFile get() = File(resolveBaseDir(), "identity_v2.bin")
  private val chatsFile get() = File(resolveBaseDir(), "chats_v2.bin")
  private val dhtNodesFile get() = File(resolveBaseDir(), "dht_nodes.bin")

  private val _state = MutableStateFlow(AirMessageState())
  val state: StateFlow<AirMessageState> = _state.asStateFlow()

  @Volatile private var loaded = false
  @Volatile private var identity: FlexPqeCrypto.NodeIdentity? = null
  @Volatile private var transport: FlexUdpTransport? = null
  @Volatile private var openChatId: String? = null
  private var backgroundJob: Job? = null

  private val initDeferred = CompletableDeferred<Unit>()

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
          identity = id
          _state.update { cur ->
            val existingIds = cur.chats.map { it.id }.toSet()
            cur.copy(chats = cur.chats + savedChats.filterNot { it.id in existingIds })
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

  suspend fun createOneTimeInvite(contactName: String = ""): AirMessageChat = withContext(Dispatchers.IO) {
    awaitLoaded()
    val id = identity ?: loadOrCreateIdentity().also { identity = it }
    val secret = FlexPqeCrypto.generateOneTimeSecret()
    val inviteUri = id.exportOneTimeInvite(secret)
    val index = _state.value.chats.size + 1
    val cleanName = contactName.trim().ifEmpty { "Air Peer #$index" }

    val chat = AirMessageChat(
      displayName = cleanName,
      isHost = true,
      inviteUri = inviteUri,
      dhtSecret = secret,
      statusLabel = "Publishing Air Message beacon..."
    )

    val updated = listOf(chat) + _state.value.chats
    _state.update { it.copy(chats = updated) }
    saveChats(updated)

    val node = runCatching { startNodeInternal(id, updated) }.getOrNull()
    if (node != null) {
      runCatching { node.registerHostChannel(chat.id, secret) }

      scope.launch {
        runCatching {
          val ext = runCatching {
            node.dht.publishBeacon(id.ed25519Pub, id.ed25519Priv, secret)
          }.getOrNull()
          runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
          val extStr = ext?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
          _state.update { cur ->
            cur.copy(
              externalAddr = extStr ?: cur.externalAddr,
              chats = cur.chats.map { c ->
                if (c.id == chat.id && !c.isConnected) {
                  c.copy(
                    statusLabel = if (extStr != null) "Waiting for peer ($extStr)"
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
            statusLabel = "Connecting via Air Message..."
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
          updateChat(chatId) { it.copy(isConnecting = true, statusLabel = "Refreshing Air Message beacon...") }
          val ext = runCatching {
            node.dht.publishBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret)
          }.getOrNull()
          runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
          val rvAddr = runCatching { node.dht.pollRendezvous(chat.dhtSecret) }.getOrNull()
          if (rvAddr != null) {
            repeat(3) {
              node.punch(rvAddr)
              delay(120L)
            }
          }
          val extStr = ext?.let { "${it.address?.hostAddress ?: it.hostString}:${it.port}" }
          updateChat(chatId) {
            if (it.isConnected) it
            else it.copy(
              isConnecting = false,
              statusLabel = if (extStr != null) "Waiting for peer ($extStr)"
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

  fun sendMessage(chatId: String, text: String) {
    val clean = text.trim()
    val node = transport ?: return
    if (clean.isEmpty()) return

    val msg = AirMessageItem(
      text = clean,
      isOutgoing = true,
      status = AirDeliveryStatus.SENDING
    )
    updateChat(chatId, persist = true) {
      it.copy(
        messages = it.messages + msg,
        updatedAtMs = msg.timestampMs
      )
    }

    scope.launch {
      val payload = byteArrayOf(FRAME_TEXT) + clean.toByteArray(Charsets.UTF_8)
      val ok = runCatching { node.sendReliableMessage(chatId, payload) }.getOrDefault(false)
      val finalStatus = if (ok) AirDeliveryStatus.DELIVERED else AirDeliveryStatus.FAILED
      updateChat(chatId, persist = true) { cur ->
        cur.copy(
          messages = cur.messages.map { m -> if (m.id == msg.id) m.copy(status = finalStatus) else m }
        )
      }
    }
  }

  fun renameChat(chatId: String, newName: String) {
    val clean = newName.trim()
    if (clean.isEmpty()) return
    updateChat(chatId, persist = true) { it.copy(displayName = clean) }
  }

  fun deleteChat(chatId: String) {
    transport?.unregisterHostChannel(chatId)
    val updated = _state.value.chats.filterNot { it.id == chatId }
    _state.update { it.copy(chats = updated) }
    scope.launch { saveChats(updated) }
  }

  fun setOpenChat(chatId: String?) {
    openChatId = chatId
    if (chatId != null) {
      updateChat(chatId) { it.copy(unreadCount = 0) }
    }
  }

  private suspend fun connectClientChannel(
    node: FlexUdpTransport,
    chat: AirMessageChat,
    peer: FlexPqeCrypto.AirInvite,
    directHostPort: String
  ) {
    updateChat(chat.id) {
      it.copy(
        isConnecting = true,
        statusLabel = if (directHostPort.isNotBlank()) "Connecting to $directHostPort..."
        else "Resolving Air Message beacon in DHT..."
      )
    }

    runCatching {
      val targetAddr = if (directHostPort.isNotBlank()) {
        val parts = directHostPort.trim().split(":")
        require(parts.size == 2) { "Expected host:port" }
        InetSocketAddress(parts[0].trim(), parts[1].trim().toInt())
      } else {
        val rvDeferred = scope.async { runCatching { node.dht.publishRendezvous(peer.dhtSecret) }.getOrNull() }
        val resolved = node.dht.resolvePeerBeacon(peer.ed25519Pub, peer.dhtSecret)
          ?: error("Peer beacon not found in DHT")
        rvDeferred.await()
        runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
        resolved
      }

      val addrStr = "${targetAddr.address?.hostAddress ?: targetAddr.hostString}:${targetAddr.port}"
      updateChat(chat.id) {
        it.copy(statusLabel = "Running ML-KEM-768 handshake ($addrStr)...")
      }
      node.connect(chat.id, peer, targetAddr)
      addrStr
    }.onSuccess { addrStr ->
      updateChat(chat.id, persist = true) {
        it.copy(
          isConnecting = false,
          isConnected = true,
          peerAddr = addrStr,
          statusLabel = "PQE encrypted ($addrStr)"
        )
      }
    }.onFailure { err ->
      updateChat(chat.id) {
        it.copy(
          isConnecting = false,
          isConnected = false,
          statusLabel = "Offline: ${err.message ?: "handshake failed"}"
        )
      }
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
      onPeerConnected = { channelId, from, _ ->
        val addrStr = "${from.address?.hostAddress ?: from.hostString}:${from.port}"
        updateChat(channelId, persist = true) {
          it.copy(
            isConnected = true,
            isConnecting = false,
            peerAddr = addrStr,
            statusLabel = "PQE encrypted ($addrStr)"
          )
        }
      },
      onMessageReceived = { channelId, from, raw ->
        if (raw.isEmpty()) return@FlexUdpTransport
        val addrStr = "${from.address?.hostAddress ?: from.hostString}:${from.port}"
        when (raw[0]) {
          FRAME_TEXT -> {
            val text = raw.copyOfRange(1, raw.size).toString(Charsets.UTF_8)
            val msg = AirMessageItem(text = text, isOutgoing = false)
            val addUnread = if (openChatId == channelId) 0 else 1
            updateChat(channelId, persist = true) {
              it.copy(
                isConnected = true,
                peerAddr = addrStr,
                statusLabel = "PQE encrypted ($addrStr)",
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
        }
      }
    )

    runCatching { loadDhtNodes()?.let { node.dht.importKnownNodes(it) } }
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
      while (isActive) {
        runCatching {
          val hostChats = _state.value.chats.filter { it.isHost }
          if (tick % 40 == 0 && hostChats.isNotEmpty()) {
            var latestExt: String? = null
            for (chat in hostChats) {
              val ext = runCatching {
                node.dht.publishBeacon(id.ed25519Pub, id.ed25519Priv, chat.dhtSecret)
              }.getOrNull()
              if (ext != null) latestExt = "${ext.address?.hostAddress ?: ext.hostString}:${ext.port}"
            }
            runCatching { saveDhtNodes(node.dht.exportKnownNodes()) }
            if (latestExt != null) {
              _state.update { cur ->
                cur.copy(
                  externalAddr = latestExt,
                  chats = cur.chats.map { c ->
                    if (c.isHost && !c.isConnected) c.copy(statusLabel = "Waiting for peer ($latestExt)")
                    else c
                  }
                )
              }
            }
          }

          for (chat in hostChats) {
            if (!node.hasActiveSession(chat.id)) {
              val peerAddr = runCatching { node.dht.pollRendezvous(chat.dhtSecret) }.getOrNull()
              if (peerAddr != null) {
                repeat(3) {
                  node.punch(peerAddr)
                  delay(120L)
                }
              }
            }
          }
        }

        tick++
        delay(15_000L)
      }
    }

    return node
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
      if (inp.readByte().toInt() != 2) return@use emptyList()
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
        val msgCount = inp.readInt().coerceIn(0, 5000)
        val messages = ArrayList<AirMessageItem>(msgCount)
        repeat(msgCount) {
          messages.add(
            AirMessageItem(
              id = readString(inp),
              text = readString(inp),
              isOutgoing = inp.readBoolean(),
              timestampMs = inp.readLong(),
              status = AirDeliveryStatus.entries.getOrElse(inp.readByte().toInt()) { AirDeliveryStatus.DELIVERED }
            )
          )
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
            messages = messages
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
        out.writeByte(2)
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
          val recentMsgs = c.messages.takeLast(500)
          out.writeInt(recentMsgs.size)
          for (m in recentMsgs) {
            writeString(out, m.id)
            writeString(out, m.text)
            out.writeBoolean(m.isOutgoing)
            out.writeLong(m.timestampMs)
            out.writeByte(m.status.ordinal)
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
