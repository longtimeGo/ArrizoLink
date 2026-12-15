package com.arrizolink.mobile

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
 * 负责检测报告的剪贴板复制、应用专属目录导出及 SAF 文件写入。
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

    /**
     * 导出到应用专属文档目录，无需申请外部存储权限，便于通过 adb pull 获取。
     */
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

    /**
     * 通过系统文件选择器返回的 Uri 写入导出内容。
     */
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
