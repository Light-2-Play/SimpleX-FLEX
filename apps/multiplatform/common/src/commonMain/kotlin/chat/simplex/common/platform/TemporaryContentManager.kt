package chat.simplex.common.platform

import chat.simplex.common.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

enum class TemporaryMediaType {
  PHOTO, VIDEO
}

enum class TemporaryDuration(val hours: Float, val label: String) {
  MINS_30(0.5f, "30m"),
  HOURS_1(1f, "1h"),
  HOURS_6(6f, "6h"),
  HOURS_12(12f, "12h"),
  HOURS_16(16f, "16h"),
  HOURS_24(24f, "24h");
}

enum class TemporaryAudience(val label: String) {
  VERIFIED_USERS("Verified"),
  CONTACTS("Contacts"),
  PRIVATE_SHARE("Private Share")
}

@Serializable
data class StoryReaction(
  val emoji: String,
  val senderContactId: Long? = null,
  val senderName: String? = null
)

@Serializable
data class TemporaryContentItem(
  val id: String,
  val authorContactId: Long? = null,
  val authorDisplayName: String? = null,
  val filePath: String,
  val mediaType: TemporaryMediaType,
  val createdAtMillis: Long,
  val durationHours: Float,
  val expiresAtMillis: Long = createdAtMillis + (durationHours * 3600_000f).toLong(),
  val caption: String = "",
  val audience: TemporaryAudience = TemporaryAudience.CONTACTS,
  val allowReactions: Boolean = true,
  val reactions: List<StoryReaction> = emptyList(),
  val loadedByContactIds: Set<Long> = emptySet(),
  val sentToContactIds: Set<Long> = emptySet(),
  val targetContactIds: Set<Long> = emptySet()
) {
  @Transient
  var linkedChatItem: ChatItem? = null

  fun remainingTimeText(nowMillis: Long): String {
    val remainingMs = (expiresAtMillis - nowMillis).coerceAtLeast(0L)
    val hours = remainingMs / 3600_000L
    val minutes = (remainingMs % 3600_000L) / 60_000L
    return when {
      hours > 0 -> "${hours}h ${minutes}m"
      minutes > 0 -> "${minutes}m"
      else -> "<1m"
    }
  }

  fun remainingProgress(nowMillis: Long): Float {
    val totalMs = (durationHours * 3600_000f)
    if (totalMs <= 0f) return 0f
    val remainingMs = (expiresAtMillis - nowMillis).coerceIn(0L, totalMs.toLong()).toFloat()
    return (remainingMs / totalMs).coerceIn(0f, 1f)
  }
}

object TemporaryContentManager {
  private val _items = MutableStateFlow<List<TemporaryContentItem>>(emptyList())
  val items: StateFlow<List<TemporaryContentItem>> = _items.asStateFlow()

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val lock = Any()

  @Volatile private var activeScopeRemoteHostId: Long? = null
  private val pendingDeletedStoryIds = mutableSetOf<String>()
  private val dirtyReactionStoryIds = mutableSetOf<String>()

  private fun getStorageDir(): File {
    val dir = File(getAppFilePath("temporary_content"))
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir
  }

  private fun metadataFileForScope(rhId: Long? = activeScopeRemoteHostId): File {
    val name = if (rhId == null) "metadata.json" else "remote_${rhId}_metadata.json"
    return File(getStorageDir(), name)
  }

  private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

  init {
    loadMetadataFromDisk()
    purgeExpired()

    scope.launch {
      while (true) {
        delay(60_000L)
        purgeExpired()
      }
    }
  }

  fun currentScopeRemoteHostId(): Long? = activeScopeRemoteHostId

  fun switchScope(remoteHostId: Long?): Boolean {
    synchronized(lock) {
      if (activeScopeRemoteHostId == remoteHostId) return false
      activeScopeRemoteHostId = remoteHostId
      pendingDeletedStoryIds.clear()
      dirtyReactionStoryIds.clear()
      _items.value = emptyList()
      loadMetadataFromDiskLocked()
      purgeExpiredLocked()
      return true
    }
  }

  fun consumePendingDeletedIds(): Set<String> = synchronized(lock) {
    val copy = pendingDeletedStoryIds.toSet()
    pendingDeletedStoryIds.clear()
    copy
  }

  fun consumeDirtyReactionStoryIds(): Set<String> = synchronized(lock) {
    val copy = dirtyReactionStoryIds.toSet()
    dirtyReactionStoryIds.clear()
    copy
  }

  fun addContentFromFilePath(
    sourcePath: String,
    mediaType: TemporaryMediaType,
    duration: TemporaryDuration,
    caption: String,
    audience: TemporaryAudience,
    allowReactions: Boolean = true,
    targetContactIds: Set<Long> = emptySet()
  ): TemporaryContentItem? {
    return try {
      val sourceFile = File(sourcePath)
      if (!sourceFile.exists() || sourceFile.length() == 0L) return null

      val dir = getStorageDir()
      val ext = if (mediaType == TemporaryMediaType.VIDEO) "mp4" else "jpg"
      val id = "my_${System.currentTimeMillis()}"
      val destFile = File(dir, "$id.$ext")

      sourceFile.copyTo(destFile, overwrite = true)
      if (sourceFile.absolutePath != destFile.absolutePath) {
        sourceFile.delete()
      }

      if (mediaType == TemporaryMediaType.VIDEO) {
        val lastThumb = File(dir, "last_video_thumb.jpg")
        if (lastThumb.exists()) {
          val storyThumb = File("${destFile.absolutePath}_thumb.jpg")
          lastThumb.copyTo(storyThumb, overwrite = true)
          lastThumb.delete()
        }
      }

      val now = System.currentTimeMillis()
      val expiresAt = now + (duration.hours * 3600_000f).toLong()
      val item = TemporaryContentItem(
        id = id,
        authorContactId = null,
        authorDisplayName = null,
        filePath = destFile.absolutePath,
        mediaType = mediaType,
        createdAtMillis = now,
        durationHours = duration.hours,
        expiresAtMillis = expiresAt,
        caption = caption,
        audience = audience,
        allowReactions = allowReactions,
        targetContactIds = if (audience == TemporaryAudience.PRIVATE_SHARE) targetContactIds else emptySet()
      )

      synchronized(lock) {
        val currentList = _items.value.toMutableList()
        currentList.add(0, item)
        _items.value = currentList.toList()
        saveMetadataToDiskLocked()
      }
      item
    } catch (e: Exception) {
      Log.e(TAG, "addContentFromFilePath error: ${e.message}")
      null
    }
  }

  fun getActiveItemsFor(contactId: Long?): List<TemporaryContentItem> {
    val now = System.currentTimeMillis()
    return _items.value.filter { it.authorContactId == contactId && it.expiresAtMillis > now }
  }

  fun addContentFromBytes(
    bytes: ByteArray,
    mediaType: TemporaryMediaType,
    duration: TemporaryDuration,
    caption: String,
    audience: TemporaryAudience,
    allowReactions: Boolean = true,
    targetContactIds: Set<Long> = emptySet()
  ): TemporaryContentItem? {
    return try {
      if (bytes.isEmpty()) return null
      val dir = getStorageDir()
      val ext = if (mediaType == TemporaryMediaType.VIDEO) "mp4" else "jpg"
      val id = "my_${System.currentTimeMillis()}"
      val destFile = File(dir, "$id.$ext")
      destFile.writeBytes(bytes)

      if (mediaType == TemporaryMediaType.VIDEO) {
        val lastThumb = File(dir, "last_video_thumb.jpg")
        if (lastThumb.exists()) {
          val storyThumb = File("${destFile.absolutePath}_thumb.jpg")
          lastThumb.copyTo(storyThumb, overwrite = true)
          lastThumb.delete()
        }
      }

      val now = System.currentTimeMillis()
      val expiresAt = now + (duration.hours * 3600_000f).toLong()
      val item = TemporaryContentItem(
        id = id,
        authorContactId = null,
        authorDisplayName = null,
        filePath = destFile.absolutePath,
        mediaType = mediaType,
        createdAtMillis = now,
        durationHours = duration.hours,
        expiresAtMillis = expiresAt,
        caption = caption,
        audience = audience,
        allowReactions = allowReactions,
        targetContactIds = if (audience == TemporaryAudience.PRIVATE_SHARE) targetContactIds else emptySet()
      )

      synchronized(lock) {
        val currentList = _items.value.toMutableList()
        currentList.add(0, item)
        _items.value = currentList.toList()
        saveMetadataToDiskLocked()
      }
      item
    } catch (e: Exception) {
      Log.e(TAG, "addContentFromBytes error: ${e.message}")
      null
    }
  }

  fun registerImportedStoryFile(
    storyId: String,
    contactId: Long,
    displayName: String,
    decryptedFile: File,
    previewBase64: String?,
    mediaType: TemporaryMediaType,
    durationHours: Float,
    caption: String,
    createdAtMillis: Long,
    allowReactions: Boolean = true
  ) {
    try {
      if (!decryptedFile.exists() || decryptedFile.length() <= 512L) return

      val safeCreatedAt = if (createdAtMillis > 0L) createdAtMillis else System.currentTimeMillis()
      val expiresAt = safeCreatedAt + (durationHours * 3600_000f).toLong()
      if (expiresAt <= System.currentTimeMillis()) {
        decryptedFile.delete()
        return
      }

      if (!previewBase64.isNullOrBlank()) {
        try {
          val cleanBase64 = previewBase64.substringAfter(",").trim()
          if (cleanBase64.isNotEmpty()) {
            val thumbFile = File("${decryptedFile.absolutePath}_thumb.jpg")
            val decoded = java.util.Base64.getDecoder().decode(cleanBase64)
            if (decoded.isNotEmpty()) {
              thumbFile.writeBytes(decoded)
            }
          }
        } catch (_: Exception) {}
      }

      synchronized(lock) {
        val existingReactions = _items.value.firstOrNull { it.id == storyId }?.reactions ?: emptyList()
        val newItem = TemporaryContentItem(
          id = storyId,
          authorContactId = contactId,
          authorDisplayName = displayName,
          filePath = decryptedFile.absolutePath,
          mediaType = mediaType,
          createdAtMillis = safeCreatedAt,
          durationHours = durationHours,
          expiresAtMillis = expiresAt,
          caption = caption,
          audience = TemporaryAudience.CONTACTS,
          allowReactions = allowReactions,
          reactions = existingReactions
        )

        val currentList = _items.value.toMutableList()
        currentList.removeAll { it.id == newItem.id }
        currentList.add(0, newItem)
        _items.value = currentList.toList()
        saveMetadataToDiskLocked()
      }
    } catch (e: Exception) {
      Log.e(TAG, "registerImportedStoryFile error: ${e.message}")
    }
  }

  /**
   * Регистрирует сторис, пришедшую через синхронизацию Use with Desktop (свои и контактов).
   */
  fun upsertSyncedStory(
    storyId: String,
    authorContactId: Long?,
    authorDisplayName: String?,
    decryptedFile: File,
    previewBase64: String?,
    mediaType: TemporaryMediaType,
    durationHours: Float,
    createdAtMillis: Long,
    expiresAtMillis: Long,
    caption: String,
    audience: TemporaryAudience,
    allowReactions: Boolean,
    reactions: List<StoryReaction>,
  ) {
    try {
      if (!decryptedFile.exists() || decryptedFile.length() <= 512L) return
      if (expiresAtMillis <= System.currentTimeMillis()) {
        runCatching { decryptedFile.delete() }
        return
      }

      if (!previewBase64.isNullOrBlank()) {
        runCatching {
          val cleanBase64 = previewBase64.substringAfter(",").trim()
          if (cleanBase64.isNotEmpty()) {
            val thumbFile = File("${decryptedFile.absolutePath}_thumb.jpg")
            if (!thumbFile.exists() || thumbFile.length() == 0L) {
              val decoded = java.util.Base64.getDecoder().decode(cleanBase64)
              if (decoded.isNotEmpty()) thumbFile.writeBytes(decoded)
            }
          }
        }
      }

      synchronized(lock) {
        val existing = _items.value.firstOrNull { it.id == storyId }
        val mergedReactions = if (existing != null && existing.reactions.isNotEmpty()) {
          (existing.reactions + reactions).distinctBy { it.senderContactId to it.emoji }
        } else {
          reactions
        }
        val newItem = TemporaryContentItem(
          id = storyId,
          authorContactId = authorContactId,
          authorDisplayName = authorDisplayName,
          filePath = decryptedFile.absolutePath,
          mediaType = mediaType,
          createdAtMillis = createdAtMillis,
          durationHours = durationHours,
          expiresAtMillis = expiresAtMillis,
          caption = caption,
          audience = audience,
          allowReactions = allowReactions,
          reactions = mergedReactions,
          loadedByContactIds = existing?.loadedByContactIds ?: emptySet(),
          sentToContactIds = existing?.sentToContactIds ?: emptySet(),
          targetContactIds = existing?.targetContactIds ?: emptySet()
        )
        val currentList = _items.value.toMutableList()
        currentList.removeAll { it.id == storyId }
        currentList.add(0, newItem)
        _items.value = currentList.toList()
        saveMetadataToDiskLocked()
      }
    } catch (e: Exception) {
      Log.e(TAG, "upsertSyncedStory error: ${e.message}")
    }
  }

  fun mergeSyncedReactions(storyId: String, syncedReactions: List<StoryReaction>) {
    synchronized(lock) {
      val currentList = _items.value.toMutableList()
      val idx = currentList.indexOfFirst { it.id == storyId }
      if (idx == -1) return
      val item = currentList[idx]
      if (item.reactions == syncedReactions) return
      currentList[idx] = item.copy(reactions = syncedReactions)
      _items.value = currentList.toList()
      saveMetadataToDiskLocked()
    }
  }

  fun removeContentFromSync(id: String) {
    synchronized(lock) {
      val current = _items.value
      val item = current.firstOrNull { it.id == id } ?: return
      try {
        val f = File(item.filePath)
        if (f.exists()) f.delete()
        val thumb = File("${item.filePath}_thumb.jpg")
        if (thumb.exists()) thumb.delete()
      } catch (_: Exception) {}
      _items.value = current.filter { it.id != id }.toList()
      saveMetadataToDiskLocked()
    }
  }

  fun markStorySentTo(storyId: String, contactIds: Set<Long>) {
    if (contactIds.isEmpty()) return
    synchronized(lock) {
      val currentList = _items.value.toMutableList()
      val index = currentList.indexOfFirst { it.id == storyId }
      if (index == -1) return
      val item = currentList[index]
      val merged = item.sentToContactIds + contactIds
      if (merged == item.sentToContactIds) return
      currentList[index] = item.copy(sentToContactIds = merged)
      _items.value = currentList.toList()
      saveMetadataToDiskLocked()
    }
  }

  fun markStoryLoadedBy(storyId: String, contactId: Long) {
    synchronized(lock) {
      val currentList = _items.value.toMutableList()
      val index = currentList.indexOfFirst { it.id == storyId }
      if (index == -1) return
      val item = currentList[index]
      if (contactId in item.loadedByContactIds) return
      currentList[index] = item.copy(loadedByContactIds = item.loadedByContactIds + contactId)
      _items.value = currentList.toList()
      saveMetadataToDiskLocked()
    }
  }

  fun toggleLocalReaction(storyId: String, emoji: String): Boolean? {
    synchronized(lock) {
      val currentList = _items.value.toMutableList()
      val index = currentList.indexOfFirst { it.id == storyId }
      if (index == -1) return null
      val item = currentList[index]
      if (!item.allowReactions) return null

      val updatedReactions = item.reactions.toMutableList()
      val existingIdx = updatedReactions.indexOfFirst { it.senderContactId == null && it.emoji == emoji }
      val added = if (existingIdx != -1) {
        updatedReactions.removeAt(existingIdx)
        false
      } else {
        updatedReactions.add(StoryReaction(emoji = emoji, senderContactId = null, senderName = null))
        true
      }
      currentList[index] = item.copy(reactions = updatedReactions)
      _items.value = currentList.toList()
      dirtyReactionStoryIds.add(storyId)
      saveMetadataToDiskLocked()
      return added
    }
  }

  fun applyRemoteReaction(
    storyId: String,
    senderContactId: Long,
    senderName: String?,
    emoji: String,
    added: Boolean
  ): Boolean {
    synchronized(lock) {
      val currentList = _items.value.toMutableList()
      val index = currentList.indexOfFirst { it.id == storyId }
      if (index == -1) return false
      val item = currentList[index]
      if (!item.allowReactions) return false

      val updatedReactions = item.reactions.toMutableList()
      val alreadyExists = updatedReactions.any { it.senderContactId == senderContactId && it.emoji == emoji }
      if (added && alreadyExists) return false
      if (!added && !alreadyExists) return false

      if (added) {
        updatedReactions.add(
          StoryReaction(
            emoji = emoji,
            senderContactId = senderContactId,
            senderName = senderName
          )
        )
      } else {
        updatedReactions.removeAll { it.senderContactId == senderContactId && it.emoji == emoji }
      }
      currentList[index] = item.copy(reactions = updatedReactions)
      _items.value = currentList.toList()
      dirtyReactionStoryIds.add(storyId)
      saveMetadataToDiskLocked()
      return true
    }
  }

  fun removeContent(id: String) {
    synchronized(lock) {
      val current = _items.value
      val item = current.firstOrNull { it.id == id } ?: return
      try {
        val f = File(item.filePath)
        if (f.exists()) f.delete()
        val thumb = File("${item.filePath}_thumb.jpg")
        if (thumb.exists()) thumb.delete()
      } catch (_: Exception) {}
      _items.value = current.filter { it.id != id }.toList()
      pendingDeletedStoryIds.add(id)
      saveMetadataToDiskLocked()
    }
  }

  fun purgeExpired() {
    synchronized(lock) {
      purgeExpiredLocked()
    }
  }

  private fun purgeExpiredLocked() {
    val now = System.currentTimeMillis()
    val currentItems = _items.value.toMutableList()
    val expiredItems = currentItems.filter { now >= it.expiresAtMillis }

    if (expiredItems.isNotEmpty()) {
      expiredItems.forEach { item ->
        try {
          File(item.filePath).delete()
          File("${item.filePath}_thumb.jpg").delete()
        } catch (_: Exception) {}
      }

      currentItems.removeAll(expiredItems)
      _items.value = currentItems
      saveMetadataToDiskLocked()
    }
  }

  private fun saveMetadataToDiskLocked() {
    try {
      val text = json.encodeToString(_items.value)
      val target = metadataFileForScope()
      val tmp = File(target.parentFile, "${target.name}.tmp")
      tmp.writeText(text)
      if (!tmp.renameTo(target)) {
        target.writeText(text)
        tmp.delete()
      }
    } catch (e: Exception) {
      Log.e(TAG, "saveMetadataToDisk error: ${e.message}")
    }
  }

  private fun loadMetadataFromDisk() {
    synchronized(lock) {
      loadMetadataFromDiskLocked()
    }
  }

  private fun loadMetadataFromDiskLocked() {
    try {
      val f = metadataFileForScope()
      if (f.exists()) {
        val text = f.readText()
        val list = json.decodeFromString<List<TemporaryContentItem>>(text)
        _items.value = list.filter {
          val mediaFile = File(it.filePath)
          mediaFile.exists() && mediaFile.length() > 512L
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "loadMetadataFromDisk error: ${e.message}")
    }
  }

  fun reload() {
    loadMetadataFromDisk()
    purgeExpired()
  }
}
