package chat.simplex.common.views.usersettings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import chat.simplex.common.platform.TemporaryMediaType
import chat.simplex.common.views.helpers.getBitmapFromUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallbackAdapter
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

@Composable
actual fun PlatformStoryMediaView(
  filePath: String,
  mediaType: TemporaryMediaType,
  modifier: Modifier
) {
  if (mediaType == TemporaryMediaType.PHOTO) {
    val bmp by produceState<ImageBitmap?>(initialValue = null, key1 = filePath) {
      value = withContext(Dispatchers.IO) {
        runCatching {
          val file = File(filePath)
          if (file.exists() && file.length() > 512L) {
            getBitmapFromUri(file.toURI(), withAlertOnException = false)
          } else null
        }.getOrNull()
      }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
      if (bmp != null) {
        Image(
          bitmap = bmp!!,
          contentDescription = null,
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxSize()
        )
      } else {
        CircularProgressIndicator(color = Color.White)
      }
    }
  } else {
    DesktopStoryVlcVideoPlayer(filePath = filePath, modifier = modifier)
  }
}

@Composable
private fun DesktopStoryVlcVideoPlayer(
  filePath: String,
  modifier: Modifier
) {
  var currentFrame by remember(filePath) { mutableStateOf<ImageBitmap?>(null) }

  DisposableEffect(filePath) {
    val disposed = AtomicBoolean(false)
    var factory: MediaPlayerFactory? = null
    var mp: uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer? = null

    val startThread = Thread({
      runCatching {
        val f = MediaPlayerFactory("--no-video-title-show", "--quiet")
        if (disposed.get()) {
          f.release()
          return@runCatching
        }
        val player = f.mediaPlayers().newEmbeddedMediaPlayer()
        factory = f
        mp = player

        val bufferFormatCallback = object : BufferFormatCallbackAdapter() {
          override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat =
            RV32BufferFormat(sourceWidth.coerceAtLeast(1), sourceHeight.coerceAtLeast(1))
        }

        val renderCallback = object : RenderCallback {
          private var bufferedImg: BufferedImage? = null
          private var lastW = 0
          private var lastH = 0

          override fun display(
            mediaPlayer: MediaPlayer,
            nativeBuffers: Array<ByteBuffer>,
            bufferFormat: BufferFormat
          ) {
            if (disposed.get()) return
            val w = bufferFormat.width
            val h = bufferFormat.height
            if (w <= 0 || h <= 0 || nativeBuffers.isEmpty()) return

            var img = bufferedImg
            if (img == null || lastW != w || lastH != h) {
              img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
              bufferedImg = img
              lastW = w
              lastH = h
            }
            val dst = (img.raster.dataBuffer as DataBufferInt).data
            val buf = nativeBuffers[0].duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val intBuf = buf.asIntBuffer()
            val count = minOf(dst.size, intBuf.remaining())
            intBuf.get(dst, 0, count)
            for (i in 0 until count) {
              dst[i] = dst[i] or -0x1000000
            }
            currentFrame = img.toComposeImageBitmap()
          }
        }

        player.videoSurface().set(f.videoSurfaces().newVideoSurface(bufferFormatCallback, renderCallback, true))
        player.controls().repeat = true
        player.media().play(filePath)
      }
    }, "FlexDesktopStoryVideo").apply { isDaemon = true }
    startThread.start()

    onDispose {
      disposed.set(true)
      val playerToClose = mp
      val factoryToClose = factory
      Thread({
        runCatching { playerToClose?.controls()?.stop() }
        runCatching { playerToClose?.release() }
        runCatching { factoryToClose?.release() }
      }, "FlexDesktopStoryVideoStop").apply { isDaemon = true }.start()
    }
  }

  Box(modifier, contentAlignment = Alignment.Center) {
    val frame = currentFrame
    if (frame != null) {
      Image(
        bitmap = frame,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize()
      )
    } else {
      CircularProgressIndicator(color = Color.White)
    }
  }
}
