package chat.simplex.common.platform

import java.io.EOFException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class BlockingType(
  val shortCode: String,
  val displayName: String,
  val isWhitelist: Boolean
) {
  OFFLINE("OFF", "Offline", false),
  OPEN("OPEN", "No Blocking", false),
  BLACKLIST_DPI("BL", "Blacklist (DPI)", false),
  WHITELIST_SNI("WL-SNI", "Whitelist (SNI)", true),
  WHITELIST_CIDR("WL-CIDR", "Whitelist (CIDR)", true)
}

enum class ProbeOutcome {
  OK,
  TLS_SERVER_ALERT, // Remote server replied with TLS alert -> packet bypassed DPI
  DNS_BLOCKED,      // Unresolvable or poisoned to bogon/localhost
  TCP_TIMEOUT,      // Likely L3/L4 IP/CIDR drop
  TCP_RST,          // Active TCP reset
  TLS_TIMEOUT,      // Classic DPI silent drop after ClientHello
  TLS_RST,          // Classic DPI RST injection after ClientHello
  ERROR
}

data class HostProbeResult(
  val host: String,
  val sniUsed: String,
  val resolvedIp: String?,
  val tcpOk: Boolean,
  val tcpRttMs: Int,
  val tlsPassedDpi: Boolean,
  val totalRttMs: Int,
  val outcome: ProbeOutcome
)

data class BlockingDiagnosis(
  val countryCode: String,
  val type: BlockingType,
  val confidencePercent: Int,
  val domesticPassed: Int,
  val domesticTotal: Int,
  val neutralPassed: Int,
  val neutralTotal: Int,
  val censoredPassed: Int,
  val censoredTotal: Int,
  val foreignTcpPassed: Int,
  val foreignTcpTotal: Int,
  val sniSpoofPassed: Int,
  val sniSpoofTotal: Int,
  val avgDomesticRttMs: Int,
  val summary: String
)

object BlockingRegimeDetector {

  private data class CountryProbeProfile(
    val domesticHosts: List<String>,
    val censoredHosts: List<String>,
    val spoofSniHost: String,
    val strictWhitelistRegion: Boolean
  )

  // Neutral technical foreign hosts rarely placed on Blacklists -> decisive Whitelist discriminator
  private val NEUTRAL_FOREIGN_HOSTS = listOf(
    "www.iana.org",
    "www.kernel.org",
    "deb.debian.org",
    "www.rfc-editor.org"
  )

  // Direct foreign IPv4:443 endpoints (no DNS needed) to separate IP/CIDR Whitelist vs SNI Whitelist
  private val FOREIGN_DIRECT_IPS = listOf(
    "1.0.0.1",      // Cloudflare
    "9.9.9.9",      // Quad9
    "151.101.1.69"  // Fastly (kernel/python/etc.)
  )

  private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

  // Permissive SSLContext used strictly for reachability/DPI probing (never for user data)
  private val probeSslContext: SSLContext by lazy {
    SSLContext.getInstance("TLS").apply {
      init(null, arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
      }), SecureRandom())
    }
  }

  private fun profileForCountry(countryCode: String): CountryProbeProfile =
    when (countryCode.uppercase().trim()) {
      "RU" -> CountryProbeProfile(
        domesticHosts = listOf("ya.ru", "vk.com", "gosuslugi.ru", "www.ozon.ru"),
        censoredHosts = listOf("www.instagram.com", "discord.com", "x.com", "www.bbc.com"),
        spoofSniHost = "vk.com",
        strictWhitelistRegion = true
      )
      "IR" -> CountryProbeProfile(
        domesticHosts = listOf("www.digikala.com", "www.aparat.com", "www.varzesh3.com"),
        censoredHosts = listOf("telegram.org", "www.youtube.com", "x.com", "www.instagram.com"),
        spoofSniHost = "www.aparat.com",
        strictWhitelistRegion = true
      )
      "CN" -> CountryProbeProfile(
        domesticHosts = listOf("www.baidu.com", "www.qq.com", "www.aliyun.com"),
        censoredHosts = listOf("www.google.com", "www.youtube.com", "x.com", "en.wikipedia.org"),
        spoofSniHost = "www.baidu.com",
        strictWhitelistRegion = true
      )
      "TR" -> CountryProbeProfile(
        domesticHosts = listOf("www.turkiye.gov.tr", "www.trendyol.com", "www.hepsiburada.com"),
        censoredHosts = listOf("discord.com", "www.roblox.com", "www.wattpad.com", "www.torproject.org"),
        spoofSniHost = "www.trendyol.com",
        strictWhitelistRegion = false
      )
      "BY" -> CountryProbeProfile(
        domesticHosts = listOf("yandex.by", "vk.com", "www.belta.by"),
        censoredHosts = listOf("www.bbc.com", "www.dw.com", "www.instagram.com", "x.com"),
        spoofSniHost = "yandex.by",
        strictWhitelistRegion = true
      )
      "TM" -> CountryProbeProfile(
        domesticHosts = listOf("telecom.tm", "ya.ru", "vk.com"),
        censoredHosts = listOf("www.youtube.com", "telegram.org", "www.instagram.com", "x.com"),
        spoofSniHost = "ya.ru",
        strictWhitelistRegion = true
      )
      else -> CountryProbeProfile(
        domesticHosts = listOf("www.cloudflare.com", "www.wikipedia.org", "www.microsoft.com"),
        censoredHosts = listOf("www.youtube.com", "discord.com", "x.com", "www.torproject.org"),
        spoofSniHost = "www.microsoft.com",
        strictWhitelistRegion = false
      )
    }

  /**
   * Runs the 4-bucket censorship diagnosis in ~2.5-3.5 seconds.
   * Pass isCancelled lambda to abort immediately when the user cancels connection.
   */
  fun diagnose(
    countryCode: String,
    probeTimeoutMs: Int = 2100,
    isCancelled: () -> Boolean = { false }
  ): BlockingDiagnosis {
    val code = countryCode.uppercase().trim().ifEmpty { "ALL" }
    val profile = profileForCountry(code)

    // Phase 1: Run Buckets A (Domestic), B (Neutral Foreign), and C (Censored Foreign) in parallel
    val phase1Pool = Executors.newFixedThreadPool(12)
    val domesticResults: List<HostProbeResult>
    val neutralResults: List<HostProbeResult>
    val censoredResults: List<HostProbeResult>

    try {
      val domFutures = profile.domesticHosts.map { host ->
        phase1Pool.submit(Callable {
          if (isCancelled()) cancelledResult(host) else probeHost(host, host, 443, probeTimeoutMs)
        })
      }
      val neuFutures = NEUTRAL_FOREIGN_HOSTS.map { host ->
        phase1Pool.submit(Callable {
          if (isCancelled()) cancelledResult(host) else probeHost(host, host, 443, probeTimeoutMs)
        })
      }
      val cenFutures = profile.censoredHosts.map { host ->
        phase1Pool.submit(Callable {
          if (isCancelled()) cancelledResult(host) else probeHost(host, host, 443, probeTimeoutMs)
        })
      }

      val waitMs = (probeTimeoutMs + 700).toLong()
      domesticResults = domFutures.mapIndexed { i, f ->
        runCatching { f.get(waitMs, TimeUnit.MILLISECONDS) }.getOrElse { timeoutResult(profile.domesticHosts[i]) }
      }
      neutralResults = neuFutures.mapIndexed { i, f ->
        runCatching { f.get(waitMs, TimeUnit.MILLISECONDS) }.getOrElse { timeoutResult(NEUTRAL_FOREIGN_HOSTS[i]) }
      }
      censoredResults = cenFutures.mapIndexed { i, f ->
        runCatching { f.get(waitMs, TimeUnit.MILLISECONDS) }.getOrElse { timeoutResult(profile.censoredHosts[i]) }
      }
    } finally {
      phase1Pool.shutdownNow()
    }

    val domPass = domesticResults.count { it.tlsPassedDpi }
    val neuPass = neutralResults.count { it.tlsPassedDpi }
    val cenPass = censoredResults.count { it.tlsPassedDpi }
    val avgDomMs = domesticResults
      .filter { it.tlsPassedDpi && it.totalRttMs > 0 }
      .map { it.totalRttMs }
      .takeIf { it.isNotEmpty() }
      ?.average()?.toInt() ?: -1

    // Fast path 1: Complete offline
    if (domPass == 0 && neuPass == 0 && cenPass == 0) {
      return BlockingDiagnosis(
        countryCode = code,
        type = BlockingType.OFFLINE,
        confidencePercent = 95,
        domesticPassed = 0,
        domesticTotal = domesticResults.size,
        neutralPassed = 0,
        neutralTotal = neutralResults.size,
        censoredPassed = 0,
        censoredTotal = censoredResults.size,
        foreignTcpPassed = 0,
        foreignTcpTotal = 0,
        sniSpoofPassed = 0,
        sniSpoofTotal = 0,
        avgDomesticRttMs = -1,
        summary = "No network connectivity (0/${domesticResults.size} domestic, 0/${neutralResults.size} foreign)"
      )
    }

    // Fast path 2: Neutral foreign hosts are clearly reachable -> NOT a Whitelist
    if (neuPass >= 2) {
      val dpiBlockSignals = censoredResults.count {
        it.outcome == ProbeOutcome.TLS_TIMEOUT ||
          it.outcome == ProbeOutcome.TLS_RST ||
          it.outcome == ProbeOutcome.DNS_BLOCKED ||
          it.outcome == ProbeOutcome.TCP_TIMEOUT ||
          it.outcome == ProbeOutcome.TCP_RST
      }
      val isOpen = cenPass >= maxOf(2, censoredResults.size - 1) && dpiBlockSignals == 0
      val type = if (isOpen) BlockingType.OPEN else BlockingType.BLACKLIST_DPI
      val confidence = if (isOpen) 90 else (75 + dpiBlockSignals * 6).coerceAtMost(98)

      return BlockingDiagnosis(
        countryCode = code,
        type = type,
        confidencePercent = confidence,
        domesticPassed = domPass,
        domesticTotal = domesticResults.size,
        neutralPassed = neuPass,
        neutralTotal = neutralResults.size,
        censoredPassed = cenPass,
        censoredTotal = censoredResults.size,
        foreignTcpPassed = neuPass,
        foreignTcpTotal = neutralResults.size,
        sniSpoofPassed = 0,
        sniSpoofTotal = 0,
        avgDomesticRttMs = avgDomMs,
        summary = "${type.displayName}: dom=$domPass/${domesticResults.size}, neutral=$neuPass/${neutralResults.size}, censored=$cenPass/${censoredResults.size}"
      )
    }

    // Phase 2: Neutral foreign failed (<=1/4) while domestic is alive -> Whitelist suspected!
    // Probe Bucket D (direct foreign IPv4:443 + domestic SNI spoof) to separate CIDR Whitelist vs SNI Whitelist
    var foreignTcpPass = 0
    var sniSpoofPass = 0
    val directTotal = FOREIGN_DIRECT_IPS.size

    if (!isCancelled()) {
      val phase2Pool = Executors.newFixedThreadPool(directTotal)
      try {
        val spoofTasks = FOREIGN_DIRECT_IPS.map { ip ->
          phase2Pool.submit(Callable {
            if (isCancelled()) cancelledResult(ip)
            else probeHost(ip, profile.spoofSniHost, 443, probeTimeoutMs)
          })
        }
        val waitMs = (probeTimeoutMs + 500).toLong()
        val spoofResults = spoofTasks.mapIndexed { i, f ->
          runCatching { f.get(waitMs, TimeUnit.MILLISECONDS) }.getOrElse { timeoutResult(FOREIGN_DIRECT_IPS[i]) }
        }
        foreignTcpPass = spoofResults.count { it.tcpOk }
        sniSpoofPass = spoofResults.count { it.tlsPassedDpi }
      } finally {
        phase2Pool.shutdownNow()
      }
    }

    // Decision logic for Whitelist subtype vs heavy Blacklist
    val type: BlockingType
    val confidence: Int

    when {
      // Foreign direct TCP is blocked (0/3) while domestic works -> strict IP/CIDR Whitelist
      domPass >= 1 && foreignTcpPass == 0 -> {
        type = BlockingType.WHITELIST_CIDR
        confidence = if (domPass >= 2 && neuPass == 0) 96 else 85
      }
      // Foreign TCP works, neutral foreign TLS failed, BUT domestic SNI reached foreign server -> SNI Whitelist
      domPass >= 1 && foreignTcpPass >= 1 && sniSpoofPass >= 1 && neuPass <= 1 -> {
        type = BlockingType.WHITELIST_SNI
        confidence = if (neuPass == 0 && sniSpoofPass >= 2) 94 else 82
      }
      // Strict whitelist region with almost total foreign TLS failure -> treat as CIDR Whitelist
      domPass >= 1 && profile.strictWhitelistRegion && neuPass == 0 && cenPass == 0 -> {
        type = BlockingType.WHITELIST_CIDR
        confidence = 88
      }
      // Fallback: foreign TCP still responds to some hosts without SNI bypass -> heavy Blacklist DPI
      else -> {
        type = BlockingType.BLACKLIST_DPI
        confidence = 72
      }
    }

    return BlockingDiagnosis(
      countryCode = code,
      type = type,
      confidencePercent = confidence,
      domesticPassed = domPass,
      domesticTotal = domesticResults.size,
      neutralPassed = neuPass,
      neutralTotal = neutralResults.size,
      censoredPassed = cenPass,
      censoredTotal = censoredResults.size,
      foreignTcpPassed = foreignTcpPass,
      foreignTcpTotal = directTotal,
      sniSpoofPassed = sniSpoofPass,
      sniSpoofTotal = directTotal,
      avgDomesticRttMs = avgDomMs,
      summary = "${type.displayName} ($confidence%): dom=$domPass/${domesticResults.size}, neutral=$neuPass/${neutralResults.size}, censored=$cenPass/${censoredResults.size}, rawTCP=$foreignTcpPass/$directTotal, sniSpoof=$sniSpoofPass/$directTotal"
    )
  }

  private fun probeHost(
    hostOrIp: String,
    sni: String,
    port: Int,
    timeoutMs: Int
  ): HostProbeResult {
    val startMs = System.currentTimeMillis()
    val ip = resolveIpv4(hostOrIp)
    if (ip == null || isBogonOrLocal(ip)) {
      return HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = false,
        tcpRttMs = -1,
        tlsPassedDpi = false,
        totalRttMs = -1,
        outcome = ProbeOutcome.DNS_BLOCKED
      )
    }

    val rawSock = Socket()
    var sslSock: SSLSocket? = null
    var tcpOk = false
    var tcpRttMs = -1

    return try {
      rawSock.connect(InetSocketAddress(ip, port), timeoutMs)
      tcpOk = true
      tcpRttMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(1)
      rawSock.soTimeout = timeoutMs

      val s = probeSslContext.socketFactory.createSocket(rawSock, sni.ifBlank { ip }, port, true) as SSLSocket
      sslSock = s
      if (sni.isNotBlank() && !isIpLiteral(sni)) {
        runCatching {
          val params = s.sslParameters
          params.serverNames = listOf(SNIHostName(sni))
          s.sslParameters = params
        }
      }
      s.soTimeout = timeoutMs
      s.startHandshake()

      val totalMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(1)
      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = true,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = true,
        totalRttMs = totalMs,
        outcome = ProbeOutcome.OK
      )
    } catch (e: SSLHandshakeException) {
      val msg = (e.message ?: "").lowercase()
      val cause = e.cause
      val totalMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(1)
      val isRstOrEof = cause is SocketException || cause is EOFException ||
        msg.contains("reset") || msg.contains("closed") || msg.contains("eof")
      val isRemoteAlert = !isRstOrEof && (msg.contains("alert") || msg.contains("unrecognized_name") || msg.contains("handshake_failure"))

      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = tcpOk,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = isRemoteAlert,
        totalRttMs = totalMs,
        outcome = if (isRemoteAlert) ProbeOutcome.TLS_SERVER_ALERT else ProbeOutcome.TLS_RST
      )
    } catch (_: SocketTimeoutException) {
      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = tcpOk,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = false,
        totalRttMs = -1,
        outcome = if (tcpOk) ProbeOutcome.TLS_TIMEOUT else ProbeOutcome.TCP_TIMEOUT
      )
    } catch (_: EOFException) {
      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = tcpOk,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = false,
        totalRttMs = -1,
        outcome = if (tcpOk) ProbeOutcome.TLS_RST else ProbeOutcome.TCP_RST
      )
    } catch (_: SocketException) {
      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = tcpOk,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = false,
        totalRttMs = -1,
        outcome = if (tcpOk) ProbeOutcome.TLS_RST else ProbeOutcome.TCP_RST
      )
    } catch (_: Exception) {
      HostProbeResult(
        host = hostOrIp,
        sniUsed = sni,
        resolvedIp = ip,
        tcpOk = tcpOk,
        tcpRttMs = tcpRttMs,
        tlsPassedDpi = false,
        totalRttMs = -1,
        outcome = ProbeOutcome.ERROR
      )
    } finally {
      runCatching { sslSock?.close() }
      runCatching { rawSock.close() }
    }
  }

  private fun isIpLiteral(host: String): Boolean =
    IPV4_REGEX.matches(host) || host.contains(':')

  private fun resolveIpv4(host: String): String? {
    val clean = host.trim().trim('[', ']')
    if (IPV4_REGEX.matches(clean)) return clean
    return runCatching {
      InetAddress.getAllByName(clean)
        .firstOrNull { it is Inet4Address }
        ?.hostAddress
    }.getOrNull()
  }

  private fun isBogonOrLocal(ip: String): Boolean {
    val h = ip.lowercase().trim()
    if (h.isBlank() || h == "0.0.0.0" || h == "127.0.0.1" || h == "::1") return true
    if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.") || h.startsWith("0.")) {
      return true
    }
    if (h.startsWith("172.")) {
      val second = h.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
      if (second in 16..31) return true
    }
    return false
  }

  private fun timeoutResult(host: String) = HostProbeResult(
    host = host, sniUsed = host, resolvedIp = null,
    tcpOk = false, tcpRttMs = -1, tlsPassedDpi = false, totalRttMs = -1,
    outcome = ProbeOutcome.TCP_TIMEOUT
  )

  private fun cancelledResult(host: String) = HostProbeResult(
    host = host, sniUsed = host, resolvedIp = null,
    tcpOk = false, tcpRttMs = -1, tlsPassedDpi = false, totalRttMs = -1,
    outcome = ProbeOutcome.ERROR
  )
}
