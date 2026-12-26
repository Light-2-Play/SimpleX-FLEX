package chat.simplex.p2p

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlin.random.Random

enum class AirCountryRegion(
  val code: String,
  val label: String,
  val flag: String
) {
  AUTO("AUTO", "Auto", "🌐"),
  NL("NL", "Netherlands", "🇳🇱"),
  DE("DE", "Germany", "🇩🇪"),
  FI("FI", "Finland", "🇫🇮"),
  GB("GB", "UK", "🇬🇧"),
  US("US", "USA", "🇺🇸"),
  SG("SG", "Singapore", "🇸🇬"),
  JP("JP", "Japan", "🇯🇵"),
  RU("RU", "Russia", "🇷🇺");

  companion object {
    fun fromCode(code: String?): AirCountryRegion =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: AUTO
  }
}

enum class AirNatType(val label: String) {
  UNKNOWN("Checking NAT..."),
  CONE("Cone NAT (Direct WAN OK)"),
  SYMMETRIC("Symmetric NAT (Burst Punch)")
}

data class StunProbeResult(
  val externalAddr: InetSocketAddress,
  val natType: AirNatType,
  val portDelta: Int
)

/**
 * Выбор и рандомизация IPv4-эндпоинтов STUN и DHT с учётом выбранной страны,
 * а также компактная реализация STUN RFC 5389 поверх основного UDP-сокета AirMessage.
 */
object AirRegionRouter {
  private val STUN_MAGIC_COOKIE = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)

  // Глобальный пул стабильных публичных STUN-серверов
  private val GLOBAL_STUN = listOf(
    "stun.cloudflare.com" to 3478,
    "stun.l.google.com" to 19302,
    "stun1.l.google.com" to 19302,
    "stun2.l.google.com" to 19302,
    "stun3.l.google.com" to 19302,
    "stun4.l.google.com" to 19302,
    "stun.nextcloud.com" to 443,
    "stun.sipnet.net" to 3478
  )

  private val EU_STUN = listOf(
    "stun.nextcloud.com" to 443,
    "stun.sipgate.net" to 3478,
    "stun.sipgate.net" to 10000,
    "stun.1und1.de" to 3478,
    "stun.gmx.net" to 3478,
    "stun.voip.blackberry.com" to 3478,
    "stun.cloudflare.com" to 3478,
    "stun.l.google.com" to 19302
  )

  private val US_STUN = listOf(
    "stun.l.google.com" to 19302,
    "stun1.l.google.com" to 19302,
    "stun.cloudflare.com" to 3478,
    "stun.stunprotocol.org" to 3478,
    "stun.freeswitch.org" to 3478,
    "stun.ekiga.net" to 3478
  )

  private val ASIA_STUN = listOf(
    "stun.cloudflare.com" to 3478,
    "stun.miwifi.com" to 3478,
    "stun.qq.com" to 3478,
    "stun.l.google.com" to 19302,
    "stun2.l.google.com" to 19302,
    "stun.nextcloud.com" to 443
  )

  private val RU_NEARBY_STUN = listOf(
    "stun.sipnet.ru" to 3478,
    "stun.sipnet.net" to 3478,
    "stun.zadarma.com" to 3478,
    "stun.nextcloud.com" to 443,
    "stun.sipgate.net" to 3478,
    "stun.cloudflare.com" to 3478,
    "stun.l.google.com" to 19302
  )

  private val DHT_BOOTSTRAPS_GLOBAL = listOf(
    "router.bittorrent.com" to 6881,
    "dht.transmissionbt.com" to 6881,
    "router.utorrent.com" to 6881,
    "dht.libtorrent.org" to 25401,
    "dht.aelitis.com" to 6881,
    "router.silotis.us" to 6881
  )

  private val DHT_BOOTSTRAPS_EU = listOf(
    "dht.libtorrent.org" to 25401,
    "dht.transmissionbt.com" to 6881,
    "router.bittorrent.com" to 6881,
    "dht.aelitis.com" to 6881,
    "router.utorrent.com" to 6881
  )

  fun stunHostPool(region: AirCountryRegion): List<Pair<String, Int>> {
    val primary = when (region) {
      AirCountryRegion.NL, AirCountryRegion.DE, AirCountryRegion.FI, AirCountryRegion.GB -> EU_STUN
      AirCountryRegion.US -> US_STUN
      AirCountryRegion.SG, AirCountryRegion.JP -> ASIA_STUN
      AirCountryRegion.RU -> RU_NEARBY_STUN
      AirCountryRegion.AUTO -> GLOBAL_STUN
    }
    return (primary.shuffled(Random) + GLOBAL_STUN.shuffled(Random))
      .distinctBy { "${it.first}:${it.second}" }
  }

  fun dhtHostPool(region: AirCountryRegion): List<Pair<String, Int>> {
    val primary = when (region) {
      AirCountryRegion.NL, AirCountryRegion.DE, AirCountryRegion.FI, AirCountryRegion.GB, AirCountryRegion.RU ->
        DHT_BOOTSTRAPS_EU
      else -> DHT_BOOTSTRAPS_GLOBAL
    }
    return (primary.shuffled(Random) + DHT_BOOTSTRAPS_GLOBAL.shuffled(Random))
      .distinctBy { "${it.first}:${it.second}" }
  }

  /**
   * Резолвит хосты в конкретные IPv4-адреса и перемешивает их (рандомизация IP внутри выбранной страны/региона).
   */
  fun resolveRandomizedStunEndpoints(region: AirCountryRegion, limit: Int = 5): List<InetSocketAddress> =
    resolvePoolToRandomizedIpv4(stunHostPool(region), limit)

  fun resolveRandomizedDhtEndpoints(region: AirCountryRegion, limit: Int = 8): List<InetSocketAddress> =
    resolvePoolToRandomizedIpv4(dhtHostPool(region), limit)

  private fun resolvePoolToRandomizedIpv4(
    pool: List<Pair<String, Int>>,
    limit: Int
  ): List<InetSocketAddress> {
    val resolved = ArrayList<InetSocketAddress>(limit * 2)
    val seen = HashSet<String>()
    for ((host, port) in pool) {
      if (resolved.size >= limit * 2) break
      runCatching {
        val ips = InetAddress.getAllByName(host)
          .filterIsInstance<Inet4Address>()
          .shuffled(Random)
          .take(2)
        for (ip in ips) {
          val key = "${ip.hostAddress}:$port"
          if (seen.add(key)) {
            resolved.add(InetSocketAddress(ip, port))
          }
        }
      }
    }
    return resolved.shuffled(Random).take(limit)
  }

  /**
   * Формирует 20-байтный STUN Binding Request (RFC 5389).
   * Возвращает пару (txIdHexKey, packetBytes).
   */
  fun buildStunBindingRequest(): Pair<String, ByteArray> {
    val txId = FlexPqeCrypto.randomBytes(12)
    val pkt = ByteBuffer.allocate(20)
      .putShort(0x0001) // Binding Request
      .putShort(0x0000) // Length = 0
      .put(STUN_MAGIC_COOKIE)
      .put(txId)
      .array()
    return txIdKey(txId) to pkt
  }

  fun isStunBindingResponse(raw: ByteArray, len: Int): Boolean =
    len >= 20 &&
      raw[0] == 0x01.toByte() &&
      raw[1] == 0x01.toByte() &&
      raw[4] == STUN_MAGIC_COOKIE[0] &&
      raw[5] == STUN_MAGIC_COOKIE[1] &&
      raw[6] == STUN_MAGIC_COOKIE[2] &&
      raw[7] == STUN_MAGIC_COOKIE[3]

  fun parseStunBindingResponse(raw: ByteArray, len: Int): Pair<String, InetSocketAddress>? {
    if (!isStunBindingResponse(raw, len)) return null
    val txKey = txIdKey(raw.copyOfRange(8, 20))
    var xorMapped: InetSocketAddress? = null
    var plainMapped: InetSocketAddress? = null

    var pos = 20
    while (pos + 4 <= len) {
      val attrType = ((raw[pos].toInt() and 0xFF) shl 8) or (raw[pos + 1].toInt() and 0xFF)
      val attrLen = ((raw[pos + 2].toInt() and 0xFF) shl 8) or (raw[pos + 3].toInt() and 0xFF)
      val valStart = pos + 4
      if (valStart + attrLen > len) break

      if (attrType == 0x0020 && attrLen >= 8 && raw[valStart + 1] == 0x01.toByte()) {
        val xPort = ((raw[valStart + 2].toInt() and 0xFF) shl 8) or (raw[valStart + 3].toInt() and 0xFF)
        val port = xPort xor 0x2112
        val ipBytes = ByteArray(4) { i ->
          (raw[valStart + 4 + i].toInt() xor STUN_MAGIC_COOKIE[i].toInt()).toByte()
        }
        if (port in 1..65535) {
          xorMapped = InetSocketAddress(InetAddress.getByAddress(ipBytes), port)
        }
      } else if (attrType == 0x0001 && attrLen >= 8 && raw[valStart + 1] == 0x01.toByte()) {
        val port = ((raw[valStart + 2].toInt() and 0xFF) shl 8) or (raw[valStart + 3].toInt() and 0xFF)
        val ipBytes = raw.copyOfRange(valStart + 4, valStart + 8)
        if (port in 1..65535) {
          plainMapped = InetSocketAddress(InetAddress.getByAddress(ipBytes), port)
        }
      }

      pos = valStart + ((attrLen + 3) and 3.inv())
    }

    val addr = xorMapped ?: plainMapped ?: return null
    return txKey to addr
  }

  private fun txIdKey(txId: ByteArray): String =
    txId.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
