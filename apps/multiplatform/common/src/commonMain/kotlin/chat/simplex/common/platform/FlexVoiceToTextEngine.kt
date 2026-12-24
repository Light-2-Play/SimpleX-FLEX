package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import chat.simplex.common.model.CryptoFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class FlexVoiceModelType(
  val id: String,
  val badge: String,
  val displayName: String,
  val sizeLabel: String,
  val description: String,
  val isGemmaPlus: Boolean = false,
) {
  TINY(
    id = "tiny",
    badge = "TINY",
    displayName = "Whisper Tiny",
    sizeLabel = "~105 MB",
    description = "Fast & lightweight offline speech-to-text"
  ),
  BASE(
    id = "base",
    badge = "BASE",
    displayName = "Whisper Base",
    sizeLabel = "~205 MB",
    description = "Higher accuracy offline speech-to-text"
  ),
  GEMMA4_E2B_PLUS(
    id = "gemma4_e2b_plus",
    badge = "GEMMA 4",
    displayName = "Gemma 4 E2B (Plus)",
    sizeLabel = "~2.6 GB",
    description = "Enhanced AI audio & smart punctuation / context recovery",
    isGemmaPlus = true
  );

  fun whisperFileNames(): List<String> = when (this) {
    TINY, BASE -> listOf(
      "$id-tokens.txt",
      "$id-encoder.int8.onnx",
      "$id-decoder.int8.onnx"
    )
    GEMMA4_E2B_PLUS -> emptyList()
  }

  fun whisperDownloadUrl(fileName: String): String =
    "[https://huggingface.co/csukuangfj/sherpa-onnx-whisper-$id/resolve/main/$fileName](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-$id/resolve/main/$fileName)"

  companion object {
    fun fromId(id: String?): FlexVoiceModelType =
      entries.firstOrNull { it.id == id } ?: TINY
  }
}

data class FlexVoiceTranscriptResult(
  val text: String,
  val enhanced: Boolean,
  val engineLabel: String,
  val isError: Boolean = false,
)

sealed class FlexVoiceDownloadState {
  object Idle : FlexVoiceDownloadState()
  data class Progress(
    val model: FlexVoiceModelType,
    val currentFile: String,
    val percent: Int,
    val downloadedMb: Float,
    val totalMb: Float,
    val note: String = "",
  ) : FlexVoiceDownloadState()
  object Completed : FlexVoiceDownloadState()
  data class Error(val message: String) : FlexVoiceDownloadState()
}

expect object FlexVoicePlatformEngine {
  fun whisperModelDir(model: FlexVoiceModelType): File
  fun isWhisperModelAvailable(model: FlexVoiceModelType): Boolean
  fun readLegacyPreferredModelId(): String?
  suspend fun transcribeWithWhisper(
    fileSource: CryptoFile,
    model: FlexVoiceModelType,
    onStatus: (String) -> Unit,
  ): Result<String>
  suspend fun decodeTo16kMonoWav(fileSource: CryptoFile): Result<File>
}

object FlexVoiceTranscriptionManager {
  private const val CONFIG_FILE = "flex_voice_to_text_config.json"

  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val json = Json { ignoreUnknownKeys = true }
  private val lock = Any()
  private var loaded = false

  val transcriptions = mutableStateMapOf<String, FlexVoiceTranscriptResult>()
  val loadingStatus = mutableStateMapOf<String, String>()

  private val _preferredModel = mutableStateOf(FlexVoiceModelType.TINY)
  val preferredModelState: State<FlexVoiceModelType> = _preferredModel

  private val _enhancedEnabled = mutableStateOf(false)
  val enhancedEnabledState: State<Boolean> = _enhancedEnabled

  private val _downloadState = MutableStateFlow<FlexVoiceDownloadState>(FlexVoiceDownloadState.Idle)
  val downloadState: StateFlow<FlexVoiceDownloadState> = _downloadState

  private var activeDownloadJob: Job? = null
  @Volatile private var activeDownloadConn: HttpURLConnection? = null

  fun ensureLoaded() {
    if (loaded) return
    synchronized(lock) {
      if (loaded) return
      loaded = true
      FlexLocalAiManager.ensureLoaded()
      loadConfigLocked()
    }
  }

  fun isModelAvailable(model: FlexVoiceModelType): Boolean {
    ensureLoaded()
    return when (model) {
      FlexVoiceModelType.TINY, FlexVoiceModelType.BASE ->
        FlexVoicePlatformEngine.isWhisperModelAvailable(model)
      FlexVoiceModelType.GEMMA4_E2B_PLUS ->
        FlexLocalAiManager.findGemma4E2bModel() != null
    }
  }

  fun installedWhisperFallback(): FlexVoiceModelType? = when {
    isModelAvailable(FlexVoiceModelType.BASE) -> FlexVoiceModelType.BASE
    isModelAvailable(FlexVoiceModelType.TINY) -> FlexVoiceModelType.TINY
    else -> null
  }

  fun hasAnyEnhancedLlm(): Boolean {
    ensureLoaded()
    return FlexLocalAiManager.findGemma4E2bModel() != null || FlexLocalAiManager.activeModel() != null
  }

  fun setPreferredModel(model: FlexVoiceModelType) {
    ensureLoaded()
    _preferredModel.value = model
    if (model.isGemmaPlus) {
      _enhancedEnabled.value = true
    }
    synchronized(lock) { saveConfigLocked() }
  }

  fun setEnhancedEnabled(enabled: Boolean) {
    ensureLoaded()
    _enhancedEnabled.value = enabled
    synchronized(lock) { saveConfigLocked() }
  }

  fun deleteModel(model: FlexVoiceModelType) {
    ensureLoaded()
    when (model) {
      FlexVoiceModelType.TINY, FlexVoiceModelType.BASE -> {
        runCatching { FlexVoicePlatformEngine.whisperModelDir(model).deleteRecursively() }
      }
      FlexVoiceModelType.GEMMA4_E2B_PLUS -> {
        val installed = FlexLocalAiManager.findGemma4E2bModel()
        if (installed != null) {
          appScope.launch { FlexLocalAiManager.deleteModel(installed.filePath) }
        } else {
          FlexLocalAiManager.clearPartialDownload(FlexLocalAiManager.gemma4E2bPreset())
        }
      }
    }
    if (_downloadState.value is FlexVoiceDownloadState.Error) {
      _downloadState.value = FlexVoiceDownloadState.Idle
    }
  }

  fun cancelDownload() {
    runCatching { activeDownloadConn?.disconnect() }
    activeDownloadConn = null
    activeDownloadJob?.cancel()
    activeDownloadJob = null
    FlexLocalAiManager.cancelDownload()
    _downloadState.value = FlexVoiceDownloadState.Idle
  }

  fun startDownload(model: FlexVoiceModelType, onFinished: ((FlexVoiceModelType) -> Unit)? = null) {
    ensureLoaded()
    if (activeDownloadJob?.isActive == true) return

    activeDownloadJob = appScope.launch(Dispatchers.IO) {
      try {
        if (model == FlexVoiceModelType.GEMMA4_E2B_PLUS) {
          val preset = FlexLocalAiManager.gemma4E2bPreset()
          val watcher = launch {
            while (isActive) {
              val p = FlexLocalAiManager.downloadProgressState.value
              if (p != null) {
                val pct = if (p.fraction >= 0f) (p.fraction * 100f).toInt().coerceIn(0, 100) else 0
                val downMb = p.downloadedBytes / (1024f * 1024f)
                val totMb = if (p.totalBytes > 0L) p.totalBytes / (1024f * 1024f) else 0f
                _downloadState.value = FlexVoiceDownloadState.Progress(
                  model = model,
                  currentFile = p.fileName,
                  percent = pct,
                  downloadedMb = downMb,
                  totalMb = totMb,
                  note = p.statusNote
                )
              }
              delay(200L)
            }
          }
          val res = try {
            FlexLocalAiManager.downloadPreset(preset)
          } finally {
            watcher.cancel()
          }
          val err = res.exceptionOrNull()
          if (err != null) {
            if (err !is CancellationException) {
              _downloadState.value = FlexVoiceDownloadState.Error(err.message ?: "Download failed")
            } else {
              _downloadState.value = FlexVoiceDownloadState.Idle
            }
            return@launch
          }
          _downloadState.value = FlexVoiceDownloadState.Completed
          withContext(Dispatchers.Main) {
            setPreferredModel(model)
            onFinished?.invoke(model)
          }
        } else {
          downloadWhisperModelFiles(model)
          _downloadState.value = FlexVoiceDownloadState.Completed
          withContext(Dispatchers.Main) {
            setPreferredModel(model)
            onFinished?.invoke(model)
          }
        }
      } catch (_: CancellationException) {
        _downloadState.value = FlexVoiceDownloadState.Idle
      } catch (e: Exception) {
        _downloadState.value = FlexVoiceDownloadState.Error(e.message ?: "Download failed")
      }
    }
  }

  private suspend fun downloadWhisperModelFiles(model: FlexVoiceModelType) {
    val dir = FlexVoicePlatformEngine.whisperModelDir(model).apply { mkdirs() }
    val files = model.whisperFileNames()
    for (fileName in files) {
      val dest = File(dir, fileName)
      if (dest.exists() && dest.length() > 0L) continue
      val tmp = File(dir, "$fileName.tmp")
      val url = model.whisperDownloadUrl(fileName)
      downloadFileWithProgress(model, fileName, url, tmp)
      if (dest.exists()) dest.delete()
      if (!tmp.renameTo(dest)) {
        tmp.copyTo(dest, overwrite = true)
        tmp.delete()
      }
    }
  }

  private suspend fun downloadFileWithProgress(
    model: FlexVoiceModelType,
    fileName: String,
    initialUrl: String,
    dest: File,
  ) {
    var currentUrl = URL(initialUrl)
    var redirects = 0
    var conn: HttpURLConnection
    while (true) {
      conn = (currentUrl.openConnection() as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 45_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "SimpleX-FLEX/VoiceToText")
        setRequestProperty("Accept-Encoding", "identity")
      }
      val status = conn.responseCode
      if (status in 300..399) {
        val loc = conn.getHeaderField("Location") ?: error("Redirect without Location")
        currentUrl = URL(currentUrl, loc)
        conn.disconnect()
        if (++redirects > 10) error("Too many redirects")
      } else if (status in 200..299) {
        break
      } else {
        conn.disconnect()
        error("HTTP $status while downloading $fileName")
      }
    }

    activeDownloadConn = conn
    try {
      val totalBytes = conn.contentLengthLong
      var downloaded = 0L
      var lastEmit = 0L
      BufferedInputStream(conn.inputStream, 16 * 1024).use { input ->
        FileOutputStream(dest).use { output ->
          val buf = ByteArray(16 * 1024)
          while (currentCoroutineContext().isActive) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            downloaded += read
            val now = System.currentTimeMillis()
            if (now - lastEmit >= 160L) {
              lastEmit = now
              val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
              _downloadState.value = FlexVoiceDownloadState.Progress(
                model = model,
                currentFile = fileName,
                percent = pct,
                downloadedMb = downloaded / (1024f * 1024f),
                totalMb = if (totalBytes > 0L) totalBytes / (1024f * 1024f) else 0f
              )
            }
          }
          output.flush()
        }
      }
      if (!currentCoroutineContext().isActive) throw CancellationException()
    } finally {
      runCatching { conn.disconnect() }
      if (activeDownloadConn === conn) activeDownloadConn = null
    }
  }

  /**
   * Запускает распознавание голосового сообщения (Classic или Enhanced / Gemma 4 E2B Plus).
   */
  fun startTranscription(
    fileSource: CryptoFile,
    requestedModel: FlexVoiceModelType? = null,
    forceEnhanced: Boolean? = null,
  ) {
    ensureLoaded()
    val path = fileSource.filePath
    if (loadingStatus.containsKey(path)) return

    val model = requestedModel ?: _preferredModel.value
    val useEnhanced = forceEnhanced ?: (_enhancedEnabled.value || model.isGemmaPlus)

    loadingStatus[path] = if (model.isGemmaPlus) "Transcribing with Gemma 4..." else "Transcribing..."

    appScope.launch {
      try {
        val result: FlexVoiceTranscriptResult = if (model == FlexVoiceModelType.GEMMA4_E2B_PLUS) {
          runGemma4PlusPipeline(fileSource) { status ->
            launch(Dispatchers.Main) { loadingStatus[path] = status }
          }
        } else {
          runWhisperPipeline(fileSource, model, useEnhanced) { status ->
            launch(Dispatchers.Main) { loadingStatus[path] = status }
          }
        }
        withContext(Dispatchers.Main) {
          transcriptions[path] = result
        }
      } catch (e: Throwable) {
        if (e !is CancellationException) {
          withContext(Dispatchers.Main) {
            transcriptions[path] = FlexVoiceTranscriptResult(
              text = "Error: ${e.message ?: "Recognition failed"}",
              enhanced = false,
              engineLabel = model.displayName,
              isError = true
            )
          }
        }
      } finally {
        withContext(Dispatchers.Main) {
          loadingStatus.remove(path)
        }
      }
    }
  }

  /**
   * Постобработка уже расшифрованного текста через Gemma 4 E2B (Plus) по нажатию кнопки Enhance.
   */
  fun enhanceExistingTranscript(filePath: String) {
    ensureLoaded()
    if (loadingStatus.containsKey(filePath)) return
    val existing = transcriptions[filePath] ?: return
    if (existing.isError || existing.text.isBlank()) return

    val gemma = FlexLocalAiManager.findGemma4E2bModel() ?: FlexLocalAiManager.activeModel()
    if (gemma == null) return

    loadingStatus[filePath] = "Enhancing with ${gemma.displayName}..."
    appScope.launch {
      try {
        val res = FlexLocalAiManager.enhanceVoiceTranscriptLocal(existing.text, gemma.filePath)
        val enhancedText = res.getOrNull()
        withContext(Dispatchers.Main) {
          if (!enhancedText.isNullOrBlank()) {
            transcriptions[filePath] = FlexVoiceTranscriptResult(
              text = enhancedText,
              enhanced = true,
              engineLabel = "Enhanced • ${gemma.displayName}"
            )
          }
        }
      } finally {
        withContext(Dispatchers.Main) {
          loadingStatus.remove(filePath)
        }
      }
    }
  }

  private suspend fun runGemma4PlusPipeline(
    fileSource: CryptoFile,
    onStatus: (String) -> Unit,
  ): FlexVoiceTranscriptResult {
    val gemmaModel = FlexLocalAiManager.findGemma4E2bModel()
      ?: return FlexVoiceTranscriptResult(
        text = "Error: Gemma 4 E2B (Plus) is not downloaded.",
        enhanced = false,
        engineLabel = "Gemma 4 E2B (Plus)",
        isError = true
      )

    // 1. Пробуем прямой нативный аудиовход Gemma 4 E2B (Plus)
    onStatus("Decoding audio for Gemma 4...")
    val wavRes = FlexVoicePlatformEngine.decodeTo16kMonoWav(fileSource)
    val wavFile = wavRes.getOrNull()
    var directAudioError: String? = null

    if (wavFile != null) {
      try {
        if (FlexLocalAiRuntime.supportsNativeAudio) {
          onStatus("Listening with Gemma 4 E2B (Plus)...")
          val direct = FlexLocalAiManager.transcribeAudioWithGemma4(wavFile.absolutePath)
          val directText = direct.getOrNull()
          if (!directText.isNullOrBlank()) {
            return FlexVoiceTranscriptResult(
              text = directText,
              enhanced = true,
              engineLabel = "Gemma 4 E2B (Plus)"
            )
          }
          directAudioError = direct.exceptionOrNull()?.message
        }
      } finally {
        runCatching { wavFile.delete() }
      }
    } else {
      directAudioError = wavRes.exceptionOrNull()?.message
    }

    // 2. Fallback: Whisper (Base / Tiny) + улучшение смысла и пунктуации через Gemma 4 E2B (Plus)
    val whisperFallback = installedWhisperFallback()
      ?: return FlexVoiceTranscriptResult(
        text = "Error: Direct audio unavailable (${directAudioError ?: "no audio projector"}). Download Whisper Tiny (~105 MB) to pair with Gemma 4 E2B (Plus).",
        enhanced = false,
        engineLabel = "Gemma 4 E2B (Plus)",
        isError = true
      )

    onStatus("Transcribing (${whisperFallback.badge})...")
    val whisperRes = FlexVoicePlatformEngine.transcribeWithWhisper(fileSource, whisperFallback, onStatus)
    val rawText = whisperRes.getOrElse { err ->
      return FlexVoiceTranscriptResult(
        text = "Error: ${err.message ?: "Recognition failed"}",
        enhanced = false,
        engineLabel = "Gemma 4 E2B (Plus)",
        isError = true
      )
    }

    if (rawText.isBlank() || rawText == "[No speech detected]") {
      return FlexVoiceTranscriptResult(
        text = "[No speech detected]",
        enhanced = false,
        engineLabel = whisperFallback.displayName
      )
    }

    onStatus("Enhancing with Gemma 4 E2B (Plus)...")
    val enhancedRes = FlexLocalAiManager.enhanceVoiceTranscriptLocal(rawText, gemmaModel.filePath)
    val enhancedText = enhancedRes.getOrNull()
    return if (!enhancedText.isNullOrBlank()) {
      FlexVoiceTranscriptResult(
        text = enhancedText,
        enhanced = true,
        engineLabel = "Enhanced • Gemma 4 E2B (Plus)"
      )
    } else {
      FlexVoiceTranscriptResult(
        text = rawText,
        enhanced = false,
        engineLabel = whisperFallback.displayName
      )
    }
  }

  private suspend fun runWhisperPipeline(
    fileSource: CryptoFile,
    model: FlexVoiceModelType,
    useEnhanced: Boolean,
    onStatus: (String) -> Unit,
  ): FlexVoiceTranscriptResult {
    val whisperRes = FlexVoicePlatformEngine.transcribeWithWhisper(fileSource, model, onStatus)
    val rawText = whisperRes.getOrElse { err ->
      return FlexVoiceTranscriptResult(
        text = "Error: ${err.message ?: "Recognition failed"}",
        enhanced = false,
        engineLabel = model.displayName,
        isError = true
      )
    }

    if (!useEnhanced || rawText.isBlank() || rawText == "[No speech detected]") {
      return FlexVoiceTranscriptResult(
        text = rawText.ifBlank { "[No speech detected]" },
        enhanced = false,
        engineLabel = model.displayName
      )
    }

    val enhancer = FlexLocalAiManager.findGemma4E2bModel() ?: FlexLocalAiManager.activeModel()
    if (enhancer == null || !FlexLocalAiRuntime.isSupported) {
      return FlexVoiceTranscriptResult(
        text = rawText,
        enhanced = false,
        engineLabel = model.displayName
      )
    }

    onStatus("Enhancing with ${enhancer.displayName}...")
    val enhancedRes = FlexLocalAiManager.enhanceVoiceTranscriptLocal(rawText, enhancer.filePath)
    val enhancedText = enhancedRes.getOrNull()
    return if (!enhancedText.isNullOrBlank()) {
      FlexVoiceTranscriptResult(
        text = enhancedText,
        enhanced = true,
        engineLabel = "Enhanced • ${enhancer.displayName}"
      )
    } else {
      FlexVoiceTranscriptResult(
        text = rawText,
        enhanced = false,
        engineLabel = model.displayName
      )
    }
  }

  private fun configFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, CONFIG_FILE)
  }

  private fun loadConfigLocked() {
    val f = configFile()
    if (f.exists()) {
      runCatching {
        val obj = json.parseToJsonElement(f.readText()) as? JsonObject ?: return
        _preferredModel.value = FlexVoiceModelType.fromId((obj["preferredModel"] as? JsonPrimitive)?.contentOrNull)
        _enhancedEnabled.value = (obj["enhancedEnabled"] as? JsonPrimitive)?.booleanOrNull == true
        return
      }
    }
    // Миграция настройки с прошлого Android-хранилища simplex_whisper
    val legacyId = FlexVoicePlatformEngine.readLegacyPreferredModelId()
    val candidate = FlexVoiceModelType.fromId(legacyId)
    _preferredModel.value = if (isModelAvailable(candidate)) {
      candidate
    } else {
      installedWhisperFallback() ?: FlexVoiceModelType.TINY
    }
  }

  private fun saveConfigLocked() {
    runCatching {
      val root = buildJsonObject {
        put("preferredModel", _preferredModel.value.id)
        put("enhancedEnabled", _enhancedEnabled.value)
      }
      configFile().writeText(root.toString())
    }
  }
}

/**
 * Записывает массив float-сэмплов [-1f..1f] в стандартный 16-bit mono PCM WAV (16 kHz).
 */
fun writePcm16MonoWav(samples: FloatArray, sampleRate: Int, outFile: File) {
  val dataSize = samples.size * 2
  val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
    put("RIFF".toByteArray(Charsets.US_ASCII))
    putInt(36 + dataSize)
    put("WAVE".toByteArray(Charsets.US_ASCII))
    put("fmt ".toByteArray(Charsets.US_ASCII))
    putInt(16) // PCM chunk size
    putShort(1) // PCM format
    putShort(1) // mono
    putInt(sampleRate)
    putInt(sampleRate * 2) // byte rate
    putShort(2) // block align
    putShort(16) // bits per sample
    put("data".toByteArray(Charsets.US_ASCII))
    putInt(dataSize)
  }
  FileOutputStream(outFile).use { fos ->
    fos.write(header.array())
    val pcmBytes = ByteArray(dataSize)
    var outIdx = 0
    for (s in samples) {
      val clamped = (s.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
      pcmBytes[outIdx++] = (clamped and 0xFF).toByte()
      pcmBytes[outIdx++] = ((clamped ushr 8) and 0xFF).toByte()
    }
    fos.write(pcmBytes)
  }
}

/**
 * Читает PCM WAV (8/16/32-bit, mono/stereo) и ресемплит в 16 kHz mono FloatArray.
 */
fun readWavTo16kMonoSamples(wavFile: File): FloatArray {
  val bytes = wavFile.readBytes()
  if (bytes.size < 44) return FloatArray(0)
  val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
  if (
    bytes[0].toInt().toChar() != 'R' || bytes[1].toInt().toChar() != 'I' ||
    bytes[2].toInt().toChar() != 'F' || bytes[3].toInt().toChar() != 'F'
  ) {
    return FloatArray(0)
  }

  var pos = 12
  var audioFormat = 1
  var channels = 1
  var sampleRate = 16000
  var bitsPerSample = 16
  var dataOffset = -1
  var dataSize = 0

  while (pos + 8 <= bytes.size) {
    val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
    val chunkSize = bb.getInt(pos + 4)
    val contentPos = pos + 8
    if (chunkSize < 0 || contentPos + chunkSize > bytes.size) break
    when (chunkId) {
      "fmt " -> {
        if (chunkSize >= 16) {
          audioFormat = bb.getShort(contentPos).toInt() and 0xFFFF
          channels = (bb.getShort(contentPos + 2).toInt() and 0xFFFF).coerceAtLeast(1)
          sampleRate = bb.getInt(contentPos + 4).coerceAtLeast(1)
          bitsPerSample = bb.getShort(contentPos + 14).toInt() and 0xFFFF
        }
      }
      "data" -> {
        dataOffset = contentPos
        dataSize = chunkSize
        break
      }
    }
    pos = contentPos + chunkSize + (chunkSize and 1)
  }

  if (dataOffset < 0 || dataSize <= 0) return FloatArray(0)
  val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
  val frameBytes = bytesPerSample * channels
  val frameCount = dataSize / frameBytes
  if (frameCount <= 0) return FloatArray(0)

  val mono = FloatArray(frameCount)
  for (f in 0 until frameCount) {
    val frameStart = dataOffset + f * frameBytes
    var sum = 0f
    for (c in 0 until channels) {
      val sPos = frameStart + c * bytesPerSample
      val v = when {
        audioFormat == 3 && bitsPerSample == 32 -> bb.getFloat(sPos)
        bitsPerSample == 16 -> bb.getShort(sPos) / 32768f
        bitsPerSample == 8 -> ((bytes[sPos].toInt() and 0xFF) - 128) / 128f
        else -> 0f
      }
      sum += v
    }
    mono[f] = (sum / channels).coerceIn(-1f, 1f)
  }

  if (sampleRate == 16000) return mono

  val ratio = sampleRate.toDouble() / 16000.0
  val outLen = (mono.size / ratio).toInt().coerceAtLeast(1)
  val resampled = FloatArray(outLen)
  for (i in 0 until outLen) {
    val srcPos = i * ratio
    val idx = srcPos.toInt().coerceIn(0, mono.lastIndex)
    val nextIdx = (idx + 1).coerceIn(0, mono.lastIndex)
    val frac = (srcPos - idx).toFloat()
    resampled[i] = mono[idx] * (1f - frac) + mono[nextIdx] * frac
  }
  return resampled
}

/**
 * Нарезает длинное голосовое сообщение на фрагменты до 29 секунд по точкам тишины.
 */
fun splitAudioIntoChunks(samples: FloatArray, sampleRate: Int = 16000): List<FloatArray> {
  val maxChunkSamples = 29 * sampleRate
  if (samples.size <= maxChunkSamples) return listOf(samples)

  val chunks = mutableListOf<FloatArray>()
  var startIndex = 0
  while (startIndex < samples.size) {
    val remaining = samples.size - startIndex
    if (remaining <= maxChunkSamples) {
      chunks.add(samples.copyOfRange(startIndex, samples.size))
      break
    }
    val searchStart = startIndex + (22 * sampleRate)
    val searchEnd = startIndex + maxChunkSamples
    val windowSize = sampleRate / 10
    var minEnergy = Float.MAX_VALUE
    var bestSplitIndex = startIndex + maxChunkSamples
    var i = searchStart
    while (i + windowSize <= searchEnd) {
      var energy = 0f
      for (j in 0 until windowSize) {
        val s = samples[i + j]
        energy += s * s
      }
      if (energy < minEnergy) {
        minEnergy = energy
        bestSplitIndex = i + (windowSize / 2)
      }
      i += windowSize
    }
    chunks.add(samples.copyOfRange(startIndex, bestSplitIndex))
    startIndex = bestSplitIndex
  }
  return chunks
}
