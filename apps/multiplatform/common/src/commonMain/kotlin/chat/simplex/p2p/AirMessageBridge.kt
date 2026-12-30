package chat.simplex.p2p

import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.views.chat.*
import chat.simplex.common.views.helpers.*
import chat.simplex.p2p.mail.AirMailBridge
import kotlinx.coroutines.*
import kotlinx.datetime.Instant
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

object AirMessageBridge {
  private const val AIR_CONTACT_ID_BASE = -100_000L
  private const val AIR_CONN_PREFIX = "airmsg:"
  private const val AIR_BANNER_ITEM_ID = -10_000L
  private const val MAX_PREVIEW_CACHE_ENTRIES = 300
  private const val STREAM_BUF_SIZE = 32 * 1024

  private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })

  private val contactIdLock = Any()
  private val airIdToContactId = ConcurrentHashMap<String, Long>()
  private val contactIdToAirId = ConcurrentHashMap<Long, String>()
  private val msgIdToItemId = ConcurrentHashMap<String, Long>()
  private val itemIdToMsgId = ConcurrentHashMap<Long, String>()
  private val imagePreviewCache = ConcurrentHashMap<String, String>()
  private val previewJobs = ConcurrentHashMap<String, Boolean>()

  @Volatile private var bridgeStarted = false
  @Volatile private var activeSearchQuery: String = ""
  @Volatile private var activeContentTag: MsgContentTag? = null
  private var typingJob: Job? = null

  private val appFilesCanonicalRoot: String by lazy {
    runCatching { File(getAppFilePath("")).canonicalPath }.getOrDefault("")
  }

  private fun isInsideAppDir(file: File): Boolean {
    val root = appFilesCanonicalRoot
    if (root.isEmpty()) return false
    return runCatching {
      val path = file.canonicalPath
      path == root || path.startsWith(root + File.separator)
    }.getOrDefault(false)
  }

  private sealed class BoundedReadResult {
    data class Ok(val bytes: ByteArray) : BoundedReadResult()
    object TooLarge : BoundedReadResult()
    object Failed : BoundedReadResult()
  }

  private fun readInputStreamBounded(input: InputStream?, maxBytes: Long): BoundedReadResult {
    if (input == null) return BoundedReadResult.Failed
    return try {
      val baos = ByteArrayOutputStream(minOf(maxBytes, 64L * 1024L).toInt())
      var total = 0L
      BufferedInputStream(input, STREAM_BUF_SIZE).use { inp ->
        val buf = ByteArray(STREAM_BUF_SIZE)
        while (true) {
          val r = inp.read(buf)
          if (r <= 0) break
          total += r
          if (total > maxBytes) return BoundedReadResult.TooLarge
          baos.write(buf, 0, r)
        }
      }
      val bytes = baos.toByteArray()
      if (bytes.isEmpty()) BoundedReadResult.Failed else BoundedReadResult.Ok(bytes)
    } catch (_: Throwable) {
      BoundedReadResult.Failed
    }
  }

  fun ensureBridgeStarted() {
    if (bridgeStarted) return
    synchronized(this) {
      if (bridgeStarted) return
      bridgeStarted = true
    }
    mainScope.launch {
      AirMessageManager.state.collect { st ->
        syncChatsToModel(st)
      }
    }
  }

  fun contactIdFor(airChatId: String): Long {
    airIdToContactId[airChatId]?.let { return it }
    synchronized(contactIdLock) {
      airIdToContactId[airChatId]?.let { return it }
      var candidate = AIR_CONTACT_ID_BASE - ((airChatId.hashCode().toLong() and 0x3FFFFFFFL) + 1L)
      while (true) {
        val owner = contactIdToAirId[candidate]
        if (owner == null || owner == airChatId) {
          contactIdToAirId[candidate] = airChatId
          airIdToContactId[airChatId] = candidate
          return candidate
        }
        candidate--
      }
    }
  }

  fun chatIdFor(airChatId: String): String = "@${contactIdFor(airChatId)}"

  fun airChatIdFrom(chatInfo: ChatInfo): String? {
    if (chatInfo !is ChatInfo.Direct) return null
    val fromConn = chatInfo.contact.activeConn?.agentConnId
      ?.takeIf { it.startsWith(AIR_CONN_PREFIX) }
      ?.removePrefix(AIR_CONN_PREFIX)
    return fromConn ?: contactIdToAirId[chatInfo.contact.contactId]
  }

  fun airChatFor(chatInfo: ChatInfo): AirMessageChat? {
    val airId = airChatIdFrom(chatInfo) ?: return null
    return AirMessageManager.state.value.chats.firstOrNull { it.id == airId }
  }

  fun itemIdFor(msgId: String): Long = msgIdToItemId.getOrPut(msgId) {
    val h = ((msgId.hashCode().toLong() and 0x7FFFFFFFL) shl 16) xor
      (msgId.reversed().hashCode().toLong() and 0xFFFFL)
    val id = if (h <= 10L) h + 1000L else h
    itemIdToMsgId[id] = msgId
    id
  }

  fun msgIdFor(itemId: Long): String? = itemIdToMsgId[itemId]

  fun openNativeChat(airChat: AirMessageChat) {
    ensureBridgeStarted()
    mainScope.launch {
      activeSearchQuery = ""
      activeContentTag = null
      syncChatsToModel(AirMessageManager.state.value)
      val nativeChatId = chatIdFor(airChat.id)
      AirMessageManager.setOpenChat(airChat.id)
      chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(airChat, null, ""))
      chatModel.chatId.value = nativeChatId
      ModalManager.start.closeModals()
    }
  }

  fun onChatOpened(chatInfo: ChatInfo) {
    if (chatInfo.isAirMail) {
      AirMailBridge.onChatOpened(chatInfo)
      return
    }
    val airChat = airChatFor(chatInfo) ?: return
    activeSearchQuery = ""
    activeContentTag = null
    AirMessageManager.setOpenChat(airChat.id)
    chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(airChat, null, ""))
  }

  fun onChatClosed() {
    AirMailBridge.onChatClosed()
    val openId = chatModel.chatId.value?.let { cid ->
      chatModel.getChat(cid)?.chatInfo?.let { airChatIdFrom(it) }
    }
    if (openId != null) {
      AirMessageManager.sendTyping(openId, false)
    }
    AirMessageManager.setOpenChat(null)
    activeSearchQuery = ""
    activeContentTag = null
  }

  fun updateSearchFilter(chatInfo: ChatInfo, contentTag: MsgContentTag?, query: String) {
    if (chatInfo.isAirMail) {
      AirMailBridge.updateSearchFilter(chatInfo, contentTag, query)
      return
    }
    val airChat = airChatFor(chatInfo) ?: return
    activeContentTag = contentTag
    activeSearchQuery = query
    mainScope.launch {
      chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(airChat, contentTag, query))
    }
  }

  fun notifyTyping(chatInfo: ChatInfo) {
    if (chatInfo.isAirMail) return
    val airId = airChatIdFrom(chatInfo) ?: return
    AirMessageManager.sendTyping(airId, true)
    typingJob?.cancel()
    typingJob = ioScope.launch {
      delay(3_000L)
      AirMessageManager.sendTyping(airId, false)
    }
  }

  fun deleteItems(chatInfo: ChatInfo, itemIds: List<Long>, forEveryone: Boolean) {
    if (chatInfo.isAirMail) {
      AirMailBridge.deleteItems(chatInfo, itemIds, forEveryone)
      return
    }
    val airId = airChatIdFrom(chatInfo) ?: return
    val msgIds = itemIds.mapNotNull { msgIdFor(it) }.toSet()
    if (msgIds.isNotEmpty()) {
      AirMessageManager.deleteMessages(airId, msgIds, forEveryone)
    }
  }

  fun setReaction(chatInfo: ChatInfo, chatItem: ChatItem, add: Boolean, reaction: MsgReaction) {
    if (chatInfo.isAirMail) {
      AirMailBridge.setReaction(chatInfo, chatItem, add, reaction)
      return
    }
    val airId = airChatIdFrom(chatInfo) ?: return
    val msgId = msgIdFor(chatItem.id) ?: return
    AirMessageManager.setReaction(airId, msgId, reaction.text, add)
  }

  fun setNotifications(chatInfo: ChatInfo, filter: MsgFilter) {
    if (chatInfo.isAirMail) {
      AirMailBridge.setNotifications(chatInfo, filter)
      return
    }
    val airId = airChatIdFrom(chatInfo) ?: return
    AirMessageManager.setMuted(airId, filter == MsgFilter.None)
  }

  suspend fun handleComposeSend(
    chatInfo: ChatInfo,
    cs: ComposeState,
    msgText: String,
    ttl: Int?
  ): ChatItem? {
    if (chatInfo.isAirMail) {
      return AirMailBridge.handleComposeSend(chatInfo, cs, msgText, ttl)
    }
    val airChat = airChatFor(chatInfo) ?: return null
    val airId = airChat.id
    val cleanText = msgText.trim()
    val ttlSec = ttl ?: 0
    val maxBytes = AirMessageManager.MAX_ATTACHMENT_BYTES
    val limitMb = maxBytes / (1024L * 1024L)

    val ctx = cs.contextItem
    if (ctx is ComposeContextItem.EditingItem) {
      val msgId = msgIdFor(ctx.chatItem.id) ?: return null
      if (cleanText.isEmpty()) return null
      AirMessageManager.editMessage(airId, msgId, cleanText)
      return ctx.chatItem
    }

    val replyToId = (ctx as? ComposeContextItem.QuotedItem)?.chatItem?.id?.let { msgIdFor(it) }

    val sentItem: AirMessageItem? = when (val preview = cs.preview) {
      is ComposePreview.MediaPreview -> {
        var lastSent: AirMessageItem? = null
        withContext(Dispatchers.IO) {
          preview.content.forEachIndexed { idx, item ->
            val cap = if (idx == preview.content.lastIndex) cleanText else ""
            val previewStr = preview.images.getOrNull(idx)
            when (item) {
              is UploadContent.SimpleImage -> {
                val resized = runCatching { resizeImageFileToDataSize(item.uri, 512_000L) }.getOrNull()
                val bytes = if (resized != null && resized.isNotEmpty() && resized.size <= maxBytes) {
                  resized
                } else {
                  when (val res = readInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxBytes)) {
                    is BoundedReadResult.Ok -> res.bytes
                    BoundedReadResult.TooLarge -> {
                      withContext(Dispatchers.Main) { showToast("Image exceeds $limitMb MB AirMessage P2P limit") }
                      null
                    }
                    BoundedReadResult.Failed -> null
                  }
                }
                if (bytes != null && bytes.isNotEmpty()) {
                  val name = getFileName(item.uri) ?: "photo_${System.currentTimeMillis()}.jpg"
                  val sent = AirMessageManager.sendBinaryAttachment(
                    chatId = airId,
                    kind = AirMessageManager.CHUNK_IMAGE,
                    fileName = name,
                    mimeType = "image/jpeg",
                    bytes = bytes,
                    caption = cap,
                    ttlSeconds = ttlSec
                  )
                  if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                    putImagePreview(sent.attachmentPath, previewStr)
                  }
                  if (sent != null) lastSent = sent
                }
              }

              is UploadContent.AnimatedImage -> {
                when (val res = readInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxBytes)) {
                  is BoundedReadResult.Ok -> {
                    val name = getFileName(item.uri) ?: "anim_${System.currentTimeMillis()}.gif"
                    val sent = AirMessageManager.sendBinaryAttachment(
                      chatId = airId,
                      kind = AirMessageManager.CHUNK_IMAGE,
                      fileName = name,
                      mimeType = "image/gif",
                      bytes = res.bytes,
                      caption = cap,
                      ttlSeconds = ttlSec
                    )
                    if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                      putImagePreview(sent.attachmentPath, previewStr)
                    }
                    if (sent != null) lastSent = sent
                  }
                  BoundedReadResult.TooLarge -> {
                    withContext(Dispatchers.Main) { showToast("GIF exceeds $limitMb MB AirMessage P2P limit") }
                  }
                  BoundedReadResult.Failed -> {}
                }
              }

              is UploadContent.Video -> {
                when (val res = readInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxBytes)) {
                  is BoundedReadResult.Ok -> {
                    val name = getFileName(item.uri) ?: "video_${System.currentTimeMillis()}.mp4"
                    val sent = AirMessageManager.sendBinaryAttachment(
                      chatId = airId,
                      kind = AirMessageManager.CHUNK_VIDEO,
                      fileName = name,
                      mimeType = "video/mp4",
                      bytes = res.bytes,
                      caption = cap,
                      durationMs = item.duration * 1000,
                      ttlSeconds = ttlSec
                    )
                    if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                      putImagePreview(sent.attachmentPath, previewStr)
                    }
                    if (sent != null) lastSent = sent
                  }
                  BoundedReadResult.TooLarge -> {
                    withContext(Dispatchers.Main) { showToast("Video exceeds $limitMb MB AirMessage P2P limit") }
                  }
                  BoundedReadResult.Failed -> {}
                }
              }
            }
          }
        }
        lastSent
      }

      is ComposePreview.VoicePreview -> {
        withContext(Dispatchers.IO) {
          runCatching { RecorderInterface.stopRecording?.invoke() }
          runCatching { AudioPlayer.stop(preview.voice) }
          val f = File(preview.voice)
          try {
            if (!f.exists() || f.length() <= 0L) {
              null
            } else if (f.length() > maxBytes) {
              withContext(Dispatchers.Main) { showToast("Voice message exceeds $limitMb MB AirMessage P2P limit") }
              null
            } else {
              val bytes = runCatching { f.readBytes() }.getOrNull()
              if (bytes != null && bytes.isNotEmpty()) {
                AirMessageManager.sendBinaryAttachment(
                  chatId = airId,
                  kind = AirMessageManager.CHUNK_VOICE,
                  fileName = f.name,
                  mimeType = "audio/mp4",
                  bytes = bytes,
                  caption = cleanText,
                  durationMs = preview.durationMs,
                  ttlSeconds = ttlSec
                )
              } else null
            }
          } finally {
            runCatching { f.delete() }
          }
        }
      }

      is ComposePreview.FilePreview -> {
        withContext(Dispatchers.IO) {
          when (val res = readInputStreamBounded(runCatching { preview.uri.inputStream() }.getOrNull(), maxBytes)) {
            is BoundedReadResult.Ok -> {
              AirMessageManager.sendBinaryAttachment(
                chatId = airId,
                kind = AirMessageManager.CHUNK_FILE,
                fileName = preview.fileName,
                mimeType = "application/octet-stream",
                bytes = res.bytes,
                caption = cleanText,
                ttlSeconds = ttlSec
              )
            }
            BoundedReadResult.TooLarge -> {
              withContext(Dispatchers.Main) { showToast("File exceeds $limitMb MB AirMessage P2P limit") }
              null
            }
            BoundedReadResult.Failed -> null
          }
        }
      }

      else -> {
        if (cleanText.isNotEmpty()) {
          AirMessageManager.sendMessage(airId, cleanText, replyToId = replyToId, ttlSeconds = ttlSec)
        } else null
      }
    }

    return sentItem?.let { toNativeChatItem(airChat, it) }
  }

  private fun syncChatsToModel(st: AirMessageState) {
    val rhId = chatModel.remoteHostId()
    val mappedAir = st.chats
      .distinctBy { it.id }
      .sortedByDescending { it.updatedAtMs }
      .map { toNativeChat(it, rhId) }

    val existingNonAir = chatModel.chatsContext.chats.value.filterNot { it.chatInfo.isAirP2p }
    chatModel.chatsContext.chats.replaceAll(mappedAir + existingNonAir)

    val openChatId = chatModel.chatId.value
    if (openChatId != null) {
      val openAir = st.chats.firstOrNull { chatIdFor(it.id) == openChatId }
      if (openAir != null) {
        chatModel.chatsContext.chatItems.replaceAll(
          toNativeChatItems(openAir, activeContentTag, activeSearchQuery)
        )
      }
    }
  }

  private fun toNativeChat(airChat: AirMessageChat, rhId: Long?): Chat {
    val contactId = contactIdFor(airChat.id)
    val now = Instant.fromEpochMilliseconds(airChat.updatedAtMs)
    val firstTs = airChat.messages.firstOrNull()?.timestampMs
      ?.let { Instant.fromEpochMilliseconds(it) } ?: now

    val securityCode = if (airChat.isVerified) {
      SecurityCode(securityCode = AirMessageManager.securityFingerprint(airChat), verifiedAt = now)
    } else null

    val connection = Connection(
      connId = -contactId,
      agentConnId = "$AIR_CONN_PREFIX${airChat.id}",
      peerChatVRange = VersionRange(1, 15),
      connStatus = if (airChat.isConnected) ConnStatus.Ready else ConnStatus.New,
      connLevel = 0,
      viaGroupLink = false,
      customUserProfileId = null,
      connectionCode = securityCode,
      pqSupport = true,
      pqEncryption = true,
      pqSndEnabled = true,
      pqRcvEnabled = true,
      connectionStats = null,
      authErrCounter = 0,
      quotaErrCounter = 0
    )

    val profile = LocalProfile(
      profileId = -contactId,
      displayName = airChat.displayName,
      fullName = airChat.peerFullName,
      shortDescr = if (airChat.isPeerTyping) "typing..." else airChat.statusLabel,
      description = "AirMessage P2P • ML-KEM-768 + X25519 + ChaCha20-Poly1305",
      image = airChat.peerAvatar,
      localAlias = "",
      contactLink = airChat.inviteUri,
      preferences = ChatPreferences.sampleData,
      peerType = ChatPeerType.Human
    )

    val contact = Contact(
      contactId = contactId,
      localDisplayName = airChat.displayName,
      profile = profile,
      activeConn = connection,
      viaGroup = null,
      contactUsed = true,
      contactStatus = ContactStatus.Active,
      chatSettings = ChatSettings(
        enableNtfs = if (airChat.isMuted) MsgFilter.None else MsgFilter.All,
        sendRcpts = true,
        favorite = false
      ),
      userPreferences = ChatPreferences.sampleData,
      mergedPreferences = ContactUserPreferences.sampleData,
      createdAt = firstTs,
      updatedAt = now,
      chatTs = now,
      preparedContact = null,
      contactRequestId = null,
      contactGroupMemberId = null,
      contactGrpInvSent = false,
      groupDirectInv = null,
      chatTags = emptyList(),
      chatItemTTL = airChat.disappearingSeconds.takeIf { it > 0 }?.toLong(),
      chatDeleted = false,
      uiThemes = null,
      chatLayout = null
    )

    val previewItems = airChat.messages.lastOrNull()?.let { listOf(toNativeChatItem(airChat, it)) } ?: emptyList()

    return Chat(
      remoteHostId = rhId,
      chatInfo = ChatInfo.Direct(contact),
      chatItems = previewItems,
      chatStats = Chat.ChatStats(unreadCount = airChat.unreadCount)
    )
  }

  private fun toNativeChatItems(
    airChat: AirMessageChat,
    contentTag: MsgContentTag?,
    query: String
  ): List<ChatItem> {
    val q = query.trim()
    val filtered = airChat.messages.filter { msg ->
      val tagOk = when (contentTag) {
        null -> true
        is MsgContentTag.Image -> !msg.isDeleted && msg.attachmentKind == AirMessageManager.CHUNK_IMAGE
        is MsgContentTag.Video -> !msg.isDeleted && msg.attachmentKind == AirMessageManager.CHUNK_VIDEO
        is MsgContentTag.Voice -> !msg.isDeleted && msg.attachmentKind == AirMessageManager.CHUNK_VOICE
        is MsgContentTag.File -> !msg.isDeleted && msg.attachmentKind == AirMessageManager.CHUNK_FILE
        is MsgContentTag.Link -> !msg.isDeleted && (msg.text.contains("http://", true) || msg.text.contains("https://", true))
        else -> true
      }
      val queryOk = q.isEmpty() || (
        !msg.isDeleted && (
          msg.text.contains(q, ignoreCase = true) ||
            msg.attachmentName?.contains(q, ignoreCase = true) == true
        )
      )
      tagOk && queryOk
    }

    val bannerTs = airChat.messages.firstOrNull()?.timestampMs
      ?.let { Instant.fromEpochMilliseconds((it - 1000L).coerceAtLeast(0L)) }
      ?: Instant.fromEpochMilliseconds(airChat.updatedAtMs)

    val bannerItem = ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta(
        itemId = AIR_BANNER_ITEM_ID,
        itemTs = bannerTs,
        itemText = "",
        itemStatus = CIStatus.RcvRead(),
        sentViaProxy = null,
        createdAt = bannerTs,
        updatedAt = bannerTs,
        itemForwarded = null,
        itemDeleted = null,
        itemEdited = false,
        itemTimed = null,
        itemLive = false,
        userMention = false,
        deletable = false,
        editable = false,
        showGroupAsSender = false,
        msgVerified = null
      ),
      content = CIContent.ChatBanner,
      reactions = emptyList(),
      file = null
    )

    val mapped = filtered.map { toNativeChatItem(airChat, it) }
    return if (contentTag == null && q.isEmpty()) listOf(bannerItem) + mapped else mapped
  }

  private fun toNativeChatItem(airChat: AirMessageChat, msg: AirMessageItem): ChatItem {
    val itemId = itemIdFor(msg.id)
    val ts = Instant.fromEpochMilliseconds(msg.timestampMs)
    val dir: CIDirection = if (msg.isOutgoing) CIDirection.DirectSnd() else CIDirection.DirectRcv()
    val status: CIStatus = if (msg.isOutgoing) {
      when (msg.status) {
        AirDeliveryStatus.SENDING -> CIStatus.SndNew()
        AirDeliveryStatus.DELIVERED -> CIStatus.SndSent(SndCIStatusProgress.Complete)
        AirDeliveryStatus.READ -> CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
        AirDeliveryStatus.FAILED -> CIStatus.CISSndError(SndError.Other("AirMessage delivery failed"))
      }
    } else {
      CIStatus.RcvRead()
    }

    val attPath = msg.attachmentPath
    val attFile = attPath?.let { File(it) }?.takeIf { it.exists() && it.isFile && isInsideAppDir(it) }
    val ciFile: CIFile? = if (!msg.isDeleted && msg.attachmentKind != 0.toByte() && attFile != null) {
      val storedInAppDir = runCatching { attFile.parentFile?.canonicalPath == appFilesCanonicalRoot }.getOrDefault(false)
      val sourcePath = if (storedInAppDir) attFile.name else attFile.absolutePath
      CIFile(
        fileId = itemId,
        fileName = msg.attachmentName ?: attFile.name,
        fileSize = runCatching { attFile.length() }.getOrDefault(0L),
        fileSource = CryptoFile.plain(sourcePath),
        fileStatus = if (msg.isOutgoing) CIFileStatus.SndComplete else CIFileStatus.RcvComplete,
        fileProtocol = FileProtocol.LOCAL
      )
    } else null

    val msgContent: MsgContent = when (msg.attachmentKind) {
      AirMessageManager.CHUNK_IMAGE -> {
        val preview = attPath?.let { getOrLoadImagePreview(it) }.orEmpty()
        MsgContent.MCImage(msg.text, preview)
      }
      AirMessageManager.CHUNK_VIDEO -> {
        val preview = attPath?.let { imagePreviewCache[it] }.orEmpty()
        MsgContent.MCVideo(msg.text, preview, (msg.attachmentDurationMs / 1000).coerceAtLeast(0))
      }
      AirMessageManager.CHUNK_VOICE -> {
        MsgContent.MCVoice(msg.text, (msg.attachmentDurationMs / 1000).coerceAtLeast(1))
      }
      AirMessageManager.CHUNK_FILE -> {
        MsgContent.MCFile(msg.text)
      }
      else -> MsgContent.MCText(msg.text)
    }

    val content: CIContent = if (msg.isDeleted) {
      if (msg.isOutgoing) CIContent.SndDeleted(CIDeleteMode.cidmBroadcast)
      else CIContent.RcvDeleted(CIDeleteMode.cidmBroadcast)
    } else {
      if (msg.isOutgoing) CIContent.SndMsgContent(msgContent)
      else CIContent.RcvMsgContent(msgContent)
    }

    val quote: CIQuote? = if (!msg.isDeleted && !msg.replyToText.isNullOrEmpty()) {
      val target = airChat.messages.firstOrNull { it.id == msg.replyToId }
      CIQuote(
        chatDir = if (target?.isOutgoing == true) CIDirection.DirectSnd() else CIDirection.DirectRcv(),
        itemId = msg.replyToId?.let { itemIdFor(it) },
        sentAt = target?.let { Instant.fromEpochMilliseconds(it.timestampMs) } ?: ts,
        content = MsgContent.MCText(msg.replyToText),
        formattedText = parseToMarkdown(msg.replyToText)
      )
    } else null

    val allEmojis = LinkedHashSet<String>().apply {
      addAll(msg.myReactions)
      addAll(msg.peerReactions)
    }
    val reactions = allEmojis.mapNotNull { emoji ->
      val mr = emojiToMsgReaction(emoji) ?: return@mapNotNull null
      val mine = emoji in msg.myReactions
      val total = (if (mine) 1 else 0) + (if (emoji in msg.peerReactions) 1 else 0)
      CIReactionCount(reaction = mr, userReacted = mine, totalReacted = total)
    }

    val timed = if (msg.ttlSeconds > 0 && !msg.isDeleted) {
      CITimed(
        ttl = msg.ttlSeconds,
        deleteAt = Instant.fromEpochMilliseconds(msg.timestampMs + msg.ttlSeconds * 1000L)
      )
    } else null

    val formatted = if (!msg.isDeleted && msg.text.isNotEmpty()) parseToMarkdown(msg.text) else null

    return ChatItem(
      chatDir = dir,
      meta = CIMeta(
        itemId = itemId,
        itemTs = ts,
        itemText = msg.text,
        itemStatus = status,
        sentViaProxy = null,
        createdAt = ts,
        updatedAt = msg.editedAtMs?.let { Instant.fromEpochMilliseconds(it) } ?: ts,
        itemForwarded = null,
        itemDeleted = if (msg.isDeleted) CIDeleted.Deleted(ts) else null,
        itemEdited = msg.editedAtMs != null,
        itemTimed = timed,
        itemLive = false,
        userMention = false,
        deletable = !msg.isDeleted,
        editable = msg.isOutgoing && !msg.isDeleted && msg.attachmentKind == 0.toByte(),
        showGroupAsSender = false,
        msgVerified = null
      ),
      content = content,
      formattedText = formatted,
      quotedItem = quote,
      reactions = reactions,
      file = ciFile
    )
  }

  private fun putImagePreview(path: String, preview: String) {
    if (imagePreviewCache.size >= MAX_PREVIEW_CACHE_ENTRIES) {
      val firstKey = imagePreviewCache.keys.firstOrNull()
      if (firstKey != null) imagePreviewCache.remove(firstKey)
    }
    imagePreviewCache[path] = preview
  }

  private fun getOrLoadImagePreview(path: String): String {
    imagePreviewCache[path]?.let { return it }
    if (previewJobs.putIfAbsent(path, true) == null) {
      ioScope.launch {
        val f = File(path)
        if (f.exists() && f.isFile && isInsideAppDir(f)) {
          val preview = runCatching {
            resizeImageFileToStrSize(f.toURI(), maxDataSize = 14000)
          }.getOrNull()
          if (!preview.isNullOrEmpty()) {
            putImagePreview(path, preview)
            withContext(Dispatchers.Main) {
              syncChatsToModel(AirMessageManager.state.value)
            }
          }
        }
        previewJobs.remove(path)
      }
    }
    return ""
  }

  private fun emojiToMsgReaction(emoji: String): MsgReaction? {
    val norm = if (emoji == "❤️" || emoji == "❤") "❤" else emoji
    val entry = MREmojiChar.entries.firstOrNull { it.value == norm } ?: return null
    return MsgReaction.Emoji(entry)
  }
}
