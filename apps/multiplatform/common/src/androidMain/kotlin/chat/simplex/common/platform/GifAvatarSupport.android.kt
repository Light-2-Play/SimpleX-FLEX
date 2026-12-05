package chat.simplex.common.platform

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64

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

@Composable
actual fun AnimatedGifFileImage(
  file: File,
  fallbackBase64: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier
) {
  if (Build.VERSION.SDK_INT >= 28) {
    val fileKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
    val drawable by produceState<Drawable?>(initialValue = null, fileKey) {
      value = withContext(Dispatchers.IO) {
        try {
          if (file.exists() && file.length() > 64L) {
            ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
          } else null
        } catch (e: Exception) {
          Log.e(TAG, "AnimatedGifFileImage decode error: ${e.message}")
          null
        }
      }
    }
    NativeAnimatedDrawableBox(
      drawable = drawable,
      fallbackBase64 = fallbackBase64,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  } else {
    FallbackGifBytesPlayer(
      cacheKey = "${file.absolutePath}:${file.lastModified()}",
      loadBytes = { try { file.readBytes() } catch (_: Exception) { null } },
      fallbackBase64 = fallbackBase64,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  }
}

@Composable
actual fun AnimatedGifBase64Image(
  base64ImageString: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier
) {
  if (Build.VERSION.SDK_INT >= 28) {
    val drawable by produceState<Drawable?>(initialValue = null, base64ImageString) {
      value = withContext(Dispatchers.IO) {
        try {
          val raw = base64ImageString.substringAfter("base64,", base64ImageString).trim()
          val bytes = Base64.getMimeDecoder().decode(raw)
          ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
        } catch (e: Exception) {
          Log.e(TAG, "AnimatedGifBase64Image decode error: ${e.message}")
          null
        }
      }
    }
    NativeAnimatedDrawableBox(
      drawable = drawable,
      fallbackBase64 = base64ImageString,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  } else {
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
}

@Composable
private fun NativeAnimatedDrawableBox(
  drawable: Drawable?,
  fallbackBase64: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier
) {
  if (Build.VERSION.SDK_INT >= 28 && drawable is AnimatedImageDrawable) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var frameTick by remember(drawable) { mutableIntStateOf(0) }

    DisposableEffect(drawable) {
      val cb = object : Drawable.Callback {
        override fun invalidateDrawable(who: Drawable) {
          if (Looper.myLooper() == Looper.getMainLooper()) {
            frameTick++
          } else {
            mainHandler.post { frameTick++ }
          }
        }

        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
          mainHandler.postAtTime(what, who, `when`)
        }

        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
          mainHandler.removeCallbacks(what, who)
        }
      }
      drawable.callback = cb
      drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
      drawable.setVisible(true, false)
      drawable.start()
      frameTick++
      onDispose {
        drawable.stop()
        mainHandler.removeCallbacksAndMessages(drawable)
        drawable.callback = null
      }
    }

    Canvas(modifier = modifier) {
      @Suppress("UNUSED_VARIABLE")
      val tickRead = frameTick
      val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: size.width.toInt().coerceAtLeast(1)
      val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: size.height.toInt().coerceAtLeast(1)
      val scale = if (contentScale == ContentScale.Fit) {
        minOf(size.width / iw.toFloat(), size.height / ih.toFloat())
      } else {
        maxOf(size.width / iw.toFloat(), size.height / ih.toFloat())
      }
      val drawW = iw * scale
      val drawH = ih * scale
      val left = (size.width - drawW) / 2f
      val top = (size.height - drawH) / 2f
      drawable.setBounds(0, 0, iw, ih)
      drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        native.save()
        native.translate(left, top)
        native.scale(scale, scale)
        drawable.draw(native)
        native.restore()
      }
    }
  } else if (drawable != null) {
    val bmp = remember(drawable) {
      try { drawable.toBitmap().asImageBitmap() } catch (_: Exception) { null }
    }
    if (bmp != null) {
      Image(
        bitmap = bmp,
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier
      )
    } else {
      Base64AsyncImage(
        base64ImageString = fallbackBase64,
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier
      )
    }
  } else {
    Base64AsyncImage(
      base64ImageString = fallbackBase64,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  }
}
