package chat.simplex.common.views.usersettings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.simplex.common.platform.TemporaryMediaType

@Composable
expect fun PlatformStoryMediaView(
  filePath: String,
  mediaType: TemporaryMediaType,
  modifier: Modifier
)
