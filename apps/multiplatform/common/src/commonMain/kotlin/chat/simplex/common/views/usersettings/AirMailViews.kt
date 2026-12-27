package chat.simplex.common.views.usersettings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.views.*
import chat.simplex.common.views.helpers.*
import chat.simplex.p2p.mail.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val QUICK_REACTIONS = listOf("👍", "❤️", "🔥", "😂", "😮", "😢", "🎉")
private val TTL_OPTIONS = listOf(
  0 to "Off",
  60 to "1 min",
  3600 to "1 hour",
  86_400 to "24 hours",
  604_800 to "7 days"
)

fun openAirMailHub(initialSessionId: String? = null) {
  AirMailManager.ensureLoaded()
  ModalManager.start.showCustomModal { close ->
    AirMailHubView(initialSessionId = initialSessionId, close = close)
  }
}

/**
 * Row rendered directly inside the main SimpleX ChatListView alongside regular chats.
 */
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
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(6.dp))
              .background(MaterialTheme.colors.primary.copy(alpha = 0.14f))
              .padding(horizontal = 5.dp, vertical = 1.dp)
          ) {
            Text(
              text = "MAIL",
              fontSize = 9.5.sp,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colors.primary
            )
          }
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
fun AirMailHubView(
  initialSessionId: String? = null,
  close: () -> Unit
) {
  LaunchedEffect(Unit) { AirMailManager.ensureLoaded() }

  val configured by AirMailManager.configuredFlow.collectAsState()
  val chats by AirMailManager.chatsFlow.collectAsState()
  val syncStatus by AirMailManager.syncStatusFlow.collectAsState()

  var activeSessionId by remember(initialSessionId) { mutableStateOf(initialSessionId) }
  var showChatInfo by remember { mutableStateOf(false) }
  var showAccountSetup by remember { mutableStateOf(!configured) }

  BackHandler {
    when {
      showChatInfo -> showChatInfo = false
      activeSessionId != null && initialSessionId == null -> activeSessionId = null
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
      activeSessionId != null && showChatInfo -> {
        val sid = activeSessionId!!
        val summary = chats.firstOrNull { it.sessionId == sid }
        AirMailChatInfoScreen(
          sessionId = sid,
          summary = summary,
          onBack = { showChatInfo = false },
          onDeleted = {
            showChatInfo = false
            activeSessionId = null
            if (initialSessionId != null) close()
          }
        )
      }
      activeSessionId != null -> {
        val sid = activeSessionId!!
        val summary = chats.firstOrNull { it.sessionId == sid }
        AirMailChatScreen(
          sessionId = sid,
          summary = summary,
          onOpenInfo = { showChatInfo = true },
          onBack = {
            if (initialSessionId != null) close() else activeSessionId = null
          }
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
                .onFailure { err ->
                  connectError = err.message ?: "Failed to connect"
                }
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

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterialApi::class)
@Composable
private fun AirMailChatScreen(
  sessionId: String,
  summary: AirMailChatSummary?,
  onOpenInfo: () -> Unit,
  onBack: () -> Unit
) {
  DisposableEffect(sessionId) {
    AirMailManager.setOpenSession(sessionId)
    onDispose { AirMailManager.setOpenSession(null) }
  }

  val allMsgs by AirMailManager.messagesFlow.collectAsState()
  val allMessages = allMsgs[sessionId].orEmpty()
  val listState = rememberLazyListState()
  val clipboard = LocalClipboardManager.current
  val scope = rememberCoroutineScope()

  var draft by remember { mutableStateOf("") }
  var sending by remember { mutableStateOf(false) }
  var replyingTo by remember { mutableStateOf<AirMailMessage?>(null) }
  var editingMsg by remember { mutableStateOf<AirMailMessage?>(null) }
  var actionTarget by remember { mutableStateOf<AirMailMessage?>(null) }
  var fullscreenImage by remember { mutableStateOf<ImageBitmap?>(null) }

  var searchOpen by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }

  val visibleMessages = remember(allMessages, searchOpen, searchQuery) {
    val q = searchQuery.trim().lowercase()
    if (!searchOpen || q.isEmpty()) allMessages
    else allMessages.filter { !it.isDeleted && it.text.lowercase().contains(q) }
  }

  val imageSheetState = rememberModalBottomSheetState(initialValue = ModalBottomSheetValue.Hidden)
  val chosenImage = rememberSaveable { mutableStateOf<URI?>(null) }

  LaunchedEffect(visibleMessages.size) {
    if (visibleMessages.isNotEmpty() && !searchOpen) {
      listState.animateScrollToItem(visibleMessages.lastIndex)
    }
  }

  ModalBottomSheetLayout(
    sheetState = imageSheetState,
    sheetShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
    scrimColor = Color.Black.copy(alpha = 0.25f),
    sheetContent = {
      GetImageBottomSheet(
        chosenImage,
        onImageChange = { bitmap ->
          scope.launch {
            imageSheetState.hide()
            sending = true
            val compressed = withContext(Dispatchers.IO) {
              resizeImageToStrSize(bitmap, maxDataSize = 180_000)
            }
            if (compressed.isNullOrBlank()) {
              sending = false
              showToast("Failed to prepare image")
            } else {
              val cap = draft.trim()
              val repId = replyingTo?.id
              AirMailManager.sendImageMessage(
                sessionId = sessionId,
                imageDataUri = compressed,
                caption = cap,
                replyToId = repId
              ) { res ->
                sending = false
                res.onSuccess {
                  draft = ""
                  replyingTo = null
                  RichHaptics.perform(HapticPattern.SUCCESS)
                }.onFailure { err ->
                  RichHaptics.perform(HapticPattern.ERROR)
                  showToast("Image send failed: ${err.message}")
                }
              }
            }
          }
        },
        hideBottomSheet = { scope.launch { imageSheetState.hide() } }
      )
    }
  ) {
    Box(modifier = Modifier.fillMaxSize()) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding()
          .imePadding()
      ) {
        // Top Header (tappable to open Chat Info / Profile)
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
              .weight(1f)
              .clip(RoundedCornerShape(14.dp))
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                onOpenInfo()
              }
              .padding(end = 6.dp)
          ) {
            IconButton(onClick = onBack) {
              Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colors.primary)
            }
            ProfileImage(
              size = 36.dp,
              image = summary?.peerAvatar,
              color = MaterialTheme.colors.primary.copy(alpha = 0.16f)
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
              ) {
                if (summary?.isVerified == true) {
                  Icon(
                    painterResource(MR.images.ic_verified_user),
                    contentDescription = "Verified",
                    tint = MaterialTheme.colors.primary,
                    modifier = Modifier.size(14.dp)
                  )
                }
                Text(
                  text = summary?.effectiveName ?: "AirMessage Mail",
                  fontSize = 16.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              val ttlLabel = summary?.disappearingSeconds?.takeIf { it > 0 }?.let { " • TTL ${formatTtlShort(it)}" }.orEmpty()
              Text(
                text = if (summary != null) "DR • ${summary.peerPq1Algo} + ${summary.peerPq2Algo}$ttlLabel" else "2-Tier PQE",
                fontSize = 11.5.sp,
                color = MaterialTheme.colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          IconButton(onClick = {
            searchOpen = !searchOpen
            if (!searchOpen) searchQuery = ""
          }) {
            Icon(
              painterResource(if (searchOpen) MR.images.ic_close else MR.images.ic_search),
              contentDescription = "Search",
              tint = MaterialTheme.colors.primary,
              modifier = Modifier.size(20.dp)
            )
          }
          TextButton(onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            AirMailManager.pollNow()
          }) { Text("Sync") }
        }

        if (searchOpen) {
          OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search messages (${visibleMessages.size})") },
            singleLine = true,
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 4.dp),
            shape = RoundedCornerShape(14.dp)
          )
        }

        // Message List
        LazyColumn(
          state = listState,
          modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
          contentPadding = PaddingValues(vertical = 8.dp)
        ) {
          items(visibleMessages, key = { it.id }) { msg ->
            AirMailMessageBubble(
              msg = msg,
              onClick = { actionTarget = msg },
              onLongClick = {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                actionTarget = msg
              },
              onImageClick = { bmp -> fullscreenImage = bmp },
              onReactionTap = { emoji ->
                RichHaptics.perform(HapticPattern.TICK)
                AirMailManager.toggleReaction(sessionId, msg.id, emoji)
              },
              onQuoteTap = { quoteId ->
                val targetIdx = visibleMessages.indexOfFirst { it.id == quoteId }
                if (targetIdx >= 0) {
                  scope.launch { listState.animateScrollToItem(targetIdx) }
                }
              }
            )
          }
        }

        // Reply / Edit Banner
        val activeReply = replyingTo
        val activeEdit = editingMsg
        if (activeReply != null || activeEdit != null) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 2.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colors.primary.copy(alpha = 0.12f))
              .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = if (activeEdit != null) "Editing message"
                else "Replying to ${if (activeReply!!.outgoing) "You" else (summary?.effectiveName ?: "Peer")}",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.primary
              )
              Text(
                text = (activeEdit?.text ?: activeReply?.text.orEmpty()).ifBlank { "Photo" },
                fontSize = 12.5.sp,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            IconButton(
              onClick = {
                replyingTo = null
                if (editingMsg != null) {
                  editingMsg = null
                  draft = ""
                }
              },
              modifier = Modifier.size(28.dp)
            ) {
              Icon(painterResource(MR.images.ic_close), contentDescription = "Cancel", modifier = Modifier.size(16.dp))
            }
          }
        }

        // Composer Bar
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          if (editingMsg == null) {
            IconButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                scope.launch { imageSheetState.show() }
              },
              enabled = !sending
            ) {
              Icon(
                painterResource(MR.images.ic_image),
                contentDescription = "Attach Photo",
                tint = MaterialTheme.colors.primary
              )
            }
          }

          OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = { Text(if (editingMsg != null) "Edit message..." else "Encrypted email message...") },
            maxLines = 4,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(18.dp)
          )

          Button(
            onClick = {
              val textToSend = draft.trim()
              if (textToSend.isEmpty() || sending) return@Button
              sending = true
              val curEdit = editingMsg
              if (curEdit != null) {
                AirMailManager.editMessage(sessionId, curEdit.id, textToSend) { res ->
                  sending = false
                  res.onSuccess {
                    editingMsg = null
                    draft = ""
                    RichHaptics.perform(HapticPattern.TICK)
                  }.onFailure { err ->
                    RichHaptics.perform(HapticPattern.ERROR)
                    showToast("Edit failed: ${err.message}")
                  }
                }
              } else {
                val repId = replyingTo?.id
                AirMailManager.sendMessage(sessionId, textToSend, replyToId = repId) { res ->
                  sending = false
                  res.onSuccess {
                    draft = ""
                    replyingTo = null
                    RichHaptics.perform(HapticPattern.TICK)
                  }.onFailure { err ->
                    RichHaptics.perform(HapticPattern.ERROR)
                    showToast("Send failed: ${err.message}")
                  }
                }
              }
            },
            enabled = !sending && draft.isNotBlank(),
            shape = CircleShape
          ) {
            if (sending) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
            } else {
              Text(if (editingMsg != null) "Save" else "Send")
            }
          }
        }
      }

      // Message Actions Dialog (Reactions, Reply, Copy, Edit, Retry, Delete)
      val target = actionTarget
      if (target != null) {
        AlertDialog(
          onDismissRequest = { actionTarget = null },
          title = { Text(if (target.isDeleted) "Deleted Message" else "Message Actions", fontWeight = FontWeight.Bold) },
          text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              if (!target.isDeleted) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween
                ) {
                  QUICK_REACTIONS.forEach { emoji ->
                    val chosen = emoji in target.myReactions
                    Box(
                      modifier = Modifier
                        .clip(CircleShape)
                        .background(if (chosen) MaterialTheme.colors.primary.copy(alpha = 0.22f) else Color.Transparent)
                        .clickable {
                          RichHaptics.perform(HapticPattern.TICK)
                          AirMailManager.toggleReaction(sessionId, target.id, emoji)
                          actionTarget = null
                        }
                        .padding(6.dp)
                    ) {
                      Text(emoji, fontSize = 18.sp)
                    }
                  }
                }
                Divider()
                TextButton(
                  onClick = {
                    replyingTo = target
                    editingMsg = null
                    actionTarget = null
                  },
                  modifier = Modifier.fillMaxWidth()
                ) { Text("Reply") }

                if (target.text.isNotBlank()) {
                  TextButton(
                    onClick = {
                      clipboard.setText(AnnotatedString(target.text))
                      showToast("Copied")
                      actionTarget = null
                    },
                    modifier = Modifier.fillMaxWidth()
                  ) { Text("Copy Text") }
                }

                if (target.outgoing && target.text.isNotBlank()) {
                  TextButton(
                    onClick = {
                      editingMsg = target
                      replyingTo = null
                      draft = target.text
                      actionTarget = null
                    },
                    modifier = Modifier.fillMaxWidth()
                  ) { Text("Edit") }
                }

                if (target.outgoing && target.status == AirMailDeliveryStatus.FAILED) {
                  TextButton(
                    onClick = {
                      AirMailManager.retryMessage(sessionId, target.id) { res ->
                        if (res.isFailure) showToast("Retry failed: ${res.exceptionOrNull()?.message}")
                      }
                      actionTarget = null
                    },
                    modifier = Modifier.fillMaxWidth()
                  ) { Text("Retry Send", color = MaterialTheme.colors.primary) }
                }
              }

              TextButton(
                onClick = {
                  AirMailManager.deleteMessage(sessionId, target.id, forEveryone = false)
                  actionTarget = null
                },
                modifier = Modifier.fillMaxWidth()
              ) { Text("Delete for Me", color = MaterialTheme.colors.error) }

              if (!target.isDeleted) {
                TextButton(
                  onClick = {
                    AirMailManager.deleteMessage(sessionId, target.id, forEveryone = true)
                    actionTarget = null
                  },
                  modifier = Modifier.fillMaxWidth()
                ) { Text("Delete for Everyone", color = MaterialTheme.colors.error) }
              }
            }
          },
          confirmButton = {
            TextButton(onClick = { actionTarget = null }) { Text("Close") }
          }
        )
      }

      // Fullscreen Image Lightbox
      val previewBmp = fullscreenImage
      if (previewBmp != null) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .clickable { fullscreenImage = null },
          contentAlignment = Alignment.Center
        ) {
          Image(
            bitmap = previewBmp,
            contentDescription = "Photo",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().padding(16.dp)
          )
          IconButton(
            onClick = { fullscreenImage = null },
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp)
          ) {
            Icon(painterResource(MR.images.ic_close), contentDescription = "Close", tint = Color.White)
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AirMailMessageBubble(
  msg: AirMailMessage,
  onClick: () -> Unit,
  onLongClick: () -> Unit,
  onImageClick: (ImageBitmap) -> Unit,
  onReactionTap: (String) -> Unit,
  onQuoteTap: (String) -> Unit
) {
  var decodedImage by remember(msg.attachmentPath) { mutableStateOf<ImageBitmap?>(null) }
  LaunchedEffect(msg.attachmentPath) {
    val path = msg.attachmentPath ?: return@LaunchedEffect
    decodedImage = withContext(Dispatchers.IO) {
      val dataUri = AirMailManager.loadMediaDataUri(path) ?: return@withContext null
      base64ToBitmap(dataUri)
    }
  }

  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = if (msg.outgoing) Alignment.End else Alignment.Start
  ) {
    Box(
      modifier = Modifier
        .widthIn(max = 310.dp)
        .clip(RoundedCornerShape(16.dp))
        .background(
          if (msg.outgoing) MaterialTheme.colors.primary.copy(alpha = 0.20f)
          else MaterialTheme.colors.surface
        )
        .border(
          0.6.dp,
          MaterialTheme.colors.onSurface.copy(alpha = 0.12f),
          RoundedCornerShape(16.dp)
        )
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        .onRightClick(onLongClick)
        .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!msg.isDeleted && msg.replyToText != null) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(8.dp))
              .background(MaterialTheme.colors.primary.copy(alpha = 0.12f))
              .clickable(enabled = msg.replyToId != null) { msg.replyToId?.let(onQuoteTap) }
              .padding(horizontal = 8.dp, vertical = 4.dp)
          ) {
            Column {
              Text(
                text = msg.replyToSender ?: "Reply",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.primary
              )
              Text(
                text = msg.replyToText,
                fontSize = 12.sp,
                color = MaterialTheme.colors.onSurface.copy(alpha = 0.8f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
              )
            }
          }
        }

        if (!msg.isDeleted && decodedImage != null) {
          Image(
            bitmap = decodedImage!!,
            contentDescription = msg.attachmentName ?: "Photo",
            contentScale = ContentScale.Crop,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(max = 220.dp)
              .clip(RoundedCornerShape(12.dp))
              .clickable { onImageClick(decodedImage!!) }
          )
        }

        if (msg.isDeleted) {
          Text(
            text = "Message deleted",
            fontSize = 13.5.sp,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colors.secondary
          )
        } else if (msg.text.isNotBlank()) {
          Text(
            text = msg.text,
            fontSize = 14.5.sp,
            color = MaterialTheme.colors.onSurface
          )
        }

        Row(
          modifier = Modifier.align(Alignment.End),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
          if (msg.ttlSeconds > 0 && !msg.isDeleted) {
            Text(text = "⏱${formatTtlShort(msg.ttlSeconds)}", fontSize = 10.sp, color = MaterialTheme.colors.secondary)
          }
          if (msg.editedAtMs != null && !msg.isDeleted) {
            Text(text = "edited", fontSize = 10.sp, fontStyle = FontStyle.Italic, color = MaterialTheme.colors.secondary)
          }
          Text(
            text = formatAirMailHourMin(msg.sentAtMs),
            fontSize = 10.5.sp,
            color = MaterialTheme.colors.secondary
          )
          if (msg.outgoing) {
            val (sym, col) = when (msg.status) {
              AirMailDeliveryStatus.SENDING -> "…" to MaterialTheme.colors.secondary
              AirMailDeliveryStatus.SENT -> "✓" to MaterialTheme.colors.secondary
              AirMailDeliveryStatus.DELIVERED -> "✓✓" to MaterialTheme.colors.secondary
              AirMailDeliveryStatus.READ -> "✓✓" to MaterialTheme.colors.primary
              AirMailDeliveryStatus.FAILED -> "!" to MaterialTheme.colors.error
            }
            Text(text = sym, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = col)
          }
        }
      }
    }

    val allReactions = (msg.myReactions + msg.peerReactions).toList()
    if (allReactions.isNotEmpty() && !msg.isDeleted) {
      Row(
        modifier = Modifier.padding(top = 3.dp, start = 4.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        allReactions.forEach { emoji ->
          val count = (if (emoji in msg.myReactions) 1 else 0) + (if (emoji in msg.peerReactions) 1 else 0)
          val mine = emoji in msg.myReactions
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(
                if (mine) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                else MaterialTheme.colors.surface
              )
              .border(0.6.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.14f), CircleShape)
              .clickable { onReactionTap(emoji) }
              .padding(horizontal = 7.dp, vertical = 2.dp)
          ) {
            Text(
              text = if (count > 1) "$emoji $count" else emoji,
              fontSize = 12.sp
            )
          }
        }
      }
    }
  }
}

@Composable
private fun AirMailChatInfoScreen(
  sessionId: String,
  summary: AirMailChatSummary?,
  onBack: () -> Unit,
  onDeleted: () -> Unit
) {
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
      IconButton(onClick = onBack) {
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
      Text(
        text = summary?.effectiveName ?: "Peer",
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold
      )
      if (!summary?.peerFullName.isNullOrBlank()) {
        Text(text = summary!!.peerFullName, fontSize = 14.sp, color = MaterialTheme.colors.secondary)
      }
      Text(text = summary?.peerEmail.orEmpty(), fontSize = 13.sp, color = MaterialTheme.colors.primary)
    }

    // Local Alias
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

    // Encryption & Safety Fingerprint
    LiquidSettingsCard(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 18.dp,
      rimWidth = 6.dp,
      backgroundColor = MaterialTheme.colors.surface
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Text("2-Tier Post-Quantum E2EE", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
        Text(
          text = "Tier 1: Double Ratchet + ${summary?.peerPq1Algo ?: "ML-KEM-1024"} + AES-256-GCM\nTier 2: ${summary?.peerPq2Algo ?: "HQC-256"} + X25519 + ChaCha20-Poly1305",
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
          Text(
            text = if (summary?.isVerified == true) "Contact Verified" else "Mark Contact Verified",
            fontSize = 14.sp
          )
          LiquidSwitch(
            checked = summary?.isVerified == true,
            onCheckedChange = { AirMailManager.setVerified(sessionId, it) }
          )
        }
      }
    }

    // Disappearing Messages (TTL)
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

    // Mute + Sync Profile
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text("Mute Notifications", fontSize = 14.5.sp)
      LiquidSwitch(
        checked = summary?.isMuted == true,
        onCheckedChange = { AirMailManager.toggleMute(sessionId) }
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

private fun formatAirMailHourMin(ms: Long): String {
  if (ms <= 0L) return ""
  return runCatching { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms)) }.getOrDefault("")
}

private fun formatAirMailShortTime(ms: Long): String {
  if (ms <= 0L) return ""
  val now = System.currentTimeMillis()
  val pattern = if (now - ms < 86_400_000L) "HH:mm" else "dd MMM"
  return runCatching { SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms)) }.getOrDefault("")
}

private fun formatTtlShort(seconds: Int): String = when {
  seconds < 60 -> "${seconds}s"
  seconds < 3600 -> "${seconds / 60}m"
  seconds < 86_400 -> "${seconds / 3600}h"
  else -> "${seconds / 86_400}d"
}
