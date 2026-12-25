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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.RemoteHostInfo
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.newchat.NewChatOption
import chat.simplex.common.views.newchat.NewChatView
import chat.simplex.common.views.newchat.rememberNfcPainter
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LinkProtocolMode {
  SIMPLEX,
  AIR_MESSAGE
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

/**
 * Liquid Capsule badge used across chat list rows and chat header to identify Air Message chats.
 */
@Composable
fun AirMessageCapsuleBadge(
  modifier: Modifier = Modifier,
  compact: Boolean = false
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val capsuleTint = primary.copy(alpha = if (isLight) 0.16f else 0.24f)

  LiquidGlassSurface(
    modifier = modifier,
    shape = RoundedCornerShape(percent = 50),
    cornerRadius = 12.dp,
    blurRadius = 4.dp,
    tintColor = capsuleTint,
    contentAlignment = Alignment.Center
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
        contentDescription = "Air Message",
        tint = primary,
        modifier = Modifier.size(if (compact) 11.dp else 13.dp)
      )
      Text(
        text = "Air Message",
        color = primary,
        fontSize = if (compact) 10.5.sp else 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1
      )
    }
  }
}

/**
 * Replaces the direct NewChatView(INVITE) call so users choose between SimpleX and Air Message
 * right inside the "Create 1-time link" screen.
 */
@Composable
fun CreateOneTimeLinkWithProtocolView(
  rh: RemoteHostInfo?,
  close: () -> Unit
) {
  var selectedMode by remember { mutableStateOf(LinkProtocolMode.SIMPLEX) }
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight

  Column(Modifier.fillMaxSize()) {
    // Segmented Liquid Capsule selector: SimpleX | Air Message
    LiquidGlassSurface(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 24.dp,
      blurRadius = 5.dp
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        ProtocolSegmentPill(
          label = "SimpleX",
          selected = selectedMode == LinkProtocolMode.SIMPLEX,
          primary = primary,
          isLight = isLight,
          modifier = Modifier.weight(1f),
          onClick = {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            selectedMode = LinkProtocolMode.SIMPLEX
          }
        )
        ProtocolSegmentPill(
          label = "Air Message",
          selected = selectedMode == LinkProtocolMode.AIR_MESSAGE,
          primary = primary,
          isLight = isLight,
          leadingIcon = rememberAirWavesPainter(),
          modifier = Modifier.weight(1f),
          onClick = {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            selectedMode = LinkProtocolMode.AIR_MESSAGE
          }
        )
      }
    }

    Box(Modifier.weight(1f).fillMaxWidth()) {
      when (selectedMode) {
        LinkProtocolMode.SIMPLEX -> {
          NewChatView(rh, NewChatOption.INVITE, close = close)
        }
        LinkProtocolMode.AIR_MESSAGE -> {
          AirMessageCreateInviteView(close = close)
        }
      }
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
        indication = LocalIndication.current,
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
private fun AirMessageCreateInviteView(close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  val airState by AirMessageManager.state.collectAsState()
  val nfcState = NfcBridge.state.value
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val dynamic = LocalFlexDynamicPalette.current

  var contactLabel by remember { mutableStateOf("") }
  var createdChatId by remember { mutableStateOf<String?>(null) }
  var copiedNotice by remember { mutableStateOf(false) }
  var nfcEmitting by remember { mutableStateOf(false) }

  val currentChat = airState.chats.firstOrNull { it.id == createdChatId }

  LaunchedEffect(Unit) {
    AirMessageManager.ensureLoaded()
    if (createdChatId == null) {
      val chat = AirMessageManager.createOneTimeInvite(contactLabel)
      createdChatId = chat.id
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      if (nfcEmitting) {
        NfcBridge.stop()
      }
    }
  }

  // Auto-open chat when peer connects via this 1-time link
  LaunchedEffect(currentChat?.isConnected) {
    val chat = currentChat
    if (chat != null && chat.isConnected) {
      RichHaptics.perform(HapticPattern.TOGGLE_ON)
      close()
      openAirMessageChat(chat.id)
    }
  }

  val cardBg = if (dynamic != null) {
    if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
  } else {
    lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.055f else 0.10f)
  }

  val content: @Composable () -> Unit = {
    ColumnWithScrollBar(Modifier.padding(horizontal = DEFAULT_PADDING)) {
      Spacer(Modifier.height(6.dp))

      LiquidSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        rimWidth = 8.dp,
        backgroundColor = cardBg
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(20.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          AirMessageCapsuleBadge()

          Text(
            text = "1-Time Serverless PQE Invite",
            style = MaterialTheme.typography.h6,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
            textAlign = TextAlign.Center
          )

          Text(
            text = "Direct UDP tunnel with ML-KEM-768 + X25519 post-quantum encryption. Discovers peer via BitTorrent DHT without central servers.",
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.72f),
            textAlign = TextAlign.Center
          )

          OutlinedTextField(
            value = contactLabel,
            onValueChange = {
              contactLabel = it
              createdChatId?.let { id ->
                if (it.isNotBlank()) AirMessageManager.renameChat(id, it)
              }
            },
            label = { Text("Contact name (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
          )

          if (currentChat == null) {
            CircularProgressIndicator(
              modifier = Modifier.size(28.dp),
              strokeWidth = 2.5.dp,
              color = primary
            )
          } else {
            // Compact invite link box
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colors.background.copy(alpha = 0.65f))
                .border(1.dp, primary.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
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
                color = MaterialTheme.colors.onSurface,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
              )
            }

            Text(
              text = buildString {
                append(currentChat.statusLabel)
                if (airState.localPort > 0) append(" • Local UDP :${airState.localPort}")
              },
              fontSize = 12.sp,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.65f),
              textAlign = TextAlign.Center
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
                  clipboard.shareText(currentChat.inviteUri)
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(percent = 50)
              ) {
                Text("Share", color = primary)
              }
            }

            // Share via NFC button (Android devices with NFC)
            if (appPlatform.isAndroid && NfcBridge.isSupported) {
              OutlinedButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  if (nfcEmitting) {
                    NfcBridge.stop()
                    nfcEmitting = false
                  } else {
                    NfcBridge.startShareEmitting(currentChat.inviteUri)
                    nfcEmitting = true
                  }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(percent = 50),
                border = BorderStroke(1.dp, primary.copy(alpha = 0.55f))
              ) {
                Icon(
                  painter = rememberNfcPainter(),
                  contentDescription = "Share via NFC",
                  tint = primary,
                  modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                  text = when {
                    nfcState is NfcState.ContactShared -> "Shared via NFC"
                    nfcEmitting -> "Hold near peer phone (Stop NFC)"
                    else -> "Share via NFC"
                  },
                  color = primary,
                  fontWeight = FontWeight.SemiBold
                )
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              TextButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  copiedNotice = false
                  scope.launch {
                    val fresh = AirMessageManager.createOneTimeInvite(contactLabel)
                    createdChatId = fresh.id
                    if (nfcEmitting) {
                      NfcBridge.startShareEmitting(fresh.inviteUri)
                    }
                  }
                },
                modifier = Modifier.weight(1f)
              ) {
                Text("New Link", color = MaterialTheme.colors.secondary)
              }

              TextButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  val id = currentChat.id
                  close()
                  openAirMessageChat(id)
                },
                modifier = Modifier.weight(1f)
              ) {
                Text("Open Chat", color = primary, fontWeight = FontWeight.SemiBold)
              }
            }
          }
        }
      }

      Spacer(Modifier.height(24.dp))
    }
  }

  if (LocalLiquidSettings.current != null) {
    content()
  } else {
    LiquidSettingsHost {
      content()
    }
  }
}

/**
 * Chat list row for an Air Message conversation, featuring the Liquid Capsule "Air Message" badge.
 */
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
  val previewText = lastMsg?.let { (if (it.isOutgoing) "You: " else "") + it.text } ?: chat.statusLabel

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(interactionSource = interactionSource, targetScale = 0.98f)
      .combinedClickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        onClick = onClick,
        onLongClick = onLongClick
      )
      .padding(horizontal = 14.dp, vertical = 11.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Box(modifier = Modifier.size(48.dp)) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .clip(CircleShape)
          .background(primary.copy(alpha = 0.16f))
          .border(1.dp, primary.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painter = rememberAirWavesPainter(),
          contentDescription = "Air Message",
          tint = primary,
          modifier = Modifier.size(23.dp)
        )
      }

      // Live PQE connection status dot
      Box(
        modifier = Modifier
          .size(12.dp)
          .align(Alignment.BottomEnd)
          .clip(CircleShape)
          .background(MaterialTheme.colors.surface)
          .padding(2.dp)
          .clip(CircleShape)
          .background(
            when {
              chat.isConnected -> Color(0xFF4CAF50)
              chat.isConnecting -> Color(0xFFFFB300)
              else -> MaterialTheme.colors.onSurface.copy(alpha = 0.32f)
            }
          )
      )
    }

    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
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
        color = MaterialTheme.colors.secondary,
        fontSize = 13.5.sp,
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

/**
 * Full Air Message PQE chat screen.
 */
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

  DisposableEffect(chatId) {
    AirMessageManager.setOpenChat(chatId)
    onDispose { AirMessageManager.setOpenChat(null) }
  }

  if (chat == null) {
    LaunchedEffect(Unit) { close() }
    return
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
        if (chat.messages.isEmpty()) {
          Column(
            modifier = Modifier
              .align(Alignment.Center)
              .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            AirMessageCapsuleBadge()
            Text(
              text = if (chat.isConnected) "PQE channel is active" else chat.statusLabel,
              color = MaterialTheme.colors.onSurface,
              fontWeight = FontWeight.SemiBold,
              textAlign = TextAlign.Center
            )
            Text(
              text = "Messages are encrypted end-to-end with ML-KEM-768 + X25519 + ChaCha20-Poly1305 directly between devices.",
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
        } else {
          LazyColumn(
            modifier = Modifier
              .fillMaxSize()
              .imePadding(),
            reverseLayout = true,
            contentPadding = PaddingValues(
              start = 12.dp,
              end = 12.dp,
              top = 110.dp,
              bottom = 92.dp
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            items(chat.messages.asReversed(), key = { it.id }) { msg ->
              AirMessageBubble(msg)
            }
          }
        }
      }

      // 2. Floating Liquid Glass top bar with Air Message Liquid Capsule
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
            Column(
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
              verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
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
              Text(
                text = chat.statusLabel,
                color = if (chat.isConnected) Color(0xFF4CAF50) else MaterialTheme.colors.secondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
          }
        }

        // Expandable connection & chat tools panel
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
                text = "Air Message Link & Direct LAN",
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp,
                color = MaterialTheme.colors.onSurface
              )
              if (airState.localPort > 0) {
                Text(
                  text = "Local UDP port: ${airState.localPort}" +
                    (airState.externalAddr?.let { " • External: $it" } ?: ""),
                  fontSize = 12.sp,
                  color = MaterialTheme.colors.secondary
                )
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
                      title = "Delete Air Message chat?",
                      text = "This removes local Air Message history and keys for ${chat.displayName}.",
                      onConfirm = {
                        AirMessageManager.deleteChat(chat.id)
                        close()
                      }
                    )
                  },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(percent = 50)
                ) {
                  Text("Delete", fontSize = 12.sp, color = MaterialTheme.colors.error)
                }
              }
            }
          }
        }
      }

      // 3. Floating Liquid Glass message composer
      Row(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .fillMaxWidth()
          .navigationBarsPadding()
          .imePadding()
          .padding(horizontal = 10.dp, vertical = 8.dp),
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
                text = if (chat.isConnected) "Air Message..." else "Waiting for PQE connection...",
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
              AirMessageManager.sendMessage(chat.id, text)
            },
          shape = CircleShape,
          cornerRadius = 24.dp,
          tintColor = if (canSend) primary.copy(alpha = 0.85f) else MaterialTheme.colors.surface.copy(alpha = 0.4f),
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = rememberSendArrowPainter(),
            contentDescription = "Send Air Message",
            tint = if (canSend) MaterialTheme.colors.onPrimary else MaterialTheme.colors.secondary,
            modifier = Modifier.size(20.dp)
          )
        }
      }

      if (showRenameDialog) {
        AlertDialog(
          onDismissRequest = { showRenameDialog = false },
          title = { Text("Rename Air Message Contact") },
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

@Composable
private fun AirMessageBubble(msg: AirMessageItem) {
  val bg = if (msg.isOutgoing) MaterialTheme.appColors.sentMessage else MaterialTheme.appColors.receivedMessage
  val timeText = remember(msg.timestampMs) {
    SimpleDateFormat("HH:mm", Locale.US).format(Date(msg.timestampMs))
  }
  val statusMark = when {
    !msg.isOutgoing -> ""
    msg.status == AirDeliveryStatus.SENDING -> " • Sending"
    msg.status == AirDeliveryStatus.DELIVERED -> " • ACK"
    else -> " • Failed"
  }

  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = if (msg.isOutgoing) Arrangement.End else Arrangement.Start
  ) {
    Column(
      modifier = Modifier
        .widthIn(max = 310.dp)
        .clip(
          RoundedCornerShape(
            topStart = 18.dp,
            topEnd = 18.dp,
            bottomStart = if (msg.isOutgoing) 18.dp else 6.dp,
            bottomEnd = if (msg.isOutgoing) 6.dp else 18.dp
          )
        )
        .background(bg)
        .padding(horizontal = 13.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
      Text(
        text = msg.text,
        color = MaterialTheme.colors.onSurface,
        fontSize = 15.sp
      )
      Text(
        text = "$timeText$statusMark",
        color = if (msg.status == AirDeliveryStatus.FAILED) MaterialTheme.colors.error
        else MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
        fontSize = 10.5.sp,
        modifier = Modifier.align(Alignment.End)
      )
    }
  }
}
