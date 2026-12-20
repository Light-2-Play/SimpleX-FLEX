package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

actual object WebRtcHeadTracking {
  actual val isPlatformSupported: Boolean = false
  actual val enabledState: State<Boolean> = mutableStateOf(false)
  actual val headTrackerAvailableState: State<Boolean> = mutableStateOf(false)
  actual var enabled: Boolean
    get() = false
    set(_) {}
  actual fun shouldUseForCall(): Boolean = false
  actual fun refreshAvailability() {}
}
