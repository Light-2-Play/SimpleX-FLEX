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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

actual object FlexVoicePlatformEngine {
  private const val MODELS_ROOT = "flex_voice_models"
  private const val RUNTIME_ROOT = "flex_voice_runtime"
  private const val SHERPA_RELEASES_API = "https://api.github.com/repos/k2-fsa/sherpa-onnx/releases?per_page=8"


  private val json = Json { ignoreUnknownKeys = true }
  private val runtimeLock = Any()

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

        // 2. Пробуем системный ffmpeg (если есть в PATH)
        if (tryDecodeWithFfmpeg(plainAudioFile, outWav)) {
          return@runCatching outWav
        }

        // 3. Декодируем через встроенный в SimpleX FLEX libvlc (vlcj)
        if (tryDecodeWithVlc(plainAudioFile, outWav)) {
          return@runCatching outWav
        }

        runCatching { outWav.delete() }
        error("Could not decode ${plainAudioFile.name} to WAV. Install FFmpeg or verify VLC plugins.")
      } finally {
        if (isTempPlain) runCatching { plainAudioFile.delete() }
      }
    }
  }

  private fun resolvePlainAudioFile(fileSource: CryptoFile): Pair<File, Boolean> {
    val rawFile = File(fileSource.filePath).takeIf { it.exists() }
      ?: File(getAppFilePath(fileSource.filePath))

    val cryptoArgs = fileSource.cryptoArgs ?: return rawFile to false

    // Если включено локальное шифрование файлов — расшифровываем во временный файл
    val tmpPlain = File.createTempFile("flex_voice_plain_", ".${rawFile.extension.ifBlank { "m4a" }}")
    val decrypted = tryDecryptCryptoFileReflective(rawFile.absolutePath, tmpPlain.absolutePath, cryptoArgs)
    return if (decrypted && tmpPlain.exists() && tmpPlain.length() > 0L) {
      tmpPlain to true
    } else {
      runCatching { tmpPlain.delete() }
      rawFile to false
    }
  }

  private fun tryDecryptCryptoFileReflective(srcPath: String, dstPath: String, cryptoArgs: Any): Boolean {
    val classNames = listOf(
      "chat.simplex.common.platform.CryptorKt",
      "chat.simplex.common.platform.FilesKt",
      "chat.simplex.common.platform.Files_desktopKt"
    )
    for (clsName in classNames) {
      val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
      for (m in cls.methods) {
        if (m.name != "decryptCryptoFile") continue
        val p = m.parameterTypes
        if (p.size == 3) {
          val ok = runCatching {
            when {
              p[0] == String::class.java && p[1].isInstance(cryptoArgs) && p[2] == String::class.java -> {
                m.invoke(null, srcPath, cryptoArgs, dstPath)
                true
              }
              p[0] == String::class.java && p[1] == String::class.java && p[2].isInstance(cryptoArgs) -> {
                m.invoke(null, srcPath, dstPath, cryptoArgs)
                true
              }
              else -> false
            }
          }.getOrDefault(false)
          if (ok) return true
        }
      }
    }
    return false
  }

  private fun tryDecodeWithFfmpeg(input: File, outWav: File): Boolean = runCatching {
    val proc = ProcessBuilder(
      "ffmpeg", "-y", "-v", "error",
      "-i", input.absolutePath,
      "-ar", "16000",
      "-ac", "1",
      "-c:a", "pcm_s16le",
      outWav.absolutePath
    ).redirectErrorStream(true).start()
    val ok = proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0
    ok && outWav.exists() && outWav.length() > 44L
  }.getOrDefault(false)

  private fun tryDecodeWithVlc(input: File, outWav: File): Boolean = runCatching {
    val factory = MediaPlayerFactory("--intf=dummy", "--no-video", "--quiet")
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
      val soutOption = ":sout=#transcode{acodec=s16l,channels=1,samplerate=16000}:std{access=file,mux=wav,dst='$dstNormalized'}"
      mp.media().play(input.absolutePath, soutOption, ":no-sout-video", ":sout-keep")
      doneLatch.await(35, TimeUnit.SECONDS)
      // Небольшая пауза, чтобы libvlc сбросил буфер на диск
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

      // Чистим папку от остатков прошлых неудачных распаковок (например, -lib архива)
      dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }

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
          // Windows 10/11 имеет встроенный bsdtar (tar.exe), который нативно распаковывает .tar.bz2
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
    // Добавляем bin/ и lib/ в PATH, чтобы shared-сборка гарантированно находила onnxruntime.dll и sherpa-onnx DLL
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

    // 1. sherpa-onnx-offline обычно печатает JSON-строку вида {"text": "..."}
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

    // 2. Резерв: берём текстовую строку сразу после строки с путём к WAV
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
