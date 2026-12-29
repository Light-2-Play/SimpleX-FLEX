package chat.simplex.common.views.airmail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.p2p.mail.AirMailCloudStoragePreset
import chat.simplex.p2p.mail.AirMailFileTransportMode
import chat.simplex.p2p.mail.AirMailFileTransportServerConfig
import chat.simplex.p2p.mail.AirMailManager

@Composable
fun AirMailFileTransportServerSection(
  sessionId: String,
  currentConfig: AirMailFileTransportServerConfig,
  onToast: (String) -> Unit
) {
  var selectedMode by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.mode) }
  var selectedPreset by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.preset) }
  var webdavUrl by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.effectiveBaseUrl()) }
  var username by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.username) }
  var appPassword by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.appPassword) }
  var remoteDir by remember(sessionId, currentConfig) {
    mutableStateOf(currentConfig.remoteDir.ifBlank { "/simplex_flex_files" })
  }
  var autoDelete by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.autoDeleteOnReceive) }
  var syncWithPeer by remember(sessionId, currentConfig) { mutableStateOf(currentConfig.syncConfigWithPeer) }

  var modeMenuOpen by remember { mutableStateOf(false) }
  var presetMenuOpen by remember { mutableStateOf(false) }
  var isVerifying by remember { mutableStateOf(false) }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Text(
      text = "File Transport Server",
      style = MaterialTheme.typography.subtitle1,
      fontWeight = FontWeight.SemiBold
    )
    Text(
      text = "All files are strictly encrypted with FLEX Q1 (2-Tier PQE + Double Ratchet) before upload and deleted immediately after the peer receives them.",
      style = MaterialTheme.typography.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.72f)
    )

    // Mode picker: IMAP Drafts (Default) vs Cloud Storage
    Box(modifier = Modifier.fillMaxWidth()) {
      OutlinedButton(
        onClick = { modeMenuOpen = true },
        enabled = !isVerifying,
        modifier = Modifier.fillMaxWidth()
      ) {
        Text("Mode: ${selectedMode.displayName}")
      }
      DropdownMenu(
        expanded = modeMenuOpen,
        onDismissRequest = { modeMenuOpen = false }
      ) {
        AirMailFileTransportMode.entries.forEach { mode ->
          DropdownMenuItem(onClick = {
            modeMenuOpen = false
            selectedMode = mode
            if (mode == AirMailFileTransportMode.IMAP_CHUNKS) {
              AirMailManager.setFileTransportServer(
                sessionId = sessionId,
                config = currentConfig.copy(mode = AirMailFileTransportMode.IMAP_CHUNKS),
                verifyBeforeSave = false
              ) {
                onToast("File transport switched to IMAP Drafts Chunks")
              }
            }
          }) {
            Text(mode.displayName)
          }
        }
      }
    }

    if (selectedMode == AirMailFileTransportMode.CLOUD_STORAGE) {
      // Cloud Storage preset picker
      Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
          onClick = { presetMenuOpen = true },
          enabled = !isVerifying,
          modifier = Modifier.fillMaxWidth()
        ) {
          Text("Cloud Storage: ${selectedPreset.displayName}")
        }
        DropdownMenu(
          expanded = presetMenuOpen,
          onDismissRequest = { presetMenuOpen = false }
        ) {
          AirMailCloudStoragePreset.entries.forEach { preset ->
            DropdownMenuItem(onClick = {
              presetMenuOpen = false
              selectedPreset = preset
              if (preset.defaultWebdavUrl.isNotEmpty()) {
                webdavUrl = preset.defaultWebdavUrl
              }
            }) {
              Text(preset.displayName)
            }
          }
        }
      }

      if (selectedPreset == AirMailCloudStoragePreset.NEXTCLOUD ||
        selectedPreset == AirMailCloudStoragePreset.CUSTOM_WEBDAV
      ) {
        OutlinedTextField(
          value = webdavUrl,
          onValueChange = { webdavUrl = it },
          label = { Text("WebDAV URL (https://.../remote.php/dav/files/user)") },
          singleLine = true,
          enabled = !isVerifying,
          modifier = Modifier.fillMaxWidth()
        )
      }

      OutlinedTextField(
        value = username,
        onValueChange = { username = it },
        label = { Text("Cloud Storage Username / Email") },
        singleLine = true,
        enabled = !isVerifying,
        modifier = Modifier.fillMaxWidth()
      )

      OutlinedTextField(
        value = appPassword,
        onValueChange = { appPassword = it },
        label = { Text("App Password") },
        singleLine = true,
        enabled = !isVerifying,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth()
      )

      OutlinedTextField(
        value = remoteDir,
        onValueChange = { remoteDir = it },
        label = { Text("Drop Folder Path") },
        singleLine = true,
        enabled = !isVerifying,
        modifier = Modifier.fillMaxWidth()
      )

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clickable(enabled = !isVerifying) { autoDelete = !autoDelete }
          .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text("Auto-delete from cloud on receive", fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(checked = autoDelete, onCheckedChange = { autoDelete = it }, enabled = !isVerifying)
      }

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clickable(enabled = !isVerifying) { syncWithPeer = !syncWithPeer }
          .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text("Sync server config to peer (FLEX Q1)", fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(checked = syncWithPeer, onCheckedChange = { syncWithPeer = it }, enabled = !isVerifying)
      }

      Button(
        onClick = {
          if (isVerifying) return@Button
          isVerifying = true
          val cfg = AirMailFileTransportServerConfig(
            mode = AirMailFileTransportMode.CLOUD_STORAGE,
            preset = selectedPreset,
            webdavUrl = webdavUrl.trim(),
            username = username.trim(),
            appPassword = appPassword.trim(),
            remoteDir = remoteDir.trim().ifEmpty { "/simplex_flex_files" },
            autoDeleteOnReceive = autoDelete,
            syncConfigWithPeer = syncWithPeer
          )
          AirMailManager.setFileTransportServer(sessionId, cfg, verifyBeforeSave = true) { res ->
            isVerifying = false
            res.onSuccess {
              onToast("Cloud Storage active (FLEX Q1 + Auto-Delete)")
            }.onFailure { err ->
              onToast("Cloud Storage error: ${err.message ?: "check credentials"}")
            }
          }
        },
        enabled = !isVerifying,
        modifier = Modifier.fillMaxWidth()
      ) {
        Text(if (isVerifying) "Verifying Cloud Storage..." else "Verify & Save File Transport Server")
      }
    }
  }
}
