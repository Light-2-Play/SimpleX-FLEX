package chat.simplex.p2p

import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class Bep44DhtClient(
  private val sendUdp: (InetSocketAddress, ByteArray) -> Unit
) {
  private val selfNodeId = FlexPqeCrypto.randomBytes(20)
  private val bootstrapHosts = listOf(
    "router.bittorrent.com" to 6881,
    "dht.transmissionbt.com" to 6881,
    "router.utorrent.com" to 6881,
    "dht.libtorrent.org" to 25401,
    "dht.aelitis.com" to 6881
  )

  data class DhtNode(val id: ByteArray, val addr: InetSocketAddress, var token: ByteArray? = null)
  data class Bep44Item(val k: ByteArray, val seq: Long, val sig: ByteArray, val v: ByteArray)

  private val knownNodes = ConcurrentHashMap<String, DhtNode>()
  private val pendingQueries = ConcurrentHashMap<String, (Map<String, Any>) -> Unit>()

  @Volatile var observedExternalAddr: InetSocketAddress? = null
    private set

  fun onIncomingDhtPacket(raw: ByteArray, length: Int) {
    @Suppress("UNCHECKED_CAST")
    val msg = Bencode.decode(raw, length) as? Map<String, Any> ?: return

    val ipField = msg["ip"] as? ByteArray
    if (ipField != null && ipField.size == 6) {
      val ip = InetAddress.getByAddress(ipField.copyOfRange(0, 4))
      val port = ((ipField[4].toInt() and 0xFF) shl 8) or (ipField[5].toInt() and 0xFF)
      if (port in 1..65535) observedExternalAddr = InetSocketAddress(ip, port)
    }

    val y = (msg["y"] as? ByteArray)?.toString(Charsets.US_ASCII)
    if (y == "r") {
      val t = (msg["t"] as? ByteArray)?.toString(Charsets.ISO_8859_1) ?: return
      @Suppress("UNCHECKED_CAST")
      val r = msg["r"] as? Map<String, Any> ?: return
      pendingQueries.remove(t)?.invoke(r)
    }
  }

  fun exportKnownNodes(maxNodes: Int = 128): ByteArray {
    val valid = knownNodes.values
      .filter { it.id.size == 20 && it.addr.address?.address?.size == 4 && it.addr.port in 1..65535 }
      .take(maxNodes)
    val buf = ByteBuffer.allocate(valid.size * 26)
    for (n in valid) {
      val ipBytes = n.addr.address?.address ?: continue
      buf.put(n.id)
      buf.put(ipBytes)
      buf.putShort(n.addr.port.toShort())
    }
    return buf.array()
  }

  fun importKnownNodes(raw: ByteArray) {
    parseCompactNodes(raw).forEach { n ->
      if (knownNodes.size < 512) knownNodes.putIfAbsent(addrKey(n.addr), n)
    }
  }

  private suspend fun ensureBootstrapped(target: ByteArray) {
    if (knownNodes.size >= 24 && observedExternalAddr != null) return

    val seeds = ArrayList<InetSocketAddress>()
    for ((host, port) in bootstrapHosts) {
      runCatching {
        InetAddress.getAllByName(host)
          .filterIsInstance<Inet4Address>()
          .forEach { ip -> seeds.add(InetSocketAddress(ip, port)) }
      }
    }
    if (seeds.isEmpty()) return

    val txKeys = ArrayList<String>()
    repeat(2) { attempt ->
      val queryTarget = if (attempt == 0) target else selfNodeId
      for (seed in seeds) {
        val txId = FlexPqeCrypto.randomBytes(2)
        val txKey = txId.toString(Charsets.ISO_8859_1)
        txKeys.add(txKey)

        val packet = Bencode.encode(
          mapOf(
            "t" to txId,
            "y" to "q",
            "q" to "find_node",
            "a" to mapOf("id" to selfNodeId, "target" to queryTarget)
          )
        )
        pendingQueries[txKey] = { r ->
          val compactNodes = r["nodes"] as? ByteArray
          if (compactNodes != null) {
            parseCompactNodes(compactNodes).forEach { n ->
              if (knownNodes.size < 512) knownNodes.putIfAbsent(addrKey(n.addr), n)
            }
          }
        }
        sendUdp(seed, packet)
      }
      delay(750L)
      if (knownNodes.size >= 24 && observedExternalAddr != null) return@repeat
    }
    txKeys.forEach { pendingQueries.remove(it) }
  }

  suspend fun lookup(
    target: ByteArray,
    rounds: Int = 10,
    stopOnItem: Boolean = false
  ): Pair<Bep44Item?, List<DhtNode>> {
    ensureBootstrapped(target)

    val queried = ConcurrentHashMap.newKeySet<String>()
    val candidates = ConcurrentHashMap<String, DhtNode>()
    val withTokens = ConcurrentHashMap<String, DhtNode>()
    @Volatile var bestItem: Bep44Item? = null

    candidates.putAll(knownNodes)
    if (candidates.isEmpty()) {
      for ((host, port) in bootstrapHosts) {
        runCatching {
          InetAddress.getAllByName(host)
            .filterIsInstance<Inet4Address>()
            .forEach { ip ->
              val addr = InetSocketAddress(ip, port)
              candidates[addrKey(addr)] = DhtNode(ByteArray(20), addr)
            }
        }
      }
    }

    var staleRounds = 0
    var bestDist = "f".repeat(40)

    for (round in 0 until rounds) {
      val batch = candidates.values
        .filter { queried.add(addrKey(it.addr)) }
        .sortedBy { xorDistanceKey(it.id, target) }
        .take(12)

      if (batch.isEmpty()) break
      val roundTxKeys = ArrayList<String>(batch.size)

      for (node in batch) {
        val txId = FlexPqeCrypto.randomBytes(2)
        val txKey = txId.toString(Charsets.ISO_8859_1)
        roundTxKeys.add(txKey)

        val packet = Bencode.encode(
          mapOf(
            "t" to txId,
            "y" to "q",
            "q" to "get",
            "a" to mapOf("id" to selfNodeId, "target" to target)
          )
        )
        pendingQueries[txKey] = { r ->
          val rid = r["id"] as? ByteArray
          val token = r["token"] as? ByteArray
          if (rid != null && rid.size == 20 && token != null) {
            val updated = DhtNode(rid, node.addr, token)
            withTokens[addrKey(node.addr)] = updated
            if (knownNodes.size < 512) knownNodes[addrKey(node.addr)] = updated
          }

          val compactNodes = r["nodes"] as? ByteArray
          if (compactNodes != null) {
            parseCompactNodes(compactNodes).forEach { n ->
              candidates.putIfAbsent(addrKey(n.addr), n)
              if (knownNodes.size < 512) knownNodes.putIfAbsent(addrKey(n.addr), n)
            }
          }

          val v = r["v"] as? ByteArray
          val k = r["k"] as? ByteArray
          val sig = r["sig"] as? ByteArray
          val seq = r["seq"] as? Long
          if (v != null && k != null && sig != null && seq != null) {
            val prev = bestItem
            if (prev == null || seq > prev.seq) {
              bestItem = Bep44Item(k, seq, sig, v)
            }
          }
        }
        sendUdp(node.addr, packet)
      }

      delay(550L)
      roundTxKeys.forEach { pendingQueries.remove(it) }

      if (stopOnItem && bestItem != null) break

      val curClosest = withTokens.values.minOfOrNull { xorDistanceKey(it.id, target) }
      if (curClosest != null && curClosest < bestDist) {
        bestDist = curClosest
        staleRounds = 0
      } else if (round >= 4) {
        staleRounds++
        if (staleRounds >= 2 && withTokens.size >= 16) break
      }
    }

    val closest = withTokens.values.sortedBy { xorDistanceKey(it.id, target) }.take(20)
    return bestItem to closest
  }

  suspend fun publishBeacon(
    ed25519Pub: ByteArray,
    ed25519Priv: ByteArray,
    dhtSecret: ByteArray,
    localUdpPort: Int = 0
  ): InetSocketAddress? {
    val epochHour = System.currentTimeMillis() / 3_600_000L
    val salt = FlexPqeCrypto.deriveHourlySalt(dhtSecret, epochHour)
    val target = FlexPqeCrypto.sha1(ed25519Pub, salt)

    val (_, closestNodes) = lookup(target, rounds = 10, stopOnItem = false)
    val ext = observedExternalAddr ?: return null
    val extIpBytes = ext.address?.address ?: return null
    if (extIpBytes.size != 4) return null

    val lanIpBytes = detectLocalLanIpv4()?.address ?: ByteArray(4)
    val lanPort = if (lanIpBytes.any { it != 0.toByte() } && localUdpPort in 1..65535) localUdpPort else 0

    // 20 bytes: extIp(4) + extPort(2) + tsSec(8) + lanIp(4) + lanPort(2)
    val plain = ByteBuffer.allocate(20)
      .put(extIpBytes)
      .putShort(ext.port.toShort())
      .putLong(System.currentTimeMillis() / 1000L)
      .put(lanIpBytes)
      .putShort(lanPort.toShort())
      .array()
    val encryptedV = FlexPqeCrypto.encryptBeacon(dhtSecret, salt, plain)

    val seq = System.currentTimeMillis() / 1000L
    val sig = FlexPqeCrypto.ed25519Sign(ed25519Priv, buildBep44SignBuffer(salt, seq, encryptedV))

    repeat(2) { pass ->
      for (node in closestNodes) {
        val token = node.token ?: continue
        val putPacket = Bencode.encode(
          mapOf(
            "t" to FlexPqeCrypto.randomBytes(2),
            "y" to "q",
            "q" to "put",
            "a" to mapOf(
              "id" to selfNodeId,
              "k" to ed25519Pub,
              "salt" to salt,
              "seq" to seq,
              "sig" to sig,
              "token" to token,
              "v" to encryptedV
            )
          )
        )
        sendUdp(node.addr, putPacket)
      }
      if (pass == 0) delay(250L)
    }
    return ext
  }

  suspend fun resolvePeerEndpoints(
    ed25519Pub: ByteArray,
    dhtSecret: ByteArray
  ): List<InetSocketAddress> {
    val nowHour = System.currentTimeMillis() / 3_600_000L
    for (hour in listOf(nowHour, nowHour - 1L)) {
      val salt = FlexPqeCrypto.deriveHourlySalt(dhtSecret, hour)
      val target = FlexPqeCrypto.sha1(ed25519Pub, salt)
      val (item, _) = lookup(target, rounds = 10, stopOnItem = true)
      if (item == null) continue

      val signBuf = buildBep44SignBuffer(salt, item.seq, item.v)
      if (!FlexPqeCrypto.ed25519Verify(ed25519Pub, signBuf, item.sig)) continue
      val plain = FlexPqeCrypto.decryptBeacon(dhtSecret, salt, item.v) ?: continue
      val endpoints = parseBeaconEndpoints(plain, maxAgeSec = null)
      if (endpoints.isNotEmpty()) return endpoints
    }
    return emptyList()
  }

  suspend fun resolvePeerBeacon(
    ed25519Pub: ByteArray,
    dhtSecret: ByteArray
  ): InetSocketAddress? = resolvePeerEndpoints(ed25519Pub, dhtSecret).firstOrNull()

  suspend fun publishRendezvous(dhtSecret: ByteArray, localUdpPort: Int = 0): InetSocketAddress? {
    val (rvPub, rvPriv) = FlexPqeCrypto.deriveRendezvousEd25519(dhtSecret)
    return publishBeacon(rvPub, rvPriv, dhtSecret, localUdpPort)
  }

  suspend fun pollRendezvousEndpoints(dhtSecret: ByteArray): List<InetSocketAddress> {
    val (rvPub, _) = FlexPqeCrypto.deriveRendezvousEd25519(dhtSecret)
    val nowHour = System.currentTimeMillis() / 3_600_000L
    for (hour in listOf(nowHour, nowHour - 1L)) {
      val salt = FlexPqeCrypto.deriveHourlySalt(dhtSecret, hour)
      val target = FlexPqeCrypto.sha1(rvPub, salt)
      val (item, _) = lookup(target, rounds = 8, stopOnItem = true)
      if (item == null) continue

      val signBuf = buildBep44SignBuffer(salt, item.seq, item.v)
      if (!FlexPqeCrypto.ed25519Verify(rvPub, signBuf, item.sig)) continue
      val plain = FlexPqeCrypto.decryptBeacon(dhtSecret, salt, item.v) ?: continue
      val endpoints = parseBeaconEndpoints(plain, maxAgeSec = 900L)
      if (endpoints.isNotEmpty()) return endpoints
    }
    return emptyList()
  }

  suspend fun pollRendezvous(dhtSecret: ByteArray): InetSocketAddress? =
    pollRendezvousEndpoints(dhtSecret).firstOrNull()

  private fun parseBeaconEndpoints(plain: ByteArray, maxAgeSec: Long?): List<InetSocketAddress> {
    if (plain.size < 14) return emptyList()
    val buf = ByteBuffer.wrap(plain)
    val extIpBytes = ByteArray(4).also { buf.get(it) }
    val extPort = buf.short.toInt() and 0xFFFF
    val tsSec = buf.long
    if (maxAgeSec != null) {
      val ageSec = (System.currentTimeMillis() / 1000L) - tsSec
      if (ageSec !in -120L..maxAgeSec) return emptyList()
    }

    val result = ArrayList<InetSocketAddress>(2)
    if (plain.size >= 20) {
      val lanIpBytes = ByteArray(4).also { buf.get(it) }
      val lanPort = buf.short.toInt() and 0xFFFF
      if (lanPort in 1..65535 && lanIpBytes.any { it != 0.toByte() }) {
        runCatching { result.add(InetSocketAddress(InetAddress.getByAddress(lanIpBytes), lanPort)) }
      }
    }
    if (extPort in 1..65535 && extIpBytes.any { it != 0.toByte() }) {
      val extAddr = runCatching { InetSocketAddress(InetAddress.getByAddress(extIpBytes), extPort) }.getOrNull()
      if (extAddr != null && result.none { addrKey(it) == addrKey(extAddr) }) {
        result.add(extAddr)
      }
    }
    return result
  }

  private fun detectLocalLanIpv4(): Inet4Address? = runCatching {
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
    var fallback: Inet4Address? = null
    while (interfaces.hasMoreElements()) {
      val nif = interfaces.nextElement()
      if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
      val name = nif.name.lowercase(Locale.US)
      if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("wg") || name.startsWith("docker") || name.startsWith("veth")) continue
      val addrs = nif.inetAddresses
      while (addrs.hasMoreElements()) {
        val addr = addrs.nextElement()
        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
          if (addr.isSiteLocalAddress) return@runCatching addr
          if (fallback == null) fallback = addr
        }
      }
    }
    fallback
  }.getOrNull()

  private fun buildBep44SignBuffer(salt: ByteArray, seq: Long, v: ByteArray): ByteArray {
    val parts = listOf(
      "4:salt".toByteArray(Charsets.US_ASCII),
      Bencode.encode(salt),
      "3:seqi${seq}e1:v".toByteArray(Charsets.US_ASCII),
      Bencode.encode(v)
    )
    val total = parts.sumOf { it.size }
    val out = ByteArray(total)
    var off = 0
    for (p in parts) {
      System.arraycopy(p, 0, out, off, p.size)
      off += p.size
    }
    return out
  }

  private fun parseCompactNodes(raw: ByteArray): List<DhtNode> {
    val res = ArrayList<DhtNode>(raw.size / 26)
    var i = 0
    while (i + 26 <= raw.size) {
      val id = raw.copyOfRange(i, i + 20)
      val ip = InetAddress.getByAddress(raw.copyOfRange(i + 20, i + 24))
      val port = ((raw[i + 24].toInt() and 0xFF) shl 8) or (raw[i + 25].toInt() and 0xFF)
      if (port in 1..65535) res.add(DhtNode(id, InetSocketAddress(ip, port)))
      i += 26
    }
    return res
  }

  private fun addrKey(a: InetSocketAddress): String {
    val host = a.address?.hostAddress ?: a.hostString
    return "$host:${a.port}"
  }

  private fun xorDistanceKey(a: ByteArray, b: ByteArray): String {
    val sb = StringBuilder(40)
    for (i in 0 until 20) {
      val d = (a[i].toInt() xor b[i].toInt()) and 0xFF
      sb.append(String.format(Locale.US, "%02x", d))
    }
    return sb.toString()
  }
}
