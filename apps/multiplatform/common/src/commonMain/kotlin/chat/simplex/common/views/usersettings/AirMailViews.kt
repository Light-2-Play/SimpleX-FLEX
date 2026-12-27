package chat.simplex.common.views.usersettings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import chat.simplex.common.model.chatModel
import chat.simplex.common.platform.*
import chat.simplex.common.views.helpers.BackHandler
import chat.simplex.common.views.helpers.ModalManager
import chat.simplex.common.views.helpers.showToast
import chat.simplex.p2p.mail.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource

fun openAirMailHub(initialSessionId: String? = null) {
  AirMailManager.ensureLoaded()
  ModalManager.start.showCustomModal { close ->
    AirMailHubView(initialSessionId = initialSessionId, close = close)
  }
}

@Composable
fun AirMailHubView(
  initialSessionId: String? = null,
  close: () -> Unit
) {
  LaunchedEffect(Unit) { AirMailManager.ensureLoaded() }

  val configured by AirMailManager.configuredFlow.collectAsState()
  val chats by AirMailManager.chatsFlow.collectAsState()
  val syncStatus by AirMailManager.syncStatusFlow.collectAsState()

  var activeSessionId by remember(initialSessionId) { mutableStateOf(initialSessionId) }
  var showAccountSetup by remember { mutableStateOf(!configured) }

  BackHandler {
    when {
      activeSessionId != null -> activeSessionId = null
      showAccountSetup && configured -> showAccountSetup = false
      else -> close()
    }
  }

  Surface(
    modifier = Modifier.fillMaxSize(),
    color = MaterialTheme.colors.background
  ) {
    when {
      showAccountSetup || !configured -> {
        AirMailAccountSetupScreen(
          canCancel = configured,
          onSaved = { showAccountSetup = false },
          onBack = { if (configured) showAccountSetup = false else close() }
        )
      }
      activeSessionId != null -> {
        val sessionId = activeSessionId!!
        val summary = chats.firstOrNull { it.sessionId == sessionId }
        AirMailChatScreen(
          sessionId = sessionId,
          summary = summary,
          onBack = { activeSessionId = null }
        )
      }
      else -> {
        AirMailChatListScreen(
          chats = chats,
          syncStatus = syncStatus,
          onOpenChat = { activeSessionId = it },
          onOpenSetup = { showAccountSetup = true },
          onBack = close
        )
      }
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
        Text(
          text = "AirMessage Mail Setup",
          fontSize = 19.sp,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colors.onSurface
        )
        Text(
          text = "Double Ratchet + 2-Tier PQE (${AirMailPqRegistry.tier1Default.algorithmId} / ${AirMailPqRegistry.tier2Default.algorithmId})",
          fontSize = 12.sp,
          color = MaterialTheme.colors.primary
        )
      }
    }

    // Provider presets
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      AirMailProviderPreset.entries.forEach { p ->
        val selected = preset == p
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
      OutlinedTextField(
        value = imapHost,
        onValueChange = { imapHost = it },
        label = { Text("IMAP Host") },
        singleLine = true,
        modifier = Modifier.weight(1f)
      )
      OutlinedTextField(
        value = imapPort,
        onValueChange = { imapPort = it.filter(Char::isDigit) },
        label = { Text("Port") },
        singleLine = true,
        modifier = Modifier.width(90.dp)
      )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
      OutlinedTextField(
        value = smtpHost,
        onValueChange = { smtpHost = it },
        label = { Text("SMTP Host") },
        singleLine = true,
        modifier = Modifier.weight(1f)
      )
      OutlinedTextField(
        value = smtpPort,
        onValueChange = { smtpPort = it.filter(Char::isDigit) },
        label = { Text("Port") },
        singleLine = true,
        modifier = Modifier.width(90.dp)
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("Implicit SSL/TLS for SMTP (port 465)", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = smtpImplicitTls, onCheckedChange = { smtpImplicitTls = it })
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("Delete processed encrypted emails from INBOX", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = deleteProcessed, onCheckedChange = { deleteProcessed = it })
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("Route via In-App VPN SOCKS5 (:20808)", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
      LiquidSwitch(checked = useSocksProxy, onCheckedChange = { useSocksProxy = it })
    }

    if (errorText != null) {
      Text(text = errorText!!, color = MaterialTheme.colors.error, fontSize = 12.5.sp)
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.End,
      verticalAlignment = Alignment.CenterVertically
    ) {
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
            useSocksProxy = useSocksProxy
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
private fun AirMailChatListScreen(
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
        }) {
          Text("Sync")
        }
        TextButton(onClick = onOpenSetup) {
          Text("Account")
        }
      }
    }

    // Share own AirMail PQ bundle & paste peer invite
    LiquidSettingsCard(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 20.dp,
      rimWidth = 6.dp,
      backgroundColor = MaterialTheme.colors.surface
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("My AirMessage Mail Invite", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
              text = AirMailManager.currentIdentity()?.email.orEmpty(),
              fontSize = 12.sp,
              color = MaterialTheme.colors.secondary
            )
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
          ) {
            Text("Copy Link")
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
                .onFailure { err ->
                  connectError = err.message ?: "Failed to connect"
                }
            },
            shape = RoundedCornerShape(12.dp)
          ) {
            Text("Add")
          }
        }
        if (connectError != null) {
          Text(connectError!!, color = MaterialTheme.colors.error, fontSize = 12.sp)
        }
      }
    }

    if (chats.isEmpty()) {
      Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
          text = "No AirMessage Mail conversations yet.\nCopy your link or paste a peer's airmail:// invite above.",
          fontSize = 13.5.sp,
          color = MaterialTheme.colors.secondary
        )
      }
    } else {
      LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        items(chats, key = { it.sessionId }) { chat ->
          LiquidSettingsCard(
            modifier = Modifier
              .fillMaxWidth()
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                onOpenChat(chat.sessionId)
              },
            cornerRadius = 18.dp,
            rimWidth = 6.dp,
            backgroundColor = MaterialTheme.colors.surface
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                  text = chat.peerDisplayName,
                  fontSize = 15.5.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = chat.lastMessage.ifBlank { "${chat.peerEmail} • ${chat.peerPq1Algo} + ${chat.peerPq2Algo}" },
                  fontSize = 12.5.sp,
                  color = MaterialTheme.colors.secondary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              if (chat.unreadCount > 0) {
                Box(
                  modifier = Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colors.primary)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                  Text("${chat.unreadCount}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
              }
              IconButton(onClick = { AirMailManager.deleteSession(chat.sessionId) }) {
                Icon(
                  painterResource(MR.images.ic_delete),
                  contentDescription = "Delete",
                  tint = MaterialTheme.colors.secondary,
                  modifier = Modifier.size(18.dp)
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun AirMailChatScreen(
  sessionId: String,
  summary: AirMailChatSummary?,
  onBack: () -> Unit
) {
  DisposableEffect(sessionId) {
    AirMailManager.setOpenSession(sessionId)
    onDispose { AirMailManager.setOpenSession(null) }
  }

  val allMsgs by AirMailManager.messagesFlow.collectAsState()
  val messages = allMsgs[sessionId].orEmpty()
  val fingerprint = remember(sessionId) { AirMailManager.safetyFingerprintFor(sessionId) }
  val listState = rememberLazyListState()

  var draft by remember { mutableStateOf("") }
  var sending by remember { mutableStateOf(false) }
  var showSecurityInfo by remember { mutableStateOf(false) }

  LaunchedEffect(messages.size) {
    if (messages.isNotEmpty()) {
      listState.animateScrollToItem(messages.lastIndex)
    }
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .statusBarsPadding()
      .navigationBarsPadding()
      .imePadding()
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 8.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
        IconButton(onClick = onBack) {
          Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
        }
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = summary?.peerDisplayName ?: "AirMessage Mail",
            fontSize = 16.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
          Text(
            text = if (summary != null) "DR • ${summary.peerPq1Algo} + ${summary.peerPq2Algo}" else "2-Tier PQE",
            fontSize = 11.5.sp,
            color = MaterialTheme.colors.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
      IconButton(onClick = { showSecurityInfo = !showSecurityInfo }) {
        Icon(
          painterResource(MR.images.ic_lock),
          contentDescription = "Encryption Info",
          tint = MaterialTheme.colors.primary,
          modifier = Modifier.size(20.dp)
        )
      }
      TextButton(onClick = { AirMailManager.pollNow() }) {
        Text("Sync")
      }
    }

    if (showSecurityInfo && fingerprint != null) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 14.dp, vertical = 4.dp)
          .clip(RoundedCornerShape(14.dp))
          .background(MaterialTheme.colors.primary.copy(alpha = 0.12f))
          .padding(10.dp)
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text("Safety Fingerprint (Ed25519 + X25519)", fontSize = 11.5.sp, color = MaterialTheme.colors.secondary)
          Text(fingerprint, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
        }
      }
    }

    LazyColumn(
      state = listState,
      modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
        .padding(horizontal = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
      contentPadding = PaddingValues(vertical = 8.dp)
    ) {
      items(messages, key = { it.id }) { msg ->
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = if (msg.outgoing) Arrangement.End else Arrangement.Start
        ) {
          Box(
            modifier = Modifier
              .widthIn(max = 310.dp)
              .clip(RoundedCornerShape(16.dp))
              .background(
                if (msg.outgoing) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                else MaterialTheme.colors.surface
              )
              .border(
                0.6.dp,
                MaterialTheme.colors.onSurface.copy(alpha = 0.12f),
                RoundedCornerShape(16.dp)
              )
              .padding(horizontal = 12.dp, vertical = 8.dp)
          ) {
            Text(
              text = msg.text,
              fontSize = 14.5.sp,
              color = MaterialTheme.colors.onSurface
            )
          }
        }
      }
    }

    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedTextField(
        value = draft,
        onValueChange = { draft = it },
        placeholder = { Text("Encrypted email message...") },
        maxLines = 4,
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(18.dp)
      )
      Button(
        onClick = {
          val textToSend = draft.trim()
          if (textToSend.isEmpty() || sending) return@Button
          sending = true
          AirMailManager.sendMessage(sessionId, textToSend) { res ->
            sending = false
            res.onSuccess {
              draft = ""
              RichHaptics.perform(HapticPattern.TICK)
            }.onFailure { err ->
              RichHaptics.perform(HapticPattern.ERROR)
              showToast("Send failed: ${err.message}")
            }
          }
        },
        enabled = !sending && draft.isNotBlank(),
        shape = CircleShape
      ) {
        if (sending) {
          CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
        } else {
          Text("Send")
        }
      }
    }
  }
}
