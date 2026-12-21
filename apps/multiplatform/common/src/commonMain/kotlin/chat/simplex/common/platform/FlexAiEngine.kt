package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

enum class AiWireProtocol {
  OPENAI_COMPATIBLE,
  GEMINI,
  ANTHROPIC,
}

enum class AiProvider(
  val id: String,
  val displayName: String,
  val shortName: String,
  val protocol: AiWireProtocol,
  val defaultBaseUrl: String,
  val defaultChatModel: String,
  val presetChatModels: List<String>,
  val defaultImageModel: String?,
  val defaultVideoModel: String?,
  val supportsVision: Boolean = true,
  val keyHint: String = "API Key",
) {
  OPENAI(
    id = "openai",
    displayName = "OpenAI",
    shortName = "OpenAI",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.openai.com/v1",
    defaultChatModel = "gpt-4.1",
    presetChatModels = listOf("gpt-4.1", "gpt-4.1-mini", "gpt-4o", "o3", "o4-mini"),
    defaultImageModel = "gpt-image-1",
    defaultVideoModel = null,
    keyHint = "sk-proj-..."
  ),
  GEMINI(
    id = "gemini",
    displayName = "Google Gemini",
    shortName = "Gemini",
    protocol = AiWireProtocol.GEMINI,
    defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
    defaultChatModel = "gemini-3.8-flash",
    presetChatModels = listOf(
      "gemini-4-neon",
      "gemini-helium",
      "gemini-3.8-flash",
      "gemini-2.5-flash"
    ),
    defaultImageModel = "gemini-3.1-flash-image",
    defaultVideoModel = "gemini-omni-1.2-flash",
    keyHint = "AIza..."
  ),
  ANTHROPIC(
    id = "anthropic",
    displayName = "Anthropic Claude",
    shortName = "Claude",
    protocol = AiWireProtocol.ANTHROPIC,
    defaultBaseUrl = "https://api.anthropic.com/v1",
    defaultChatModel = "claude-sonnet-4-20250514",
    presetChatModels = listOf(
      "claude-sonnet-4-20250514",
      "claude-opus-4-20250514",
      "claude-3-7-sonnet-latest",
      "claude-3-5-haiku-latest"
    ),
    defaultImageModel = null,
    defaultVideoModel = null,
    keyHint = "sk-ant-..."
  ),
  DEEPSEEK(
    id = "deepseek",
    displayName = "DeepSeek",
    shortName = "DeepSeek",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.deepseek.com/v1",
    defaultChatModel = "deepseek-chat",
    presetChatModels = listOf("deepseek-chat", "deepseek-reasoner"),
    defaultImageModel = null,
    defaultVideoModel = null,
    supportsVision = false,
    keyHint = "sk-..."
  ),
  OPENROUTER(
    id = "openrouter",
    displayName = "OpenRouter",
    shortName = "OpenRouter",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://openrouter.ai/api/v1",
    defaultChatModel = "google/gemini-2.5-flash",
    presetChatModels = listOf(
      "google/gemini-2.5-pro",
      "google/gemini-2.5-flash",
      "anthropic/claude-sonnet-4",
      "openai/gpt-4.1",
      "deepseek/deepseek-r1"
    ),
    defaultImageModel = "google/gemini-3.1-flash-image",
    defaultVideoModel = null,
    keyHint = "sk-or-v1-..."
  ),
  XAI(
    id = "xai",
    displayName = "xAI Grok",
    shortName = "Grok",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.x.ai/v1",
    defaultChatModel = "grok-3",
    presetChatModels = listOf("grok-3", "grok-3-mini", "grok-2-vision-1212"),
    defaultImageModel = "grok-2-image",
    defaultVideoModel = null,
    keyHint = "xai-..."
  ),
  GROQ(
    id = "groq",
    displayName = "Groq",
    shortName = "Groq",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.groq.com/openai/v1",
    defaultChatModel = "llama-3.3-70b-versatile",
    presetChatModels = listOf(
      "llama-3.3-70b-versatile",
      "meta-llama/llama-4-scout-17b-16e-instruct",
      "deepseek-r1-distill-llama-70b",
      "qwen-qwq-32b"
    ),
    defaultImageModel = null,
    defaultVideoModel = null,
    keyHint = "gsk_..."
  ),
  MISTRAL(
    id = "mistral",
    displayName = "Mistral AI",
    shortName = "Mistral",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.mistral.ai/v1",
    defaultChatModel = "mistral-large-latest",
    presetChatModels = listOf("mistral-large-latest", "mistral-small-latest", "pixtral-large-latest", "codestral-latest"),
    defaultImageModel = null,
    defaultVideoModel = null,
    keyHint = "Mistral API Key"
  ),
  PERPLEXITY(
    id = "perplexity",
    displayName = "Perplexity",
    shortName = "Perplexity",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "https://api.perplexity.ai",
    defaultChatModel = "sonar-pro",
    presetChatModels = listOf("sonar-pro", "sonar", "sonar-reasoning-pro", "sonar-deep-research"),
    defaultImageModel = null,
    defaultVideoModel = null,
    supportsVision = false,
    keyHint = "pplx-..."
  ),
  CUSTOM(
    id = "custom",
    displayName = "Custom / OpenAI API",
    shortName = "Custom AI",
    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
    defaultBaseUrl = "http://127.0.0.1:11434/v1",
    defaultChatModel = "llama3.2",
    presetChatModels = listOf("llama3.2", "qwen2.5", "gemma3"),
    defaultImageModel = "dall-e-3",
    defaultVideoModel = null,
    keyHint = "Optional API Key"
  );

  companion object {
    fun fromId(id: String?): AiProvider = entries.firstOrNull { it.id == id } ?: OPENAI

    fun detectFromKey(rawKey: String): AiProvider? {
      val k = rawKey.trim()
      if (k.isEmpty()) return null
      return when {
        k.startsWith("AIza") -> GEMINI
        k.startsWith("sk-ant-") -> ANTHROPIC
        k.startsWith("sk-or-") -> OPENROUTER
        k.startsWith("xai-") -> XAI
        k.startsWith("gsk_") -> GROQ
        k.startsWith("pplx-") -> PERPLEXITY
        k.startsWith("sk-proj-") -> OPENAI
        k.startsWith("sk-svcacct-") -> OPENAI
        else -> null
      }
    }
  }
}

enum class AiWritingStyle(val label: String, val instruction: String) {
  POLISHED("Natural & Clear", "Improve clarity, flow, and readability while keeping the original meaning and language."),
  FORMAL("Formal", "Rewrite in a polite, formal, professional tone in the same language."),
  CASUAL("Casual", "Rewrite in a relaxed, friendly, conversational tone in the same language."),
  CONCISE("Shorter", "Make the message significantly shorter and more concise while preserving all key points in the same language."),
  EXPAND("Detailed", "Expand the message to be clearer and more detailed while staying natural in the same language."),
  PERSUASIVE("Confident", "Rewrite in a confident, persuasive, well-structured tone in the same language."),
}

enum class AiMediaType(val label: String) {
  IMAGE("Image"),
  VIDEO("Video"),
}

enum class AiModelCategory(val label: String) {
  CHAT("Chat"),
  IMAGE("Image"),
  VIDEO("Video"),
}

data class AiModelInfo(
  val id: String,
  val displayName: String,
  val description: String = "",
  val supportedMethods: List<String> = emptyList(),
  val outputModalities: List<String> = emptyList(),
) {
  val effectiveName: String
    get() = displayName.trim().ifEmpty { id }

  val hasDistinctDisplayName: Boolean
    get() = displayName.isNotBlank() && !displayName.trim().equals(id.trim(), ignoreCase = true)
}

data class AiProviderModels(
  val chat: List<AiModelInfo> = emptyList(),
  val image: List<AiModelInfo> = emptyList(),
  val video: List<AiModelInfo> = emptyList(),
  val fetchedFromApi: Boolean = false,
  val loadedFromCache: Boolean = false,
) {
  val hasAnyKnownCatalog: Boolean
    get() = fetchedFromApi || loadedFromCache

  fun forCategory(category: AiModelCategory): List<AiModelInfo> = when (category) {
    AiModelCategory.CHAT -> chat
    AiModelCategory.IMAGE -> image
    AiModelCategory.VIDEO -> video
  }

  fun findById(modelId: String): AiModelInfo? {
    if (modelId.isBlank()) return null
    return chat.firstOrNull { it.id == modelId }
      ?: image.firstOrNull { it.id == modelId }
      ?: video.firstOrNull { it.id == modelId }
  }
}

data class AiGeneratedMedia(
  val file: File,
  val mediaType: AiMediaType,
  val mimeType: String,
  val revisedPrompt: String? = null,
)

data class AiOrthographyResult(
  val correctedText: String,
  val summary: String,
  val hasChanges: Boolean,
)

data class AiChatMessage(
  val id: String,
  val role: String, // "user" | "assistant"
  val text: String,
  val thinking: String = "",
  val imagePath: String? = null,
  val videoPath: String? = null,
  val timestampMs: Long = Clock.System.now().toEpochMilliseconds(),
  val modelUsed: String? = null,
  val isError: Boolean = false,
)

data class AiChatSession(
  val id: String,
  val title: String,
  val createdAtMs: Long,
  val updatedAtMs: Long,
  val messages: List<AiChatMessage>,
)

data class FlexAiConfig(
  val activeProvider: AiProvider = AiProvider.OPENAI,
  val apiKeys: Map<AiProvider, String> = emptyMap(),
  val selectedModels: Map<AiProvider, String> = emptyMap(),
  val imageModels: Map<AiProvider, String> = emptyMap(),
  val videoModels: Map<AiProvider, String> = emptyMap(),
  val customBaseUrl: String = AiProvider.CUSTOM.defaultBaseUrl,
  val systemPrompt: String = "You are a helpful, concise, and direct AI assistant integrated into SimpleX FLEX.",
  val temperature: Double = 0.7,
) {
  val activeApiKey: String
    get() = apiKeys[activeProvider]?.trim().orEmpty()

  val isConfigured: Boolean
    get() = activeApiKey.isNotEmpty() || (activeProvider == AiProvider.CUSTOM && customBaseUrl.isNotBlank())

  val activeModel: String
    get() = selectedModels[activeProvider]?.takeIf { it.isNotBlank() } ?: activeProvider.defaultChatModel

  val activeBaseUrl: String
    get() = if (activeProvider == AiProvider.CUSTOM) {
      customBaseUrl.trim().trimEnd('/').ifEmpty { AiProvider.CUSTOM.defaultBaseUrl }
    } else {
      activeProvider.defaultBaseUrl.trimEnd('/')
    }

  val activeImageModel: String
    get() = imageModels[activeProvider]?.takeIf { it.isNotBlank() }
      ?: activeProvider.defaultImageModel
      ?: ""

  val activeVideoModel: String
    get() = videoModels[activeProvider]?.takeIf { it.isNotBlank() }
      ?: activeProvider.defaultVideoModel
      ?: ""
}

object FlexAiManager {
  private const val CONFIG_FILE = "flex_ai_config.json"
  private const val SESSIONS_FILE = "flex_ai_sessions.json"
  private const val MODELS_CACHE_FILE = "flex_ai_models_cache.json"
  private const val MODELS_CACHE_VERSION = 2L
  private const val MEDIA_DIR = "flex_ai_media"

  private const val MAX_INLINE_VIDEO_BYTES = 18L * 1024L * 1024L
  private const val MAX_GEMINI_FILES_API_VIDEO_BYTES = 100L * 1024L * 1024L
  private const val MAX_OPENAI_COMPAT_VIDEO_BYTES = 24L * 1024L * 1024L

  private val aiJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = false
  }

  private val lock = Any()
  private var loaded = false

  private val _configState = mutableStateOf(FlexAiConfig())
  val configState: State<FlexAiConfig> = _configState

  private val _sessions = mutableStateListOf<AiChatSession>()
  val sessions: List<AiChatSession> get() = _sessions

  private val _activeSessionId = mutableStateOf<String?>(null)
  val activeSessionId: State<String?> = _activeSessionId

  private val fetchedModelsByProvider = HashMap<AiProvider, AiProviderModels>()
  private val _fetchedModelsVersion = mutableStateOf(0)
  val fetchedModelsState: State<Int> = _fetchedModelsVersion

  val isOpenAsChat = mutableStateOf(false)

  fun ensureLoaded() {
    if (loaded) return
    synchronized(lock) {
      if (loaded) return
      loaded = true
      loadConfigLocked()
      loadModelsCacheLocked()
      loadSessionsLocked()
    }
  }

  fun currentConfig(): FlexAiConfig {
    ensureLoaded()
    return _configState.value
  }

  fun updateConfig(transform: (FlexAiConfig) -> FlexAiConfig) {
    ensureLoaded()
    val updated = transform(_configState.value)
    _configState.value = updated
    synchronized(lock) { saveConfigLocked(updated) }
  }

  fun setApiKey(provider: AiProvider, key: String, switchToProvider: Boolean = true) {
    val clean = key.trim()
    val prevKey = currentConfig().apiKeys[provider]?.trim().orEmpty()
    if (clean != prevKey) {
      synchronized(lock) {
        fetchedModelsByProvider.remove(provider)
        saveModelsCacheLocked()
      }
      _fetchedModelsVersion.value = _fetchedModelsVersion.value + 1
    }
    updateConfig { cfg ->
      val nextKeys = cfg.apiKeys.toMutableMap()
      if (clean.isEmpty()) nextKeys.remove(provider) else nextKeys[provider] = clean
      cfg.copy(
        activeProvider = if (switchToProvider) provider else cfg.activeProvider,
        apiKeys = nextKeys
      )
    }
  }

  fun setActiveProvider(provider: AiProvider) {
    updateConfig { it.copy(activeProvider = provider) }
  }

  fun setActiveModel(provider: AiProvider, modelId: String) {
    val clean = modelId.trim()
    if (clean.isEmpty()) return
    updateConfig { cfg ->
      val next = cfg.selectedModels.toMutableMap()
      next[provider] = clean
      cfg.copy(selectedModels = next)
    }
  }

  fun setImageModel(provider: AiProvider, modelId: String) {
    val clean = modelId.trim()
    updateConfig { cfg ->
      val next = cfg.imageModels.toMutableMap()
      if (clean.isEmpty()) next.remove(provider) else next[provider] = clean
      cfg.copy(imageModels = next)
    }
  }

  fun setVideoModel(provider: AiProvider, modelId: String) {
    val clean = modelId.trim()
    updateConfig { cfg ->
      val next = cfg.videoModels.toMutableMap()
      if (clean.isEmpty()) next.remove(provider) else next[provider] = clean
      cfg.copy(videoModels = next)
    }
  }

  fun getActiveSession(): AiChatSession {
    val currentId = _activeSessionId.value
    val existing = _sessions.firstOrNull { it.id == currentId }
    if (existing != null) return existing
    val first = _sessions.firstOrNull()
    if (first != null) return first
    val now = Clock.System.now().toEpochMilliseconds()
    return AiChatSession(
      id = "ai_${now}_default",
      title = "New AI Chat",
      createdAtMs = now,
      updatedAtMs = now,
      messages = emptyList()
    )
  }

  fun createNewSession(title: String = "New AI Chat"): AiChatSession {
    ensureLoaded()
    val now = Clock.System.now().toEpochMilliseconds()
    val session = AiChatSession(
      id = "ai_${now}_${(100..999).random()}",
      title = title,
      createdAtMs = now,
      updatedAtMs = now,
      messages = emptyList()
    )
    _sessions.add(0, session)
    _activeSessionId.value = session.id
    synchronized(lock) { saveSessionsLocked() }
    return session
  }

  fun selectSession(sessionId: String) {
    ensureLoaded()
    if (_sessions.any { it.id == sessionId }) {
      _activeSessionId.value = sessionId
    }
  }

  fun deleteSession(sessionId: String) {
    ensureLoaded()
    _sessions.removeAll { it.id == sessionId }
    if (_activeSessionId.value == sessionId) {
      _activeSessionId.value = _sessions.firstOrNull()?.id
    }
    if (_sessions.isEmpty()) {
      createNewSession()
    } else {
      synchronized(lock) { saveSessionsLocked() }
    }
  }

  fun clearActiveSessionMessages() {
    ensureLoaded()
    val active = getActiveSession()
    replaceSession(active.copy(title = "New AI Chat", messages = emptyList(), updatedAtMs = Clock.System.now().toEpochMilliseconds()))
  }

  fun appendMessage(sessionId: String, msg: AiChatMessage) {
    ensureLoaded()
    val idx = _sessions.indexOfFirst { it.id == sessionId }
    if (idx == -1) return
    val old = _sessions[idx]
    val newTitle = if (old.messages.isEmpty() && msg.role == "user") {
      when {
        msg.text.isNotBlank() -> msg.text.replace('\n', ' ').trim().take(36)
        msg.videoPath != null -> "Video analysis"
        msg.imagePath != null -> "Image analysis"
        else -> old.title
      }
    } else {
      old.title
    }
    replaceSession(
      old.copy(
        title = newTitle,
        updatedAtMs = Clock.System.now().toEpochMilliseconds(),
        messages = old.messages + msg
      )
    )
  }

  fun updateMessage(sessionId: String, messageId: String, transform: (AiChatMessage) -> AiChatMessage) {
    ensureLoaded()
    val idx = _sessions.indexOfFirst { it.id == sessionId }
    if (idx == -1) return
    val old = _sessions[idx]
    val nextMsgs = old.messages.map { if (it.id == messageId) transform(it) else it }
    replaceSession(old.copy(updatedAtMs = Clock.System.now().toEpochMilliseconds(), messages = nextMsgs), persist = false)
  }

  fun persistSessions() {
    synchronized(lock) { saveSessionsLocked() }
  }

  fun deleteMessage(sessionId: String, messageId: String) {
    ensureLoaded()
    val idx = _sessions.indexOfFirst { it.id == sessionId }
    if (idx == -1) return
    val old = _sessions[idx]
    replaceSession(old.copy(messages = old.messages.filterNot { it.id == messageId }))
  }

  private fun replaceSession(updated: AiChatSession, persist: Boolean = true) {
    val idx = _sessions.indexOfFirst { it.id == updated.id }
    if (idx >= 0) {
      _sessions[idx] = updated
    } else {
      _sessions.add(0, updated)
    }
    if (persist) {
      synchronized(lock) { saveSessionsLocked() }
    }
  }

  fun getCategorizedModels(provider: AiProvider): AiProviderModels {
    return synchronized(lock) { fetchedModelsByProvider[provider] ?: AiProviderModels() }
  }

  fun getModelsFor(provider: AiProvider, category: AiModelCategory = AiModelCategory.CHAT): List<AiModelInfo> {
    return getCategorizedModels(provider).forCategory(category)
  }

  fun findModelInfo(provider: AiProvider, modelId: String): AiModelInfo? {
    if (modelId.isBlank()) return null
    return getCategorizedModels(provider).findById(modelId)
  }

  fun resolveModelDisplayName(provider: AiProvider, modelId: String): String {
    if (modelId.isBlank()) return ""
    return findModelInfo(provider, modelId)?.effectiveName ?: modelId
  }

  fun resolveSelectedModel(provider: AiProvider, category: AiModelCategory): AiModelInfo? {
    val cfg = _configState.value
    val catalog = getCategorizedModels(provider)
    val available = catalog.forCategory(category)
    val configuredId = when (category) {
      AiModelCategory.CHAT -> cfg.selectedModels[provider].orEmpty()
      AiModelCategory.IMAGE -> cfg.imageModels[provider].orEmpty()
      AiModelCategory.VIDEO -> cfg.videoModels[provider].orEmpty()
    }

    if (catalog.hasAnyKnownCatalog) {
      if (available.isEmpty()) return null
      return available.firstOrNull { it.id == configuredId } ?: available.first()
    }

    val safeConfigured = if (category == AiModelCategory.VIDEO && isNonClipVideoModel(configuredId, "", "")) {
      ""
    } else {
      configuredId
    }
    val fallbackId = safeConfigured.ifBlank {
      when (category) {
        AiModelCategory.CHAT -> provider.defaultChatModel
        AiModelCategory.IMAGE -> provider.defaultImageModel.orEmpty()
        AiModelCategory.VIDEO -> provider.defaultVideoModel.orEmpty()
      }
    }
    return fallbackId.takeIf { it.isNotBlank() }?.let { AiModelInfo(id = it, displayName = it) }
  }

  // =========================================================================
  // ИМПОРТ ПОЛЬЗОВАТЕЛЬСКИХ ФОТО И ВИДЕО (file:// И Android content://)
  // =========================================================================
  suspend fun importMediaUriToAiStorage(uri: URI): Result<Pair<File, AiMediaType>> = withContext(Dispatchers.IO) {
    runCatching {
      val detectedMime = detectContentMimeType(uri)?.lowercase().orEmpty()
      val fileName = resolveUriFileName(uri).orEmpty()
      val lowerName = fileName.lowercase()
      val lowerUri = uri.toString().lowercase()

      val isVideo = detectedMime.startsWith("video/") ||
        lowerName.endsWith(".mp4") ||
        lowerName.endsWith(".mov") ||
        lowerName.endsWith(".webm") ||
        lowerName.endsWith(".mkv") ||
        lowerName.endsWith(".avi") ||
        lowerName.endsWith(".mpeg") ||
        lowerName.endsWith(".mpg") ||
        lowerName.endsWith(".3gp") ||
        lowerName.endsWith(".m4v") ||
        lowerUri.contains("/video/") ||
        lowerUri.contains("video%3a")

      val isImg = !isVideo && (
        detectedMime.startsWith("image/") ||
          lowerName.endsWith(".jpg") ||
          lowerName.endsWith(".jpeg") ||
          lowerName.endsWith(".png") ||
          lowerName.endsWith(".webp") ||
          lowerName.endsWith(".gif") ||
          lowerName.endsWith(".heic") ||
          lowerName.endsWith(".heif") ||
          lowerName.endsWith(".bmp") ||
          lowerUri.contains("/images/") ||
          lowerUri.contains("image%3a")
        )

      if (!isVideo && !isImg) {
        error("Unsupported file format. Please select a photo or video.")
      }

      val mediaType = if (isVideo) AiMediaType.VIDEO else AiMediaType.IMAGE
      val ext = when {
        fileName.contains('.') -> fileName.substringAfterLast('.').lowercase().take(6)
        detectedMime.contains("png") -> "png"
        detectedMime.contains("webp") -> "webp"
        detectedMime.contains("gif") -> "gif"
        detectedMime.contains("quicktime") || detectedMime.contains("mov") -> "mov"
        detectedMime.contains("webm") -> "webm"
        isVideo -> "mp4"
        else -> "jpg"
      }

      val dir = File(getAppFilePath(MEDIA_DIR))
      if (!dir.exists()) dir.mkdirs()
      val prefix = if (isVideo) "user_vid" else "user_img"
      val outFile = File(dir, "${prefix}_${Clock.System.now().toEpochMilliseconds()}.$ext")

      val input = openUriInputStream(uri) ?: error("Unable to read selected file.")
      var totalBytes = 0L
      val maxAllowed = if (isVideo) MAX_GEMINI_FILES_API_VIDEO_BYTES else 25L * 1024L * 1024L

      try {
        BufferedInputStream(input).use { bis ->
          FileOutputStream(outFile).use { fos ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              val read = bis.read(buf)
              if (read <= 0) break
              totalBytes += read
              if (totalBytes > maxAllowed) {
                fos.close()
                outFile.delete()
                val mb = maxAllowed / (1024L * 1024L)
                error("File is too large (max ${mb} MB).")
              }
              fos.write(buf, 0, read)
            }
          }
        }
      } catch (t: Throwable) {
        outFile.delete()
        throw t
      }

      if (!outFile.exists() || outFile.length() == 0L) {
        outFile.delete()
        error("Selected file is empty.")
      }

      outFile to mediaType
    }
  }

  private fun resolveUriFileName(uri: URI): String? {
    if (uri.scheme.equals("content", ignoreCase = true)) {
      val queried = runCatching {
        val appClass = Class.forName("android.app.ActivityThread")
        val app = appClass.getMethod("currentApplication").invoke(null) ?: return@runCatching null
        val resolver = app.javaClass.getMethod("getContentResolver").invoke(app) ?: return@runCatching null
        val uriClass = Class.forName("android.net.Uri")
        val androidUri = uriClass.getMethod("parse", String::class.java).invoke(null, uri.toString())
        val queryMethod = resolver.javaClass.getMethod(
          "query",
          uriClass,
          Array<String>::class.java,
          String::class.java,
          Array<String>::class.java,
          String::class.java
        )
        val cursor = queryMethod.invoke(resolver, androidUri, arrayOf("_display_name"), null, null, null)
          ?: return@runCatching null
        try {
          val moveToFirst = cursor.javaClass.getMethod("moveToFirst").invoke(cursor) as? Boolean ?: false
          if (moveToFirst) {
            val colIdx = cursor.javaClass.getMethod("getColumnIndex", String::class.java).invoke(cursor, "_display_name") as? Int ?: -1
            if (colIdx >= 0) {
              cursor.javaClass.getMethod("getString", Int::class.javaPrimitiveType).invoke(cursor, colIdx) as? String
            } else null
          } else null
        } finally {
          runCatching { cursor.javaClass.getMethod("close").invoke(cursor) }
        }
      }.getOrNull()
      if (!queried.isNullOrBlank()) return queried
    }
    val rawPath = uri.path ?: uri.schemeSpecificPart ?: return null
    return rawPath.substringAfterLast('/').takeIf { it.isNotBlank() }
  }

  private fun openUriInputStream(uri: URI): InputStream? {
    val scheme = uri.scheme?.lowercase().orEmpty()
    if (scheme == "file" || scheme.isEmpty()) {
      val f = runCatching { File(uri) }.getOrElse { File(uri.path) }
      if (f.exists()) return f.inputStream()
    }
    if (scheme == "content") {
      val androidStream = runCatching {
        val appClass = Class.forName("android.app.ActivityThread")
        val app = appClass.getMethod("currentApplication").invoke(null) ?: return@runCatching null
        val resolver = app.javaClass.getMethod("getContentResolver").invoke(app) ?: return@runCatching null
        val uriClass = Class.forName("android.net.Uri")
        val androidUri = uriClass.getMethod("parse", String::class.java).invoke(null, uri.toString())
        resolver.javaClass.getMethod("openInputStream", uriClass).invoke(resolver, androidUri) as? InputStream
      }.getOrNull()
      if (androidStream != null) return androidStream
    }
    return runCatching { URL(uri.toString()).openStream() }.getOrNull()
  }

  private fun detectContentMimeType(uri: URI): String? {
    if (!uri.scheme.equals("content", ignoreCase = true)) return null
    return runCatching {
      val appClass = Class.forName("android.app.ActivityThread")
      val app = appClass.getMethod("currentApplication").invoke(null) ?: return@runCatching null
      val resolver = app.javaClass.getMethod("getContentResolver").invoke(app) ?: return@runCatching null
      val uriClass = Class.forName("android.net.Uri")
      val androidUri = uriClass.getMethod("parse", String::class.java).invoke(null, uri.toString())
      resolver.javaClass.getMethod("getType", uriClass).invoke(resolver, androidUri) as? String
    }.getOrNull()
  }

  // =========================================================================
  // КЛАССИФИКАЦИЯ И ПРИОРИТИЗАЦИЯ ВИДЕО / КАРТИНОЧНЫХ / ЧАТ МОДЕЛЕЙ
  // =========================================================================
  private fun isNonClipVideoModel(id: String, displayName: String, description: String): Boolean {
    val lid = id.lowercase()
    val lname = displayName.lowercase()
    val ldesc = description.lowercase()

    if (
      lid.startsWith("genie") ||
      lid.contains("/genie") ||
      lid.contains("-genie") ||
      lname.startsWith("genie") ||
      lname.contains("genie ") ||
      ldesc.contains("interactive world") ||
      ldesc.contains("playable world") ||
      ldesc.contains("world generation") ||
      ldesc.contains("world model") ||
      ldesc.contains("real-time world") ||
      ldesc.contains("steerable world")
    ) {
      return true
    }

    if (
      lid.contains("-live") ||
      lid.contains("live-") ||
      lid.contains("duplex") ||
      lid.contains("realtime") ||
      lid.contains("transcribe") ||
      lid.contains("whisper") ||
      lid.contains("tts") ||
      lid.contains("lyria") ||
      lid.contains("robotics") ||
      lid.contains("embedding") ||
      lid.contains("computer-use")
    ) {
      return true
    }

    return false
  }

  private fun videoModelPriorityScore(m: AiModelInfo): Int {
    val lid = m.id.lowercase()
    val lname = m.effectiveName.lowercase()
    var score = 100

    when {
      lid.contains("gemini-omni-1.2-flash") || lid.contains("gemini-omni-1.3") || lid.contains("gemini-omni-2") -> score += 1000
      lid.contains("gemini-omni-1.1") -> score += 880
      lid.contains("gemini-omni") || lname.contains("gemini omni") -> score += 920
      lid.contains("veo-4") -> score += 900
      lid.contains("veo-3.1-fast") -> score += 860
      lid.contains("veo-3.1-lite") -> score += 840
      lid.contains("veo-3.1") -> score += 820
      lid.contains("veo-3.0-fast") -> score += 760
      lid.contains("veo-3") -> score += 740
      lid.contains("veo-2") -> score += 680
      lid.contains("veo") -> score += 650
      lid.contains("kling") || lid.contains("seedance") || lid.contains("wan2") || lid.contains("wan-") -> score += 600
      lid.contains("runway") || lid.contains("luma") || lid.contains("hailuo") || lid.contains("vidu") || lid.contains("pixverse") -> score += 560
      lid.contains("sora") -> score += 500
    }

    if (lid.contains("fast") || lid.contains("flash") || lid.contains("turbo") || lid.contains("lite")) score += 35
    if (lid.contains("preview") || lid.contains("-exp") || lname.contains("preview")) score -= 80
    if (lid.contains("deprecated") || m.description.lowercase().contains("deprecated")) score -= 250
    if (lid.contains("001") || lid.contains("002")) score += 10

    return score
  }

  private fun imageModelPriorityScore(m: AiModelInfo): Int {
    val lid = m.id.lowercase()
    var score = 100
    when {
      lid.contains("nano-banana-3") -> score += 950
      lid.contains("nano-banana-2.1") -> score += 920
      lid.contains("gemini-3.1-flash-image") -> score += 900
      lid.contains("gemini-3-pro-image") -> score += 880
      lid.contains("gemini-3.1-flash-lite-image") -> score += 860
      lid.contains("imagen-4") -> score += 840
      lid.contains("imagen-3") -> score += 800
      lid.contains("gpt-image") -> score += 900
      lid.contains("grok-2-image") || lid.contains("grok-imagine") -> score += 820
      lid.contains("flux") -> score += 780
      lid.contains("dall-e-3") -> score += 740
    }
    if (lid.contains("preview") || lid.contains("-exp")) score -= 40
    return score
  }

  private fun chatModelPriorityScore(m: AiModelInfo): Int {
    val lid = m.id.lowercase()
    var score = 100
    when {
      lid.contains("gemini-4-neon") -> score += 960
      lid.contains("gemini-helium") -> score += 950
      lid.contains("gemini-4-carbon") -> score += 940
      lid.contains("gemini-3.8-flash") -> score += 920
      lid.contains("gemini-3.6-flash") -> score += 890
      lid.contains("gemini-3.5-flash-lite") -> score += 870
      lid.contains("gemini-2.5-pro") -> score += 840
      lid.contains("gemini-2.5-flash") -> score += 830
    }
    if (lid.contains("preview") || lid.contains("-exp")) score -= 30
    return score
  }

  // =========================================================================
  // 1. ЗАГРУЗКА И ТОЧНАЯ КЛАССИФИКАЦИЯ МОДЕЛЕЙ (CHAT / IMAGE / VIDEO) ПО КЛЮЧУ
  // =========================================================================
  suspend fun fetchAvailableModels(
    provider: AiProvider = currentConfig().activeProvider,
    apiKeyOverride: String? = null,
    baseUrlOverride: String? = null,
    autoSelectForConfig: Boolean = true,
  ): Result<AiProviderModels> = withContext(Dispatchers.IO) {
    runCatching {
      val cfg = currentConfig()
      val key = (apiKeyOverride ?: cfg.apiKeys[provider]).orEmpty().trim()
      if (key.isEmpty() && provider != AiProvider.CUSTOM) {
        error("Enter an API Key for ${provider.displayName} first.")
      }
      val baseUrl = if (provider == AiProvider.CUSTOM) {
        (baseUrlOverride ?: cfg.activeBaseUrl).trim().trimEnd('/').ifEmpty { AiProvider.CUSTOM.defaultBaseUrl }
      } else {
        provider.defaultBaseUrl.trimEnd('/')
      }

      val categorized: AiProviderModels = when (provider.protocol) {
        AiWireProtocol.GEMINI -> fetchGeminiModels(baseUrl, key)
        AiWireProtocol.ANTHROPIC -> fetchAnthropicModels(baseUrl, key)
        AiWireProtocol.OPENAI_COMPATIBLE -> fetchOpenAiCompatibleModels(provider, baseUrl, key)
      }

      synchronized(lock) {
        fetchedModelsByProvider[provider] = categorized
        saveModelsCacheLocked()
      }

      withContext(Dispatchers.Main) {
        _fetchedModelsVersion.value = _fetchedModelsVersion.value + 1
        if (autoSelectForConfig) {
          val cur = currentConfig()
          val chatIds = categorized.chat.map { it.id }
          val imgIds = categorized.image.map { it.id }
          val vidIds = categorized.video.map { it.id }

          val nextChat = cur.selectedModels[provider]?.takeIf { it in chatIds } ?: chatIds.firstOrNull()
          val nextImg = cur.imageModels[provider]?.takeIf { it in imgIds } ?: imgIds.firstOrNull()
          val savedVid = cur.videoModels[provider]
          val nextVid = savedVid?.takeIf { it in vidIds && !isNonClipVideoModel(it, "", "") } ?: vidIds.firstOrNull()

          updateConfig { old ->
            val selMap = old.selectedModels.toMutableMap()
            val imgMap = old.imageModels.toMutableMap()
            val vidMap = old.videoModels.toMutableMap()
            if (nextChat != null) selMap[provider] = nextChat
            if (nextImg != null) imgMap[provider] = nextImg else imgMap.remove(provider)
            if (nextVid != null) vidMap[provider] = nextVid else vidMap.remove(provider)
            old.copy(
              selectedModels = selMap,
              imageModels = imgMap,
              videoModels = vidMap
            )
          }
        }
      }
      categorized
    }
  }

  private fun fetchGeminiModels(baseUrl: String, key: String): AiProviderModels {
    val encodedKey = URLEncoder.encode(key, "UTF-8")
    val chat = LinkedHashMap<String, AiModelInfo>()
    val image = LinkedHashMap<String, AiModelInfo>()
    val video = LinkedHashMap<String, AiModelInfo>()

    var pageToken: String? = null
    var page = 0
    while (page < 4) {
      page++
      val url = buildString {
        append("$baseUrl/models?pageSize=1000&key=$encodedKey")
        if (!pageToken.isNullOrBlank()) {
          append("&pageToken=")
          append(URLEncoder.encode(pageToken, "UTF-8"))
        }
      }
      val body = httpGet(url, emptyMap())
      val root = aiJson.parseToJsonElement(body).asObj() ?: break

      root["models"].asArr().orEmpty().forEach { el ->
        val obj = el.asObj() ?: return@forEach
        val id = obj["name"].asStr()?.removePrefix("models/")?.trim().orEmpty()
        if (id.isEmpty()) return@forEach

        val displayName = obj["displayName"].asStr()?.trim().orEmpty().ifEmpty { id }
        val description = obj["description"].asStr()?.trim().orEmpty()
        val methods = obj["supportedGenerationMethods"].asArr().orEmpty().mapNotNull { it.asStr()?.trim() }.filter { it.isNotEmpty() }

        val lowerId = id.lowercase()
        val lowerName = displayName.lowercase()
        val lowerDesc = description.lowercase()

        val nonClip = isNonClipVideoModel(id, displayName, description)

        val supportsGenerateContent = methods.any { it.equals("generateContent", ignoreCase = true) }
        val supportsPredict = methods.any { it.equals("predict", ignoreCase = true) || it.equals("generateImages", ignoreCase = true) }
        val supportsLongRunning = methods.any { it.contains("predictLongRunning", ignoreCase = true) || it.contains("generateVideos", ignoreCase = true) }

        val isGeminiOmniVideo = lowerId.startsWith("gemini-omni") ||
          lowerId.contains("-omni-") ||
          lowerName.contains("gemini omni")

        val isVeoVideo = lowerId.startsWith("veo") ||
          lowerId.contains("/veo") ||
          lowerName.startsWith("veo ")

        val descSaysClipVideo = (
          lowerDesc.contains("video generation") ||
            lowerDesc.contains("generate video") ||
            lowerDesc.contains("text-to-video") ||
            lowerDesc.contains("video creation") ||
            lowerDesc.contains("clip-based video")
          ) && !lowerDesc.contains("video understanding")

        val isClipVideo = !nonClip && (
          isGeminiOmniVideo ||
            isVeoVideo ||
            supportsLongRunning ||
            descSaysClipVideo
          )

        val isImage = !nonClip && !isClipVideo && (
          supportsPredict ||
            lowerId.contains("imagen") ||
            lowerId.contains("-image") ||
            lowerId.contains("image-gen") ||
            lowerId.contains("nano-banana") ||
            lowerId.contains("banana") ||
            lowerName.contains("imagen") ||
            lowerName.contains("nano banana") ||
            lowerName.contains("image generation") ||
            lowerName.endsWith(" image") ||
            lowerDesc.contains("image generation") ||
            lowerDesc.contains("generate image") ||
            lowerDesc.contains("creates image") ||
            lowerDesc.contains("text-to-image")
          )

        val isNonChatSpecialized = nonClip ||
          isVeoVideo ||
          isGeminiOmniVideo ||
          lowerId.contains("imagen") ||
          lowerId.contains("aqa") ||
          lowerId.contains("native-audio") ||
          lowerId.contains("bison") ||
          lowerId.contains("gecko") ||
          lowerId.contains("argon")

        val outModalities = buildList {
          if (isClipVideo) add("video")
          if (isImage) add("image")
          if (supportsGenerateContent && !isNonChatSpecialized) add("text")
        }

        val info = AiModelInfo(
          id = id,
          displayName = displayName,
          description = description,
          supportedMethods = methods,
          outputModalities = outModalities
        )

        if (isClipVideo) video[id] = info
        if (isImage) image[id] = info
        if (supportsGenerateContent && !isNonChatSpecialized) {
          chat[id] = info
        }
      }

      pageToken = root["nextPageToken"].asStr()?.takeIf { it.isNotBlank() }
      if (pageToken == null) break
    }

    return AiProviderModels(
      chat = chat.values.sortedWith(compareByDescending<AiModelInfo> { chatModelPriorityScore(it) }.thenByDescending { it.id }),
      image = image.values.sortedWith(compareByDescending<AiModelInfo> { imageModelPriorityScore(it) }.thenByDescending { it.id }),
      video = video.values.sortedWith(compareByDescending<AiModelInfo> { videoModelPriorityScore(it) }.thenByDescending { it.id }),
      fetchedFromApi = true,
      loadedFromCache = false
    )
  }

  private fun fetchAnthropicModels(baseUrl: String, key: String): AiProviderModels {
    val body = httpGet(
      "$baseUrl/models",
      mapOf(
        "x-api-key" to key,
        "anthropic-version" to "2023-06-01"
      )
    )
    val root = aiJson.parseToJsonElement(body).asObj()
    val chat = root?.get("data").asArr().orEmpty().mapNotNull { el ->
      val obj = el.asObj() ?: return@mapNotNull null
      val id = obj["id"].asStr()?.trim().orEmpty()
      if (id.isEmpty()) return@mapNotNull null
      val displayName = obj["display_name"].asStr()?.trim().orEmpty().ifEmpty { id }
      AiModelInfo(
        id = id,
        displayName = displayName,
        outputModalities = listOf("text")
      )
    }.distinctBy { it.id }

    return AiProviderModels(
      chat = chat,
      image = emptyList(),
      video = emptyList(),
      fetchedFromApi = true,
      loadedFromCache = false
    )
  }

  private fun fetchOpenAiCompatibleModels(provider: AiProvider, baseUrl: String, key: String): AiProviderModels {
    val headers = buildMap {
      if (key.isNotEmpty()) put("Authorization", "Bearer $key")
      if (provider == AiProvider.OPENROUTER) {
        put("HTTP-Referer", "https://github.com/Light-2-Play/SimpleX-FLEX")
        put("X-Title", "SimpleX FLEX")
      }
    }
    val body = httpGet("$baseUrl/models", headers)
    val root = aiJson.parseToJsonElement(body).asObj()
    val dataArr = root?.get("data").asArr() ?: root?.get("models").asArr()

    val chat = LinkedHashMap<String, AiModelInfo>()
    val image = LinkedHashMap<String, AiModelInfo>()
    val video = LinkedHashMap<String, AiModelInfo>()

    dataArr.orEmpty().forEach { el ->
      val obj = el.asObj() ?: return@forEach
      val id = (obj["id"].asStr() ?: obj["name"].asStr())?.trim().orEmpty()
      if (id.isEmpty()) return@forEach

      val rawDisplayName = obj["display_name"].asStr()
        ?: obj["displayName"].asStr()
        ?: obj["name"].asStr()
      val displayName = rawDisplayName?.trim().orEmpty().ifEmpty { id }
      val description = obj["description"].asStr()?.trim().orEmpty()

      val arch = obj["architecture"].asObj()
      val modalityStr = arch?.get("modality").asStr()?.lowercase().orEmpty()
      val modalityOutputPart = if (modalityStr.contains("->")) modalityStr.substringAfter("->") else ""

      val explicitOutModalities = (
        arch?.get("output_modalities").asArr().orEmpty() +
          obj["output_modalities"].asArr().orEmpty()
        ).mapNotNull { it.asStr()?.lowercase()?.trim() }.distinct()

      val lowerId = id.lowercase()
      val lowerName = displayName.lowercase()
      val lowerDesc = description.lowercase()
      val nonClip = isNonClipVideoModel(id, displayName, description)

      val isVideo = !nonClip && (
        "video" in explicitOutModalities ||
          modalityOutputPart.contains("video") ||
          lowerId.contains("gemini-omni") ||
          lowerId.contains("veo") ||
          lowerId.contains("sora") ||
          lowerId.contains("kling") ||
          lowerId.contains("runway") ||
          lowerId.contains("luma") ||
          lowerId.contains("pika") ||
          lowerId.contains("hailuo") ||
          lowerId.contains("seedance") ||
          lowerId.contains("wan2") ||
          lowerId.contains("wan-") ||
          lowerId.contains("hunyuan-video") ||
          lowerId.contains("cogvideo") ||
          lowerId.contains("minimax-video") ||
          lowerId.contains("ltx-video") ||
          lowerId.contains("pixverse") ||
          lowerId.contains("vidu") ||
          lowerId.contains("grok-imagine-video") ||
          lowerId.contains("video-gen") ||
          lowerName.contains("gemini omni") ||
          lowerName.contains("sora") ||
          lowerName.contains("veo") ||
          ((lowerDesc.contains("video generation") || lowerDesc.contains("text-to-video")) && !lowerDesc.contains("video understanding"))
        )

      val isImage = !nonClip && !isVideo && (
        "image" in explicitOutModalities ||
          modalityOutputPart.contains("image") ||
          lowerId.contains("gpt-image") ||
          lowerId.contains("dall-e") ||
          lowerId.contains("imagen") ||
          lowerId.contains("flux") ||
          lowerId.contains("grok-2-image") ||
          lowerId.contains("grok-imagine") ||
          lowerId.contains("ideogram") ||
          lowerId.contains("recraft") ||
          lowerId.contains("seedream") ||
          lowerId.contains("nano-banana") ||
          lowerId.contains("banana") ||
          lowerId.contains("stable-diffusion") ||
          lowerId.contains("sdxl") ||
          lowerId.contains("sd3") ||
          lowerId.contains("qwen-image") ||
          lowerId.contains("image-gen") ||
          lowerId.contains("-image") ||
          lowerName.contains("imagen") ||
          lowerName.contains("dall-e") ||
          lowerName.contains("gpt image") ||
          lowerName.contains("nano banana") ||
          lowerName.contains("image generation") ||
          lowerDesc.contains("image generation") ||
          lowerDesc.contains("generate image") ||
          lowerDesc.contains("text-to-image")
        )

      val isNonChatOnly = nonClip ||
        isVideo ||
        lowerId.contains("dall-e") ||
        lowerId.contains("gpt-image") ||
        lowerId.contains("imagen") ||
        lowerId.contains("grok-2-image") ||
        lowerId.contains("grok-imagine") ||
        lowerId.contains("flux") ||
        lowerId.contains("ideogram") ||
        lowerId.contains("recraft") ||
        lowerId.contains("stable-diffusion") ||
        lowerId.contains("sdxl") ||
        lowerId.contains("embedding") ||
        lowerId.contains("embed") ||
        lowerId.contains("whisper") ||
        lowerId.contains("tts") ||
        lowerId.contains("transcribe") ||
        lowerId.contains("moderation") ||
        lowerId.contains("rerank") ||
        lowerId.contains("babbage") ||
        lowerId.contains("davinci") ||
        lowerId.contains("realtime") ||
        (explicitOutModalities.isNotEmpty() && "text" !in explicitOutModalities)

      val info = AiModelInfo(
        id = id,
        displayName = displayName,
        description = description,
        outputModalities = explicitOutModalities
      )

      if (isVideo) video[id] = info
      if (isImage) image[id] = info
      if (!isNonChatOnly) chat[id] = info
    }

    return AiProviderModels(
      chat = chat.values.sortedBy { it.effectiveName.lowercase() },
      image = image.values.sortedWith(compareByDescending<AiModelInfo> { imageModelPriorityScore(it) }.thenBy { it.effectiveName.lowercase() }),
      video = video.values.sortedWith(compareByDescending<AiModelInfo> { videoModelPriorityScore(it) }.thenBy { it.effectiveName.lowercase() }),
      fetchedFromApi = true,
      loadedFromCache = false
    )
  }

  // =========================================================================
  // 2. СТРИМИНГОВЫЙ ЧАТ С ПОДДЕРЖКОЙ ФОТО И ВИДЕО НА ВХОДЕ
  // =========================================================================
  suspend fun streamChat(
    history: List<AiChatMessage>,
    systemPromptOverride: String? = null,
    onDelta: suspend (textChunk: String, thinkingChunk: String, generatedImageFile: File?) -> Unit,
  ): Result<Unit> = withContext(Dispatchers.IO) {
    val cfg = currentConfig()
    if (!cfg.isConfigured) {
      return@withContext Result.failure(IllegalStateException("API Key is not configured for ${cfg.activeProvider.displayName}."))
    }
    try {
      val sysPrompt = systemPromptOverride ?: cfg.systemPrompt
      when (cfg.activeProvider.protocol) {
        AiWireProtocol.OPENAI_COMPATIBLE -> streamOpenAiCompatible(cfg, history, sysPrompt, onDelta)
        AiWireProtocol.GEMINI -> streamGemini(cfg, history, sysPrompt, onDelta)
        AiWireProtocol.ANTHROPIC -> streamAnthropic(cfg, history, sysPrompt, onDelta)
      }
      Result.success(Unit)
    } catch (ce: CancellationException) {
      throw ce
    } catch (t: Throwable) {
      Result.failure(t)
    }
  }

  private suspend fun completeSinglePrompt(systemPrompt: String, userPrompt: String): Result<String> {
    val out = StringBuilder()
    val msg = AiChatMessage(id = "helper", role = "user", text = userPrompt)
    val res = streamChat(
      history = listOf(msg),
      systemPromptOverride = systemPrompt
    ) { textChunk, _, _ ->
      out.append(textChunk)
    }
    return res.map { out.toString().trim() }
  }

  // =========================================================================
  // 3. IN-CHAT AI HELPER: WRITING ASSISTANT, ORTHOGRAPHY CHECKER, MEDIA GEN
  // =========================================================================
  suspend fun rewriteWithStyle(
    draftText: String,
    style: AiWritingStyle?,
    customInstruction: String = "",
  ): Result<String> {
    val cleanDraft = draftText.trim()
    val custom = customInstruction.trim()
    if (cleanDraft.isEmpty() && custom.isEmpty()) {
      return Result.failure(IllegalArgumentException("Enter message text or a writing instruction first."))
    }
    val sysPrompt =
      "You are an expert writing assistant inside a private messenger. " +
        "Return ONLY the final ready-to-send message text with no quotes, no preamble, and no markdown wrappers."
    val userPrompt = if (cleanDraft.isNotEmpty()) {
      val instruction = buildString {
        if (style != null) append(style.instruction)
        if (custom.isNotEmpty()) {
          if (isNotEmpty()) append(" ")
          append("Additional user instruction: $custom")
        }
      }
      "$instruction\n\nOriginal message:\n$cleanDraft"
    } else {
      "Write a message according to this request: $custom"
    }
    return completeSinglePrompt(sysPrompt, userPrompt)
  }

  suspend fun checkOrthography(draftText: String): Result<AiOrthographyResult> {
    val cleanDraft = draftText.trim()
    if (cleanDraft.isEmpty()) {
      return Result.failure(IllegalArgumentException("Type some text in the message bar first."))
    }
    val sysPrompt =
      "You are a strict orthography, spelling, grammar, and punctuation checker. " +
        "Preserve the user's original language, meaning, and tone. " +
        "Respond ONLY with valid JSON: {\"corrected\":\"...\",\"summary\":\"short 1-sentence summary of fixes in the same language\"}."
    val rawRes = completeSinglePrompt(sysPrompt, "Check and fix orthography in this text:\n$cleanDraft")
    return rawRes.map { raw ->
      val cleanedJson = raw
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()
      val parsed = runCatching { aiJson.parseToJsonElement(cleanedJson).asObj() }.getOrNull()
      val corrected = parsed?.get("corrected").asStr()?.trim()?.ifEmpty { cleanDraft } ?: raw.trim().ifEmpty { cleanDraft }
      val summary = parsed?.get("summary").asStr()?.trim().orEmpty()
      val changed = corrected != cleanDraft
      AiOrthographyResult(
        correctedText = corrected,
        summary = summary.ifEmpty { if (changed) "Spelling and punctuation improved." else "No mistakes found." },
        hasChanges = changed
      )
    }
  }

  suspend fun generateMedia(
    prompt: String,
    mediaType: AiMediaType,
    onProgress: ((String) -> Unit)? = null,
  ): Result<AiGeneratedMedia> = withContext(Dispatchers.IO) {
    val cleanPrompt = prompt.trim()
    if (cleanPrompt.isEmpty()) {
      return@withContext Result.failure(IllegalArgumentException("Enter a prompt for generation."))
    }
    val cfg = currentConfig()
    if (!cfg.isConfigured) {
      return@withContext Result.failure(IllegalStateException("Configure an AI API Key first."))
    }
    if (!getCategorizedModels(cfg.activeProvider).fetchedFromApi) {
      fetchAvailableModels(cfg.activeProvider, autoSelectForConfig = true)
    }
    val freshCfg = currentConfig()
    runCatching {
      when (mediaType) {
        AiMediaType.IMAGE -> generateImageInternal(freshCfg, cleanPrompt, onProgress)
        AiMediaType.VIDEO -> generateVideoInternal(freshCfg, cleanPrompt, onProgress)
      }
    }
  }

  // =========================================================================
  // ГЕНЕРАЦИЯ ИЗОБРАЖЕНИЙ (OPENAI / GEMINI IMAGEN & NATIVE / OPENROUTER / XAI)
  // =========================================================================
  private suspend fun generateImageInternal(
    cfg: FlexAiConfig,
    prompt: String,
    onProgress: ((String) -> Unit)?,
  ): AiGeneratedMedia {
    val provider = cfg.activeProvider
    val key = cfg.activeApiKey
    val resolvedInfo = resolveSelectedModel(provider, AiModelCategory.IMAGE)
    val model = resolvedInfo?.id?.takeIf { it.isNotBlank() }
      ?: error("No image generation model available for ${provider.displayName} with this API key.")

    onProgress?.invoke("Generating image via ${resolvedInfo.effectiveName}...")

    if (provider == AiProvider.GEMINI) {
      val baseUrl = cfg.activeBaseUrl
      val methods = resolvedInfo.supportedMethods
      val useGenerateContent = (
        methods.any { it.equals("generateContent", true) } &&
          methods.none { it.equals("predict", true) }
        ) || (methods.isEmpty() && !model.startsWith("imagen", ignoreCase = true))

      if (useGenerateContent) {
        val payload = buildJsonObject {
          putJsonArray("contents") {
            add(buildJsonObject {
              put("role", "user")
              putJsonArray("parts") {
                add(buildJsonObject { put("text", prompt) })
              }
            })
          }
          putJsonObject("generationConfig") {
            putJsonArray("responseModalities") {
              add(JsonPrimitive("TEXT"))
              add(JsonPrimitive("IMAGE"))
            }
          }
        }
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        val resp = httpPostJson(
          "$baseUrl/models/$model:generateContent?key=$encodedKey",
          payload.toString(),
          emptyMap(),
          readTimeoutMs = 120_000
        )
        val root = aiJson.parseToJsonElement(resp).asObj()
        val parts = root?.get("candidates").asArr()?.firstOrNull()?.asObj()
          ?.get("content").asObj()?.get("parts").asArr().orEmpty()
        for (p in parts) {
          val inline = p.asObj()?.get("inlineData").asObj() ?: p.asObj()?.get("inline_data").asObj()
          val b64 = inline?.get("data").asStr()
          val mime = inline?.get("mimeType").asStr() ?: inline?.get("mime_type").asStr() ?: "image/png"
          if (!b64.isNullOrEmpty()) {
            val bytes = FlexBase64.decode(b64)
            val ext = if (mime.contains("jpeg") || mime.contains("jpg")) "jpg" else "png"
            val file = saveMediaFile(bytes, "ai_img", ext)
            return AiGeneratedMedia(file, AiMediaType.IMAGE, mime)
          }
        }
        error("${resolvedInfo.effectiveName} did not return an image.")
      }

      // Google Imagen (:predict)
      val payload = buildJsonObject {
        putJsonArray("instances") {
          add(buildJsonObject { put("prompt", prompt) })
        }
        putJsonObject("parameters") {
          put("sampleCount", 1)
        }
      }
      val encodedKey = URLEncoder.encode(key, "UTF-8")
      val resp = httpPostJson(
        "$baseUrl/models/$model:predict?key=$encodedKey",
        payload.toString(),
        emptyMap(),
        readTimeoutMs = 120_000
      )
      val root = aiJson.parseToJsonElement(resp).asObj()
      val pred = root?.get("predictions").asArr()?.firstOrNull()?.asObj()
      val b64 = pred?.get("bytesBase64Encoded").asStr()
      val mime = pred?.get("mimeType").asStr() ?: "image/png"
      if (b64.isNullOrEmpty()) {
        error("${resolvedInfo.effectiveName} returned no image data.")
      }
      val ext = if (mime.contains("jpeg") || mime.contains("jpg")) "jpg" else "png"
      val file = saveMediaFile(FlexBase64.decode(b64), "ai_img", ext)
      return AiGeneratedMedia(file, AiMediaType.IMAGE, mime)
    }

    if (provider == AiProvider.OPENROUTER) {
      val payload = buildJsonObject {
        put("model", model)
        putJsonArray("modalities") {
          add(JsonPrimitive("image"))
          add(JsonPrimitive("text"))
        }
        putJsonArray("messages") {
          add(buildJsonObject {
            put("role", "user")
            put("content", prompt)
          })
        }
      }
      val headers = mapOf(
        "Authorization" to "Bearer $key",
        "HTTP-Referer" to "[https://github.com/Light-2-Play/SimpleX-FLEX](https://github.com/Light-2-Play/SimpleX-FLEX)",
        "X-Title" to "SimpleX FLEX"
      )
      val resp = httpPostJson("${cfg.activeBaseUrl}/chat/completions", payload.toString(), headers, readTimeoutMs = 120_000)
      val root = aiJson.parseToJsonElement(resp).asObj()
      val message = root?.get("choices").asArr()?.firstOrNull()?.asObj()?.get("message").asObj()
      val imagesArr = message?.get("images").asArr()
      val urlOrData = imagesArr?.firstOrNull()?.asObj()?.get("image_url").asObj()?.get("url").asStr()
      if (!urlOrData.isNullOrEmpty()) {
        return materializeImageFromUrlOrDataUri(urlOrData, null)
      }
      error("${resolvedInfo.effectiveName} did not return an image.")
    }

    if (provider == AiProvider.ANTHROPIC || provider == AiProvider.DEEPSEEK || provider == AiProvider.GROQ || provider == AiProvider.PERPLEXITY) {
      error("${provider.displayName} API does not support native image generation.")
    }

    // OpenAI / xAI / Custom OpenAI-compatible (/images/generations)
    val payload = buildJsonObject {
      put("model", model)
      put("prompt", prompt)
      put("n", 1)
      if (provider == AiProvider.OPENAI && !model.startsWith("gpt-image")) {
        put("response_format", "b64_json")
        put("size", "1024x1024")
      } else if (provider == AiProvider.OPENAI) {
        put("size", "1024x1024")
      }
    }
    val headers = buildMap {
      if (key.isNotEmpty()) put("Authorization", "Bearer $key")
    }
    val resp = httpPostJson("${cfg.activeBaseUrl}/images/generations", payload.toString(), headers, readTimeoutMs = 120_000)
    val root = aiJson.parseToJsonElement(resp).asObj()
    val first = root?.get("data").asArr()?.firstOrNull()?.asObj()
      ?: error("No image returned by ${resolvedInfo.effectiveName}.")
    val revised = first["revised_prompt"].asStr()
    val b64 = first["b64_json"].asStr()
    if (!b64.isNullOrEmpty()) {
      val file = saveMediaFile(FlexBase64.decode(b64), "ai_img", "png")
      return AiGeneratedMedia(file, AiMediaType.IMAGE, "image/png", revised)
    }
    val url = first["url"].asStr()
    if (!url.isNullOrEmpty()) {
      return materializeImageFromUrlOrDataUri(url, revised)
    }
    error("Image response contained neither b64_json nor url.")
  }

  // =========================================================================
  // ГЕНЕРАЦИЯ ВИДЕО (GEMINI OMNI INTERACTIONS API / VEO / COMPATIBLE)
  // =========================================================================
  private suspend fun generateVideoInternal(
    cfg: FlexAiConfig,
    prompt: String,
    onProgress: ((String) -> Unit)?,
  ): AiGeneratedMedia {
    val provider = cfg.activeProvider
    val key = cfg.activeApiKey
    val resolvedInfo = resolveSelectedModel(provider, AiModelCategory.VIDEO)
    val model = resolvedInfo?.id?.takeIf { it.isNotBlank() }
      ?: error("No clip video generation model available for ${provider.displayName} with this API key.")

    if (isNonClipVideoModel(model, resolvedInfo.effectiveName, resolvedInfo.description)) {
      error("${resolvedInfo.effectiveName} is an interactive world/live model, not a clip video generator. Pick Gemini Omni Flash or Veo.")
    }

    if (provider == AiProvider.GEMINI) {
      val baseUrl = cfg.activeBaseUrl
      val useVeoPredict = model.lowercase().startsWith("veo") ||
        resolvedInfo.supportedMethods.any { it.contains("predictLongRunning", true) }

      if (!useVeoPredict) {
        return generateGeminiOmniVideo(baseUrl, key, model, resolvedInfo.effectiveName, prompt, onProgress)
      }

      onProgress?.invoke("Starting ${resolvedInfo.effectiveName}...")
      val encodedKey = URLEncoder.encode(key, "UTF-8")
      val payload = buildJsonObject {
        putJsonArray("instances") {
          add(buildJsonObject { put("prompt", prompt) })
        }
        putJsonObject("parameters") {
          put("aspectRatio", "16:9")
        }
      }
      val startResp = httpPostJson(
        "$baseUrl/models/$model:predictLongRunning?key=$encodedKey",
        payload.toString(),
        emptyMap(),
        readTimeoutMs = 90_000
      )
      val opName = aiJson.parseToJsonElement(startResp).asObj()?.get("name").asStr()
        ?: error("${resolvedInfo.effectiveName} did not return an operation ID.")

      var attempt = 0
      while (attempt < 45) {
        currentCoroutineContext().let { if (!it.isActive) throw CancellationException() }
        attempt++
        onProgress?.invoke("Rendering video (${attempt * 4}s)...")
        delay(4_000L)
        val pollUrl = if (opName.startsWith("http")) opName else "$baseUrl/$opName?key=$encodedKey"
        val pollBody = httpGet(pollUrl, emptyMap())
        val opObj = aiJson.parseToJsonElement(pollBody).asObj() ?: continue
        val done = opObj["done"].asBool() == true
        if (!done) continue

        val errObj = opObj["error"].asObj()
        if (errObj != null) {
          error(errObj["message"].asStr() ?: "Video generation failed.")
        }

        val respObj = opObj["response"].asObj()
        val videoObj = respObj?.get("generateVideoResponse").asObj()
          ?.get("generatedSamples").asArr()?.firstOrNull()?.asObj()
          ?.get("video").asObj()
        val videoUri = videoObj?.get("uri").asStr()
        val b64 = videoObj?.get("bytesBase64Encoded").asStr()
          ?: respObj?.get("predictions").asArr()?.firstOrNull()?.asObj()?.get("bytesBase64Encoded").asStr()

        if (!b64.isNullOrEmpty()) {
          val file = saveMediaFile(FlexBase64.decode(b64), "ai_vid", "mp4")
          return AiGeneratedMedia(file, AiMediaType.VIDEO, "video/mp4")
        }
        if (!videoUri.isNullOrEmpty()) {
          onProgress?.invoke("Downloading generated video...")
          val dlUrl = if (videoUri.contains("key=")) videoUri else {
            val sep = if (videoUri.contains("?")) "&" else "?"
            "$videoUri${sep}key=$encodedKey"
          }
          val bytes = httpGetBytes(dlUrl, mapOf("x-goog-api-key" to key))
          val file = saveMediaFile(bytes, "ai_vid", "mp4")
          return AiGeneratedMedia(file, AiMediaType.VIDEO, "video/mp4")
        }
        error("${resolvedInfo.effectiveName} finished without returning video bytes or URI.")
      }
      error("Video generation timed out.")
    }

    if (provider == AiProvider.OPENAI || provider == AiProvider.CUSTOM || provider == AiProvider.XAI) {
      onProgress?.invoke("Starting ${resolvedInfo.effectiveName}...")
      val headers = buildMap {
        if (key.isNotEmpty()) put("Authorization", "Bearer $key")
      }
      val payload = buildJsonObject {
        put("model", model)
        put("prompt", prompt)
      }
      val startResp = httpPostJson("${cfg.activeBaseUrl}/videos", payload.toString(), headers, readTimeoutMs = 90_000)
      val root = aiJson.parseToJsonElement(startResp).asObj()
      val jobId = root?.get("id").asStr() ?: error("Video API did not return job ID.")

      var attempt = 0
      while (attempt < 45) {
        currentCoroutineContext().let { if (!it.isActive) throw CancellationException() }
        attempt++
        onProgress?.invoke("Rendering video (${attempt * 4}s)...")
        delay(4_000L)
        val statusBody = httpGet("${cfg.activeBaseUrl}/videos/$jobId", headers)
        val statusObj = aiJson.parseToJsonElement(statusBody).asObj() ?: continue
        val status = statusObj["status"].asStr()?.lowercase().orEmpty()
        if (status == "failed" || status == "cancelled" || status == "error") {
          val msg = statusObj["error"].asObj()?.get("message").asStr() ?: "Video generation failed ($status)."
          error(msg)
        }
        if (status == "completed" || status == "succeeded") {
          onProgress?.invoke("Downloading video...")
          val directUrl = statusObj["url"].asStr()
          val bytes = if (!directUrl.isNullOrEmpty()) {
            httpGetBytes(directUrl, headers)
          } else {
            httpGetBytes("${cfg.activeBaseUrl}/videos/$jobId/content", headers)
          }
          val file = saveMediaFile(bytes, "ai_vid", "mp4")
          return AiGeneratedMedia(file, AiMediaType.VIDEO, "video/mp4")
        }
      }
      error("Video generation timed out.")
    }

    error("${provider.displayName} API does not support video generation.")
  }

  private suspend fun generateGeminiOmniVideo(
    baseUrl: String,
    key: String,
    model: String,
    displayName: String,
    prompt: String,
    onProgress: ((String) -> Unit)?,
  ): AiGeneratedMedia {
    onProgress?.invoke("Generating video via $displayName...")
    val headers = mapOf("x-goog-api-key" to key)
    val payload = buildJsonObject {
      put("model", model)
      put("input", prompt)
      putJsonObject("response_format") {
        put("type", "video")
        put("aspect_ratio", "16:9")
        put("resolution", "720p")
      }
    }

    val startBody = httpPostJson(
      "$baseUrl/interactions",
      payload.toString(),
      headers,
      readTimeoutMs = 240_000
    )
    var interactionObj = aiJson.parseToJsonElement(startBody).asObj()
      ?: error("$displayName returned an empty response.")

    val interactionId = interactionObj["id"].asStr()
    var status = interactionObj["status"].asStr()?.lowercase().orEmpty()

    var attempt = 0
    while (status == "in_progress" && !interactionId.isNullOrBlank() && attempt < 45) {
      currentCoroutineContext().let { if (!it.isActive) throw CancellationException() }
      attempt++
      onProgress?.invoke("Rendering via $displayName (${attempt * 4}s)...")
      delay(4_000L)
      val pollBody = httpGet("$baseUrl/interactions/$interactionId", headers)
      interactionObj = aiJson.parseToJsonElement(pollBody).asObj() ?: continue
      status = interactionObj["status"].asStr()?.lowercase().orEmpty()
    }

    if (status == "failed" || status == "cancelled") {
      val errMsg = interactionObj["error"].asObj()?.get("message").asStr()
        ?: "$displayName video generation $status."
      error(errMsg)
    }

    val extracted = extractVideoPayloadFromJson(interactionObj)
      ?: error("$displayName finished without returning video data.")

    val (b64Data, videoUri, mimeType) = extracted
    val ext = if (mimeType.contains("webm", true)) "webm" else "mp4"

    if (!b64Data.isNullOrBlank()) {
      val file = saveMediaFile(FlexBase64.decode(b64Data), "ai_vid", ext)
      return AiGeneratedMedia(file, AiMediaType.VIDEO, mimeType)
    }
    if (!videoUri.isNullOrBlank()) {
      onProgress?.invoke("Downloading video...")
      val encodedKey = URLEncoder.encode(key, "UTF-8")
      val dlUrl = if (videoUri.contains("key=")) videoUri else {
        val sep = if (videoUri.contains("?")) "&" else "?"
        "$videoUri${sep}key=$encodedKey"
      }
      val bytes = httpGetBytes(dlUrl, headers)
      val file = saveMediaFile(bytes, "ai_vid", ext)
      return AiGeneratedMedia(file, AiMediaType.VIDEO, mimeType)
    }
    error("$displayName returned no video bytes or URI.")
  }

  private fun extractVideoPayloadFromJson(el: JsonElement?, depth: Int = 0): Triple<String?, String?, String>? {
    if (el == null || depth > 12) return null
    when (el) {
      is JsonObject -> {
        val type = el["type"].asStr()?.lowercase().orEmpty()
        val mime = el["mime_type"].asStr() ?: el["mimeType"].asStr() ?: ""
        val isVideoNode = type == "video" || mime.startsWith("video/", ignoreCase = true)
        if (isVideoNode) {
          val data = el["data"].asStr()?.takeIf { it.isNotBlank() }
          val uri = (el["uri"].asStr() ?: el["url"].asStr())?.takeIf { it.isNotBlank() }
          if (data != null || uri != null) {
            return Triple(data, uri, mime.ifBlank { "video/mp4" })
          }
        }
        el["output_video"]?.let { ov ->
          extractVideoPayloadFromJson(ov, depth + 1)?.let { return it }
        }
        el["steps"]?.let { steps ->
          extractVideoPayloadFromJson(steps, depth + 1)?.let { return it }
        }
        el.values.forEach { child ->
          extractVideoPayloadFromJson(child, depth + 1)?.let { return it }
        }
      }
      is JsonArray -> {
        for (i in el.size - 1 downTo 0) {
          extractVideoPayloadFromJson(el[i], depth + 1)?.let { return it }
        }
      }
      else -> {}
    }
    return null
  }

  private fun materializeImageFromUrlOrDataUri(urlOrData: String, revisedPrompt: String?): AiGeneratedMedia {
    if (urlOrData.startsWith("data:")) {
      val comma = urlOrData.indexOf(',')
      val header = if (comma > 0) urlOrData.substring(5, comma) else "image/png;base64"
      val mime = header.substringBefore(';').ifEmpty { "image/png" }
      val b64 = if (comma > 0) urlOrData.substring(comma + 1) else ""
      val ext = if (mime.contains("jpeg") || mime.contains("jpg")) "jpg" else "png"
      val file = saveMediaFile(FlexBase64.decode(b64), "ai_img", ext)
      return AiGeneratedMedia(file, AiMediaType.IMAGE, mime, revisedPrompt)
    }
    val bytes = httpGetBytes(urlOrData, emptyMap())
    val file = saveMediaFile(bytes, "ai_img", "png")
    return AiGeneratedMedia(file, AiMediaType.IMAGE, "image/png", revisedPrompt)
  }

  // =========================================================================
  // ПРОТОКОЛЫ СТРИМИНГА (ТЕКСТ + ФОТО + ВИДЕО)
  // =========================================================================
  private suspend fun streamOpenAiCompatible(
    cfg: FlexAiConfig,
    history: List<AiChatMessage>,
    systemPrompt: String,
    onDelta: suspend (String, String, File?) -> Unit,
  ) {
    val model = cfg.activeModel
    val isReasoningModel = model.startsWith("o1") || model.startsWith("o3") || model.startsWith("o4") || model.contains("reasoner")
    val payload = buildJsonObject {
      put("model", model)
      put("stream", true)
      if (!isReasoningModel) {
        put("temperature", cfg.temperature)
      }
      putJsonArray("messages") {
        if (systemPrompt.isNotBlank()) {
          add(buildJsonObject {
            put("role", "system")
            put("content", systemPrompt)
          })
        }
        history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null || it.videoPath != null) }.forEach { m ->
          val imgFile = m.imagePath?.let { File(it) }?.takeIf { it.exists() && cfg.activeProvider.supportsVision }
          val vidFile = m.videoPath?.let { File(it) }?.takeIf { it.exists() }
          if (m.role == "user" && (imgFile != null || vidFile != null)) {
            if (vidFile != null && vidFile.length() > MAX_OPENAI_COMPAT_VIDEO_BYTES) {
              error("Video exceeds 24 MB inline limit for ${cfg.activeProvider.displayName}. Switch provider to Google Gemini (supports up to 100 MB) or choose a shorter clip.")
            }
            add(buildJsonObject {
              put("role", "user")
              putJsonArray("content") {
                if (imgFile != null) {
                  val mime = guessImageMime(imgFile)
                  val b64 = FlexBase64.encode(imgFile.readBytes())
                  add(buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") {
                      put("url", "data:$mime;base64,$b64")
                    }
                  })
                }
                if (vidFile != null) {
                  val mime = guessVideoMime(vidFile)
                  val b64 = FlexBase64.encode(vidFile.readBytes())
                  add(buildJsonObject {
                    put("type", "video_url")
                    putJsonObject("video_url") {
                      put("url", "data:$mime;base64,$b64")
                    }
                  })
                }
                val effectivePrompt = m.text.ifBlank {
                  if (vidFile != null) "Analyze this video." else "Describe this image."
                }
                add(buildJsonObject {
                  put("type", "text")
                  put("text", effectivePrompt)
                })
              }
            })
          } else {
            add(buildJsonObject {
              put("role", m.role)
              put("content", m.text)
            })
          }
        }
      }
    }

    val headers = buildMap {
      if (cfg.activeApiKey.isNotEmpty()) put("Authorization", "Bearer ${cfg.activeApiKey}")
      if (cfg.activeProvider == AiProvider.OPENROUTER) {
        put("HTTP-Referer", "[https://github.com/Light-2-Play/SimpleX-FLEX](https://github.com/Light-2-Play/SimpleX-FLEX)")
        put("X-Title", "SimpleX FLEX")
      }
    }

    streamSse("${cfg.activeBaseUrl}/chat/completions", payload.toString(), headers) { data ->
      if (data == "[DONE]") return@streamSse false
      val obj = runCatching { aiJson.parseToJsonElement(data).asObj() }.getOrNull() ?: return@streamSse true
      val errMsg = obj["error"].asObj()?.get("message").asStr()
      if (!errMsg.isNullOrBlank()) error(errMsg)

      val delta = obj["choices"].asArr()?.firstOrNull()?.asObj()?.get("delta").asObj() ?: return@streamSse true
      val text = delta["content"].asStr().orEmpty()
      val thinking = delta["reasoning_content"].asStr() ?: delta["reasoning"].asStr().orEmpty()
      if (text.isNotEmpty() || thinking.isNotEmpty()) {
        onDelta(text, thinking, null)
      }
      true
    }
  }

  /**
   * Загрузка крупных видео (> 18 МБ, до 100 МБ) в Gemini Files API с ожиданием обработки ACTIVE
   */
  private suspend fun uploadVideoToGeminiFilesApi(baseUrl: String, key: String, file: File, mimeType: String): String {
    val uploadBase = baseUrl.replace("/v1beta", "/upload/v1beta").replace("/v1", "/upload/v1")
    val encodedKey = URLEncoder.encode(key, "UTF-8")
    val uploadUrl = "$uploadBase/files?key=$encodedKey"

    val conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 30_000
      readTimeout = 180_000
      setFixedLengthStreamingMode(file.length())
      setRequestProperty("X-Goog-Upload-Protocol", "raw")
      setRequestProperty("X-Goog-Upload-Command", "start, upload, finalize")
      setRequestProperty("X-Goog-Upload-Header-Content-Length", file.length().toString())
      setRequestProperty("X-Goog-Upload-Header-Content-Type", mimeType)
      setRequestProperty("Content-Type", mimeType)
    }

    val respBody = try {
      file.inputStream().use { input ->
        conn.outputStream.use { output ->
          input.copyTo(output, bufferSize = 32 * 1024)
        }
      }
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
      val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
      if (code !in 200..299) error(extractHttpErrorMessage(code, text))
      text
    } finally {
      runCatching { conn.disconnect() }
    }

    val fileObj = aiJson.parseToJsonElement(respBody).asObj()?.get("file").asObj()
      ?: error("Gemini Files API did not return file metadata.")
    val fileUri = fileObj["uri"].asStr()?.takeIf { it.isNotBlank() }
      ?: error("Gemini Files API did not return file URI.")
    val fileName = fileObj["name"].asStr().orEmpty()
    var state = fileObj["state"].asStr()?.uppercase().orEmpty()

    var attempt = 0
    while (state == "PROCESSING" && fileName.isNotBlank() && attempt < 30) {
      currentCoroutineContext().let { if (!it.isActive) throw CancellationException() }
      attempt++
      delay(2_000L)
      val pollBody = httpGet("$baseUrl/$fileName?key=$encodedKey", emptyMap())
      val pollObj = aiJson.parseToJsonElement(pollBody).asObj() ?: continue
      state = pollObj["state"].asStr()?.uppercase().orEmpty()
      if (state == "FAILED") {
        error("Gemini failed to process the uploaded video.")
      }
    }

    return fileUri
  }

  private suspend fun streamGemini(
    cfg: FlexAiConfig,
    history: List<AiChatMessage>,
    systemPrompt: String,
    onDelta: suspend (String, String, File?) -> Unit,
  ) {
    val activeHistory = history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null || it.videoPath != null) }

    // Предварительно загружаем видео > 18 МБ в Gemini Files API до построения JSON (вне любых лямбд)
    val uploadedVideoUris = HashMap<String, String>()
    for (m in activeHistory) {
      if (m.role != "user") continue
      val path = m.videoPath ?: continue
      val vidFile = File(path)
      if (!vidFile.exists() || vidFile.length() <= MAX_INLINE_VIDEO_BYTES) continue
      if (!uploadedVideoUris.containsKey(path)) {
        uploadedVideoUris[path] = uploadVideoToGeminiFilesApi(
          baseUrl = cfg.activeBaseUrl,
          key = cfg.activeApiKey,
          file = vidFile,
          mimeType = guessVideoMime(vidFile)
        )
      }
    }

    val payload = buildJsonObject {
      if (systemPrompt.isNotBlank()) {
        putJsonObject("systemInstruction") {
          putJsonArray("parts") {
            add(buildJsonObject { put("text", systemPrompt) })
          }
        }
      }
      putJsonArray("contents") {
        for (m in activeHistory) {
          val role = if (m.role == "assistant") "model" else "user"
          val imgFile = m.imagePath?.let { File(it) }?.takeIf { it.exists() }
          val vidFile = m.videoPath?.let { File(it) }?.takeIf { it.exists() }

          add(buildJsonObject {
            put("role", role)
            putJsonArray("parts") {
              if (m.role == "user" && imgFile != null) {
                add(buildJsonObject {
                  putJsonObject("inlineData") {
                    put("mimeType", guessImageMime(imgFile))
                    put("data", FlexBase64.encode(imgFile.readBytes()))
                  }
                })
              }
              if (m.role == "user" && vidFile != null) {
                val vidMime = guessVideoMime(vidFile)
                val remoteUri = uploadedVideoUris[vidFile.absolutePath]
                if (remoteUri != null) {
                  add(buildJsonObject {
                    putJsonObject("fileData") {
                      put("mimeType", vidMime)
                      put("fileUri", remoteUri)
                    }
                  })
                } else {
                  add(buildJsonObject {
                    putJsonObject("inlineData") {
                      put("mimeType", vidMime)
                      put("data", FlexBase64.encode(vidFile.readBytes()))
                    }
                  })
                }
              }
              val promptText = m.text.ifBlank {
                when {
                  vidFile != null -> "Analyze this video."
                  imgFile != null -> "Describe this image."
                  else -> ""
                }
              }
              if (promptText.isNotBlank()) {
                add(buildJsonObject { put("text", promptText) })
              }
            }
          })
        }
      }
      putJsonObject("generationConfig") {
        put("temperature", cfg.temperature)
      }
    }

    val encodedKey = URLEncoder.encode(cfg.activeApiKey, "UTF-8")
    val url = "${cfg.activeBaseUrl}/models/${cfg.activeModel}:streamGenerateContent?alt=sse&key=$encodedKey"
    streamSse(url, payload.toString(), emptyMap()) { data ->
      val obj = runCatching { aiJson.parseToJsonElement(data).asObj() }.getOrNull() ?: return@streamSse true
      val errMsg = obj["error"].asObj()?.get("message").asStr()
      if (!errMsg.isNullOrBlank()) error(errMsg)

      val parts = obj["candidates"].asArr()?.firstOrNull()?.asObj()
        ?.get("content").asObj()?.get("parts").asArr().orEmpty()
      for (partEl in parts) {
        val part = partEl.asObj() ?: continue
        val text = part["text"].asStr()
        val isThought = part["thought"].asBool() == true
        if (!text.isNullOrEmpty()) {
          if (isThought) onDelta("", text, null) else onDelta(text, "", null)
        }
        val inline = part["inlineData"].asObj() ?: part["inline_data"].asObj()
        val b64 = inline?.get("data").asStr()
        if (!b64.isNullOrEmpty()) {
          val mime = inline?.get("mimeType").asStr() ?: inline?.get("mime_type").asStr() ?: "image/png"
          val ext = if (mime.contains("jpeg") || mime.contains("jpg")) "jpg" else "png"
          val file = saveMediaFile(FlexBase64.decode(b64), "ai_img", ext)
          onDelta("", "", file)
        }
      }
      true
    }
  }

  private suspend fun streamAnthropic(
    cfg: FlexAiConfig,
    history: List<AiChatMessage>,
    systemPrompt: String,
    onDelta: suspend (String, String, File?) -> Unit,
  ) {
    val payload = buildJsonObject {
      put("model", cfg.activeModel)
      put("max_tokens", 4096)
      put("stream", true)
      put("temperature", cfg.temperature)
      if (systemPrompt.isNotBlank()) {
        put("system", systemPrompt)
      }
      putJsonArray("messages") {
        history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null || it.videoPath != null) }.forEach { m ->
          if (m.role == "user" && m.videoPath != null && File(m.videoPath).exists()) {
            error("Anthropic Claude API does not accept video files directly. Switch provider to Google Gemini or OpenRouter to analyze videos.")
          }
          val imgFile = m.imagePath?.let { File(it) }?.takeIf { it.exists() }
          if (m.role == "user" && imgFile != null) {
            add(buildJsonObject {
              put("role", "user")
              putJsonArray("content") {
                add(buildJsonObject {
                  put("type", "image")
                  putJsonObject("source") {
                    put("type", "base64")
                    put("media_type", guessImageMime(imgFile))
                    put("data", FlexBase64.encode(imgFile.readBytes()))
                  }
                })
                add(buildJsonObject {
                  put("type", "text")
                  put("text", m.text.ifBlank { "Describe this image." })
                })
              }
            })
          } else {
            add(buildJsonObject {
              put("role", m.role)
              put("content", m.text)
            })
          }
        }
      }
    }

    val headers = mapOf(
      "x-api-key" to cfg.activeApiKey,
      "anthropic-version" to "2023-06-01"
    )
    streamSse("${cfg.activeBaseUrl}/messages", payload.toString(), headers) { data ->
      val obj = runCatching { aiJson.parseToJsonElement(data).asObj() }.getOrNull() ?: return@streamSse true
      val type = obj["type"].asStr()
      if (type == "error") {
        val msg = obj["error"].asObj()?.get("message").asStr() ?: "Anthropic API error"
        error(msg)
      }
      if (type == "content_block_delta") {
        val delta = obj["delta"].asObj()
        when (delta?.get("type").asStr()) {
          "text_delta" -> delta?.get("text").asStr()?.takeIf { it.isNotEmpty() }?.let { onDelta(it, "", null) }
          "thinking_delta" -> delta?.get("thinking").asStr()?.takeIf { it.isNotEmpty() }?.let { onDelta("", it, null) }
        }
      }
      type != "message_stop"
    }
  }

  // =========================================================================
  // HTTP / SSE УТИЛИТЫ
  // =========================================================================
  private suspend fun streamSse(
    urlStr: String,
    jsonBody: String,
    headers: Map<String, String>,
    onEventData: suspend (String) -> Boolean,
  ) {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 25_000
      readTimeout = 120_000
      setRequestProperty("Content-Type", "application/json; charset=utf-8")
      setRequestProperty("Accept", "text/event-stream")
      headers.forEach { (k, v) -> setRequestProperty(k, v) }
    }
    val jobHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
      runCatching { conn.disconnect() }
    }
    try {
      OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
      val code = conn.responseCode
      if (code !in 200..299) {
        val errBody = (conn.errorStream ?: conn.inputStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        error(extractHttpErrorMessage(code, errBody))
      }
      BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
        while (currentCoroutineContext().isActive) {
          val line = reader.readLine() ?: break
          if (!line.startsWith("data:")) continue
          val payload = line.removePrefix("data:").trim()
          if (payload.isEmpty()) continue
          val shouldContinue = onEventData(payload)
          if (!shouldContinue) break
        }
      }
    } finally {
      jobHandle?.dispose()
      runCatching { conn.disconnect() }
    }
  }

  private fun httpPostJson(
    urlStr: String,
    jsonBody: String,
    headers: Map<String, String>,
    readTimeoutMs: Int = 60_000,
  ): String {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 25_000
      readTimeout = readTimeoutMs
      setRequestProperty("Content-Type", "application/json; charset=utf-8")
      headers.forEach { (k, v) -> setRequestProperty(k, v) }
    }
    return try {
      OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
      val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
      if (code !in 200..299) error(extractHttpErrorMessage(code, body))
      body
    } finally {
      runCatching { conn.disconnect() }
    }
  }

  private fun httpGet(urlStr: String, headers: Map<String, String>): String {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      connectTimeout = 20_000
      readTimeout = 30_000
      headers.forEach { (k, v) -> setRequestProperty(k, v) }
    }
    return try {
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
      val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
      if (code !in 200..299) error(extractHttpErrorMessage(code, body))
      body
    } finally {
      runCatching { conn.disconnect() }
    }
  }

  private fun httpGetBytes(urlStr: String, headers: Map<String, String>): ByteArray {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      instanceFollowRedirects = true
      connectTimeout = 25_000
      readTimeout = 120_000
      headers.forEach { (k, v) -> setRequestProperty(k, v) }
    }
    return try {
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        error(extractHttpErrorMessage(code, err))
      }
      conn.inputStream.use { it.readBytes() }
    } finally {
      runCatching { conn.disconnect() }
    }
  }

  private fun extractHttpErrorMessage(code: Int, body: String): String {
    val parsed = runCatching { aiJson.parseToJsonElement(body).asObj() }.getOrNull()
    val nested = parsed?.get("error").asObj()?.get("message").asStr()
      ?: parsed?.get("message").asStr()
      ?: parsed?.get("detail").asStr()
    return if (!nested.isNullOrBlank()) "HTTP $code: $nested" else "HTTP $code: ${body.take(220)}"
  }

  private fun guessImageMime(file: File): String = when (file.extension.lowercase()) {
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> "image/jpeg"
  }

  private fun guessVideoMime(file: File): String = when (file.extension.lowercase()) {
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "avi" -> "video/x-msvideo"
    "mkv" -> "video/x-matroska"
    "mpeg", "mpg" -> "video/mpeg"
    else -> "video/mp4"
  }

  private fun saveMediaFile(bytes: ByteArray, prefix: String, ext: String): File {
    val dir = File(getAppFilePath(MEDIA_DIR))
    if (!dir.exists()) dir.mkdirs()
    val file = File(dir, "${prefix}_${Clock.System.now().toEpochMilliseconds()}.$ext")
    file.writeBytes(bytes)
    return file
  }

  // =========================================================================
  // ХРАНЕНИЕ КОНФИГА, КЭША МОДЕЛЕЙ И ИСТОРИИ ЧАТОВ НА ДИСКЕ
  // =========================================================================
  private fun settingsDir(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun loadConfigLocked() {
    runCatching {
      val f = File(settingsDir(), CONFIG_FILE)
      if (!f.exists()) return
      val obj = aiJson.parseToJsonElement(f.readText()).asObj() ?: return
      val activeProvider = AiProvider.fromId(obj["activeProvider"].asStr())
      val apiKeys = obj["apiKeys"].asObj().orEmpty().mapNotNull { (k, v) ->
        val p = AiProvider.entries.firstOrNull { it.id == k } ?: return@mapNotNull null
        val s = v.asStr() ?: return@mapNotNull null
        p to s
      }.toMap()
      val selectedModels = obj["selectedModels"].asObj().orEmpty().mapNotNull { (k, v) ->
        val p = AiProvider.entries.firstOrNull { it.id == k } ?: return@mapNotNull null
        val s = v.asStr() ?: return@mapNotNull null
        p to s
      }.toMap()
      val imageModels = obj["imageModels"].asObj().orEmpty().mapNotNull { (k, v) ->
        val p = AiProvider.entries.firstOrNull { it.id == k } ?: return@mapNotNull null
        val s = v.asStr() ?: return@mapNotNull null
        p to s
      }.toMap()
      val videoModels = obj["videoModels"].asObj().orEmpty().mapNotNull { (k, v) ->
        val p = AiProvider.entries.firstOrNull { it.id == k } ?: return@mapNotNull null
        val s = v.asStr() ?: return@mapNotNull null
        if (isNonClipVideoModel(s, "", "")) return@mapNotNull null
        p to s
      }.toMap()
      _configState.value = FlexAiConfig(
        activeProvider = activeProvider,
        apiKeys = apiKeys,
        selectedModels = selectedModels,
        imageModels = imageModels,
        videoModels = videoModels,
        customBaseUrl = obj["customBaseUrl"].asStr() ?: AiProvider.CUSTOM.defaultBaseUrl,
        systemPrompt = obj["systemPrompt"].asStr() ?: _configState.value.systemPrompt,
        temperature = obj["temperature"].asDouble() ?: 0.7
      )
    }
  }

  private fun saveConfigLocked(cfg: FlexAiConfig) {
    runCatching {
      val root = buildJsonObject {
        put("activeProvider", cfg.activeProvider.id)
        put("customBaseUrl", cfg.customBaseUrl)
        put("systemPrompt", cfg.systemPrompt)
        put("temperature", cfg.temperature)
        putJsonObject("apiKeys") { cfg.apiKeys.forEach { (p, k) -> put(p.id, k) } }
        putJsonObject("selectedModels") { cfg.selectedModels.forEach { (p, m) -> put(p.id, m) } }
        putJsonObject("imageModels") { cfg.imageModels.forEach { (p, m) -> put(p.id, m) } }
        putJsonObject("videoModels") { cfg.videoModels.forEach { (p, m) -> put(p.id, m) } }
      }
      File(settingsDir(), CONFIG_FILE).writeText(root.toString())
    }
  }

  private fun loadModelsCacheLocked() {
    runCatching {
      val f = File(settingsDir(), MODELS_CACHE_FILE)
      if (!f.exists()) return
      val root = aiJson.parseToJsonElement(f.readText()).asObj() ?: return
      if (root["_cacheVersion"].asLong() != MODELS_CACHE_VERSION) {
        f.delete()
        return
      }
      fetchedModelsByProvider.clear()
      root.forEach { (providerId, el) ->
        if (providerId == "_cacheVersion") return@forEach
        val provider = AiProvider.entries.firstOrNull { it.id == providerId } ?: return@forEach
        val obj = el.asObj() ?: return@forEach
        fun parseList(key: String): List<AiModelInfo> = obj[key].asArr().orEmpty().mapNotNull { mEl ->
          val mo = mEl.asObj() ?: return@mapNotNull null
          val id = mo["id"].asStr()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
          AiModelInfo(
            id = id,
            displayName = mo["displayName"].asStr().orEmpty().ifBlank { id },
            description = mo["description"].asStr().orEmpty(),
            supportedMethods = mo["methods"].asArr().orEmpty().mapNotNull { it.asStr() },
            outputModalities = mo["modalities"].asArr().orEmpty().mapNotNull { it.asStr() }
          )
        }
        fetchedModelsByProvider[provider] = AiProviderModels(
          chat = parseList("chat"),
          image = parseList("image"),
          video = parseList("video").filterNot { isNonClipVideoModel(it.id, it.displayName, it.description) },
          fetchedFromApi = false,
          loadedFromCache = true
        )
      }
    }
  }

  private fun saveModelsCacheLocked() {
    runCatching {
      val root = buildJsonObject {
        put("_cacheVersion", MODELS_CACHE_VERSION)
        fetchedModelsByProvider.forEach { (provider, catalog) ->
          putJsonObject(provider.id) {
            fun putList(key: String, list: List<AiModelInfo>) {
              putJsonArray(key) {
                list.forEach { m ->
                  add(buildJsonObject {
                    put("id", m.id)
                    put("displayName", m.displayName)
                    if (m.description.isNotBlank()) put("description", m.description.take(240))
                    if (m.supportedMethods.isNotEmpty()) {
                      putJsonArray("methods") { m.supportedMethods.forEach { add(JsonPrimitive(it)) } }
                    }
                    if (m.outputModalities.isNotEmpty()) {
                      putJsonArray("modalities") { m.outputModalities.forEach { add(JsonPrimitive(it)) } }
                    }
                  })
                }
              }
            }
            putList("chat", catalog.chat)
            putList("image", catalog.image)
            putList("video", catalog.video)
          }
        }
      }
      File(settingsDir(), MODELS_CACHE_FILE).writeText(root.toString())
    }
  }

  private fun loadSessionsLocked() {
    runCatching {
      val f = File(settingsDir(), SESSIONS_FILE)
      if (f.exists()) {
        val arr = aiJson.parseToJsonElement(f.readText()).asArr()
        _sessions.clear()
        arr.orEmpty().forEach { el ->
          val o = el.asObj() ?: return@forEach
          val id = o["id"].asStr() ?: return@forEach
          val msgs = o["messages"].asArr().orEmpty().mapNotNull { mEl ->
            val mo = mEl.asObj() ?: return@mapNotNull null
            AiChatMessage(
              id = mo["id"].asStr() ?: return@mapNotNull null,
              role = mo["role"].asStr() ?: "user",
              text = mo["text"].asStr().orEmpty(),
              thinking = mo["thinking"].asStr().orEmpty(),
              imagePath = mo["imagePath"].asStr(),
              videoPath = mo["videoPath"].asStr(),
              timestampMs = mo["timestampMs"].asLong() ?: 0L,
              modelUsed = mo["modelUsed"].asStr(),
              isError = mo["isError"].asBool() == true
            )
          }
          _sessions.add(
            AiChatSession(
              id = id,
              title = o["title"].asStr() ?: "AI Chat",
              createdAtMs = o["createdAtMs"].asLong() ?: 0L,
              updatedAtMs = o["updatedAtMs"].asLong() ?: 0L,
              messages = msgs
            )
          )
        }
      }
    }
    if (_sessions.isEmpty()) {
      val now = Clock.System.now().toEpochMilliseconds()
      _sessions.add(
        AiChatSession(
          id = "ai_${now}_${(100..999).random()}",
          title = "New AI Chat",
          createdAtMs = now,
          updatedAtMs = now,
          messages = emptyList()
        )
      )
      saveSessionsLocked()
    }
    _activeSessionId.value = _sessions.firstOrNull()?.id
  }

  private fun saveSessionsLocked() {
    runCatching {
      val arr = buildJsonArray {
        _sessions.take(30).forEach { s ->
          add(buildJsonObject {
            put("id", s.id)
            put("title", s.title)
            put("createdAtMs", s.createdAtMs)
            put("updatedAtMs", s.updatedAtMs)
            putJsonArray("messages") {
              s.messages.takeLast(120).forEach { m ->
                add(buildJsonObject {
                  put("id", m.id)
                  put("role", m.role)
                  put("text", m.text)
                  if (m.thinking.isNotEmpty()) put("thinking", m.thinking)
                  m.imagePath?.let { put("imagePath", it) }
                  m.videoPath?.let { put("videoPath", it) }
                  put("timestampMs", m.timestampMs)
                  m.modelUsed?.let { put("modelUsed", it) }
                  if (m.isError) put("isError", true)
                })
              }
            }
          })
        }
      }
      File(settingsDir(), SESSIONS_FILE).writeText(arr.toString())
    }
  }
}

private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray
private fun JsonElement?.asStr(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.asBool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull

/** Чистый Kotlin Base64 для совместимости с любым Android minSdk и Desktop JVM */
internal object FlexBase64 {
  private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
  private val DECODE = IntArray(128) { -1 }.apply {
    for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
  }

  fun encode(data: ByteArray): String {
    val out = StringBuilder((data.size + 2) / 3 * 4)
    var i = 0
    while (i < data.size) {
      val b0 = data[i++].toInt() and 0xFF
      val b1 = if (i < data.size) data[i++].toInt() and 0xFF else -1
      val b2 = if (i < data.size) data[i++].toInt() and 0xFF else -1
      out.append(ALPHABET[b0 shr 2])
      out.append(ALPHABET[((b0 and 0x03) shl 4) or (if (b1 >= 0) (b1 shr 4) else 0)])
      out.append(if (b1 >= 0) ALPHABET[((b1 and 0x0F) shl 2) or (if (b2 >= 0) (b2 shr 6) else 0)] else '=')
      out.append(if (b2 >= 0) ALPHABET[b2 and 0x3F] else '=')
    }
    return out.toString()
  }

  fun decode(input: String): ByteArray {
    val clean = buildString(input.length) {
      for (c in input) {
        if (c == '=' || (c.code < 128 && DECODE[c.code] >= 0)) append(c)
      }
    }
    if (clean.isEmpty()) return ByteArray(0)
    val pad = when {
      clean.endsWith("==") -> 2
      clean.endsWith("=") -> 1
      else -> 0
    }
    val out = ByteArray((clean.length * 3) / 4 - pad)
    var outIdx = 0
    var i = 0
    while (i + 3 < clean.length) {
      val v0 = DECODE[clean[i].code]
      val v1 = DECODE[clean[i + 1].code]
      val v2 = if (clean[i + 2] == '=') 0 else DECODE[clean[i + 2].code]
      val v3 = if (clean[i + 3] == '=') 0 else DECODE[clean[i + 3].code]
      val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
      if (outIdx < out.size) out[outIdx++] = ((triple shr 16) and 0xFF).toByte()
      if (outIdx < out.size) out[outIdx++] = ((triple shr 8) and 0xFF).toByte()
      if (outIdx < out.size) out[outIdx++] = (triple and 0xFF).toByte()
      i += 4
    }
    return out
  }
}
