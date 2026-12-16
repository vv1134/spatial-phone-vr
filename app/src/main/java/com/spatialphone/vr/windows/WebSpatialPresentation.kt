package com.spatialphone.vr.windows

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * Renders a hardware-accelerated WebView (including HTML5 YouTube video) onto an offscreen
 * VirtualDisplay Presentation backed by an OpenGL SurfaceTexture.
 */
class WebSpatialPresentation(
    outerContext: Context,
    display: Display,
    private val initialUrl: String,
    private val onTitleChanged: (String) -> Unit
) : Presentation(outerContext, display) {

    private lateinit var rootLayout: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var webContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var customFullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)

        val ctx = context
        rootLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            setBackgroundColor(Color.parseColor("#111827"))
        }

        val btnBack = makeBarButton(ctx, "<", "#1E293B") {
            if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        }
        val btnFwd = makeBarButton(ctx, ">", "#1E293B") {
            if (::webView.isInitialized && webView.canGoForward()) webView.goForward()
        }
        val btnYt = makeBarButton(ctx, "YT", "#DC2626") {
            loadSmart("https://m.youtube.com")
        }
        val btnGoogle = makeBarButton(ctx, "G", "#0284C7") {
            loadSmart("https://www.google.com")
        }

        urlInput = EditText(ctx).apply {
            setText(initialUrl)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            hint = "Search or enter URL..."
            textSize = 15f
            isSingleLine = true
            showSoftInputOnFocus = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(20, 12, 20, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 18f
            }
            setOnEditorActionListener { _, _, _ ->
                loadSmart(text.toString())
                true
            }
        }

        val btnGo = makeBarButton(ctx, "GO", "#0EA5E9") {
            loadSmart(urlInput.text.toString())
        }
        val btnReload = makeBarButton(ctx, "R", "#334155") {
            if (::webView.isInitialized) webView.reload()
        }

        topBar.addView(btnBack, lp(68, 52, 6))
        topBar.addView(btnFwd, lp(68, 52, 6))
        topBar.addView(btnYt, lp(76, 52, 6))
        topBar.addView(btnGoogle, lp(68, 52, 10))
        topBar.addView(urlInput, LinearLayout.LayoutParams(0, 52, 1f).apply { rightMargin = 8 })
        topBar.addView(btnGo, lp(76, 52, 6))
        topBar.addView(btnReload, lp(68, 52, 0))

        webContainer = FrameLayout(ctx)
        webView = WebView(ctx).apply {
            setBackgroundColor(Color.BLACK)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                setSupportZoom(true)
                builtInZoomControls = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    return !(u.startsWith("http://") || u.startsWith("https://"))
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) {
                        urlInput.setText(url)
                    }
                    view?.title?.takeIf { it.isNotBlank() }?.let(onTitleChanged)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    title?.takeIf { it.isNotBlank() }?.let(onTitleChanged)
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) return
                    customViewCallback?.onCustomViewHidden()
                    customView = view
                    customViewCallback = callback
                    customFullscreenContainer.removeAllViews()
                    customFullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    customFullscreenContainer.visibility = View.VISIBLE
                    webView.visibility = View.GONE
                }

                override fun onHideCustomView() {
                    customFullscreenContainer.removeAllViews()
                    customFullscreenContainer.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                    customViewCallback?.onCustomViewHidden()
                    customView = null
                    customViewCallback = null
                }
            }
        }

        customFullscreenContainer = FrameLayout(ctx).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }

        webContainer.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        webContainer.addView(
            customFullscreenContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        rootLayout.addView(
            topBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        rootLayout.addView(
            webContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(rootLayout)
        loadSmart(initialUrl)
    }

    private fun makeBarButton(ctx: Context, text: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(ctx).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            isAllCaps = false
            setPadding(4, 2, 4, 2)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = 16f
            }
            setOnClickListener { onClick() }
        }
    }

    private fun lp(w: Int, h: Int, rightMargin: Int) = LinearLayout.LayoutParams(w, h).apply {
        this.rightMargin = rightMargin
    }

    fun loadSmart(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !::webView.isInitialized) return
        val url = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=${android.net.Uri.encode(trimmed)}"
        }
        urlInput.setText(url)
        webView.loadUrl(url)
    }

    fun dispatchNormalizedTouch(action: Int, normX: Float, normY: Float, downTime: Long, eventTime: Long) {
        if (!::rootLayout.isInitialized) return
        val w = rootLayout.width.coerceAtLeast(1)
        val h = rootLayout.height.coerceAtLeast(1)
        val px = normX.coerceIn(0f, 1f) * w
        val py = normY.coerceIn(0f, 1f) * h
        val ev = MotionEvent.obtain(downTime, eventTime, action, px, py, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        rootLayout.dispatchTouchEvent(ev)
        ev.recycle()
    }

    fun dispatchScroll(vScroll: Float) {
        if (!::webView.isInitialized) return
        webView.scrollBy(0, (-vScroll * 140f).toInt())
    }

    fun goBack() {
        if (customView != null) {
            customViewCallback?.onCustomViewHidden()
            return
        }
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        }
    }

    fun injectText(text: String) {
        if (!::rootLayout.isInitialized) return
        if (urlInput.hasFocus()) {
            val start = urlInput.selectionStart.coerceAtLeast(0)
            urlInput.text.insert(start, text)
            return
        }
        val escaped = text
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "")
        val js = """
            (function() {
              var el = document.activeElement;
              if (el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable)) {
                if (el.isContentEditable) {
                  el.textContent += '$escaped';
                } else {
                  var s = el.selectionStart || el.value.length;
                  var e = el.selectionEnd || el.value.length;
                  el.value = el.value.slice(0, s) + '$escaped' + el.value.slice(e);
                  el.selectionStart = el.selectionEnd = s + '$escaped'.length;
                }
                el.dispatchEvent(new Event('input', { bubbles: true }));
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    fun injectKeyCode(keyCode: Int) {
        if (!::rootLayout.isInitialized) return
        if (urlInput.hasFocus()) {
            when (keyCode) {
                KeyEvent.KEYCODE_DEL -> {
                    val len = urlInput.text.length
                    if (len > 0) urlInput.text.delete(len - 1, len)
                }
                KeyEvent.KEYCODE_ENTER -> loadSmart(urlInput.text.toString())
                KeyEvent.KEYCODE_SPACE -> urlInput.text.append(" ")
            }
            return
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            val js = """
                (function() {
                  var el = document.activeElement;
                  if (el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA')) {
                    if (el.value.length > 0) {
                      el.value = el.value.slice(0, -1);
                      el.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                  }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
            return
        }
        if (keyCode == KeyEvent.KEYCODE_ENTER) {
            val js = """
                (function() {
                  var el = document.activeElement;
                  if (el && el.form) { el.form.submit(); return; }
                  if (el) {
                    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                  }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
    }

    fun cleanup() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        runCatching { dismiss() }
    }
}
