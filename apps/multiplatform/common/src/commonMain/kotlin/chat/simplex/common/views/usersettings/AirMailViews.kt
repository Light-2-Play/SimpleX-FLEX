package chat.simplex.common.views.usersettings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.views.helpers.*
import chat.simplex.p2p.mail.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TTL_OPTIONS = listOf(
  0 to "Off",
  60 to "1 min",
  3600 to "1 hour",
  86_400 to "24 hours",
  604_800 to "7 days"
)

fun openAirMailHub() {
  AirMailBridge.ensureBridgeStarted()
  ModalManager.start.showCustomModal { close ->
    AirMailHubView(close = close)
  }
}

@Composable
fun AirMailCapsuleBadge(compact: Boolean = false) {
  Box(
    modifier = Modifier
      .clip(RoundedCornerShape(percent = 50))
      .background(MaterialTheme.colors.primary.copy(alpha = 0.16f))
      .border(0.7.dp, MaterialTheme.colors.primary.copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
      .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 1.dp else 2.dp)
  ) {
    Text(
      text = "MAIL",
      fontSize = if (compact) 9.5.sp else 10.5.sp,
      fontWeight = FontWeight.Bold,
      color = MaterialTheme.colors.primary
    )
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AirMailChatListRow(
  chat: AirMailChatSummary,
  onClick: () -> Unit,
  onLongClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val timeLabel = remember(chat.lastTimestampMs) { formatAirMailShortTime(chat.lastTimestampMs) }
  Row(
    modifier = modifier
      .fillMaxWidth()
      .combinedClickable(onClick = onClick, onLongClick = onLongClick)
      .onRightClick(onLongClick)
      .padding(horizontal = 14.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(modifier = Modifier.size(48.dp)) {
      ProfileImage(
        size = 48.dp,
        image = chat.peerAvatar,
        color = MaterialTheme.colors.primary.copy(alpha = 0.16f)
      )
      Box(
        modifier = Modifier
          .align(Alignment.BottomEnd)
          .size(18.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colors.primary)
          .border(1.5.dp, MaterialTheme.colors.surface, CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painter = painterResource(MR.images.ic_mail),
          contentDescription = "AirMessage Mail",
          tint = Color.White,
          modifier = Modifier.size(10.dp)
        )
      }
    }

    Spacer(Modifier.width(12.dp))

    Column(modifier = Modifier.weight(1f)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Row(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
          if (chat.isVerified) {
            Icon(
              painter = painterResource(MR.images.ic_verified_user),
              contentDescription = "Verified",
              tint = MaterialTheme.colors.primary,
              modifier = Modifier.size(15.dp)
            )
          }
          Text(
            text = chat.effectiveName,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
          AirMailCapsuleBadge(compact = true)
        }
        if (timeLabel.isNotEmpty()) {
          Text(
            text = timeLabel,
            fontSize = 12.sp,
            color = MaterialTheme.colors.secondary
          )
        }
      }

      Spacer(Modifier.height(3.dp))

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text(
          text = chat.lastMessage.ifBlank { "${chat.peerEmail} • ${chat.peerPq1Algo} + ${chat.peerPq2Algo}" },
          fontSize = 13.5.sp,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        if (chat.unreadCount > 0) {
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(if (chat.isMuted) MaterialTheme.colors.secondary else MaterialTheme.colors.primary)
              .padding(horizontal = 7.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = chat.unreadCount.toString(),
              color = Color.White,
              fontSize = 11.5.sp,
              fontWeight = FontWeight.Bold
            )
          }
        }
      }
    }
  }
}

@Composable
fun AirMailHubView(close: () -> Unit) {
  LaunchedEffect(Unit) { AirMailBridge.ensureBridgeStarted() }

  val configured by AirMailManager.configuredFlow.collectAsState()
  val chats by AirMailManager.chatsFlow.collectAsState()
  val syncStatus by AirMailManager.syncStatusFlow.collectAsState()
  var showAccountSetup by remember { mutableStateOf(!configured) }

  BackHandler {
    if (showAccountSetup && configured) showAccountSetup = false else close()
  }

  Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colors.background) {
    if (showAccountSetup || !configured) {
      AirMailAccountSetupScreen(
        canCancel = configured,
        onSaved = { showAccountSetup = false },
        onBack = { if (configured) showAccountSetup = false else close() }
      )
    } else {
      AirMailInviteAndListScreen(
        chats = chats,
        syncStatus = syncStatus,
        onOpenChat = { sid ->
          close()
          AirMailBridge.openNativeChat(sid)
        },
        onOpenSetup = { showAccountSetup = true },
        onBack = close
      )
    }
  }
}

@Composable
private fun AirMailAccountSetupScreen(
  canCancel: Boolean,
  onSaved: () -> Unit,
  onBack: () -> Unit
) {
  val existing = remember { AirMailManager.currentAccount() }
  val defaultName = remember {
    chatModel.currentUser.value?.profile?.displayName?.trim().orEmpty().ifEmpty { "SimpleX User" }
  }

  var preset by remember { mutableStateOf(AirMailProviderPreset.YANDEX) }
  var email by remember { mutableStateOf(existing?.email.orEmpty()) }
  var appPassword by remember { mutableStateOf(existing?.appPassword.orEmpty()) }
  var imapHost by remember { mutableStateOf(existing?.imapHost ?: preset.imapHost) }
  var imapPort by remember { mutableStateOf((existing?.imapPort ?: preset.imapPort).toString()) }
  var smtpHost by remember { mutableStateOf(existing?.smtpHost ?: preset.smtpHost) }
  var smtpPort by remember { mutableStateOf((existing?.smtpPort ?: preset.smtpPort).toString()) }
  var smtpImplicitTls by remember { mutableStateOf(existing?.smtpImplicitTls ?: preset.smtpImplicitTls) }
  var deleteProcessed by remember { mutableStateOf(existing?.deleteProcessedMail ?: true) }
   var stealthMode by remember { mutableStateOf(existing?.stealthMode ?: AirMailStealthMode.PDF_DOCUMENT) }
  var useSocksProxy by remember { mutableStateOf(existing?.useSocksProxy ?: false) }
  var saving by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .statusBarsPadding()
      .navigationBarsPadding()
      .imePadding()
      .verticalScroll(rememberScrollState())
      .padding(18.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      IconButton(onClick = onBack) {
        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
      }
      Column(modifier = Modifier.weight(1f)) {
        Text("AirMessage Mail Setup", fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text(
          text = "Double Ratchet + 2-Tier PQE (${AirMailPqRegistry.tier1Default.algorithmId} / ${AirMailPqRegistry.tier2Default.algorithmId})",
          fontSize = 12.sp,
          color = MaterialTheme.colors.primary
        )
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      AirMailProviderPreset.entries.forEach { p ->
        val selected = preset == p
        Box(
          modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) MaterialTheme.colors.primary.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
            .border(if (selected) 1.dp else 0.5.dp, if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.16f), CircleShape)
            .clickable(enabled = !saving) {
              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
              preset = p
              if (p != AirMailProviderPreset.CUSTOM) {
                imapHost = p.imapHost
                imapPort = p.imapPort.toString()
                smtpHost = p.smtpHost
                smtpPort = p.smtpPort.toString()
                smtpImplicitTls = p.smtpImplicitTls
              }
            }
            .padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
          Text(
            text = p.displayName,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
          )
        }
      }
    }

    OutlinedTextField(
      value = email,
      onValueChange = { email = it },
      label = { Text("Email Address") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth()
    )

    OutlinedTextField(
      value = appPassword,
      onValueChange = { appPassword = it },
      label = { Text("IMAP / SMTP App Password") },
      visualTransformation = PasswordVisualTransformation(),
      singleLine = true,
      modifier = Modifier.fillMaxWidth()
    )

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
      OutlinedTextField(value = imapHost, onValueChange = { imapHost = it }, label = { Text("IMAP Host") }, singleLine = true, modifier = Modifier.weight(1f))
      OutlinedTextField(value = imapPort, onValueChange = { imapPort = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.width(90.dp))
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
      OutlinedTextField(value = smtpHost, onValueChange = { smtpHost = it }, label = { Text("SMTP Host") }, singleLine = true, modifier = Modifier.weight(1f))
      OutlinedTextField(value = smtpPort, onValueChange = { smtpPort = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.width(90.dp))
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
      Text("Implicit SSL/TLS for SMTP (port 465)", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = smtpImplicitTls, onCheckedChange = { smtpImplicitTls = it })
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
      Text("Delete processed encrypted emails from INBOX", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = deleteProcessed, onCheckedChange = { deleteProcessed = it })
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Traffic & File Disguise (Stealth)",
        fontSize = 13.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface
      )
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        AirMailStealthMode.entries.forEach { mode ->
          val selected = stealthMode == mode
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(
                if (selected) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
              )
              .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.16f),
                shape = CircleShape
              )
              .clickable(enabled = !saving) {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                stealthMode = mode
              }
              .padding(horizontal = 12.dp, vertical = 7.dp)
          ) {
            Text(
              text = mode.displayName,
              fontSize = 12.5.sp,
              fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
              color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
            )
          }
        }
      }
    }

    
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
      Text("Route via In-App VPN SOCKS5 (:20808)", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = useSocksProxy, onCheckedChange = { useSocksProxy = it })
    }

    if (errorText != null) {
      Text(text = errorText!!, color = MaterialTheme.colors.error, fontSize = 12.5.sp)
    }

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
      if (canCancel) {
        TextButton(onClick = onBack, enabled = !saving) { Text("Cancel") }
        Spacer(Modifier.width(8.dp))
      }
      Button(
        onClick = {
          val cleanEmail = email.trim()
          val cleanPass = appPassword.trim()
          if (cleanEmail.isBlank() || cleanPass.isBlank() || imapHost.isBlank() || smtpHost.isBlank()) {
            errorText = "Fill in email, app password, IMAP host, and SMTP host."
            return@Button
          }
          errorText = null
          saving = true
          val cfg = AirMailAccountConfig(
            email = cleanEmail,
            username = cleanEmail,
            appPassword = cleanPass,
            imapHost = imapHost.trim(),
            imapPort = imapPort.toIntOrNull() ?: 993,
            smtpHost = smtpHost.trim(),
            smtpPort = smtpPort.toIntOrNull() ?: 465,
            smtpImplicitTls = smtpImplicitTls,
            deleteProcessedMail = deleteProcessed,
            useSocksProxy = useSocksProxy,
            stealthMode = stealthMode
          )
          AirMailManager.testAndConfigureAccount(cfg, defaultName) { res ->
            saving = false
            res.onSuccess {
              RichHaptics.perform(HapticPattern.SUCCESS)
              showToast("AirMessage Mail connected")
              onSaved()
            }.onFailure { err ->
              RichHaptics.perform(HapticPattern.ERROR)
              errorText = err.message ?: "Connection failed"
            }
          }
        },
        enabled = !saving,
        shape = RoundedCornerShape(14.dp)
      ) {
        if (saving) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
          Spacer(Modifier.width(8.dp))
          Text("Verifying...")
        } else {
          Text("Verify & Save")
        }
      }
    }
  }
}

@Composable
private fun AirMailInviteAndListScreen(
  chats: List<AirMailChatSummary>,
  syncStatus: String,
  onOpenChat: (String) -> Unit,
  onOpenSetup: () -> Unit,
  onBack: () -> Unit
) {
  val clipboard = LocalClipboardManager.current
  var inviteInput by remember { mutableStateOf("") }
  var connectError by remember { mutableStateOf<String?>(null) }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .statusBarsPadding()
      .navigationBarsPadding()
      .padding(horizontal = 14.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
          Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
        }
        Column {
          Text("AirMessage Mail", fontSize = 19.sp, fontWeight = FontWeight.Bold)
          Text(syncStatus, fontSize = 12.sp, color = MaterialTheme.colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      Row {
        TextButton(onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          AirMailManager.pollNow()
        }) { Text("Sync") }
        TextButton(onClick = onOpenSetup) { Text("Account") }
      }
    }

    LiquidSettingsCard(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 20.dp,
      rimWidth = 6.dp,
      backgroundColor = MaterialTheme.colors.surface
    ) {
      Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("My AirMessage Mail Invite", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(AirMailManager.currentIdentity()?.email.orEmpty(), fontSize = 12.sp, color = MaterialTheme.colors.secondary)
          }
          Button(
            onClick = {
              val uri = AirMailManager.exportInviteUri()
              if (uri != null) {
                clipboard.setText(AnnotatedString(uri))
                RichHaptics.perform(HapticPattern.SUCCESS)
                showToast("AirMail invite link copied")
              }
            },
            shape = RoundedCornerShape(12.dp)
          ) { Text("Copy Link") }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          OutlinedTextField(
            value = inviteInput,
            onValueChange = {
              inviteInput = it
              connectError = null
            },
            placeholder = { Text("Paste airmail://v1#... invite") },
            singleLine = true,
            modifier = Modifier.weight(1f)
          )
          Button(
            onClick = {
              val trimmed = inviteInput.trim().ifEmpty { clipboard.getText()?.text?.trim().orEmpty() }
              if (!AirMailManager.isAirMailInviteUri(trimmed)) {
                connectError = "Not a valid airmail://v1#... link"
                return@Button
              }
              AirMailManager.connectFromInviteUri(trimmed)
                .onSuccess { session ->
                  inviteInput = ""
                  connectError = null
                  RichHaptics.perform(HapticPattern.SUCCESS)
                  onOpenChat(session.sessionId)
                }
                .onFailure { err -> connectError = err.message ?: "Failed to connect" }
            },
            shape = RoundedCornerShape(12.dp)
          ) { Text("Add") }
        }
        if (connectError != null) {
          Text(connectError!!, color = MaterialTheme.colors.error, fontSize = 12.sp)
        }
      }
    }

    if (chats.isEmpty()) {
      Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
          text = "No AirMessage Mail chats yet.\nAll added chats also appear in your main SimpleX chat list.",
          fontSize = 13.5.sp,
          color = MaterialTheme.colors.secondary
        )
      }
    } else {
      LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(chats, key = { it.sessionId }) { chat ->
          LiquidSettingsCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 18.dp,
            rimWidth = 6.dp,
            backgroundColor = MaterialTheme.colors.surface
          ) {
            AirMailChatListRow(
              chat = chat,
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                onOpenChat(chat.sessionId)
              },
              onLongClick = {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                AlertManager.shared.showAlertMsg(
                  title = "Delete AirMessage Mail chat?",
                  text = "Remove conversation with ${chat.effectiveName}?",
                  onConfirm = { AirMailManager.deleteSession(chat.sessionId) }
                )
              }
            )
          }
        }
      }
    }
  }
}

/**
 * Opened from the native SimpleX ChatView top bar when viewing an AirMessage Mail contact profile.
 */
@Composable
fun AirMailChatInfoScreen(
  sessionId: String,
  close: () -> Unit,
  onDeleted: () -> Unit
) {
  val chats by AirMailManager.chatsFlow.collectAsState()
  val summary = chats.firstOrNull { it.sessionId == sessionId }
  val fingerprint = remember(sessionId) { AirMailManager.safetyFingerprintFor(sessionId) }
  var aliasDraft by remember(summary?.localAlias) { mutableStateOf(summary?.localAlias.orEmpty()) }
  val clipboard = LocalClipboardManager.current

  Column(
    modifier = Modifier
      .fillMaxSize()
      .statusBarsPadding()
      .navigationBarsPadding()
      .verticalScroll(rememberScrollState())
      .padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp)
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconButton(onClick = close) {
        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
      }
      Text("AirMessage Mail Info", fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }

    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      ProfileImage(
        size = 92.dp,
        image = summary?.peerAvatar,
        color = MaterialTheme.colors.primary.copy(alpha = 0.16f)
      )
      Text(summary?.effectiveName ?: "Peer", fontSize = 20.sp, fontWeight = FontWeight.Bold)
      if (!summary?.peerFullName.isNullOrBlank()) {
        Text(summary!!.peerFullName, fontSize = 14.sp, color = MaterialTheme.colors.secondary)
      }
      Text(summary?.peerEmail.orEmpty(), fontSize = 13.sp, color = MaterialTheme.colors.primary)
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedTextField(
        value = aliasDraft,
        onValueChange = { aliasDraft = it },
        label = { Text("Local Contact Alias") },
        singleLine = true,
        modifier = Modifier.weight(1f)
      )
      Button(
        onClick = {
          AirMailManager.setLocalAlias(sessionId, aliasDraft)
          RichHaptics.perform(HapticPattern.SUCCESS)
          showToast("Alias saved")
        },
        shape = RoundedCornerShape(12.dp)
      ) { Text("Save") }
    }

    LiquidSettingsCard(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 18.dp,
      rimWidth = 6.dp,
      backgroundColor = MaterialTheme.colors.surface
    ) {
      Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("2-Tier Post-Quantum E2EE", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
        Text(
          text = "Tier 1: Double Ratchet + ${summary?.peerPq1Algo ?: "ML-KEM-1024"} + AES-256-GCM\n" +
            "Tier 2: ${summary?.peerPq2Algo ?: "HQC-256"} + X25519 + ChaCha20-Poly1305\n" +
            "Files: Streaming 2-Tier Chunked AEAD (AES-GCM + ChaCha20)",
          fontSize = 12.sp,
          color = MaterialTheme.colors.secondary
        )
        if (fingerprint != null) {
          Text(
            text = fingerprint,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable {
              clipboard.setText(AnnotatedString(fingerprint))
              showToast("Fingerprint copied")
            }
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(if (summary?.isVerified == true) "Contact Verified" else "Mark Contact Verified", fontSize = 14.sp)
          LiquidSwitch(
            checked = summary?.isVerified == true,
            onCheckedChange = { AirMailManager.setVerified(sessionId, it) }
          )
        }
      }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text("Disappearing Messages", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        TTL_OPTIONS.forEach { (secs, label) ->
          val active = (summary?.disappearingSeconds ?: 0) == secs
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(if (active) MaterialTheme.colors.primary.copy(alpha = 0.22f) else MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
              .border(if (active) 1.dp else 0.5.dp, if (active) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.16f), CircleShape)
              .clickable {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                AirMailManager.setDisappearingTimer(sessionId, secs)
              }
              .padding(horizontal = 12.dp, vertical = 7.dp)
          ) {
            Text(
              text = label,
              fontSize = 12.5.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color = if (active) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
            )
          }
        }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("Mute Notifications", fontSize = 14.5.sp)
      LiquidSwitch(
        checked = summary?.isMuted == true,
        onCheckedChange = { AirMailManager.setMuted(sessionId, it) }
      )
    }

    OutlinedButton(
      onClick = {
        AirMailManager.syncLocalProfile(sessionId)
        showToast("Profile sent over AirMessage Mail")
      },
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(14.dp)
    ) { Text("Send My Profile Update") }

    OutlinedButton(
      onClick = {
        AlertManager.shared.showAlertMsg(
          title = "Clear Chat History?",
          text = "Delete all local messages in this AirMessage Mail chat?",
          onConfirm = {
            AirMailManager.clearHistory(sessionId)
            showToast("History cleared")
          }
        )
      },
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(14.dp)
    ) { Text("Clear Chat History", color = MaterialTheme.colors.error) }

    Button(
      onClick = {
        AlertManager.shared.showAlertMsg(
          title = "Delete Chat?",
          text = "Remove this AirMessage Mail session and all messages?",
          onConfirm = {
            AirMailManager.deleteSession(sessionId)
            onDeleted()
          }
        )
      },
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(14.dp),
      colors = ButtonDefaults.buttonColors(backgroundColor = MaterialTheme.colors.error, contentColor = Color.White)
    ) { Text("Delete Chat") }
  }
}

private fun formatAirMailShortTime(ms: Long): String {
  if (ms <= 0L) return ""
  val now = System.currentTimeMillis()
  val pattern = if (now - ms < 86_400_000L) "HH:mm" else "dd MMM"
  return runCatching { SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms)) }.getOrDefault("")
}

/**
 * Entry item to place inside NewChatSheet so users can create or paste AirMessage Mail links directly.
 */
@Composable
fun AirMailNewChatActionRow(
  onCloseSheet: () -> Unit,
  modifier: Modifier = Modifier
) {
  LaunchedEffect(Unit) { AirMailBridge.ensureBridgeStarted() }
  val configured by AirMailManager.configuredFlow.collectAsState()

  Row(
    modifier = modifier
      .fillMaxWidth()
      .clickable {
        RichHaptics.perform(HapticPattern.CLICK)
        onCloseSheet()
        openAirMailInviteFromNewChat()
      }
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(14.dp)
  ) {
    Icon(
      painter = painterResource(MR.images.ic_mail),
      contentDescription = "AirMessage Mail",
      tint = MaterialTheme.colors.primary,
      modifier = Modifier.size(24.dp)
    )
    Column(modifier = Modifier.weight(1f)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        Text(
          text = "AirMessage Mail Link",
          fontSize = 15.5.sp,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colors.onSurface
        )
        AirMailCapsuleBadge(compact = true)
      }
      Text(
        text = if (configured) "Create invite link or add peer via email" else "Set up email transport to create a link",
        fontSize = 12.5.sp,
        color = MaterialTheme.colors.secondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

fun openAirMailInviteFromNewChat() {
  AirMailBridge.ensureBridgeStarted()
  ModalManager.start.showCustomModal { close ->
    AirMailNewChatInviteModal(close = close)
  }
}

@Composable
private fun AirMailNewChatInviteModal(close: () -> Unit) {
  val configured by AirMailManager.configuredFlow.collectAsState()
  val clipboard = LocalClipboardManager.current
  var showSetup by remember { mutableStateOf(!configured) }
  var inviteUri by remember(configured) { mutableStateOf(AirMailManager.exportInviteUri().orEmpty()) }
  var peerLink by remember { mutableStateOf("") }
  var errorText by remember { mutableStateOf<String?>(null) }

  BackHandler {
    if (showSetup && configured) showSetup = false else close()
  }

  Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colors.background) {
    if (showSetup || !configured) {
      AirMailAccountSetupScreen(
        canCancel = configured,
        onSaved = {
          inviteUri = AirMailManager.exportInviteUri().orEmpty()
          showSetup = false
        },
        onBack = { if (configured) showSetup = false else close() }
      )
    } else {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding()
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = close) {
              Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
            }
            Column {
              Text("New AirMessage Mail Chat", fontSize = 19.sp, fontWeight = FontWeight.Bold)
              Text(
                text = AirMailManager.currentIdentity()?.email.orEmpty(),
                fontSize = 12.5.sp,
                color = MaterialTheme.colors.primary
              )
            }
          }
          TextButton(onClick = { showSetup = true }) { Text("Account") }
        }

        // Card 1: Generate / Copy own link
        LiquidSettingsCard(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 20.dp,
          rimWidth = 6.dp,
          backgroundColor = MaterialTheme.colors.surface
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Text("Your AirMessage Mail Invite Link", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
              text = inviteUri.take(120) + if (inviteUri.length > 120) "..." else "",
              fontSize = 12.sp,
              fontFamily = FontFamily.Monospace,
              color = MaterialTheme.colors.secondary
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Button(
                onClick = {
                  val fresh = AirMailManager.exportInviteUri().orEmpty()
                  inviteUri = fresh
                  if (fresh.isNotBlank()) {
                    clipboard.setText(AnnotatedString(fresh))
                    RichHaptics.perform(HapticPattern.SUCCESS)
                    showToast("AirMessage Mail link copied")
                  }
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
              ) { Text("Copy Link") }

              OutlinedButton(
                onClick = {
                  close()
                  openAirMailHub()
                },
                shape = RoundedCornerShape(14.dp)
              ) { Text("All Mail Chats") }
            }
          }
        }

        // Card 2: Connect via peer's airmail:// link
        LiquidSettingsCard(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 20.dp,
          rimWidth = 6.dp,
          backgroundColor = MaterialTheme.colors.surface
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Text("Connect by AirMessage Mail Link", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
              value = peerLink,
              onValueChange = {
                peerLink = it
                errorText = null
              },
              placeholder = { Text("Paste airmail://v1#... invite") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth()
            )
            if (errorText != null) {
              Text(errorText!!, color = MaterialTheme.colors.error, fontSize = 12.sp)
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              OutlinedButton(
                onClick = {
                  val pasted = clipboard.getText()?.text?.trim().orEmpty()
                  if (pasted.isNotEmpty()) {
                    peerLink = pasted
                    errorText = null
                  }
                },
                shape = RoundedCornerShape(14.dp)
              ) { Text("Paste") }

              Button(
                onClick = {
                  val trimmed = peerLink.trim().ifEmpty { clipboard.getText()?.text?.trim().orEmpty() }
                  if (!AirMailManager.isAirMailInviteUri(trimmed)) {
                    errorText = "Not a valid airmail://v1#... link"
                    return@Button
                  }
                  AirMailManager.connectFromInviteUri(trimmed)
                    .onSuccess { session ->
                      RichHaptics.perform(HapticPattern.SUCCESS)
                      close()
                      AirMailBridge.openNativeChat(session.sessionId)
                    }
                    .onFailure { err ->
                      RichHaptics.perform(HapticPattern.ERROR)
                      errorText = err.message ?: "Connection failed"
                    }
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
              ) { Text("Start Chat") }
            }
          }
        }
      }
    }
  }
}
