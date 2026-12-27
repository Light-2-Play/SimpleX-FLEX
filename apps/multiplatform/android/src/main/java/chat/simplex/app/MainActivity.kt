package chat.simplex.app

import chat.simplex.common.ui.theme.MonetPalette
import chat.simplex.common.ui.theme.getMonetPalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.os.*
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.fragment.app.FragmentActivity
import chat.simplex.app.model.NtfManager
import chat.simplex.app.model.NtfManager.getUserIdFromIntent
import chat.simplex.common.*
import chat.simplex.common.helpers.*
import chat.simplex.common.model.*
import chat.simplex.common.ui.theme.*
import chat.simplex.common.views.chatlist.*
import chat.simplex.common.views.helpers.*
import chat.simplex.common.views.onboarding.*
import chat.simplex.common.platform.*
import chat.simplex.res.*
import java.io.File
import java.io.FileInputStream
import java.lang.ref.WeakReference
import chat.simplex.app.SingBoxService
import chat.simplex.common.views.chat.item.LocalVoiceTranscriptionWidget
import chat.simplex.app.ai.VoiceTranscriptionBox
import androidx.compose.runtime.CompositionLocalProvider
import chat.simplex.common.platform.UsbPanicDetector
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.media.MediaMetadataRetriever
import chat.simplex.common.views.usersettings.LocalStoryVideoPlayer
import chat.simplex.common.views.usersettings.LocalStoryImageViewer
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll


var showSingBoxDialogState = mutableStateOf(false)
var openByeDpiDialog: (() -> Unit)? = null

class MainActivity: FragmentActivity() {
  companion object {
    const val OLD_ANDROID_UI_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
  }

  private var tempContentCallback: ((String?) -> Unit)? = null
  private var tempContentMediaType: TemporaryMediaType = TemporaryMediaType.PHOTO

  private val tempMediaLauncher = registerForActivityResult(
    androidx.activity.result.contract.ActivityResultContracts.GetContent()
  ) { uri: Uri? ->
    val cb = tempContentCallback
    val requestedType = tempContentMediaType
    tempContentCallback = null

    if (uri != null && cb != null) {
      lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        try {
          val isVideo = requestedType == TemporaryMediaType.VIDEO ||
            contentResolver.getType(uri)?.startsWith("video/") == true

          if (isVideo) {
            val retriever = MediaMetadataRetriever()
            try {
              contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                retriever.setDataSource(pfd.fileDescriptor)
              }

              val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L

              if (durationMs > 61_000L) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                  chat.simplex.common.views.helpers.AlertManager.shared.showAlertMsg(
                    "Video too long",
                    "The maximum video length for Temporary Content is 60 seconds."
                  )
                  cb(null)
                }
                return@launch
              }

              val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 512, 512)
              } else {
                retriever.getFrameAtTime(0)
              }
              if (frame != null) {
                val thumbDir = File(getAppFilePath(""), "temporary_content")
                if (!thumbDir.exists()) thumbDir.mkdirs()
                val thumbFile = File(thumbDir, "last_video_thumb.jpg")
                java.io.ByteArrayOutputStream().use { stream ->
                  frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 78, stream)
                  thumbFile.writeBytes(stream.toByteArray())
                }
                frame.recycle()
              }
            } catch (e: Exception) {
              android.util.Log.e("MainActivity", "Video processing failed: ${e.message}")
            } finally {
              retriever.release()
            }
          }

          val ext = if (isVideo) "mp4" else "jpg"
          val tempFile = File(cacheDir, "temp_upload_${System.currentTimeMillis()}.$ext")
          contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
              input.copyTo(output)
            }
          }

          if (!tempFile.exists() || tempFile.length() == 0L) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { cb(null) }
            return@launch
          }

          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            cb(tempFile.absolutePath)
          }
        } catch (e: Exception) {
          android.util.Log.e("MainActivity", "Copying failed: ${e.message}")
          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { cb(null) }
        }
      }
    } else {
      cb?.invoke(null)
    }
  }

 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  if (UsbPanicAndroidCore.enforceInActivity(this)) {
    return
  }
  UsbPanicAndroidCore.startMonitoring(this)
    mainActivity = WeakReference(this)

        NfcBridge.init(application)

    StorySyncManager.startBackgroundObserver(chatModel)
    TemporaryChatManager.startBackgroundObserver(chatModel)


    chat.simplex.common.views.usersettings.TemporaryContentPickerBridge.pickMedia = { mediaType, callback ->
      tempContentMediaType = mediaType
      tempContentCallback = callback
      val mime = if (mediaType == TemporaryMediaType.VIDEO) "video/*" else "image/*"
      tempMediaLauncher.launch(mime)
    }

    openByeDpiDialog = {
      showSingBoxDialogState.value = true
    }
    chat.simplex.common.views.chatlist.ByeDpiBridge.showDialog = {
      showSingBoxDialogState.value = true
    }
    chat.simplex.common.views.chatlist.ByeDpiBridge.isRunning.value = SingBoxService.isRunning
       SingBoxService.ensureAutoUpdaterStarted(applicationContext)


    MediaQualityManager.init(applicationContext)

        FlexAndroidVoiceHooks.transcribeWhisper = { fileSource, modelId ->
      val mType = if (modelId == "base") {
        chat.simplex.app.ai.WhisperModelType.BASE
      } else {
        chat.simplex.app.ai.WhisperModelType.TINY
      }
      chat.simplex.app.ai.VoiceTranscriptionManager.getTranscriber(applicationContext).transcribe(fileSource, mType)
    }
    FlexAndroidVoiceHooks.decodeTo16kMonoPcm = { fileSource ->
      chat.simplex.app.ai.AudioDecoder.decodeTo16kMonoSamples(fileSource)
    }


    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      getMonetPalette = { isDark ->
        if (isDark) {
          val accentPrimary = Color(getColor(android.R.color.system_accent1_200))
          val accentSecondary = Color(getColor(android.R.color.system_accent2_200))
          val baseDark = Color(getColor(android.R.color.system_neutral1_900))
          val surfaceDark = Color(getColor(android.R.color.system_neutral1_800))

          MonetPalette(
            primary = accentPrimary,
            primaryVariant = Color(getColor(android.R.color.system_accent1_300)),
            background = lerp(baseDark, accentPrimary, 0.045f),
            surface = lerp(surfaceDark, accentPrimary, 0.12f),
            onPrimary = Color(getColor(android.R.color.system_accent1_900)),
            onBackground = Color(getColor(android.R.color.system_neutral1_50)),
            onSurface = Color(getColor(android.R.color.system_neutral1_50)),
            sentMessage = lerp(Color(getColor(android.R.color.system_accent1_800)), accentPrimary, 0.18f),
            sentQuote = Color(getColor(android.R.color.system_accent1_700)),
            receivedMessage = lerp(surfaceDark, accentSecondary, 0.14f),
            receivedQuote = lerp(surfaceDark, accentSecondary, 0.24f),
            primaryVariant2 = Color(getColor(android.R.color.system_accent2_700))
          )
        } else {
          val accentPrimary = Color(getColor(android.R.color.system_accent1_600))
          val accentSoft = Color(getColor(android.R.color.system_accent1_100))
          val accent2Soft = Color(getColor(android.R.color.system_accent2_100))

          MonetPalette(
            primary = accentPrimary,
            primaryVariant = Color(getColor(android.R.color.system_accent1_500)),
            background = lerp(Color.White, accentSoft, 0.35f),
            surface = lerp(Color.White, accentSoft, 0.65f),
            onPrimary = Color.White,
            onBackground = Color(getColor(android.R.color.system_neutral1_900)),
            onSurface = Color(getColor(android.R.color.system_neutral1_900)),
            sentMessage = lerp(Color.White, accentSoft, 0.85f),
            sentQuote = Color(getColor(android.R.color.system_accent1_200)),
            receivedMessage = lerp(Color.White, accent2Soft, 0.55f),
            receivedQuote = lerp(Color.White, accent2Soft, 0.85f),
            primaryVariant2 = accentSoft
          )
        }
      }
    }

    platform.androidSetNightModeIfSupported()
    val c = CurrentColors.value.colors
    platform.androidSetStatusAndNavigationBarAppearance(c.isLight, c.isLight)
    applyAppLocale(ChatModel.controller.appPrefs.appLanguage)

    if (savedInstanceState == null) {
      processNotificationIntent(intent)
      processIntent(intent)
      processExternalIntent(intent)
    }

    if (ChatController.appPrefs.privacyProtectScreen.get()) {
      window.setFlags(
        WindowManager.LayoutParams.FLAG_SECURE,
        WindowManager.LayoutParams.FLAG_SECURE
      )
    }

  try {
  android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
    try {
      val autoStart = getSharedPreferences("flex_proxy_prefs", MODE_PRIVATE)
        .getBoolean("singbox_auto_start", false)
      if (autoStart && !isFinishing && !isDestroyed && !UsbPanicAndroidCore.shouldBlockStartup(this@MainActivity)) {
        SingBoxService.start(this@MainActivity)
      }
    } catch (e: Throwable) {
      android.util.Log.e("SimpleXMod", "SingBox Startup Error", e)
    }
  }, 1000)
} catch (e: Throwable) {
  android.util.Log.e("SimpleXMod", "Handler Call failure", e)
}
    enableEdgeToEdge()

      setContent {
      CompositionLocalProvider(
        LocalStoryVideoPlayer provides { filePath: String, modifier: androidx.compose.ui.Modifier ->
          androidx.compose.runtime.key(filePath) {
            StoryHdrVideoPlayer(filePath = filePath, modifier = modifier)
          }
        },
        
        LocalStoryImageViewer provides { filePath: String, modifier: androidx.compose.ui.Modifier ->
          androidx.compose.runtime.key(filePath) {
            var decodedBitmap by remember(filePath) { mutableStateOf<android.graphics.Bitmap?>(null) }
            LaunchedEffect(filePath) {
              decodedBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                  val file = File(filePath)
                  if (!file.exists() || file.length() <= 512L) return@withContext null
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val src = android.graphics.ImageDecoder.createSource(file)
                    android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                      val maxSide = 2048
                      val w = info.size.width
                      val h = info.size.height
                      if (w > maxSide || h > maxSide) {
                        val scale = maxSide.toFloat() / maxOf(w, h).toFloat()
                        decoder.setTargetSize(
                          (w * scale).toInt().coerceAtLeast(1),
                          (h * scale).toInt().coerceAtLeast(1)
                        )
                      }
                      decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                  } else {
                    android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                  }
                } catch (e: Exception) {
                  android.util.Log.e("StoryImage", "Decode error: ${e.message}")
                  null
                }
              }
            }

            androidx.compose.ui.viewinterop.AndroidView(
              factory = { ctx ->
                android.widget.ImageView(ctx).apply {
                  scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                }
              },
              update = { iv ->
                iv.setImageBitmap(decodedBitmap)
              },
              modifier = modifier
            )
          }
        }
      ) {
        val rootBackdropState = rememberChatBackdropState()
        val isSingBoxOpen = showSingBoxDialogState.value
        Box(Modifier.fillMaxSize()) {
          // Захватываем экран в буфер только пока открыто окно VLESS (0 нагрузки в обычной работе)
          Box(
            Modifier
              .fillMaxSize()
              .captureChatBackdrop(if (isSingBoxOpen) rootBackdropState else null)
          ) {
            AppScreen()
          }
          CompositionLocalProvider(LocalChatBackdrop provides rootBackdropState) {
            SingBoxComposeDialogs(this@MainActivity)
          }
        }
      }
    }

    SimplexApp.context.schedulePeriodicServiceRestartWorker()
    SimplexApp.context.schedulePeriodicWakeUp()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      window.decorView.post {
        LiquidShaderPool.prewarmAsync(includeUltra = LiquidCapsuleConfig.ultraMode)
      }
    }
  }

   override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (UsbPanicAndroidCore.enforceInActivity(this)) {
      return
    }
    processNotificationIntent(intent)
    processIntent(intent)
    processExternalIntent(intent)
  }

  override fun onResume() {
    super.onResume()
    if (UsbPanicAndroidCore.enforceInActivity(this)) {
      return
    }
    FrozenHolidayConfig.refreshDateWindow()
    AppLock.recheckAuthState()
    chat.simplex.common.views.chatlist.ByeDpiBridge.isRunning.value = SingBoxService.isRunning
    AirMailBackgroundRunner.onUiForeground(this)
  }

  override fun onPause() {
    super.onPause()
    AppLock.appWasHidden()
  }

    override fun onStop() {
    super.onStop()
    VideoPlayerHolder.stopAll()
    AppLock.appWasHidden()
    AirMailBackgroundRunner.onUiBackground()
  }

  override fun onDestroy() {
    super.onDestroy()
   SingBoxService.stop(clearAutoStart = false)
  }

  override fun onBackPressed() {
    val canFinishActivity = (
      onBackPressedDispatcher.hasEnabledCallbacks()
        || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        || isTaskRoot
    ) && SimplexApp.context.chatModel.sharedContent.value !is SharedContent.Forward
    if (canFinishActivity) {
      super.onBackPressed()
    }

    if (!onBackPressedDispatcher.hasEnabledCallbacks() && ChatController.appPrefs.performLA.get()) {
      AppLock.clearAuthState()
      AppLock.laFailed.value = true
    }
    if (!onBackPressedDispatcher.hasEnabledCallbacks()) {
      val sharedContent = chatModel.sharedContent.value
      chatModel.sharedContent.value = null
      if (sharedContent is SharedContent.Forward) {
        chatModel.chatId.value = sharedContent.fromChatInfo.id
      }
      if (canFinishActivity) {
        finish()
      }
    }
  }
}

// =====================================================================
// MONET COLORS FOR SINGBOX DIALOG (M3 EXPRESSIVE)
// =====================================================================
data class DirectMonetColors(
  val surface: Color,
  val background: Color,
  val onSurface: Color,
  val onSurfaceVariant: Color,
  val primary: Color,
  val onPrimary: Color,
  val primaryContainer: Color,
  val onPrimaryContainer: Color,
  val outline: Color
)

@Composable
fun rememberDirectMonetColors(context: android.content.Context = androidx.compose.ui.platform.LocalContext.current): DirectMonetColors {
  val isLight = CurrentColors.value.colors.isLight
  return remember(isLight) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      if (isLight) {
        val primary = Color(ContextCompat.getColor(context, android.R.color.system_accent1_600))
        val accentSoft = Color(ContextCompat.getColor(context, android.R.color.system_accent1_100))
        DirectMonetColors(
          surface = lerp(Color.White, accentSoft, 0.28f),
          background = lerp(Color.White, accentSoft, 0.55f),
          onSurface = Color(ContextCompat.getColor(context, android.R.color.system_neutral1_900)),
          onSurfaceVariant = Color(ContextCompat.getColor(context, android.R.color.system_accent2_700)),
          primary = primary,
          onPrimary = Color.White,
          primaryContainer = accentSoft,
          onPrimaryContainer = Color(ContextCompat.getColor(context, android.R.color.system_accent1_900)),
          outline = primary.copy(alpha = 0.22f)
        )
      } else {
        val primary = Color(ContextCompat.getColor(context, android.R.color.system_accent1_200))
        val baseSurface = Color(ContextCompat.getColor(context, android.R.color.system_neutral1_800))
        val baseBg = Color(ContextCompat.getColor(context, android.R.color.system_neutral1_900))
        DirectMonetColors(
          surface = lerp(baseSurface, primary, 0.12f),
          background = lerp(baseBg, primary, 0.05f),
          onSurface = Color(ContextCompat.getColor(context, android.R.color.system_neutral1_50)),
          onSurfaceVariant = Color(ContextCompat.getColor(context, android.R.color.system_accent2_200)),
          primary = primary,
          onPrimary = Color.White,
          primaryContainer = Color(ContextCompat.getColor(context, android.R.color.system_accent1_700)).copy(alpha = 0.55f),
          onPrimaryContainer = Color(ContextCompat.getColor(context, android.R.color.system_accent1_100)),
          outline = primary.copy(alpha = 0.25f)
        )
      }
    } else {
      if (isLight) {
        DirectMonetColors(
          surface = Color.White,
          background = Color(0xFFF6F2FA),
          onSurface = Color(0xFF1C1B1F),
          onSurfaceVariant = Color(0xFF49454F),
          primary = Color(0xFF6750A4),
          onPrimary = Color.White,
          primaryContainer = Color(0xFFEADDFF),
          onPrimaryContainer = Color(0xFF21005D),
          outline = Color(0xFF79747E).copy(alpha = 0.3f)
        )
      } else {
        DirectMonetColors(
          surface = Color(0xFF211F26),
          background = Color(0xFF141218),
          onSurface = Color(0xFFE6E1E5),
          onSurfaceVariant = Color(0xFFCAC4D0),
          primary = Color(0xFFD0BCFF),
          onPrimary = Color(0xFF381E72),
          primaryContainer = Color(0xFF4F378B),
          onPrimaryContainer = Color(0xFFEADDFF),
          outline = Color(0xFF938F99).copy(alpha = 0.3f)
        )
      }
    }
  }
}

// =====================================================================
// COMPOSE DIALOG COMPONENTS (LIQUID GLASS + MONET + RICH HAPTICS)
// =====================================================================
@Composable
fun SingBoxComposeDialogs(activity: MainActivity) {
  if (!showSingBoxDialogState.value) return

  val currentTheme by CurrentColors.collectAsState()
  val isLight = currentTheme.colors.isLight
  val monet = rememberDirectMonetColors(activity)
  var showCustomInputDialog by remember { mutableStateOf(false) }

  BackHandler {
    RichHaptics.perform(HapticPattern.TICK)
    if (showCustomInputDialog) {
      showCustomInputDialog = false
    } else {
      showSingBoxDialogState.value = false
    }
  }

  var appeared by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) { appeared = true }
  val animProgress by animateFloatAsState(
    targetValue = if (appeared) 1f else 0f,
    animationSpec = tween(durationMillis = 170, easing = FastOutSlowInEasing),
    label = "SingBoxLiquidAnim"
  )

  val isRunning = chat.simplex.common.views.chatlist.ByeDpiBridge.isRunning.value
  val isConnecting = SingBoxService.isConnectingState.value
  val isUpdating = SingBoxService.isUpdatingState.value
  val cachedCount = SingBoxService.cachedCountState.value
  val statusDetail = SingBoxService.statusDetailState.value
  val detectedRegime = SingBoxService.detectedRegimeState.value
  val lastDiagnosis = SingBoxService.lastDiagnosisState.value
  val lastUpdatedMs = FlexVlessRefreshConfig.lastUpdatedMsState.value

  val cardShape = RoundedCornerShape(30.dp)
  val scrimColor = Color.Black.copy(alpha = (if (isLight) 0.28f else 0.46f) * animProgress)
  val dialogLiquidTint = if (isLight) {
    lerp(monet.surface, monet.primary, 0.08f).copy(alpha = 0.62f)
  } else {
    lerp(monet.surface, monet.primary, 0.14f).copy(alpha = 0.64f)
  }
  val innerPillBorder = remember(isLight, monet.primary) {
    Brush.linearGradient(
      colors = if (isLight) {
        listOf(
          Color.White.copy(alpha = 0.78f),
          monet.primary.copy(alpha = 0.24f),
          Color.White.copy(alpha = 0.42f)
        )
      } else {
        listOf(
          Color.White.copy(alpha = 0.26f),
          monet.primary.copy(alpha = 0.28f),
          Color.White.copy(alpha = 0.08f)
        )
      }
    )
  }

  MaterialTheme(colors = currentTheme.colors) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(scrimColor)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null
        ) {
          RichHaptics.perform(HapticPattern.TICK)
          if (showCustomInputDialog) {
            showCustomInputDialog = false
          } else {
            showSingBoxDialogState.value = false
          }
        },
      contentAlignment = Alignment.Center
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .statusBarsPadding()
          .navigationBarsPadding()
          .imePadding()
          .padding(horizontal = 20.dp, vertical = 16.dp)
          .graphicsLayer {
            alpha = animProgress
            val s = 0.94f + 0.06f * animProgress
            scaleX = s
            scaleY = s
          }
          .shadow(elevation = 16.dp, shape = cardShape, clip = false)
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {}
          )
      ) {
        LiquidGlassSurface(
          modifier = Modifier
            .fillMaxWidth()
            .expressiveContainerSize(),
          shape = cardShape,
          cornerRadius = 30.dp,
          blurRadius = 7.5.dp,
          tintColor = dialogLiquidTint,
          contentColor = monet.onSurface
        ) {
          if (!showCustomInputDialog) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
            ) {
              var selectedCountry by remember {
                mutableStateOf(SingBoxService.getCountry(activity))
              }

              val limits = listOf(25, 50, 100, 0, -1)
              val options = listOf(
                "25 Servers (Lite)",
                "50 Servers (Mid)",
                "100 Servers (High)",
                "All available (Ultra)",
                "Custom VLESS / Subscription"
              )

              var selectedIndex by remember {
                val isCustom = SingBoxService.isCustomMode(activity)
                val curLim = SingBoxService.getServerLimit(activity)
                mutableStateOf(
                  if (isCustom) 4 else {
                    val idx = limits.indexOf(curLim)
                    if (idx == -1) 0 else idx
                  }
                )
              }

              val modeLabel = if (SingBoxService.isCustomMode(activity)) {
                "Custom VLESS"
              } else {
                "Auto • ${SingBoxService.selectedCountryState.value.code}"
              }
              val statusTitle = when {
                isConnecting -> statusDetail.ifBlank { "Connecting..." }
                isUpdating -> statusDetail.ifBlank { "Updating VLESS keys..." }
                isRunning -> statusDetail.ifBlank { "VLESS active ($modeLabel)" }
                statusDetail.isNotBlank() -> statusDetail
                cachedCount > 0 -> "VLESS disabled • $cachedCount cached (${FlexVlessRefreshConfig.formatLastUpdated(lastUpdatedMs)})"
                else -> "VLESS disabled"
              }

              val isErrorStatus = !isRunning && !isConnecting && !isUpdating &&
                (statusDetail.startsWith("Error") ||
                  statusDetail.startsWith("Failure") ||
                  statusDetail.startsWith("Failed") ||
                  statusDetail.startsWith("Update failed"))

              val statusPillBg by animateColorAsState(
                targetValue = when {
                  isErrorStatus -> Color(0xFFB3261E).copy(alpha = 0.24f)
                  isRunning || isConnecting || isUpdating -> monet.primaryContainer.copy(alpha = if (isLight) 0.72f else 0.58f)
                  else -> monet.background.copy(alpha = if (isLight) 0.55f else 0.45f)
                },
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f)
              )
              val statusContentColor by animateColorAsState(
                targetValue = when {
                  isErrorStatus -> if (isLight) Color(0xFFB3261E) else Color(0xFFF2B8B5)
                  isRunning || isConnecting || isUpdating -> monet.primary
                  else -> monet.onSurfaceVariant
                },
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f)
              )

              val infiniteTransition = rememberInfiniteTransition()
              val pulseScale by infiniteTransition.animateFloat(
                initialValue = 0.85f,
                targetValue = 1.25f,
                animationSpec = infiniteRepeatable(
                  animation = tween(900),
                  repeatMode = RepeatMode.Reverse
                )
              )

              Text(
                text = "VLESS Proxy Settings",
                color = monet.onSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
              )
              Spacer(modifier = Modifier.height(10.dp))

              // Liquid status pill
              Row(
                modifier = Modifier
                  .clip(CircleShape)
                  .background(statusPillBg)
                  .border(0.85.dp, statusContentColor.copy(alpha = 0.30f), CircleShape)
                  .expressiveContainerSize()
                  .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Box(
                  modifier = Modifier
                    .size(8.dp)
                    .graphicsLayer {
                      val s = if (isRunning || isConnecting || isUpdating) pulseScale else 1f
                      scaleX = s
                      scaleY = s
                    }
                    .background(statusContentColor, CircleShape)
                )
                Text(
                  text = statusTitle,
                  color = statusContentColor,
                  fontSize = 13.sp,
                  fontWeight = FontWeight.Medium,
                  maxLines = 2
                )
              }

              // Regional VLESS parser country selector + manual Update button
              AnimatedVisibility(visible = selectedIndex != 4) {
                Column(modifier = Modifier.fillMaxWidth()) {
                  Spacer(modifier = Modifier.height(14.dp))
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    Text(
                      text = "VLESS Parser Country",
                      color = monet.onSurfaceVariant,
                      fontSize = 12.5.sp,
                      fontWeight = FontWeight.SemiBold
                    )
                    val regimeSuffix = lastDiagnosis?.let { " • ${it.type.displayName}" }
                      ?: detectedRegime?.let { " • ${it.displayName}" }.orEmpty()
                    Text(
                      text = "${selectedCountry.flag} ${selectedCountry.displayName}$regimeSuffix",
                      color = monet.primary,
                      fontSize = 12.5.sp,
                      fontWeight = FontWeight.SemiBold
                    )
                  }
                  Spacer(modifier = Modifier.height(8.dp))
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    SingboxCountry.entries.forEach { country ->
                      val isChipSelected = selectedCountry == country
                      val chipInteraction = remember { MutableInteractionSource() }
                      val chipBg by animateColorAsState(
                        targetValue = if (isChipSelected) {
                          monet.primary.copy(alpha = 0.92f)
                        } else {
                          if (isLight) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.06f)
                        },
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = 460f)
                      )
                      Box(
                        modifier = Modifier
                          .expressivePress(chipInteraction, targetScale = 0.94f)
                          .clip(CircleShape)
                          .background(chipBg)
                          .border(
                            width = if (isChipSelected) 0.85.dp else 0.6.dp,
                            color = if (isChipSelected) Color.White.copy(alpha = 0.35f) else monet.outline.copy(alpha = 0.25f),
                            shape = CircleShape
                          )
                          .clickable(
                            interactionSource = chipInteraction,
                            indication = LocalIndication.current,
                            enabled = !isConnecting && !isUpdating
                          ) {
                            if (selectedCountry != country) {
                              RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                              selectedCountry = country
                            } else {
                              RichHaptics.perform(HapticPattern.TICK)
                            }
                          }
                          .padding(horizontal = 12.dp, vertical = 7.dp)
                      ) {
                        Text(
                          text = "${country.flag} ${country.code}",
                          color = if (isChipSelected) monet.onPrimary else monet.onSurface,
                          fontSize = 12.5.sp,
                          fontWeight = if (isChipSelected) FontWeight.SemiBold else FontWeight.Medium
                        )
                      }
                    }
                  }

                  Spacer(modifier = Modifier.height(10.dp))

                  // Manual subscription update bar for the selected country
                  val updateInteraction = remember { MutableInteractionSource() }
                  val updateBarShape = RoundedCornerShape(16.dp)
                  Row(
                    modifier = Modifier
                      .fillMaxWidth()
                      .clip(updateBarShape)
                      .background(if (isLight) Color.White.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.05f))
                      .border(0.6.dp, monet.outline.copy(alpha = 0.22f), updateBarShape)
                      .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                  ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                      Text(
                        text = "VLESS Keys (${selectedCountry.code})",
                        color = monet.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                      )
                      Text(
                        text = when {
                          isUpdating -> "Updating subscriptions..."
                          cachedCount > 0 -> "$cachedCount cached • ${FlexVlessRefreshConfig.formatLastUpdated(lastUpdatedMs)}"
                          else -> "Tap Update to fetch keys"
                        },
                        color = monet.onSurfaceVariant,
                        fontSize = 11.5.sp
                      )
                    }
                    Box(
                      modifier = Modifier
                        .expressivePress(updateInteraction, targetScale = 0.93f)
                        .clip(CircleShape)
                        .background(monet.primaryContainer.copy(alpha = if (isLight) 0.78f else 0.62f))
                        .border(0.85.dp, innerPillBorder, CircleShape)
                        .clickable(
                          interactionSource = updateInteraction,
                          indication = LocalIndication.current,
                          enabled = !isConnecting && !isUpdating
                        ) {
                          SingBoxService.setCountry(activity, selectedCountry)
                          SingBoxService.setCustomMode(activity, false)
                          SingBoxService.setServerLimit(activity, limits[selectedIndex])
                          SingBoxService.updateKeysManually(activity)
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                      contentAlignment = Alignment.Center
                    ) {
                      Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                      ) {
                        if (isUpdating) {
                          CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = monet.onPrimaryContainer
                          )
                          Text(
                            text = "Updating",
                            color = monet.onPrimaryContainer,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                          )
                        } else {
                          Text(
                            text = "Update",
                            color = monet.onPrimaryContainer,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                          )
                        }
                      }
                    }
                  }
                }
              }

              Spacer(modifier = Modifier.height(16.dp))

              options.forEachIndexed { index, text ->
                val isSelected = selectedIndex == index
                val rowInteraction = remember { MutableInteractionSource() }
                val rowShape = RoundedCornerShape(16.dp)

                val rowBg by animateColorAsState(
                  targetValue = if (isSelected) {
                    monet.primaryContainer.copy(alpha = if (isLight) 0.70f else 0.56f)
                  } else {
                    if (isLight) Color.White.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.05f)
                  },
                  animationSpec = spring(dampingRatio = 0.85f, stiffness = 460f)
                )
                val dotScale by animateFloatAsState(
                  targetValue = if (isSelected) 1f else 0f,
                  animationSpec = ExpressiveSprings.Bouncy
                )

                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .expressivePress(
                      interactionSource = rowInteraction,
                      targetScale = 0.965f
                    )
                    .clip(rowShape)
                    .background(rowBg)
                    .then(
                      if (isSelected) {
                        Modifier.border(0.85.dp, innerPillBorder, rowShape)
                      } else {
                        Modifier.border(0.5.dp, monet.outline.copy(alpha = 0.14f), rowShape)
                      }
                    )
                    .clickable(
                      interactionSource = rowInteraction,
                      indication = LocalIndication.current,
                      enabled = !isConnecting && !isUpdating
                    ) {
                      if (selectedIndex != index) {
                        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                        selectedIndex = index
                      } else {
                        RichHaptics.perform(HapticPattern.TICK)
                      }
                    }
                    .padding(vertical = 12.dp, horizontal = 12.dp),
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  Box(
                    modifier = Modifier
                      .size(20.dp)
                      .border(
                        width = 2.dp,
                        color = if (isSelected) monet.primary else monet.outline.copy(alpha = 0.65f),
                        shape = CircleShape
                      ),
                    contentAlignment = Alignment.Center
                  ) {
                    if (dotScale > 0.01f) {
                      Box(
                        modifier = Modifier
                          .size(10.dp)
                          .graphicsLayer {
                            scaleX = dotScale
                            scaleY = dotScale
                          }
                          .background(monet.primary, CircleShape)
                      )
                    }
                  }
                  Spacer(modifier = Modifier.width(14.dp))
                  Text(
                    text = text,
                    color = if (isSelected) monet.onPrimaryContainer else monet.onSurface,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = 15.sp
                  )
                }
                if (index < options.lastIndex) {
                  Spacer(modifier = Modifier.height(5.dp))
                }
              }

              Spacer(modifier = Modifier.height(22.dp))

              val disableInteraction = remember { MutableInteractionSource() }
              val cancelInteraction = remember { MutableInteractionSource() }
              val applyInteraction = remember { MutableInteractionSource() }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
              ) {
                TextButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.TOGGLE_OFF)
                    SingBoxService.stop()
                    activity.getSharedPreferences("flex_proxy_prefs", android.content.Context.MODE_PRIVATE)
                      .edit().putBoolean("singbox_auto_start", false).apply()
                    showSingBoxDialogState.value = false
                  },
                  interactionSource = disableInteraction,
                  modifier = Modifier.expressivePress(disableInteraction, targetScale = 0.93f),
                  shape = CircleShape,
                  colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                ) {
                  Text("Disable", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(4.dp))
                TextButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.TICK)
                    showSingBoxDialogState.value = false
                  },
                  interactionSource = cancelInteraction,
                  modifier = Modifier.expressivePress(cancelInteraction, targetScale = 0.93f),
                  shape = CircleShape,
                  colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                ) {
                  Text("Cancel", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                  onClick = {
                    if (selectedIndex == 4) {
                      RichHaptics.perform(HapticPattern.CLICK)
                      showCustomInputDialog = true
                    } else {
                      RichHaptics.perform(HapticPattern.TOGGLE_ON)
                      SingBoxService.setCountry(activity, selectedCountry)
                      SingBoxService.setCustomMode(activity, false)
                      SingBoxService.setServerLimit(activity, limits[selectedIndex])
                      if (SingBoxService.isRunning) SingBoxService.restart(activity)
                      else SingBoxService.start(activity)
                      activity.getSharedPreferences("flex_proxy_prefs", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean("singbox_auto_start", true).apply()
                      showSingBoxDialogState.value = false
                    }
                  },
                  enabled = !isUpdating,
                  interactionSource = applyInteraction,
                  modifier = Modifier
                    .expressivePress(applyInteraction, targetScale = 0.93f)
                    .expressiveContainerSize()
                    .border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                  shape = CircleShape,
                  colors = ButtonDefaults.buttonColors(
                    backgroundColor = monet.primary.copy(alpha = 0.92f),
                    contentColor = monet.onPrimary
                  ),
                  elevation = ButtonDefaults.elevation(0.dp, 0.dp)
                ) {
                  Text(
                    text = when {
                      selectedIndex == 4 -> "Configure"
                      isRunning -> "Apply"
                      else -> "Turn On"
                    },
                    fontWeight = FontWeight.SemiBold
                  )
                }
              }
            }
          } else {
            val clipboardManager = LocalClipboardManager.current

            Column(
              modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
            ) {
              Text(
                text = "Custom VLESS or link",
                color = monet.onSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
              )
              Spacer(modifier = Modifier.height(12.dp))

              var customKey by remember { mutableStateOf(SingBoxService.getCustomKey(activity)) }
              val trimmedKey = customKey.trim()
              val isCustomSubUrl = trimmedKey.startsWith("http://", ignoreCase = true) ||
                trimmedKey.startsWith("https://", ignoreCase = true)

              Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                val pasteInteraction = remember { MutableInteractionSource() }
                Box(
                  modifier = Modifier
                    .expressivePress(pasteInteraction, targetScale = 0.93f)
                    .clip(CircleShape)
                    .background(monet.primaryContainer.copy(alpha = if (isLight) 0.72f else 0.56f))
                    .border(0.85.dp, innerPillBorder, CircleShape)
                    .clickable(
                      interactionSource = pasteInteraction,
                      indication = LocalIndication.current
                    ) {
                      val clipText = clipboardManager.getText()?.text?.trim().orEmpty()
                      if (clipText.isNotEmpty()) {
                        RichHaptics.perform(HapticPattern.CLICK)
                        customKey = clipText
                      } else {
                        RichHaptics.perform(HapticPattern.WARNING)
                      }
                    }
                ) {
                  Text(
                    text = "Paste",
                    color = monet.onPrimaryContainer,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                  )
                }

                if (isCustomSubUrl) {
                  val subUpdateInteraction = remember { MutableInteractionSource() }
                  Box(
                    modifier = Modifier
                      .expressivePress(subUpdateInteraction, targetScale = 0.93f)
                      .clip(CircleShape)
                      .background(monet.primaryContainer.copy(alpha = if (isLight) 0.72f else 0.56f))
                      .border(0.85.dp, innerPillBorder, CircleShape)
                      .clickable(
                        interactionSource = subUpdateInteraction,
                        indication = LocalIndication.current,
                        enabled = !isConnecting && !isUpdating
                      ) {
                        SingBoxService.setCustomMode(activity, true)
                        SingBoxService.setCustomKey(activity, trimmedKey)
                        SingBoxService.updateKeysManually(activity)
                      }
                  ) {
                    Text(
                      text = if (isUpdating) "Updating..." else "Update",
                      color = monet.onPrimaryContainer,
                      fontSize = 13.sp,
                      fontWeight = FontWeight.SemiBold,
                      modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                  }
                }

                if (customKey.isNotEmpty()) {
                  val clearInteraction = remember { MutableInteractionSource() }
                  Box(
                    modifier = Modifier
                      .expressivePress(clearInteraction, targetScale = 0.93f)
                      .clip(CircleShape)
                      .background(monet.background.copy(alpha = if (isLight) 0.55f else 0.45f))
                      .border(0.85.dp, monet.outline.copy(alpha = 0.4f), CircleShape)
                      .clickable(
                        interactionSource = clearInteraction,
                        indication = LocalIndication.current
                      ) {
                        RichHaptics.perform(HapticPattern.TICK)
                        customKey = ""
                      }
                  ) {
                    Text(
                      text = "Clear",
                      color = monet.onSurfaceVariant,
                      fontSize = 13.sp,
                      fontWeight = FontWeight.Medium,
                      modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                  }
                }
              }

              Spacer(modifier = Modifier.height(12.dp))

              val fieldShape = RoundedCornerShape(18.dp)
              TextField(
                value = customKey,
                onValueChange = { customKey = it },
                placeholder = { Text("vless://... or https://...", color = monet.onSurfaceVariant.copy(alpha = 0.65f)) },
                colors = TextFieldDefaults.textFieldColors(
                  textColor = monet.onSurface,
                  placeholderColor = monet.onSurfaceVariant.copy(alpha = 0.65f),
                  backgroundColor = monet.background.copy(alpha = if (isLight) 0.52f else 0.45f),
                  focusedIndicatorColor = Color.Transparent,
                  unfocusedIndicatorColor = Color.Transparent,
                  cursorColor = monet.primary
                ),
                modifier = Modifier
                  .fillMaxWidth()
                  .height(120.dp)
                  .clip(fieldShape)
                  .border(0.85.dp, innerPillBorder, fieldShape),
                maxLines = 5
              )

              Spacer(modifier = Modifier.height(22.dp))

              val backInteraction = remember { MutableInteractionSource() }
              val connectInteraction = remember { MutableInteractionSource() }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
              ) {
                TextButton(
                  onClick = {
                    RichHaptics.perform(HapticPattern.TICK)
                    showCustomInputDialog = false
                  },
                  interactionSource = backInteraction,
                  modifier = Modifier.expressivePress(backInteraction, targetScale = 0.93f),
                  shape = CircleShape,
                  colors = ButtonDefaults.textButtonColors(contentColor = monet.primary)
                ) {
                  Text("Back", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                  onClick = {
                    if (trimmedKey.isNotEmpty()) {
                      RichHaptics.perform(HapticPattern.TOGGLE_ON)
                      SingBoxService.setCustomMode(activity, true)
                      SingBoxService.setCustomKey(activity, trimmedKey)
                      if (SingBoxService.isRunning) SingBoxService.restart(activity)
                      else SingBoxService.start(activity)
                      activity.getSharedPreferences("flex_proxy_prefs", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean("singbox_auto_start", true).apply()
                      showCustomInputDialog = false
                      showSingBoxDialogState.value = false
                    } else {
                      RichHaptics.perform(HapticPattern.WARNING)
                    }
                  },
                  enabled = !isUpdating,
                  interactionSource = connectInteraction,
                  modifier = Modifier
                    .expressivePress(connectInteraction, targetScale = 0.93f)
                    .border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                  shape = CircleShape,
                  colors = ButtonDefaults.buttonColors(
                    backgroundColor = monet.primary.copy(alpha = 0.92f),
                    contentColor = monet.onPrimary
                  ),
                  elevation = ButtonDefaults.elevation(0.dp, 0.dp)
                ) {
                  Text("Connect", fontWeight = FontWeight.SemiBold)
                }
              }
            }
          }
        }
      }
    }
  }
}


// =====================================================================
// APP INTENTS
// =====================================================================
fun processNotificationIntent(intent: Intent?) {
  val userId = getUserIdFromIntent(intent)
  when (intent?.action) {
        AirMailBackgroundRunner.ACTION_OPEN_AIRMAIL_CHAT -> {
      val sid = intent.getStringExtra(AirMailBackgroundRunner.EXTRA_AIRMAIL_SESSION_ID)
      if (!sid.isNullOrBlank()) {
        chat.simplex.p2p.mail.AirMailBridge.openNativeChat(sid)
      }
    }
    NtfManager.OpenChatAction -> {
      val chatId = intent.getStringExtra("chatId")
      Log.d("MainActivity", "processNotificationIntent: OpenChatAction $chatId")
      if (chatId != null) {
        ntfManager.openChatAction(userId, chatId)
      }
    }
    NtfManager.ShowChatsAction -> {
      Log.d("MainActivity", "processNotificationIntent: ShowChatsAction")
      ntfManager.showChatsAction(userId)
    }
    NtfManager.AcceptCallAction -> {
      val chatId = intent.getStringExtra("chatId")
      if (chatId == null || chatId == "") return
      Log.d("MainActivity", "processNotificationIntent: AcceptCallAction $chatId")
      ntfManager.acceptCallAction(chatId)
    }
  }
}

@Suppress("DEPRECATION")
fun processIntent(intent: Intent?) {
  when (intent?.action) {
    Intent.ACTION_VIEW -> {
      val uri = intent.data
      if (uri != null) {
        chatModel.appOpenUrl.value = null to uri.toString()
      } else {
        AlertManager.shared.showAlertMsg(
          generalGetString(MR.strings.error_parsing_uri_title),
          generalGetString(MR.strings.error_parsing_uri_desc)
        )
      }
    }
    android.nfc.NfcAdapter.ACTION_NDEF_DISCOVERED -> {
      val nfcUri = intent.data?.toString() ?: run {
        val rawMsgs = intent.getParcelableArrayExtra(android.nfc.NfcAdapter.EXTRA_NDEF_MESSAGES)
        rawMsgs
          ?.asSequence()
          ?.mapNotNull { it as? android.nfc.NdefMessage }
          ?.flatMap { it.records.asSequence() }
          ?.mapNotNull { it.toUri()?.toString() }
          ?.firstOrNull { it.isNotBlank() }
      }
      if (!nfcUri.isNullOrBlank()) {
        chatModel.appOpenUrl.value = null to nfcUri
      } else {
        AlertManager.shared.showAlertMsg(
          generalGetString(MR.strings.error_parsing_uri_title),
          generalGetString(MR.strings.error_parsing_uri_desc)
        )
      }
    }
  }
}

fun processExternalIntent(intent: Intent?) {
  when (intent?.action) {
    Intent.ACTION_SEND -> {
      chatModel.chatId.value = null
      chatModel.clearOverlays.value = true
      when {
        intent.type == "text/plain" -> {
          val text = intent.getStringExtra(Intent.EXTRA_TEXT)
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.File(text ?: "", uri.toURI())
          } else if (text != null) {
            chatModel.sharedContent.value = SharedContent.Text(text)
          }
        }
        isMediaIntent(intent) -> {
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.Media(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", listOf(uri.toURI()))
          }
        }
        else -> {
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.File(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", uri.toURI())
          }
        }
      }
    }
    Intent.ACTION_SEND_MULTIPLE -> {
      chatModel.chatId.value = null
      chatModel.clearOverlays.value = true
      when {
        isMediaIntent(intent) -> {
          val uris = intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM) as? List<Uri>
          if (uris != null) {
            if (uris.any { it.scheme != "content" }) return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.Media(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", uris.map { it.toURI() })
          }
        }
        else -> {}
      }
    }
  }
}

fun isMediaIntent(intent: Intent): Boolean =
  intent.type?.startsWith("image/") == true || intent.type?.startsWith("video/") == true
