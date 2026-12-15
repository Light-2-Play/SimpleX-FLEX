package chat.simplex.common.platform

import android.content.Context
import android.media.*
import android.media.AudioManager.AudioPlaybackCallback
import android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
import android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
import android.os.Build
import androidx.compose.runtime.*
import chat.simplex.common.model.*
import chat.simplex.common.platform.AudioPlayer.duration
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import kotlinx.coroutines.*
import java.io.*

actual class RecorderNative: RecorderInterface {
  private var recorder: MediaRecorder? = null
  private var progressJob: Job? = null
  private var filePath: String? = null
  private var recStartedAt: Long? = null
  private var btMicAcquired: Boolean = false

  private fun initRecorder() =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      MediaRecorder(androidAppContext)
    } else {
      MediaRecorder()
    }

  private fun configureAndStartRecorder(path: String, useBtMic: Boolean): MediaRecorder {
    val rec = initRecorder()
    try {
      val audioSource = BluetoothMicAndroidCore.resolveAudioSource(
        defaultSource = MediaRecorder.AudioSource.MIC,
        isBluetoothSessionActive = useBtMic
      )
      rec.setAudioSource(audioSource)
      rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
      rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
      rec.setAudioChannels(1)
      rec.setAudioSamplingRate(16000)
      rec.setAudioEncodingBitRate(32000)
      rec.setMaxDuration(MAX_VOICE_MILLIS_FOR_SENDING)
      rec.setOutputFile(path)
      if (useBtMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        BluetoothMicAndroidCore.findBluetoothInputDevice(androidAppContext)?.let { btInput ->
          runCatching { rec.setPreferredDevice(btInput) }
        }
      }
      rec.prepare()
      rec.start()
      return rec
    } catch (e: Throwable) {
      runCatching { rec.reset() }
      runCatching { rec.release() }
      throw e
    }
  }

  override fun start(onProgressUpdate: (position: Int?, finished: Boolean) -> Unit): String {
    VideoPlayerHolder.stopAll()
    AudioPlayer.stop()

    val fileToSave = File.createTempFile(generateNewFileName("voice", "${RecorderInterface.extension}_", tmpDir), ".tmp", tmpDir)
    fileToSave.deleteOnExit()
    val path = fileToSave.absolutePath

    val acquiredBt = BluetoothMicAndroidCore.acquireForRecording(androidAppContext)
    btMicAcquired = acquiredBt

    val rec: MediaRecorder = try {
      configureAndStartRecorder(path, useBtMic = acquiredBt)
    } catch (btErr: Throwable) {
      if (acquiredBt) {
        BluetoothMicAndroidCore.release(androidAppContext)
        btMicAcquired = false
        // Безопасный фолбэк на встроенный микрофон, если Bluetooth-гарнитура не отдала поток
        configureAndStartRecorder(path, useBtMic = false)
      } else {
        throw btErr
      }
    }

    recorder = rec
    filePath = path
    recStartedAt = System.currentTimeMillis()
    progressJob = CoroutineScope(Dispatchers.Default).launch {
      while (isActive) {
        keepScreenOn(true)
        onProgressUpdate(progress(), false)
        delay(50)
      }
    }.apply {
      invokeOnCompletion {
        onProgressUpdate(realDuration(path), true)
      }
    }
    rec.setOnInfoListener { _, what, _ ->
      if (what == MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED || what == MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
        stop()
      }
    }
    RecorderInterface.stopRecording = { stop() }
    return path
  }

  override fun stop(): Int {
    val path = filePath
    if (path == null) {
      if (btMicAcquired) {
        btMicAcquired = false
        BluetoothMicAndroidCore.release(androidAppContext)
      }
      return 0
    }
    RecorderInterface.stopRecording = null
    runCatching {
      recorder?.stop()
    }
    runCatching {
      recorder?.reset()
    }
    runCatching {
      recorder?.release()
    }
    if (btMicAcquired) {
      btMicAcquired = false
      BluetoothMicAndroidCore.release(androidAppContext)
    }
    // Await coroutine finishes in order to send real duration to it's listener
    runBlocking {
      progressJob?.cancelAndJoin()
    }
    progressJob = null
    filePath = null
    recorder = null
    keepScreenOn(false)
    return (realDuration(path) ?: 0).also { recStartedAt = null }
  }

  private fun progress(): Int? = recStartedAt?.let { (System.currentTimeMillis() - it).toInt() }

  /**
   * Return real duration from [AudioPlayer] if it's possible (should always be possible).
   * As a fallback, return internally counted duration
   */
  private fun realDuration(path: String): Int? = duration(path) ?: progress()
}

actual object AudioPlayer: AudioPlayerInterface {
  private val audioManager = androidAppContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private var audioFocusRequest: AudioFocusRequest? = null

  @Volatile
  private var isReconfiguring: Boolean = false

  private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
    when (focusChange) {
      AudioManager.AUDIOFOCUS_LOSS,
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
        if (runCatching { player.isPlaying }.getOrDefault(false)) {
          AudioPlayer.stop()
        }
      }
    }
  }

  private fun configureAudioAttributes(mp: MediaPlayer) {
    mp.setAudioAttributes(
      AudioAttributes.Builder()
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .build()
    )
  }

  private fun requestAudioFocus() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val playbackAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

      val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(playbackAttributes)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener(focusChangeListener)
        .build()

      audioFocusRequest = request
      audioManager.requestAudioFocus(request)
    } else {
      @Suppress("DEPRECATION")
      audioManager.requestAudioFocus(
        focusChangeListener,
        AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
      )
    }
  }

  private fun abandonAudioFocus() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      audioFocusRequest?.let {
        audioManager.abandonAudioFocusRequest(it)
        audioFocusRequest = null
      }
    } else {
      @Suppress("DEPRECATION")
      audioManager.abandonAudioFocus(focusChangeListener)
    }
  }

  private val player = MediaPlayer().apply {
    configureAudioAttributes(this)
    audioManager.registerAudioPlaybackCallback(object: AudioPlaybackCallback() {
      override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
        if (configs?.any { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION } == true) {
          RecorderInterface.stopRecording?.invoke()
          AudioPlayer.stop()
        }
        super.onPlaybackConfigChanged(configs)
      }
    }, null)
  }

  private val helperPlayer: MediaPlayer = MediaPlayer().apply {
    setAudioAttributes(
      AudioAttributes.Builder()
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .build()
    )
  }

  override val currentlyPlaying: MutableState<CurrentlyPlayingState?> = mutableStateOf(null)
  private var progressJob: Job? = null

  override val playbackSpeed: MutableState<Float> = mutableStateOf(1.0f)

  private fun prepareDataSource(fileSource: CryptoFile): Boolean {
    val absoluteFilePath = if (fileSource.isAbsolutePath) fileSource.filePath else getAppFilePath(fileSource.filePath)
    if (!File(absoluteFilePath).exists()) {
      Log.e(TAG, "No such file: ${fileSource.filePath}")
      return false
    }

    player.reset()
    configureAudioAttributes(player)

    runCatching {
      if (fileSource.cryptoArgs != null) {
        player.setDataSource(CryptoMediaSource(readCryptoFile(absoluteFilePath, fileSource.cryptoArgs)))
      } else {
        player.setDataSource(absoluteFilePath)
      }
    }.onFailure {
      Log.e(TAG, it.stackTraceToString())
      AlertManager.shared.showAlertMsg(generalGetString(MR.strings.unknown_error), it.stackTraceToString())
      return false
    }

    runCatching { player.prepare() }.onFailure {
      Log.e(TAG, it.stackTraceToString())
      AlertManager.shared.showAlertMsg(generalGetString(MR.strings.unknown_error), it.stackTraceToString())
      return false
    }

    return true
  }

  private fun applySpeedToPlayer(speed: Float): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    return runCatching {
      val params = PlaybackParams()
        .setSpeed(speed)
        .setPitch(1.0f)
        .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT)
      player.playbackParams = params
      val actual = player.playbackParams.speed
      val ok = kotlin.math.abs(actual - speed) < 0.05f
      if (!ok) {
        Log.e(TAG, "Playback speed mismatch: requested=$speed, actual=$actual")
      }
      ok
    }.onFailure {
      Log.e(TAG, "Failed to apply playback speed $speed: ${it.message}")
    }.getOrDefault(false)
  }

  private fun reloadCurrentAtSpeed(fileSource: CryptoFile, seekPos: Int, speed: Float): Boolean {
    isReconfiguring = true
    return try {
      if (!prepareDataSource(fileSource)) return false
      if (seekPos > 0) player.seekTo(seekPos)
      applySpeedToPlayer(speed)
      if (!player.isPlaying) {
        player.start()
      }
      true
    } finally {
      isReconfiguring = false
    }
  }

  override fun setPlaybackSpeed(speed: Float) {
    playbackSpeed.value = speed
    val current = currentlyPlaying.value ?: return
    if (!runCatching { player.isPlaying }.getOrDefault(false)) return

    if (!applySpeedToPlayer(speed)) {
      val pos = runCatching { player.currentPosition }.getOrDefault(0)
      reloadCurrentAtSpeed(current.fileSource, pos, speed)
    }
  }

  // Returns real duration of the track
  private fun start(fileSource: CryptoFile, smallView: Boolean, seek: Int? = null, onProgressUpdate: (position: Int?, state: TrackState) -> Unit): Int? {
    VideoPlayerHolder.stopAll()
    RecorderInterface.stopRecording?.invoke()

    val current = currentlyPlaying.value
    val needsPrepare = current == null || current.fileSource.filePath != fileSource.filePath || smallView != current.smallView
    if (needsPrepare) {
      stopListener()
      if (!prepareDataSource(fileSource)) return null
    }
    if (seek != null) player.seekTo(seek)

    requestAudioFocus()

    val targetSpeed = playbackSpeed.value
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && (!needsPrepare || targetSpeed != 1.0f)) {
      val applied = applySpeedToPlayer(targetSpeed)
      if (!applied && !needsPrepare) {
        val pos = seek ?: runCatching { player.currentPosition }.getOrDefault(0)
        if (!reloadCurrentAtSpeed(fileSource, pos, targetSpeed)) return null
      } else if (!player.isPlaying) {
        player.start()
      }
    } else {
      player.start()
    }

    currentlyPlaying.value = CurrentlyPlayingState(fileSource, onProgressUpdate, smallView)
    progressJob = CoroutineScope(Dispatchers.Default).launch {
      onProgressUpdate(runCatching { player.currentPosition }.getOrNull(), TrackState.PLAYING)
      while (isActive && (isReconfiguring || runCatching { player.isPlaying }.getOrDefault(false))) {
        keepScreenOn(true)
        if (!isReconfiguring) {
          val pos = runCatching { player.currentPosition }.getOrNull()
          val dur = runCatching { player.duration }.getOrNull()
          if (pos != null && dur != null && pos >= dur) {
            onProgressUpdate(pos, TrackState.PLAYING)
            break
          }
          if (pos != null) {
            onProgressUpdate(pos, TrackState.PLAYING)
          }
        }
        delay(50)
      }

      if (isActive) {
        onProgressUpdate(runCatching { player.duration }.getOrNull(), TrackState.PAUSED)
      }
      abandonAudioFocus()
      keepScreenOn(false)
      onProgressUpdate(null, TrackState.PAUSED)

      if (smallView && isActive) {
        stopListener()
      }
    }
    return runCatching { player.duration }.getOrNull()
  }

  private fun pause(): Int {
    progressJob?.cancel()
    progressJob = null
    runCatching { player.pause() }
    abandonAudioFocus()
    keepScreenOn(false)
    return runCatching { player.currentPosition }.getOrDefault(0)
  }

  override fun stop() {
    if (currentlyPlaying.value == null) return
    runCatching { player.stop() }
    abandonAudioFocus()
    stopListener()
    keepScreenOn(false)
  }

  override fun stop(item: ChatItem) = stop(item.file?.fileName)

  override fun stop(fileName: String?) {
    if (fileName != null && currentlyPlaying.value?.fileSource?.filePath?.endsWith(fileName) == true) {
      stop()
    }
  }

  private fun stopListener() {
    val afterCoroutineCancel: CompletionHandler = {
      currentlyPlaying.value?.onProgressUpdate?.invoke(null, TrackState.REPLACED)
      currentlyPlaying.value = null
    }
    if (progressJob != null) {
      progressJob?.invokeOnCompletion(afterCoroutineCancel)
    } else {
      afterCoroutineCancel(null)
    }
    progressJob?.cancel()
    progressJob = null
  }

  override fun play(
    fileSource: CryptoFile,
    audioPlaying: MutableState<Boolean>,
    progress: MutableState<Int>,
    duration: MutableState<Int>,
    resetOnEnd: Boolean,
    smallView: Boolean,
  ) {
    if (progress.value == duration.value) {
      progress.value = 0
    }
    val realDuration = start(fileSource, smallView, progress.value) { pro, state ->
      if (pro != null) {
        progress.value = pro
      }
      if (pro == null || pro == duration.value) {
        audioPlaying.value = false
        if (pro == duration.value) {
          progress.value = if (resetOnEnd) 0 else duration.value
        } else if (state == TrackState.REPLACED) {
          progress.value = 0
        }
      }
    }
    audioPlaying.value = realDuration != null
    realDuration?.let { duration.value = it }
  }

  override fun pause(audioPlaying: MutableState<Boolean>, pro: MutableState<Int>) {
    pro.value = pause()
    audioPlaying.value = false
    keepScreenOn(false)
  }

  override fun seekTo(ms: Int, pro: MutableState<Int>, filePath: String?) {
    pro.value = ms
    if (currentlyPlaying.value?.fileSource?.filePath == filePath) {
      runCatching { player.seekTo(ms) }
    }
  }

  override fun duration(unencryptedFilePath: String): Int? {
    var res: Int? = null
    kotlin.runCatching {
      helperPlayer.setDataSource(unencryptedFilePath)
      helperPlayer.prepare()
      if (helperPlayer.duration <= 0) {
        Log.e(TAG, "Duration of audio is incorrect: ${helperPlayer.duration}")
      } else {
        res = helperPlayer.duration
      }
      helperPlayer.reset()
    }
    return res
  }
}

actual typealias SoundPlayer = chat.simplex.common.helpers.SoundPlayer
actual typealias CallSoundsPlayer = chat.simplex.common.helpers.CallSoundsPlayer

class CryptoMediaSource(val data: ByteArray) : MediaDataSource() {
  override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
    if (position >= data.size) return -1

    val endPosition: Int = (position + size).toInt()
    var sizeLeft: Int = size
    if (endPosition > data.size) {
      sizeLeft -= endPosition - data.size
    }

    System.arraycopy(data, position.toInt(), buffer, offset, sizeLeft)
    return sizeLeft
  }

  override fun getSize(): Long = data.size.toLong()
  override fun close() {}
}
