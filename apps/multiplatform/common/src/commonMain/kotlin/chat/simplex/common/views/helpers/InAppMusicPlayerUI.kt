package chat.simplex.common.views.helpers

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.simplex.common.platform.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Глобальный оверлей музыкального плеера в стиле Liquid Capsule / Liquid Capsule Ultra:
 * - плавающий стеклянный Mini-Player (перетаскивается вертикально с физикой жидкости);
 * - полноэкранный плеер с живым преломлением обложки, волнистой перемоткой и очередью.
 */
@Composable
fun BoxScope.InAppMusicPlayerOverlay() {
  val state by InAppMusicPlayer.state.collectAsState()
  val track = state.currentTrack

  var dragOffsetY by remember { mutableFloatStateOf(0f) }

  AnimatedVisibility(
    visible = track != null && !state.isExpanded,
    enter = fadeIn(tween(220)) + slideInVertically(
      animationSpec = spring(dampingRatio = 0.78f, stiffness = 360f)
    ) { -it / 2 },
    exit = fadeOut(tween(180)) + slideOutVertically { -it / 2 },
    modifier = Modifier
      .align(Alignment.TopCenter)
      .statusBarsPadding()
      .padding(top = 62.dp, start = 10.dp, end = 10.dp)
      .offset { IntOffset(0, dragOffsetY.roundToInt()) }
  ) {
    if (track != null) {
      FloatingMiniMusicPlayer(
        state = state,
        track = track,
        onDragY = { delta ->
          dragOffsetY = (dragOffsetY + delta).coerceIn(-40f, 900f)
        }
      )
    }
  }

  if (track != null && state.isExpanded) {
    FullScreenMusicPlayerDialog(
      state = state,
      track = track,
      onDismiss = { InAppMusicPlayer.closeExpanded() }
    )
  }
}

@Composable
private fun FloatingMiniMusicPlayer(
  state: MusicPlayerState,
  track: MusicTrack,
  onDragY: (Float) -> Unit
) {
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface

  val progress = if (state.durationMs > 0L) {
    (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
  } else 0f

  val miniBackdrop = rememberChatBackdropState()
  val cardInteraction = remember { MutableInteractionSource() }
  val playInteraction = remember { MutableInteractionSource() }
  val nextInteraction = remember { MutableInteractionSource() }
  val closeInteraction = remember { MutableInteractionSource() }

  val capsuleShape = RoundedCornerShape(28.dp)
  val glassBlur = if (ultraMode) 3.5.dp else 5.5.dp
  val glassTint = if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.14f).copy(alpha = if (ultraMode) 0.30f else 0.48f)
  } else {
    lerp(Color(0xFF0A141C), primary, 0.18f).copy(alpha = if (ultraMode) 0.34f else 0.54f)
  }

  val playCorner by animateDpAsState(
    targetValue = if (state.isPlaying) 12.dp else 19.dp,
    animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
    label = "MiniPlayCorner"
  )

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(cardInteraction, targetScale = 0.985f)
      .shadow(elevation = if (ultraMode) 14.dp else 10.dp, shape = capsuleShape, clip = false)
      .clip(capsuleShape)
      .pointerInput(Unit) {
        detectVerticalDragGestures { _, dragAmount ->
          miniBackdrop.pushMotionDelta(dragAmount * if (ultraMode) 1.7f else 1.15f)
          onDragY(dragAmount)
        }
      }
  ) {
    // Фоновый слой внутри капсулы для живого AGSL-преломления Liquid Capsule / Ultra
    Box(
      modifier = Modifier
        .matchParentSize()
        .captureChatBackdrop(miniBackdrop)
        .background(
          Brush.horizontalGradient(
            colors = if (isLight) {
              listOf(
                lerp(Color(0xFFE7F2FC), primary, 0.22f),
                lerp(Color(0xFFF7FAFF), primary, 0.10f),
                lerp(Color(0xFFDFEEFB), primary, 0.26f)
              )
            } else {
              listOf(
                lerp(Color(0xFF0C1520), primary, 0.30f),
                lerp(Color(0xFF091018), primary, 0.14f),
                lerp(Color(0xFF0D1824), primary, 0.26f)
              )
            }
          )
        )
    ) {
      if (track.coverArt != null) {
        Image(
          bitmap = track.coverArt,
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier
            .matchParentSize()
            .blur(if (ultraMode) 14.dp else 22.dp)
            .graphicsLayer { alpha = if (isLight) 0.26f else 0.42f }
        )
      }
    }

    CompositionLocalProvider(LocalChatBackdrop provides miniBackdrop) {
      LiquidGlassSurface(
        modifier = Modifier
          .fillMaxWidth()
          .clickable(
            interactionSource = cardInteraction,
            indication = null
          ) {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.openExpanded()
          },
        shape = capsuleShape,
        cornerRadius = 28.dp,
        blurRadius = glassBlur,
        tintColor = glassTint,
        useBackdrop = true
      ) {
        Column(Modifier.fillMaxWidth()) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            MusicCoverArt(
              cover = track.coverArt,
              size = 42.dp,
              cornerRadius = 14.dp,
              showGlassRim = true,
              ultraMode = ultraMode
            )

            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = track.title,
                color = onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = "${track.artist} • ${formatMusicTime(state.positionMs)}",
                color = onSurface.copy(alpha = 0.68f),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }

            // Кнопка Play/Pause в стиле Expressive Capsule
            Box(
              modifier = Modifier
                .size(38.dp)
                .expressivePress(playInteraction, targetScale = 0.90f)
                .clip(RoundedCornerShape(playCorner))
                .background(primary.copy(alpha = if (isLight) 0.16f else 0.24f))
                .border(
                  width = 0.75.dp,
                  color = primary.copy(alpha = if (ultraMode) 0.48f else 0.30f),
                  shape = RoundedCornerShape(playCorner)
                )
                .clickable(
                  interactionSource = playInteraction,
                  indication = null
                ) {
                  RichHaptics.perform(HapticPattern.CLICK)
                  miniBackdrop.pushMotionDelta(if (ultraMode) 28f else 16f)
                  InAppMusicPlayer.togglePlayPause()
                },
              contentAlignment = Alignment.Center
            ) {
              if (state.isLoading) {
                CircularProgressIndicator(
                  modifier = Modifier.size(18.dp),
                  strokeWidth = 2.dp,
                  color = primary
                )
              } else if (state.isPlaying) {
                MusicPauseIcon(tint = primary, size = 18.dp)
              } else {
                MusicPlayIcon(tint = primary, size = 18.dp)
              }
            }

            if (state.queue.size > 1) {
              Box(
                modifier = Modifier
                  .size(34.dp)
                  .expressivePress(nextInteraction, targetScale = 0.90f)
                  .clip(CircleShape)
                  .clickable(
                    interactionSource = nextInteraction,
                    indication = null
                  ) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    miniBackdrop.pushMotionDelta(22f)
                    InAppMusicPlayer.next()
                  },
                contentAlignment = Alignment.Center
              ) {
                MusicSkipNextIcon(tint = onSurface.copy(alpha = 0.85f), size = 18.dp)
              }
            }

            Box(
              modifier = Modifier
                .size(32.dp)
                .expressivePress(closeInteraction, targetScale = 0.90f)
                .clip(CircleShape)
                .clickable(
                  interactionSource = closeInteraction,
                  indication = null
                ) {
                  RichHaptics.perform(HapticPattern.CLICK)
                  InAppMusicPlayer.close()
                },
              contentAlignment = Alignment.Center
            ) {
              MusicCloseIcon(tint = onSurface.copy(alpha = 0.65f), size = 15.dp)
            }
          }

          // Expressive волнистый прогресс-бар внизу мини-плеера
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp)
              .padding(bottom = 5.dp)
          ) {
            ExpressiveWavyRecordingBar(
              isActive = state.isPlaying,
              progress = progress,
              color = primary,
              trackColor = onSurface.copy(alpha = 0.14f),
              wavelength = 18.dp,
              amplitude = if (ultraMode) 2.2.dp else 1.7.dp,
              strokeWidth = 2.3.dp
            )
          }
        }
      }
    }
  }
}

@Composable
private fun FullScreenMusicPlayerDialog(
  state: MusicPlayerState,
  track: MusicTrack,
  onDismiss: () -> Unit
) {
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface

  val playerBackdrop = rememberChatBackdropState()

  var showQueue by remember { mutableStateOf(false) }
  var isDraggingScrubber by remember { mutableStateOf(false) }
  var dragProgress by remember { mutableFloatStateOf(0f) }

  val pickLocalAudio = rememberPickLocalAudioLauncher { uris ->
    InAppMusicPlayer.addAndPlayLocalUris(uris)
  }

  val displayPosMs = if (isDraggingScrubber) {
    (dragProgress * state.durationMs).toLong()
  } else {
    state.positionMs
  }
  val normalizedProgress = if (state.durationMs > 0L) {
    (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
  } else 0f

  // Дыхание обложки и морфинг центральной кнопки Play/Pause
  val coverScale by animateFloatAsState(
    targetValue = if (state.isPlaying) 1f else 0.93f,
    animationSpec = spring(dampingRatio = 0.70f, stiffness = 260f),
    label = "PlayerCoverScale"
  )
  val mainPlayCorner by animateDpAsState(
    targetValue = if (state.isPlaying) 24.dp else 36.dp,
    animationSpec = spring(dampingRatio = 0.68f, stiffness = 340f),
    label = "MainPlayCorner"
  )

  val capsuleBlur = if (ultraMode) 3.8.dp else 6.0.dp
 val islandTint = if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.11f).copy(alpha = if (ultraMode) 0.30f else 0.50f)
  } else {
    lerp(Color(0xFF0A141C), primary, 0.15f).copy(alpha = if (ultraMode) 0.33f else 0.54f)
  }
  val deckTint = if (isLight) {
    lerp(Color(0xFFF5FAFF), primary, 0.10f).copy(alpha = if (ultraMode) 0.38f else 0.62f)
  } else {
    lerp(Color(0xFF09121A), primary, 0.14f).copy(alpha = if (ultraMode) 0.40f else 0.64f)
  }
  
  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false)
  ) {
    Box(modifier = Modifier.fillMaxSize()) {
      // 1. Атмосферный фон (обложка + плавающие световые сферы), записываемый в playerBackdrop
      MusicAtmosphericBackdrop(
        cover = track.coverArt,
        primary = primary,
        isLight = isLight,
        isPlaying = state.isPlaying,
        ultraMode = ultraMode,
        modifier = Modifier
          .fillMaxSize()
          .captureChatBackdrop(playerBackdrop)
      )

      // 2. Интерфейс плеера поверх живого Liquid Capsule / Ultra стекла
      CompositionLocalProvider(LocalChatBackdrop provides playerBackdrop) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          // Верхняя островная панель в стиле ChatInfoToolbar
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            LiquidPlayerIconButton(
              size = 46.dp,
              blurRadius = capsuleBlur,
              tintColor = islandTint,
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                onDismiss()
              }
            ) {
              MusicChevronDownIcon(tint = primary, size = 22.dp)
            }

            LiquidGlassSurface(
              modifier = Modifier
                .weight(1f)
                .height(46.dp),
              shape = RoundedCornerShape(23.dp),
              cornerRadius = 23.dp,
              blurRadius = capsuleBlur,
              tintColor = islandTint,
              contentAlignment = Alignment.Center
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 14.dp)
              ) {
                Box(
                  modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (state.isPlaying) primary else onSurface.copy(alpha = 0.35f))
                )
                Text(
                  text = if (ultraMode) "LIQUID ULTRA" else "LIQUID CAPSULE",
                  color = onSurface.copy(alpha = 0.72f),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  letterSpacing = 0.9.sp,
                  maxLines = 1
                )
                Text(
                  text = "${state.currentIndex + 1}/${state.queue.size}",
                  color = primary,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                  fontFamily = FontFamily.Monospace
                )
              }
            }

            // Кнопка добавления локальных треков
            val localInteraction = remember { MutableInteractionSource() }
            LiquidGlassSurface(
              modifier = Modifier
                .height(46.dp)
                .expressivePress(localInteraction, targetScale = 0.93f)
                .clickable(
                  interactionSource = localInteraction,
                  indication = null
                ) {
                  RichHaptics.perform(HapticPattern.CLICK)
                  pickLocalAudio()
                },
              shape = RoundedCornerShape(23.dp),
              cornerRadius = 23.dp,
              blurRadius = capsuleBlur,
              tintColor = islandTint,
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = "+ Local",
                color = primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 13.dp)
              )
            }

            LiquidPlayerIconButton(
              size = 46.dp,
              blurRadius = capsuleBlur,
              tintColor = islandTint,
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                InAppMusicPlayer.close()
              }
            ) {
              MusicCloseIcon(tint = onSurface.copy(alpha = 0.82f), size = 18.dp)
            }
          }

          Spacer(Modifier.height(14.dp))

          // Центральная область: обложка или стеклянная очередь
          AnimatedContent(
            targetState = showQueue,
            transitionSpec = {
              (fadeIn(tween(220)) + scaleIn(initialScale = 0.96f, animationSpec = tween(220)))
                .togetherWith(fadeOut(tween(180)) + scaleOut(targetScale = 0.96f, animationSpec = tween(180)))
            },
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth(),
            label = "PlayerCenterStage"
          ) { queueVisible ->
            if (queueVisible) {
              LiquidGlassSurface(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(30.dp),
                cornerRadius = 30.dp,
                blurRadius = capsuleBlur,
                tintColor = deckTint
              ) {
                Column(
                  modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 12.dp)
                ) {
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                  ) {
                    Text(
                      text = "Up Next",
                      color = onSurface,
                      fontSize = 16.sp,
                      fontWeight = FontWeight.Bold
                    )
                    Text(
                      text = "${state.queue.size} tracks",
                      color = onSurface.copy(alpha = 0.60f),
                      fontSize = 12.sp,
                      fontFamily = FontFamily.Monospace
                    )
                  }

                  Spacer(Modifier.height(8.dp))

                  LazyColumn(
                    modifier = Modifier
                      .weight(1f)
                      .fillMaxWidth()
                      .nestedScroll(playerBackdrop.nestedScrollConnection),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                  ) {
                    itemsIndexed(state.queue, key = { idx, t -> "${t.id}_$idx" }) { idx, item ->
                      val isCurrent = idx == state.currentIndex
                      val rowInteraction = remember { MutableInteractionSource() }
                      val rowShape = RoundedCornerShape(20.dp)
                      val rowBg = if (isCurrent) {
                        primary.copy(alpha = if (isLight) 0.16f else 0.24f)
                      } else {
                        onSurface.copy(alpha = if (isLight) 0.05f else 0.07f)
                      }
                      Row(
                        modifier = Modifier
                          .fillMaxWidth()
                          .expressivePress(rowInteraction, targetScale = 0.97f)
                          .clip(rowShape)
                          .background(rowBg)
                          .border(
                            width = if (isCurrent) 1.dp else 0.5.dp,
                            color = if (isCurrent) primary.copy(alpha = 0.5f) else onSurface.copy(alpha = 0.08f),
                            shape = rowShape
                          )
                          .clickable(
                            interactionSource = rowInteraction,
                            indication = null
                          ) {
                            RichHaptics.perform(HapticPattern.CLICK)
                            InAppMusicPlayer.playIndex(idx)
                          }
                          .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                      ) {
                        MusicCoverArt(
                          cover = item.coverArt,
                          size = 44.dp,
                          cornerRadius = 13.dp,
                          showGlassRim = isCurrent,
                          ultraMode = ultraMode
                        )
                        Column(Modifier.weight(1f)) {
                          Text(
                            text = item.title,
                            color = if (isCurrent) primary else onSurface,
                            fontSize = 14.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                          )
                          Text(
                            text = item.artist,
                            color = onSurface.copy(alpha = 0.62f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                          )
                        }
                        if (item.durationMs > 0L) {
                          Text(
                            text = formatMusicTime(item.durationMs),
                            color = if (isCurrent) primary else onSurface.copy(alpha = 0.55f),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace
                          )
                        }
                      }
                    }
                  }
                }
              }
            } else {
              Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
              ) {
                val frameShape = RoundedCornerShape(36.dp)
                LiquidGlassSurface(
                  modifier = Modifier
                    .graphicsLayer {
                      scaleX = coverScale
                      scaleY = coverScale
                    }
                    .shadow(
                      elevation = if (state.isPlaying) 24.dp else 10.dp,
                      shape = frameShape,
                      clip = false
                    )
                    .size(286.dp),
                  shape = frameShape,
                  cornerRadius = 36.dp,
                  blurRadius = capsuleBlur,
                  tintColor = islandTint,
                  contentAlignment = Alignment.Center
                ) {
                  MusicCoverArt(
                    cover = track.coverArt,
                    size = 266.dp,
                    cornerRadius = 28.dp,
                    showGlassRim = true,
                    ultraMode = ultraMode
                  )
                }
              }
            }
          }

          Spacer(Modifier.height(14.dp))

          // Нижняя стеклянная дека управления (Liquid Capsule / Ultra Deck)
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(32.dp),
            cornerRadius = 32.dp,
            blurRadius = capsuleBlur,
            tintColor = deckTint
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              // Название и исполнитель
              Text(
                text = track.title,
                color = onSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
              )
              Spacer(Modifier.height(4.dp))
              Text(
                text = track.artist,
                color = onSurface.copy(alpha = 0.66f),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
              )

              Spacer(Modifier.height(16.dp))

              // Интерактивная Expressive волнистая шкала перемотки
              InteractiveExpressiveScrubber(
                progress = if (isDraggingScrubber) dragProgress else normalizedProgress,
                isPlaying = state.isPlaying && !isDraggingScrubber,
                primary = primary,
                trackColor = onSurface.copy(alpha = 0.18f),
                ultraMode = ultraMode,
                onScrubStartOrMove = { fraction, deltaPx ->
                  isDraggingScrubber = true
                  dragProgress = fraction
                  playerBackdrop.pushMotionDelta(deltaPx * if (ultraMode) 1.5f else 0.9f)
                },
                onScrubEnd = { fraction ->
                  RichHaptics.perform(HapticPattern.TICK)
                  InAppMusicPlayer.seekTo((fraction * state.durationMs).toLong())
                  isDraggingScrubber = false
                }
              )

              Spacer(Modifier.height(6.dp))

              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween
              ) {
                Text(
                  text = formatMusicTime(displayPosMs),
                  color = onSurface.copy(alpha = 0.65f),
                  fontSize = 12.sp,
                  fontFamily = FontFamily.Monospace
                )
                Text(
                  text = formatMusicTime(state.durationMs),
                  color = onSurface.copy(alpha = 0.65f),
                  fontSize = 12.sp,
                  fontFamily = FontFamily.Monospace
                )
              }

              Spacer(Modifier.height(14.dp))

              // Главные кнопки управления
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
              ) {
                LiquidPlayerIconButton(
                  size = 44.dp,
                  blurRadius = capsuleBlur,
                  tintColor = if (state.shuffleEnabled) primary.copy(alpha = 0.22f) else islandTint,
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    InAppMusicPlayer.toggleShuffle()
                  }
                ) {
                  MusicShuffleIcon(
                    tint = if (state.shuffleEnabled) primary else onSurface.copy(alpha = 0.62f),
                    size = 20.dp
                  )
                }

                LiquidPlayerIconButton(
                  size = 52.dp,
                  blurRadius = capsuleBlur,
                  tintColor = islandTint,
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    playerBackdrop.pushMotionDelta(-36f)
                    InAppMusicPlayer.previous()
                  }
                ) {
                  MusicSkipPreviousIcon(tint = onSurface, size = 25.dp)
                }

                // Центральная Expressive Play/Pause капсула
                val mainPlayInteraction = remember { MutableInteractionSource() }
                val mainPlayShape = RoundedCornerShape(mainPlayCorner)
                Box(
                  modifier = Modifier
                    .size(72.dp)
                    .expressivePress(mainPlayInteraction, targetScale = 0.91f)
                    .shadow(elevation = if (ultraMode) 14.dp else 8.dp, shape = mainPlayShape, clip = false)
                    .clip(mainPlayShape)
                    .background(
                      Brush.verticalGradient(
                        colors = listOf(
                          lerp(primary, Color.White, if (ultraMode) 0.20f else 0.10f),
                          primary,
                          lerp(primary, Color.Black, 0.14f)
                        )
                      )
                    )
                    .border(
                      width = 1.dp,
                      brush = Brush.verticalGradient(
                        colors = listOf(
                          Color.White.copy(alpha = if (ultraMode) 0.65f else 0.42f),
                          Color.Transparent,
                          Color.White.copy(alpha = 0.18f)
                        )
                      ),
                      shape = mainPlayShape
                    )
                    .clickable(
                      interactionSource = mainPlayInteraction,
                      indication = null
                    ) {
                      RichHaptics.perform(HapticPattern.CLICK)
                      playerBackdrop.pushMotionDelta(if (ultraMode) 45f else 24f)
                      InAppMusicPlayer.togglePlayPause()
                    },
                  contentAlignment = Alignment.Center
                ) {
                  if (state.isLoading) {
                    CircularProgressIndicator(
                      modifier = Modifier.size(28.dp),
                      strokeWidth = 2.5.dp,
                      color = Color.White
                    )
                  } else if (state.isPlaying) {
                    MusicPauseIcon(tint = Color.White, size = 30.dp)
                  } else {
                    MusicPlayIcon(tint = Color.White, size = 30.dp)
                  }
                }

                LiquidPlayerIconButton(
                  size = 52.dp,
                  blurRadius = capsuleBlur,
                  tintColor = islandTint,
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    playerBackdrop.pushMotionDelta(36f)
                    InAppMusicPlayer.next()
                  }
                ) {
                  MusicSkipNextIcon(tint = onSurface, size = 25.dp)
                }

                LiquidPlayerIconButton(
                  size = 44.dp,
                  blurRadius = capsuleBlur,
                  tintColor = if (state.repeatMode != MusicRepeatMode.OFF) primary.copy(alpha = 0.22f) else islandTint,
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    InAppMusicPlayer.cycleRepeatMode()
                  }
                ) {
                  Box(contentAlignment = Alignment.Center) {
                    MusicRepeatIcon(
                      tint = if (state.repeatMode != MusicRepeatMode.OFF) primary else onSurface.copy(alpha = 0.62f),
                      size = 20.dp
                    )
                    if (state.repeatMode == MusicRepeatMode.ONE) {
                      Text(
                        text = "1",
                        color = primary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.ExtraBold
                      )
                    }
                  }
                }
              }

              Spacer(Modifier.height(16.dp))

              // Нижний ряд капсул: Скорость и Очередь
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                val speedInteraction = remember { MutableInteractionSource() }
                LiquidGlassSurface(
                  modifier = Modifier
                    .height(38.dp)
                    .expressivePress(speedInteraction, targetScale = 0.93f)
                    .clickable(
                      interactionSource = speedInteraction,
                      indication = null
                    ) {
                      RichHaptics.perform(HapticPattern.CLICK)
                      InAppMusicPlayer.cycleSpeed()
                    },
                  shape = RoundedCornerShape(19.dp),
                  cornerRadius = 19.dp,
                  blurRadius = capsuleBlur,
                  tintColor = islandTint,
                  contentAlignment = Alignment.Center
                ) {
                  val speedLabel = if (state.speed % 1f == 0f) "${state.speed.toInt()}x" else "${state.speed}x"
                  Text(
                    text = speedLabel,
                    color = primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 16.dp)
                  )
                }

                val queueInteraction = remember { MutableInteractionSource() }
                LiquidGlassSurface(
                  modifier = Modifier
                    .height(38.dp)
                    .expressivePress(queueInteraction, targetScale = 0.93f)
                    .clickable(
                      interactionSource = queueInteraction,
                      indication = null
                    ) {
                      RichHaptics.perform(HapticPattern.CLICK)
                      showQueue = !showQueue
                    },
                  shape = RoundedCornerShape(19.dp),
                  cornerRadius = 19.dp,
                  blurRadius = capsuleBlur,
                  tintColor = if (showQueue) primary.copy(alpha = 0.24f) else islandTint,
                  contentAlignment = Alignment.Center
                ) {
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 16.dp)
                  ) {
                    MusicQueueIcon(tint = if (showQueue) primary else onSurface, size = 16.dp)
                    Text(
                      text = if (showQueue) "Cover" else "Queue",
                      color = if (showQueue) primary else onSurface,
                      fontSize = 13.sp,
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
  }
}

@Composable
private fun LiquidPlayerIconButton(
  size: Dp,
  blurRadius: Dp,
  tintColor: Color,
  onClick: () -> Unit,
  content: @Composable BoxScope.() -> Unit
) {
  val interaction = remember { MutableInteractionSource() }
  LiquidGlassSurface(
    modifier = Modifier
      .size(size)
      .expressivePress(interaction, targetScale = 0.91f)
      .clickable(
        interactionSource = interaction,
        indication = null,
        onClick = onClick
      ),
    shape = CircleShape,
    cornerRadius = size / 2f,
    blurRadius = blurRadius,
    tintColor = tintColor,
    contentAlignment = Alignment.Center,
    content = content
  )
}

@Composable
private fun InteractiveExpressiveScrubber(
  progress: Float,
  isPlaying: Boolean,
  primary: Color,
  trackColor: Color,
  ultraMode: Boolean,
  onScrubStartOrMove: (fraction: Float, deltaPx: Float) -> Unit,
  onScrubEnd: (fraction: Float) -> Unit
) {
  var widthPx by remember { mutableFloatStateOf(1f) }
  var currentDragFraction by remember { mutableFloatStateOf(progress) }
  val clamped = progress.coerceIn(0f, 1f)

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .height(30.dp)
      .onSizeChanged { if (it.width > 0) widthPx = it.width.toFloat() }
      .pointerInput(Unit) {
        detectTapGestures { offset ->
          val f = (offset.x / widthPx).coerceIn(0f, 1f)
          onScrubStartOrMove(f, 18f)
          onScrubEnd(f)
        }
      }
      .pointerInput(Unit) {
        detectHorizontalDragGestures(
          onDragStart = { offset ->
            currentDragFraction = (offset.x / widthPx).coerceIn(0f, 1f)
            onScrubStartOrMove(currentDragFraction, 0f)
          },
          onHorizontalDrag = { change, dragAmount ->
            change.consume()
            currentDragFraction = (change.position.x / widthPx).coerceIn(0f, 1f)
            onScrubStartOrMove(currentDragFraction, dragAmount)
          },
          onDragEnd = {
            onScrubEnd(currentDragFraction)
          },
          onDragCancel = {
            onScrubEnd(currentDragFraction)
          }
        )
      },
    contentAlignment = Alignment.Center
  ) {
    ExpressiveWavyRecordingBar(
      isActive = isPlaying,
      progress = clamped,
      color = primary,
      trackColor = trackColor,
      wavelength = 22.dp,
      amplitude = if (ultraMode) 3.8.dp else 3.2.dp,
      strokeWidth = 3.4.dp
    )

    // Жидкий бегунок на активной точке прогресса
    Canvas(modifier = Modifier.fillMaxSize()) {
      val thumbX = (size.width * clamped).coerceIn(8.dp.toPx(), (size.width - 8.dp.toPx()).coerceAtLeast(8.dp.toPx()))
      val cy = size.height * 0.5f
      val thumbH = 18.dp.toPx()
      val thumbW = 5.5.dp.toPx()
      drawRoundRect(
        color = primary,
        topLeft = Offset(thumbX - thumbW / 2f, cy - thumbH / 2f),
        size = Size(thumbW, thumbH),
        cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f)
      )
      drawRoundRect(
        color = Color.White.copy(alpha = if (ultraMode) 0.78f else 0.55f),
        topLeft = Offset(thumbX - thumbW / 2f, cy - thumbH / 2f),
        size = Size(thumbW, thumbH),
        cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f),
        style = Stroke(width = 1.dp.toPx())
      )
    }
  }
}

@Composable
private fun MusicAtmosphericBackdrop(
  cover: ImageBitmap?,
  primary: Color,
  isLight: Boolean,
  isPlaying: Boolean,
  ultraMode: Boolean,
  modifier: Modifier = Modifier
) {
  val orbitPhase = if (isPlaying) {
    val infinite = rememberInfiniteTransition(label = "MusicBackdropOrbit")
    infinite.animateFloat(
      initialValue = 0f,
      targetValue = (2.0 * PI).toFloat(),
      animationSpec = infiniteRepeatable(
        animation = tween(durationMillis = 14_000, easing = LinearEasing),
        repeatMode = RepeatMode.Restart
      ),
      label = "OrbitAngle"
    ).value
  } else {
    0.7f
  }

  val baseTop = if (isLight) {
    lerp(Color(0xFFEAF3FC), primary, if (ultraMode) 0.24f else 0.16f)
  } else {
    lerp(Color(0xFF0A121C), primary, if (ultraMode) 0.30f else 0.20f)
  }
  val baseBottom = if (isLight) {
    lerp(Color(0xFFF6FAFF), primary, 0.08f)
  } else {
    lerp(Color(0xFF05080D), primary, 0.08f)
  }

  Box(
    modifier = modifier.background(
      Brush.verticalGradient(colors = listOf(baseTop, baseBottom))
    )
  ) {
    if (cover != null) {
      Image(
        bitmap = cover,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
          .fillMaxSize()
          .blur(if (ultraMode) 36.dp else 48.dp)
          .graphicsLayer {
            scaleX = 1.18f
            scaleY = 1.18f
            alpha = if (isLight) {
              if (ultraMode) 0.34f else 0.24f
            } else {
              if (ultraMode) 0.48f else 0.36f
            }
          }
      )
    }

    // Две мягкие динамические световые сферы для объёма преломления в стекле
    Canvas(modifier = Modifier.fillMaxSize()) {
      val orb1Center = Offset(
        x = size.width * (0.28f + 0.14f * cos(orbitPhase)),
        y = size.height * (0.24f + 0.08f * sin(orbitPhase))
      )
      val orb2Center = Offset(
        x = size.width * (0.74f - 0.14f * sin(orbitPhase)),
        y = size.height * (0.76f - 0.08f * cos(orbitPhase))
      )
     val orbAlpha = if (ultraMode) {
        if (isLight) 0.25f else 0.28f
      } else {
        if (isLight) 0.16f else 0.19f
      }
      drawCircle(
        brush = Brush.radialGradient(
          colors = listOf(primary.copy(alpha = orbAlpha), Color.Transparent),
          center = orb1Center,
          radius = size.minDimension * 0.72f
        ),
        center = orb1Center,
        radius = size.minDimension * 0.72f
      )
      drawCircle(
        brush = Brush.radialGradient(
          colors = listOf(
            lerp(primary, if (isLight) Color(0xFFFFFFFF) else Color(0xFF7AD7FF), 0.35f).copy(alpha = orbAlpha * 0.85f),
            Color.Transparent
          ),
          center = orb2Center,
          radius = size.minDimension * 0.68f
        ),
        center = orb2Center,
        radius = size.minDimension * 0.68f
      )
    }
  }
}

@Composable
fun MusicCoverArt(
  cover: ImageBitmap?,
  size: Dp,
  cornerRadius: Dp,
  modifier: Modifier = Modifier,
  showGlassRim: Boolean = false,
  ultraMode: Boolean = false
) {
  val primary = MaterialTheme.colors.primary
  val shape = RoundedCornerShape(cornerRadius)
  Box(
    modifier = modifier
      .size(size)
      .clip(shape)
      .background(
        Brush.linearGradient(
          colors = listOf(
            lerp(Color(0xFF1E2633), primary, 0.45f),
            lerp(Color(0xFF10151D), primary, 0.18f)
          )
        )
      )
      .then(
        if (showGlassRim) {
          Modifier.border(
            width = if (ultraMode) 1.dp else 0.75.dp,
            brush = Brush.linearGradient(
              colors = listOf(
                Color.White.copy(alpha = if (ultraMode) 0.42f else 0.24f),
                primary.copy(alpha = if (ultraMode) 0.25f else 0.14f),
                Color.White.copy(alpha = if (ultraMode) 0.17f else 0.10f)
              )
            ),
            shape = shape
          )
        } else {
          Modifier
        }
      ),
    contentAlignment = Alignment.Center
  ) {
    if (cover != null) {
      Image(
        bitmap = cover,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
      )
    } else {
      MusicNoteIcon(tint = Color.White.copy(alpha = 0.88f), size = size * 0.46f)
    }
  }
}

// =====================================================================
// ВЕКТОРНЫЕ ИКОНКИ ПЛЕЕРА НА CANVAS (БЕЗ ЗАВИСИМОСТИ ОТ MR.images)
// =====================================================================
@Composable
fun MusicPlayIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val path = Path().apply {
      moveTo(this@Canvas.size.width * 0.24f, this@Canvas.size.height * 0.16f)
      lineTo(this@Canvas.size.width * 0.84f, this@Canvas.size.height * 0.50f)
      lineTo(this@Canvas.size.width * 0.24f, this@Canvas.size.height * 0.84f)
      close()
    }
    drawPath(path, color = tint)
  }
}

@Composable
fun MusicPauseIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val barW = w * 0.22f
    val barH = h * 0.66f
    val top = h * 0.17f
    val r = CornerRadius(barW * 0.35f, barW * 0.35f)
    drawRoundRect(tint, topLeft = Offset(w * 0.22f, top), size = Size(barW, barH), cornerRadius = r)
    drawRoundRect(tint, topLeft = Offset(w * 0.56f, top), size = Size(barW, barH), cornerRadius = r)
  }
}

@Composable
fun MusicSkipNextIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val path = Path().apply {
      moveTo(w * 0.18f, h * 0.20f)
      lineTo(w * 0.66f, h * 0.50f)
      lineTo(w * 0.18f, h * 0.80f)
      close()
    }
    drawPath(path, tint)
    drawRoundRect(
      tint,
      topLeft = Offset(w * 0.72f, h * 0.20f),
      size = Size(w * 0.12f, h * 0.60f),
      cornerRadius = CornerRadius(w * 0.05f, w * 0.05f)
    )
  }
}

@Composable
fun MusicSkipPreviousIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    drawRoundRect(
      tint,
      topLeft = Offset(w * 0.16f, h * 0.20f),
      size = Size(w * 0.12f, h * 0.60f),
      cornerRadius = CornerRadius(w * 0.05f, w * 0.05f)
    )
    val path = Path().apply {
      moveTo(w * 0.82f, h * 0.20f)
      lineTo(w * 0.34f, h * 0.50f)
      lineTo(w * 0.82f, h * 0.80f)
      close()
    }
    drawPath(path, tint)
  }
}

@Composable
fun MusicCloseIcon(tint: Color, size: Dp = 18.dp) {
  Canvas(Modifier.size(size)) {
    val stroke = this.size.width * 0.12f
    val pad = this.size.width * 0.22f
    drawLine(tint, Offset(pad, pad), Offset(this.size.width - pad, this.size.height - pad), strokeWidth = stroke, cap = StrokeCap.Round)
    drawLine(tint, Offset(this.size.width - pad, pad), Offset(pad, this.size.height - pad), strokeWidth = stroke, cap = StrokeCap.Round)
  }
}

@Composable
fun MusicChevronDownIcon(tint: Color, size: Dp = 24.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val path = Path().apply {
      moveTo(w * 0.20f, h * 0.36f)
      lineTo(w * 0.50f, h * 0.66f)
      lineTo(w * 0.80f, h * 0.36f)
    }
    drawPath(path, tint, style = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round))
  }
}

@Composable
fun MusicNoteIcon(tint: Color, size: Dp = 24.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val stroke = w * 0.10f
    drawCircle(tint, radius = w * 0.14f, center = Offset(w * 0.28f, h * 0.74f))
    drawCircle(tint, radius = w * 0.14f, center = Offset(w * 0.70f, h * 0.66f))
    drawLine(tint, Offset(w * 0.39f, h * 0.72f), Offset(w * 0.39f, h * 0.24f), strokeWidth = stroke, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.81f, h * 0.64f), Offset(w * 0.81f, h * 0.16f), strokeWidth = stroke, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.39f, h * 0.24f), Offset(w * 0.81f, h * 0.16f), strokeWidth = stroke * 1.4f, cap = StrokeCap.Round)
  }
}

@Composable
fun MusicShuffleIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val sw = w * 0.10f
    val st = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p1 = Path().apply {
      moveTo(w * 0.15f, h * 0.28f)
      lineTo(w * 0.36f, h * 0.28f)
      lineTo(w * 0.64f, h * 0.72f)
      lineTo(w * 0.84f, h * 0.72f)
    }
    val p2 = Path().apply {
      moveTo(w * 0.15f, h * 0.72f)
      lineTo(w * 0.36f, h * 0.72f)
      lineTo(w * 0.64f, h * 0.28f)
      lineTo(w * 0.84f, h * 0.28f)
    }
    drawPath(p1, tint, style = st)
    drawPath(p2, tint, style = st)
    drawLine(tint, Offset(w * 0.76f, h * 0.19f), Offset(w * 0.86f, h * 0.28f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.76f, h * 0.37f), Offset(w * 0.86f, h * 0.28f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.76f, h * 0.63f), Offset(w * 0.86f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.76f, h * 0.81f), Offset(w * 0.86f, h * 0.72f), strokeWidth = sw, cap = StrokeCap.Round)
  }
}

@Composable
fun MusicRepeatIcon(tint: Color, size: Dp = 22.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val sw = w * 0.10f
    val st = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val topArc = Path().apply {
      moveTo(w * 0.20f, h * 0.44f)
      lineTo(w * 0.20f, h * 0.30f)
      lineTo(w * 0.78f, h * 0.30f)
    }
    val bottomArc = Path().apply {
      moveTo(w * 0.80f, h * 0.56f)
      lineTo(w * 0.80f, h * 0.70f)
      lineTo(w * 0.22f, h * 0.70f)
    }
    drawPath(topArc, tint, style = st)
    drawPath(bottomArc, tint, style = st)
    drawLine(tint, Offset(w * 0.68f, h * 0.20f), Offset(w * 0.80f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.68f, h * 0.40f), Offset(w * 0.80f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.32f, h * 0.60f), Offset(w * 0.20f, h * 0.70f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.32f, h * 0.80f), Offset(w * 0.20f, h * 0.70f), strokeWidth = sw, cap = StrokeCap.Round)
  }
}

@Composable
fun MusicQueueIcon(tint: Color, size: Dp = 18.dp) {
  Canvas(Modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val sw = h * 0.12f
    drawLine(tint, Offset(w * 0.12f, h * 0.26f), Offset(w * 0.88f, h * 0.26f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.12f, h * 0.52f), Offset(w * 0.88f, h * 0.52f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(tint, Offset(w * 0.12f, h * 0.78f), Offset(w * 0.64f, h * 0.78f), strokeWidth = sw, cap = StrokeCap.Round)
  }
}
