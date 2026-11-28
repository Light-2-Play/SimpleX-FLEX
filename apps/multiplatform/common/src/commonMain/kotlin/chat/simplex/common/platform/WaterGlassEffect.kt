package chat.simplex.common.platform

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.LocalContentColor
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import chat.simplex.common.views.helpers.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

expect class WaterGlassShaderHolder() {
  val supportsRealBlur: Boolean
  val supportsFluidShader: Boolean
  fun buildRenderEffect(
    widthPx: Float,
    heightPx: Float,
    blurRadiusPx: Float,
    cornerRadiusPx: Float,
    flowPhase: Float,
    inertia: Float,
    velocity: Float,
    energy: Float,
    isDark: Float
  ): RenderEffect?
}

@Stable
class ChatBackdropState(val layer: GraphicsLayer) {
  var rootOffsetInWindow by mutableStateOf(Offset.Zero)

  private var pendingScrollDeltaY: Float = 0f

  var sloshOffsetY by mutableFloatStateOf(0f)
  var sloshVelocityY by mutableFloatStateOf(0f)
  var flowPhase by mutableFloatStateOf(0f)
  var fluidEnergy by mutableFloatStateOf(0f)

  val nestedScrollConnection = object : NestedScrollConnection {
    override fun onPostScroll(
      consumed: Offset,
      available: Offset,
      source: NestedScrollSource
    ): Offset {
      pendingScrollDeltaY += consumed.y + available.y * 0.35f
      return Offset.Zero
    }
  }

  internal fun consumeScrollDelta(): Float {
    val delta = pendingScrollDeltaY
    pendingScrollDeltaY = 0f
    return delta
  }
}

val LocalChatBackdrop = staticCompositionLocalOf<ChatBackdropState?> { null }

// =====================================================================
// ОВЕРЛЕЙ-ХОСТ ДЛЯ ЖИДКИХ МЕНЮ ВНУТРИ ОДНОГО ОКНА (БЕЗ БАГОВ POPUP)
// =====================================================================
@Stable
class LiquidMenuRequest(
  val id: Any,
  val anchorInWindow: Offset,
  val offset: DpOffset,
  val cornerRadius: Dp,
  val blurRadius: Dp,
  val modifierState: State<Modifier>,
  val onDismissState: State<() -> Unit>,
  val contentState: State<@Composable ColumnScope.() -> Unit>
)

@Stable
class LiquidMenuHostState {
  var activeMenu by mutableStateOf<LiquidMenuRequest?>(null)
    private set

  fun show(request: LiquidMenuRequest) {
    activeMenu = request
  }

  fun dismiss(id: Any) {
    if (activeMenu?.id == id) {
      activeMenu = null
    }
  }

  fun dismissCurrent() {
    val current = activeMenu ?: return
    activeMenu = null
    current.onDismissState.value()
  }
}

val LocalLiquidMenuHost = staticCompositionLocalOf<LiquidMenuHostState?> { null }

@Composable
fun rememberLiquidMenuHostState(): LiquidMenuHostState = remember { LiquidMenuHostState() }

@Composable
fun rememberChatBackdropState(): ChatBackdropState {
  val layer = rememberGraphicsLayer()
  val state = remember(layer) { ChatBackdropState(layer) }
  val supportsFluid = remember { WaterGlassShaderHolder().supportsFluidShader }

  if (supportsFluid) {
    LaunchedEffect(state) {
      var lastFrameNanos = 0L
      var smoothedScrollSpeed = 0f
      var currentVel = 0f
      var currentOffset = 0f
      var currentPhase = 0f
      var currentEnergy = 0f

      while (true) {
        withFrameNanos { frameTimeNanos ->
          if (lastFrameNanos == 0L) {
            lastFrameNanos = frameTimeNanos
            return@withFrameNanos
          }
          val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
          lastFrameNanos = frameTimeNanos

          val deltaPx = state.consumeScrollDelta()
          val rawSpeed = ((deltaPx / dt) / 2200f).coerceIn(-2.6f, 2.6f)

          val speedSmoothing = 1f - exp(-14f * dt)
          smoothedScrollSpeed += (rawSpeed - smoothedScrollSpeed) * speedSmoothing

          val stiffness = 20f
          val damping = 5.6f
          val targetOffset = smoothedScrollSpeed.coerceIn(-1.45f, 1.45f)
          val accel = (targetOffset - currentOffset) * stiffness - currentVel * damping
          currentVel += accel * dt
          currentOffset += currentVel * dt

          val idleDrift = 0.24f
          currentPhase += (idleDrift + currentOffset * 2.9f + currentVel * 0.45f) * dt
          if (currentPhase > 628.3185f) currentPhase -= 628.3185f
          if (currentPhase < -628.3185f) currentPhase += 628.3185f

          val targetEnergy = (abs(currentOffset) * 0.78f + abs(currentVel) * 0.28f).coerceIn(0f, 1.25f)
          val energyRate = if (targetEnergy > currentEnergy) 10f else 3.0f
          currentEnergy += (targetEnergy - currentEnergy) * (1f - exp(-energyRate * dt))

          state.sloshOffsetY = currentOffset
          state.sloshVelocityY = currentVel
          state.flowPhase = currentPhase
          state.fluidEnergy = currentEnergy
        }
      }
    }
  }

  return state
}

fun Modifier.captureChatBackdrop(state: ChatBackdropState?): Modifier {
  if (state == null) return this
  return this
    .nestedScroll(state.nestedScrollConnection)
    .onGloballyPositioned { coords ->
      val pos = coords.positionInWindow()
      if (state.rootOffsetInWindow != pos) {
        state.rootOffsetInWindow = pos
      }
    }
    .drawWithContent {
      if (size.width > 0f && size.height > 0f) {
        state.layer.record {
          this@drawWithContent.drawContent()
        }
        drawLayer(state.layer)
      } else {
        drawContent()
      }
    }
}

@Composable
fun LiquidGlassSurface(
  modifier: Modifier = Modifier,
  shape: Shape = RoundedCornerShape(24.dp),
  cornerRadius: Dp = 24.dp,
  blurRadius: Dp = 4.5.dp,
  tintColor: Color? = null,
  contentColor: Color = MaterialTheme.colors.onSurface,
  contentAlignment: Alignment = Alignment.TopStart,
  useBackdrop: Boolean = true,
  content: @Composable BoxScope.() -> Unit
) {
  val backdropState = if (useBackdrop) LocalChatBackdrop.current else null
  val shaderHolder = remember { WaterGlassShaderHolder() }
  var elementOffsetInWindow by remember { mutableStateOf(Offset.Zero) }
  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val isDarkFloat = if (isLight) 0f else 1f
  val primary = MaterialTheme.colors.primary

  val blurRadiusPx = with(density) { blurRadius.toPx() }
  val cornerRadiusPx = with(density) { cornerRadius.toPx() }

  val hasLiveBackdrop = backdropState != null && shaderHolder.supportsRealBlur
  val hasFluidShader = backdropState != null && shaderHolder.supportsFluidShader

  val resolvedTint = tintColor ?: if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.12f).copy(alpha = if (hasLiveBackdrop) 0.16f else 0.92f)
  } else {
    lerp(Color(0xFF0A141C), primary, 0.16f).copy(alpha = if (hasLiveBackdrop) 0.24f else 0.94f)
  }

  val meniscusBorderBrush = remember(isLight, primary, hasFluidShader) {
    val alphaMult = if (hasFluidShader) 0.65f else 1.0f
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.55f * alphaMult),
          primary.copy(alpha = 0.18f * alphaMult),
          Color.White.copy(alpha = 0.30f * alphaMult)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.28f * alphaMult),
          primary.copy(alpha = 0.20f * alphaMult),
          Color.White.copy(alpha = 0.10f * alphaMult)
        )
      }
    )
  }

  Box(
    modifier = modifier
      .clip(shape)
      .onGloballyPositioned { coords ->
        val pos = coords.positionInWindow()
        if (elementOffsetInWindow != pos) {
          elementOffsetInWindow = pos
        }
      },
    contentAlignment = contentAlignment
  ) {
    if (backdropState != null && shaderHolder.supportsRealBlur) {
      Box(
        modifier = Modifier
          .matchParentSize()
          .graphicsLayer {
            clip = true
            renderEffect = if (size.width > 1f && size.height > 1f) {
              shaderHolder.buildRenderEffect(
                widthPx = size.width,
                heightPx = size.height,
                blurRadiusPx = blurRadiusPx,
                cornerRadiusPx = cornerRadiusPx,
                flowPhase = backdropState.flowPhase,
                inertia = backdropState.sloshOffsetY,
                velocity = backdropState.sloshVelocityY,
                energy = backdropState.fluidEnergy,
                isDark = isDarkFloat
              )
            } else {
              null
            }
          }
          .drawBehind {
            val layer = backdropState.layer
            if (layer.size.width > 0 && layer.size.height > 0) {
              val dx = elementOffsetInWindow.x - backdropState.rootOffsetInWindow.x
              val dy = elementOffsetInWindow.y - backdropState.rootOffsetInWindow.y
              translate(left = -dx, top = -dy) {
                drawLayer(layer)
              }
            }
          }
      )
    }

    Box(
      modifier = Modifier
        .matchParentSize()
        .background(resolvedTint)
        .border(width = 0.75.dp, brush = meniscusBorderBrush, shape = shape)
    )

    CompositionLocalProvider(LocalContentColor provides contentColor) {
      content()
    }
  }
}

/**
 * Рендерит активное всплывающее меню в том же окне, что и чат:
 * реальный эффект вязкой жидкости + лёгкое затемнение для разборчивости текста.
 */
@Composable
fun LiquidMenuOverlay(hostState: LiquidMenuHostState) {
  val menu = hostState.activeMenu ?: return
  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary

  if (appPlatform.isAndroid) {
    BackHandler(onBack = { hostState.dismissCurrent() })
  }

  var overlayOriginInWindow by remember { mutableStateOf(Offset.Zero) }
  var overlaySize by remember { mutableStateOf(IntSize.Zero) }
  var menuSize by remember(menu.id) { mutableStateOf(IntSize.Zero) }

  var appeared by remember(menu.id) { mutableStateOf(false) }
  LaunchedEffect(menu.id) { appeared = true }
  val animAlpha by animateFloatAsState(
    targetValue = if (appeared) 1f else 0f,
    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
    label = "LiquidMenuAlpha"
  )

  val statusBarTopPx = WindowInsets.statusBars.getTop(density)
  val navBarBottomPx = WindowInsets.navigationBars.getBottom(density)
  val imeBottomPx = WindowInsets.ime.getBottom(density)
  val bottomInsetPx = maxOf(navBarBottomPx, imeBottomPx)

  val edgeMarginPx = with(density) { 12.dp.roundToPx() }
  val topSafePx = statusBarTopPx + edgeMarginPx
  val xOffsetPx = with(density) { menu.offset.x.roundToPx() }
  val yOffsetPx = with(density) { menu.offset.y.roundToPx() }

  // Лёгкое затемнение экрана и более плотная тонировка самой жидкости для чёткости текста
  val scrimColor = Color.Black.copy(alpha = (if (isLight) 0.22f else 0.36f) * animAlpha)
  val menuLiquidTint = if (isLight) {
    lerp(Color(0xFFE6EFF7), primary, 0.09f).copy(alpha = 0.56f)
  } else {
    lerp(Color(0xFF050A0F), primary, 0.14f).copy(alpha = 0.58f)
  }
  val shape = RoundedCornerShape(menu.cornerRadius)

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(scrimColor)
      .onGloballyPositioned { coords ->
        val pos = coords.positionInWindow()
        if (overlayOriginInWindow != pos) overlayOriginInWindow = pos
        if (overlaySize != coords.size) overlaySize = coords.size
      }
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = { hostState.dismissCurrent() }
      )
  ) {
    val relAnchorX = menu.anchorInWindow.x - overlayOriginInWindow.x
    val relAnchorY = menu.anchorInWindow.y - overlayOriginInWindow.y

    val maxX = (overlaySize.width - menuSize.width - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val maxY = (overlaySize.height - bottomInsetPx - menuSize.height - edgeMarginPx).coerceAtLeast(topSafePx)

    val finalX = (relAnchorX + xOffsetPx).roundToInt().coerceIn(edgeMarginPx, maxX)
    val finalY = (relAnchorY + yOffsetPx).roundToInt().coerceIn(topSafePx, maxY)

    Box(
      modifier = Modifier
        .offset { IntOffset(finalX, finalY) }
        .graphicsLayer {
          alpha = if (menuSize.width > 0) animAlpha else 0f
        }
        .then(menu.modifierState.value)
        .widthIn(min = 224.dp, max = 272.dp)
        .onSizeChanged { if (menuSize != it) menuSize = it }
        .shadow(elevation = 12.dp, shape = shape, clip = false)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = {}
        )
    ) {
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        cornerRadius = menu.cornerRadius,
        blurRadius = menu.blurRadius,
        tintColor = menuLiquidTint,
        useBackdrop = true
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
          content = menu.contentState.value
        )
      }
    }
  }
}

/**
 * Всплывающее меню в стиле вязкой жидкости:
 * внутри чата/списка чатов рисуется через LiquidMenuOverlay (живой шейдер + затемнение),
 * вне них — через безопасный Popup-фоллбэк.
 */
@Composable
fun LiquidGlassDropdownMenu(
  expanded: Boolean,
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  offset: DpOffset = DpOffset.Zero,
  cornerRadius: Dp = 22.dp,
  blurRadius: Dp = 7.5.dp,
  content: @Composable ColumnScope.() -> Unit
) {
  val hostState = LocalLiquidMenuHost.current
  if (hostState != null) {
    val menuId = remember { Any() }
    var anchorPosInWindow by remember { mutableStateOf(Offset.Zero) }
    val modifierState = rememberUpdatedState(modifier)
    val onDismissState = rememberUpdatedState(onDismissRequest)
    val contentState = rememberUpdatedState(content)

    Box(
      modifier = Modifier
        .size(0.dp)
        .onGloballyPositioned { coords ->
          val pos = coords.positionInWindow()
          if (anchorPosInWindow != pos) {
            anchorPosInWindow = pos
          }
        }
    )

    LaunchedEffect(expanded, anchorPosInWindow, offset, cornerRadius, blurRadius) {
      if (expanded) {
        hostState.show(
          LiquidMenuRequest(
            id = menuId,
            anchorInWindow = anchorPosInWindow,
            offset = offset,
            cornerRadius = cornerRadius,
            blurRadius = blurRadius,
            modifierState = modifierState,
            onDismissState = onDismissState,
            contentState = contentState
          )
        )
      } else {
        hostState.dismiss(menuId)
      }
    }

    DisposableEffect(menuId) {
      onDispose {
        hostState.dismiss(menuId)
      }
    }
    return
  }

  // Fallback вне ChatView / ChatListView
  if (!expanded) return

  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val xOffsetPx = with(density) { offset.x.roundToPx() }
  val yOffsetPx = with(density) { offset.y.roundToPx() }
  val edgeMarginPx = with(density) { 12.dp.roundToPx() }
  val topBottomMarginPx = with(density) { 24.dp.roundToPx() }

  val positionProvider = remember(xOffsetPx, yOffsetPx, edgeMarginPx, topBottomMarginPx) {
    object : PopupPositionProvider {
      override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
      ): IntOffset {
        val rawX = anchorBounds.left + xOffsetPx
        val rawY = anchorBounds.top + yOffsetPx
        val maxX = (windowSize.width - popupContentSize.width - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (windowSize.height - popupContentSize.height - topBottomMarginPx).coerceAtLeast(topBottomMarginPx)
        return IntOffset(
          rawX.coerceIn(edgeMarginPx, maxX),
          rawY.coerceIn(topBottomMarginPx, maxY)
        )
      }
    }
  }

  val shape = RoundedCornerShape(cornerRadius)
  val popupTint = if (isLight) {
    lerp(Color(0xFFE6EFF7), primary, 0.10f).copy(alpha = 0.94f)
  } else {
    lerp(Color(0xFF0A1219), primary, 0.14f).copy(alpha = 0.95f)
  }

  Popup(
    popupPositionProvider = positionProvider,
    onDismissRequest = onDismissRequest,
    properties = PopupProperties(focusable = true)
  ) {
    Box(
      modifier = modifier
        .shadow(elevation = 10.dp, shape = shape, clip = false)
        .widthIn(min = 220.dp, max = 268.dp)
    ) {
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        cornerRadius = cornerRadius,
        blurRadius = blurRadius,
        tintColor = popupTint,
        useBackdrop = false
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
          content = content
        )
      }
    }
  }
}

// =====================================================================
// MATERIAL 3 EXPRESSIVE: ВОЛНИСТАЯ ПОЛОСКА ЗАПИСИ / ВОСПРОИЗВЕДЕНИЯ
// =====================================================================
@Composable
fun ExpressiveWavyRecordingBar(
  modifier: Modifier = Modifier,
  isActive: Boolean = true,
  progress: Float? = null,
  color: Color = MaterialTheme.colors.primary,
  trackColor: Color = MaterialTheme.colors.onSurface.copy(alpha = 0.20f),
  wavelength: Dp = 24.dp,
  amplitude: Dp = 3.5.dp,
  strokeWidth: Dp = 3.2.dp
) {
  val animatedAmplitude by animateDpAsState(
    targetValue = if (isActive) amplitude else 0.dp,
    animationSpec = spring(dampingRatio = 0.72f, stiffness = 360f),
    label = "ExpressiveWaveAmplitude"
  )

  val phase = if (isActive) {
    val infinite = rememberInfiniteTransition(label = "ExpressiveWavePhase")
    infinite.animateFloat(
      initialValue = 0f,
      targetValue = (2.0 * PI).toFloat(),
      animationSpec = infiniteRepeatable(
        animation = tween(durationMillis = 850, easing = LinearEasing),
        repeatMode = RepeatMode.Restart
      ),
      label = "WaveShift"
    ).value
  } else {
    0f
  }

  val wavePath = remember { Path() }

  Canvas(
    modifier = modifier
      .fillMaxWidth()
      .height(amplitude * 2 + strokeWidth + 4.dp)
  ) {
    val width = size.width
    val centerY = size.height * 0.5f
    if (width <= 1f) return@Canvas

    val strokePx = strokeWidth.toPx()
    val ampPx = animatedAmplitude.toPx()
    val wavelengthPx = wavelength.toPx().coerceAtLeast(8f)
    val twoPi = (2.0 * PI).toFloat()

    val clampedProgress = progress?.coerceIn(0f, 1f)
    val activeEndX = if (clampedProgress != null) width * clampedProgress else width
    val trackGapPx = strokePx * 1.8f

    // 1. Неактивный трек справа (если передан progress)
    if (clampedProgress != null && activeEndX + trackGapPx < width - strokePx) {
      drawLine(
        color = trackColor,
        start = Offset(activeEndX + trackGapPx, centerY),
        end = Offset(width - strokePx * 0.5f, centerY),
        strokeWidth = strokePx,
        cap = StrokeCap.Round
      )
    }

    // 2. Активная волна в стиле Material 3 Expressive
    if (activeEndX > strokePx) {
      wavePath.reset()
      val stepPx = 2.5f
      var x = strokePx * 0.5f
      val endX = (activeEndX - strokePx * 0.5f).coerceAtLeast(x)
      var first = true

      while (x <= endX) {
        // Плавное сведение амплитуды у самых краёв, чтобы концы линии были аккуратными
        val edgeDist = minOf(x, endX - x)
        val edgeTaper = (edgeDist / (wavelengthPx * 0.35f)).coerceIn(0f, 1f)
        val y = centerY + sin((x / wavelengthPx) * twoPi - phase) * ampPx * edgeTaper
        if (first) {
          wavePath.moveTo(x, y)
          first = false
        } else {
          wavePath.lineTo(x, y)
        }
        if (x == endX) break
        x = (x + stepPx).coerceAtMost(endX)
      }

      drawPath(
        path = wavePath,
        color = color,
        style = Stroke(
          width = strokePx,
          cap = StrokeCap.Round,
          join = StrokeJoin.Round
        )
      )
    }
  }
}
