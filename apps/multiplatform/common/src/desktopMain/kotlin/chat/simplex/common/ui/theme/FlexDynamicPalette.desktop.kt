package chat.simplex.common.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

@Composable
actual fun rememberSystemDynamicPalette(isDark: Boolean): FlexDynamicPalette? {
  val winSet = rememberWindowsAdaptiveColorSet(isDark)

  val palette = remember(winSet, isDark) {
    if (winSet == null) {
      FlexDynamicPaletteRegistry.update(isDark, null)
      null
    } else {
      FlexDynamicPalette(
        isSystemDynamic = true,
        isDark = winSet.isDark,
        primary = winSet.primary,
        onPrimary = winSet.onPrimary,
        primaryContainer = winSet.primaryContainer,
        onPrimaryContainer = contrastingOnColor(winSet.primaryContainer, winSet.primary),
        secondary = winSet.secondary,
        secondaryContainer = winSet.secondaryContainer,
        onSecondaryContainer = contrastingOnColor(winSet.secondaryContainer, winSet.secondary),
        tertiary = winSet.tertiary,
        onTertiary = contrastingOnAccent(winSet.tertiary),
        tertiaryContainer = winSet.tertiaryContainer,
        onTertiaryContainer = contrastingOnColor(winSet.tertiaryContainer, winSet.tertiary),
        background = winSet.background,
        surface = if (winSet.isDark) winSet.surfaceContainer else winSet.surfaceContainerLowest,
        onSurface = winSet.onSurface,
        surfaceContainerLowest = winSet.surfaceContainerLowest,
        surfaceContainer = winSet.surfaceContainer,
        surfaceContainerHigh = winSet.surfaceContainerHigh,
        outlineVariant = winSet.outlineVariant,
      ).also { built ->
        // Обновляем синхронно до первого кадра, чтобы canvasColorForCurrentTheme() и sectionCardColor() сразу подхватили тон обоев
        FlexDynamicPaletteRegistry.update(isDark, built)
      }
    }
  }

  SideEffect {
    FlexDynamicPaletteRegistry.update(isDark, palette)
  }

  return palette
}

private fun contrastingOnColor(container: Color, accent: Color): Color =
  if (container.luminance() > 0.42f) {
    lerp(Color(0xFF101418), accent, 0.22f)
  } else {
    lerp(Color.White, accent, 0.18f)
  }

private fun contrastingOnAccent(accent: Color): Color =
  if (accent.luminance() > 0.42f) {
    lerp(Color(0xFF101418), accent, 0.16f)
  } else {
    Color.White
  }
