package chat.simplex.common.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

@Composable
actual fun HtmlGameWebView(
  game: PreparedHtmlGame,
  reloadToken: Int,
  interactiveTouch: Boolean,
  modifier: Modifier,
  onRuntimeCapabilities: (hasWebGl: Boolean, hasWebGpu: Boolean) -> Unit
) {
  Box(
    modifier = modifier.background(Color(0xFF0E141C)),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = "HTML5 WebGL/WebGPU runner is available on Android",
      color = Color.White.copy(alpha = 0.72f),
      fontSize = 13.sp
    )
  }
}
