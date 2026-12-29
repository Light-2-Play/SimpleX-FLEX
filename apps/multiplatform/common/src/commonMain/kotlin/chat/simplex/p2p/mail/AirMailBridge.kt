package chat.simplex.p2p.mail

import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.views.chat.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.*
import kotlinx.datetime.Instant
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object AirMailBridge {
  private const val AIRMAIL_CONTACT_ID_BASE = -1_200_000_000L
  const val AIRMAIL_CONN_PREFIX = "airmail:"
  private const val AIRMAIL_BANNER_ITEM_ID = -10_001L
  private const val MAX_PREVIEW_CACHE_ENTRIES = 300
  private const val STREAM_BUF_SIZE = 64 * 1024

  private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })

  private val contactIdLock = Any()
  private val sessionIdToContactId = ConcurrentHashMap<String, Long>()
  private val contactIdToSessionId = ConcurrentHashMap<Long, String>()
  private val msgIdToItemId = ConcurrentHashMap<String, Long>()
  private val itemIdToMsgId = ConcurrentHashMap<Long, String>()
  private val imagePreviewCache = ConcurrentHashMap<String, String>()
  private val previewJobs = ConcurrentHashMap<String, Boolean>()

  @Volatile private var bridgeStarted = false
  @Volatile private var activeSearchQuery: String = ""
  @Volatile private var activeContentTag: MsgContentTag? = null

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

  private fun bridgeTempDir(): File =
    File(getAppFilePath("flex_settings_dir/airmail/bridge_tmp")).apply { mkdirs() }

  private sealed class StreamCopyResult {
    data class Ok(val file: File) : StreamCopyResult()
    object TooLarge : StreamCopyResult()
    object Failed : StreamCopyResult()
  }

  private fun copyInputStreamBounded(input: InputStream?, maxBytes: Long): StreamCopyResult {
    if (input == null) return StreamCopyResult.Failed
    val tmp = File(bridgeTempDir(), "tx_${UUID.randomUUID()}.tmp")
    var total = 0L
    var ok = false
    return try {
      BufferedInputStream(input, STREAM_BUF_SIZE).use { inp ->
        BufferedOutputStream(tmp.outputStream(), STREAM_BUF_SIZE).use { out ->
          val buf = ByteArray(STREAM_BUF_SIZE)
          while (true) {
            val r = inp.read(buf)
            if (r <= 0) break
            total += r
            if (total > maxBytes) {
              return StreamCopyResult.TooLarge
            }
            out.write(buf, 0, r)
          }
          out.flush()
        }
      }
      if (total <= 0L) {
        StreamCopyResult.Failed
      } else {
        ok = true
        StreamCopyResult.Ok(tmp)
      }
    } catch (_: Throwable) {
      StreamCopyResult.Failed
    } finally {
      if (!ok) runCatching { tmp.delete() }
    }
  }

  fun ensureBridgeStarted() {
    AirMailManager.ensureLoaded()
    if (bridgeStarted) return
    synchronized(this) {
      if (bridgeStarted) return
      bridgeStarted = true
    }
    mainScope.launch {
      AirMailManager.snapshotFlow.collect { snap ->
        syncChatsToModel(snap)
      }
    }
  }

  fun contactIdFor(sessionId: String): Long {
    sessionIdToContactId[sessionId]?.let { return it }
    synchronized(contactIdLock) {
      sessionIdToContactId[sessionId]?.let { return it }
      var candidate = AIRMAIL_CONTACT_ID_BASE - ((sessionId.hashCode().toLong() and 0x1FFFFFFFL) + 1L)
      while (true) {
        val owner = contactIdToSessionId[candidate]
        if (owner == null || owner == sessionId) {
          contactIdToSessionId[candidate] = sessionId
          sessionIdToContactId[sessionId] = candidate
          return candidate
        }
        candidate--
      }
    }
  }

  fun chatIdFor(sessionId: String): String = "@${contactIdFor(sessionId)}"

  fun sessionIdFrom(chatInfo: ChatInfo): String? {
    if (chatInfo !is ChatInfo.Direct) return null
    val fromConn = chatInfo.contact.activeConn?.agentConnId
      ?.takeIf { it.startsWith(AIRMAIL_CONN_PREFIX) }
      ?.removePrefix(AIRMAIL_CONN_PREFIX)
    return fromConn ?: contactIdToSessionId[chatInfo.contact.contactId]
  }

  fun airMailChatFor(chatInfo: ChatInfo): AirMailChatSummary? {
    val sid = sessionIdFrom(chatInfo) ?: return null
    return AirMailManager.snapshotFlow.value.chats.firstOrNull { it.sessionId == sid }
  }

  fun itemIdFor(msgId: String): Long = msgIdToItemId.getOrPut(msgId) {
    val h = ((msgId.hashCode().toLong() and 0x7FFFFFFFL) shl 16) xor
      (msgId.reversed().hashCode().toLong() and 0xFFFFL)
    val id = if (h <= 10L) h + 2000L else h
    itemIdToMsgId[id] = msgId
    id
  }

  fun msgIdFor(itemId: Long): String? = itemIdToMsgId[itemId]

  fun openNativeChat(sessionId: String) {
    ensureBridgeStarted()
    mainScope.launch {
      activeSearchQuery = ""
      activeContentTag = null
      val snap = AirMailManager.snapshotFlow.value
      syncChatsToModel(snap)
      val chat = snap.chats.firstOrNull { it.sessionId == sessionId } ?: return@launch
      val msgs = snap.messagesBySession[sessionId].orEmpty()
      val nativeChatId = chatIdFor(sessionId)
      AirMailManager.setOpenSession(sessionId)
      chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(chat, msgs, null, ""))
      chatModel.chatId.value = nativeChatId
      ModalManager.start.closeModals()
    }
  }

  fun onChatOpened(chatInfo: ChatInfo) {
    val sid = sessionIdFrom(chatInfo) ?: return
    val snap = AirMailManager.snapshotFlow.value
    val chat = snap.chats.firstOrNull { it.sessionId == sid } ?: return
    val msgs = snap.messagesBySession[sid].orEmpty()
    activeSearchQuery = ""
    activeContentTag = null
    AirMailManager.setOpenSession(sid)
    chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(chat, msgs, null, ""))
  }

  fun onChatClosed() {
    AirMailManager.setOpenSession(null)
    activeSearchQuery = ""
    activeContentTag = null
  }

  fun updateSearchFilter(chatInfo: ChatInfo, contentTag: MsgContentTag?, query: String) {
    val sid = sessionIdFrom(chatInfo) ?: return
    val snap = AirMailManager.snapshotFlow.value
    val chat = snap.chats.firstOrNull { it.sessionId == sid } ?: return
    val msgs = snap.messagesBySession[sid].orEmpty()
    activeContentTag = contentTag
    activeSearchQuery = query
    mainScope.launch {
      chatModel.chatsContext.chatItems.replaceAll(toNativeChatItems(chat, msgs, contentTag, query))
    }
  }

  fun deleteItems(chatInfo: ChatInfo, itemIds: List<Long>, forEveryone: Boolean) {
    val sid = sessionIdFrom(chatInfo) ?: return
    val msgIds = itemIds.mapNotNull { msgIdFor(it) }.toSet()
    if (msgIds.isNotEmpty()) {
      AirMailManager.deleteMessages(sid, msgIds, forEveryone)
    }
  }

  fun setReaction(chatInfo: ChatInfo, chatItem: ChatItem, add: Boolean, reaction: MsgReaction) {
    val sid = sessionIdFrom(chatInfo) ?: return
    val msgId = msgIdFor(chatItem.id) ?: return
    AirMailManager.setReaction(sid, msgId, reaction.text, add)
  }

  fun setNotifications(chatInfo: ChatInfo, filter: MsgFilter) {
    val sid = sessionIdFrom(chatInfo) ?: return
    AirMailManager.setMuted(sid, filter == MsgFilter.None)
  }

  suspend fun handleComposeSend(
    chatInfo: ChatInfo,
    cs: ComposeState,
    msgText: String,
    ttl: Int?
  ): ChatItem? {
    val sid = sessionIdFrom(chatInfo) ?: return null
    val snap = AirMailManager.snapshotFlow.value
    val chat = snap.chats.firstOrNull { it.sessionId == sid } ?: return null
    val cleanText = msgText.trim()

    val ctx = cs.contextItem
    if (ctx is ComposeContextItem.EditingItem) {
      val msgId = msgIdFor(ctx.chatItem.id) ?: return null
      if (cleanText.isEmpty()) return null
      AirMailManager.editMessage(sid, msgId, cleanText)
      return ctx.chatItem
    }

    val replyToId = (ctx as? ComposeContextItem.QuotedItem)?.chatItem?.id?.let { msgIdFor(it) }
    val cloudActive = chat.fileTransportServer.isCloudStorageActive()
    val maxFileBytes = if (cloudActive) {
      AirMailFileTransportServer.MAX_CLOUD_FILE_BYTES
    } else {
      AirMailFileCrypto.MAX_SINGLE_MAIL_FILE_BYTES
    }
    val maxFileMb = maxFileBytes / (1024L * 1024L)
    val limitLabel = if (cloudActive) "${maxFileMb} MB Cloud Storage" else "${maxFileMb} MB AirMessage Mail"

    val sentItem: AirMailMessage? = when (val preview = cs.preview) {
      is ComposePreview.MediaPreview -> {
        var lastSent: AirMailMessage? = null
        withContext(Dispatchers.IO) {
          preview.content.forEachIndexed { idx, item ->
            val cap = if (idx == preview.content.lastIndex) cleanText else ""
            val previewStr = preview.images.getOrNull(idx)
            when (item) {
              is UploadContent.SimpleImage -> {
                val resized = runCatching { resizeImageFileToDataSize(item.uri, 1_500_000L) }.getOrNull()
                val name = getFileName(item.uri) ?: "photo_${System.currentTimeMillis()}.jpg"
                val sent = if (resized != null && resized.isNotEmpty()) {
                  AirMailManager.sendBinaryAttachment(
                    sessionId = sid,
                    kind = AirMailManager.KIND_IMAGE,
                    fileName = name,
                    mimeType = "image/jpeg",
                    bytes = resized,
                    caption = cap,
                    previewBase64 = previewStr,
                    replyToId = if (idx == 0) replyToId else null,
                    ttlSeconds = ttl
                  )
                } else {
                  when (val cp = copyInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxFileBytes)) {
                    is StreamCopyResult.Ok -> try {
                      AirMailManager.sendFileFromPath(
                        sessionId = sid,
                        kind = AirMailManager.KIND_IMAGE,
                        sourceFile = cp.file,
                        fileName = name,
                        mimeType = "image/jpeg",
                        caption = cap,
                        previewBase64 = previewStr,
                        replyToId = if (idx == 0) replyToId else null,
                        ttlSeconds = ttl
                      )
                    } finally {
                      runCatching { cp.file.delete() }
                    }
                    StreamCopyResult.TooLarge -> {
                      withContext(Dispatchers.Main) { showToast("Image exceeds $limitLabel limit") }
                      null
                    }
                    StreamCopyResult.Failed -> null
                  }
                }
                if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                  putImagePreview(sent.attachmentPath, previewStr)
                }
                if (sent != null) lastSent = sent
              }

              is UploadContent.AnimatedImage -> {
                when (val cp = copyInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxFileBytes)) {
                  is StreamCopyResult.Ok -> try {
                    val name = getFileName(item.uri) ?: "anim_${System.currentTimeMillis()}.gif"
                    val sent = AirMailManager.sendFileFromPath(
                      sessionId = sid,
                      kind = AirMailManager.KIND_IMAGE,
                      sourceFile = cp.file,
                      fileName = name,
                      mimeType = "image/gif",
                      caption = cap,
                      previewBase64 = previewStr,
                      replyToId = if (idx == 0) replyToId else null,
                      ttlSeconds = ttl
                    )
                    if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                      putImagePreview(sent.attachmentPath, previewStr)
                    }
                    if (sent != null) lastSent = sent
                  } finally {
                    runCatching { cp.file.delete() }
                  }
                  StreamCopyResult.TooLarge -> {
                    withContext(Dispatchers.Main) { showToast("GIF exceeds $limitLabel limit") }
                  }
                  StreamCopyResult.Failed -> {}
                }
              }

              is UploadContent.Video -> {
                when (val cp = copyInputStreamBounded(runCatching { item.uri.inputStream() }.getOrNull(), maxFileBytes)) {
                  is StreamCopyResult.Ok -> try {
                    val name = getFileName(item.uri) ?: "video_${System.currentTimeMillis()}.mp4"
                    val sent = AirMailManager.sendFileFromPath(
                      sessionId = sid,
                      kind = AirMailManager.KIND_VIDEO,
                      sourceFile = cp.file,
                      fileName = name,
                      mimeType = "video/mp4",
                      caption = cap,
                      durationMs = item.duration * 1000,
                      previewBase64 = previewStr,
                      replyToId = if (idx == 0) replyToId else null,
                      ttlSeconds = ttl
                    )
                    if (sent?.attachmentPath != null && !previewStr.isNullOrEmpty()) {
                      putImagePreview(sent.attachmentPath, previewStr)
                    }
                    if (sent != null) lastSent = sent
                  } finally {
                    runCatching { cp.file.delete() }
                  }
                  StreamCopyResult.TooLarge -> {
                    withContext(Dispatchers.Main) { showToast("Video exceeds $limitLabel limit") }
                  }
                  StreamCopyResult.Failed -> {}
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
            if (f.exists() && f.length() in 1L..maxFileBytes) {
              AirMailManager.sendFileFromPath(
                sessionId = sid,
                kind = AirMailManager.KIND_VOICE,
                sourceFile = f,
                fileName = f.name,
                mimeType = "audio/mp4",
                caption = cleanText,
                durationMs = preview.durationMs,
                replyToId = replyToId,
                ttlSeconds = ttl
              )
            } else null
          } finally {
            runCatching { f.delete() }
          }
        }
      }

      is ComposePreview.FilePreview -> {
        withContext(Dispatchers.IO) {
          when (val cp = copyInputStreamBounded(runCatching { preview.uri.inputStream() }.getOrNull(), maxFileBytes)) {
            is StreamCopyResult.Ok -> try {
              AirMailManager.sendFileFromPath(
                sessionId = sid,
                kind = AirMailManager.KIND_FILE,
                sourceFile = cp.file,
                fileName = preview.fileName,
                mimeType = "application/octet-stream",
                caption = cleanText,
                replyToId = replyToId,
                ttlSeconds = ttl
              )
            } finally {
              runCatching { cp.file.delete() }
            }
            StreamCopyResult.TooLarge -> {
              withContext(Dispatchers.Main) { showToast("File exceeds $limitLabel limit") }
              null
            }
            StreamCopyResult.Failed -> null
          }
        }
      }

      else -> {
        if (cleanText.isNotEmpty()) {
          AirMailManager.sendTextMessage(sid, cleanText, replyToId = replyToId, ttlSeconds = ttl)
        } else null
      }
    }

    val updatedMsgs = AirMailManager.snapshotFlow.value.messagesBySession[sid].orEmpty()
    return sentItem?.let { toNativeChatItem(chat, updatedMsgs, it) }
  }

  private fun syncChatsToModel(snap: AirMailSnapshot) {
    val rhId = chatModel.remoteHostId()
    val mappedMail = snap.chats
      .distinctBy { it.sessionId }
      .sortedByDescending { it.lastTimestampMs }
      .map { chat ->
        val msgs = snap.messagesBySession[chat.sessionId].orEmpty()
        toNativeChat(chat, msgs, rhId)
      }

    val existingNonAirMail = chatModel.chatsContext.chats.value.filterNot { it.chatInfo.isAirMail }
    chatModel.chatsContext.chats.replaceAll(mappedMail + existingNonAirMail)

    val openChatId = chatModel.chatId.value
    if (openChatId != null) {
      val openMail = snap.chats.firstOrNull { chatIdFor(it.sessionId) == openChatId }
      if (openMail != null) {
        val msgs = snap.messagesBySession[openMail.sessionId].orEmpty()
        chatModel.chatsContext.chatItems.replaceAll(
          toNativeChatItems(openMail, msgs, activeContentTag, activeSearchQuery)
        )
      }
    }
  }

  private fun toNativeChat(
    mailChat: AirMailChatSummary,
    messages: List<AirMailMessage>,
    rhId: Long?
  ): Chat {
    val contactId = contactIdFor(mailChat.sessionId)
    val nowMs = mailChat.lastTimestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
    val now = Instant.fromEpochMilliseconds(nowMs)
    val firstTs = messages.firstOrNull()?.sentAtMs?.let { Instant.fromEpochMilliseconds(it) } ?: now

    val securityCode = if (mailChat.isVerified) {
      SecurityCode(
        securityCode = AirMailManager.safetyFingerprintFor(mailChat.sessionId).orEmpty(),
        verifiedAt = now
      )
    } else null

    val connection = Connection(
      connId = -contactId,
      agentConnId = "$AIRMAIL_CONN_PREFIX${mailChat.sessionId}",
      peerChatVRange = VersionRange(1, 15),
      connStatus = ConnStatus.Ready,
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
      displayName = mailChat.peerDisplayName,
      fullName = mailChat.peerFullName,
      shortDescr = "Mail • ${mailChat.peerPq1Algo} + ${mailChat.peerPq2Algo}",
      description = "AirMessage Mail (${mailChat.peerEmail}) • Double Ratchet + 2-Tier PQE",
      image = mailChat.peerAvatar,
      localAlias = mailChat.localAlias,
      contactLink = null,
      preferences = ChatPreferences.sampleData,
      peerType = ChatPeerType.Human
    )

    val contact = Contact(
      contactId = contactId,
      localDisplayName = mailChat.effectiveName,
      profile = profile,
      activeConn = connection,
      viaGroup = null,
      contactUsed = true,
      contactStatus = ContactStatus.Active,
      chatSettings = ChatSettings(
        enableNtfs = if (mailChat.isMuted) MsgFilter.None else MsgFilter.All,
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
      chatItemTTL = mailChat.disappearingSeconds.takeIf { it > 0 }?.toLong(),
      chatDeleted = false,
      uiThemes = null,
      chatLayout = null
    )

    val previewItems = messages.lastOrNull()?.let { listOf(toNativeChatItem(mailChat, messages, it)) } ?: emptyList()

    return Chat(
      remoteHostId = rhId,
      chatInfo = ChatInfo.Direct(contact),
      chatItems = previewItems,
      chatStats = Chat.ChatStats(unreadCount = mailChat.unreadCount)
    )
  }

  private fun toNativeChatItems(
    mailChat: AirMailChatSummary,
    messages: List<AirMailMessage>,
    contentTag: MsgContentTag?,
    query: String
  ): List<ChatItem> {
    val q = query.trim()
    val filtered = messages.filter { msg ->
      val tagOk = when (contentTag) {
        null -> true
        is MsgContentTag.Image -> !msg.isDeleted && msg.attachmentKind == AirMailManager.KIND_IMAGE
        is MsgContentTag.Video -> !msg.isDeleted && msg.attachmentKind == AirMailManager.KIND_VIDEO
        is MsgContentTag.Voice -> !msg.isDeleted && msg.attachmentKind == AirMailManager.KIND_VOICE
        is MsgContentTag.File -> !msg.isDeleted && msg.attachmentKind == AirMailManager.KIND_FILE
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

    val bannerTs = messages.firstOrNull()?.sentAtMs
      ?.let { Instant.fromEpochMilliseconds((it - 1000L).coerceAtLeast(0L)) }
      ?: Instant.fromEpochMilliseconds(mailChat.lastTimestampMs.takeIf { it > 0L } ?: System.currentTimeMillis())

    val bannerItem = ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta(
        itemId = AIRMAIL_BANNER_ITEM_ID,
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

    val mapped = filtered.map { toNativeChatItem(mailChat, messages, it) }
    return if (contentTag == null && q.isEmpty()) listOf(bannerItem) + mapped else mapped
  }

  private fun toNativeChatItem(
    mailChat: AirMailChatSummary,
    allMessages: List<AirMailMessage>,
    msg: AirMailMessage
  ): ChatItem {
    val itemId = itemIdFor(msg.id)
    val ts = Instant.fromEpochMilliseconds(msg.sentAtMs)
    val dir: CIDirection = if (msg.outgoing) CIDirection.DirectSnd() else CIDirection.DirectRcv()
    val status: CIStatus = if (msg.outgoing) {
      when (msg.status) {
        AirMailDeliveryStatus.SENDING -> CIStatus.SndNew()
        AirMailDeliveryStatus.SENT -> CIStatus.SndSent(SndCIStatusProgress.Complete)
        AirMailDeliveryStatus.DELIVERED -> CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Partial)
        AirMailDeliveryStatus.READ -> CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
        AirMailDeliveryStatus.FAILED -> CIStatus.CISSndError(SndError.Other("AirMessage Mail delivery failed"))
      }
    } else {
      CIStatus.RcvRead()
    }

    val attPath = msg.attachmentPath
    val attFile = attPath?.let { File(it) }?.takeIf { it.exists() && it.isFile && isInsideAppDir(it) }
    val ciFile: CIFile? = if (!msg.isDeleted && msg.attachmentKind != AirMailManager.KIND_NONE && attFile != null) {
      val storedInAppDir = runCatching {
        attFile.parentFile?.canonicalPath == appFilesCanonicalRoot
      }.getOrDefault(false)
      val sourcePath = if (storedInAppDir) attFile.name else attFile.absolutePath
      CIFile(
        fileId = itemId,
        fileName = msg.attachmentName ?: attFile.name,
        fileSize = runCatching { attFile.length() }.getOrDefault(0L),
        fileSource = CryptoFile.plain(sourcePath),
        fileStatus = if (msg.outgoing) CIFileStatus.SndComplete else CIFileStatus.RcvComplete,
        fileProtocol = FileProtocol.LOCAL
      )
    } else null

    val msgContent: MsgContent = when (msg.attachmentKind) {
      AirMailManager.KIND_IMAGE -> {
        val preview = msg.attachmentPreview?.takeIf { it.isNotBlank() }
          ?: attPath?.let { getOrLoadImagePreview(it) }.orEmpty()
        MsgContent.MCImage(msg.text, preview)
      }
      AirMailManager.KIND_VIDEO -> {
        val preview = msg.attachmentPreview?.takeIf { it.isNotBlank() }
          ?: attPath?.let { imagePreviewCache[it] }.orEmpty()
        MsgContent.MCVideo(msg.text, preview, (msg.attachmentDurationMs / 1000).coerceAtLeast(0))
      }
      AirMailManager.KIND_VOICE -> {
        MsgContent.MCVoice(msg.text, (msg.attachmentDurationMs / 1000).coerceAtLeast(1))
      }
      AirMailManager.KIND_FILE -> {
        MsgContent.MCFile(msg.text)
      }
      else -> MsgContent.MCText(msg.text)
    }

    val content: CIContent = if (msg.isDeleted) {
      if (msg.outgoing) CIContent.SndDeleted(CIDeleteMode.cidmBroadcast)
      else CIContent.RcvDeleted(CIDeleteMode.cidmBroadcast)
    } else {
      if (msg.outgoing) CIContent.SndMsgContent(msgContent)
      else CIContent.RcvMsgContent(msgContent)
    }

    val quote: CIQuote? = if (!msg.isDeleted && !msg.replyToText.isNullOrEmpty()) {
      val target = allMessages.firstOrNull { it.id == msg.replyToId }
      CIQuote(
        chatDir = if (target?.outgoing == true) CIDirection.DirectSnd() else CIDirection.DirectRcv(),
        itemId = msg.replyToId?.let { itemIdFor(it) },
        sentAt = target?.let { Instant.fromEpochMilliseconds(it.sentAtMs) } ?: ts,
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
        deleteAt = Instant.fromEpochMilliseconds(msg.sentAtMs + msg.ttlSeconds * 1000L)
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
        editable = msg.outgoing && !msg.isDeleted && msg.attachmentKind == AirMailManager.KIND_NONE,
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
              syncChatsToModel(AirMailManager.snapshotFlow.value)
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
