package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Properties
import java.util.TimeZone
import kotlin.system.exitProcess

actual object AppUpdater {
  private const val REPO_OWNER = "Light-2-Play"
  private const val REPO_NAME = "SimpleX-FLEX"
  private const val LATEST_RELEASE_URL =
    "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
  private const val RELEASES_LIST_URL =
    "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=20"

  private const val KEY_CHANNEL = "update_channel"
  private const val KEY_NOTIFY_ENABLED = "notify_updates_enabled"
  private const val KEY_INSTALLED_ASSET_ID = "installed_asset_id"
  private const val KEY_PENDING_ASSET_ID = "pending_asset_id"
  private const val KEY_PENDING_BASE_MTIME = "pending_base_exe_mtime"
  private const val KEY_LAST_CHECK_MS = "last_bg_check_ms"

  private const val CACHE_TTL_MS = 60L * 60L * 1000L // 1 час
  private const val STARTUP_CHECK_THROTTLE_MS = 60L * 60L * 1000L

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val jsonParser = Json { ignoreUnknownKeys = true }

  private val _state = mutableStateOf<AppUpdateState>(AppUpdateState.Idle)
  actual val state: State<AppUpdateState> = _state

  private val _channel = mutableStateOf(UpdateChannel.STABLE)
  actual val channel: State<UpdateChannel> = _channel

  private val _notifyUpdatesEnabled = mutableStateOf(true)
  actual val notifyUpdatesEnabled: State<Boolean> = _notifyUpdatesEnabled

  private var activeJob: Job? = null
  private var lastDownloadedFile: File? = null
  private var prefsLoaded = false
  private var startupCheckStarted = false

  private fun isWindows(): Boolean =
    System.getProperty("os.name", "").lowercase().contains("win")

  private fun configDir(): File {
    val base = if (isWindows()) {
      val appData = System.getenv("APPDATA") ?: System.getProperty("user.home")
      File(appData, "SimpleX")
    } else {
      File(System.getProperty("user.home"), ".simplex")
    }
    if (!base.exists()) base.mkdirs()
    return base
  }

  private fun prefsFile(): File = File(configDir(), "flex_updater.properties")

  private fun updatesCacheDir(): File {
    val dir = File(System.getProperty("java.io.tmpdir"), "simplex_flex_updates")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun loadProps(): Properties {
    val props = Properties()
    val f = prefsFile()
    if (f.exists()) {
      runCatching { f.inputStream().use { props.load(it) } }
    }
    return props
  }

  private fun saveProps(props: Properties) {
    runCatching {
      prefsFile().outputStream().use { props.store(it, "SimpleX FLEX Desktop Updater") }
    }
  }

  private fun loadPrefsIfNeeded() {
    if (prefsLoaded) return
    val props = loadProps()
    _channel.value = UpdateChannel.fromId(props.getProperty(KEY_CHANNEL, UpdateChannel.STABLE.id))
    _notifyUpdatesEnabled.value = props.getProperty(KEY_NOTIFY_ENABLED, "true") != "false"
    prefsLoaded = true
  }

  private fun detectInstallDir(): File? = runCatching {
    val resDirProp = System.getProperty("compose.application.resources.dir") ?: return null
    val resDir = File(resDirProp)
    val installDir = resDir.parentFile?.parentFile ?: return null
    if (File(installDir, "SimpleX-FLEX.exe").exists()) installDir else null
  }.getOrNull()

  private fun currentExeMtime(): Long {
    val exe = detectInstallDir()?.let { File(it, "SimpleX-FLEX.exe") }
    return if (exe != null && exe.exists()) exe.lastModified() else 0L
  }

  private fun isDirWritable(dir: File?): Boolean {
    if (dir == null || !dir.exists() || !dir.isDirectory) return false
    return runCatching {
      val probe = File(dir, ".flex_write_test_${System.currentTimeMillis()}")
      probe.writeText("ok")
      probe.delete()
      true
    }.getOrDefault(false)
  }

  fun initBackgroundChecks() {
    if (startupCheckStarted || !isWindows()) return
    startupCheckStarted = true
    loadPrefsIfNeeded()
    if (!_notifyUpdatesEnabled.value) return
    val props = loadProps()
    val lastCheck = props.getProperty(KEY_LAST_CHECK_MS)?.toLongOrNull() ?: 0L
    if (System.currentTimeMillis() - lastCheck < STARTUP_CHECK_THROTTLE_MS) return
    scope.launch {
      runCatching {
        val result = fetchLatestDesktopUpdate(_channel.value) ?: return@runCatching
        props.setProperty(KEY_LAST_CHECK_MS, System.currentTimeMillis().toString())
        saveProps(props)
        if (result.second) {
          withContext(Dispatchers.Main) {
            if (_state.value !is AppUpdateState.Downloading && _state.value !is AppUpdateState.ReadyToInstall) {
              _state.value = AppUpdateState.Available(result.first)
            }
          }
        }
      }
    }
  }

  actual fun onSettingsOpened() {
    loadPrefsIfNeeded()
    scope.launch { cleanupExpiredCache() }
  }

  actual fun setChannel(newChannel: UpdateChannel) {
    if (_channel.value == newChannel) return
    if (_state.value is AppUpdateState.Downloading) return

    _channel.value = newChannel
    prefsLoaded = true
    val props = loadProps()
    props.setProperty(KEY_CHANNEL, newChannel.id)
    saveProps(props)

    activeJob?.cancel()
    activeJob = null
    _state.value = AppUpdateState.Idle
  }

  actual fun setNotifyUpdatesEnabled(enabled: Boolean) {
    _notifyUpdatesEnabled.value = enabled
    prefsLoaded = true
    val props = loadProps()
    props.setProperty(KEY_NOTIFY_ENABLED, enabled.toString())
    saveProps(props)
  }

  actual fun checkForUpdates() {
    if (_state.value is AppUpdateState.Checking || _state.value is AppUpdateState.Downloading) return
    loadPrefsIfNeeded()
    val targetChannel = _channel.value
    activeJob?.cancel()
    activeJob = scope.launch {
      cleanupExpiredCache()
      setState(AppUpdateState.Checking)
      try {
        val result = fetchLatestDesktopUpdate(targetChannel)
        val props = loadProps()
        props.setProperty(KEY_LAST_CHECK_MS, System.currentTimeMillis().toString())
        saveProps(props)

        if (result == null) {
          val emptyMsg = if (targetChannel == UpdateChannel.BETA) {
            "No Pre-release with Windows build (.zip/.msi) found"
          } else {
            "No Latest release with Windows build (.zip/.msi) found"
          }
          setState(AppUpdateState.Error(emptyMsg))
        } else if (result.second) {
          setState(AppUpdateState.Available(result.first))
        } else {
          setState(AppUpdateState.UpToDate(result.first.tagName, targetChannel))
        }
      } catch (_: CancellationException) {
        setState(AppUpdateState.Idle)
      } catch (e: Exception) {
        setState(AppUpdateState.Error(e.message ?: "Failed to check updates"))
      }
    }
  }

  actual fun downloadAndInstall(info: AppUpdateInfo) {
    if (_state.value is AppUpdateState.Downloading) return
    activeJob?.cancel()
    activeJob = scope.launch {
      setState(AppUpdateState.Downloading(info, 0))
      try {
        val dir = updatesCacheDir()
        dir.listFiles()?.forEach { it.delete() }

        val tempFile = File(dir, "${info.assetName}.tmp")
        val targetFile = File(dir, info.assetName)

        var lastPercent = -1
        downloadWithRedirects(info.downloadUrl, tempFile, info.sizeBytes) { percent ->
          if (percent != lastPercent) {
            lastPercent = percent
            scope.launch(Dispatchers.Main) {
              if (_state.value is AppUpdateState.Downloading) {
                _state.value = AppUpdateState.Downloading(info, percent)
              }
            }
          }
        }

        if (!tempFile.renameTo(targetFile)) {
          tempFile.copyTo(targetFile, overwrite = true)
          tempFile.delete()
        }
        targetFile.setLastModified(System.currentTimeMillis())
        lastDownloadedFile = targetFile

        val props = loadProps()
        props.setProperty(KEY_PENDING_ASSET_ID, info.assetId.toString())
        props.setProperty(KEY_PENDING_BASE_MTIME, currentExeMtime().toString())
        saveProps(props)

        setState(AppUpdateState.ReadyToInstall(info))
        launchWindowsUpdate(targetFile)
      } catch (_: CancellationException) {
        setState(AppUpdateState.Available(info))
      } catch (e: Exception) {
        setState(AppUpdateState.Error(e.message ?: "Download failed"))
      }
    }
  }

  actual fun installDownloaded() {
    val file = lastDownloadedFile
    if (file == null || !file.exists()) {
      lastDownloadedFile = null
      _state.value = AppUpdateState.Idle
      checkForUpdates()
      return
    }
    scope.launch {
      try {
        launchWindowsUpdate(file)
      } catch (e: Exception) {
        setState(AppUpdateState.Error(e.message ?: "Failed to launch installer"))
      }
    }
  }

  actual fun cancelDownload() {
    activeJob?.cancel()
    activeJob = null
    val current = _state.value
    if (current is AppUpdateState.Downloading) {
      _state.value = AppUpdateState.Available(current.info)
    } else {
      _state.value = AppUpdateState.Idle
    }
  }

  private fun launchWindowsUpdate(packageFile: File) {
    if (!isWindows()) {
      runCatching { java.awt.Desktop.getDesktop().open(packageFile.parentFile) }
      return
    }

    val nameLower = packageFile.name.lowercase()
    when {
      nameLower.endsWith(".msi") -> {
        ProcessBuilder("msiexec.exe", "/i", packageFile.absolutePath).start()
        exitProcess(0)
      }
      nameLower.endsWith(".exe") -> {
        ProcessBuilder(packageFile.absolutePath).start()
        exitProcess(0)
      }
      nameLower.endsWith(".zip") -> {
        val installDir = detectInstallDir()
        if (installDir != null && isDirWritable(installDir)) {
          launchPortableZipUpdater(packageFile, installDir)
          exitProcess(0)
        } else {
          // Если запуск в dev-режиме или папка без прав записи — открываем архив в Проводнике
          ProcessBuilder("explorer.exe", "/select,${packageFile.absolutePath}").start()
        }
      }
      else -> {
        ProcessBuilder("explorer.exe", "/select,${packageFile.absolutePath}").start()
      }
    }
  }

  private fun launchPortableZipUpdater(zipFile: File, installDir: File) {
    val pid = ProcessHandle.current().pid()
    val scriptFile = File(updatesCacheDir(), "apply_flex_update_${System.currentTimeMillis()}.ps1")
    val extractDir = File(updatesCacheDir(), "extract_${System.currentTimeMillis()}")

    fun psQuote(s: String): String = "'" + s.replace("'", "''") + "'"

    val script = """
      ${'$'}ErrorActionPreference = 'Stop'
      ${'$'}targetPid = $pid
      ${'$'}zipPath = ${psQuote(zipFile.absolutePath)}
      ${'$'}extractDir = ${psQuote(extractDir.absolutePath)}
      ${'$'}targetDir = ${psQuote(installDir.absolutePath)}
      ${'$'}scriptPath = ${psQuote(scriptFile.absolutePath)}

      for (${'$'}i = 0; ${'$'}i -lt 40; ${'$'}i++) {
        if (-not (Get-Process -Id ${'$'}targetPid -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 300
      }

      New-Item -ItemType Directory -Force -Path ${'$'}extractDir | Out-Null
      Expand-Archive -LiteralPath ${'$'}zipPath -DestinationPath ${'$'}extractDir -Force

      ${'$'}exe = Get-ChildItem -LiteralPath ${'$'}extractDir -Filter 'SimpleX-FLEX.exe' -Recurse | Select-Object -First 1
      if (-not ${'$'}exe) { throw 'SimpleX-FLEX.exe not found inside update archive' }
      ${'$'}srcRoot = ${'$'}exe.DirectoryName

      Get-ChildItem -LiteralPath ${'$'}srcRoot | ForEach-Object {
        Copy-Item -LiteralPath ${'$'}_.FullName -Destination ${'$'}targetDir -Recurse -Force
      }

      Start-Process -FilePath (Join-Path ${'$'}targetDir 'SimpleX-FLEX.exe') -WorkingDirectory ${'$'}targetDir

      Remove-Item -LiteralPath ${'$'}extractDir -Recurse -Force -ErrorAction SilentlyContinue
      Remove-Item -LiteralPath ${'$'}zipPath -Force -ErrorAction SilentlyContinue
      Remove-Item -LiteralPath ${'$'}scriptPath -Force -ErrorAction SilentlyContinue
    """.trimIndent()

    // UTF-8 BOM нужен для Windows PowerShell 5.1, чтобы пути с кириллицей читались без искажений
    FileOutputStream(scriptFile).use { out ->
      out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
      out.write(script.toByteArray(Charsets.UTF_8))
    }

    ProcessBuilder(
      "powershell.exe",
      "-NoProfile",
      "-ExecutionPolicy", "Bypass",
      "-WindowStyle", "Hidden",
      "-File", scriptFile.absolutePath
    ).start()
  }

  private fun fetchLatestDesktopUpdate(targetChannel: UpdateChannel): Pair<AppUpdateInfo, Boolean>? {
    val releaseObj = fetchReleaseJsonWithWindowsAsset(targetChannel) ?: return null
    val tagName = releaseObj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val releaseNotes = releaseObj["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val assets = releaseObj["assets"]?.jsonArray ?: return null

    val winAssets = assets.mapNotNull { it.jsonObjectOrNull() }.filter { isWindowsAsset(it) }
    if (winAssets.isEmpty()) return null

    val preferPortableZip = isDirWritable(detectInstallDir())
    val chosenAsset = selectBestWindowsAsset(winAssets, preferPortableZip) ?: return null

    val assetId = chosenAsset["id"]?.jsonPrimitive?.longOrNull ?: -1L
    val assetName = chosenAsset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val downloadUrl = chosenAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val sizeBytes = chosenAsset["size"]?.jsonPrimitive?.longOrNull ?: -1L
    val updatedAtMs = parseIsoUtcMillis(chosenAsset["updated_at"]?.jsonPrimitive?.contentOrNull.orEmpty())

    val installedVersion = appVersionInfo.first.removePrefix("v").trim()
    val cleanTag = tagName.removePrefix("v").trim()
    val installedAtMs = currentExeMtime()

    val props = loadProps()
    val pendingAssetId = props.getProperty(KEY_PENDING_ASSET_ID)?.toLongOrNull() ?: -1L
    val pendingBaseTime = props.getProperty(KEY_PENDING_BASE_MTIME)?.toLongOrNull() ?: 0L
    var installedAssetId = props.getProperty(KEY_INSTALLED_ASSET_ID)?.toLongOrNull() ?: -1L

    if (pendingAssetId != -1L && installedAtMs > pendingBaseTime) {
      installedAssetId = pendingAssetId
      props.setProperty(KEY_INSTALLED_ASSET_ID, pendingAssetId.toString())
      props.remove(KEY_PENDING_ASSET_ID)
      props.remove(KEY_PENDING_BASE_MTIME)
      saveProps(props)
    }

    val alreadyInstalledThisAsset = installedAssetId != -1L && assetId == installedAssetId
    val isNewerSemverTag = isVersionNewer(cleanTag, installedVersion)
    val isNewlyUploaded = installedAtMs > 0L && updatedAtMs > (installedAtMs + 60_000L)
    val isDifferentBetaTag = targetChannel == UpdateChannel.BETA &&
      cleanTag.isNotEmpty() &&
      !cleanTag.equals(installedVersion, ignoreCase = true)

    val isUpdateAvailable = !alreadyInstalledThisAsset &&
      (isNewerSemverTag || isNewlyUploaded || isDifferentBetaTag)

    val info = AppUpdateInfo(
      tagName = tagName.ifEmpty { targetChannel.label },
      assetId = assetId,
      assetName = assetName,
      downloadUrl = downloadUrl,
      sizeText = formatSize(sizeBytes),
      sizeBytes = sizeBytes,
      releaseNotes = releaseNotes,
      channel = targetChannel
    )
    return info to isUpdateAvailable
  }

  private fun isWindowsAsset(asset: JsonObject): Boolean {
    val name = asset["name"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return false
    if (name.endsWith(".apk") || name.endsWith(".dmg") || name.endsWith(".deb") || name.endsWith(".sha256")) {
      return false
    }
    return name.endsWith(".msi") ||
      (name.endsWith(".zip") && (name.contains("win") || name.contains("portable"))) ||
      (name.endsWith(".exe") && (name.contains("win") || name.contains("setup") || name.contains("simplex")))
  }

  private fun selectBestWindowsAsset(assets: List<JsonObject>, preferPortableZip: Boolean): JsonObject? {
    fun pick(ext: String): JsonObject? =
      assets.filter { it["name"]?.jsonPrimitive?.contentOrNull?.lowercase()?.endsWith(ext) == true }
        .maxByOrNull { parseIsoUtcMillis(it["updated_at"]?.jsonPrimitive?.contentOrNull.orEmpty()) }

    return if (preferPortableZip) {
      pick(".zip") ?: pick(".msi") ?: pick(".exe")
    } else {
      pick(".msi") ?: pick(".exe") ?: pick(".zip")
    }
  }

  private fun fetchReleaseJsonWithWindowsAsset(targetChannel: UpdateChannel): JsonObject? {
    if (targetChannel == UpdateChannel.STABLE) {
      val latest = httpGetString(LATEST_RELEASE_URL)
      if (latest.first == 403) error("GitHub API rate limit (HTTP 403). Try again later.")
      if (latest.first in 200..299 && latest.second != null) {
        val obj = jsonParser.parseToJsonElement(latest.second!!).jsonObject
        val assets = obj["assets"]?.jsonArray.orEmpty().mapNotNull { it.jsonObjectOrNull() }
        if (assets.any { isWindowsAsset(it) }) return obj
      }
    }

    val list = httpGetString(RELEASES_LIST_URL)
    if (list.first == 403) error("GitHub API rate limit (HTTP 403). Try again later.")
    if (list.first !in 200..299 || list.second == null) {
      error("GitHub API error: HTTP ${list.first}")
    }
    val arr = jsonParser.parseToJsonElement(list.second!!).jsonArray
    for (el in arr) {
      val item = el.jsonObjectOrNull() ?: continue
      val isDraft = item["draft"]?.jsonPrimitive?.booleanOrNull == true
      val isPrerelease = item["prerelease"]?.jsonPrimitive?.booleanOrNull == true
      if (isDraft) continue
      if (targetChannel == UpdateChannel.BETA && !isPrerelease) continue
      if (targetChannel == UpdateChannel.STABLE && isPrerelease) continue
      val assets = item["assets"]?.jsonArray.orEmpty().mapNotNull { it.jsonObjectOrNull() }
      if (assets.any { isWindowsAsset(it) }) return item
    }
    return null
  }

  private fun JsonElement.jsonObjectOrNull(): JsonObject? = this as? JsonObject

  private fun httpGetString(urlStr: String): Pair<Int, String?> {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      connectTimeout = 15_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("User-Agent", "SimpleX-FLEX-Desktop-Updater")
    }
    return try {
      val code = conn.responseCode
      val body = if (code in 200..299) {
        conn.inputStream.bufferedReader().use { it.readText() }
      } else null
      code to body
    } finally {
      conn.disconnect()
    }
  }

  private fun downloadWithRedirects(
    initialUrl: String,
    dest: File,
    fallbackTotalBytes: Long,
    onProgress: (Int) -> Unit
  ) {
    var currentUrl = URL(initialUrl)
    var conn: HttpURLConnection
    var redirects = 0

    while (true) {
      conn = (currentUrl.openConnection() as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 60_000
        instanceFollowRedirects = false
        setRequestProperty("Accept-Encoding", "identity")
        setRequestProperty("User-Agent", "SimpleX-FLEX-Desktop-Updater")
      }
      val status = conn.responseCode
      if (status in 300..399) {
        val location = conn.getHeaderField("Location") ?: error("Redirect without Location")
        currentUrl = URL(currentUrl, location)
        conn.disconnect()
        if (++redirects > 10) error("Too many redirects")
      } else if (status in 200..299) {
        break
      } else {
        conn.disconnect()
        error("Download failed (HTTP $status)")
      }
    }

    try {
      val total = conn.contentLengthLong.takeIf { it > 0L } ?: fallbackTotalBytes
      conn.inputStream.use { input ->
        FileOutputStream(dest).use { output ->
          val buffer = ByteArray(16 * 1024)
          var read: Int
          var downloaded = 0L
          while (input.read(buffer).also { read = it } != -1) {
            output.write(buffer, 0, read)
            downloaded += read
            if (total > 0L) {
              onProgress(((downloaded * 100L) / total).toInt().coerceIn(0, 100))
            }
          }
          output.flush()
        }
      }
    } finally {
      conn.disconnect()
    }
  }

  private suspend fun cleanupExpiredCache() {
    if (_state.value is AppUpdateState.Downloading) return
    val dir = updatesCacheDir()
    val now = System.currentTimeMillis()
    dir.listFiles()?.forEach { f ->
      if (f.name.endsWith(".tmp") || (now - f.lastModified() >= CACHE_TTL_MS)) {
        f.deleteRecursively()
      }
    }
  }

  private suspend fun setState(newState: AppUpdateState) {
    withContext(Dispatchers.Main) {
      _state.value = newState
    }
  }

  private fun parseIsoUtcMillis(iso: String): Long {
    if (iso.isBlank()) return 0L
    return runCatching {
      SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
      }.parse(iso)?.time ?: 0L
    }.getOrDefault(0L)
  }

  private fun isVersionNewer(remote: String, local: String): Boolean {
    val rParts = remote.split(".", "-", "_").mapNotNull { it.toIntOrNull() }
    val lParts = local.split(".", "-", "_").mapNotNull { it.toIntOrNull() }
    if (rParts.isEmpty() || lParts.isEmpty()) return false
    val maxLen = maxOf(rParts.size, lParts.size)
    for (i in 0 until maxLen) {
      val r = rParts.getOrElse(i) { 0 }
      val l = lParts.getOrElse(i) { 0 }
      if (r != l) return r > l
    }
    return false
  }

  private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
  }
}
