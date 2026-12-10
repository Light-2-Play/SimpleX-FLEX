package chat.simplex.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.darkColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import chat.simplex.common.platform.LiquidGlassSurface
import chat.simplex.common.views.helpers.expressivePress
import chat.simplex.common.views.newchat.BoofQrFrameDecoder
import chat.simplex.common.views.newchat.QR_SCANNER_RESULT_KEY
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class QRCodeScannerActivity : ComponentActivity() {

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val resultDelivered = AtomicBoolean(false)

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startScannerUI()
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

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startScannerUI()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

   override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
    }

    private fun deliverResult(code: String) {
        if (!resultDelivered.compareAndSet(false, true)) return
        runOnUiThread {
            val resultIntent = Intent().apply {
                putExtra(QR_SCANNER_RESULT_KEY, code)
            }
            setResult(Activity.RESULT_OK, resultIntent)
            finish()
        }
    }

    private fun startScannerUI() {
        setContent {
            QrScannerScreen(
                onCodeScanned = { code -> deliverResult(code) },
                onClose = {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            )
        }
    }

    @Composable
    private fun QrScannerScreen(
        onCodeScanned: (String) -> Unit,
        onClose: () -> Unit
    ) {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val hostView = LocalView.current

        var cachedPreviewView by remember { mutableStateOf<PreviewView?>(null) }
        var currentCamera by remember { mutableStateOf<Camera?>(null) }
        var isCameraBound by remember { mutableStateOf(false) }
        var streamState by remember { mutableStateOf(PreviewView.StreamState.IDLE) }
        var hasAnalysisFrames by remember { mutableStateOf(false) }
        var forceHideSpinner by remember { mutableStateOf(false) }
        var bindError by remember { mutableStateOf<String?>(null) }
        var isTorchOn by remember { mutableStateOf(false) }

        LaunchedEffect(isCameraBound) {
            if (isCameraBound) {
                delay(1200L)
                forceHideSpinner = true
            }
        }

        val isCameraLive = streamState == PreviewView.StreamState.STREAMING || hasAnalysisFrames || forceHideSpinner
        val hasFlashUnit = remember(currentCamera) {
            currentCamera?.cameraInfo?.hasFlashUnit() == true
        }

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

        val glassTint = remember(monetAccent) {
            lerp(Color(0xFF0A1219), monetAccent, 0.14f).copy(alpha = 0.68f)
        }
        val activeGlassTint = remember(monetAccent) {
            monetAccent.copy(alpha = 0.90f)
        }

        DisposableEffect(cachedPreviewView, lifecycleOwner) {
            val previewView = cachedPreviewView ?: return@DisposableEffect onDispose {}
            val mainExecutor = ContextCompat.getMainExecutor(context)
            val decoder = BoofQrFrameDecoder()
            val firstFrameSeen = AtomicBoolean(false)
            val disposed = AtomicBoolean(false)
            var boundProvider: ProcessCameraProvider? = null
            var analysisUseCase: ImageAnalysis? = null

            val streamObserver = Observer<PreviewView.StreamState> { state ->
                if (!disposed.get()) {
                    streamState = state
                }
            }
            previewView.previewStreamState.observe(lifecycleOwner, streamObserver)

            previewView.post {
                if (disposed.get()) return@post
                val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                cameraProviderFuture.addListener({
                    if (disposed.get()) return@addListener
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        if (disposed.get()) return@addListener
                        boundProvider = cameraProvider

                        val cameraSelector = when {
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                            else -> {
                                bindError = "No camera available"
                                return@addListener
                            }
                        }

                        val rotation = previewView.display?.rotation
                            ?: (context as? Activity)?.windowManager?.defaultDisplay?.rotation
                            ?: Surface.ROTATION_0

                        val previewSelector = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .build()

                        val analysisSelector = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()

                        val preview = Preview.Builder()
                            .setResolutionSelector(previewSelector)
                            .setTargetRotation(rotation)
                            .build()
                            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                        val imageAnalysis = ImageAnalysis.Builder()
                            .setResolutionSelector(analysisSelector)
                            .setTargetRotation(rotation)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()

                       imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            if (firstFrameSeen.compareAndSet(false, true)) {
                                hostView.post {
                                    if (!disposed.get()) hasAnalysisFrames = true
                                }
                            }
                            val code = try {
                                if (disposed.get() || resultDelivered.get()) null else decoder.decode(imageProxy)
                            } finally {
                                imageProxy.close()
                            }
                            if (!code.isNullOrEmpty() && !disposed.get() && resultDelivered.compareAndSet(false, true)) {
                                hostView.post {
                                    hostView.performHapticFeedback(
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                            HapticFeedbackConstants.CONFIRM
                                        } else {
                                            HapticFeedbackConstants.LONG_PRESS
                                        }
                                    )
                                }
                                runOnUiThread {
                                    val resultIntent = Intent().apply {
                                        putExtra(QR_SCANNER_RESULT_KEY, code)
                                    }
                                    setResult(Activity.RESULT_OK, resultIntent)
                                    finish()
                                }
                            }
                        }
                                onCodeScanned(code)
                            }
                        }
                        analysisUseCase = imageAnalysis

                        cameraProvider.unbindAll()
                        val camera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            cameraSelector,
                            preview,
                            imageAnalysis
                        )
                        currentCamera = camera
                        isCameraBound = true
                        bindError = null

                        // Начальный автофокус по центру рамки
                        previewView.post {
                            if (!disposed.get() && previewView.width > 0 && previewView.height > 0) {
                                runCatching {
                                    val center = previewView.meteringPointFactory.createPoint(
                                        previewView.width * 0.5f,
                                        previewView.height * 0.46f
                                    )
                                    camera.cameraControl.startFocusAndMetering(
                                        FocusMeteringAction.Builder(center)
                                            .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                            .build()
                                    )
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        Log.e("QRCodeScannerActivity", "Failed to bind scanner camera", e)
                        bindError = e.localizedMessage ?: "Camera error"
                    }
                }, mainExecutor)
            }

           onDispose {
                disposed.set(true)
                previewView.previewStreamState.removeObserver(streamObserver)
                if (!isFinishing && !isDestroyed) {
                    runCatching { analysisUseCase?.clearAnalyzer() }
                    runCatching { boundProvider?.unbindAll() }
                }
            }

        val scannerColors = remember(monetAccent, monetOnAccent) {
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

        MaterialTheme(colors = scannerColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                // 1. PreviewView в проверенном режиме COMPATIBLE (как в CameraActivity) и без рекомпозиций от анимаций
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

                // 2. Изолированный слой рамки, луча и тап-фокуса (перерисовывается сам, не трогая AndroidView)
                ScannerOverlay(
                    monetAccent = monetAccent,
                    isCameraLive = isCameraLive,
                    onTapFocus = { tapOffset ->
                        val pv = cachedPreviewView ?: return@ScannerOverlay
                        val cam = currentCamera ?: return@ScannerOverlay
                        runCatching {
                            val point = pv.meteringPointFactory.createPoint(tapOffset.x, tapOffset.y)
                            cam.cameraControl.startFocusAndMetering(
                                FocusMeteringAction.Builder(point)
                                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                    .build()
                            )
                            hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                )

                // 3. Индикатор загрузки или ошибка камеры
                val err = bindError
                if (err != null) {
                    LiquidGlassSurface(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 32.dp),
                        shape = RoundedCornerShape(22.dp),
                        cornerRadius = 22.dp,
                        tintColor = glassTint,
                        useBackdrop = false
                    ) {
                        BasicText(
                            text = err,
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 13.5.sp,
                                textAlign = TextAlign.Center
                            ),
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)
                        )
                    }
                } else if (!isCameraLive) {
                    CircularProgressIndicator(
                        color = monetAccent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(32.dp)
                    )
                }

                // 4. Верхняя панель: [Закрыть] — [Scan QR Code] — [Фонарик]
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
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
                                hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onClose()
                            },
                        shape = CircleShape,
                        cornerRadius = 23.dp,
                        tintColor = glassTint,
                        contentColor = monetAccentSoft,
                        contentAlignment = Alignment.Center,
                        useBackdrop = false
                    ) {
                        Canvas(modifier = Modifier.size(15.dp)) {
                            val stroke = 2.4.dp.toPx()
                            drawLine(monetAccentSoft, Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
                            drawLine(monetAccentSoft, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
                        }
                    }

                    LiquidGlassSurface(
                        modifier = Modifier.align(Alignment.Center),
                        shape = RoundedCornerShape(percent = 50),
                        cornerRadius = 20.dp,
                        tintColor = glassTint,
                        contentColor = Color.White,
                        useBackdrop = false
                    ) {
                        BasicText(
                            text = "Scan QR Code",
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                        )
                    }

                    if (hasFlashUnit) {
                        val torchInteraction = remember { MutableInteractionSource() }
                        val torchTint by animateColorAsState(
                            targetValue = if (isTorchOn) activeGlassTint else glassTint,
                            animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                            label = "QrTorchTint"
                        )
                        val torchIconColor by animateColorAsState(
                            targetValue = if (isTorchOn) monetOnAccent else monetAccentSoft,
                            animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                            label = "QrTorchIcon"
                        )

                        LiquidGlassSurface(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .size(46.dp)
                                .expressivePress(torchInteraction, targetScale = 0.90f)
                                .clickable(
                                    interactionSource = torchInteraction,
                                    indication = LocalIndication.current
                                ) {
                                    val next = !isTorchOn
                                    currentCamera?.cameraControl?.enableTorch(next)
                                    isTorchOn = next
                                    hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                },
                            shape = CircleShape,
                            cornerRadius = 23.dp,
                            tintColor = torchTint,
                            contentColor = torchIconColor,
                            contentAlignment = Alignment.Center,
                            useBackdrop = false
                        ) {
                            Canvas(modifier = Modifier.size(18.dp)) {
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

                // 5. Нижняя подсказка
                LiquidGlassSurface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 28.dp, start = 24.dp, end = 24.dp),
                    shape = RoundedCornerShape(percent = 50),
                    cornerRadius = 22.dp,
                    tintColor = glassTint,
                    contentColor = monetAccentSoft,
                    useBackdrop = false
                ) {
                    BasicText(
                        text = "Point camera at QR code • Tap to focus",
                        style = TextStyle(
                            color = monetAccentSoft,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        ),
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }

    @Composable
    private fun ScannerOverlay(
        monetAccent: Color,
        isCameraLive: Boolean,
        onTapFocus: (Offset) -> Unit
    ) {
        val beamProgress = if (isCameraLive) {
            val beamTransition = rememberInfiniteTransition(label = "QrScanBeam")
            beamTransition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 2100, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "QrScanBeamY"
            ).value
        } else {
            0.5f
        }
        val maskPath = remember { Path().apply { fillType = PathFillType.EvenOdd } }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { tapOffset -> onTapFocus(tapOffset) }
                }
        ) {
            val boxSize = (minOf(size.width, size.height) * 0.68f).coerceAtMost(310.dp.toPx())
            val left = (size.width - boxSize) * 0.5f
            val top = (size.height - boxSize) * 0.46f
            val corner = 28.dp.toPx()

            maskPath.reset()
            maskPath.addRect(Rect(0f, 0f, size.width, size.height))
            maskPath.addRoundRect(
                RoundRect(
                    left = left,
                    top = top,
                    right = left + boxSize,
                    bottom = top + boxSize,
                    cornerRadius = CornerRadius(corner, corner)
                )
            )
            drawPath(path = maskPath, color = Color.Black.copy(alpha = 0.50f))

            drawRoundRect(
                color = Color.White.copy(alpha = 0.28f),
                topLeft = Offset(left, top),
                size = ComposeSize(boxSize, boxSize),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = 1.25.dp.toPx())
            )

            val strokePx = 4.dp.toPx()
            val arm = 26.dp.toPx()
            val arcDia = corner * 2f

            fun drawCornerBracket(arcLeft: Float, arcTop: Float, startAngle: Float) {
                drawArc(
                    color = monetAccent,
                    startAngle = startAngle,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(arcLeft, arcTop),
                    size = ComposeSize(arcDia, arcDia),
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }

            drawCornerBracket(left, top, 180f)
            drawCornerBracket(left + boxSize - arcDia, top, 270f)
            drawCornerBracket(left + boxSize - arcDia, top + boxSize - arcDia, 0f)
            drawCornerBracket(left, top + boxSize - arcDia, 90f)

            if (isCameraLive) {
                val pad = 20.dp.toPx()
                val lineY = top + pad + (boxSize - pad * 2f) * beamProgress
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            monetAccent.copy(alpha = 0.85f),
                            Color.Transparent
                        ),
                        startX = left + arm,
                        endX = left + boxSize - arm
                    ),
                    start = Offset(left + arm, lineY),
                    end = Offset(left + boxSize - arm, lineY),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}
