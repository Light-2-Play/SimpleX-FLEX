package chat.simplex.common.platform

import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import java.io.File
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.roundToInt
import kotlin.math.sqrt

private class DesktopUltraFluidEffectCache {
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

private class DesktopUltraRimEffectCache {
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

private object DesktopLiquidShaderPool {
  @Volatile private var stdFluidEffect: RuntimeEffect? = null
  @Volatile private var stdFluidAttempted = false
  @Volatile var stdFluidFailed = false

  @Volatile private var stdRimEffect: RuntimeEffect? = null
  @Volatile private var stdRimAttempted = false
  @Volatile var stdRimFailed = false

  @Volatile private var ultraFluidEffect: RuntimeEffect? = null
  @Volatile var ultraFluidFailed = false

  @Volatile private var ultraRimEffect: RuntimeEffect? = null
  @Volatile var ultraRimFailed = false

  @Volatile private var ultraActive = false

  private val blurCache = AtomicReferenceArray<ImageFilter?>(129)
  private val ultraFluidEffectCache = DesktopUltraFluidEffectCache()
  private val ultraRimEffectCache = DesktopUltraRimEffectCache()

  init {
    runCatching {
      val oldLock = File(File(getAppFilePath("flex_settings_dir")), "liquid_shader_probe.lock")
      if (oldLock.exists()) oldLock.delete()
    }
    LiquidCapsuleConfig.onUltraModeChanged = { enabled ->
      if (!enabled) {
        releaseUltra()
      }
    }
  }

  val isSoftwareRenderer: Boolean
    get() = System.getProperty("skiko.renderApi", "").uppercase().contains("SOFTWARE")

  val isUltraLoaded: Boolean
    get() = ultraActive || ultraFluidEffect != null || ultraRimEffect != null

  fun releaseUltra() {
    ultraActive = false
    ultraFluidEffect = null
    ultraRimEffect = null
    ultraFluidEffectCache.clear()
    ultraRimEffectCache.clear()
  }

  fun blurKeyFor(radiusPx: Float): Int =
    (radiusPx.coerceIn(1.5f, 64f) * 2f).roundToInt().coerceIn(3, 128)

  fun getCachedBlurByKey(key: Int): ImageFilter {
    val clampedKey = key.coerceIn(3, 128)
    blurCache.get(clampedKey)?.let { return it }
    val r = clampedKey * 0.5f
    val sigma = (0.57735f * r + 0.5f).coerceAtLeast(1.0f)
    val created = ImageFilter.makeBlur(sigma, sigma, FilterTileMode.CLAMP)
    return if (blurCache.compareAndSet(clampedKey, null, created)) {
      created
    } else {
      blurCache.get(clampedKey) ?: created
    }
  }

  fun getStandardFluidEffect(sksl: String): RuntimeEffect? {
    if (stdFluidFailed || isSoftwareRenderer) return null
    if (stdFluidAttempted) return stdFluidEffect
    return synchronized(this) {
      if (!stdFluidAttempted) {
        stdFluidAttempted = true
        stdFluidEffect = try {
          RuntimeEffect.makeForShader(sksl)
        } catch (_: Throwable) {
          stdFluidFailed = true
          null
        }
      }
      stdFluidEffect
    }
  }

  fun getStandardRimEffect(sksl: String): RuntimeEffect? {
    if (stdRimFailed || isSoftwareRenderer) return null
    if (stdRimAttempted) return stdRimEffect
    return synchronized(this) {
      if (!stdRimAttempted) {
        stdRimAttempted = true
        stdRimEffect = try {
          RuntimeEffect.makeForShader(sksl)
        } catch (_: Throwable) {
          stdRimFailed = true
          null
        }
      }
      stdRimEffect
    }
  }

  fun getUltraFluidEffect(ultraMode: Boolean, sksl: String): RuntimeEffect? {
    if (!ultraMode || ultraFluidFailed || isSoftwareRenderer) {
      if (!ultraMode && isUltraLoaded) releaseUltra()
      return null
    }
    ultraActive = true
    ultraFluidEffect?.let { return it }
    return synchronized(this) {
      ultraFluidEffect ?: try {
        RuntimeEffect.makeForShader(sksl).also { ultraFluidEffect = it }
      } catch (_: Throwable) {
        ultraFluidFailed = true
        null
      }
    }
  }

  fun getUltraRimEffect(ultraMode: Boolean, sksl: String): RuntimeEffect? {
    if (!ultraMode || ultraRimFailed || isSoftwareRenderer) {
      if (!ultraMode && isUltraLoaded) releaseUltra()
      return null
    }
    ultraActive = true
    ultraRimEffect?.let { return it }
    return synchronized(this) {
      ultraRimEffect ?: try {
        RuntimeEffect.makeForShader(sksl).also { ultraRimEffect = it }
      } catch (_: Throwable) {
        ultraRimFailed = true
        null
      }
    }
  }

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
    if (ultraFluidFailed || isSoftwareRenderer) return null
    val darkBit = if (isDark > 0.5f) 1 else 0
    ultraFluidEffectCache.get(
      widthPx, heightPx, cornerRadiusPx, blurKey,
      phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ
    )?.let { return it }

    val ultra = getUltraFluidEffect(true, WaterGlassShaderHolder.LIQUID_CAPSULE_ULTRA_SKSL) ?: return null
    val blurFilter = getCachedBlurByKey(blurKey)
    val built = try {
      val builder = RuntimeShaderBuilder(ultra)
      builder.uniform("uGeom", widthPx, heightPx, cornerRadiusPx, isDark)
      builder.uniform("uFluid", flowPhase, inertia, velocity, energy)
      builder.uniform("uTilt", tx, ty)
      builder.uniform("uFrozen", frost, crack, crackSeed, 0f)
      ImageFilter.makeRuntimeShader(builder, "content", blurFilter).asComposeRenderEffect()
    } catch (_: Throwable) {
      ultraFluidFailed = true
      null
    }

    if (built != null) {
      ultraFluidEffectCache.put(
        widthPx, heightPx, cornerRadiusPx, blurKey,
        phaseQ, inertiaQ, velocityQ, energyQ, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ,
        built
      )
    }
    return built
  }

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
    if (ultraRimFailed || isSoftwareRenderer) return null
    val darkBit = if (isDark > 0.5f) 1 else 0
    val rgbPacked = ((primaryR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
      ((primaryG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
      (primaryB * 255f).roundToInt().coerceIn(0, 255)

    ultraRimEffectCache.get(
      totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx,
      bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx,
      phaseQ, inertiaQ, energyQ, rgbPacked, darkBit, tiltXQ, tiltYQ, frostQ, crackQ, crackSeedQ
    )?.let { return it }

    val ultra = getUltraRimEffect(true, SettingsRimShaderHolder.LIQUID_CAPSULE_ULTRA_RIM_SKSL) ?: return null
    val built = try {
      val builder = RuntimeShaderBuilder(ultra)
      builder.uniform("uBounds", totalWidthPx, totalHeightPx, cardWidthPx, cardHeightPx)
      builder.uniform("uShape", bleedXPx, bleedYPx, cornerRadiusPx, rimWidthPx)
      builder.uniform("uFluid", flowPhase, inertia, energy, isDark)
      builder.uniform("uPrimary", primaryR, primaryG, primaryB)
      builder.uniform("uTilt", tx, ty)
      builder.uniform("uFrozen", frost, crack, crackSeed, 0f)
      ImageFilter.makeRuntimeShader(builder, "content", null).asComposeRenderEffect()
    } catch (_: Throwable) {
      ultraRimFailed = true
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
}

private inline fun computeDesktopLightHalfVec(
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
    runCatching { SeasonalThemesConfig.refreshDateWindow() }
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

  private val halfVecBuf = FloatArray(3)

  actual val supportsRealBlur: Boolean = true

  actual val supportsFluidShader: Boolean
    get() = DesktopLiquidShaderPool.getStandardFluidEffect(VISCOUS_FLUID_SKSL) != null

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
    if (!widthPx.isFinite() || !heightPx.isFinite() || widthPx <= 2f || heightPx <= 2f) return null

    if (!ultraMode && DesktopLiquidShaderPool.isUltraLoaded) {
      DesktopLiquidShaderPool.releaseUltra()
    }

    val tx = if (ultraMode) LiquidCapsuleConfig.tiltX else 0f
    val ty = if (ultraMode) LiquidCapsuleConfig.tiltY else 0f
    val frost = FrozenHolidayConfig.effectiveFrostLevel
    val isFrozenUltra = ultraMode && frost > 0.001f

    val effPhase = if (isFrozenUltra) 2.35f else flowPhase
    val effInertia = if (isFrozenUltra) inertia * 0.06f else inertia
    val effVelocity = if (isFrozenUltra) velocity * 0.04f else velocity
    val effEnergy = if (isFrozenUltra) energy * 0.05f else energy
    val crack = if (isFrozenUltra) LiquidCapsuleConfig.crackIntensity else 0f
    val crackSeed = if (crack > 0.001f) LiquidCapsuleConfig.crackSeed else 0f

    val effectiveRadius = (if (ultraMode) blurRadiusPx * 0.63f else blurRadiusPx).coerceAtLeast(1.5f)
    val blurKey = DesktopLiquidShaderPool.blurKeyFor(effectiveRadius)

    val isLargeSurface = widthPx * heightPx > 350_000f
    val phaseScale = when {
      isLargeSurface && effEnergy < 0.01f -> 20f
      ultraMode -> 128f
      else -> 64f
    }
    val tiltScale = if (isLargeSurface && effEnergy < 0.01f) 48f else 128f
    val phaseQ = (effPhase * phaseScale).roundToInt()
    val inertiaQ = (effInertia * 128f).roundToInt()
    val velocityQ = (effVelocity * 128f).roundToInt()
    val energyQ = (effEnergy * 128f).roundToInt()
    val tiltXQ = (tx * tiltScale).roundToInt()
    val tiltYQ = (ty * tiltScale).roundToInt()
    val frostQ = (frost * 64f).roundToInt()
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

    val blurFilter = DesktopLiquidShaderPool.getCachedBlurByKey(blurKey)
    val ultraBuilt: RenderEffect? = if (ultraMode) {
      DesktopLiquidShaderPool.getOrBuildUltraFluidEffect(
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
      )
    } else null

    val built: RenderEffect = ultraBuilt ?: run {
      val fluid = DesktopLiquidShaderPool.getStandardFluidEffect(VISCOUS_FLUID_SKSL)
      if (fluid != null) {
        try {
          val builder = RuntimeShaderBuilder(fluid)
          builder.uniform("resolution", widthPx, heightPx)
          builder.uniform("cornerRadius", cornerRadiusPx)
          builder.uniform("flowPhase", flowPhase)
          builder.uniform("inertia", inertia)
          builder.uniform("velocity", velocity)
          builder.uniform("energy", energy)
          builder.uniform("isDark", isDark)
          builder.uniform("frost", frost)
          computeDesktopLightHalfVec(-0.35f, -0.68f + inertia * 0.20f, 0.85f, halfVecBuf)
          builder.uniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          computeDesktopLightHalfVec(0.45f, 0.72f - inertia * 0.16f, 0.65f, halfVecBuf)
          builder.uniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          ImageFilter.makeRuntimeShader(builder, "content", blurFilter).asComposeRenderEffect()
        } catch (_: Throwable) {
          DesktopLiquidShaderPool.stdFluidFailed = true
          blurFilter.asComposeRenderEffect()
        }
      } else {
        blurFilter.asComposeRenderEffect()
      }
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
    internal const val VISCOUS_FLUID_SKSL = """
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

      float4 main(float2 fragCoord) {
        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float r = min(cornerRadius, min(halfSize.x, halfSize.y));
        float2 pC = fragCoord - halfSize;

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

        float slope = length(N.xy);
        float2 refractVec = -N.xy * (14.5 + energy * 10.5);
        float disp = slope * (1.25 + energy * 1.15);
        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractVec;

        float3 refracted;
        if (disp < 0.32) {
          refracted = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
        } else {
          float2 dispVec = N.xy * disp;
          float rCh = content.eval(clamp(baseCoord + dispVec, float2(0.0), maxCoord)).r;
          float gCh = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).g;
          float bCh = content.eval(clamp(baseCoord - dispVec, float2(0.0), maxCoord)).b;
          refracted = float3(rCh, gCh, bCh);
        }

        float ndotv = clamp(N.z, 0.0, 1.0);
        float oneMinusV = 1.0 - ndotv;
        float fresnel = 0.04 + 0.96 * (oneMinusV * oneMinusV * oneMinusV);

        float envGrad = clamp(-Ry * 0.5 + 0.5, 0.0, 1.0);
        float3 envColor = mix(float3(0.45, 0.58, 0.72), float3(1.0, 0.99, 0.98), envGrad);

        float h1 = max(0.0, dot(N, halfVec1));
        float h1_2 = h1 * h1;
        float h1_4 = h1_2 * h1_2;
        float h1_8 = h1_4 * h1_4;
        float h1_16 = h1_8 * h1_8;
        float specSharp = (h1_16 * h1_16) * h1_8 * h1_2;
        float specBroad = h1_8 * h1;

        float h2 = max(0.0, dot(N, halfVec2));
        float h2_2 = h2 * h2;
        float h2_4 = h2_2 * h2_2;
        float h2_8 = h2_4 * h2_4;
        float specRim = (h2_8 * h2_8) * h2_4;

        float negLap = (24.0 * domeU * invEdge * invEdge) * domeWeight + swell * swellWeight * 0.018;
        float caustic = clamp(negLap * 2.4, 0.0, 1.0) * (0.35 + energy * 0.65);
        float depthShade = 0.94 + 0.08 * clamp(hC * 0.5, 0.0, 1.0);

        float reflScale = mix(0.315, 0.21, isDark);
        float specScale = mix(0.435, 0.33, isDark);
        float causticScale = mix(0.112, 0.075, isDark);

        float3 color = refracted * depthShade;
        color = mix(color, envColor, fresnel * reflScale);
        color += float3(1.0, 0.99, 0.97) * (specSharp * specScale + specBroad * 0.06);
        color += float3(0.82, 0.92, 1.0) * (specRim * specScale * 0.45 + caustic * causticScale);

        if (frost > 0.001) {
          float3 iceCol = mix(float3(0.88, 0.95, 1.0), float3(0.66, 0.84, 0.98), isDark);
          float3 crystalCol = mix(float3(0.97, 0.99, 1.0), float3(0.86, 0.95, 1.0), isDark);
          float globalChill = frost * mix(0.06, 0.09, isDark);
          color = mix(color, iceCol, globalChill + frostMask * mix(0.42, 0.36, isDark));
          color += crystalCol * (frostVein * (0.28 + specSharp * 0.45 + specBroad * 0.18));
        }

        return float4(clamp(color, float3(0.0), float3(1.0)), 1.0);
      }
    """

       internal const val LIQUID_CAPSULE_ULTRA_SKSL = """
      uniform shader content;
      uniform float4 uGeom;
      uniform float4 uFluid;
      uniform float2 uTilt;
      uniform float4 uFrozen;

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

      float3 thinFilmIridescence(float cosTheta, float phase) {
        float opd = 3.2 * cosTheta + phase * 0.42;
        return 0.5 + 0.5 * cos(6.28318 * (opd + float3(0.0, 0.33, 0.67)));
      }

      float4 main(float2 fragCoord) {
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

        float3 s0, s2, s3, s4, s6, spectral;
        if (dispPx < 0.22) {
          s3 = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
          s0 = s3; s2 = s3; s4 = s3; s6 = s3;
          spectral = s3;
        } else if (dispPx < 1.15) {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,            float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis, float2(0.0), maxCoord)).rgb;
          s2 = mix(s3, s0, 0.35);
          s4 = mix(s3, s6, 0.35);
          spectral = float3(
            s0.r * 0.70 + s3.r * 0.30,
            s0.g * 0.18 + s3.g * 0.64 + s6.g * 0.18,
            s3.b * 0.30 + s6.b * 0.70
          );
        } else {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis,        float2(0.0), maxCoord)).rgb;
          float3 s1 = content.eval(clamp(baseCoord + dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s2 = content.eval(clamp(baseCoord + dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,                   float2(0.0), maxCoord)).rgb;
          s4 = content.eval(clamp(baseCoord - dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          float3 s5 = content.eval(clamp(baseCoord - dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis,        float2(0.0), maxCoord)).rgb;

          spectral =
            s0 * float3(0.38, 0.00, 0.00) +
            s1 * float3(0.32, 0.14, 0.00) +
            s2 * float3(0.20, 0.26, 0.00) +
            s3 * float3(0.10, 0.34, 0.08) +
            s4 * float3(0.00, 0.20, 0.26) +
            s5 * float3(0.00, 0.06, 0.38) +
            s6 * float3(0.00, 0.00, 0.28);
        }

        float3 f1 = s3;
        float3 f2 = s3;
        float3 refracted = spectral;
        if (edgeMask > 0.001) {
          float2 tang = float2(-dispDir.y, dispDir.x);
          float2 frostVec = tang * ((isFrozen ? (0.75 + energy * 0.8) : (1.8 + energy * 1.4)) * edgeMask);
          f1 = content.eval(clamp(baseCoord + frostVec, float2(0.0), maxCoord)).rgb;
          f2 = content.eval(clamp(baseCoord - frostVec, float2(0.0), maxCoord)).rgb;
          float3 frostedCenter = spectral * 0.64 + (f1 + f2) * 0.18;
          refracted = mix(spectral, frostedCenter, edgeMask * (isFrozen ? 0.12 : 0.36));
        }

        float luma = dot(refracted, float3(0.299, 0.587, 0.114));
        refracted = clamp(mix(float3(luma), refracted, isFrozen ? 1.14 : 1.10), float3(0.0), float3(1.0));

        float3 bloomAvg = (s0 + s2 + s4 + s6 + f1 + f2) * 0.1666;
        float bloomLuma = dot(bloomAvg, float3(0.299, 0.587, 0.114));
        float bloomMask = smoothstep(0.58, 0.96, bloomLuma);

        float Ry = 2.0 * N.z * N.y;
        float ndotv = clamp(N.z, 0.0, 1.0);
        float omvF = max(1.0 - ndotv, 0.0001);
        float omv2 = omvF * omvF;
        float fresnel = 0.04 + 0.96 * mix(omv2 * sqrt(omvF), omv2 * omvF, 0.65);

        float envPitch = clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0);
        float envHorizon = exp2(-abs(Ry + tilt.y * 0.55) * 7.213475);
        float3 skyCol = isFrozen
          ? mix(float3(0.26, 0.54, 0.84), float3(0.96, 0.99, 1.0), envPitch)
          : mix(float3(0.32, 0.52, 0.76), float3(1.0, 0.99, 0.97), envPitch);
        float3 envColor = skyCol + float3(0.94, 0.99, 1.0) * (envHorizon * (isFrozen ? 0.42 : 0.34));

        float h1 = max(0.0, dot(N, halfVec1));
        float h1_2 = h1 * h1;
        float h1_4 = h1_2 * h1_2;
        float h1_8 = h1_4 * h1_4;
        float h1_16 = h1_8 * h1_8;
        float specPinpoint = (h1_16 * h1_16) * h1_16 * h1_4 * h1_2;
        float specMid = h1_8 * h1_2 * h1;

        float h2 = max(0.0, dot(N, halfVec2));
        float h2_2 = h2 * h2;
        float h2_4 = h2_2 * h2_2;
        float h2_8 = h2_4 * h2_4;
        float specBack = (h2_8 * h2_8) * h2_4;

        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 5.2 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 5.2 + tilt.y * 2.6);
        float cn = max(0.0, 0.5 + 0.5 * cw1 * cw2);
        float cn2 = cn * cn;
        float causticNet = cn2 * cn * mix(1.0, cn, 0.2);
        float caustic = clamp(-laplacian * 3.2 + causticNet * 0.34, 0.0, 1.0) * (0.40 + energy * 0.75) * (0.28 + 0.72 * edgeRim);

        float outerEdgeW = max(1.6, bevel * 0.11);
        float innerGlowW = max(4.0, bevel * 0.48);
        float innerRimGlow = smoothstep(-innerGlowW, -outerEdgeW * 0.7, d) * (1.0 - smoothstep(-outerEdgeW * 0.7, 0.5, d));
        float outerSpecularEdge = smoothstep(-outerEdgeW, -0.35, d) * (1.0 - smoothstep(-0.35, 0.55, d));
        float3 irid = thinFilmIridescence(ndotv, flowPhase * 0.7 + tilt.x * 2.6 + tilt.y * 1.8 + (p.x - p.y) * 0.0045);

        float reflScale = mix(0.24, 0.18, isDark);
        float specScale = mix(0.46, 0.40, isDark);
        float causticScale = mix(0.11, 0.085, isDark);
        float iridScale = mix(0.048, 0.040, isDark);

        float3 color = refracted;
        color += bloomAvg * (bloomMask * mix(0.11, 0.085, isDark));
        color = mix(color, envColor, fresnel * reflScale);
        color += irid * ((fresnel * 0.45 * edgeRim + innerRimGlow * 0.75) * iridScale);
        color += float3(1.0, 0.99, 0.97) * (specPinpoint * specScale + specMid * 0.068);
        color += float3(0.78, 0.92, 1.0) * (specBack * specScale * 0.52 + caustic * causticScale);
        color += mix(float3(1.0), irid, 0.14) * (outerSpecularEdge * mix(0.28, 0.22, isDark));

        if (isFrozen) {
          float fRim2 = frozenRimProx * frozenRimProx;

          color = mix(color, bloomAvg, frozenEdgeCrust * frost * 0.32);

          float3 glacialTint = mix(float3(0.86, 0.95, 1.0), float3(0.56, 0.80, 0.98), isDark);
          float3 deepGlacial = mix(float3(0.76, 0.91, 1.0), float3(0.36, 0.64, 0.88), isDark);
          color = mix(color, deepGlacial, frost * mix(0.015, 0.025, isDark) + frozenDeep * mix(0.09, 0.12, isDark));
          color = mix(color, glacialTint, frozenEdgeCrust * frost * mix(0.28, 0.24, isDark));

          float tiltMag = clamp(length(tilt), 0.0, 1.35);
          float sweepPos = normXC * tilt.x + normY3.x * tilt.y;
          float tiltWave = exp2(-abs(sweepPos - 0.12) * 3.4) * (0.28 + 0.92 * clamp(tiltMag * 1.15, 0.0, 1.0));

          float3 crystalN = normalize(float3(
            N.x + frozenFacetGrad.x * 1.95,
            N.y + frozenFacetGrad.y * 1.95,
            max(N.z, 0.22)
          ));
          float ch1 = max(0.0, dot(crystalN, halfVec1));
          float ch2 = ch1 * ch1;
          float ch4 = ch2 * ch2;
          float ch8 = ch4 * ch4;
          float ch16 = ch8 * ch8;

          float cb1 = max(0.0, dot(crystalN, halfVec2));
          float cb4 = (cb1 * cb1) * (cb1 * cb1);
          float cb8 = cb4 * cb4;

          float3 opalBloom = mix(float3(0.84, 0.96, 1.0), irid * 0.62 + float3(0.48, 0.54, 0.60), 0.38);
          float ridgeSpec = (ch16 * 1.05 + cb8 * 0.52) * (0.58 + tiltMag * 0.85);
          float broadBloom = (ch4 * 0.24 + tiltWave * 0.55 + bloomMask * 0.18)
            * (frozenRidge * 0.65 + frozenDeep * 0.32 + frozenEdgeCrust * 0.58)
            * (0.14 + 0.86 * fRim2);

          color += float3(0.96, 0.995, 1.0) * (frozenRidge * (0.03 + ridgeSpec * 0.88));
          color += (opalBloom + bloomAvg * 0.26) * (broadBloom * frost * mix(0.46, 0.42, isDark));

          if (crackHalo > 0.001) {
            float3 crackWallN = normalize(float3(crackNormal.x * 0.86, crackNormal.y * 0.86, 0.51));
            float wDot1 = abs(dot(crackWallN, halfVec1));
            float wDot2 = abs(dot(crackWallN, halfVec2));
            float wallCatch = (wDot1 * wDot1 * wDot1 * wDot1) + (wDot2 * wDot2 * wDot2) * 0.65;
            float tiltFlare = 0.62 + tiltMag * 0.95 + tiltWave * 0.70;

            color *= 1.0 - crackLine * 0.26;
            float3 crackEdgeCol = mix(float3(0.96, 0.995, 1.0), irid * 0.55 + float3(0.65, 0.72, 0.80), 0.38);
            color += crackEdgeCol * (crackLine * (0.46 + wallCatch * 0.90 * tiltFlare));
            color += (opalBloom + float3(0.78, 0.94, 1.0) * 0.35)
              * (crackHalo * (0.14 + wallCatch * 0.52) * tiltFlare);
          }
        }

        return float4(clamp(color, float3(0.0), float3(1.0)), 1.0);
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

  private val halfVecBuf = FloatArray(3)

  actual val supportsRimShader: Boolean
    get() = DesktopLiquidShaderPool.getStandardRimEffect(SETTINGS_RIM_REFLECTION_SKSL) != null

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
    if (
      !totalWidthPx.isFinite() || !totalHeightPx.isFinite() ||
      !cardWidthPx.isFinite() || !cardHeightPx.isFinite() ||
      totalWidthPx <= 2f || totalHeightPx <= 2f || cardWidthPx <= 2f || cardHeightPx <= 2f
    ) {
      return null
    }

    if (!ultraMode && DesktopLiquidShaderPool.isUltraLoaded) {
      DesktopLiquidShaderPool.releaseUltra()
    }

    val tx = if (ultraMode) LiquidCapsuleConfig.tiltX else 0f
    val ty = if (ultraMode) LiquidCapsuleConfig.tiltY else 0f
    val frost = FrozenHolidayConfig.effectiveFrostLevel
    val isFrozenUltra = ultraMode && frost > 0.001f

    val effPhase = if (isFrozenUltra) 2.35f else flowPhase
    val effInertia = if (isFrozenUltra) inertia * 0.06f else inertia
    val effEnergy = if (isFrozenUltra) energy * 0.05f else energy
    val crack = if (isFrozenUltra) LiquidCapsuleConfig.crackIntensity else 0f
    val crackSeed = if (crack > 0.001f) LiquidCapsuleConfig.crackSeed else 0f

    val phaseScale = if (ultraMode) 128f else 64f
    val phaseQ = (effPhase * phaseScale).roundToInt()
    val inertiaQ = (effInertia * 128f).roundToInt()
    val energyQ = (effEnergy * 128f).roundToInt()
    val tiltXQ = (tx * 128f).roundToInt()
    val tiltYQ = (ty * 128f).roundToInt()
    val frostQ = (frost * 64f).roundToInt()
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

    val ultraBuilt: RenderEffect? = if (ultraMode) {
      DesktopLiquidShaderPool.getOrBuildUltraRimEffect(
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
    } else null

    val built: RenderEffect? = ultraBuilt ?: run {
      val effect = DesktopLiquidShaderPool.getStandardRimEffect(SETTINGS_RIM_REFLECTION_SKSL)
      if (effect != null) {
        try {
          val builder = RuntimeShaderBuilder(effect)
          builder.uniform("resolution", totalWidthPx, totalHeightPx)
          builder.uniform("cardSize", cardWidthPx, cardHeightPx)
          builder.uniform("bleed", bleedXPx, bleedYPx)
          builder.uniform("cornerRadius", cornerRadiusPx)
          builder.uniform("rimWidth", rimWidthPx)
          builder.uniform("flowPhase", flowPhase)
          builder.uniform("inertia", inertia)
          builder.uniform("energy", energy)
          builder.uniform("primaryRgb", primaryR, primaryG, primaryB)
          builder.uniform("isDark", isDark)
          builder.uniform("frost", frost)
          computeDesktopLightHalfVec(-0.32f, -0.74f + inertia * 0.22f, 0.85f, halfVecBuf)
          builder.uniform("halfVec1", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          computeDesktopLightHalfVec(0.36f, 0.76f - inertia * 0.20f, 0.72f, halfVecBuf)
          builder.uniform("halfVec2", halfVecBuf[0], halfVecBuf[1], halfVecBuf[2])
          ImageFilter.makeRuntimeShader(builder, "content", null).asComposeRenderEffect()
        } catch (_: Throwable) {
          DesktopLiquidShaderPool.stdRimFailed = true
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
    lastCrackQ = crackQ
    lastCrackSeedQ = crackSeedQ
    lastEffect = built
    return built
  }

  companion object {
    internal const val SETTINGS_RIM_REFLECTION_SKSL = """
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

      float3 sampleSafe(float2 coord, float2 maxCoord, float3 fallbackCol) {
        float4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        float3 unpremul = s.rgb / max(s.a, 0.001);
        return mix(fallbackCol, unpremul, s.a);
      }

      float4 main(float2 fragCoord) {
        float2 halfCard = max(cardSize * 0.5, float2(1.0));
        float2 p = fragCoord - (bleed + halfCard);
        float2 ap = abs(p);

        if (ap.x > halfCard.x + 1.0 || ap.y > halfCard.y + 1.0) {
          return float4(0.0);
        }

        float r = min(cornerRadius, min(halfCard.x, halfCard.y));
        float2 q = ap - halfCard + r;

        if ((q.x <= 0.0 || q.y <= 0.0) && ap.x < halfCard.x - rimWidth - 1.0 && ap.y < halfCard.y - rimWidth - 1.0) {
          return float4(0.0);
        }

        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float d = min(max(q.x, q.y), 0.0) + lenQ - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-rimWidth, -rimWidth * 0.08, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return float4(0.0);
        }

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
        float3 dynPrimary = primaryRgb;
        float3 fallbackCol = mix(float3(0.95, 0.93, 0.92), float3(0.10, 0.11, 0.14), isDark);
        fallbackCol = mix(fallbackCol, dynPrimary, 0.18);

        float spread = 3.2 + (1.0 - rimT) * 4.2 + energy * 2.2;
        float2 tang = float2(-edgeN.y, edgeN.x);
        float2 diag1 = tang * spread + edgeN * (spread * 0.48);
        float2 diag2 = -tang * spread - edgeN * (spread * 0.36);
        float3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        float3 c1 = sampleSafe(sampleCenter + diag1, maxCoord, fallbackCol);
        float3 c2 = sampleSafe(sampleCenter + diag2, maxCoord, fallbackCol);
        float3 reflected = c0 * 0.44 + (c1 + c2) * 0.28;

        float luma = dot(reflected, float3(0.299, 0.587, 0.114));
        reflected = clamp(mix(float3(luma), reflected, 1.32), float3(0.0), float3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.48 + rimT * 0.52) + wave1 * 0.12,
          edgeN.y * (0.48 + rimT * 0.52) + wave2 * 0.12,
          1.0 - rimT * 0.52
        ));

        float t1 = max(0.0, dot(surfN, halfVec1));
        float t2 = t1 * t1;
        float t4 = t2 * t2;
        float t8 = t4 * t4;
        float specTop = (t8 * t8) * t8;

        float b1 = max(0.0, dot(surfN, halfVec2));
        float b2 = b1 * b1;
        float b4 = b2 * b2;
        float b8 = b4 * b4;
        float specBottom = (b8 * b8) * b2;

        float fresnel = rimT * sqrt(max(rimT, 0.0001));
        float hairline = smoothstep(-2.4, -0.35, d) * outerMask;

        float3 tintedRefl = mix(reflected, dynPrimary, 0.16 + 0.08 * (1.0 - rimT));
        float3 specColor = mix(float3(1.0, 0.99, 0.98), dynPrimary, 0.22);
        float specPower = mix(0.41, 0.315, isDark);

        float3 finalRgb = tintedRefl
          + specColor * (specTop * specPower + specBottom * specPower * 0.55)
          + mix(float3(1.0), dynPrimary, 0.32) * (hairline * mix(0.225, 0.165, isDark));

        float baseAlpha = mix(0.68, 0.76, isDark);
        float finalAlpha = clamp(
          rimMask * (0.18 + fresnel * baseAlpha) + hairline * 0.21 + (specTop + specBottom * 0.5) * rimMask * 0.19,
          0.0,
          0.92
        );

        if (frost > 0.001) {
          float2 fp = fragCoord * 0.14;
          float c1 = abs(sin(fp.x + cos(fp.y * 1.2)));
          float c2 = abs(sin(fp.x * 0.5 + fp.y * 0.866 - sin(fp.x * 0.866 - fp.y * 0.5)));
          float iceGrain = clamp(1.0 - min(c1, c2), 0.0, 1.0);
          float3 rimIce = mix(float3(0.90, 0.96, 1.0), float3(0.72, 0.88, 1.0), isDark);
          finalRgb = mix(finalRgb, rimIce, frost * (0.24 + iceGrain * 0.34));
          finalRgb += float3(0.95, 0.99, 1.0) * (hairline * iceGrain * frost * 0.42);
          finalAlpha = clamp(finalAlpha + rimMask * iceGrain * frost * 0.16, 0.0, 0.96);
        }

        finalRgb = clamp(finalRgb, float3(0.0), float3(1.0));
        return float4(finalRgb * finalAlpha, finalAlpha);
      }
    """

        internal const val LIQUID_CAPSULE_ULTRA_RIM_SKSL = """
      uniform shader content;
      uniform float4 uBounds;
      uniform float4 uShape;
      uniform float4 uFluid;
      uniform float3 uPrimary;
      uniform float2 uTilt;
      uniform float4 uFrozen;

      float2 hash22(float2 p) {
        float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
        p3 += dot(p3, p3.yzx + 33.33);
        return fract((p3.xx + p3.yz) * p3.zy);
      }

      float3 sampleSafe(float2 coord, float2 maxCoord, float3 fallbackCol) {
        float4 s = content.eval(clamp(coord, float2(1.0), maxCoord));
        float3 unpremul = s.rgb / max(s.a, 0.001);
        return mix(fallbackCol, unpremul, s.a);
      }

      float4 main(float2 fragCoord) {
        float2 resolution = uBounds.xy;
        float2 cardSize = uBounds.zw;
        float2 bleed = uShape.xy;
        float cornerRadius = uShape.z;
        float rimWidth = uShape.w;

        float2 halfCard = max(cardSize * 0.5, float2(1.0));
        float2 p = fragCoord - (bleed + halfCard);
        float2 ap = abs(p);

        if (ap.x > halfCard.x + 1.0 || ap.y > halfCard.y + 1.0) {
          return float4(0.0);
        }

        float r = min(cornerRadius, min(halfCard.x, halfCard.y));
        float ultraRimWidth = rimWidth * 1.24;
        float2 q = ap - halfCard + r;

        if ((q.x <= 0.0 || q.y <= 0.0) && ap.x < halfCard.x - ultraRimWidth - 1.0 && ap.y < halfCard.y - ultraRimWidth - 1.0) {
          return float4(0.0);
        }

        float2 mq = max(q, float2(0.0));
        float lenQ = length(mq);
        float d = min(max(q.x, q.y), 0.0) + lenQ - r;

        float outerMask = 1.0 - smoothstep(-0.75, 0.75, d);
        float innerMask = smoothstep(-ultraRimWidth, -ultraRimWidth * 0.05, d);
        float rimMask = outerMask * innerMask;

        if (rimMask <= 0.002) {
          return float4(0.0);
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
        float3 dynPrimary = uPrimary;
        float3 fallbackCol = mix(float3(0.95, 0.94, 0.93), float3(0.09, 0.11, 0.14), isDark);
        fallbackCol = mix(fallbackCol, dynPrimary, 0.22);

        float spread = 4.0 + (1.0 - rimT) * 5.2 + energy * 3.0;
        float prismShift = 1.6 + rimT * 1.9 + energy * 1.2 + (isFrozen ? (frost * 1.9 + rimCrack * 4.4) : 0.0);

        float3 c0 = sampleSafe(sampleCenter, maxCoord, fallbackCol);
        float3 cT1 = sampleSafe(sampleCenter + tang * spread, maxCoord, fallbackCol);
        float3 cT2 = sampleSafe(sampleCenter - tang * spread, maxCoord, fallbackCol);
        float3 cT3 = sampleSafe(sampleCenter + tang * (spread * 2.0), maxCoord, fallbackCol);
        float3 cT4 = sampleSafe(sampleCenter - tang * (spread * 2.0), maxCoord, fallbackCol);
        float3 cN1 = sampleSafe(sampleCenter + edgeN * (spread * 0.75), maxCoord, fallbackCol);
        float3 cN2 = sampleSafe(sampleCenter - edgeN * (spread * 0.60), maxCoord, fallbackCol);

        float rEdge = sampleSafe(sampleCenter + edgeN * prismShift, maxCoord, fallbackCol).r;
        float bEdge = sampleSafe(sampleCenter - edgeN * prismShift, maxCoord, fallbackCol).b;

        float3 reflected =
          c0 * 0.24 +
          (cT1 + cT2) * 0.16 +
          (cT3 + cT4) * 0.08 +
          (cN1 + cN2) * 0.14;

        float prismMix = 0.10 + rimT * rimT * 0.28 + rimCrack * 0.38;
        reflected = float3(
          mix(reflected.r, rEdge, prismMix),
          reflected.g,
          mix(reflected.b, bEdge, prismMix)
        );

        float luma = dot(reflected, float3(0.299, 0.587, 0.114));
        reflected = clamp(mix(float3(luma), reflected, 1.36), float3(0.0), float3(1.0));

        float3 surfN = normalize(float3(
          edgeN.x * (0.60 + rimT * 0.62) + w1 * (isFrozen ? 0.34 : 0.16) + rimCrackDir.x * rimCrack * 0.95,
          edgeN.y * (0.60 + rimT * 0.62) + w2 * (isFrozen ? 0.34 : 0.16) + rimCrackDir.y * rimCrack * 0.95,
          1.0 - rimT * 0.62
        ));

        float h1 = max(0.0, dot(surfN, halfVec1));
        float h1_2 = h1 * h1;
        float h1_4 = h1_2 * h1_2;
        float h1_8 = h1_4 * h1_4;
        float h1_16 = h1_8 * h1_8;
        float specSharp = (h1_16 * h1_16) * h1_2;
        float specBroad = h1_8 * h1;

        float h2 = max(0.0, dot(surfN, halfVec2));
        float h2_2 = h2 * h2;
        float h2_4 = h2_2 * h2_2;
        float h2_8 = h2_4 * h2_4;
        float specBottom = (h2_8 * h2_8) * h2_2;

        float iridPhase = (p.x * 0.012 + p.y * 0.012) + flowPhase * 0.65 + tilt.x * 3.0 + tilt.y * 1.8;
        float3 rimIrid = 0.5 + 0.5 * cos(6.28318 * (iridPhase + float3(0.0, 0.33, 0.67)));

        float fresnel = rimT * sqrt(sqrt(max(rimT, 0.0001)));
        float hairline = smoothstep(-1.75, -0.25, d) * outerMask;

        float3 tintedRefl = mix(reflected, dynPrimary, 0.12 + 0.06 * (1.0 - rimT));
        float3 specColor = mix(float3(1.0, 0.99, 0.98), dynPrimary, 0.15);
        float specPower = mix(0.54, 0.44, isDark);

        float3 finalRgb = tintedRefl
          + rimIrid * ((hairline * 0.09 + rimMask * 0.03) * mix(0.85, 0.75, isDark))
          + specColor * (specSharp * specPower + specBroad * 0.10 + specBottom * specPower * 0.48)
          + mix(float3(1.0), dynPrimary, 0.22) * (hairline * mix(0.26, 0.19, isDark));

        float baseAlpha = mix(0.82, 0.88, isDark);
        float finalAlpha = clamp(
          rimMask * (0.24 + fresnel * baseAlpha) + hairline * 0.30 + (specSharp + specBottom * 0.5) * rimMask * 0.27,
          0.0,
          0.96
        );

        if (isFrozen) {
          float2 fpDeep = (fragCoord + tilt * 15.0 + edgeN * 6.0) * 0.095 + float2(w1, w2) * 1.1;
          float iceVein = clamp(1.0 - abs(sin(fpDeep.x + cos(fpDeep.y * 1.15))), 0.0, 1.0);
          float iceRidge = iceVein * iceVein;
          float outerBias = rimT * rimT;

          float tiltMagH = clamp(length(tilt), 0.0, 1.35);
          float tiltBoost = 0.55 + tiltMagH * 0.90;
          float rimBloom = (specSharp * 0.75 + specBroad * 0.42 + hairline * 0.48) * tiltBoost;

          float3 glacialRim = mix(float3(0.86, 0.95, 1.0), float3(0.58, 0.82, 0.99), isDark);
          finalRgb = mix(finalRgb, glacialRim, frost * (0.05 + iceRidge * 0.18) * outerBias);
          finalRgb += mix(float3(0.94, 0.99, 1.0), rimIrid, 0.34) * (rimBloom * (0.20 + iceRidge * 0.80) * outerBias * frost);

          if (rimCrack > 0.001) {
            finalRgb += mix(float3(0.98, 0.995, 1.0), rimIrid, 0.30) * (rimCrack * (0.55 + tiltBoost * 0.55));
            finalAlpha = clamp(finalAlpha + rimMask * rimCrack * 0.22, 0.0, 0.98);
          }
        }

        finalRgb = clamp(finalRgb, float3(0.0), float3(1.0));
        return float4(finalRgb * finalAlpha, finalAlpha);
      }
    """
  }
}
