package chat.simplex.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.util.Base64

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

@Composable
actual fun AnimatedGifFileImage(
  file: File,
  fallbackBase64: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier
) {
  FallbackGifBytesPlayer(
    cacheKey = "${file.absolutePath}:${file.lastModified()}",
    loadBytes = { try { file.readBytes() } catch (_: Exception) { null } },
    fallbackBase64 = fallbackBase64,
    contentDescription = contentDescription,
    contentScale = contentScale,
    modifier = modifier
  )
}

@Composable
actual fun AnimatedGifBase64Image(
  base64ImageString: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier
) {
  FallbackGifBytesPlayer(
    cacheKey = "${base64ImageString.length}:${base64ImageString.hashCode()}",
    loadBytes = {
      try {
        val raw = base64ImageString.substringAfter("base64,", base64ImageString).trim()
        Base64.getMimeDecoder().decode(raw)
      } catch (_: Exception) {
        null
      }
    },
    fallbackBase64 = base64ImageString,
    contentDescription = contentDescription,
    contentScale = contentScale,
    modifier = modifier
  )
}
