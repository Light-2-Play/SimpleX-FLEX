package chat.simplex.common.platform

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

actual object FlexLocalAiRuntime {
  // Один выделенный фоновый поток владеет Engine и Conversation (требование LiteRT-LM)
  private val singleThreadDispatcher = Executors.newSingleThreadExecutor { r ->
    Thread(r, "FlexLiteRtLmWorker").apply { isDaemon = true }
  }.asCoroutineDispatcher()

  private var loadedEngine: Engine? = null
  private var loadedModelPath: String? = null
  private var loadedPref: LocalAiBackendPref? = null
  private var resolvedBackendLabel: String = "Idle"

  actual val isSupported: Boolean = true

  actual val activeBackendName: String
    get() = resolvedBackendLabel

  actual suspend fun generate(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    temperature: Double,
  ): String = withContext(singleThreadDispatcher) {
    val file = File(modelPath)
    if (!file.exists()) {
      error("Local model file not found: ${file.name}")
    }

    val engine = getOrInitializeEngine(file, backendPref)
    val convConfig = ConversationConfig(
      systemInstruction = Contents.of(systemPrompt),
      samplerConfig = SamplerConfig(
        topK = 20,
        topP = 0.9,
        temperature = temperature
      )
    )
    engine.createConversation(convConfig).use { conversation ->
      conversation.sendMessage(userPrompt).toString()
    }
  }

  actual suspend fun unload() = withContext(singleThreadDispatcher) {
    closeLoadedEngineLocked()
  }

  private fun getOrInitializeEngine(modelFile: File, pref: LocalAiBackendPref): Engine {
    val existing = loadedEngine
    if (existing != null && loadedModelPath == modelFile.absolutePath && loadedPref == pref) {
      return existing
    }
    closeLoadedEngineLocked()

    val cacheDir = File(androidAppContext.cacheDir, "litertlm_cache").apply {
      if (!exists()) mkdirs()
    }

    fun tryInit(backend: Backend, label: String): Engine {
      val cfg = EngineConfig(
        modelPath = modelFile.absolutePath,
        backend = backend,
        cacheDir = cacheDir.absolutePath
      )
      val eng = Engine(cfg)
      eng.initialize()
      loadedEngine = eng
      loadedModelPath = modelFile.absolutePath
      loadedPref = pref
      resolvedBackendLabel = label
      return eng
    }

    return when (pref) {
      LocalAiBackendPref.CPU -> tryInit(Backend.CPU(), "CPU")
      LocalAiBackendPref.GPU -> tryInit(Backend.GPU(), "GPU")
      LocalAiBackendPref.AUTO -> {
        try {
          tryInit(Backend.GPU(), "GPU")
        } catch (_: Throwable) {
          // На части GPU-драйверов OpenCL/композиты могут не подняться — безопасно откатываемся на CPU
          tryInit(Backend.CPU(), "CPU")
        }
      }
    }
  }

  private fun closeLoadedEngineLocked() {
    val eng = loadedEngine
    loadedEngine = null
    loadedModelPath = null
    loadedPref = null
    resolvedBackendLabel = "Idle"
    if (eng != null) {
      runCatching { eng.close() }
    }
  }
}
