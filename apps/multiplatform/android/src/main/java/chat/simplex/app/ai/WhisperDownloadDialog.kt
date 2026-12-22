package chat.simplex.app.ai

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.simplex.app.rememberDirectMonetColors
import java.util.Locale

@Composable
fun WhisperDownloadDialog(
    downloader: WhisperDownloader,
    initialModelType: WhisperModelType = WhisperModelType.TINY,
    onDismiss: () -> Unit,
    onModelReady: (WhisperModelType) -> Unit
) {
    val monet = rememberDirectMonetColors()
    val context = LocalContext.current
    val downloadState by downloader.downloadState.collectAsState()
    var selectedType by remember { mutableStateOf(initialModelType) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = monet.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .padding(vertical = 16.dp)
                .border(1.dp, monet.outline.copy(alpha = 0.15f), RoundedCornerShape(28.dp))
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Speech Recognition Model",
                    style = MaterialTheme.typography.headlineSmall,
                    color = monet.onSurface
                )

                Spacer(modifier = Modifier.height(14.dp))

                when (val state = downloadState) {
                    is DownloadState.Idle, is DownloadState.Completed -> {
                        Text(
                            text = "Choose an AI model for offline speech-to-text:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = monet.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(18.dp))

                        val tinyAvailable = remember(state, refreshTrigger) {
                            WhisperModelType.TINY.isAvailable(context)
                        }
                        val baseAvailable = remember(state, refreshTrigger) {
                            WhisperModelType.BASE.isAvailable(context)
                        }

                        // Модель Tiny
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedType = WhisperModelType.TINY }
                                .padding(vertical = 6.dp)
                        ) {
                            RadioButton(
                                selected = selectedType == WhisperModelType.TINY,
                                onClick = { selectedType = WhisperModelType.TINY },
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = monet.primary,
                                    unselectedColor = monet.outline
                                )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Tiny (~105 MB)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = monet.onSurface
                                )
                                Text(
                                    text = if (tinyAvailable) "Downloaded • Fast & lightweight" else "Not downloaded • ~105 MB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (tinyAvailable) monet.primary else monet.onSurfaceVariant
                                )
                            }
                            if (tinyAvailable) {
                                TextButton(
                                    onClick = {
                                        downloader.deleteModel(WhisperModelType.TINY)
                                        refreshTrigger++
                                    },
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Text("Delete")
                                }
                            }
                        }

                        // Модель Base
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedType = WhisperModelType.BASE }
                                .padding(vertical = 6.dp)
                        ) {
                            RadioButton(
                                selected = selectedType == WhisperModelType.BASE,
                                onClick = { selectedType = WhisperModelType.BASE },
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = monet.primary,
                                    unselectedColor = monet.outline
                                )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Base (~205 MB)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = monet.onSurface
                                )
                                Text(
                                    text = if (baseAvailable) "Downloaded • Higher accuracy" else "Not downloaded • ~205 MB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (baseAvailable) monet.primary else monet.onSurfaceVariant
                                )
                            }
                            if (baseAvailable) {
                                TextButton(
                                    onClick = {
                                        downloader.deleteModel(WhisperModelType.BASE)
                                        refreshTrigger++
                                    },
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Text("Delete")
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(24.dp))

                        val isSelectedModelAvailable =
                            if (selectedType == WhisperModelType.TINY) tinyAvailable else baseAvailable

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = onDismiss,
                                colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                            ) {
                                Text("Cancel")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    if (isSelectedModelAvailable) {
                                        VoiceTranscriptionManager.setPreferredModel(context, selectedType)
                                        onModelReady(selectedType)
                                        onDismiss()
                                    } else {
                                        downloader.startDownload(selectedType)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = monet.primary,
                                    contentColor = monet.onPrimary
                                )
                            ) {
                                Text(if (isSelectedModelAvailable) "Use Model" else "Download")
                            }
                        }
                    }

                    is DownloadState.Progress -> {
                        Text(
                            text = "Downloading ${selectedType.id.replaceFirstChar { it.uppercase() }}: ${state.currentFile}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = monet.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        LinearProgressIndicator(
                            progress = { state.percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = monet.primary,
                            trackColor = monet.outline.copy(alpha = 0.2f)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        val sizeText = if (state.totalMb > 0f) {
                            String.format(Locale.US, "%d%% • %.1f / %.1f MB", state.percent, state.downloadedMb, state.totalMb)
                        } else {
                            String.format(Locale.US, "%d%% • %.1f MB", state.percent, state.downloadedMb)
                        }
                        Text(
                            text = sizeText,
                            style = MaterialTheme.typography.labelLarge,
                            color = monet.primary
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = { downloader.cancelDownload() },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Text("Cancel Download")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            TextButton(
                                onClick = onDismiss,
                                colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                            ) {
                                Text("Hide")
                            }
                        }
                    }

                    is DownloadState.Error -> {
                        Text(
                            text = "Download error: ${state.message}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = {
                                    downloader.deleteModel(selectedType)
                                    refreshTrigger++
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                            ) {
                                Text("Reset Files")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { downloader.startDownload(selectedType) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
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
