package chat.simplex.p2p

import kotlinx.coroutines.delay
import java.net.InetAddress
import java.net.InetSocketAddress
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
    "dht.libtorrent.org" to 25401
  )

  fun exportKnownNodes(maxNodes: Int = 128): ByteArray {
    val valid = knownNodes.values
      .filter { it.id.size == 20 && it.addr.address.address.size == 4 && it.addr.port in 1..65535 }
      .take(maxNodes)
    val buf = ByteBuffer.allocate(valid.size * 26)
    for (n in valid) {
      buf.put(n.id)
      buf.put(n.addr.address.address)
      buf.putShort(n.addr.port.toShort())
    }
    return buf.array()
  }

  fun importKnownNodes(raw: ByteArray) {
    parseCompactNodes(raw).forEach { n ->
      if (knownNodes.size < 256) knownNodes.putIfAbsent(addrKey(n.addr), n)
    }
  }

  /**
   * Peer B publishes its own encrypted external IP:port to a shared rendezvous slot
   * so Peer A can punch back simultaneously through NAT.
   */
  suspend fun publishRendezvous(peer: FlexPqeCrypto.PeerInvite): InetSocketAddress? {
    val (rvPub, rvPriv) = FlexPqeCrypto.deriveRendezvousEd25519(peer.dhtSecret)
    val epochHour = System.currentTimeMillis() / 3_600_000L
    val salt = FlexPqeCrypto.deriveHourlySalt(peer.dhtSecret, epochHour)
    val target = FlexPqeCrypto.sha1(rvPub, salt)

    val (_, closestNodes) = lookup(target, rounds = 4)
    val ext = observedExternalAddr ?: return null

    val plain = ByteBuffer.allocate(4 + 2 + 8)
      .put(ext.address.address.copyOf(4))
      .putShort(ext.port.toShort())
      .putLong(System.currentTimeMillis() / 1000L)
      .array()
    val encryptedV = FlexPqeCrypto.encryptBeacon(peer.dhtSecret, salt, plain)

    val seq = System.currentTimeMillis() / 1000L
    val sig = FlexPqeCrypto.ed25519Sign(rvPriv, buildBep44SignBuffer(salt, seq, encryptedV))

    for (node in closestNodes) {
      val token = node.token ?: continue
      val putPacket = Bencode.encode(
        mapOf(
          "t" to FlexPqeCrypto.randomBytes(2),
          "y" to "q",
          "q" to "put",
          "a" to mapOf(
            "id" to selfNodeId,
            "k" to rvPub,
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
    return ext
  }

  /**
   * Peer A checks the rendezvous slot for Peer B's external IP:port to punch back.
   */
  suspend fun pollRendezvous(self: FlexPqeCrypto.NodeIdentity): InetSocketAddress? {
    val (rvPub, _) = FlexPqeCrypto.deriveRendezvousEd25519(self.dhtSecret)
    val nowHour = System.currentTimeMillis() / 3_600_000L
    for (hour in listOf(nowHour, nowHour - 1L)) {
      val salt = FlexPqeCrypto.deriveHourlySalt(self.dhtSecret, hour)
      val target = FlexPqeCrypto.sha1(rvPub, salt)
      val (item, _) = lookup(target, rounds = 3)
      if (item == null) continue

      val signBuf = buildBep44SignBuffer(salt, item.seq, item.v)
      if (!FlexPqeCrypto.ed25519Verify(rvPub, signBuf, item.sig)) continue
      val plain = FlexPqeCrypto.decryptBeacon(self.dhtSecret, salt, item.v) ?: continue
      if (plain.size < 14) continue

      val buf = ByteBuffer.wrap(plain)
      val ipBytes = ByteArray(4).also { buf.get(it) }
      val port = buf.short.toInt() and 0xFFFF
      val tsSec = buf.long
      val ageSec = (System.currentTimeMillis() / 1000L) - tsSec
      if (port in 1..65535 && ageSec in -120L..900L) {
        return InetSocketAddress(InetAddress.getByAddress(ipBytes), port)
      }
    }
    return null
  }

  
  data class DhtNode(val id: ByteArray, val addr: InetSocketAddress, var token: ByteArray? = null)
  data class Bep44Item(val k: ByteArray, val seq: Long, val sig: ByteArray, val v: ByteArray)

  private val knownNodes = ConcurrentHashMap<String, DhtNode>()
  private val pendingQueries = ConcurrentHashMap<String, (Map<String, Any>) -> Unit>()

  @Volatile var observedExternalAddr: InetSocketAddress? = null
    private set

  fun onIncomingDhtPacket(raw: ByteArray, length: Int) {
    @Suppress("UNCHECKED_CAST")
    val msg = Bencode.decode(raw, length) as? Map<String, Any> ?: return

    // External IP:port reported by DHT nodes (6 bytes: IPv4 + port) — replaces STUN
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

  suspend fun lookup(
    target: ByteArray,
    rounds: Int = 4
  ): Pair<Bep44Item?, List<DhtNode>> {
    val queried = ConcurrentHashMap.newKeySet<String>()
    val candidates = ConcurrentHashMap<String, DhtNode>()
    val withTokens = ConcurrentHashMap<String, DhtNode>()
    var bestItem: Bep44Item? = null

    if (knownNodes.isEmpty()) {
      for ((host, port) in bootstrapHosts) {
        runCatching {
          val addr = InetSocketAddress(InetAddress.getByName(host), port)
          candidates[addrKey(addr)] = DhtNode(ByteArray(20), addr)
        }
      }
    } else {
      candidates.putAll(knownNodes)
    }

    repeat(rounds) {
      val batch = candidates.values
        .filter { queried.add(addrKey(it.addr)) }
        .sortedBy { xorDistanceKey(it.id, target) }
        .take(8)

      if (batch.isEmpty()) return@repeat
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
            knownNodes[addrKey(node.addr)] = updated
          }

          val compactNodes = r["nodes"] as? ByteArray
          if (compactNodes != null) {
            parseCompactNodes(compactNodes).forEach { n ->
              candidates.putIfAbsent(addrKey(n.addr), n)
              if (knownNodes.size < 256) knownNodes.putIfAbsent(addrKey(n.addr), n)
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

      delay(650L)
      // Clean up unanswered queries from this round to avoid unbounded map growth
      roundTxKeys.forEach { pendingQueries.remove(it) }
    }

    val closest = withTokens.values.sortedBy { xorDistanceKey(it.id, target) }.take(8)
    return bestItem to closest
  }

  suspend fun publishBeacon(identity: FlexPqeCrypto.NodeIdentity): InetSocketAddress? {
    val epochHour = System.currentTimeMillis() / 3_600_000L
    val salt = FlexPqeCrypto.deriveHourlySalt(identity.dhtSecret, epochHour)
    val target = FlexPqeCrypto.sha1(identity.ed25519Pub, salt)

    val (_, closestNodes) = lookup(target, rounds = 4)
    val ext = observedExternalAddr ?: return null

    val plain = ByteBuffer.allocate(4 + 2 + 8)
      .put(ext.address.address.copyOf(4))
      .putShort(ext.port.toShort())
      .putLong(System.currentTimeMillis() / 1000L)
      .array()
    val encryptedV = FlexPqeCrypto.encryptBeacon(identity.dhtSecret, salt, plain)

    val seq = System.currentTimeMillis() / 1000L
    val signBuf = buildBep44SignBuffer(salt, seq, encryptedV)
    val sig = FlexPqeCrypto.ed25519Sign(identity.ed25519Priv, signBuf)

    for (node in closestNodes) {
      val token = node.token ?: continue
      val putPacket = Bencode.encode(
        mapOf(
          "t" to FlexPqeCrypto.randomBytes(2),
          "y" to "q",
          "q" to "put",
          "a" to mapOf(
            "id" to selfNodeId,
            "k" to identity.ed25519Pub,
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
    return ext
  }

  suspend fun resolvePeerBeacon(peer: FlexPqeCrypto.PeerInvite): InetSocketAddress? {
    val nowHour = System.currentTimeMillis() / 3_600_000L
    for (hour in listOf(nowHour, nowHour - 1L)) {
      val salt = FlexPqeCrypto.deriveHourlySalt(peer.dhtSecret, hour)
      val target = FlexPqeCrypto.sha1(peer.ed25519Pub, salt)
      val (item, _) = lookup(target, rounds = 4)
      if (item == null) continue

      val signBuf = buildBep44SignBuffer(salt, item.seq, item.v)
      if (!FlexPqeCrypto.ed25519Verify(peer.ed25519Pub, signBuf, item.sig)) continue
      val plain = FlexPqeCrypto.decryptBeacon(peer.dhtSecret, salt, item.v) ?: continue
      if (plain.size < 14) continue

      val buf = ByteBuffer.wrap(plain)
      val ipBytes = ByteArray(4).also { buf.get(it) }
      val port = buf.short.toInt() and 0xFFFF
      if (port in 1..65535) {
        return InetSocketAddress(InetAddress.getByAddress(ipBytes), port)
      }
    }
    return null
  }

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

  private fun addrKey(a: InetSocketAddress): String = "${a.address.hostAddress}:${a.port}"

  private fun xorDistanceKey(a: ByteArray, b: ByteArray): String {
    val sb = StringBuilder(40)
    for (i in 0 until 20) {
      val d = (a[i].toInt() xor b[i].toInt()) and 0xFF
      sb.append(String.format(Locale.US, "%02x", d))
    }
    return sb.toString()
  }
}
