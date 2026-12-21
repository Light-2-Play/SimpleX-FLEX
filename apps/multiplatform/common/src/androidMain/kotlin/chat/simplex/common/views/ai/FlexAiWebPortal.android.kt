package chat.simplex.common.views.ai

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import chat.simplex.common.platform.BackHandler
import chat.simplex.common.platform.HapticPattern
import chat.simplex.common.platform.RichHaptics

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun FlexAiWebPortalView(
  site: FlexWebAiSite,
  modifier: Modifier,
  onSiteChange: (FlexWebAiSite) -> Unit,
) {
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var canGoBack by remember { mutableStateOf(false) }
  var loadProgress by remember { mutableStateOf(100) }
  var lastLoadedUrl by remember { mutableStateOf(site.url) }

  BackHandler(enabled = canGoBack) {
    webViewRef?.goBack()
  }

  LaunchedEffect(site.url) {
    val wv = webViewRef ?: return@LaunchedEffect
    if (lastLoadedUrl != site.url) {
      lastLoadedUrl = site.url
      wv.loadUrl(site.url)
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      runCatching { CookieManager.getInstance().flush() }
      runCatching { webViewRef?.destroy() }
      webViewRef = null
    }
  }

  Column(modifier = modifier.fillMaxSize()) {
    // Быстрая полоса выбора веб-чата (Gemini / ChatGPT / Claude / DeepSeek / Perplexity) + Reload
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 10.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Row(
        modifier = Modifier
          .weight(1f)
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        FlexWebAiSite.entries.forEach { item ->
          val active = item == site
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(percent = 50))
              .background(
                if (active) MaterialTheme.colors.primary.copy(alpha = 0.22f)
                else MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
              )
              .clickable {
                RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                onSiteChange(item)
              }
              .padding(horizontal = 12.dp, vertical = 6.dp)
          ) {
            Text(
              text = item.label,
              fontSize = 12.5.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color = if (active) MaterialTheme.colors.primary else MaterialTheme.colors.onSurface
            )
          }
        }
      }

      Box(
        modifier = Modifier
          .clip(RoundedCornerShape(percent = 50))
          .background(MaterialTheme.colors.onSurface.copy(alpha = 0.08f))
          .clickable {
            RichHaptics.perform(HapticPattern.TICK)
            webViewRef?.reload()
          }
          .padding(horizontal = 10.dp, vertical = 6.dp)
      ) {
        Text("↻", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.primary)
      }
    }

    if (loadProgress in 1..99) {
      LinearProgressIndicator(
        progress = loadProgress / 100f,
        modifier = Modifier.fillMaxWidth().height(2.dp),
        color = MaterialTheme.colors.primary
      )
    }

    AndroidView(
      modifier = Modifier
        .fillMaxWidth()
        .weight(1f)
        .imePadding()
        .navigationBarsPadding(),
      factory = { ctx ->
        WebView(ctx).apply {
          val cm = CookieManager.getInstance()
          cm.setAcceptCookie(true)
          cm.setAcceptThirdPartyCookies(this, true)

          settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            // Убираем маркер "; wv", чтобы веб-клиенты (включая Gemini) отдавали полноценный мобильный интерфейс
            userAgentString = userAgentString.replace("; wv", "")
          }

          webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
              return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
              canGoBack = view?.canGoBack() == true
              runCatching { CookieManager.getInstance().flush() }
            }
          }

          webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
              loadProgress = newProgress
              canGoBack = view?.canGoBack() == true
            }
          }

          webViewRef = this
          loadUrl(site.url)
        }
      }
    )
  }
}
