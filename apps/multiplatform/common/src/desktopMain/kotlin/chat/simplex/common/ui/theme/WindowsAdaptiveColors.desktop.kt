package chat.simplex.common.ui.theme

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import chat.simplex.common.platform.getAppFilePath
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Персистентный флаг включения Windows Adaptive Colors (хранится в flex_settings_dir).
 */
object WindowsAdaptiveColorsConfig {
  private fun configFile(): File {
    val dir = File(getAppFilePath("flex_settings_dir"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "windows_adaptive_colors.txt")
  }

  private fun readPersisted(): Boolean {
    if (!isWindowsOs()) return false
    return runCatching {
      val f = configFile()
      if (!f.exists()) true else f.readText().trim() == "true"
    }.getOrDefault(true)
  }

  val enabledState: MutableState<Boolean> by lazy {
    mutableStateOf(readPersisted())
  }

  var enabled: Boolean
    get() = isWindowsOs() && enabledState.value
    set(value) {
      val effective = isWindowsOs() && value
      if (enabledState.value != effective) {
        enabledState.value = effective
      }
      runCatching { configFile().writeText(effective.toString()) }
    }
}

/**
 * Промежуточная гибридная палитра Windows 11:
 * - background / surface* / outlineVariant / onSurface — из обоев рабочего стола;
 * - primary / secondary / container / active UI — из акцентного цвета Windows 11.
 */
@Immutable
data class WindowsAdaptiveColorSet(
  val isDark: Boolean,
  val wallpaperSeed: Color,
  val windowsAccent: Color,
  val primary: Color,
  val onPrimary: Color,
  val primaryContainer: Color,
  val secondary: Color,
  val secondaryContainer: Color,
  val tertiary: Color,
  val tertiaryContainer: Color,
  val background: Color,
  val onSurface: Color,
  val surfaceContainerLowest: Color,
  val surfaceContainer: Color,
  val surfaceContainerHigh: Color,
  val outlineVariant: Color,
  val hasContrastingTertiary: Boolean,
  val styleHint: DynamicColorStyleHint,
) {
  fun toMonetPalette(): MonetPalette {
    val sentBubble = if (!isDark) {
      lerp(surfaceContainerLowest, primaryContainer, 0.80f)
    } else {
      lerp(surfaceContainer, primaryContainer, 0.65f)
    }
    val sentQuote = lerp(sentBubble, primary, if (!isDark) 0.14f else 0.22f)
    val receivedBubble = if (!isDark) surfaceContainerLowest else surfaceContainer
    val receivedQuote = if (hasContrastingTertiary) {
      lerp(surfaceContainerHigh, tertiaryContainer, 0.24f)
    } else {
      surfaceContainerHigh
    }
    return MonetPalette(
      primary = primary,
      primaryVariant = primaryContainer,
      background = background,
      surface = if (!isDark) surfaceContainerLowest else surfaceContainer,
      onPrimary = onPrimary,
      onBackground = onSurface,
      onSurface = onSurface,
      sentMessage = sentBubble,
      sentQuote = sentQuote,
      receivedMessage = receivedBubble,
      receivedQuote = receivedQuote,
      primaryVariant2 = primaryContainer,
    )
  }
}

private data class Hsl(val h: Float, val s: Float, val l: Float)

private data class WallpaperSignature(
  val path: String,
  val lastModified: Long,
  val length: Long,
)

private data class WindowsColorSnapshot(
  val wallpaperSeed: Color,
  val windowsAccent: Color,
)

object WindowsAdaptiveColorEngine {
  private val lock = Any()

  @Volatile private var cachedWallpaperSig: WallpaperSignature? = null
  @Volatile private var cachedWallpaperColor: Color = Color(0xFF2B3A4A)
  @Volatile private var lastAccentDword: Int? = null

  private val _snapshotState = mutableStateOf<WindowsColorSnapshot?>(null)
  val snapshotState: State<WindowsColorSnapshot?> = _snapshotState

  fun currentColorSet(isDark: Boolean): WindowsAdaptiveColorSet? {
    if (!WindowsAdaptiveColorsConfig.enabled) return null
    val snap = _snapshotState.value ?: refreshSync() ?: return null
    return buildHybridColorSet(
      wallpaperSeed = snap.wallpaperSeed,
      windowsAccent = snap.windowsAccent,
      isDark = isDark
    )
  }

  /**
   * Подключает fallback через getMonetPalette из Theme.kt (работает сразу без правки commonMain).
   */
  fun installMonetFallback() {
    if (!isWindowsOs()) return
    getMonetPalette = { isDark ->
      currentColorSet(isDark)?.toMonetPalette()
        ?: buildHybridColorSet(Color(0xFF2B3A4A), Color(0xFF0078D4), isDark).toMonetPalette()
    }
  }

  /**
   * Быстрая проверка изменений реестра и метаданных файла обоев.
   * Декодирует картинку только если файл обоев действительно изменился.
   */
  fun refreshSync(): WindowsColorSnapshot? {
    if (!isWindowsOs()) return null
    synchronized(lock) {
      val accentColor = readWindows11AccentColor() ?: Color(0xFF0078D4)
      val wallpaperColor = readOrReuseWallpaperSeed()
      val prev = _snapshotState.value
      if (prev == null || prev.wallpaperSeed != wallpaperColor || prev.windowsAccent != accentColor) {
        val next = WindowsColorSnapshot(
          wallpaperSeed = wallpaperColor,
          windowsAccent = accentColor
        )
        _snapshotState.value = next
        return next
      }
      return prev
    }
  }

  private fun readWindows11AccentColor(): Color? {
    // 1. Основной акцент Windows 11: HKCU\SOFTWARE\Microsoft\Windows\DWM\AccentColor (формат 0xAABBGGRR)
    readAbgrDword("SOFTWARE\\Microsoft\\Windows\\DWM", "AccentColor")?.let { return it }

    // 2. Резерв: Explorer AccentColorMenu (формат 0xAABBGGRR)
    readAbgrDword("SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Explorer\\Accent", "AccentColorMenu")?.let { return it }

    // 3. Резерв: DWM ColorizationColor (формат 0xAARRGGBB)
    runCatching {
      val path = "SOFTWARE\\Microsoft\\Windows\\DWM"
      if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, path, "ColorizationColor")) {
        val argb = Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, path, "ColorizationColor")
        lastAccentDword = argb
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return Color(r, g, b, 255)
      }
    }
    return null
  }

  private fun readAbgrDword(regPath: String, valueName: String): Color? = runCatching {
    if (!Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, regPath, valueName)) return null
    val abgr = Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, regPath, valueName)
    lastAccentDword = abgr
    val r = abgr and 0xFF
    val g = (abgr ushr 8) and 0xFF
    val b = (abgr ushr 16) and 0xFF
    Color(r, g, b, 255)
  }.getOrNull()

  private fun readOrReuseWallpaperSeed(): Color {
    val file = resolveWindowsWallpaperFile()
    if (file != null && file.exists() && file.isFile && file.length() > 0L) {
      val sig = WallpaperSignature(file.absolutePath, file.lastModified(), file.length())
      if (sig == cachedWallpaperSig) {
        return cachedWallpaperColor
      }
      val extracted = runCatching {
        val img = ImageIO.read(file) ?: return@runCatching null
        extractDominantWallpaperColor(img)
      }.getOrNull()
      if (extracted != null) {
        cachedWallpaperSig = sig
        cachedWallpaperColor = extracted
        return extracted
      }
    }

    // Если вместо картинки в Windows стоит сплошной цвет рабочего стола
    readSolidDesktopColor()?.let { solid ->
      cachedWallpaperSig = null
      cachedWallpaperColor = solid
      return solid
    }
    return cachedWallpaperColor
  }

  private fun resolveWindowsWallpaperFile(): File? {
    val appData = System.getenv("APPDATA")
    if (!appData.isNullOrBlank()) {
      // TranscodedWallpaper актуален и для обычных обоев, и для Windows Spotlight, и для слайдшоу
      val transcoded = File(appData, "Microsoft\\Windows\\Themes\\TranscodedWallpaper")
      if (transcoded.exists() && transcoded.isFile && transcoded.length() > 0L) {
        return transcoded
      }
      val cachedDir = File(appData, "Microsoft\\Windows\\Themes\\CachedFiles")
      if (cachedDir.exists() && cachedDir.isDirectory) {
        val newest = cachedDir.listFiles()?.filter { it.isFile && it.length() > 0L }?.maxByOrNull { it.lastModified() }
        if (newest != null) return newest
      }
    }

    val regPath = runCatching {
      val key = "Control Panel\\Desktop"
      if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, key, "WallPaper")) {
        Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, key, "WallPaper")
      } else null
    }.getOrNull()

    if (!regPath.isNullOrBlank()) {
      val f = File(regPath)
      if (f.exists() && f.isFile && f.length() > 0L) return f
    }
    return null
  }

  private fun readSolidDesktopColor(): Color? = runCatching {
    val key = "Control Panel\\Colors"
    if (!Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, key, "Background")) return null
    val parts = Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, key, "Background")
      .trim()
      .split(Regex("\\s+"))
    if (parts.size < 3) return null
    val r = parts[0].toInt().coerceIn(0, 255)
    val g = parts[1].toInt().coerceIn(0, 255)
    val b = parts[2].toInt().coerceIn(0, 255)
    Color(r, g, b, 255)
  }.getOrNull()

  /**
   * Извлечение основного цвета обоев (36-биновая гистограмма оттенков с приоритетом
   * выразительных, но не «выжженных» участков — без лишних аллокаций и ресайза).
   */
  private fun extractDominantWallpaperColor(img: BufferedImage): Color {
    val w = img.width
    val h = img.height
    if (w <= 0 || h <= 0) return Color(0xFF2B3A4A)

    val stepX = max(1, w / 64)
    val stepY = max(1, h / 64)

    val bins = 36
    val binWeight = FloatArray(bins)
    val binR = FloatArray(bins)
    val binG = FloatArray(bins)
    val binB = FloatArray(bins)

    var neutralWeight = 0f
    var neutralR = 0f
    var neutralG = 0f
    var neutralB = 0f

    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val rgb = img.getRGB(x, y)
        val r = ((rgb ushr 16) and 0xFF) / 255f
        val g = ((rgb ushr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f

        val hsl = rgbToHsl(r, g, b)
        val lumWeight = (1f - abs(hsl.l - 0.46f) * 1.45f).coerceIn(0.18f, 1.0f)

        if (hsl.s < 0.08f) {
          neutralWeight += lumWeight
          neutralR += r * lumWeight
          neutralG += g * lumWeight
          neutralB += b * lumWeight
        } else if (hsl.l in 0.06f..0.94f) {
          val bin = ((hsl.h / 10f).toInt()).coerceIn(0, bins - 1)
          // Лёгкий буст насыщенных тонов, чтобы мелкие серые рамки не перебивали тон обоев
          val weight = lumWeight * (0.35f + hsl.s * 1.85f)
          binWeight[bin] += weight
          binR[bin] += r * weight
          binG[bin] += g * weight
          binB[bin] += b * weight
        }
        x += stepX
      }
      y += stepY
    }

    // Сглаживаем соседние бины (окно ±1 = ±10°), чтобы находить доминантную цветовую массу
    var bestBin = -1
    var bestScore = 0f
    for (i in 0 until bins) {
      val prev = (i + bins - 1) % bins
      val next = (i + 1) % bins
      val score = binWeight[i] + (binWeight[prev] + binWeight[next]) * 0.45f
      if (score > bestScore) {
        bestScore = score
        bestBin = i
      }
    }

    if (bestBin != -1 && binWeight[bestBin] > 0.001f && bestScore > neutralWeight * 0.22f) {
      val wSum = binWeight[bestBin]
      return Color(
        red = (binR[bestBin] / wSum).coerceIn(0f, 1f),
        green = (binG[bestBin] / wSum).coerceIn(0f, 1f),
        blue = (binB[bestBin] / wSum).coerceIn(0f, 1f),
        alpha = 1f
      )
    }

    if (neutralWeight > 0.001f) {
      return Color(
        red = (neutralR / neutralWeight).coerceIn(0f, 1f),
        green = (neutralG / neutralWeight).coerceIn(0f, 1f),
        blue = (neutralB / neutralWeight).coerceIn(0f, 1f),
        alpha = 1f
      )
    }
    return Color(0xFF2B3A4A)
  }

  /**
   * Сборка гибридной палитры:
   *  - Обои (wallpaperSeed) -> общий тон мессенджера (canvas, background, карточки, outlineVariant)
   *  - Акцент Windows 11 (windowsAccent) -> элементы интерфейса (primary, кнопки, свитчи, активные чипы)
   */
  private fun buildHybridColorSet(
    wallpaperSeed: Color,
    windowsAccent: Color,
    isDark: Boolean,
  ): WindowsAdaptiveColorSet {
    val wHsl = rgbToHsl(wallpaperSeed.red, wallpaperSeed.green, wallpaperSeed.blue)
    val aHsl = rgbToHsl(windowsAccent.red, windowsAccent.green, windowsAccent.blue)

    // Умеренная тональность обоев на поверхностях — заметно окрашивает мессенджер, но сохраняет чистоту текста
    val surfaceSat = if (wHsl.s < 0.07f) {
      wHsl.s * 0.5f
    } else {
      (wHsl.s * 0.44f).coerceIn(0.08f, 0.34f)
    }

    val background: Color
    val surfaceLowest: Color
    val surfaceContainer: Color
    val surfaceHigh: Color
    val onSurface: Color
    val outlineVariant: Color

    if (isDark) {
      background = hslToColor(wHsl.h, (surfaceSat * 0.90f).coerceAtMost(0.32f), 0.078f)
      surfaceLowest = hslToColor(wHsl.h, (surfaceSat * 0.85f).coerceAtMost(0.28f), 0.056f)
      surfaceContainer = hslToColor(wHsl.h, (surfaceSat * 0.98f).coerceAtMost(0.34f), 0.122f)
      surfaceHigh = hslToColor(wHsl.h, (surfaceSat * 1.05f).coerceAtMost(0.36f), 0.172f)
      onSurface = hslToColor(wHsl.h, (surfaceSat * 0.25f).coerceAtMost(0.10f), 0.925f)
      outlineVariant = hslToColor(wHsl.h, (surfaceSat * 0.72f).coerceAtMost(0.26f), 0.28f)
    } else {
      background = hslToColor(wHsl.h, (surfaceSat * 0.68f).coerceAtMost(0.26f), 0.952f)
      surfaceLowest = hslToColor(wHsl.h, (surfaceSat * 0.36f).coerceAtMost(0.14f), 0.990f)
      surfaceContainer = hslToColor(wHsl.h, (surfaceSat * 0.78f).coerceAtMost(0.28f), 0.920f)
      surfaceHigh = hslToColor(wHsl.h, (surfaceSat * 0.86f).coerceAtMost(0.32f), 0.878f)
      onSurface = hslToColor(wHsl.h, (surfaceSat * 0.38f).coerceAtMost(0.16f), 0.135f)
      outlineVariant = hslToColor(wHsl.h, (surfaceSat * 0.56f).coerceAtMost(0.22f), 0.765f)
    }

    // Элементы интерфейса — от акцентного цвета Windows 11 с автокоррекцией яркости под тёмную/светлую тему
    val accentSat = if (aHsl.s < 0.08f) aHsl.s else aHsl.s.coerceIn(0.42f, 0.92f)
    val primary: Color
    val primaryContainer: Color
    val secondary: Color
    val secondaryContainer: Color
    val tertiary: Color
    val tertiaryContainer: Color

    val contrastingWithWallpaper = hueDistance(aHsl.h, wHsl.h) >= 26f && wHsl.s >= 0.14f
    val tertiaryHue = if (contrastingWithWallpaper) wHsl.h else (aHsl.h + 38f) % 360f
    val tertiarySat = if (contrastingWithWallpaper) {
      wHsl.s.coerceIn(0.34f, 0.72f)
    } else {
      (accentSat * 0.72f).coerceIn(0.26f, 0.68f)
    }

    if (isDark) {
      primary = hslToColor(aHsl.h, accentSat, aHsl.l.coerceIn(0.62f, 0.75f))
      primaryContainer = hslToColor(aHsl.h, (accentSat * 0.78f).coerceIn(0.24f, 0.70f), 0.255f)
      secondary = hslToColor(aHsl.h, (accentSat * 0.48f).coerceIn(0.14f, 0.46f), 0.74f)
      secondaryContainer = hslToColor(aHsl.h, (accentSat * 0.46f).coerceIn(0.14f, 0.42f), 0.22f)
      tertiary = hslToColor(tertiaryHue, tertiarySat, 0.70f)
      tertiaryContainer = hslToColor(tertiaryHue, (tertiarySat * 0.75f).coerceIn(0.20f, 0.58f), 0.24f)
    } else {
      primary = hslToColor(aHsl.h, accentSat, aHsl.l.coerceIn(0.36f, 0.47f))
      primaryContainer = hslToColor(aHsl.h, (accentSat * 0.85f).coerceIn(0.26f, 0.82f), 0.885f)
      secondary = hslToColor(aHsl.h, (accentSat * 0.46f).coerceIn(0.14f, 0.44f), 0.38f)
      secondaryContainer = hslToColor(aHsl.h, (accentSat * 0.42f).coerceIn(0.14f, 0.38f), 0.865f)
      tertiary = hslToColor(tertiaryHue, tertiarySat, 0.42f)
      tertiaryContainer = hslToColor(tertiaryHue, (tertiarySat * 0.78f).coerceIn(0.22f, 0.66f), 0.88f)
    }

    val onPrimary = if (primary.luminance() > 0.42f) {
      hslToColor(aHsl.h, (accentSat * 0.55f).coerceAtMost(0.45f), 0.11f)
    } else {
      Color.White
    }

    val styleHint = when {
      wHsl.s < 0.09f && aHsl.s < 0.15f -> DynamicColorStyleHint.NEUTRAL
      wHsl.s < 0.28f -> DynamicColorStyleHint.SOFT
      wHsl.s < 0.58f -> DynamicColorStyleHint.BRIGHT
      else -> DynamicColorStyleHint.BOLD
    }

    return WindowsAdaptiveColorSet(
      isDark = isDark,
      wallpaperSeed = wallpaperSeed,
      windowsAccent = windowsAccent,
      primary = primary,
      onPrimary = onPrimary,
      primaryContainer = primaryContainer,
      secondary = secondary,
      secondaryContainer = secondaryContainer,
      tertiary = tertiary,
      tertiaryContainer = tertiaryContainer,
      background = background,
      onSurface = onSurface,
      surfaceContainerLowest = surfaceLowest,
      surfaceContainer = surfaceContainer,
      surfaceContainerHigh = surfaceHigh,
      outlineVariant = outlineVariant,
      hasContrastingTertiary = contrastingWithWallpaper,
      styleHint = styleHint,
    )
  }
}

/**
 * Composable-хук: держит актуальную палитру Windows 11 и автоматически
 * перерисовывает UI при смене обоев или акцентного цвета в настройках Windows.
 */
@Composable
fun rememberWindowsAdaptiveColorSet(isDark: Boolean): WindowsAdaptiveColorSet? {
  val enabled = WindowsAdaptiveColorsConfig.enabledState.value
  if (!isWindowsOs() || !enabled) return null

  LaunchedEffect(enabled) {
    while (enabled) {
      withContext(Dispatchers.IO) {
        WindowsAdaptiveColorEngine.refreshSync()
      }
      delay(2500L)
    }
  }

  val snapshot = WindowsAdaptiveColorEngine.snapshotState.value
  return remember(snapshot, isDark, enabled) {
    WindowsAdaptiveColorEngine.currentColorSet(isDark)
  }
}

private fun isWindowsOs(): Boolean =
  System.getProperty("os.name", "").lowercase().contains("win")

private fun hueDistance(h1: Float, h2: Float): Float =
  abs(((h1 - h2 + 540f) % 360f) - 180f)

private fun rgbToHsl(r: Float, g: Float, b: Float): Hsl {
  val maxC = max(r, max(g, b))
  val minC = min(r, min(g, b))
  val l = (maxC + minC) * 0.5f
  val d = maxC - minC
  if (d < 1e-5f) return Hsl(0f, 0f, l)

  val s = if (l > 0.5f) d / (2f - maxC - minC) else d / (maxC + minC)
  val rawH = when (maxC) {
    r -> ((g - b) / d) + (if (g < b) 6f else 0f)
    g -> ((b - r) / d) + 2f
    else -> ((r - g) / d) + 4f
  } * 60f
  val h = ((rawH % 360f) + 360f) % 360f
  return Hsl(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun hslToColor(h: Float, s: Float, l: Float): Color {
  val hue = ((h % 360f) + 360f) % 360f
  val sat = s.coerceIn(0f, 1f)
  val light = l.coerceIn(0f, 1f)

  val c = (1f - abs(2f * light - 1f)) * sat
  val x = c * (1f - abs((hue / 60f) % 2f - 1f))
  val m = light - c * 0.5f

  val (r1, g1, b1) = when {
    hue < 60f -> Triple(c, x, 0f)
    hue < 120f -> Triple(x, c, 0f)
    hue < 180f -> Triple(0f, c, x)
    hue < 240f -> Triple(0f, x, c)
    hue < 300f -> Triple(x, 0f, c)
    else -> Triple(c, 0f, x)
  }
  return Color(
    red = (r1 + m).coerceIn(0f, 1f),
    green = (g1 + m).coerceIn(0f, 1f),
    blue = (b1 + m).coerceIn(0f, 1f),
    alpha = 1f
  )
}
