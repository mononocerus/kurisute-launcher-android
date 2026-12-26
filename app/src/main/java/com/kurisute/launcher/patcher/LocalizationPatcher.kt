package com.kurisute.launcher.patcher

import android.content.Context
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Intercepts CloudFront YooAsset bundles inside WebViewClient.shouldInterceptRequest,
 * applies binary localization patches (scene / font / table), caches them on disk,
 * and returns mode-distinct ETags/Last-Modified with full CORS headers so UnityCache
 * invalidates cleanly when switching between Simplified Chinese and Japanese original.
 */
class LocalizationPatcher(
    private val context: Context,
    private val hotUpdateManager: HotUpdateManager,
    private val proxyPortProvider: () -> Int? = { null },
    private val onTableReady: (() -> Unit)? = null,
    private val onStatusChanged: (readyCount: Int, activePatchLabel: String?) -> Unit
) {

    companion object {
        private const val TAG = "LocalizationPatcher"
        const val R18_RES_BASE = "https://d1yl2keu90rg3.cloudfront.net/r18/resources/"
        private const val PATCH_REV = "v2"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        private const val TS_SC = 1798000011000L
        private const val TS_ORIG = 1798000004000L

        private val VERSION_REGEX = Regex("^[\\w.-]{1,64}$")
        private val BUNDLE_FILE_REGEX = Regex("^([0-9a-f]{32})\\.bundle$")
        private val MANIFEST_FILE_REGEX = Regex("^DefaultPackage_[\\w.-]{1,64}\\.bytes$")
    }

    private val cacheDir: File = File(context.filesDir, "patched-bundles").apply { mkdirs() }
    private val manifestCacheFile: File = File(cacheDir, "manifest-hashes.json")

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    private val hashLock = Any()
    private val hashes = HashMap<String, String>()
    private val hashToKind = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<File>>()
    private val activeKinds = ConcurrentHashMap.newKeySet<String>()
    private val activeProgress = ConcurrentHashMap<String, String>()

    @Volatile
    private var effectiveDicts: HotUpdateManager.EffectiveDictionaries =
        hotUpdateManager.loadEffectiveDictionaries()

    init {
        Log.i(
            TAG,
            "Init dicts fp=${effectiveDicts.fingerprint} " +
                "(missing=${effectiveDicts.missingDict.size}, overrides=${effectiveDicts.overrides.size})"
        )
        loadCachedHashes()
        // Reclaim stale bundles from older PATCH_REV or older dictionary fingerprints right away
        cleanupStaleBundles(currentActiveHashes())
    }

    private fun currentActiveHashes(): Set<String> = synchronized(hashLock) { hashes.values.toSet() }

    private fun currentActivePatchLabel(): String? {
        if (activeKinds.isEmpty()) return null
        return activeKinds.sorted().joinToString(" + ") { k -> activeProgress[k] ?: k }
    }

    private fun notifyStatus() {
        onStatusChanged(getReadyCount(), currentActivePatchLabel())
    }

    fun getDictEntryCount(): Int = effectiveDicts.missingDict.size

    fun reloadDictionaries(): Int {
        effectiveDicts = hotUpdateManager.loadEffectiveDictionaries()
        cleanupStaleBundles(currentActiveHashes())
        Log.i(
            TAG,
            "Reloaded dicts fp=${effectiveDicts.fingerprint} " +
                "(missing=${effectiveDicts.missingDict.size}, overrides=${effectiveDicts.overrides.size})"
        )
        return effectiveDicts.missingDict.size
    }

    /** Deletes cached patched/raw bundles while preserving manifest hashes and DMM login cookies. */
    fun clearPatchCache(): Int {
        var deleted = 0
        try {
            val files = cacheDir.listFiles() ?: return 0
            for (f in files) {
                if (f.name.endsWith(".bundle") || f.name.endsWith(".tmp")) {
                    if (f.delete()) deleted++
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "clearPatchCache failed: ${e.message}", e)
        }
        Log.i(TAG, "Cleared $deleted cached bundle files")
        return deleted
    }

    private fun loadCachedHashes() {
        try {
            if (!manifestCacheFile.exists()) return
            val json = JSONObject(manifestCacheFile.readText(Charsets.UTF_8))
            val map = HashMap<String, String>()
            for (kind in BundlePatchers.TARGET_BUNDLES.keys) {
                val h = json.optString(kind, "")
                if (h.length == 32) map[kind] = h
            }
            if (map.isNotEmpty()) {
                updateHashes(map)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read cached manifest hashes", e)
        }
    }

    private fun updateHashes(found: Map<String, String>) {
        var changed = false
        val validHashes = HashSet<String>()
        synchronized(hashLock) {
            for ((kind, hash) in found) {
                if (kind in BundlePatchers.TARGET_BUNDLES && hash.length == 32) {
                    if (hashes[kind] != hash) {
                        hashes[kind] = hash
                        changed = true
                    }
                }
            }
            hashToKind.clear()
            for ((kind, hash) in hashes) {
                hashToKind[hash] = kind
                validHashes.add(hash)
            }
            if (changed) {
                try {
                    val json = JSONObject()
                    for ((k, v) in hashes) json.put(k, v)
                    val tmp = File(cacheDir, "manifest-hashes.json.tmp")
                    tmp.writeText(json.toString(), Charsets.UTF_8)
                    tmp.renameTo(manifestCacheFile)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save manifest hashes", e)
                }
            }
        }
        if (changed) {
            cleanupStaleBundles(validHashes)
            Log.i(TAG, "Manifest hashes updated: $found")
        }
        notifyStatus()
    }

    private fun cleanupStaleBundles(activeHashes: Set<String>) {
        val fp = effectiveDicts.fingerprint
        try {
            val files = cacheDir.listFiles() ?: return
            for (f in files) {
                val name = f.name
                if (!name.endsWith(".bundle")) continue
                if (activeHashes.isNotEmpty() && activeHashes.none { h -> name.contains(h) }) {
                    f.delete()
                    continue
                }
                if (!name.startsWith("raw-")) {
                    val isCurrent = name.endsWith("-font-$PATCH_REV.bundle") ||
                        name.endsWith("-scene-sc-$PATCH_REV.bundle") ||
                        name.endsWith("-table-sc-$PATCH_REV-$fp.bundle")
                    if (!isCurrent) {
                        f.delete()
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun getReadyCount(): Int = synchronized(hashLock) { hashes.size }

    suspend fun refreshManifest() = withContext(Dispatchers.IO) {
        try {
            val verBytes = fetchUrlBytes(R18_RES_BASE + "DefaultPackage.version")
            val version = String(verBytes, Charsets.UTF_8).trim()
            if (!VERSION_REGEX.matches(version)) return@withContext
            val manBytes = fetchUrlBytes(R18_RES_BASE + "DefaultPackage_$version.bytes")
            val found = BundlePatchers.parseManifestHashes(manBytes)
            if (found.isNotEmpty()) {
                updateHashes(found)
            }
            Log.i(TAG, "Manifest refreshed ver=$version found=${found.keys}")
        } catch (e: Exception) {
            Log.e(TAG, "Manifest refresh skipped", e)
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

    private fun clientForCurrentProxy(): Pair<OkHttpClient, Boolean> {
        val port = proxyPortProvider()
        return if (port != null && port > 0) {
            httpClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
                .build() to true
        } else {
            httpClient to false
        }
    }

    private fun executeFetch(client: OkHttpClient, url: String, progressKind: String?): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Upstream HTTP ${resp.code} for $url")
            }
            val body = resp.body ?: return ByteArray(0)
            val totalLen = body.contentLength()
            val out = if (totalLen in 1..(64 * 1024 * 1024)) {
                ByteArrayOutputStream(totalLen.toInt())
            } else {
                ByteArrayOutputStream(64 * 1024)
            }
            val buf = ByteArray(32 * 1024)
            var downloaded = 0L
            var lastNotifyMs = 0L
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    out.write(buf, 0, read)
                    downloaded += read
                    if (progressKind != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 250L) {
                            lastNotifyMs = now
                            activeProgress[progressKind] = if (totalLen > 0L) {
                                "$progressKind ${formatMb(downloaded)} / ${formatMb(totalLen)} MB"
                            } else {
                                "$progressKind ${formatMb(downloaded)} MB"
                            }
                            notifyStatus()
                        }
                    }
                }
            }
            return out.toByteArray()
        }
    }

    private fun fetchUrlBytes(url: String, progressKind: String? = null): ByteArray {
        val (client, usingProxy) = clientForCurrentProxy()
        return if (usingProxy) {
            try {
                executeFetch(client, url, progressKind)
            } catch (e: Exception) {
                Log.w(TAG, "Proxied fetch failed for $url (${e.message}), retrying direct")
                executeFetch(httpClient, url, progressKind)
            }
        } else {
            executeFetch(client, url, progressKind)
        }
    }

    private fun findHeaderIgnoreCase(headers: Map<String, String>?, target: String): String? {
        if (headers == null) return null
        for ((k, v) in headers) {
            if (k.equals(target, ignoreCase = true)) return v
        }
        return null
    }

    private fun formatHttpDate(timeMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(timeMs))
    }

    private fun buildCorsHeaders(reqOrigin: String?): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Access-Control-Allow-Origin"] = reqOrigin ?: "*"
        if (!reqOrigin.isNullOrEmpty()) {
            h["Access-Control-Allow-Credentials"] = "true"
            h["Vary"] = "Origin"
        }
        h["Access-Control-Allow-Methods"] = "GET, HEAD, OPTIONS"
        h["Access-Control-Allow-Headers"] = "*"
        h["Access-Control-Expose-Headers"] = "ETag, Content-Length, Last-Modified"
        return h
    }

    fun interceptRequest(request: WebResourceRequest, isChineseMode: Boolean): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        if (!url.startsWith(R18_RES_BASE)) return null

        val method = request.method?.uppercase(Locale.US) ?: "GET"
        val reqOrigin = findHeaderIgnoreCase(request.requestHeaders, "origin")

        if (method == "OPTIONS") {
            val headers = buildCorsHeaders(reqOrigin)
            headers["Access-Control-Max-Age"] = "600"
            return WebResourceResponse("text/plain", "UTF-8", 200, "OK", headers, ByteArrayInputStream(ByteArray(0)))
        }

        val filePart = url.substring(R18_RES_BASE.length).substringBefore('?')

        // Zero-race manifest sync: parse hashes synchronously before WebView receives the manifest bytes
        if (method == "GET" && MANIFEST_FILE_REGEX.matches(filePart)) {
            return try {
                val manBytes = fetchUrlBytes(url)
                val found = BundlePatchers.parseManifestHashes(manBytes)
                if (found.isNotEmpty()) {
                    updateHashes(found)
                }
                Log.i(TAG, "Intercepted manifest $filePart (${manBytes.size}B) found=${found.keys}")
                val headers = buildCorsHeaders(reqOrigin)
                headers["Content-Type"] = "application/octet-stream"
                headers["Content-Length"] = manBytes.size.toString()
                headers["Cache-Control"] = "no-cache"
                WebResourceResponse(
                    "application/octet-stream",
                    null,
                    200,
                    "OK",
                    headers,
                    ByteArrayInputStream(manBytes)
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Manifest intercept fallback: $filePart", t)
                null
            }
        }

        val match = BUNDLE_FILE_REGEX.matchEntire(filePart) ?: return null
        val hash = match.groupValues[1]
        val kind = hashToKind[hash] ?: return null

        // CRITICAL: ALWAYS intercept all 3 bundles in BOTH modes (sc and orig) so distinct
        // ETags and Last-Modified timestamps invalidate Unity's IndexedDB UnityCache on toggle.
        val style = if (isChineseMode) "sc" else "orig"
        val dicts = effectiveDicts
        return try {
            val file = getOrBuildBundleFile(kind, style, hash, url, dicts)
            val headers = buildCorsHeaders(reqOrigin)
            headers["Content-Type"] = "application/octet-stream"
            headers["Content-Length"] = file.length().toString()
            headers["ETag"] = if (kind == "table" && style == "sc") {
                "\"kurisute-table-sc-$PATCH_REV-${dicts.fingerprint}-$hash\""
            } else {
                "\"kurisute-$kind-$style-$PATCH_REV-$hash\""
            }
            val lastModMs = when {
                style != "sc" -> TS_ORIG
                kind == "table" -> TS_SC + hotUpdateManager.getTableTimestampOffsetMs()
                else -> TS_SC
            }
            headers["Last-Modified"] = formatHttpDate(lastModMs)
            headers["Cache-Control"] = "no-cache"

            Log.i(TAG, "Serve $method $kind($style) -> ${file.length() / 1024}KB")
            val stream = if (method == "HEAD") {
                ByteArrayInputStream(ByteArray(0))
            } else {
                FileInputStream(file)
            }
            WebResourceResponse("application/octet-stream", null, 200, "OK", headers, stream)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to serve $kind($style) $hash", t)
            val headers = buildCorsHeaders(reqOrigin)
            val msg = (t.message ?: t.javaClass.simpleName).toByteArray(Charsets.UTF_8)
            WebResourceResponse("text/plain", "UTF-8", 502, "Bad Gateway", headers, ByteArrayInputStream(msg))
        }
    }

    private fun getOrBuildBundleFile(
        kind: String,
        style: String,
        hash: String,
        origUrl: String,
        dicts: HotUpdateManager.EffectiveDictionaries
    ): File {
        cacheDir.mkdirs()
        val cacheName = when {
            style == "orig" -> "raw-$kind-$hash.bundle"
            kind == "font" -> "$hash-font-$PATCH_REV.bundle"
            kind == "table" -> "$hash-table-sc-$PATCH_REV-${dicts.fingerprint}.bundle"
            else -> "$hash-$kind-$style-$PATCH_REV.bundle"
        }
        val cacheFile = File(cacheDir, cacheName)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            return cacheFile
        }

        val created = CompletableFuture<File>()
        val existing = inFlight.putIfAbsent(cacheName, created)
        if (existing != null) {
            return existing.get()
        }

        activeKinds.add(kind)
        activeProgress[kind] = "$kind（连接中）"
        notifyStatus()
        try {
            val t0 = System.currentTimeMillis()
            Log.i(TAG, "Downloading $kind($style) $hash")
            val rawBytes = fetchUrlBytes(origUrl, progressKind = kind)
            val tDownload = System.currentTimeMillis()
            Log.i(TAG, "Downloaded $kind ${rawBytes.size / 1024}KB in ${tDownload - t0}ms; patching…")
            activeProgress[kind] = "$kind（补丁中）"
            notifyStatus()
            val tmpFile = File(cacheDir, "$cacheName.tmp")

            when {
                style == "orig" -> {
                    tmpFile.writeBytes(rawBytes)
                }
                kind == "scene" -> {
                    val patched = BundlePatchers.patchSceneBundle(rawBytes, langEnumValue = 0)
                    FileOutputStream(tmpFile).buffered().use { UnityFsCodec.writeUnityFS(patched, it) }
                }
                kind == "font" -> {
                    val patched = BundlePatchers.patchFontBundle(rawBytes)
                    FileOutputStream(tmpFile).buffered().use { UnityFsCodec.writeUnityFS(patched, it) }
                }
                kind == "table" -> {
                    val patched = BundlePatchers.patchTableBundle(
                        rawBytes,
                        dicts.missingDict,
                        dicts.overrides
                    )
                    FileOutputStream(tmpFile).buffered().use { UnityFsCodec.writeUnityFS(patched, it) }
                }
                else -> {
                    tmpFile.writeBytes(rawBytes)
                }
            }

            if (cacheFile.exists()) cacheFile.delete()
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.copyTo(cacheFile, overwrite = true)
                tmpFile.delete()
            }

            val dt = System.currentTimeMillis() - t0
            Log.i(TAG, "Patched $cacheName in ${dt}ms -> ${cacheFile.length() / 1024}KB")
            if (kind == "table") {
                try {
                    onTableReady?.invoke()
                } catch (_: Throwable) {
                }
            }
            created.complete(cacheFile)
            return cacheFile
        } catch (t: Throwable) {
            // Catch Throwable (including OutOfMemoryError) so waiting threads NEVER deadlock
            Log.e(TAG, "Build failed for $cacheName", t)
            created.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(cacheName)
            activeKinds.remove(kind)
            activeProgress.remove(kind)
            notifyStatus()
        }
    }
}
