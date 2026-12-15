package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

actual object AppUpdater {
  actual val state: State<AppUpdateState> = mutableStateOf(AppUpdateState.Idle)
  actual val channel: State<UpdateChannel> = mutableStateOf(UpdateChannel.STABLE)
  actual fun onSettingsOpened() {}
  actual fun setChannel(newChannel: UpdateChannel) {}
  actual fun checkForUpdates() {}
  actual fun downloadAndInstall(info: AppUpdateInfo) {}
  actual fun installDownloaded() {}
  actual fun cancelDownload() {}
}
