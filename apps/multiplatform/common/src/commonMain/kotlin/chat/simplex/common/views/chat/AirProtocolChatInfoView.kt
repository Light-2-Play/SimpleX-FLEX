package chat.simplex.common.views.chat

import InfoRow
import InfoRowEllipsis
import SectionBottomSpacer
import SectionDividerSpaced
import SectionItemView
import SectionItemViewSpaceBetween
import SectionTextFooter
import SectionView
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.usersettings.*
import chat.simplex.p2p.*
import chat.simplex.p2p.mail.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

private val AIR_TTL_CHOICES = listOf(
  0 to "Off",
  60 to "1 minute",
  300 to "5 minutes",
  3600 to "1 hour",
  86_400 to "24 hours",
  604_800 to "7 days"
)

/**
 * Native SimpleX ChatInfoView layout adapted for AirMessage (Tor Onion v3 P2P) chats.
 */
@Composable
fun AirMessageNativeChatInfoView(
  chatId: String,
  airChatId: String,
  close: () -> Unit,
  onSearchClicked: (() -> Unit)? = null,
  onDeleted: (() -> Unit)? = null
) {
  BackHandler(onBack = close)
  val airState by AirMessageManager.state.collectAsState()
  val airChat = airState.chats.firstOrNull { it.id == airChatId }

  if (airChat == null) {
    LaunchedEffect(Unit) { close() }
    return
  }

  val clipboard = LocalClipboardManager.current
  val scrollState = rememberScrollState()
  val refreshPainter = rememberVectorPainter(Icons.Default.Refresh)
  val ttlState = remember(airChat.disappearingSeconds) { mutableStateOf(airChat.disappearingSeconds) }
  val ttlValues = remember(airChat.disappearingSeconds) {
    if (AIR_TTL_CHOICES.any { it.first == airChat.disappearingSeconds }) AIR_TTL_CHOICES
    else AIR_TTL_CHOICES + (airChat.disappearingSeconds to "${airChat.disappearingSeconds}s")
  }
  val privateKeyboardEnabled = PrivateKeyboardManager.isEnabledState(chatId)
  val targetNtfMode = if (airChat.isMuted) {
    ChatSettings.defaults.enableNtfs
  } else {
    ChatSettings.defaults.enableNtfs.nextMode(false)
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colors.background)
      .statusBarsPadding()
      .verticalScroll(scrollState),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    AirProfileTopBackBar(close = close)

    AirProtocolProfileHeader(
      avatar = airChat.peerAvatar,
      displayName = airChat.displayName,
      fullName = airChat.peerFullName,
      subtitle = if (airChat.isConnected) "AirMessage • Connected (Onion v3)" else "AirMessage • ${airChat.statusLabel}",
      verified = airChat.isVerified,
      badgeContent = {
        Box(
          modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(MaterialTheme.colors.primary.copy(alpha = 0.16f))
            .border(0.7.dp, MaterialTheme.colors.primary.copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
            .padding(horizontal = 8.dp, vertical = 2.dp)
        ) {
          Text(
            text = "AIR P2P",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colors.primary
          )
        }
      }
    )

    LocalAliasEditor(
      chatId = chatId,
      initialValue = airChat.displayName,
      updateValue = { newAlias ->
        if (newAlias.isNotBlank() && newAlias.trim() != airChat.displayName) {
          AirMessageManager.renameChat(airChat.id, newAlias)
        }
      }
    )

    if (airChat.keyChangedWarning) {
      SectionDividerSpaced()
      SectionView {
        SectionItemView(click = {
          openAirVerifyCodeModal(
            contactName = airChat.displayName,
            fingerprint = AirMessageManager.securityFingerprint(airChat),
            verified = airChat.isVerified,
            onVerifyInput = { input -> AirMessageManager.verifySafetyCodeInput(airChat.id, input) },
            onSetVerified = { AirMessageManager.setVerified(airChat.id, it) }
          )
        }) {
          Icon(
            painterResource(MR.images.ic_warning),
            contentDescription = null,
            tint = WarningOrange
          )
          Spacer(Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "Peer encryption key changed",
              color = WarningOrange,
              fontWeight = FontWeight.SemiBold
            )
            Text(
              text = "Tap to re-verify safety code or dismiss",
              fontSize = 12.5.sp,
              color = MaterialTheme.colors.secondary
            )
          }
          TextButton(onClick = { AirMessageManager.dismissKeyChangedWarning(airChat.id) }) {
            Text("Dismiss")
          }
        }
      }
    }

    SectionDividerSpaced()

    // Quick action buttons matching ChatInfoLayout
    Box(
      Modifier.fillMaxWidth(),
      contentAlignment = Alignment.Center
    ) {
      Row(
        Modifier
          .widthIn(max = 460.dp)
          .fillMaxWidth()
          .padding(horizontal = DEFAULT_PADDING),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
      ) {
        val searchDisabled = onSearchClicked == null || airChat.messages.isEmpty()
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = painterResource(MR.images.ic_search),
          title = generalGetString(MR.strings.info_view_search_button),
          disabled = searchDisabled,
          disabledLook = searchDisabled,
          onClick = {
            if (appPlatform.isAndroid) close()
            onSearchClicked?.invoke()
          }
        )
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = refreshPainter,
          title = "Reconnect",
          disabled = false,
          disabledLook = false,
          onClick = {
            AirMessageManager.reconnectChat(airChat.id)
            showToast("Reconnecting Onion v3...")
          }
        )
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = painterResource(targetNtfMode.icon),
          title = stringResource(targetNtfMode.text(false)),
          disabled = false,
          disabledLook = false,
          onClick = {
            AirMessageManager.toggleMute(airChat.id)
          }
        )
      }
    }

    SectionDividerSpaced()

    // Security, Sync & Chat settings section (matching ChatInfoLayout)
    SectionView {
      VerifyCodeButton(
        contactVerified = airChat.isVerified,
        onClick = {
          openAirVerifyCodeModal(
            contactName = airChat.displayName,
            fingerprint = AirMessageManager.securityFingerprint(airChat),
            verified = airChat.isVerified,
            onVerifyInput = { input -> AirMessageManager.verifySafetyCodeInput(airChat.id, input) },
            onSetVerified = { AirMessageManager.setVerified(airChat.id, it) }
          )
        }
      )

      SettingsActionItem(
        painterResource(MR.images.ic_double_check),
        "Sync my profile",
        click = {
          AirMessageManager.syncLocalProfile(airChat.id)
          showToast("Profile update sent")
        },
        disabled = !airChat.isConnected
      )

      AirPrivateKeyboardRow(
        chatId = chatId,
        enabled = privateKeyboardEnabled
      )
    }

    SectionDividerSpaced()

    // Disappearing messages (TTL)
    SectionView {
      ExposedDropDownSettingRow(
        "Disappearing messages",
        ttlValues,
        ttlState,
        icon = painterResource(MR.images.ic_timer),
        enabled = remember { mutableStateOf(true) },
        onSelected = { secs ->
          ttlState.value = secs
          AirMessageManager.setDisappearingTimer(airChat.id, secs)
        }
      )
    }
    SectionTextFooter(stringResource(MR.strings.chat_ttl_options_footer))

    SectionDividerSpaced()

    // Encryption & Tor transport details
    SectionView(title = stringResource(MR.strings.conn_stats_section_title_servers)) {
      InfoRow("E2E encryption", "Quantum resistant (PQE)")
      InfoRow("Transport", if (airChat.isHost) "Tor Onion v3 (Host)" else "Tor Onion v3 (Client)")
      InfoRowEllipsis("Status", airChat.statusLabel) {
        clipboard.setText(AnnotatedString(airChat.statusLabel))
        showToast(generalGetString(MR.strings.copied))
      }
      if (!airChat.peerAddr.isNullOrBlank()) {
        InfoRowEllipsis("Peer address", airChat.peerAddr) {
          clipboard.setText(AnnotatedString(airChat.peerAddr))
          showToast(generalGetString(MR.strings.copied))
        }
      }
    }

    if (airChat.inviteUri.isNotBlank()) {
      SectionDividerSpaced()
      SectionView(stringResource(MR.strings.address_section_title)) {
        Box(
          modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
          contentAlignment = Alignment.Center
        ) {
          SmartLinkQRCode(uri = airChat.inviteUri)
        }
        ShareAddressButton {
          clipboard.shareText(airChat.inviteUri)
        }
      }
    }

    SectionDividerSpaced()

    // Clear & Delete section
    SectionView {
      ClearChatButton {
        AlertManager.shared.showAlertDialog(
          title = generalGetString(MR.strings.clear_chat_question),
          text = "${airChat.displayName}\n\n${generalGetString(MR.strings.clear_chat_warning)}",
          confirmText = generalGetString(MR.strings.clear_verb),
          onConfirm = {
            AirMessageManager.clearHistory(airChat.id)
            showToast("Chat cleared")
          },
          destructive = true
        )
      }
      SettingsActionItem(
        painterResource(MR.images.ic_delete),
        stringResource(MR.strings.button_delete_contact),
        click = {
          AlertManager.shared.showAlertDialog(
            title = generalGetString(MR.strings.delete_contact_question),
            text = "${airChat.displayName}\n\n${generalGetString(MR.strings.delete_contact_cannot_undo_warning)}",
            confirmText = generalGetString(MR.strings.button_delete_contact),
            onConfirm = {
              AirMessageManager.deleteChat(airChat.id)
              if (chatModel.chatId.value == chatId) {
                chatModel.chatId.value = null
                ModalManager.end.closeModals()
              }
              ntfManager.cancelNotificationsForChat(chatId)
              onDeleted?.invoke() ?: close()
            },
            destructive = true
          )
        },
        textColor = Color.Red,
        iconColor = Color.Red
      )
    }

    SectionBottomSpacer()
  }
}

/**
 * Native SimpleX ChatInfoView layout adapted for AirMessage Mail (2-Tier PQE Email) chats.
 */
@Composable
fun AirMailNativeChatInfoView(
  chatId: String,
  sessionId: String,
  close: () -> Unit,
  onSearchClicked: (() -> Unit)? = null,
  onDeleted: (() -> Unit)? = null
) {
  BackHandler(onBack = close)
  val chats by AirMailManager.chatsFlow.collectAsState()
  val messagesBySession by AirMailManager.messagesFlow.collectAsState()
  val syncStatus by AirMailManager.syncStatusFlow.collectAsState()
  val summary = chats.firstOrNull { it.sessionId == sessionId }

  if (summary == null) {
    LaunchedEffect(Unit) { close() }
    return
  }

  val clipboard = LocalClipboardManager.current
  val scrollState = rememberScrollState()
  val refreshPainter = rememberVectorPainter(Icons.Default.Refresh)
  val account = remember { AirMailManager.currentAccount() }
  val fingerprint = remember(sessionId) { AirMailManager.safetyFingerprintFor(sessionId) }
 var myInvite by remember(sessionId) { mutableStateOf<AirMailGeneratedInvite?>(null) }
  var showInviteQr by remember(sessionId) { mutableStateOf(false) }

  fun ensureInviteGenerated(): AirMailGeneratedInvite? {
    val existing = myInvite
    if (existing != null) return existing
    val created = AirMailManager.generateNewInvite()
    myInvite = created
    return created
  }
  val msgCount = messagesBySession[sessionId]?.size ?: 0

  val ttlState = remember(summary.disappearingSeconds) { mutableStateOf(summary.disappearingSeconds) }
  val ttlValues = remember(summary.disappearingSeconds) {
    if (AIR_TTL_CHOICES.any { it.first == summary.disappearingSeconds }) AIR_TTL_CHOICES
    else AIR_TTL_CHOICES + (summary.disappearingSeconds to "${summary.disappearingSeconds}s")
  }
  val privateKeyboardEnabled = PrivateKeyboardManager.isEnabledState(chatId)
  val targetNtfMode = if (summary.isMuted) {
    ChatSettings.defaults.enableNtfs
  } else {
    ChatSettings.defaults.enableNtfs.nextMode(false)
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colors.background)
      .statusBarsPadding()
      .verticalScroll(scrollState),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    AirProfileTopBackBar(close = close)

    AirProtocolProfileHeader(
      avatar = summary.peerAvatar,
      displayName = summary.peerDisplayName,
      fullName = summary.peerFullName,
      subtitle = summary.peerEmail,
      verified = summary.isVerified,
      badgeContent = { AirMailCapsuleBadge(compact = false) }
    )

    LocalAliasEditor(
      chatId = chatId,
      initialValue = summary.localAlias,
      updateValue = { newAlias ->
        if (newAlias.trim() != summary.localAlias) {
          AirMailManager.setLocalAlias(sessionId, newAlias)
        }
      }
    )

    SectionDividerSpaced()

    // Quick action buttons matching ChatInfoLayout
    Box(
      Modifier.fillMaxWidth(),
      contentAlignment = Alignment.Center
    ) {
      Row(
        Modifier
          .widthIn(max = 460.dp)
          .fillMaxWidth()
          .padding(horizontal = DEFAULT_PADDING),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
      ) {
        val searchDisabled = onSearchClicked == null || msgCount == 0
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = painterResource(MR.images.ic_search),
          title = generalGetString(MR.strings.info_view_search_button),
          disabled = searchDisabled,
          disabledLook = searchDisabled,
          onClick = {
            if (appPlatform.isAndroid) close()
            onSearchClicked?.invoke()
          }
        )
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = refreshPainter,
          title = "Sync",
          disabled = false,
          disabledLook = false,
          onClick = {
            AirMailManager.pollNow()
            showToast("Syncing AirMessage Mail...")
          }
        )
        InfoViewActionButton(
          modifier = Modifier.weight(1f),
          icon = painterResource(targetNtfMode.icon),
          title = stringResource(targetNtfMode.text(false)),
          disabled = false,
          disabledLook = false,
          onClick = {
            AirMailManager.setMuted(sessionId, !summary.isMuted)
          }
        )
      }
    }

    SectionDividerSpaced()

    // Security & Chat settings
    SectionView {
      if (fingerprint != null) {
        VerifyCodeButton(
          contactVerified = summary.isVerified,
          onClick = {
            openAirVerifyCodeModal(
              contactName = summary.effectiveName,
              fingerprint = fingerprint,
              verified = summary.isVerified,
              onVerifyInput = { input ->
                val normIn = input.filter(Char::isLetterOrDigit).lowercase()
                val normLocal = fingerprint.filter(Char::isLetterOrDigit).lowercase()
                val ok = normIn.isNotEmpty() && normIn == normLocal
                if (ok) AirMailManager.setVerified(sessionId, true)
                ok
              },
              onSetVerified = { AirMailManager.setVerified(sessionId, it) }
            )
          }
        )
      }

      SettingsActionItem(
        painterResource(MR.images.ic_double_check),
        "Send my profile update",
        click = {
          AirMailManager.syncLocalProfile(sessionId)
          showToast("Profile update queued")
        }
      )

      AirPrivateKeyboardRow(
        chatId = chatId,
        enabled = privateKeyboardEnabled
      )
    }

    SectionDividerSpaced()

    // Disappearing messages (TTL)
    SectionView {
      ExposedDropDownSettingRow(
        "Disappearing messages",
        ttlValues,
        ttlState,
        icon = painterResource(MR.images.ic_timer),
        enabled = remember { mutableStateOf(true) },
        onSelected = { secs ->
          ttlState.value = secs
          AirMailManager.setDisappearingTimer(sessionId, secs)
        }
      )
    }
    SectionTextFooter(stringResource(MR.strings.chat_ttl_options_footer))

    SectionDividerSpaced()

    // Encryption & Email transport info
    val stealthState = remember(summary.stealthPreset) { mutableStateOf(summary.stealthPreset) }
    val stealthOptions = remember {
      listOf(
        AirMailStealthPreset.OFF to AirMailStealthPreset.OFF.displayName,
        AirMailStealthPreset.STEALTH_L1 to AirMailStealthPreset.STEALTH_L1.displayName
      )
    }
    SectionView(title = stringResource(MR.strings.conn_stats_section_title_servers)) {
      InfoRow("E2E encryption", "FLEX Q1")
      ExposedDropDownSettingRow(
        "Stealth preset",
        stealthOptions,
        stealthState,
        icon = painterResource(MR.images.ic_shield),
        enabled = remember { mutableStateOf(true) },
        onSelected = { preset ->
          stealthState.value = preset
          RichHaptics.perform(HapticPattern.CLICK)
          AirMailManager.setStealthPreset(sessionId, preset)
          showToast("Stealth preset: ${preset.displayName}")
        }
      )
      InfoRowEllipsis("Peer email", summary.peerEmail) {
        clipboard.setText(AnnotatedString(summary.peerEmail))
        showToast(generalGetString(MR.strings.copied))
      }
      InfoRowEllipsis("Sync status", syncStatus) {
        clipboard.setText(AnnotatedString(syncStatus))
        showToast(generalGetString(MR.strings.copied))
      }
    }

    SectionDividerSpaced()

    // Optional per-chat File Transport Server (Cloud Storage + strict FLEX Q1 + auto-delete)
    val ftsCfg = summary.fileTransportServer
    val ftsModeState = remember(ftsCfg.mode) { mutableStateOf(ftsCfg.mode) }
    val ftsModeOptions = remember {
      AirMailFileTransportMode.entries.map { it to it.displayName }
    }
    SectionView(title = "File Transport Server") {
      ExposedDropDownSettingRow(
        "File transport",
        ftsModeOptions,
        ftsModeState,
        icon = painterResource(MR.images.ic_share_filled),
        enabled = remember { mutableStateOf(true) },
        onSelected = { mode ->
          RichHaptics.perform(HapticPattern.CLICK)
          if (mode == AirMailFileTransportMode.IMAP_CHUNKS) {
            ftsModeState.value = mode
            AirMailManager.setFileTransportServer(
              sessionId = sessionId,
              config = ftsCfg.copy(mode = AirMailFileTransportMode.IMAP_CHUNKS),
              verifyBeforeSave = false
            ) {
              showToast("File transport: IMAP Drafts")
            }
          } else {
            openAirMailFileTransportServerModal(
              sessionId = sessionId,
              contactName = summary.effectiveName,
              currentConfig = ftsCfg
            )
          }
        }
      )

      if (ftsCfg.isCloudStorageActive()) {
        InfoRow("Cloud storage", "${ftsCfg.preset.displayName} • Active")
        InfoRow("File encryption", "FLEX Q1 (2-Tier PQE + DR)")
        InfoRow("Auto-delete", if (ftsCfg.autoDeleteOnReceive) "Immediate on receive" else "Off")
        SettingsActionItem(
          painterResource(MR.images.ic_lock),
          "Configure Cloud Storage",
          click = {
            RichHaptics.perform(HapticPattern.CLICK)
            openAirMailFileTransportServerModal(
              sessionId = sessionId,
              contactName = summary.effectiveName,
              currentConfig = ftsCfg
            )
          }
        )
      }
    }
    SectionTextFooter(
      "Optional Cloud Storage server for file delivery in this chat. Every file is encrypted with FLEX Q1 (2-Tier PQE + Double Ratchet) and deleted from Cloud Storage immediately after the peer receives it."
    )

        if (account != null) {
      SectionDividerSpaced()
      SectionView(stringResource(MR.strings.address_section_title)) {
        SettingsActionItem(
          painterResource(MR.images.ic_share_filled),
          if (showInviteQr) "Hide QR code" else "Show QR code",
          click = {
            RichHaptics.perform(HapticPattern.CLICK)
            if (!showInviteQr) {
              ensureInviteGenerated()
            }
            showInviteQr = !showInviteQr
          }
        )

        if (showInviteQr) {
          val activeInvite = myInvite
          if (activeInvite != null && activeInvite.uri.isNotBlank()) {
            Box(
              modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
              contentAlignment = Alignment.Center
            ) {
              SmartLinkQRCode(uri = activeInvite.uri)
            }
          }
        }

        ShareAddressButton {
          val uri = ensureInviteGenerated()?.uri.orEmpty()
          if (uri.isNotBlank()) {
            clipboard.shareText(uri)
          }
        }

        if (appPlatform.isAndroid && NfcBridge.isSupported) {
          SettingsActionItem(
            painterResource(MR.images.ic_share_filled),
            "Share via NFC",
            click = {
              val inv = ensureInviteGenerated()
              if (inv != null) {
                openAirMailNfcShareModal(inv.uri, inv.inviteSafetyCode)
              }
            }
          )
        }
      }
    }


    SectionDividerSpaced()

    // Clear & Delete section
    SectionView {
      ClearChatButton {
        AlertManager.shared.showAlertDialog(
          title = generalGetString(MR.strings.clear_chat_question),
          text = "${summary.effectiveName}\n\n${generalGetString(MR.strings.clear_chat_warning)}",
          confirmText = generalGetString(MR.strings.clear_verb),
          onConfirm = {
            AirMailManager.clearHistory(sessionId)
            showToast("Chat cleared")
          },
          destructive = true
        )
      }
      SettingsActionItem(
        painterResource(MR.images.ic_delete),
        stringResource(MR.strings.button_delete_contact),
        click = {
          AlertManager.shared.showAlertDialog(
            title = generalGetString(MR.strings.delete_contact_question),
            text = "${summary.effectiveName}\n\n${generalGetString(MR.strings.delete_contact_cannot_undo_warning)}",
            confirmText = generalGetString(MR.strings.button_delete_contact),
            onConfirm = {
              AirMailManager.deleteSession(sessionId)
              if (chatModel.chatId.value == chatId) {
                chatModel.chatId.value = null
                ModalManager.end.closeModals()
              }
              ntfManager.cancelNotificationsForChat(chatId)
              onDeleted?.invoke() ?: close()
            },
            destructive = true
          )
        },
        textColor = Color.Red,
        iconColor = Color.Red
      )
    }

    SectionBottomSpacer()
  }
}

@Composable
private fun AirProfileTopBackBar(close: () -> Unit) {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 12.dp, vertical = 6.dp)
  ) {
    val backInteraction = remember { MutableInteractionSource() }
    LiquidSettingsCard(
      modifier = Modifier
        .align(Alignment.CenterStart)
        .size(44.dp)
        .expressivePress(backInteraction, targetScale = 0.92f),
      cornerRadius = 22.dp,
      rimWidth = 6.5.dp,
      backgroundColor = sectionCardColor()
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .clickable(
            interactionSource = backInteraction,
            indication = LocalIndication.current
          ) {
            RichHaptics.perform(HapticPattern.CLICK)
            close()
          },
        contentAlignment = Alignment.Center
      ) {
        Icon(
          imageVector = Icons.Default.ArrowBack,
          contentDescription = stringResource(MR.strings.back),
          tint = MaterialTheme.colors.primary
        )
      }
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AirProtocolProfileHeader(
  avatar: String?,
  displayName: String,
  fullName: String,
  subtitle: String,
  verified: Boolean,
  badgeContent: @Composable () -> Unit
) {
  val clipboard = LocalClipboardManager.current
  var showAvatarPreview by remember(avatar) { mutableStateOf(false) }

  if (showAvatarPreview && !avatar.isNullOrBlank()) {
    AvatarPreviewDialog(
      image = avatar,
      title = displayName.trim(),
      onDismiss = { showAvatarPreview = false }
    )
  }

  val copyText = { value: String ->
    clipboard.setText(AnnotatedString(value))
    showToast(generalGetString(MR.strings.copied))
  }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(top = 8.dp)
      .padding(horizontal = DEFAULT_PADDING),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Box(
      modifier = Modifier
        .size(192.dp)
        .clip(RoundedCornerShape(percent = 50))
        .then(
          if (!avatar.isNullOrBlank()) {
            Modifier.clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              showAvatarPreview = true
            }
          } else Modifier
        ),
      contentAlignment = Alignment.Center
    ) {
      ProfileImage(
        size = 192.dp,
        image = avatar,
        color = if (isInDarkTheme()) GroupDark else SettingsSecondaryLight
      )
    }

    Spacer(Modifier.height(14.dp))

    val cleanDisplay = displayName.trim()
    val nameText = buildAnnotatedString {
      if (verified) {
        appendInlineContent(id = "shieldIcon")
      }
      append(cleanDisplay)
    }
    val inlineContent = mapOf(
      "shieldIcon" to InlineTextContent(
        Placeholder(24.sp, 24.sp, PlaceholderVerticalAlign.TextCenter)
      ) {
        Icon(painterResource(MR.images.ic_verified_user), null, tint = MaterialTheme.colors.primary)
      }
    )

    val copyName = { copyText(cleanDisplay) }
    Text(
      text = nameText,
      inlineContent = inlineContent,
      style = MaterialTheme.typography.h1.copy(fontWeight = FontWeight.Normal),
      textAlign = TextAlign.Center,
      maxLines = 3,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier
        .fillMaxWidth()
        .combinedClickable(onClick = copyName, onLongClick = copyName)
        .onRightClick(copyName)
    )

    val cleanFull = fullName.trim()
    if (cleanFull.isNotEmpty() && cleanFull != cleanDisplay) {
      val copyFull = { copyText(cleanFull) }
      Text(
        text = cleanFull,
        style = MaterialTheme.typography.h2,
        color = MaterialTheme.colors.onBackground,
        textAlign = TextAlign.Center,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
          .padding(top = DEFAULT_PADDING_HALF)
          .combinedClickable(onClick = copyFull, onLongClick = copyFull)
          .onRightClick(copyFull)
      )
    }

    Spacer(Modifier.height(8.dp))
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      badgeContent()
      if (subtitle.isNotBlank()) {
        val copySub = { copyText(subtitle) }
        Text(
          text = subtitle,
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.primary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.combinedClickable(onClick = copySub, onLongClick = copySub)
        )
      }
    }
    Spacer(Modifier.height(6.dp))
  }
}

@Composable
private fun AirPrivateKeyboardRow(chatId: String, enabled: Boolean) {
  SectionItemViewSpaceBetween(
    click = {
      val next = !enabled
      RichHaptics.perform(if (next) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
      PrivateKeyboardManager.setEnabled(chatId, next)
    }
  ) {
    Row(
      modifier = Modifier.weight(1f).padding(end = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Icon(
        painterResource(MR.images.ic_lock),
        contentDescription = null,
        tint = if (enabled) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
      )
      Text(
        text = "Private Keyboard",
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
    DefaultSwitch(
      checked = enabled,
      onCheckedChange = { next ->
        RichHaptics.perform(if (next) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
        PrivateKeyboardManager.setEnabled(chatId, next)
      }
    )
  }
}

private fun openAirMailFileTransportServerModal(
  sessionId: String,
  contactName: String,
  currentConfig: AirMailFileTransportServerConfig
) {
  ModalManager.end.showModalCloseable { close ->
    val presetState = remember { mutableStateOf(currentConfig.preset) }
    val presetOptions = remember {
      AirMailCloudStoragePreset.entries.map { it to it.displayName }
    }
    var webdavUrl by remember { mutableStateOf(currentConfig.effectiveBaseUrl()) }
    var username by remember { mutableStateOf(currentConfig.username) }
    var appPassword by remember { mutableStateOf(currentConfig.appPassword) }
    var remoteDir by remember {
      mutableStateOf(currentConfig.remoteDir.ifBlank { "/simplex_flex_files" })
    }
    var autoDelete by remember { mutableStateOf(currentConfig.autoDeleteOnReceive) }
    var syncWithPeer by remember { mutableStateOf(currentConfig.syncConfigWithPeer) }
    var isVerifying by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }

    val enabledState = remember(isVerifying) { mutableStateOf(!isVerifying) }

    Box(
      modifier = Modifier
        .fillMaxSize()
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(DEFAULT_PADDING),
      contentAlignment = Alignment.Center
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 460.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        Text(
          text = "File Transport Server",
          style = MaterialTheme.typography.h1,
          fontWeight = FontWeight.SemiBold,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth()
        )
        Text(
          text = "Connect a Cloud Storage (WebDAV) disk for file transfers with $contactName. All files are encrypted with FLEX Q1 (2-Tier PQE + Double Ratchet) and auto-deleted from the cloud as soon as the recipient downloads them.",
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.secondary,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth()
        )

        SectionView("Cloud Storage") {
          ExposedDropDownSettingRow(
            "Provider",
            presetOptions,
            presetState,
            icon = painterResource(MR.images.ic_share_filled),
            enabled = enabledState,
            onSelected = { preset ->
              presetState.value = preset
              statusError = null
              if (preset.defaultWebdavUrl.isNotEmpty()) {
                webdavUrl = preset.defaultWebdavUrl
              }
            }
          )
        }

        if (presetState.value == AirMailCloudStoragePreset.NEXTCLOUD ||
          presetState.value == AirMailCloudStoragePreset.CUSTOM_WEBDAV
        ) {
          OutlinedTextField(
            value = webdavUrl,
            onValueChange = {
              webdavUrl = it
              statusError = null
            },
            label = { Text("WebDAV URL (https://.../remote.php/dav/files/user)") },
            singleLine = true,
            enabled = !isVerifying,
            modifier = Modifier.fillMaxWidth()
          )
        }

        OutlinedTextField(
          value = username,
          onValueChange = {
            username = it
            statusError = null
          },
          label = { Text("Username / Email") },
          singleLine = true,
          enabled = !isVerifying,
          modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
          value = appPassword,
          onValueChange = {
            appPassword = it
            statusError = null
          },
          label = { Text("App Password") },
          singleLine = true,
          enabled = !isVerifying,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
          value = remoteDir,
          onValueChange = {
            remoteDir = it
            statusError = null
          },
          label = { Text("Drop Folder Path") },
          singleLine = true,
          enabled = !isVerifying,
          modifier = Modifier.fillMaxWidth()
        )

        SectionView {
          SectionItemViewSpaceBetween(
            click = {
              if (!isVerifying) {
                autoDelete = !autoDelete
                RichHaptics.perform(if (autoDelete) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
              }
            }
          ) {
            Text(
              text = "Auto-delete from cloud on receive",
              modifier = Modifier.weight(1f).padding(end = 12.dp)
            )
            DefaultSwitch(
              checked = autoDelete,
              onCheckedChange = {
                autoDelete = it
                RichHaptics.perform(if (it) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
              },
              enabled = !isVerifying
            )
          }

          SectionItemViewSpaceBetween(
            click = {
              if (!isVerifying) {
                syncWithPeer = !syncWithPeer
                RichHaptics.perform(if (syncWithPeer) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
              }
            }
          ) {
            Text(
              text = "Share server config with peer (FLEX Q1)",
              modifier = Modifier.weight(1f).padding(end = 12.dp)
            )
            DefaultSwitch(
              checked = syncWithPeer,
              onCheckedChange = {
                syncWithPeer = it
                RichHaptics.perform(if (it) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
              },
              enabled = !isVerifying
            )
          }
        }

        if (statusError != null) {
          Text(
            text = statusError!!,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colors.error,
            modifier = Modifier.fillMaxWidth()
          )
        }

        Button(
          onClick = {
            if (isVerifying) return@Button
            isVerifying = true
            statusError = null
            val cfg = AirMailFileTransportServerConfig(
              mode = AirMailFileTransportMode.CLOUD_STORAGE,
              preset = presetState.value,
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
                RichHaptics.perform(HapticPattern.SUCCESS)
                showToast("Cloud Storage active (FLEX Q1 + Auto-Delete)")
                close()
              }.onFailure { err ->
                RichHaptics.perform(HapticPattern.ERROR)
                statusError = err.message ?: "Cloud Storage verification failed"
              }
            }
          },
          enabled = !isVerifying && username.isNotBlank() && appPassword.isNotBlank(),
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp)
        ) {
          Text(if (isVerifying) "Verifying Cloud Storage..." else "Verify & Save")
        }

        if (currentConfig.isCloudStorageActive()) {
          OutlinedButton(
            onClick = {
              if (isVerifying) return@OutlinedButton
              RichHaptics.perform(HapticPattern.CLICK)
              AirMailManager.setFileTransportServer(
                sessionId = sessionId,
                config = currentConfig.copy(mode = AirMailFileTransportMode.IMAP_CHUNKS),
                verifyBeforeSave = false
              ) {
                showToast("Switched back to IMAP Drafts Chunks")
                close()
              }
            },
            enabled = !isVerifying,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
          ) {
            Text("Disable Cloud Storage (Use IMAP Drafts)")
          }
        }
      }
    }
  }
}


private fun openAirVerifyCodeModal(
  contactName: String,
  fingerprint: String,
  verified: Boolean,
  onVerifyInput: (String) -> Boolean,
  onSetVerified: (Boolean) -> Unit
) {
  ModalManager.end.showModalCloseable { close ->
    var isVerified by remember { mutableStateOf(verified) }
    var inputCode by remember { mutableStateOf("") }
    var checkResult by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current

    Box(
      modifier = Modifier
        .fillMaxSize()
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(DEFAULT_PADDING),
      contentAlignment = Alignment.Center
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 460.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
      ) {
        Text(
          text = "Verify $contactName",
          style = MaterialTheme.typography.h1,
          fontWeight = FontWeight.SemiBold,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth()
        )
        Text(
          text = "Compare this safety code with $contactName over another trusted channel to verify end-to-end encryption.",
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.secondary,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth()
        )

        SectionView("Safety Code") {
          SectionItemView(click = {
            clipboard.setText(AnnotatedString(fingerprint))
            showToast(generalGetString(MR.strings.copied))
          }) {
            Text(
              text = fingerprint,
              fontFamily = FontFamily.Monospace,
              fontWeight = FontWeight.SemiBold,
              fontSize = 14.sp,
              color = MaterialTheme.colors.onSurface,
              textAlign = TextAlign.Center,
              modifier = Modifier.fillMaxWidth()
            )
          }
        }

        OutlinedTextField(
          value = inputCode,
          onValueChange = {
            inputCode = it
            checkResult = null
          },
          label = { Text("Paste peer safety code to compare") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth()
        )

        if (checkResult != null) {
          Text(
            text = checkResult!!,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            color = if (isVerified) MaterialTheme.colors.primary else MaterialTheme.colors.error,
            modifier = Modifier.fillMaxWidth()
          )
        }

        Button(
          onClick = {
            val ok = onVerifyInput(inputCode)
            if (ok) {
              isVerified = true
              checkResult = "Safety code matches — contact verified"
              RichHaptics.perform(HapticPattern.SUCCESS)
            } else {
              checkResult = "Code does not match"
              RichHaptics.perform(HapticPattern.ERROR)
            }
          },
          enabled = inputCode.isNotBlank(),
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp)
        ) {
          Text("Compare & Verify")
        }

        SectionView {
          SectionItemViewSpaceBetween(
            click = {
              isVerified = !isVerified
              onSetVerified(isVerified)
            }
          ) {
            Text(if (isVerified) "Contact Verified" else "Mark Contact Verified")
            DefaultSwitch(
              checked = isVerified,
              onCheckedChange = {
                isVerified = it
                onSetVerified(it)
              }
            )
          }
        }
      }
    }
  }
}

