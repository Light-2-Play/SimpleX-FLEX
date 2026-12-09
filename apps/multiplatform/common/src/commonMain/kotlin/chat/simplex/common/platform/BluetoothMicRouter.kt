package chat.simplex.common.platform

expect object BluetoothMicRouter {
  fun isEnabled(): Boolean
  fun setEnabled(enabled: Boolean)
}
