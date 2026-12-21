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
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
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
    defaultVideoModel = "sora-2",
    keyHint = "sk-proj-..."
  ),
  GEMINI(
    id = "gemini",
    displayName = "Google Gemini",
    shortName = "Gemini",
    protocol = AiWireProtocol.GEMINI,
    defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
    defaultChatModel = "gemini-2.5-flash",
    presetChatModels = listOf(
      "gemini-2.5-pro",
      "gemini-2.5-flash",
      "gemini-2.5-flash-lite",
      "gemini-2.0-flash"
    ),
    defaultImageModel = "imagen-3.0-generate-002",
    defaultVideoModel = "veo-2.0-generate-001",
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
    defaultImageModel = "google/gemini-2.5-flash-image-preview",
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

data class AiProviderModels(
  val chat: List<String> = emptyList(),
  val image: List<String> = emptyList(),
  val video: List<String> = emptyList(),
  val fetchedFromApi: Boolean = false,
) {
  fun forCategory(category: AiModelCategory): List<String> = when (category) {
    AiModelCategory.CHAT -> chat
    AiModelCategory.IMAGE -> image
    AiModelCategory.VIDEO -> video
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
      ?: "dall-e-3"

  val activeVideoModel: String
    get() = videoModels[activeProvider]?.takeIf { it.isNotBlank() }
      ?: activeProvider.defaultVideoModel
      ?: "veo-2.0-generate-001"
}

object FlexAiManager {
  private const val CONFIG_FILE = "flex_ai_config.json"
  private const val SESSIONS_FILE = "flex_ai_sessions.json"
  private const val MEDIA_DIR = "flex_ai_media"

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
    ensureLoaded()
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
    val active = getActiveSession()
    replaceSession(active.copy(title = "New AI Chat", messages = emptyList(), updatedAtMs = Clock.System.now().toEpochMilliseconds()))
  }

  fun appendMessage(sessionId: String, msg: AiChatMessage) {
    ensureLoaded()
    val idx = _sessions.indexOfFirst { it.id == sessionId }
    if (idx == -1) return
    val old = _sessions[idx]
    val newTitle = if (old.messages.isEmpty() && msg.role == "user" && msg.text.isNotBlank()) {
      msg.text.replace('\n', ' ').trim().take(36)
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

  fun getModelsFor(provider: AiProvider, category: AiModelCategory = AiModelCategory.CHAT): List<String> {
    return getCategorizedModels(provider).forCategory(category)
  }

  // =========================================================================
  // 1. ЗАГРУЗКА И КЛАССИФИКАЦИЯ МОДЕЛЕЙ (CHAT / IMAGE / VIDEO) ПО API-КЛЮЧУ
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
        AiWireProtocol.GEMINI -> {
          val encodedKey = URLEncoder.encode(key, "UTF-8")
          val body = httpGet("$baseUrl/models?pageSize=200&key=$encodedKey", emptyMap())
          val root = aiJson.parseToJsonElement(body).asObj()
          val chat = LinkedHashSet<String>()
          val image = LinkedHashSet<String>()
          val video = LinkedHashSet<String>()

          root?.get("models").asArr().orEmpty().forEach { el ->
            val obj = el.asObj() ?: return@forEach
            val name = obj["name"].asStr()?.removePrefix("models/")?.trim().orEmpty()
            if (name.isEmpty()) return@forEach
            val lower = name.lowercase()
            val methods = obj["supportedGenerationMethods"].asArr().orEmpty().mapNotNull { it.asStr() }

            val isVideo = lower.contains("veo") || methods.any { it.contains("predictLongRunning", true) }
            val isImage = !isVideo && (
              lower.contains("imagen") ||
                lower.contains("-image") ||
                lower.contains("image-generation") ||
                methods.any { it.equals("predict", true) }
              )
            val isExcludedFromChat = lower.contains("embedding") ||
              lower.contains("aqa") ||
              lower.contains("imagen") ||
              lower.contains("veo") ||
              lower.contains("tts") ||
              lower.contains("lyria") ||
              lower.contains("robotics")

            if (isVideo) video.add(name)
            if (isImage) image.add(name)
            if (!isExcludedFromChat && methods.any { it.equals("generateContent", true) }) {
              chat.add(name)
            }
          }
          AiProviderModels(
            chat = chat.sortedDescending(),
            image = image.sortedDescending(),
            video = video.sortedDescending(),
            fetchedFromApi = true
          )
        }

        AiWireProtocol.ANTHROPIC -> {
          val body = httpGet(
            "$baseUrl/models",
            mapOf(
              "x-api-key" to key,
              "anthropic-version" to "2023-06-01"
            )
          )
          val root = aiJson.parseToJsonElement(body).asObj()
          val chat = root?.get("data").asArr().orEmpty()
            .mapNotNull { it.asObj()?.get("id").asStr()?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
          AiProviderModels(
            chat = chat,
            image = emptyList(),
            video = emptyList(),
            fetchedFromApi = true
          )
        }

        AiWireProtocol.OPENAI_COMPATIBLE -> {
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
          val chat = LinkedHashSet<String>()
          val image = LinkedHashSet<String>()
          val video = LinkedHashSet<String>()

          dataArr.orEmpty().forEach { el ->
            val obj = el.asObj() ?: return@forEach
            val id = (obj["id"].asStr() ?: obj["name"].asStr())?.trim().orEmpty()
            if (id.isEmpty()) return@forEach
            val lower = id.lowercase()

            val outModalities = obj["architecture"].asObj()
              ?.get("output_modalities").asArr()
              .orEmpty()
              .mapNotNull { it.asStr()?.lowercase() }

            val isVideo = "video" in outModalities ||
              lower.contains("sora") ||
              lower.contains("veo") ||
              lower.contains("kling") ||
              lower.contains("runway") ||
              lower.contains("luma") ||
              lower.contains("video")

            val isImage = !isVideo && (
              "image" in outModalities ||
                lower.contains("gpt-image") ||
                lower.contains("dall-e") ||
                lower.contains("imagen") ||
                lower.contains("flux") ||
                lower.contains("grok-2-image") ||
                lower.contains("grok-imagine") ||
                lower.contains("stable-diffusion") ||
                lower.contains("sdxl") ||
                lower.contains("-image")
              )

            val isNonChatOnly = isVideo ||
              lower.contains("dall-e") ||
              lower.contains("gpt-image") ||
              lower.contains("imagen") ||
              lower.contains("grok-2-image") ||
              lower.contains("embedding") ||
              lower.contains("embed") ||
              lower.contains("whisper") ||
              lower.contains("tts") ||
              lower.contains("transcribe") ||
              lower.contains("moderation") ||
              lower.contains("rerank") ||
              lower.contains("babbage") ||
              lower.contains("davinci") ||
              lower.contains("realtime")

            if (isVideo) video.add(id)
            if (isImage) image.add(id)
            if (!isNonChatOnly && (outModalities.isEmpty() || "text" in outModalities)) {
              chat.add(id)
            }
          }
          AiProviderModels(
            chat = chat.sorted(),
            image = image.sorted(),
            video = video.sorted(),
            fetchedFromApi = true
          )
        }
      }

      synchronized(lock) {
        fetchedModelsByProvider[provider] = categorized
      }

      withContext(Dispatchers.Main) {
        _fetchedModelsVersion.value = _fetchedModelsVersion.value + 1
        if (autoSelectForConfig) {
          val cur = currentConfig()
          val nextChat = cur.selectedModels[provider]?.takeIf { it in categorized.chat }
            ?: categorized.chat.firstOrNull()
          val nextImg = cur.imageModels[provider]?.takeIf { it in categorized.image }
            ?: categorized.image.firstOrNull()
          val nextVid = cur.videoModels[provider]?.takeIf { it in categorized.video }
            ?: categorized.video.firstOrNull()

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

  // =========================================================================
  // 2. СТРИМИНГОВЫЙ ЧАТ (OPENAI / GEMINI / CLAUDE / DEEPSEEK / OPENROUTER / ...)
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
    runCatching {
      when (mediaType) {
        AiMediaType.IMAGE -> generateImageInternal(cfg, cleanPrompt, onProgress)
        AiMediaType.VIDEO -> generateVideoInternal(cfg, cleanPrompt, onProgress)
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
    onProgress?.invoke("Generating image via ${cfg.activeProvider.shortName}...")
    val provider = cfg.activeProvider
    val key = cfg.activeApiKey

    if (provider == AiProvider.GEMINI) {
      val model = cfg.activeImageModel
      val baseUrl = cfg.activeBaseUrl
      // 1) Нативный Gemini Image-модель (gemini-*-image*)
      if (model.startsWith("gemini", ignoreCase = true)) {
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
        error("Gemini did not return an image. Try switching image model to imagen-3.0-generate-002.")
      }

      // 2) Google Imagen (imagen-3.0-generate-002 / imagen-4.0-...)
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
        error("Imagen returned no image data.")
      }
      val ext = if (mime.contains("jpeg") || mime.contains("jpg")) "jpg" else "png"
      val file = saveMediaFile(FlexBase64.decode(b64), "ai_img", ext)
      return AiGeneratedMedia(file, AiMediaType.IMAGE, mime)
    }

    if (provider == AiProvider.OPENROUTER) {
      val payload = buildJsonObject {
        put("model", cfg.activeImageModel)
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
      error("OpenRouter model ${cfg.activeImageModel} did not return an image.")
    }

    if (provider == AiProvider.ANTHROPIC || provider == AiProvider.DEEPSEEK || provider == AiProvider.GROQ || provider == AiProvider.PERPLEXITY) {
      error("${provider.displayName} API does not support native image generation. Switch active provider to OpenAI, Gemini, xAI, or OpenRouter.")
    }

    // OpenAI / xAI / Custom OpenAI-compatible (/images/generations)
    val model = cfg.activeImageModel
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
      ?: error("No image returned by ${provider.displayName}.")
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
  // ГЕНЕРАЦИЯ ВИДЕО (GOOGLE GEMINI VEO / OPENAI SORA & COMPATIBLE)
  // =========================================================================
  private suspend fun generateVideoInternal(
    cfg: FlexAiConfig,
    prompt: String,
    onProgress: ((String) -> Unit)?,
  ): AiGeneratedMedia {
    val provider = cfg.activeProvider
    val key = cfg.activeApiKey
    val model = cfg.activeVideoModel

    if (provider == AiProvider.GEMINI) {
      onProgress?.invoke("Starting Veo video job...")
      val baseUrl = cfg.activeBaseUrl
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
        ?: error("Veo did not return an operation ID.")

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
        error("Veo finished without returning video bytes or URI.")
      }
      error("Video generation timed out.")
    }

    if (provider == AiProvider.OPENAI || provider == AiProvider.CUSTOM) {
      onProgress?.invoke("Starting video generation via ${provider.shortName}...")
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

    error("${provider.displayName} API does not support video generation. Switch active provider to Google Gemini (Veo) or OpenAI.")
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
  // ПРОТОКОЛЫ СТРИМИНГА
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
        history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null) }.forEach { m ->
          val imgFile = m.imagePath?.let { File(it) }?.takeIf { it.exists() && cfg.activeProvider.supportsVision }
          if (m.role == "user" && imgFile != null) {
            val mime = guessImageMime(imgFile)
            val b64 = FlexBase64.encode(imgFile.readBytes())
            add(buildJsonObject {
              put("role", "user")
              putJsonArray("content") {
                if (m.text.isNotBlank()) {
                  add(buildJsonObject {
                    put("type", "text")
                    put("text", m.text)
                  })
                }
                add(buildJsonObject {
                  put("type", "image_url")
                  putJsonObject("image_url") {
                    put("url", "data:$mime;base64,$b64")
                  }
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

  private suspend fun streamGemini(
    cfg: FlexAiConfig,
    history: List<AiChatMessage>,
    systemPrompt: String,
    onDelta: suspend (String, String, File?) -> Unit,
  ) {
    val payload = buildJsonObject {
      if (systemPrompt.isNotBlank()) {
        putJsonObject("systemInstruction") {
          putJsonArray("parts") {
            add(buildJsonObject { put("text", systemPrompt) })
          }
        }
      }
      putJsonArray("contents") {
        history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null) }.forEach { m ->
          val role = if (m.role == "assistant") "model" else "user"
          add(buildJsonObject {
            put("role", role)
            putJsonArray("parts") {
              if (m.text.isNotBlank()) {
                add(buildJsonObject { put("text", m.text) })
              }
              val imgFile = m.imagePath?.let { File(it) }?.takeIf { it.exists() }
              if (m.role == "user" && imgFile != null) {
                add(buildJsonObject {
                  putJsonObject("inlineData") {
                    put("mimeType", guessImageMime(imgFile))
                    put("data", FlexBase64.encode(imgFile.readBytes()))
                  }
                })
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
        history.filter { !it.isError && (it.text.isNotBlank() || it.imagePath != null) }.forEach { m ->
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
                if (m.text.isNotBlank()) {
                  add(buildJsonObject {
                    put("type", "text")
                    put("text", m.text)
                  })
                }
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

  private fun saveMediaFile(bytes: ByteArray, prefix: String, ext: String): File {
    val dir = File(getAppFilePath(MEDIA_DIR))
    if (!dir.exists()) dir.mkdirs()
    val file = File(dir, "${prefix}_${Clock.System.now().toEpochMilliseconds()}.$ext")
    file.writeBytes(bytes)
    return file
  }

  // =========================================================================
  // ХРАНЕНИЕ КОНФИГА И ИСТОРИИ ЧАТОВ НА ДИСКЕ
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
