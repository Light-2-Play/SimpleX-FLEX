package chat.simplex.p2p

import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class FlexUdpTransport(
  private val identity: FlexPqeCrypto.NodeIdentity,
  bindPort: Int = 0,
  private val onPeerConnected: (channelId: String, from: InetSocketAddress, session: PqeSession) -> Unit = { _, _, _ -> },
  private val onMessageReceived: (channelId: String, from: InetSocketAddress, data: ByteArray) -> Unit
) {
  companion object {
    private const val TYPE_PUNCH: Byte = 0xC1.toByte()
    private const val TYPE_PQ_HELLO: Byte = 0xC2.toByte()
    private const val TYPE_HANDSHAKE_ACK: Byte = 0xC3.toByte()
    private const val TYPE_DATA: Byte = 0xC4.toByte()
    private const val TYPE_ACK: Byte = 0xC5.toByte()
    private const val TYPE_PQ_OFFER_1: Byte = 0xC6.toByte()
    private const val TYPE_PQ_OFFER_2: Byte = 0xC7.toByte()
    private const val TYPE_PQ_FINISH_1: Byte = 0xC8.toByte()
    private const val TYPE_PQ_FINISH_2: Byte = 0xC9.toByte()

    private const val KEM_PUB_HALF = FlexPqeCrypto.MLKEM_PUB_SIZE / 2 // 592B
    private const val KEM_CT_HALF = FlexPqeCrypto.MLKEM_CT_SIZE / 2   // 544B
    private const val MAX_CHUNK_BYTES = 820
  }

  private data class ActiveChannelSession(
    val channelId: String,
    var addr: InetSocketAddress,
    val session: PqeSession
  )

  private data class PendingResponder(
    val channelId: String,
    val dhtSecret: ByteArray,
    val bEphXPub: ByteArray,
    val aEphX: FlexPqeCrypto.EphemeralX25519,
    val aKem: FlexPqeCrypto.EphemeralMlKem,
    val offer1Packet: ByteArray,
    val offer2Packet: ByteArray,
    @Volatile var ctPart1: ByteArray? = null,
    @Volatile var ctPart2: ByteArray? = null,
    @Volatile var finishTag: ByteArray? = null
  )

  private data class PendingInitiator(
    val channelId: String,
    val peer: FlexPqeCrypto.AirInvite,
    val bEphX: FlexPqeCrypto.EphemeralX25519,
    val offerReady: CompletableDeferred<Pair<ByteArray, ByteArray>> = CompletableDeferred(),
    val ackReady: CompletableDeferred<Boolean> = CompletableDeferred(),
    @Volatile var aEphXPub: ByteArray? = null,
    @Volatile var kemPubPart1: ByteArray? = null,
    @Volatile var kemPubPart2: ByteArray? = null,
    @Volatile var offerSig: ByteArray? = null
  )

  private val socket = DatagramSocket(bindPort).apply {
    soTimeout = 0
    receiveBufferSize = 256 * 1024
  }
  val localPort: Int get() = socket.localPort

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  val dht = Bep44DhtClient { addr, bytes -> sendRaw(addr, bytes) }

  private val hostChannels = ConcurrentHashMap<String, ByteArray>() // channelId -> dhtSecret
  private val sessionsById = ConcurrentHashMap<Int, ActiveChannelSession>()
  private val sessionIdByChannel = ConcurrentHashMap<String, Int>()
  private val pendingResponders = ConcurrentHashMap<Int, PendingResponder>()
  private val pendingInitiators = ConcurrentHashMap<Int, PendingInitiator>()
  private val pendingChunkAcks = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()
  private val incomingAssemblies = ConcurrentHashMap<Long, MutableMap<Int, ByteArray>>()
  private val msgIdGen = AtomicInteger(1)

  @Volatile private var running = false

  fun start() {
    if (running) return
    running = true
    scope.launch { receiveLoop() }
    scope.launch { keepAliveLoop() }
  }

  fun stop() {
    running = false
    runCatching { socket.close() }
    scope.cancel()
  }

  fun registerHostChannel(channelId: String, dhtSecret: ByteArray) {
    hostChannels[channelId] = dhtSecret
  }

  fun unregisterHostChannel(channelId: String) {
    hostChannels.remove(channelId)
    sessionIdByChannel.remove(channelId)?.let { sessionsById.remove(it) }
  }

  fun hasActiveSession(channelId: String): Boolean =
    sessionIdByChannel[channelId]?.let { sessionsById.containsKey(it) } == true

  fun punch(addr: InetSocketAddress) {
    sendRaw(addr, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(24))
  }

  suspend fun connect(
    channelId: String,
    peer: FlexPqeCrypto.AirInvite,
    targetAddr: InetSocketAddress
  ): PqeSession {
    // 1. NAT hole punching
    repeat(3) {
      punch(targetAddr)
      delay(120L)
    }

    // 2. Send authenticated PQ_HELLO and await host's signed ephemeral ML-KEM-768 offer
    val sessionId = ByteBuffer.wrap(FlexPqeCrypto.randomBytes(4)).int
    val bEphX = FlexPqeCrypto.generateEphemeralX25519()
    val initState = PendingInitiator(channelId, peer, bEphX)
    pendingInitiators[sessionId] = initState

    val helloTag = FlexPqeCrypto.buildHelloTag(peer.dhtSecret, sessionId, bEphX.pub)
    val helloPacket = ByteBuffer.allocate(1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + 16)
      .put(TYPE_PQ_HELLO)
      .putInt(sessionId)
      .put(bEphX.pub)
      .put(helloTag)
      .array()

    var offerPair: Pair<ByteArray, ByteArray>? = null
    for (attempt in 0 until 6) {
      sendRaw(targetAddr, helloPacket)
      offerPair = withTimeoutOrNull(650L) { initState.offerReady.await() }
      if (offerPair != null) break
    }
    if (offerPair == null) {
      pendingInitiators.remove(sessionId)
      error("No Air Message PQE offer from $targetAddr")
    }

    // 3. Encapsulate ML-KEM-768 secret and transmit in 2 safe-MTU packets
    val (aEphXPub, aKemPub) = offerPair
    val encap = FlexPqeCrypto.completeInitiatorHandshake(sessionId, peer, bEphX, aEphXPub, aKemPub)
    val finishTag = FlexPqeCrypto.buildFinishTag(peer.dhtSecret, sessionId, encap.kemCt)

    val fin1 = ByteBuffer.allocate(1 + 4 + KEM_CT_HALF)
      .put(TYPE_PQ_FINISH_1)
      .putInt(sessionId)
      .put(encap.kemCt, 0, KEM_CT_HALF)
      .array()
    val fin2 = ByteBuffer.allocate(1 + 4 + KEM_CT_HALF + 16)
      .put(TYPE_PQ_FINISH_2)
      .putInt(sessionId)
      .put(encap.kemCt, KEM_CT_HALF, KEM_CT_HALF)
      .put(finishTag)
      .array()

    val active = ActiveChannelSession(channelId, targetAddr, encap.session)
    sessionsById[sessionId] = active
    sessionIdByChannel[channelId] = sessionId

    var acked = false
    for (attempt in 0 until 6) {
      sendRaw(targetAddr, fin1)
      sendRaw(targetAddr, fin2)
      if (withTimeoutOrNull(650L) { initState.ackReady.await() } == true) {
        acked = true
        break
      }
    }
    pendingInitiators.remove(sessionId)
    if (!acked) {
      sessionsById.remove(sessionId)
      sessionIdByChannel.remove(channelId)
      error("Air Message PQE handshake ACK timed out")
    }
    return encap.session
  }

  suspend fun sendReliableMessage(channelId: String, data: ByteArray): Boolean {
    val sid = sessionIdByChannel[channelId] ?: return false
    val active = sessionsById[sid] ?: return false
    val session = active.session
    val msgId = msgIdGen.getAndIncrement()
    val totalChunks = maxOf(1, (data.size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES)

    for (chunkIdx in 0 until totalChunks) {
      val start = chunkIdx * MAX_CHUNK_BYTES
      val end = minOf(data.size, start + MAX_CHUNK_BYTES)
      val slice = data.copyOfRange(start, end)

      // Random padding (16..95 bytes) to obscure message lengths
      val padLen = 16 + (FlexPqeCrypto.randomBytes(1)[0].toInt() and 0x4F)
      val pad = FlexPqeCrypto.randomBytes(padLen)

      val inner = ByteBuffer.allocate(4 + 2 + 2 + 1 + slice.size + padLen)
        .putInt(msgId)
        .putShort(chunkIdx.toShort())
        .putShort(totalChunks.toShort())
        .put(padLen.toByte())
        .put(slice)
        .put(pad)
        .array()

      val aad = ByteBuffer.allocate(5).put(TYPE_DATA).putInt(session.sessionId).array()
      val encrypted = session.encryptFrame(aad, inner)
      val packet = aad + encrypted

      val ackKey = (msgId.toLong() shl 16) or (chunkIdx.toLong() and 0xFFFF)
      val ackDef = CompletableDeferred<Boolean>()
      pendingChunkAcks[ackKey] = ackDef

      var delivered = false
      repeat(8) {
        sendRaw(active.addr, packet)
        if (withTimeoutOrNull(450L) { ackDef.await() } == true) {
          delivered = true
          return@repeat
        }
      }
      pendingChunkAcks.remove(ackKey)
      if (!delivered) return false
    }
    return true
  }

  private suspend fun keepAliveLoop() {
    while (running) {
      delay(22_000L)
      val punch = byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(12)
      sessionsById.values.forEach { sendRaw(it.addr, punch) }
    }
  }

  private fun receiveLoop() {
    val buf = ByteArray(2048)
    while (running) {
      try {
        val pkt = DatagramPacket(buf, buf.size)
        socket.receive(pkt)
        val len = pkt.length
        if (len <= 0) continue

        if (buf[0] == 'd'.code.toByte()) {
          dht.onIncomingDhtPacket(buf.copyOf(len), len)
        } else {
          val from = InetSocketAddress(pkt.address, pkt.port)
          handleTransportPacket(from, buf.copyOf(len))
        }
      } catch (_: Throwable) {
        if (!running) break
      }
    }
  }

  private fun handleTransportPacket(from: InetSocketAddress, pkt: ByteArray) {
    when (pkt[0]) {
      TYPE_PUNCH -> {
        if (pkt.size > 20) {
          sendRaw(from, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(12))
        }
      }

      TYPE_PQ_HELLO -> {
        if (pkt.size != 1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + 16) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val bEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { bb.get(it) }
        val tag = ByteArray(16).also { bb.get(it) }

        val existing = pendingResponders[sessionId]
        if (existing != null) {
          sendRaw(from, existing.offer1Packet)
          sendRaw(from, existing.offer2Packet)
          return
        }

        val matched = hostChannels.entries.firstOrNull { (_, secret) ->
          FlexPqeCrypto.verifyHelloTag(secret, sessionId, bEphXPub, tag)
        } ?: return

        val aEphX = FlexPqeCrypto.generateEphemeralX25519()
        val aKem = FlexPqeCrypto.generateEphemeralMlKem()
        val transcript = FlexPqeCrypto.offerTranscript(sessionId, bEphXPub, aEphX.pub, aKem.pub)
        val sig = FlexPqeCrypto.ed25519Sign(identity.ed25519Priv, transcript)

        val offer1 = ByteBuffer.allocate(1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + KEM_PUB_HALF)
          .put(TYPE_PQ_OFFER_1)
          .putInt(sessionId)
          .put(aEphX.pub)
          .put(aKem.pub, 0, KEM_PUB_HALF)
          .array()
        val offer2 = ByteBuffer.allocate(1 + 4 + KEM_PUB_HALF + 64)
          .put(TYPE_PQ_OFFER_2)
          .putInt(sessionId)
          .put(aKem.pub, KEM_PUB_HALF, KEM_PUB_HALF)
          .put(sig)
          .array()

        pendingResponders[sessionId] = PendingResponder(
          channelId = matched.key,
          dhtSecret = matched.value,
          bEphXPub = bEphXPub,
          aEphX = aEphX,
          aKem = aKem,
          offer1Packet = offer1,
          offer2Packet = offer2
        )
        sendRaw(from, offer1)
        sendRaw(from, offer2)
      }

      TYPE_PQ_OFFER_1 -> {
        if (pkt.size != 1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + KEM_PUB_HALF) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val st = pendingInitiators[sessionId] ?: return
        st.aEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { bb.get(it) }
        st.kemPubPart1 = ByteArray(KEM_PUB_HALF).also { bb.get(it) }
        tryCompleteOfferOnInitiator(sessionId, st)
      }

      TYPE_PQ_OFFER_2 -> {
        if (pkt.size != 1 + 4 + KEM_PUB_HALF + 64) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val st = pendingInitiators[sessionId] ?: return
        st.kemPubPart2 = ByteArray(KEM_PUB_HALF).also { bb.get(it) }
        st.offerSig = ByteArray(64).also { bb.get(it) }
        tryCompleteOfferOnInitiator(sessionId, st)
      }

      TYPE_PQ_FINISH_1 -> {
        if (pkt.size != 1 + 4 + KEM_CT_HALF) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val existing = sessionsById[sessionId]
        if (existing != null) {
          sendHandshakeAck(from, existing.session)
          return
        }
        val resp = pendingResponders[sessionId] ?: return
        resp.ctPart1 = ByteArray(KEM_CT_HALF).also { bb.get(it) }
        tryCompleteFinishOnResponder(from, sessionId, resp)
      }

      TYPE_PQ_FINISH_2 -> {
        if (pkt.size != 1 + 4 + KEM_CT_HALF + 16) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val existing = sessionsById[sessionId]
        if (existing != null) {
          sendHandshakeAck(from, existing.session)
          return
        }
        val resp = pendingResponders[sessionId] ?: return
        resp.ctPart2 = ByteArray(KEM_CT_HALF).also { bb.get(it) }
        resp.finishTag = ByteArray(16).also { bb.get(it) }
        tryCompleteFinishOnResponder(from, sessionId, resp)
      }

      TYPE_HANDSHAKE_ACK -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.contentEquals("OK".toByteArray())) {
          pendingInitiators[sessionId]?.ackReady?.complete(true)
        }
      }

      TYPE_DATA -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        active.addr = from

        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.size < 9) return

        val bb = ByteBuffer.wrap(plain)
        val msgId = bb.int
        val chunkIdx = bb.short.toInt() and 0xFFFF
        val totalChunks = bb.short.toInt() and 0xFFFF
        val padLen = bb.get().toInt() and 0xFF
        val dataLen = plain.size - 9 - padLen
        if (dataLen < 0 || totalChunks == 0) return

        val chunkData = ByteArray(dataLen).also { bb.get(it) }

        val ackAad = ByteBuffer.allocate(5).put(TYPE_ACK).putInt(sessionId).array()
        val ackBody = ByteBuffer.allocate(6).putInt(msgId).putShort(chunkIdx.toShort()).array()
        sendRaw(from, ackAad + active.session.encryptFrame(ackAad, ackBody))

        val assemblyKey = (sessionId.toLong() shl 32) or (msgId.toLong() and 0xFFFFFFFFL)
        val chunks = incomingAssemblies.computeIfAbsent(assemblyKey) { ConcurrentHashMap() }
        chunks[chunkIdx] = chunkData

        if (chunks.size == totalChunks) {
          incomingAssemblies.remove(assemblyKey)
          val totalSize = (0 until totalChunks).sumOf { chunks[it]?.size ?: 0 }
          val full = ByteArray(totalSize)
          var offset = 0
          for (i in 0 until totalChunks) {
            val part = chunks[i] ?: return
            System.arraycopy(part, 0, full, offset, part.size)
            offset += part.size
          }
          onMessageReceived(active.channelId, from, full)
        }
      }

      TYPE_ACK -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.size != 6) return
        val bb = ByteBuffer.wrap(plain)
        val msgId = bb.int
        val chunkIdx = bb.short.toInt() and 0xFFFF
        val ackKey = (msgId.toLong() shl 16) or (chunkIdx.toLong() and 0xFFFF)
        pendingChunkAcks.remove(ackKey)?.complete(true)
      }
    }
  }

  private fun tryCompleteOfferOnInitiator(sessionId: Int, st: PendingInitiator) {
    val aEphX = st.aEphXPub ?: return
    val p1 = st.kemPubPart1 ?: return
    val p2 = st.kemPubPart2 ?: return
    val sig = st.offerSig ?: return
    val fullKemPub = p1 + p2
    val transcript = FlexPqeCrypto.offerTranscript(sessionId, st.bEphX.pub, aEphX, fullKemPub)
    if (!FlexPqeCrypto.ed25519Verify(st.peer.ed25519Pub, transcript, sig)) return
    st.offerReady.complete(aEphX to fullKemPub)
  }

  private fun tryCompleteFinishOnResponder(
    from: InetSocketAddress,
    sessionId: Int,
    resp: PendingResponder
  ) {
    val c1 = resp.ctPart1 ?: return
    val c2 = resp.ctPart2 ?: return
    val tag = resp.finishTag ?: return
    val fullCt = c1 + c2
    if (!FlexPqeCrypto.verifyFinishTag(resp.dhtSecret, sessionId, fullCt, tag)) return

    if (pendingResponders.remove(sessionId) == null) return
    val session = FlexPqeCrypto.completeResponderHandshake(
      sessionId = sessionId,
      self = identity,
      dhtSecret = resp.dhtSecret,
      bEphXPub = resp.bEphXPub,
      aEphX = resp.aEphX,
      aKemPriv = resp.aKem.priv,
      kemCt = fullCt
    )
    resp.aKem.priv.fill(0)

    sessionsById[sessionId] = ActiveChannelSession(resp.channelId, from, session)
    sessionIdByChannel[resp.channelId] = sessionId
    sendHandshakeAck(from, session)
    onPeerConnected(resp.channelId, from, session)
  }

  private fun sendHandshakeAck(to: InetSocketAddress, session: PqeSession) {
    val aad = ByteBuffer.allocate(5).put(TYPE_HANDSHAKE_ACK).putInt(session.sessionId).array()
    sendRaw(to, aad + session.encryptFrame(aad, "OK".toByteArray()))
  }

  private fun sendRaw(addr: InetSocketAddress, bytes: ByteArray) {
    runCatching {
      socket.send(DatagramPacket(bytes, bytes.size, addr))
    }
  }
}
