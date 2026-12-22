package chat.simplex.common.views.helpers

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import boofcv.alg.fiducial.qrcode.QrCode
import chat.simplex.common.platform.HapticPattern
import chat.simplex.common.platform.RichHaptics
import chat.simplex.common.platform.base64ToBitmap
import chat.simplex.common.views.newchat.ClassicQrCanvas
import chat.simplex.common.views.newchat.LiquidExpressiveQrCanvas
import chat.simplex.common.views.newchat.LiquidQRCode
import chat.simplex.common.views.newchat.LiquidQRCodeMode
import chat.simplex.common.views.newchat.LiquidQrFrameContainer
import chat.simplex.common.views.newchat.LiquidQrStyleSwitcher
import chat.simplex.common.views.newchat.rememberLiquidQrPalette

fun localQrCodeBitmap(text: String, size: Int, errorLevel: QrCode.ErrorLevel): ImageBitmap {
  val qr = boofcv.alg.fiducial.qrcode.QrCodeEncoder().apply {
    setError(errorLevel)
    addAutomatic(text)
  }.fixate()
  val renderer = boofcv.alg.fiducial.qrcode.QrCodeGeneratorImage(1)
  renderer.render(qr)
  val img = renderer.gray

  val targetSize = size.coerceAtLeast(1)
  val bitmap = ImageBitmap(targetSize, targetSize)
  val canvas = androidx.compose.ui.graphics.Canvas(bitmap)
  val whitePaint = androidx.compose.ui.graphics.Paint().apply { color = Color.White }
  val blackPaint = androidx.compose.ui.graphics.Paint().apply { color = Color.Black }

  canvas.drawRect(0f, 0f, targetSize.toFloat(), targetSize.toFloat(), whitePaint)

  val cellW = targetSize.toFloat() / img.width
  val cellH = targetSize.toFloat() / img.height
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      if (img.get(x, y) < 128) {
        canvas.drawRect(
          left = kotlin.math.floor(x * cellW),
          top = kotlin.math.floor(y * cellH),
          right = kotlin.math.ceil((x + 1) * cellW),
          bottom = kotlin.math.ceil((y + 1) * cellH),
          paint = blackPaint
        )
      }
    }
  }
  return bitmap
}


@Composable
fun ToggleableQRCodeView(
  matrix: Array<BooleanArray>?,
  classicBitmap: ImageBitmap?,
  modifier: Modifier = Modifier,
  size: Dp = 256.dp
) {
  var isExpressive by rememberSaveable { mutableStateOf(true) }
  val palette = rememberLiquidQrPalette(mode = LiquidQRCodeMode.SHARE)

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = modifier.fillMaxWidth()
  ) {
    LiquidQrFrameContainer(
      size = size,
      palette = palette,
      isExpressive = isExpressive
    ) {
      when {
        isExpressive && matrix != null -> {
          LiquidExpressiveQrCanvas(
            matrixSize = matrix.size,
            isDark = { col, row -> matrix[row][col] },
            palette = palette,
            showCenterBadge = false,
            modifier = Modifier.fillMaxSize()
          )
        }
        !isExpressive && matrix != null -> {
          ClassicQrCanvas(
            matrixSize = matrix.size,
            isDark = { col, row -> matrix[row][col] },
            inkColor = Color.Black,
            modifier = Modifier.fillMaxSize()
          )
        }
        !isExpressive && classicBitmap != null -> {
          Image(
            bitmap = classicBitmap,
            contentDescription = "Classic QR Code",
            modifier = Modifier.fillMaxSize()
          )
        }
        else -> {
          CircularProgressIndicator(color = MaterialTheme.colors.primary)
        }
      }
    }

    Spacer(Modifier.height(12.dp))

    LiquidQrStyleSwitcher(
      isExpressive = isExpressive,
      palette = palette,
      onSelectExpressive = { next ->
        if (isExpressive != next) {
          RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
          isExpressive = next
        }
      }
    )
  }
}

@Composable
fun Material3ExpressiveQRCode(
  matrix: Array<BooleanArray>,
  modifier: Modifier = Modifier,
  qrColor: Color = Color.Unspecified
) {
  val palette = rememberLiquidQrPalette(
    tintOverride = if (qrColor == Color.Unspecified || qrColor == Color.Black) null else qrColor,
    mode = LiquidQRCodeMode.SHARE
  )
  LiquidExpressiveQrCanvas(
    matrixSize = matrix.size,
    isDark = { col, row -> matrix[row][col] },
    palette = palette,
    showCenterBadge = false,
    modifier = modifier.aspectRatio(1f).padding(4.dp)
  )
}

@Composable
fun SmartLinkQRCode(
  uri: String,
  modifier: Modifier = Modifier,
  mode: LiquidQRCodeMode = LiquidQRCodeMode.SHARE
) {
  LiquidQRCode(
    content = uri,
    mode = mode,
    size = 252.dp,
    showStyleToggle = true,
    modifier = modifier
  )
}
