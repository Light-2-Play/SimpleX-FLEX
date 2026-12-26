package chat.simplex.p2p

import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

class FlexTorTransport(
  private val identity: FlexPqeCrypto.NodeIdentity,
  private val onionKeyFile: File,
  private val onPeerConnected: (channelId: String, remoteLabel: String, session: PqeSession) -> Unit = { _, _, _ -> },
  private val onPeerDisconnected: (channelId: String, reason: String) -> Unit = { _, _ -> },
  private val onMessageReceived: (channelId: String, remoteLabel: String, data: ByteArray) -> Unit
) {
  companion object {
    const val ONION_VIRTUAL_PORT = 41828

    private const val FRAME_PQ_HELLO: Byte = 0xD1.toByte()
    private const val FRAME_PQ_OFFER: Byte = 0xD2.toByte()
    private const val FRAME_PQ_FINISH: Byte = 0xD3.toByte()
    private const val FRAME_HANDSHAKE_ACK: Byte = 0xD4.toByte()
    private const val FRAME_DATA: Byte = 0xD5.toByte()
    private const val FRAME_PING: Byte = 0xD6.toByte()
    private const val FRAME_PONG: Byte = 0xD7.toByte()

    private const val MAX_FRAME_BYTES = 16 * 1024 * 1024
  }

  data class TorEndpoints(
    val socksPort: Int,
    val controlPort: Int
  )

  private class ActiveTorStream(
    val channelId: String,
    val remoteLabel: String,
    val socket: Socket,
    val outStream: DataOutputStream,
    val session: PqeSession,
    val writeLock: Any = Any(),
    @Volatile var lastRxMs: Long = System.currentTimeMillis()
  ) {
    fun sendFrame(type: Byte, payload: ByteArray): Boolean = runCatching {
      synchronized(writeLock) {
        outStream.writeInt(1 + payload.size)
        outStream.writeByte(type.toInt())
        outStream.write(payload)
        outStream.flush()
      }
      true
    }.getOrDefault(false)
  }

  private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
  val localTcpPort: Int get() = serverSocket.localPort

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  private val hostChannels = ConcurrentHashMap<String, ByteArray>() // channelId -> channelSecret
  private val activeStreams = ConcurrentHashMap<String, ActiveTorStream>()

  @Volatile private var controlSocket: Socket? = null
  @Volatile var hostedOnionAddress: String? = null
    private set
  @Volatile var detectedTor: TorEndpoints? = null
    private set
  @Volatile var lastControlError: String? = null
    private set
  @Volatile private var running = false

  fun start() {
    if (running) return
    running = true
    scope.launch { acceptLoop() }
    scope.launch { keepAliveLoop() }
  }

  fun stop() {
    running = false
    runCatching { serverSocket.close() }
    runCatching { controlSocket?.close() }
    activeStreams.values.forEach { runCatching { it.socket.close() } }
    activeStreams.clear()
    scope.cancel()
  }

  fun registerHostChannel(channelId: String, channelSecret: ByteArray) {
    hostChannels[channelId] = channelSecret
  }

  fun unregisterHostChannel(channelId: String) {
    hostChannels.remove(channelId)
    activeStreams.remove(channelId)?.let { runCatching { it.socket.close() } }
  }

  fun hasActiveSession(channelId: String): Boolean {
    val st = activeStreams[channelId] ?: return false
    return !st.socket.isClosed && st.socket.isConnected
  }

  fun getSessionTranscriptHash(channelId: String): ByteArray? =
    activeStreams[channelId]?.session?.transcriptHash

  fun detectLocalTor(customSocksPort: Int = 0, customControlPort: Int = 0): TorEndpoints? {
    val candidates = buildList {
      if (customSocksPort in 1..65535 || customControlPort in 1..65535) {
        add(
          TorEndpoints(
            socksPort = if (customSocksPort in 1..65535) customSocksPort else 9050,
            controlPort = if (customControlPort in 1..65535) customControlPort else 9051
          )
        )
      }
      add(TorEndpoints(9050, 9051)) // Системный Tor / Orbot
      add(TorEndpoints(9150, 9151)) // Tor Browser / embedded Tor
    }.distinct()

    for (ep in candidates) {
      val socksOk = isLocalPortOpen(ep.socksPort)
      val ctrlOk = isLocalPortOpen(ep.controlPort)
      if (socksOk && ctrlOk) {
        detectedTor = ep
        return ep
      }
    }
    for (ep in candidates) {
      if (isLocalPortOpen(ep.socksPort)) {
        val partial = TorEndpoints(ep.socksPort, -1)
        detectedTor = partial
        return partial
      }
    }
    detectedTor = null
    return null
  }

  suspend fun ensureOnionServiceHosted(
    customSocksPort: Int = 0,
    customControlPort: Int = 0
  ): String? = withContext(Dispatchers.IO) {
    hostedOnionAddress?.let { existing ->
      if (controlSocket?.isClosed == false) return@withContext existing
    }

    val tor = detectLocalTor(customSocksPort, customControlPort)
    if (tor == null) {
      lastControlError = "Tor not detected on 127.0.0.1:9050/9150"
      return@withContext null
    }
    if (tor.controlPort <= 0) {
      lastControlError = "Tor SOCKS5 :${tor.socksPort} found, but ControlPort (9051/9151) is closed"
      return@withContext null
    }

    runCatching {
      runCatching { controlSocket?.close() }
      val sock = Socket()
      sock.connect(InetSocketAddress("127.0.0.1", tor.controlPort), 3_000)
      sock.soTimeout = 8_000

      val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
      val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII))

      writer.write("PROTOCOLINFO 1\r\n")
      writer.flush()
      val protoLines = readControlResponse(reader)
      val authLine = protoLines.firstOrNull { it.startsWith("250-AUTH ") || it.startsWith("250 AUTH ") }.orEmpty()

      if (authLine.contains("COOKIE") && authLine.contains("COOKIEFILE=\"")) {
        val path = authLine.substringAfter("COOKIEFILE=\"").substringBefore("\"")
        val cookieBytes = File(path).readBytes()
        val hex = cookieBytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        writer.write("AUTHENTICATE $hex\r\n")
      } else {
        writer.write("AUTHENTICATE \"\"\r\n")
      }
      writer.flush()
      val authResp = readControlResponse(reader)
      require(authResp.any { it.startsWith("250 ") }) { "ControlPort auth failed: $authResp" }

      val savedPrivKey = runCatching {
        if (onionKeyFile.exists()) onionKeyFile.readText().trim().takeIf { it.startsWith("ED25519-V3:") }
        else null
      }.getOrNull()

      val keySpec = savedPrivKey ?: "NEW:ED25519-V3"
      writer.write("ADD_ONION $keySpec Port=$ONION_VIRTUAL_PORT,127.0.0.1:$localTcpPort\r\n")
      writer.flush()
      val onionResp = readControlResponse(reader)
      require(onionResp.any { it.startsWith("250 ") }) { "ADD_ONION failed: $onionResp" }

      val serviceId = onionResp
        .firstOrNull { it.startsWith("250-ServiceID=") }
        ?.substringAfter("250-ServiceID=")
        ?.trim()
        ?: error("No ServiceID in Tor response")

      val newPrivKey = onionResp
        .firstOrNull { it.startsWith("250-PrivateKey=") }
        ?.substringAfter("250-PrivateKey=")
        ?.trim()
      if (!newPrivKey.isNullOrBlank()) {
        runCatching {
          onionKeyFile.parentFile?.mkdirs()
          onionKeyFile.writeText(newPrivKey)
        }
      }

      sock.soTimeout = 0
      controlSocket = sock
      val fullOnion = "$serviceId.onion"
      hostedOnionAddress = fullOnion
      lastControlError = null
      fullOnion
    }.onFailure { err ->
      lastControlError = err.message ?: "Tor ControlPort error"
    }.getOrNull()
  }

  suspend fun connectToOnion(
    channelId: String,
    peer: FlexPqeCrypto.AirInvite,
    overrideOnionHostPort: String = "",
    customSocksPort: Int = 0
  ): Pair<String, PqeSession> = withContext(Dispatchers.IO) {
    val targetHost: String
    val targetPort: Int
    if (overrideOnionHostPort.isNotBlank()) {
      val clean = overrideOnionHostPort.trim().lowercase()
      if (clean.contains(":")) {
        targetHost = clean.substringBefore(":")
        targetPort = clean.substringAfter(":").toIntOrNull() ?: ONION_VIRTUAL_PORT
      } else {
        targetHost = clean
        targetPort = ONION_VIRTUAL_PORT
      }
    } else {
      targetHost = peer.onionAddress.trim().lowercase()
      targetPort = ONION_VIRTUAL_PORT
    }
    require(targetHost.endsWith(".onion")) { "Expected .onion v3 address" }

    val tor = detectLocalTor(customSocksPort, 0)
      ?: error("Tor SOCKS5 proxy not running (ports 9050 / 9150)")

    val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort))
    val sock = Socket(proxy)
    try {
      // createUnresolved гарантирует резолвинг .onion строго внутри сети Tor
      sock.connect(InetSocketAddress.createUnresolved(targetHost, targetPort), 35_000)
      sock.soTimeout = 25_000
      sock.tcpNoDelay = true

      val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
      val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

      // 1. PQ_HELLO
      val sessionId = ByteBuffer.wrap(FlexPqeCrypto.randomBytes(4)).int
      val bEphX = FlexPqeCrypto.generateEphemeralX25519()
      val helloTag = FlexPqeCrypto.buildHelloTag(peer.channelSecret, sessionId, bEphX.pub)
      val helloBody = ByteBuffer.allocate(4 + FlexPqeCrypto.X25519_KEY_SIZE + 16)
        .putInt(sessionId)
        .put(bEphX.pub)
        .put(helloTag)
        .array()
      writeRawFrame(out, FRAME_PQ_HELLO, helloBody)

      // 2. PQ_OFFER
      val (offerType, offerBytes) = readRawFrame(inp)
      require(offerType == FRAME_PQ_OFFER && offerBytes.size == 4 + FlexPqeCrypto.X25519_KEY_SIZE + FlexPqeCrypto.MLKEM_PUB_SIZE + 64) {
        "Invalid PQ_OFFER over Tor"
      }
      val obb = ByteBuffer.wrap(offerBytes)
      val respSid = obb.int
      require(respSid == sessionId) { "Session ID mismatch" }
      val aEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { obb.get(it) }
      val aKemPub = ByteArray(FlexPqeCrypto.MLKEM_PUB_SIZE).also { obb.get(it) }
      val sig = ByteArray(64).also { obb.get(it) }

      val transcript = FlexPqeCrypto.offerTranscript(sessionId, bEphX.pub, aEphXPub, aKemPub)
      require(FlexPqeCrypto.ed25519Verify(peer.ed25519Pub, transcript, sig)) {
        "Host Ed25519 signature verification failed"
      }

      // 3. PQ_FINISH (ML-KEM-768 encapsulation)
      val encap = FlexPqeCrypto.completeInitiatorHandshake(sessionId, peer, bEphX, aEphXPub, aKemPub)
      val finishTag = FlexPqeCrypto.buildFinishTag(peer.channelSecret, sessionId, encap.kemCt)
      val finishBody = ByteBuffer.allocate(4 + encap.kemCt.size + 16)
        .putInt(sessionId)
        .put(encap.kemCt)
        .put(finishTag)
        .array()
      writeRawFrame(out, FRAME_PQ_FINISH, finishBody)

      // 4. HANDSHAKE_ACK
      val (ackType, ackCipher) = readRawFrame(inp)
      require(ackType == FRAME_HANDSHAKE_ACK) { "Expected HANDSHAKE_ACK" }
      val aad = ByteBuffer.allocate(5).put(FRAME_HANDSHAKE_ACK).putInt(sessionId).array()
      val plainAck = encap.session.decryptFrame(aad, ackCipher)
        ?: error("Failed to decrypt Tor HANDSHAKE_ACK")
      require(plainAck.contentEquals("OK".toByteArray())) { "Invalid HANDSHAKE_ACK payload" }

      sock.soTimeout = 0
      val label = "${targetHost.take(16)}...onion"
      activeStreams.remove(channelId)?.let { runCatching { it.socket.close() } }
      val stream = ActiveTorStream(channelId, label, sock, out, encap.session)
      activeStreams[channelId] = stream
      scope.launch { streamReadLoop(stream, inp) }
      label to encap.session
    } catch (t: Throwable) {
      runCatching { sock.close() }
      throw t
    }
  }

  fun sendReliableMessage(channelId: String, data: ByteArray): Boolean {
    val stream = activeStreams[channelId] ?: return false
    val aad = ByteBuffer.allocate(5).put(FRAME_DATA).putInt(stream.session.sessionId).array()
    val encrypted = stream.session.encryptFrame(aad, data)
    val ok = stream.sendFrame(FRAME_DATA, encrypted)
    if (!ok) {
      activeStreams.remove(channelId, stream)
      runCatching { stream.socket.close() }
      onPeerDisconnected(channelId, "Tor stream closed")
    }
    return ok
  }

  private suspend fun acceptLoop() {
    while (running) {
      val clientSock = runCatching { serverSocket.accept() }.getOrNull() ?: break
      scope.launch { handleIncomingTorClient(clientSock) }
    }
  }

  private suspend fun handleIncomingTorClient(sock: Socket) {
    try {
      sock.soTimeout = 25_000
      sock.tcpNoDelay = true
      val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
      val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

      val (helloType, helloBytes) = readRawFrame(inp)
      if (helloType != FRAME_PQ_HELLO || helloBytes.size != 4 + FlexPqeCrypto.X25519_KEY_SIZE + 16) {
        sock.close()
        return
      }
      val hbb = ByteBuffer.wrap(helloBytes)
      val sessionId = hbb.int
      val bEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { hbb.get(it) }
      val tag = ByteArray(16).also { hbb.get(it) }

      val matched = hostChannels.entries.firstOrNull { (_, secret) ->
        FlexPqeCrypto.verifyHelloTag(secret, sessionId, bEphXPub, tag)
      }
      if (matched == null) {
        sock.close()
        return
      }
      val channelId = matched.key
      val channelSecret = matched.value

      val aEphX = FlexPqeCrypto.generateEphemeralX25519()
      val aKem = FlexPqeCrypto.generateEphemeralMlKem()
      val transcript = FlexPqeCrypto.offerTranscript(sessionId, bEphXPub, aEphX.pub, aKem.pub)
      val sig = FlexPqeCrypto.ed25519Sign(identity.ed25519Priv, transcript)

      val offerBody = ByteBuffer.allocate(4 + FlexPqeCrypto.X25519_KEY_SIZE + FlexPqeCrypto.MLKEM_PUB_SIZE + 64)
        .putInt(sessionId)
        .put(aEphX.pub)
        .put(aKem.pub)
        .put(sig)
        .array()
      writeRawFrame(out, FRAME_PQ_OFFER, offerBody)

      val (finType, finBytes) = readRawFrame(inp)
      if (finType != FRAME_PQ_FINISH || finBytes.size != 4 + FlexPqeCrypto.MLKEM_CT_SIZE + 16) {
        aKem.priv.fill(0)
        sock.close()
        return
      }
      val fbb = ByteBuffer.wrap(finBytes)
      val finSid = fbb.int
      val kemCt = ByteArray(FlexPqeCrypto.MLKEM_CT_SIZE).also { fbb.get(it) }
      val finTag = ByteArray(16).also { fbb.get(it) }
      if (finSid != sessionId || !FlexPqeCrypto.verifyFinishTag(channelSecret, sessionId, kemCt, finTag)) {
        aKem.priv.fill(0)
        sock.close()
        return
      }

      val session = FlexPqeCrypto.completeResponderHandshake(
        sessionId = sessionId,
        self = identity,
        channelSecret = channelSecret,
        bEphXPub = bEphXPub,
        aEphX = aEphX,
        aKemPub = aKem.pub,
        aKemPriv = aKem.priv,
        kemCt = kemCt
      )
      aKem.priv.fill(0)

      val ackAad = ByteBuffer.allocate(5).put(FRAME_HANDSHAKE_ACK).putInt(sessionId).array()
      val ackCipher = session.encryptFrame(ackAad, "OK".toByteArray())
      writeRawFrame(out, FRAME_HANDSHAKE_ACK, ackCipher)

      sock.soTimeout = 0
      val label = "Tor Onion v3"
      activeStreams.remove(channelId)?.let { runCatching { it.socket.close() } }
      val stream = ActiveTorStream(channelId, label, sock, out, session)
      activeStreams[channelId] = stream
      onPeerConnected(channelId, label, session)
      streamReadLoop(stream, inp)
    } catch (_: Throwable) {
      runCatching { sock.close() }
    }
  }

  private fun streamReadLoop(stream: ActiveTorStream, inp: DataInputStream) {
    try {
      while (running && !stream.socket.isClosed) {
        val (type, payload) = readRawFrame(inp)
        stream.lastRxMs = System.currentTimeMillis()
        when (type) {
          FRAME_DATA -> {
            val aad = ByteBuffer.allocate(5).put(FRAME_DATA).putInt(stream.session.sessionId).array()
            val plain = stream.session.decryptFrame(aad, payload) ?: continue
            onMessageReceived(stream.channelId, stream.remoteLabel, plain)
          }
          FRAME_PING -> {
            val aad = ByteBuffer.allocate(5).put(FRAME_PING).putInt(stream.session.sessionId).array()
            val plain = stream.session.decryptFrame(aad, payload) ?: continue
            val pongAad = ByteBuffer.allocate(5).put(FRAME_PONG).putInt(stream.session.sessionId).array()
            stream.sendFrame(FRAME_PONG, stream.session.encryptFrame(pongAad, plain))
          }
          FRAME_PONG -> {
            val aad = ByteBuffer.allocate(5).put(FRAME_PONG).putInt(stream.session.sessionId).array()
            stream.session.decryptFrame(aad, payload)
          }
        }
      }
    } catch (_: Throwable) {
    } finally {
      runCatching { stream.socket.close() }
      if (activeStreams.remove(stream.channelId, stream)) {
        onPeerDisconnected(stream.channelId, "Tor circuit closed")
      }
    }
  }

  private suspend fun keepAliveLoop() {
    while (running) {
      delay(15_000L)
      val now = System.currentTimeMillis()
      for ((cid, stream) in activeStreams.entries.toList()) {
        if (now - stream.lastRxMs > 50_000L) {
          activeStreams.remove(cid, stream)
          runCatching { stream.socket.close() }
          onPeerDisconnected(cid, "Tor heartbeat timeout")
          continue
        }
        val aad = ByteBuffer.allocate(5).put(FRAME_PING).putInt(stream.session.sessionId).array()
        val body = ByteBuffer.allocate(8).putLong(now).array()
        stream.sendFrame(FRAME_PING, stream.session.encryptFrame(aad, body))
      }
    }
  }

  private fun writeRawFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
    out.writeInt(1 + payload.size)
    out.writeByte(type.toInt())
    out.write(payload)
    out.flush()
  }

  private fun readRawFrame(inp: DataInputStream): Pair<Byte, ByteArray> {
    val totalLen = inp.readInt()
    require(totalLen in 1..MAX_FRAME_BYTES) { "Invalid Tor frame size: $totalLen" }
    val type = inp.readByte()
    val payload = ByteArray(totalLen - 1).also { inp.readFully(it) }
    return type to payload
  }

  private fun readControlResponse(reader: BufferedReader): List<String> {
    val lines = ArrayList<String>()
    while (true) {
      val line = reader.readLine() ?: break
      lines.add(line)
      if (line.length >= 4 && line[3] == ' ') break
    }
    return lines
  }

  private fun isLocalPortOpen(port: Int): Boolean = runCatching {
    Socket().use { s ->
      s.connect(InetSocketAddress("127.0.0.1", port), 300)
      true
    }
  }.getOrDefault(false)
}
