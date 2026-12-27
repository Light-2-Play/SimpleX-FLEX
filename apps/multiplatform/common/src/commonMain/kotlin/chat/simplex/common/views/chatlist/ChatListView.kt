package chat.simplex.common.views.chatlist

import LocalCardScreen
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import chat.simplex.common.AppLock
import chat.simplex.common.BuildConfigCommon
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.model.ChatController.stopRemoteHostAndReloadHosts
import chat.simplex.common.ui.theme.*
import SectionItemView
import chat.simplex.common.views.helpers.*
import chat.simplex.common.platform.*
import chat.simplex.common.views.call.Call
import chat.simplex.common.views.chat.item.*
import chat.simplex.common.views.chat.topPaddingToContent
import chat.simplex.common.views.badges.*
import chat.simplex.common.views.newchat.*
import chat.simplex.common.views.onboarding.*
import chat.simplex.common.views.usersettings.*
import chat.simplex.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import chat.simplex.common.views.ai.*
import chat.simplex.p2p.*
import chat.simplex.common.views.call.CallMediaType
import chat.simplex.common.views.chat.startChatCall
import chat.simplex.p2p.mail.AirMailManager
import chat.simplex.p2p.mail.AirMailProfilePayload
import chat.simplex.common.views.usersettings.AirMailChatListRow
import chat.simplex.common.views.usersettings.openAirMailHub
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailManager
import chat.simplex.p2p.mail.AirMailProfilePayload


// Векторная иконка щита в щите с молнией (кэшируется в памяти)
val ShieldIcon: ImageVector by lazy {
  ImageVector.Builder(
    name = "ShieldShieldBolt",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f
  ).apply {
    // 1. Внешний щит (контур)
    path(
      stroke = SolidColor(Color.White),
      strokeLineWidth = 1.5f,
      strokeLineCap = StrokeCap.Round,
      strokeLineJoin = StrokeJoin.Round
    ) {
      moveTo(12f, 2f)
      lineTo(4f, 5.5f)
      verticalLineTo(11f)
      curveTo(4f, 16.3f, 7.4f, 21.2f, 12f, 22.4f)
      curveTo(16.6f, 21.2f, 20f, 16.3f, 20f, 11f)
      verticalLineTo(5.5f)
      lineTo(12f, 2f)
      close()
    }

    // 2. Внутренний щит (контур)
    path(
      stroke = SolidColor(Color.White),
      strokeLineWidth = 1.2f,
      strokeLineCap = StrokeCap.Round,
      strokeLineJoin = StrokeJoin.Round
    ) {
      moveTo(12f, 5.5f)
      lineTo(6.5f, 8f)
      verticalLineTo(11.5f)
      curveTo(6.5f, 15.2f, 8.8f, 18.7f, 12f, 19.7f)
      curveTo(15.2f, 18.7f, 17.5f, 15.2f, 17.5f, 11.5f)
      verticalLineTo(8f)
      lineTo(12f, 5.5f)
      close()
    }

    // 3. Молния по центру (заливка)
    path(
      fill = SolidColor(Color.White)
    ) {
      moveTo(12.3f, 8.5f)
      lineTo(9.5f, 12.5f)
      lineTo(11.7f, 12.5f)
      lineTo(10.9f, 17.0f)
      lineTo(15.0f, 11.5f)
      lineTo(12.5f, 11.5f)
      lineTo(13.7f, 8.5f)
      close()
    }
  }.build()
}

// Мост для вызова диалога и передачи статуса подключения
object ByeDpiBridge {
  var showDialog: (() -> Unit)? = null
  val isRunning = mutableStateOf(false)
}

enum class PresetTagKind { GROUP_REPORTS, FAVORITES, CONTACTS, GROUPS, CHANNELS, BUSINESS, NOTES }

sealed class ActiveFilter {
  data class PresetTag(val tag: PresetTagKind) : ActiveFilter()
  data class UserTag(val tag: ChatTag) : ActiveFilter()
  data object Unread: ActiveFilter()
}

private fun renewalPrice(): String? {
  val badgeState = BadgeModel.badgeState.value ?: return null
  val subscription = badgeState.subscription ?: return null
  return BadgeStore.subscriptionPrice(badgeState.badgeType, subscription.planMonths)
}

private fun renewalFailure(): String {
  val issueError = BadgeModel.badgeState.value?.issueError ?: return generalGetString(MR.strings.badges_renewal_failed_unknown)
  return issueError.reason.text
}

@Composable
private fun BadgeAlertBanner(title: String, subtitle: String, warning: Boolean = false) {
  SupportSimpleXBanner(
    title = title,
    subtitle = subtitle,
    warning = warning,
    onTap = { ModalManager.start.showCustomModal(id = ModalViewId.BADGES) { close -> BadgesView(ModalManager.start, close) } },
    onDismiss = { showBadgeAlertDismissAlert(title) }
  )
}

private fun showBadgeAlertDismissAlert(title: String) {
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = title,
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          withBGApi { chatModel.controller.ackBadgeAlert(snooze = true) }
        }) {
          Text(stringResource(MR.strings.badges_remind_me_later), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          withBGApi { chatModel.controller.ackBadgeAlert(snooze = false) }
        }) {
          Text(stringResource(MR.strings.badges_dismiss), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
        }) {
          Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
      }
    }
  )
}

private fun showSupportSimpleXDismissAlert() {
  AlertManager.shared.showAlertMsg(
    title = generalGetString(MR.strings.badges_banner_title),
    text = generalGetString(MR.strings.badges_banner_dismiss_message),
    onConfirm = { appPrefs.supporterBannerShown.set(true) }
  )
}

private fun showNewChatSheet(oneHandUI: State<Boolean>) {
  connectProgressManager.cancelConnectProgress()
  ModalManager.start.closeModals()
  ModalManager.end.closeModals()
  chatModel.newChatSheetVisible.value = true
  ModalManager.start.showCustomModal { close ->
    val close = {
      chatModel.newChatSheetVisible.value = false
      close()
    }
    ModalView(close, showAppBar = !oneHandUI.value) {
      if (appPlatform.isAndroid) {
        BackHandler {
          close()
        }
      }
      NewChatSheet(rh = chatModel.currentRemoteHost.value, close)
      DisposableEffect(Unit) {
        onDispose {
          chatModel.newChatSheetVisible.value = false
        }
      }
    }
  }
}

@Composable
fun ToggleChatListCard() {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val onClose = {
    appPrefs.oneHandUICardShown.set(true)
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.one_hand_ui),
      text = generalGetString(MR.strings.one_hand_ui_change_instruction),
    )
  }
  val activeBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.97f)
    .copy(alpha = appPrefs.inAppBarsAlpha.get())
  val selectedBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.92f)
  Row(
    Modifier
      .padding(horizontal = 16.dp, vertical = 12.dp)
      .fillMaxWidth()
      .height(IntrinsicSize.Min)
      .clip(RoundedCornerShape(percent = 50)),
    horizontalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    ToolbarSegment(
      icon = MR.images.ic_mobile_3,
      text = stringResource(MR.strings.one_hand_ui_bottom_bar),
      isSelected = oneHandUI.value,
      selectedBg = selectedBg,
      activeBg = activeBg,
      modifier = Modifier.weight(1f)
    ) { appPrefs.oneHandUI.set(true) }
    Box(Modifier.weight(1f).fillMaxHeight()) {
      ToolbarSegment(
        icon = MR.images.ic_mobile_4,
        text = stringResource(MR.strings.one_hand_ui_top_bar),
        isSelected = !oneHandUI.value,
        selectedBg = selectedBg,
        activeBg = activeBg,
        modifier = Modifier.fillMaxSize()
      ) { appPrefs.oneHandUI.set(false) }
      Icon(
        painterResource(MR.images.ic_close), null,
        Modifier
          .align(Alignment.CenterEnd)
          .padding(end = 4.dp)
          .clip(CircleShape)
          .clickable(onClick = onClose)
          .padding(8.dp)
          .size(16.dp),
        tint = MaterialTheme.colors.secondary
      )
    }
  }
}

@Composable
private fun ToolbarSegment(
  icon: ImageResource,
  text: String,
  isSelected: Boolean,
  selectedBg: Color,
  activeBg: Color,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  Row(
    modifier
      .fillMaxHeight()
      .background(if (isSelected) selectedBg else activeBg)
      .then(if (!isSelected) Modifier.clickable(onClick = onClick) else Modifier)
      .padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(
      painterResource(icon), null, Modifier.size(20.dp),
      tint = if (isSelected) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
    )
    Spacer(Modifier.width(8.dp))
    Text(
      text,
      color = if (isSelected) MaterialTheme.colors.secondary else MaterialTheme.colors.onBackground,
      style = MaterialTheme.typography.body1
    )
  }
}

// Spec: spec/client/chat-list.md#ChatListView
@Composable
fun ChatListView(chatModel: ChatModel, userPickerState: MutableStateFlow<AnimatedViewState>, setPerformLA: (Boolean) -> Unit, stopped: Boolean) {
  val oneHandUI = remember { appPrefs.oneHandUI.state }

  LaunchedEffect(Unit) {
    if (noticesShown) return@LaunchedEffect
    val showWhatsNew = shouldShowWhatsNew(chatModel)
    val showUpdatedConditions = chatModel.conditions.value.conditionsAction?.shouldShowNotice ?: false
    if (showWhatsNew || showUpdatedConditions) {
      platform.androidLoadPlayStoreCountry()
      delay(1000L)
      noticesShown = true
      ModalManager.center.showCustomModal { close -> WhatsNewView(close = close, updatedConditions = showUpdatedConditions) }
    }
  }

  if (appPlatform.isDesktop) {
    KeyChangeEffect(chatModel.chatId.value) {
      if (chatModel.chatId.value != null && !ModalManager.end.isLastModalOpen(ModalViewId.SECONDARY_CHAT)) {
        ModalManager.end.closeModalsExceptFirst()
      }
      AudioPlayer.stop()
      VideoPlayerHolder.stopAll()
    }
  }
  val searchText = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  val listState = rememberLazyListState(lazyListState.first, lazyListState.second)
  val chatListBackdropState = rememberChatBackdropState()
  val chatListSettingsState = rememberLiquidSettingsState(chatListBackdropState)
  val userPickerBackdropState = rememberChatBackdropState()
  val liquidMenuHostState = rememberLiquidMenuHostState()

  val isLightTheme = MaterialTheme.colors.isLight
  val userPickerStateValue by userPickerState.collectAsState()
  val isUserPickerActive = userPickerStateValue != AnimatedViewState.GONE
  LaunchedEffect(isUserPickerActive, isLightTheme) {
    chatListBackdropState.paused = isUserPickerActive
    userPickerBackdropState.freezeCapture = isUserPickerActive
    userPickerBackdropState.invalidateFrozenCapture()
  }

  CompositionLocalProvider(
    LocalChatBackdrop provides chatListBackdropState,
    LocalLiquidSettings provides chatListSettingsState,
    LocalLiquidMenuHost provides liquidMenuHostState
  ) {
    Box(
      Modifier
        .fillMaxSize()
        .captureChatBackdrop(if (isUserPickerActive) userPickerBackdropState else null)
        .background(MaterialTheme.colors.background)
    ) {
      ChatListWithLoadingScreen(searchText, listState)
      if (oneHandUI.value) {
        Column(Modifier.align(Alignment.BottomCenter)) {
          ChatListToolbar(
            userPickerState,
            listState,
            stopped,
            setPerformLA,
          )
        }
      } else {
        Column {
          ChatListToolbar(
            userPickerState,
            listState,
            stopped,
            setPerformLA,
          )
        }
        if (searchText.value.text.isEmpty() && !chatModel.desktopNoUserNoRemote && chatModel.chatRunning.value == true) {
          NewChatSheetFloatingButton(oneHandUI, stopped)
        }
      }
      LiquidMenuOverlay(liquidMenuHostState)
    }

    if (searchText.value.text.isEmpty()) {
      if (appPlatform.isDesktop && !oneHandUI.value) {
        val call = remember { chatModel.activeCall }.value
        if (call != null) {
          ActiveCallInteractiveArea(call)
        }
      }
    }
    if (appPlatform.isAndroid) {
      val wasAllowedToSetupNotifications = rememberSaveable { mutableStateOf(false) }
      val canEnableNotifications = remember { derivedStateOf { chatModel.chatRunning.value == true } }
      if (wasAllowedToSetupNotifications.value || canEnableNotifications.value) {
        SetNotificationsModeAdditions()
        LaunchedEffect(Unit) { wasAllowedToSetupNotifications.value = true }
      }
      CompositionLocalProvider(LocalChatBackdrop provides userPickerBackdropState) {
        tryOrShowError("UserPicker", error = {}) {
          UserPicker(
            chatModel = chatModel,
            userPickerState = userPickerState,
            setPerformLA = AppLock::setPerformLA
          )
        }
      }
    }
  }
}

@Composable
private fun ChatListCard(
  close: () -> Unit,
  onCardClick: (() -> Unit)? = null,
  content: @Composable BoxScope.() -> Unit
) {
  Column(
    modifier = Modifier.clip(RoundedCornerShape(18.dp))
  ) {
    Box(
      modifier = Modifier
        .background(MaterialTheme.appColors.sentMessage)
        .clickable {
          onCardClick?.invoke()
        }
    ) {
      Box(
        modifier = Modifier.fillMaxWidth().matchParentSize().padding(5.dp),
        contentAlignment = Alignment.TopEnd
      ) {
        IconButton(
          onClick = {
            close()
          }
        ) {
          Icon(
            painterResource(MR.images.ic_close), stringResource(MR.strings.back), tint = MaterialTheme.colors.secondary
          )
        }
      }
      content()
    }
  }
}

private const val BANNER_IMAGE_RATIO = 800f / 505f

@Composable
private fun BannerGradientBox(isDark: Boolean, content: @Composable () -> Unit) {
  val stops = if (isDark) darkStops else lightStops
  val scale = if (isDark) 1.5f else 1.2f
  val gp = gradientPoints(1f / BANNER_IMAGE_RATIO, scale)
  var size by remember { mutableStateOf(IntSize.Zero) }
  val brush = remember(size, isDark) {
    if (size.width > 0 && size.height > 0) {
      Brush.linearGradient(
        colorStops = stops,
        start = Offset(gp.startX * size.width, gp.startY * size.height),
        end = Offset(gp.endX * size.width, gp.endY * size.height)
      )
    } else {
      Brush.linearGradient(colorStops = stops)
    }
  }
  Box(
    Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO).background(brush).onSizeChanged { size = it },
    contentAlignment = Alignment.Center
  ) { content() }
}

@Composable
private fun ConnectBannerCard() {
  val isDark = isInDarkTheme()
  val labelBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.97f)
    .copy(alpha = appPrefs.inAppBarsAlpha.get())
  val buttonSize = 30.dp * fontSizeSqrtMultiplier
  val gap = 3.dp * fontSizeSqrtMultiplier

  Column(horizontalAlignment = Alignment.End) {
    IconButton(
      onClick = { appPrefs.addressCreationCardShown.set(true) },
      modifier = Modifier.size(buttonSize)
    ) {
      Icon(
        painterResource(MR.images.ic_close),
        contentDescription = stringResource(MR.strings.icon_descr_close_button),
        modifier = Modifier
          .size(buttonSize)
          .background(MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.92f), CircleShape)
          .padding(buttonSize * 0.15f),
        tint = MaterialTheme.colors.secondary
      )
    }
    Spacer(Modifier.height(gap))
    Row(
      Modifier
        .fillMaxWidth()
        .height(IntrinsicSize.Min)
        .clip(RoundedCornerShape(18.dp))
    ) {
            Column(
        Modifier.weight(1f).clickable {
          ModalManager.start.showModalCloseable { close ->
            NewChatView(chatModel.currentRemoteHost.value, NewChatOption.INVITE, close = close)
          }
        }
      ) {
        if (BuildConfigCommon.SIMPLEX_ASSETS) {
          Image(
            painterResource(if (isDark) MR.images.banner_create_link_light else MR.images.banner_create_link),
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO)
          )
        } else {
          BannerGradientBox(isDark) {
            Icon(painterResource(MR.images.ic_add_link), contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colors.primary)
          }
        }
        Box(Modifier.fillMaxWidth().background(labelBg).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
          if (BuildConfigCommon.SIMPLEX_ASSETS) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(painterResource(MR.images.ic_add_link), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colors.primary)
              Text(stringResource(MR.strings.new_1_time_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
            }
          } else {
            Text(stringResource(MR.strings.new_1_time_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
          }
        }
      }
      Spacer(Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colors.background))
      Column(
        Modifier.weight(1f).clickable {
          ModalManager.start.showModalCloseable { close ->
            NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, showQRCodeScanner = appPlatform.isAndroid, close = close)
          }
        }
      ) {
        if (BuildConfigCommon.SIMPLEX_ASSETS) {
          Image(
            painterResource(if (isDark) MR.images.banner_paste_link_light else MR.images.banner_paste_link),
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO)
          )
        } else {
          BannerGradientBox(isDark) {
            Icon(painterResource(MR.images.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colors.primary)
          }
        }
        Box(Modifier.fillMaxWidth().background(labelBg).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
          if (BuildConfigCommon.SIMPLEX_ASSETS) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(painterResource(MR.images.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colors.primary)
              Text(stringResource(if (appPlatform.isAndroid) MR.strings.scan_paste_link else MR.strings.paste_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
            }
          } else {
            Text(stringResource(if (appPlatform.isAndroid) MR.strings.scan_paste_link else MR.strings.paste_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
          }
        }
      }
    }
  }
}

@Composable
private fun BoxScope.ChatListWithLoadingScreen(searchText: MutableState<TextFieldValue>, listState: LazyListState) {

  val backdropState = LocalChatBackdrop.current
  if (chatModel.chatRunning.value == null) {
    Box(Modifier.fillMaxSize().captureChatBackdrop(backdropState).background(MaterialTheme.colors.background)) {
      Text(stringResource(MR.strings.loading_chats), Modifier.align(Alignment.Center), color = MaterialTheme.colors.secondary)
    }
  } else if (shouldShowOnboarding()) {
    Box(Modifier.fillMaxSize().captureChatBackdrop(backdropState).background(MaterialTheme.colors.background)) {
      if (appPlatform.isAndroid) AndroidOnboardingCards()
    }
  } else {
    if (!chatModel.desktopNoUserNoRemote) {
      ChatList(searchText = searchText, listState)
    }
       if (chatModel.chats.value.isEmpty() && AirMailManager.chatsFlow.value.isEmpty() && !chatModel.switchingUsersAndHosts.value && !chatModel.desktopNoUserNoRemote) {
      Text(stringResource(MR.strings.you_have_no_chats), Modifier.align(Alignment.Center), color = MaterialTheme.colors.secondary)
    }
  }
}

@Composable
private fun AndroidOnboardingCards() {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val topPad = topPaddingToContent(false)
  val bottomPad = if (oneHandUI.value) {
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + AppBarHeight * fontSizeSqrtMultiplier
  } else {
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  }
  Box(Modifier.fillMaxSize().padding(top = topPad, bottom = bottomPad)) {
    ConnectOnboardingView()
  }
}

@Composable
private fun BoxScope.NewChatSheetFloatingButton(oneHandUI: State<Boolean>, stopped: Boolean) {
  val fabSize = AppBarHeight * fontSizeSqrtMultiplier
  val interactionSource = remember { MutableInteractionSource() }
  val tint = (if (!stopped) MaterialTheme.colors.primary else MaterialTheme.colors.secondary).copy(alpha = 0.72f)
  LiquidGlassSurface(
    modifier = Modifier
      .navigationBarsPadding()
      .padding(end = DEFAULT_PADDING, bottom = DEFAULT_PADDING)
      .align(Alignment.BottomEnd)
      .size(fabSize)
      .expressivePress(interactionSource, targetScale = 0.92f)
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = !stopped
      ) {
        RichHaptics.perform(HapticPattern.CLICK)
        showNewChatSheet(oneHandUI)
      },
    shape = CircleShape,
    cornerRadius = fabSize / 2,
    tintColor = tint,
    contentColor = Color.White,
    contentAlignment = Alignment.Center
  ) {
    Icon(
      painterResource(MR.images.ic_edit_filled),
      stringResource(MR.strings.add_contact_or_create_group),
      Modifier.size(22.dp * fontSizeSqrtMultiplier),
      tint = Color.White
    )
  }
}

@Composable
private fun ConnectButton(text: String, onClick: () -> Unit) {
  Button(
    onClick,
    shape = RoundedCornerShape(21.dp),
    colors = ButtonDefaults.textButtonColors(
      backgroundColor = MaterialTheme.colors.primaryVariant
    ),
    elevation = null,
    contentPadding = PaddingValues(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
    modifier = Modifier.height(42.dp)
  ) {
    Text(text, color = Color.White)
  }
}

@Composable
private fun ChatListToolbar(
  userPickerState: MutableStateFlow<AnimatedViewState>,
  listState: LazyListState,
  stopped: Boolean,
  setPerformLA: (Boolean) -> Unit
) {
  val serversSummary: MutableState<PresentedServersSummary?> = remember { mutableStateOf(null) }
  val barButtons = arrayListOf<@Composable RowScope.() -> Unit>()
  val updatingProgress = remember { chatModel.updatingProgress }.value
  val oneHandUI = remember { appPrefs.oneHandUI.state }

  if (updatingProgress != null) {
    barButtons.add {
      val interactionSource = remember { MutableInteractionSource() }
      val hovered = interactionSource.collectIsHoveredAsState().value
      IconButton(onClick = {
        chatModel.updatingRequest?.close()
      }, Modifier.hoverable(interactionSource)) {
        if (hovered) {
          Icon(painterResource(MR.images.ic_close), null, tint = WarningOrange)
        } else if (updatingProgress == -1f) {
          CIFileViewScope.progressIndicator()
        } else {
          CIFileViewScope.progressCircle((updatingProgress * 100).toLong(), 100)
        }
      }
    }
  }

  if (stopped) {
    barButtons.add {
      IconButton(onClick = {
        AlertManager.shared.showAlertMsg(
          generalGetString(MR.strings.chat_is_stopped_indication),
          generalGetString(MR.strings.you_can_start_chat_via_setting_or_by_restarting_the_app)
        )
      }) {
        Icon(
          painterResource(MR.images.ic_report_filled),
          generalGetString(MR.strings.chat_is_stopped_indication),
          tint = Color.Red,
        )
      }
    }
  } else {
    if (connectProgressManager.showConnectProgress != null) {
      barButtons.add {
        Box(Modifier.padding(horizontal = DEFAULT_PADDING_HALF)) {
          CIFileViewScope.progressIndicator()
        }
      }
    }

    if (oneHandUI.value) {
      val sp16 = with(LocalDensity.current) { 16.sp.toDp() }

      if (appPlatform.isDesktop && oneHandUI.value) {
        val call = remember { chatModel.activeCall }
        if (call.value != null) {
          barButtons.add {
            val c = call.value
            if (c != null) {
              ActiveCallInteractiveArea(c)
              Spacer(Modifier.width(5.dp))
            }
          }
        }
      }

      barButtons.add {
        IconButton(
          onClick = {
            showNewChatSheet(oneHandUI)
          },
        ) {
          Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
              .background(MaterialTheme.colors.primary, shape = RoundedCornerShape(percent = 50))
              .size(33.dp * fontSizeSqrtMultiplier)
          ) {
            Icon(
              painterResource(MR.images.ic_edit_filled),
              stringResource(MR.strings.add_contact_or_create_group),
              Modifier.size(sp16),
              tint = Color.White
            )
          }
        }
      }
    }
  }

  val clipboard = LocalClipboardManager.current
  val scope = rememberCoroutineScope()
  val canScrollToZero = remember { derivedStateOf { listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0 } }

  val islandContainerColor = if (MaterialTheme.colors.isLight) {
    lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, 0.07f)
  } else {
    lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, 0.11f)
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .then(if (!oneHandUI.value) Modifier.statusBarsPadding() else Modifier.navigationBarsPadding())
      .padding(horizontal = 10.dp, vertical = 6.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    // 1. Остров: Профиль / Меню настроек
    LiquidGlassSurface(
      modifier = Modifier.height(48.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 24.dp,
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier.padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center
      ) {
        if (chatModel.users.isEmpty() && !chatModel.desktopNoUserNoRemote) {
          NavigationButtonMenu {
            ModalManager.start.showModalCloseable(cardScreen = true) { close ->
              SettingsView(chatModel, setPerformLA, close)
            }
          }
        } else {
          val users by remember { derivedStateOf { chatModel.users.filter { u -> u.user.activeUser || !u.user.hidden } } }
          val allRead = users
            .filter { u -> !u.user.activeUser && !u.user.hidden }
            .all { u -> u.unreadCount == 0 }
          UserProfileButton(chatModel.currentUser.value?.profile?.image, allRead) {
            userPickerState.value = AnimatedViewState.VISIBLE
          }
        }
      }
    }

    // 2. Остров: Заголовок «Your chats» и индикатор серверов
    LiquidGlassSurface(
      modifier = Modifier
        .weight(1f)
        .height(48.dp),
      shape = RoundedCornerShape(24.dp),
      cornerRadius = 24.dp,
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .then(
            if (canScrollToZero.value) {
              Modifier.expressiveClickable(haptic = HapticPattern.TICK, targetScale = 0.97f) {
                scrollToBottom(scope, listState)
              }
            } else Modifier
          ),
        contentAlignment = Alignment.Center
      ) {
        if (!shouldShowOnboarding()) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DEFAULT_SPACE_AFTER_ICON)
          ) {
            Text(
              stringResource(MR.strings.your_chats),
              color = MaterialTheme.colors.onSurface,
              fontWeight = FontWeight.SemiBold,
            )
            SubscriptionStatusIndicator(
              click = {
                ModalManager.start.closeModals()
                val summary = serversSummary.value
                ModalManager.start.showModalCloseable(
                  endButtons = {
                    if (summary != null) {
                      ShareButton {
                        val json = Json {
                          prettyPrint = true
                        }
                        val text = json.encodeToString(PresentedServersSummary.serializer(), summary)
                        clipboard.shareText(text)
                      }
                    }
                  }
                ) { ServersSummaryView(chatModel.currentRemoteHost.value, serversSummary) }
              }
            )
          }
        }
      }
    }

    // 3. Остров: Иконка щита (ByeDPI/VLESS), кнопка Temporary Content и действия
    LiquidGlassSurface(
      modifier = Modifier.height(48.dp),
      shape = RoundedCornerShape(percent = 50),
      cornerRadius = 24.dp,
      contentAlignment = Alignment.Center
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        val isVpnActive = ByeDpiBridge.isRunning.value
        val vpnTint by animateColorAsState(
          targetValue = if (isVpnActive) {
            MaterialTheme.colors.primary
          } else {
            MaterialTheme.colors.onSurface.copy(alpha = 0.65f)
          },
          animationSpec = spring(dampingRatio = 0.8f, stiffness = 400f)
        )
        val vpnScale by animateFloatAsState(
          targetValue = if (isVpnActive) 1.12f else 1f,
          animationSpec = ExpressiveSprings.Bouncy
        )
        val vpnInteraction = remember { MutableInteractionSource() }

         IconButton(
          onClick = {
            RichHaptics.perform(if (isVpnActive) HapticPattern.TICK else HapticPattern.CLICK)
            val handler = ByeDpiBridge.showDialog
            if (handler != null) {
              handler.invoke()
            } else {
              openPlatformVpnDialog()
            }
          },
          interactionSource = vpnInteraction,
          modifier = Modifier.expressivePress(vpnInteraction, targetScale = 0.88f)
        )
          {
          Icon(
            imageVector = ShieldIcon,
            contentDescription = "VLESS Proxy Settings",
            tint = vpnTint,
            modifier = Modifier.graphicsLayer {
              scaleX = vpnScale
              scaleY = vpnScale
            }
          )
        }

        val allStories by TemporaryContentManager.items.collectAsState()
        val hasActiveStories = allStories.isNotEmpty()
        val storiesScale by animateFloatAsState(
          targetValue = if (hasActiveStories) 1.08f else 1f,
          animationSpec = ExpressiveSprings.Bouncy
        )
        val storiesInteraction = remember { MutableInteractionSource() }

        IconButton(
          onClick = {
            RichHaptics.perform(HapticPattern.CLICK)
            ModalManager.start.showModal {
              AllStoriesFeedView(close = { ModalManager.start.closeModal() })
            }
          },
          interactionSource = storiesInteraction,
          modifier = Modifier.expressivePress(storiesInteraction, targetScale = 0.88f)
        ) {
          Icon(
            painter = painterResource(MR.images.ic_timer),
            contentDescription = "Temporary Content",
            tint = if (hasActiveStories) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.65f),
            modifier = Modifier.graphicsLayer {
              scaleX = storiesScale
              scaleY = storiesScale
            }
          )
        }

        barButtons.forEach { it() }
      }
    }
  }
}

@Composable
fun SubscriptionStatusIndicator(click: (() -> Unit)) {
  var subs by remember { mutableStateOf(SMPServerSubs.newSMPServerSubs) }
  var hasSess by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  suspend fun setSubsTotal() {
    if (chatModel.currentUser.value != null && chatModel.controller.hasChatCtrl() && chatModel.chatRunning.value == true) {
      val r = chatModel.controller.getAgentSubsTotal(chatModel.remoteHostId())
      if (r != null) {
        subs = r.first
        hasSess = r.second
      }
    }
  }

  LaunchedEffect(Unit) {
    setSubsTotal()
    scope.launch {
      while (isActive) {
        delay(1.seconds)
        if ((appPlatform.isDesktop || chatModel.chatId.value == null) && !ModalManager.start.hasModalsOpen() && !ModalManager.fullscreen.hasModalsOpen() && isAppVisibleAndFocused()) {
          setSubsTotal()
        }
      }
    }
  }

  SimpleButtonFrame(
    click = click,
    disabled = chatModel.chatRunning.value != true
  ) {
    SubscriptionStatusIndicatorView(subs = subs, hasSess = hasSess)
  }
}

@Composable
fun UserProfileButton(image: String?, allRead: Boolean, onButtonClicked: () -> Unit) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClick = {
      RichHaptics.perform(HapticPattern.CLICK)
      onButtonClicked()
    }) {
      Box {
        ProfileImage(
          image = image,
          size = 31.dp * fontSizeSqrtMultiplier,
          color = MaterialTheme.colors.secondaryVariant.mixWith(MaterialTheme.colors.onBackground, 0.97f),
          modifier = Modifier.centeredIn(37.dp * fontSizeSqrtMultiplier)
        )
        if (!allRead) {
          unreadBadge()
        }
      }
    }
    if (appPlatform.isDesktop) {
      val h by remember { chatModel.currentRemoteHost }
      if (h != null) {
        Spacer(Modifier.width(12.dp))
        HostDisconnectButton {
          stopRemoteHostAndReloadHosts(h!!, true)
        }
      }
    }
  }
}

@Composable
private fun BoxScope.unreadBadge(text: String? = "") {
  Text(
    text ?: "",
    color = MaterialTheme.colors.onPrimary,
    fontSize = 6.sp,
    modifier = Modifier
      .background(MaterialTheme.colors.primary, shape = CircleShape)
      .badgeLayout()
      .padding(horizontal = 3.dp)
      .padding(vertical = 1.dp)
      .align(Alignment.TopEnd)
  )
}

@Composable
private fun ToggleFilterEnabledButton() {
  val showUnread = remember { chatModel.activeChatTagFilter }.value == ActiveFilter.Unread

  IconButton(onClick = {
    RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
    if (showUnread) {
      chatModel.activeChatTagFilter.value = null
    } else {
      chatModel.activeChatTagFilter.value = ActiveFilter.Unread
    }
  }) {
    val sp16 = with(LocalDensity.current) { 16.sp.toDp() }
    Icon(
      painterResource(MR.images.ic_filter_list),
      null,
      tint = if (showUnread) MaterialTheme.colors.background else MaterialTheme.colors.secondary,
      modifier = Modifier
        .padding(3.dp)
        .background(color = if (showUnread) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .border(width = 1.dp, color = if (showUnread) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .padding(3.dp)
        .size(sp16)
    )
  }
}

@Composable
expect fun ActiveCallInteractiveArea(call: Call)

fun connectIfOpenedViaUri(rhId: Long?, uri: String, chatModel: ChatModel) {
  Log.d(TAG, "connectIfOpenedViaUri: opened via link")
  if (FlexPqeCrypto.isAirMessageUri(uri)) {
    AirMessageManager.ensureLoaded()
    AirMessageManager.connectFromInviteUri(uri.trim()) { chatId ->
      ModalManager.closeAllModalsEverywhere()
      openAirMessageChat(chatId)
    }
    return
  }

  if (AirMailManager.isAirMailInviteUri(uri)) {
    AirMailBridge.ensureBridgeStarted()
    AirMailManager.connectFromInviteUri(uri.trim())
      .onSuccess { session ->
        ModalManager.closeAllModalsEverywhere()
        AirMailBridge.openNativeChat(session.sessionId)
      }
      .onFailure {
        openAirMailHub()
      }
    return
  }

  
    if (chatModel.currentUser.value == null) {
    chatModel.appOpenUrl.value = rhId to uri
    // ... остальной код без изменений ...
  } else if (isAppLink(uri)) {
    // branched on the scheme before the connection dispatch, which an app link must never reach
    // an app link must not tear down a redemption in flight
    if (!isBadgeLinkIssuing()) openAppLink(rhId, uri)
  } else {
    withBGApi {
      chatModel.appOpenUrlConnecting.value = true
      planAndConnect(rhId, uri, close = { ModalManager.closeAllModalsEverywhere() }, cleanup = { chatModel.appOpenUrlConnecting.value = false })
    }
  }
}

// the app's own scheme, for every link that is not a connection link, which stays on simplex:
internal const val appLinkScheme = "simplexchat"
internal const val connectionLinkScheme = "simplex"
private const val badgeLinkPath = "/badge/code/"

// the prefix of the raw text, not a parsed URI: a link that does not parse is still an app link
fun isAppLink(uri: String): Boolean =
  uri.startsWith("$appLinkScheme:", ignoreCase = true)

fun isConnectionLink(uri: String): Boolean =
  uri.startsWith("$connectionLinkScheme:", ignoreCase = true)

// a link type added in a later version reaches this build too, so an unknown path asks for an update
private fun openAppLink(rhId: Long?, uri: String) {
  // a link that does not parse is dropped, as iOS never receives one; one that parses without
  // a path, such as simplexchat:badge/code/X, is an unknown link on both platforms
  val parsed = uriCreateOrNull(uri) ?: return
  val path = parsed.path ?: ""
  if (path.startsWith(badgeLinkPath)) {
    openBadgeLink(rhId, path.removePrefix(badgeLinkPath))
  } else {
    AlertManager.shared.showAlertMsg(title = generalGetString(MR.strings.app_link_not_supported))
  }
}

@Composable
private fun ChatListSearchBar(
  listState: LazyListState,
  searchText: MutableState<TextFieldValue>,
  searchShowingSimplexLink: MutableState<Boolean>,
  searchChatFilteredBySimplexLink: MutableState<Set<String>>,
  connectNameCandidate: MutableState<String?>
) {
  val dynamicTextColor = lerp(
    MaterialTheme.colors.onSurface,
    MaterialTheme.colors.primary,
    0.15f
  )

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp, vertical = 4.dp),
    shape = RoundedCornerShape(28.dp),
    cornerRadius = 28.dp,
    blurRadius = 5.5.dp
  ) {
    MaterialTheme(
      colors = MaterialTheme.colors.copy(
        onSurface = dynamicTextColor,
        onBackground = dynamicTextColor,
        secondary = dynamicTextColor.copy(alpha = 0.6f)
      )
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
      ) {
        var focused by remember { mutableStateOf(false) }
        val focusManager = LocalFocusManager.current

        Icon(
          painterResource(MR.images.ic_search),
          contentDescription = null,
          Modifier.padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING_HALF).size(22.dp * fontSizeSqrtMultiplier),
          tint = MaterialTheme.colors.primary.copy(alpha = 0.8f)
        )
        SearchTextField(
          Modifier.weight(1f).onFocusChanged { focused = it.hasFocus },
          placeholder = stringResource(MR.strings.search_or_paste_simplex_link),
          alwaysVisible = true,
          searchText = searchText,
          enabled = !remember { searchShowingSimplexLink }.value,
          trailingContent = null,
          reducedCloseButtonPadding = 0.dp,
        ) {
          searchText.value = searchText.value.copy(it)
        }
        val hasText = remember { derivedStateOf { searchText.value.text.isNotEmpty() } }
        if (hasText.value) {
          val hideSearchOnBack: () -> Unit = { searchText.value = TextFieldValue() }
          BackHandler(onBack = hideSearchOnBack)
          KeyChangeEffect(chatModel.currentRemoteHost.value) {
            hideSearchOnBack()
          }
        } else {
          val padding = if (appPlatform.isDesktop) 0.dp else 7.dp
          if (chatModel.chats.value.isNotEmpty()) {
            ToggleFilterEnabledButton()
          }
          Spacer(Modifier.width(padding))
        }

        val keyboardState = getKeyboardState()
        LaunchedEffect(keyboardState.value) {
          if (keyboardState.value == KeyboardState.Closed && focused) {
            focusManager.clearFocus()
          }
        }
      }
      val view = LocalMultiplatformView()

      LaunchedEffect(Unit) {
        snapshotFlow { searchText.value.text }
          .distinctUntilChanged()
         .collectLatest {
            if (FlexPqeCrypto.isAirMessageUri(it)) {
              hideKeyboard(view)
              val airUri = it.trim()
              searchText.value = TextFieldValue()
              AirMessageManager.connectFromInviteUri(airUri) { chatId ->
                openAirMessageChat(chatId)
              }
              return@collectLatest
            }

            if (AirMailManager.isAirMailInviteUri(it)) {
              hideKeyboard(view)
              val mailUri = it.trim()
              searchText.value = TextFieldValue()
              AirMailBridge.ensureBridgeStarted()
              AirMailManager.connectFromInviteUri(mailUri)
                .onSuccess { session -> AirMailBridge.openNativeChat(session.sessionId) }
                .onFailure { openAirMailHub() }
              return@collectLatest
            }

            if (LocalNumberManager.findPeersByExactNumber(it).isNotEmpty()) {
              connectNameCandidate.value = null
              searchShowingSimplexLink.value = false
              searchChatFilteredBySimplexLink.value = emptySet()
              return@collectLatest
            }
            
            val target = strConnectTarget(it.trim())
            if (target is ConnectTarget.Link) {
              hideKeyboard(view)
              searchText.value = searchText.value.copy(target.linkText, selection = TextRange.Zero)
              searchShowingSimplexLink.value = true
              searchChatFilteredBySimplexLink.value = emptySet()
              connectNameCandidate.value = null
              connect(target.text, searchChatFilteredBySimplexLink) { searchText.value = TextFieldValue() }
            } else {
              val candidate = nameSearchCandidate(it.trim())
              connectNameCandidate.value = candidate
              if (candidate != null) {
                searchChatFilteredBySimplexLink.value = emptySet()
                delay(NAME_SEARCH_DEBOUNCE_MS)
                val rhId = chatModel.remoteHostId()
                val inProgress = mutableStateOf(false)
                val targets = if (candidate.startsWith("@") || candidate.startsWith("#")) listOf(candidate) else listOf("@$candidate", "#$candidate")
                val ids = targets.mapNotNull { name ->
                  knownChatId(rhId, chatModel.controller.apiConnectPlan(rhId, name, PlanResolveMode.PRMNever, inProgress = inProgress))
                }
                searchChatFilteredBySimplexLink.value = ids.toSet()
                if (ids.size == targets.size) connectNameCandidate.value = null
              } else if (!searchShowingSimplexLink.value || it.isEmpty()) {
                if (it.isNotEmpty()) {
                  // do nothing here, let the user type
                } else {
                  if (!chatModel.appOpenUrlConnecting.value) {
                    connectProgressManager.cancelConnectProgress()
                  }
                  if (listState.layoutInfo.totalItemsCount > 0) {
                    listState.scrollToItem(0)
                  }
                }
                searchShowingSimplexLink.value = false
                searchChatFilteredBySimplexLink.value = emptySet()
              }
            }
          }
      }
    }
  }
}

private fun connect(link: String, searchChatFilteredBySimplexLink: MutableState<Set<String>>, cleanup: (() -> Unit)?) {
  withBGApi {
    planAndConnect(
      chatModel.remoteHostId(),
      link,
      filterKnownContact = { searchChatFilteredBySimplexLink.value = setOf(it.id) },
      filterKnownGroup = { searchChatFilteredBySimplexLink.value = setOf(it.id) },
      close = null,
      cleanup = cleanup,
    )
  }
}

@Composable
private fun ErrorSettingsView() {
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Text(generalGetString(MR.strings.error_showing_content), color = MaterialTheme.colors.error, fontStyle = FontStyle.Italic)
  }
}

private var lazyListState = 0 to 0
private var noticesShown = false

enum class ScrollDirection {
  Up, Down, Idle
}

@Composable
fun BoxScope.StatusBarBackground() {
  if (appPlatform.isAndroid) {
    val bg = if (LocalCardScreen.current) canvasColorForCurrentTheme() else MaterialTheme.colors.background
    Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(bg.copy(0.88f)))
  }
}

@Composable
fun BoxScope.NavigationBarBackground(appBarOnBottom: Boolean = false, mixedColor: Boolean, noAlpha: Boolean = false) {
  if (appPlatform.isAndroid) {
    val barPadding = WindowInsets.navigationBars.asPaddingValues()
    val paddingBottom = barPadding.calculateBottomPadding()
    val color = if (mixedColor) MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.97f) else MaterialTheme.colors.background
    val finalColor = color.copy(if (noAlpha) 1f else if (appBarOnBottom) remember { appPrefs.inAppBarsAlpha.state }.value else 0.6f)
    Box(Modifier.align(Alignment.BottomStart).height(paddingBottom).fillMaxWidth().background(finalColor))
  }
}

@Composable
fun BoxScope.NavigationBarBackground(modifier: Modifier, color: Color = MaterialTheme.colors.background) {
  val keyboardState = getKeyboardState()
  if (appPlatform.isAndroid && keyboardState.value == KeyboardState.Closed) {
    val barPadding = WindowInsets.navigationBars.asPaddingValues()
    val paddingBottom = barPadding.calculateBottomPadding()
    val finalColor = color.copy(0.6f)
    Box(modifier.align(Alignment.BottomStart).height(paddingBottom).fillMaxWidth().background(finalColor))
  }
}

@Composable
private fun BoxScope.ChatList(searchText: MutableState<TextFieldValue>, listState: LazyListState) {
  var scrollDirection by remember { mutableStateOf(ScrollDirection.Idle) }
  val keyboardState by getKeyboardState()
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val oneHandUICardShown = remember { appPrefs.oneHandUICardShown.state }
  val addressCreationCardShown = remember { appPrefs.addressCreationCardShown.state }
  val supporterBannerShown = remember { appPrefs.supporterBannerShown.state }
  val supporterBannerTapped = remember { appPrefs.supporterBannerTapped.state }
  val getStakeBannerTapped = remember { appPrefs.getStakeBannerTapped.state }
  val getStakeBannerDismissed = remember { appPrefs.getStakeBannerDismissed.state }
  val crowdfunding = crowdfundingAvailable()
  val activeFilter = remember { chatModel.activeChatTagFilter }

  LaunchedEffect(listState) {
    var previousIndex = listState.firstVisibleItemIndex
    var previousScrollOffset = listState.firstVisibleItemScrollOffset
    snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
      .collect { (currentIndex, currentScrollOffset) ->
        val threshold = 25
        scrollDirection = when {
          currentIndex > previousIndex -> ScrollDirection.Down
          currentIndex < previousIndex -> ScrollDirection.Up
          currentScrollOffset > previousScrollOffset + threshold -> ScrollDirection.Down
          currentScrollOffset < previousScrollOffset - threshold -> ScrollDirection.Up
          currentScrollOffset == previousScrollOffset -> ScrollDirection.Idle
          else -> scrollDirection
        }
        previousIndex = currentIndex
        previousScrollOffset = currentScrollOffset
      }
  }

  DisposableEffect(Unit) {
    onDispose { lazyListState = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
  }
  val allChats = remember { chatModel.chats }
  val searchShowingSimplexLink = remember { mutableStateOf(false) }
  val searchChatFilteredBySimplexLink = remember { mutableStateOf<Set<String>>(emptySet()) }
  val connectNameCandidate = remember { mutableStateOf<String?>(null) }
  val chats by remember(searchShowingSimplexLink, searchChatFilteredBySimplexLink, searchText, allChats, activeFilter) {
    derivedStateOf {
      filteredChats(
        searchShowingSimplexLink,
        searchChatFilteredBySimplexLink,
        searchText.value.text,
        allChats.value.toList(),
        activeFilter.value
      )
    }
  }
  val topPaddingToContent = topPaddingToContent(false)
  val blankSpaceSize = if (oneHandUI.value) WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + AppBarHeight * fontSizeSqrtMultiplier else topPaddingToContent

  val isLight = MaterialTheme.colors.isLight
  val baseColors = MaterialTheme.colors
  val chatCardColor = remember(baseColors.surface, baseColors.primary, isLight) {
    lerp(
      baseColors.surface,
      baseColors.primary,
      if (isLight) 0.06f else 0.09f
    )
  }
  val chatCardColors = remember(baseColors, chatCardColor) {
    baseColors.copy(
      background = chatCardColor,
      surface = chatCardColor
    )
  }
  val backdropState = LocalChatBackdrop.current
  val settingsState = LocalLiquidSettings.current
  val density = LocalDensity.current
  var floatingHeaderHeight by remember { mutableStateOf(96.dp) }
  val showFloatingHeader by remember {
    derivedStateOf {
      val atStart = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 40
      atStart ||
        searchText.value.text.isNotEmpty() ||
        (appPlatform.isAndroid && keyboardState == KeyboardState.Opened) ||
        scrollDirection == ScrollDirection.Up
    }
  }

      LaunchedEffect(Unit) {
    FlexAiManager.ensureLoaded()
    FlexWebAiStore.ensureLoaded()
    LocalNumberManager.ensureLoaded()
    AirMessageManager.setLocalProfileProvider {
      val p = chatModel.currentUser.value?.profile
      AirProfile(
        displayName = p?.displayName?.trim().orEmpty().ifEmpty { "SimpleX User" },
        fullName = p?.fullName?.trim().orEmpty(),
        image = p?.image
      )
    }
           AirMailManager.setLocalProfileProvider {
      val p = chatModel.currentUser.value?.profile
      AirMailProfilePayload(
        displayName = p?.displayName?.trim().orEmpty().ifEmpty { "SimpleX User" },
        fullName = p?.fullName?.trim().orEmpty(),
        avatar = p?.image
      )
    }
    AirMailBridge.ensureBridgeStarted()
    AirMailManager.ensureLoaded()
    AirMessageManager.ensureLoaded()
    AirMessageBridge.ensureBridgeStarted()
  }


  val airState by AirMessageManager.state.collectAsState()
    val airMailChats by AirMailManager.chatsFlow.collectAsState()
  val filteredAirMailChats = remember(airMailChats, searchText.value.text, activeFilter.value) {
    val q = searchText.value.text.trim().lowercase()
    airMailChats.filter { chat ->
      val filterOk = when (val af = activeFilter.value) {
        null -> true
        is ActiveFilter.PresetTag -> af.tag == PresetTagKind.CONTACTS
        is ActiveFilter.Unread -> chat.unreadCount > 0
        is ActiveFilter.UserTag -> false
      }
      val searchOk = q.isEmpty() ||
        chat.effectiveName.lowercase().contains(q) ||
        chat.peerEmail.lowercase().contains(q) ||
        chat.lastMessage.lowercase().contains(q)
      filterOk && searchOk
    }
  }
  val webAiConfig = FlexWebAiStore.configState.value
  val showAiChatRow = remember(searchText.value.text, activeFilter.value, webAiConfig.activeProvider) {
    val q = searchText.value.text.trim().lowercase()
    val filterOk = activeFilter.value == null || activeFilter.value == ActiveFilter.PresetTag(PresetTagKind.NOTES)
    val searchOk = q.isEmpty() ||
      "ai chat".contains(q) ||
      webAiConfig.activeProvider.displayName.lowercase().contains(q) ||
      webAiConfig.displayHost.lowercase().contains(q)
    filterOk && searchOk
  }

  // 1. Захватываемая лента чатов (.captureChatBackdrop строго ДО .background, чтобы зазоры не были прозрачными)
  Box(
    Modifier
      .fillMaxSize()
      .captureChatBackdrop(backdropState)
      .background(MaterialTheme.colors.background)
  ) {
    LazyColumnWithScrollBar(
      if (!oneHandUI.value) Modifier.imePadding() else Modifier,
      listState,
      reverseLayout = oneHandUI.value
    ) {
      item {
        val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
        val bottomClearance = if (oneHandUI.value) {
          maxOf(blankSpaceSize + floatingHeaderHeight, imeBottomDp + floatingHeaderHeight + 8.dp)
        } else {
          blankSpaceSize + floatingHeaderHeight
        }
        Spacer(Modifier.height(bottomClearance))
      }

      val alert = bannerBadgeAlert()
      if (alert != null) {
        item {
          SideEffect { chatModel.chatListBanner = ChatListBanner.BadgeAlert }
          Box(Modifier.zIndex(1f).padding(16.dp)) {
            when (alert.kind) {
              is BadgeAlertKind.SupportEnded ->
                BadgeAlertBanner(stringResource(MR.strings.badges_support_ended), String.format(stringResource(MR.strings.badges_support_ended_on), alert.dateText))
              is BadgeAlertKind.IssueFailed ->
                BadgeAlertBanner(stringResource(MR.strings.badges_renewal_failed), renewalFailure(), warning = true)
              is BadgeAlertKind.SubscriptionEnded ->
                BadgeAlertBanner(stringResource(MR.strings.badges_subscription_ended_title), String.format(stringResource(MR.strings.badges_subscription_ended_on), alert.dateText))
              is BadgeAlertKind.PaymentIssue ->
                BadgeAlertBanner(stringResource(MR.strings.badges_payment_problem_title), stringResource(MR.strings.badges_payment_problem_subtitle), warning = true)
              is BadgeAlertKind.SubscriptionCancelled ->
                BadgeAlertBanner(stringResource(MR.strings.badges_subscription_cancelled_title), String.format(stringResource(MR.strings.badges_stays_until), alert.dateText))
              is BadgeAlertKind.RenewalApproaching -> {
                val price = renewalPrice()
                if (price != null) {
                  BadgeAlertBanner(stringResource(MR.strings.badges_renews_soon), String.format(stringResource(MR.strings.badges_renews_on_for), alert.dateText, price))
                } else {
                  BadgeAlertBanner(stringResource(MR.strings.badges_renews_soon), String.format(stringResource(MR.strings.badges_renews_on), alert.dateText))
                }
              }
              is BadgeAlertKind.PrepaidEnding, is BadgeAlertKind.Unknown -> {}
            }
          }
        }
      } else if (chatModel.bannerSlotFree(ChatListBanner.BadgePitch) && !supporterBannerShown.value && noShownBadge() && chatModel.chats.value.size > 3) {
        item {
          SideEffect { chatModel.chatListBanner = ChatListBanner.BadgePitch }
          Box(Modifier.zIndex(1f).padding(16.dp)) {
            SupportSimpleXBanner(
              showDismiss = supporterBannerTapped.value,
              onTap = {
                appPrefs.supporterBannerTapped.set(true)
                ModalManager.start.showCustomModal(id = ModalViewId.BADGES) { close -> BadgesView(ModalManager.start, close) }
              },
              onDismiss = ::showSupportSimpleXDismissAlert
            )
          }
        }
      } else if (chatModel.bannerSlotFree(ChatListBanner.GetStake) && crowdfunding && !getStakeBannerDismissed.value) {
        item {
          SideEffect { chatModel.chatListBanner = ChatListBanner.GetStake }
          Box(Modifier.zIndex(1f).padding(16.dp)) {
            GetStakeBanner(
              showDismiss = getStakeBannerTapped.value && chatModel.chats.value.isNotEmpty(),
              onTap = { openGetStake(ModalManager.start) },
              onDismiss = { appPrefs.getStakeBannerDismissed.set(true) }
            )
          }
        }
      }

         if (showAiChatRow) {
        item(key = "flex_ai_chat_entry") {
          val openPrimary = {
            RichHaptics.perform(HapticPattern.CLICK)
            openFlexAiSiteFlow(forcePicker = false)
          }
          val openSecondary = {
            RichHaptics.perform(HapticPattern.HEAVY_CLICK)
            openFlexAiSiteFlow(forcePicker = true)
          }
          LiquidSettingsCard(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 3.dp)
              .onRightClick(openSecondary),
            cornerRadius = 24.dp,
            rimWidth = 8.dp,
            backgroundColor = chatCardColor
          ) {
            MaterialTheme(colors = chatCardColors) {
              FlexAiChatListRow(
                onClick = openPrimary,
                onLongClick = openSecondary
              )
            }
          }
        }
      }

               items(filteredAirMailChats, key = { "airmail_${it.sessionId}" }) { mailChat ->
        LiquidSettingsCard(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 3.dp),
          cornerRadius = 24.dp,
          rimWidth = 8.dp,
          backgroundColor = chatCardColor
        ) {
          MaterialTheme(colors = chatCardColors) {
            AirMailChatListRow(
              chat = mailChat,
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                openAirMailHub(initialSessionId = mailChat.sessionId)
              },
              onLongClick = {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                AlertManager.shared.showAlertMsg(
                  title = "Delete AirMessage Mail chat?",
                  text = "Remove AirMessage Mail chat with ${mailChat.effectiveName}?",
                  onConfirm = { AirMailManager.deleteSession(mailChat.sessionId) }
                )
              }
            )
          }
        }
      }

      itemsIndexed(chats, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->

        val nextChatSelected = remember(chat.id, chats) { derivedStateOf {
          chatModel.chatId.value != null && chats.getOrNull(index + 1)?.id == chatModel.chatId.value
        } }
        LiquidSettingsCard(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 3.dp),
          cornerRadius = 24.dp,
          rimWidth = 8.dp,
          backgroundColor = chatCardColor
        ) {
               MaterialTheme(colors = chatCardColors) {
          val airChat = AirMessageBridge.airChatFor(chat.chatInfo)
          val airMailChat = AirMailBridge.airMailChatFor(chat.chatInfo)
          when {
            airChat != null -> {
              AirMessageChatListRow(
                chat = airChat,
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  openAirMessageChat(airChat.id)
                },
                onLongClick = {
                  RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                  AlertManager.shared.showAlertMsg(
                    title = "Delete AirMessage chat?",
                    text = "Remove local AirMessage chat with ${airChat.displayName}?",
                    onConfirm = { AirMessageManager.deleteChat(airChat.id) }
                  )
                }
              )
            }
            airMailChat != null -> {
              AirMailChatListRow(
                chat = airMailChat,
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  AirMailBridge.openNativeChat(airMailChat.sessionId)
                },
                onLongClick = {
                  RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                  AlertManager.shared.showAlertMsg(
                    title = "Delete AirMessage Mail chat?",
                    text = "Remove AirMessage Mail chat with ${airMailChat.effectiveName}?",
                    onConfirm = { AirMailManager.deleteSession(airMailChat.sessionId) }
                  )
                }
              )
            }
            else -> ChatListNavLinkView(chat, nextChatSelected)
          }
        }
        }
      }
      if (!addressCreationCardShown.value) {
        item {
          ChatListFeatureCards()
        }
      }
      if (appPlatform.isAndroid) {
        item { Spacer(if (oneHandUI.value) Modifier.windowInsetsTopHeight(WindowInsets.statusBars) else Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars)) }
      }
    }
            if (chats.isEmpty() && !showAiChatRow && filteredAirMailChats.isEmpty() && chatModel.chats.value.isNotEmpty()) {
      Box(Modifier.fillMaxSize().imePadding().padding(horizontal = DEFAULT_PADDING), contentAlignment = Alignment.Center) {
        NoChatsView(searchText = searchText)
      }
    }
  }

  // 2. Живые отражающие ободки на карточках чатов
  if (settingsState != null) {
    LiquidSettingsRimOverlay(settingsState)
  }

  // 3. Плавающий блок поиска и фильтрации чатов (преломляет чаты под собой)
  val toolbarHeight = 60.dp
  val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
  val navBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
  val bottomOverlayOffset = maxOf(imeBottomDp + 6.dp, navBottomDp + toolbarHeight)

  AnimatedVisibility(
    visible = showFloatingHeader,
    enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { if (oneHandUI.value) it / 2 else -it / 2 },
    exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { if (oneHandUI.value) it / 2 else -it / 2 },
    modifier = Modifier
      .align(if (oneHandUI.value) Alignment.BottomCenter else Alignment.TopCenter)
      .fillMaxWidth()
      .then(
        if (oneHandUI.value) {
          Modifier.padding(bottom = bottomOverlayOffset)
        } else {
          Modifier.statusBarsPadding().padding(top = toolbarHeight)
        }
      )
      .onSizeChanged { size ->
        if (size.height > 0) {
          val newH = with(density) { size.height.toDp() }
          if (floatingHeaderHeight != newH) floatingHeaderHeight = newH
        }
      }
  ) {
       Column(Modifier.fillMaxWidth()) {
      val localNumberBanner: @Composable () -> Unit = {
        LocalNumberSearchCallBanner(
          query = searchText.value.text,
          resolveDisplayName = { contactId ->
            val activeRh = chatModel.remoteHostId()
            chatModel.chats.value.firstOrNull { chat ->
              chat.remoteHostId == activeRh &&
                (chat.chatInfo as? ChatInfo.Direct)?.contact?.contactId == contactId
            }?.chatInfo?.displayName
          },
          onStartVoiceCall = { contactId ->
            startWebRtcCallByLocalNumber(contactId, CallMediaType.Audio) {
              searchText.value = TextFieldValue()
            }
          },
          onStartVideoCall = { contactId ->
            startWebRtcCallByLocalNumber(contactId, CallMediaType.Video) {
              searchText.value = TextFieldValue()
            }
          }
        )
      }

      if (oneHandUI.value) {
        TagsOrConnectByName(searchText, connectNameCandidate) { candidate ->
          TagsView(searchText)
          ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
        }
        localNumberBanner()
        ChatListSearchBar(listState, searchText, searchShowingSimplexLink, searchChatFilteredBySimplexLink, connectNameCandidate)
      } else {
        ChatListSearchBar(listState, searchText, searchShowingSimplexLink, searchChatFilteredBySimplexLink, connectNameCandidate)
        localNumberBanner()
        TagsOrConnectByName(searchText, connectNameCandidate) { candidate ->
          ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
          TagsView(searchText)
        }
      }
    }
  }

  if (oneHandUI.value) {
    StatusBarBackground()
  } else {
    NavigationBarBackground(oneHandUI.value, true)
  }
  if (!oneHandUICardShown.value) {
    LaunchedEffect(chats.size) {
      if (chats.size >= 3) {
        appPrefs.oneHandUICardShown.set(true)
      }
    }
  }

  LaunchedEffect(activeFilter.value) {
    searchText.value = TextFieldValue("")
  }
}

private const val DEFAULT_NAME_TLD = "testing"
private const val MIN_NAME_LENGTH = 5
internal const val NAME_SEARCH_DEBOUNCE_MS = 300L

private val nameLabelRegex = Regex("[a-zA-Z0-9]+(-[a-zA-Z0-9]+)*")
private fun isNameLabel(s: String): Boolean = s.length in 1..63 && nameLabelRegex.matches(s)

internal fun nameSearchCandidate(str: String): String? {
  val text = str.trim()
  val prefix = text.firstOrNull()?.takeIf { it == '@' || it == '#' }
  val core = if (prefix != null) text.substring(1) else text
  val labels = core.split(".")
  if (core.isEmpty() || labels.any { !isNameLabel(it) }) return null
  return when {
    labels.size > 1 -> text
    core.length >= MIN_NAME_LENGTH -> "${prefix ?: ""}$core.$DEFAULT_NAME_TLD"
    else -> null
  }
}

internal suspend fun knownChatId(rhId: Long?, result: ConnectionPlanResult?): String? = when (val plan = result?.connectionPlan) {
  is ConnectionPlan.ContactAddress -> (plan.contactAddressPlan as? ContactAddressPlan.Known)?.contact?.let { contact ->
    if (chatModel.getContactChat(contact.contactId) == null) {
      chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList()))
    }
    contact.id
  }
  is ConnectionPlan.GroupLink -> (when (val g = plan.groupLinkPlan) {
    is GroupLinkPlan.Known -> g.groupInfo
    is GroupLinkPlan.OwnLink -> g.groupInfo
    else -> null
  })?.let { gInfo ->
    if (chatModel.getGroupChat(gInfo.groupId) == null) {
      chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Group(gInfo, groupChatScope = null), chatItems = emptyList()))
    }
    gInfo.id
  }
  else -> null
}

@Composable
private fun TagsOrConnectByName(
  searchText: MutableState<TextFieldValue>,
  connectNameCandidate: MutableState<String?>,
  desktopView: @Composable (candidate: String) -> Unit,
) {
  val candidate = connectNameCandidate.value
  when {
    candidate == null -> TagsView(searchText)
    !appPlatform.isDesktop -> ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
    else -> desktopView(candidate)
  }
}

@Composable
internal fun ConnectByNameRow(name: String, searchText: MutableState<TextFieldValue>, connectNameCandidate: MutableState<String?>, close: (() -> Unit)?) {
  val view = LocalMultiplatformView()
  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp, vertical = 3.dp)
      .clickable {
        hideKeyboard(view)
        withBGApi {
          planAndConnect(
            chatModel.remoteHostId(),
            name,
            close = close,
            cleanup = {
              searchText.value = TextFieldValue()
              connectNameCandidate.value = null
            },
          )
        }
      },
    shape = RoundedCornerShape(22.dp),
    cornerRadius = 22.dp,
    blurRadius = 5.dp
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .padding(vertical = DEFAULT_PADDING_HALF + 2.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      val icon = if (name.startsWith("@")) MR.images.ic_at else MR.images.ic_tag
      Icon(painterResource(icon), null, Modifier.padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING_HALF).size(22.dp * fontSizeSqrtMultiplier), tint = MaterialTheme.colors.primary)
      Text(String.format(generalGetString(MR.strings.connect_plan_connect_to_name), name), color = MaterialTheme.colors.primary)
    }
  }
}

@Composable
private fun NoChatsView(searchText: MutableState<TextFieldValue>) {
  val activeFilter = remember { chatModel.activeChatTagFilter }.value

  if (searchText.value.text.isBlank()) {
    when (activeFilter) {
      is ActiveFilter.PresetTag -> Text(generalGetString(MR.strings.no_filtered_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
      is ActiveFilter.UserTag -> Text(String.format(generalGetString(MR.strings.no_chats_in_list), activeFilter.tag.chatTagText), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
      is ActiveFilter.Unread -> {
        Row(
          Modifier.clip(shape = CircleShape).clickable { chatModel.activeChatTagFilter.value = null }.padding(DEFAULT_PADDING_HALF),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(
            painterResource(MR.images.ic_filter_list),
            null,
            tint = MaterialTheme.colors.secondary
          )
          Text(generalGetString(MR.strings.no_unread_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
        }
      }
      null -> {
        Text(generalGetString(MR.strings.no_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
      }
    }
  } else {
    Text(generalGetString(MR.strings.no_chats_found), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
  }
}

@Composable
private fun ChatListFeatureCards() {
  val addressCreationCardShown = remember { appPrefs.addressCreationCardShown.state }

  if (!addressCreationCardShown.value && hasConversations(chatModel.chats.value)) {
    Column(modifier = Modifier.padding(16.dp)) {
      ConnectBannerCard()
    }
  }
}

private val TAG_MIN_HEIGHT = 35.dp

@Composable
private fun TagsView(searchText: MutableState<TextFieldValue>) {
  val userTags = remember { chatModel.userTags }
  val presetTags = remember { chatModel.presetTags }
  val collapsiblePresetTags = presetTags.filter { presetCanBeCollapsed(it.key) && it.value > 0 }
  val alwaysShownPresetTags = presetTags.filter { !presetCanBeCollapsed(it.key) && it.value > 0 }
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val unreadTags = remember { chatModel.unreadTags }
  val rhId = chatModel.remoteHostId()

  val rowSizeModifier = Modifier.sizeIn(minHeight = TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)

  TagsRow {
    if (collapsiblePresetTags.size > 1) {
      if (collapsiblePresetTags.size + alwaysShownPresetTags.size + userTags.value.size <= 3) {
        PresetTagKind.entries.filter { t -> (presetTags[t] ?: 0) > 0 }.forEach { tag ->
          ExpandedTagFilterView(tag)
        }
      } else {
        CollapsedTagsFilterView(searchText)
        alwaysShownPresetTags.forEach { tag ->
          ExpandedTagFilterView(tag.key)
        }
      }
    }

    val isLight = MaterialTheme.colors.isLight
    userTags.value.forEach { tag ->
      val current = when (val af = activeFilter.value) {
        is ActiveFilter.UserTag -> af.tag == tag
        else -> false
      }
      val interactionSource = remember { MutableInteractionSource() }
      val showMenu = rememberSaveable { mutableStateOf(false) }
      val saving = remember { mutableStateOf(false) }
      val tagTint by animateColorAsState(
        targetValue = if (current) {
          lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, if (isLight) 0.28f else 0.40f).copy(alpha = 0.56f)
        } else {
          if (isLight) lerp(Color(0xFFF3FAFF), MaterialTheme.colors.primary, 0.12f).copy(alpha = 0.22f)
          else lerp(Color(0xFF0A141C), MaterialTheme.colors.primary, 0.16f).copy(alpha = 0.30f)
        },
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
      )
      Box {
        LiquidGlassSurface(
          modifier = rowSizeModifier
            .expressivePress(interactionSource = interactionSource, targetScale = 0.93f)
            .combinedClickable(
              onClick = {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                if (chatModel.activeChatTagFilter.value == ActiveFilter.UserTag(tag)) {
                  chatModel.activeChatTagFilter.value = null
                } else {
                  chatModel.activeChatTagFilter.value = ActiveFilter.UserTag(tag)
                }
              },
              onLongClick = {
                RichHaptics.perform(HapticPattern.HEAVY_CLICK)
                showMenu.value = true
              },
              interactionSource = interactionSource,
              indication = LocalIndication.current,
              enabled = !saving.value
            )
            .onRightClick { showMenu.value = true },
          shape = RoundedCornerShape(percent = 50),
          cornerRadius = 18.dp,
          blurRadius = 5.dp,
          tintColor = tagTint,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
          ) {
            if (tag.chatTagEmoji != null) {
              ReactionIcon(tag.chatTagEmoji, fontSize = 14.sp)
            } else {
              Icon(
                painterResource(if (current) MR.images.ic_label_filled else MR.images.ic_label),
                null,
                Modifier.size(18.sp.toDp()),
                tint = if (current) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
              )
            }
            Spacer(Modifier.width(4.dp))
            Box {
              val badgeText = if ((unreadTags[tag.chatTagId] ?: 0) > 0) " ●" else ""
              val invisibleText = buildAnnotatedString {
                append(tag.chatTagText)
                withStyle(SpanStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)) {
                  append(badgeText)
                }
              }
              Text(
                text = invisibleText,
                fontWeight = FontWeight.Medium,
                fontSize = 15.sp,
                color = Color.Transparent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              val visibleText = buildAnnotatedString {
                append(tag.chatTagText)
                withStyle(SpanStyle(fontSize = 12.5.sp, color = MaterialTheme.colors.primary)) {
                  append(badgeText)
                }
              }
              Text(
                text = visibleText,
                fontWeight = if (current) FontWeight.Medium else FontWeight.Normal,
                fontSize = 15.sp,
                color = if (current) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
          }
        }
        TagsDropdownMenu(rhId, tag, showMenu, saving)
      }
    }
    val plusClickModifier = Modifier
      .clickable {
        RichHaptics.perform(HapticPattern.CLICK)
        ModalManager.start.showModalCloseable { close ->
          TagListEditor(rhId = rhId, close = close)
        }
      }

    if (userTags.value.isEmpty()) {
      LiquidGlassSurface(
        modifier = rowSizeModifier.then(plusClickModifier),
        shape = RoundedCornerShape(percent = 50),
        cornerRadius = 18.dp,
        blurRadius = 5.dp,
        contentAlignment = Alignment.Center
      ) {
        Row(
          modifier = Modifier.padding(start = 10.dp, top = 4.dp, end = 12.dp, bottom = 4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(painterResource(MR.images.ic_add), stringResource(MR.strings.chat_list_add_list), Modifier.size(18.sp.toDp()), tint = MaterialTheme.colors.primary)
          Spacer(Modifier.width(3.dp))
          Text(stringResource(MR.strings.chat_list_add_list), color = MaterialTheme.colors.onSurface.copy(alpha = 0.85f), fontSize = 14.5.sp)
        }
      }
    } else {
      LiquidGlassSurface(
        modifier = Modifier.size(TAG_MIN_HEIGHT * fontSizeSqrtMultiplier).then(plusClickModifier),
        shape = CircleShape,
        cornerRadius = 18.dp,
        blurRadius = 5.dp,
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(MR.images.ic_add),
          stringResource(MR.strings.chat_list_add_list),
          Modifier.size(19.dp),
          tint = MaterialTheme.colors.primary
        )
      }
    }
  }
}

@Composable
expect fun TagsRow(content: @Composable() (() -> Unit))

@Composable
private fun ExpandedTagFilterView(tag: PresetTagKind) {
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val active = when (val af = activeFilter.value) {
    is ActiveFilter.PresetTag -> af.tag == tag
    else -> false
  }
  val (icon, menuIcon, text) = presetTagLabel(tag, active)
  val isLight = MaterialTheme.colors.isLight

  val chipTint by animateColorAsState(
    targetValue = if (active) {
      lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, if (isLight) 0.28f else 0.40f).copy(alpha = 0.56f)
    } else {
      if (isLight) lerp(Color(0xFFF3FAFF), MaterialTheme.colors.primary, 0.12f).copy(alpha = 0.22f)
      else lerp(Color(0xFF0A141C), MaterialTheme.colors.primary, 0.16f).copy(alpha = 0.30f)
    },
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )
  val contentColor by animateColorAsState(
    targetValue = if (active) {
      MaterialTheme.colors.primary
    } else {
      lerp(MaterialTheme.colors.onSurface, MaterialTheme.colors.primary, 0.15f).copy(alpha = 0.88f)
    },
    animationSpec = spring(dampingRatio = 0.85f, stiffness = 450f)
  )
  val iconScale by animateFloatAsState(
    targetValue = if (active) 1.1f else 1f,
    animationSpec = ExpressiveSprings.Bouncy
  )

  val interactionSource = remember { MutableInteractionSource() }

  LiquidGlassSurface(
    modifier = Modifier
      .sizeIn(minHeight = TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)
      .expressivePress(
        interactionSource = interactionSource,
        targetScale = 0.93f,
        hapticOnPress = HapticPattern.TICK
      )
      .expressiveContainerSize()
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current
      ) {
        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
        if (activeFilter.value == ActiveFilter.PresetTag(tag)) {
          chatModel.activeChatTagFilter.value = null
        } else {
          chatModel.activeChatTagFilter.value = ActiveFilter.PresetTag(tag)
        }
      },
    shape = RoundedCornerShape(percent = 50),
    cornerRadius = 18.dp,
    blurRadius = 5.dp,
    tintColor = chipTint,
    contentAlignment = Alignment.Center
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.Center
    ) {
      Icon(
        painterResource(menuIcon ?: icon),
        stringResource(text),
        Modifier
          .size(18.sp.toDp())
          .graphicsLayer {
            scaleX = iconScale
            scaleY = iconScale
          },
        tint = contentColor
      )
      Spacer(Modifier.width(4.dp))
      Box {
        Text(
          stringResource(text),
          color = contentColor,
          fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
          fontSize = 15.sp
        )
        Text(
          stringResource(text),
          color = Color.Transparent,
          fontWeight = FontWeight.Medium,
          fontSize = 15.sp
        )
      }
    }
  }
}

@Composable
private fun CollapsedTagsFilterView(searchText: MutableState<TextFieldValue>) {
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val presetTags = remember { chatModel.presetTags }
  val showMenu = remember { mutableStateOf(false) }

  val selectedPresetTag = when (val af = activeFilter.value) {
    is ActiveFilter.PresetTag -> if (presetCanBeCollapsed(af.tag)) af.tag else null
    else -> null
  }

  val isLight = MaterialTheme.colors.isLight
  val chipTint = if (selectedPresetTag != null) {
    lerp(MaterialTheme.colors.surface, MaterialTheme.colors.primary, if (isLight) 0.28f else 0.40f).copy(alpha = 0.56f)
  } else {
    if (isLight) lerp(Color(0xFFF3FAFF), MaterialTheme.colors.primary, 0.12f).copy(alpha = 0.22f)
    else lerp(Color(0xFF0A141C), MaterialTheme.colors.primary, 0.16f).copy(alpha = 0.30f)
  }

  LiquidGlassSurface(
    modifier = Modifier
      .size(TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)
      .clickable {
        RichHaptics.perform(HapticPattern.CLICK)
        showMenu.value = true
      },
    shape = CircleShape,
    cornerRadius = 18.dp,
    blurRadius = 5.dp,
    tintColor = chipTint,
    contentAlignment = Alignment.Center
  ) {
    if (selectedPresetTag != null) {
      val (icon, menuIcon, text) = presetTagLabel(selectedPresetTag, true)
      Icon(
        painterResource(menuIcon ?: icon),
        stringResource(text),
        Modifier.size(18.sp.toDp()),
        tint = MaterialTheme.colors.primary
      )
    } else {
      Icon(
        painterResource(MR.images.ic_menu),
        stringResource(MR.strings.chat_list_all),
        tint = lerp(MaterialTheme.colors.onSurface, MaterialTheme.colors.primary, 0.15f).copy(alpha = 0.85f)
      )
    }

    val onCloseMenuAction = remember { mutableStateOf<(() -> Unit)>({}) }
    LaunchedEffect(showMenu.value) {
      if (!showMenu.value) {
        onCloseMenuAction.value.invoke()
        onCloseMenuAction.value = {}
      }
    }

    LiquidGlassDropdownMenu(
      expanded = showMenu.value,
      onDismissRequest = { showMenu.value = false }
    ) {
      if (activeFilter.value != null || searchText.value.text.isNotBlank()) {
        ItemAction(
          stringResource(MR.strings.chat_list_all),
          painterResource(MR.images.ic_menu),
          onClick = {
            onCloseMenuAction.value = {
              searchText.value = TextFieldValue()
              chatModel.activeChatTagFilter.value = null
              onCloseMenuAction.value = {}
            }
            showMenu.value = false
          }
        )
      }
      PresetTagKind.entries.forEach { tag ->
        if ((presetTags[tag] ?: 0) > 0 && presetCanBeCollapsed(tag)) {
          ItemPresetFilterAction(tag, tag == selectedPresetTag, showMenu, onCloseMenuAction)
        }
      }
    }
  }
}

@Composable
fun ItemPresetFilterAction(
  presetTag: PresetTagKind,
  active: Boolean,
  showMenu: MutableState<Boolean>,
  onCloseMenuAction: MutableState<(() -> Unit)>
) {
  val (icon, _, text) = presetTagLabel(presetTag, active)
  ItemAction(
    stringResource(text),
    painterResource(icon),
    color = if (active) MaterialTheme.colors.primary else Color.Unspecified,
    onClick = {
      onCloseMenuAction.value = {
        chatModel.activeChatTagFilter.value = ActiveFilter.PresetTag(presetTag)
        onCloseMenuAction.value = {}
      }
      showMenu.value = false
    }
  )
}

fun filteredChats(
  searchShowingSimplexLink: State<Boolean>,
  searchChatFilteredBySimplexLink: State<Set<String>>,
  searchText: String,
  chats: List<Chat>,
  activeFilter: ActiveFilter? = null,
): List<Chat> {
  val linkChatIds = searchChatFilteredBySimplexLink.value
  return if (linkChatIds.isNotEmpty()) {
    chats.filter { it.id in linkChatIds }
  } else {
    val s = if (searchShowingSimplexLink.value) "" else searchText.trim().lowercase()
    if (s.isEmpty())
      chats.filter { chat -> chat.id == chatModel.chatId.value || (!chat.chatInfo.chatDeleted && !chat.chatInfo.contactCard && filtered(chat, activeFilter)) }
    else {
      chats.filter { chat ->
        chat.id == chatModel.chatId.value ||
          when (val cInfo = chat.chatInfo) {
            is ChatInfo.Direct -> {
              val peerNum = LocalNumberManager.getPeerNumber(cInfo.contact.contactId)
              val normQ = LocalNumberManager.normalize(s)
              val matchesLocalNum = peerNum != null && normQ.length >= 3 && peerNum.contains(normQ, ignoreCase = true)
              !cInfo.contact.chatDeleted && !chat.chatInfo.contactCard && (cInfo.anyNameContains(s) || matchesLocalNum)
            }
            is ChatInfo.Group -> cInfo.anyNameContains(s)
            is ChatInfo.Local -> cInfo.anyNameContains(s)
            is ChatInfo.ContactRequest -> cInfo.anyNameContains(s)
            is ChatInfo.ContactConnection -> cInfo.contactConnection.localAlias.lowercase().contains(s)
            is ChatInfo.InvalidJSON -> false
          }
      }
    }
  }
}


private fun filtered(chat: Chat, activeFilter: ActiveFilter?): Boolean =
  when (activeFilter) {
    is ActiveFilter.PresetTag -> presetTagMatchesChat(activeFilter.tag, chat.chatInfo, chat.chatStats)
    is ActiveFilter.UserTag -> chat.chatInfo.chatTags?.contains(activeFilter.tag.chatTagId) ?: false
    is ActiveFilter.Unread -> chat.unreadTag
    else -> true
  }

fun presetTagMatchesChat(tag: PresetTagKind, chatInfo: ChatInfo, chatStats: Chat.ChatStats): Boolean =
  when (tag) {
    PresetTagKind.GROUP_REPORTS -> chatStats.reportsCount > 0
    PresetTagKind.FAVORITES -> chatInfo.chatSettings?.favorite == true
    PresetTagKind.CONTACTS -> when (chatInfo) {
      is ChatInfo.Direct -> !chatInfo.contact.isContactCard && !chatInfo.contact.chatDeleted
      is ChatInfo.ContactRequest -> true
      is ChatInfo.ContactConnection -> true
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat?.chatType == BusinessChatType.Customer
      else -> false
    }
    PresetTagKind.GROUPS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat == null && !chatInfo.groupInfo.isChannel
      else -> false
    }
    PresetTagKind.CHANNELS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.isChannel
      else -> false
    }
    PresetTagKind.BUSINESS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat?.chatType == BusinessChatType.Business
      else -> false
    }
    PresetTagKind.NOTES -> when (chatInfo) {
      is ChatInfo.Local -> !chatInfo.noteFolder.chatDeleted
      else -> false
    }
  }

private fun presetTagLabel(tag: PresetTagKind, active: Boolean): Triple<ImageResource, ImageResource?, StringResource> =
  when (tag) {
    PresetTagKind.GROUP_REPORTS -> Triple(if (active) MR.images.ic_flag_filled else MR.images.ic_flag, null, MR.strings.chat_list_group_reports)
    PresetTagKind.FAVORITES -> Triple(if (active) MR.images.ic_star_filled else MR.images.ic_star, null, MR.strings.chat_list_favorites)
    PresetTagKind.CONTACTS -> Triple(if (active) MR.images.ic_person_filled else MR.images.ic_person, null, MR.strings.chat_list_contacts)
    PresetTagKind.GROUPS -> Triple(if (active) MR.images.ic_group_filled else MR.images.ic_group, null, MR.strings.chat_list_groups)
    PresetTagKind.CHANNELS -> Triple(if (active) MR.images.ic_bigtop_updates_circle_filled else MR.images.ic_bigtop_updates, MR.images.ic_bigtop_updates, MR.strings.chat_list_channels)
    PresetTagKind.BUSINESS -> Triple(if (active) MR.images.ic_work_filled else MR.images.ic_work, null, MR.strings.chat_list_businesses)
    PresetTagKind.NOTES -> Triple(if (active) MR.images.ic_folder_closed_filled else MR.images.ic_folder_closed, null, MR.strings.chat_list_notes)
  }

private fun presetCanBeCollapsed(tag: PresetTagKind): Boolean = when (tag) {
  PresetTagKind.GROUP_REPORTS -> false
  else -> true
}

fun scrollToBottom(scope: CoroutineScope, listState: LazyListState) {
  scope.launch { try { listState.animateScrollToItem(0) } catch (e: Exception) { Log.e(TAG, e.stackTraceToString()) } }
}

private fun startWebRtcCallByLocalNumber(
  contactId: Long,
  mediaType: CallMediaType,
  onStarted: () -> Unit
) {
  val activeRh = chatModel.remoteHostId()
  val chat = chatModel.chats.value.firstOrNull { c ->
    c.remoteHostId == activeRh && (c.chatInfo as? ChatInfo.Direct)?.contact?.contactId == contactId
  } ?: return
  val contact = (chat.chatInfo as? ChatInfo.Direct)?.contact ?: return
  if (chatModel.activeCall.value != null) return
  if (!contact.ready || !contact.active) {
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.cant_call_contact_alert_title),
      text = generalGetString(MR.strings.cant_call_contact_connecting_wait_alert_text)
    )
    return
  }
  if (!contact.mergedPreferences.calls.enabled.forUser) {
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.calls_prohibited_alert_title),
      text = generalGetString(MR.strings.calls_prohibited_ask_to_enable_calls_alert_text)
    )
    return
  }
  onStarted()
  startChatCall(chat.remoteHostId, chat.chatInfo, mediaType)
}
