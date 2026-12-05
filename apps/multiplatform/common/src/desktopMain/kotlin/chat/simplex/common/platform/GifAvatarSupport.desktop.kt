package chat.simplex.common.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI

actual fun argbPixelsToImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap {
  val buffered = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
  buffered.setRGB(0, 0, width, height, pixels, 0, width)
  return buffered.toComposeImageBitmap()
}

actual fun readBytesFromUri(uri: URI): ByteArray? = try {
  File(uri).readBytes()
} catch (_: Exception) {
  try {
    uri.toURL().openStream().use { it.readBytes() }
  } catch (_: Exception) {
    null
  }
}
