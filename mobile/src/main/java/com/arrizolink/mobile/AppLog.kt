package com.arrizolink.mobile

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量级内存运行日志记录器，同时输出到 Android Logcat。
 */
object AppLog {

    private const val MAX_LINES = 500
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_LINES)
    private var listener: ((String) -> Unit)? = null

    fun setListener(onUpdated: ((String) -> Unit)?) {
        synchronized(lock) {
            listener = onUpdated
        }
    }

    fun info(tag: String, message: String) = append("INFO", tag, message)

    fun warn(tag: String, message: String) = append("WARN", tag, message)

    fun error(tag: String, message: String, tr: Throwable? = null) {
        val full = if (tr != null) "$message (${tr.javaClass.name}: ${tr.message})" else message
        append("ERROR", tag, full, tr)
    }

    private fun append(level: String, tag: String, message: String, tr: Throwable? = null) {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$time [$level/$tag] $message"
        when (level) {
            "WARN" -> Log.w("ArrizoMobile-$tag", message, tr)
            "ERROR" -> Log.e("ArrizoMobile-$tag", message, tr)
            else -> Log.i("ArrizoMobile-$tag", message)
        }
        val snapshot: String
        val callback: ((String) -> Unit)?
        synchronized(lock) {
            if (entries.size >= MAX_LINES) {
                entries.removeFirst()
            }
            entries.addLast(line)
            snapshot = entries.joinToString("\n")
            callback = listener
        }
        callback?.invoke(snapshot)
    }

    fun getAllText(): String = synchronized(lock) {
        if (entries.isEmpty()) "暂无运行日志" else entries.joinToString("\n")
    }

    fun clear() {
        val callback: ((String) -> Unit)?
        synchronized(lock) {
            entries.clear()
            callback = listener
        }
        callback?.invoke("暂无运行日志")
    }
}
