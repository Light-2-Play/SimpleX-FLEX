package chat.simplex.common.platform

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.simplex.res.MR
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import kotlin.math.min

expect fun argbPixelsToImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap
expect fun readBytesFromUri(uri: URI): ByteArray?

private const val GIF_DATA_URI_PREFIX = "data:image/gif;base64,"

fun isGifBase64(image: String?): Boolean {
  if (image == null) return false
  return image.startsWith("data:image/gif", ignoreCase = true)
}

/**
 * Если выбранный файл — GIF, сжимает его (квадрат 1:1 + дельта-кадры + адаптивная палитра)
 * под лимит SimpleX Data URI (по умолчанию 12500 символов).
 * Для обычных фото возвращает null, чтобы сработал стандартный resizeImageToStrSize.
 */
suspend fun tryEncodeGifAvatarFromUri(
  uri: URI?,
  maxDataSize: Int = 12500
): String? = withContext(Dispatchers.Default) {
  if (uri == null) return@withContext null
  val bytes = withContext(Dispatchers.IO) { readBytesFromUri(uri) } ?: return@withContext null
  if (!ImageFileType.GIF.matches(bytes)) return@withContext null
  encodeGifAvatarBytes(bytes, maxDataSize)
}

fun encodeGifAvatarBytes(
  gifBytes: ByteArray,
  maxDataSize: Int = 12500
): String? {
  val decoded = Gif89aCodec.decode(gifBytes, maxFrames = 64)
  if (decoded.isEmpty()) return null
  val first = decoded.first()

  // Если исходный GIF уже квадратный и помещается в лимит — сохраняем без потерь
  if (first.width == first.height && first.width <= 160) {
    val direct = GIF_DATA_URI_PREFIX + Base64.getEncoder().encodeToString(gifBytes)
    if (direct.length <= maxDataSize) {
      return direct
    }
  }

  // Ступенчатый подбор разрешения, числа кадров и палитры под лимит SMP
  data class Preset(val size: Int, val maxFrames: Int, val colors: Int)
  val presets = listOf(
    Preset(80, 14, 32),
    Preset(72, 12, 32),
    Preset(64, 12, 32),
    Preset(64, 10, 16),
    Preset(56, 10, 16),
    Preset(48, 8, 16),
    Preset(44, 8, 16),
    Preset(40, 6, 16),
    Preset(36, 6, 8),
    Preset(32, 5, 8)
  )

  for (preset in presets) {
    val sampled = sampleFramesPreservingDuration(decoded, preset.maxFrames)
    val scaledFrames = sampled.map { frame ->
      scaleCenterCropSquare(frame.pixels, frame.width, frame.height, preset.size)
    }
    val delays = sampled.map { it.delayMs }
    val encodedBytes = Gif89aCodec.encode(
      frames = scaledFrames,
      delaysMs = delays,
      width = preset.size,
      height = preset.size,
      maxColors = preset.colors
    )
    val dataUri = GIF_DATA_URI_PREFIX + Base64.getEncoder().encodeToString(encodedBytes)
    if (dataUri.length <= maxDataSize) {
      return dataUri
    }
  }
  return null
}

// =====================================================================
// КЕШ И COMPOSE-РЕНДЕР АНИМИРОВАННЫХ GIF-АВАТАРОК
// =====================================================================
data class DecodedGifFrame(
  val bitmap: ImageBitmap,
  val delayMs: Int
)

private object GifAvatarFrameCache {
  private const val MAX_ENTRIES = 48
  private val lock = Any()
  private val cache = object : LinkedHashMap<String, List<DecodedGifFrame>>(MAX_ENTRIES, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<DecodedGifFrame>>?): Boolean =
      size > MAX_ENTRIES
  }

  fun get(key: String): List<DecodedGifFrame>? = synchronized(lock) { cache[key] }

  fun put(key: String, frames: List<DecodedGifFrame>) = synchronized(lock) {
    cache[key] = frames
  }
}

private fun decodeGifBase64ToFrames(base64ImageString: String): List<DecodedGifFrame> {
  val cacheKey = "${base64ImageString.length}:${base64ImageString.hashCode()}"
  GifAvatarFrameCache.get(cacheKey)?.let { return it }

  val rawBase64 = base64ImageString.substringAfter("base64,", base64ImageString)
    .replace("\n", "")
    .replace("\r", "")
  val bytes = try {
    Base64.getDecoder().decode(rawBase64)
  } catch (_: Exception) {
    return emptyList()
  }
  val rawFrames = Gif89aCodec.decode(bytes, maxFrames = 64)
  if (rawFrames.isEmpty()) return emptyList()

  val result = rawFrames.map { frame ->
    DecodedGifFrame(
      bitmap = argbPixelsToImageBitmap(frame.pixels, frame.width, frame.height),
      delayMs = frame.delayMs
    )
  }
  GifAvatarFrameCache.put(cacheKey, result)
  return result
}

@Composable
fun AnimatedGifBase64Image(
  base64ImageString: String,
  contentDescription: String?,
  contentScale: ContentScale,
  modifier: Modifier = Modifier
) {
  val frames by produceState<List<DecodedGifFrame>>(initialValue = emptyList(), base64ImageString) {
    value = withContext(Dispatchers.Default) {
      decodeGifBase64ToFrames(base64ImageString)
    }
  }

  var frameIndex by remember(base64ImageString) { mutableIntStateOf(0) }

  LaunchedEffect(frames) {
    if (frames.size <= 1) {
      frameIndex = 0
      return@LaunchedEffect
    }
    var idx = 0
    while (true) {
      frameIndex = idx
      val waitMs = frames[idx].delayMs.coerceIn(20, 2000).toLong()
      delay(waitMs)
      idx = (idx + 1) % frames.size
    }
  }

  val currentBitmap = frames.getOrNull(frameIndex)?.bitmap ?: frames.firstOrNull()?.bitmap
  if (currentBitmap != null) {
    Image(
      bitmap = currentBitmap,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  } else {
    Base64AsyncImage(
      base64ImageString = base64ImageString,
      contentDescription = contentDescription,
      contentScale = contentScale,
      modifier = modifier
    )
  }
}

// =====================================================================
// ПОЛНОЭКРАННОЕ ПРЕВЬЮ АВАТАРКИ (СВОЕЙ, СОБЕСЕДНИКА И В ЧАТЕ)
// =====================================================================
@Composable
fun AvatarPreviewDialog(
  image: String,
  title: String? = null,
  onDismiss: () -> Unit
) {
  val isGif = remember(image) { isGifBase64(image) }
  var circularPreview by remember { mutableStateOf(true) }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false)
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color.Black.copy(alpha = 0.88f))
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = onDismiss
        )
    ) {
      // Верхняя панель с именем, бейджем GIF и кнопкой закрытия
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .statusBarsPadding()
          .padding(horizontal = 16.dp, vertical = 12.dp)
          .align(Alignment.TopCenter),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Row(
          modifier = Modifier.weight(1f),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          if (!title.isNullOrBlank()) {
            Text(
              text = title,
              color = Color.White,
              fontSize = 18.sp,
              fontWeight = FontWeight.Medium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
          if (isGif) {
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colors.primary.copy(alpha = 0.9f))
                .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
              Text(
                text = "GIF",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
              )
            }
          }
        }
        IconButton(onClick = onDismiss) {
          Icon(
            painterResource(MR.images.ic_close),
            contentDescription = null,
            tint = Color.White
          )
        }
      }

      // Увеличенная аватарка по центру (тап по ней переключает круг / квадрат)
      val previewShape = if (circularPreview) CircleShape else RoundedCornerShape(24.dp)
      Box(
        modifier = Modifier
          .align(Alignment.Center)
          .padding(horizontal = 28.dp)
          .sizeIn(maxWidth = 320.dp, maxHeight = 320.dp)
          .aspectRatio(1f)
          .clip(previewShape)
          .background(Color(0xFF14191F))
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = { circularPreview = !circularPreview }
          ),
        contentAlignment = Alignment.Center
      ) {
        if (isGif) {
          AnimatedGifBase64Image(
            base64ImageString = image,
            contentDescription = title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
          )
        } else {
          Base64AsyncImage(
            base64ImageString = image,
            contentDescription = title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
          )
        }
      }
    }
  }
}

// =====================================================================
// ЧИСТЫЙ KOTLIN GIF89a ДЕКОДЕР + ДЕЛЬТА-КОДЕР (LZW + MEDIAN-CUT)
// =====================================================================
internal class RawGifFrame(
  val pixels: IntArray,
  val width: Int,
  val height: Int,
  val delayMs: Int
)

private fun sampleFramesPreservingDuration(
  frames: List<RawGifFrame>,
  maxFrames: Int
): List<RawGifFrame> {
  if (frames.size <= maxFrames) return frames
  val result = ArrayList<RawGifFrame>(maxFrames)
  val step = frames.size.toFloat() / maxFrames.toFloat()
  var accDelay = 0
  var nextPick = 0
  var nextThreshold = 0f

  for (i in frames.indices) {
    val f = frames[i]
    if (i >= nextThreshold.toInt() && nextPick < maxFrames) {
      if (result.isNotEmpty() && accDelay > 0) {
        val prev = result[result.lastIndex]
        result[result.lastIndex] = RawGifFrame(prev.pixels, prev.width, prev.height, prev.delayMs + accDelay)
        accDelay = 0
      }
      result.add(f)
      nextPick++
      nextThreshold = nextPick * step
    } else {
      accDelay += f.delayMs
    }
  }
  if (result.isNotEmpty() && accDelay > 0) {
    val last = result[result.lastIndex]
    result[result.lastIndex] = RawGifFrame(last.pixels, last.width, last.height, last.delayMs + accDelay)
  }
  return result
}

private fun scaleCenterCropSquare(
  src: IntArray,
  srcW: Int,
  srcH: Int,
  dstSize: Int
): IntArray {
  val side = min(srcW, srcH)
  val cropX = (srcW - side) / 2
  val cropY = (srcH - side) / 2
  val dst = IntArray(dstSize * dstSize)
  val scale = side.toFloat() / dstSize.toFloat()

  for (dy in 0 until dstSize) {
    val syF = cropY + (dy + 0.5f) * scale - 0.5f
    val y0 = syF.toInt().coerceIn(0, srcH - 1)
    val y1 = (y0 + 1).coerceIn(0, srcH - 1)
    val wy = (syF - y0).coerceIn(0f, 1f)

    for (dx in 0 until dstSize) {
      val sxF = cropX + (dx + 0.5f) * scale - 0.5f
      val x0 = sxF.toInt().coerceIn(0, srcW - 1)
      val x1 = (x0 + 1).coerceIn(0, srcW - 1)
      val wx = (sxF - x0).coerceIn(0f, 1f)

      val c00 = src[y0 * srcW + x0]
      val c10 = src[y0 * srcW + x1]
      val c01 = src[y1 * srcW + x0]
      val c11 = src[y1 * srcW + x1]

      val w00 = (1f - wx) * (1f - wy)
      val w10 = wx * (1f - wy)
      val w01 = (1f - wx) * wy
      val w11 = wx * wy

      val a = (((c00 ushr 24) and 0xFF) * w00 + ((c10 ushr 24) and 0xFF) * w10 +
        ((c01 ushr 24) and 0xFF) * w01 + ((c11 ushr 24) and 0xFF) * w11).toInt()
      val r = (((c00 ushr 16) and 0xFF) * w00 + ((c10 ushr 16) and 0xFF) * w10 +
        ((c01 ushr 16) and 0xFF) * w01 + ((c11 ushr 16) and 0xFF) * w11).toInt()
      val g = (((c00 ushr 8) and 0xFF) * w00 + ((c10 ushr 8) and 0xFF) * w10 +
        ((c01 ushr 8) and 0xFF) * w01 + ((c11 ushr 8) and 0xFF) * w11).toInt()
      val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
        (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).toInt()

      // Композитинг прозрачности на тёмный фон, чтобы не терять индекс 0 дельта-сжатия
      val af = a / 255f
      val fr = (r * af + 20f * (1f - af)).toInt().coerceIn(0, 255)
      val fg = (g * af + 24f * (1f - af)).toInt().coerceIn(0, 255)
      val fb = (b * af + 30f * (1f - af)).toInt().coerceIn(0, 255)

      dst[dy * dstSize + dx] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
    }
  }
  return dst
}

internal object Gif89aCodec {

  fun decode(data: ByteArray, maxFrames: Int = 64): List<RawGifFrame> {
    if (data.size < 14) return emptyList()
    if (data[0] != 'G'.code.toByte() || data[1] != 'I'.code.toByte() || data[2] != 'F'.code.toByte()) {
      return emptyList()
    }

    var pos = 6
    fun u8(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else 0
    fun u16(): Int {
      val lo = u8()
      val hi = u8()
      return lo or (hi shl 8)
    }
    fun readColorTable(count: Int): IntArray {
      val table = IntArray(count)
      for (i in 0 until count) {
        val r = u8()
        val g = u8()
        val b = u8()
        table[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
      return table
    }
    fun skipSubBlocks() {
      while (pos < data.size) {
        val size = u8()
        if (size == 0) break
        pos = (pos + size).coerceAtMost(data.size)
      }
    }

    val lsWidth = u16()
    val lsHeight = u16()
    if (lsWidth <= 0 || lsHeight <= 0 || lsWidth > 2048 || lsHeight > 2048) return emptyList()

    val packed = u8()
    val hasGct = (packed and 0x80) != 0
    val gctSize = 1 shl ((packed and 0x07) + 1)
    u8() // bgColorIndex
    u8() // pixelAspect

    val gct = if (hasGct) readColorTable(gctSize) else IntArray(256)
    val canvas = IntArray(lsWidth * lsHeight)
    val frames = ArrayList<RawGifFrame>()

    var disposal = 0
    var hasTransparency = false
    var transIndex = 0
    var delayMs = 100

    while (pos < data.size && frames.size < maxFrames) {
      when (val blockId = u8()) {
        0x3B -> break // Trailer
        0x21 -> { // Extension
          val label = u8()
          if (label == 0xF9) { // Graphic Control Extension
            val blockSize = u8()
            if (blockSize >= 4) {
              val gcePacked = u8()
              disposal = (gcePacked ushr 2) and 0x07
              hasTransparency = (gcePacked and 0x01) != 0
              val delayCs = u16()
              delayMs = if (delayCs < 2) 100 else delayCs * 10
              transIndex = u8()
              if (blockSize > 4) pos = (pos + (blockSize - 4)).coerceAtMost(data.size)
            } else {
              pos = (pos + blockSize).coerceAtMost(data.size)
            }
            if (pos < data.size && data[pos].toInt() == 0) pos++
          } else {
            skipSubBlocks()
          }
        }
        0x2C -> { // Image Descriptor
          val left = u16()
          val top = u16()
          val w = u16()
          val h = u16()
          val imgPacked = u8()
          val hasLct = (imgPacked and 0x80) != 0
          val interlaced = (imgPacked and 0x40) != 0
          val lctSize = 1 shl ((imgPacked and 0x07) + 1)
          val colorTable = if (hasLct) readColorTable(lctSize) else gct

          val minCodeSize = u8()
          val lzwStream = ByteArrayOutputStream()
          while (pos < data.size) {
            val subLen = u8()
            if (subLen == 0) break
            val availableBytes = (data.size - pos).coerceAtMost(subLen)
            if (availableBytes > 0) {
              lzwStream.write(data, pos, availableBytes)
              pos += availableBytes
            }
          }

          if (w > 0 && h > 0 && minCodeSize in 2..11) {
            val indices = lzwDecode(lzwStream.toByteArray(), w * h, minCodeSize)
            val savedPrevious = if (disposal == 3) canvas.copyOf() else null

            val passStarts = intArrayOf(0, 4, 2, 1)
            val passSteps = intArrayOf(8, 8, 4, 2)
            var pass = 0
            var destY = 0

            for (row in 0 until h) {
              val y = if (!interlaced) {
                row
              } else {
                while (destY >= h && pass < 3) {
                  pass++
                  destY = passStarts[pass]
                }
                val cur = destY
                destY += passSteps[pass]
                cur
              }
              val canvasY = top + y
              if (canvasY !in 0 until lsHeight) continue
              val rowOffset = row * w
              val canvasRowOffset = canvasY * lsWidth

              for (x in 0 until w) {
                val canvasX = left + x
                if (canvasX !in 0 until lsWidth) continue
                val idx = indices[rowOffset + x].toInt() and 0xFF
                if (hasTransparency && idx == transIndex) continue
                if (idx < colorTable.size) {
                  canvas[canvasRowOffset + canvasX] = colorTable[idx]
                }
              }
            }

            frames.add(RawGifFrame(canvas.copyOf(), lsWidth, lsHeight, delayMs))

            when (disposal) {
              2 -> {
                for (y in top until (top + h).coerceAtMost(lsHeight)) {
                  val rowOff = y * lsWidth
                  for (x in left until (left + w).coerceAtMost(lsWidth)) {
                    canvas[rowOff + x] = 0
                  }
                }
              }
              3 -> {
                if (savedPrevious != null) {
                  savedPrevious.copyInto(canvas)
                }
              }
            }
          }

          disposal = 0
          hasTransparency = false
          transIndex = 0
          delayMs = 100
        }
        0x00 -> continue
        else -> break
      }
    }

    return frames
  }

  private fun lzwDecode(lzwBytes: ByteArray, npix: Int, minCodeSize: Int): ByteArray {
    val out = ByteArray(npix)
    val clearCode = 1 shl minCodeSize
    val endOfInfo = clearCode + 1

    var codeSize = minCodeSize + 1
    var codeMask = (1 shl codeSize) - 1
    var available = endOfInfo + 1
    var oldCode = -1
    var firstChar = 0

    val prefix = IntArray(4096)
    val suffix = ByteArray(4096)
    val stack = ByteArray(4097)
    for (c in 0 until clearCode) {
      suffix[c] = c.toByte()
    }

    var byteIdx = 0
    var bitBuf = 0
    var bitsInBuf = 0
    var outPos = 0

    while (outPos < npix) {
      while (bitsInBuf < codeSize) {
        if (byteIdx >= lzwBytes.size) break
        bitBuf = bitBuf or ((lzwBytes[byteIdx++].toInt() and 0xFF) shl bitsInBuf)
        bitsInBuf += 8
      }
      if (bitsInBuf < codeSize) break
      var code = bitBuf and codeMask
      bitBuf = bitBuf ushr codeSize
      bitsInBuf -= codeSize

      if (code == clearCode) {
        codeSize = minCodeSize + 1
        codeMask = (1 shl codeSize) - 1
        available = endOfInfo + 1
        oldCode = -1
        continue
      }
      if (code == endOfInfo) break

      if (oldCode == -1) {
        if (code >= clearCode) break
        out[outPos++] = suffix[code]
        oldCode = code
        firstChar = code
        continue
      }

      val inCode = code
      var top = 0
      if (code >= available) {
        if (code > available) break
        stack[top++] = firstChar.toByte()
        code = oldCode
      }
      while (code >= clearCode) {
        if (top >= stack.size - 1) break
        stack[top++] = suffix[code]
        code = prefix[code]
      }
      firstChar = suffix[code].toInt() and 0xFF
      stack[top++] = firstChar.toByte()

      if (available < 4096) {
        prefix[available] = oldCode
        suffix[available] = firstChar.toByte()
        available++
        if ((available and codeMask) == 0 && available < 4096) {
          codeSize++
          codeMask = (1 shl codeSize) - 1
        }
      }
      oldCode = inCode

      while (top > 0 && outPos < npix) {
        out[outPos++] = stack[--top]
      }
    }
    return out
  }

  fun encode(
    frames: List<IntArray>,
    delaysMs: List<Int>,
    width: Int,
    height: Int,
    maxColors: Int = 32
  ): ByteArray {
    var colorBits = 2
    while ((1 shl colorBits) < maxColors && colorBits < 8) colorBits++
    val tableSize = 1 shl colorBits
    val palette = buildMedianCutPalette(frames, tableSize)

    // Квантуем все кадры в индексы 1..(tableSize - 1); индекс 0 зарезервирован под дельта-прозрачность
    val lookupCache = IntArray(32768) { -1 }
    val indexedFrames = frames.map { pixels ->
      ByteArray(pixels.size) { i ->
        mapColorToPalette(pixels[i], palette, lookupCache).toByte()
      }
    }

    // Объединяем подряд идущие идентичные кадры, суммируя их задержку
    val mergedFrames = ArrayList<ByteArray>(indexedFrames.size)
    val mergedDelays = ArrayList<Int>(delaysMs.size)
    for (i in indexedFrames.indices) {
      val cur = indexedFrames[i]
      val d = delaysMs.getOrElse(i) { 100 }.coerceAtLeast(20)
      if (mergedFrames.isNotEmpty() && cur.contentEquals(mergedFrames.last())) {
        mergedDelays[mergedDelays.lastIndex] += d
      } else {
        mergedFrames.add(cur)
        mergedDelays.add(d)
      }
    }

    val out = ByteArrayOutputStream(8192)
    fun write16(v: Int) {
      out.write(v and 0xFF)
      out.write((v ushr 8) and 0xFF)
    }

    // Header + Logical Screen Descriptor
    out.write("GIF89a".toByteArray(Charsets.US_ASCII))
    write16(width)
    write16(height)
    out.write(0x80 or ((colorBits - 1) shl 4) or (colorBits - 1)) // GCT flag + size
    out.write(0) // bg index
    out.write(0) // aspect

    // Global Color Table
    for (i in 0 until tableSize) {
      val c = palette[i]
      out.write((c ushr 16) and 0xFF)
      out.write((c ushr 8) and 0xFF)
      out.write(c and 0xFF)
    }

    // NETSCAPE2.0 Infinite Loop Extension
    if (mergedFrames.size > 1) {
      out.write(0x21)
      out.write(0xFF)
      out.write(11)
      out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
      out.write(3)
      out.write(1)
      write16(0) // infinite loop
      out.write(0)
    }

    val minCodeSize = colorBits.coerceAtLeast(2)

    for (i in mergedFrames.indices) {
      val cur = mergedFrames[i]
      val delayCs = (mergedDelays[i] / 10).coerceIn(2, 65535)

      val left: Int
      val top: Int
      val subW: Int
      val subH: Int
      val subIndices: ByteArray
      val useTrans: Boolean

      if (i == 0) {
        left = 0
        top = 0
        subW = width
        subH = height
        subIndices = cur
        useTrans = false
      } else {
        val prev = mergedFrames[i - 1]
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
          val rowOff = y * width
          for (x in 0 until width) {
            if (cur[rowOff + x] != prev[rowOff + x]) {
              if (x < minX) minX = x
              if (x > maxX) maxX = x
              if (y < minY) minY = y
              if (y > maxY) maxY = y
            }
          }
        }
        if (maxX < minX) {
          left = 0; top = 0; subW = 1; subH = 1
          subIndices = byteArrayOf(0)
          useTrans = true
        } else {
          left = minX
          top = minY
          subW = maxX - minX + 1
          subH = maxY - minY + 1
          subIndices = ByteArray(subW * subH)
          for (y in 0 until subH) {
            val srcOff = (top + y) * width + left
            val dstOff = y * subW
            for (x in 0 until subW) {
              val c = cur[srcOff + x]
              subIndices[dstOff + x] = if (c == prev[srcOff + x]) 0 else c
            }
          }
          useTrans = true
        }
      }

      // Graphic Control Extension (disposal = 1 -> keep previous canvas)
      out.write(0x21)
      out.write(0xF9)
      out.write(4)
      out.write((1 shl 2) or (if (useTrans) 1 else 0))
      write16(delayCs)
      out.write(0) // transparent index = 0
      out.write(0)

      // Image Descriptor
      out.write(0x2C)
      write16(left)
      write16(top)
      write16(subW)
      write16(subH)
      out.write(0) // use GCT, not interlaced

      lzwEncode(subIndices, minCodeSize, out)
    }

    out.write(0x3B) // Trailer
    return out.toByteArray()
  }

  private fun buildMedianCutPalette(frames: List<IntArray>, tableSize: Int): IntArray {
    val usable = (tableSize - 1).coerceAtLeast(1)
    // Сэмплируем до ~4096 пикселей со всех кадров
    val totalPixels = frames.sumOf { it.size }.coerceAtLeast(1)
    val stride = (totalPixels / 4096).coerceAtLeast(1)
    val samples = ArrayList<Int>(4096)
    var counter = 0
    for (frame in frames) {
      for (p in frame) {
        if (counter % stride == 0) {
          samples.add(p and 0x00FFFFFF)
        }
        counter++
      }
    }
    if (samples.isEmpty()) return IntArray(tableSize)

    var boxes = mutableListOf(samples.toIntArray())
    while (boxes.size < usable) {
      var bestIdx = -1
      var bestRange = -1
      var bestChannel = 0

      for (idx in boxes.indices) {
        val box = boxes[idx]
        if (box.size < 2) continue
        var minR = 255; var maxR = 0
        var minG = 255; var maxG = 0
        var minB = 255; var maxB = 0
        for (c in box) {
          val r = (c ushr 16) and 0xFF
          val g = (c ushr 8) and 0xFF
          val b = c and 0xFF
          if (r < minR) minR = r; if (r > maxR) maxR = r
          if (g < minG) minG = g; if (g > maxG) maxG = g
          if (b < minB) minB = b; if (b > maxB) maxB = b
        }
        val rRange = maxR - minR
        val gRange = maxG - minG
        val bRange = maxB - minB
        val range = maxOf(rRange, gRange, bRange)
        if (range > bestRange) {
          bestRange = range
          bestIdx = idx
          bestChannel = when (range) {
            rRange -> 16
            gRange -> 8
            else -> 0
          }
        }
      }

      if (bestIdx == -1 || bestRange <= 0) break
      val toSplit = boxes.removeAt(bestIdx)
      val sorted = toSplit.sortedBy { (it ushr bestChannel) and 0xFF }
      val mid = sorted.size / 2
      boxes.add(sorted.subList(0, mid).toIntArray())
      boxes.add(sorted.subList(mid, sorted.size).toIntArray())
    }

    val palette = IntArray(tableSize)
    palette[0] = 0x000000 // прозрачный индекс
    for (i in boxes.indices) {
      if (i + 1 >= tableSize) break
      val box = boxes[i]
      var sumR = 0L; var sumG = 0L; var sumB = 0L
      for (c in box) {
        sumR += (c ushr 16) and 0xFF
        sumG += (c ushr 8) and 0xFF
        sumB += c and 0xFF
      }
      val n = box.size.coerceAtLeast(1)
      palette[i + 1] = ((sumR / n).toInt() shl 16) or ((sumG / n).toInt() shl 8) or (sumB / n).toInt()
    }
    return palette
  }

  private fun mapColorToPalette(argb: Int, palette: IntArray, cache: IntArray): Int {
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    val key = ((r ushr 3) shl 10) or ((g ushr 3) shl 5) or (b ushr 3)
    val cached = cache[key]
    if (cached != -1) return cached

    var bestIdx = 1
    var bestDist = Int.MAX_VALUE
    for (i in 1 until palette.size) {
      val pc = palette[i]
      val dr = r - ((pc ushr 16) and 0xFF)
      val dg = g - ((pc ushr 8) and 0xFF)
      val db = b - (pc and 0xFF)
      val dist = dr * dr * 3 + dg * dg * 4 + db * db * 2
      if (dist < bestDist) {
        bestDist = dist
        bestIdx = i
        if (dist == 0) break
      }
    }
    cache[key] = bestIdx
    return bestIdx
  }

  private fun lzwEncode(indices: ByteArray, minCodeSize: Int, out: ByteArrayOutputStream) {
    out.write(minCodeSize)

    val clearCode = 1 shl minCodeSize
    val eofCode = clearCode + 1
    var codeSize = minCodeSize + 1
    var maxCode = (1 shl codeSize) - 1
    var nextCode = eofCode + 1

    val hSize = 5003
    val htab = IntArray(hSize) { -1 }
    val codetab = IntArray(hSize)

    var bitBuf = 0
    var bitsInBuf = 0
    val block = ByteArray(255)
    var blockPos = 0

    fun flushBlock() {
      if (blockPos > 0) {
        out.write(blockPos)
        out.write(block, 0, blockPos)
        blockPos = 0
      }
    }

    fun writeCode(code: Int, bits: Int) {
      bitBuf = bitBuf or (code shl bitsInBuf)
      bitsInBuf += bits
      while (bitsInBuf >= 8) {
        block[blockPos++] = (bitBuf and 0xFF).toByte()
        if (blockPos == 255) flushBlock()
        bitBuf = bitBuf ushr 8
        bitsInBuf -= 8
      }
    }

    writeCode(clearCode, codeSize)
    if (indices.isEmpty()) {
      writeCode(eofCode, codeSize)
      if (bitsInBuf > 0) {
        block[blockPos++] = (bitBuf and 0xFF).toByte()
      }
      flushBlock()
      out.write(0)
      return
    }

    var ent = indices[0].toInt() and 0xFF

    for (i in 1 until indices.size) {
      val c = indices[i].toInt() and 0xFF
      val fcode = (ent shl 8) or c
      var h = ((c shl 4) xor ent) % hSize
      if (h < 0) h += hSize

      var found = false
      if (htab[h] == fcode) {
        ent = codetab[h]
        found = true
      } else if (htab[h] != -1) {
        val disp = if (h == 0) 1 else hSize - h
        while (true) {
          h -= disp
          if (h < 0) h += hSize
          if (htab[h] == fcode) {
            ent = codetab[h]
            found = true
            break
          }
          if (htab[h] == -1) break
        }
      }

      if (!found) {
        writeCode(ent, codeSize)
        if (nextCode > maxCode && codeSize < 12) {
          codeSize++
          maxCode = (1 shl codeSize) - 1
        }
        ent = c
        if (nextCode < 4096) {
          htab[h] = fcode
          codetab[h] = nextCode++
        } else {
          writeCode(clearCode, codeSize)
          htab.fill(-1)
          codeSize = minCodeSize + 1
          maxCode = (1 shl codeSize) - 1
          nextCode = eofCode + 1
        }
      }
    }

    writeCode(ent, codeSize)
    if (nextCode > maxCode && codeSize < 12) {
      codeSize++
    }
    writeCode(eofCode, codeSize)
    if (bitsInBuf > 0) {
      block[blockPos++] = (bitBuf and 0xFF).toByte()
    }
    flushBlock()
    out.write(0)
  }
}
