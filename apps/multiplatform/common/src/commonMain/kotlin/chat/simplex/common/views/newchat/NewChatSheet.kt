package chat.simplex.common.views.newchat

import SectionDividerSpaced
import SectionItemView
import SectionView
import TextIconSpaced
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import chat.simplex.common.model.*
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.chat.item.CIFileViewScope
import chat.simplex.common.views.chat.topPaddingToContent
import chat.simplex.common.views.chatlist.*
import chat.simplex.common.views.contacts.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.style.TextOverflow
import chat.simplex.p2p.*
import chat.simplex.common.views.usersettings.AirMailNewChatActionRow
import chat.simplex.common.views.usersettings.openAirMailHub
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailManager


private const val FLEX_FORK_CONTACT_URI =
  "https://smp15.simplex.im/a#Bff1fHubt8TbTPQAWJnq6R-kMzROAwXOobA33k-OGLc"


@Composable
fun ModalData.NewChatSheet(rh: RemoteHostInfo?, close: () -> Unit) {
  DisposableEffect(Unit) {
    onDispose {
      connectProgressManager.cancelConnectProgress()
    }
  }

  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val backdropState = rememberChatBackdropState()
  val settingsState = rememberLiquidSettingsState(backdropState)
  val menuHostState = rememberLiquidMenuHostState()

  CompositionLocalProvider(
    LocalChatBackdrop provides backdropState,
    LocalLiquidSettings provides settingsState,
    LocalLiquidMenuHost provides menuHostState
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(MaterialTheme.colors.background)
    ) {
      val closeAll = { ModalManager.start.closeModals() }

           NewChatSheetLayout(
            addContact = {
          ModalManager.start.showModalCloseable(endButtons = { AddContactLearnMoreButton() }) { _ ->
            NewChatView(chatModel.currentRemoteHost.value, NewChatOption.INVITE, close = closeAll)
          }
        },


        scanPaste = {
          ModalManager.start.showModalCloseable(endButtons = { AddContactLearnMoreButton() }) { _ -> NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, showQRCodeScanner = appPlatform.isAndroid, close = closeAll) }
        },
        scanNfc = if (appPlatform.isAndroid && NfcBridge.isSupported) {
          {
            ModalManager.start.showModalCloseable { closeNfc ->
              NfcScanContactView(close = closeNfc, closeAll = closeAll)
            }
          }
        } else null,
        createGroup = {
          ModalManager.start.showCustomModal { close -> AddGroupView(chatModel, chatModel.currentRemoteHost.value, close, closeAll) }
        },
        createChannel = {
          ModalManager.start.showCustomModal { close -> AddChannelView(chatModel, chatModel.currentRemoteHost.value, close, closeAll) }
        },
        rh = rh,
        close = close
      )


      if (!oneHandUI.value) {
        Row(
          modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          LiquidGlassSurface(
            modifier = Modifier.size(48.dp),
            shape = RoundedCornerShape(percent = 50),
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
              .height(48.dp),
            shape = RoundedCornerShape(24.dp),
            cornerRadius = 24.dp,
            contentAlignment = Alignment.Center
          ) {
            Text(
              stringResource(MR.strings.new_chat),
              color = MaterialTheme.colors.onSurface,
              fontWeight = FontWeight.SemiBold,
              style = MaterialTheme.typography.h6
            )
          }

          Spacer(Modifier.size(48.dp))
        }
      } else {
        Column(Modifier.align(Alignment.BottomCenter)) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 6.dp)
              .navigationBarsPadding(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            // 1. Остров «Назад»
            LiquidGlassSurface(
              modifier = Modifier.size(48.dp),
              shape = RoundedCornerShape(percent = 50),
              cornerRadius = 24.dp,
              contentAlignment = Alignment.Center
            ) {
             NavigationButtonBack(onButtonClicked = {
                RichHaptics.perform(HapticPattern.CLICK)
                close()
              })
            }

            // 2. Остров «New chat»
            LiquidGlassSurface(
              modifier = Modifier
                .weight(1f)
                .height(48.dp),
              shape = RoundedCornerShape(24.dp),
              cornerRadius = 24.dp,
              contentAlignment = Alignment.Center
            ) {
              Text(
                stringResource(MR.strings.new_chat),
                color = MaterialTheme.colors.onSurface,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.h6
              )
            }

            Spacer(Modifier.size(48.dp))
          }
        }
      }

      LiquidMenuOverlay(menuHostState)
    }
  }
}

enum class ContactType {
  CARD, CONTACT_WITH_REQUEST, REQUEST, RECENT, CHAT_DELETED, UNLISTED
}

fun chatContactType(chat: Chat): ContactType {
  return when (val cInfo = chat.chatInfo) {
    is ChatInfo.ContactRequest -> ContactType.REQUEST
    is ChatInfo.Direct -> {
      val contact = cInfo.contact
      when {
        contact.nextAcceptContactRequest -> ContactType.CONTACT_WITH_REQUEST
        contact.isContactCard -> ContactType.CARD
        contact.chatDeleted -> ContactType.CHAT_DELETED
        contact.contactStatus == ContactStatus.Active -> ContactType.RECENT
        else -> ContactType.UNLISTED
      }
    }
    else -> ContactType.UNLISTED
  }
}

private fun filterContactTypes(c: List<Chat>, contactTypes: List<ContactType>): List<Chat> {
  return c.filter { chat -> contactTypes.contains(chatContactType(chat)) }
}

@Composable
private fun ModalData.NewChatSheetLayout(
  rh: RemoteHostInfo?,
  addContact: () -> Unit,
  scanPaste: () -> Unit,
  scanNfc: (() -> Unit)?,
  createGroup: () -> Unit,
  createChannel: () -> Unit,
  close: () -> Unit,
) {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val listState = remember { appBarHandler.listState }
  val backdropState = LocalChatBackdrop.current
  val settingsState = LocalLiquidSettings.current
  val density = LocalDensity.current

  LaunchedEffect(Unit) {
    val prevIndex = listState.firstVisibleItemIndex
    val prevOffset = listState.firstVisibleItemScrollOffset
    val total = listState.layoutInfo.totalItemsCount
    if (prevIndex == 0 && prevOffset == 0) return@LaunchedEffect
    snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
      .filter { it == 0 to 0 }
      .collect {
        if (total <= listState.layoutInfo.totalItemsCount) {
          listState.scrollToItem(prevIndex, prevOffset)
        }
        cancel()
      }
  }

  val searchText = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  val searchShowingSimplexLink = remember { mutableStateOf(false) }
  val searchChatFilteredBySimplexLink = remember { mutableStateOf<Set<String>>(emptySet()) }
  val connectNameCandidate = remember { mutableStateOf<String?>(null) }
  val showUnreadAndFavorites = remember { ChatController.appPrefs.showUnreadAndFavorites.state }.value
  val baseContactTypes = remember { listOf(ContactType.CARD, ContactType.CONTACT_WITH_REQUEST, ContactType.REQUEST, ContactType.RECENT) }
  val contactTypes by remember(searchText.value.text.isEmpty()) {
    derivedStateOf { contactTypesSearchTargets(baseContactTypes, searchText.value.text.isEmpty()) }
  }
  val allChats by remember(chatModel.chats.value, contactTypes) {
    derivedStateOf { filterContactTypes(chatModel.chats.value, contactTypes) }
  }
  var scrollDirection by remember { mutableStateOf(ScrollDirection.Idle) }
  var previousIndex by remember { mutableStateOf(0) }
  var previousScrollOffset by remember { mutableStateOf(0) }
  val keyboardState by getKeyboardState()

  LaunchedEffect(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) {
    val currentIndex = listState.firstVisibleItemIndex
    val currentScrollOffset = listState.firstVisibleItemScrollOffset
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

  val filteredContactChats = filteredContactChats(
    showUnreadAndFavorites = showUnreadAndFavorites,
    searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
    searchShowingSimplexLink = searchShowingSimplexLink,
    searchText = searchText.value.text,
    contactChats = allChats
  )

  val sectionModifier = Modifier.fillMaxWidth()
  val deletedContactTypes = listOf(ContactType.CHAT_DELETED)
  val deletedChats by remember(chatModel.chats.value, deletedContactTypes) {
    derivedStateOf { filterContactTypes(chatModel.chats.value, deletedContactTypes) }
  }

  val isLight = MaterialTheme.colors.isLight
  val cardColor = androidx.compose.ui.graphics.lerp(
    MaterialTheme.colors.surface,
    MaterialTheme.colors.primary,
    if (isLight) 0.06f else 0.09f
  )

  var floatingSearchHeight by remember { mutableStateOf(64.dp) }
    val showFlexForkCard = remember(searchText.value.text, searchShowingSimplexLink.value) {
    val q = searchText.value.text.trim().lowercase()
    !searchShowingSimplexLink.value && (
      q.isEmpty() ||
        "ask me about flex fork".contains(q) ||
        "flex".contains(q) ||
        "fork".contains(q)
    )
  }

  val showFloatingSearch by remember {
    derivedStateOf {
      val atStart = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 40
      atStart ||
        searchText.value.text.isNotEmpty() ||
        (appPlatform.isAndroid && keyboardState == KeyboardState.Opened) ||
        scrollDirection == ScrollDirection.Up
    }
  }

   val nfcPainter = rememberNfcPainter()
  val actionButtonsOriginal = buildList {
    add(
      Triple(
        painterResource(MR.images.ic_add_link),
        stringResource(MR.strings.create_1_time_link),
        addContact,
      )
    )
    add(
      Triple(
        painterResource(MR.images.ic_qr_code),
        if (appPlatform.isAndroid) stringResource(MR.strings.scan_paste_link) else stringResource(MR.strings.paste_link),
        scanPaste,
      )
    )

    
    
    if (scanNfc != null) {
      add(
        Triple(
          nfcPainter,
          "Add contact via NFC",
          scanNfc,
        )
      )
    }
    add(
      Triple(
        painterResource(MR.images.ic_group),
        stringResource(MR.strings.create_group_button),
        createGroup,
      )
    )
    add(
      Triple(
        painterResource(MR.images.ic_bigtop_updates),
        stringResource(MR.strings.create_channel_button),
        createChannel,
      )
    )
  }


  @Composable
  fun DeletedChatsItem(actionButtons: List<Triple<Painter, String, () -> Unit>>) {
    if (searchText.value.text.isEmpty()) {
      Spacer(Modifier.padding(bottom = 6.dp))
           Column(
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
      ) {
        actionButtons.forEach {
          NewChatButton(
            icon = it.first,
            text = it.second,
            click = it.third,
          )
        }
        LiquidSettingsCard(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 20.dp,
          rimWidth = 8.dp,
          backgroundColor = cardColor
        ) {
          AirMailNewChatActionRow(onCloseSheet = close)
        }
      }


      if (deletedChats.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        LiquidSettingsCard(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
          cornerRadius = 20.dp,
          rimWidth = 8.dp,
          backgroundColor = cardColor
        ) {
          SectionItemView(
            click = {
              RichHaptics.perform(HapticPattern.CLICK)
              ModalManager.start.showCustomModal { closeDeletedChats ->
                ModalView(
                  close = closeDeletedChats,
                  showAppBar = !oneHandUI.value,
                ) {
                  if (oneHandUI.value) {
                    BackHandler(onBack = closeDeletedChats)
                  }
                  DeletedContactsView(rh = rh, closeDeletedChats = closeDeletedChats, close = {
                    ModalManager.start.closeModals()
                  })
                }
              }
            }
          ) {
            Icon(
              painterResource(MR.images.ic_inventory_2),
              contentDescription = stringResource(MR.strings.deleted_chats),
              tint = MaterialTheme.colors.primary.copy(alpha = 0.85f),
            )
            TextIconSpaced(false)
            Text(text = stringResource(MR.strings.deleted_chats), color = MaterialTheme.colors.onSurface, fontWeight = FontWeight.Medium)
          }
        }
      }
    }
  }

  @Composable
  fun NoFilteredContactsItem() {
    if (filteredContactChats.isEmpty() && allChats.isNotEmpty() && !showFlexForkCard) {
      Column(sectionModifier.fillMaxSize().padding(DEFAULT_PADDING)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
          Text(
            generalGetString(MR.strings.no_filtered_contacts),
            color = MaterialTheme.colors.secondary
          )
        }
      }
    }
  }


  @Composable
  fun OneHandLazyColumn() {
    val blankSpaceSize = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + AppBarHeight * fontSizeSqrtMultiplier
    LazyColumnWithScrollBar(
      state = listState,
      reverseLayout = oneHandUI.value
    ) {
     item {
        val imeDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
        Spacer(Modifier.height(maxOf(blankSpaceSize + floatingSearchHeight, imeDp + floatingSearchHeight + 8.dp)))
      }
      item {
        DeletedChatsItem(actionButtonsOriginal.asReversed())
      }
            if (showFlexForkCard) {
        item(key = "flex_fork_pinned_chat") {
          AskFlexForkPinnedCard(
            cardColor = cardColor,
            onClick = {
              withBGApi {
                planAndConnect(
                  chatModel.remoteHostId(),
                  FLEX_FORK_CONTACT_URI,
                  close = { ModalManager.start.closeModals() },
                  cleanup = null,
                )
              }
            }
          )
        }
      }

      item {
        if (filteredContactChats.isNotEmpty() && searchText.value.text.isEmpty()) {
          Box(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text(
              stringResource(MR.strings.contact_list_header_title),
              style = MaterialTheme.typography.subtitle1,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.primary.copy(alpha = 0.85f)
            )
          }
        }
      }
      item {
        NoFilteredContactsItem()
      }
      itemsIndexed(filteredContactChats, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->
        val nextChatSelected = remember(chat.id, filteredContactChats) {
          derivedStateOf {
            chatModel.chatId.value != null && filteredContactChats.getOrNull(index + 1)?.id == chatModel.chatId.value
          }
        }
        LiquidSettingsCard(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 3.dp),
          cornerRadius = 20.dp,
          rimWidth = 8.dp,
          backgroundColor = cardColor
        ) {
          MaterialTheme(
            colors = MaterialTheme.colors.copy(
              background = cardColor,
              surface = cardColor
            )
          ) {
            ContactListNavLinkView(chat, nextChatSelected, showDeletedChatIcon = true)
          }
        }
      }
      if (appPlatform.isAndroid) {
        item {
          Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        }
      }
    }
  }

  @Composable
  fun NonOneHandLazyColumn() {
    val blankSpaceSize = topPaddingToContent(false)
    LazyColumnWithScrollBar(
      Modifier.imePadding(),
      state = listState,
      reverseLayout = false
    ) {
      item {
        Spacer(Modifier.height(blankSpaceSize + floatingSearchHeight))
      }
      item {
        DeletedChatsItem(actionButtonsOriginal)
      }

      if (showFlexForkCard) {
        item(key = "flex_fork_pinned_chat") {
          AskFlexForkPinnedCard(
            cardColor = cardColor,
            onClick = {
              withBGApi {
                planAndConnect(
                  chatModel.remoteHostId(),
                  FLEX_FORK_CONTACT_URI,
                  close = { ModalManager.start.closeModals() },
                  cleanup = null,
                )
              }
            }
          )
        }
      }

      
      item {
        if (filteredContactChats.isNotEmpty() && searchText.value.text.isEmpty()) {
          Box(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text(
              stringResource(MR.strings.contact_list_header_title),
              style = MaterialTheme.typography.subtitle1,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.primary.copy(alpha = 0.85f)
            )
          }
        }
      }
      item {
        NoFilteredContactsItem()
      }
      itemsIndexed(filteredContactChats, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->
        val nextChatSelected = remember(chat.id, filteredContactChats) {
          derivedStateOf {
            chatModel.chatId.value != null && filteredContactChats.getOrNull(index + 1)?.id == chatModel.chatId.value
          }
        }
        LiquidSettingsCard(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 3.dp),
          cornerRadius = 20.dp,
          rimWidth = 8.dp,
          backgroundColor = cardColor
        ) {
          MaterialTheme(
            colors = MaterialTheme.colors.copy(
              background = cardColor,
              surface = cardColor
            )
          ) {
            ContactListNavLinkView(chat, nextChatSelected, showDeletedChatIcon = true)
          }
        }
      }
      if (appPlatform.isAndroid) {
        item {
          Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
        }
      }
    }
  }

 val toolbarHeight = 60.dp
  val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
  val navBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
  val bottomOverlayOffset = maxOf(imeBottomDp + 6.dp, navBottomDp + toolbarHeight)

  Box(Modifier.fillMaxSize()) {
    // 1. Захватываемая лента кнопок и контактов
    Box(
      Modifier
        .fillMaxSize()
        .captureChatBackdrop(backdropState)
        .background(MaterialTheme.colors.background)
    ) {
      if (oneHandUI.value) {
        OneHandLazyColumn()
      } else {
        NonOneHandLazyColumn()
      }
    }

    // 2. Динамические отражающие ободки на кнопках и контактах
    if (settingsState != null) {
      LiquidSettingsRimOverlay(settingsState)
    }

    // 3. Плавающая жидкая строка поиска поверх ленты
    AnimatedVisibility(
      visible = showFloatingSearch,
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
            if (floatingSearchHeight != newH) floatingSearchHeight = newH
          }
        }
    ) {
      Column(Modifier.fillMaxWidth()) {
        if (oneHandUI.value) {
          connectNameCandidate.value?.let { candidate ->
            ConnectByNameRow(candidate, searchText, connectNameCandidate, close = close)
          }
          ContactsSearchBar(
            listState = listState,
            searchText = searchText,
            searchShowingSimplexLink = searchShowingSimplexLink,
            searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
            connectNameCandidate = connectNameCandidate,
            close = close,
          )
        } else {
          ContactsSearchBar(
            listState = listState,
            searchText = searchText,
            searchShowingSimplexLink = searchShowingSimplexLink,
            searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
            connectNameCandidate = connectNameCandidate,
            close = close,
          )
          connectNameCandidate.value?.let { candidate ->
            ConnectByNameRow(candidate, searchText, connectNameCandidate, close = close)
          }
        }
      }
    }

    if (oneHandUI.value) {
      StatusBarBackground()
    } else {
      NavigationBarBackground(oneHandUI.value, true)
    }
  }
}

@Composable
private fun NewChatButton(
  icon: Painter,
  text: String,
  click: () -> Unit,
  textColor: Color = Color.Unspecified,
  iconColor: Color = MaterialTheme.colors.primary,
  disabled: Boolean = false
) {
  val isLight = MaterialTheme.colors.isLight
  val btnBgColor = androidx.compose.ui.graphics.lerp(
    MaterialTheme.colors.surface,
    MaterialTheme.colors.primary,
    if (isLight) 0.06f else 0.09f
  )
  val interactionSource = remember { MutableInteractionSource() }

  LiquidSettingsCard(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(interactionSource = interactionSource, targetScale = 0.975f),
    cornerRadius = 20.dp,
    rimWidth = 8.dp,
    backgroundColor = btnBgColor
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
          enabled = !disabled
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          click()
        }
        .padding(horizontal = 16.dp, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(
        icon,
        contentDescription = text,
        tint = if (disabled) MaterialTheme.colors.secondary else iconColor,
        modifier = Modifier.size(22.dp)
      )
      Spacer(Modifier.width(14.dp))
      Text(
        text,
        color = if (disabled) MaterialTheme.colors.secondary else if (textColor != Color.Unspecified) textColor else MaterialTheme.colors.onSurface,
        fontWeight = FontWeight.Medium,
        fontSize = 15.5.sp
      )
    }
  }
}

@Composable
private fun AskFlexForkPinnedCard(
  cardColor: Color,
  onClick: () -> Unit,
) {
  val primary = MaterialTheme.colors.primary
  val interactionSource = remember { MutableInteractionSource() }

  LiquidSettingsCard(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp, vertical = 4.dp)
      .expressivePress(interactionSource = interactionSource, targetScale = 0.975f),
    cornerRadius = 22.dp,
    rimWidth = 8.dp,
    backgroundColor = cardColor
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          onClick()
        }
        .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Box(
        modifier = Modifier
          .size(44.dp)
          .clip(RoundedCornerShape(percent = 50))
          .background(primary.copy(alpha = 0.16f))
          .border(1.dp, primary.copy(alpha = 0.35f), RoundedCornerShape(percent = 50)),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painter = painterResource(MR.images.ic_forum),
          contentDescription = "Ask me about FLEX Fork",
          tint = primary,
          modifier = Modifier.size(22.dp)
        )
      }

      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(2.dp)
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          Text(
            text = "Ask me about FLEX Fork",
            color = MaterialTheme.colors.onSurface,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
          )
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(percent = 50))
              .background(primary.copy(alpha = 0.15f))
              .border(0.75.dp, primary.copy(alpha = 0.32f), RoundedCornerShape(percent = 50))
              .padding(horizontal = 8.dp, vertical = 2.dp)
          ) {
            Text(
              text = "Pinned",
              color = primary,
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1
            )
          }
        }

        Text(
          text = "Chat with FLEX Fork creator",
          color = MaterialTheme.colors.secondary,
          fontSize = 13.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}


@Composable
private fun ContactsSearchBar(
  listState: LazyListState,
  searchText: MutableState<TextFieldValue>,
  searchShowingSimplexLink: MutableState<Boolean>,
  searchChatFilteredBySimplexLink: MutableState<Set<String>>,
  connectNameCandidate: MutableState<String?>,
  close: () -> Unit,
) {
  val focusRequester = remember { FocusRequester() }
  var focused by remember { mutableStateOf(false) }

  val dynamicTextColor = androidx.compose.ui.graphics.lerp(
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
        Icon(
          painterResource(MR.images.ic_search),
          contentDescription = null,
          Modifier.padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING_HALF).size(22.dp * fontSizeSqrtMultiplier),
          tint = MaterialTheme.colors.primary.copy(alpha = 0.8f)
        )
        SearchTextField(
          Modifier.weight(1f).onFocusChanged { focused = it.hasFocus }.focusRequester(focusRequester),
          placeholder = stringResource(MR.strings.search_or_paste_simplex_link),
          alwaysVisible = true,
          searchText = searchText,
          trailingContent = null,
          reducedCloseButtonPadding = 0.dp,
        ) {
          searchText.value = searchText.value.copy(it)
        }

        if (connectProgressManager.showConnectProgress != null) {
          Box(Modifier.padding(end = DEFAULT_PADDING_HALF)) {
            CIFileViewScope.progressIndicator(sizeMultiplier = 0.75f)
          }
        }

        val hasText = remember { derivedStateOf { searchText.value.text.isNotEmpty() } }
        if (hasText.value) {
          val hideSearchOnBack: () -> Unit = { searchText.value = TextFieldValue() }
          BackHandler(onBack = hideSearchOnBack)
          KeyChangeEffect(chatModel.currentRemoteHost.value) {
            hideSearchOnBack()
          }
        } else {
          Row {
            val padding = if (appPlatform.isDesktop) 0.dp else 7.dp
            if (chatModel.chats.size > 0) {
              ToggleFilterButton()
            }
            Spacer(Modifier.width(padding))
          }
        }
      }
    }
  }

  val focusManager = LocalFocusManager.current
  val keyboardState = getKeyboardState()
  LaunchedEffect(keyboardState.value) {
    if (keyboardState.value == KeyboardState.Closed && focused) {
      focusManager.clearFocus()
    }
  }
  val view = LocalMultiplatformView()
    LaunchedEffect(Unit) {
    snapshotFlow { searchText.value.text }
      .distinctUntilChanged()
      .collect {
       if (AirMailManager.isAirMailInviteUri(it)) {
          hideKeyboard(view)
          val mailUri = it.trim()
          searchText.value = TextFieldValue()
          AirMailBridge.ensureBridgeStarted()
          AirMailManager.connectFromInviteUri(mailUri)
            .onSuccess { session ->
              close()
              AirMailBridge.openNativeChat(session.sessionId)
            }
            .onFailure {
              close()
              openAirMailHub()
            }
          return@collect
        }

        val target = strConnectTarget(it.trim())

        if (target is ConnectTarget.Link) {
          hideKeyboard(view)
          searchText.value = searchText.value.copy(target.linkText, selection = TextRange.Zero)
          searchShowingSimplexLink.value = true
          searchChatFilteredBySimplexLink.value = emptySet()
          connectNameCandidate.value = null
          connect(
            link = target.text,
            searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
            close = close,
            cleanup = { searchText.value = TextFieldValue() }
          )
        } else {
          val candidate = nameSearchCandidate(it.trim())
          connectNameCandidate.value = candidate
          if (candidate == null && (!searchShowingSimplexLink.value || it.isEmpty())) {
            if (it.isNotEmpty()) {
              focusRequester.requestFocus()
            } else {
              connectProgressManager.cancelConnectProgress()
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

@Composable
private fun ToggleFilterButton() {
  val pref = remember { appPrefs.showUnreadAndFavorites }
  IconButton(onClick = {
    RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
    pref.set(!pref.get())
  }) {
    val sp16 = with(LocalDensity.current) { 16.sp.toDp() }
    Icon(
      painterResource(MR.images.ic_filter_list),
      null,
      tint = if (pref.state.value) MaterialTheme.colors.background else MaterialTheme.colors.secondary,
      modifier = Modifier
        .padding(3.dp)
        .background(color = if (pref.state.value) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .border(width = 1.dp, color = if (pref.state.value) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .padding(3.dp)
        .size(sp16)
    )
  }
}

private fun connect(link: String, searchChatFilteredBySimplexLink: MutableState<Set<String>>, close: () -> Unit, cleanup: (() -> Unit)?) {
  withBGApi {
    planAndConnect(
      chatModel.remoteHostId(),
      link,
      filterKnownContact = { searchChatFilteredBySimplexLink.value = setOf(it.id) },
      close = close,
      cleanup = cleanup,
    )
  }
}

private fun filteredContactChats(
  showUnreadAndFavorites: Boolean,
  searchShowingSimplexLink: State<Boolean>,
  searchChatFilteredBySimplexLink: State<Set<String>>,
  searchText: String,
  contactChats: List<Chat>
): List<Chat> {
  val linkChatIds = searchChatFilteredBySimplexLink.value
  val s = if (searchShowingSimplexLink.value) "" else searchText.trim().lowercase()

  return if (linkChatIds.isNotEmpty()) {
    contactChats.filter { it.id in linkChatIds }
  } else {
    contactChats.filter { chat ->
      filterChat(
        chat = chat,
        searchText = s,
        showUnreadAndFavorites = showUnreadAndFavorites
      )
    }
  }
    .sortedWith(chatsByTypeComparator)
}

private fun filterChat(chat: Chat, searchText: String, showUnreadAndFavorites: Boolean): Boolean {
  var meetsPredicate = true
  val s = searchText.trim().lowercase()
  val cInfo = chat.chatInfo

  if (searchText.isNotEmpty()) {
    meetsPredicate = cInfo.anyNameContains(s)
  }

  if (showUnreadAndFavorites) {
    meetsPredicate = meetsPredicate && (cInfo.chatSettings?.favorite ?: false)
  }

  return meetsPredicate
}

private val chatsByTypeComparator = Comparator<Chat> { chat1, chat2 ->
  val chat1Type = chatContactType(chat1)
  val chat2Type = chatContactType(chat2)

  when {
    chat1Type.ordinal < chat2Type.ordinal -> -1
    chat1Type.ordinal > chat2Type.ordinal -> 1

    else -> chat2.chatInfo.chatTs.compareTo(chat1.chatInfo.chatTs)
  }
}

private fun contactTypesSearchTargets(baseContactTypes: List<ContactType>, searchEmpty: Boolean): List<ContactType> {
  return if (baseContactTypes.contains(ContactType.CHAT_DELETED) || searchEmpty) {
    baseContactTypes
  } else {
    baseContactTypes + ContactType.CHAT_DELETED
  }
}

@Composable
private fun ModalData.DeletedContactsView(rh: RemoteHostInfo?, closeDeletedChats: () -> Unit, close: () -> Unit) {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val isLight = MaterialTheme.colors.isLight
  val cardColor = androidx.compose.ui.graphics.lerp(
    MaterialTheme.colors.surface,
    MaterialTheme.colors.primary,
    if (isLight) 0.06f else 0.09f
  )
  val backdropState = rememberChatBackdropState()
  val settingsState = rememberLiquidSettingsState(backdropState)
  val menuHostState = rememberLiquidMenuHostState()
  val density = LocalDensity.current
  val keyboardState by getKeyboardState()
  var floatingSearchHeight by remember { mutableStateOf(64.dp) }

  CompositionLocalProvider(
    LocalChatBackdrop provides backdropState,
    LocalLiquidSettings provides settingsState,
    LocalLiquidMenuHost provides menuHostState
  ) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colors.background)) {
      val listState = remember { appBarHandler.listState }
      val searchText = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
      val searchShowingSimplexLink = remember { mutableStateOf(false) }
      val searchChatFilteredBySimplexLink = remember { mutableStateOf<Set<String>>(emptySet()) }
      val connectNameCandidate = remember { mutableStateOf<String?>(null) }
      val showUnreadAndFavorites = remember { appPrefs.showUnreadAndFavorites.state }.value
      val allChats by remember(chatModel.chats.value) {
        derivedStateOf { filterContactTypes(chatModel.chats.value, listOf(ContactType.CHAT_DELETED)) }
      }
      val filteredContactChats = filteredContactChats(
        showUnreadAndFavorites = showUnreadAndFavorites,
        searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
        searchShowingSimplexLink = searchShowingSimplexLink,
        searchText = searchText.value.text,
        contactChats = allChats
      )

      val topPaddingToContent = topPaddingToContent(false)
      val toolbarHeight = 60.dp

     Box(
        Modifier
          .fillMaxSize()
          .captureChatBackdrop(backdropState)
          .background(MaterialTheme.colors.background)
      ) {
        LazyColumnWithScrollBar(
          if (!oneHandUI.value) Modifier.imePadding() else Modifier,
          state = listState,
          contentPadding = PaddingValues(
            top = if (!oneHandUI.value) topPaddingToContent + floatingSearchHeight else 0.dp,
            bottom = if (oneHandUI.value) WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + AppBarHeight * fontSizeSqrtMultiplier + floatingSearchHeight else 0.dp
          ),
          reverseLayout = oneHandUI.value,
        ) {
          item {
            if (!oneHandUI.value) {
              Box(contentAlignment = Alignment.Center) {
                AppBarTitle(
                  stringResource(MR.strings.deleted_chats),
                  hostDevice(rh?.remoteHostId),
                  bottomPadding = DEFAULT_PADDING
                )
              }
            }
          }

          item {
            if (filteredContactChats.isEmpty() && allChats.isNotEmpty()) {
              Column(Modifier.fillMaxSize().padding(DEFAULT_PADDING)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                  Text(
                    generalGetString(MR.strings.no_filtered_contacts),
                    color = MaterialTheme.colors.secondary,
                  )
                }
              }
            }
          }

          itemsIndexed(filteredContactChats, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->
            val nextChatSelected = remember(chat.id, filteredContactChats) {
              derivedStateOf {
                chatModel.chatId.value != null && filteredContactChats.getOrNull(index + 1)?.id == chatModel.chatId.value
              }
            }
            LiquidSettingsCard(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 3.dp),
              cornerRadius = 20.dp,
              rimWidth = 8.dp,
              backgroundColor = cardColor
            ) {
              MaterialTheme(
                colors = MaterialTheme.colors.copy(
                  background = cardColor,
                  surface = cardColor
                )
              ) {
                ContactListNavLinkView(chat, nextChatSelected, showDeletedChatIcon = false)
              }
            }
          }
          if (appPlatform.isAndroid) {
            item {
              Spacer(if (oneHandUI.value) Modifier.windowInsetsTopHeight(WindowInsets.statusBars) else Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
          }
        }
      }

      LiquidSettingsRimOverlay(settingsState)

      // Плавающий поиск
   val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
      val navBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
      val bottomOverlayOffset = maxOf(imeBottomDp + 6.dp, navBottomDp + toolbarHeight)

      // Плавающий поиск
      Box(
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
              if (floatingSearchHeight != newH) floatingSearchHeight = newH
            }
          }
      ) {
        ContactsSearchBar(
          listState = listState,
          searchText = searchText,
          searchShowingSimplexLink = searchShowingSimplexLink,
          searchChatFilteredBySimplexLink = searchChatFilteredBySimplexLink,
          connectNameCandidate = connectNameCandidate,
          close = close,
        )
      }

      if (oneHandUI.value) {
        StatusBarBackground()
        Column(Modifier.align(Alignment.BottomCenter)) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 6.dp)
              .navigationBarsPadding(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            LiquidGlassSurface(
              modifier = Modifier.size(48.dp),
              shape = RoundedCornerShape(percent = 50),
              cornerRadius = 24.dp,
              contentAlignment = Alignment.Center
            ) {
             NavigationButtonBack(onButtonClicked = {
                RichHaptics.perform(HapticPattern.CLICK)
                closeDeletedChats()
              })
            }
            LiquidGlassSurface(
              modifier = Modifier
                .weight(1f)
                .height(48.dp),
              shape = RoundedCornerShape(24.dp),
              cornerRadius = 24.dp,
              contentAlignment = Alignment.Center
            ) {
              Text(
                generalGetString(MR.strings.deleted_chats),
                color = MaterialTheme.colors.onSurface,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.h6
              )
            }
            Spacer(Modifier.size(48.dp))
          }
        }
      } else {
        NavigationBarBackground(oneHandUI.value, true)
      }

      LiquidMenuOverlay(menuHostState)
    }
  }
}

@Composable
fun ActionButton(
  text: String?,
  comment: String?,
  icon: Painter,
  disabled: Boolean = false,
  click: () -> Unit = {}
) {
  val interactionSource = remember { MutableInteractionSource() }
  Surface(
    modifier = Modifier.expressivePress(interactionSource = interactionSource, targetScale = 0.94f),
    shape = RoundedCornerShape(18.dp),
    color = Color.Transparent,
    contentColor = LocalContentColor.current
  ) {
    Column(
      Modifier
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
          enabled = !disabled
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          click()
        }
        .padding(8.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      val tint = if (disabled) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
      Icon(
        icon, text,
        tint = tint,
        modifier = Modifier
          .size(40.dp)
          .padding(bottom = 8.dp)
      )
      if (text != null) {
        Text(
          text,
          textAlign = TextAlign.Center,
          fontWeight = FontWeight.Bold,
          color = tint,
          modifier = Modifier.padding(bottom = 4.dp)
        )
      }
      if (comment != null) {
        Text(
          comment,
          textAlign = TextAlign.Center,
          style = MaterialTheme.typography.body2
        )
      }
    }
  }
}

@Composable
fun ActionButton(
  modifier: Modifier,
  text: String?,
  comment: String?,
  icon: Painter,
  tint: Color = MaterialTheme.colors.primary,
  disabled: Boolean = false,
  click: () -> Unit = {}
) {
  val interactionSource = remember { MutableInteractionSource() }
  val contentTint = if (disabled) MaterialTheme.colors.secondary else tint
  val cardBg = if (LocalLiquidSettings.current != null) sectionCardColor() else null

  LiquidSettingsCard(
    modifier = modifier.expressivePress(interactionSource = interactionSource, targetScale = 0.94f),
    cornerRadius = 20.dp,
    rimWidth = 7.dp,
    backgroundColor = cardBg
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .clickable(
          interactionSource = interactionSource,
          indication = LocalIndication.current,
          enabled = !disabled
        ) {
          RichHaptics.perform(HapticPattern.CLICK)
          click()
        }
        .padding(vertical = 10.dp, horizontal = 8.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Icon(
        icon, text,
        tint = contentTint,
        modifier = Modifier
          .size(38.dp)
          .padding(bottom = 6.dp)
      )
      if (text != null) {
        Text(
          text,
          textAlign = TextAlign.Center,
          fontWeight = FontWeight.SemiBold,
          color = contentTint,
          modifier = Modifier.padding(bottom = 4.dp)
        )
      }
      if (comment != null) {
        Text(
          comment,
          textAlign = TextAlign.Center,
          style = MaterialTheme.typography.body2
        )
      }
    }
  }
}

@Composable
fun rememberNfcPainter(): Painter {
  val vector = remember {
    ImageVector.Builder(
      name = "NfcWaves",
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
        moveTo(6f, 8.5f)
        curveTo(8.5f, 10.5f, 8.5f, 13.5f, 6f, 15.5f)
        moveTo(10.5f, 6f)
        curveTo(14.2f, 9.2f, 14.2f, 14.8f, 10.5f, 18f)
        moveTo(15f, 3.5f)
        curveTo(20f, 8f, 20f, 16f, 15f, 20.5f)
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
private fun NfcScanContactView(
  close: () -> Unit,
  closeAll: () -> Unit,
) {
  val nfcState = NfcBridge.state.value
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
  var handledUri by remember { mutableStateOf<String?>(null) }

  DisposableEffect(Unit) {
    NfcBridge.startShareScanning()
    onDispose {
      NfcBridge.stop()
    }
  }

    LaunchedEffect(nfcState) {
    if (nfcState is NfcState.ContactReceived && handledUri != nfcState.uri) {
      handledUri = nfcState.uri
      RichHaptics.perform(HapticPattern.TOGGLE_ON)
      val received = nfcState.uri.trim()
                 if (FlexPqeCrypto.isAirMessageUri(received)) {
        AirMessageManager.ensureLoaded()
        AirMessageManager.connectFromInviteUri(received) { chatId ->
          closeAll()
          openAirMessageChat(chatId)
        }
      } else if (AirMailManager.isAirMailInviteUri(received)) {
        AirMailBridge.ensureBridgeStarted()
        AirMailManager.connectFromInviteUri(received)
          .onSuccess { session ->
            closeAll()
            AirMailBridge.openNativeChat(session.sessionId)
          }
          .onFailure {
            closeAll()
            openAirMailHub()
          }
      } else {
        withBGApi {
          planAndConnect(
            chatModel.remoteHostId(),
            received,
            filterKnownContact = { close() },
            close = closeAll,
            cleanup = null,
          )
        }
      }
    }
  }


  val cardBg = if (dynamic != null) {
    if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
  } else {
    androidx.compose.ui.graphics.lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.055f else 0.11f)
  }

  val body: @Composable () -> Unit = {
    ColumnWithScrollBar(Modifier.padding(horizontal = DEFAULT_PADDING)) {
      AppBarTitle("Add Contact via NFC", withPadding = false)

      LiquidSettingsCard(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 4.dp, vertical = 6.dp),
        cornerRadius = 30.dp,
        rimWidth = 8.dp,
        backgroundColor = cardBg
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
          Box(
            modifier = Modifier
              .size(84.dp)
              .clip(RoundedCornerShape(percent = 50))
              .background(
                when (nfcState) {
                  is NfcState.ContactReceived -> Color(0xFF4CAF50).copy(alpha = 0.16f)
                  is NfcState.Error, is NfcState.Disabled -> MaterialTheme.colors.error.copy(alpha = 0.14f)
                  else -> primary.copy(alpha = 0.14f)
                }
              ),
            contentAlignment = Alignment.Center
          ) {
            Icon(
              painter = when (nfcState) {
                is NfcState.ContactReceived -> painterResource(MR.images.ic_check_filled)
                is NfcState.Error, is NfcState.Disabled -> painterResource(MR.images.ic_close)
                else -> rememberNfcPainter()
              },
              contentDescription = null,
              tint = when (nfcState) {
                is NfcState.ContactReceived -> Color(0xFF4CAF50)
                is NfcState.Error, is NfcState.Disabled -> MaterialTheme.colors.error
                else -> primary
              },
              modifier = Modifier.size(40.dp)
            )
          }

          Text(
            text = when (nfcState) {
              is NfcState.ScanningContact -> "Hold phone near another device or NFC tag"
              is NfcState.ContactReceived -> "Contact received! Connecting..."
              is NfcState.Disabled -> "NFC is turned off"
              is NfcState.Error -> nfcState.message
              else -> "Preparing NFC reader..."
            },
            style = MaterialTheme.typography.subtitle1,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
            textAlign = TextAlign.Center
          )

          Text(
            text = when (nfcState) {
              is NfcState.Disabled -> "Enable NFC in Android settings and tap Retry."
              is NfcState.ContactReceived -> "Creating secure connection..."
              else -> "Ask your contact to tap 'Share via NFC' on their invite link or SimpleX address, then touch the backs of both phones."
            },
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.68f),
            textAlign = TextAlign.Center
          )

          if (nfcState is NfcState.ScanningContact || nfcState is NfcState.ContactReceived) {
            CircularProgressIndicator(
              modifier = Modifier.size(28.dp),
              strokeWidth = 2.5.dp,
              color = primary
            )
          } else {
            Button(
              onClick = {
                RichHaptics.perform(HapticPattern.CLICK)
                handledUri = null
                NfcBridge.startShareScanning()
              },
              shape = RoundedCornerShape(percent = 50),
              colors = ButtonDefaults.buttonColors(
                backgroundColor = primary,
                contentColor = MaterialTheme.colors.onPrimary
              )
            ) {
              Text("Retry NFC Scan")
            }
          }
        }
      }

      Spacer(Modifier.height(24.dp))
    }
  }

  if (LocalLiquidSettings.current != null) {
    body()
  } else {
    LiquidSettingsHost {
      body()
    }
  }
}



@Preview
@Composable
internal fun PreviewNewChatSheet() {
  SimpleXTheme {
    ModalData().NewChatSheet(rh = null, close = {})
  }
}
