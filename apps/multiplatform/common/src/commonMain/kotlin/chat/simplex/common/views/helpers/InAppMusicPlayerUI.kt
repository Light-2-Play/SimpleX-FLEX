package chat.simplex.common.views.helpers

import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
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
import kotlin.math.roundToInt

/**
 * Глобальный оверлей музыкального плеера:
 * - плавающий стеклянный Mini-Player (перетаскивается вертикально);
 * - полноэкранный плеер с обложкой, перемоткой, скоростью, шаффлом, повтором и очередью.
 */
@Composable
fun BoxScope.InAppMusicPlayerOverlay() {
  val state by InAppMusicPlayer.state.collectAsState()
  val track = state.currentTrack

  var dragOffsetY by remember { mutableFloatStateOf(0f) }

  AnimatedVisibility(
    visible = track != null && !state.isExpanded,
    enter = fadeIn() + slideInVertically { -it / 2 },
    exit = fadeOut() + slideOutVertically { -it / 2 },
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
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val progress = if (state.durationMs > 0L) {
    (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
  } else 0f

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .pointerInput(Unit) {
        detectVerticalDragGestures { _, dragAmount -> onDragY(dragAmount) }
      }
      .clickable {
        RichHaptics.perform(HapticPattern.CLICK)
        InAppMusicPlayer.openExpanded()
      },
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp
  ) {
    Column(Modifier.fillMaxWidth()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        MusicCoverArt(
          cover = track.coverArt,
          size = 40.dp,
          cornerRadius = 12.dp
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
            color = onSurface.copy(alpha = 0.65f),
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }

        if (state.isLoading) {
          CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.dp,
            color = primary
          )
        } else {
          IconButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              InAppMusicPlayer.togglePlayPause()
            },
            modifier = Modifier.size(36.dp)
          ) {
            if (state.isPlaying) {
              MusicPauseIcon(tint = primary, size = 20.dp)
            } else {
              MusicPlayIcon(tint = primary, size = 20.dp)
            }
          }
        }

        if (state.queue.size > 1) {
          IconButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              InAppMusicPlayer.next()
            },
            modifier = Modifier.size(34.dp)
          ) {
            MusicSkipNextIcon(tint = onSurface.copy(alpha = 0.85f), size = 18.dp)
          }
        }

        IconButton(
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.close()
          },
          modifier = Modifier.size(32.dp)
        ) {
          MusicCloseIcon(tint = onSurface.copy(alpha = 0.65f), size = 16.dp)
        }
      }

      // Тонкий прогресс-бар внизу капсулы
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp)
          .height(2.5.dp)
          .clip(CircleShape)
          .background(onSurface.copy(alpha = 0.12f))
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth(progress)
            .fillMaxHeight()
            .background(primary)
        )
      }
      Spacer(Modifier.height(4.dp))
    }
  }
}

@Composable
private fun FullScreenMusicPlayerDialog(
  state: MusicPlayerState,
  track: MusicTrack,
  onDismiss: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  var showQueue by remember { mutableStateOf(false) }
  var isDraggingSlider by remember { mutableStateOf(false) }
  var sliderPosition by remember { mutableFloatStateOf(0f) }

  val pickLocalAudio = rememberPickLocalAudioLauncher { uris ->
    InAppMusicPlayer.addAndPlayLocalUris(uris)
  }

  val displayPosMs = if (isDraggingSlider) {
    (sliderPosition * state.durationMs).toLong()
  } else {
    state.positionMs
  }
  val normalizedProgress = if (state.durationMs > 0L) {
    (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
  } else 0f

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false)
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(
          Brush.verticalGradient(
            colors = listOf(
              lerp(Color(0xFF0E131A), primary, 0.22f),
              Color(0xFF0A0D12),
              Color(0xFF080A0E)
            )
          )
        )
    ) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding()
          .padding(horizontal = 22.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        // Верхняя панель
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          IconButton(onClick = onDismiss) {
            MusicChevronDownIcon(tint = Color.White, size = 24.dp)
          }

          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
              text = "NOW PLAYING",
              color = Color.White.copy(alpha = 0.55f),
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold,
              letterSpacing = 1.2.sp
            )
            Text(
              text = "${state.currentIndex + 1} / ${state.queue.size}",
              color = Color.White.copy(alpha = 0.85f),
              fontSize = 12.sp,
              fontFamily = FontFamily.Monospace
            )
          }

          Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            // Кнопка добавления локальных треков с устройства
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .clickable {
                  RichHaptics.perform(HapticPattern.CLICK)
                  pickLocalAudio()
                }
                .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
              Text(
                text = "+ Local",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
              )
            }
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                InAppMusicPlayer.close()
              }
            ) {
              MusicCloseIcon(tint = Color.White.copy(alpha = 0.75f), size = 20.dp)
            }
          }
        }

        Spacer(Modifier.height(14.dp))

        if (showQueue) {
          // Список очереди воспроизведения
          Text(
            text = "Up Next (${state.queue.size})",
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
          )
          LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            itemsIndexed(state.queue, key = { idx, t -> "${t.id}_$idx" }) { idx, item ->
              val isCurrent = idx == state.currentIndex
              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .clip(RoundedCornerShape(16.dp))
                  .background(
                    if (isCurrent) primary.copy(alpha = 0.22f)
                    else Color.White.copy(alpha = 0.06f)
                  )
                  .clickable {
                    RichHaptics.perform(HapticPattern.CLICK)
                    InAppMusicPlayer.playIndex(idx)
                  }
                  .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
              ) {
                MusicCoverArt(cover = item.coverArt, size = 44.dp, cornerRadius = 12.dp)
                Column(Modifier.weight(1f)) {
                  Text(
                    text = item.title,
                    color = if (isCurrent) primary else Color.White,
                    fontSize = 14.sp,
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                  Text(
                    text = item.artist,
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
                if (item.durationMs > 0L) {
                  Text(
                    text = formatMusicTime(item.durationMs),
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                  )
                }
              }
            }
          }
        } else {
          // Крупная обложка по центру
          Box(
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth(),
            contentAlignment = Alignment.Center
          ) {
            MusicCoverArt(
              cover = track.coverArt,
              size = 276.dp,
              cornerRadius = 32.dp
            )
          }
        }

        Spacer(Modifier.height(16.dp))

        // Название + Исполнитель
        Text(
          text = track.title,
          color = Color.White,
          fontSize = 21.sp,
          fontWeight = FontWeight.Bold,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))
        Text(
          text = track.artist,
          color = Color.White.copy(alpha = 0.65f),
          fontSize = 14.sp,
          textAlign = TextAlign.Center,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(14.dp))

        // Ползунок перемотки
        Slider(
          value = if (isDraggingSlider) sliderPosition else normalizedProgress,
          onValueChange = { v ->
            isDraggingSlider = true
            sliderPosition = v
          },
          onValueChangeFinished = {
            InAppMusicPlayer.seekTo((sliderPosition * state.durationMs).toLong())
            isDraggingSlider = false
          },
          colors = SliderDefaults.colors(
            thumbColor = Color.White,
            activeTrackColor = primary,
            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
          ),
          modifier = Modifier.fillMaxWidth()
        )

        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(
            text = formatMusicTime(displayPosMs),
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
          )
          Text(
            text = formatMusicTime(state.durationMs),
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
          )
        }

        Spacer(Modifier.height(12.dp))

        // Основные кнопки управления
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceEvenly,
          verticalAlignment = Alignment.CenterVertically
        ) {
          IconButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.toggleShuffle()
          }) {
            MusicShuffleIcon(
              tint = if (state.shuffleEnabled) primary else Color.White.copy(alpha = 0.55f),
              size = 22.dp
            )
          }

          IconButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.previous()
          }) {
            MusicSkipPreviousIcon(tint = Color.White, size = 28.dp)
          }

          Box(
            modifier = Modifier
              .size(68.dp)
              .clip(CircleShape)
              .background(primary)
              .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
              ) {
                RichHaptics.perform(HapticPattern.CLICK)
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

          IconButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.next()
          }) {
            MusicSkipNextIcon(tint = Color.White, size = 28.dp)
          }

          IconButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            InAppMusicPlayer.cycleRepeatMode()
          }) {
            Box(contentAlignment = Alignment.Center) {
              MusicRepeatIcon(
                tint = if (state.repeatMode != MusicRepeatMode.OFF) primary else Color.White.copy(alpha = 0.55f),
                size = 22.dp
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

        Spacer(Modifier.height(14.dp))

        // Нижняя строка: скорость и очередь
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(14.dp))
              .background(Color.White.copy(alpha = 0.12f))
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                InAppMusicPlayer.cycleSpeed()
              }
              .padding(horizontal = 14.dp, vertical = 7.dp)
          ) {
            val speedLabel = if (state.speed % 1f == 0f) "${state.speed.toInt()}x" else "${state.speed}x"
            Text(
              text = speedLabel,
              color = Color.White,
              fontSize = 13.sp,
              fontWeight = FontWeight.SemiBold,
              fontFamily = FontFamily.Monospace
            )
          }

          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(14.dp))
              .background(if (showQueue) primary.copy(alpha = 0.3f) else Color.White.copy(alpha = 0.12f))
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                showQueue = !showQueue
              }
              .padding(horizontal = 14.dp, vertical = 7.dp)
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              MusicQueueIcon(tint = Color.White, size = 16.dp)
              Text(
                text = if (showQueue) "Cover" else "Queue",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
              )
            }
          }
        }
      }
    }
  }
}

@Composable
fun MusicCoverArt(
  cover: ImageBitmap?,
  size: Dp,
  cornerRadius: Dp,
  modifier: Modifier = Modifier
) {
  val primary = MaterialTheme.colors.primary
  Box(
    modifier = modifier
      .size(size)
      .clip(RoundedCornerShape(cornerRadius))
      .background(
        Brush.linearGradient(
          colors = listOf(
            lerp(Color(0xFF1E2633), primary, 0.45f),
            lerp(Color(0xFF10151D), primary, 0.18f)
          )
        )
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
      MusicNoteIcon(tint = Color.White.copy(alpha = 0.85f), size = size * 0.46f)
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
    // Две головки нот
    drawCircle(tint, radius = w * 0.14f, center = Offset(w * 0.28f, h * 0.74f))
    drawCircle(tint, radius = w * 0.14f, center = Offset(w * 0.70f, h * 0.66f))
    // Штили и перекладина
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
    // Стрелочки справа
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
