package chat.simplex.common.views.chat

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import chat.simplex.common.model.*
import chat.simplex.common.model.CIDirection.GroupRcv
import chat.simplex.common.model.ChatController.appPrefs
import chat.simplex.common.model.ChatModel.activeCall
import chat.simplex.common.model.ChatModel.controller
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.call.*
import chat.simplex.common.views.chat.group.*
import chat.simplex.common.views.chat.item.*
import chat.simplex.common.views.chatlist.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.model.GroupInfo
import chat.simplex.common.platform.*
import chat.simplex.common.platform.AudioPlayer
import chat.simplex.common.views.newchat.ContactConnectionInfoView
import chat.simplex.common.views.newchat.alertProfileImageSize
import chat.simplex.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.datetime.*
import java.io.File
import java.net.URI
import kotlin.math.*
import chat.simplex.common.views.ai.*
import chat.simplex.common.views.usersettings.AirMailCapsuleBadge
import chat.simplex.common.views.usersettings.AirMailChatInfoScreen
import chat.simplex.p2p.mail.AirMailBridge
import chat.simplex.p2p.mail.AirMailManager

@Stable
data class ItemSeparation(val timestamp: Boolean, val largeGap: Boolean, val date: Instant?)

@Composable
fun ConnectInProgressView(s: String) {
  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp, vertical = 3.dp),
    shape = RoundedCornerShape(22.dp),
    cornerRadius = 22.dp
  ) {
    Row(
      Modifier
        .height(54.dp)
        .fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Row(
        Modifier
          .padding(start = 14.dp)
          .fillMaxWidth()
          .weight(1F),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        ComposeProgressIndicator()
        Text(s)
      }

      IconButton(onClick = { connectProgressManager.cancelConnectProgress() }) {
        Icon(
          painterResource(MR.images.ic_close),
          contentDescription = stringResource(MR.strings.cancel_verb),
          tint = MaterialTheme.colors.primary,
          modifier = Modifier.padding(10.dp)
        )
      }
    }
  }
}

@Composable
fun ChatView(
  chatsCtx: ChatModel.ChatsContext,
  staleChatId: State<String?>,
  scrollToItemId: MutableState<Long?> = remember { mutableStateOf(null) },
  onComposed: suspend (chatId: String) -> Unit
) {
  val showSearch = rememberSaveable { mutableStateOf(false) }
  val chat = chatModel.chats.value.firstOrNull { chat -> chat.chatInfo.id == staleChatId.value }

  val remoteHostId = remember { derivedStateOf { chatModel.chats.value.firstOrNull { chat -> chat.chatInfo.id == staleChatId.value }?.remoteHostId } }
  val chatRh = remoteHostId.value
  val activeChat = remember { derivedStateOf {
    var chat = chatModel.chats.value.firstOrNull { chat -> chat.chatInfo.id == staleChatId.value }
    val chatInfo = chat?.chatInfo
    if (
      chatsCtx.secondaryContextFilter is SecondaryContextFilter.GroupChatScopeContext
      && chat != null
      && chatInfo is ChatInfo.Group
    ) {
      val scopeInfo = chatsCtx.secondaryContextFilter.groupScopeInfo
      chat = chat.copy(chatInfo = chatInfo.copy(groupChatScope = scopeInfo))
    }
    chat
  } }
  if (chatsCtx.secondaryContextFilter == null) {
    DisposableEffect(Unit) {
      onDispose {
        if (chatModel.chatId.value == null) {
          if (activeChat.value?.chatInfo?.isAirMail == true) {
            AirMailBridge.onChatClosed()
          }
          if (chatModel.creatingChannelId.value == null) {
            chatModel.groupMembers.value = emptyList()
            chatModel.groupMembersIndexes.value = emptyMap()
            chatModel.membersLoaded.value = false
            ChannelRelaysModel.reset()
          }
        }
      }
    }
  }
  val user = chatModel.currentUser.value
  val chatInfo = activeChat.value?.chatInfo
  if (chat == null || chatInfo == null || user == null) {
    LaunchedEffect(Unit) {
      chatModel.chatId.value = null
      chatModel.chatAgentConnId.value = null
      chatModel.chatSubStatus.value = null
      ModalManager.end.closeModals()
    }
  } else {
    val searchText = rememberSaveable { mutableStateOf("") }
    val useLinkPreviews = true
    val composeState = rememberSaveable(saver = ComposeState.saver()) {
      val draft = chatModel.draft.value
      val sharedContent = chatModel.sharedContent.value
      mutableStateOf(
        if (chatModel.draftChatId.value == draftChatId(staleChatId.value, chatsCtx.groupScopeInfo?.toChatScope()) && draft != null && (sharedContent !is SharedContent.Forward || sharedContent.fromChatInfo.id == staleChatId.value)) {
          draft
        } else {
          ComposeState(useLinkPreviews = useLinkPreviews)
        }
      )
    }
    val attachmentOption = rememberSaveable { mutableStateOf<AttachmentOption?>(null) }
    val attachmentBottomSheetState = rememberModalBottomSheetState(initialValue = ModalBottomSheetValue.Hidden, skipHalfExpanded = true)
    val scope = rememberCoroutineScope()
    val selectedChatItems = rememberSaveable { mutableStateOf(null as Set<Long>?) }
    val showCommandsMenu = rememberSaveable { mutableStateOf(false) }
    val contentFilter = rememberSaveable { mutableStateOf<ContentFilter?>(null) }
    val availableContent = remember { mutableStateOf<List<ContentFilter>>(ContentFilter.initialList) }
    val selectionManager = if (appPlatform.isDesktop) remember { SelectionManager() } else null

    if (appPlatform.isAndroid) {
      DisposableEffect(Unit) {
        onDispose {
          connectProgressManager.cancelConnectProgress()
        }
      }
    }
    LaunchedEffect(Unit) {
      launch {
        snapshotFlow { chatModel.chatId.value }
          .distinctUntilChanged()
          .filterNotNull()
          .collect { chatId ->
            if (appPlatform.isAndroid) {
              connectProgressManager.cancelConnectProgress()
            }
            if (chatsCtx.secondaryContextFilter == null) {
              markUnreadChatAsRead(chatId)
              chatModel.groupMembers.value = emptyList()
              chatModel.groupMembersIndexes.value = emptyMap()
              chatModel.membersLoaded.value = false
            }
            showSearch.value = false
            searchText.value = ""
            contentFilter.value = null
            availableContent.value = ContentFilter.initialList
            selectedChatItems.value = null
            selectionManager?.clearSelection()
            val openedChat = chatModel.getChat(chatId)
            val cInfo = openedChat?.chatInfo
            val openedChatRh = openedChat?.remoteHostId
            if (cInfo != null && cInfo.isAirMail) {
              AirMailBridge.onChatOpened(cInfo)
              availableContent.value = ContentFilter.entries
              withContext(Dispatchers.Main) {
                chatModel.chatAgentConnId.value = null
                chatModel.chatSubStatus.value = null
              }
              return@collect
            }
            if (chatsCtx.secondaryContextFilter == null && (cInfo is ChatInfo.Direct || cInfo is ChatInfo.Group || cInfo is ChatInfo.Local)) {
              updateAvailableContent(openedChatRh, activeChat, availableContent)
            }
            if (cInfo is ChatInfo.Direct && cInfo.contact.activeConn != null) {
              withBGApi {
                val r = chatModel.controller.apiContactInfo(openedChatRh, cInfo.apiId)
                if (r != null) {
                  val contactStats = r.first
                  if (contactStats != null)
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.updateContactConnectionStats(openedChatRh, cInfo.contact, contactStats)
                      chatModel.chatAgentConnId.value = cInfo.contact.activeConn.agentConnId
                      chatModel.chatSubStatus.value = contactStats.subStatus
                    }
                }
              }
            } else {
              withContext(Dispatchers.Main) {
                chatModel.chatAgentConnId.value = null
                chatModel.chatSubStatus.value = null
              }
            }
            if (cInfo is ChatInfo.Group && cInfo.groupInfo.useRelays) {
              withBGApi {
                setGroupMembers(openedChatRh, cInfo.groupInfo, chatModel)
                if (cInfo.groupInfo.membership.memberRole == GroupMemberRole.Owner) {
                  val relays = chatModel.controller.apiGetGroupRelays(openedChatRh, cInfo.groupInfo.groupId)
                  withContext(Dispatchers.Main) {
                    ChannelRelaysModel.set(cInfo.groupInfo.groupId, relays)
                  }
                } else if (cInfo.groupInfo.membership.memberCurrent) {
                  val gInfo = chatModel.controller.apiGetUpdatedGroupLinkData(openedChatRh, cInfo.groupInfo.groupId)
                  if (gInfo != null) {
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.updateGroup(openedChatRh, gInfo)
                    }
                  }
                }
              }
            }
          }
      }
    }
    if (chatsCtx.secondaryContextFilter == null && chatInfo is ChatInfo.Group && chatInfo.groupInfo.membership.memberPending) {
      LaunchedEffect(Unit) {
        val scopeInfo = GroupChatScopeInfo.MemberSupport(groupMember_ = null)
        val supportChatInfo = ChatInfo.Group(chatInfo.groupInfo, groupChatScope = scopeInfo)
        showMemberSupportChatView(
          chatModel.chatId,
          scrollToItemId,
          supportChatInfo,
          scopeInfo
        )
      }
    }
    val view = LocalMultiplatformView()
    val unreadCount = remember {
      derivedStateOf {
        chatsCtx.chats.value.firstOrNull { chat -> chat.chatInfo.id == staleChatId.value }?.chatStats?.unreadCount ?: 0
      }
    }
    val clipboard = LocalClipboardManager.current
    val terminal = chatInfo.activeChatLayout(user) == ChatLayoutMode.Terminal
    CompositionLocalProvider(
      LocalAppBarHandler provides rememberAppBarHandler(chatInfo.id, keyboardCoversBar = false),
      LocalSelectionManager provides selectionManager,
      LocalTerminalLayout provides terminal,
      LocalBubbleLayout provides !terminal,
    ) {
      when (chatInfo) {
        is ChatInfo.Direct, is ChatInfo.Group, is ChatInfo.Local -> {
          var groupMembersJob: Job = remember { Job() }
          val perChatTheme = remember(chatInfo, CurrentColors.value.base) { if (chatInfo is ChatInfo.Direct) chatInfo.contact.uiThemes?.preferredMode(!CurrentColors.value.colors.isLight) else if (chatInfo is ChatInfo.Group) chatInfo.groupInfo.uiThemes?.preferredMode(!CurrentColors.value.colors.isLight) else null }
          val overrides = if (perChatTheme != null) ThemeManager.currentColors(null, perChatTheme, chatModel.currentUser.value?.uiThemes, appPrefs.themeOverrides.get()) else null
          val fullDeleteAllowed = remember(chatInfo) { chatInfo.featureEnabled(ChatFeature.FullDelete) }

          SimpleXThemeOverride(overrides ?: CurrentColors.collectAsState().value) {
            val onSearchValueChanged: (String) -> Unit = onSearchValueChanged@{ value ->
              if (chatInfo.isAirMail) {
                searchText.value = value
                AirMailBridge.updateSearchFilter(chatInfo, contentFilter.value?.contentTag, value)
                return@onSearchValueChanged
              }
              val sameText = searchText.value == value
              val emptyAndClosedSearch = searchText.value.isEmpty() && !showSearch.value && chatsCtx.secondaryContextFilter == null && contentFilter.value == null
              val c = chatModel.getChat(chatInfo.id)
              if ((sameText && contentFilter.value == null) || emptyAndClosedSearch || c == null || chatModel.chatId.value != chatInfo.id) return@onSearchValueChanged
              withBGApi {
                apiFindMessages(chatsCtx, c, contentFilter.value?.contentTag, value)
                searchText.value = value
              }
            }
            ChatLayout(
              chatsCtx = chatsCtx,
              remoteHostId = remoteHostId,
              chat = activeChat,
              unreadCount,
              composeState,
              composeView = { focusRequester ->
                if (selectedChatItems.value == null) {
                  Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                  ) {
                    val connectInProgressText = connectProgressManager.showConnectProgress
                    if (appPlatform.isAndroid && connectInProgressText != null) {
                      ConnectInProgressView(connectInProgressText)
                    }
                    val connectingText = connectingText(chatInfo)
                    if (connectingText != null) {
                      Text(
                        connectingText,
                        Modifier.padding(top = 4.dp),
                        fontSize = 14.sp,
                        color = MaterialTheme.colors.secondary
                      )
                    }
                    ComposeView(
                      rhId = remoteHostId.value, chatModel, chatsCtx, Chat(remoteHostId = chatRh, chatInfo = chatInfo, chatItems = emptyList()), composeState, showCommandsMenu, attachmentOption,
                      showChooseAttachment = { scope.launch { attachmentBottomSheetState.show() } },
                      focusRequester = focusRequester
                    )
                  }
                } else {
                  FlexSelectedItemsButtonsToolbar(
                    chatsCtx = chatsCtx,
                    selectedChatItems = selectedChatItems,
                    chatInfo = chatInfo,
                    deleteItems = { canDeleteForAll: Boolean ->
                      val itemIds = selectedChatItems.value
                      val questionText =
                        if (!canDeleteForAll || fullDeleteAllowed || chatInfo is ChatInfo.Local)
                          generalGetString(MR.strings.delete_messages_cannot_be_undone_warning)
                        else
                          generalGetString(MR.strings.delete_messages_mark_deleted_warning)
                      if (itemIds != null) {
                        deleteMessagesAlertDialog(
                          itemIds.sorted(),
                          questionText = questionText,
                          forAll = canDeleteForAll,
                          editorial = publicGroupEditor(chatInfo),
                          deleteMessages = { ids, forAll ->
                            deleteMessages(chatRh, chatInfo, ids, forAll, moderate = false) {
                              selectedChatItems.value = null
                            }
                          }
                        )
                      }
                    },
                    archiveItems = { archiveItems(chatRh, chatInfo, selectedChatItems) },
                    moderateItems = {
                      if (chatInfo is ChatInfo.Group) {
                        val itemIds = selectedChatItems.value
                        if (itemIds != null) {
                          moderateMessagesAlertDialog(itemIds.sorted(), moderateMessageQuestionText(chatInfo.featureEnabled(ChatFeature.FullDelete), itemIds.size), deleteMessages = { ids ->
                            deleteMessages(chatRh, chatInfo, ids, true, moderate = true) {
                              selectedChatItems.value = null
                            }
                          })
                        }
                      }
                    },
                    forwardItems = {
                      val itemIds = selectedChatItems.value
                      if (!chatInfo.isAirMail && itemIds != null) {
                        withBGApi {
                          val chatItemIds = itemIds.toList()
                          val forwardPlan = controller.apiPlanForwardChatItems(
                            rh = chatRh,
                            fromChatType = chatInfo.chatType,
                            fromChatId = chatInfo.apiId,
                            fromScope = chatInfo.groupChatScope(),
                            chatItemIds = chatItemIds
                          )

                          if (forwardPlan != null) {
                            if (forwardPlan.chatItemIds.count() < chatItemIds.count() || forwardPlan.forwardConfirmation != null) {
                              handleForwardConfirmation(chatRh, forwardPlan, chatInfo)
                            } else {
                              forwardContent(forwardPlan.chatItemIds, chatInfo)
                            }
                          }
                        }
                      }
                    },
                  )
                }
              },
              scrollToItemId,
              attachmentOption,
              attachmentBottomSheetState,
              searchText,
              useLinkPreviews = useLinkPreviews,
              linkMode = chatModel.simplexLinkMode.value,
              selectedChatItems = selectedChatItems,
              back = {
                hideKeyboard(view)
                AudioPlayer.stop()
                if (chatInfo.isAirMail) AirMailBridge.onChatClosed()
                chatModel.chatId.value = null
              },
              info = {
                if (ModalManager.end.hasModalsOpen()) {
                  ModalManager.end.closeModals()
                  return@ChatLayout
                }
                hideKeyboard(view)
                if (chatInfo.isAirMail) {
                  val sid = AirMailBridge.sessionIdFrom(chatInfo)
                  if (sid != null) {
                    ModalManager.end.showCustomModal { close ->
                      ModalView(close, cardScreen = true) {
                        AirMailChatInfoScreen(
                          sessionId = sid,
                          close = close,
                          onDeleted = {
                            close()
                            AirMailBridge.onChatClosed()
                            chatModel.chatId.value = null
                          }
                        )
                      }
                    }
                  }
                  return@ChatLayout
                }
                groupMembersJob.cancel()
                groupMembersJob = scope.launch(Dispatchers.Default) {
                  var preloadedContactInfo: Pair<ConnectionStats?, Profile?>? = null
                  var preloadedCode: String? = null
                  var preloadedLink: GroupLink? = null
                  var preloadedChatId: ChatId? = chatInfo.id
                  if (chatInfo is ChatInfo.Direct) {
                    preloadedContactInfo = chatModel.controller.apiContactInfo(chatRh, chatInfo.apiId)
                    preloadedCode = chatModel.controller.apiGetContactCode(chatRh, chatInfo.apiId)?.second
                  } else if (chatInfo is ChatInfo.Group) {
                    setGroupMembers(chatRh, chatInfo.groupInfo, chatModel)
                    preloadedLink = chatModel.controller.apiGetGroupLink(chatRh, chatInfo.groupInfo.groupId)
                  }
                  if (!isActive) return@launch

                  val selectedItems: MutableState<Set<Long>?> = mutableStateOf(null)
                  ModalManager.end.showCustomModal { close ->
                    val appBar = remember { mutableStateOf(null as @Composable (BoxScope.() -> Unit)?) }
                    ModalView(close, cardScreen = true, appBar = appBar.value) {
                      val chatInfo = remember { activeChat }.value?.chatInfo
                      if (chatInfo is ChatInfo.Direct) {
                        var contactInfo: Pair<ConnectionStats?, Profile?>? by remember(chatInfo.id) { mutableStateOf(if (chatInfo.id == preloadedChatId) preloadedContactInfo else null) }
                        var code: String? by remember(chatInfo.id) { mutableStateOf(if (chatInfo.id == preloadedChatId) preloadedCode else null) }
                        LaunchedEffect(chatInfo.id) {
                          if (chatInfo.id == preloadedChatId) return@LaunchedEffect
                          preloadedChatId = null
                          contactInfo = chatModel.controller.apiContactInfo(chatRh, chatInfo.apiId)
                          preloadedContactInfo = contactInfo
                          code = chatModel.controller.apiGetContactCode(chatRh, chatInfo.apiId)?.second
                          preloadedCode = code
                          preloadedChatId = chatInfo.id
                        }
                        ChatInfoView(chatsCtx, chatModel, chatInfo.contact, contactInfo?.first, contactInfo?.second, chatInfo.localAlias, code, close) {
                          showSearch.value = true
                        }
                      } else if (chatInfo is ChatInfo.Group) {
                        var link: GroupLink? by remember(chatInfo.id) { mutableStateOf(if (chatInfo.id == preloadedChatId) preloadedLink else null) }
                        var linkLoaded by remember(chatInfo.id) { mutableStateOf(chatInfo.id == preloadedChatId) }
                        LaunchedEffect(chatInfo.id) {
                          if (chatInfo.id == preloadedChatId && chatModel.membersLoaded.value) return@LaunchedEffect
                          preloadedChatId = null
                          setGroupMembers(chatRh, chatInfo.groupInfo, chatModel)
                          link = chatModel.controller.apiGetGroupLink(chatRh, chatInfo.groupInfo.groupId)
                          linkLoaded = true
                          preloadedLink = link
                          preloadedChatId = chatInfo.id
                        }
                        GroupChatInfoView(chatsCtx, chatRh, chatInfo.id, link, linkLoaded, selectedItems, appBar, scrollToItemId, {
                          link = it
                          if (chatInfo.id == preloadedChatId) preloadedLink = it
                        }, close, { showSearch.value = true })
                      } else {
                        LaunchedEffect(Unit) {
                          close()
                        }
                      }
                      LaunchedEffect(Unit) {
                        snapshotFlow { activeChat.value?.id }
                          .drop(1)
                          .collect {
                            appBar.value = null
                            selectedItems.value = null
                          }
                      }
                    }
                  }
                }
              },
              showReports = {
                val cInfo = activeChat.value?.chatInfo ?: return@ChatLayout
                if (ModalManager.end.hasModalsOpen()) {
                  ModalManager.end.closeModals()
                  return@ChatLayout
                }
                hideKeyboard(view)
                scope.launch {
                  showGroupReportsView(staleChatId, scrollToItemId, cInfo)
                }
              },
              showSupportChats = {
                val cInfo = activeChat.value?.chatInfo ?: return@ChatLayout
                if (ModalManager.end.hasModalsOpen()) {
                  ModalManager.end.closeModals()
                  return@ChatLayout
                }
                hideKeyboard(view)
                scope.launch {
                  if (cInfo is ChatInfo.Group && cInfo.groupInfo.membership.memberRole >= GroupMemberRole.Moderator) {
                    ModalManager.end.showCustomModal { close ->
                      MemberSupportView(
                        chatRh,
                        chat,
                        cInfo.groupInfo,
                        scrollToItemId,
                        close
                      )
                    }
                  } else if (cInfo is ChatInfo.Group) {
                    val scopeInfo = GroupChatScopeInfo.MemberSupport(groupMember_ = null)
                    val supportChatInfo = ChatInfo.Group(cInfo.groupInfo, groupChatScope = scopeInfo)
                    scope.launch {
                      showMemberSupportChatView(
                        chatModel.chatId,
                        scrollToItemId = scrollToItemId,
                        supportChatInfo,
                        scopeInfo
                      )
                    }
                  }
                }
              },
              showMemberInfo = { groupInfo: GroupInfo, member: GroupMember ->
                hideKeyboard(view)
                groupMembersJob.cancel()
                val connStats = mutableStateOf<ConnectionStats?>(null)
                val connectionCode = mutableStateOf<String?>(null)
                val connectionLoaded = mutableStateOf(false)
                if (chatsCtx.secondaryContextFilter == null) {
                  ModalManager.end.closeModals()
                }
                ModalManager.end.showModalCloseable(showClose = true, cardScreen = true) { close ->
                  GroupMemberInfoView(chatRh, groupInfo, member, scrollToItemId, connStats, connectionCode, connectionLoaded, chatModel, openedFromSupportChat = false, close = close, closeAll = close)
                }
                groupMembersJob = scope.launch(Dispatchers.Default) {
                  val r = chatModel.controller.apiGroupMemberInfo(chatRh, groupInfo.groupId, member.groupMemberId)
                  val stats = r?.second
                  val (updatedMember, code) = if ((member.memberActive || (groupInfo.useRelays && member.memberCurrent)) && member.memberRole != GroupMemberRole.Relay) {
                    val memCode = chatModel.controller.apiGetGroupMemberCode(chatRh, groupInfo.apiId, member.groupMemberId)
                    (memCode?.first ?: r?.first) to memCode?.second
                  } else {
                    r?.first to null
                  }
                  if (!isActive || chatModel.chatId.value != groupInfo.id) return@launch
                  if (updatedMember != null) {
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.upsertGroupMember(chatRh, groupInfo, updatedMember)
                    }
                  }
                  connStats.value = stats
                  connectionCode.value = code
                  connectionLoaded.value = true
                }
              },
              loadMessages = { chatId, pagination, visibleItemIndexes ->
                val c = chatModel.getChat(chatId)
                if (chatModel.chatId.value != chatId) return@ChatLayout
                if (c != null && !c.chatInfo.isAirMail) {
                  apiLoadMessages(chatsCtx, c.remoteHostId, c.chatInfo.chatType, c.chatInfo.apiId, pagination, contentFilter.value?.contentTag, searchText.value, null, visibleItemIndexes)
                }
              },
              deleteMessage = { itemId, mode ->
                if (chatInfo.isAirMail) {
                  AirMailBridge.deleteItems(chatInfo, listOf(itemId), mode == CIDeleteMode.cidmBroadcast)
                  return@ChatLayout
                }
                withBGApi {
                  val toDeleteItem = reversedChatItemsStatic(chatsCtx).lastOrNull { it.id == itemId }
                  val toModerate = toDeleteItem?.memberToModerate(chatInfo)
                  val groupInfo = toModerate?.first
                  val groupMember = toModerate?.second
                  val deletedChatItem: ChatItem?
                  val toChatItem: ChatItem?
                  val r = if (mode == CIDeleteMode.cidmBroadcast && groupInfo != null && groupMember != null) {
                    chatModel.controller.apiDeleteMemberChatItems(
                      chatRh,
                      groupId = groupInfo.groupId,
                      itemIds = listOf(itemId)
                    )
                  } else {
                    chatModel.controller.apiDeleteChatItems(
                      chatRh,
                      type = chatInfo.chatType,
                      id = chatInfo.apiId,
                      scope = chatInfo.groupChatScope(),
                      itemIds = listOf(itemId),
                      mode = mode
                    )
                  }
                  val deleted = r?.firstOrNull()
                  if (deleted != null) {
                    deletedChatItem = deleted.deletedChatItem.chatItem
                    toChatItem = deleted.toChatItem?.chatItem
                    withContext(Dispatchers.Main) {
                      if (toChatItem != null) {
                        chatModel.chatsContext.upsertChatItem(chatRh, chatInfo, toChatItem)
                      } else {
                        chatModel.chatsContext.removeChatItem(chatRh, chatInfo, deletedChatItem)
                      }
                      val deletedItem = deleted.deletedChatItem.chatItem
                      if (deletedItem.isActiveReport) {
                        chatModel.chatsContext.decreaseGroupReportsCounter(chatRh, chatInfo.id)
                      }
                      chatModel.chatsContext.updateChatInfo(chatRh, deleted.deletedChatItem.chatInfo)
                    }
                    withContext(Dispatchers.Main) {
                      if (toChatItem != null) {
                        chatModel.secondaryChatsContext.value?.upsertChatItem(chatRh, chatInfo, toChatItem)
                      } else {
                        chatModel.secondaryChatsContext.value?.removeChatItem(chatRh, chatInfo, deletedChatItem)
                      }
                    }
                  }
                }
              },
              deleteMessages = { itemIds -> deleteMessages(chatRh, chatInfo, itemIds, false, moderate = false) },
              archiveReports = { itemIds, forAll -> archiveReports(chatRh, chatInfo, itemIds, forAll) },
              receiveFile = { fileId ->
                if (!chatInfo.isAirMail) {
                  withBGApi { chatModel.controller.receiveFile(chatRh, user, fileId) }
                }
              },
              cancelFile = { fileId ->
                if (!chatInfo.isAirMail) {
                  withBGApi { chatModel.controller.cancelFile(chatRh, user, fileId) }
                }
              },
              joinGroup = { groupId, onComplete ->
                withBGApi {
                  chatModel.controller.apiJoinGroup(chatRh, groupId)
                  onComplete.invoke()
                }
              },
              startCall = out@{ media ->
                if (!chatInfo.isAirMail) startChatCall(chatRh, chatInfo, media)
              },
              endCall = {
                val call = chatModel.activeCall.value
                if (call != null) withBGApi { chatModel.callManager.endCall(call) }
              },
              acceptCall = { contact ->
                hideKeyboard(view)
                withBGApi {
                  val invitation = chatModel.callInvitations.remove(contact.id)
                    ?: controller.apiGetCallInvitations(chatModel.remoteHostId()).firstOrNull { it.contact.id == contact.id }
                  if (invitation == null) {
                    AlertManager.shared.showAlertMsg(generalGetString(MR.strings.call_already_ended))
                  } else {
                    chatModel.callManager.acceptIncomingCall(invitation = invitation)
                  }
                }
              },
              acceptFeature = { contact, feature, param ->
                if (!chatInfo.isAirMail) {
                  withBGApi {
                    chatModel.controller.allowFeatureToContact(chatRh, contact, feature, param)
                  }
                }
              },
              openDirectChat = { contactId ->
                scope.launch {
                  openDirectChat(chatRh, contactId)
                }
              },
              forwardItem = { cInfo, cItem ->
                if (cInfo.isAirMail) return@ChatLayout
                chatModel.chatId.value = null
                chatModel.sharedContent.value = SharedContent.Forward(listOf(cItem), cInfo)
              },
              updateContactStats = { contact ->
                if (chatInfo.isAirMail) return@ChatLayout
                withBGApi {
                  val r = chatModel.controller.apiContactInfo(chatRh, chatInfo.apiId)
                  if (r != null) {
                    val contactStats = r.first
                    if (contactStats != null)
                      withContext(Dispatchers.Main) {
                        chatModel.chatsContext.updateContactConnectionStats(chatRh, contact, contactStats)
                      }
                  }
                }
              },
              updateMemberStats = { groupInfo, member ->
                withBGApi {
                  val r = chatModel.controller.apiGroupMemberInfo(chatRh, groupInfo.groupId, member.groupMemberId)
                  if (r != null) {
                    val memStats = r.second
                    if (memStats != null) {
                      withContext(Dispatchers.Main) {
                        chatModel.chatsContext.updateGroupMemberConnectionStats(chatRh, groupInfo, r.first, memStats)
                      }
                    }
                  }
                }
              },
              syncContactConnection = { contact ->
                if (chatInfo.isAirMail) {
                  AirMailManager.pollNow()
                  return@ChatLayout
                }
                withBGApi {
                  val cStats = chatModel.controller.apiSyncContactRatchet(chatRh, contact.contactId, force = false)
                  if (cStats != null) {
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.updateContactConnectionStats(chatRh, contact, cStats)
                    }
                  }
                }
              },
              syncMemberConnection = { groupInfo, member ->
                withBGApi {
                  val r = chatModel.controller.apiSyncGroupMemberRatchet(chatRh, groupInfo.apiId, member.groupMemberId, force = false)
                  if (r != null) {
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.updateGroupMemberConnectionStats(chatRh, groupInfo, r.first, r.second)
                    }
                  }
                }
              },
              findModelChat = { chatId ->
                chatModel.getChat(chatId)
              },
              findModelMember = { memberId ->
                chatModel.groupMembers.value.find { it.id == memberId }
              },
              setReaction = { cInfo, cItem, add, reaction ->
                if (cInfo.isAirMail) {
                  AirMailBridge.setReaction(cInfo, cItem, add, reaction)
                  return@ChatLayout
                }
                withBGApi {
                  val updatedCI = chatModel.controller.apiChatItemReaction(
                    rh = chatRh,
                    type = cInfo.chatType,
                    id = cInfo.apiId,
                    scope = cInfo.groupChatScope(),
                    itemId = cItem.id,
                    add = add,
                    reaction = reaction
                  )
                  if (updatedCI != null) {
                    withContext(Dispatchers.Main) {
                      chatModel.chatsContext.updateChatItem(cInfo, updatedCI)
                    }
                    withContext(Dispatchers.Main) {
                      chatModel.secondaryChatsContext.value?.updateChatItem(cInfo, updatedCI)
                    }
                  }
                }
              },
              showItemDetails = { cInfo, cItem ->
                if (cInfo.isAirMail) return@ChatLayout
                suspend fun loadChatItemInfo(): Pair<ChatItem, ChatItemInfo>? = coroutineScope {
                  val ciInfo = chatModel.controller.apiGetChatItemInfo(chatRh, cInfo.chatType, cInfo.apiId, cInfo.groupChatScope(), cItem.id)
                  if (ciInfo != null) {
                    if (chatInfo is ChatInfo.Group) {
                      setGroupMembers(chatRh, chatInfo.groupInfo, chatModel)
                      if (!isActive) return@coroutineScope null
                    }
                  }
                  ciInfo
                }
                groupMembersJob.cancel()
                groupMembersJob = scope.launch {
                  var initialCiInfo = withContext(Dispatchers.Default) { loadChatItemInfo() } ?: return@launch
                  if (!ModalManager.end.hasModalOpen(ModalViewId.SECONDARY_CHAT)) {
                    ModalManager.end.closeModals()
                  } else if (ModalManager.end.isTopModalOpen(ModalViewId.CHAT_ITEM_INFO)) {
                    ModalManager.end.closeModal()
                  }
                  ModalManager.end.showModalCloseable(id = ModalViewId.CHAT_ITEM_INFO, endButtons = {
                    ShareButton {
                      clipboard.shareText(itemInfoShareText(chatModel, initialCiInfo.first, initialCiInfo.second, chatModel.controller.appPrefs.developerTools.get()))
                    }
                  }) { close ->
                    key(this) {
                      var ciInfo by remember(cItem.id) { mutableStateOf(initialCiInfo) }
                      val (item, info) = ciInfo
                      ChatItemInfoView(chatRh, item, info, devTools = chatModel.controller.appPrefs.developerTools.get(), chatInfo)
                      LaunchedEffect(cItem.id) {
                        withContext(Dispatchers.Default) {
                          for (msg in controller.messagesChannel) {
                            if (msg.rhId == chatRh &&
                              msg is API.Result &&
                              msg.res is CR.ChatItemsStatusesUpdated &&
                              msg.res.chatItems.any { it.chatItem.id == cItem.id }
                            ) {
                              ciInfo = loadChatItemInfo() ?: return@withContext
                              initialCiInfo = ciInfo
                            }
                          }
                        }
                      }
                      KeyChangeEffect(chatModel.chatId.value) {
                        close()
                      }
                    }
                  }
                }
              },
              addMembers = { groupInfo -> addGroupMembers(view = view, groupInfo = groupInfo, rhId = chatRh, close = { ModalManager.end.closeModals() }) },
              openGroupLink = { groupInfo -> openGroupLink(view = view, groupInfo = groupInfo, rhId = chatRh, close = { ModalManager.end.closeModals() }) },
              markItemsRead = { itemsIds ->
                if (chatInfo.isAirMail) {
                  AirMailBridge.sessionIdFrom(chatInfo)?.let { AirMailManager.setOpenSession(it) }
                  return@ChatLayout
                }
                withBGApi {
                  val updatedChatInfo = chatModel.controller.apiChatItemsRead(
                    chatRh,
                    chatInfo.chatType,
                    chatInfo.apiId,
                    chatInfo.groupChatScope(),
                    itemsIds
                  )
                  withContext(Dispatchers.Main) {
                    chatModel.chatsContext.markChatItemsRead(chatRh, chatInfo.id, itemsIds)
                    ntfManager.cancelNotificationsForChat(chatInfo.id)
                    if (updatedChatInfo != null) {
                      chatModel.chatsContext.updateChatInfo(chatRh, updatedChatInfo)
                    }
                  }
                  withContext(Dispatchers.Main) {
                    chatModel.secondaryChatsContext.value?.markChatItemsRead(chatRh, chatInfo.id, itemsIds)
                  }
                }
              },
              markChatRead = {
                if (chatInfo.isAirMail) {
                  AirMailBridge.sessionIdFrom(chatInfo)?.let { AirMailManager.setOpenSession(it) }
                  return@ChatLayout
                }
                withBGApi {
                  chatModel.controller.apiChatRead(
                    chatRh,
                    chatInfo.chatType,
                    chatInfo.apiId
                  )
                  withContext(Dispatchers.Main) {
                    chatModel.chatsContext.markChatItemsRead(chatRh, chatInfo.id)
                    ntfManager.cancelNotificationsForChat(chatInfo.id)
                  }
                  withContext(Dispatchers.Main) {
                    chatModel.secondaryChatsContext.value?.markChatItemsRead(chatRh, chatInfo.id)
                  }
                }
              },
              changeNtfsState = { enabled ->
                if (chatInfo.isAirMail) {
                  AirMailBridge.setNotifications(chatInfo, enabled)
                } else {
                  toggleNotifications(chatRh, chatInfo, enabled, chatModel)
                }
              },
              onSearchValueChanged = onSearchValueChanged,
              closeSearch = {
                if (chatModel.openAroundItemId.value == null) {
                  onSearchValueChanged("")
                }
                showSearch.value = false
                searchText.value = ""
                contentFilter.value = null
                val cInfo = activeChat.value?.chatInfo
                if (cInfo != null && cInfo.isAirMail) {
                  availableContent.value = ContentFilter.entries
                } else if (chatsCtx.secondaryContextFilter == null && (cInfo is ChatInfo.Direct || cInfo is ChatInfo.Group || cInfo is ChatInfo.Local)) {
                  updateAvailableContent(chatRh, activeChat, availableContent)
                }
              },
              onComposed,
              developerTools = remember { chatModel.controller.appPrefs.developerTools.state }.value,
              showViaProxy = chatModel.controller.appPrefs.showSentViaProxy.get(),
              showSearch = showSearch,
              showCommandsMenu = showCommandsMenu,
              contentFilter = contentFilter,
              availableContent = availableContent,
              searchPlaceholder = contentFilter.value?.searchPlaceholder?.let { generalGetString(it) }
            )
          }
        }
        is ChatInfo.ContactConnection -> {
          val close = { chatModel.chatId.value = null }
          ModalView(close, showClose = appPlatform.isAndroid, cardScreen = true, content = {
            ContactConnectionInfoView(chatModel, chatRh, chatInfo.contactConnection.connLinkInv, chatInfo.contactConnection, false, close)
          })
          LaunchedEffect(chatInfo.id) {
            onComposed(chatInfo.id)
            ModalManager.end.closeModals()
            withContext(Dispatchers.Main) {
              chatModel.chatsContext.chatItems.clearAndNotify()
            }
          }
        }
        is ChatInfo.InvalidJSON -> {
          val close = { chatModel.chatId.value = null }
          ModalView(close, showClose = appPlatform.isAndroid, endButtons = { ShareButton { clipboard.shareText(chatInfo.json) } }, content = {
            InvalidJSONView(chatInfo.json)
          })
          LaunchedEffect(chatInfo.id) {
            onComposed(chatInfo.id)
            ModalManager.end.closeModals()
            withContext(Dispatchers.Main) {
              chatModel.chatsContext.chatItems.clearAndNotify()
            }
          }
        }
        else -> {}
      }
    }
  }
}

fun updateAvailableContent(chatRh: Long?, activeChat: State<Chat?>, availableContent: MutableState<List<ContentFilter>>) {
  withBGApi {
    val chatInfo = activeChat.value?.chatInfo
    if (chatInfo == null || chatInfo.isAirMail || (chatInfo !is ChatInfo.Direct && chatInfo !is ChatInfo.Group && chatInfo !is ChatInfo.Local)) return@withBGApi
    val types = chatModel.controller.apiGetChatContentTypes(chatRh, chatInfo.chatType, chatInfo.apiId, null)
    if (activeChat.value?.chatInfo?.id != chatInfo.id) return@withBGApi
    if (types == null) {
      availableContent.value = ContentFilter.entries
    } else {
      val typeSet: Set<MsgContentTag> = types.union(ContentFilter.alwaysShow)
      availableContent.value = ContentFilter.entries.filter { it -> typeSet.contains(it.contentTag) }
    }
  }
}

private fun connectingText(chatInfo: ChatInfo): String? {
  return when (chatInfo) {
    is ChatInfo.Direct ->
      if (chatInfo.isAirMail) {
        null
      } else if (
        !chatInfo.contact.sndReady
        && chatInfo.contact.active
        && !chatInfo.contact.sendMsgToConnect
        && !chatInfo.contact.nextAcceptContactRequest
      ) {
        if ((chatInfo.contact.preparedContact?.uiConnLinkType == ConnectionMode.Con && !chatInfo.contact.isBot) || chatInfo.contact.contactGroupMemberId != null) {
          generalGetString(MR.strings.contact_should_accept)
        } else {
          generalGetString(MR.strings.contact_connection_pending)
        }
      } else {
        null
      }

    is ChatInfo.Group ->
      if (chatInfo.groupInfo.useRelays) {
        null
      } else {
        when (chatInfo.groupInfo.membership.memberStatus) {
          GroupMemberStatus.MemUnknown -> if (chatInfo.groupInfo.preparedGroup?.connLinkStartedConnection == true) generalGetString(MR.strings.group_connection_pending) else null
          GroupMemberStatus.MemAccepted -> generalGetString(MR.strings.group_connection_pending)
          else -> null
        }
      }

    else -> null
  }
}

fun startChatCall(remoteHostId: Long?, chatInfo: ChatInfo, media: CallMediaType) {
  withBGApi {
    if (chatInfo is ChatInfo.Direct) {
      val contactInfo = chatModel.controller.apiContactInfo(remoteHostId, chatInfo.contact.contactId)
      val profile = contactInfo?.second ?: chatModel.currentUser.value?.profile?.toProfile() ?: return@withBGApi
      activeCall.value?.androidCallState?.close()
      chatModel.activeCall.value = Call(remoteHostId = remoteHostId, contact = chatInfo.contact, callUUID = null, callState = CallState.WaitCapabilities, initialCallType = media, userProfile = profile, androidCallState = platform.androidCreateActiveCallState())
      chatModel.showCallView.value = true
      chatModel.callCommand.add(WCallCommand.Capabilities(media))
    }
  }
}

@Composable
fun ChatLayout(
  chatsCtx: ChatModel.ChatsContext,
  remoteHostId: State<Long?>,
  chat: State<Chat?>,
  unreadCount: State<Int>,
  composeState: MutableState<ComposeState>,
  composeView: (@Composable (FocusRequester?) -> Unit),
  scrollToItemId: MutableState<Long?>,
  attachmentOption: MutableState<AttachmentOption?>,
  attachmentBottomSheetState: ModalBottomSheetState,
  searchValue: State<String>,
  useLinkPreviews: Boolean,
  linkMode: SimplexLinkMode,
  selectedChatItems: MutableState<Set<Long>?>,
  back: () -> Unit,
  info: () -> Unit,
  showReports: () -> Unit,
  showSupportChats: () -> Unit,
  showMemberInfo: (GroupInfo, GroupMember) -> Unit,
  loadMessages: suspend (ChatId, ChatPagination, visibleItemIndexesNonReversed: () -> IntRange) -> Unit,
  deleteMessage: (Long, CIDeleteMode) -> Unit,
  deleteMessages: (List<Long>) -> Unit,
  archiveReports: (List<Long>, Boolean) -> Unit,
  receiveFile: (Long) -> Unit,
  cancelFile: (Long) -> Unit,
  joinGroup: (Long, () -> Unit) -> Unit,
  startCall: (CallMediaType) -> Unit,
  endCall: () -> Unit,
  acceptCall: (Contact) -> Unit,
  acceptFeature: (Contact, ChatFeature, Int?) -> Unit,
  openDirectChat: (Long) -> Unit,
  forwardItem: (ChatInfo, ChatItem) -> Unit,
  updateContactStats: (Contact) -> Unit,
  updateMemberStats: (GroupInfo, GroupMember) -> Unit,
  syncContactConnection: (Contact) -> Unit,
  syncMemberConnection: (GroupInfo, GroupMember) -> Unit,
  findModelChat: (String) -> Chat?,
  findModelMember: (String) -> GroupMember?,
  setReaction: (ChatInfo, ChatItem, Boolean, MsgReaction) -> Unit,
  showItemDetails: (ChatInfo, ChatItem) -> Unit,
  addMembers: (GroupInfo) -> Unit,
  openGroupLink: (GroupInfo) -> Unit,
  markItemsRead: (List<Long>) -> Unit,
  markChatRead: () -> Unit,
  changeNtfsState: (MsgFilter) -> Unit,
  onSearchValueChanged: (String) -> Unit,
  closeSearch: () -> Unit,
  onComposed: suspend (chatId: String) -> Unit,
  developerTools: Boolean,
  showViaProxy: Boolean,
  showSearch: MutableState<Boolean>,
  showCommandsMenu: MutableState<Boolean>,
  contentFilter: MutableState<ContentFilter?>,
  availableContent: State<List<ContentFilter>>,
  searchPlaceholder: String?
) {
  val chatInfo = remember(chat) { derivedStateOf<ChatInfo?> { chat.value?.chatInfo } }
  val scope = rememberCoroutineScope()
  val attachmentDisabled = remember(composeState) { derivedStateOf<Boolean> { composeState.value.attachmentDisabled == true } }
  Box(
    Modifier
      .fillMaxWidth()
      .desktopOnExternalDrag(
        enabled = remember(attachmentDisabled.value, chatInfo.value?.sendMsgEnabled) { mutableStateOf(!attachmentDisabled.value && chatInfo.value?.sendMsgEnabled == true) }.value,
        onFiles = { paths -> composeState.onFilesAttached(paths.map { it.toURI() }) },
        onImage = { file -> CoroutineScope(Dispatchers.IO).launch { composeState.processPickedMedia(listOf(file.toURI()), null) } },
        onText = {},
      )
  ) {
    val chatBackdropState = rememberChatBackdropState()
    val liquidMenuHostState = rememberLiquidMenuHostState()
    val portalController = remember { MessagePortalController() }
    val aiHelperController = rememberFlexAiHelperController(chatInfo.value?.id ?: "")
    LaunchedEffect(chatInfo.value?.id) {
      portalController.resetForChat()
      aiHelperController.close()
    }
    LaunchedEffect(selectedChatItems.value != null, attachmentBottomSheetState.isVisible) {
      if (selectedChatItems.value != null || attachmentBottomSheetState.isVisible) {
        aiHelperController.close()
      }
    }
    val latestOpenItemId = chatsCtx.chatItems.value.lastOrNull()?.id
    LaunchedEffect(chatInfo.value?.id, latestOpenItemId, chatsCtx.chatItems.value.size) {
      if (chatInfo.value?.isAirMail != true) {
        TemporaryChatManager.syncOpenChatActivity(chatInfo.value, chatsCtx.chatItems.value)
      }
    }

    CompositionLocalProvider(
      LocalChatBackdrop provides chatBackdropState,
      LocalLiquidMenuHost provides liquidMenuHostState,
      LocalMessagePortalController provides portalController,
      LocalFlexAiHelperController provides aiHelperController
    ) {
      ModalBottomSheetLayout(
        scrimColor = Color.Black.copy(alpha = 0.16F),
        sheetElevation = 0.dp,
        sheetBackgroundColor = Color.Transparent,
        sheetContentColor = MaterialTheme.colors.onSurface,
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
                attachmentOption,
                hide = { scope.launch { attachmentBottomSheetState.hide() } }
              )
            }
          }
        },
        sheetState = attachmentBottomSheetState,
        sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
      ) {
        val composeViewHeight = remember { mutableStateOf(0.dp) }
        Box(
          Modifier
            .fillMaxSize()
            .background(MaterialTheme.colors.background)
            .dismissAiHelperOnOutsideTap(aiHelperController)
        ) {
          val remoteHostId = remember { remoteHostId }.value
          val chat = remember { chat }.value
          val chatInfo = chat?.chatInfo
          val oneHandUI = remember { appPrefs.oneHandUI.state }
          val chatBottomBar = remember { appPrefs.chatBottomBar.state }
          val composeViewFocusRequester = remember { if (appPlatform.isDesktop) FocusRequester() else null }

          Box(Modifier.fillMaxSize()) {
            if (chat != null) {
              val selectionManager = LocalSelectionManager.current
              if (selectionManager != null) {
                LaunchedEffect(selectionManager) {
                  snapshotFlow { selectionManager.selectionState != SelectionState.Idle }
                    .collect { chatsCtx.chatState.selectionActive = it }
                }
              }
              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                CompositionLocalProvider(
                  LocalBringIntoViewSpec provides object : BringIntoViewSpec {
                    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
                  }
                ) {
                  ChatItemsList(
                    chatsCtx, remoteHostId, chat, unreadCount, composeState, composeViewHeight, searchValue,
                    useLinkPreviews, linkMode, scrollToItemId, selectedChatItems, showMemberInfo, showChatInfo = info, loadMessages, deleteMessage, deleteMessages, archiveReports,
                    receiveFile, cancelFile, joinGroup, acceptCall, acceptFeature, openDirectChat, forwardItem,
                    updateContactStats, updateMemberStats, syncContactConnection, syncMemberConnection, findModelChat, findModelMember,
                    setReaction, showItemDetails, markItemsRead, markChatRead, closeSearch, remember { { onComposed(it) } }, developerTools, showViaProxy, contentFilter,
                  )
                }
                if (chatInfo is ChatInfo.Group && composeState.value.message.text.isNotEmpty()) {
                  Column(
                    Modifier
                      .align(Alignment.BottomStart)
                      .padding(bottom = composeViewHeight.value)
                  ) {
                    GroupMentions(
                      chatsCtx = chatsCtx,
                      rhId = remoteHostId,
                      composeState = composeState,
                      composeViewFocusRequester = composeViewFocusRequester,
                      chatInfo = chatInfo,
                    )
                  }
                }
                if (chatInfo != null && chatInfo.menuCommands.isNotEmpty()) {
                  Column(Modifier.align(Alignment.BottomStart).padding(bottom = composeViewHeight.value)) {
                    CommandsMenuView(chatsCtx, chat, composeState, showCommandsMenu)
                  }
                }
                if (appPlatform.isDesktop) {
                  Box(Modifier.matchParentSize()) {
                    SelectionCopyButton()
                  }
                }
              }
            }
            if (chatsCtx.contentTag == MsgContentTag.Report) {
              Column(
                Modifier
                  .align(Alignment.BottomCenter)
                  .navigationBarsPadding()
                  .imePadding()
              ) {
                AnimatedVisibility(selectedChatItems.value != null) {
                  if (chatInfo != null) {
                    FlexSelectedItemsButtonsToolbar(
                      chatsCtx = chatsCtx,
                      selectedChatItems = selectedChatItems,
                      chatInfo = chatInfo,
                      deleteItems = { _: Boolean ->
                        val itemIds = selectedChatItems.value
                        val questionText = generalGetString(MR.strings.delete_messages_cannot_be_undone_warning)
                        if (itemIds != null) {
                          deleteMessagesAlertDialog(itemIds.sorted(), questionText = questionText, forAll = false, deleteMessages = { ids, _ ->
                            deleteMessages(remoteHostId, chatInfo, ids, false, moderate = false) {
                              selectedChatItems.value = null
                            }
                          })
                        }
                      },
                      archiveItems = { archiveItems(remoteHostId, chatInfo, selectedChatItems) },
                      moderateItems = {},
                      forwardItems = {}
                    )
                  }
                }
                if (oneHandUI.value) {
                  Box(Modifier.height(AppBarHeight * fontSizeSqrtMultiplier))
                }
              }
            } else {
              val density = LocalDensity.current
              val imeInsets = WindowInsets.ime
              Box(
                Modifier
                  .fillMaxWidth()
                  .align(Alignment.BottomCenter)
                  .onSizeChanged {
                    chatBackdropState.notifyImeInsetPx(imeInsets.getBottom(density))
                    val newHeight = with(density) { it.height.toDp() }
                    if (composeViewHeight.value != newHeight) {
                      composeViewHeight.value = newHeight
                    }
                  }
                  .imePadding()
                  .navigationBarsPadding()
                  .then(if (oneHandUI.value && chatBottomBar.value) Modifier.padding(bottom = AppBarHeight * fontSizeSqrtMultiplier) else Modifier)
              ) {
                composeView(composeViewFocusRequester)
              }
            }
          }
          val reportsCount = reportsCount(chatInfo?.id)
          val supportUnreadCount = supportUnreadCount(chatInfo?.id)
          if (oneHandUI.value && chatBottomBar.value) {
            if (
              chatInfo is ChatInfo.Group
              && chatsCtx.secondaryContextFilter == null
              && (reportsCount > 0 || supportUnreadCount > 0)
            ) {
              SupportChatsCountToolbar(chatInfo, reportsCount, supportUnreadCount, withStatusBar = true, showReports, showSupportChats)
            } else {
              StatusBarBackground()
            }
          } else {
            NavigationBarBackground(true, oneHandUI.value, noAlpha = true)
          }
          when (chatsCtx.secondaryContextFilter) {
            is SecondaryContextFilter.GroupChatScopeContext -> {
              when (chatsCtx.secondaryContextFilter.groupScopeInfo) {
                is GroupChatScopeInfo.MemberSupport -> {
                  if (oneHandUI.value) {
                    StatusBarBackground()
                  }
                  Column(if (oneHandUI.value && chatBottomBar.value) Modifier.align(Alignment.BottomStart).imePadding() else Modifier) {
                    Box {
                      if (selectedChatItems.value == null) {
                        if (chat != null) {
                          MemberSupportChatAppBar(chatsCtx, remoteHostId, chat, chatsCtx.secondaryContextFilter.groupScopeInfo.groupMember_, scrollToItemId, { ModalManager.end.closeModal() }, onSearchValueChanged)
                        }
                      } else {
                        SelectedItemsCounterToolbar(selectedChatItems, !oneHandUI.value)
                      }
                    }
                  }
                }
              }
            }
            is SecondaryContextFilter.MsgContentTagContext -> {
              when (chatsCtx.secondaryContextFilter.contentTag) {
                MsgContentTag.Report -> {
                  if (oneHandUI.value) {
                    StatusBarBackground()
                  }
                  Column(if (oneHandUI.value) Modifier.align(Alignment.BottomStart).imePadding() else Modifier) {
                    Box {
                      if (selectedChatItems.value == null) {
                        GroupReportsAppBar(chatsCtx, { ModalManager.end.closeModal() }, onSearchValueChanged)
                      } else {
                        SelectedItemsCounterToolbar(selectedChatItems, !oneHandUI.value)
                      }
                    }
                  }
                }
                else -> TODO()
              }
            }
            null -> {
              Column(if (oneHandUI.value && chatBottomBar.value) Modifier.align(Alignment.BottomStart).imePadding() else Modifier) {
                Box {
                  if (selectedChatItems.value == null) {
                    if (chatInfo != null) {
                      ChatInfoToolbar(chatsCtx, chatInfo, back, info, startCall, endCall, addMembers, openGroupLink, changeNtfsState, onSearchValueChanged, showSearch, contentFilter, availableContent, searchPlaceholder)
                    }
                  } else {
                    SelectedItemsCounterToolbar(selectedChatItems, !oneHandUI.value || !chatBottomBar.value)
                  }
                }
                if (
                  chatInfo is ChatInfo.Group
                  && (reportsCount > 0 || supportUnreadCount > 0)
                  && (!oneHandUI.value || !chatBottomBar.value)
                ) {
                  SupportChatsCountToolbar(chatInfo, reportsCount, supportUnreadCount, withStatusBar = false, showReports, showSupportChats)
                }
              }
            }
          }
          if (chatsCtx.secondaryContextFilter == null && chatInfo != null) {
            MessagePortalSwitcherOverlay(controller = portalController)
          }
          if (selectedChatItems.value == null && chatsCtx.contentTag != MsgContentTag.Report) {
            val isActiveAiTool = aiHelperController.stage == FlexAiHelperStage.ACTIVE_TOOL
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .statusBarsPadding()
                .padding(top = 60.dp)
                .then(
                  if (isActiveAiTool) {
                    Modifier
                      .imePadding()
                      .navigationBarsPadding()
                      .then(
                        if (oneHandUI.value && chatBottomBar.value) {
                          Modifier.padding(bottom = AppBarHeight * fontSizeSqrtMultiplier)
                        } else {
                          Modifier
                        }
                      )
                      .padding(bottom = 6.dp)
                  } else {
                    Modifier.padding(bottom = composeViewHeight.value)
                  }
                )
            ) {
              FlexAiHelperAnchorBar(
                controller = aiHelperController,
                draftText = composeState.value.message.text,
                onApplyText = { newText ->
                  val cb = aiHelperController.applyTextCallback
                  if (cb != null) {
                    cb(newText)
                  } else {
                    composeState.value = composeState.value.copy(
                      message = ComposeMessage(newText),
                      parsedMessage = parseToMarkdown(newText) ?: FormattedText.plain(newText)
                    )
                  }
                },
                onOpenAiHelper = {
                  portalController.resetForChat()
                }
              )
            }
          }

          if (chatsCtx.secondaryContextFilter == null && chatInfo != null) {
            MessagePortalFlightOverlay(controller = portalController)
            MessagePortalScreenOverlay(
              controller = portalController,
              chatInfo = chatInfo,
              onJumpToMessage = { itemId ->
                scrollToItemId.value = itemId
              }
            )
          }

          if (appPlatform.isAndroid) {
            ModalManager.end.showInView()
          }
          LiquidMenuOverlay(liquidMenuHostState)
        }
      }
    }
  }
}

@Composable
fun BoxScope.ChatInfoToolbar(
  chatsCtx: ChatModel.ChatsContext,
  chatInfo: ChatInfo,
  back: () -> Unit,
  info: () -> Unit,
  startCall: (CallMediaType) -> Unit,
  endCall: () -> Unit,
  addMembers: (GroupInfo) -> Unit,
  openGroupLink: (GroupInfo) -> Unit,
  changeNtfsState: (MsgFilter) -> Unit,
  onSearchValueChanged: (String) -> Unit,
  showSearch: MutableState<Boolean>,
  contentFilter: MutableState<ContentFilter?>,
  availableContent: State<List<ContentFilter>>,
  searchPlaceholder: String?
) {
  val scope = rememberCoroutineScope()
  val showMenu = rememberSaveable { mutableStateOf(false) }
  val showContentFilterMenu = rememberSaveable { mutableStateOf(false) }
  val showCallMenu = rememberSaveable { mutableStateOf(false) }

  val onBackClicked = {
    if (!showSearch.value) {
      back()
    } else {
      onSearchValueChanged("")
      showSearch.value = false
      contentFilter.value = null
    }
  }
  if (appPlatform.isAndroid && chatsCtx.secondaryContextFilter == null) {
    BackHandler(onBack = onBackClicked)
  }
  val barButtons = arrayListOf<@Composable RowScope.() -> Unit>()
  val menuItems = arrayListOf<@Composable () -> Unit>()
  val activeCall by remember { chatModel.activeCall }

  val showContentFilterButton = availableContent.value.isNotEmpty()
  val canStartCall = chatInfo is ChatInfo.Direct &&
    !chatInfo.isAirMail &&
    chatInfo.contact.mergedPreferences.calls.enabled.forUser &&
    chatInfo.contact.ready &&
    chatInfo.contact.active &&
    activeCall == null

  when (chatInfo) {
    is ChatInfo.Local -> {
      barButtons.add {
        IconButton(
          {
            showMenu.value = false
            showSearch.value = true
          }, enabled = chatInfo.noteFolder.ready
        ) {
          Icon(
            painterResource(MR.images.ic_search),
            stringResource(MR.strings.search_verb).capitalize(Locale.current),
            tint = if (chatInfo.noteFolder.ready) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
          )
        }
      }
    }
    is ChatInfo.Direct -> {
      if (activeCall?.contact?.id == chatInfo.id) {
        if (appPlatform.isDesktop) {
          barButtons.add {
            val call = remember { chatModel.activeCall }.value
            val connectedAt = call?.connectedAt
            if (connectedAt != null) {
              val time = remember { mutableStateOf(durationText(0)) }
              LaunchedEffect(Unit) {
                while (true) {
                  time.value = durationText((Clock.System.now() - connectedAt).inWholeSeconds.toInt())
                  delay(250)
                }
              }
              val sp50 = with(LocalDensity.current) { 50.sp.toDp() }
              Text(time.value, Modifier.widthIn(min = sp50))
            }
          }
        }
        barButtons.add {
          IconButton({
            showMenu.value = false
            endCall()
          }) {
            Icon(
              painterResource(MR.images.ic_call_end_filled),
              null,
              tint = MaterialTheme.colors.error
            )
          }
        }
      }
      if (canStartCall) {
        barButtons.add(0) {
          IconButton({ showCallMenu.value = true }) {
            Icon(painterResource(MR.images.ic_call_500), null, tint = MaterialTheme.colors.primary)
          }
        }
      }
      menuItems.add {
        ItemAction(stringResource(MR.strings.search_verb), painterResource(MR.images.ic_search), onClick = {
          showMenu.value = false
          showSearch.value = true
        })
      }
      if (chatInfo.isAirMail) {
        menuItems.add {
          ItemAction(
            text = "Sync AirMessage Mail",
            icon = painterResource(MR.images.ic_mail),
            onClick = {
              showMenu.value = false
              AirMailManager.pollNow()
            }
          )
        }
      } else if (chatInfo.contact.ready && chatInfo.contact.active && !chatInfo.contact.sendMsgToConnect) {
        val tempTimerIcon = rememberTempTimerPainter()
        menuItems.add {
          ItemAction(
            text = "Temporary Chat (60m)",
            icon = tempTimerIcon,
            onClick = {
              showMenu.value = false
              RichHaptics.perform(HapticPattern.CLICK)
              val rhId = chatModel.getChat(chatInfo.id)?.remoteHostId
              TemporaryChatManager.createTemporaryChat(chatModel, rhId, chatInfo.contact)
            }
          )
        }
      }
    }
    is ChatInfo.Group -> {
      if (chatInfo.groupInfo.canAddMembers) {
        if (!chatInfo.incognito && !chatInfo.groupInfo.useRelays) {
          menuItems.add {
            ItemAction(stringResource(MR.strings.icon_descr_add_members), painterResource(MR.images.ic_person_add_500), onClick = {
              showMenu.value = false
              addMembers(chatInfo.groupInfo)
            })
          }
        } else {
          menuItems.add {
            ItemAction(
              stringResource(if (chatInfo.groupInfo.useRelays) MR.strings.channel_link else MR.strings.group_link),
              painterResource(if (chatInfo.groupInfo.useRelays) MR.images.ic_link else MR.images.ic_add_link),
              onClick = {
                showMenu.value = false
                openGroupLink(chatInfo.groupInfo)
              }
            )
          }
        }
      }
      menuItems.add {
        ItemAction(stringResource(MR.strings.search_verb), painterResource(MR.images.ic_search), onClick = {
          showMenu.value = false
          showSearch.value = true
        })
      }
      if (TemporaryChatManager.isTemporaryChat(chatInfo)) {
        val tempTimerIcon = rememberTempTimerPainter()
        menuItems.add {
          ItemAction(
            text = "Reset 60m timer",
            icon = tempTimerIcon,
            onClick = {
              showMenu.value = false
              RichHaptics.perform(HapticPattern.CLICK)
              TemporaryChatManager.resetTimer(chatInfo)
            }
          )
        }
        menuItems.add {
          ItemAction(
            text = "Delete Temporary Chat now",
            icon = painterResource(MR.images.ic_delete),
            color = MaterialTheme.colors.error,
            onClick = {
              showMenu.value = false
              RichHaptics.perform(HapticPattern.CLICK)
              TemporaryChatManager.confirmAndDeleteNow(chatModel, chatInfo)
            }
          )
        }
      }
    }
    else -> {}
  }

  if (showContentFilterButton && (appPlatform.isDesktop || chatInfo is ChatInfo.Group ||
      (appPlatform.isAndroid && chatInfo is ChatInfo.Direct && !canStartCall && activeCall == null))) {
    val enabled = chatInfo !is ChatInfo.Local || chatInfo.noteFolder.ready
    barButtons.add {
      IconButton(
        { showContentFilterMenu.value = true },
        enabled = enabled
      ) {
        Icon(
          painterResource(MR.images.ic_photo_library),
          null,
          tint = MaterialTheme.colors.primary
        )
      }
    }
  }

  val enableNtfs = chatInfo.chatSettings?.enableNtfs
  if (((chatInfo is ChatInfo.Direct && (chatInfo.isAirMail || (chatInfo.contact.ready && chatInfo.contact.active))) || chatInfo is ChatInfo.Group) && enableNtfs != null) {
    val nextNtfMode = enableNtfs.nextMode(chatInfo.hasMentions)
    menuItems.add {
      ItemAction(
        stringResource(nextNtfMode.text(chatInfo.hasMentions)),
        painterResource(nextNtfMode.icon),
        onClick = {
          showMenu.value = false
          scope.launch {
            delay(200)
            changeNtfsState(nextNtfMode)
          }
        }
      )
    }
  }

  if (appPlatform.isAndroid && chatInfo !is ChatInfo.Group && showContentFilterButton &&
      !(chatInfo is ChatInfo.Direct && !canStartCall && activeCall == null)) {
    val dynamicFilterColor = androidx.compose.ui.graphics.lerp(
      MaterialTheme.colors.onSurface,
      MaterialTheme.colors.primary,
      0.15f
    ).copy(alpha = 0.85f)

    availableContent.value.forEach { filter ->
      menuItems.add {
        val isSelected = contentFilter.value == filter
        val itemColor = if (isSelected) MaterialTheme.colors.primary else dynamicFilterColor
        ItemAction(
          stringResource(filter.label),
          painterResource(if (isSelected) filter.iconFilled else filter.icon),
          color = itemColor,
          onClick = {
            showMenu.value = false
            if (contentFilter.value == filter) return@ItemAction
            contentFilter.value = filter
            showSearch.value = true
            if (chatInfo.isAirMail) {
              AirMailBridge.updateSearchFilter(chatInfo, filter.contentTag, "")
            } else {
              scope.launch {
                val c = chatModel.getChat(chatInfo.id)
                if (c != null) {
                  apiFindMessages(chatsCtx, c, filter.contentTag, "")
                }
              }
            }
          }
        )
      }
    }
    if (showSearch.value) {
      menuItems.add {
        ItemAction(
          stringResource(MR.strings.content_filter_all_messages),
          painterResource(MR.images.ic_forum),
          color = dynamicFilterColor,
          onClick = {
            showMenu.value = false
            contentFilter.value = null
            showSearch.value = false
            if (chatInfo.isAirMail) {
              AirMailBridge.updateSearchFilter(chatInfo, null, "")
            } else {
              scope.launch {
                val c = chatModel.getChat(chatInfo.id)
                if (c != null) {
                  apiFindMessages(chatsCtx, c, null, "")
                }
              }
            }
          }
        )
      }
    }
  }

  if (menuItems.isNotEmpty()) {
    barButtons.add {
      IconButton({ showMenu.value = true }) {
        Icon(MoreVertFilled, stringResource(MR.strings.icon_descr_more_button), tint = MaterialTheme.colors.primary)
      }
    }
  }
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val chatBottomBar = remember { appPrefs.chatBottomBar.state }
  val searchTrailingContent: @Composable (() -> Unit)? = if (showContentFilterButton) {{
    IconButton({ showContentFilterMenu.value = true }) {
      Icon(
        painterResource(if (contentFilter.value == null) MR.images.ic_photo_library else MR.images.ic_photo_library_filled),
        null,
        Modifier.padding(4.dp),
        tint = MaterialTheme.colors.primary
      )
    }
  }} else null

  val localSearchValue = remember { mutableStateOf("") }

  if (showSearch.value) {
    val searchTextColor = androidx.compose.ui.graphics.lerp(
      MaterialTheme.colors.onSurface,
      
