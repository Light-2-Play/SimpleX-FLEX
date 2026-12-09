package chat.simplex.common.platform

actual object BluetoothMicRouter {
  actual fun isEnabled(): Boolean = false
  actual fun setEnabled(enabled: Boolean) {}
}
