package chat.simplex.p2p

import chat.simplex.common.model.*
import chat.simplex.common.views.chat.*
import chat.simplex.p2p.mail.AirMailBridge

object AirMessageBridge {
  fun ensureBridgeStarted() {
    AirMailBridge.ensureBridgeStarted()
  }

  fun onChatOpened(chatInfo: ChatInfo) {
    if (chatInfo.isAirMail) {
      AirMailBridge.onChatOpened(chatInfo)
    }
  }

  fun onChatClosed() {
    AirMailBridge.onChatClosed()
  }

  fun updateSearchFilter(chatInfo: ChatInfo, contentTag: MsgContentTag?, query: String) {
    if (chatInfo.isAirMail) {
      AirMailBridge.updateSearchFilter(chatInfo, contentTag, query)
    }
  }

  fun notifyTyping(chatInfo: ChatInfo) {
    // AirMessage Mail is asynchronous (store-and-forward)
  }

  fun deleteItems(chatInfo: ChatInfo, itemIds: List<Long>, forEveryone: Boolean) {
    if (chatInfo.isAirMail) {
      AirMailBridge.deleteItems(chatInfo, itemIds, forEveryone)
    }
  }

  fun setReaction(chatInfo: ChatInfo, chatItem: ChatItem, add: Boolean, reaction: MsgReaction) {
    if (chatInfo.isAirMail) {
      AirMailBridge.setReaction(chatInfo, chatItem, add, reaction)
    }
  }

  fun setNotifications(chatInfo: ChatInfo, filter: MsgFilter) {
    if (chatInfo.isAirMail) {
      AirMailBridge.setNotifications(chatInfo, filter)
    }
  }

  suspend fun handleComposeSend(
    chatInfo: ChatInfo,
    cs: ComposeState,
    msgText: String,
    ttl: Int?
  ): ChatItem? = if (chatInfo.isAirMail) {
    AirMailBridge.handleComposeSend(chatInfo, cs, msgText, ttl)
  } else {
    null
  }
}
