package chat.simplex.common.platform

import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.*
import java.io.File
import java.net.URI

actual class PlatformMusicEngine actual constructor(
  private val onProgress: (positionMs: Long, durationMs: Long) -> Unit,
  private val onPlayingChanged: (Boolean) -> Unit,
  private val onCompleted: () -> Unit,
  private val onError: (String) -> Unit
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val audioManager = androidAppContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  private var mediaPlayer: MediaPlayer? = null
  private var progressJob: Job? = null
  private var focusRequest: AudioFocusRequest? = null
  private var resumeOnFocusGain = false
  private var currentSpeed = 1.0f

  private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
    when (change) {
      AudioManager.AUDIOFOCUS_LOSS -> {
        resumeOnFocusGain = false
        pauseInternal()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
        val wasPlaying = mediaPlayer?.isPlaying == true
        resumeOnFocusGain = wasPlaying
        if (wasPlaying) pauseInternal()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        try { mediaPlayer?.setVolume(0.25f, 0.25f) } catch (_: Exception) {}
      }
      AudioManager.AUDIOFOCUS_GAIN -> {
        try { mediaPlayer?.setVolume(1.0f, 1.0f) } catch (_: Exception) {}
        if (resumeOnFocusGain) {
          resumeOnFocusGain = false
          resume()
        }
      }
    }
  }

  private fun requestAudioFocus(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
      val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener(focusListener)
        .build()
      focusRequest = req
      audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    } else {
      @Suppress("DEPRECATION")
      audioManager.requestAudioFocus(
        focusListener,
        AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN
      ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
  }

  private fun abandonAudioFocus() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      focusRequest?.let {
        audioManager.abandonAudioFocusRequest(it)
        focusRequest = null
      }
    } else {
      @Suppress("DEPRECATION")
      audioManager.abandonAudioFocus(focusListener)
    }
  }

  actual fun loadAndPlay(file: File, speed: Float) {
    currentSpeed = speed
    stopAndResetPlayer()
    requestAudioFocus()
    try {
      val mp = MediaPlayer().apply {
        setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        )
        setDataSource(file.absolutePath)
        setOnPreparedListener { player ->
          applySpeedIfPlaying(player, currentSpeed, startIfNeeded = true)
          onProgress(0L, player.duration.toLong().coerceAtLeast(0L))
          onPlayingChanged(true)
          startProgressLoop()
        }
        setOnCompletionListener {
          stopProgressLoop()
          onPlayingChanged(false)
          onCompleted()
        }
        setOnErrorListener { _, what, extra ->
          stopProgressLoop()
          onPlayingChanged(false)
          onError("MediaPlayer error $what/$extra")
          true
        }
        prepareAsync()
      }
      mediaPlayer = mp
    } catch (e: Exception) {
      onError(e.message ?: "Failed to load audio")
    }
  }

  actual fun pause() {
    resumeOnFocusGain = false
    pauseInternal()
  }

  private fun pauseInternal() {
    try {
      val mp = mediaPlayer ?: return
      if (mp.isPlaying) {
        mp.pause()
      }
      stopProgressLoop()
      onPlayingChanged(false)
    } catch (_: Exception) {
    }
  }

  actual fun resume() {
    try {
      val mp = mediaPlayer ?: return
      requestAudioFocus()
      applySpeedIfPlaying(mp, currentSpeed, startIfNeeded = true)
      onPlayingChanged(true)
      startProgressLoop()
    } catch (_: Exception) {
    }
  }

  actual fun seekTo(positionMs: Long) {
    try {
      val mp = mediaPlayer ?: return
      mp.seekTo(positionMs.toInt())
      onProgress(positionMs, mp.duration.toLong().coerceAtLeast(0L))
    } catch (_: Exception) {
    }
  }

  actual fun setSpeed(speed: Float) {
    currentSpeed = speed
    val mp = mediaPlayer ?: return
    if (mp.isPlaying) {
      applySpeedIfPlaying(mp, speed, startIfNeeded = false)
    }
  }

  actual fun release() {
    resumeOnFocusGain = false
    stopAndResetPlayer()
    abandonAudioFocus()
  }

  private fun applySpeedIfPlaying(mp: MediaPlayer, speed: Float, startIfNeeded: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      try {
        mp.playbackParams = mp.playbackParams.setSpeed(speed)
        if (startIfNeeded && !mp.isPlaying) mp.start()
        return
      } catch (_: Exception) {
      }
    }
    if (startIfNeeded && !mp.isPlaying) {
      mp.start()
    }
  }

  private fun startProgressLoop() {
    progressJob?.cancel()
    progressJob = scope.launch {
      while (isActive) {
        val mp = mediaPlayer
        if (mp != null && mp.isPlaying) {
          try {
            onProgress(mp.currentPosition.toLong(), mp.duration.toLong().coerceAtLeast(0L))
          } catch (_: Exception) {
          }
        }
        delay(250L)
      }
    }
  }

  private fun stopProgressLoop() {
    progressJob?.cancel()
    progressJob = null
  }

  private fun stopAndResetPlayer() {
    stopProgressLoop()
    try {
      mediaPlayer?.let { mp ->
        if (mp.isPlaying) mp.stop()
        mp.reset()
        mp.release()
      }
    } catch (_: Exception) {
    }
    mediaPlayer = null
  }
}

actual fun extractAudioMetadata(file: File, fallbackName: String): AudioTrackMetadata {
  val retriever = MediaMetadataRetriever()
  return try {
    retriever.setDataSource(file.absolutePath)
    val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: fallbackName
    val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
      ?: "Unknown Artist"
    val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
      ?.toLongOrNull()
      ?: 0L
    val coverBytes = retriever.embeddedPicture
    val coverBitmap = if (coverBytes != null && coverBytes.isNotEmpty()) {
      try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(coverBytes, 0, coverBytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 512 || opts.outHeight / sample > 512) {
          sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(coverBytes, 0, coverBytes.size, decOpts)?.asImageBitmap()
      } catch (_: Exception) {
        null
      }
    } else null

    AudioTrackMetadata(title = title, artist = artist, durationMs = durationMs, coverArt = coverBitmap)
  } catch (_: Exception) {
    AudioTrackMetadata(title = fallbackName, artist = "Audio", durationMs = 0L, coverArt = null)
  } finally {
    try { retriever.release() } catch (_: Exception) {}
  }
}

actual fun copyUriToMusicTempFile(uri: URI): File? {
  return try {
    val androidUri = Uri.parse(uri.toString())
    val cr = androidAppContext.contentResolver
    val displayName = cr.query(androidUri, null, null, null, null)?.use { cursor ->
      val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
      if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
    } ?: "track_${System.currentTimeMillis()}.mp3"

    val safeName = displayName.replace(Regex("[^a-zA-Z0-9._\\-а-яА-ЯёЁ ]"), "_")
    val dir = File(tmpDir, "music_cache").apply { if (!exists()) mkdirs() }
    val outFile = File(dir, "local_${System.currentTimeMillis()}_$safeName")
    cr.openInputStream(androidUri)?.use { input ->
      outFile.outputStream().use { output -> input.copyTo(output) }
    } ?: return null
    if (outFile.exists() && outFile.length() > 0L) outFile else null
  } catch (e: Exception) {
    Log.e(TAG, "copyUriToMusicTempFile error: ${e.message}")
    null
  }
}

@Composable
actual fun rememberPickLocalAudioLauncher(onPicked: (List<URI>) -> Unit): () -> Unit {
  val launcher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenMultipleDocuments()
  ) { uris ->
    if (uris.isNotEmpty()) {
      onPicked(uris.map { URI.create(it.toString()) })
    }
  }
  return {
    try {
      launcher.launch(arrayOf("audio/*"))
    } catch (e: Exception) {
      Log.e(TAG, "Audio picker error: ${e.message}")
    }
  }
}
