package chat.simplex.common.platform

import chat.simplex.common.model.CryptoFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

actual object FlexVoicePlatformEngine {
  private const val MODELS_ROOT = "flex_voice_models"
  private const val RUNTIME_ROOT = "flex_voice_runtime"
  private const val SHERPA_RELEASES_API = "https://api.github.com/repos/k2-fsa/sherpa-onnx/releases?per_page=8"
  private const val FFMPEG_STATIC_API = "https://api.github.com/repos/eugeneware/ffmpeg-static/releases/latest"
  private const val FFMPEG_GYAN_API = "https://api.github.com/repos/GyanD/codexffmpeg/releases/latest"
  private const val FFMPEG_BTBN_API = "https://api.github.com/repos/BtbN/FFmpeg-Builds/releases/latest"

  private val json = Json { ignoreUnknownKeys = true }
  private val runtimeLock = Any()
  private val ffmpegLock = Any()

  private fun isWindows(): Boolean =
    System.getProperty("os.name", "").lowercase().contains("win")

  actual fun whisperModelDir(model: FlexVoiceModelType): File {
    val root = File(getAppFilePath(MODELS_ROOT))
    if (!root.exists()) root.mkdirs()
    return File(root, "whisper_${model.id}")
  }

  actual fun isWhisperModelAvailable(model: FlexVoiceModelType): Boolean {
    if (model.isGemmaPlus) return FlexLocalAiManager.findGemma4E2bModel() != null
    val dir = whisperModelDir(model)
    return model.whisperFileNames().all { name ->
      val f = File(dir, name)
      f.exists() && f.length() > 0L
    }
  }

  actual fun readLegacyPreferredModelId(): String? = null

  actual suspend fun transcribeWithWhisper(
    fileSource: CryptoFile,
    model: FlexVoiceModelType,
    onStatus: (String) -> Unit,
  ): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
      if (!isWindows()) error("Desktop Voice to Text is currently enabled on Windows.")
      if (!isWhisperModelAvailable(model)) {
        error("Whisper ${model.displayName} is not downloaded yet.")
      }

      onStatus("Preparing Whisper engine...")
      val sherpaExe = ensureSherpaOfflineBinary()

      onStatus("Decoding voice message...")
      val wavFile = decodeTo16kMonoWav(fileSource).getOrThrow()
      try {
        val samples = readWavTo16kMonoSamples(wavFile)
        if (samples.isEmpty()) error("Decoded audio is empty.")

        val dir = whisperModelDir(model)
        val tokens = File(dir, "${model.id}-tokens.txt")
        val encoder = File(dir, "${model.id}-encoder.int8.onnx")
        val decoder = File(dir, "${model.id}-decoder.int8.onnx")

        val chunks = splitAudioIntoChunks(samples, sampleRate = 16000)
        val fullText = StringBuilder()

        chunks.forEachIndexed { idx, chunk ->
          onStatus(
            if (chunks.size > 1) "Transcribing part ${idx + 1}/${chunks.size}..."
            else "Transcribing (${model.badge})..."
          )
          val chunkWav = if (chunks.size == 1) wavFile else {
            File.createTempFile("flex_stt_chunk_", ".wav").also { writePcm16MonoWav(chunk, 16000, it) }
          }
          try {
            val partText = runSherpaOffline(sherpaExe, encoder, decoder, tokens, chunkWav)
            if (partText.isNotBlank()) {
              if (fullText.isNotEmpty()) fullText.append(' ')
              fullText.append(partText)
            }
          } finally {
            if (chunkWav != wavFile) runCatching { chunkWav.delete() }
          }
        }

        fullText.toString().trim().ifEmpty { "[No speech detected]" }
      } finally {
        runCatching { wavFile.delete() }
      }
    }
  }

  actual suspend fun decodeTo16kMonoWav(fileSource: CryptoFile): Result<File> = withContext(Dispatchers.IO) {
    runCatching {
      val (plainAudioFile, isTempPlain) = resolvePlainAudioFile(fileSource)
      try {
        if (!plainAudioFile.exists() || plainAudioFile.length() == 0L) {
          error("Voice file not found on disk: ${plainAudioFile.name}")
        }
        val outWav = File.createTempFile("flex_voice_16k_", ".wav")

        // 1. Если файл уже WAV — ресемплим напрямую в Kotlin
        val samplesIfWav = runCatching { readWavTo16kMonoSamples(plainAudioFile) }.getOrNull()
        if (samplesIfWav != null && samplesIfWav.isNotEmpty()) {
          writePcm16MonoWav(samplesIfWav, 16000, outWav)
          return@runCatching outWav
        }

        // 2. Пробуем системный ffmpeg или уже скачанный в flex_voice_runtime/ffmpeg.exe
        val localFfmpeg = findInstalledFfmpeg()
        if (localFfmpeg != null) {
          val (ok, errText) = runFfmpegToWav(localFfmpeg, plainAudioFile, outWav)
          if (ok) return@runCatching outWav
          if (fileSource.cryptoArgs != null && !hasRecognizableAudioHeader(plainAudioFile)) {
            runCatching { outWav.delete() }
            error("Voice file is still encrypted (${plainAudioFile.name}). FFmpeg: $errText")
          }
        } else {
          val (sysOk, _) = runFfmpegToWav("ffmpeg", plainAudioFile, outWav)
          if (sysOk) return@runCatching outWav
        }

        // 3. Пробуем встроенный libvlc (если есть плагины транскодирования)
        if (tryDecodeWithVlc(plainAudioFile, outWav)) {
          return@runCatching outWav
        }

        // 4. Автоматически однократно скачиваем автономный ffmpeg.exe и декодируем им
        val downloadedFfmpeg = ensureFfmpegBinary()
        val (ok, errText) = runFfmpegToWav(downloadedFfmpeg.absolutePath, plainAudioFile, outWav)
        if (ok) {
          return@runCatching outWav
        }

        runCatching { outWav.delete() }
        error("FFmpeg failed to decode ${plainAudioFile.name}: ${errText.ifBlank { "unknown error" }}")
      } finally {
        if (isTempPlain) runCatching { plainAudioFile.delete() }
      }
    }
  }

   private fun resolvePlainAudioFile(fileSource: CryptoFile): Pair<File, Boolean> {
    val rawFile = File(fileSource.filePath).takeIf { it.exists() }
      ?: File(getAppFilePath(fileSource.filePath))

    val cryptoArgs = fileSource.cryptoArgs ?: return rawFile to false

    // Если файл уже расшифрован (валидный заголовок m4a/ogg/wav/mp3) — используем напрямую
    if (rawFile.exists() && hasRecognizableAudioHeader(rawFile)) {
      return rawFile to false
    }

    // 1. Встроенные методы самого CryptoFile (chat.simplex.common.model.CryptoFile)
    tryCallCryptoFileMemberDecrypt(fileSource)?.let { decryptedFile ->
      return decryptedFile to false
    }

    // 2. Прямой вызов chat.simplex.common.model.CryptoFileKt.decryptCryptoFile(...)
    val ext = rawFile.extension.ifBlank { "m4a" }
    val tmpPlain = File(System.getProperty("java.io.tmpdir"), "flex_voice_plain_${System.nanoTime()}.$ext")
    if (tryCallDecryptCryptoFile(fileSource, rawFile, tmpPlain, cryptoArgs) &&
      tmpPlain.exists() && tmpPlain.length() > 16L
    ) {
      return tmpPlain to true
    }

    runCatching { tmpPlain.delete() }
    val diag = collectDecryptMethodDiagnostics(fileSource)
    error("Failed to decrypt ${rawFile.name}. Available methods: $diag")
  }

  private fun tryCallCryptoFileMemberDecrypt(fileSource: CryptoFile): File? {
    val cls = fileSource.javaClass
    val preferredNames = listOf("decryptedGetOrCreate", "decryptToTmpFile")

    for (targetName in preferredNames) {
      // 1) Прямой вызов без параметров
      cls.methods.firstOrNull {
        it.name == targetName && it.parameterCount == 0 && !java.lang.reflect.Modifier.isStatic(it.modifiers)
      }?.let { m ->
        val res = runCatching { m.invoke(fileSource) }.getOrNull()
        extractExistingFile(res)?.let { return it }
      }

      // 2) Kotlin $default-метод (подставляет все значения параметров по умолчанию)
      cls.methods.firstOrNull {
        it.name == "${targetName}\$default" &&
          java.lang.reflect.Modifier.isStatic(it.modifiers) &&
          it.parameterCount >= 3 &&
          it.parameterTypes[0].isAssignableFrom(cls)
      }?.let { m ->
        val res = runCatching {
          val pTypes = m.parameterTypes
          val defaultParamCount = pTypes.size - 3
          val args = arrayOfNulls<Any>(pTypes.size)
          args[0] = fileSource
          for (i in 1..defaultParamCount) {
            args[i] = defaultJvmValue(pTypes[i])
          }
          args[pTypes.size - 2] = (1 shl defaultParamCount) - 1
          args[pTypes.size - 1] = null
          m.invoke(null, *args)
        }.getOrNull()
        extractExistingFile(res)?.let { return it }
      }

      // 3) Вызов с 1 аргументом (Boolean или File-директория)
      cls.methods.filter {
        it.name == targetName && it.parameterCount == 1 && !java.lang.reflect.Modifier.isStatic(it.modifiers)
      }.forEach { m ->
        val p0 = m.parameterTypes[0]
        val arg: Any? = when {
          p0 == Boolean::class.javaPrimitiveType || p0 == java.lang.Boolean::class.java -> true
          p0 == File::class.java -> File(System.getProperty("java.io.tmpdir"))
          else -> null
        }
        if (arg != null) {
          val res = runCatching { m.invoke(fileSource, arg) }.getOrNull()
          extractExistingFile(res)?.let { return it }
        }
      }
    }
    return null
  }

  private fun tryCallDecryptCryptoFile(
    fileSource: CryptoFile,
    rawFile: File,
    tmpPlain: File,
    cryptoArgs: Any,
  ): Boolean {
    val keyStr = extractStringProp(cryptoArgs, "fileKey", "key")
    val nonceStr = extractStringProp(cryptoArgs, "fileNonce", "nonce", "iv")

    val classNames = listOf(
      "chat.simplex.common.model.CryptoFileKt",
      "chat.simplex.common.model.ChatModelKt",
      "chat.simplex.common.platform.CryptorKt",
      "chat.simplex.common.platform.FilesKt",
      "chat.simplex.common.platform.Files_desktopKt"
    )

    for (clsName in classNames) {
      val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
      val receiver = runCatching {
        cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
      }.getOrNull()

      for (m in cls.methods) {
        if (!m.name.contains("decrypt", ignoreCase = true) || m.name.contains("\$default")) continue
        val p = m.parameterTypes
        val targetReceiver = if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else receiver

        val ok = runCatching {
          when {
            p.size == 3 && p[0] == String::class.java && p[1].isInstance(cryptoArgs) && p[2] == String::class.java -> {
              m.invoke(targetReceiver, rawFile.absolutePath, cryptoArgs, tmpPlain.absolutePath)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 3 && p[0] == String::class.java && p[1] == String::class.java && p[2].isInstance(cryptoArgs) -> {
              m.invoke(targetReceiver, rawFile.absolutePath, tmpPlain.absolutePath, cryptoArgs)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 3 && p[0].isInstance(cryptoArgs) && p[1] == String::class.java && p[2] == String::class.java -> {
              m.invoke(targetReceiver, cryptoArgs, rawFile.absolutePath, tmpPlain.absolutePath)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 3 && p[0] == File::class.java && p[1].isInstance(cryptoArgs) && p[2] == File::class.java -> {
              m.invoke(targetReceiver, rawFile, cryptoArgs, tmpPlain)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 3 && p[0] == File::class.java && p[1] == File::class.java && p[2].isInstance(cryptoArgs) -> {
              m.invoke(targetReceiver, rawFile, tmpPlain, cryptoArgs)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 2 && p[0].isInstance(fileSource) && p[1] == String::class.java -> {
              m.invoke(targetReceiver, fileSource, tmpPlain.absolutePath)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 2 && p[0].isInstance(fileSource) && p[1] == File::class.java -> {
              m.invoke(targetReceiver, fileSource, tmpPlain)
              tmpPlain.exists() && tmpPlain.length() > 16L
            }
            p.size == 4 && p.all { it == String::class.java } && keyStr != null && nonceStr != null -> {
              runCatching { m.invoke(targetReceiver, rawFile.absolutePath, tmpPlain.absolutePath, keyStr, nonceStr) }
              if (tmpPlain.exists() && tmpPlain.length() > 16L && hasRecognizableAudioHeader(tmpPlain)) {
                true
              } else {
                runCatching { tmpPlain.delete() }
                runCatching { m.invoke(targetReceiver, rawFile.absolutePath, keyStr, nonceStr, tmpPlain.absolutePath) }
                tmpPlain.exists() && tmpPlain.length() > 16L && hasRecognizableAudioHeader(tmpPlain)
              }
            }
            else -> false
          }
        }.getOrDefault(false)
        if (ok) return true
      }
    }
    return false
  }

  private fun extractExistingFile(result: Any?): File? = when (result) {
    is File -> result.takeIf { it.exists() && it.length() > 16L }
    is String -> File(result).takeIf { it.exists() && it.length() > 16L }
    else -> null
  }

  private fun defaultJvmValue(type: Class<*>): Any? = when (type) {
    Boolean::class.javaPrimitiveType -> false
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Float::class.javaPrimitiveType -> 0f
    Double::class.javaPrimitiveType -> 0.0
    Byte::class.javaPrimitiveType -> 0.toByte()
    Short::class.javaPrimitiveType -> 0.toShort()
    Char::class.javaPrimitiveType -> 0.toChar()
    else -> null
  }

  private fun collectDecryptMethodDiagnostics(fileSource: CryptoFile): String {
    val parts = mutableListOf<String>()
    fileSource.javaClass.methods
      .filter { it.name.contains("decrypt", ignoreCase = true) }
      .forEach { m ->
        parts.add("CryptoFile.${m.name}(${m.parameterTypes.joinToString { it.simpleName }}):${m.returnType.simpleName}")
      }
    runCatching { Class.forName("chat.simplex.common.model.CryptoFileKt") }.getOrNull()?.methods
      ?.filter { it.name.contains("decrypt", ignoreCase = true) }
      ?.forEach { m ->
        parts.add("CryptoFileKt.${m.name}(${m.parameterTypes.joinToString { it.simpleName }}):${m.returnType.simpleName}")
      }
    return parts.ifEmpty { listOf("none") }.joinToString("; ")
  }

  private fun hasRecognizableAudioHeader(file: File): Boolean {
    if (!file.exists() || file.length() < 12L) return false
    val head = ByteArray(16)
    val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
    if (read < 8) return false
    if (head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
      head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
    ) return true
    if (head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
      head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte()
    ) return true
    if (head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
      head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()
    ) return true
    if (head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
      head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
    ) return true
    if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) return true
    val b0 = head[0].toInt() and 0xFF
    val b1 = head[1].toInt() and 0xFF
    if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return true
    if (b0 == 0x1A && b1 == 0x45 && (head[2].toInt() and 0xFF) == 0xDF && (head[3].toInt() and 0xFF) == 0xA3) return true
    if (head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte() && head[2] == 'A'.code.toByte()) return true
    return false
  }

  private fun extractStringProp(obj: Any, vararg names: String): String? {
    for (name in names) {
      val getter = "get${name.replaceFirstChar { it.uppercase() }}"
      runCatching {
        val m = obj.javaClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }
        val v = m?.invoke(obj)
        if (v is String && v.isNotBlank()) return v
      }
      runCatching {
        val f = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val v = f.get(obj)
        if (v is String && v.isNotBlank()) return v
      }
    }
    return null
  }


  private fun decodeBase64Flexible(raw: String): ByteArray? {
    val clean = raw.trim()
    return runCatching { Base64.getDecoder().decode(clean) }.getOrNull()
      ?: runCatching { Base64.getUrlDecoder().decode(clean) }.getOrNull()
      ?: runCatching {
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        Base64.getUrlDecoder().decode(padded)
      }.getOrNull()
  }

  private fun findInstalledFfmpeg(): String? {
    val cached = File(runtimeDir(), "ffmpeg.exe")
    if (cached.exists() && cached.length() > 1_000_000L && isPeExecutable(cached)) {
      return cached.absolutePath
    }
    return null
  }

  private fun runFfmpegToWav(ffmpegCmd: String, input: File, outWav: File): Pair<Boolean, String> = runCatching {
    val proc = ProcessBuilder(
      ffmpegCmd,
      "-y",
      "-hide_banner",
      "-loglevel", "error",
      "-i", input.absolutePath,
      "-vn",
      "-ar", "16000",
      "-ac", "1",
      "-c:a", "pcm_s16le",
      outWav.absolutePath
    ).redirectErrorStream(true).start()
    val errOut = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
    val finished = proc.waitFor(45, TimeUnit.SECONDS)
    if (!finished) {
      proc.destroyForcibly()
      return@runCatching false to "ffmpeg timed out"
    }
    val ok = proc.exitValue() == 0 && outWav.exists() && outWav.length() > 44L
    ok to errOut.takeLast(240)
  }.getOrElse { e -> false to (e.message ?: "ffmpeg launch failed") }

  private fun ensureFfmpegBinary(): File {
    val dir = runtimeDir()
    val destExe = File(dir, "ffmpeg.exe")
    if (destExe.exists() && destExe.length() > 1_000_000L && isPeExecutable(destExe)) {
      return destExe
    }

    synchronized(ffmpegLock) {
      if (destExe.exists() && destExe.length() > 1_000_000L && isPeExecutable(destExe)) {
        return destExe
      }

      // Источник 1: eugeneware/ffmpeg-static (~35 МБ, одиночный бинарник или .gz)
      if (tryDownloadFfmpegFromStaticRepo(destExe)) {
        return destExe
      }

      // Источник 2: GyanD/codexffmpeg essentials zip -> извлекаем только ffmpeg.exe
      if (tryDownloadFfmpegFromZipRepo(FFMPEG_GYAN_API, destExe) { name ->
          val l = name.lowercase()
          l.endsWith(".zip") && l.contains("essentials")
        }
      ) {
        return destExe
      }

      // Источник 3: BtbN/FFmpeg-Builds win64 zip -> извлекаем только ffmpeg.exe
      if (tryDownloadFfmpegFromZipRepo(FFMPEG_BTBN_API, destExe) { name ->
          val l = name.lowercase()
          l.endsWith(".zip") && l.contains("win64") && !l.contains("shared")
        }
      ) {
        return destExe
      }

      error("Could not auto-download Windows FFmpeg decoder. Check internet connection or install FFmpeg.")
    }
  }

  private fun tryDownloadFfmpegFromStaticRepo(destExe: File): Boolean = runCatching {
    val body = httpGetText(FFMPEG_STATIC_API) ?: return@runCatching false
    val root = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching false
    val assets = root["assets"] as? JsonArray ?: return@runCatching false

    val items = assets.mapNotNull { el ->
      val obj = el as? JsonObject ?: return@mapNotNull null
      val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
      val url = (obj["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
      name to url
    }

    val rawAsset = items.firstOrNull { (n, _) ->
      val l = n.lowercase()
      l == "ffmpeg-win32-x64" || l == "win32-x64" || l == "ffmpeg-win32-x64.exe"
    }
    val gzAsset = items.firstOrNull { (n, _) ->
      val l = n.lowercase()
      l == "ffmpeg-win32-x64.gz" || l == "win32-x64.gz"
    }

    val tmp = File(destExe.parentFile, "ffmpeg_dl.tmp")
    try {
      when {
        rawAsset != null -> {
          downloadBinary(rawAsset.second, tmp)
          if (!isPeExecutable(tmp)) return@runCatching false
          if (destExe.exists()) destExe.delete()
          if (!tmp.renameTo(destExe)) {
            tmp.copyTo(destExe, overwrite = true)
          }
          true
        }
        gzAsset != null -> {
          downloadBinary(gzAsset.second, tmp)
          val outTmp = File(destExe.parentFile, "ffmpeg_ungz.tmp")
          try {
            GZIPInputStream(tmp.inputStream().buffered()).use { gis ->
              FileOutputStream(outTmp).use { fos -> gis.copyTo(fos, bufferSize = 32 * 1024) }
            }
            if (!isPeExecutable(outTmp)) return@runCatching false
            if (destExe.exists()) destExe.delete()
            if (!outTmp.renameTo(destExe)) {
              outTmp.copyTo(destExe, overwrite = true)
            }
            true
          } finally {
            runCatching { outTmp.delete() }
          }
        }
        else -> false
      }
    } finally {
      runCatching { tmp.delete() }
    }
  }.getOrDefault(false)

  private fun tryDownloadFfmpegFromZipRepo(
    apiUrl: String,
    destExe: File,
    matcher: (String) -> Boolean,
  ): Boolean = runCatching {
    val body = httpGetText(apiUrl) ?: return@runCatching false
    val root = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching false
    val assets = root["assets"] as? JsonArray ?: return@runCatching false

    val chosenUrl = assets.firstNotNullOfOrNull { el ->
      val obj = el as? JsonObject ?: return@firstNotNullOfOrNull null
      val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@firstNotNullOfOrNull null
      val url = (obj["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return@firstNotNullOfOrNull null
      if (matcher(name)) url else null
    } ?: return@runCatching false

    val tmpZip = File(destExe.parentFile, "ffmpeg_pkg.zip.tmp")
    try {
      downloadBinary(chosenUrl, tmpZip)
      extractSingleFileFromZip(tmpZip, "ffmpeg.exe", destExe) && isPeExecutable(destExe)
    } finally {
      runCatching { tmpZip.delete() }
    }
  }.getOrDefault(false)

  private fun extractSingleFileFromZip(zipFile: File, targetFileName: String, destFile: File): Boolean {
    ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        if (!entry.isDirectory && File(entry.name).name.equals(targetFileName, ignoreCase = true)) {
          val tmpOut = File(destFile.parentFile, "${destFile.name}.extract")
          try {
            FileOutputStream(tmpOut).use { fos -> zis.copyTo(fos, bufferSize = 32 * 1024) }
            if (destFile.exists()) destFile.delete()
            if (!tmpOut.renameTo(destFile)) {
              tmpOut.copyTo(destFile, overwrite = true)
            }
            return destFile.exists() && destFile.length() > 1_000_000L
          } finally {
            runCatching { tmpOut.delete() }
          }
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
    return false
  }

  private fun isPeExecutable(file: File): Boolean {
    if (!file.exists() || file.length() < 64L) return false
    val sig = ByteArray(2)
    val n = runCatching { file.inputStream().use { it.read(sig) } }.getOrDefault(0)
    return n == 2 && sig[0] == 'M'.code.toByte() && sig[1] == 'Z'.code.toByte()
  }

  private fun tryDecodeWithVlc(input: File, outWav: File): Boolean = runCatching {
    val factory = MediaPlayerFactory("--intf=dummy", "--vout=dummy", "--aout=dummy", "--no-video", "--quiet")
    val mp = factory.mediaPlayers().newMediaPlayer()
    val doneLatch = CountDownLatch(1)
    mp.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
      override fun finished(mediaPlayer: MediaPlayer) {
        doneLatch.countDown()
      }

      override fun error(mediaPlayer: MediaPlayer) {
        doneLatch.countDown()
      }
    })
    try {
      val dstNormalized = outWav.absolutePath.replace("\\", "/")
      val soutOption = ":sout=#transcode{acodec=s16l,channels=1,samplerate=16000}:std{access=file,mux=wav,dst=\"$dstNormalized\"}"
      mp.media().play(input.absolutePath, soutOption, ":no-sout-video", ":sout-keep")
      doneLatch.await(25, TimeUnit.SECONDS)
      Thread.sleep(150)
    } finally {
      runCatching { mp.controls().stop() }
      runCatching { mp.release() }
      runCatching { factory.release() }
    }
    outWav.exists() && outWav.length() > 44L
  }.getOrDefault(false)

  private fun runtimeDir(): File {
    val dir = File(getAppFilePath(RUNTIME_ROOT))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun findSherpaOfflineExe(dir: File): File? {
    if (!dir.exists()) return null
    return dir.walkTopDown().maxDepth(4).firstOrNull { f ->
      f.isFile && f.name.equals("sherpa-onnx-offline.exe", ignoreCase = true)
    }
  }

  private fun ensureSherpaOfflineBinary(): File {
    val dir = runtimeDir()
    findSherpaOfflineExe(dir)?.let { return it }

    synchronized(runtimeLock) {
      findSherpaOfflineExe(dir)?.let { return it }

      // Чистим только старые папки sherpa, не трогая скачанный ffmpeg.exe
      dir.listFiles()?.forEach { f ->
        if (!f.name.equals("ffmpeg.exe", ignoreCase = true)) {
          runCatching { f.deleteRecursively() }
        }
      }

      val releasesBody = httpGetText(SHERPA_RELEASES_API)
        ?: error("Unable to reach GitHub API to download Windows sherpa-onnx runtime.")
      val releases = json.parseToJsonElement(releasesBody) as? JsonArray
        ?: error("Invalid sherpa-onnx releases response.")

      var chosenName: String? = null
      var chosenUrl: String? = null

      for (el in releases) {
        val rel = el as? JsonObject ?: continue
        val assets = rel["assets"] as? JsonArray ?: continue
        val candidates = assets.mapNotNull { a ->
          val obj = a as? JsonObject ?: return@mapNotNull null
          val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
          val url = (obj["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
          val lower = name.lowercase()
          val isArchive = lower.endsWith(".tar.bz2") || lower.endsWith(".zip")
          val isLibOnly = lower.endsWith("-lib.tar.bz2") || lower.endsWith("-lib.zip") || lower.contains("-c-api")
          val isBinding = lower.contains("jni") || lower.contains("java") || lower.contains("csharp") ||
            lower.contains("python") || lower.contains("node") || lower.contains("go-")
          if (isArchive && lower.contains("win-x64") && !isLibOnly && !isBinding) {
            name to url
          } else null
        }

        val cpuCandidates = candidates.filter { (name, _) ->
          val l = name.lowercase()
          !l.contains("cuda") && !l.contains("directml") && !l.contains("dml")
        }.ifEmpty { candidates }

        val best =
          cpuCandidates.firstOrNull { (n, _) ->
            val l = n.lowercase()
            l.contains("shared") && l.contains("mt-release") && l.contains("no-tts")
          }
            ?: cpuCandidates.firstOrNull { (n, _) ->
              val l = n.lowercase()
              l.contains("shared") && l.contains("no-tts")
            }
            ?: cpuCandidates.firstOrNull { (n, _) ->
              val l = n.lowercase()
              l.contains("static") && l.contains("mt-release") && l.contains("no-tts")
            }
            ?: cpuCandidates.firstOrNull { (n, _) ->
              val l = n.lowercase()
              l.contains("static") && l.contains("no-tts")
            }
            ?: cpuCandidates.firstOrNull { (n, _) -> n.lowercase().contains("shared") }
            ?: cpuCandidates.firstOrNull()

        if (best != null) {
          chosenName = best.first
          chosenUrl = best.second
          break
        }
      }

      val url = chosenUrl ?: error("No Windows x64 sherpa-onnx executable archive found in GitHub releases.")
      val archiveName = chosenName ?: "sherpa_win.tar.bz2"
      val archiveFile = File(dir, archiveName)
      downloadBinary(url, archiveFile)

      try {
        if (archiveFile.name.endsWith(".zip", ignoreCase = true)) {
          extractZip(archiveFile, dir)
        } else {
          val proc = ProcessBuilder("tar.exe", "-xf", archiveFile.absolutePath, "-C", dir.absolutePath)
            .redirectErrorStream(true)
            .start()
          val tarOut = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
          val ok = proc.waitFor(120, TimeUnit.SECONDS) && proc.exitValue() == 0
          if (!ok) error("Failed to extract $archiveName using Windows tar.exe: ${tarOut.takeLast(200)}")
        }
      } finally {
        runCatching { archiveFile.delete() }
      }

      return findSherpaOfflineExe(dir)
        ?: error("sherpa-onnx-offline.exe not found inside extracted $archiveName.")
    }
  }

  private fun runSherpaOffline(
    exe: File,
    encoder: File,
    decoder: File,
    tokens: File,
    wavFile: File,
  ): String {
    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    val cmd = listOf(
      exe.absolutePath,
      "--tokens=${tokens.absolutePath}",
      "--whisper-encoder=${encoder.absolutePath}",
      "--whisper-decoder=${decoder.absolutePath}",
      "--whisper-task=transcribe",
      "--num-threads=$threads",
      wavFile.absolutePath
    )
    val pb = ProcessBuilder(cmd).apply {
      directory(exe.parentFile)
      redirectErrorStream(true)
    }
    val env = pb.environment()
    val pathKey = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
    val extraDirs = listOfNotNull(
      exe.parentFile?.absolutePath,
      exe.parentFile?.parentFile?.let { File(it, "lib") }?.takeIf { it.exists() }?.absolutePath
    )
    val existingPath = env[pathKey].orEmpty()
    env[pathKey] = (extraDirs + existingPath).filter { it.isNotBlank() }.joinToString(File.pathSeparator)

    val proc = pb.start()
    val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    val finished = proc.waitFor(120, TimeUnit.SECONDS)
    if (!finished) {
      proc.destroyForcibly()
      error("Whisper transcription timed out.")
    }

    val parsed = parseSherpaOfflineOutput(output, wavFile.absolutePath)
    if (proc.exitValue() != 0 && parsed.isBlank()) {
      error("Whisper engine error (exit ${proc.exitValue()}): ${output.trim().takeLast(260)}")
    }
    return parsed
  }

  private fun parseSherpaOfflineOutput(rawOutput: String, wavPath: String): String {
    val lines = rawOutput.lines().map { it.trim() }.filter { it.isNotEmpty() }

    for (line in lines.asReversed()) {
      if (line.startsWith("{") && line.endsWith("}") && line.contains("\"text\"")) {
        val parsed = runCatching {
          val obj = json.parseToJsonElement(line) as? JsonObject
          (obj?.get("text") as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
        if (parsed != null) {
          return parsed.replace("[BLANK_AUDIO]", "").trim()
        }
      }
    }

    val wavIdx = lines.indexOfLast { it.contains(File(wavPath).name, ignoreCase = true) }
    if (wavIdx >= 0 && wavIdx + 1 < lines.size) {
      val next = lines[wavIdx + 1]
      if (!next.startsWith("---") && !next.startsWith("Elapsed") && !next.startsWith("Real time")) {
        return next.replace("[BLANK_AUDIO]", "").trim()
      }
    }
    return ""
  }

  private fun httpGetText(urlStr: String): String? {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
      connectTimeout = 15_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("User-Agent", "SimpleX-FLEX-Desktop")
    }
    return try {
      if (conn.responseCode in 200..299) {
        conn.inputStream.bufferedReader().use { it.readText() }
      } else null
    } finally {
      conn.disconnect()
    }
  }

  private fun downloadBinary(initialUrl: String, dest: File) {
    var current = URL(initialUrl)
    var redirects = 0
    var conn: HttpURLConnection
    while (true) {
      conn = (current.openConnection() as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 60_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "SimpleX-FLEX-Desktop")
        setRequestProperty("Accept-Encoding", "identity")
      }
      val status = conn.responseCode
      if (status in 300..399) {
        val loc = conn.getHeaderField("Location") ?: error("Redirect without Location")
        current = URL(current, loc)
        conn.disconnect()
        if (++redirects > 10) error("Too many redirects")
      } else if (status in 200..299) {
        break
      } else {
        conn.disconnect()
        error("Download failed (HTTP $status)")
      }
    }
    try {
      conn.inputStream.use { input ->
        FileOutputStream(dest).use { output ->
          input.copyTo(output, bufferSize = 32 * 1024)
        }
      }
    } finally {
      conn.disconnect()
    }
  }

  private fun extractZip(zipFile: File, targetDir: File) {
    val canonicalTarget = targetDir.canonicalPath + File.separator
    ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        val outFile = File(targetDir, entry.name)
        if (outFile.canonicalPath.startsWith(canonicalTarget)) {
          if (entry.isDirectory) {
            outFile.mkdirs()
          } else {
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
          }
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
  }
}
