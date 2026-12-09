package chat.simplex.common.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import kotlin.math.abs

enum class DynamicColorStyleHint {
  NEUTRAL,
  SOFT,
  BRIGHT,
  BOLD
}

@Immutable
data class FlexDynamicPalette(
  val isSystemDynamic: Boolean,
  val isDark: Boolean,
  val primary: Color,
  val onPrimary: Color,
  val primaryContainer: Color,
  val onPrimaryContainer: Color,
  val secondary: Color,
  val secondaryContainer: Color,
  val onSecondaryContainer: Color,
  val tertiary: Color,
  val onTertiary: Color,
  val tertiaryContainer: Color,
  val onTertiaryContainer: Color,
  val background: Color,
  val surface: Color,
  val surfaceContainer: Color,
  val surfaceContainerHigh: Color,
  val outlineVariant: Color
) {
  /**
   * Реальная насыщенность палитры (0..1): низкая в Neutral, средняя в Soft, высокая в Bright/Bold.
   * Используется для адаптивной тонировки LiquidGlassSurface и карточек.
   */
  val primaryChroma: Float get() = colorSaturation(primary)
  val tertiaryChroma: Float get() = colorSaturation(tertiary)

  /**
   * True в режиме Bold (и Expressive), когда tertiary заметно отличается по оттенку от primary
   * (например, бирюзовый primary + розовый tertiary).
   */
  val hasContrastingTertiary: Boolean
    get() = tertiaryChroma > 0.24f && hueDistanceDegrees(primary, tertiary) > 38f

  val styleHint: DynamicColorStyleHint
    get() = when {
      primaryChroma < 0.14f && tertiaryChroma < 0.14f -> DynamicColorStyleHint.NEUTRAL
      hasContrastingTertiary -> DynamicColorStyleHint.BOLD
      primaryChroma > 0.48f -> DynamicColorStyleHint.BRIGHT
      else -> DynamicColorStyleHint.SOFT
    }
}

val LocalFlexDynamicPalette = staticCompositionLocalOf<FlexDynamicPalette?> { null }

@Composable
expect fun rememberSystemDynamicPalette(isDark: Boolean): FlexDynamicPalette?

private fun colorSaturation(c: Color): Float {
  val maxC = maxOf(c.red, c.green, c.blue)
  val minC = minOf(c.red, c.green, c.blue)
  if (maxC <= 0.0001f) return 0f
  return ((maxC - minC) / maxC).coerceIn(0f, 1f)
}

private fun colorHueDegrees(c: Color): Float {
  val r = c.red
  val g = c.green
  val b = c.blue
  val maxC = maxOf(r, g, b)
  val minC = minOf(r, g, b)
  val delta = maxC - minC
  if (delta < 0.0001f) return 0f
  val raw = when (maxC) {
    r -> ((g - b) / delta) % 6f
    g -> ((b - r) / delta) + 2f
    else -> ((r - g) / delta) + 4f
  } * 60f
  return if (raw < 0f) raw + 360f else raw
}

private fun hueDistanceDegrees(a: Color, b: Color): Float {
  val diff = abs(colorHueDegrees(a) - colorHueDegrees(b))
  return if (diff > 180f) 360f - diff else diff
}
