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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.positionInWindow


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
          subtitle = "Rewrite tone, style or clarity completely offline",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (activeLocalModel == null) openLocalModelManager() else controller.openTool(FlexAiHelperTool.WRITING_ASSISTANT)
          }
        )

        AiHelperMenuButton(
          icon = rememberAiOrthographyPainter(),
          title = "Orthography Checker",
          subtitle = "Fix spelling, grammar & punctuation on-device",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (activeLocalModel == null) openLocalModelManager() else controller.openTool(FlexAiHelperTool.ORTHOGRAPHY_CHECKER)
          }
        )
      }
    }
  }

  // 3. Активный локальный инструмент над строкой ввода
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
    IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
      Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(17.dp))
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
  var selectedStyle by remember { mutableStateOf<AiWritingStyle?>(AiWritingStyle.POLISHED) }
  var customNote by remember { mutableStateOf("") }
  var resultText by remember { mutableStateOf<String?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var job by remember { mutableStateOf<Job?>(null) }

  DisposableEffect(Unit) { onDispose { job?.cancel() } }

  fun runRewrite() {
    job?.cancel()
    loading = true
    errorText = null
    job = scope.launch {
      val res = FlexLocalAiManager.rewriteWithStyleLocal(draftText, selectedStyle, customNote)
      loading = false
      res.onSuccess {
        resultText = it
        RichHaptics.perform(HapticPattern.SUCCESS)
      }.onFailure {
        errorText = it.message ?: "Local rewrite failed"
        RichHaptics.perform(HapticPattern.ERROR)
      }
    }
  }

  LiquidGlassSurface(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp,
    blurRadius = 8.dp
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      LocalToolPanelHeader("AI Writing Assistant", activeModelName, accent, onOpenModels, onBack, onClose)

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
                if (draftText.isNotBlank() && !loading) runRewrite()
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

      OutlinedTextField(
        value = customNote,
        onValueChange = { customNote = it },
        placeholder = { Text(if (draftText.isBlank()) "What message should local AI write?" else "Optional instruction (e.g. shorter / warmer)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
      )

      if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
          Text("Running locally on-device...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
        }
      }

      if (errorText != null) {
        Text(errorText!!, fontSize = 12.5.sp, color = MaterialTheme.colors.error)
      }

      if (resultText != null) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.10f))
            .padding(10.dp)
        ) {
          Text(resultText!!, fontSize = 14.sp, color = MaterialTheme.colors.onSurface)
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
          onClick = { runRewrite() },
          enabled = !loading && (draftText.isNotBlank() || customNote.isNotBlank()),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier.weight(1f)
        ) {
          Text(if (resultText == null) "Generate" else "Retry")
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
  var result by remember { mutableStateOf<AiOrthographyResult?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }

  fun runCheck() {
    if (draftText.isBlank()) {
      errorText = "Type a message in the input bar first."
      return
    }
    loading = true
    errorText = null
    scope.launch {
      val res = FlexLocalAiManager.checkOrthographyLocal(draftText)
      loading = false
      res.onSuccess {
        result = it
        RichHaptics.perform(HapticPattern.SUCCESS)
      }.onFailure {
        errorText = it.message ?: "Local check failed"
        RichHaptics.perform(HapticPattern.ERROR)
      }
    }
  }

  LaunchedEffect(draftText) {
    if (draftText.isNotBlank() && result == null && !loading) {
      runCheck()
    }
  }

  LiquidGlassSurface(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp,
    blurRadius = 8.dp
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      LocalToolPanelHeader("Orthography Checker", activeModelName, accent, onOpenModels, onBack, onClose)

      if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
          Text("Checking offline on-device...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
        }
      }

      if (errorText != null) {
        Text(errorText!!, fontSize = 12.5.sp, color = MaterialTheme.colors.error)
      }

      result?.let { r ->
        Text(
          text = r.summary,
          fontSize = 12.5.sp,
          fontWeight = FontWeight.Medium,
          color = if (r.hasChanges) accent else SimplexGreen
        )
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
            .padding(10.dp)
        ) {
          Text(r.correctedText, fontSize = 14.sp, color = MaterialTheme.colors.onSurface)
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
          onClick = { runCheck() },
          enabled = !loading && draftText.isNotBlank(),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier.weight(1f)
        ) {
          Text("Recheck")
        }
        val fixed = result
        if (fixed != null && fixed.hasChanges) {
          Button(
            onClick = {
              RichHaptics.perform(HapticPattern.SUCCESS)
              onApply(fixed.correctedText)
            },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
            modifier = Modifier.weight(1.2f)
          ) {
            Text("Apply Fix")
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
                        if (err !is kotlinx.coroutines.CancellationException) {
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
