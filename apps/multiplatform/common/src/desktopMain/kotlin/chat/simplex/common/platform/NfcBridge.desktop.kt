package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

actual object NfcBridge {
  actual val state: State<NfcState> = mutableStateOf(NfcState.Unavailable)
  actual val isSupported: Boolean = false
  actual val isEnabled: Boolean = false
  actual fun startShareEmitting(uri: String) {}
  actual fun startShareScanning() {}
  actual fun startVerifyEmitting(securityCode: String) {}
  actual fun startVerifyScanning(securityCode: String) {}
  actual fun stop() {}
}
