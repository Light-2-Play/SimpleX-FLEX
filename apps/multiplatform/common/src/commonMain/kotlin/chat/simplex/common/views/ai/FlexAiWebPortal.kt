package chat.simplex.common.views.ai

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import chat.simplex.common.platform.AiProvider
import chat.simplex.common.platform.getAppFilePath
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.net.URI

enum class FlexWebAiSite(
  val label: String,
  val url: String,
  val provider: AiProvider,
) {
  GEMINI("Gemini", "https://gemini.google.com/app", AiProvider.GEMINI),
  AI_STUDIO("AI Studio", "https://aistudio.google.com", AiProvider.GEMINI),
  CHATGPT("ChatGPT", "https://chatgpt.com", AiProvider.OPENAI),
  CLAUDE("Claude", "https://claude.ai", AiProvider.ANTHROPIC),
  DEEPSEEK("DeepSeek", "https://chat.deepseek.com", AiProvider.DEEPSEEK),
  GROK("Grok", "https://grok.com", AiProvider.XAI),
  PERPLEXITY("Perplexity", "https://www.perplexity.ai", AiProvider.PERPLEXITY),
  MISTRAL("Le Chat", "https://chat.mistral.ai", AiProvider.MISTRAL),
  OPENROUTER("OpenRouter", "https://openrouter.ai/chat", AiProvider.OPENROUTER),
}

data class FlexWebAiConfig(
  val currentUrl: String = FlexWebAiSite.GEMINI.url,
  val activeProvider: AiProvider = AiProvider.GEMINI,
  val savedLinks: List<String> = emptyList(),
  val openInAppOnDesktop: Boolean = true,
) {
  val displayHost: String
    get() = runCatching {
      URI(currentUrl).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: currentUrl.removePrefix("https://").removePrefix("http://").substringBefore("/")
}

object FlexWebAiStore {
  private const val FILE_NAME = "flex_web_ai_config.json"

  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    prettyPrint = false
  }

  private val lock = Any()
  private var loaded = false

  private val _configState = mutableStateOf(FlexWebAiConfig())
  val configState: State<FlexWebAiConfig> = _configState

  fun ensureLoaded() {
    if (loaded) return
    synchronized(lock) {
      if (loaded) return
      loaded = true
      loadLocked()
    }
  }

  fun setOpenInAppOnDesktop(enabled: Boolean) {
    ensureLoaded()
    val updated = _configState.value.copy(openInAppOnDesktop = enabled)
    _configState.value = updated
    synchronized(lock) { saveLocked(updated) }
  }

  
  fun currentConfig(): FlexWebAiConfig {
    ensureLoaded()
    return _configState.value
  }

  fun normalizeUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return FlexWebAiSite.GEMINI.url
    return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
      trimmed
    } else {
      "https://$trimmed"
    }
  }

  fun detectProviderFromUrl(url: String): AiProvider {
    val host = runCatching { URI(normalizeUrl(url)).host?.lowercase().orEmpty() }.getOrDefault("")
    val full = url.lowercase()
    return when {
      host.contains("gemini.google") || host.contains("aistudio.google") || host.contains("bard.google") || full.contains("gemini") -> AiProvider.GEMINI
      host.contains("chatgpt") || host.contains("openai") || full.contains("chatgpt") -> AiProvider.OPENAI
      host.contains("claude.ai") || host.contains("anthropic") -> AiProvider.ANTHROPIC
      host.contains("deepseek") -> AiProvider.DEEPSEEK
      host.contains("grok.com") || host.contains("x.ai") || full.contains("grok") -> AiProvider.XAI
      host.contains("perplexity") -> AiProvider.PERPLEXITY
      host.contains("openrouter") -> AiProvider.OPENROUTER
      host.contains("mistral") -> AiProvider.MISTRAL
      host.contains("groq") -> AiProvider.GROQ
      else -> AiProvider.CUSTOM
    }
  }

  fun setActiveUrl(
    rawUrl: String,
    providerOverride: AiProvider? = null,
    addToSaved: Boolean = false,
  ): FlexWebAiConfig {
    ensureLoaded()
    val url = normalizeUrl(rawUrl)
    val provider = providerOverride ?: detectProviderFromUrl(url)
    val old = _configState.value
    val nextSaved = if (addToSaved && FlexWebAiSite.entries.none { it.url.equals(url, ignoreCase = true) }) {
      (listOf(url) + old.savedLinks.filterNot { it.equals(url, ignoreCase = true) }).take(12)
    } else {
      old.savedLinks
    }
    val updated = old.copy(
      currentUrl = url,
      activeProvider = provider,
      savedLinks = nextSaved
    )
    _configState.value = updated
    synchronized(lock) { saveLocked(updated) }
    return updated
  }

  fun setProviderLogo(provider: AiProvider) {
    ensureLoaded()
    val updated = _configState.value.copy(activeProvider = provider)
    _configState.value = updated
    synchronized(lock) { saveLocked(updated) }
  }

  fun removeSavedLink(url: String) {
    ensureLoaded()
    val old = _configState.value
    val updated = old.copy(savedLinks = old.savedLinks.filterNot { it.equals(url, ignoreCase = true) })
    _configState.value = updated
    synchronized(lock) { saveLocked(updated) }
  }

  private fun configFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, FILE_NAME)
  }

    private fun loadLocked() {
    runCatching {
      val f = configFile()
      if (!f.exists()) return
      val obj = json.parseToJsonElement(f.readText()) as? JsonObject ?: return
      val url = (obj["currentUrl"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: FlexWebAiSite.GEMINI.url
      val providerId = (obj["activeProvider"] as? JsonPrimitive)?.contentOrNull
      val provider = if (!providerId.isNullOrBlank()) AiProvider.fromId(providerId) else detectProviderFromUrl(url)
      val saved = (obj["savedLinks"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
      val openInApp = (obj["openInAppOnDesktop"] as? JsonPrimitive)?.contentOrNull?.let {
        it.equals("true", ignoreCase = true)
      } ?: true
      _configState.value = FlexWebAiConfig(
        currentUrl = url,
        activeProvider = provider,
        savedLinks = saved,
        openInAppOnDesktop = openInApp
      )
    }
  }

  private fun saveLocked(cfg: FlexWebAiConfig) {
    runCatching {
      val obj = buildJsonObject {
        put("currentUrl", cfg.currentUrl)
        put("activeProvider", cfg.activeProvider.id)
        put("openInAppOnDesktop", cfg.openInAppOnDesktop)
        putJsonArray("savedLinks") {
          cfg.savedLinks.forEach { add(JsonPrimitive(it)) }
        }
      }
      configFile().writeText(obj.toString())
    }
  }
}

expect fun launchFlexAiWebView(initialUrl: String? = null)
