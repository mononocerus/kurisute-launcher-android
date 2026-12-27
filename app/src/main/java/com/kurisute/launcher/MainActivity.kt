package com.kurisute.launcher

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.TrafficStats
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.kurisute.launcher.auto.AutoBattleRunner
import com.kurisute.launcher.auto.GameStateTracker
import com.kurisute.launcher.auto.StageSlotOcr
import com.kurisute.launcher.patcher.HotUpdateManager
import com.kurisute.launcher.patcher.LocalizationPatcher
import com.kurisute.launcher.proxy.MihomoProxyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        const val GAME_URL = "https://play.games.dmm.co.jp/game/charsapple_x_879635"
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private const val FAB_IDLE_DELAY_MS = 3000L
        private const val DOUBLE_BACK_EXIT_MS = 2000L
        private const val PROXY_FALLBACK_DISCONNECT_MS = 90_000L
        private const val PROXY_FPS_DISCONNECT_DELAY_MS = 5_000L
        private const val NET_SPEED_INTERVAL_MS = 1000L
    }

    private lateinit var prefs: LauncherPrefs
    private lateinit var hotUpdateManager: HotUpdateManager
    private lateinit var localizationPatcher: LocalizationPatcher
    private lateinit var proxyManager: MihomoProxyManager
    private lateinit var gameStateTracker: GameStateTracker
    private lateinit var stageSlotOcr: StageSlotOcr
    private lateinit var autoBattleRunner: AutoBattleRunner

    private lateinit var rootContainer: FrameLayout
    private lateinit var webViewContainer: FrameLayout
    private var webView: WebView? = null
    private var docStartScriptHandler: ScriptHandler? = null

    private lateinit var btnMenuToggle: android.widget.ImageButton
    private lateinit var adaptive: AdaptiveWindow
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
    private lateinit var btnScale06: TextView
    private lateinit var btnProxyDirect: TextView
    private lateinit var btnProxySmart: TextView
    private lateinit var btnProxyAlways: TextView
    private lateinit var tvProxyStatus: TextView
    private lateinit var tvProxyTraffic: TextView
    private lateinit var proxyControlsRow: LinearLayout
    private lateinit var btnProxySub: TextView
    private lateinit var btnProxyNodes: TextView
    private lateinit var btnReload: TextView
    private lateinit var btnHome: TextView
    private lateinit var btnMute: TextView
    private lateinit var btnCheckUpdate: TextView
    private lateinit var btnBorderlessToggle: TextView
    private lateinit var btnNetSpeedToggle: TextView
    private lateinit var btnClearCache: TextView
    private lateinit var btnAutoBattle: TextView
    private lateinit var btnTowerHelper: TextView
    private lateinit var autoRunBar: LinearLayout
    private lateinit var tvAutoRunStatus: TextView
    private lateinit var btnAutoRunStop: TextView
    private lateinit var loadingBanner: TextView
    private lateinit var tvNetSpeedBadge: TextView
    private lateinit var btnAppUpdateBanner: TextView
    private lateinit var tvFooterInfo: TextView

    private var appVersionName: String = "1.4.0"
    private var latestDownloadUrl: String? = null
    private var isCheckingUpdate = false
    private var nativeQuality = false
    private val accounts by lazy { AccountProfiles(this) }
    private val questDialog by lazy { QuestDialog(this) }
    private val loginHelp by lazy { LoginHelp(this) }
    private var activeCookies: CookieManager? = null
    private var pageGeneration = 0
    private var awaitingNavigation = false
    private val rendererFailures = java.util.ArrayDeque<Long>()
    private var autoDisconnectScheduled = false
    private var isPageLoading = false
    private var isProxyStarting = false
    private var lastRxBytes = -1L
    private var lastTxBytes = -1L
    private var lastSpeedSampleMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoDisconnectRunnable = Runnable {
        autoDisconnectScheduled = false
        lifecycleScope.launch {
            proxyManager.onGameEntered()
        }
    }
    private val netSpeedRunnable = object : Runnable {
        override fun run() {
            if (!prefs.showNetSpeedOverlay) return
            sampleAndRenderNetSpeed()
            mainHandler.postDelayed(this, NET_SPEED_INTERVAL_MS)
        }
    }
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
        WebView.setWebContentsDebuggingEnabled((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        enableImmersiveFullscreen()
        setContentView(R.layout.activity_main)

        // Bind views FIRST so tvStatus / tvProxyStatus are ready before patcher/proxy init callbacks fire
        bindViews()

        prefs = LauncherPrefs(this)
        hotUpdateManager = HotUpdateManager(this)
        appVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.4.0"
        } catch (_: Exception) {
            "1.4.0"
        }
        gameStateTracker = GameStateTracker()
        stageSlotOcr = StageSlotOcr()
        // Initialize proxyManager FIRST so LocalizationPatcher can route one-time bundles through Mihomo when active
        proxyManager = MihomoProxyManager(this, prefs) { status ->
            runOnUiThread { updateProxyUi(status) }
        }
        val patchedBundlesDir = File(filesDir, "patched-bundles")
        localizationPatcher = LocalizationPatcher(
            context = this,
            hotUpdateManager = hotUpdateManager,
            proxyPortProvider = { proxyManager.getMixedPort() },
            onTableReady = {
                lifecycleScope.launch(Dispatchers.IO) {
                    gameStateTracker.loadTableMetadata(patchedBundlesDir, force = true)
                }
            }
        ) { readyCount, activePatchLabel ->
            runOnUiThread {
                lastReadyCount = readyCount
                lastActivePatchLabel = activePatchLabel
                updateStatusText()
                updateLoadingBanner()
            }
        }
        bindAccountRunner()
        lastReadyCount = localizationPatcher.getReadyCount()
        lifecycleScope.launch(Dispatchers.IO) {
            gameStateTracker.loadTableMetadata(patchedBundlesDir)
        }

        setupMenuInteractions()
        adaptive = AdaptiveWindow(rootContainer).apply {
            add(R.drawable.ic_edge_battle, btnAutoBattle)
            add(R.drawable.ic_edge_gem, findViewById(R.id.btnGacha))
            add(R.drawable.ic_edge_tower, btnTowerHelper)
            add(R.drawable.ic_edge_quests, findViewById(R.id.btnQuests))
            observe(this@MainActivity)
        }
        setupDraggableFab()
        setupBackNavigation()
        refreshMenuUi()

        if (prefs.isBuiltInProxyEnabled() && proxyManager.hasNodes()) {
            isProxyStarting = true
            updateLoadingBanner()
            lifecycleScope.launch {
                try {
                    proxyManager.enableLoginProxy("启动登录")
                } finally {
                    isProxyStarting = false
                    updateLoadingBanner()
                }
                createAndAttachWebView(GAME_URL)
            }
        } else {
            createAndAttachWebView(GAME_URL)
        }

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
        btnScale06 = findViewById(R.id.btnScale06)
        btnProxyDirect = findViewById(R.id.btnProxyDirect)
        btnProxySmart = findViewById(R.id.btnProxySmart)
        btnProxyAlways = findViewById(R.id.btnProxyAlways)
        tvProxyStatus = findViewById(R.id.tvProxyStatus)
        tvProxyTraffic = findViewById(R.id.tvProxyTraffic)
        proxyControlsRow = findViewById(R.id.proxyControlsRow)
        btnProxySub = findViewById(R.id.btnProxySub)
        btnProxyNodes = findViewById(R.id.btnProxyNodes)
        btnReload = findViewById(R.id.btnReload)
        btnHome = findViewById(R.id.btnHome)
        btnMute = findViewById(R.id.btnMute)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnBorderlessToggle = findViewById(R.id.btnBorderlessToggle)
        btnNetSpeedToggle = findViewById(R.id.btnNetSpeedToggle)
        btnClearCache = findViewById(R.id.btnClearCache)
        btnAutoBattle = findViewById(R.id.btnAutoBattle)
        btnTowerHelper = findViewById(R.id.btnTowerHelper)
        autoRunBar = findViewById(R.id.autoRunBar)
        tvAutoRunStatus = findViewById(R.id.tvAutoRunStatus)
        btnAutoRunStop = findViewById(R.id.btnAutoRunStop)
        loadingBanner = findViewById(R.id.loadingBanner)
        tvNetSpeedBadge = findViewById(R.id.tvNetSpeedBadge)
        btnAppUpdateBanner = findViewById(R.id.btnAppUpdateBanner)
        tvFooterInfo = findViewById(R.id.tvFooterInfo)
    }

    private fun bindAccountRunner() {
        val accountTracker = gameStateTracker
        accountTracker.onQuestsChanged = {
            mainHandler.post {
                if (accountTracker === gameStateTracker && !isDestroyed && !isFinishing && questDialog.isShowing) {
                    questDialog.refresh(accountTracker.quests, prefs.isChinese)
                }
            }
        }
        autoBattleRunner = AutoBattleRunner(
            activity = this,
            scope = lifecycleScope,
            webViewProvider = { webView.takeIf { gameStateTracker === accountTracker } },
            tracker = gameStateTracker,
            ocr = stageSlotOcr,
            beforeSample = {
                if (gameStateTracker === accountTracker && questDialog.isShowing) {
                    questDialog.dismiss()
                    // Wait for the unobscured WebView to be composited before PixelCopy.
                    kotlinx.coroutines.delay(90)
                }
            }
        ) { running, message ->
            if (gameStateTracker !== accountTracker) return@AutoBattleRunner
            updateAutoRunBar(running, message)
            if (!running && message.isNotBlank()) {
                showToast(message)
            }
        }
    }

    private fun setupAccounts() {
        val button = findViewById<TextView>(R.id.btnAccounts)
        button.text = getString(R.string.manage_accounts, accounts.alias)
        button.setOnClickListener {
            if (isProxyStarting) {
                showToast("代理正在连接，请稍后再切换")
                return@setOnClickListener
            }
            accounts.show { changed ->
                button.text = getString(R.string.manage_accounts, accounts.alias)
                if (changed) {
                    cancelAutoDisconnect()
                    autoBattleRunner.stop("账号切换，已停止自动战斗")
                    updateAutoRunBar(false, "")
                    activeCookies?.flush()
                    destroyCurrentWebView()
                    rendererFailures.clear()
                    gameStateTracker.onQuestsChanged = null
                    val fresh = GameStateTracker()
                    gameStateTracker = fresh
                    bindAccountRunner()
                    lifecycleScope.launch(Dispatchers.IO) {
                        fresh.loadTableMetadata(File(filesDir, "patched-bundles"))
                    }
                    setMenuOpen(false)
                    reloadWithProxyIfNeeded(true, "切换账号")
                }
            }
        }
        findViewById<TextView>(R.id.btnLoginHelp).setOnClickListener { loginHelp.show() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndAttachWebView(urlToLoad: String) {
        destroyCurrentWebView()

        val instance = WebView(this)
        val cookies = try {
            accounts.attach(instance)
        } catch (_: RuntimeException) {
            instance.destroy()
            awaitingNavigation = false
            isPageLoading = false
            updateLoadingBanner()
            setMenuOpen(true)
            showToast("无法打开独立账号，请更新系统 WebView，或从账号管理切回默认账号")
            return
        }
        activeCookies = cookies
        val wv = instance.apply {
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
                textZoom = 100
            }

            addJavascriptInterface(KurisuteBridge(gameStateTracker, autoBattleRunner), "__KurisuteBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (request == null) return null
                    return localizationPatcher.interceptRequest(request, prefs.isChinese)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (view !== webView) return
                    if (awaitingNavigation && isProxyStarting) return
                    awaitingNavigation = false
                    loginHelp.reset()
                    super.onPageStarted(view, url, favicon)
                    isPageLoading = true
                    updateLoadingBanner()
                    if (url != null &&
                        (url.contains("accounts.dmm.co.jp") || url.contains("/my/-/login")) &&
                        prefs.isBuiltInProxyEnabled() &&
                        !proxyManager.isProxyActive() &&
                        proxyManager.hasNodes()
                    ) {
                        // Stop the unproxied login load, start Mihomo first, then reload the login URL through it
                        if (isProxyStarting) return
                        view?.stopLoading()
                        val generation = pageGeneration
                        cancelAutoDisconnect()
                        isProxyStarting = true
                        updateLoadingBanner()
                        lifecycleScope.launch {
                            try {
                                proxyManager.enableLoginProxy("检测到 DMM 登录")
                            } finally {
                                isProxyStarting = false
                                updateLoadingBanner()
                            }
                            if (generation == pageGeneration && view === webView) {
                                if (proxyManager.isProxyActive()) view?.loadUrl(url)
                                else showToast("代理未连接，请检查节点后刷新")
                            }
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (view !== webView || awaitingNavigation) return
                    super.onPageFinished(view, url)
                    isPageLoading = false
                    updateLoadingBanner()
                    cookies.flush()
                    if (view != null) loginHelp.inspect(view, url)
                    if (url != null &&
                        url.startsWith(GAME_URL) &&
                        prefs.proxyMode == "smart" &&
                        proxyManager.isProxyActive()
                    ) {
                        scheduleAutoDisconnect(PROXY_FALLBACK_DISCONNECT_MS)
                    }
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        // Fallback for older System WebViews lacking DOCUMENT_START_SCRIPT
                        val script = GameScriptBuilder.buildCombinedInjectSource(
                            fgFps = prefs.targetFps,
                            qualityTier = prefs.qualityTier, nativeQuality = nativeQuality,
                            muted = prefs.isMuted,
                            borderlessEnabled = prefs.borderlessEnabled
                        )
                        view?.evaluateJavascript(script, null)
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (view !== webView || !request.isForMainFrame) return
                    isPageLoading = false
                    updateLoadingBanner()
                    loginHelp.network(request.url.toString(), error.errorCode)
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (view === webView && request.isForMainFrame) {
                        loginHelp.http(request.url.toString(), response.statusCode)
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    handler?.cancel()
                    if (view != null && view === webView && error?.url == view.url) {
                        loginHelp.network(view.url, WebViewClient.ERROR_FAILED_SSL_HANDSHAKE)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (view == null || view !== webView) return true
                    cancelAutoDisconnect()
                    pageGeneration++
                    isProxyStarting = false
                    awaitingNavigation = false
                    activeCookies = null
                    loginHelp.reset()
                    webView = null
                    docStartScriptHandler = null
                    questDialog.dismiss()
                    webViewContainer.removeView(view)
                    view.destroy()
                    autoBattleRunner.onPageLost("渲染进程退出，已停止自动战斗，请确认进度后重启任务")
                    val now = android.os.SystemClock.elapsedRealtime()
                    while (rendererFailures.isNotEmpty() && now - rendererFailures.first > 90_000L) {
                        rendererFailures.removeFirst()
                    }
                    rendererFailures.addLast(now)
                    if (rendererFailures.size > 2) {
                        isPageLoading = false
                        updateLoadingBanner()
                        setMenuOpen(true)
                        showToast("渲染进程连续退出，已暂停恢复。请降低画质后刷新")
                    } else {
                        showToast(getString(R.string.toast_renderer_recovered))
                        val generation = pageGeneration
                        lifecycleScope.launch {
                            kotlinx.coroutines.delay(800L * rendererFailures.size)
                            if (generation == pageGeneration) reloadWithProxyIfNeeded(true, "恢复游戏")
                        }
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (instance !== webView || awaitingNavigation) return true
                    val msg = consoleMessage?.message() ?: return super.onConsoleMessage(consoleMessage)
                    if (msg.startsWith(GameScriptBuilder.PERF_CONSOLE_PREFIX)) {
                        try {
                            val json = JSONObject(msg.removePrefix(GameScriptBuilder.PERF_CONSOLE_PREFIX))
                            val fps = json.optInt("fps", -1)
                            if (fps >= 0) {
                                lastLiveFps = fps
                                runOnUiThread { updateStatusText() }
                                if (fps > 0 && prefs.proxyMode == "smart" && proxyManager.isProxyActive()) {
                                    scheduleAutoDisconnect(PROXY_FPS_DISCONNECT_DELAY_MS)
                                }
                            }
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    if (msg.startsWith(GameScriptBuilder.PROTO_CONSOLE_PREFIX)) {
                        try {
                            val json = JSONObject(msg.removePrefix(GameScriptBuilder.PROTO_CONSOLE_PREFIX))
                            val msgId = json.optInt("msgId", 0)
                            val b64 = json.optString("b64", "")
                            if (msgId > 0 && b64.isNotEmpty()) {
                                handleIncomingProto(msgId, b64)
                            }
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    if (msg == GameScriptBuilder.REGION_BLOCKED_MARKER) {
                        runOnUiThread {
                            showToast(getString(R.string.toast_region_blocked))
                        }
                        return true
                    }
                    if (::autoBattleRunner.isInitialized) {
                        autoBattleRunner.onConsoleMessage(msg)
                    }
                    if ((msg.contains("login_game_success") || msg.contains("init_game_success")) &&
                        prefs.proxyMode == "smart" && !isProxyStarting
                    ) {
                        cancelAutoDisconnect()
                        lifecycleScope.launch { proxyManager.onGameEntered() }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
        }

        cookies.apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        webView = wv
        nativeQuality = GameQuality.apply(wv, prefs.qualityTier)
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
                qualityTier = prefs.qualityTier, nativeQuality = nativeQuality,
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
        if (questDialog.isShowing) questDialog.dismiss()
        loginHelp.reset()
        activeCookies = null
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
        setupAccounts()
        menuScrim.setOnClickListener { setMenuOpen(false) }
        btnMenuClose.setOnClickListener { setMenuOpen(false) }

        btnLangZh.setOnClickListener {
            if (prefs.isChinese) return@setOnClickListener
            prefs.isChinese = true
            refreshMenuUi()
            showToast(getString(R.string.toast_lang_zh))
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "切换语言")
        }

        btnLangJp.setOnClickListener {
            if (!prefs.isChinese) return@setOnClickListener
            prefs.isChinese = false
            refreshMenuUi()
            showToast(getString(R.string.toast_lang_jp))
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "切换语言")
        }

        btnFps30.setOnClickListener { switchFps(30) }
        btnFps60.setOnClickListener { switchFps(60) }

        btnScale10.setOnClickListener { switchQuality(0, btnScale10) }
        btnScale08.setOnClickListener { switchQuality(1, btnScale08) }
        btnScale06.setOnClickListener { switchQuality(2, btnScale06) }

        btnProxyDirect.setOnClickListener {
            prefs.proxyMode = "direct"
            cancelAutoDisconnect()
            lifecycleScope.launch {
                proxyManager.switchToDirect("手动切换直连")
            }
            refreshMenuUi()
            showToast("已切换为直连模式（无需重启）")
        }

        btnProxySmart.setOnClickListener {
            prefs.proxyMode = "smart"
            refreshMenuUi()
            if (!proxyManager.hasNodes()) {
                showSubscriptionDialog()
            } else {
                lifecycleScope.launch {
                    isProxyStarting = true
                    updateLoadingBanner()
                    try {
                        proxyManager.enableLoginProxy("切换智能代理")
                    } finally {
                        isProxyStarting = false
                        updateLoadingBanner()
                    }
                    updateProxyUi(proxyManager.getStatus())
                }
                showToast("已切换为智能开启（无需重启，进游戏自动断）")
            }
        }

        btnProxyAlways.setOnClickListener {
            prefs.proxyMode = "always"
            cancelAutoDisconnect()
            refreshMenuUi()
            if (!proxyManager.hasNodes()) {
                showSubscriptionDialog()
            } else {
                lifecycleScope.launch {
                    isProxyStarting = true
                    updateLoadingBanner()
                    try {
                        proxyManager.enableLoginProxy("常驻代理")
                    } finally {
                        isProxyStarting = false
                        updateLoadingBanner()
                    }
                    updateProxyUi(proxyManager.getStatus())
                }
                showToast("已切换为一直开启（含资源加速，无需重启）")
            }
        }

        btnProxySub.setOnClickListener { showSubscriptionDialog() }
        btnProxyNodes.setOnClickListener { showNodePickerDialog() }
        tvProxyTraffic.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清零机场流量统计")
                .setMessage("确定要将累计机场流量统计清零吗？")
                .setPositiveButton("清零") { _, _ ->
                    proxyManager.resetTotalProxyBytes()
                    showToast(getString(R.string.toast_proxy_traffic_reset))
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnReload.setOnClickListener {
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "手动刷新")
        }

        btnHome.setOnClickListener {
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = true, reason = "返回主页")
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
            webView?.let { wv ->
                registerDocumentStartScript(wv)
            }
            refreshMenuUi()
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "切换去白边")
        }

        btnNetSpeedToggle.setOnClickListener {
            val next = !prefs.showNetSpeedOverlay
            prefs.showNetSpeedOverlay = next
            refreshMenuUi()
            if (next) {
                startNetSpeedSampler()
            } else {
                stopNetSpeedSampler()
            }
        }

        btnClearCache.setOnClickListener {
            val deleted = localizationPatcher.clearPatchCache()
            showToast(getString(R.string.toast_cache_cleared, deleted))
            setMenuOpen(false)
            reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "清理补丁缓存")
        }

        btnAutoBattle.setOnClickListener {
            setMenuOpen(false)
            showAutoBattleDialog()
        }

        findViewById<TextView>(R.id.btnGacha).setOnClickListener {
            setMenuOpen(false)
            lifecycleScope.launch {
                val catalog = gameStateTracker.gacha
                if (catalog.banners.isEmpty()) {
                    withContext(Dispatchers.IO) {
                        gameStateTracker.loadTableMetadata(File(filesDir, "patched-bundles"), force = true)
                    }
                }
                if (!isFinishing && !isDestroyed) showGachaDialog(catalog, prefs.isChinese)
            }
        }

        findViewById<TextView>(R.id.btnQuests).setOnClickListener {
            setMenuOpen(false)
            val tracker = gameStateTracker
            questDialog.show(tracker.quests, prefs.isChinese)
            if (!tracker.quests.snapshot(prefs.isChinese).tableReady) {
                lifecycleScope.launch(Dispatchers.IO) {
                    tracker.loadTableMetadata(File(filesDir, "patched-bundles"), force = true)
                }
            }
        }

        btnTowerHelper.setOnClickListener {
            setMenuOpen(false)
            showTowerHelperDialog()
        }

        btnAutoRunStop.setOnClickListener {
            if (::autoBattleRunner.isInitialized) {
                autoBattleRunner.stop("已手动停止自动战斗")
            }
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
        val proxyPort = proxyManager.getMixedPort()
        val dictRes = hotUpdateManager.checkDictUpdate(localProxyPort = proxyPort)
        if (dictRes.updated) {
            val count = localizationPatcher.reloadDictionaries()
            updateFooterInfo()
            showToast(getString(R.string.toast_dict_updated_startup, count))
        }
        val appRes = hotUpdateManager.checkAppUpdate(appVersionName, localProxyPort = proxyPort)
        if (appRes.hasUpdate && !appRes.latestTag.isNullOrEmpty()) {
            showNewVersionBanner(appRes.latestTag, appRes.downloadUrl ?: appRes.releaseUrl)
            showToast(getString(R.string.toast_new_apk_found, appRes.latestTag))
        }
    }

    private suspend fun runManualUpdateCheck() {
        isCheckingUpdate = true
        btnCheckUpdate.isEnabled = false
        btnCheckUpdate.text = getString(R.string.action_checking_update)
        var tempStartedMihomo = false
        try {
            var proxyPort = proxyManager.getMixedPort()
            // Auto-start user's configured Mihomo node temporarily so update checks succeed without phone VPN
            if (proxyPort == null && prefs.isBuiltInProxyEnabled() && proxyManager.hasNodes()) {
                try {
                    proxyPort = proxyManager.startMihomo()
                    tempStartedMihomo = true
                } catch (_: Exception) {
                }
            }
            val dictRes = hotUpdateManager.checkDictUpdate(localProxyPort = proxyPort)
            val appRes = hotUpdateManager.checkAppUpdate(appVersionName, localProxyPort = proxyPort)
            if (appRes.hasUpdate && !appRes.latestTag.isNullOrEmpty()) {
                showNewVersionBanner(appRes.latestTag, appRes.downloadUrl ?: appRes.releaseUrl)
            }
            when {
                dictRes.updated -> {
                    val count = localizationPatcher.reloadDictionaries()
                    updateFooterInfo()
                    showToast(getString(R.string.toast_dict_updated_reloading, count))
                    setMenuOpen(false)
                    reloadWithProxyIfNeeded(loadHomeUrl = false, reason = "词典热更重载")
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
            if (tempStartedMihomo && !proxyManager.isProxyActive()) {
                proxyManager.stopMihomo()
            }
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

    private fun reloadWithProxyIfNeeded(loadHomeUrl: Boolean = false, reason: String = "刷新页面") {
        cancelAutoDisconnect()
        autoBattleRunner.onPageLost("页面重载，已停止自动战斗，请确认进度后重启任务")
        val generation = ++pageGeneration
        awaitingNavigation = true
        lastLiveFps = 0
        lifecycleScope.launch {
            if (prefs.isBuiltInProxyEnabled() && proxyManager.hasNodes()) {
                isProxyStarting = true
                updateLoadingBanner()
                try {
                    proxyManager.enableLoginProxy(reason)
                } finally {
                    if (generation == pageGeneration) {
                        isProxyStarting = false
                        updateLoadingBanner()
                    }
                }
                if (generation != pageGeneration) return@launch
                if (prefs.isBuiltInProxyEnabled() && !proxyManager.isProxyActive()) {
                    awaitingNavigation = false
                    showToast("代理未连接，请检查节点后刷新")
                    return@launch
                }
            }
            val current = webView
            if (current == null) createAndAttachWebView(GAME_URL)
            else if (loadHomeUrl) current.loadUrl(GAME_URL)
            else current.reload()
        }
    }

    private fun switchQuality(tier: Int, button: TextView) {
        if (prefs.qualityTier == tier) return
        prefs.qualityTier = tier
        refreshMenuUi()
        webView?.let { wv ->
            nativeQuality = GameQuality.apply(wv, tier)
            registerDocumentStartScript(wv)
        }
        showToast(getString(R.string.toast_scale_set, button.text))
        setMenuOpen(false)
        reloadWithProxyIfNeeded(reason = "切换画质")
    }

    private fun refreshMenuUi() {
        applySegmentStyle(btnLangZh, prefs.isChinese)
        applySegmentStyle(btnLangJp, !prefs.isChinese)

        applySegmentStyle(btnFps30, prefs.targetFps == 30)
        applySegmentStyle(btnFps60, prefs.targetFps == 60)

        applySegmentStyle(btnScale10, prefs.qualityTier == 0)
        applySegmentStyle(btnScale08, prefs.qualityTier == 1)
        applySegmentStyle(btnScale06, prefs.qualityTier == 2)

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

        btnNetSpeedToggle.text = getString(
            if (prefs.showNetSpeedOverlay) R.string.action_speed_on else R.string.action_speed_off
        )
        tvNetSpeedBadge.visibility = if (prefs.showNetSpeedOverlay) View.VISIBLE else View.GONE

        if (::proxyManager.isInitialized) {
            updateProxyUi(proxyManager.getStatus())
        }

        updateStatusText()
        updateFooterInfo()
    }

    private fun updateProxyUi(status: MihomoProxyManager.ProxyStatus) {
        val isDirect = status.mode == "direct"
        val isSmart = status.mode == "smart"
        val isAlways = status.mode == "always"
        applySegmentStyle(btnProxyDirect, isDirect)
        applySegmentStyle(btnProxySmart, isSmart)
        applySegmentStyle(btnProxyAlways, isAlways)
        proxyControlsRow.visibility = if (!isDirect) View.VISIBLE else View.GONE

        tvProxyStatus.text = when {
            isDirect -> getString(R.string.proxy_status_direct)
            status.lastError.isNotEmpty() -> getString(R.string.proxy_status_error, status.lastError)
            !status.mihomoAvailable -> "未找到内置内核（请检查架构）"
            status.nodeCount == 0 -> getString(R.string.proxy_status_no_nodes)
            status.proxyActive && isAlways -> getString(R.string.proxy_status_always_active, status.selectedNode)
            status.proxyActive -> getString(R.string.proxy_status_active, status.selectedNode)
            status.phase == MihomoProxyManager.Phase.GAME_DIRECT -> getString(R.string.proxy_status_game_direct)
            else -> getString(R.string.proxy_status_ready, status.selectedNode, status.nodeCount)
        }

        val showTraffic = !isDirect || status.totalProxyBytes > 0L
        tvProxyTraffic.visibility = if (showTraffic) View.VISIBLE else View.GONE
        if (showTraffic) {
            tvProxyTraffic.text = getString(
                R.string.proxy_traffic_fmt,
                MihomoProxyManager.formatBytes(status.sessionProxyBytes),
                MihomoProxyManager.formatBytes(status.totalProxyBytes)
            )
        }
    }

    private var pendingDisconnectDelay = Long.MAX_VALUE
    private fun scheduleAutoDisconnect(delayMs: Long) {
        if (awaitingNavigation || isProxyStarting) return
        if (autoDisconnectScheduled && delayMs >= pendingDisconnectDelay) return
        pendingDisconnectDelay = delayMs
        mainHandler.removeCallbacks(autoDisconnectRunnable)
        autoDisconnectScheduled = true
        mainHandler.postDelayed(autoDisconnectRunnable, delayMs)
    }

    private fun cancelAutoDisconnect() {
        autoDisconnectScheduled = false
        mainHandler.removeCallbacks(autoDisconnectRunnable)
    }

    private fun showSubscriptionDialog() {
        val input = EditText(this).apply {
            hint = "粘贴机场订阅链接 (http/https)\n或直接粘贴 Clash YAML / 节点 URI"
            setText(prefs.subscriptionUrl)
            minLines = 3
            maxLines = 6
            textSize = 13f
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("配置登录代理订阅")
            .setMessage("仅用于 DMM 登录锁区验证，游戏大资源全程直连，进游戏自动断开。\n提示：WebView 内优先用 DMM 邮箱密码登录（Google 第三方登录可能被拦）。")
            .setView(input)
            .setPositiveButton("拉取 / 导入") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    showToast("请输入订阅链接或节点内容")
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    showToast("正在解析订阅…")
                    val res = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                        proxyManager.fetchSubscription(raw)
                    } else {
                        proxyManager.importRawSubscription(raw)
                    }
                    if (res.ok) {
                        if (prefs.proxyMode == "direct") {
                            prefs.proxyMode = "smart"
                        }
                        showToast("导入成功：${res.count} 个节点（日本 ${res.japanCount} 个）")
                        proxyManager.enableLoginProxy("导入订阅")
                        webView?.loadUrl(GAME_URL)
                    } else {
                        showToast(res.error.ifEmpty { "订阅导入失败" })
                    }
                }
            }
            .setNeutralButton("重新拉取") { _, _ ->
                val saved = prefs.subscriptionUrl
                if (saved.isEmpty()) {
                    showToast("尚未保存订阅链接")
                    return@setNeutralButton
                }
                lifecycleScope.launch {
                    showToast("正在重新拉取订阅…")
                    val res = proxyManager.fetchSubscription(saved)
                    if (res.ok) {
                        showToast("已刷新：${res.count} 个节点（日本 ${res.japanCount} 个）")
                        if (prefs.isBuiltInProxyEnabled()) {
                            proxyManager.enableLoginProxy("刷新订阅")
                            webView?.loadUrl(GAME_URL)
                        }
                    } else {
                        showToast(res.error.ifEmpty { "拉取失败" })
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showNodePickerDialog() {
        val nodeList = proxyManager.getDisplayNodes()
        if (nodeList.isEmpty()) {
            showSubscriptionDialog()
            return
        }
        val region = if (nodeList.any { it.isJapan }) "日本节点" else "节点（未识别到日本，显示全部）"
        val labels = nodeList.map { n ->
            val prefix = if (n.isJapan) "\uD83C\uDDEF\uD83C\uDDF5 " else ""
            "$prefix${n.name} (${n.type})"
        }.toTypedArray()
        val curIdx = nodeList.indexOfFirst { it.name == proxyManager.getSelectedNode() }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("选择$region · 共 ${nodeList.size} 个")
            .setSingleChoiceItems(labels, curIdx) { dialog, which ->
                val chosen = nodeList[which].name
                dialog.dismiss()
                lifecycleScope.launch {
                    try {
                        proxyManager.selectNode(chosen)
                        if (!proxyManager.isProxyActive()) {
                            proxyManager.enableLoginProxy("切换节点")
                        }
                        showToast("已切至：$chosen")
                        webView?.loadUrl(GAME_URL)
                    } catch (e: Exception) {
                        showToast("切换失败：${e.message}")
                    }
                }
            }
            .setPositiveButton("一键测速选最快") { _, _ ->
                lifecycleScope.launch {
                    showToast("正在并发测速 ${nodeList.size} 个节点…")
                    try {
                        val ranked = proxyManager.testAllDisplayNodes()
                        val best = ranked.firstOrNull { it.second > 0 }
                        if (best != null) {
                            proxyManager.selectNode(best.first.name)
                            if (!proxyManager.isProxyActive()) {
                                proxyManager.enableLoginProxy("测速选最快")
                            }
                            showToast("最快节点：${best.first.name} (${best.second} ms)")
                            webView?.loadUrl(GAME_URL)
                        } else {
                            showToast("所有节点均无法连通 DMM，请重新拉取订阅")
                        }
                    } catch (e: Exception) {
                        showToast("测速失败：${e.message}")
                    }
                }
            }
            .setNeutralButton(if (proxyManager.isProxyActive()) "临时断开" else "立即开启") { _, _ ->
                lifecycleScope.launch {
                    if (proxyManager.isProxyActive()) {
                        cancelAutoDisconnect()
                        proxyManager.switchToDirect("手动断开代理")
                        showToast("已切回直连")
                    } else {
                        proxyManager.enableLoginProxy("手动开启代理")
                        showToast("已开启登录代理")
                        webView?.loadUrl(GAME_URL)
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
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

    private fun updateLoadingBanner() {
        val patchLabel = lastActivePatchLabel
        val text = when {
            !patchLabel.isNullOrEmpty() -> getString(R.string.loading_patch, patchLabel)
            isProxyStarting -> getString(R.string.loading_proxy)
            isPageLoading -> getString(R.string.loading_page)
            else -> null
        }
        if (text != null) {
            loadingBanner.text = text
            if (loadingBanner.visibility != View.VISIBLE) {
                loadingBanner.alpha = 0f
                loadingBanner.visibility = View.VISIBLE
                loadingBanner.animate().alpha(1f).setDuration(160).start()
            }
        } else if (loadingBanner.visibility == View.VISIBLE) {
            loadingBanner.animate().alpha(0f).setDuration(220).withEndAction {
                loadingBanner.visibility = View.GONE
            }.start()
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

        // Layout may change after launch (immersive mode, tablet rotation or split screen).
        rootContainer.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                btnMenuToggle.animate().cancel()
                placeFabFromPrefs(edgeMarginPx)
            }
        }
        btnMenuToggle.post { placeFabFromPrefs(edgeMarginPx) }
        scheduleFabFade()
        btnMenuToggle.setOnClickListener { setMenuOpen(true) }

        btnMenuToggle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(fadeFabRunnable)
                    v.animate().cancel()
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
                        val maxX = (rootContainer.width - v.width - edgeMarginPx).coerceAtLeast(edgeMarginPx).toFloat()
                        val maxY = (rootContainer.height - v.height - edgeMarginPx).coerceAtLeast(edgeMarginPx).toFloat()
                        v.x = (startX + dx).coerceIn(edgeMarginPx.toFloat(), maxX)
                        v.y = (startY + dy).coerceIn(edgeMarginPx.toFloat(), maxY)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    placeFabFromPrefs(edgeMarginPx)
                    scheduleFabFade()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        v.performClick()
                    } else {
                        val centerX = v.x + v.width / 2f
                        val snapRight = centerX >= rootContainer.width / 2f
                        val targetX = if (snapRight) {
                            (rootContainer.width - v.width - edgeMarginPx).toFloat()
                        } else {
                            edgeMarginPx.toFloat()
                        }
                        prefs.fabOnRight = snapRight
                        adaptive.layout(snapRight)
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
        adaptive.layout(prefs.fabOnRight)
        val w = rootContainer.width
        val h = rootContainer.height
        if (btnMenuToggle.width <= 0 || btnMenuToggle.height <= 0 ||
            w < btnMenuToggle.width + 2 * edgeMarginPx || h < btnMenuToggle.height + 2 * edgeMarginPx) return
        btnMenuToggle.x = if (prefs.fabOnRight) {
            (w - btnMenuToggle.width - edgeMarginPx).toFloat()
        } else {
            edgeMarginPx.toFloat()
        }
        val maxY = (h - btnMenuToggle.height - edgeMarginPx).toFloat()
        val desiredY = h * prefs.fabYRatio.coerceIn(0.15f, 0.85f) - btnMenuToggle.height / 2f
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
                if (questDialog.isShowing) {
                    questDialog.dismiss()
                    return
                }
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

    private fun handleIncomingProto(
        msgId: Int, b64: String, tracker: GameStateTracker = gameStateTracker,
        runner: AutoBattleRunner = autoBattleRunner
    ) {
        if (!::gameStateTracker.isInitialized || b64.isEmpty()) return
        try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.isEmpty()) return
            tracker.onProtoPacket(msgId, bytes)
            if (::autoBattleRunner.isInitialized) {
                runner.onProtoEvent(msgId)
            }
        } catch (_: Throwable) {
        }
    }

    private inner class KurisuteBridge(
        private val tracker: GameStateTracker, private val runner: AutoBattleRunner
    ) {
        @JavascriptInterface
        fun onProto(msgId: Int, b64: String) {
            handleIncomingProto(msgId, b64, tracker, runner)
        }
    }

    private fun updateAutoRunBar(running: Boolean, message: String) {
        if (running) {
            tvAutoRunStatus.text = message.ifBlank { getString(R.string.auto_running_default) }
            autoRunBar.visibility = View.VISIBLE
        } else {
            autoRunBar.visibility = View.GONE
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showTowerHelperDialog() {
        lifecycleScope.launch {
            if (!gameStateTracker.isTableLoaded()) {
                val dir = File(filesDir, "patched-bundles")
                withContext(Dispatchers.IO) {
                    gameStateTracker.loadTableMetadata(dir, force = true)
                }
            }
            val payload = gameStateTracker.buildTowerAdvice(prefs.isChinese)
            if (!payload.tableLoaded) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("爬塔满星编队助手")
                    .setMessage("尚未检测到本地 table 资源包，请先启动进入一次游戏完成资源下载与汉化后再打开。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }
            if (payload.floors.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("爬塔满星编队助手")
                    .setMessage("恭喜！当前已读取到的爬塔 Boss 层已全部满星，或暂未匹配到爬塔表。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }

            val jobColors = mapOf(
                101 to "#60A5FA",
                102 to "#F87171",
                103 to "#A78BFA",
                104 to "#FB923C",
                105 to "#4ADE80",
                106 to "#38BDF8",
                107 to "#FACC15",
                108 to "#E879F9",
                109 to "#2DD4BF"
            )

            val container = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }

            val syncBanner = TextView(this@MainActivity).apply {
                val progText = if (payload.towerProgressCaptured) {
                    "爬塔进度：已同步（已通 ${payload.towerClearedCount ?: 0}/50 层）"
                } else {
                    "爬塔进度：未同步（请先在游戏内点开一次「爬塔」界面刷新进度）"
                }
                text = "自有角色 ${payload.ownedCount} 名  ·  $progText"
                setTextColor(
                    Color.parseColor(if (payload.towerProgressCaptured) "#86EFAC" else "#FCD34D")
                )
                textSize = 11f
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = makeDialogCardDrawable(
                    fillHex = if (payload.towerProgressCaptured) "#162A22" else "#2A2212",
                    strokeHex = if (payload.towerProgressCaptured) "#24543D" else "#6B4E16"
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            container.addView(syncBanner)

            val spinnerLabels = payload.floors.map { f ->
                val tag = if (f.hasJobLimit) " · 限:${f.requiredJobNames.joinToString("/")}" else ""
                "第 ${f.floor} 层 (${f.starsEarned}/${f.totalStars}★$tag)"
            }
            val spinner = Spinner(this@MainActivity).apply {
                adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    spinnerLabels
                )
            }
            container.addView(spinner)

            val scroll = ScrollView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(240)
                ).apply { topMargin = dp(8) }
            }
            val content = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            scroll.addView(content)
            container.addView(scroll)

            fun renderFloor(index: Int) {
                content.removeAllViews()
                val f = payload.floors.getOrNull(index) ?: return

                val missTitle = TextView(this@MainActivity).apply {
                    text = "未达成条件（共缺 ${f.missingConditions.size} 项）"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                    setPadding(0, dp(2), 0, dp(4))
                }
                content.addView(missTitle)

                for (c in f.missingConditions) {
                    val tv = TextView(this@MainActivity).apply {
                        text = "☆ ${c.text}"
                        setTextColor(
                            Color.parseColor(if (c.jobIds.isNotEmpty()) "#FDE047" else "#FCA5A5")
                        )
                        textSize = 12f
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        setBackgroundColor(Color.parseColor("#24EF4444"))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(4) }
                    }
                    content.addView(tv)
                }

                if (f.doneConditions.isNotEmpty()) {
                    val doneTv = TextView(this@MainActivity).apply {
                        text = "已达成：" + f.doneConditions.joinToString(" / ") { "★${it.text}" }
                        setTextColor(Color.parseColor("#64748B"))
                        textSize = 10.5f
                        setPadding(0, dp(2), 0, dp(6))
                    }
                    content.addView(doneTv)
                }

                val recHeader = TextView(this@MainActivity).apply {
                    text = if (f.hasJobLimit) {
                        "符合职业限制的自有角色（${f.recommendedChars.size} 名，按战力降序）"
                    } else {
                        "高战力推荐角色（本层无职业限制）"
                    }
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                    setPadding(0, dp(4), 0, dp(4))
                }
                content.addView(recHeader)

                if (f.recommendedChars.isEmpty()) {
                    val emptyTv = TextView(this@MainActivity).apply {
                        text = if (payload.ownedCount == 0) {
                            "请先登录进入游戏加载自有角色数据"
                        } else {
                            "当前账号暂无符合该职业的角色"
                        }
                        setTextColor(Color.parseColor("#94A3B8"))
                        textSize = 11.5f
                    }
                    content.addView(emptyTv)
                } else {
                    for (ch in f.recommendedChars) {
                        val row = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(6), dp(8), dp(6))
                            setBackgroundColor(Color.parseColor("#B01E293B"))
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(4) }
                        }
                        val left = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val nameTv = TextView(this@MainActivity).apply {
                            text = ch.name
                            setTextColor(Color.parseColor("#F8FAFC"))
                            textSize = 12f
                            maxLines = 1
                        }
                        val metaTv = TextView(this@MainActivity).apply {
                            val stars = "★".repeat(ch.rarity.coerceIn(1, 5))
                            text = "$stars  [${ch.jobName}]  Lv.${ch.level}"
                            setTextColor(Color.parseColor(jobColors[ch.jobId] ?: "#94A3B8"))
                            textSize = 10.5f
                        }
                        left.addView(nameTv)
                        left.addView(metaTv)

                        val powerTv = TextView(this@MainActivity).apply {
                            text = ch.power.toString()
                            setTextColor(Color.parseColor("#4ADE80"))
                            textSize = 12.5f
                            setPadding(dp(8), 0, 0, 0)
                        }
                        row.addView(left)
                        row.addView(powerTv)
                        content.addView(row)
                    }
                }
            }

            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    renderFloor(position)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            renderFloor(0)

            AlertDialog.Builder(this@MainActivity)
                .setTitle("爬塔满星编队助手")
                .setView(container)
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun makeDialogCardDrawable(fillHex: String = "#141B29", strokeHex: String = "#26324A"): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeDialogCard(title: String? = null): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeDialogCardDrawable()
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            if (!title.isNullOrEmpty()) {
                addView(TextView(this@MainActivity).apply {
                    text = title
                    setTextColor(Color.parseColor("#93C5FD"))
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, 0, dp(6))
                })
            }
        }
    }

    private fun showAutoBattleDialog() {
        if (autoBattleRunner.isRunning()) {
            AlertDialog.Builder(this)
                .setTitle("自动战斗（Beta）运行中")
                .setMessage(autoBattleRunner.getStatusMessage().ifBlank { "当前正在执行自动战斗任务。" })
                .setPositiveButton("停止当前任务") { _, _ ->
                    autoBattleRunner.stop("已手动停止自动战斗")
                }
                .setNegativeButton("继续运行", null)
                .show()
            return
        }

        val inv = gameStateTracker.getStaminaInventory()
        val actProg = gameStateTracker.activityProgress
        val towerCleared = gameStateTracker.towerClearedCount
        val capturedIds = gameStateTracker.getCapturedMsgIds()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(6))
        }

        // Card 1: Live Status
        val statusCard = makeDialogCard("实时状态")
        val staminaLine = if (inv.known) {
            "体力：${inv.currentStamina ?: "未知"}   ·   限时药 ${inv.limitedTotal} 个   ·   普通药 ${inv.normalSmallCount} 个"
        } else {
            "体力/药水：未同步（登录后自动读取，可先手填上限）"
        }
        statusCard.addView(TextView(this).apply {
            val lastRun = autoBattleRunner.getStatusMessage()
            text = if (lastRun.isBlank()) staminaLine else "$staminaLine\n上次停止：$lastRun"
            setTextColor(Color.parseColor(if (inv.known) "#E2E8F0" else "#FCD34D"))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(3))
        })

        val actLine = if (actProg != null) {
            "活动进度：E${actProg.actCode}  Easy ${actProg.easy.cleared}/${actProg.easy.total} · Normal ${actProg.normal.cleared}/${actProg.normal.total} · Hard ${actProg.hard.cleared}/${actProg.hard.total}"
        } else {
            "活动进度：未同步（请先点开一次活动选关界面）"
        }
        statusCard.addView(TextView(this).apply {
            text = actLine
            setTextColor(Color.parseColor(if (actProg != null) "#86EFAC" else "#FCD34D"))
            textSize = 11f
            setPadding(0, 0, 0, dp(3))
        })

        val towerLine = if (towerCleared != null) {
            "爬塔进度：已通 $towerCleared/50 层"
        } else {
            "爬塔进度：未同步（请先点开一次爬塔界面）"
        }
        statusCard.addView(TextView(this).apply {
            text = towerLine
            setTextColor(Color.parseColor(if (towerCleared != null) "#86EFAC" else "#FCD34D"))
            textSize = 11f
            setPadding(0, 0, 0, dp(4))
        })

        statusCard.addView(TextView(this).apply {
            text = if (capturedIds.isNotEmpty()) {
                "已捕获协议：${capturedIds.joinToString(", ")}"
            } else {
                "已捕获协议：等待游戏协议…"
            }
            setTextColor(Color.parseColor("#64748B"))
            textSize = 10f
        })
        container.addView(statusCard)

        // Card 2: Mode Selector
        val modeCard = makeDialogCard("选择自动模式")
        val modeLabels = listOf(
            "活动自动推关 (Easy → Normal → Hard)",
            "爬塔自动推关 (1~50 层)",
            "重复刷关 (按药水预算刷完)"
        )
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modeLabels)
        }
        modeCard.addView(modeSpinner)
        container.addView(modeCard)

        // Card 3: Stamina Potion Budget (explicit labels above both inputs)
        val potCard = makeDialogCard("自动吃体力药上限（0 = 不吃药）")
        val rowPots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val colLimited = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        colLimited.addView(TextView(this).apply {
            text = if (inv.known) "限时体力药（库存 ${inv.limitedTotal}）" else "限时体力药"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 11f
            setPadding(dp(2), 0, 0, dp(2))
        })
        val etLimited = EditText(this).apply {
            hint = "最多使用数量"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeDialogCardDrawable(fillHex = "#0B101B", strokeHex = "#334155")
        }
        colLimited.addView(etLimited)

        val colNormal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        colNormal.addView(TextView(this).apply {
            text = if (inv.known) "普通体力药（库存 ${inv.normalSmallCount}）" else "普通体力药"
            setTextColor(Color.parseColor("#BFDBFE"))
            textSize = 11f
            setPadding(dp(2), 0, 0, dp(2))
        })
        val etNormal = EditText(this).apply {
            hint = "最多使用数量"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeDialogCardDrawable(fillHex = "#0B101B", strokeHex = "#334155")
        }
        colNormal.addView(etNormal)

        rowPots.addView(colLimited)
        rowPots.addView(colNormal)
        potCard.addView(rowPots)

        val tvEstimate = TextView(this).apply {
            setTextColor(Color.parseColor("#86EFAC"))
            textSize = 11f
            setPadding(0, dp(6), 0, 0)
        }
        fun refreshEstimate() {
            val rawLim = etLimited.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val rawNor = etNormal.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val maxLim = if (inv.known) rawLim.coerceAtMost(inv.limitedTotal) else rawLim
            val maxNor = if (inv.known) rawNor.coerceAtMost(inv.normalSmallCount) else rawNor
            val est = gameStateTracker.estimateRepeatBattles(maxLim, maxNor)
            tvEstimate.text = when {
                est.estimatedBattles != null && est.stageCost != null ->
                    "预计可打 ${est.estimatedBattles} 场（单场耗 ${est.stageCost} 体 · 总可用 ${est.totalStamina} 体 = 当前 ${est.currentStamina} + 药水 ${est.potionStamina}，余 ${est.remainderStamina} 体；自然恢复体力会自动打完）"
                est.totalStamina != null ->
                    "总可用体力 ${est.totalStamina}（当前 ${est.currentStamina} + 药水 ${est.potionStamina}）· 进入关卡后自动按单场消耗算精确场次（含自然恢复）"
                else ->
                    "药水可补 ${est.potionStamina} 体力（每瓶 +30），进游戏后自动读取当前体力与关卡消耗"
            }
        }
        val potWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshEstimate() }
        }
        etLimited.addTextChangedListener(potWatcher)
        etNormal.addTextChangedListener(potWatcher)
        refreshEstimate()
        potCard.addView(tvEstimate)

        potCard.addView(TextView(this).apply {
            text = "优先消耗最快过期的限时药，自动防 999 体力溢出，绝不触碰钻石。"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10f
            setPadding(0, dp(4), 0, 0)
        })
        container.addView(potCard)

        // Card 4: Defeat Handling
        val defeatCard = makeDialogCard("战败处理")
        val cbRetry = CheckBox(this).apply {
            text = "战败后自动点击「再战」"
            isChecked = false
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
        }
        defeatCard.addView(cbRetry)

        val rowDefeatLimit = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        rowDefeatLimit.addView(TextView(this).apply {
            text = "连续战败停止上限（次）："
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
        })
        val etMaxDefeats = EditText(this).apply {
            hint = "3"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("3")
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = makeDialogCardDrawable(fillHex = "#0B101B", strokeHex = "#334155")
            layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        }
        rowDefeatLimit.addView(etMaxDefeats)
        defeatCard.addView(rowDefeatLimit)
        container.addView(defeatCard)

        val hintTv = TextView(this).apply {
            text = "请先在游戏内进入对应界面（活动选关 / 爬塔列表 / 战斗准备或结算页）再启动；运行期间底部会保留红色「停止」浮条。"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10f
            setPadding(dp(2), 0, dp(2), dp(2))
        }
        container.addView(hintTv)

        val scroll = ScrollView(this).apply { addView(container) }

        AlertDialog.Builder(this)
            .setTitle("自动战斗（Beta）")
            .setView(scroll)
            .setPositiveButton("开始运行 (Beta)") { _, _ ->
                val rawLim = etLimited.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val rawNor = etNormal.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val maxLim = if (inv.known) rawLim.coerceAtMost(inv.limitedTotal) else rawLim
                val maxNor = if (inv.known) rawNor.coerceAtMost(inv.normalSmallCount) else rawNor
                val maxDefeats = (etMaxDefeats.text?.toString()?.toIntOrNull() ?: 3).coerceAtLeast(1)
                val opts = AutoBattleRunner.RunOptions(
                    retryOnDefeat = cbRetry.isChecked,
                    maxConsecutiveDefeats = maxDefeats,
                    autoUseStamina = maxLim > 0 || maxNor > 0,
                    maxLimitedPots = maxLim,
                    maxNormalPots = maxNor
                )
                when (modeSpinner.selectedItemPosition) {
                    0 -> autoBattleRunner.startActivityPush(opts)
                    1 -> autoBattleRunner.startTowerPush(opts)
                    2 -> autoBattleRunner.startRepeatBattle(opts)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startNetSpeedSampler() {
        mainHandler.removeCallbacks(netSpeedRunnable)
        if (!prefs.showNetSpeedOverlay) {
            tvNetSpeedBadge.visibility = View.GONE
            return
        }
        tvNetSpeedBadge.visibility = View.VISIBLE
        lastRxBytes = -1L
        lastTxBytes = -1L
        lastSpeedSampleMs = 0L
        mainHandler.post(netSpeedRunnable)
    }

    private fun stopNetSpeedSampler() {
        mainHandler.removeCallbacks(netSpeedRunnable)
    }

    private fun sampleAndRenderNetSpeed() {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        val now = System.currentTimeMillis()
        if (rx < 0L || tx < 0L) {
            tvNetSpeedBadge.text = "↓ --"
            return
        }
        if (lastRxBytes >= 0L && lastTxBytes >= 0L && lastSpeedSampleMs > 0L) {
            val dtMs = (now - lastSpeedSampleMs).coerceAtLeast(1L)
            val downBps = ((rx - lastRxBytes).coerceAtLeast(0L) * 1000L) / dtMs
            val upBps = ((tx - lastTxBytes).coerceAtLeast(0L) * 1000L) / dtMs
            tvNetSpeedBadge.text = if (upBps >= 1024L) {
                "↓ ${MihomoProxyManager.formatSpeed(downBps)}  ↑ ${MihomoProxyManager.formatSpeed(upBps)}"
            } else {
                "↓ ${MihomoProxyManager.formatSpeed(downBps)}"
            }
        } else {
            tvNetSpeedBadge.text = "↓ 0 B/s"
        }
        lastRxBytes = rx
        lastTxBytes = tx
        lastSpeedSampleMs = now
    }

    override fun onPause() {
        super.onPause()
        stopNetSpeedSampler()
        activeCookies?.flush()
        webView?.evaluateJavascript(
            "window.__kurisuteBroadcast && window.__kurisuteBroadcast({__kurisute:true,type:'bg',isBackground:true});",
            null
        )
    }

    override fun onResume() {
        super.onResume()
        if (prefs.showNetSpeedOverlay) {
            startNetSpeedSampler()
        }
        webView?.evaluateJavascript(
            "window.__kurisuteBroadcast && window.__kurisuteBroadcast({__kurisute:true,type:'bg',isBackground:false});",
            null
        )
    }

    override fun onDestroy() {
        if (::gameStateTracker.isInitialized) gameStateTracker.onQuestsChanged = null
        if (::autoBattleRunner.isInitialized) {
            autoBattleRunner.stop("应用退出")
        }
        if (::stageSlotOcr.isInitialized) {
            stageSlotOcr.close()
        }
        stopNetSpeedSampler()
        cancelAutoDisconnect()
        mainHandler.removeCallbacks(fadeFabRunnable)
        if (::proxyManager.isInitialized) {
            proxyManager.dispose()
        }
        destroyCurrentWebView()
        super.onDestroy()
    }
}
