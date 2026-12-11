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
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sqrt

private object LiquidTiltTracker : SensorEventListener, DefaultLifecycleObserver {
  @Volatile private var desiredEnabled = false
  @Volatile private var sensorRegistered = false
  @Volatile private var lifecycleBound = false
  @Volatile private var appInForeground = true
  private var sensorManager: SensorManager? = null

  @Volatile var tiltX: Float = 0f
    private set
  @Volatile var tiltY: Float = 0f
    private set

  private fun ensureLifecycleBound() {
    if (lifecycleBound) return
    lifecycleBound = true
    val bind = {
      try {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
      } catch (_: Throwable) {}
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      bind()
    } else {
      Handler(Looper.getMainLooper()).post(bind)
    }
  }

  private fun syncRegistration() {
    val shouldRegister = desiredEnabled && appInForeground
    if (shouldRegister == sensorRegistered) return
    try {
      val sm = sensorManager ?: (androidAppContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also {
        sensorManager = it
      } ?: return
      if (shouldRegister) {
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
          ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor != null) {
          sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
          sensorRegistered = true
        }
      } else {
        sm.unregisterListener(this)
        sensorRegistered = false
        if (!desiredEnabled) {
          tiltX = 0f
          tiltY = 0f
        }
      }
    } catch (_: Throwable) {
      sensorRegistered = false
      tiltX = 0f
      tiltY = 0f
    }
  }

  fun setEnabled(enabled: Boolean) {
    if (enabled) ensureLifecycleBound()
    if (desiredEnabled == enabled && (sensorRegistered == (enabled && appInForeground))) return
    desiredEnabled = enabled
    syncRegistration()
  }

  override fun onStart(owner: LifecycleOwner) {
    appInForeground = true
    syncRegistration()
  }

  override fun onStop(owner: LifecycleOwner) {
    appInForeground = false
    syncRegistration()
  }

  override fun onSensorChanged(event: SensorEvent) {
    if (!sensorRegistered || event.values.size < 2) return
    val targetX = (event.values[0] / 5.4f).coerceIn(-1.25f, 1.25f)
    val targetY = ((event.values[1] - 4.8f) / 5.4f).coerceIn(-1.25f, 1.25f)
    tiltX += (targetX - tiltX) * 0.22f
    tiltY += (targetY - tiltY) * 0.22f
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * Единый пул скомпилированных AGSL-шейдеров + общий кэш blur RenderEffect
 * и безопасный фоновый прогрев парсинга шейдеров без создания второго HardwareRenderer.
 */
object LiquidShaderPool {
  @Volatile private var stdFluidShader: RuntimeShader? = null
  @Volatile private var stdFluidAttempted = false
  @Volatile private var stdRimShader: RuntimeShader? = null
  @Volatile private var stdRimAttempted = false

  @Volatile private var ultraFluidShader: RuntimeShader? = null
  @Volatile private var ultraRimShader: RuntimeShader? = null

  private val blurCache = ConcurrentHashMap<Int, AndroidRenderEffect>()
  private val warmedNormal = AtomicBoolean(false)
  private val warmedUltra = AtomicBoolean(false)
  private val warmupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  init {
    LiquidCapsuleConfig.onUltraModeChanged = { enabled ->
      if (enabled) {
        prewarmAsync(includeUltra = true)
      } else {
        releaseUltra()
      }
    }
  }

  val isUltraLoaded: Boolean
    get() = ultraFluidShader != null || ultraRimShader != null

  fun releaseUltra() {
    ultraFluidShader = null
    ultraRimShader = null
    LiquidTiltTracker.setEnabled(false)
  }

  @RequiresApi(Build.VERSION_CODES.S)
  fun getCachedBlur(radiusPx: Float): AndroidRenderEffect {
    val clamped = radiusPx.coerceAtLeast(1.5f)
    val key = clamped.roundToInt()
    blurCache[key]?.let { return it }
    if (blurCache.size > 32) {
      blurCache.clear()
    }
    return blurCache.computeIfAbsent(key) {
      val r = key.toFloat().coerceAtLeast(1.5f)
      AndroidRenderEffect.createBlurEffect(r, r, Shader.TileMode.MIRROR)
    }
  }

  fun getStandardFluidShader(agslSource: String): RuntimeShader? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    if (stdFluidAttempted) return stdFluidShader
    return synchronized(this) {
      if (!stdFluidAttempted) {
        stdFluidAttempted = true
        stdFluidShader = try {
          RuntimeShader(agslSource)
        } catch (_: Throwable) {
          null
        }
      }
      stdFluidShader
    }
  }

  fun getStandardRimShader(agslSource: String): RuntimeShader? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    if (stdRimAttempted) return stdRimShader
    return synchronized(this) {
      if (!stdRimAttempted) {
        stdRimAttempted = true
        stdRimShader = try {
          RuntimeShader(agslSource)
        } catch (_: Throwable) {
          null
        }
      }
      stdRimShader
    }
  }

  fun getUltraFluidShader(ultraMode: Boolean, agslSource: String): RuntimeShader? {
    if (!ultraMode || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      if (isUltraLoaded) releaseUltra()
      return null
    }
    LiquidTiltTracker.setEnabled(true)
    ultraFluidShader?.let { return it }
    return synchronized(this) {
      ultraFluidShader ?: try {
        RuntimeShader(agslSource).also { ultraFluidShader = it }
      } catch (_: Throwable) {
        null
      }
    }
  }

  fun getUltraRimShader(ultraMode: Boolean, agslSource: String): RuntimeShader? {
    if (!ultraMode || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      if (isUltraLoaded) releaseUltra()
      return null
    }
    LiquidTiltTracker.setEnabled(true)
    ultraRimShader?.let { return it }
    return synchronized(this) {
      ultraRimShader ?: try {
        RuntimeShader(agslSource).also { ultraRimShader = it }
      } catch (_: Throwable) {
        null
      }
    }
  }

  /**
   * Безопасный фоновый прогрев парсинга AGSL и кэша blur без второго HardwareRenderer.
   */
  fun prewarmAsync(includeUltra: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val needNormal = warmedNormal.compareAndSet(false, true)
    val needUltra = includeUltra && warmedUltra.compareAndSet(false, true)
    if (!needNormal && !needUltra) return

    warmupScope.launch {
      prewarmGpuPipelines(needNormal, needUltra)
    }
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun prewarmGpuPipelines(needNormal: Boolean, needUltra: Boolean) {
    runCatching {
      getCachedBlur(4f)
      getCachedBlur(6f)
      if (needNormal) {
        getStandardFluidShader(WaterGlassShaderHolder.VISCOUS_FLUID_AGSL)
        getStandardRimShader(SettingsRimShaderHolder.SETTINGS_RIM_REFLECTION_AGSL)
      }
      if (needUltra && LiquidCapsuleConfig.ultraMode) {
        getUltraFluidShader(true, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_AGSL)
        getUltraRimShader(true, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_AGSL)
      }
    }
  }
}

private inline fun computeLightHalfVec(
  lx: Float,
  ly: Float,
  lz: Float,
  out: FloatArray
) {
  val invL = 1f / sqrt(lx * lx + ly * ly + lz * lz)
  val hx = lx * invL
  val hy = ly * invL
  val hz = lz * invL + 1f
  val invH = 1f / sqrt(hx * hx + hy * hy + hz * hz)
  out[0] = hx * invH
  out[1] = hy * invH
  out[2] = hz * invH
}

actual class WaterGlassShaderHolder {
  // Квантованный кэш RenderEffect: пропускает повторную сборку при неизменных или микроскопически сдвинутых параметрах
  private var lastEffect: RenderEffect? = null
  private var lastW = -1f
  private var lastH = -1f
  private var lastBlur = -1f
  private var lastCorner = -1f
  private var lastPhaseQ = Int.MIN_VALUE
  private var lastInertiaQ = Int.MIN_VALUE
  private var lastVelocityQ = Int.MIN_VALUE
  private var lastEnergyQ = Int.MIN_VALUE
  private var lastDark = -1f
  private var lastUltra = false
  private var lastTiltXQ = Int.MIN_VALUE
  private var lastTiltYQ = Int.MIN_VALUE

  private val halfVecBuf = FloatArray(3)

  actual val supportsRealBlur: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

  actual val supportsFluidShader: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      LiquidShaderPool.getStandardFluidShader(VISCOUS_FLUID_AGSL) != null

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

    if (!ultraMode && LiquidShaderPool.isUltraLoaded) {
      LiquidShaderPool.releaseUltra()
    }

    val tx = if (ultraMode) LiquidTiltTracker.tiltX else 0f
    val ty = if (ultraMode) LiquidTiltTracker.tiltY else 0f

    val phaseScale = if (ultraMode) 128f else 64f
    val phaseQ = (flowPhase * phaseScale).roundToInt()
    val inertiaQ = (inertia * 128f).roundToInt()
    val velocityQ = (velocity * 128f).roundToInt()
    val energyQ = (energy * 128f).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()

    if (
      lastEffect != null &&
      lastW == widthPx &&
      lastH == heightPx &&
      lastBlur == blurRadiusPx &&
      lastCorner == cornerRadiusPx &&
      lastPhaseQ == phaseQ &&
      lastInertiaQ == inertiaQ &&
      lastVelocityQ == velocityQ &&
      lastEnergyQ == energyQ &&
      lastDark == isDark &&
      lastUltra == ultraMode &&
      lastTiltXQ == tiltXQ &&
      lastTiltYQ == tiltYQ
    ) {
      return lastEffect
    }

  val effectiveRadius = (if (ultraMode) blurRadiusPx * 0.42f else blurRadiusPx).coerceAtLeast(1.5f)
    val blurEffect = LiquidShaderPool.getCachedBlur(effectiveRadius)

    val built: RenderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val ultra = if (ultraMode) {
        LiquidShaderPool.getUltraFluidShader(true, LIQUID_CAPSULE_ULTRA_AGSL)
      } else {
        null
      }

      if (ultra != null) {
        try {
          ultra.setFloatUniform("resolution", widthPx, heightPx)
          ultra.setFloatUniform("cornerRadius", cornerRadiusPx)
          ultra.setFloatUniform("flowPhase", flowPhase)
          ultra.setFloatUniform("inertia", inertia)
          ultra.setFloatUniform("velocity", velocity)
          ultra.setFloatUniform("energy", energy)
          ultra.setFloatUniform("isDark", isDark)
          ultra.setFloatUniform("tilt", tx, ty)
          computeLightHalfVec(-0.36f + tx * 0.85f, -0.68f + inertia * 0.28f + ty * 0.72f, 0.78f, halfVecBuf)
          ultra.setFloatUniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          computeLightHalfVec(0.48f - tx * 0.72f, 0.70f - inertia * 0.24f - ty * 0.62f, 0.64f, halfVecBuf)
          ultra.setFloatUniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])

          val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content")
          AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
        } catch (_: Throwable) {
          blurEffect.asComposeRenderEffect()
        }
      } else {
        val fluid = LiquidShaderPool.getStandardFluidShader(VISCOUS_FLUID_AGSL)
        if (fluid != null) {
          try {
            fluid.setFloatUniform("resolution", widthPx, heightPx)
            fluid.setFloatUniform("cornerRadius", cornerRadiusPx)
            fluid.setFloatUniform("flowPhase", flowPhase)
            fluid.setFloatUniform("inertia", inertia)
            fluid.setFloatUniform("velocity", velocity)
            fluid.setFloatUniform("energy", energy)
            fluid.setFloatUniform("isDark", isDark)
            computeLightHalfVec(-0.35f, -0.68f + inertia * 0.20f, 0.85f, halfVecBuf)
            fluid.setFloatUniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
            computeLightHalfVec(0.45f, 0.72f - inertia * 0.16f, 0.65f, halfVecBuf)
            fluid.setFloatUniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])

            val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(fluid, "content")
            AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
          } catch (_: Throwable) {
            blurEffect.asComposeRenderEffect()
          }
        } else {
          blurEffect.asComposeRenderEffect()
        }
      }
    } else {
      blurEffect.asComposeRenderEffect()
    }

    lastW = widthPx
    lastH = heightPx
    lastBlur = blurRadiusPx
    lastCorner = cornerRadiusPx
    lastPhaseQ = phaseQ
    lastInertiaQ = inertiaQ
    lastVelocityQ = velocityQ
    lastEnergyQ = energyQ
    lastDark = isDark
    lastUltra = ultraMode
    lastTiltXQ = tiltXQ
    lastTiltYQ = tiltYQ
    lastEffect = built
    return built
  }

  companion object {
    internal const val VISCOUS_FLUID_AGSL = """
      uniform shader content;
      uniform float2 resolution;
      uniform float cornerRadius;
      uniform float flowPhase;
      uniform float inertia;
      uniform float velocity;
      uniform float energy;
      uniform float isDark;
      uniform float3 halfVec1;
      uniform float3 halfVec2;

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));
        float2 pC = fragCoord - halfSize;

        // 1. Один расчёт SDF + аналитический градиент купола (вместо 5 вызовов sdRoundedBox)
        float2 ap = abs(pC);
        float2 q = ap - halfSize + r;
        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float dC = min(max(q.x, q.y), 0.0) + lenQ - r;

        float edgeWidth = min(22.0, min(halfSize.x, halfSize.y) * 0.72);
        float invEdge = 1.0 / max(edgeWidth, 1.0);

        float dome = 1.0;
        float domeU = 0.0;
        float2 gradDome = float2(0.0);
        if (-dC < edgeWidth) {
          float t = clamp(-dC * invEdge, 0.0, 1.0);
          domeU = 1.0 - t;
          float u2 = domeU * domeU;
          dome = 1.0 - u2 * domeU;

          float2 sgn = float2(pC.x < 0.0 ? -1.0 : 1.0, pC.y < 0.0 ? -1.0 : 1.0);
          float2 edgeN;
          if (q.x > 0.0 && q.y > 0.0) {
            edgeN = (sgn * q) / max(lenQ, 0.0001);
          } else if (q.x > q.y) {
            edgeN = float2(sgn.x, 0.0);
          } else {
            edgeN = float2(0.0, sgn.y);
          }
          gradDome = edgeN * (-3.0 * u2 * invEdge);
        }

        // 2. Аналитические волны вязкой жидкости и их точный градиент
        float invYScale = 0.017 / (1.0 + energy * 0.35);
        float warpAmp = 0.42 + energy * 0.32;
        float swellScale = 0.34 + energy * 0.92;
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshSlope = (inertia * 0.85 + velocity * 0.14) * 0.38;

        float uvX = fragCoord.x * 0.017;
        float uvY = fragCoord.y * invYScale - flowPhase * 0.42;

        float2 xAng = float2(uvX * 1.10 - flowPhase * 0.25, uvX * 1.35 - flowPhase * 0.30);
        float2 yAng = float2(uvY * 1.45 + flowPhase * 0.35, uvY * 1.10 + flowPhase * 0.20);
        float2 cosX = cos(xAng);
        float2 sinX = sin(xAng);
        float2 sinY = sin(yAng);
        float2 cosY = cos(yAng);

        float warpedX = uvX + (sinY.x + cosX.x) * warpAmp;
        float warpedY = uvY + (cosX.y + sinY.y) * warpAmp;

        float2 waveAng = float2(
          warpedX * 1.35 + warpedY * 0.75 + flowPhase * 0.28,
          warpedX * 0.85 - warpedY * 1.45 - flowPhase * 0.24
        );
        float2 sinW = sin(waveAng);
        float2 cosW = cos(waveAng);
        float swell = (sinW.x * 0.55 + cosW.y * 0.45) * swellScale;

        float dwX_dx = (1.0 - 1.10 * sinX.x * warpAmp) * 0.017;
        float dwY_dx = (-1.35 * sinX.y * warpAmp) * 0.017;
        float dwX_dy = (1.45 * cosY.x * warpAmp) * invYScale;
        float dwY_dy = (1.0 + 1.10 * cosY.y * warpAmp) * invYScale;

        float da1_dx = 1.35 * dwX_dx + 0.75 * dwY_dx;
        float da1_dy = 1.35 * dwX_dy + 0.75 * dwY_dy;
        float da2_dx = 0.85 * dwX_dx - 1.45 * dwY_dx;
        float da2_dy = 0.85 * dwX_dy - 1.45 * dwY_dy;

        float dSwell_dx = (cosW.x * 0.55 * da1_dx - sinW.y * 0.45 * da2_dx) * swellScale;
        float dSwell_dy = (cosW.x * 0.55 * da1_dy - sinW.y * 0.45 * da2_dy) * swellScale;

        float normY = pC.y * invHalfY;
        float sw = 0.0;
        float dsw_dy = 0.0;
        if (energy > 0.005) {
          float swArg = normY * 2.2 - inertia * 1.7;
          float waveAmp = energy * 0.34;
          sw = sin(swArg) * waveAmp;
          dsw_dy = cos(swArg) * (2.2 * waveAmp * invHalfY);
        }

        float domeWeight = 1.22 + sloshSlope * normY + sw + 0.68 * swell;
        float swellWeight = 0.32 + 0.68 * dome;
        float hC = dome * domeWeight + 0.32 * swell;

        float2 grad = float2(
          gradDome.x * domeWeight + dSwell_dx * swellWeight,
          gradDome.y * domeWeight + dSwell_dy * swellWeight + dome * (sloshSlope * invHalfY + dsw_dy)
        );

        float3 N = normalize(float3(-grad.x * 18.0, -grad.y * 18.0, 1.0));
        float Ry = 2.0 * N.z * N.y;

        // 3. Преломление + адаптивная RGB-дисперсия (пропуск невидимого субпиксельного сдвига в центре)
        float slope = length(N.xy);
        float2 refractVec = -N.xy * (14.5 + energy * 10.5);
        float disp = slope * (1.25 + energy * 1.15);
        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractVec;

        half3 refracted;
        if (disp < 0.32) {
          refracted = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
        } else {
          float2 dispVec = N.xy * disp;
          half rCh = content.eval(clamp(baseCoord + dispVec, float2(0.0), maxCoord)).r;
          half gCh = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).g;
          half bCh = content.eval(clamp(baseCoord - dispVec, float2(0.0), maxCoord)).b;
          refracted = half3(rCh, gCh, bCh);
        }

        // 4. Освещение, Френель и блики в FP16 без единого вызова pow()
        half ndotv = half(clamp(N.z, 0.0, 1.0));
        half oneMinusV = half(1.0) - ndotv;
        half fresnel = half(0.04) + half(0.96) * (oneMinusV * oneMinusV * oneMinusV);

        half envGrad = half(clamp(-Ry * 0.5 + 0.5, 0.0, 1.0));
        half3 envColor = mix(half3(0.45, 0.58, 0.72), half3(1.0, 0.99, 0.98), envGrad);

        half h1 = half(max(0.0, dot(N, halfVec1)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specSharp = (h1_16 * h1_16) * h1_8 * h1_2;
        half specBroad = h1_8 * h1;

        half h2 = half(max(0.0, dot(N, halfVec2)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specRim = (h2_8 * h2_8) * h2_4;

        float negLap = (24.0 * domeU * invEdge * invEdge) * domeWeight + swell * swellWeight * 0.018;
        half caustic = half(clamp(negLap * 2.4, 0.0, 1.0) * (0.35 + energy * 0.65));
        half depthShade = half(0.94 + 0.08 * clamp(hC * 0.5, 0.0, 1.0));

        half darkH = half(isDark);
        half reflScale = mix(half(0.315), half(0.21), darkH);
        half specScale = mix(half(0.435), half(0.33), darkH);
        half causticScale = mix(half(0.112), half(0.075), darkH);

        half3 color = refracted * depthShade;
        color = mix(color, envColor, fresnel * reflScale);
        color += half3(1.0, 0.99, 0.97) * (specSharp * specScale + specBroad * half(0.06));
        color += half3(0.82, 0.92, 1.0) * (specRim * specScale * half(0.45) + caustic * causticScale);

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """

   // =====================================================================
    // LIQUID CAPSULE ULTRA — ЛЁГКАЯ 3D-ЛИНЗА СНЕЛЛИУСА (n = 1.48)
    //                        + 3D-ПАРАЛЛАКС СООБЩЕНИЙ + АДАПТИВНАЯ ПРИЗМА
    // =====================================================================
    internal const val LIQUID_CAPSULE_ULTRA_AGSL = """
      uniform shader content;
      uniform float2 resolution;
      uniform float cornerRadius;
      uniform float flowPhase;
      uniform float inertia;
      uniform float velocity;
      uniform float energy;
      uniform float isDark;
      uniform float2 tilt;
      uniform float3 halfVec1;
      uniform float3 halfVec2;

      half3 thinFilmIridescence(half cosTheta, float phase) {
        float opd = 2.8 * float(cosTheta) + phase * 0.38;
        float3 irid = 0.5 + 0.5 * cos(6.28318 * (opd + float3(0.0, 0.33, 0.67)));
        return half3(irid);
      }

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));
        float2 p = fragCoord - halfSize;

        // 1. Один аналитический SDF + 3D-профиль выпуклой линзы и фаски
        float2 ap = abs(p);
        float2 q = ap - halfSize + r;
        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float d = min(max(q.x, q.y), 0.0) + lenQ - r;

        float bevel = min(38.0, min(halfSize.x, halfSize.y) * 0.88);
        float invBevel = 1.0 / max(bevel, 1.0);
        float t = clamp(-d * invBevel, 0.0, 1.0);
        float u = 1.0 - t;
        float zDome = sqrt(max(1.0 - u * u, 0.06));
        float bevelSlope = (u / max(zDome, 0.26)) * (0.72 + 0.28 * u);

        float2 sgn = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
        float2 edgeN;
        if (q.x > 0.0 && q.y > 0.0) {
          edgeN = (sgn * q) / max(lenQ, 0.0001);
        } else if (q.x > q.y) {
          edgeN = float2(sgn.x, 0.0);
        } else {
          edgeN = float2(0.0, sgn.y);
        }

        // Объёмная 3D-кривизна по всей капсуле (сообщения мягко «выгибаются» к зрителю)
        float2 normPos = p / max(halfSize, float2(1.0));
        float2 convexLensN = normPos * (0.22 + 0.08 * u);

        // 2. Лёгкая аналитическая жидкая рябь (без 5-точечной сетки)
        float2 uv = fragCoord * 0.015 + tilt * 0.85 + float2(0.0, -flowPhase * 0.36);
        float a1 = uv.x * 1.25 + uv.y * 0.90 + flowPhase * 0.30;
        float a2 = uv.x * 0.85 - uv.y * 1.35 - flowPhase * 0.24;
        float c1 = cos(a1);
        float s2 = sin(a2);
        float waveAmp = (0.04 + energy * 0.14 + abs(velocity) * 0.025) * (0.40 + 0.60 * t);
        float2 waveGrad = float2(1.25 * c1 - 0.85 * s2, 0.90 * c1 + 1.35 * s2) * waveAmp;
        float2 sloshGrad = float2(
          tilt.x * 0.14,
          (inertia * 0.24 + velocity * 0.03 + tilt.y * 0.14) * (0.35 + 0.65 * t)
        );

        float2 nXY = edgeN * bevelSlope + convexLensN + waveGrad + sloshGrad;
        float3 N = normalize(float3(nXY.x, nXY.y, 1.0));

        // 3. 3D-преломление по Снеллиусу (n = 1.48) + гироскопический параллакс глубины
        float cosT = sqrt(max(1.0 - 0.4565376 * max(1.0 - N.z * N.z, 0.0), 0.001));
        float snellK = 0.6756757 * N.z - cosT;
        float2 Txy = snellK * N.xy;
        float negTz = 0.6756757 - snellK * N.z;

        float slabDepth = 30.0 + 40.0 * u + 14.0 * zDome + energy * 18.0;
        float2 parallax = tilt * (7.0 + 12.0 * zDome);
        float2 refractShift = (Txy / max(negTz, 0.26)) * slabDepth + parallax;

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

        // 4. Адаптивная 3D-призма: 1 чёткая выборка в центре, 3 RGB-выборки на изогнутой фаске
        float slope = length(N.xy);
        float dispPx = slope * (3.6 + energy * 3.0) * (0.26 + 1.45 * u);
        half3 refracted;
        if (dispPx < 0.28) {
          refracted = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
        } else {
          float2 dispDir = N.xy / max(slope, 0.001);
          float2 dispVec = dispDir * dispPx;
          half rCh = content.eval(clamp(baseCoord + dispVec, float2(0.0), maxCoord)).r;
          half gCh = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).g;
          half bCh = content.eval(clamp(baseCoord - dispVec, float2(0.0), maxCoord)).b;
          refracted = half3(rCh, gCh, bCh);
        }

        // Лёгкий контраст и 3D-затенение толщины стекла на сгибе
        half luma = dot(refracted, half3(0.299, 0.587, 0.114));
        refracted = clamp(mix(half3(luma), refracted, half(1.13)), half3(0.0), half3(1.0));
        half depthShade = half(1.03 - 0.12 * u * u);

        // 5. Освещение 3D-купола, Френель и иридесценция в FP16 без pow()
        float Ry = 2.0 * N.z * N.y;
        half ndotv = half(clamp(N.z, 0.0, 1.0));
        half omv = half(1.0) - ndotv;
        half fresnel = half(0.05) + half(0.95) * (omv * omv * omv);

        half envPitch = half(clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.45, 0.0, 1.0));
        half3 envColor = mix(half3(0.36, 0.54, 0.76), half3(1.0, 0.99, 0.97), envPitch);

        half h1 = half(max(0.0, dot(N, halfVec1)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specPinpoint = (h1_16 * h1_16) * h1_16;
        half specMid = h1_8 * h1_2;

        half h2 = half(max(0.0, dot(N, halfVec2)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specBack = (h2_8 * h2_8) * h2_4;

        half innerRimGlow = half(smoothstep(-14.0, -1.8, d) * (1.0 - smoothstep(-1.8, 0.6, d)));
        half outerSpecularEdge = half(smoothstep(-4.2, -0.4, d) * (1.0 - smoothstep(-0.4, 0.6, d)));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.65 + tilt.x * 2.2 + (p.x - p.y) * 0.004);
        half caustic = half(clamp(u * (0.45 + 0.55 * (c1 * c1)) * (0.45 + energy * 0.75), 0.0, 1.0));

        half darkH = half(isDark);
        half reflScale = mix(half(0.32), half(0.24), darkH);
        half specScale = mix(half(0.54), half(0.46), darkH);
        half causticScale = mix(half(0.14), half(0.11), darkH);
        half iridScale = mix(half(0.10), half(0.085), darkH);

        half3 color = refracted * depthShade;
        color = mix(color, envColor, fresnel * reflScale);
        color += irid * ((fresnel * half(0.65) + innerRimGlow * half(0.85)) * iridScale);
        color += half3(1.0, 0.99, 0.97) * (specPinpoint * specScale + specMid * half(0.085));
        color += half3(0.76, 0.92, 1.0) * (specBack * specScale * half(0.55) + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.22)) * (outerSpecularEdge * mix(half(0.34), half(0.26), darkH));

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """
  }
}

actual class SettingsRimShaderHolder {
  private var lastEffect: RenderEffect? = null
  private var lastTotalW = -1f
  private var lastTotalH = -1f
  private var lastCardW = -1f
  private var lastCardH = -1f
  private var lastPhaseQ = Int.MIN_VALUE
  private var lastInertiaQ = Int.MIN_VALUE
  private var lastEnergyQ = Int.MIN_VALUE
  private var lastR = -1f
  private var lastG = -1f
  private var lastB = -1f
  private var lastDark = -1f
  private var lastUltra = false
  private var lastTiltXQ = Int.MIN_VALUE
  private var lastTiltYQ = Int.MIN_VALUE

  private val halfVecBuf = FloatArray(3)

  actual val supportsRimShader: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      LiquidShaderPool.getStandardRimShader(SETTINGS_RIM_REFLECTION_AGSL) != null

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

    if (!ultraMode && LiquidShaderPool.isUltraLoaded) {
      LiquidShaderPool.releaseUltra()
    }

    val tx = if (ultraMode) LiquidTiltTracker.tiltX else 0f
    val ty = if (ultraMode) LiquidTiltTracker.tiltY else 0f

    val phaseScale = if (ultraMode) 128f else 64f
    val phaseQ = (flowPhase * phaseScale).roundToInt()
    val inertiaQ = (inertia * 128f).roundToInt()
    val energyQ = (energy * 128f).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()

    if (
      lastEffect != null &&
      lastTotalW == totalWidthPx &&
      lastTotalH == totalHeightPx &&
      lastCardW == cardWidthPx &&
      lastCardH == cardHeightPx &&
      lastPhaseQ == phaseQ &&
      lastInertiaQ == inertiaQ &&
      lastEnergyQ == energyQ &&
      lastR == primaryR &&
      lastG == primaryG &&
      lastB == primaryB &&
      lastDark == isDark &&
      lastUltra == ultraMode &&
      lastTiltXQ == tiltXQ &&
      lastTiltYQ == tiltYQ
    ) {
      return lastEffect
    }

    val built: RenderEffect? = if (ultraMode) {
      val ultra = LiquidShaderPool.getUltraRimShader(true, LIQUID_CAPSULE_ULTRA_RIM_AGSL)
      if (ultra != null) {
        try {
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
          ultra.setFloatUniform("tilt", tx, ty)
          computeLightHalfVec(-0.34f + tx * 0.85f, -0.74f + inertia * 0.30f + ty * 0.72f, 0.80f, halfVecBuf)
          ultra.setFloatUniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          computeLightHalfVec(0.38f - tx * 0.72f, 0.76f - inertia * 0.25f - ty * 0.62f, 0.68f, halfVecBuf)
          ultra.setFloatUniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content").asComposeRenderEffect()
        } catch (_: Throwable) {
          null
        }
      } else {
        null
      }
    } else {
      val shader = LiquidShaderPool.getStandardRimShader(SETTINGS_RIM_REFLECTION_AGSL)
      if (shader != null) {
        try {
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
          computeLightHalfVec(-0.32f, -0.74f + inertia * 0.22f, 0.85f, halfVecBuf)
          shader.setFloatUniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          computeLightHalfVec(0.36f, 0.76f - inertia * 0.20f, 0.72f, halfVecBuf)
          shader.setFloatUniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          AndroidRenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
        } catch (_: Throwable) {
          null
        }
      } else {
        null
      }
    }

    lastTotalW = totalWidthPx
    lastTotalH = totalHeightPx
    lastCardW = cardWidthPx
    lastCardH = cardHeightPx
    lastPhaseQ = phaseQ
    lastInertiaQ = inertiaQ
    lastEnergyQ = energyQ
    lastR = primaryR
    lastG = primaryG
    lastB = primaryB
    lastDark = isDark
    lastUltra = ultraMode
    lastTiltXQ = tiltXQ
    lastTiltYQ = tiltYQ
    lastEffect = built
    return built
  }

  companion object {
    internal const val SETTINGS_RIM_REFLECTION_AGSL = """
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
      uniform float3 halfVec1;
      uniform float3 halfVec2;

      half3 sampleSafe(float2 coord, float2 maxCoord, half3 fallbackCol) {
        half4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        half3 unpremul = s.rgb / max(s.a, half(0.001));
        return mix(fallbackCol, unpremul, s.a);
      }

      half4 main(float2 fragCoord) {
        float2 halfCard = max(cardSize * 0.5, float2(1.0));
        float2 p = fragCoord - (bleed + halfCard);
        float2 ap = abs(p);

        if (ap.x > halfCard.x + 1.0 || ap.y > halfCard.y + 1.0) {
          return half4(0.0);
        }

        float r = min(cornerRadius, min(halfCard.x, halfCard.y));
        float2 q = ap - halfCard + r;

        if ((q.x <= 0.0 || q.y <= 0.0) && ap.x < halfCard.x - rimWidth - 1.0 && ap.y < halfCard.y - rimWidth - 1.0) {
          return half4(0.0);
        }

        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float d = min(max(q.x, q.y), 0.0) + lenQ - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-rimWidth, -rimWidth * 0.08, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        // Переиспользуем lenQ — без второго sqrt
        float2 sgn = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
        float2 edgeN;
        if (q.x > 0.0 && q.y > 0.0) {
          edgeN = (sgn * q) / max(lenQ, 0.0001);
        } else if (q.x > q.y) {
          edgeN = float2(sgn.x, 0.0);
        } else {
          edgeN = float2(0.0, sgn.y);
        }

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
        half darkH = half(isDark);
        half3 dynPrimary = half3(primaryRgb);
        half3 fallbackCol = mix(half3(0.95, 0.93, 0.92), half3(0.10, 0.11, 0.14), darkH);
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.18));

        // 3 диагональных выборки вместо 5 (-40% нагрузки на память при той же мягкости отражения)
        float spread = 3.2 + (1.0 - rimT) * 4.2 + energy * 2.2;
        float2 tang = float2(-edgeN.y, edgeN.x);
        float2 diag1 = tang * spread + edgeN * (spread * 0.48);
        float2 diag2 = -tang * spread - edgeN * (spread * 0.36);
        half3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        half3 c1 = sampleSafe(sampleCenter + diag1, maxCoord, fallbackCol);
        half3 c2 = sampleSafe(sampleCenter + diag2, maxCoord, fallbackCol);
        half3 reflected = c0 * half(0.44) + (c1 + c2) * half(0.28);

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.32)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wave1 * 0.12,
          edgeN.y * (0.48 + rimT * 0.52) + wave2 * 0.12,
          1.0 - rimT * 0.52
        ));

        // Блики и Френель в FP16 без pow()
        half t1 = half(max(0.0, dot(surfN, halfVec1)));
        half t2 = t1 * t1;
        half t4 = t2 * t2;
        half t8 = t4 * t4;
        half specTop = (t8 * t8) * t8;

        half b1 = half(max(0.0, dot(surfN, halfVec2)));
        half b2 = b1 * b1;
        half b4 = b2 * b2;
        half b8 = b4 * b4;
        half specBottom = (b8 * b8) * b2;

        half rimTH = half(rimT);
        half fresnel = rimTH * half(sqrt(max(rimT, 0.0001)));
        half hairline = half(smoothstep(-2.4, -0.35, d) * outerMask);
        half rimMaskH = half(rimMask);

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.16) + half(0.08) * (half(1.0) - rimTH));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.22));
        half specPower = mix(half(0.41), half(0.315), darkH);

        half3 finalRgb = tintedRefl
          + specColor * (specTop * specPower + specBottom * specPower * half(0.55))
          + mix(half3(1.0), dynPrimary, half(0.32)) * (hairline * mix(half(0.225), half(0.165), darkH));

        half baseAlpha = mix(half(0.68), half(0.76), darkH);
        half finalAlpha = clamp(
          rimMaskH * (half(0.18) + fresnel * baseAlpha) + hairline * half(0.21) + (specTop + specBottom * half(0.5)) * rimMaskH * half(0.19),
          half(0.0),
          half(0.92)
        );

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * finalAlpha, finalAlpha);
      }
    """

    // =====================================================================
    // LIQUID CAPSULE ULTRA RIM — ОПТИМИЗИРОВАННАЯ ШИРОКАЯ ФАСКА + ПРИЗМА + TILT
    // =====================================================================
    internal const val LIQUID_CAPSULE_ULTRA_RIM_AGSL = """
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
      uniform float3 halfVec1;
      uniform float3 halfVec2;

      half3 sampleSafe(float2 coord, float2 maxCoord, half3 fallbackCol) {
        half4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        half3 unpremul = s.rgb / max(s.a, half(0.001));
        return mix(fallbackCol, unpremul, s.a);
      }

      half4 main(float2 fragCoord) {
        float2 halfCard = max(cardSize * 0.5, float2(1.0));
        float2 p = fragCoord - (bleed + halfCard);
        float2 ap = abs(p);

        if (ap.x > halfCard.x + 1.0 || ap.y > halfCard.y + 1.0) {
          return half4(0.0);
        }

        float r = min(cornerRadius, min(halfCard.x, halfCard.y));
        float ultraRimWidth = rimWidth * 1.65;
        float2 q = ap - halfCard + r;

        if ((q.x <= 0.0 || q.y <= 0.0) && ap.x < halfCard.x - ultraRimWidth - 1.0 && ap.y < halfCard.y - ultraRimWidth - 1.0) {
          return half4(0.0);
        }

        float d = min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-ultraRimWidth, -ultraRimWidth * 0.05, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        float2 sgn = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
        float2 edgeN;
        if (q.x > 0.0 && q.y > 0.0) {
          edgeN = normalize(sgn * q);
        } else if (q.x > q.y) {
          edgeN = float2(sgn.x, 0.0);
        } else {
          edgeN = float2(0.0, sgn.y);
        }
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

        float spread = 4.0 + (1.0 - rimT) * 5.2 + energy * 3.0;
        float prismShift = 2.6 + rimT * 3.3 + energy * 2.0;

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

        half prismMix = half(0.19 + rimT * 0.35);
        reflected = half3(
          mix(reflected.r, rEdge, prismMix),
          reflected.g,
          mix(reflected.b, bEdge, prismMix)
        );

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.36)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.60 + rimT * 0.62) + w1 * 0.16,
          edgeN.y * (0.60 + rimT * 0.62) + w2 * 0.16,
          1.0 - rimT * 0.62
        ));
        float ndoth1 = max(0.0001, dot(surfN, halfVec1));
        float specSharp = pow(ndoth1, 34.0);
        float specBroad = pow(ndoth1, 9.0);
        float specBottom = pow(max(0.0001, dot(surfN, halfVec2)), 18.0);

        float iridPhase = (p.x * 0.012 + p.y * 0.012) + flowPhase * 0.65 + tilt.x * 2.8;
        half3 rimIrid = half3(0.5 + 0.5 * cos(6.28318 * (iridPhase + float3(0.0, 0.33, 0.67))));

        float fresnel = pow(max(rimT, 0.0001), 1.25);
        float hairline = smoothstep(-3.0, -0.3, d) * outerMask;

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.12 + 0.06 * (1.0 - rimT)));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.15));
        half specPower = half(mix(0.71, 0.585, isDark));

        half3 finalRgb = tintedRefl
          + rimIrid * half((hairline * 0.19 + rimMask * 0.06) * mix(0.85, 0.75, isDark))
          + specColor * half(specSharp * specPower + specBroad * 0.135 + specBottom * specPower * 0.58)
          + mix(half3(1.0), dynPrimary, half(0.24)) * half(hairline * mix(0.34, 0.255, isDark));

        float baseAlpha = mix(0.82, 0.88, isDark);
        float finalAlpha = clamp(
          rimMask * (0.24 + fresnel * baseAlpha) + hairline * 0.30 + (specSharp + specBottom * 0.5) * rimMask * 0.27,
          0.0,
          0.96
        );

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * half(finalAlpha), half(finalAlpha));
      }
    """
  }
}
