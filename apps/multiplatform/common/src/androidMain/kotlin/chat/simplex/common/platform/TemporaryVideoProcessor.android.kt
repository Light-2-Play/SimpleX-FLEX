package chat.simplex.common.platform

import android.media.MediaCodecInfo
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
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt

actual suspend fun inspectVideoSpecs(file: File): VideoSourceSpecs? = withContext(Dispatchers.IO) {
  if (!file.exists() || file.length() == 0L) return@withContext null

  var rawWidth = 0
  var rawHeight = 0
  var rotation = 0
  var colorTransfer = 0
  var colorStandard = 0
  var bitrateBps = 0
  var mimeType = ""
  var isHdr = false

  val retriever = MediaMetadataRetriever()
  try {
    retriever.setDataSource(file.absolutePath)
    rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
    rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      colorTransfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: 0
      colorStandard = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD)?.toIntOrNull() ?: 0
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

      mimeType = mime
      if (rawWidth <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
        rawWidth = format.getInteger(MediaFormat.KEY_WIDTH)
      }
      if (rawHeight <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
        rawHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
      }
      if (rotation == 0 && format.containsKey(MediaFormat.KEY_ROTATION)) {
        rotation = format.getInteger(MediaFormat.KEY_ROTATION)
      }
      if (bitrateBps <= 0 && format.containsKey(MediaFormat.KEY_BIT_RATE)) {
        bitrateBps = format.getInteger(MediaFormat.KEY_BIT_RATE)
      }
      if (mime.equals("video/dolby-vision", ignoreCase = true)) {
        isHdr = true
      }
      if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
        val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        if (transfer != 0) colorTransfer = transfer
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
          isHdr = true
        }
      }
      if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
        val std = format.getInteger(MediaFormat.KEY_COLOR_STANDARD)
        if (std != 0) colorStandard = std
      }
      if (format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
        isHdr = true
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && format.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)) {
        isHdr = true
      }
      if (format.containsKey(MediaFormat.KEY_PROFILE)) {
        val profile = format.getInteger(MediaFormat.KEY_PROFILE)
        if (isHdrCodecProfile(mime, profile)) {
          isHdr = true
        }
      }
      break
    }
  } catch (e: Exception) {
    Log.e(TAG, "inspectVideoSpecs extractor error: ${e.message}")
  } finally {
    try { extractor.release() } catch (_: Exception) {}
  }

  // Фолбэк для файлов, где контейнер прописал BT.2020 без явного transfer (часто у HLG-записей)
  if (!isHdr && colorStandard == MediaFormat.COLOR_STANDARD_BT2020 && colorTransfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
    isHdr = true
  }

  if (rawWidth <= 0 || rawHeight <= 0) return@withContext null

  val normalizedRot = ((rotation % 360) + 360) % 360
  val displayWidth = if (normalizedRot == 90 || normalizedRot == 270) rawHeight else rawWidth
  val displayHeight = if (normalizedRot == 90 || normalizedRot == 270) rawWidth else rawHeight

  VideoSourceSpecs(
    width = displayWidth,
    height = displayHeight,
    isHdr = isHdr,
    colorTransfer = colorTransfer,
    colorStandard = colorStandard,
    bitrateBps = bitrateBps,
    mimeType = mimeType
  )
}

private fun isHdrCodecProfile(mime: String, profile: Int): Boolean {
  return when {
    mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> {
      profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
          profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
    }
    mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true) -> {
      profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
        profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
          (profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus ||
            profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR10Plus))
    }
    mime.equals("video/av01", ignoreCase = true) -> {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        (profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
          profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus)
    }
    else -> false
  }
}

private fun alignEven(value: Int): Int = (value - (value % 2)).coerceAtLeast(2)

private fun computeTargetBitrateBps(
  targetShortSide: Int,
  isHdrOutput: Boolean,
  sourceBitrateBps: Int,
  isDownscaling: Boolean
): Int {
  val base = when {
    targetShortSide <= 720 -> 4_500_000
    targetShortSide <= 1080 -> 8_500_000
    else -> 14_500_000
  }
  val adjusted = if (isHdrOutput) (base * 1.2f).roundToInt() else base
  return if (sourceBitrateBps > 500_000 && !isDownscaling) {
    minOf(adjusted, sourceBitrateBps)
  } else if (sourceBitrateBps > 500_000 && isDownscaling) {
    minOf(adjusted, (sourceBitrateBps * 0.9f).roundToInt().coerceAtLeast(1_500_000))
  } else {
    adjusted
  }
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

  // Точный расчёт целевых чётных размеров в display-ориентации (без апскейла и искажения сторон)
  val targetSize: Pair<Int, Int>? = if (needsDownscale) {
    val scale = options.resolution.shortSidePx.toFloat() / specs.shortSidePx.toFloat()
    val targetW = alignEven((specs.width * scale).roundToInt())
    val targetH = alignEven((specs.height * scale).roundToInt())
    targetW to targetH
  } else {
    null
  }

  val effectiveShortSide = if (needsDownscale) options.resolution.shortSidePx else specs.shortSidePx
  val keepHdrOutput = specs.isHdr && options.colorMode == TemporaryVideoColorMode.HDR

  Log.d(
    TAG,
    "TempVideo start: src=${specs.width}x${specs.height} hdr=${specs.isHdr} transfer=${specs.colorTransfer} std=${specs.colorStandard} " +
      "-> target=${targetSize?.let { "${it.first}x${it.second}" } ?: "keep"} mode=${options.colorMode}"
  )

  // ВЕТКА 1: КОНВЕРТАЦИЯ HDR -> SDR (каскад MediaCodec -> OpenGL с проверкой выходного файла)
  if (needsToneMapToSdr) {
    val sdrBitrate = computeTargetBitrateBps(effectiveShortSide, isHdrOutput = false, specs.bitrateBps, needsDownscale)

    // 1а. На Android 12+ сначала пробуем аппаратный MediaCodec tone-mapping (лучше работает с PQ и Dolby Vision)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val mcResult = runMedia3Transform(
        inputFile = inputFile,
        targetSize = targetSize,
        hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC,
        outputMime = MimeTypes.VIDEO_H264,
        targetBitrateBps = sdrBitrate,
        onProgress = onProgress
      )
      if (mcResult != null) {
        val outSpecs = inspectVideoSpecs(mcResult)
        if (outSpecs != null && !outSpecs.isHdr) {
          Log.d(TAG, "TempVideo SDR (MediaCodec) ok: ${outSpecs.width}x${outSpecs.height} hdr=${outSpecs.isHdr} size=${mcResult.length() / 1024}KB")
          return mcResult
        }
        // Если кодек проигнорировал запрос SDR и оставил HDR — удаляем и пробуем OpenGL
        Log.e(TAG, "TempVideo MediaCodec tone-map output still HDR, falling back to OpenGL")
        mcResult.delete()
      }
    }

    // 1б. Кросс-вендорный OpenGL tone-mapping в SDR (API 29+)
    val glResult = runMedia3Transform(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
      outputMime = MimeTypes.VIDEO_H264,
      targetBitrateBps = sdrBitrate,
      onProgress = onProgress
    )
    if (glResult != null) {
      val outSpecs = inspectVideoSpecs(glResult)
      Log.d(TAG, "TempVideo SDR (OpenGL) ok: ${outSpecs?.width}x${outSpecs?.height} hdr=${outSpecs?.isHdr} size=${glResult.length() / 1024}KB")
      return glResult
    }

    Log.e(TAG, "TempVideo HDR->SDR conversion failed on both MediaCodec and OpenGL, returning original")
    return inputFile
  }

  // ВЕТКА 2: ДАУНСКЕЙЛ С СОХРАНЕНИЕМ HDR (HEVC 10-bit)
  if (keepHdrOutput) {
    val hdrBitrate = computeTargetBitrateBps(effectiveShortSide, isHdrOutput = true, specs.bitrateBps, needsDownscale = true)
    val hdrResult = runMedia3Transform(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_KEEP_HDR,
      outputMime = MimeTypes.VIDEO_H265,
      targetBitrateBps = hdrBitrate,
      onProgress = onProgress
    )
    if (hdrResult != null) {
      val outSpecs = inspectVideoSpecs(hdrResult)
      Log.d(TAG, "TempVideo HDR downscale ok: ${outSpecs?.width}x${outSpecs?.height} hdr=${outSpecs?.isHdr} size=${hdrResult.length() / 1024}KB")
      return hdrResult
    }

    // Фолбэк: если устройство не поддерживает аппаратный HDR-энкодинг на этом разрешении — делаем даунскейл в SDR
    val sdrBitrate = computeTargetBitrateBps(effectiveShortSide, isHdrOutput = false, specs.bitrateBps, needsDownscale = true)
    val fallbackMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
    } else {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    }
    val fallback = runMedia3Transform(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = fallbackMode,
      outputMime = MimeTypes.VIDEO_H264,
      targetBitrateBps = sdrBitrate,
      onProgress = onProgress
    ) ?: runMedia3Transform(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
      outputMime = MimeTypes.VIDEO_H264,
      targetBitrateBps = sdrBitrate,
      onProgress = onProgress
    )
    if (fallback != null) return fallback
    return inputFile
  }

  // ВЕТКА 3: ОБЫЧНЫЙ SDR-ДАУНСКЕЙЛ
  val sdrBitrate = computeTargetBitrateBps(effectiveShortSide, isHdrOutput = false, specs.bitrateBps, needsDownscale = true)
  val sdrDownscale = runMedia3Transform(
    inputFile = inputFile,
    targetSize = targetSize,
    hdrMode = Composition.HDR_MODE_KEEP_HDR,
    outputMime = MimeTypes.VIDEO_H264,
    targetBitrateBps = sdrBitrate,
    onProgress = onProgress
  )
  return sdrDownscale ?: inputFile
}

@OptIn(UnstableApi::class)
private suspend fun runMedia3Transform(
  inputFile: File,
  targetSize: Pair<Int, Int>?,
  hdrMode: Int,
  outputMime: String,
  targetBitrateBps: Int,
  onProgress: (Int) -> Unit
): File? {
  val outDir = File(tmpDir, "temp_video_export").apply { if (!exists()) mkdirs() }
  val outputFile = File(outDir, "exp_${System.currentTimeMillis()}.mp4")

  return withContext(Dispatchers.Main) {
    val progressHolder = ProgressHolder()
    var progressJob: Job? = null

    val succeeded = suspendCancellableCoroutine<Boolean> { cont ->
      val videoEffects = mutableListOf<Effect>()
      if (targetSize != null) {
        videoEffects.add(
          Presentation.createForWidthAndHeight(
            targetSize.first,
            targetSize.second,
            Presentation.LAYOUT_SCALE_TO_FIT
          )
        )
      }

      val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(inputFile)))
        .setEffects(Effects(emptyList(), videoEffects))
        .build()

      val composition = Composition.Builder(EditedMediaItemSequence(listOf(editedMediaItem)))
        .setHdrMode(hdrMode)
        .build()

      val encoderFactory = DefaultEncoderFactory.Builder(androidAppContext)
        .setRequestedVideoEncoderSettings(
          VideoEncoderSettings.Builder()
            .setBitrate(targetBitrateBps)
            .build()
        )
        .setEnableFallback(true)
        .build()

      val transformer = Transformer.Builder(androidAppContext)
        .setVideoMimeType(outputMime)
        .setEncoderFactory(encoderFactory)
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
            Log.e(
              TAG,
              "Media3 Transformer error (hdrMode=$hdrMode, mime=$outputMime, size=$targetSize): ${exportException.errorCodeName} - ${exportException.message}"
            )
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
