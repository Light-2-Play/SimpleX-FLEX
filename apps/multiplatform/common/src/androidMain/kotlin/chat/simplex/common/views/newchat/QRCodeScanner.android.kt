package chat.simplex.common.views.newchat

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.util.Log
import android.util.Rational
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import boofcv.abst.fiducial.QrCodeDetector
import boofcv.alg.color.ColorFormat
import boofcv.android.ConvertCameraImage
import boofcv.factory.fiducial.FactoryFiducial
import boofcv.struct.image.GrayU8
import chat.simplex.common.platform.BackdropCaptureLock
import chat.simplex.common.platform.TAG
import chat.simplex.common.ui.theme.DEFAULT_PADDING_HALF
import chat.simplex.common.views.helpers.*
import chat.simplex.res.*
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Composable
actual fun QRCodeScanner(
  showQRCodeScanner: MutableState<Boolean>,
  padding: PaddingValues,
  onBarcode: suspend (String) -> Boolean
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val coroutineScope = rememberCoroutineScope()
  val currentOnBarcode by rememberUpdatedState(onBarcode)

  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    val cameraPermissionState = rememberPermissionState(permission = Manifest.permission.CAMERA)
    val modifier = Modifier
      .padding(padding)
      .clipToBounds()
      .sizeIn(maxWidth = 400.dp, maxHeight = 400.dp)
      .aspectRatio(1f)

    if (showQRCodeScanner.value && cameraPermissionState.status == PermissionStatus.Granted) {
      var usePerformanceFallback by remember { mutableStateOf(false) }
      var streamState by remember { mutableStateOf(PreviewView.StreamState.IDLE) }
      var bindError by remember { mutableStateOf<String?>(null) }

      // Приостанавливаем GraphicsLayer-захват Liquid Glass на время показа камеры
      DisposableEffect(Unit) {
        BackdropCaptureLock.acquire()
        onDispose { BackdropCaptureLock.release() }
      }

      // Если TextureView (COMPATIBLE) не начал стримить за 2.2 сек — переключаемся на SurfaceView (PERFORMANCE)
      LaunchedEffect(usePerformanceFallback, streamState, bindError) {
        if (!usePerformanceFallback && streamState != PreviewView.StreamState.STREAMING && bindError == null) {
          delay(2200L)
          if (streamState != PreviewView.StreamState.STREAMING && bindError == null) {
            Log.w(TAG, "QRCodeScanner: COMPATIBLE stream stayed IDLE, switching to PERFORMANCE mode")
            usePerformanceFallback = true
          }
        }
      }

      Box(
        modifier = modifier.background(Color.Black),
        contentAlignment = Alignment.Center
      ) {
        key(usePerformanceFallback) {
          QRCodeCameraPreview(
            lifecycleOwner = lifecycleOwner,
            implementationMode = if (usePerformanceFallback) {
              PreviewView.ImplementationMode.PERFORMANCE
            } else {
              PreviewView.ImplementationMode.COMPATIBLE
            },
            onBarcode = { code -> currentOnBarcode(code) },
            onStreamStateChanged = { streamState = it },
            onBindError = { bindError = it },
            coroutineScope = coroutineScope
          )
        }

        val err = bindError
        if (err != null) {
          Text(
            text = err,
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(16.dp)
          )
        } else if (streamState != PreviewView.StreamState.STREAMING) {
          CircularProgressIndicator(
            color = Color.White.copy(alpha = 0.7f),
            strokeWidth = 2.dp,
            modifier = Modifier.size(28.dp)
          )
        }
      }
    } else {
      val buttonColors = ButtonDefaults.buttonColors(
        backgroundColor = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.9f),
        contentColor = MaterialTheme.colors.primary,
        disabledBackgroundColor = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.9f),
        disabledContentColor = MaterialTheme.colors.primary,
      )
      var permissionRequested by rememberSaveable { mutableStateOf(false) }
      when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> {
          Button({}, enabled = false, modifier = modifier, colors = buttonColors) {
            Text(stringResource(MR.strings.camera_not_available))
          }
        }
        cameraPermissionState.status is PermissionStatus.Denied && !permissionRequested && showQRCodeScanner.value -> {
          LaunchedEffect(Unit) {
            permissionRequested = true
            cameraPermissionState.launchPermissionRequest()
          }
        }
        cameraPermissionState.status is PermissionStatus.Denied -> {
          Button({ cameraPermissionState.launchPermissionRequest() }, modifier = modifier, colors = buttonColors) {
            Icon(painterResource(MR.images.ic_camera_enhance), null)
            Spacer(Modifier.width(DEFAULT_PADDING_HALF))
            Text(stringResource(MR.strings.enable_camera_access))
          }
        }
        cameraPermissionState.status == PermissionStatus.Granted -> {
          Button({ showQRCodeScanner.value = true }, modifier = modifier, colors = buttonColors) {
            Icon(painterResource(MR.images.ic_qr_code), null)
            Spacer(Modifier.width(DEFAULT_PADDING_HALF))
            Text(stringResource(MR.strings.tap_to_scan))
          }
        }
      }
    }
  }
}

@SuppressLint("UnsafeOptInUsageError")
@Composable
private fun QRCodeCameraPreview(
  lifecycleOwner: androidx.lifecycle.LifecycleOwner,
  implementationMode: PreviewView.ImplementationMode,
  onBarcode: suspend (String) -> Boolean,
  onStreamStateChanged: (PreviewView.StreamState) -> Unit,
  onBindError: (String?) -> Unit,
  coroutineScope: kotlinx.coroutines.CoroutineScope
) {
  val context = LocalContext.current
  val currentOnBarcode by rememberUpdatedState(onBarcode)
  val currentOnStreamState by rememberUpdatedState(onStreamStateChanged)
  val currentOnBindError by rememberUpdatedState(onBindError)
  var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

  DisposableEffect(previewViewRef, lifecycleOwner, implementationMode) {
    val previewView = previewViewRef ?: return@DisposableEffect onDispose {}

    val mainExecutor = ContextCompat.getMainExecutor(context)
    val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    val checkingLink = AtomicBoolean(false)
    val lastHandledCode = AtomicReference("")
    val disposed = AtomicBoolean(false)
    val started = AtomicBoolean(false)

    var boundProvider: ProcessCameraProvider? = null
    var previewUseCase: Preview? = null
    var analysisUseCase: ImageAnalysis? = null

    val streamObserver = Observer<PreviewView.StreamState> { state ->
      if (!disposed.get()) {
        currentOnStreamState(state)
      }
    }
    previewView.previewStreamState.observe(lifecycleOwner, streamObserver)

    fun startCamera() {
      if (disposed.get() || !started.compareAndSet(false, true)) return
      currentOnBindError(null)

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
              currentOnBindError("No camera available")
              return@addListener
            }
          }

          val rotation = previewView.display?.rotation ?: Surface.ROTATION_0

          val preview = Preview.Builder()
            .setTargetRotation(rotation)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
          previewUseCase = preview

          val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(null, GrayU8::class.java)
          val grayBuffer = GrayU8()

          val imageAnalysis = ImageAnalysis.Builder()
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

          imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
            val detectedCode: String? = try {
              if (disposed.get() || checkingLink.get()) {
                null
              } else {
                val mediaImage = imageProxy.image
                if (mediaImage != null) {
                  ConvertCameraImage.imageToBoof(mediaImage, ColorFormat.GRAY, grayBuffer, null)
                  detector.process(grayBuffer)
                  detector.detections.firstOrNull()?.message
                } else {
                  null
                }
              }
            } catch (e: Throwable) {
              Log.e(TAG, "QRCodeScanner analyze error: ${e.message}")
              null
            } finally {
              imageProxy.close()
            }

            if (
              !disposed.get() &&
              !detectedCode.isNullOrEmpty() &&
              detectedCode != lastHandledCode.get() &&
              checkingLink.compareAndSet(false, true)
            ) {
              coroutineScope.launch {
                try {
                  if (currentOnBarcode(detectedCode)) {
                    lastHandledCode.set(detectedCode)
                  }
                  delay(1000L)
                } catch (e: Throwable) {
                  Log.e(TAG, "QRCodeScanner onBarcode error: ${e.message}")
                } finally {
                  checkingLink.set(false)
                }
              }
            }
          }
          analysisUseCase = imageAnalysis

          cameraProvider.unbindAll()
          try {
            val viewPort = ViewPort.Builder(Rational(1, 1), rotation)
              .setScaleType(ViewPort.FILL_CENTER)
              .build()
            val group = UseCaseGroup.Builder()
              .setViewPort(viewPort)
              .addUseCase(preview)
              .addUseCase(imageAnalysis)
              .build()
            cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, group)
          } catch (_: IllegalArgumentException) {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, imageAnalysis)
          }
        } catch (e: Throwable) {
          Log.e(TAG, "QRCodeScanner bind failed: ${e.message}", e)
          currentOnBindError("Camera error: ${e.localizedMessage ?: e::class.simpleName}")
        }
      }, mainExecutor)
    }

    val attachListener = object : View.OnAttachStateChangeListener {
      override fun onViewAttachedToWindow(v: View) {
        v.post { startCamera() }
      }

      override fun onViewDetachedFromWindow(v: View) {}
    }

    if (previewView.isAttachedToWindow) {
      previewView.post { startCamera() }
    } else {
      previewView.addOnAttachStateChangeListener(attachListener)
    }

    onDispose {
      disposed.set(true)
      previewView.removeOnAttachStateChangeListener(attachListener)
      previewView.previewStreamState.removeObserver(streamObserver)
      currentOnStreamState(PreviewView.StreamState.IDLE)
      try {
        analysisUseCase?.clearAnalyzer()
        val provider = boundProvider
        val p = previewUseCase
        val a = analysisUseCase
        if (provider != null) {
          if (p != null && a != null) {
            provider.unbind(p, a)
          } else {
            provider.unbindAll()
          }
        }
      } catch (e: Throwable) {
        Log.e(TAG, "QRCodeScanner unbind error: ${e.message}")
      }
      cameraExecutor.shutdown()
    }
  }

  AndroidView(
    factory = { ctx ->
      PreviewView(ctx).apply {
        scaleType = PreviewView.ScaleType.FILL_CENTER
        this.implementationMode = implementationMode
        layoutParams = ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT
        )
        previewViewRef = this
      }
    },
    modifier = Modifier.fillMaxSize()
  )
}
