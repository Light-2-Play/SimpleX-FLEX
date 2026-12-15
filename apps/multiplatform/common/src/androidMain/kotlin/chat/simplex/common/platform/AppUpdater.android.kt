package chat.simplex.common.platform

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

actual object AppUpdater {
  private const val REPO_OWNER = "Light-2-Play"
  private const val REPO_NAME = "SimpleX-FLEX"
  private const val LATEST_RELEASE_URL =
    "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
  private const val RELEASES_LIST_URL =
    "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=1"
  private const val PREFS_NAME = "flex_github_updater"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = mutableStateOf<AppUpdateState>(AppUpdateState.Idle)
  actual val state: State<AppUpdateState> = _state

  private var activeJob: Job? = null
  private var lastDownloadedFile: File? = null

  actual fun checkForUpdates() {
    if (_state.value is AppUpdateState.Checking || _state.value is AppUpdateState.Downloading) return

    activeJob?.cancel()
    activeJob = scope.launch {
      setState(AppUpdateState.Checking)
      try {
        val result = fetchLatestApkUpdate(androidAppContext)
        if (result == null) {
          setState(AppUpdateState.Error("No .apk found in the latest GitHub Release"))
        } else if (result.second) {
          setState(AppUpdateState.Available(result.first))
        } else {
          setState(AppUpdateState.UpToDate(result.first.tagName))
        }
      } catch (e: CancellationException) {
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
        val context = androidAppContext
        val updatesDir = File(context.cacheDir, "flex_updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { it.delete() }

        val tempFile = File(updatesDir, "${info.assetName}.tmp")
        val apkFile = File(updatesDir, info.assetName)

        var lastReportedPercent = -1
        downloadWithRedirects(info.downloadUrl, tempFile, info.sizeBytes) { percent ->
          if (percent != lastReportedPercent) {
            lastReportedPercent = percent
            scope.launch(Dispatchers.Main) {
              if (_state.value is AppUpdateState.Downloading) {
                _state.value = AppUpdateState.Downloading(info, percent)
              }
            }
          }
        }

        if (!tempFile.renameTo(apkFile)) {
          tempFile.copyTo(apkFile, overwrite = true)
          tempFile.delete()
        }

        lastDownloadedFile = apkFile

        // Фиксируем pending-установку: засчитается только если lastUpdateTime приложения вырастет
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          .edit()
          .putLong("pending_asset_id", info.assetId)
          .putLong("pending_base_update_time", pkgInfo.lastUpdateTime)
          .apply()

        setState(AppUpdateState.ReadyToInstall(info))
        withContext(Dispatchers.Main) {
          launchApkInstaller(context, apkFile)
        }
      } catch (e: CancellationException) {
        setState(AppUpdateState.Available(info))
      } catch (e: Exception) {
        setState(AppUpdateState.Error(e.message ?: "Download failed"))
      }
    }
  }

  actual fun installDownloaded() {
    val file = lastDownloadedFile ?: return
    if (!file.exists()) {
      checkForUpdates()
      return
    }
    scope.launch(Dispatchers.Main) {
      launchApkInstaller(androidAppContext, file)
    }
  }

  actual fun cancelDownload() {
    activeJob?.cancel()
    activeJob = null
    if (_state.value is AppUpdateState.Downloading) {
      val info = (_state.value as AppUpdateState.Downloading).info
      _state.value = AppUpdateState.Available(info)
    } else {
      _state.value = AppUpdateState.Idle
    }
  }

  private suspend fun setState(newState: AppUpdateState) {
    withContext(Dispatchers.Main) {
      _state.value = newState
    }
  }

  private fun fetchLatestApkUpdate(context: Context): Pair<AppUpdateInfo, Boolean>? {
    val releaseJson = fetchReleaseJson() ?: return null
    val tagName = releaseJson.optString("tag_name", "").trim()
    val releaseNotes = releaseJson.optString("body", "").trim()
    val assets = releaseJson.optJSONArray("assets") ?: return null

    val apkAssets = mutableListOf<JSONObject>()
    for (i in 0 until assets.length()) {
      val asset = assets.getJSONObject(i)
      if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
        apkAssets.add(asset)
      }
    }
    if (apkAssets.isEmpty()) return null

    // Сначала ищем APK под ABI телефона; если нет совпадений — берём самый свежий APK из релиза
    val supportedAbis = Build.SUPPORTED_ABIS.orEmpty()
    val matchingAbi = supportedAbis.firstNotNullOfOrNull { abi ->
      val matched = apkAssets.filter { it.optString("name").contains(abi, ignoreCase = true) }
      matched.ifEmpty { null }
    }
    val candidates = matchingAbi ?: apkAssets
    val chosenAsset = candidates.maxByOrNull { parseIsoUtcMillis(it.optString("updated_at")) }
      ?: return null

    val assetId = chosenAsset.optLong("id")
    val assetName = chosenAsset.optString("name")
    val downloadUrl = chosenAsset.optString("browser_download_url")
    val sizeBytes = chosenAsset.optLong("size", -1L)
    val updatedAtMs = parseIsoUtcMillis(chosenAsset.optString("updated_at"))

    val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val installedVersion = (pkgInfo.versionName ?: "").removePrefix("v").trim()
    val cleanTag = tagName.removePrefix("v").trim()
    val installedAtMs = pkgInfo.lastUpdateTime

    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val pendingAssetId = prefs.getLong("pending_asset_id", -1L)
    val pendingBaseTime = prefs.getLong("pending_base_update_time", 0L)
    var installedAssetId = prefs.getLong("installed_asset_id", -1L)

    if (pendingAssetId != -1L && installedAtMs > pendingBaseTime) {
      installedAssetId = pendingAssetId
      prefs.edit()
        .putLong("installed_asset_id", pendingAssetId)
        .remove("pending_asset_id")
        .remove("pending_base_update_time")
        .apply()
    }

    val alreadyInstalledThisAsset = installedAssetId != -1L && assetId == installedAssetId
    val isNewerSemverTag = isVersionNewer(cleanTag, installedVersion)
    val isNewlyUploadedApk = updatedAtMs > (installedAtMs + 60_000L)

    val isUpdateAvailable = !alreadyInstalledThisAsset && (isNewerSemverTag || isNewlyUploadedApk)

    val info = AppUpdateInfo(
      tagName = tagName.ifEmpty { "latest" },
      assetId = assetId,
      assetName = assetName,
      downloadUrl = downloadUrl,
      sizeText = formatSize(sizeBytes),
      sizeBytes = sizeBytes,
      releaseNotes = releaseNotes
    )
    return info to isUpdateAvailable
  }

  private fun fetchReleaseJson(): JSONObject? {
    val latest = httpGetString(LATEST_RELEASE_URL)
    if (latest.first in 200..299 && latest.second != null) {
      return JSONObject(latest.second)
    }
    if (latest.first == 403) {
      error("GitHub API rate limit (HTTP 403). Try again later.")
    }
    if (latest.first == 404) {
      // Фолбэк для Pre-release тегов
      val list = httpGetString(RELEASES_LIST_URL)
      if (list.first in 200..299 && list.second != null) {
        val arr = JSONArray(list.second)
        if (arr.length() > 0) return arr.getJSONObject(0)
      }
      return null
    }
    error("GitHub API error: HTTP ${latest.first}")
  }

  private fun httpGetString(urlStr: String): Pair<Int, String?> {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      connectTimeout = 15_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("User-Agent", "SimpleX-FLEX-Updater")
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
        setRequestProperty("User-Agent", "SimpleX-FLEX-Updater")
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

  private fun launchApkInstaller(context: Context, apkFile: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
      val settingsIntent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}")
      ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(settingsIntent)
      return
    }

    val authority = resolveFileProviderAuthority(context)
    val uri = FileProvider.getUriForFile(context, authority, apkFile)
    val installIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(installIntent)
  }

  @Suppress("DEPRECATION")
  private fun resolveFileProviderAuthority(context: Context): String {
    val providers = runCatching {
      context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers
    }.getOrNull()
    val fp = providers?.firstOrNull { it.name == FileProvider::class.java.name }
    return fp?.authority ?: "${context.packageName}.provider"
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
