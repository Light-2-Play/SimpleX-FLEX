package chat.simplex.app

import android.content.Context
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
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class SingboxCountry(
  val code: String,
  val displayName: String,
  val flag: String,
  val preferCdnFirst: Boolean,
  val maxLatencyMs: Int
) {
  RU("RU", "Russia", "🇷🇺", preferCdnFirst = false, maxLatencyMs = 450),
  IR("IR", "Iran", "🇮🇷", preferCdnFirst = true, maxLatencyMs = 650),
  CN("CN", "China", "🇨🇳", preferCdnFirst = true, maxLatencyMs = 600),
  TR("TR", "Turkey", "🇹🇷", preferCdnFirst = false, maxLatencyMs = 500),
  BY("BY", "Belarus", "🇧🇾", preferCdnFirst = false, maxLatencyMs = 450),
  TM("TM", "Turkmenistan", "🇹🇲", preferCdnFirst = true, maxLatencyMs = 750),
  GLOBAL("ALL", "Global", "🌐", preferCdnFirst = false, maxLatencyMs = 500);

  companion object {
    fun fromCode(code: String?): SingboxCountry =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: RU
  }
}

object SingBoxService {

  private const val TAG = "SingBoxService"
  private const val LOCAL_PORT = 20808
  private var process: Process? = null

  // Verified prebuilt sing-box JSON pools used as reliable safety layer & fallback
  private val SUBSCRIPTION_URLS = listOf(
    "https://github.com/Au1rxx/free-vpn-subscriptions/raw/main/output/singbox.json",
    "https://cdn.jsdelivr.net/gh/awesome-vpn/awesome-vpn@master/sing-box.json",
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

  private data class ScoredVlessCandidate(
    val dedupKey: String,
    val sourceTag: String,
    val host: String,
    val port: Int,
    val outbound: JSONObject,
    val score: Int,
    val latencyMs: Int = -1
  )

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
  private val REALITY_PBK_REGEX = Regex("^[A-Za-z0-9_+/=-]{42,44}$")
  private val REALITY_SID_REGEX = Regex("^[0-9a-fA-F]{0,16}$")
  private val WS_ED_REGEX = Regex("([?&])ed=(\\d+)(&)?")

  private val RU_SNI_HINTS = listOf(
    "yandex", "vk.com", "ozon", "wildberries", "sber", "tbank", "gosuslugi", "mail.ru",
    "max.ru", "avito", "kinopoisk", "rutube", "yahoo", "microsoft", "apple", "samsung", "cloudflare"
  )
  private val EU_REMARK_HINTS = listOf("DE", "NL", "FI", "SE", "EE", "LV", "LT", "PL", "FR", "GB", "CH", "AT", "🇩🇪", "🇳🇱", "🇫🇮", "🇸🇪")
  private val ASIA_REMARK_HINTS = listOf("JP", "SG", "HK", "TW", "KR", "US", "🇯🇵", "🇸🇬", "🇭🇰", "🇹🇼", "🇰🇷", "🇺🇸")
  private val IR_TLS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)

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

        var lastLog = ""
        thread(name = "SingBoxLogReader") {
          try {
            proc.inputStream.bufferedReader().useLines { lines ->
              lines.forEach { line ->
                val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
                Log.d(TAG, clean)
                if (clean.contains("FATAL", ignoreCase = true) ||
                  clean.contains("ERROR", ignoreCase = true) ||
                  clean.contains("panic", ignoreCase = true)
                ) {
                  lastLog = clean
                } else if (lastLog.isEmpty()) {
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
          updateUiState(running = true, detail = "Verifying route...")

          // Give sing-box urltest a moment to elect the fastest working outbound
          Thread.sleep(1200)

          val testUrls = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://connectivitycheck.gstatic.com/generate_204"
          )
          var verified = false
          var testError = ""
          for (attempt in 0 until 4) {
            if (attempt > 0) Thread.sleep(800)
            val probeUrl = testUrls[attempt % testUrls.size]
            try {
              val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LOCAL_PORT))
              val conn = (URL(probeUrl).openConnection(socksProxy) as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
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
      val country = getCountry(context)
      val savedLimit = getServerLimit(context)
      val fetchLimit = if (savedLimit <= 0) 100 else savedLimit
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

    val dns = JSONObject().apply {
      val servers = JSONArray().apply {
        put(JSONObject().apply {
          put("tag", "cf-doh")
          put("address", "https://1.1.1.1/dns-query")
          put("detour", "direct")
        })
        put(JSONObject().apply {
          put("tag", "quad9-doh")
          put("address", "https://9.9.9.9/dns-query")
          put("detour", "direct")
        })
        put(JSONObject().apply {
          put("tag", "google-doh")
          put("address", "https://8.8.8.8/dns-query")
          put("detour", "direct")
        })
        put(JSONObject().apply {
          put("tag", "bootstrap-cf")
          put("address", "1.1.1.1")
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

  /**
   * Fetches country-specific VLESS sources AND verified prebuilt sing-box JSON outbounds in parallel.
   * Ensures source diversity and always mixes verified fallback servers into the urltest pool
   * so sing-box never stalls with Connection timed out if free regional keys are temporarily stale.
   */
  private fun fetchHybridRegionalOutbounds(
    country: SingboxCountry,
    limit: Int
  ): List<JSONObject> {
    val sources = sourcesForCountry(country)
    updateUiState(detail = "${country.flag} ${country.code}: fetching ${sources.size} VLESS sources...")

    val fetchPool = Executors.newFixedThreadPool(minOf(7, sources.size + 1))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()
    var verifiedFallbacks: List<JSONObject> = emptyList()

    try {
      val fallbackFuture = fetchPool.submit(Callable { downloadVerifiedFallbackOutbounds() })
      val regionalTasks = sources.map { src ->
        Callable {
          val text = downloadSourceWithMirrors(src, country.preferCdnFirst)
          if (text.isNullOrBlank()) emptyList() else extractAndScoreVless(text, country, src)
        }
      }
      val futures = fetchPool.invokeAll(regionalTasks, 14, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          try {
            rawCandidates.addAll(f.get())
          } catch (_: Exception) {}
        }
      }
      try {
        verifiedFallbacks = fallbackFuture.get(4, TimeUnit.SECONDS)
      } catch (_: Exception) {}
    } catch (e: Exception) {
      Log.w(TAG, "Hybrid fetch error (${country.code}): ${e.message}")
    } finally {
      fetchPool.shutdownNow()
    }

    val aliveRegional = if (rawCandidates.isNotEmpty()) {
      // Deduplicate keeping best score per server/port/uuid/pbk
      val dedupMap = LinkedHashMap<String, ScoredVlessCandidate>(rawCandidates.size)
      for (c in rawCandidates) {
        val prev = dedupMap[c.dedupKey]
        if (prev == null || c.score > prev.score) {
          dedupMap[c.dedupKey] = c
        }
      }

      // Enforce source diversity so a single stale list cannot monopolize all probe slots
      val probeCap = maxOf(limit * 4, 80).coerceAtMost(120)
      val maxPerSourceProbe = maxOf(16, (probeCap / sources.size.coerceAtLeast(1)) + 8)
      val perSourceCount = HashMap<String, Int>()
      val toProbe = ArrayList<ScoredVlessCandidate>(probeCap)
      for (cand in dedupMap.values.sortedByDescending { it.score }) {
        val cur = perSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceProbe) continue
        perSourceCount[cand.sourceTag] = cur + 1
        toProbe.add(cand)
        if (toProbe.size >= probeCap) break
      }

      updateUiState(detail = "${country.flag} ${country.code}: probing ${toProbe.size} VLESS nodes...")

      val probePool = Executors.newFixedThreadPool(24)
      val alive = mutableListOf<ScoredVlessCandidate>()
      val timeoutMs = country.maxLatencyMs.coerceAtLeast(350)

      try {
        val tasks = toProbe.map { cand ->
          Callable {
            val rtt = measureTcpLatency(cand.host, cand.port, timeoutMs)
            if (rtt in 1..country.maxLatencyMs) cand.copy(latencyMs = rtt) else null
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
        Log.w(TAG, "TCP probe error (${country.code}): ${e.message}")
      } finally {
        probePool.shutdownNow()
      }

      // Pick diverse alive nodes ranked by DPI score + latency
      val rankedAlive = alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
      val maxPerSourceFinal = maxOf(5, (limit / sources.size.coerceAtLeast(1)) + 3)
      val finalSourceCount = HashMap<String, Int>()
      val selectedRegional = ArrayList<JSONObject>(limit)
      for (cand in rankedAlive) {
        val cur = finalSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceFinal) continue
        finalSourceCount[cand.sourceTag] = cur + 1
        selectedRegional.add(cand.outbound)
        if (selectedRegional.size >= limit) break
      }
      if (selectedRegional.size < limit) {
        for (cand in rankedAlive) {
          if (selectedRegional.size >= limit) break
          if (selectedRegional.none { it === cand.outbound }) {
            selectedRegional.add(cand.outbound)
          }
        }
      }
      selectedRegional
    } else {
      emptyList()
    }

    // Mix verified fallback outbounds (~25% of pool, min 4) so urltest always has proven working nodes
    val result = ArrayList<JSONObject>(limit)
    if (aliveRegional.isNotEmpty() && verifiedFallbacks.isNotEmpty()) {
      val fallbackReserve = minOf(verifiedFallbacks.size, maxOf(4, minOf(10, limit / 4)))
      val regionalQuota = (limit - fallbackReserve).coerceAtLeast(1)
      result.addAll(aliveRegional.take(regionalQuota))
      val remaining = (limit - result.size).coerceAtLeast(fallbackReserve)
      result.addAll(verifiedFallbacks.shuffled().take(remaining))
    } else if (aliveRegional.isNotEmpty()) {
      result.addAll(aliveRegional.take(limit))
    } else {
      result.addAll(verifiedFallbacks.shuffled().take(limit))
    }

    Log.i(
      TAG,
      "Hybrid parser (${country.code}): scraped=${rawCandidates.size}, aliveRegional=${aliveRegional.size}, verifiedFallback=${verifiedFallbacks.size}, final=${result.size}"
    )
    return result
  }

  private fun downloadVerifiedFallbackOutbounds(): List<JSONObject> {
    for (url in SUBSCRIPTION_URLS) {
      try {
        val rawJson = downloadUrl(url, connectTimeoutMs = 5000, readTimeoutMs = 6000)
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
      if (parsed.sni.isBlank() || parsed.sni == parsed.server) return null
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

    val outbound = buildVlessJsonOutbound(parsed) ?: return null
    val dedupKey = "${parsed.server.lowercase()}:${parsed.port}:${parsed.uuid.lowercase()}:${parsed.pbk}"
    return ScoredVlessCandidate(dedupKey, source.tag, parsed.server, parsed.port, outbound, score)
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

      cleanOutbounds.put(ob)
      proxyTags.put(uniqueTag)
    }

    return if (proxyTags.length() > 1) {
      val urlTestGroup = JSONObject().apply {
        put("type", "urltest")
        put("tag", "auto")
        put("outbounds", proxyTags)
        put("url", "https://cp.cloudflare.com/generate_204")
        put("interval", "3m")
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
          results.add(ob)
        }
        if (results.isNotEmpty()) return results
      } catch (_: Exception) {}
    }

    for (line in content.lines()) {
      val trimmed = line.trim()
      if (trimmed.startsWith("vless://", ignoreCase = true)) {
        parseVlessUri(trimmed)?.let { results.add(it) }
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

    val security = (params["security"] ?: "none").lowercase()
    val transport = (params["type"] ?: params["net"] ?: "tcp").lowercase()
    val rawFlow = params["flow"].orEmpty().trim()
    val safeFlow = if (
      rawFlow.equals("xtls-rprx-vision", ignoreCase = true) &&
      transport == "tcp" &&
      (security == "reality" || security == "tls")
    ) "xtls-rprx-vision" else null

    val hostParam = params["host"].orEmpty().trim()
    val sni = (params["sni"]
      ?: params["serverName"]
      ?: params["peer"]
      ?: hostParam.takeIf { it.isNotBlank() }
      ?: server).trim()

    val pbk = (params["pbk"] ?: params["publicKey"]).orEmpty().trim()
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

  private fun parseVlessUri(vlessUri: String, fallbackTag: String = "custom-proxy"): JSONObject? {
    val parts = parseVlessParts(vlessUri, fallbackTag) ?: return null
    return buildVlessJsonOutbound(parts)
  }

  private fun buildVlessJsonOutbound(p: VlessParts): JSONObject? {
    if (p.security == "reality" && p.pbk.isBlank()) return null
    return JSONObject().apply {
      put("type", "vless")
      put("tag", p.tag)
      put("server", p.server)
      put("server_port", p.port)
      put("uuid", p.uuid)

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
