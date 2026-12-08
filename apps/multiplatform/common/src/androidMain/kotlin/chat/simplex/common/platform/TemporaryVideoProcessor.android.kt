package chat.simplex.common.platform

import android.graphics.Matrix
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
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.ScaleAndRotateTransformation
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
import kotlin.math.abs
import kotlin.math.roundToInt

private const val RATIO_16_9 = 16f / 9f
private const val RATIO_9_16 = 9f / 16f
private const val ASPECT_TOLERANCE = 0.025f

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
    mimeType = mimeType,
    rotation = normalizedRot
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

/**
 * Рассчитывает целевое display-разрешение строго в 16:9 (для горизонтальных и квадратных)
 * или 9:16 (для вертикальных) в пределах выбранного пресета HD (720p) / FHD (1080p) / QHD (1440p)
 * без апскейла.
 */
private fun computeStandardTargetSize(
  specs: VideoSourceSpecs,
  resolution: TemporaryVideoResolution
): Pair<Int, Int> {
  val presetShort = resolution.shortSidePx // 720, 1080, 1440
  val presetLong = (presetShort * 16) / 9  // 1280, 1920, 2560

  val maxW = minOf(specs.width, if (specs.isPortrait) presetShort else presetLong)
  val maxH = minOf(specs.height, if (specs.isPortrait) presetLong else presetShort)

  return if (specs.isPortrait) {
    // Строго 9:16 внутри maxW x maxH
    val hFromW = (maxW * 16) / 9
    if (hFromW <= maxH) {
      alignEven(maxW) to alignEven(hFromW)
    } else {
      val wFromH = (maxH * 9) / 16
      alignEven(wFromH) to alignEven(maxH)
    }
  } else {
    // Строго 16:9 внутри maxW x maxH
    val hFromW = (maxW * 9) / 16
    if (hFromW <= maxH) {
      alignEven(maxW) to alignEven(hFromW)
    } else {
      val wFromH = (maxH * 16) / 9
      alignEven(wFromH) to alignEven(maxH)
    }
  }
}

private fun computeTargetBitrateBps(
  targetShortSide: Int,
  sourceBitrateBps: Int,
  isDownscaling: Boolean
): Int {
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

/**
 * Аппаратный GPU-эффект масштабирования и центральной обрезки (center-crop) строго до 16:9 / 9:16.
 * В configure(inputWidth, inputHeight) адаптируется к фактической ориентации буфера из декодера Media3,
 * поэтому видео с rotation=90/270 не переворачивается и не растягивается.
 */
@OptIn(UnstableApi::class)
private class AspectLockedScaleEffect(
  private val desiredDisplayWidth: Int,
  private val desiredDisplayHeight: Int
) : MatrixTransformation {
  private val cropMatrix = Matrix()

  override fun configure(inputWidth: Int, inputHeight: Int): Size {
    val desiredPortrait = desiredDisplayHeight > desiredDisplayWidth
    val inputPortrait = inputHeight > inputWidth
    val inputSquare = inputWidth == inputHeight

    // Если Media3 подал неповёрнутый буфер (например 3840x2160 для портретного видео с rotation=90),
    // подстраиваем буферный размер под его ось, чтобы после применения rotation метаданных вышло точно desiredDisplayWidth x desiredDisplayHeight.
    val swapToMatchBuffer = !inputSquare && (desiredPortrait != inputPortrait)
    val outW = alignEven(if (swapToMatchBuffer) desiredDisplayHeight else desiredDisplayWidth)
    val outH = alignEven(if (swapToMatchBuffer) desiredDisplayWidth else desiredDisplayHeight)

    cropMatrix.reset()
    val inputAspect = inputWidth.toFloat() / inputHeight.toFloat()
    val outputAspect = outW.toFloat() / outH.toFloat()

    if (abs(inputAspect - outputAspect) > 0.005f) {
      if (inputAspect > outputAspect) {
        // Вход шире цели -> центральный кроп по бокам (X)
        cropMatrix.setScale(inputAspect / outputAspect, 1f)
      } else {
        // Вход выше цели -> центральный кроп сверху и снизу (Y)
        cropMatrix.setScale(1f, outputAspect / inputAspect)
      }
    }

    Log.d(
      TAG,
      "TempVideo Effect configure: input=${inputWidth}x${inputHeight} -> out=${outW}x${outH} " +
        "(desired=${desiredDisplayWidth}x${desiredDisplayHeight}, swap=$swapToMatchBuffer)"
    )
    return Size(outW, outH)
  }

  override fun getMatrix(presentationTimeUs: Long): Matrix = cropMatrix
}

@OptIn(UnstableApi::class)
actual suspend fun prepareTemporaryVideoForUpload(
  inputFile: File,
  options: TemporaryVideoExportOptions,
  onProgress: (Int) -> Unit
): File {
  val specs = inspectVideoSpecs(inputFile) ?: return inputFile

  val targetRatio = if (specs.isPortrait) RATIO_9_16 else RATIO_16_9
  val sourceRatio = specs.width.toFloat() / specs.height.toFloat()
  val isStandardAspect = abs(sourceRatio - targetRatio) <= ASPECT_TOLERANCE

  val needsDownscale = specs.shortSidePx > options.resolution.shortSidePx
  val needsAspectCrop = !isStandardAspect
  val isDolbyVision = specs.mimeType.equals("video/dolby-vision", ignoreCase = true)
  val needsToneMapToSdr = specs.isHdr && options.colorMode == TemporaryVideoColorMode.SDR

  // Если соотношение уже 16:9 / 9:16, даунскейл не нужен и цвет менять не нужно — отдаём исходник 1-в-1
  if (!needsDownscale && !needsAspectCrop && !needsToneMapToSdr) {
    onProgress(100)
    return inputFile
  }

  val targetSize = computeStandardTargetSize(specs, options.resolution)
  val effectiveShortSide = minOf(targetSize.first, targetSize.second)
  val targetBitrate = computeTargetBitrateBps(effectiveShortSide, specs.bitrateBps, isDownscaling = needsDownscale)
  val keepHdrOutput = specs.isHdr && options.colorMode == TemporaryVideoColorMode.HDR

  Log.d(
    TAG,
    "TempVideo start: src=${specs.width}x${specs.height} rot=${specs.rotation} mime=${specs.mimeType} " +
      "hdr=${specs.isHdr} transfer=${specs.colorTransfer} std=${specs.colorStandard} " +
      "-> target=${targetSize.first}x${targetSize.second} (${if (specs.isPortrait) "9:16" else "16:9"}) " +
      "mode=${options.colorMode} bitrate=${targetBitrate / 1000}kbps"
  )

  suspend fun runChecked(
    hdrMode: Int,
    outputMime: String
  ): File? {
    val firstPass = runHardwareTransformWithAudioFallback(
      inputFile = inputFile,
      targetSize = targetSize,
      extraRotationDegrees = 0f,
      hdrMode = hdrMode,
      outputMime = outputMime,
      targetBitrateBps = targetBitrate,
      onProgress = onProgress
    ) ?: return null

    // Проверяем итоговую display-ориентацию; если устройство/кодек потеряли rotation и перевернули кадр — чиним
    val outSpecs = inspectVideoSpecs(firstPass)
    if (outSpecs != null && outSpecs.isPortrait != specs.isPortrait) {
      val fixRot = when (specs.rotation) {
        90 -> 270f
        270 -> 90f
        else -> 90f
      }
      Log.e(
        TAG,
        "TempVideo orientation mismatch: expected portrait=${specs.isPortrait}, got ${outSpecs.width}x${outSpecs.height} rot=${outSpecs.rotation}. Retrying with rot=$fixRot"
      )
      val fixed = runHardwareTransformWithAudioFallback(
        inputFile = inputFile,
        targetSize = targetSize,
        extraRotationDegrees = fixRot,
        hdrMode = hdrMode,
        outputMime = outputMime,
        targetBitrateBps = targetBitrate,
        onProgress = onProgress
      )
      if (fixed != null) {
        val fixedSpecs = inspectVideoSpecs(fixed)
        if (fixedSpecs == null || fixedSpecs.isPortrait == specs.isPortrait) {
          firstPass.delete()
          return fixed
        }
        fixed.delete()
      }
    }
    return firstPass
  }

  // ВЕТКА 1: ЛЮБОЙ ВЫВОД В SDR (HDR -> SDR и/или даунскейл/кроп в SDR)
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

    runChecked(preferredHdrMode, MimeTypes.VIDEO_H264)?.let { return it }

    if (effectiveShortSide >= 1440) {
      runChecked(preferredHdrMode, MimeTypes.VIDEO_H265)?.let { return it }
    }

    if (needsToneMapToSdr && (secondaryHdrMode != Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)) {
      runChecked(secondaryHdrMode, MimeTypes.VIDEO_H264)?.let { return it }
    }

    Log.e(TAG, "TempVideo SDR pipeline failed, returning original")
    return inputFile
  }

  // ВЕТКА 2: ДАУНСКЕЙЛ / КРОП С СОХРАНЕНИЕМ HDR (HEVC 10-bit)
  if (keepHdrOutput) {
    runChecked(Composition.HDR_MODE_KEEP_HDR, MimeTypes.VIDEO_H265)?.let { return it }

    // Фолбэк в SDR, если 10-bit HEVC энкодер не принял это разрешение
    runChecked(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, MimeTypes.VIDEO_H264)?.let { return it }
    return inputFile
  }

  // ВЕТКА 3: ДАУНСКЕЙЛ / КРОП ОБЫЧНОГО SDR-ВИДЕО ПРИ ВЫБРАННОМ РЕЖИМЕ HDR
  runChecked(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, MimeTypes.VIDEO_H264)?.let { return it }
  if (effectiveShortSide >= 1440) {
    runChecked(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, MimeTypes.VIDEO_H265)?.let { return it }
  }
  return inputFile
}

@OptIn(UnstableApi::class)
private suspend fun runHardwareTransformWithAudioFallback(
  inputFile: File,
  targetSize: Pair<Int, Int>,
  extraRotationDegrees: Float,
  hdrMode: Int,
  outputMime: String,
  targetBitrateBps: Int,
  onProgress: (Int) -> Unit
): File? {
  val remuxAudioResult = runMedia3Transform(
    inputFile = inputFile,
    targetSize = targetSize,
    extraRotationDegrees = extraRotationDegrees,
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
    extraRotationDegrees = extraRotationDegrees,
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
  extraRotationDegrees: Float,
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
        val videoEffects = mutableListOf<Effect>()
        if (extraRotationDegrees != 0f) {
          videoEffects.add(
            ScaleAndRotateTransformation.Builder()
              .setRotationDegrees(extraRotationDegrees)
              .build()
          )
        }
        videoEffects.add(
          AspectLockedScaleEffect(
            desiredDisplayWidth = targetSize.first,
            desiredDisplayHeight = targetSize.second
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
                  "enc=${exportResult.videoEncoderName} " +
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
