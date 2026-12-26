package chat.simplex.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import chat.simplex.common.platform.HapticPattern
import chat.simplex.common.platform.RichHaptics
import chat.simplex.common.views.chatlist.ByeDpiBridge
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

  // Legacy JSON fallback subscriptions if all regional VLESS mirrors are unreachable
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
    val host: String,
    val port: Int,
    val outbound: JSONObject,
    val score: Int,
    val latencyMs: Int = -1
  )

  private val RU_SOURCES = listOf(
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "Vless-Reality-White-Lists-Rus-Mobile.txt", 45, "RU-WL-Mob"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "WHITE-CIDR-RU-all.txt", 40, "RU-CIDR"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "WHITE-SNI-RU-all.txt", 38, "RU-SNI"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 35, "RU-WL"),
    RegionalSource("igareck", "vpn-configs-for-russia", "main", "BLACK_VLESS_RUS_mobile.txt", 25, "RU-Mob"),
    RegionalSource("AvenCores", "goida-vpn-configs", "main", "four_file_vpn.txt", 20, "RU-Pool")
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
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 20, "CN-VLESS")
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
    stop()
    updateUiState(connecting = true, detail = "Restarting tunnel...")
    thread(name = "SingBoxRestarter") {
      Thread.sleep(600)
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
          updateUiState(running = true, detail = "Verifying route...")

          // Verify real outbound connectivity through local SOCKS5 proxy
          var verified = false
          var testError = ""
          for (attempt in 1..4) {
            Thread.sleep(600)
            try {
              val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LOCAL_PORT))
              val conn = (URL("https://connectivitycheck.gstatic.com/generate_204").openConnection(socksProxy) as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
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
          stop()
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: $errorDetail",
            haptic = HapticPattern.ERROR
          )
          showToast(context, "Error: $errorDetail")
        }
      } catch (e: Exception) {
        stop()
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
    try {
      process?.destroy()
      process = null
    } catch (_: Exception) {}
    isRunning = false
    updateUiState(running = false, connecting = false, detail = "")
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
    var targetTag = "direct"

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
      val limit = getServerLimit(context).coerceAtLeast(1)
      val regionalOutbounds = fetchBestRegionalVlessOutbounds(country, limit)

      if (regionalOutbounds.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, regionalOutbounds, context, preserveOrder = true)
      } else {
        // Fallback to legacy prebuilt sing-box JSON subscriptions
        updateUiState(detail = "Fallback: downloading global server list...")
        var rawJson: String? = null
        for (url in SUBSCRIPTION_URLS) {
          try {
            val downloaded = downloadUrl(url)
            if (downloaded.isNotBlank()) {
              rawJson = downloaded
              break
            }
          } catch (e: Exception) {
            Log.w(TAG, "Failed downloading $url: ${e.message}")
          }
        }

        if (rawJson.isNullOrBlank()) {
          if (configFile.exists() && configFile.length() > 50) return configFile
          throw IllegalStateException("Failed to download server list for ${country.code}")
        }

        val sourceRoot = JSONObject(rawJson)
        val sourceOutbounds = sourceRoot.optJSONArray("outbounds") ?: JSONArray()
        val candidateOutbounds = mutableListOf<JSONObject>()

        for (i in 0 until sourceOutbounds.length()) {
          val ob = sourceOutbounds.getJSONObject(i)
          val type = ob.optString("type")
          if (type == "direct" || type == "block" || type == "dns" || type == "urltest" || type == "selector") continue
          candidateOutbounds.add(ob)
        }

        targetTag = registerOutbounds(cleanOutbounds, candidateOutbounds, context, preserveOrder = false)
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

  private fun fetchBestRegionalVlessOutbounds(
    country: SingboxCountry,
    limit: Int
  ): List<JSONObject> {
    val sources = sourcesForCountry(country)
    updateUiState(detail = "${country.flag} ${country.code}: fetching ${sources.size} VLESS sources...")

    val fetchPool = Executors.newFixedThreadPool(minOf(6, sources.size.coerceAtLeast(1)))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()

    try {
      val tasks = sources.map { src ->
        Callable {
          val text = downloadSourceWithMirrors(src, country.preferCdnFirst)
          if (text.isNullOrBlank()) {
            emptyList()
          } else {
            extractAndScoreVless(text, country, src)
          }
        }
      }
      val futures = fetchPool.invokeAll(tasks, 15, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          try {
            rawCandidates.addAll(f.get())
          } catch (_: Exception) {}
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Regional source fetch error (${country.code}): ${e.message}")
    } finally {
      fetchPool.shutdownNow()
    }

    if (rawCandidates.isEmpty()) return emptyList()

    // Deduplicate and keep the highest-scored entry per unique server/port/uuid/pbk
    val dedupMap = LinkedHashMap<String, ScoredVlessCandidate>(rawCandidates.size)
    for (c in rawCandidates) {
      val prev = dedupMap[c.dedupKey]
      if (prev == null || c.score > prev.score) {
        dedupMap[c.dedupKey] = c
      }
    }

    val probeCap = maxOf(limit * 4, 80).coerceAtMost(120)
    val toProbe = dedupMap.values
      .sortedByDescending { it.score }
      .take(probeCap)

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
      val futures = probePool.invokeAll(tasks, 14, TimeUnit.SECONDS)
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

    val ranked = if (alive.isNotEmpty()) {
      alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
    } else {
      // If TCP probe was blocked or timed out on all nodes, still try top DPI-scored nodes
      toProbe
    }

    val result = ranked.take(limit).map { it.outbound }
    Log.i(TAG, "Regional parser (${country.code}): scraped=${rawCandidates.size}, alive=${alive.size}, selected=${result.size}")
    return result
  }

  private fun downloadSourceWithMirrors(source: RegionalSource, preferCdnFirst: Boolean): String? {
    for (url in source.mirrorUrls(preferCdnFirst)) {
      try {
        val text = downloadUrl(url, connectTimeoutMs = 5000, readTimeoutMs = 6500)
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
    vlessUri: String,
    country: SingboxCountry,
    source: RegionalSource
  ): ScoredVlessCandidate? {
    return try {
      val uri = Uri.parse(vlessUri)
      if (uri.scheme?.lowercase() != "vless") return null

      val uuid = uri.userInfo?.trim()?.takeIf { UUID_REGEX.matches(it) } ?: return null
      val server = uri.host?.trim()?.takeIf { it.isNotBlank() && !it.contains(' ') } ?: return null
      val port = if (uri.port != -1) uri.port else 443
      if (port !in 1..65535) return null

      val security = (uri.getQueryParameter("security") ?: "none").lowercase()
      if (security != "reality" && security != "tls") return null

      val transport = (uri.getQueryParameter("type") ?: uri.getQueryParameter("net") ?: "tcp").lowercase()
      if (transport !in SUPPORTED_TRANSPORTS) return null

      val pbk = (uri.getQueryParameter("pbk") ?: uri.getQueryParameter("publicKey")).orEmpty().trim()
      val sid = (uri.getQueryParameter("sid") ?: uri.getQueryParameter("shortId")).orEmpty().trim()
      if (security == "reality") {
        if (!REALITY_PBK_REGEX.matches(pbk)) return null
        if (sid.isNotEmpty() && (!REALITY_SID_REGEX.matches(sid) || sid.length % 2 != 0)) return null
      }

      val sni = (uri.getQueryParameter("sni")
        ?: uri.getQueryParameter("serverName")
        ?: uri.getQueryParameter("peer")
        ?: server).trim()
      val fpRaw = (uri.getQueryParameter("fp") ?: "chrome").lowercase().trim()
      val fp = if (fpRaw in VALID_UTLS_FINGERPRINTS) fpRaw else "chrome"
      val flowRaw = uri.getQueryParameter("flow")?.trim().orEmpty()
      val allowInsecure = uri.getQueryParameter("allowInsecure") == "1" || uri.getQueryParameter("insecure") == "1"

      val remark = uri.fragment?.let {
        try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
      }.orEmpty()

      // Country-specific DPI scoring
      var score = source.priorityBonus
      score += if (security == "reality") 50 else 25
      if (port == 443) score += 18
      if (fp in setOf("chrome", "firefox", "safari", "ios", "android", "randomized", "random")) score += 10
      if (allowInsecure) score -= 20

      val sniLow = sni.lowercase()
      val remarkUp = remark.uppercase()

      when (country) {
        SingboxCountry.RU, SingboxCountry.BY -> {
          if (security == "reality") score += 35
          if (flowRaw.equals("xtls-rprx-vision", ignoreCase = true) && transport == "tcp") score += 20
          if (transport == "tcp" || transport == "grpc") score += 10
          if (RU_SNI_HINTS.any { sniLow.contains(it) }) score += 18
          if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 12
          if (country == SingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
            score -= 15
          }
        }

        SingboxCountry.IR -> {
          if (security == "reality") score += 30
          if ((transport == "ws" || transport == "websocket") && security == "tls") score += 26
          if (transport == "grpc" && security == "tls") score += 22
          if (port in IR_TLS_PORTS) score += 14
          if (fp in setOf("chrome", "firefox", "randomized", "random")) score += 10
        }

        SingboxCountry.CN -> {
          if (security == "reality" && flowRaw.equals("xtls-rprx-vision", ignoreCase = true) && transport == "tcp") {
            score += 40
          } else if (security == "reality") {
            score += 25
          }
          if (transport in setOf("ws", "websocket", "grpc") && security == "tls" && port == 443) score += 20
          if (allowInsecure) score -= 35
          if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
        }

        SingboxCountry.TM -> {
          if (security == "reality" && port == 443) score += 40
          if (transport in setOf("ws", "websocket", "grpc") && port in IR_TLS_PORTS) score += 20
        }

        SingboxCountry.TR, SingboxCountry.GLOBAL -> {
          if (security == "reality") score += 25
          if (flowRaw.equals("xtls-rprx-vision", ignoreCase = true) && transport == "tcp") score += 15
          if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 8
        }
      }

      val outbound = parseVlessUri(vlessUri, fallbackTag = source.tag) ?: return null
      val dedupKey = "${server.lowercase()}:$port:${uuid.lowercase()}:$pbk"
      ScoredVlessCandidate(dedupKey, server, port, outbound, score)
    } catch (_: Exception) {
      null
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
        put("tolerance", 50)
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
    var input = rawInput.trim().removePrefix("\uFEFF")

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

  private fun parseVlessUri(vlessUri: String, fallbackTag: String = "custom-proxy"): JSONObject? {
    return try {
      val cleanUri = vlessUri.trim()
      val uri = Uri.parse(cleanUri)
      if (uri.scheme?.lowercase() != "vless") return null

      val uuid = uri.userInfo?.trim()?.takeIf { it.isNotBlank() } ?: return null
      val server = uri.host?.trim()?.takeIf { it.isNotBlank() } ?: return null
      val port = if (uri.port != -1) uri.port else 443
      if (port !in 1..65535) return null

      val security = (uri.getQueryParameter("security") ?: "none").lowercase()
      val type = (uri.getQueryParameter("type") ?: uri.getQueryParameter("net") ?: "tcp").lowercase()
      val rawFlow = uri.getQueryParameter("flow")?.trim().orEmpty()
      val safeFlow = if (
        rawFlow.equals("xtls-rprx-vision", ignoreCase = true) &&
        type == "tcp" &&
        (security == "reality" || security == "tls")
      ) "xtls-rprx-vision" else null

      val sni = (uri.getQueryParameter("sni")
        ?: uri.getQueryParameter("serverName")
        ?: uri.getQueryParameter("peer")
        ?: server).trim()

      val pbk = (uri.getQueryParameter("pbk")
        ?: uri.getQueryParameter("publicKey"))
        .orEmpty()
        .trim()

      val rawSid = (uri.getQueryParameter("sid")
        ?: uri.getQueryParameter("shortId"))
        .orEmpty()
        .trim()
      val safeSid = if (REALITY_SID_REGEX.matches(rawSid) && rawSid.length % 2 == 0) rawSid else ""

      val rawFp = (uri.getQueryParameter("fp") ?: "chrome").lowercase().trim()
      val safeFp = if (rawFp in VALID_UTLS_FINGERPRINTS) rawFp else "chrome"

      val path = uri.getQueryParameter("path") ?: "/"
      val host = uri.getQueryParameter("host") ?: sni
      val serviceName = uri.getQueryParameter("serviceName") ?: uri.getQueryParameter("service_name") ?: ""

      val rawFragment = uri.fragment
      val tag = if (!rawFragment.isNullOrBlank()) {
        try { URLDecoder.decode(rawFragment, "UTF-8") } catch (_: Exception) { rawFragment }
      } else fallbackTag

      JSONObject().apply {
        put("type", "vless")
        put("tag", tag)
        put("server", server)
        put("server_port", port)
        put("uuid", uuid)

        if (!safeFlow.isNullOrBlank()) {
          put("flow", safeFlow)
        }

        if (security == "reality") {
          if (pbk.isBlank()) return null
          put("tls", JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            put("utls", JSONObject().apply {
              put("enabled", true)
              put("fingerprint", safeFp)
            })
            put("reality", JSONObject().apply {
              put("enabled", true)
              put("public_key", pbk)
              if (safeSid.isNotBlank()) put("short_id", safeSid)
            })
          })
        } else if (security == "tls") {
          put("tls", JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            put("utls", JSONObject().apply {
              put("enabled", true)
              put("fingerprint", safeFp)
            })
          })
        }

        if (type == "ws" || type == "websocket") {
          put("transport", JSONObject().apply {
            put("type", "ws")
            put("path", path)
            if (host.isNotBlank()) {
              put("headers", JSONObject().apply {
                put("Host", host)
              })
            }
          })
        } else if (type == "grpc") {
          put("transport", JSONObject().apply {
            put("type", "grpc")
            if (serviceName.isNotBlank()) {
              put("service_name", serviceName)
            }
          })
        } else if (type == "http" || type == "h2") {
          put("transport", JSONObject().apply {
            put("type", "http")
            put("path", path)
            if (host.isNotBlank()) {
              put("host", JSONArray().apply { put(host) })
            }
          })
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Error parsing VLESS URI: ${e.message}")
      null
    }
  }

  private fun downloadUrl(
    urlString: String,
    connectTimeoutMs: Int = 8000,
    readTimeoutMs: Int = 8000
  ): String {
    var curUrl = urlString
    for (redirect in 0 until 5) {
      val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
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
          return conn.inputStream.bufferedReader().use { it.readText() }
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
