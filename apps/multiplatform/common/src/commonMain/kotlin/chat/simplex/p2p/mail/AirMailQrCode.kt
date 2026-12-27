package chat.simplex.p2p.mail

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..14, up to 458 UTF-8 bytes).
 * Zero external dependencies — works identically on Android and Desktop.
 */
object AirMailQrEncoder {
  private data class VersionSpec(
    val version: Int,
    val totalCodewords: Int,
    val ecPerBlock: Int,
    val g1Blocks: Int,
    val g1Data: Int,
    val g2Blocks: Int,
    val g2Data: Int,
    val alignCoords: IntArray
  ) {
    val dataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
    val size: Int get() = version * 4 + 17
    val countBits: Int get() = if (version <= 9) 8 else 16
    val maxBytes: Int get() = (dataCodewords * 8 - 4 - countBits) / 8
  }

  private val SPECS = listOf(
    VersionSpec(1, 26, 7, 1, 19, 0, 0, intArrayOf()),
    VersionSpec(2, 44, 10, 1, 34, 0, 0, intArrayOf(6, 18)),
    VersionSpec(3, 70, 15, 1, 55, 0, 0, intArrayOf(6, 22)),
    VersionSpec(4, 100, 20, 1, 80, 0, 0, intArrayOf(6, 26)),
    VersionSpec(5, 134, 26, 1, 108, 0, 0, intArrayOf(6, 30)),
    VersionSpec(6, 172, 18, 2, 68, 0, 0, intArrayOf(6, 34)),
    VersionSpec(7, 196, 20, 2, 78, 0, 0, intArrayOf(6, 22, 38)),
    VersionSpec(8, 242, 24, 2, 97, 0, 0, intArrayOf(6, 24, 42)),
    VersionSpec(9, 292, 30, 2, 116, 0, 0, intArrayOf(6, 26, 46)),
    VersionSpec(10, 346, 18, 2, 68, 2, 69, intArrayOf(6, 28, 50)),
    VersionSpec(11, 404, 20, 4, 81, 0, 0, intArrayOf(6, 30, 54)),
    VersionSpec(12, 466, 24, 2, 92, 2, 93, intArrayOf(6, 32, 58)),
    VersionSpec(13, 532, 26, 4, 107, 0, 0, intArrayOf(6, 34, 62)),
    VersionSpec(14, 581, 30, 3, 115, 1, 116, intArrayOf(6, 26, 46, 66))
  )

  private val gfExp = IntArray(512)
  private val gfLog = IntArray(256)

  init {
    var x = 1
    for (i in 0 until 255) {
      gfExp[i] = x
      gfLog[x] = i
      x = x shl 1
      if ((x and 0x100) != 0) x = x xor 0x11D
    }
    for (i in 255 until 512) {
      gfExp[i] = gfExp[i - 255]
    }
  }

  private fun gfMul(a: Int, b: Int): Int =
    if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

  fun encode(text: String): Array<BooleanArray>? {
    val payload = text.toByteArray(Charsets.UTF_8)
    val spec = SPECS.firstOrNull { payload.size <= it.maxBytes } ?: return null
    val dataCodewords = buildDataCodewords(payload, spec)
    val allCodewords = addEccAndInterleave(dataCodewords, spec)

    val size = spec.size
    val baseModules = Array(size) { BooleanArray(size) }
    val isFunction = Array(size) { BooleanArray(size) }

    drawFunctionPatterns(spec, baseModules, isFunction)
    drawCodewords(allCodewords, baseModules, isFunction)

    var bestMask = 0
    var bestPenalty = Int.MAX_VALUE
    var bestMatrix = baseModules

    for (mask in 0 until 8) {
      val candidate = Array(size) { y -> baseModules[y].copyOf() }
      applyMask(candidate, isFunction, mask)
      drawFormatBits(candidate, isFunction, mask)
      val penalty = computePenalty(candidate)
      if (penalty < bestPenalty) {
        bestPenalty = penalty
        bestMask = mask
        bestMatrix = candidate
      }
    }
    // Ensure bestMatrix has format bits matching bestMask (already drawn inside loop)
    if (bestMask < 0) return null
    return bestMatrix
  }

  private fun buildDataCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
    val bits = ArrayList<Int>(spec.dataCodewords * 8)
    fun appendBits(value: Int, count: Int) {
      for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
    }

    appendBits(0b0100, 4) // Byte mode
    appendBits(payload.size, spec.countBits)
    for (b in payload) appendBits(b.toInt() and 0xFF, 8)

    val capacityBits = spec.dataCodewords * 8
    val terminator = minOf(4, capacityBits - bits.size)
    repeat(terminator) { bits.add(0) }
    while (bits.size % 8 != 0) bits.add(0)

    val out = ByteArrayOutputStream(spec.dataCodewords)
    var i = 0
    while (i < bits.size) {
      var byteVal = 0
      for (b in 0 until 8) {
        byteVal = (byteVal shl 1) or bits[i + b]
      }
      out.write(byteVal)
      i += 8
    }

    var padToggle = true
    while (out.size() < spec.dataCodewords) {
      out.write(if (padToggle) 0xEC else 0x11)
      padToggle = !padToggle
    }
    return out.toByteArray()
  }

  private fun addEccAndInterleave(data: ByteArray, spec: VersionSpec): ByteArray {
    val genTail = rsGeneratorTail(spec.ecPerBlock)
    val blocksData = ArrayList<ByteArray>()
    val blocksEcc = ArrayList<ByteArray>()

    var offset = 0
    repeat(spec.g1Blocks) {
      val blk = data.copyOfRange(offset, offset + spec.g1Data)
      offset += spec.g1Data
      blocksData.add(blk)
      blocksEcc.add(rsComputeRemainder(blk, genTail))
    }
    repeat(spec.g2Blocks) {
      val blk = data.copyOfRange(offset, offset + spec.g2Data)
      offset += spec.g2Data
      blocksData.add(blk)
      blocksEcc.add(rsComputeRemainder(blk, genTail))
    }

    val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
    val result = ByteArrayOutputStream(spec.totalCodewords)
    for (i in 0 until maxDataLen) {
      for (blk in blocksData) {
        if (i < blk.size) result.write(blk[i].toInt() and 0xFF)
      }
    }
    for (i in 0 until spec.ecPerBlock) {
      for (ecc in blocksEcc) {
        result.write(ecc[i].toInt() and 0xFF)
      }
    }
    return result.toByteArray()
  }

  private fun rsGeneratorTail(degree: Int): IntArray {
    val poly = IntArray(degree + 1)
    poly[0] = 1
    for (i in 0 until degree) {
      val root = gfExp[i]
      for (j in i + 1 downTo 1) {
        poly[j] = poly[j] xor gfMul(poly[j - 1], root)
      }
    }
    return poly.copyOfRange(1, degree + 1)
  }

  private fun rsComputeRemainder(data: ByteArray, genTail: IntArray): ByteArray {
    val ecLen = genTail.size
    val rem = IntArray(ecLen)
    for (b in data) {
      val factor = (b.toInt() and 0xFF) xor rem[0]
      for (j in 0 until ecLen - 1) rem[j] = rem[j + 1]
      rem[ecLen - 1] = 0
      for (j in 0 until ecLen) {
        rem[j] = rem[j] xor gfMul(genTail[j], factor)
      }
    }
    return ByteArray(ecLen) { rem[it].toByte() }
  }

  private fun drawFunctionPatterns(
    spec: VersionSpec,
    modules: Array<BooleanArray>,
    isFunction: Array<BooleanArray>
  ) {
    val size = spec.size

    fun setFunc(x: Int, y: Int, dark: Boolean) {
      if (x in 0 until size && y in 0 until size) {
        modules[y][x] = dark
        isFunction[y][x] = true
      }
    }

    // Timing patterns
    for (i in 0 until size) {
      setFunc(6, i, i % 2 == 0)
      setFunc(i, 6, i % 2 == 0)
    }

    // Finder patterns + separators
    fun drawFinder(cx: Int, cy: Int) {
      for (dy in -4..4) {
        for (dx in -4..4) {
          val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
          setFunc(cx + dx, cy + dy, dist != 2 && dist != 4)
        }
      }
    }
    drawFinder(3, 3)
    drawFinder(size - 4, 3)
    drawFinder(3, size - 4)

    // Alignment patterns
    val coords = spec.alignCoords
    for (i in coords.indices) {
      for (j in coords.indices) {
        val isCorner = (i == 0 && j == 0) ||
          (i == 0 && j == coords.lastIndex) ||
          (i == coords.lastIndex && j == 0)
        if (isCorner) continue
        val cx = coords[i]
        val cy = coords[j]
        for (dy in -2..2) {
          for (dx in -2..2) {
            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
            setFunc(cx + dx, cy + dy, dist != 1)
          }
        }
      }
    }

    // Reserve format bits (actual mask bits written later)
    drawFormatBits(modules, isFunction, 0)

    // Version info for Version >= 7
    if (spec.version >= 7) {
      var rem = spec.version
      repeat(12) {
        rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
      }
      val bits = (spec.version shl 12) or rem
      for (i in 0 until 18) {
        val bit = ((bits ushr i) and 1) != 0
        val a = size - 11 + (i % 3)
        val b = i / 3
        setFunc(a, b, bit)
        setFunc(b, a, bit)
      }
    }
  }

  private fun drawFormatBits(
    modules: Array<BooleanArray>,
    isFunction: Array<BooleanArray>,
    mask: Int
  ) {
    val size = modules.size
    val data = (1 shl 3) or mask // ECC Level L = 01
    var rem = data
    repeat(10) {
      rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
    }
    val bits = ((data shl 10) or rem) xor 0x5412

    fun setFunc(x: Int, y: Int, dark: Boolean) {
      modules[y][x] = dark
      isFunction[y][x] = true
    }

    for (i in 0..5) setFunc(8, i, ((bits ushr i) and 1) != 0)
    setFunc(8, 7, ((bits ushr 6) and 1) != 0)
    setFunc(8, 8, ((bits ushr 7) and 1) != 0)
    setFunc(7, 8, ((bits ushr 8) and 1) != 0)
    for (i in 9..14) setFunc(14 - i, 8, ((bits ushr i) and 1) != 0)

    for (i in 0..7) setFunc(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
    for (i in 8..14) setFunc(8, size - 15 + i, ((bits ushr i) and 1) != 0)
    setFunc(8, size - 8, true) // Dark module
  }

  private fun drawCodewords(
    codewords: ByteArray,
    modules: Array<BooleanArray>,
    isFunction: Array<BooleanArray>
  ) {
    val size = modules.size
    var bitIndex = 0
    val totalBits = codewords.size * 8

    var right = size - 1
    while (right >= 1) {
      if (right == 6) right = 5
      val upward = ((right + 1) and 2) == 0
      for (vert in 0 until size) {
        val y = if (upward) size - 1 - vert else vert
        for (j in 0 until 2) {
          val x = right - j
          if (!isFunction[y][x] && bitIndex < totalBits) {
            val byteVal = codewords[bitIndex ushr 3].toInt() and 0xFF
            val dark = ((byteVal ushr (7 - (bitIndex and 7))) and 1) != 0
            modules[y][x] = dark
            bitIndex++
          }
        }
      }
      right -= 2
    }
  }

  private fun applyMask(
    modules: Array<BooleanArray>,
    isFunction: Array<BooleanArray>,
    mask: Int
  ) {
    val size = modules.size
    for (y in 0 until size) {
      for (x in 0 until size) {
        if (isFunction[y][x]) continue
        val invert = when (mask) {
          0 -> (x + y) % 2 == 0
          1 -> y % 2 == 0
          2 -> x % 3 == 0
          3 -> (x + y) % 3 == 0
          4 -> (x / 3 + y / 2) % 2 == 0
          5 -> (x * y) % 2 + (x * y) % 3 == 0
          6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
          7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
          else -> false
        }
        if (invert) modules[y][x] = !modules[y][x]
      }
    }
  }

  private fun computePenalty(m: Array<BooleanArray>): Int {
    val size = m.size
    var score = 0

    // Rule 1: runs of 5+ same color in rows and columns
    for (y in 0 until size) {
      var runColor = m[y][0]
      var runLen = 1
      for (x in 1 until size) {
        if (m[y][x] == runColor) {
          runLen++
          if (runLen == 5) score += 3 else if (runLen > 5) score += 1
        } else {
          runColor = m[y][x]
          runLen = 1
        }
      }
    }
    for (x in 0 until size) {
      var runColor = m[0][x]
      var runLen = 1
      for (y in 1 until size) {
        if (m[y][x] == runColor) {
          runLen++
          if (runLen == 5) score += 3 else if (runLen > 5) score += 1
        } else {
          runColor = m[y][x]
          runLen = 1
        }
      }
    }

    // Rule 2: 2x2 blocks of same color
    for (y in 0 until size - 1) {
      for (x in 0 until size - 1) {
        val c = m[y][x]
        if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) {
          score += 3
        }
      }
    }

    // Rule 4: dark module balance
    var darkCount = 0
    for (y in 0 until size) {
      for (x in 0 until size) {
        if (m[y][x]) darkCount++
      }
    }
    val total = size * size
    val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
    score += k * 10

    return score
  }
}

@Composable
fun AirMailQrCodeImage(
  content: String,
  modifier: Modifier = Modifier,
  darkColor: Color = Color.Black,
  lightColor: Color = Color.White
) {
  val matrix = remember(content) { AirMailQrEncoder.encode(content) }
  Box(
    modifier = modifier
      .aspectRatio(1f)
      .clip(RoundedCornerShape(18.dp))
      .background(lightColor)
      .padding(14.dp)
  ) {
    if (matrix != null) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val n = matrix.size
        val quiet = 2
        val totalCells = n + quiet * 2
        val cellSize = minOf(size.width, size.height) / totalCells.toFloat()
        val offsetX = (size.width - cellSize * totalCells) / 2f
        val offsetY = (size.height - cellSize * totalCells) / 2f

        for (y in 0 until n) {
          val row = matrix[y]
          for (x in 0 until n) {
            if (row[x]) {
              drawRect(
                color = darkColor,
                topLeft = Offset(
                  offsetX + (x + quiet) * cellSize,
                  offsetY + (y + quiet) * cellSize
                ),
                size = Size(cellSize + 0.5f, cellSize + 0.5f)
              )
            }
          }
        }
      }
    }
  }
}
