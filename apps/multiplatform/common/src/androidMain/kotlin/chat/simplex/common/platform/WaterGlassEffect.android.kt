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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReferenceArray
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
          LiquidCapsuleConfig.tiltX = 0f
          LiquidCapsuleConfig.tiltY = 0f
        }
      }
    } catch (_: Throwable) {
      sensorRegistered = false
      tiltX = 0f
      tiltY = 0f
      LiquidCapsuleConfig.tiltX = 0f
      LiquidCapsuleConfig.tiltY = 0f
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
    LiquidCapsuleConfig.tiltX = tiltX
    LiquidCapsuleConfig.tiltY = tiltY
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * Геометрически-индексированный кэш готовых Ultra Fluid RenderEffect (16 слотов, 0 аллокаций и 0 боксинга).
 * Одинаковые по размеру элементы на одном кадре делят один RenderEffect без повторных JNI-вызовов.
 */
private class UltraFluidEffectCache {
  private val mask = 15
  private val size = 16

  private val w = FloatArray(size)
  private val h = FloatArray(size)
  private val corner = FloatArray(size)
  private val blurKey = IntArray(size)
  private val phaseQ = IntArray(size) { Int.MIN_VALUE }
  private val inertiaQ = IntArray(size)
  private val velocityQ = IntArray(size)
  private val energyQ = IntArray(size)
  private val darkBit = IntArray(size)
  private val tiltXQ = IntArray(size)
  private val tiltYQ = IntArray(size)
  private val frostQ = IntArray(size)
  private val effects = arrayOfNulls<RenderEffect>(size)

  private fun slotOf(widthPx: Float, heightPx: Float, cornerPx: Float, blurK: Int, darkB: Int): Int {
    var hash = widthPx.toBits() * 31 + heightPx.toBits()
    hash = hash * 31 + cornerPx.toBits()
    hash = hash * 31 + blurK * 17 + darkB
    return (hash xor (hash ushr 16)) and mask
  }

  fun get(
    widthPx: Float,
    heightPx: Float,
    cornerPx: Float,
    blurK: Int,
    pQ: Int,
    iQ: Int,
    vQ: Int,
    eQ: Int,
    darkB: Int,
    txQ: Int,
    tyQ: Int,
    fQ: Int
  ): RenderEffect? {
    val idx = slotOf(widthPx, heightPx, cornerPx, blurK, darkB)
    val cached = effects[idx] ?: return null
    if (
      w[idx] == widthPx &&
      h[idx] == heightPx &&
      corner[idx] == cornerPx &&
      blurKey[idx] == blurK &&
      phaseQ[idx] == pQ &&
      inertiaQ[idx] == iQ &&
      velocityQ[idx] == vQ &&
      energyQ[idx] == eQ &&
      darkBit[idx] == darkB &&
      tiltXQ[idx] == txQ &&
      tiltYQ[idx] == tyQ &&
      frostQ[idx] == fQ
    ) {
      return cached
    }
    return null
  }

  fun put(
    widthPx: Float,
    heightPx: Float,
    cornerPx: Float,
    blurK: Int,
    pQ: Int,
    iQ: Int,
    vQ: Int,
    eQ: Int,
    darkB: Int,
    txQ: Int,
    tyQ: Int,
    fQ: Int,
    effect: RenderEffect
  ) {
    val idx = slotOf(widthPx, heightPx, cornerPx, blurK, darkB)
    w[idx] = widthPx
    h[idx] = heightPx
    corner[idx] = cornerPx
    blurKey[idx] = blurK
    phaseQ[idx] = pQ
    inertiaQ[idx] = iQ
    velocityQ[idx] = vQ
    energyQ[idx] = eQ
    darkBit[idx] = darkB
    tiltXQ[idx] = txQ
    tiltYQ[idx] = tyQ
    frostQ[idx] = fQ
    effects[idx] = effect
  }

  fun clear() {
    for (i in 0 until size) {
      phaseQ[i] = Int.MIN_VALUE
      effects[i] = null
    }
  }
}

/**
 * Геометрически-индексированный кэш готовых Ultra Rim RenderEffect (16 слотов, 0 аллокаций и 0 боксинга).
 */
private class UltraRimEffectCache {
  private val mask = 15
  private val size = 16

  private val totalW = FloatArray(size)
  private val totalH = FloatArray(size)
  private val cardW = FloatArray(size)
  private val cardH = FloatArray(size)
  private val bleedX = FloatArray(size)
  private val bleedY = FloatArray(size)
  private val corner = FloatArray(size)
  private val rimW = FloatArray(size)
  private val phaseQ = IntArray(size) { Int.MIN_VALUE }
  private val inertiaQ = IntArray(size)
  private val energyQ = IntArray(size)
  private val rgbPacked = IntArray(size)
  private val darkBit = IntArray(size)
  private val tiltXQ = IntArray(size)
  private val tiltYQ = IntArray(size)
  private val frostQ = IntArray(size)
  private val effects = arrayOfNulls<RenderEffect>(size)

  private fun slotOf(tW: Float, tH: Float, cW: Float, cH: Float, cornerPx: Float, darkB: Int): Int {
    var hash = tW.toBits() * 31 + tH.toBits()
    hash = hash * 31 + cW.toBits()
    hash = hash * 31 + cH.toBits()
    hash = hash * 31 + cornerPx.toBits() + darkB
    return (hash xor (hash ushr 16)) and mask
  }

  fun get(
    tW: Float,
    tH: Float,
    cW: Float,
    cH: Float,
    bX: Float,
    bY: Float,
    cornerPx: Float,
    rimPx: Float,
    pQ: Int,
    iQ: Int,
    eQ: Int,
    rgb: Int,
    darkB: Int,
    txQ: Int,
    tyQ: Int,
    fQ: Int
  ): RenderEffect? {
    val idx = slotOf(tW, tH, cW, cH, cornerPx, darkB)
    val cached = effects[idx] ?: return null
    if (
      totalW[idx] == tW &&
      totalH[idx] == tH &&
      cardW[idx] == cW &&
      cardH[idx] == cH &&
      bleedX[idx] == bX &&
      bleedY[idx] == bY &&
      corner[idx] == cornerPx &&
      rimW[idx] == rimPx &&
      phaseQ[idx] == pQ &&
      inertiaQ[idx] == iQ &&
      energyQ[idx] == eQ &&
      rgbPacked[idx] == rgb &&
      darkBit[idx] == darkB &&
      tiltXQ[idx] == txQ &&
      tiltYQ[idx] == tyQ &&
      frostQ[idx] == fQ
    ) {
      return cached
    }
    return null
  }

  fun put(
    tW: Float,
    tH: Float,
    cW: Float,
    cH: Float,
    bX: Float,
    bY: Float,
    cornerPx: Float,
    rimPx: Float,
    pQ: Int,
    iQ: Int,
    eQ: Int,
    rgb: Int,
    darkB: Int,
    txQ: Int,
    tyQ: Int,
    fQ: Int,
    effect: RenderEffect
  ) {
    val idx = slotOf(tW, tH, cW, cH, cornerPx, darkB)
    totalW[idx] = tW
    totalH[idx] = tH
    cardW[idx] = cW
    cardH[idx] = cH
    bleedX[idx] = bX
    bleedY[idx] = bY
    corner[idx] = cornerPx
    rimW[idx] = rimPx
    phaseQ[idx] = pQ
    inertiaQ[idx] = iQ
    energyQ[idx] = eQ
    rgbPacked[idx] = rgb
    darkBit[idx] = darkB
    tiltXQ[idx] = txQ
    tiltYQ[idx] = tyQ
    frostQ[idx] = fQ
    effects[idx] = effect
  }

  fun clear() {
    for (i in 0 until size) {
      phaseQ[i] = Int.MIN_VALUE
      effects[i] = null
    }
  }
}

/**
 * Единый пул скомпилированных AGSL-шейдеров + lock-free кэш blur RenderEffect (0 боксинга)
 * + общий геометрический кэш готовых Ultra RenderEffect.
 */
object LiquidShaderPool {
  @Volatile private var stdFluidShader: RuntimeShader? = null
  @Volatile private var stdFluidAttempted = false
  @Volatile private var stdRimShader: RuntimeShader? = null
  @Volatile private var stdRimAttempted = false

  @Volatile private var ultraFluidShader: RuntimeShader? = null
  @Volatile private var ultraRimShader: RuntimeShader? = null
  @Volatile private var ultraActive = false

  // Lock-free кэш blur-эффектов с шагом 0.5 px (индексы 3..128 -> радиус 1.5..64.0 px)
  private val blurCache = AtomicReferenceArray<AndroidRenderEffect?>(129)
  private val ultraFluidEffectCache = UltraFluidEffectCache()
  private val ultraRimEffectCache = UltraRimEffectCache()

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
    get() = ultraActive || ultraFluidShader != null || ultraRimShader != null

  private fun markUltraActive() {
    if (!ultraActive) {
      ultraActive = true
      LiquidTiltTracker.setEnabled(true)
    }
  }

  fun releaseUltra() {
    ultraActive = false
    ultraFluidShader = null
    ultraRimShader = null
    ultraFluidEffectCache.clear()
    ultraRimEffectCache.clear()
    LiquidTiltTracker.setEnabled(false)
  }

  fun blurKeyFor(radiusPx: Float): Int =
    (radiusPx.coerceIn(1.5f, 64f) * 2f).roundToInt().coerceIn(3, 128)

  @RequiresApi(Build.VERSION_CODES.S)
  fun getCachedBlurByKey(key: Int): AndroidRenderEffect {
    val clampedKey = key.coerceIn(3, 128)
    blurCache.get(clampedKey)?.let { return it }
    val r = clampedKey * 0.5f
    val created = AndroidRenderEffect.createBlurEffect(r, r, Shader.TileMode.MIRROR)
    return if (blurCache.compareAndSet(clampedKey, null, created)) {
      created
    } else {
      blurCache.get(clampedKey) ?: created
    }
  }

  @RequiresApi(Build.VERSION_CODES.S)
  fun getCachedBlur(radiusPx: Float): AndroidRenderEffect =
    getCachedBlurByKey(blurKeyFor(radiusPx))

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
    markUltraActive()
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
    markUltraActive()
    ultraRimShader?.let { return it }
    return synchronized(this) {
      ultraRimShader ?: try {
        RuntimeShader(agslSource).also { ultraRimShader = it }
      } catch (_: Throwable) {
        null
      }
    }
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  fun getOrBuildUltraFluidEffect(
    widthPx: Float,
    heightPx: Float,
    cornerRadiusPx: Float,
    blurKey: Int,
    flowPhase: Float,
    inertia: Float,
    velocity: Float,
    energy: Float,
    isDark: Float,
    tx: Float,
    ty: Float,
    frost: Float,
    phaseQ: Int,
    inertiaQ: Int,
    velocityQ: Int,
    energyQ: Int,
    tiltXQ: Int,
    tiltYQ: Int,
    frostQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    ultraFluidEffectCache.get(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ
    )?.let { return it }

    val ultra = getUltraFluidShader(true, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_AGSL) ?: return null
    val blurEffect = getCachedBlurByKey(blurKey)
    val built = try {
      // Всего 3 JNI-вызова: все векторы света, 3D-оптика и иней считаются напрямую на GPU
      ultra.setFloatUniform("uGeom", widthPx, heightPx, cornerRadiusPx, isDark)
      ultra.setFloatUniform("uFluid", flowPhase, inertia, velocity, energy)
      ultra.setFloatUniform("uTilt", tx, ty, frost)

      val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content")
      AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
    } catch (_: Throwable) {
      blurEffect.asComposeRenderEffect()
    }

    ultraFluidEffectCache.put(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ,
      built
    )
    return built
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  fun getOrBuildUltraRimEffect(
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
    tx: Float,
    ty: Float,
    frost: Float,
    phaseQ: Int,
    inertiaQ: Int,
    energyQ: Int,
    tiltXQ: Int,
    tiltYQ: Int,
    frostQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    val rgbPacked = ((primaryR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
      ((primaryG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
      (primaryB * 255f).roundToInt().coerceIn(0, 255)

    ultraRimEffectCache.get(
      totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
      bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
      phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, tiltXQ, tiltYQ, frostQ
    )?.let { return it }

    val ultra = getUltraRimShader(true, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_AGSL) ?: return null
    val built = try {
      // 5 упакованных JNI-вызовов: свет, нормали и ледяной узор считаются только на GPU
      ultra.setFloatUniform("uBounds", totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      ultra.setFloatUniform("uShape", bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      ultra.setFloatUniform("uFluid", flowPhase, inertia, energy, isDark)
      ultra.setFloatUniform("uPrimary", primaryR, primaryG, primaryB)
      ultra.setFloatUniform("uTilt", tx, ty, frost)
      AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content").asComposeRenderEffect()
    } catch (_: Throwable) {
      null
    }

    if (built != null) {
      ultraRimEffectCache.put(
        totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
        bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
        phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, tiltXQ, tiltYQ, frostQ,
        built
      )
    }
    return built
  }

  /**
   * Безопасный фоновый прогрев парсинга AGSL и lock-free кэша blur без второго HardwareRenderer.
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
      getCachedBlur(3f)
      getCachedBlur(4f)
      getCachedBlur(6f)
      getCachedBlur(8.5f)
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
  // Локальный 1-слотовый быстрый кэш (поверх общего 16-слотового пула в LiquidShaderPool)
  private var lastEffect: RenderEffect? = null
  private var lastW = -1f
  private var lastH = -1f
  private var lastBlurKey = -1
  private var lastCorner = -1f
  private var lastPhaseQ = Int.MIN_VALUE
  private var lastInertiaQ = Int.MIN_VALUE
  private var lastVelocityQ = Int.MIN_VALUE
  private var lastEnergyQ = Int.MIN_VALUE
  private var lastDark = -1f
  private var lastUltra = false
  private var lastTiltXQ = Int.MIN_VALUE
  private var lastTiltYQ = Int.MIN_VALUE
  private var lastFrostQ = Int.MIN_VALUE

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
    val frost = FrozenHolidayConfig.effectiveFrostLevel

    val effectiveRadius = (if (ultraMode) blurRadiusPx * 0.63f else blurRadiusPx).coerceAtLeast(1.5f)
    val blurKey = LiquidShaderPool.blurKeyFor(effectiveRadius)

    val phaseScale = if (ultraMode) 128f else 64f
    val phaseQ = (flowPhase * phaseScale).roundToInt()
    val inertiaQ = (inertia * 128f).roundToInt()
    val velocityQ = (velocity * 128f).roundToInt()
    val energyQ = (energy * 128f).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()
    val frostQ = (frost * 64f).roundToInt()

    if (
      lastEffect != null &&
      lastW == widthPx &&
      lastH == heightPx &&
      lastBlurKey == blurKey &&
      lastCorner == cornerRadiusPx &&
      lastPhaseQ == phaseQ &&
      lastInertiaQ == inertiaQ &&
      lastVelocityQ == velocityQ &&
      lastEnergyQ == energyQ &&
      lastDark == isDark &&
      lastUltra == ultraMode &&
      lastTiltXQ == tiltXQ &&
      lastTiltYQ == tiltYQ &&
      lastFrostQ == frostQ
    ) {
      return lastEffect
    }

    val built: RenderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      if (ultraMode) {
        LiquidShaderPool.getOrBuildUltraFluidEffect(
          widthPx = widthPx,
          heightPx = heightPx,
          cornerRadiusPx = cornerRadiusPx,
          blurKey = blurKey,
          flowPhase = flowPhase,
          inertia = inertia,
          velocity = velocity,
          energy = energy,
          isDark = isDark,
          tx = tx,
          ty = ty,
          frost = frost,
          phaseQ = phaseQ,
          inertiaQ = inertiaQ,
          velocityQ = velocityQ,
          energyQ = energyQ,
          tiltXQ = tiltXQ,
          tiltYQ = tiltYQ,
          frostQ = frostQ
        ) ?: LiquidShaderPool.getCachedBlurByKey(blurKey).asComposeRenderEffect()
      } else {
        val blurEffect = LiquidShaderPool.getCachedBlurByKey(blurKey)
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
            fluid.setFloatUniform("frost", frost)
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
      LiquidShaderPool.getCachedBlurByKey(blurKey).asComposeRenderEffect()
    }

    lastW = widthPx
    lastH = heightPx
    lastBlurKey = blurKey
    lastCorner = cornerRadiusPx
    lastPhaseQ = phaseQ
    lastInertiaQ = inertiaQ
    lastVelocityQ = velocityQ
    lastEnergyQ = energyQ
    lastDark = isDark
    lastUltra = ultraMode
    lastTiltXQ = tiltXQ
    lastTiltYQ = tiltYQ
    lastFrostQ = frostQ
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
      uniform float frost;

      float2 evalFrostPattern(float2 coord) {
        float2 p = coord * 0.085;
        float w1 = sin(p.x + cos(p.y * 1.15));
        float w2 = sin(p.x * 0.5 + p.y * 0.866025 + cos(p.x * 0.866025 - p.y * 0.5));
        float w3 = sin(-p.x * 0.5 + p.y * 0.866025 + sin(p.x * 0.866025 + p.y * 0.5));
        float macro = (abs(w1) + abs(w2) + abs(w3)) * 0.3333;

        float2 qf = coord * 0.24 + float2(w2, w3) * 1.35;
        float f1 = abs(sin(qf.x * 1.1 + qf.y * 0.65));
        float f2 = abs(cos(qf.x * 0.55 - qf.y * 1.25));
        float f3 = abs(sin(qf.x * 0.85 - qf.y * 0.85 + w1));
        float crystal = 1.0 - min(min(f1, f2), f3);
        return float2(clamp(macro * 0.55 + crystal * 0.62, 0.0, 1.0), (f1 - f2) * 0.5);
      }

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

        float frostMask = 0.0;
        float frostVein = 0.0;
        if (frost > 0.001) {
          float frostReach = mix(18.0, 58.0, frost);
          float edgeProx = clamp(1.0 + dC / frostReach, 0.0, 1.0);
          float cornerBoost = (q.x > 0.0 && q.y > 0.0) ? 0.24 : 0.0;
          float2 fp = evalFrostPattern(fragCoord);
          frostMask = smoothstep(0.62 - frost * 0.36, 0.94, edgeProx + fp.x * 0.44 + cornerBoost)
                    * smoothstep(0.0, 0.12, edgeProx);
          frostVein = smoothstep(0.58, 0.95, fp.x) * frostMask;
          grad += float2(fp.y, fp.x - 0.5) * (0.045 * frostMask * (0.55 + 0.45 * frost));
        }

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

        if (frost > 0.001) {
          half fm = half(frostMask);
          half fv = half(frostVein);
          half fLvl = half(frost);
          half3 iceCol = mix(half3(0.88, 0.95, 1.0), half3(0.66, 0.84, 0.98), darkH);
          half3 crystalCol = mix(half3(0.97, 0.99, 1.0), half3(0.86, 0.95, 1.0), darkH);
          half globalChill = fLvl * mix(half(0.06), half(0.09), darkH);
          color = mix(color, iceCol, globalChill + fm * mix(half(0.42), half(0.36), darkH));
          color += crystalCol * (fv * (half(0.28) + specSharp * half(0.45) + specBroad * half(0.18)));
        }

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """

   // =====================================================================
    // LIQUID CAPSULE ULTRA — 100% GPU: 3-ОКТАВНАЯ ВЯЗКАЯ ЖИДКОСТЬ + СНЕЛЛИУС
    //                        + 3D-ЛИНЗА + 7-ПОЛОСНАЯ ПРИЗМА + FROZEN ULTRA (ПАРАЛЛАКС + TILT-BLOOM)
    // =====================================================================
    internal const val LIQUID_CAPSULE_ULTRA_AGSL = """
      uniform shader content;
      uniform float4 uGeom;  // (widthPx, heightPx, cornerRadiusPx, isDark)
      uniform float4 uFluid; // (flowPhase, inertia, velocity, energy)
      uniform float3 uTilt;  // (tiltX, tiltY, frost)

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

      // Высокодетализированный дендритный узор льда (гексагональная решётка + острые кристаллы + нормаль граней)
      // Возвращает float4(плотность_узора, facetGradX, facetGradY, острый_гребень_кристалла)
      float4 evalUltraFrost(float2 coord) {
        float2 p = coord * 0.072;
        float4 h = sin(float4(
          p.x + cos(p.y * 1.18),
          p.x * 0.5 + p.y * 0.866025 + cos(p.x * 0.866025 - p.y * 0.5),
          -p.x * 0.5 + p.y * 0.866025 + sin(p.x * 0.866025 + p.y * 0.5),
          (p.x - p.y) * 0.75 + sin((p.x + p.y) * 0.65)
        ));
        float macro = (abs(h.x) + abs(h.y) + abs(h.z)) * 0.3333;

        // Вторая октава: ветвистые морозные «папоротники»
        float2 qf = coord * 0.21 + float2(h.y - h.w * 0.5, h.z + h.x * 0.5) * 1.65;
        float4 c = sin(float4(
          qf.x * 1.12 + qf.y * 0.64,
          qf.x * 0.56 - qf.y * 1.24 + 1.5707963,
          qf.x * 0.88 - qf.y * 0.88 + h.x,
          qf.x * 1.45 + qf.y * 1.32 - h.w
        ));
        float f1 = abs(c.x);
        float f2 = abs(c.y);
        float f3 = abs(c.z);
        float dendrite = 1.0 - min(min(f1, f2), f3);

        // Третья октава: тонкие ледяные иглы и микрограни для преломления и искр
        float2 mf = coord * 0.54 + float2(c.z, c.w) * 0.95;
        float m1 = abs(sin(mf.x * 1.15 - mf.y * 0.72));
        float m2 = abs(cos(mf.x * 0.68 + mf.y * 1.28));
        float microNeedle = 1.0 - min(m1, m2);

        float ridge = clamp(dendrite * 0.68 + microNeedle * 0.44, 0.0, 1.0);
        float density = clamp(macro * 0.40 + dendrite * 0.46 + microNeedle * 0.28, 0.0, 1.0);
        float2 facetGrad = float2((f1 - f2) + (m1 - m2) * 0.55, (f3 - f1) + (m2 - c.w * 0.5) * 0.55);
        return float4(density, facetGrad.x, facetGrad.y, ridge);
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
        float w1x = uvX + (sinY1 + cosX1) * warpAmp;
        float w1y = uvY + (cosX2 + sinY2) * warpAmp;
        float w2x = w1x * 2.25 + pW2.x;
        float w2y = w1y * 2.25 + pW2.y;

        float4 waves = sin(float4(
          w1x * 1.38 + w1y * 0.82 + p34,
          w1x * 0.90 - w1y * 1.54 - p28 + 1.5707963,
          w2x * 1.20 - w2y * 0.95,
          w2x * 0.80 + w2y * 1.40 + 1.5707963
        ));
        float oct1 = waves.x * 0.56 + waves.y * 0.44;
        float oct2 = (waves.z + waves.w) * 0.30;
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
        float2 resolution = uGeom.xy;
        float cornerRadius = uGeom.z;
        float isDark = uGeom.w;

        float flowPhase = uFluid.x;
        float inertia = uFluid.y;
        float velocity = uFluid.z;
        float energy = uFluid.w;
        float2 tilt = uTilt.xy;
        float frost = uTilt.z;

        // Расчёт полувекторов света полностью на GPU
        float3 l1 = normalize(float3(-0.36 + tilt.x * 0.85, -0.68 + inertia * 0.28 + tilt.y * 0.72, 0.78));
        float3 halfVec1 = normalize(l1 + float3(0.0, 0.0, 1.0));
        float3 l2 = normalize(float3(0.48 - tilt.x * 0.72, 0.70 - inertia * 0.24 - tilt.y * 0.62, 0.64));
        float3 halfVec2 = normalize(l2 + float3(0.0, 0.0, 1.0));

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

        float3 uvX3 = float3(xC, xL, xR) * 0.018 + tiltXOff;
        float3 cosX1 = cos(uvX3 * 1.25 - p32);
        float3 cosX2 = cos(uvX3 * 1.45 - p38);

        float3 w3x3 = float3(xC, xL, xR) * 0.055 + pW3x;
        float normXC = p.x * invHalfX;
        float normXL = (p.x - stepPx) * invHalfX;
        float normXR = (p.x + stepPx) * invHalfX;

        float yC = fragCoord.y;
        float yU = yC - stepPx;
        float yD = yC + stepPx;

        float3 uvY3 = float3(yC, yU, yD) * invYScale + tiltYOff;
        float3 sinY1 = sin(uvY3 * 1.55 + p45);
        float3 sinY2 = sin(uvY3 * 1.18 + p28);
        float3 cosW3y3 = cos((float3(yC, yU, yD) * 0.055 + pW3y) * 1.15);

        float3 normY3 = float3(p.y, p.y - stepPx, p.y + stepPx) * invHalfY;
        float3 sw3 = sin(normY3 * 2.9 - inertiaWave) * waveAmp;

        float hC = evalUltra(profC, uvX3.x, uvY3.x, cosX1.x, cosX2.x, sinY1.x, sinY2.x, w3x3.x, cosW3y3.x, normXC, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hL = evalUltra(profL, uvX3.y, uvY3.x, cosX1.y, cosX2.y, sinY1.x, sinY2.x, w3x3.y, cosW3y3.x, normXL, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hR = evalUltra(profR, uvX3.z, uvY3.x, cosX1.z, cosX2.z, sinY1.x, sinY2.x, w3x3.z, cosW3y3.x, normXR, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hU = evalUltra(profU, uvX3.x, uvY3.y, cosX1.x, cosX2.x, sinY1.y, sinY2.y, w3x3.x, cosW3y3.y, normXC, normY3.y, sw3.y, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hD = evalUltra(profD, uvX3.x, uvY3.z, cosX1.x, cosX2.x, sinY1.z, sinY2.z, w3x3.x, cosW3y3.z, normXC, normY3.z, sw3.z, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);

        float edgeMask = 1.0 - smoothstep(-44.0, -2.0, d);
        float edgeRim = 1.0 - edgeMask;

        // Лёгкая 3D-кривизна линзы внутри элемента
        float2 inner3D = float2(normXC, normY3.x) * (0.24 * (0.45 + 0.55 * edgeMask));
        float innerDomeZ = max(0.0, 1.0 - 0.35 * (normXC * normXC + normY3.x * normY3.x));

        float2 grad = float2(hR - hL, hD - hU) * (1.0 / 3.5);

        // Двухслойный ледяной узор с параллаксом и преломлением граней кристаллов (Frozen Ultra)
        float frostMask = 0.0;
        float frostDeepMask = 0.0;
        float frostVein = 0.0;
        float2 frostFacetGrad = float2(0.0);
        if (frost > 0.001) {
          float2 qCorner = abs(p) - halfSize + r;
          float frostReach = mix(24.0, 74.0, frost);
          float edgeProx = clamp(1.0 + d / frostReach, 0.0, 1.0);
          float cornerBoost = (qCorner.x > 0.0 && qCorner.y > 0.0) ? 0.28 : 0.0;

          // Слой 1: верхняя кристаллическая корка (слабый параллакс)
          float4 fTop = evalUltraFrost(fragCoord + tilt * 3.5);
          // Слой 2: глубокий подповерхностный лёд (сильный параллакс по гироскопу и углу взгляда)
          float2 deepParallax = tilt * 17.5 + float2(normXC, normY3.x) * 10.5;
          float4 fDeep = evalUltraFrost(fragCoord * 0.88 + deepParallax);

          float thresh = 0.58 - frost * 0.36;
          float edgeFade = smoothstep(0.0, 0.11, edgeProx);
          frostMask = smoothstep(thresh, 0.92, edgeProx + fTop.x * 0.48 + cornerBoost) * edgeFade;
          frostDeepMask = smoothstep(thresh + 0.06, 0.95, edgeProx + fDeep.x * 0.44 + cornerBoost * 0.85) * edgeFade;
          frostVein = smoothstep(0.50, 0.92, fTop.w) * frostMask;

          // Смешиваем градиенты верхнего и глубинного слоёв льда в нормаль — закон Снеллиуса преломляет фон через кристаллы
          frostFacetGrad = fTop.yz * (0.72 * frostMask) + fDeep.yz * (0.34 * frostDeepMask);
          grad += frostFacetGrad * (0.044 * (0.55 + 0.45 * frost));
        }

        float3 N = normalize(float3(-grad.x * 32.0 + inner3D.x, -grad.y * 32.0 + inner3D.y, 1.0));

        // Точный закон Снеллиуса для I = (0,0,-1), eta = 1/1.54
        float cosT = sqrt(max(1.0 - 0.42165626 * max(1.0 - N.z * N.z, 0.0), 0.0001));
        float snellK = 0.64935065 * N.z - cosT;
        float2 Txy = snellK * N.xy;
        float negTz = 0.64935065 - snellK * N.z;

        float slabDepth = 34.0 + 28.0 * edgeRim + 8.0 * innerDomeZ + 16.0 * clamp(hC * 0.5, 0.0, 1.2) + energy * 24.0;
        float2 refractShift = (Txy / max(negTz, 0.24)) * slabDepth + tilt * (8.0 * edgeRim + 4.0 * innerDomeZ + 2.0);
        if (frost > 0.001) {
          // Дополнительное микропреломление фона сквозь грани ледяных жилок
          refractShift += frostFacetGrad * (7.5 * (0.45 + 0.55 * frost));
        }

        float slope = length(N.xy);
        float2 dispDir = N.xy / max(slope, 0.001);
        float clampedSlope = clamp(slope, 0.0, 1.0);
        float prismStrength = sqrt(clampedSlope * sqrt(max(clampedSlope, 0.0001)));
        float dispPx = prismStrength * (6.8 + energy * 6.2) * (0.42 + 1.38 * edgeRim);
        if (frost > 0.001) {
          // Усиленная призматическая дисперсия света в гранях льда
          dispPx += (frostVein * 2.5 + frostDeepMask * 0.85) * (0.45 + 0.55 * frost);
        }

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

        // 3-уровневая адаптивная призма (1 / 3 / 7 полос)
        half3 s0, s2, s3, s4, s6, spectral;
        if (dispPx < 0.22) {
          s3 = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
          s0 = s3; s2 = s3; s4 = s3; s6 = s3;
          spectral = s3;
        } else if (dispPx < 1.15) {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,            float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis, float2(0.0), maxCoord)).rgb;
          s2 = mix(s3, s0, half(0.35));
          s4 = mix(s3, s6, half(0.35));
          spectral = half3(
            s0.r * half(0.70) + s3.r * half(0.30),
            s0.g * half(0.18) + s3.g * half(0.64) + s6.g * half(0.18),
            s3.b * half(0.30) + s6.b * half(0.70)
          );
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

        // Освещение, Френель, блики и каустики в FP16 без pow()
        float Ry = 2.0 * N.z * N.y;
        float ndotv = clamp(N.z, 0.0, 1.0);
        float omvF = max(1.0 - ndotv, 0.0001);
        float omv2 = omvF * omvF;
        half fresnel = half(0.06 + 0.94 * mix(omv2 * sqrt(omvF), omv2 * omvF, 0.6));

        half envPitch = half(clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0));
        half envHorizon = half(exp2(-abs(Ry + tilt.y * 0.55) * 7.213475));
        half3 skyCol = mix(half3(0.32, 0.52, 0.76), half3(1.0, 0.99, 0.97), envPitch);
        half3 envColor = skyCol + half3(0.96, 0.99, 1.0) * (envHorizon * half(0.42));

        half h1 = half(max(0.0, dot(N, halfVec1)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specPinpoint = (h1_16 * h1_16) * h1_16 * h1_4 * h1_2;
        half specMid = h1_8 * h1_2 * h1;

        half h2 = half(max(0.0, dot(N, halfVec2)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specBack = (h2_8 * h2_8) * h2_4;

        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 6.5 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 6.5 + tilt.y * 2.6);
        half cn = half(max(0.0, 0.5 + 0.5 * cw1 * cw2));
        half cn2 = cn * cn;
        half causticNet = cn2 * cn * mix(half(1.0), cn, half(0.2));
        half caustic = half(clamp(-laplacian * 4.2 + float(causticNet) * 0.48, 0.0, 1.0) * (0.55 + energy * 0.85));

        half innerRimGlow = half(smoothstep(-14.0, -1.8, d) * (1.0 - smoothstep(-1.8, 0.6, d)));
        half outerSpecularEdge = half(smoothstep(-4.5, -0.4, d) * (1.0 - smoothstep(-0.4, 0.6, d)));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.8 + tilt.x * 2.4 + (p.x - p.y) * 0.004);

        half darkH = half(isDark);
        half reflScale = mix(half(0.344), half(0.258), darkH);
        half specScale = mix(half(0.582), half(0.504), darkH);
        half causticScale = mix(half(0.172), half(0.135), darkH);
        half iridScale = mix(half(0.110), half(0.092), darkH);

        half3 color = refracted;
        color += bloomAvg * (bloomMask * mix(half(0.192), half(0.144), darkH));
        color = mix(color, envColor, fresnel * reflScale);
        color += irid * ((fresnel * half(0.7) + innerRimGlow * half(0.9)) * iridScale);
        color += half3(1.0, 0.99, 0.97) * (specPinpoint * specScale + specMid * half(0.098));
        color += half3(0.76, 0.92, 1.0) * (specBack * specScale * half(0.62) + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.21)) * (outerSpecularEdge * mix(half(0.356), half(0.270), darkH));

        // Frozen Holiday Ultra: 2-слойный параллакс-лёд + кристаллическое преломление + tilt-reactive bloom
        if (frost > 0.001) {
          half fm = half(frostMask);
          half fdm = half(frostDeepMask);
          half fv = half(frostVein);
          half fLvl = half(frost);

          // Нормаль граней льда для острых искр и мягкого bloom при наклоне
          float3 iceN = normalize(float3(
            N.x + frostFacetGrad.x * 1.45,
            N.y + frostFacetGrad.y * 1.45,
            max(N.z, 0.22)
          ));
          half ih1 = half(max(0.0, dot(iceN, halfVec1)));
          half ih2 = ih1 * ih1;
          half ih4 = ih2 * ih2;
          half ih8 = ih4 * ih4;
          half ih16 = ih8 * ih8;

          half ib1 = half(max(0.0, dot(iceN, halfVec2)));
          half ib2 = ib1 * ib1;
          half ib4 = ib2 * ib2;
          half ib8 = ib4 * ib4;

          float tiltMag = clamp(length(tilt), 0.0, 1.35);
          float sweepCoord = normXC * tilt.x + normY3.x * tilt.y;
          half tiltSweep = half(exp2(-abs(sweepCoord - 0.14) * 3.8) * clamp(tiltMag * 1.25, 0.0, 1.0));
          half tiltBoost = half(0.55) + half(tiltMag) * half(0.75);

          half3 deepIceCol = mix(half3(0.76, 0.90, 0.99), half3(0.44, 0.68, 0.92), darkH);
          half3 topIceCol = mix(half3(0.90, 0.96, 1.0), half3(0.68, 0.87, 1.0), darkH);
          half3 crystalCol = mix(half3(0.98, 0.995, 1.0), half3(0.90, 0.97, 1.0), darkH);
          half3 bloomCol = mix(half3(0.84, 0.95, 1.0), half3(0.78, 0.93, 1.0), darkH);

          // Подповерхностный параллакс-слой -> верхняя корка -> острые жилки
          half globalChill = fLvl * mix(half(0.06), half(0.09), darkH);
          color = mix(color, deepIceCol, globalChill + fdm * mix(half(0.26), half(0.24), darkH));
          color = mix(color, topIceCol, fm * mix(half(0.36), half(0.32), darkH));

          // Острые преломляющие искры на кристаллах + широкое bloom-свечение от наклона телефона
          half crystalGlint = (ih16 * half(0.95) + ib8 * half(0.48)) * tiltBoost;
          half tiltBloom = (ih4 * half(0.26) + tiltSweep * half(0.58) + bloomMask * half(0.24)) * (fv + fdm * half(0.45));

          color += crystalCol * (fv * (half(0.28) + specPinpoint * half(0.45) + crystalGlint * half(0.85)));
          color += (bloomCol + bloomAvg * half(0.35)) * (tiltBloom * mix(half(0.48), half(0.42), darkH));
          color += irid * ((fv * half(0.18) + tiltSweep * fm * half(0.16)) * tiltBoost);
        }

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
  private var lastFrostQ = Int.MIN_VALUE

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
    val frost = FrozenHolidayConfig.effectiveFrostLevel

    val phaseScale = if (ultraMode) 128f else 64f
    val phaseQ = (flowPhase * phaseScale).roundToInt()
    val inertiaQ = (inertia * 128f).roundToInt()
    val energyQ = (energy * 128f).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()
    val frostQ = (frost * 64f).roundToInt()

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
      lastTiltYQ == tiltYQ &&
      lastFrostQ == frostQ
    ) {
      return lastEffect
    }

    val built: RenderEffect? = if (ultraMode) {
      LiquidShaderPool.getOrBuildUltraRimEffect(
        totalWidthPx = totalWidthPx,
        totalHeightPx = totalHeightPx,
        cardWidthPx = cardWidthPx,
        cardHeightPx = cardHeightPx,
        bleedXPx = bleedXPx,
        bleedYPx = bleedYPx,
        cornerRadiusPx = cornerRadiusPx,
        rimWidthPx = rimWidthPx,
        flowPhase = flowPhase,
        inertia = inertia,
        energy = energy,
        primaryR = primaryR,
        primaryG = primaryG,
        primaryB = primaryB,
        isDark = isDark,
        tx = tx,
        ty = ty,
        frost = frost,
        phaseQ = phaseQ,
        inertiaQ = inertiaQ,
        energyQ = energyQ,
        tiltXQ = tiltXQ,
        tiltYQ = tiltYQ,
        frostQ = frostQ
      )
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
          shader.setFloatUniform("frost", frost)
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
    lastFrostQ = frostQ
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
      uniform float frost;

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

        if (frost > 0.001) {
          float2 fp = fragCoord * 0.14;
          float c1 = abs(sin(fp.x + cos(fp.y * 1.2)));
          float c2 = abs(sin(fp.x * 0.5 + fp.y * 0.866 - sin(fp.x * 0.866 - fp.y * 0.5)));
          half iceGrain = half(clamp(1.0 - min(c1, c2), 0.0, 1.0));
          half fLvl = half(frost);
          half3 rimIce = mix(half3(0.90, 0.96, 1.0), half3(0.72, 0.88, 1.0), darkH);
          finalRgb = mix(finalRgb, rimIce, fLvl * (half(0.24) + iceGrain * half(0.34)));
          finalRgb += half3(0.95, 0.99, 1.0) * (hairline * iceGrain * fLvl * half(0.42));
          finalAlpha = clamp(finalAlpha + rimMaskH * iceGrain * fLvl * half(0.16), half(0.0), half(0.96));
        }

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * finalAlpha, finalAlpha);
      }
    """

    // =====================================================================
    // LIQUID CAPSULE ULTRA RIM — 100% GPU: ШИРОКАЯ ФАСКА + ПРИЗМА + TILT + FROZEN (FP16)
    // =====================================================================
    internal const val LIQUID_CAPSULE_ULTRA_RIM_AGSL = """
      uniform shader content;
      uniform float4 uBounds;  // (totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      uniform float4 uShape;   // (bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      uniform float4 uFluid;   // (flowPhase, inertia, energy, isDark)
      uniform float3 uPrimary; // (primaryR, primaryG, primaryB)
      uniform float3 uTilt;    // (tiltX, tiltY, frost)

      half3 sampleSafe(float2 coord, float2 maxCoord, half3 fallbackCol) {
        half4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        half3 unpremul = s.rgb / max(s.a, half(0.001));
        return mix(fallbackCol, unpremul, s.a);
      }

      half4 main(float2 fragCoord) {
        float2 resolution = uBounds.xy;
        float2 cardSize = uBounds.zw;
        float2 bleed = uShape.xy;
        float cornerRadius = uShape.z;
        float rimWidth = uShape.w;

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

        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float d = min(max(q.x, q.y), 0.0) + lenQ - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-ultraRimWidth, -ultraRimWidth * 0.05, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return half4(0.0);
        }

        float flowPhase = uFluid.x;
        float inertia = uFluid.y;
        float energy = uFluid.z;
        float isDark = uFluid.w;
        float2 tilt = uTilt.xy;
        float frost = uTilt.z;

        // Векторы света считаются на GPU только для активных пикселей ободка
        float3 l1 = normalize(float3(-0.34 + tilt.x * 0.85, -0.74 + inertia * 0.30 + tilt.y * 0.72, 0.80));
        float3 halfVec1 = normalize(l1 + float3(0.0, 0.0, 1.0));
        float3 l2 = normalize(float3(0.38 - tilt.x * 0.72, 0.76 - inertia * 0.25 - tilt.y * 0.62, 0.68));
        float3 halfVec2 = normalize(l2 + float3(0.0, 0.0, 1.0));

        float2 sgn = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
        float2 edgeN;
        if (q.x > 0.0 && q.y > 0.0) {
          edgeN = (sgn * q) / max(lenQ, 0.0001);
        } else if (q.x > q.y) {
          edgeN = float2(sgn.x, 0.0);
        } else {
          edgeN = float2(0.0, sgn.y);
        }
        float2 tang = float2(-edgeN.y, edgeN.x);

        float rimT = clamp(1.0 + d / max(ultraRimWidth, 1.0), 0.0, 1.0);

        float4 rimWaves = sin(float4(
          fragCoord.x * 0.046 + flowPhase * 1.05 + tilt.x * 2.4,
          fragCoord.y * 0.038 - flowPhase * 0.78 + tilt.y * 2.1 + 1.5707963,
          fragCoord.x * 0.030 - fragCoord.y * 0.036 + flowPhase * 0.70 + 1.5707963,
          fragCoord.x * 0.085 + fragCoord.y * 0.068 - flowPhase * 1.35
        ));
        float w1 = rimWaves.x * rimWaves.y;
        float w2 = rimWaves.z;
        float w3 = rimWaves.w * 0.45;
        float2 viscousWarp = float2(
          (w1 + w3 * 0.5) * (4.0 + energy * 7.0) + tilt.x * 13.0,
          (w2 + w3 * 0.5) * (3.2 + energy * 6.0) - inertia * 16.0 + tilt.y * 11.0
        );

        float verticalEmphasis = 0.48 + 0.52 * abs(edgeN.y);
        float reach = (18.0 + rimT * 36.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half darkH = half(isDark);
        half3 dynPrimary = half3(uPrimary);
        half3 fallbackCol = mix(half3(0.95, 0.94, 0.93), half3(0.09, 0.11, 0.14), darkH);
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

        half rimTH = half(rimT);
        half prismMix = half(0.19) + rimTH * half(0.35);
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

        half h1 = half(max(0.0, dot(surfN, halfVec1)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specSharp = (h1_16 * h1_16) * h1_2;
        half specBroad = h1_8 * h1;

        half h2 = half(max(0.0, dot(surfN, halfVec2)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specBottom = (h2_8 * h2_8) * h2_2;

        float iridPhase = (p.x * 0.012 + p.y * 0.012) + flowPhase * 0.65 + tilt.x * 2.8;
        half3 rimIrid = half3(0.5 + 0.5 * cos(6.28318 * (iridPhase + float3(0.0, 0.33, 0.67))));

        half fresnel = half(rimT * sqrt(sqrt(max(rimT, 0.0001))));
        half hairline = half(smoothstep(-3.0, -0.3, d) * outerMask);
        half rimMaskH = half(rimMask);

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.12) + half(0.06) * (half(1.0) - rimTH));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.15));
        half specPower = mix(half(0.71), half(0.585), darkH);

        half3 finalRgb = tintedRefl
          + rimIrid * ((hairline * half(0.19) + rimMaskH * half(0.06)) * mix(half(0.85), half(0.75), darkH))
          + specColor * (specSharp * specPower + specBroad * half(0.135) + specBottom * specPower * half(0.58))
          + mix(half3(1.0), dynPrimary, half(0.24)) * (hairline * mix(half(0.34), half(0.255), darkH));

        half baseAlpha = mix(half(0.82), half(0.88), darkH);
        half finalAlpha = clamp(
          rimMaskH * (half(0.24) + fresnel * baseAlpha) + hairline * half(0.30) + (specSharp + specBottom * half(0.5)) * rimMaskH * half(0.27),
          half(0.0),
          half(0.96)
        );

       if (frost > 0.001) {
          // Слой 1: поверхностный кристаллический узор фаски
          float2 fpTop = fragCoord * 0.145 + tilt * 2.2;
          float c1 = abs(sin(fpTop.x + cos(fpTop.y * 1.2)));
          float c2 = abs(sin(fpTop.x * 0.5 + fpTop.y * 0.866 - sin(fpTop.x * 0.866 - fpTop.y * 0.5)));
          half iceTop = half(clamp(1.0 - min(c1, c2), 0.0, 1.0));

          // Слой 2: глубокий параллакс-слой льда внутри фаски
          float2 fpDeep = (fragCoord + tilt * 14.0 + edgeN * 6.0) * 0.11;
          float d1 = abs(cos(fpDeep.x * 1.1 - fpDeep.y * 0.85));
          float d2 = abs(sin(fpDeep.x * 0.72 + fpDeep.y * 1.15));
          half iceDeep = half(clamp(1.0 - min(d1, d2), 0.0, 1.0));

          half fLvl = half(frost);
          half tiltMagH = half(clamp(length(tilt), 0.0, 1.35));
          half rimTiltBloom = (specSharp * half(0.55) + specBroad * half(0.42) + hairline * half(0.48))
            * (half(0.45) + tiltMagH * half(0.85));

          half3 rimIceDeep = mix(half3(0.76, 0.90, 0.99), half3(0.48, 0.72, 0.95), darkH);
          half3 rimIceTop = mix(half3(0.92, 0.97, 1.0), half3(0.74, 0.90, 1.0), darkH);

          finalRgb = mix(finalRgb, rimIceDeep, fLvl * iceDeep * half(0.28));
          finalRgb = mix(finalRgb, rimIceTop, fLvl * (half(0.18) + iceTop * half(0.32)));
          finalRgb += mix(half3(0.94, 0.99, 1.0), rimIrid, half(0.24)) * (rimTiltBloom * (iceTop + iceDeep * half(0.35)) * fLvl);
          finalAlpha = clamp(finalAlpha + rimMaskH * (iceTop * half(0.16) + rimTiltBloom * half(0.10)) * fLvl, half(0.0), half(0.98));
        }

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * finalAlpha, finalAlpha);
      }
    """
  }
}
