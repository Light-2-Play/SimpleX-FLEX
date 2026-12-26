package chat.simplex.common.platform

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.io.File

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
  private const val FILE_NAME = "vless_refresh_interval_hours.txt"

  @Volatile private var loaded = false
  @Volatile private var cachedInterval: VlessRefreshInterval = VlessRefreshInterval.HOURS_6

  val intervalState: MutableState<VlessRefreshInterval> = mutableStateOf(VlessRefreshInterval.HOURS_6)

  private fun prefsFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, FILE_NAME)
  }

  fun ensureLoaded() {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      val parsed = try {
        val f = prefsFile()
        if (f.exists()) VlessRefreshInterval.fromHours(f.readText().trim().toIntOrNull())
        else VlessRefreshInterval.HOURS_6
      } catch (_: Throwable) {
        VlessRefreshInterval.HOURS_6
      }
      cachedInterval = parsed
      runCatching { intervalState.value = parsed }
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
        prefsFile().writeText(value.hours.toString())
      } catch (_: Throwable) {}
    }

  val intervalMs: Long
    get() {
      ensureLoaded()
      return cachedInterval.intervalMs
    }
}
