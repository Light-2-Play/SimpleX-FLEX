package chat.simplex.common.platform

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatModel.controller
import chat.simplex.common.views.chatlist.ByeDpiBridge
import chat.simplex.common.views.chatlist.ShieldIcon
import chat.simplex.common.views.helpers.ModalManager
import chat.simplex.common.views.helpers.withApi
import chat.simplex.common.views.helpers.withBGApi
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

enum class DesktopSingboxCountry(
  val code: String,
  val displayName: String,
  val flag: String,
  val preferCdnFirst: Boolean,
  val maxLatencyMs: Int,
  val directDnsIp: String
) {
  RU("RU", "Russia", "🇷🇺", preferCdnFirst = false, maxLatencyMs = 600, directDnsIp = "77.88.8.8"),
  IR("IR", "Iran", "🇮🇷", preferCdnFirst = true, maxLatencyMs = 800, directDnsIp = "8.8.8.8"),
  CN("CN", "China", "🇨🇳", preferCdnFirst = true, maxLatencyMs = 750, directDnsIp = "223.5.5.5"),
  TR("TR", "Turkey", "🇹🇷", preferCdnFirst = false, maxLatencyMs = 650, directDnsIp = "8.8.8.8"),
  BY("BY", "Belarus", "🇧🇾", preferCdnFirst = false, maxLatencyMs = 600, directDnsIp = "77.88.8.8"),
  TM("TM", "Turkmenistan", "🇹🇲", preferCdnFirst = true, maxLatencyMs = 850, directDnsIp = "8.8.8.8"),
  GLOBAL("ALL", "Global", "🌐", preferCdnFirst = false, maxLatencyMs = 650, directDnsIp = "8.8.8.8");

  companion object {
    fun fromCode(code: String?): DesktopSingboxCountry =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: RU
  }
}

actual fun openPlatformVpnDialog() {
  DesktopSingBoxService.ensureLoaded()
  ModalManager.center.showCustomModal { close ->
    DesktopVpnDialog(close = close)
  }
}

object DesktopSingBoxService {
  private const val LOCAL_PORT = 20808
  const val DEFAULT_SERVER_LIMIT = 25

  // Verified prebuilt sing-box JSON pools (with CDN mirrors) used alongside regional VLESS pools
  private val SUBSCRIPTION_URLS = listOf(
    "https://cdn.jsdelivr.net/gh/Au1rxx/free-vpn-subscriptions@main/output/singbox.json",
    "https://raw.githubusercontent.com/Au1rxx/free-vpn-subscriptions/main/output/singbox.json",
    "https://cdn.jsdelivr.net/gh/awesome-vpn/awesome-vpn@master/sing-box.json",
    "https://cdn.jsdelivr.net/gh/0xRadikal/Free-v2ray-Configs@main/verified/singbox.json",
    "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/verified/singbox.json"
  )

  private data class RegionalSource(
    val owner: String,
    val repo: String,
    val branch: String,
    val path: String,
    val priorityBonus: Int,
    val tag: String
  ) {
    fun mirrorUrls(preferCdnFirst: Boolean): List<String> {
      val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
      val jsd = "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val fastly = "https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val githack = "https://raw.githack.com/$owner/$repo/$branch/$path"
      return if (preferCdnFirst) listOf(jsd, fastly, githack, raw) else listOf(raw, jsd, fastly, githack)
    }
  }

  private data class VlessParts(
    val uuid: String,
    val server: String,
    val port: Int,
    val security: String,
    val safeFlow: String?,
    val sni: String,
    val pbk: String,
    val rawSid: String,
    val safeSid: String,
    val fp: String,
    val alpn: List<String>,
    val transport: String,
    val path: String,
    val wsMaxEarlyData: Int,
    val host: String,
    val serviceName: String,
    val allowInsecure: Boolean,
    val tag: String
  )

  private data class ScoredVlessCandidate(
    val dedupKey: String,
    val sourceTag: String,
    val parts: VlessParts,
    val score: Int,
    val resolvedIp: String? = null,
    val latencyMs: Int = -1
  )

  private val RU_SOURCES = listOf(
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "Vless-Reality-White-Lists-Rus-Mobile.txt", 42, "RU-WL-Mob"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", 40, "RU-Mob"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 36, "RU-WL"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "WHITE-SNI-RU-all.txt", 34, "RU-SNI"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "WHITE-CIDR-RU-all.txt", 30, "RU-CIDR"),
    RegionalSource("AvenCores", "goida-vpn-configs", "main", "four_file_vpn.txt", 26, "RU-Pool")
  )

  private val IR_SOURCES = listOf(
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 35, "IR-VLESS"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 32, "IR-TVC"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 30, "IR-Port"),
    RegionalSource("mahdibland", "V2RayAggregator", "master", "sub/sub_merge", 22, "IR-Agg")
  )

  private val CN_SOURCES = listOf(
    RegionalSource("free-nodes", "v2rayfree", "main", "sub", 38, "CN-Free"),
    RegionalSource("Pawdroid", "Free-servers", "main", "sub", 34, "CN-Paw"),
    RegionalSource("peasoft", "NoMoreWalls", "master", "list.txt", 30, "CN-NMW"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 22, "CN-VLESS")
  )

  private val BY_SOURCES = RU_SOURCES.take(4) + IR_SOURCES.take(1)

  private val TR_SOURCES = listOf(
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", 30, "EU-VLESS"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 30, "TR-VLESS"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 25, "TR-TVC")
  )

  private val TM_SOURCES = listOf(
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "WHITE-SNI-RU-all.txt", 38, "TM-SNI"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 35, "TM-WL"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 30, "TM-VLESS"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 28, "TM-Port")
  )

  private val GLOBAL_SOURCES = listOf(
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 30, "GL-VLESS"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", 30, "GL-Reality"),
    RegionalSource("free-nodes", "v2rayfree", "main", "sub", 25, "GL-Asia"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 25, "GL-TVC")
  )

  private val VALID_UTLS_FINGERPRINTS = setOf(
    "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized"
  )
  private val SUPPORTED_TRANSPORTS = setOf("tcp", "ws", "websocket", "grpc", "http", "h2")
  private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
  private val REALITY_PBK_REGEX = Regex("^[A-Za-z0-9_-]{42,44}$")
  private val REALITY_SID_REGEX = Regex("^[0-9a-fA-F]{0,16}$")
  private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
  private val WS_ED_REGEX = Regex("([?&])ed=(\\d+)(&)?")

  private val RU_SNI_HINTS = listOf(
    "yandex", "vk.com", "ozon", "wildberries", "sber", "tbank", "gosuslugi", "mail.ru",
    "max.ru", "avito", "kinopoisk", "rutube", "yahoo", "microsoft", "apple", "samsung", "cloudflare"
  )
  private val EU_REMARK_HINTS = listOf("DE", "NL", "FI", "SE", "EE", "LV", "LT", "PL", "FR", "GB", "CH", "AT", "🇩🇪", "🇳🇱", "🇫🇮", "🇸🇪")
  private val ASIA_REMARK_HINTS = listOf("JP", "SG", "HK", "TW", "KR", "US", "🇯🇵", "🇸🇬", "🇭🇰", "🇹🇼", "🇰🇷", "🇺🇸")
  private val IR_TLS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)

  // Dedicated throwaway SSLContext used strictly for DPI/TLS ServerHello reachability probing
  private val probeSslContext: SSLContext by lazy {
    SSLContext.getInstance("TLS").apply {
      init(null, arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
      }), SecureRandom())
    }
  }

  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = true
  }

  private var process: Process? = null
  private var loaded = false
  private var shutdownHookRegistered = false

  @Volatile
  var isRunning: Boolean = false
    private set

  val isConnectingState = mutableStateOf(false)
  val statusDetailState = mutableStateOf("")

  val serverLimitState = mutableStateOf(DEFAULT_SERVER_LIMIT)
  val customModeState = mutableStateOf(false)
  val customKeyState = mutableStateOf("")
  val autoRouteSimplexState = mutableStateOf(true)
  val countryState = mutableStateOf(DesktopSingboxCountry.RU)

  private fun prefsDir(): File = File(getAppFilePath("flex_settings_dir")).apply { mkdirs() }
  private fun prefsFile(): File = File(prefsDir(), "singbox_desktop_prefs.json")
  private fun activeConfigFile(): File = File(prefsDir(), "singbox_active.json")

  fun ensureLoaded() {
    if (loaded) return
    loaded = true
    if (!shutdownHookRegistered) {
      shutdownHookRegistered = true
      runCatching {
        Runtime.getRuntime().addShutdownHook(Thread {
          stopInternal(disableProxy = true, updateUi = false)
        })
      }
    }
    runCatching {
      val f = prefsFile()
      if (!f.exists()) return
      val obj = json.parseToJsonElement(f.readText()).jsonObject
      serverLimitState.value = obj["serverLimit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_SERVER_LIMIT
      customModeState.value = obj["customMode"]?.jsonPrimitive?.booleanOrNull ?: false
      customKeyState.value = obj["customKey"]?.jsonPrimitive?.contentOrNull ?: ""
      autoRouteSimplexState.value = obj["autoRouteSimplex"]?.jsonPrimitive?.booleanOrNull ?: true
      countryState.value = DesktopSingboxCountry.fromCode(obj["countryCode"]?.jsonPrimitive?.contentOrNull)
    }
  }

  fun savePrefs(
    serverLimit: Int = serverLimitState.value,
    customMode: Boolean = customModeState.value,
    customKey: String = customKeyState.value,
    autoRouteSimplex: Boolean = autoRouteSimplexState.value,
    country: DesktopSingboxCountry = countryState.value
  ) {
    serverLimitState.value = serverLimit
    customModeState.value = customMode
    customKeyState.value = customKey.trim()
    autoRouteSimplexState.value = autoRouteSimplex
    countryState.value = country
    runCatching {
      val obj = buildJsonObject {
        put("serverLimit", serverLimitState.value)
        put("customMode", customModeState.value)
        put("customKey", customKeyState.value)
        put("autoRouteSimplex", autoRouteSimplexState.value)
        put("countryCode", countryState.value.code)
      }
      prefsFile().writeText(json.encodeToString(JsonObject.serializer(), obj))
    }
  }

  private fun updateUiState(
    running: Boolean? = null,
    connecting: Boolean? = null,
    detail: String? = null
  ) {
    withApi {
      if (running != null) ByeDpiBridge.isRunning.value = running
      if (connecting != null) isConnectingState.value = connecting
      if (detail != null) statusDetailState.value = detail
    }
  }

  fun toggle() {
    if (isRunning) {
      stop()
    } else {
      start()
    }
  }

  fun restart() {
    stopInternal(disableProxy = false, updateUi = true)
    updateUiState(connecting = true, detail = "Restarting tunnel...")
    thread(name = "DesktopSingBoxRestarter", isDaemon = true) {
      Thread.sleep(500)
      start()
    }
  }

  fun start() {
    ensureLoaded()
    if (isRunning) return
    updateUiState(connecting = true, detail = "Preparing config...")

    thread(name = "DesktopSingBoxStarter", isDaemon = true) {
      try {
        val binaryFile = resolveSingBoxBinary()
        if (binaryFile == null || !binaryFile.exists()) {
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: sing-box.exe not found in app resources"
          )
          return@thread
        }

        val configFile = prepareConfig()
        updateUiState(detail = "Starting sing-box core...")

        val pb = ProcessBuilder(
          binaryFile.absolutePath,
          "run",
          "-c",
          configFile.absolutePath
        )
        pb.redirectErrorStream(true)
        val proc = pb.start()
        process = proc

        @Volatile var lastLog = ""
        @Volatile var urlTestReady = false
        thread(name = "DesktopSingBoxLogReader", isDaemon = true) {
          runCatching {
            proc.inputStream.bufferedReader().useLines { lines ->
              lines.forEach { line ->
                val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
                if (clean.contains("available in ", ignoreCase = true)) {
                  urlTestReady = true
                }
                if (clean.contains("FATAL", ignoreCase = true) ||
                  clean.contains("ERROR", ignoreCase = true) ||
                  clean.contains("panic", ignoreCase = true)
                ) {
                  lastLog = clean
                } else if (lastLog.isEmpty() && clean.isNotEmpty()) {
                  lastLog = clean
                }
              }
            }
          }
        }

        var portOpen = false
        for (i in 0 until 30) {
          Thread.sleep(300)
          try {
            Socket().use { s ->
              s.connect(InetSocketAddress("127.0.0.1", LOCAL_PORT), 300)
              portOpen = true
            }
            break
          } catch (_: Exception) {
            if (!proc.isAlive) break
          }
        }

        if (portOpen) {
          isRunning = true
          if (autoRouteSimplexState.value) {
            applySimplexSocksProxy(enable = true)
          }
          updateUiState(running = true, detail = "Selecting fastest server...")

          // Wait up to 4.5s for sing-box urltest to elect a proven working node
          for (w in 0 until 18) {
            if (urlTestReady || !proc.isAlive) break
            Thread.sleep(250)
          }

          updateUiState(detail = "Verifying route...")

          val testUrls = listOf(
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://www.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204"
          )
          var verified = false
          var testError = ""
          for (attempt in 0 until 5) {
            if (attempt > 0) Thread.sleep(1000)
            if (!proc.isAlive) {
              testError = "core exited"
              break
            }
            val probeUrl = testUrls[attempt % testUrls.size]
            try {
              val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LOCAL_PORT))
              val conn = (URL(probeUrl).openConnection(socksProxy) as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
              }
              try {
                val code = conn.responseCode
                if (code in 200..299) {
                  verified = true
                  break
                } else {
                  testError = "HTTP $code"
                }
              } finally {
                conn.disconnect()
              }
            } catch (e: Exception) {
              testError = e.message ?: "timeout"
            }
          }

          val modeTag = if (customModeState.value) "Custom" else countryState.value.code
          if (verified) {
            updateUiState(
              running = true,
              connecting = false,
              detail = "Verified ($modeTag) • SOCKS5 127.0.0.1:$LOCAL_PORT"
            )
          } else {
            val logNote = if (lastLog.isNotBlank()) " | $lastLog" else ""
            updateUiState(
              running = true,
              connecting = false,
              detail = "Open :$LOCAL_PORT (check: $testError$logNote)"
            )
          }
        } else {
          val errorDetail = if (!proc.isAlive) {
            val msg = if (lastLog.isNotBlank()) lastLog else "exit code ${proc.exitValue()}"
            "crashed: $msg"
          } else {
            "port $LOCAL_PORT timeout"
          }
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(running = false, connecting = false, detail = "Error: $errorDetail")
        }
      } catch (e: Exception) {
        stopInternal(disableProxy = true, updateUi = false)
        updateUiState(running = false, connecting = false, detail = "Failure: ${e.message}")
      }
    }
  }

  fun stop() {
    stopInternal(disableProxy = true, updateUi = true)
  }

  private fun stopInternal(disableProxy: Boolean, updateUi: Boolean) {
    runCatching {
      process?.destroy()
      process?.destroyForcibly()
      process = null
    }
    isRunning = false
    if (disableProxy && autoRouteSimplexState.value) {
      applySimplexSocksProxy(enable = false)
    }
    if (updateUi) {
      updateUiState(running = false, connecting = false, detail = "Disconnected")
    }
  }

  private fun applySimplexSocksProxy(enable: Boolean) {
    withBGApi {
      runCatching {
        val def = NetCfg.defaults
        val proxyDef = NetCfg.proxyDefaults
        if (enable) {
          val proxy = NetworkProxy(
            username = "",
            password = "",
            host = "127.0.0.1",
            port = LOCAL_PORT,
            auth = NetworkProxyAuth.USERNAME
          )
          controller.appPrefs.networkProxy.set(proxy)
          var conf = controller.getNetCfg().withProxy(proxy)
          if (conf.tcpConnectTimeout == def.tcpConnectTimeout) conf = conf.copy(tcpConnectTimeout = proxyDef.tcpConnectTimeout)
          if (conf.tcpTimeout == def.tcpTimeout) conf = conf.copy(tcpTimeout = proxyDef.tcpTimeout)
          if (conf.tcpTimeoutPerKb == def.tcpTimeoutPerKb) conf = conf.copy(tcpTimeoutPerKb = proxyDef.tcpTimeoutPerKb)
          if (conf.rcvConcurrency == def.rcvConcurrency) conf = conf.copy(rcvConcurrency = proxyDef.rcvConcurrency)
          controller.apiSetNetworkConfig(conf)
          controller.setNetCfg(conf)
        } else {
          var conf = controller.getNetCfg().copy(socksProxy = null)
          if (conf.tcpConnectTimeout == proxyDef.tcpConnectTimeout) conf = conf.copy(tcpConnectTimeout = def.tcpConnectTimeout)
          if (conf.tcpTimeout == proxyDef.tcpTimeout) conf = conf.copy(tcpTimeout = def.tcpTimeout)
          if (conf.tcpTimeoutPerKb == proxyDef.tcpTimeoutPerKb) conf = conf.copy(tcpTimeoutPerKb = def.tcpTimeoutPerKb)
          if (conf.rcvConcurrency == proxyDef.rcvConcurrency) conf = conf.copy(rcvConcurrency = def.rcvConcurrency)
          controller.apiSetNetworkConfig(conf)
          controller.setNetCfg(conf)
        }
      }
    }
  }

  private fun resolveSingBoxBinary(): File? {
    val isWin = System.getProperty("os.name", "").lowercase().contains("win")
    val exeName = if (isWin) "sing-box.exe" else "sing-box"
    val candidates = buildList {
      System.getProperty("compose.application.resources.dir")?.let { add(File(it, exeName)) }
      val userDir = System.getProperty("user.dir") ?: "."
      add(File(userDir, "app/resources/$exeName"))
      add(File(userDir, "resources/$exeName"))
      add(File(userDir, exeName))
      add(File(prefsDir(), exeName))
    }
    return candidates.firstOrNull { it.exists() && it.isFile }?.also {
      runCatching { it.setExecutable(true) }
    }
  }

  private fun prepareConfig(): File {
    val configFile = activeConfigFile()
    val country = countryState.value
    val cleanOutbounds = mutableListOf<JsonObject>()
    val targetTag: String

    if (customModeState.value && customKeyState.value.isNotBlank()) {
      val parsed = resolveCustomOutbounds(customKeyState.value)
      if (parsed.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, parsed, preserveOrder = false)
      } else {
        throw IllegalArgumentException("Could not parse VLESS link, JSON, or subscription.")
      }
    } else {
      val savedLimit = serverLimitState.value
      val fetchLimit = if (savedLimit <= 0) 60 else savedLimit
      val combinedOutbounds = fetchHybridRegionalOutbounds(country, fetchLimit)

      if (combinedOutbounds.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, combinedOutbounds, preserveOrder = true)
      } else if (configFile.exists() && configFile.length() > 50) {
        return configFile
      } else {
        throw IllegalStateException("Failed to download server list for ${country.code}")
      }
    }

    cleanOutbounds.add(buildJsonObject {
      put("type", "direct")
      put("tag", "direct")
    })

    val root = buildJsonObject {
      putJsonObject("log") {
        put("level", "info")
        put("timestamp", true)
      }
      putJsonArray("inbounds") {
        addJsonObject {
          put("type", "socks")
          put("tag", "socks-in")
          put("listen", "127.0.0.1")
          put("listen_port", LOCAL_PORT)
        }
      }
      put("outbounds", JsonArray(cleanOutbounds))
      putJsonObject("dns") {
        putJsonArray("servers") {
          addJsonObject {
            put("tag", "proxy-dns")
            put("address", "tcp://8.8.8.8")
            put("detour", targetTag)
          }
          addJsonObject {
            put("tag", "direct-dns")
            put("address", country.directDnsIp)
            put("detour", "direct")
          }
        }
        put("strategy", "prefer_ipv4")
      }
      putJsonObject("route") {
        putJsonArray("rules") {
          addJsonObject {
            putJsonArray("inbound") { add("socks-in") }
            put("outbound", targetTag)
          }
        }
        put("final", "direct")
      }
    }

    configFile.writeText(json.encodeToString(JsonObject.serializer(), root))
    return configFile
  }

  private fun sourcesForCountry(country: DesktopSingboxCountry): List<RegionalSource> = when (country) {
    DesktopSingboxCountry.RU -> RU_SOURCES
    DesktopSingboxCountry.IR -> IR_SOURCES
    DesktopSingboxCountry.CN -> CN_SOURCES
    DesktopSingboxCountry.TR -> TR_SOURCES
    DesktopSingboxCountry.BY -> BY_SOURCES
    DesktopSingboxCountry.TM -> TM_SOURCES
    DesktopSingboxCountry.GLOBAL -> GLOBAL_SOURCES
  }

  private fun fetchHybridRegionalOutbounds(
    country: DesktopSingboxCountry,
    limit: Int
  ): List<JsonObject> {
    val sources = sourcesForCountry(country)
    updateUiState(detail = "${country.flag} ${country.code}: fetching server lists...")

    val fetchPool = Executors.newFixedThreadPool(minOf(7, sources.size + 1))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()
    var rawFallbacks: List<JsonObject> = emptyList()

    try {
      val fallbackFuture = fetchPool.submit(Callable { downloadVerifiedFallbackOutbounds() })
      val tasks = sources.map { src ->
        Callable {
          val body = downloadSourceWithMirrors(src, country.preferCdnFirst)
          if (body.isNullOrBlank()) emptyList() else extractAndScoreVless(body, country, src)
        }
      }
      val futures = fetchPool.invokeAll(tasks, 12, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          runCatching { rawCandidates.addAll(f.get()) }
        }
      }
      runCatching { rawFallbacks = fallbackFuture.get(5, TimeUnit.SECONDS) }
    } catch (_: Exception) {
    } finally {
      fetchPool.shutdownNow()
    }

    val aliveRegional = if (rawCandidates.isNotEmpty()) {
      val dedupMap = LinkedHashMap<String, ScoredVlessCandidate>(rawCandidates.size)
      for (c in rawCandidates) {
        val prev = dedupMap[c.dedupKey]
        if (prev == null || c.score > prev.score) {
          dedupMap[c.dedupKey] = c
        }
      }

      val probeCap = maxOf(limit * 3, 64).coerceAtMost(96)
      val maxPerSourceProbe = maxOf(14, (probeCap / sources.size.coerceAtLeast(1)) + 6)
      val perSourceCount = HashMap<String, Int>()
      val toProbe = ArrayList<ScoredVlessCandidate>(probeCap)
      for (cand in dedupMap.values.sortedByDescending { it.score }) {
        val cur = perSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceProbe) continue
        perSourceCount[cand.sourceTag] = cur + 1
        toProbe.add(cand)
        if (toProbe.size >= probeCap) break
      }

      updateUiState(detail = "${country.flag} ${country.code}: testing TLS on ${toProbe.size} nodes...")

      val probePool = Executors.newFixedThreadPool(20)
      val alive = mutableListOf<ScoredVlessCandidate>()
      val timeoutMs = country.maxLatencyMs.coerceAtLeast(500)

      try {
        val tasks = toProbe.map { cand ->
          Callable {
            val ip = resolveIpv4(cand.parts.server) ?: return@Callable null
            if (isBogonOrLocalHost(ip)) return@Callable null
            val rtt = probeTlsLatency(ip, cand.parts.port, cand.parts.sni, timeoutMs)
            if (rtt in 1..(timeoutMs + 250)) {
              cand.copy(resolvedIp = ip, latencyMs = rtt)
            } else null
          }
        }
        val futures = probePool.invokeAll(tasks, 12, TimeUnit.SECONDS)
        for (f in futures) {
          if (f.isDone && !f.isCancelled) {
            runCatching { f.get()?.let { alive.add(it) } }
          }
        }
      } catch (_: Exception) {
      } finally {
        probePool.shutdownNow()
      }

      val rankedAlive = alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
      val maxPerSourceFinal = maxOf(5, (limit / sources.size.coerceAtLeast(1)) + 3)
      val finalSourceCount = HashMap<String, Int>()
      val selected = ArrayList<JsonObject>(limit)
      val selectedKeys = HashSet<String>()
      for (cand in rankedAlive) {
        val cur = finalSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceFinal) continue
        val ob = buildVlessJsonOutbound(cand.parts, resolvedIp = cand.resolvedIp) ?: continue
        finalSourceCount[cand.sourceTag] = cur + 1
        selected.add(ob)
        selectedKeys.add(cand.dedupKey)
        if (selected.size >= limit) break
      }
      if (selected.size < limit) {
        for (cand in rankedAlive) {
          if (selected.size >= limit) break
          if (cand.dedupKey in selectedKeys) continue
          val ob = buildVlessJsonOutbound(cand.parts, resolvedIp = cand.resolvedIp) ?: continue
          selected.add(ob)
          selectedKeys.add(cand.dedupKey)
        }
      }
      selected
    } else {
      emptyList()
    }

    val aliveFallbacks = if (rawFallbacks.isNotEmpty()) {
      probeAndPrepareFallbacks(rawFallbacks.shuffled().take(36), maxOf(8, limit / 2), country.maxLatencyMs)
    } else {
      emptyList()
    }

    val result = ArrayList<JsonObject>(limit)
    var rIdx = 0
    var fIdx = 0
    while (result.size < limit && (rIdx < aliveRegional.size || fIdx < aliveFallbacks.size)) {
      if (fIdx < aliveFallbacks.size && (result.size % 3 == 0 || rIdx >= aliveRegional.size)) {
        result.add(aliveFallbacks[fIdx++])
      } else if (rIdx < aliveRegional.size) {
        result.add(aliveRegional[rIdx++])
      }
    }

    return result
  }

  private fun probeAndPrepareFallbacks(
    candidates: List<JsonObject>,
    maxCount: Int,
    timeoutMs: Int
  ): List<JsonObject> {
    val pool = Executors.newFixedThreadPool(16)
    val alive = mutableListOf<Pair<Int, JsonObject>>()
    try {
      val tasks = candidates.map { ob ->
        Callable {
          val server = ob["server"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
          val port = ob["server_port"]?.jsonPrimitive?.intOrNull ?: 0
          if (server.isBlank() || port !in 1..65535) return@Callable null
          val ip = resolveIpv4(server) ?: return@Callable null
          if (isBogonOrLocalHost(ip)) return@Callable null
          val tlsObj = ob["tls"] as? JsonObject
          val rtt = if (tlsObj != null && tlsObj["enabled"]?.jsonPrimitive?.booleanOrNull == true) {
            val sni = tlsObj["server_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: server
            probeTlsLatency(ip, port, sni, timeoutMs.coerceAtLeast(500))
          } else {
            measureTcpLatency(ip, port, timeoutMs.coerceAtLeast(450))
          }
          if (rtt in 1..(timeoutMs + 300)) {
            rtt to prepareResolvedOutbound(ob, server, ip)
          } else null
        }
      }
      val futures = pool.invokeAll(tasks, 8, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          runCatching { f.get()?.let { alive.add(it) } }
        }
      }
    } catch (_: Exception) {
    } finally {
      pool.shutdownNow()
    }
    return alive.sortedBy { it.first }.take(maxCount).map { it.second }
  }

  private fun prepareResolvedOutbound(original: JsonObject, originalServer: String, resolvedIp: String): JsonObject {
    return buildJsonObject {
      for ((k, v) in original) {
        when {
          k == "server" -> put("server", resolvedIp)
          k == "tls" && v is JsonObject && v["enabled"]?.jsonPrimitive?.booleanOrNull == true &&
            v["server_name"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() && !isIpLiteral(originalServer) -> {
            putJsonObject("tls") {
              for ((tk, tv) in v) put(tk, tv)
              put("server_name", originalServer)
            }
          }
          k == "transport" && v is JsonObject && v["type"]?.jsonPrimitive?.contentOrNull == "ws" &&
            !isIpLiteral(originalServer) -> {
            putJsonObject("transport") {
              val existingHeaders = v["headers"] as? JsonObject
              for ((tk, tv) in v) {
                if (tk != "headers") put(tk, tv)
              }
              putJsonObject("headers") {
                existingHeaders?.forEach { (hk, hv) -> put(hk, hv) }
                if (existingHeaders?.get("Host")?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                  put("Host", originalServer)
                }
              }
            }
          }
          else -> put(k, v)
        }
      }
      if (!original.containsKey("connect_timeout")) {
        put("connect_timeout", "4s")
      }
    }
  }

  private fun downloadVerifiedFallbackOutbounds(): List<JsonObject> {
    for (url in SUBSCRIPTION_URLS) {
      val out = runCatching {
        val rawJson = downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
        if (rawJson.isBlank()) return@runCatching emptyList()
        val sourceRoot = json.parseToJsonElement(rawJson).jsonObject
        val sourceOutbounds = sourceRoot["outbounds"]?.jsonArray ?: return@runCatching emptyList()
        sourceOutbounds.mapNotNull { el ->
          val ob = el as? JsonObject ?: return@mapNotNull null
          val type = ob["type"]?.jsonPrimitive?.contentOrNull ?: ""
          if (type in setOf("direct", "block", "dns", "urltest", "selector")) null else ob
        }
      }.getOrDefault(emptyList())
      if (out.isNotEmpty()) return out
    }
    return emptyList()
  }

  private fun downloadSourceWithMirrors(source: RegionalSource, preferCdnFirst: Boolean): String? {
    for (url in source.mirrorUrls(preferCdnFirst)) {
      val text = runCatching { downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000) }.getOrNull()
      if (!text.isNullOrBlank()) return text
    }
    return null
  }

  private fun extractAndScoreVless(
    rawBody: String,
    country: DesktopSingboxCountry,
    source: RegionalSource
  ): List<ScoredVlessCandidate> {
    val decoded = decodeBase64Safely(rawBody)
    val out = ArrayList<ScoredVlessCandidate>()
    for (line in decoded.lineSequence()) {
      val trimmed = line.trim()
      if (!trimmed.startsWith("vless://", ignoreCase = true)) continue
      parseAndScoreRegionalVless(trimmed, country, source)?.let { out.add(it) }
    }
    return out
  }

  private fun parseAndScoreRegionalVless(
    rawUri: String,
    country: DesktopSingboxCountry,
    source: RegionalSource
  ): ScoredVlessCandidate? {
    val parsed = parseVlessParts(rawUri, fallbackTag = source.tag) ?: return null
    if (!UUID_REGEX.matches(parsed.uuid)) return null
    if (isBogonOrLocalHost(parsed.server)) return null
    if (parsed.security != "reality" && parsed.security != "tls") return null
    if (parsed.transport !in SUPPORTED_TRANSPORTS) return null

    if (parsed.security == "reality") {
      if (!REALITY_PBK_REGEX.matches(parsed.pbk)) return null
      if (parsed.sni.isBlank() || isIpLiteral(parsed.sni)) return null
      if (parsed.rawSid.isNotEmpty() && (!REALITY_SID_REGEX.matches(parsed.rawSid) || parsed.rawSid.length % 2 != 0)) {
        return null
      }
    }

    var score = source.priorityBonus
    score += if (parsed.security == "reality") 50 else 25
    if (parsed.port == 443) score += 18
    if (parsed.fp in setOf("chrome", "firefox", "safari", "ios", "android", "randomized", "random")) score += 10
    if (parsed.allowInsecure) score -= 20

    val sniLow = parsed.sni.lowercase()
    val remarkUp = parsed.tag.uppercase()

    when (country) {
      DesktopSingboxCountry.RU, DesktopSingboxCountry.BY -> {
        if (parsed.security == "reality") score += 35
        if (parsed.safeFlow != null) score += 20
        if (parsed.transport == "tcp" || parsed.transport == "grpc") score += 10
        if (RU_SNI_HINTS.any { sniLow.contains(it) }) score += 18
        if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 12
        if (country == DesktopSingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
          score -= 15
        }
      }

      DesktopSingboxCountry.IR -> {
        if (parsed.security == "reality") score += 30
        if ((parsed.transport == "ws" || parsed.transport == "websocket") && parsed.security == "tls") score += 26
        if (parsed.transport == "grpc" && parsed.security == "tls") score += 22
        if (parsed.port in IR_TLS_PORTS) score += 14
        if (parsed.fp in setOf("chrome", "firefox", "randomized", "random")) score += 10
      }

      DesktopSingboxCountry.CN -> {
        if (parsed.security == "reality" && parsed.safeFlow != null) score += 40
        else if (parsed.security == "reality") score += 25
        if (parsed.transport in setOf("ws", "websocket", "grpc") && parsed.security == "tls" && parsed.port == 443) score += 20
        if (parsed.allowInsecure) score -= 35
        if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
      }

      DesktopSingboxCountry.TM -> {
        if (parsed.security == "reality" && parsed.port == 443) score += 40
        if (parsed.transport in setOf("ws", "websocket", "grpc") && parsed.port in IR_TLS_PORTS) score += 20
      }

      DesktopSingboxCountry.TR, DesktopSingboxCountry.GLOBAL -> {
        if (parsed.security == "reality") score += 25
        if (parsed.safeFlow != null) score += 15
        if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 8
      }
    }

    val dedupKey = "${parsed.server.lowercase()}:${parsed.port}:${parsed.uuid.lowercase()}:${parsed.pbk}"
    return ScoredVlessCandidate(dedupKey, source.tag, parsed, score)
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

  private fun isBogonOrLocalHost(host: String): Boolean {
    val h = host.lowercase().trim()
    if (h.isBlank() || h == "localhost" || h == "0.0.0.0" || h == "::1" || h == "::") return true
    if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.") || h.startsWith("0.")) {
      return true
    }
    if (h.startsWith("172.")) {
      val second = h.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
      if (second in 16..31) return true
    }
    return false
  }

  private fun probeTlsLatency(ip: String, port: Int, sni: String, timeoutMs: Int): Int {
    val start = System.currentTimeMillis()
    val rawSock = Socket()
    var sslSock: SSLSocket? = null
    return try {
      rawSock.connect(InetSocketAddress(ip, port), timeoutMs)
      rawSock.soTimeout = timeoutMs
      val factory = probeSslContext.socketFactory
      val s = factory.createSocket(rawSock, sni.ifBlank { ip }, port, true) as SSLSocket
      sslSock = s
      if (sni.isNotBlank() && !isIpLiteral(sni)) {
        runCatching {
          val sslParams = s.sslParameters
          sslParams.serverNames = listOf(SNIHostName(sni))
          s.sslParameters = sslParams
        }
      }
      s.soTimeout = timeoutMs
      s.startHandshake()
      (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
    } catch (_: Exception) {
      -1
    } finally {
      runCatching { sslSock?.close() }
      runCatching { rawSock.close() }
    }
  }

  private fun measureTcpLatency(host: String, port: Int, timeoutMs: Int): Int {
    val start = System.currentTimeMillis()
    return try {
      Socket().use { sock ->
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
      }
    } catch (_: Exception) {
      -1
    }
  }

  private fun registerOutbounds(
    cleanOutbounds: MutableList<JsonObject>,
    rawOutbounds: List<JsonObject>,
    preserveOrder: Boolean
  ): String {
    val limit = serverLimitState.value
    val selected = if (limit in 1 until rawOutbounds.size) {
      if (preserveOrder) rawOutbounds.take(limit) else rawOutbounds.shuffled().take(limit)
    } else {
      rawOutbounds
    }

    val usedTags = mutableSetOf<String>()
    val proxyTags = mutableListOf<String>()

    for ((index, ob) in selected.withIndex()) {
      val rawTag = ob["tag"]?.jsonPrimitive?.contentOrNull?.ifBlank { "proxy" } ?: "proxy"
      var cleanTag = rawTag.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
      if (cleanTag.isBlank()) cleanTag = "proxy"
      if (cleanTag.length > 24) cleanTag = cleanTag.substring(0, 24)

      var uniqueTag = cleanTag
      if (usedTags.contains(uniqueTag) || uniqueTag == "direct" || uniqueTag == "auto") {
        uniqueTag = "${cleanTag}_$index"
      }
      usedTags.add(uniqueTag)
      cleanOutbounds.add(ob.withTagAndTimeout(uniqueTag))
      proxyTags.add(uniqueTag)
    }

    return when {
      proxyTags.size > 1 -> {
        cleanOutbounds.add(buildJsonObject {
          put("type", "urltest")
          put("tag", "auto")
          putJsonArray("outbounds") { proxyTags.forEach { add(it) } }
          put("url", "https://connectivitycheck.gstatic.com/generate_204")
          put("interval", "2m")
          put("tolerance", 150)
        })
        "auto"
      }
      proxyTags.size == 1 -> proxyTags.first()
      else -> "direct"
    }
  }

  private fun JsonObject.withTagAndTimeout(newTag: String): JsonObject = buildJsonObject {
    for ((k, v) in this@withTagAndTimeout) {
      if (k != "tag") put(k, v)
    }
    put("tag", newTag)
    if (!this@withTagAndTimeout.containsKey("connect_timeout")) {
      put("connect_timeout", "4s")
    }
  }

  private fun resolveCustomOutbounds(rawInput: String): List<JsonObject> {
    var input = rawInput.trim().removeSurrounding("\"").removeSurrounding("'")
    runCatching {
      val f = File(input)
      if (f.exists() && f.isFile) input = f.readText().trim()
    }

    val content = if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
      try {
        decodeBase64Safely(downloadUrl(input).trim())
      } catch (_: Exception) {
        input
      }
    } else {
      decodeBase64Safely(input)
    }

    val results = mutableListOf<JsonObject>()
    if (content.startsWith("{") && content.contains("\"outbounds\"")) {
      runCatching {
        val obj = json.parseToJsonElement(content).jsonObject
        val arr = obj["outbounds"]?.jsonArray ?: JsonArray(emptyList())
        arr.forEach { el ->
          val ob = el as? JsonObject ?: return@forEach
          val type = ob["type"]?.jsonPrimitive?.contentOrNull ?: ""
          if (type !in setOf("direct", "block", "dns", "urltest", "selector")) {
            val srv = ob["server"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val resolved = if (srv.isNotBlank()) resolveIpv4(srv) else null
            results.add(if (resolved != null) prepareResolvedOutbound(ob, srv, resolved) else ob)
          }
        }
      }
      if (results.isNotEmpty()) return results
    }

    for (line in content.lines()) {
      val trimmed = line.trim()
      if (trimmed.startsWith("vless://", ignoreCase = true)) {
        parseVlessParts(trimmed)?.let { parts ->
          val resolved = resolveIpv4(parts.server)
          buildVlessJsonOutbound(parts, resolvedIp = resolved)?.let { results.add(it) }
        }
      }
    }
    return results
  }

  private fun decodeBase64Safely(rawInput: String): String {
    val input = rawInput.trim().removePrefix("\uFEFF")
    if (input.startsWith("vless://", ignoreCase = true) ||
      (input.startsWith("{") && input.contains("\"outbounds\""))
    ) return input

    var clean = input.replace(Regex("\\s"), "")
    val rem = clean.length % 4
    if (rem != 0) clean += "=".repeat(4 - rem)

    val decodedBytes = runCatching { Base64.getDecoder().decode(clean) }
      .recoverCatching { Base64.getUrlDecoder().decode(clean) }
      .getOrNull() ?: return input

    val decoded = String(decodedBytes, StandardCharsets.UTF_8).trim().removePrefix("\uFEFF")
    return if (decoded.contains("vless://", ignoreCase = true) || decoded.startsWith("{")) decoded else input
  }

  private fun parseVlessParts(vlessUri: String, fallbackTag: String = "custom-proxy"): VlessParts? {
    val clean = vlessUri.trim()
    if (!clean.startsWith("vless://", ignoreCase = true)) return null
    val withoutScheme = clean.substring(8)
    val hashIdx = withoutScheme.indexOf('#')
    val beforeFragment = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
    val rawFragment = if (hashIdx >= 0) withoutScheme.substring(hashIdx + 1) else null

    val qIdx = beforeFragment.indexOf('?')
    val authority = if (qIdx >= 0) beforeFragment.substring(0, qIdx) else beforeFragment
    val rawQuery = if (qIdx >= 0) beforeFragment.substring(qIdx + 1) else ""

    val atIdx = authority.lastIndexOf('@')
    if (atIdx <= 0 || atIdx >= authority.lastIndex) return null

    val uuid = safeQueryDecode(authority.substring(0, atIdx)).trim()
    if (uuid.isBlank()) return null

    val (server, port) = parseHostPort(authority.substring(atIdx + 1).trim()) ?: return null
    if (server.isBlank() || server.contains(' ') || port !in 1..65535) return null

    val params = mutableMapOf<String, String>()
    if (rawQuery.isNotBlank()) {
      for (pair in rawQuery.split('&')) {
        val eq = pair.indexOf('=')
        if (eq > 0) {
          val k = safeQueryDecode(pair.substring(0, eq))
          val v = safeQueryDecode(pair.substring(eq + 1))
          params[k] = v
        }
      }
    }

    // Reject Xray-specific VLESS encryption (not supported by sing-box)
    val encryption = (params["encryption"] ?: "none").lowercase().trim()
    if (encryption.isNotEmpty() && encryption != "none") return null

    val headerType = params["headerType"]?.lowercase()?.trim().orEmpty()
    val transport = (params["type"] ?: params["net"] ?: "tcp").lowercase()
    if (transport == "tcp" && headerType == "http") return null

    val security = (params["security"] ?: "none").lowercase()
    val rawFlow = params["flow"].orEmpty().trim()
    val safeFlow = if (
      rawFlow.startsWith("xtls-rprx-vision", ignoreCase = true) &&
      transport == "tcp" &&
      (security == "reality" || security == "tls")
    ) "xtls-rprx-vision" else null

    val hostParam = params["host"].orEmpty().trim()
    val sni = (params["sni"]
      ?: params["serverName"]
      ?: params["peer"]
      ?: hostParam.takeIf { it.isNotBlank() }
      ?: server).trim()

    // sing-box requires RawURLEncoding (no '+', '/', or '=') for reality.public_key
    val rawPbk = (params["pbk"] ?: params["publicKey"]).orEmpty().trim()
    val pbk = rawPbk.replace('+', '-').replace('/', '_').trimEnd('=')

    val rawSid = (params["sid"] ?: params["shortId"]).orEmpty().trim()
    val safeSid = if (REALITY_SID_REGEX.matches(rawSid) && rawSid.length % 2 == 0) rawSid else ""
    val rawFp = (params["fp"] ?: "chrome").lowercase().trim()
    val fp = if (rawFp in VALID_UTLS_FINGERPRINTS) rawFp else "chrome"
    val alpn = params["alpn"].orEmpty()
      .split(',')
      .map { it.trim() }
      .filter { it in setOf("h2", "http/1.1", "h3") }

    val rawPath = params["path"].orEmpty().ifBlank { "/" }
    val (cleanPath, wsEd) = splitWsEarlyData(rawPath)
    val host = hostParam.ifBlank { sni }
    val serviceName = params["serviceName"] ?: params["service_name"] ?: ""
    val allowInsecure = params["allowInsecure"] == "1" || params["insecure"] == "1"

    val tag = if (!rawFragment.isNullOrBlank()) {
      runCatching { URLDecoder.decode(rawFragment, "UTF-8") }.getOrDefault(rawFragment)
    } else fallbackTag

    return VlessParts(
      uuid = uuid,
      server = server,
      port = port,
      security = security,
      safeFlow = safeFlow,
      sni = sni,
      pbk = pbk,
      rawSid = rawSid,
      safeSid = safeSid,
      fp = fp,
      alpn = alpn,
      transport = transport,
      path = cleanPath,
      wsMaxEarlyData = wsEd,
      host = host,
      serviceName = serviceName,
      allowInsecure = allowInsecure,
      tag = tag
    )
  }

  private fun buildVlessJsonOutbound(p: VlessParts, resolvedIp: String? = null): JsonObject? {
    if (p.security == "reality" && p.pbk.isBlank()) return null
    return buildJsonObject {
      put("type", "vless")
      put("tag", p.tag)
      put("server", resolvedIp ?: p.server)
      put("server_port", p.port)
      put("uuid", p.uuid)
      put("connect_timeout", "4s")
      if (!p.safeFlow.isNullOrBlank()) put("flow", p.safeFlow)

      if (p.security == "reality") {
        putJsonObject("tls") {
          put("enabled", true)
          put("server_name", p.sni)
          putJsonObject("utls") {
            put("enabled", true)
            put("fingerprint", p.fp)
          }
          putJsonObject("reality") {
            put("enabled", true)
            put("public_key", p.pbk)
            if (p.safeSid.isNotBlank()) put("short_id", p.safeSid)
          }
        }
      } else if (p.security == "tls") {
        putJsonObject("tls") {
          put("enabled", true)
          put("server_name", p.sni)
          if (p.allowInsecure) put("insecure", true)
          if (p.alpn.isNotEmpty()) {
            putJsonArray("alpn") { p.alpn.forEach { add(it) } }
          }
          putJsonObject("utls") {
            put("enabled", true)
            put("fingerprint", p.fp)
          }
        }
      }

      when (p.transport) {
        "ws", "websocket" -> putJsonObject("transport") {
          put("type", "ws")
          put("path", p.path)
          if (p.host.isNotBlank()) {
            putJsonObject("headers") { put("Host", p.host) }
          }
          if (p.wsMaxEarlyData > 0) {
            put("max_early_data", p.wsMaxEarlyData)
            put("early_data_header_name", "Sec-WebSocket-Protocol")
          }
        }
        "grpc" -> putJsonObject("transport") {
          put("type", "grpc")
          if (p.serviceName.isNotBlank()) put("service_name", p.serviceName)
        }
        "http", "h2" -> putJsonObject("transport") {
          put("type", "http")
          put("path", p.path)
          if (p.host.isNotBlank()) {
            putJsonArray("host") { add(p.host) }
          }
        }
      }
    }
  }

  private fun splitWsEarlyData(rawPath: String): Pair<String, Int> {
    val match = WS_ED_REGEX.find(rawPath) ?: return rawPath to 0
    val edVal = match.groupValues[2].toIntOrNull()?.coerceIn(1, 4096) ?: 0
    val prefix = match.groupValues[1]
    val suffix = match.groupValues[3]
    val replacement = when {
      prefix == "?" && suffix == "&" -> "?"
      prefix == "&" && suffix == "&" -> "&"
      else -> ""
    }
    val cleaned = rawPath.replaceRange(match.range, replacement).ifBlank { "/" }
    return (if (cleaned.startsWith("/")) cleaned else "/$cleaned") to edVal
  }

  private fun parseHostPort(hostPort: String): Pair<String, Int>? {
    if (hostPort.startsWith("[")) {
      val endBracket = hostPort.indexOf(']')
      if (endBracket <= 1) return null
      val host = hostPort.substring(1, endBracket)
      val rest = hostPort.substring(endBracket + 1)
      val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else 443
      return host to port
    }
    val colonIdx = hostPort.lastIndexOf(':')
    return if (colonIdx > 0) {
      val host = hostPort.substring(0, colonIdx)
      val port = hostPort.substring(colonIdx + 1).toIntOrNull() ?: return null
      host to port
    } else {
      hostPort to 443
    }
  }

  private fun safeQueryDecode(s: String): String =
    runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

  private fun downloadUrl(
    urlString: String,
    connectTimeoutMs: Int = 8000,
    readTimeoutMs: Int = 8000
  ): String {
    var curUrl = urlString
    for (redirect in 0 until 5) {
      val conn = (URL(curUrl).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "v2rayNG/1.8.5")
      }
      try {
        val code = conn.responseCode
        if (code in listOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, 307, 308)) {
          curUrl = conn.getHeaderField("Location") ?: break
          continue
        }
        if (code in 200..299) {
          return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
        break
      } finally {
        conn.disconnect()
      }
    }
    throw IllegalStateException("Network response error: $urlString")
  }
}

@Composable
private fun DesktopVpnDialog(close: () -> Unit) {
  val isRunning = ByeDpiBridge.isRunning.value
  val isConnecting = DesktopSingBoxService.isConnectingState.value
  val statusDetail = DesktopSingBoxService.statusDetailState.value

  var customMode by remember { mutableStateOf(DesktopSingBoxService.customModeState.value) }
  var customKey by remember { mutableStateOf(DesktopSingBoxService.customKeyState.value) }
  var serverLimit by remember { mutableStateOf(DesktopSingBoxService.serverLimitState.value) }
  var autoRoute by remember { mutableStateOf(DesktopSingBoxService.autoRouteSimplexState.value) }
  var selectedCountry by remember { mutableStateOf(DesktopSingBoxService.countryState.value) }
  val clipboard = LocalClipboardManager.current

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = close
      ),
    contentAlignment = Alignment.Center
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .widthIn(min = 380.dp, max = 540.dp)
        .padding(20.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        ),
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
              imageVector = ShieldIcon,
              contentDescription = null,
              tint = if (isRunning) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
              modifier = Modifier.size(28.dp)
            )
            Column {
              Text(
                text = "In-App VPN (sing-box)",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colors.onSurface
              )
              Text(
                text = when {
                  isConnecting -> statusDetail.ifBlank { "Connecting..." }
                  isRunning -> statusDetail.ifBlank { "Connected • SOCKS5 :20808" }
                  else -> statusDetail.ifBlank { "Disconnected" }
                },
                fontSize = 12.5.sp,
                color = if (isRunning) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
              )
            }
          }
          TextButton(onClick = close) {
            Text("Close", color = MaterialTheme.colors.secondary)
          }
        }

        // Mode switcher: Free Auto Pool / Custom VLESS
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          listOf(false to "Free Auto Pool", true to "Custom VLESS / Sub").forEach { (isCustom, label) ->
            val selected = customMode == isCustom
            Box(
              modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(
                  if (selected) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                  else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
                )
                .clickable {
                  customMode = isCustom
                  DesktopSingBoxService.savePrefs(customMode = isCustom)
                }
                .padding(vertical = 10.dp),
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
              )
            }
          }
        }

        // Regional VLESS parser country selector
        AnimatedVisibility(visible = !customMode) {
          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = "VLESS Parser Country",
                fontSize = 12.5.sp,
                color = MaterialTheme.colors.secondary
              )
              Text(
                text = "${selectedCountry.flag} ${selectedCountry.displayName}",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.primary
              )
            }
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              DesktopSingboxCountry.entries.forEach { country ->
                val selected = selectedCountry == country
                Box(
                  modifier = Modifier
                    .clip(CircleShape)
                    .background(
                      if (selected) MaterialTheme.colors.primary.copy(alpha = 0.24f)
                      else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
                    )
                    .border(
                      width = if (selected) 1.dp else 0.5.dp,
                      color = if (selected) MaterialTheme.colors.primary.copy(alpha = 0.55f)
                      else MaterialTheme.colors.onSurface.copy(alpha = 0.14f),
                      shape = CircleShape
                    )
                    .clickable(enabled = !isConnecting) {
                      selectedCountry = country
                      DesktopSingBoxService.savePrefs(country = country)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                  Text(
                    text = "${country.flag} ${country.code}",
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
                  )
                }
              }
            }
          }
        }

        if (customMode) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            OutlinedTextField(
              value = customKey,
              onValueChange = {
                customKey = it
                DesktopSingBoxService.savePrefs(customKey = it)
              },
              label = { Text("VLESS URI, Subscription URL, Base64 or JSON") },
              maxLines = 4,
              modifier = Modifier.weight(1f)
            )
            TextButton(onClick = {
              clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let {
                customKey = it
                DesktopSingBoxService.savePrefs(customKey = it)
              }
            }) {
              Text("Paste")
            }
          }
        }

        // Max servers for urltest pool
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(
            text = "Max servers in auto-test pool: $serverLimit",
            fontSize = 12.5.sp,
            color = MaterialTheme.colors.secondary
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(10, 25, 50, 100).forEach { limit ->
              val selected = serverLimit == limit
              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(12.dp))
                  .background(
                    if (selected) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                    else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
                  )
                  .clickable {
                    serverLimit = limit
                    DesktopSingBoxService.savePrefs(serverLimit = limit)
                  }
                  .padding(horizontal = 14.dp, vertical = 6.dp)
              ) {
                Text(
                  text = "$limit",
                  fontSize = 13.sp,
                  fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                  color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
                )
              }
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(
            text = "Auto-route SimpleX via SOCKS5 (:20808)",
            fontSize = 13.5.sp,
            color = MaterialTheme.colors.onSurface,
            modifier = Modifier.weight(1f)
          )
          LiquidSwitch(
            checked = autoRoute,
            onCheckedChange = {
              autoRoute = it
              DesktopSingBoxService.savePrefs(autoRouteSimplex = it)
            }
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically
        ) {
          if (isRunning && !isConnecting) {
            OutlinedButton(
              onClick = {
                DesktopSingBoxService.savePrefs(
                  serverLimit = serverLimit,
                  customMode = customMode,
                  customKey = customKey,
                  autoRouteSimplex = autoRoute,
                  country = selectedCountry
                )
                DesktopSingBoxService.restart()
              },
              shape = RoundedCornerShape(14.dp)
            ) {
              Text("Restart")
            }
            Spacer(Modifier.width(8.dp))
          }
          Button(
            onClick = {
              DesktopSingBoxService.savePrefs(
                serverLimit = serverLimit,
                customMode = customMode,
                customKey = customKey,
                autoRouteSimplex = autoRoute,
                country = selectedCountry
              )
              DesktopSingBoxService.toggle()
            },
            enabled = !isConnecting,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
              backgroundColor = if (isRunning) MaterialTheme.colors.error else MaterialTheme.colors.primary,
              contentColor = Color.White
            )
          ) {
            if (isConnecting) {
              CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = Color.White
              )
              Spacer(Modifier.width(8.dp))
              Text("Connecting...")
            } else {
              Text(if (isRunning) "Disconnect" else "Connect")
            }
          }
        }
      }
    }
  }
}
