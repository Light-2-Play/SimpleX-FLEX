package chat.simplex.common.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Spatializer
import android.os.Build
import android.os.Process
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.runtime.State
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
    refreshAvailability()
    return _headTrackerAvailableState.value
  }

  internal fun canSpatialize51(sp: Spatializer, sampleRate: Int): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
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

/**
 * Нативный 5.1 PCM AudioTrack с привязкой к системному Android Spatializer + Bluetooth Head Tracker.
 * Голос собеседника подаётся в центральный канал (Front Center) + лёгкая стерео-подложка FL/FR.
 */
class WebRtcHeadTrackingSession(
  private val context: Context,
  private val onRouteChanged: ((headTrackingActive: Boolean) -> Unit)? = null
) {
  private class PcmPacket(
    val pcm16: ByteArray,
    val sampleRate: Int,
    val channels: Int
  )

  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
  private val queue = ArrayBlockingQueue<PcmPacket>(6)
  private val running = AtomicBoolean(false)
  private val active = AtomicBoolean(false)

  private var playbackThread: Thread? = null
  private var stateListener: Spatializer.OnSpatializerStateChangedListener? = null
  private var headTrackerListener: Spatializer.OnHeadTrackerAvailableListener? = null

  val isActive: Boolean
    get() = active.get()

  fun start() {
    if (!WebRtcHeadTracking.enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      active.set(false)
      return
    }
    if (!running.compareAndSet(false, true)) return

    registerSpatializerListeners()
    reevaluateState()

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
    unregisterSpatializerListeners()
    queue.clear()
    playbackThread?.interrupt()
    playbackThread = null
  }

  fun attachToWebView(webView: WebView) {
    webView.addJavascriptInterface(JsBridge(), JS_BRIDGE_NAME)
  }

  fun injectIntoWebView(webView: WebView) {
    if (!WebRtcHeadTracking.enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    webView.evaluateJavascript(JS_HOOK_SCRIPT, null)
  }

  private fun reevaluateState() {
    val nowActive = WebRtcHeadTracking.shouldUseForCall()
    val prev = active.getAndSet(nowActive)
    if (nowActive) {
      // Удерживаем A2DP / LE Audio для работы Spatializer + HID Head Tracking
      runCatching {
        if (audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION) {
          audioManager.mode = AudioManager.MODE_NORMAL
        }
      }
    } else {
      queue.clear()
    }
    if (prev != nowActive) {
      onRouteChanged?.invoke(nowActive)
    }
  }

  private fun registerSpatializerListeners() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val sp = audioManager?.spatializer ?: return
    val executor = context.mainExecutor

    val sListener = object : Spatializer.OnSpatializerStateChangedListener {
      override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) {
        reevaluateState()
      }

      override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) {
        reevaluateState()
      }
    }
    val hListener = Spatializer.OnHeadTrackerAvailableListener { _, _ ->
      reevaluateState()
    }

    stateListener = sListener
    headTrackerListener = hListener
    runCatching {
      sp.addOnSpatializerStateChangedListener(executor, sListener)
      sp.addOnHeadTrackerAvailableListener(executor, hListener)
    }
  }

  private fun unregisterSpatializerListeners() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val sp = audioManager?.spatializer ?: return
    stateListener?.let { runCatching { sp.removeOnSpatializerStateChangedListener(it) } }
    headTrackerListener?.let { runCatching { sp.removeOnHeadTrackerAvailableListener(it) } }
    stateListener = null
    headTrackerListener = null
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

        if (track == null || currentSampleRate != packet.sampleRate) {
          releaseTrack(track)
          track = createSpatialTrack(packet.sampleRate)
          currentSampleRate = packet.sampleRate
          if (track == null) continue
        }

        val inCh = packet.channels.coerceIn(1, 2)
        val totalInShorts = packet.pcm16.size / 2
        val frames = totalInShorts / inCh
        if (frames <= 0) continue

        val neededOut = frames * 6
        if (outShorts.size < neededOut) {
          outShorts = ShortArray(neededOut)
        }

        val inBuf = ByteBuffer.wrap(packet.pcm16)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asShortBuffer()

        // CHANNEL_OUT_5POINT1 порядок каналов: [0]=FL, [1]=FR, [2]=FC, [3]=LFE, [4]=BL, [5]=BR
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

        track.write(outShorts, 0, neededOut, AudioTrack.WRITE_BLOCKING)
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
        .setBufferSizeInBytes(minBuf * 2)
        .setTransferMode(AudioTrack.MODE_STREAM)
        // PERFORMANCE_MODE_NONE нужен, чтобы HAL направил трек в Spatializer output mix, а не в обходной FastMixer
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

  inner class JsBridge {
    @JavascriptInterface
    fun isActive(): Boolean = active.get()

    @JavascriptInterface
    fun pushPcm(base64Pcm16: String, sampleRate: Int, channels: Int) {
      if (!running.get() || !active.get()) return
      if (sampleRate < 8000 || sampleRate > 96000) return
      val bytes = try {
        Base64.decode(base64Pcm16, Base64.DEFAULT)
      } catch (_: Throwable) {
        return
      }
      if (bytes.size < 4) return
      val packet = PcmPacket(bytes, sampleRate, channels)
      if (!queue.offer(packet)) {
        queue.poll()
        queue.offer(packet)
      }
    }
  }

  companion object {
    const val JS_BRIDGE_NAME = "FlexHeadTrackingBridge"

    val JS_HOOK_SCRIPT: String = """
      (function() {
        if (window.__flexHeadTrackingInstalled || !window.$JS_BRIDGE_NAME) return;
        window.__flexHeadTrackingInstalled = true;

        var audioCtx = null;
        var activePipelines = new WeakMap();

        function bytesToBase64(bytes) {
          var binary = '';
          var chunk = 0x8000;
          for (var i = 0; i < bytes.length; i += chunk) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
          }
          return btoa(binary);
        }

        function attachMediaElement(el) {
          if (!el || activePipelines.has(el)) return;
          var stream = el.srcObject;
          if (!stream || !stream.getAudioTracks || stream.getAudioTracks().length === 0) return;

          // Не перехватываем локальное превью камеры (у него обычно muted === true по умолчанию)
          if (el.dataset && el.dataset.flexLocal === '1') return;

          var state = { attached: true, lastActive: false };
          activePipelines.set(el, state);

          try {
            if (!audioCtx) {
              var AC = window.AudioContext || window.webkitAudioContext;
              audioCtx = new AC({ sampleRate: 48000 });
            }
            if (audioCtx.state === 'suspended') {
              audioCtx.resume().catch(function(){});
            }

            var source = audioCtx.createMediaStreamSource(stream);
            var processor = audioCtx.createScriptProcessor(1024, 1, 1);
            var silentGain = audioCtx.createGain();
            silentGain.gain.value = 0.0;

            processor.onaudioprocess = function(e) {
              var bridgeActive = false;
              try { bridgeActive = !!window.$JS_BRIDGE_NAME.isActive(); } catch (_) {}

              if (bridgeActive !== state.lastActive) {
                state.lastActive = bridgeActive;
                el.volume = bridgeActive ? 0.0 : 1.0;
              }
              if (!bridgeActive) return;

              var input = e.inputBuffer.getChannelData(0);
              var pcm16 = new Int16Array(input.length);
              for (var i = 0; i < input.length; i++) {
                var s = Math.max(-1, Math.min(1, input[i]));
                pcm16[i] = s < 0 ? (s * 32768) : (s * 32767);
              }
              var u8 = new Uint8Array(pcm16.buffer);
              window.$JS_BRIDGE_NAME.pushPcm(bytesToBase64(u8), audioCtx.sampleRate, 1);
            };

            source.connect(processor);
            processor.connect(silentGain);
            silentGain.connect(audioCtx.destination);
          } catch (err) {
            el.volume = 1.0;
          }
        }

        function scanMediaElements() {
          var els = document.querySelectorAll('audio, video');
          for (var i = 0; i < els.length; i++) {
            var el = els[i];
            if (el.srcObject && el.srcObject.getAudioTracks && el.srcObject.getAudioTracks().length > 0 && !el.muted) {
              attachMediaElement(el);
            }
          }
        }

        setInterval(scanMediaElements, 700);
        scanMediaElements();
      })();
    """.trimIndent()
  }
}
