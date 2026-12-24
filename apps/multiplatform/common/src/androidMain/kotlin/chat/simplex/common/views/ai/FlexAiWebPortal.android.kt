package chat.simplex.common.views.ai

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import chat.simplex.common.platform.AiProvider
import chat.simplex.common.platform.androidAppContext

actual fun launchFlexAiWebView(initialUrl: String?) {
  FlexWebAiStore.ensureLoaded()
  val urlToOpen = if (!initialUrl.isNullOrBlank()) {
    FlexWebAiStore.setActiveUrl(initialUrl).currentUrl
  } else {
    FlexWebAiStore.currentConfig().currentUrl
  }
  val intent = Intent(androidAppContext, FlexAiWebActivity::class.java).apply {
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    putExtra(FlexAiWebActivity.EXTRA_URL, urlToOpen)
  }
  androidAppContext.startActivity(intent)
}

class FlexAiWebActivity : Activity() {
  companion object {
    const val EXTRA_URL = "flex_ai_web_url"
    private const val REQ_FILE_CHOOSER = 4107
  }

  private lateinit var rootLayout: LinearLayout
  private lateinit var webView: WebView
  private lateinit var progressBar: ProgressBar
  private lateinit var titleText: TextView
  private lateinit var subtitleText: TextView

  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var backInvokedCallback: OnBackInvokedCallback? = null
  private var isDarkMode: Boolean = true

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    FlexWebAiStore.ensureLoaded()

    isDarkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val bgColor = if (isDarkMode) Color.parseColor("#0E1318") else Color.parseColor("#F6F8FB")
    val barBg = if (isDarkMode) Color.parseColor("#161D24") else Color.parseColor("#FFFFFF")
    val pillBg = if (isDarkMode) Color.parseColor("#222C36") else Color.parseColor("#EAF0F6")
    val primaryText = if (isDarkMode) Color.parseColor("#F2F5F8") else Color.parseColor("#14191F")
    val secondaryText = if (isDarkMode) Color.parseColor("#9BA7B4") else Color.parseColor("#5C6B7A")

    @Suppress("DEPRECATION")
    window.statusBarColor = barBg
    @Suppress("DEPRECATION")
    window.navigationBarColor = bgColor

    rootLayout = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(bgColor)
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    }

    rootLayout.setOnApplyWindowInsetsListener { v, insets ->
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
        v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
        WindowInsets.CONSUMED
      } else {
        @Suppress("DEPRECATION")
        v.setPadding(
          insets.systemWindowInsetLeft,
          insets.systemWindowInsetTop,
          insets.systemWindowInsetRight,
          insets.systemWindowInsetBottom
        )
        @Suppress("DEPRECATION")
        insets.consumeSystemWindowInsets()
      }
    }

    // 1. Верхняя панель управления
    val topBar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setBackgroundColor(barBg)
      setPadding(dp(8), dp(8), dp(8), dp(8))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
    }

    val backBtn = createRoundActionButton("←", pillBg, primaryText) {
      finish()
    }
    topBar.addView(backBtn)

    // Центральная капсула: Liquid Capsule «AI» + название + ссылка
    val addressPill = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      background = roundDrawable(pillBg, dp(22).toFloat())
      setPadding(dp(8), dp(6), dp(12), dp(6))
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = dp(8)
        marginEnd = dp(8)
      }
      setOnClickListener { showLinkAndProviderDialog() }
    }

    val aiCapsuleBadge = NativeAiLiquidCapsuleView(this, isDarkMode).apply {
      layoutParams = LinearLayout.LayoutParams(dp(40), dp(28))
    }
    addressPill.addView(aiCapsuleBadge)

    val textCol = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = dp(10)
      }
    }

    titleText = TextView(this).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      setTypeface(Typeface.DEFAULT_BOLD)
      setTextColor(primaryText)
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }
    subtitleText = TextView(this).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      setTextColor(secondaryText)
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }
    textCol.addView(titleText)
    textCol.addView(subtitleText)
    addressPill.addView(textCol)

    val linkHint = TextView(this).apply {
      text = "Link"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      setTypeface(Typeface.DEFAULT_BOLD)
      setTextColor(if (isDarkMode) Color.parseColor("#8AB4F8") else Color.parseColor("#1A73E8"))
      setPadding(dp(6), dp(2), dp(2), dp(2))
    }
    addressPill.addView(linkHint)
    topBar.addView(addressPill)

    val reloadBtn = createRoundActionButton("↻", pillBg, primaryText) {
      webView.reload()
    }
    topBar.addView(reloadBtn)

    rootLayout.addView(topBar)

    // 2. Полоса прогресса загрузки страницы
    progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
      max = 100
      progress = 0
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(2)
      )
    }
    rootLayout.addView(progressBar)

    // 3. Полноценный нативный WebView
    webView = WebView(this).apply {
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        0,
        1f
      )
      setBackgroundColor(if (isDarkMode) Color.parseColor("#131314") else Color.WHITE)
      isFocusable = true
      isFocusableInTouchMode = true
      configureWebView(this)
    }
    rootLayout.addView(webView)

    setContentView(rootLayout)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val cb = OnBackInvokedCallback {
        if (webView.canGoBack()) webView.goBack() else finish()
      }
      backInvokedCallback = cb
      onBackInvokedDispatcher.registerOnBackInvokedCallback(
        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
        cb
      )
    }

    val initialUrl = intent?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }
      ?: FlexWebAiStore.currentConfig().currentUrl
    val cfg = FlexWebAiStore.setActiveUrl(initialUrl)
    updateHeaderUi(cfg)
    webView.onResume()
    webView.resumeTimers()
    webView.loadUrl(cfg.currentUrl)
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureWebView(wv: WebView) {
    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(wv, true)

    wv.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true
      loadWithOverviewMode = true
      useWideViewPort = true
      allowFileAccess = true
      allowContentAccess = true
      javaScriptCanOpenWindowsAutomatically = true
      setSupportMultipleWindows(true)
      mediaPlaybackRequiresUserGesture = false
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      cacheMode = WebSettings.LOAD_DEFAULT
      userAgentString = userAgentString
        .replace("; wv", "")
        .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
    }

    wv.webViewClient = object : WebViewClient() {
      override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val uri = request?.url ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
          return false
        }
        if (scheme == "intent") {
          runCatching {
            val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            val fallback = parsed.getStringExtra("browser_fallback_url")
            if (!fallback.isNullOrBlank()) {
              view?.loadUrl(fallback)
              return true
            }
          }
        }
        return true
      }

      override fun onPageFinished(view: WebView?, url: String?) {
        runCatching { CookieManager.getInstance().flush() }
        if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
          val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
          val isAuthPage = host.contains("accounts.google") ||
            host.contains("auth0") ||
            host.contains("login.microsoftonline") ||
            host.contains("appleid.apple") ||
            host.contains("challenges.cloudflare")
          if (!isAuthPage) {
            val detected = FlexWebAiStore.detectProviderFromUrl(url)
            val cur = FlexWebAiStore.currentConfig()
            val providerToUse = if (detected != AiProvider.CUSTOM) detected else cur.activeProvider
            val updated = FlexWebAiStore.setActiveUrl(url, providerOverride = providerToUse, addToSaved = false)
            updateHeaderUi(updated)
          }
        }
      }

      override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        Toast.makeText(this@FlexAiWebActivity, "WebView reloaded", Toast.LENGTH_SHORT).show()
        recreate()
        return true
      }
    }

    wv.webChromeClient = object : WebChromeClient() {
      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        progressBar.progress = newProgress
        progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
      }

      override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?
      ): Boolean {
        val tempWebView = WebView(this@FlexAiWebActivity)
        tempWebView.webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
            val targetUrl = req?.url?.toString()
            if (!targetUrl.isNullOrBlank()) {
              webView.loadUrl(targetUrl)
            }
            v?.destroy()
            return true
          }
        }
        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        transport.webView = tempWebView
        resultMsg.sendToTarget()
        return true
      }

      override fun onShowFileChooser(
        webView: WebView?,
        callback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?
      ): Boolean {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
        return try {
          val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            val accept = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }.orEmpty()
            if (accept.isNotEmpty() && accept.none { it == "*/*" }) {
              putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
            }
          }
          @Suppress("DEPRECATION")
          startActivityForResult(Intent.createChooser(intent, "Attach file"), REQ_FILE_CHOOSER)
          true
        } catch (_: Throwable) {
          filePathCallback = null
          false
        }
      }
    }
  }

  private fun updateHeaderUi(cfg: FlexWebAiConfig) {
    titleText.text = cfg.activeProvider.displayName
    subtitleText.text = cfg.displayHost
  }

  private fun showLinkAndProviderDialog() {
    val cfg = FlexWebAiStore.currentConfig()

    val scroll = ScrollView(this)
    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(18), dp(14), dp(18), dp(8))
    }
    scroll.addView(container)

    val urlInput = EditText(this).apply {
      hint = "https://gemini.google.com/app"
      setText(cfg.currentUrl)
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
      setSingleLine(true)
      setSelection(text.length)
    }

    val urlRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    urlRow.addView(urlInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val pasteBtn = TextView(this).apply {
      text = "Paste"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      setTypeface(Typeface.DEFAULT_BOLD)
      setTextColor(Color.parseColor("#4285F4"))
      setPadding(dp(12), dp(8), dp(6), dp(8))
      setOnClickListener {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@FlexAiWebActivity)?.toString()?.trim()
        if (!clip.isNullOrBlank()) {
          urlInput.setText(clip)
          urlInput.setSelection(clip.length)
        } else {
          Toast.makeText(this@FlexAiWebActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
      }
    }
    urlRow.addView(pasteBtn)
    container.addView(urlRow)

    // Секция 1: Быстрый выбор сайта AI-сервиса (без логотипов)
    container.addView(sectionLabel("AI Services"))
    val presetsScroll = HorizontalScrollView(this).apply {
      isHorizontalScrollBarEnabled = false
    }
    val presetsRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
    }
    presetsScroll.addView(presetsRow)
    container.addView(presetsScroll)

    val dialog = AlertDialog.Builder(this)
      .setTitle("AI Website Link")
      .setView(scroll)
      .setPositiveButton("Open") { _, _ ->
        val raw = urlInput.text?.toString().orEmpty()
        val updated = FlexWebAiStore.setActiveUrl(
          rawUrl = raw,
          providerOverride = null,
          addToSaved = true
        )
        updateHeaderUi(updated)
        webView.loadUrl(updated.currentUrl)
      }
      .setNegativeButton("Cancel", null)
      .create()

    FlexWebAiSite.entries.forEach { site ->
      val chip = createSiteChip(site.label) {
        val updated = FlexWebAiStore.setActiveUrl(site.url, providerOverride = site.provider, addToSaved = false)
        updateHeaderUi(updated)
        webView.loadUrl(updated.currentUrl)
        dialog.dismiss()
      }
      presetsRow.addView(chip)
    }

    // Секция 2: Сохранённые пользовательские ссылки
    if (cfg.savedLinks.isNotEmpty()) {
      container.addView(sectionLabel("Saved Links"))
      cfg.savedLinks.forEach { savedUrl ->
        val savedRow = LinearLayout(this).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        val label = TextView(this).apply {
          text = savedUrl
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.END
          setPadding(dp(4), 0, dp(8), 0)
          layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
          setOnClickListener {
            val updated = FlexWebAiStore.setActiveUrl(savedUrl)
            updateHeaderUi(updated)
            webView.loadUrl(updated.currentUrl)
            dialog.dismiss()
          }
        }
        val delBtn = TextView(this).apply {
          text = "✕"
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
          setPadding(dp(8), dp(4), dp(4), dp(4))
          setOnClickListener {
            FlexWebAiStore.removeSavedLink(savedUrl)
            savedRow.visibility = View.GONE
          }
        }
        savedRow.addView(label)
        savedRow.addView(delBtn)
        container.addView(savedRow)
      }
    }

    dialog.show()
  }

  private fun sectionLabel(title: String): TextView = TextView(this).apply {
    text = title
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    setTypeface(Typeface.DEFAULT_BOLD)
    setPadding(0, dp(12), 0, dp(6))
  }

  private fun createSiteChip(label: String, onClick: () -> Unit): TextView {
    return TextView(this).apply {
      text = label
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
      setTypeface(Typeface.DEFAULT_BOLD)
      background = roundDrawable(Color.argb(30, 128, 128, 128), dp(18).toFloat())
      setPadding(dp(12), dp(7), dp(12), dp(7))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        marginEnd = dp(8)
      }
      setOnClickListener { onClick() }
    }
  }

  private fun createRoundActionButton(symbol: String, bgColor: Int, fgColor: Int, onClick: () -> Unit): TextView {
    return TextView(this).apply {
      text = symbol
      gravity = Gravity.CENTER
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
      setTypeface(Typeface.DEFAULT_BOLD)
      setTextColor(fgColor)
      background = roundDrawable(bgColor, dp(20).toFloat())
      layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
      setOnClickListener { onClick() }
    }
  }

  private fun roundDrawable(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radiusPx
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  @Suppress("DEPRECATION")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == REQ_FILE_CHOOSER) {
      val cb = filePathCallback
      filePathCallback = null
      if (cb != null) {
        val result: Array<Uri>? = if (resultCode == RESULT_OK && data != null) {
          val clip = data.clipData
          if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
          } else {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
          }
        } else {
          null
        }
        cb.onReceiveValue(result)
      }
    }
  }

  @Suppress("DEPRECATION")
  override fun onBackPressed() {
    if (this::webView.isInitialized && webView.canGoBack()) {
      webView.goBack()
    } else {
      super.onBackPressed()
    }
  }

  override fun onResume() {
    super.onResume()
    if (this::webView.isInitialized) {
      webView.onResume()
      webView.resumeTimers()
    }
  }

  override fun onPause() {
    super.onPause()
    runCatching { CookieManager.getInstance().flush() }
    if (this::webView.isInitialized) {
      webView.onPause()
    }
  }

  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      backInvokedCallback?.let { runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) } }
      backInvokedCallback = null
    }
    filePathCallback?.onReceiveValue(null)
    filePathCallback = null
    if (this::webView.isInitialized) {
      runCatching {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
      }
    }
    super.onDestroy()
  }
}

/**
 * Нативная стеклянная капсула «AI» в стиле Liquid Capsule для верхней панели WebView
 */
private class NativeAiLiquidCapsuleView(
  context: Context,
  private val isDarkMode: Boolean,
) : View(context) {
  private val density = context.resources.displayMetrics.density
  private val rectF = RectF()

  private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = if (isDarkMode) Color.parseColor("#D9162534") else Color.parseColor("#EBF4FF")
  }
  private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
  }
  private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = (1.1f * density).coerceAtLeast(1.5f)
  }
  private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    textAlign = Paint.Align.CENTER
    letterSpacing = 0.08f
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    if (w <= 0 || h <= 0) return
    val wf = w.toFloat()
    val hf = h.toFloat()

    sheenPaint.shader = LinearGradient(
      0f, 0f, wf, hf,
      if (isDarkMode) {
        intArrayOf(Color.argb(52, 255, 255, 255), Color.argb(38, 102, 178, 255), Color.argb(52, 158, 231, 255))
      } else {
        intArrayOf(Color.argb(165, 255, 255, 255), Color.argb(30, 66, 133, 244), Color.argb(48, 91, 107, 255))
      },
      null,
      Shader.TileMode.CLAMP
    )

    rimPaint.shader = LinearGradient(
      0f, 0f, wf, hf,
      if (isDarkMode) {
        intArrayOf(Color.argb(128, 255, 255, 255), Color.argb(135, 138, 180, 248), Color.argb(95, 158, 231, 255))
      } else {
        intArrayOf(Color.argb(240, 255, 255, 255), Color.argb(115, 66, 133, 244), Color.argb(125, 91, 107, 255))
      },
      null,
      Shader.TileMode.CLAMP
    )

    textPaint.textSize = (hf * 0.48f).coerceAtLeast(11f * density)
    textPaint.shader = LinearGradient(
      0f, 0f, wf, hf,
      if (isDarkMode) {
        intArrayOf(Color.WHITE, Color.parseColor("#CBE4FF"), Color.parseColor("#9EE7FF"))
      } else {
        intArrayOf(Color.parseColor("#1A73E8"), Color.parseColor("#4F5BFF"), Color.parseColor("#163970"))
      },
      null,
      Shader.TileMode.CLAMP
    )
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 0f || h <= 0f) return

    val inset = rimPaint.strokeWidth / 2f
    rectF.set(inset, inset, w - inset, h - inset)
    val r = h / 2f

    canvas.drawRoundRect(rectF, r, r, basePaint)
    canvas.drawRoundRect(rectF, r, r, sheenPaint)
    canvas.drawRoundRect(rectF, r, r, rimPaint)

    val fm = textPaint.fontMetrics
    val textY = h / 2f - (fm.ascent + fm.descent) / 2f
    canvas.drawText("AI", w / 2f, textY, textPaint)
  }
}
