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
import chat.simplex.common.platform.BlockingDiagnosis
import chat.simplex.common.platform.BlockingRegimeDetector
import chat.simplex.common.platform.BlockingType
import chat.simplex.common.platform.FlexVlessRefreshConfig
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import chat.simplex.common.platform.platform
import chat.simplex.p2p.mail.AirMailManager


enum class BlockingRegime(
  val shortCode: String,
  val displayName: String
) {
  BLACKLIST("BL", "Blacklist"),
  WHITELIST("WL", "Whitelist")
}

enum class SingboxCountry(
  val code: String,
  val displayName: String,
  val flag: String,
  val preferCdnFirst: Boolean,
  val maxLatencyMs: Int,
  val directDnsAddress: String
) {
  RU(
    code = "RU",
    displayName = "Russia",
    flag = "🇷🇺",
    preferCdnFirst = false,
    maxLatencyMs = 600,
    directDnsAddress = "77.88.8.8"
  ),
  IR(
    code = "IR",
    displayName = "Iran",
    flag = "🇮🇷",
    preferCdnFirst = true,
    maxLatencyMs = 800,
    directDnsAddress = "local"
  ),
  CN(
    code = "CN",
    displayName = "China",
    flag = "🇨🇳",
    preferCdnFirst = true,
    maxLatencyMs = 750,
    directDnsAddress = "223.5.5.5"
  ),
  TR(
    code = "TR",
    displayName = "Turkey",
    flag = "🇹🇷",
    preferCdnFirst = false,
    maxLatencyMs = 650,
    directDnsAddress = "195.175.39.39"
  ),
  BY(
    code = "BY",
    displayName = "Belarus",
    flag = "🇧🇾",
    preferCdnFirst = false,
    maxLatencyMs = 600,
    directDnsAddress = "77.88.8.8"
  ),
  TM(
    code = "TM",
    displayName = "Turkmenistan",
    flag = "🇹🇲",
    preferCdnFirst = true,
    maxLatencyMs = 850,
    directDnsAddress = "local"
  ),
  GLOBAL(
    code = "ALL",
    displayName = "Global",
    flag = "🌐",
    preferCdnFirst = false,
    maxLatencyMs = 650,
    directDnsAddress = "8.8.8.8"
  );

  companion object {
    fun fromCode(code: String?): SingboxCountry =
      entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: RU
  }
}

object SingBoxService {

  private const val TAG = "SingBoxService"
  private const val LOCAL_PORT = 20808
  private const val SEARCH_TIMEOUT_MS = 60_000L
  private const val HEALTH_CHECK_INTERVAL_MS = 2L * 60L * 1000L
  private const val OFFLINE_SCHEDULER_TICK_MS = 60_000L
  private const val OFFLINE_RETRY_BACKOFF_MS = 10L * 60L * 1000L
  private const val POOL_CACHE_PREFIX = "vless_cached_pool"

  @Volatile
  private var process: Process? = null
  private val sessionGen = AtomicInteger(0)
  private val updatingFlag = AtomicBoolean(false)
  private val autoUpdaterStarted = AtomicBoolean(false)

  // Verified prebuilt sing-box JSON pools (used in Blacklist mode & last-resort fallback)
  private val SUBSCRIPTION_URLS = listOf(
    "https://cdn.jsdelivr.net/gh/Au1rxx/free-vpn-subscriptions@main/output/singbox.json",
    "https://raw.githubusercontent.com/Au1rxx/free-vpn-subscriptions/main/output/singbox.json",
    "https://cdn.jsdelivr.net/gh/awesome-vpn/awesome-vpn@master/sing-box.json",
    "https://cdn.jsdelivr.net/gh/0xRadikal/Free-v2ray-Configs@main/verified/singbox.json",
    "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/verified/singbox.json"
  )

  private val VERIFY_PROBE_URLS = listOf(
    "https://connectivitycheck.gstatic.com/generate_204",
    "https://cp.cloudflare.com/generate_204",
    "https://detectportal.firefox.com/success.txt",
    "https://www.gstatic.com/generate_204"
  )

  private data class RegionalSource(
    val owner: String,
    val repo: String,
    val branch: String,
    val path: String,
    val priorityBonus: Int,
    val tag: String,
    val whitelistMirrorsFirst: List<String> = emptyList(),
    val extraFallbackMirrors: List<String> = emptyList()
  ) {
    fun mirrorUrls(preferCdnFirst: Boolean, regime: BlockingRegime): List<String> {
      val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
      val jsd = "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val fastly = "https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val githack = "https://raw.githack.com/$owner/$repo/$branch/$path"
      val std = if (preferCdnFirst) listOf(jsd, fastly, githack, raw) else listOf(raw, jsd, fastly, githack)
      return if (regime == BlockingRegime.WHITELIST && whitelistMirrorsFirst.isNotEmpty()) {
        (whitelistMirrorsFirst + std + extraFallbackMirrors).distinct()
      } else {
        (std + extraFallbackMirrors + whitelistMirrorsFirst).distinct()
      }
    }
  }

  private fun igareckSource(path: String, priorityBonus: Int, tag: String): RegionalSource {
    val bb = "https://bitbucket.org/igareck/vpn-configs-for-russia/raw/main/$path"
    val gl = "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/$path"
    val cb = "https://codeberg.org/igareck/vpn-configs-for-russia/raw/branch/main/$path"
    return RegionalSource(
      owner = "igareck",
      repo = "vpn-configs-for-russia",
      branch = "main",
      path = path,
      priorityBonus = priorityBonus,
      tag = tag,
      whitelistMirrorsFirst = listOf(gl, bb, cb),
      extraFallbackMirrors = listOf(gl, bb, cb)
    )
  }

  private fun avencoresSource(path: String, priorityBonus: Int, tag: String): RegionalSource {
    val gl = "https://gitlab.com/avencores/goida-vpn-configs/-/raw/main/$path"
    return RegionalSource(
      owner = "AvenCores",
      repo = "goida-vpn-configs",
      branch = "main",
      path = path,
      priorityBonus = priorityBonus,
      tag = tag,
      extraFallbackMirrors = listOf(gl)
    )
  }

  // --- RUSSIA (RU) ---
  private val RU_WHITELIST_SOURCES = listOf(
    igareckSource("WHITE-CIDR-RU-checked.txt", 54, "RU-WL-CIDR"),
    igareckSource("Vless-Reality-White-Lists-Rus-Mobile.txt", 50, "RU-WL-Mob"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 46, "RU-WL-Zng"),
    RegionalSource("zieng2", "wl", "main", "vless_lite.txt", 42, "RU-WL-Lite"),
    igareckSource("WHITE-CIDR-RU-all.txt", 38, "RU-WL-All"),
    igareckSource("WHITE-SNI-RU-all.txt", 36, "RU-WL-SNI")
  )

  private val RU_BLACKLIST_SOURCES = listOf(
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 46, "RU-BL-Mob"),
    igareckSource("BLACK_VLESS_RUS.txt", 42, "RU-BL-All"),
    avencoresSource("githubmirror/26.txt", 36, "RU-BL-G26"),
    avencoresSource("githubmirror/6.txt", 32, "RU-BL-G6"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 30, "RU-BL-Zng"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 24, "RU-BL-BF")
  )

  // --- IRAN (IR) ---
  private val IR_WHITELIST_SOURCES = listOf(
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 48, "IR-WL-Port"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 44, "IR-WL-TVC"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 40, "IR-WL-BF"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 36, "IR-WL-Ep1"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub2.txt", 32, "IR-WL-Ep2")
  )

  private val IR_BLACKLIST_SOURCES = listOf(
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 44, "IR-BL-BF"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 40, "IR-BL-TVC"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 36, "IR-BL-Ep1"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 34, "IR-BL-Port"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub3.txt", 30, "IR-BL-Ep3")
  )

  // --- CHINA (CN) ---
  private val CN_WHITELIST_SOURCES = listOf(
    RegionalSource("free-nodes", "v2rayfree", "main", "sub", 48, "CN-WL-Free"),
    RegionalSource("Pawdroid", "Free-servers", "main", "sub", 44, "CN-WL-Paw"),
    RegionalSource("peasoft", "NoMoreWalls", "master", "list.txt", 40, "CN-WL-NMW"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 32, "CN-WL-BF"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 28, "CN-WL-Ep1")
  )

  private val CN_BLACKLIST_SOURCES = listOf(
    RegionalSource("free-nodes", "v2rayfree", "main", "sub", 44, "CN-BL-Free"),
    RegionalSource("Pawdroid", "Free-servers", "main", "sub", 40, "CN-BL-Paw"),
    RegionalSource("peasoft", "NoMoreWalls", "master", "list.txt", 36, "CN-BL-NMW"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 30, "CN-BL-BF"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 28, "CN-BL-Ep1")
  )

  // --- TURKEY (TR) ---
  private val TR_WHITELIST_SOURCES = listOf(
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 44, "TR-WL-EU"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 42, "TR-WL-BF"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 38, "TR-WL-TVC"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 34, "TR-WL-Ep1"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 30, "TR-WL-Port")
  )

  private val TR_BLACKLIST_SOURCES = listOf(
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 44, "TR-BL-EU"),
    igareckSource("BLACK_VLESS_RUS.txt", 40, "TR-BL-All"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 36, "TR-BL-BF"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 32, "TR-BL-Ep1")
  )

  // --- BELARUS (BY) ---
  private val BY_WHITELIST_SOURCES = listOf(
    igareckSource("WHITE-CIDR-RU-checked.txt", 50, "BY-WL-CIDR"),
    igareckSource("Vless-Reality-White-Lists-Rus-Mobile.txt", 46, "BY-WL-Mob"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 44, "BY-WL-Zng"),
    RegionalSource("zieng2", "wl", "main", "vless_lite.txt", 38, "BY-WL-Lite"),
    igareckSource("WHITE-CIDR-RU-all.txt", 34, "BY-WL-All")
  )

  private val BY_BLACKLIST_SOURCES = listOf(
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 46, "BY-BL-Mob"),
    igareckSource("BLACK_VLESS_RUS.txt", 42, "BY-BL-All"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 34, "BY-BL-Zng"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 30, "BY-BL-BF")
  )

  // --- TURKMENISTAN (TM) ---
  private val TM_WHITELIST_SOURCES = listOf(
    igareckSource("WHITE-CIDR-RU-checked.txt", 50, "TM-WL-CIDR"),
    igareckSource("Vless-Reality-White-Lists-Rus-Mobile.txt", 46, "TM-WL-Mob"),
    RegionalSource("zieng2", "wl", "main", "vless_universal.txt", 44, "TM-WL-Zng"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 42, "TM-WL-Port"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 36, "TM-WL-BF"),
    igareckSource("WHITE-SNI-RU-all.txt", 34, "TM-WL-SNI")
  )

  private val TM_BLACKLIST_SOURCES = listOf(
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 42, "TM-BL-Mob"),
    igareckSource("Vless-Reality-White-Lists-Rus-Mobile.txt", 40, "TM-BL-WL"),
    RegionalSource("hamedcode", "port-based-v2ray-configs", "main", "sub/vless.txt", 36, "TM-BL-Port"),
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 34, "TM-BL-BF")
  )

  // --- GLOBAL (ALL) ---
  private val GLOBAL_SOURCES = listOf(
    RegionalSource("barry-far", "V2ray-Configs", "main", "Splitted-By-Protocol/vless.txt", 38, "GL-BF"),
    igareckSource("BLACK_VLESS_RUS_mobile.txt", 38, "GL-EU"),
    RegionalSource("free-nodes", "v2rayfree", "main", "sub", 34, "GL-Asia"),
    RegionalSource("Epodonios", "v2ray-configs", "main", "Sub1.txt", 32, "GL-Ep1"),
    RegionalSource("yebekhe", "TVC", "main", "subscriptions/xray/normal/mix", 30, "GL-TVC")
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

  private data class ScoredVlessCandidate(
    val dedupKey: String,
    val sourceTag: String,
    val parts: VlessParts,
    val score: Int,
    val resolvedIp: String? = null,
    val latencyMs: Int = -1
  )

  private data class CoreLaunchResult(
    val verified: Boolean,
    val portOpen: Boolean,
    val lastLog: String,
    val lastError: String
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
  private val VLESS_EXTRACT_REGEX = Regex("vless://[^\\s<>\"'\\\\]+", RegexOption.IGNORE_CASE)

  private val RU_WL_SNI_HINTS = listOf(
    "yandex", "ya.ru", "vk.com", "vk.ru", "ozon", "wildberries", "sber", "tbank", "tinkoff",
    "gosuslugi", "mail.ru", "max.ru", "avito", "kinopoisk", "rutube", "mts", "megafon",
    "beeline", "tele2", "t2.ru", "dzen", "2gis", "rbc.ru", "kp.ru", "ok.ru", "rambler", "selectel"
  )
  private val CN_CLEAN_SNI_HINTS = listOf(
    "microsoft", "apple", "icloud", "bing", "yahoo", "amd", "intel", "amazon", "cloudflare", "samsung", "azure"
  )
  private val EU_REMARK_HINTS = listOf("DE", "NL", "FI", "SE", "EE", "LV", "LT", "PL", "FR", "GB", "CH", "AT", "🇩🇪", "🇳🇱", "🇫🇮", "🇸🇪", "🇵🇱")
  private val TR_NEAR_REMARK_HINTS = listOf("DE", "NL", "BG", "RO", "AT", "IT", "FR", "GB", "GR", "CH", "🇩🇪", "🇳🇱", "🇧🇬", "🇷🇴", "🇦🇹")
  private val ASIA_REMARK_HINTS = listOf("JP", "SG", "HK", "TW", "KR", "US", "🇯🇵", "🇸🇬", "🇭🇰", "🇹🇼", "🇰🇷", "🇺🇸")
  private val CDN_TLS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)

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
    private const val KEY_WAS_ENABLED = "was_enabled"
  @Volatile private var lastAppCtx: Context? = null
  private val autoRestoreAttempted = AtomicBoolean(false)

  fun wasEnabled(context: Context): Boolean {
    lastAppCtx = context.applicationContext
    return context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_WAS_ENABLED, false)
  }

  private fun setWasEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    lastAppCtx = appCtx
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_WAS_ENABLED, enabled)
      .apply()
  }

  const val DEFAULT_SERVER_LIMIT = 25

  fun getServerLimit(context: Context): Int {
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return sp.getInt(KEY_SERVER_LIMIT, DEFAULT_SERVER_LIMIT)
  }

  fun setServerLimit(context: Context, limit: Int) {
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putInt(KEY_SERVER_LIMIT, limit).apply()
  }

  fun isCustomMode(context: Context): Boolean {
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return sp.getBoolean(KEY_CUSTOM_MODE, false)
  }

  fun setCustomMode(context: Context, enabled: Boolean) {
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putBoolean(KEY_CUSTOM_MODE, enabled).apply()
    updateUiState(cachedCount = readCachedPoolCount(context.applicationContext))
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
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val country = SingboxCountry.fromCode(sp.getString(KEY_COUNTRY_CODE, SingboxCountry.RU.code))
    if (selectedCountryState.value != country) {
      Handler(Looper.getMainLooper()).post { selectedCountryState.value = country }
    }
    return country
  }

  fun setCountry(context: Context, country: SingboxCountry) {
    ensureAutoUpdaterStarted(context)
    val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    sp.edit().putString(KEY_COUNTRY_CODE, country.code).apply()
    Handler(Looper.getMainLooper()).post { selectedCountryState.value = country }
    updateUiState(cachedCount = readCachedPoolCount(context.applicationContext))
  }

   fun onAppResumed(context: Context) {
    val appCtx = context.applicationContext
    thread(name = "SingBoxResumeCheck", isDaemon = true) {
      if (isRunning) {
        val alive = process?.isAlive == true && probeSocks5Once(timeoutMs = 3_500)
        if (!alive) {
          Log.w(TAG, "SingBox tunnel stalled in background — restarting immediately")
          restart(appCtx)
        }
      } else if (!isConnectingState.value) {
        if (!controller.hasChatCtrl() || controller.chatModel.chatRunning.value != true) return@thread
        withBGApi {
          runCatching {
            val currentProxy = controller.getNetCfg().socksProxy?.toString().orEmpty()
            if (currentProxy.contains("127.0.0.1") && currentProxy.contains("$LOCAL_PORT")) {
              Log.w(TAG, "Clearing stale local SOCKS5 proxy while SingBox is stopped")
              applySimplexSocksProxy(enable = false)
            }
          }
        }
      }
    }
  }


  @Volatile
  var isRunning = false
    private set

  // Reactive states for Material 3 Expressive UI
  val isConnectingState = mutableStateOf(false)
  val isUpdatingState = mutableStateOf(false)
  val cachedCountState = mutableStateOf(0)
  val statusDetailState = mutableStateOf("")
  val selectedCountryState = mutableStateOf(SingboxCountry.RU)
  val detectedRegimeState = mutableStateOf<BlockingRegime?>(null)
  val lastDiagnosisState = mutableStateOf<BlockingDiagnosis?>(null)

  private fun updateUiState(
    running: Boolean? = null,
    connecting: Boolean? = null,
    updating: Boolean? = null,
    cachedCount: Int? = null,
    detail: String? = null,
    regime: BlockingRegime? = null,
    clearRegime: Boolean = false,
    haptic: HapticPattern? = null
  ) {
    Handler(Looper.getMainLooper()).post {
      if (running != null) ByeDpiBridge.isRunning.value = running
      if (connecting != null) isConnectingState.value = connecting
      if (updating != null) isUpdatingState.value = updating
      if (cachedCount != null) cachedCountState.value = cachedCount
      if (detail != null) statusDetailState.value = detail
      if (clearRegime) {
        detectedRegimeState.value = null
        lastDiagnosisState.value = null
      } else if (regime != null) {
        detectedRegimeState.value = regime
      }
      if (haptic != null) RichHaptics.perform(haptic)
    }
  }

  /**
   * Starts a background scheduler that auto-updates both BL and WL VLESS subscriptions
   * every 3h / 6h / 12h strictly while In-App VPN is OFF (disconnected).
   */
  fun ensureAutoUpdaterStarted(context: Context) {
    val appCtx = context.applicationContext
    FlexVlessRefreshConfig.ensureLoaded()
    if (!autoUpdaterStarted.compareAndSet(false, true)) return

    val initialCount = readCachedPoolCount(appCtx)
    if (initialCount > 0) {
      updateUiState(cachedCount = initialCount)
    }

    thread(name = "SingBoxOfflineAutoUpdater", isDaemon = true) {
      var nextRetryAllowedAtMs = 0L
      try {
        Thread.sleep(15_000L)
      } catch (_: InterruptedException) {
        return@thread
      }

      while (true) {
        try {
          val now = System.currentTimeMillis()
          if (!isRunning && !isConnectingState.value && !updatingFlag.get() && now >= nextRetryAllowedAtMs) {
            val intervalMs = FlexVlessRefreshConfig.intervalMs
            val lastUpdatedMs = FlexVlessRefreshConfig.lastUpdatedMs
            val customMode = isCustomModeRaw(appCtx)
            val country = getCountryRaw(appCtx)
            val cacheMissing = if (customMode) {
              !poolCacheFile(appCtx, customMode = true, regime = BlockingRegime.BLACKLIST).exists()
            } else if (country == SingboxCountry.GLOBAL) {
              !poolCacheFile(appCtx, customMode = false, regime = BlockingRegime.BLACKLIST).exists()
            } else {
              !poolCacheFile(appCtx, customMode = false, regime = BlockingRegime.BLACKLIST).exists() ||
                !poolCacheFile(appCtx, customMode = false, regime = BlockingRegime.WHITELIST).exists()
            }
            val due = cacheMissing || lastUpdatedMs <= 0L || (now - lastUpdatedMs >= intervalMs)

            if (due) {
              val rawCustomKey = if (customMode) getCustomKey(appCtx) else ""
              val isCustomSubUrl = customMode && (
                rawCustomKey.startsWith("http://", ignoreCase = true) ||
                  rawCustomKey.startsWith("https://", ignoreCase = true)
              )
              if (!customMode || isCustomSubUrl) {
                val ok = performPoolUpdate(appCtx, manual = false)
                if (!ok) {
                  nextRetryAllowedAtMs = System.currentTimeMillis() + OFFLINE_RETRY_BACKOFF_MS
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w(TAG, "Offline auto-updater tick error: ${e.message}")
          nextRetryAllowedAtMs = System.currentTimeMillis() + OFFLINE_RETRY_BACKOFF_MS
        }

        try {
          Thread.sleep(OFFLINE_SCHEDULER_TICK_MS)
        } catch (_: InterruptedException) {
          break
        }
      }
    }
  }

  /**
   * Manually refreshes both BL and WL VLESS keys for the currently selected country
   * (or the custom subscription URL in Custom mode).
   */
  fun updateKeysManually(context: Context) {
    val appCtx = context.applicationContext
    ensureAutoUpdaterStarted(appCtx)
    if (isConnectingState.value) {
      showToast(appCtx, "Wait until connection finishes")
      return
    }
    if (updatingFlag.get()) return

    RichHaptics.perform(HapticPattern.CLICK)
    thread(name = "SingBoxManualUpdater", isDaemon = true) {
      performPoolUpdate(appCtx, manual = true)
    }
  }

  private fun performPoolUpdate(appCtx: Context, manual: Boolean): Boolean {
    if (!updatingFlag.compareAndSet(false, true)) return false
    val myGen = sessionGen.get()

    try {
      val customMode = isCustomModeRaw(appCtx) && getCustomKey(appCtx).isNotBlank()
      val rawCustomKey = if (customMode) getCustomKey(appCtx) else ""
      val country = getCountryRaw(appCtx)
      val savedLimit = getServerLimitRaw(appCtx)
      val desiredPoolSize = maxOf((if (savedLimit <= 0) 40 else savedLimit.coerceIn(10, 50)) * 3, 90)

      if (customMode) {
        if (manual) {
          updateUiState(updating = true, detail = "Updating custom VLESS subscription...")
        } else {
          updateUiState(updating = true)
        }
        val freshPool = resolveCustomOutbounds(rawCustomKey)
        if (freshPool.isNotEmpty()) {
          saveCachedPool(appCtx, country, BlockingRegime.BLACKLIST, true, rawCustomKey, freshPool)
          FlexVlessRefreshConfig.markUpdated()
          val msg = if (isRunning) "Updated Custom (${freshPool.size} keys) • Tap Restart to apply"
          else "Updated Custom • ${freshPool.size} VLESS keys ready"
          if (manual) {
            updateUiState(updating = false, cachedCount = freshPool.size, detail = msg, haptic = HapticPattern.SUCCESS)
            showToast(appCtx, msg)
          } else {
            updateUiState(updating = false, cachedCount = freshPool.size)
          }
          return true
        } else {
          if (manual) {
            val errMsg = "Failed to update custom VLESS subscription"
            updateUiState(updating = false, detail = errMsg, haptic = HapticPattern.ERROR)
            showToast(appCtx, errMsg)
          } else {
            updateUiState(updating = false)
          }
          return false
        }
      }

      // Regional mode: update BOTH Blacklist (BL) and Whitelist (WL) pools
      if (manual) {
        updateUiState(updating = true, detail = "${country.flag} ${country.code}: updating Blacklist (1/2)...")
      } else {
        updateUiState(updating = true)
      }

      val blPool = fetchRegimeRegionalPool(
        context = appCtx,
        country = country,
        regime = BlockingRegime.BLACKLIST,
        desiredPoolSize = desiredPoolSize,
        myGen = myGen,
        silent = !manual
      )
      if (blPool.isNotEmpty()) {
        saveCachedPool(appCtx, country, BlockingRegime.BLACKLIST, false, "", blPool)
      }

      if (manual && sessionGen.get() != myGen) return false

      val wlPool = if (country == SingboxCountry.GLOBAL) {
        if (blPool.isNotEmpty()) {
          saveCachedPool(appCtx, country, BlockingRegime.WHITELIST, false, "", blPool)
        }
        emptyList()
      } else {
        if (manual) {
          updateUiState(detail = "${country.flag} ${country.code}: updating Whitelist (2/2)...")
        }
        fetchRegimeRegionalPool(
          context = appCtx,
          country = country,
          regime = BlockingRegime.WHITELIST,
          desiredPoolSize = desiredPoolSize,
          myGen = myGen,
          silent = !manual
        ).also { freshWl ->
          if (freshWl.isNotEmpty()) {
            saveCachedPool(appCtx, country, BlockingRegime.WHITELIST, false, "", freshWl)
          }
        }
      }

      val totalSaved = readCachedPoolCount(appCtx)
      val anyUpdated = blPool.isNotEmpty() || wlPool.isNotEmpty()

      if (anyUpdated) {
        FlexVlessRefreshConfig.markUpdated()
        val summary = if (country == SingboxCountry.GLOBAL) {
          "${country.code} • ${blPool.size} keys"
        } else {
          "${country.code} • BL: ${blPool.size}, WL: ${wlPool.size}"
        }
        val updatedMsg = if (isRunning) {
          "Updated $summary • Tap Restart to apply"
        } else {
          "Updated $summary ready"
        }

        if (manual) {
          updateUiState(
            updating = false,
            cachedCount = totalSaved,
            detail = updatedMsg,
            haptic = HapticPattern.SUCCESS
          )
          showToast(appCtx, updatedMsg)
        } else {
          updateUiState(updating = false, cachedCount = totalSaved)
          Log.i(TAG, "Background offline auto-update complete: $summary")
        }
        return true
      } else {
        if (manual) {
          val errMsg = "Failed to update BL & WL keys for ${country.code}"
          updateUiState(updating = false, detail = errMsg, haptic = HapticPattern.ERROR)
          showToast(appCtx, errMsg)
        } else {
          updateUiState(updating = false)
        }
        return false
      }
    } catch (e: Exception) {
      Log.w(TAG, "Pool update error (manual=$manual): ${e.message}")
      if (manual) {
        updateUiState(updating = false, detail = "Update failed: ${e.message}", haptic = HapticPattern.ERROR)
        showToast(appCtx, "Update failed: ${e.message}")
      } else {
        updateUiState(updating = false)
      }
      return false
    } finally {
      updatingFlag.set(false)
      updateUiState(updating = false)
    }
  }

  private fun isCustomModeRaw(context: Context): Boolean =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_CUSTOM_MODE, false)

  private fun getCountryRaw(context: Context): SingboxCountry =
    SingboxCountry.fromCode(
      context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_COUNTRY_CODE, SingboxCountry.RU.code)
    )

  private fun getServerLimitRaw(context: Context): Int =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_SERVER_LIMIT, DEFAULT_SERVER_LIMIT)

  private fun poolCacheFile(
    context: Context,
    customMode: Boolean,
    regime: BlockingRegime
  ): File {
    val suffix = if (customMode) "CUSTOM" else regime.shortCode
    return File(context.filesDir, "${POOL_CACHE_PREFIX}_$suffix.json")
  }

  private fun readSingleCacheCount(file: File, expectedCountryCode: String?): Int {
    return try {
      if (!file.exists()) return 0
      val root = JSONObject(file.readText())
      if (expectedCountryCode != null && !root.optString("country").equals(expectedCountryCode, ignoreCase = true)) {
        return 0
      }
      root.optJSONArray("outbounds")?.length() ?: 0
    } catch (_: Exception) {
      0
    }
  }

  private fun readCachedPoolCount(context: Context): Int {
    val customMode = isCustomModeRaw(context)
    return if (customMode) {
      readSingleCacheCount(poolCacheFile(context, true, BlockingRegime.BLACKLIST), null)
    } else {
      val country = getCountryRaw(context)
      val bl = readSingleCacheCount(poolCacheFile(context, false, BlockingRegime.BLACKLIST), country.code)
      val wl = if (country == SingboxCountry.GLOBAL) 0
      else readSingleCacheCount(poolCacheFile(context, false, BlockingRegime.WHITELIST), country.code)
      bl + wl
    }
  }

  private fun saveCachedPool(
    context: Context,
    country: SingboxCountry,
    regime: BlockingRegime,
    customMode: Boolean,
    customKey: String,
    outbounds: List<JSONObject>
  ) {
    try {
      val root = JSONObject().apply {
        put("country", country.code)
        put("regime", regime.shortCode)
        put("customMode", customMode)
        put("customKeyHash", if (customMode) customKey.hashCode() else 0)
        put("updatedAtMs", System.currentTimeMillis())
        put("outbounds", JSONArray().apply { outbounds.forEach { put(it) } })
      }
      poolCacheFile(context, customMode, regime).writeText(root.toString())
    } catch (e: Exception) {
      Log.w(TAG, "Failed writing VLESS pool cache: ${e.message}")
    }
  }

  private fun loadFreshCachedPool(
    context: Context,
    country: SingboxCountry,
    regime: BlockingRegime,
    customMode: Boolean,
    customKey: String
  ): List<JSONObject> {
    return try {
      val f = poolCacheFile(context, customMode, regime)
      if (!f.exists()) return emptyList()
      val root = JSONObject(f.readText())
      val cachedCustom = root.optBoolean("customMode", false)
      if (cachedCustom != customMode) return emptyList()
      if (customMode) {
        if (root.optInt("customKeyHash", 0) != customKey.hashCode()) return emptyList()
      } else {
        if (!root.optString("country").equals(country.code, ignoreCase = true)) return emptyList()
        if (!root.optString("regime").equals(regime.shortCode, ignoreCase = true)) return emptyList()
      }
      val updatedAt = root.optLong("updatedAtMs", 0L)
      val maxAgeMs = FlexVlessRefreshConfig.intervalMs
      if (updatedAt <= 0L || (System.currentTimeMillis() - updatedAt) > maxAgeMs) return emptyList()

      val arr = root.optJSONArray("outbounds") ?: return emptyList()
      val list = ArrayList<JSONObject>(arr.length())
      for (i in 0 until arr.length()) {
        list.add(arr.getJSONObject(i))
      }
      list
    } catch (_: Exception) {
      emptyList()
    }
  }

    fun toggle(context: Context) {
    val appCtx = context.applicationContext
    lastAppCtx = appCtx
    if (isRunning || isConnectingState.value) {
      stop(clearAutoStart = true)
      RichHaptics.perform(HapticPattern.TOGGLE_OFF)
      showToast(appCtx, "Proxy disconnected")
    } else {
      start(appCtx)
    }
  }

  fun restart(context: Context) {
    val appCtx = context.applicationContext
    stopInternal(disableProxy = false, updateUi = true)
    updateUiState(connecting = true, detail = "Restarting tunnel...")
    thread(name = "SingBoxRestarter") {
      Thread.sleep(400)
      start(appCtx)
    }
  }

  fun start(context: Context) {
    if (isRunning) return
    val appCtx = context.applicationContext
    ensureAutoUpdaterStarted(appCtx)
    val myGen = sessionGen.incrementAndGet()

    updateUiState(connecting = true, detail = "Checking network censorship mode...", clearRegime = true)

    thread(name = "SingBoxStarter") {
      try {
        val binaryFile = File(appCtx.applicationInfo.nativeLibraryDir, "libsingbox.so")
        if (!binaryFile.exists()) {
          if (sessionGen.get() == myGen) {
            stopInternal(disableProxy = true, updateUi = false)
            updateUiState(
              running = false,
              connecting = false,
              detail = "Error: libsingbox.so not found",
              haptic = HapticPattern.ERROR
            )
            showToast(appCtx, "Error: libsingbox.so not found")
          }
          return@thread
        }
        try {
          binaryFile.setExecutable(true)
        } catch (_: Exception) {}

        val searchStartMs = System.currentTimeMillis()
        val deadlineMs = searchStartMs + SEARCH_TIMEOUT_MS
        val customMode = isCustomModeRaw(appCtx) && getCustomKey(appCtx).isNotBlank()
        val rawCustomKey = if (customMode) getCustomKey(appCtx) else ""
        val country = getCountryRaw(appCtx)
        val savedLimit = getServerLimitRaw(appCtx)
        val roundSize = if (savedLimit <= 0) 40 else savedLimit.coerceIn(10, 50)

        // Step 1: Automatically diagnose Blacklist vs Whitelist (SNI / CIDR) for the selected country
        val detectedRegime = if (customMode) {
          BlockingRegime.BLACKLIST
        } else {
          updateUiState(detail = "${country.flag} ${country.code}: testing Blacklist / Whitelist...")
          detectBlockingRegime(country, myGen).also { regime ->
            if (sessionGen.get() == myGen) {
              val diagLabel = lastDiagnosisState.value?.type?.displayName ?: regime.displayName
              updateUiState(
                regime = regime,
                detail = "${country.flag} ${country.code}: $diagLabel detected"
              )
            }
          }
        }

        if (sessionGen.get() != myGen) return@thread

        val detectedShortTag = lastDiagnosisState.value?.type?.shortCode ?: detectedRegime.shortCode
        val modeLabel = if (customMode) "Custom" else "${country.code} • $detectedShortTag"

        // Step 2: Use fresh pre-updated cache if available, otherwise fetch live from network
        val cachedPool = loadFreshCachedPool(appCtx, country, detectedRegime, customMode, rawCustomKey)
        var pool = if (cachedPool.isNotEmpty()) {
          updateUiState(
            cachedCount = readCachedPoolCount(appCtx),
            detail = "${country.flag} $modeLabel: using ${cachedPool.size} cached keys..."
          )
          cachedPool
        } else if (customMode) {
          updateUiState(detail = "Parsing custom VLESS / subscription...")
          resolveCustomOutbounds(rawCustomKey).also { fresh ->
            if (fresh.isNotEmpty()) {
              saveCachedPool(appCtx, country, detectedRegime, true, rawCustomKey, fresh)
              FlexVlessRefreshConfig.markUpdated()
              updateUiState(cachedCount = readCachedPoolCount(appCtx))
            }
          }
        } else {
          fetchRegimeRegionalPool(
            context = appCtx,
            country = country,
            regime = detectedRegime,
            desiredPoolSize = maxOf(roundSize * 3, 90),
            myGen = myGen
          ).also { fresh ->
            if (fresh.isNotEmpty()) {
              saveCachedPool(appCtx, country, detectedRegime, false, "", fresh)
              FlexVlessRefreshConfig.markUpdated()
              updateUiState(cachedCount = readCachedPoolCount(appCtx))
            }
          }
        }

        if (sessionGen.get() != myGen) return@thread

        if (pool.isEmpty()) {
          val cachedConfig = File(appCtx.filesDir, "singbox_active.json")
          if (!customMode && cachedConfig.exists() && cachedConfig.length() > 50) {
            updateUiState(detail = "Using last active config, verifying route...")
            val launch = launchAndVerifyConfig(
              binaryFile = binaryFile,
              configFile = cachedConfig,
              roundDeadlineMs = deadlineMs,
              myGen = myGen,
              modeLabel = modeLabel,
              round = 1,
              searchStartMs = searchStartMs
            )
            if (sessionGen.get() != myGen) return@thread
            if (launch.verified) {
              onVerifiedConnected(appCtx, myGen, modeLabel, customMode, detectedRegime)
              return@thread
            }
          }
          stopInternal(disableProxy = true, updateUi = false)
          val errMsg = if (customMode) "Could not parse VLESS link, JSON, or subscription"
          else "Failed to download ${detectedRegime.displayName} VLESS list for ${country.code}"
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: $errMsg",
            haptic = HapticPattern.ERROR
          )
          showToast(appCtx, "Error: $errMsg")
          return@thread
        }

        // Step 3: Search up to 60 seconds across server batches; connect immediately once a working node responds
        var offset = 0
        var round = 1
        var activeRegime = detectedRegime
        var activeLabel = modeLabel
        var triedAlternateRegime = false
        var lastError = "timeout"
        var lastLog = ""
        var verified = false

        while (System.currentTimeMillis() < deadlineMs && sessionGen.get() == myGen) {
          if (offset >= pool.size) {
            if (customMode) {
              offset = 0
            } else {
              val remainingMs = deadlineMs - System.currentTimeMillis()
              if (remainingMs < 10_000L) break

              val justSwitchedRegime = !triedAlternateRegime && country != SingboxCountry.GLOBAL
              val nextRegime = if (justSwitchedRegime) {
                triedAlternateRegime = true
                if (activeRegime == BlockingRegime.WHITELIST) BlockingRegime.BLACKLIST else BlockingRegime.WHITELIST
              } else {
                activeRegime
              }
              activeRegime = nextRegime
              activeLabel = "${country.code} • ${activeRegime.shortCode}"
              val elapsedSec = ((System.currentTimeMillis() - searchStartMs) / 1000L).toInt()

              val altCached = if (justSwitchedRegime) {
                loadFreshCachedPool(appCtx, country, activeRegime, false, "")
              } else emptyList()

              val refreshed = if (altCached.isNotEmpty()) {
                updateUiState(
                  regime = activeRegime,
                  detail = "${country.flag} $activeLabel: using ${altCached.size} cached keys (${elapsedSec}s/60s)..."
                )
                altCached
              } else {
                updateUiState(
                  regime = activeRegime,
                  detail = "${country.flag} $activeLabel: refreshing keys (${elapsedSec}s/60s)..."
                )
                fetchRegimeRegionalPool(
                  context = appCtx,
                  country = country,
                  regime = activeRegime,
                  desiredPoolSize = maxOf(roundSize * 2, 60),
                  myGen = myGen
                ).also { fresh ->
                  if (fresh.isNotEmpty()) {
                    saveCachedPool(appCtx, country, activeRegime, false, "", fresh)
                    FlexVlessRefreshConfig.markUpdated()
                    updateUiState(cachedCount = readCachedPoolCount(appCtx))
                  }
                }
              }

              if (sessionGen.get() != myGen) return@thread
              if (refreshed.isNotEmpty()) {
                pool = refreshed
                offset = 0
              } else {
                break
              }
            }
          }

          val batchEnd = minOf(offset + roundSize, pool.size)
          val batch = pool.subList(offset, batchEnd)
          offset = batchEnd

          val configFile = writeSingboxConfig(appCtx, country, batch, preserveOrder = !customMode)
          val roundBudgetMs = if (customMode) {
            (deadlineMs - System.currentTimeMillis()).coerceAtLeast(6_000L)
          } else {
            minOf(15_000L, (deadlineMs - System.currentTimeMillis()).coerceAtLeast(5_000L))
          }
          val roundDeadlineMs = minOf(deadlineMs, System.currentTimeMillis() + roundBudgetMs)

          val launch = launchAndVerifyConfig(
            binaryFile = binaryFile,
            configFile = configFile,
            roundDeadlineMs = roundDeadlineMs,
            myGen = myGen,
            modeLabel = activeLabel,
            round = round,
            searchStartMs = searchStartMs
          )

          if (sessionGen.get() != myGen) {
            destroyActiveProcess()
            return@thread
          }

          if (launch.verified) {
            verified = true
            break
          }

          lastError = launch.lastError
          if (launch.lastLog.isNotBlank()) lastLog = launch.lastLog

          destroyActiveProcess()
          waitForPortClosed(1_500L)
          round++
        }

        if (sessionGen.get() != myGen) {
          destroyActiveProcess()
          return@thread
        }

        if (verified) {
          onVerifiedConnected(appCtx, myGen, activeLabel, customMode, activeRegime)
        } else {
          stopInternal(disableProxy = true, updateUi = false)
          val logNote = if (lastLog.isNotBlank()) " | $lastLog" else ""
          val detail = "Error: No working server in 60s ($activeLabel: $lastError)"
          updateUiState(
            running = false,
            connecting = false,
            detail = detail,
            haptic = HapticPattern.ERROR
          )
          showToast(appCtx, "$detail$logNote")
        }
      } catch (e: Exception) {
        if (sessionGen.get() == myGen) {
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(
            running = false,
            connecting = false,
            detail = "Failure: ${e.message}",
            haptic = HapticPattern.ERROR
          )
          showToast(appCtx, "Failure: ${e.message}")
        }
      }
    }
  }

  private fun detectBlockingRegime(country: SingboxCountry, myGen: Int): BlockingRegime {
    val diag = BlockingRegimeDetector.diagnose(
      countryCode = country.code,
      isCancelled = { sessionGen.get() != myGen }
    )
    Log.i(TAG, "Blocking diagnosis: ${diag.summary}")
    Handler(Looper.getMainLooper()).post { lastDiagnosisState.value = diag }
    return if (diag.type.isWhitelist) BlockingRegime.WHITELIST else BlockingRegime.BLACKLIST
  }

   private fun onVerifiedConnected(
    appCtx: Context,
    myGen: Int,
    modeLabel: String,
    customMode: Boolean,
    regime: BlockingRegime
  ) {
    lastAppCtx = appCtx
    isRunning = true
    setWasEnabled(appCtx, true)
    applySimplexSocksProxy(enable = true)
    updateUiState(
      running = true,
      connecting = false,
      regime = if (customMode) null else regime,
      detail = "Verified ($modeLabel) • SOCKS5 :$LOCAL_PORT",
      haptic = HapticPattern.SUCCESS
    )
    showToast(appCtx, "Proxy connected & verified ($modeLabel :$LOCAL_PORT)")
    startTunnelWatchdog(appCtx, myGen)

    // Сразу сбрасываем зависшие сокеты SimpleX и запускаем синк AirMessage Mail через поднятый туннель
    thread(name = "SingBoxPostConnectNotify", isDaemon = true) {
      runCatching { Thread.sleep(350L) }
      if (isRunning && sessionGen.get() == myGen) {
        runCatching { platform.androidRestartNetworkObserver() }
        if (AirMailManager.currentAccount() != null) {
          AirMailManager.triggerBackgroundSyncAsync(forceOutbox = false)
        }
      }
    }
  }


  /**
   * Monitors tunnel liveness every 2 minutes while VPN is ON.
   * Scheduled 3h/6h/12h VLESS subscription auto-updates run only when VPN is OFF.
   */
  private fun startTunnelWatchdog(appCtx: Context, myGen: Int) {
    thread(name = "SingBoxWatchdog", isDaemon = true) {
      var lastHealthAtMs = System.currentTimeMillis()
      var consecutiveHealthFailures = 0

      while (isRunning && sessionGen.get() == myGen) {
        try {
          Thread.sleep(2_000L)
        } catch (_: InterruptedException) {
          break
        }
        if (!isRunning || sessionGen.get() != myGen) break

        val now = System.currentTimeMillis()
        if (now - lastHealthAtMs >= HEALTH_CHECK_INTERVAL_MS) {
          lastHealthAtMs = now
          val procAlive = process?.isAlive == true
          val probeOk = procAlive && probeSocks5Once(timeoutMs = 5_000)
          if (probeOk) {
            consecutiveHealthFailures = 0
          } else {
            consecutiveHealthFailures++
            Log.w(TAG, "Health check failed ($consecutiveHealthFailures/2, procAlive=$procAlive)")
            if (consecutiveHealthFailures >= 2 || !procAlive) {
              Log.i(TAG, "Active tunnel dropped — auto-recovering")
              restart(appCtx)
              return@thread
            }
          }
        }
      }
    }
  }

  private fun launchAndVerifyConfig(
    binaryFile: File,
    configFile: File,
    roundDeadlineMs: Long,
    myGen: Int,
    modeLabel: String,
    round: Int,
    searchStartMs: Long,
    silent: Boolean = false
  ): CoreLaunchResult {
    destroyActiveProcess()

    if (!silent) {
      val elapsed = ((System.currentTimeMillis() - searchStartMs) / 1000L).toInt()
      updateUiState(detail = "Searching $modeLabel (${elapsed}s/60s) • batch #$round...")
    }

    val pb = ProcessBuilder(
      binaryFile.absolutePath,
      "run",
      "-c",
      configFile.absolutePath
    )
    pb.redirectErrorStream(true)
    val proc = pb.start()
    process = proc

    val lastLog = AtomicReference("")
    val urlTestReady = AtomicBoolean(false)
    thread(name = "SingBoxLogReader", isDaemon = true) {
      try {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
            Log.d(TAG, clean)
            if (clean.contains("available in ", ignoreCase = true)) {
              urlTestReady.set(true)
            }
            if (clean.contains("FATAL", ignoreCase = true) ||
              clean.contains("ERROR", ignoreCase = true) ||
              clean.contains("panic", ignoreCase = true)
            ) {
              lastLog.set(clean)
            } else if (lastLog.get().isEmpty() && clean.isNotEmpty()) {
              lastLog.set(clean)
            }
          }
        }
      } catch (_: Exception) {}
    }

    var portOpen = false
    for (i in 0 until 24) {
      if (sessionGen.get() != myGen || !proc.isAlive) break
      try {
        Socket().use { s ->
          s.connect(InetSocketAddress("127.0.0.1", LOCAL_PORT), 250)
          portOpen = true
        }
        break
      } catch (_: Exception) {
        Thread.sleep(250)
      }
    }

    if (!portOpen) {
      val err = if (!proc.isAlive) {
        val logText = lastLog.get()
        if (logText.isNotBlank()) logText else "core exit ${proc.exitValue()}"
      } else {
        "port $LOCAL_PORT timeout"
      }
      return CoreLaunchResult(verified = false, portOpen = false, lastLog = lastLog.get(), lastError = err)
    }

    for (w in 0 until 14) {
      if (urlTestReady.get() || !proc.isAlive || sessionGen.get() != myGen) break
      if (System.currentTimeMillis() >= roundDeadlineMs) break
      Thread.sleep(250)
    }

    var lastErr = "timeout"
    var attempt = 0
    while (System.currentTimeMillis() < roundDeadlineMs && proc.isAlive && sessionGen.get() == myGen) {
      if (!silent) {
        val elapsed = ((System.currentTimeMillis() - searchStartMs) / 1000L).toInt().coerceAtMost(60)
        updateUiState(detail = "Verifying $modeLabel (${elapsed}s/60s) • batch #$round...")
      }
      val probeUrl = VERIFY_PROBE_URLS[attempt % VERIFY_PROBE_URLS.size]
      attempt++
      try {
        val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LOCAL_PORT))
        val conn = (URL(probeUrl).openConnection(socksProxy) as HttpURLConnection).apply {
          connectTimeout = 4000
          readTimeout = 4000
          useCaches = false
          instanceFollowRedirects = true
        }
        try {
          val code = conn.responseCode
          if (code in 200..299) {
            return CoreLaunchResult(verified = true, portOpen = true, lastLog = lastLog.get(), lastError = "")
          } else {
            lastErr = "HTTP $code"
          }
        } finally {
          conn.disconnect()
        }
      } catch (e: Exception) {
        lastErr = e.message ?: "timeout"
      }

      if (System.currentTimeMillis() + 600L < roundDeadlineMs && sessionGen.get() == myGen) {
        Thread.sleep(600)
      } else {
        break
      }
    }

    return CoreLaunchResult(verified = false, portOpen = true, lastLog = lastLog.get(), lastError = lastErr)
  }

  private fun probeSocks5Once(timeoutMs: Int): Boolean {
    for (url in VERIFY_PROBE_URLS.take(2)) {
      try {
        val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LOCAL_PORT))
        val conn = (URL(url).openConnection(socksProxy) as HttpURLConnection).apply {
          connectTimeout = timeoutMs
          readTimeout = timeoutMs
          useCaches = false
          instanceFollowRedirects = true
        }
        try {
          if (conn.responseCode in 200..299) return true
        } finally {
          conn.disconnect()
        }
      } catch (_: Exception) {}
    }
    return false
  }

  private fun destroyActiveProcess() {
    try {
      process?.destroy()
      process?.destroyForcibly()
      process = null
    } catch (_: Exception) {}
  }

  private fun waitForPortClosed(maxWaitMs: Long) {
    val end = System.currentTimeMillis() + maxWaitMs
    while (System.currentTimeMillis() < end) {
      val stillOpen = try {
        Socket().use { s ->
          s.connect(InetSocketAddress("127.0.0.1", LOCAL_PORT), 150)
          true
        }
      } catch (_: Exception) {
        false
      }
      if (!stillOpen) return
      Thread.sleep(150)
    }
  }

    fun stop(clearAutoStart: Boolean = true) {
    if (clearAutoStart) {
      lastAppCtx?.let { setWasEnabled(it, false) }
    }
    sessionGen.incrementAndGet()
    stopInternal(disableProxy = true, updateUi = true)
  }

  private fun applySimplexSocksProxy(enable: Boolean) {
    if (!controller.hasChatCtrl()) return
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

  /**
   * Безопасное восстановление при старте приложения и возврате из фона:
   * 1) Если VPN был включён до перезапуска — автоматически поднимает его один раз на старте.
   * 2) Если VPN уже работает, но залип в Doze — мгновенно перезапускает туннель.
   * 3) Если VPN был выключен — снимает залипший 127.0.0.1:20808 из NetCfg SimpleX.
   */
  fun onAppResumed(context: Context) {
    val appCtx = context.applicationContext
    lastAppCtx = appCtx
    thread(name = "SingBoxResumeCheck", isDaemon = true) {
      if (isRunning) {
        val alive = process?.isAlive == true && probeSocks5Once(timeoutMs = 3_500)
        if (!alive) {
          Log.w(TAG, "SingBox tunnel stalled in background — restarting immediately")
          restart(appCtx)
        }
      } else if (!isConnectingState.value) {
        if (wasEnabled(appCtx)) {
          if (autoRestoreAttempted.compareAndSet(false, true)) {
            Log.i(TAG, "SingBox was active before restart — auto-restoring tunnel")
            start(appCtx)
          }
        } else {
          if (!controller.hasChatCtrl() || controller.chatModel.chatRunning.value != true) return@thread
          withBGApi {
            runCatching {
              val currentProxy = controller.getNetCfg().socksProxy?.toString().orEmpty()
              if (currentProxy.contains("127.0.0.1") && currentProxy.contains("$LOCAL_PORT")) {
                Log.w(TAG, "Clearing stale local SOCKS5 proxy while SingBox is stopped")
                applySimplexSocksProxy(enable = false)
              }
            }
          }
        }
      }
    }
  }

  private fun writeSingboxConfig(
    context: Context,
    country: SingboxCountry,
    batchOutbounds: List<JSONObject>,
    preserveOrder: Boolean
  ): File {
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
    val targetTag = registerOutbounds(cleanOutbounds, batchOutbounds, preserveOrder = preserveOrder)

    cleanOutbounds.put(JSONObject().apply {
      put("type", "direct")
      put("tag", "direct")
    })

    root.put("outbounds", cleanOutbounds)

    val dns = JSONObject().apply {
      val servers = JSONArray().apply {
        put(JSONObject().apply {
          put("tag", "proxy-dns")
          put("address", "tcp://8.8.8.8")
          put("detour", targetTag)
        })
        put(JSONObject().apply {
          put("tag", "direct-dns")
          put("address", country.directDnsAddress)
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

  private fun sourcesForCountryAndRegime(
    country: SingboxCountry,
    regime: BlockingRegime
  ): List<RegionalSource> {
    val base = when (country) {
      SingboxCountry.RU -> if (regime == BlockingRegime.WHITELIST) RU_WHITELIST_SOURCES else RU_BLACKLIST_SOURCES
      SingboxCountry.IR -> if (regime == BlockingRegime.WHITELIST) IR_WHITELIST_SOURCES else IR_BLACKLIST_SOURCES
      SingboxCountry.CN -> if (regime == BlockingRegime.WHITELIST) CN_WHITELIST_SOURCES else CN_BLACKLIST_SOURCES
      SingboxCountry.TR -> if (regime == BlockingRegime.WHITELIST) TR_WHITELIST_SOURCES else TR_BLACKLIST_SOURCES
      SingboxCountry.BY -> if (regime == BlockingRegime.WHITELIST) BY_WHITELIST_SOURCES else BY_BLACKLIST_SOURCES
      SingboxCountry.TM -> if (regime == BlockingRegime.WHITELIST) TM_WHITELIST_SOURCES else TM_BLACKLIST_SOURCES
      SingboxCountry.GLOBAL -> GLOBAL_SOURCES
    }
    if (regime == BlockingRegime.WHITELIST && lastDiagnosisState.value?.type == BlockingType.WHITELIST_SNI) {
      return base.sortedByDescending { src ->
        val isSniFocused = src.path.contains("SNI", ignoreCase = true) || src.repo == "wl"
        src.priorityBonus + if (isSniFocused) 25 else 0
      }
    }
    return base
  }

  private fun fetchRegimeRegionalPool(
    context: Context,
    country: SingboxCountry,
    regime: BlockingRegime,
    desiredPoolSize: Int,
    myGen: Int,
    silent: Boolean = false
  ): List<JSONObject> {
    val sources = sourcesForCountryAndRegime(country, regime)
    if (!silent) {
      updateUiState(detail = "${country.flag} ${country.code} [${regime.displayName}]: fetching VLESS...")
    }

    val fetchPool = Executors.newFixedThreadPool(minOf(7, sources.size + 1))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()
    var rawFallbacks: List<JSONObject> = emptyList()

    try {
      val fallbackFuture = if (regime == BlockingRegime.BLACKLIST) {
        fetchPool.submit(Callable { downloadVerifiedFallbackOutbounds() })
      } else null

      val regionalTasks = sources.map { src ->
        Callable {
          if (sessionGen.get() != myGen) return@Callable emptyList<ScoredVlessCandidate>()
          val text = downloadSourceWithMirrors(src, country.preferCdnFirst, regime)
          if (text.isNullOrBlank()) emptyList() else extractAndScoreVless(text, country, regime, src)
        }
      }
      val futures = fetchPool.invokeAll(regionalTasks, 22, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          try {
            rawCandidates.addAll(f.get())
          } catch (_: Exception) {}
        }
      }
      if (fallbackFuture != null) {
        try {
          rawFallbacks = fallbackFuture.get(5, TimeUnit.SECONDS)
        } catch (_: Exception) {}
      }
    } catch (e: Exception) {
      Log.w(TAG, "Regime fetch error (${country.code}/${regime.shortCode}): ${e.message}")
    } finally {
      fetchPool.shutdownNow()
    }

    if (sessionGen.get() != myGen) return emptyList()

    val aliveRegional = if (rawCandidates.isNotEmpty()) {
      val dedupMap = LinkedHashMap<String, ScoredVlessCandidate>(rawCandidates.size)
      for (c in rawCandidates) {
        val prev = dedupMap[c.dedupKey]
        if (prev == null || c.score > prev.score) {
          dedupMap[c.dedupKey] = c
        }
      }

            val probeCap = if (regime == BlockingRegime.WHITELIST) {
        maxOf(desiredPoolSize * 2, 180).coerceAtMost(220)
      } else {
        maxOf(desiredPoolSize, 96).coerceAtMost(140)
      }
      val sortedCandidates = dedupMap.values.sortedByDescending { it.score }
      val maxPerSourceProbe = maxOf(24, (probeCap / sources.size.coerceAtLeast(1)) + 12)
      val perSourceCount = HashMap<String, Int>()
      val toProbe = ArrayList<ScoredVlessCandidate>(probeCap)
      val addedKeys = HashSet<String>(probeCap)

      for (cand in sortedCandidates) {
        val cur = perSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceProbe) continue
        perSourceCount[cand.sourceTag] = cur + 1
        toProbe.add(cand)
        addedKeys.add(cand.dedupKey)
        if (toProbe.size >= probeCap) break
      }
      // Если часть источников не ответила — добиваем лимит из оставшихся живых источников
      if (toProbe.size < probeCap) {
        for (cand in sortedCandidates) {
          if (toProbe.size >= probeCap) break
          if (cand.dedupKey in addedKeys) continue
          toProbe.add(cand)
          addedKeys.add(cand.dedupKey)
        }
      }


      if (!silent) {
        updateUiState(detail = "${country.flag} ${country.code} [${regime.shortCode}]: TLS probe (${toProbe.size})...")
      }

      val probePool = Executors.newFixedThreadPool(32)
      val alive = mutableListOf<ScoredVlessCandidate>()
      val timeoutMs = if (regime == BlockingRegime.WHITELIST) {
        maxOf(country.maxLatencyMs, 1_200)
      } else {
        country.maxLatencyMs.coerceAtLeast(650)
      }

      try {
        val tasks = toProbe.map { cand ->
          Callable {
            if (sessionGen.get() != myGen) return@Callable null
            val ip = resolveIpv4(cand.parts.server) ?: return@Callable null
            if (isBogonOrLocalHost(ip)) return@Callable null
            val rtt = if (regime == BlockingRegime.WHITELIST || cand.parts.security == "reality") {
              measureTcpLatency(ip, cand.parts.port, timeoutMs)
            } else {
              probeTlsLatency(ip, cand.parts.port, cand.parts.sni, timeoutMs)
            }
            if (rtt in 1..(timeoutMs + 250)) {
              cand.copy(resolvedIp = ip, latencyMs = rtt)
            } else null
          }
        }
        val futures = probePool.invokeAll(tasks, 16, TimeUnit.SECONDS)
        for (f in futures) {
          if (f.isDone && !f.isCancelled) {
            try {
              f.get()?.let { alive.add(it) }
            } catch (_: Exception) {}
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Probe error (${country.code}/${regime.shortCode}): ${e.message}")
      } finally {
        probePool.shutdownNow()
      }

      val rankedAlive = alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
      val maxPerSourceFinal = maxOf(8, (desiredPoolSize / sources.size.coerceAtLeast(1)) + 6)
      val finalSourceCount = HashMap<String, Int>()
      val selected = ArrayList<JSONObject>(desiredPoolSize)
      val selectedKeys = HashSet<String>()
      for (cand in rankedAlive) {
        val cur = finalSourceCount[cand.sourceTag] ?: 0
        if (cur >= maxPerSourceFinal) continue
        val ob = buildVlessJsonOutbound(cand.parts, resolvedIp = cand.resolvedIp) ?: continue
        finalSourceCount[cand.sourceTag] = cur + 1
        selected.add(ob)
        selectedKeys.add(cand.dedupKey)
        if (selected.size >= desiredPoolSize) break
      }
      if (selected.size < desiredPoolSize) {
        for (cand in rankedAlive) {
          if (selected.size >= desiredPoolSize) break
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

    if (sessionGen.get() != myGen) return emptyList()

    if (regime == BlockingRegime.WHITELIST && aliveRegional.isNotEmpty()) {
      Log.i(TAG, "Whitelist pool (${country.code}): scraped=${rawCandidates.size}, tlsAlive=${aliveRegional.size}")
      return aliveRegional
    }

    if (rawFallbacks.isEmpty() && aliveRegional.isEmpty()) {
      rawFallbacks = downloadVerifiedFallbackOutbounds()
    }

    val aliveFallbacks = if (rawFallbacks.isNotEmpty()) {
      probeAndPrepareFallbacks(rawFallbacks.shuffled().take(48), maxOf(16, desiredPoolSize / 2), country.maxLatencyMs, myGen)
    } else {
      emptyList()
    }

    val result = ArrayList<JSONObject>(desiredPoolSize)
    var rIdx = 0
    var fIdx = 0
    while (result.size < desiredPoolSize && (rIdx < aliveRegional.size || fIdx < aliveFallbacks.size)) {
      if (fIdx < aliveFallbacks.size && (result.size % 3 == 0 || rIdx >= aliveRegional.size)) {
        result.add(aliveFallbacks[fIdx++])
      } else if (rIdx < aliveRegional.size) {
        result.add(aliveRegional[rIdx++])
      }
    }

    Log.i(
      TAG,
      "Hybrid pool (${country.code}/${regime.shortCode}): scraped=${rawCandidates.size}, tlsAliveRegional=${aliveRegional.size}, aliveFallbacks=${aliveFallbacks.size}, pool=${result.size}"
    )
    return result
  }

  private fun probeAndPrepareFallbacks(
    candidates: List<JSONObject>,
    maxCount: Int,
    timeoutMs: Int,
    myGen: Int
  ): List<JSONObject> {
    val pool = Executors.newFixedThreadPool(16)
    val alive = mutableListOf<Pair<Int, JSONObject>>()
    try {
      val tasks = candidates.map { ob ->
        Callable {
          if (sessionGen.get() != myGen) return@Callable null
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

  private fun downloadSourceWithMirrors(
    source: RegionalSource,
    preferCdnFirst: Boolean,
    regime: BlockingRegime
  ): String? {
    for (url in source.mirrorUrls(preferCdnFirst, regime)) {
      try {
        val text = downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
        if (text.isNotBlank() && (text.contains("vless://", ignoreCase = true) || !text.trimStart().startsWith("<"))) {
          return text
        }
      } catch (e: Exception) {
        Log.d(TAG, "Mirror failed ($url): ${e.message}")
      }
    }
    return null
  }

  private fun extractAndScoreVless(
    rawBody: String,
    country: SingboxCountry,
    regime: BlockingRegime,
    source: RegionalSource
  ): List<ScoredVlessCandidate> {
    val decoded = decodeBase64Safely(rawBody)
    val normalizedBody = if (decoded.contains("&amp;")) decoded.replace("&amp;", "&") else decoded
    val out = ArrayList<ScoredVlessCandidate>()

    for (match in VLESS_EXTRACT_REGEX.findAll(normalizedBody)) {
      val uri = match.value.trimEnd(',', ';', ')')
      parseAndScoreRegionalVless(uri, country, regime, source)?.let { out.add(it) }
    }
    return out
  }

  private fun parseAndScoreRegionalVless(
    rawUri: String,
    country: SingboxCountry,
    regime: BlockingRegime,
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
    val isWs = parsed.transport == "ws" || parsed.transport == "websocket"
    val isGrpc = parsed.transport == "grpc"
    val isCdnFronted = !isIpLiteral(parsed.host) && !parsed.host.equals(parsed.server, ignoreCase = true)

    when (country) {
      SingboxCountry.RU, SingboxCountry.BY -> {
        if (regime == BlockingRegime.WHITELIST) {
          if (parsed.security == "reality") score += 45
          if (parsed.safeFlow != null) score += 22
          if (RU_WL_SNI_HINTS.any { sniLow.contains(it) }) score += 32
          if (parsed.transport == "tcp" || isGrpc) score += 14
        } else {
          if (parsed.security == "reality") score += 35
          if (parsed.safeFlow != null) score += 20
          if (parsed.transport == "tcp" || isGrpc) score += 10
          if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
          if (country == SingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
            score -= 18
          }
        }
      }

      SingboxCountry.IR -> {
        if (regime == BlockingRegime.WHITELIST) {
          if ((isWs || isGrpc) && parsed.security == "tls") score += 38
          if (isCdnFronted) score += 24
          if (parsed.port in CDN_TLS_PORTS) score += 18
          if (parsed.security == "reality" && parsed.port == 443) score += 32
          if (parsed.fp in setOf("chrome", "firefox", "randomized", "random")) score += 12
        } else {
          if (parsed.security == "reality") score += 32
          if (isWs && parsed.security == "tls") score += 26
          if (isGrpc && parsed.security == "tls") score += 22
          if (parsed.port in CDN_TLS_PORTS) score += 14
        }
      }

      SingboxCountry.CN -> {
        if (regime == BlockingRegime.WHITELIST) {
          if (parsed.security == "reality" && parsed.safeFlow != null && parsed.port == 443) score += 48
          else if (parsed.security == "reality") score += 30
          if (CN_CLEAN_SNI_HINTS.any { sniLow.contains(it) }) score += 24
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port == 443) score += 24
          if (parsed.allowInsecure) score -= 45
          if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 20
        } else {
          if (parsed.security == "reality" && parsed.safeFlow != null) score += 40
          else if (parsed.security == "reality") score += 25
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port == 443) score += 20
          if (parsed.allowInsecure) score -= 35
          if (ASIA_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
        }
      }

      SingboxCountry.TR -> {
        if (regime == BlockingRegime.WHITELIST) {
          if (parsed.security == "reality" && parsed.port == 443) score += 42
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port == 443) score += 24
          if (TR_NEAR_REMARK_HINTS.any { remarkUp.contains(it) }) score += 16
        } else {
          if (parsed.security == "reality") score += 30
          if (parsed.safeFlow != null) score += 16
          if (TR_NEAR_REMARK_HINTS.any { remarkUp.contains(it) }) score += 14
        }
      }

      SingboxCountry.TM -> {
        if (regime == BlockingRegime.WHITELIST) {
          if (parsed.security == "reality" && parsed.port == 443) score += 46
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port in CDN_TLS_PORTS) score += 30
          if (isCdnFronted) score += 20
          if (RU_WL_SNI_HINTS.any { sniLow.contains(it) } || CN_CLEAN_SNI_HINTS.any { sniLow.contains(it) }) score += 18
        } else {
          if (parsed.security == "reality" && parsed.port == 443) score += 38
          if ((isWs || isGrpc) && parsed.port in CDN_TLS_PORTS) score += 22
        }
      }

      SingboxCountry.GLOBAL -> {
        if (parsed.security == "reality") score += 28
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
    preserveOrder: Boolean
  ): String {
    val selected = if (preserveOrder) rawOutbounds else rawOutbounds.shuffled()
    val usedTags = mutableSetOf<String>()
    val proxyTags = JSONArray()

    for ((index, ob) in selected.withIndex()) {
      val copy = JSONObject(ob.toString())
      val rawTag = copy.optString("tag").ifBlank { "proxy" }
      var cleanTag = rawTag.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
      if (cleanTag.isBlank()) cleanTag = "proxy"
      if (cleanTag.length > 24) cleanTag = cleanTag.substring(0, 24)

      var uniqueTag = cleanTag
      if (usedTags.contains(uniqueTag) || uniqueTag == "direct" || uniqueTag == "auto") {
        uniqueTag = "${cleanTag}_$index"
      }
      usedTags.add(uniqueTag)
      copy.put("tag", uniqueTag)
      if (!copy.has("connect_timeout")) {
        copy.put("connect_timeout", "4s")
      }

      cleanOutbounds.put(copy)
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

    val normalized = if (content.contains("&amp;")) content.replace("&amp;", "&") else content
    for (match in VLESS_EXTRACT_REGEX.findAll(normalized)) {
      val uri = match.value.trimEnd(',', ';', ')')
      parseVlessParts(uri)?.let { parts ->
        val resolved = resolveIpv4(parts.server)
        buildVlessJsonOutbound(parts, resolvedIp = resolved)?.let { results.add(it) }
      }
    }

    return results
  }

  private fun decodeBase64Safely(rawInput: String): String {
    val input = rawInput.trim().removePrefix("\uFEFF")

    if (input.contains("vless://", ignoreCase = true) ||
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
        useCaches = false
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "v2rayNG/1.8.5")
        setRequestProperty("Cache-Control", "no-cache")
        setRequestProperty("Pragma", "no-cache")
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
