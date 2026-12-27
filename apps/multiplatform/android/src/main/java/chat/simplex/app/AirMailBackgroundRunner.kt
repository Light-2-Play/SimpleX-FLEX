package chat.simplex.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import chat.simplex.common.model.ChatModel
import chat.simplex.common.model.NotificationPreviewMode
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailIncomingNotification
import chat.simplex.p2p.mail.AirMailManager
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects AirMessage Mail background sync & notifications to the persistent Android SimpleX Chat Service.
 */
object AirMailBackgroundRunner {
  private const val TAG = "AirMailBgRunner"
  private const val CHANNEL_ID = "airmessage_mail_messages"
  private const val CHANNEL_NAME = "AirMessage Mail"
  private const val NTF_ID_BASE = 884_000

  const val ACTION_OPEN_AIRMAIL_CHAT = "chat.simplex.app.OPEN_AIRMAIL_CHAT"
  const val EXTRA_AIRMAIL_SESSION_ID = "airmail_session_id"

  private val initialized = AtomicBoolean(false)
  private val networkCallbackRegistered = AtomicBoolean(false)
  @Volatile private var uiForeground = false
  @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null

  /**
   * Call once from SimplexApp.onCreate() and/or SimplexService.onCreate().
   * Safe to call multiple times.
   */
  fun startInService(context: Context) {
    val appCtx = context.applicationContext
    ensureChannel(appCtx)

    if (initialized.compareAndSet(false, true)) {
      AirMailManager.setAppInForeground(uiForeground)
      AirMailManager.setIncomingNotificationListener { ntf ->
        showIncomingNotification(appCtx, ntf)
      }
      AirMailManager.setSessionOpenedListener { sid ->
        cancelNotification(appCtx, sid)
      }
    }

    AirMailBridge.ensureBridgeStarted()
    AirMailManager.ensurePollingStarted()
    registerNetworkCallback(appCtx)
  }

  /**
   * Call from SimpleX's periodic wake-up worker / Doze alarm to guarantee IMAP sync
   * even when background coroutines are throttled by Android Doze.
   */
  fun runSingleBackgroundSync(context: Context): Int {
    val appCtx = context.applicationContext
    startInService(appCtx)
    if (AirMailManager.currentAccount() == null) return 0

    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val wakeLock = runCatching {
      pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleX:AirMailSync")?.apply {
        setReferenceCounted(false)
        acquire(25_000L)
      }
    }.getOrNull()

    return try {
      runBlocking { AirMailManager.pollOnceNow() }
    } catch (e: Exception) {
      Log.w(TAG, "Background sync failed: ${e.message}")
      0
    } finally {
      runCatching {
        if (wakeLock?.isHeld == true) wakeLock.release()
      }
    }
  }

  fun onUiForeground(context: Context) {
    uiForeground = true
    startInService(context)
    AirMailManager.setAppInForeground(true)
  }

  fun onUiBackground() {
    uiForeground = false
    AirMailManager.setAppInForeground(false)
  }

  fun onServiceDestroyed(context: Context) {
    val appCtx = context.applicationContext
    val cb = networkCallback
    if (cb != null && networkCallbackRegistered.compareAndSet(true, false)) {
      runCatching {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.unregisterNetworkCallback(cb)
      }
      networkCallback = null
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
            AirMailManager.pollNow()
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
      description = "End-to-end encrypted messages received via AirMessage Mail"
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
