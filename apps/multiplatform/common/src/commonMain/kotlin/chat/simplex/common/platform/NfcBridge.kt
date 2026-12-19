package chat.simplex.common.platform

import androidx.compose.runtime.State

sealed class NfcState {
  object Idle : NfcState()
  object Unavailable : NfcState()
  object Disabled : NfcState()

  // NFC Share
  data class SharingContact(val uri: String) : NfcState()
  object ContactShared : NfcState()
  object ScanningContact : NfcState()
  data class ContactReceived(val uri: String) : NfcState()

  // NFC Verification
  object VerifyReadyToEmit : NfcState()
  object VerifyScanning : NfcState()
  object VerifyMatched : NfcState()
  object VerifyMismatch : NfcState()

  data class Error(val message: String) : NfcState()
}

expect object NfcBridge {
  val state: State<NfcState>
  val isSupported: Boolean
  val isEnabled: Boolean

  fun startShareEmitting(uri: String)
  fun startShareScanning()

  /** Пассивная готовность HCE на экране кода безопасности (можно прикладывать второй телефон) */
  fun startVerifyEmitting(securityCode: String)

  /** Активное сканирование второго телефона с двусторонней сверкой кода за одно касание */
  fun startVerifyScanning(securityCode: String)

  fun stop()
}
