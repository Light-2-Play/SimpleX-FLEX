package chat.simplex.p2p

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
private fun rememberSendArrowPainter(): Painter {
  val vector = remember {
    ImageVector.Builder(
      name = "AirSend",
      defaultWidth = 24.dp,
      defaultHeight = 24.dp,
      viewportWidth = 24f,
      viewportHeight = 24f
    ).apply {
      path(fill = SolidColor(Color.Black)) {
        moveTo(3f, 20f)
        lineTo(21f, 12f)
        lineTo(3f, 4f)
        lineTo(3f, 10f)
        lineTo(15f, 12f)
        lineTo(3f, 14f)
        close()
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
    lastMsg != null -> (if (lastMsg.isOutgoing) "You: " else "") + lastMsg.text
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

@Composable
fun AirMessageChatView(
  chatId: String,
  close: () -> Unit
) {
  val airState by AirMessageManager.state.collectAsState()
  val chat = airState.chats.firstOrNull { it.id == chatId }
  val clipboard = LocalClipboardManager.current
  val primary = MaterialTheme.colors.primary
  val backdropState = rememberChatBackdropState()

  var draft by remember { mutableStateOf("") }
  var showConnectionTools by remember { mutableStateOf(false) }
  var directAddrInput by remember { mutableStateOf("") }
  var renameInput by remember(chat?.displayName) { mutableStateOf(chat?.displayName.orEmpty()) }
  var showRenameDialog by remember { mutableStateOf(false) }
  var showSearch by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }

  var replyingTo by remember { mutableStateOf<AirMessageItem?>(null) }
  var editingMsg by remember { mutableStateOf<AirMessageItem?>(null) }
  var selectedMsg by remember { mutableStateOf<AirMessageItem?>(null) }

  DisposableEffect(chatId) {
    AirMessageManager.setOpenChat(chatId)
    onDispose {
      AirMessageManager.sendTyping(chatId, false)
      AirMessageManager.setOpenChat(null)
    }
  }

  LaunchedEffect(draft, chat?.isConnected) {
    if (chat?.isConnected == true && draft.isNotBlank() && editingMsg == null) {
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
    else chat.messages.filter { !it.isDeleted && it.text.contains(q, ignoreCase = true) }
  }

  CompositionLocalProvider(LocalChatBackdrop provides backdropState) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(canvasColorForCurrentTheme())
    ) {
      // 1. Messages list captured for Liquid Glass refraction
      Box(
        modifier = Modifier
          .fillMaxSize()
          .captureChatBackdrop(backdropState)
          .background(canvasColorForCurrentTheme())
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
            modifier = Modifier
              .fillMaxSize()
              .imePadding(),
            reverseLayout = true,
            contentPadding = PaddingValues(
              start = 12.dp,
              end = 12.dp,
              top = if (showSearch) 168.dp else 112.dp,
              bottom = if (replyingTo != null || editingMsg != null) 142.dp else 92.dp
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
                }
              )
            }
          }
        }
      }

      // 2. Floating Liquid Glass top bar with Contact Nickname + AirMessage badge
      Column(
        modifier = Modifier
          .align(Alignment.TopCenter)
          .fillMaxWidth()
          .statusBarsPadding()
          .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
      ) {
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
              .heightIn(min = 48.dp)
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
                .padding(horizontal = 10.dp, vertical = 6.dp),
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
        }

        if (showSearch) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            cornerRadius = 20.dp,
            blurRadius = 5.dp
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              BasicTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                textStyle = TextStyle(color = MaterialTheme.colors.onSurface, fontSize = 14.sp),
                cursorBrush = SolidColor(primary),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                  if (searchQuery.isEmpty()) {
                    Text("Search messages...", color = MaterialTheme.colors.secondary, fontSize = 14.sp)
                  }
                  inner()
                }
              )
              Text(
                text = "Close",
                color = primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable {
                  searchQuery = ""
                  showSearch = false
                }
              )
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
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
              ) {
                Column {
                  Text(
                    text = chat.displayName + (if (chat.peerFullName.isNotBlank()) " (${chat.peerFullName})" else ""),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = MaterialTheme.colors.onSurface
                  )
                  Text(
                    text = buildString {
                      append("Protocol: AirMessage PQE")
                      if (airState.localPort > 0) append(" • UDP :${airState.localPort}")
                    },
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colors.secondary
                  )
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
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showSearch = !showSearch
                    showConnectionTools = false
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Search", fontSize = 12.sp, color = primary)
                }
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                    val curIdx = DISAPPEARING_STEPS.indexOf(chat.disappearingSeconds).coerceAtLeast(0)
                    val nextSecs = DISAPPEARING_STEPS[(curIdx + 1) % DISAPPEARING_STEPS.size]
                    AirMessageManager.setDisappearingTimer(chat.id, nextSecs)
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Timer: ${formatTimerLabel(chat.disappearingSeconds)}", fontSize = 12.sp, color = primary)
                }
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    AirMessageManager.syncLocalProfile(chat.id)
                    showConnectionTools = false
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Sync Profile", fontSize = 11.5.sp, color = primary, maxLines = 1)
                }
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
                ) {
                  Text("Copy Link", fontSize = 12.sp, color = primary)
                }
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showRenameDialog = true
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Rename", fontSize = 12.sp, color = primary)
                }
                OutlinedButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                    AlertManager.shared.showAlertMsg(
                      title = "Clear history?",
                      text = "Delete all messages in this AirMessage chat locally?",
                      onConfirm = {
                        AirMessageManager.clearHistory(chat.id)
                        showConnectionTools = false
                      }
                    )
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Clear", fontSize = 12.sp, color = MaterialTheme.colors.secondary)
                }
              }

              OutlinedButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                  AlertManager.shared.showAlertMsg(
                    title = "Delete AirMessage chat?",
                    text = "This removes local AirMessage history and keys for ${chat.displayName}.",
                    onConfirm = {
                      AirMessageManager.deleteChat(chat.id)
                      close()
                    }
                  )
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(percent = 50)
              ) {
                Text("Delete Chat", fontSize = 12.sp, color = MaterialTheme.colors.error)
              }
            }
          }
        }
      }

      // 3. Floating Liquid Glass composer with Reply / Edit banner
      Column(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .fillMaxWidth()
          .navigationBarsPadding()
          .imePadding()
          .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        val bannerTitle = when {
          editingMsg != null -> "Editing message"
          replyingTo != null -> "Reply to ${if (replyingTo!!.isOutgoing) "You" else chat.displayName}"
          else -> null
        }
        val bannerBody = editingMsg?.text ?: replyingTo?.text

        if (bannerTitle != null && bannerBody != null) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            cornerRadius = 16.dp,
            blurRadius = 5.dp
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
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
              Text(
                text = "✕",
                color = MaterialTheme.colors.secondary,
                fontSize = 16.sp,
                modifier = Modifier
                  .clickable {
                    replyingTo = null
                    if (editingMsg != null) {
                      editingMsg = null
                      draft = ""
                    }
                  }
                  .padding(4.dp)
              )
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          LiquidGlassSurface(
            modifier = Modifier
              .weight(1f)
              .heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            cornerRadius = 24.dp,
            blurRadius = 5.5.dp,
            contentAlignment = Alignment.CenterStart
          ) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
              if (draft.isEmpty()) {
                Text(
                  text = if (chat.isConnected) "AirMessage..." else "Waiting for PQE connection...",
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.5f),
                  fontSize = 15.sp
                )
              }
              BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = TextStyle(
                  color = MaterialTheme.colors.onSurface,
                  fontSize = 15.sp
                ),
                cursorBrush = SolidColor(primary),
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
              )
            }
          }

          val canSend = draft.isNotBlank() && chat.isConnected
          LiquidGlassSurface(
            modifier = Modifier
              .size(48.dp)
              .clickable(enabled = canSend) {
                RichHaptics.perform(HapticPattern.CLICK)
                val text = draft
                draft = ""
                val editTarget = editingMsg
                if (editTarget != null) {
                  editingMsg = null
                  AirMessageManager.editMessage(chat.id, editTarget.id, text)
                } else {
                  val replyId = replyingTo?.id
                  replyingTo = null
                  AirMessageManager.sendMessage(chat.id, text, replyToId = replyId)
                }
              },
            shape = CircleShape,
            cornerRadius = 24.dp,
            tintColor = if (canSend) primary.copy(alpha = 0.85f) else MaterialTheme.colors.surface.copy(alpha = 0.4f),
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = rememberSendArrowPainter(),
              contentDescription = "Send AirMessage",
              tint = if (canSend) MaterialTheme.colors.onPrimary else MaterialTheme.colors.secondary,
              modifier = Modifier.size(20.dp)
            )
          }
        }
      }

      // 4. Message context menu (Reactions, Reply, Copy, Edit, Delete)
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

                TextButton(
                  onClick = {
                    clipboard.setText(AnnotatedString(activeMsg.text))
                    selectedMsg = null
                  },
                  modifier = Modifier.fillMaxWidth()
                ) { Text("Copy text", modifier = Modifier.fillMaxWidth()) }

                if (activeMsg.isOutgoing) {
                  TextButton(
                    onClick = {
                      replyingTo = null
                      editingMsg = activeMsg
                      draft = activeMsg.text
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
                ) { Text("Delete for everyone", color = MaterialTheme.colors.error, modifier = Modifier.fillMaxWidth()) }
              }

              TextButton(
                onClick = {
                  AirMessageManager.deleteMessage(chat.id, activeMsg.id, forEveryone = false)
                  selectedMsg = null
                },
                modifier = Modifier.fillMaxWidth()
              ) { Text("Delete locally", color = MaterialTheme.colors.secondary, modifier = Modifier.fillMaxWidth()) }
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
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AirMessageBubble(
  msg: AirMessageItem,
  onLongPress: () -> Unit,
  onReactionTap: (String) -> Unit,
  onRetryTap: () -> Unit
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
        .widthIn(max = 296.dp)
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
        verticalArrangement = Arrangement.spacedBy(4.dp)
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
          if (!msg.attachmentName.isNullOrEmpty()) {
            Text(
              text = "📎 ${msg.attachmentName}",
              color = primary,
              fontSize = 13.sp,
              fontWeight = FontWeight.Medium
            )
          }
          Text(
            text = msg.text,
            color = MaterialTheme.colors.onSurface,
            fontSize = 15.sp
          )
        }

        Row(
          modifier = Modifier.align(Alignment.End),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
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
            border = BorderStroke(0.75.dp, if (isMine) primary.copy(alpha = 0.5f) else MaterialTheme.colors.onSurface.copy(alpha = 0.14f)),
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
