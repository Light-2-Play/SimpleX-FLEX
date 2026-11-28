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
    isDark: Float
  ): RenderEffect? = null
}
