package chat.simplex.common.platform

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object UsbPanicAndroidCore {
  private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
  private const val PREFS_NAME = "flex_usb_panic_prefs"
  private const val KEY_ENABLED = "usb_panic_enabled"

  // Старые хранилища для автоматической миграции, чтобы настройка не сбросилась
  private const val LEGACY_PREFS_NAME = "flex_security_prefs"
  private const val LEGACY_KEY_ENABLED = "panic_on_usb"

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
        ACTION_USB_STATE ->
          intent.getBooleanExtra("connected", false) ||
            intent.getBooleanExtra("host_connected", false)
        UsbManager.ACTION_USB_DEVICE_ATTACHED,
        UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> true
        Intent.ACTION_BATTERY_CHANGED -> {
          val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
          (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
        }
        Intent.ACTION_POWER_CONNECTED -> isUsbConnected(context)
        else -> false
      }
      if (triggered || isUsbConnected(context)) {
        forceShutdown(context, activity = null, deferKill = false)
      }
    }
  }

  @SuppressLint("PrivateApi")
  internal fun resolveContext(): Context {
    appContext?.let { return it }
    val app = Class.forName("android.app.ActivityThread")
      .getMethod("currentApplication")
      .invoke(null) as Context
    appContext = app.applicationContext
    return app.applicationContext
  }

  fun attachShutdownHook(hook: (Context) -> Unit) {
    shutdownHook = hook
  }

  fun isEnabled(context: Context): Boolean {
    val ctx = context.applicationContext
    appContext = ctx
    val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.contains(KEY_ENABLED)) {
      return prefs.getBoolean(KEY_ENABLED, false)
    }

    // Однократная миграция из старого UsbPanicDetector / FlexLocalPrefs
    val legacyPrefs = ctx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
    val legacyFromPrefs = legacyPrefs.getBoolean(LEGACY_KEY_ENABLED, false)
    val legacyFile = File(File(ctx.filesDir, "flex_settings_dir"), "usb_panic_state.txt")
    val legacyFromFile = runCatching { legacyFile.readText().trim() == "true" }.getOrDefault(false)
    val migrated = legacyFromPrefs || legacyFromFile

    prefs.edit().putBoolean(KEY_ENABLED, migrated).commit()
    return migrated
  }

  fun setEnabled(context: Context, enabled: Boolean) {
    val ctx = context.applicationContext
    appContext = ctx
    // commit() синхронно, чтобы флаг точно сохранился на диск до возможного Shutdown
    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_ENABLED, enabled)
      .commit()

    if (enabled) {
      startMonitoring(ctx)
      if (isUsbConnected(ctx)) {
        forceShutdown(ctx, activity = null, deferKill = false)
      }
    } else {
      stopMonitoring(ctx)
    }
  }

  /**
   * Проверяет физическое подключение USB (ПК / ADB / MTP / USB-порт / OTG).
   * На современных Pixel при подключении к USB-C PD порту ноутбука BatteryManager
   * может отдавать AC, поэтому проверяем и USB_STATE (connected / host_connected), и UsbManager.
   */
  fun isUsbConnected(context: Context): Boolean {
    val ctx = context.applicationContext

    // 1. Sticky-состояние USB-контроллера (ПК, данные, OTG-хост)
    val usbState = runCatching {
      ctx.registerReceiver(null, IntentFilter(ACTION_USB_STATE))
    }.getOrNull()
    if (
      usbState?.getBooleanExtra("connected", false) == true ||
      usbState?.getBooleanExtra("host_connected", false) == true
    ) {
      return true
    }

    // 2. Sticky-статус питания по линии USB
    val battery = runCatching {
      ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
    if ((plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0) {
      return true
    }

    // 3. Подключённые USB OTG устройства или аксессуары
    val usbManager = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager
    val hasDevices = runCatching { !usbManager?.deviceList.isNullOrEmpty() }.getOrDefault(false)
    val hasAccessories = runCatching { !usbManager?.accessoryList.isNullOrEmpty() }.getOrDefault(false)
    return hasDevices || hasAccessories
  }

  /**
   * Вызывать самым первым шагом в SimplexApp.onCreate() и SimplexService.onStartCommand().
   */
  fun shouldBlockStartup(context: Context): Boolean {
    val ctx = context.applicationContext
    appContext = ctx
    val blocked = isEnabled(ctx) && isUsbConnected(ctx)
    isBlockedAtStartup = blocked
    return blocked
  }

  /**
   * Вызывать в самом начале MainActivity.onCreate(), onResume() и onNewIntent().
   * Если USB подключён — мгновенно убирает задачу из Recents и завершает процесс.
   */
  fun enforceInActivity(activity: Activity): Boolean {
    if (isEnabled(activity) && isUsbConnected(activity)) {
      forceShutdown(activity, activity = activity, deferKill = true)
      return true
    }
    return false
  }

  fun startMonitoring(context: Context) {
    val ctx = context.applicationContext
    appContext = ctx
    if (!isEnabled(ctx)) return

    if (isUsbConnected(ctx)) {
      forceShutdown(ctx, activity = null, deferKill = false)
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

  fun forceShutdown(
    context: Context,
    activity: Activity? = null,
    deferKill: Boolean = false
  ) {
    if (!shuttingDown.compareAndSet(false, true)) return
    val ctx = context.applicationContext

    // 1. Отключаем ресивер
    stopMonitoring(ctx)

    // 2. Выполняем штатную остановку сервисов и воркеров (как в AppShutdownItem)
    runCatching { shutdownHook?.invoke(ctx) }

    // 3. Сносим все уведомления
    runCatching { NotificationManagerCompat.from(ctx).cancelAll() }

    // 4. Полностью убираем Activity и задачи из Recents, чтобы Android не пересоздавал окно
    runCatching { activity?.finishAndRemoveTask() }
    runCatching { activity?.finishAffinity() }
    runCatching {
      val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      am?.appTasks?.forEach { task ->
        runCatching { task.finishAndRemoveTask() }
      }
    }

    val killNow = {
      Process.killProcess(Process.myPid())
      Runtime.getRuntime().exit(0)
    }

    // При блокировке прямо в Activity.onCreate() даём 60 мс, чтобы finishAndRemoveTask()
    // чисто закрыл транзакцию запуска без повторных попыток запуска от ActivityTaskManager
    if (deferKill && activity != null) {
      Handler(Looper.getMainLooper()).postDelayed(killNow, 60L)
    } else {
      killNow()
    }
  }
}

actual object UsbPanicDetector {
  actual fun isEnabled(): Boolean =
    UsbPanicAndroidCore.isEnabled(UsbPanicAndroidCore.resolveContext())

  actual fun setEnabled(enabled: Boolean) {
    UsbPanicAndroidCore.setEnabled(UsbPanicAndroidCore.resolveContext(), enabled)
  }

  actual fun startMonitoring() {
    UsbPanicAndroidCore.startMonitoring(UsbPanicAndroidCore.resolveContext())
  }
}
