package chat.simplex.p2p

import chat.simplex.common.platform.getAppFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID

enum class P2pDeliveryStatus {
  SENDING,
  DELIVERED,
  FAILED
}

data class FlexP2pMessage(
  val id: String = UUID.randomUUID().toString(),
  val text: String,
  val isOutgoing: Boolean,
  val timestampMs: Long = System.currentTimeMillis(),
  val status: P2pDeliveryStatus = P2pDeliveryStatus.DELIVERED
)

data class FlexP2pState(
  val isRunning: Boolean = false,
  val isConnecting: Boolean = false,
  val localPort: Int = 0,
  val externalAddr: String? = null,
  val inviteUri: String = "",
  val statusText: String = "Node stopped",
  val isPeerConnected: Boolean = false,
  val connectedPeerAddr: String? = null,
  val savedPeers: List<SavedP2pPeer> = emptyList(),
  val messages: List<FlexP2pMessage> = emptyList()
)

object FlexP2pManager {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val storage by lazy { FlexP2pStorage(File(getAppFilePath("flex_settings_dir"), "p2p")) }

  private val _state = MutableStateFlow(FlexP2pState())
  val state: StateFlow<FlexP2pState> = _state.asStateFlow()

  @Volatile private var identity: FlexPqeCrypto.NodeIdentity? = null
  @Volatile private var transport: FlexUdpTransport? = null
  @Volatile private var activeSession: PqeSession? = null
  private var backgroundJob: Job? = null

  fun initIfNeeded() {
    if (identity != null) return
    scope.launch {
      val id = storage.loadOrCreateIdentity()
      val peers = storage.loadPeers()
      identity = id
      _state.update {
        it.copy(
          inviteUri = id.exportInvite(),
          savedPeers = peers
        )
      }
    }
  }

  fun startNode() {
    if (transport != null) return
    scope.launch {
      val id = identity ?: storage.loadOrCreateIdentity().also { identity = it }
      val peers = storage.loadPeers()

      val node = FlexUdpTransport(
        identity = id,
        onPeerConnected = { from, session ->
          activeSession = session
          val addrStr = "${from.address.hostAddress}:${from.port}"
          _state.update {
            it.copy(
              isPeerConnected = true,
              isConnecting = false,
              connectedPeerAddr = addrStr,
              statusText = "PQE channel active ($addrStr)"
            )
          }
        },
        onMessageReceived = { from, session, bytes ->
          activeSession = session
          val addrStr = "${from.address.hostAddress}:${from.port}"
          val text = bytes.toString(Charsets.UTF_8)
          _state.update {
            it.copy(
              isPeerConnected = true,
              connectedPeerAddr = addrStr,
              messages = it.messages + FlexP2pMessage(text = text, isOutgoing = false)
            )
          }
        }
      )

      storage.loadDhtNodes()?.let { node.dht.importKnownNodes(it) }
      node.start()
      transport = node

      _state.update {
        it.copy(
          isRunning = true,
          localPort = node.localPort,
          inviteUri = id.exportInvite(),
          savedPeers = peers,
          statusText = "Publishing encrypted beacon to BitTorrent DHT..."
        )
      }

      backgroundJob?.cancel()
      backgroundJob = scope.launch {
        var tick = 0
        while (isActive) {
          // Publish own encrypted beacon every ~10 minutes (tick 0, 40, 80...)
          if (tick % 40 == 0) {
            val ext = runCatching { node.dht.publishBeacon(id) }.getOrNull()
            storage.saveDhtNodes(node.dht.exportKnownNodes())
            val extStr = ext?.let { "${it.address.hostAddress}:${it.port}" }
            _state.update { cur ->
              cur.copy(
                externalAddr = extStr ?: cur.externalAddr,
                statusText = when {
                  cur.isPeerConnected -> cur.statusText
                  extStr != null -> "Online via DHT ($extStr)"
                  else -> "Listening on UDP :${node.localPort} (DHT unreachable)"
                }
              )
            }
          }

          // While waiting for a peer, poll rendezvous slot every 15s to punch back through NAT
          if (activeSession == null) {
            val incomingPeerAddr = runCatching { node.dht.pollRendezvous(id) }.getOrNull()
            if (incomingPeerAddr != null) {
              repeat(3) {
                node.punch(incomingPeerAddr)
                delay(120L)
              }
            }
          }

          tick++
          delay(15_000L)
        }
      }
    }
  }

  fun stopNode() {
    backgroundJob?.cancel()
    backgroundJob = null
    transport?.let { node ->
      storage.saveDhtNodes(node.dht.exportKnownNodes())
      node.stop()
    }
    transport = null
    activeSession = null
    _state.update {
      it.copy(
        isRunning = false,
        isConnecting = false,
        isPeerConnected = false,
        connectedPeerAddr = null,
        localPort = 0,
        statusText = "Node stopped"
      )
    }
  }

  fun connectDirect(hostPort: String, inviteUri: String) {
    scope.launch {
      ensureRunningSync()
      val node = transport ?: return@launch
      _state.update { it.copy(isConnecting = true, statusText = "Connecting directly to $hostPort...") }

      runCatching {
        val parts = hostPort.trim().split(":")
        require(parts.size == 2) { "Expected host:port format" }
        val targetAddr = InetSocketAddress(parts[0].trim(), parts[1].trim().toInt())
        val peer = FlexPqeCrypto.parseInvite(inviteUri)
        val session = node.connect(peer, targetAddr)
        activeSession = session
        "${targetAddr.address.hostAddress}:${targetAddr.port}"
      }.onSuccess { addrStr ->
        _state.update {
          it.copy(
            isConnecting = false,
            isPeerConnected = true,
            connectedPeerAddr = addrStr,
            statusText = "PQE channel active ($addrStr)"
          )
        }
      }.onFailure { err ->
        _state.update {
          it.copy(
            isConnecting = false,
            statusText = "Direct connect failed: ${err.message ?: "timeout"}"
          )
        }
      }
    }
  }

  fun connectViaDht(inviteUri: String) {
    scope.launch {
      ensureRunningSync()
      val node = transport ?: return@launch
      _state.update { it.copy(isConnecting = true, statusText = "Resolving peer beacon in BitTorrent DHT...") }

      runCatching {
        val peer = FlexPqeCrypto.parseInvite(inviteUri)

        // Publish our own rendezvous beacon in parallel so Peer A can punch back through NAT
        val rvDeferred = async { runCatching { node.dht.publishRendezvous(peer) }.getOrNull() }
        val targetAddr = node.dht.resolvePeerBeacon(peer)
          ?: error("Peer beacon not found in DHT")
        rvDeferred.await()
        storage.saveDhtNodes(node.dht.exportKnownNodes())

        _state.update {
          it.copy(statusText = "Punching NAT & running ML-KEM-768 handshake with ${targetAddr.address.hostAddress}:${targetAddr.port}...")
        }
        val session = node.connect(peer, targetAddr)
        activeSession = session
        "${targetAddr.address.hostAddress}:${targetAddr.port}"
      }.onSuccess { addrStr ->
        _state.update {
          it.copy(
            isConnecting = false,
            isPeerConnected = true,
            connectedPeerAddr = addrStr,
            statusText = "PQE channel active ($addrStr)"
          )
        }
      }.onFailure { err ->
        _state.update {
          it.copy(
            isConnecting = false,
            statusText = "DHT connect failed: ${err.message ?: "timeout"}"
          )
        }
      }
    }
  }

  fun sendMessage(text: String) {
    val clean = text.trim()
    val node = transport
    val session = activeSession
    if (clean.isEmpty() || node == null || session == null) return

    val msg = FlexP2pMessage(text = clean, isOutgoing = true, status = P2pDeliveryStatus.SENDING)
    _state.update { it.copy(messages = it.messages + msg) }

    scope.launch {
      val ok = runCatching {
        node.sendReliableMessage(session, clean.toByteArray(Charsets.UTF_8))
      }.getOrDefault(false)

      val newStatus = if (ok) P2pDeliveryStatus.DELIVERED else P2pDeliveryStatus.FAILED
      _state.update { cur ->
        cur.copy(
          messages = cur.messages.map { m -> if (m.id == msg.id) m.copy(status = newStatus) else m }
        )
      }
    }
  }

  fun savePeer(name: String, inviteUri: String, directAddr: String = "") {
    scope.launch {
      FlexPqeCrypto.parseInvite(inviteUri) // validate before saving
      val entry = SavedP2pPeer(
        id = UUID.randomUUID().toString(),
        name = name.trim().ifEmpty { "Peer" },
        inviteUri = inviteUri.trim(),
        lastDirectAddr = directAddr.trim()
      )
      val updated = _state.value.savedPeers + entry
      storage.savePeers(updated)
      _state.update { it.copy(savedPeers = updated) }
    }
  }

  fun removePeer(peerId: String) {
    scope.launch {
      val updated = _state.value.savedPeers.filterNot { it.id == peerId }
      storage.savePeers(updated)
      _state.update { it.copy(savedPeers = updated) }
    }
  }

  fun regenerateIdentity() {
    val wasRunning = transport != null
    stopNode()
    scope.launch {
      val fresh = FlexPqeCrypto.generateIdentity()
      storage.saveIdentity(fresh)
      identity = fresh
      _state.update {
        it.copy(
          inviteUri = fresh.exportInvite(),
          messages = emptyList(),
          statusText = "New PQE identity generated"
        )
      }
      if (wasRunning) startNode()
    }
  }

  private suspend fun ensureRunningSync() {
    if (transport != null) return
    startNode()
    repeat(30) {
      if (transport != null) return
      delay(100L)
    }
  }
}
