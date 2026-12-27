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
import androidx.compose.ui.text.style.TextAlign
import chat.simplex.common.views.chat.AirMailNativeChatInfoView
import chat.simplex.common.views.newchat.rememberNfcPainter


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

        var activeInvite by remember { mutableStateOf(AirMailManager.generateNewInvite()) }
    var showQr by remember { mutableStateOf(false) }

    LiquidSettingsCard(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 20.dp,
      rimWidth = 6.dp,
      backgroundColor = MaterialTheme.colors.surface
    ) {
      Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("One-Time AirMessage Mail Invite", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Text(AirMailManager.currentIdentity()?.email.orEmpty(), fontSize = 12.sp, color = MaterialTheme.colors.secondary)
          }
          TextButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            showQr = !showQr
          }) { Text(if (showQr) "Hide QR" else "Show QR") }
        }

        val inv = activeInvite
        if (inv != null) {
          if (showQr) {
            Box(
              modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
              contentAlignment = Alignment.Center
            ) {
              SmartLinkQRCode(uri = inv.uri)
            }
          }

          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colors.primary.copy(alpha = 0.08f))
              .clickable {
                clipboard.setText(AnnotatedString(inv.inviteSafetyCode))
                showToast("Safety code copied")
              }
              .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Text("Safety Code", fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
            Text(
              text = inv.inviteSafetyCode,
              fontSize = 11.5.sp,
              fontFamily = FontFamily.Monospace,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.primary
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = {
                clipboard.setText(AnnotatedString(inv.uri))
                RichHaptics.perform(HapticPattern.SUCCESS)
                showToast("Unique AirMail link copied")
              },
              modifier = Modifier.weight(1f),
              shape = RoundedCornerShape(12.dp)
            ) { Text("Copy Link") }

            OutlinedButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                activeInvite = AirMailManager.generateNewInvite()
                showToast("New unique key & link generated")
              },
              shape = RoundedCornerShape(12.dp)
            ) { Text("New Link") }

            if (appPlatform.isAndroid && NfcBridge.isSupported) {
              OutlinedButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  openAirMailNfcShareModal(inv.uri, inv.inviteSafetyCode)
                },
                shape = RoundedCornerShape(12.dp)
              ) {
                Icon(
                  painter = rememberNfcPainter(),
                  contentDescription = "Share via NFC",
                  tint = MaterialTheme.colors.primary,
                  modifier = Modifier.size(18.dp)
                )
              }
            }
          }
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
            placeholder = { Text("Paste airmail:// invite") },
            singleLine = true,
            modifier = Modifier.weight(1f)
          )
          Button(
            onClick = {
              val trimmed = inviteInput.trim().ifEmpty { clipboard.getText()?.text?.trim().orEmpty() }
              if (!AirMailManager.isAirMailInviteUri(trimmed)) {
                connectError = "Not a valid airmail:// link"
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
  val chatId = remember(sessionId) {
    chatModel.chats.value.firstOrNull {
      AirMailBridge.airMailChatFor(it.chatInfo)?.sessionId == sessionId
    }?.id ?: "airmail_$sessionId"
  }
  AirMailNativeChatInfoView(
    chatId = chatId,
    sessionId = sessionId,
    close = close,
    onDeleted = onDeleted
  )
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
  var generatedInvite by remember(configured) {
    mutableStateOf(if (configured) AirMailManager.generateNewInvite() else null)
  }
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
          generatedInvite = AirMailManager.generateNewInvite()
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

        // Card 1: Unique One-Time Invite QR + Safety Code + Copy + New Link + NFC
        LiquidSettingsCard(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 20.dp,
          rimWidth = 6.dp,
          backgroundColor = MaterialTheme.colors.surface
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Text("Unique Invite Link & QR", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
              TextButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  generatedInvite = AirMailManager.generateNewInvite()
                  showToast("New unique key & Safety Code generated")
                }
              ) { Text("New Link") }
            }

            val inv = generatedInvite
            if (inv != null) {
              Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
              ) {
                SmartLinkQRCode(uri = inv.uri)
              }

              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .clip(RoundedCornerShape(12.dp))
                  .background(MaterialTheme.colors.primary.copy(alpha = 0.09f))
                  .clickable {
                    clipboard.setText(AnnotatedString(inv.inviteSafetyCode))
                    showToast("Safety Code copied")
                  }
                  .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
              ) {
                Text("Unique Invite Safety Code", fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
                Spacer(Modifier.height(2.dp))
                Text(
                  text = inv.inviteSafetyCode,
                  fontSize = 13.5.sp,
                  fontFamily = FontFamily.Monospace,
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colors.primary,
                  textAlign = TextAlign.Center
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Button(
                  onClick = {
                    clipboard.setText(AnnotatedString(inv.uri))
                    RichHaptics.perform(HapticPattern.SUCCESS)
                    showToast("AirMessage Mail link copied")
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

              if (appPlatform.isAndroid && NfcBridge.isSupported) {
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    openAirMailNfcShareModal(inv.uri, inv.inviteSafetyCode)
                  },
                  modifier = Modifier.fillMaxWidth(),
                  shape = RoundedCornerShape(14.dp)
                ) {
                  Icon(
                    painter = rememberNfcPainter(),
                    contentDescription = "Share via NFC",
                    tint = MaterialTheme.colors.primary,
                    modifier = Modifier.size(18.dp)
                  )
                  Spacer(Modifier.width(8.dp))
                  Text("Share Invite via NFC")
                }
              }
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
              placeholder = { Text("Paste airmail:// invite") },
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
                    errorText = "Not a valid airmail:// link"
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

fun openAirMailNfcShareModal(uri: String, safetyCode: String) {
  ModalManager.start.showCustomModal { close ->
    AirMailNfcShareModal(uri = uri, safetyCode = safetyCode, close = close)
  }
}

@Composable
private fun AirMailNfcShareModal(
  uri: String,
  safetyCode: String,
  close: () -> Unit
) {
  val nfcState = NfcBridge.state.value
  val primary = MaterialTheme.colors.primary

  BackHandler(onBack = close)

  DisposableEffect(uri) {
    NfcBridge.startShareEmitting(uri)
    onDispose { NfcBridge.stop() }
  }

  LaunchedEffect(nfcState) {
    if (nfcState is NfcState.ContactShared) {
      RichHaptics.perform(HapticPattern.SUCCESS)
    }
  }

  Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colors.background) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .statusBarsPadding()
        .navigationBarsPadding()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = close) {
          Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = primary)
        }
        Text("Share AirMessage Mail via NFC", fontSize = 18.sp, fontWeight = FontWeight.Bold)
      }

      LiquidSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        rimWidth = 8.dp,
        backgroundColor = MaterialTheme.colors.surface
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
          Box(
            modifier = Modifier
              .size(84.dp)
              .clip(CircleShape)
              .background(
                when (nfcState) {
                  is NfcState.ContactShared -> Color(0xFF4CAF50).copy(alpha = 0.16f)
                  is NfcState.Error, is NfcState.Disabled -> MaterialTheme.colors.error.copy(alpha = 0.14f)
                  else -> primary.copy(alpha = 0.14f)
                }
              ),
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = when (nfcState) {
                is NfcState.ContactShared -> painterResource(MR.images.ic_check_filled)
                is NfcState.Error, is NfcState.Disabled -> painterResource(MR.images.ic_close)
                else -> rememberNfcPainter()
              },
              contentDescription = null,
              tint = when (nfcState) {
                is NfcState.ContactShared -> Color(0xFF4CAF50)
                is NfcState.Error, is NfcState.Disabled -> MaterialTheme.colors.error
                else -> primary
              },
              modifier = Modifier.size(40.dp)
            )
          }

          Text(
            text = when (nfcState) {
              is NfcState.ContactShared -> "AirMessage Mail invite shared!"
              is NfcState.Disabled -> "NFC is turned off"
              is NfcState.Error -> nfcState.message
              else -> "Touch backs of both phones"
            },
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
          )

          Text(
            text = when (nfcState) {
              is NfcState.ContactShared -> "The peer can now start chatting with this unique key."
              is NfcState.Disabled -> "Enable NFC in Android settings and tap Retry."
              else -> "Ask your contact to open New Chat → Add contact via NFC, then hold both devices together."
            },
            fontSize = 13.sp,
            color = MaterialTheme.colors.secondary,
            textAlign = TextAlign.Center
          )

          Text(
            text = "Safety Code: $safetyCode",
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = primary
          )

          if (nfcState is NfcState.SharingContact) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp, color = primary)
          } else if (nfcState is NfcState.ContactShared) {
            Button(onClick = close, shape = RoundedCornerShape(14.dp)) {
              Text("Done")
            }
          } else {
            Button(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                NfcBridge.startShareEmitting(uri)
              },
              shape = RoundedCornerShape(14.dp)
            ) {
              Text("Retry NFC Share")
            }
          }
        }
      }
    }
  }
}

