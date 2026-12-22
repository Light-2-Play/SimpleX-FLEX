package chat.simplex.app.ai

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

sealed class DownloadState {
    object Idle : DownloadState()
    data class Progress(
        val percent: Int,
        val currentFile: String,
        val downloadedMb: Float = 0f,
        val totalMb: Float = 0f
    ) : DownloadState()
    object Completed : DownloadState()
    data class Error(val message: String) : DownloadState()
}

class WhisperDownloader(private val context: Context) {
    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState = _downloadState.asStateFlow()

    // Независимый фоновый скоуп: загрузка не прервётся при закрытии диалога
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isDownloading = AtomicBoolean(false)
    private var activeJob: Job? = null

    fun startDownload(modelType: WhisperModelType) {
        if (!isDownloading.compareAndSet(false, true)) return

        activeJob = downloadScope.launch {
            try {
                downloadModelInternal(modelType)
            } finally {
                isDownloading.set(false)
            }
        }
    }

    suspend fun downloadModel(modelType: WhisperModelType) {
        if (!isDownloading.compareAndSet(false, true)) return

        try {
            withContext(Dispatchers.IO) {
                downloadModelInternal(modelType)
            }
        } finally {
            isDownloading.set(false)
        }
    }

    fun cancelDownload() {
        activeJob?.cancel()
        activeJob = null
        isDownloading.set(false)
        _downloadState.value = DownloadState.Idle
    }

    fun deleteModel(modelType: WhisperModelType) {
        if (isDownloading.get()) {
            cancelDownload()
        }
        val dir = modelType.getDir(context)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        _downloadState.value = DownloadState.Idle
    }

    private suspend fun downloadModelInternal(modelType: WhisperModelType) {
        val targetDir = modelType.getDir(context)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            _downloadState.value = DownloadState.Error("Cannot create model directory")
            return
        }

        try {
            val fileNames = modelType.getRequiredFileNames()
            _downloadState.value = DownloadState.Progress(0, fileNames.firstOrNull() ?: "")

            fileNames.forEachIndexed { index, fileName ->
                val destination = File(targetDir, fileName)
                val fileUrl = modelType.getDownloadUrl(fileName)

                downloadFileWithRetries(
                    initialUrl = fileUrl,
                    destination = destination,
                    maxAttempts = 4
                ) { bytesDownloaded, totalBytes ->
                    val fileFraction = if (totalBytes > 0) {
                        (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val overallPercent = (((index + fileFraction) / fileNames.size) * 100f).toInt()
                    _downloadState.value = DownloadState.Progress(
                        percent = overallPercent.coerceIn(0, 100),
                        currentFile = fileName,
                        downloadedMb = bytesDownloaded / (1024f * 1024f),
                        totalMb = if (totalBytes > 0) totalBytes / (1024f * 1024f) else 0f
                    )
                }
            }

            if (modelType.isAvailable(context)) {
                _downloadState.value = DownloadState.Completed
            } else {
                val missing = fileNames.filter {
                    val f = File(targetDir, it)
                    !f.exists() || f.length() == 0L
                }
                _downloadState.value = DownloadState.Error(
                    "Missing or empty files: ${missing.joinToString()}"
                )
            }
        } catch (e: CancellationException) {
            _downloadState.value = DownloadState.Idle
            throw e
        } catch (e: Exception) {
            _downloadState.value = DownloadState.Error(e.message ?: "Unknown download error")
        }
    }

    private suspend fun downloadFileWithRetries(
        initialUrl: String,
        destination: File,
        maxAttempts: Int,
        onProgress: (Long, Long) -> Unit
    ) {
        var lastError: Exception? = null

        for (attempt in 1..maxAttempts) {
            try {
                downloadSingleFile(initialUrl, destination, onProgress)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxAttempts) {
                    delay(1500L * attempt)
                }
            }
        }

        throw lastError ?: IOException("Failed to download ${destination.name}")
    }

    private fun downloadSingleFile(
        initialUrl: String,
        destination: File,
        onProgress: (Long, Long) -> Unit
    ) {
        val tempFile = File(destination.parentFile, "${destination.name}.tmp")
        var existingTmpBytes = if (tempFile.exists()) tempFile.length() else 0L

        var currentUrl = URL(initialUrl)
        var connection: HttpURLConnection
        var redirects = 0

        while (true) {
            connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "SimpleX-FLEX-Android/1.0")
                if (existingTmpBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingTmpBytes-")
                }
            }

            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                    ?: throw IOException("Redirect without Location header")
                currentUrl = URL(currentUrl, location)
                connection.disconnect()
                redirects++
                if (redirects > 10) throw IOException("Too many redirects")
            } else if (status == 416) {
                // Временный файл больше размера на сервере — сбрасываем и качаем с начала
                connection.disconnect()
                if (tempFile.exists()) tempFile.delete()
                existingTmpBytes = 0L
                redirects = 0
                currentUrl = URL(initialUrl)
            } else if (status == 200 || status == 206) {
                break
            } else {
                connection.disconnect()
                throw IOException("HTTP $status while downloading ${destination.name}")
            }
        }

        try {
            val isPartial = connection.responseCode == 206
            if (!isPartial && existingTmpBytes > 0L) {
                // Сервер не поддержал Range и отдал файл с нуля
                if (tempFile.exists()) tempFile.delete()
                existingTmpBytes = 0L
            }

            val contentLength = connection.contentLengthLong
            val expectedTotalBytes = if (contentLength > 0L) {
                existingTmpBytes + contentLength
            } else {
                -1L
            }

            // Если целевой файл уже существует и его размер совпадает с сервером — пропускаем
            if (!isPartial && destination.exists() && expectedTotalBytes > 0L && destination.length() == expectedTotalBytes) {
                if (tempFile.exists()) tempFile.delete()
                onProgress(expectedTotalBytes, expectedTotalBytes)
                return
            }

            if (destination.exists()) {
                destination.delete()
            }

            connection.inputStream.use { input ->
                FileOutputStream(tempFile, isPartial).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var bytesRead: Int
                    var totalRead = existingTmpBytes

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        onProgress(totalRead, expectedTotalBytes)
                    }
                    output.flush()
                }
            }

            val actualSize = tempFile.length()
            if (actualSize == 0L) {
                tempFile.delete()
                throw IOException("Downloaded empty file: ${destination.name}")
            }
            if (expectedTotalBytes > 0L && actualSize != expectedTotalBytes) {
                // Не удаляем tempFile — следующая попытка докачает остаток через Range
                throw IOException("Incomplete download (${actualSize / 1024} / ${expectedTotalBytes / 1024} KB)")
            }

            if (!tempFile.renameTo(destination)) {
                tempFile.copyTo(destination, overwrite = true)
                tempFile.delete()
            }

            if (!destination.exists() || destination.length() == 0L) {
                throw IOException("Failed to save ${destination.name}")
            }
        } finally {
            connection.disconnect()
        }
    }
}
