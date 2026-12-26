package com.kurisute.launcher.proxy

import android.content.Context
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.kurisute.launcher.LauncherPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Manages the built-in Mihomo (Clash.Meta) native binary (libmihomo.so in nativeLibraryDir)
 * and AndroidX WebView ProxyController for login-only Japan proxy routing.
 *
 * Strictly follows reference/PROXY_PITFALLS.md:
 * - Multi-UA polling & real node parse validation on subscription fetch
 * - Dynamic free loopback ports (never hardcodes 7890 / 9090)
 * - Game static asset bypass in BOTH Mihomo rules and ProxyController bypass rules
 * - DELETE /connections on node switch to kill stale keep-alive sockets
 * - DMM favicon delay test (never Google)
 * - Auto-disconnect & process termination once inside game
 * - Privacy redline: NEVER logs full subscription URLs or node credentials
 */
class MihomoProxyManager(
    private val context: Context,
    private val prefs: LauncherPrefs,
    private val onStatusChange: (ProxyStatus) -> Unit
) {

    enum class Phase { DIRECT, LOGIN_PROXY, ALWAYS_PROXY, GAME_DIRECT }

    data class ProxyStatus(
        val mode: String,
        val phase: Phase,
        val proxyActive: Boolean,
        val mihomoAvailable: Boolean,
        val mihomoRunning: Boolean,
        val mixedPort: Int?,
        val selectedNode: String,
        val nodeCount: Int,
        val japanCount: Int,
        val sessionProxyBytes: Long,
        val totalProxyBytes: Long,
        val lastError: String
    )

    data class FetchResult(
        val ok: Boolean,
        val count: Int = 0,
        val japanCount: Int = 0,
        val selectedNode: String = "",
        val error: String = ""
    )

    companion object {
        private const val TAG = "MihomoProxy"
        private const val DMM_DELAY_URL = "https://www.dmm.co.jp/favicon.ico"
        private const val JSON_MEDIA = "application/json; charset=utf-8"

        private val SUB_UA_LIST = listOf(
            "mihomo/1.19.36" to "Mihomo",
            "FlClash" to "FlClash",
            "clash.meta" to "ClashMeta",
            "ClashforWindows/0.20.39" to "ClashFW",
            "v2rayN/6.60" to "v2rayN",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36" to "Chrome"
        )

        private val SMART_BYPASS_RULES = listOf(
            "d1yl2keu90rg3.cloudfront.net",
            "games.mofushippo.com",
            "*.mofushippo.com",
            "localhost",
            "127.0.0.1",
            "<local>"
        )

        private val ALWAYS_BYPASS_RULES = listOf(
            "localhost",
            "127.0.0.1",
            "<local>"
        )

        fun formatBytes(bytes: Long): String {
            val b = bytes.coerceAtLeast(0L)
            return when {
                b < 1024L -> "$b B"
                b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
                b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            }
        }

        fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"
    }

    private val mihomoDir = File(context.filesDir, "mihomo")
    private val cachedProxiesFile = File(mihomoDir, "cached_proxies.yaml")
    private val configFile = File(mihomoDir, "config.yaml")
    private val mihomoExe = File(context.applicationInfo.nativeLibraryDir, "libmihomo.so")

    private val mainExecutor = Executor { runnable ->
        android.os.Handler(android.os.Looper.getMainLooper()).post(runnable)
    }

    private val subClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private val stateLock = Any()

    @Volatile
    private var rawProxies: List<Map<String, Any?>> = emptyList()

    @Volatile
    private var nodes: List<ProxyNodeSummary> = emptyList()

    @Volatile
    private var mihomoProc: Process? = null

    @Volatile
    private var mixedPort: Int? = null

    @Volatile
    private var controllerPort: Int? = null

    @Volatile
    private var phase: Phase = Phase.DIRECT

    @Volatile
    private var proxyActive: Boolean = false

    @Volatile
    private var lastError: String = ""

    private val trafficLock = Any()

    @Volatile
    private var sessionProxyBytes: Long = 0L
    private var sessionDirectBytes: Long = 0L
    private var lastPersistedSessionBytes: Long = 0L
    private val directConnBytes = HashMap<String, Long>()

    @Volatile
    private var trafficPollThread: Thread? = null

    init {
        loadCachedProxies()
    }

    private fun loadCachedProxies() {
        if (!cachedProxiesFile.exists()) return
        try {
            val raw = cachedProxiesFile.readText(Charsets.UTF_8)
            val list = SubscriptionParser.loadCachedProxiesYaml(raw)
            if (list.isNotEmpty()) {
                rawProxies = list
                nodes = list.map { p ->
                    val name = p["name"]?.toString().orEmpty()
                    val portVal = (p["port"] as? Number)?.toInt() ?: p["port"]?.toString()?.toIntOrNull() ?: 0
                    ProxyNodeSummary(
                        name = name,
                        type = p["type"]?.toString().orEmpty(),
                        server = p["server"]?.toString().orEmpty(),
                        port = portVal,
                        isJapan = SubscriptionParser.isJapanNode(name)
                    )
                }
                Log.i(TAG, "Loaded cached nodes: total=${nodes.size}, jp=${nodes.count { it.isJapan }}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load cached proxies", e)
        }
    }

    fun isMihomoAvailable(): Boolean = mihomoExe.exists()

    fun isMihomoRunning(): Boolean = mihomoProc?.isAlive == true

    fun getMixedPort(): Int? = if (mihomoProc?.isAlive == true) mixedPort else null

    fun hasNodes(): Boolean = nodes.isNotEmpty()

    fun getNodes(): List<ProxyNodeSummary> = nodes

    /**
     * Returns Japan nodes only (since DMM only needs a Japan IP for login).
     * Falls back to all nodes only if 0 nodes match the Japan regex (e.g., unnamed custom VPS).
     */
    fun getDisplayNodes(): List<ProxyNodeSummary> {
        val jp = nodes.filter { it.isJapan }
        return if (jp.isNotEmpty()) jp else nodes
    }

    fun isProxyActive(): Boolean = proxyActive

    fun getSelectedNode(): String = prefs.selectedProxyNode

    fun getStatus(): ProxyStatus = ProxyStatus(
        mode = prefs.proxyMode,
        phase = phase,
        proxyActive = proxyActive,
        mihomoAvailable = isMihomoAvailable(),
        mihomoRunning = mihomoProc?.isAlive == true,
        mixedPort = mixedPort,
        selectedNode = prefs.selectedProxyNode,
        nodeCount = nodes.size,
        japanCount = nodes.count { it.isJapan },
        sessionProxyBytes = sessionProxyBytes,
        totalProxyBytes = prefs.totalProxyBytes,
        lastError = lastError
    )

    fun resetTotalProxyBytes() {
        synchronized(trafficLock) {
            prefs.totalProxyBytes = 0L
            sessionProxyBytes = 0L
            lastPersistedSessionBytes = 0L
        }
        emit()
    }

    private fun resetSessionTrafficCounters() {
        synchronized(trafficLock) {
            sessionProxyBytes = 0L
            sessionDirectBytes = 0L
            lastPersistedSessionBytes = 0L
            directConnBytes.clear()
        }
    }

    private fun pollTrafficOnce(ctrlPort: Int) {
        try {
            val raw = apiRequest(ctrlPort, "GET", "/connections")
            val json = JSONObject(raw)
            val totalAll = (json.optLong("downloadTotal", 0L) + json.optLong("uploadTotal", 0L)).coerceAtLeast(0L)
            val conns = json.optJSONArray("connections")
            synchronized(trafficLock) {
                if (conns != null) {
                    val activeDirectIds = HashSet<String>()
                    for (i in 0 until conns.length()) {
                        val c = conns.optJSONObject(i) ?: continue
                        val chains = c.optJSONArray("chains") ?: continue
                        var isDirect = false
                        for (j in 0 until chains.length()) {
                            if (chains.optString(j) == "DIRECT") {
                                isDirect = true
                                break
                            }
                        }
                        if (!isDirect) continue
                        val id = c.optString("id", "")
                        if (id.isEmpty()) continue
                        activeDirectIds.add(id)
                        val cur = c.optLong("download", 0L) + c.optLong("upload", 0L)
                        val prev = directConnBytes[id] ?: 0L
                        if (cur > prev) {
                            sessionDirectBytes += (cur - prev)
                            directConnBytes[id] = cur
                        }
                    }
                    directConnBytes.keys.retainAll(activeDirectIds)
                }
                val proxyTotal = (totalAll - sessionDirectBytes).coerceAtLeast(sessionProxyBytes)
                val delta = (proxyTotal - lastPersistedSessionBytes).coerceAtLeast(0L)
                if (delta > 0L) {
                    prefs.totalProxyBytes += delta
                    lastPersistedSessionBytes = proxyTotal
                    sessionProxyBytes = proxyTotal
                }
            }
            emit()
        } catch (_: Exception) {
        }
    }

    private fun startTrafficPoller(proc: Process, ctrlPort: Int) {
        trafficPollThread?.interrupt()
        val t = Thread({
            try {
                while (!Thread.currentThread().isInterrupted && proc.isAlive && controllerPort == ctrlPort) {
                    pollTrafficOnce(ctrlPort)
                    Thread.sleep(2000L)
                }
            } catch (_: InterruptedException) {
            }
        }, "mihomo-traffic-poll").apply {
            isDaemon = true
            start()
        }
        trafficPollThread = t
    }

    private fun emit() {
        onStatusChange(getStatus())
    }

    private fun findFreePort(startPort: Int): Int {
        val loopback = InetAddress.getByName("127.0.0.1")
        for (port in startPort..65000) {
            try {
                ServerSocket(port, 1, loopback).use { return it.localPort }
            } catch (_: Exception) {
                // Port occupied, try next
            }
        }
        throw IllegalStateException("找不到可用本地端口")
    }

    private suspend fun applyParsedSubscription(parsed: ParsedSubscription, sourceUrl: String?): FetchResult {
        mihomoDir.mkdirs()
        val tmp = File(mihomoDir, "cached_proxies.yaml.tmp")
        tmp.writeText(SubscriptionParser.dumpYaml(parsed.rawProxies), Charsets.UTF_8)
        if (cachedProxiesFile.exists()) cachedProxiesFile.delete()
        if (!tmp.renameTo(cachedProxiesFile)) {
            tmp.copyTo(cachedProxiesFile, overwrite = true)
            tmp.delete()
        }

        rawProxies = parsed.rawProxies
        nodes = parsed.nodes

        val previous = parsed.nodes.find { it.name == prefs.selectedProxyNode }
        val selected = (previous?.takeIf { it.isJapan } ?: parsed.nodes.firstOrNull { it.isJapan }
            ?: previous ?: parsed.nodes.first()).name
        prefs.selectedProxyNode = selected
        if (sourceUrl != null) {
            prefs.subscriptionUrl = sourceUrl
        }
        lastError = ""

        val jpCount = parsed.nodes.count { it.isJapan }
        Log.i(TAG, "Subscription parsed: total=${parsed.nodes.size}, jp=$jpCount")

        if (mihomoProc?.isAlive == true) {
            startMihomo()
        }
        emit()
        return FetchResult(
            ok = true,
            count = parsed.nodes.size,
            japanCount = jpCount,
            selectedNode = selected
        )
    }

    suspend fun importRawSubscription(rawText: String): FetchResult = withContext(Dispatchers.IO) {
        try {
            applyParsedSubscription(SubscriptionParser.parseSubscriptionContent(rawText), null)
        } catch (e: Exception) {
            val msg = e.message ?: "节点解析失败"
            lastError = msg
            Log.e(TAG, "Import raw subscription failed", e)
            emit()
            FetchResult(ok = false, error = msg)
        }
    }

    suspend fun fetchSubscription(url: String): FetchResult = withContext(Dispatchers.IO) {
        val targetUrl = url.trim()
        if (!targetUrl.startsWith("http://", ignoreCase = true) &&
            !targetUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext FetchResult(ok = false, error = "请输入有效的 http:// 或 https:// 订阅链接")
        }

        // Privacy redline: never log full subscription URL
        Log.i(TAG, "Fetching subscription with multi-UA polling…")
        var lastErr = ""
        var best: ParsedSubscription? = null
        val deadline = android.os.SystemClock.elapsedRealtime() + 30000L
        for ((ua, label) in SUB_UA_LIST) {
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "*/*")
                    .build()
                val call = subClient.newCall(req)
                call.timeout().timeout(minOf(remaining, if (best == null) 12000L else 4000L), TimeUnit.MILLISECONDS)
                val response = call.execute()
                if (response.code == 429) {
                    response.close()
                    lastErr = "请求过于频繁，请稍后再试"
                    break
                }
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        lastErr = "$label: HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) {
                        lastErr = "$label: 空响应"
                        return@use
                    }
                    try {
                        val candidate = SubscriptionParser.parseSubscriptionContent(body)
                        val jp = candidate.nodes.count { it.isJapan }
                        Log.i(TAG, "$label: total=" + candidate.nodes.size + ", jp=$jp")
                        if (jp > 0 || candidate.nodes.size > (best?.nodes?.size ?: 0)) best = candidate
                    } catch (_: IllegalArgumentException) {
                        lastErr = "$label: 未识别到有效节点"
                    }
                }
                if (best?.nodes?.any { it.isJapan } == true) break
            } catch (e: java.io.IOException) {
                lastErr = "$label: " + e.javaClass.simpleName
            } catch (_: IllegalArgumentException) {
                lastErr = "订阅地址格式错误"
                break
            }
        }

        best?.let { chosen ->
            if (targetUrl == prefs.subscriptionUrl && nodes.any { it.isJapan } && chosen.nodes.none { it.isJapan }) {
                return@withContext FetchResult(ok = false, error = "本次未识别到日本节点，已保留原订阅节点")
            }
            return@withContext try {
                applyParsedSubscription(chosen, targetUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                FetchResult(ok = false, error = "保存订阅或更新代理失败")
            }
        }

        val finalMsg = "订阅拉取失败（$lastErr）。可尝试直接粘贴 Clash YAML / 节点链接导入。"
        lastError = finalMsg
        Log.w(TAG, "Subscription fetch failed: $lastErr")
        emit()
        FetchResult(ok = false, error = finalMsg)
    }

    private fun apiRequest(port: Int, method: String, path: String, jsonBody: String? = null): String {
        val builder = Request.Builder().url("http://127.0.0.1:$port$path")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "PUT" -> builder.put((jsonBody ?: "{}").toRequestBody(JSON_MEDIA.toMediaType()))
        }
        apiClient.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Mihomo API HTTP ${resp.code}: $text")
            }
            return text
        }
    }

    suspend fun startMihomo(): Int = withContext(Dispatchers.IO) {
        if (!mihomoExe.exists()) {
            throw IllegalStateException("未找到内置代理内核 libmihomo.so")
        }
        val currentProxies = rawProxies
        if (currentProxies.isEmpty()) {
            throw IllegalStateException("尚未配置订阅节点")
        }

        stopMihomo()
        mihomoDir.mkdirs()

        val localMixed = findFreePort(17890)
        val localCtrl = findFreePort(19090)

        val names = currentProxies.mapNotNull { it["name"]?.toString() }
        val initialNode = prefs.selectedProxyNode.takeIf { it in names } ?: names.first()

        val cfg = linkedMapOf<String, Any?>(
            "mixed-port" to localMixed,
            "allow-lan" to false,
            "bind-address" to "127.0.0.1",
            "mode" to "rule",
            "log-level" to "warning",
            "external-controller" to "127.0.0.1:$localCtrl",
            "unified-delay" to true,
            "tcp-concurrent" to true,
            "proxies" to currentProxies,
            "proxy-groups" to listOf(
                linkedMapOf(
                    "name" to "DMM",
                    "type" to "select",
                    "proxies" to names
                )
            ),
            // Route everything sent into Mihomo via the selected Japan node.
            // Smart mode keeps large WebView game assets direct via ProxyController bypass rules;
            // Always mode routes everything (including CloudFront / one-time bundles) through Mihomo.
            "rules" to listOf("MATCH,DMM")
        )
        configFile.writeText(SubscriptionParser.dumpYaml(cfg), Charsets.UTF_8)

        Log.i(TAG, "Starting Mihomo mixed=$localMixed ctrl=$localCtrl node=$initialNode")
        val pb = ProcessBuilder(
            mihomoExe.absolutePath,
            "-d", mihomoDir.absolutePath,
            "-f", configFile.absolutePath
        ).redirectErrorStream(true)

        val proc = pb.start()
        resetSessionTrafficCounters()
        synchronized(stateLock) {
            mihomoProc = proc
            mixedPort = localMixed
            controllerPort = localCtrl
        }

        // Drain combined stdout/stderr on a daemon thread so the subprocess never blocks on a full pipe
        Thread({
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    for (line in seq) {
                        val s = line.trim()
                        if (s.isNotEmpty() && (s.contains("err", true) || s.contains("fatal", true) || s.contains("warn", true))) {
                            Log.w("mihomo", s.take(180))
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "mihomo-log-drain").apply {
            isDaemon = true
            start()
        }

        // Poll /version up to 6 seconds instead of blind sleep
        val deadline = System.currentTimeMillis() + 6000L
        var ready = false
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) break
            try {
                apiRequest(localCtrl, "GET", "/version")
                ready = true
                break
            } catch (_: Exception) {
                delay(200L)
            }
        }

        if (!ready) {
            stopMihomo()
            throw IllegalStateException("内置代理内核启动超时，请检查节点配置")
        }

        selectNode(initialNode)
        startTrafficPoller(proc, localCtrl)
        lastError = ""
        emit()
        localMixed
    }

    suspend fun stopMihomo() = withContext(Dispatchers.IO) {
        val proc: Process?
        val ctrl: Int?
        synchronized(stateLock) {
            proc = mihomoProc
            ctrl = controllerPort
            mihomoProc = null
            mixedPort = null
            controllerPort = null
        }
        trafficPollThread?.interrupt()
        trafficPollThread = null
        if (proc != null) {
            // Capture final tail bytes before terminating Mihomo
            if (ctrl != null && proc.isAlive) {
                pollTrafficOnce(ctrl)
            }
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
            Log.i(TAG, "Mihomo process stopped")
        }
        emit()
    }

    suspend fun selectNode(nodeName: String) = withContext(Dispatchers.IO) {
        prefs.selectedProxyNode = nodeName
        val ctrl = controllerPort
        if (mihomoProc?.isAlive == true && ctrl != null) {
            try {
                val payload = JSONObject().put("name", nodeName).toString()
                apiRequest(ctrl, "PUT", "/proxies/DMM", payload)
                // Flush stale keep-alive sockets so DMM immediately switches to the new node
                try {
                    apiRequest(ctrl, "DELETE", "/connections")
                } catch (_: Exception) {
                }
                Log.i(TAG, "Switched node -> $nodeName (connections flushed)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch node $nodeName", e)
                throw e
            }
        }
        emit()
    }

    suspend fun testNodeDelay(nodeName: String): Int = withContext(Dispatchers.IO) {
        if (mihomoProc?.isAlive != true || controllerPort == null) {
            startMihomo()
        }
        val ctrl = controllerPort ?: return@withContext -1
        return@withContext try {
            val encodedNode = URLEncoder.encode(nodeName, Charsets.UTF_8.name()).replace("+", "%20")
            val encodedUrl = URLEncoder.encode(DMM_DELAY_URL, Charsets.UTF_8.name())
            val res = apiRequest(ctrl, "GET", "/proxies/$encodedNode/delay?timeout=5000&url=$encodedUrl")
            val delayMs = JSONObject(res).optInt("delay", -1)
            Log.i(TAG, "Delay test $nodeName -> ${delayMs}ms")
            delayMs
        } catch (e: Exception) {
            Log.w(TAG, "Delay test failed for $nodeName: ${e.message}")
            -1
        }
    }

    /**
     * Concurrently tests all display (Japan) nodes against DMM favicon with concurrency 4.
     * Reachable nodes (delay > 0) are returned first sorted ascending by delay.
     */
    suspend fun testAllDisplayNodes(): List<Pair<ProxyNodeSummary, Int>> = withContext(Dispatchers.IO) {
        if (mihomoProc?.isAlive != true || controllerPort == null) {
            startMihomo()
        }
        val ctrl = controllerPort ?: return@withContext emptyList()
        val targets = getDisplayNodes()
        if (targets.isEmpty()) return@withContext emptyList()
        val encodedUrl = URLEncoder.encode(DMM_DELAY_URL, Charsets.UTF_8.name())
        val sem = Semaphore(4)
        val results = coroutineScope {
            targets.map { node ->
                async {
                    sem.withPermit {
                        val ms = try {
                            val encodedNode = URLEncoder.encode(node.name, Charsets.UTF_8.name()).replace("+", "%20")
                            val res = apiRequest(ctrl, "GET", "/proxies/$encodedNode/delay?timeout=5000&url=$encodedUrl")
                            JSONObject(res).optInt("delay", -1)
                        } catch (_: Exception) {
                            -1
                        }
                        node to ms
                    }
                }
            }.awaitAll()
        }
        results.sortedWith(compareBy({ if (it.second > 0) 0 else 1 }, { if (it.second > 0) it.second else Int.MAX_VALUE }))
    }

    private val proxySwitch = Mutex()

    private suspend fun awaitOverride(apply: (Runnable) -> Unit) {
        withContext(Dispatchers.Main) {
            val done = kotlinx.coroutines.CompletableDeferred<Unit>()
            apply(Runnable { done.complete(Unit) })
            check(kotlinx.coroutines.withTimeoutOrNull(10_000L) { done.await() } != null) {
                "WebView 代理设置超时"
            }
        }
    }

    suspend fun enableLoginProxy(reason: String = "登录阶段") = proxySwitch.withLock {
        applyLoginProxy(reason)
    }

    private suspend fun applyLoginProxy(reason: String) = withContext(Dispatchers.IO) {
        lastError = ""
        if (!prefs.isBuiltInProxyEnabled()) {
            clearLoginProxy("当前为直连模式")
            return@withContext
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            lastError = "当前系统 WebView 不支持 ProxyController"
            clearLoginProxy(lastError)
            return@withContext
        }
        if (!hasNodes()) {
            lastError = "尚未配置订阅节点，暂用直连"
            clearLoginProxy(lastError)
            return@withContext
        }

        try {
            val port = if (mihomoProc?.isAlive == true && mixedPort != null) {
                mixedPort!!
            } else {
                startMihomo()
            }
            val bypassRules = if (prefs.proxyMode == "always") ALWAYS_BYPASS_RULES else SMART_BYPASS_RULES
            val configBuilder = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$port")
            for (rule in bypassRules) {
                configBuilder.addBypassRule(rule)
            }
            val proxyConfig = configBuilder.build()
            awaitOverride { ProxyController.getInstance().setProxyOverride(proxyConfig, mainExecutor, it) }
            Log.i(TAG, "ProxyController applied ($reason)")
            proxyActive = true
            phase = if (prefs.proxyMode == "always") Phase.ALWAYS_PROXY else Phase.LOGIN_PROXY
            emit()
        } catch (e: Exception) {
            lastError = e.message ?: "启动代理失败"
            Log.e(TAG, "enableLoginProxy failed", e)
            clearLoginProxy("代理启动失败，回退直连")
        }
    }

    suspend fun switchToDirect(reason: String = "已进入游戏") = proxySwitch.withLock {
        clearLoginProxy(reason)
    }

    private suspend fun clearLoginProxy(reason: String) = withContext(Dispatchers.IO) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            try {
                awaitOverride { ProxyController.getInstance().clearProxyOverride(mainExecutor, it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "WebView 未确认切换直连"
                emit()
                return@withContext
            }
        }
        proxyActive = false
        phase = if (reason.contains("游戏")) Phase.GAME_DIRECT else Phase.DIRECT
        stopMihomo()
        Log.i(TAG, "Switched to DIRECT ($reason)")
        emit()
    }

    suspend fun onGameEntered() = proxySwitch.withLock {
        if (prefs.proxyMode == "smart" && proxyActive) {
            clearLoginProxy("已进入游戏，自动切直连")
        }
    }

    suspend fun onDmmAuthDetected() {
        if (prefs.isBuiltInProxyEnabled() && !proxyActive && hasNodes()) {
            enableLoginProxy("检测到 DMM 登录/鉴权")
        }
    }

    fun dispose() {
        val proc: Process?
        synchronized(stateLock) {
            proc = mihomoProc
            mihomoProc = null
            mixedPort = null
            controllerPort = null
        }
        trafficPollThread?.interrupt()
        trafficPollThread = null
        try {
            proc?.destroyForcibly()
        } catch (_: Exception) {
        }
        proxyActive = false
        phase = Phase.DIRECT
    }
}
