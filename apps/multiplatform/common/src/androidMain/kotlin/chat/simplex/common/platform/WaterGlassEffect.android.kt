package chat.simplex.common.platform

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect

actual class WaterGlassShaderHolder {
  private var cachedBlurRadiusPx: Float = -1f
  private var cachedBlurEffect: AndroidRenderEffect? = null

  private val fluidShader: RuntimeShader? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    try {
      RuntimeShader(VISCOUS_FLUID_AGSL)
    } catch (_: Throwable) {
      null
    }
  } else {
    null
  }

  actual val supportsRealBlur: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

  actual val supportsFluidShader: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && fluidShader != null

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
  ): RenderEffect? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    if (widthPx <= 1f || heightPx <= 1f) return null

    val radius = blurRadiusPx.coerceAtLeast(1f)
    val blurEffect = if (cachedBlurEffect != null && cachedBlurRadiusPx == radius) {
      cachedBlurEffect!!
    } else {
      AndroidRenderEffect.createBlurEffect(radius, radius, Shader.TileMode.MIRROR).also {
        cachedBlurEffect = it
        cachedBlurRadiusPx = radius
      }
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && fluidShader != null) {
      return try {
        fluidShader.setFloatUniform("resolution", widthPx, heightPx)
        fluidShader.setFloatUniform("cornerRadius", cornerRadiusPx)
        fluidShader.setFloatUniform("flowPhase", flowPhase)
        fluidShader.setFloatUniform("inertia", inertia)
        fluidShader.setFloatUniform("velocity", velocity)
        fluidShader.setFloatUniform("energy", energy)
        fluidShader.setFloatUniform("isDark", isDark)
        val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(fluidShader, "content")
        AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
      } catch (_: Throwable) {
        blurEffect.asComposeRenderEffect()
      }
    }

    return blurEffect.asComposeRenderEffect()
  }

  companion object {
    private const val VISCOUS_FLUID_AGSL = """
      uniform shader content;
      uniform float2 resolution;
      uniform float cornerRadius;
      uniform float flowPhase;
      uniform float inertia;
      uniform float velocity;
      uniform float energy;
      uniform float isDark;

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      // 3D-профиль высоты вязкой прозрачной жидкости с учётом инерции прокрутки
      float viscousHeight(float2 pos, float2 halfSize, float r) {
        float2 p = pos - halfSize;

        // 1. Выпуклый купол капли и вязкий мениск по краям элемента
        float d = sdRoundedBox(p, halfSize, r);
        float edgeWidth = min(22.0, min(halfSize.x, halfSize.y) * 0.72);
        float t = clamp(-d / max(edgeWidth, 1.0), 0.0, 1.0);
        float u = 1.0 - t;
        float dome = 1.0 - u * u * u;

        // 2. Густые перетекающие волны с domain-warping и вытягиванием вдоль направления скролла
        float2 uv = pos * 0.017;
        uv.y = uv.y / (1.0 + energy * 0.35) - flowPhase * 0.42;

        float wx = sin(uv.y * 1.45 + flowPhase * 0.35) + cos(uv.x * 1.10 - flowPhase * 0.25);
        float wy = cos(uv.x * 1.35 - flowPhase * 0.30) + sin(uv.y * 1.10 + flowPhase * 0.20);
        float2 warped = uv + float2(wx, wy) * (0.42 + energy * 0.32);

        float swell = sin(warped.x * 1.35 + warped.y * 0.75 + flowPhase * 0.28) * 0.55
                    + cos(warped.x * 0.85 - warped.y * 1.45 - flowPhase * 0.24) * 0.45;
        swell *= (0.34 + energy * 0.92);

        // 3. Инерционное смещение массы жидкости к верхнему или нижнему краю при прокрутке
        float normY = p.y / max(halfSize.y, 1.0);
        float sloshTilt = (inertia * 0.85 + velocity * 0.14) * normY;
        float sloshWave = sin(normY * 2.2 - inertia * 1.7) * energy * 0.34;

        return dome * (1.22 + sloshTilt * 0.38) + swell * (0.32 + 0.68 * dome) + sloshWave * dome;
      }

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));

        // Центральные разности для точной 3D-нормали и кривизны поверхности
        float stepPx = 2.0;
        float hC = viscousHeight(fragCoord, halfSize, r);
        float hL = viscousHeight(fragCoord - float2(stepPx, 0.0), halfSize, r);
        float hR = viscousHeight(fragCoord + float2(stepPx, 0.0), halfSize, r);
        float hU = viscousHeight(fragCoord - float2(0.0, stepPx), halfSize, r);
        float hD = viscousHeight(fragCoord + float2(0.0, stepPx), halfSize, r);

        float2 grad = float2(hR - hL, hD - hU) / (2.0 * stepPx);
        float3 N = normalize(float3(-grad.x * 18.0, -grad.y * 18.0, 1.0));
        float3 V = float3(0.0, 0.0, 1.0);
        float3 R = 2.0 * N.z * N - V;

        // 1. Преломление света сквозь вязкую среду + лёгкая дисперсия на крутых изгибах
        float slope = length(N.xy);
        float2 refractVec = -N.xy * (14.5 + energy * 10.5);
        float disp = slope * (1.25 + energy * 1.15);
        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));

        float2 baseCoord = fragCoord + refractVec;
        float2 coordR = clamp(baseCoord + N.xy * disp, float2(0.0), maxCoord);
        float2 coordG = clamp(baseCoord, float2(0.0), maxCoord);
        float2 coordB = clamp(baseCoord - N.xy * disp, float2(0.0), maxCoord);

        half rCh = content.eval(coordR).r;
        half gCh = content.eval(coordG).g;
        half bCh = content.eval(coordB).b;
        half aCh = content.eval(coordG).a;
        half3 refracted = half3(rCh, gCh, bCh);

        // 2. Отражение Френеля (усиление отражения под острыми углами к поверхности)
        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.04 + 0.96 * pow(1.0 - ndotv, 3.2);

        // Отражение окружения вдоль отражённого луча R
        float envGrad = clamp(-R.y * 0.5 + 0.5, 0.0, 1.0);
        half3 envColor = mix(half3(0.45, 0.58, 0.72), half3(1.0, 0.99, 0.98), half(envGrad));

        // 3. Два влажных блика, скользящих по жидкости при инерции прокрутки
        float3 lightDir1 = normalize(float3(-0.35, -0.68 + inertia * 0.20, 0.85));
        float3 halfVec1 = normalize(lightDir1 + V);
        float specSharp = pow(max(0.0, dot(N, halfVec1)), 42.0);
        float specBroad = pow(max(0.0, dot(N, halfVec1)), 9.0);

        float3 lightDir2 = normalize(float3(0.45, 0.72 - inertia * 0.16, 0.65));
        float3 halfVec2 = normalize(lightDir2 + V);
        float specRim = pow(max(0.0, dot(N, halfVec2)), 20.0);

        // 4. Фокусировка света (каустика) и глубина толщи жидкости
        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float caustic = clamp(-laplacian * 2.4, 0.0, 1.0) * (0.35 + energy * 0.65);
        float depthShade = 0.94 + 0.08 * clamp(hC * 0.5, 0.0, 1.0);

        float reflScale = mix(0.42, 0.28, isDark);
        float specScale = mix(0.58, 0.44, isDark);
        float causticScale = mix(0.15, 0.10, isDark);

        half3 color = refracted * half(depthShade);
        color = mix(color, envColor, half(fresnel * reflScale));
        color += half3(1.0, 0.99, 0.97) * half(specSharp * specScale + specBroad * 0.08);
        color += half3(0.82, 0.92, 1.0) * half(specRim * specScale * 0.45 + caustic * causticScale);

        return half4(clamp(color, half3(0.0), half3(1.0)), aCh);
      }
    """
  }
}
