package chat.simplex.common.views.helpers

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.simplex.common.model.CIFile
import chat.simplex.common.model.CIFileStatus
import chat.simplex.common.platform.*

@Composable
expect fun HtmlGameWebView(
  game: PreparedHtmlGame,
  reloadToken: Int,
  interactiveTouch: Boolean,
  modifier: Modifier = Modifier,
  onRuntimeCapabilities: (hasWebGl: Boolean, hasWebGpu: Boolean) -> Unit = { _, _ -> }
)

@Composable
fun HtmlGameChatBubbleCard(
  ciFile: CIFile,
  onDownloadFile: (() -> Unit)? = null,
  preloadedGame: PreparedHtmlGame? = null,
  modifier: Modifier = Modifier
) {
  var preparedGame by remember(ciFile.fileId, ciFile.fileName, preloadedGame) {
    mutableStateOf<PreparedHtmlGame?>(preloadedGame)
  }
  var preparedGame by remember(ciFile.fileId, ciFile.fileName) { mutableStateOf<PreparedHtmlGame?>(null) }
  var isPreparing by remember(ciFile.fileId) { mutableStateOf(false) }
  var showFullscreen by remember(ciFile.fileId) { mutableStateOf(false) }
  var inlineReloadToken by remember(ciFile.fileId) { mutableIntStateOf(0) }
  var runtimeWebGl by remember(ciFile.fileId) { mutableStateOf<Boolean?>(null) }
  var runtimeWebGpu by remember(ciFile.fileId) { mutableStateOf<Boolean?>(null) }

@Composable
fun HtmlGameChatBubbleCard(
  ciFile: CIFile,
  onDownloadFile: (() -> Unit)? = null,
  preloadedGame: PreparedHtmlGame? = null,
  modifier: Modifier = Modifier
) {
  var preparedGame by remember(ciFile.fileId, ciFile.fileName, preloadedGame) {
    mutableStateOf<PreparedHtmlGame?>(preloadedGame)
  }
  var isPreparing by remember(ciFile.fileId) { mutableStateOf(false) }
  var showFullscreen by remember(ciFile.fileId) { mutableStateOf(false) }
  var inlineReloadToken by remember(ciFile.fileId) { mutableIntStateOf(0) }
  var runtimeWebGl by remember(ciFile.fileId) { mutableStateOf<Boolean?>(null) }
  var runtimeWebGpu by remember(ciFile.fileId) { mutableStateOf<Boolean?>(null) }

  val activeInlineId by HtmlGameManager.activeInlineGameId.collectAsState()
  val isFileReady = HtmlGameManager.isFileReadyOnDisk(ciFile)
  val isDownloading = ciFile.fileStatus is CIFileStatus.RcvAccepted || ciFile.fileStatus is CIFileStatus.RcvTransfer
  val needsDownload = ciFile.fileStatus is CIFileStatus.RcvInvitation || ciFile.fileStatus is CIFileStatus.RcvAborted

  LaunchedEffect(ciFile.fileId, ciFile.fileStatus, isFileReady, preloadedGame) {
    if (preloadedGame != null) {
      preparedGame = preloadedGame
      isPreparing = false
    } else if (isFileReady) {
      isPreparing = true
      preparedGame = HtmlGameManager.prepareGame(ciFile)
      isPreparing = false
    }
  }
  val game = preparedGame
  val isInlinePlaying = game != null && activeInlineId == game.gameId && !showFullscreen

  // Если это ZIP-архив, в котором нет index.html — ничего не рисуем
  if (HtmlGameManager.isZipExtension(ciFile.fileName) && isFileReady && !isPreparing && game == null) {
    return
  }

  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val cardShape = RoundedCornerShape(20.dp)
  val stageShape = RoundedCornerShape(16.dp)
  val surfaceBg = if (isLight) {
    lerp(Color.White, primary, 0.08f).copy(alpha = 0.85f)
  } else {
    lerp(Color(0xFF0E1620), primary, 0.14f).copy(alpha = 0.85f)
  }
  val borderColor = if (isLight) primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f)

  val displayTitle = game?.title ?: ciFile.fileName.substringBeforeLast(".")
  val showWebGpuBadge = runtimeWebGpu == true || (runtimeWebGpu == null && game?.hintsWebGpu == true)
  val showWebGlBadge = runtimeWebGl == true || (runtimeWebGl == null && game?.hintsWebGl == true)

  Column(
    modifier = modifier
      .widthIn(min = 248.dp, max = 310.dp)
      .clip(cardShape)
      .background(surfaceBg)
      .border(0.85.dp, borderColor, cardShape)
      .padding(10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    // Заголовок и бейджи (WebGPU / WebGL / Sandbox)
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Box(
          modifier = Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(primary.copy(alpha = if (isLight) 0.15f else 0.24f)),
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = rememberVectorPainter(Icons.Default.SportsEsports),
            contentDescription = null,
            tint = primary,
            modifier = Modifier.size(18.dp)
          )
        }
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = displayTitle,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
          Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            GameTechBadge(text = if (game?.isArchiveBundle == true) "HTML5 ZIP" else "HTML5", color = primary)
            if (showWebGpuBadge) {
              GameTechBadge(text = "WebGPU", color = Color(0xFF00C896))
            }
            if (showWebGlBadge) {
              GameTechBadge(text = "WebGL", color = Color(0xFF42A5F5))
            }
          }
        }
      }

      if (game != null) {
        val fsInteraction = remember { MutableInteractionSource() }
        Box(
          modifier = Modifier
            .size(32.dp)
            .expressivePress(fsInteraction, targetScale = 0.88f)
            .clip(CircleShape)
            .background(primary.copy(alpha = if (isLight) 0.14f else 0.22f))
            .clickable(interactionSource = fsInteraction, indication = LocalIndication.current) {
              RichHaptics.perform(HapticPattern.CLICK)
              HtmlGameManager.setActiveInlineGame(null)
              showFullscreen = true
            },
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = rememberVectorPainter(Icons.Default.Fullscreen),
            contentDescription = "Fullscreen",
            tint = primary,
            modifier = Modifier.size(18.dp)
          )
        }
      }
    }

    // Область Preview (16:10)
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(186.dp)
        .clip(stageShape)
        .background(
          Brush.linearGradient(
            listOf(Color(0xFF0B111A), lerp(Color(0xFF101B29), primary, 0.20f))
          )
        )
        .border(0.75.dp, Color.White.copy(alpha = 0.12f), stageShape),
      contentAlignment = Alignment.Center
    ) {
      when {
        isDownloading || isPreparing -> {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            CircularProgressIndicator(
              color = primary,
              strokeWidth = 2.5.dp,
              modifier = Modifier.size(26.dp)
            )
            Text(
              text = if (isDownloading) "Downloading game..." else "Preparing sandbox...",
              color = Color.White.copy(alpha = 0.80f),
              fontSize = 12.sp
            )
          }
        }

        needsDownload -> {
          val dlInteraction = remember { MutableInteractionSource() }
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Box(
              modifier = Modifier
                .expressivePress(dlInteraction, targetScale = 0.92f)
                .clip(CircleShape)
                .background(primary.copy(alpha = 0.90f))
                .clickable(
                  interactionSource = dlInteraction,
                  indication = LocalIndication.current,
                  enabled = onDownloadFile != null
                ) {
                  RichHaptics.perform(HapticPattern.CLICK)
                  onDownloadFile?.invoke()
                }
                .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.ArrowDownward),
                  contentDescription = "Download",
                  tint = MaterialTheme.colors.onPrimary,
                  modifier = Modifier.size(16.dp)
                )
                Text(
                  text = "Download HTML Game",
                  color = MaterialTheme.colors.onPrimary,
                  fontSize = 12.5.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }
          }
        }

        isInlinePlaying && game != null -> {
          HtmlGameWebView(
            game = game,
            reloadToken = inlineReloadToken,
            interactiveTouch = true,
            modifier = Modifier.fillMaxSize(),
            onRuntimeCapabilities = { gl, gpu ->
              runtimeWebGl = gl
              runtimeWebGpu = gpu
            }
          )

          // Плавающие мини-кнопки управления в углу встроенного превью
          Row(
            modifier = Modifier
              .align(Alignment.TopEnd)
              .padding(6.dp)
              .clip(CircleShape)
              .background(Color.Black.copy(alpha = 0.56f))
              .border(0.6.dp, Color.White.copy(alpha = 0.22f), CircleShape)
              .padding(horizontal = 4.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.TICK)
                inlineReloadToken++
              },
              modifier = Modifier.size(26.dp)
            ) {
              Icon(
                painter = rememberVectorPainter(Icons.Default.Refresh),
                contentDescription = "Reload",
                tint = Color.White,
                modifier = Modifier.size(15.dp)
              )
            }
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                HtmlGameManager.setActiveInlineGame(null)
                showFullscreen = true
              },
              modifier = Modifier.size(26.dp)
            ) {
              Icon(
                painter = rememberVectorPainter(Icons.Default.Fullscreen),
                contentDescription = "Fullscreen",
                tint = Color.White,
                modifier = Modifier.size(16.dp)
              )
            }
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.TICK)
                HtmlGameManager.setActiveInlineGame(null)
              },
              modifier = Modifier.size(26.dp)
            ) {
              Icon(
                painter = rememberVectorPainter(Icons.Default.Stop),
                contentDescription = "Stop preview",
                tint = Color(0xFFFF6961),
                modifier = Modifier.size(15.dp)
              )
            }
          }
        }

        game != null -> {
          // Режим ожидания превью — быстрый старт inline или сразу на весь экран
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 14.dp)
          ) {
            Text(
              text = "Offline Sandbox • WebGL / WebGPU",
              color = Color.White.copy(alpha = 0.62f),
              fontSize = 11.sp,
              fontWeight = FontWeight.Medium
            )
            Row(
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              val previewInteraction = remember { MutableInteractionSource() }
              Box(
                modifier = Modifier
                  .expressivePress(previewInteraction, targetScale = 0.92f)
                  .clip(CircleShape)
                  .background(primary.copy(alpha = 0.92f))
                  .clickable(interactionSource = previewInteraction, indication = LocalIndication.current) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    HtmlGameManager.setActiveInlineGame(game.gameId)
                  }
                  .padding(horizontal = 14.dp, vertical = 8.dp)
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                  Icon(
                    painter = rememberVectorPainter(Icons.Default.PlayArrow),
                    contentDescription = "Preview",
                    tint = MaterialTheme.colors.onPrimary,
                    modifier = Modifier.size(16.dp)
                  )
                  Text(
                    text = "Preview",
                    color = MaterialTheme.colors.onPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                }
              }

              val fullInteraction = remember { MutableInteractionSource() }
              Box(
                modifier = Modifier
                  .expressivePress(fullInteraction, targetScale = 0.92f)
                  .clip(CircleShape)
                  .background(Color.White.copy(alpha = 0.14f))
                  .border(0.75.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                  .clickable(interactionSource = fullInteraction, indication = LocalIndication.current) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    HtmlGameManager.setActiveInlineGame(null)
                    showFullscreen = true
                  }
                  .padding(horizontal = 12.dp, vertical = 8.dp)
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                  Icon(
                    painter = rememberVectorPainter(Icons.Default.Fullscreen),
                    contentDescription = "Fullscreen",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                  )
                  Text(
                    text = "Full",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                  )
                }
              }
            }
          }
        }
      }
    }
  }

  if (showFullscreen && game != null) {
    HtmlGameFullscreenDialog(
      game = game,
      onDismiss = { showFullscreen = false }
    )
  }
}

@Composable
private fun GameTechBadge(text: String, color: Color) {
  Box(
    modifier = Modifier
      .clip(RoundedCornerShape(6.dp))
      .background(color.copy(alpha = 0.18f))
      .padding(horizontal = 5.dp, vertical = 1.5.dp)
  ) {
    Text(
      text = text,
      fontSize = 9.5.sp,
      fontWeight = FontWeight.Bold,
      color = color,
      maxLines = 1
    )
  }
}

@Composable
fun HtmlGameFullscreenDialog(
  game: PreparedHtmlGame,
  onDismiss: () -> Unit
) {
  var reloadToken by remember { mutableIntStateOf(0) }
  var hudVisible by remember { mutableStateOf(true) }
  var runtimeWebGl by remember { mutableStateOf<Boolean?>(null) }
  var runtimeWebGpu by remember { mutableStateOf<Boolean?>(null) }

  val glassTint = Color(0xFF0A141C).copy(alpha = 0.56f)

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false)
  ) {
    if (appPlatform.isAndroid) {
      BackHandler(onBack = onDismiss)
    }

    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color.Black)
    ) {
      HtmlGameWebView(
        game = game,
        reloadToken = reloadToken,
        interactiveTouch = true,
        modifier = Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding(),
        onRuntimeCapabilities = { gl, gpu ->
          runtimeWebGl = gl
          runtimeWebGpu = gpu
        }
      )

      // Верхняя плавающая панель (сворачивается в компактную кнопку, чтобы не мешать HUD игры)
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(horizontal = 12.dp, vertical = 10.dp)
      ) {
        AnimatedVisibility(
          visible = hudVisible,
          enter = fadeIn(tween(180)),
          exit = fadeOut(tween(150))
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            LiquidGlassSurface(
              modifier = Modifier.weight(1f).height(42.dp),
              shape = RoundedCornerShape(21.dp),
              cornerRadius = 21.dp,
              blurRadius = 6.dp,
              tintColor = glassTint,
              contentColor = Color.White,
              useBackdrop = false
            ) {
              Row(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Text(
                  text = game.title,
                  color = Color.White,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f)
                )
                if (runtimeWebGpu == true) {
                  GameTechBadge("WebGPU", Color(0xFF00E6A8))
                } else if (runtimeWebGl == true) {
                  GameTechBadge("WebGL", Color(0xFF64B5F6))
                }
              }
            }

            LiquidGlassSurface(
              modifier = Modifier.size(42.dp),
              shape = CircleShape,
              cornerRadius = 21.dp,
              blurRadius = 6.dp,
              tintColor = glassTint,
              contentColor = Color.White,
              useBackdrop = false,
              contentAlignment = Alignment.Center
            ) {
              IconButton(onClick = {
                RichHaptics.perform(HapticPattern.TICK)
                reloadToken++
              }) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Refresh),
                  contentDescription = "Reload",
                  tint = Color.White,
                  modifier = Modifier.size(19.dp)
                )
              }
            }

            LiquidGlassSurface(
              modifier = Modifier.size(42.dp),
              shape = CircleShape,
              cornerRadius = 21.dp,
              blurRadius = 6.dp,
              tintColor = glassTint,
              contentColor = Color.White,
              useBackdrop = false,
              contentAlignment = Alignment.Center
            ) {
              IconButton(onClick = {
                RichHaptics.perform(HapticPattern.TICK)
                hudVisible = false
              }) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.VisibilityOff),
                  contentDescription = "Hide bar",
                  tint = Color.White,
                  modifier = Modifier.size(18.dp)
                )
              }
            }

            LiquidGlassSurface(
              modifier = Modifier.size(42.dp),
              shape = CircleShape,
              cornerRadius = 21.dp,
              blurRadius = 6.dp,
              tintColor = glassTint,
              contentColor = Color.White,
              useBackdrop = false,
              contentAlignment = Alignment.Center
            ) {
              IconButton(onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                onDismiss()
              }) {
                Icon(
                  painter = rememberVectorPainter(Icons.Default.Close),
                  contentDescription = "Close",
                  tint = Color.White,
                  modifier = Modifier.size(19.dp)
                )
              }
            }
          }
        }

        if (!hudVisible) {
          LiquidGlassSurface(
            modifier = Modifier
              .align(Alignment.TopEnd)
              .size(36.dp),
            shape = CircleShape,
            cornerRadius = 18.dp,
            blurRadius = 5.dp,
            tintColor = glassTint,
            contentColor = Color.White,
            useBackdrop = false,
            contentAlignment = Alignment.Center
          ) {
            IconButton(onClick = {
              RichHaptics.perform(HapticPattern.TICK)
              hudVisible = true
            }) {
              Icon(
                painter = rememberVectorPainter(Icons.Default.Visibility),
                contentDescription = "Show bar",
                tint = Color.White,
                modifier = Modifier.size(17.dp)
              )
            }
          }
        }
      }
    }
  }
}
