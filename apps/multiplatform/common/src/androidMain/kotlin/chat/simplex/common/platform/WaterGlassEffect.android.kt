package chat.simplex.common.platform

import android.content.Context
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect

private object LiquidTiltTracker : SensorEventListener {
  private var active = false
  private var sensorManager: SensorManager? = null

  @Volatile var tiltX: Float = 0f
    private set
  @Volatile var tiltY: Float = 0f
    private set

  fun setEnabled(enabled: Boolean) {
    if (enabled == active) return
    active = enabled
    try {
      val sm = sensorManager ?: (androidAppContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also {
        sensorManager = it
      } ?: return
      if (enabled) {
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
          ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor != null) {
          sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
      } else {
        sm.unregisterListener(this)
        tiltX = 0f
        tiltY = 0f
      }
    } catch (_: Throwable) {
      tiltX = 0f
      tiltY = 0f
    }
  }

  override fun onSensorChanged(event: SensorEvent) {
    if (!active || event.values.size < 2) return
    val targetX = (event.values[0] / 5.4f).coerceIn(-1.25f, 1.25f)
    val targetY = ((event.values[1] - 4.8f) / 5.4f).coerceIn(-1.25f, 1.25f)
    tiltX += (targetX - tiltX) * 0.22f
    tiltY += (targetY - tiltY) * 0.22f
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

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

  // Тяжёлый шейдер Liquid Capsule Ultra компилируется лениво — только если режим включён в FLEX Settings
  private var ultraFluidShader: RuntimeShader? = null
  private var ultraShaderAttempted: Boolean = false

  private fun getOrCreateUltraShader(): RuntimeShader? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    if (!ultraShaderAttempted) {
      ultraShaderAttempted = true
      ultraFluidShader = try {
        RuntimeShader(LIQUID_CAPSULE_ULTRA_AGSL)
      } catch (_: Throwable) {
        null
      }
    }
    return ultraFluidShader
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
    isDark: Float,
    ultraMode: Boolean
  ): RenderEffect? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    if (widthPx <= 1f || heightPx <= 1f) return null

    LiquidTiltTracker.setEnabled(ultraMode)

    // В Ultra-режиме базовый блюр чуть мягче, чтобы преломление линзы и 7-полосная призма по краям оставались чёткими и выразительными
    val effectiveRadius = (if (ultraMode) blurRadiusPx * 0.58f else blurRadiusPx).coerceAtLeast(1.5f)
    val blurEffect = if (cachedBlurEffect != null && cachedBlurRadiusPx == effectiveRadius) {
      cachedBlurEffect!!
    } else {
      AndroidRenderEffect.createBlurEffect(effectiveRadius, effectiveRadius, Shader.TileMode.MIRROR).also {
        cachedBlurEffect = it
        cachedBlurRadiusPx = effectiveRadius
      }
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      if (ultraMode) {
        val ultra = getOrCreateUltraShader()
        if (ultra != null) {
          return try {
            ultra.setFloatUniform("resolution", widthPx, heightPx)
            ultra.setFloatUniform("cornerRadius", cornerRadiusPx)
            ultra.setFloatUniform("flowPhase", flowPhase)
            ultra.setFloatUniform("inertia", inertia)
            ultra.setFloatUniform("velocity", velocity)
            ultra.setFloatUniform("energy", energy)
            ultra.setFloatUniform("isDark", isDark)
            ultra.setFloatUniform("tilt", LiquidTiltTracker.tiltX, LiquidTiltTracker.tiltY)
            val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content")
            AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
          } catch (_: Throwable) {
            blurEffect.asComposeRenderEffect()
          }
        }
      }

      if (fluidShader != null) {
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
        half3 refracted = half3(rCh, gCh, bCh);

        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.04 + 0.96 * pow(max(1.0 - ndotv, 0.0001), 3.2);

        float envGrad = clamp(-R.y * 0.5 + 0.5, 0.0, 1.0);
        half3 envColor = mix(half3(0.45, 0.58, 0.72), half3(1.0, 0.99, 0.98), half(envGrad));

        float3 lightDir1 = normalize(float3(-0.35, -0.68 + inertia * 0.20, 0.85));
        float3 halfVec1 = normalize(lightDir1 + V);
        float specSharp = pow(max(0.0001, dot(N, halfVec1)), 42.0);
        float specBroad = pow(max(0.0001, dot(N, halfVec1)), 9.0);

        float3 lightDir2 = normalize(float3(0.45, 0.72 - inertia * 0.16, 0.65));
        float3 halfVec2 = normalize(lightDir2 + V);
        float specRim = pow(max(0.0001, dot(N, halfVec2)), 20.0);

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

    // =====================================================================
    // LIQUID CAPSULE ULTRA — ВЫРАЗИТЕЛЬНАЯ 3D-ЛИНЗА СНЕЛЛИУСА + 7-ПОЛОСНАЯ
    //                        ПРИЗМА + КАУСТИКИ + ИРИЗАЦИЯ + ГИРОСКОП
    // =====================================================================
    private const val LIQUID_CAPSULE_ULTRA_AGSL = """
      uniform shader content;
      uniform float2 resolution;
      uniform float cornerRadius;
      uniform float flowPhase;
      uniform float inertia;
      uniform float velocity;
      uniform float energy;
      uniform float isDark;
      uniform float2 tilt;

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      // Глубокий выпуклый 3D-мениск + 3-октавная живая волна
      float ultraHeight(float2 pos, float2 halfSize, float r) {
        float2 p = pos - halfSize;
        float d = sdRoundedBox(p, halfSize, r);

        float bevel = min(46.0, min(halfSize.x, halfSize.y) * 0.92);
        float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
        float u = 1.0 - t;
        float dome = sqrt(max(1.0 - u * u, 0.0));
        float profile = mix(dome, smoothstep(0.0, 1.0, t), 0.14);

        float2 uv = pos * 0.018;
        uv.x += tilt.x * 1.15;
        uv.y = uv.y / (1.0 + energy * 0.28) - flowPhase * 0.52 + tilt.y * 0.95;

        // Октава 1 — основная текучая линза
        float wx1 = sin(uv.y * 1.55 + flowPhase * 0.45) + cos(uv.x * 1.25 - flowPhase * 0.32);
        float wy1 = cos(uv.x * 1.45 - flowPhase * 0.38) + sin(uv.y * 1.18 + flowPhase * 0.28);
        float2 w1 = uv + float2(wx1, wy1) * (0.55 + energy * 0.42);
        float oct1 = sin(w1.x * 1.38 + w1.y * 0.82 + flowPhase * 0.34) * 0.56
                   + cos(w1.x * 0.90 - w1.y * 1.54 - flowPhase * 0.28) * 0.44;

        // Октава 2 — капиллярная рябь
        float2 w2 = w1 * 2.25 + float2(flowPhase * 0.55, -flowPhase * 0.46);
        float oct2 = (sin(w2.x * 1.20 - w2.y * 0.95) + cos(w2.x * 0.80 + w2.y * 1.40)) * 0.30;

        // Октава 3 — мелкая рябь при скролле
        float2 w3 = pos * 0.055 + float2(flowPhase * 0.85, -flowPhase * 0.72);
        float oct3 = sin(w3.x + cos(w3.y * 1.15)) * (0.07 + energy * 0.16);

        float normX = p.x / max(halfSize.x, 1.0);
        float normY = p.y / max(halfSize.y, 1.0);
        float sloshTilt = (inertia * 1.15 + velocity * 0.20) * normY + tilt.x * 0.45 * normX + tilt.y * 0.45 * normY;
        float sloshWave = sin(normY * 2.9 - inertia * 2.2) * energy * 0.55;

        float liquidSwell = (oct1 * 0.65 + oct2 * 0.32 + oct3) * (0.52 + energy * 1.15);
        return profile * (1.85 + sloshTilt * 0.52) + liquidSwell * (0.38 + 0.62 * profile) + sloshWave * profile;
      }

      float3 snellRefract(float3 I, float3 N, float eta) {
        float cosI = -dot(N, I);
        float sinT2 = eta * eta * max(1.0 - cosI * cosI, 0.0);
        float cosT = sqrt(max(1.0 - sinT2, 0.0001));
        return normalize(eta * I + (eta * cosI - cosT) * N);
      }

      half3 thinFilmIridescence(float cosTheta, float phase) {
        float opd = 3.2 * cosTheta + phase * 0.42;
        float3 irid = 0.5 + 0.5 * cos(6.28318 * (opd + float3(0.0, 0.33, 0.67)));
        return half3(irid);
      }

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));
        float2 p = fragCoord - halfSize;
        float d = sdRoundedBox(p, halfSize, r);

        float stepPx = 1.75;
        float hC = ultraHeight(fragCoord, halfSize, r);
        float hL = ultraHeight(fragCoord - float2(stepPx, 0.0), halfSize, r);
        float hR = ultraHeight(fragCoord + float2(stepPx, 0.0), halfSize, r);
        float hU = ultraHeight(fragCoord - float2(0.0, stepPx), halfSize, r);
        float hD = ultraHeight(fragCoord + float2(0.0, stepPx), halfSize, r);

        float2 grad = float2(hR - hL, hD - hU) / (2.0 * stepPx);
        float3 N = normalize(float3(-grad.x * 32.0, -grad.y * 32.0, 1.0));
        float3 V = float3(0.0, 0.0, 1.0);
        float3 I = float3(0.0, 0.0, -1.0);

        // Мощная оптическая линза по Снеллиусу (IOR = 1.54)
        float3 T = snellRefract(I, N, 1.0 / 1.54);
        float edgeMask = 1.0 - smoothstep(-44.0, -2.0, d);
        float edgeRim = 1.0 - edgeMask; // 1.0 у кромки, 0.0 в центре
        float slabDepth = (34.0 + 28.0 * edgeRim + 16.0 * clamp(hC * 0.5, 0.0, 1.2) + energy * 24.0);
        float2 refractShift = (T.xy / max(-T.z, 0.24)) * slabDepth + tilt * (8.0 * edgeRim + 3.0);

        // Нормализованное направление дисперсии (без подавления через slope^2)
        float slope = length(N.xy);
        float2 dispDir = N.xy / max(slope, 0.001);
        float prismStrength = pow(clamp(slope, 0.0, 1.0), 0.72);
        float dispPx = prismStrength * (11.5 + energy * 10.5) * (0.45 + 1.45 * edgeRim);
        float2 dispAxis = dispDir * dispPx;

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

        // 7-полосная спектральная призма (баланс белого = 1.00 по каждому каналу)
        half3 s0 = content.eval(clamp(baseCoord + dispAxis * 1.00, float2(0.0), maxCoord)).rgb;
        half3 s1 = content.eval(clamp(baseCoord + dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
        half3 s2 = content.eval(clamp(baseCoord + dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
        half3 s3 = content.eval(clamp(baseCoord,                   float2(0.0), maxCoord)).rgb;
        half3 s4 = content.eval(clamp(baseCoord - dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
        half3 s5 = content.eval(clamp(baseCoord - dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
        half3 s6 = content.eval(clamp(baseCoord - dispAxis * 1.00, float2(0.0), maxCoord)).rgb;

        half3 spectral =
          s0 * half3(0.38, 0.00, 0.00) +
          s1 * half3(0.32, 0.14, 0.00) +
          s2 * half3(0.20, 0.26, 0.00) +
          s3 * half3(0.10, 0.34, 0.08) +
          s4 * half3(0.00, 0.20, 0.26) +
          s5 * half3(0.00, 0.06, 0.38) +
          s6 * half3(0.00, 0.00, 0.28);

        // В центре мягкое матовое стекло, а по кромке — хрустальная резкая призма
        float2 tang = float2(-dispDir.y, dispDir.x);
        float centerFrost = (5.5 + energy * 2.5) * edgeMask;
        half3 f1 = content.eval(clamp(baseCoord + tang * centerFrost, float2(0.0), maxCoord)).rgb;
        half3 f2 = content.eval(clamp(baseCoord - tang * centerFrost, float2(0.0), maxCoord)).rgb;
        half3 frostedCenter = (spectral * half(0.50) + (f1 + f2) * half(0.25));
        half3 refracted = mix(spectral, frostedCenter, half(edgeMask * 0.55));

        // Лёгкий подъём цветности, чтобы призматические радуги на гранях читались ярко
        half luma = dot(refracted, half3(0.299, 0.587, 0.114));
        refracted = clamp(mix(half3(luma), refracted, half(1.26)), half3(0.0), half3(1.0));

        // Оптический bloom от ярких элементов под стеклом
        half3 bloomAvg = (s0 + s2 + s4 + s6 + f1 + f2) * half(0.1666);
        half bloomLuma = dot(bloomAvg, half3(0.299, 0.587, 0.114));
        half bloomMask = smoothstep(half(0.54), half(0.95), bloomLuma);

        // Отражение Френеля + студийный горизонт с сильной реакцией на наклон телефона
        float3 R = reflect(I, N);
        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.06 + 0.94 * pow(max(1.0 - ndotv, 0.0001), 2.8);

        float envPitch = clamp(-R.y * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0);
        float envHorizon = exp(-abs(R.y + tilt.y * 0.55) * 5.0);
        half3 skyCol = mix(half3(0.32, 0.52, 0.76), half3(1.0, 0.99, 0.97), half(envPitch));
        half3 envColor = skyCol + half3(0.96, 0.99, 1.0) * half(envHorizon * 0.42);

        // Два выразительных источника света, бегущих по стеклу при наклоне и скролле
        float3 lightDir1 = normalize(float3(-0.36 + tilt.x * 0.85, -0.68 + inertia * 0.28 + tilt.y * 0.72, 0.78));
        float3 halfVec1 = normalize(lightDir1 + V);
        float specPinpoint = pow(max(0.0001, dot(N, halfVec1)), 54.0);
        float specMid = pow(max(0.0001, dot(N, halfVec1)), 11.0);

        float3 lightDir2 = normalize(float3(0.48 - tilt.x * 0.72, 0.70 - inertia * 0.24 - tilt.y * 0.62, 0.64));
        float3 halfVec2 = normalize(lightDir2 + V);
        float specBack = pow(max(0.0001, dot(N, halfVec2)), 20.0);

        // Двойная каустическая сетка внутри жидкости
        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 6.5 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 6.5 + tilt.y * 2.6);
        float causticNet = pow(max(0.0001, 0.5 + 0.5 * cw1 * cw2), 3.2);
        float caustic = clamp(-laplacian * 4.2 + causticNet * 0.48, 0.0, 1.0) * (0.55 + energy * 0.85);

        // Яркий двойной мениск по краю + радужная тонкоплёночная иризация
        float innerRimGlow = smoothstep(-14.0, -1.8, d) * (1.0 - smoothstep(-1.8, 0.6, d));
        float outerSpecularEdge = smoothstep(-4.5, -0.4, d) * (1.0 - smoothstep(-0.4, 0.6, d));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.8 + tilt.x * 2.4 + (p.x - p.y) * 0.004);

        float reflScale = mix(0.56, 0.42, isDark);
        float specScale = mix(0.95, 0.82, isDark);
        float causticScale = mix(0.28, 0.22, isDark);
        float iridScale = mix(0.30, 0.26, isDark);

        half3 color = refracted;
        color += bloomAvg * half(bloomMask * mix(0.32, 0.24, isDark));
        color = mix(color, envColor, half(fresnel * reflScale));
        color += irid * half((fresnel * 0.7 + innerRimGlow * 0.9) * iridScale);
        color += half3(1.0, 0.99, 0.97) * half(specPinpoint * specScale + specMid * 0.16);
        color += half3(0.76, 0.92, 1.0) * half(specBack * specScale * 0.62 + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.35)) * half(outerSpecularEdge * mix(0.58, 0.44, isDark));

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

  private var ultraRimShader: RuntimeShader? = null
  private var ultraRimAttempted: Boolean = false

  private fun getOrCreateUltraRimShader(): RuntimeShader? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    if (!ultraRimAttempted) {
      ultraRimAttempted = true
      ultraRimShader = try {
        RuntimeShader(LIQUID_CAPSULE_ULTRA_RIM_AGSL)
      } catch (_: Throwable) {
        null
      }
    }
    return ultraRimShader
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
    isDark: Float,
    ultraMode: Boolean
  ): RenderEffect? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    if (totalWidthPx <= 1f || totalHeightPx <= 1f || cardWidthPx <= 1f || cardHeightPx <= 1f) return null

    LiquidTiltTracker.setEnabled(ultraMode)

    if (ultraMode) {
      val ultra = getOrCreateUltraRimShader()
      if (ultra != null) {
        return try {
          ultra.setFloatUniform("resolution", totalWidthPx, totalHeightPx)
          ultra.setFloatUniform("cardSize", cardWidthPx, cardHeightPx)
          ultra.setFloatUniform("bleed", bleedXPx, bleedYPx)
          ultra.setFloatUniform("cornerRadius", cornerRadiusPx)
          ultra.setFloatUniform("rimWidth", rimWidthPx)
          ultra.setFloatUniform("flowPhase", flowPhase)
          ultra.setFloatUniform("inertia", inertia)
          ultra.setFloatUniform("energy", energy)
          ultra.setFloatUniform("primaryRgb", primaryR, primaryG, primaryB)
          ultra.setFloatUniform("isDark", isDark)
          ultra.setFloatUniform("tilt", LiquidTiltTracker.tiltX, LiquidTiltTracker.tiltY)
          AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content").asComposeRenderEffect()
        } catch (_: Throwable) {
          null
        }
      }
    }

    val shader = rimShader ?: return null
    return try {
      shader.setFloatUniform("resolution", totalWidthPx, totalHeightPx)
      shader.setFloatUniform("cardSize", cardWidthPx, cardHeightPx)
      shader.setFloatUniform("bleed", bleedXPx, bleedYPx)
      shader.setFloatUniform("cornerRadius", cornerRadiusPx)
      shader.setFloatUniform("rimWidth", rimWidthPx)
      shader.setFloatUniform("flowPhase", flowPhase)
      shader.setFloatUniform("inertia", inertia)
      shader.setFloatUniform("energy", energy)
      shader.setFloatUniform("primaryRgb", primaryR, primaryG, primaryB)
      shader.setFloatUniform("isDark", isDark)
      AndroidRenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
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

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-rimWidth, -rimWidth * 0.08, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        float eps = 1.5;
        float dx = sdRoundedBox(p + float2(eps, 0.0), halfCard, r) - sdRoundedBox(p - float2(eps, 0.0), halfCard, r);
        float dy = sdRoundedBox(p + float2(0.0, eps), halfCard, r) - sdRoundedBox(p - float2(0.0, eps), halfCard, r);
        float2 edgeN = normalize(float2(dx, dy) + float2(0.0001));

        float rimT = clamp(1.0 + d / max(rimWidth, 1.0), 0.0, 1.0);

        float wave1 = sin(fragCoord.x * 0.042 + flowPhase * 0.9) * cos(fragCoord.y * 0.035 - flowPhase * 0.65);
        float wave2 = cos(fragCoord.x * 0.026 - fragCoord.y * 0.032 + flowPhase * 0.55);
        float2 viscousWarp = float2(
          wave1 * (2.2 + energy * 4.5),
          wave2 * (1.8 + energy * 3.8) - inertia * 10.0
        );

        float verticalEmphasis = 0.42 + 0.58 * abs(edgeN.y);
        float reach = (14.0 + rimT * 26.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half3 dynPrimary = half3(primaryRgb);
        half3 fallbackCol = mix(half3(0.95, 0.93, 0.92), half3(0.10, 0.11, 0.14), half(isDark));
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.18));

        float spread = 3.2 + (1.0 - rimT) * 4.2 + energy * 2.2;
        float2 tang = float2(-edgeN.y, edgeN.x);
        half3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        half3 c1 = sampleSafe(sampleCenter + tang * spread, maxCoord, fallbackCol);
        half3 c2 = sampleSafe(sampleCenter - tang * spread, maxCoord, fallbackCol);
        half3 c3 = sampleSafe(sampleCenter + edgeN * (spread * 0.7), maxCoord, fallbackCol);
        half3 c4 = sampleSafe(sampleCenter - edgeN * (spread * 0.55), maxCoord, fallbackCol);
        half3 reflected = (c0 * half(0.32) + (c1 + c2) * half(0.20) + (c3 + c4) * half(0.14));

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.32)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wave1 * 0.12,
          edgeN.y * (0.48 + rimT * 0.52) + wave2 * 0.12,
          1.0 - rimT * 0.52
        ));
        float3 V = float3(0.0, 0.0, 1.0);
        float3 L1 = normalize(float3(-0.32, -0.74 + inertia * 0.22, 0.85));
        float3 L2 = normalize(float3(0.36, 0.76 - inertia * 0.20, 0.72));
        float specTop = pow(max(0.0001, dot(surfN, normalize(L1 + V))), 24.0);
        float specBottom = pow(max(0.0001, dot(surfN, normalize(L2 + V))), 18.0);

        float fresnel = pow(max(rimT, 0.0001), 1.45);
        float hairline = smoothstep(-2.4, -0.35, d) * outerMask;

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
        return half4(finalRgb * half(finalAlpha), half(finalAlpha));
      }
    """

    // =====================================================================
    // LIQUID CAPSULE ULTRA RIM — ШИРОКАЯ ХРУСТАЛЬНАЯ ФАСКА + ПРИЗМА + TILT
    // =====================================================================
    private const val LIQUID_CAPSULE_ULTRA_RIM_AGSL = """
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
      uniform float2 tilt;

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
        float ultraRimWidth = rimWidth * 1.65;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-ultraRimWidth, -ultraRimWidth * 0.05, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        float eps = 1.25;
        float dx = sdRoundedBox(p + float2(eps, 0.0), halfCard, r) - sdRoundedBox(p - float2(eps, 0.0), halfCard, r);
        float dy = sdRoundedBox(p + float2(0.0, eps), halfCard, r) - sdRoundedBox(p - float2(0.0, eps), halfCard, r);
        float2 edgeN = normalize(float2(dx, dy) + float2(0.0001));
        float2 tang = float2(-edgeN.y, edgeN.x);

        float rimT = clamp(1.0 + d / max(ultraRimWidth, 1.0), 0.0, 1.0);

        float w1 = sin(fragCoord.x * 0.046 + flowPhase * 1.05 + tilt.x * 2.4) * cos(fragCoord.y * 0.038 - flowPhase * 0.78 + tilt.y * 2.1);
        float w2 = cos(fragCoord.x * 0.030 - fragCoord.y * 0.036 + flowPhase * 0.70);
        float w3 = sin(fragCoord.x * 0.085 + fragCoord.y * 0.068 - flowPhase * 1.35) * 0.45;
        float2 viscousWarp = float2(
          (w1 + w3 * 0.5) * (4.0 + energy * 7.0) + tilt.x * 13.0,
          (w2 + w3 * 0.5) * (3.2 + energy * 6.0) - inertia * 16.0 + tilt.y * 11.0
        );

        float verticalEmphasis = 0.48 + 0.52 * abs(edgeN.y);
        float reach = (18.0 + rimT * 36.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half3 dynPrimary = half3(primaryRgb);
        half3 fallbackCol = mix(half3(0.95, 0.94, 0.93), half3(0.09, 0.11, 0.14), half(isDark));
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.22));

        // 9-точечное отражение + заметное хроматическое расщепление на грани
        float spread = 4.0 + (1.0 - rimT) * 5.2 + energy * 3.0;
        float prismShift = 4.5 + rimT * 5.5 + energy * 3.5;

        half3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        half3 cT1 = sampleSafe(sampleCenter + tang * spread, maxCoord, fallbackCol);
        half3 cT2 = sampleSafe(sampleCenter - tang * spread, maxCoord, fallbackCol);
        half3 cT3 = sampleSafe(sampleCenter + tang * (spread * 2.0), maxCoord, fallbackCol);
        half3 cT4 = sampleSafe(sampleCenter - tang * (spread * 2.0), maxCoord, fallbackCol);
        half3 cN1 = sampleSafe(sampleCenter + edgeN * (spread * 0.75), maxCoord, fallbackCol);
        half3 cN2 = sampleSafe(sampleCenter - edgeN * (spread * 0.60), maxCoord, fallbackCol);

        half rEdge = sampleSafe(sampleCenter + edgeN * prismShift, maxCoord, fallbackCol).r;
        half bEdge = sampleSafe(sampleCenter - edgeN * prismShift, maxCoord, fallbackCol).b;

        half3 reflected =
          c0 * half(0.24) +
          (cT1 + cT2) * half(0.16) +
          (cT3 + cT4) * half(0.08) +
          (cN1 + cN2) * half(0.14);

        half prismMix = half(0.32 + rimT * 0.58);
        reflected = half3(
          mix(reflected.r, rEdge, prismMix),
          reflected.g,
          mix(reflected.b, bEdge, prismMix)
        );

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.55)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.60 + rimT * 0.62) + w1 * 0.16,
          edgeN.y * (0.60 + rimT * 0.62) + w2 * 0.16,
          1.0 - rimT * 0.62
        ));
        float3 V = float3(0.0, 0.0, 1.0);
        float3 L1 = normalize(float3(-0.34 + tilt.x * 0.85, -0.74 + inertia * 0.30 + tilt.y * 0.72, 0.80));
        float3 L2 = normalize(float3(0.38 - tilt.x * 0.72, 0.76 - inertia * 0.25 - tilt.y * 0.62, 0.68));
        float specSharp = pow(max(0.0001, dot(surfN, normalize(L1 + V))), 34.0);
        float specBroad = pow(max(0.0001, dot(surfN, normalize(L1 + V))), 9.0);
        float specBottom = pow(max(0.0001, dot(surfN, normalize(L2 + V))), 18.0);

        float iridPhase = (p.x * 0.012 + p.y * 0.012) + flowPhase * 0.65 + tilt.x * 2.8;
        half3 rimIrid = half3(0.5 + 0.5 * cos(6.28318 * (iridPhase + float3(0.0, 0.33, 0.67))));

        float fresnel = pow(max(rimT, 0.0001), 1.25);
        float hairline = smoothstep(-3.0, -0.3, d) * outerMask;

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.12 + 0.06 * (1.0 - rimT)));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.15));
        half specPower = half(mix(0.95, 0.78, isDark));

        half3 finalRgb = tintedRefl
          + rimIrid * half((hairline * 0.42 + rimMask * 0.14) * mix(0.85, 0.75, isDark))
          + specColor * half(specSharp * specPower + specBroad * 0.18 + specBottom * specPower * 0.58)
          + mix(half3(1.0), dynPrimary, half(0.24)) * half(hairline * mix(0.45, 0.34, isDark));

        float baseAlpha = mix(0.82, 0.88, isDark);
        float finalAlpha = clamp(
          rimMask * (0.24 + fresnel * baseAlpha) + hairline * 0.40 + (specSharp + specBottom * 0.5) * rimMask * 0.36,
          0.0,
          0.96
        );

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * half(finalAlpha), half(finalAlpha));
      }
    """
  }
}
