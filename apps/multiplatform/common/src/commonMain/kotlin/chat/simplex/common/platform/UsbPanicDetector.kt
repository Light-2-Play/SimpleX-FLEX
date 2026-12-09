package chat.simplex.common.platform

import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Process
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

object UsbPanicAndroidCore {
  private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
  private const val PREFS_NAME = "flex_usb_panic_prefs"
  private const val KEY_ENABLED = "usb_panic_enabled"

  @Volatile private var appContext: Context? = null
  @Volatile private var shutdownHook: ((Context) -> Unit)? = null
  @Volatile private var isMonitoring = false
  @Volatile var isBlockedAtStartup: Boolean = false
    private set

  private val shuttingDown = AtomicBoolean(false)

  private val usbReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (!isEnabled(context)) return
      val action = intent.action ?: return
      val triggered = when (action) {
        ACTION_USB_STATE -> intent.getBooleanExtra("connected", false)
        UsbManager.ACTION_USB_DEVICE_ATTACHED,
        UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> true
        Intent.ACTION_BATTERY_CHANGED -> {
          val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
          (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
        }
        Intent.ACTION_POWER_CONNECTED -> isUsbConnected(context)
        else -> false
      }
      if (triggered) {
        forceShutdown(context, activity = null)
      }
    }
  }

  fun attachShutdownHook(hook: (Context) -> Unit) {
    shutdownHook = hook
  }

  fun isEnabled(context: Context): Boolean {
    val ctx = context.applicationContext
    val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.contains(KEY_ENABLED)) {
      return prefs.getBoolean(KEY_ENABLED, false)
    }
    // Миграция, если раньше флаг хранился в файле flex_settings_dir/usb_panic_state.txt
    val legacy = File(File(ctx.filesDir, "flex_settings_dir"), "usb_panic_state.txt")
    val legacyValue = runCatching { legacy.readText().trim() == "true" }.getOrDefault(false)
    prefs.edit().putBoolean(KEY_ENABLED, legacyValue).apply()
    return legacyValue
  }

  fun setEnabled(context: Context, enabled: Boolean) {
    val ctx = context.applicationContext
    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_ENABLED, enabled)
      .commit() // commit() синхронно, чтобы состояние не потерялось при мгновенном Shutdown

    if (enabled) {
      startMonitoring(ctx)
      if (isUsbConnected(ctx)) {
        forceShutdown(ctx, activity = null)
      }
    } else {
      stopMonitoring(ctx)
    }
  }

  /**
   * Проверяет текущее физическое подключение USB (ПК / данные / USB-порт / OTG).
   * Если нужно срабатывать вообще на ЛЮБОЙ кабель (включая сетевой блок питания AC),
   * добавь в проверку: (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0.
   */
  fun isUsbConnected(context: Context): Boolean {
    val ctx = context.applicationContext

    // 1. Sticky-статус USB-контроллера (ПК, ADB, MTP, forensic-боксы)
    val usbState = runCatching {
      ctx.registerReceiver(null, IntentFilter(ACTION_USB_STATE))
    }.getOrNull()
    if (usbState?.getBooleanExtra("connected", false) == true) {
      return true
    }

    // 2. Sticky-статус питания именно по шине USB
    val battery = runCatching {
      ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
    if ((plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0) {
      return true
    }

    // 3. Подключённые USB OTG / Host устройства или аксессуары
    val usbManager = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager
    val hasDevices = runCatching { !usbManager?.deviceList.isNullOrEmpty() }.getOrDefault(false)
    val hasAccessories = runCatching { !usbManager?.accessoryList.isNullOrEmpty() }.getOrDefault(false)
    return hasDevices || hasAccessories
  }

  /**
   * Вызывать самым первым шагом в SimplexApp.onCreate() и в Service.onStartCommand().
   * Возвращает true, если запуск нужно полностью заблокировать.
   */
  fun shouldBlockStartup(context: Context): Boolean {
    val ctx = context.applicationContext
    appContext = ctx
    val blocked = isEnabled(ctx) && isUsbConnected(ctx)
    isBlockedAtStartup = blocked
    return blocked
  }

  /**
   * Вызывать в самом начале MainActivity.onCreate() и onResume().
   * Если USB подключён — мгновенно закрывает задачу и убивает процесс.
   */
  fun enforceInActivity(activity: Activity): Boolean {
    if (isEnabled(activity) && isUsbConnected(activity)) {
      forceShutdown(activity, activity)
      return true
    }
    return false
  }

  fun startMonitoring(context: Context) {
    val ctx = context.applicationContext
    appContext = ctx
    if (!isEnabled(ctx)) return

    if (isUsbConnected(ctx)) {
      forceShutdown(ctx, activity = null)
      return
    }

    if (isMonitoring) return
    val filter = IntentFilter().apply {
      addAction(ACTION_USB_STATE)
      addAction(Intent.ACTION_POWER_CONNECTED)
      addAction(Intent.ACTION_BATTERY_CHANGED)
      addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
      addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
    }
    runCatching {
      ContextCompat.registerReceiver(ctx, usbReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
      isMonitoring = true
    }
  }

  fun stopMonitoring(context: Context) {
    val ctx = context.applicationContext
    if (!isMonitoring) return
    runCatching { ctx.unregisterReceiver(usbReceiver) }
    isMonitoring = false
  }

  fun forceShutdown(context: Context, activity: Activity? = null) {
    if (!shuttingDown.compareAndSet(false, true)) return
    val ctx = context.applicationContext

    // 1. Останавливаем ресивер, чтобы не ловить повторные события
    stopMonitoring(ctx)

    // 2. Вызываем штатный Shutdown SimpleX (остановка ядра + Foreground-сервисов + SingBox)
    runCatching { shutdownHook?.invoke(ctx) }

    // 3. Убираем все уведомления (чтобы сервис не держал процесс)
    runCatching { NotificationManagerCompat.from(ctx).cancelAll() }

    // 4. Завершаем текущую Activity и удаляем ВСЕ задачи приложения из Recents
    //    (именно это не даёт Android автоматически пересоздать экран после убийства процесса)
    runCatching { activity?.finishAndRemoveTask() }
    runCatching { activity?.finishAffinity() }
    runCatching {
      val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      am?.appTasks?.forEach { task ->
        runCatching { task.finishAndRemoveTask() }
      }
    }

    // 5. Жёстко завершаем процесс
    Process.killProcess(Process.myPid())
    exitProcess(0)
  }
}
