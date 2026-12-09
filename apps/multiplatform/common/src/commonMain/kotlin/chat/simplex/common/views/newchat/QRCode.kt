package chat.simplex.common.views.newchat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boofcv.alg.fiducial.qrcode.QrCode
import boofcv.alg.fiducial.qrcode.QrCodeEncoder
import boofcv.alg.fiducial.qrcode.QrCodeGeneratorImage
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import kotlinx.coroutines.launch

enum class LiquidQRCodeMode {
  SHARE,
  VERIFICATION
}

@Immutable
private data class LiquidQrPalette(
  val plateBg: Color,
  val plateBorder: Color,
  val moduleInk: Color,
  val finderOuter: Color,
  val finderInner: Color,
  val badgeBg: Color,
  val badgeInk: Color,
  val frameTint: Color
)

@Composable
private fun rememberLiquidQrPalette(
  tintOverride: Color?,
  mode: LiquidQRCodeMode
): LiquidQrPalette {
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
  val hasLiveBackdrop = LocalChatBackdrop.current != null && LiquidCapsuleConfig.isLiquidCapsuleSupported

  return remember(isLight, primary, dynamic, tintOverride, mode, hasLiveBackdrop) {
    val style = dynamic?.styleHint

    // Подложка самого QR всегда светлая и высококонтрастная для мгновенного сканирования при любом освещении
    val plateBg = when {
      dynamic == null -> Color.White
      style == DynamicColorStyleHint.NEUTRAL -> Color(0xFFFCFCFD)
      style == DynamicColorStyleHint.SOFT -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.14f else 0.08f)
      style == DynamicColorStyleHint.BRIGHT -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.18f else 0.10f)
      else -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.12f else 0.06f)
    }

    val rawPrimary = tintOverride ?: dynamic?.primary ?: primary
    val rawTertiary = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary

    val deepInk = when (style) {
      DynamicColorStyleHint.NEUTRAL -> Color(0xFF1A1C1E)
      DynamicColorStyleHint.SOFT -> ensureQrInkContrast(rawPrimary, saturationBias = 0.42f)
      DynamicColorStyleHint.BRIGHT -> ensureQrInkContrast(rawPrimary, saturationBias = 0.58f)
      DynamicColorStyleHint.BOLD -> ensureQrInkContrast(rawPrimary, saturationBias = 0.62f)
      null -> ensureQrInkContrast(rawPrimary, saturationBias = 0.50f)
    }

    val finderOuter = deepInk
    val finderInner = if (rawTertiary != null) {
      // В режиме Bold внутренние «зрачки» маркеров подхватывают контрастный tertiary (например, розовый/ягодный в бирюзовой теме)
      ensureQrInkContrast(rawTertiary, saturationBias = 0.68f)
    } else {
      deepInk
    }

    val plateBorder = if (rawTertiary != null) {
      lerp(primary, rawTertiary, 0.35f).copy(alpha = 0.24f)
    } else {
      primary.copy(alpha = 0.16f)
    }

    val frameBase = if (dynamic != null) {
      if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
    } else {
      if (isLight) Color(0xFFF3FAFF) else Color(0xFF0A141C)
    }

    val frameMix = when (style) {
      DynamicColorStyleHint.NEUTRAL -> 0.04f
      DynamicColorStyleHint.SOFT -> 0.12f
      DynamicColorStyleHint.BRIGHT -> 0.18f
      DynamicColorStyleHint.BOLD -> 0.16f
      null -> if (isLight) 0.10f else 0.16f
    }

    val frameAccent = if (mode == LiquidQRCodeMode.VERIFICATION && rawTertiary != null) {
      lerp(primary, rawTertiary, 0.25f)
    } else {
      dynamic?.primaryContainer ?: primary
    }

    val frameTint = lerp(frameBase, if (isLight) frameAccent else primary, frameMix)
      .copy(alpha = if (hasLiveBackdrop) (if (isLight) 0.30f else 0.36f) else 0.96f)

    LiquidQrPalette(
      plateBg = plateBg,
      plateBorder = plateBorder,
      moduleInk = deepInk,
      finderOuter = finderOuter,
      finderInner = finderInner,
      badgeBg = plateBg,
      badgeInk = finderInner,
      frameTint = frameTint
    )
  }
}

private fun ensureQrInkContrast(color: Color, saturationBias: Float): Color {
  val darkAnchor = Color(0xFF0A1016)
  var candidate = lerp(darkAnchor, color, saturationBias.coerceIn(0.20f, 0.72f))
  // Гарантируем яркость <= 0.13 (контрастность > 7.5:1 на светлой подложке)
  var steps = 0
  while (candidate.luminance() > 0.13f && steps < 6) {
    candidate = lerp(candidate, darkAnchor, 0.32f)
    steps++
  }
  return candidate.copy(alpha = 1f)
}

private class QrMatrixData(
  val size: Int,
  val modules: BooleanArray
) {
  fun isDark(col: Int, row: Int): Boolean {
    if (col < 0 || row < 0 || col >= size || row >= size) return false
    return modules[row * size + col]
  }
}

private fun encodeQrMatrix(content: String, errorLevel: QrCode.ErrorLevel): QrMatrixData? {
  if (content.isEmpty()) return null
  return runCatching {
    val qrCode = QrCodeEncoder().addAutomatic(content).setError(errorLevel).fixate()
    val numModules = QrCode.totalModules(qrCode.version)
    val scale = 2
    val renderer = QrCodeGeneratorImage(scale)
    renderer.borderModule = 0
    renderer.render(qrCode)
    val gray = renderer.gray
    val modules = BooleanArray(numModules * numModules)
    val maxX = (gray.width - 1).coerceAtLeast(0)
    val maxY = (gray.height - 1).coerceAtLeast(0)
    for (row in 0 until numModules) {
      val py = (row * scale + scale / 2).coerceIn(0, maxY)
      for (col in 0 until numModules) {
        val px = (col * scale + scale / 2).coerceIn(0, maxX)
        modules[row * numModules + col] = gray.get(px, py) < 128
      }
    }
    QrMatrixData(numModules, modules)
  }.getOrNull()
}

private fun isInFinderPattern(col: Int, row: Int, size: Int): Boolean {
  val topLeft = col < 7 && row < 7
  val topRight = col >= size - 7 && row < 7
  val bottomLeft = col < 7 && row >= size - 7
  return topLeft || topRight || bottomLeft
}

private fun DrawScope.drawLiquidFinderPattern(
  originX: Float,
  originY: Float,
  modulePx: Float,
  outerColor: Color,
  innerColor: Color
) {
  val outerSize = modulePx * 7f
  val strokeWidth = modulePx
  val halfStroke = strokeWidth * 0.5f

  // Внешний суперэллипс-ободок (7x7)
  drawRoundRect(
    color = outerColor,
    topLeft = Offset(originX + halfStroke, originY + halfStroke),
    size = Size(outerSize - strokeWidth, outerSize - strokeWidth),
    cornerRadius = CornerRadius(modulePx * 2.15f, modulePx * 2.15f),
    style = Stroke(width = strokeWidth)
  )

  // Внутренняя капсула-зрачок (3x3)
  val innerSize = modulePx * 3f
  val innerOffset = modulePx * 2f
  drawRoundRect(
    color = innerColor,
    topLeft = Offset(originX + innerOffset, originY + innerOffset),
    size = Size(innerSize, innerSize),
    cornerRadius = CornerRadius(modulePx * 1.15f, modulePx * 1.15f)
  )
}

@Composable
fun LiquidQRCode(
  content: String,
  mode: LiquidQRCodeMode,
  modifier: Modifier = Modifier,
  size: Dp = 244.dp,
  errorLevel: QrCode.ErrorLevel = if (mode == LiquidQRCodeMode.VERIFICATION || content.length >= 200) {
    QrCode.ErrorLevel.L
  } else {
    QrCode.ErrorLevel.M
  },
  withCenterBadge: Boolean = mode == LiquidQRCodeMode.SHARE,
  tintOverride: Color? = null,
  showStyleToggle: Boolean = true,
  classicFallbackBitmap: ImageBitmap? = null,
  onClick: (() -> Unit)? = null
) {
  var qrStyle by rememberSaveable(mode) { mutableStateOf(QrDesignStyle.MODERN) }
  val palette = rememberLiquidQrPalette(tintOverride = tintOverride, mode = mode)
  val matrix = remember(content, errorLevel) { encodeQrMatrix(content, errorLevel) }
  val fixedQRCode = LocalFixedQRCode.current
  val canShowBadge = withCenterBadge &&
    mode == LiquidQRCodeMode.SHARE &&
    errorLevel != QrCode.ErrorLevel.L &&
    (matrix?.size ?: 99) <= 37

  val classicBitmap = remember(content, errorLevel, palette.moduleInk, fixedQRCode, classicFallbackBitmap, withCenterBadge) {
    classicFallbackBitmap ?: run {
      val base = (fixedQRCode ?: qrCodeBitmap(content, 1024, errorLevel))
        .replaceColor(Color.Black.toArgb(), palette.moduleInk.toArgb())
      if (withCenterBadge && mode == LiquidQRCodeMode.SHARE) {
        val logoSize = if (errorLevel == QrCode.ErrorLevel.M) 0.20f else 0.15f
        base.addLogo(logoSize)
      } else {
        base
      }
    }
  }

  val frameShape = remember { RoundedCornerShape(30.dp) }
  val plateShape = remember { RoundedCornerShape(22.dp) }
  val pressInteraction = remember { MutableInteractionSource() }

  Column(
    modifier = modifier,
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    LiquidGlassSurface(
      modifier = Modifier
        .size(size)
        .then(
          if (onClick != null) {
            Modifier
              .expressivePress(pressInteraction, targetScale = 0.965f)
              .clickable(
                interactionSource = pressInteraction,
                indication = LocalIndication.current
              ) {
                RichHaptics.perform(HapticPattern.CLICK)
                onClick()
              }
          } else {
            Modifier
          }
        ),
      shape = frameShape,
      cornerRadius = 30.dp,
      blurRadius = 7.dp,
      tintColor = palette.frameTint,
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .padding(10.dp)
          .clip(plateShape)
          .background(palette.plateBg)
          .border(width = 1.dp, color = palette.plateBorder, shape = plateShape)
          .padding(12.dp),
        contentAlignment = Alignment.Center
      ) {
        if (qrStyle == QrDesignStyle.MODERN && fixedQRCode == null && matrix != null) {
          Canvas(modifier = Modifier.fillMaxSize()) {
            val n = matrix.size
            val canvasSide = minOf(this.size.width, this.size.height)
            val modulePx = canvasSide / n.toFloat()
            val offsetX = (this.size.width - canvasSide) * 0.5f
            val offsetY = (this.size.height - canvasSide) * 0.5f

            val centerModule = n * 0.5f
            val badgeRadiusModules = if (canShowBadge) n * 0.115f else 0f

            // 1. Жидкие модули данных: соседи плавно срастаются в капсулы, одиночные — кружки
            val inset = modulePx * 0.08f
            val pillSize = modulePx - inset * 2f
            val pillRadius = CornerRadius(pillSize * 0.48f, pillSize * 0.48f)

            for (row in 0 until n) {
              for (col in 0 until n) {
                if (!matrix.isDark(col, row)) continue
                if (isInFinderPattern(col, row, n)) continue
                if (canShowBadge) {
                  val dx = (col + 0.5f) - centerModule
                  val dy = (row + 0.5f) - centerModule
                  if (dx * dx + dy * dy < badgeRadiusModules * badgeRadiusModules) continue
                }

                val left = offsetX + col * modulePx
                val top = offsetY + row * modulePx

                drawRoundRect(
                  color = palette.moduleInk,
                  topLeft = Offset(left + inset, top + inset),
                  size = Size(pillSize, pillSize),
                  cornerRadius = pillRadius
                )

                // Горизонтальный мост к правому соседу
                if (col + 1 < n && matrix.isDark(col + 1, row) && !isInFinderPattern(col + 1, row, n)) {
                  drawRect(
                    color = palette.moduleInk,
                    topLeft = Offset(left + modulePx * 0.5f, top + inset),
                    size = Size(modulePx, pillSize)
                  )
                }

                // Вертикальный мост к нижнему соседу
                if (row + 1 < n && matrix.isDark(col, row + 1) && !isInFinderPattern(col, row + 1, n)) {
                  drawRect(
                    color = palette.moduleInk,
                    topLeft = Offset(left + inset, top + modulePx * 0.5f),
                    size = Size(pillSize, modulePx)
                  )
                }
              }
            }

            // 2. Три угловых маркера в стиле Liquid Capsule (двухцветные в режиме Bold)
            drawLiquidFinderPattern(offsetX, offsetY, modulePx, palette.finderOuter, palette.finderInner)
            drawLiquidFinderPattern(offsetX + (n - 7) * modulePx, offsetY, modulePx, palette.finderOuter, palette.finderInner)
            drawLiquidFinderPattern(offsetX, offsetY + (n - 7) * modulePx, modulePx, palette.finderOuter, palette.finderInner)

            // 3. Минималистичный центральный знак (только для коротких Share QR)
            if (canShowBadge) {
              val badgePx = canvasSide * 0.19f
              val bx = (this.size.width - badgePx) * 0.5f
              val by = (this.size.height - badgePx) * 0.5f
              val cr = badgePx * 0.34f
              drawRoundRect(
                color = palette.badgeBg,
                topLeft = Offset(bx, by),
                size = Size(badgePx, badgePx),
                cornerRadius = CornerRadius(cr, cr)
              )
              drawRoundRect(
                color = palette.finderOuter.copy(alpha = 0.22f),
                topLeft = Offset(bx, by),
                size = Size(badgePx, badgePx),
                cornerRadius = CornerRadius(cr, cr),
                style = Stroke(width = 1.25.dp.toPx())
              )
              // Лаконичный ромб/капсула SimpleX в центре
              val cx = this.size.width * 0.5f
              val cy = this.size.height * 0.5f
              val r = badgePx * 0.23f
              val stroke = badgePx * 0.13f
              drawLine(
                color = palette.finderOuter,
                start = Offset(cx - r, cy - r),
                end = Offset(cx + r, cy + r),
                strokeWidth = stroke,
                cap = StrokeCap.Round
              )
              drawLine(
                color = palette.badgeInk,
                start = Offset(cx + r, cy - r),
                end = Offset(cx - r, cy + r),
                strokeWidth = stroke,
                cap = StrokeCap.Round
              )
            }
          }
        } else {
          Image(
            bitmap = classicBitmap,
            contentDescription = null,
            modifier = Modifier.fillMaxSize()
          )
        }
      }
    }

    if (showStyleToggle) {
      Spacer(Modifier.height(12.dp))
      LiquidQrStyleSwitcher(
        selectedStyle = qrStyle,
        onSelectStyle = { next ->
          if (qrStyle != next) {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            qrStyle = next
          }
        }
      )
    }
  }
}

@Composable
private fun LiquidQrStyleSwitcher(
  selectedStyle: QrDesignStyle,
  onSelectStyle: (QrDesignStyle) -> Unit
) {
  val pillShape = RoundedCornerShape(percent = 50)
  val modernLabel = if (LiquidCapsuleConfig.isLiquidCapsuleSupported) "Liquid" else "Modern"

  LiquidGlassSurface(
    shape = pillShape,
    cornerRadius = 20.dp,
    blurRadius = 6.dp
  ) {
    Row(
      modifier = Modifier.padding(4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      QrStyleChip(
        text = modernLabel,
        selected = selectedStyle == QrDesignStyle.MODERN,
        onClick = { onSelectStyle(QrDesignStyle.MODERN) }
      )
      QrStyleChip(
        text = "Classic",
        selected = selectedStyle == QrDesignStyle.CLASSIC,
        onClick = { onSelectStyle(QrDesignStyle.CLASSIC) }
      )
    }
  }
}

@Composable
private fun QrStyleChip(
  text: String,
  selected: Boolean,
  onClick: () -> Unit
) {
  val primaryColor = MaterialTheme.colors.primary
  val onSurfaceColor = MaterialTheme.colors.onSurface
  val interaction = remember { MutableInteractionSource() }

  val bgColor by animateColorAsState(
    targetValue = if (selected) primaryColor else Color.Transparent,
    animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f)
  )
  val textColor by animateColorAsState(
    targetValue = if (selected) MaterialTheme.colors.onPrimary else onSurfaceColor.copy(alpha = 0.72f),
    animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f)
  )

  Box(
    modifier = Modifier
      .expressivePress(interaction, targetScale = 0.93f)
      .clip(CircleShape)
      .background(bgColor)
      .then(
        if (selected) Modifier.border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape)
        else Modifier
      )
      .clickable(
        interactionSource = interaction,
        indication = LocalIndication.current,
        onClick = onClick
      )
  ) {
    Text(
      text = text,
      fontSize = 12.5.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      color = textColor,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    )
  }
}

@Composable
fun SimpleXCreatedLinkQRCode(
  connLink: CreatedConnLink,
  short: Boolean,
  modifier: Modifier = Modifier,
  padding: PaddingValues = PaddingValues(horizontal = DEFAULT_PADDING * 2f, vertical = DEFAULT_PADDING_HALF),
  tintColor: Color = Color(0xff062d56),
  withLogo: Boolean = true,
  onShare: (() -> Unit)? = null,
) {
  QRCode(
    connLink.simplexChatUri(short),
    small = short && connLink.connShortLink != null,
    modifier,
    padding,
    tintColor,
    withLogo,
    onShare,
  )
}

@Composable
fun SimpleXLinkQRCode(
  connReq: String,
  modifier: Modifier = Modifier,
  padding: PaddingValues = PaddingValues(horizontal = DEFAULT_PADDING * 2f, vertical = DEFAULT_PADDING_HALF),
  tintColor: Color = Color(0xff062d56),
  withLogo: Boolean = true,
  onShare: (() -> Unit)? = null,
) {
  QRCode(
    simplexChatLink(connReq),
    small = connReq.count() < 200,
    modifier,
    padding,
    tintColor,
    withLogo,
    onShare,
  )
}

val LocalFixedQRCode = staticCompositionLocalOf<ImageBitmap?> { null }

private val DEFAULT_QR_TINT = Color(0xff062d56)

@Composable
fun QRCode(
  connReq: String,
  small: Boolean = false,
  modifier: Modifier = Modifier,
  padding: PaddingValues = PaddingValues(horizontal = DEFAULT_PADDING * 2f, vertical = DEFAULT_PADDING_HALF),
  tintColor: Color = DEFAULT_QR_TINT,
  withLogo: Boolean = true,
  onShare: (() -> Unit)? = null,
) {
  val scope = rememberCoroutineScope()
  val qrSize = if (small) 224.dp else 264.dp
  val errorLevel = if (small) QrCode.ErrorLevel.M else QrCode.ErrorLevel.L
  val logoSize = if (small) 0.20f else 0.15f

  // Если передан стандартный синий SimpleX — отдаём управление нашей динамической палитре (Neutral/Soft/Bright/Bold)
  val effectiveOverride = if (tintColor == DEFAULT_QR_TINT) null else tintColor
  val palette = rememberLiquidQrPalette(tintOverride = effectiveOverride, mode = LiquidQRCodeMode.SHARE)

  val fixedQRCode = LocalFixedQRCode.current
  val shareBitmap = remember(connReq, errorLevel, palette.moduleInk, withLogo, fixedQRCode) {
    (fixedQRCode ?: qrCodeBitmap(connReq, 1024, errorLevel))
      .replaceColor(Color.Black.toArgb(), palette.moduleInk.toArgb())
      .let { if (withLogo) it.addLogo(logoSize) else it }
  }

  val shareAction: () -> Unit = {
    scope.launch {
      val file = saveTempImageUncompressed(shareBitmap, true)
      if (file != null) {
        shareFile("", CryptoFile.plain(file.absolutePath))
        onShare?.invoke()
      }
    }
  }

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(padding),
    contentAlignment = Alignment.Center
  ) {
    LiquidQRCode(
      content = connReq,
      mode = LiquidQRCodeMode.SHARE,
      modifier = modifier,
      size = qrSize,
      errorLevel = errorLevel,
      withCenterBadge = withLogo,
      tintOverride = effectiveOverride,
      showStyleToggle = true,
      classicFallbackBitmap = shareBitmap,
      onClick = shareAction
    )
  }
}

fun qrCodeBitmap(content: String, size: Int = 1024, errorLevel: QrCode.ErrorLevel): ImageBitmap {
  val qrCode = QrCodeEncoder().addAutomatic(content).setError(errorLevel).fixate()
  val numModules = QrCode.totalModules(qrCode.version)
  val borderModule = if (CurrentColors.value.colors.isLight) 0 else 1
  val pixelsPerModule = size / (numModules + 2 * borderModule)
  val renderer = QrCodeGeneratorImage(pixelsPerModule + 1)
  renderer.borderModule = borderModule
  renderer.render(qrCode)
  return renderer.gray.toImageBitmap().scale(size, size)
}

expect fun ImageBitmap.replaceColor(from: Int, to: Int): ImageBitmap

@Preview
@Composable
fun PreviewQRCode() {
  SimpleXTheme {
    QRCode(connReq = "https://smp6.simplex.im/a#lrdvu2d8A1GumSmoKb2krQmtKhWXq-tyGpHuM7aMwsw", small = true)
  }
}
