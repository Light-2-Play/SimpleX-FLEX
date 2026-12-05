package chat.simplex.common.platform

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.simplex.common.helpers.inputStream
import java.net.URI

actual fun argbPixelsToImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap =
  Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()

actual fun readBytesFromUri(uri: URI): ByteArray? = try {
  uri.inputStream()?.use { it.readBytes() }
} catch (e: Exception) {
  Log.e(TAG, "readBytesFromUri error: ${e.message}")
  null
}
