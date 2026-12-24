package chat.simplex.common.views.usersettings

import androidx.compose.foundation.layout.Box
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import chat.simplex.common.platform.TemporaryMediaType

@Composable
actual fun PlatformStoryMediaView(
  filePath: String,
  mediaType: TemporaryMediaType,
  modifier: Modifier
) {
  // На Android рендером управляют LocalStoryImageViewer / LocalStoryVideoPlayer из MainActivity.kt
  Box(modifier, contentAlignment = Alignment.Center) {
    CircularProgressIndicator(color = Color.White)
  }
}
