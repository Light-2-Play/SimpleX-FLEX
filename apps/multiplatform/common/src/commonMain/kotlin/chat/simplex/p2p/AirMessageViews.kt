package chat.simplex.p2p

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.ai.*
import chat.simplex.common.views.chat.*
import chat.simplex.common.views.chat.item.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.newchat.alertProfileImageSize
import chat.simplex.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.lazy.*


enum class LinkProtocolMode {
  SIMPLEX,
  AIR_MESSAGE
}

private enum class AirContentFilter(val label: String, val icon: ImageResource) {
  Images("Images", MR.images.ic_image),
  Videos("Videos", MR.images.ic_videocam),
  Voice("Voice messages", MR.images.ic_mic),
  Files("Files", MR.images.ic_draft),
  Links("Links", MR.images.ic_link)
}

private val QUICK_REACTIONS = listOf("👍", "❤️", "😂", "🔥", "😮", "😢")
private val DISAPPEARING_STEPS = listOf(0, 30, 300, 3600, 86400)
private val URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

private fun formatTimerLabel(seconds: Int): String = when {
  seconds <= 0 -> "Off"
  seconds < 60 -> "${seconds}s"
  seconds < 3600 -> "${seconds / 60}m"
  seconds < 86400 -> "${seconds / 3600}h"
  else -> "${seconds / 86400}d"
}

private fun formatChatListTime(tsMs: Long): String {
  val tz = TimeZone.currentSystemDefault()
  val nowDate = Clock.System.now().toLocalDateTime(tz).date
  val msgDate = Instant.fromEpochMilliseconds(tsMs).toLocalDateTime(tz).date
  return if (nowDate == msgDate) {
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsMs))
  } else {
    SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(tsMs))
  }
}

private fun insertEmojiIntoMessage(msg: ComposeMessage, emoji: String): ComposeMessage {
  val start = msg.selection.start.coerceIn(0, msg.text.length)
  val end = msg.selection.end.coerceIn(start, msg.text.length)
  val updated = msg.text.substring(0, start) + emoji + msg.text.substring(end)
  return ComposeMessage(updated, TextRange(start + emoji.length))
}

private fun matchesAirFilter(msg: AirMessageItem, filter: AirContentFilter?): Boolean {
  if (filter == null) return true
  if (msg.isDeleted) return false
  return when (filter) {
    AirContentFilter.Images -> msg.attachmentKind == AirMessageManager.CHUNK_IMAGE
    AirContentFilter.Videos -> msg.attachmentKind == AirMessageManager.CHUNK_VIDEO
    AirContentFilter.Voice -> msg.attachmentKind == AirMessageManager.CHUNK_VOICE
    AirContentFilter.Files -> msg.attachmentKind == AirMessageManager.CHUNK_FILE
    AirContentFilter.Links -> URL_REGEX.containsMatchIn(msg.text)
  }
}

fun openAirMessageChat(chatId: String) {
  AirMessageBridge.ensureBridgeStarted()
  val airChat = AirMessageManager.state.value.chats.firstOrNull { it.id == chatId } ?: return
  AirMessageBridge.openNativeChat(airChat)
}


private fun openAirMessageInfo(chatId: String, onChatDeleted: () -> Unit) {
  val targetModal = if (appPlatform.isDesktop) ModalManager.end else ModalManager.start
  targetModal.showCustomModal { closeInfo ->
    if (appPlatform.isAndroid) {
      BackHandler { closeInfo() }
    }
    ModalView(close = closeInfo, showClose = true, cardScreen = true) {
      AirMessageContactInfoView(
        chatId = chatId,
        close = closeInfo,
        onDeleted = {
          closeInfo()
          onChatDeleted()
        }
      )
    }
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

  var localCreatedChatId by rememberSaveable { mutableStateOf(createdChatId) }
  val effectiveChatId = createdChatId ?: localCreatedChatId
  val currentChat = airState.chats.firstOrNull { it.id == effectiveChatId }

  LaunchedEffect(effectiveChatId) {
    if (effectiveChatId == null) {
      initError = null
      runCatching {
        AirMessageManager.ensureLoaded()
        AirMessageManager.createOneTimeInvite(contactLabel)
      }.onSuccess { chat ->
        localCreatedChatId = chat.id
        onChatCreated(chat.id)
      }.onFailure { err ->
        initError = err.message ?: err.stackTraceToString().lines().take(4).joinToString("\n")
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
               localCreatedChatId = chat.id
                   onChatCreated(chat.id)
             }
              .onFailure { err ->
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
        append("\n${airState.torStatus}")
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
           runCatching {
              AirMessageManager.createOneTimeInvite(contactLabel, replaceChatId = currentChat.id)
            }.onSuccess { fresh ->
              localCreatedChatId = fresh.id
              onChatCreated(fresh.id)
      }.onFailure { err ->
        initError = err.message ?: err.stackTraceToString().lines().take(4).joinToString("\n")
      }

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
  size: Dp = 48.dp,
  showDot: Boolean = true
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

  Box(modifier = Modifier.size(size)) {
    if (!avatarData.isNullOrEmpty()) {
      ProfileImage(size = size, image = avatarData)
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
          fontSize = (size.value * 0.36f).sp
        )
      }
    }

    if (showDot) {
      Box(
        modifier = Modifier
          .size((size.value * 0.26f).coerceIn(9f, 13f).dp)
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
  val timeText = remember(chat.updatedAtMs) { formatChatListTime(chat.updatedAtMs) }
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
      size = 50.dp * fontSizeSqrtMultiplier
    )

    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        if (chat.isVerified) {
          Icon(
            painterResource(MR.images.ic_verified_user),
            contentDescription = null,
            tint = MaterialTheme.colors.secondary,
            modifier = Modifier.size(16.dp * fontSizeSqrtMultiplier)
          )
        }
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
        Spacer(Modifier.weight(1f))
        if (lastMsg != null && lastMsg.isOutgoing && !lastMsg.isDeleted) {
          val (glyph, glyphColor) = when (lastMsg.status) {
            AirDeliveryStatus.SENDING -> "⏱" to MaterialTheme.colors.secondary
            AirDeliveryStatus.DELIVERED -> "✓" to MaterialTheme.colors.secondary
            AirDeliveryStatus.READ -> "✓✓" to primary
            AirDeliveryStatus.FAILED -> "!" to MaterialTheme.colors.error
          }
          Text(
            text = glyph,
            color = glyphColor,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold
          )
        }
        Text(
          text = timeText,
          color = MaterialTheme.colors.secondary,
          fontSize = 12.sp
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Text(
          text = previewText,
          color = if (chat.isPeerTyping) primary else MaterialTheme.colors.secondary,
          fontSize = 13.5.sp,
          fontStyle = if (chat.isPeerTyping || lastMsg?.isDeleted == true) FontStyle.Italic else FontStyle.Normal,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f)
        )
        if (chat.unreadCount > 0) {
          Box(
            modifier = Modifier
              .sizeIn(minWidth = 22.dp, minHeight = 22.dp)
              .clip(CircleShape)
              .background(if (chat.isMuted) MaterialTheme.colors.secondary else primary)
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
  val view = LocalMultiplatformView()
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val scope = rememberCoroutineScope()
  val density = LocalDensity.current

  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val chatBottomBar = remember { appPrefs.chatBottomBar.state }
  val bottomToolbarMode = oneHandUI.value && chatBottomBar.value

  val backdropState = rememberChatBackdropState()
  val liquidMenuHostState = rememberLiquidMenuHostState()
  val aiHelperController = rememberFlexAiHelperController("air_$chatId")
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
  val smallFont = MaterialTheme.typography.body1.copy(color = MaterialTheme.colors.onBackground)
  val textStyle = remember(isLight) { mutableStateOf(smallFont) }
  val composeViewHeight = remember { mutableStateOf(72.dp) }

  var showMenu by remember { mutableStateOf(false) }
  var showFilterMenu by remember { mutableStateOf(false) }
  var showSearch by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }
  var contentFilter by remember { mutableStateOf<AirContentFilter?>(null) }

  var replyingTo by remember { mutableStateOf<AirMessageItem?>(null) }
  var editingMsg by remember { mutableStateOf<AirMessageItem?>(null) }
  var contextMenuMsg by remember { mutableStateOf<AirMessageItem?>(null) }
  var selectedIds by remember { mutableStateOf<Set<String>?>(null) }
  var highlightedMsgId by remember { mutableStateOf<String?>(null) }
  var fullscreenImagePath by remember { mutableStateOf<String?>(null) }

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
    textStyle.value = smallFont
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
    textStyle.value = if (isShortEmoji(s.text)) {
      if (s.text.codePoints().count() < 4) largeEmojiFont else mediumEmojiFont
    } else {
      smallFont
    }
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

  LaunchedEffect(selectedIds != null, attachmentBottomSheetState.isVisible) {
    if (selectedIds != null || attachmentBottomSheetState.isVisible) {
      aiHelperController.close()
    }
  }

  LaunchedEffect(highlightedMsgId) {
    if (highlightedMsgId != null) {
      delay(700L)
      highlightedMsgId = null
    }
  }

  DisposableEffect(chatId) {
    AirMessageManager.setOpenChat(chatId)
    onDispose {
      aiHelperController.close()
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

  val visibleReversed = remember(chat.messages, searchQuery, showSearch, contentFilter) {
    val q = searchQuery.trim()
    val filtered = chat.messages.filter { msg ->
      val filterOk = matchesAirFilter(msg, contentFilter)
      val queryOk = !showSearch || q.isEmpty() || (
        !msg.isDeleted && (
          msg.text.contains(q, ignoreCase = true) ||
            msg.attachmentName?.contains(q, ignoreCase = true) == true
        )
      )
      filterOk && queryOk
    }
    filtered.asReversed()
  }

  val topPaddingToContent = topPaddingToContent(chatView = true, additionalTopBar = false)

  val composeBarTint = remember(isLight, primary) {
    if (isLight) {
      lerp(lerp(Color(0xFFF3FAFF), primary, 0.12f), Color.Black, 0.11f).copy(alpha = 0.27f)
    } else {
      lerp(lerp(Color(0xFF0A141C), primary, 0.16f), Color.Black, 0.11f).copy(alpha = 0.35f)
    }
  }

  val privateKeyboardEnabled = PrivateKeyboardManager.isEnabledState("air_$chatId")

  val onBackAction: () -> Unit = {
    when {
      fullscreenImagePath != null -> fullscreenImagePath = null
      contextMenuMsg != null -> contextMenuMsg = null
      selectedIds != null -> selectedIds = null
      showSearch -> {
        searchQuery = ""
        contentFilter = null
        showSearch = false
      }
      else -> {
        hideKeyboard(view)
        runCatching { AudioPlayer.stop() }
        close()
      }
    }
  }

  if (appPlatform.isAndroid) {
    BackHandler(onBack = onBackAction)
  }

  SideEffect {
    aiHelperController.applyTextCallback = { newText ->
      onComposeMessageChange(ComposeMessage(newText))
    }
  }

  CompositionLocalProvider(
    LocalChatBackdrop provides backdropState,
    LocalLiquidMenuHost provides liquidMenuHostState,
    LocalFlexAiHelperController provides aiHelperController,
    LocalPrivateKeyboardEnabled provides privateKeyboardEnabled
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
          .dismissAiHelperOnOutsideTap(aiHelperController)
      ) {
        // 1. Messages list with native SimpleX wallpaper + backdrop capture for Liquid Glass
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
          val listContentPadding = PaddingValues(
            top = topPaddingToContent,
            bottom = composeViewHeight.value + 8.dp
          )

         LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            reverseLayout = true,
            contentPadding = listContentPadding
          ) {

            itemsIndexed(visibleReversed, key = { _, msg -> msg.id }) { index, msg ->
              val newer = visibleReversed.getOrNull(index - 1)
              val older = visibleReversed.getOrNull(index + 1)

              val msgInstant = Instant.fromEpochMilliseconds(msg.timestampMs)
              val newerDateStr = newer?.let { getTimestampDateText(Instant.fromEpochMilliseconds(it.timestampMs)) }
              val olderDateStr = older?.let { getTimestampDateText(Instant.fromEpochMilliseconds(it.timestampMs)) }
              val curDateStr = getTimestampDateText(msgInstant)

              val largeGapBelow = newer == null ||
                newer.isOutgoing != msg.isOutgoing ||
                abs(newer.timestampMs - msg.timestampMs) >= 60_000L ||
                newerDateStr != curDateStr

              val largeGapAbove = older == null ||
                older.isOutgoing != msg.isOutgoing ||
                abs(msg.timestampMs - older.timestampMs) >= 60_000L ||
                olderDateStr != curDateStr

              val showDateAbove = older == null || olderDateStr != curDateStr

              Column(modifier = Modifier.fillMaxWidth()) {
                if (showDateAbove) {
                  AirDateSeparator(msgInstant)
                }

                AirChatMessageRow(
                  msg = msg,
                  chat = chat,
                  largeGapAbove = largeGapAbove,
                  largeGapBelow = largeGapBelow,
                  isHighlighted = highlightedMsgId == msg.id,
                  selectionMode = selectedIds != null,
                  isSelected = selectedIds?.contains(msg.id) == true,
                  onToggleSelect = {
                    val cur = selectedIds ?: emptySet()
                    val next = if (msg.id in cur) cur - msg.id else cur + msg.id
                    selectedIds = next.ifEmpty { null }
                  },
                  onSwipeReply = {
                    if (!msg.isDeleted) {
                      RichHaptics.perform(HapticPattern.TICK)
                      editingMsg = null
                      replyingTo = msg
                    }
                  },
                  onOpenMenu = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    contextMenuMsg = msg
                  },
                  onReactionTap = { emoji ->
                    RichHaptics.perform(HapticPattern.TICK)
                    AirMessageManager.toggleReaction(chat.id, msg.id, emoji)
                  },
                  onRetryTap = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    AirMessageManager.retryMessage(chat.id, msg.id)
                  },
                  onQuoteTap = { targetId ->
                    val targetIdx = visibleReversed.indexOfFirst { it.id == targetId }
                    if (targetIdx >= 0) {
                      scope.launch {
                        listState.animateScrollToItem(targetIdx)
                        highlightedMsgId = targetId
                      }
                    }
                  },
                  onImageTap = { path -> fullscreenImagePath = path }
                )
              }
            }

            // Native ChatBanner at the top of the conversation (just like CIContent.ChatBanner in ChatView.kt)
            item(key = "__air_chat_banner__") {
              Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(horizontal = DEFAULT_PADDING)
                  .padding(top = DEFAULT_PADDING, bottom = if (visibleReversed.isEmpty()) 90.dp else 20.dp)
              ) {
                AirChatBannerView(
                  chat = chat,
                  isSearchEmpty = (showSearch && searchQuery.isNotBlank()) || contentFilter != null,
                  onReconnect = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    AirMessageManager.reconnectChat(chat.id)
                  },
                  onOpenInfo = {
                    hideKeyboard(view)
                    openAirMessageInfo(chat.id, onChatDeleted = close)
                  }
                )
              }
            }
          }
        }

        // Floating Date pill while scrolling (matching FloatingDate in ChatView.kt)
        AirFloatingDate(
          modifier = Modifier
            .padding(top = 10.dp + topPaddingToContent)
            .align(Alignment.TopCenter),
          visibleReversed = visibleReversed,
          listState = listState
        )

        // Floating scroll-to-bottom button (matching BottomEndFloatingButton in ChatView.kt)
        if (listState.firstVisibleItemIndex > 0) {
          LiquidGlassSurface(
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .padding(end = DEFAULT_PADDING)
              .offset { IntOffset(0, -(composeViewHeight.value + 8.dp).roundToPx()) }
              .size(48.dp)
              .clickable {
                RichHaptics.perform(HapticPattern.CLICK)
                scope.launch { listState.animateScrollToItem(0) }
              },
            shape = RoundedCornerShape(percent = 50),
            cornerRadius = 24.dp,
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = painterResource(MR.images.ic_keyboard_arrow_down),
              contentDescription = null,
              tint = primary
            )
          }
        }

      
        // 2. Bottom area: either Multi-Select Toolbar OR Native SimpleX Compose Bar
        val imeInsets = WindowInsets.ime
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.BottomCenter)
            .onSizeChanged {
              backdropState.notifyImeInsetPx(imeInsets.getBottom(density))
              val newH = with(density) { it.height.toDp() }
              if (composeViewHeight.value != newH) composeViewHeight.value = newH
            }
            .imePadding()
            .navigationBarsPadding()
            .then(
              if (bottomToolbarMode) Modifier.padding(bottom = AppBarHeight * fontSizeSqrtMultiplier)
              else Modifier
            )
        ) {
          val sel = selectedIds
          if (sel != null) {
            AirSelectedItemsButtonsToolbar(
              selectedCount = sel.size,
              onCopy = {
                val chosen = chat.messages.filter { it.id in sel && !it.isDeleted && it.text.isNotBlank() }
                if (chosen.isNotEmpty()) {
                  val combined = chosen.joinToString("\n") { it.text }
                  clipboard.setText(AnnotatedString(combined))
                  RichHaptics.perform(HapticPattern.CLICK)
                }
                selectedIds = null
              },
              onDelete = {
                RichHaptics.perform(HapticPattern.CLICK)
                val targetIds = sel
                AlertManager.shared.showAlertDialog(
                  title = "Delete ${targetIds.size} message(s)?",
                  text = "Delete selected AirMessage items for everyone or only on this device?",
                  confirmText = "Delete for everyone",
                  dismissText = "Delete locally",
                  destructive = true,
                  onConfirm = {
                    AirMessageManager.deleteMessages(chat.id, targetIds, forEveryone = true)
                    selectedIds = null
                  },
                  onDismiss = {
                    AirMessageManager.deleteMessages(chat.id, targetIds, forEveryone = false)
                    selectedIds = null
                  }
                )
              }
            )
          } else {
            Column(modifier = Modifier.fillMaxWidth()) {
              val bannerTitle = when {
                editingMsg != null -> "Editing message"
                replyingTo != null -> if (replyingTo!!.isOutgoing) "You" else chat.displayName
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
                          .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                      ) {
                        Icon(
                          painter = painterResource(
                            if (editingMsg != null) MR.images.ic_edit_filled else MR.images.ic_reply
                          ),
                          contentDescription = null,
                          tint = primary,
                          modifier = Modifier.size(20.dp)
                        )
                        Box(
                          modifier = Modifier
                            .width(2.5.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(primary)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                          Text(
                            text = bannerTitle,
                            color = primary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                          )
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
                    Box(
                      modifier = Modifier
                        .onGloballyPositioned { coords ->
                          if (coords.isAttached) {
                            aiHelperController.paperclipBoundsInWindow = coords.boundsInWindow()
                          }
                        }
                        .pointerInput(chat.id, aiHelperController) {
                          awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val downPos = down.position
                            val slop = viewConfiguration.touchSlop
                            var cancelled = false
                            val finishedBeforeTimeout = withTimeoutOrNull(420L) {
                              while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed || (change.position - downPos).getDistance() > slop) {
                                  cancelled = true
                                  break
                                }
                              }
                            }
                            if (finishedBeforeTimeout == null && !cancelled) {
                              RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                              aiHelperController.onPaperclipLongPress()
                            } else if (finishedBeforeTimeout != null && aiHelperController.isOpen) {
                              aiHelperController.close()
                            }
                          }
                        }
                    ) {
                      IconButton(
                        onClick = {
                          aiHelperController.close()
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
                      placeholder = if (chat.isConnected) generalGetString(MR.strings.compose_message_placeholder)
                      else "Waiting for AirMessage PQE...",
                      sendMessage = { ttl -> dispatchSend(ttl) },
                      sendSignedMessage = { dispatchSend(null) },
                      sendLiveMessage = null,
                      updateLiveMessage = {},
                      cancelLiveMessage = {},
                      editPrevMessage = {
                        if (editingMsg == null && composeState.value.message.text.isEmpty()) {
                          val lastOwn = chat.messages.lastOrNull { it.isOutgoing && !it.isDeleted && it.text.isNotBlank() }
                          if (lastOwn != null) {
                            RichHaptics.perform(HapticPattern.CLICK)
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
          }
        }

               // 3. Top (or bottom in Reachable toolbar) Toolbar + привязанные к нему меню
        Column(
          modifier = if (bottomToolbarMode) {
            Modifier.align(Alignment.BottomStart).imePadding()
          } else {
            Modifier.align(Alignment.TopStart)
          }
        ) {
          val sel = selectedIds
          if (sel != null) {
            AirSelectedItemsCounterToolbar(
              count = sel.size,
              bottomMode = bottomToolbarMode,
              onCancel = { selectedIds = null }
            )
          } else {
            Box {
              AirChatInfoToolbar(
                chat = chat,
                bottomMode = bottomToolbarMode,
                showSearch = showSearch,
                searchQuery = searchQuery,
                contentFilter = contentFilter,
                onSearchQueryChange = { searchQuery = it },
                onBack = onBackAction,
                onOpenInfo = {
                  hideKeyboard(view)
                  openAirMessageInfo(chat.id, onChatDeleted = close)
                },
                onOpenFilterMenu = { showFilterMenu = true },
                onOpenMoreMenu = { showMenu = true }
              )

              val menuTopOffset = 58.dp
              val canMeasureBottomOffset = appPlatform.isDesktop || (platform.androidApiLevel ?: 0) >= 30
              Box(
                Modifier
                  .fillMaxWidth()
                  .then(if (bottomToolbarMode) Modifier.navigationBarsPadding() else Modifier.statusBarsPadding())
                  .wrapContentSize(Alignment.TopEnd)
              ) {
                val menuWidth = remember { mutableStateOf(250.dp) }
                val menuHeight = remember { mutableStateOf(0.dp) }
                val moreItems: List<@Composable () -> Unit> = listOf(
                  {
                    ItemAction(generalGetString(MR.strings.search_verb), painterResource(MR.images.ic_search), onClick = {
                      showMenu = false
                      showSearch = true
                    })
                  },
                  {
                    ItemAction("Contact & PQE info", painterResource(MR.images.ic_verified_user), onClick = {
                      showMenu = false
                      hideKeyboard(view)
                      openAirMessageInfo(chat.id, onChatDeleted = close)
                    })
                  },
                  {
                    ItemAction(
                      "Disappearing: ${formatTimerLabel(chat.disappearingSeconds)}",
                      painterResource(MR.images.ic_shield),
                      onClick = {
                        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                        val curIdx = DISAPPEARING_STEPS.indexOf(chat.disappearingSeconds).coerceAtLeast(0)
                        val nextSecs = DISAPPEARING_STEPS[(curIdx + 1) % DISAPPEARING_STEPS.size]
                        AirMessageManager.setDisappearingTimer(chat.id, nextSecs)
                      }
                    )
                  },
                  {
                    ItemAction("Sync my profile", rememberAirWavesPainter(), onClick = {
                      showMenu = false
                      AirMessageManager.syncLocalProfile(chat.id)
                    })
                  },
                  {
                    ItemAction(
                      if (chat.isHost) "Refresh Onion v3" else "Reconnect via Tor",
                      painterResource(MR.images.ic_link),
                      onClick = {
                        showMenu = false
                        AirMessageManager.reconnectChat(chat.id)
                      }
                    )
                  },
                  {
                    ItemAction("Clear history", painterResource(MR.images.ic_delete), onClick = {
                      showMenu = false
                      AlertManager.shared.showAlertMsg(
                        title = "Clear history?",
                        text = "Delete all messages in this AirMessage chat locally?",
                        onConfirm = { AirMessageManager.clearHistory(chat.id) }
                      )
                    })
                  },
                  {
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
                  }
                )

                LiquidGlassDropdownMenu(
                  expanded = showMenu,
                  onDismissRequest = { showMenu = false },
                  modifier = Modifier.onSizeChanged {
                    with(density) {
                      menuWidth.value = it.width.toDp().coerceAtLeast(250.dp)
                      if (bottomToolbarMode && canMeasureBottomOffset) menuHeight.value = it.height.toDp()
                    }
                  },
                  offset = DpOffset(-menuWidth.value, if (bottomToolbarMode) -menuHeight.value else menuTopOffset)
                ) {
                  (if (bottomToolbarMode) moreItems.asReversed() else moreItems).forEach { it() }
                }

                val filterWidth = remember { mutableStateOf(240.dp) }
                val filterHeight = remember { mutableStateOf(0.dp) }
                val filterItems: List<@Composable () -> Unit> = buildList {
                  AirContentFilter.entries.forEach { f ->
                    val isSel = contentFilter == f
                    add {
                      ItemAction(
                        f.label,
                        painterResource(f.icon),
                        color = if (isSel) primary else MaterialTheme.colors.onSurface,
                        onClick = {
                          showFilterMenu = false
                          contentFilter = if (isSel) null else f
                          showSearch = true
                        }
                      )
                    }
                  }
                  if (contentFilter != null) {
                    add {
                      ItemAction("All messages", painterResource(MR.images.ic_forum), onClick = {
                        showFilterMenu = false
                        contentFilter = null
                      })
                    }
                  }
                }

                LiquidGlassDropdownMenu(
                  expanded = showFilterMenu,
                  onDismissRequest = { showFilterMenu = false },
                  modifier = Modifier.onSizeChanged {
                    with(density) {
                      filterWidth.value = it.width.toDp().coerceAtLeast(240.dp)
                      if (bottomToolbarMode && canMeasureBottomOffset) filterHeight.value = it.height.toDp()
                    }
                  },
                  offset = DpOffset(-filterWidth.value, if (bottomToolbarMode) -filterHeight.value else menuTopOffset)
                ) {
                  (if (bottomToolbarMode) filterItems.asReversed() else filterItems).forEach { it() }
                }
              }
            }
          }
        }


        // 4. Liquid Glass Message Context Overlay (Reactions + Native ItemActions)
        val activeMsg = contextMenuMsg
        if (activeMsg != null) {
          AirMessageContextOverlay(
            msg = activeMsg,
            onDismiss = { contextMenuMsg = null },
            onReaction = { emoji ->
              RichHaptics.perform(HapticPattern.TICK)
              AirMessageManager.toggleReaction(chat.id, activeMsg.id, emoji)
              contextMenuMsg = null
            },
            onReply = {
              editingMsg = null
              replyingTo = activeMsg
              contextMenuMsg = null
            },
            onCopy = {
              clipboard.setText(AnnotatedString(activeMsg.text))
              RichHaptics.perform(HapticPattern.CLICK)
              contextMenuMsg = null
            },
            onEdit = {
              replyingTo = null
              editingMsg = activeMsg
              onComposeMessageChange(ComposeMessage(activeMsg.text))
              contextMenuMsg = null
            },
            onSelect = {
              selectedIds = setOf(activeMsg.id)
              contextMenuMsg = null
            },
            onRetry = {
              AirMessageManager.retryMessage(chat.id, activeMsg.id)
              contextMenuMsg = null
            },
            onDeleteForEveryone = {
              AirMessageManager.deleteMessage(chat.id, activeMsg.id, forEveryone = true)
              contextMenuMsg = null
            },
            onDeleteLocally = {
              AirMessageManager.deleteMessage(chat.id, activeMsg.id, forEveryone = false)
              contextMenuMsg = null
            }
          )
        }

        // 5. Fullscreen photo viewer
        val imgPath = fullscreenImagePath
        if (imgPath != null) {
          AirFullscreenImageOverlay(
            path = imgPath,
            onDismiss = { fullscreenImagePath = null }
          )
        }

        LiquidMenuOverlay(liquidMenuHostState)
      }
    }
  }
}

@Composable
private fun AirChatInfoToolbar(
  chat: AirMessageChat,
  bottomMode: Boolean,
  showSearch: Boolean,
  searchQuery: String,
  contentFilter: AirContentFilter?,
  onSearchQueryChange: (String) -> Unit,
  onBack: () -> Unit,
  onOpenInfo: () -> Unit,
  onOpenFilterMenu: () -> Unit,
  onOpenMoreMenu: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val padMod = Modifier
    .fillMaxWidth()
    .padding(horizontal = 8.dp, vertical = 6.dp)
    .then(if (bottomMode) Modifier.navigationBarsPadding() else Modifier.statusBarsPadding())

  if (showSearch) {
    val searchTextColor = lerp(MaterialTheme.colors.onSurface, primary, 0.15f)
    Box(modifier = padMod) {
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(percent = 50),
        cornerRadius = 26.dp
      ) {
        Row(
          modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          NavigationButtonBack(onButtonClicked = onBack)
          Box(
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
            contentAlignment = Alignment.CenterStart
          ) {
            if (searchQuery.isEmpty()) {
              Text(
                text = contentFilter?.let { "Search ${it.label.lowercase()}..." }
                  ?: generalGetString(MR.strings.search_verb),
                color = searchTextColor.copy(alpha = 0.55f),
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
              )
            }
            BasicTextField(
              value = searchQuery,
              onValueChange = onSearchQueryChange,
              textStyle = MaterialTheme.typography.body1.copy(
                color = searchTextColor,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
              ),
              singleLine = true,
              cursorBrush = SolidColor(primary),
              modifier = Modifier.fillMaxWidth()
            )
          }
          if (searchQuery.isNotEmpty()) {
            IconButton(onClick = { onSearchQueryChange("") }) {
              Icon(painterResource(MR.images.ic_close), contentDescription = "Clear", tint = primary)
            }
          } else {
            IconButton(onClick = onOpenFilterMenu) {
              Icon(
                painterResource(if (contentFilter == null) MR.images.ic_photo_library else MR.images.ic_photo_library_filled),
                contentDescription = "Filter",
                tint = primary
              )
            }
          }
        }
      }
    }
  } else {
    Box(modifier = padMod) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (appPlatform.isAndroid) {
          LiquidGlassSurface(
            modifier = Modifier.size(48.dp),
            shape = RoundedCornerShape(percent = 50),
            cornerRadius = 24.dp,
            contentAlignment = Alignment.Center
          ) {
            NavigationButtonBack(onButtonClicked = onBack)
          }
        }

        LiquidGlassSurface(
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              onOpenInfo()
            },
          shape = RoundedCornerShape(24.dp),
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
          ) {
            AirPeerAvatar(
              displayName = chat.displayName,
              avatarData = chat.peerAvatar,
              isConnected = chat.isConnected,
              isConnecting = chat.isConnecting,
              size = 33.dp * fontSizeSqrtMultiplier
            )
            Column(
              modifier = Modifier
                .padding(start = 8.dp)
                .weight(1f, fill = false),
              horizontalAlignment = Alignment.Start
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
              ) {
                if (chat.isVerified) {
                  Icon(
                    painterResource(MR.images.ic_verified_user),
                    contentDescription = null,
                    tint = MaterialTheme.colors.secondary,
                    modifier = Modifier.size(16.dp * fontSizeSqrtMultiplier)
                  )
                }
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
                chat.peerFullName.isNotBlank() && chat.peerFullName != chat.displayName && chat.isConnected ->
                  chat.peerFullName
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
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          IconButton(onClick = onOpenFilterMenu) {
            Icon(
              painterResource(if (contentFilter == null) MR.images.ic_photo_library else MR.images.ic_photo_library_filled),
              contentDescription = "Media",
              tint = primary
            )
          }
        }

        LiquidGlassSurface(
          modifier = Modifier.size(48.dp),
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 24.dp,
          contentAlignment = Alignment.Center
        ) {
          IconButton(onClick = onOpenMoreMenu) {
            Icon(MoreVertFilled, contentDescription = "More", tint = primary)
          }
        }
      }
    }
  }
}

@Composable
private fun AirSelectedItemsCounterToolbar(
  count: Int,
  bottomMode: Boolean,
  onCancel: () -> Unit
) {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp, vertical = 6.dp)
      .then(if (bottomMode) Modifier.navigationBarsPadding() else Modifier.statusBarsPadding())
  ) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth().height(48.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 24.dp
    ) {
      Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        IconButton(onClick = onCancel) {
          Icon(
            painterResource(MR.images.ic_close),
            contentDescription = "Cancel",
            tint = MaterialTheme.colors.primary
          )
        }
        Text(
          text = "$count selected",
          style = MaterialTheme.typography.subtitle1,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colors.onSurface
        )
        Spacer(Modifier.size(48.dp))
      }
    }
  }
}

@Composable
private fun AirSelectedItemsButtonsToolbar(
  selectedCount: Int,
  onCopy: () -> Unit,
  onDelete: () -> Unit
) {
  val enabled = selectedCount > 0
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 12.dp),
    horizontalArrangement = Arrangement.SpaceEvenly,
    verticalAlignment = Alignment.CenterVertically
  ) {
    LiquidGlassSurface(
      modifier = Modifier.size(56.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 28.dp,
      contentAlignment = Alignment.Center
    ) {
      IconButton(onClick = onCopy, enabled = enabled) {
        Icon(painterResource(MR.images.ic_draft), contentDescription = "Copy", tint = MaterialTheme.colors.primary)
      }
    }
    LiquidGlassSurface(
      modifier = Modifier.size(56.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 28.dp,
      contentAlignment = Alignment.Center
    ) {
      IconButton(onClick = onDelete, enabled = enabled) {
        Icon(
          painterResource(MR.images.ic_delete),
          contentDescription = "Delete",
          tint = if (enabled) Color.Red else MaterialTheme.colors.secondary
        )
      }
    }
  }
}

@Composable
private fun AirDateSeparator(date: Instant) {
  Text(
    text = getTimestampDateText(date),
    modifier = Modifier
      .padding(vertical = DEFAULT_PADDING_HALF + 4.dp, horizontal = DEFAULT_PADDING_HALF)
      .fillMaxWidth(),
    fontSize = 14.sp,
    fontWeight = FontWeight.Medium,
    textAlign = TextAlign.Center,
    color = MaterialTheme.colors.secondary
  )
}

@Composable
private fun AirFloatingDate(
  modifier: Modifier,
  visibleReversed: List<AirMessageItem>,
  listState: LazyListState
) {
  var showDate by remember { mutableStateOf(false) }
  val topVisibleDate by remember(visibleReversed) {
    derivedStateOf {
      val lastVisibleIdx = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
      val msg = visibleReversed.getOrNull(lastVisibleIdx) ?: return@derivedStateOf null
      val tz = TimeZone.currentSystemDefault()
      Instant.fromEpochMilliseconds(msg.timestampMs).toLocalDateTime(tz).date.atStartOfDayIn(tz)
    }
  }

  LaunchedEffect(listState) {
    var hideJob: Job? = null
    snapshotFlow { listState.firstVisibleItemScrollOffset + listState.firstVisibleItemIndex * 1000 }
      .distinctUntilChanged()
      .collect {
        val d = topVisibleDate
        if (listState.firstVisibleItemIndex > 1 && d != null && getTimestampDateText(d) != getTimestampDateText(Clock.System.now())) {
          showDate = true
          hideJob?.cancel()
          hideJob = launch {
            delay(1000L)
            showDate = false
          }
        } else {
          showDate = false
        }
      }
  }

  AnimatedVisibility(
    modifier = modifier,
    visible = showDate && topVisibleDate != null,
    enter = fadeIn(tween(durationMillis = 300)),
    exit = fadeOut(tween(durationMillis = 300))
  ) {
    val d = topVisibleDate
    LiquidGlassSurface(
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 16.dp,
      contentAlignment = Alignment.Center
    ) {
      Text(
        text = if (d != null) getTimestampDateText(d) else "",
        modifier = Modifier.padding(vertical = 5.dp, horizontal = 14.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.9f)
      )
    }
  }
}

@Composable
private fun AirChatBannerView(
  chat: AirMessageChat,
  isSearchEmpty: Boolean,
  onReconnect: () -> Unit,
  onOpenInfo: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  Box(
    modifier = Modifier
      .clipChatItem()
      .background(MaterialTheme.appColors.receivedMessage)
      .clickable(onClick = onOpenInfo)
  ) {
    val bannerModifier = if (appPlatform.isDesktop) Modifier.width(400.dp) else Modifier.fillMaxWidth()
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = bannerModifier
        .padding(DEFAULT_PADDING)
        .background(MaterialTheme.appColors.receivedMessage)
    ) {
      AirPeerAvatar(
        displayName = chat.displayName,
        avatarData = chat.peerAvatar,
        isConnected = chat.isConnected,
        isConnecting = chat.isConnecting,
        size = alertProfileImageSize,
        showDot = true
      )
      Spacer(Modifier.height(DEFAULT_PADDING_HALF))
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        if (chat.isVerified) {
          Icon(
            painterResource(MR.images.ic_verified_user),
            contentDescription = null,
            tint = MaterialTheme.colors.secondary,
            modifier = Modifier.size(18.dp)
          )
        }
        Text(
          text = chat.displayName,
          style = MaterialTheme.typography.h3,
          color = MaterialTheme.colors.onBackground,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.widthIn(max = 220.dp)
        )
        AirMessageCapsuleBadge(compact = true)
      }

      if (chat.peerFullName.isNotBlank() && chat.peerFullName != chat.displayName) {
        Text(
          text = chat.peerFullName,
          style = MaterialTheme.typography.h4,
          color = MaterialTheme.colors.onBackground,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.padding(top = 4.dp)
        )
      }

      Text(
        text = if (isSearchEmpty) "No matching messages"
         else "P2P chat over Tor Onion v3 + AirMessage (ML-KEM-768 + X25519 + ChaCha20-Poly1305).",
        style = MaterialTheme.typography.body2,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = DEFAULT_PADDING_HALF)
      )

      if (!isSearchEmpty) {
        Text(
          text = if (chat.isConnected) "PQE channel active" else chat.statusLabel,
          style = MaterialTheme.typography.body2,
          fontWeight = FontWeight.Medium,
          color = if (chat.isConnected) Color(0xFF4CAF50) else MaterialTheme.colors.secondary,
          textAlign = TextAlign.Center,
          modifier = Modifier.padding(top = 6.dp)
        )
        if (!chat.isConnected) {
          Spacer(Modifier.height(10.dp))
          Button(
            onClick = onReconnect,
            shape = RoundedCornerShape(percent = 50),
            colors = ButtonDefaults.buttonColors(
              backgroundColor = primary,
              contentColor = MaterialTheme.colors.onPrimary
            )
          ) {
      Text(if (chat.isHost) "Refresh Onion v3" else "Reconnect via Tor")
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterialApi::class, ExperimentalFoundationApi::class)
@Composable
private fun AirChatMessageRow(
  msg: AirMessageItem,
  chat: AirMessageChat,
  largeGapAbove: Boolean,
  largeGapBelow: Boolean,
  isHighlighted: Boolean,
  selectionMode: Boolean,
  isSelected: Boolean,
  onToggleSelect: () -> Unit,
  onSwipeReply: () -> Unit,
  onOpenMenu: () -> Unit,
  onReactionTap: (String) -> Unit,
  onRetryTap: () -> Unit,
  onQuoteTap: (String) -> Unit,
  onImageTap: (String) -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val uriHandler = LocalUriHandler.current
  val dismissState = rememberDismissState(initialValue = DismissValue.Default) {
    if (it == DismissValue.DismissedToStart) {
      onSwipeReply()
    }
    false
  }

  val swipeModifier = if (appPlatform.isDesktop || selectionMode || msg.isDeleted) {
    Modifier
  } else {
    SwipeToDismissModifier(
      state = dismissState,
      directions = setOf(DismissDirection.EndToStart),
      swipeDistance = with(LocalDensity.current) { 30.dp.toPx() }
    )
  }

  val rowHighlight by animateColorAsState(
    targetValue = when {
      isSelected -> primary.copy(alpha = 0.15f)
      isHighlighted -> primary.copy(alpha = 0.14f)
      else -> Color.Transparent
    }
  )

  val bg = if (msg.isOutgoing) MaterialTheme.appColors.sentMessage else MaterialTheme.appColors.receivedMessage
  val timeText = remember(msg.timestampMs) {
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(msg.timestampMs))
  }
  val bubbleShape = RoundedCornerShape(
    topStart = if (!msg.isOutgoing && !largeGapAbove) 8.dp else 18.dp,
    topEnd = if (msg.isOutgoing && !largeGapAbove) 8.dp else 18.dp,
    bottomStart = if (!msg.isOutgoing) (if (largeGapBelow) 5.dp else 8.dp) else 18.dp,
    bottomEnd = if (msg.isOutgoing) (if (largeGapBelow) 5.dp else 8.dp) else 18.dp
  )

  val allReactions = remember(msg.myReactions, msg.peerReactions) {
    val map = LinkedHashMap<String, Int>()
    msg.myReactions.forEach { map[it] = (map[it] ?: 0) + 1 }
    msg.peerReactions.forEach { map[it] = (map[it] ?: 0) + 1 }
    map
  }

  val firstLink = remember(msg.text) { URL_REGEX.find(msg.text)?.value }
  val emojiOnly = remember(msg.text, msg.attachmentKind) {
    msg.attachmentKind == 0.toByte() && msg.text.isNotBlank() && isShortEmoji(msg.text)
  }

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(
        top = if (largeGapAbove) 7.dp else 2.dp,
        bottom = if (largeGapBelow) 4.dp else 2.dp
      )
      .clip(RoundedCornerShape(24.dp))
      .background(rowHighlight)
      .then(swipeModifier)
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(
          start = if (msg.isOutgoing && !selectionMode) 64.dp else 12.dp,
          end = if (msg.isOutgoing) 12.dp else 64.dp
        ),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = if (msg.isOutgoing) Arrangement.End else Arrangement.Start
    ) {
      if (selectionMode) {
        Icon(
          painterResource(if (isSelected) MR.images.ic_check_circle_filled else MR.images.ic_radio_button_unchecked),
          contentDescription = null,
          tint = if (isSelected) primary else MaterialTheme.colors.secondary.copy(alpha = 0.55f),
          modifier = Modifier
            .padding(end = 8.dp)
            .size(22.dp * fontSizeMultiplier)
        )
      }

      Column(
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
                when {
                  selectionMode -> onToggleSelect()
                  msg.isOutgoing && msg.status == AirDeliveryStatus.FAILED -> onRetryTap()
                  firstLink != null && !msg.isDeleted -> uriHandler.openExternalLink(firstLink)
                  else -> onOpenMenu()
                }
              },
              onLongClick = {
                if (selectionMode) onToggleSelect() else onOpenMenu()
              }
            )
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
          ) {
            if (!msg.isDeleted && !msg.replyToText.isNullOrEmpty()) {
              Row(
                modifier = Modifier
                  .clip(RoundedCornerShape(10.dp))
                  .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
                  .clickable(enabled = !selectionMode && msg.replyToId != null) {
                    msg.replyToId?.let(onQuoteTap)
                  }
                  .padding(horizontal = 8.dp, vertical = 5.dp),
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
                    text = msg.replyToSender ?: chat.displayName,
                    color = primary,
                    fontSize = 11.5.sp,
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
                          .heightIn(min = 120.dp, max = 260.dp)
                          .clip(RoundedCornerShape(12.dp))
                          .clickable(enabled = !selectionMode) { onImageTap(attPath) }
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
                val style = if (emojiOnly) {
                  if (msg.text.codePoints().count() < 4) largeEmojiFont else mediumEmojiFont
                } else {
                  MaterialTheme.typography.body1.copy(color = MaterialTheme.colors.onSurface)
                }
                Text(
                  text = msg.text,
                  style = style,
                  color = if (firstLink != null && msg.text.trim() == firstLink) primary else MaterialTheme.colors.onSurface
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
                modifier = Modifier.clickable(enabled = !selectionMode) { onReactionTap(emoji) }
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

    if (selectionMode) {
      Box(
        modifier = Modifier
          .matchParentSize()
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onToggleSelect
          )
      )
    }
  }
}

@Composable
private fun AirMessageContextOverlay(
  msg: AirMessageItem,
  onDismiss: () -> Unit,
  onReaction: (String) -> Unit,
  onReply: () -> Unit,
  onCopy: () -> Unit,
  onEdit: () -> Unit,
  onSelect: () -> Unit,
  onRetry: () -> Unit,
  onDeleteForEveryone: () -> Unit,
  onDeleteLocally: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = 0.28f))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onDismiss
      ),
    contentAlignment = Alignment.Center
  ) {
    Column(
      modifier = Modifier
        .widthIn(min = 250.dp, max = 300.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        ),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      if (!msg.isDeleted) {
        LiquidGlassSurface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 26.dp,
          blurRadius = 6.dp
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            QUICK_REACTIONS.forEach { emoji ->
              val active = emoji in msg.myReactions
              Box(
                modifier = Modifier
                  .clip(CircleShape)
                  .background(if (active) primary.copy(alpha = 0.22f) else Color.Transparent)
                  .clickable { onReaction(emoji) }
                  .padding(6.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(text = emoji, fontSize = 21.sp)
              }
            }
          }
        }
      }

      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        cornerRadius = 24.dp,
        blurRadius = 6.dp
      ) {
        Column(modifier = Modifier.padding(vertical = 6.dp)) {
          if (!msg.isDeleted) {
            ItemAction("Reply", painterResource(MR.images.ic_reply), onClick = onReply)
            if (msg.text.isNotBlank()) {
              ItemAction("Copy text", painterResource(MR.images.ic_draft), onClick = onCopy)
            }
            if (msg.isOutgoing && msg.text.isNotBlank()) {
              ItemAction("Edit message", painterResource(MR.images.ic_edit_filled), onClick = onEdit)
            }
            ItemAction("Select", painterResource(MR.images.ic_check_circle_filled), onClick = onSelect)
            if (msg.isOutgoing && msg.status == AirDeliveryStatus.FAILED) {
              ItemAction("Retry sending", painterResource(MR.images.ic_warning), color = primary, onClick = onRetry)
            }
            ItemAction(
              "Delete for everyone",
              painterResource(MR.images.ic_delete),
              color = MaterialTheme.colors.error,
              onClick = onDeleteForEveryone
            )
          }
          ItemAction(
            "Delete locally",
            painterResource(MR.images.ic_delete),
            color = MaterialTheme.colors.secondary,
            onClick = onDeleteLocally
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AirMessageContactInfoView(
  chatId: String,
  close: () -> Unit,
  onDeleted: () -> Unit
) {
  val airState by AirMessageManager.state.collectAsState()
  val chat = airState.chats.firstOrNull { it.id == chatId }
  val clipboard = LocalClipboardManager.current
  val primary = MaterialTheme.colors.primary

  if (chat == null) {
    LaunchedEffect(Unit) { close() }
    return
  }

  var renameInput by remember(chat.displayName) { mutableStateOf(chat.displayName) }
  var showRenameDialog by remember { mutableStateOf(false) }
  var directAddrInput by remember(chat.id) { mutableStateOf("") }
 val scope = rememberCoroutineScope()
val verifyBringIntoView = remember { BringIntoViewRequester() }

Column(
  modifier = Modifier
    .fillMaxSize()
    .imePadding()
    .verticalScroll(rememberScrollState())
    .padding(horizontal = 16.dp, vertical = 12.dp),
  verticalArrangement = Arrangement.spacedBy(14.dp),
  horizontalAlignment = Alignment.CenterHorizontally
) {

    AirPeerAvatar(
      displayName = chat.displayName,
      avatarData = chat.peerAvatar,
      isConnected = chat.isConnected,
      isConnecting = chat.isConnecting,
      size = 92.dp
    )

    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        if (chat.isVerified) {
          Icon(
            painterResource(MR.images.ic_verified_user),
            contentDescription = null,
            tint = primary,
            modifier = Modifier.size(20.dp)
          )
        }
        Text(
          text = chat.displayName,
          style = MaterialTheme.typography.h3,
          color = MaterialTheme.colors.onSurface,
          fontWeight = FontWeight.Bold
        )
        AirMessageCapsuleBadge(compact = false)
      }
      if (chat.peerFullName.isNotBlank() && chat.peerFullName != chat.displayName) {
        Text(
          text = chat.peerFullName,
          color = MaterialTheme.colors.secondary,
          fontSize = 14.sp
        )
      }
      Text(
        text = chat.statusLabel,
        color = if (chat.isConnected) Color(0xFF4CAF50) else MaterialTheme.colors.secondary,
        fontSize = 13.sp
      )
    }

       // Security & Verification card (AMSS-v1)
    val safetyCode = remember(chat.id, chat.peerEd25519Pub, chat.peerX25519Pub, chat.isConnected) {
      AirMessageManager.safetyCodeFor(chat)
    }
    var verifyInput by remember { mutableStateOf("") }
    var verifyResult by remember { mutableStateOf<Boolean?>(null) }

    if (chat.keyChangedWarning) {
      Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colors.error.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, MaterialTheme.colors.error),
        elevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          Text(
            text = "⚠ Security keys changed (possible MITM)",
            color = MaterialTheme.colors.error,
            fontWeight = FontWeight.Bold,
            fontSize = 13.5.sp
          )
          Text(
            text = "Peer identity keys changed since the last connection. Compare the AMSS-v1 safety code below with your contact before trusting this chat.",
            color = MaterialTheme.colors.onSurface,
            fontSize = 12.sp
          )
          TextButton(onClick = { AirMessageManager.dismissKeyChangedWarning(chat.id) }) {
            Text("Dismiss warning", color = MaterialTheme.colors.error)
          }
        }
      }
    }

    Surface(
      shape = RoundedCornerShape(20.dp),
      color = MaterialTheme.colors.surface,
      elevation = 0.dp,
      modifier = Modifier.fillMaxWidth()
    ) {
      Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(
            text = "AirMessage Security (${AirMessageSecurity.STANDARD_ID})",
            fontWeight = FontWeight.SemiBold,
            color = primary,
            fontSize = 13.sp
          )
          if (chat.isVerified) {
            Text(
              text = "Verified",
              color = Color(0xFF4CAF50),
              fontWeight = FontWeight.Bold,
              fontSize = 12.sp
            )
          }
        }
        Text(
          text = if (safetyCode?.sessionBound == true)
            "ML-KEM-768 + X25519 + Ed25519 • Session-bound"
          else
            "ML-KEM-768 + X25519 + Ed25519",
          color = MaterialTheme.colors.secondary,
          fontSize = 12.sp
        )

        if (safetyCode == null) {
          Text(
            text = "Connect to your peer to complete key exchange and generate the unified AMSS-v1 safety code.",
            color = MaterialTheme.colors.secondary,
            fontSize = 12.5.sp
          )
        } else {
          // 6-Emoji visual SAS
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(14.dp))
              .background(MaterialTheme.colors.background)
              .padding(vertical = 10.dp, horizontal = 12.dp),
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = safetyCode.emojiSas,
              fontSize = 24.sp,
              textAlign = TextAlign.Center
            )
          }

          // 60-digit Safety Number (click to copy)
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colors.background)
              .clickable {
                clipboard.setText(AnnotatedString(safetyCode.numeric60))
                RichHaptics.perform(HapticPattern.CLICK)
              }
              .padding(10.dp),
            contentAlignment = Alignment.Center
          ) {
            Text(
              text = safetyCode.numeric60,
              fontFamily = FontFamily.Monospace,
              fontSize = 13.sp,
              lineHeight = 20.sp,
              textAlign = TextAlign.Center,
              color = MaterialTheme.colors.onSurface
            )
          }

          Text(
            text = "Hex: ${safetyCode.hexFingerprint}",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MaterialTheme.colors.secondary
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            OutlinedButton(
              onClick = {
                clipboard.setText(AnnotatedString(safetyCode.qrVerifyUri))
                RichHaptics.perform(HapticPattern.CLICK)
              },
              modifier = Modifier.weight(1f),
              shape = RoundedCornerShape(percent = 50)
            ) {
              Text("Copy Verify Key", fontSize = 12.sp, color = primary)
            }
            OutlinedButton(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                runCatching { clipboard.shareText(safetyCode.qrVerifyUri) }
              },
              modifier = Modifier.weight(1f),
              shape = RoundedCornerShape(percent = 50)
            ) {
              Text("Share Key", fontSize = 12.sp, color = primary)
            }
          }

               // Динамическое поле ввода секретного ключа (поднимается над клавиатурой при фокусе)
     Row(
       modifier = Modifier
         .fillMaxWidth()
         .bringIntoViewRequester(verifyBringIntoView),
       verticalAlignment = Alignment.CenterVertically,
       horizontalArrangement = Arrangement.spacedBy(8.dp)
     ) {
       OutlinedTextField(
         value = verifyInput,
         onValueChange = {
           verifyInput = it
           verifyResult = null
           scope.launch { verifyBringIntoView.bringIntoView() }
         },
         placeholder = { Text("Paste peer key or 60 digits", fontSize = 12.sp) },
         singleLine = true,
         modifier = Modifier
           .weight(1f)
           .onFocusChanged { focusState ->
             if (focusState.isFocused) {
               scope.launch {
                 delay(220L)
                 verifyBringIntoView.bringIntoView()
               }
             }
           }
       )
       Button(
         onClick = {
           val ok = AirMessageManager.verifySafetyCodeInput(chat.id, verifyInput)
           verifyResult = ok
           RichHaptics.perform(if (ok) HapticPattern.SUCCESS else HapticPattern.ERROR)
         },
         shape = RoundedCornerShape(percent = 50),
         colors = ButtonDefaults.buttonColors(
           backgroundColor = primary,
           contentColor = MaterialTheme.colors.onPrimary
         )
       ) {
         Text("Verify")
       }
     }


          verifyResult?.let { ok ->
            Text(
              text = if (ok) "✓ Keys match! Channel is protected against MITM."
              else "✕ MISMATCH! Possible MITM attack — do not trust this connection.",
              color = if (ok) Color(0xFF4CAF50) else MaterialTheme.colors.error,
              fontWeight = FontWeight.SemiBold,
              fontSize = 12.5.sp
            )
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text("Mark contact as verified", color = MaterialTheme.colors.onSurface, fontSize = 14.sp)
          Switch(
            checked = chat.isVerified,
            onCheckedChange = {
              RichHaptics.perform(HapticPattern.TOGGLE_ON)
              AirMessageManager.setVerified(chat.id, it)
            },
            colors = SwitchDefaults.colors(checkedThumbColor = primary)
          )
        }
      }
    }


    // Chat Preferences card
    Surface(
      shape = RoundedCornerShape(20.dp),
      color = MaterialTheme.colors.surface,
      elevation = 0.dp,
      modifier = Modifier.fillMaxWidth()
    ) {
      Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Text("Chat Settings", fontWeight = FontWeight.SemiBold, color = primary, fontSize = 13.sp)
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clickable {
              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
              val curIdx = DISAPPEARING_STEPS.indexOf(chat.disappearingSeconds).coerceAtLeast(0)
              val nextSecs = DISAPPEARING_STEPS[(curIdx + 1) % DISAPPEARING_STEPS.size]
              AirMessageManager.setDisappearingTimer(chat.id, nextSecs)
            }
            .padding(vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text("Disappearing messages", color = MaterialTheme.colors.onSurface, fontSize = 14.sp)
          Text(
            text = formatTimerLabel(chat.disappearingSeconds),
            color = primary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text("Mute notifications", color = MaterialTheme.colors.onSurface, fontSize = 14.sp)
          Switch(
            checked = chat.isMuted,
            onCheckedChange = {
              RichHaptics.perform(HapticPattern.TOGGLE_ON)
              AirMessageManager.toggleMute(chat.id)
            },
            colors = SwitchDefaults.colors(checkedThumbColor = primary)
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          OutlinedButton(
            onClick = { showRenameDialog = true },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(percent = 50)
          ) { Text("Rename", color = primary) }
          OutlinedButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              AirMessageManager.syncLocalProfile(chat.id)
            },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(percent = 50)
          ) { Text("Sync Profile", color = primary) }
        }
      }
    }

    // Tor Onion v3 & Invite card
    Surface(
      shape = RoundedCornerShape(20.dp),
      color = MaterialTheme.colors.surface,
      elevation = 0.dp,
      modifier = Modifier.fillMaxWidth()
    ) {
      Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Text("Tor Onion v3 & Invite", fontWeight = FontWeight.SemiBold, color = primary, fontSize = 13.sp)
        Text(
          text = buildString {
            append(if (chat.isHost) "Role: Host (Tor Onion v3)" else "Role: Peer (Tor SOCKS5h)")
            if (airState.localPort > 0) append(" • Loopback :${airState.localPort}")
            append("\n${airState.torStatus}")
            if (airState.onionAddress != null) append("\nOnion: ${airState.onionAddress}")
          },
          color = MaterialTheme.colors.secondary,
          fontSize = 12.sp
        )

        var socksInput by remember(airState.torSocksPort) {
          mutableStateOf(if (airState.torSocksPort > 0) airState.torSocksPort.toString() else "9050")
        }
        var ctrlInput by remember(airState.torControlPort) {
          mutableStateOf(if (airState.torControlPort > 0) airState.torControlPort.toString() else "9051")
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          OutlinedTextField(
            value = socksInput,
            onValueChange = { socksInput = it.filter(Char::isDigit).take(5) },
            label = { Text("SOCKS5", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.weight(1f)
          )
          OutlinedTextField(
            value = ctrlInput,
            onValueChange = { ctrlInput = it.filter(Char::isDigit).take(5) },
            label = { Text("Control", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.weight(1f)
          )
          Button(
            onClick = {
              AirMessageManager.setTorPorts(
                socksInput.toIntOrNull() ?: 0,
                ctrlInput.toIntOrNull() ?: 0
              )
              RichHaptics.perform(HapticPattern.CLICK)
            },
            shape = RoundedCornerShape(percent = 50),
            colors = ButtonDefaults.buttonColors(
              backgroundColor = primary,
              contentColor = MaterialTheme.colors.onPrimary
            )
          ) {
            Text("Apply")
          }
        }

        if (!chat.isHost) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            OutlinedTextField(
              value = directAddrInput,
              onValueChange = { directAddrInput = it },
              placeholder = { Text("Override .onion (optional)", fontSize = 12.sp) },
              singleLine = true,
              modifier = Modifier.weight(1f)
            )
            Button(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                AirMessageManager.reconnectChat(chat.id, directAddrInput)
              },
              shape = RoundedCornerShape(percent = 50),
              colors = ButtonDefaults.buttonColors(
                backgroundColor = primary,
                contentColor = MaterialTheme.colors.onPrimary
              )
            ) { Text("Connect") }
          }
        } else {
          Button(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              AirMessageManager.reconnectChat(chat.id)
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(percent = 50),
            colors = ButtonDefaults.buttonColors(
              backgroundColor = primary,
              contentColor = MaterialTheme.colors.onPrimary
            )
          ) { Text("Refresh Onion v3 Service") }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          OutlinedButton(
            onClick = {
              clipboard.setText(AnnotatedString(chat.inviteUri))
              RichHaptics.perform(HapticPattern.CLICK)
            },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(percent = 50)
          ) { Text("Copy Link", color = primary) }
          OutlinedButton(
            onClick = {
              RichHaptics.perform(HapticPattern.CLICK)
              runCatching { clipboard.shareText(chat.inviteUri) }
            },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(percent = 50)
          ) { Text("Share", color = primary) }
        }
      }
    }


    // Danger zone
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      OutlinedButton(
        onClick = {
          AlertManager.shared.showAlertMsg(
            title = "Clear history?",
            text = "Delete all messages in this AirMessage chat locally?",
            onConfirm = { AirMessageManager.clearHistory(chat.id) }
          )
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50)
      ) { Text("Clear History", color = MaterialTheme.colors.secondary) }

      OutlinedButton(
        onClick = {
          AlertManager.shared.showAlertMsg(
            title = "Delete AirMessage chat?",
            text = "This removes local AirMessage history and keys for ${chat.displayName}.",
            onConfirm = {
              AirMessageManager.deleteChat(chat.id)
              onDeleted()
            }
          )
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(percent = 50)
      ) { Text("Delete Chat", color = MaterialTheme.colors.error) }
    }

    Spacer(Modifier.height(24.dp))
  }

  if (showRenameDialog) {
    AlertDialog(
      onDismissRequest = { showRenameDialog = false },
      title = { Text("Rename Contact") },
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
