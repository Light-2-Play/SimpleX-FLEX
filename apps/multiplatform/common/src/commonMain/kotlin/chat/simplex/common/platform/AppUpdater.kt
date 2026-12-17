package chat.simplex.common.platform

import androidx.compose.runtime.State

enum class UpdateChannel(val id: String, val label: String) {
  STABLE("stable", "Stable"),
  BETA("beta", "Beta");

  companion object {
    fun fromId(id: String?): UpdateChannel =
      entries.firstOrNull { it.id == id } ?: STABLE
  }
}

data class AppUpdateInfo(
  val tagName: String,
  val assetId: Long,
  val assetName: String,
  val downloadUrl: String,
  val sizeText: String,
  val sizeBytes: Long,
  val releaseNotes: String,
  val channel: UpdateChannel,
)

sealed class AppUpdateState {
  object Idle : AppUpdateState()
  object Checking : AppUpdateState()
  data class UpToDate(val latestTag: String, val channel: UpdateChannel) : AppUpdateState()
  data class Available(val info: AppUpdateInfo) : AppUpdateState()
  data class Downloading(val info: AppUpdateInfo, val percent: Int) : AppUpdateState()
  data class ReadyToInstall(val info: AppUpdateInfo) : AppUpdateState()
  data class Error(val message: String) : AppUpdateState()
}

expect object AppUpdater {
  val state: State<AppUpdateState>
  val channel: State<UpdateChannel>
  val notifyUpdatesEnabled: State<Boolean>
  fun onSettingsOpened()
  fun setChannel(newChannel: UpdateChannel)
  fun setNotifyUpdatesEnabled(enabled: Boolean)
  fun checkForUpdates()
  fun downloadAndInstall(info: AppUpdateInfo)
  fun installDownloaded()
  fun cancelDownload()
}
