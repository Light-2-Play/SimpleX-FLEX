package chat.simplex.common.platform

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

actual object FlexLocalAiRuntime {
  private const val PKG = "com.google.ai.edge.litertlm"
  private const val HELPER_MAX_TOKENS = 1024
  private const val AUDIO_MAX_TOKENS = 2048
  private const val IDLE_UNLOAD_DELAY_SEC = 90L

  private val workerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "FlexLiteRtLmWorker").apply { isDaemon = true }
  }
  private val singleThreadDispatcher = workerExecutor.asCoroutineDispatcher()

  private var loadedEngine: Any? = null
  private var loadedModelPath: String? = null
  private var loadedPref: LocalAiBackendPref? = null
  private var loadedWithAudio: Boolean = false
  private var resolvedBackendLabel: String = "Idle"
  private var idleUnloadFuture: ScheduledFuture<*>? = null

  actual val isSupported: Boolean = true
  actual val supportsNativeAudio: Boolean = true

  actual val activeBackendName: String
    get() = resolvedBackendLabel

  actual suspend fun generate(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    temperature: Double,
  ): String = withContext(singleThreadDispatcher) {
    cancelScheduledUnload()

    val file = File(modelPath)
    if (!file.exists()) {
      error("Local model file not found: ${file.name}")
    }

    try {
      val engine = getOrInitializeEngine(file, backendPref, enableAudio = false)
      val convConfig = buildConversationConfig(systemPrompt, temperature)
      val createConvMethod = engine.javaClass.methods.firstOrNull { m ->
        m.name == "createConversation" && m.parameterTypes.size == 1 && m.parameterTypes[0].isInstance(convConfig)
      } ?: error("LiteRT-LM createConversation(ConversationConfig) not found.")

      val conversation = createConvMethod.invoke(engine, convConfig)
        ?: error("LiteRT-LM failed to create conversation.")

      try {
        sendMessageOnConversation(conversation, userPrompt)
      } finally {
        runCatching { (conversation as? AutoCloseable)?.close() }
      }
    } catch (ite: InvocationTargetException) {
      throw ite.targetException ?: ite
    } finally {
      scheduleIdleUnload()
    }
  }

  actual suspend fun generateWithAudio(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    wavFilePath: String,
    temperature: Double,
  ): String = withContext(singleThreadDispatcher) {
    cancelScheduledUnload()

    val modelFile = File(modelPath)
    if (!modelFile.exists()) error("Local model file not found: ${modelFile.name}")
    val wavFile = File(wavFilePath)
    if (!wavFile.exists() || wavFile.length() <= 44L) error("Audio WAV file is missing or empty.")

    try {
      val engine = getOrInitializeEngine(modelFile, backendPref, enableAudio = true)
      val convConfig = buildConversationConfig(systemPrompt, temperature)
      val createConvMethod = engine.javaClass.methods.firstOrNull { m ->
        m.name == "createConversation" && m.parameterTypes.size == 1 && m.parameterTypes[0].isInstance(convConfig)
      } ?: error("LiteRT-LM createConversation(ConversationConfig) not found.")

      val conversation = createConvMethod.invoke(engine, convConfig)
        ?: error("LiteRT-LM failed to create audio conversation.")

      try {
        val multimodalContents = buildContentsWithAudioAndText(wavFile, userPrompt)
        sendContentsOnConversation(conversation, multimodalContents)
      } finally {
        runCatching { (conversation as? AutoCloseable)?.close() }
      }
    } catch (ite: InvocationTargetException) {
      throw ite.targetException ?: ite
    } finally {
      scheduleIdleUnload()
    }
  }

  actual suspend fun unload() = withContext(singleThreadDispatcher) {
    cancelScheduledUnload()
    closeLoadedEngineLocked()
  }

  private fun cancelScheduledUnload() {
    idleUnloadFuture?.cancel(false)
    idleUnloadFuture = null
  }

  private fun scheduleIdleUnload() {
    cancelScheduledUnload()
    if (loadedEngine != null) {
      idleUnloadFuture = workerExecutor.schedule(
        { closeLoadedEngineLocked() },
        IDLE_UNLOAD_DELAY_SEC,
        TimeUnit.SECONDS
      )
    }
  }

  private fun getOrInitializeEngine(modelFile: File, pref: LocalAiBackendPref, enableAudio: Boolean): Any {
    val existing = loadedEngine
    if (
      existing != null &&
      loadedModelPath == modelFile.absolutePath &&
      loadedPref == pref &&
      (!enableAudio || loadedWithAudio)
    ) {
      return existing
    }
    closeLoadedEngineLocked()

    val cacheDir = File(androidAppContext.cacheDir, "litertlm_cache").apply {
      if (!exists()) mkdirs()
    }

    fun tryInit(backend: Any, label: String): Any {
      val audioBackend = if (enableAudio) createCpuBackend() else null
      val engineCfg = buildEngineConfig(
        modelPath = modelFile.absolutePath,
        cacheDirPath = cacheDir.absolutePath,
        backend = backend,
        audioBackend = audioBackend,
        maxNumTokens = if (enableAudio) AUDIO_MAX_TOKENS else HELPER_MAX_TOKENS
      )
      val engineClass = Class.forName("$PKG.Engine")
      val ctor = engineClass.constructors.firstOrNull { c ->
        c.parameterTypes.size == 1 && c.parameterTypes[0].isInstance(engineCfg)
      } ?: error("LiteRT-LM Engine(EngineConfig) constructor not found.")

      val eng = ctor.newInstance(engineCfg)
      try {
        val initMethod = engineClass.getMethod("initialize")
        initMethod.invoke(eng)
      } catch (t: Throwable) {
        runCatching { (eng as? AutoCloseable)?.close() }
        throw unwrap(t)
      }

      loadedEngine = eng
      loadedModelPath = modelFile.absolutePath
      loadedPref = pref
      loadedWithAudio = enableAudio
      resolvedBackendLabel = if (enableAudio) "$label + Audio" else label
      return eng
    }

    return when (pref) {
      LocalAiBackendPref.CPU -> tryInit(createCpuBackend(), "CPU")
      LocalAiBackendPref.GPU -> tryInit(createGpuBackend(), "GPU")
      LocalAiBackendPref.AUTO -> {
        var gpuErr: Throwable? = null
        try {
          tryInit(createGpuBackend(), "GPU")
        } catch (t: Throwable) {
          gpuErr = unwrap(t)
          try {
            tryInit(createCpuBackend(), "CPU")
          } catch (cpuT: Throwable) {
            val cErr = unwrap(cpuT)
            error(
              "GPU failed: ${shortReason(gpuErr)}\n" +
                "CPU fallback failed: ${shortReason(cErr)}"
            )
          }
        }
      }
    }
  }

  private fun unwrap(t: Throwable): Throwable =
    if (t is InvocationTargetException) t.targetException ?: t else t

  private fun shortReason(t: Throwable?): String {
    val msg = t?.message?.trim().orEmpty()
    if (msg.isEmpty()) return t?.javaClass?.simpleName ?: "Unknown error"
    return if (msg.length > 260) msg.take(260) + "..." else msg
  }

  private fun createCpuBackend(): Any {
    val cpuClass = Class.forName("$PKG.Backend\$CPU")
    runCatching {
      val inst = cpuClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
      if (inst != null) return inst
    }
    runCatching { return cpuClass.getDeclaredConstructor().newInstance() }
    val nullableIntCtor = cpuClass.constructors.firstOrNull { c ->
      !c.isSynthetic && c.parameterTypes.all { it == Integer::class.java }
    }
    if (nullableIntCtor != null) {
      val args = arrayOfNulls<Any>(nullableIntCtor.parameterTypes.size)
      return nullableIntCtor.newInstance(*args)
    }
    error("Cannot instantiate LiteRT-LM Backend.CPU")
  }

  private fun createGpuBackend(): Any {
    val gpuClass = Class.forName("$PKG.Backend\$GPU")
    runCatching {
      val inst = gpuClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
      if (inst != null) return inst
    }
    return gpuClass.getDeclaredConstructor().newInstance()
  }

  private fun buildEngineConfig(
    modelPath: String,
    cacheDirPath: String,
    backend: Any,
    audioBackend: Any?,
    maxNumTokens: Int,
  ): Any {
    val cfgClass = Class.forName("$PKG.EngineConfig")
    val backendClass = Class.forName("$PKG.Backend")

    val primaryCtor = cfgClass.constructors
      .filter { c ->
        !c.isSynthetic &&
          c.parameterTypes.size >= 2 &&
          c.parameterTypes[0] == String::class.java &&
          c.parameterTypes[1].isAssignableFrom(backendClass) &&
          c.parameterTypes.none { it.name.endsWith("DefaultConstructorMarker") }
      }
      .maxByOrNull { it.parameterTypes.size }

    if (primaryCtor != null) {
      var stringIdx = 0
      var backendIdx = 0
      var intIdx = 0
      val args = Array<Any?>(primaryCtor.parameterTypes.size) { i ->
        val pType = primaryCtor.parameterTypes[i]
        when {
          pType == String::class.java -> {
            stringIdx++
            when (stringIdx) {
              1 -> modelPath
              2 -> cacheDirPath
              else -> null
            }
          }
          pType.isAssignableFrom(backendClass) -> {
            backendIdx++
            when (backendIdx) {
              1 -> backend
              3 -> audioBackend
              else -> null
            }
          }
          pType == Int::class.javaPrimitiveType || pType == Integer::class.java -> {
            intIdx++
            if (intIdx == 1) maxNumTokens else if (pType.isPrimitive) 0 else null
          }
          else -> defaultArgFor(pType)
        }
      }
      runCatching { return primaryCtor.newInstance(*args) }
    }

    val twoArg = cfgClass.constructors.firstOrNull { c ->
      c.parameterTypes.size == 2 &&
        c.parameterTypes[0] == String::class.java &&
        c.parameterTypes[1].isAssignableFrom(backendClass)
    } ?: error("LiteRT-LM EngineConfig constructor not found.")

    return twoArg.newInstance(modelPath, backend)
  }

  private fun buildContentsOfText(text: String): Any {
    val contentsClass = Class.forName("$PKG.Contents")
    val staticOf = contentsClass.methods.firstOrNull { m ->
      m.name == "of" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    }
    if (staticOf != null) {
      return staticOf.invoke(null, text) ?: error("Contents.of returned null")
    }
    val companionField = contentsClass.getDeclaredField("Companion").apply { isAccessible = true }
    val companionObj = companionField.get(null)
    val compOf = companionObj.javaClass.methods.firstOrNull { m ->
      m.name == "of" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    } ?: error("LiteRT-LM Contents.of(String) not found.")
    return compOf.invoke(companionObj, text) ?: error("Contents.Companion.of returned null")
  }

  private fun buildContentsWithAudioAndText(wavFile: File, promptText: String): Any {
    val contentClass = Class.forName("$PKG.Content")
    val audioContent: Any = runCatching {
      val cls = Class.forName("$PKG.Content\$AudioFile")
      cls.getConstructor(String::class.java).newInstance(wavFile.absolutePath)
    }.getOrElse {
      val cls = Class.forName("$PKG.Content\$AudioBytes")
      cls.getConstructor(ByteArray::class.java).newInstance(wavFile.readBytes())
    }

    val textContent: Any = Class.forName("$PKG.Content\$Text")
      .getConstructor(String::class.java)
      .newInstance(promptText)

    val itemsList = listOf(audioContent, textContent)
    val contentsClass = Class.forName("$PKG.Contents")

    // Пробуем Contents.of(List<Content>)
    contentsClass.methods.firstOrNull { m ->
      m.name == "of" && m.parameterTypes.size == 1 && List::class.java.isAssignableFrom(m.parameterTypes[0])
    }?.let { m ->
      return m.invoke(null, itemsList) ?: error("Contents.of(List) returned null")
    }

    // Пробуем Companion.of(List<Content>) или Companion.of(vararg Content)
    val companionObj = runCatching {
      contentsClass.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
    }.getOrNull()

    if (companionObj != null) {
      companionObj.javaClass.methods.firstOrNull { m ->
        m.name == "of" && m.parameterTypes.size == 1 && List::class.java.isAssignableFrom(m.parameterTypes[0])
      }?.let { m ->
        return m.invoke(companionObj, itemsList) ?: error("Contents.Companion.of(List) returned null")
      }

      companionObj.javaClass.methods.firstOrNull { m ->
        m.name == "of" && m.parameterTypes.size == 1 && m.parameterTypes[0].isArray && m.parameterTypes[0].componentType.isAssignableFrom(contentClass)
      }?.let { m ->
        val arr = java.lang.reflect.Array.newInstance(contentClass, 2)
        java.lang.reflect.Array.set(arr, 0, audioContent)
        java.lang.reflect.Array.set(arr, 1, textContent)
        return m.invoke(companionObj, arr) ?: error("Contents.Companion.of(vararg) returned null")
      }
    }

    error("LiteRT-LM multimodal Contents.of(Audio, Text) not found.")
  }

  private fun buildSamplerConfig(temperature: Double): Any? = runCatching {
    val samplerClass = Class.forName("$PKG.SamplerConfig")
    val ctor = samplerClass.constructors
      .filter { c ->
        !c.isSynthetic &&
          c.parameterTypes.size >= 3 &&
          (c.parameterTypes[0] == Int::class.javaPrimitiveType || c.parameterTypes[0] == Integer::class.java) &&
          (c.parameterTypes[1] == Double::class.javaPrimitiveType || c.parameterTypes[1] == java.lang.Double::class.java) &&
          (c.parameterTypes[2] == Double::class.javaPrimitiveType || c.parameterTypes[2] == java.lang.Double::class.java)
      }
      .minByOrNull { it.parameterTypes.size }
      ?: return@runCatching null

    val args = arrayOfNulls<Any>(ctor.parameterTypes.size)
    args[0] = 20
    args[1] = 0.9
    args[2] = temperature
    for (i in 3 until args.size) {
      args[i] = defaultArgFor(ctor.parameterTypes[i])
    }
    ctor.newInstance(*args)
  }.getOrNull()

  private fun buildConversationConfig(systemPrompt: String, temperature: Double): Any {
    val convCfgClass = Class.forName("$PKG.ConversationConfig")
    val contentsClass = Class.forName("$PKG.Contents")
    val samplerClass = Class.forName("$PKG.SamplerConfig")
    val sysContents = buildContentsOfText(systemPrompt)
    val sampler = buildSamplerConfig(temperature)

    if (sampler != null) {
      val fourArg = convCfgClass.constructors.firstOrNull { c ->
        c.parameterTypes.size == 4 &&
          c.parameterTypes[0].isAssignableFrom(contentsClass) &&
          List::class.java.isAssignableFrom(c.parameterTypes[1]) &&
          List::class.java.isAssignableFrom(c.parameterTypes[2]) &&
          c.parameterTypes[3].isAssignableFrom(samplerClass)
      }
      if (fourArg != null) {
        return fourArg.newInstance(sysContents, emptyList<Any>(), emptyList<Any>(), sampler)
      }
    }

    val oneArg = convCfgClass.constructors.firstOrNull { c ->
      c.parameterTypes.size == 1 && c.parameterTypes[0].isAssignableFrom(contentsClass)
    }
    if (oneArg != null) {
      return oneArg.newInstance(sysContents)
    }

    error("LiteRT-LM ConversationConfig constructor not found.")
  }

  private fun sendMessageOnConversation(conversation: Any, userPrompt: String): String {
    val cls = conversation.javaClass
    val strMethod = cls.methods.firstOrNull { m ->
      m.name == "sendMessage" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    }
    if (strMethod != null) {
      return strMethod.invoke(conversation, userPrompt)?.toString().orEmpty()
    }
    val contents = buildContentsOfText(userPrompt)
    return sendContentsOnConversation(conversation, contents)
  }

  private fun sendContentsOnConversation(conversation: Any, contents: Any): String {
    val cls = conversation.javaClass
    val contentsClass = Class.forName("$PKG.Contents")
    val contentsMethod = cls.methods.firstOrNull { m ->
      m.name == "sendMessage" && m.parameterTypes.size == 1 && m.parameterTypes[0].isAssignableFrom(contentsClass)
    } ?: error("LiteRT-LM Conversation.sendMessage(Contents) method not found.")
    return contentsMethod.invoke(conversation, contents)?.toString().orEmpty()
  }

  private fun defaultArgFor(type: Class<*>): Any? = when (type) {
    Boolean::class.javaPrimitiveType -> false
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Float::class.javaPrimitiveType -> 0f
    Double::class.javaPrimitiveType -> 1.0
    List::class.java -> emptyList<Any>()
    Map::class.java -> emptyMap<Any, Any>()
    else -> null
  }

  private fun closeLoadedEngineLocked() {
    val eng = loadedEngine
    loadedEngine = null
    loadedModelPath = null
    loadedPref = null
    loadedWithAudio = false
    resolvedBackendLabel = "Idle"
    if (eng != null) {
      runCatching { (eng as? AutoCloseable)?.close() }
    }
  }
}
