package chat.simplex.common.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Base64
import android.util.Log as AndroidLog
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

actual object WebRtcHeadTracking {
  private const val FILE_NAME = "webrtc_bt_head_tracking.txt"

  actual val isPlatformSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

  private fun getFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, FILE_NAME)
  }

  private fun readPersisted(): Boolean {
    if (!isPlatformSupported) return false
    return try {
      getFile().readText().trim() == "true"
    } catch (_: Throwable) {
      false
    }
  }

  private val _enabledState = mutableStateOf(readPersisted())
  actual val enabledState: State<Boolean> = _enabledState

  private val _headTrackerAvailableState = mutableStateOf(false)
  actual val headTrackerAvailableState: State<Boolean> = _headTrackerAvailableState

  actual var enabled: Boolean
    get() = isPlatformSupported && _enabledState.value
    set(value) {
      val effective = isPlatformSupported && value
      if (_enabledState.value != effective) {
        _enabledState.value = effective
      }
      try {
        getFile().writeText(effective.toString())
      } catch (_: Throwable) {
      }
      refreshAvailability()
    }

  actual fun refreshAvailability() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      _headTrackerAvailableState.value = false
      return
    }
    val available = runCatching {
      val am = androidAppContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      val sp = am?.spatializer ?: return@runCatching false
      sp.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE &&
        sp.isAvailable &&
        sp.isEnabled &&
        sp.isHeadTrackerAvailable &&
        canSpatialize51(sp, 48000)
    }.getOrDefault(false)
    _headTrackerAvailableState.value = available
  }

   actual fun shouldUseForCall(): Boolean {
    if (!enabled) return false
    if (runCatching { BluetoothMicRouter.isEnabled() }.getOrDefault(false)) {
      runCatching { BluetoothMicRouter.setEnabled(false) }
    }
    refreshAvailability()
    return _headTrackerAvailableState.value
  }


  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  internal fun canSpatialize51(sp: Spatializer, sampleRate: Int): Boolean {
    val attrs = buildSpatialAttributes()
    val format = build51Format(sampleRate)
    return sp.canBeSpatialized(attrs, format)
  }

  internal fun buildSpatialAttributes(): AudioAttributes {
    val builder = AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_MEDIA)
      .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
      builder.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_AUTO)
    }
    return builder.build()
  }

  internal fun build51Format(sampleRate: Int): AudioFormat =
    AudioFormat.Builder()
      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
      .setSampleRate(sampleRate)
      .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
      .build()
}

class WebRtcHeadTrackingSession(
  private val context: Context,
  private val onRouteChanged: ((headTrackingActive: Boolean) -> Unit)? = null
) {
  private class PcmPacket(
    val pcm16: ByteArray,
    val sampleRate: Int,
    val channels: Int
  )

  private val mainHandler = Handler(Looper.getMainLooper())
  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
  private val queue = ArrayBlockingQueue<PcmPacket>(12)
  private val running = AtomicBoolean(false)
  private val active = AtomicBoolean(false)
  private val pausedForCall = AtomicBoolean(false)
  private val trackNeedsRecreate = AtomicBoolean(false)

  private val _isActiveState = mutableStateOf(false)
  val isActiveState: State<Boolean> = _isActiveState

  private val _isAvailableForCallState = mutableStateOf(false)
  val isAvailableForCallState: State<Boolean> = _isAvailableForCallState

  private val _remoteTrackCountState = mutableIntStateOf(0)
  val remoteTrackCountState: State<Int> = _remoteTrackCountState

  private var playbackThread: Thread? = null
  private var api33Listeners: Any? = null
  private var lastSpatializerReady = false
  private var graceDeadlineMs = 0L

  private val watchdogRunnable = object : Runnable {
    override fun run() {
      if (!running.get()) return
      checkHealthAndEnforce()
      mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
    }
  }

  val isActive: Boolean
    get() = active.get()

  fun start() {
    if (!WebRtcHeadTracking.enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      setActiveState(false, available = false, notifyCallback = false)
      return
    }
    if (!running.compareAndSet(false, true)) return

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val listeners = Api33Listeners(
        context = context,
        audioManager = audioManager,
        onSpatializerChanged = { onSpatializerSignalChanged() },
        onModeChanged = { mode ->
          if (running.get() && active.get() && mode != AudioManager.MODE_NORMAL) {
            AndroidLog.d(LOG_TAG, "WebView switched audio mode to $mode — restoring MODE_NORMAL")
            scheduleEnforceBurst()
          }
        },
        onCommDeviceChanged = { device ->
          if (running.get() && active.get() && device != null) {
            AndroidLog.d(LOG_TAG, "WebView set commDevice type=${device.type} — clearing for Spatializer")
            scheduleEnforceBurst()
          }
        }
      )
      listeners.register()
      api33Listeners = listeners
    }

    val hwReady = WebRtcHeadTracking.shouldUseForCall()
    val hasSpatialHeadphones = hasExternalSpatialOutput()
    val canStartOptimistically = !hwReady && hasSpatialHeadphones && isAudioHijackedByVoip()

    lastSpatializerReady = hwReady
    if (hwReady || canStartOptimistically) {
      if (!hwReady) {
        graceDeadlineMs = System.currentTimeMillis() + GRACE_PERIOD_MS
      }
      setActiveState(nowActive = true, available = true, notifyCallback = false)
      scheduleEnforceBurst()
    } else {
      setActiveState(nowActive = false, available = false, notifyCallback = false)
    }

    mainHandler.removeCallbacks(watchdogRunnable)
    mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)

    playbackThread = Thread({
      Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
      runPlaybackLoop()
    }, "FlexHeadTrackAudio").apply {
      isDaemon = true
      start()
    }
  }

  fun stop() {
    running.set(false)
    active.set(false)
    graceDeadlineMs = 0L
    mainHandler.removeCallbacksAndMessages(null)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      (api33Listeners as? Api33Listeners)?.unregister()
    }
    api33Listeners = null
    queue.clear()
    playbackThread?.interrupt()
    playbackThread = null
    postUiState(active = false, available = false, remoteTracks = 0)
  }

  fun toggleForCurrentCall() {
    if (!running.get()) return
    val willPause = !pausedForCall.get()
    pausedForCall.set(willPause)
    if (willPause) {
      graceDeadlineMs = 0L
      setActiveState(nowActive = false, available = hasExternalSpatialOutput(), notifyCallback = true)
    } else {
      val hwReady = WebRtcHeadTracking.shouldUseForCall()
      val hasHeadphones = hasExternalSpatialOutput()
      if (hwReady || hasHeadphones) {
        graceDeadlineMs = if (hwReady) 0L else System.currentTimeMillis() + GRACE_PERIOD_MS
        trackNeedsRecreate.set(true)
        setActiveState(nowActive = true, available = true, notifyCallback = true)
        scheduleEnforceBurst()
      } else {
        setActiveState(nowActive = false, available = false, notifyCallback = true)
      }
    }
  }

  fun enforceSpatialAudioMode() {
    if (!running.get() || !active.get() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    scheduleEnforceBurst()
  }

  fun attachToWebView(webView: WebView) {
    webView.addJavascriptInterface(JsBridge(), JS_BRIDGE_NAME)
  }

  fun injectIntoWebView(webView: WebView) {
    if (!WebRtcHeadTracking.enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    webView.evaluateJavascript(JS_HOOK_SCRIPT, null)
  }

  private fun scheduleEnforceBurst() {
    applySpatialAudioModeNow()
    mainHandler.postDelayed({ applySpatialAudioModeNow() }, 120L)
    mainHandler.postDelayed({ applySpatialAudioModeNow() }, 450L)
    mainHandler.postDelayed({ applySpatialAudioModeNow() }, 1000L)
  }

  @Suppress("DEPRECATION")
  private fun applySpatialAudioModeNow() {
    if (!running.get() || !active.get() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val am = audioManager ?: return
    val doApply = {
      if (running.get() && active.get()) {
        runCatching {
          if (am.communicationDevice != null) {
            am.clearCommunicationDevice()
          }
        }
        runCatching {
          if (am.isBluetoothScoOn) {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
          }
        }
        runCatching {
          if (am.mode != AudioManager.MODE_NORMAL) {
            am.mode = AudioManager.MODE_NORMAL
          }
        }
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      doApply()
    } else {
      mainHandler.post(doApply)
    }
  }

  private fun onSpatializerSignalChanged() {
    if (!running.get()) return
    mainHandler.post {
      checkHealthAndEnforce()
    }
  }

  private fun checkHealthAndEnforce() {
    if (!running.get()) return

    val hasHeadphones = hasExternalSpatialOutput()
    val hwReady = WebRtcHeadTracking.shouldUseForCall()

    if (pausedForCall.get()) {
      postUiState(active = false, available = hasHeadphones)
      return
    }

    if (hwReady) {
      graceDeadlineMs = 0L
      if (!lastSpatializerReady) {
        // Пересоздаём 5.1 AudioTrack только после реального восстановления Spatializer (false -> true)
        trackNeedsRecreate.set(true)
      }
      lastSpatializerReady = true
      if (!active.get()) {
        setActiveState(nowActive = true, available = true, notifyCallback = true)
      } else {
        postUiState(active = true, available = true)
      }
      if (isAudioHijackedByVoip()) {
        applySpatialAudioModeNow()
      }
      return
    }

    lastSpatializerReady = false

    if (!hasHeadphones) {
      graceDeadlineMs = 0L
      if (active.get() || _isAvailableForCallState.value) {
        setActiveState(nowActive = false, available = false, notifyCallback = true)
      }
      return
    }

    if (active.get()) {
      val now = System.currentTimeMillis()
      if (graceDeadlineMs == 0L) {
        graceDeadlineMs = now + GRACE_PERIOD_MS
      }
      if (isAudioHijackedByVoip()) {
        applySpatialAudioModeNow()
        graceDeadlineMs = maxOf(graceDeadlineMs, now + 2000L)
      }
      if (now < graceDeadlineMs) {
        return
      }
      AndroidLog.d(LOG_TAG, "Spatializer did not recover after grace period — falling back to standard call audio")
      graceDeadlineMs = 0L
      setActiveState(nowActive = false, available = false, notifyCallback = true)
    } else {
      postUiState(active = false, available = false)
    }
  }

  private fun hasExternalSpatialOutput(): Boolean {
    val am = audioManager ?: return false
    return runCatching {
      val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
      outputs.any { dev ->
        when (dev.type) {
          AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
          AudioDeviceInfo.TYPE_WIRED_HEADSET,
          AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
          AudioDeviceInfo.TYPE_USB_HEADSET -> true
          else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
              dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            )
        }
      }
    }.getOrDefault(false)
  }

  @Suppress("DEPRECATION")
  private fun isAudioHijackedByVoip(): Boolean {
    val am = audioManager ?: return false
    val nonNormalMode = am.mode != AudioManager.MODE_NORMAL
    val scoOn = runCatching { am.isBluetoothScoOn }.getOrDefault(false)
    val hasCommDev = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
      runCatching { am.communicationDevice != null }.getOrDefault(false)
    return nonNormalMode || scoOn || hasCommDev
  }

  private fun setActiveState(nowActive: Boolean, available: Boolean, notifyCallback: Boolean) {
    val prev = active.getAndSet(nowActive)
    postUiState(active = nowActive, available = available)
    if (nowActive) {
      applySpatialAudioModeNow()
    } else {
      queue.clear()
    }
    if (notifyCallback && prev != nowActive) {
      mainHandler.post {
        onRouteChanged?.invoke(nowActive)
      }
    }
  }

  private fun postUiState(active: Boolean, available: Boolean, remoteTracks: Int? = null) {
    val update = {
      _isActiveState.value = active
      _isAvailableForCallState.value = available
      if (remoteTracks != null) {
        _remoteTrackCountState.intValue = remoteTracks
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      update()
    } else {
      mainHandler.post(update)
    }
  }

  private fun runPlaybackLoop() {
    var track: AudioTrack? = null
    var currentSampleRate = 0
    var outShorts = ShortArray(0)

    try {
      while (running.get()) {
        val packet = try {
          queue.poll(200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
          break
        } ?: continue

        if (!active.get()) continue

        val shouldRecreate = trackNeedsRecreate.compareAndSet(true, false)
        if (track == null || currentSampleRate != packet.sampleRate || shouldRecreate) {
          releaseTrack(track)
          track = createSpatialTrack(packet.sampleRate)
          currentSampleRate = packet.sampleRate
          if (track == null) continue
        }

        val totalInShorts = packet.pcm16.size / 2
        if (totalInShorts <= 0) continue

        val inBuf = ByteBuffer.wrap(packet.pcm16)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asShortBuffer()

        val written: Int
        if (packet.channels == 6) {
          val frames = totalInShorts / 6
          if (frames <= 0) continue
          val neededOut = frames * 6
          if (outShorts.size < neededOut) {
            outShorts = ShortArray(neededOut)
          }
          inBuf.get(outShorts, 0, neededOut)
          written = track.write(outShorts, 0, neededOut, AudioTrack.WRITE_BLOCKING)
        } else {
          val inCh = packet.channels.coerceIn(1, 2)
          val frames = totalInShorts / inCh
          if (frames <= 0) continue

          val neededOut = frames * 6
          if (outShorts.size < neededOut) {
            outShorts = ShortArray(neededOut)
          }

          var outIdx = 0
          if (inCh == 1) {
            for (i in 0 until frames) {
              val s = inBuf.get(i).toFloat()
              val side = clampShort(s * 0.20f)
              val center = clampShort(s * 0.88f)
              outShorts[outIdx++] = side
              outShorts[outIdx++] = side
              outShorts[outIdx++] = center
              outShorts[outIdx++] = 0
              outShorts[outIdx++] = 0
              outShorts[outIdx++] = 0
            }
          } else {
            for (i in 0 until frames) {
              val l = inBuf.get(i * 2).toFloat()
              val r = inBuf.get(i * 2 + 1).toFloat()
              val center = (l + r) * 0.5f
              outShorts[outIdx++] = clampShort(l * 0.42f)
              outShorts[outIdx++] = clampShort(r * 0.42f)
              outShorts[outIdx++] = clampShort(center * 0.72f)
              outShorts[outIdx++] = 0
              outShorts[outIdx++] = 0
              outShorts[outIdx++] = 0
            }
          }

          written = track.write(outShorts, 0, neededOut, AudioTrack.WRITE_BLOCKING)
        }

        if (written < 0) {
          trackNeedsRecreate.set(true)
        }
      }
    } finally {
      releaseTrack(track)
    }
  }

  private fun createSpatialTrack(sampleRate: Int): AudioTrack? {
    return runCatching {
      val attrs = WebRtcHeadTracking.buildSpatialAttributes()
      val format = WebRtcHeadTracking.build51Format(sampleRate)
      val minBuf = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_5POINT1,
        AudioFormat.ENCODING_PCM_16BIT
      ).coerceAtLeast(sampleRate * 6 * 2 / 25)

      AudioTrack.Builder()
        .setAudioAttributes(attrs)
        .setAudioFormat(format)
        .setBufferSizeInBytes(minBuf * 3)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
        .build()
        .apply { play() }
    }.getOrNull()
  }

  private fun releaseTrack(track: AudioTrack?) {
    if (track == null) return
    runCatching { track.pause() }
    runCatching { track.flush() }
    runCatching { track.release() }
  }

  private fun clampShort(v: Float): Short =
    v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private class Api33Listeners(
    private val context: Context,
    private val audioManager: AudioManager?,
    private val onSpatializerChanged: () -> Unit,
    private val onModeChanged: (Int) -> Unit,
    private val onCommDeviceChanged: (AudioDeviceInfo?) -> Unit
  ) {
    private val stateListener = object : Spatializer.OnSpatializerStateChangedListener {
      override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) = onSpatializerChanged()
      override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) = onSpatializerChanged()
    }
    private val headTrackerListener = Spatializer.OnHeadTrackerAvailableListener { _, _ ->
      onSpatializerChanged()
    }
    private val modeListener = AudioManager.OnModeChangedListener { mode ->
      onModeChanged(mode)
    }
    private val commDeviceListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
      onCommDeviceChanged(device)
    }

    fun register() {
      val am = audioManager ?: return
      val executor = context.mainExecutor
      runCatching {
        am.spatializer.addOnSpatializerStateChangedListener(executor, stateListener)
        am.spatializer.addOnHeadTrackerAvailableListener(executor, headTrackerListener)
        am.addOnModeChangedListener(executor, modeListener)
        am.addOnCommunicationDeviceChangedListener(executor, commDeviceListener)
      }
    }

    fun unregister() {
      val am = audioManager ?: return
      runCatching { am.spatializer.removeOnSpatializerStateChangedListener(stateListener) }
      runCatching { am.spatializer.removeOnHeadTrackerAvailableListener(headTrackerListener) }
      runCatching { am.removeOnModeChangedListener(modeListener) }
      runCatching { am.removeOnCommunicationDeviceChangedListener(commDeviceListener) }
    }
  }

  inner class JsBridge {
    @JavascriptInterface
    fun isActive(): Boolean = active.get()

    @JavascriptInterface
    fun onRemoteTrackCountChanged(count: Int) {
      val safeCount = count.coerceAtLeast(0)
      mainHandler.post {
        _remoteTrackCountState.intValue = safeCount
      }
    }

    @JavascriptInterface
    fun pushPcm(base64Pcm16: String, sampleRate: Int, channels: Int) {
      if (!running.get() || !active.get()) return
      if (sampleRate < 8000 || sampleRate > 96000) return
      if (channels != 1 && channels != 2 && channels != 6) return
      val bytes = try {
        Base64.decode(base64Pcm16, Base64.DEFAULT)
      } catch (_: Throwable) {
        return
      }
      if (bytes.size < channels * 2) return
      val packet = PcmPacket(bytes, sampleRate, channels)
      if (!queue.offer(packet)) {
        queue.poll()
        queue.offer(packet)
      }
    }
  }

  companion object {
    private const val LOG_TAG = "FlexHeadTrack"
    private const val GRACE_PERIOD_MS = 4000L
    private const val WATCHDOG_INTERVAL_MS = 700L
    const val JS_BRIDGE_NAME = "FlexHeadTrackingBridge"

    val JS_HOOK_SCRIPT: String = """
      (function() {
        if (window.__flexHeadTrackingInstalled || !window.$JS_BRIDGE_NAME) return;
        window.__flexHeadTrackingInstalled = true;

        var audioCtx = null;
        var merger = null;
        var processor = null;
        var silentGain = null;
        var lastBridgeActive = false;

        var knownElements = new Set();
        var localTrackIds = new Set();
        var trackNodes = new Map();
        var trackOrder = [];

        // 1. Отключаем аппаратный AEC при активном Head Tracking,
        // чтобы Chromium не переключал Android Audio HAL и шумодав наушников в VoIP/SCO режим разговора
        try {
          if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
            var origGetUserMedia = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
            navigator.mediaDevices.getUserMedia = function(constraints) {
              var bridgeActive = false;
              try { bridgeActive = !!window.$JS_BRIDGE_NAME.isActive(); } catch (_) {}
              var finalConstraints = constraints;
              if (bridgeActive && constraints && constraints.audio) {
                var cloned = Object.assign({}, constraints);
                var baseAudio = (typeof constraints.audio === 'object') ? Object.assign({}, constraints.audio) : {};
                baseAudio.echoCancellation = false;
                if (baseAudio.noiseSuppression === undefined) baseAudio.noiseSuppression = true;
                if (baseAudio.autoGainControl === undefined) baseAudio.autoGainControl = true;
                cloned.audio = baseAudio;
                finalConstraints = cloned;
              }
              return origGetUserMedia(finalConstraints).then(function(stream) {
                try {
                  var localTracks = stream.getAudioTracks();
                  for (var i = 0; i < localTracks.length; i++) {
                    localTrackIds.add(localTracks[i].id);
                  }
                } catch (_) {}
                return stream;
              });
            };
          }
        } catch (_) {}

        try {
          var origPlay = HTMLMediaElement.prototype.play;
          HTMLMediaElement.prototype.play = function() {
            knownElements.add(this);
            setTimeout(scanAndSync, 60);
            return origPlay.apply(this, arguments);
          };
        } catch (_) {}

        function bytesToBase64(bytes) {
          var binary = '';
          var chunk = 0x8000;
          for (var i = 0; i < bytes.length; i += chunk) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
          }
          return btoa(binary);
        }

        function floatToPcm16(v) {
          if (v > 0.85 || v < -0.85) {
            v = Math.tanh(v);
          }
          var s = Math.max(-1, Math.min(1, v));
          return s < 0 ? (s * 32768) : (s * 32767);
        }

        function computeAzimuths(count) {
          if (count <= 1) return [0];
          if (count === 2) return [-55, 55];
          if (count === 3) return [-75, 0, 75];
          if (count === 4) return [-95, -32, 32, 95];
          var angles = [];
          for (var i = 0; i < count; i++) {
            angles.push(-105 + (210 * i) / (count - 1));
          }
          return angles;
        }

        function azimuthTo51Gains(deg, isSolo) {
          if (isSolo) {
            return [0.20, 0.20, 0.88, 0.0, 0.0];
          }
          var a = Math.max(-110, Math.min(110, deg));
          var fl = 0.0, fr = 0.0, fc = 0.0, bl = 0.0, br = 0.0;
          var halfPi = Math.PI * 0.5;

          if (a <= -30) {
            var t = (a - (-110)) / 80.0;
            bl = Math.cos(t * halfPi);
            fl = Math.sin(t * halfPi);
          } else if (a <= 0) {
            var t = (a - (-30)) / 30.0;
            fl = Math.cos(t * halfPi);
            fc = Math.sin(t * halfPi);
          } else if (a <= 30) {
            var t = a / 30.0;
            fc = Math.cos(t * halfPi);
            fr = Math.sin(t * halfPi);
          } else {
            var t = (a - 30) / 80.0;
            fr = Math.cos(t * halfPi);
            br = Math.sin(t * halfPi);
          }
          return [fl, fr, fc, bl, br];
        }

        function syncElementVolumes(bridgeActive) {
          trackNodes.forEach(function(node) {
            try {
              if (node.el) node.el.volume = bridgeActive ? 0.0 : 1.0;
            } catch (_) {}
          });
        }

        function ensureAudioGraph() {
          if (audioCtx) {
            if (audioCtx.state === 'suspended') {
              audioCtx.resume().catch(function(){});
            }
            return true;
          }
          try {
            var AC = window.AudioContext || window.webkitAudioContext;
            audioCtx = new AC({ sampleRate: 48000 });
            merger = audioCtx.createChannelMerger(6);
            // 2048 сэмплов (~42.6 мс) снижают нагрузку на JS-мост в 2 раза и убирают микрозаикания
            processor = audioCtx.createScriptProcessor(2048, 6, 1);
            processor.channelCount = 6;
            processor.channelCountMode = 'explicit';
            processor.channelInterpretation = 'discrete';

            silentGain = audioCtx.createGain();
            silentGain.gain.value = 0.0;

            processor.onaudioprocess = function(e) {
              var bridgeActive = false;
              try { bridgeActive = !!window.$JS_BRIDGE_NAME.isActive(); } catch (_) {}

              if (bridgeActive !== lastBridgeActive) {
                lastBridgeActive = bridgeActive;
                syncElementVolumes(bridgeActive);
              }
              if (!bridgeActive || trackNodes.size === 0) return;

              var inBuf = e.inputBuffer;
              var frames = inBuf.length;
              var ch0 = inBuf.getChannelData(0);
              var ch1 = inBuf.getChannelData(1);
              var ch2 = inBuf.getChannelData(2);
              var ch4 = inBuf.getChannelData(4);
              var ch5 = inBuf.getChannelData(5);

              var count = trackNodes.size;
              var headroom = count > 1 ? (1.0 / Math.sqrt(1.0 + (count - 1) * 0.45)) : 1.0;

              var pcm16 = new Int16Array(frames * 6);
              var idx = 0;
              for (var i = 0; i < frames; i++) {
                pcm16[idx++] = floatToPcm16(ch0[i] * headroom);
                pcm16[idx++] = floatToPcm16(ch1[i] * headroom);
                pcm16[idx++] = floatToPcm16(ch2[i] * headroom);
                pcm16[idx++] = 0;
                pcm16[idx++] = floatToPcm16(ch4[i] * headroom);
                pcm16[idx++] = floatToPcm16(ch5[i] * headroom);
              }

              var u8 = new Uint8Array(pcm16.buffer);
              window.$JS_BRIDGE_NAME.pushPcm(bytesToBase64(u8), audioCtx.sampleRate, 6);
            };

            merger.connect(processor);
            processor.connect(silentGain);
            silentGain.connect(audioCtx.destination);
            return true;
          } catch (err) {
            return false;
          }
        }

        function attachTrack(track, el) {
          if (!ensureAudioGraph()) return false;
          try {
            var singleStream = new MediaStream([track]);
            var source = audioCtx.createMediaStreamSource(singleStream);
            var monoBus = audioCtx.createGain();
            monoBus.channelCount = 1;
            monoBus.channelCountMode = 'explicit';
            monoBus.channelInterpretation = 'speakers';

            var gFL = audioCtx.createGain();
            var gFR = audioCtx.createGain();
            var gFC = audioCtx.createGain();
            var gBL = audioCtx.createGain();
            var gBR = audioCtx.createGain();
            gFL.gain.value = 0;
            gFR.gain.value = 0;
            gFC.gain.value = 0;
            gBL.gain.value = 0;
            gBR.gain.value = 0;

            source.connect(monoBus);
            monoBus.connect(gFL); gFL.connect(merger, 0, 0);
            monoBus.connect(gFR); gFR.connect(merger, 0, 1);
            monoBus.connect(gFC); gFC.connect(merger, 0, 2);
            monoBus.connect(gBL); gBL.connect(merger, 0, 4);
            monoBus.connect(gBR); gBR.connect(merger, 0, 5);

            trackNodes.set(track.id, {
              track: track,
              el: el,
              source: source,
              monoBus: monoBus,
              gains: [gFL, gFR, gFC, gBL, gBR]
            });
            trackOrder.push(track.id);
            return true;
          } catch (_) {
            try { el.volume = 1.0; } catch (__) {}
            return false;
          }
        }

        function detachTrack(trackId) {
          var node = trackNodes.get(trackId);
          if (!node) return;
          try { node.source.disconnect(); } catch (_) {}
          try { node.monoBus.disconnect(); } catch (_) {}
          for (var i = 0; i < node.gains.length; i++) {
            try { node.gains[i].disconnect(); } catch (_) {}
          }
          trackNodes.delete(trackId);
          var pos = trackOrder.indexOf(trackId);
          if (pos !== -1) trackOrder.splice(pos, 1);
        }

        function rebalanceSpatialLayout() {
          var count = trackOrder.length;
          try { window.$JS_BRIDGE_NAME.onRemoteTrackCountChanged(count); } catch (_) {}
          if (count === 0 || !audioCtx) return;

          var angles = computeAzimuths(count);
          var now = audioCtx.currentTime;
          var isSolo = (count === 1);

          for (var i = 0; i < count; i++) {
            var node = trackNodes.get(trackOrder[i]);
            if (!node) continue;
            var gains = azimuthTo51Gains(angles[i], isSolo);
            for (var g = 0; g < 5; g++) {
              node.gains[g].gain.setTargetAtTime(gains[g], now, 0.05);
            }
          }
        }

        function scanAndSync() {
          var bridgeActive = false;
          try { bridgeActive = !!window.$JS_BRIDGE_NAME.isActive(); } catch (_) {}

          var candidateEls = new Set();
          var domEls = document.querySelectorAll('audio, video');
          for (var i = 0; i < domEls.length; i++) {
            candidateEls.add(domEls[i]);
          }
          knownElements.forEach(function(el) {
            if (el && !el.ended && el.srcObject) {
              candidateEls.add(el);
            } else {
              knownElements.delete(el);
            }
          });

          var liveTracks = new Map();
          candidateEls.forEach(function(el) {
            if (!el || el.muted) return;
            if (el.dataset && el.dataset.flexLocal === '1') return;
            var stream = el.srcObject;
            if (!stream || !stream.getAudioTracks) return;
            var tracks = stream.getAudioTracks();
            for (var t = 0; t < tracks.length; t++) {
              var tr = tracks[t];
              if (tr && tr.kind === 'audio' && tr.readyState === 'live' && !localTrackIds.has(tr.id)) {
                if (!liveTracks.has(tr.id)) {
                  liveTracks.set(tr.id, { track: tr, el: el });
                }
              }
            }
          });

          var layoutChanged = false;

          Array.from(trackNodes.keys()).forEach(function(id) {
            if (!liveTracks.has(id)) {
              detachTrack(id);
              layoutChanged = true;
            }
          });

          liveTracks.forEach(function(entry, id) {
            var existing = trackNodes.get(id);
            if (!existing) {
              if (attachTrack(entry.track, entry.el)) {
                layoutChanged = true;
              }
            } else {
              existing.el = entry.el;
            }
            try { entry.el.volume = bridgeActive ? 0.0 : 1.0; } catch (_) {}
          });

          if (bridgeActive !== lastBridgeActive) {
            lastBridgeActive = bridgeActive;
            syncElementVolumes(bridgeActive);
          }

          if (layoutChanged) {
            rebalanceSpatialLayout();
          }
        }

        setInterval(scanAndSync, 500);
        scanAndSync();
      })();
    """.trimIndent()
  }
}
