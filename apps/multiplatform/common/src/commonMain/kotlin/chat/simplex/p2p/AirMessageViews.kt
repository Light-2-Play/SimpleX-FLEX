package chat.simplex.p2p

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.chat.*
import chat.simplex.common.views.chat.item.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LinkProtocolMode {
  SIMPLEX,
  AIR_MESSAGE
}

private val QUICK_REACTIONS = listOf("👍", "❤️", "😂", "🔥", "😮", "😢")
private val DISAPPEARING_STEPS = listOf(0, 30, 300, 3600, 86400)

private fun formatTimerLabel(seconds: Int): String = when {
  seconds <= 0 -> "Off"
  seconds < 60 -> "${seconds}s"
  seconds < 3600 -> "${seconds / 60}m"
  seconds < 86400 -> "${seconds / 3600}h"
  else -> "${seconds / 86400}d"
}

private fun insertEmojiIntoMessage(msg: ComposeMessage, emoji: String): ComposeMessage {
  val start = msg.selection.start.coerceIn(0, msg.text.length)
  val end = msg.selection.end.coerceIn(start, msg.text.length)
  val updated = msg.text.substring(0, start) + emoji + msg.text.substring(end)
  return ComposeMessage(updated, TextRange(start + emoji.length))
}

fun openAirMessageChat(chatId: String) {
  val targetModal = if (appPlatform.isDesktop) ModalManager.center else ModalManager.start
  targetModal.showCustomModal { close ->
    if (appPlatform.isAndroid) {
      BackHandler { close() }
    }
    AirMessageChatView(chatId = chatId, close = close)
  }
}

@Composable
fun AirMessageInviteTabView(
  createdChatId: String?,
  onChatCreated: (String) -> Unit,
  close: () -> Unit
) {
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  val airState by AirMessageManager.state.collectAsState()
  val primary = MaterialTheme.colors.primary

  var contactLabel by remember { mutableStateOf("") }
  var initError by remember { mutableStateOf<String?>(null) }
  var copiedNotice by remember { mutableStateOf(false) }

  val currentChat = airState.chats.firstOrNull { it.id == createdChatId }

  LaunchedEffect(createdChatId) {
    if (createdChatId == null) {
      initError = null
      runCatching {
        AirMessageManager.ensureLoaded()
        AirMessageManager.createOneTimeInvite(contactLabel)
      }.onSuccess { chat ->
        onChatCreated(chat.id)
      }.onFailure { err ->
        initError = err.stackTraceToString().lines().take(5).joinToString("\n")
      }
    }
  }

  LaunchedEffect(currentChat?.isConnected) {
    val chat = currentChat
    if (chat != null && chat.isConnected) {
      RichHaptics.perform(HapticPattern.TOGGLE_ON)
      close()
      openAirMessageChat(chat.id)
    }
  }

  if (initError != null) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Text(
        text = "AirMessage failed to initialize",
        color = MaterialTheme.colors.error,
        fontWeight = FontWeight.SemiBold
      )
      Text(
        text = initError.orEmpty(),
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colors.onSurface
      )
      Button(
        onClick = {
          initError = null
          scope.launch {
            runCatching {
              AirMessageManager.ensureLoaded()
              AirMessageManager.createOneTimeInvite(contactLabel)
            }.onSuccess { chat ->
              onChatCreated(chat.id)
            }.onFailure { err ->
              initError = err.stackTraceToString().lines().take(5).joinToString("\n")
            }
          }
        }
      ) {
        Text("Retry")
      }
    }
    return
  }

  if (currentChat == null) {
    DefaultProgressView("Creating AirMessage link...")
    return
  }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Text(
        text = "1-time AirMessage link",
        style = MaterialTheme.typography.subtitle2,
        color = primary.copy(alpha = 0.85f),
        fontWeight = FontWeight.SemiBold
      )
      AirMessageCapsuleBadge(compact = true)
    }

    OutlinedTextField(
      value = contactLabel,
      onValueChange = {
        contactLabel = it
        if (it.isNotBlank()) AirMessageManager.renameChat(currentChat.id, it)
      },
      label = { Text("Contact name (optional, auto-synced on connect)") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(16.dp)
    )

    Box(
      modifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colors.surface)
        .clickable {
          clipboard.setText(AnnotatedString(currentChat.inviteUri))
          copiedNotice = true
          RichHaptics.perform(HapticPattern.CLICK)
        }
        .padding(12.dp)
    ) {
      Text(
        text = currentChat.inviteUri,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.5.sp,
        color = MaterialTheme.colors.onSurface
      )
    }

    Text(
      text = buildString {
        append(currentChat.statusLabel)
        if (airState.localPort > 0) append(" • UDP :${airState.localPort}")
      },
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Button(
        onClick = {
          clipboard.setText(AnnotatedString(currentChat.inviteUri))
          copiedNotice = true
          RichHaptics.perform(HapticPattern.CLICK)
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50),
        colors = ButtonDefaults.buttonColors(
          backgroundColor = primary,
          contentColor = MaterialTheme.colors.onPrimary
        )
      ) {
        Text(if (copiedNotice) "Copied" else "Copy Link")
      }
      OutlinedButton(
        onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          runCatching { clipboard.shareText(currentChat.inviteUri) }
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50)
      ) {
        Text("Share", color = primary)
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedButton(
        onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          copiedNotice = false
          scope.launch {
            runCatching { AirMessageManager.createOneTimeInvite(contactLabel) }
              .onSuccess { fresh -> onChatCreated(fresh.id) }
              .onFailure { err -> initError = err.message ?: "Failed to create link" }
          }
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50)
      ) {
        Text("New Link", color = MaterialTheme.colors.secondary)
      }
      Button(
        onClick = {
          RichHaptics.perform(HapticPattern.CLICK)
          val id = currentChat.id
          close()
          openAirMessageChat(id)
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50),
        colors = ButtonDefaults.buttonColors(
          backgroundColor = primary,
          contentColor = MaterialTheme.colors.onPrimary
        ),
        elevation = null
      ) {
        Text("Open Chat", fontWeight = FontWeight.Medium)
      }
    }
  }
}

@Composable
fun rememberAirWavesPainter(): Painter {
  val vector = remember {
    ImageVector.Builder(
      name = "AirMessageWaves",
      defaultWidth = 24.dp,
      defaultHeight = 24.dp,
      viewportWidth = 24f,
      viewportHeight = 24f
    ).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        moveTo(4f, 9f)
        horizontalLineTo(14.5f)
        curveTo(16.4f, 9f, 18f, 7.6f, 18f, 5.8f)
        curveTo(18f, 4.1f, 16.5f, 3f, 15f, 3f)
        moveTo(3f, 13f)
        horizontalLineTo(18.5f)
        curveTo(20.1f, 13f, 21.5f, 14.2f, 21.5f, 15.8f)
        curveTo(21.5f, 17.4f, 20.1f, 18.6f, 18.5f, 18.6f)
        moveTo(6f, 17f)
        horizontalLineTo(13f)
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
private fun rememberPaperclipPainter(): Painter {
  val vector = remember {
    ImageVector.Builder(
      name = "AirPaperclip",
      defaultWidth = 24.dp,
      defaultHeight = 24.dp,
      viewportWidth = 24f,
      viewportHeight = 24f
    ).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        moveTo(16.5f, 6.5f)
        lineTo(8.5f, 14.5f)
        curveTo(7.4f, 15.6f, 7.4f, 17.4f, 8.5f, 18.5f)
        curveTo(9.6f, 19.6f, 11.4f, 19.6f, 12.5f, 18.5f)
        lineTo(19.5f, 11.5f)
        curveTo(21.4f, 9.6f, 21.4f, 6.4f, 19.5f, 4.5f)
        curveTo(17.6f, 2.6f, 14.4f, 2.6f, 12.5f, 4.5f)
        lineTo(5.5f, 11.5f)
        curveTo(2.8f, 14.2f, 2.8f, 18.6f, 5.5f, 21.3f)
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
fun AirMessageCapsuleBadge(
  modifier: Modifier = Modifier,
  compact: Boolean = false
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val capsuleTint = primary.copy(alpha = if (isLight) 0.16f else 0.24f)

  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(percent = 50),
    color = capsuleTint,
    border = BorderStroke(0.75.dp, primary.copy(alpha = 0.32f)),
    elevation = 0.dp
  ) {
    Row(
      modifier = Modifier.padding(
        horizontal = if (compact) 7.dp else 9.dp,
        vertical = if (compact) 2.dp else 3.dp
      ),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Icon(
        painter = rememberAirWavesPainter(),
        contentDescription = "AirMessage",
        tint = primary,
        modifier = Modifier.size(if (compact) 11.dp else 13.dp)
      )
      Text(
        text = "AirMessage",
        color = primary,
        fontSize = if (compact) 10.5.sp else 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1
      )
    }
  }
}

@Composable
fun AirMessageProtocolSelector(
  selected: LinkProtocolMode,
  onSelect: (LinkProtocolMode) -> Unit,
  modifier: Modifier = Modifier
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val containerBg = lerp(
    MaterialTheme.colors.surface,
    primary,
    if (isLight) 0.08f else 0.14f
  )

  val pillsRow: @Composable () -> Unit = {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .height(IntrinsicSize.Min)
        .padding(4.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      ProtocolSegmentPill(
        label = "SimpleX",
        selected = selected == LinkProtocolMode.SIMPLEX,
        primary = primary,
        isLight = isLight,
        modifier = Modifier.weight(1f).fillMaxHeight(),
        onClick = {
          if (selected != LinkProtocolMode.SIMPLEX) {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            onSelect(LinkProtocolMode.SIMPLEX)
          }
        }
      )
      ProtocolSegmentPill(
        label = "AirMessage",
        selected = selected == LinkProtocolMode.AIR_MESSAGE,
        primary = primary,
        isLight = isLight,
        leadingIcon = rememberAirWavesPainter(),
        modifier = Modifier.weight(1f).fillMaxHeight(),
        onClick = {
          if (selected != LinkProtocolMode.AIR_MESSAGE) {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            onSelect(LinkProtocolMode.AIR_MESSAGE)
          }
        }
      )
    }
  }

  val containerModifier = modifier
    .fillMaxWidth()
    .padding(horizontal = 16.dp, vertical = 4.dp)
    .heightIn(min = 46.dp)

  if (LocalChatBackdrop.current != null) {
    LiquidGlassSurface(
      modifier = containerModifier,
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 23.dp,
      blurRadius = 5.dp
    ) {
      pillsRow()
    }
  } else {
    Surface(
      modifier = containerModifier,
      shape = RoundedCornerShape(percent = 50),
      color = containerBg,
      border = BorderStroke(1.dp, primary.copy(alpha = 0.22f)),
      elevation = 0.dp
    ) {
      pillsRow()
    }
  }
}

@Composable
private fun ProtocolSegmentPill(
  label: String,
  selected: Boolean,
  primary: Color,
  isLight: Boolean,
  leadingIcon: Painter? = null,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  val bg by animateColorAsState(
    targetValue = if (selected) primary else Color.Transparent,
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )
  val fg by animateColorAsState(
    targetValue = if (selected) MaterialTheme.colors.onPrimary
    else MaterialTheme.colors.onSurface.copy(alpha = if (isLight) 0.72f else 0.82f),
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )
  val interactionSource = remember { MutableInteractionSource() }

  Box(
    modifier = modifier
      .clip(RoundedCornerShape(percent = 50))
      .background(bg)
      .expressivePress(interactionSource = interactionSource, targetScale = 0.96f)
      .clickable(
        interactionSource = interactionSource,
        indication = null,
        onClick = onClick
      )
      .padding(vertical = 9.dp, horizontal = 12.dp),
    contentAlignment = Alignment.Center
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      if (leadingIcon != null) {
        Icon(
          painter = leadingIcon,
          contentDescription = null,
          tint = fg,
          modifier = Modifier.size(15.dp)
        )
      }
      Text(
        text = label,
        color = fg,
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        maxLines = 1
      )
    }
  }
}

@Composable
private fun AirPeerAvatar(
  displayName: String,
  avatarData: String?,
  isConnected: Boolean,
  isConnecting: Boolean,
  sizeDp: Int = 48
) {
  val primary = MaterialTheme.colors.primary
  val initials = remember(displayName) {
    displayName.trim()
      .split(" ")
      .filter { it.isNotEmpty() }
      .take(2)
      .joinToString("") { it.first().uppercase() }
      .ifEmpty { "A" }
  }

  Box(modifier = Modifier.size(sizeDp.dp)) {
    if (!avatarData.isNullOrEmpty()) {
      ProfileImage(size = sizeDp.dp, image = avatarData)
    } else {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .clip(CircleShape)
          .background(primary.copy(alpha = 0.16f))
          .border(1.dp, primary.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = initials,
          color = primary,
          fontWeight = FontWeight.Bold,
          fontSize = (sizeDp * 0.36f).sp
        )
      }
    }

    Box(
      modifier = Modifier
        .size((sizeDp * 0.26f).coerceIn(10f, 13f).dp)
        .align(Alignment.BottomEnd)
        .clip(CircleShape)
        .background(MaterialTheme.colors.surface)
        .padding(2.dp)
        .clip(CircleShape)
        .background(
          when {
            isConnected -> Color(0xFF4CAF50)
            isConnecting -> Color(0xFFFFB300)
            else -> MaterialTheme.colors.onSurface.copy(alpha = 0.32f)
          }
        )
    )
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AirMessageChatListRow(
  chat: AirMessageChat,
  onClick: () -> Unit,
  onLongClick: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val interactionSource = remember { MutableInteractionSource() }
  val lastMsg = chat.messages.lastOrNull()
  val previewText = when {
    chat.isPeerTyping -> "typing..."
    lastMsg != null && lastMsg.isDeleted -> "Message deleted"
    lastMsg != null -> {
      val prefix = if (lastMsg.isOutgoing) "You: " else ""
      val body = when {
        lastMsg.text.isNotBlank() -> lastMsg.text
        lastMsg.attachmentKind == AirMessageManager.CHUNK_IMAGE -> "📷 Photo"
        lastMsg.attachmentKind == AirMessageManager.CHUNK_VOICE -> "🎤 Voice message"
        lastMsg.attachmentKind == AirMessageManager.CHUNK_VIDEO -> "🎬 Video"
        !lastMsg.attachmentName.isNullOrEmpty() -> "📎 ${lastMsg.attachmentName}"
        else -> ""
      }
      prefix + body
    }
    else -> chat.statusLabel
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(interactionSource = interactionSource, targetScale = 0.98f)
      .combinedClickable(
        interactionSource = interactionSource,
        indication = null,
        onClick = onClick,
        onLongClick = onLongClick
      )
      .padding(horizontal = 14.dp, vertical = 11.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    AirPeerAvatar(
      displayName = chat.displayName,
      avatarData = chat.peerAvatar,
      isConnected = chat.isConnected,
      isConnecting = chat.isConnecting,
      sizeDp = 48
    )

    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        Text(
          text = chat.displayName,
          color = MaterialTheme.colors.onSurface,
          fontWeight = FontWeight.SemiBold,
          fontSize = 15.5.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false)
        )
        AirMessageCapsuleBadge(compact = true)
      }

      Text(
        text = previewText,
        color = if (chat.isPeerTyping) primary else MaterialTheme.colors.secondary,
        fontSize = 13.5.sp,
        fontStyle = if (chat.isPeerTyping || lastMsg?.isDeleted == true) FontStyle.Italic else FontStyle.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }

    if (chat.unreadCount > 0) {
      Box(
        modifier = Modifier
          .sizeIn(minWidth = 22.dp, minHeight = 22.dp)
          .clip(CircleShape)
          .background(primary)
          .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = chat.unreadCount.toString(),
          color = MaterialTheme.colors.onPrimary,
          fontSize = 11.5.sp,
          fontWeight = FontWeight.Bold
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterialApi::class, ExperimentalFoundationApi::class)
@Composable
fun AirMessageChatView(
  chatId: String,
  close: () -> Unit
) {
  val airState by AirMessageManager.state.collectAsState()
  val chat = airState.chats.firstOrNull { it.id == chatId }
  val clipboard = LocalClipboardManager.current
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val scope = rememberCoroutineScope()
  val density = LocalDensity.current

  val backdropState = rememberChatBackdropState()
  val liquidMenuHostState = rememberLiquidMenuHostState()
  val listState = rememberLazyListState()
  val focusRequester = remember { if (appPlatform.isDesktop) FocusRequester() else null }

  val composeState = remember {
    mutableStateOf(
      ComposeState(
        useLinkPreviews = false,
        maxFileSize = AirMessageManager.MAX_ATTACHMENT_BYTES
      )
    )
  }
  val attachmentOption = rememberSaveable { mutableStateOf<AttachmentOption?>(null) }
  val attachmentBottomSheetState = rememberModalBottomSheetState(
    initialValue = ModalBottomSheetValue.Hidden,
    skipHalfExpanded = true
  )
  val recState = remember { mutableStateOf<RecordingState>(RecordingState.NotStarted) }
  val emojiPickerShown = rememberSaveable { mutableStateOf(false) }
  val baseTextStyle = MaterialTheme.typography.body1.copy(color = MaterialTheme.colors.onSurface)
  val textStyle = remember(isLight) { mutableStateOf(baseTextStyle) }
  val composeViewHeight = remember { mutableStateOf(72.dp) }

  var showMenu by remember { mutableStateOf(false) }
  var showConnectionTools by remember { mutableStateOf(false) }
  var directAddrInput by remember { mutableStateOf("") }
  var renameInput by remember(chat?.displayName) { mutableStateOf(chat?.displayName.orEmpty()) }
  var showRenameDialog by remember { mutableStateOf(false) }
  var showSearch by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }

  var replyingTo by remember { mutableStateOf<AirMessageItem?>(null) }
  var editingMsg by remember { mutableStateOf<AirMessageItem?>(null) }
  var selectedMsg by remember { mutableStateOf<AirMessageItem?>(null) }
  var fullscreenImagePath by remember { mutableStateOf<String?>(null) }

  // Native SimpleX camera / gallery / file picker hook
  AttachmentSelection(
    composeState = composeState,
    attachmentOption = attachmentOption,
    processPickedFile = { uri, text -> composeState.processPickedFile(uri, text) },
    processPickedMedia = { uris, text ->
      CoroutineScope(Dispatchers.IO).launch { composeState.processPickedMedia(uris, text) }
    }
  )

  fun clearCompose() {
    composeState.value = ComposeState(
      useLinkPreviews = false,
      maxFileSize = AirMessageManager.MAX_ATTACHMENT_BYTES
    )
    recState.value = RecordingState.NotStarted
    replyingTo = null
    editingMsg = null
  }

  fun cancelVoiceRecording() {
    RichHaptics.perform(HapticPattern.TICK)
    val filePath = recState.value.filePathNullable
      ?: (composeState.value.preview as? ComposePreview.VoicePreview)?.voice
    recState.value = RecordingState.NotStarted
    composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
    scope.launch(Dispatchers.IO) {
      runCatching { RecorderInterface.stopRecording?.invoke() }
      runCatching { AudioPlayer.stop(filePath) }
      filePath?.let { runCatching { File(it).delete() } }
    }
  }

  fun onComposeMessageChange(s: ComposeMessage) {
    val parsed = parseToMarkdown(s.text) ?: FormattedText.plain(s.text)
    composeState.value = composeState.value.copy(message = s, parsedMessage = parsed)
  }

  fun dispatchSend(ttl: Int?) {
    val activeChat = airState.chats.firstOrNull { it.id == chatId } ?: return
    if (!activeChat.isConnected) return
    val cs = composeState.value
    val text = cs.message.text.trim()
    val ttlSec = ttl ?: 0
    val editTarget = editingMsg

    if (editTarget != null) {
      if (text.isNotEmpty()) {
        RichHaptics.perform(HapticPattern.SEND_MESSAGE)
        AirMessageManager.editMessage(chatId, editTarget.id, text)
        clearCompose()
      }
      return
    }

    when (val preview = cs.preview) {
      is ComposePreview.MediaPreview -> {
        RichHaptics.perform(HapticPattern.SEND_MESSAGE)
        val items = preview.content
        clearCompose()
        scope.launch(Dispatchers.IO) {
          items.forEachIndexed { idx, item ->
            val cap = if (idx == items.lastIndex) text else ""
            when (item) {
              is UploadContent.SimpleImage -> {
                val bytes = runCatching { resizeImageFileToDataSize(item.uri, 512_000L) }.getOrNull()
                  ?: runCatching { item.uri.inputStream()?.use { it.toByteArray() } }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                  val name = getFileName(item.uri) ?: "photo_${System.currentTimeMillis()}.jpg"
                  AirMessageManager.sendBinaryAttachment(
                    chatId = chatId,
                    kind = AirMessageManager.CHUNK_IMAGE,
                    fileName = name,
                    mimeType = "image/jpeg",
                    bytes = bytes,
                    caption = cap,
                    ttlSeconds = ttlSec
                  )
                }
              }
              is UploadContent.AnimatedImage -> {
                val bytes = runCatching { item.uri.inputStream()?.use { it.toByteArray() } }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                  val name = getFileName(item.uri) ?: "anim_${System.currentTimeMillis()}.gif"
                  AirMessageManager.sendBinaryAttachment(
                    chatId = chatId,
                    kind = AirMessageManager.CHUNK_IMAGE,
                    fileName = name,
                    mimeType = "image/gif",
                    bytes = bytes,
                    caption = cap,
                    ttlSeconds = ttlSec
                  )
                }
              }
              is UploadContent.Video -> {
                val bytes = runCatching { item.uri.inputStream()?.use { it.toByteArray() } }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                  val name = getFileName(item.uri) ?: "video_${System.currentTimeMillis()}.mp4"
                  AirMessageManager.sendBinaryAttachment(
                    chatId = chatId,
                    kind = AirMessageManager.CHUNK_VIDEO,
                    fileName = name,
                    mimeType = "video/mp4",
                    bytes = bytes,
                    caption = cap,
                    durationMs = item.duration * 1000,
                    ttlSeconds = ttlSec
                  )
                }
              }
            }
          }
        }
      }

      is ComposePreview.VoicePreview -> {
        RichHaptics.perform(HapticPattern.SEND_MESSAGE)
        val voicePath = preview.voice
        val durationMs = preview.durationMs
        clearCompose()
        scope.launch(Dispatchers.IO) {
          runCatching { RecorderInterface.stopRecording?.invoke() }
          runCatching { AudioPlayer.stop(voicePath) }
          val f = File(voicePath)
          val bytes = runCatching { f.readBytes() }.getOrNull()
          if (bytes != null && bytes.isNotEmpty()) {
            AirMessageManager.sendBinaryAttachment(
              chatId = chatId,
              kind = AirMessageManager.CHUNK_VOICE,
              fileName = f.name,
              mimeType = "audio/mp4",
              bytes = bytes,
              caption = text,
              durationMs = durationMs,
              ttlSeconds = ttlSec
            )
          }
          runCatching { f.delete() }
        }
      }

      is ComposePreview.FilePreview -> {
        RichHaptics.perform(HapticPattern.SEND_MESSAGE)
        val fileUri = preview.uri
        val fileName = preview.fileName
        clearCompose()
        scope.launch(Dispatchers.IO) {
          val bytes = runCatching { fileUri.inputStream()?.use { it.toByteArray() } }.getOrNull()
          if (bytes != null && bytes.isNotEmpty()) {
            AirMessageManager.sendBinaryAttachment(
              chatId = chatId,
              kind = AirMessageManager.CHUNK_FILE,
              fileName = fileName,
              mimeType = "application/octet-stream",
              bytes = bytes,
              caption = text,
              ttlSeconds = ttlSec
            )
          }
        }
      }

      else -> {
        if (text.isNotEmpty()) {
          RichHaptics.perform(HapticPattern.SEND_MESSAGE)
          val replyId = replyingTo?.id
          clearCompose()
          AirMessageManager.sendMessage(chatId, text, replyToId = replyId, ttlSeconds = ttlSec)
        }
      }
    }
  }

  // Sync voice recording progress into ComposeState.preview just like ComposeView
  LaunchedEffect(Unit) {
    snapshotFlow { recState.value }
      .distinctUntilChanged()
      .collect { st ->
        when (st) {
          is RecordingState.Started -> {
            chatModel.filesToDelete.add(File(st.filePath))
            composeState.value = composeState.value.copy(
              preview = ComposePreview.VoicePreview(st.filePath, st.progressMs, false)
            )
          }
          is RecordingState.Finished -> {
            if (st.durationMs > 300) {
              chatModel.filesToDelete.add(File(st.filePath))
              composeState.value = composeState.value.copy(
                preview = ComposePreview.VoicePreview(st.filePath, st.durationMs, true)
              )
            } else {
              cancelVoiceRecording()
            }
          }
          is RecordingState.NotStarted -> {}
        }
      }
  }

  DisposableEffect(chatId) {
    AirMessageManager.setOpenChat(chatId)
    onDispose {
      runCatching { AudioPlayer.stop() }
      AirMessageManager.sendTyping(chatId, false)
      AirMessageManager.setOpenChat(null)
    }
  }

  LaunchedEffect(composeState.value.message.text, chat?.isConnected) {
    if (chat?.isConnected == true && composeState.value.message.text.isNotBlank() && editingMsg == null) {
      AirMessageManager.sendTyping(chatId, true)
      delay(3_000L)
      AirMessageManager.sendTyping(chatId, false)
    }
  }

  if (chat == null) {
    LaunchedEffect(Unit) { close() }
    return
  }

  val visibleMessages = remember(chat.messages, searchQuery, showSearch) {
    val q = searchQuery.trim()
    if (!showSearch || q.isEmpty()) chat.messages
    else chat.messages.filter {
      !it.isDeleted && (
        it.text.contains(q, ignoreCase = true) ||
          it.attachmentName?.contains(q, ignoreCase = true) == true
      )
    }
  }

  val composeBarTint = remember(isLight, primary) {
    if (isLight) {
      lerp(lerp(Color(0xFFF3FAFF), primary, 0.12f), Color.Black, 0.11f).copy(alpha = 0.27f)
    } else {
      lerp(lerp(Color(0xFF0A141C), primary, 0.16f), Color.Black, 0.11f).copy(alpha = 0.35f)
    }
  }

  CompositionLocalProvider(
    LocalChatBackdrop provides backdropState,
    LocalLiquidMenuHost provides liquidMenuHostState
  ) {
    ModalBottomSheetLayout(
      scrimColor = Color.Black.copy(alpha = 0.16f),
      sheetElevation = 0.dp,
      sheetBackgroundColor = Color.Transparent,
      sheetContentColor = MaterialTheme.colors.onSurface,
      sheetState = attachmentBottomSheetState,
      sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
      sheetContent = {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight()
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
          LiquidGlassSurface(
            modifier = Modifier
              .fillMaxWidth()
              .wrapContentHeight(),
            shape = RoundedCornerShape(28.dp),
            cornerRadius = 28.dp,
            blurRadius = 6.dp
          ) {
            ChooseAttachmentView(
              attachmentOption = attachmentOption,
              hide = { scope.launch { attachmentBottomSheetState.hide() } }
            )
          }
        }
      }
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(MaterialTheme.colors.background)
      ) {
        // 1. Messages list with native SimpleX theme wallpaper & Liquid Glass backdrop capture
        Box(
          modifier = Modifier
            .fillMaxSize()
            .captureChatBackdrop(backdropState)
            .chatViewBackgroundModifier(
              colors = MaterialTheme.colors,
              wallpaper = MaterialTheme.wallpaper,
              backgroundGraphicsLayerSize = null,
              backgroundGraphicsLayer = null,
              drawWallpaper = true,
              drawWallpaperImage = true
            )
        ) {
          if (visibleMessages.isEmpty()) {
            Column(
              modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 28.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              AirPeerAvatar(
                displayName = chat.displayName,
                avatarData = chat.peerAvatar,
                isConnected = chat.isConnected,
                isConnecting = chat.isConnecting,
                sizeDp = 64
              )
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Text(
                  text = chat.displayName,
                  color = MaterialTheme.colors.onSurface,
                  fontWeight = FontWeight.Bold,
                  fontSize = 18.sp
                )
                AirMessageCapsuleBadge(compact = true)
              }
              if (chat.peerFullName.isNotBlank()) {
                Text(
                  text = chat.peerFullName,
                  color = MaterialTheme.colors.secondary,
                  fontSize = 13.5.sp
                )
              }
              Text(
                text = if (showSearch && searchQuery.isNotBlank()) "No matching messages"
                else if (chat.isConnected) "PQE channel is active" else chat.statusLabel,
                color = MaterialTheme.colors.onSurface,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
              )
              if (!showSearch) {
                Text(
                  text = "End-to-end encrypted with ML-KEM-768 + X25519 + ChaCha20-Poly1305 directly between devices.",
                  color = MaterialTheme.colors.secondary,
                  fontSize = 13.sp,
                  textAlign = TextAlign.Center
                )
                if (!chat.isConnected) {
                  Button(
                    onClick = {
                      RichHaptics.perform(HapticPattern.CLICK)
                      AirMessageManager.reconnectChat(chat.id)
                    },
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.buttonColors(
                      backgroundColor = primary,
                      contentColor = MaterialTheme.colors.onPrimary
                    )
                  ) {
                    Text(if (chat.isHost) "Refresh Beacon" else "Reconnect via DHT")
                  }
                }
              }
            }
          } else {
            LazyColumn(
              state = listState,
              modifier = Modifier
                .fillMaxSize()
                .imePadding(),
              reverseLayout = true,
              contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = if (showSearch) 128.dp else 110.dp,
                bottom = composeViewHeight.value + 16.dp
              ),
              verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              items(visibleMessages.asReversed(), key = { it.id }) { msg ->
                AirMessageBubble(
                  msg = msg,
                  onLongPress = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    selectedMsg = msg
                  },
                  onReactionTap = { emoji ->
                    RichHaptics.perform(HapticPattern.TICK)
                    AirMessageManager.toggleReaction(chat.id, msg.id, emoji)
                  },
                  onRetryTap = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    AirMessageManager.retryMessage(chat.id, msg.id)
                  },
                  onImageTap = { path -> fullscreenImagePath = path }
                )
              }
            }
          }
        }

        // Scroll-to-bottom floating Liquid Glass pill
        if (listState.firstVisibleItemIndex > 0) {
          LiquidGlassSurface(
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .navigationBarsPadding()
              .imePadding()
              .padding(end = 14.dp, bottom = composeViewHeight.value + 12.dp)
              .size(44.dp)
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                scope.launch { listState.animateScrollToItem(0) }
              },
            shape = CircleShape,
            cornerRadius = 22.dp,
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = painterResource(MR.images.ic_keyboard_arrow_down),
              contentDescription = "Scroll to bottom",
              tint = primary
            )
          }
        }

        // 2. Floating Liquid Glass top bar (matching ChatInfoToolbar)
        Column(
          modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          if (showSearch) {
            LiquidGlassSurface(
              modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
              shape = RoundedCornerShape(percent = 50),
              cornerRadius = 25.dp
            ) {
              Row(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
               NavigationButtonBack(onButtonClicked = {
                  searchQuery = ""
                 showSearch = false
               })

                Box(
                  modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                  contentAlignment = Alignment.CenterStart
                ) {
                  if (searchQuery.isEmpty()) {
                    Text(
                      text = "Search messages...",
                      color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
                      fontSize = 15.sp
                    )
                  }
                  BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.body1.copy(
                      color = MaterialTheme.colors.onSurface,
                      fontSize = 15.sp
                    ),
                    cursorBrush = SolidColor(primary),
                    modifier = Modifier.fillMaxWidth()
                  )
                }
                if (searchQuery.isNotEmpty()) {
                  IconButton(onClick = { searchQuery = "" }) {
                    Icon(painterResource(MR.images.ic_close), contentDescription = "Clear", tint = primary)
                  }
                }
              }
            }
          } else {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              LiquidGlassSurface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                cornerRadius = 24.dp,
                contentAlignment = Alignment.Center
              ) {
                NavigationButtonBack(onButtonClicked = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  close()
                })
              }

              LiquidGlassSurface(
                modifier = Modifier
                  .weight(1f)
                  .height(48.dp)
                  .clickable {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showConnectionTools = !showConnectionTools
                  },
                shape = RoundedCornerShape(24.dp),
                cornerRadius = 24.dp,
                contentAlignment = Alignment.CenterStart
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                  AirPeerAvatar(
                    displayName = chat.displayName,
                    avatarData = chat.peerAvatar,
                    isConnected = chat.isConnected,
                    isConnecting = chat.isConnecting,
                    sizeDp = 34
                  )
                  Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                  ) {
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                      Text(
                        text = chat.displayName,
                        color = MaterialTheme.colors.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                      )
                      AirMessageCapsuleBadge(compact = true)
                    }
                    val subtitle = when {
                      chat.isPeerTyping -> "typing..."
                      chat.disappearingSeconds > 0 && chat.isConnected ->
                        "PQE • timer ${formatTimerLabel(chat.disappearingSeconds)}"
                      chat.peerFullName.isNotBlank() && chat.isConnected -> chat.peerFullName
                      else -> chat.statusLabel
                    }
                    Text(
                      text = subtitle,
                      color = when {
                        chat.isPeerTyping -> primary
                        chat.isConnected -> Color(0xFF4CAF50)
                        else -> MaterialTheme.colors.secondary
                      },
                      fontSize = 11.5.sp,
                      fontStyle = if (chat.isPeerTyping) FontStyle.Italic else FontStyle.Normal,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis
                    )
                  }
                }
              }

              LiquidGlassSurface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                cornerRadius = 24.dp,
                contentAlignment = Alignment.Center
              ) {
                IconButton(onClick = { showMenu = true }) {
                  Icon(MoreVertFilled, contentDescription = "More", tint = primary)
                }
              }
            }
          }

          if (showConnectionTools) {
            LiquidGlassSurface(
              modifier = Modifier.fillMaxWidth(),
              shape = RoundedCornerShape(22.dp),
              cornerRadius = 22.dp,
              blurRadius = 6.dp
            ) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
              ) {
                Text(
                  text = chat.displayName + (if (chat.peerFullName.isNotBlank()) " (${chat.peerFullName})" else ""),
                  fontWeight = FontWeight.SemiBold,
                  fontSize = 14.sp,
                  color = MaterialTheme.colors.onSurface
                )
                Text(
                  text = buildString {
                    append("AirMessage PQE • ")
                    append(if (chat.isConnected) "Connected" else "Offline")
                    if (airState.localPort > 0) append(" • UDP :${airState.localPort}")
                  },
                  fontSize = 12.sp,
                  color = MaterialTheme.colors.secondary
                )

                if (!chat.isHost) {
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                  ) {
                    OutlinedTextField(
                      value = directAddrInput,
                      onValueChange = { directAddrInput = it },
                      placeholder = { Text("LAN IP:PORT (optional)", fontSize = 12.sp) },
                      singleLine = true,
                      modifier = Modifier.weight(1f)
                    )
                    Button(
                      onClick = {
                        RichHaptics.perform(HapticPattern.CLICK)
                        AirMessageManager.reconnectChat(chat.id, directAddrInput)
                        showConnectionTools = false
                      },
                      shape = RoundedCornerShape(percent = 50),
                      colors = ButtonDefaults.buttonColors(
                        backgroundColor = primary,
                        contentColor = MaterialTheme.colors.onPrimary
                      )
                    ) {
                      Text("Connect")
                    }
                  }
                } else {
                  Button(
                    onClick = {
                      RichHaptics.perform(HapticPattern.CLICK)
                      AirMessageManager.reconnectChat(chat.id)
                      showConnectionTools = false
                    },
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.buttonColors(
                      backgroundColor = primary,
                      contentColor = MaterialTheme.colors.onPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                  ) {
                    Text("Refresh Beacon & Punch NAT")
                  }
                }
              }
            }
          }
        }

        // Top-right LiquidGlassDropdownMenu
        Box(
          Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .wrapContentSize(Alignment.TopEnd)
        ) {
          val menuWidth = remember { mutableStateOf(240.dp) }
          LiquidGlassDropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
            modifier = Modifier.onSizeChanged {
              with(density) { menuWidth.value = it.width.toDp().coerceAtLeast(240.dp) }
            },
            offset = DpOffset(-menuWidth.value, 58.dp)
          ) {
                        ItemAction("Search", painterResource(MR.images.ic_search), onClick = {
              showMenu = false
              showSearch = true
            })
            ItemAction(
              "Disappearing: ${formatTimerLabel(chat.disappearingSeconds)}",
              painterResource(MR.images.ic_link),
              onClick = {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                val curIdx = DISAPPEARING_STEPS.indexOf(chat.disappearingSeconds).coerceAtLeast(0)
                val nextSecs = DISAPPEARING_STEPS[(curIdx + 1) % DISAPPEARING_STEPS.size]
                AirMessageManager.setDisappearingTimer(chat.id, nextSecs)
              }
            )
            ItemAction("Sync my profile", rememberAirWavesPainter(), onClick = {
              showMenu = false
              AirMessageManager.syncLocalProfile(chat.id)
            })
            ItemAction("Connection & LAN", painterResource(MR.images.ic_link), onClick = {
              showMenu = false
              showConnectionTools = !showConnectionTools
            })
            ItemAction("Copy invite link", painterResource(MR.images.ic_link), onClick = {
              showMenu = false
              clipboard.setText(AnnotatedString(chat.inviteUri))
            })
            ItemAction("Rename contact", painterResource(MR.images.ic_edit_filled), onClick = {
              showMenu = false
              showRenameDialog = true
            })
            ItemAction("Clear history", painterResource(MR.images.ic_delete), onClick = {
              showMenu = false
              AlertManager.shared.showAlertMsg(
                title = "Clear history?",
                text = "Delete all messages in this AirMessage chat locally?",
                onConfirm = { AirMessageManager.clearHistory(chat.id) }
              )
            })
            ItemAction(
              "Delete chat",
              painterResource(MR.images.ic_delete),
              color = MaterialTheme.colors.error,
              onClick = {
                showMenu = false
                AlertManager.shared.showAlertMsg(
                  title = "Delete AirMessage chat?",
                  text = "This removes local AirMessage history and keys for ${chat.displayName}.",
                  onConfirm = {
                    AirMessageManager.deleteChat(chat.id)
                    close()
                 }
                )
              }
            )
          } // закрывает LiquidGlassDropdownMenu
        }   // закрывае
        // 3. Native SimpleX Liquid Glass Composer (Attachments + Emoji + Voice + SendMsgView)
        val imeInsets = WindowInsets.ime
        Column(
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .onSizeChanged {
              backdropState.notifyImeInsetPx(imeInsets.getBottom(density))
              val newH = with(density) { it.height.toDp() }
              if (composeViewHeight.value != newH) composeViewHeight.value = newH
            }
            .imePadding()
            .navigationBarsPadding()
        ) {
          val bannerTitle = when {
            editingMsg != null -> "Editing message"
            replyingTo != null -> "Reply to ${if (replyingTo!!.isOutgoing) "You" else chat.displayName}"
            else -> null
          }
          val bannerBody = editingMsg?.text
            ?: replyingTo?.let { it.text.ifBlank { it.attachmentName ?: "Attachment" } }
          val hasPreview = composeState.value.preview !is ComposePreview.NoPreview

          if ((bannerTitle != null && bannerBody != null) || hasPreview) {
            LiquidGlassSurface(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 3.dp),
              shape = RoundedCornerShape(24.dp),
              cornerRadius = 24.dp
            ) {
              Column {
                if (bannerTitle != null && bannerBody != null) {
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                  ) {
                    Box(
                      modifier = Modifier
                        .width(3.dp)
                        .height(30.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(primary)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                      Text(bannerTitle, color = primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                      Text(
                        text = bannerBody,
                        color = MaterialTheme.colors.onSurface.copy(alpha = 0.78f),
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                      )
                    }
                    IconButton(
                      onClick = {
                        replyingTo = null
                        if (editingMsg != null) {
                          editingMsg = null
                          onComposeMessageChange(ComposeMessage(""))
                        }
                      },
                      modifier = Modifier.size(28.dp)
                    ) {
                      Icon(
                        painterResource(MR.images.ic_close),
                        contentDescription = "Cancel",
                        tint = MaterialTheme.colors.secondary,
                        modifier = Modifier.size(18.dp)
                      )
                    }
                  }
                }

                when (val preview = composeState.value.preview) {
                  is ComposePreview.MediaPreview -> ComposeImageView(
                    preview,
                    {
                      RichHaptics.perform(HapticPattern.TICK)
                      composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
                    },
                    cancelEnabled = !composeState.value.inProgress
                  )
                  is ComposePreview.VoicePreview -> ComposeVoiceView(
                    preview.voice,
                    preview.durationMs,
                    preview.finished,
                    cancelEnabled = !composeState.value.inProgress,
                    ::cancelVoiceRecording
                  )
                  is ComposePreview.FilePreview -> ComposeFileView(
                    preview.fileName,
                    {
                      RichHaptics.perform(HapticPattern.TICK)
                      composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
                    },
                    cancelEnabled = !composeState.value.inProgress
                  )
                  else -> {}
                }
              }
            }
          }

          LiquidGlassSurface(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 8.dp, vertical = 3.dp)
              .defaultMinSize(minHeight = 52.dp),
            shape = RoundedCornerShape(28.dp),
            cornerRadius = 28.dp,
            tintColor = composeBarTint,
            contentColor = MaterialTheme.colors.onSurface
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(end = 8.dp),
              verticalAlignment = Alignment.Bottom
            ) {
              Row(
                modifier = Modifier.padding(
                  start = 3.dp,
                  end = 1.dp,
                  bottom = if (appPlatform.isAndroid) 2.sp.toDp() else 5.sp.toDp() * fontSizeSqrtMultiplier
                ),
                horizontalArrangement = Arrangement.spacedBy((-8).dp)
              ) {
                val attachEnabled = chat.isConnected && editingMsg == null && !composeState.value.attachmentDisabled
                IconButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    scope.launch { attachmentBottomSheetState.show() }
                  },
                  enabled = attachEnabled
                ) {
                  Icon(
                    painter = rememberPaperclipPainter(),
                    contentDescription = "Attach",
                    tint = if (attachEnabled) primary else MaterialTheme.colors.secondary,
                    modifier = Modifier.size(22.dp)
                  )
                }

                val emojiEnabled = chat.isConnected && composeState.value.preview !is ComposePreview.VoicePreview
                ComposeEmojiButton(emojiPickerShown, emojiEnabled) { emoji ->
                  onComposeMessageChange(insertEmojiIntoMessage(composeState.value.message, emoji))
                }
              }

              Box(Modifier.weight(1f)) {
                SendMsgView(
                  composeState,
                  showVoiceRecordIcon = editingMsg == null,
                  recState,
                  true,
                  liveMessageAlertShown = chatModel.controller.appPrefs.liveMessageAlertShown,
                  sendMsgEnabled = chat.isConnected,
                userCantSendReason = if (chat.isConnected) null else ("Waiting for AirMessage PQE..." to null),
                  sendButtonEnabled = chat.isConnected,
                  sendToConnect = null,
                  hideSendButton = false,
                  nextConnect = false,
                  needToAllowVoiceToContact = false,
                  allowedVoiceByPrefs = true,
                  allowVoiceToContact = {},
                  sendButtonColor = primary,
                  timedMessageAllowed = true,
                  showSign = false,
                  signMessageAlertShown = chatModel.controller.appPrefs.signMessageAlertShown,
                  customDisappearingMessageTimePref = chatModel.controller.appPrefs.customDisappearingMessageTime,
                  placeholder = if (chat.isConnected) "AirMessage..." else "Waiting for PQE connection...",
                  sendMessage = { ttl -> dispatchSend(ttl) },
                  sendSignedMessage = { dispatchSend(null) },
                  sendLiveMessage = null,
                  updateLiveMessage = {},
                  cancelLiveMessage = {},
                  editPrevMessage = {
                    if (editingMsg == null && composeState.value.message.text.isEmpty()) {
                      val lastOwn = chat.messages.lastOrNull { it.isOutgoing && !it.isDeleted && it.text.isNotBlank() }
                      if (lastOwn != null) {
                        replyingTo = null
                        editingMsg = lastOwn
                        onComposeMessageChange(ComposeMessage(lastOwn.text))
                      }
                    }
                  },
                  onFilesPasted = { uris -> composeState.onFilesAttached(uris) },
                  onMessageChange = ::onComposeMessageChange,
                  textStyle = textStyle,
                  focusRequester = focusRequester
                )
              }
            }
          }
        }

        // 4. Fullscreen photo viewer
        val imgPath = fullscreenImagePath
        if (imgPath != null) {
          AirFullscreenImageOverlay(
            path = imgPath,
            onDismiss = { fullscreenImagePath = null }
          )
        }

        // 5. Message context menu (Reactions, Reply, Copy, Edit, Retry, Delete)
        val activeMsg = selectedMsg
        if (activeMsg != null) {
          AlertDialog(
            onDismissRequest = { selectedMsg = null },
            title = {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
              ) {
                QUICK_REACTIONS.forEach { emoji ->
                  Text(
                    text = emoji,
                    fontSize = 22.sp,
                    modifier = Modifier
                      .clip(CircleShape)
                      .clickable {
                        RichHaptics.perform(HapticPattern.TICK)
                        AirMessageManager.toggleReaction(chat.id, activeMsg.id, emoji)
                        selectedMsg = null
                      }
                      .padding(4.dp)
                  )
                }
              }
            },
            text = {
              Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!activeMsg.isDeleted) {
                  TextButton(
                    onClick = {
                      editingMsg = null
                      replyingTo = activeMsg
                      selectedMsg = null
                    },
                    modifier = Modifier.fillMaxWidth()
                  ) { Text("Reply", modifier = Modifier.fillMaxWidth()) }

                  if (activeMsg.text.isNotBlank()) {
                    TextButton(
                      onClick = {
                        clipboard.setText(AnnotatedString(activeMsg.text))
                        selectedMsg = null
                      },
                      modifier = Modifier.fillMaxWidth()
                    ) { Text("Copy text", modifier = Modifier.fillMaxWidth()) }
                  }

                  if (activeMsg.isOutgoing && activeMsg.text.isNotBlank()) {
                    TextButton(
                      onClick = {
                        replyingTo = null
                        editingMsg = activeMsg
                        onComposeMessageChange(ComposeMessage(activeMsg.text))
                        selectedMsg = null
                      },
                      modifier = Modifier.fillMaxWidth()
                    ) { Text("Edit message", modifier = Modifier.fillMaxWidth()) }
                  }

                  if (activeMsg.isOutgoing && activeMsg.status == AirDeliveryStatus.FAILED) {
                    TextButton(
                      onClick = {
                        AirMessageManager.retryMessage(chat.id, activeMsg.id)
                        selectedMsg = null
                      },
                      modifier = Modifier.fillMaxWidth()
                    ) { Text("Retry sending", modifier = Modifier.fillMaxWidth()) }
                  }

                  TextButton(
                    onClick = {
                      AirMessageManager.deleteMessage(chat.id, activeMsg.id, forEveryone = true)
                      selectedMsg = null
                    },
                    modifier = Modifier.fillMaxWidth()
                  ) {
                    Text(
                      "Delete for everyone",
                      color = MaterialTheme.colors.error,
                      modifier = Modifier.fillMaxWidth()
                    )
                  }
                }

                TextButton(
                  onClick = {
                    AirMessageManager.deleteMessage(chat.id, activeMsg.id, forEveryone = false)
                    selectedMsg = null
                  },
                  modifier = Modifier.fillMaxWidth()
                ) {
                  Text(
                    "Delete locally",
                    color = MaterialTheme.colors.secondary,
                    modifier = Modifier.fillMaxWidth()
                  )
                }
              }
            },
            confirmButton = {
              TextButton(onClick = { selectedMsg = null }) { Text("Close") }
            }
          )
        }

        if (showRenameDialog) {
          AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Rename AirMessage Contact") },
            text = {
              OutlinedTextField(
                value = renameInput,
                onValueChange = { renameInput = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
              )
            },
            confirmButton = {
              TextButton(onClick = {
                AirMessageManager.renameChat(chat.id, renameInput)
                showRenameDialog = false
              }) { Text("Save") }
            },
            dismissButton = {
              TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            }
          )
        }

        LiquidMenuOverlay(liquidMenuHostState)
      }
    }
  }
}

@Composable
private fun AirFullscreenImageOverlay(
  path: String,
  onDismiss: () -> Unit
) {
  var bitmap by remember(path) { mutableStateOf<ImageBitmap?>(null) }
  LaunchedEffect(path) {
    bitmap = withContext(Dispatchers.IO) {
      runCatching {
        val bytes = File(path).readBytes()
        getBitmapFromByteArray(bytes, withAlertOnException = false)
      }.getOrNull()
    }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.92f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onDismiss
      )
  ) {
    val img = bitmap
    if (img != null) {
      Image(
        bitmap = img,
        contentDescription = "Photo",
        contentScale = ContentScale.Fit,
        modifier = Modifier
          .fillMaxSize()
          .padding(16.dp)
      )
    } else {
      CircularProgressIndicator(
        modifier = Modifier.align(Alignment.Center),
        color = Color.White
      )
    }

    IconButton(
      onClick = onDismiss,
      modifier = Modifier
        .align(Alignment.TopEnd)
        .statusBarsPadding()
        .padding(12.dp)
    ) {
      Icon(
        painter = painterResource(MR.images.ic_close),
        contentDescription = "Close",
        tint = Color.White
      )
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AirMessageBubble(
  msg: AirMessageItem,
  onLongPress: () -> Unit,
  onReactionTap: (String) -> Unit,
  onRetryTap: () -> Unit,
  onImageTap: (String) -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val bg = if (msg.isOutgoing) MaterialTheme.appColors.sentMessage else MaterialTheme.appColors.receivedMessage
  val timeText = remember(msg.timestampMs) {
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(msg.timestampMs))
  }
  val bubbleShape = RoundedCornerShape(
    topStart = 18.dp,
    topEnd = 18.dp,
    bottomStart = if (msg.isOutgoing) 18.dp else 5.dp,
    bottomEnd = if (msg.isOutgoing) 5.dp else 18.dp
  )

  val allReactions = remember(msg.myReactions, msg.peerReactions) {
    val map = LinkedHashMap<String, Int>()
    msg.myReactions.forEach { map[it] = (map[it] ?: 0) + 1 }
    msg.peerReactions.forEach { map[it] = (map[it] ?: 0) + 1 }
    map
  }

  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = if (msg.isOutgoing) Alignment.End else Alignment.Start
  ) {
    Surface(
      shape = bubbleShape,
      color = bg,
      elevation = 0.dp,
      modifier = Modifier
        .widthIn(max = 304.dp)
        .clip(bubbleShape)
        .combinedClickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {
            if (msg.isOutgoing && msg.status == AirDeliveryStatus.FAILED) onRetryTap()
          },
          onLongClick = onLongPress
        )
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
      ) {
        if (!msg.isDeleted && !msg.replyToText.isNullOrEmpty()) {
          Row(
            modifier = Modifier
              .clip(RoundedCornerShape(8.dp))
              .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
              .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Box(
              modifier = Modifier
                .width(2.5.dp)
                .height(26.dp)
                .background(primary)
            )
            Column {
              Text(
                text = msg.replyToSender ?: "Reply",
                color = primary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
              )
              Text(
                text = msg.replyToText,
                color = MaterialTheme.colors.onSurface.copy(alpha = 0.78f),
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
              )
            }
          }
        }

        if (msg.isDeleted) {
          Text(
            text = "Message deleted",
            color = MaterialTheme.colors.secondary,
            fontSize = 14.sp,
            fontStyle = FontStyle.Italic
          )
        } else {
          val attPath = msg.attachmentPath
          when (msg.attachmentKind) {
            AirMessageManager.CHUNK_IMAGE -> {
              if (!attPath.isNullOrEmpty()) {
                var imgBitmap by remember(attPath) { mutableStateOf<ImageBitmap?>(null) }
                LaunchedEffect(attPath) {
                  imgBitmap = withContext(Dispatchers.IO) {
                    runCatching {
                      val bytes = File(attPath).readBytes()
                      getBitmapFromByteArray(bytes, withAlertOnException = false)
                    }.getOrNull()
                  }
                }
                val bmp = imgBitmap
                if (bmp != null) {
                  Image(
                    bitmap = bmp,
                    contentDescription = msg.attachmentName ?: "Photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                      .fillMaxWidth()
                      .heightIn(min = 120.dp, max = 240.dp)
                      .clip(RoundedCornerShape(12.dp))
                      .clickable { onImageTap(attPath) }
                  )
                } else {
                  Text(
                    text = "📷 ${msg.attachmentName ?: "Photo"}",
                    color = primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                  )
                }
              }
            }

            AirMessageManager.CHUNK_VOICE -> {
              if (!attPath.isNullOrEmpty() && File(attPath).exists()) {
                ComposeVoiceView(
                  attPath,
                  msg.attachmentDurationMs.coerceAtLeast(1000),
                  true,
                  cancelEnabled = false,
                  {}
                )
              } else {
                Text(
                  text = "🎤 Voice message",
                  color = primary,
                  fontSize = 13.5.sp,
                  fontWeight = FontWeight.Medium
                )
              }
            }

            AirMessageManager.CHUNK_VIDEO, AirMessageManager.CHUNK_FILE -> {
              val sizeText = remember(attPath) {
                attPath?.let { p ->
                  val len = runCatching { File(p).length() }.getOrDefault(0L)
                  if (len > 0L) formatBytes(len) else null
                }
              }
              Row(
                modifier = Modifier
                  .clip(RoundedCornerShape(10.dp))
                  .background(MaterialTheme.colors.onSurface.copy(alpha = 0.07f))
                  .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Icon(
                  painter = painterResource(
                    if (msg.attachmentKind == AirMessageManager.CHUNK_VIDEO) MR.images.ic_videocam
                    else MR.images.ic_draft
                  ),
                  contentDescription = null,
                  tint = primary,
                  modifier = Modifier.size(20.dp)
                )
                Column {
                  Text(
                    text = msg.attachmentName ?: "File",
                    color = MaterialTheme.colors.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                  if (sizeText != null) {
                    Text(
                      text = sizeText,
                      color = MaterialTheme.colors.secondary,
                      fontSize = 11.sp
                    )
                  }
                }
              }
            }
          }

          if (msg.text.isNotBlank()) {
            Text(
              text = msg.text,
              color = MaterialTheme.colors.onSurface,
              fontSize = 15.sp
            )
          }
        }

        Row(
          modifier = Modifier.align(Alignment.End),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
          if (msg.ttlSeconds > 0 && !msg.isDeleted) {
            Text(
              text = "⏱ ${formatTimerLabel(msg.ttlSeconds)}",
              color = primary.copy(alpha = 0.85f),
              fontSize = 10.5.sp
            )
          }
          if (msg.editedAtMs != null && !msg.isDeleted) {
            Text(
              text = "edited",
              color = MaterialTheme.colors.secondary,
              fontSize = 10.5.sp,
              fontStyle = FontStyle.Italic
            )
          }
          Text(
            text = timeText,
            color = MaterialTheme.colors.secondary,
            fontSize = 10.5.sp
          )
          if (msg.isOutgoing) {
            val (statusGlyph, statusColor) = when (msg.status) {
              AirDeliveryStatus.SENDING -> "⏱" to MaterialTheme.colors.secondary
              AirDeliveryStatus.DELIVERED -> "✓" to MaterialTheme.colors.secondary
              AirDeliveryStatus.READ -> "✓✓" to primary
              AirDeliveryStatus.FAILED -> "!" to MaterialTheme.colors.error
            }
            Text(
              text = statusGlyph,
              color = statusColor,
              fontSize = 11.sp,
              fontWeight = FontWeight.Bold
            )
          }
        }
      }
    }

    if (allReactions.isNotEmpty() && !msg.isDeleted) {
      Row(
        modifier = Modifier.padding(top = 3.dp, start = 6.dp, end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        allReactions.forEach { (emoji, count) ->
          val isMine = emoji in msg.myReactions
          Surface(
            shape = RoundedCornerShape(percent = 50),
            color = if (isMine) primary.copy(alpha = 0.22f) else MaterialTheme.colors.surface,
            border = BorderStroke(
              0.75.dp,
              if (isMine) primary.copy(alpha = 0.5f) else MaterialTheme.colors.onSurface.copy(alpha = 0.14f)
            ),
            elevation = 0.dp,
            modifier = Modifier.clickable { onReactionTap(emoji) }
          ) {
            Text(
              text = if (count > 1) "$emoji $count" else emoji,
              fontSize = 12.sp,
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
          }
        }
      }
    }
  }
}
