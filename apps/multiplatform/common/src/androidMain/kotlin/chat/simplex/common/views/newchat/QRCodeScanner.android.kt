package chat.simplex.common.views.newchat

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import boofcv.abst.fiducial.QrCodeDetector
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
    val scannerShape = RoundedCornerShape(24.dp)
    val modifier = Modifier
      .padding(padding)
      .clip(scannerShape)
      .sizeIn(maxWidth = 400.dp, maxHeight = 400.dp)
      .aspectRatio(1f)

    if (showQRCodeScanner.value && cameraPermissionState.status == PermissionStatus.Granted) {
      var streamState by remember { mutableStateOf(PreviewView.StreamState.IDLE) }
      var bindError by remember { mutableStateOf<String?>(null) }

      // Полностью приостанавливаем GraphicsLayer и AGSL-шейдеры Liquid Glass на время работы камеры
      DisposableEffect(Unit) {
        BackdropCaptureLock.acquire()
        onDispose { BackdropCaptureLock.release() }
      }

      Box(
        modifier = modifier.background(Color.Black),
        contentAlignment = Alignment.Center
      ) {
        QRCodeCameraPreview(
          lifecycleOwner = lifecycleOwner,
          onBarcode = { code -> currentOnBarcode(code) },
          onStreamStateChanged = { streamState = it },
          onBindError = { bindError = it },
          coroutineScope = coroutineScope
        )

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

private fun copyYPlaneToGrayU8(imageProxy: ImageProxy, out: GrayU8): Boolean {
  val plane = imageProxy.planes.firstOrNull() ?: return false
  val width = imageProxy.width
  val height = imageProxy.height
  if (width <= 0 || height <= 0) return false

  val buffer = plane.buffer.duplicate()
  val limit = buffer.limit()
  val rowStride = plane.rowStride
  val pixelStride = plane.pixelStride

  out.reshape(width, height)
  val dst = out.data

  if (pixelStride == 1 && rowStride == width && limit >= width * height) {
    buffer.position(0)
    buffer.get(dst, 0, width * height)
    return true
  }

  var dstOffset = 0
  for (row in 0 until height) {
    val rowStart = row * rowStride
    if (rowStart >= limit) break
    if (pixelStride == 1) {
      val count = minOf(width, limit - rowStart)
      buffer.position(rowStart)
      buffer.get(dst, dstOffset, count)
      dstOffset += width
    } else {
      for (col in 0 until width) {
        val idx = rowStart + col * pixelStride
        if (idx >= limit) break
        dst[dstOffset + col] = buffer.get(idx)
      }
      dstOffset += width
    }
  }
  return true
}

@SuppressLint("UnsafeOptInUsageError")
@Composable
private fun QRCodeCameraPreview(
  lifecycleOwner: LifecycleOwner,
  onBarcode: suspend (String) -> Boolean,
  onStreamStateChanged: (PreviewView.StreamState) -> Unit,
  onBindError: (String?) -> Unit,
  coroutineScope: CoroutineScope
) {
  val context = LocalContext.current
  val currentOnBarcode by rememberUpdatedState(onBarcode)
  val currentOnStreamState by rememberUpdatedState(onStreamStateChanged)
  val currentOnBindError by rememberUpdatedState(onBindError)

  val previewView = remember(context) {
    PreviewView(context).apply {
      scaleType = PreviewView.ScaleType.FILL_CENTER
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    }
  }

  DisposableEffect(previewView, lifecycleOwner) {
    val mainExecutor = ContextCompat.getMainExecutor(context)
    val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    val checkingLink = AtomicBoolean(false)
    val lastHandledCode = AtomicReference("")
    val disposed = AtomicBoolean(false)

    var boundProvider: ProcessCameraProvider? = null
    var previewUseCase: Preview? = null
    var analysisUseCase: ImageAnalysis? = null

    val streamObserver = Observer<PreviewView.StreamState> { state ->
      if (!disposed.get()) {
        currentOnStreamState(state)
      }
    }
    previewView.previewStreamState.observe(lifecycleOwner, streamObserver)

    // Стартуем CameraX после завершения 250ms анимации открытия ModalView
    val bindJob = coroutineScope.launch {
      delay(280L)
      if (disposed.get()) return@launch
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
          previewUseCase = preview

          @Suppress("DEPRECATION")
          val imageAnalysis = ImageAnalysis.Builder()
            .setTargetRotation(rotation)
            .setTargetResolution(Size(960, 720))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

          var detector: QrCodeDetector<GrayU8>? = null
          val grayBuffer = GrayU8()

          imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
            val detectedCode: String? = try {
              if (disposed.get() || checkingLink.get()) {
                null
              } else {
                val qrDetector = detector ?: FactoryFiducial.qrcode(null, GrayU8::class.java).also {
                  detector = it
                }
                if (copyYPlaneToGrayU8(imageProxy, grayBuffer)) {
                  qrDetector.process(grayBuffer)
                  qrDetector.detections.firstOrNull()?.message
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
          preview.setSurfaceProvider(previewView.surfaceProvider)
          cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, imageAnalysis)
        } catch (e: Throwable) {
          Log.e(TAG, "QRCodeScanner bind failed: ${e.message}", e)
          currentOnBindError("Camera error: ${e.localizedMessage ?: e::class.simpleName}")
        }
      }, mainExecutor)
    }

    onDispose {
      disposed.set(true)
      bindJob.cancel()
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
      cameraExecutor.shutdownNow()
    }
  }

  AndroidView(
    factory = { previewView },
    modifier = Modifier.fillMaxSize()
  )
}
