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
data class LiquidQrPalette(
  val frameBg: Color,
  val frameBorderBrush: Brush,
  val frameSheenBrush: Brush,
  val plateBg: Color,
  val plateBorder: Color,
  val moduleInk: Color,
  val finderOuter: Color,
  val finderInner: Color,
  val badgeBg: Color,
  val badgeInk: Color,
  val switcherBg: Color,
  val switcherBorder: Color
)

@Composable
fun rememberLiquidQrPalette(
  tintOverride: Color? = null,
  mode: LiquidQRCodeMode = LiquidQRCodeMode.SHARE
): LiquidQrPalette {
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val surface = MaterialTheme.colors.surface
  val dynamic = LocalFlexDynamicPalette.current
  val isLiquidSupported = LiquidCapsuleConfig.isLiquidCapsuleSupported

  return remember(isLight, primary, surface, dynamic, tintOverride, mode, isLiquidSupported) {
    val style = dynamic?.styleHint
    val rawPrimary = tintOverride ?: dynamic?.primary ?: primary
    val rawTertiary = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary
    val accentPair = rawTertiary ?: primary

    // Почти чистый белый фон внутри подложки — максимальный контраст в Y-канале камеры даже под бликами экрана
    val plateBg = when {
      dynamic == null -> Color.White
      style == DynamicColorStyleHint.NEUTRAL -> Color(0xFFFEFEFF)
      style == DynamicColorStyleHint.SOFT -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.08f else 0.05f)
      style == DynamicColorStyleHint.BRIGHT -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.10f else 0.06f)
      else -> lerp(Color.White, dynamic.primaryContainer, if (isLight) 0.07f else 0.04f)
    }

    val deepInk = when (style) {
      DynamicColorStyleHint.NEUTRAL -> Color(0xFF101316)
      DynamicColorStyleHint.SOFT -> ensureQrInkContrast(rawPrimary, saturationBias = 0.36f)
      DynamicColorStyleHint.BRIGHT -> ensureQrInkContrast(rawPrimary, saturationBias = 0.48f)
      DynamicColorStyleHint.BOLD -> ensureQrInkContrast(rawPrimary, saturationBias = 0.50f)
      null -> ensureQrInkContrast(rawPrimary, saturationBias = 0.42f)
    }

    val finderOuter = deepInk
    val finderInner = if (rawTertiary != null) {
      ensureQrInkContrast(rawTertiary, saturationBias = 0.56f)
    } else {
      deepInk
    }

    // Внешняя капсула (Liquid Capsule + M3 Expressive Tonal Container)
    val frameBase = when {
      dynamic != null && isLight -> dynamic.surfaceContainer
      dynamic != null -> dynamic.surfaceContainerHigh
      isLight -> lerp(Color(0xFFF3FAFF), primary, 0.10f)
      else -> lerp(surface, primary, 0.16f)
    }
    val frameMix = when (style) {
      DynamicColorStyleHint.NEUTRAL -> 0.03f
      DynamicColorStyleHint.SOFT -> 0.14f
      DynamicColorStyleHint.BRIGHT -> 0.22f
      DynamicColorStyleHint.BOLD -> 0.20f
      null -> 0.12f
    }
    val frameAccent = if (mode == LiquidQRCodeMode.VERIFICATION && dynamic != null && rawTertiary != null) {
      lerp(dynamic.primaryContainer, dynamic.tertiaryContainer, 0.35f)
    } else {
      dynamic?.primaryContainer ?: primary
    }
    val frameBg = lerp(frameBase, if (isLight) frameAccent else primary, frameMix)
      .copy(alpha = if (isLiquidSupported) (if (isLight) 0.88f else 0.84f) else 1f)

    val frameBorderBrush = Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = if (isLiquidSupported) 0.90f else 0.55f),
          primary.copy(alpha = 0.28f),
          accentPair.copy(alpha = 0.36f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = if (isLiquidSupported) 0.34f else 0.16f),
          primary.copy(alpha = 0.32f),
          accentPair.copy(alpha = 0.34f)
        )
      }
    )

    val frameSheenBrush = if (isLiquidSupported) {
      Brush.verticalGradient(
        colors = if (isLight) {
          listOf(
            Color.White.copy(alpha = 0.42f),
            Color.Transparent,
            accentPair.copy(alpha = 0.10f)
          )
        } else {
          listOf(
            Color.White.copy(alpha = 0.12f),
            Color.Transparent,
            accentPair.copy(alpha = 0.12f)
          )
        }
      )
    } else {
      Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
    }

    // Очень мягкая рамка вокруг Quiet Zone, чтобы детектор контуров не склеивал её с QR
    val plateBorder = if (rawTertiary != null) {
      lerp(primary, rawTertiary, 0.40f).copy(alpha = 0.16f)
    } else {
      primary.copy(alpha = 0.12f)
    }

    val switcherBg = when {
      dynamic != null -> dynamic.surfaceContainerHigh.copy(alpha = if (isLiquidSupported) 0.86f else 1f)
      isLight -> lerp(Color.White, primary, 0.10f)
      else -> lerp(surface, primary, 0.16f)
    }
    val switcherBorder = (dynamic?.outlineVariant ?: primary).copy(alpha = if (isLight) 0.38f else 0.30f)

    LiquidQrPalette(
      frameBg = frameBg,
      frameBorderBrush = frameBorderBrush,
      frameSheenBrush = frameSheenBrush,
      plateBg = plateBg,
      plateBorder = plateBorder,
      moduleInk = deepInk,
      finderOuter = finderOuter,
      finderInner = finderInner,
      badgeBg = plateBg,
      badgeInk = finderInner,
      switcherBg = switcherBg,
      switcherBorder = switcherBorder
    )
  }
}

private fun ensureQrInkContrast(color: Color, saturationBias: Float): Color {
  val darkAnchor = Color(0xFF070B0F)
  var candidate = lerp(darkAnchor, color, saturationBias.coerceIn(0.18f, 0.58f))
  // Линейная яркость <= 0.045 (~58/255 в sRGB Y-канале): цветной для глаз, но контрастный > 13:1 для камеры
  var steps = 0
  while (candidate.luminance() > 0.045f && steps < 8) {
    candidate = lerp(candidate, darkAnchor, 0.30f)
    steps++
  }
  return candidate.copy(alpha = 1f)
}

class QrMatrixData(
  val size: Int,
  val modules: BooleanArray
) {
  fun isDark(col: Int, row: Int): Boolean {
    if (col < 0 || row < 0 || col >= size || row >= size) return false
    return modules[row * size + col]
  }
}

fun encodeQrMatrix(content: String, errorLevel: QrCode.ErrorLevel): QrMatrixData? {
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

  // Скруглённый квадрат M3 Expressive: >60% прямых граней сохранены, чтобы BoofCV и любые сканеры мгновенно ловили 4 угла
  drawRoundRect(
    color = outerColor,
    topLeft = Offset(originX + halfStroke, originY + halfStroke),
    size = Size(outerSize - strokeWidth, outerSize - strokeWidth),
    cornerRadius = CornerRadius(modulePx * 0.90f, modulePx * 0.90f),
    style = Stroke(width = strokeWidth)
  )

  // Внутренний выразительный зрачок (3x3) с согласованным скруглением
  val innerSize = modulePx * 3f
  val innerOffset = modulePx * 2f
  drawRoundRect(
    color = innerColor,
    topLeft = Offset(originX + innerOffset, originY + innerOffset),
    size = Size(innerSize, innerSize),
    cornerRadius = CornerRadius(modulePx * 0.55f, modulePx * 0.55f)
  )
}

@Composable
fun LiquidExpressiveQrCanvas(
  matrixSize: Int,
  isDark: (col: Int, row: Int) -> Boolean,
  palette: LiquidQrPalette,
  showCenterBadge: Boolean,
  denseMode: Boolean = false,
  modifier: Modifier = Modifier
) {
  Canvas(modifier = modifier) {
    if (matrixSize <= 0) return@Canvas
    val n = matrixSize
    val canvasSide = minOf(size.width, size.height)
    val modulePx = canvasSide / n.toFloat()
    val offsetX = (size.width - canvasSide) * 0.5f
    val offsetY = (size.height - canvasSide) * 0.5f

    val centerModule = n * 0.5f
    val badgeRadiusModules = if (showCenterBadge) n * 0.092f else 0f

    // Плотные слитные «жидкие» модули: сохраняют мягкость, но чётко читаются даже с плотных экранов верификации
    val inset = modulePx * (if (denseMode) 0.015f else 0.025f)
    val pillSize = modulePx - inset * 2f
    val pillRadius = CornerRadius(
      pillSize * (if (denseMode) 0.34f else 0.42f),
      pillSize * (if (denseMode) 0.34f else 0.42f)
    )

    for (row in 0 until n) {
      for (col in 0 until n) {
        if (!isDark(col, row)) continue
        if (isInFinderPattern(col, row, n)) continue
        if (showCenterBadge) {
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

        if (col + 1 < n && isDark(col + 1, row) && !isInFinderPattern(col + 1, row, n)) {
          drawRect(
            color = palette.moduleInk,
            topLeft = Offset(left + modulePx * 0.5f, top + inset),
            size = Size(modulePx + 0.35f, pillSize)
          )
        }

        if (row + 1 < n && isDark(col, row + 1) && !isInFinderPattern(col, row + 1, n)) {
          drawRect(
            color = palette.moduleInk,
            topLeft = Offset(left + inset, top + modulePx * 0.5f),
            size = Size(pillSize, modulePx + 0.35f)
          )
        }
      }
    }

    // Три угловых маркера (в Bold — двухцветная пара primary + tertiary)
    drawLiquidFinderPattern(offsetX, offsetY, modulePx, palette.finderOuter, palette.finderInner)
    drawLiquidFinderPattern(offsetX + (n - 7) * modulePx, offsetY, modulePx, palette.finderOuter, palette.finderInner)
    drawLiquidFinderPattern(offsetX, offsetY + (n - 7) * modulePx, modulePx, palette.finderOuter, palette.finderInner)

    // Компактный центральный знак (только для коротких Share QR с коррекцией Q/H)
    if (showCenterBadge) {
      val badgePx = canvasSide * 0.16f
      val bx = (size.width - badgePx) * 0.5f
      val by = (size.height - badgePx) * 0.5f
      val cr = badgePx * 0.32f
      drawRoundRect(
        color = palette.badgeBg,
        topLeft = Offset(bx, by),
        size = Size(badgePx, badgePx),
        cornerRadius = CornerRadius(cr, cr)
      )
      drawRoundRect(
        color = palette.finderOuter.copy(alpha = 0.24f),
        topLeft = Offset(bx, by),
        size = Size(badgePx, badgePx),
        cornerRadius = CornerRadius(cr, cr),
        style = Stroke(width = 1.15.dp.toPx())
      )
      val cx = size.width * 0.5f
      val cy = size.height * 0.5f
      val r = badgePx * 0.22f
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
}

@Composable
fun ClassicQrCanvas(
  matrixSize: Int,
  isDark: (col: Int, row: Int) -> Boolean,
  inkColor: Color = Color.Black,
  modifier: Modifier = Modifier
) {
  Canvas(modifier = modifier) {
    if (matrixSize <= 0) return@Canvas
    val n = matrixSize
    val canvasSide = minOf(size.width, size.height)
    val modulePx = canvasSide / n.toFloat()
    val offsetX = (size.width - canvasSide) * 0.5f
    val offsetY = (size.height - canvasSide) * 0.5f
    val drawSize = modulePx + 0.5f

    for (row in 0 until n) {
      val top = offsetY + row * modulePx
      for (col in 0 until n) {
        if (!isDark(col, row)) continue
        drawRect(
          color = inkColor,
          topLeft = Offset(offsetX + col * modulePx, top),
          size = Size(drawSize, drawSize)
        )
      }
    }
  }
}

@Composable
fun LiquidQrFrameContainer(
  size: Dp,
  palette: LiquidQrPalette,
  isExpressive: Boolean = true,
  frameModifier: Modifier = Modifier,
  onClick: (() -> Unit)? = null,
  content: @Composable BoxScope.() -> Unit
) {
  val frameShape = remember(isExpressive) { RoundedCornerShape(if (isExpressive) 32.dp else 20.dp) }
  val plateShape = remember { RoundedCornerShape(22.dp) }
  val pressInteraction = remember { MutableInteractionSource() }

  val clickModifier = if (onClick != null) {
    Modifier
      .expressivePress(pressInteraction, targetScale = 0.96f)
      .clip(frameShape)
      .clickable(
        interactionSource = pressInteraction,
        indication = LocalIndication.current
      ) {
        RichHaptics.perform(HapticPattern.CLICK)
        onClick()
      }
  } else {
    Modifier.clip(frameShape)
  }

  if (isExpressive) {
    // Liquid Capsule + M3 Expressive без рекурсии GraphicsLayer и с чистой Quiet Zone (14.dp)
    Box(
      modifier = frameModifier
        .size(size)
        .then(clickModifier)
        .background(palette.frameBg)
        .background(palette.frameSheenBrush)
        .border(width = 1.dp, brush = palette.frameBorderBrush, shape = frameShape)
        .padding(9.dp),
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .clip(plateShape)
          .background(palette.plateBg)
          .border(width = 0.85.dp, color = palette.plateBorder, shape = plateShape)
          .padding(14.dp),
        contentAlignment = Alignment.Center,
        content = content
      )
    }
  } else {
    // Классическая белая карточка со стандартной Quiet Zone и строгим чёрным QR
    Box(
      modifier = frameModifier
        .size(size)
        .then(clickModifier)
        .background(Color.White)
        .border(width = 1.dp, color = Color.Black.copy(alpha = 0.12f), shape = frameShape)
        .padding(16.dp),
      contentAlignment = Alignment.Center,
      content = content
    )
  }
}

@Composable
fun LiquidQrStyleSwitcher(
  isExpressive: Boolean,
  palette: LiquidQrPalette,
  onSelectExpressive: (Boolean) -> Unit
) {
  val pillShape = RoundedCornerShape(percent = 50)
  val modernLabel = if (LiquidCapsuleConfig.isLiquidCapsuleSupported) "Liquid" else "Expressive"

  Box(
    modifier = Modifier
      .clip(pillShape)
      .background(palette.switcherBg)
      .border(0.85.dp, palette.switcherBorder, pillShape)
      .padding(4.dp)
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      QrStyleChip(
        text = modernLabel,
        selected = isExpressive,
        onClick = { onSelectExpressive(true) }
      )
      QrStyleChip(
        text = "Classic",
        selected = !isExpressive,
        onClick = { onSelectExpressive(false) }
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

  val bgColor by animateColorAsState(
    targetValue = if (selected) primaryColor else Color.Transparent,
    animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f)
  )
  val textColor by animateColorAsState(
    targetValue = if (selected) MaterialTheme.colors.onPrimary else onSurfaceColor.copy(alpha = 0.78f),
    animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f)
  )

  Box(
    modifier = Modifier
      .heightIn(min = 34.dp)
      .clip(CircleShape)
      .background(bgColor)
      .then(
        if (selected) Modifier.border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape)
        else Modifier
      )
      .clickable(onClick = onClick)
      .padding(horizontal = 18.dp, vertical = 7.dp),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = text,
      fontSize = 13.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      color = textColor
    )
  }
}

@Composable
fun LiquidQRCode(
  content: String,
  mode: LiquidQRCodeMode,
  modifier: Modifier = Modifier,
  size: Dp = 246.dp,
  errorLevel: QrCode.ErrorLevel = when {
    mode == LiquidQRCodeMode.VERIFICATION -> QrCode.ErrorLevel.L
    content.length < 180 -> QrCode.ErrorLevel.Q
    else -> QrCode.ErrorLevel.L
  },
  withCenterBadge: Boolean = mode == LiquidQRCodeMode.SHARE,
  tintOverride: Color? = null,
  showStyleToggle: Boolean = true,
  onClick: (() -> Unit)? = null
) {
  // По умолчанию выбран новый Liquid/Expressive дизайн, но всегда можно переключить на Classic
  var isExpressive by rememberSaveable(mode.name) { mutableStateOf(true) }
  val palette = rememberLiquidQrPalette(tintOverride = tintOverride, mode = mode)
  val matrix = remember(content, errorLevel) { encodeQrMatrix(content, errorLevel) }
  val fixedQRCode = LocalFixedQRCode.current
  val canShowBadge = withCenterBadge &&
    mode == LiquidQRCodeMode.SHARE &&
    (errorLevel == QrCode.ErrorLevel.Q || errorLevel == QrCode.ErrorLevel.H) &&
    (matrix?.size ?: 99) <= 37

  Column(
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    LiquidQrFrameContainer(
      size = size,
      palette = palette,
      isExpressive = isExpressive,
      frameModifier = modifier,
      onClick = onClick
    ) {
      when {
        fixedQRCode != null -> {
          Image(
            bitmap = fixedQRCode,
            contentDescription = null,
            modifier = Modifier.fillMaxSize()
          )
        }
        matrix == null -> {
          CircularProgressIndicator(color = MaterialTheme.colors.primary)
        }
        isExpressive -> {
          LiquidExpressiveQrCanvas(
            matrixSize = matrix.size,
            isDark = { c, r -> matrix.isDark(c, r) },
            palette = palette,
            showCenterBadge = canShowBadge,
            denseMode = mode == LiquidQRCodeMode.VERIFICATION || matrix.size >= 37,
            modifier = Modifier.fillMaxSize()
          )
        }
        else -> {
          ClassicQrCanvas(
            matrixSize = matrix.size,
            isDark = { c, r -> matrix.isDark(c, r) },
            inkColor = Color.Black,
            modifier = Modifier.fillMaxSize()
          )
        }
      }
    }

    if (showStyleToggle) {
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
  val qrSize = if (small) 232.dp else 268.dp
  val errorLevel = if (small) QrCode.ErrorLevel.Q else QrCode.ErrorLevel.L
  val logoSize = if (small) 0.18f else 0.14f

  val effectiveOverride = if (tintColor == DEFAULT_QR_TINT) null else tintColor
  val palette = rememberLiquidQrPalette(tintOverride = effectiveOverride, mode = LiquidQRCodeMode.SHARE)
  val fixedQRCode = LocalFixedQRCode.current

  val shareAction: () -> Unit = {
    scope.launch {
      val bitmapToShare = runCatching {
        (fixedQRCode ?: qrCodeBitmap(connReq, 1024, errorLevel))
          .replaceColor(Color.Black.toArgb(), palette.moduleInk.toArgb())
          .let { if (withLogo && small) it.addLogo(logoSize) else it }
      }.getOrNull()
      if (bitmapToShare != null) {
        val file = saveTempImageUncompressed(bitmapToShare, true)
        if (file != null) {
          shareFile("", CryptoFile.plain(file.absolutePath))
          onShare?.invoke()
        }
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
      withCenterBadge = withLogo && small,
      tintOverride = effectiveOverride,
      showStyleToggle = true,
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
