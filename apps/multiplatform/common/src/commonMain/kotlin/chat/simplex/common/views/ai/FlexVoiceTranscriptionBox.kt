package chat.simplex.common.views.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.CryptoFile
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import java.util.Locale

@Composable
private fun VoiceWaveAnimation(
  waveColor: Color,
  modifier: Modifier = Modifier,
) {
  val infiniteTransition = rememberInfiniteTransition(label = "flex_voice_wave")
  val h1 by infiniteTransition.animateFloat(
    initialValue = 4f, targetValue = 14f,
    animationSpec = infiniteRepeatable(tween(420, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    label = "h1"
  )
  val h2 by infiniteTransition.animateFloat(
    initialValue = 13f, targetValue = 5f,
    animationSpec = infiniteRepeatable(tween(320, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    label = "h2"
  )
  val h3 by infiniteTransition.animateFloat(
    initialValue = 6f, targetValue = 15f,
    animationSpec = infiniteRepeatable(tween(480, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    label = "h3"
  )
  val h4 by infiniteTransition.animateFloat(
    initialValue = 11f, targetValue = 4f,
    animationSpec = infiniteRepeatable(tween(360, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    label = "h4"
  )

  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    modifier = modifier.height(16.dp)
  ) {
    listOf(h1, h2, h3, h4).forEach { h ->
      Box(
        modifier = Modifier
          .width(2.5.dp)
          .height(h.dp)
          .background(waveColor, RoundedCornerShape(1.5.dp))
      )
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FlexVoiceTranscriptionBox(
  fileSource: CryptoFile?,
  isSent: Boolean = false,
  modifier: Modifier = Modifier,
) {
  if (fileSource == null) return

  LaunchedEffect(Unit) {
    FlexVoiceTranscriptionManager.ensureLoaded()
  }

  val clipboardManager = LocalClipboardManager.current
  val filePath = fileSource.filePath
  val transcript = FlexVoiceTranscriptionManager.transcriptions[filePath]
  val loadingMsg = FlexVoiceTranscriptionManager.loadingStatus[filePath]
  val currentModel = FlexVoiceTranscriptionManager.preferredModelState.value
  val enhancedEnabled = FlexVoiceTranscriptionManager.enhancedEnabledState.value
  val isEnhancedMode = enhancedEnabled || currentModel.isGemmaPlus

  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val accentPlus = Color(0xFF7C4DFF)
  val pillBg = if (isSent) {
    lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.16f else 0.28f)
  } else {
    lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.06f else 0.12f)
  }
  val pillContent = MaterialTheme.colors.onSurface

  val openModelPicker: () -> Unit = {
    RichHaptics.perform(HapticPattern.CLICK)
    ModalManager.fullscreen.showCustomModal { close ->
      FlexVoiceModelPickerModal(
        onDismiss = close,
        onModelReady = { chosenModel ->
          close()
          FlexVoiceTranscriptionManager.startTranscription(fileSource, chosenModel)
        }
      )
    }
  }

  Column(
    modifier = modifier.wrapContentSize(),
    horizontalAlignment = if (isSent) Alignment.End else Alignment.Start
  ) {
    if (transcript == null) {
      if (loadingMsg != null) {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = pillBg,
          elevation = 1.dp,
          modifier = Modifier.padding(top = 4.dp)
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
          ) {
            VoiceWaveAnimation(waveColor = if (isEnhancedMode) accentPlus else primary)
            Spacer(Modifier.width(7.dp))
            Text(
              text = loadingMsg,
              fontSize = 12.sp,
              fontWeight = FontWeight.Medium,
              color = pillContent,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      } else {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = pillBg,
          elevation = 1.dp,
          modifier = Modifier
            .padding(top = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              if (!FlexVoiceTranscriptionManager.isModelAvailable(currentModel)) {
                openModelPicker()
              } else {
                FlexVoiceTranscriptionManager.startTranscription(fileSource, currentModel)
              }
            }
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
          ) {
            Text(
              text = if (isEnhancedMode) "Voice to Text+" else "Voice to Text",
              fontSize = 12.sp,
              fontWeight = FontWeight.SemiBold,
              color = pillContent
            )

            Spacer(Modifier.width(6.dp))
            Box(
              modifier = Modifier
                .width(1.dp)
                .height(10.dp)
                .background(pillContent.copy(alpha = 0.30f))
            )
            Spacer(Modifier.width(6.dp))

            Text(
              text = "${currentModel.badge} ▾",
              fontSize = 10.5.sp,
              fontWeight = FontWeight.Bold,
              color = if (currentModel.isGemmaPlus) accentPlus else primary,
              modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = openModelPicker)
                .padding(horizontal = 2.dp)
            )
          }
        }
      }
    }

    AnimatedVisibility(
      visible = transcript != null,
      enter = fadeIn() + expandVertically()
    ) {
      transcript?.let { res ->
        val cardBg = if (res.isError) {
          MaterialTheme.colors.error.copy(alpha = 0.14f)
        } else {
          pillBg
        }
        val canEnhanceNow = !res.isError &&
          !res.enhanced &&
          loadingMsg == null &&
          FlexVoiceTranscriptionManager.hasAnyEnhancedLlm() &&
          FlexLocalAiRuntime.isSupported

        Surface(
          shape = RoundedCornerShape(14.dp),
          color = cardBg,
          elevation = 1.dp,
          modifier = Modifier
            .padding(top = 6.dp)
            .widthIn(max = 310.dp)
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
              onClick = {
                if (res.isError) {
                  FlexVoiceTranscriptionManager.transcriptions.remove(filePath)
                }
              },
              onLongClick = {
                if (!res.isError) {
                  clipboardManager.setText(AnnotatedString(res.text))
                  RichHaptics.perform(HapticPattern.SUCCESS)
                  showToast("Text copied")
                }
              }
            )
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(percent = 50))
                  .background(
                    if (res.enhanced) accentPlus.copy(alpha = 0.16f)
                    else primary.copy(alpha = 0.12f)
                  )
                  .padding(horizontal = 7.dp, vertical = 2.dp)
              ) {
                Text(
                  text = res.engineLabel,
                  fontSize = 10.sp,
                  fontWeight = FontWeight.SemiBold,
                  color = if (res.enhanced) accentPlus else primary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }

              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                if (canEnhanceNow) {
                  Text(
                    text = "Enhance",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accentPlus,
                    modifier = Modifier
                      .clip(RoundedCornerShape(6.dp))
                      .clickable {
                        RichHaptics.perform(HapticPattern.CLICK)
                        FlexVoiceTranscriptionManager.enhanceExistingTranscript(filePath)
                      }
                      .padding(horizontal = 4.dp, vertical = 1.dp)
                  )
                }
                if (!res.isError) {
                  Text(
                    text = "Copy",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = primary,
                    modifier = Modifier
                      .clip(RoundedCornerShape(6.dp))
                      .clickable {
                        clipboardManager.setText(AnnotatedString(res.text))
                        RichHaptics.perform(HapticPattern.SUCCESS)
                        showToast("Text copied")
                      }
                      .padding(horizontal = 4.dp, vertical = 1.dp)
                  )
                }
                Text(
                  text = "✕",
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.secondary,
                  modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                      FlexVoiceTranscriptionManager.transcriptions.remove(filePath)
                    }
                    .padding(horizontal = 4.dp, vertical = 1.dp)
                )
              }
            }

            if (loadingMsg != null) {
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VoiceWaveAnimation(waveColor = accentPlus)
                Text(loadingMsg, fontSize = 11.5.sp, color = accentPlus)
              }
            }

            SelectionContainer {
              Text(
                text = if (res.isError) "${res.text} (tap to dismiss)" else res.text,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
                color = if (res.isError) MaterialTheme.colors.error else MaterialTheme.colors.onSurface
              )
            }
          }
        }
      }
    }
  }
}

@Composable
fun FlexVoiceModelPickerModal(
  onDismiss: () -> Unit,
  onModelReady: (FlexVoiceModelType) -> Unit,
) {
  BackHandler(onBack = onDismiss)

  val downloadState by FlexVoiceTranscriptionManager.downloadState.collectAsState()
  val enhancedEnabled = FlexVoiceTranscriptionManager.enhancedEnabledState.value
  var selectedModel by remember { mutableStateOf(FlexVoiceTranscriptionManager.preferredModelState.value) }
  var refreshTick by remember { mutableStateOf(0) }
  val primary = MaterialTheme.colors.primary
  val accentPlus = Color(0xFF7C4DFF)

  LaunchedEffect(Unit) {
    FlexVoiceTranscriptionManager.ensureLoaded()
    FlexLocalAiManager.refreshInstalledModels()
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onDismiss
      ),
    contentAlignment = Alignment.Center
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .widthIn(max = 500.dp)
        .padding(horizontal = 16.dp, vertical = 24.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        ),
      shape = RoundedCornerShape(28.dp),
      cornerRadius = 28.dp,
      blurRadius = 10.dp
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "Voice to Text Models",
              fontSize = 18.sp,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.onSurface
            )
            Text(
              text = "Offline speech recognition + Enhanced AI",
              fontSize = 12.sp,
              color = MaterialTheme.colors.secondary
            )
          }
          IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
            Icon(painterResource(MR.images.ic_close), contentDescription = "Close", tint = MaterialTheme.colors.secondary)
          }
        }

        when (val state = downloadState) {
          is FlexVoiceDownloadState.Idle, is FlexVoiceDownloadState.Completed -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              FlexVoiceModelType.entries.forEach { model ->
                val available = remember(state, refreshTick, FlexLocalAiManager.installedModelsState.value) {
                  FlexVoiceTranscriptionManager.isModelAvailable(model)
                }
                val isSelected = selectedModel == model
                val accent = if (model.isGemmaPlus) accentPlus else primary

                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                      if (isSelected) accent.copy(alpha = 0.14f)
                      else MaterialTheme.colors.onSurface.copy(alpha = 0.06f)
                    )
                    .border(
                      width = if (isSelected) 1.dp else 0.dp,
                      color = if (isSelected) accent.copy(alpha = 0.65f) else Color.Transparent,
                      shape = RoundedCornerShape(16.dp)
                    )
                    .clickable {
                      RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                      selectedModel = model
                    }
                    .padding(horizontal = 10.dp, vertical = 10.dp)
                ) {
                  RadioButton(
                    selected = isSelected,
                    onClick = { selectedModel = model },
                    colors = RadioButtonDefaults.colors(selectedColor = accent)
                  )
                  Spacer(Modifier.width(6.dp))
                  Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                      Text(
                        text = model.displayName,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colors.onSurface
                      )
                      if (model.isGemmaPlus) {
                        Box(
                          modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(accentPlus.copy(alpha = 0.18f))
                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                        ) {
                          Text(
                            text = "ENHANCED",
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = accentPlus
                          )
                        }
                      }
                    }
                    Text(
                      text = if (available) "Downloaded • ${model.description}" else "Not downloaded (${model.sizeLabel}) • ${model.description}",
                      fontSize = 11.5.sp,
                      color = if (available) accent else MaterialTheme.colors.secondary
                    )
                  }
                  if (available) {
                    IconButton(
                      onClick = {
                        FlexVoiceTranscriptionManager.deleteModel(model)
                        refreshTick++
                      },
                      modifier = Modifier.size(34.dp)
                    ) {
                      Icon(
                        painterResource(MR.images.ic_delete),
                        contentDescription = "Delete",
                        tint = MaterialTheme.colors.error,
                        modifier = Modifier.size(18.dp)
                      )
                    }
                  }
                }
              }
            }

            // Переключатель Voice to Text Enhanced (постобработка Whisper через Gemma 4 E2B Plus)
            val gemmaAvailable = remember(state, refreshTick, FlexLocalAiManager.installedModelsState.value) {
              FlexVoiceTranscriptionManager.isModelAvailable(FlexVoiceModelType.GEMMA4_E2B_PLUS)
            }
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(accentPlus.copy(alpha = 0.08f))
                .clickable {
                  val next = !enhancedEnabled
                  FlexVoiceTranscriptionManager.setEnhancedEnabled(next)
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Voice to Text Enhanced",
                  fontSize = 13.5.sp,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colors.onSurface
                )
                Text(
                  text = if (gemmaAvailable) {
                    "Fix punctuation, grammar & context with Gemma 4 E2B (Plus)"
                  } else {
                    "Download Gemma 4 E2B (Plus) to enable AI enhancement"
                  },
                  fontSize = 11.5.sp,
                  color = MaterialTheme.colors.secondary
                )
              }
              LiquidSwitch(
                checked = enhancedEnabled || selectedModel.isGemmaPlus,
                onCheckedChange = { FlexVoiceTranscriptionManager.setEnhancedEnabled(it) }
              )
            }

            val isSelectedAvailable = remember(selectedModel, state, refreshTick, FlexLocalAiManager.installedModelsState.value) {
              FlexVoiceTranscriptionManager.isModelAvailable(selectedModel)
            }
            val selectedAccent = if (selectedModel.isGemmaPlus) accentPlus else primary

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.End,
              verticalAlignment = Alignment.CenterVertically
            ) {
              TextButton(onClick = onDismiss) {
                Text("Cancel", color = MaterialTheme.colors.secondary)
              }
              Spacer(Modifier.width(8.dp))
              Button(
                onClick = {
                  if (isSelectedAvailable) {
                    FlexVoiceTranscriptionManager.setPreferredModel(selectedModel)
                    onModelReady(selectedModel)
                  } else {
                    FlexVoiceTranscriptionManager.startDownload(selectedModel) { readyModel ->
                      onModelReady(readyModel)
                    }
                  }
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                  backgroundColor = selectedAccent,
                  contentColor = Color.White
                )
              ) {
                Text(if (isSelectedAvailable) "Use Model" else "Download (${selectedModel.sizeLabel})")
              }
            }
          }

          is FlexVoiceDownloadState.Progress -> {
            val accent = if (state.model.isGemmaPlus) accentPlus else primary
            Text(
              text = "Downloading ${state.model.displayName}: ${state.currentFile}",
              fontSize = 13.5.sp,
              fontWeight = FontWeight.Medium,
              color = MaterialTheme.colors.onSurface
            )
            if (state.totalMb > 0f) {
              LinearProgressIndicator(
                progress = state.percent / 100f,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                color = accent
              )
              Text(
                text = String.format(Locale.US, "%d%% • %.1f / %.1f MB", state.percent, state.downloadedMb, state.totalMb),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent
              )
            } else {
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = accent)
            }
            if (state.note.isNotBlank()) {
              Text(state.note, fontSize = 12.sp, color = MaterialTheme.colors.secondary)
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.End
            ) {
              TextButton(onClick = { FlexVoiceTranscriptionManager.cancelDownload() }) {
                Text("Cancel Download", color = MaterialTheme.colors.error)
              }
              Spacer(Modifier.width(8.dp))
              TextButton(onClick = onDismiss) {
                Text("Hide", color = primary)
              }
            }
          }

          is FlexVoiceDownloadState.Error -> {
            Text(
              text = "Download error: ${state.message}",
              fontSize = 13.sp,
              color = MaterialTheme.colors.error
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.End
            ) {
              TextButton(onClick = {
                FlexVoiceTranscriptionManager.deleteModel(selectedModel)
                refreshTick++
              }) {
                Text("Reset Files", color = primary)
              }
              Spacer(Modifier.width(8.dp))
              Button(
                onClick = {
                  FlexVoiceTranscriptionManager.startDownload(selectedModel) { readyModel ->
                    onModelReady(readyModel)
                  }
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                  backgroundColor = MaterialTheme.colors.error,
                  contentColor = Color.White
                )
              ) {
                Text("Retry")
              }
            }
          }
        }
      }
    }
  }
}
