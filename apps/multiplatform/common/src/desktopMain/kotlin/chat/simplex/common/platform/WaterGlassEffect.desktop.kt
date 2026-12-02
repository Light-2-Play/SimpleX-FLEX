package chat.simplex.common.platform

import androidx.compose.ui.graphics.RenderEffect

actual class WaterGlassShaderHolder {
  actual val supportsRealBlur: Boolean = false
  actual val supportsFluidShader: Boolean = false

  actual fun buildRenderEffect(
    widthPx: Float,
    heightPx: Float,
    blurRadiusPx: Float,
    cornerRadiusPx: Float,
    flowPhase: Float,
    inertia: Float,
    velocity: Float,
    energy: Float,
    isDark: Float,
    ultraMode: Boolean
  ): RenderEffect? = null
}

actual class SettingsRimShaderHolder {
  actual val supportsRimShader: Boolean = false

  actual fun buildRimReflectionEffect(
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
    ultraMode: Boolean
  ): RenderEffect? = null
}
