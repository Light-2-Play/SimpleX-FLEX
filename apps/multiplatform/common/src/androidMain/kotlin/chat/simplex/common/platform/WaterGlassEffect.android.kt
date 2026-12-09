package chat.simplex.common.platform

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.ImageReader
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
 * и фоновый прогрев GPU-пайплайна (убирает стартовый фриз RenderThread).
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
    val key = (clamped * 2f).roundToInt()
    blurCache[key]?.let { return it }
    if (blurCache.size > 32) {
      blurCache.clear()
    }
    return blurCache.computeIfAbsent(key) {
      val r = key / 2f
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
   * Асинхронный прогрев AGSL-шейдеров и GPU-пайплайна в offscreen HardwareRenderer (16x16 px).
   * Использует отдельные временные RuntimeShader без гонки с UI-потоком.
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
    if (needNormal) {
      getStandardFluidShader(WaterGlassShaderHolder.VISCOUS_FLUID_AGSL)
      getStandardRimShader(SettingsRimShaderHolder.SETTINGS_RIM_REFLECTION_AGSL)
    }
    if (needUltra && LiquidCapsuleConfig.ultraMode) {
      getUltraFluidShader(true, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_AGSL)
      getUltraRimShader(true, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_AGSL)
    }

    var reader: ImageReader? = null
    var renderer: HardwareRenderer? = null
    try {
      reader = ImageReader.newInstance(
        16,
        16,
        PixelFormat.RGBA_8888,
        2,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
      )
      renderer = HardwareRenderer().apply {
        setSurface(reader.surface)
      }
      val node = RenderNode("LiquidShaderWarmup").apply {
        setPosition(0, 0, 16, 16)
      }
      renderer.setContentRoot(node)

      val blur = getCachedBlur(4f)

      if (needNormal) {
        warmupFluidPass(renderer, reader, node, WaterGlassShaderHolder.VISCOUS_FLUID_AGSL, ultra = false, blur = blur)
        warmupRimPass(renderer, reader, node, SettingsRimShaderHolder.SETTINGS_RIM_REFLECTION_AGSL, ultra = false)
      }
      if (needUltra) {
        warmupFluidPass(renderer, reader, node, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_AGSL, ultra = true, blur = blur)
        warmupRimPass(renderer, reader, node, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_AGSL, ultra = true)
      }
    } catch (_: Throwable) {
      // На устройствах с ограниченным offscreen HardwareRenderer тихо пропускаем прогрев
    } finally {
      runCatching { renderer?.destroy() }
      runCatching { reader?.close() }
    }
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun warmupFluidPass(
    renderer: HardwareRenderer,
    reader: ImageReader,
    node: RenderNode,
    agslSource: String,
    ultra: Boolean,
    blur: AndroidRenderEffect
  ) {
    val shader = RuntimeShader(agslSource).apply {
      setFloatUniform("resolution", 16f, 16f)
      setFloatUniform("cornerRadius", 6f)
      setFloatUniform("flowPhase", 1.2f)
      setFloatUniform("inertia", 0.35f)
      setFloatUniform("velocity", 0.2f)
      setFloatUniform("energy", 0.6f)
      setFloatUniform("isDark", 1f)
      if (ultra) {
        setFloatUniform("tilt", 0.15f, -0.1f)
      }
      setFloatUniform("halfVec1", -0.24f, -0.45f, 0.86f)
      setFloatUniform("halfVec2", 0.32f, 0.50f, 0.80f)
    }

    val canvas = node.beginRecording(16, 16)
    canvas.drawColor(AndroidColor.GRAY)
    node.endRecording()

    val shaderEffect = AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
    node.setRenderEffect(AndroidRenderEffect.createChainEffect(shaderEffect, blur))

    renderer.createRenderRequest()
      .setWaitForPresent(true)
      .syncAndDraw()
    reader.acquireLatestImage()?.close()
    node.setRenderEffect(null)
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun warmupRimPass(
    renderer: HardwareRenderer,
    reader: ImageReader,
    node: RenderNode,
    agslSource: String,
    ultra: Boolean
  ) {
    val shader = RuntimeShader(agslSource).apply {
      setFloatUniform("resolution", 16f, 16f)
      setFloatUniform("cardSize", 12f, 12f)
      setFloatUniform("bleed", 2f, 2f)
      setFloatUniform("cornerRadius", 4f)
      setFloatUniform("rimWidth", 4f)
      setFloatUniform("flowPhase", 1.2f)
      setFloatUniform("inertia", 0.35f)
      setFloatUniform("energy", 0.6f)
      setFloatUniform("primaryRgb", 0.25f, 0.60f, 0.95f)
      setFloatUniform("isDark", 1f)
      if (ultra) {
        setFloatUniform("tilt", 0.15f, -0.1f)
      }
      setFloatUniform("halfVec1", -0.24f, -0.45f, 0.86f)
      setFloatUniform("halfVec2", 0.32f, 0.50f, 0.80f)
    }

    val canvas = node.beginRecording(16, 16)
    canvas.drawColor(AndroidColor.GRAY)
    node.endRecording()

    node.setRenderEffect(AndroidRenderEffect.createRuntimeShaderEffect(shader, "content"))

    renderer.createRenderRequest()
      .setWaitForPresent(true)
      .syncAndDraw()
    reader.acquireLatestImage()?.close()
    node.setRenderEffect(null)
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
  // Кэш последнего RenderEffect: пропускает повторную сборку, если кадр не менял параметры
  private var lastEffect: RenderEffect? = null
  private var lastW = -1f
  private var lastH = -1f
  private var lastBlur = -1f
  private var lastCorner = -1f
  private var lastPhase = Float.NaN
  private var lastInertia = Float.NaN
  private var lastVelocity = Float.NaN
  private var lastEnergy = Float.NaN
  private var lastDark = -1f
  private var lastUltra = false
  private var lastTiltX = Float.NaN
  private var lastTiltY = Float.NaN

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

    if (
      lastEffect != null &&
      lastW == widthPx &&
      lastH == heightPx &&
      lastBlur == blurRadiusPx &&
      lastCorner == cornerRadiusPx &&
      lastPhase == flowPhase &&
      lastInertia == inertia &&
      lastVelocity == velocity &&
      lastEnergy == energy &&
      lastDark == isDark &&
      lastUltra == ultraMode &&
      lastTiltX == tx &&
      lastTiltY == ty
    ) {
      return lastEffect
    }

    val effectiveRadius = (if (ultraMode) blurRadiusPx * 0.58f else blurRadiusPx).coerceAtLeast(1.5f)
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
    lastPhase = flowPhase
    lastInertia = inertia
    lastVelocity = velocity
    lastEnergy = energy
    lastDark = isDark
    lastUltra = ultraMode
    lastTiltX = tx
    lastTiltY = ty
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

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      float domeFromDist(float d, float invEdge) {
        float t = clamp(-d * invEdge, 0.0, 1.0);
        float u = 1.0 - t;
        return 1.0 - u * u * u;
      }

      float evalViscous(
        float dome,
        float uvX, float uvY,
        float cosX1, float cosX2,
        float sinY1, float sinY2,
        float normY, float sloshWave,
        float warpAmp, float swellScale, float sloshSlope,
        float p28, float p24
      ) {
        float wx = sinY1 + cosX1;
        float wy = cosX2 + sinY2;
        float warpedX = uvX + wx * warpAmp;
        float warpedY = uvY + wy * warpAmp;

        float swell = (sin(warpedX * 1.35 + warpedY * 0.75 + p28) * 0.55
                     + cos(warpedX * 0.85 - warpedY * 1.45 - p24) * 0.45) * swellScale;
        return dome * (1.22 + sloshSlope * normY) + swell * (0.32 + 0.68 * dome) + sloshWave * dome;
      }

      half4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));
        float2 pC = fragCoord - halfSize;
        float dC = sdRoundedBox(pC, halfSize, r);

        float edgeWidth = min(22.0, min(halfSize.x, halfSize.y) * 0.72);
        float invEdge = 1.0 / max(edgeWidth, 1.0);
        float stepPx = 2.0;

        float domeC, domeL, domeR, domeU, domeD;
        if (-dC > edgeWidth + stepPx) {
          domeC = 1.0; domeL = 1.0; domeR = 1.0; domeU = 1.0; domeD = 1.0;
        } else {
          domeC = domeFromDist(dC, invEdge);
          domeL = domeFromDist(sdRoundedBox(pC - float2(stepPx, 0.0), halfSize, r), invEdge);
          domeR = domeFromDist(sdRoundedBox(pC + float2(stepPx, 0.0), halfSize, r), invEdge);
          domeU = domeFromDist(sdRoundedBox(pC - float2(0.0, stepPx), halfSize, r), invEdge);
          domeD = domeFromDist(sdRoundedBox(pC + float2(0.0, stepPx), halfSize, r), invEdge);
        }

        float p35 = flowPhase * 0.35;
        float p25 = flowPhase * 0.25;
        float p30 = flowPhase * 0.30;
        float p20 = flowPhase * 0.20;
        float p28 = flowPhase * 0.28;
        float p24 = flowPhase * 0.24;
        float p42 = flowPhase * 0.42;

        float invYScale = 0.017 / (1.0 + energy * 0.35);
        float warpAmp = 0.42 + energy * 0.32;
        float swellScale = 0.34 + energy * 0.92;
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshSlope = (inertia * 0.85 + velocity * 0.14) * 0.38;
        float waveAmp = energy * 0.34;
        float inertiaWave = inertia * 1.7;

        float uvXC = fragCoord.x * 0.017;
        float uvXL = (fragCoord.x - stepPx) * 0.017;
        float uvXR = (fragCoord.x + stepPx) * 0.017;

        float cosXC1 = cos(uvXC * 1.10 - p25); float cosXC2 = cos(uvXC * 1.35 - p30);
        float cosXL1 = cos(uvXL * 1.10 - p25); float cosXL2 = cos(uvXL * 1.35 - p30);
        float cosXR1 = cos(uvXR * 1.10 - p25); float cosXR2 = cos(uvXR * 1.35 - p30);

        float uvYC = fragCoord.y * invYScale - p42;
        float uvYU = (fragCoord.y - stepPx) * invYScale - p42;
        float uvYD = (fragCoord.y + stepPx) * invYScale - p42;

        float sinYC1 = sin(uvYC * 1.45 + p35); float sinYC2 = sin(uvYC * 1.10 + p20);
        float sinYU1 = sin(uvYU * 1.45 + p35); float sinYU2 = sin(uvYU * 1.10 + p20);
        float sinYD1 = sin(uvYD * 1.45 + p35); float sinYD2 = sin(uvYD * 1.10 + p20);

        float normYC = pC.y * invHalfY;
        float normYU = (pC.y - stepPx) * invHalfY;
        float normYD = (pC.y + stepPx) * invHalfY;

        float swC = sin(normYC * 2.2 - inertiaWave) * waveAmp;
        float swU = sin(normYU * 2.2 - inertiaWave) * waveAmp;
        float swD = sin(normYD * 2.2 - inertiaWave) * waveAmp;

        float hC = evalViscous(domeC, uvXC, uvYC, cosXC1, cosXC2, sinYC1, sinYC2, normYC, swC, warpAmp, swellScale, sloshSlope, p28, p24);
        float hL = evalViscous(domeL, uvXL, uvYC, cosXL1, cosXL2, sinYC1, sinYC2, normYC, swC, warpAmp, swellScale, sloshSlope, p28, p24);
        float hR = evalViscous(domeR, uvXR, uvYC, cosXR1, cosXR2, sinYC1, sinYC2, normYC, swC, warpAmp, swellScale, sloshSlope, p28, p24);
        float hU = evalViscous(domeU, uvXC, uvYU, cosXC1, cosXC2, sinYU1, sinYU2, normYU, swU, warpAmp, swellScale, sloshSlope, p28, p24);
        float hD = evalViscous(domeD, uvXC, uvYD, cosXC1, cosXC2, sinYD1, sinYD2, normYD, swD, warpAmp, swellScale, sloshSlope, p28, p24);

        float2 grad = float2(hR - hL, hD - hU) * 0.25;
        float3 N = normalize(float3(-grad.x * 18.0, -grad.y * 18.0, 1.0));
        float Ry = 2.0 * N.z * N.y;

        float slope = length(N.xy);
        float2 refractVec = -N.xy * (14.5 + energy * 10.5);
        float disp = slope * (1.25 + energy * 1.15);
        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));

        float2 baseCoord = fragCoord + refractVec;
        half3 refracted;
        if (disp < 0.08) {
          refracted = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
        } else {
          float2 dispVec = N.xy * disp;
          half rCh = content.eval(clamp(baseCoord + dispVec, float2(0.0), maxCoord)).r;
          half gCh = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).g;
          half bCh = content.eval(clamp(baseCoord - dispVec, float2(0.0), maxCoord)).b;
          refracted = half3(rCh, gCh, bCh);
        }

        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.04 + 0.96 * pow(max(1.0 - ndotv, 0.0001), 3.2);

        float envGrad = clamp(-Ry * 0.5 + 0.5, 0.0, 1.0);
        half3 envColor = mix(half3(0.45, 0.58, 0.72), half3(1.0, 0.99, 0.98), half(envGrad));

        float ndoth1 = max(0.0001, dot(N, halfVec1));
        float specSharp = pow(ndoth1, 42.0);
        float specBroad = pow(ndoth1, 9.0);
        float specRim = pow(max(0.0001, dot(N, halfVec2)), 20.0);

        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float caustic = clamp(-laplacian * 2.4, 0.0, 1.0) * (0.35 + energy * 0.65);
        float depthShade = 0.94 + 0.08 * clamp(hC * 0.5, 0.0, 1.0);

        float reflScale = mix(0.315, 0.21, isDark);
        float specScale = mix(0.435, 0.33, isDark);
        float causticScale = mix(0.112, 0.075, isDark);

        half3 color = refracted * half(depthShade);
        color = mix(color, envColor, half(fresnel * reflScale));
        color += half3(1.0, 0.99, 0.97) * half(specSharp * specScale + specBroad * 0.06);
        color += half3(0.82, 0.92, 1.0) * half(specRim * specScale * 0.45 + caustic * causticScale);

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """

    // =====================================================================
    // LIQUID CAPSULE ULTRA — ОПТИМИЗИРОВАННАЯ 3D-ЛИНЗА СНЕЛЛИУСА
    //                        + 7-ПОЛОСНАЯ ПРИЗМА + КАУСТИКИ + ГИРОСКОП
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

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      float profileFromDist(float d, float invBevel) {
        float t = clamp(-d * invBevel, 0.0, 1.0);
        float u = 1.0 - t;
        float dome = sqrt(max(1.0 - u * u, 0.0));
        return mix(dome, t * t * (3.0 - 2.0 * t), 0.14);
      }

      float evalUltra(
        float profile,
        float uvX, float uvY,
        float cosX1, float cosX2,
        float sinY1, float sinY2,
        float w3x, float cosW3y,
        float normX, float normY, float sloshWave,
        float warpAmp, float oct3Amp, float swellAmp,
        float sloshYSlope, float tiltXSlope,
        float p34, float p28, float2 pW2
      ) {
        float wx1 = sinY1 + cosX1;
        float wy1 = cosX2 + sinY2;
        float w1x = uvX + wx1 * warpAmp;
        float w1y = uvY + wy1 * warpAmp;

        float oct1 = sin(w1x * 1.38 + w1y * 0.82 + p34) * 0.56
                   + cos(w1x * 0.90 - w1y * 1.54 - p28) * 0.44;

        float w2x = w1x * 2.25 + pW2.x;
        float w2y = w1y * 2.25 + pW2.y;
        float oct2 = (sin(w2x * 1.20 - w2y * 0.95) + cos(w2x * 0.80 + w2y * 1.40)) * 0.30;

        float oct3 = sin(w3x + cosW3y) * oct3Amp;
        float sloshTilt = sloshYSlope * normY + tiltXSlope * normX;
        float liquidSwell = (oct1 * 0.65 + oct2 * 0.32 + oct3) * swellAmp;

        return profile * (1.85 + sloshTilt * 0.52) + liquidSwell * (0.38 + 0.62 * profile) + sloshWave * profile;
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

        float bevel = min(46.0, min(halfSize.x, halfSize.y) * 0.92);
        float invBevel = 1.0 / max(bevel, 1.0);
        float stepPx = 1.75;

        float profC, profL, profR, profU, profD;
        if (-d > bevel + stepPx) {
          profC = 1.0; profL = 1.0; profR = 1.0; profU = 1.0; profD = 1.0;
        } else {
          profC = profileFromDist(d, invBevel);
          profL = profileFromDist(sdRoundedBox(p - float2(stepPx, 0.0), halfSize, r), invBevel);
          profR = profileFromDist(sdRoundedBox(p + float2(stepPx, 0.0), halfSize, r), invBevel);
          profU = profileFromDist(sdRoundedBox(p - float2(0.0, stepPx), halfSize, r), invBevel);
          profD = profileFromDist(sdRoundedBox(p + float2(0.0, stepPx), halfSize, r), invBevel);
        }

        float p45 = flowPhase * 0.45;
        float p32 = flowPhase * 0.32;
        float p38 = flowPhase * 0.38;
        float p28 = flowPhase * 0.28;
        float p34 = flowPhase * 0.34;
        float p52 = flowPhase * 0.52;
        float2 pW2 = float2(flowPhase * 0.55, -flowPhase * 0.46);
        float pW3x = flowPhase * 0.85;
        float pW3y = -flowPhase * 0.72;

        float invYScale = 0.018 / (1.0 + energy * 0.28);
        float warpAmp = 0.55 + energy * 0.42;
        float oct3Amp = 0.07 + energy * 0.16;
        float swellAmp = 0.52 + energy * 1.15;
        float invHalfX = 1.0 / max(halfSize.x, 1.0);
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshYSlope = inertia * 1.15 + velocity * 0.20 + tilt.y * 0.45;
        float tiltXSlope = tilt.x * 0.45;
        float waveAmp = energy * 0.55;
        float inertiaWave = inertia * 2.2;
        float tiltXOff = tilt.x * 1.15;
        float tiltYOff = tilt.y * 0.95 - p52;

        float xC = fragCoord.x;
        float xL = xC - stepPx;
        float xR = xC + stepPx;

        float uvXC = xC * 0.018 + tiltXOff;
        float uvXL = xL * 0.018 + tiltXOff;
        float uvXR = xR * 0.018 + tiltXOff;

        float cosXC1 = cos(uvXC * 1.25 - p32); float cosXC2 = cos(uvXC * 1.45 - p38);
        float cosXL1 = cos(uvXL * 1.25 - p32); float cosXL2 = cos(uvXL * 1.45 - p38);
        float cosXR1 = cos(uvXR * 1.25 - p32); float cosXR2 = cos(uvXR * 1.45 - p38);

        float w3xC = xC * 0.055 + pW3x;
        float w3xL = xL * 0.055 + pW3x;
        float w3xR = xR * 0.055 + pW3x;

        float normXC = p.x * invHalfX;
        float normXL = (p.x - stepPx) * invHalfX;
        float normXR = (p.x + stepPx) * invHalfX;

        float yC = fragCoord.y;
        float yU = yC - stepPx;
        float yD = yC + stepPx;

        float uvYC = yC * invYScale + tiltYOff;
        float uvYU = yU * invYScale + tiltYOff;
        float uvYD = yD * invYScale + tiltYOff;

        float sinYC1 = sin(uvYC * 1.55 + p45); float sinYC2 = sin(uvYC * 1.18 + p28);
        float sinYU1 = sin(uvYU * 1.55 + p45); float sinYU2 = sin(uvYU * 1.18 + p28);
        float sinYD1 = sin(uvYD * 1.55 + p45); float sinYD2 = sin(uvYD * 1.18 + p28);

        float cosW3yC = cos((yC * 0.055 + pW3y) * 1.15);
        float cosW3yU = cos((yU * 0.055 + pW3y) * 1.15);
        float cosW3yD = cos((yD * 0.055 + pW3y) * 1.15);

        float normYC = p.y * invHalfY;
        float normYU = (p.y - stepPx) * invHalfY;
        float normYD = (p.y + stepPx) * invHalfY;

        float swC = sin(normYC * 2.9 - inertiaWave) * waveAmp;
        float swU = sin(normYU * 2.9 - inertiaWave) * waveAmp;
        float swD = sin(normYD * 2.9 - inertiaWave) * waveAmp;

        float hC = evalUltra(profC, uvXC, uvYC, cosXC1, cosXC2, sinYC1, sinYC2, w3xC, cosW3yC, normXC, normYC, swC, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hL = evalUltra(profL, uvXL, uvYC, cosXL1, cosXL2, sinYC1, sinYC2, w3xL, cosW3yC, normXL, normYC, swC, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hR = evalUltra(profR, uvXR, uvYC, cosXR1, cosXR2, sinYC1, sinYC2, w3xR, cosW3yC, normXR, normYC, swC, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hU = evalUltra(profU, uvXC, uvYU, cosXC1, cosXC2, sinYU1, sinYU2, w3xC, cosW3yU, normXC, normYU, swU, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hD = evalUltra(profD, uvXC, uvYD, cosXC1, cosXC2, sinYD1, sinYD2, w3xC, cosW3yD, normXC, normYD, swD, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);

        float2 grad = float2(hR - hL, hD - hU) * (1.0 / 3.5);
        float3 N = normalize(float3(-grad.x * 32.0, -grad.y * 32.0, 1.0));

        // Точный закон Снеллиуса для I = (0,0,-1), eta = 1/1.54 (уже единичной длины без normalize)
        float cosT = sqrt(max(1.0 - 0.42165626 * max(1.0 - N.z * N.z, 0.0), 0.0001));
        float snellK = 0.64935065 * N.z - cosT;
        float2 Txy = snellK * N.xy;
        float negTz = 0.64935065 - snellK * N.z;

        float edgeMask = 1.0 - smoothstep(-44.0, -2.0, d);
        float edgeRim = 1.0 - edgeMask;
        float slabDepth = 34.0 + 28.0 * edgeRim + 16.0 * clamp(hC * 0.5, 0.0, 1.2) + energy * 24.0;
        float2 refractShift = (Txy / max(negTz, 0.24)) * slabDepth + tilt * (8.0 * edgeRim + 3.0);

        float slope = length(N.xy);
        float2 dispDir = N.xy / max(slope, 0.001);
        float prismStrength = pow(clamp(slope, 0.0, 1.0), 0.76);
        float dispPx = prismStrength * (6.8 + energy * 6.2) * (0.42 + 1.38 * edgeRim);

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

        half3 s0, s2, s3, s4, s6, spectral;
        if (dispPx < 0.12) {
          s3 = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
          s0 = s3; s2 = s3; s4 = s3; s6 = s3;
          spectral = s3;
        } else {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis,        float2(0.0), maxCoord)).rgb;
          half3 s1 = content.eval(clamp(baseCoord + dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s2 = content.eval(clamp(baseCoord + dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,                   float2(0.0), maxCoord)).rgb;
          s4 = content.eval(clamp(baseCoord - dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          half3 s5 = content.eval(clamp(baseCoord - dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis,        float2(0.0), maxCoord)).rgb;

          spectral =
            s0 * half3(0.38, 0.00, 0.00) +
            s1 * half3(0.32, 0.14, 0.00) +
            s2 * half3(0.20, 0.26, 0.00) +
            s3 * half3(0.10, 0.34, 0.08) +
            s4 * half3(0.00, 0.20, 0.26) +
            s5 * half3(0.00, 0.06, 0.38) +
            s6 * half3(0.00, 0.00, 0.28);
        }

        half3 f1 = s3;
        half3 f2 = s3;
        half3 refracted = spectral;
        if (edgeMask > 0.001) {
          float2 tang = float2(-dispDir.y, dispDir.x);
          float2 frostVec = tang * ((5.5 + energy * 2.5) * edgeMask);
          f1 = content.eval(clamp(baseCoord + frostVec, float2(0.0), maxCoord)).rgb;
          f2 = content.eval(clamp(baseCoord - frostVec, float2(0.0), maxCoord)).rgb;
          half3 frostedCenter = spectral * half(0.50) + (f1 + f2) * half(0.25);
          refracted = mix(spectral, frostedCenter, half(edgeMask * 0.55));
        }

        half luma = dot(refracted, half3(0.299, 0.587, 0.114));
        refracted = clamp(mix(half3(luma), refracted, half(1.15)), half3(0.0), half3(1.0));

        half3 bloomAvg = (s0 + s2 + s4 + s6 + f1 + f2) * half(0.1666);
        half bloomLuma = dot(bloomAvg, half3(0.299, 0.587, 0.114));
        half bloomMask = smoothstep(half(0.54), half(0.95), bloomLuma);

        float Ry = 2.0 * N.z * N.y;
        float ndotv = clamp(N.z, 0.0, 1.0);
        float fresnel = 0.06 + 0.94 * pow(max(1.0 - ndotv, 0.0001), 2.8);

        float envPitch = clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0);
        float envHorizon = exp(-abs(Ry + tilt.y * 0.55) * 5.0);
        half3 skyCol = mix(half3(0.32, 0.52, 0.76), half3(1.0, 0.99, 0.97), half(envPitch));
        half3 envColor = skyCol + half3(0.96, 0.99, 1.0) * half(envHorizon * 0.42);

        float ndoth1 = max(0.0001, dot(N, halfVec1));
        float specPinpoint = pow(ndoth1, 54.0);
        float specMid = pow(ndoth1, 11.0);
        float specBack = pow(max(0.0001, dot(N, halfVec2)), 20.0);

        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 6.5 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 6.5 + tilt.y * 2.6);
        float causticNet = pow(max(0.0001, 0.5 + 0.5 * cw1 * cw2), 3.2);
        float caustic = clamp(-laplacian * 4.2 + causticNet * 0.48, 0.0, 1.0) * (0.55 + energy * 0.85);

        float innerRimGlow = smoothstep(-14.0, -1.8, d) * (1.0 - smoothstep(-1.8, 0.6, d));
        float outerSpecularEdge = smoothstep(-4.5, -0.4, d) * (1.0 - smoothstep(-0.4, 0.6, d));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.8 + tilt.x * 2.4 + (p.x - p.y) * 0.004);

        float reflScale = mix(0.344, 0.258, isDark);
        float specScale = mix(0.582, 0.504, isDark);
        float causticScale = mix(0.172, 0.135, isDark);
        float iridScale = mix(0.110, 0.092, isDark);

        half3 color = refracted;
        color += bloomAvg * half(bloomMask * mix(0.192, 0.144, isDark));
        color = mix(color, envColor, half(fresnel * reflScale));
        color += irid * half((fresnel * 0.7 + innerRimGlow * 0.9) * iridScale);
        color += half3(1.0, 0.99, 0.97) * half(specPinpoint * specScale + specMid * 0.098);
        color += half3(0.76, 0.92, 1.0) * half(specBack * specScale * 0.62 + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.21)) * half(outerSpecularEdge * mix(0.356, 0.270, isDark));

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
  private var lastPhase = Float.NaN
  private var lastInertia = Float.NaN
  private var lastEnergy = Float.NaN
  private var lastR = -1f
  private var lastG = -1f
  private var lastB = -1f
  private var lastDark = -1f
  private var lastUltra = false
  private var lastTiltX = Float.NaN
  private var lastTiltY = Float.NaN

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

    if (
      lastEffect != null &&
      lastTotalW == totalWidthPx &&
      lastTotalH == totalHeightPx &&
      lastCardW == cardWidthPx &&
      lastCardH == cardHeightPx &&
      lastPhase == flowPhase &&
      lastInertia == inertia &&
      lastEnergy == energy &&
      lastR == primaryR &&
      lastG == primaryG &&
      lastB == primaryB &&
      lastDark == isDark &&
      lastUltra == ultraMode &&
      lastTiltX == tx &&
      lastTiltY == ty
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
    lastPhase = flowPhase
    lastInertia = inertia
    lastEnergy = energy
    lastR = primaryR
    lastG = primaryG
    lastB = primaryB
    lastDark = isDark
    lastUltra = ultraMode
    lastTiltX = tx
    lastTiltY = ty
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

        // Быстрое отсечение внешнего bleed без sqrt
        if (ap.x > halfCard.x + 1.0 || ap.y > halfCard.y + 1.0) {
          return half4(0.0);
        }

        float r = min(cornerRadius, min(halfCard.x, halfCard.y));
        float2 q = ap - halfCard + r;

        // Быстрое отсечение внутренней области карточки (безопасно для углов)
        if ((q.x <= 0.0 || q.y <= 0.0) && ap.x < halfCard.x - rimWidth - 1.0 && ap.y < halfCard.y - rimWidth - 1.0) {
          return half4(0.0);
        }

        float d = min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-rimWidth, -rimWidth * 0.08, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        // Точный аналитический градиент sdRoundedBox (вместо 4 вызовов SDF)
        float2 sgn = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
        float2 edgeN;
        if (q.x > 0.0 && q.y > 0.0) {
          edgeN = normalize(sgn * q);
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
        half3 reflected = c0 * half(0.32) + (c1 + c2) * half(0.20) + (c3 + c4) * half(0.14);

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.32)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wave1 * 0.12,
          edgeN.y * (0.48 + rimT * 0.52) + wave2 * 0.12,
          1.0 - rimT * 0.52
        ));
        float specTop = pow(max(0.0001, dot(surfN, halfVec1)), 24.0);
        float specBottom = pow(max(0.0001, dot(surfN, halfVec2)), 18.0);

        float fresnel = pow(max(rimT, 0.0001), 1.45);
        float hairline = smoothstep(-2.4, -0.35, d) * outerMask;

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.16 + 0.08 * (1.0 - rimT)));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.22));
        half specPower = half(mix(0.41, 0.315, isDark));

        half3 finalRgb = tintedRefl
          + specColor * half(specTop * specPower + specBottom * specPower * 0.55)
          + mix(half3(1.0), dynPrimary, half(0.32)) * half(hairline * mix(0.225, 0.165, isDark));

        float baseAlpha = mix(0.68, 0.76, isDark);
        float finalAlpha = clamp(
          rimMask * (0.18 + fresnel * baseAlpha) + hairline * 0.21 + (specTop + specBottom * 0.5) * rimMask * 0.19,
          0.0,
          0.92
        );

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * half(finalAlpha), half(finalAlpha));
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
