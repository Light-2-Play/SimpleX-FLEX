package chat.simplex.common.platform

import androidx.compose.runtime.State

enum class FlexGpuRenderApi(val id: String, val label: String) {
  AUTO("auto", "Auto (D3D12 → OpenGL)"),
  DIRECT3D("DIRECT3D", "Direct3D 12"),
  OPENGL("OPENGL", "OpenGL"),
  SOFTWARE("SOFTWARE_COMPAT", "Software");

  companion object {
    fun fromId(id: String?): FlexGpuRenderApi =
      entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
  }
}

enum class FlexGpuPriority(val id: String, val label: String) {
  AUTO("auto", "Auto"),
  DISCRETE("discrete", "Discrete (Nvidia / AMD)"),
  INTEGRATED("integrated", "Integrated (Intel / AMD)");

  companion object {
    fun fromId(id: String?): FlexGpuPriority =
      entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
  }
}

expect object FlexGpuConfig {
  val renderApiState: State<FlexGpuRenderApi>
  val gpuPriorityState: State<FlexGpuPriority>
  val detectedGpusState: State<List<String>>
  val activeBackendState: State<String>
  val restartRequiredState: State<Boolean>

  fun applyStartupSystemProperties()
  fun refreshGpuInfo()
  fun setRenderApi(api: FlexGpuRenderApi)
  fun setGpuPriority(priority: FlexGpuPriority)
}
