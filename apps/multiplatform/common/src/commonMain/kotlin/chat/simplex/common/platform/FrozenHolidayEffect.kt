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
import androidx.compose.ui.graphics.drawscope.DrawScope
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
 * Реестр сезонных тем приложения.
 * Чтобы добавить новую сезонную тему в будущем — достаточно добавить элемент в этот enum
 * со своим окном дат в isActiveOnDate().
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
  val cornerCrystalReach: Float
) {
  LIGHT_SNOW(
    id = "light",
    displayName = "Лёгкий снегопад",
    flakeCount = 42,
    ultraFlakeCount = 68,
    fallSpeed = 0.055f,
    baseWind = 0.014f,
    gustStrength = 0.012f,
    swayStrength = 0.022f,
    frostIntensity = 0.36f,
    snowCapIntensity = 0.34f,
    cornerCrystalReach = 0.55f
  ),
  REGULAR_SNOW(
    id = "regular",
    displayName = "Обычный снегопад",
    flakeCount = 86,
    ultraFlakeCount = 128,
    fallSpeed = 0.105f,
    baseWind = 0.042f,
    gustStrength = 0.032f,
    swayStrength = 0.030f,
    frostIntensity = 0.68f,
    snowCapIntensity = 0.68f,
    cornerCrystalReach = 0.82f
  ),
  BLIZZARD(
    id = "blizzard",
    displayName = "Метель",
    flakeCount = 150,
    ultraFlakeCount = 210,
    fallSpeed = 0.225f,
    baseWind = 0.195f,
    gustStrength = 0.115f,
    swayStrength = 0.045f,
    frostIntensity = 1.0f,
    snowCapIntensity = 1.0f,
    cornerCrystalReach = 1.15f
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

  // По умолчанию сезонные темы (Themes) включены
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
// 1. МНОГОСЛОЙНЫЙ СНЕГОПАД + ULTRA (БОКЕ, 3D-КРИСТАЛЛЫ, TILT-ПАРАЛЛАКС И BLOOM)
// =====================================================================
private class SnowParticle(
  var x: Float,
  var y: Float,
  val depth: Float,         // 0.22 (дальний план) .. 1.18 (ближний боке-план)
  val radiusDp: Float,
  val speedMult: Float,
  val phase: Float,
  val swayFreq: Float,
  val tumbleSpeed: Float,
  val sparklePhase: Float,
  val alphaBase: Float,
  val isCrystal: Boolean,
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
      val isBokeh = i % 13 == 0
      val depth = when {
        isBokeh -> 1.02f + rng.nextFloat() * 0.18f        // ультра-ближний расфокусированный боке-слой
        i % 5 == 0 -> 0.78f + rng.nextFloat() * 0.22f     // ближний план
        i % 2 == 0 -> 0.48f + rng.nextFloat() * 0.30f     // средний план
        else -> 0.22f + rng.nextFloat() * 0.24f           // дальний план
      }
      SnowParticle(
        x = rng.nextFloat(),
        y = rng.nextFloat(),
        depth = depth,
        radiusDp = if (isBokeh) (4.4f + rng.nextFloat() * 2.8f) else (1.05f + depth * 2.55f),
        speedMult = 0.78f + rng.nextFloat() * 0.48f,
        phase = rng.nextFloat() * (2f * PI.toFloat()),
        swayFreq = 0.85f + rng.nextFloat() * 1.45f,
        tumbleSpeed = 0.75f + rng.nextFloat() * 1.35f,
        sparklePhase = rng.nextFloat() * (2f * PI.toFloat()),
        alphaBase = if (isBokeh) (0.18f + rng.nextFloat() * 0.14f) else (0.36f + depth * 0.56f),
        isCrystal = !isBokeh && depth > 0.74f && (i % 3 == 0),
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
        curTx += (targetTx - curTx) * (dt * 7f).coerceAtMost(1f)
        curTy += (targetTy - curTy) * (dt * 7f).coerceAtMost(1f)

        val gust = sin(elapsed * 0.72f) * weather.gustStrength +
          sin(elapsed * 1.68f + 1.3f) * (weather.gustStrength * 0.42f)
        val totalWind = weather.baseWind + gust
        val tiltWindX = if (isUltra) curTx * 0.065f else 0f
        val tiltSpeedBoost = if (isUltra) (1f + curTy * 0.18f).coerceIn(0.70f, 1.35f) else 1f

        for (i in 0 until activeCount) {
          val p = particles[i]
          val parallax = 0.45f + p.depth * 0.85f
          val sway = sin(elapsed * p.swayFreq + p.phase) * weather.swayStrength * parallax
          val turb = if (isUltra) {
            cos(elapsed * (p.swayFreq * 1.45f) + p.y * 5.2f + p.phase) * (weather.swayStrength * 0.42f) * parallax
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

  val flakeCore = if (isLight) Color(0xFFFFFFFF) else Color(0xFFF3FAFF)
  val flakeHalo = if (isLight) Color(0xFF7CB6E6) else Color(0xFFBFE6FF)
  val ultraBloomTint = if (isLight) Color(0xFFCCE8FF) else Color(0xFFDFF3FF)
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
    val streakX = if (isBlizzard) (if (isUltra) 9.5f else 7.5f) * dpPx else 0f
    val streakY = if (isBlizzard) (if (isUltra) 5.0f else 4.2f) * dpPx else 0f

    for (i in 0 until activeCount) {
      val p = particles[i]
      val pShiftX = if (isUltra) tx * p.depth * p.depth * 22f * dpPx else 0f
      val pShiftY = if (isUltra) ty * p.depth * p.depth * 14f * dpPx else 0f

      val cx = p.x * w + pShiftX
      val cy = p.y * h + pShiftY
      val r = p.radiusDp * dpPx
      val alpha = p.alphaBase * (if (isLight) 0.90f else 0.86f)

      if (p.isBokeh) {
        if (!isUltra) continue
        val bokehAlpha = alpha * (if (isLight) 0.85f else 1.0f)
        drawCircle(
          color = ultraBloomTint.copy(alpha = bokehAlpha * 0.24f),
          radius = r * 2.15f,
          center = Offset(cx, cy)
        )
        drawCircle(
          color = flakeHalo.copy(alpha = bokehAlpha * 0.42f),
          radius = r * 1.35f,
          center = Offset(cx, cy)
        )
        drawCircle(
          color = flakeCore.copy(alpha = bokehAlpha * 0.65f),
          radius = r * 0.72f,
          center = Offset(cx, cy)
        )
        continue
      }

      if (isBlizzard && p.depth > 0.55f) {
        drawLine(
          color = flakeHalo.copy(alpha = alpha * 0.30f),
          start = Offset(cx - streakX * p.depth, cy - streakY * p.depth),
          end = Offset(cx, cy),
          strokeWidth = r * 1.15f,
          cap = StrokeCap.Round
        )
      }

      drawCircle(
        color = flakeHalo.copy(alpha = alpha * (if (isLight) 0.34f else 0.24f)),
        radius = r * (if (isUltra) 1.95f else 1.75f),
        center = Offset(cx, cy)
      )

      if (p.isCrystal && (!isBlizzard || isUltra)) {
        val arm = r * (if (isUltra) 1.55f else 1.35f)
        val stroke = (r * 0.30f).coerceAtLeast(1f)
        val col = flakeCore.copy(alpha = alpha)

        val tumble = if (isUltra) 0.46f + 0.54f * abs(cos(windTime * p.tumbleSpeed + p.phase)) else 1f
        val spin = windTime * (if (isUltra) 0.55f else 0.45f) + p.phase

        for (a in 0 until 3) {
          val rad = (a * PI / 3.0) + spin
          val dx = (cos(rad) * arm).toFloat()
          val dy = (sin(rad) * arm * tumble).toFloat()
          drawLine(
            color = col,
            start = Offset(cx - dx, cy - dy),
            end = Offset(cx + dx, cy + dy),
            strokeWidth = stroke,
            cap = StrokeCap.Round
          )

          if (isUltra && r >= 2.2f * dpPx) {
            val branchDist = 0.58f
            val bLen = arm * 0.34f
            val bAng1 = rad + 0.95
            val bAng2 = rad - 0.95
            val bx1 = (cos(bAng1) * bLen).toFloat()
            val by1 = (sin(bAng1) * bLen * tumble).toFloat()
            val bx2 = (cos(bAng2) * bLen).toFloat()
            val by2 = (sin(bAng2) * bLen * tumble).toFloat()
            val subCol = col.copy(alpha = alpha * 0.72f)
            val subStroke = (stroke * 0.72f).coerceAtLeast(0.8f)

            val pxPos = cx + dx * branchDist
            val pyPos = cy + dy * branchDist
            drawLine(subCol, Offset(pxPos, pyPos), Offset(pxPos + bx1, pyPos + by1), subStroke, StrokeCap.Round)
            drawLine(subCol, Offset(pxPos, pyPos), Offset(pxPos + bx2, pyPos + by2), subStroke, StrokeCap.Round)

            val pxNeg = cx - dx * branchDist
            val pyNeg = cy - dy * branchDist
            drawLine(subCol, Offset(pxNeg, pyNeg), Offset(pxNeg - bx1, pyNeg - by1), subStroke, StrokeCap.Round)
            drawLine(subCol, Offset(pxNeg, pyNeg), Offset(pxNeg - bx2, pyNeg - by2), subStroke, StrokeCap.Round)
          }
        }

        if (isUltra) {
          val glintWave = sin(windTime * 2.2f + p.sparklePhase + tx * 4.2f + ty * 3.1f)
          if (glintWave > 0.72f) {
            val glintPower = ((glintWave - 0.72f) / 0.28f) * (0.48f + tiltEnergy * 0.42f)
            drawCircle(
              color = ultraBloomTint.copy(alpha = (glintPower * 0.32f).coerceAtMost(0.42f)),
              radius = arm * 1.65f,
              center = Offset(cx, cy)
            )
            drawCircle(
              color = Color.White.copy(alpha = (glintPower * 0.78f).coerceAtMost(0.90f)),
              radius = r * 0.85f,
              center = Offset(cx, cy)
            )
          }
        }
      } else {
        drawCircle(
          color = flakeCore.copy(alpha = alpha),
          radius = r,
          center = Offset(cx, cy)
        )
      }
    }
  }
}

// =====================================================================
// 2. ДЕКОРАТОР LIQUID CAPSULE: СНЕЖНЫЕ ШАПКИ + МОРОЗНЫЕ УЗОРЫ (BASIC / ULTRA)
// =====================================================================
@Composable
fun Modifier.frozenCapsuleOverlay(
  cornerRadius: Dp,
  showSnowCap: Boolean = true
): Modifier {
  val weather = FrozenHolidayConfig.activeWeather ?: return this
  val isUltra = LiquidCapsuleConfig.ultraModeState.value
  val isLight = MaterialTheme.colors.isLight
  val snowPath = remember { Path() }
  val shadowPath = remember { Path() }
  val ridgePath = remember { Path() }

  return this.drawWithContent {
    drawContent()

    val w = size.width
    val h = size.height
    if (w < 28.dp.toPx() || h < 24.dp.toPx()) return@drawWithContent

    val frost = weather.frostIntensity
    val snowCap = weather.snowCapIntensity
    val crPx = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)

    val ultraReachBoost = if (isUltra) 1.24f else 1.0f
    val crystalBase = minOf(w, h) * 0.28f * weather.cornerCrystalReach * ultraReachBoost
    val crystalLen = crystalBase.coerceIn(10.dp.toPx(), if (isUltra) 44.dp.toPx() else 34.dp.toPx())
    val crystalColor = if (isLight) {
      Color(0xFFFFFFFF).copy(alpha = (0.52f + frost * 0.30f).coerceAtMost(0.92f))
    } else {
      Color(0xFFD6F2FF).copy(alpha = (0.30f + frost * 0.38f).coerceAtMost(0.78f))
    }
    val edgeFrostColor = if (isLight) {
      Color(0xFFD8F0FF).copy(alpha = 0.34f + frost * 0.28f)
    } else {
      Color(0xFF8CD0FF).copy(alpha = 0.16f + frost * 0.26f)
    }

    drawFrostCornerCluster(
      origin = Offset(crPx * 0.20f, crPx * 0.20f),
      baseAngleRad = (PI * 0.25).toFloat(),
      length = crystalLen,
      intensity = frost,
      isUltra = isUltra,
      color = crystalColor,
      glowColor = edgeFrostColor
    )
    drawFrostCornerCluster(
      origin = Offset(w - crPx * 0.20f, crPx * 0.20f),
      baseAngleRad = (PI * 0.75).toFloat(),
      length = crystalLen,
      intensity = frost,
      isUltra = isUltra,
      color = crystalColor,
      glowColor = edgeFrostColor
    )
    if ((frost >= 0.55f || isUltra) && h >= 44.dp.toPx()) {
      val bottomScale = if (isUltra) 0.80f else 0.72f
      val bottomIntensity = frost * (if (isUltra) 0.86f else 0.78f)
      drawFrostCornerCluster(
        origin = Offset(crPx * 0.20f, h - crPx * 0.20f),
        baseAngleRad = (-PI * 0.25).toFloat(),
        length = crystalLen * bottomScale,
        intensity = bottomIntensity,
        isUltra = isUltra,
        color = crystalColor.copy(alpha = crystalColor.alpha * 0.78f),
        glowColor = edgeFrostColor.copy(alpha = edgeFrostColor.alpha * 0.74f)
      )
      drawFrostCornerCluster(
        origin = Offset(w - crPx * 0.20f, h - crPx * 0.20f),
        baseAngleRad = (-PI * 0.75).toFloat(),
        length = crystalLen * bottomScale,
        intensity = bottomIntensity,
        isUltra = isUltra,
        color = crystalColor.copy(alpha = crystalColor.alpha * 0.78f),
        glowColor = edgeFrostColor.copy(alpha = edgeFrostColor.alpha * 0.74f)
      )
    }

    if (showSnowCap && w >= 42.dp.toPx()) {
      val maxDepth = (2.6.dp.toPx() + snowCap * (if (isUltra) 5.8.dp.toPx() else 5.2.dp.toPx()))
        .coerceAtMost(h * 0.23f)
      val windShift = if (weather == FrozenWeatherType.BLIZZARD) 0.14f else 0.04f

      snowPath.reset()
      snowPath.moveTo(0f, 0f)
      snowPath.lineTo(w, 0f)
      snowPath.lineTo(w, maxDepth * 0.52f)

      ridgePath.reset()
      ridgePath.moveTo(w, maxDepth * 0.52f)

      val steps = if (isUltra) 10 else 8
      val stepW = w / steps
      for (s in steps - 1 downTo 0) {
        val x1 = (s + 1) * stepW
        val x0 = s * stepW
        val xm = (x0 + x1) * 0.5f
        val norm = (xm / w) + windShift
        val drift = 0.62f + 0.38f * sin(norm * PI.toFloat() * 2.4f) * sin(norm * PI.toFloat() * 1.15f + 0.6f)
        val yControl = maxDepth * drift.coerceIn(0.38f, 1.18f)
        val edgeNorm = (x0 / w)
        val yEnd = maxDepth * (0.58f + 0.32f * sin(edgeNorm * PI.toFloat() * 2.1f + 0.4f))
        val targetY = if (s == 0) maxDepth * 0.48f else yEnd
        snowPath.quadraticTo(xm, yControl, x0, targetY)
        if (isUltra) {
          ridgePath.quadraticTo(xm, yControl, x0, targetY)
        }
      }
      snowPath.close()

      shadowPath.reset()
      shadowPath.addPath(snowPath, Offset(0f, (if (isUltra) 1.6.dp.toPx() else 1.35.dp.toPx())))
      drawPath(
        path = shadowPath,
        color = (if (isLight) Color(0xFF72B1DF) else Color(0xFF478BC2))
          .copy(alpha = (0.14f + snowCap * (if (isUltra) 0.20f else 0.16f)))
      )

      val snowBrush = Brush.verticalGradient(
        colors = listOf(
          Color.White.copy(alpha = (0.80f + snowCap * 0.18f).coerceAtMost(0.98f)),
          Color(0xFFEAF6FF).copy(alpha = (0.64f + snowCap * 0.24f).coerceAtMost(0.92f)),
          Color(0xFFC5E6FF).copy(alpha = 0.26f + snowCap * 0.26f)
        ),
        startY = 0f,
        endY = maxDepth * 1.25f
      )
      drawPath(path = snowPath, brush = snowBrush)

      if (isUltra) {
        drawPath(
          path = ridgePath,
          color = Color.White.copy(alpha = 0.38f + snowCap * 0.34f),
          style = Stroke(width = 1.05.dp.toPx(), cap = StrokeCap.Round)
        )
        val sparkleCount = (w / 44.dp.toPx()).toInt().coerceIn(2, 7)
        val spR = 1.15.dp.toPx()
        for (k in 0 until sparkleCount) {
          val frac = (k + 0.5f) / sparkleCount
          val sx = w * frac
          val sy = maxDepth * (0.28f + 0.24f * abs(sin(frac * 9.4f)))
          drawCircle(
            color = Color(0xFFD6F1FF).copy(alpha = 0.34f * snowCap),
            radius = spR * 2.2f,
            center = Offset(sx, sy)
          )
          drawCircle(
            color = Color.White.copy(alpha = 0.72f * snowCap),
            radius = spR,
            center = Offset(sx, sy)
          )
        }
      }
    }
  }
}

private fun DrawScope.drawFrostCornerCluster(
  origin: Offset,
  baseAngleRad: Float,
  length: Float,
  intensity: Float,
  isUltra: Boolean,
  color: Color,
  glowColor: Color
) {
  val mainStroke = (if (isUltra) 0.95.dp.toPx() else 1.05.dp.toPx()) + intensity * 0.42.dp.toPx()
  val subStroke = mainStroke * 0.64f
  val microStroke = subStroke * 0.68f

  val rayAngles = if (isUltra) {
    floatArrayOf(-0.62f, -0.30f, 0f, 0.30f, 0.62f)
  } else {
    floatArrayOf(-0.46f, 0f, 0.46f)
  }
  val rayScales = if (isUltra) {
    floatArrayOf(0.56f, 0.84f, 1.0f, 0.82f, 0.54f)
  } else {
    floatArrayOf(0.76f, 1.0f, 0.74f)
  }

  for (i in rayAngles.indices) {
    val ang = baseAngleRad + rayAngles[i]
    val rayLen = length * rayScales[i]
    val dx = cos(ang) * rayLen
    val dy = sin(ang) * rayLen
    val end = Offset(origin.x + dx, origin.y + dy)

    drawLine(
      color = glowColor,
      start = origin,
      end = end,
      strokeWidth = mainStroke * (if (isUltra) 2.8f else 2.3f),
      cap = StrokeCap.Round
    )
    drawLine(
      color = color,
      start = origin,
      end = end,
      strokeWidth = mainStroke,
      cap = StrokeCap.Round
    )

    val branches = when {
      isUltra && intensity > 0.55f -> 3
      isUltra || intensity > 0.60f -> 2
      else -> 1
    }
    for (b in 1..branches) {
      val frac = when (b) {
        1 -> 0.38f
        2 -> 0.64f
        else -> 0.84f
      }
      val bx = origin.x + dx * frac
      val by = origin.y + dy * frac
      val twigLen = rayLen * when (b) {
        1 -> 0.38f
        2 -> 0.28f
        else -> 0.18f
      }
      val leftAng = ang - 0.92f
      val rightAng = ang + 0.92f
      val lx = cos(leftAng) * twigLen
      val ly = sin(leftAng) * twigLen
      val rx = cos(rightAng) * twigLen
      val ry = sin(rightAng) * twigLen

      val branchCol = color.copy(alpha = color.alpha * 0.85f)
      drawLine(branchCol, Offset(bx, by), Offset(bx + lx, by + ly), subStroke, StrokeCap.Round)
      drawLine(branchCol, Offset(bx, by), Offset(bx + rx, by + ry), subStroke, StrokeCap.Round)

      if (isUltra && b <= 2) {
        val subCol = color.copy(alpha = color.alpha * 0.62f)
        val tLen = twigLen * 0.42f
        val lmx = bx + lx * 0.58f
        val lmy = by + ly * 0.58f
        drawLine(
          subCol,
          Offset(lmx, lmy),
          Offset(lmx + cos(leftAng - 0.78f) * tLen, lmy + sin(leftAng - 0.78f) * tLen),
          microStroke,
          StrokeCap.Round
        )
        val rmx = bx + rx * 0.58f
        val rmy = by + ry * 0.58f
        drawLine(
          subCol,
          Offset(rmx, rmy),
          Offset(rmx + cos(rightAng + 0.78f) * tLen, rmy + sin(rightAng + 0.78f) * tLen),
          microStroke,
          StrokeCap.Round
        )
      }
    }
  }
}

// =====================================================================
// 3. КАРТОЧКА НАСТРОЕК "THEMES" (РАСШИРЯЕМЫЕ СЕЗОННЫЕ ТЕМЫ, ВКЛ. ПО УМОЛЧАНИЮ)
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
              scheduledTheme != null && isUltra -> "Активна: ${scheduledTheme.displayName} Ultra (${scheduledTheme.dateRangeLabel})"
              scheduledTheme != null -> "Активна: ${scheduledTheme.displayName} (${scheduledTheme.dateRangeLabel})"
              forcePreview && isUltra -> "Предпросмотр: Frozen Holiday Ultra"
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
