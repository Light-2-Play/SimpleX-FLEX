package chat.simplex.common.platform

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.ui.theme.LocalFlexDynamicPalette
import java.io.File
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Реестр сезонных тем приложения (раздел "Themes").
 */
enum class SeasonalTheme(
  val id: String,
  val displayName: String,
  val dateRangeLabel: String
) {
  FROZEN_HOLIDAY(
    id = "frozen_holiday",
    displayName = "Frozen Holiday",
    dateRangeLabel = "25 дек – 25 янв"
  );

  fun isActiveOnDate(month: Int, day: Int): Boolean = when (this) {
    FROZEN_HOLIDAY -> (month == Calendar.DECEMBER && day >= 25) || (month == Calendar.JANUARY && day <= 25)
  }

  companion object {
    fun resolveForToday(): SeasonalTheme? {
      val cal = Calendar.getInstance()
      val month = cal.get(Calendar.MONTH)
      val day = cal.get(Calendar.DAY_OF_MONTH)
      return entries.firstOrNull { it.isActiveOnDate(month, day) }
    }
  }
}

enum class FrozenWeatherType(
  val id: String,
  val displayName: String,
  val flakeCount: Int,
  val ultraFlakeCount: Int,
  val fallSpeed: Float,
  val baseWind: Float,
  val gustStrength: Float,
  val swayStrength: Float,
  val frostIntensity: Float,
  val snowCapIntensity: Float,
  val cornerWrapAngleRad: Float
) {
  LIGHT_SNOW(
    id = "light",
    displayName = "Лёгкий снегопад",
    flakeCount = 42,
    ultraFlakeCount = 72,
    fallSpeed = 0.052f,
    baseWind = 0.012f,
    gustStrength = 0.011f,
    swayStrength = 0.020f,
    frostIntensity = 0.42f,
    snowCapIntensity = 0.38f,
    cornerWrapAngleRad = 0.62f
  ),
  REGULAR_SNOW(
    id = "regular",
    displayName = "Обычный снегопад",
    flakeCount = 86,
    ultraFlakeCount = 132,
    fallSpeed = 0.100f,
    baseWind = 0.038f,
    gustStrength = 0.030f,
    swayStrength = 0.028f,
    frostIntensity = 0.72f,
    snowCapIntensity = 0.70f,
    cornerWrapAngleRad = 0.96f
  ),
  BLIZZARD(
    id = "blizzard",
    displayName = "Метель",
    flakeCount = 150,
    ultraFlakeCount = 215,
    fallSpeed = 0.220f,
    baseWind = 0.190f,
    gustStrength = 0.112f,
    swayStrength = 0.044f,
    frostIntensity = 1.0f,
    snowCapIntensity = 1.0f,
    cornerWrapAngleRad = 1.28f
  );

  companion object {
    fun fromId(raw: String?): FrozenWeatherType =
      entries.firstOrNull { it.id == raw } ?: REGULAR_SNOW
  }
}

/**
 * Общий конфиг раздела "Themes" (включён по умолчанию).
 */
object SeasonalThemesConfig {
  private fun getDir(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  internal fun readText(name: String, default: String): String = try {
    File(getDir(), name).readText().trim().ifEmpty { default }
  } catch (_: Throwable) {
    default
  }

  internal fun writeText(name: String, value: String) {
    try {
      File(getDir(), name).writeText(value)
    } catch (_: Throwable) {
    }
  }

  // По умолчанию сезонные темы ("Themes") включены
  val enabledState: MutableState<Boolean> by lazy {
    mutableStateOf(readText("seasonal_themes_enabled.txt", "true") != "false")
  }

  val scheduledThemeState: MutableState<SeasonalTheme?> by lazy {
    mutableStateOf(SeasonalTheme.resolveForToday())
  }

  val forcePreviewState: MutableState<Boolean> by lazy {
    mutableStateOf(readText("frozen_holiday_preview.txt", "false") == "true")
  }

  fun refreshDateWindow() {
    val current = SeasonalTheme.resolveForToday()
    if (scheduledThemeState.value != current) {
      scheduledThemeState.value = current
    }
  }

  var enabled: Boolean
    get() = enabledState.value
    set(value) {
      if (enabledState.value != value) enabledState.value = value
      writeText("seasonal_themes_enabled.txt", value.toString())
    }

  var forcePreview: Boolean
    get() = forcePreviewState.value
    set(value) {
      if (forcePreviewState.value != value) forcePreviewState.value = value
      writeText("frozen_holiday_preview.txt", value.toString())
    }

  val activeTheme: SeasonalTheme?
    get() {
      if (!enabledState.value) return null
      return scheduledThemeState.value ?: if (forcePreviewState.value) SeasonalTheme.FROZEN_HOLIDAY else null
    }
}

object FrozenHolidayConfig {
  val inHolidayWindowState: State<Boolean>
    get() = derivedStateOf { SeasonalThemesConfig.scheduledThemeState.value == SeasonalTheme.FROZEN_HOLIDAY }

  val enabledState: MutableState<Boolean>
    get() = SeasonalThemesConfig.enabledState

  val weatherState: MutableState<FrozenWeatherType> by lazy {
    mutableStateOf(
      FrozenWeatherType.fromId(
        SeasonalThemesConfig.readText("frozen_holiday_weather.txt", FrozenWeatherType.REGULAR_SNOW.id)
      )
    )
  }

  val forcePreviewState: MutableState<Boolean>
    get() = SeasonalThemesConfig.forcePreviewState

  fun computeIsHolidayDateWindow(): Boolean =
    SeasonalTheme.resolveForToday() == SeasonalTheme.FROZEN_HOLIDAY

  fun refreshDateWindow() {
    SeasonalThemesConfig.refreshDateWindow()
  }

  var enabled: Boolean
    get() = SeasonalThemesConfig.enabled
    set(value) {
      SeasonalThemesConfig.enabled = value
    }

  var weather: FrozenWeatherType
    get() = weatherState.value
    set(value) {
      if (weatherState.value != value) weatherState.value = value
      SeasonalThemesConfig.writeText("frozen_holiday_weather.txt", value.id)
    }

  var forcePreview: Boolean
    get() = SeasonalThemesConfig.forcePreview
    set(value) {
      SeasonalThemesConfig.forcePreview = value
    }

  val isFrozenThemeActive: Boolean
    get() = SeasonalThemesConfig.activeTheme == SeasonalTheme.FROZEN_HOLIDAY

  val isFrozenUltraActive: Boolean
    get() = isFrozenThemeActive && LiquidCapsuleConfig.ultraModeState.value

  val activeWeather: FrozenWeatherType?
    get() = if (isFrozenThemeActive) weatherState.value else null

  val effectiveFrostLevel: Float
    get() = activeWeather?.frostIntensity ?: 0f

  val effectiveSnowCapLevel: Float
    get() = activeWeather?.snowCapIntensity ?: 0f
}

// =====================================================================
// 1. КИНЕМАТОГРАФИЧНЫЙ МНОГОСЛОЙНЫЙ СНЕГОПАД (BASIC + ULTRA БОКЕ/ПАРАЛЛАКС)
// =====================================================================
private class SnowParticle(
  var x: Float,
  var y: Float,
  val depth: Float,         // 0.22 (дальний) .. 1.18 (ближний боке-слой)
  val radiusDp: Float,
  val speedMult: Float,
  val phase: Float,
  val swayFreq: Float,
  val sparklePhase: Float,
  val alphaBase: Float,
  val isBokeh: Boolean
)

@Composable
fun FrozenSnowfallOverlay(
  modifier: Modifier = Modifier
) {
  LaunchedEffect(Unit) {
    SeasonalThemesConfig.refreshDateWindow()
  }

  val weather = FrozenHolidayConfig.activeWeather ?: return
  val isUltra = LiquidCapsuleConfig.ultraModeState.value
  val isLight = MaterialTheme.colors.isLight

  val particles = remember {
    val rng = Random(20251225)
    Array(FrozenWeatherType.BLIZZARD.ultraFlakeCount) { i ->
      val isBokeh = i % 14 == 0
      val depth = when {
        isBokeh -> 1.04f + rng.nextFloat() * 0.16f
        i % 5 == 0 -> 0.76f + rng.nextFloat() * 0.24f
        i % 2 == 0 -> 0.46f + rng.nextFloat() * 0.30f
        else -> 0.22f + rng.nextFloat() * 0.24f
      }
      SnowParticle(
        x = rng.nextFloat(),
        y = rng.nextFloat(),
        depth = depth,
        radiusDp = if (isBokeh) (4.6f + rng.nextFloat() * 3.0f) else (0.95f + depth * 2.15f),
        speedMult = 0.76f + rng.nextFloat() * 0.48f,
        phase = rng.nextFloat() * (2f * PI.toFloat()),
        swayFreq = 0.80f + rng.nextFloat() * 1.40f,
        sparklePhase = rng.nextFloat() * (2f * PI.toFloat()),
        alphaBase = if (isBokeh) (0.14f + rng.nextFloat() * 0.13f) else (0.34f + depth * 0.56f),
        isBokeh = isBokeh
      )
    }
  }

  var frameTick by remember { mutableLongStateOf(0L) }
  var windTime by remember { mutableFloatStateOf(0f) }
  var smoothTiltX by remember { mutableFloatStateOf(0f) }
  var smoothTiltY by remember { mutableFloatStateOf(0f) }

  val activeCount = if (isUltra) weather.ultraFlakeCount else weather.flakeCount

  LaunchedEffect(weather, isUltra) {
    var lastNanos = 0L
    var elapsed = windTime
    var curTx = smoothTiltX
    var curTy = smoothTiltY

    while (true) {
      withFrameNanos { now ->
        if (lastNanos == 0L) {
          lastNanos = now
          return@withFrameNanos
        }
        val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastNanos = now
        elapsed += dt

        val targetTx = if (isUltra) LiquidCapsuleConfig.tiltX else 0f
        val targetTy = if (isUltra) LiquidCapsuleConfig.tiltY else 0f
        curTx += (targetTx - curTx) * (dt * 7.5f).coerceAtMost(1f)
        curTy += (targetTy - curTy) * (dt * 7.5f).coerceAtMost(1f)

        val gust = sin(elapsed * 0.70f) * weather.gustStrength +
          sin(elapsed * 1.64f + 1.3f) * (weather.gustStrength * 0.42f)
        val totalWind = weather.baseWind + gust
        val tiltWindX = if (isUltra) curTx * 0.068f else 0f
        val tiltSpeedBoost = if (isUltra) (1f + curTy * 0.18f).coerceIn(0.70f, 1.35f) else 1f

        for (i in 0 until activeCount) {
          val p = particles[i]
          val parallax = 0.44f + p.depth * 0.86f
          val sway = sin(elapsed * p.swayFreq + p.phase) * weather.swayStrength * parallax
          val turb = if (isUltra) {
            cos(elapsed * (p.swayFreq * 1.42f) + p.y * 5.0f + p.phase) * (weather.swayStrength * 0.40f) * parallax
          } else {
            0f
          }

          p.y += weather.fallSpeed * p.speedMult * parallax * tiltSpeedBoost * dt
          p.x += ((totalWind + tiltWindX) * parallax + sway + turb) * dt

          if (p.y > 1.05f) {
            p.y = -0.05f
            p.x = ((p.x * 1.37f + p.phase * 0.13f) % 1f + 1f) % 1f
          }
          if (p.x > 1.06f) p.x -= 1.12f
          if (p.x < -0.06f) p.x += 1.12f
        }

        windTime = elapsed
        smoothTiltX = curTx
        smoothTiltY = curTy
        frameTick = now
      }
    }
  }

  val flakeCore = if (isLight) Color(0xFFFFFFFF) else Color(0xFFF5FBFF)
  val flakeHalo = if (isLight) Color(0xFF7CB4E3) else Color(0xFFB8E2FF)
  val ultraBloomTint = if (isLight) Color(0xFFCDE9FF) else Color(0xFFDFF4FF)
  val isBlizzard = weather == FrozenWeatherType.BLIZZARD

  Canvas(modifier = modifier.fillMaxSize()) {
    @Suppress("UNUSED_VARIABLE")
    val tick = frameTick
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) return@Canvas

    val dpPx = density
    val tx = smoothTiltX
    val ty = smoothTiltY
    val tiltEnergy = (abs(tx) + abs(ty)).coerceIn(0f, 1.4f)
    val streakX = if (isBlizzard) (if (isUltra) 9.8f else 7.5f) * dpPx else 0f
    val streakY = if (isBlizzard) (if (isUltra) 5.2f else 4.2f) * dpPx else 0f

    for (i in 0 until activeCount) {
      val p = particles[i]
      val pShiftX = if (isUltra) tx * p.depth * p.depth * 24f * dpPx else 0f
      val pShiftY = if (isUltra) ty * p.depth * p.depth * 14f * dpPx else 0f

      val cx = p.x * w + pShiftX
      val cy = p.y * h + pShiftY
      val r = p.radiusDp * dpPx
      val alpha = p.alphaBase * (if (isLight) 0.88f else 0.84f)

      if (p.isBokeh) {
        if (!isUltra) continue
        val bokehAlpha = alpha * (if (isLight) 0.82f else 1.0f)
        drawCircle(
          color = ultraBloomTint.copy(alpha = bokehAlpha * 0.20f),
          radius = r * 2.25f,
          center = Offset(cx, cy)
        )
        drawCircle(
          color = flakeHalo.copy(alpha = bokehAlpha * 0.36f),
          radius = r * 1.42f,
          center = Offset(cx, cy)
        )
        drawCircle(
          color = flakeCore.copy(alpha = bokehAlpha * 0.62f),
          radius = r * 0.78f,
          center = Offset(cx, cy)
        )
        continue
      }

      if (isBlizzard && p.depth > 0.52f) {
        drawLine(
          color = flakeHalo.copy(alpha = alpha * 0.28f),
          start = Offset(cx - streakX * p.depth, cy - streakY * p.depth),
          end = Offset(cx, cy),
          strokeWidth = r * 1.1f,
          cap = StrokeCap.Round
        )
      }

      // Мягкая воздушная дымка вокруг каждой снежинки
      drawCircle(
        color = flakeHalo.copy(alpha = alpha * (if (isLight) 0.30f else 0.22f)),
        radius = r * (if (isUltra) 2.05f else 1.75f),
        center = Offset(cx, cy)
      )
      drawCircle(
        color = flakeCore.copy(alpha = alpha),
        radius = r,
        center = Offset(cx, cy)
      )

      // Мягкий бриллиантовый bloom-блик на ближних снежинках при наклоне (только Ultra)
      if (isUltra && p.depth > 0.78f) {
        val glintWave = sin(windTime * 2.1f + p.sparklePhase + tx * 4.4f + ty * 3.2f)
        if (glintWave > 0.78f) {
          val glintPower = ((glintWave - 0.78f) / 0.22f) * (0.45f + tiltEnergy * 0.45f)
          drawCircle(
            color = ultraBloomTint.copy(alpha = (glintPower * 0.30f).coerceAtMost(0.40f)),
            radius = r * 3.1f,
            center = Offset(cx, cy)
          )
          drawCircle(
            color = Color.White.copy(alpha = (glintPower * 0.76f).coerceAtMost(0.88f)),
            radius = r * 1.15f,
            center = Offset(cx, cy)
          )
        }
      }
    }
  }
}

// =====================================================================
// 2. ОБЪЁМНЫЙ 3D-СНЕГ С ОГИБАНИЕМ СКРУГЛЁННЫХ УГЛОВ КАПСУЛ И КАРТОЧЕК
//    (В ULTRA УБРАНЫ ПЛОСКИЕ 2D-ВЕТОЧКИ — ВЕСЬ ЛЁД И ТРЕЩИНЫ СЧИТАЕТ GPU)
// =====================================================================
private class WrappingSnowGeometryCache {
  var lastW = -1f
  var lastH = -1f
  var lastCr = -1f
  var lastWeather: FrozenWeatherType? = null
  var lastUltra = false

  val snowPath = Path()
  val shadowPath = Path()
  val innerLipPath = Path()
  val ridgeHighlightPath = Path()
  var maxSnowHeight = 0f

  fun ensureBuilt(
    w: Float,
    h: Float,
    cr: Float,
    dpPx: Float,
    weather: FrozenWeatherType,
    isUltra: Boolean
  ) {
    if (
      lastW == w &&
      lastH == h &&
      lastCr == cr &&
      lastWeather == weather &&
      lastUltra == isUltra
    ) {
      return
    }
    lastW = w
    lastH = h
    lastCr = cr
    lastWeather = weather
    lastUltra = isUltra

    val snowCap = weather.snowCapIntensity
    val maxDepth = (2.8f * dpPx + snowCap * (if (isUltra) 6.2f else 5.0f) * dpPx)
      .coerceAtMost(h * 0.24f)
    val arcMaxThickness = (maxDepth * 0.88f).coerceAtMost(cr * 0.70f)
    maxSnowHeight = maxDepth + cr * 0.55f

    val windBias = if (weather == FrozenWeatherType.BLIZZARD) 0.16f else 0.04f
    val wrapRad = weather.cornerWrapAngleRad.coerceIn(0.45f, 1.38f)

    // Углы для левого (вокруг -PI/2 .. -PI/2 - wrapRad) и правого (вокруг -PI/2 .. -PI/2 + wrapRad) плеча
    val leftArcSteps = if (isUltra) 12 else 8
    val rightArcSteps = if (isUltra) 12 else 8
    val topFlatSteps = if (isUltra) 18 else 12

    val flatStartX = cr
    val flatEndX = (w - cr).coerceAtLeast(cr)
    val hasFlatTop = flatEndX > flatStartX + 2f

    fun topDriftThickness(frac: Float): Float {
      // Органичный рельеф сугроба: слегка приподнят в середине и на наветренной стороне
      val u = frac + windBias
      val primaryMound = 0.68f + 0.32f * sin(frac * PI.toFloat())
      val ripple1 = 0.16f * sin(u * PI.toFloat() * 2.5f + 0.45f)
      val ripple2 = 0.08f * cos(u * PI.toFloat() * 5.2f - 0.8f)
      return (maxDepth * (primaryMound + ripple1 + ripple2)).coerceIn(maxDepth * 0.36f, maxDepth * 1.15f)
    }

    // 1. Собираем контур снежной шапки: сначала ВНЕШНЯЯ дуга (по границе элемента), затем ВНУТРЕННЯЯ 3D-кромка
    snowPath.reset()
    innerLipPath.reset()
    ridgeHighlightPath.reset()

    // Точка старта: нижний край снега на левом скруглении
    val leftEndAngle = (-PI * 0.5 - wrapRad).toFloat()
    val rightEndAngle = (-PI * 0.5 + wrapRad).toFloat()

    // Внешняя граница: от левого плеча вверх -> по верхней грани -> вниз по правому плечу
    for (i in 0..leftArcSteps) {
      val frac = i.toFloat() / leftArcSteps // 0 = край левого плеча, 1 = верхняя точка (-PI/2)
      val ang = leftEndAngle + wrapRad * frac
      val ox = cr + cos(ang) * cr
      val oy = cr + sin(ang) * cr
      if (i == 0) snowPath.moveTo(ox, oy) else snowPath.lineTo(ox, oy)
    }
    if (hasFlatTop) {
      snowPath.lineTo(flatEndX, 0f)
    }
    for (i in 1..rightArcSteps) {
      val frac = i.toFloat() / rightArcSteps // 0 = верх (-PI/2), 1 = край правого плеча
      val ang = (-PI * 0.5).toFloat() + wrapRad * frac
      val ox = (w - cr) + cos(ang) * cr
      val oy = cr + sin(ang) * cr
      snowPath.lineTo(ox, oy)
    }

    // Внутренняя 3D-граница (огибает плечи внутрь по нормали к дуге и образует мягкие сугробы сверху)
    val rightEdgeThick = topDriftThickness(1f).coerceAtMost(arcMaxThickness)
    val leftEdgeThick = topDriftThickness(0f).coerceAtMost(arcMaxThickness)

    var lipStarted = false
    fun appendLip(x: Float, y: Float) {
      snowPath.lineTo(x, y)
      if (!lipStarted) {
        innerLipPath.moveTo(x, y)
        lipStarted = true
      } else {
        innerLipPath.lineTo(x, y)
      }
    }

    // Правое плечо снизу вверх (плавное утолщение от 0 до rightEdgeThick)
    for (i in rightArcSteps - 1 downTo 0) {
      val fracFromTop = i.toFloat() / rightArcSteps
      val taper = sin((1f - fracFromTop) * PI.toFloat() * 0.5f)
      val wave = 1f + 0.14f * sin(fracFromTop * 6.2f)
      val thick = (rightEdgeThick * taper * taper * wave).coerceAtMost(cr * 0.72f)
      val ang = (-PI * 0.5).toFloat() + wrapRad * fracFromTop
      val ix = (w - cr) + cos(ang) * (cr - thick)
      val iy = cr + sin(ang) * (cr - thick)
      appendLip(ix, iy)
    }

    // Верхняя грань справа налево
    if (hasFlatTop) {
      for (i in topFlatSteps - 1 downTo 1) {
        val frac = i.toFloat() / topFlatSteps
        val ix = flatStartX + (flatEndX - flatStartX) * frac
        val iy = topDriftThickness(frac)
        appendLip(ix, iy)
      }
    }

    // Левое плечо сверху вниз (плавное сужение от leftEdgeThick до 0)
    for (i in leftArcSteps downTo 0) {
      val fracToTop = i.toFloat() / leftArcSteps // 1 = верх, 0 = конец левого плеча
      val taper = sin(fracToTop * PI.toFloat() * 0.5f)
      val wave = 1f + 0.14f * cos(fracToTop * 6.0f)
      val thick = (leftEdgeThick * taper * taper * wave).coerceAtMost(cr * 0.72f)
      val ang = leftEndAngle + wrapRad * fracToTop
      val ix = cr + cos(ang) * (cr - thick)
      val iy = cr + sin(ang) * (cr - thick)
      appendLip(ix, iy)
    }

    snowPath.close()

    // Тень контакта чуть ниже и смещена по ветру для объёма
    shadowPath.reset()
    shadowPath.addPath(
      snowPath,
      Offset(
        x = (if (weather == FrozenWeatherType.BLIZZARD) 1.1f else 0.3f) * dpPx,
        y = (if (isUltra) 2.2f else 1.6f) * dpPx
      )
    )

    // Мягкий 3D-блик по верхнему округлому хребту снежного валика (идёт вдоль плеч и верха)
    val ridgeInset = (1.35f * dpPx).coerceAtMost(maxDepth * 0.36f)
    val ridgeWrap = wrapRad * 0.72f
    val ridgeSteps = 8
    var ridgeStarted = false
    for (i in 0..ridgeSteps) {
      val frac = i.toFloat() / ridgeSteps
      val ang = (-PI * 0.5 - ridgeWrap).toFloat() + ridgeWrap * frac
      val rx = cr + cos(ang) * (cr - ridgeInset)
      val ry = cr + sin(ang) * (cr - ridgeInset)
      if (!ridgeStarted) {
        ridgeHighlightPath.moveTo(rx, ry)
        ridgeStarted = true
      } else {
        ridgeHighlightPath.lineTo(rx, ry)
      }
    }
    if (hasFlatTop) {
      ridgeHighlightPath.lineTo(flatEndX, ridgeInset)
    }
    for (i in 1..ridgeSteps) {
      val frac = i.toFloat() / ridgeSteps
      val ang = (-PI * 0.5).toFloat() + ridgeWrap * frac
      val rx = (w - cr) + cos(ang) * (cr - ridgeInset)
      val ry = cr + sin(ang) * (cr - ridgeInset)
      ridgeHighlightPath.lineTo(rx, ry)
    }
  }
}

@Composable
fun Modifier.frozenCapsuleOverlay(
  cornerRadius: Dp,
  showSnowCap: Boolean = true
): Modifier {
  val weather = FrozenHolidayConfig.activeWeather ?: return this
  val isUltra = LiquidCapsuleConfig.ultraModeState.value
  val isLight = MaterialTheme.colors.isLight
  val geomCache = remember { WrappingSnowGeometryCache() }

  return this.drawWithContent {
    drawContent()

    val w = size.width
    val h = size.height
    if (!showSnowCap || w < 38.dp.toPx() || h < 24.dp.toPx()) return@drawWithContent

    val dpPx = density
    val snowCap = weather.snowCapIntensity
    val crPx = cornerRadius.toPx().coerceIn(4f * dpPx, minOf(w, h) * 0.49f)

    geomCache.ensureBuilt(
      w = w,
      h = h,
      cr = crPx,
      dpPx = dpPx,
      weather = weather,
      isUltra = isUltra
    )

    val shadowDepthY = geomCache.maxSnowHeight.coerceAtLeast(12f * dpPx)

    // 1. Двухслойная 3D-тень контакта (ambient occlusion под снежной шапкой и на плечах)
    drawPath(
      path = geomCache.shadowPath,
      color = (if (isLight) Color(0xFF4B7FAA) else Color(0xFF0A1F33))
        .copy(alpha = (0.14f + snowCap * (if (isUltra) 0.18f else 0.12f)))
    )

    // 2. Объёмное 3D-тело снега (яркий верх -> холодная снежная середина -> подсвеченный голубой низ)
    val snowVolumeBrush = Brush.verticalGradient(
      colorStops = arrayOf(
        0.0f to Color.White.copy(alpha = (0.86f + snowCap * 0.13f).coerceAtMost(0.99f)),
        0.42f to Color(0xFFF1F8FF).copy(alpha = (0.80f + snowCap * 0.16f).coerceAtMost(0.96f)),
        0.78f to Color(0xFFD2EAFF).copy(alpha = (0.64f + snowCap * 0.22f).coerceAtMost(0.88f)),
        1.0f to Color(0xFFAAD6FA).copy(alpha = (0.42f + snowCap * 0.24f).coerceAtMost(0.72f))
      ),
      startY = 0f,
      endY = shadowDepthY
    )
    drawPath(path = geomCache.snowPath, brush = snowVolumeBrush)

    // 3. Боковое 3D-затенение на огибаемых плечах (подчёркивает цилиндрический изгиб капсулы)
    val shoulderWrapShade = Brush.horizontalGradient(
      colorStops = arrayOf(
        0.0f to Color(0xFF7EB4DF).copy(alpha = 0.28f * snowCap),
        0.14f to Color.Transparent,
        0.86f to Color.Transparent,
        1.0f to Color(0xFF7EB4DF).copy(alpha = 0.30f * snowCap)
      ),
      startX = 0f,
      endX = w
    )
    drawPath(path = geomCache.snowPath, brush = shoulderWrapShade)

    // 4. Ледяной кант подповерхностного рассеивания по нижней кромке сугроба
    drawPath(
      path = geomCache.innerLipPath,
      color = (if (isLight) Color(0xFFFFFFFF) else Color(0xFFCCE9FF))
        .copy(alpha = (0.28f + snowCap * 0.32f)),
      style = Stroke(
        width = (if (isUltra) 1.25f else 0.95f) * dpPx,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round
      )
    )

    // 5. Мягкий верхний 3D-блик по округлому хребту снега (даёт ощущение толщины и мягкого наста)
    drawPath(
      path = geomCache.ridgeHighlightPath,
      brush = Brush.horizontalGradient(
        colorStops = arrayOf(
          0.0f to Color.Transparent,
          0.16f to Color.White.copy(alpha = 0.72f * snowCap),
          0.50f to Color.White.copy(alpha = 0.92f * snowCap),
          0.84f to Color.White.copy(alpha = 0.72f * snowCap),
          1.0f to Color.Transparent
        ),
        startX = 0f,
        endX = w
      ),
      style = Stroke(
        width = (if (isUltra) 1.9f else 1.4f) * dpPx,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round
      )
    )

    // 6. Тончайшие кристаллы на верхнем хребте снега (только Ultra)
    if (isUltra && w >= 64f * dpPx) {
      val glintCount = (w / (56f * dpPx)).toInt().coerceIn(2, 6)
      val glintR = 0.95f * dpPx
      val yBase = (2.1f + snowCap * 1.6f) * dpPx
      for (k in 0 until glintCount) {
        val frac = (k + 0.5f) / glintCount
        val gx = crPx * 0.65f + (w - crPx * 1.3f) * frac
        val gy = yBase + abs(sin(frac * 7.3f)) * (1.4f * dpPx)
        drawCircle(
          color = Color(0xFFD6F1FF).copy(alpha = 0.30f * snowCap),
          radius = glintR * 2.4f,
          center = Offset(gx, gy)
        )
        drawCircle(
          color = Color.White.copy(alpha = 0.80f * snowCap),
          radius = glintR,
          center = Offset(gx, gy)
        )
      }
    }
  }
}

// =====================================================================
// 3. КАРТОЧКА НАСТРОЕК "THEMES" (ВКЛЮЧЕНА ПО УМОЛЧАНИЮ)
// =====================================================================
@Composable
fun ThemesSettingsCard(
  modifier: Modifier = Modifier
) {
  val enabled = SeasonalThemesConfig.enabledState.value
  val scheduledTheme = SeasonalThemesConfig.scheduledThemeState.value
  val forcePreview = SeasonalThemesConfig.forcePreviewState.value
  val selectedWeather = FrozenHolidayConfig.weatherState.value
  val isUltra = LiquidCapsuleConfig.ultraModeState.value
  val primary = MaterialTheme.colors.primary
  val onSurface = MaterialTheme.colors.onSurface
  val dynamic = LocalFlexDynamicPalette.current

  LiquidSettingsCard(
    modifier = modifier.fillMaxWidth()
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Text(
              text = "Themes",
              fontSize = 15.5.sp,
              fontWeight = FontWeight.SemiBold,
              color = onSurface
            )
            if (isUltra) {
              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(percent = 50))
                  .background(primary.copy(alpha = 0.16f))
                  .border(0.75.dp, primary.copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
                  .padding(horizontal = 8.dp, vertical = 2.dp)
              ) {
                Text(
                  text = "ULTRA",
                  fontSize = 10.sp,
                  fontWeight = FontWeight.Bold,
                  color = primary
                )
              }
            }
          }
          Text(
            text = when {
              !enabled -> "Сезонные темы отключены"
              scheduledTheme != null && isUltra -> "${scheduledTheme.displayName} Ultra • Застывшая жидкость, 3D-снег, tilt-bloom и трещины при встряхивании"
              scheduledTheme != null -> "Активна: ${scheduledTheme.displayName} (${scheduledTheme.dateRangeLabel})"
              forcePreview && isUltra -> "Предпросмотр: Frozen Holiday Ultra • Встряхни телефон для трещин"
              forcePreview -> "Предпросмотр: Frozen Holiday"
              else -> "Сезонные темы по календарю (Frozen Holiday: 25 дек – 25 янв)"
            },
            fontSize = 12.5.sp,
            color = onSurface.copy(alpha = 0.66f)
          )
        }
        LiquidSwitch(
          checked = enabled,
          onCheckedChange = { SeasonalThemesConfig.enabled = it }
        )
      }

      if (enabled) {
        Text(
          text = "Frozen Holiday • Вид погоды",
          fontSize = 12.5.sp,
          fontWeight = FontWeight.Medium,
          color = onSurface.copy(alpha = 0.72f)
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          FrozenWeatherType.entries.forEach { option ->
            val selected = option == selectedWeather
            val chipBg by animateColorAsState(
              targetValue = if (selected) {
                primary.copy(alpha = 0.18f)
              } else {
                (dynamic?.surfaceContainerHigh ?: onSurface.copy(alpha = 0.05f))
              },
              animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
              label = "WeatherOptionBg"
            )
            val chipBorder by animateColorAsState(
              targetValue = if (selected) primary else onSurface.copy(alpha = 0.14f),
              animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
              label = "WeatherOptionBorder"
            )
            val shape = RoundedCornerShape(16.dp)

            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(chipBg)
                .border(1.dp, chipBorder, shape)
                .clickable {
                  RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                  FrozenHolidayConfig.weather = option
                }
                .padding(horizontal = 14.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = option.displayName,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) primary else onSurface
              )
              Box(
                modifier = Modifier
                  .size(18.dp)
                  .clip(CircleShape)
                  .background(if (selected) primary else Color.Transparent)
                  .border(
                    width = 1.5.dp,
                    color = if (selected) primary else onSurface.copy(alpha = 0.35f),
                    shape = CircleShape
                  )
              )
            }
          }
        }

        if (scheduledTheme != SeasonalTheme.FROZEN_HOLIDAY) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Предпросмотр вне дат",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = onSurface
              )
              Text(
                text = "Показать Frozen Holiday до 25 декабря",
                fontSize = 12.sp,
                color = onSurface.copy(alpha = 0.62f)
              )
            }
            LiquidSwitch(
              checked = forcePreview,
              onCheckedChange = { SeasonalThemesConfig.forcePreview = it }
            )
          }
        }
      }
    }
  }
}

@Composable
fun FrozenHolidaySettingsCard(
  modifier: Modifier = Modifier
) {
  ThemesSettingsCard(modifier = modifier)
}
