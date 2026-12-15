package com.arrizolink.mobile

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var latestReport: DiagnosticReport? = null
    private var pendingSafContent: String? = null

    private lateinit var rootContainer: View
    private lateinit var panelHome: View
    private lateinit var panelDiagnostics: View
    private lateinit var panelLogs: View
    private lateinit var panelSettings: View

    private lateinit var btnTabHome: Button
    private lateinit var btnTabDiagnostics: Button
    private lateinit var btnTabLogs: Button
    private lateinit var btnTabSettings: Button

    private lateinit var tvHomeSummary: TextView
    private lateinit var tvDiagnosticsReport: TextView
    private lateinit var tvExportHint: TextView
    private lateinit var tvLogContent: TextView
    private lateinit var scrollLogs: ScrollView
    private lateinit var etDeviceName: EditText
    private lateinit var rgVideoPreset: RadioGroup

    private val createJsonDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val content = pendingSafContent
        pendingSafContent = null
        if (uri != null && content != null) {
            ReportExporter.writeToUri(this, uri, content)
                .onSuccess {
                    AppLog.info("Export", "已通过文件选择器保存 JSON: $uri")
                    tvExportHint.text = "已通过系统文件选择器保存 JSON 报告"
                    Toast.makeText(this, "JSON 报告已保存", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    AppLog.error("Export", "保存 JSON 失败", it)
                    Toast.makeText(this, "保存失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private val createTxtDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val content = pendingSafContent
        pendingSafContent = null
        if (uri != null && content != null) {
            ReportExporter.writeToUri(this, uri, content)
                .onSuccess {
                    AppLog.info("Export", "已通过文件选择器保存 TXT: $uri")
                    tvExportHint.text = "已通过系统文件选择器保存 TXT 报告"
                    Toast.makeText(this, "TXT 报告已保存", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    AppLog.error("Export", "保存 TXT 失败", it)
                    Toast.makeText(this, "保存失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupNavigation()
        setupActions()
        loadSettings()

        AppLog.setListener { text ->
            runOnUiThread {
                tvLogContent.text = text
                scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
            }
        }
        AppLog.info("App", "ArrizoLink 手机端启动 (${BuildConfig.VERSION_NAME})")

        // 等待根布局完成测量后再执行首次检测，确保 Window 尺寸准确
        rootContainer.post { runDiagnostics() }
    }

    override fun onDestroy() {
        AppLog.setListener(null)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        panelHome = findViewById(R.id.panelHome)
        panelDiagnostics = findViewById(R.id.panelDiagnostics)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        btnTabHome = findViewById(R.id.btnTabHome)
        btnTabDiagnostics = findViewById(R.id.btnTabDiagnostics)
        btnTabLogs = findViewById(R.id.btnTabLogs)
        btnTabSettings = findViewById(R.id.btnTabSettings)

        tvHomeSummary = findViewById(R.id.tvHomeSummary)
        tvDiagnosticsReport = findViewById(R.id.tvDiagnosticsReport)
        tvExportHint = findViewById(R.id.tvExportHint)
        tvLogContent = findViewById(R.id.tvLogContent)
        scrollLogs = findViewById(R.id.scrollLogs)
        etDeviceName = findViewById(R.id.etDeviceName)
        rgVideoPreset = findViewById(R.id.rgVideoPreset)
    }

    private fun setupNavigation() {
        btnTabHome.setOnClickListener { switchTab(0) }
        btnTabDiagnostics.setOnClickListener { switchTab(1) }
        btnTabLogs.setOnClickListener { switchTab(2) }
        btnTabSettings.setOnClickListener { switchTab(3) }
    }

    private fun switchTab(index: Int) {
        panelHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelDiagnostics.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelLogs.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.accent_blue)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(btnTabHome, btnTabDiagnostics, btnTabLogs, btnTabSettings)
        tabs.forEachIndexed { idx, btn ->
            btn.setTextColor(if (idx == index) activeColor else idleColor)
        }
    }

    private fun setupActions() {
        findViewById<Button>(R.id.btnConnectPlaceholder).setOnClickListener {
            AppLog.warn("Home", "点击连接车机：当前为 P01 阶段，无线通信将在 P02 实现")
            Toast.makeText(this, "无线连接功能将在 P02 阶段实现", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnCastPlaceholder).setOnClickListener {
            AppLog.warn("Home", "点击开始投屏：当前为 P01 阶段，屏幕采集与传输将在 P03 实现")
            Toast.makeText(this, "投屏功能将在 P03 阶段实现", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnQuickRefresh).setOnClickListener { runDiagnostics() }
        findViewById<Button>(R.id.btnGoDiagnostics).setOnClickListener { switchTab(1) }
        findViewById<Button>(R.id.btnRunDetect).setOnClickListener { runDiagnostics() }

        findViewById<Button>(R.id.btnCopyReport).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            if (ReportExporter.copyToClipboard(this, "ArrizoLinkMobileReport", report.toReadableText())) {
                AppLog.info("Export", "已复制文本检测报告到剪贴板")
                Toast.makeText(this, "检测报告已复制", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnExportJsonApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "json")
            ReportExporter.saveToAppDirectory(this, name, report.toJsonString())
                .onSuccess { file ->
                    AppLog.info("Export", "JSON 报告已保存: ${file.absolutePath}")
                    tvExportHint.text = "JSON 已保存至: ${file.absolutePath}"
                    Toast.makeText(this, "JSON 导出成功", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    AppLog.error("Export", "JSON 导出失败", it)
                    Toast.makeText(this, "导出失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
        }

        findViewById<Button>(R.id.btnExportTxtApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "txt")
            ReportExporter.saveToAppDirectory(this, name, report.toReadableText())
                .onSuccess { file ->
                    AppLog.info("Export", "TXT 报告已保存: ${file.absolutePath}")
                    tvExportHint.text = "TXT 已保存至: ${file.absolutePath}"
                    Toast.makeText(this, "TXT 导出成功", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    AppLog.error("Export", "TXT 导出失败", it)
                    Toast.makeText(this, "导出失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
        }

        findViewById<Button>(R.id.btnExportJsonSaf).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            pendingSafContent = report.toJsonString()
            createJsonDocLauncher.launch(ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "json"))
        }

        findViewById<Button>(R.id.btnExportTxtSaf).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            pendingSafContent = report.toReadableText()
            createTxtDocLauncher.launch(ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "txt"))
        }

        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            if (ReportExporter.copyToClipboard(this, "ArrizoLinkMobileLogs", AppLog.getAllText())) {
                Toast.makeText(this, "运行日志已复制", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            AppLog.clear()
        }

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            saveSettings()
        }
    }

    private fun runDiagnostics() {
        AppLog.info("Diag", "开始执行手机端设备能力检测...")
        tvHomeSummary.text = "正在检测本机硬件、网络与 H.264 编码器能力..."
        tvDiagnosticsReport.text = "正在采集设备能力信息..."

        uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                DeviceDiagnostics.collect(this@MainActivity, rootContainer)
            }
            latestReport = report

            val avcHwEncoders = report.codecs.count {
                it.mimeType == "video/avc" && it.isEncoder && it.isHardwareAccelerated
            }
            val avcTotalEncoders = report.codecs.count {
                it.mimeType == "video/avc" && it.isEncoder
            }
            val ipSummary = report.network.localIpv4Addresses.firstOrNull() ?: "未获取"

            tvHomeSummary.text = buildString {
                appendLine("手机型号：${report.system.manufacturer} ${report.system.model}")
                appendLine("Android 版本：Android ${report.system.androidVersion} (API ${report.system.apiLevel})")
                appendLine("网络状态：${report.network.activeNetworkType} | Wi-Fi：${report.network.wifiState}")
                appendLine("本机 IPv4：$ipSummary")
                appendLine("H.264 编码器声明：硬件 $avcHwEncoders 个 / 共 $avcTotalEncoders 个")
                append("MediaProjection 服务：${if (report.projectionSupport.serviceAvailable) "系统支持" else "不可用"}")
            }

            tvDiagnosticsReport.text = report.toReadableText()
            AppLog.info(
                "Diag",
                "检测完成：H.264 编码器(硬件 $avcHwEncoders/共 $avcTotalEncoders)，错误 ${report.errors.size} 条"
            )
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
        val defaultName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        etDeviceName.setText(prefs.getString("device_name", defaultName))
        when (prefs.getString("video_preset", "720p")) {
            "480p" -> rgVideoPreset.check(R.id.rbPreset480p)
            "1080p" -> rgVideoPreset.check(R.id.rbPreset1080p)
            else -> rgVideoPreset.check(R.id.rbPreset720p)
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
        val name = etDeviceName.text.toString().trim().ifEmpty { "${Build.MANUFACTURER} ${Build.MODEL}" }
        val preset = when (rgVideoPreset.checkedRadioButtonId) {
            R.id.rbPreset480p -> "480p"
            R.id.rbPreset1080p -> "1080p"
            else -> "720p"
        }
        prefs.edit()
            .putString("device_name", name)
            .putString("video_preset", preset)
            .apply()
        AppLog.info("Settings", "已保存设置: 名称=$name, 预设=$preset")
        Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
    }
}
