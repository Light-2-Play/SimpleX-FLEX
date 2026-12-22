package chat.simplex.common.platform

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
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
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.concurrent.thread

actual fun openPlatformVpnDialog() {
  DesktopSingBoxService.ensureLoaded()
  ModalManager.center.showCustomModal { close ->
    DesktopVpnDialog(close = close)
  }
}

object DesktopSingBoxService {
  private const val LOCAL_PORT = 20808
  const val DEFAULT_SERVER_LIMIT = 25

  private val SUBSCRIPTION_URLS = listOf(
    "https://github.com/Au1rxx/free-vpn-subscriptions/raw/main/output/singbox.json",
    "https://cdn.jsdelivr.net/gh/awesome-vpn/awesome-vpn@master/sing-box.json",
    "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/verified/singbox.json"
  )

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

  private fun prefsDir(): File = File(getAppFilePath("flex_settings_dir")).apply { mkdirs() }
  private fun prefsFile(): File = File(prefsDir(), "singbox_desktop_prefs.json")
  private fun activeConfigFile(): File = File(prefsDir(), "singbox_active.json")

  fun ensureLoaded() {
    if (loaded) return
    loaded = true
    if (!shutdownHookRegistered) {
      shutdownHookRegistered = true
      runCatching {
        Runtime.getRuntime().addShutdownHook(Thread { stopInternal(updateUi = false) })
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
    }
  }

  fun savePrefs(
    serverLimit: Int = serverLimitState.value,
    customMode: Boolean = customModeState.value,
    customKey: String = customKeyState.value,
    autoRouteSimplex: Boolean = autoRouteSimplexState.value
  ) {
    serverLimitState.value = serverLimit
    customModeState.value = customMode
    customKeyState.value = customKey.trim()
    autoRouteSimplexState.value = autoRouteSimplex
    runCatching {
      val obj = buildJsonObject {
        put("serverLimit", serverLimitState.value)
        put("customMode", customModeState.value)
        put("customKey", customKeyState.value)
        put("autoRouteSimplex", autoRouteSimplexState.value)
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
    stopInternal(updateUi = true)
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

        var lastLog = ""
        thread(name = "DesktopSingBoxLogReader", isDaemon = true) {
          runCatching {
            proc.inputStream.bufferedReader().useLines { lines ->
              lines.forEach { line ->
                val clean = line.replace(Regex("\u001B\\[[;\\d]*m"), "").trim()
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
          updateUiState(running = true, detail = "Verifying route...")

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
              val code = conn.responseCode
              if (code in 200..299) {
                verified = true
                break
              } else {
                testError = "HTTP $code"
              }
            } catch (e: Exception) {
              testError = e.message ?: "timeout"
            }
          }

          if (verified) {
            updateUiState(
              running = true,
              connecting = false,
              detail = "Verified • SOCKS5 127.0.0.1:$LOCAL_PORT"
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
          stopInternal(updateUi = false)
          updateUiState(running = false, connecting = false, detail = "Error: $errorDetail")
        }
      } catch (e: Exception) {
        stopInternal(updateUi = false)
        updateUiState(running = false, connecting = false, detail = "Failure: ${e.message}")
      }
    }
  }

  fun stop() {
    stopInternal(updateUi = true)
    if (autoRouteSimplexState.value) {
      applySimplexSocksProxy(enable = false)
    }
  }

  private fun stopInternal(updateUi: Boolean) {
    runCatching {
      process?.destroy()
      process?.destroyForcibly()
      process = null
    }
    isRunning = false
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
    val cleanOutbounds = mutableListOf<JsonObject>()
    val targetTag: String

    if (customModeState.value && customKeyState.value.isNotBlank()) {
      val parsed = resolveCustomOutbounds(customKeyState.value)
      if (parsed.isNotEmpty()) {
        targetTag = registerOutbounds(cleanOutbounds, parsed)
      } else {
        throw IllegalArgumentException("Could not parse VLESS link, JSON, or subscription.")
      }
    } else {
      var rawJson: String? = null
      for (url in SUBSCRIPTION_URLS) {
        try {
          val downloaded = downloadUrl(url)
          if (downloaded.isNotBlank()) {
            rawJson = downloaded
            break
          }
        } catch (_: Exception) {}
      }

      if (rawJson.isNullOrBlank()) {
        if (configFile.exists() && configFile.length() > 50) return configFile
        throw IllegalStateException("Failed to download server list")
      }

      val sourceRoot = json.parseToJsonElement(rawJson).jsonObject
      val sourceOutbounds = sourceRoot["outbounds"]?.jsonArray ?: JsonArray(emptyList())
      val candidates = sourceOutbounds.mapNotNull { el ->
        val ob = el as? JsonObject ?: return@mapNotNull null
        val type = ob["type"]?.jsonPrimitive?.contentOrNull ?: ""
        if (type in setOf("direct", "block", "dns", "urltest", "selector")) null else ob
      }
      targetTag = registerOutbounds(cleanOutbounds, candidates)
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
            put("tag", "cf-doh")
            put("address", "https://1.1.1.1/dns-query")
            put("detour", "direct")
          }
          addJsonObject {
            put("tag", "quad9-doh")
            put("address", "https://9.9.9.9/dns-query")
            put("detour", "direct")
          }
          addJsonObject {
            put("tag", "google-doh")
            put("address", "https://8.8.8.8/dns-query")
            put("detour", "direct")
          }
          addJsonObject {
            put("tag", "bootstrap-cf")
            put("address", "1.1.1.1")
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

  private fun registerOutbounds(
    cleanOutbounds: MutableList<JsonObject>,
    rawOutbounds: List<JsonObject>
  ): String {
    val limit = serverLimitState.value
    val selected = if (limit in 1 until rawOutbounds.size) {
      rawOutbounds.shuffled().take(limit)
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
      cleanOutbounds.add(ob.withTag(uniqueTag))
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
          put("tolerance", 50)
        })
        "auto"
      }
      proxyTags.size == 1 -> proxyTags.first()
      else -> "direct"
    }
  }

  private fun JsonObject.withTag(newTag: String): JsonObject = buildJsonObject {
    for ((k, v) in this@withTag) {
      if (k != "tag") put(k, v)
    }
    put("tag", newTag)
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
            results.add(ob)
          }
        }
      }
      if (results.isNotEmpty()) return results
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

  private fun parseVlessUri(vlessUri: String): JsonObject? {
    return runCatching {
      val clean = vlessUri.trim()
      val hashIdx = clean.indexOf('#')
      val mainPart = if (hashIdx >= 0) clean.substring(0, hashIdx) else clean
      val rawFragment = if (hashIdx >= 0) clean.substring(hashIdx + 1) else null

      val uri = URI(mainPart)
      if (!uri.scheme.equals("vless", ignoreCase = true)) return null

      val uuid = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
      val server = uri.host?.takeIf { it.isNotBlank() } ?: return null
      val port = if (uri.port != -1) uri.port else 443

      val params = mutableMapOf<String, String>()
      uri.rawQuery?.split("&")?.forEach { pair ->
        val eq = pair.indexOf('=')
        if (eq > 0) {
          val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
          val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
          params[k] = v
        }
      }

      val security = (params["security"] ?: "none").lowercase()
      val flow = params["flow"]?.takeIf { it.isNotBlank() }
      val sni = params["sni"] ?: params["serverName"] ?: params["peer"] ?: server
      val pbk = params["pbk"] ?: params["publicKey"].orEmpty()
      val sid = params["sid"] ?: params["shortId"].orEmpty()
      val fp = params["fp"] ?: "chrome"
      val type = (params["type"] ?: params["net"] ?: "tcp").lowercase()
      val path = params["path"] ?: "/"
      val host = params["host"] ?: sni
      val serviceName = params["serviceName"] ?: params["service_name"] ?: ""

      val tag = if (!rawFragment.isNullOrBlank()) {
        runCatching { URLDecoder.decode(rawFragment, "UTF-8") }.getOrDefault(rawFragment)
      } else "custom-proxy"

      buildJsonObject {
        put("type", "vless")
        put("tag", tag)
        put("server", server)
        put("server_port", port)
        put("uuid", uuid)
        if (!flow.isNullOrBlank()) put("flow", flow)

        if (security == "reality") {
          putJsonObject("tls") {
            put("enabled", true)
            put("server_name", sni)
            putJsonObject("utls") {
              put("enabled", true)
              put("fingerprint", fp)
            }
            putJsonObject("reality") {
              put("enabled", true)
              if (pbk.isNotBlank()) put("public_key", pbk)
              if (sid.isNotBlank()) put("short_id", sid)
            }
          }
        } else if (security == "tls") {
          putJsonObject("tls") {
            put("enabled", true)
            put("server_name", sni)
            putJsonObject("utls") {
              put("enabled", true)
              put("fingerprint", fp)
            }
          }
        }

        when (type) {
          "ws", "websocket" -> putJsonObject("transport") {
            put("type", "ws")
            put("path", path)
            if (host.isNotBlank()) {
              putJsonObject("headers") { put("Host", host) }
            }
          }
          "grpc" -> putJsonObject("transport") {
            put("type", "grpc")
            if (serviceName.isNotBlank()) put("service_name", serviceName)
          }
          "http", "h2" -> putJsonObject("transport") {
            put("type", "http")
            put("path", path)
            if (host.isNotBlank()) {
              putJsonArray("host") { add(host) }
            }
          }
        }
      }
    }.getOrNull()
  }

  private fun downloadUrl(urlString: String): String {
    var curUrl = urlString
    for (redirect in 0 until 5) {
      val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000
        readTimeout = 8000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "v2rayNG/1.8.5")
      }
      val code = conn.responseCode
      if (code in listOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, 307, 308)) {
        curUrl = conn.getHeaderField("Location") ?: break
        continue
      }
      if (code in 200..299) {
        return conn.inputStream.bufferedReader().use { it.readText() }
      }
      break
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

        // Режим: Авто-пул / Кастомный ключ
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

        // Лимит серверов для urltest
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
                  autoRouteSimplex = autoRoute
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
                autoRouteSimplex = autoRoute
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
