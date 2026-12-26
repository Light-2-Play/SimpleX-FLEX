package chat.simplex.p2p

import kotlinx.coroutines.*
import java.net.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class FlexUdpTransport(
  private val identity: FlexPqeCrypto.NodeIdentity,
  bindPort: Int = 0,
  private val regionProvider: () -> AirCountryRegion = { AirCountryRegion.AUTO },
  private val onPeerConnected: (channelId: String, from: InetSocketAddress, session: PqeSession) -> Unit = { _, _, _ -> },
  private val onPeerDisconnected: (channelId: String, reason: String) -> Unit = { _, _ -> },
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
    private const val TYPE_PING: Byte = 0xCA.toByte()
    private const val TYPE_PONG: Byte = 0xCB.toByte()

    // Встроенный слепой AirRelay (пересылает только зашифрованные ML-KEM-768 фреймы по 16-байтному тегу)
    private const val TYPE_RELAY_REGISTER: Byte = 0xCC.toByte()
    private const val TYPE_RELAY_SEND: Byte = 0xCD.toByte()
    private const val TYPE_RELAY_OK: Byte = 0xCE.toByte()
    private const val TYPE_RELAY_DELIVER: Byte = 0xCF.toByte()

    private const val KEM_PUB_HALF = FlexPqeCrypto.MLKEM_PUB_SIZE / 2
    private const val KEM_CT_HALF = FlexPqeCrypto.MLKEM_CT_SIZE / 2
    private const val MAX_CHUNK_BYTES = 820
    private const val SESSION_IDLE_TIMEOUT_MS = 26_000L
    private const val RELAY_PEER_TTL_MS = 120_000L

    private const val LAN_DISCOVERY_PORT = 41827
    private val LAN_PROBE_MAGIC = byteArrayOf('A'.code.toByte(), 'M'.code.toByte(), 'L'.code.toByte(), 'D'.code.toByte())
    private val LAN_REPLY_MAGIC = byteArrayOf('A'.code.toByte(), 'M'.code.toByte(), 'L'.code.toByte(), 'R'.code.toByte())
  }

  private class PeerRoute(
    val addr: InetSocketAddress,
    val relayTag: ByteArray? = null
  ) {
    val isRelayed: Boolean get() = relayTag != null
  }

  private data class ActiveChannelSession(
    val channelId: String,
    @Volatile var route: PeerRoute,
    val session: PqeSession,
    @Volatile var lastRxMs: Long = System.currentTimeMillis()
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
    val offerReady: CompletableDeferred<Triple<PeerRoute, ByteArray, ByteArray>> = CompletableDeferred(),
    val ackReady: CompletableDeferred<Boolean> = CompletableDeferred(),
    @Volatile var respondedRoute: PeerRoute? = null,
    @Volatile var aEphXPub: ByteArray? = null,
    @Volatile var kemPubPart1: ByteArray? = null,
    @Volatile var kemPubPart2: ByteArray? = null,
    @Volatile var offerSig: ByteArray? = null
  )

  // 1. Чистый P2P-сокет: только STUN, AirRelay и P2P-пакеты (DHT его НЕ трогает и не сдвигает NAT-порт!)
  private val p2pSocket = DatagramSocket(bindPort).apply {
    soTimeout = 0
    receiveBufferSize = 256 * 1024
  }
  // 2. Отдельный DHT-сокет: берёт на себя сотни UDP-запросов Kademlia
  private val dhtSocket = DatagramSocket(0).apply {
    soTimeout = 0
    receiveBufferSize = 256 * 1024
  }

  val localPort: Int get() = p2pSocket.localPort

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  val dht = Bep44DhtClient(regionProvider) { addr, bytes -> sendDhtRaw(addr, bytes) }

  private val hostChannels = ConcurrentHashMap<String, ByteArray>()
  private val sessionsById = ConcurrentHashMap<Int, ActiveChannelSession>()
  private val sessionIdByChannel = ConcurrentHashMap<String, Int>()
  private val pendingResponders = ConcurrentHashMap<Int, PendingResponder>()
  private val pendingInitiators = ConcurrentHashMap<Int, PendingInitiator>()
  private val pendingChunkAcks = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()
  private val pendingStun = ConcurrentHashMap<String, CompletableDeferred<InetSocketAddress>>()
  private val incomingAssemblies = ConcurrentHashMap<Long, MutableMap<Int, ByteArray>>()
  private val msgIdGen = AtomicInteger(1)

  // Встроенный слепой ретранслятор: channelTagHex -> (peerAddrKey -> (addr, lastSeenMs))
  private val blindRelayTable = ConcurrentHashMap<String, ConcurrentHashMap<String, Pair<InetSocketAddress, Long>>>()
  private val configuredRelays = ConcurrentHashMap.newKeySet<InetSocketAddress>()
  private val customExternalEndpoints = ConcurrentHashMap.newKeySet<InetSocketAddress>()

  @Volatile var allowBlindRelay: Boolean = true
  @Volatile var lastStunProbe: StunProbeResult? = null
    private set
  @Volatile var lastMappedPort: MappedPort? = null
    private set

  @Volatile private var lanSocket: DatagramSocket? = null
  @Volatile private var running = false

  fun start() {
    if (running) return
    running = true
    scope.launch { p2pReceiveLoop() }
    scope.launch { dhtReceiveLoop() }
    scope.launch { keepAliveLoop() }
    scope.launch { lanResponderLoop() }
  }

  fun stop() {
    running = false
    runCatching { p2pSocket.close() }
    runCatching { dhtSocket.close() }
    runCatching { lanSocket?.close() }
    scope.cancel()
  }

  fun registerHostChannel(channelId: String, dhtSecret: ByteArray) {
    hostChannels[channelId] = dhtSecret
    registerChannelOnRelays(dhtSecret)
  }

  fun unregisterHostChannel(channelId: String) {
    hostChannels.remove(channelId)
    dropSession(channelId, notify = false)
  }

  fun setRelayEndpoints(endpoints: List<InetSocketAddress>) {
    configuredRelays.clear()
    configuredRelays.addAll(endpoints)
    hostChannels.values.forEach { registerChannelOnRelays(it) }
  }

  fun setCustomExternalEndpoints(endpoints: List<InetSocketAddress>) {
    customExternalEndpoints.clear()
    customExternalEndpoints.addAll(endpoints)
  }

  fun dropSession(channelId: String, notify: Boolean = false, reason: String = "Disconnected") {
    val oldSid = sessionIdByChannel.remove(channelId)
    if (oldSid != null) {
      sessionsById.remove(oldSid)
      if (notify) onPeerDisconnected(channelId, reason)
    }
  }

  fun hasActiveSession(channelId: String): Boolean {
    val sid = sessionIdByChannel[channelId] ?: return false
    val active = sessionsById[sid] ?: return false
    return (System.currentTimeMillis() - active.lastRxMs) <= SESSION_IDLE_TIMEOUT_MS
  }

  fun isChannelRelayed(channelId: String): Boolean =
    sessionIdByChannel[channelId]?.let { sessionsById[it]?.route?.isRelayed } == true

  fun getSessionTranscriptHash(channelId: String): ByteArray? =
    sessionIdByChannel[channelId]?.let { sessionsById[it]?.session?.transcriptHash }

  fun deriveRelayTag(dhtSecret: ByteArray): ByteArray =
    FlexPqeCrypto.hmacSha256(dhtSecret, "airmsg-relay-tag-v3".toByteArray(Charsets.US_ASCII)).copyOf(16)

  fun registerChannelOnRelays(dhtSecret: ByteArray) {
    if (configuredRelays.isEmpty()) return
    val tag = deriveRelayTag(dhtSecret)
    val pkt = byteArrayOf(TYPE_RELAY_REGISTER) + tag
    configuredRelays.forEach { relay -> sendP2pRaw(relay, pkt) }
  }

  /**
   * Собирает ВСЕ реальные внешние и локальные эндпоинты этого узла:
   * 1) UPnP / NAT-PMP внешний IPv4:port;
   * 2) Чистый STUN внешний IPv4:port с p2pSocket;
   * 3) Глобальные IPv6 (без NAT);
   * 4) Дополнительные внешние IP хоста;
   * 5) LAN IPv4;
   * 6) Подключённые внешние AirRelay-узлы (в том числе из других стран).
   */
  suspend fun collectSelfEndpoints(tryRouterPortMap: Boolean): Pair<List<ExternalEndpoint>, Int> {
    val endpoints = ArrayList<ExternalEndpoint>()
    val seen = HashSet<String>()
    fun addUnique(addr: InetSocketAddress, kind: EndpointKind) {
      val ip = addr.address ?: return
      if (addr.port !in 1..65535) return
      val key = "${kind.wireByte}:${ip.hostAddress}:${addr.port}"
      if (seen.add(key)) endpoints.add(ExternalEndpoint(addr, kind))
    }

    val stunDeferred = scope.async { probeExternalViaStun() }
    val mapDeferred = if (tryRouterPortMap) {
      scope.async { AirPortMapper.mapUdpPort(localPort, leaseSeconds = 3600) }
    } else null

    val mapped = mapDeferred?.await()
    if (mapped != null) {
      lastMappedPort = mapped
      addUnique(mapped.externalAddr, EndpointKind.WAN_DIRECT)
    }

    val stun = stunDeferred.await()
    if (stun != null) {
      addUnique(stun.externalAddr, EndpointKind.WAN_DIRECT)
    }

    // Глобальные IPv6 (прямое подключение между 4G и Wi-Fi без NAT)
    AirPortMapper.detectGlobalIpv6Addresses().take(2).forEach { ipv6 ->
      addUnique(InetSocketAddress(ipv6, localPort), EndpointKind.WAN_DIRECT)
    }

    // Пользовательские внешние эндпоинты хоста
    customExternalEndpoints.forEach { addUnique(it, EndpointKind.WAN_DIRECT) }

    // Локальные LAN IPv4
    AirPortMapper.detectLocalLanIpv4Addresses().take(3).forEach { lanIp ->
      addUnique(InetSocketAddress(lanIp, localPort), EndpointKind.LAN_DIRECT)
    }

    // Внешние ретрансляторы AirRelay (пробивают двойной Symmetric CGNAT)
    configuredRelays.forEach { relay ->
      addUnique(relay, EndpointKind.RELAY)
    }

    val effectiveDelta = if (mapped != null) 0 else (stun?.portDelta ?: 0)
    return endpoints to effectiveDelta
  }

  /**
   * Чистая STUN-проба с выделенного p2pSocket (не загрязняется DHT-трафиком).
   */
  suspend fun probeExternalViaStun(): StunProbeResult? = withContext(Dispatchers.IO) {
    val endpoints = AirRegionRouter.resolveRandomizedStunEndpoints(regionProvider(), limit = 4)
    if (endpoints.isEmpty()) return@withContext null

    val mappedList = ArrayList<InetSocketAddress>(2)
    // Пробиваем только 2 STUN-сервера, чтобы минимально расходовать счётчик портов на Symmetric NAT
    for (stunAddr in endpoints.take(2)) {
      val (txKey, pkt) = AirRegionRouter.buildStunBindingRequest()
      val def = CompletableDeferred<InetSocketAddress>()
      pendingStun[txKey] = def
      var mapped: InetSocketAddress? = null
      repeat(2) {
        sendP2pRaw(stunAddr, pkt)
        mapped = withTimeoutOrNull(750L) { def.await() }
        if (mapped != null) return@repeat
      }
      pendingStun.remove(txKey)
      mapped?.let { mappedList.add(it) }
    }

    if (mappedList.isEmpty()) return@withContext null
    val primary = mappedList.last()
    dht.setExternalAddrHint(primary)

    val distinctPorts = mappedList.map { it.port }.distinct()
    val natType: AirNatType
    val portDelta: Int
    if (distinctPorts.size <= 1) {
      natType = AirNatType.CONE
      portDelta = 0
    } else {
      natType = AirNatType.SYMMETRIC
      val rawDelta = mappedList.last().port - mappedList.first().port
      portDelta = if (abs(rawDelta) in 1..32) rawDelta else 1
    }

    StunProbeResult(primary, natType, portDelta).also { lastStunProbe = it }
  }

  fun punch(addr: InetSocketAddress) {
    sendP2pRaw(addr, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(24))
  }

  suspend fun punchBurst(endpoint: ExternalEndpoint, dhtSecret: ByteArray, natPortDelta: Int = 0) {
    if (endpoint.kind == EndpointKind.RELAY) {
      val tag = deriveRelayTag(dhtSecret)
      sendP2pRaw(endpoint.addr, byteArrayOf(TYPE_RELAY_REGISTER) + tag)
      return
    }
    val targets = expandPortTargets(endpoint.addr, natPortDelta)
    repeat(3) {
      for (t in targets) punch(t)
      delay(80L)
    }
  }

  private fun expandPortTargets(addr: InetSocketAddress, natPortDelta: Int): List<InetSocketAddress> {
    val ip = addr.address ?: return listOf(addr)
    val base = addr.port
    val out = LinkedHashSet<InetSocketAddress>()
    out.add(addr)
    if (natPortDelta != 0 && ip is Inet4Address && !ip.isSiteLocalAddress) {
      val step = natPortDelta.coerceIn(-16, 16)
      for (k in 1..8) {
        val p = base + step * k
        if (p in 1..65535) out.add(InetSocketAddress(ip, p))
      }
      for (off in listOf(-3, -2, -1, 1, 2, 3)) {
        val p = base + off
        if (p in 1..65535) out.add(InetSocketAddress(ip, p))
      }
    }
    return out.toList()
  }

  suspend fun discoverPeerOnLan(dhtSecret: ByteArray, timeoutMs: Long = 1300L): InetSocketAddress? =
    withContext(Dispatchers.IO) {
      runCatching {
        val probeSock = DatagramSocket(0).apply {
          broadcast = true
          soTimeout = 350
        }
        probeSock.use { sock ->
          val nonce = FlexPqeCrypto.randomBytes(16)
          val tag = FlexPqeCrypto.hmacSha256(dhtSecret, "lan-probe".toByteArray() + nonce).copyOf(16)
          val probe = LAN_PROBE_MAGIC + nonce + tag
          val targets = collectLanBroadcastTargets()
          val deadline = System.currentTimeMillis() + timeoutMs
          val buf = ByteArray(128)
          var lastSend = 0L

          while (System.currentTimeMillis() < deadline && isActive) {
            val now = System.currentTimeMillis()
            if (now - lastSend >= 350L) {
              for (bcast in targets) {
                runCatching { sock.send(DatagramPacket(probe, probe.size, bcast, LAN_DISCOVERY_PORT)) }
              }
              lastSend = now
            }
            val pkt = DatagramPacket(buf, buf.size)
            val received = runCatching { sock.receive(pkt); true }.getOrDefault(false)
            if (!received || pkt.length != 4 + 16 + 2 + 16) continue
            if (!buf.copyOfRange(0, 4).contentEquals(LAN_REPLY_MAGIC)) continue
            val rNonce = buf.copyOfRange(4, 20)
            if (!rNonce.contentEquals(nonce)) continue
            val hostPort = ((buf[20].toInt() and 0xFF) shl 8) or (buf[21].toInt() and 0xFF)
            val rTag = buf.copyOfRange(22, 38)
            val expectedTag = FlexPqeCrypto.hmacSha256(
              dhtSecret,
              "lan-reply".toByteArray() + nonce + buf.copyOfRange(20, 22)
            ).copyOf(16)
            if (hostPort in 1..65535 && MessageDigest.isEqual(rTag, expectedTag)) {
              return@withContext InetSocketAddress(pkt.address, hostPort)
            }
          }
          null
        }
      }.getOrNull()
    }

  suspend fun connectAny(
    channelId: String,
    peer: FlexPqeCrypto.AirInvite,
    candidates: List<ExternalEndpoint>,
    peerNatPortDelta: Int = 0
  ): Pair<InetSocketAddress, PqeSession> {
    val relayTag = deriveRelayTag(peer.dhtSecret)
    val directRoutes = ArrayList<PeerRoute>()
    val relayRoutes = ArrayList<PeerRoute>()
    val seenDirect = HashSet<String>()
    val seenRelays = HashSet<String>()

    for (ep in candidates) {
      if (ep.kind == EndpointKind.RELAY) {
        val k = addrKey(ep.addr)
        if (seenRelays.add(k)) relayRoutes.add(PeerRoute(ep.addr, relayTag))
      } else {
        for (target in expandPortTargets(ep.addr, peerNatPortDelta)) {
          val k = addrKey(target)
          if (seenDirect.add(k)) directRoutes.add(PeerRoute(target, null))
        }
      }
    }
    // Добавляем и локально настроенные реле как запасной путь
    configuredRelays.forEach { relay ->
      val k = addrKey(relay)
      if (seenRelays.add(k)) relayRoutes.add(PeerRoute(relay, relayTag))
    }

    require(directRoutes.isNotEmpty() || relayRoutes.isNotEmpty()) { "No target endpoints" }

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

    var offerTriple: Triple<PeerRoute, ByteArray, ByteArray>? = null
    for (attempt in 0 until 14) {
      // Прямой пробив по всем WAN / IPv6 / LAN адресам
      for (r in directRoutes) {
        punch(r.addr)
        sendToRoute(r, helloPacket)
      }
      // Начиная со 2-й попытки (или сразу, если прямых нет) подключаем AirRelay параллельно
      if (relayRoutes.isNotEmpty() && (attempt >= 1 || directRoutes.isEmpty())) {
        val regPkt = byteArrayOf(TYPE_RELAY_REGISTER) + relayTag
        for (rr in relayRoutes) {
          sendP2pRaw(rr.addr, regPkt)
          sendToRoute(rr, helloPacket)
        }
      }
      offerTriple = withTimeoutOrNull(720L) { initState.offerReady.await() }
      if (offerTriple != null) break
    }
    if (offerTriple == null) {
      pendingInitiators.remove(sessionId)
      val desc = candidates.take(2).joinToString(", ") { addrKey(it.addr) }
      error("No AirMessage PQE offer from $desc")
    }

    val (activeRoute, aEphXPub, aKemPub) = offerTriple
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

    sessionIdByChannel[channelId]?.let { oldSid ->
      if (oldSid != sessionId) sessionsById.remove(oldSid)
    }
    val active = ActiveChannelSession(channelId, activeRoute, encap.session)
    sessionsById[sessionId] = active
    sessionIdByChannel[channelId] = sessionId

    var acked = false
    for (attempt in 0 until 8) {
      sendToRoute(activeRoute, fin1)
      sendToRoute(activeRoute, fin2)
      if (withTimeoutOrNull(650L) { initState.ackReady.await() } == true) {
        acked = true
        break
      }
    }
    pendingInitiators.remove(sessionId)
    if (!acked) {
      sessionsById.remove(sessionId)
      if (sessionIdByChannel[channelId] == sessionId) sessionIdByChannel.remove(channelId)
      error("AirMessage PQE handshake ACK timed out")
    }
    active.lastRxMs = System.currentTimeMillis()
    return activeRoute.addr to encap.session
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
        sendToRoute(active.route, packet)
        if (withTimeoutOrNull(450L) { ackDef.await() } == true) {
          delivered = true
          return@repeat
        }
      }
      pendingChunkAcks.remove(ackKey)
      if (!delivered) {
        dropSession(channelId, notify = true, reason = "Delivery timeout")
        return false
      }
    }
    return true
  }

  private fun lanResponderLoop() {
    val sock = runCatching {
      DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        bind(InetSocketAddress(LAN_DISCOVERY_PORT))
      }
    }.getOrNull() ?: return
    lanSocket = sock

    val buf = ByteArray(128)
    while (running) {
      try {
        val pkt = DatagramPacket(buf, buf.size)
        sock.receive(pkt)
        if (pkt.length != 4 + 16 + 16) continue
        if (!buf.copyOfRange(0, 4).contentEquals(LAN_PROBE_MAGIC)) continue
        val nonce = buf.copyOfRange(4, 20)
        val tag = buf.copyOfRange(20, 36)

        val matchedSecret = hostChannels.values.firstOrNull { secret ->
          val expected = FlexPqeCrypto.hmacSha256(secret, "lan-probe".toByteArray() + nonce).copyOf(16)
          MessageDigest.isEqual(tag, expected)
        } ?: continue

        val portBytes = byteArrayOf(((localPort ushr 8) and 0xFF).toByte(), (localPort and 0xFF).toByte())
        val replyTag = FlexPqeCrypto.hmacSha256(
          matchedSecret,
          "lan-reply".toByteArray() + nonce + portBytes
        ).copyOf(16)
        val reply = LAN_REPLY_MAGIC + nonce + portBytes + replyTag
        runCatching { sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port)) }
      } catch (_: Throwable) {
        if (!running) break
      }
    }
  }

  private fun collectLanBroadcastTargets(): List<InetAddress> {
    val out = LinkedHashSet<InetAddress>()
    runCatching {
      val interfaces = NetworkInterface.getNetworkInterfaces()
      while (interfaces != null && interfaces.hasMoreElements()) {
        val nif = interfaces.nextElement()
        if (!nif.isUp || nif.isLoopback) continue
        for (ia in nif.interfaceAddresses) {
          val bcast = ia.broadcast
          if (bcast is Inet4Address) out.add(bcast)
        }
      }
    }
    runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
    return out.toList()
  }

  private suspend fun keepAliveLoop() {
    var cycle = 0
    while (running) {
      delay(8_000L)
      cycle++
      val now = System.currentTimeMillis()
      val snapshot = sessionsById.entries.toList()
      for ((sid, active) in snapshot) {
        if (now - active.lastRxMs > SESSION_IDLE_TIMEOUT_MS) {
          if (sessionsById.remove(sid, active)) {
            if (sessionIdByChannel[active.channelId] == sid) {
              sessionIdByChannel.remove(active.channelId)
            }
            onPeerDisconnected(active.channelId, "Peer unreachable (timeout)")
          }
          continue
        }
        val aad = ByteBuffer.allocate(5).put(TYPE_PING).putInt(sid).array()
        val body = ByteBuffer.allocate(8).putLong(now).array()
        sendToRoute(active.route, aad + active.session.encryptFrame(aad, body))
      }

      // Каждые 16 сек продлеваем регистрацию хост-каналов на AirRelay и чистим устаревшие relay-слоты
      if (cycle % 2 == 0) {
        hostChannels.values.forEach { registerChannelOnRelays(it) }
        pruneBlindRelayTable(now)
      }
    }
  }

  private fun p2pReceiveLoop() {
    val buf = ByteArray(2048)
    while (running) {
      try {
        val pkt = DatagramPacket(buf, buf.size)
        p2pSocket.receive(pkt)
        val len = pkt.length
        if (len <= 0) continue

        when {
          AirRegionRouter.isStunBindingResponse(buf, len) -> {
            AirRegionRouter.parseStunBindingResponse(buf, len)?.let { (txKey, mappedAddr) ->
              dht.setExternalAddrHint(mappedAddr)
              pendingStun.remove(txKey)?.complete(mappedAddr)
            }
          }
          buf[0] == TYPE_RELAY_REGISTER && len == 17 -> {
            if (allowBlindRelay) {
              val from = InetSocketAddress(pkt.address, pkt.port)
              val tag = buf.copyOfRange(1, 17)
              registerBlindRelayPeer(tag, from)
              sendP2pRaw(from, byteArrayOf(TYPE_RELAY_OK) + tag)
            }
          }
          buf[0] == TYPE_RELAY_SEND && len > 17 -> {
            if (allowBlindRelay) {
              val from = InetSocketAddress(pkt.address, pkt.port)
              val tag = buf.copyOfRange(1, 17)
              val inner = buf.copyOfRange(17, len)
              forwardBlindRelayPacket(tag, from, inner)
            }
          }
          buf[0] == TYPE_RELAY_DELIVER && len > 17 -> {
            val relayAddr = InetSocketAddress(pkt.address, pkt.port)
            val tag = buf.copyOfRange(1, 17)
            val inner = buf.copyOfRange(17, len)
            if (inner.isNotEmpty() && inner[0] != TYPE_RELAY_DELIVER && inner[0] != TYPE_RELAY_SEND && inner[0] != TYPE_RELAY_REGISTER) {
              handleTransportPacket(PeerRoute(relayAddr, tag), inner)
            }
          }
          buf[0] == TYPE_RELAY_OK -> {
            // Подтверждение регистрации на AirRelay
          }
          else -> {
            val from = InetSocketAddress(pkt.address, pkt.port)
            handleTransportPacket(PeerRoute(from, null), buf.copyOf(len))
          }
        }
      } catch (_: Throwable) {
        if (!running) break
      }
    }
  }

  private fun dhtReceiveLoop() {
    val buf = ByteArray(2048)
    while (running) {
      try {
        val pkt = DatagramPacket(buf, buf.size)
        dhtSocket.receive(pkt)
        val len = pkt.length
        if (len > 0 && buf[0] == 'd'.code.toByte()) {
          dht.onIncomingDhtPacket(buf.copyOf(len), len)
        }
      } catch (_: Throwable) {
        if (!running) break
      }
    }
  }

  private fun registerBlindRelayPeer(tag: ByteArray, from: InetSocketAddress) {
    if (blindRelayTable.size > 256) return
    val tagKey = hexKey(tag)
    val peers = blindRelayTable.computeIfAbsent(tagKey) { ConcurrentHashMap() }
    if (peers.size < 8 || peers.containsKey(addrKey(from))) {
      peers[addrKey(from)] = from to System.currentTimeMillis()
    }
  }

  private fun forwardBlindRelayPacket(tag: ByteArray, from: InetSocketAddress, inner: ByteArray) {
    val tagKey = hexKey(tag)
    val peers = blindRelayTable.computeIfAbsent(tagKey) { ConcurrentHashMap() }
    val fromKey = addrKey(from)
    val now = System.currentTimeMillis()
    if (peers.size < 8 || peers.containsKey(fromKey)) {
      peers[fromKey] = from to now
    }
    val outPkt = byteArrayOf(TYPE_RELAY_DELIVER) + tag + inner
    for ((k, entry) in peers) {
      if (k != fromKey && (now - entry.second) <= RELAY_PEER_TTL_MS) {
        sendP2pRaw(entry.first, outPkt)
      }
    }
  }

  private fun pruneBlindRelayTable(now: Long) {
    for ((tagKey, peers) in blindRelayTable) {
      peers.entries.removeIf { (_, entry) -> now - entry.second > RELAY_PEER_TTL_MS }
      if (peers.isEmpty()) blindRelayTable.remove(tagKey)
    }
  }

  private fun handleTransportPacket(from: PeerRoute, pkt: ByteArray) {
    when (pkt[0]) {
      TYPE_PUNCH -> {
        if (!from.isRelayed && pkt.size > 20) {
          sendP2pRaw(from.addr, byteArrayOf(TYPE_PUNCH) + FlexPqeCrypto.randomBytes(12))
        }
      }

      TYPE_PING -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        active.route = from
        active.lastRxMs = System.currentTimeMillis()
        val pongAad = ByteBuffer.allocate(5).put(TYPE_PONG).putInt(sessionId).array()
        sendToRoute(from, pongAad + active.session.encryptFrame(pongAad, plain))
      }

      TYPE_PONG -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        val aad = pkt.copyOfRange(0, 5)
        active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        active.route = from
        active.lastRxMs = System.currentTimeMillis()
      }

      TYPE_PQ_HELLO -> {
        if (pkt.size != 1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + 16) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val bEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { bb.get(it) }
        val tag = ByteArray(16).also { bb.get(it) }

        val existing = pendingResponders[sessionId]
        if (existing != null) {
          sendToRoute(from, existing.offer1Packet)
          sendToRoute(from, existing.offer2Packet)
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
        sendToRoute(from, offer1)
        sendToRoute(from, offer2)
      }

      TYPE_PQ_OFFER_1 -> {
        if (pkt.size != 1 + 4 + FlexPqeCrypto.X25519_KEY_SIZE + KEM_PUB_HALF) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val st = pendingInitiators[sessionId] ?: return
        st.respondedRoute = from
        st.aEphXPub = ByteArray(FlexPqeCrypto.X25519_KEY_SIZE).also { bb.get(it) }
        st.kemPubPart1 = ByteArray(KEM_PUB_HALF).also { bb.get(it) }
        tryCompleteOfferOnInitiator(sessionId, st)
      }

      TYPE_PQ_OFFER_2 -> {
        if (pkt.size != 1 + 4 + KEM_PUB_HALF + 64) return
        val bb = ByteBuffer.wrap(pkt, 1, pkt.size - 1)
        val sessionId = bb.int
        val st = pendingInitiators[sessionId] ?: return
        st.respondedRoute = from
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
          existing.route = from
          existing.lastRxMs = System.currentTimeMillis()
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
          existing.route = from
          existing.lastRxMs = System.currentTimeMillis()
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
          active.route = from
          active.lastRxMs = System.currentTimeMillis()
          pendingInitiators[sessionId]?.ackReady?.complete(true)
        }
      }

      TYPE_DATA -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return

        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.size < 9) return

        active.route = from
        active.lastRxMs = System.currentTimeMillis()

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
        sendToRoute(from, ackAad + active.session.encryptFrame(ackAad, ackBody))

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
          onMessageReceived(active.channelId, from.addr, full)
        }
      }

      TYPE_ACK -> {
        if (pkt.size < 5) return
        val sessionId = ByteBuffer.wrap(pkt, 1, 4).int
        val active = sessionsById[sessionId] ?: return
        val aad = pkt.copyOfRange(0, 5)
        val plain = active.session.decryptFrame(aad, pkt.copyOfRange(5, pkt.size)) ?: return
        if (plain.size != 6) return
        active.route = from
        active.lastRxMs = System.currentTimeMillis()
        val bb = ByteBuffer.wrap(plain)
        val msgId = bb.int
        val chunkIdx = bb.short.toInt() and 0xFFFF
        val ackKey = (msgId.toLong() shl 16) or (chunkIdx.toLong() and 0xFFFF)
        pendingChunkAcks.remove(ackKey)?.complete(true)
      }
    }
  }

  private fun tryCompleteOfferOnInitiator(sessionId: Int, st: PendingInitiator) {
    val route = st.respondedRoute ?: return
    val aEphX = st.aEphXPub ?: return
    val p1 = st.kemPubPart1 ?: return
    val p2 = st.kemPubPart2 ?: return
    val sig = st.offerSig ?: return
    val fullKemPub = p1 + p2
    val transcript = FlexPqeCrypto.offerTranscript(sessionId, st.bEphX.pub, aEphX, fullKemPub)
    if (!FlexPqeCrypto.ed25519Verify(st.peer.ed25519Pub, transcript, sig)) return
    st.offerReady.complete(Triple(route, aEphX, fullKemPub))
  }

  private fun tryCompleteFinishOnResponder(
    from: PeerRoute,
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
      aKemPub = resp.aKem.pub,
      aKemPriv = resp.aKem.priv,
      kemCt = fullCt
    )
    resp.aKem.priv.fill(0)

    sessionIdByChannel[resp.channelId]?.let { oldSid ->
      if (oldSid != sessionId) sessionsById.remove(oldSid)
    }

    sessionsById[sessionId] = ActiveChannelSession(resp.channelId, from, session)
    sessionIdByChannel[resp.channelId] = sessionId
    sendHandshakeAck(from, session)
    onPeerConnected(resp.channelId, from.addr, session)
  }

  private fun sendHandshakeAck(to: PeerRoute, session: PqeSession) {
    val aad = ByteBuffer.allocate(5).put(TYPE_HANDSHAKE_ACK).putInt(session.sessionId).array()
    sendToRoute(to, aad + session.encryptFrame(aad, "OK".toByteArray()))
  }

  private fun sendToRoute(route: PeerRoute, bytes: ByteArray) {
    val tag = route.relayTag
    if (tag != null) {
      sendP2pRaw(route.addr, byteArrayOf(TYPE_RELAY_SEND) + tag + bytes)
    } else {
      sendP2pRaw(route.addr, bytes)
    }
  }

  private fun sendP2pRaw(addr: InetSocketAddress, bytes: ByteArray) {
    runCatching { p2pSocket.send(DatagramPacket(bytes, bytes.size, addr)) }
  }

  private fun sendDhtRaw(addr: InetSocketAddress, bytes: ByteArray) {
    runCatching { dhtSocket.send(DatagramPacket(bytes, bytes.size, addr)) }
  }

  private fun addrKey(a: InetSocketAddress): String =
    "${a.address?.hostAddress ?: a.hostString}:${a.port}"

  private fun hexKey(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
