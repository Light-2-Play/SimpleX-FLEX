package chat.simplex.common.views.chat

import androidx.compose.animation.core.*
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.CryptoFile
import chat.simplex.common.model.durationText
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun ComposeVoiceView(
  filePath: String,
  recordedDurationMs: Int,
  finishedRecording: Boolean,
  cancelEnabled: Boolean,
  cancelVoice: () -> Unit
) {
  val progress = rememberSaveable { mutableStateOf(0) }
  val duration = rememberSaveable(recordedDurationMs) { mutableStateOf(recordedDurationMs) }
  val audioPlaying = rememberSaveable { mutableStateOf(false) }
  val primary = MaterialTheme.colors.primary

  // Фон прозрачный — под ним работает LiquidGlassSurface из ComposeView
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .background(Color.Transparent)
      .padding(top = 10.dp, bottom = 4.dp)
  ) {
    if (finishedRecording) {
      FinishedRecordingSlider(
        progress = progress,
        duration = duration,
        isPlaying = audioPlaying.value,
        filePath = filePath
      )
    } else {
      RecordingInProgressSlider(recordedDurationMs)
    }

    Row(
      Modifier
        .height(48.dp)
        .fillMaxWidth()
        .padding(horizontal = 4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      if (finishedRecording) {
        IconButton(
          onClick = {
            if (!audioPlaying.value) {
              AudioPlayer.play(CryptoFile.plain(filePath), audioPlaying, progress, duration, resetOnEnd = false, smallView = false)
            } else {
              AudioPlayer.pause(audioPlaying, progress)
            }
          }
        ) {
          Icon(
            if (audioPlaying.value) painterResource(MR.images.ic_pause_filled) else painterResource(MR.images.ic_play_arrow_filled),
            stringResource(MR.strings.icon_descr_file),
            Modifier
              .padding(start = 4.dp, end = 2.dp)
              .size(30.dp),
            tint = primary
          )
        }
      } else {
        // Пульсирующий индикатор активной записи
        val pulse = rememberInfiniteTransition(label = "RecDotPulse").animateFloat(
          initialValue = 0.35f,
          targetValue = 1f,
          animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
          ),
          label = "RecDotAlpha"
        )
        Box(
          modifier = Modifier
            .padding(start = 16.dp, end = 10.dp)
            .size(10.dp)
            .alpha(pulse.value)
            .clip(CircleShape)
            .background(Color(0xFFFF453A))
        )
      }

      val numberInText = remember(recordedDurationMs, progress.value) {
        derivedStateOf {
          when {
            finishedRecording && progress.value == 0 && !audioPlaying.value -> duration.value / 1000
            finishedRecording -> progress.value / 1000
            else -> recordedDurationMs / 1000
          }
        }
      }
      Text(
        durationText(numberInText.value),
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      Spacer(Modifier.weight(1f))
      if (cancelEnabled) {
        IconButton(
          onClick = {
            AudioPlayer.stop(filePath)
            cancelVoice()
          },
          modifier = Modifier.padding(end = 4.dp)
        ) {
          Icon(
            painterResource(MR.images.ic_close),
            contentDescription = stringResource(MR.strings.icon_descr_cancel_file_preview),
            tint = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            modifier = Modifier.size(20.dp)
          )
        }
      }
    }
  }
}

@Composable
fun FinishedRecordingSlider(
  progress: MutableState<Int>,
  duration: MutableState<Int>,
  isPlaying: Boolean,
  filePath: String
) {
  val primary = MaterialTheme.colors.primary
  val totalMs = duration.value.coerceAtLeast(1).toFloat()
  val fraction = (progress.value.toFloat() / totalMs).coerceIn(0f, 1f)

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 14.dp)
      .height(28.dp),
    contentAlignment = Alignment.Center
  ) {
    // M3 Expressive волна оживает во время прослушивания и плавно выпрямляется на паузе
    ExpressiveWavyRecordingBar(
      isActive = isPlaying,
      progress = fraction,
      color = primary,
      trackColor = primary.copy(alpha = 0.22f),
      wavelength = 22.dp,
      amplitude = 3.2.dp,
      strokeWidth = 3.2.dp
    )
    // Невидимый трек поверх волны для привычной перемотки пальцем
    Slider(
      value = progress.value.toFloat(),
      onValueChange = { AudioPlayer.seekTo(it.toInt(), progress, filePath) },
      modifier = Modifier.fillMaxWidth(),
      colors = SliderDefaults.colors(
        activeTrackColor = Color.Transparent,
        inactiveTrackColor = Color.Transparent,
        thumbColor = primary
      ),
      valueRange = 0f..totalMs
    )
  }
}

@Composable
fun RecordingInProgressSlider(recordedDurationMs: Int) {
  val thumbPosition = remember { Animatable(0f) }
  val recDuration = rememberUpdatedState(recordedDurationMs)
  LaunchedEffect(Unit) {
    snapshotFlow { recDuration.value }
      .distinctUntilChanged()
      .collect {
        thumbPosition.animateTo(it.toFloat(), audioProgressBarAnimationSpec())
      }
  }
  val primary = MaterialTheme.colors.primary
  val fraction = (thumbPosition.value / MAX_VOICE_MILLIS_FOR_SENDING.toFloat()).coerceIn(0.08f, 1f)

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 14.dp, vertical = 4.dp),
    contentAlignment = Alignment.Center
  ) {
    ExpressiveWavyRecordingBar(
      isActive = true,
      progress = fraction,
      color = primary,
      trackColor = primary.copy(alpha = 0.20f),
      wavelength = 24.dp,
      amplitude = 3.8.dp,
      strokeWidth = 3.4.dp
    )
  }
}

@Preview
@Composable
fun PreviewComposeAudioView() {
  SimpleXTheme {
    ComposeFileView(
      "test.txt",
      cancelFile = {},
      cancelEnabled = true
    )
  }
}
