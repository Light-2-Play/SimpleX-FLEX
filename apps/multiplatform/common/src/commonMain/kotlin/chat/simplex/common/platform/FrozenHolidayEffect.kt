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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.ui.theme.LocalFlexDynamicPalette
import java.io.File
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

enum class FrozenWeatherType(
  val id: String,
  val displayName: String,
  val flakeCount: Int,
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

object FrozenHolidayConfig {
  private fun getDir(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun readText(name: String, default: String): String = try {
    File(getDir(), name).readText().trim().ifEmpty { default }
  } catch (_: Throwable) {
    default
  }

  private fun writeText(name: String, value: String) {
    try {
      File(getDir(), name).writeText(value)
    } catch (_: Throwable) {
    }
  }

  /**
   * Праздничное окно: строго с 25 декабря по 25 января включительно.
   */
  fun computeIsHolidayDateWindow(): Boolean {
    val cal = Calendar.getInstance()
    val month = cal.get(Calendar.MONTH)
    val day = cal.get(Calendar.DAY_OF_MONTH)
    return (month == Calendar.DECEMBER && day >= 25) || (month == Calendar.JANUARY && day <= 25)
  }

  val inHolidayWindowState: MutableState<Boolean> by lazy {
    mutableStateOf(computeIsHolidayDateWindow())
  }

  val enabledState: MutableState<Boolean> by lazy {
    mutableStateOf(readText("frozen_holiday_enabled.txt", "true") == "true")
  }

  val weatherState: MutableState<FrozenWeatherType> by lazy {
    mutableStateOf(FrozenWeatherType.fromId(readText("frozen_holiday_weather.txt", FrozenWeatherType.REGULAR_SNOW.id)))
  }

  val forcePreviewState: MutableState<Boolean> by lazy {
    mutableStateOf(readText("frozen_holiday_preview.txt", "false") == "true")
  }

  fun refreshDateWindow() {
    val current = computeIsHolidayDateWindow()
    if (inHolidayWindowState.value != current) {
      inHolidayWindowState.value = current
    }
  }

  var enabled: Boolean
    get() = enabledState.value
    set(value) {
      if (enabledState.value != value) enabledState.value = value
      writeText("frozen_holiday_enabled.txt", value.toString())
    }

  var weather: FrozenWeatherType
    get() = weatherState.value
    set(value) {
      if (weatherState.value != value) weatherState.value = value
      writeText("frozen_holiday_weather.txt", value.id)
    }

  var forcePreview: Boolean
    get() = forcePreviewState.value
    set(value) {
      if (forcePreviewState.value != value) forcePreviewState.value = value
      writeText("frozen_holiday_preview.txt", value.toString())
    }

  val isFrozenThemeActive: Boolean
    get() = enabledState.value && (inHolidayWindowState.value || forcePreviewState.value)

  val activeWeather: FrozenWeatherType?
    get() = if (isFrozenThemeActive) weatherState.value else null

  val effectiveFrostLevel: Float
    get() = activeWeather?.frostIntensity ?: 0f

  val effectiveSnowCapLevel: Float
    get() = activeWeather?.snowCapIntensity ?: 0f
}

// =====================================================================
// 1. МНОГОСЛОЙНЫЙ РЕАЛИСТИЧНЫЙ СНЕГОПАД (0 АЛЛОКАЦИЙ НА КАДР)
// =====================================================================
private class SnowParticle(
  var x: Float,
  var y: Float,
  val depth: Float,      // 0.25 (дальний план) .. 1.0 (ближний план)
  val radiusDp: Float,
  val speedMult: Float,
  val phase: Float,
  val swayFreq: Float,
  val alphaBase: Float,
  val isCrystal: Boolean
)

@Composable
fun FrozenSnowfallOverlay(
  modifier: Modifier = Modifier
) {
  // Обновляем проверку даты при входе на экран
  LaunchedEffect(Unit) {
    FrozenHolidayConfig.refreshDateWindow()
  }

  val weather = FrozenHolidayConfig.activeWeather ?: return
  val isLight = MaterialTheme.colors.isLight

  val particles = remember {
    val rng = Random(20251225)
    Array(FrozenWeatherType.BLIZZARD.flakeCount) { i ->
      val depth = when {
        i % 5 == 0 -> 0.78f + rng.nextFloat() * 0.22f // ближний план
        i % 2 == 0 -> 0.48f + rng.nextFloat() * 0.30f // средний план
        else -> 0.24f + rng.nextFloat() * 0.24f       // дальний план
      }
      SnowParticle(
        x = rng.nextFloat(),
        y = rng.nextFloat(),
        depth = depth,
        radiusDp = 1.05f + depth * 2.55f,
        speedMult = 0.78f + rng.nextFloat() * 0.48f,
        phase = rng.nextFloat() * (2f * PI.toFloat()),
        swayFreq = 0.85f + rng.nextFloat() * 1.45f,
        alphaBase = 0.36f + depth * 0.56f,
        isCrystal = depth > 0.82f && (i % 3 == 0)
      )
    }
  }

  var frameTick by remember { mutableLongStateOf(0L) }
  var windTime by remember { mutableFloatStateOf(0f) }

  LaunchedEffect(weather) {
    var lastNanos = 0L
    var elapsed = windTime
    val activeCount = weather.flakeCount

    while (true) {
      withFrameNanos { now ->
        if (lastNanos == 0L) {
          lastNanos = now
          return@withFrameNanos
        }
        val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastNanos = now
        elapsed += dt

        val gust = sin(elapsed * 0.72f) * weather.gustStrength +
          sin(elapsed * 1.68f + 1.3f) * (weather.gustStrength * 0.42f)
        val totalWind = weather.baseWind + gust

        for (i in 0 until activeCount) {
          val p = particles[i]
          val parallax = 0.45f + p.depth * 0.85f
          val sway = sin(elapsed * p.swayFreq + p.phase) * weather.swayStrength * parallax

          p.y += weather.fallSpeed * p.speedMult * parallax * dt
          p.x += (totalWind * parallax + sway) * dt

          if (p.y > 1.03f) {
            p.y = -0.03f
            p.x = ((p.x * 1.37f + p.phase * 0.13f) % 1f + 1f) % 1f
          }
          if (p.x > 1.04f) p.x -= 1.08f
          if (p.x < -0.04f) p.x += 1.08f
        }

        windTime = elapsed
        frameTick = now
      }
    }
  }

  val flakeCore = if (isLight) Color(0xFFFFFFFF) else Color(0xFFF3FAFF)
  val flakeHalo = if (isLight) Color(0xFF7CB6E6) else Color(0xFFBFE6FF)
  val activeCount = weather.flakeCount
  val isBlizzard = weather == FrozenWeatherType.BLIZZARD

  Canvas(modifier = modifier.fillMaxSize()) {
    @Suppress("UNUSED_VARIABLE")
    val tick = frameTick
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) return@Canvas

    val dpPx = density
    val streakX = if (isBlizzard) 7.5f * dpPx else 0f
    val streakY = if (isBlizzard) 4.2f * dpPx else 0f

    for (i in 0 until activeCount) {
      val p = particles[i]
      val cx = p.x * w
      val cy = p.y * h
      val r = p.radiusDp * dpPx
      val alpha = p.alphaBase * (if (isLight) 0.90f else 0.86f)

      if (isBlizzard && p.depth > 0.55f) {
        // Лёгкий ветровой шлейф в метель
        drawLine(
          color = flakeHalo.copy(alpha = alpha * 0.30f),
          start = Offset(cx - streakX * p.depth, cy - streakY * p.depth),
          end = Offset(cx, cy),
          strokeWidth = r * 1.15f,
          cap = StrokeCap.Round
        )
      }

      // Мягкий ореол (особенно важен для видимости на светлой теме)
      drawCircle(
        color = flakeHalo.copy(alpha = alpha * (if (isLight) 0.34f else 0.24f)),
        radius = r * 1.75f,
        center = Offset(cx, cy)
      )

      if (p.isCrystal && !isBlizzard) {
        // Тонкий 6-лучевой кристаллик на крупных ближних снежинках
        val arm = r * 1.35f
        val stroke = (r * 0.32f).coerceAtLeast(1f)
        val col = flakeCore.copy(alpha = alpha)
        for (a in 0 until 3) {
          val rad = (a * PI / 3.0) + (windTime * 0.45 + p.phase)
          val dx = (cos(rad) * arm).toFloat()
          val dy = (sin(rad) * arm).toFloat()
          drawLine(
            color = col,
            start = Offset(cx - dx, cy - dy),
            end = Offset(cx + dx, cy + dy),
            strokeWidth = stroke,
            cap = StrokeCap.Round
          )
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
// 2. ДЕКОРАТОР LIQUID CAPSULE: СНЕЖНЫЕ ШАПКИ + МОРОЗНЫЕ УЗОРЫ ПО УГЛАМ
// =====================================================================
@Composable
fun Modifier.frozenCapsuleOverlay(
  cornerRadius: Dp,
  showSnowCap: Boolean = true
): Modifier {
  val weather = FrozenHolidayConfig.activeWeather ?: return this
  val isLight = MaterialTheme.colors.isLight
  val snowPath = remember { Path() }
  val shadowPath = remember { Path() }

  return this.drawWithContent {
    drawContent()

    val w = size.width
    val h = size.height
    if (w < 28.dp.toPx() || h < 24.dp.toPx()) return@drawWithContent

    val frost = weather.frostIntensity
    val snowCap = weather.snowCapIntensity
    val crPx = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)

    // А. Морозные веточки инея в углах элемента (видны и поверх AGSL-инея, и на Android <= 12)
    val crystalBase = minOf(w, h) * 0.28f * weather.cornerCrystalReach
    val crystalLen = crystalBase.coerceIn(10.dp.toPx(), 34.dp.toPx())
    val crystalColor = if (isLight) {
      Color(0xFFFFFFFF).copy(alpha = 0.52f + frost * 0.30f)
    } else {
      Color(0xFFCDEEFF).copy(alpha = 0.28f + frost * 0.36f)
    }
    val edgeFrostColor = if (isLight) {
      Color(0xFFE6F5FF).copy(alpha = 0.32f + frost * 0.28f)
    } else {
      Color(0xFF9AD4FF).copy(alpha = 0.14f + frost * 0.24f)
    }

    // Верхние углы промерзают сильнее, нижние — мягче
    drawFrostCornerCluster(
      origin = Offset(crPx * 0.22f, crPx * 0.22f),
      baseAngleRad = (PI * 0.25).toFloat(),
      length = crystalLen,
      intensity = frost,
      color = crystalColor,
      glowColor = edgeFrostColor
    )
    drawFrostCornerCluster(
      origin = Offset(w - crPx * 0.22f, crPx * 0.22f),
      baseAngleRad = (PI * 0.75).toFloat(),
      length = crystalLen,
      intensity = frost,
      color = crystalColor,
      glowColor = edgeFrostColor
    )
    if (frost >= 0.55f && h >= 44.dp.toPx()) {
      drawFrostCornerCluster(
        origin = Offset(crPx * 0.22f, h - crPx * 0.22f),
        baseAngleRad = (-PI * 0.25).toFloat(),
        length = crystalLen * 0.72f,
        intensity = frost * 0.78f,
        color = crystalColor.copy(alpha = crystalColor.alpha * 0.75f),
        glowColor = edgeFrostColor.copy(alpha = edgeFrostColor.alpha * 0.7f)
      )
      drawFrostCornerCluster(
        origin = Offset(w - crPx * 0.22f, h - crPx * 0.22f),
        baseAngleRad = (-PI * 0.75).toFloat(),
        length = crystalLen * 0.72f,
        intensity = frost * 0.78f,
        color = crystalColor.copy(alpha = crystalColor.alpha * 0.75f),
        glowColor = edgeFrostColor.copy(alpha = edgeFrostColor.alpha * 0.7f)
      )
    }

    // Б. Снежная шапка вдоль верхнего края элемента (толщина зависит от погоды)
    if (showSnowCap && w >= 42.dp.toPx()) {
      val maxDepth = (2.6.dp.toPx() + snowCap * 5.2.dp.toPx()).coerceAtMost(h * 0.22f)
      val windShift = if (weather == FrozenWeatherType.BLIZZARD) 0.14f else 0.04f

      snowPath.reset()
      snowPath.moveTo(0f, 0f)
      snowPath.lineTo(w, 0f)
      snowPath.lineTo(w, maxDepth * 0.52f)

      val steps = 8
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
        snowPath.quadraticTo(xm, yControl, x0, if (s == 0) maxDepth * 0.48f else yEnd)
      }
      snowPath.close()

      // Холодная ледяная тень под снегом для объёма
      shadowPath.reset()
      shadowPath.addPath(snowPath, Offset(0f, 1.35.dp.toPx()))
      drawPath(
        path = shadowPath,
        color = (if (isLight) Color(0xFF77B4DF) else Color(0xFF4F90C4))
          .copy(alpha = (0.14f + snowCap * 0.16f))
      )

      val snowBrush = Brush.verticalGradient(
        colors = listOf(
          Color.White.copy(alpha = 0.78f + snowCap * 0.18f),
          Color(0xFFEAF6FF).copy(alpha = 0.62f + snowCap * 0.24f),
          Color(0xFFCDE9FF).copy(alpha = 0.24f + snowCap * 0.26f)
        ),
        startY = 0f,
        endY = maxDepth * 1.25f
      )
      drawPath(path = snowPath, brush = snowBrush)
    }
  }
}

private fun DrawScope.drawFrostCornerCluster(
  origin: Offset,
  baseAngleRad: Float,
  length: Float,
  intensity: Float,
  color: Color,
  glowColor: Color
) {
  val mainStroke = (1.05.dp.toPx() + intensity * 0.45.dp.toPx())
  val subStroke = mainStroke * 0.68f
  val rayAngles = floatArrayOf(-0.46f, 0f, 0.46f)
  val rayScales = floatArrayOf(0.76f, 1.0f, 0.74f)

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
      strokeWidth = mainStroke * 2.3f,
      cap = StrokeCap.Round
    )
    drawLine(
      color = color,
      start = origin,
      end = end,
      strokeWidth = mainStroke,
      cap = StrokeCap.Round
    )

    // Две пары хрустальных ответвлений на каждом луче (дендритный узор инея)
    val branches = if (intensity > 0.6f) 2 else 1
    for (b in 1..branches) {
      val frac = if (b == 1) 0.46f else 0.74f
      val bx = origin.x + dx * frac
      val by = origin.y + dy * frac
      val twigLen = rayLen * (if (b == 1) 0.36f else 0.24f)
      val leftAng = ang - 0.92f
      val rightAng = ang + 0.92f

      drawLine(
        color = color.copy(alpha = color.alpha * 0.85f),
        start = Offset(bx, by),
        end = Offset(bx + cos(leftAng) * twigLen, by + sin(leftAng) * twigLen),
        strokeWidth = subStroke,
        cap = StrokeCap.Round
      )
      drawLine(
        color = color.copy(alpha = color.alpha * 0.85f),
        start = Offset(bx, by),
        end = Offset(bx + cos(rightAng) * twigLen, by + sin(rightAng) * twigLen),
        strokeWidth = subStroke,
        cap = StrokeCap.Round
      )
    }
  }
}

// =====================================================================
// 3. ГОТОВАЯ КАРТОЧКА НАСТРОЕК FROZEN HOLIDAY (25 ДЕК — 25 ЯНВ)
// =====================================================================
@Composable
fun FrozenHolidaySettingsCard(
  modifier: Modifier = Modifier
) {
  val enabled = FrozenHolidayConfig.enabledState.value
  val selectedWeather = FrozenHolidayConfig.weatherState.value
  val inWindow = FrozenHolidayConfig.inHolidayWindowState.value
  val forcePreview = FrozenHolidayConfig.forcePreviewState.value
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
          Text(
            text = "Frozen Holiday",
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = onSurface
          )
          Text(
            text = if (inWindow) {
              "Сезонная тема активна (25 дек – 25 янв)"
            } else {
              "Автоматически с 25 декабря по 25 января"
            },
            fontSize = 12.5.sp,
            color = onSurface.copy(alpha = 0.66f)
          )
        }
        LiquidSwitch(
          checked = enabled,
          onCheckedChange = { FrozenHolidayConfig.enabled = it }
        )
      }

      if (enabled) {
        Text(
          text = "Вид погоды",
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

        if (!inWindow) {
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
                text = "Показать снег и иней до 25 декабря",
                fontSize = 12.sp,
                color = onSurface.copy(alpha = 0.62f)
              )
            }
            LiquidSwitch(
              checked = forcePreview,
              onCheckedChange = { FrozenHolidayConfig.forcePreview = it }
            )
          }
        }
      }
    }
  }
}
