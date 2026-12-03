package chat.simplex.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import java.io.File

val LocalPrivateKeyboardEnabled = compositionLocalOf { false }

object PrivateKeyboardManager {
  private fun getFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "private_keyboard_chats.txt")
  }

  private fun readPersisted(): Set<String> {
    return try {
      val file = getFile()
      if (!file.exists()) emptySet()
      else file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    } catch (_: Throwable) {
      emptySet()
    }
  }

  private val enabledChatsState: MutableState<Set<String>> by lazy {
    mutableStateOf(readPersisted())
  }

  fun isEnabled(chatId: String): Boolean = enabledChatsState.value.contains(chatId)

  @Composable
  fun isEnabledState(chatId: String): Boolean = enabledChatsState.value.contains(chatId)

  fun setEnabled(chatId: String, enabled: Boolean) {
    val current = enabledChatsState.value
    val updated = if (enabled) current + chatId else current - chatId
    if (updated == current) return
    enabledChatsState.value = updated
    try {
      getFile().writeText(updated.joinToString("\n"))
    } catch (_: Throwable) {
    }
  }
}
