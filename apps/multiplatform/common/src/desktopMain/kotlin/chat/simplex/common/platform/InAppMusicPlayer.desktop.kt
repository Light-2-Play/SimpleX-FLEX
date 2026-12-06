package chat.simplex.common.platform

import androidx.compose.runtime.Composable
import java.io.File
import java.net.URI

actual class PlatformMusicEngine actual constructor(
  private val onProgress: (positionMs: Long, durationMs: Long) -> Unit,
  private val onPlayingChanged: (Boolean) -> Unit,
  private val onCompleted: () -> Unit,
  private val onError: (String) -> Unit
) {
  actual fun loadAndPlay(file: File, speed: Float) {
    onError("Desktop in-app audio playback is not configured yet")
  }
  actual fun pause() {}
  actual fun resume() {}
  actual fun seekTo(positionMs: Long) {}
  actual fun setSpeed(speed: Float) {}
  actual fun release() {}
}

actual fun extractAudioMetadata(file: File, fallbackName: String): AudioTrackMetadata =
  AudioTrackMetadata(title = fallbackName, artist = "Audio", durationMs = 0L, coverArt = null)

actual fun copyUriToMusicTempFile(uri: URI): File? = try {
  File(uri).takeIf { it.exists() }
} catch (_: Exception) {
  null
}

@Composable
actual fun rememberPickLocalAudioLauncher(onPicked: (List<URI>) -> Unit): () -> Unit = {}
