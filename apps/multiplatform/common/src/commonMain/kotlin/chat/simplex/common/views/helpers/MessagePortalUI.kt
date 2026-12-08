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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import dev.icerock.moko.resources.compose.stringResource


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

  // false = в слоте Скрепка (вложения), true = в слоте Portal
  var isPortalButtonActive by mutableStateOf(false)
    private set

  // Открыта ли выезжающая кнопка переключения над скрепкой
  var isSwitcherExpanded by mutableStateOf(false)
    private set

  var portalTargetInWindow by mutableStateOf<Offset?>(null)
  var paperclipCenterInWindow by mutableStateOf<Offset?>(null)
    private set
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

  fun updatePaperclipAnchor(centerInWindow: Offset) {
    val prev = paperclipCenterInWindow
    if (prev == null || abs(prev.x - centerInWindow.x) > 0.5f || abs(prev.y - centerInWindow.y) > 0.5f) {
      paperclipCenterInWindow = centerInWindow
      paperclipCenterXInWindow = centerInWindow.x
      portalTargetInWindow = centerInWindow
    }
  }

  fun toggleSwitcher() {
    isSwitcherExpanded = !isSwitcherExpanded
  }

  fun dismissSwitcher() {
    isSwitcherExpanded = false
  }

  fun swapActiveButton() {
    isPortalButtonActive = !isPortalButtonActive
    isSwitcherExpanded = false
  }

  fun registerItemCenter(itemId: Long, centerInWindow: Offset) {
    itemCentersInWindow[itemId] = centerInWindow
  }

  fun unregisterItemCenter(itemId: Long) {
    itemCentersInWindow.remove(itemId)
  }

  fun openPortal() {
    isSwitcherExpanded = false
    isPortalOpen = true
  }

  fun closePortal() {
    isPortalOpen = false
  }

  fun launchFlights(chatInfo: ChatInfo, items: List<ChatItem>) {
    if (items.isEmpty()) return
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
    isSwitcherExpanded = false
    activeFlights.clear()
    itemCentersInWindow.clear()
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

    drawCircle(
      color = highlightTint.copy(alpha = 0.48f + pulseIntensity * 0.45f),
      radius = minDim * (0.075f + pulseIntensity * 0.04f),
      center = Offset(cx, cy)
    )
  }
}

// =====================================================================
// ФИРМЕННАЯ ИКОНКА SHARED PORTAL (ДВА СВЯЗАННЫХ ЖИДКИХ КОЛЬЦА ПОРТАЛА)
// =====================================================================
@Composable
fun SharedPortalLogoCanvas(
  size: Dp,
  modifier: Modifier = Modifier
) {
  val primary = MaterialTheme.colors.primary
  val isLight = MaterialTheme.colors.isLight
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value

  val infinite = rememberInfiniteTransition(label = "SharedPortalOrbit")
  val phase by infinite.animateFloat(
    initialValue = 0f,
    targetValue = (2.0 * PI).toFloat(),
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = if (ultraMode) 3800 else 4800, easing = LinearEasing),
      repeatMode = RepeatMode.Restart
    ),
    label = "SharedPortalPhase"
  )

  val secondaryTint = remember(primary, isLight, ultraMode) {
    if (ultraMode) lerp(primary, Color(0xFF64E8FF), 0.52f)
    else lerp(primary, if (isLight) Color(0xFF00ACC1) else Color(0xFF80DEEA), 0.45f)
  }
  val highlight = remember(primary, isLight) {
    if (isLight) Color.White else lerp(Color.White, primary, 0.20f)
  }

  Canvas(modifier = modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val minDim = this.size.minDimension
    val strokeW = (minDim * 0.088f).coerceAtLeast(1.6.dp.toPx())
    val ringR = minDim * 0.25f
    val sway = sin(phase) * (minDim * 0.028f)

    val leftCenter = Offset(w * 0.36f, h * 0.50f + sway)
    val rightCenter = Offset(w * 0.64f, h * 0.50f - sway)

    // Мягкое фоновое свечение
    drawCircle(
      brush = Brush.radialGradient(
        colors = listOf(primary.copy(alpha = 0.24f), Color.Transparent),
        center = Offset(w * 0.5f, h * 0.5f),
        radius = minDim * 0.52f
      ),
      radius = minDim * 0.52f,
      center = Offset(w * 0.5f, h * 0.5f)
    )

    // Левое кольцо (твой Portal)
    rotate(degrees = (phase * 180f / PI.toFloat()), pivot = leftCenter) {
      drawCircle(
        brush = Brush.sweepGradient(
          colors = listOf(primary, highlight, primary.copy(alpha = 0.72f), primary),
          center = leftCenter
        ),
        radius = ringR,
        center = leftCenter,
        style = Stroke(width = strokeW, cap = StrokeCap.Round)
      )
    }

    // Правое кольцо (Portal собеседника)
    rotate(degrees = -(phase * 180f / PI.toFloat()), pivot = rightCenter) {
      drawCircle(
        brush = Brush.sweepGradient(
          colors = listOf(secondaryTint, highlight, secondaryTint.copy(alpha = 0.72f), secondaryTint),
          center = rightCenter
        ),
        radius = ringR,
        center = rightCenter,
        style = Stroke(width = strokeW, cap = StrokeCap.Round)
      )
    }

    // Световая точка пересечения (мост передачи)
    drawCircle(
      color = highlight.copy(alpha = 0.85f),
      radius = minDim * 0.065f,
      center = Offset(w * 0.50f, h * 0.50f)
    )
  }
}

// =====================================================================
// КНОПКА-СЛОТ В ПАНЕЛИ ВВОДА: СКРЕПКА ⇄ PORTAL (УДЕРЖАНИЕ ДЛЯ ПЕРЕКЛЮЧЕНИЯ)
// =====================================================================
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PaperclipPortalSlotButton(
  portalController: MessagePortalController?,
  attachmentEnabled: Boolean,
  onAttachmentClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val primary = MaterialTheme.colors.primary
  val secondary = MaterialTheme.colors.secondary
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val backdrop = LocalChatBackdrop.current

  val isPortalActive = portalController?.isPortalButtonActive == true
  val pulseTick = portalController?.absorptionPulseTick ?: 0

  val pulseAnim = remember { Animatable(0f) }
  val rippleAnim = remember { Animatable(0f) }
  LaunchedEffect(pulseTick) {
    if (pulseTick > 0) {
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
  val canClick = if (isPortalActive) portalController != null else attachmentEnabled
  val canInteract = canClick || portalController != null

  Box(
    modifier = modifier
      .size(48.dp)
      .onGloballyPositioned { coords ->
        if (coords.isAttached) {
          val pos = coords.positionInWindow()
          portalController?.updatePaperclipAnchor(
            Offset(
              x = pos.x + coords.size.width * 0.5f,
              y = pos.y + coords.size.height * 0.5f
            )
          )
        }
      }
      .graphicsLayer {
        scaleX = scaleBoost
        scaleY = scaleBoost
      }
      .expressivePress(interaction, targetScale = 0.88f)
      .clip(CircleShape)
      .combinedClickable(
        enabled = canInteract,
        interactionSource = interaction,
        indication = LocalIndication.current,
        onClick = {
          if (portalController?.isSwitcherExpanded == true) {
            RichHaptics.perform(HapticPattern.TICK)
            portalController.dismissSwitcher()
            return@combinedClickable
          }
          if (isPortalActive) {
            RichHaptics.perform(HapticPattern.CLICK)
            portalController?.openPortal()
          } else if (attachmentEnabled) {
            onAttachmentClick()
          }
        },
        onLongClick = {
          if (portalController != null) {
            RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
            backdrop?.pushMotionDelta(if (ultraMode) -44f else -26f)
            portalController.toggleSwitcher()
          }
        }
      ),
    contentAlignment = Alignment.Center
  ) {
    if (rippleAnim.value > 0f) {
      val rProg = rippleAnim.value
      Canvas(modifier = Modifier.fillMaxSize()) {
        val rad = (size.minDimension * 0.28f) + (size.minDimension * 0.22f * rProg)
        drawCircle(
          color = primary.copy(alpha = (1f - rProg) * 0.62f),
          radius = rad,
          style = Stroke(width = (2.4.dp.toPx() * (1f - rProg * 0.65f)).coerceAtLeast(1f))
        )
      }
    }

    AnimatedContent(
      targetState = isPortalActive,
      transitionSpec = {
        (fadeIn(tween(180)) + scaleIn(
          initialScale = 0.62f,
          animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f)
        )) togetherWith (fadeOut(tween(120)) + scaleOut(targetScale = 0.62f))
      },
      label = "PaperclipPortalMorph"
    ) { showPortal ->
      if (showPortal) {
        PortalLogoCanvas(
          size = 34.dp,
          pulseIntensity = pulseAnim.value
        )
      } else {
        Icon(
          painterResource(MR.images.ic_attach_file_filled_500),
          contentDescription = stringResource(MR.strings.attach),
          tint = if (attachmentEnabled) primary else secondary,
          modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
        )
      }
    }
  }
}

// =====================================================================
// ВЫЕЗЖАЮЩАЯ КНОПКА ПЕРЕКЛЮЧЕНИЯ (СКРЕПКА ⇄ PORTAL) В СТИЛЕ LIQUID GLASS
// =====================================================================
@Composable
fun BoxScope.MessagePortalSwitcherOverlay(
  controller: MessagePortalController
) {
  val expanded = controller.isSwitcherExpanded
  val slideAnim = remember { Animatable(0f) }

  // Фиксируем иконку выезжающей кнопки на момент открытия, чтобы она не мигала во время сворачивания
  var emergingShowsPortal by remember { mutableStateOf(!controller.isPortalButtonActive) }

  LaunchedEffect(expanded) {
    if (expanded) {
      emergingShowsPortal = !controller.isPortalButtonActive
      slideAnim.animateTo(
        targetValue = 1f,
        animationSpec = spring(dampingRatio = 0.66f, stiffness = 380f)
      )
    } else {
      slideAnim.animateTo(
        targetValue = 0f,
        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing)
      )
    }
  }

  val progress = slideAnim.value
  if (!expanded && progress <= 0.005f) return

  if (appPlatform.isAndroid && expanded) {
    BackHandler {
      RichHaptics.perform(HapticPattern.TICK)
      controller.dismissSwitcher()
    }
  }

  val density = LocalDensity.current
  val primary = MaterialTheme.colors.primary
  val ultraMode = LiquidCapsuleConfig.ultraModeState.value
  val backdrop = LocalChatBackdrop.current

  val buttonSize = 48.dp
  val halfBtnPx = with(density) { (buttonSize * 0.5f).toPx() }
  val travelDistancePx = with(density) { 58.dp.toPx() }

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
      .then(
        if (expanded) {
          Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
          ) {
            RichHaptics.perform(HapticPattern.TICK)
            controller.dismissSwitcher()
          }
        } else {
          Modifier
        }
      )
  ) {
    if (overlaySize.width > 0 && overlaySize.height > 0) {
      val fallbackAnchor = Offset(
        x = with(density) { 35.dp.toPx() },
        y = overlaySize.height - with(density) { 44.dp.toPx() }
      )
      val anchorLocal = controller.paperclipCenterInWindow?.let { it - overlayOrigin } ?: fallbackAnchor
      val currentCenterX = anchorLocal.x
      val currentCenterY = anchorLocal.y - travelDistancePx * progress

      val currentScale = (0.34f + 0.66f * progress).coerceAtLeast(0.05f)
      val currentAlpha = (progress * 2.2f).coerceIn(0f, 1f)
      val btnInteraction = remember { MutableInteractionSource() }

      Box(
        modifier = Modifier
          .offset {
            IntOffset(
              (currentCenterX - halfBtnPx).roundToInt(),
              (currentCenterY - halfBtnPx).roundToInt()
            )
          }
          .size(buttonSize)
          .graphicsLayer {
            scaleX = currentScale
            scaleY = currentScale
            alpha = currentAlpha
            rotationZ = (1f - progress) * -22f
          },
        contentAlignment = Alignment.Center
      ) {
        LiquidGlassSurface(
          modifier = Modifier
            .size(buttonSize)
            .expressivePress(btnInteraction, targetScale = 0.88f)
            .clickable(
              enabled = expanded,
              interactionSource = btnInteraction,
              indication = null
            ) {
              RichHaptics.perform(HapticPattern.TOGGLE_ON)
              backdrop?.pushMotionDelta(if (ultraMode) 42f else 26f)
              controller.swapActiveButton()
            },
          shape = CircleShape,
          cornerRadius = buttonSize / 2f,
          blurRadius = if (ultraMode) 3.8.dp else 5.2.dp,
          contentAlignment = Alignment.Center
        ) {
          if (emergingShowsPortal) {
            PortalLogoCanvas(size = 34.dp)
          } else {
            Icon(
              painterResource(MR.images.ic_attach_file_filled_500),
              contentDescription = stringResource(MR.strings.attach),
              tint = primary,
              modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
            )
          }
        }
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

  val ctrlX = (startLocal.x + targetLocal.x) * 0.5f + with(density) { 46.dp.toPx() }
  val ctrlY = min(startLocal.y, targetLocal.y) - with(density) { 82.dp.toPx() }

  val t = progress.value
  val oneMinusT = 1f - t
  val curX = oneMinusT * oneMinusT * startLocal.x + 2f * oneMinusT * t * ctrlX + t * t * targetLocal.x
  val curY = oneMinusT * oneMinusT * startLocal.y + 2f * oneMinusT * t * ctrlY + t * t * targetLocal.y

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
// ОТДЕЛЬНЫЙ ПОЛНОЭКРАННЫЙ РАЗДЕЛ «PORTAL» И «SHARED PORTAL»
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
  var isSharedPortalOpen by remember(chatInfo.id) { mutableStateOf(false) }

  if (appPlatform.isAndroid) {
    BackHandler {
      if (isSharedPortalOpen) {
        isSharedPortalOpen = false
      } else {
        onClose()
      }
    }
  }

  val oneHandUI = remember { ChatModel.controller.appPrefs.oneHandUI.state }.value
  val isDirectChat = chatInfo is ChatInfo.Direct

  val allByChat by MessagePortalManager.entriesByChat.collectAsState()
  val entries = remember(allByChat, chatInfo.id) {
    allByChat[chatInfo.id].orEmpty()
  }
  val grouped = remember(entries) {
    entries.groupBy { formatPortalDateHeader(it.sentAtEpochMillis) }
  }

  val allSharedByChat by MessagePortalManager.sharedEntriesByChat.collectAsState()
  val sharedEntries = remember(allSharedByChat, chatInfo.id) {
    allSharedByChat[chatInfo.id].orEmpty()
  }
  val mySharedIds = remember(sharedEntries) {
    sharedEntries.filter { it.sharedByMe }.map { it.shareId }.toSet()
  }
  val receivedSharedCount = remember(sharedEntries) {
    sharedEntries.count { !it.sharedByMe }
  }

  LaunchedEffect(chatInfo.id) {
    if (isDirectChat) {
      StorySyncManager.syncAllStoriesNow(chatModel)
    }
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

  @Composable
  fun PortalToolbar() {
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

      // Отдельный кружок в нашем Liquid Glass дизайне для перехода в Shared Portal этого чата
      if (isDirectChat) {
        val sharedBtnInteraction = remember { MutableInteractionSource() }
        Box(modifier = Modifier.size(46.dp)) {
          LiquidGlassSurface(
            modifier = Modifier
              .fillMaxSize()
              .expressivePress(sharedBtnInteraction, targetScale = 0.90f)
              .clickable(interactionSource = sharedBtnInteraction, indication = null) {
                RichHaptics.perform(HapticPattern.CLICK)
                portalBackdrop.pushMotionDelta(-90f)
                isSharedPortalOpen = true
              },
            shape = CircleShape,
            cornerRadius = 23.dp,
            blurRadius = glassBlur,
            tintColor = islandTint,
            contentAlignment = Alignment.Center
          ) {
            SharedPortalLogoCanvas(size = 30.dp)
          }

          if (receivedSharedCount > 0) {
            Box(
              modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 2.dp, y = (-2).dp)
                .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                .clip(CircleShape)
                .background(primary)
                .border(1.dp, if (isLight) Color.White else Color(0xFF0A141C), CircleShape)
                .padding(horizontal = 4.dp),
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = if (receivedSharedCount > 99) "99+" else receivedSharedCount.toString(),
                color = MaterialTheme.colors.onPrimary,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold
              )
            }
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
                  if (isDirectChat && mySharedIds.isNotEmpty()) {
                    StorySyncManager.clearMySharedPortal(chatModel, chatInfo)
                  }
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
      } else if (!isDirectChat) {
        Spacer(Modifier.size(46.dp))
      }
    }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = {}
      )
  ) {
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
      if (isSharedPortalOpen && isDirectChat) {
        SharedPortalSection(
          chatInfo = chatInfo,
          oneHandUI = oneHandUI,
          portalEntries = entries,
          sharedEntries = sharedEntries,
          mySharedIds = mySharedIds,
          glassBlur = glassBlur,
          islandTint = islandTint,
          cardTint = cardTint,
          onBack = {
            RichHaptics.perform(HapticPattern.CLICK)
            portalBackdrop.pushMotionDelta(90f)
            isSharedPortalOpen = false
          },
          onJumpToMessage = onJumpToMessage
        )
      } else {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
        ) {
          if (!oneHandUI) {
            PortalToolbar()
          }

          if (entries.isEmpty()) {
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
                  val isShared = entry.id in mySharedIds
                  PortalSavedMessageCard(
                    entry = entry,
                    canShare = isDirectChat,
                    isShared = isShared,
                    glassBlur = glassBlur,
                    cardTint = cardTint,
                    onToggleShare = {
                      if (isShared) {
                        RichHaptics.perform(HapticPattern.TICK)
                        StorySyncManager.unsharePortalEntry(chatModel, chatInfo, entry.id)
                        showToast("Removed from Shared Portal")
                      } else {
                        RichHaptics.perform(HapticPattern.SUCCESS)
                        StorySyncManager.sharePortalEntry(chatModel, chatInfo, entry)
                        showToast("Shared to Shared Portal")
                      }
                    },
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
                      if (isDirectChat && isShared) {
                        StorySyncManager.unsharePortalEntry(chatModel, chatInfo, entry.id)
                      }
                    }
                  )
                }
              }
            }
          }

          if (oneHandUI) {
            PortalToolbar()
          }
        }
      }
    }
  }
}

// =====================================================================
// РАЗДЕЛ «SHARED PORTAL» — СТРОГО ДЛЯ ТЕКУЩЕГО ЧАТА
// =====================================================================
@Composable
private fun SharedPortalSection(
  chatInfo: ChatInfo,
  oneHandUI: Boolean,
  portalEntries: List<PortalMessageEntry>,
  sharedEntries: List<SharedPortalEntry>,
  mySharedIds: Set<String>,
  glassBlur: Dp,
  islandTint: Color,
  cardTint: Color,
  onBack: () -> Unit,
  onJumpToMessage: (Long) -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val isLight = MaterialTheme.colors.isLight
  val clipboard = LocalClipboardManager.current

  val receivedEntries = remember(sharedEntries) { sharedEntries.filter { !it.sharedByMe } }
  val mySharedEntries = remember(sharedEntries) { sharedEntries.filter { it.sharedByMe } }

  // 0 = From contact, 1 = Shared by you
  var selectedTab by remember(chatInfo.id) {
    mutableIntStateOf(if (receivedEntries.isEmpty() && mySharedEntries.isNotEmpty()) 1 else 0)
  }
  var showPickFromPortal by remember { mutableStateOf(false) }

  LaunchedEffect(chatInfo.id) {
    StorySyncManager.syncAllStoriesNow(chatModel)
  }

  val activeList = if (selectedTab == 0) receivedEntries else mySharedEntries
  val grouped = remember(activeList) {
    activeList.groupBy { formatPortalDateHeader(it.sentAtEpochMillis) }
  }

  @Composable
  fun SharedPortalToolbar() {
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
          .clickable(interactionSource = backInteraction, indication = null, onClick = onBack),
        shape = CircleShape,
        cornerRadius = 23.dp,
        blurRadius = glassBlur,
        tintColor = islandTint,
        contentAlignment = Alignment.Center
      ) {
        Icon(
          imageVector = Icons.Default.ArrowBack,
          contentDescription = "Back to Portal",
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
          SharedPortalLogoCanvas(size = 24.dp)
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
              text = "Shared Portal",
              color = onSurface,
              fontSize = 15.5.sp,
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

      // Кнопка выбора сообщений исключительно из этого Portal для отправки собеседнику
      val sharePickerInteraction = remember { MutableInteractionSource() }
      LiquidGlassSurface(
        modifier = Modifier
          .size(46.dp)
          .expressivePress(sharePickerInteraction, targetScale = 0.91f)
          .clickable(interactionSource = sharePickerInteraction, indication = null) {
            RichHaptics.perform(HapticPattern.CLICK)
            if (portalEntries.isEmpty()) {
              showToast("Save messages to this Portal first")
            } else {
              showPickFromPortal = true
            }
          },
        shape = CircleShape,
        cornerRadius = 23.dp,
        blurRadius = glassBlur,
        tintColor = islandTint,
        contentAlignment = Alignment.Center
      ) {
        Icon(
          imageVector = Icons.Default.Add,
          contentDescription = "Share from Portal",
          tint = primary
        )
      }
    }
  }

  @Composable
  fun SharedPortalTabs() {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      val tabs = listOf(
        0 to "From ${chatInfo.displayName} (${receivedEntries.size})",
        1 to "Shared by you (${mySharedEntries.size})"
      )
      tabs.forEach { (idx, label) ->
        val selected = selectedTab == idx
        val tabInteraction = remember { MutableInteractionSource() }
        val activeTint = primary.copy(alpha = if (isLight) 0.86f else 0.80f)
        LiquidGlassSurface(
          modifier = Modifier
            .weight(1f)
            .height(38.dp)
            .expressivePress(tabInteraction, targetScale = 0.95f)
            .clickable(interactionSource = tabInteraction, indication = null) {
              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
              selectedTab = idx
            },
          shape = RoundedCornerShape(19.dp),
          cornerRadius = 19.dp,
          blurRadius = glassBlur,
          tintColor = if (selected) activeTint else islandTint,
          contentAlignment = Alignment.Center
        ) {
          Text(
            text = label,
            color = if (selected) MaterialTheme.colors.onPrimary else onSurface.copy(alpha = 0.82f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp)
          )
        }
      }
    }
  }

  Box(modifier = Modifier.fillMaxSize()) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .statusBarsPadding()
        .navigationBarsPadding()
    ) {
      if (!oneHandUI) {
        SharedPortalToolbar()
        SharedPortalTabs()
      }

      if (activeList.isEmpty()) {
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
            SharedPortalLogoCanvas(size = 104.dp)
            Text(
              text = if (selectedTab == 0) "No shared messages yet" else "Nothing shared yet",
              color = onSurface,
              fontSize = 20.sp,
              fontWeight = FontWeight.Bold,
              textAlign = TextAlign.Center
            )
            Text(
              text = if (selectedTab == 0) {
                "Messages that ${chatInfo.displayName} shares from their Portal in this chat will appear here."
              } else {
                "Tap + to share messages exclusively from this chat's Portal with ${chatInfo.displayName}."
              },
              color = onSurface.copy(alpha = 0.65f),
              fontSize = 13.5.sp,
              textAlign = TextAlign.Center,
              lineHeight = 19.sp
            )
            if (selectedTab == 1 && portalEntries.isNotEmpty()) {
              val ctaInteraction = remember { MutableInteractionSource() }
              LiquidGlassSurface(
                modifier = Modifier
                  .expressivePress(ctaInteraction, targetScale = 0.94f)
                  .clickable(interactionSource = ctaInteraction, indication = null) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showPickFromPortal = true
                  },
                shape = CircleShape,
                cornerRadius = 20.dp,
                blurRadius = glassBlur,
                tintColor = primary.copy(alpha = 0.88f)
              ) {
                Text(
                  text = "Choose from this Portal",
                  color = MaterialTheme.colors.onPrimary,
                  fontSize = 13.5.sp,
                  fontWeight = FontWeight.Bold,
                  modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                )
              }
            }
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
            item(key = "shared_header_${selectedTab}_$dateHeader") {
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

            items(dayEntries, key = { it.id }) { sharedEntry ->
              SharedPortalEntryCard(
                entry = sharedEntry,
                glassBlur = glassBlur,
                cardTint = cardTint,
                onJump = sharedEntry.localChatItemId?.let { localId ->
                  {
                    RichHaptics.perform(HapticPattern.CLICK)
                    onJumpToMessage(localId)
                  }
                },
                onCopy = {
                  val copyText = sharedEntry.text.ifEmpty { sharedEntry.mediaLabel.orEmpty() }
                  if (copyText.isNotEmpty()) {
                    RichHaptics.perform(HapticPattern.SUCCESS)
                    clipboard.setText(AnnotatedString(copyText))
                    showToast(generalGetString(MR.strings.copied))
                  }
                },
                onRemoveOrUnshare = {
                  RichHaptics.perform(HapticPattern.TICK)
                  if (sharedEntry.sharedByMe) {
                    StorySyncManager.unsharePortalEntry(chatModel, chatInfo, sharedEntry.shareId)
                    showToast("Removed from Shared Portal")
                  } else {
                    MessagePortalManager.removeReceivedSharedEntry(chatInfo.id, sharedEntry.shareId)
                  }
                }
              )
            }
          }
        }
      }

      if (oneHandUI) {
        SharedPortalTabs()
        SharedPortalToolbar()
      }
    }

    // Выплывающее окно выбора сообщений СТРОГО из этого Portal
    AnimatedVisibility(
      visible = showPickFromPortal,
      enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.92f),
      exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.94f),
      modifier = Modifier.fillMaxSize()
    ) {
      val sheetShape = RoundedCornerShape(28.dp)
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(Color.Black.copy(alpha = 0.42f))
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = { showPickFromPortal = false }
          )
          .statusBarsPadding()
          .navigationBarsPadding(),
        contentAlignment = Alignment.Center
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 24.dp)
            .shadow(elevation = 18.dp, shape = sheetShape, clip = false)
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = null,
              onClick = {}
            )
        ) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = sheetShape,
            cornerRadius = 28.dp,
            blurRadius = glassBlur + 2.dp,
            tintColor = cardTint
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "Share from this Portal",
                    color = onSurface,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Only messages saved in ${chatInfo.displayName}'s Portal",
                    color = onSurface.copy(alpha = 0.62f),
                    fontSize = 12.sp
                  )
                }
                IconButton(
                  onClick = { showPickFromPortal = false },
                  modifier = Modifier.size(34.dp)
                ) {
                  Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = onSurface.copy(alpha = 0.75f)
                  )
                }
              }

              LazyColumn(
                modifier = Modifier
                  .fillMaxWidth()
                  .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                items(portalEntries, key = { it.id }) { entry ->
                  val isShared = entry.id in mySharedIds
                  val rowInteraction = remember { MutableInteractionSource() }
                  val rowShape = RoundedCornerShape(18.dp)
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .expressivePress(rowInteraction, targetScale = 0.97f)
                      .clip(rowShape)
                      .background(
                        if (isShared) primary.copy(alpha = if (isLight) 0.16f else 0.26f)
                        else onSurface.copy(alpha = if (isLight) 0.05f else 0.07f)
                      )
                      .border(
                        width = if (isShared) 1.dp else 0.6.dp,
                        color = if (isShared) primary.copy(alpha = 0.65f) else onSurface.copy(alpha = 0.14f),
                        shape = rowShape
                      )
                      .clickable(interactionSource = rowInteraction, indication = null) {
                        if (isShared) {
                          RichHaptics.perform(HapticPattern.TICK)
                          StorySyncManager.unsharePortalEntry(chatModel, chatInfo, entry.id)
                        } else {
                          RichHaptics.perform(HapticPattern.SUCCESS)
                          StorySyncManager.sharePortalEntry(chatModel, chatInfo, entry)
                        }
                      }
                      .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                  ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                      Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                      ) {
                        Text(
                          text = entry.senderName,
                          color = if (entry.isSentByMe) primary else onSurface,
                          fontSize = 12.5.sp,
                          fontWeight = FontWeight.Bold,
                          maxLines = 1,
                          overflow = TextOverflow.Ellipsis,
                          modifier = Modifier.weight(1f)
                        )
                        Text(
                          text = formatPortalDateTime(entry.sentAtEpochMillis),
                          color = onSurface.copy(alpha = 0.52f),
                          fontSize = 10.5.sp,
                          fontFamily = FontFamily.Monospace
                        )
                      }
                      Text(
                        text = entry.text.ifEmpty { entry.mediaLabel ?: "Message" },
                        color = onSurface.copy(alpha = 0.88f),
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                      )
                    }
                    Box(
                      modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(if (isShared) primary else Color.Transparent)
                        .border(
                          width = 1.5.dp,
                          color = if (isShared) primary else onSurface.copy(alpha = 0.35f),
                          shape = CircleShape
                        ),
                      contentAlignment = Alignment.Center
                    ) {
                      if (isShared) {
                        Icon(
                          imageVector = Icons.Default.Check,
                          contentDescription = "Shared",
                          tint = MaterialTheme.colors.onPrimary,
                          modifier = Modifier.size(16.dp)
                        )
                      }
                    }
                  }
                }
              }

              val doneInteraction = remember { MutableInteractionSource() }
              Box(
                modifier = Modifier
                  .fillMaxWidth()
                  .expressivePress(doneInteraction, targetScale = 0.96f)
                  .clip(CircleShape)
                  .background(primary.copy(alpha = 0.92f))
                  .clickable(interactionSource = doneInteraction, indication = null) {
                    RichHaptics.perform(HapticPattern.CLICK)
                    showPickFromPortal = false
                    selectedTab = 1
                  }
                  .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = "Done",
                  color = MaterialTheme.colors.onPrimary,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.Bold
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
private fun SharedPortalEntryCard(
  entry: SharedPortalEntry,
  glassBlur: Dp,
  cardTint: Color,
  onJump: (() -> Unit)?,
  onCopy: () -> Unit,
  onRemoveOrUnshare: () -> Unit
) {
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val cardInteraction = remember { MutableInteractionSource() }

  LiquidGlassSurface(
    modifier = Modifier
      .fillMaxWidth()
      .then(
        if (onJump != null) {
          Modifier
            .expressivePress(cardInteraction, targetScale = 0.985f)
            .clickable(interactionSource = cardInteraction, indication = null, onClick = onJump)
        } else {
          Modifier
        }
      ),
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
          color = if (entry.sharedByMe) primary else onSurface,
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
          maxLines = 10,
          overflow = TextOverflow.Ellipsis
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Box(
          modifier = Modifier
            .clip(CircleShape)
            .background(primary.copy(alpha = 0.14f))
            .padding(horizontal = 9.dp, vertical = 3.dp)
        ) {
          Text(
            text = if (entry.sharedByMe) "Shared by you" else "Shared by ${entry.sharedByDisplayName}",
            color = primary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
          IconButton(onClick = onCopy, modifier = Modifier.size(34.dp)) {
            Icon(
              painter = painterResource(MR.images.ic_content_copy),
              contentDescription = "Copy",
              tint = onSurface.copy(alpha = 0.65f),
              modifier = Modifier.size(17.dp)
            )
          }
          if (onJump != null) {
            IconButton(onClick = onJump, modifier = Modifier.size(34.dp)) {
              Icon(
                painter = painterResource(MR.images.ic_arrow_forward),
                contentDescription = "Go to message",
                tint = primary,
                modifier = Modifier.size(18.dp)
              )
            }
          }
          IconButton(onClick = onRemoveOrUnshare, modifier = Modifier.size(34.dp)) {
            Icon(
              painter = painterResource(MR.images.ic_close),
              contentDescription = if (entry.sharedByMe) "Unshare" else "Remove",
              tint = onSurface.copy(alpha = 0.55f),
              modifier = Modifier.size(17.dp)
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PortalSavedMessageCard(
  entry: PortalMessageEntry,
  canShare: Boolean,
  isShared: Boolean,
  glassBlur: Dp,
  cardTint: Color,
  onToggleShare: () -> Unit,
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
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (canShare) {
          val sharePillInteraction = remember { MutableInteractionSource() }
          Row(
            modifier = Modifier
              .expressivePress(sharePillInteraction, targetScale = 0.93f)
              .clip(CircleShape)
              .background(if (isShared) primary.copy(alpha = 0.22f) else onSurface.copy(alpha = 0.08f))
              .clickable(interactionSource = sharePillInteraction, indication = null, onClick = onToggleShare)
              .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
          ) {
            Icon(
              imageVector = if (isShared) Icons.Default.Check else Icons.Default.Share,
              contentDescription = if (isShared) "Shared" else "Share to Shared Portal",
              tint = if (isShared) primary else onSurface.copy(alpha = 0.72f),
              modifier = Modifier.size(14.dp)
            )
            Text(
              text = if (isShared) "Shared" else "Share",
              color = if (isShared) primary else onSurface.copy(alpha = 0.75f),
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold
            )
          }
        } else {
          Spacer(Modifier.width(1.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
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
}
