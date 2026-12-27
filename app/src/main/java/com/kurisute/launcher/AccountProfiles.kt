package com.kurisute.launcher

import android.content.Context
import android.text.InputFilter
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.UUID

// WebView owns the credentials. Store only opaque profile names and local aliases.
internal class AccountProfiles(private val context: Context) {
    private val prefs = context.getSharedPreferences("web_profiles", Context.MODE_PRIVATE)
    private val supported get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    private val ids get() = listOf("default") + prefs.getStringSet("ids", emptySet()).orEmpty().sorted()
    val current get() = prefs.getString("active", null)?.takeIf { it in ids } ?: "default"
    private fun label(id: String) = prefs.getString("alias_$id", null) ?: "默认账号"
    val alias get() = label(current)

    // Must run before any other WebView operation. Never load a named account in the default profile.
    fun attach(view: WebView): CookieManager {
        val id = current
        if (id == "default") return CookieManager.getInstance()
        check(supported)
        WebViewCompat.setProfile(view, id)
        return WebViewCompat.getProfile(view).cookieManager
    }

    fun show(onChange: (Boolean) -> Unit) {
        val active = current
        val entries = ids
        val labels = entries.map { if (it == active) "✓  " + label(it) else label(it) }
        fun note(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        fun select(id: String) {
            if (id != "default" && !supported) {
                note("当前系统不支持多账号，请更新 Android System WebView 或 Chrome 后重试")
                return
            }
            prefs.edit().putString("active", id).apply()
            onChange(true)
        }
        fun edit(create: Boolean) {
            if (create && !supported) {
                note("当前系统不支持多账号，请更新 Android System WebView 或 Chrome 后重试")
                return
            }
            val input = EditText(context).apply {
                hint = "本地备注，请勿填写密码"
                setSingleLine()
                filters = arrayOf(InputFilter.LengthFilter(20))
                if (!create) setText(alias)
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle(if (create) "添加账号" else "修改当前账号备注")
                .setMessage(if (create) "添加后进入独立登录页，首次需手动登录。切换会停止自动战斗。" else "备注仅保存在本机。")
                .setView(input)
                .setPositiveButton(if (create) "添加并切换" else "保存", null)
                .setNegativeButton("取消", null).create()
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isBlank() || entries.any { (create || it != active) && label(it) == text }) {
                    input.error = "请填写不重复的备注"
                    return@setOnClickListener
                }
                val id = if (create) "account_" + UUID.randomUUID().toString() else active
                val change = prefs.edit().putString("alias_$id", text)
                if (create) change.putStringSet("ids", (entries.drop(1) + id).toSet())
                change.apply()
                dialog.dismiss()
                if (create) select(id) else onChange(false)
            }
        }
        AlertDialog.Builder(context)
            .setTitle("账号管理 · 点击切换")
            .setItems(labels.toTypedArray()) { _, index ->
                val next = entries[index]
                if (next != active) AlertDialog.Builder(context)
                    .setTitle("切换至「${label(next)}」？")
                    .setMessage("将停止自动战斗并重新载入游戏。登录过期时需重新验证。")
                    .setPositiveButton("切换") { _, _ -> select(next) }
                    .setNegativeButton("取消", null).show()
            }
            .setPositiveButton("添加账号") { _, _ -> edit(true) }
            .setNeutralButton("改备注") { _, _ -> edit(false) }
            .setNegativeButton("关闭", null).show()
    }
}
