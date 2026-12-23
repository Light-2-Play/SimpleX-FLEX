package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.util.Properties
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

actual object FlexGpuConfig {
  private val _renderApiState = mutableStateOf(FlexGpuRenderApi.AUTO)
  private val _gpuPriorityState = mutableStateOf(FlexGpuPriority.AUTO)
  private val _detectedGpusState = mutableStateOf<List<String>>(emptyList())
  private val _activeBackendState = mutableStateOf("Auto (Direct3D 12 / OpenGL)")
  private val _restartRequiredState = mutableStateOf(false)

  actual val renderApiState: State<FlexGpuRenderApi> = _renderApiState
  actual val gpuPriorityState: State<FlexGpuPriority> = _gpuPriorityState
  actual val detectedGpusState: State<List<String>> = _detectedGpusState
  actual val activeBackendState: State<String> = _activeBackendState
  actual val restartRequiredState: State<Boolean> = _restartRequiredState

  private var loaded = false
  private var appliedApi: FlexGpuRenderApi = FlexGpuRenderApi.AUTO
  private var appliedPriority: FlexGpuPriority = FlexGpuPriority.AUTO

  private fun configFile(): File {
    val os = System.getProperty("os.name", "").lowercase()
    val baseDir = when {
      os.contains("win") -> {
        val appData = System.getenv("APPDATA") ?: System.getProperty("user.home")
        File(appData, "SimpleX")
      }
      else -> File(System.getProperty("user.home"), ".simplex")
    }
    if (!baseDir.exists()) baseDir.mkdirs()
    return File(baseDir, "flex_gpu.properties")
  }

  private fun ensureLoaded() {
    if (loaded) return
    loaded = true
    runCatching {
      val f = configFile()
      if (!f.exists()) return
      val props = Properties()
      f.inputStream().use { props.load(it) }
      _renderApiState.value = FlexGpuRenderApi.fromId(props.getProperty("renderApi"))
      _gpuPriorityState.value = FlexGpuPriority.fromId(props.getProperty("gpuPriority"))
    }
  }

  private fun save() {
    runCatching {
      val props = Properties().apply {
        setProperty("renderApi", _renderApiState.value.id)
        setProperty("gpuPriority", _gpuPriorityState.value.id)
      }
      configFile().outputStream().use { props.store(it, "SimpleX FLEX GPU Settings") }
    }
  }

  actual fun applyStartupSystemProperties() {
    ensureLoaded()
    appliedApi = _renderApiState.value
    appliedPriority = _gpuPriorityState.value

    if (appliedApi != FlexGpuRenderApi.AUTO) {
      System.setProperty("skiko.renderApi", appliedApi.id)
    } else {
      // Убираем возможную принудительную блокировку SOFTWARE, чтобы Skiko использовал GPU (D3D12 -> OpenGL)
      if (System.getProperty("skiko.renderApi", "").uppercase().contains("SOFTWARE")) {
        System.clearProperty("skiko.renderApi")
      }
    }

    System.setProperty("skiko.gpu.priority", appliedPriority.id)
    System.setProperty("skiko.directx.gpu.priority", appliedPriority.id)

    if (System.getProperty("skiko.vsync.enabled") == null) {
      System.setProperty("skiko.vsync.enabled", "true")
    }
  }

  actual fun refreshGpuInfo() {
    ensureLoaded()
    thread(name = "FlexGpuDetector", isDaemon = true) {
      val detected = detectSystemGpus()
      val backend = detectActiveSkikoBackend()
      SwingUtilities.invokeLater {
        _detectedGpusState.value = detected
        _activeBackendState.value = backend
      }
    }
  }

  actual fun setRenderApi(api: FlexGpuRenderApi) {
    ensureLoaded()
    _renderApiState.value = api
    save()
    _restartRequiredState.value = (api != appliedApi) || (_gpuPriorityState.value != appliedPriority)
  }

  actual fun setGpuPriority(priority: FlexGpuPriority) {
    ensureLoaded()
    _gpuPriorityState.value = priority
    save()
    _restartRequiredState.value = (_renderApiState.value != appliedApi) || (priority != appliedPriority)
  }

  private fun detectActiveSkikoBackend(): String {
    val prop = System.getProperty("skiko.renderApi")
    if (!prop.isNullOrBlank()) return prop
    return runCatching {
      val cls = Class.forName("org.jetbrains.skiko.SkikoProperties")
      val instance = cls.getField("INSTANCE").get(null)
      val api = cls.getMethod("getRenderApi").invoke(instance)
      api?.toString()
    }.getOrNull() ?: "Auto (Direct3D 12)"
  }

  private fun detectSystemGpus(): List<String> {
    // Используем уже включённый в сборку oshi-core через reflection (без жёсткой зависимости в :common)
    val result = mutableListOf<String>()
    runCatching {
      val sysInfoCls = Class.forName("oshi.SystemInfo")
      val sysInfo = sysInfoCls.getDeclaredConstructor().newInstance()
      val hardware = sysInfoCls.getMethod("getHardware").invoke(sysInfo)
      val cards = hardware.javaClass.getMethod("getGraphicsCards").invoke(hardware) as? List<*>
      cards?.forEach { card ->
        if (card == null) return@forEach
        val name = runCatching { card.javaClass.getMethod("getName").invoke(card) as? String }.getOrNull().orEmpty().trim()
        val vendor = runCatching { card.javaClass.getMethod("getVendor").invoke(card) as? String }.getOrNull().orEmpty().trim()
        val tag = when {
          name.contains("nvidia", ignoreCase = true) || vendor.contains("nvidia", ignoreCase = true) -> "Nvidia"
          name.contains("amd", ignoreCase = true) || name.contains("radeon", ignoreCase = true) || vendor.contains("amd", ignoreCase = true) -> "AMD"
          name.contains("intel", ignoreCase = true) || vendor.contains("intel", ignoreCase = true) -> "Intel"
          else -> vendor.ifBlank { "GPU" }
        }
        val label = if (name.isNotBlank()) "$name ($tag)" else tag
        if (label.isNotBlank() && label !in result) {
          result.add(label)
        }
      }
    }
    return result
  }
}
