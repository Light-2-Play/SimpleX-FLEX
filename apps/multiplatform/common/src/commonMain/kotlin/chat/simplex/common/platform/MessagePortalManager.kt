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
import java.io.File
import java.util.Base64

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

typealias PortalEntryList = List<PortalMessageEntry>
typealias PortalEntriesMap = Map<String, PortalEntryList>
typealias SharedPortalEntriesMap = Map<String, List<SharedPortalEntry>>

object MessagePortalManager {
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val portalJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val lock = Any()

  private val _entriesByChat = MutableStateFlow<PortalEntriesMap>(emptyMap())
  val entriesByChat: StateFlow<PortalEntriesMap> = _entriesByChat.asStateFlow()

  private val _sharedEntriesByChat = MutableStateFlow<SharedPortalEntriesMap>(emptyMap())
  val sharedEntriesByChat: StateFlow<SharedPortalEntriesMap> = _sharedEntriesByChat.asStateFlow()

  init {
    loadFromDisk()
    loadSharedFromDisk()
  }

  private fun storageFile(): File {
    val dir = File(getAppFilePath("message_portal"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "portal_entries.json")
  }

  private fun sharedStorageFile(): File {
    val dir = File(getAppFilePath("message_portal"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "shared_portal_entries.json")
  }

  private fun loadFromDisk() {
    try {
      val file = storageFile()
      if (!file.exists() || file.length() == 0L) return
      val loaded: PortalEntriesMap = portalJson.decodeFromString(file.readText())
      _entriesByChat.value = loaded
    } catch (e: Exception) {
      Log.e(TAG, "MessagePortalManager load error: ${e.message}")
    }
  }

  private fun loadSharedFromDisk() {
    try {
      val file = sharedStorageFile()
      if (!file.exists() || file.length() == 0L) return
      val loaded: SharedPortalEntriesMap = portalJson.decodeFromString(file.readText())
      _sharedEntriesByChat.value = loaded
    } catch (e: Exception) {
      Log.e(TAG, "MessagePortalManager load shared error: ${e.message}")
    }
  }

  private fun persistAsync(snapshot: PortalEntriesMap) {
    ioScope.launch {
      synchronized(lock) {
        try {
          val file = storageFile()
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

  private fun persistSharedAsync(snapshot: SharedPortalEntriesMap) {
    ioScope.launch {
      synchronized(lock) {
        try {
          val file = sharedStorageFile()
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

    val updated = synchronized(lock) {
      val currentMap = _entriesByChat.value.toMutableMap()
      val existing = currentMap[chatId].orEmpty().toMutableList()
      for (entry in newEntries) {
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
      immutable
    }
    persistAsync(updated)
  }

  fun removeEntry(chatId: String, entryId: String) {
    val updated = synchronized(lock) {
      val currentMap = _entriesByChat.value.toMutableMap()
      val list = currentMap[chatId].orEmpty().filterNot { it.id == entryId }
      if (list.isEmpty()) currentMap.remove(chatId) else currentMap[chatId] = list
      val immutable: PortalEntriesMap = currentMap.toMap()
      _entriesByChat.value = immutable
      immutable
    }
    persistAsync(updated)
  }

  fun clearChat(chatId: String) {
    val updated = synchronized(lock) {
      val currentMap = _entriesByChat.value.toMutableMap()
      currentMap.remove(chatId)
      val immutable: PortalEntriesMap = currentMap.toMap()
      _entriesByChat.value = immutable
      immutable
    }
    persistAsync(updated)
  }

  // =====================================================================
  // SHARED PORTAL (ИЗОЛИРОВАННО ПОД КОНКРЕТНЫЙ CHAT ID)
  // =====================================================================
  fun markSharedByMe(chatId: String, entry: PortalMessageEntry) {
    // Разрешаем шарить исключительно записи из этого же Portal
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

    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe && it.shareId == entry.id }.toMutableList()
      list.add(0, sharedItem)
      map[chatId] = list.sortedByDescending { it.sharedAtEpochMillis }
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
  }

  fun unmarkSharedByMe(chatId: String, shareId: String) {
    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe && it.shareId == shareId }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
  }

  fun clearSharedByMeForChat(chatId: String) {
    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { it.sharedByMe }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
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

    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { !it.sharedByMe && it.shareId == payload.shareId }.toMutableList()
      list.add(0, incoming)
      map[chatId] = list.sortedByDescending { it.sharedAtEpochMillis }
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
  }

  fun removeReceivedSharedEntry(chatId: String, shareId: String) {
    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filterNot { !it.sharedByMe && it.shareId == shareId }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
  }

  fun clearReceivedSharedForChat(chatId: String) {
    val updated = synchronized(lock) {
      val map = _sharedEntriesByChat.value.toMutableMap()
      val list = map[chatId].orEmpty().filter { it.sharedByMe }
      if (list.isEmpty()) map.remove(chatId) else map[chatId] = list
      val immutable = map.toMap()
      _sharedEntriesByChat.value = immutable
      immutable
    }
    persistSharedAsync(updated)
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
