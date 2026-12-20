package chat.simplex.common.platform

import androidx.compose.runtime.State

expect object WebRtcHeadTracking {
  /** Доступна ли поддержка Spatializer + Head Tracking на текущей версии ОС (Android 13+) */
  val isPlatformSupported: Boolean

  /** Включён ли тумблер "WebRTC Bluetooth HeadTracking" в FLEX Settings */
  val enabledState: State<Boolean>

  /** Доступен ли прямо сейчас аппаратный Head Tracker на подключённых наушниках */
  val headTrackerAvailableState: State<Boolean>

  var enabled: Boolean

  /** Проверяет, нужно ли активировать Head Tracking pipeline для текущего звонка */
  fun shouldUseForCall(): Boolean

  /** Обновляет статус доступности наушников с Head Tracking */
  fun refreshAvailability()
}
