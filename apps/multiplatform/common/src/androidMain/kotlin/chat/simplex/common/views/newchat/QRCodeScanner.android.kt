package chat.simplex.common.views.newchat

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.util.Log
import android.view.ViewGroup
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import boofcv.abst.fiducial.QrCodeDetector
import boofcv.alg.color.ColorFormat
import boofcv.android.ConvertCameraImage
import boofcv.factory.fiducial.FactoryFiducial
import boofcv.struct.image.GrayU8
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
      QRCodeCameraPreview(
        lifecycleOwner = lifecycleOwner,
        modifier = modifier,
        onBarcode = { code -> currentOnBarcode(code) },
        coroutineScope = coroutineScope
      )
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
  modifier: Modifier,
  onBarcode: suspend (String) -> Boolean,
  coroutineScope: kotlinx.coroutines.CoroutineScope
) {
  val context = LocalContext.current
  val currentOnBarcode by rememberUpdatedState(onBarcode)
  var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

 DisposableEffect(previewViewRef, lifecycleOwner) {
    val previewView = previewViewRef ?: return@DisposableEffect onDispose {}

    val appContext = context.applicationContext
    val mainExecutor = ContextCompat.getMainExecutor(appContext)
    val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    val checkingLink = AtomicBoolean(false)
    val lastHandledCode = AtomicReference("")
    val disposed = AtomicBoolean(false)

    var boundProvider: ProcessCameraProvider? = null
    var previewUseCase: Preview? = null
    var analysisUseCase: ImageAnalysis? = null

    val cameraProviderFuture = ProcessCameraProvider.getInstance(appContext)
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
            Log.e(TAG, "QRCodeScanner: no camera available")
            return@addListener
          }
        }

        val preview = Preview.Builder().build().also {
          it.setSurfaceProvider(previewView.surfaceProvider)
        }
        previewUseCase = preview

        val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(null, GrayU8::class.java)
        val grayBuffer = GrayU8()

        val imageAnalysis = ImageAnalysis.Builder()
          .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
          .setImageQueueDepth(1)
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
        cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, imageAnalysis)
      } catch (e: Throwable) {
        Log.e(TAG, "QRCodeScanner bind failed: ${e.message}", e)
      }
    }, mainExecutor)

    onDispose {
      disposed.set(true)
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
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        layoutParams = ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT
        )
        previewViewRef = this
      }
    },
    modifier = modifier
  )
}
