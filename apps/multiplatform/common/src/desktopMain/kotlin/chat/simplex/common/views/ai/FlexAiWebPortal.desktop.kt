package chat.simplex.common.views.ai

import androidx.compose.foundation.layout.*
import androidx.compose.material.Button
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.Desktop
import java.net.URI

@Composable
actual fun FlexAiWebPortalView(
  site: FlexWebAiSite,
  modifier: Modifier,
  onSiteChange: (FlexWebAiSite) -> Unit,
) {
  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text("Embedded Web AI is available on Android.", fontSize = 15.sp, color = MaterialTheme.colors.onSurface)
      Button(onClick = {
        runCatching {
          if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(site.url))
        }
      }) {
        Text("Open ${site.label} in Browser")
      }
    }
  }
}
