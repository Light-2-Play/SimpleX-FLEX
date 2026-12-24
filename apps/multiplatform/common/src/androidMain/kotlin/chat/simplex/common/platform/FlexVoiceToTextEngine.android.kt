package chat.simplex.common.platform

import android.content.Context
import chat.simplex.common.model.CryptoFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Мост к уже скомпилированным WhisperTranscriber / AudioDecoder в модуле apps/android.
 * Регистрируется один раз в MainActivity.onCreate().
 */
object FlexAndroidVoiceHooks {
  @Volatile var transcribeWhisper: (suspend (CryptoFile, String) -> Result<String>)? = null
  @Volatile var decodeTo16kMonoPcm: (suspend (CryptoFile) -> FloatArray)? = null
}

actual object FlexVoicePlatformEngine {
  actual fun whisperModelDir(model: FlexVoiceModelType): File =
    File(androidAppContext.filesDir, "models/whisper_${model.id}")

  actual fun isWhisperModelAvailable(model: FlexVoiceModelType): Boolean {
    if (model.isGemmaPlus) return FlexLocalAiManager.findGemma4E2bModel() != null
    val dir = whisperModelDir(model)
    return model.whisperFileNames().all { name ->
      val f = File(dir, name)
      f.exists() && f.length() > 0L
    }
  }

  actual fun readLegacyPreferredModelId(): String? = runCatching {
    androidAppContext
      .getSharedPreferences("simplex_whisper", Context.MODE_PRIVATE)
      .getString("preferred_model", null)
  }.getOrNull()

  actual suspend fun transcribeWithWhisper(
    fileSource: CryptoFile,
    model: FlexVoiceModelType,
    onStatus: (String) -> Unit,
  ): Result<String> {
    val hook = FlexAndroidVoiceHooks.transcribeWhisper
      ?: return Result.failure(IllegalStateException("Android Whisper engine is not initialized."))
    onStatus("Transcribing (${model.badge})...")
    return hook(fileSource, model.id)
  }

  actual suspend fun decodeTo16kMonoWav(fileSource: CryptoFile): Result<File> = withContext(Dispatchers.IO) {
    runCatching {
      val hook = FlexAndroidVoiceHooks.decodeTo16kMonoPcm
        ?: error("Android audio decoder is not initialized.")
      val samples = hook(fileSource)
      if (samples.isEmpty()) error("Failed to decode voice message audio.")
      val wavFile = File.createTempFile("flex_voice_16k_", ".wav", androidAppContext.cacheDir)
      writePcm16MonoWav(samples, 16000, wavFile)
      wavFile
    }
  }
}
