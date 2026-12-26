package chat.simplex.app

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import chat.simplex.common.model.ChatModel.controller
import chat.simplex.common.model.NetCfg
import chat.simplex.common.model.NetworkProxy
import chat.simplex.common.model.NetworkProxyAuth
import chat.simplex.common.platform.HapticPattern
import chat.simplex.common.platform.RichHaptics
import chat.simplex.common.views.chatlist.ByeDpiBridge
import chat.simplex.common.views.helpers.withBGApi
import org.json.JSONArray
import org.json.JSONObject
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
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

enum class SingboxCountry(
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
    fun fromCode(code: String?): SingboxCountry =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: RU
  }
}

object SingBoxService {

  private const val TAG = "SingBoxService"
  private const val LOCAL_PORT = 20808
  private var process: Process? = null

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

  private const val PREFS_NAME = "singbox_preferences"
  private const val KEY_SERVER_LIMIT = "server_limit"
  private const val KEY_CUSTOM_MODE = "custom_mode"
  private const val KEY_CUSTOM_KEY = "custom_key"
  private const val KEY_COUNTRY_CODE = "parser_country_code"
  const val DEFAULT_SERVER_LIMIT = 25

  fun getServerLimit(context: Context): Int {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return sp.getInt(KEY_SERVER_LIMIT, DEFAULT_SERVER_LIMIT)
  }

  fun setServerLimit(context: Context, limit: Int) {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putInt(KEY_SERVER_LIMIT, limit).apply()
  }

  fun isCustomMode(context: Context): Boolean {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return sp.getBoolean(KEY_CUSTOM_MODE, false)
  }

  fun setCustomMode(context: Context, enabled: Boolean) {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putBoolean(KEY_CUSTOM_MODE, enabled).apply()
  }

  fun getCustomKey(context: Context): String {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return sp.getString(KEY_CUSTOM_KEY, "") ?: ""
  }

  fun setCustomKey(context: Context, key: String) {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putString(KEY_CUSTOM_KEY, key.trim()).apply()
  }

  fun getCountry(context: Context): SingboxCountry {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val country = SingboxCountry.fromCode(sp.getString(KEY_COUNTRY_CODE, SingboxCountry.RU.code))
    if (selectedCountryState.value != country) {
      Handler(Looper.getMainLooper()).post { selectedCountryState.value = country }
    }
    return country
  }

  fun setCountry(context: Context, country: SingboxCountry) {
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putString(KEY_COUNTRY_CODE, country.code).apply()
    Handler(Looper.getMainLooper()).post { selectedCountryState.value = country }
  }

  @Volatile
  var isRunning = false
    private set

  // Reactive states for Material 3 Expressive UI
  val isConnectingState = mutableStateOf(false)
  val statusDetailState = mutableStateOf("")
  val selectedCountryState = mutableStateOf(SingboxCountry.RU)

  private fun updateUiState(
    running: Boolean? = null,
    connecting: Boolean? = null,
    detail: String? = null,
    haptic: HapticPattern? = null
  ) {
    Handler(Looper.getMainLooper()).post {
      if (running != null) ByeDpiBridge.isRunning.value = running
      if (connecting != null) isConnectingState.value = connecting
      if (detail != null) statusDetailState.value = detail
      if (haptic != null) RichHaptics.perform(haptic)
    }
  }

  fun toggle(context: Context) {
    if (isRunning) {
      stop()
      RichHaptics.perform(HapticPattern.TOGGLE_OFF)
      showToast(context, "Proxy disconnected")
    } else {
      start(context)
    }
  }

  fun restart(context: Context) {
    stopInternal(disableProxy = false, updateUi = true)
    updateUiState(connecting = true, detail = "Restarting tunnel...")
    thread(name = "SingBoxRestarter") {
      Thread.sleep(500)
      start(context)
    }
  }

  fun start(context: Context) {
    if (isRunning) return

    updateUiState(connecting = true, detail = "Preparing config...")

    thread(name = "SingBoxStarter") {
      try {
        val configFile = prepareConfig(context)
        val binaryFile = File(context.applicationInfo.nativeLibraryDir, "libsingbox.so")

        if (!binaryFile.exists()) {
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: libsingbox.so not found",
            haptic = HapticPattern.ERROR
          )
          showToast(context, "Error: libsingbox.so not found")
          return@thread
        }

        try {
          binaryFile.setExecutable(true)
        } catch (_: Exception) {}

        updateUiState(detail = "Starting core...")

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
        thread(name = "SingBoxLogReader") {
          try {
            proc.inputStream.bufferedReader().useLines { lines ->
              lines.forEach { line ->
                val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
                Log.d(TAG, clean)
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
          } catch (_: Exception) {}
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
          // Automatically enable SOCKS5 proxy inside SimpleX
          applySimplexSocksProxy(enable = true)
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

          val countryTag = if (isCustomMode(context)) "Custom" else getCountry(context).code
          if (verified) {
            updateUiState(
              running = true,
              connecting = false,
              detail = "Verified ($countryTag) • SOCKS5 :$LOCAL_PORT",
              haptic = HapticPattern.SUCCESS
            )
            showToast(context, "Proxy connected & verified ($countryTag :$LOCAL_PORT)")
          } else {
            val logNote = if (lastLog.isNotBlank()) " | Log: $lastLog" else ""
            updateUiState(
              running = true,
              connecting = false,
              detail = "Open :$LOCAL_PORT (check: $testError)",
              haptic = HapticPattern.WARNING
            )
            showToast(context, "Proxy open, but test failed: $testError$logNote")
          }
        } else {
          val errorDetail = if (!proc.isAlive) {
            val exitCode = proc.exitValue()
            val msg = if (lastLog.isNotBlank()) lastLog else "exit code $exitCode"
            "crashed: $msg"
          } else {
            "port $LOCAL_PORT timeout"
          }
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: $errorDetail",
            haptic = HapticPattern.ERROR
          )
          showToast(context, "Error: $errorDetail")
        }
      } catch (e: Exception) {
        stopInternal(disableProxy = true, updateUi = false)
        updateUiState(
          running = false,
          connecting = false,
          detail = "Failure: ${e.message}",
          haptic = HapticPattern.ERROR
        )
        showToast(context, "Failure: ${e.message}")
      }
    }
  }

  fun stop() {
    stopInternal(disableProxy = true, updateUi = true)
  }

  private fun stopInternal(disableProxy: Boolean, updateUi: Boolean) {
    try {
      process?.destroy()
      process?.destroyForcibly()
      process = null
    } catch (_: Exception) {}
    isRunning = false
    if (disableProxy) {
      applySimplexSocksProxy(enable = false)
    }
    if (updateUi) {
      updateUiState(running = false, connecting = false, detail = "")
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
      }.onFailure { e ->
        Log.w(TAG, "Failed to update SimpleX SOCKS proxy (enable=$enable): ${e.message}")
      }
    }
  }

  private fun prepareConfig(context: Context): File {
    val configFile = File(context.filesDir, "singbox_active.json")
    val country = getCountry(context)
    val root = JSONObject()

    root.put("log", JSONObject().apply {
      put("level", "info")
      put("timestamp", true)
    })

    val socksInbound = JSONObject().apply {
      put("type", "socks")
      put("tag", "socks-in")
      put("listen", "127.0.0.1")
      put("listen_port", LOCAL_PORT)
    }
    root.put("inbounds", JSONArray().apply { put(socksInbound) })

    val cleanOutbounds = JSONArray()
    val targetTag: String

    if (isCustomMode(context) && getCustomKey(context).isNotBlank()) {
      val rawKey = getCustomKey(context)
      val parsedOutbounds = resolveCustomOutbounds(rawKey)
      if (parsedOutbounds.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, parsedOutbounds, context, preserveOrder = false)
      } else {
        throw IllegalArgumentException("Could not parse VLESS link, JSON, or subscription.")
      }
    } else {
      val savedLimit = getServerLimit(context)
      val fetchLimit = if (savedLimit <= 0) 60 else savedLimit
      val combinedOutbounds = fetchHybridRegionalOutbounds(country, fetchLimit)

      if (combinedOutbounds.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, combinedOutbounds, context, preserveOrder = true)
      } else if (configFile.exists() && configFile.length() > 50) {
        return configFile
      } else {
        throw IllegalStateException("Failed to download server list for ${country.code}")
      }
    }

    cleanOutbounds.put(JSONObject().apply {
      put("type", "direct")
      put("tag", "direct")
    })

    root.put("outbounds", cleanOutbounds)

    // Route DNS through the active tunnel so ISP/TSPU blocking of 1.1.1.1 cannot break resolution.
    // All outbound server hostnames are pre-resolved to IPv4 in Kotlin, avoiding DNS bootstrap loops.
    val dns = JSONObject().apply {
      val servers = JSONArray().apply {
        put(JSONObject().apply {
          put("tag", "proxy-dns")
          put("address", "tcp://8.8.8.8")
          put("detour", targetTag)
        })
        put(JSONObject().apply {
          put("tag", "direct-dns")
          put("address", country.directDnsIp)
          put("detour", "direct")
        })
      }
      put("servers", servers)
      put("strategy", "prefer_ipv4")
    }
    root.put("dns", dns)

    val route = JSONObject().apply {
      val rules = JSONArray().apply {
        put(JSONObject().apply {
          put("inbound", JSONArray().apply { put("socks-in") })
          put("outbound", targetTag)
        })
      }
      put("rules", rules)
      put("final", "direct")
    }
    root.put("route", route)

    configFile.writeText(root.toString(2))
    return configFile
  }

  private fun sourcesForCountry(country: SingboxCountry): List<RegionalSource> = when (country) {
    SingboxCountry.RU -> RU_SOURCES
    SingboxCountry.IR -> IR_SOURCES
    SingboxCountry.CN -> CN_SOURCES
    SingboxCountry.TR -> TR_SOURCES
    SingboxCountry.BY -> BY_SOURCES
    SingboxCountry.TM -> TM_SOURCES
    SingboxCountry.GLOBAL -> GLOBAL_SOURCES
  }

  private fun fetchHybridRegionalOutbounds(
    country: SingboxCountry,
    limit: Int
  ): List<JSONObject> {
    val sources = sourcesForCountry(country)
    updateUiState(detail = "${country.flag} ${country.code}: fetching server lists...")

    val fetchPool = Executors.newFixedThreadPool(minOf(7, sources.size + 1))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()
    var rawFallbacks: List<JSONObject> = emptyList()

    try {
      val fallbackFuture = fetchPool.submit(Callable { downloadVerifiedFallbackOutbounds() })
      val regionalTasks = sources.map { src ->
        Callable {
          val text = downloadSourceWithMirrors(src, country.preferCdnFirst)
          if (text.isNullOrBlank()) emptyList() else extractAndScoreVless(text, country, src)
        }
      }
      val futures = fetchPool.invokeAll(regionalTasks, 12, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          try {
            rawCandidates.addAll(f.get())
          } catch (_: Exception) {}
        }
      }
      try {
        rawFallbacks = fallbackFuture.get(5, TimeUnit.SECONDS)
      } catch (_: Exception) {}
    } catch (e: Exception) {
      Log.w(TAG, "Hybrid fetch error (${country.code}): ${e.message}")
    } finally {
      fetchPool.shutdownNow()
    }

    // 1. Probe regional VLESS candidates with real TLS+SNI handshake (eliminates TSPU blackholes)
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
            try {
              f.get()?.let { alive.add(it) }
            } catch (_: Exception) {}
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "TLS probe error (${country.code}): ${e.message}")
      } finally {
        probePool.shutdownNow()
      }

      val rankedAlive = alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
      val maxPerSourceFinal = maxOf(5, (limit / sources.size.coerceAtLeast(1)) + 3)
      val finalSourceCount = HashMap<String, Int>()
      val selected = ArrayList<JSONObject>(limit)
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

    // 2. Pre-resolve and TCP-probe verified fallback outbounds so dead fallbacks are skipped
    val aliveFallbacks = if (rawFallbacks.isNotEmpty()) {
      probeAndPrepareFallbacks(rawFallbacks.shuffled().take(36), maxOf(8, limit / 2), country.maxLatencyMs)
    } else {
      emptyList()
    }

    // 3. Interleave verified fallbacks with TLS-verified regional VLESS nodes
    // Placing a verified fallback early guarantees urltest never stalls on a stale free key
    val result = ArrayList<JSONObject>(limit)
    var rIdx = 0
    var fIdx = 0
    while (result.size < limit && (rIdx < aliveRegional.size || fIdx < aliveFallbacks.size)) {
      if (fIdx < aliveFallbacks.size && (result.size % 3 == 0 || rIdx >= aliveRegional.size)) {
        result.add(aliveFallbacks[fIdx++])
      } else if (rIdx < aliveRegional.size) {
        result.add(aliveRegional[rIdx++])
      }
    }

    Log.i(
      TAG,
      "Hybrid parser (${country.code}): scraped=${rawCandidates.size}, tlsAliveRegional=${aliveRegional.size}, aliveFallbacks=${aliveFallbacks.size}, final=${result.size}"
    )
    return result
  }

  private fun probeAndPrepareFallbacks(
    candidates: List<JSONObject>,
    maxCount: Int,
    timeoutMs: Int
  ): List<JSONObject> {
    val pool = Executors.newFixedThreadPool(16)
    val alive = mutableListOf<Pair<Int, JSONObject>>()
    try {
      val tasks = candidates.map { ob ->
        Callable {
          val server = ob.optString("server").trim()
          val port = ob.optInt("server_port", 0)
          if (server.isBlank() || port !in 1..65535) return@Callable null
          val ip = resolveIpv4(server) ?: return@Callable null
          if (isBogonOrLocalHost(ip)) return@Callable null
          val tlsObj = ob.optJSONObject("tls")
          val rtt = if (tlsObj != null && tlsObj.optBoolean("enabled", false)) {
            val sni = tlsObj.optString("server_name").ifBlank { server }
            probeTlsLatency(ip, port, sni, timeoutMs.coerceAtLeast(500))
          } else {
            measureTcpLatency(ip, port, timeoutMs.coerceAtLeast(450))
          }
          if (rtt in 1..(timeoutMs + 300)) {
            val prepared = prepareResolvedOutbound(ob, server, ip)
            rtt to prepared
          } else null
        }
      }
      val futures = pool.invokeAll(tasks, 8, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          try {
            f.get()?.let { alive.add(it) }
          } catch (_: Exception) {}
        }
      }
    } catch (_: Exception) {
    } finally {
      pool.shutdownNow()
    }
    return alive.sortedBy { it.first }.take(maxCount).map { it.second }
  }

  private fun prepareResolvedOutbound(original: JSONObject, originalServer: String, resolvedIp: String): JSONObject {
    val copy = JSONObject(original.toString())
    val tls = copy.optJSONObject("tls")
    if (tls != null && tls.optBoolean("enabled", false) && tls.optString("server_name").isBlank() && !isIpLiteral(originalServer)) {
      tls.put("server_name", originalServer)
    }
    val transport = copy.optJSONObject("transport")
    if (transport != null && transport.optString("type") == "ws" && !isIpLiteral(originalServer)) {
      val headers = transport.optJSONObject("headers") ?: JSONObject().also { transport.put("headers", it) }
      if (headers.optString("Host").isBlank()) {
        headers.put("Host", originalServer)
      }
    }
    copy.put("server", resolvedIp)
    copy.put("connect_timeout", "4s")
    return copy
  }

  private fun downloadVerifiedFallbackOutbounds(): List<JSONObject> {
    for (url in SUBSCRIPTION_URLS) {
      try {
        val rawJson = downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
        if (rawJson.isBlank()) continue
        val sourceRoot = JSONObject(rawJson)
        val sourceOutbounds = sourceRoot.optJSONArray("outbounds") ?: continue
        val out = mutableListOf<JSONObject>()
        for (i in 0 until sourceOutbounds.length()) {
          val ob = sourceOutbounds.getJSONObject(i)
          val type = ob.optString("type")
          if (type == "direct" || type == "block" || type == "dns" || type == "urltest" || type == "selector") continue
          out.add(ob)
        }
        if (out.isNotEmpty()) return out
      } catch (e: Exception) {
        Log.d(TAG, "Verified fallback failed ($url): ${e.message}")
      }
    }
    return emptyList()
  }

  private fun downloadSourceWithMirrors(source: RegionalSource, preferCdnFirst: Boolean): String? {
    for (url in source.mirrorUrls(preferCdnFirst)) {
      try {
        val text = downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
        if (text.isNotBlank()) return text
      } catch (e: Exception) {
        Log.d(TAG, "Mirror failed ($url): ${e.message}")
      }
    }
    return null
  }

  private fun extractAndScoreVless(
    rawBody: String,
    country: SingboxCountry,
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
    country: SingboxCountry,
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
      SingboxCountry.RU, SingboxCountry.BY -> {
        if (parsed.security == "reality") score += 35
        if (parsed.safeFlow != null) score += 20
        if (parsed.transport == "tcp" || parsed.transport == "grpc") score += 10
        if (RU_SNI_HINTS.any { sniLow.contains(it) }) score += 18
        if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 12
        if (country == SingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
          score -= 15
        }
      }

      SingboxCountry.IR -> {
        if (parsed.security == "reality") score += 30
        if ((parsed.transport == "ws" || parsed.transport == "websocket") && parsed.security == "tls") score += 26
        if (parsed.transport == "grpc" && parsed.security == "tls") score += 22
        if (parsed.port in IR_TLS_PORTS) score += 14
        if (parsed.fp in setOf("chrome", "firefox", "randomized", "random")) score += 10
      }

      SingboxCountry.CN -> {
        if (parsed.security == "reality" && parsed.safeFlow != null) score += 40
        else if (parsed.security == "reality") score += 25
        if (parsed.transport in setOf("ws", "websocket", "grpc") && parsed.security == "tls" && parsed.port == 443) score += 20
        if (parsed.allowInsecure) score -= 35
        if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
      }

      SingboxCountry.TM -> {
        if (parsed.security == "reality" && parsed.port == 443) score += 40
        if (parsed.transport in setOf("ws", "websocket", "grpc") && parsed.port in IR_TLS_PORTS) score += 20
      }

      SingboxCountry.TR, SingboxCountry.GLOBAL -> {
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
    return try {
      InetAddress.getAllByName(clean)
        .firstOrNull { it is Inet4Address }
        ?.hostAddress
    } catch (_: Exception) {
      null
    }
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

  /**
   * Performs a real TCP + TLS ClientHello/ServerHello probe with SNI.
   * Unlike plain TCP connect, this immediately filters out DPI/TSPU-blackholed IPs and non-TLS hosts.
   */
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
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && sni.isNotBlank() && !isIpLiteral(sni)) {
        try {
          val sslParams = s.sslParameters
          sslParams.serverNames = listOf(SNIHostName(sni))
          s.sslParameters = sslParams
        } catch (_: Exception) {}
      }
      s.soTimeout = timeoutMs
      s.startHandshake()
      (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
    } catch (_: Exception) {
      -1
    } finally {
      try { sslSock?.close() } catch (_: Exception) {}
      try { rawSock.close() } catch (_: Exception) {}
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
    cleanOutbounds: JSONArray,
    rawOutbounds: List<JSONObject>,
    context: Context,
    preserveOrder: Boolean
  ): String {
    val limit = getServerLimit(context)
    val selected = if (limit in 1 until rawOutbounds.size) {
      if (preserveOrder) rawOutbounds.take(limit) else rawOutbounds.shuffled().take(limit)
    } else {
      rawOutbounds
    }

    val usedTags = mutableSetOf<String>()
    val proxyTags = JSONArray()

    for ((index, ob) in selected.withIndex()) {
      val rawTag = ob.optString("tag").ifBlank { "proxy" }
      var cleanTag = rawTag.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
      if (cleanTag.isBlank()) cleanTag = "proxy"
      if (cleanTag.length > 24) cleanTag = cleanTag.substring(0, 24)

      var uniqueTag = cleanTag
      if (usedTags.contains(uniqueTag) || uniqueTag == "direct" || uniqueTag == "auto") {
        uniqueTag = "${cleanTag}_$index"
      }
      usedTags.add(uniqueTag)
      ob.put("tag", uniqueTag)
      if (!ob.has("connect_timeout")) {
        ob.put("connect_timeout", "4s")
      }

      cleanOutbounds.put(ob)
      proxyTags.put(uniqueTag)
    }

    return if (proxyTags.length() > 1) {
      val urlTestGroup = JSONObject().apply {
        put("type", "urltest")
        put("tag", "auto")
        put("outbounds", proxyTags)
        put("url", "https://connectivitycheck.gstatic.com/generate_204")
        put("interval", "2m")
        put("tolerance", 150)
      }
      cleanOutbounds.put(urlTestGroup)
      "auto"
    } else if (proxyTags.length() == 1) {
      proxyTags.getString(0)
    } else {
      "direct"
    }
  }

  private fun resolveCustomOutbounds(rawInput: String): List<JSONObject> {
    var input = rawInput.trim().removeSurrounding("\"").removeSurrounding("'")

    try {
      val file = File(input)
      if (file.exists() && file.isFile) {
        input = file.readText().trim()
      }
    } catch (_: Exception) {}

    val content = if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
      try {
        val downloaded = downloadUrl(input)
        decodeBase64Safely(downloaded.trim())
      } catch (e: Exception) {
        Log.e(TAG, "Failed downloading subscription URL: ${e.message}")
        input
      }
    } else {
      decodeBase64Safely(input)
    }

    val results = mutableListOf<JSONObject>()

    if (content.startsWith("{") && content.contains("\"outbounds\"")) {
      try {
        val json = JSONObject(content)
        val outbounds = json.optJSONArray("outbounds") ?: JSONArray()
        for (i in 0 until outbounds.length()) {
          val ob = outbounds.getJSONObject(i)
          val type = ob.optString("type")
          if (type == "direct" || type == "block" || type == "dns" || type == "urltest" || type == "selector") continue
          val srv = ob.optString("server").trim()
          val resolved = if (srv.isNotBlank()) resolveIpv4(srv) else null
          results.add(if (resolved != null) prepareResolvedOutbound(ob, srv, resolved) else ob)
        }
        if (results.isNotEmpty()) return results
      } catch (_: Exception) {}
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
    ) {
      return input
    }

    var clean = input.replace("\\s".toRegex(), "")
    val remainder = clean.length % 4
    if (remainder != 0) {
      clean += "=".repeat(4 - remainder)
    }

    return try {
      val decodedBytes = Base64.decode(clean, Base64.DEFAULT or Base64.URL_SAFE)
      val decoded = String(decodedBytes, StandardCharsets.UTF_8).trim().removePrefix("\uFEFF")

      if (decoded.contains("vless://", ignoreCase = true) || decoded.startsWith("{")) {
        decoded
      } else {
        input
      }
    } catch (e: Exception) {
      Log.w(TAG, "Base64 decode failed: ${e.message}")
      input
    }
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

    val params = HashMap<String, String>()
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
      try { URLDecoder.decode(rawFragment, "UTF-8") } catch (_: Exception) { rawFragment }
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

  private fun buildVlessJsonOutbound(p: VlessParts, resolvedIp: String? = null): JSONObject? {
    if (p.security == "reality" && p.pbk.isBlank()) return null
    return JSONObject().apply {
      put("type", "vless")
      put("tag", p.tag)
      put("server", resolvedIp ?: p.server)
      put("server_port", p.port)
      put("uuid", p.uuid)
      put("connect_timeout", "4s")

      if (!p.safeFlow.isNullOrBlank()) {
        put("flow", p.safeFlow)
      }

      if (p.security == "reality") {
        put("tls", JSONObject().apply {
          put("enabled", true)
          put("server_name", p.sni)
          put("utls", JSONObject().apply {
            put("enabled", true)
            put("fingerprint", p.fp)
          })
          put("reality", JSONObject().apply {
            put("enabled", true)
            put("public_key", p.pbk)
            if (p.safeSid.isNotBlank()) put("short_id", p.safeSid)
          })
        })
      } else if (p.security == "tls") {
        put("tls", JSONObject().apply {
          put("enabled", true)
          put("server_name", p.sni)
          if (p.allowInsecure) put("insecure", true)
          if (p.alpn.isNotEmpty()) {
            put("alpn", JSONArray().apply { p.alpn.forEach { put(it) } })
          }
          put("utls", JSONObject().apply {
            put("enabled", true)
            put("fingerprint", p.fp)
          })
        })
      }

      if (p.transport == "ws" || p.transport == "websocket") {
        put("transport", JSONObject().apply {
          put("type", "ws")
          put("path", p.path)
          if (p.host.isNotBlank()) {
            put("headers", JSONObject().apply {
              put("Host", p.host)
            })
          }
          if (p.wsMaxEarlyData > 0) {
            put("max_early_data", p.wsMaxEarlyData)
            put("early_data_header_name", "Sec-WebSocket-Protocol")
          }
        })
      } else if (p.transport == "grpc") {
        put("transport", JSONObject().apply {
          put("type", "grpc")
          if (p.serviceName.isNotBlank()) {
            put("service_name", p.serviceName)
          }
        })
      } else if (p.transport == "http" || p.transport == "h2") {
        put("transport", JSONObject().apply {
          put("type", "http")
          put("path", p.path)
          if (p.host.isNotBlank()) {
            put("host", JSONArray().apply { put(p.host) })
          }
        })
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
    try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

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
        if (code == HttpURLConnection.HTTP_MOVED_PERM ||
          code == HttpURLConnection.HTTP_MOVED_TEMP ||
          code == 307 || code == 308
        ) {
          val loc = conn.getHeaderField("Location") ?: break
          curUrl = loc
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

  private fun showToast(context: Context, msg: String) {
    Handler(Looper.getMainLooper()).post {
      Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
  }
}
