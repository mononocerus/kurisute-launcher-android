package com.kurisute.launcher.patcher

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Dual-layer lightweight hot-update manager:
 * 1. Zero-reinstall remote update for zh-missing-dict.json & zh-overrides.json
 *    (tries jsDelivr CDN first for China-friendly access, falls back to GitHub Raw).
 * 2. Rate-limit-free APK version check via GitHub Releases /latest 302 redirect header.
 */
class HotUpdateManager(private val context: Context) {

    data class EffectiveDictionaries(
        val missingDict: Map<String, String>,
        val overrides: Map<String, String>,
        val fingerprint: String
    )

    data class DictUpdateResult(
        val updated: Boolean,
        val dictCount: Int,
        val overrideCount: Int,
        val error: String? = null
    )

    data class AppUpdateResult(
        val hasUpdate: Boolean,
        val latestTag: String?,
        val releaseUrl: String,
        val downloadUrl: String?,
        val error: String? = null
    )

    companion object {
        private const val TAG = "HotUpdateManager"
        private const val REPO_OWNER = "mononocerus"
        private const val REPO_NAME = "kurisute-launcher-android"

        private val DICT_URLS = listOf(
            "https://cdn.jsdelivr.net/gh/$REPO_OWNER/$REPO_NAME@main/app/src/main/assets/zh-missing-dict.json",
            "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/main/app/src/main/assets/zh-missing-dict.json"
        )

        private val OVERRIDES_URLS = listOf(
            "https://cdn.jsdelivr.net/gh/$REPO_OWNER/$REPO_NAME@main/app/src/main/assets/zh-overrides.json",
            "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/main/app/src/main/assets/zh-overrides.json"
        )

        private const val RELEASES_LATEST_URL =
            "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
        private const val APK_ASSET_NAME = "kurisute-launcher-android-release.apk"

        private const val PREFS_NAME = "kurisute_hotfix_prefs"
        private const val KEY_LAST_FINGERPRINT = "last_fingerprint"
        private const val KEY_TS_SEQ = "ts_seq"

        /**
         * Compares two semantic version strings (e.g. "v1.1.0" vs "1.0.0").
         * Strips leading 'v'/'V' and any pre-release suffix starting with '-'.
         */
        fun compareSemVer(v1: String, v2: String): Int {
            fun parse(raw: String): List<Int> {
                val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')
                if (clean.isEmpty()) return listOf(0)
                return clean.split('.').map { it.toIntOrNull() ?: 0 }
            }
            val a = parse(v1)
            val b = parse(v2)
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x.compareTo(y)
            }
            return 0
        }

        fun computeFingerprint(dictRaw: String, overridesRaw: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(dictRaw.toByteArray(Charsets.UTF_8))
            md.update('\n'.code.toByte())
            md.update(overridesRaw.toByteArray(Charsets.UTF_8))
            val digest = md.digest()
            val sb = StringBuilder(8)
            for (i in 0 until 4) {
                val b = digest[i].toInt() and 0xFF
                sb.append(((b ushr 4) and 0x0F).toString(16))
                sb.append((b and 0x0F).toString(16))
            }
            return sb.toString()
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val hotfixDir = File(context.filesDir, "hotfix")
    private val hotfixDictFile = File(hotfixDir, "zh-missing-dict.json")
    private val hotfixOverridesFile = File(hotfixDir, "zh-overrides.json")

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val noRedirectClient: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun clientForProxy(localProxyPort: Int?): OkHttpClient {
        return if (localProxyPort != null && localProxyPort > 0) {
            httpClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localProxyPort)))
                .build()
        } else {
            httpClient
        }
    }

    private fun noRedirectClientForProxy(localProxyPort: Int?): OkHttpClient {
        return if (localProxyPort != null && localProxyPort > 0) {
            noRedirectClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localProxyPort)))
                .build()
        } else {
            noRedirectClient
        }
    }

    private fun parseFlatStringMap(rawJson: String): Map<String, String> {
        val json = JSONObject(rawJson)
        val map = LinkedHashMap<String, String>(json.length())
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = json.optString(k, "")
        }
        return map
    }

    private fun readAssetText(name: String): String? {
        return try {
            context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read asset $name: ${e.message}")
            null
        }
    }

    fun getTableTimestampOffsetMs(): Long = prefs.getInt(KEY_TS_SEQ, 0) * 1000L

    fun loadEffectiveDictionaries(): EffectiveDictionaries {
        var dictRaw: String? = null
        var missingDict: Map<String, String>? = null
        if (hotfixDictFile.exists()) {
            try {
                val raw = hotfixDictFile.readText(Charsets.UTF_8)
                val parsed = parseFlatStringMap(raw)
                if (parsed.size >= 100) {
                    dictRaw = raw
                    missingDict = parsed
                }
            } catch (e: Exception) {
                Log.w(TAG, "Invalid hotfix dict file, falling back to asset: ${e.message}")
            }
        }
        if (missingDict == null) {
            val assetRaw = readAssetText("zh-missing-dict.json").orEmpty()
            dictRaw = assetRaw
            missingDict = try {
                parseFlatStringMap(assetRaw)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse bundled zh-missing-dict.json: ${e.message}")
                emptyMap()
            }
        }

        var overridesRaw: String? = null
        var overrides: Map<String, String>? = null
        if (hotfixOverridesFile.exists()) {
            try {
                val raw = hotfixOverridesFile.readText(Charsets.UTF_8)
                val parsed = parseFlatStringMap(raw)
                if (parsed.isNotEmpty()) {
                    overridesRaw = raw
                    overrides = parsed
                }
            } catch (e: Exception) {
                Log.w(TAG, "Invalid hotfix overrides file, falling back to asset: ${e.message}")
            }
        }
        if (overrides == null) {
            val assetRaw = readAssetText("zh-overrides.json")
            if (assetRaw != null) {
                try {
                    val parsed = parseFlatStringMap(assetRaw)
                    if (parsed.isNotEmpty()) {
                        overridesRaw = assetRaw
                        overrides = parsed
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse bundled zh-overrides.json: ${e.message}")
                }
            }
        }
        if (overrides == null) {
            overrides = BundlePatchers.DEFAULT_ZH_CN_OVERRIDES
            overridesRaw = overrides.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        }

        val fp = computeFingerprint(dictRaw.orEmpty(), overridesRaw.orEmpty())
        val prevFp = prefs.getString(KEY_LAST_FINGERPRINT, "").orEmpty()
        if (prevFp.isNotEmpty() && prevFp != fp) {
            val nextSeq = prefs.getInt(KEY_TS_SEQ, 0) + 1
            prefs.edit().putString(KEY_LAST_FINGERPRINT, fp).putInt(KEY_TS_SEQ, nextSeq).apply()
        } else if (prevFp.isEmpty()) {
            prefs.edit().putString(KEY_LAST_FINGERPRINT, fp).apply()
        }

        return EffectiveDictionaries(
            missingDict = missingDict,
            overrides = overrides,
            fingerprint = fp
        )
    }

    private fun fetchFirstAvailable(client: OkHttpClient, urls: List<String>): String {
        var lastError: Exception? = null
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code} for $url")
                    }
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) return body
                    throw IllegalStateException("Empty body for $url")
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Mirror failed ($url): ${e.message}")
            }
        }
        throw lastError ?: IllegalStateException("All dictionary mirrors failed")
    }

    private fun writeFileAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    suspend fun checkDictUpdate(localProxyPort: Int? = null): DictUpdateResult = withContext(Dispatchers.IO) {
        try {
            val client = clientForProxy(localProxyPort)
            val current = loadEffectiveDictionaries()
            val dictRaw = fetchFirstAvailable(client, DICT_URLS)
            val overridesRaw = fetchFirstAvailable(client, OVERRIDES_URLS)

            val newDict = parseFlatStringMap(dictRaw)
            val newOverrides = parseFlatStringMap(overridesRaw)
            if (newDict.size < 100 || newOverrides.isEmpty()) {
                return@withContext DictUpdateResult(
                    updated = false,
                    dictCount = current.missingDict.size,
                    overrideCount = current.overrides.size,
                    error = "Remote dictionary failed validation"
                )
            }

            val newFp = computeFingerprint(dictRaw, overridesRaw)
            if (newFp == current.fingerprint) {
                return@withContext DictUpdateResult(
                    updated = false,
                    dictCount = current.missingDict.size,
                    overrideCount = current.overrides.size
                )
            }

            hotfixDir.mkdirs()
            writeFileAtomic(hotfixDictFile, dictRaw)
            writeFileAtomic(hotfixOverridesFile, overridesRaw)
            val nextSeq = prefs.getInt(KEY_TS_SEQ, 0) + 1
            prefs.edit().putString(KEY_LAST_FINGERPRINT, newFp).putInt(KEY_TS_SEQ, nextSeq).apply()
            Log.i(TAG, "Hot-updated dictionaries fp=$newFp dict=${newDict.size} overrides=${newOverrides.size}")

            DictUpdateResult(
                updated = true,
                dictCount = newDict.size,
                overrideCount = newOverrides.size
            )
        } catch (e: Exception) {
            Log.w(TAG, "Dict hot-update check failed: ${e.message}")
            DictUpdateResult(
                updated = false,
                dictCount = 0,
                overrideCount = 0,
                error = e.message
            )
        }
    }

    suspend fun checkAppUpdate(
        currentVersionName: String,
        localProxyPort: Int? = null
    ): AppUpdateResult = withContext(Dispatchers.IO) {
        try {
            val client = noRedirectClientForProxy(localProxyPort)
            val req = Request.Builder()
                .url(RELEASES_LATEST_URL)
                .head()
                .build()
            client.newCall(req).execute().use { resp ->
                val location = resp.header("Location").orEmpty()
                val marker = "/tag/"
                val idx = location.indexOf(marker)
                if (idx < 0) {
                    return@withContext AppUpdateResult(
                        hasUpdate = false,
                        latestTag = null,
                        releaseUrl = RELEASES_LATEST_URL,
                        downloadUrl = null
                    )
                }
                val tag = location.substring(idx + marker.length).substringBefore('?').substringBefore('#').trim()
                val hasNew = tag.isNotEmpty() && compareSemVer(tag, currentVersionName) > 0
                val releaseUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag"
                val downloadUrl = if (hasNew) {
                    "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$APK_ASSET_NAME"
                } else {
                    null
                }
                AppUpdateResult(
                    hasUpdate = hasNew,
                    latestTag = tag,
                    releaseUrl = releaseUrl,
                    downloadUrl = downloadUrl
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "App update check failed: ${e.message}")
            AppUpdateResult(
                hasUpdate = false,
                latestTag = null,
                releaseUrl = RELEASES_LATEST_URL,
                downloadUrl = null,
                error = e.message
            )
        }
    }
}
