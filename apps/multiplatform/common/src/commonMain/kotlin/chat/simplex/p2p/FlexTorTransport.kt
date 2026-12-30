package chat.simplex.p2p

import chat.simplex.p2p.mail.AirMailLocalStateCrypto
import chat.simplex.p2p.mail.FlexMemory
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

@Serializable
private data class EncryptedOnionKeyEnvelope(
  val v: Int = 1,
  val key: String
)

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

    private const val MAX_HANDSHAKE_FRAME_BYTES = 4 * 1024
    private const val MAX_DATA_FRAME_BYTES = 2 * 1024 * 1024
    private const val MAX_PING_PAYLOAD_BYTES = 64
    private const val MAX_CONCURRENT_HANDSHAKES = 16
    private const val MAX_CONTROL_LINES = 64
    private const val TOR_COOKIE_BYTES = 32L

    private val ONION_V3_ID_REGEX = Regex("^[a-z2-7]{56}$")
    private val keyJson = Json { ignoreUnknownKeys = true }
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

    fun closeAll() {
      runCatching { session.close() }
      runCatching { socket.close() }
    }
  }

  private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
  val localTcpPort: Int get() = serverSocket.localPort

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  private val handshakeLimiter = Semaphore(MAX_CONCURRENT_HANDSHAKES)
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
    activeStreams.values.forEach { it.closeAll() }
    activeStreams.clear()
    scope.cancel()
  }

  fun registerHostChannel(channelId: String, channelSecret: ByteArray) {
    hostChannels[channelId] = channelSecret
  }

  fun unregisterHostChannel(channelId: String) {
    hostChannels.remove(channelId)
    activeStreams.remove(channelId)?.closeAll()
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

  private fun loadSavedOnionPrivateKey(): String? {
    if (!onionKeyFile.exists()) return null
    val decrypted = AirMailLocalStateCrypto.readStateText(onionKeyFile, purpose = "onion_v3.key")
    if (!decrypted.isNullOrBlank()) {
      return runCatching {
        keyJson.decodeFromString(EncryptedOnionKeyEnvelope.serializer(), decrypted)
          .key.trim().takeIf { it.startsWith("ED25519-V3:") && !it.contains('\r') && !it.contains('\n') }
      }.getOrNull()
    }
    // Seamless migration from legacy plaintext onion_v3.key
    val rawHead = runCatching {
      onionKeyFile.inputStream().use { inp -> ByteArray(5).also { inp.read(it) } }
    }.getOrNull() ?: return null
    if (AirMailLocalStateCrypto.isEncryptedContainer(rawHead)) return null

    val legacyKey = runCatching {
      onionKeyFile.readText(Charsets.UTF_8).trim()
    }.getOrNull()?.takeIf { it.startsWith("ED25519-V3:") && !it.contains('\r') && !it.contains('\n') }
    if (legacyKey != null) {
      saveOnionPrivateKey(legacyKey)
    }
    return legacyKey
  }

  private fun saveOnionPrivateKey(privKey: String) {
    runCatching {
      val payload = keyJson.encodeToString(EncryptedOnionKeyEnvelope(key = privKey))
      AirMailLocalStateCrypto.writeStateText(onionKeyFile, purpose = "onion_v3.key", plaintextJson = payload)
    }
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

    var sock: Socket? = null
    runCatching {
      runCatching { controlSocket?.close() }
      sock = Socket().apply {
        connect(InetSocketAddress("127.0.0.1", tor.controlPort), 3_000)
        soTimeout = 8_000
      }

      val reader = BufferedReader(InputStreamReader(sock!!.getInputStream(), Charsets.US_ASCII))
      val writer = BufferedWriter(OutputStreamWriter(sock!!.getOutputStream(), Charsets.US_ASCII))

      writer.write("PROTOCOLINFO 1\r\n")
      writer.flush()
      val protoLines = readControlResponse(reader)
      val authLine = protoLines.firstOrNull { it.startsWith("250-AUTH ") || it.startsWith("250 AUTH ") }.orEmpty()

      if (authLine.contains("COOKIE") && authLine.contains("COOKIEFILE=\"")) {
        val path = authLine.substringAfter("COOKIEFILE=\"").substringBefore("\"")
        val cookieFile = File(path)
        require(cookieFile.exists() && cookieFile.isFile && cookieFile.length() == TOR_COOKIE_BYTES) {
          "Invalid Tor auth cookie file"
        }
        val cookieBytes = cookieFile.readBytes()
        try {
          require(cookieBytes.size == TOR_COOKIE_BYTES.toInt()) { "Unexpected Tor cookie length" }
          val hex = cookieBytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
          writer.write("AUTHENTICATE $hex\r\n")
        } finally {
          FlexMemory.zeroize(cookieBytes)
        }
      } else {
        writer.write("AUTHENTICATE \"\"\r\n")
      }
      writer.flush()
      val authResp = readControlResponse(reader)
      require(authResp.any { it.startsWith("250 ") }) { "ControlPort auth failed" }

      val savedPrivKey = loadSavedOnionPrivateKey()
      val keySpec = savedPrivKey ?: "NEW:ED25519-V3"
      writer.write("ADD_ONION $keySpec Port=$ONION_VIRTUAL_PORT,127.0.0.1:$localTcpPort\r\n")
      writer.flush()
      val onionResp = readControlResponse(reader)
      require(onionResp.any { it.startsWith("250 ") }) { "ADD_ONION failed" }

      val serviceId = onionResp
        .firstOrNull { it.startsWith("250-ServiceID=") }
        ?.substringAfter("250-ServiceID=")
        ?.trim()
        ?.lowercase()
        ?: error("No ServiceID in Tor response")
      require(ONION_V3_ID_REGEX.matches(serviceId)) { "Invalid Onion v3 ServiceID from Tor" }

      val newPrivKey = onionResp
        .firstOrNull { it.startsWith("250-PrivateKey=") }
        ?.substringAfter("250-PrivateKey=")
        ?.trim()
      if (!newPrivKey.isNullOrBlank() && newPrivKey.startsWith("ED25519-V3:")) {
        saveOnionPrivateKey(newPrivKey)
      }

      sock!!.soTimeout = 0
      controlSocket = sock
      val fullOnion = "$serviceId.onion"
      hostedOnionAddress = fullOnion
      lastControlError = null
      fullOnion
    }.onFailure { err ->
      runCatching { sock?.close() }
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
    require(
      targetHost.endsWith(".onion") &&
        targetHost.length in 22..80 &&
        targetHost.none { it.isWhitespace() || it.code < 0x20 }
    ) { "Expected valid .onion v3 address" }
    require(targetPort in 1..65535) { "Invalid Onion port ($targetPort)" }

    val tor = detectLocalTor(customSocksPort, 0)
      ?: error("Tor SOCKS5 proxy not running (ports 9050 / 9150)")

    val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort))
    val sock = Socket(proxy)
    var bEphX: FlexPqeCrypto.EphemeralX25519? = null
    var createdSession: PqeSession? = null

    try {
      // createUnresolved гарантирует резолвинг .onion строго внутри сети Tor
      sock.connect(InetSocketAddress.createUnresolved(targetHost, targetPort), 35_000)
      sock.soTimeout = 25_000
      sock.tcpNoDelay = true

      val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
      val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

      // 1. PQ_HELLO
      val sessionId = ByteBuffer.wrap(FlexPqeCrypto.randomBytes(4)).int
      bEphX = FlexPqeCrypto.generateEphemeralX25519()
      val helloTag = FlexPqeCrypto.buildHelloTag(peer.channelSecret, sessionId, bEphX.pub)
      val helloBody = ByteBuffer.allocate(4 + FlexPqeCrypto.X25519_KEY_SIZE + 16)
        .putInt(sessionId)
        .put(bEphX.pub)
        .put(helloTag)
        .array()
      writeRawFrame(out, FRAME_PQ_HELLO, helloBody)

      // 2. PQ_OFFER
      val (offerType, offerBytes) = readRawFrame(inp, MAX_HANDSHAKE_FRAME_BYTES)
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
      createdSession = encap.session
      val finishTag = FlexPqeCrypto.buildFinishTag(peer.channelSecret, sessionId, encap.kemCt)
      val finishBody = ByteBuffer.allocate(4 + encap.kemCt.size + 16)
        .putInt(sessionId)
        .put(encap.kemCt)
        .put(finishTag)
        .array()
      writeRawFrame(out, FRAME_PQ_FINISH, finishBody)

      // 4. HANDSHAKE_ACK
      val (ackType, ackCipher) = readRawFrame(inp, MAX_HANDSHAKE_FRAME_BYTES)
      require(ackType == FRAME_HANDSHAKE_ACK) { "Expected HANDSHAKE_ACK" }
      val aad = ByteBuffer.allocate(5).put(FRAME_HANDSHAKE_ACK).putInt(sessionId).array()
      val plainAck = encap.session.decryptFrame(aad, ackCipher)
        ?: error("Failed to decrypt Tor HANDSHAKE_ACK")
      require(plainAck.contentEquals("OK".toByteArray())) { "Invalid HANDSHAKE_ACK payload" }

      sock.soTimeout = 0
      val label = "${targetHost.take(16)}...onion"
      activeStreams.remove(channelId)?.closeAll()
      val stream = ActiveTorStream(channelId, label, sock, out, encap.session)
      activeStreams[channelId] = stream
      scope.launch { streamReadLoop(stream, inp) }
      label to encap.session
    } catch (t: Throwable) {
      runCatching { createdSession?.close() }
      runCatching { sock.close() }
      throw t
    } finally {
      FlexMemory.zeroize(bEphX?.priv)
    }
  }

  fun sendReliableMessage(channelId: String, data: ByteArray): Boolean {
    if (data.size > MAX_DATA_FRAME_BYTES - 64) return false
    val stream = activeStreams[channelId] ?: return false
    val aad = ByteBuffer.allocate(5).put(FRAME_DATA).putInt(stream.session.sessionId).array()
    val encrypted = runCatching { stream.session.encryptFrame(aad, data) }.getOrNull() ?: return false
    val ok = stream.sendFrame(FRAME_DATA, encrypted)
    if (!ok) {
      if (activeStreams.remove(channelId, stream)) {
        stream.closeAll()
        onPeerDisconnected(channelId, "Tor stream closed")
      }
    }
    return ok
  }

  private suspend fun acceptLoop() {
    while (running) {
      val clientSock = runCatching { serverSocket.accept() }.getOrNull() ?: break
      if (!handshakeLimiter.tryAcquire()) {
        runCatching { clientSock.close() }
        continue
      }
      scope.launch { handleIncomingTorClient(clientSock) }
    }
  }

  private suspend fun handleIncomingTorClient(sock: Socket) {
    var aEphX: FlexPqeCrypto.EphemeralX25519? = null
    var aKem: FlexPqeCrypto.EphemeralMlKem? = null
    var handedOffToReadLoop = false
    var createdSession: PqeSession? = null

    try {
      sock.soTimeout = 25_000
      sock.tcpNoDelay = true
      val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
      val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

      // Pre-auth frames strictly bounded to MAX_HANDSHAKE_FRAME_BYTES (4 KiB)
      val (helloType, helloBytes) = readRawFrame(inp, MAX_HANDSHAKE_FRAME_BYTES)
      if (helloType != FRAME_PQ_HELLO || helloBytes.size != 4 + FlexPqeCrypto.X25519_KEY_SIZE + 16) {
        return
      }
      val hbb = ByteBuffer.wrap(helloBytes)
      val sessionId = hbb.int
      val bEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { hbb.get(it) }
      val tag = ByteArray(16).also { hbb.get(it) }

      val matched = hostChannels.entries.firstOrNull { (_, secret) ->
        FlexPqeCrypto.verifyHelloTag(secret, sessionId, bEphXPub, tag)
      } ?: return
      val channelId = matched.key
      val channelSecret = matched.value

      aEphX = FlexPqeCrypto.generateEphemeralX25519()
      aKem = FlexPqeCrypto.generateEphemeralMlKem()
      val transcript = FlexPqeCrypto.offerTranscript(sessionId, bEphXPub, aEphX.pub, aKem.pub)
      val sig = FlexPqeCrypto.ed25519Sign(identity.ed25519Priv, transcript)

      val offerBody = ByteBuffer.allocate(4 + FlexPqeCrypto.X25519_KEY_SIZE + FlexPqeCrypto.MLKEM_PUB_SIZE + 64)
        .putInt(sessionId)
        .put(aEphX.pub)
        .put(aKem.pub)
        .put(sig)
        .array()
      writeRawFrame(out, FRAME_PQ_OFFER, offerBody)

      val (finType, finBytes) = readRawFrame(inp, MAX_HANDSHAKE_FRAME_BYTES)
      if (finType != FRAME_PQ_FINISH || finBytes.size != 4 + FlexPqeCrypto.MLKEM_CT_SIZE + 16) {
        return
      }
      val fbb = ByteBuffer.wrap(finBytes)
      val finSid = fbb.int
      val kemCt = ByteArray(FlexPqeCrypto.MLKEM_CT_SIZE).also { fbb.get(it) }
      val finTag = ByteArray(16).also { fbb.get(it) }
      if (finSid != sessionId || !FlexPqeCrypto.verifyFinishTag(channelSecret, sessionId, kemCt, finTag)) {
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
      createdSession = session

      val ackAad = ByteBuffer.allocate(5).put(FRAME_HANDSHAKE_ACK).putInt(sessionId).array()
      val ackCipher = session.encryptFrame(ackAad, "OK".toByteArray())
      writeRawFrame(out, FRAME_HANDSHAKE_ACK, ackCipher)

      sock.soTimeout = 0
      val label = "Tor Onion v3"
      activeStreams.remove(channelId)?.closeAll()
      val stream = ActiveTorStream(channelId, label, sock, out, session)
      activeStreams[channelId] = stream
      handedOffToReadLoop = true
      handshakeLimiter.release()

      onPeerConnected(channelId, label, session)
      streamReadLoop(stream, inp)
    } catch (_: Throwable) {
    } finally {
      FlexMemory.zeroize(aEphX?.priv, aKem?.priv)
      if (!handedOffToReadLoop) {
        handshakeLimiter.release()
        runCatching { createdSession?.close() }
        runCatching { sock.close() }
      }
    }
  }

  private fun streamReadLoop(stream: ActiveTorStream, inp: DataInputStream) {
    try {
      while (running && !stream.socket.isClosed) {
        val (type, payload) = readRawFrame(inp, MAX_DATA_FRAME_BYTES)
        stream.lastRxMs = System.currentTimeMillis()
        when (type) {
          FRAME_DATA -> {
            val aad = ByteBuffer.allocate(5).put(FRAME_DATA).putInt(stream.session.sessionId).array()
            val plain = stream.session.decryptFrame(aad, payload) ?: continue
            onMessageReceived(stream.channelId, stream.remoteLabel, plain)
          }
          FRAME_PING -> {
            if (payload.size > MAX_PING_PAYLOAD_BYTES + 32) continue
            val aad = ByteBuffer.allocate(5).put(FRAME_PING).putInt(stream.session.sessionId).array()
            val plain = stream.session.decryptFrame(aad, payload) ?: continue
            if (plain.size <= MAX_PING_PAYLOAD_BYTES) {
              val pongAad = ByteBuffer.allocate(5).put(FRAME_PONG).putInt(stream.session.sessionId).array()
              stream.sendFrame(FRAME_PONG, stream.session.encryptFrame(pongAad, plain))
            }
          }
          FRAME_PONG -> {
            if (payload.size > MAX_PING_PAYLOAD_BYTES + 32) continue
            val aad = ByteBuffer.allocate(5).put(FRAME_PONG).putInt(stream.session.sessionId).array()
            stream.session.decryptFrame(aad, payload)
          }
        }
      }
    } catch (_: Throwable) {
    } finally {
      stream.closeAll()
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
          if (activeStreams.remove(cid, stream)) {
            stream.closeAll()
            onPeerDisconnected(cid, "Tor heartbeat timeout")
          }
          continue
        }
        val aad = ByteBuffer.allocate(5).put(FRAME_PING).putInt(stream.session.sessionId).array()
        val body = ByteBuffer.allocate(8).putLong(now).array()
        val encrypted = runCatching { stream.session.encryptFrame(aad, body) }.getOrNull()
        if (encrypted == null || !stream.sendFrame(FRAME_PING, encrypted)) {
          if (activeStreams.remove(cid, stream)) {
            stream.closeAll()
            onPeerDisconnected(cid, "Tor heartbeat failed")
          }
        }
      }
    }
  }

  private fun writeRawFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
    out.writeInt(1 + payload.size)
    out.writeByte(type.toInt())
    out.write(payload)
    out.flush()
  }

  private fun readRawFrame(inp: DataInputStream, maxBytes: Int): Pair<Byte, ByteArray> {
    val totalLen = inp.readInt()
    require(totalLen in 1..maxBytes) { "Invalid Tor frame size: $totalLen (max $maxBytes)" }
    val type = inp.readByte()
    val payload = ByteArray(totalLen - 1).also { inp.readFully(it) }
    return type to payload
  }

  private fun readControlResponse(reader: BufferedReader): List<String> {
    val lines = ArrayList<String>()
    while (lines.size < MAX_CONTROL_LINES) {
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
