package chat.simplex.common.platform

import chat.simplex.common.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
data class PortalMessageEntry(
  val id: String,
  val chatId: String,
  val chatItemId: Long,
  val senderName: String,
  val isSentByMe: Boolean,
  val text: String,
  val mediaLabel: String? = null,
  val sentAtEpochMillis: Long,
  val savedAtEpochMillis: Long
)

@Serializable
data class SharedPortalEntry(
  val id: String,
  val shareId: String,
  val chatId: String,
  val localChatItemId: Long? = null,
  val senderName: String,
  val sharedByMe: Boolean,
  val sharedByDisplayName: String,
  val text: String,
  val mediaLabel: String? = null,
  val sentAtEpochMillis: Long,
  val sharedAtEpochMillis: Long
)

@Serializable
data class SharedPortalWirePayload(
  val shareId: String,
  val senderName: String,
  val text: String,
  val mediaLabel: String? = null,
  val sentAt: Long
)

@Serializable
data class PortalSyncSnapshot(
  val revision: Long,
  val entriesByChat: PortalEntriesMap = emptyMap(),
  val sharedEntriesByChat: SharedPortalEntriesMap = emptyMap(),
  val deletedEntryIds: Map<String, Long> = emptyMap(),
  val deletedSharedIds: Map<String, Long> = emptyMap(),
  val clearedChatsAt: Map<String, Long> = emptyMap(),
)

typealias PortalEntryList = List<PortalMessageEntry>
typealias PortalEntriesMap = Map<String, PortalEntryList>
typealias SharedPortalEntriesMap = Map<String, List<SharedPortalEntry>>

object MessagePortalManager {
  private const val TOMBSTONE_TTL_MS = 30L * 24L * 3600_000L

  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val portalJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val lock = Any()

  @Volatile private var activeScopeRemoteHostId: Long? = null
  @Volatile private var localRevision: Long = 0L
  @Volatile private var dirtyVersion: Long = 0L

  private val deletedEntryIds = mutableMapOf<String, Long>()
  private val deletedSharedIds = mutableMapOf<String, Long>()
  private val clearedChatsAt = mutableMapOf<String, Long>()

  private val _entriesByChat = MutableStateFlow<PortalEntriesMap>(emptyMap())
  val entriesByChat: StateFlow<PortalEntriesMap> = _entriesByChat.asStateFlow()

  private val _sharedEntriesByChat = MutableStateFlow<SharedPortalEntriesMap>(emptyMap())
  val sharedEntriesByChat: StateFlow<SharedPortalEntriesMap> = _sharedEntriesByChat.asStateFlow()

  init {
    loadScopeFromDiskLocked(null)
  }

  fun currentScopeRemoteHostId(): Long? = activeScopeRemoteHostId
  fun currentDirtyVersion(): Long = dirtyVersion
  fun hasAnyData(): Boolean = _entriesByChat.value.isNotEmpty() || _sharedEntriesByChat.value.isNotEmpty()

  fun switchScope(remoteHostId: Long?): Boolean {
    synchronized(lock) {
      if (activeScopeRemoteHostId == remoteHostId) return false
      activeScopeRemoteHostId = remoteHostId
      deletedEntryIds.clear()
      deletedSharedIds.clear()
      clearedChatsAt.clear()
      _entriesByChat.value = emptyMap()
      _sharedEntriesByChat.value = emptyMap()
      localRevision = 0L
      loadScopeFromDiskLocked(remoteHostId)
      return true
    }
  }

  private fun storageDir(): File {
    val dir = File(getAppFilePath("message_portal"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun scopePrefix(rhId: Long?): String = if (rhId == null) "" else "remote_${rhId}_"

  private fun storageFile(rhId: Long? = activeScopeRemoteHostId): File =
    File(storageDir(), "${scopePrefix(rhId)}portal_entries.json")

  private fun sharedStorageFile(rhId: Long? = activeScopeRemoteHostId): File =
    File(storageDir(), "${scopePrefix(rhId)}shared_portal_entries.json")

  private fun loadScopeFromDiskLocked(rhId: Long?) {
    try {
      val file = storageFile(rhId)
      if (file.exists() && file.length() > 0L) {
        val loaded: PortalEntriesMap = portalJson.decodeFromString(file.readText())
        _entriesByChat.value = loaded
        val maxSaved = loaded.values.flatten().maxOfOrNull { it.savedAtEpochMillis } ?: 0L
        if (maxSaved > localRevision) localRevision = maxSaved
      }
    } catch (e: Exception) {
      Log.e(TAG, "MessagePortalManager load error: ${e.message}")
    }
    try {
      val file = sharedStorageFile(rhId)
      if (file.exists() && file.length() > 0L) {
        val loaded: SharedPortalEntriesMap = portalJson.decodeFromString(file.readText())
        _sharedEntriesByChat.value = loaded
        val maxShared = loaded.values.flatten().maxOfOrNull { it.sharedAtEpochMillis } ?: 0L
        if (maxShared > localRevision) localRevision = maxShared
      }
    } catch (e: Exception) {
      Log.e(TAG, "MessagePortalManager load shared error: ${e.message}")
    }
  }

  private fun persistAsync(snapshot: PortalEntriesMap, rhId: Long? = activeScopeRemoteHostId) {
    ioScope.launch {
      synchronized(lock) {
        try {
          val file = storageFile(rhId)
          val tmp = File(file.parentFile, "${file.name}.tmp")
          tmp.writeText(portalJson.encodeToString(snapshot))
          if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
          }
        } catch (e: Exception) {
          Log.e(TAG, "MessagePortalManager save error: ${e.message}")
        }
      }
    }
  }

  private fun persistSharedAsync(snapshot: SharedPortalEntriesMap, rhId: Long? = activeScopeRemoteHostId) {
    ioScope.launch {
      synchronized(lock) {
        try {
          val file = sharedStorageFile(rhId)
          val tmp = File(file.parentFile, "${file.name}.tmp")
          tmp.writeText(portalJson.encodeToString(snapshot))
          if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
          }
        } catch (e: Exception) {
          Log.e(TAG, "MessagePortalManager save shared error: ${e.message}")
        }
      }
    }
  }

  private fun bumpLocalMutationLocked(now: Long = System.currentTimeMillis()) {
    localRevision = maxOf(localRevision + 1L, now)
    dirtyVersion++
  }

  private fun pruneOldTombstonesLocked(now: Long) {
    val cutoff = now - TOMBSTONE_TTL_MS
    deletedEntryIds.entries.removeAll { it.value < cutoff }
    deletedSharedIds.entries.removeAll { it.value < cutoff }
    clearedChatsAt.entries.removeAll { it.value < cutoff }
  }

  fun exportSyncSnapshot(): PortalSyncSnapshot = synchronized(lock) {
    val now = System.currentTimeMillis()
    pruneOldTombstonesLocked(now)
    PortalSyncSnapshot(
      revision = localRevision.takeIf { it > 0L } ?: now,
      entriesByChat = _entriesByChat.value,
      sharedEntriesByChat = _sharedEntriesByChat.value,
      deletedEntryIds = deletedEntryIds.toMap(),
      deletedSharedIds = deletedSharedIds.toMap(),
      clearedChatsAt = clearedChatsAt.toMap(),
    )
  }

  fun encodeSyncSnapshotCompressed(snapshot: PortalSyncSnapshot): String? {
    return try {
      val jsonBytes = portalJson.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
      val baos = ByteArrayOutputStream()
      GZIPOutputStream(baos).use { it.write(jsonBytes) }
      Base64.getUrlEncoder().withoutPadding().encodeToString(baos.toByteArray())
    } catch (e: Exception) {
      Log.e(TAG, "encodeSyncSnapshotCompressed error: ${e.message}")
      null
    }
  }

  fun decodeSyncSnapshotCompressed(encoded: String): PortalSyncSnapshot? {
    return try {
      val gzBytes = Base64.getUrlDecoder().decode(encoded.trim())
      val jsonText = GZIPInputStream(ByteArrayInputStream(gzBytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
      portalJson.decodeFromString<PortalSyncSnapshot>(jsonText)
    } catch (e: Exception) {
      Log.e(TAG, "decodeSyncSnapshotCompressed error: ${e.message}")
      null
    }
  }

  /**
   * Аккуратно сливает снимок Portal с другого устройства (Use with Desktop <-> Phone),
   * не теряя локальные записи и учитывая удаления.
   * Возвращает true, если после слияния на этом устройстве есть данные, которых не было в снимке.
   */
  fun mergeRemoteSnapshot(remote: PortalSyncSnapshot): Boolean {
    val (newEntries, newShared, changedEntries, changedShared, needsPushBack, rhId) = synchronized(lock) {
      val now = System.currentTimeMillis()
      val rh = activeScopeRemoteHostId

      // 1. Объединяем метки удалений (берём максимальное время)
      remote.deletedEntryIds.forEach { (id, ts) ->
        val prev = deletedEntryIds[id] ?: 0L
        if (ts > prev) deletedEntryIds[id] = ts
      }
      remote.deletedSharedIds.forEach { (id, ts) ->
        val prev = deletedSharedIds[id] ?: 0L
        if (ts > prev) deletedSharedIds[id] = ts
      }
      remote.clearedChatsAt.forEach { (chatId, ts) ->
        val prev = clearedChatsAt[chatId] ?: 0L
        if (ts > prev) clearedChatsAt[chatId] = ts
      }
      pruneOldTombstonesLocked(now)

      // 2. Сливаем личный Portal
      val mergedEntriesMap = mutableMapOf<String, PortalEntryList>()
      val allEntryChatIds = _entriesByChat.value.keys + remote.entriesByChat.keys
      for (chatId in allEntryChatIds) {
        val byId = LinkedHashMap<String, PortalMessageEntry>()
        val chatClearedTs = clearedChatsAt[chatId] ?: 0L

        fun consider(e: PortalMessageEntry) {
          val delTs = deletedEntryIds[e.id] ?: 0L
          if (delTs >= e.savedAtEpochMillis || chatClearedTs >= e.savedAtEpochMillis) return
          val cur = byId[e.id]
          if (cur == null || e.savedAtEpochMillis > cur.savedAtEpochMillis) {
            byId[e.id] = e
          }
        }
        _entriesByChat.value[chatId].orEmpty().forEach(::consider)
        remote.entriesByChat[chatId].orEmpty().forEach(::consider)

        if (byId.isNotEmpty()) {
          mergedEntriesMap[chatId] = byId.values.sortedByDescending { it.savedAtEpochMillis }
        }
      }

      // 3. Сливаем Shared Portal
      val mergedSharedMap = mutableMapOf<String, List<SharedPortalEntry>>()
      val allSharedChatIds = _sharedEntriesByChat.value.keys + remote.sharedEntriesByChat.keys
      for (chatId in allSharedChatIds) {
        val byId = LinkedHashMap<String, SharedPortalEntry>()
        fun considerShared(e: SharedPortalEntry) {
          val delTs = deletedSharedIds[e.id] ?: 0L
          if (delTs >= e.sharedAtEpochMillis) return
          val cur = byId[e.id]
          if (cur == null || e.sharedAtEpochMillis > cur.sharedAtEpochMillis) {
            byId[e.id] = e
          }
        }
        _sharedEntriesByChat.value[chatId].orEmpty().forEach(::considerShared)
        remote.sharedEntriesByChat[chatId].orEmpty().forEach(::considerShared)

        if (byId.isNotEmpty()) {
          mergedSharedMap[chatId] = byId.values.sortedByDescending { it.sharedAtEpochMillis }
        }
      }

      val entriesImmutable: PortalEntriesMap = mergedEntriesMap.toMap()
      val sharedImmutable: SharedPortalEntriesMap = mergedSharedMap.toMap()
      val entriesChanged = entriesImmutable != _entriesByChat.value
      val sharedChanged = sharedImmutable != _sharedEntriesByChat.value

      if (entriesChanged) _entriesByChat.value = entriesImmutable
      if (sharedChanged) _sharedEntriesByChat.value = sharedImmutable
      if (remote.revision > localRevision) localRevision = remote.revision

      val pushBack = entriesImmutable != remote.entriesByChat || sharedImmutable != remote.sharedEntriesByChat
      if (pushBack) {
        bumpLocalMutationLocked(now)
      }

      MergeOutcome(entriesImmutable, sharedImmutable, entriesChanged, sharedChanged, pushBack, rh)
    }

    if (changedEntries) persistAsync(newEntries, rhId)
    if (changedShared) persistSharedAsync(newShared, rhId)
    return needsPushBack
  }

  private data class MergeOutcome(
    val entries: PortalEntriesMap,
    val shared: SharedPortalEntriesMap,
    val changedEntries: Boolean,
    val changedShared: Boolean,
    val needsPushBack: Boolean,
    val rhId: Long?
  )

  fun saveMessages(chatInfo: ChatInfo, items: List<ChatItem>) {
    if (items.isEmpty()) return
    val chatId = chatInfo.id
    val now = System.currentTimeMillis()
    val myName = chatModel.currentUser.value?.profile?.displayName?.trim()?.ifEmpty { "You" } ?: "You"

    val newEntries = items.mapNotNull { item ->
      val mediaLabel = extractMediaLabel(item)
      val rawText = item.content.text.trim()
      if (rawText.isEmpty() && mediaLabel == null) return@mapNotNull null

      val senderName = when (val dir = item.chatDir) {
        is CIDirection.GroupRcv -> dir.groupMember.displayName
        is CIDirection.ChannelRcv -> chatInfo.displayName
        else -> if (dir.sent) myName else chatInfo.displayName
      }

      val sentMillis = item.meta.itemTs.toEpochMilliseconds().takeIf { it > 0L }
        ?: item.meta.createdAt.toEpochMilliseconds().takeIf { it > 0L }
        ?: now

      PortalMessageEntry(
        id = "${chatId}_${item.id}",
        chatId = chatId,
        chatItemId = item.id,
        senderName = senderName,
        isSentByMe = item.chatDir.sent,
        text = rawText,
        mediaLabel = mediaLabel,
        sentAtEpochMillis = sentMillis,
        savedAtEpochMillis = now
      )
    }

    if (newEntries.isEmpty()) return

    val (updated, rhId) = synchronized(lock) {
      val currentMap = _entriesByChat.value.toMutableMap()
      val existing = currentMap[chatId].orEmpty().toMutableList()
      for (entry in newEntries) {
        deletedEntryIds.remove(entry.id)
        val idx = existing.indexOfFirst { it.chatItemId == entry.chatItemId }
        if (idx >= 0) {
          existing[idx] = entry
        } else {
          existing.add(0, entry)
        }
      }
      currentMap[chatId] = existing.sortedByDescending { it.savedAtEpochMillis }
      val immutable: PortalEntriesMap = currentMap.toMap()
      _entriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistAsync(updated, rhId)
  }

  fun removeEntry(chatId: String, entryId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      deletedEntryIds[entryId] = now
      val currentMap = _entriesByChat.value.toMutableMap()
      val list = currentMap[chatId].orEmpty().filterNot { it.id == entryId }
      if (list.isEmpty()) currentMap.remove(chatId) else currentMap[chatId] = list
      val immutable: PortalEntriesMap = currentMap.toMap()
      _entriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistAsync(updated, rhId)
  }

  fun clearChat(chatId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      clearedChatsAt[chatId] = now
      _entriesByChat.value[chatId].orEmpty().forEach { deletedEntryIds[it.id] = now }
      val currentMap = _entriesByChat.value.toMutableMap()
      currentMap.remove(chatId)
      val immutable: PortalEntriesMap = currentMap.toMap()
      _entriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistAsync(updated, rhId)
  }

  // =====================================================================
  // SHARED PORTAL (ИЗОЛИРОВАННО ПОД КОНКРЕТНЫЙ CHAT ID)
  // =====================================================================
  fun markSharedByMe(chatId: String, entry: PortalMessageEntry) {
    if (entry.chatId != chatId) return
    val myName = chatModel.currentUser.value?.profile?.displayName?.trim()?.ifEmpty { "You" } ?: "You"
    val now = System.currentTimeMillis()
    val sharedItem = SharedPortalEntry(
      id = "out_${chatId}_${entry.id}",
      shareId = entry.id,
      chatId = chatId,
      localChatItemId = entry.chatItemId,
      senderName = entry.senderName,
      sharedByMe = true,
      sharedByDisplayName = myName,
      text = entry.text,
      mediaLabel = entry.mediaLabel,
      sentAtEpochMillis = entry.sentAtEpochMillis,
      sharedAtEpochMillis = now
    )

    val (updated, rhId) = synchronized(lock) {
      deletedSharedIds.remove(sharedItem.id)
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe && it.shareId == entry.id }.toMutableList()
      list.add(0, sharedItem)
      map[chatId] = list.sortedByDescending { it.sharedAtEpochMillis }
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun unmarkSharedByMe(chatId: String, shareId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      map[chatId].orEmpty().filter { it.sharedByMe && it.shareId == shareId }.forEach {
        deletedSharedIds[it.id] = now
      }
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe && it.shareId == shareId }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun clearSharedByMeForChat(chatId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      map[chatId].orEmpty().filter { it.sharedByMe }.forEach {
        deletedSharedIds[it.id] = now
      }
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun receiveSharedEntry(
    chatId: String,
    contactDisplayName: String,
    payload: SharedPortalWirePayload
  ) {
    if (payload.shareId.isBlank()) return
    val now = System.currentTimeMillis()
    val incoming = SharedPortalEntry(
      id = "in_${chatId}_${payload.shareId}",
      shareId = payload.shareId,
      chatId = chatId,
      localChatItemId = null,
      senderName = payload.senderName.ifBlank { contactDisplayName },
      sharedByMe = false,
      sharedByDisplayName = contactDisplayName,
      text = payload.text,
      mediaLabel = payload.mediaLabel,
      sentAtEpochMillis = payload.sentAt.takeIf { it > 0L } ?: now,
      sharedAtEpochMillis = now
    )

    val (updated, rhId) = synchronized(lock) {
      deletedSharedIds.remove(incoming.id)
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { !it.sharedByMe && it.shareId == payload.shareId }.toMutableList()
      list.add(0, incoming)
      map[chatId] = list.sortedByDescending { it.sharedAtEpochMillis }
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun removeReceivedSharedEntry(chatId: String, shareId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      map[chatId].orEmpty().filter { !it.sharedByMe && it.shareId == shareId }.forEach {
        deletedSharedIds[it.id] = now
      }
      val list = map[chatId].orEmpty().filterNot { !it.sharedByMe && it.shareId == shareId }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun clearReceivedSharedForChat(chatId: String) {
    val now = System.currentTimeMillis()
    val (updated, rhId) = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      map[chatId].orEmpty().filter { !it.sharedByMe }.forEach {
        deletedSharedIds[it.id] = now
      }
      val list = map[chatId].orEmpty().filter { it.sharedByMe }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      bumpLocalMutationLocked(now)
      immutable to activeScopeRemoteHostId
    }
    persistSharedAsync(updated, rhId)
  }

  fun encodeSharedWirePayload(entry: PortalMessageEntry): String? {
    return try {
      val payload = SharedPortalWirePayload(
        shareId = entry.id,
        senderName = entry.senderName.take(80),
        text = entry.text.take(3000),
        mediaLabel = entry.mediaLabel?.take(120),
        sentAt = entry.sentAtEpochMillis
      )
      val jsonBytes = portalJson.encodeToString(payload).toByteArray(Charsets.UTF_8)
      Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes)
    } catch (e: Exception) {
      Log.e(TAG, "encodeSharedWirePayload error: ${e.message}")
      null
    }
  }

  fun decodeSharedWirePayload(encoded: String): SharedPortalWirePayload? {
    return try {
      val raw = Base64.getUrlDecoder().decode(encoded.trim())
      portalJson.decodeFromString(String(raw, Charsets.UTF_8))
    } catch (e: Exception) {
      Log.e(TAG, "decodeSharedWirePayload error: ${e.message}")
      null
    }
  }

  fun extractMediaLabel(item: ChatItem): String? {
    return when (item.content.msgContent) {
      is MsgContent.MCImage -> "Photo"
      is MsgContent.MCVideo -> "Video"
      is MsgContent.MCVoice -> "Voice message"
      is MsgContent.MCFile -> {
        val name = item.file?.fileName
        if (name != null && InAppMusicPlayer.isAudioMusicFile(name)) "Audio • $name"
        else if (!name.isNullOrBlank()) "File • $name"
        else "File"
      }
      is MsgContent.MCLink -> "Link"
      is MsgContent.MCChat -> "Chat link"
      else -> null
    }
  }
}

fun formatPortalDateHeader(epochMillis: Long): String {
  return try {
    val ldt = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    val monthName = when (ldt.monthNumber) {
      1 -> "Jan"
      2 -> "Feb"
      3 -> "Mar"
      4 -> "Apr"
      5 -> "May"
      6 -> "Jun"
      7 -> "Jul"
      8 -> "Aug"
      9 -> "Sep"
      10 -> "Oct"
      11 -> "Nov"
      else -> "Dec"
    }
    String.format("%02d %s %04d", ldt.dayOfMonth, monthName, ldt.year)
  } catch (_: Exception) {
    ""
  }
}

fun formatPortalDateTime(epochMillis: Long): String {
  return try {
    val ldt = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    String.format("%02d.%02d.%04d • %02d:%02d", ldt.dayOfMonth, ldt.monthNumber, ldt.year, ldt.hour, ldt.minute)
  } catch (_: Exception) {
    ""
  }
}
