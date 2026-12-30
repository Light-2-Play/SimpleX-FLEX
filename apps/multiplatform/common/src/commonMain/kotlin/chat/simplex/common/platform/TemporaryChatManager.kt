package chat.simplex.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import chat.simplex.common.model.*
import chat.simplex.common.views.chat.group.showProhibitedToInviteIncognitoAlertDialog
import chat.simplex.common.views.chatlist.openGroupChat
import chat.simplex.common.views.chatlist.setGroupMembers
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import java.io.File

data class TemporaryChatRecord(
  val chatId: String,
  val remoteHostId: Long?,
  val lastActivityMs: Long,
  val ttlMs: Long = TemporaryChatManager.DEFAULT_TTL_MS,
)

object TemporaryChatManager {
  const val DEFAULT_TTL_MS: Long = 60L * 60L * 1000L // 60 минут
  const val TEMP_MARKER: String = "[FLEX-TEMP:60m]"
  private const val CHECK_INTERVAL_MS: Long = 10_000L
  private const val FILE_NAME: String = "flex_temp_chats.txt"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val lock = Any()
  private val recordsMap = mutableStateMapOf<String, TemporaryChatRecord>()
  private val deletingIds = mutableSetOf<String>()

  private var observerJob: Job? = null
  private var loadedFromDisk = false
  private var observerStartedAtMs = 0L

  val isCreating = mutableStateOf(false)
  private val version = mutableIntStateOf(0)

  private fun isChatReadyForApi(model: ChatModel): Boolean =
    model.chatRunning.value == true && model.controller.hasChatCtrl()

  fun startBackgroundObserver(model: ChatModel) {
    ensureLoaded()
    if (observerJob?.isActive == true) return
    observerStartedAtMs = nowMs()
    observerJob = scope.launch {
      while (isActive) {
        runCatching {
          tick(model)
        }
        delay(CHECK_INTERVAL_MS)
      }
    }
  }

  fun isTemporaryChat(chatInfo: ChatInfo?): Boolean {
    if (chatInfo !is ChatInfo.Group) return false
    @Suppress("UNUSED_VARIABLE")
    val sync = version.intValue
    return recordsMap.containsKey(chatInfo.id) || hasMarker(chatInfo)
  }

  fun remainingMs(chatInfo: ChatInfo?): Long? {
    if (chatInfo !is ChatInfo.Group) return null
    @Suppress("UNUSED_VARIABLE")
    val sync = version.intValue
    val rec = recordsMap[chatInfo.id] ?: if (hasMarker(chatInfo)) {
      val baseMs = maxOf(chatInfo.chatTs.toEpochMilliseconds(), nowMs())
      TemporaryChatRecord(
        chatId = chatInfo.id,
        remoteHostId = null,
        lastActivityMs = baseMs,
        ttlMs = DEFAULT_TTL_MS
      )
    } else {
      return null
    }
    return (rec.lastActivityMs + rec.ttlMs - nowMs()).coerceAtLeast(0L)
  }

  fun createTemporaryChat(
    model: ChatModel,
    rhId: Long?,
    contact: Contact,
  ) {
    if (isCreating.value || !isChatReadyForApi(model)) return
    if (contact.contactConnIncognito) {
      showProhibitedToInviteIncognitoAlertDialog()
      return
    }
    isCreating.value = true

    withLongRunningApi(slow = 120_000) {
      try {
        val rawNick = contact.chatViewName.trim().ifEmpty { "Chat" }
        val cleanNick = rawNick
          .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
          .trim('_', '-')
          .take(18)

        val baseHandle = if (cleanNick.isNotEmpty()) "TempChat_$cleanNick" else "TempChat"

        val existingNames = model.chats.value
          .asSequence()
          .mapNotNull { (it.chatInfo as? ChatInfo.Group)?.groupInfo }
          .flatMap {
            sequenceOf(
              it.localDisplayName.lowercase(),
              it.groupProfile.displayName.lowercase()
            )
          }
          .toSet()

        var groupDisplayName = baseHandle
        var counter = 2
        while (groupDisplayName.lowercase() in existingNames) {
          groupDisplayName = "${baseHandle}_$counter"
          counter++
        }

        val groupProfile = GroupProfile(
          displayName = groupDisplayName,
          fullName = "",
          shortDescr = null,
          image = null,
          groupPreferences = GroupPreferences(history = GroupPreference(GroupFeatureEnabled.ON))
        )

        val groupInfo = model.controller.apiNewGroup(rhId, false, groupProfile)
        if (groupInfo == null) {
          Log.e(TAG, "TemporaryChatManager: apiNewGroup returned null for $groupDisplayName")
          return@withLongRunningApi
        }

        val member = model.controller.apiAddMember(
          rhId,
          groupInfo.groupId,
          contact.contactId,
          GroupMemberRole.Member
        )

        val now = nowMs()
        registerOrUpdateRecord(
          TemporaryChatRecord(
            chatId = groupInfo.id,
            remoteHostId = rhId,
            lastActivityMs = now,
            ttlMs = DEFAULT_TTL_MS
          )
        )

        withContext(Dispatchers.Main) {
          model.chatsContext.updateGroup(rhId = rhId, groupInfo)
          if (member != null) {
            model.chatsContext.upsertGroupMember(rhId, groupInfo, member)
          }
          openGroupChat(rhId, groupInfo.groupId)
        }
        setGroupMembers(rhId, groupInfo, model)
      } finally {
        withContext(Dispatchers.Main) {
          isCreating.value = false
        }
      }
    }
  }

  fun syncOpenChatActivity(chatInfo: ChatInfo?, items: List<ChatItem>) {
    if (chatInfo !is ChatInfo.Group) return
    ensureLoaded()
    val tracked = recordsMap[chatInfo.id]
    if (tracked == null && !hasMarker(chatInfo)) return

    val chatTsMs = chatInfo.chatTs.toEpochMilliseconds()
    val latestItemMs = items.lastOrNull()?.meta?.itemTs?.toEpochMilliseconds() ?: 0L
    val latestActivityMs = maxOf(chatTsMs, latestItemMs)

    if (tracked == null) {
      registerOrUpdateRecord(
        TemporaryChatRecord(
          chatId = chatInfo.id,
          remoteHostId = chatModel.getChat(chatInfo.id)?.remoteHostId,
          lastActivityMs = maxOf(latestActivityMs, nowMs()),
          ttlMs = DEFAULT_TTL_MS
        )
      )
    } else if (latestActivityMs > tracked.lastActivityMs) {
      registerOrUpdateRecord(tracked.copy(lastActivityMs = latestActivityMs))
    }
  }

  fun resetTimer(chatInfo: ChatInfo) {
    if (chatInfo !is ChatInfo.Group) return
    ensureLoaded()
    val existing = recordsMap[chatInfo.id]
    val rhId = existing?.remoteHostId ?: chatModel.getChat(chatInfo.id)?.remoteHostId
    registerOrUpdateRecord(
      TemporaryChatRecord(
        chatId = chatInfo.id,
        remoteHostId = rhId,
        lastActivityMs = nowMs(),
        ttlMs = DEFAULT_TTL_MS
      )
    )
    showToast("Temporary chat timer reset to 60m")
  }

  fun confirmAndDeleteNow(model: ChatModel, chatInfo: ChatInfo) {
    if (chatInfo !is ChatInfo.Group) return
    AlertManager.shared.showAlertDialog(
      title = "Delete Temporary Chat?",
      text = "${chatInfo.displayName}\n\nThis temporary chat will be permanently deleted now.",
      confirmText = "Delete",
      destructive = true,
      onConfirm = {
        scope.launch {
          val chat = model.chats.value.firstOrNull { it.id == chatInfo.id }
          if (chat != null) {
            deleteTemporaryChat(model, chat)
          } else {
            removeRecord(chatInfo.id)
          }
        }
      }
    )
  }

  private suspend fun tick(model: ChatModel) {
    if (!isChatReadyForApi(model)) return
    ensureLoaded()
    val chats = model.chats.value
    val now = nowMs()
    val existingChatIds = HashSet<String>(chats.size)

    for (chat in chats) {
      if (!isChatReadyForApi(model)) return
      existingChatIds.add(chat.id)
      val cInfo = chat.chatInfo
      if (cInfo !is ChatInfo.Group) continue

      val tracked = recordsMap[chat.id]
      val marked = hasMarker(cInfo)
      if (tracked == null && !marked) continue

      val chatTsMs = cInfo.chatTs.toEpochMilliseconds()
      val lastItemMs = chat.chatItems.lastOrNull()?.meta?.itemTs?.toEpochMilliseconds() ?: 0L
      val openLastItemMs = if (model.chatId.value == chat.id) {
        model.chatsContext.chatItems.value.lastOrNull()?.meta?.itemTs?.toEpochMilliseconds() ?: 0L
      } else {
        0L
      }
      val observedActivityMs = maxOf(chatTsMs, lastItemMs, openLastItemMs)

      val currentRecord = if (tracked == null) {
        // Впервые увидели временный чат (например, нас пригласил собеседник)
        val initialMs = if (observedActivityMs > 0L) observedActivityMs else now
        val rec = TemporaryChatRecord(
          chatId = chat.id,
          remoteHostId = chat.remoteHostId,
          lastActivityMs = initialMs,
          ttlMs = DEFAULT_TTL_MS
        )
        registerOrUpdateRecord(rec)
        rec
      } else if (observedActivityMs > tracked.lastActivityMs) {
        val updated = tracked.copy(
          remoteHostId = chat.remoteHostId,
          lastActivityMs = observedActivityMs
        )
        registerOrUpdateRecord(updated)
        updated
      } else {
        tracked
      }

      if (now - currentRecord.lastActivityMs >= currentRecord.ttlMs) {
        if (!isChatReadyForApi(model)) return
        deleteTemporaryChat(model, chat)
      }
    }

    // Удаляем осиротевшие записи, только когда список чатов уже точно загружен
    if (chats.isNotEmpty() && now - observerStartedAtMs > 15_000L) {
      val staleIds = synchronized(lock) {
        recordsMap.keys.filter { it !in existingChatIds }
      }
      if (staleIds.isNotEmpty()) {
        staleIds.forEach { removeRecord(it) }
      }
    }
  }

  private suspend fun deleteTemporaryChat(model: ChatModel, chat: Chat) {
    if (!isChatReadyForApi(model)) return
    val chatInfo = chat.chatInfo as? ChatInfo.Group ?: return
    val groupInfo = chatInfo.groupInfo
    val canProceed = synchronized(lock) {
      if (deletingIds.contains(chatInfo.id)) {
        false
      } else {
        deletingIds.add(chatInfo.id)
        true
      }
    }
    if (!canProceed) return

    try {
      // Если мы не владелец и всё ещё состоим в группе — сначала выходим, чтобы можно было удалить локально
      if (!groupInfo.isOwner && !groupInfo.canDelete && groupInfo.membership.memberCurrent) {
        if (!isChatReadyForApi(model)) return
        runCatching {
          model.controller.leaveGroup(chat.remoteHostId, groupInfo.groupId)
        }
        delay(500L)
      }

      if (!isChatReadyForApi(model)) return
      val deleted = runCatching {
        model.controller.apiDeleteChat(chat.remoteHostId, chatInfo.chatType, chatInfo.apiId)
      }.getOrDefault(false)

      if (deleted) {
        removeRecord(chatInfo.id)
        withContext(Dispatchers.Main) {
          model.chatsContext.removeChat(chat.remoteHostId, chatInfo.id)
          if (model.chatId.value == chatInfo.id) {
            model.chatId.value = null
            ModalManager.end.closeModals()
          }
          ntfManager.cancelNotificationsForChat(chatInfo.id)
        }
      }
    } finally {
      synchronized(lock) {
        deletingIds.remove(chatInfo.id)
      }
    }
  }

  private fun hasMarker(chatInfo: ChatInfo.Group): Boolean {
    val profileName = chatInfo.groupInfo.groupProfile.displayName
    val localName = chatInfo.groupInfo.localDisplayName
    val fullName = chatInfo.fullName.ifEmpty { chatInfo.groupInfo.groupProfile.fullName }
    val shortDescr = chatInfo.shortDescr ?: chatInfo.groupInfo.groupProfile.shortDescr
    return profileName.startsWith("TempChat_", ignoreCase = true) ||
      localName.startsWith("TempChat_", ignoreCase = true) ||
      fullName.contains(TEMP_MARKER, ignoreCase = true) ||
      shortDescr?.contains(TEMP_MARKER, ignoreCase = true) == true
  }

  private fun registerOrUpdateRecord(record: TemporaryChatRecord) {
    synchronized(lock) {
      recordsMap[record.chatId] = record
      persistLocked()
    }
    version.intValue++
  }

  private fun removeRecord(chatId: String) {
    val changed = synchronized(lock) {
      val removed = recordsMap.remove(chatId) != null
      if (removed) persistLocked()
      removed
    }
    if (changed) {
      version.intValue++
    }
  }

  private fun getStorageFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, FILE_NAME)
  }

  private fun ensureLoaded() {
    if (loadedFromDisk) return
    synchronized(lock) {
      if (loadedFromDisk) return
      loadedFromDisk = true
      runCatching {
        val file = getStorageFile()
        if (!file.exists()) return
        file.readLines().forEach { line ->
          val parts = line.split('|')
          if (parts.size >= 4) {
            val chatId = parts[0]
            val rhId = parts[1].toLongOrNull()
            val lastMs = parts[2].toLongOrNull() ?: return@forEach
            val ttlMs = parts[3].toLongOrNull() ?: DEFAULT_TTL_MS
            if (chatId.isNotBlank()) {
              recordsMap[chatId] = TemporaryChatRecord(chatId, rhId, lastMs, ttlMs)
            }
          }
        }
      }
    }
    version.intValue++
  }

  private fun persistLocked() {
    runCatching {
      val content = recordsMap.values.joinToString("\n") { rec ->
        "${rec.chatId}|${rec.remoteHostId ?: ""}|${rec.lastActivityMs}|${rec.ttlMs}"
      }
      getStorageFile().writeText(content)
    }
  }

  private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

  fun formatCountdown(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val mm = mins.toString().padStart(2, '0')
    val ss = secs.toString().padStart(2, '0')
    return "$mm:$ss"
  }
}

@Composable
fun rememberTemporaryChatRemainingMs(chatInfo: ChatInfo?): State<Long?> {
  val state = remember(chatInfo?.id) {
    mutableStateOf(TemporaryChatManager.remainingMs(chatInfo))
  }
  val isTemp = TemporaryChatManager.isTemporaryChat(chatInfo)
  LaunchedEffect(chatInfo?.id, isTemp) {
    if (!isTemp) {
      state.value = null
      return@LaunchedEffect
    }
    while (true) {
      state.value = TemporaryChatManager.remainingMs(chatInfo)
      delay(1000L)
    }
  }
  return state
}

@Composable
fun rememberTempTimerPainter(): Painter {
  val vector = remember {
    ImageVector.Builder(
      name = "TempChatTimer",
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
        // Верхняя кнопка секундомера
        moveTo(9.5f, 3f)
        lineTo(14.5f, 3f)
        moveTo(12f, 3f)
        lineTo(12f, 5.5f)
        // Круг циферблата
        moveTo(12f, 6f)
        curveTo(16.14f, 6f, 19.5f, 9.36f, 19.5f, 13.5f)
        curveTo(19.5f, 17.64f, 16.14f, 21f, 12f, 21f)
        curveTo(7.86f, 21f, 4.5f, 17.64f, 4.5f, 13.5f)
        curveTo(4.5f, 9.36f, 7.86f, 6f, 12f, 6f)
        // Стрелка таймера
        moveTo(12f, 9.5f)
        lineTo(12f, 13.5f)
        lineTo(15f, 15.2f)
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}
