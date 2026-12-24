package chat.simplex.common.platform

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.*
import androidx.compose.material.TextFieldDefaults.textFieldWithLabelPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import chat.simplex.common.views.chat.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import kotlinx.coroutines.delay
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.*
import javax.imageio.ImageIO
import kotlin.collections.ArrayList
import kotlin.io.path.*
import kotlin.math.min

private class DesktopTextSyncTracker(
  var lastExternal: ComposeMessage,
  val pendingEmitted: ArrayDeque<ComposeMessage> = ArrayDeque()
)

@Composable
actual fun PlatformTextField(
  composeState: MutableState<ComposeState>,
  sendMsgEnabled: Boolean,
  disabledText: String?,
  sendMsgButtonDisabled: Boolean,
  textStyle: MutableState<TextStyle>,
  showDeleteTextButton: MutableState<Boolean>,
  placeholder: String,
  showVoiceButton: Boolean,
  onMessageChange: (ComposeMessage) -> Unit,
  onUpArrow: () -> Unit,
  onFilesPasted: (List<URI>) -> Unit,
  focusRequester: FocusRequester?,
  onDone: () -> Unit,
) {
  val cs = composeState.value
  val focusManager = LocalFocusManager.current
  val keyboard = LocalSoftwareKeyboardController.current
  val focusReq = focusRequester ?: remember { FocusRequester() }

  LaunchedEffect(cs.contextItem) {
    if (cs.contextItem !is ComposeContextItem.QuotedItem) return@LaunchedEffect
    focusReq.requestFocus()
    delay(50)
    keyboard?.show()
  }
  LaunchedEffect(sendMsgEnabled) {
    if (!sendMsgEnabled) {
      focusManager.clearFocus()
      delay(50)
      keyboard?.hide()
    }
  }

  val lastTimeWasRtlByCharacters = remember {
    mutableStateOf(isRtl(cs.message.text.subSequence(0, min(50, cs.message.text.length))))
  }
  val isRtlByCharacters = remember(cs.message.text) {
    if (cs.message.text.isNotEmpty()) {
      isRtl(cs.message.text.subSequence(0, min(50, cs.message.text.length)))
    } else {
      lastTimeWasRtlByCharacters.value
    }
  }
  LaunchedEffect(isRtlByCharacters) {
    lastTimeWasRtlByCharacters.value = isRtlByCharacters
  }

  val isLtrGlobally = LocalLayoutDirection.current == LayoutDirection.Ltr
  val startEndPadding = if (cs.message.text.isEmpty() && showVoiceButton && isRtlByCharacters && isLtrGlobally) 95.dp else 50.dp
  val startPadding = 0.dp
  val endPadding = startEndPadding
  val padding = PaddingValues(startPadding, 12.dp, endPadding, 0.dp)

  // Не даём промежуточным рекомпозициям сбрасывать только что введённые символы и IME-состояние
  var textFieldValueState by remember {
    mutableStateOf(TextFieldValue(text = cs.message.text, selection = cs.message.selection))
  }
  val syncTracker = remember { DesktopTextSyncTracker(lastExternal = cs.message) }
  if (cs.message != syncTracker.lastExternal) {
    syncTracker.lastExternal = cs.message
    val idxInPending = syncTracker.pendingEmitted.indexOfFirst {
      it.text == cs.message.text && it.selection == cs.message.selection
    }
    if (idxInPending >= 0) {
      repeat(idxInPending + 1) { syncTracker.pendingEmitted.removeFirst() }
    } else if (cs.message.text != textFieldValueState.text || cs.message.selection != textFieldValueState.selection) {
      syncTracker.pendingEmitted.clear()
      textFieldValueState = TextFieldValue(
        text = cs.message.text,
        selection = cs.message.selection,
        composition = null
      )
    }
  }

  val clipboard = LocalClipboardManager.current
  val interactionSource = remember { MutableInteractionSource() }
  val keyboardOptions = remember {
    KeyboardOptions.Default.copy(
      capitalization = KeyboardCapitalization.Sentences,
      autoCorrectEnabled = false
    )
  }
  val secondaryColor = MaterialTheme.colors.secondary
  val cursorBrush = remember(secondaryColor) { SolidColor(secondaryColor) }
  val decorationPadding = remember { textFieldWithLabelPadding(start = 0.dp, end = 0.dp) }
  var altChordUsed by remember { mutableStateOf(false) }

  BasicTextField(
    value = textFieldValueState,
    onValueChange = onValueChange@{ next ->
      val currentCompose = composeState.value
      if (!currentCompose.inProgress && !(currentCompose.preview is ComposePreview.VoicePreview && next.text != "")) {
        val diff = textFieldValueState.selection.length + (next.text.length - textFieldValueState.text.length)
        if (diff > 2 && next.text != textFieldValueState.text && next.selection.max - diff >= 0) {
          val pasted = next.text.substring(next.selection.max - diff, next.selection.max)
          if (looksLikeFilePaths(pasted)) {
            val files = parseToFiles(AnnotatedString(pasted))
            if (files.isNotEmpty()) {
              onFilesPasted(files)
              return@onValueChange
            }
          }
        }
        textFieldValueState = next
        val emitted = ComposeMessage(next.text, next.selection)
        syncTracker.pendingEmitted.addLast(emitted)
        while (syncTracker.pendingEmitted.size > 16) {
          syncTracker.pendingEmitted.removeFirst()
        }
        onMessageChange(emitted)
      }
    },
    textStyle = textStyle.value,
    maxLines = 16,
    keyboardOptions = keyboardOptions,
    modifier = Modifier
      .padding(start = startPadding, end = endPadding)
      .offset(y = (-5).dp)
      .fillMaxWidth()
      .focusRequester(focusReq)
      .onPreviewKeyEvent {
        // Не даём одиночному Alt / Alt+Shift (смена раскладки на Windows) уводить фокус в меню окна
        if (desktopPlatform == DesktopPlatform.WINDOWS_X86_64) {
          val isAltKey = it.key == Key.AltLeft || it.key == Key.AltRight
          val isPureModifier = isAltKey ||
            it.key == Key.ShiftLeft || it.key == Key.ShiftRight ||
            it.key == Key.CtrlLeft || it.key == Key.CtrlRight ||
            it.key == Key.MetaLeft || it.key == Key.MetaRight
          if (it.type == KeyEventType.KeyDown) {
            if (isAltKey) {
              altChordUsed = false
            } else if (it.isAltPressed && !isPureModifier) {
              altChordUsed = true
            }
          } else if (it.type == KeyEventType.KeyUp && isAltKey && !altChordUsed) {
            return@onPreviewKeyEvent true
          }
        }

        if ((it.key == Key.Enter || it.key == Key.NumPadEnter) && it.type == KeyEventType.KeyDown) {
          if (it.isShiftPressed) {
            val cur = textFieldValueState
            val start = if (cur.selection.min == 0) "" else cur.text.substring(0 until cur.selection.min)
            val newText = start + "\n" + cur.text.substring(cur.selection.max, cur.text.length)
            val newSel = TextRange(cur.selection.min + 1)
            textFieldValueState = cur.copy(
              text = newText,
              selection = newSel,
              composition = null
            )
            val emitted = ComposeMessage(newText, newSel)
            syncTracker.pendingEmitted.addLast(emitted)
            while (syncTracker.pendingEmitted.size > 16) {
              syncTracker.pendingEmitted.removeFirst()
            }
            onMessageChange(emitted)
          } else if (!sendMsgButtonDisabled) {
            onDone()
          }
          true
        } else if (it.key == Key.DirectionUp && it.type == KeyEventType.KeyDown && textFieldValueState.text.isEmpty()) {
          onUpArrow()
          true
        } else if (it.key == Key.V &&
          it.type == KeyEventType.KeyDown &&
          ((it.isCtrlPressed && !desktopPlatform.isMac()) || (it.isMetaPressed && desktopPlatform.isMac()))
        ) {
          val clipText = clipboard.getText()
          val pastedFiles = if (clipText != null && looksLikeFilePaths(clipText.text)) parseToFiles(clipText) else emptyList()
          if (pastedFiles.isNotEmpty()) {
            onFilesPasted(pastedFiles)
            true
          } else {
            val image = try {
              Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.imageFlavor) as Image
            } catch (_: UnsupportedFlavorException) {
              null
            } catch (_: Exception) {
              null
            }
            if (image != null) {
              try {
                val bi = BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB)
                val bgr = bi.createGraphics()
                bgr.drawImage(image, 0, 0, null)
                bgr.dispose()
                val baos = ByteArrayOutputStream()
                ImageIO.write(bi, "png", baos)
                val bytes = baos.toByteArray()
                withBGApi {
                  val tempFile = File(tmpDir, "${UUID.randomUUID()}.png")
                  chatModel.filesToDelete.add(tempFile)
                  tempFile.writeBytes(bytes)
                  composeState.processPickedMedia(listOf(tempFile.toURI()), composeState.value.message.text)
                }
              } catch (e: Exception) {
                Log.e(TAG, "Pasting image exception: ${e.stackTraceToString()}")
              }
              true
            } else {
              false
            }
          }
        } else {
          false
        }
      },
    cursorBrush = cursorBrush,
    decorationBox = { innerTextField ->
      CompositionLocalProvider(
        LocalLayoutDirection provides if (isRtlByCharacters) LayoutDirection.Rtl else LocalLayoutDirection.current
      ) {
        TextFieldDefaults.TextFieldDecorationBox(
          value = textFieldValueState.text,
          innerTextField = innerTextField,
          placeholder = { Text(placeholder, style = textStyle.value.copy(color = secondaryColor)) },
          singleLine = false,
          enabled = true,
          isError = false,
          trailingIcon = null,
          interactionSource = interactionSource,
          contentPadding = decorationPadding,
          visualTransformation = VisualTransformation.None,
          colors = TextFieldDefaults.textFieldColors(backgroundColor = Color.Unspecified)
        )
      }
    }
  )

  val shouldShowDelete = textFieldValueState.text.count { it == '\n' } >= 3 && !cs.inProgress
  if (showDeleteTextButton.value != shouldShowDelete) {
    showDeleteTextButton.value = shouldShowDelete
  }
  if (composeState.value.preview is ComposePreview.VoicePreview) {
    ComposeOverlay(generalGetString(MR.strings.voice_message_send_text), textStyle, padding)
  } else if (disabledText != null) {
    ComposeOverlay(disabledText, textStyle, padding)
  }
}

@Composable
private fun ComposeOverlay(text: String, textStyle: MutableState<TextStyle>, padding: PaddingValues) {
  Text(
    text,
    Modifier.padding(padding),
    color = MaterialTheme.colors.secondary,
    style = textStyle.value.copy(fontStyle = FontStyle.Italic)
  )
}

private fun looksLikeFilePaths(text: String): Boolean {
  val trimmed = text.trim()
  if (trimmed.length < 3) return false
  val firstLine = trimmed.lineSequence().firstOrNull()?.trim()?.removePrefix("\"")?.removeSuffix("\"") ?: return false
  return firstLine.startsWith("file://", ignoreCase = true) ||
    (firstLine.length >= 3 && firstLine[0].isLetter() && firstLine[1] == ':' && (firstLine[2] == '\\' || firstLine[2] == '/')) ||
    firstLine.startsWith("\\\\") ||
    firstLine.startsWith("/")
}

private fun parseToFiles(text: AnnotatedString?): List<URI> {
  text ?: return emptyList()
  val files = ArrayList<URI>()
  text.lines().forEach {
    try {
      val uri = File(it.removePrefix("\"").removeSuffix("\"")).toURI()
      val path = uri.toPath()
      if (!path.exists() || !path.isAbsolute || path.isDirectory()) return emptyList()
      files.add(uri)
    } catch (_: Exception) {
      return emptyList()
    }
  }
  return files
}
