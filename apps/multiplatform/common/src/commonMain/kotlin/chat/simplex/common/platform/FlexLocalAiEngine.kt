package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

enum class LocalAiBackendPref(val id: String, val label: String) {
  AUTO("auto", "Auto (GPU → CPU)"),
  CPU("cpu", "CPU (XNNPACK)"),
  GPU("gpu", "GPU (OpenCL)");

  companion object {
    fun fromId(id: String?): LocalAiBackendPref = entries.firstOrNull { it.id == id } ?: AUTO
  }
}

data class LocalAiModelPreset(
  val id: String,
  val displayName: String,
  val fileName: String,
  val sizeLabel: String,
  val description: String,
  val downloadUrl: String,
)

data class LocalAiInstalledModel(
  val fileName: String,
  val filePath: String,
  val displayName: String,
  val sizeBytes: Long,
)

data class LocalAiDownloadProgress(
  val presetId: String,
  val fileName: String,
  val downloadedBytes: Long,
  val totalBytes: Long,
) {
  val fraction: Float
    get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else -1f
}

data class FlexLocalAiConfig(
  val selectedModelPath: String = "",
  val backendPref: LocalAiBackendPref = LocalAiBackendPref.AUTO,
)

expect object FlexLocalAiRuntime {
  val isSupported: Boolean
  val activeBackendName: String

  suspend fun generate(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    temperature: Double,
  ): String

  suspend fun unload()
}

object FlexLocalAiManager {
  private const val CONFIG_FILE = "flex_local_ai_config.json"
  private const val MODELS_DIR = "flex_local_ai_models"

  val presets: List<LocalAiModelPreset> = listOf(
    LocalAiModelPreset(
      id = "qwen3-0.6b",
      displayName = "Qwen3 0.6B (Fast)",
      fileName = "Qwen3-0.6B.litertlm",
      sizeLabel = "~610 MB",
      description = "Ultra-fast & light. Best for instant orthography checks and short rewrites.",
      downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm"
    ),
    LocalAiModelPreset(
      id = "gemma4-e2b",
      displayName = "Gemma 4 E2B (Recommended)",
      fileName = "gemma-4-E2B-it.litertlm",
      sizeLabel = "~2.6 GB",
      description = "Great Russian & English quality for tone rewriting and grammar.",
      downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
    ),
    LocalAiModelPreset(
      id = "gemma4-e4b",
      displayName = "Gemma 4 E4B (High Quality)",
      fileName = "gemma-4-E4B-it.litertlm",
      sizeLabel = "~3.65 GB",
      description = "Maximum on-device writing & nuance quality (needs 8+ GB RAM).",
      downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"
    ),
  )

  private val localJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = false
  }

  private val lock = Any()
  private var loaded = false

  private val _configState = mutableStateOf(FlexLocalAiConfig())
  val configState: State<FlexLocalAiConfig> = _configState

  private val _installedModels = mutableStateOf<List<LocalAiInstalledModel>>(emptyList())
  val installedModelsState: State<List<LocalAiInstalledModel>> = _installedModels

  private val _downloadProgress = mutableStateOf<LocalAiDownloadProgress?>(null)
  val downloadProgressState: State<LocalAiDownloadProgress?> = _downloadProgress

  private val _isModelLoadedInRam = mutableStateOf(false)
  val isModelLoadedInRamState: State<Boolean> = _isModelLoadedInRam

  private var activeDownloadJob: Job? = null

  fun ensureLoaded() {
    if (loaded) return
    synchronized(lock) {
      if (loaded) return
      loaded = true
      loadConfigLocked()
      scanInstalledModelsLocked()
    }
  }

  fun refreshInstalledModels() {
    ensureLoaded()
    synchronized(lock) {
      scanInstalledModelsLocked()
    }
  }

  fun modelsDir(): File {
    val dir = File(getAppFilePath(MODELS_DIR))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  fun activeModel(): LocalAiInstalledModel? {
    ensureLoaded()
    val installed = _installedModels.value
    if (installed.isEmpty()) return null
    val selectedPath = _configState.value.selectedModelPath
    return installed.firstOrNull { it.filePath == selectedPath } ?: installed.first()
  }

  val hasReadyModel: Boolean
    get() = activeModel() != null

  fun selectModel(filePath: String) {
    ensureLoaded()
    val updated = _configState.value.copy(selectedModelPath = filePath)
    _configState.value = updated
    synchronized(lock) { saveConfigLocked(updated) }
  }

  fun setBackendPref(pref: LocalAiBackendPref) {
    ensureLoaded()
    val updated = _configState.value.copy(backendPref = pref)
    _configState.value = updated
    synchronized(lock) { saveConfigLocked(updated) }
  }

  suspend fun unloadModelFromRam() {
    FlexLocalAiRuntime.unload()
    _isModelLoadedInRam.value = false
  }

  suspend fun deleteModel(filePath: String) {
    if (_configState.value.selectedModelPath == filePath) {
      unloadModelFromRam()
    }
    withContext(Dispatchers.IO) {
      runCatching { File(filePath).delete() }
    }
    synchronized(lock) {
      scanInstalledModelsLocked()
      if (_configState.value.selectedModelPath == filePath) {
        val next = _installedModels.value.firstOrNull()?.filePath.orEmpty()
        val updated = _configState.value.copy(selectedModelPath = next)
        _configState.value = updated
        saveConfigLocked(updated)
      }
    }
  }

  fun cancelDownload() {
    activeDownloadJob?.cancel()
    activeDownloadJob = null
    _downloadProgress.value = null
  }

  suspend fun downloadPreset(preset: LocalAiModelPreset): Result<LocalAiInstalledModel> = withContext(Dispatchers.IO) {
    val currentJob = currentCoroutineContext()[Job]
    activeDownloadJob = currentJob
    val targetFile = File(modelsDir(), preset.fileName)
    val tmpFile = File(modelsDir(), "${preset.fileName}.part")

    runCatching {
      var urlStr = preset.downloadUrl
      var conn: HttpURLConnection? = null
      var redirects = 0
      while (redirects < 6) {
        val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          instanceFollowRedirects = false
          connectTimeout = 25_000
          readTimeout = 60_000
          setRequestProperty("User-Agent", "SimpleX-FLEX/LocalAI")
        }
        val code = c.responseCode
        if (code in listOf(301, 302, 303, 307, 308)) {
          val next = c.getHeaderField("Location")
          c.disconnect()
          if (next.isNullOrBlank()) error("Invalid redirect while downloading ${preset.displayName}.")
          urlStr = if (next.startsWith("http")) next else URL(URL(urlStr), next).toString()
          redirects++
          continue
        }
        if (code !in 200..299) {
          c.disconnect()
          error("Download failed (HTTP $code).")
        }
        conn = c
        break
      }
      val activeConn = conn ?: error("Too many redirects while downloading ${preset.displayName}.")
      val total = activeConn.contentLengthLong

      try {
        var downloaded = 0L
        var lastUiUpdateMs = 0L
        withContext(Dispatchers.Main) {
          _downloadProgress.value = LocalAiDownloadProgress(preset.id, preset.fileName, 0L, total)
        }
        BufferedInputStream(activeConn.inputStream, 32 * 1024).use { input ->
          FileOutputStream(tmpFile).use { output ->
            val buf = ByteArray(32 * 1024)
            while (currentCoroutineContext().isActive) {
              val read = input.read(buf)
              if (read <= 0) break
              output.write(buf, 0, read)
              downloaded += read
              val now = System.currentTimeMillis()
              if (now - lastUiUpdateMs >= 250L) {
                lastUiUpdateMs = now
                val snap = downloaded
                withContext(Dispatchers.Main) {
                  _downloadProgress.value = LocalAiDownloadProgress(preset.id, preset.fileName, snap, total)
                }
              }
            }
          }
        }
        if (!currentCoroutineContext().isActive) {
          tmpFile.delete()
          throw CancellationException()
        }
        if (targetFile.exists()) targetFile.delete()
        if (!tmpFile.renameTo(targetFile)) {
          tmpFile.copyTo(targetFile, overwrite = true)
          tmpFile.delete()
        }
      } catch (t: Throwable) {
        tmpFile.delete()
        throw t
      } finally {
        runCatching { activeConn.disconnect() }
        withContext(Dispatchers.Main) {
          _downloadProgress.value = null
          if (activeDownloadJob == currentJob) activeDownloadJob = null
        }
      }

      synchronized(lock) {
        scanInstalledModelsLocked()
      }
      selectModel(targetFile.absolutePath)
      _installedModels.value.firstOrNull { it.filePath == targetFile.absolutePath }
        ?: LocalAiInstalledModel(targetFile.name, targetFile.absolutePath, preset.displayName, targetFile.length())
    }
  }

  /**
   * Импорт уже скачанного .litertlm файла с устройства пользователя
   */
  suspend fun importLocalModelUri(uri: URI): Result<LocalAiInstalledModel> = withContext(Dispatchers.IO) {
    runCatching {
      val name = resolveFileName(uri).orEmpty().ifBlank { "custom_model_${System.currentTimeMillis()}.litertlm" }
      if (!name.endsWith(".litertlm", ignoreCase = true) && !name.endsWith(".task", ignoreCase = true)) {
        error("Select a .litertlm model file.")
      }
      val outFile = File(modelsDir(), name)
      val input = openStreamForUri(uri) ?: error("Cannot open selected model file.")
      BufferedInputStream(input, 32 * 1024).use { bis ->
        FileOutputStream(outFile).use { fos ->
          bis.copyTo(fos, bufferSize = 32 * 1024)
        }
      }
      synchronized(lock) { scanInstalledModelsLocked() }
      selectModel(outFile.absolutePath)
      _installedModels.value.first { it.filePath == outFile.absolutePath }
    }
  }

  // =========================================================================
  // ЛОКАЛЬНЫЕ ФУНКЦИИ ДЛЯ AI HELPER (БЕЗ ИНТЕРНЕТА И БЕЗ API-ЛИМИТОВ)
  // =========================================================================
  suspend fun rewriteWithStyleLocal(
    draftText: String,
    style: AiWritingStyle?,
    customInstruction: String = "",
  ): Result<String> {
    ensureLoaded()
    if (!FlexLocalAiRuntime.isSupported) {
      return Result.failure(IllegalStateException("On-device LiteRT-LM runtime is available on Android."))
    }
    val model = activeModel()
      ?: return Result.failure(IllegalStateException("Download or select a local .litertlm model first."))

    val cleanDraft = draftText.trim()
    val custom = customInstruction.trim()
    if (cleanDraft.isEmpty() && custom.isEmpty()) {
      return Result.failure(IllegalArgumentException("Enter message text or a writing instruction first."))
    }

    val sysPrompt =
      "You are a fast on-device writing assistant in a private messenger. " +
        "Return ONLY the final ready-to-send message text in the user's language, with no quotes, no preamble, and no explanations."

    val userPrompt = if (cleanDraft.isNotEmpty()) {
      val instruction = buildString {
        if (style != null) append(style.instruction)
        if (custom.isNotEmpty()) {
          if (isNotEmpty()) append(" ")
          append("Additional instruction: $custom")
        }
      }
      "$instruction\n\nOriginal message:\n$cleanDraft"
    } else {
      "Write a short, natural message for this request: $custom"
    }

    return runCatching {
      val raw = FlexLocalAiRuntime.generate(
        modelPath = model.filePath,
        backendPref = _configState.value.backendPref,
        systemPrompt = sysPrompt,
        userPrompt = userPrompt,
        temperature = 0.55
      )
      _isModelLoadedInRam.value = true
      stripModelArtifacts(raw)
    }
  }

  suspend fun checkOrthographyLocal(draftText: String): Result<AiOrthographyResult> {
    ensureLoaded()
    if (!FlexLocalAiRuntime.isSupported) {
      return Result.failure(IllegalStateException("On-device LiteRT-LM runtime is available on Android."))
    }
    val model = activeModel()
      ?: return Result.failure(IllegalStateException("Download or select a local .litertlm model first."))

    val cleanDraft = draftText.trim()
    if (cleanDraft.isEmpty()) {
      return Result.failure(IllegalArgumentException("Type some text in the message bar first."))
    }

    val sysPrompt =
      "You are a strict orthography, spelling, grammar, and punctuation checker. " +
        "Keep the exact original language, meaning, and tone. " +
        "Respond ONLY with valid JSON: {\"corrected\":\"...\",\"summary\":\"short 1-sentence summary in the same language\"}."

    return runCatching {
      val raw = FlexLocalAiRuntime.generate(
        modelPath = model.filePath,
        backendPref = _configState.value.backendPref,
        systemPrompt = sysPrompt,
        userPrompt = "Fix spelling, grammar, and punctuation:\n$cleanDraft",
        temperature = 0.15
      )
      _isModelLoadedInRam.value = true
      val cleaned = stripModelArtifacts(raw)
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()

      val jsonSlice = extractJsonObjectSlice(cleaned)
      val parsed = runCatching { localJson.parseToJsonElement(jsonSlice).asLocalObj() }.getOrNull()
      val corrected = parsed?.get("corrected").asLocalStr()?.trim()?.ifEmpty { cleanDraft }
        ?: cleaned.ifEmpty { cleanDraft }
      val summary = parsed?.get("summary").asLocalStr()?.trim().orEmpty()
      val changed = corrected != cleanDraft
      AiOrthographyResult(
        correctedText = corrected,
        summary = summary.ifEmpty { if (changed) "Spelling and punctuation improved (local AI)." else "No mistakes found." },
        hasChanges = changed
      )
    }
  }

  private fun stripModelArtifacts(raw: String): String {
    var text = raw.trim()
    // Вырезаем <think>...</think> или <thought>...</thought>, если модель генерирует рассуждения
    text = text.replace(Regex("(?s)<think>.*?</think>"), "")
    text = text.replace(Regex("(?s)<thought>.*?</thought>"), "")
    text = text.trim()
    if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"") && !text.startsWith("{\"")) {
      text = text.substring(1, text.length - 1).trim()
    }
    return text
  }

  private fun extractJsonObjectSlice(s: String): String {
    val start = s.indexOf('{')
    val end = s.lastIndexOf('}')
    return if (start >= 0 && end > start) s.substring(start, end + 1) else s
  }

  private fun scanInstalledModelsLocked() {
    val dir = modelsDir()
    val files = dir.listFiles()?.filter { f ->
      f.isFile && f.length() > 1024L && (
        f.name.endsWith(".litertlm", ignoreCase = true) ||
          f.name.endsWith(".task", ignoreCase = true)
        )
    }.orEmpty().sortedBy { it.name.lowercase() }

    val list = files.map { f ->
      val preset = presets.firstOrNull { it.fileName.equals(f.name, ignoreCase = true) }
      LocalAiInstalledModel(
        fileName = f.name,
        filePath = f.absolutePath,
        displayName = preset?.displayName ?: f.nameWithoutExtension,
        sizeBytes = f.length()
      )
    }
    _installedModels.value = list

    val curPath = _configState.value.selectedModelPath
    if (curPath.isBlank() && list.isNotEmpty()) {
      val updated = _configState.value.copy(selectedModelPath = list.first().filePath)
      _configState.value = updated
      saveConfigLocked(updated)
    }
  }

  private fun settingsDir(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun loadConfigLocked() {
    runCatching {
      val f = File(settingsDir(), CONFIG_FILE)
      if (!f.exists()) return
      val obj = localJson.parseToJsonElement(f.readText()).asLocalObj() ?: return
      _configState.value = FlexLocalAiConfig(
        selectedModelPath = obj["selectedModelPath"].asLocalStr().orEmpty(),
        backendPref = LocalAiBackendPref.fromId(obj["backendPref"].asLocalStr())
      )
    }
  }

  private fun saveConfigLocked(cfg: FlexLocalAiConfig) {
    runCatching {
      val root = buildJsonObject {
        put("selectedModelPath", cfg.selectedModelPath)
        put("backendPref", cfg.backendPref.id)
      }
      File(settingsDir(), CONFIG_FILE).writeText(root.toString())
    }
  }

  private fun resolveFileName(uri: URI): String? {
    if (uri.scheme.equals("content", ignoreCase = true)) {
      val queried = runCatching {
        val appClass = Class.forName("android.app.ActivityThread")
        val app = appClass.getMethod("currentApplication").invoke(null) ?: return@runCatching null
        val resolver = app.javaClass.getMethod("getContentResolver").invoke(app) ?: return@runCatching null
        val uriClass = Class.forName("android.net.Uri")
        val androidUri = uriClass.getMethod("parse", String::class.java).invoke(null, uri.toString())
        val queryMethod = resolver.javaClass.getMethod(
          "query", uriClass, Array<String>::class.java, String::class.java, Array<String>::class.java, String::class.java
        )
        val cursor = queryMethod.invoke(resolver, androidUri, arrayOf("_display_name"), null, null, null) ?: return@runCatching null
        try {
          val ok = cursor.javaClass.getMethod("moveToFirst").invoke(cursor) as? Boolean ?: false
          if (ok) {
            val idx = cursor.javaClass.getMethod("getColumnIndex", String::class.java).invoke(cursor, "_display_name") as? Int ?: -1
            if (idx >= 0) cursor.javaClass.getMethod("getString", Int::class.javaPrimitiveType).invoke(cursor, idx) as? String else null
          } else null
        } finally {
          runCatching { cursor.javaClass.getMethod("close").invoke(cursor) }
        }
      }.getOrNull()
      if (!queried.isNullOrBlank()) return queried
    }
    return (uri.path ?: uri.schemeSpecificPart)?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
  }

  private fun openStreamForUri(uri: URI) = when (uri.scheme?.lowercase().orEmpty()) {
    "file", "" -> runCatching { File(uri).inputStream() }.getOrElse { File(uri.path).inputStream() }
    "content" -> runCatching {
      val appClass = Class.forName("android.app.ActivityThread")
      val app = appClass.getMethod("currentApplication").invoke(null) ?: return@runCatching null
      val resolver = app.javaClass.getMethod("getContentResolver").invoke(app) ?: return@runCatching null
      val uriClass = Class.forName("android.net.Uri")
      val androidUri = uriClass.getMethod("parse", String::class.java).invoke(null, uri.toString())
      resolver.javaClass.getMethod("openInputStream", uriClass).invoke(resolver, androidUri) as? java.io.InputStream
    }.getOrNull()
    else -> runCatching { URL(uri.toString()).openStream() }.getOrNull()
  }
}

private fun kotlinx.serialization.json.JsonElement?.asLocalObj(): JsonObject? = this as? JsonObject
private fun kotlinx.serialization.json.JsonElement?.asLocalStr(): String? = (this as? JsonPrimitive)?.contentOrNull
