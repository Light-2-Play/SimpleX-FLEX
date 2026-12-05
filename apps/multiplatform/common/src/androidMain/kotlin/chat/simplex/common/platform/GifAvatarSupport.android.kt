package chat.simplex.common.platform

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.net.URI

actual fun argbPixelsToImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap =
  Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()

actual fun readBytesFromUri(uri: URI): ByteArray? = try {
  val androidUri = Uri.parse(uri.toString())
  androidAppContext.contentResolver.openInputStream(androidUri)?.use { it.readBytes() }
    ?: if (uri.scheme == "file") File(uri).readBytes() else null
} catch (e: Exception) {
  Log.e(TAG, "readBytesFromUri error: ${e.message}")
  null
}
