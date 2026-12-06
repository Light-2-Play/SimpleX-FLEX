package chat.simplex.common.platform

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream

private class SandboxGameWebView(context: Context) : WebView(context) {
  var captureTouchesForGame: Boolean = true

  @SuppressLint("ClickableViewAccessibility")
  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (captureTouchesForGame) {
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN,
        MotionEvent.ACTION_MOVE,
        MotionEvent.ACTION_POINTER_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
        MotionEvent.ACTION_UP,
        MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
      }
    }
    return super.onTouchEvent(event)
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun HtmlGameWebView(
  game: PreparedHtmlGame,
  reloadToken: Int,
  interactiveTouch: Boolean,
  modifier: Modifier,
  onRuntimeCapabilities: (hasWebGl: Boolean, hasWebGpu: Boolean) -> Unit
) {
  val lifecycleOwner = LocalLifecycleOwner.current
  val currentCapabilitiesCb by rememberUpdatedState(onRuntimeCapabilities)
  var webViewRef by remember { mutableStateOf<SandboxGameWebView?>(null) }

  DisposableEffect(lifecycleOwner, webViewRef) {
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_PAUSE -> webViewRef?.onPause()
        Lifecycle.Event.ON_RESUME -> webViewRef?.onResume()
        else -> {}
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
    }
  }

  DisposableEffect(game.gameId) {
    onDispose {
      webViewRef?.let { wv ->
        try {
          wv.stopLoading()
          wv.loadUrl("about:blank")
          wv.clearHistory()
          wv.removeAllViews()
          wv.destroy()
        } catch (_: Exception) {}
      }
      webViewRef = null
    }
  }

  LaunchedEffect(reloadToken, webViewRef) {
    if (reloadToken > 0) {
      webViewRef?.loadUrl(game.virtualEntryUrl)
    }
  }

  AndroidView(
    factory = { ctx ->
      SandboxGameWebView(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT
        )
        captureTouchesForGame = interactiveTouch
        setBackgroundColor(Color.BLACK)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false

        settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          databaseEnabled = true
          mediaPlaybackRequiresUserGesture = false
          useWideViewPort = true
          loadWithOverviewMode = true
          builtInZoomControls = false
          displayZoomControls = false
          // Строгая песочница: закрываем доступ к файловой системе устройства
          allowFileAccess = false
          allowContentAccess = false
          @Suppress("DEPRECATION")
          allowFileAccessFromFileURLs = false
          @Suppress("DEPRECATION")
          allowUniversalAccessFromFileURLs = false
          setGeolocationEnabled(false)
          cacheMode = WebSettings.LOAD_NO_CACHE
        }

        webChromeClient = object : WebChromeClient() {
          override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
          }

          override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?
          ) {
            callback?.invoke(origin, false, false)
          }

          override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.cancel()
            return true
          }

          override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.cancel()
            return true
          }

          override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?
          ): Boolean {
            result?.cancel()
            return true
          }
        }

        webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url ?: return true
            // Разрешаем навигацию только внутри текущей песочницы игры
            return url.scheme != "https" || url.host != HtmlGameManager.VIRTUAL_HOST
          }

          override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse {
            val url = request?.url ?: return forbiddenResponse()
            // Блокируем любые внешние сетевые запросы (офлайн-песочница без утечки IP)
            if (url.scheme != "https" || url.host != HtmlGameManager.VIRTUAL_HOST) {
              return forbiddenResponse()
            }

            val rawPath = url.path?.removePrefix("/") ?: return notFoundResponse()
            val expectedPrefix = "${game.gameId}/"
            if (!rawPath.startsWith(expectedPrefix)) {
              return forbiddenResponse()
            }

            val relPath = rawPath.removePrefix(expectedPrefix).ifEmpty { game.entryRelativePath }
            val targetFile = resolveSandboxedFile(game.sandboxDir, relPath) ?: return notFoundResponse()
            val mime = guessMimeType(targetFile.name)
            val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") {
              "UTF-8"
            } else {
              null
            }

            val headers = mapOf(
              "Cross-Origin-Opener-Policy" to "same-origin",
              "Cross-Origin-Embedder-Policy" to "require-corp",
              "Cross-Origin-Resource-Policy" to "same-origin",
              "Cache-Control" to "no-store"
            )

            return try {
              WebResourceResponse(
                mime,
                encoding,
                200,
                "OK",
                headers,
                FileInputStream(targetFile)
              )
            } catch (_: Exception) {
              notFoundResponse()
            }
          }

          override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            view?.evaluateJavascript(
              """
              (function() {
                try {
                  var c = document.createElement('canvas');
                  var hasGl = !!(c.getContext('webgl2') || c.getContext('webgl'));
                  var hasGpu = typeof navigator !== 'undefined' && !!navigator.gpu;
                  return (hasGl ? '1' : '0') + '|' + (hasGpu ? '1' : '0');
                } catch (e) {
                  return '0|0';
                }
              })();
              """.trimIndent()
            ) { raw ->
              val cleaned = raw?.trim()?.removeSurrounding("\"") ?: return@evaluateJavascript
              val parts = cleaned.split("|")
              if (parts.size == 2) {
                currentCapabilitiesCb(parts[0] == "1", parts[1] == "1")
              }
            }
          }
        }

        webViewRef = this
        loadUrl(game.virtualEntryUrl)
      }
    },
    update = { wv ->
      wv.captureTouchesForGame = interactiveTouch
    },
    modifier = modifier
  )
}

private fun resolveSandboxedFile(sandboxDir: File, relativePath: String): File? {
  return try {
    val rootCanonical = sandboxDir.canonicalPath + File.separator
    val candidate = File(sandboxDir, relativePath)
    val candidateCanonical = candidate.canonicalPath
    if (!candidateCanonical.startsWith(rootCanonical)) return null
    if (candidate.exists() && candidate.isFile) candidate else null
  } catch (_: Exception) {
    null
  }
}

private fun forbiddenResponse(): WebResourceResponse =
  WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

private fun notFoundResponse(): WebResourceResponse =
  WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

private fun guessMimeType(fileName: String): String {
  return when (fileName.substringAfterLast(".", "").lowercase()) {
    "html", "htm" -> "text/html"
    "js", "mjs" -> "application/javascript"
    "css" -> "text/css"
    "json" -> "application/json"
    "wasm" -> "application/wasm"
    "wgsl", "glsl", "vert", "frag" -> "text/plain"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "svg" -> "image/svg+xml"
    "mp3" -> "audio/mpeg"
    "ogg" -> "audio/ogg"
    "wav" -> "audio/wav"
    "mp4" -> "video/mp4"
    "webm" -> "video/webm"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ttf" -> "font/ttf"
    "glb" -> "model/gltf-binary"
    "gltf" -> "model/gltf+json"
    else -> "application/octet-stream"
  }
}
