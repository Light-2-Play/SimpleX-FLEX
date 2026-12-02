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

      float viscousHeight(float2 pos, float2 halfSize, float r) {
        float2 p = pos - halfSize;

        float d = sdRoundedBox(p, halfSize, r);
        float edgeWidth = min(22.0, min(halfSize.x, halfSize.y) * 0.72);
        float t = clamp(-d / max(edgeWidth, 1.0), 0.0, 1.0);
        float u = 1.0 - t;
        float dome = 1.0 - u * u * u;

        float2 uv = pos * 0.017;
        uv.y = uv.y / (1.0 + energy * 0.35) - flowPhase * 0.42;

        float wx = sin(uv.y * 1.45 + flowPhase * 0.35) + cos(uv.x * 1.10 - flowPhase * 0.25);
        float wy = cos(uv.x * 1.35 - flowPhase * 0.30) + sin(uv.y * 1.10 + flowPhase * 0.20);
        float2 warped = uv + float2(wx, wy) * (0.42 + energy * 0.32);

        float swell = sin(warped.x * 1.35 + warped.y * 0.75 + flowPhase * 0.28) * 0.55
                    + cos(warped.x * 0.85 - warped.y * 1.45 - flowPhase * 0.24) * 0.45;
        swell *= (0.34 + energy * 0.92);

        float normY = p.y / max(halfSize.y, 1.0);
        float sloshTilt = (inertia * 0.85 + velocity * 0.14) * normY;
        float sloshWave = sin(normY * 2.2 - inertia * 1.7) * energy * 0.34;

        return dome * (1.22 + sloshTilt * 0.38) + swell * (0.32 + 0.68 * dome) + sloshWave * dome;
      }

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));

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

        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.04 + 0.96 * pow(1.0 - ndotv, 3.2);

        float envGrad = clamp(-R.y * 0.5 + 0.5, 0.0, 1.0);
        half3 envColor = mix(half3(0.45, 0.58, 0.72), half3(1.0, 0.99, 0.98), half(envGrad));

        float3 lightDir1 = normalize(float3(-0.35, -0.68 + inertia * 0.20, 0.85));
        float3 halfVec1 = normalize(lightDir1 + V);
        float specSharp = pow(max(0.0, dot(N, halfVec1)), 42.0);
        float specBroad = pow(max(0.0, dot(N, halfVec1)), 9.0);

        float3 lightDir2 = normalize(float3(0.45, 0.72 - inertia * 0.16, 0.65));
        float3 halfVec2 = normalize(lightDir2 + V);
        float specRim = pow(max(0.0, dot(N, halfVec2)), 20.0);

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

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """
  }
}

actual class SettingsRimShaderHolder {
  private val rimShader: RuntimeShader? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    try {
      RuntimeShader(SETTINGS_RIM_REFLECTION_AGSL)
    } catch (_: Throwable) {
      null
    }
  } else {
    null
  }

  actual val supportsRimShader: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && rimShader != null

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
    isDark: Float
  ): RenderEffect? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || rimShader == null) return null
    if (totalWidthPx <= 1f || totalHeightPx <= 1f || cardWidthPx <= 1f || cardHeightPx <= 1f) return null

    return try {
      rimShader.setFloatUniform("resolution", totalWidthPx, totalHeightPx)
      rimShader.setFloatUniform("cardSize", cardWidthPx, cardHeightPx)
      rimShader.setFloatUniform("bleed", bleedXPx, bleedYPx)
      rimShader.setFloatUniform("cornerRadius", cornerRadiusPx)
      rimShader.setFloatUniform("rimWidth", rimWidthPx)
      rimShader.setFloatUniform("flowPhase", flowPhase)
      rimShader.setFloatUniform("inertia", inertia)
      rimShader.setFloatUniform("energy", energy)
      rimShader.setFloatUniform("primaryRgb", primaryR, primaryG, primaryB)
      rimShader.setFloatUniform("isDark", isDark)
      AndroidRenderEffect.createRuntimeShaderEffect(rimShader, "content").asComposeRenderEffect()
    } catch (_: Throwable) {
      null
    }
  }

  companion object {
    private const val SETTINGS_RIM_REFLECTION_AGSL = """
      uniform shader content;
      uniform float2 resolution;
      uniform float2 cardSize;
      uniform float2 bleed;
      uniform float cornerRadius;
      uniform float rimWidth;
      uniform float flowPhase;
      uniform float inertia;
      uniform float energy;
      uniform float3 primaryRgb;
      uniform float isDark;

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      half3 sampleSafe(float2 coord, float2 maxCoord, half3 fallbackCol) {
        half4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        half3 unpremul = s.rgb / max(s.a, half(0.001));
        return mix(fallbackCol, unpremul, s.a);
      }

      half4 main(float2 fragCoord) {
        float2 halfCard = max(cardSize * 0.5, float2(1.0));
        float2 cardCenter = bleed + halfCard;
        float2 p = fragCoord - cardCenter;
        float r = min(cornerRadius, min(halfCard.x, halfCard.y));

        float d = sdRoundedBox(p, halfCard, r);

        // Маска строго на область жидкого ободка внутри границ карточки
        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-rimWidth, -rimWidth * 0.08, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        // Внешняя нормаль к скруглённому краю карточки
        float eps = 1.5;
        float dx = sdRoundedBox(p + float2(eps, 0.0), halfCard, r) - sdRoundedBox(p - float2(eps, 0.0), halfCard, r);
        float dy = sdRoundedBox(p + float2(0.0, eps), halfCard, r) - sdRoundedBox(p - float2(0.0, eps), halfCard, r);
        float2 edgeN = normalize(float2(dx, dy) + float2(0.0001));

        // Положение по толщине ободка: 0 у внутренней границы, 1 у внешнего края
        float rimT = clamp(1.0 + d / max(rimWidth, 1.0), 0.0, 1.0);

        // Лёгкая вязкая деформация и инерция от скорости скролла
        float wave1 = sin(fragCoord.x * 0.042 + flowPhase * 0.9) * cos(fragCoord.y * 0.035 - flowPhase * 0.65);
        float wave2 = cos(fragCoord.x * 0.026 - fragCoord.y * 0.032 + flowPhase * 0.55);
        float2 viscousWarp = float2(
          wave1 * (2.2 + energy * 4.5),
          wave2 * (1.8 + energy * 3.8) - inertia * 10.0
        );

        // Вылет луча отражения за границу карточки — в верхние и нижние соседние пункты
        float verticalEmphasis = 0.42 + 0.58 * abs(edgeN.y);
        float reach = (14.0 + rimT * 26.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half3 dynPrimary = half3(primaryRgb);
        half3 fallbackCol = mix(half3(0.95, 0.93, 0.92), half3(0.10, 0.11, 0.14), half(isDark));
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.18));

        // 5-точечный мягкий захват отражения + лёгкая оптическая дисперсия на грани
        float spread = 3.2 + (1.0 - rimT) * 4.2 + energy * 2.2;
        float2 tang = float2(-edgeN.y, edgeN.x);
        half3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        half3 c1 = sampleSafe(sampleCenter + tang * spread, maxCoord, fallbackCol);
        half3 c2 = sampleSafe(sampleCenter - tang * spread, maxCoord, fallbackCol);
        half3 c3 = sampleSafe(sampleCenter + edgeN * (spread * 0.7), maxCoord, fallbackCol);
        half3 c4 = sampleSafe(sampleCenter - edgeN * (spread * 0.55), maxCoord, fallbackCol);
        half3 reflected = (c0 * half(0.32) + (c1 + c2) * half(0.20) + (c3 + c4) * half(0.14));

        // Слегка усиливаем насыщенность отражённых пунктов, чтобы цветные иконки и тумблеры красиво играли в ободке
        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.32)), half3(0.0), half3(1.0));

        // 3D-нормаль изогнутого жидкого ободка и скользящий влажный блик
        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wave1 * 0.12,
          edgeN.y * (0.48 + rimT * 0.52) + wave2 * 0.12,
          1.0 - rimT * 0.52
        ));
        float3 V = float3(0.0, 0.0, 1.0);
        float3 L1 = normalize(float3(-0.32, -0.74 + inertia * 0.22, 0.85));
        float3 L2 = normalize(float3(0.36, 0.76 - inertia * 0.20, 0.72));
        float specTop = pow(max(0.0, dot(surfN, normalize(L1 + V))), 24.0);
        float specBottom = pow(max(0.0, dot(surfN, normalize(L2 + V))), 18.0);

        float fresnel = pow(rimT, 1.45);
        float hairline = smoothstep(-2.4, -0.35, d) * outerMask;

        // Сохраняем гармоничную связь с динамическим цветом Material Design
        half3 tintedRefl = mix(reflected, dynPrimary, half(0.16 + 0.08 * (1.0 - rimT)));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.22));
        half specPower = half(mix(0.55, 0.42, isDark));

        half3 finalRgb = tintedRefl
          + specColor * half(specTop * specPower + specBottom * specPower * 0.55)
          + mix(half3(1.0), dynPrimary, half(0.32)) * half(hairline * mix(0.30, 0.22, isDark));

        float baseAlpha = mix(0.68, 0.76, isDark);
        float finalAlpha = clamp(
          rimMask * (0.18 + fresnel * baseAlpha) + hairline * 0.28 + (specTop + specBottom * 0.5) * rimMask * 0.25,
          0.0,
          0.92
        );

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        // Premultiplied alpha (обязательно для AGSL RuntimeShader)
        return half4(finalRgb * half(finalAlpha), half(finalAlpha));
      }
    """
  }
}
