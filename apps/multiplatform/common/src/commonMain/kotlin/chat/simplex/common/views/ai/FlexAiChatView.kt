package chat.simplex.common.views.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.chat.AttachmentSelection
import chat.simplex.common.views.chat.ComposeState
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import java.io.File
import java.net.URI
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit


private fun resolveAttachmentOption(vararg keywords: String): AttachmentOption? {
  val clazz = AttachmentOption::class.java
  val candidates = LinkedHashMap<String, AttachmentOption>()

  fun tryCollectClass(cls: Class<*>) {
    if (!clazz.isAssignableFrom(cls)) return
    val inst = runCatching {
      cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
    }.getOrNull() ?: runCatching {
      cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }.getOrNull()
    val opt = inst as? AttachmentOption ?: return
    val key = cls.simpleName.ifBlank { opt.toString() }
    candidates[key] = opt
  }

  // 1. Если AttachmentOption — enum class
  clazz.enumConstants?.forEach { constant ->
    val opt = constant as? AttachmentOption ?: return@forEach
    val key = (constant as? Enum<*>)?.name ?: opt.toString()
    candidates[key] = opt
  }

  // 2. Если AttachmentOption — sealed class с вложенными object / data object
  clazz.declaredClasses.forEach { nested ->
    tryCollectClass(nested)
  }

  // 3. Резерв для Android 14+ / JVM 17+, если подклассы sealed class объявлены вне тела класса
  if (candidates.isEmpty()) {
    runCatching {
      val permitted = clazz.javaClass.getMethod("getPermittedSubclasses").invoke(clazz) as? Array<*>
      permitted?.forEach { item ->
        (item as? Class<*>)?.let { tryCollectClass(it) }
      }
    }
  }

  for (kw in keywords) {
    val match = candidates.entries.firstOrNull { (name, _) ->
      name.contains(kw, ignoreCase = true)
    }?.value
    if (match != null) return match
  }
  return candidates.values.firstOrNull()
}

private fun resolveCleanAiBadgeName(
  currentUrl: String,
  displayHost: String,
  provider: AiProvider,
): String {
  val normalizedHost = displayHost.trim().lowercase().removePrefix("www.")
  val matchedSite = FlexWebAiSite.entries.firstOrNull { site ->
    currentUrl.equals(site.url, ignoreCase = true) ||
      (normalizedHost.isNotEmpty() && site.url.lowercase().contains(normalizedHost))
  }
  if (matchedSite != null) {
    return matchedSite.label.substringBefore(" (").trim()
  }

  val fromHost = when {
    normalizedHost.contains("gemini.google") -> "Gemini"
    normalizedHost.contains("aistudio.google") -> "AI Studio"
    normalizedHost.contains("chatgpt") || normalizedHost.contains("openai") -> "ChatGPT"
    normalizedHost.contains("claude.ai") || normalizedHost.contains("anthropic") -> "Claude"
    normalizedHost.contains("deepseek") -> "DeepSeek"
    normalizedHost.contains("perplexity") -> "Perplexity"
    normalizedHost.contains("grok") || normalizedHost.contains("x.ai") -> "Grok"
    normalizedHost.contains("qwen") -> "Qwen"
    normalizedHost.contains("mistral") -> "Mistral"
    normalizedHost.contains("duck.ai") -> "Duck.ai"
    normalizedHost.isNotEmpty() -> normalizedHost.substringBefore('.').replaceFirstChar { it.uppercase() }
    else -> ""
  }
  if (fromHost.isNotBlank()) return fromHost
  return if (provider == AiProvider.CUSTOM) "Web AI" else provider.shortName
}

/**
 * Карточка «AI Chat» в списке чатов:
 * название «AI Chat» + аккуратная капсула с названием выбранного ИИ без дублирования и URL.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FlexAiLiquidCapsuleBadge(
  modifier: Modifier = Modifier,
  height: Dp = 48.dp,
  minWidth: Dp = height,
  horizontalPadding: Dp = 12.dp,
  fontSize: TextUnit = 17.sp,
  letterSpacing: TextUnit = 1.2.sp,
  blurRadius: Dp = 6.dp,
  useBackdrop: Boolean = false,
  accentColor: Color = MaterialTheme.colors.primary,
) {
  val isLight = MaterialTheme.colors.isLight
  val dynamic = LocalFlexDynamicPalette.current
  val hasLiveBackdrop = useBackdrop && LocalChatBackdrop.current != null
  val tertiaryAccent = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary
    ?: lerp(accentColor, if (isLight) Color(0xFF5B6BFF) else Color(0xFF9EE7FF), 0.35f)

  val capsuleShape = remember { RoundedCornerShape(percent = 50) }
  val cornerRadius = height / 2f

  val glassTint = remember(isLight, accentColor, hasLiveBackdrop, dynamic) {
    if (dynamic != null) {
      val base = if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
      lerp(base, if (isLight) dynamic.primaryContainer else accentColor, if (isLight) 0.24f else 0.28f)
        .copy(alpha = if (hasLiveBackdrop) (if (isLight) 0.44f else 0.48f) else (if (isLight) 0.92f else 0.88f))
    } else if (isLight) {
      lerp(Color(0xFFF3FAFF), accentColor, 0.18f)
        .copy(alpha = if (hasLiveBackdrop) 0.44f else 0.92f)
    } else {
      lerp(Color(0xFF0A141C), accentColor, 0.26f)
        .copy(alpha = if (hasLiveBackdrop) 0.48f else 0.90f)
    }
  }

  val sheenBrush = remember(isLight, accentColor, tertiaryAccent) {
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.62f),
          accentColor.copy(alpha = 0.10f),
          tertiaryAccent.copy(alpha = 0.18f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.20f),
          accentColor.copy(alpha = 0.16f),
          tertiaryAccent.copy(alpha = 0.22f)
        )
      }
    )
  }

  val rimBrush = remember(isLight, accentColor, tertiaryAccent) {
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.95f),
          accentColor.copy(alpha = 0.42f),
          tertiaryAccent.copy(alpha = 0.48f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.48f),
          accentColor.copy(alpha = 0.52f),
          tertiaryAccent.copy(alpha = 0.36f)
        )
      }
    )
  }

  val textBrush = remember(isLight, accentColor, tertiaryAccent) {
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          accentColor,
          lerp(accentColor, tertiaryAccent, 0.55f),
          lerp(accentColor, Color.Black, 0.18f)
        )
      } else {
        listOf(
          Color.White,
          lerp(Color.White, accentColor, 0.45f),
          lerp(accentColor, tertiaryAccent, 0.50f)
        )
      }
    )
  }

  val innerCapsule: @Composable (Modifier) -> Unit = { boxMod ->
    Box(
      modifier = boxMod
        .height(height)
        .widthIn(min = minWidth)
        .clip(capsuleShape)
        .background(glassTint)
        .background(sheenBrush)
        .border(width = 1.dp, brush = rimBrush, shape = capsuleShape)
        .padding(horizontal = horizontalPadding),
      contentAlignment = Alignment.Center
    ) {
      Text(
        text = "AI",
        style = TextStyle(
          brush = textBrush,
          fontSize = fontSize,
          fontWeight = FontWeight.ExtraBold,
          letterSpacing = letterSpacing
        ),
        maxLines = 1,
        softWrap = false
      )
    }
  }

  if (hasLiveBackdrop) {
    LiquidGlassSurface(
      modifier = modifier,
      shape = capsuleShape,
      cornerRadius = cornerRadius,
      blurRadius = blurRadius,
      tintColor = glassTint,
      contentColor = accentColor,
      useBackdrop = true,
      contentAlignment = Alignment.Center
    ) {
      innerCapsule(Modifier)
    }
  } else {
    innerCapsule(modifier)
  }
}


@Composable
fun FlexAiChatListRow(
  onClick: () -> Unit,
  onLongClick: (() -> Unit)? = null,
) {
  LaunchedEffect(Unit) {
    FlexWebAiStore.ensureLoaded()
    FlexAiServiceChoicePrefs.ensureLoaded()
  }
  val webCfg = FlexWebAiStore.configState.value
  val isChosen = FlexAiServiceChoicePrefs.chosenState.value
  val provider = webCfg.activeProvider
  val accent = provider.brandAccentColor()
  val badgeLabel = remember(webCfg.currentUrl, webCfg.displayHost, provider) {
    resolveCleanAiBadgeName(webCfg.currentUrl, webCfg.displayHost, provider)
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .combinedClickable(
        onClick = onClick,
        onLongClick = onLongClick
      )
      .padding(horizontal = 14.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    FlexAiLiquidCapsuleBadge(
  height = 48.dp,
  minWidth = 48.dp,
  horizontalPadding = 10.dp,
  fontSize = 17.sp,
  letterSpacing = 1.2.sp
)

    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.Center
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Text(
          text = "AI Chat",
          fontWeight = FontWeight.SemiBold,
          fontSize = 16.sp,
          color = MaterialTheme.colors.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        if (isChosen) {
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(percent = 50))
              .background(accent.copy(alpha = 0.16f))
              .border(0.75.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(percent = 50))
              .padding(horizontal = 9.dp, vertical = 2.5.dp)
          ) {
            Text(
              text = badgeLabel,
              color = accent,
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }

      if (!isChosen) {
        Spacer(Modifier.height(2.dp))
        Text(
          text = "Tap to choose AI service",
          fontSize = 13.5.sp,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}

/**
 * Полноэкранный API AI Chat (стриминг, Thinking, Vision по фото/видео, генерация фото/видео + кнопка перехода в отдельное WebView)
 */
@Composable
fun FlexAiChatView(close: () -> Unit) {
  BackHandler(onBack = close)

  val scope = rememberCoroutineScope()
  val view = LocalMultiplatformView()
  val clipboard = LocalClipboardManager.current
  val cfg = FlexAiManager.configState.value
  val modelsVer = FlexAiManager.fetchedModelsState.value
  val activeSessionId = FlexAiManager.activeSessionId.value
  val sessions = FlexAiManager.sessions
  val activeSession = sessions.firstOrNull { it.id == activeSessionId }
    ?: sessions.firstOrNull()
    ?: remember { FlexAiManager.getActiveSession() }
  val messages = activeSession.messages

  LaunchedEffect(Unit) {
    FlexAiManager.ensureLoaded()
    if (FlexAiManager.sessions.isEmpty()) {
      FlexAiManager.createNewSession()
    }
  }

  LaunchedEffect(sessions.size, activeSessionId) {
    if (sessions.isNotEmpty() && (activeSessionId == null || sessions.none { it.id == activeSessionId })) {
      FlexAiManager.selectSession(sessions.first().id)
    }
  }

  LaunchedEffect(cfg.activeProvider, cfg.isConfigured) {
    if (cfg.isConfigured && !FlexAiManager.getCategorizedModels(cfg.activeProvider).fetchedFromApi) {
      FlexAiManager.fetchAvailableModels(cfg.activeProvider, autoSelectForConfig = true)
    }
  }

  val activeModelDisplayName = remember(cfg.activeProvider, cfg.activeModel, modelsVer) {
    FlexAiManager.resolveModelDisplayName(cfg.activeProvider, cfg.activeModel)
  }

  var inputText by remember { mutableStateOf("") }
  var pendingMediaPath by remember { mutableStateOf<String?>(null) }
  var pendingMediaType by remember { mutableStateOf<AiMediaType?>(null) }
  var isImportingMedia by remember { mutableStateOf(false) }

  var mediaGenMode by remember { mutableStateOf<AiMediaType?>(null) }
  var mediaProgress by remember { mutableStateOf<String?>(null) }
  var isGenerating by remember { mutableStateOf(false) }
  var activeJob by remember { mutableStateOf<Job?>(null) }

  var showAttachMenu by remember { mutableStateOf(false) }
  var showConfigDialog by remember { mutableStateOf(false) }
  var showModelPicker by remember { mutableStateOf(false) }
  var showSessionsSheet by remember { mutableStateOf(false) }

  val dummyComposeState = remember { mutableStateOf(ComposeState(useLinkPreviews = false)) }
  val attachmentOption = remember { mutableStateOf<AttachmentOption?>(null) }

  fun launchAttachmentPicker(vararg keywords: String) {
    showAttachMenu = false
    val opt = resolveAttachmentOption(*keywords)
    if (opt != null) {
      attachmentOption.value = opt
    } else {
      showToast("Attachment picker option unavailable")
    }
  }

  fun handlePickedInputUri(uri: URI) {
    scope.launch(Dispatchers.Main) {
      isImportingMedia = true
      val res = FlexAiManager.importMediaUriToAiStorage(uri)
      isImportingMedia = false
      res.onSuccess { (file, type) ->
        pendingMediaPath = file.absolutePath
        pendingMediaType = type
        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
      }.onFailure { err ->
        RichHaptics.perform(HapticPattern.ERROR)
        showToast(err.message ?: "Unable to attach media")
      }
    }
  }

  AttachmentSelection(
    composeState = dummyComposeState,
    attachmentOption = attachmentOption,
    processPickedFile = { uri, _ ->
      if (uri != null) handlePickedInputUri(uri)
    },
    processPickedMedia = { uris, _ ->
      val first = uris.firstOrNull()
      if (first != null) handlePickedInputUri(first)
    }
  )

  val listState = rememberLazyListState()
  val backdropState = rememberChatBackdropState()

  LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
    if (messages.isNotEmpty()) {
      runCatching { listState.scrollToItem(messages.lastIndex) }
    }
  }

  DisposableEffect(Unit) {
    onDispose { activeJob?.cancel() }
  }

  fun cancelGeneration() {
    activeJob?.cancel()
    activeJob = null
    isGenerating = false
    mediaProgress = null
    FlexAiManager.persistSessions()
  }

  fun runChatCompletion(sessionId: String, historyForApi: List<AiChatMessage>) {
    val curCfg = FlexAiManager.currentConfig()
    val assistantId = "ai_msg_${Clock.System.now().toEpochMilliseconds()}_a"
    FlexAiManager.appendMessage(
      sessionId,
      AiChatMessage(
        id = assistantId,
        role = "assistant",
        text = "",
        thinking = "",
        modelUsed = FlexAiManager.resolveModelDisplayName(curCfg.activeProvider, curCfg.activeModel)
      )
    )
    isGenerating = true
    activeJob = scope.launch {
      val textBuf = StringBuilder()
      val thinkBuf = StringBuilder()
      var genImagePath: String? = null
      val res = FlexAiManager.streamChat(historyForApi) { textChunk, thinkChunk, imgFile ->
        if (textChunk.isNotEmpty()) textBuf.append(textChunk)
        if (thinkChunk.isNotEmpty()) thinkBuf.append(thinkChunk)
        if (imgFile != null) genImagePath = imgFile.absolutePath
        withContext(Dispatchers.Main) {
          FlexAiManager.updateMessage(sessionId, assistantId) { old ->
            old.copy(
              text = textBuf.toString(),
              thinking = thinkBuf.toString(),
              imagePath = genImagePath ?: old.imagePath
            )
          }
        }
      }
      withContext(Dispatchers.Main) {
        res.onFailure { err ->
          val msg = err.message ?: "Request failed"
          FlexAiManager.updateMessage(sessionId, assistantId) { old ->
            old.copy(
              text = if (old.text.isBlank()) msg else "${old.text}\n\n[Error: $msg]",
              isError = old.text.isBlank()
            )
          }
        }
        FlexAiManager.persistSessions()
        isGenerating = false
        activeJob = null
      }
    }
  }

  fun runMediaGeneration(sessionId: String, prompt: String, type: AiMediaType) {
    val assistantId = "ai_msg_${Clock.System.now().toEpochMilliseconds()}_m"
    val curCfg = FlexAiManager.currentConfig()
    val cat = if (type == AiMediaType.IMAGE) AiModelCategory.IMAGE else AiModelCategory.VIDEO
    val resolvedName = FlexAiManager.resolveSelectedModel(curCfg.activeProvider, cat)?.effectiveName
      ?: curCfg.activeProvider.shortName

    FlexAiManager.appendMessage(
      sessionId,
      AiChatMessage(
        id = assistantId,
        role = "assistant",
        text = "Generating ${type.label.lowercase()}...",
        modelUsed = resolvedName
      )
    )
    isGenerating = true
    mediaProgress = "Starting ${type.label.lowercase()} generation..."
    activeJob = scope.launch {
      val res = FlexAiManager.generateMedia(prompt, type) { status ->
        scope.launch(Dispatchers.Main) { mediaProgress = status }
      }
      withContext(Dispatchers.Main) {
        res.onSuccess { media ->
          FlexAiManager.updateMessage(sessionId, assistantId) { old ->
            old.copy(
              text = media.revisedPrompt?.takeIf { it.isNotBlank() }
                ?: "Generated ${type.label.lowercase()} (${media.file.name})",
              imagePath = if (media.mediaType == AiMediaType.IMAGE) media.file.absolutePath else null,
              videoPath = if (media.mediaType == AiMediaType.VIDEO) media.file.absolutePath else null,
              isError = false
            )
          }
          RichHaptics.perform(HapticPattern.SUCCESS)
        }.onFailure { err ->
          FlexAiManager.updateMessage(sessionId, assistantId) { old ->
            old.copy(
              text = err.message ?: "Media generation failed",
              isError = true
            )
          }
          RichHaptics.perform(HapticPattern.ERROR)
        }
        FlexAiManager.persistSessions()
        mediaProgress = null
        isGenerating = false
        activeJob = null
      }
    }
  }

  fun sendUserInput() {
    val raw = inputText.trim()
    val attachedPath = pendingMediaPath
    val attachedType = pendingMediaType
    if (raw.isEmpty() && attachedPath == null) return
    if (isGenerating || isImportingMedia) return

    if (!FlexAiManager.currentConfig().isConfigured) {
      showConfigDialog = true
      return
    }

    hideKeyboard(view)
    showAttachMenu = false
    RichHaptics.perform(HapticPattern.SEND_MESSAGE)

    val requestedType = when {
      attachedPath != null -> null
      mediaGenMode != null -> mediaGenMode
      raw.startsWith("/image ", ignoreCase = true) -> AiMediaType.IMAGE
      raw.startsWith("/img ", ignoreCase = true) -> AiMediaType.IMAGE
      raw.startsWith("/video ", ignoreCase = true) -> AiMediaType.VIDEO
      else -> null
    }

    val cleanPrompt = when {
      raw.startsWith("/image ", ignoreCase = true) -> raw.substring(7).trim()
      raw.startsWith("/img ", ignoreCase = true) -> raw.substring(5).trim()
      raw.startsWith("/video ", ignoreCase = true) -> raw.substring(7).trim()
      else -> raw
    }

    if (FlexAiManager.sessions.isEmpty()) {
      FlexAiManager.createNewSession()
    }
    val sessionId = FlexAiManager.getActiveSession().id
    val userMsg = AiChatMessage(
      id = "ai_msg_${Clock.System.now().toEpochMilliseconds()}_u",
      role = "user",
      text = raw,
      imagePath = if (attachedType == AiMediaType.IMAGE) attachedPath else null,
      videoPath = if (attachedType == AiMediaType.VIDEO) attachedPath else null
    )
    FlexAiManager.appendMessage(sessionId, userMsg)
    inputText = ""
    pendingMediaPath = null
    pendingMediaType = null
    mediaGenMode = null

    if (requestedType != null) {
      runMediaGeneration(sessionId, cleanPrompt.ifEmpty { raw }, requestedType)
    } else {
      val updatedHistory = FlexAiManager.getActiveSession().messages
      runChatCompletion(sessionId, updatedHistory)
    }
  }

  CompositionLocalProvider(LocalChatBackdrop provides backdropState) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(MaterialTheme.colors.background)
    ) {
      // 1. Захватываемый фон и лента сообщений
      Box(
        modifier = Modifier
          .fillMaxSize()
          .captureChatBackdrop(backdropState)
          .background(MaterialTheme.colors.background)
      ) {
        if (messages.isNotEmpty()) {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
              top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 72.dp,
              bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 148.dp,
              start = 12.dp,
              end = 12.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            items(messages, key = { it.id }) { msg ->
              AiChatMessageBubble(
                msg = msg,
                provider = cfg.activeProvider,
                onCopy = {
                  clipboard.setText(AnnotatedString(msg.text))
                  showToast("Copied")
                },
                onDelete = {
                  FlexAiManager.deleteMessage(activeSession.id, msg.id)
                },
                onRegenerate = if (msg.role == "assistant" && !isGenerating) {
                  {
                    val idx = messages.indexOfFirst { it.id == msg.id }
                    if (idx > 0) {
                      val prevHistory = messages.take(idx)
                      FlexAiManager.deleteMessage(activeSession.id, msg.id)
                      runChatCompletion(activeSession.id, prevHistory)
                    }
                  }
                } else null
              )
            }
          }
        }
      }

      // 2. Карточка онбординга или пустой экран
      if (!cfg.isConfigured && messages.isEmpty()) {
        AiChatOnboardingCard(
          modifier = Modifier
            .align(Alignment.Center)
            .padding(horizontal = 16.dp, vertical = 72.dp),
          onConfigured = { showModelPicker = false }
        )
      } else if (messages.isEmpty()) {
        AiChatEmptyWelcome(
          cfg = cfg,
          activeModelDisplayName = activeModelDisplayName,
          onQuickPrompt = { prompt -> inputText = prompt },
          onPickMode = { type -> mediaGenMode = type },
          onPickMediaFromGallery = {
            launchAttachmentPicker("Image", "Gallery", "Photo", "Video", "File")
          }
        )
      }

      // 3. Верхняя плавающая Liquid Glass панель
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        LiquidGlassSurface(
          modifier = Modifier.size(48.dp),
          shape = CircleShape,
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          NavigationButtonBack(onButtonClicked = {
            hideKeyboard(view)
            close()
          })
        }

        LiquidGlassSurface(
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              if (cfg.isConfigured) showModelPicker = true else showConfigDialog = true
            },
          shape = RoundedCornerShape(24.dp),
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            FlexAiLiquidCapsuleBadge(
              height = 26.dp,
               minWidth = 36.dp,
              horizontalPadding = 8.dp,
             fontSize = 11.5.sp,
             letterSpacing = 0.8.sp,
             blurRadius = 4.5.dp
          )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "AI Chat",
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.5.sp,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = if (cfg.isConfigured) "${cfg.activeProvider.shortName} • $activeModelDisplayName" else "Tap to add API Key",
                fontSize = 11.5.sp,
                color = cfg.activeProvider.brandAccentColor(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            Icon(
              painter = painterResource(MR.images.ic_chevron_down),
              contentDescription = null,
              tint = MaterialTheme.colors.secondary,
              modifier = Modifier.size(18.dp)
            )
          }
        }

        LiquidGlassSurface(
          modifier = Modifier.height(48.dp),
          shape = RoundedCornerShape(24.dp),
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Box(
              modifier = Modifier
                .padding(start = 4.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  hideKeyboard(view)
                  launchFlexAiWebView()
                }
                .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
              Text(
                text = "Web",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.onSurface
              )
            }

            IconButton(onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              showSessionsSheet = true
            }) {
              Icon(
                painter = painterResource(MR.images.ic_menu),
                contentDescription = "AI Chats",
                tint = MaterialTheme.colors.primary,
                modifier = Modifier.size(21.dp)
              )
            }
            IconButton(onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              showConfigDialog = true
            }) {
              Icon(
                painter = painterResource(MR.images.ic_toggle_on),
                contentDescription = "API Keys & Settings",
                tint = MaterialTheme.colors.primary,
                modifier = Modifier.size(21.dp)
              )
            }
          }
        }
      }

      // 4. Нижняя панель ввода (Liquid Glass)
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .align(Alignment.BottomCenter)
          .imePadding()
          .navigationBarsPadding()
          .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        // Меню выбора источника фото/видео для модели (Photo / Video / File)
        AnimatedVisibility(
          visible = showAttachMenu,
          enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
          exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
        ) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            cornerRadius = 22.dp,
            blurRadius = 8.dp
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              AiAttachSourceChip(
                icon = MR.images.ic_image,
                label = "Photo",
                accent = cfg.activeProvider.brandAccentColor(),
                modifier = Modifier.weight(1f)
              ) {
                launchAttachmentPicker("Image", "Photo", "Gallery", "Media")
              }
              AiAttachSourceChip(
                icon = MR.images.ic_videocam,
                label = "Video",
                accent = cfg.activeProvider.brandAccentColor(),
                modifier = Modifier.weight(1f)
              ) {
                launchAttachmentPicker("Video", "Media", "Gallery", "File")
              }
              AiAttachSourceChip(
                icon = MR.images.ic_draft,
                label = "File",
                accent = cfg.activeProvider.brandAccentColor(),
                modifier = Modifier.weight(0.9f)
              ) {
                launchAttachmentPicker("File", "Doc", "Document", "Video", "Image")
              }
            }
          }
        }

        // Индикатор копирования/подготовки выбранного фото или видео
        AnimatedVisibility(visible = isImportingMedia, enter = fadeIn(), exit = fadeOut()) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            cornerRadius = 18.dp
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
              Text("Preparing photo / video...", fontSize = 13.sp, color = MaterialTheme.colors.onSurface)
            }
          }
        }

        // Индикатор прогресса генерации медиа
        AnimatedVisibility(visible = mediaProgress != null, enter = fadeIn(), exit = fadeOut()) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            cornerRadius = 18.dp
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
              Text(
                text = mediaProgress.orEmpty(),
                fontSize = 13.sp,
                color = MaterialTheme.colors.onSurface,
                modifier = Modifier.weight(1f)
              )
            }
          }
        }

        // Превью прикреплённого фото или видео для модели
        if (pendingMediaPath != null && pendingMediaType != null) {
          val isVid = pendingMediaType == AiMediaType.VIDEO
          val imgBmp by rememberLocalImageBitmap(if (!isVid) pendingMediaPath else null)
          val vidThumb by rememberLocalVideoThumbnail(if (isVid) pendingMediaPath else null)
          val file = remember(pendingMediaPath) { File(pendingMediaPath!!) }
          val sizeLabel = remember(pendingMediaPath) { formatMediaSizeLabel(file) }

          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            cornerRadius = 20.dp
          ) {
            Row(
              modifier = Modifier.padding(8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              Box(
                modifier = Modifier
                  .size(54.dp)
                  .clip(RoundedCornerShape(13.dp))
                  .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center
              ) {
                val bmp = if (isVid) vidThumb?.preview else imgBmp
                if (bmp != null) {
                  Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                  )
                }
                if (isVid) {
                  Box(
                    modifier = Modifier
                      .size(24.dp)
                      .clip(CircleShape)
                      .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                  ) {
                    Icon(
                      painter = painterResource(MR.images.ic_videocam),
                      contentDescription = null,
                      tint = Color.White,
                      modifier = Modifier.size(14.dp)
                    )
                  }
                }
              }

              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = if (isVid) "Video attached for ${cfg.activeProvider.shortName}" else "Photo attached for ${cfg.activeProvider.shortName}",
                  fontSize = 13.sp,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colors.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                val durText = vidThumb?.durationMs?.takeIf { it > 0 }?.let { formatDurationSec(it / 1000L) }
                Text(
                  text = listOfNotNull(durText, sizeLabel, file.name).joinToString(" • "),
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.secondary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }

              IconButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.TICK)
                  pendingMediaPath = null
                  pendingMediaType = null
                },
                modifier = Modifier.size(30.dp)
              ) {
                Icon(
                  painterResource(MR.images.ic_close),
                  contentDescription = "Remove media",
                  tint = MaterialTheme.colors.secondary,
                  modifier = Modifier.size(17.dp)
                )
              }
            }
          }
        }

        // Чип режима генерации Image / Video
        if (mediaGenMode != null) {
          LiquidGlassSurface(
            shape = RoundedCornerShape(percent = 50),
            cornerRadius = 16.dp
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              Icon(
                painter = rememberAiMediaGenPainter(),
                contentDescription = null,
                tint = cfg.activeProvider.brandAccentColor(),
                modifier = Modifier.size(16.dp)
              )
              Text(
                text = "Generate ${mediaGenMode!!.label} mode",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = cfg.activeProvider.brandAccentColor()
              )
              Icon(
                painter = painterResource(MR.images.ic_close),
                contentDescription = "Cancel mode",
                tint = MaterialTheme.colors.secondary,
                modifier = Modifier.size(16.dp).clickable { mediaGenMode = null }
              )
            }
          }
        }

        // Основная капсула ввода
        LiquidGlassSurface(
          modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp),
          shape = RoundedCornerShape(28.dp),
          cornerRadius = 28.dp
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.Bottom
          ) {
            // Кнопка выбора фото / видео для отправки модели
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                hideKeyboard(view)
                showAttachMenu = !showAttachMenu
              },
              enabled = !isGenerating && !isImportingMedia
            ) {
              Icon(
                painter = painterResource(MR.images.ic_image),
                contentDescription = "Attach photo or video",
                tint = if (pendingMediaPath != null || showAttachMenu) cfg.activeProvider.brandAccentColor() else MaterialTheme.colors.primary,
                modifier = Modifier.size(22.dp)
              )
            }

            // Переключатель генерации картинки/видео
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                showAttachMenu = false
                mediaGenMode = when (mediaGenMode) {
                  null -> AiMediaType.IMAGE
                  AiMediaType.IMAGE -> AiMediaType.VIDEO
                  AiMediaType.VIDEO -> null
                }
              },
              enabled = !isGenerating
            ) {
              Icon(
                painter = rememberAiMediaGenPainter(),
                contentDescription = "Generate Media",
                tint = if (mediaGenMode != null) cfg.activeProvider.brandAccentColor() else MaterialTheme.colors.secondary,
                modifier = Modifier.size(22.dp)
              )
            }

            Box(
              modifier = Modifier
                .weight(1f)
                .padding(vertical = 10.dp, horizontal = 4.dp),
              contentAlignment = Alignment.CenterStart
            ) {
              if (inputText.isEmpty()) {
                Text(
                  text = when {
                    pendingMediaType == AiMediaType.VIDEO -> "Ask about this video..."
                    pendingMediaType == AiMediaType.IMAGE -> "Ask about this photo..."
                    mediaGenMode == AiMediaType.IMAGE -> "Describe image to generate..."
                    mediaGenMode == AiMediaType.VIDEO -> "Describe video to generate..."
                    else -> "Ask ${cfg.activeProvider.shortName} anything..."
                  },
                  color = MaterialTheme.colors.secondary,
                  fontSize = 15.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                textStyle = MaterialTheme.typography.body1.copy(
                  color = MaterialTheme.colors.onSurface,
                  fontSize = 15.sp
                ),
                maxLines = 5,
                cursorBrush = SolidColor(cfg.activeProvider.brandAccentColor()),
                modifier = Modifier.fillMaxWidth()
              )
            }

            if (isGenerating) {
              IconButton(onClick = {
                RichHaptics.perform(HapticPattern.TICK)
                cancelGeneration()
              }) {
                Box(
                  modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colors.error.copy(alpha = 0.18f)),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    painter = painterResource(MR.images.ic_close),
                    contentDescription = "Stop",
                    tint = MaterialTheme.colors.error,
                    modifier = Modifier.size(18.dp)
                  )
                }
              }
            } else {
              val canSend = (inputText.isNotBlank() || pendingMediaPath != null) && !isImportingMedia
              IconButton(
                onClick = { sendUserInput() },
                enabled = canSend
              ) {
                Box(
                  modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                      if (canSend) cfg.activeProvider.brandAccentColor()
                      else MaterialTheme.colors.onSurface.copy(alpha = 0.12f)
                    ),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    painter = rememberAiSendPainter(),
                    contentDescription = "Send",
                    tint = if (canSend) Color.White else MaterialTheme.colors.secondary,
                    modifier = Modifier.size(18.dp)
                  )
                }
              }
            }
          }
        }
      }

      // 5. Модалка настроек API Keys и параметров
      if (showConfigDialog) {
        FlexAiConfigModal(
          onDismiss = { showConfigDialog = false }
        )
      }

      // 6. Модалка выбора модели и провайдера (из API-ключа)
      if (showModelPicker) {
        FlexAiModelPickerModal(
          onOpenApiKeys = {
            showModelPicker = false
            showConfigDialog = true
          },
          onDismiss = { showModelPicker = false }
        )
      }

      // 7. Модалка истории сессий AI Chat
      if (showSessionsSheet) {
        FlexAiSessionsModal(
          onDismiss = { showSessionsSheet = false }
        )
      }
    }
  }
}

@Composable
private fun AiAttachSourceChip(
  icon: dev.icerock.moko.resources.ImageResource,
  label: String,
  accent: Color,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  Row(
    modifier = modifier
      .clip(RoundedCornerShape(14.dp))
      .background(accent.copy(alpha = 0.14f))
      .clickable {
        RichHaptics.perform(HapticPattern.CLICK)
        onClick()
      }
      .padding(horizontal = 10.dp, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
  ) {
    Icon(
      painter = painterResource(icon),
      contentDescription = label,
      tint = accent,
      modifier = Modifier.size(18.dp)
    )
    Text(
      text = label,
      fontSize = 12.5.sp,
      fontWeight = FontWeight.SemiBold,
      color = MaterialTheme.colors.onSurface,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

@Composable
private fun AiChatOnboardingCard(
  modifier: Modifier = Modifier,
  onConfigured: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  val initialCfg = FlexAiManager.configState.value
  var selectedProvider by remember { mutableStateOf(initialCfg.activeProvider) }
  var keyInput by remember { mutableStateOf("") }
  var customUrl by remember { mutableStateOf(initialCfg.customBaseUrl) }
  var showKey by remember { mutableStateOf(false) }
  val accent = selectedProvider.brandAccentColor()

  LiquidGlassSurface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(28.dp),
    cornerRadius = 28.dp,
    blurRadius = 8.dp
  ) {
    Column(
      modifier = Modifier
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(20.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
     FlexAiLiquidCapsuleBadge(
  height = 56.dp,
  minWidth = 104.dp,
  horizontalPadding = 24.dp,
  fontSize = 24.sp,
  letterSpacing = 2.sp,
  blurRadius = 8.dp
)
      Text(
        text = "Connect Any AI Provider",
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.onSurface
      )
      Text(
        text = "Paste your API Key below. Provider is auto-detected for Gemini, OpenAI, Claude, OpenRouter, xAI, Groq & Perplexity — or choose manually.",
        fontSize = 13.sp,
        color = MaterialTheme.colors.secondary
      )

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        AiProvider.entries.forEach { p ->
          val active = p == selectedProvider
          Row(
            modifier = Modifier
              .clip(RoundedCornerShape(percent = 50))
              .background(if (active) p.brandAccentColor().copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
              .border(
                width = if (active) 1.dp else 0.dp,
                color = if (active) p.brandAccentColor() else Color.Transparent,
                shape = RoundedCornerShape(percent = 50)
              )
              .clickable {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                selectedProvider = p
              }
              .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            AiProviderLogoMark(provider = p, size = 15.dp)
            Text(
              text = p.shortName,
              fontSize = 12.5.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color = if (active) p.brandAccentColor() else MaterialTheme.colors.onSurface
            )
          }
        }
      }

      if (selectedProvider == AiProvider.CUSTOM) {
        OutlinedTextField(
          value = customUrl,
          onValueChange = { customUrl = it },
          label = { Text("Base URL (OpenAI-compatible)") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth()
        )
      }

      OutlinedTextField(
        value = keyInput,
        onValueChange = { next ->
          keyInput = next
          AiProvider.detectFromKey(next)?.let { detected ->
            selectedProvider = detected
          }
        },
        label = { Text("${selectedProvider.displayName} API Key (${selectedProvider.keyHint})") },
        singleLine = true,
        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
          TextButton(onClick = { showKey = !showKey }) {
            Text(if (showKey) "Hide" else "Show", fontSize = 12.sp)
          }
        },
        modifier = Modifier.fillMaxWidth()
      )

      Button(
        onClick = {
          if (selectedProvider == AiProvider.CUSTOM) {
            FlexAiManager.updateConfig { it.copy(customBaseUrl = customUrl.trim()) }
          }
          FlexAiManager.setApiKey(selectedProvider, keyInput, switchToProvider = true)
          RichHaptics.perform(HapticPattern.SUCCESS)
          scope.launch {
            FlexAiManager.fetchAvailableModels(selectedProvider, autoSelectForConfig = true)
          }
          onConfigured()
        },
        enabled = keyInput.isNotBlank() || (selectedProvider == AiProvider.CUSTOM && customUrl.isNotBlank()),
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = accent, contentColor = Color.White),
        modifier = Modifier.fillMaxWidth().height(46.dp)
      ) {
        Text("Save & Start AI Chat", fontWeight = FontWeight.SemiBold)
      }
    }
  }
}

@Composable
private fun BoxScope.AiChatEmptyWelcome(
  cfg: FlexAiConfig,
  activeModelDisplayName: String,
  onQuickPrompt: (String) -> Unit,
  onPickMode: (AiMediaType) -> Unit,
  onPickMediaFromGallery: () -> Unit,
) {
  Column(
    modifier = Modifier
      .align(Alignment.Center)
      .padding(horizontal = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
  FlexAiLiquidCapsuleBadge(
      height = 60.dp,
      minWidth = 114.dp,
      horizontalPadding = 26.dp,
      fontSize = 26.sp,
     letterSpacing = 2.2.sp,
     blurRadius = 8.5.dp
   )
    Text(
      text = cfg.activeProvider.displayName,
      fontSize = 20.sp,
      fontWeight = FontWeight.Bold,
      color = MaterialTheme.colors.onSurface
    )
    Text(
      text = "Model: $activeModelDisplayName",
      fontSize = 13.sp,
      color = MaterialTheme.colors.secondary
    )
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      QuickAiPill("Send Photo / Video") { onPickMediaFromGallery() }
      QuickAiPill("Generate Image") { onPickMode(AiMediaType.IMAGE) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      QuickAiPill("Generate Video") { onPickMode(AiMediaType.VIDEO) }
      QuickAiPill("Summarize text") { onQuickPrompt("Summarize this clearly:\n") }
    }
  }
}

@Composable
private fun QuickAiPill(label: String, onClick: () -> Unit) {
  LiquidGlassSurface(
    modifier = Modifier.clickable(onClick = onClick),
    shape = RoundedCornerShape(percent = 50),
    cornerRadius = 18.dp
  ) {
    Text(
      text = label,
      fontSize = 13.sp,
      color = MaterialTheme.colors.primary,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
    )
  }
}

@Composable
private fun AiChatMessageBubble(
  msg: AiChatMessage,
  provider: AiProvider,
  onCopy: () -> Unit,
  onDelete: () -> Unit,
  onRegenerate: (() -> Unit)?,
) {
  val isUser = msg.role == "user"
  val isLight = MaterialTheme.colors.isLight
  val bubbleColor = when {
    msg.isError -> MaterialTheme.colors.error.copy(alpha = 0.14f)
    isUser -> lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, if (isLight) 0.18f else 0.30f)
    else -> lerp(MaterialTheme.colors.surface, MaterialTheme.colors.onSurface, if (isLight) 0.05f else 0.08f)
  }
  var showThinking by remember(msg.id) { mutableStateOf(false) }
  val imageBitmap by rememberLocalImageBitmap(msg.imagePath)
  val videoThumb by rememberLocalVideoThumbnail(msg.videoPath)

  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
  ) {
    Column(
      modifier = Modifier
        .widthIn(max = 330.dp)
        .clip(
          RoundedCornerShape(
            topStart = 20.dp,
            topEnd = 20.dp,
            bottomStart = if (isUser) 20.dp else 6.dp,
            bottomEnd = if (isUser) 6.dp else 20.dp
          )
        )
        .background(bubbleColor)
        .padding(horizontal = 13.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      if (!isUser && !msg.modelUsed.isNullOrBlank()) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
        FlexAiLiquidCapsuleBadge(
  height = 18.dp,
  minWidth = 26.dp,
  horizontalPadding = 6.dp,
  fontSize = 9.5.sp,
  letterSpacing = 0.6.sp,
  blurRadius = 3.dp
)
          Text(
            text = msg.modelUsed,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colors.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }

      if (msg.thinking.isNotBlank()) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
            .clickable { showThinking = !showThinking }
            .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
          ) {
            Text(
              text = if (showThinking) "Hide reasoning" else "Thinking process",
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.primary
            )
            Icon(
              painter = painterResource(if (showThinking) MR.images.ic_chevron_up else MR.images.ic_chevron_down),
              contentDescription = null,
              tint = MaterialTheme.colors.primary,
              modifier = Modifier.size(16.dp)
            )
          }
          if (showThinking) {
            Spacer(Modifier.height(4.dp))
            Text(
              text = msg.thinking,
              fontSize = 12.sp,
              fontStyle = FontStyle.Italic,
              color = MaterialTheme.colors.secondary
            )
          }
        }
      }

      if (imageBitmap != null) {
        Image(
          bitmap = imageBitmap!!,
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
            .clip(RoundedCornerShape(14.dp))
        )
      }

      if (msg.videoPath != null) {
        val file = remember(msg.videoPath) { File(msg.videoPath) }
        val sizeLabel = remember(msg.videoPath) { formatMediaSizeLabel(file) }
        val durText = videoThumb?.durationMs?.takeIf { it > 0 }?.let { formatDurationSec(it / 1000L) }

        Column(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colors.onSurface.copy(alpha = 0.07f)),
          verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
          if (videoThumb?.preview != null) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(175.dp),
              contentAlignment = Alignment.Center
            ) {
              Image(
                bitmap = videoThumb!!.preview!!,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
              )
              Box(
                modifier = Modifier
                  .size(40.dp)
                  .clip(CircleShape)
                  .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  painter = painterResource(MR.images.ic_videocam),
                  contentDescription = null,
                  tint = Color.White,
                  modifier = Modifier.size(20.dp)
                )
              }
            }
          }
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Icon(painterResource(MR.images.ic_videocam), null, tint = MaterialTheme.colors.primary, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f)) {
              Text(file.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(
                text = listOfNotNull("MP4 Video", durText, sizeLabel).joinToString(" • "),
                fontSize = 11.sp,
                color = MaterialTheme.colors.secondary
              )
            }
          }
        }
      }

      if (msg.text.isNotBlank()) {
        SelectionContainer {
          Text(
            text = msg.text,
            fontSize = 15.sp,
            color = if (msg.isError) MaterialTheme.colors.error else MaterialTheme.colors.onSurface,
            lineHeight = 21.sp
          )
        }
      } else if (!isUser) {
        Text("...", fontSize = 15.sp, color = MaterialTheme.colors.secondary)
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (msg.text.isNotBlank()) {
          Text(
            text = "Copy",
            fontSize = 11.5.sp,
            color = MaterialTheme.colors.secondary,
            modifier = Modifier
              .clip(RoundedCornerShape(8.dp))
              .clickable(onClick = onCopy)
              .padding(horizontal = 6.dp, vertical = 2.dp)
          )
        }
        if (onRegenerate != null) {
          Text(
            text = "Retry",
            fontSize = 11.5.sp,
            color = MaterialTheme.colors.primary,
            modifier = Modifier
              .clip(RoundedCornerShape(8.dp))
              .clickable(onClick = onRegenerate)
              .padding(horizontal = 6.dp, vertical = 2.dp)
          )
        }
        Text(
          text = "Delete",
          fontSize = 11.5.sp,
          color = MaterialTheme.colors.secondary,
          modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onDelete)
            .padding(horizontal = 6.dp, vertical = 2.dp)
        )
      }
    }
  }
}

/**
 * Модалка настройки API-ключей + автоматический выбор Chat / Image / Video моделей с их собственными названиями от API
 */
@Composable
fun FlexAiConfigModal(onDismiss: () -> Unit) {
  BackHandler(onBack = onDismiss)
  val scope = rememberCoroutineScope()
  val cfg = FlexAiManager.configState.value
  val modelsVer = FlexAiManager.fetchedModelsState.value

  var editingProvider by remember { mutableStateOf(cfg.activeProvider) }
  var keyDraft by remember(editingProvider) { mutableStateOf(cfg.apiKeys[editingProvider].orEmpty()) }
  var showKey by remember { mutableStateOf(false) }
  var customUrl by remember { mutableStateOf(cfg.customBaseUrl) }

  var chatModelDraft by remember(editingProvider) { mutableStateOf(cfg.selectedModels[editingProvider].orEmpty()) }
  var imgModelDraft by remember(editingProvider) { mutableStateOf(cfg.imageModels[editingProvider].orEmpty()) }
  var vidModelDraft by remember(editingProvider) { mutableStateOf(cfg.videoModels[editingProvider].orEmpty()) }

  var systemPrompt by remember { mutableStateOf(cfg.systemPrompt) }
  var temp by remember { mutableStateOf(cfg.temperature.toFloat()) }

  var loadingModels by remember { mutableStateOf(false) }
  var fetchError by remember { mutableStateOf<String?>(null) }
  var expandedCategory by remember { mutableStateOf<AiModelCategory?>(null) }

  val providerModels = remember(editingProvider, modelsVer) {
    FlexAiManager.getCategorizedModels(editingProvider)
  }

  fun syncDraftSelectionsFrom(models: AiProviderModels) {
    if (models.chat.none { it.id == chatModelDraft }) {
      chatModelDraft = models.chat.firstOrNull()?.id.orEmpty()
    }
    if (models.image.none { it.id == imgModelDraft }) {
      imgModelDraft = models.image.firstOrNull()?.id.orEmpty()
    }
    if (models.video.none { it.id == vidModelDraft }) {
      vidModelDraft = models.video.firstOrNull()?.id.orEmpty()
    }
  }

  fun loadModelsNow() {
    val cleanKey = keyDraft.trim()
    if (cleanKey.isEmpty() && editingProvider != AiProvider.CUSTOM) return
    loadingModels = true
    fetchError = null
    scope.launch {
      val res = FlexAiManager.fetchAvailableModels(
        provider = editingProvider,
        apiKeyOverride = cleanKey,
        baseUrlOverride = customUrl,
        autoSelectForConfig = false
      )
      loadingModels = false
      res.onSuccess { loaded ->
        syncDraftSelectionsFrom(loaded)
      }.onFailure { err ->
        fetchError = err.message ?: "Failed to load models from API"
      }
    }
  }

  LaunchedEffect(editingProvider, keyDraft, customUrl) {
    expandedCategory = null
    fetchError = null
    val cleanKey = keyDraft.trim()
    if (cleanKey.length >= 8 || (editingProvider == AiProvider.CUSTOM && customUrl.isNotBlank())) {
      delay(550L)
      loadModelsNow()
    }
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
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
           FlexAiLiquidCapsuleBadge(
  height = 32.dp,
  minWidth = 48.dp,
  horizontalPadding = 12.dp,
  fontSize = 13.5.sp,
  letterSpacing = 1.sp,
  blurRadius = 5.5.dp
)
            Text("AI API Keys & Settings", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
          }
          IconButton(onClick = onDismiss) {
            Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary)
          }
        }

        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          AiProvider.entries.forEach { p ->
            val selected = p == editingProvider
            val hasKey = !cfg.apiKeys[p].isNullOrBlank()
            Row(
              modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(if (selected) p.brandAccentColor().copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                .border(
                  width = if (selected) 1.dp else 0.dp,
                  color = if (selected) p.brandAccentColor() else Color.Transparent,
                  shape = RoundedCornerShape(percent = 50)
                )
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  editingProvider = p
                }
                .padding(horizontal = 10.dp, vertical = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
              AiProviderLogoMark(provider = p, size = 14.dp)
              Text(
                text = p.shortName + if (hasKey) " ●" else "",
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) p.brandAccentColor() else MaterialTheme.colors.onSurface
              )
            }
          }
        }

        OutlinedTextField(
          value = keyDraft,
          onValueChange = { next ->
            keyDraft = next
            AiProvider.detectFromKey(next)?.let { detected ->
              if (detected != editingProvider && next.trim().length > 10) {
                editingProvider = detected
              }
            }
          },
          label = { Text("${editingProvider.displayName} API Key (${editingProvider.keyHint})") },
          singleLine = true,
          visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            TextButton(onClick = { showKey = !showKey }) {
              Text(if (showKey) "Hide" else "Show", fontSize = 12.sp)
            }
          },
          modifier = Modifier.fillMaxWidth()
        )

        if (editingProvider == AiProvider.CUSTOM) {
          OutlinedTextField(
            value = customUrl,
            onValueChange = { customUrl = it },
            label = { Text("Custom OpenAI-compatible Base URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = when {
              loadingModels -> "Fetching models from ${editingProvider.shortName}..."
              providerModels.hasAnyKnownCatalog ->
                "From key: ${providerModels.chat.size} chat, ${providerModels.image.size} image, ${providerModels.video.size} video"
              else -> "Enter API Key to load available models"
            },
            fontSize = 12.sp,
            color = MaterialTheme.colors.secondary,
            modifier = Modifier.weight(1f)
          )
          TextButton(
            onClick = { loadModelsNow() },
            enabled = !loadingModels && (keyDraft.isNotBlank() || editingProvider == AiProvider.CUSTOM)
          ) {
            if (loadingModels) {
              CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
              Text("Refresh", fontSize = 12.5.sp)
            }
          }
        }

        if (fetchError != null) {
          Text(fetchError!!, fontSize = 12.sp, color = MaterialTheme.colors.error)
        }

        AiConfigModelSelectorRow(
          label = "Chat Model",
          selectedModelId = chatModelDraft,
          availableModels = providerModels.chat,
          catalogKnown = providerModels.hasAnyKnownCatalog,
          accent = editingProvider.brandAccentColor(),
          expanded = expandedCategory == AiModelCategory.CHAT,
          onToggleExpand = {
            expandedCategory = if (expandedCategory == AiModelCategory.CHAT) null else AiModelCategory.CHAT
          },
          onSelect = {
            chatModelDraft = it.id
            expandedCategory = null
          }
        )

        AiConfigModelSelectorRow(
          label = "Image Model",
          selectedModelId = imgModelDraft,
          availableModels = providerModels.image,
          catalogKnown = providerModels.hasAnyKnownCatalog,
          accent = editingProvider.brandAccentColor(),
          expanded = expandedCategory == AiModelCategory.IMAGE,
          onToggleExpand = {
            expandedCategory = if (expandedCategory == AiModelCategory.IMAGE) null else AiModelCategory.IMAGE
          },
          onSelect = {
            imgModelDraft = it.id
            expandedCategory = null
          }
        )

        AiConfigModelSelectorRow(
          label = "Video Model",
          selectedModelId = vidModelDraft,
          availableModels = providerModels.video,
          catalogKnown = providerModels.hasAnyKnownCatalog,
          accent = editingProvider.brandAccentColor(),
          expanded = expandedCategory == AiModelCategory.VIDEO,
          onToggleExpand = {
            expandedCategory = if (expandedCategory == AiModelCategory.VIDEO) null else AiModelCategory.VIDEO
          },
          onSelect = {
            vidModelDraft = it.id
            expandedCategory = null
          }
        )

        OutlinedTextField(
          value = systemPrompt,
          onValueChange = { systemPrompt = it },
          label = { Text("System Prompt (AI Chat)") },
          maxLines = 3,
          modifier = Modifier.fillMaxWidth()
        )

        Column {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Temperature", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
            Text("${((temp * 10f).roundToInt() / 10f)}", fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colors.primary)
          }
          Slider(value = temp, onValueChange = { temp = it }, valueRange = 0f..1.5f)
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(
            onClick = {
              FlexAiManager.setApiKey(editingProvider, "", switchToProvider = false)
              keyDraft = ""
              chatModelDraft = ""
              imgModelDraft = ""
              vidModelDraft = ""
              showToast("${editingProvider.shortName} key removed")
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
          ) {
            Text("Clear Key", color = MaterialTheme.colors.error)
          }
          Button(
            onClick = {
              FlexAiManager.setApiKey(editingProvider, keyDraft, switchToProvider = true)
              if (chatModelDraft.isNotBlank()) FlexAiManager.setActiveModel(editingProvider, chatModelDraft)
              FlexAiManager.setImageModel(editingProvider, imgModelDraft)
              FlexAiManager.setVideoModel(editingProvider, vidModelDraft)
              FlexAiManager.updateConfig { old ->
                old.copy(
                  activeProvider = editingProvider,
                  customBaseUrl = customUrl.trim().ifEmpty { AiProvider.CUSTOM.defaultBaseUrl },
                  systemPrompt = systemPrompt.trim(),
                  temperature = ((temp * 10.0).roundToInt() / 10.0)
                )
              }
              RichHaptics.perform(HapticPattern.SUCCESS)
              onDismiss()
            },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
              backgroundColor = editingProvider.brandAccentColor(),
              contentColor = Color.White
            ),
            modifier = Modifier.weight(1.4f)
          ) {
            Text("Save & Use ${editingProvider.shortName}")
          }
        }
      }
    }
  }
}

@Composable
private fun AiConfigModelSelectorRow(
  label: String,
  selectedModelId: String,
  availableModels: List<AiModelInfo>,
  catalogKnown: Boolean,
  accent: Color,
  expanded: Boolean,
  onToggleExpand: () -> Unit,
  onSelect: (AiModelInfo) -> Unit,
) {
  val hasModels = availableModels.isNotEmpty()
  val selectedInfo = remember(selectedModelId, availableModels) {
    availableModels.firstOrNull { it.id == selectedModelId } ?: availableModels.firstOrNull()
  }

  val primaryText = when {
    selectedInfo != null -> selectedInfo.effectiveName
    !catalogKnown && selectedModelId.isNotBlank() -> selectedModelId
    catalogKnown -> "Not available for this API key"
    else -> "Waiting for API key..."
  }
  val subtitleId = selectedInfo?.takeIf { it.hasDistinctDisplayName }?.id

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
      .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
      .border(
        width = if (expanded) 1.dp else 0.dp,
        color = if (expanded) accent.copy(alpha = 0.6f) else Color.Transparent,
        shape = RoundedCornerShape(16.dp)
      )
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(enabled = hasModels, onClick = onToggleExpand)
        .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(label, fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
        Text(
          text = primaryText,
          fontSize = 14.sp,
          fontWeight = if (hasModels) FontWeight.Medium else FontWeight.Normal,
          color = if (hasModels) MaterialTheme.colors.onSurface else MaterialTheme.colors.secondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        if (!subtitleId.isNullOrBlank()) {
          Text(
            text = subtitleId,
            fontSize = 11.sp,
            color = MaterialTheme.colors.secondary.copy(alpha = 0.8f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
      if (hasModels) {
        Icon(
          painter = painterResource(if (expanded) MR.images.ic_chevron_up else MR.images.ic_chevron_down),
          contentDescription = null,
          tint = accent,
          modifier = Modifier.size(18.dp)
        )
      }
    }

    if (expanded && hasModels) {
      var filter by remember(availableModels) { mutableStateOf("") }
      val shown = remember(availableModels, filter) {
        val q = filter.trim().lowercase()
        if (q.isEmpty()) availableModels
        else availableModels.filter {
          it.effectiveName.lowercase().contains(q) || it.id.lowercase().contains(q)
        }
      }
      Divider()
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        if (availableModels.size > 6) {
          OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            placeholder = { Text("Filter $label...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
        }
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 200.dp)
            .verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
          shown.forEach { m ->
            val isSel = m.id == selectedInfo?.id
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (isSel) accent.copy(alpha = 0.16f) else Color.Transparent)
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  onSelect(m)
                }
                .padding(horizontal = 10.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = m.effectiveName,
                  fontSize = 13.5.sp,
                  fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                  color = if (isSel) accent else MaterialTheme.colors.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                if (m.hasDistinctDisplayName) {
                  Text(
                    text = m.id,
                    fontSize = 11.sp,
                    color = MaterialTheme.colors.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }
              if (isSel) {
                Icon(painterResource(MR.images.ic_check), null, tint = accent, modifier = Modifier.size(16.dp))
              }
            }
          }
        }
      }
    }
  }
}

/**
 * Модалка выбора провайдера и модели (Chat / Image / Video) — список и собственные имена моделей подтягиваются от API-ключа
 */
@Composable
fun FlexAiModelPickerModal(
  initialCategory: AiModelCategory = AiModelCategory.CHAT,
  onOpenApiKeys: () -> Unit,
  onDismiss: () -> Unit,
) {
  BackHandler(onBack = onDismiss)
  val scope = rememberCoroutineScope()
  val cfg = FlexAiManager.configState.value
  val modelsVer = FlexAiManager.fetchedModelsState.value

  var selectedProvider by remember { mutableStateOf(cfg.activeProvider) }
  var selectedCategory by remember { mutableStateOf(initialCategory) }
  var searchQuery by remember { mutableStateOf("") }
  var loadingModels by remember { mutableStateOf(false) }
  var fetchError by remember { mutableStateOf<String?>(null) }

  val providerModels = remember(selectedProvider, modelsVer) {
    FlexAiManager.getCategorizedModels(selectedProvider)
  }

  val hasKeyForProvider = !cfg.apiKeys[selectedProvider].isNullOrBlank() || selectedProvider == AiProvider.CUSTOM

  fun refreshModels() {
    if (!hasKeyForProvider) return
    loadingModels = true
    fetchError = null
    scope.launch {
      val res = FlexAiManager.fetchAvailableModels(selectedProvider, autoSelectForConfig = true)
      loadingModels = false
      res.onFailure { fetchError = it.message ?: "Failed to fetch models" }
    }
  }

  LaunchedEffect(selectedProvider, hasKeyForProvider) {
    fetchError = null
    if (hasKeyForProvider && !FlexAiManager.getCategorizedModels(selectedProvider).fetchedFromApi) {
      refreshModels()
    }
  }

  val categoryModels = remember(providerModels, selectedCategory) {
    providerModels.forCategory(selectedCategory)
  }
  val filteredModels = remember(categoryModels, searchQuery) {
    val q = searchQuery.trim().lowercase()
    if (q.isEmpty()) categoryModels
    else categoryModels.filter {
      it.effectiveName.lowercase().contains(q) ||
        it.id.lowercase().contains(q) ||
        it.description.lowercase().contains(q)
    }
  }

  val currentSelectedModelId = when (selectedCategory) {
    AiModelCategory.CHAT -> cfg.selectedModels[selectedProvider] ?: cfg.activeModel
    AiModelCategory.IMAGE -> cfg.imageModels[selectedProvider].orEmpty()
    AiModelCategory.VIDEO -> cfg.videoModels[selectedProvider].orEmpty()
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
        .fillMaxHeight(0.82f)
        .padding(horizontal = 14.dp)
        .clickable(enabled = false) {},
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text("Models From API Key", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
          Row {
            TextButton(onClick = onOpenApiKeys) {
              Text("API Keys", fontSize = 13.sp)
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
              Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary)
            }
          }
        }

        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          AiProvider.entries.forEach { p ->
            val selected = p == selectedProvider
            val configured = !cfg.apiKeys[p].isNullOrBlank() || p == AiProvider.CUSTOM
            Row(
              modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(if (selected) p.brandAccentColor().copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  selectedProvider = p
                  searchQuery = ""
                }
                .padding(horizontal = 10.dp, vertical = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
              Text(
                text = p.shortName + if (configured) " ●" else "",
                fontSize = 12.5.sp,
                color = if (selected) p.brandAccentColor() else MaterialTheme.colors.onSurface
              )
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          AiModelCategory.entries.forEach { cat ->
            val active = selectedCategory == cat
            val count = providerModels.forCategory(cat).size
            val accent = selectedProvider.brandAccentColor()
            Box(
              modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(if (active) accent.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.07f))
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  selectedCategory = cat
                  searchQuery = ""
                }
                .padding(vertical = 8.dp),
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = if (providerModels.hasAnyKnownCatalog) "${cat.label} ($count)" else cat.label,
                fontSize = 12.5.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = if (active) accent else MaterialTheme.colors.onSurface,
                maxLines = 1
              )
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search ${selectedCategory.label.lowercase()} models...") },
            singleLine = true,
            modifier = Modifier.weight(1f)
          )
          Button(
            onClick = { refreshModels() },
            enabled = !loadingModels && hasKeyForProvider,
            shape = RoundedCornerShape(14.dp)
          ) {
            if (loadingModels) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
            } else {
              Text("Sync", fontSize = 13.sp)
            }
          }
        }

        if (fetchError != null) {
          Text(fetchError!!, fontSize = 12.sp, color = MaterialTheme.colors.error)
        }

        Divider()

        when {
          !hasKeyForProvider -> {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
              Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                  text = "Add an API Key for ${selectedProvider.displayName} to load its models.",
                  fontSize = 14.sp,
                  color = MaterialTheme.colors.secondary
                )
                Button(onClick = onOpenApiKeys, shape = RoundedCornerShape(14.dp)) {
                  Text("Enter API Key")
                }
              }
            }
          }

          loadingModels && categoryModels.isEmpty() -> {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
              Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(color = selectedProvider.brandAccentColor())
                Text("Loading models from ${selectedProvider.displayName}...", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
              }
            }
          }

          filteredModels.isEmpty() -> {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
              Text(
                text = if (searchQuery.isNotBlank()) {
                  "No matching models."
                } else {
                  "No ${selectedCategory.label.lowercase()} models returned for this ${selectedProvider.shortName} API key."
                },
                fontSize = 13.5.sp,
                color = MaterialTheme.colors.secondary
              )
            }
          }

          else -> {
            LazyColumn(
              modifier = Modifier.weight(1f),
              verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
              items(filteredModels, key = { it.id }) { model ->
                val isCurrent = cfg.activeProvider == selectedProvider && currentSelectedModelId == model.id
                val accent = selectedProvider.brandAccentColor()
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isCurrent) accent.copy(alpha = 0.16f) else Color.Transparent)
                    .clickable {
                      FlexAiManager.setActiveProvider(selectedProvider)
                      when (selectedCategory) {
                        AiModelCategory.CHAT -> FlexAiManager.setActiveModel(selectedProvider, model.id)
                        AiModelCategory.IMAGE -> FlexAiManager.setImageModel(selectedProvider, model.id)
                        AiModelCategory.VIDEO -> FlexAiManager.setVideoModel(selectedProvider, model.id)
                      }
                      RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                      onDismiss()
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween
                ) {
                  Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                      text = model.effectiveName,
                      fontSize = 14.sp,
                      fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                      color = if (isCurrent) accent else MaterialTheme.colors.onSurface,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis
                    )
                    if (model.hasDistinctDisplayName) {
                      Text(
                        text = model.id,
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colors.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                      )
                    }
                  }
                  if (isCurrent) {
                    Icon(painterResource(MR.images.ic_check), null, tint = accent, modifier = Modifier.size(18.dp))
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun FlexAiSessionsModal(onDismiss: () -> Unit) {
  BackHandler(onBack = onDismiss)
  val sessions = FlexAiManager.sessions
  val activeId = FlexAiManager.activeSessionId.value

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
        .fillMaxHeight(0.68f)
        .padding(horizontal = 16.dp)
        .clickable(enabled = false) {},
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text("AI Conversations", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onSurface)
          Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = {
              FlexAiManager.createNewSession()
              RichHaptics.perform(HapticPattern.CLICK)
              onDismiss()
            }) {
              Text("+ New", fontWeight = FontWeight.SemiBold)
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
              Icon(painterResource(MR.images.ic_close), null, tint = MaterialTheme.colors.secondary)
            }
          }
        }

        LazyColumn(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          items(sessions, key = { it.id }) { s ->
            val selected = s.id == activeId
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(if (selected) MaterialTheme.colors.primary.copy(alpha = 0.14f) else MaterialTheme.colors.onSurface.copy(alpha = 0.05f))
                .clickable {
                  FlexAiManager.selectSession(s.id)
                  onDismiss()
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = s.title,
                  fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                  fontSize = 14.5.sp,
                  color = MaterialTheme.colors.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = "${s.messages.size} messages",
                  fontSize = 12.sp,
                  color = MaterialTheme.colors.secondary
                )
              }
              IconButton(onClick = {
                FlexAiManager.deleteSession(s.id)
                RichHaptics.perform(HapticPattern.TICK)
              }) {
                Icon(painterResource(MR.images.ic_delete), null, tint = MaterialTheme.colors.secondary, modifier = Modifier.size(18.dp))
              }
            }
          }
        }

        OutlinedButton(
          onClick = {
            FlexAiManager.clearActiveSessionMessages()
            onDismiss()
          },
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier.fillMaxWidth()
        ) {
          Text("Clear current chat", color = MaterialTheme.colors.error)
        }
      }
    }
  }
}

internal data class LocalVideoThumbData(
  val preview: ImageBitmap?,
  val durationMs: Long?,
)

@Composable
internal fun rememberLocalImageBitmap(imagePath: String?): State<ImageBitmap?> {
  return produceState<ImageBitmap?>(initialValue = null, key1 = imagePath) {
    value = if (imagePath.isNullOrBlank()) {
      null
    } else {
      withContext(Dispatchers.IO) {
        runCatching {
          val file = File(imagePath)
          if (file.exists()) getBitmapFromUri(file.toURI(), withAlertOnException = false) else null
        }.getOrNull()
      }
    }
  }
}

@Composable
internal fun rememberLocalVideoThumbnail(videoPath: String?): State<LocalVideoThumbData?> {
  return produceState<LocalVideoThumbData?>(initialValue = null, key1 = videoPath) {
    value = if (videoPath.isNullOrBlank()) {
      null
    } else {
      withContext(Dispatchers.IO) {
        runCatching {
          val file = File(videoPath)
          if (file.exists()) {
            val res = getBitmapFromVideo(file.toURI(), withAlertOnException = false)
            LocalVideoThumbData(preview = res.preview, durationMs = res.duration)
          } else {
            null
          }
        }.getOrNull()
      }
    }
  }
}

private fun formatDurationSec(totalSeconds: Long): String {
  val mins = totalSeconds / 60L
  val secs = totalSeconds % 60L
  return "${mins}:${secs.toString().padStart(2, '0')}"
}

private fun formatMediaSizeLabel(file: File): String {
  if (!file.exists()) return ""
  val bytes = file.length()
  return when {
    bytes >= 1024L * 1024L -> {
      val mb10 = ((bytes * 10.0) / (1024.0 * 1024.0)).roundToInt()
      "${mb10 / 10}.${mb10 % 10} MB"
    }
    bytes >= 1024L -> "${bytes / 1024L} KB"
    else -> "$bytes B"
  }
}
