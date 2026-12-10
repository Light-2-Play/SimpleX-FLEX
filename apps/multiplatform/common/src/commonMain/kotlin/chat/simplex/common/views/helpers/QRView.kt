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
  val renderer = boofcv.alg.fiducial.qrcode.QrCodeGeneratorImage(8)
  renderer.render(qr)
  val img = renderer.gray

  val stream = java.io.ByteArrayOutputStream()
  val bitmap = android.graphics.Bitmap.createBitmap(img.width, img.height, android.graphics.Bitmap.Config.ARGB_8888)
  for (y in 0 until img.height) {
    for (x in 0 until img.width) {
      val isBlack = img.get(x, y) < 128
      bitmap.setPixel(x, y, if (isBlack) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }
  }

  val scaled = android.graphics.Bitmap.createScaledBitmap(bitmap, size, size, false)
  scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
  val base64 = java.util.Base64.getEncoder().encodeToString(stream.toByteArray())
  return base64ToBitmap(base64)!!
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
