package chat.simplex.common.platform

actual object FlexLocalAiRuntime {
  actual val isSupported: Boolean = false
  actual val activeBackendName: String = "Unavailable"

  actual suspend fun generate(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    temperature: Double,
  ): String {
    error("On-device LiteRT-LM is currently enabled on Android builds.")
  }

  actual suspend fun unload() {}
}
