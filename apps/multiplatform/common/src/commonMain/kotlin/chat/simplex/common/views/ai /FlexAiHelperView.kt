package chat.simplex.common.views.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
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
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally


enum class FlexAiHelperTool {
  WRITING_ASSISTANT,
  ORTHOGRAPHY_CHECKER,
  MEDIA_GENERATION,
}

enum class FlexAiHelperStage {
  HIDDEN,
  LOGO_BUBBLE,
  MENU_THREE_ITEMS,
  ACTIVE_TOOL,
}

@Stable
class FlexAiHelperController {
  var stage by mutableStateOf(FlexAiHelperStage.HIDDEN)
  var activeTool by mutableStateOf<FlexAiHelperTool?>(null)

  fun onPaperclipLongPress() {
    FlexAiManager.ensureLoaded()
    stage = when (stage) {
      FlexAiHelperStage.HIDDEN -> FlexAiHelperStage.LOGO_BUBBLE
      else -> FlexAiHelperStage.HIDDEN
    }
    if (stage == FlexAiHelperStage.HIDDEN) {
      activeTool = null
    }
  }

  fun onLogoBubbleClick() {
    stage = FlexAiHelperStage.MENU_THREE_ITEMS
    activeTool = null
  }

  fun openTool(tool: FlexAiHelperTool) {
    activeTool = tool
    stage = FlexAiHelperStage.ACTIVE_TOOL
  }

  fun backToMenu() {
    activeTool = null
    stage = FlexAiHelperStage.MENU_THREE_ITEMS
  }

  fun close() {
    stage = FlexAiHelperStage.HIDDEN
    activeTool = null
  }
}

@Composable
fun rememberFlexAiHelperController(chatId: String): FlexAiHelperController {
  val controller = remember(chatId) { FlexAiHelperController() }
  LaunchedEffect(Unit) {
    FlexAiManager.ensureLoaded()
  }
  return controller
}

/**
 * Рендерится прямо над строкой ввода сообщения в ComposeView.kt
 */
@Composable
fun FlexAiHelperAnchorBar(
  controller: FlexAiHelperController,
  draftText: String,
  onApplyText: (String) -> Unit,
  onAttachGeneratedMedia: (AiGeneratedMedia) -> Unit,
) {
  val cfg = FlexAiManager.configState.value
  val accent = cfg.activeProvider.brandAccentColor()

  val openConfigModal = {
    ModalManager.fullscreen.showCustomModal { close ->
      FlexAiConfigModal(onDismiss = close)
    }
  }
  val openModelPickerModal = {
    ModalManager.fullscreen.showCustomModal { close ->
      FlexAiModelPickerModal(
        onOpenApiKeys = {
          close()
          openConfigModal()
        },
        onDismiss = close
      )
    }
  }

    // 1. Плавающий bubble с логотипом используемого AI (выезжает правее, не пересекаясь с Portal)
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.LOGO_BUBBLE,
    enter = fadeIn() + slideInHorizontally(initialOffsetX = { -it / 2 }) + scaleIn(initialScale = 0.85f),
    exit = fadeOut() + slideOutHorizontally(targetOffsetX = { -it / 2 }) + scaleOut(targetScale = 0.85f)
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 84.dp, end = 12.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
    ) {
      LiquidGlassSurface(
        modifier = Modifier
          .border(1.2.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(percent = 50))
          .clickable {
            RichHaptics.perform(HapticPattern.CLICK)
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
          AiProviderAvatarBadge(provider = cfg.activeProvider, size = 34.dp)
          Column {
            Text(
              text = cfg.activeProvider.shortName,
              fontSize = 13.5.sp,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.onSurface
            )
            Text(
              text = if (cfg.isConfigured) "Tap for AI Helper" else "Tap to set API Key",
              fontSize = 11.sp,
              color = accent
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

  // 2. Меню из 3 пунктов прямо над строкой ввода
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.MENU_THREE_ITEMS,
    enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
    exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 8.dp, vertical = 4.dp),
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
                if (cfg.isConfigured) openModelPickerModal() else openConfigModal()
              }
              .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            AiProviderAvatarBadge(provider = cfg.activeProvider, size = 24.dp)
            Text(
              text = if (cfg.isConfigured) "${cfg.activeProvider.shortName} • ${cfg.activeModel}" else "Configure AI API Key",
              fontSize = 12.5.sp,
              fontWeight = FontWeight.SemiBold,
              color = accent,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.widthIn(max = 220.dp)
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
          subtitle = "Rewrite tone, style, clarity or generate draft",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (!cfg.isConfigured) openConfigModal() else controller.openTool(FlexAiHelperTool.WRITING_ASSISTANT)
          }
        )

        AiHelperMenuButton(
          icon = rememberAiOrthographyPainter(),
          title = "Orthography Checker",
          subtitle = "Fix spelling, grammar & punctuation in your draft",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (!cfg.isConfigured) openConfigModal() else controller.openTool(FlexAiHelperTool.ORTHOGRAPHY_CHECKER)
          }
        )

        AiHelperMenuButton(
          icon = rememberAiMediaGenPainter(),
          title = "Media Generation",
          subtitle = "Generate an Image or Video and attach to chat",
          accent = accent,
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (!cfg.isConfigured) openConfigModal() else controller.openTool(FlexAiHelperTool.MEDIA_GENERATION)
          }
        )
      }
    }
  }

  // 3. Активный инструмент над строкой ввода
  AnimatedVisibility(
    visible = controller.stage == FlexAiHelperStage.ACTIVE_TOOL && controller.activeTool != null,
    enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
    exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
  ) {
    when (controller.activeTool) {
      FlexAiHelperTool.WRITING_ASSISTANT -> WritingAssistantPanel(
        draftText = draftText,
        cfg = cfg,
        onBack = { controller.backToMenu() },
        onClose = { controller.close() },
        onApply = { newText ->
          onApplyText(newText)
          controller.close()
        }
      )
      FlexAiHelperTool.ORTHOGRAPHY_CHECKER -> OrthographyCheckerPanel(
        draftText = draftText,
        cfg = cfg,
        onBack = { controller.backToMenu() },
        onClose = { controller.close() },
        onApply = { fixedText ->
          onApplyText(fixedText)
          controller.close()
        }
      )
      FlexAiHelperTool.MEDIA_GENERATION -> MediaGenerationPanel(
        initialPrompt = draftText,
        cfg = cfg,
        onOpenConfig = openConfigModal,
        onBack = { controller.backToMenu() },
        onClose = { controller.close() },
        onAttach = { media ->
          onAttachGeneratedMedia(media)
          controller.close()
        }
      )
      null -> {}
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
private fun AiToolPanelHeader(
  title: String,
  cfg: FlexAiConfig,
  onBack: () -> Unit,
  onClose: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
      AiProviderLogoMark(provider = cfg.activeProvider, size = 18.dp)
      Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
    }
    IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
      Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(17.dp))
    }
  }
}

@Composable
private fun WritingAssistantPanel(
  draftText: String,
  cfg: FlexAiConfig,
  onBack: () -> Unit,
  onClose: () -> Unit,
  onApply: (String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val accent = cfg.activeProvider.brandAccentColor()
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
      val res = FlexAiManager.rewriteWithStyle(draftText, selectedStyle, customNote)
      loading = false
      res.onSuccess {
        resultText = it
        RichHaptics.perform(HapticPattern.SUCCESS)
      }.onFailure {
        errorText = it.message ?: "Failed to rewrite"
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
      AiToolPanelHeader("AI Writing Assistant", cfg, onBack, onClose)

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
        placeholder = { Text(if (draftText.isBlank()) "What message should AI write?" else "Optional instruction (e.g. translate to English)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
      )

      if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
          Text("Rewriting with ${cfg.activeProvider.shortName}...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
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
private fun OrthographyCheckerPanel(
  draftText: String,
  cfg: FlexAiConfig,
  onBack: () -> Unit,
  onClose: () -> Unit,
  onApply: (String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val accent = cfg.activeProvider.brandAccentColor()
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
      val res = FlexAiManager.checkOrthography(draftText)
      loading = false
      res.onSuccess {
        result = it
        RichHaptics.perform(HapticPattern.SUCCESS)
      }.onFailure {
        errorText = it.message ?: "Check failed"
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
      AiToolPanelHeader("Orthography Checker", cfg, onBack, onClose)

      if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
          Text("Checking spelling & punctuation...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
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

@Composable
private fun MediaGenerationPanel(
  initialPrompt: String,
  cfg: FlexAiConfig,
  onOpenConfig: () -> Unit,
  onBack: () -> Unit,
  onClose: () -> Unit,
  onAttach: (AiGeneratedMedia) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val accent = cfg.activeProvider.brandAccentColor()
  var mediaType by remember { mutableStateOf(AiMediaType.IMAGE) }
  var prompt by remember { mutableStateOf(initialPrompt.trim()) }
  var progressText by remember { mutableStateOf<String?>(null) }
  var generated by remember { mutableStateOf<AiGeneratedMedia?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var job by remember { mutableStateOf<Job?>(null) }

  DisposableEffect(Unit) { onDispose { job?.cancel() } }

  val previewBitmap by rememberLocalImageBitmap(
    if (generated?.mediaType == AiMediaType.IMAGE) generated?.file?.absolutePath else null
  )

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
      AiToolPanelHeader("Media Generation", cfg, onBack, onClose)

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        AiMediaType.entries.forEach { t ->
          val active = mediaType == t
          Box(
            modifier = Modifier
              .weight(1f)
              .clip(RoundedCornerShape(12.dp))
              .background(if (active) accent.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
              .clickable(enabled = !loading) {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                mediaType = t
              }
              .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = t.label,
              fontSize = 13.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color = if (active) accent else MaterialTheme.colors.onSurface
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "Model: ${if (mediaType == AiMediaType.IMAGE) cfg.activeImageModel else cfg.activeVideoModel}",
          fontSize = 11.5.sp,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f)
        )
        Text(
          text = "Change",
          fontSize = 11.5.sp,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.primary,
          modifier = Modifier.clickable(onClick = onOpenConfig).padding(start = 8.dp)
        )
      }

      OutlinedTextField(
        value = prompt,
        onValueChange = { prompt = it },
        placeholder = { Text("Describe the ${mediaType.label.lowercase()} to generate...") },
        maxLines = 3,
        modifier = Modifier.fillMaxWidth()
      )

      if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
          Text(progressText ?: "Generating...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
        }
      }

      if (errorText != null) {
        Text(errorText!!, fontSize = 12.5.sp, color = MaterialTheme.colors.error)
      }

      generated?.let { media ->
        if (media.mediaType == AiMediaType.IMAGE && previewBitmap != null) {
          Image(
            bitmap = previewBitmap!!,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
              .fillMaxWidth()
              .height(160.dp)
              .clip(RoundedCornerShape(14.dp))
          )
        } else if (media.mediaType == AiMediaType.VIDEO) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(accent.copy(alpha = 0.12f))
              .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Icon(painterResource(MR.images.ic_videocam), null, tint = accent, modifier = Modifier.size(20.dp))
            Text("Video ready: ${media.file.name}", fontSize = 13.sp, color = MaterialTheme.colors.onSurface)
          }
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (loading) {
          OutlinedButton(
            onClick = {
              job?.cancel()
              loading = false
              progressText = null
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
          ) {
            Text("Cancel", color = MaterialTheme.colors.error)
          }
        } else {
          OutlinedButton(
            onClick = {
              loading = true
              errorText = null
              generated = null
              job = scope.launch {
                val res = FlexAiManager.generateMedia(prompt, mediaType) { status ->
                  scope.launch { progressText = status }
                }
                loading = false
                progressText = null
                res.onSuccess {
                  generated = it
                  RichHaptics.perform(HapticPattern.SUCCESS)
                }.onFailure {
                  errorText = it.message ?: "Generation failed"
                  RichHaptics.perform(HapticPattern.ERROR)
                }
              }
            },
            enabled = prompt.isNotBlank(),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text(if (generated == null) "Generate" else "Regenerate")
          }
          val ready = generated
          if (ready != null) {
            Button(
              onClick = {
                RichHaptics.perform(HapticPattern.SUCCESS)
                onAttach(ready)
              },
              shape = RoundedCornerShape(14.dp),
              colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
              modifier = Modifier.weight(1.3f)
            ) {
              Text("Attach to Chat")
            }
          }
        }
      }
    }
  }
}
