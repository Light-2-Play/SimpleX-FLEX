package chat.simplex.common.platform

import androidx.compose.runtime.State

data class AppUpdateInfo(
  val tagName: String,
  val assetId: Long,
  val assetName: String,
  val downloadUrl: String,
  val sizeText: String,
  val sizeBytes: Long,
  val releaseNotes: String,
)

sealed class AppUpdateState {
  object Idle : AppUpdateState()
  object Checking : AppUpdateState()
  data class UpToDate(val latestTag: String) : AppUpdateState()
  data class Available(val info: AppUpdateInfo) : AppUpdateState()
  data class Downloading(val info: AppUpdateInfo, val percent: Int) : AppUpdateState()
  data class ReadyToInstall(val info: AppUpdateInfo) : AppUpdateState()
  data class Error(val message: String) : AppUpdateState()
}

expect object AppUpdater {
  val state: State<AppUpdateState>
  fun checkForUpdates()
  fun downloadAndInstall(info: AppUpdateInfo)
  fun installDownloaded()
  fun cancelDownload()
}
