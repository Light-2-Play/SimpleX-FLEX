package chat.simplex.common.views.ai

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.views.chatlist.ByeDpiBridge
import chat.simplex.common.views.helpers.ModalManager
import chat.simplex.common.views.helpers.NavigationButtonBack
import chat.simplex.res.*
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.*
import java.awt.Canvas
import java.awt.Desktop
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

private const val WIN_WS_CHILD = 0x40000000
private const val WIN_WS_VISIBLE = 0x10000000
private const val WIN_WS_CLIPCHILDREN = 0x02000000
private const val WIN_WS_POPUP = -2147483648 // 0x80000000
private const val WIN_WS_CAPTION = 0x00C00000
private const val WIN_WS_THICKFRAME = 0x00040000
private const val WIN_WS_MINIMIZEBOX = 0x00020000
private const val WIN_WS_MAXIMIZEBOX = 0x00010000
private const val WIN_WS_SYSMENU = 0x00080000
private const val WIN_WS_EX_APPWINDOW = 0x00040000
private const val WIN_WS_EX_WINDOWEDGE = 0x00000100
private const val WIN_WS_EX_CLIENTEDGE = 0x00000200
private const val WIN_WM_CLOSE = 0x0010

private object ActiveDesktopWebAiRegistry {
  val currentSession = AtomicReference<WindowsEmbeddedBrowserSession?>(null)
  private var hookInstalled = false

  fun register(session: WindowsEmbeddedBrowserSession) {
    currentSession.getAndSet(session)?.dispose()
    if (!hookInstalled) {
      hookInstalled = true
      runCatching {
        Runtime.getRuntime().addShutdownHook(Thread {
          currentSession.getAndSet(null)?.dispose()
        })
      }
    }
  }

  fun unregister(session: WindowsEmbeddedBrowserSession) {
    currentSession.compareAndSet(session, null)
    session.dispose()
  }
}

actual fun launchFlexAiWebView(initialUrl: String?) {
  FlexWebAiStore.ensureLoaded()
  FlexAiServiceChoicePrefs.ensureLoaded()
  if (!initialUrl.isNullOrBlank()) {
    FlexWebAiStore.setActiveUrl(initialUrl)
    FlexAiServiceChoicePrefs.markChosen()
  }
  ModalManager.fullscreen.showCustomModal { close ->
    DesktopEmbeddedWebAiScreen(close = close)
  }
}

private enum class EmbedStatus {
  LOADING,
  EMBEDDED,
  FAILED,
}

private class NativeWebHostCanvas : Canvas() {
  override fun paint(g: Graphics) {
    // Нативное окно браузера рисует поверх Canvas напрямую
  }

  override fun update(g: Graphics) {
    // Предотвращает мерцание при ресайзе
  }
}

private class WindowsEmbeddedBrowserSession {
  @Volatile var hostHwnd: WinDef.HWND? = null
  @Volatile var childHwnd: WinDef.HWND? = null
  @Volatile var process: Process? = null
  @Volatile var disposed: Boolean = false
  @Volatile private var hiddenForOverlay: Boolean = false

  fun attachHost(canvas: Canvas) {
    if (!isWindowsOs() || disposed) return
    val id = runCatching {
      if (canvas.isDisplayable) Native.getComponentID(canvas) else 0L
    }.getOrDefault(0L)
    if (id != 0L) {
      val hwnd = WinDef.HWND(Pointer.createConstant(id))
      hostHwnd = hwnd
      // Чтобы Swing/AWT не затирал встроенный браузер
      runCatching {
        val style = User32.INSTANCE.GetWindowLong(hwnd, WinUser.GWL_STYLE)
        User32.INSTANCE.SetWindowLong(hwnd, WinUser.GWL_STYLE, style or WIN_WS_CLIPCHILDREN)
      }
      syncBounds()
    }
  }

  fun setHiddenForOverlay(hidden: Boolean) {
    hiddenForOverlay = hidden
    val child = childHwnd ?: return
    if (!isWindowsOs()) return
    runCatching {
      if (User32.INSTANCE.IsWindow(child)) {
        User32.INSTANCE.ShowWindow(child, if (hidden) WinUser.SW_HIDE else WinUser.SW_SHOW)
        if (!hidden) syncBounds()
      }
    }
  }

  fun syncBounds() {
    if (!isWindowsOs() || disposed || hiddenForOverlay) return
    val host = hostHwnd ?: return
    val child = childHwnd ?: return
    runCatching {
      if (!User32.INSTANCE.IsWindow(host) || !User32.INSTANCE.IsWindow(child)) return
      val rect = WinDef.RECT()
      if (User32.INSTANCE.GetClientRect(host, rect)) {
        val w = (rect.right - rect.left).coerceAtLeast(100)
        val h = (rect.bottom - rect.top).coerceAtLeast(100)
        User32.INSTANCE.MoveWindow(child, 0, 0, w, h, true)
      }
    }
  }

  suspend fun launchAndEmbed(url: String, useSocksProxy: Boolean): Boolean = withContext(Dispatchers.IO) {
    closeBrowserOnly()
    if (!isWindowsOs()) return@withContext false

    val browserExe = findChromiumBrowserExecutable() ?: return@withContext false

    // Ждём появления HWND у SwingPanel Canvas (до 3 сек)
    var waited = 0
    while (hostHwnd == null && waited < 3000 && !disposed) {
      delay(40)
      waited += 40
    }
    val host = hostHwnd ?: return@withContext false

    val existingWindows = snapshotChromiumWindowHandles()
    val profileDir = File(getAppFilePath("flex_settings_dir"), "web_ai_profile").apply { mkdirs() }
    val cmd = mutableListOf(
      browserExe.absolutePath,
      "--app=$url",
      "--user-data-dir=${profileDir.absolutePath}",
      "--no-first-run",
      "--no-default-browser-check",
      "--disable-background-mode",
      "--window-position=-32000,-32000",
      "--window-size=1120,760"
    )
    if (useSocksProxy) {
      cmd.add("--proxy-server=socks5://127.0.0.1:20808")
    }

    val proc = runCatching { ProcessBuilder(cmd).start() }.getOrNull() ?: return@withContext false
    process = proc
    val launchedPid = proc.pid().toInt()

    var found: WinDef.HWND? = null
    val deadline = System.currentTimeMillis() + 9000L
    while (System.currentTimeMillis() < deadline && !disposed) {
      found = findLaunchedChromiumWindow(launchedPid, existingWindows)
      if (found != null) break
      delay(80)
    }

    val target = found ?: return@withContext false
    childHwnd = target

    val embedded = runCatching {
      val style = User32.INSTANCE.GetWindowLong(target, WinUser.GWL_STYLE)
      val cleanStyle = (style and (WIN_WS_POPUP or WIN_WS_CAPTION or WIN_WS_THICKFRAME or WIN_WS_MINIMIZEBOX or WIN_WS_MAXIMIZEBOX or WIN_WS_SYSMENU).inv()) or
        WIN_WS_CHILD or WIN_WS_VISIBLE or WIN_WS_CLIPCHILDREN
      User32.INSTANCE.SetWindowLong(target, WinUser.GWL_STYLE, cleanStyle)

      val exStyle = User32.INSTANCE.GetWindowLong(target, WinUser.GWL_EXSTYLE)
      val cleanExStyle = exStyle and (WIN_WS_EX_APPWINDOW or WIN_WS_EX_WINDOWEDGE or WIN_WS_EX_CLIENTEDGE).inv()
      User32.INSTANCE.SetWindowLong(target, WinUser.GWL_EXSTYLE, cleanExStyle)

      User32.INSTANCE.SetParent(target, host)

      val rect = WinDef.RECT()
      val gotRect = User32.INSTANCE.GetClientRect(host, rect)
      val w = if (gotRect) (rect.right - rect.left).coerceAtLeast(200) else 1000
      val h = if (gotRect) (rect.bottom - rect.top).coerceAtLeast(200) else 700

      User32.INSTANCE.SetWindowPos(
        target,
        null,
        0,
        0,
        w,
        h,
        WinUser.SWP_NOZORDER or WinUser.SWP_FRAMECHANGED or WinUser.SWP_SHOWWINDOW
      )
      if (hiddenForOverlay) {
        User32.INSTANCE.ShowWindow(target, WinUser.SW_HIDE)
      }
      true
    }.getOrDefault(false)

    if (embedded) {
      // Доп. синхронизация размеров после завершения внутренней инициализации Chromium
      delay(200)
      syncBounds()
      delay(500)
      syncBounds()
    }
    embedded
  }

  fun closeBrowserOnly() {
    val child = childHwnd
    childHwnd = null
    if (isWindowsOs() && child != null) {
      runCatching {
        if (User32.INSTANCE.IsWindow(child)) {
          User32.INSTANCE.PostMessage(child, WIN_WM_CLOSE, WinDef.WPARAM(0), WinDef.LPARAM(0))
        }
      }
    }
    val proc = process
    process = null
    if (proc != null) {
      runCatching {
        if (proc.isAlive) {
          proc.destroy()
          var tries = 0
          while (proc.isAlive && tries < 8) {
            Thread.sleep(60)
            tries++
          }
          if (proc.isAlive) proc.destroyForcibly()
        }
      }
    }
  }

  fun dispose() {
    disposed = true
    closeBrowserOnly()
    hostHwnd = null
  }
}

@Composable
private fun DesktopEmbeddedWebAiScreen(close: () -> Unit) {
  BackHandler(onBack = close)

  val cfg = FlexWebAiStore.configState.value
  val vpnRunning = ByeDpiBridge.isRunning.value
  var useVpnProxy by remember { mutableStateOf(vpnRunning) }
  var showServicePicker by remember { mutableStateOf(!FlexAiServiceChoicePrefs.isChosen) }
  var reloadCounter by remember { mutableStateOf(0) }
  var embedStatus by remember { mutableStateOf(EmbedStatus.LOADING) }

  val session = remember { WindowsEmbeddedBrowserSession() }
  val hostCanvas = remember {
    NativeWebHostCanvas().apply {
      addComponentListener(object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent?) {
          session.attachHost(this@apply)
          session.syncBounds()
        }

        override fun componentShown(e: ComponentEvent?) {
          session.attachHost(this@apply)
          session.syncBounds()
        }
      })
      addHierarchyListener { e ->
        if ((e.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L && isDisplayable) {
          session.attachHost(this@apply)
        }
      }
    }
  }

  DisposableEffect(Unit) {
    ActiveDesktopWebAiRegistry.register(session)
    onDispose {
      ActiveDesktopWebAiRegistry.unregister(session)
    }
  }

  LaunchedEffect(showServicePicker) {
    session.setHiddenForOverlay(showServicePicker)
    hostCanvas.isVisible = !showServicePicker
  }

  LaunchedEffect(cfg.currentUrl, useVpnProxy, vpnRunning, reloadCounter, showServicePicker) {
    if (showServicePicker && !FlexAiServiceChoicePrefs.isChosen) {
      return@LaunchedEffect
    }
    if (showServicePicker) {
      return@LaunchedEffect
    }
    embedStatus = EmbedStatus.LOADING
    val ok = session.launchAndEmbed(
      url = cfg.currentUrl,
      useSocksProxy = useVpnProxy && vpnRunning
    )
    embedStatus = if (ok) EmbedStatus.EMBEDDED else EmbedStatus.FAILED
  }

  val provider = cfg.activeProvider
  val accent = provider.brandAccentColor()

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colors.background)
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      // Верхняя Liquid Glass панель управления AI-сайтом
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        LiquidGlassSurface(
          modifier = Modifier.size(44.dp),
          shape = CircleShape,
          cornerRadius = 22.dp,
          contentAlignment = Alignment.Center
        ) {
          NavigationButtonBack(onButtonClicked = {
            ActiveDesktopWebAiRegistry.unregister(session)
            close()
          })
        }

        // Текущий AI-сервис + быстрая смена
        LiquidGlassSurface(
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .clickable {
              RichHaptics.perform(HapticPattern.CLICK)
              showServicePicker = !showServicePicker
            },
          shape = RoundedCornerShape(22.dp),
          cornerRadius = 22.dp,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
          ) {
          FlexAiLiquidCapsuleBadge(
  height = 26.dp,
  minWidth = 38.dp,
  horizontalPadding = 8.dp,
  fontSize = 11.5.sp,
  letterSpacing = 0.8.sp,
  blurRadius = 4.5.dp
)
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = provider.displayName,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = cfg.displayHost,
                fontSize = 11.5.sp,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(accent.copy(alpha = 0.16f))
                .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
              Text(
                text = if (showServicePicker) "Back to site" else "Change AI",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent
              )
            }
          }
        }

        // Кнопки: VPN, Reload, Внешний браузер
        LiquidGlassSurface(
          modifier = Modifier.height(44.dp),
          shape = RoundedCornerShape(22.dp),
          cornerRadius = 22.dp,
          contentAlignment = Alignment.Center
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            if (vpnRunning) {
              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(percent = 50))
                  .background(
                    if (useVpnProxy) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                    else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
                  )
                  .clickable {
                    useVpnProxy = !useVpnProxy
                    reloadCounter++
                  }
                  .padding(horizontal = 9.dp, vertical = 5.dp)
              ) {
                Text(
                  text = if (useVpnProxy) "VPN On" else "VPN Off",
                  fontSize = 11.5.sp,
                  fontWeight = FontWeight.SemiBold,
                  color = if (useVpnProxy) MaterialTheme.colors.primary else MaterialTheme.colors.secondary
                )
              }
            }

            TextButton(
              onClick = {
                showServicePicker = false
                reloadCounter++
              },
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
              Text("Reload", fontSize = 12.sp, color = MaterialTheme.colors.primary)
            }

            TextButton(
              onClick = { openInSystemBrowser(cfg.currentUrl) },
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
              Text("↗", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.secondary)
            }
          }
        }
      }

      // Область встроенного браузера
      Box(
        modifier = Modifier
          .weight(1f)
          .fillMaxWidth()
          .padding(horizontal = 8.dp)
          .padding(bottom = 8.dp)
          .clip(RoundedCornerShape(20.dp))
          .background(MaterialTheme.colors.surface)
      ) {
        if (isWindowsOs()) {
          SwingPanel(
            background = MaterialTheme.colors.surface,
            factory = { hostCanvas },
            update = { canvas ->
              canvas.isVisible = !showServicePicker
              session.attachHost(canvas)
              session.syncBounds()
            },
            modifier = Modifier.fillMaxSize()
          )
        }

        if (!showServicePicker && embedStatus == EmbedStatus.LOADING) {
          Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            CircularProgressIndicator(color = accent)
            Text(
              text = "Opening ${provider.displayName} inside SimpleX FLEX...",
              fontSize = 14.sp,
              color = MaterialTheme.colors.onSurface
            )
            OutlinedButton(
              onClick = { openInSystemBrowser(cfg.currentUrl) },
              shape = RoundedCornerShape(14.dp)
            ) {
              Text("Open in System Browser")
            }
          }
        }

        if (!showServicePicker && embedStatus == EmbedStatus.FAILED) {
          Column(
            modifier = Modifier
              .align(Alignment.Center)
              .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            FlexAiLiquidCapsuleBadge(
  height = 54.dp,
  minWidth = 96.dp,
  horizontalPadding = 22.dp,
  fontSize = 22.sp,
  letterSpacing = 1.8.sp,
  blurRadius = 7.dp
)
            Text(
              text = "Could not embed browser inside window",
              fontSize = 16.sp,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.onSurface
            )
            Text(
              text = "Install Microsoft Edge or Google Chrome to open ${provider.displayName} directly inside SimpleX FLEX.",
              fontSize = 13.sp,
              color = MaterialTheme.colors.secondary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton(
                onClick = { reloadCounter++ },
                shape = RoundedCornerShape(14.dp)
              ) {
                Text("Retry")
              }
              Button(
                onClick = { openInSystemBrowser(cfg.currentUrl) },
                shape = RoundedCornerShape(14.dp)
              ) {
                Text("Open in Browser")
              }
            }
          }
        }

        // Панель выбора / смены сервиса (рисуется чисто поверх, т.к. нативный браузер скрыт через SW_HIDE)
        if (showServicePicker) {
          Box(
            modifier = Modifier
              .fillMaxSize()
              .background(MaterialTheme.colors.background.copy(alpha = 0.92f)),
            contentAlignment = Alignment.Center
          ) {
            LiquidGlassSurface(
              modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .padding(16.dp),
              shape = RoundedCornerShape(26.dp),
              cornerRadius = 26.dp,
              blurRadius = 10.dp
            ) {
              FlexAiServicePickerContent(
                isFirstChoice = !FlexAiServiceChoicePrefs.isChosen,
                onDismiss = {
                  if (FlexAiServiceChoicePrefs.isChosen) {
                    showServicePicker = false
                  } else {
                    ActiveDesktopWebAiRegistry.unregister(session)
                    close()
                  }
                },
                onSelected = { _ ->
                  showServicePicker = false
                  reloadCounter++
                }
              )
            }
          }
        }
      }
    }
  }
}

private fun isWindowsOs(): Boolean =
  System.getProperty("os.name", "").lowercase().contains("win")

private fun snapshotChromiumWindowHandles(): Set<Long> {
  val handles = HashSet<Long>()
  if (!isWindowsOs()) return handles
  runCatching {
    val clsBuf = CharArray(128)
    User32.INSTANCE.EnumWindows(WinUser.WNDENUMPROC { hwnd, _ ->
      val len = User32.INSTANCE.GetClassName(hwnd, clsBuf, clsBuf.size)
      if (len > 0) {
        val cls = String(clsBuf, 0, len)
        if (cls.startsWith("Chrome_WidgetWin_1")) {
          handles.add(Pointer.nativeValue(hwnd.pointer))
        }
      }
      true
    }, null)
  }
  return handles
}

private fun findLaunchedChromiumWindow(targetPid: Int, existingHandles: Set<Long>): WinDef.HWND? {
  if (!isWindowsOs()) return null
  var exactPidMatch: WinDef.HWND? = null
  var newWindowMatch: WinDef.HWND? = null
  val clsBuf = CharArray(128)
  val pidRef = IntByReference()
  val rect = WinDef.RECT()

  runCatching {
    User32.INSTANCE.EnumWindows(WinUser.WNDENUMPROC { hwnd, _ ->
      if (!User32.INSTANCE.IsWindowVisible(hwnd)) return@WNDENUMPROC true
      val len = User32.INSTANCE.GetClassName(hwnd, clsBuf, clsBuf.size)
      if (len <= 0) return@WNDENUMPROC true
      val cls = String(clsBuf, 0, len)
      if (!cls.startsWith("Chrome_WidgetWin_1")) return@WNDENUMPROC true

      User32.INSTANCE.GetWindowRect(hwnd, rect)
      val w = rect.right - rect.left
      val h = rect.bottom - rect.top
      if (w < 160 || h < 120) return@WNDENUMPROC true

      User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef)
      val hwndVal = Pointer.nativeValue(hwnd.pointer)
      if (pidRef.value == targetPid) {
        exactPidMatch = hwnd
        return@WNDENUMPROC false
      }
      if (newWindowMatch == null && hwndVal !in existingHandles) {
        newWindowMatch = hwnd
      }
      true
    }, null)
  }
  return exactPidMatch ?: newWindowMatch
}

private fun findChromiumBrowserExecutable(): File? {
  val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
  val programFilesX86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
  val localAppData = System.getenv("LOCALAPPDATA") ?: ""
  val candidates = listOf(
    File(programFilesX86, "Microsoft\\Edge\\Application\\msedge.exe"),
    File(programFiles, "Microsoft\\Edge\\Application\\msedge.exe"),
    File(programFiles, "Google\\Chrome\\Application\\chrome.exe"),
    File(programFilesX86, "Google\\Chrome\\Application\\chrome.exe"),
    File(localAppData, "Google\\Chrome\\Application\\chrome.exe"),
    File(programFiles, "BraveSoftware\\Brave-Browser\\Application\\brave.exe"),
    File(localAppData, "BraveSoftware\\Brave-Browser\\Application\\brave.exe")
  )
  return candidates.firstOrNull { it.exists() && it.isFile }
}

private fun openInSystemBrowser(url: String) {
  runCatching {
    if (Desktop.isDesktopSupported()) {
      Desktop.getDesktop().browse(URI(url))
    }
  }
}
