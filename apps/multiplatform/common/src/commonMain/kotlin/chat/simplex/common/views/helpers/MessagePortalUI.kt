package chat.simplex.common.views.helpers

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import chat.simplex.common.model.*
import chat.simplex.common.platform.*
import chat.simplex.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.*

@Stable
data class PortalFlightItem(
  val flightId: Long,
  val previewText: String,
  val mediaLabel: String?,
  val startInWindow: Offset?,
  val delayMs: Long
)

@Stable
class MessagePortalController {
  var isPortalOpen by mutableStateOf(false)
    private set

  var portalTargetInWindow by mutableStateOf<Offset?>(null)
  var paperclipCenterXInWindow by mutableStateOf<Float?>(null)
    private set

  var absorptionPulseTick by mutableIntStateOf(0)
    private set

  val activeFlights = mutableStateListOf<PortalFlightItem>()
  private val itemCentersInWindow = HashMap<Long, Offset>()
  private var nextFlightId = 1L

  fun updatePaperclipCenterX(centerX: Float) {
    val prev = paperclipCenterXInWindow
    if (prev == null || abs(prev - centerX) > 1f) {
      paperclipCenterXInWindow = centerX
    }
  }

  fun registerItemCenter(itemId: Long, centerInWindow: Offset) {
    itemCentersInWindow[itemId] = centerInWindow
  }

  fun unregisterItemCenter(itemId: Long) {
    itemCentersInWindow.remove(itemId)
  }

  fun openPortal() {
    isPortalOpen = true
  }

  fun closePortal() {
    isPortalOpen = false
  }

  fun launchFlights(chatInfo: ChatInfo, items: List<ChatItem>) {
    if (items.isEmpty()) return
    // Ограничиваем до 5 визуальных «капсул» за раз, чтобы анимация оставалась плавной
    val visualItems = items.take(5)
    visualItems.forEachIndexed { idx, item ->
      val media = MessagePortalManager.extractMediaLabel(item)
      val snippet = item.content.text.trim().replace("\n", " ").take(42).ifEmpty { media ?: "Message" }
      activeFlights.add(
        PortalFlightItem(
          flightId = nextFlightId++,
          previewText = snippet,
          mediaLabel = media,
          startInWindow = itemCentersInWindow[item.id],
          delayMs = idx * 75L
        )
      )
    }
  }

  fun onFlightArrived(flightId: Long) {
    absorptionPulseTick++
    activeFlights.removeAll { it.flightId == flightId }
  }

  fun resetForChat() {
    isPortalOpen = false
    activeFlights.clear()
    itemCentersInWindow.clear()
  }
}

val LocalMessagePortalController = staticCompositionLocalOf<MessagePortalController?> { null }

// =====================================================================
// КРУГЛЫЙ ЛОГОТИП ПОРТАЛА С ДИНАМИЧЕСКИМИ ПЛАВАЮЩИМИ КРАЯМИ
// =====================================================================
@Composable
fun PortalLogoCanvas(
  size: Dp,
  pulseIntensity: Float = 0f,
  modifier: Modifier = Modifier
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value

  val infinite = rememberInfiniteTransition(label = "PortalFloat")
  val phase by infinite.animateFloat(
    initialValue = 0f,
    targetValue = (2.0 * PI).toFloat(),
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = if (ultraMode) 3600 else 4400, easing = LinearEasing),
      repeatMode = RepeatMode.Restart
    ),
    label = "PortalPhase"
  )

  val secondaryTint = remember(primary, isLight, ultraMode) {
    if (ultraMode) lerp(primary, Color(0xFF70E1FF), 0.42f)
    else lerp(primary, if (isLight) Color(0xFF42A5F5) else Color(0xFF90CAF9), 0.34f)
  }
  val highlightTint = remember(primary, isLight) {
    if (isLight) Color.White else lerp(Color.White, primary, 0.22f)
  }

  val outerPath = remember { Path() }
  val innerPath = remember { Path() }

  Canvas(modifier = modifier.size(size)) {
    val cx = this.size.width * 0.5f
    val cy = this.size.height * 0.5f
    val minDim = this.size.minDimension
    val baseRadius = minDim * (0.37f + pulseIntensity * 0.045f)
    val wobbleBase = minDim * (if (ultraMode) 0.042f else 0.034f)
    val wobbleAmp = wobbleBase + minDim * 0.042f * pulseIntensity
    val steps = 72
    val twoPi = (2.0 * PI).toFloat()

    // 1. Внешнее мягкое свечение портала
    drawCircle(
      brush = Brush.radialGradient(
        colors = listOf(
          primary.copy(alpha = (if (isLight) 0.22f else 0.30f) + pulseIntensity * 0.22f),
          secondaryTint.copy(alpha = (if (isLight) 0.08f else 0.12f) + pulseIntensity * 0.12f),
          Color.Transparent
        ),
        center = Offset(cx, cy),
        radius = minDim * 0.52f
      ),
      radius = minDim * 0.52f,
      center = Offset(cx, cy)
    )

    // 2. Внешний плавающий органический контур
    outerPath.reset()
    for (i in 0..steps) {
      val a = (i.toFloat() / steps.toFloat()) * twoPi
      val wave = sin(a * 3f + phase) * wobbleAmp +
        cos(a * 5f - phase * 2f) * (wobbleAmp * 0.52f) +
        sin(a * 2f - phase) * (wobbleAmp * 0.38f)
      val r = baseRadius + wave
      val x = cx + cos(a) * r
      val y = cy + sin(a) * r
      if (i == 0) outerPath.moveTo(x, y) else outerPath.lineTo(x, y)
    }
    outerPath.close()

    // 3. Внутренний противофазный плавающий контур
    innerPath.reset()
    val innerBase = baseRadius * 0.78f
    for (i in 0..steps) {
      val a = (i.toFloat() / steps.toFloat()) * twoPi
      val wave = cos(a * 3f - phase * 2f) * (wobbleAmp * 0.75f) +
        sin(a * 4f + phase) * (wobbleAmp * 0.45f)
      val r = innerBase + wave
      val x = cx + cos(a) * r
      val y = cy + sin(a) * r
      if (i == 0) innerPath.moveTo(x, y) else innerPath.lineTo(x, y)
    }
    innerPath.close()

    // Глубокий центр портала
    drawPath(
      path = outerPath,
      brush = Brush.radialGradient(
        colors = listOf(
          lerp(primary, Color(0xFF070C14), if (isLight) 0.45f else 0.72f).copy(alpha = 0.72f),
          primary.copy(alpha = 0.24f),
          Color.Transparent
        ),
        center = Offset(cx, cy),
        radius = baseRadius * 1.15f
      )
    )

    // Плавающий край #1 (главный вихревой ободок)
    val ringSweep = Brush.sweepGradient(
      colors = listOf(primary, secondaryTint, highlightTint, primary),
      center = Offset(cx, cy)
    )
    rotate(degrees = (phase * 180f / PI.toFloat()), pivot = Offset(cx, cy)) {
      drawPath(
        path = outerPath,
        brush = ringSweep,
        style = Stroke(
          width = (minDim * 0.088f).coerceAtLeast(1.8.dp.toPx()),
          cap = StrokeCap.Round,
          join = StrokeJoin.Round
        )
      )
    }

    // Плавающий край #2 (тонкий внутренний вихрь)
    rotate(degrees = -(phase * 180f / PI.toFloat()) * 1.4f, pivot = Offset(cx, cy)) {
      drawPath(
        path = innerPath,
        color = secondaryTint.copy(alpha = 0.65f + pulseIntensity * 0.25f),
        style = Stroke(
          width = (minDim * 0.052f).coerceAtLeast(1.2.dp.toPx()),
          cap = StrokeCap.Round,
          join = StrokeJoin.Round
        )
      )

      // Три дуги затягивания внутри портала
      val arcRadius = innerBase * 0.68f
      val arcRectTopLeft = Offset(cx - arcRadius, cy - arcRadius)
      val arcRectSize = Size(arcRadius * 2f, arcRadius * 2f)
      for (k in 0 until 3) {
        drawArc(
          color = highlightTint.copy(alpha = 0.68f + pulseIntensity * 0.25f),
          startAngle = k * 120f,
          sweepAngle = 58f,
          useCenter = false,
          topLeft = arcRectTopLeft,
          size = arcRectSize,
          style = Stroke(width = (minDim * 0.044f).coerceAtLeast(1.1.dp.toPx()), cap = StrokeCap.Round)
        )
      }
    }

    // Ядро портала
    drawCircle(
      color = highlightTint.copy(alpha = 0.48f + pulseIntensity * 0.45f),
      radius = minDim * (0.075f + pulseIntensity * 0.04f),
      center = Offset(cx, cy)
    )
  }
}

// =====================================================================
// ПЛАВАЮЩАЯ КНОПКА PORTAL НАД СКРЕПКОЙ (БЕЗ СЧЁТЧИКА)
// =====================================================================
@Composable
fun BoxScope.MessagePortalFloatingButton(
  controller: MessagePortalController,
  bottomPadding: Dp
) {
  val density = LocalDensity.current
  val primary = MaterialTheme.colors.primary
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val backdrop = LocalChatBackdrop.current

  val buttonSize = 48.dp
  val buttonSizePx = with(density) { buttonSize.toPx() }
  val defaultStartPx = with(density) { 11.dp.toPx() }
  val minStartPx = with(density) { 8.dp.toPx() }
  val maxStartPx = with(density) { 96.dp.toPx() }

  var containerOriginX by remember { mutableFloatStateOf(0f) }

  // Точное выравнивание по центру кнопки "Скрепка"
  val targetStartPx = controller.paperclipCenterXInWindow?.let { clipCenterX ->
    (clipCenterX - containerOriginX - buttonSizePx * 0.5f).coerceIn(minStartPx, maxStartPx)
  } ?: defaultStartPx

  val animatedStartPx by animateFloatAsState(
    targetValue = targetStartPx,
    animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
    label = "PortalAlignX"
  )

  // Импульс поглощения, когда сообщение влетает в портал
  val pulseAnim = remember { Animatable(0f) }
  val rippleAnim = remember { Animatable(0f) }
  LaunchedEffect(controller.absorptionPulseTick) {
    if (controller.absorptionPulseTick > 0) {
      RichHaptics.perform(HapticPattern.SUCCESS)
      backdrop?.pushMotionDelta(if (ultraMode) 36f else 22f)
      launch {
        pulseAnim.snapTo(1f)
        pulseAnim.animateTo(
          targetValue = 0f,
          animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing)
        )
      }
      launch {
        rippleAnim.snapTo(0.01f)
        rippleAnim.animateTo(
          targetValue = 1f,
          animationSpec = tween(durationMillis = 560, easing = LinearOutSlowInEasing)
        )
        rippleAnim.snapTo(0f)
      }
    }
  }

  val interaction = remember { MutableInteractionSource() }
  val scaleBoost = 1f + pulseAnim.value * 0.16f

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .align(Alignment.BottomStart)
      .onGloballyPositioned { coords ->
        if (coords.isAttached) {
          val x = coords.positionInWindow().x
          if (abs(containerOriginX - x) > 0.5f) containerOriginX = x
        }
      }
      .padding(bottom = bottomPadding)
  ) {
    Box(
      modifier = Modifier
        .offset { IntOffset(animatedStartPx.roundToInt(), 0) }
        .size(buttonSize)
        .graphicsLayer {
          scaleX = scaleBoost
          scaleY = scaleBoost
        }
        .onGloballyPositioned { coords ->
          if (coords.isAttached) {
            val pos = coords.positionInWindow()
            controller.portalTargetInWindow = Offset(
              x = pos.x + coords.size.width * 0.5f,
              y = pos.y + coords.size.height * 0.5f
            )
          }
        },
      contentAlignment = Alignment.Center
    ) {
      // Волна-вспышка вокруг портала при поглощении сообщения
      if (rippleAnim.value > 0f) {
        val rProg = rippleAnim.value
        Canvas(modifier = Modifier.size(buttonSize * 1.45f)) {
          val rad = (size.minDimension * 0.34f) + (size.minDimension * 0.24f * rProg)
          drawCircle(
            color = primary.copy(alpha = (1f - rProg) * 0.58f),
            radius = rad,
            style = Stroke(width = (2.8.dp.toPx() * (1f - rProg * 0.65f)).coerceAtLeast(1f))
          )
        }
      }

      LiquidGlassSurface(
        modifier = Modifier
          .size(buttonSize)
          .expressivePress(interaction, targetScale = 0.90f)
          .clickable(
            interactionSource = interaction,
            indication = null
          ) {
            RichHaptics.perform(HapticPattern.CLICK)
            controller.openPortal()
          },
        shape = CircleShape,
        cornerRadius = buttonSize / 2f,
        blurRadius = if (ultraMode) 3.8.dp else 5.2.dp,
        contentAlignment = Alignment.Center
      ) {
        PortalLogoCanvas(
          size = 36.dp,
          pulseIntensity = pulseAnim.value
        )
      }
    }
  }
}

// =====================================================================
// ОВЕРЛЕЙ ПЛАВНОГО ПОЛЁТА СООБЩЕНИЙ В КНОПКУ ПОРТАЛА
// =====================================================================
@Composable
fun BoxScope.MessagePortalFlightOverlay(controller: MessagePortalController) {
  if (controller.activeFlights.isEmpty()) return

  var overlayOrigin by remember { mutableStateOf(Offset.Zero) }
  var overlaySize by remember { mutableStateOf(IntSize.Zero) }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .onGloballyPositioned { coords ->
        if (coords.isAttached) {
          val pos = coords.positionInWindow()
          if (overlayOrigin != pos) overlayOrigin = pos
          if (overlaySize != coords.size) overlaySize = coords.size
        }
      }
  ) {
    controller.activeFlights.forEach { flight ->
      key(flight.flightId) {
        FlyingPortalMessageCapsule(
          flight = flight,
          overlayOrigin = overlayOrigin,
          overlaySize = overlaySize,
          targetInWindow = controller.portalTargetInWindow,
          onArrived = { controller.onFlightArrived(flight.flightId) }
        )
      }
    }
  }
}

@Composable
private fun FlyingPortalMessageCapsule(
  flight: PortalFlightItem,
  overlayOrigin: Offset,
  overlaySize: IntSize,
  targetInWindow: Offset?,
  onArrived: () -> Unit
) {
  val density = LocalDensity.current
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value

  val progress = remember { Animatable(0f) }
  var started by remember { mutableStateOf(false) }

  LaunchedEffect(flight.flightId) {
    if (flight.delayMs > 0L) delay(flight.delayMs)
    started = true
    progress.animateTo(
      targetValue = 1f,
      animationSpec = tween(durationMillis = 590, easing = CubicBezierEasing(0.32f, 0.0f, 0.22f, 1.0f))
    )
    onArrived()
  }

  if (!started || overlaySize.width <= 0 || overlaySize.height <= 0) return

  val fallbackStart = Offset(overlaySize.width * 0.56f, overlaySize.height * 0.52f)
  val startLocal = flight.startInWindow?.let { it - overlayOrigin } ?: fallbackStart
  val fallbackTarget = Offset(
    x = with(density) { 35.dp.toPx() },
    y = overlaySize.height - with(density) { 104.dp.toPx() }
  )
  val targetLocal = targetInWindow?.let { it - overlayOrigin } ?: fallbackTarget

  // Контрольная точка кривой Безье — мягкая дуга в сторону портала
  val ctrlX = (startLocal.x + targetLocal.x) * 0.5f + with(density) { 46.dp.toPx() }
  val ctrlY = min(startLocal.y, targetLocal.y) - with(density) { 82.dp.toPx() }

  val t = progress.value
  val oneMinusT = 1f - t
  val curX = oneMinusT * oneMinusT * startLocal.x + 2f * oneMinusT * t * ctrlX + t * t * targetLocal.x
  val curY = oneMinusT * oneMinusT * startLocal.y + 2f * oneMinusT * t * ctrlY + t * t * targetLocal.y

  // Плавное сжатие и вращение при втягивании в воронку портала
  val scale = if (t < 0.20f) {
    1f + (t / 0.20f) * 0.06f
  } else {
    val shrinkT = ((t - 0.20f) / 0.80f).coerceIn(0f, 1f)
    1.06f - shrinkT * shrinkT * 0.88f
  }
  val rotationDeg = -18f * t * t
  val alpha = if (t < 0.78f) 1f else ((1f - t) / 0.22f).coerceIn(0f, 1f)

  val capsuleW = 168.dp
  val capsuleH = 40.dp
  val halfW = with(density) { (capsuleW / 2f).toPx() }
  val halfH = with(density) { (capsuleH / 2f).toPx() }

  val shape = RoundedCornerShape(20.dp)
  val bgColor = if (isLight) {
    lerp(Color.White, primary, 0.16f).copy(alpha = 0.94f)
  } else {
    lerp(Color(0xFF101924), primary, 0.26f).copy(alpha = 0.94f)
  }

  // Лёгкий световой след вдоль траектории
  Canvas(modifier = Modifier.fillMaxSize()) {
    val tailT = (t - 0.14f).coerceAtLeast(0f)
    val om = 1f - tailT
    val prevX = om * om * startLocal.x + 2f * om * tailT * ctrlX + tailT * tailT * targetLocal.x
    val prevY = om * om * startLocal.y + 2f * om * tailT * ctrlY + tailT * tailT * targetLocal.y
    drawLine(
      brush = Brush.linearGradient(
        colors = listOf(Color.Transparent, primary.copy(alpha = alpha * (if (ultraMode) 0.55f else 0.38f))),
        start = Offset(prevX, prevY),
        end = Offset(curX, curY)
      ),
      start = Offset(prevX, prevY),
      end = Offset(curX, curY),
      strokeWidth = (5.dp.toPx() * scale).coerceAtLeast(2f),
      cap = StrokeCap.Round
    )
  }

  Box(
    modifier = Modifier
      .offset { IntOffset((curX - halfW).roundToInt(), (curY - halfH).roundToInt()) }
      .width(capsuleW)
      .height(capsuleH)
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
        rotationZ = rotationDeg
        this.alpha = alpha
      }
      .shadow(elevation = 8.dp, shape = shape, clip = false)
      .clip(shape)
      .background(bgColor)
      .border(1.dp, primary.copy(alpha = if (ultraMode) 0.72f else 0.48f), shape)
      .padding(horizontal = 12.dp),
    contentAlignment = Alignment.CenterStart
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
      PortalLogoCanvas(size = 18.dp, pulseIntensity = t)
      Text(
        text = flight.previewText,
        color = MaterialTheme.colors.onSurface,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

// =====================================================================
// ОТДЕЛЬНЫЙ ПОЛНОЭКРАННЫЙ РАЗДЕЛ «PORTAL» ДЛЯ ТЕКУЩЕГО ЧАТА
// =====================================================================
@Composable
fun BoxScope.MessagePortalScreenOverlay(
  controller: MessagePortalController,
  chatInfo: ChatInfo?,
  onJumpToMessage: (Long) -> Unit
) {
  AnimatedVisibility(
    visible = controller.isPortalOpen && chatInfo != null,
    enter = fadeIn(tween(220)) + slideInVertically(
      animationSpec = spring(dampingRatio = 0.82f, stiffness = 360f)
    ) { it / 8 },
    exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { it / 10 },
    modifier = Modifier.fillMaxSize()
  ) {
    if (chatInfo != null) {
      MessagePortalScreen(
        chatInfo = chatInfo,
        onClose = { controller.closePortal() },
        onJumpToMessage = { itemId ->
          controller.closePortal()
          onJumpToMessage(itemId)
        }
      )
    }
  }
}

@Composable
private fun MessagePortalScreen(
  chatInfo: ChatInfo,
  onClose: () -> Unit,
  onJumpToMessage: (Long) -> Unit
) {
  if (appPlatform.isAndroid) {
    BackHandler(onBack = onClose)
  }

  val allByChat by MessagePortalManager.entriesByChat.collectAsState()
  val entries = remember(allByChat, chatInfo.id) {
    allByChat[chatInfo.id].orEmpty()
  }
  val grouped = remember(entries) {
    entries.groupBy { formatPortalDateHeader(it.sentAtEpochMillis) }
  }

  val isLight = MaterialTheme.colors.isLight
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val clipboard = LocalClipboardManager.current

  val portalBackdrop = rememberChatBackdropState()
  val glassBlur = if (ultraMode) 3.8.dp else 5.8.dp
  val islandTint = if (isLight) {
    lerp(Color(0xFFF3FAFF), primary, 0.11f).copy(alpha = if (ultraMode) 0.30f else 0.50f)
  } else {
    lerp(Color(0xFF0A141C), primary, 0.15f).copy(alpha = if (ultraMode) 0.34f else 0.54f)
  }
  val cardTint = if (isLight) {
    lerp(Color.White, primary, 0.06f).copy(alpha = if (ultraMode) 0.72f else 0.86f)
  } else {
    lerp(Color(0xFF0D151F), primary, 0.12f).copy(alpha = if (ultraMode) 0.68f else 0.84f)
  }

  val bgTop = if (isLight) lerp(Color(0xFFEDF5FD), primary, 0.12f) else lerp(Color(0xFF0A111A), primary, 0.16f)
  val bgBottom = if (isLight) Color(0xFFF8FBFF) else Color(0xFF06090E)

  Box(
    modifier = Modifier
      .fillMaxSize()
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = {}
      )
  ) {
    // Фоновый слой для живого преломления Liquid Capsule / Ultra
    Box(
      modifier = Modifier
        .fillMaxSize()
        .captureChatBackdrop(portalBackdrop)
        .background(Brush.verticalGradient(colors = listOf(bgTop, bgBottom)))
    ) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val alphaTop = if (ultraMode) 0.22f else 0.14f
        drawCircle(
          brush = Brush.radialGradient(
            colors = listOf(primary.copy(alpha = alphaTop), Color.Transparent),
            center = Offset(size.width * 0.22f, size.height * 0.18f),
            radius = size.minDimension * 0.75f
          ),
          center = Offset(size.width * 0.22f, size.height * 0.18f),
          radius = size.minDimension * 0.75f
        )
        drawCircle(
          brush = Brush.radialGradient(
            colors = listOf(lerp(primary, Color(0xFF64D8FF), 0.35f).copy(alpha = alphaTop * 0.75f), Color.Transparent),
            center = Offset(size.width * 0.82f, size.height * 0.80f),
            radius = size.minDimension * 0.68f
          ),
          center = Offset(size.width * 0.82f, size.height * 0.80f),
          radius = size.minDimension * 0.68f
        )
      }
    }

    CompositionLocalProvider(LocalChatBackdrop provides portalBackdrop) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .statusBarsPadding()
          .navigationBarsPadding()
      ) {
        // Верхняя островная панель «Portal»
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          val backInteraction = remember { MutableInteractionSource() }
          LiquidGlassSurface(
            modifier = Modifier
              .size(46.dp)
              .expressivePress(backInteraction, targetScale = 0.91f)
              .clickable(interactionSource = backInteraction, indication = null) {
                RichHaptics.perform(HapticPattern.CLICK)
                onClose()
              },
            shape = CircleShape,
            cornerRadius = 23.dp,
            blurRadius = glassBlur,
            tintColor = islandTint,
            contentAlignment = Alignment.Center
          ) {
            Icon(
              imageVector = Icons.Default.ArrowBack,
              contentDescription = "Back",
              tint = primary
            )
          }

          LiquidGlassSurface(
            modifier = Modifier
              .weight(1f)
              .height(46.dp),
            shape = RoundedCornerShape(23.dp),
            cornerRadius = 23.dp,
            blurRadius = glassBlur,
            tintColor = islandTint,
            contentAlignment = Alignment.Center
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              modifier = Modifier.padding(horizontal = 14.dp)
            ) {
              PortalLogoCanvas(size = 24.dp)
              Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                  text = "Portal",
                  color = onSurface,
                  fontSize = 16.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1
                )
                Text(
                  text = chatInfo.displayName,
                  color = onSurface.copy(alpha = 0.60f),
                  fontSize = 11.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
          }

          if (entries.isNotEmpty()) {
            val clearInteraction = remember { MutableInteractionSource() }
            LiquidGlassSurface(
              modifier = Modifier
                .size(46.dp)
                .expressivePress(clearInteraction, targetScale = 0.91f)
                .clickable(interactionSource = clearInteraction, indication = null) {
                  RichHaptics.perform(HapticPattern.WARNING)
                  AlertManager.shared.showAlertDialog(
                    title = "Clear Portal?",
                    text = "Remove all saved messages from Portal for ${chatInfo.displayName}?",
                    confirmText = "Clear",
                    destructive = true,
                    onConfirm = {
                      MessagePortalManager.clearChat(chatInfo.id)
                    }
                  )
                },
              shape = CircleShape,
              cornerRadius = 23.dp,
              blurRadius = glassBlur,
              tintColor = islandTint,
              contentAlignment = Alignment.Center
            ) {
              Icon(
                painter = painterResource(MR.images.ic_delete),
                contentDescription = "Clear Portal",
                tint = Color.Red.copy(alpha = 0.85f),
                modifier = Modifier.size(20.dp)
              )
            }
          } else {
            Spacer(Modifier.size(46.dp))
          }
        }

        if (entries.isEmpty()) {
          // Пустое состояние раздела Portal
          Box(
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth()
              .padding(horizontal = 32.dp),
            contentAlignment = Alignment.Center
          ) {
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
              PortalLogoCanvas(size = 112.dp)
              Text(
                text = "Portal",
                color = onSurface,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
              )
              Text(
                text = "Select messages or long-press any message in this chat to send it into the Portal with its date.",
                color = onSurface.copy(alpha = 0.65f),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                lineHeight = 20.sp
              )
            }
          }
        } else {
          LazyColumn(
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            grouped.forEach { (dateHeader, dayEntries) ->
              item(key = "header_$dateHeader") {
                Box(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                  contentAlignment = Alignment.Center
                ) {
                  LiquidGlassSurface(
                    shape = RoundedCornerShape(percent = 50),
                    cornerRadius = 14.dp,
                    blurRadius = glassBlur,
                    tintColor = islandTint,
                    contentAlignment = Alignment.Center
                  ) {
                    Text(
                      text = dateHeader,
                      color = onSurface.copy(alpha = 0.82f),
                      fontSize = 12.sp,
                      fontWeight = FontWeight.SemiBold,
                      modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                    )
                  }
                }
              }

              items(dayEntries, key = { it.id }) { entry ->
                PortalSavedMessageCard(
                  entry = entry,
                  glassBlur = glassBlur,
                  cardTint = cardTint,
                  onJump = {
                    RichHaptics.perform(HapticPattern.CLICK)
                    onJumpToMessage(entry.chatItemId)
                  },
                  onCopy = {
                    val copyText = entry.text.ifEmpty { entry.mediaLabel.orEmpty() }
                    if (copyText.isNotEmpty()) {
                      RichHaptics.perform(HapticPattern.SUCCESS)
                      clipboard.setText(AnnotatedString(copyText))
                      showToast(generalGetString(MR.strings.copied))
                    }
                  },
                  onRemove = {
                    RichHaptics.perform(HapticPattern.TICK)
                    MessagePortalManager.removeEntry(chatInfo.id, entry.id)
                  }
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun PortalSavedMessageCard(
  entry: PortalMessageEntry,
  glassBlur: Dp,
  cardTint: Color,
  onJump: () -> Unit,
  onCopy: () -> Unit,
  onRemove: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val cardInteraction = remember { MutableInteractionSource() }

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .expressivePress(cardInteraction, targetScale = 0.985f)
      .clickable(interactionSource = cardInteraction, indication = null, onClick = onJump),
    shape = RoundedCornerShape(24.dp),
    cornerRadius = 24.dp,
    blurRadius = glassBlur,
    tintColor = cardTint
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text(
          text = entry.senderName,
          color = if (entry.isSentByMe) primary else onSurface,
          fontSize = 13.5.sp,
          fontWeight = FontWeight.Bold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        Text(
          text = formatPortalDateTime(entry.sentAtEpochMillis),
          color = onSurface.copy(alpha = 0.56f),
          fontSize = 11.5.sp,
          fontFamily = FontFamily.Monospace
        )
      }

      if (!entry.mediaLabel.isNullOrBlank()) {
        Box(
          modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(primary.copy(alpha = 0.14f))
            .padding(horizontal = 9.dp, vertical = 3.dp)
        ) {
          Text(
            text = entry.mediaLabel,
            color = primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }

      if (entry.text.isNotEmpty()) {
        Text(
          text = entry.text,
          color = onSurface.copy(alpha = 0.92f),
          fontSize = 14.5.sp,
          lineHeight = 20.sp,
          maxLines = 8,
          overflow = TextOverflow.Ellipsis
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
      ) {
        IconButton(onClick = onCopy, modifier = Modifier.size(34.dp)) {
          Icon(
            painter = painterResource(MR.images.ic_content_copy),
            contentDescription = "Copy",
            tint = onSurface.copy(alpha = 0.65f),
            modifier = Modifier.size(17.dp)
          )
        }
        IconButton(onClick = onJump, modifier = Modifier.size(34.dp)) {
          Icon(
            painter = painterResource(MR.images.ic_arrow_forward),
            contentDescription = "Go to message",
            tint = primary,
            modifier = Modifier.size(18.dp)
          )
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
          Icon(
            painter = painterResource(MR.images.ic_close),
            contentDescription = "Remove",
            tint = onSurface.copy(alpha = 0.55f),
            modifier = Modifier.size(17.dp)
          )
        }
      }
    }
  }
}
