package chat.simplex.common.views.newchat

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boofcv.abst.fiducial.QrCodeDetector
import boofcv.factory.fiducial.FactoryFiducial
import boofcv.struct.image.GrayU8
import chat.simplex.common.platform.HapticPattern
import chat.simplex.common.platform.RichHaptics
import chat.simplex.common.platform.TAG
import chat.simplex.common.ui.theme.LocalFlexDynamicPalette
import chat.simplex.common.views.helpers.expressivePress
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import boofcv.factory.fiducial.ConfigQrCode
import boofcv.factory.filter.binary.ConfigThreshold
import boofcv.factory.filter.binary.ThresholdType
import chat.simplex.common.views.helpers.withApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import chat.simplex.common.views.chat.AirMailQrRouter
import chat.simplex.common.views.helpers.ModalManager


const val QR_SCANNER_RESULT_KEY = "QR_SCANNER_RESULT"
private const val QR_SCANNER_ACTIVITY_CLASS = "chat.simplex.app.QRCodeScannerActivity"

class BoofQrFrameDecoder {
  private var defaultDetector: QrCodeDetector<GrayU8>? = null
  private var otsuDetector: QrCodeDetector<GrayU8>? = null
  private var detectorsInitialized = false

  private val fullGray = GrayU8()
  private val centerCropGray = GrayU8()
  private var frameCounter = 0

  private fun ensureDetectors() {
    if (detectorsInitialized) return
    detectorsInitialized = true
    defaultDetector = runCatching {
      FactoryFiducial.qrcode(null, GrayU8::class.java)
    }.getOrNull()
    otsuDetector = runCatching {
      val cfg = ConfigQrCode().apply {
        threshold = ConfigThreshold.global(ThresholdType.GLOBAL_OTSU)
      }
      FactoryFiducial.qrcode(cfg, GrayU8::class.java)
    }.getOrNull()
  }

  private fun tryDetect(detector: QrCodeDetector<GrayU8>?, image: GrayU8): String? {
    if (detector == null) return null
    return runCatching {
      detector.process(image)
      detector.detections.firstOrNull()?.message?.takeIf { it.isNotEmpty() }
    }.getOrNull()
  }

  fun decode(imageProxy: ImageProxy): String? {
    return try {
      if (!copyYPlaneToGrayU8(imageProxy, fullGray)) return null
      ensureDetectors()
      val isEven = (frameCounter++ and 1) == 0
      if (isEven) {
        tryDetect(defaultDetector, fullGray)
      } else {
        buildContrastStretchedCenterCrop(fullGray, centerCropGray)
        tryDetect(otsuDetector ?: defaultDetector, centerCropGray)
      }
    } catch (e: Throwable) {
      Log.e(TAG, "BoofQrFrameDecoder error: ${e.message}")
      null
    }
  }

  private fun buildContrastStretchedCenterCrop(src: GrayU8, dst: GrayU8) {
    val srcW = src.width
    val srcH = src.height
    val cropW = ((srcW * 0.74f).toInt()).coerceIn(64, srcW)
    val cropH = ((srcH * 0.74f).toInt()).coerceIn(64, srcH)
    val startX = (srcW - cropW) / 2
    val startY = (srcH - cropH) / 2

    dst.reshape(cropW, cropH)
    val srcData = src.data
    val dstData = dst.data

    val hist = IntArray(256)
    var totalSamples = 0
    var y = 0
    while (y < cropH) {
      val srcRow = (startY + y) * srcW + startX
      var x = 0
      while (x < cropW) {
        hist[srcData[srcRow + x].toInt() and 0xFF]++
        totalSamples++
        x += 4
      }
      y += 4
    }

    val lowTarget = (totalSamples * 0.02f).toInt()
    val highTarget = (totalSamples * 0.98f).toInt()
    var acc = 0
    var lowVal = 0
    var highVal = 255
    for (i in 0..255) {
      acc += hist[i]
      if (acc >= lowTarget) {
        lowVal = i
        break
      }
    }
    acc = 0
    for (i in 0..255) {
      acc += hist[i]
      if (acc >= highTarget) {
        highVal = i
        break
      }
    }
    val span = (highVal - lowVal).coerceAtLeast(16)
    val lut = ByteArray(256) { v ->
      val stretched = ((v - lowVal) * 255) / span
      stretched.coerceIn(0, 255).toByte()
    }

    for (row in 0 until cropH) {
      val srcRow = (startY + row) * srcW + startX
      val dstRow = row * cropW
      for (col in 0 until cropW) {
        dstData[dstRow + col] = lut[srcData[srcRow + col].toInt() and 0xFF]
      }
    }
  }

  private fun copyYPlaneToGrayU8(imageProxy: ImageProxy, out: GrayU8): Boolean {
    val plane = imageProxy.planes.firstOrNull() ?: return false
    val width = imageProxy.width
    val height = imageProxy.height
    if (width <= 0 || height <= 0) return false

    val buffer = plane.buffer.duplicate()
    val limit = buffer.limit()
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride

    out.reshape(width, height)
    val dst = out.data

    if (pixelStride == 1 && rowStride == width && limit >= width * height) {
      buffer.position(0)
      buffer.get(dst, 0, width * height)
      return true
    }

    var dstOffset = 0
    for (row in 0 until height) {
      val rowStart = row * rowStride
      if (rowStart >= limit) break
      if (pixelStride == 1) {
        val count = minOf(width, limit - rowStart)
        buffer.position(rowStart)
        buffer.get(dst, dstOffset, count)
        dstOffset += width
      } else {
        for (col in 0 until width) {
          val idx = rowStart + col * pixelStride
          if (idx >= limit) break
          dst[dstOffset + col] = buffer.get(idx)
        }
        dstOffset += width
      }
    }
    return true
  }
}

@Composable
actual fun QRCodeScanner(
  showQRCodeScanner: MutableState<Boolean>,
  padding: PaddingValues,
  onBarcode: suspend (String) -> Boolean
) {
  val context = LocalContext.current
val currentOnBarcode by rememberUpdatedState(onBarcode)
  var hasAutoLaunched by rememberSaveable { mutableStateOf(false) }
  var isProcessing by remember { mutableStateOf(false) }

  val hasCamera = remember(context) {
    context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
  }

   val scannerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult()
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK) {
      val code = result.data?.getStringExtra(QR_SCANNER_RESULT_KEY)
      if (!code.isNullOrEmpty()) {
        isProcessing = true
        withApi {
          try {
            // Ждём завершения onResume() у MainActivity перед переходом модалок/алертов
            delay(80L)
            if (AirMailQrRouter.normalizeScannedLink(code) != null) {
              withContext(Dispatchers.Main) {
                isProcessing = false
                showQRCodeScanner.value = false
                AirMailQrRouter.tryHandleScannedUri(
                  rawScanned = code,
                  onDismissScanner = {
                    showQRCodeScanner.value = false
                  },
                  onConnected = {
                    ModalManager.start.closeModals()
                    ModalManager.end.closeModals()
                  }
                )
              }
              return@withApi
            }

            val handled = currentOnBarcode(code)
            withContext(Dispatchers.Main) {
              isProcessing = false
              if (handled) {
                showQRCodeScanner.value = false
              }
            }
          } catch (e: Throwable) {
            Log.e(TAG, "QRCodeScanner onBarcode error: ${e.message}")
            withContext(Dispatchers.Main) {
              isProcessing = false
            }
          }
        }
      }
    }
  }


  fun launchScannerActivity() {
    if (!hasCamera) return
    val intent = Intent().setClassName(context, QR_SCANNER_ACTIVITY_CLASS)
    runCatching {
      scannerLauncher.launch(intent)
    }.onFailure { e ->
      Log.e(TAG, "Unable to launch QRCodeScannerActivity", e)
    }
  }

  // Автоматически открываем полноэкранный сканер один раз, если showQRCodeScanner == true
  LaunchedEffect(showQRCodeScanner.value, hasCamera) {
    if (showQRCodeScanner.value && hasCamera && !hasAutoLaunched) {
      hasAutoLaunched = true
      launchScannerActivity()
    }
  }

  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
  val cardBg = if (dynamic != null) {
    if (isLight) dynamic.surfaceContainer else dynamic.surfaceContainerHigh
  } else {
    lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.08f else 0.16f)
  }
  val cardBorder = (dynamic?.outlineVariant ?: primary).copy(alpha = if (isLight) 0.36f else 0.28f)
  val iconBg = dynamic?.primaryContainer ?: primary.copy(alpha = 0.16f)
  val iconTint = dynamic?.onPrimaryContainer ?: primary

  val cardShape = RoundedCornerShape(28.dp)
  val interaction = remember { MutableInteractionSource() }

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(padding),
    contentAlignment = Alignment.Center
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .widthIn(max = 360.dp)
        .then(
          if (hasCamera) {
            Modifier
              .expressivePress(interaction, targetScale = 0.97f)
              .clip(cardShape)
             .clickable(
  enabled = !isProcessing,
  interactionSource = interaction,
  indication = LocalIndication.current
) {
                RichHaptics.perform(HapticPattern.CLICK)
                showQRCodeScanner.value = true
                launchScannerActivity()
              }
          } else {
            Modifier.clip(cardShape)
          }
        )
        .background(cardBg)
        .border(1.dp, cardBorder, cardShape)
        .padding(horizontal = 24.dp, vertical = 28.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
      Box(
        modifier = Modifier
          .size(64.dp)
          .clip(CircleShape)
          .background(iconBg),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painter = painterResource(MR.images.ic_qr_code),
          contentDescription = null,
          tint = iconTint,
          modifier = Modifier.size(30.dp)
        )
      }

      if (!hasCamera) {
        Text(
          text = stringResource(MR.strings.camera_not_available),
          style = MaterialTheme.typography.subtitle1,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          textAlign = TextAlign.Center
        )
      } else if (isProcessing) {
        CircularProgressIndicator(
          color = primary,
          strokeWidth = 2.5.dp,
          modifier = Modifier.size(28.dp)
        )
      } else {

        Box(
          modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(primary)
            .padding(horizontal = 22.dp, vertical = 10.dp),
          contentAlignment = Alignment.Center
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              painter = painterResource(MR.images.ic_camera_enhance),
              contentDescription = null,
              tint = MaterialTheme.colors.onPrimary,
              modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
              text = stringResource(MR.strings.scan_code),
              color = MaterialTheme.colors.onPrimary,
              fontSize = 14.sp,
              fontWeight = FontWeight.SemiBold
            )
          }
        }
      }
    }
  }
}
