package chat.simplex.common.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

private fun readSystemColor(context: Context, name: String): Color? {
  val id = context.resources.getIdentifier(name, "color", "android")
  if (id == 0) return null
  return try {
    Color(ContextCompat.getColor(context, id))
  } catch (_: Throwable) {
    null
  }
}

@Composable
actual fun rememberSystemDynamicPalette(isDark: Boolean): FlexDynamicPalette? {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
  val context = LocalContext.current
  val config = LocalConfiguration.current

  return remember(isDark, config) {
    val suffix = if (isDark) "dark" else "light"

    val palette = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      val primary = readSystemColor(context, "system_primary_$suffix")
      val onPrimary = readSystemColor(context, "system_on_primary_$suffix")
      val primaryContainer = readSystemColor(context, "system_primary_container_$suffix")
      val onPrimaryContainer = readSystemColor(context, "system_on_primary_container_$suffix")
      val secondary = readSystemColor(context, "system_secondary_$suffix")
      val secondaryContainer = readSystemColor(context, "system_secondary_container_$suffix")
      val onSecondaryContainer = readSystemColor(context, "system_on_secondary_container_$suffix")
      val tertiary = readSystemColor(context, "system_tertiary_$suffix")
      val onTertiary = readSystemColor(context, "system_on_tertiary_$suffix")
      val tertiaryContainer = readSystemColor(context, "system_tertiary_container_$suffix")
      val onTertiaryContainer = readSystemColor(context, "system_on_tertiary_container_$suffix")
      val surface = readSystemColor(context, "system_surface_$suffix")
      val onSurface = readSystemColor(context, "system_on_surface_$suffix")
      val surfaceContainerLowest = readSystemColor(context, "system_surface_container_lowest_$suffix")
      val surfaceContainer = readSystemColor(context, "system_surface_container_$suffix")
      val surfaceContainerHigh = readSystemColor(context, "system_surface_container_high_$suffix")
      val background = readSystemColor(context, "system_background_$suffix") ?: surface
      val outlineVariant = readSystemColor(context, "system_outline_variant_$suffix")

      if (
        primary != null && onPrimary != null &&
        primaryContainer != null && onPrimaryContainer != null &&
        secondary != null && secondaryContainer != null && onSecondaryContainer != null &&
        tertiary != null && onTertiary != null &&
        tertiaryContainer != null && onTertiaryContainer != null &&
        surface != null && surfaceContainer != null &&
        surfaceContainerHigh != null && background != null && outlineVariant != null
      ) {
        FlexDynamicPalette(
          isSystemDynamic = true,
          isDark = isDark,
          primary = primary,
          onPrimary = onPrimary,
          primaryContainer = primaryContainer,
          onPrimaryContainer = onPrimaryContainer,
          secondary = secondary,
          secondaryContainer = secondaryContainer,
          onSecondaryContainer = onSecondaryContainer,
          tertiary = tertiary,
          onTertiary = onTertiary,
          tertiaryContainer = tertiaryContainer,
          onTertiaryContainer = onTertiaryContainer,
          background = background,
          surface = surface,
          onSurface = onSurface ?: if (isDark) Color(0xFFE6E1E5) else Color(0xFF191C1E),
          surfaceContainerLowest = surfaceContainerLowest ?: if (isDark) background else Color.White,
          surfaceContainer = surfaceContainer,
          surfaceContainerHigh = surfaceContainerHigh,
          outlineVariant = outlineVariant
        )
      } else null
    } else null

    val resolved = palette ?: run {
      val primary = readSystemColor(context, if (isDark) "system_accent1_200" else "system_accent1_600") ?: return@run null
      val onPrimary = readSystemColor(context, if (isDark) "system_accent1_800" else "system_accent1_0") ?: if (isDark) Color.Black else Color.White
      val primaryContainer = readSystemColor(context, if (isDark) "system_accent1_700" else "system_accent1_100") ?: primary
      val onPrimaryContainer = readSystemColor(context, if (isDark) "system_accent1_100" else "system_accent1_900") ?: onPrimary

      val secondary = readSystemColor(context, if (isDark) "system_accent2_200" else "system_accent2_600") ?: primary
      val secondaryContainer = readSystemColor(context, if (isDark) "system_accent2_700" else "system_accent2_100") ?: primaryContainer
      val onSecondaryContainer = readSystemColor(context, if (isDark) "system_accent2_100" else "system_accent2_900") ?: onPrimaryContainer

      val tertiary = readSystemColor(context, if (isDark) "system_accent3_200" else "system_accent3_600") ?: secondary
      val onTertiary = readSystemColor(context, if (isDark) "system_accent3_800" else "system_accent3_0") ?: onPrimary
      val tertiaryContainer = readSystemColor(context, if (isDark) "system_accent3_700" else "system_accent3_100") ?: secondaryContainer
      val onTertiaryContainer = readSystemColor(context, if (isDark) "system_accent3_100" else "system_accent3_900") ?: onSecondaryContainer

      val background = readSystemColor(context, if (isDark) "system_neutral1_900" else "system_neutral1_10") ?: if (isDark) Color(0xFF101418) else Color(0xFFFAFBFD)
      val surface = readSystemColor(context, if (isDark) "system_neutral1_900" else "system_neutral1_10") ?: background
      val onSurface = readSystemColor(context, if (isDark) "system_neutral1_100" else "system_neutral1_900") ?: if (isDark) Color(0xFFE6E1E5) else Color(0xFF191C1E)
      val surfaceContainerLowest = if (isDark) Color(0xFF0C0F12) else Color.White
      val surfaceContainer = readSystemColor(context, if (isDark) "system_neutral1_800" else "system_neutral1_50") ?: surface
      val surfaceContainerHigh = readSystemColor(context, if (isDark) "system_neutral1_700" else "system_neutral1_100") ?: surfaceContainer
      val outlineVariant = readSystemColor(context, if (isDark) "system_neutral2_700" else "system_neutral2_200") ?: secondary.copy(alpha = 0.25f)

      FlexDynamicPalette(
        isSystemDynamic = true,
        isDark = isDark,
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = background,
        surface = surface,
        onSurface = onSurface,
        surfaceContainerLowest = surfaceContainerLowest,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        outlineVariant = outlineVariant
      )
    }

    FlexDynamicPaletteRegistry.update(isDark, resolved)
    resolved
  }
}
