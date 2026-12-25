package chat.simplex.common.platform

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.LocalContentColor
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.helpers.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

object LiquidCapsuleConfig {
  const val MAX_CRACK_STAGE = 9
  var onUltraModeChanged: ((Boolean) -> Unit)? = null
  @Volatile var tiltX: Float = 0f
  @Volatile var tiltY: Float = 0f
  @Volatile var crackStage: Int = 0
  @Volatile var crackIntensity: Float = 0f
  @Volatile var crackFlash: Float = 0f
  @Volatile var crackSeed: Float = 1.37f
  var crackVersion by mutableIntStateOf(0)


  // Даунсэмплинг общего offscreen-буфера захвата фона
   const val BACKDROP_SCALE_STANDARD = 0.30f // ~11.1x меньше RAM/VRAM — оптимально для 4GB / Mali-G52
  const val BACKDROP_SCALE_ULTRA = 0.58f    // ~3x меньше RAM/VRAM, чистые детали в преломлении кромки

  fun backdropCaptureScale(ultraMode: Boolean): Float =
    if (ultraMode) BACKDROP_SCALE_ULTRA else BACKDROP_SCALE_STANDARD

  /**
   * Адаптивный масштаб FBO-буфера для AGSL RenderEffect + Blur.
   * Крупные модалки и высокие карточки настроек получают более агрессивный даунсэмплинг,
   * а компактные иконки/кнопки остаются максимально чёткими.
   */
      fun resolveSurfaceScale(widthPx: Float, heightPx: Float, ultraMode: Boolean): Float {
    val maxDim = maxOf(widthPx, heightPx)
    val minDim = minOf(widthPx, heightPx)
    val area = widthPx * heightPx
    return if (ultraMode) {
      when {
        minDim <= 170f && maxDim <= 240f -> 0.85f
        minDim <= 210f -> 0.78f
        area >= 900_000f -> 0.60f
        else -> 0.72f
      }
    } else {
      when {
        minDim <= 170f && maxDim <= 240f -> 0.52f
        minDim <= 220f -> 0.42f
        area >= 600_000f -> 0.30f
        else -> 0.38f
      }
    }
  }





  // Полный Liquid Capsule доступен на Android 13+ (API 33+, поддержка AGSL RuntimeShader).
  // На Android 12 и ниже используется Material 3 Expressive без захвата GraphicsLayer.
  val isLiquidCapsuleSupported: Boolean by lazy {
    WaterGlassShaderHolder().supportsFluidShader
  }

  private fun getFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "liquid_capsule_ultra.txt")
  }

  private fun readPersisted(): Boolean {
    if (!isLiquidCapsuleSupported) return false
    return try {
      getFile().readText().trim() == "true"
    } catch (_: Throwable) {
      false
    }
  }

  val ultraModeState: MutableState<Boolean> by lazy {
    mutableStateOf(readPersisted())
  }

  var ultraMode: Boolean
    get() = isLiquidCapsuleSupported && ultraModeState.value
    set(value) {
      val effective = isLiquidCapsuleSupported && value
      if (ultraModeState.value != effective) {
        ultraModeState.value = effective
      }
      onUltraModeChanged?.invoke(effective)
      try {
        getFile().writeText(effective.toString())
      } catch (_: Throwable) {
      }
    }
}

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
    isDark: Float,
    ultraMode: Boolean = false
  ): RenderEffect?
}

expect class SettingsRimShaderHolder() {
  val supportsRimShader: Boolean
  fun buildRimReflectionEffect(
    totalWidthPx: Float,
    totalHeightPx: Float,
    cardWidthPx: Float,
    cardHeightPx: Float,
    bleedXPx: Float,
    bleedYPx: Float,
    cornerRadiusPx: Float,
    rimWidthPx: Float,
    flowPhase: Float,
    inertia: Float,
    energy: Float,
    primaryR: Float,
    primaryG: Float,
    primaryB: Float,
    isDark: Float,
    ultraMode: Boolean = false
  ): RenderEffect?
}

@Stable
object BackdropCaptureLock {
  var suspendCount by mutableIntStateOf(0)
    private set

  fun acquire() {
    suspendCount++
  }

  fun release() {
    if (suspendCount > 0) suspendCount--
  }
}

@Stable
class ChatBackdropState(val layer: GraphicsLayer) {
  var rootOffsetInWindow by mutableStateOf(Offset.Zero)
  internal var rootCoords: LayoutCoordinates? = null
  var hasRecordedFrame by mutableStateOf(false)
  internal var isRecording: Boolean = false

  // Счётчик активных стеклянных поверхностей: при 0 отключаются запись GraphicsLayer и цикл физики
  var activeConsumers by mutableIntStateOf(0)
    private set

  // Пауза фоновой анимации (например, пока поверх открыта модальная шторка):
  // стекло остаётся полностью видимым, но не дёргает перерисовку 50 раз в секунду
  var paused by mutableStateOf(false)

  internal var recordedWidthPx: Int = 0
  internal var recordedHeightPx: Int = 0
  internal var recordedScaleX: Float = 1f
  internal var recordedScaleY: Float = 1f

  // Заморозка записи фона под открытой статичной модалкой:
  // после 1 свежего кадра переиспользует готовый GPU-слой без повторной перерисовки подложки
  var freezeCapture by mutableStateOf(false)

  // Быстрый режим на время анимации выезда/скрытия клавиатуры
  var isImeAnimating by mutableStateOf(false)
  var isImeOpen by mutableStateOf(false)
  var imeSettledTick by mutableIntStateOf(0)
  internal var imeChangeVersion by mutableIntStateOf(0)
  private var lastObservedImePx: Int = -1

  fun notifyImeInsetPx(imePx: Int) {
    isImeOpen = imePx > 0
    if (lastObservedImePx == -1) {
      lastObservedImePx = imePx
      return
    }
    if (lastObservedImePx != imePx) {
      lastObservedImePx = imePx
      isImeAnimating = true
      imeChangeVersion++
    }
  }

  fun invalidateFrozenCapture() {
    hasRecordedFrame = false
  }

  /**
   * Сжимает offscreen-буфер до 1x1 px, когда на экране нет потребителей стекла,
   * чтобы сразу вернуть видеопамять/RAM системе.
   */
   fun releaseBackdropBuffer() {
    if (!hasRecordedFrame && recordedWidthPx == 0 && recordedHeightPx == 0) return
    hasRecordedFrame = false
    recordedWidthPx = 0
    recordedHeightPx = 0
    recordedScaleX = 1f
    recordedScaleY = 1f
    runCatching {
      layer.compositingStrategy = CompositingStrategy.Auto
      layer.record(
        density = Density(1f),
        layoutDirection = LayoutDirection.Ltr,
        size = IntSize(1, 1)
      ) {}
    }
  }

  private var pendingScrollDeltaY: Float = 0f

  var sloshOffsetY by mutableFloatStateOf(0f)
  var sloshVelocityY by mutableFloatStateOf(0f)
  var flowPhase by mutableFloatStateOf(0f)
  var fluidEnergy by mutableFloatStateOf(0f)

  var scrollTick by mutableIntStateOf(0)

  fun acquireConsumer() {
    activeConsumers++
  }

  fun releaseConsumer() {
    if (activeConsumers > 0) activeConsumers--
  }

  val nestedScrollConnection = object : NestedScrollConnection {
    override fun onPreScroll(
      available: Offset,
      source: NestedScrollSource
    ): Offset {
      if (activeConsumers > 0 && (available.y != 0f || available.x != 0f)) {
        scrollTick++
      }
      return Offset.Zero
    }

    override fun onPostScroll(
      consumed: Offset,
      available: Offset,
      source: NestedScrollSource
    ): Offset {
      if (activeConsumers > 0) {
        pendingScrollDeltaY += consumed.y + available.y * 0.35f
        if (consumed.y != 0f || available.y != 0f) {
          scrollTick++
        }
      }
      return Offset.Zero
    }
  }

  fun pushMotionDelta(deltaY: Float) {
    if (activeConsumers > 0) {
      pendingScrollDeltaY += deltaY
    }
  }

  internal fun consumeScrollDelta(): Float {
    val delta = pendingScrollDeltaY
    pendingScrollDeltaY = 0f
    return delta
  }
}

val LocalChatBackdrop = staticCompositionLocalOf<ChatBackdropState?> { null }
internal val LocalInsideBackdropCapture = staticCompositionLocalOf { false }

// =====================================================================
// ОВЕРЛЕЙ-ХОСТ ДЛЯ ЖИДКИХ МЕНЮ ВНУТРИ ОДНОГО ОКНА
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
  var fullScreenOverlay by mutableStateOf<(@Composable BoxScope.() -> Unit)?>(null)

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
  val supportsFluid = LiquidCapsuleConfig.isLiquidCapsuleSupported

  if (supportsFluid) {
    val imeInsets = WindowInsets.ime
    val density = LocalDensity.current

    DisposableEffect(state) {
      onDispose {
        state.releaseBackdropBuffer()
      }
    }

    // Освобождаем GPU-буфер фона, если все стеклянные потребители исчезли
    LaunchedEffect(state) {
      snapshotFlow { state.activeConsumers == 0 }
        .distinctUntilChanged()
        .collectLatest { isEmpty ->
          if (isEmpty) {
            delay(400L)
            if (state.activeConsumers == 0) {
              state.releaseBackdropBuffer()
            }
          }
        }
    }

    LaunchedEffect(state, imeInsets, density) {
      snapshotFlow { imeInsets.getBottom(density) }
        .distinctUntilChanged()
        .collect { currentIme ->
          state.notifyImeInsetPx(currentIme)
        }
    }

    LaunchedEffect(state) {
      snapshotFlow { state.imeChangeVersion }
        .distinctUntilChanged()
        .collectLatest { version ->
          if (version > 0) {
            delay(41L)
            state.isImeAnimating = false
            state.imeSettledTick++
          }
        }
    }

    LaunchedEffect(state) {
      var smoothedScrollSpeed = 0f
      var currentVel = 0f
      var currentOffset = 0f
      var currentPhase = state.flowPhase
      var currentEnergy = 0f

      while (true) {
        // Не крутим withFrameNanos, пока нет активных поверхностей, слой на паузе или едет клавиатура
        snapshotFlow {
          state.activeConsumers > 0 && !state.paused && !state.isImeAnimating
        }.first { it }

        var lastFrameNanos = 0L
        var lastCommitNanos = 0L
        var wasIdle = false
        while (state.activeConsumers > 0 && !state.paused && !state.isImeAnimating) {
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

            val isIdle = abs(currentOffset) < 0.005f && abs(currentVel) < 0.005f && currentEnergy < 0.01f
            if (isIdle) {
              currentOffset = 0f
              currentVel = 0f
              currentEnergy = 0f
            }
             val isFrozenIdle = FrozenHolidayConfig.effectiveFrostLevel > 0.001f
            val minCommitGapNanos = if (isIdle && wasIdle) {
              when {
                isFrozenIdle && !LiquidCapsuleConfig.ultraMode -> 250_000_000L
                state.isImeOpen && LiquidCapsuleConfig.ultraMode -> 66_000_000L
                state.isImeOpen -> 160_000_000L
                LiquidCapsuleConfig.ultraMode -> 20_000_000L
                else -> 95_000_000L
              }
            } else {
              0L
            }


            if (minCommitGapNanos == 0L || (frameTimeNanos - lastCommitNanos) >= minCommitGapNanos) {
              lastCommitNanos = frameTimeNanos
              wasIdle = isIdle
              state.sloshOffsetY = currentOffset
              state.sloshVelocityY = currentVel
              state.flowPhase = currentPhase
              state.fluidEnergy = currentEnergy
            }
          }
        }
      }
    }
  }

  return state
}

fun Modifier.captureChatBackdrop(state: ChatBackdropState?): Modifier {
  if (state == null || !LiquidCapsuleConfig.isLiquidCapsuleSupported) return this
  return this
    .nestedScroll(state.nestedScrollConnection)
    .onGloballyPositioned { coords ->
      state.rootCoords = coords
      val pos = coords.positionInWindow()
      if (state.rootOffsetInWindow != pos) {
        state.rootOffsetInWindow = pos
      }
    }
    .drawWithContent {
      @Suppress("UNUSED_VARIABLE")
      val imeSync = state.imeChangeVersion
      @Suppress("UNUSED_VARIABLE")
      val settledSync = state.imeSettledTick
      val ultraMode = LiquidCapsuleConfig.ultraModeState.value

      // 1. Всегда рисуем основной контент экрана в 100% нативном разрешении без потерь чёткости
      drawContent()

      // 2. В отдельный даунсэмплированный offscreen-буфер записываем фон для стеклянных капсул
      if (
        state.activeConsumers > 0 &&
        BackdropCaptureLock.suspendCount == 0 &&
        !state.isRecording &&
        size.width > 0f &&
        size.height > 0f
      ) {
        val w = size.width.roundToInt().coerceAtLeast(1)
        val h = size.height.roundToInt().coerceAtLeast(1)
        val targetScale = LiquidCapsuleConfig.backdropCaptureScale(ultraMode)
        val scaledW = (w * targetScale).roundToInt().coerceAtLeast(1)
        val scaledH = (h * targetScale).roundToInt().coerceAtLeast(1)

        val canReuseFrozen = state.freezeCapture &&
          state.hasRecordedFrame &&
          state.recordedWidthPx == w &&
          state.recordedHeightPx == h &&
          state.layer.size.width == scaledW &&
          state.layer.size.height == scaledH

        if (!canReuseFrozen) {
          val scaleX = scaledW.toFloat() / w.toFloat()
          val scaleY = scaledH.toFloat() / h.toFloat()
          state.isRecording = true
          try {
            state.layer.compositingStrategy = CompositingStrategy.Offscreen
            state.layer.record(size = IntSize(scaledW, scaledH)) {
              // Возвращаем логический размер w×h в drawContext, чтобы модификаторы того же узла
              // (например, .background(...)) заполняли весь кадр, а scale сжимал его ровно до scaledW×scaledH
              val prevSize = drawContext.size
              drawContext.size = Size(w.toFloat(), h.toFloat())
              try {
                scale(scaleX = scaleX, scaleY = scaleY, pivot = Offset.Zero) {
                  this@drawWithContent.drawContent()
                }
              } finally {
                drawContext.size = prevSize
              }
            }
          } finally {
            state.isRecording = false
          }
          state.recordedWidthPx = w
          state.recordedHeightPx = h
          state.recordedScaleX = scaleX
          state.recordedScaleY = scaleY
          if (!state.hasRecordedFrame) {
            state.hasRecordedFrame = true
          }
        }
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
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current

  // Android 12 и ниже / Desktop: чистый Material 3 Expressive без стекла и GraphicsLayer
  if (!LiquidCapsuleConfig.isLiquidCapsuleSupported) {
    val surfaceColor = MaterialTheme.colors.surface
    val onSurface = MaterialTheme.colors.onSurface
    val expressiveBg = when {
      tintColor == null && dynamic != null -> if (isLight) {
        when (dynamic.styleHint) {
          DynamicColorStyleHint.NEUTRAL -> dynamic.surfaceContainerLowest
          DynamicColorStyleHint.SOFT -> lerp(dynamic.surfaceContainerLowest, dynamic.primaryContainer, 0.14f)
          DynamicColorStyleHint.BRIGHT -> lerp(dynamic.surfaceContainerLowest, dynamic.primaryContainer, 0.22f)
          DynamicColorStyleHint.BOLD -> dynamic.surfaceContainerLowest
        }
      } else {
        dynamic.surfaceContainerHigh
      }
      tintColor == null -> if (isLight) {
        lerp(surfaceColor, primary, 0.08f)
      } else {
        lerp(surfaceColor, primary, 0.14f)
      }
      tintColor.luminance() < 0.10f && tintColor.alpha in 0.36f..0.72f ->
        tintColor.copy(alpha = 0.88f)
      tintColor.alpha < 0.96f ->
        tintColor.copy(alpha = 0.98f)
      else -> tintColor
    }
    val expressiveBorder = when {
      tintColor != null && tintColor.luminance() < 0.10f -> Color.White.copy(alpha = 0.14f)
      dynamic != null -> dynamic.outlineVariant.copy(alpha = if (isLight) 0.55f else 0.45f)
      else -> lerp(onSurface, primary, 0.25f).copy(alpha = if (isLight) 0.14f else 0.18f)
    }

    Box(
      modifier = modifier
        .clip(shape)
        .background(expressiveBg)
        .border(width = 1.dp, color = expressiveBorder, shape = shape)
        .frozenCapsuleOverlay(cornerRadius = cornerRadius),
      contentAlignment = contentAlignment
    ) {
      CompositionLocalProvider(LocalContentColor provides contentColor) {
        content()
      }
    }
    return
  }

  val insideCapture = LocalInsideBackdropCapture.current
  val backdropSuspended = BackdropCaptureLock.suspendCount > 0
  val backdropState = if (useBackdrop && !insideCapture && !backdropSuspended) LocalChatBackdrop.current else null
  val shaderHolder = remember { WaterGlassShaderHolder() }
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val coordsHolder = remember {
    object {
      var coords: LayoutCoordinates? = null
      var lastPos: Offset = Offset.Zero
      var fullW: Float = 0f
      var fullH: Float = 0f
    }
  }
  var offsetTick by remember { mutableIntStateOf(0) }
  val density = LocalDensity.current
  val isDarkFloat = if (isLight) 0f else 1f

  val blurRadiusPx = with(density) { blurRadius.toPx() }
  val cornerRadiusPx = with(density) { cornerRadius.toPx() }

  val hasLiveBackdrop = backdropState != null && shaderHolder.supportsRealBlur
  val hasFluidShader = backdropState != null && shaderHolder.supportsFluidShader

  if (hasLiveBackdrop && backdropState != null) {
    DisposableEffect(backdropState) {
      backdropState.acquireConsumer()
      onDispose { backdropState.releaseConsumer() }
    }
  }

  val tintStrength = when (dynamic?.styleHint) {
    DynamicColorStyleHint.NEUTRAL -> 0.04f
    DynamicColorStyleHint.SOFT -> 0.11f
    DynamicColorStyleHint.BRIGHT -> 0.18f
    DynamicColorStyleHint.BOLD -> 0.16f
    null -> if (isLight) 0.12f else 0.16f
  }
  val baseTint = tintColor ?: if (isLight) {
    val base = dynamic?.surfaceContainerLowest ?: Color(0xFFF3FAFF)
    lerp(base, dynamic?.primaryContainer ?: primary, tintStrength)
      .copy(alpha = if (hasLiveBackdrop) 0.22f else 0.92f)
  } else {
    val base = dynamic?.surfaceContainer ?: Color(0xFF0A141C)
    lerp(base, primary, tintStrength)
      .copy(alpha = if (hasLiveBackdrop) 0.29f else 0.94f)
  }
  val resolvedTint = if (ultraMode && hasFluidShader && baseTint.alpha < 0.72f) {
    baseTint.copy(alpha = (baseTint.alpha * 0.72f).coerceAtLeast(0.12f))
  } else {
    baseTint
  }
  val backdropBaseFill = if (tintColor != null && tintColor.luminance() < 0.15f) {
    Color(0xFF0A141C)
  } else {
    MaterialTheme.colors.background
  }

  val tertiaryAccent = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary ?: primary
  val meniscusBorderBrush = remember(isLight, primary, tertiaryAccent, hasFluidShader) {
    val alphaMult = if (hasFluidShader) 0.42f else 0.62f
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.58f * alphaMult),
          primary.copy(alpha = 0.22f * alphaMult),
          tertiaryAccent.copy(alpha = 0.28f * alphaMult)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.28f * alphaMult),
          primary.copy(alpha = 0.24f * alphaMult),
          tertiaryAccent.copy(alpha = 0.26f * alphaMult)
        )
      }
    )
  }

  Box(
    modifier = modifier
      .clip(shape)
      .onGloballyPositioned { coords ->
        coordsHolder.coords = coords
        val pos = coords.positionInWindow()
        if (abs(coordsHolder.lastPos.x - pos.x) >= 0.5f || abs(coordsHolder.lastPos.y - pos.y) >= 0.5f) {
          coordsHolder.lastPos = pos
          offsetTick++
        }
      },
    contentAlignment = contentAlignment
  ) {
    if (hasLiveBackdrop && backdropState != null) {
      Box(
        modifier = Modifier
          .matchParentSize()
          .layout { measurable, constraints ->
            val fullW = constraints.maxWidth
            val fullH = constraints.maxHeight
            if (fullW <= 0 || fullH <= 0 || fullW == Constraints.Infinity || fullH == Constraints.Infinity) {
              val p = measurable.measure(constraints)
              coordsHolder.fullW = p.width.toFloat()
              coordsHolder.fullH = p.height.toFloat()
              layout(p.width, p.height) { p.place(0, 0) }
            } else {
              coordsHolder.fullW = fullW.toFloat()
              coordsHolder.fullH = fullH.toFloat()
              val s = LiquidCapsuleConfig.resolveSurfaceScale(fullW.toFloat(), fullH.toFloat(), ultraMode)
              val sw = (fullW * s).roundToInt().coerceAtLeast(1)
              val sh = (fullH * s).roundToInt().coerceAtLeast(1)
              val p = measurable.measure(Constraints.fixed(sw, sh))
              layout(fullW, fullH) { p.place(0, 0) }
            }
          }
          .graphicsLayer {
            @Suppress("UNUSED_VARIABLE")
            val frostSync = FrozenHolidayConfig.effectiveFrostLevel
            @Suppress("UNUSED_VARIABLE")
            val crackSync = LiquidCapsuleConfig.crackVersion
            val fullW = coordsHolder.fullW.coerceAtLeast(size.width)
            val fullH = coordsHolder.fullH.coerceAtLeast(size.height)
            val sx = if (fullW > 1f) size.width / fullW else 1f
            val sy = if (fullH > 1f) size.height / fullH else 1f
            val uniformScale = minOf(sx, sy)

            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = if (size.width > 1f) fullW / size.width else 1f
            scaleY = if (size.height > 1f) fullH / size.height else 1f
            clip = true
            renderEffect = if (size.width > 1f && size.height > 1f) {
              shaderHolder.buildRenderEffect(
                widthPx = size.width,
                heightPx = size.height,
                blurRadiusPx = (blurRadiusPx * uniformScale).coerceAtLeast(0.5f),
                cornerRadiusPx = cornerRadiusPx * uniformScale,
                flowPhase = backdropState.flowPhase,
                inertia = backdropState.sloshOffsetY,
                velocity = backdropState.sloshVelocityY,
                energy = backdropState.fluidEnergy,
                isDark = isDarkFloat,
                ultraMode = ultraMode
              )
            } else {
              null
            }
          }
          .drawBehind {
            @Suppress("UNUSED_VARIABLE")
            val offsetSync = offsetTick
            @Suppress("UNUSED_VARIABLE")
            val imeSync = backdropState.imeChangeVersion
            @Suppress("UNUSED_VARIABLE")
            val settledSync = backdropState.imeSettledTick
            val recorded = backdropState.hasRecordedFrame
            val layer = backdropState.layer
            if (!backdropState.isRecording && BackdropCaptureLock.suspendCount == 0 && recorded && layer.size.width > 0 && layer.size.height > 0) {
              drawRect(backdropBaseFill)
              val fullW = coordsHolder.fullW.coerceAtLeast(size.width)
              val fullH = coordsHolder.fullH.coerceAtLeast(size.height)
              val sx = if (fullW > 1f) size.width / fullW else 1f
              val sy = if (fullH > 1f) size.height / fullH else 1f
              val layerScaleX = backdropState.recordedScaleX.coerceAtLeast(0.05f)
              val layerScaleY = backdropState.recordedScaleY.coerceAtLeast(0.05f)

              val elemPos = coordsHolder.coords?.takeIf { it.isAttached }?.positionInWindow()
                ?: coordsHolder.lastPos
              val rootPos = backdropState.rootCoords?.takeIf { it.isAttached }?.positionInWindow()
                ?: backdropState.rootOffsetInWindow
              val dx = elemPos.x - rootPos.x
              val dy = elemPos.y - rootPos.y
              translate(left = -dx * sx, top = -dy * sy) {
                scale(scaleX = sx / layerScaleX, scaleY = sy / layerScaleY, pivot = Offset.Zero) {
                  drawLayer(layer)
                }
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
        .frozenCapsuleOverlay(cornerRadius = cornerRadius)
    )

    CompositionLocalProvider(LocalContentColor provides contentColor) {
      content()
    }
  }
}

@Composable
fun LiquidMenuOverlay(hostState: LiquidMenuHostState) {
  val fullOverlay = hostState.fullScreenOverlay
  if (fullOverlay != null) {
    Box(Modifier.fillMaxSize(), content = fullOverlay)
    return
  }
  val menu = hostState.activeMenu ?: return
  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current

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

  val scrimColor = Color.Black.copy(alpha = (if (isLight) 0.22f else 0.36f) * animAlpha)
  val menuLiquidTint = if (LiquidCapsuleConfig.isLiquidCapsuleSupported) {
    if (dynamic != null) {
      val base = if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
      val mix = when (dynamic.styleHint) {
        DynamicColorStyleHint.NEUTRAL -> 0.04f
        DynamicColorStyleHint.SOFT -> 0.09f
        DynamicColorStyleHint.BRIGHT -> 0.16f
        DynamicColorStyleHint.BOLD -> 0.14f
      }
      lerp(base, if (isLight) dynamic.primaryContainer else primary, mix)
        .copy(alpha = if (isLight) 0.62f else 0.64f)
    } else if (isLight) {
      lerp(Color(0xFFE6EFF7), primary, 0.09f).copy(alpha = 0.56f)
    } else {
      lerp(Color(0xFF050A0F), primary, 0.14f).copy(alpha = 0.58f)
    }
  } else {
    dynamic?.surfaceContainerHigh ?: if (isLight) {
      lerp(MaterialTheme.colors.surface, primary, 0.06f)
    } else {
      lerp(MaterialTheme.colors.surface, primary, 0.13f)
    }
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

  if (!expanded) return

  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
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
  val popupTint = if (dynamic != null) {
    dynamic.surfaceContainerHigh.copy(alpha = if (LiquidCapsuleConfig.isLiquidCapsuleSupported) 0.95f else 1f)
  } else if (LiquidCapsuleConfig.isLiquidCapsuleSupported) {
    if (isLight) {
      lerp(Color(0xFFE6EFF7), primary, 0.10f).copy(alpha = 0.94f)
    } else {
      lerp(Color(0xFF0A1219), primary, 0.14f).copy(alpha = 0.95f)
    }
  } else {
    if (isLight) {
      lerp(MaterialTheme.colors.surface, primary, 0.06f)
    } else {
      lerp(MaterialTheme.colors.surface, primary, 0.13f)
    }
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
// LIQUID SETTINGS: ДИНАМИЧЕСКОЕ ОТРАЖЕНИЕ ВЕРХНИХ И НИЖНИХ ПУНКТОВ НА ОБОДКАХ
// =====================================================================
@Stable
class LiquidSettingsCardEntry(
  val cornerRadiusPx: Float,
  val rimWidthPx: Float
) {
  var coordinates by mutableStateOf<LayoutCoordinates?>(null)
  var cardWidthPx by mutableFloatStateOf(0f)
  var cardHeightPx by mutableFloatStateOf(0f)
}

@Stable
class LiquidSettingsState(val backdrop: ChatBackdropState) {
  val cards = mutableStateMapOf<Any, LiquidSettingsCardEntry>()

  fun updateCard(
    id: Any,
    coordinates: LayoutCoordinates,
    cornerRadiusPx: Float,
    rimWidthPx: Float
  ) {
    val w = coordinates.size.width.toFloat()
    val h = coordinates.size.height.toFloat()
    val existing = cards[id]
    if (existing != null && existing.cornerRadiusPx == cornerRadiusPx && existing.rimWidthPx == rimWidthPx) {
      if (existing.coordinates !== coordinates) existing.coordinates = coordinates
      if (existing.cardWidthPx != w) existing.cardWidthPx = w
      if (existing.cardHeightPx != h) existing.cardHeightPx = h
    } else {
      cards[id] = LiquidSettingsCardEntry(
        cornerRadiusPx = cornerRadiusPx,
        rimWidthPx = rimWidthPx
      ).apply {
        this.coordinates = coordinates
        this.cardWidthPx = w
        this.cardHeightPx = h
      }
    }
  }

  fun removeCard(id: Any) {
    cards.remove(id)
  }
}

val LocalLiquidSettings = staticCompositionLocalOf<LiquidSettingsState?> { null }

@Composable
fun rememberLiquidSettingsState(
  backdrop: ChatBackdropState = rememberChatBackdropState()
): LiquidSettingsState = remember(backdrop) { LiquidSettingsState(backdrop) }

@Composable
fun LiquidSettingsHost(
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit
) {
  val settingsState = rememberLiquidSettingsState()
  val menuHostState = rememberLiquidMenuHostState()

  CompositionLocalProvider(
    LocalChatBackdrop provides settingsState.backdrop,
    LocalLiquidSettings provides settingsState,
    LocalLiquidMenuHost provides menuHostState
  ) {
    Box(modifier = modifier.fillMaxSize()) {
      CompositionLocalProvider(LocalInsideBackdropCapture provides true) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .captureChatBackdrop(settingsState.backdrop),
          content = content
        )
      }
      LiquidSettingsRimOverlay(
        settingsState = settingsState,
        paused = menuHostState.fullScreenOverlay != null
      )
      LiquidMenuOverlay(menuHostState)
    }
  }
}

@Composable
fun LiquidSettingsCard(
  modifier: Modifier = Modifier,
  cornerRadius: Dp = 26.dp,
  rimWidth: Dp = 8.dp,
  backgroundColor: Color? = null,
  content: @Composable ColumnScope.() -> Unit
) {
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val dynamic = LocalFlexDynamicPalette.current
  val shape = RoundedCornerShape(cornerRadius)

  if (!LiquidCapsuleConfig.isLiquidCapsuleSupported) {
    val m3Surface = backgroundColor?.copy(alpha = 1f) ?: if (dynamic != null) {
      if (isLight) dynamic.surfaceContainerLowest else dynamic.surfaceContainer
    } else if (isLight) {
      lerp(MaterialTheme.colors.surface, primary, 0.055f)
    } else {
      lerp(MaterialTheme.colors.surface, primary, 0.11f)
    }
    val m3Border = dynamic?.outlineVariant?.copy(alpha = if (isLight) 0.45f else 0.35f)
      ?: MaterialTheme.colors.onSurface.copy(alpha = if (isLight) 0.08f else 0.10f)

    Column(
      modifier = modifier
        .clip(shape)
        .background(m3Surface)
        .border(width = 1.dp, color = m3Border, shape = shape)
        .frozenCapsuleOverlay(cornerRadius = cornerRadius),
      content = content
    )
    return
  }

  val settingsState = LocalLiquidSettings.current
  val cardId = remember { Any() }
  val density = LocalDensity.current

  val cornerRadiusPx = with(density) { cornerRadius.toPx() }
  val rimWidthPx = with(density) { rimWidth.toPx() }

  val hasRimShader = remember { SettingsRimShaderHolder().supportsRimShader } && settingsState != null

  val tertiaryAccent = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary ?: primary
  val cardSurface = backgroundColor ?: if (dynamic != null) {
    if (isLight) {
      dynamic.surfaceContainerLowest.copy(alpha = 0.92f)
    } else {
      dynamic.surfaceContainer.copy(alpha = 0.90f)
    }
  } else if (isLight) {
    lerp(Color.White, primary, 0.045f).copy(alpha = 0.90f)
  } else {
    lerp(MaterialTheme.colors.surface, primary, 0.11f).copy(alpha = 0.88f)
  }

  val innerSheenBrush = remember(isLight, primary, tertiaryAccent) {
    Brush.verticalGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.28f),
          Color.Transparent,
          tertiaryAccent.copy(alpha = 0.045f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.055f),
          Color.Transparent,
          tertiaryAccent.copy(alpha = 0.075f)
        )
      }
    )
  }

  val fallbackBorderBrush = remember(isLight, primary, tertiaryAccent, hasRimShader) {
    val alphaMult = if (hasRimShader) 0.36f else 0.80f
    Brush.verticalGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.85f * alphaMult),
          primary.copy(alpha = 0.16f * alphaMult),
          tertiaryAccent.copy(alpha = 0.30f * alphaMult)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.24f * alphaMult),
          primary.copy(alpha = 0.14f * alphaMult),
          tertiaryAccent.copy(alpha = 0.28f * alphaMult)
        )
      }
    )
  }

  if (settingsState != null) {
    DisposableEffect(settingsState, cardId) {
      onDispose { settingsState.removeCard(cardId) }
    }
  }

  Column(
    modifier = modifier
      .clip(shape)
      .onGloballyPositioned { coords ->
        if (settingsState != null && coords.isAttached && coords.size.width > 0 && coords.size.height > 0) {
          settingsState.updateCard(
            id = cardId,
            coordinates = coords,
            cornerRadiusPx = cornerRadiusPx,
            rimWidthPx = rimWidthPx
          )
        }
      }
      .background(cardSurface)
      .background(innerSheenBrush)
      .border(width = 0.85.dp, brush = fallbackBorderBrush, shape = shape)
      .frozenCapsuleOverlay(cornerRadius = cornerRadius),
    content = content
  )
}

@Composable
fun LiquidSettingsRimOverlay(
  settingsState: LiquidSettingsState,
  paused: Boolean = false
) {
  if (!LiquidCapsuleConfig.isLiquidCapsuleSupported) return
  val supportsRim = remember { SettingsRimShaderHolder().supportsRimShader }
  if (!supportsRim || paused || BackdropCaptureLock.suspendCount > 0) return

  val backdrop = settingsState.backdrop
  val hasCards = settingsState.cards.isNotEmpty()
  if (hasCards) {
    DisposableEffect(backdrop) {
      backdrop.acquireConsumer()
      onDispose { backdrop.releaseConsumer() }
    }
  }

  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val density = LocalDensity.current
  val isLight = MaterialTheme.colors.isLight
  val isDarkFloat = if (isLight) 0f else 1f
  val primary = MaterialTheme.colors.primary
  
    val bleedXDp = if (ultraMode) 14.dp else 8.dp
  val bleedYDp = if (ultraMode) 46.dp else 20.dp
  val bleedXPx = with(density) { bleedXDp.toPx() }
  val bleedYPx = with(density) { bleedYDp.toPx() }

  var overlayCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .clipToBounds()
      .onGloballyPositioned { coords ->
        if (coords.isAttached && overlayCoords !== coords) {
          overlayCoords = coords
        }
      }
  ) {
    settingsState.cards.entries.forEach { (cardId, entry) ->
      val cardW = entry.cardWidthPx
      val cardH = entry.cardHeightPx
      if (cardW <= 0f || cardH <= 0f) return@forEach

      key(cardId) {
        val rimShaderHolder = remember { SettingsRimShaderHolder() }
        val totalW = cardW + bleedXPx * 2f
        val totalH = cardH + bleedYPx * 2f
        val rimScale = LiquidCapsuleConfig.resolveSurfaceScale(totalW, totalH, ultraMode)
        val sw = (totalW * rimScale).roundToInt().coerceAtLeast(1)
        val sh = (totalH * rimScale).roundToInt().coerceAtLeast(1)
        val sx = sw.toFloat() / totalW
        val sy = sh.toFloat() / totalH
        val uniformScale = minOf(sx, sy)

        Box(
          modifier = Modifier
            .size(
              width = with(density) { sw.toDp() },
              height = with(density) { sh.toDp() }
            )
            .graphicsLayer {
              @Suppress("UNUSED_VARIABLE")
              val scrollSync = backdrop.scrollTick
              @Suppress("UNUSED_VARIABLE")
              val imeSync = backdrop.imeChangeVersion
              @Suppress("UNUSED_VARIABLE")
              val frostSync = FrozenHolidayConfig.effectiveFrostLevel
              @Suppress("UNUSED_VARIABLE")
              val crackSync = LiquidCapsuleConfig.crackVersion
              val flowPhase = backdrop.flowPhase
              val c = entry.coordinates
              val o = overlayCoords
              if (c == null || !c.isAttached || o == null || !o.isAttached) {
                alpha = 0f
                return@graphicsLayer
              }

              val pos = c.positionInWindow()
              val oPos = o.positionInWindow()
              val relLeft = pos.x - oPos.x
              val relTop = pos.y - oPos.y
              val oH = o.size.height.toFloat()

              if (relTop + cardH < -bleedYPx || relTop > oH + bleedYPx) {
                alpha = 0f
                return@graphicsLayer
              }

              alpha = 1f
              transformOrigin = TransformOrigin(0f, 0f)
              scaleX = totalW / sw.toFloat()
              scaleY = totalH / sh.toFloat()
              translationX = relLeft - bleedXPx
              translationY = relTop - bleedYPx
              clip = true
              renderEffect = if (size.width > 1f && size.height > 1f) {
                rimShaderHolder.buildRimReflectionEffect(
                  totalWidthPx = size.width,
                  totalHeightPx = size.height,
                  cardWidthPx = cardW * sx,
                  cardHeightPx = cardH * sy,
                  bleedXPx = bleedXPx * sx,
                  bleedYPx = bleedYPx * sy,
                  cornerRadiusPx = entry.cornerRadiusPx * uniformScale,
                  rimWidthPx = entry.rimWidthPx * uniformScale,
                  flowPhase = flowPhase,
                  inertia = backdrop.sloshOffsetY,
                  energy = backdrop.fluidEnergy,
                  primaryR = primary.red,
                  primaryG = primary.green,
                  primaryB = primary.blue,
                  isDark = isDarkFloat,
                  ultraMode = ultraMode
                )
              } else {
                null
              }
            }
            .drawBehind {
              @Suppress("UNUSED_VARIABLE")
              val drawSync = backdrop.scrollTick
              @Suppress("UNUSED_VARIABLE")
              val imeSync = backdrop.imeChangeVersion
              @Suppress("UNUSED_VARIABLE")
              val settledSync = backdrop.imeSettledTick

              val c = entry.coordinates
              val o = overlayCoords
              if (c == null || !c.isAttached || o == null || !o.isAttached) return@drawBehind

              val pos = c.positionInWindow()
              val oPos = o.positionInWindow()
              val relTop = pos.y - oPos.y
              val oH = o.size.height.toFloat()
              if (relTop + cardH < -bleedYPx || relTop > oH + bleedYPx) return@drawBehind

              val layer = backdrop.layer
              if (!backdrop.isRecording && backdrop.hasRecordedFrame && layer.size.width > 0 && layer.size.height > 0) {
                val rootPos = backdrop.rootCoords?.takeIf { it.isAttached }?.positionInWindow()
                  ?: backdrop.rootOffsetInWindow
                val dx = (pos.x - bleedXPx) - rootPos.x
                val dy = (pos.y - bleedYPx) - rootPos.y
                val layerScaleX = backdrop.recordedScaleX.coerceAtLeast(0.05f)
                val layerScaleY = backdrop.recordedScaleY.coerceAtLeast(0.05f)
                translate(left = -dx * sx, top = -dy * sy) {
                  scale(scaleX = sx / layerScaleX, scaleY = sy / layerScaleY, pivot = Offset.Zero) {
                    drawLayer(layer)
                  }
                }
              }
            }
        )
      }
    }
  }
}

// =====================================================================
// LIQUID SWITCH: ВЯЗКАЯ ЖИДКОСТЬ (ANDROID 13+) / M3 EXPRESSIVE (ANDROID <= 12)
// =====================================================================
@Composable
fun LiquidSwitch(
  checked: Boolean,
  onCheckedChange: ((Boolean) -> Unit)?,
  modifier: Modifier = Modifier,
  enabled: Boolean = true
) {
  val isLiquidSupported = LiquidCapsuleConfig.isLiquidCapsuleSupported
  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val onPrimary = MaterialTheme.colors.onPrimary
  val onSurface = MaterialTheme.colors.onSurface
  val dynamic = LocalFlexDynamicPalette.current
  val boldAccent = dynamic?.takeIf { it.hasContrastingTertiary }?.tertiary ?: primary

  val progress by animateFloatAsState(
    targetValue = if (checked) 1f else 0f,
    animationSpec = spring(dampingRatio = 0.62f, stiffness = 360f),
    label = "LiquidSwitchProgress"
  )
  val midFlightStretch = (1f - abs(progress * 2f - 1f)).coerceIn(0f, 1f)

  val trackColor by animateColorAsState(
    targetValue = when {
      !enabled -> onSurface.copy(alpha = 0.14f)
      checked -> if (isLiquidSupported) primary.copy(alpha = if (isLight) 0.88f else 0.84f) else primary
      dynamic != null -> dynamic.surfaceContainerHigh.copy(alpha = if (isLiquidSupported) 0.82f else 1f)
      isLiquidSupported -> lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.14f else 0.20f)
        .copy(alpha = if (isLight) 0.78f else 0.72f)
      else -> lerp(MaterialTheme.colors.surface, primary, if (isLight) 0.08f else 0.14f)
    },
    animationSpec = tween(220),
    label = "LiquidSwitchTrackColor"
  )

  val trackBorderColor by animateColorAsState(
    targetValue = when {
      !enabled -> onSurface.copy(alpha = 0.12f)
      checked -> if (isLiquidSupported) lerp(primary, Color.White, 0.35f).copy(alpha = 0.65f) else primary
      isLiquidSupported -> primary.copy(alpha = if (isLight) 0.32f else 0.38f)
      else -> onSurface.copy(alpha = if (isLight) 0.38f else 0.44f)
    },
    animationSpec = tween(220),
    label = "LiquidSwitchBorderColor"
  )

  val thumbBaseColor by animateColorAsState(
    targetValue = when {
      !enabled -> onSurface.copy(alpha = 0.38f)
      checked -> if (isLiquidSupported) lerp(onPrimary, Color.White, 0.4f) else onPrimary
      isLiquidSupported -> lerp(onSurface, primary, 0.28f).copy(alpha = if (isLight) 0.72f else 0.82f)
      else -> onSurface.copy(alpha = if (isLight) 0.56f else 0.68f)
    },
    animationSpec = tween(200),
    label = "LiquidSwitchThumbColor"
  )

  val trackWidth = if (isLiquidSupported) 54.dp else 52.dp
  val trackHeight = 32.dp
  val interactionSource = remember { MutableInteractionSource() }

  val toggleModifier = if (onCheckedChange != null) {
    Modifier.toggleable(
      value = checked,
      enabled = enabled,
      role = Role.Switch,
      interactionSource = interactionSource,
      indication = null,
      onValueChange = { next ->
        RichHaptics.perform(if (next) HapticPattern.SELECTION_CHANGE else HapticPattern.TICK)
        onCheckedChange(next)
      }
    )
  } else {
    Modifier
  }

  val pillShape = RoundedCornerShape(percent = 50)

  if (!isLiquidSupported) {
    Box(
      modifier = modifier
        .size(width = trackWidth, height = trackHeight)
        .clip(pillShape)
        .then(toggleModifier)
        .background(trackColor)
        .then(
          if (!checked) Modifier.border(width = 1.8.dp, color = trackBorderColor, shape = pillShape)
          else Modifier
        ),
      contentAlignment = Alignment.CenterStart
    ) {
      val thumbHeight = 16.dp + (8.dp * progress) - (1.dp * midFlightStretch)
      val thumbWidth = thumbHeight + (5.dp * midFlightStretch)
      val horizontalPad = 8.dp - (4.dp * progress)
      val maxOffset = (trackWidth - 8.dp - thumbWidth).coerceAtLeast(0.dp)
      val thumbOffsetX = horizontalPad + (maxOffset - horizontalPad) * progress

      Box(
        modifier = Modifier
          .offset(x = thumbOffsetX)
          .size(width = thumbWidth, height = thumbHeight)
          .clip(pillShape)
          .background(thumbBaseColor)
      )
    }
    return
  }

  val trackSheen = remember(isLight, primary) {
    Brush.verticalGradient(
      colors = listOf(
        Color.Black.copy(alpha = if (isLight) 0.08f else 0.22f),
        Color.Transparent,
        Color.White.copy(alpha = if (isLight) 0.30f else 0.12f)
      )
    )
  }

  val thumbSheen = remember(checked, primary, boldAccent) {
    Brush.verticalGradient(
      colors = listOf(
        Color.White.copy(alpha = if (checked) 0.65f else 0.42f),
        Color.Transparent,
        (if (checked) boldAccent else primary).copy(alpha = if (checked) 0.20f else 0.12f)
      )
    )
  }

  Box(
    modifier = modifier
      .size(width = trackWidth, height = trackHeight)
      .clip(pillShape)
      .then(toggleModifier)
      .background(trackColor)
      .background(trackSheen)
      .border(width = 1.dp, color = trackBorderColor, shape = pillShape),
    contentAlignment = Alignment.CenterStart
  ) {
    val thumbHeight = 20.dp + (4.dp * progress) - (1.5.dp * midFlightStretch)
    val thumbWidth = thumbHeight + (7.dp * midFlightStretch)
    val horizontalPad = 4.dp
    val maxOffset = (trackWidth - horizontalPad * 2 - thumbWidth).coerceAtLeast(0.dp)
    val thumbOffsetX = horizontalPad + maxOffset * progress

    Box(
      modifier = Modifier
        .offset(x = thumbOffsetX)
        .size(width = thumbWidth, height = thumbHeight)
        .shadow(elevation = if (checked) 4.dp else 1.5.dp, shape = pillShape, clip = false)
        .clip(pillShape)
        .background(thumbBaseColor)
        .background(thumbSheen)
        .border(
          width = 0.75.dp,
          color = Color.White.copy(alpha = if (checked) 0.85f else 0.45f),
          shape = pillShape
        )
    )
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

    if (clampedProgress != null && activeEndX + trackGapPx < width - strokePx) {
      drawLine(
        color = trackColor,
        start = Offset(activeEndX + trackGapPx, centerY),
        end = Offset(width - strokePx * 0.5f, centerY),
        strokeWidth = strokePx,
        cap = StrokeCap.Round
      )
    }

    if (activeEndX > strokePx) {
      wavePath.reset()
      val stepPx = 2.5f
      var x = strokePx * 0.5f
      val endX = (activeEndX - strokePx * 0.5f).coerceAtLeast(x)
      var first = true

      while (x <= endX) {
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
