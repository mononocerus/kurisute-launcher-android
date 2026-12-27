package com.kurisute.launcher

import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AlertDialog

internal class LoginHelp(private val activity: MainActivity) {
    private var last = ""
    private var dialog: AlertDialog? = null
    private var generation = 0
    private fun provider(url: String?): String? {
        val host = Uri.parse(url ?: "").host?.lowercase() ?: return null
        return when {
            host == "accounts.google.com" -> "Google"
            host == "twitter.com" || host.endsWith(".twitter.com") || host == "x.com" || host.endsWith(".x.com") -> "X"
            host == "dmm.com" || host.endsWith(".dmm.com") || host == "dmm.co.jp" || host.endsWith(".dmm.co.jp") -> "DMM"
            else -> null
        }
    }

    fun reset() {
        generation++
        last = ""
        dialog?.dismiss()
    }

    fun show() {
        if (activity.isFinishing || activity.isDestroyed || dialog?.isShowing == true) return
        dialog = AlertDialog.Builder(activity)
            .setTitle("登录帮助")
            .setMessage(last.ifBlank {
                "尚未检测到明确错误。\n\nGoogle 提示浏览器不安全时，请用 DMM 注册邮箱和密码登录。未设置密码时可通过 DMM 找回密码。\n\nX 要求确认账号时，请按网页提示填写用户名，或选择「使用密码」。若一直没有响应，请检查网络与节点后重试。"
            })
            .setPositiveButton("知道了", null).show()
    }

    private fun report(url: String?, message: String) {
        val service = provider(url) ?: return
        val text = "$service · $message"
        if (last == text) return
        last = text
        show()
    }

    fun http(url: String?, code: Int) {
        val tip = when (code) {
            401 -> "身份验证未通过，请重新登录。"
            403 -> "服务拒绝了本次请求。请从 DMM 登录页重新授权，检查账号验证提示。"
            429 -> "请求过于频繁，请稍后重试。"
            in 500..599 -> "服务或网关暂时异常，请稍后重试。"
            else -> return
        }
        report(url, "HTTP $code\n$tip")
    }

    fun network(url: String?, code: Int) {
        val tip = when (code) {
            WebViewClient.ERROR_HOST_LOOKUP -> "域名解析失败，请检查网络或代理节点。"
            WebViewClient.ERROR_TIMEOUT -> "连接超时，请检查网络或切换节点后刷新。"
            WebViewClient.ERROR_CONNECT -> "无法连接服务器，请检查网络和代理状态。"
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "安全连接失败，请检查系统日期、网络和证书。请勿忽略证书警告。"
            else -> return
        }
        report(url, "$tip（错误 $code）")
    }

    // Do not send page contents or input values to native code. Return a boolean only.
    fun inspect(view: WebView, url: String?) {
        if (provider(url) != "Google") return
        val token = generation
        for (delay in listOf(0L, 1800L, 5500L)) {
            view.postDelayed({
                if (generation == token && view.isAttachedToWindow && view.url == url) {
                    view.evaluateJavascript("""
                        location.hostname === 'accounts.google.com' &&
                        /browser or app may not be secure|此浏览器或应用可能不安全|这个浏览器或应用可能不安全|這個瀏覽器或應用程式可能不安全|ブラウザまたはアプリは安全でない|disallowed_useragent/i.test(document.body?.innerText || '')
                    """.trimIndent()) { result ->
                        if (result == "true" && generation == token && view.isAttachedToWindow && view.url == url) {
                            report(url, "网页提示当前浏览器不受支持。请改用 DMM 注册邮箱和密码登录，必要时通过 DMM 找回密码。")
                        }
                    }
                }
            }, delay)
        }
    }
}
