package chat.simplex.common.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

actual object FlexLocalAiRuntime {
  private const val RUNTIME_DIR = "flex_local_ai_runtime"
  private const val LLAMA_RELEASES_API = "[https://api.github.com/repos/ggml-org/llama.cpp/releases/latest](https://api.github.com/repos/ggml-org/llama.cpp/releases/latest)"

  private val json = Json { ignoreUnknownKeys = true }
  private val runtimeLock = Any()

  @Volatile private var backendLabel: String = "Desktop (Vulkan / CPU)"

  private fun isWindows(): Boolean =
    System.getProperty("os.name", "").lowercase().contains("win")

  actual val isSupported: Boolean
    get() = isWindows()

  actual val supportsNativeAudio: Boolean
    get() = isWindows()

  actual val activeBackendName: String
    get() = backendLabel

  actual suspend fun generate(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    temperature: Double,
  ): String = withContext(Dispatchers.IO) {
    if (!isWindows()) error("Desktop local AI runtime is currently enabled on Windows.")

    val modelFile = File(modelPath)
    if (!modelFile.exists()) error("Local model file not found: ${modelFile.name}")
    if (!modelFile.name.endsWith(".gguf", ignoreCase = true)) {
      error("Windows local AI requires a .gguf model file. Re-download Gemma 4 E2B (Plus) from the dialog.")
    }

    val cliExe = ensureLlamaCliBinary(backendPref)
    val useGpu = backendPref != LocalAiBackendPref.CPU
    backendLabel = if (useGpu) "llama.cpp (GPU)" else "llama.cpp (CPU)"

    val promptFile = File.createTempFile("flex_llm_prompt_", ".txt")
    try {
      promptFile.writeText(userPrompt, Charsets.UTF_8)
      val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
      val cmd = mutableListOf(
        cliExe.absolutePath,
        "-m", modelFile.absolutePath,
        "-sys", systemPrompt,
        "-f", promptFile.absolutePath,
        "-n", "1024",
        "-c", "4096",
        "-t", threads.toString(),
        "--temp", String.format(java.util.Locale.US, "%.2f", temperature),
        "--no-display-prompt",
        "--single-turn",
        "-ngl", if (useGpu) "99" else "0"
      )
      runCliProcess(cmd, cliExe.parentFile, timeoutSec = 180L)
    } finally {
      runCatching { promptFile.delete() }
    }
  }

  actual suspend fun generateWithAudio(
    modelPath: String,
    backendPref: LocalAiBackendPref,
    systemPrompt: String,
    userPrompt: String,
    wavFilePath: String,
    temperature: Double,
  ): String = withContext(Dispatchers.IO) {
    if (!isWindows()) throw UnsupportedOperationException("Windows only.")

    val modelFile = File(modelPath)
    if (!modelFile.exists() || !modelFile.name.endsWith(".gguf", ignoreCase = true)) {
      throw UnsupportedOperationException("GGUF model not available for native audio.")
    }
    val mmprojFile = FlexLocalAiManager.findAudioProjectorFor(modelPath)
      ?: throw UnsupportedOperationException("No mmproj audio projector found next to ${modelFile.name}.")

    val cliExe = ensureLlamaCliBinary(backendPref)
    val mtmdExe = File(cliExe.parentFile, "llama-mtmd-cli.exe")
    if (!mtmdExe.exists()) {
      throw UnsupportedOperationException("llama-mtmd-cli.exe not available in runtime.")
    }

    val useGpu = backendPref != LocalAiBackendPref.CPU
    backendLabel = if (useGpu) "llama.cpp Audio (GPU)" else "llama.cpp Audio (CPU)"
    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
    val combinedPrompt = "$systemPrompt\n\n$userPrompt"

    val cmd = mutableListOf(
      mtmdExe.absolutePath,
      "-m", modelFile.absolutePath,
      "--mmproj", mmprojFile.absolutePath,
      "--audio", wavFilePath,
      "-p", combinedPrompt,
      "-n", "1024",
      "-c", "4096",
      "-t", threads.toString(),
      "--temp", String.format(java.util.Locale.US, "%.2f", temperature),
      "-ngl", if (useGpu) "99" else "0"
    )
    runCliProcess(cmd, mtmdExe.parentFile, timeoutSec = 180L)
  }

  actual suspend fun unload() {
    // CLI процесс освобождает RAM/VRAM сразу после завершения генерации
  }

  private fun runtimeDir(): File {
    val dir = File(getAppFilePath(RUNTIME_DIR))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun findInstalledLlamaCli(dir: File): File? {
    if (!dir.exists()) return null
    return dir.walkTopDown().maxDepth(3).firstOrNull { f ->
      f.isFile && f.name.equals("llama-cli.exe", ignoreCase = true)
    }
  }

  private fun ensureLlamaCliBinary(backendPref: LocalAiBackendPref): File {
    val dir = runtimeDir()
    findInstalledLlamaCli(dir)?.let { return it }

    synchronized(runtimeLock) {
      findInstalledLlamaCli(dir)?.let { return it }

      val releaseBody = httpGetText(LLAMA_RELEASES_API)
        ?: error("Unable to reach GitHub API to download Windows AI runtime (llama.cpp).")
      val root = json.parseToJsonElement(releaseBody) as? JsonObject
        ?: error("Invalid GitHub release metadata for llama.cpp.")
      val assets = root["assets"] as? JsonArray ?: error("No assets found in llama.cpp release.")

      val zipAssets = assets.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val url = (obj["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        if (name.endsWith(".zip", ignoreCase = true) && name.lowercase().contains("win") && name.lowercase().contains("x64")) {
          name to url
        } else null
      }

      val preferVulkan = backendPref != LocalAiBackendPref.CPU
      val chosen = if (preferVulkan) {
        zipAssets.firstOrNull { it.first.lowercase().contains("vulkan") }
          ?: zipAssets.firstOrNull { it.first.lowercase().contains("cpu") }
          ?: zipAssets.firstOrNull()
      } else {
        zipAssets.firstOrNull { it.first.lowercase().contains("cpu") }
          ?: zipAssets.firstOrNull { it.first.lowercase().contains("vulkan") }
          ?: zipAssets.firstOrNull()
      } ?: error("No Windows x64 llama.cpp archive found in latest release.")

      val tmpZip = File(dir, "llama_runtime.zip.tmp")
      downloadBinary(chosen.second, tmpZip)
      extractZip(tmpZip, dir)
      runCatching { tmpZip.delete() }

      return findInstalledLlamaCli(dir)
        ?: error("llama-cli.exe not found inside downloaded Windows AI runtime.")
    }
  }

  private fun runCliProcess(cmd: List<String>, workDir: File, timeoutSec: Long): String {
    val pb = ProcessBuilder(cmd).apply {
      directory(workDir)
      redirectErrorStream(false)
    }
    val proc = pb.start()
    val stdoutBuf = StringBuilder()
    val stderrBuf = StringBuilder()

    val outThread = Thread {
      proc.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
        var line = br.readLine()
        while (line != null) {
          stdoutBuf.append(line).append('\n')
          line = br.readLine()
        }
      }
    }
    val errThread = Thread {
      proc.errorStream.bufferedReader(Charsets.UTF_8).use { br ->
        var line = br.readLine()
        while (line != null) {
          stderrBuf.append(line).append('\n')
          line = br.readLine()
        }
      }
    }
    outThread.start()
    errThread.start()

    val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
    if (!finished) {
      proc.destroyForcibly()
      error("Local AI generation timed out after ${timeoutSec}s.")
    }
    outThread.join(3000)
    errThread.join(3000)

    val outText = stdoutBuf.toString().trim()
    if (proc.exitValue() != 0 && outText.isBlank()) {
      val errTail = stderrBuf.toString().trim().takeLast(320)
      error("Local AI error (exit ${proc.exitValue()}): $errTail")
    }
    return outText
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
        error("Runtime download failed (HTTP $status)")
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
