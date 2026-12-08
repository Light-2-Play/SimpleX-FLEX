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
  var is10BitProfile = false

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
        if (isExplicitHdrCodecProfile(mime, profile)) {
          isHdr = true
        }
        if (isTenBitCodecProfile(mime, profile)) {
          is10BitProfile = true
        }
      }
      break
    }
  } catch (e: Exception) {
    Log.e(TAG, "inspectVideoSpecs extractor error: ${e.message}")
  } finally {
    try { extractor.release() } catch (_: Exception) {}
  }

  // Камеры Android часто пишут HLG 10-bit как HEVCProfileMain10 без colorTransfer в контейнере (только в VUI)
  val explicitlySdr = colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO &&
    colorStandard != MediaFormat.COLOR_STANDARD_BT2020
  if (!isHdr && colorStandard == MediaFormat.COLOR_STANDARD_BT2020 && !explicitlySdr) {
    isHdr = true
  }
  if (!isHdr && is10BitProfile && !explicitlySdr) {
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

private fun isExplicitHdrCodecProfile(mime: String, profile: Int): Boolean {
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

private fun isTenBitCodecProfile(mime: String, profile: Int): Boolean {
  return when {
    mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> {
      profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
    }
    mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true) -> {
      profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
        profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3
    }
    mime.equals("video/av01", ignoreCase = true) -> {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
    }
    else -> false
  }
}

private fun alignEven(value: Int): Int = (value - (value % 2)).coerceAtLeast(2)

private fun computeTargetBitrateBps(
  targetShortSide: Int,
  sourceBitrateBps: Int,
  isDownscaling: Boolean
): Int {
  // Оптимальные битрейты для аппаратного кодирования и стабильной отправки по XFTP
  val base = when {
    targetShortSide <= 720 -> 3_500_000
    targetShortSide <= 1080 -> 6_200_000
    else -> 10_500_000
  }
  return when {
    sourceBitrateBps > 500_000 && isDownscaling ->
      minOf(base, (sourceBitrateBps * 0.85f).roundToInt().coerceAtLeast(1_500_000))
    sourceBitrateBps > 500_000 ->
      minOf(base, sourceBitrateBps)
    else -> base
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
  val isDolbyVision = specs.mimeType.equals("video/dolby-vision", ignoreCase = true)
  val needsToneMapToSdr = specs.isHdr && options.colorMode == TemporaryVideoColorMode.SDR

  // Если даунскейл не нужен и конвертация HDR -> SDR не нужна — отдаём исходник 1-в-1 (0 задержки)
  if (!needsDownscale && !needsToneMapToSdr) {
    onProgress(100)
    return inputFile
  }

  val targetSize: Pair<Int, Int> = if (needsDownscale) {
    val scale = options.resolution.shortSidePx.toFloat() / specs.shortSidePx.toFloat()
    val targetW = alignEven((specs.width * scale).roundToInt())
    val targetH = alignEven((specs.height * scale).roundToInt())
    targetW to targetH
  } else {
    alignEven(specs.width) to alignEven(specs.height)
  }

  val effectiveShortSide = if (needsDownscale) options.resolution.shortSidePx else specs.shortSidePx
  val targetBitrate = computeTargetBitrateBps(effectiveShortSide, specs.bitrateBps, isDownscaling = needsDownscale)
  val keepHdrOutput = specs.isHdr && options.colorMode == TemporaryVideoColorMode.HDR

  Log.d(
    TAG,
    "TempVideo start: src=${specs.width}x${specs.height} mime=${specs.mimeType} hdr=${specs.isHdr} " +
      "transfer=${specs.colorTransfer} std=${specs.colorStandard} -> target=${targetSize.first}x${targetSize.second} " +
      "mode=${options.colorMode} bitrate=${targetBitrate / 1000}kbps"
  )

  // ВЕТКА 1: ЛЮБОЙ ВЫВОД В SDR (HDR -> SDR и/или даунскейл в SDR)
  // Всегда используем аппаратный GPU-пайплайн OpenGL ES 3.0 (HW Decode -> GPU ToneMap+Scale -> HW Encode)
  if (options.colorMode == TemporaryVideoColorMode.SDR) {
    val preferredHdrMode = if (isDolbyVision && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
    } else {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    }
    val secondaryHdrMode = if (preferredHdrMode == Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL) {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
    } else {
      Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    }

    // 1а. Основной быстрый путь: H.264 8-bit SDR (remux аудио без перекодирования)
    val primarySdr = runHardwareTransformWithAudioFallback(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = preferredHdrMode,
      outputMime = MimeTypes.VIDEO_H264,
      targetBitrateBps = targetBitrate,
      onProgress = onProgress
    )
    if (primarySdr != null) return primarySdr

    // 1б. Если QHD (1440p) не взял аппаратный H.264 — пробуем аппаратный HEVC 8-bit SDR
    if (effectiveShortSide >= 1440) {
      val hevcSdr = runHardwareTransformWithAudioFallback(
        inputFile = inputFile,
        targetSize = targetSize,
        hdrMode = preferredHdrMode,
        outputMime = MimeTypes.VIDEO_H265,
        targetBitrateBps = targetBitrate,
        onProgress = onProgress
      )
      if (hevcSdr != null) return hevcSdr
    }

    // 1в. Резервный режим tone-mapping (MediaCodec / OpenGL)
    if (needsToneMapToSdr && (secondaryHdrMode != Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)) {
      val altSdr = runHardwareTransformWithAudioFallback(
        inputFile = inputFile,
        targetSize = targetSize,
        hdrMode = secondaryHdrMode,
        outputMime = MimeTypes.VIDEO_H264,
        targetBitrateBps = targetBitrate,
        onProgress = onProgress
      )
      if (altSdr != null) return altSdr
    }

    Log.e(TAG, "TempVideo SDR pipeline failed, returning original")
    return inputFile
  }

  // ВЕТКА 2: ДАУНСКЕЙЛ С СОХРАНЕНИЕМ HDR (HW HEVC 10-bit Decode -> GPU 16-bit Scale -> HW HEVC 10-bit Encode)
  if (keepHdrOutput) {
    val hdrResult = runHardwareTransformWithAudioFallback(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_KEEP_HDR,
      outputMime = MimeTypes.VIDEO_H265,
      targetBitrateBps = targetBitrate,
      onProgress = onProgress
    )
    if (hdrResult != null) return hdrResult

    // Фолбэк: если аппаратный 10-bit HEVC энкодер не поддерживает это разрешение — делаем GPU даунскейл в SDR
    val sdrFallback = runHardwareTransformWithAudioFallback(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
      outputMime = MimeTypes.VIDEO_H264,
      targetBitrateBps = targetBitrate,
      onProgress = onProgress
    )
    if (sdrFallback != null) return sdrFallback
    return inputFile
  }

  // ВЕТКА 3: ДАУНСКЕЙЛ SDR-ВИДЕО ПРИ ВЫБРАННОМ РЕЖИМЕ HDR
  val sdrDownscale = runHardwareTransformWithAudioFallback(
    inputFile = inputFile,
    targetSize = targetSize,
    hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
    outputMime = MimeTypes.VIDEO_H264,
    targetBitrateBps = targetBitrate,
    onProgress = onProgress
  ) ?: if (effectiveShortSide >= 1440) {
    runHardwareTransformWithAudioFallback(
      inputFile = inputFile,
      targetSize = targetSize,
      hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
      outputMime = MimeTypes.VIDEO_H265,
      targetBitrateBps = targetBitrate,
      onProgress = onProgress
    )
  } else {
    null
  }

  return sdrDownscale ?: inputFile
}

/**
 * Сначала пробует самый быстрый путь без перекодирования аудио (remux AAC напрямую),
 * и только если в файле нестандартный аудиокодек — перекодирует аудио в AAC.
 */
@OptIn(UnstableApi::class)
private suspend fun runHardwareTransformWithAudioFallback(
  inputFile: File,
  targetSize: Pair<Int, Int>,
  hdrMode: Int,
  outputMime: String,
  targetBitrateBps: Int,
  onProgress: (Int) -> Unit
): File? {
  val remuxAudioResult = runMedia3Transform(
    inputFile = inputFile,
    targetSize = targetSize,
    hdrMode = hdrMode,
    outputMime = outputMime,
    audioMime = null,
    targetBitrateBps = targetBitrateBps,
    onProgress = onProgress
  )
  if (remuxAudioResult != null) return remuxAudioResult

  return runMedia3Transform(
    inputFile = inputFile,
    targetSize = targetSize,
    hdrMode = hdrMode,
    outputMime = outputMime,
    audioMime = MimeTypes.AUDIO_AAC,
    targetBitrateBps = targetBitrateBps,
    onProgress = onProgress
  )
}

@OptIn(UnstableApi::class)
private suspend fun runMedia3Transform(
  inputFile: File,
  targetSize: Pair<Int, Int>,
  hdrMode: Int,
  outputMime: String,
  audioMime: String?,
  targetBitrateBps: Int,
  onProgress: (Int) -> Unit
): File? {
  val outDir = File(tmpDir, "temp_video_export").apply { if (!exists()) mkdirs() }
  val outputFile = File(outDir, "exp_${System.currentTimeMillis()}.mp4")

  return withContext(Dispatchers.Main) {
    val progressHolder = ProgressHolder()
    var progressJob: Job? = null

    val succeeded = withTimeoutOrNull(90_000L) {
      suspendCancellableCoroutine<Boolean> { cont ->
        val videoEffects = listOf<Effect>(
          Presentation.createForWidthAndHeight(
            targetSize.first,
            targetSize.second,
            Presentation.LAYOUT_SCALE_TO_FIT
          )
        )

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

        val builder = Transformer.Builder(androidAppContext)
          .setVideoMimeType(outputMime)
          .setEncoderFactory(encoderFactory)
        if (audioMime != null) {
          builder.setAudioMimeType(audioMime)
        }

        val transformer = builder
          .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
              progressJob?.cancel()
              onProgress(100)
              Log.d(
                TAG,
                "TempVideo HW export OK: ${exportResult.width}x${exportResult.height} " +
                  "dec=${exportResult.videoDecoderName} enc=${exportResult.videoEncoderName} " +
                  "color=${exportResult.colorInfo} size=${exportResult.fileSizeBytes / 1024}KB"
              )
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
                "TempVideo Media3 error (hdrMode=$hdrMode, mime=$outputMime, audio=$audioMime, size=$targetSize): " +
                  "${exportException.errorCodeName} - ${exportException.message}"
              )
              if (cont.isActive) cont.resume(false)
            }
          })
          .build()

        cont.invokeOnCancellation {
          progressJob?.cancel()
          try { transformer.cancel() } catch (_: Throwable) {}
          try { outputFile.delete() } catch (_: Throwable) {}
        }

        try {
          transformer.start(composition, outputFile.absolutePath)
          progressJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            while (isActive) {
              val state = transformer.getProgress(progressHolder)
              if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                onProgress(progressHolder.progress.coerceIn(0, 99))
              }
              delay(150L)
            }
          }
        } catch (e: Throwable) {
          progressJob?.cancel()
          Log.e(TAG, "TempVideo Media3 start failed: ${e.message}")
          if (cont.isActive) cont.resume(false)
        }
      }
    } ?: false

    progressJob?.cancel()
    if (succeeded && outputFile.exists() && outputFile.length() > 1024L) {
      outputFile
    } else {
      outputFile.delete()
      null
    }
  }
}
