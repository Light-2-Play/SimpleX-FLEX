package chat.simplex.p2p

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.*
import java.nio.ByteBuffer
import java.util.Locale

enum class EndpointKind(val wireByte: Byte) {
  WAN_DIRECT(1),
  LAN_DIRECT(2),
  RELAY(3);

  companion object {
    fun fromWire(b: Byte): EndpointKind =
      entries.firstOrNull { it.wireByte == b } ?: WAN_DIRECT
  }
}

data class ExternalEndpoint(
  val addr: InetSocketAddress,
  val kind: EndpointKind
)

data class MappedPort(
  val externalAddr: InetSocketAddress,
  val protocol: String
)

object AirPortMapper {

  /**
   * Пытается автоматически открыть внешний UDP-порт на роутере:
   * сначала через быстрый NAT-PMP (OpenWrt/GL.iNet/MikroTik/Apple), затем через UPnP IGD.
   */
  suspend fun mapUdpPort(localPort: Int, leaseSeconds: Int = 3600): MappedPort? =
    withContext(Dispatchers.IO) {
      if (localPort !in 1..65535) return@withContext null
      tryNatPmp(localPort, leaseSeconds) ?: tryUpnpIgd(localPort, leaseSeconds)
    }

  fun detectLocalLanIpv4Addresses(): List<Inet4Address> = runCatching {
    val result = ArrayList<Inet4Address>()
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptyList()
    while (interfaces.hasMoreElements()) {
      val nif = interfaces.nextElement()
      if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
      val name = nif.name.lowercase(Locale.US)
      if (name.startsWith("docker") || name.startsWith("veth") || name.startsWith("br-")) continue
      val addrs = nif.inetAddresses
      while (addrs.hasMoreElements()) {
        val addr = addrs.nextElement()
        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
          result.add(addr)
        }
      }
    }
    result.sortedByDescending { it.isSiteLocalAddress }
  }.getOrDefault(emptyList())

  /**
   * Собирает глобальные маршрутизируемые IPv6-адреса (2000::/3) для прямого P2P без NAT.
   */
  fun detectGlobalIpv6Addresses(): List<Inet6Address> = runCatching {
    val result = ArrayList<Inet6Address>()
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptyList()
    while (interfaces.hasMoreElements()) {
      val nif = interfaces.nextElement()
      if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
      val addrs = nif.inetAddresses
      while (addrs.hasMoreElements()) {
        val addr = addrs.nextElement()
        if (addr is Inet6Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && !addr.isMulticastAddress) {
          val b0 = addr.address[0].toInt() and 0xFF
          if ((b0 and 0xE0) == 0x20) {
            result.add(addr)
          }
        }
      }
    }
    result
  }.getOrDefault(emptyList())

  // --- NAT-PMP (RFC 6886) ---

  private fun tryNatPmp(localPort: Int, leaseSeconds: Int): MappedPort? {
    val gateways = guessLanGateways()
    for (gw in gateways) {
      val mapped = runCatching {
        DatagramSocket(0).use { sock ->
          sock.soTimeout = 450

          // 1. Запрос внешнего IPv4
          val ipReq = byteArrayOf(0x00, 0x00)
          sock.send(DatagramPacket(ipReq, ipReq.size, gw, 5351))
          val ipRespBuf = ByteArray(16)
          val ipRespPkt = DatagramPacket(ipRespBuf, ipRespBuf.size)
          sock.receive(ipRespPkt)
          if (ipRespPkt.length < 12 || ipRespBuf[1] != 128.toByte()) return@use null
          val ipResultCode = ((ipRespBuf[2].toInt() and 0xFF) shl 8) or (ipRespBuf[3].toInt() and 0xFF)
          if (ipResultCode != 0) return@use null
          val extIp = InetAddress.getByAddress(ipRespBuf.copyOfRange(8, 12))

          // 2. Запрос UDP-маппинга
          val mapReq = ByteBuffer.allocate(12)
            .put(0x00.toByte()) // version 0
            .put(0x01.toByte()) // opcode 1 = map UDP
            .putShort(0)
            .putShort(localPort.toShort())
            .putShort(localPort.toShort())
            .putInt(leaseSeconds)
            .array()
          sock.send(DatagramPacket(mapReq, mapReq.size, gw, 5351))
          val mapRespBuf = ByteArray(20)
          val mapRespPkt = DatagramPacket(mapRespBuf, mapRespBuf.size)
          sock.receive(mapRespPkt)
          if (mapRespPkt.length < 16 || mapRespBuf[1] != 129.toByte()) return@use null
          val mapResultCode = ((mapRespBuf[2].toInt() and 0xFF) shl 8) or (mapRespBuf[3].toInt() and 0xFF)
          if (mapResultCode != 0) return@use null
          val extPort = ((mapRespBuf[10].toInt() and 0xFF) shl 8) or (mapRespBuf[11].toInt() and 0xFF)
          if (extPort !in 1..65535) return@use null

          MappedPort(InetSocketAddress(extIp, extPort), "NAT-PMP")
        }
      }.getOrNull()
      if (mapped != null) return mapped
    }
    return null
  }

  private fun guessLanGateways(): List<InetAddress> {
    val out = LinkedHashSet<InetAddress>()
    for (ip in detectLocalLanIpv4Addresses()) {
      if (!ip.isSiteLocalAddress) continue
      val b = ip.address.copyOf()
      b[3] = 1
      runCatching { out.add(InetAddress.getByAddress(b.copyOf())) }
      b[3] = 254.toByte()
      runCatching { out.add(InetAddress.getByAddress(b.copyOf())) }
    }
    return out.toList()
  }

  // --- UPnP IGD (SSDP + SOAP AddPortMapping) ---

  private fun tryUpnpIgd(localPort: Int, leaseSeconds: Int): MappedPort? {
    val localIp = detectLocalLanIpv4Addresses().firstOrNull { it.isSiteLocalAddress }?.hostAddress ?: return null
    val locationUrl = discoverUpnpLocation() ?: return null

    return runCatching {
      val xml = httpGet(locationUrl) ?: return@runCatching null
      val serviceRegex = Regex(
        """<serviceType>\s*(urn:schemas-upnp-org:service:WAN(?:IP|PPP)Connection:\d+)\s*</serviceType>.*?<controlURL>\s*([^<\s]+)\s*</controlURL>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
      )
      val match = serviceRegex.find(xml) ?: return@runCatching null
      val serviceType = match.groupValues[1].trim()
      val controlPath = match.groupValues[2].trim()
      val controlUrl = URL(URL(locationUrl), controlPath).toString()

      // 1. AddPortMapping
      val addBody = """
        <?xml version="1.0"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:AddPortMapping xmlns:u="$serviceType">
              <NewRemoteHost></NewRemoteHost>
              <NewExternalPort>$localPort</NewExternalPort>
              <NewProtocol>UDP</NewProtocol>
              <NewInternalPort>$localPort</NewInternalPort>
              <NewInternalClient>$localIp</NewInternalClient>
              <NewEnabled>1</NewEnabled>
              <NewPortMappingDescription>AirMessage P2P</NewPortMappingDescription>
              <NewLeaseDuration>$leaseSeconds</NewLeaseDuration>
            </u:AddPortMapping>
          </s:Body>
        </s:Envelope>
      """.trimIndent()
      if (!soapPost(controlUrl, "$serviceType#AddPortMapping", addBody).first) {
        return@runCatching null
      }

      // 2. GetExternalIPAddress
      val ipBody = """
        <?xml version="1.0"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:GetExternalIPAddress xmlns:u="$serviceType"></u:GetExternalIPAddress>
          </s:Body>
        </s:Envelope>
      """.trimIndent()
      val (ok, respXml) = soapPost(controlUrl, "$serviceType#GetExternalIPAddress", ipBody)
      if (!ok || respXml == null) return@runCatching null

      val extIpStr = Regex("""<NewExternalIPAddress>\s*([^<\s]+)\s*</NewExternalIPAddress>""", RegexOption.IGNORE_CASE)
        .find(respXml)?.groupValues?.get(1)?.trim() ?: return@runCatching null
      val extIp = InetAddress.getByName(extIpStr)
      if (extIp !is Inet4Address || extIp.isSiteLocalAddress || extIp.isLoopbackAddress) return@runCatching null

      MappedPort(InetSocketAddress(extIp, localPort), "UPnP")
    }.getOrNull()
  }

  private fun discoverUpnpLocation(): String? = runCatching {
    val targets = listOf(
      "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
      "urn:schemas-upnp-org:service:WANIPConnection:1",
      "urn:schemas-upnp-org:service:WANPPPConnection:1"
    )
    val ssdpAddr = InetAddress.getByName("239.255.255.250")
    DatagramSocket(0).use { sock ->
      sock.soTimeout = 700
      for (st in targets) {
        val req = (
          "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 1\r\n" +
            "ST: $st\r\n\r\n"
          ).toByteArray(Charsets.US_ASCII)
        sock.send(DatagramPacket(req, req.size, ssdpAddr, 1900))
      }

      val buf = ByteArray(2048)
      val deadline = System.currentTimeMillis() + 1200L
      while (System.currentTimeMillis() < deadline) {
        val pkt = DatagramPacket(buf, buf.size)
        val ok = runCatching { sock.receive(pkt); true }.getOrDefault(false)
        if (!ok) break
        val text = String(buf, 0, pkt.length, Charsets.US_ASCII)
        val loc = Regex("""(?im)^LOCATION:\s*(\S+)""").find(text)?.groupValues?.get(1)?.trim()
        if (!loc.isNullOrBlank()) return@use loc
      }
      null
    }
  }.getOrNull()

  private fun httpGet(urlStr: String): String? = runCatching {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      connectTimeout = 1500
      readTimeout = 1500
    }
    try {
      if (conn.responseCode !in 200..299) null
      else conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
      conn.disconnect()
    }
  }.getOrNull()

  private fun soapPost(urlStr: String, soapAction: String, xmlBody: String): Pair<Boolean, String?> = runCatching {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 1500
      readTimeout = 1500
      setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
      setRequestProperty("SOAPACTION", "\"$soapAction\"")
    }
    try {
      conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
      val code = conn.responseCode
      val resp = runCatching { conn.inputStream.bufferedReader().use { it.readText() } }.getOrNull()
      (code in 200..299) to resp
    } finally {
      conn.disconnect()
    }
  }.getOrDefault(false to null)
}
