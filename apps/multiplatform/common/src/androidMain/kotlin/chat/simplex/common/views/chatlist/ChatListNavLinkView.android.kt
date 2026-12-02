package chat.simplex.common.views.chatlist

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.Divider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import chat.simplex.common.platform.*
import chat.simplex.common.views.helpers.*

@Composable
actual fun ChatListNavLinkLayout(
  chatLinkPreview: @Composable () -> Unit,
  click: () -> Unit,
  dropdownMenuItems: (@Composable () -> Unit)?,
  showMenu: MutableState<Boolean>,
  disabled: Boolean,
  selectedChat: State<Boolean>,
  nextChatSelected: State<Boolean>,
) {
  val interactionSource = remember { MutableInteractionSource() }
  var modifier = Modifier.fillMaxWidth()

  if (!disabled) {
    modifier = modifier
      .expressivePress(interactionSource = interactionSource, targetScale = 0.985f)
      .combinedClickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        onClick = click,
        onLongClick = {
          RichHaptics.perform(HapticPattern.HEAVY_CLICK)
          showMenu.value = true
        }
      )
      .onRightClick {
        RichHaptics.perform(HapticPattern.HEAVY_CLICK)
        showMenu.value = true
      }
  }

  Box(modifier) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 8.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
      verticalAlignment = Alignment.Top
    ) {
      chatLinkPreview()
    }
    if (dropdownMenuItems != null) {
      Box(Modifier.align(Alignment.CenterEnd).padding(end = 16.dp)) {
        LiquidGlassDropdownMenu(
          expanded = showMenu.value,
          onDismissRequest = { showMenu.value = false },
          offset = DpOffset((-230).dp, 0.dp)
        ) {
          dropdownMenuItems()
        }
      }
    }
  }
  Divider(Modifier.padding(horizontal = 8.dp))
}
