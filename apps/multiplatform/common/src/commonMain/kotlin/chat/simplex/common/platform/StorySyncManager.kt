package chat.simplex.common.platform

import chat.simplex.common.model.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Serializable
private data class SyncedStoryWireMeta(
  val id: String,
  val authorContactId: Long? = null,
  val authorDisplayName: String? = null,
  val mediaType: TemporaryMediaType,
  val createdAtMillis: Long,
  val durationHours: Float,
  val expiresAtMillis: Long,
  val caption: String = "",
  val audience: TemporaryAudience = TemporaryAudience.CONTACTS,
  val allowReactions: Boolean = true,
  val reactions: List<StoryReaction> = emptyList(),
)

object StorySyncManager {
  const val STORY_TAG_PREFIX = "[STORY:"
  private const val DELETE_TAG_PREFIX = "[STORY:DELETE:"
  private const val LEGACY_DELETE_TAG_PREFIX = "[STORY_DELETE:"
  private const val LOADED_TAG_PREFIX = "[STORY:LOADED:"
  private const val REACT_TAG_PREFIX = "[STORY:REACT:"
  private const val PUBLIC_REACT_TAG_PREFIX = "[STORY:PUBLIC_REACT:"
  private const val AVATAR_GIF_TAG_PREFIX = "[AVATAR_GIF:"
  private const val AVATAR_GIF_DELETE_TAG = "[AVATAR_GIF:DELETE]"
  private const val PORTAL_SHARE_TAG_PREFIX = "[STORY:PORTAL_SHARE:"
  private const val PORTAL_UNSHARE_TAG_PREFIX = "[STORY:PORTAL_UNSHARE:"
  private const val PORTAL_CLEAR_TAG = "[STORY:PORTAL_CLEAR]"

  // Скрытые служебные теги для синхронизации Use with Desktop (в ChatInfo.Local)
  private const val SYNC_PORTAL_TAG_PREFIX = "[STORY:SYNC_PORTAL:"
  private const val SYNC_TC_TAG_PREFIX = "[STORY:SYNC_TC:"
  private const val SYNC_TC_DEL_TAG_PREFIX = "[STORY:SYNC_TC_DEL:"
  private const val SYNC_TC_REACT_TAG_PREFIX = "[STORY:SYNC_TC_REACT:"
  private const val PORTAL_CHUNK_SIZE = 5500

  // Валидное минимальное JPEG-превью 1x1 на случай, если у видео/фото не удалось построить миниатюру
  private const val FALLBACK_JPEG_PREVIEW =
    "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA="

  private const val MAX_DOWNLOAD_ATTEMPTS = 3
  private const val DOWNLOAD_RETRY_COOLDOWN_MS = 15_000L
  private const val MAX_EXTRACT_ATTEMPTS = 3
  private const val FULL_SWEEP_INTERVAL_MS = 30_000L
  private const val LOCAL_SYNC_INTERVAL_MS = 3_500L
  private const val LOCAL_SYNC_ERROR_BACKOFF_MS = 30_000L

  private val syncJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val scanMutex = Mutex()
  private val localNumberSyncMutex = Mutex()
  private var observerJob: Job? = null
  @Volatile private var pausedForDbOperation: Boolean = false

  private val importedItemIds = ConcurrentHashMap.newKeySet<Long>()
  private val processedServiceItemIds = ConcurrentHashMap.newKeySet<Long>()
  private val deletingItemAt = ConcurrentHashMap<Long, Long>()
  private val downloadAttemptTime = ConcurrentHashMap<Long, Long>()
  private val downloadAttemptCount = ConcurrentHashMap<Long, Int>()
  private val extractRetryCount = ConcurrentHashMap<Long, Int>()

  private val activeTransferChatIds = ConcurrentHashMap.newKeySet<String>()
  private val lastChatSignatures = ConcurrentHashMap<String, String>()
  @Volatile private var lastFullSweepMs: Long = 0L

  // Состояние Use with Desktop синхронизации (сбрасывается при смене хоста)
  @Volatile private var lastLocalSyncMs: Long = 0L
  @Volatile private var localSyncBackoffUntilMs: Long = 0L
  @Volatile private var lastAppliedPortalSyncRev: Long = 0L
  @Volatile private var lastPushedPortalDirtyVersion: Long = -1L
  private val syncedStoryRetryCount = ConcurrentHashMap<String, Int>()
  private val appliedStoryDeleteIds = ConcurrentHashMap.newKeySet<String>()
  private val appliedStoryReactRev = ConcurrentHashMap<String, Long>()
  private val mirroringStoryIds = ConcurrentHashMap.newKeySet<String>()

  // Антиспам: защита от повторной публикации, повторных LOADED, утечки Private Share и частых кликов по реакциям
  private val publishingStoryIds = ConcurrentHashMap.newKeySet<String>()
  private val publishedStoryIds = ConcurrentHashMap.newKeySet<String>()
  private val deliveredRecipientsCache = ConcurrentHashMap<String, Set<Long>>()
  private val privateStoryIdsCache = ConcurrentHashMap.newKeySet<String>()
  private val reactionDebounceJobs = ConcurrentHashMap<String, Job>()
  private val sentLoadedStoryIds: MutableSet<String> by lazy { loadSentLoadedStoryIds() }

  private fun isChatReadyForApi(chatModel: ChatModel): Boolean =
    !pausedForDbOperation &&
      chatModel.chatRunning.value == true &&
      chatModel.controller.hasChatCtrl()

  private fun isExcludedAirProtocolChat(chatInfo: ChatInfo): Boolean =
    chatInfo.isAirMail ||
      chatInfo.isAirMessage ||
      (chatInfo is ChatInfo.Direct && chatInfo.contact.contactId <= 0L)

  suspend fun pauseForDbOperation() {
    pausedForDbOperation = true
    scanMutex.withLock {}
    localNumberSyncMutex.withLock {}
  }

  fun resumeAfterDbOperation() {
    pausedForDbOperation = false
  }

  fun isTechnicalText(text: String?): Boolean {
    val trimmed = text?.trimStart() ?: return false
    if (trimmed.isEmpty()) return false
    return trimmed.startsWith(STORY_TAG_PREFIX) ||
      trimmed.startsWith(LEGACY_DELETE_TAG_PREFIX) ||
      trimmed.startsWith(AVATAR_GIF_TAG_PREFIX) ||
      LocalNumberManager.isLocalNumberPacket(trimmed)
  }

  fun isTechnicalChatItem(item: ChatItem): Boolean = isTechnicalText(item.content.text)

  private fun sentLoadedFile(): File {
    val dir = File(getAppFilePath("temporary_content"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "sent_loaded_ids.txt")
  }

  private fun loadSentLoadedStoryIds(): MutableSet<String> {
    val set = ConcurrentHashMap.newKeySet<String>()
    try {
      val f = sentLoadedFile()
      if (f.exists()) {
        f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { set.add(it) }
      }
    } catch (_: Exception) {}
    return set
  }

  private fun markLoadedAckSent(storyId: String): Boolean {
    if (!sentLoadedStoryIds.add(storyId)) return false
    scope.launch {
      try {
        val recent = sentLoadedStoryIds.toList().takeLast(250)
        sentLoadedFile().writeText(recent.joinToString("\n"))
      } catch (_: Exception) {}
    }
    return true
  }

  fun startBackgroundObserver(chatModel: ChatModel) {
    observerJob?.cancel()
    lastFullSweepMs = 0L
    lastLocalSyncMs = 0L
    localSyncBackoffUntilMs = 0L
    observerJob = scope.launch {
      while (isActive) {
        try {
          val user = chatModel.currentUser.value
          if (user != null && isChatReadyForApi(chatModel)) {
            scanAndProcessStories(chatModel, user, forceFullScan = false)
          }
        } catch (e: Exception) {
          Log.e(TAG, "Observer loop error: ${e.message}")
        }
        delay(2500L)
      }
    }
  }

  suspend fun syncAllStoriesNow(chatModel: ChatModel) = withContext(Dispatchers.IO) {
    val user = chatModel.currentUser.value ?: return@withContext
    if (!isChatReadyForApi(chatModel)) return@withContext
    scanAndProcessStories(chatModel, user, forceFullScan = true)
  }

  private fun ensureActiveHostScope(chatModel: ChatModel) {
    val activeRhId = chatModel.remoteHostId()
    val portalSwitched = MessagePortalManager.switchScope(activeRhId)
    val tcSwitched = TemporaryContentManager.switchScope(activeRhId)
    if (portalSwitched || tcSwitched) {
      lastAppliedPortalSyncRev = 0L
      lastPushedPortalDirtyVersion = -1L
      lastLocalSyncMs = 0L
      localSyncBackoffUntilMs = 0L
      syncedStoryRetryCount.clear()
      appliedStoryDeleteIds.clear()
      appliedStoryReactRev.clear()
      mirroringStoryIds.clear()
      lastChatSignatures.clear()
    }
  }

  private suspend fun scanAndProcessStories(
    chatModel: ChatModel,
    user: User,
    forceFullScan: Boolean
  ) = scanMutex.withLock {
    if (!isChatReadyForApi(chatModel)) return@withLock
    ensureActiveHostScope(chatModel)

    val now = System.currentTimeMillis()
    val doFullSweep = forceFullScan || (now - lastFullSweepMs >= FULL_SWEEP_INTERVAL_MS)
    if (doFullSweep) {
      lastFullSweepMs = now
    }

    val activeRhId = chatModel.remoteHostId()
    val openChatId = chatModel.chatId.value
    val chats = chatModel.chats.value.filter {
      val ci = it.chatInfo
      it.remoteHostId == activeRhId && ci is ChatInfo.Direct && !isExcludedAirProtocolChat(ci) && ci.contact.active
    }

    for (chat in chats) {
      if (!isChatReadyForApi(chatModel)) return@withLock
      val directContact = (chat.chatInfo as? ChatInfo.Direct)?.contact ?: continue
      val lastCachedItem = chat.chatItems.lastOrNull()
      val signature = "${lastCachedItem?.id}_${lastCachedItem?.file?.fileStatus?.let { it::class.simpleName }}_${chat.chatItems.size}"
      val hasTagInMemory = chat.chatItems.any { isTechnicalChatItem(it) }
      val isOpenChat = openChatId == chat.id
      val shouldFetchFromDb = doFullSweep ||
        isOpenChat ||
        activeTransferChatIds.contains(chat.id) ||
        hasTagInMemory ||
        lastChatSignatures[chat.id] != signature

      lastChatSignatures[chat.id] = signature
      if (!shouldFetchFromDb) continue

      val items = try {
        val pagination = ChatPagination.Initial(20)
        val chatData = chatModel.controller.apiGetChat(
          chat.remoteHostId, chat.chatInfo.chatType, chat.chatInfo.apiId, null, null, pagination
        )
        chatData?.first?.chatItems ?: chat.chatItems
      } catch (_: Exception) {
        chat.chatItems
      }.filter { it.meta.itemDeleted == null }

      val isRemoteHostSession = chat.remoteHostId != null
      var chatHasPendingTransfer = false

      fun cleanupServiceItem(serviceItem: ChatItem) {
        val ageMs = now - serviceItem.meta.createdAt.toEpochMilliseconds()
        // Если мы на Desktop по Use with Desktop, даём телефону 8 сек на штатную обработку и зеркалирование
        if (isRemoteHostSession && !serviceItem.chatDir.sent && ageMs in 0L..8000L) {
          chatHasPendingTransfer = true
          return
        }
        val delayMs = if (serviceItem.chatDir.sent && ageMs in 0L..1499L) 1500L - ageMs else 0L
        if (delayMs > 0L) {
          chatHasPendingTransfer = true
        }
        removeStoryItemFromChat(chatModel, chat, serviceItem, delayDbDeleteMs = delayMs)
      }

      // 1. ОБРАБОТКА КОМАНД УДАЛЕНИЯ ОТ ОТПРАВИТЕЛЯ
      val deleteItems = items.filter {
        it.content.text.startsWith(DELETE_TAG_PREFIX) || it.content.text.startsWith(LEGACY_DELETE_TAG_PREFIX)
      }
      for (delItem in deleteItems) {
        if (!delItem.chatDir.sent && processedServiceItemIds.add(delItem.id)) {
          val raw = delItem.content.text
          val senderStoryId = if (raw.startsWith(DELETE_TAG_PREFIX)) {
            raw.substringAfter(DELETE_TAG_PREFIX).substringBefore("]")
          } else {
            raw.substringAfter(LEGACY_DELETE_TAG_PREFIX).substringBefore("]")
          }
          val storyIdToDelete = "story_${directContact.contactId}_$senderStoryId"
          TemporaryContentManager.removeContent(storyIdToDelete)
        }
        cleanupServiceItem(delItem)
      }

      // 2. ПОДТВЕРЖДЕНИЯ ЗАГРУЗКИ МЕДИА ОТ ЗРИТЕЛЕЙ (чтобы слать реакции только им)
      val loadedItems = items.filter { it.content.text.startsWith(LOADED_TAG_PREFIX) }
      for (loadedItem in loadedItems) {
        if (!loadedItem.chatDir.sent && processedServiceItemIds.add(loadedItem.id)) {
          val originalStoryId = loadedItem.content.text.substringAfter(LOADED_TAG_PREFIX).substringBefore("]")
          if (originalStoryId.isNotEmpty()) {
            TemporaryContentManager.markStoryLoadedBy(originalStoryId, directContact.contactId)
          }
        }
        cleanupServiceItem(loadedItem)
      }

      // 3. ОБРАБОТКА ВХОДЯЩИХ РЕАКЦИЙ ОТ ЗРИТЕЛЕЙ (наши сторис)
      val reactItems = items.filter { it.content.text.startsWith(REACT_TAG_PREFIX) }
      for (reactItem in reactItems) {
        if (!reactItem.chatDir.sent && processedServiceItemIds.add(reactItem.id)) {
          val payload = reactItem.content.text.substringAfter(REACT_TAG_PREFIX).substringBefore("]")
          val parts = payload.split("|")
          if (parts.size >= 3) {
            val originalStoryId = parts[0]
            val emoji = parts[1]
            val added = parts[2] == "1"
            TemporaryContentManager.markStoryLoadedBy(originalStoryId, directContact.contactId)
            val changed = TemporaryContentManager.applyRemoteReaction(
              storyId = originalStoryId,
              senderContactId = directContact.contactId,
              senderName = directContact.displayName,
              emoji = emoji,
              added = added
            )
            if (changed) {
              broadcastPublicReaction(
                chatModel = chatModel,
                originalStoryId = originalStoryId,
                reactorKey = directContact.contactId.toString(),
                reactorName = directContact.displayName,
                emoji = emoji,
                added = added,
                excludeContactId = directContact.contactId
              )
            }
          }
        }
        cleanupServiceItem(reactItem)
      }

      // 4. ОБРАБОТКА ПУБЛИЧНЫХ РЕАКЦИЙ ОТ АВТОРА СТОРИС
      val publicReactItems = items.filter { it.content.text.startsWith(PUBLIC_REACT_TAG_PREFIX) }
      for (pubItem in publicReactItems) {
        if (!pubItem.chatDir.sent && processedServiceItemIds.add(pubItem.id)) {
          val payload = pubItem.content.text.substringAfter(PUBLIC_REACT_TAG_PREFIX).substringBefore("]")
          val parts = payload.split("|")
          if (parts.size >= 5) {
            val originalStoryId = parts[0]
            val reactorKey = parts[1]
            val reactorName = parts[2]
            val emoji = parts[3]
            val added = parts[4] == "1"
            val localStoryId = "story_${directContact.contactId}_$originalStoryId"

            val localStory = TemporaryContentManager.items.value.firstOrNull { it.id == localStoryId }
            val isOwnEcho = reactorKey != "owner" &&
              reactorName == user.profile.displayName &&
              localStory?.reactions?.any { it.senderContactId == null && it.emoji == emoji } == true

            if (localStory != null && !isOwnEcho) {
              val senderId = if (reactorKey == "owner") {
                directContact.contactId
              } else {
                -(directContact.contactId * 100_000L + (reactorKey.toLongOrNull() ?: reactorName.hashCode().toLong()))
              }
              TemporaryContentManager.applyRemoteReaction(
                storyId = localStoryId,
                senderContactId = senderId,
                senderName = reactorName,
                emoji = emoji,
                added = added
              )
            }
          }
        }
        cleanupServiceItem(pubItem)
      }

      // 4.2. ОБРАБОТКА SHARED PORTAL (ТОЛЬКО В РАЗДЕЛ SHARED PORTAL ЭТОГО ЧАТА)
      val portalShareItems = items.filter { it.content.text.startsWith(PORTAL_SHARE_TAG_PREFIX) }
      for (shareItem in portalShareItems) {
        if (!shareItem.chatDir.sent && processedServiceItemIds.add(shareItem.id)) {
          val encoded = shareItem.content.text
            .substringAfter(PORTAL_SHARE_TAG_PREFIX)
            .substringBefore("]")
          val payload = MessagePortalManager.decodeSharedWirePayload(encoded)
          if (payload != null) {
            MessagePortalManager.receiveSharedEntry(
              chatId = chat.chatInfo.id,
              contactDisplayName = directContact.displayName,
              payload = payload
            )
          }
        }
        cleanupServiceItem(shareItem)
      }

      val portalUnshareItems = items.filter { it.content.text.startsWith(PORTAL_UNSHARE_TAG_PREFIX) }
      for (unshareItem in portalUnshareItems) {
        if (!unshareItem.chatDir.sent && processedServiceItemIds.add(unshareItem.id)) {
          val shareId = unshareItem.content.text
            .substringAfter(PORTAL_UNSHARE_TAG_PREFIX)
            .substringBefore("]")
            .trim()
          if (shareId.isNotEmpty()) {
            MessagePortalManager.removeReceivedSharedEntry(chat.chatInfo.id, shareId)
          }
        }
        cleanupServiceItem(unshareItem)
      }

      val portalClearItems = items.filter { it.content.text.startsWith(PORTAL_CLEAR_TAG) }
      for (clearItem in portalClearItems) {
        if (!clearItem.chatDir.sent && processedServiceItemIds.add(clearItem.id)) {
          MessagePortalManager.clearReceivedSharedForChat(chat.chatInfo.id)
        }
        cleanupServiceItem(clearItem)
      }

      // 4.3. LOCAL NUMBER P2P SYNC (SHARE / REVOKE)
      val localNumberItems = items.filter { LocalNumberManager.isLocalNumberPacket(it.content.text) }
      for (lnItem in localNumberItems) {
        if (!lnItem.chatDir.sent && processedServiceItemIds.add(lnItem.id)) {
          LocalNumberManager.handleIncomingPacket(directContact.contactId, lnItem.content.text)
        }
        cleanupServiceItem(lnItem)
      }

      // 4.5. ОБРАБОТКА HD GIF-АВАТАРОК КОНТАКТОВ (ДО 4 МБ ПО XFTP)
      val avatarDeleteItems = items.filter { it.content.text.startsWith(AVATAR_GIF_DELETE_TAG) }
      for (delItem in avatarDeleteItems) {
        if (!delItem.chatDir.sent && processedServiceItemIds.add(delItem.id)) {
          HdGifAvatarManager.removeContactGifAvatar(directContact.contactId)
        }
        cleanupServiceItem(delItem)
      }

      val avatarGifItems = items.filter {
        it.content.text.startsWith(AVATAR_GIF_TAG_PREFIX) &&
          !it.content.text.startsWith(AVATAR_GIF_DELETE_TAG) &&
          !importedItemIds.contains(it.id)
      }
      for (item in avatarGifItems) {
        val key = item.content.text.substringAfter(AVATAR_GIF_TAG_PREFIX).substringBefore("]").trim()
        if (key.isEmpty()) {
          importedItemIds.add(item.id)
          removeStoryItemFromChat(chatModel, chat, item)
          continue
        }

        if (item.chatDir.sent) {
          val ciFile = item.file
          when (ciFile?.fileStatus) {
            is CIFileStatus.SndComplete,
            is CIFileStatus.SndCancelled,
            is CIFileStatus.SndError,
            is CIFileStatus.Invalid,
            null -> {
              importedItemIds.add(item.id)
              removeStoryItemFromChat(chatModel, chat, item)
            }
            else -> {
              chatHasPendingTransfer = true
            }
          }
          continue
        }

        val existingFile = HdGifAvatarManager.targetFileForKey(key)
        if (existingFile.exists() && existingFile.length() > 64L) {
          HdGifAvatarManager.registerGifAvatar(key, existingFile, contactId = directContact.contactId)
          importedItemIds.add(item.id)
          if (!isRemoteHostSession) {
            removeStoryItemFromChat(chatModel, chat, item)
          }
          continue
        }

        val ciFile = item.file ?: continue
        when (ciFile.fileStatus) {
          is CIFileStatus.RcvInvitation,
          is CIFileStatus.RcvAborted -> {
            if (ciFile.expired) {
              importedItemIds.add(item.id)
              removeStoryItemFromChat(chatModel, chat, item)
            } else {
              chatHasPendingTransfer = true
              requestDownloadThrottled(chatModel, chat, user, item.id, ciFile.fileId)
            }
          }
          is CIFileStatus.RcvAccepted,
          is CIFileStatus.RcvTransfer,
          is CIFileStatus.RcvWarning -> {
            chatHasPendingTransfer = true
          }
          is CIFileStatus.RcvComplete -> {
            val destFile = HdGifAvatarManager.targetFileForKey(key)
            val extracted = extractDecryptedFile(ciFile, destFile, minBytes = 65L, isRemoteHost = isRemoteHostSession)
            if (extracted && destFile.exists() && destFile.length() in 65L..(MAX_GIF_AVATAR_BYTES + 65536L)) {
              val header = try {
                destFile.inputStream().use { ByteArray(6).apply { it.read(this) } }
              } catch (_: Exception) {
                ByteArray(0)
              }
              if (ImageFileType.GIF.matches(header)) {
                HdGifAvatarManager.registerGifAvatar(key, destFile, contactId = directContact.contactId)
              } else {
                destFile.delete()
              }
              markItemFinished(item.id)
              if (!isRemoteHostSession) {
                removeStoryItemFromChat(chatModel, chat, item)
              }
            } else {
              val tries = (extractRetryCount[item.id] ?: 0) + 1
              extractRetryCount[item.id] = tries
              if (tries >= MAX_EXTRACT_ATTEMPTS) {
                markItemFinished(item.id)
                if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
              } else {
                chatHasPendingTransfer = true
              }
            }
          }
          is CIFileStatus.RcvCancelled,
          is CIFileStatus.RcvError,
          is CIFileStatus.Invalid -> {
            markItemFinished(item.id)
            if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
          }
          else -> {}
        }
      }

      // 5. ОБРАБОТКА НОВЫХ ИСТОРИЙ (Temporary Content)
      val storyItems = items.filter { item ->
        val txt = item.content.text
        txt.startsWith(STORY_TAG_PREFIX) &&
          !txt.startsWith(DELETE_TAG_PREFIX) &&
          !txt.startsWith(LOADED_TAG_PREFIX) &&
          !txt.startsWith(REACT_TAG_PREFIX) &&
          !txt.startsWith(PUBLIC_REACT_TAG_PREFIX) &&
          !txt.startsWith(PORTAL_SHARE_TAG_PREFIX) &&
          !txt.startsWith(PORTAL_UNSHARE_TAG_PREFIX) &&
          !txt.startsWith(PORTAL_CLEAR_TAG) &&
          !txt.startsWith(SYNC_PORTAL_TAG_PREFIX) &&
          !txt.startsWith(SYNC_TC_TAG_PREFIX) &&
          !txt.startsWith(SYNC_TC_DEL_TAG_PREFIX) &&
          !txt.startsWith(SYNC_TC_REACT_TAG_PREFIX) &&
          !importedItemIds.contains(item.id)
      }

      for (item in storyItems) {
        val rawText = item.content.text
        val header = rawText.substringAfter(STORY_TAG_PREFIX).substringBefore("]")
        val parts = header.split("|")
        val durationHours = parts.getOrNull(0)?.toFloatOrNull() ?: 24f
        val senderStoryId = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: item.id.toString()
        val allowReactions = parts.getOrNull(2)?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: true
        val storyId = "story_${directContact.contactId}_$senderStoryId"

        val createdAtMs = item.meta.createdAt.toEpochMilliseconds().takeIf { it > 0L } ?: now
        val expiresAtMs = createdAtMs + (durationHours * 3600_000f).toLong()

        // Отправленные нами сторис: удаляем из чата ТОЛЬКО после полного завершения XFTP (SndComplete)!
        if (item.chatDir.sent) {
          val ciFile = item.file
          val ageMs = now - item.meta.createdAt.toEpochMilliseconds()
          when (ciFile?.fileStatus) {
            is CIFileStatus.SndComplete -> {
              val delayMs = if (ageMs in 0L..2499L) 2500L - ageMs else 0L
              if (delayMs > 0L) {
                chatHasPendingTransfer = true
              } else {
                markItemFinished(item.id)
              }
              removeStoryItemFromChat(chatModel, chat, item, delayDbDeleteMs = delayMs)
            }
            is CIFileStatus.SndCancelled,
            is CIFileStatus.SndError,
            is CIFileStatus.Invalid -> {
              markItemFinished(item.id)
              removeStoryItemFromChat(chatModel, chat, item)
            }
            null -> {
              if (ageMs > 60_000L) {
                markItemFinished(item.id)
                removeStoryItemFromChat(chatModel, chat, item)
              } else {
                chatHasPendingTransfer = true
              }
            }
            else -> {
              chatHasPendingTransfer = true
            }
          }
          continue
        }

        // Если входящая сторис уже истекла — не качаем и не шлём LOADED
        if (expiresAtMs <= now) {
          markItemFinished(item.id)
          if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
          continue
        }

        val existing = TemporaryContentManager.items.value.firstOrNull { it.id == storyId }
        if (existing != null && File(existing.filePath).length() > 512L) {
          markItemFinished(item.id)
          if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
          continue
        }

        val ciFile = item.file ?: continue
        when (ciFile.fileStatus) {
          is CIFileStatus.RcvInvitation,
          is CIFileStatus.RcvAborted -> {
            if (ciFile.expired) {
              markItemFinished(item.id)
              if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
            } else {
              chatHasPendingTransfer = true
              requestDownloadThrottled(chatModel, chat, user, item.id, ciFile.fileId)
            }
          }
          is CIFileStatus.RcvAccepted,
          is CIFileStatus.RcvTransfer,
          is CIFileStatus.RcvWarning -> {
            chatHasPendingTransfer = true
          }
          is CIFileStatus.RcvComplete -> {
            // При Use with Desktop даём телефону 8 сек, чтобы он сам обработал и положил в ChatInfo.Local
            val ageMs = now - item.meta.createdAt.toEpochMilliseconds()
            if (isRemoteHostSession && ageMs in 0L..8000L) {
              chatHasPendingTransfer = true
              continue
            }

            val caption = rawText.substringAfter("]", "").trim()
            val isVideo = item.content.msgContent is MsgContent.MCVideo ||
              ciFile.fileName.endsWith(".mp4", ignoreCase = true)
            val mediaType = if (isVideo) TemporaryMediaType.VIDEO else TemporaryMediaType.PHOTO

            val previewBase64 = when (val content = item.content.msgContent) {
              is MsgContent.MCVideo -> content.image
              is MsgContent.MCImage -> content.image
              else -> null
            }

            val ext = if (isVideo) "mp4" else "jpg"
            val targetDir = File(getAppFilePath("temporary_content")).apply { if (!exists()) mkdirs() }
            val destFile = File(targetDir, "$storyId.$ext")

            val extractedOk = extractDecryptedFile(ciFile, destFile, minBytes = 513L, isRemoteHost = isRemoteHostSession)

            if (extractedOk && destFile.exists() && destFile.length() > 512L) {
              markItemFinished(item.id)

              TemporaryContentManager.registerImportedStoryFile(
                storyId = storyId,
                contactId = directContact.contactId,
                displayName = directContact.displayName,
                decryptedFile = destFile,
                previewBase64 = previewBase64,
                mediaType = mediaType,
                durationHours = durationHours,
                caption = caption,
                createdAtMillis = createdAtMs,
                allowReactions = allowReactions
              )

              if (allowReactions && chat.chatInfo.sendMsgEnabled && markLoadedAckSent(storyId)) {
                sendTechnicalMessage(chatModel, chat, "$LOADED_TAG_PREFIX$senderStoryId]")
              }
              if (!isRemoteHostSession) {
                removeStoryItemFromChat(chatModel, chat, item)
              }
            } else {
              val tries = (extractRetryCount[item.id] ?: 0) + 1
              extractRetryCount[item.id] = tries
              if (tries >= MAX_EXTRACT_ATTEMPTS) {
                Log.e(TAG, "Failed to extract story file after $tries attempts: ${ciFile.fileName}")
                markItemFinished(item.id)
                if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
              } else {
                chatHasPendingTransfer = true
              }
            }
          }
          is CIFileStatus.RcvCancelled,
          is CIFileStatus.RcvError,
          is CIFileStatus.Invalid -> {
            markItemFinished(item.id)
            if (!isRemoteHostSession) removeStoryItemFromChat(chatModel, chat, item)
          }
          else -> {}
        }
      }

      if (chatHasPendingTransfer) {
        activeTransferChatIds.add(chat.id)
      } else {
        activeTransferChatIds.remove(chat.id)
      }
    }

    if (doFullSweep) {
      if (!isChatReadyForApi(chatModel)) return@withLock
      syncLocalNumberPending(chatModel)
    }

    // 6. СИНХРОНИЗАЦИЯ PORTAL И TEMPORARY CONTENT ДЛЯ USE WITH DESKTOP (ЧЕРЕЗ CHATINFO.LOCAL)
    if (!isChatReadyForApi(chatModel)) return@withLock
    if (now >= localSyncBackoffUntilMs && (
        forceFullScan ||
          (now - lastLocalSyncMs >= LOCAL_SYNC_INTERVAL_MS) ||
          MessagePortalManager.currentDirtyVersion() != lastPushedPortalDirtyVersion
      )
    ) {
      lastLocalSyncMs = now
      syncPortalAndStoriesViaLocalNotes(chatModel, activeRhId, now)
    }
  }

  // =========================================================================
  // USE WITH DESKTOP SYNC (PORTAL + TEMPORARY CONTENT ЧЕРЕЗ CHATINFO.LOCAL)
  // =========================================================================
  private suspend fun syncPortalAndStoriesViaLocalNotes(
    chatModel: ChatModel,
    activeRhId: Long?,
    now: Long
  ) {
    if (!isChatReadyForApi(chatModel)) return
    val localChat = chatModel.chats.value.firstOrNull { chat ->
      val ci = chat.chatInfo
      ci is ChatInfo.Local && ci.noteFolder.ready && chat.remoteHostId == activeRhId
    } ?: return

    val items = try {
      val chatData = chatModel.controller.apiGetChat(
        localChat.remoteHostId,
        localChat.chatInfo.chatType,
        localChat.chatInfo.apiId,
        null,
        null,
        ChatPagination.Initial(60)
      )
      chatData?.first?.chatItems ?: localChat.chatItems
    } catch (_: Exception) {
      return
    }.filter { it.meta.itemDeleted == null }

    // --- A. PORTAL SYNC ---
    syncPortalInLocalChat(chatModel, localChat, items)

    // --- B. TEMPORARY CONTENT SYNC ---
    syncTemporaryContentInLocalChat(chatModel, localChat, items, now)
  }

  private suspend fun syncPortalInLocalChat(
    chatModel: ChatModel,
    localChat: Chat,
    items: List<ChatItem>,
  ) {
    // Формат чанка: [STORY:SYNC_PORTAL:v1|<rev>|<idx>/<total>|<gzipBase64Chunk>]
    data class PortalChunkItem(val chatItem: ChatItem, val rev: Long, val idx: Int, val total: Int, val chunk: String)

    val parsedChunks = items.mapNotNull { item ->
      val txt = item.content.text
      if (!txt.startsWith(SYNC_PORTAL_TAG_PREFIX)) return@mapNotNull null
      val body = txt.substringAfter(SYNC_PORTAL_TAG_PREFIX).substringBefore("]")
      val parts = body.split("|", limit = 4)
      if (parts.size < 4 || parts[0] != "v1") return@mapNotNull null
      val rev = parts[1].toLongOrNull() ?: return@mapNotNull null
      val idxTotal = parts[2].split("/")
      if (idxTotal.size != 2) return@mapNotNull null
      val idx = idxTotal[0].toIntOrNull() ?: return@mapNotNull null
      val total = idxTotal[1].toIntOrNull() ?: return@mapNotNull null
      PortalChunkItem(item, rev, idx, total, parts[3])
    }

    val byRev = parsedChunks.groupBy { it.rev }
    val completeRevs = byRev.filter { (_, list) ->
      val total = list.firstOrNull()?.total ?: 0
      total > 0 && list.map { it.idx }.toSet().size == total
    }
    val latestRev = completeRevs.keys.maxOrNull()

    // Удаляем устаревшие снимки Portal (оставляем только последний полный)
    if (latestRev != null) {
      parsedChunks.filter { it.rev < latestRev }.forEach { old ->
        deleteLocalSyncItem(chatModel, localChat, old.chatItem)
      }
    }

    var shouldPushLocal = false

    if (latestRev != null && latestRev > lastAppliedPortalSyncRev) {
      val ordered = completeRevs[latestRev]!!.sortedBy { it.idx }
      val combined = ordered.joinToString("") { it.chunk }
      val snapshot = MessagePortalManager.decodeSyncSnapshotCompressed(combined)
      if (snapshot != null) {
        lastAppliedPortalSyncRev = latestRev
        val needsPushBack = MessagePortalManager.mergeRemoteSnapshot(snapshot)
        if (!needsPushBack) {
          lastPushedPortalDirtyVersion = MessagePortalManager.currentDirtyVersion()
        } else {
          shouldPushLocal = true
        }
      }
    }

    val currentDirty = MessagePortalManager.currentDirtyVersion()
    val hasRemoteSnapshot = latestRev != null
    val initialPushNeeded = !hasRemoteSnapshot && MessagePortalManager.hasAnyData() && lastPushedPortalDirtyVersion != currentDirty
    val localChanged = lastPushedPortalDirtyVersion >= 0L && currentDirty != lastPushedPortalDirtyVersion

    if (shouldPushLocal || initialPushNeeded || localChanged) {
      val snapshot = MessagePortalManager.exportSyncSnapshot()
      val encoded = MessagePortalManager.encodeSyncSnapshotCompressed(snapshot) ?: return
      val rev = maxOf(snapshot.revision, (latestRev ?: 0L) + 1L)
      val chunks = encoded.chunked(PORTAL_CHUNK_SIZE).ifEmpty { listOf("") }
      val total = chunks.size

      val composed = chunks.mapIndexed { idx, chunk ->
        ComposedMessage(
          fileSource = null,
          quotedItemId = null,
          msgContent = MsgContent.MCText("${SYNC_PORTAL_TAG_PREFIX}v1|$rev|$idx/$total|$chunk]"),
          mentions = emptyMap()
        )
      }

      try {
        val sent = createLocalSyncItems(chatModel, localChat, composed)
        if (!sent.isNullOrEmpty()) {
          lastAppliedPortalSyncRev = rev
          lastPushedPortalDirtyVersion = currentDirty
          // Чистим предыдущую версию снимка, чтобы в ChatInfo.Local всегда лежал только 1 актуальный
          parsedChunks.forEach { old ->
            deleteLocalSyncItem(chatModel, localChat, old.chatItem)
          }
        } else {
          localSyncBackoffUntilMs = System.currentTimeMillis() + LOCAL_SYNC_ERROR_BACKOFF_MS
        }
      } catch (e: Exception) {
        localSyncBackoffUntilMs = System.currentTimeMillis() + LOCAL_SYNC_ERROR_BACKOFF_MS
        Log.e(TAG, "syncPortalInLocalChat push error: ${e.message}")
      }
    }
  }

  private suspend fun syncTemporaryContentInLocalChat(
    chatModel: ChatModel,
    localChat: Chat,
    items: List<ChatItem>,
    now: Long,
  ) {
    val isRemoteHost = localChat.remoteHostId != null

    // 1. Обработка удалений сторис: [STORY:SYNC_TC_DEL:<storyId>|<ts>]
    val delItems = items.filter { it.content.text.startsWith(SYNC_TC_DEL_TAG_PREFIX) }
    val remoteDeletedIds = mutableSetOf<String>()
    for (delItem in delItems) {
      val body = delItem.content.text.substringAfter(SYNC_TC_DEL_TAG_PREFIX).substringBefore("]")
      val parts = body.split("|")
      val storyId = parts.getOrNull(0)?.trim().orEmpty()
      val delTs = parts.getOrNull(1)?.toLongOrNull() ?: delItem.meta.createdAt.toEpochMilliseconds()
      if (storyId.isNotEmpty()) {
        remoteDeletedIds.add(storyId)
        if (appliedStoryDeleteIds.add(storyId)) {
          TemporaryContentManager.removeContentFromSync(storyId)
        }
      }
      if (now - delTs > 24L * 3600_000L) {
        deleteLocalSyncItem(chatModel, localChat, delItem)
      }
    }

    // 2. Обработка синхронизированных реакций: [STORY:SYNC_TC_REACT:<storyId>|<rev>|<b64JsonReactions>]
    val reactItems = items.filter { it.content.text.startsWith(SYNC_TC_REACT_TAG_PREFIX) }
    val latestReactByStory = mutableMapOf<String, Pair<Long, ChatItem>>()
    for (rItem in reactItems) {
      val body = rItem.content.text.substringAfter(SYNC_TC_REACT_TAG_PREFIX).substringBefore("]")
      val parts = body.split("|", limit = 3)
      if (parts.size < 3) continue
      val storyId = parts[0]
      val rev = parts[1].toLongOrNull() ?: continue
      val prev = latestReactByStory[storyId]
      if (prev == null || rev > prev.first) {
        if (prev != null) deleteLocalSyncItem(chatModel, localChat, prev.second)
        latestReactByStory[storyId] = rev to rItem
      } else {
        deleteLocalSyncItem(chatModel, localChat, rItem)
      }
    }

    latestReactByStory.forEach { (storyId, pair) ->
      val (rev, rItem) = pair
      if (rev > (appliedStoryReactRev[storyId] ?: 0L)) {
        val body = rItem.content.text.substringAfter(SYNC_TC_REACT_TAG_PREFIX).substringBefore("]")
        val b64 = body.split("|", limit = 3).getOrNull(2).orEmpty()
        runCatching {
          val decoded = String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
          val reactions = syncJson.decodeFromString<List<StoryReaction>>(decoded)
          TemporaryContentManager.mergeSyncedReactions(storyId, reactions)
          appliedStoryReactRev[storyId] = rev
        }
      }
    }

    // 3. Чтение зеркал активных сторис: [STORY:SYNC_TC:<b64JsonMeta>]
    val mirroredStoryItems = mutableMapOf<String, MutableList<ChatItem>>()
    val tcItems = items.filter { it.content.text.startsWith(SYNC_TC_TAG_PREFIX) }

    for (tcItem in tcItems) {
      val b64 = tcItem.content.text.substringAfter(SYNC_TC_TAG_PREFIX).substringBefore("]").trim()
      val meta = runCatching {
        val decoded = String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
        syncJson.decodeFromString<SyncedStoryWireMeta>(decoded)
      }.getOrNull()

      if (meta == null || meta.expiresAtMillis <= now || meta.id in remoteDeletedIds) {
        deleteLocalSyncItem(chatModel, localChat, tcItem)
        continue
      }

      mirroredStoryItems.getOrPut(meta.id) { mutableListOf() }.add(tcItem)

      val existing = TemporaryContentManager.items.value.firstOrNull { it.id == meta.id }
      if (existing != null && File(existing.filePath).length() > 512L) {
        if (meta.reactions.isNotEmpty() && existing.reactions.isEmpty()) {
          TemporaryContentManager.mergeSyncedReactions(meta.id, meta.reactions)
        }
        continue
      }

      val retries = syncedStoryRetryCount[meta.id] ?: 0
      if (retries >= MAX_EXTRACT_ATTEMPTS) continue

      val ciFile = tcItem.file ?: continue
      val ext = if (meta.mediaType == TemporaryMediaType.VIDEO) "mp4" else "jpg"
      val dir = File(getAppFilePath("temporary_content")).apply { if (!exists()) mkdirs() }
      val filePrefix = if (localChat.remoteHostId == null) "" else "rh${localChat.remoteHostId}_"
      val destFile = File(dir, "${filePrefix}${meta.id}.$ext")

      val previewBase64 = when (val content = tcItem.content.msgContent) {
        is MsgContent.MCVideo -> content.image
        is MsgContent.MCImage -> content.image
        else -> null
      }

      val extracted = extractDecryptedFile(ciFile, destFile, minBytes = 513L, isRemoteHost = isRemoteHost)
      if (extracted && destFile.exists() && destFile.length() > 512L) {
        syncedStoryRetryCount.remove(meta.id)
        TemporaryContentManager.upsertSyncedStory(
          storyId = meta.id,
          authorContactId = meta.authorContactId,
          authorDisplayName = meta.authorDisplayName,
          decryptedFile = destFile,
          previewBase64 = previewBase64,
          mediaType = meta.mediaType,
          durationHours = meta.durationHours,
          createdAtMillis = meta.createdAtMillis,
          expiresAtMillis = meta.expiresAtMillis,
          caption = meta.caption,
          audience = meta.audience,
          allowReactions = meta.allowReactions,
          reactions = meta.reactions,
        )
      } else {
        syncedStoryRetryCount[meta.id] = retries + 1
      }
    }

    // Удаляем дубликаты зеркал, если вдруг попало больше 1 на один storyId
    mirroredStoryItems.forEach { (_, list) ->
      if (list.size > 1) {
        list.drop(1).forEach { dup -> deleteLocalSyncItem(chatModel, localChat, dup) }
      }
    }

    // 4. Отправляем локальные удаления сторис в ChatInfo.Local
    val deletedLocally = TemporaryContentManager.consumePendingDeletedIds()
    for (delId in deletedLocally) {
      appliedStoryDeleteIds.add(delId)
      mirroredStoryItems[delId]?.forEach { oldMirror ->
        deleteLocalSyncItem(chatModel, localChat, oldMirror)
      }
      latestReactByStory[delId]?.second?.let { oldReact ->
        deleteLocalSyncItem(chatModel, localChat, oldReact)
      }
      runCatching {
        createLocalSyncItems(
          chatModel = chatModel,
          localChat = localChat,
          composedMessages = listOf(
            ComposedMessage(
              fileSource = null,
              quotedItemId = null,
              msgContent = MsgContent.MCText("$SYNC_TC_DEL_TAG_PREFIX$delId|$now]"),
              mentions = emptyMap()
            )
          )
        )
      }
    }

    // 5. Зеркалируем активные локальные сторис (на телефоне-хосте), которых ещё нет в ChatInfo.Local
    if (!isRemoteHost) {
      val activeLocalStories = TemporaryContentManager.items.value.filter { it.expiresAtMillis > now }
      for (story in activeLocalStories) {
        if (!isChatReadyForApi(chatModel)) return
        if (mirroredStoryItems.containsKey(story.id)) continue
        if (story.id in remoteDeletedIds) continue
        if (!mirroringStoryIds.add(story.id)) continue

        try {
          val mediaFile = File(story.filePath)
          if (!mediaFile.exists() || mediaFile.length() <= 512L) continue

          val meta = SyncedStoryWireMeta(
            id = story.id,
            authorContactId = story.authorContactId,
            authorDisplayName = story.authorDisplayName,
            mediaType = story.mediaType,
            createdAtMillis = story.createdAtMillis,
            durationHours = story.durationHours,
            expiresAtMillis = story.expiresAtMillis,
            caption = story.caption,
            audience = story.audience,
            allowReactions = story.allowReactions,
            reactions = story.reactions,
          )
          val b64Meta = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(syncJson.encodeToString(meta).toByteArray(Charsets.UTF_8))

          val (previewBase64, durationSec) = generateSmallPreviewAndDuration(mediaFile, mediaFile, story.mediaType)
          val ext = if (story.mediaType == TemporaryMediaType.VIDEO) "mp4" else "jpg"
          val localFileName = "tcsync_${System.currentTimeMillis()}_${story.id.hashCode().toUInt()}.$ext"
          val appFile = File(getAppFilePath(localFileName))
          mediaFile.copyTo(appFile, overwrite = true)

          val cryptoFile = if (chatModel.controller.appPrefs.privacyEncryptLocalFiles.get()) {
            val encFile = File(getAppFilePath("enc_${appFile.name}"))
            val args = encryptCryptoFile(appFile.absolutePath, encFile.absolutePath)
            appFile.delete()
            CryptoFile(encFile.name, args)
          } else {
            CryptoFile.plain(appFile.name)
          }

          val taggedText = "$SYNC_TC_TAG_PREFIX$b64Meta]"
          val msgContent = if (story.mediaType == TemporaryMediaType.VIDEO) {
            MsgContent.MCVideo(text = taggedText, image = previewBase64, duration = durationSec)
          } else {
            MsgContent.MCImage(text = taggedText, image = previewBase64)
          }

          val sent = createLocalSyncItems(
            chatModel = chatModel,
            localChat = localChat,
            composedMessages = listOf(
              ComposedMessage(
                fileSource = cryptoFile,
                quotedItemId = null,
                msgContent = msgContent,
                mentions = emptyMap()
              )
            )
          )
          if (sent.isNullOrEmpty()) {
            removeFile(cryptoFile.filePath)
            localSyncBackoffUntilMs = System.currentTimeMillis() + LOCAL_SYNC_ERROR_BACKOFF_MS
          }
        } catch (e: Exception) {
          localSyncBackoffUntilMs = System.currentTimeMillis() + LOCAL_SYNC_ERROR_BACKOFF_MS
          Log.e(TAG, "mirrorStoryToLocalChat error (${story.id}): ${e.message}")
        } finally {
          mirroringStoryIds.remove(story.id)
        }
      }
    }

    // 6. Синхронизируем изменённые реакции по сторис в обе стороны
    val dirtyReactions = TemporaryContentManager.consumeDirtyReactionStoryIds()
    for (storyId in dirtyReactions) {
      if (!isChatReadyForApi(chatModel)) return
      val story = TemporaryContentManager.items.value.firstOrNull { it.id == storyId } ?: continue
      val rev = maxOf((appliedStoryReactRev[storyId] ?: 0L) + 1L, now)
      val b64 = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(syncJson.encodeToString(story.reactions).toByteArray(Charsets.UTF_8))
      runCatching {
        val sent = createLocalSyncItems(
          chatModel = chatModel,
          localChat = localChat,
          composedMessages = listOf(
            ComposedMessage(
              fileSource = null,
              quotedItemId = null,
              msgContent = MsgContent.MCText("$SYNC_TC_REACT_TAG_PREFIX$storyId|$rev|$b64]"),
              mentions = emptyMap()
            )
          )
        )
        if (!sent.isNullOrEmpty()) {
          appliedStoryReactRev[storyId] = rev
          latestReactByStory[storyId]?.second?.let { oldReact ->
            deleteLocalSyncItem(chatModel, localChat, oldReact)
          }
        } else {
          localSyncBackoffUntilMs = System.currentTimeMillis() + LOCAL_SYNC_ERROR_BACKOFF_MS
        }
      }
    }
  }

  private fun deleteLocalSyncItem(chatModel: ChatModel, localChat: Chat, item: ChatItem) {
    removeStoryItemFromChat(chatModel, localChat, item, delayDbDeleteMs = 0L)
  }

  private suspend fun createLocalSyncItems(
    chatModel: ChatModel,
    localChat: Chat,
    composedMessages: List<ComposedMessage>,
  ): List<AChatItem>? {
    if (!isChatReadyForApi(chatModel)) return null
    return chatModel.controller.apiCreateChatItems(
      rh = localChat.remoteHostId,
      noteFolderId = localChat.chatInfo.apiId,
      composedMessages = composedMessages
    )
  }

  private fun markItemFinished(itemId: Long) {
    importedItemIds.add(itemId)
    downloadAttemptTime.remove(itemId)
    downloadAttemptCount.remove(itemId)
    extractRetryCount.remove(itemId)
  }

  private fun requestDownloadThrottled(
    chatModel: ChatModel,
    chat: Chat,
    user: User,
    itemId: Long,
    fileId: Long
  ) {
    val now = System.currentTimeMillis()
    val lastTry = downloadAttemptTime[itemId] ?: 0L
    val attempts = downloadAttemptCount[itemId] ?: 0
    if (attempts >= MAX_DOWNLOAD_ATTEMPTS) return
    if (now - lastTry < DOWNLOAD_RETRY_COOLDOWN_MS) return

    downloadAttemptTime[itemId] = now
    downloadAttemptCount[itemId] = attempts + 1

    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      try {
        chatModel.controller.receiveFile(chat.remoteHostId, user, fileId)
      } catch (e: Exception) {
        Log.e(TAG, "Story receiveFile error (fileId=$fileId): ${e.message}")
      }
    }
  }

  /**
   * Отправляет публичную реакцию на сторис с дебаунсом 450 мс, чтобы быстрые клики не создавали спам.
   */
  fun sendStoryReaction(chatModel: ChatModel, item: TemporaryContentItem, emoji: String, added: Boolean) {
    if (!item.allowReactions) return
    val key = "${item.id}_$emoji"
    reactionDebounceJobs[key]?.cancel()
    reactionDebounceJobs[key] = scope.launch {
      delay(450L)
      if (!isChatReadyForApi(chatModel)) return@launch
      val addedFlag = if (added) "1" else "0"
      val authorId = item.authorContactId
      if (authorId == null) {
        val myName = chatModel.currentUser.value?.profile?.displayName ?: "Author"
        broadcastPublicReaction(
          chatModel = chatModel,
          originalStoryId = item.id,
          reactorKey = "owner",
          reactorName = myName,
          emoji = emoji,
          added = added
        )
      } else {
        if (authorId <= 0L) return@launch
        val originalStoryId = item.id.removePrefix("story_${authorId}_")
        val activeRh = chatModel.remoteHostId()
        val targetChat = chatModel.chats.value.firstOrNull { chat ->
          val ci = chat.chatInfo
          chat.remoteHostId == activeRh &&
            ci is ChatInfo.Direct &&
            !isExcludedAirProtocolChat(ci) &&
            ci.contact.contactId == authorId &&
            ci.contact.active &&
            ci.sendMsgEnabled
        } ?: return@launch

        sendTechnicalMessage(chatModel, targetChat, "$REACT_TAG_PREFIX$originalStoryId|$emoji|$addedFlag]")
      }
    }
  }

  private suspend fun broadcastPublicReaction(
    chatModel: ChatModel,
    originalStoryId: String,
    reactorKey: String,
    reactorName: String,
    emoji: String,
    added: Boolean,
    excludeContactId: Long? = null
  ) {
    if (!isChatReadyForApi(chatModel)) return
    val story = TemporaryContentManager.items.value.firstOrNull { it.id == originalStoryId } ?: return
    val loadedContacts = story.loadedByContactIds
    if (loadedContacts.isEmpty()) return

    val safeName = reactorName.replace("|", " ").replace("]", "")
    val addedFlag = if (added) "1" else "0"
    val payloadText = "$PUBLIC_REACT_TAG_PREFIX$originalStoryId|$reactorKey|$safeName|$emoji|$addedFlag]"
    val activeRh = chatModel.remoteHostId()

    val recipients = chatModel.chats.value.filter { chat ->
      val ci = chat.chatInfo
      chat.remoteHostId == activeRh &&
        ci is ChatInfo.Direct &&
        !isExcludedAirProtocolChat(ci) &&
        ci.contact.contactId in loadedContacts &&
        (story.audience != TemporaryAudience.PRIVATE_SHARE || ci.contact.contactId in story.targetContactIds) &&
        ci.contact.contactId != excludeContactId &&
        ci.contact.active &&
        ci.contact.ready &&
        ci.sendMsgEnabled
    }

    recipients.forEach { chat ->
      sendTechnicalMessage(chatModel, chat, payloadText)
    }
  }

  private suspend fun sendTechnicalMessage(chatModel: ChatModel, chat: Chat, text: String): Boolean {
    if (isExcludedAirProtocolChat(chat.chatInfo) || !isChatReadyForApi(chatModel)) return false
    return try {
      val cInfo = chat.chatInfo
      val sent = chatModel.controller.apiSendMessages(
        rh = chat.remoteHostId,
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        sendAsGroup = cInfo.sendAsGroup,
        live = false,
        ttl = null,
        sign = false,
        composedMessages = listOf(
          ComposedMessage(
            fileSource = null,
            quotedItemId = null,
            msgContent = MsgContent.MCText(text),
            mentions = emptyMap()
          )
        )
      )
      sent?.forEach { aChatItem ->
        processedServiceItemIds.add(aChatItem.chatItem.id)
        activeTransferChatIds.add(chat.id)
        removeStoryItemFromChat(chatModel, chat, aChatItem.chatItem, delayDbDeleteMs = 1500L)
      }
      !sent.isNullOrEmpty()
    } catch (e: Exception) {
      Log.e(TAG, "Technical message send error: ${e.message}")
      false
    }
  }

  private fun resolveSourceFileOnDisk(ciFile: CIFile): File? {
    val helperPath = try {
      getLoadedFilePath(ciFile)
    } catch (_: Exception) {
      null
    }
    val candidates = buildList {
      if (!helperPath.isNullOrBlank()) add(helperPath)
      val loadedSourcePath = try {
        getLoadedFileSource(ciFile)?.filePath
      } catch (_: Exception) {
        null
      }
      if (!loadedSourcePath.isNullOrBlank()) {
        add(loadedSourcePath)
        add(getAppFilePath(loadedSourcePath))
      }
      val sourcePath = ciFile.fileSource?.filePath
      if (!sourcePath.isNullOrBlank()) {
        add(sourcePath)
        add(getAppFilePath(sourcePath))
      }
      if (ciFile.fileName.isNotBlank()) {
        add(ciFile.fileName)
        add(getAppFilePath(ciFile.fileName))
      }
    }
    return candidates
      .asSequence()
      .map { File(it) }
      .firstOrNull { it.exists() && it.length() > 0L }
  }

  private suspend fun extractDecryptedFile(
    ciFile: CIFile,
    destFile: File,
    minBytes: Long,
    isRemoteHost: Boolean = false
  ): Boolean {
    return try {
      var srcFile = resolveSourceFileOnDisk(ciFile)
      if (srcFile == null && (isRemoteHost || chatModel.connectedToRemote())) {
        try {
          ciFile.loadRemoteFile(true)
        } catch (e: Exception) {
          Log.e(TAG, "loadRemoteFile error (${ciFile.fileName}): ${e.message}")
        }
        srcFile = resolveSourceFileOnDisk(ciFile)
      }
      if (srcFile == null) return false

      val cryptoArgs = getLoadedFileSource(ciFile)?.cryptoArgs ?: ciFile.fileSource?.cryptoArgs

      if (destFile.exists()) destFile.delete()

      if (cryptoArgs != null) {
        decryptCryptoFile(srcFile.absolutePath, cryptoArgs, destFile.absolutePath)
      } else {
        srcFile.copyTo(destFile, overwrite = true)
      }
      destFile.exists() && destFile.length() >= minBytes
    } catch (e: Exception) {
      Log.e(TAG, "extractDecryptedFile error: ${e.message}")
      false
    }
  }

  private fun removeStoryItemFromChat(
    chatModel: ChatModel,
    chat: Chat,
    item: ChatItem,
    delayDbDeleteMs: Long = 0L
  ) {
    if (isExcludedAirProtocolChat(chat.chatInfo)) return
    val now = System.currentTimeMillis()
    val prev = deletingItemAt[item.id]
    if (prev != null && now - prev < (delayDbDeleteMs + 1500L)) return
    deletingItemAt[item.id] = now

    scope.launch {
      try {
        withContext(Dispatchers.Main) {
          try {
            chatModel.chatsContext.removeChatItem(chat.remoteHostId, chat.chatInfo, item)
          } catch (e: Exception) {
            Log.e(TAG, "Failed to remove technical story item from UI: ${e.message}")
          }
        }
        if (delayDbDeleteMs > 0L) {
          delay(delayDbDeleteMs)
        }
        if (!isChatReadyForApi(chatModel)) return@launch
        try {
          chatModel.controller.apiDeleteChatItems(
            chat.remoteHostId,
            type = chat.chatInfo.chatType,
            id = chat.chatInfo.apiId,
            scope = chat.chatInfo.groupChatScope(),
            itemIds = listOf(item.id),
            mode = CIDeleteMode.cidmInternal
          )
        } catch (e: Exception) {
          Log.e(TAG, "Failed to delete technical story item from DB: ${e.message}")
        }
        withContext(Dispatchers.Main) {
          try {
            chatModel.chatsContext.removeChatItem(chat.remoteHostId, chat.chatInfo, item)
          } catch (_: Exception) {}
        }
        delay(400L)
        withContext(Dispatchers.Main) {
          try {
            chatModel.chatsContext.removeChatItem(chat.remoteHostId, chat.chatInfo, item)
          } catch (_: Exception) {}
        }
      } finally {
        deletingItemAt.remove(item.id)
      }
    }
  }

  // 6. ОТПРАВКА КОМАНДЫ НА ГЛОБАЛЬНОЕ УДАЛЕНИЕ (строго получателям этой сторис, без спама остальным)
  suspend fun broadcastStoryDeletion(
    chatModel: ChatModel,
    storyId: String,
    storySnapshot: TemporaryContentItem? = null
  ) = withContext(Dispatchers.IO) {
    if (!isChatReadyForApi(chatModel)) return@withContext
    val story = storySnapshot ?: TemporaryContentManager.items.value.firstOrNull { it.id == storyId }
    if (story != null && story.expiresAtMillis <= System.currentTimeMillis()) {
      return@withContext
    }

    val isPrivate = story?.audience == TemporaryAudience.PRIVATE_SHARE || privateStoryIdsCache.contains(storyId)
    val knownRecipients = story?.sentToContactIds.orEmpty()
      .ifEmpty { deliveredRecipientsCache[storyId].orEmpty() }
      .ifEmpty { if (isPrivate) story?.targetContactIds.orEmpty() else emptySet() }

    if (isPrivate && knownRecipients.isEmpty()) {
      return@withContext
    }

    val activeRh = chatModel.remoteHostId()
    val recipients = chatModel.chats.value.filter { chat ->
      val ci = chat.chatInfo
      if (chat.remoteHostId != activeRh || ci !is ChatInfo.Direct || isExcludedAirProtocolChat(ci)) return@filter false
      if (knownRecipients.isNotEmpty() && ci.contact.contactId !in knownRecipients) return@filter false
      ci.contact.active && ci.contact.ready && ci.sendMsgEnabled
    }

    recipients.forEach { chat ->
      sendTechnicalMessage(chatModel, chat, "$DELETE_TAG_PREFIX$storyId]")
    }
  }

  suspend fun publishAndBroadcastStoryWithProgress(
    file: File,
    item: TemporaryContentItem,
    videoOptions: TemporaryVideoExportOptions = TemporaryVideoExportOptions(),
    onProgress: (Int, String) -> Unit
  ): Boolean = withContext(Dispatchers.IO) {
    suspend fun report(pct: Int, status: String) = withContext(Dispatchers.Main) {
      onProgress(pct, status)
    }

    if (!isChatReadyForApi(chatModel)) return@withContext false
    if (!file.exists() || file.length() == 0L) {
      Log.e(TAG, "Publish error: source file missing")
      return@withContext false
    }
    if (publishedStoryIds.contains(item.id) || !publishingStoryIds.add(item.id)) {
      return@withContext true
    }

    var processedVideoFile: File? = null
    try {
      report(5, "Preparing media...")

      if (item.audience == TemporaryAudience.PRIVATE_SHARE) {
        privateStoryIdsCache.add(item.id)
      }

      val activeRh = chatModel.remoteHostId()
      val validTargetIds = item.targetContactIds.filter { it > 0L }.toSet()
      val recipients = chatModel.chats.value.filter { chat ->
        val ci = chat.chatInfo
        if (chat.remoteHostId != activeRh || ci !is ChatInfo.Direct || isExcludedAirProtocolChat(ci)) return@filter false
        val contact = ci.contact

        when (item.audience) {
          TemporaryAudience.VERIFIED_USERS -> {
            try { if (!contact.verified) return@filter false } catch (_: Exception) {}
          }
          TemporaryAudience.PRIVATE_SHARE -> {
            if (contact.contactId !in validTargetIds) return@filter false
          }
          TemporaryAudience.CONTACTS -> {}
        }

        contact.active && contact.ready && !contact.chatDeleted && !ci.chatDeleted && ci.sendMsgEnabled
      }

      val uploadFile = if (item.mediaType == TemporaryMediaType.VIDEO) {
        val result = prepareTemporaryVideoForUpload(file, videoOptions) { pct ->
          val label = if (videoOptions.colorMode == TemporaryVideoColorMode.SDR) {
            "Processing ${videoOptions.resolution.label} SDR..."
          } else {
            "Processing ${videoOptions.resolution.label}..."
          }
          onProgress(8 + (pct * 32) / 100, label)
        }
        if (result.absolutePath != file.absolutePath && result.exists() && result.length() > 1024L) {
          processedVideoFile = result
          try {
            result.copyTo(file, overwrite = true)
          } catch (e: Exception) {
            Log.e(TAG, "Failed to update local story file with processed video: ${e.message}")
          }
        }
        if (file.exists() && file.length() > 1024L) file else result
      } else {
        file
      }

      if (recipients.isEmpty()) {
        publishedStoryIds.add(item.id)
        report(100, "Saved locally")
        return@withContext true
      }

      report(42, "Generating metadata...")
      val (previewBase64, videoDurationSec) = generateSmallPreviewAndDuration(
        file = uploadFile,
        originalFile = file,
        mediaType = item.mediaType
      )
      val allowFlag = if (item.allowReactions) "1" else "0"
      val taggedCaption = "${STORY_TAG_PREFIX}${item.durationHours}|${item.id}|$allowFlag] ${item.caption}".trim()

      val msgContent = if (item.mediaType == TemporaryMediaType.VIDEO) {
        MsgContent.MCVideo(text = taggedCaption, image = previewBase64, duration = videoDurationSec)
      } else {
        MsgContent.MCImage(text = taggedCaption, image = previewBase64)
      }

      val deliveredContactIds = mutableSetOf<Long>()
      val total = recipients.size

      recipients.forEachIndexed { index, chat ->
        if (!isChatReadyForApi(chatModel)) return@forEachIndexed
        try {
          val cryptoFile = if (chat.remoteHostId != null) {
            chatModel.controller.storeRemoteFile(
              rhId = chat.remoteHostId,
              storeEncrypted = if (item.mediaType == TemporaryMediaType.VIDEO) false else null,
              localPath = uploadFile.absolutePath
            )
          } else {
            val ext = if (item.mediaType == TemporaryMediaType.VIDEO) "mp4" else "jpg"
            val xftpFileName = "story_${System.currentTimeMillis()}_${chat.chatInfo.apiId}.$ext"
            val appFile = File(getAppFilePath(xftpFileName))
            uploadFile.copyTo(appFile, overwrite = true)

            if (chatModel.controller.appPrefs.privacyEncryptLocalFiles.get()) {
              val encFile = File(getAppFilePath("enc_${appFile.name}"))
              val args = encryptCryptoFile(appFile.absolutePath, encFile.absolutePath)
              appFile.delete()
              CryptoFile(encFile.name, args)
            } else {
              CryptoFile.plain(appFile.name)
            }
          }

          if (cryptoFile != null) {
            val cInfo = chat.chatInfo
            val sent = chatModel.controller.apiSendMessages(
              rh = chat.remoteHostId,
              type = cInfo.chatType,
              id = cInfo.apiId,
              scope = cInfo.groupChatScope(),
              sendAsGroup = cInfo.sendAsGroup,
              live = false,
              ttl = null,
              sign = false,
              composedMessages = listOf(
                ComposedMessage(
                  fileSource = cryptoFile,
                  quotedItemId = null,
                  msgContent = msgContent,
                  mentions = emptyMap()
                )
              )
            )

            if (!sent.isNullOrEmpty()) {
              (cInfo as? ChatInfo.Direct)?.contact?.contactId?.let { deliveredContactIds.add(it) }
              activeTransferChatIds.add(chat.id)
            } else {
              Log.e(TAG, "Send story returned empty for chat ${chat.id} (file=${uploadFile.length() / 1024}KB)")
              if (chat.remoteHostId == null) {
                removeFile(cryptoFile.filePath)
              }
            }
          }
        } catch (e: Throwable) {
          Log.e(TAG, "Send story error to chat ${chat.id}: ${e.message}")
        }

        val pct = 45 + (((index + 1) * 50) / total.coerceAtLeast(1))
        report(pct.coerceIn(45, 95), "Uploading...")
      }

      if (deliveredContactIds.isNotEmpty()) {
        deliveredRecipientsCache[item.id] = deliveredContactIds.toSet()
        TemporaryContentManager.markStorySentTo(item.id, deliveredContactIds)
        publishedStoryIds.add(item.id)
        report(100, "Done!")
        true
      } else {
        Log.e(TAG, "Publish failed: 0/${recipients.size} recipients accepted message")
        false
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Publish error: ${e.message}")
      false
    } finally {
      publishingStoryIds.remove(item.id)
      try { processedVideoFile?.delete() } catch (_: Exception) {}
    }
  }

  private suspend fun generateSmallPreviewAndDuration(
    file: File,
    originalFile: File,
    mediaType: TemporaryMediaType
  ): Pair<String, Int> {
    return try {
      if (mediaType == TemporaryMediaType.VIDEO) {
        val thumbProcessed = File("${file.absolutePath}_thumb.jpg")
        val thumbOriginal = File("${originalFile.absolutePath}_thumb.jpg")
        val thumb = when {
          thumbProcessed.exists() && thumbProcessed.length() > 0L -> thumbProcessed
          thumbOriginal.exists() && thumbOriginal.length() > 0L -> thumbOriginal
          else -> null
        }
        val videoInfo = try {
          getBitmapFromVideo(file.toURI(), withAlertOnException = false)
        } catch (_: Exception) {
          null
        }
        val durationSec = ((videoInfo?.duration ?: 10_000L) / 1000L).toInt().coerceAtLeast(1)
        val preview = when {
          thumb != null -> {
            resizeImageFileToStrSize(thumb.toURI(), maxDataSize = 8500)
              ?: getBitmapFromUri(thumb.toURI(), withAlertOnException = false)?.let { resizeImageToStrSize(it, maxDataSize = 8500) }
          }
          videoInfo?.preview != null -> {
            resizeImageToStrSize(videoInfo.preview, maxDataSize = 8500)
          }
          else -> null
        }
        (preview?.takeIf { it.isNotBlank() } ?: FALLBACK_JPEG_PREVIEW) to durationSec
      } else {
        val preview = resizeImageFileToStrSize(file.toURI(), maxDataSize = 8500)
          ?: getBitmapFromUri(file.toURI(), withAlertOnException = false)?.let { resizeImageToStrSize(it, maxDataSize = 8500) }
        (preview?.takeIf { it.isNotBlank() } ?: FALLBACK_JPEG_PREVIEW) to 0
      }
    } catch (_: Exception) {
      FALLBACK_JPEG_PREVIEW to if (mediaType == TemporaryMediaType.VIDEO) 10 else 0
    }
  }

  fun broadcastGifAvatar(chatModel: ChatModel, gifFile: File, avatarKey: String, staticPreviewBase64: String) {
    if (!gifFile.exists() || gifFile.length() <= 64L || gifFile.length() > MAX_GIF_AVATAR_BYTES + 65536L) return
    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      val activeRh = chatModel.remoteHostId()
      val recipients = chatModel.chats.value.filter { chat ->
        val ci = chat.chatInfo
        chat.remoteHostId == activeRh &&
          ci is ChatInfo.Direct &&
          !isExcludedAirProtocolChat(ci) &&
          ci.contact.active &&
          ci.contact.ready &&
          ci.contact.sndReady &&
          !ci.contact.chatDeleted &&
          !ci.chatDeleted &&
          ci.sendMsgEnabled
      }
      val safePreview = staticPreviewBase64.takeIf { it.isNotBlank() } ?: FALLBACK_JPEG_PREVIEW
      val msgContent = MsgContent.MCImage(
        text = "$AVATAR_GIF_TAG_PREFIX$avatarKey]",
        image = safePreview
      )
      recipients.forEach { chat ->
        if (!isChatReadyForApi(chatModel)) return@forEach
        try {
          val xftpFileName = "avatar_${System.currentTimeMillis()}_${chat.chatInfo.apiId}.gif"
          val appFile = File(getAppFilePath(xftpFileName))
          gifFile.copyTo(appFile, overwrite = true)

          val cryptoFile = if (chatModel.controller.appPrefs.privacyEncryptLocalFiles.get()) {
            val encFile = File(getAppFilePath("enc_${appFile.name}"))
            val args = encryptCryptoFile(appFile.absolutePath, encFile.absolutePath)
            appFile.delete()
            CryptoFile(encFile.name, args)
          } else {
            CryptoFile.plain(appFile.name)
          }

          val cInfo = chat.chatInfo
          val sent = chatModel.controller.apiSendMessages(
            rh = chat.remoteHostId,
            type = cInfo.chatType,
            id = cInfo.apiId,
            scope = cInfo.groupChatScope(),
            sendAsGroup = cInfo.sendAsGroup,
            live = false,
            ttl = null,
            sign = false,
            composedMessages = listOf(
              ComposedMessage(
                fileSource = cryptoFile,
                quotedItemId = null,
                msgContent = msgContent,
                mentions = emptyMap()
              )
            )
          )
          if (!sent.isNullOrEmpty()) {
            activeTransferChatIds.add(chat.id)
          } else {
            removeFile(cryptoFile.filePath)
          }
        } catch (e: Exception) {
          Log.e(TAG, "broadcastGifAvatar error: ${e.message}")
        }
      }
    }
  }

  fun broadcastGifAvatarDeletion(chatModel: ChatModel) {
    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      val activeRh = chatModel.remoteHostId()
      val recipients = chatModel.chats.value.filter { chat ->
        val ci = chat.chatInfo
        chat.remoteHostId == activeRh &&
          ci is ChatInfo.Direct &&
          !isExcludedAirProtocolChat(ci) &&
          ci.contact.active &&
          ci.contact.ready &&
          ci.sendMsgEnabled
      }
      recipients.forEach { chat ->
        sendTechnicalMessage(chatModel, chat, AVATAR_GIF_DELETE_TAG)
      }
    }
  }

  fun sharePortalEntry(chatModel: ChatModel, chatInfo: ChatInfo, entry: PortalMessageEntry) {
    if (chatInfo !is ChatInfo.Direct || isExcludedAirProtocolChat(chatInfo) || entry.chatId != chatInfo.id) return
    MessagePortalManager.markSharedByMe(chatInfo.id, entry)
    val encoded = MessagePortalManager.encodeSharedWirePayload(entry) ?: return
    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      val activeRh = chatModel.remoteHostId()
      val targetChat = chatModel.chats.value.firstOrNull { chat ->
        val ci = chat.chatInfo
        chat.remoteHostId == activeRh &&
          ci is ChatInfo.Direct &&
          !isExcludedAirProtocolChat(ci) &&
          ci.id == chatInfo.id &&
          ci.contact.active &&
          ci.sendMsgEnabled
      } ?: return@launch
      sendTechnicalMessage(chatModel, targetChat, "$PORTAL_SHARE_TAG_PREFIX$encoded]")
    }
  }

  fun unsharePortalEntry(chatModel: ChatModel, chatInfo: ChatInfo, shareId: String) {
    if (chatInfo !is ChatInfo.Direct || isExcludedAirProtocolChat(chatInfo)) return
    MessagePortalManager.unmarkSharedByMe(chatInfo.id, shareId)
    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      val activeRh = chatModel.remoteHostId()
      val targetChat = chatModel.chats.value.firstOrNull { chat ->
        val ci = chat.chatInfo
        chat.remoteHostId == activeRh &&
          ci is ChatInfo.Direct &&
          !isExcludedAirProtocolChat(ci) &&
          ci.id == chatInfo.id &&
          ci.contact.active &&
          ci.sendMsgEnabled
      } ?: return@launch
      sendTechnicalMessage(chatModel, targetChat, "$PORTAL_UNSHARE_TAG_PREFIX$shareId]")
    }
  }

  fun syncLocalNumberNow(chatModel: ChatModel) {
    scope.launch {
      syncLocalNumberPending(chatModel)
    }
  }

  private suspend fun syncLocalNumberPending(chatModel: ChatModel) = localNumberSyncMutex.withLock {
    if (!isChatReadyForApi(chatModel)) return@withLock
    val activeRh = chatModel.remoteHostId()
    val directChats = chatModel.chats.value.filter { chat ->
      val ci = chat.chatInfo
      chat.remoteHostId == activeRh &&
        ci is ChatInfo.Direct &&
        !isExcludedAirProtocolChat(ci) &&
        ci.contact.active &&
        ci.contact.ready &&
        !ci.contact.chatDeleted &&
        !ci.chatDeleted &&
        ci.sendMsgEnabled
    }
    if (directChats.isEmpty()) return@withLock

    val chatByContactId = HashMap<Long, Chat>(directChats.size)
    val targets = ArrayList<LocalNumberContactTarget>(directChats.size)
    for (chat in directChats) {
      val contact = (chat.chatInfo as? ChatInfo.Direct)?.contact ?: continue
      chatByContactId[contact.contactId] = chat
      targets.add(
        LocalNumberContactTarget(
          contactId = contact.contactId,
          displayName = contact.displayName,
          isVerified = contact.verified
        )
      )
    }

    val actions = LocalNumberManager.computePendingSyncActions(targets)
    for (action in actions) {
      if (!isChatReadyForApi(chatModel)) return@withLock
      val targetChat = chatByContactId[action.contactId] ?: continue
      if (sendTechnicalMessage(chatModel, targetChat, action.payload)) {
        LocalNumberManager.markSynced(action.contactId, action.targetStateSignature)
      }
    }
  }

  fun clearMySharedPortal(chatModel: ChatModel, chatInfo: ChatInfo) {
    if (chatInfo !is ChatInfo.Direct || isExcludedAirProtocolChat(chatInfo)) return
    MessagePortalManager.clearSharedByMeForChat(chatInfo.id)
    scope.launch {
      if (!isChatReadyForApi(chatModel)) return@launch
      val activeRh = chatModel.remoteHostId()
      val targetChat = chatModel.chats.value.firstOrNull { chat ->
        val ci = chat.chatInfo
        chat.remoteHostId == activeRh &&
          ci is ChatInfo.Direct &&
          !isExcludedAirProtocolChat(ci) &&
          ci.id == chatInfo.id &&
          ci.contact.active &&
          ci.sendMsgEnabled
      } ?: return@launch
      sendTechnicalMessage(chatModel, targetChat, PORTAL_CLEAR_TAG)
    }
  }
}
