package chat.simplex.common.platform

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

actual object FlexGpuConfig {
  actual val renderApiState: State<FlexGpuRenderApi> = mutableStateOf(FlexGpuRenderApi.AUTO)
  actual val gpuPriorityState: State<FlexGpuPriority> = mutableStateOf(FlexGpuPriority.AUTO)
  actual val detectedGpusState: State<List<String>> = mutableStateOf(emptyList())
  actual val activeBackendState: State<String> = mutableStateOf("Android GPU")
  actual val restartRequiredState: State<Boolean> = mutableStateOf(false)

  actual fun applyStartupSystemProperties() {}
  actual fun refreshGpuInfo() {}
  actual fun setRenderApi(api: FlexGpuRenderApi) {}
  actual fun setGpuPriority(priority: FlexGpuPriority) {}
}
