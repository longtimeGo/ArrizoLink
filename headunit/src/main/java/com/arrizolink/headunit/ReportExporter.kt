package com.arrizolink.headunit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 车机端检测报告导出工具：支持剪贴板复制、应用专属目录导出及 SAF 文件保存。
 */
object ReportExporter {

    fun copyToClipboard(context: Context, label: String, text: String): Boolean {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        } catch (e: Exception) {
            AppLog.error("Export", "复制到剪贴板失败", e)
            false
        }
    }

    fun buildDefaultFileName(prefix: String, extension: String): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${prefix}_${ts}.${extension}"
    }

    fun saveToAppDirectory(context: Context, fileName: String, content: String): Result<File> {
        return runCatching {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
            val reportDir = File(baseDir, "reports")
            if (!reportDir.exists()) {
                reportDir.mkdirs()
            }
            val file = File(reportDir, fileName)
            file.writeText(content, Charsets.UTF_8)
            file
        }
    }

    fun writeToUri(context: Context, uri: Uri, content: String): Result<Unit> {
        return runCatching {
            val output = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("无法打开目标输出流")
            output.use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        }
    }
}
