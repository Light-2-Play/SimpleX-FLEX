package chat.simplex.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import chat.simplex.common.model.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

enum class MusicRepeatMode { OFF, ALL, ONE }

data class AudioTrackMetadata(
  val title: String,
  val artist: String,
  val durationMs: Long,
  val coverArt: ImageBitmap? = null
)

data class MusicTrack(
  val id: String,
  val fileId: Long? = null,
  val title: String,
  val artist: String,
  val durationMs: Long = 0L,
  val fileName: String,
  val fileSize: Long = 0L,
  val rawFilePath: String? = null,
  val fileSource: CryptoFile? = null,
  val localUri: URI? = null,
  val coverArt: ImageBitmap? = null
)

data class MusicPlayerState(
  val queue: List<MusicTrack> = emptyList(),
  val currentIndex: Int = -1,
  val isPlaying: Boolean = false,
  val isLoading: Boolean = false,
  val positionMs: Long = 0L,
  val durationMs: Long = 0L,
  val speed: Float = 1.0f,
  val repeatMode: MusicRepeatMode = MusicRepeatMode.OFF,
  val shuffleEnabled: Boolean = false,
  val isExpanded: Boolean = false
) {
  val currentTrack: MusicTrack? get() = queue.getOrNull(currentIndex)
  val isVisible: Boolean get() = currentTrack != null
}

expect class PlatformMusicEngine(
  onProgress: (positionMs: Long, durationMs: Long) -> Unit,
  onPlayingChanged: (Boolean) -> Unit,
  onCompleted: () -> Unit,
  onError: (String) -> Unit
) {
  fun loadAndPlay(file: File, speed: Float)
  fun pause()
  fun resume()
  fun seekTo(positionMs: Long)
  fun setSpeed(speed: Float)
  fun release()
}

expect fun extractAudioMetadata(file: File, fallbackName: String): AudioTrackMetadata
expect fun copyUriToMusicTempFile(uri: URI): File?

@Composable
expect fun rememberPickLocalAudioLauncher(onPicked: (List<URI>) -> Unit): () -> Unit

object InAppMusicPlayer {
  private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "wav", "ogg", "opus")
  private val SPEED_STEPS = listOf(1.0f, 1.25f, 1.5f, 2.0f)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _state = MutableStateFlow(MusicPlayerState())
  val state: StateFlow<MusicPlayerState> = _state.asStateFlow()

  private val metadataCache = ConcurrentHashMap<String, AudioTrackMetadata>()
  private val decryptedCache = ConcurrentHashMap<String, File>()

  private var playJob: Job? = null

  private val engine: PlatformMusicEngine by lazy {
    PlatformMusicEngine(
      onProgress = { pos, dur ->
        _state.update { s ->
          s.copy(
            positionMs = pos.coerceAtLeast(0L),
            durationMs = if (dur > 0L) dur else s.durationMs
          )
        }
      },
      onPlayingChanged = { playing ->
        _state.update { it.copy(isPlaying = playing, isLoading = false) }
      },
      onCompleted = {
        handleTrackCompleted()
      },
      onError = { msg ->
        Log.e(TAG, "InAppMusicPlayer error: $msg")
        _state.update { it.copy(isPlaying = false, isLoading = false) }
        showToast("Audio playback error")
      }
    )
  }

  fun isAudioMusicFile(fileName: String?): Boolean {
    if (fileName.isNullOrBlank()) return false
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in AUDIO_EXTENSIONS
  }

  fun cleanTitleFromFileName(fileName: String): String {
    val base = fileName.substringBeforeLast('.')
    return base.replace('_', ' ').trim().ifEmpty { fileName }
  }

  fun getCachedMetadata(cacheKey: String): AudioTrackMetadata? = metadataCache[cacheKey]

  suspend fun loadMetadataForCIFile(file: CIFile): AudioTrackMetadata? = withContext(Dispatchers.IO) {
    val key = "file_${file.fileId}_${file.fileName}"
    metadataCache[key]?.let { return@withContext it }
    val playable = resolvePlayableFile(
      trackId = key,
      fileName = file.fileName,
      rawPath = getLoadedFilePath(file),
      fileSource = file.fileSource,
      localUri = null
    ) ?: return@withContext null
    val meta = extractAudioMetadata(playable, cleanTitleFromFileName(file.fileName))
    metadataCache[key] = meta
    meta
  }

  fun playChatFile(targetFile: CIFile) {
    val cur = _state.value.currentTrack
    if (cur != null && cur.fileId == targetFile.fileId) {
      togglePlayPause()
      return
    }

    scope.launch {
      val queueTracks = buildQueueFromChat(targetFile)
      val startIndex = queueTracks.indexOfFirst { it.fileId == targetFile.fileId }.coerceAtLeast(0)
      if (queueTracks.isEmpty()) return@launch
      _state.update {
        it.copy(
          queue = queueTracks,
          currentIndex = startIndex,
          positionMs = 0L,
          durationMs = queueTracks[startIndex].durationMs,
          isLoading = true
        )
      }
      startPlaybackForIndex(startIndex)
    }
  }

  fun addAndPlayLocalUris(uris: List<URI>) {
    if (uris.isEmpty()) return
    scope.launch {
      val newTracks = mutableListOf<MusicTrack>()
      for (uri in uris) {
        val tempFile = withContext(Dispatchers.IO) { copyUriToMusicTempFile(uri) } ?: continue
        val key = "local_${tempFile.name}_${tempFile.length()}"
        val meta = withContext(Dispatchers.IO) {
          metadataCache.getOrPut(key) {
            extractAudioMetadata(tempFile, cleanTitleFromFileName(tempFile.name))
          }
        }
        decryptedCache[key] = tempFile
        newTracks.add(
          MusicTrack(
            id = key,
            fileId = null,
            title = meta.title,
            artist = meta.artist,
            durationMs = meta.durationMs,
            fileName = tempFile.name,
            fileSize = tempFile.length(),
            rawFilePath = tempFile.absolutePath,
            fileSource = null,
            localUri = uri,
            coverArt = meta.coverArt
          )
        )
      }
      if (newTracks.isEmpty()) return@launch
      val currentQueue = _state.value.queue
      val startIndex = currentQueue.size
      val combined = currentQueue + newTracks
      _state.update {
        it.copy(
          queue = combined,
          currentIndex = startIndex,
          positionMs = 0L,
          durationMs = combined[startIndex].durationMs,
          isLoading = true
        )
      }
      startPlaybackForIndex(startIndex)
    }
  }

  fun playIndex(index: Int) {
    val q = _state.value.queue
    if (index !in q.indices) return
    if (index == _state.value.currentIndex) {
      togglePlayPause()
      return
    }
    _state.update {
      it.copy(
        currentIndex = index,
        positionMs = 0L,
        durationMs = q[index].durationMs,
        isLoading = true
      )
    }
    startPlaybackForIndex(index)
  }

  fun togglePlayPause() {
    val s = _state.value
    if (s.currentTrack == null) return
    if (s.isPlaying) {
      engine.pause()
      _state.update { it.copy(isPlaying = false) }
    } else {
      try { AudioPlayer.stop() } catch (_: Exception) {}
      engine.resume()
      _state.update { it.copy(isPlaying = true) }
    }
  }

  fun pause() {
    if (_state.value.isPlaying) {
      engine.pause()
      _state.update { it.copy(isPlaying = false) }
    }
  }

  fun seekTo(positionMs: Long) {
    val clamped = positionMs.coerceIn(0L, _state.value.durationMs.coerceAtLeast(1L))
    engine.seekTo(clamped)
    _state.update { it.copy(positionMs = clamped) }
  }

  fun next() {
    val s = _state.value
    if (s.queue.isEmpty()) return
    val nextIdx = if (s.shuffleEnabled && s.queue.size > 1) {
      val candidates = s.queue.indices.filter { it != s.currentIndex }
      candidates.random()
    } else {
      (s.currentIndex + 1) % s.queue.size
    }
    playIndex(nextIdx)
  }

  fun previous() {
    val s = _state.value
    if (s.queue.isEmpty()) return
    if (s.positionMs > 3500L) {
      seekTo(0L)
      return
    }
    val prevIdx = if (s.currentIndex > 0) s.currentIndex - 1 else s.queue.lastIndex
    playIndex(prevIdx)
  }

  fun cycleRepeatMode() {
    _state.update { s ->
      val next = when (s.repeatMode) {
        MusicRepeatMode.OFF -> MusicRepeatMode.ALL
        MusicRepeatMode.ALL -> MusicRepeatMode.ONE
        MusicRepeatMode.ONE -> MusicRepeatMode.OFF
      }
      s.copy(repeatMode = next)
    }
  }

  fun toggleShuffle() {
    _state.update { it.copy(shuffleEnabled = !it.shuffleEnabled) }
  }

  fun cycleSpeed() {
    val cur = _state.value.speed
    val idx = SPEED_STEPS.indexOfFirst { kotlin.math.abs(it - cur) < 0.05f }
    val nextSpeed = SPEED_STEPS[(idx + 1) % SPEED_STEPS.size]
    _state.update { it.copy(speed = nextSpeed) }
    engine.setSpeed(nextSpeed)
  }

  fun openExpanded() {
    if (_state.value.currentTrack != null) {
      _state.update { it.copy(isExpanded = true) }
    }
  }

  fun closeExpanded() {
    _state.update { it.copy(isExpanded = false) }
  }

  fun close() {
    playJob?.cancel()
    engine.release()
    _state.value = MusicPlayerState()
    scope.launch(Dispatchers.IO) {
      cleanupTempCache()
    }
  }

  private fun handleTrackCompleted() {
    val s = _state.value
    when {
      s.repeatMode == MusicRepeatMode.ONE -> {
        seekTo(0L)
        engine.resume()
        _state.update { it.copy(isPlaying = true) }
      }
      s.shuffleEnabled && s.queue.size > 1 -> next()
      s.currentIndex + 1 < s.queue.size -> playIndex(s.currentIndex + 1)
      s.repeatMode == MusicRepeatMode.ALL && s.queue.isNotEmpty() -> playIndex(0)
      else -> {
        _state.update { it.copy(isPlaying = false, positionMs = 0L) }
        engine.seekTo(0L)
      }
    }
  }

  private fun startPlaybackForIndex(index: Int) {
    playJob?.cancel()
    playJob = scope.launch {
      val track = _state.value.queue.getOrNull(index) ?: return@launch
      try { AudioPlayer.stop() } catch (_: Exception) {}

      val playableFile = withContext(Dispatchers.IO) {
        resolvePlayableFile(
          trackId = track.id,
          fileName = track.fileName,
          rawPath = track.rawFilePath,
          fileSource = track.fileSource,
          localUri = track.localUri
        )
      }

      if (playableFile == null || !playableFile.exists()) {
        _state.update { it.copy(isLoading = false, isPlaying = false) }
        showToast("Audio file not found")
        return@launch
      }

      val meta = withContext(Dispatchers.IO) {
        metadataCache.getOrPut(track.id) {
          extractAudioMetadata(playableFile, cleanTitleFromFileName(track.fileName))
        }
      }

      // Обновляем метаданные трека (обложка, артист, длительность) в очереди
      _state.update { s ->
        val updatedQueue = s.queue.toMutableList()
        if (index in updatedQueue.indices && updatedQueue[index].id == track.id) {
          updatedQueue[index] = updatedQueue[index].copy(
            title = meta.title,
            artist = meta.artist,
            durationMs = if (meta.durationMs > 0L) meta.durationMs else updatedQueue[index].durationMs,
            coverArt = meta.coverArt
          )
        }
        s.copy(
          queue = updatedQueue,
          durationMs = if (meta.durationMs > 0L) meta.durationMs else s.durationMs
        )
      }

      val speed = _state.value.speed
      withContext(Dispatchers.Main) {
        engine.loadAndPlay(playableFile, speed)
      }
    }
  }

  private fun buildQueueFromChat(targetFile: CIFile): List<MusicTrack> {
    val activeChatId = chatModel.chatId.value
    val activeChat = chatModel.chats.value.firstOrNull { it.id == activeChatId }
      ?: chatModel.chats.value.firstOrNull { chat -> chat.chatItems.any { it.file?.fileId == targetFile.fileId } }

    val chatAudioFiles = activeChat?.chatItems
      ?.mapNotNull { it.file }
      ?.filter { it.loaded && isAudioMusicFile(it.fileName) && getLoadedFilePath(it) != null }
      ?.distinctBy { it.fileId }
      ?: emptyList()

    val sourceList = if (chatAudioFiles.any { it.fileId == targetFile.fileId }) {
      chatAudioFiles
    } else {
      listOf(targetFile) + chatAudioFiles
    }

    return sourceList.map { f ->
      val key = "file_${f.fileId}_${f.fileName}"
      val cached = metadataCache[key]
      MusicTrack(
        id = key,
        fileId = f.fileId,
        title = cached?.title ?: cleanTitleFromFileName(f.fileName),
        artist = cached?.artist ?: formatBytes(f.fileSize),
        durationMs = cached?.durationMs ?: 0L,
        fileName = f.fileName,
        fileSize = f.fileSize,
        rawFilePath = getLoadedFilePath(f),
        fileSource = f.fileSource,
        coverArt = cached?.coverArt
      )
    }
  }

  private fun musicCacheDir(): File = File(tmpDir, "music_cache").apply {
    if (!exists()) mkdirs()
  }

  private fun resolvePlayableFile(
    trackId: String,
    fileName: String,
    rawPath: String?,
    fileSource: CryptoFile?,
    localUri: URI?
  ): File? {
    decryptedCache[trackId]?.let { cached ->
      if (cached.exists() && cached.length() > 0L) return cached
    }

    if (localUri != null && rawPath == null) {
      val f = copyUriToMusicTempFile(localUri) ?: return null
      decryptedCache[trackId] = f
      return f
    }

    val path = rawPath ?: return null
    val srcFile = File(path)
    if (!srcFile.exists() || srcFile.length() == 0L) return null

    val cryptoArgs = fileSource?.cryptoArgs
    if (cryptoArgs == null) {
      return srcFile
    }

    val ext = fileName.substringAfterLast('.', "mp3").lowercase().take(6)
    val safeHash = trackId.hashCode().toUInt().toString(16)
    val outFile = File(musicCacheDir(), "dec_${safeHash}.$ext")
    if (outFile.exists() && outFile.length() > 0L) {
      decryptedCache[trackId] = outFile
      return outFile
    }

    return try {
      decryptCryptoFile(srcFile.absolutePath, cryptoArgs, outFile.absolutePath)
      if (outFile.exists() && outFile.length() > 0L) {
        decryptedCache[trackId] = outFile
        outFile
      } else {
        null
      }
    } catch (e: Exception) {
      Log.e(TAG, "Music decrypt error: ${e.message}")
      null
    }
  }

  private fun cleanupTempCache() {
    try {
      decryptedCache.clear()
      val dir = File(tmpDir, "music_cache")
      if (dir.exists()) {
        dir.listFiles()?.forEach { it.delete() }
      }
    } catch (_: Exception) {
    }
  }
}

fun formatMusicTime(ms: Long): String {
  val totalSec = (ms / 1000L).coerceAtLeast(0L)
  val h = totalSec / 3600L
  val m = (totalSec % 3600L) / 60L
  val s = totalSec % 60L
  return if (h > 0L) {
    String.format("%d:%02d:%02d", h, m, s)
  } else {
    String.format("%d:%02d", m, s)
  }
}
