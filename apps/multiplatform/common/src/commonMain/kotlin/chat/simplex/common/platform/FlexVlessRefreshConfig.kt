package chat.simplex.common.platform

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class VlessRefreshInterval(
  val hours: Int,
  val label: String
) {
  HOURS_3(3, "3 Hours"),
  HOURS_6(6, "6 Hours"),
  HOURS_12(12, "12 Hours");

  val intervalMs: Long
    get() = hours * 3_600_000L

  companion object {
    fun fromHours(hours: Int?): VlessRefreshInterval =
      entries.firstOrNull { it.hours == hours } ?: HOURS_6
  }
}

object FlexVlessRefreshConfig {
  private const val INTERVAL_FILE_NAME = "vless_refresh_interval_hours.txt"
  private const val LAST_UPDATE_FILE_NAME = "vless_refresh_last_update_ms.txt"

  @Volatile private var loaded = false
  @Volatile private var cachedInterval: VlessRefreshInterval = VlessRefreshInterval.HOURS_6
  @Volatile private var cachedLastUpdatedMs: Long = 0L

  val intervalState: MutableState<VlessRefreshInterval> = mutableStateOf(VlessRefreshInterval.HOURS_6)
  val lastUpdatedMsState: MutableState<Long> = mutableStateOf(0L)

  private fun prefsDir(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun intervalFile(): File = File(prefsDir(), INTERVAL_FILE_NAME)
  private fun lastUpdateFile(): File = File(prefsDir(), LAST_UPDATE_FILE_NAME)

  fun ensureLoaded() {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      val parsedInterval = try {
        val f = intervalFile()
        if (f.exists()) VlessRefreshInterval.fromHours(f.readText().trim().toIntOrNull())
        else VlessRefreshInterval.HOURS_6
      } catch (_: Throwable) {
        VlessRefreshInterval.HOURS_6
      }
      val parsedLastMs = try {
        val f = lastUpdateFile()
        if (f.exists()) f.readText().trim().toLongOrNull() ?: 0L else 0L
      } catch (_: Throwable) {
        0L
      }
      cachedInterval = parsedInterval
      cachedLastUpdatedMs = parsedLastMs
      runCatching {
        intervalState.value = parsedInterval
        lastUpdatedMsState.value = parsedLastMs
      }
      loaded = true
    }
  }

  var interval: VlessRefreshInterval
    get() {
      ensureLoaded()
      return cachedInterval
    }
    set(value) {
      loaded = true
      cachedInterval = value
      if (intervalState.value != value) {
        intervalState.value = value
      }
      try {
        intervalFile().writeText(value.hours.toString())
      } catch (_: Throwable) {}
    }

  val intervalMs: Long
    get() {
      ensureLoaded()
      return cachedInterval.intervalMs
    }

  val lastUpdatedMs: Long
    get() {
      ensureLoaded()
      return cachedLastUpdatedMs
    }

  fun markUpdated(nowMs: Long = System.currentTimeMillis()) {
    ensureLoaded()
    cachedLastUpdatedMs = nowMs
    runCatching { lastUpdatedMsState.value = nowMs }
    try {
      lastUpdateFile().writeText(nowMs.toString())
    } catch (_: Throwable) {}
  }

  fun formatLastUpdated(ms: Long = lastUpdatedMs): String {
    if (ms <= 0L) return "Never"
    return try {
      SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
    } catch (_: Throwable) {
      "Updated"
    }
  }
}
