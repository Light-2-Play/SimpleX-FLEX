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
  private val onPeerConnected: (InetSocketAddress, PqeSession) -> Unit = { _, _ -> },
  private val onMessageReceived: (InetSocketAddress, PqeSession, ByteArray) -> Unit
) {
  companion object {
    private const val TYPE_PUNCH: Byte = 0xC1.toByte()
    private const val TYPE_HANDSHAKE_INIT: Byte = 0xC2.toByte()
    private const val TYPE_HANDSHAKE_ACK: Byte = 0xC3.toByte()
    private const val TYPE_DATA: Byte = 0xC4.toByte()
    private const val TYPE_ACK: Byte = 0xC5.toByte()

    private const val MAX_CHUNK_BYTES = 880
  }

  private val socket = DatagramSocket(bindPort).apply {
    soTimeout = 0
    receiveBufferSize = 256 * 1024
  }
  val localPort: Int get() = socket.localPort

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  val dht = Bep44DhtClient { addr, bytes -> sendRaw(addr, bytes) }

  private val sessionsById = ConcurrentHashMap<Int, Pair<InetSocketAddress, PqeSession>>()
  private val pendingHandshakeAck = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
  private val pendingChunkAcks = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()
  private val incomingAssemblies = ConcurrentHashMap<Long, MutableMap<Int, ByteArray>>()
  private val msgIdGen = AtomicInteger(1)

  @Volatile private var running = false

  fun punch(addr: InetSocketAddress) {
    sendRaw(addr, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(24))
  }
  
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

  suspend fun connect(peer: FlexPqeCrypto.PeerInvite, targetAddr: InetSocketAddress): PqeSession {
    // 1. NAT Hole Punching
    repeat(3) {
      sendRaw(targetAddr, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(24))
      delay(120L)
    }

    // 2. Hybrid PQE handshake (ML-KEM-768 + X25519)
    val sessionId = ByteBuffer.wrap(FlexPqeCrypto.randomBytes(4)).int
    val initRes = FlexPqeCrypto.initiateHandshake(peer, sessionId)
    val ackDeferred = CompletableDeferred<Boolean>()
    pendingHandshakeAck[sessionId] = ackDeferred
    sessionsById[sessionId] = targetAddr to initRes.session

    val initPacket = byteArrayOf(TYPE_HANDSHAKE_INIT) + initRes.packetPayload

    repeat(5) {
      sendRaw(targetAddr, initPacket)
      val ok = withTimeoutOrNull(700L) { ackDeferred.await() }
      if (ok == true) return initRes.session
    }
    pendingHandshakeAck.remove(sessionId)
    error("No response to PQE handshake from $targetAddr")
  }

  suspend fun sendReliableMessage(session: PqeSession, data: ByteArray): Boolean {
    val target = sessionsById[session.sessionId]?.first ?: return false
    val msgId = msgIdGen.getAndIncrement()
    val totalChunks = maxOf(1, (data.size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES)

    for (chunkIdx in 0 until totalChunks) {
      val start = chunkIdx * MAX_CHUNK_BYTES
      val end = minOf(data.size, start + MAX_CHUNK_BYTES)
      val slice = data.copyOfRange(start, end)

      // Random padding (16..95 bytes) to obscure packet lengths against traffic analysis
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
        sendRaw(target, packet)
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

  /**
   * Periodic NAT keepalive sent to active peers every 22 seconds.
   */
  private suspend fun keepAliveLoop() {
    while (running) {
      delay(22_000L)
      val punch = byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(12)
      sessionsById.values.forEach { (addr, _) -> sendRaw(addr, punch) }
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
        // Reply only to the longer initial punch packet (25 bytes) to avoid ping-pong loops
        if (pkt.size > 20) {
          sendRaw(from, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(12))
        }
      }

      TYPE_HANDSHAKE_INIT -> {
        val payload = pkt.copyOfRange(1, pkt.size)
        val session = FlexPqeCrypto.acceptHandshake(identity, payload) ?: return
        val isNew = !sessionsById.containsKey(session.sessionId)
        sessionsById[session.sessionId] = from to session

        val aad = ByteBuffer.allocate(5).put(TYPE_HANDSHAKE_ACK).putInt(session.sessionId).array()
        val confirm = session.encryptFrame(aad, "OK".toByteArray())
        sendRaw(from, aad + confirm)

        if (isNew) {
          onPeerConnected(from, session)
        }
      }

      TYPE_HANDSHAKE_ACK -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val session = sessionsById[sessionId]?.second ?: return
        val aad = pkt.copyOfRange(0, 5)
        val frame = pkt.copyOfRange(5, pkt.size)
        val plain = session.decryptFrame(aad, frame) ?: return
        if (plain.contentEquals("OK".toByteArray())) {
          pendingHandshakeAck.remove(sessionId)?.complete(true)
        }
      }

      TYPE_DATA -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val session = sessionsById[sessionId]?.second ?: return
        sessionsById[sessionId] = from to session

        val aad = pkt.copyOfRange(0, 5)
        val plain = session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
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
        sendRaw(from, ackAad + session.encryptFrame(ackAad, ackBody))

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
          onMessageReceived(from, session, full)
        }
      }

      TYPE_ACK -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val session = sessionsById[sessionId]?.second ?: return
        val aad = pkt.copyOfRange(0, 5)
        val plain = session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.size != 6) return
        val bb = ByteBuffer.wrap(plain)
        val msgId = bb.int
        val chunkIdx = bb.short.toInt() and 0xFFFF
        val ackKey = (msgId.toLong() shl 16) or (chunkIdx.toLong() and 0xFFFF)
        pendingChunkAcks.remove(ackKey)?.complete(true)
      }
    }
  }

  private fun sendRaw(addr: InetSocketAddress, bytes: ByteArray) {
    runCatching {
      socket.send(DatagramPacket(bytes, bytes.size, addr))
    }
  }
}
