@file:OptIn(
    androidx.camera.camera2.interop.ExperimentalCamera2Interop::class,
    androidx.camera.video.ExperimentalPersistentRecording::class
)

package chat.simplex.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.MaterialTheme
import androidx.compose.material.darkColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import chat.simplex.common.platform.BluetoothMicAndroidCore
import chat.simplex.common.platform.ExpressiveWavyRecordingBar
import chat.simplex.common.platform.LiquidGlassSurface
import chat.simplex.common.platform.LocalChatBackdrop
import chat.simplex.common.platform.captureChatBackdrop
import chat.simplex.common.platform.rememberChatBackdropState
import chat.simplex.common.views.helpers.expressivePress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import android.content.Context


private enum class Camera2ExtOption(
    val prefKey: String,
    val extensionMode: Int,
    val chipLabel: String,
    val badgeLabel: String,
    val processingTitle: String
) {
    NONE("none", ExtensionMode.NONE, "Off", "", "Обработка снимка"),
    AUTO("auto", ExtensionMode.AUTO, "Auto", "AUTO", "Улучшение кадра"),
    HDR("hdr", ExtensionMode.HDR, "HDR", "HDR", "Обработка HDR"),
    NIGHT("night", ExtensionMode.NIGHT, "Night", "NIGHT", "Ночная съёмка"),
    BOKEH("bokeh", ExtensionMode.BOKEH, "Portrait", "PORTRAIT", "Портретный режим"),
    FACE_RETOUCH("retouch", ExtensionMode.FACE_RETOUCH, "Retouch", "RETOUCH", "Обработка кадра");

    companion object {
        val VENDOR_CANDIDATES = listOf(AUTO, HDR, NIGHT, BOKEH, FACE_RETOUCH)

        fun fromPrefKey(key: String?): Camera2ExtOption =
            entries.firstOrNull { it.prefKey == key } ?: NONE
    }
}

class CameraActivity : ComponentActivity() {

    companion object {
        private const val CAMERA_PREFS_NAME = "flex_camera_prefs"
        private const val KEY_ASPECT_RATIO = "selected_aspect_ratio"
        private const val KEY_EXTENSION_MODE = "selected_camera2_extension"
    }

    private var activeRecording: Recording? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var outputUri: Uri? = null

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.CAMERA] == true) {
            startCameraUI()
        } else {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        outputUri = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
            ?: intent.data

        val permissionsToRequest = mutableListOf(Manifest.permission.CAMERA)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }

        val hasCameraPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (hasCameraPermission) {
            startCameraUI()
        } else {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        }
    }

    override fun onDestroy() {
        activeRecording?.stop()
        activeRecording = null
        BluetoothMicAndroidCore.forceRelease(this)
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    private fun startCameraUI() {
        setContent {
            CameraScreen(
                onImageCaptured = {
                    finish()
                },
                onError = {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                },
                onClose = {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            )
        }
    }

    private fun formatZoomLabel(zoom: Float, compactPreset: Boolean = false): String {
        return when {
            zoom < 0.95f -> {
                val rounded = (zoom * 10f).roundToInt() / 10f
                if (compactPreset && abs(rounded - 0.5f) < 0.06f) ".5"
                else if (compactPreset) String.format(".%d", (rounded * 10f).roundToInt())
                else String.format("%.1f×", rounded)
            }
            zoom >= 9.95f -> "${zoom.roundToInt()}×"
            else -> {
                val rounded = (zoom * 10f).roundToInt() / 10f
                val whole = rounded.roundToInt()
                if (abs(rounded - whole) < 0.05f && compactPreset) {
                    "${whole}×"
                } else {
                    String.format("%.1f×", rounded)
                }
            }
        }
    }

    @kotlin.OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun CameraScreen(
        onImageCaptured: () -> Unit,
        onError: (Exception) -> Unit,
        onClose: () -> Unit
    ) {
        var cachedPreviewView by remember { mutableStateOf<PreviewView?>(null) }
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val coroutineScope = rememberCoroutineScope()
        val density = LocalDensity.current
        val hostView = LocalView.current

        fun hapticTick() {
            hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }

        fun hapticClick() {
            hostView.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    HapticFeedbackConstants.CONTEXT_CLICK
                } else {
                    HapticFeedbackConstants.KEYBOARD_TAP
                }
            )
        }

        fun hapticHeavy() {
            hostView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

        fun hapticSuccess() {
            hostView.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                }
            )
        }

        val cameraPrefs = remember(context) {
            context.getSharedPreferences(CAMERA_PREFS_NAME, Context.MODE_PRIVATE)
        }

        var lensFacing by remember { mutableStateOf(CameraSelector.LENS_FACING_BACK) }
        var flipSpinTarget by remember { mutableFloatStateOf(0f) }

        // Google Camera2 Extensions state
        var selectedExtension by remember {
            mutableStateOf(Camera2ExtOption.fromPrefKey(cameraPrefs.getString(KEY_EXTENSION_MODE, Camera2ExtOption.NONE.prefKey)))
        }
        var lastNonOffExtension by remember {
            mutableStateOf(if (selectedExtension != Camera2ExtOption.NONE) selectedExtension else Camera2ExtOption.NIGHT)
        }
        var availableExtensions by remember { mutableStateOf(listOf(Camera2ExtOption.NONE)) }
        var activeBoundExtension by remember { mutableStateOf(Camera2ExtOption.NONE) }
        var activeExtensionLatencyMs by remember { mutableLongStateOf(0L) }
        var isExtensionMenuOpen by remember { mutableStateOf(false) }

        var selectedAspectRatio by remember {
            val saved = cameraPrefs.getString(KEY_ASPECT_RATIO, "4:3")
            mutableStateOf(if (saved == "1:1") "1:1" else "4:3")
        }

        val persistentVideoCapture = remember {
            val qualitySelector = QualitySelector.from(
                Quality.HD,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
            )
            val recorder = Recorder.Builder()
                .setAspectRatio(AspectRatio.RATIO_4_3)
                .setQualitySelector(qualitySelector)
                .apply {
                    BluetoothMicAndroidCore.applyToCameraXRecorderBuilder(this, context)
                }
                .build()
            VideoCapture.Builder(recorder)
                .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .build()
        }

        var currentCamera by remember { mutableStateOf<Camera?>(null) }
        var currentImageCapture by remember { mutableStateOf<ImageCapture?>(null) }
        var currentVideoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(persistentVideoCapture) }
        var isRecordingVideo by remember { mutableStateOf(false) }
        var isSwitchingCamera by remember { mutableStateOf(false) }
        var pendingVideoFromExtension by remember { mutableStateOf(false) }

        var minZoomRatio by remember { mutableFloatStateOf(1.0f) }
        var maxZoomRatio by remember { mutableFloatStateOf(1.0f) }
        var currentZoomRatio by remember { mutableFloatStateOf(1.0f) }

        // Состояния Horizontal Zoom Wheel (механика Pixel Camera)
        var isZoomWheelExpanded by remember { mutableStateOf(false) }
        var isZoomWheelInteracting by remember { mutableStateOf(false) }
        var zoomInteractionCounter by remember { mutableIntStateOf(0) }

        LaunchedEffect(isZoomWheelExpanded, isZoomWheelInteracting, zoomInteractionCounter) {
            if (isZoomWheelExpanded) {
                isExtensionMenuOpen = false
                if (!isZoomWheelInteracting) {
                    delay(2400L)
                    isZoomWheelExpanded = false
                }
            }
        }

        var isProcessingExtensionCapture by remember { mutableStateOf(false) }

        // Динамические токены Monet
        val monetAccent = remember(context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Color(ContextCompat.getColor(context, android.R.color.system_accent1_200))
            } else {
                Color(0xFFD0BCFF)
            }
        }
        val monetAccentSoft = remember(context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Color(ContextCompat.getColor(context, android.R.color.system_accent1_100))
            } else {
                Color.White
            }
        }
        val monetOnAccent = remember(context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Color(ContextCompat.getColor(context, android.R.color.system_accent1_900))
            } else {
                Color(0xFF1A1424)
            }
        }

        // Тёмная стеклянная палитра для LiquidGlassSurface поверх видоискателя
        val cameraGlassTint = remember(monetAccent) {
            lerp(Color(0xFF0A1219), monetAccent, 0.14f).copy(alpha = 0.42f)
        }
        val activeGlassTint = remember(monetAccent) {
            monetAccent.copy(alpha = 0.84f)
        }
        val dangerGlassTint = remember {
            Color(0xFF3E0F14).copy(alpha = 0.58f)
        }
        val viewfinderBorderBrush = remember(monetAccent) {
            Brush.linearGradient(
                listOf(
                    Color.White.copy(alpha = 0.24f),
                    monetAccent.copy(alpha = 0.22f),
                    Color.White.copy(alpha = 0.08f)
                )
            )
        }

        var recordingTimeSeconds by remember { mutableIntStateOf(0) }
        var isRecordingLocked by remember { mutableStateOf(false) }
        var lockDragOffsetY by remember { mutableFloatStateOf(0f) }
        var isCancellingRecording by remember { mutableStateOf(false) }
        var isShutterPressed by remember { mutableStateOf(false) }

        var isTorchOn by remember { mutableStateOf(false) }
        val hasFlashUnit = remember(currentCamera) {
            currentCamera?.cameraInfo?.hasFlashUnit() == true
        }

        val toggleTorch: () -> Unit = {
            currentCamera?.let { cam ->
                if (cam.cameraInfo.hasFlashUnit()) {
                    val nextState = !isTorchOn
                    runCatching {
                        cam.cameraControl.enableTorch(nextState)
                        isTorchOn = nextState
                        hapticClick()
                    }
                }
            }
        }

        lateinit var startVideoRecordingRef: (VideoCapture<Recorder>) -> Unit

        @OptIn(ExperimentalCamera2Interop::class)
        fun bindCamera(previewView: PreviewView, forceBypassExtension: Boolean = false) {
            val cameraProviderFuture = ProcessCameraProvider.getInstance(context)

            cameraProviderFuture.addListener({
                val cameraProvider = runCatching { cameraProviderFuture.get() }.getOrNull() ?: run {
                    isSwitchingCamera = false
                    return@addListener
                }

                val extensionsManagerFuture = ExtensionsManager.getInstanceAsync(context, cameraProvider)
                extensionsManagerFuture.addListener({
                    val extensionsManager = runCatching { extensionsManagerFuture.get() }.getOrNull()

                    val baseSelector = CameraSelector.Builder()
                        .requireLensFacing(lensFacing)
                        .build()

                    val supported = mutableListOf(Camera2ExtOption.NONE)
                    if (extensionsManager != null) {
                        for (candidate in Camera2ExtOption.VENDOR_CANDIDATES) {
                            val isAvail = runCatching {
                                extensionsManager.isExtensionAvailable(baseSelector, candidate.extensionMode)
                            }.getOrDefault(false)
                            if (isAvail) supported.add(candidate)
                        }
                    }
                    availableExtensions = supported

                    val effectiveExtension = if (
                        !forceBypassExtension &&
                        !isRecordingVideo &&
                        !pendingVideoFromExtension &&
                        selectedExtension != Camera2ExtOption.NONE &&
                        selectedExtension in supported &&
                        extensionsManager != null
                    ) {
                        selectedExtension
                    } else {
                        Camera2ExtOption.NONE
                    }

                    fun configureActiveCamera(camera: Camera) {
                        currentCamera = camera

                        camera.cameraInfo.zoomState.observe(lifecycleOwner) { state ->
                            if (currentCamera != camera) return@observe
                            minZoomRatio = state.minZoomRatio
                            maxZoomRatio = state.maxZoomRatio
                            if (!isZoomWheelInteracting) {
                                currentZoomRatio = state.zoomRatio
                            }
                        }

                        if (!camera.cameraInfo.hasFlashUnit() && isTorchOn) {
                            isTorchOn = false
                        }

                        val exposureState = camera.cameraInfo.exposureState
                        if (exposureState.isExposureCompensationSupported && effectiveExtension == Camera2ExtOption.NONE) {
                            runCatching { camera.cameraControl.setExposureCompensationIndex(0) }
                        }
                    }

                    val rotation = previewView.display?.rotation
                        ?: (context as? Activity)?.windowManager?.defaultDisplay?.rotation
                        ?: Surface.ROTATION_0

                    val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                    val targetRational = when {
                        selectedAspectRatio == "1:1" -> Rational(1, 1)
                        isLandscape -> Rational(4, 3)
                        else -> Rational(3, 4)
                    }

                    val viewPort = ViewPort.Builder(targetRational, rotation)
                        .setScaleType(ViewPort.FILL_CENTER)
                        .build()

                    try {
                        cameraProvider.unbindAll()

                        if (effectiveExtension != Camera2ExtOption.NONE && extensionsManager != null) {
                            val extSelector = extensionsManager.getExtensionEnabledCameraSelector(
                                baseSelector,
                                effectiveExtension.extensionMode
                            )

                            activeExtensionLatencyMs = runCatching {
                                extensionsManager.getEstimatedCaptureLatencyRange(
                                    baseSelector,
                                    effectiveExtension.extensionMode
                                )?.upper ?: 0L
                            }.getOrDefault(0L)

                            fun bindExtensionStreams(useResolutionSelector: Boolean, useViewPort: Boolean): Pair<Camera, ImageCapture> {
                                val resSelector = if (useResolutionSelector) {
                                    ResolutionSelector.Builder()
                                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                                        .build()
                                } else {
                                    null
                                }

                                val extPreviewBuilder = Preview.Builder().setTargetRotation(rotation)
                                if (resSelector != null) {
                                    extPreviewBuilder.setResolutionSelector(resSelector)
                                }
                                val extPreview = extPreviewBuilder.build().also {
                                    it.setSurfaceProvider(previewView.surfaceProvider)
                                }

                                val extCaptureBuilder = ImageCapture.Builder()
                                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                    .setTargetRotation(rotation)
                                if (resSelector != null) {
                                    extCaptureBuilder.setResolutionSelector(resSelector)
                                }
                                val extCapture = extCaptureBuilder.build()

                                val boundCamera = if (useViewPort) {
                                    val group = UseCaseGroup.Builder()
                                        .setViewPort(viewPort)
                                        .addUseCase(extPreview)
                                        .addUseCase(extCapture)
                                        .build()
                                    cameraProvider.bindToLifecycle(lifecycleOwner, extSelector, group)
                                } else {
                                    cameraProvider.bindToLifecycle(lifecycleOwner, extSelector, extPreview, extCapture)
                                }
                                return boundCamera to extCapture
                            }

                            val (camera, extCapture) = try {
                                bindExtensionStreams(useResolutionSelector = true, useViewPort = true)
                            } catch (e: Exception) {
                                Log.w("CameraActivity", "Camera2 Extension ${effectiveExtension.chipLabel} rejected ResolutionSelector, retrying with ViewPort only", e)
                                cameraProvider.unbindAll()
                                try {
                                    bindExtensionStreams(useResolutionSelector = false, useViewPort = true)
                                } catch (e2: Exception) {
                                    Log.w("CameraActivity", "Camera2 Extension ${effectiveExtension.chipLabel} rejected ViewPort, retrying bare streams", e2)
                                    cameraProvider.unbindAll()
                                    bindExtensionStreams(useResolutionSelector = false, useViewPort = false)
                                }
                            }

                            currentImageCapture = extCapture
                            currentVideoCapture = null
                            activeBoundExtension = effectiveExtension
                            configureActiveCamera(camera)
                            Log.d(
                                "CameraActivity",
                                "Camera2 Extension bound: ${effectiveExtension.chipLabel} (est. latency <= ${activeExtensionLatencyMs}ms)"
                            )
                        } else {
                            activeBoundExtension = Camera2ExtOption.NONE
                            activeExtensionLatencyMs = 0L

                            val cameraInfo = cameraProvider.getCameraInfo(baseSelector)
                            val camera2Info = Camera2CameraInfo.from(cameraInfo)

                            val availableStabilizationModes = camera2Info.getCameraCharacteristic(
                                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                            ) ?: intArrayOf()

                            val availableOisModes = camera2Info.getCameraCharacteristic(
                                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                            ) ?: intArrayOf()

                            val supportsOis = availableOisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)

                            fun bindMatchedStreams(
                                aspectStrategy: AspectRatioStrategy,
                                videoCaptureToBind: VideoCapture<Recorder>
                            ): Camera {
                                val resolutionSelector = ResolutionSelector.Builder()
                                    .setAspectRatioStrategy(aspectStrategy)
                                    .build()

                                val previewBuilder = Preview.Builder()
                                    .setResolutionSelector(resolutionSelector)
                                    .setTargetRotation(rotation)
                                val camera2Preview = Camera2Interop.Extender(previewBuilder)

                                if (supportsOis && lensFacing == CameraSelector.LENS_FACING_BACK) {
                                    camera2Preview.setCaptureRequestOption(
                                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                                    )
                                }

                                // Используем только PREVIEW_STABILIZATION (API 33+), чтобы EIS одинаково кропил и превью, и видео
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    availableStabilizationModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                                ) {
                                    camera2Preview.setCaptureRequestOption(
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                                    )
                                }

                                val preview = previewBuilder.build().also {
                                    it.setSurfaceProvider(previewView.surfaceProvider)
                                }

                                val imageCapture = if (!isRecordingVideo && !pendingVideoFromExtension) {
                                    val captureBuilder = ImageCapture.Builder()
                                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                        .setResolutionSelector(resolutionSelector)
                                        .setTargetRotation(rotation)

                                    val camera2Capture = Camera2Interop.Extender(captureBuilder)
                                    if (supportsOis && lensFacing == CameraSelector.LENS_FACING_BACK) {
                                        camera2Capture.setCaptureRequestOption(
                                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                                        )
                                    }
                                    captureBuilder.build()
                                } else {
                                    null
                                }

                                videoCaptureToBind.setTargetRotation(rotation)
                                currentImageCapture = imageCapture
                                currentVideoCapture = videoCaptureToBind

                                val useCaseGroupBuilder = UseCaseGroup.Builder()
                                    .setViewPort(viewPort)
                                    .addUseCase(preview)
                                    .addUseCase(videoCaptureToBind)
                                if (imageCapture != null) {
                                    useCaseGroupBuilder.addUseCase(imageCapture)
                                }

                                return cameraProvider.bindToLifecycle(
                                    lifecycleOwner,
                                    baseSelector,
                                    useCaseGroupBuilder.build()
                                )
                            }

                            val camera = try {
                                // Единый 4:3 сенсорный поток для Preview, ImageCapture и VideoCapture -> 100% совпадение 1:1 и 4:3
                                bindMatchedStreams(
                                    aspectStrategy = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                                    videoCaptureToBind = persistentVideoCapture
                                )
                            } catch (e: IllegalArgumentException) {
                                Log.w("CameraActivity", "4:3 video bind unsupported, falling back to 16:9 matched streams", e)
                                cameraProvider.unbindAll()
                                val fallbackRecorder = Recorder.Builder()
                                    .setAspectRatio(AspectRatio.RATIO_16_9)
                                    .setQualitySelector(
                                        QualitySelector.from(
                                            Quality.HD,
                                            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
                                        )
                                    )
                                    .apply {
                                        BluetoothMicAndroidCore.applyToCameraXRecorderBuilder(this, context)
                                    }
                                    .build()
                                val fallbackVideoCapture = VideoCapture.Builder(fallbackRecorder)
                                    .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                                    .build()
                                bindMatchedStreams(
                                    aspectStrategy = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY,
                                    videoCaptureToBind = fallbackVideoCapture
                                )
                            }
                            configureActiveCamera(camera)

                            if (pendingVideoFromExtension && activeRecording == null) {
                                pendingVideoFromExtension = false
                                currentVideoCapture?.let { vc ->
                                    startVideoRecordingRef(vc)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("CameraActivity", "Fatal camera binding error", e)
                        pendingVideoFromExtension = false
                    } finally {
                        isSwitchingCamera = false
                    }
                }, ContextCompat.getMainExecutor(context))
            }, ContextCompat.getMainExecutor(context))
        }

        fun stopVideoRecording() {
            activeRecording?.stop()
            activeRecording = null
        }

        fun cancelVideoRecording() {
            isCancellingRecording = true
            pendingVideoFromExtension = false
            activeRecording?.stop()
            activeRecording = null
        }

        fun startVideoRecording(videoCapture: VideoCapture<Recorder>) {
            isCancellingRecording = false
            isExtensionMenuOpen = false
            val videoFile = File(context.cacheDir, "VID_${System.currentTimeMillis()}.mp4")
            val outputOptions = FileOutputOptions.Builder(videoFile).build()

            val hasAudioPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val btMicAcquired = if (hasAudioPermission) {
                BluetoothMicAndroidCore.acquireForRecording(context)
            } else {
                false
            }

            var pending = videoCapture.output
                .prepareRecording(context, outputOptions)
                .asPersistentRecording()
            if (hasAudioPermission) {
                pending = pending.withAudioEnabled()
            }

            try {
                activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            isRecordingVideo = true
                            hapticHeavy()
                        }
                        is VideoRecordEvent.Status -> {
                            val durationSec = (event.recordingStats.recordedDurationNanos / 1_000_000_000L).toInt()
                            recordingTimeSeconds = durationSec
                            if (durationSec >= 120) {
                                stopVideoRecording()
                            }
                        }
                        is VideoRecordEvent.Finalize -> {
                            if (btMicAcquired) {
                                BluetoothMicAndroidCore.release(context)
                            }
                            val activity = context as? Activity
                            val isClosing = activity == null || activity.isFinishing || activity.isDestroyed
                            val wasCancelled = isCancellingRecording || isClosing
                            isCancellingRecording = false
                            isRecordingVideo = false
                            isRecordingLocked = false
                            lockDragOffsetY = 0f
                            recordingTimeSeconds = 0
                            if (!wasCancelled && !event.hasError()) {
                                hapticSuccess()
                                val authority = "${context.packageName}.provider"
                                val videoUri = FileProvider.getUriForFile(context, authority, videoFile)

                                val resultIntent = Intent().apply {
                                    data = videoUri
                                    putExtra("IS_VIDEO", true)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                activity.setResult(Activity.RESULT_OK, resultIntent)
                                activity.finish()
                            } else {
                                videoFile.delete()
                                if (!isClosing && (currentImageCapture == null || selectedExtension != Camera2ExtOption.NONE)) {
                                    cachedPreviewView?.let { bindCamera(it, forceBypassExtension = false) }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (btMicAcquired) {
                    BluetoothMicAndroidCore.release(context)
                }
                videoFile.delete()
                Log.e("CameraActivity", "Failed to start video recording", e)
            }
        }
        startVideoRecordingRef = ::startVideoRecording

        LaunchedEffect(lensFacing, selectedExtension, selectedAspectRatio, cachedPreviewView) {
            cachedPreviewView?.let { pv ->
                bindCamera(pv, forceBypassExtension = isRecordingVideo || pendingVideoFromExtension)
            }
        }

        val lensPresets = remember(minZoomRatio, maxZoomRatio, lensFacing) {
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                buildList {
                    if (minZoomRatio <= 0.85f) {
                        add(minZoomRatio to formatZoomLabel(minZoomRatio, compactPreset = true))
                    }
                    add(1.0f to "1×")
                    if (maxZoomRatio >= 2.0f) {
                        add(2.0f to "2×")
                    }
                }
            } else {
                buildList {
                    if (minZoomRatio <= 0.78f) {
                        add(minZoomRatio to formatZoomLabel(minZoomRatio, compactPreset = true))
                    }
                    add(1.0f to "1×")
                    if (maxZoomRatio >= 2.0f) {
                        add(2.0f to "2×")
                    }
                    if (maxZoomRatio >= 5.0f) {
                        add(5.0f to "5×")
                    }
                }
            }
        }

        // Опорные метки на горизонтальном колесе зума
        val majorWheelMarks = remember(minZoomRatio, maxZoomRatio) {
            val candidates = listOf(minZoomRatio, 1.0f, 2.0f, 5.0f, 10.0f, 20.0f, 30.0f)
                .filter { it >= minZoomRatio - 0.01f && it <= maxZoomRatio + 0.01f }
                .map { it.coerceIn(minZoomRatio, maxZoomRatio) }
            val result = mutableListOf<Pair<Float, String>>()
            for (v in candidates) {
                val tooClose = result.any { abs(log2(v / it.first)) < 0.22f }
                if (!tooClose) {
                    result.add(v to formatZoomLabel(v, compactPreset = true))
                }
            }
            result
        }

        val supportsZoomWheel = maxZoomRatio > minZoomRatio + 0.05f
        val hasAnyCamera2Extensions = availableExtensions.size > 1
        val cameraBackdropState = rememberChatBackdropState()
        val zoomAnim = remember { Animatable(1.0f) }

        val onSelectLens: (Float) -> Unit = { targetRatio ->
            val clamped = targetRatio.coerceIn(minZoomRatio, maxZoomRatio)
            hapticClick()
            val impulse = (clamped - currentZoomRatio).coerceIn(-2f, 2f) * 95f
            cameraBackdropState.pushMotionDelta(impulse)
            coroutineScope.launch {
                zoomAnim.snapTo(currentZoomRatio)
                zoomAnim.animateTo(
                    targetValue = clamped,
                    animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing)
                ) {
                    currentZoomRatio = this.value
                    currentCamera?.cameraControl?.setZoomRatio(this.value)
                }
            }
        }

        val onSelectExtension: (Camera2ExtOption) -> Unit = { option ->
            selectedExtension = option
            if (option != Camera2ExtOption.NONE) {
                lastNonOffExtension = option
            }
            cameraPrefs.edit().putString(KEY_EXTENSION_MODE, option.prefKey).apply()
            hapticClick()
            cameraBackdropState.pushMotionDelta(if (option != Camera2ExtOption.NONE) -85f else 85f)
        }

        val cameraThemeColors = remember(monetAccent, monetOnAccent) {
            darkColors(
                primary = monetAccent,
                primaryVariant = monetAccent,
                onPrimary = monetOnAccent,
                background = Color.Black,
                surface = Color(0xFF0E141A),
                onBackground = Color.White,
                onSurface = Color.White
            )
        }

        MaterialTheme(colors = cameraThemeColors) {
            CompositionLocalProvider(LocalChatBackdrop provides cameraBackdropState) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    // 1. Захватываемый слой: чёрный фон + поднятый видоискатель CameraX
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .captureChatBackdrop(cameraBackdropState)
                            .background(Color.Black)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(top = 68.dp, bottom = 216.dp),
                            contentAlignment = if (selectedAspectRatio == "1:1") Alignment.Center else Alignment.TopCenter
                        ) {
                            val viewfinderShape = RoundedCornerShape(28.dp)
                            Box(
                                modifier = Modifier
                                    .aspectRatio(if (selectedAspectRatio == "1:1") 1f else 3f / 4f)
                                    .clip(viewfinderShape)
                                    .background(Color(0xFF101317))
                                    .border(0.85.dp, viewfinderBorderBrush, viewfinderShape)
                                    .pointerInput(currentCamera, minZoomRatio, maxZoomRatio) {
                                        detectTransformGestures { _, _, zoom, _ ->
                                            if (abs(zoom - 1f) > 0.002f) {
                                                currentCamera?.let { cam ->
                                                    coroutineScope.launch { zoomAnim.stop() }
                                                    val current = cam.cameraInfo.zoomState.value?.zoomRatio ?: currentZoomRatio
                                                    val target = (current * zoom).coerceIn(minZoomRatio, maxZoomRatio)
                                                    currentZoomRatio = target
                                                    cam.cameraControl.setZoomRatio(target)
                                                    if (maxZoomRatio > minZoomRatio + 0.05f) {
                                                        isZoomWheelExpanded = true
                                                        zoomInteractionCounter++
                                                    }
                                                    cameraBackdropState.pushMotionDelta((zoom - 1f) * 260f)
                                                }
                                            }
                                        }
                                    }
                            ) {
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        PreviewView(ctx).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                            scaleType = PreviewView.ScaleType.FILL_CENTER
                                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                            cachedPreviewView = this
                                        }
                                    }
                                )
                            }
                        }
                    }

                    // 2. Верхняя панель: [Закрыть] — [Таймер видео с волной] — [Статус-капсула режима]
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        val closeInteraction = remember { MutableInteractionSource() }
                        LiquidGlassSurface(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .size(46.dp)
                                .expressivePress(closeInteraction, targetScale = 0.90f)
                                .clickable(
                                    interactionSource = closeInteraction,
                                    indication = LocalIndication.current
                                ) {
                                    hapticTick()
                                    if (activeRecording != null || isRecordingVideo) {
                                        cancelVideoRecording()
                                    }
                                    onClose()
                                },
                            shape = CircleShape,
                            cornerRadius = 23.dp,
                            blurRadius = 6.dp,
                            tintColor = cameraGlassTint,
                            contentColor = monetAccentSoft,
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.size(15.dp)) {
                                val stroke = 2.4.dp.toPx()
                                drawLine(monetAccentSoft, Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
                                drawLine(monetAccentSoft, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
                            }
                        }

                        AnimatedVisibility(
                            visible = isRecordingVideo,
                            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.9f),
                            exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.9f),
                            modifier = Modifier.align(Alignment.Center)
                        ) {
                            val minutes = recordingTimeSeconds / 60
                            val seconds = recordingTimeSeconds % 60
                            val timeFormatted = String.format("%02d:%02d / 02:00", minutes, seconds)
                            val pulseTransition = rememberInfiniteTransition(label = "RecPulse")
                            val dotAlpha by pulseTransition.animateFloat(
                                initialValue = 0.35f,
                                targetValue = 1f,
                                animationSpec = infiniteRepeatable(
                                    animation = tween(650),
                                    repeatMode = RepeatMode.Reverse
                                ),
                                label = "RecDotAlpha"
                            )

                            LiquidGlassSurface(
                                shape = RoundedCornerShape(22.dp),
                                cornerRadius = 22.dp,
                                blurRadius = 6.5.dp,
                                tintColor = Color(0xFF1A090B).copy(alpha = 0.56f),
                                contentColor = Color.White
                            ) {
                                Column(
                                    modifier = Modifier
                                        .widthIn(min = 148.dp)
                                        .padding(horizontal = 14.dp, vertical = 7.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(9.dp)
                                                .graphicsLayer { alpha = dotAlpha }
                                                .background(Color(0xFFFF4D4F), CircleShape)
                                        )
                                        BasicText(
                                            text = timeFormatted,
                                            style = TextStyle(
                                                color = Color.White,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        )
                                    }
                                    ExpressiveWavyRecordingBar(
                                        modifier = Modifier.width(126.dp),
                                        isActive = true,
                                        progress = (recordingTimeSeconds / 120f).coerceIn(0.06f, 1f),
                                        color = Color(0xFFFF5A5F),
                                        trackColor = Color.White.copy(alpha = 0.24f),
                                        wavelength = 16.dp,
                                        amplitude = 2.dp,
                                        strokeWidth = 2.4.dp
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = (activeBoundExtension != Camera2ExtOption.NONE && !isRecordingVideo) || isRecordingLocked,
                            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.9f),
                            exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.9f),
                            modifier = Modifier.align(Alignment.CenterEnd)
                        ) {
                            LiquidGlassSurface(
                                shape = RoundedCornerShape(percent = 50),
                                cornerRadius = 18.dp,
                                blurRadius = 6.dp,
                                tintColor = if (isRecordingLocked) activeGlassTint else cameraGlassTint,
                                contentColor = if (isRecordingLocked) monetOnAccent else monetAccent
                            ) {
                                BasicText(
                                    text = if (isRecordingLocked) "LOCKED" else activeBoundExtension.badgeLabel,
                                    style = TextStyle(
                                        color = if (isRecordingLocked) monetOnAccent else monetAccent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.8.sp
                                    ),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }

                    // 3. Нижняя панель управления (Liquid Glass + Camera2 Extensions + Pixel Horizontal Zoom Wheel)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Плавающая панель режимов Google Camera2 Extensions
                        AnimatedVisibility(
                            visible = isExtensionMenuOpen && hasAnyCamera2Extensions && !isRecordingVideo && !isZoomWheelExpanded,
                            enter = fadeIn(tween(160)) + scaleIn(initialScale = 0.92f),
                            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.92f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 16.dp)
                                    .padding(bottom = 8.dp)
                            ) {
                                LiquidGlassSurface(
                                    shape = RoundedCornerShape(percent = 50),
                                    cornerRadius = 24.dp,
                                    blurRadius = 7.dp,
                                    tintColor = cameraGlassTint,
                                    contentColor = monetAccentSoft
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 6.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        availableExtensions.forEach { option ->
                                            val isSelected = option == activeBoundExtension
                                            val chipBg by animateColorAsState(
                                                targetValue = if (isSelected) monetAccent.copy(alpha = 0.92f) else Color.Transparent,
                                                animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
                                                label = "ExtChipBg"
                                            )
                                            val chipTextColor by animateColorAsState(
                                                targetValue = if (isSelected) monetOnAccent else monetAccentSoft,
                                                animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
                                                label = "ExtChipText"
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(percent = 50))
                                                    .background(chipBg)
                                                    .then(
                                                        if (isSelected) {
                                                            Modifier.border(
                                                                0.75.dp,
                                                                Color.White.copy(alpha = 0.45f),
                                                                RoundedCornerShape(percent = 50)
                                                            )
                                                        } else {
                                                            Modifier
                                                        }
                                                    )
                                                    .clickable {
                                                        onSelectExtension(option)
                                                        isExtensionMenuOpen = false
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                BasicText(
                                                    text = option.chipLabel,
                                                    style = TextStyle(
                                                        color = chipTextColor,
                                                        fontSize = 12.sp,
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                        textAlign = TextAlign.Center
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Ряд: [Слева: 4:3 + Фонарик] — [По центру: Зум-капсула / Horizontal Zoom Wheel] — [Справа: Camera2 Extensions]
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(94.dp)
                                .padding(horizontal = 20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val maxWheelWidth = maxWidth.coerceAtMost(360.dp)

                           // СЛЕВА: 4:3 и Фонарик под ним
                            androidx.compose.animation.AnimatedVisibility(
                                visible = !isZoomWheelExpanded,
                                enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.88f),
                                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.88f),
                                modifier = Modifier.align(Alignment.CenterStart)
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val ratioInteraction = remember { MutableInteractionSource() }
                                    LiquidGlassSurface(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .expressivePress(ratioInteraction, targetScale = 0.90f)
                                            .clickable(
                                                interactionSource = ratioInteraction,
                                                indication = LocalIndication.current,
                                                enabled = !isRecordingVideo
                                            ) {
                                                hapticTick()
                                                cameraBackdropState.pushMotionDelta(80f)
                                                val nextRatio = if (selectedAspectRatio == "4:3") "1:1" else "4:3"
                                                selectedAspectRatio = nextRatio
                                                cameraPrefs.edit().putString(KEY_ASPECT_RATIO, nextRatio).apply()
                                            },
                                        shape = CircleShape,
                                        cornerRadius = 21.dp,
                                        blurRadius = 6.dp,
                                        tintColor = cameraGlassTint,
                                        contentColor = monetAccentSoft,
                                        contentAlignment = Alignment.Center
                                    ) {
                                        AnimatedContent(targetState = selectedAspectRatio, label = "RatioLabel") { ratio ->
                                            BasicText(
                                                text = ratio,
                                                style = TextStyle(
                                                    color = monetAccentSoft,
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    textAlign = TextAlign.Center
                                                )
                                            )
                                        }
                                    }

                                    if (hasFlashUnit) {
                                        val torchInteraction = remember { MutableInteractionSource() }
                                        val torchTint by animateColorAsState(
                                            targetValue = if (isTorchOn) activeGlassTint else cameraGlassTint,
                                            animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                                            label = "TorchTint"
                                        )
                                        val torchIconColor by animateColorAsState(
                                            targetValue = if (isTorchOn) monetOnAccent else monetAccentSoft,
                                            animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                                            label = "TorchIcon"
                                        )

                                        LiquidGlassSurface(
                                            modifier = Modifier
                                                .size(42.dp)
                                                .expressivePress(torchInteraction, targetScale = 0.90f)
                                                .clickable(
                                                    interactionSource = torchInteraction,
                                                    indication = LocalIndication.current
                                                ) { toggleTorch() },
                                            shape = CircleShape,
                                            cornerRadius = 21.dp,
                                            blurRadius = 6.dp,
                                            tintColor = torchTint,
                                            contentColor = torchIconColor,
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Canvas(modifier = Modifier.size(17.dp)) {
                                                val path = Path().apply {
                                                    moveTo(size.width * 0.58f, 0f)
                                                    lineTo(size.width * 0.18f, size.height * 0.56f)
                                                    lineTo(size.width * 0.48f, size.height * 0.56f)
                                                    lineTo(size.width * 0.42f, size.height)
                                                    lineTo(size.width * 0.82f, size.height * 0.44f)
                                                    lineTo(size.width * 0.52f, size.height * 0.44f)
                                                    close()
                                                }
                                                drawPath(path = path, color = torchIconColor)
                                            }
                                        }
                                    }
                                }
                            }

                            // ЦЕНТР: Пресеты объективов + раскрываемое Horizontal Zoom Wheel (Pixel Camera)
                            if (supportsZoomWheel) {
                                val collapsedWidth = (lensPresets.size * 38 + (lensPresets.size - 1).coerceAtLeast(0) * 4 + 10).dp
                                val targetWheelWidth by animateDpAsState(
                                    targetValue = if (isZoomWheelExpanded) maxWheelWidth else collapsedWidth,
                                    animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
                                    label = "ZoomWheelWidth"
                                )
                                val targetWheelHeight by animateDpAsState(
                                    targetValue = if (isZoomWheelExpanded) 56.dp else 46.dp,
                                    animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
                                    label = "ZoomWheelHeight"
                                )

                                val pxPerOctave = with(density) { 120.dp.toPx() }
                                val dragSlopPx = with(density) { 8.dp.toPx() }
                                val ticksPerOctave = 10
                                var containerWindowX by remember { mutableFloatStateOf(0f) }

                                Column(
                                    modifier = Modifier.align(Alignment.BottomCenter),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    // Живой индикатор зума над центром колеса
                                    AnimatedVisibility(
                                        visible = isZoomWheelExpanded,
                                        enter = fadeIn(tween(140)) + scaleIn(initialScale = 0.85f),
                                        exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f)
                                    ) {
                                        LiquidGlassSurface(
                                            shape = RoundedCornerShape(percent = 50),
                                            cornerRadius = 14.dp,
                                            blurRadius = 6.dp,
                                            tintColor = activeGlassTint,
                                            contentColor = monetOnAccent
                                        ) {
                                            BasicText(
                                                text = formatZoomLabel(currentZoomRatio, compactPreset = false),
                                                style = TextStyle(
                                                    color = monetOnAccent,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    fontFamily = FontFamily.Monospace,
                                                    textAlign = TextAlign.Center
                                                ),
                                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp)
                                            )
                                        }
                                    }

                                    // Основная стеклянная капсула (единый стабильный pointerInput для тапа, удержания и свайпа)
                                    Box(
                                        modifier = Modifier
                                            .width(targetWheelWidth)
                                            .height(targetWheelHeight)
                                            .onGloballyPositioned { coords ->
                                                containerWindowX = coords.positionInWindow().x
                                            }
                                            .pointerInput(currentCamera, minZoomRatio, maxZoomRatio, lensPresets, majorWheelMarks) {
                                                awaitEachGesture {
                                                    val down = awaitFirstDown(requireUnconsumed = false)
                                                    down.consume()

                                                    val wasExpandedAtDown = isZoomWheelExpanded
                                                    var expandedByHold = false
                                                    var didDrag = false
                                                    val downWindowX = containerWindowX + down.position.x
                                                    var prevWindowX = downWindowX
                                                    val minSafe = minZoomRatio.coerceAtLeast(0.1f)
                                                    val maxSafe = maxZoomRatio.coerceAtLeast(minSafe + 0.01f)
                                                    val logMin = ln(minSafe)
                                                    val logMax = ln(maxSafe)
                                                    var trackedLogZoom = ln(currentZoomRatio.coerceIn(minSafe, maxSafe))
                                                    var lastTickIdx = (log2(currentZoomRatio.coerceIn(minSafe, maxSafe) / minSafe) * ticksPerOctave).roundToInt()

                                                    isZoomWheelInteracting = true
                                                    zoomInteractionCounter++

                                                    val holdJob = coroutineScope.launch {
                                                        if (!wasExpandedAtDown) {
                                                            delay(220L)
                                                            if (!didDrag) {
                                                                expandedByHold = true
                                                                isZoomWheelExpanded = true
                                                                hapticClick()
                                                            }
                                                        }
                                                    }

                                                    try {
                                                        while (true) {
                                                            val event = awaitPointerEvent()
                                                            val change = event.changes.firstOrNull { it.id == down.id }
                                                            if (change == null || !change.pressed) {
                                                                break
                                                            }

                                                            val currWindowX = containerWindowX + change.position.x
                                                            val totalDx = currWindowX - downWindowX
                                                            val stepDx = currWindowX - prevWindowX
                                                            prevWindowX = currWindowX

                                                            if (!didDrag && abs(totalDx) > dragSlopPx) {
                                                                didDrag = true
                                                                holdJob.cancel()
                                                                if (!isZoomWheelExpanded) {
                                                                    isZoomWheelExpanded = true
                                                                    hapticClick()
                                                                }
                                                                coroutineScope.launch { zoomAnim.stop() }
                                                                trackedLogZoom = ln(currentZoomRatio.coerceIn(minSafe, maxSafe))
                                                                lastTickIdx = (log2(currentZoomRatio.coerceIn(minSafe, maxSafe) / minSafe) * ticksPerOctave).roundToInt()
                                                            }

                                                            if (didDrag && stepDx != 0f) {
                                                                change.consume()
                                                                val deltaLog = (-stepDx / pxPerOctave) * ln(2f)
                                                                trackedLogZoom = (trackedLogZoom + deltaLog).coerceIn(logMin, logMax)
                                                                val newZoom = exp(trackedLogZoom).coerceIn(minSafe, maxSafe)
                                                                currentZoomRatio = newZoom
                                                                currentCamera?.cameraControl?.setZoomRatio(newZoom)
                                                                cameraBackdropState.pushMotionDelta(stepDx * 0.9f)

                                                                val tickIdx = (log2(newZoom / minSafe) * ticksPerOctave).roundToInt()
                                                                if (tickIdx != lastTickIdx) {
                                                                    val crossedMajor = majorWheelMarks.any { (m, _) ->
                                                                        val mIdx = (log2(m / minSafe) * ticksPerOctave).roundToInt()
                                                                        (lastTickIdx < mIdx && tickIdx >= mIdx) || (lastTickIdx > mIdx && tickIdx <= mIdx)
                                                                    }
                                                                    if (crossedMajor) hapticClick() else hapticTick()
                                                                    lastTickIdx = tickIdx
                                                                }
                                                            }
                                                        }

                                                        holdJob.cancel()

                                                        if (!didDrag && !expandedByHold) {
                                                            if (!wasExpandedAtDown) {
                                                                if (lensPresets.isNotEmpty() && size.width > 0) {
                                                                    val idx = ((down.position.x / size.width.toFloat()) * lensPresets.size)
                                                                        .toInt()
                                                                        .coerceIn(0, lensPresets.lastIndex)
                                                                    onSelectLens(lensPresets[idx].first)
                                                                }
                                                            } else {
                                                                val offsetFromCenter = down.position.x - (size.width / 2f)
                                                                if (abs(offsetFromCenter) > with(density) { 10.dp.toPx() }) {
                                                                    val targetLog = (ln(currentZoomRatio.coerceIn(minSafe, maxSafe)) + (offsetFromCenter / pxPerOctave) * ln(2f))
                                                                        .coerceIn(logMin, logMax)
                                                                    val rawTarget = exp(targetLog).coerceIn(minSafe, maxSafe)
                                                                    val nearestMajor = majorWheelMarks.minByOrNull { abs(log2(rawTarget / it.first)) }
                                                                    val finalTarget = if (nearestMajor != null && abs(log2(rawTarget / nearestMajor.first)) < 0.18f) {
                                                                        nearestMajor.first
                                                                    } else {
                                                                        rawTarget
                                                                    }
                                                                    onSelectLens(finalTarget)
                                                                }
                                                            }
                                                        }
                                                    } finally {
                                                        holdJob.cancel()
                                                        isZoomWheelInteracting = false
                                                        zoomInteractionCounter++
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        LiquidGlassSurface(
                                            modifier = Modifier.fillMaxSize(),
                                            shape = RoundedCornerShape(percent = 50),
                                            cornerRadius = 28.dp,
                                            blurRadius = 6.5.dp,
                                            tintColor = cameraGlassTint,
                                            contentColor = monetAccentSoft,
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isZoomWheelExpanded) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .clip(RoundedCornerShape(percent = 50)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    val minSafe = minZoomRatio.coerceAtLeast(0.1f)
                                                    val maxSafe = maxZoomRatio.coerceAtLeast(minSafe + 0.01f)
                                                    val totalOctaves = log2(maxSafe / minSafe).coerceAtLeast(0.01f)
                                                    val currentOctave = log2(currentZoomRatio.coerceIn(minSafe, maxSafe) / minSafe)

                                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                                        val centerX = size.width / 2f
                                                        val halfW = (size.width / 2f).coerceAtLeast(1f)
                                                        val totalTicks = (totalOctaves * ticksPerOctave).roundToInt()
                                                        val tickBottomY = size.height - 9.dp.toPx()

                                                        for (i in 0..totalTicks) {
                                                            val tickOctave = i / ticksPerOctave.toFloat()
                                                            val x = centerX + (tickOctave - currentOctave) * pxPerOctave
                                                            if (x < -4f || x > size.width + 4f) continue

                                                            val isMajorSlot = majorWheelMarks.any { (m, _) ->
                                                                abs(log2(m / minSafe) - tickOctave) < 0.055f
                                                            }
                                                            if (isMajorSlot) continue

                                                            val normDist = (abs(x - centerX) / halfW).coerceIn(0f, 1f)
                                                            val edgeAlpha = (1f - normDist.pow(2.0f)).coerceIn(0f, 1f)
                                                            val isMidTick = i % 5 == 0
                                                            val tickH = if (isMidTick) 13.dp.toPx() else 8.5.dp.toPx()
                                                            val strokeW = if (isMidTick) 1.6.dp.toPx() else 1.2.dp.toPx()

                                                            drawLine(
                                                                color = monetAccentSoft.copy(alpha = (if (isMidTick) 0.56f else 0.34f) * edgeAlpha),
                                                                start = Offset(x, tickBottomY - tickH),
                                                                end = Offset(x, tickBottomY),
                                                                strokeWidth = strokeW,
                                                                cap = StrokeCap.Round
                                                            )
                                                        }

                                                        majorWheelMarks.forEach { (markZoom, _) ->
                                                            val markOctave = log2(markZoom / minSafe)
                                                            val x = centerX + (markOctave - currentOctave) * pxPerOctave
                                                            if (x < -8f || x > size.width + 8f) return@forEach

                                                            val normDist = (abs(x - centerX) / halfW).coerceIn(0f, 1f)
                                                            val edgeAlpha = (1f - normDist.pow(1.8f)).coerceIn(0f, 1f)
                                                            val isActiveMark = abs(markOctave - currentOctave) < 0.06f
                                                            val tickH = 16.5.dp.toPx()

                                                            drawLine(
                                                                color = (if (isActiveMark) monetAccent else Color.White).copy(alpha = 0.92f * edgeAlpha),
                                                                start = Offset(x, tickBottomY - tickH),
                                                                end = Offset(x, tickBottomY),
                                                                strokeWidth = 2.1.dp.toPx(),
                                                                cap = StrokeCap.Round
                                                            )
                                                        }

                                                        val needleH = 22.dp.toPx()
                                                        drawLine(
                                                            color = monetAccent,
                                                            start = Offset(centerX, tickBottomY - needleH - 2.dp.toPx()),
                                                            end = Offset(centerX, tickBottomY + 2.dp.toPx()),
                                                            strokeWidth = 3.dp.toPx(),
                                                            cap = StrokeCap.Round
                                                        )
                                                    }

                                                    val halfWheelPx = with(density) { (targetWheelWidth / 2f).toPx().coerceAtLeast(1f) }
                                                    majorWheelMarks.forEach { (markZoom, markLabel) ->
                                                        val markOctave = log2(markZoom / minSafe)
                                                        val dxPx = (markOctave - currentOctave) * pxPerOctave
                                                        if (abs(dxPx) <= halfWheelPx - 10f) {
                                                            val normDist = (abs(dxPx) / halfWheelPx).coerceIn(0f, 1f)
                                                            val labelAlpha = (1f - normDist.pow(1.9f)).coerceIn(0f, 1f)
                                                            val isNearCenter = abs(markOctave - currentOctave) < 0.08f
                                                            BasicText(
                                                                text = markLabel,
                                                                style = TextStyle(
                                                                    color = (if (isNearCenter) monetAccent else monetAccentSoft).copy(alpha = labelAlpha * 0.92f),
                                                                    fontSize = 10.sp,
                                                                    fontWeight = if (isNearCenter) FontWeight.Bold else FontWeight.Medium,
                                                                    textAlign = TextAlign.Center
                                                                ),
                                                                modifier = Modifier
                                                                    .align(Alignment.TopCenter)
                                                                    .padding(top = 6.dp)
                                                                    .graphicsLayer { translationX = dxPx }
                                                            )
                                                        }
                                                    }
                                                }
                                            } else {
                                                val activePresetIdx = remember(currentZoomRatio, lensPresets) {
                                                    var bestIdx = 0
                                                    for (i in lensPresets.indices) {
                                                        if (currentZoomRatio >= lensPresets[i].first - 0.08f) {
                                                            bestIdx = i
                                                        }
                                                    }
                                                    bestIdx
                                                }

                                                Row(
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 5.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    lensPresets.forEachIndexed { idx, (ratio, label) ->
                                                        val isSelected = idx == activePresetIdx
                                                        val displayLabel = if (isSelected && abs(currentZoomRatio - ratio) >= 0.12f) {
                                                            formatZoomLabel(currentZoomRatio, compactPreset = false)
                                                        } else {
                                                            label
                                                        }
                                                        val pillBg by animateColorAsState(
                                                            targetValue = if (isSelected) monetAccent.copy(alpha = 0.92f) else Color.Transparent,
                                                            animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
                                                            label = "LensBg"
                                                        )
                                                        val textColor by animateColorAsState(
                                                            targetValue = if (isSelected) monetOnAccent else monetAccentSoft,
                                                            animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
                                                            label = "LensText"
                                                        )
                                                        val pillScale by animateFloatAsState(
                                                            targetValue = if (isSelected) 1.04f else 0.96f,
                                                            animationSpec = spring(dampingRatio = 0.7f, stiffness = 420f),
                                                            label = "LensScale"
                                                        )

                                                        Box(
                                                            modifier = Modifier
                                                                .size(36.dp)
                                                                .graphicsLayer {
                                                                    scaleX = pillScale
                                                                    scaleY = pillScale
                                                                }
                                                                .clip(CircleShape)
                                                                .background(pillBg)
                                                                .then(
                                                                    if (isSelected) {
                                                                        Modifier.border(0.75.dp, Color.White.copy(alpha = 0.45f), CircleShape)
                                                                    } else {
                                                                        Modifier
                                                                    }
                                                                ),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            BasicText(
                                                                text = displayLabel,
                                                                style = TextStyle(
                                                                    color = textColor,
                                                                    fontSize = if (displayLabel.length >= 4) 10.5.sp else 12.sp,
                                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                                    textAlign = TextAlign.Center
                                                                )
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // СПРАВА: кнопка Google Camera2 Extensions (тап — меню режимов, долгое нажатие — быстрый тоггл)
                            androidx.compose.animation.AnimatedVisibility(
                                visible = !isZoomWheelExpanded && hasAnyCamera2Extensions,
                                enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.88f),
                                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.88f),
                                modifier = Modifier.align(Alignment.CenterEnd)
                            ) {
                                val extInteraction = remember { MutableInteractionSource() }
                                val isExtHighlighted = activeBoundExtension != Camera2ExtOption.NONE || isExtensionMenuOpen
                                val extTint by animateColorAsState(
                                    targetValue = if (isExtHighlighted) activeGlassTint else cameraGlassTint,
                                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                                    label = "ExtTint"
                                )
                                val extIconColor by animateColorAsState(
                                    targetValue = if (isExtHighlighted) monetOnAccent else monetAccentSoft,
                                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                                    label = "ExtIcon"
                                )

                                LiquidGlassSurface(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .expressivePress(extInteraction, targetScale = 0.90f)
                                        .combinedClickable(
                                            interactionSource = extInteraction,
                                            indication = LocalIndication.current,
                                            enabled = !isRecordingVideo && !isProcessingExtensionCapture,
                                            onClick = {
                                                hapticTick()
                                                if (availableExtensions.size == 2) {
                                                    val onlyExt = availableExtensions.last()
                                                    onSelectExtension(
                                                        if (activeBoundExtension == onlyExt) Camera2ExtOption.NONE else onlyExt
                                                    )
                                                } else {
                                                    isExtensionMenuOpen = !isExtensionMenuOpen
                                                }
                                            },
                                            onLongClick = {
                                                isExtensionMenuOpen = false
                                                val target = if (activeBoundExtension != Camera2ExtOption.NONE) {
                                                    Camera2ExtOption.NONE
                                                } else {
                                                    if (lastNonOffExtension in availableExtensions) lastNonOffExtension
                                                    else availableExtensions.lastOrNull() ?: Camera2ExtOption.NONE
                                                }
                                                onSelectExtension(target)
                                            }
                                        ),
                                    shape = CircleShape,
                                    cornerRadius = 22.dp,
                                    blurRadius = 6.dp,
                                    tintColor = extTint,
                                    contentColor = extIconColor,
                                    contentAlignment = Alignment.Center
                                ) {
                                    when (activeBoundExtension) {
                                        Camera2ExtOption.NIGHT -> {
                                            Canvas(modifier = Modifier.size(18.dp)) {
                                                val path = Path().apply {
                                                    moveTo(size.width * 0.75f, size.height * 0.15f)
                                                    cubicTo(size.width * 0.35f, size.height * 0.15f, size.width * 0.15f, size.height * 0.45f, size.width * 0.25f, size.height * 0.85f)
                                                    cubicTo(size.width * 0.55f, size.height * 1.05f, size.width * 0.95f, size.height * 0.85f, size.width * 0.95f, size.height * 0.65f)
                                                    cubicTo(size.width * 0.65f, size.height * 0.70f, size.width * 0.55f, size.height * 0.35f, size.width * 0.75f, size.height * 0.15f)
                                                    close()
                                                }
                                                drawPath(path = path, color = extIconColor)
                                            }
                                        }
                                        Camera2ExtOption.HDR -> {
                                            BasicText(
                                                text = "HDR",
                                                style = TextStyle(
                                                    color = extIconColor,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    textAlign = TextAlign.Center
                                                )
                                            )
                                        }
                                        Camera2ExtOption.AUTO -> {
                                            BasicText(
                                                text = "AUTO",
                                                style = TextStyle(
                                                    color = extIconColor,
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    textAlign = TextAlign.Center
                                                )
                                            )
                                        }
                                        Camera2ExtOption.BOKEH -> {
                                            Canvas(modifier = Modifier.size(18.dp)) {
                                                val stroke = 2.dp.toPx()
                                                drawCircle(
                                                    color = extIconColor,
                                                    radius = size.minDimension * 0.42f,
                                                    style = Stroke(width = stroke)
                                                )
                                                drawCircle(
                                                    color = extIconColor,
                                                    radius = size.minDimension * 0.18f
                                                )
                                            }
                                        }
                                        Camera2ExtOption.FACE_RETOUCH, Camera2ExtOption.NONE -> {
                                            // 4-point sparkle icon (Camera2 Extensions)
                                            Canvas(modifier = Modifier.size(19.dp)) {
                                                val cx = size.width / 2f
                                                val cy = size.height / 2f
                                                val r = size.minDimension * 0.48f
                                                val inner = r * 0.28f
                                                val star = Path().apply {
                                                    moveTo(cx, cy - r)
                                                    quadraticTo(cx + inner * 0.3f, cy - inner * 0.3f, cx + r, cy)
                                                    quadraticTo(cx + inner * 0.3f, cy + inner * 0.3f, cx, cy + r)
                                                    quadraticTo(cx - inner * 0.3f, cy + inner * 0.3f, cx - r, cy)
                                                    quadraticTo(cx - inner * 0.3f, cy - inner * 0.3f, cx, cy - r)
                                                    close()
                                                }
                                                drawPath(path = star, color = extIconColor)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Нижний ряд: [Отмена при блокировке] — [Жидкий затвор + замок сверху] — [Переворот камеры]
                        val lockThresholdPx = with(density) { 72.dp.toPx() }
                        val lockProgress = ((-lockDragOffsetY) / lockThresholdPx).coerceIn(0f, 1f)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 28.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Слева: кнопка отмены заблокированной записи
                            Box(
                                modifier = Modifier.size(52.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = isRecordingLocked,
                                    enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.8f),
                                    exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.8f)
                                ) {
                                    val cancelInteraction = remember { MutableInteractionSource() }
                                    LiquidGlassSurface(
                                        modifier = Modifier
                                            .size(52.dp)
                                            .expressivePress(cancelInteraction, targetScale = 0.88f)
                                            .clickable(
                                                interactionSource = cancelInteraction,
                                                indication = LocalIndication.current
                                            ) {
                                                hapticTick()
                                                cancelVideoRecording()
                                            },
                                        shape = CircleShape,
                                        cornerRadius = 26.dp,
                                        blurRadius = 6.5.dp,
                                        tintColor = dangerGlassTint,
                                        contentColor = Color(0xFFFF6B6B),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Canvas(modifier = Modifier.size(16.dp)) {
                                            val stroke = 2.5.dp.toPx()
                                            drawLine(Color(0xFFFF6B6B), Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
                                            drawLine(Color(0xFFFF6B6B), Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
                                        }
                                    }
                                }
                            }

                            // Центр: плавающий стеклянный замок при свайпе вверх + жидкий затвор
                            Box(contentAlignment = Alignment.Center) {
                                if (isRecordingVideo && !isRecordingLocked) {
                                    val badgeOffsetY = with(density) { (-94.dp.toPx() + lockProgress * 18.dp.toPx()).toDp() }
                                    val badgeTint = lerp(cameraGlassTint, activeGlassTint, lockProgress * 0.9f)
                                    val iconTint = if (lockProgress > 0.55f) monetOnAccent else monetAccentSoft

                                    LiquidGlassSurface(
                                        modifier = Modifier
                                            .offset(y = badgeOffsetY)
                                            .width(44.dp)
                                            .height(64.dp),
                                        shape = RoundedCornerShape(percent = 50),
                                        cornerRadius = 22.dp,
                                        blurRadius = 6.5.dp,
                                        tintColor = badgeTint,
                                        contentColor = iconTint,
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(vertical = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Canvas(modifier = Modifier.size(12.dp, 8.dp)) {
                                                val stroke = 2.dp.toPx()
                                                drawLine(iconTint, Offset(0f, size.height), Offset(size.width / 2f, 0f), stroke, StrokeCap.Round)
                                                drawLine(iconTint, Offset(size.width / 2f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
                                            }
                                            Canvas(modifier = Modifier.size(18.dp)) {
                                                val stroke = 2.dp.toPx()
                                                val shackleLift = (1f - lockProgress) * 3.dp.toPx()
                                                translate(top = -shackleLift) {
                                                    drawArc(
                                                        color = iconTint,
                                                        startAngle = 180f,
                                                        sweepAngle = 180f,
                                                        useCenter = false,
                                                        topLeft = Offset(size.width * 0.28f, size.height * 0.08f),
                                                        size = Size(size.width * 0.44f, size.height * 0.44f),
                                                        style = Stroke(width = stroke, cap = StrokeCap.Round)
                                                    )
                                                }
                                                drawRoundRect(
                                                    color = iconTint,
                                                    topLeft = Offset(size.width * 0.18f, size.height * 0.44f),
                                                    size = Size(size.width * 0.64f, size.height * 0.48f),
                                                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                                                )
                                            }
                                        }
                                    }
                                }

                                val shutterOffsetY = if (isRecordingVideo && !isRecordingLocked) {
                                    with(density) { (lockDragOffsetY * 0.35f).coerceIn(-26.dp.toPx(), 0f).toDp() }
                                } else {
                                    0.dp
                                }

                                val shutterScale by animateFloatAsState(
                                    targetValue = when {
                                        isShutterPressed && !isRecordingVideo -> 0.92f
                                        isRecordingVideo -> 1.05f
                                        else -> 1f
                                    },
                                    animationSpec = spring(dampingRatio = 0.65f, stiffness = 420f),
                                    label = "ShutterScale"
                                )
                                val shutterInnerPadding by animateDpAsState(
                                    targetValue = if (isRecordingVideo) 22.dp else 9.dp,
                                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
                                    label = "ShutterInnerPadding"
                                )
                                val shutterInnerCorner by animateDpAsState(
                                    targetValue = if (isRecordingVideo) 10.dp else 34.dp,
                                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
                                    label = "ShutterInnerCorner"
                                )
                                val shutterCoreColor by animateColorAsState(
                                    targetValue = if (isRecordingVideo) Color(0xFFFF3B30) else monetAccent,
                                    animationSpec = tween(180),
                                    label = "ShutterCoreColor"
                                )
                                val shutterRingBorderColor by animateColorAsState(
                                    targetValue = if (isRecordingVideo) Color(0xFFFF5A5F) else monetAccentSoft.copy(alpha = 0.85f),
                                    animationSpec = tween(180),
                                    label = "ShutterRingBorder"
                                )

                                LiquidGlassSurface(
                                    modifier = Modifier
                                        .offset(y = shutterOffsetY)
                                        .size(82.dp)
                                        .graphicsLayer {
                                            scaleX = shutterScale
                                            scaleY = shutterScale
                                        }
                                        .border(2.5.dp, shutterRingBorderColor, CircleShape)
                                        .pointerInput(currentImageCapture, currentVideoCapture, activeBoundExtension, activeExtensionLatencyMs, isRecordingLocked) {
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                down.consume()
                                                isShutterPressed = true

                                                try {
                                                    if (isRecordingLocked) {
                                                        var released = false
                                                        while (true) {
                                                            val event = awaitPointerEvent()
                                                            val change = event.changes.firstOrNull { it.id == down.id }
                                                            if (change == null || !change.pressed) {
                                                                released = true
                                                                break
                                                            }
                                                        }
                                                        if (released && (activeRecording != null || isRecordingVideo)) {
                                                            hapticClick()
                                                            stopVideoRecording()
                                                        }
                                                        return@awaitEachGesture
                                                    }

                                                    val startY = down.position.y
                                                    var prevY = startY
                                                    var latestDy = 0f
                                                    var lockedInThisGesture = false

                                                    val timerJob = coroutineScope.launch {
                                                        delay(350)
                                                        if (activeRecording == null) {
                                                            val vc = currentVideoCapture
                                                            if (vc != null) {
                                                                startVideoRecording(vc)
                                                                if (latestDy <= -lockThresholdPx) {
                                                                    lockedInThisGesture = true
                                                                    isRecordingLocked = true
                                                                    lockDragOffsetY = 0f
                                                                    hapticHeavy()
                                                                }
                                                            } else {
                                                                // Активно Camera2 Extension: перепривязываем в видео-режим и стартуем запись
                                                                pendingVideoFromExtension = true
                                                                isExtensionMenuOpen = false
                                                                cachedPreviewView?.let { pv ->
                                                                    bindCamera(pv, forceBypassExtension = true)
                                                                }
                                                            }
                                                        }
                                                    }

                                                    while (true) {
                                                        val event = awaitPointerEvent()
                                                        val change = event.changes.firstOrNull { it.id == down.id }
                                                        if (change == null || !change.pressed) {
                                                            break
                                                        }
                                                        change.consume()
                                                        val stepDy = change.position.y - prevY
                                                        prevY = change.position.y
                                                        latestDy = change.position.y - startY
                                                        if (isRecordingVideo && !lockedInThisGesture) {
                                                            lockDragOffsetY = latestDy.coerceAtMost(0f)
                                                            cameraBackdropState.pushMotionDelta(stepDy * 1.6f)
                                                            if (latestDy <= -lockThresholdPx) {
                                                                lockedInThisGesture = true
                                                                isRecordingLocked = true
                                                                lockDragOffsetY = 0f
                                                                hapticHeavy()
                                                            }
                                                        }
                                                    }

                                                    timerJob.cancel()
                                                    lockDragOffsetY = 0f

                                                    if (pendingVideoFromExtension && activeRecording == null && !isRecordingVideo) {
                                                        // Палец отпустили до завершения перепривязки видео — возвращаем расширение
                                                        pendingVideoFromExtension = false
                                                        cachedPreviewView?.let { pv ->
                                                            bindCamera(pv, forceBypassExtension = false)
                                                        }
                                                    } else if (lockedInThisGesture || isRecordingLocked) {
                                                        // Запись заблокирована — продолжаем снимать без удержания пальца
                                                    } else if (activeRecording != null || isRecordingVideo) {
                                                        hapticClick()
                                                        stopVideoRecording()
                                                    } else {
                                                        hapticClick()
                                                        isExtensionMenuOpen = false
                                                        cameraBackdropState.pushMotionDelta(-110f)
                                                        currentImageCapture?.let { capture ->
                                                            val showOverlay = activeBoundExtension == Camera2ExtOption.NIGHT ||
                                                                (activeBoundExtension != Camera2ExtOption.NONE && activeExtensionLatencyMs >= 450L)
                                                            if (showOverlay) {
                                                                isProcessingExtensionCapture = true
                                                            }
                                                            takePhoto(
                                                                imageCapture = capture,
                                                                onSuccess = {
                                                                    isProcessingExtensionCapture = false
                                                                    onImageCaptured()
                                                                },
                                                                onError = { exc ->
                                                                    isProcessingExtensionCapture = false
                                                                    onError(exc)
                                                                }
                                                            )
                                                        }
                                                    }
                                                } finally {
                                                    isShutterPressed = false
                                                }
                                            }
                                        },
                                    shape = CircleShape,
                                    cornerRadius = 41.dp,
                                    blurRadius = 6.dp,
                                    tintColor = if (isRecordingVideo) dangerGlassTint else cameraGlassTint,
                                    contentAlignment = Alignment.Center
                                ) {
                                    val coreShape = RoundedCornerShape(shutterInnerCorner)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(shutterInnerPadding)
                                            .clip(coreShape)
                                            .background(shutterCoreColor)
                                            .background(
                                                Brush.verticalGradient(
                                                    listOf(
                                                        Color.White.copy(alpha = 0.34f),
                                                        Color.Transparent,
                                                        Color.Black.copy(alpha = 0.12f)
                                                    )
                                                )
                                            )
                                            .border(0.75.dp, Color.White.copy(alpha = 0.50f), coreShape)
                                    )
                                }
                            }

                            // Справа: переворот камеры (доступен и во время записи видео)
                            Box(
                                modifier = Modifier.size(52.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val flipInteraction = remember { MutableInteractionSource() }
                                val flipRotation by animateFloatAsState(
                                    targetValue = flipSpinTarget,
                                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 320f),
                                    label = "FlipCameraSpin"
                                )

                                LiquidGlassSurface(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .expressivePress(flipInteraction, targetScale = 0.88f)
                                        .clickable(
                                            interactionSource = flipInteraction,
                                            indication = LocalIndication.current,
                                            enabled = !isSwitchingCamera && !isProcessingExtensionCapture
                                        ) {
                                            isSwitchingCamera = true
                                            hapticClick()
                                            flipSpinTarget += 180f
                                            isZoomWheelExpanded = false
                                            isExtensionMenuOpen = false
                                            cameraBackdropState.pushMotionDelta(120f)
                                            if (isTorchOn) {
                                                runCatching { currentCamera?.cameraControl?.enableTorch(false) }
                                                isTorchOn = false
                                            }
                                            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                                                CameraSelector.LENS_FACING_FRONT
                                            } else {
                                                CameraSelector.LENS_FACING_BACK
                                            }
                                        },
                                    shape = CircleShape,
                                    cornerRadius = 26.dp,
                                    blurRadius = 6.5.dp,
                                    tintColor = cameraGlassTint,
                                    contentColor = monetAccentSoft,
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .graphicsLayer { rotationZ = flipRotation }
                                    ) {
                                        val strokePx = 2.4.dp.toPx()
                                        drawArc(
                                            color = monetAccentSoft,
                                            startAngle = 25f,
                                            sweepAngle = 140f,
                                            useCenter = false,
                                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                                        )
                                        drawArc(
                                            color = monetAccentSoft,
                                            startAngle = 205f,
                                            sweepAngle = 140f,
                                            useCenter = false,
                                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 4. Стеклянный оверлей обработки мультикадровых Camera2 Extensions
                    AnimatedVisibility(
                        visible = isProcessingExtensionCapture,
                        enter = fadeIn(tween(180)),
                        exit = fadeOut(tween(180)),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val cardShape = RoundedCornerShape(28.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 36.dp)
                                    .shadow(elevation = 16.dp, shape = cardShape, clip = false)
                            ) {
                                LiquidGlassSurface(
                                    shape = cardShape,
                                    cornerRadius = 28.dp,
                                    blurRadius = 10.dp,
                                    tintColor = Color(0xFF0A141C).copy(alpha = 0.62f),
                                    contentColor = Color.White
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .widthIn(min = 230.dp)
                                            .padding(horizontal = 24.dp, vertical = 22.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        BasicText(
                                            text = activeBoundExtension.processingTitle,
                                            style = TextStyle(
                                                color = Color.White,
                                                fontSize = 18.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        )
                                        ExpressiveWavyRecordingBar(
                                            modifier = Modifier.width(170.dp),
                                            isActive = true,
                                            color = monetAccent,
                                            trackColor = Color.White.copy(alpha = 0.2f),
                                            wavelength = 20.dp,
                                            amplitude = 3.2.dp,
                                            strokeWidth = 3.dp
                                        )
                                        BasicText(
                                            text = if (activeBoundExtension == Camera2ExtOption.NIGHT) {
                                                "Держите камеру неподвижно"
                                            } else {
                                                "Camera2 Extension • обработка кадра"
                                            },
                                            style = TextStyle(
                                                color = monetAccentSoft,
                                                fontSize = 13.5.sp,
                                                textAlign = TextAlign.Center,
                                                lineHeight = 19.sp
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun takePhoto(
        imageCapture: ImageCapture,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        val photoFile = File(cacheDir, "IMG_${System.currentTimeMillis()}.jpg")

        fun deliverSuccess() {
            outputUri?.let { destUri ->
                try {
                    contentResolver.openOutputStream(destUri)?.use { out ->
                        FileInputStream(photoFile).use { input -> input.copyTo(out) }
                    }
                } catch (e: Exception) {
                    Log.e("CameraActivity", "Failed to write to outputUri", e)
                }
            }

            val authority = "${packageName}.provider"
            val fileUri = FileProvider.getUriForFile(this@CameraActivity, authority, photoFile)
            val finalUri = outputUri ?: fileUri

            val resultIntent = Intent().apply {
                data = finalUri
                putExtra(MediaStore.EXTRA_OUTPUT, finalUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            setResult(Activity.RESULT_OK, resultIntent)
            runOnUiThread {
                onSuccess()
            }
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()
        imageCapture.takePicture(
            outputOptions,
            cameraExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    deliverSuccess()
                }

                override fun onError(exc: ImageCaptureException) {
                    runOnUiThread { onError(exc) }
                }
            }
        )
    }
}
