package chat.simplex.common.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.abs
import kotlin.math.exp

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
  // Реактивное состояние: при сдвиге окна/клавиатуры drawBehind сразу перерисовывает нужную область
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
  // Читается только в drawBehind — не вызывает рекомпозиций, но мгновенно обновляет позицию при анимации клавиатуры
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
 * Стабильное всплывающее меню в стиле жидкого стекла для Popup-окон
 * (без кросс-оконного GraphicsLayer и без конфликта IntrinsicSize.Max).
 */
@Composable
fun LiquidGlassDropdownMenu(
  expanded: Boolean,
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  offset: DpOffset = DpOffset.Zero,
  cornerRadius: Dp = 22.dp,
  blurRadius: Dp = 5.5.dp,
  content: @Composable ColumnScope.() -> Unit
) {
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
        val finalX = rawX.coerceIn(edgeMarginPx, maxX)
        val finalY = rawY.coerceIn(topBottomMarginPx, maxY)
        return IntOffset(finalX, finalY)
      }
    }
  }

  val shape = RoundedCornerShape(cornerRadius)
  val popupTint = if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.10f).copy(alpha = 0.93f)
  } else {
    lerp(Color(0xFF0E1821), primary, 0.14f).copy(alpha = 0.94f)
  }
  val sheenBrush = remember(isLight, primary) {
    Brush.verticalGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.45f),
          Color.Transparent,
          primary.copy(alpha = 0.06f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.10f),
          Color.Transparent,
          Color.Black.copy(alpha = 0.18f)
        )
      }
    )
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
            .background(sheenBrush)
            .heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
          content = content
        )
      }
    }
  }
}
