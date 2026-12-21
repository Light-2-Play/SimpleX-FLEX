package chat.simplex.common.platform

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors

actual object FlexLocalAiRuntime {
  private const val PKG = "com.google.ai.edge.litertlm"

  // Один выделенный фоновый поток владеет Engine и Conversation (требование LiteRT-LM)
  private val singleThreadDispatcher = Executors.newSingleThreadExecutor { r ->
    Thread(r, "FlexLiteRtLmWorker").apply { isDaemon = true }
  }.asCoroutineDispatcher()

  private var loadedEngine: Any? = null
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

    try {
      val engine = getOrInitializeEngine(file, backendPref)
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
    }
  }

  actual suspend fun unload() = withContext(singleThreadDispatcher) {
    closeLoadedEngineLocked()
  }

  private fun getOrInitializeEngine(modelFile: File, pref: LocalAiBackendPref): Any {
    val existing = loadedEngine
    if (existing != null && loadedModelPath == modelFile.absolutePath && loadedPref == pref) {
      return existing
    }
    closeLoadedEngineLocked()

    fun tryInit(backend: Any, label: String): Any {
      val engineCfg = buildEngineConfig(modelFile.absolutePath, backend)
      val engineClass = Class.forName("$PKG.Engine")
      val ctor = engineClass.constructors.firstOrNull { c ->
        c.parameterTypes.size == 1 && c.parameterTypes[0].isInstance(engineCfg)
      } ?: error("LiteRT-LM Engine(EngineConfig) constructor not found.")

      val eng = ctor.newInstance(engineCfg)
      try {
        val initMethod = engineClass.getMethod("initialize")
        initMethod.invoke(eng)
      } catch (t: Throwable) {
        val cause = (t as? InvocationTargetException)?.targetException ?: t
        throw cause
      }

      // Сохраняем Engine только после успешного initialize()
      loadedEngine = eng
      loadedModelPath = modelFile.absolutePath
      loadedPref = pref
      resolvedBackendLabel = label
      return eng
    }

    return when (pref) {
      LocalAiBackendPref.CPU -> tryInit(createCpuBackend(), "CPU")
      LocalAiBackendPref.GPU -> tryInit(createGpuBackend(), "GPU")
      LocalAiBackendPref.AUTO -> {
        try {
          tryInit(createGpuBackend(), "GPU")
        } catch (_: Throwable) {
          tryInit(createCpuBackend(), "CPU")
        }
      }
    }
  }

  private fun createCpuBackend(): Any {
    val cpuClass = Class.forName("$PKG.Backend\$CPU")
    // 1. 0-arg constructor (если доступен)
    runCatching { return cpuClass.getDeclaredConstructor().newInstance() }
    // 2. Обычный data class constructor CPU(threadCount: Int? = null, numOfThreads: Int? = null)
    val nullableIntCtor = cpuClass.constructors.firstOrNull { c ->
      c.parameterTypes.all { it == Integer::class.java }
    }
    if (nullableIntCtor != null) {
      val args = arrayOfNulls<Any>(nullableIntCtor.parameterTypes.size)
      return nullableIntCtor.newInstance(*args)
    }
    error("Cannot instantiate LiteRT-LM Backend.CPU")
  }

  private fun createGpuBackend(): Any {
    val gpuClass = Class.forName("$PKG.Backend\$GPU")
    return gpuClass.getDeclaredConstructor().newInstance()
  }

  private fun buildEngineConfig(modelPath: String, backend: Any): Any {
    val cfgClass = Class.forName("$PKG.EngineConfig")
    val backendClass = Class.forName("$PKG.Backend")
    // @JvmOverloads гарантирует конструктор EngineConfig(String modelPath, Backend backend)
    val twoArg = cfgClass.constructors.firstOrNull { c ->
      c.parameterTypes.size == 2 &&
        c.parameterTypes[0] == String::class.java &&
        c.parameterTypes[1].isAssignableFrom(backendClass)
    }
    if (twoArg != null) {
      return twoArg.newInstance(modelPath, backend)
    }
    // Резерв: берём самый короткий конструктор, начинающийся с (String, Backend, ...)
    val fallback = cfgClass.constructors
      .filter { c ->
        c.parameterTypes.size >= 2 &&
          c.parameterTypes[0] == String::class.java &&
          c.parameterTypes[1].isAssignableFrom(backendClass) &&
          !c.isSynthetic
      }
      .minByOrNull { it.parameterTypes.size }
      ?: error("LiteRT-LM EngineConfig constructor not found.")

    val args = arrayOfNulls<Any>(fallback.parameterTypes.size)
    args[0] = modelPath
    args[1] = backend
    for (i in 2 until args.size) {
      args[i] = defaultArgFor(fallback.parameterTypes[i])
    }
    return fallback.newInstance(*args)
  }

  private fun buildContentsOfText(text: String): Any {
    val contentsClass = Class.forName("$PKG.Contents")
    // 1. @JvmStatic Contents.of(String)
    val staticOf = contentsClass.methods.firstOrNull { m ->
      m.name == "of" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    }
    if (staticOf != null) {
      return staticOf.invoke(null, text) ?: error("Contents.of returned null")
    }
    // 2. Contents.Companion.of(String)
    val companionField = contentsClass.getDeclaredField("Companion").apply { isAccessible = true }
    val companionObj = companionField.get(null)
    val compOf = companionObj.javaClass.methods.firstOrNull { m ->
      m.name == "of" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    } ?: error("LiteRT-LM Contents.of(String) not found.")
    return compOf.invoke(companionObj, text) ?: error("Contents.Companion.of returned null")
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

    // 1. Предпочитаем 4-аргументный @JvmOverloads: (Contents, List, List, SamplerConfig)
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

    // 2. Резерв: 1-аргументный @JvmOverloads: (Contents)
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
    // 1. sendMessage(String)
    val strMethod = cls.methods.firstOrNull { m ->
      m.name == "sendMessage" && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java
    }
    if (strMethod != null) {
      return strMethod.invoke(conversation, userPrompt)?.toString().orEmpty()
    }
    // 2. sendMessage(Contents)
    val contentsClass = Class.forName("$PKG.Contents")
    val contentsMethod = cls.methods.firstOrNull { m ->
      m.name == "sendMessage" && m.parameterTypes.size == 1 && m.parameterTypes[0].isAssignableFrom(contentsClass)
    }
    if (contentsMethod != null) {
      val contents = buildContentsOfText(userPrompt)
      return contentsMethod.invoke(conversation, contents)?.toString().orEmpty()
    }
    error("LiteRT-LM Conversation.sendMessage method not found.")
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
    resolvedBackendLabel = "Idle"
    if (eng != null) {
      runCatching { (eng as? AutoCloseable)?.close() }
    }
  }
}
