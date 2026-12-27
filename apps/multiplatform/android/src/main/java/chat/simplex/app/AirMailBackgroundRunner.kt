package chat.simplex.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chat.simplex.common.model.ChatModel
import chat.simplex.common.model.NotificationPreviewMode
import chat.simplex.common.platform.UsbPanicAndroidCore
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailIncomingNotification
import chat.simplex.p2p.mail.AirMailManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * WorkManager safety-net worker:
 * 1) Runs every 15 min when AirMessage Mail is configured (survives service restarts & deep Doze).
 * 2) Triggered immediately on NetworkType.CONNECTED whenever the persistent outbox has unsent mail.
 */
class AirMailSyncWorker(
  context: Context,
  params: WorkerParameters
) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    if (UsbPanicAndroidCore.shouldBlockStartup(applicationContext)) {
      return Result.success()
    }
    AirMailBackgroundRunner.startInService(applicationContext)
    if (AirMailManager.currentAccount() == null) {
      return Result.success()
    }
    AirMailManager.syncAndFlushBackground(forceOutbox = false)
    return Result.success()
  }
}

/**
 * Connects AirMessage Mail background receive & send to the persistent Android SimpleX Chat Service,
 * keeping sync alive through Android Doze via WakeLock-guarded I/O, AlarmManager heartbeats,
 * ConnectivityManager reconnect triggers, and WorkManager outbox/periodic fallbacks.
 */
object AirMailBackgroundRunner {
  private const val TAG = "AirMailBgRunner"
  private const val CHANNEL_ID = "airmessage_mail_messages"
  private const val CHANNEL_NAME = "AirMessage Mail"
  private const val NTF_ID_BASE = 884_000
  private const val ALARM_REQ_CODE = 884_901

  private const val PERIODIC_WORK_NAME = "AirMailPeriodicBgSync"
  private const val OUTBOX_WORK_NAME = "AirMailOutboxFlushWhenConnected"

  private const val BG_ALARM_OUTBOX_MS = 45_000L
  private const val BG_ALARM_ACTIVE_MS = 90_000L
  private const val BG_ALARM_IDLE_MS = 180_000L

  const val ACTION_OPEN_AIRMAIL_CHAT = "chat.simplex.app.OPEN_AIRMAIL_CHAT"
  const val EXTRA_AIRMAIL_SESSION_ID = "airmail_session_id"

  private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
  private val initialized = AtomicBoolean(false)
    private val coldStartSynced = AtomicBoolean(false)
  private val networkCallbackRegistered = AtomicBoolean(false)
  private val alarmReceiverRegistered = AtomicBoolean(false)

  @Volatile private var savedAppCtx: Context? = null
  @Volatile private var uiForeground = false
  @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
  @Volatile private var alarmReceiver: BroadcastReceiver? = null

  private fun alarmAction(appCtx: Context): String = "${appCtx.packageName}.AIRMAIL_BG_HEARTBEAT"

    fun startInService(context: Context) {
    val appCtx = context.applicationContext
    savedAppCtx = appCtx
    runCatching {
      ensureChannel(appCtx)

      if (initialized.compareAndSet(false, true)) {
        AirMailManager.setAppInForeground(uiForeground)
        AirMailManager.setWakeLockAcquirer { tag, timeoutMs ->
          acquirePartialWakeLock(appCtx, tag, timeoutMs)
        }
        AirMailManager.setOutboxChangedListener { hasPending ->
          if (hasPending) {
            enqueueOutboxFlushWhenConnected(appCtx)
            if (!uiForeground) {
              scheduleNextBackgroundAlarm(appCtx)
            }
          }
        }
        AirMailManager.setIncomingNotificationListener { ntf ->
          showIncomingNotification(appCtx, ntf)
        }
        AirMailManager.setSessionOpenedListener { sid ->
          cancelNotification(appCtx, sid)
        }

        bgScope.launch {
          AirMailManager.configuredFlow.collectLatest { configured ->
            if (configured) {
              schedulePeriodicWorkManagerFallback(appCtx)
              if (!uiForeground) {
                scheduleNextBackgroundAlarm(appCtx)
              }
            } else {
              cancelBackgroundAlarm(appCtx)
              runCatching { appCtx.getWorkManagerInstance().cancelUniqueWork(PERIODIC_WORK_NAME) }
            }
          }
        }
      }

      registerNetworkCallback(appCtx)
      registerAlarmReceiver(appCtx)

      // Загрузка JSON с диска и запуск поллинга строго в фоновом потоке, чтобы не тормозить и не ронять старт UI
      bgScope.launch {
        runCatching {
          AirMailManager.ensureLoaded()
          if (ChatModel.chatRunning.value == true) {
            runCatching { AirMailBridge.ensureBridgeStarted() }
          }
          AirMailManager.ensurePollingStarted()

          if (AirMailManager.currentAccount() != null) {
            schedulePeriodicWorkManagerFallback(appCtx)
            if (!uiForeground) {
              scheduleNextBackgroundAlarm(appCtx)
            }
            if (AirMailManager.hasPendingOutbox()) {
              enqueueOutboxFlushWhenConnected(appCtx)
            }
          }
        }.onFailure { e ->
          Log.w(TAG, "AirMail async init error: ${e.message}")
        }
      }
    }.onFailure { e ->
      Log.w(TAG, "AirMailBackgroundRunner start error: ${e.message}")
    }
  }

  /**
   * Однократный страховочный синк AirMessage Mail после перезапуска приложения.
   * Если SingBox автовосстанавливается, а почта настроена через SOCKS5 — ждёт до 12 сек поднятия туннеля.
   */
  fun triggerStartupSync(context: Context) {
    val appCtx = context.applicationContext
    startInService(appCtx)
    if (!coldStartSynced.compareAndSet(false, true)) return

    bgScope.launch {
      runCatching {
        delay(2_000L)
        AirMailManager.ensureLoaded()
        val acc = AirMailManager.currentAccount() ?: return@launch

        if (acc.useSocksProxy && SingBoxService.wasEnabled(appCtx) && !SingBoxService.isRunning) {
          var waitedMs = 0L
          while (waitedMs < 12_000L && !SingBoxService.isRunning) {
            delay(500L)
            waitedMs += 500L
          }
          // Если SingBox успел подняться — onVerifiedConnected уже запустил синк, не дублируем
          if (SingBoxService.isRunning) return@launch
        }

        AirMailManager.syncAndFlushBackground(forceOutbox = false)
      }.onFailure { e ->
        Log.w(TAG, "Startup AirMail sync error: ${e.message}")
      }
    }
  }


  /**
   * Executes one full background outbox flush + IMAP poll cycle under a WakeLock.
   */
  fun runSingleBackgroundSync(context: Context): Int {
    val appCtx = context.applicationContext
    startInService(appCtx)
    if (AirMailManager.currentAccount() == null) return 0

    val release = acquirePartialWakeLock(appCtx, "SingleBgSync", 90_000L)
    return try {
      runBlocking { AirMailManager.syncAndFlushBackground(forceOutbox = false).second }
    } catch (e: Exception) {
      Log.w(TAG, "Background sync failed: ${e.message}")
      0
    } finally {
      release?.invoke()
    }
  }

  fun onUiForeground(context: Context) {
    val appCtx = context.applicationContext
    savedAppCtx = appCtx
    uiForeground = true
    startInService(appCtx)
    cancelBackgroundAlarm(appCtx)
    AirMailManager.setAppInForeground(true)
  }

  fun onUiBackground() {
    uiForeground = false
    AirMailManager.setAppInForeground(false)
    val appCtx = savedAppCtx ?: return
    if (AirMailManager.currentAccount() != null) {
      schedulePeriodicWorkManagerFallback(appCtx)
      scheduleNextBackgroundAlarm(appCtx)
      if (AirMailManager.hasPendingOutbox()) {
        enqueueOutboxFlushWhenConnected(appCtx)
      }
    }
  }

  fun onServiceDestroyed(context: Context) {
    val appCtx = context.applicationContext
    cancelBackgroundAlarm(appCtx)
    val cb = networkCallback
    if (cb != null && networkCallbackRegistered.compareAndSet(true, false)) {
      runCatching {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.unregisterNetworkCallback(cb)
      }
      networkCallback = null
    }
    val rec = alarmReceiver
    if (rec != null && alarmReceiverRegistered.compareAndSet(true, false)) {
      runCatching { appCtx.unregisterReceiver(rec) }
      alarmReceiver = null
    }
    if (!uiForeground) {
      AirMailManager.stopPolling()
    }
  }

  fun cancelNotification(context: Context, sessionId: String) {
    runCatching {
      NotificationManagerCompat.from(context.applicationContext).cancel(notificationIdFor(sessionId))
    }
  }

  private fun acquirePartialWakeLock(appCtx: Context, tag: String, timeoutMs: Long): (() -> Unit)? {
    return runCatching {
      val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
      val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleX:$tag").apply {
        setReferenceCounted(false)
        acquire(timeoutMs.coerceIn(5_000L, 180_000L))
      }
      val released = AtomicBoolean(false)
      val releaseFn: () -> Unit = {
        if (released.compareAndSet(false, true)) {
          runCatching { if (wl.isHeld) wl.release() }
        }
      }
      releaseFn
    }.getOrNull()
  }

  private fun registerAlarmReceiver(appCtx: Context) {
    if (!alarmReceiverRegistered.compareAndSet(false, true)) return
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent?) {
        if (UsbPanicAndroidCore.shouldBlockStartup(appCtx)) return
        if (AirMailManager.currentAccount() == null) return

        // Acquire WakeLock synchronously before leaving onReceive so CPU cannot sleep before coroutine starts
        val release = acquirePartialWakeLock(appCtx, "AirMailAlarmTick", 75_000L)
        val pendingResult = goAsync()
        bgScope.launch {
          try {
            AirMailManager.syncAndFlushBackground(forceOutbox = false)
          } catch (e: Exception) {
            Log.w(TAG, "Alarm heartbeat sync error: ${e.message}")
          } finally {
            if (!uiForeground && AirMailManager.currentAccount() != null) {
              scheduleNextBackgroundAlarm(appCtx)
            }
            release?.invoke()
            runCatching { pendingResult.finish() }
          }
        }
      }
    }
    runCatching {
      val filter = IntentFilter(alarmAction(appCtx))
      ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
      alarmReceiver = receiver
    }.onFailure {
      alarmReceiverRegistered.set(false)
    }
  }

  private fun buildAlarmPendingIntent(appCtx: Context): PendingIntent {
    val intent = Intent(alarmAction(appCtx)).setPackage(appCtx.packageName)
    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    } else {
      PendingIntent.FLAG_UPDATE_CURRENT
    }
    return PendingIntent.getBroadcast(appCtx, ALARM_REQ_CODE, intent, flags)
  }

  private fun scheduleNextBackgroundAlarm(appCtx: Context) {
    if (uiForeground || AirMailManager.currentAccount() == null) return
    runCatching {
      val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
      val delayMs = when {
        AirMailManager.hasPendingOutbox() -> BG_ALARM_OUTBOX_MS
        AirMailManager.isRecentlyActive() -> BG_ALARM_ACTIVE_MS
        else -> BG_ALARM_IDLE_MS
      }
      val triggerAt = SystemClock.elapsedRealtime() + delayMs
      val pi = buildAlarmPendingIntent(appCtx)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
      } else {
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
      }
    }
  }

  private fun cancelBackgroundAlarm(appCtx: Context) {
    runCatching {
      val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
      am.cancel(buildAlarmPendingIntent(appCtx))
    }
  }

     private fun schedulePeriodicWorkManagerFallback(appCtx: Context) {
    runCatching {
      val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()
      val req = PeriodicWorkRequestBuilder<AirMailSyncWorker>(15, TimeUnit.MINUTES)
        .setConstraints(constraints)
        .build()
      appCtx.getWorkManagerInstance().enqueueUniquePeriodicWork(
        PERIODIC_WORK_NAME,
        ExistingPeriodicWorkPolicy.KEEP,
        req
      )
    }
  }

  private fun enqueueOutboxFlushWhenConnected(appCtx: Context) {
    runCatching {
      val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()
      val req = OneTimeWorkRequestBuilder<AirMailSyncWorker>()
        .setConstraints(constraints)
        .build()
      appCtx.getWorkManagerInstance().enqueueUniqueWork(
        OUTBOX_WORK_NAME,
        ExistingWorkPolicy.REPLACE,
        req
      )
    }
  }



  private fun registerNetworkCallback(appCtx: Context) {
    if (!networkCallbackRegistered.compareAndSet(false, true)) return
    runCatching {
      val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
      val req = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
      val cb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          if (AirMailManager.currentAccount() != null) {
            AirMailManager.ensurePollingStarted()
            AirMailManager.triggerBackgroundSyncAsync(forceOutbox = false)
          }
        }
      }
      networkCallback = cb
      cm.registerNetworkCallback(req, cb)
    }.onFailure {
      networkCallbackRegistered.set(false)
    }
  }

  private fun ensureChannel(appCtx: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    if (nm.getNotificationChannel(CHANNEL_ID) != null) return
    val channel = NotificationChannel(
      CHANNEL_ID,
      CHANNEL_NAME,
      NotificationManager.IMPORTANCE_HIGH
    ).apply {
      description = "End-to-end encrypted messages and files received via AirMessage Mail"
      enableVibration(true)
    }
    nm.createNotificationChannel(channel)
  }

  private fun showIncomingNotification(appCtx: Context, ntf: AirMailIncomingNotification) {
    ensureChannel(appCtx)

    val previewMode = runCatching { ChatModel.notificationPreviewMode.value }
      .getOrDefault(NotificationPreviewMode.MESSAGE)

    val (title, text) = when (previewMode) {
      NotificationPreviewMode.MESSAGE ->
        ntf.senderName to ntf.previewText.ifBlank { "New encrypted message" }
      NotificationPreviewMode.CONTACT ->
        ntf.senderName to "New AirMessage Mail"
      NotificationPreviewMode.HIDDEN ->
        "AirMessage Mail" to "New encrypted message"
    }

    val openIntent = Intent(appCtx, MainActivity::class.java).apply {
      action = ACTION_OPEN_AIRMAIL_CHAT
      putExtra(EXTRA_AIRMAIL_SESSION_ID, ntf.sessionId)
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    } else {
      PendingIntent.FLAG_UPDATE_CURRENT
    }
    val pendingIntent = PendingIntent.getActivity(
      appCtx,
      notificationIdFor(ntf.sessionId),
      openIntent,
      piFlags
    )

    val smallIconRes = resolveSmallIcon(appCtx)
    val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
      .setSmallIcon(smallIconRes)
      .setContentTitle(title)
      .setContentText(text)
      .setStyle(NotificationCompat.BigTextStyle().bigText(text))
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setAutoCancel(true)
      .setWhen(ntf.sentAtMs)
      .setNumber(ntf.unreadCount)
      .setContentIntent(pendingIntent)

    runCatching {
      NotificationManagerCompat.from(appCtx).notify(notificationIdFor(ntf.sessionId), builder.build())
    }.onFailure { e ->
      Log.w(TAG, "Failed posting AirMessage Mail notification: ${e.message}")
    }
  }

  private fun resolveSmallIcon(appCtx: Context): Int {
    val candidates = listOf("ic_ntf", "ic_notification", "ic_mail")
    for (name in candidates) {
      val id = appCtx.resources.getIdentifier(name, "drawable", appCtx.packageName)
      if (id != 0) return id
    }
    return android.R.drawable.ic_dialog_email
  }

  private fun notificationIdFor(sessionId: String): Int =
    NTF_ID_BASE + (sessionId.hashCode() and 0x0FFF)
}
