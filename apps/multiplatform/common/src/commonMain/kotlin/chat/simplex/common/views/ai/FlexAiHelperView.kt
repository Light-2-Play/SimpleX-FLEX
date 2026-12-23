package chat.simplex.common.views.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val LOCAL_AI_CHUNK_LIMIT = 900

private data class LocalAiTextChunk(
  val text: String,
  val trailingSeparator: String,
)

private data class ChunkedOrthographyDisplay(
  val correctedText: String,
  val summary: String,
  val hasChanges: Boolean,
)

private fun splitTextForLocalAi(raw: String, maxChunkChars: Int = LOCAL_AI_CHUNK_LIMIT): List<LocalAiTextChunk> {
  val trimmed = raw.trim()
  if (trimmed.isEmpty()) return emptyList()
  if (trimmed.length <= maxChunkChars) return listOf(LocalAiTextChunk(trimmed, ""))

  val paragraphs = trimmed.split(Regex("\\n{2,}"))
  val chunks = mutableListOf<LocalAiTextChunk>()
  val current = StringBuilder()

  fun flushCurrent(sep: String) {
    if (current.isNotEmpty()) {
      chunks.add(LocalAiTextChunk(current.toString().trim(), sep))
      current.clear()
    }
  }

  for ((pIndex, paraRaw) in paragraphs.withIndex()) {
    val para = paraRaw.trim()
    if (para.isEmpty()) continue
    val isLastPara = pIndex == paragraphs.lastIndex
    val paraSep = if (isLastPara) "" else "\n\n"

    if (para.length <= maxChunkChars) {
      if (current.isNotEmpty() && current.length + 2 + para.length > maxChunkChars) {
        flushCurrent("\n\n")
      }
      if (current.isNotEmpty()) current.append("\n\n")
      current.append(para)
      if (isLastPara) flushCurrent("")
    } else {
      flushCurrent("\n\n")
      val subParts = splitOversizedParagraph(para, maxChunkChars)
      subParts.forEachIndexed { sIdx, part ->
        val sep = if (sIdx < subParts.lastIndex) " " else paraSep
        chunks.add(LocalAiTextChunk(part, sep))
      }
    }
  }
  if (current.isNotEmpty()) flushCurrent("")
  return chunks
}

private fun splitOversizedParagraph(paragraph: String, maxChunkChars: Int): List<String> {
  val result = mutableListOf<String>()
  var start = 0
  val len = paragraph.length
  while (start < len) {
    val endLimit = (start + maxChunkChars).coerceAtMost(len)
    if (endLimit == len) {
      val tail = paragraph.substring(start, len).trim()
      if (tail.isNotEmpty()) result.add(tail)
      break
    }
    val window = paragraph.substring(start, endLimit)
    val minCut = (maxChunkChars * 0.45f).roundToInt()
    val newlineCut = window.lastIndexOf('\n')
    val sentenceCut = maxOf(
      window.lastIndexOf(". "),
      window.lastIndexOf("! "),
      window.lastIndexOf("? "),
      window.lastIndexOf(".\n"),
      window.lastIndexOf("!\n"),
      window.lastIndexOf("?\n")
    )
    val spaceCut = window.lastIndexOf(' ')
    val cutOffset = when {
      sentenceCut >= minCut -> sentenceCut + 1
      newlineCut >= minCut -> newlineCut + 1
      spaceCut >= minCut -> spaceCut
      else -> window.length
    }
    val piece = paragraph.substring(start, start + cutOffset).trim()
    if (piece.isNotEmpty()) result.add(piece)
    start += cutOffset
    while (start < len && paragraph[start].isWhitespace()) start++
  }
  return result
}

enum class FlexAiHelperTool {
  WRITING_ASSISTANT,
  ORTHOGRAPHY_CHECKER,
}

enum class FlexAiHelperStage {
  HIDDEN,
  LOGO_BUBBLE,
  MENU_TWO_ITEMS,
  ACTIVE_TOOL,
}

@Stable
class FlexAiHelperController {
  var stage by mutableStateOf(FlexAiHelperStage.HIDDEN)
  var activeTool by mutableStateOf<FlexAiHelperTool?>(null)
  var anchorBoundsInWindow by mutableStateOf<Rect?>(null)
  var paperclipBoundsInWindow by mutableStateOf<Rect?>(null)
  var applyTextCallback: ((String) -> Unit)? = null

  val isOpen: Boolean
    get() = stage != FlexAiHelperStage.HIDDEN

  fun onPaperclipLongPress() {
    FlexLocalAiManager.ensureLoaded()
    stage = when (stage) {
      FlexAiHelperStage.HIDDEN -> FlexAiHelperStage.LOGO_BUBBLE
      else -> FlexAiHelperStage.HIDDEN
    }
    if (stage == FlexAiHelperStage.HIDDEN) {
      activeTool = null
      anchorBoundsInWindow = null
    }
  }

  fun onLogoBubbleClick() {
    stage = FlexAiHelperStage.MENU_TWO_ITEMS
    activeTool = null
  }

  fun openTool(tool: FlexAiHelperTool) {
    activeTool = tool
    stage = FlexAiHelperStage.ACTIVE_TOOL
  }

  fun backToMenu() {
    activeTool = null
    stage = FlexAiHelperStage.MENU_TWO_ITEMS
  }

  fun close() {
    stage = FlexAiHelperStage.HIDDEN
    activeTool = null
    anchorBoundsInWindow = null
  }
}

val LocalFlexAiHelperController = staticCompositionLocalOf<FlexAiHelperController?> { null }

/**
 * Закрывает AI Helper с первого касания за пределами его панели (пустое место, Portal, пункты свитчера),
 * не перехватывая событие и сверяя координаты в единой системе окна.
 */
fun Modifier.dismissAiHelperOnOutsideTap(controller: FlexAiHelperController): Modifier = composed {
  var rootOriginInWindow by remember { mutableStateOf(Offset.Zero) }
  this
    .onGloballyPositioned { coords ->
      if (coords.isAttached) {
        val pos = coords.positionInWindow()
        if (rootOriginInWindow != pos) rootOriginInWindow = pos
      }
    }
    .pointerInput(controller) {
      awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (controller.isOpen) {
          val tapInWindow = rootOriginInWindow + down.position
          val inAnchor = controller.anchorBoundsInWindow?.contains(tapInWindow) == true
          val inPaperclip = controller.paperclipBoundsInWindow?.contains(tapInWindow) == true
          if (!inAnchor && !inPaperclip) {
            controller.close()
          }
        }
      }
    }
}

@Composable
fun rememberFlexAiHelperController(chatId: String): FlexAiHelperController {
  val controller = remember(chatId) { FlexAiHelperController() }
  LaunchedEffect(Unit) {
    FlexLocalAiManager.ensureLoaded()
  }
  return controller
}

/**
 * Локальный AI Helper над строкой ввода сообщения в ComposeView.kt
 */
@Composable
fun FlexAiHelperAnchorBar(
  controller: FlexAiHelperController,
  draftText: String,
  onApplyText: (String) -> Unit,
  onOpenAiHelper: () -> Unit = {},
  onAttachGeneratedMedia: ((AiGeneratedMedia) -> Unit)? = null,
) {
  val localCfg = FlexLocalAiManager.configState.value
  val installed = FlexLocalAiManager.installedModelsState.value
  val downloadProg = FlexLocalAiManager.downloadProgressState.value
  val activeLocalModel = remember(localCfg.selectedModelPath, installed) {
    FlexLocalAiManager.activeModel()
  }
  val accent = Color(0xFF7C4DFF)

  BackHandler(enabled = controller.isOpen) {
    if (controller.stage == FlexAiHelperStage.ACTIVE_TOOL) {
      controller.backToMenu()
    } else {
      controller.close()
    }
  }

  DisposableEffect(controller.stage) {
    if (controller.stage == FlexAiHelperStage.HIDDEN) {
      controller.anchorBoundsInWindow = null
    }
    onDispose {}
  }

  val openLocalModelManager = {
    ModalManager.fullscreen.showCustomModal { close ->
      FlexLocalAiModelsModal(onDismiss = close)
    }
  }

  // 1. Плавающий bubble (справа, не перекрывает Portal слева)
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.LOGO_BUBBLE,
    enter = fadeIn() + slideInHorizontally(initialOffsetX = { -it / 2 }) + scaleIn(initialScale = 0.85f),
    exit = fadeOut() + slideOutHorizontally(targetOffsetX = { -it / 2 }) + scaleOut(targetScale = 0.85f)
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 84.dp, end = 12.dp, bottom = 6.dp),
      contentAlignment = Alignment.CenterEnd
    ) {
      Row(
        modifier = Modifier
          .wrapContentWidth()
          .onGloballyPositioned { coords ->
            if (controller.stage == FlexAiHelperStage.LOGO_BUBBLE && coords.isAttached) {
              controller.anchorBoundsInWindow = coords.boundsInWindow()
            }
          },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        LiquidGlassSurface(
          modifier = Modifier
            .border(1.2.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(percent = 50))
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              onOpenAiHelper()
              controller.onLogoBubbleClick()
            },
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 26.dp,
          blurRadius = 7.dp
        ) {
          Row(
            modifier = Modifier.padding(start = 7.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            AiProviderAvatarBadge(provider = AiProvider.CUSTOM, size = 34.dp)
            Column {
              Text(
                text = "Local AI",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colors.onSurface
              )
              Text(
                text = when {
                  downloadProg != null -> "Downloading model..."
                  activeLocalModel != null -> activeLocalModel.displayName
                  else -> "Tap to install model"
                },
                fontSize = 11.sp,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp)
              )
            }
          }
        }

        LiquidGlassSurface(
          modifier = Modifier
            .size(34.dp)
            .clickable {
              RichHaptics.perform(HapticPattern.TICK)
              controller.close()
            },
          shape = CircleShape,
          cornerRadius = 17.dp,
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = painterResource(MR.images.ic_close),
            contentDescription = "Close",
            tint = MaterialTheme.colors.secondary,
            modifier = Modifier.size(16.dp)
          )
        }
      }
    }
  }

  // 2. Меню из 2 локальных пунктов прямо над строкой ввода
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.MENU_TWO_ITEMS,
    enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
    exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 8.dp, vertical = 4.dp)
        .onGloballyPositioned { coords ->
          if (controller.stage == FlexAiHelperStage.MENU_TWO_ITEMS && coords.isAttached) {
            controller.anchorBoundsInWindow = coords.boundsInWindow()
          }
        },
      shape = RoundedCornerShape(24.dp),
      cornerRadius = 24.dp,
      blurRadius = 8.dp
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Row(
            modifier = Modifier
              .clip(RoundedCornerShape(percent = 50))
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                openLocalModelManager()
              }
              .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            AiProviderAvatarBadge(provider = AiProvider.CUSTOM, size = 24.dp)
            Text(
              text = when {
                downloadProg != null -> "Downloading ${downloadProg.fileName}..."
                activeLocalModel != null -> "On-device • ${activeLocalModel.displayName}"
                else -> "Install Local Model (Offline)"
              },
              fontSize = 12.5.sp,
              fontWeight = FontWeight.SemiBold,
              color = accent,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.widthIn(max = 240.dp)
            )
          }

          IconButton(
            onClick = {
              RichHaptics.perform(HapticPattern.TICK)
              controller.close()
            },
            modifier = Modifier.size(28.dp)
          ) {
            Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(17.dp))
          }
        }

        AiHelperMenuButton(
          icon = rememberAiWritingAssistantPainter(),
          title = "AI Writing Assistant",
          subtitle = "Write or rewrite short & long texts offline",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (activeLocalModel == null) openLocalModelManager() else controller.openTool(FlexAiHelperTool.WRITING_ASSISTANT)
          }
        )

        AiHelperMenuButton(
          icon = rememberAiOrthographyPainter(),
          title = "Orthography Checker",
          subtitle = "Fix spelling, grammar & punctuation (supports long texts)",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (activeLocalModel == null) openLocalModelManager() else controller.openTool(FlexAiHelperTool.ORTHOGRAPHY_CHECKER)
          }
        )
      }
    }
  }

  // 3. Активный локальный инструмент
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.ACTIVE_TOOL && controller.activeTool != null,
    enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
    exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .onGloballyPositioned { coords ->
          if (controller.stage == FlexAiHelperStage.ACTIVE_TOOL && coords.isAttached) {
            controller.anchorBoundsInWindow = coords.boundsInWindow()
          }
        }
    ) {
      when (controller.activeTool) {
        FlexAiHelperTool.WRITING_ASSISTANT -> LocalWritingAssistantPanel(
          draftText = draftText,
          activeModelName = activeLocalModel?.displayName ?: "Local AI",
          accent = accent,
          onOpenModels = openLocalModelManager,
          onBack = { controller.backToMenu() },
          onClose = { controller.close() },
          onApply = { newText ->
            onApplyText(newText)
            controller.close()
          }
        )
        FlexAiHelperTool.ORTHOGRAPHY_CHECKER -> LocalOrthographyCheckerPanel(
          draftText = draftText,
          activeModelName = activeLocalModel?.displayName ?: "Local AI",
          accent = accent,
          onOpenModels = openLocalModelManager,
          onBack = { controller.backToMenu() },
          onClose = { controller.close() },
          onApply = { fixedText ->
            onApplyText(fixedText)
            controller.close()
          }
        )
        null -> {}
      }
    }
  }
}

@Composable
private fun AiHelperMenuButton(
  icon: Painter,
  title: String,
  subtitle: String,
  accent: Color,
  onClick: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
      .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
      .clickable(onClick = onClick)
      .padding(horizontal = 12.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(11.dp)
  ) {
    Box(
      modifier = Modifier
        .size(34.dp)
        .clip(CircleShape)
        .background(accent.copy(alpha = 0.16f)),
      contentAlignment = Alignment.Center
    ) {
      Icon(painter = icon, contentDescription = title, tint = accent, modifier = Modifier.size(19.dp))
    }
    Column(modifier = Modifier.weight(1f)) {
      Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface)
      Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colors.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
  }
}

@Composable
private fun LocalToolPanelHeader(
  title: String,
  modelLabel: String,
  accent: Color,
  expanded: Boolean,
  onToggleExpand: () -> Unit,
  onOpenModels: () -> Unit,
  onBack: () -> Unit,
  onClose: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.weight(1f)
    ) {
      Text(
        text = "←",
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.primary,
        modifier = Modifier
          .clip(CircleShape)
          .clickable(onClick = onBack)
          .padding(horizontal = 6.dp, vertical = 2.dp)
      )
      Column(modifier = Modifier.clickable(onClick = onOpenModels)) {
        Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
        Text("Local • $modelLabel", fontSize = 11.sp, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Box(
        modifier = Modifier
          .clip(RoundedCornerShape(10.dp))
          .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
          .clickable {
            RichHaptics.perform(HapticPattern.TICK)
            onToggleExpand()
          }
          .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = if (expanded) "Compact" else "Expand",
          fontSize = 11.sp,
          fontWeight = FontWeight.Medium,
          color = accent
        )
      }
      IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
        Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(17.dp))
      }
    }
  }
}

@Composable
private fun TextEditorToolbarRow(
  label: String,
  charCount: Int,
  accent: Color,
  onPaste: () -> Unit,
  onClear: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Text(
      text = if (charCount > 0) "$label • $charCount chars" else label,
      fontSize = 11.5.sp,
      fontWeight = FontWeight.Medium,
      color = MaterialTheme.colors.secondary
    )
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Paste",
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = accent,
        modifier = Modifier
          .clip(RoundedCornerShape(8.dp))
          .clickable(onClick = onPaste)
          .padding(horizontal = 6.dp, vertical = 2.dp)
      )
      if (charCount > 0) {
        Text(
          text = "Clear",
          fontSize = 11.5.sp,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colors.secondary,
          modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClear)
            .padding(horizontal = 6.dp, vertical = 2.dp)
        )
      }
    }
  }
}

@Composable
private fun LocalWritingAssistantPanel(
  draftText: String,
  activeModelName: String,
  accent: Color,
  onOpenModels: () -> Unit,
  onBack: () -> Unit,
  onClose: () -> Unit,
  onApply: (String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  var expanded by remember { mutableStateOf(draftText.length > 240) }
  var workingText by remember(draftText) { mutableStateOf(draftText) }
  var selectedStyle by remember { mutableStateOf<AiWritingStyle?>(AiWritingStyle.POLISHED) }
  var customNote by remember { mutableStateOf("") }
  var resultText by remember { mutableStateOf<String?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var progressNote by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var job by remember { mutableStateOf<Job?>(null) }

  DisposableEffect(Unit) { onDispose { job?.cancel() } }

  fun runRewrite() {
    val src = workingText.trim()
    val note = customNote.trim()
    if (src.isEmpty() && note.isEmpty()) return

    job?.cancel()
    loading = true
    errorText = null
    progressNote = null
    job = scope.launch {
      try {
        if (src.length <= LOCAL_AI_CHUNK_LIMIT) {
          progressNote = "Running locally on-device..."
          val res = FlexLocalAiManager.rewriteWithStyleLocal(src, selectedStyle, note)
          res.onSuccess {
            resultText = it
            RichHaptics.perform(HapticPattern.SUCCESS)
          }.onFailure { err ->
            if (err !is CancellationException) {
              errorText = err.message ?: "Local rewrite failed"
              RichHaptics.perform(HapticPattern.ERROR)
            }
          }
        } else {
          val chunks = splitTextForLocalAi(src, LOCAL_AI_CHUNK_LIMIT)
          val combined = StringBuilder()
          var failed: Throwable? = null
                    for ((idx, chunk) in chunks.withIndex()) {
            progressNote = "Processing part ${idx + 1} / ${chunks.size}..."
            val res = FlexLocalAiManager.rewriteWithStyleLocal(chunk.text, selectedStyle, note)
            val err = res.exceptionOrNull()
            if (err != null) {
              failed = err
              break
            }
            val chunkOut = res.getOrNull().orEmpty()
            combined.append(chunkOut.trim())
            if (idx < chunks.lastIndex) {
              combined.append(chunk.trailingSeparator)
            }
            resultText = combined.toString()
          }

          if (failed != null) {
            if (failed !is CancellationException) {
              errorText = failed?.message ?: "Local rewrite failed"
              RichHaptics.perform(HapticPattern.ERROR)
            }
          } else {
            RichHaptics.perform(HapticPattern.SUCCESS)
          }
        }
      } finally {
        loading = false
        progressNote = null
      }
    }
  }

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp, vertical = 4.dp)
      .heightIn(max = if (expanded) 640.dp else 440.dp),
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp,
    blurRadius = 8.dp
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      LocalToolPanelHeader(
        title = "AI Writing Assistant",
        modelLabel = activeModelName,
        accent = accent,
        expanded = expanded,
        onToggleExpand = { expanded = !expanded },
        onOpenModels = onOpenModels,
        onBack = onBack,
        onClose = onClose
      )

      // Прокручиваемая рабочая область (шапка и кнопки снизу всегда остаются на экране)
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f, fill = false)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          AiWritingStyle.entries.forEach { style ->
            val active = selectedStyle == style
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(if (active) accent.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  selectedStyle = style
                  if (workingText.isNotBlank() && workingText.length <= LOCAL_AI_CHUNK_LIMIT && !loading) {
                    runRewrite()
                  }
                }
                .padding(horizontal = 11.dp, vertical = 6.dp)
            ) {
              Text(
                text = style.label,
                fontSize = 12.5.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = if (active) accent else MaterialTheme.colors.onSurface
              )
            }
          }
        }

        TextEditorToolbarRow(
          label = "Text",
          charCount = workingText.length,
          accent = accent,
          onPaste = {
            clipboard.getText()?.text?.takeIf { it.isNotEmpty() }?.let { pasted ->
              workingText = if (workingText.isBlank()) pasted else "$workingText\n$pasted"
            }
          },
          onClear = { workingText = "" }
        )

        OutlinedTextField(
          value = workingText,
          onValueChange = { workingText = it },
          placeholder = { Text("Write or paste your message (supports large texts)...") },
          singleLine = false,
          maxLines = if (expanded) 10 else 5,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp, max = if (expanded) 210.dp else 128.dp)
        )

        OutlinedTextField(
          value = customNote,
          onValueChange = { customNote = it },
          placeholder = {
            Text(
              if (workingText.isBlank()) "Or write a prompt: what should local AI write?"
              else "Optional instruction (e.g. shorter / formal / keep structure)"
            )
          },
          singleLine = false,
          maxLines = if (expanded) 5 else 3,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp, max = if (expanded) 128.dp else 88.dp)
        )

        if (loading) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
            Text(progressNote ?: "Running locally on-device...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
          }
        }

        if (errorText != null) {
          Text(errorText!!, fontSize = 12.5.sp, color = MaterialTheme.colors.error)
        }

        if (resultText != null) {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = "Result • ${resultText!!.length} chars",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = accent
              )
              Text(
                text = "Copy",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent,
                modifier = Modifier
                  .clip(RoundedCornerShape(8.dp))
                  .clickable {
                    clipboard.setText(AnnotatedString(resultText!!))
                    showToast("Copied")
                  }
                  .padding(horizontal = 6.dp, vertical = 2.dp)
              )
            }
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp, max = if (expanded) 240.dp else 160.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(accent.copy(alpha = 0.10f))
                .verticalScroll(rememberScrollState())
                .padding(10.dp)
            ) {
              SelectionContainer {
                Text(resultText!!, fontSize = 14.sp, color = MaterialTheme.colors.onSurface)
              }
            }
          }
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (loading) {
          OutlinedButton(
            onClick = {
              job?.cancel()
              loading = false
              progressNote = null
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text("Stop", color = MaterialTheme.colors.error)
          }
        } else {
          OutlinedButton(
            onClick = { runRewrite() },
            enabled = workingText.isNotBlank() || customNote.isNotBlank(),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text(if (resultText == null) "Generate" else "Retry")
          }
        }
        if (resultText != null) {
          Button(
            onClick = {
              RichHaptics.perform(HapticPattern.SUCCESS)
              onApply(resultText!!)
            },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
            modifier = Modifier.weight(1.2f)
          ) {
            Text("Apply")
          }
        }
      }
    }
  }
}

@Composable
private fun LocalOrthographyCheckerPanel(
  draftText: String,
  activeModelName: String,
  accent: Color,
  onOpenModels: () -> Unit,
  onBack: () -> Unit,
  onClose: () -> Unit,
  onApply: (String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  var expanded by remember { mutableStateOf(draftText.length > 240) }
  var workingText by remember(draftText) { mutableStateOf(draftText) }
  var result by remember { mutableStateOf<ChunkedOrthographyDisplay?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var progressNote by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var job by remember { mutableStateOf<Job?>(null) }

  DisposableEffect(Unit) { onDispose { job?.cancel() } }

  fun runCheck() {
    val src = workingText.trim()
    if (src.isEmpty()) {
      errorText = "Write or paste text to check first."
      return
    }
    job?.cancel()
    loading = true
    errorText = null
    progressNote = null
    job = scope.launch {
      try {
        if (src.length <= LOCAL_AI_CHUNK_LIMIT) {
          progressNote = "Checking offline on-device..."
          val res = FlexLocalAiManager.checkOrthographyLocal(src)
          res.onSuccess { r ->
            result = ChunkedOrthographyDisplay(
              correctedText = r.correctedText,
              summary = r.summary,
              hasChanges = r.hasChanges
            )
            RichHaptics.perform(HapticPattern.SUCCESS)
          }.onFailure { err ->
            if (err !is CancellationException) {
              errorText = err.message ?: "Local check failed"
              RichHaptics.perform(HapticPattern.ERROR)
            }
          }
        } else {
          val chunks = splitTextForLocalAi(src, LOCAL_AI_CHUNK_LIMIT)
          val combined = StringBuilder()
          var anyChanges = false
          var changedParts = 0
          var failed: Throwable? = null

                   for ((idx, chunk) in chunks.withIndex()) {
            progressNote = "Checking part ${idx + 1} / ${chunks.size}..."
            val res = FlexLocalAiManager.checkOrthographyLocal(chunk.text)
            val err = res.exceptionOrNull()
            if (err != null) {
              failed = err
              break
            }
            val r = res.getOrNull() ?: break
            if (r.hasChanges) {
              anyChanges = true
              changedParts++
            }
            combined.append(r.correctedText.trim())
            if (idx < chunks.lastIndex) {
              combined.append(chunk.trailingSeparator)
            }
            result = ChunkedOrthographyDisplay(
              correctedText = combined.toString(),
              summary = if (idx < chunks.lastIndex) {
                "Checked ${idx + 1} / ${chunks.size} parts..."
              } else if (anyChanges) {
                "Checked ${chunks.size} parts • Fixed issues in $changedParts"
              } else {
                "Checked ${chunks.size} parts • No issues found"
              },
              hasChanges = anyChanges
            )
          }

          if (failed != null) {
            if (failed !is CancellationException) {
              errorText = failed?.message ?: "Local check failed"
              RichHaptics.perform(HapticPattern.ERROR)
            }
          } else {
            RichHaptics.perform(HapticPattern.SUCCESS)
          }
        }
      } finally {
        loading = false
        progressNote = null
      }
    }
  }

  LaunchedEffect(draftText) {
    if (draftText.isNotBlank() && result == null && !loading) {
      runCheck()
    }
  }

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp, vertical = 4.dp)
      .heightIn(max = if (expanded) 640.dp else 440.dp),
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp,
    blurRadius = 8.dp
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      LocalToolPanelHeader(
        title = "Orthography Checker",
        modelLabel = activeModelName,
        accent = accent,
        expanded = expanded,
        onToggleExpand = { expanded = !expanded },
        onOpenModels = onOpenModels,
        onBack = onBack,
        onClose = onClose
      )

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f, fill = false)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        TextEditorToolbarRow(
          label = "Text to check",
          charCount = workingText.length,
          accent = accent,
          onPaste = {
            clipboard.getText()?.text?.takeIf { it.isNotEmpty() }?.let { pasted ->
              workingText = if (workingText.isBlank()) pasted else "$workingText\n$pasted"
            }
          },
          onClear = {
            workingText = ""
            result = null
          }
        )

        OutlinedTextField(
          value = workingText,
          onValueChange = { workingText = it },
          placeholder = { Text("Write or paste text to check spelling & grammar...") },
          singleLine = false,
          maxLines = if (expanded) 10 else 5,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp, max = if (expanded) 210.dp else 128.dp)
        )

        if (loading) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
            Text(progressNote ?: "Checking offline on-device...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
          }
        }

        if (errorText != null) {
          Text(errorText!!, fontSize = 12.5.sp, color = MaterialTheme.colors.error)
        }

        result?.let { r ->
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = r.summary,
              fontSize = 12.5.sp,
              fontWeight = FontWeight.Medium,
              color = if (r.hasChanges) accent else SimplexGreen,
              modifier = Modifier.weight(1f)
            )
            Text(
              text = "Copy",
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold,
              color = accent,
              modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                  clipboard.setText(AnnotatedString(r.correctedText))
                  showToast("Copied")
                }
                .padding(horizontal = 6.dp, vertical = 2.dp)
            )
          }
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 56.dp, max = if (expanded) 240.dp else 160.dp)
              .clip(RoundedCornerShape(14.dp))
              .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
              .verticalScroll(rememberScrollState())
              .padding(10.dp)
          ) {
            SelectionContainer {
              Text(r.correctedText, fontSize = 14.sp, color = MaterialTheme.colors.onSurface)
            }
          }
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (loading) {
          OutlinedButton(
            onClick = {
              job?.cancel()
              loading = false
              progressNote = null
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text("Stop", color = MaterialTheme.colors.error)
          }
        } else {
          OutlinedButton(
            onClick = { runCheck() },
            enabled = workingText.isNotBlank(),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text(if (result == null) "Check" else "Recheck")
          }
        }
        val fixed = result
        if (fixed != null && (fixed.hasChanges || fixed.correctedText != draftText)) {
          Button(
            onClick = {
              RichHaptics.perform(HapticPattern.SUCCESS)
              onApply(fixed.correctedText)
            },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
            modifier = Modifier.weight(1.2f)
          ) {
            Text(if (fixed.hasChanges) "Apply Fix" else "Apply")
          }
        }
      }
    }
  }
}

/**
 * Менеджер локальных LiteRT-LM моделей (.litertlm) для офлайн AI Helper
 */
@Composable
fun FlexLocalAiModelsModal(onDismiss: () -> Unit) {
  BackHandler(onBack = onDismiss)
  val scope = rememberCoroutineScope()
  val cfg = FlexLocalAiManager.configState.value
  val installed = FlexLocalAiManager.installedModelsState.value
  val downloadProg = FlexLocalAiManager.downloadProgressState.value
  val loadedInRam = FlexLocalAiManager.isModelLoadedInRamState.value
  val accent = Color(0xFF7C4DFF)
  var errorText by remember { mutableStateOf<String?>(null) }
  var partialRefreshTick by remember { mutableStateOf(0) }

  LaunchedEffect(Unit) {
    FlexLocalAiManager.refreshInstalledModels()
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .clickable(onClick = onDismiss),
    contentAlignment = Alignment.Center
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 28.dp)
        .clickable(enabled = false) {},
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("Local AI Helper Models", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
            Text(
              text = "Offline LiteRT-LM • 0 limits • 100% private",
              fontSize = 12.sp,
              color = accent
            )
          }
          IconButton(onClick = onDismiss) {
            Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary)
          }
        }

        // Выбор бэкенда (Auto / CPU / GPU)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          LocalAiBackendPref.entries.forEach { pref ->
            val sel = cfg.backendPref == pref
            Box(
              modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(if (sel) accent.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  FlexLocalAiManager.setBackendPref(pref)
                }
                .padding(vertical = 8.dp),
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = pref.label,
                fontSize = 11.5.sp,
                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                color = if (sel) accent else MaterialTheme.colors.onSurface,
                maxLines = 1
              )
            }
          }
        }

        // Ограничитель скорости загрузки (чтобы не вешать роутер / VPN)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text("Download speed cap (router-safe)", fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(2 to "2 MB/s", 4 to "4 MB/s", 8 to "8 MB/s", 0 to "Max").forEach { (limit, label) ->
              val sel = cfg.downloadSpeedLimitMBs == limit
              Box(
                modifier = Modifier
                  .weight(1f)
                  .clip(RoundedCornerShape(10.dp))
                  .background(if (sel) accent.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                  .clickable {
                    RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                    FlexLocalAiManager.setDownloadSpeedLimitMBs(limit)
                  }
                  .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = label,
                  fontSize = 11.5.sp,
                  fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                  color = if (sel) accent else MaterialTheme.colors.onSurface
                )
              }
            }
          }
        }

        if (errorText != null) {
          Text(errorText!!, fontSize = 12.sp, color = MaterialTheme.colors.error)
        }

        // Прогресс активной загрузки + статус автодокачки
        downloadProg?.let { p ->
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(16.dp))
              .background(accent.copy(alpha = 0.12f))
              .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
              Text("Downloading ${p.fileName}", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface)
              Text(
                text = "Pause",
                fontSize = 12.sp,
                color = MaterialTheme.colors.error,
                modifier = Modifier.clickable {
                  FlexLocalAiManager.cancelDownload()
                  partialRefreshTick++
                }
              )
            }
            if (p.fraction >= 0f) {
              LinearProgressIndicator(progress = p.fraction, modifier = Modifier.fillMaxWidth(), color = accent)
              val pct = (p.fraction * 100f).roundToInt()
              val mbDone = p.downloadedBytes / (1024L * 1024L)
              val mbTot = p.totalBytes / (1024L * 1024L)
              Text("$pct% • $mbDone / $mbTot MB", fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
            } else {
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = accent)
            }
            if (p.statusNote.isNotBlank()) {
              Text(p.statusNote, fontSize = 11.5.sp, color = accent)
            }
          }
        }

        // Список рекомендованных открытых .litertlm моделей
        FlexLocalAiManager.presets.forEach { preset ->
          val installedItem = installed.firstOrNull { it.fileName.equals(preset.fileName, ignoreCase = true) }
          val isSelected = installedItem != null && cfg.selectedModelPath == installedItem.filePath
          val isDownloadingThis = downloadProg?.presetId == preset.id
          val partialBytes = remember(preset.id, downloadProg, partialRefreshTick, installed) {
            FlexLocalAiManager.partialDownloadBytes(preset)
          }

          Column(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(16.dp))
              .background(if (isSelected) accent.copy(alpha = 0.15f) else MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
              .border(
                width = if (isSelected) 1.dp else 0.dp,
                color = if (isSelected) accent else Color.Transparent,
                shape = RoundedCornerShape(16.dp)
              )
              .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(preset.displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface)
                Text("${preset.sizeLabel} • ${preset.fileName}", fontSize = 11.sp, color = MaterialTheme.colors.secondary)
              }
              if (isSelected) {
                Icon(painterResource(MR.images.ic_check), null, tint = accent, modifier = Modifier.size(18.dp))
              }
            }
            Text(preset.description, fontSize = 12.sp, color = MaterialTheme.colors.secondary)

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              if (installedItem != null) {
                Button(
                  onClick = {
                    FlexLocalAiManager.selectModel(installedItem.filePath)
                    RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                    onDismiss()
                  },
                  enabled = !isSelected,
                  shape = RoundedCornerShape(12.dp),
                  colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
                  modifier = Modifier.weight(1f)
                ) {
                  Text(if (isSelected) "Active" else "Use Model", fontSize = 12.5.sp)
                }
                OutlinedButton(
                  onClick = {
                    scope.launch {
                      FlexLocalAiManager.deleteModel(installedItem.filePath)
                      showToast("Model deleted")
                    }
                  },
                  shape = RoundedCornerShape(12.dp)
                ) {
                  Icon(painterResource(MR.images.ic_delete), null, tint = MaterialTheme.colors.error, modifier = Modifier.size(16.dp))
                }
              } else {
                val partialMb = partialBytes / (1024L * 1024L)
                Button(
                  onClick = {
                    errorText = null
                    scope.launch {
                      val res = FlexLocalAiManager.downloadPreset(preset)
                      partialRefreshTick++
                      res.onSuccess {
                        RichHaptics.perform(HapticPattern.SUCCESS)
                        showToast("${preset.displayName} ready!")
                      }.onFailure { err ->
                        if (err !is CancellationException) {
                          errorText = err.message ?: "Download failed"
                          RichHaptics.perform(HapticPattern.ERROR)
                        }
                      }
                    }
                  },
                  enabled = downloadProg == null && !isDownloadingThis,
                  shape = RoundedCornerShape(12.dp),
                  colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
                  modifier = Modifier.weight(1f)
                ) {
                  Text(
                    text = if (partialMb > 0L) "Resume ($partialMb MB saved)" else "Download (${preset.sizeLabel})",
                    fontSize = 13.sp
                  )
                }
                if (partialBytes > 0L && downloadProg == null) {
                  OutlinedButton(
                    onClick = {
                      FlexLocalAiManager.clearPartialDownload(preset)
                      partialRefreshTick++
                      showToast("Partial file cleared")
                    },
                    shape = RoundedCornerShape(12.dp)
                  ) {
                    Icon(painterResource(MR.images.ic_delete), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(16.dp))
                  }
                }
              }
            }
          }
        }

        // Дополнительные пользовательские .litertlm файлы, положенные вручную в папку моделей
        val customModels = installed.filter { ins ->
          FlexLocalAiManager.presets.none { it.fileName.equals(ins.fileName, ignoreCase = true) }
        }
        if (customModels.isNotEmpty()) {
          Divider()
          Text("Custom local models", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.secondary)
          customModels.forEach { m ->
            val isSel = cfg.selectedModelPath == m.filePath
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (isSel) accent.copy(alpha = 0.16f) else MaterialTheme.colors.onSurface.copy(alpha = 0.05f))
                .clickable {
                  FlexLocalAiManager.selectModel(m.filePath)
                  onDismiss()
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(m.displayName, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colors.onSurface)
                Text("${m.sizeBytes / (1024L * 1024L)} MB • ${m.fileName}", fontSize = 11.sp, color = MaterialTheme.colors.secondary)
              }
              if (isSel) Icon(painterResource(MR.images.ic_check), null, tint = accent, modifier = Modifier.size(16.dp))
            }
          }
        }

        if (loadedInRam) {
          OutlinedButton(
            onClick = {
              scope.launch {
                FlexLocalAiManager.unloadModelFromRam()
                showToast("Local model unloaded from RAM")
              }
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
          ) {
            Text("Unload from RAM (${FlexLocalAiRuntime.activeBackendName})")
          }
        }
      }
    }
  }
}
