package com.kurisute.launcher

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight SharedPreferences wrapper for launcher settings.
 */
class LauncherPrefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("kurisute_launcher_prefs", Context.MODE_PRIVATE)

    var isChinese: Boolean
        get() = sp.getBoolean(KEY_IS_CHINESE, true)
        set(value) = sp.edit().putBoolean(KEY_IS_CHINESE, value).apply()

    var targetFps: Int
        get() = when (val v = sp.getInt(KEY_TARGET_FPS, 30)) {
            30, 60 -> v
            else -> 30
        }
        set(value) {
            val safe = if (value == 60) 60 else 30
            sp.edit().putInt(KEY_TARGET_FPS, safe).apply()
        }

    var renderScale: Float
        get() = when {
            sp.getFloat(KEY_RENDER_SCALE, 1.0f) < 0.7f -> 0.6f
            sp.getFloat(KEY_RENDER_SCALE, 1.0f) < 0.9f -> 0.8f
            else -> 1.0f
        }
        set(value) {
            val safe = when {
                value < 0.7f -> 0.6f
                value < 0.9f -> 0.8f
                else -> 1.0f
            }
            sp.edit().putFloat(KEY_RENDER_SCALE, safe).apply()
        }

    var isMuted: Boolean
        get() = sp.getBoolean(KEY_IS_MUTED, false)
        set(value) = sp.edit().putBoolean(KEY_IS_MUTED, value).apply()

    var borderlessEnabled: Boolean
        get() = sp.getBoolean(KEY_BORDERLESS_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_BORDERLESS_ENABLED, value).apply()

    var showNetSpeedOverlay: Boolean
        get() = sp.getBoolean(KEY_SHOW_NET_SPEED, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_NET_SPEED, value).apply()

    var totalProxyBytes: Long
        get() = sp.getLong(KEY_TOTAL_PROXY_BYTES, 0L).coerceAtLeast(0L)
        set(value) = sp.edit().putLong(KEY_TOTAL_PROXY_BYTES, value.coerceAtLeast(0L)).apply()

    var proxyMode: String
        get() = when (sp.getString(KEY_PROXY_MODE, "direct")) {
            "smart", "mihomo" -> "smart" // map legacy "mihomo" to "smart"
            "always" -> "always"
            else -> "direct"
        }
        set(value) {
            val safe = when (value) {
                "smart", "mihomo" -> "smart"
                "always" -> "always"
                else -> "direct"
            }
            sp.edit().putString(KEY_PROXY_MODE, safe).apply()
        }

    fun isBuiltInProxyEnabled(): Boolean = proxyMode == "smart" || proxyMode == "always"

    var subscriptionUrl: String
        get() = sp.getString(KEY_SUB_URL, "").orEmpty()
        set(value) = sp.edit().putString(KEY_SUB_URL, value.trim()).apply()

    var selectedProxyNode: String
        get() = sp.getString(KEY_SELECTED_NODE, "").orEmpty()
        set(value) = sp.edit().putString(KEY_SELECTED_NODE, value).apply()

    var fabYRatio: Float
        get() = sp.getFloat(KEY_FAB_Y_RATIO, 0.45f).coerceIn(0.08f, 0.92f)
        set(value) = sp.edit().putFloat(KEY_FAB_Y_RATIO, value.coerceIn(0.08f, 0.92f)).apply()

    var fabOnRight: Boolean
        get() = sp.getBoolean(KEY_FAB_ON_RIGHT, true)
        set(value) = sp.edit().putBoolean(KEY_FAB_ON_RIGHT, value).apply()

    companion object {
        private const val KEY_IS_CHINESE = "is_chinese"
        private const val KEY_TARGET_FPS = "target_fps"
        private const val KEY_RENDER_SCALE = "render_scale"
        private const val KEY_IS_MUTED = "is_muted"
        private const val KEY_BORDERLESS_ENABLED = "borderless_enabled"
        private const val KEY_SHOW_NET_SPEED = "show_net_speed_overlay"
        private const val KEY_TOTAL_PROXY_BYTES = "total_proxy_bytes"
        private const val KEY_PROXY_MODE = "proxy_mode"
        private const val KEY_SUB_URL = "subscription_url"
        private const val KEY_SELECTED_NODE = "selected_proxy_node"
        private const val KEY_FAB_Y_RATIO = "fab_y_ratio"
        private const val KEY_FAB_ON_RIGHT = "fab_on_right"
    }
}
