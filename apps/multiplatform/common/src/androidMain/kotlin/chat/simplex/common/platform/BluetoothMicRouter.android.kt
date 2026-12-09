package chat.simplex.common.platform

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger

object BluetoothMicAndroidCore {
  private const val PREFS_NAME = "flex_bt_mic_prefs"
  private const val KEY_ENABLED = "use_bt_headphones_mic"

  @Volatile private var appContext: Context? = null
  @Volatile private var previousAudioMode: Int? = null
  @Volatile private var activeRouting: Boolean = false
  private val activeSessionCount = AtomicInteger(0)

  @SuppressLint("PrivateApi")
  internal fun resolveContext(): Context {
    appContext?.let { return it }
    val app = Class.forName("android.app.ActivityThread")
      .getMethod("currentApplication")
      .invoke(null) as Context
    appContext = app.applicationContext
    return app.applicationContext
  }

  fun isEnabled(context: Context = resolveContext()): Boolean {
    val ctx = context.applicationContext
    appContext = ctx
    return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_ENABLED, false)
  }

  fun setEnabled(context: Context = resolveContext(), enabled: Boolean) {
    val ctx = context.applicationContext
    appContext = ctx
    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_ENABLED, enabled)
      .apply()
    if (!enabled) {
      forceRelease(ctx)
    }
  }

  /**
   * Находит подключённый Bluetooth-микрофон (приоритет: LE Audio BLE Headset -> Bluetooth SCO).
   */
  fun findBluetoothInputDevice(context: Context = resolveContext()): AudioDeviceInfo? {
    val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return null
    val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull()
      ?: return null

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }?.let { return it }
    }
    return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
  }

  /**
   * True, если тумблер включён И сейчас реально подключена Bluetooth-гарнитура с микрофоном.
   */
  fun shouldUseBluetoothMic(context: Context = resolveContext()): Boolean {
    if (!isEnabled(context)) return false
    val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return false

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val comm = runCatching { am.availableCommunicationDevices }.getOrNull().orEmpty()
      val hasCommBt = comm.any {
        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
      }
      if (hasCommBt) return true
    }
    return findBluetoothInputDevice(context) != null
  }

  /**
   * Активирует Bluetooth-микрофон (LE Audio или HFP SCO) перед стартом записи.
   * Возвращает true, если маршрут на Bluetooth-гарнитуру успешно активирован.
   */
  @Suppress("DEPRECATION")
  fun acquireForRecording(context: Context = resolveContext()): Boolean {
    val ctx = context.applicationContext
    appContext = ctx
    if (!isEnabled(ctx)) return false

    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val commDevices = runCatching { am.availableCommunicationDevices }.getOrNull().orEmpty()
      val target = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        ?: commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        ?: return false

      return synchronized(this) {
        if (activeSessionCount.get() == 0) {
          previousAudioMode = am.mode
        }
        val routed = runCatching {
          am.mode = AudioManager.MODE_IN_COMMUNICATION
          am.setCommunicationDevice(target)
        }.getOrDefault(false)

        if (routed) {
          activeSessionCount.incrementAndGet()
          activeRouting = true
          true
        } else {
          if (activeSessionCount.get() == 0) {
            previousAudioMode?.let { prev -> runCatching { am.mode = prev } }
            previousAudioMode = null
          }
          false
        }
      }
    } else {
      if (findBluetoothInputDevice(ctx) == null && !am.isBluetoothScoAvailableOffCall) {
        return false
      }
      return synchronized(this) {
        if (activeSessionCount.get() == 0) {
          previousAudioMode = am.mode
        }
        val routed = runCatching {
          am.mode = AudioManager.MODE_IN_COMMUNICATION
          am.startBluetoothSco()
          am.isBluetoothScoOn = true
          true
        }.getOrDefault(false)

        if (routed) {
          activeSessionCount.incrementAndGet()
          activeRouting = true
          true
        } else {
          if (activeSessionCount.get() == 0) {
            previousAudioMode?.let { prev -> runCatching { am.mode = prev } }
            previousAudioMode = null
          }
          false
        }
      }
    }
  }

  /**
   * Возвращает AudioSource для MediaRecorder / AudioRecord:
   * VOICE_COMMUNICATION при активном BT-маршруте, иначе defaultSource.
   */
  fun resolveAudioSource(defaultSource: Int, isBluetoothSessionActive: Boolean): Int {
    return if (isBluetoothSessionActive) {
      MediaRecorder.AudioSource.VOICE_COMMUNICATION
    } else {
      defaultSource
    }
  }

  /**
   * CameraX Recorder по умолчанию использует AudioSource.CAMCORDER (внутренний микрофон).
   * Через безопасную рефлексию переключает его на VOICE_COMMUNICATION, когда активен BT-микрофон.
   */
 fun applyToCameraXRecorderBuilder(
    recorderBuilder: Any,
    context: Context = resolveContext()
  ): Boolean {
    if (!shouldUseBluetoothMic(context)) return false

    // 1. Прямой метод, если присутствует в текущей версии CameraX
    val directOk = runCatching {
      val method = recorderBuilder.javaClass.getDeclaredMethod("setAudioSource", Int::class.javaPrimitiveType)
      method.isAccessible = true
      method.invoke(recorderBuilder, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
      true
    }.getOrDefault(false)
    if (directOk) return true

    // 2. CameraX 1.3–1.5: переключаем AudioSpec внутри mMediaSpecBuilder с CAMCORDER на VOICE_COMMUNICATION
    return runCatching {
      val mediaSpecField = recorderBuilder.javaClass.declaredFields.firstOrNull { field ->
        field.name == "mMediaSpecBuilder" || field.type.name.endsWith("MediaSpec\$Builder")
      } ?: return@runCatching false
      mediaSpecField.isAccessible = true
      val mediaSpecBuilder = mediaSpecField.get(recorderBuilder) ?: return@runCatching false

      val configureAudio = mediaSpecBuilder.javaClass.methods.firstOrNull { m ->
        m.name == "configureAudio" && m.parameterTypes.size == 1
      } ?: return@runCatching false

      val consumer = androidx.core.util.Consumer<Any> { audioSpecBuilder ->
        runCatching {
          val setSource = audioSpecBuilder.javaClass.methods.firstOrNull { m ->
            m.name == "setSource" && m.parameterTypes.size == 1 && m.parameterTypes[0] == Int::class.javaPrimitiveType
          }
          setSource?.invoke(audioSpecBuilder, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        }
      }
      configureAudio.invoke(mediaSpecBuilder, consumer)
      true
    }.getOrDefault(false)
  }

  /**
   * Освобождает Bluetooth-маршрут после остановки/отмены записи,
   * возвращая гарнитуру в обычный музыкальный режим (A2DP).
   */
  @Suppress("DEPRECATION")
  fun release(context: Context = resolveContext()) {
    val ctx = context.applicationContext
    synchronized(this) {
      if (activeSessionCount.get() <= 0) return
      if (activeSessionCount.decrementAndGet() > 0) return
      restoreAudioRouting(ctx)
    }
  }

  fun forceRelease(context: Context = resolveContext()) {
    val ctx = context.applicationContext
    synchronized(this) {
      activeSessionCount.set(0)
      if (!activeRouting) return
      restoreAudioRouting(ctx)
    }
  }

  @Suppress("DEPRECATION")
  private fun restoreAudioRouting(ctx: Context) {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    if (am != null) {
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          am.clearCommunicationDevice()
        } else {
          am.isBluetoothScoOn = false
          am.stopBluetoothSco()
        }
        previousAudioMode?.let { prev ->
          am.mode = prev
        }
      }
    }
    previousAudioMode = null
    activeRouting = false
  }
}

actual object BluetoothMicRouter {
  actual fun isEnabled(): Boolean = BluetoothMicAndroidCore.isEnabled()

  actual fun setEnabled(enabled: Boolean) {
    BluetoothMicAndroidCore.setEnabled(enabled = enabled)
  }
}
