package com.kurisute.launcher

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight thread-safe ring buffer for on-device runtime diagnostics.
 */
object DiagnosticsLog {

    private const val MAX_LINES = 150
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val lock = Any()

    private fun timestamp(): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return fmt.format(Date())
    }

    private fun append(level: String, tag: String, msg: String) {
        val line = "${timestamp()} [$level/$tag] $msg"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
        }
    }

    fun log(tag: String, msg: String) {
        try {
            Log.i("KurisuteDiag/$tag", msg)
        } catch (_: Throwable) {
        }
        append("I", tag, msg)
    }

    fun error(tag: String, msg: String, t: Throwable? = null) {
        val detail = if (t != null) {
            "$msg | ${t.javaClass.simpleName}: ${t.message}"
        } else {
            msg
        }
        try {
            Log.e("KurisuteDiag/$tag", detail, t)
        } catch (_: Throwable) {
        }
        append("E", tag, detail)
    }

    fun dump(header: String): String {
        val snapshot = synchronized(lock) { buffer.toList() }
        return buildString {
            appendLine(header)
            appendLine("--- Logs (${snapshot.size}) ---")
            for (line in snapshot) {
                appendLine(line)
            }
        }
    }
}
