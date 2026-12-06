package chat.simplex.common.platform

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume

actual suspend fun inspectVideoSpecs(file: File): VideoSourceSpecs? = withContext(Dispatchers.IO) {
  if (!file.exists() || file.length() == 0L) return@withContext null

  var width = 0
  var height = 0
  var colorTransfer = 0
  var isHdr = false

  val retriever = MediaMetadataRetriever()
  try {
    retriever.setDataSource(file.absolutePath)
    width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      colorTransfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: 0
      if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
        isHdr = true
      }
    }
  } catch (e: Exception) {
    Log.e(TAG, "inspectVideoSpecs retriever error: ${e.message}")
  } finally {
    try { retriever.release() } catch (_: Exception) {}
  }

  val extractor = MediaExtractor()
  try {
    extractor.setDataSource(file.absolutePath)
    for (i in 0 until extractor.trackCount) {
      val format = extractor.getTrackFormat(i)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
      if (!mime.startsWith("video/")) continue

      if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
        width = format.getInteger(MediaFormat.KEY_WIDTH)
      }
      if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
        height = format.getInteger(MediaFormat.KEY_HEIGHT)
      }
      if (mime.equals("video/dolby-vision", ignoreCase = true)) {
        isHdr = true
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
        val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        colorTransfer = transfer
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
          isHdr = true
        }
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
        isHdr = true
      }
      break
    }
  } catch (e: Exception) {
    Log.e(TAG, "inspectVideoSpecs extractor error: ${e.message}")
  } finally {
    try { extractor.release() } catch (_: Exception) {}
  }

  if (width <= 0 || height <= 0) return@withContext null
  VideoSourceSpecs(width = width, height = height, isHdr = isHdr, colorTransfer = colorTransfer)
}

@OptIn(UnstableApi::class)
actual suspend fun prepareTemporaryVideoForUpload(
  inputFile: File,
  options: TemporaryVideoExportOptions,
  onProgress: (Int) -> Unit
): File {
  val specs = inspectVideoSpecs(inputFile) ?: return inputFile

  val needsDownscale = specs.shortSidePx > options.resolution.shortSidePx
  val needsToneMapToSdr = specs.isHdr && options.colorMode == TemporaryVideoColorMode.SDR

  // Если даунскейл не нужен и цвет менять не нужно — отдаём исходник 1-в-1 (все HDR-метаданные сохраняются)
  if (!needsDownscale && !needsToneMapToSdr) {
    onProgress(100)
    return inputFile
  }

  val keepHdrOutput = specs.isHdr && options.colorMode == TemporaryVideoColorMode.HDR
  val primaryResult = runMedia3Transform(
    inputFile = inputFile,
    targetShortSide = if (needsDownscale) options.resolution.shortSidePx else null,
    hdrMode = if (keepHdrOutput) {
      Composition.HDR_MODE_KEEP_HDR
    } else if (needsToneMapToSdr) {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    } else {
      Composition.HDR_MODE_KEEP_HDR
    },
    outputMime = if (keepHdrOutput) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264,
    onProgress = onProgress
  )

  if (primaryResult != null) return primaryResult

  // Фолбэк: если устройство не поддерживает аппаратное кодирование 10-bit HDR при даунскейле,
  // делаем даунскейл через OpenGL tone-map в SDR, чтобы отправка не сорвалась.
  if (keepHdrOutput && needsDownscale) {
    val fallback = runMedia3Transform(
      inputFile = inputFile,
      targetShortSide = options.resolution.shortSidePx,
      hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
      outputMime = MimeTypes.VIDEO_H264,
      onProgress = onProgress
    )
    if (fallback != null) return fallback
  }

  return inputFile
}

@OptIn(UnstableApi::class)
private suspend fun runMedia3Transform(
  inputFile: File,
  targetShortSide: Int?,
  hdrMode: Int,
  outputMime: String,
  onProgress: (Int) -> Unit
): File? {
  val outDir = File(tmpDir, "temp_video_export").apply { if (!exists()) mkdirs() }
  val outputFile = File(outDir, "exp_${System.currentTimeMillis()}.mp4")

  return withContext(Dispatchers.Main) {
    val progressHolder = ProgressHolder()
    var progressJob: Job? = null

    val succeeded = suspendCancellableCoroutine<Boolean> { cont ->
      val videoEffects = mutableListOf<Effect>()
      if (targetShortSide != null) {
        videoEffects.add(Presentation.createForShortSide(targetShortSide))
      }

      val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(inputFile)))
        .setEffects(Effects(emptyList(), videoEffects))
        .build()

      val composition = Composition.Builder(EditedMediaItemSequence(listOf(editedMediaItem)))
        .setHdrMode(hdrMode)
        .build()

      val transformer = Transformer.Builder(androidAppContext)
        .setVideoMimeType(outputMime)
        .addListener(object : Transformer.Listener {
          override fun onCompleted(composition: Composition, exportResult: ExportResult) {
            progressJob?.cancel()
            onProgress(100)
            if (cont.isActive) cont.resume(true)
          }

          override fun onError(
            composition: Composition,
            exportResult: ExportResult,
            exportException: ExportException
          ) {
            progressJob?.cancel()
            Log.e(TAG, "Media3 Transformer error (hdrMode=$hdrMode): ${exportException.message}")
            if (cont.isActive) cont.resume(false)
          }
        })
        .build()

      cont.invokeOnCancellation {
        progressJob?.cancel()
        try { transformer.cancel() } catch (_: Exception) {}
        try { outputFile.delete() } catch (_: Exception) {}
      }

      try {
        transformer.start(composition, outputFile.absolutePath)
        progressJob = CoroutineScope(Dispatchers.Main.immediate).launch {
          while (isActive) {
            val state = transformer.getProgress(progressHolder)
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
              onProgress(progressHolder.progress.coerceIn(0, 99))
            }
            delay(180L)
          }
        }
      } catch (e: Exception) {
        progressJob?.cancel()
        Log.e(TAG, "Media3 Transformer start failed: ${e.message}")
        if (cont.isActive) cont.resume(false)
      }
    }

    if (succeeded && outputFile.exists() && outputFile.length() > 1024L) {
      outputFile
    } else {
      outputFile.delete()
      null
    }
  }
}
