package chat.simplex.common.views.ai

import java.awt.Desktop
import java.net.URI

actual fun launchFlexAiWebView(initialUrl: String?) {
  FlexWebAiStore.ensureLoaded()
  val url = if (!initialUrl.isNullOrBlank()) {
    FlexWebAiStore.setActiveUrl(initialUrl).currentUrl
  } else {
    FlexWebAiStore.currentConfig().currentUrl
  }
  runCatching {
    if (Desktop.isDesktopSupported()) {
      Desktop.getDesktop().browse(URI(url))
    }
  }
}
