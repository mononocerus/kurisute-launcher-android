package com.kurisute.launcher

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.kurisute.launcher.patcher.HotUpdateManager
import com.kurisute.launcher.patcher.LocalizationPatcher
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        const val GAME_URL = "https://play.games.dmm.co.jp/game/charsapple_x_879635"
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private const val FAB_IDLE_DELAY_MS = 3000L
        private const val DOUBLE_BACK_EXIT_MS = 2000L
    }

    private lateinit var prefs: LauncherPrefs
    private lateinit var hotUpdateManager: HotUpdateManager
    private lateinit var localizationPatcher: LocalizationPatcher

    private lateinit var rootContainer: FrameLayout
    private lateinit var webViewContainer: FrameLayout
    private var webView: WebView? = null
    private var docStartScriptHandler: ScriptHandler? = null

    private lateinit var btnMenuToggle: TextView
    private lateinit var menuScrim: View
    private lateinit var menuPanel: FrameLayout
    private lateinit var btnMenuClose: TextView
    private lateinit var tvStatus: TextView

    private lateinit var btnLangZh: TextView
    private lateinit var btnLangJp: TextView
    private lateinit var btnFps30: TextView
    private lateinit var btnFps60: TextView
    private lateinit var btnScale10: TextView
    private lateinit var btnScale08: TextView
    private lateinit var btnReload: TextView
    private lateinit var btnHome: TextView
    private lateinit var btnMute: TextView
    private lateinit var btnCheckUpdate: TextView
    private lateinit var btnBorderlessToggle: TextView
    private lateinit var btnCopyDiag: TextView
    private lateinit var btnAppUpdateBanner: TextView
    private lateinit var tvFooterInfo: TextView

    private var appVersionName: String = "1.1.1"
    private var latestDownloadUrl: String? = null
    private var isCheckingUpdate = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val fadeFabRunnable = Runnable {
        if (menuPanel.visibility != View.VISIBLE) {
            btnMenuToggle.animate().alpha(0.35f).setDuration(300).start()
        }
    }

    private var isMenuOpen = false
    private var lastBackPressMs = 0L
    private var lastLiveFps: Int? = null
    private var lastReadyCount = 0
    private var lastActivePatchLabel: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(true)
        enableImmersiveFullscreen()
        setContentView(R.layout.activity_main)

        prefs = LauncherPrefs(this)
        hotUpdateManager = HotUpdateManager(this)
        appVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.1.1"
        } catch (_: Exception) {
            "1.1.1"
        }
        DiagnosticsLog.log(
            "App",
            "Start v$appVersionName sdk=${Build.VERSION.SDK_INT} model=${Build.MANUFACTURER} ${Build.MODEL} " +
                "zh=${prefs.isChinese} fps=${prefs.targetFps} scale=${prefs.renderScale} borderless=${prefs.borderlessEnabled}"
        )
        localizationPatcher = LocalizationPatcher(this, hotUpdateManager) { readyCount, activePatchLabel ->
            runOnUiThread {
                lastReadyCount = readyCount
                lastActivePatchLabel = activePatchLabel
                updateStatusText()
            }
        }
        lastReadyCount = localizationPatcher.getReadyCount()

        bindViews()
        setupMenuInteractions()
        setupDraggableFab()
        setupBackNavigation()

        createAndAttachWebView(GAME_URL)
        refreshMenuUi()

        // Pre-fetch YooAsset manifest hashes & silently check dictionary/APK hot-updates
        lifecycleScope.launch {
            localizationPatcher.refreshManifest()
        }
        lifecycleScope.launch {
            runSilentHotUpdateCheck()
        }
    }

    private fun enableImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        webViewContainer = findViewById(R.id.webViewContainer)
        btnMenuToggle = findViewById(R.id.btnMenuToggle)
        menuScrim = findViewById(R.id.menuScrim)
        menuPanel = findViewById(R.id.menuPanel)
        btnMenuClose = findViewById(R.id.btnMenuClose)
        tvStatus = findViewById(R.id.tvStatus)

        btnLangZh = findViewById(R.id.btnLangZh)
        btnLangJp = findViewById(R.id.btnLangJp)
        btnFps30 = findViewById(R.id.btnFps30)
        btnFps60 = findViewById(R.id.btnFps60)
        btnScale10 = findViewById(R.id.btnScale10)
        btnScale08 = findViewById(R.id.btnScale08)
        btnReload = findViewById(R.id.btnReload)
        btnHome = findViewById(R.id.btnHome)
        btnMute = findViewById(R.id.btnMute)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnBorderlessToggle = findViewById(R.id.btnBorderlessToggle)
        btnCopyDiag = findViewById(R.id.btnCopyDiag)
        btnAppUpdateBanner = findViewById(R.id.btnAppUpdateBanner)
        tvFooterInfo = findViewById(R.id.tvFooterInfo)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndAttachWebView(urlToLoad: String) {
        destroyCurrentWebView()

        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#0D0F14"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = DESKTOP_CHROME_UA
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = false
                allowContentAccess = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(false)
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (request == null) return null
                    return localizationPatcher.interceptRequest(request, prefs.isChinese)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    DiagnosticsLog.log("Web", "onPageStarted $url")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    DiagnosticsLog.log("Web", "onPageFinished $url")
                    CookieManager.getInstance().flush()
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        // Fallback for older System WebViews lacking DOCUMENT_START_SCRIPT
                        val script = GameScriptBuilder.buildCombinedInjectSource(
                            fgFps = prefs.targetFps,
                            renderScale = prefs.renderScale,
                            muted = prefs.isMuted,
                            borderlessEnabled = prefs.borderlessEnabled
                        )
                        view?.evaluateJavascript(script, null)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    DiagnosticsLog.error(
                        "WebErr",
                        "main=${request?.isForMainFrame} code=${error?.errorCode} desc=${error?.description} url=${request?.url}"
                    )
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 400) {
                        DiagnosticsLog.error(
                            "HttpErr",
                            "status=$code main=${request?.isForMainFrame} url=${request?.url}"
                        )
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    DiagnosticsLog.error(
                        "SslErr",
                        "primary=${error?.primaryError} url=${error?.url}"
                    )
                    handler?.cancel()
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    DiagnosticsLog.error(
                        "RenderGone",
                        "didCrash=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}"
                    )
                    val resumeUrl = try {
                        view?.url ?: GAME_URL
                    } catch (_: Exception) {
                        GAME_URL
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.toast_renderer_recovered,
                            Toast.LENGTH_LONG
                        ).show()
                        createAndAttachWebView(resumeUrl)
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val msg = consoleMessage?.message() ?: return super.onConsoleMessage(consoleMessage)
                    if (msg.startsWith(GameScriptBuilder.PERF_CONSOLE_PREFIX)) {
                        try {
                            val json = JSONObject(msg.removePrefix(GameScriptBuilder.PERF_CONSOLE_PREFIX))
                            val fps = json.optInt("fps", -1)
                            if (fps >= 0) {
                                lastLiveFps = fps
                                runOnUiThread { updateStatusText() }
                            }
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    val level = consoleMessage?.messageLevel()
                    if (level == ConsoleMessage.MessageLevel.ERROR ||
                        level == ConsoleMessage.MessageLevel.WARNING ||
                        msg.contains("unity", ignoreCase = true) ||
                        msg.contains("webgl", ignoreCase = true)
                    ) {
                        val trimmed = if (msg.length > 260) msg.substring(0, 260) + "…" else msg
                        if (level == ConsoleMessage.MessageLevel.ERROR) {
                            DiagnosticsLog.error("JS", trimmed)
                        } else {
                            DiagnosticsLog.log("JS/$level", trimmed)
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        webView = wv
        webViewContainer.addView(wv)
        registerDocumentStartScript(wv)
        applyMuteState(wv, prefs.isMuted)
        wv.loadUrl(urlToLoad)
    }

    private fun registerDocumentStartScript(wv: WebView) {
        try {
            docStartScriptHandler?.remove()
            docStartScriptHandler = null
        } catch (_: Exception) {
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val script = GameScriptBuilder.buildCombinedInjectSource(
                fgFps = prefs.targetFps,
                renderScale = prefs.renderScale,
                muted = prefs.isMuted,
                borderlessEnabled = prefs.borderlessEnabled
            )
            docStartScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                wv,
                script,
                setOf("*")
            )
        }
    }

    private fun applyMuteState(wv: WebView?, muted: Boolean) {
        if (wv == null) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            try {
                WebViewCompat.setAudioMuted(wv, muted)
            } catch (_: Exception) {
            }
        }
        val m = if (muted) "true" else "false"
        wv.evaluateJavascript(
            "window.__kurisuteBroadcast && window.__kurisuteBroadcast({__kurisute:true,type:'mute',muted:$m});",
            null
        )
    }

    private fun destroyCurrentWebView() {
        try {
            docStartScriptHandler?.remove()
        } catch (_: Exception) {
        }
        docStartScriptHandler = null
        webView?.let { wv ->
            try {
                webViewContainer.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        webView = null
    }

    private fun setupMenuInteractions() {
        menuScrim.setOnClickListener { setMenuOpen(false) }
        btnMenuClose.setOnClickListener { setMenuOpen(false) }

        btnLangZh.setOnClickListener {
            if (prefs.isChinese) return@setOnClickListener
            prefs.isChinese = true
            refreshMenuUi()
            showToast(getString(R.string.toast_lang_zh))
            setMenuOpen(false)
            webView?.reload()
        }

        btnLangJp.setOnClickListener {
            if (!prefs.isChinese) return@setOnClickListener
            prefs.isChinese = false
            refreshMenuUi()
            showToast(getString(R.string.toast_lang_jp))
            setMenuOpen(false)
            webView?.reload()
        }

        btnFps30.setOnClickListener { switchFps(30) }
        btnFps60.setOnClickListener { switchFps(60) }

        btnScale10.setOnClickListener { switchRenderScale(1.0f, "1.0x") }
        btnScale08.setOnClickListener { switchRenderScale(0.8f, "0.8x") }

        btnReload.setOnClickListener {
            setMenuOpen(false)
            webView?.reload()
        }

        btnHome.setOnClickListener {
            setMenuOpen(false)
            webView?.loadUrl(GAME_URL)
        }

        btnMute.setOnClickListener {
            val next = !prefs.isMuted
            prefs.isMuted = next
            webView?.let { wv ->
                registerDocumentStartScript(wv)
                applyMuteState(wv, next)
            }
            refreshMenuUi()
        }

        btnCheckUpdate.setOnClickListener {
            if (isCheckingUpdate) return@setOnClickListener
            lifecycleScope.launch {
                runManualUpdateCheck()
            }
        }

        btnBorderlessToggle.setOnClickListener {
            val next = !prefs.borderlessEnabled
            prefs.borderlessEnabled = next
            DiagnosticsLog.log("UI", "borderless toggled -> $next")
            webView?.let { wv ->
                registerDocumentStartScript(wv)
                wv.reload()
            }
            refreshMenuUi()
            setMenuOpen(false)
        }

        btnCopyDiag.setOnClickListener {
            val curUrl = try {
                webView?.url ?: "(none)"
            } catch (_: Exception) {
                "(error)"
            }
            val header = buildString {
                appendLine("=== Kurisute Launcher Diagnostics ===")
                appendLine("Version: v$appVersionName (SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})")
                appendLine("URL: $curUrl")
                appendLine("State: zh=${prefs.isChinese}, fps=${prefs.targetFps}, scale=${prefs.renderScale}, borderless=${prefs.borderlessEnabled}")
                appendLine("Patcher: ready=${lastReadyCount}/3, active=${lastActivePatchLabel ?: "none"}, dict=${localizationPatcher.getDictEntryCount()}, liveFps=${lastLiveFps ?: "n/a"}")
            }
            val text = DiagnosticsLog.dump(header)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("kurisute-diagnostics", text))
            showToast(getString(R.string.toast_diag_copied))
        }

        btnAppUpdateBanner.setOnClickListener {
            val url = latestDownloadUrl ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun runSilentHotUpdateCheck() {
        val dictRes = hotUpdateManager.checkDictUpdate()
        if (dictRes.updated) {
            val count = localizationPatcher.reloadDictionaries()
            updateFooterInfo()
            showToast(getString(R.string.toast_dict_updated_startup, count))
        }
        val appRes = hotUpdateManager.checkAppUpdate(appVersionName)
        if (appRes.hasUpdate && !appRes.latestTag.isNullOrEmpty()) {
            showNewVersionBanner(appRes.latestTag, appRes.downloadUrl ?: appRes.releaseUrl)
            showToast(getString(R.string.toast_new_apk_found, appRes.latestTag))
        }
    }

    private suspend fun runManualUpdateCheck() {
        isCheckingUpdate = true
        btnCheckUpdate.isEnabled = false
        btnCheckUpdate.text = getString(R.string.action_checking_update)
        try {
            val dictRes = hotUpdateManager.checkDictUpdate()
            val appRes = hotUpdateManager.checkAppUpdate(appVersionName)
            if (appRes.hasUpdate && !appRes.latestTag.isNullOrEmpty()) {
                showNewVersionBanner(appRes.latestTag, appRes.downloadUrl ?: appRes.releaseUrl)
            }
            when {
                dictRes.updated -> {
                    val count = localizationPatcher.reloadDictionaries()
                    updateFooterInfo()
                    showToast(getString(R.string.toast_dict_updated_reloading, count))
                    setMenuOpen(false)
                    webView?.reload()
                }
                dictRes.error != null && appRes.error != null -> {
                    showToast(getString(R.string.toast_update_failed))
                }
                appRes.hasUpdate && !appRes.latestTag.isNullOrEmpty() -> {
                    showToast(getString(R.string.toast_new_apk_found, appRes.latestTag))
                }
                else -> {
                    showToast(getString(R.string.toast_already_latest, localizationPatcher.getDictEntryCount()))
                }
            }
        } finally {
            isCheckingUpdate = false
            btnCheckUpdate.isEnabled = true
            btnCheckUpdate.text = getString(R.string.action_check_update)
        }
    }

    private fun showNewVersionBanner(tag: String, url: String) {
        latestDownloadUrl = url
        btnAppUpdateBanner.text = getString(R.string.banner_new_version, tag)
        btnAppUpdateBanner.visibility = View.VISIBLE
    }

    private fun updateFooterInfo() {
        tvFooterInfo.text = getString(
            R.string.footer_version_info,
            appVersionName,
            localizationPatcher.getDictEntryCount(),
            getString(R.string.proxy_hint)
        )
    }

    private fun switchFps(fps: Int) {
        if (prefs.targetFps == fps) return
        prefs.targetFps = fps
        refreshMenuUi()
        webView?.let { wv ->
            // Re-register for future page loads, AND broadcast live so Unity adjusts without reload
            registerDocumentStartScript(wv)
            wv.evaluateJavascript(
                "window.__kurisuteBroadcast && window.__kurisuteBroadcast({__kurisute:true,type:'perf',fgFps:$fps});",
                null
            )
        }
        showToast(getString(R.string.toast_fps_set, fps))
    }

    private fun switchRenderScale(scale: Float, label: String) {
        if (abs(prefs.renderScale - scale) < 0.01f) return
        prefs.renderScale = scale
        refreshMenuUi()
        webView?.let { wv ->
            registerDocumentStartScript(wv)
            wv.reload()
        }
        showToast(getString(R.string.toast_scale_set, label))
        setMenuOpen(false)
    }

    private fun refreshMenuUi() {
        applySegmentStyle(btnLangZh, prefs.isChinese)
        applySegmentStyle(btnLangJp, !prefs.isChinese)

        applySegmentStyle(btnFps30, prefs.targetFps == 30)
        applySegmentStyle(btnFps60, prefs.targetFps == 60)

        applySegmentStyle(btnScale10, prefs.renderScale >= 0.9f)
        applySegmentStyle(btnScale08, prefs.renderScale < 0.9f)

        btnMute.text = getString(if (prefs.isMuted) R.string.action_unmute else R.string.action_mute)
        btnMute.setTextColor(
            ContextCompat.getColor(
                this,
                if (prefs.isMuted) R.color.accent_blue_light else R.color.text_primary
            )
        )

        btnBorderlessToggle.text = getString(
            if (prefs.borderlessEnabled) R.string.action_borderless_on else R.string.action_borderless_off
        )

        updateStatusText()
        updateFooterInfo()
    }

    private fun applySegmentStyle(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_seg_selected else R.drawable.bg_seg_unselected)
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.text_primary else R.color.text_secondary
            )
        )
    }

    private fun updateStatusText() {
        val activeLabel = lastActivePatchLabel
        val base = when {
            !prefs.isChinese -> getString(R.string.status_jp_mode)
            !activeLabel.isNullOrEmpty() -> getString(R.string.status_zh_patching_kind, activeLabel)
            lastReadyCount > 0 -> getString(R.string.status_zh_ready, lastReadyCount)
            else -> getString(R.string.status_init)
        }
        val fps = lastLiveFps
        tvStatus.text = if (fps != null && fps > 0) {
            getString(R.string.status_with_fps, base, fps)
        } else {
            base
        }
    }

    private fun setMenuOpen(open: Boolean) {
        if (isMenuOpen == open) return
        isMenuOpen = open
        mainHandler.removeCallbacks(fadeFabRunnable)

        if (open) {
            btnMenuToggle.animate().alpha(0f).setDuration(120).start()
            menuScrim.alpha = 0f
            menuScrim.visibility = View.VISIBLE
            menuScrim.animate().alpha(1f).setDuration(180).start()

            menuPanel.visibility = View.VISIBLE
            menuPanel.post {
                menuPanel.translationX = menuPanel.width.toFloat()
                menuPanel.animate().translationX(0f).setDuration(220).start()
            }
            updateStatusText()
        } else {
            menuScrim.animate().alpha(0f).setDuration(160).withEndAction {
                menuScrim.visibility = View.GONE
            }.start()
            menuPanel.animate().translationX(menuPanel.width.toFloat()).setDuration(180)
                .withEndAction {
                    menuPanel.visibility = View.GONE
                }.start()
            btnMenuToggle.animate().alpha(0.75f).setDuration(160).start()
            scheduleFabFade()
        }
    }

    private fun scheduleFabFade() {
        mainHandler.removeCallbacks(fadeFabRunnable)
        mainHandler.postDelayed(fadeFabRunnable, FAB_IDLE_DELAY_MS)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableFab() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val edgeMarginPx = (10 * resources.displayMetrics.density).toInt()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        rootContainer.post {
            placeFabFromPrefs(edgeMarginPx)
            scheduleFabFade()
        }

        btnMenuToggle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(fadeFabRunnable)
                    v.animate().alpha(0.95f).setDuration(100).start()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (rootContainer.width - v.width - edgeMarginPx).toFloat()
                        val maxY = (rootContainer.height - v.height - edgeMarginPx).toFloat()
                        v.x = (startX + dx).coerceIn(edgeMarginPx.toFloat(), maxX)
                        v.y = (startY + dy).coerceIn(edgeMarginPx.toFloat(), maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        v.performClick()
                        setMenuOpen(true)
                    } else {
                        val centerX = v.x + v.width / 2f
                        val snapRight = centerX >= rootContainer.width / 2f
                        val targetX = if (snapRight) {
                            (rootContainer.width - v.width - edgeMarginPx).toFloat()
                        } else {
                            edgeMarginPx.toFloat()
                        }
                        prefs.fabOnRight = snapRight
                        prefs.fabYRatio = if (rootContainer.height > 0) {
                            (v.y + v.height / 2f) / rootContainer.height
                        } else {
                            0.45f
                        }
                        v.animate().x(targetX).setDuration(180).start()
                        scheduleFabFade()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun placeFabFromPrefs(edgeMarginPx: Int) {
        val w = rootContainer.width
        val h = rootContainer.height
        if (w <= 0 || h <= 0) return
        val lp = btnMenuToggle.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        btnMenuToggle.layoutParams = lp
        btnMenuToggle.x = if (prefs.fabOnRight) {
            (w - btnMenuToggle.width - edgeMarginPx).toFloat()
        } else {
            edgeMarginPx.toFloat()
        }
        val maxY = (h - btnMenuToggle.height - edgeMarginPx).toFloat()
        val desiredY = h * prefs.fabYRatio - btnMenuToggle.height / 2f
        btnMenuToggle.y = desiredY.coerceIn(edgeMarginPx.toFloat(), maxY)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isMenuOpen) {
                    setMenuOpen(false)
                    return
                }
                val wv = webView
                val curUrl = wv?.url.orEmpty()
                if (wv != null && wv.canGoBack() && !curUrl.startsWith(GAME_URL)) {
                    wv.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < DOUBLE_BACK_EXIT_MS) {
                    finish()
                } else {
                    lastBackPressMs = now
                    showToast(getString(R.string.toast_press_back_exit))
                }
            }
        })
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(fadeFabRunnable)
        destroyCurrentWebView()
        super.onDestroy()
    }
}
