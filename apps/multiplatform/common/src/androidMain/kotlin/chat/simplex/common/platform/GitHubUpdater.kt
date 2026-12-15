package chat.simplex.common.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

data class ReleaseUpdateInfo(
  val tagName: String,
  val assetId: Long,
  val assetName: String,
  val downloadUrl: String,
  val sizeBytes: Long,
  val updatedAtMs: Long,
  val releaseNotes: String,
  val isUpdateAvailable: Boolean
)

object GitHubUpdater {
  // Замени на свои владельца и имя репозитория
  private const val REPO_OWNER = "YOUR_GITHUB_USERNAME"
  private const val REPO_NAME = "YOUR_REPO_NAME"
  private const val LATEST_RELEASE_URL =
    "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

  // Сверь с provider_authorities в android/build.gradle.kts (обычно "${packageName}.fileprovider" или "${packageName}.provider")
  private fun fileProviderAuthority(context: Context): String =
    "${context.packageName}.provider"

  suspend fun checkForUpdate(context: Context): Result<ReleaseUpdateInfo?> = withContext(Dispatchers.IO) {
    runCatching {
      val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 20_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "SimpleX-FLEX-Updater")
      }

      val code = conn.responseCode
      if (code == 403) {
        conn.disconnect()
        throw IllegalStateException("GitHub API rate limit (HTTP 403). Попробуй позже или смени узел сети.")
      }
      if (code !in 200..299) {
        conn.disconnect()
        throw IllegalStateException("GitHub API returned HTTP $code")
      }

      val body = conn.inputStream.bufferedReader().use { it.readText() }
      conn.disconnect()

      val json = JSONObject(body)
      val tagName = json.optString("tag_name", "").trim()
      val releaseNotes = json.optString("body", "").trim()
      val assets = json.optJSONArray("assets") ?: return@runCatching null

      val apkAssets = mutableListOf<JSONObject>()
      for (i in 0 until assets.length()) {
        val asset = assets.getJSONObject(i)
        if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
          apkAssets.add(asset)
        }
      }
      if (apkAssets.isEmpty()) return@runCatching null

      // Подбираем APK под ABI телефона; если несколько — берём самый свежий
      val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
      val matchingAbi = apkAssets.filter { it.optString("name").contains(primaryAbi, ignoreCase = true) }
      val candidates = matchingAbi.ifEmpty { apkAssets }
      val chosenAsset = candidates.maxByOrNull { parseIsoMillis(it.optString("updated_at")) }
        ?: return@runCatching null

      val assetId = chosenAsset.optLong("id")
      val assetName = chosenAsset.optString("name")
      val downloadUrl = chosenAsset.optString("browser_download_url")
      val sizeBytes = chosenAsset.optLong("size", -1L)
      val updatedAtMs = parseIsoMillis(chosenAsset.optString("updated_at"))

      val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
      val installedVersion = (pkgInfo.versionName ?: "").removePrefix("v").trim()
      val cleanTag = tagName.removePrefix("v").trim()
      val installedAtMs = pkgInfo.lastUpdateTime

      val prefs = context.getSharedPreferences("flex_updater", Context.MODE_PRIVATE)
      val lastInstalledAssetId = prefs.getLong("last_installed_asset_id", -1L)

      val isNewTag = cleanTag.isNotEmpty() && installedVersion.isNotEmpty() && cleanTag != installedVersion
      // Ловит свежезалитый/добавленный APK даже внутри того же тега
      val isNewlyUploadedApk = updatedAtMs > installedAtMs && assetId != lastInstalledAssetId

      ReleaseUpdateInfo(
        tagName = tagName,
        assetId = assetId,
        assetName = assetName,
        downloadUrl = downloadUrl,
        sizeBytes = sizeBytes,
        updatedAtMs = updatedAtMs,
        releaseNotes = releaseNotes,
        isUpdateAvailable = isNewTag || isNewlyUploadedApk
      )
    }
  }

  suspend fun downloadAndInstall(
    context: Context,
    update: ReleaseUpdateInfo,
    onProgress: (Int) -> Unit
  ): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
      val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
      // Чистим старые скачанные APK
      updatesDir.listFiles()?.forEach { it.delete() }

      val apkFile = File(updatesDir, update.assetName)
      downloadWithRedirects(update.downloadUrl, apkFile, update.sizeBytes, onProgress)

      context.getSharedPreferences("flex_updater", Context.MODE_PRIVATE)
        .edit()
        .putLong("last_installed_asset_id", update.assetId)
        .apply()

      withContext(Dispatchers.Main) {
        launchApkInstaller(context, apkFile)
      }
    }
  }

  fun launchApkInstaller(context: Context, apkFile: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
      val settingsIntent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}")
      ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(settingsIntent)
      return
    }

    val uri = FileProvider.getUriForFile(context, fileProviderAuthority(context), apkFile)
    val installIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(installIntent)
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
        error("Download failed with HTTP $status")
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

  private fun parseIsoMillis(iso: String): Long =
    runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
}
