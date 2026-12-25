package chat.simplex.common.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.os.SystemClock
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

private object FrozenDateWatcher : DefaultLifecycleObserver {
  @Volatile private var started = false

  private val timeReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      SeasonalThemesConfig.refreshDateWindow()
    }
  }

  fun ensureStarted() {
    if (started) return
    started = true
    val startOnMain = {
      runCatching {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
      }
      runCatching {
        val filter = IntentFilter().apply {
          addAction(Intent.ACTION_DATE_CHANGED)
          addAction(Intent.ACTION_TIME_CHANGED)
          addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          androidAppContext.registerReceiver(timeReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
          @Suppress("UnspecifiedRegisterReceiverFlag")
          androidAppContext.registerReceiver(timeReceiver, filter)
        }
      }
      SeasonalThemesConfig.refreshDateWindow()
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      startOnMain()
    } else {
      Handler(Looper.getMainLooper()).post(startOnMain)
    }
  }

  override fun onStart(owner: LifecycleOwner) {
    SeasonalThemesConfig.refreshDateWindow()
  }

  override fun onResume(owner: LifecycleOwner) {
    SeasonalThemesConfig.refreshDateWindow()
  }
}

private object LiquidTiltTracker : SensorEventListener, DefaultLifecycleObserver {
  private const val MAX_STAGE = LiquidCapsuleConfig.MAX_CRACK_STAGE
  private const val SHAKE_LINEAR_THRESHOLD = 11.8f
  private const val SHAKE_COOLDOWN_MS = 260L
  private const val CRACK_SNAP_MS = 180f
  private const val CRACK_FLASH_MS = 280f
  private const val CRACK_HOLD_MS = 22_000L
  private const val CRACK_HEAL_DURATION_MS = 14_000f

  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile private var desiredEnabled = false
  @Volatile private var sensorRegistered = false
  @Volatile private var lifecycleBound = false
  @Volatile private var appInForeground = true
  @Volatile private var usingDedicatedLinearAccel = false
  private var sensorManager: SensorManager? = null

  private var lpGravX = 0f
  private var lpGravY = 0f
  private var lpGravZ = 9.81f
  private var lpInit = false

  @Volatile var tiltX: Float = 0f
    private set
  @Volatile var tiltY: Float = 0f
    private set

  @Volatile private var currentStage: Int = 0
  @Volatile private var prevCrackIntensity: Float = 0f
  @Volatile private var targetCrackIntensity: Float = 0f
  @Volatile private var lastShakeMs: Long = 0L
  @Volatile var crackSeed: Float = 1.37f
    private set

  fun currentCrackIntensity(): Float {
    val target = targetCrackIntensity
    if (target <= 0.001f) return 0f
    val elapsed = (SystemClock.elapsedRealtime() - lastShakeMs).coerceAtLeast(0L)

    // Плавный «щелчок» раскрытия новой ступени за 180 мс
    if (elapsed < CRACK_SNAP_MS.toLong()) {
      val t = (elapsed / CRACK_SNAP_MS).coerceIn(0f, 1f)
      val inv = 1f - t
      val easeOut = 1f - inv * inv * inv
      val animated = (prevCrackIntensity + (target - prevCrackIntensity) * easeOut).coerceIn(0f, 1f)
      LiquidCapsuleConfig.crackIntensity = animated
      return animated
    }

    if (elapsed <= CRACK_HOLD_MS) {
      LiquidCapsuleConfig.crackIntensity = target
      return target
    }

    // Плавное замерзание обратно после паузы
    val healProgress = ((elapsed - CRACK_HOLD_MS) / CRACK_HEAL_DURATION_MS).coerceIn(0f, 1f)
    val smoothHeal = healProgress * healProgress * (3f - 2f * healProgress)
    val remaining = target * (1f - smoothHeal)
    if (remaining <= 0.002f) {
      resetCracks()
      return 0f
    }
    currentStage = (remaining * MAX_STAGE).roundToInt().coerceIn(0, MAX_STAGE)
    LiquidCapsuleConfig.crackStage = currentStage
    LiquidCapsuleConfig.crackIntensity = remaining
    return remaining
  }

  fun currentImpactFlash(): Float {
    if (targetCrackIntensity <= 0.001f || lastShakeMs == 0L) {
      LiquidCapsuleConfig.crackFlash = 0f
      return 0f
    }
    val elapsed = (SystemClock.elapsedRealtime() - lastShakeMs).coerceAtLeast(0L)
    if (elapsed >= CRACK_FLASH_MS.toLong()) {
      LiquidCapsuleConfig.crackFlash = 0f
      return 0f
    }
    val inv = (1f - (elapsed / CRACK_FLASH_MS)).coerceIn(0f, 1f)
    val flash = inv * inv * inv
    LiquidCapsuleConfig.crackFlash = flash
    return flash
  }

  fun resetCracks() {
    currentStage = 0
    prevCrackIntensity = 0f
    targetCrackIntensity = 0f
    lastShakeMs = 0L
    LiquidCapsuleConfig.crackStage = 0
    LiquidCapsuleConfig.crackIntensity = 0f
    LiquidCapsuleConfig.crackFlash = 0f
  }

  private fun triggerStageHaptic(stage: Int) {
    when {
      stage <= 3 -> {
        runCatching { RichHaptics.perform(HapticPattern.TICK) }
      }
      stage <= 5 -> {
        runCatching { RichHaptics.perform(HapticPattern.CLICK) }
      }
      stage <= 7 -> {
        runCatching { RichHaptics.perform(HapticPattern.CLICK) }
        mainHandler.postDelayed({ runCatching { RichHaptics.perform(HapticPattern.TICK) } }, 32L)
      }
      stage == 8 -> {
        runCatching { RichHaptics.perform(HapticPattern.HEAVY_CLICK) }
        mainHandler.postDelayed({ runCatching { RichHaptics.perform(HapticPattern.TICK) } }, 28L)
      }
      else -> {
        // Ступень 9 — каскад «разлетающегося» льда
        runCatching { RichHaptics.perform(HapticPattern.HEAVY_CLICK) }
        mainHandler.postDelayed({ runCatching { RichHaptics.perform(HapticPattern.CLICK) } }, 26L)
        mainHandler.postDelayed({ runCatching { RichHaptics.perform(HapticPattern.TICK) } }, 58L)
      }
    }
  }

  private fun registerShakeImpulse(linearMag: Float) {
    if (linearMag < SHAKE_LINEAR_THRESHOLD) return
    if (!FrozenHolidayConfig.isFrozenUltraActive) return

    val now = SystemClock.elapsedRealtime()
    if (now - lastShakeMs < SHAKE_COOLDOWN_MS) return

    val liveIntensity = currentCrackIntensity()
    if (liveIntensity <= 0.02f) {
      currentStage = 0
      crackSeed = ((now % 997L) * 0.137f) + 1.15f
      LiquidCapsuleConfig.crackSeed = crackSeed
    }

    val nextStage = (currentStage + 1).coerceAtMost(MAX_STAGE)
    val nextIntensity = nextStage.toFloat() / MAX_STAGE.toFloat()

    prevCrackIntensity = liveIntensity
    currentStage = nextStage
    targetCrackIntensity = nextIntensity
    lastShakeMs = now

    LiquidCapsuleConfig.crackStage = nextStage
    LiquidCapsuleConfig.crackIntensity = nextIntensity
    LiquidCapsuleConfig.crackFlash = 1f

    mainHandler.post {
      LiquidCapsuleConfig.crackVersion++
      triggerStageHaptic(nextStage)
    }
  }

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
      mainHandler.post(bind)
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
        val gravitySensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
        val linearSensor = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (gravitySensor != null && linearSensor != null) {
          sm.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_GAME)
          sm.registerListener(this, linearSensor, SensorManager.SENSOR_DELAY_GAME)
          usingDedicatedLinearAccel = true
          sensorRegistered = true
        } else {
          val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
          if (accel != null) {
            lpInit = false
            usingDedicatedLinearAccel = false
            sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
            sensorRegistered = true
          }
        }
      } else {
        sm.unregisterListener(this)
        sensorRegistered = false
        usingDedicatedLinearAccel = false
        if (!desiredEnabled) {
          tiltX = 0f
          tiltY = 0f
          LiquidCapsuleConfig.tiltX = 0f
          LiquidCapsuleConfig.tiltY = 0f
          resetCracks()
        }
      }
    } catch (_: Throwable) {
      sensorRegistered = false
      usingDedicatedLinearAccel = false
      tiltX = 0f
      tiltY = 0f
      LiquidCapsuleConfig.tiltX = 0f
      LiquidCapsuleConfig.tiltY = 0f
      resetCracks()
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
    if (!sensorRegistered || event.values.size < 3) return
    when (event.sensor.type) {
      Sensor.TYPE_GRAVITY -> {
        val targetX = (event.values[0] / 5.4f).coerceIn(-1.25f, 1.25f)
        val targetY = ((event.values[1] - 4.8f) / 5.4f).coerceIn(-1.25f, 1.25f)
        tiltX += (targetX - tiltX) * 0.22f
        tiltY += (targetY - tiltY) * 0.22f
        LiquidCapsuleConfig.tiltX = tiltX
        LiquidCapsuleConfig.tiltY = tiltY
      }
      Sensor.TYPE_LINEAR_ACCELERATION -> {
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        registerShakeImpulse(sqrt(ax * ax + ay * ay + az * az))
      }
      Sensor.TYPE_ACCELEROMETER -> {
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        if (!lpInit) {
          lpGravX = ax
          lpGravY = ay
          lpGravZ = az
          lpInit = true
        } else {
          lpGravX += (ax - lpGravX) * 0.16f
          lpGravY += (ay - lpGravY) * 0.16f
          lpGravZ += (az - lpGravZ) * 0.16f
        }
        val targetX = (lpGravX / 5.4f).coerceIn(-1.25f, 1.25f)
        val targetY = ((lpGravY - 4.8f) / 5.4f).coerceIn(-1.25f, 1.25f)
        tiltX += (targetX - tiltX) * 0.22f
        tiltY += (targetY - tiltY) * 0.22f
        LiquidCapsuleConfig.tiltX = tiltX
        LiquidCapsuleConfig.tiltY = tiltY

        if (!usingDedicatedLinearAccel) {
          val lx = ax - lpGravX
          val ly = ay - lpGravY
          val lz = az - lpGravZ
          registerShakeImpulse(sqrt(lx * lx + ly * ly + lz * lz))
        }
      }
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * 16-слотовый zero-allocation кэш готовых Standard Fluid RenderEffect
 * (кнопки одинакового размера делят один RenderEffect без повторных JNI-вызовов).
 */
private class StandardFluidEffectCache {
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
    frostQ[idx] = fQ
    effects[idx] = effect
  }
}

/**
 * 16-слотовый zero-allocation кэш готовых Standard Rim RenderEffect.
 */
private class StandardRimEffectCache {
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
    frostQ[idx] = fQ
    effects[idx] = effect
  }
}

/**
 * Геометрически-индексированный кэш готовых Ultra Fluid RenderEffect (16 слотов, 0 аллокаций и 0 боксинга).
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
  private val crackQ = IntArray(size)
  private val crackSeedQ = IntArray(size)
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
    fQ: Int,
    cQ: Int,
    csQ: Int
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
      frostQ[idx] == fQ &&
      crackQ[idx] == cQ &&
      crackSeedQ[idx] == csQ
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
    cQ: Int,
    csQ: Int,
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
    crackQ[idx] = cQ
    crackSeedQ[idx] = csQ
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
  private val crackQ = IntArray(size)
  private val crackSeedQ = IntArray(size)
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
    fQ: Int,
    cQ: Int,
    csQ: Int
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
      frostQ[idx] == fQ &&
      crackQ[idx] == cQ &&
      crackSeedQ[idx] == csQ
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
    cQ: Int,
    csQ: Int,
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
    crackQ[idx] = cQ
    crackSeedQ[idx] = csQ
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
 * + общие геометрические кэши готовых Standard и Ultra RenderEffect.
 */
object LiquidShaderPool {
  @Volatile private var stdFluidShader: RuntimeShader? = null
  @Volatile private var stdFluidAttempted = false
  @Volatile private var stdRimShader: RuntimeShader? = null
  @Volatile private var stdRimAttempted = false

  @Volatile private var ultraFluidShader: RuntimeShader? = null
  @Volatile private var ultraRimShader: RuntimeShader? = null
  @Volatile private var ultraActive = false

  private val blurCache = AtomicReferenceArray<AndroidRenderEffect?>(129)
  private val stdFluidEffectCache = StandardFluidEffectCache()
  private val stdRimEffectCache = StandardRimEffectCache()
  private val ultraFluidEffectCache = UltraFluidEffectCache()
  private val ultraRimEffectCache = UltraRimEffectCache()

  private val stdHalfVec1 = FloatArray(3)
  private val stdHalfVec2 = FloatArray(3)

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
  fun getOrBuildStandardFluidEffect(
    widthPx: Float,
    heightPx: Float,
    cornerRadiusPx: Float,
    blurKey: Int,
    flowPhase: Float,
    inertia: Float,
    velocity: Float,
    energy: Float,
    isDark: Float,
    frost: Float,
    phaseQ: Int,
    inertiaQ: Int,
    velocityQ: Int,
    energyQ: Int,
    frostQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    stdFluidEffectCache.get(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, frostQ
    )?.let { return it }

    val fluid = getStandardFluidShader(WaterGlassShaderHolder.VISCOUS_FLUID_AGSL) ?: return null
    val blurEffect = getCachedBlurByKey(blurKey)
    val built = try {
      computeLightHalfVec(-0.35f, -0.68f + inertia * 0.20f, 0.85f, stdHalfVec1)
      computeLightHalfVec(0.45f, 0.72f - inertia * 0.16f, 0.65f, stdHalfVec2)

      // 4 упакованных JNI-вызова вместо 10
      fluid.setFloatUniform("uGeom", widthPx, heightPx, cornerRadiusPx, isDark)
      fluid.setFloatUniform("uFluid", flowPhase, inertia, velocity, energy)
      fluid.setFloatUniform("uLight1", stdHalfVec1[0], stdHalfVec1[1], stdHalfVec1[2], frost)
      fluid.setFloatUniform("uLight2", stdHalfVec2[0], stdHalfVec2[1], stdHalfVec2[2], 0f)

      val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(fluid, "content")
      AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
    } catch (_: Throwable) {
      blurEffect.asComposeRenderEffect()
    }

    stdFluidEffectCache.put(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, frostQ,
      built
    )
    return built
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  fun getOrBuildStandardRimEffect(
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
    frost: Float,
    phaseQ: Int,
    inertiaQ: Int,
    energyQ: Int,
    frostQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    val rgbPacked = ((primaryR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
      ((primaryG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
      (primaryB * 255f).roundToInt().coerceIn(0, 255)

    stdRimEffectCache.get(
      totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
      bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
      phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, frostQ
    )?.let { return it }

    val shader = getStandardRimShader(SettingsRimShaderHolder.SETTINGS_RIM_REFLECTION_AGSL) ?: return null
    val built = try {
      computeLightHalfVec(-0.32f, -0.74f + inertia * 0.22f, 0.85f, stdHalfVec1)
      computeLightHalfVec(0.36f, 0.76f - inertia * 0.20f, 0.72f, stdHalfVec2)

      shader.setFloatUniform("uBounds", totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      shader.setFloatUniform("uShape", bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      shader.setFloatUniform("uFluid", flowPhase, inertia, energy, isDark)
      shader.setFloatUniform("uPrimary", primaryR, primaryG, primaryB)
      shader.setFloatUniform("uLight1", stdHalfVec1[0], stdHalfVec1[1], stdHalfVec1[2], frost)
      shader.setFloatUniform("uLight2", stdHalfVec2[0], stdHalfVec2[1], stdHalfVec2[2], 0f)
      AndroidRenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    } catch (_: Throwable) {
      null
    }

    if (built != null) {
      stdRimEffectCache.put(
        totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
        bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
        phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, frostQ,
        built
      )
    }
    return built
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
    crack: Float,
    crackSeed: Float,
    phaseQ: Int,
    inertiaQ: Int,
    velocityQ: Int,
    energyQ: Int,
    tiltXQ: Int,
    tiltYQ: Int,
    frostQ: Int,
    crackQ: Int,
    crackSeedQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    ultraFluidEffectCache.get(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ
    )?.let { return it }

    val ultra = getUltraFluidShader(true, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_AGSL) ?: return null
    val blurEffect = getCachedBlurByKey(blurKey)
    val built = try {
      ultra.setFloatUniform("uGeom", widthPx, heightPx, cornerRadiusPx, isDark)
      ultra.setFloatUniform("uFluid", flowPhase, inertia, velocity, energy)
      ultra.setFloatUniform("uTilt", tx, ty)
      ultra.setFloatUniform("uFrozen", frost, crack, crackSeed, 0f)

      val refractionEffect = AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content")
      AndroidRenderEffect.createChainEffect(refractionEffect, blurEffect).asComposeRenderEffect()
    } catch (_: Throwable) {
      blurEffect.asComposeRenderEffect()
    }

    ultraFluidEffectCache.put(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ,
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
    crack: Float,
    crackSeed: Float,
    phaseQ: Int,
    inertiaQ: Int,
    energyQ: Int,
    tiltXQ: Int,
    tiltYQ: Int,
    frostQ: Int,
    crackQ: Int,
    crackSeedQ: Int
  ): RenderEffect? {
    val darkBit = if (isDark > 0.5f) 1 else 0
    val rgbPacked = ((primaryR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
      ((primaryG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
      (primaryB * 255f).roundToInt().coerceIn(0, 255)

    ultraRimEffectCache.get(
      totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
      bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
      phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ
    )?.let { return it }

    val ultra = getUltraRimShader(true, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_AGSL) ?: return null
    val built = try {
      ultra.setFloatUniform("uBounds", totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      ultra.setFloatUniform("uShape", bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      ultra.setFloatUniform("uFluid", flowPhase, inertia, energy, isDark)
      ultra.setFloatUniform("uPrimary", primaryR, primaryG, primaryB)
      ultra.setFloatUniform("uTilt", tx, ty)
      ultra.setFloatUniform("uFrozen", frost, crack, crackSeed, 0f)
      AndroidRenderEffect.createRuntimeShaderEffect(ultra, "content").asComposeRenderEffect()
    } catch (_: Throwable) {
      null
    }

    if (built != null) {
      ultraRimEffectCache.put(
        totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
        bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
        phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ,
        built
      )
    }
    return built
  }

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
  init {
    FrozenDateWatcher.ensureStarted()
  }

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
  private var lastCrackQ = Int.MIN_VALUE
  private var lastCrackSeedQ = Int.MIN_VALUE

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
    val isFrozen = frost > 0.001f

    // В Frozen-режиме (и в базовом, и в Ultra) жидкость застывает -> реализм + 100% попадание в кэш в покое
    val effPhase = if (isFrozen) 2.35f else flowPhase
    val effInertia = if (isFrozen) inertia * 0.07f else inertia
    val effVelocity = if (isFrozen) velocity * 0.04f else velocity
    val effEnergy = if (isFrozen) energy * 0.05f else energy
    val crack = if (ultraMode && isFrozen) LiquidTiltTracker.currentCrackIntensity() else 0f
    val crackSeed = if (crack > 0.001f) LiquidTiltTracker.crackSeed else 0f

    // В базовом режиме ограничиваем радиус blur для быстрого ядра на Mali-G52
    val effectiveRadius = if (ultraMode) {
      (blurRadiusPx * 0.63f).coerceAtLeast(1.5f)
    } else {
      (blurRadiusPx * 0.82f).coerceIn(1.5f, 12.0f)
    }
    val blurKey = LiquidShaderPool.blurKeyFor(effectiveRadius)

    val isLargeSurface = widthPx * heightPx > 260_000f
    val phaseScale = when {
      ultraMode && isLargeSurface && effEnergy < 0.01f -> 20f
      ultraMode -> 128f
      isLargeSurface -> 16f
      else -> 32f
    }
    val motionScale = if (ultraMode) 128f else 48f
    val tiltScale = if (isLargeSurface && effEnergy < 0.01f) 48f else 128f

    val phaseQ = (effPhase * phaseScale).roundToInt()
    val inertiaQ = (effInertia * motionScale).roundToInt()
    val velocityQ = (effVelocity * (if (ultraMode) 128f else 32f)).roundToInt()
    val energyQ = (effEnergy * motionScale).roundToInt()
    val tiltXQ = (tx * tiltScale).roundToInt()
    val tiltYQ = (ty * tiltScale).roundToInt()
    val frostQ = (frost * (if (ultraMode) 64f else 32f)).roundToInt()
    val crackQ = (crack * 64f).roundToInt()
    val crackSeedQ = (crackSeed * 100f).roundToInt()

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
      lastFrostQ == frostQ &&
      lastCrackQ == crackQ &&
      lastCrackSeedQ == crackSeedQ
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
          flowPhase = effPhase,
          inertia = effInertia,
          velocity = effVelocity,
          energy = effEnergy,
          isDark = isDark,
          tx = tx,
          ty = ty,
          frost = frost,
          crack = crack,
          crackSeed = crackSeed,
          phaseQ = phaseQ,
          inertiaQ = inertiaQ,
          velocityQ = velocityQ,
          energyQ = energyQ,
          tiltXQ = tiltXQ,
          tiltYQ = tiltYQ,
          frostQ = frostQ,
          crackQ = crackQ,
          crackSeedQ = crackSeedQ
        ) ?: LiquidShaderPool.getCachedBlurByKey(blurKey).asComposeRenderEffect()
      } else {
        LiquidShaderPool.getOrBuildStandardFluidEffect(
          widthPx = widthPx,
          heightPx = heightPx,
          cornerRadiusPx = cornerRadiusPx,
          blurKey = blurKey,
          flowPhase = effPhase,
          inertia = effInertia,
          velocity = effVelocity,
          energy = effEnergy,
          isDark = isDark,
          frost = frost,
          phaseQ = phaseQ,
          inertiaQ = inertiaQ,
          velocityQ = velocityQ,
          energyQ = energyQ,
          frostQ = frostQ
        ) ?: LiquidShaderPool.getCachedBlurByKey(blurKey).asComposeRenderEffect()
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
    lastCrackQ = crackQ
    lastCrackSeedQ = crackSeedQ
    lastEffect = built
    return built
  }

  companion object {
    // =====================================================================
    // БАЗОВЫЙ LIQUID CAPSULE — ОПТИМИЗИРОВАН ПОД MALI-G52 / HELIO G88 (60 FPS):
    //   • 4 триг. операции вместо 23 (FP16 освещение, 1 текстурный сэмпл в центре)
    //   • Пропорциональная фаска (широкий чистый центр + чёткие преломления по краю)
    //   • Реалистичный Frozen Holiday: прозрачный центр с усиленными преломлениями
    //     и хрустальными гранями + ледяная корка строго у краёв и углов
    // =====================================================================
    internal const val VISCOUS_FLUID_AGSL = """
      uniform shader content;
      uniform float4 uGeom;   // (widthPx, heightPx, cornerRadiusPx, isDark)
      uniform float4 uFluid;  // (flowPhase, inertia, velocity, energy)
      uniform float4 uLight1; // (halfVec1.xyz, frost)
      uniform float4 uLight2; // (halfVec2.xyz, 0)

      // 1 векторный sin(float4) -> острые кристаллические грани и нормаль преломления льда
      float4 evalFastIceCrystal(float2 coord, float2 flowDir) {
        float2 w = coord * 0.062 + flowDir * 4.2;
        float4 s = sin(float4(
          w.x * 1.18 + w.y * 0.62,
          w.x * 0.56 - w.y * 1.24 + 1.5707963,
          w.x * 0.92 - w.y * 0.86,
          w.x * 1.48 + w.y * 1.12
        ));
        float r1 = 1.0 - abs(s.x);
        float r2 = 1.0 - abs(s.y);
        float r3 = 1.0 - abs(s.z);
        float ridge = max(r1 * r1, max(r2 * r2, r3 * r3));
        float grain = clamp((r1 + r2 + r3 + (1.0 - abs(s.w))) * 0.28, 0.0, 1.0);
        float2 fGrad = float2(
          (s.x - s.y) * 0.72 + s.w * 0.35,
          (s.z - s.x) * 0.72 - s.w * 0.35
        );
        return float4(grain, fGrad.x, fGrad.y, ridge);
      }

      half4 main(float2 fragCoord) {
        float2 resolution = uGeom.xy;
        float cornerRadius = uGeom.z;
        float isDark = uGeom.w;

        float flowPhase = uFluid.x;
        float inertia = uFluid.y;
        float velocity = uFluid.z;
        float energy = uFluid.w;
        float frost = uLight1.w;
        bool isFrozen = frost > 0.001;

        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float minHalf = min(halfSize.x, halfSize.y);
        float r = min(cornerRadius, minHalf);
        float2 pC = fragCoord - halfSize;

        float2 ap = abs(pC);
        float2 q = ap - halfSize + r;
        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float dC = min(max(q.x, q.y), 0.0) + lenQ - r;

        // Пропорциональная фаска: широкий чистый центр (~66%) и выраженная линза по периметру
        float edgeWidth = clamp(min(minHalf * 0.34, r * 0.44 + 3.0), 4.0, 18.0);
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

        // Быстрая органическая волна: 2 sin + 2 cos с перекрёстной модуляцией и точным градиентом
        float invYScale = 0.017 / (1.0 + energy * 0.32);
        float swellScale = isFrozen ? (0.58 + frost * 0.34) : (0.28 + energy * 0.82);
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshSlope = (inertia * 0.85 + velocity * 0.14) * 0.36;

        float uvX = fragCoord.x * 0.017;
        float uvY = fragCoord.y * invYScale - flowPhase * 0.40;
        float2 wAng = float2(
          uvX * 1.32 + uvY * 0.78 + flowPhase * 0.28,
          uvX * 0.84 - uvY * 1.42 - flowPhase * 0.24
        );
        float2 sinW = sin(wAng);
        float2 cosW = cos(wAng);
        float swell = (sinW.x * 0.56 + cosW.y * 0.44 + (sinW.x * cosW.y) * 0.22) * swellScale;

        float df_da1 = (0.56 + 0.22 * cosW.y) * cosW.x;
        float df_da2 = (-0.44 - 0.22 * sinW.x) * sinW.y;
        float dSwell_dx = (df_da1 * 1.32 + df_da2 * 0.84) * (0.017 * swellScale);
        float dSwell_dy = (df_da1 * 0.78 - df_da2 * 1.42) * (invYScale * swellScale);

        float normY = pC.y * invHalfY;
        float edgeRim = 1.0 - dome;
        float domeWeight = 1.24 + sloshSlope * normY + 0.46 * swell;
        float swellWeight = 0.26 + 0.48 * edgeRim;
        float hC = dome * domeWeight + 0.28 * swell;

        float2 fluidGrad = float2(
          gradDome.x * domeWeight + dSwell_dx * swellWeight,
          gradDome.y * domeWeight + dSwell_dy * swellWeight + dome * (sloshSlope * invHalfY)
        );
        float2 grad = fluidGrad;

        float frozenCrust = 0.0;
        float frozenRidge = 0.0;
        float frozenRimProx = 0.0;
        float2 frozenFacetGrad = float2(0.0);
        if (isFrozen) {
          float rimProx = clamp(1.0 + dC / mix(edgeWidth * 0.85, edgeWidth * 1.75, frost), 0.0, 1.0);
          float edgeIce = rimProx * rimProx;
          float cornerBoost = (q.x > 0.0 && q.y > 0.0) ? (0.30 * rimProx) : 0.0;
          frozenRimProx = rimProx;

          float4 fp = evalFastIceCrystal(fragCoord, fluidGrad);
          frozenRidge = smoothstep(0.45 - frost * 0.14, 0.92, fp.w * (0.20 + 0.80 * rimProx + cornerBoost))
                      * (0.16 + 0.84 * rimProx);
          frozenCrust = smoothstep(0.58 - frost * 0.24, 0.95, edgeIce + fp.x * 0.34 + cornerBoost)
                      * smoothstep(0.0, 0.16, rimProx);

          // Грани льда напрямую преломляют фон (максимум по периметру + живые волны в теле)
          frozenFacetGrad = fp.yz * (0.85 * (0.22 + 0.78 * rimProx));
          grad += frozenFacetGrad * (0.095 * (0.45 + 0.55 * frost));
        }

        float normalGain = isFrozen ? 22.5 : 18.0;
        float3 N = normalize(float3(-grad.x * normalGain, -grad.y * normalGain, 1.0));
        float Ry = 2.0 * N.z * N.y;

        float slope = length(N.xy);
        float refrMag = (isFrozen ? (16.5 + 14.0 * edgeRim) : (12.0 + 9.0 * edgeRim)) + energy * 9.5;
        float2 refractVec = -N.xy * refrMag;
        if (isFrozen) {
          refractVec += frozenFacetGrad * (14.5 * (0.45 + 0.55 * frost) * (0.28 + 0.72 * frozenRimProx));
        }

        // Дисперсия только на изогнутом ободке и гранях льда; в центре — 1 быстрое чтение
        float rimDisp = edgeRim * edgeRim + (isFrozen ? frozenRidge * 0.55 : 0.0);
        float disp = slope * (isFrozen ? (1.45 + 2.2 * edgeRim) : (0.55 + 1.35 * edgeRim + energy * 0.9)) * rimDisp;
        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractVec;

        half3 refracted;
        if (disp < 0.35) {
          refracted = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
        } else {
          float2 dispVec = N.xy * disp;
          half rCh = content.eval(clamp(baseCoord + dispVec, float2(0.0), maxCoord)).r;
          half gCh = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).g;
          half bCh = content.eval(clamp(baseCoord - dispVec, float2(0.0), maxCoord)).b;
          refracted = half3(rCh, gCh, bCh);
        }

        half ndotv = half(clamp(N.z, 0.0, 1.0));
        half oneMinusV = half(1.0) - ndotv;
        half fresnel = half(0.04) + half(0.96) * (oneMinusV * oneMinusV * oneMinusV);

        half envGrad = half(clamp(-Ry * 0.5 + 0.5, 0.0, 1.0));
        half3 envColor = isFrozen
          ? mix(half3(0.30, 0.56, 0.84), half3(0.97, 0.995, 1.0), envGrad)
          : mix(half3(0.42, 0.56, 0.72), half3(1.0, 0.99, 0.98), envGrad);

        half h1 = half(max(0.0, dot(N, uLight1.xyz)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specSharp = (h1_16 * h1_16) * h1_4;
        half specBroad = h1_8 * h1;

        half h2 = half(max(0.0, dot(N, uLight2.xyz)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specRim = (h2_8 * h2_8) * h2_4;

        float negLap = (18.0 * domeU * invEdge * invEdge) * domeWeight + swell * swellWeight * 0.015;
        half caustic = half(clamp(negLap * 2.1, 0.0, 1.0) * (0.30 + energy * 0.60) * (0.25 + 0.75 * edgeRim));
        half outerEdge = half(smoothstep(-max(1.5, edgeWidth * 0.13), -0.35, dC) * (1.0 - smoothstep(-0.35, 0.55, dC)));
        half depthShade = half(0.95 + 0.06 * clamp(hC * 0.5, 0.0, 1.0));

        half darkH = half(isDark);
        half reflScale = mix(half(0.24), half(0.17), darkH);
        half specScale = mix(half(0.42), half(0.34), darkH);
        half causticScale = mix(half(0.095), half(0.070), darkH);

        half3 color = refracted * depthShade;
        color = mix(color, envColor, fresnel * reflScale);
        color += half3(1.0, 0.99, 0.97) * (specSharp * specScale + specBroad * half(0.055));
        color += half3(0.82, 0.92, 1.0) * (specRim * specScale * half(0.42) + caustic * causticScale);
        color += half3(0.96, 0.98, 1.0) * (outerEdge * mix(half(0.24), half(0.18), darkH));

        if (isFrozen) {
          half fLvl = half(frost);
          half fCrust = half(frozenCrust);
          half fRidge = half(frozenRidge);

          // Хрустальный отблеск граней льда (прозрачный центр + морозная кромка по краям)
          float3 cN = normalize(float3(
            N.x + frozenFacetGrad.x * 1.75,
            N.y + frozenFacetGrad.y * 1.75,
            max(N.z, 0.25)
          ));
          half ch1 = half(max(0.0, dot(cN, uLight1.xyz)));
          half ch2 = ch1 * ch1;
          half ch4 = ch2 * ch2;
          half ch8 = ch4 * ch4;
          half ch16 = ch8 * ch8;

          half cb1 = half(max(0.0, dot(cN, uLight2.xyz)));
          half cb4 = (cb1 * cb1) * (cb1 * cb1);

          half3 iceCol = mix(half3(0.86, 0.95, 1.0), half3(0.56, 0.80, 0.98), darkH);
          half3 deepChill = mix(half3(0.76, 0.91, 1.0), half3(0.36, 0.64, 0.88), darkH);
          color = mix(color, deepChill, fLvl * mix(half(0.018), half(0.028), darkH));
          color = mix(color, iceCol, fCrust * fLvl * mix(half(0.30), half(0.25), darkH));
          color += half3(0.96, 0.995, 1.0) * (fRidge * (half(0.03) + (ch16 * half(0.84) + cb4 * half(0.28)) * fLvl));
          color += half3(0.84, 0.95, 1.0) * (outerEdge * fLvl * mix(half(0.26), half(0.20), darkH));
        }

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """

    internal const val LIQUID_CAPSULE_ULTRA_AGSL = """
      uniform shader content;
      uniform float4 uGeom;   // (widthPx, heightPx, cornerRadiusPx, isDark)
      uniform float4 uFluid;  // (flowPhase, inertia, velocity, energy)
      uniform float2 uTilt;   // (tiltX, tiltY)
      uniform float4 uFrozen; // (frost, crackIntensity, crackSeed, 0)

      float2 hash22(float2 p) {
        float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
        p3 += dot(p3, p3.yzx + 33.33);
        return fract((p3.xx + p3.yz) * p3.zy);
      }

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      float profileFromDist(float d, float invBevel) {
        float t = clamp(-d * invBevel, 0.0, 1.0);
        float u = 1.0 - t;
        float u2 = u * u;
        return 1.0 - u2 * mix(sqrt(max(u, 0.0001)), u, 0.58);
      }

      float4 evalFrozenLiquidCrystal(float2 coord, float2 flowDir, float fluidHeight) {
        float2 warped = coord * 0.048 + flowDir * 5.6 + float2(fluidHeight * 0.90, -fluidHeight * 0.70);
        float4 s1 = sin(float4(
          warped.x * 1.15 + cos(warped.y * 1.25),
          warped.x * 0.58 + warped.y * 1.00 - sin(warped.x * 0.92 - warped.y * 0.54),
          -warped.x * 0.58 + warped.y * 1.00 + cos(warped.x * 0.88 + warped.y * 0.62),
          (warped.x - warped.y) * 0.82
        ));
        float r1 = 1.0 - abs(s1.x);
        float r2 = 1.0 - abs(s1.y);
        float r3 = 1.0 - abs(s1.z);
        float mainVein = max(r1 * r1, max(r2 * r2, r3 * r3));

        float2 fine = coord * 0.145 + float2(s1.y, s1.z) * 1.45 + flowDir * 3.6;
        float4 s2 = sin(float4(
          fine.x * 1.10 + fine.y * 0.62,
          fine.x * 0.54 - fine.y * 1.22 + 1.5707963,
          fine.x * 0.90 - fine.y * 0.88 + s1.w,
          fine.x * 1.42 + fine.y * 1.18
        ));
        float f1 = abs(s2.x);
        float f2 = abs(s2.y);
        float f3 = abs(s2.z);
        float facetSharp = 1.0 - min(min(f1, f2), f3);
        float ridge = clamp(mainVein * 0.56 + facetSharp * facetSharp * 0.62, 0.0, 1.0);
        float density = clamp(mainVein * 0.48 + facetSharp * 0.44, 0.0, 1.0);

        float2 facetGrad = float2(
          (s1.x - s1.y) * 0.58 + (f1 - f2) * 0.92,
          (s1.z - s1.x) * 0.58 + (f3 - f1) * 0.92
        );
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

        float waveWeight = 0.26 + 0.42 * (1.0 - profile);
        return profile * (1.42 + sloshTilt * 0.36) + liquidSwell * waveWeight + sloshWave * (0.35 + 0.65 * profile);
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
        float2 tilt = uTilt;
        float frost = uFrozen.x;
        float crack = uFrozen.y;
        float crackSeed = uFrozen.z;
        bool isFrozen = frost > 0.001;

        float3 l1 = normalize(float3(-0.36 + tilt.x * 0.92, -0.68 + inertia * 0.28 + tilt.y * 0.78, 0.78));
        float3 halfVec1 = normalize(l1 + float3(0.0, 0.0, 1.0));
        float3 l2 = normalize(float3(0.48 - tilt.x * 0.78, 0.70 - inertia * 0.24 - tilt.y * 0.66, 0.64));
        float3 halfVec2 = normalize(l2 + float3(0.0, 0.0, 1.0));

        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float minHalf = min(halfSize.x, halfSize.y);
        float r = min(cornerRadius, minHalf);
        float2 p = fragCoord - halfSize;
        float d = sdRoundedBox(p, halfSize, r);

        float bevel = clamp(min(minHalf * 0.32, r * 0.42 + 3.5), 4.5, 22.0);
        float invBevel = 1.0 / max(bevel, 1.0);
        float stepPx = clamp(bevel * 0.09, 0.85, 1.45);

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

        float fluidTiltMult = isFrozen ? 0.0 : 1.0;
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
        float warpAmp = (isFrozen ? (0.78 + frost * 0.28) : (0.46 + energy * 0.38));
        float oct3Amp = (isFrozen ? (0.16 + frost * 0.14) : (0.05 + energy * 0.14));
        float swellAmp = (isFrozen ? (0.82 + frost * 0.52) : (0.30 + energy * 0.85));
        float invHalfX = 1.0 / max(halfSize.x, 1.0);
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshYSlope = inertia * 1.05 + velocity * 0.18 + tilt.y * 0.40 * fluidTiltMult;
        float tiltXSlope = tilt.x * 0.40 * fluidTiltMult;
        float waveAmp = energy * 0.48;
        float inertiaWave = inertia * 2.2;
        float tiltXOff = tilt.x * 1.05 * fluidTiltMult;
        float tiltYOff = tilt.y * 0.90 * fluidTiltMult - p52;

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

        float edgeMask = 1.0 - smoothstep(-bevel * 1.12, -bevel * 0.08, d);
        float edgeRim = 1.0 - edgeMask;

        float2 inner3D = float2(normXC, normY3.x) * (0.065 * (0.30 + 0.70 * edgeMask));
        float innerDomeZ = max(0.0, 1.0 - 0.32 * (normXC * normXC + normY3.x * normY3.x));

        float2 fluidGrad = float2(hR - hL, hD - hU) / (2.0 * stepPx);
        float2 grad = fluidGrad;

        float frozenRidge = 0.0;
        float frozenDeep = 0.0;
        float frozenEdgeCrust = 0.0;
        float frozenRimProx = 0.0;
        float2 frozenFacetGrad = float2(0.0);

        float crackLine = 0.0;
        float crackHalo = 0.0;
        float2 crackNormal = float2(0.0);
        float2 shardMicroTilt = float2(0.0);

        if (isFrozen) {
          float4 fTop = evalFrozenLiquidCrystal(fragCoord, fluidGrad, hC);
          float2 deepParallax = tilt * 18.0 + float2(normXC, normY3.x) * 11.0;
          float4 fDeep = evalFrozenLiquidCrystal(fragCoord * 0.86 + deepParallax, fluidGrad * 0.85, hC);

          float2 qCorner = abs(p) - halfSize + r;
          float rimProximity = clamp(1.0 + d / mix(bevel * 0.80, bevel * 1.70, frost), 0.0, 1.0);
          float edgeIceMask = rimProximity * rimProximity;
          float cornerStress = (qCorner.x > 0.0 && qCorner.y > 0.0) ? (0.30 * rimProximity) : 0.0;
          frozenRimProx = rimProximity;

          frozenRidge = smoothstep(0.46 - frost * 0.14, 0.92, fTop.w * (0.20 + 0.80 * rimProximity + cornerStress) + abs(hC - 1.42) * 0.10)
                      * (0.14 + 0.86 * rimProximity);
          frozenDeep = smoothstep(0.54 - frost * 0.12, 0.94, fDeep.x * (0.10 + 0.90 * edgeIceMask)) * rimProximity;
          frozenEdgeCrust = smoothstep(0.60 - frost * 0.24, 0.95, edgeIceMask + fTop.x * 0.34 + cornerStress)
                          * smoothstep(0.0, 0.16, rimProximity);

          frozenFacetGrad = fTop.yz * (0.88 * (0.22 + 0.78 * rimProximity)) + fDeep.yz * (0.38 * frozenDeep);
          grad += frozenFacetGrad * (0.098 * (0.45 + 0.55 * frost));

          if (crack > 0.001) {
            float2 sHash1 = hash22(float2(crackSeed * 3.17, 1.73));
            float2 sHash2 = hash22(float2(crackSeed * 5.41, 4.19));
            float2 imp1 = (sHash1 * 1.4 - 0.7);
            float2 imp2 = (sHash2 * 1.4 - 0.7);
            float distImp = min(length(float2(normXC, normY3.x) - imp1), length(float2(normXC, normY3.x) - imp2));
            float crackReach = smoothstep(1.32 - crack * 1.28, 0.10, distImp - rimProximity * 0.25);

            if (crackReach > 0.005) {
              float2 cPos = fragCoord * 0.0155 + fluidGrad * 1.35 + float2(fTop.y, fTop.z) * 0.14;
              float2 nCell = floor(cPos);
              float2 fCell = fract(cPos);
              float2 seedVec = float2(crackSeed * 1.9, crackSeed * 3.1);

              float d1 = 8.0;
              float d2 = 8.0;
              float2 r1 = float2(0.0);
              float2 r2 = float2(0.0);
              float2 bestCell = nCell;

              for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                  float2 g = float2(float(i), float(j));
                  float2 cid = nCell + g;
                  float2 o = hash22(cid + seedVec);
                  float2 rv = g + (0.14 + 0.72 * o) - fCell;
                  float dd = dot(rv, rv);
                  if (dd < d1) {
                    d2 = d1; r2 = r1;
                    d1 = dd; r1 = rv;
                    bestCell = cid;
                  } else if (dd < d2) {
                    d2 = dd; r2 = rv;
                  }
                }
              }

              float2 diffR = r2 - r1;
              float diffLen = max(length(diffR), 0.0001);
              float2 edgeDir = diffR / diffLen;
              float edgeDist = dot(0.5 * (r1 + r2), edgeDir);

              float2 shardRnd = hash22(bestCell + float2(11.3, 7.1));
              float shardPresence = smoothstep(1.05 - crack * 1.05, 0.05, shardRnd.x * 0.65 + (1.0 - crackReach) * 0.65);

              float crackWidth = 0.024 + crack * 0.018;
              float sharpLine = (1.0 - smoothstep(0.0, crackWidth, edgeDist)) * crackReach * shardPresence;
              float wallGlow = (1.0 - smoothstep(0.0, crackWidth * 4.2, edgeDist)) * crackReach * shardPresence;

              float subCrack = 0.0;
              if (crack > 0.45) {
                float2 subP = (fragCoord + tilt * 10.0) * 0.032 + float2(fDeep.y, fDeep.z) * 0.25;
                float2 sn = floor(subP);
                float2 sf = fract(subP);
                float sd1 = 8.0;
                float sd2 = 8.0;
                for (int sj = -1; sj <= 1; sj++) {
                  for (int si = -1; si <= 1; si++) {
                    float2 sg = float2(float(si), float(sj));
                    float2 so = hash22(sn + sg + seedVec * 1.7);
                    float2 srv = sg + (0.15 + 0.70 * so) - sf;
                    float sdd = dot(srv, srv);
                    if (sdd < sd1) { sd2 = sd1; sd1 = sdd; }
                    else if (sdd < sd2) { sd2 = sdd; }
                  }
                }
                float sEdge = sqrt(sd2) - sqrt(sd1);
                subCrack = (1.0 - smoothstep(0.0, 0.042, sEdge)) * smoothstep(0.45, 0.95, crack) * crackReach * 0.65;
              }

              crackLine = clamp(sharpLine + subCrack * 0.75, 0.0, 1.0);
              crackHalo = clamp(wallGlow + subCrack * 0.55, 0.0, 1.0);
              crackNormal = edgeDir;
              shardMicroTilt = (shardRnd - 0.5) * (0.28 * crack * crackReach);
            }
          }
        }

        float normalGain = isFrozen ? 26.5 : 22.0;
        float2 nXY = float2(-grad.x * normalGain + inner3D.x, -grad.y * normalGain + inner3D.y);
        if (isFrozen) {
          nXY += shardMicroTilt + crackNormal * (crackLine * 1.95 + crackHalo * 0.48);
        }
        float3 N = normalize(float3(nXY.x, nXY.y, 1.0));

        float cosT = sqrt(max(1.0 - 0.42165626 * max(1.0 - N.z * N.z, 0.0), 0.0001));
        float snellK = 0.64935065 * N.z - cosT;
        float2 Txy = snellK * N.xy;
        float negTz = 0.64935065 - snellK * N.z;

        float slabDepth = (isFrozen ? bevel * (0.88 + 1.92 * edgeRim) : bevel * (0.62 + 1.38 * edgeRim))
          + (isFrozen ? 6.5 : 4.5) * innerDomeZ
          + (isFrozen ? 11.0 : 7.5) * clamp(hC * 0.45, 0.0, 1.0)
          + energy * (bevel * 0.58);
        float2 refractShift = (Txy / max(negTz, 0.28)) * slabDepth + tilt * (bevel * 0.24 * edgeRim + 2.4 * innerDomeZ + 1.0);

        if (isFrozen) {
          refractShift += frozenFacetGrad * (17.5 * (0.45 + 0.55 * frost) * (0.28 + 0.72 * frozenRimProx));
          if (crackHalo > 0.001) {
            refractShift += crackNormal * ((crackLine * 17.5 + crackHalo * 5.2) * (0.55 + 0.45 * crack));
          }
        }

        float slope = length(N.xy);
        float2 dispDir = N.xy / max(slope, 0.001);
        float clampedSlope = clamp(slope, 0.0, 1.0);
        float prismStrength = sqrt(clampedSlope * sqrt(max(clampedSlope, 0.0001)));
        float rimDispMask = 0.03 + 0.97 * edgeRim * edgeRim;
        float dispPx = prismStrength * (bevel * 0.16 + energy * bevel * 0.11) * rimDispMask;
        if (isFrozen) {
          dispPx += (frozenRidge * 4.2 + frozenDeep * 1.5) * (0.45 + 0.55 * frost) * (0.24 + 0.76 * frozenRimProx);
          dispPx += crackLine * 7.5 + crackHalo * 2.2;
        }

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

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
          float2 frostVec = tang * ((isFrozen ? (0.75 + energy * 0.8) : (1.8 + energy * 1.4)) * edgeMask);
          f1 = content.eval(clamp(baseCoord + frostVec, float2(0.0), maxCoord)).rgb;
          f2 = content.eval(clamp(baseCoord - frostVec, float2(0.0), maxCoord)).rgb;
          half3 frostedCenter = spectral * half(0.64) + (f1 + f2) * half(0.18);
          refracted = mix(spectral, frostedCenter, half(edgeMask * (isFrozen ? 0.12 : 0.36)));
        }

        half luma = dot(refracted, half3(0.299, 0.587, 0.114));
        refracted = clamp(mix(half3(luma), refracted, half(isFrozen ? 1.14 : 1.10)), half3(0.0), half3(1.0));

        half3 bloomAvg = (s0 + s2 + s4 + s6 + f1 + f2) * half(0.1666);
        half bloomLuma = dot(bloomAvg, half3(0.299, 0.587, 0.114));
        half bloomMask = smoothstep(half(0.58), half(0.96), bloomLuma);

        float Ry = 2.0 * N.z * N.y;
        float ndotv = clamp(N.z, 0.0, 1.0);
        float omvF = max(1.0 - ndotv, 0.0001);
        float omv2 = omvF * omvF;
        half fresnel = half(0.04 + 0.96 * mix(omv2 * sqrt(omvF), omv2 * omvF, 0.65));

        half envPitch = half(clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0));
        half envHorizon = half(exp2(-abs(Ry + tilt.y * 0.55) * 7.213475));
        half3 skyCol = isFrozen
          ? mix(half3(0.26, 0.54, 0.84), half3(0.96, 0.99, 1.0), envPitch)
          : mix(half3(0.32, 0.52, 0.76), half3(1.0, 0.99, 0.97), envPitch);
        half3 envColor = skyCol + half3(0.94, 0.99, 1.0) * (envHorizon * half(isFrozen ? 0.42 : 0.34));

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
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 5.2 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 5.2 + tilt.y * 2.6);
        half cn = half(max(0.0, 0.5 + 0.5 * cw1 * cw2));
        half cn2 = cn * cn;
        half causticNet = cn2 * cn * mix(half(1.0), cn, half(0.2));
        half caustic = half(clamp(-laplacian * 3.2 + float(causticNet) * 0.34, 0.0, 1.0) * (0.40 + energy * 0.75) * (0.28 + 0.72 * edgeRim));

        float outerEdgeW = max(1.6, bevel * 0.11);
        float innerGlowW = max(4.0, bevel * 0.48);
        half innerRimGlow = half(smoothstep(-innerGlowW, -outerEdgeW * 0.7, d) * (1.0 - smoothstep(-outerEdgeW * 0.7, 0.5, d)));
        half outerSpecularEdge = half(smoothstep(-outerEdgeW, -0.35, d) * (1.0 - smoothstep(-0.35, 0.55, d)));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.7 + tilt.x * 2.6 + tilt.y * 1.8 + (p.x - p.y) * 0.0045);

        half darkH = half(isDark);
        half reflScale = mix(half(0.24), half(0.18), darkH);
        half specScale = mix(half(0.46), half(0.40), darkH);
        half causticScale = mix(half(0.11), half(0.085), darkH);
        half iridScale = mix(half(0.048), half(0.040), darkH);

        half3 color = refracted;
        color += bloomAvg * (bloomMask * mix(half(0.11), half(0.085), darkH));
        color = mix(color, envColor, fresnel * reflScale);
        color += irid * ((fresnel * half(0.45) * half(edgeRim) + innerRimGlow * half(0.75)) * iridScale);
        color += half3(1.0, 0.99, 0.97) * (specPinpoint * specScale + specMid * half(0.068));
        color += half3(0.78, 0.92, 1.0) * (specBack * specScale * half(0.52) + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.14)) * (outerSpecularEdge * mix(half(0.28), half(0.22), darkH));

        if (isFrozen) {
          half fLvl = half(frost);
          half fRidge = half(frozenRidge);
          half fDeep = half(frozenDeep);
          half fCrust = half(frozenEdgeCrust);
          half fRim = half(frozenRimProx);
          half fRim2 = fRim * fRim;

          color = mix(color, bloomAvg, fCrust * fLvl * half(0.32));

          half3 glacialTint = mix(half3(0.86, 0.95, 1.0), half3(0.56, 0.80, 0.98), darkH);
          half3 deepGlacial = mix(half3(0.76, 0.91, 1.0), half3(0.36, 0.64, 0.88), darkH);
          color = mix(color, deepGlacial, fLvl * mix(half(0.015), half(0.025), darkH) + fDeep * mix(half(0.09), half(0.12), darkH));
          color = mix(color, glacialTint, fCrust * fLvl * mix(half(0.28), half(0.24), darkH));

          float tiltMag = clamp(length(tilt), 0.0, 1.35);
          float sweepPos = normXC * tilt.x + normY3.x * tilt.y;
          half tiltWave = half(exp2(-abs(sweepPos - 0.12) * 3.4) * (0.28 + 0.92 * clamp(tiltMag * 1.15, 0.0, 1.0)));

          float3 crystalN = normalize(float3(
            N.x + frozenFacetGrad.x * 1.95,
            N.y + frozenFacetGrad.y * 1.95,
            max(N.z, 0.22)
          ));
          half ch1 = half(max(0.0, dot(crystalN, halfVec1)));
          half ch2 = ch1 * ch1;
          half ch4 = ch2 * ch2;
          half ch8 = ch4 * ch4;
          half ch16 = ch8 * ch8;

          half cb1 = half(max(0.0, dot(crystalN, halfVec2)));
          half cb4 = (cb1 * cb1) * (cb1 * cb1);
          half cb8 = cb4 * cb4;

          half3 opalBloom = mix(half3(0.84, 0.96, 1.0), irid * half(0.62) + half3(0.48, 0.54, 0.60), half(0.38));
          half ridgeSpec = (ch16 * half(1.05) + cb8 * half(0.52)) * (half(0.58) + half(tiltMag) * half(0.85));
          half broadBloom = (ch4 * half(0.24) + tiltWave * half(0.55) + bloomMask * half(0.18))
            * (fRidge * half(0.65) + fDeep * half(0.32) + fCrust * half(0.58))
            * (half(0.14) + half(0.86) * fRim2);

          color += half3(0.96, 0.995, 1.0) * (fRidge * (half(0.03) + ridgeSpec * half(0.88)));
          color += (opalBloom + bloomAvg * half(0.26)) * (broadBloom * fLvl * mix(half(0.46), half(0.42), darkH));

          if (crackHalo > 0.001) {
            half cLine = half(crackLine);
            half cHalo = half(crackHalo);
            float3 crackWallN = normalize(float3(crackNormal.x * 0.86, crackNormal.y * 0.86, 0.51));
            half wDot1 = half(abs(dot(crackWallN, halfVec1)));
            half wDot2 = half(abs(dot(crackWallN, halfVec2)));
            half wallCatch = (wDot1 * wDot1 * wDot1 * wDot1) + (wDot2 * wDot2 * wDot2) * half(0.65);
            half tiltFlare = half(0.62) + half(tiltMag) * half(0.95) + tiltWave * half(0.70);

            color *= half(1.0) - cLine * half(0.26);
            half3 crackEdgeCol = mix(half3(0.96, 0.995, 1.0), irid * half(0.55) + half3(0.65, 0.72, 0.80), half(0.38));
            color += crackEdgeCol * (cLine * (half(0.46) + wallCatch * half(0.90) * tiltFlare));
            color += (opalBloom + half3(0.78, 0.94, 1.0) * half(0.35))
              * (cHalo * (half(0.14) + wallCatch * half(0.52)) * tiltFlare);
          }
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
  private var lastCrackQ = Int.MIN_VALUE
  private var lastCrackSeedQ = Int.MIN_VALUE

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
    val isFrozen = frost > 0.001f

    val effPhase = if (isFrozen) 2.35f else flowPhase
    val effInertia = if (isFrozen) inertia * 0.07f else inertia
    val effEnergy = if (isFrozen) energy * 0.05f else energy
    val crack = if (ultraMode && isFrozen) LiquidTiltTracker.currentCrackIntensity() else 0f
    val crackSeed = if (crack > 0.001f) LiquidTiltTracker.crackSeed else 0f

    val phaseScale = if (ultraMode) 128f else 32f
    val motionScale = if (ultraMode) 128f else 48f
    val phaseQ = (effPhase * phaseScale).roundToInt()
    val inertiaQ = (effInertia * motionScale).roundToInt()
    val energyQ = (effEnergy * motionScale).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()
    val frostQ = (frost * (if (ultraMode) 64f else 32f)).roundToInt()
    val crackQ = (crack * 64f).roundToInt()
    val crackSeedQ = (crackSeed * 100f).roundToInt()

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
      lastFrostQ == frostQ &&
      lastCrackQ == crackQ &&
      lastCrackSeedQ == crackSeedQ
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
        flowPhase = effPhase,
        inertia = effInertia,
        energy = effEnergy,
        primaryR = primaryR,
        primaryG = primaryG,
        primaryB = primaryB,
        isDark = isDark,
        tx = tx,
        ty = ty,
        frost = frost,
        crack = crack,
        crackSeed = crackSeed,
        phaseQ = phaseQ,
        inertiaQ = inertiaQ,
        energyQ = energyQ,
        tiltXQ = tiltXQ,
        tiltYQ = tiltYQ,
        frostQ = frostQ,
        crackQ = crackQ,
        crackSeedQ = crackSeedQ
      )
    } else {
      LiquidShaderPool.getOrBuildStandardRimEffect(
        totalWidthPx = totalWidthPx,
        totalHeightPx = totalHeightPx,
        cardWidthPx = cardWidthPx,
        cardHeightPx = cardHeightPx,
        bleedXPx = bleedXPx,
        bleedYPx = bleedYPx,
        cornerRadiusPx = cornerRadiusPx,
        rimWidthPx = rimWidthPx,
        flowPhase = effPhase,
        inertia = effInertia,
        energy = effEnergy,
        primaryR = primaryR,
        primaryG = primaryG,
        primaryB = primaryB,
        isDark = isDark,
        frost = frost,
        phaseQ = phaseQ,
        inertiaQ = inertiaQ,
        energyQ = energyQ,
        frostQ = frostQ
      )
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
    lastCrackQ = crackQ
    lastCrackSeedQ = crackSeedQ
    lastEffect = built
    return built
  }

  companion object {
    // Оптимизированный базовый ободок настроек (2 сэмпла вместо 3, 2 триг. ops, реалистичный ледяной край)
    internal const val SETTINGS_RIM_REFLECTION_AGSL = """
      uniform shader content;
      uniform float4 uBounds;  // (totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      uniform float4 uShape;   // (bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      uniform float4 uFluid;   // (flowPhase, inertia, energy, isDark)
      uniform float3 uPrimary; // (primaryR, primaryG, primaryB)
      uniform float4 uLight1;  // (halfVec1.xyz, frost)
      uniform float4 uLight2;  // (halfVec2.xyz, 0)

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

        float flowPhase = uFluid.x;
        float inertia = uFluid.y;
        float energy = uFluid.z;
        float isDark = uFluid.w;
        float frost = uLight1.w;
        bool isFrozen = frost > 0.001;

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

        float2 wv = sin(float2(
          fragCoord.x * 0.038 + fragCoord.y * 0.022 + flowPhase * 0.85,
          fragCoord.x * 0.024 - fragCoord.y * 0.034 + flowPhase * 0.55 + 1.5707963
        ));
        float2 viscousWarp = float2(
          wv.x * (isFrozen ? (4.6 + frost * 2.8) : (2.2 + energy * 4.2)),
          wv.y * (isFrozen ? (3.8 + frost * 2.4) : (1.8 + energy * 3.6)) - inertia * 9.5
        );

        float verticalEmphasis = 0.42 + 0.58 * abs(edgeN.y);
        float reach = (13.0 + rimT * 24.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half darkH = half(isDark);
        half3 dynPrimary = half3(uPrimary);
        half3 fallbackCol = mix(half3(0.95, 0.93, 0.92), half3(0.10, 0.11, 0.14), darkH);
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.18));

        // 2 сэмпла вместо 3 (фон уже даунсэмплирован аппаратным билинейным фильтром)
        float spread = 3.0 + (1.0 - rimT) * 3.6 + energy * 1.8;
        float2 tang = float2(-edgeN.y, edgeN.x);
        half3 c0 = sampleSafe(sampleCenter + tang * spread, maxCoord, fallbackCol);
        half3 c1 = sampleSafe(sampleCenter - tang * spread, maxCoord, fallbackCol);
        half3 reflected = (c0 + c1) * half(0.50);

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.28)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wv.x * (isFrozen ? 0.24 : 0.12),
          edgeN.y * (0.48 + rimT * 0.52) + wv.y * (isFrozen ? 0.24 : 0.12),
          1.0 - rimT * 0.52
        ));

        half t1 = half(max(0.0, dot(surfN, uLight1.xyz)));
        half t2 = t1 * t1;
        half t4 = t2 * t2;
        half t8 = t4 * t4;
        half specTop = (t8 * t8) * t8;

        half b1 = half(max(0.0, dot(surfN, uLight2.xyz)));
        half b2 = b1 * b1;
        half b4 = b2 * b2;
        half b8 = b4 * b4;
        half specBottom = (b8 * b8) * b2;

        half rimTH = half(rimT);
        half fresnel = rimTH * half(sqrt(max(rimT, 0.0001)));
        half hairline = half(smoothstep(-1.9, -0.30, d) * outerMask);
        half rimMaskH = half(rimMask);

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.15) + half(0.07) * (half(1.0) - rimTH));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.20));
        half specPower = mix(half(0.41), half(0.315), darkH);

        half3 finalRgb = tintedRefl
          + specColor * (specTop * specPower + specBottom * specPower * half(0.52))
          + mix(half3(1.0), dynPrimary, half(0.30)) * (hairline * mix(half(0.22), half(0.16), darkH));

        half baseAlpha = mix(half(0.68), half(0.76), darkH);
        half finalAlpha = clamp(
          rimMaskH * (half(0.18) + fresnel * baseAlpha) + hairline * half(0.21) + (specTop + specBottom * half(0.5)) * rimMaskH * half(0.19),
          half(0.0),
          half(0.92)
        );

        if (isFrozen) {
          float2 fp = fragCoord * 0.11 + wv * 1.1;
          float2 cs = abs(sin(float2(fp.x + fp.y * 0.65, fp.x * 0.55 - fp.y * 1.15)));
          half iceRidge = half(1.0 - min(cs.x, cs.y));
          iceRidge = iceRidge * iceRidge;
          half outerBias = rimTH * rimTH;
          half fLvl = half(frost);

          half3 rimIce = mix(half3(0.86, 0.95, 1.0), half3(0.58, 0.82, 0.99), darkH);
          finalRgb = mix(finalRgb, rimIce, fLvl * (half(0.06) + iceRidge * half(0.20)) * outerBias);
          finalRgb += half3(0.96, 0.995, 1.0) * ((hairline * half(0.42) + specTop * half(0.55)) * iceRidge * outerBias * fLvl);
          finalAlpha = clamp(finalAlpha + rimMaskH * iceRidge * outerBias * fLvl * half(0.14), half(0.0), half(0.96));
        }

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * finalAlpha, finalAlpha);
      }
    """

    internal const val LIQUID_CAPSULE_ULTRA_RIM_AGSL = """
      uniform shader content;
      uniform float4 uBounds;  // (totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      uniform float4 uShape;   // (bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      uniform float4 uFluid;   // (flowPhase, inertia, energy, isDark)
      uniform float3 uPrimary; // (primaryR, primaryG, primaryB)
      uniform float2 uTilt;    // (tiltX, tiltY)
      uniform float4 uFrozen;  // (frost, crackIntensity, crackSeed, 0)

      float2 hash22(float2 p) {
        float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
        p3 += dot(p3, p3.yzx + 33.33);
        return fract((p3.xx + p3.yz) * p3.zy);
      }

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
        float ultraRimWidth = rimWidth * 1.24;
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
        float2 tilt = uTilt;
        float frost = uFrozen.x;
        float crack = uFrozen.y;
        float crackSeed = uFrozen.z;
        bool isFrozen = frost > 0.001;

        float3 l1 = normalize(float3(-0.34 + tilt.x * 0.90, -0.74 + inertia * 0.30 + tilt.y * 0.76, 0.80));
        float3 halfVec1 = normalize(l1 + float3(0.0, 0.0, 1.0));
        float3 l2 = normalize(float3(0.38 - tilt.x * 0.76, 0.76 - inertia * 0.25 - tilt.y * 0.66, 0.68));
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

        float waveTiltMult = isFrozen ? 0.0 : 1.0;
        float4 rimWaves = sin(float4(
          fragCoord.x * 0.046 + flowPhase * 1.05 + tilt.x * 2.4 * waveTiltMult,
          fragCoord.y * 0.038 - flowPhase * 0.78 + tilt.y * 2.1 * waveTiltMult + 1.5707963,
          fragCoord.x * 0.030 - fragCoord.y * 0.036 + flowPhase * 0.70 + 1.5707963,
          fragCoord.x * 0.085 + fragCoord.y * 0.068 - flowPhase * 1.35
        ));
        float w1 = rimWaves.x * rimWaves.y;
        float w2 = rimWaves.z;
        float w3 = rimWaves.w * 0.45;
        float2 viscousWarp = float2(
          (w1 + w3 * 0.5) * (isFrozen ? (6.8 + frost * 4.2) : (4.0 + energy * 7.0)) + tilt.x * 13.0 * waveTiltMult,
          (w2 + w3 * 0.5) * (isFrozen ? (5.6 + frost * 3.6) : (3.2 + energy * 6.0)) - inertia * 16.0 + tilt.y * 11.0 * waveTiltMult
        );

        float rimCrack = 0.0;
        float2 rimCrackDir = edgeN;
        if (isFrozen && crack > 0.001) {
          float2 cp = fragCoord * 0.022 + float2(w1, w2) * 0.35;
          float2 cn = floor(cp);
          float2 cf = fract(cp);
          float2 sv = float2(crackSeed * 2.1, crackSeed * 3.7);
          float cd1 = 8.0;
          float cd2 = 8.0;
          float2 cr1 = float2(0.0);
          float2 cr2 = float2(0.0);
          for (int j = -1; j <= 1; j++) {
            for (int i = -1; i <= 1; i++) {
              float2 cg = float2(float(i), float(j));
              float2 co = hash22(cn + cg + sv);
              float2 crv = cg + (0.14 + 0.72 * co) - cf;
              float cdd = dot(crv, crv);
              if (cdd < cd1) {
                cd2 = cd1; cr2 = cr1;
                cd1 = cdd; cr1 = crv;
              } else if (cdd < cd2) {
                cd2 = cdd; cr2 = crv;
              }
            }
          }
          float2 cdiff = cr2 - cr1;
          rimCrackDir = cdiff / max(length(cdiff), 0.0001);
          float cEdge = dot(0.5 * (cr1 + cr2), rimCrackDir);
          rimCrack = (1.0 - smoothstep(0.0, 0.045 + crack * 0.025, cEdge)) * crack;
          viscousWarp += rimCrackDir * (rimCrack * 12.5);
        }

        float verticalEmphasis = 0.48 + 0.52 * abs(edgeN.y);
        float reach = (18.0 + rimT * 36.0) * verticalEmphasis;
        float2 sampleCenter = fragCoord + edgeN * (-d + reach) + viscousWarp;

        float2 maxCoord = max(resolution - float2(2.0), float2(1.0));
        half darkH = half(isDark);
        half3 dynPrimary = half3(uPrimary);
        half3 fallbackCol = mix(half3(0.95, 0.94, 0.93), half3(0.09, 0.11, 0.14), darkH);
        fallbackCol = mix(fallbackCol, dynPrimary, half(0.22));

        float spread = 4.0 + (1.0 - rimT) * 5.2 + energy * 3.0;
        float prismShift = 1.6 + rimT * 1.9 + energy * 1.2 + (isFrozen ? (frost * 1.9 + rimCrack * 4.4) : 0.0);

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
        half prismMix = half(0.10) + rimTH * rimTH * half(0.28) + half(rimCrack * 0.38);
        reflected = half3(
          mix(reflected.r, rEdge, prismMix),
          reflected.g,
          mix(reflected.b, bEdge, prismMix)
        );

        half luma = dot(reflected, half3(0.299, 0.587, 0.114));
        reflected = clamp(mix(half3(luma), reflected, half(1.36)), half3(0.0), half3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.60 + rimT * 0.62) + w1 * (isFrozen ? 0.34 : 0.16) + rimCrackDir.x * rimCrack * 0.95,
          edgeN.y * (0.60 + rimT * 0.62) + w2 * (isFrozen ? 0.34 : 0.16) + rimCrackDir.y * rimCrack * 0.95,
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

        float iridPhase = (p.x * 0.012 + p.y * 0.012) + flowPhase * 0.65 + tilt.x * 3.0 + tilt.y * 1.8;
        half3 rimIrid = half3(0.5 + 0.5 * cos(6.28318 * (iridPhase + float3(0.0, 0.33, 0.67))));

        half fresnel = half(rimT * sqrt(sqrt(max(rimT, 0.0001))));
        half hairline = half(smoothstep(-1.75, -0.25, d) * outerMask);
        half rimMaskH = half(rimMask);

        half3 tintedRefl = mix(reflected, dynPrimary, half(0.12) + half(0.06) * (half(1.0) - rimTH));
        half3 specColor = mix(half3(1.0, 0.99, 0.98), dynPrimary, half(0.15));
        half specPower = mix(half(0.54), half(0.44), darkH);

        half3 finalRgb = tintedRefl
          + rimIrid * ((hairline * half(0.09) + rimMaskH * half(0.03)) * mix(half(0.85), half(0.75), darkH))
          + specColor * (specSharp * specPower + specBroad * half(0.10) + specBottom * specPower * half(0.48))
          + mix(half3(1.0), dynPrimary, half(0.22)) * (hairline * mix(half(0.26), half(0.19), darkH));

        half baseAlpha = mix(half(0.82), half(0.88), darkH);
        half finalAlpha = clamp(
          rimMaskH * (half(0.24) + fresnel * baseAlpha) + hairline * half(0.30) + (specSharp + specBottom * half(0.5)) * rimMaskH * half(0.27),
          half(0.0),
          half(0.96)
        );

        if (isFrozen) {
          float2 fpDeep = (fragCoord + tilt * 15.0 + edgeN * 6.0) * 0.095 + float2(w1, w2) * 1.1;
          half iceVein = half(clamp(1.0 - abs(sin(fpDeep.x + cos(fpDeep.y * 1.15))), 0.0, 1.0));
          half iceRidge = iceVein * iceVein;
          half outerBias = rimTH * rimTH;

          half fLvl = half(frost);
          half tiltMagH = half(clamp(length(tilt), 0.0, 1.35));
          half tiltBoost = half(0.55) + tiltMagH * half(0.90);
          half rimBloom = (specSharp * half(0.75) + specBroad * half(0.42) + hairline * half(0.48)) * tiltBoost;

          half3 glacialRim = mix(half3(0.86, 0.95, 1.0), half3(0.58, 0.82, 0.99), darkH);
          finalRgb = mix(finalRgb, glacialRim, fLvl * (half(0.05) + iceRidge * half(0.18)) * outerBias);
          finalRgb += mix(half3(0.94, 0.99, 1.0), rimIrid, half(0.34)) * (rimBloom * (half(0.20) + iceRidge * half(0.80)) * outerBias * fLvl);

          if (rimCrack > 0.001) {
            half rc = half(rimCrack);
            finalRgb += mix(half3(0.98, 0.995, 1.0), rimIrid, half(0.30)) * (rc * (half(0.55) + tiltBoost * half(0.55)));
            finalAlpha = clamp(finalAlpha + rimMaskH * rc * half(0.22), half(0.0), half(0.98));
          }
        }

        finalRgb = clamp(finalRgb, half3(0.0), half3(1.0));
        return half4(finalRgb * finalAlpha, finalAlpha);
      }
    """
  }
}
