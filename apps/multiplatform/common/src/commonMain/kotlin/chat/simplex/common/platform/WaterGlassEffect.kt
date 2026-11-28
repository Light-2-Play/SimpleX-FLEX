package chat.simplex.common.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.LocalContentColor
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.unit.dp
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
  var rootOffsetInWindow: Offset = Offset.Zero

  // Накопитель сдвига прокрутки за текущий кадр (px)
  private var pendingScrollDeltaY: Float = 0f

  // Живое состояние вязкой жидкости (читается внутри graphicsLayer без рекомпозиций)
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
      // Реальная прокрутка списка + мягкий вязкий отклик при упоре в край чата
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

  // Единый физический цикл инерции жидкости на весь чат (только там, где работает AGSL-шейдер)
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
          // Нормализованная скорость прокрутки (~2200 px/s -> 1.0)
          val rawSpeed = ((deltaPx / dt) / 2200f).coerceIn(-2.6f, 2.6f)

          // Вязкое сцепление: жидкость плавно подхватывает импульс прокрутки
          val speedSmoothing = 1f - exp(-14f * dt)
          smoothedScrollSpeed += (rawSpeed - smoothedScrollSpeed) * speedSmoothing

          // Пружинно-демпферная модель густой жидкости (тяжёлый наклон + мягкий откат после остановки)
          val stiffness = 20f
          val damping = 5.6f
          val targetOffset = smoothedScrollSpeed.coerceIn(-1.45f, 1.45f)
          val accel = (targetOffset - currentOffset) * stiffness - currentVel * damping
          currentVel += accel * dt
          currentOffset += currentVel * dt

          // Накопленная фаза вязкого течения (медленное дыхание в покое + разгон по инерции)
          val idleDrift = 0.24f
          currentPhase += (idleDrift + currentOffset * 2.9f + currentVel * 0.45f) * dt
          if (currentPhase > 628.3185f) currentPhase -= 628.3185f
          if (currentPhase < -628.3185f) currentPhase += 628.3185f

          // Энергия деформации жидкости: быстро нарастает при рывке, медленно успокаивается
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

/**
 * Вешается на контейнер с обоями и списком сообщений (LazyColumn):
 * 1) Захватывает живой слой чата для преломления;
 * 2) Слушает скорость прокрутки для расчёта инерции вязкой жидкости.
 */
fun Modifier.captureChatBackdrop(state: ChatBackdropState?): Modifier {
  if (state == null) return this
  return this
    .nestedScroll(state.nestedScrollConnection)
    .onGloballyPositioned { coords ->
      state.rootOffsetInWindow = coords.positionInWindow()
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

private class ElementOffsetHolder {
  var offsetInWindow: Offset = Offset.Zero
}

/**
 * Плавающий контейнер с эффектом прозрачной вязкой жидкости, преломлением,
 * отражением света и инерцией от скорости прокрутки чата.
 */
@Composable
fun LiquidGlassSurface(
  modifier: Modifier = Modifier,
  shape: Shape = RoundedCornerShape(24.dp),
  cornerRadius: Dp = 24.dp,
  blurRadius: Dp = 4.5.dp,
  tintColor: Color? = null,
  contentColor: Color = MaterialTheme.colors.onSurface,
  contentAlignment: Alignment = Alignment.TopStart,
  content: @Composable BoxScope.() -> Unit
) {
  val backdropState = LocalChatBackdrop.current
  val shaderHolder = remember { WaterGlassShaderHolder() }
  val offsetHolder = remember { ElementOffsetHolder() }
  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val isDarkFloat = if (isLight) 0f else 1f
  val primary = MaterialTheme.colors.primary

  val blurRadiusPx = with(density) { blurRadius.toPx() }
  val cornerRadiusPx = with(density) { cornerRadius.toPx() }

  val hasLiveBackdrop = backdropState != null && shaderHolder.supportsRealBlur
  val hasFluidShader = backdropState != null && shaderHolder.supportsFluidShader

  // Очень лёгкая тонировка, чтобы преломлённый фон и блики жидкости были на первом плане
  val resolvedTint = tintColor ?: if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.12f).copy(alpha = if (hasLiveBackdrop) 0.16f else 0.84f)
  } else {
    lerp(Color(0xFF0A141C), primary, 0.16f).copy(alpha = if (hasLiveBackdrop) 0.24f else 0.86f)
  }

  // Тонкий влажный контур поверхностного натяжения (для Android 12 чуть плотнее, для 13+ еле заметный)
  val meniscusBorderBrush = remember(isLight, primary, hasFluidShader) {
    val alphaMult = if (hasFluidShader) 0.65f else 1.0f
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.50f * alphaMult),
          primary.copy(alpha = 0.16f * alphaMult),
          Color.White.copy(alpha = 0.28f * alphaMult)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.26f * alphaMult),
          primary.copy(alpha = 0.18f * alphaMult),
          Color.White.copy(alpha = 0.08f * alphaMult)
        )
      }
    )
  }

  Box(
    modifier = modifier
      .clip(shape)
      .onGloballyPositioned { coords ->
        offsetHolder.offsetInWindow = coords.positionInWindow()
      },
    contentAlignment = contentAlignment
  ) {
    // 1. Живой слой вязкой жидкости: преломление + отражение + инерция скролла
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
              val dx = offsetHolder.offsetInWindow.x - backdropState.rootOffsetInWindow.x
              val dy = offsetHolder.offsetInWindow.y - backdropState.rootOffsetInWindow.y
              translate(left = -dx, top = -dy) {
                drawLayer(layer)
              }
            }
          }
      )
    }

    // 2. Прозрачная тонировка и влажная кромка
    Box(
      modifier = Modifier
        .matchParentSize()
        .background(resolvedTint)
        .border(width = 0.75.dp, brush = meniscusBorderBrush, shape = shape)
    )

    // 3. Чёткий интерфейс поверх жидкости
    CompositionLocalProvider(LocalContentColor provides contentColor) {
      content()
    }
  }
}
