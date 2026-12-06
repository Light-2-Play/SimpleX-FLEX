package chat.simplex.common.platform

import chat.simplex.common.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.simplex.common.views.helpers.*

data class PreparedHtmlGame(
  val gameId: String,
  val title: String,
  val sandboxDir: File,
  val entryRelativePath: String,
  val hintsWebGpu: Boolean,
  val hintsWebGl: Boolean,
  val isArchiveBundle: Boolean
) {
  val virtualEntryUrl: String
    get() = "https://${HtmlGameManager.VIRTUAL_HOST}/$gameId/$entryRelativePath"
}

object HtmlGameManager {
  const val VIRTUAL_HOST = "htmlgame.simplex.local"
  private const val MAX_EXTRACTED_BYTES = 128L * 1024L * 1024L // 128 MB
  private const val MAX_EXTRACTED_FILES = 1000

  private val preparedCache = ConcurrentHashMap<String, PreparedHtmlGame>()
  private val zipCheckCache = ConcurrentHashMap<String, Boolean>()

  // Только один активный inline-превью в ленте чата, чтобы не исчерпать GPU-контексты WebGL/WebGPU
  private val _activeInlineGameId = MutableStateFlow<String?>(null)
  val activeInlineGameId: StateFlow<String?> = _activeInlineGameId.asStateFlow()

  fun setActiveInlineGame(gameId: String?) {
    _activeInlineGameId.value = gameId
  }

  fun isHtmlExtension(fileName: String?): Boolean {
    val lower = fileName?.lowercase()?.trim() ?: return false
    return lower.endsWith(".html") || lower.endsWith(".htm")
  }

  fun isZipExtension(fileName: String?): Boolean {
    val lower = fileName?.lowercase()?.trim() ?: return false
    return lower.endsWith(".zip")
  }

  fun isPotentialHtmlGameFile(ciFile: CIFile?): Boolean {
    val name = ciFile?.fileName ?: return false
    return isHtmlExtension(name) || isZipExtension(name)
  }

  fun isFileReadyOnDisk(ciFile: CIFile): Boolean {
    return when (ciFile.fileStatus) {
      is CIFileStatus.RcvComplete,
      is CIFileStatus.SndComplete,
      is CIFileStatus.SndStored,
      is CIFileStatus.SndTransfer -> true
      else -> ciFile.loaded
    }
  }

  private fun resolveSourceFile(ciFile: CIFile): File? {
    val helperPath = try {
      getLoadedFilePath(ciFile)
    } catch (_: Exception) {
      null
    }
    val candidates = buildList {
      if (!helperPath.isNullOrBlank()) add(helperPath)
      val srcPath = ciFile.fileSource?.filePath
      if (!srcPath.isNullOrBlank()) {
        add(srcPath)
        add(getAppFilePath(srcPath))
      }
      if (ciFile.fileName.isNotBlank()) {
        add(ciFile.fileName)
        add(getAppFilePath(ciFile.fileName))
      }
    }
    return candidates.asSequence().map { File(it) }.firstOrNull { it.exists() && it.length() > 0L }
  }

  /**
   * Быстро проверяет, является ли скачанный файл HTML-игрой (.html/.htm или .zip с index.html).
   */
  suspend fun prepareGame(ciFile: CIFile): PreparedHtmlGame? = withContext(Dispatchers.IO) {
    val fileName = ciFile.fileName
    if (!isHtmlExtension(fileName) && !isZipExtension(fileName)) return@withContext null
    if (!isFileReadyOnDisk(ciFile)) return@withContext null

    val srcFile = resolveSourceFile(ciFile) ?: return@withContext null
    val cacheKey = sha256Short("${ciFile.fileId}_${fileName}_${srcFile.length()}_${srcFile.lastModified()}")

    preparedCache[cacheKey]?.let { cached ->
      if (File(cached.sandboxDir, cached.entryRelativePath).exists()) {
        return@withContext cached
      }
    }

    if (isZipExtension(fileName) && zipCheckCache[cacheKey] == false) {
      return@withContext null
    }

    val gamesRoot = File(tmpDir, "html_games").apply { if (!exists()) mkdirs() }
    val sandboxDir = File(gamesRoot, cacheKey)

    val cryptoArgs = getLoadedFileSource(ciFile)?.cryptoArgs ?: ciFile.fileSource?.cryptoArgs
    var tempDecrypted: File? = null

    try {
      val plainSource: File = if (cryptoArgs != null) {
        val dec = File(gamesRoot, "dec_$cacheKey.tmp")
        decryptCryptoFile(srcFile.absolutePath, cryptoArgs, dec.absolutePath)
        if (!dec.exists() || dec.length() == 0L) {
          dec.delete()
          return@withContext null
        }
        tempDecrypted = dec
        dec
      } else {
        srcFile
      }

      if (isHtmlExtension(fileName)) {
        if (!sandboxDir.exists()) sandboxDir.mkdirs()
        val entryFile = File(sandboxDir, "index.html")
        plainSource.copyTo(entryFile, overwrite = true)
        val htmlPreview = readHeadText(entryFile)
        val title = extractHtmlTitle(htmlPreview) ?: fileName.substringBeforeLast(".")
        val (hintsWebGpu, hintsWebGl) = detectGraphicsHints(htmlPreview)

        val prepared = PreparedHtmlGame(
          gameId = cacheKey,
          title = title,
          sandboxDir = sandboxDir,
          entryRelativePath = "index.html",
          hintsWebGpu = hintsWebGpu,
          hintsWebGl = hintsWebGl,
          isArchiveBundle = false
        )
        preparedCache[cacheKey] = prepared
        return@withContext prepared
      }

      // Обработка .zip бандла — только если внутри есть index.html
      val entryRelPath = findIndexHtmlInZip(plainSource)
      if (entryRelPath == null) {
        zipCheckCache[cacheKey] = false
        return@withContext null
      }
      zipCheckCache[cacheKey] = true

      if (!File(sandboxDir, entryRelPath).exists()) {
        if (sandboxDir.exists()) sandboxDir.deleteRecursively()
        sandboxDir.mkdirs()
        val extractedOk = extractZipSafely(plainSource, sandboxDir)
        if (!extractedOk) {
          sandboxDir.deleteRecursively()
          return@withContext null
        }
      }

      val entryFile = File(sandboxDir, entryRelPath)
      if (!entryFile.exists()) return@withContext null

      val htmlPreview = readHeadText(entryFile)
      val title = extractHtmlTitle(htmlPreview) ?: fileName.substringBeforeLast(".")
      val (hintsWebGpu, hintsWebGl) = detectGraphicsHints(htmlPreview)

      val prepared = PreparedHtmlGame(
        gameId = cacheKey,
        title = title,
        sandboxDir = sandboxDir,
        entryRelativePath = entryRelPath,
        hintsWebGpu = hintsWebGpu,
        hintsWebGl = hintsWebGl,
        isArchiveBundle = true
      )
      preparedCache[cacheKey] = prepared
      prepared
    } catch (e: Exception) {
      Log.e(TAG, "HtmlGameManager.prepareGame error: ${e.message}")
      null
    } finally {
      try { tempDecrypted?.delete() } catch (_: Exception) {}
    }
  }

  private fun findIndexHtmlInZip(zipFile: File): String? {
    return try {
      ZipFile(zipFile).use { zf ->
        val entries = zf.entries().toList()
          .filter { !it.isDirectory }
          .map { it.name.replace("\\", "/").removePrefix("/") }
          .filter { !it.startsWith("__MACOSX/") && !it.contains("../") }

        // Сначала ищем index.html в корне, затем на 1 уровне вложенности (общая папка)
        entries.firstOrNull { it.equals("index.html", ignoreCase = true) || it.equals("index.htm", ignoreCase = true) }
          ?: entries
            .filter { path ->
              val name = path.substringAfterLast("/")
              (name.equals("index.html", ignoreCase = true) || name.equals("index.htm", ignoreCase = true)) &&
                path.count { it == '/' } <= 1
            }
            .minByOrNull { it.length }
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun extractZipSafely(zipFile: File, destDir: File): Boolean {
    return try {
      val canonicalRoot = destDir.canonicalPath + File.separator
      var totalBytes = 0L
      var fileCount = 0

      ZipFile(zipFile).use { zf ->
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          val cleanName = entry.name.replace("\\", "/").removePrefix("/")
          if (cleanName.isBlank() || cleanName.startsWith("__MACOSX/")) continue

          val outFile = File(destDir, cleanName)
          val canonicalTarget = outFile.canonicalPath
          if (!canonicalTarget.startsWith(canonicalRoot)) {
            Log.e(TAG, "Zip Slip blocked: $cleanName")
            return false
          }

          if (entry.isDirectory) {
            outFile.mkdirs()
            continue
          }

          fileCount++
          if (fileCount > MAX_EXTRACTED_FILES) return false

          outFile.parentFile?.mkdirs()
          zf.getInputStream(entry).use { input ->
            outFile.outputStream().use { output ->
              val buffer = ByteArray(16 * 1024)
              while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                totalBytes += read
                if (totalBytes > MAX_EXTRACTED_BYTES) return false
                output.write(buffer, 0, read)
              }
            }
          }
        }
      }
      true
    } catch (e: Exception) {
      Log.e(TAG, "extractZipSafely error: ${e.message}")
      false
    }
  }

  private fun readHeadText(file: File): String {
    return try {
      val limit = minOf(file.length().toInt(), 256 * 1024)
      if (limit <= 0) return ""
      val buf = ByteArray(limit)
      file.inputStream().use { it.read(buf) }
      String(buf, Charsets.UTF_8)
    } catch (_: Exception) {
      ""
    }
  }

  private fun extractHtmlTitle(html: String): String? {
    val match = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
      .find(html) ?: return null
    val raw = match.groupValues.getOrNull(1)?.replace(Regex("\\s+"), " ")?.trim()
    return raw?.takeIf { it.isNotEmpty() }?.take(60)
  }

  private fun detectGraphicsHints(html: String): Pair<Boolean, Boolean> {
    val lower = html.lowercase()
    val webGpu = lower.contains("navigator.gpu") || lower.contains("requestadapter") || lower.contains("webgpu") || lower.contains("wgsl")
    val webGl = lower.contains("webgl2") || lower.contains("webgl") || lower.contains("three.") || lower.contains("babylon") || lower.contains("pixi")
    return webGpu to webGl
  }

  private fun sha256Short(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
    return digest.take(10).joinToString("") { "%02x".format(it) }
  }
}

@Composable
expect fun HtmlGameWebView(
  game: PreparedHtmlGame,
  reloadToken: Int,
  interactiveTouch: Boolean,
  modifier: Modifier = Modifier,
  onRuntimeCapabilities: (hasWebGl: Boolean, hasWebGpu: Boolean) -> Unit = { _, _ -> }
)
