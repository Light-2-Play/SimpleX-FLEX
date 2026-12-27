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
import chat.simplex.p2p.mail.AirMailManager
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

enum class DesktopBlockingRegime(
  val shortCode: String,
  val displayName: String
) {
  BLACKLIST("BL", "Blacklist"),
  WHITELIST("WL", "Whitelist")
}

enum class DesktopSingboxCountry(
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
  private const val SEARCH_TIMEOUT_MS = 60_000L
  private const val HEALTH_CHECK_INTERVAL_MS = 2L * 60L * 1000L
  private const val OFFLINE_SCHEDULER_TICK_MS = 60_000L
  private const val OFFLINE_RETRY_BACKOFF_MS = 10L * 60L * 1000L
  const val DEFAULT_SERVER_LIMIT = 25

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
    fun mirrorUrls(preferCdnFirst: Boolean, regime: DesktopBlockingRegime): List<String> {
      val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
      val jsd = "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val fastly = "https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path"
      val githack = "https://raw.githack.com/$owner/$repo/$branch/$path"
      val std = if (preferCdnFirst) listOf(jsd, fastly, githack, raw) else listOf(raw, jsd, fastly, githack)
      return if (regime == DesktopBlockingRegime.WHITELIST && whitelistMirrorsFirst.isNotEmpty()) {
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

  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = true
  }

  @Volatile
  private var process: Process? = null
  private val sessionGen = AtomicInteger(0)
  private val updatingFlag = AtomicBoolean(false)
  private val autoUpdaterStarted = AtomicBoolean(false)
  private val autoRestoreAttempted = AtomicBoolean(false)
  private val startupMailSyncAttempted = AtomicBoolean(false)
  private var loaded = false
  private var shutdownHookRegistered = false

  @Volatile
  var wasEnabled: Boolean = false
    private set

  @Volatile
  var isRunning: Boolean = false
    private set

  val isConnectingState = mutableStateOf(false)
  val isUpdatingState = mutableStateOf(false)
  val cachedCountState = mutableStateOf(0)
  val statusDetailState = mutableStateOf("")
  val detectedRegimeState = mutableStateOf<DesktopBlockingRegime?>(null)
  val lastDiagnosisState = mutableStateOf<BlockingDiagnosis?>(null)

  val serverLimitState = mutableStateOf(DEFAULT_SERVER_LIMIT)
  val customModeState = mutableStateOf(false)
  val customKeyState = mutableStateOf("")
  val autoRouteSimplexState = mutableStateOf(true)
  val countryState = mutableStateOf(DesktopSingboxCountry.RU)

  private fun prefsDir(): File = File(getAppFilePath("flex_settings_dir")).apply { mkdirs() }
  private fun prefsFile(): File = File(prefsDir(), "singbox_desktop_prefs.json")
  private fun activeConfigFile(): File = File(prefsDir(), "singbox_active.json")
  private fun poolCacheFile(customMode: Boolean, regime: DesktopBlockingRegime): File {
    val suffix = if (customMode) "CUSTOM" else regime.shortCode
    return File(prefsDir(), "vless_cached_pool_$suffix.json")
  }

  fun ensureLoaded() {
    FlexVlessRefreshConfig.ensureLoaded()
    if (!loaded) {
      loaded = true
      if (!shutdownHookRegistered) {
        shutdownHookRegistered = true
        runCatching {
          Runtime.getRuntime().addShutdownHook(Thread {
            // Shutdown preserves wasEnabled so SingBox auto-restores on next launch
            sessionGen.incrementAndGet()
            stopInternal(disableProxy = true, updateUi = false)
          })
        }
      }
      runCatching {
        val f = prefsFile()
        if (f.exists()) {
          val obj = json.parseToJsonElement(f.readText()).jsonObject
          serverLimitState.value = obj["serverLimit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_SERVER_LIMIT
          customModeState.value = obj["customMode"]?.jsonPrimitive?.booleanOrNull ?: false
          customKeyState.value = obj["customKey"]?.jsonPrimitive?.contentOrNull ?: ""
          autoRouteSimplexState.value = obj["autoRouteSimplex"]?.jsonPrimitive?.booleanOrNull ?: true
          countryState.value = DesktopSingboxCountry.fromCode(obj["countryCode"]?.jsonPrimitive?.contentOrNull)
          wasEnabled = obj["wasEnabled"]?.jsonPrimitive?.booleanOrNull ?: false
        }
      }
      cachedCountState.value = readCachedPoolCount()
    }
    ensureAutoUpdaterStarted()
    scheduleStartupRestoreAndMailSync()
  }

  private fun scheduleStartupRestoreAndMailSync() {
    if (autoRestoreAttempted.compareAndSet(false, true)) {
      thread(name = "DesktopSingBoxAutoRestore", isDaemon = true) {
        runCatching {
          Thread.sleep(1_500L)
          if (wasEnabled && !isRunning && !isConnectingState.value) {
            start()
          } else if (!wasEnabled && !isRunning && !isConnectingState.value) {
            clearStaleProxyIfNeeded()
          }
        }
      }
    }

    if (startupMailSyncAttempted.compareAndSet(false, true)) {
      thread(name = "DesktopAirMailStartupSync", isDaemon = true) {
        runCatching {
          Thread.sleep(2_000L)
          AirMailManager.ensureLoaded()
          val acc = AirMailManager.currentAccount() ?: return@thread
          if (acc.useSocksProxy && wasEnabled && !isRunning) {
            var waitedMs = 0L
            while (waitedMs < 12_000L && !isRunning) {
              Thread.sleep(500L)
              waitedMs += 500L
            }
            // If SingBox connected, onVerifiedConnected already triggered the sync
            if (isRunning) return@thread
          }
          AirMailManager.triggerBackgroundSyncAsync(forceOutbox = false)
        }
      }
    }
  }

  private fun clearStaleProxyIfNeeded() {
    if (!controller.hasChatCtrl() || controller.chatModel.chatRunning.value != true) return
    withBGApi {
      runCatching {
        val currentProxy = controller.getNetCfg().socksProxy?.toString().orEmpty()
        if (currentProxy.contains("127.0.0.1") && currentProxy.contains("$LOCAL_PORT")) {
          applySimplexSocksProxy(enable = false)
        }
      }
    }
  }

  /**
   * Background scheduler that auto-updates both BL and WL VLESS subscriptions
   * every 3h / 6h / 12h strictly while In-App VPN is OFF (disconnected).
   */
  fun ensureAutoUpdaterStarted() {
    if (!autoUpdaterStarted.compareAndSet(false, true)) return
    thread(name = "DesktopSingBoxOfflineAutoUpdater", isDaemon = true) {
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
            val customMode = customModeState.value
            val country = countryState.value
            val cacheMissing = if (customMode) {
              !poolCacheFile(true, DesktopBlockingRegime.BLACKLIST).exists()
            } else if (country == DesktopSingboxCountry.GLOBAL) {
              !poolCacheFile(false, DesktopBlockingRegime.BLACKLIST).exists()
            } else {
              !poolCacheFile(false, DesktopBlockingRegime.BLACKLIST).exists() ||
                !poolCacheFile(false, DesktopBlockingRegime.WHITELIST).exists()
            }
            val due = cacheMissing || lastUpdatedMs <= 0L || (now - lastUpdatedMs >= intervalMs)

            if (due) {
              val rawCustomKey = if (customMode) customKeyState.value else ""
              val isCustomSubUrl = customMode && (
                rawCustomKey.startsWith("http://", ignoreCase = true) ||
                  rawCustomKey.startsWith("https://", ignoreCase = true)
              )
              if (!customMode || isCustomSubUrl) {
                val ok = performPoolUpdate(manual = false)
                if (!ok) {
                  nextRetryAllowedAtMs = System.currentTimeMillis() + OFFLINE_RETRY_BACKOFF_MS
                }
              }
            }
          }
        } catch (_: Exception) {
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
  fun updateKeysManually() {
    ensureLoaded()
    if (isConnectingState.value || updatingFlag.get()) return
    thread(name = "DesktopSingBoxManualUpdater", isDaemon = true) {
      performPoolUpdate(manual = true)
    }
  }

  private fun performPoolUpdate(manual: Boolean): Boolean {
    if (!updatingFlag.compareAndSet(false, true)) return false
    val myGen = sessionGen.get()

    try {
      val customMode = customModeState.value && customKeyState.value.isNotBlank()
      val rawCustomKey = if (customMode) customKeyState.value else ""
      val country = countryState.value
      val savedLimit = serverLimitState.value
      val desiredPoolSize = maxOf((if (savedLimit <= 0) 40 else savedLimit.coerceIn(10, 50)) * 3, 90)

      if (customMode) {
        if (manual) {
          updateUiState(updating = true, detail = "Updating custom VLESS subscription...")
        } else {
          updateUiState(updating = true)
        }
        val freshPool = resolveCustomOutbounds(rawCustomKey)
        if (freshPool.isNotEmpty()) {
          saveCachedPool(country, DesktopBlockingRegime.BLACKLIST, true, rawCustomKey, freshPool)
          FlexVlessRefreshConfig.markUpdated()
          val msg = if (isRunning) "Updated Custom (${freshPool.size} keys) • Click Restart to apply"
          else "Updated Custom • ${freshPool.size} VLESS keys ready"
          if (manual) {
            updateUiState(updating = false, cachedCount = freshPool.size, detail = msg)
          } else {
            updateUiState(updating = false, cachedCount = freshPool.size)
          }
          return true
        } else {
          if (manual) {
            updateUiState(updating = false, detail = "Failed to update custom VLESS subscription")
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
        country = country,
        regime = DesktopBlockingRegime.BLACKLIST,
        desiredPoolSize = desiredPoolSize,
        myGen = myGen,
        silent = !manual
      )
      if (blPool.isNotEmpty()) {
        saveCachedPool(country, DesktopBlockingRegime.BLACKLIST, false, "", blPool)
      }

      if (manual && sessionGen.get() != myGen) return false

      val wlPool = if (country == DesktopSingboxCountry.GLOBAL) {
        if (blPool.isNotEmpty()) {
          saveCachedPool(country, DesktopBlockingRegime.WHITELIST, false, "", blPool)
        }
        emptyList()
      } else {
        if (manual) {
          updateUiState(detail = "${country.flag} ${country.code}: updating Whitelist (2/2)...")
        }
        fetchRegimeRegionalPool(
          country = country,
          regime = DesktopBlockingRegime.WHITELIST,
          desiredPoolSize = desiredPoolSize,
          myGen = myGen,
          silent = !manual
        ).also { freshWl ->
          if (freshWl.isNotEmpty()) {
            saveCachedPool(country, DesktopBlockingRegime.WHITELIST, false, "", freshWl)
          }
        }
      }

      val totalSaved = readCachedPoolCount()
      val anyUpdated = blPool.isNotEmpty() || wlPool.isNotEmpty()

      if (anyUpdated) {
        FlexVlessRefreshConfig.markUpdated()
        val summary = if (country == DesktopSingboxCountry.GLOBAL) {
          "${country.code} • ${blPool.size} keys"
        } else {
          "${country.code} • BL: ${blPool.size}, WL: ${wlPool.size}"
        }
        val updatedMsg = if (isRunning) {
          "Updated $summary • Click Restart to apply"
        } else {
          "Updated $summary ready"
        }

        if (manual) {
          updateUiState(updating = false, cachedCount = totalSaved, detail = updatedMsg)
        } else {
          updateUiState(updating = false, cachedCount = totalSaved)
        }
        return true
      } else {
        if (manual) {
          updateUiState(updating = false, detail = "Failed to update BL & WL keys for ${country.code}")
        } else {
          updateUiState(updating = false)
        }
        return false
      }
    } catch (e: Exception) {
      if (manual) {
        updateUiState(updating = false, detail = "Update failed: ${e.message}")
      } else {
        updateUiState(updating = false)
      }
      return false
    } finally {
      updatingFlag.set(false)
      updateUiState(updating = false)
    }
  }

  private fun readSingleCacheCount(file: File, expectedCountryCode: String?): Int = runCatching {
    if (!file.exists()) return 0
    val obj = json.parseToJsonElement(file.readText()).jsonObject
    if (expectedCountryCode != null && !obj["country"]?.jsonPrimitive?.contentOrNull.equals(expectedCountryCode, ignoreCase = true)) {
      return 0
    }
    obj["outbounds"]?.jsonArray?.size ?: 0
  }.getOrDefault(0)

  private fun readCachedPoolCount(): Int {
    return if (customModeState.value) {
      readSingleCacheCount(poolCacheFile(true, DesktopBlockingRegime.BLACKLIST), null)
    } else {
      val country = countryState.value
      val bl = readSingleCacheCount(poolCacheFile(false, DesktopBlockingRegime.BLACKLIST), country.code)
      val wl = if (country == DesktopSingboxCountry.GLOBAL) 0
      else readSingleCacheCount(poolCacheFile(false, DesktopBlockingRegime.WHITELIST), country.code)
      bl + wl
    }
  }

  private fun saveCachedPool(
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime,
    customMode: Boolean,
    customKey: String,
    outbounds: List<JsonObject>
  ) {
    runCatching {
      val root = buildJsonObject {
        put("country", country.code)
        put("regime", regime.shortCode)
        put("customMode", customMode)
        put("customKeyHash", if (customMode) customKey.hashCode() else 0)
        put("updatedAtMs", System.currentTimeMillis())
        put("outbounds", JsonArray(outbounds))
      }
      poolCacheFile(customMode, regime).writeText(json.encodeToString(JsonObject.serializer(), root))
    }
  }

  private fun loadFreshCachedPool(
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime,
    customMode: Boolean,
    customKey: String
  ): List<JsonObject> = runCatching {
    val f = poolCacheFile(customMode, regime)
    if (!f.exists()) return emptyList()
    val root = json.parseToJsonElement(f.readText()).jsonObject
    val cachedCustom = root["customMode"]?.jsonPrimitive?.booleanOrNull ?: false
    if (cachedCustom != customMode) return emptyList()
    if (customMode) {
      if ((root["customKeyHash"]?.jsonPrimitive?.intOrNull ?: 0) != customKey.hashCode()) return emptyList()
    } else {
      if (!root["country"]?.jsonPrimitive?.contentOrNull.equals(country.code, ignoreCase = true)) return emptyList()
      if (!root["regime"]?.jsonPrimitive?.contentOrNull.equals(regime.shortCode, ignoreCase = true)) return emptyList()
    }
    val updatedAt = root["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L
    val maxAgeMs = FlexVlessRefreshConfig.intervalMs
    if (updatedAt <= 0L || (System.currentTimeMillis() - updatedAt) > maxAgeMs) return emptyList()

    val arr = root["outbounds"]?.jsonArray ?: return emptyList()
    arr.mapNotNull { it as? JsonObject }
  }.getOrDefault(emptyList())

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
    cachedCountState.value = readCachedPoolCount()
    runCatching {
      val obj = buildJsonObject {
        put("serverLimit", serverLimitState.value)
        put("customMode", customModeState.value)
        put("customKey", customKeyState.value)
        put("autoRouteSimplex", autoRouteSimplexState.value)
        put("countryCode", countryState.value.code)
        put("wasEnabled", wasEnabled)
      }
      prefsFile().writeText(json.encodeToString(JsonObject.serializer(), obj))
    }
  }

  private fun updateUiState(
    running: Boolean? = null,
    connecting: Boolean? = null,
    updating: Boolean? = null,
    cachedCount: Int? = null,
    detail: String? = null,
    regime: DesktopBlockingRegime? = null,
    clearRegime: Boolean = false
  ) {
    withApi {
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
    }
  }

  fun toggle() {
    if (isRunning || isConnectingState.value) {
      stop(clearAutoStart = true)
    } else {
      start()
    }
  }

  fun restart() {
    sessionGen.incrementAndGet()
    stopInternal(disableProxy = false, updateUi = true)
    updateUiState(connecting = true, detail = "Restarting tunnel...")
    thread(name = "DesktopSingBoxRestarter", isDaemon = true) {
      Thread.sleep(400)
      start()
    }
  }

  fun start() {
    ensureLoaded()
    if (isRunning) return
    val myGen = sessionGen.incrementAndGet()
    updateUiState(connecting = true, detail = "Checking network censorship mode...", clearRegime = true)

    thread(name = "DesktopSingBoxStarter", isDaemon = true) {
      try {
        val binaryFile = resolveSingBoxBinary()
        if (binaryFile == null || !binaryFile.exists()) {
          if (sessionGen.get() == myGen) {
            stopInternal(disableProxy = true, updateUi = false)
            updateUiState(
              running = false,
              connecting = false,
              detail = "Error: sing-box.exe not found in app resources"
            )
          }
          return@thread
        }

        val searchStartMs = System.currentTimeMillis()
        val deadlineMs = searchStartMs + SEARCH_TIMEOUT_MS
        val customMode = customModeState.value && customKeyState.value.isNotBlank()
        val rawCustomKey = if (customMode) customKeyState.value else ""
        val country = countryState.value
        val savedLimit = serverLimitState.value
        val roundSize = if (savedLimit <= 0) 40 else savedLimit.coerceIn(10, 50)

        // Step 1: Automatically diagnose Blacklist vs Whitelist (SNI / CIDR) for the selected country
        val detectedRegime = if (customMode) {
          DesktopBlockingRegime.BLACKLIST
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
        val cachedPool = loadFreshCachedPool(country, detectedRegime, customMode, rawCustomKey)
        var pool = if (cachedPool.isNotEmpty()) {
          updateUiState(
            cachedCount = readCachedPoolCount(),
            detail = "${country.flag} $modeLabel: using ${cachedPool.size} cached keys..."
          )
          cachedPool
        } else if (customMode) {
          updateUiState(detail = "Parsing custom VLESS / subscription...")
          resolveCustomOutbounds(rawCustomKey).also { fresh ->
            if (fresh.isNotEmpty()) {
              saveCachedPool(country, detectedRegime, true, rawCustomKey, fresh)
              FlexVlessRefreshConfig.markUpdated()
              updateUiState(cachedCount = readCachedPoolCount())
            }
          }
        } else {
          fetchRegimeRegionalPool(
            country = country,
            regime = detectedRegime,
            desiredPoolSize = maxOf(roundSize * 3, 90),
            myGen = myGen
          ).also { fresh ->
            if (fresh.isNotEmpty()) {
              saveCachedPool(country, detectedRegime, false, "", fresh)
              FlexVlessRefreshConfig.markUpdated()
              updateUiState(cachedCount = readCachedPoolCount())
            }
          }
        }

        if (sessionGen.get() != myGen) return@thread

        if (pool.isEmpty()) {
          val cachedConfig = activeConfigFile()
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
              onVerifiedConnected(myGen, modeLabel, customMode, detectedRegime)
              return@thread
            }
          }
          stopInternal(disableProxy = true, updateUi = false)
          val errMsg = if (customMode) "Could not parse VLESS link, JSON, or subscription"
          else "Failed to download ${detectedRegime.displayName} VLESS list for ${country.code}"
          updateUiState(running = false, connecting = false, detail = "Error: $errMsg")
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

              val justSwitchedRegime = !triedAlternateRegime && country != DesktopSingboxCountry.GLOBAL
              val nextRegime = if (justSwitchedRegime) {
                triedAlternateRegime = true
                if (activeRegime == DesktopBlockingRegime.WHITELIST) DesktopBlockingRegime.BLACKLIST else DesktopBlockingRegime.WHITELIST
              } else {
                activeRegime
              }
              activeRegime = nextRegime
              activeLabel = "${country.code} • ${activeRegime.shortCode}"
              val elapsedSec = ((System.currentTimeMillis() - searchStartMs) / 1000L).toInt()

              val altCached = if (justSwitchedRegime) {
                loadFreshCachedPool(country, activeRegime, false, "")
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
                  country = country,
                  regime = activeRegime,
                  desiredPoolSize = maxOf(roundSize * 2, 60),
                  myGen = myGen
                ).also { fresh ->
                  if (fresh.isNotEmpty()) {
                    saveCachedPool(country, activeRegime, false, "", fresh)
                    FlexVlessRefreshConfig.markUpdated()
                    updateUiState(cachedCount = readCachedPoolCount())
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

          val configFile = writeSingboxConfig(country, batch, preserveOrder = !customMode)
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
          onVerifiedConnected(myGen, activeLabel, customMode, activeRegime)
        } else {
          stopInternal(disableProxy = true, updateUi = false)
          val logNote = if (lastLog.isNotBlank()) " | $lastLog" else ""
          updateUiState(
            running = false,
            connecting = false,
            detail = "Error: No working server in 60s ($activeLabel: $lastError)$logNote"
          )
        }
      } catch (e: Exception) {
        if (sessionGen.get() == myGen) {
          stopInternal(disableProxy = true, updateUi = false)
          updateUiState(running = false, connecting = false, detail = "Failure: ${e.message}")
        }
      }
    }
  }

  private fun detectBlockingRegime(country: DesktopSingboxCountry, myGen: Int): DesktopBlockingRegime {
    val diag = BlockingRegimeDetector.diagnose(
      countryCode = country.code,
      isCancelled = { sessionGen.get() != myGen }
    )
    withApi { lastDiagnosisState.value = diag }
    return if (diag.type.isWhitelist) DesktopBlockingRegime.WHITELIST else DesktopBlockingRegime.BLACKLIST
  }

  private fun onVerifiedConnected(
    myGen: Int,
    modeLabel: String,
    customMode: Boolean,
    regime: DesktopBlockingRegime
  ) {
    isRunning = true
    wasEnabled = true
    savePrefs()
    if (autoRouteSimplexState.value) {
      applySimplexSocksProxy(enable = true)
    }
    updateUiState(
      running = true,
      connecting = false,
      regime = if (customMode) null else regime,
      detail = "Verified ($modeLabel) • SOCKS5 127.0.0.1:$LOCAL_PORT"
    )
    startTunnelWatchdog(myGen)

    thread(name = "DesktopSingBoxPostConnect", isDaemon = true) {
      runCatching { Thread.sleep(350L) }
      if (isRunning && sessionGen.get() == myGen && AirMailManager.currentAccount() != null) {
        AirMailManager.triggerBackgroundSyncAsync(forceOutbox = false)
      }
    }
  }

  /**
   * Monitors tunnel liveness every 2 minutes while VPN is ON.
   * Scheduled 3h/6h/12h VLESS subscription auto-updates run only when VPN is OFF.
   */
  private fun startTunnelWatchdog(myGen: Int) {
    thread(name = "DesktopSingBoxWatchdog", isDaemon = true) {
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
            if (consecutiveHealthFailures >= 2 || !procAlive) {
              restart()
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
    thread(name = "DesktopSingBoxLogReader", isDaemon = true) {
      runCatching {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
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
      }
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
    runCatching {
      process?.destroy()
      process?.destroyForcibly()
      process = null
    }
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
      wasEnabled = false
      savePrefs()
    }
    sessionGen.incrementAndGet()
    stopInternal(disableProxy = true, updateUi = true)
  }

  private fun stopInternal(disableProxy: Boolean, updateUi: Boolean) {
    destroyActiveProcess()
    isRunning = false
    if (disableProxy && autoRouteSimplexState.value) {
      applySimplexSocksProxy(enable = false)
    }
    if (updateUi) {
      updateUiState(running = false, connecting = false, detail = "Disconnected", clearRegime = true)
    }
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

  private fun writeSingboxConfig(
    country: DesktopSingboxCountry,
    batchOutbounds: List<JsonObject>,
    preserveOrder: Boolean
  ): File {
    val configFile = activeConfigFile()
    val cleanOutbounds = mutableListOf<JsonObject>()
    val targetTag = registerOutbounds(cleanOutbounds, batchOutbounds, preserveOrder = preserveOrder)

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
            put("address", country.directDnsAddress)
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

  private fun sourcesForCountryAndRegime(
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime
  ): List<RegionalSource> {
    val base = when (country) {
      DesktopSingboxCountry.RU -> if (regime == DesktopBlockingRegime.WHITELIST) RU_WHITELIST_SOURCES else RU_BLACKLIST_SOURCES
      DesktopSingboxCountry.IR -> if (regime == DesktopBlockingRegime.WHITELIST) IR_WHITELIST_SOURCES else IR_BLACKLIST_SOURCES
      DesktopSingboxCountry.CN -> if (regime == DesktopBlockingRegime.WHITELIST) CN_WHITELIST_SOURCES else CN_BLACKLIST_SOURCES
      DesktopSingboxCountry.TR -> if (regime == DesktopBlockingRegime.WHITELIST) TR_WHITELIST_SOURCES else TR_BLACKLIST_SOURCES
      DesktopSingboxCountry.BY -> if (regime == DesktopBlockingRegime.WHITELIST) BY_WHITELIST_SOURCES else BY_BLACKLIST_SOURCES
      DesktopSingboxCountry.TM -> if (regime == DesktopBlockingRegime.WHITELIST) TM_WHITELIST_SOURCES else TM_BLACKLIST_SOURCES
      DesktopSingboxCountry.GLOBAL -> GLOBAL_SOURCES
    }
    if (regime == DesktopBlockingRegime.WHITELIST && lastDiagnosisState.value?.type == BlockingType.WHITELIST_SNI) {
      return base.sortedByDescending { src ->
        val isSniFocused = src.path.contains("SNI", ignoreCase = true) || src.repo == "wl"
        src.priorityBonus + if (isSniFocused) 25 else 0
      }
    }
    return base
  }

  private fun fetchRegimeRegionalPool(
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime,
    desiredPoolSize: Int,
    myGen: Int,
    silent: Boolean = false
  ): List<JsonObject> {
    val sources = sourcesForCountryAndRegime(country, regime)
    if (!silent) {
      updateUiState(detail = "${country.flag} ${country.code} [${regime.displayName}]: fetching VLESS...")
    }

    val fetchPool = Executors.newFixedThreadPool(minOf(7, sources.size + 1))
    val rawCandidates = mutableListOf<ScoredVlessCandidate>()
    var rawFallbacks: List<JsonObject> = emptyList()

    try {
      val fallbackFuture = if (regime == DesktopBlockingRegime.BLACKLIST) {
        fetchPool.submit(Callable { downloadVerifiedFallbackOutbounds() })
      } else null

      val tasks = sources.map { src ->
        Callable {
          if (sessionGen.get() != myGen) return@Callable emptyList<ScoredVlessCandidate>()
          val body = downloadSourceWithMirrors(src, country.preferCdnFirst, regime)
          if (body.isNullOrBlank()) emptyList() else extractAndScoreVless(body, country, regime, src)
        }
      }
      val futures = fetchPool.invokeAll(tasks, 22, TimeUnit.SECONDS)
      for (f in futures) {
        if (f.isDone && !f.isCancelled) {
          runCatching { rawCandidates.addAll(f.get()) }
        }
      }
      if (fallbackFuture != null) {
        runCatching { rawFallbacks = fallbackFuture.get(5, TimeUnit.SECONDS) }
      }
    } catch (_: Exception) {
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

      val probeCap = if (regime == DesktopBlockingRegime.WHITELIST) {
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
      if (toProbe.size < probeCap) {
        for (cand in sortedCandidates) {
          if (toProbe.size >= probeCap) break
          if (cand.dedupKey in addedKeys) continue
          toProbe.add(cand)
          addedKeys.add(cand.dedupKey)
        }
      }

      if (!silent) {
        updateUiState(detail = "${country.flag} ${country.code} [${regime.shortCode}]: probing (${toProbe.size})...")
      }

      val probePool = Executors.newFixedThreadPool(32)
      val alive = mutableListOf<ScoredVlessCandidate>()
      val timeoutMs = if (regime == DesktopBlockingRegime.WHITELIST) {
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
            val rtt = if (regime == DesktopBlockingRegime.WHITELIST || cand.parts.security == "reality") {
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
            runCatching { f.get()?.let { alive.add(it) } }
          }
        }
      } catch (_: Exception) {
      } finally {
        probePool.shutdownNow()
      }

      val rankedAlive = alive.sortedByDescending { it.score * 3 - it.latencyMs / 3 }
      val maxPerSourceFinal = maxOf(8, (desiredPoolSize / sources.size.coerceAtLeast(1)) + 6)
      val finalSourceCount = HashMap<String, Int>()
      val selected = ArrayList<JsonObject>(desiredPoolSize)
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

    if (regime == DesktopBlockingRegime.WHITELIST && aliveRegional.isNotEmpty()) {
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

    val result = ArrayList<JsonObject>(desiredPoolSize)
    var rIdx = 0
    var fIdx = 0
    while (result.size < desiredPoolSize && (rIdx < aliveRegional.size || fIdx < aliveFallbacks.size)) {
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
    timeoutMs: Int,
    myGen: Int
  ): List<JsonObject> {
    val pool = Executors.newFixedThreadPool(16)
    val alive = mutableListOf<Pair<Int, JsonObject>>()
    try {
      val tasks = candidates.map { ob ->
        Callable {
          if (sessionGen.get() != myGen) return@Callable null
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

  private fun downloadSourceWithMirrors(
    source: RegionalSource,
    preferCdnFirst: Boolean,
    regime: DesktopBlockingRegime
  ): String? {
    for (url in source.mirrorUrls(preferCdnFirst, regime)) {
      val text = runCatching { downloadUrl(url, connectTimeoutMs = 4500, readTimeoutMs = 6000) }.getOrNull()
      if (!text.isNullOrBlank() && (text.contains("vless://", ignoreCase = true) || !text.trimStart().startsWith("<"))) {
        return text
      }
    }
    return null
  }

  private fun extractAndScoreVless(
    rawBody: String,
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime,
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
    country: DesktopSingboxCountry,
    regime: DesktopBlockingRegime,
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
      DesktopSingboxCountry.RU, DesktopSingboxCountry.BY -> {
        if (regime == DesktopBlockingRegime.WHITELIST) {
          if (parsed.security == "reality") score += 45
          if (parsed.safeFlow != null) score += 22
          if (RU_WL_SNI_HINTS.any { sniLow.contains(it) }) score += 32
          if (parsed.transport == "tcp" || isGrpc) score += 14
        } else {
          if (parsed.security == "reality") score += 35
          if (parsed.safeFlow != null) score += 20
          if (parsed.transport == "tcp" || isGrpc) score += 10
          if (EU_REMARK_HINTS.any { remarkUp.contains(it) }) score += 18
          if (country == DesktopSingboxCountry.RU && (remarkUp.contains("🇷🇺") || remarkUp.contains("RUSSIA"))) {
            score -= 18
          }
        }
      }

      DesktopSingboxCountry.IR -> {
        if (regime == DesktopBlockingRegime.WHITELIST) {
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

      DesktopSingboxCountry.CN -> {
        if (regime == DesktopBlockingRegime.WHITELIST) {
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

      DesktopSingboxCountry.TR -> {
        if (regime == DesktopBlockingRegime.WHITELIST) {
          if (parsed.security == "reality" && parsed.port == 443) score += 42
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port == 443) score += 24
          if (TR_NEAR_REMARK_HINTS.any { remarkUp.contains(it) }) score += 16
        } else {
          if (parsed.security == "reality") score += 30
          if (parsed.safeFlow != null) score += 16
          if (TR_NEAR_REMARK_HINTS.any { remarkUp.contains(it) }) score += 14
        }
      }

      DesktopSingboxCountry.TM -> {
        if (regime == DesktopBlockingRegime.WHITELIST) {
          if (parsed.security == "reality" && parsed.port == 443) score += 46
          if ((isWs || isGrpc) && parsed.security == "tls" && parsed.port in CDN_TLS_PORTS) score += 30
          if (isCdnFronted) score += 20
          if (RU_WL_SNI_HINTS.any { sniLow.contains(it) } || CN_CLEAN_SNI_HINTS.any { sniLow.contains(it) }) score += 18
        } else {
          if (parsed.security == "reality" && parsed.port == 443) score += 38
          if ((isWs || isGrpc) && parsed.port in CDN_TLS_PORTS) score += 22
        }
      }

      DesktopSingboxCountry.GLOBAL -> {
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
    val selected = if (preserveOrder) rawOutbounds else rawOutbounds.shuffled()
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
        useCaches = false
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "v2rayNG/1.8.5")
        setRequestProperty("Cache-Control", "no-cache")
        setRequestProperty("Pragma", "no-cache")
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
  val isUpdating = DesktopSingBoxService.isUpdatingState.value
  val cachedCount = DesktopSingBoxService.cachedCountState.value
  val statusDetail = DesktopSingBoxService.statusDetailState.value
  val detectedRegime = DesktopSingBoxService.detectedRegimeState.value
  val lastDiagnosis = DesktopSingBoxService.lastDiagnosisState.value
  val lastUpdatedMs = FlexVlessRefreshConfig.lastUpdatedMsState.value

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
                  isUpdating -> statusDetail.ifBlank { "Updating VLESS keys..." }
                  isRunning -> statusDetail.ifBlank { "Connected • SOCKS5 :20808" }
                  else -> statusDetail.ifBlank {
                    if (cachedCount > 0) "Disconnected • $cachedCount cached (${FlexVlessRefreshConfig.formatLastUpdated(lastUpdatedMs)})"
                    else "Disconnected"
                  }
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
                .clickable(enabled = !isConnecting && !isUpdating) {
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

        // Regional VLESS parser country selector + auto-detected blocking mode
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
              val regimeSuffix = lastDiagnosis?.let { " • ${it.type.displayName} (${it.confidencePercent}%)" }
                ?: detectedRegime?.let { " • ${it.displayName}" }.orEmpty()
              Text(
                text = "${selectedCountry.flag} ${selectedCountry.displayName}$regimeSuffix",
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
                    .clickable(enabled = !isConnecting && !isUpdating) {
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
                  .clickable(enabled = !isConnecting && !isUpdating) {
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
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          // Manual VLESS subscription update button
          OutlinedButton(
            onClick = {
              DesktopSingBoxService.savePrefs(
                serverLimit = serverLimit,
                customMode = customMode,
                customKey = customKey,
                autoRouteSimplex = autoRoute,
                country = selectedCountry
              )
              DesktopSingBoxService.updateKeysManually()
            },
            enabled = !isConnecting && !isUpdating,
            shape = RoundedCornerShape(14.dp)
          ) {
            if (isUpdating) {
              CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp
              )
              Spacer(Modifier.width(6.dp))
              Text("Updating...")
            } else {
              Text("Update")
            }
          }

          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                enabled = !isUpdating,
                shape = RoundedCornerShape(14.dp)
              ) {
                Text("Restart")
              }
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
              enabled = !isUpdating,
              shape = RoundedCornerShape(14.dp),
              colors = ButtonDefaults.buttonColors(
                backgroundColor = if (isRunning || isConnecting) MaterialTheme.colors.error else MaterialTheme.colors.primary,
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
                Text("Cancel")
              } else {
                Text(if (isRunning) "Disconnect" else "Connect")
              }
            }
          }
        }
      }
    }
  }
}
