package com.arrizolink.headunit

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val h264Tester = H264LocalDecodeTester()
    private var h264Job: Job? = null

    private var latestReport: HeadunitDiagnosticReport? = null
    private var latestH264Result: H264DecodeTestResult? = null
    private var pendingSafContent: String? = null
    private var surfaceReady = false
    private var touchEventCount = 0
    private var latestTouchSummary = "尚未触发触摸检测"

    private lateinit var rootContainer: View
    private lateinit var panelHome: View
    private lateinit var panelDiagnostics: View
    private lateinit var panelLogs: View
    private lateinit var panelSettings: View

    private lateinit var btnNavHome: Button
    private lateinit var btnNavDiagnostics: Button
    private lateinit var btnNavLogs: Button
    private lateinit var btnNavSettings: Button

    private lateinit var tvWindowBadge: TextView
    private lateinit var tvHomeSummary: TextView
    private lateinit var tvHomeH264Status: TextView
    private lateinit var surfaceH264Preview: SurfaceView
    private lateinit var tvSurfaceSize: TextView
    private lateinit var tvH264Result: TextView
    private lateinit var touchProbeArea: View
    private lateinit var tvTouchProbeStatus: TextView
    private lateinit var tvDiagnosticsReport: TextView
    private lateinit var tvExportHint: TextView
    private lateinit var tvLogContent: TextView
    private lateinit var scrollLogs: ScrollView
    private lateinit var etHeadunitName: EditText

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
        applySavedNightMode()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupNavigation()
        setupSurfaceAndTouchProbe()
        setupActions()
        loadSettings()

        AppLog.setListener { text ->
            runOnUiThread {
                tvLogContent.text = text
                scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
            }
        }
        AppLog.info("App", "ArrizoLink 车机端启动 (${BuildConfig.VERSION_NAME})")

        rootContainer.post {
            tvWindowBadge.text = "窗口: ${rootContainer.width}x${rootContainer.height}"
            runDiagnostics()
        }
    }

    override fun onDestroy() {
        stopH264Test()
        AppLog.setListener(null)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applySavedNightMode() {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        val nightMode = prefs.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_YES)
        if (AppCompatDelegate.getDefaultNightMode() != nightMode) {
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        panelHome = findViewById(R.id.panelHome)
        panelDiagnostics = findViewById(R.id.panelDiagnostics)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        btnNavHome = findViewById(R.id.btnNavHome)
        btnNavDiagnostics = findViewById(R.id.btnNavDiagnostics)
        btnNavLogs = findViewById(R.id.btnNavLogs)
        btnNavSettings = findViewById(R.id.btnNavSettings)

        tvWindowBadge = findViewById(R.id.tvWindowBadge)
        tvHomeSummary = findViewById(R.id.tvHomeSummary)
        tvHomeH264Status = findViewById(R.id.tvHomeH264Status)
        surfaceH264Preview = findViewById(R.id.surfaceH264Preview)
        tvSurfaceSize = findViewById(R.id.tvSurfaceSize)
        tvH264Result = findViewById(R.id.tvH264Result)
        touchProbeArea = findViewById(R.id.touchProbeArea)
        tvTouchProbeStatus = findViewById(R.id.tvTouchProbeStatus)
        tvDiagnosticsReport = findViewById(R.id.tvDiagnosticsReport)
        tvExportHint = findViewById(R.id.tvExportHint)
        tvLogContent = findViewById(R.id.tvLogContent)
        scrollLogs = findViewById(R.id.scrollLogs)
        etHeadunitName = findViewById(R.id.etHeadunitName)
    }

    private fun setupNavigation() {
        btnNavHome.setOnClickListener { switchTab(0) }
        btnNavDiagnostics.setOnClickListener { switchTab(1) }
        btnNavLogs.setOnClickListener { switchTab(2) }
        btnNavSettings.setOnClickListener { switchTab(3) }

        findViewById<Button>(R.id.btnReturnHome).setOnClickListener {
            returnToOemLauncher()
        }
    }

    private fun switchTab(index: Int) {
        panelHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelDiagnostics.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelLogs.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        val buttons = listOf(btnNavHome, btnNavDiagnostics, btnNavLogs, btnNavSettings)
        val primaryText = ContextCompat.getColor(this, R.color.text_primary)
        val onAccent = ContextCompat.getColor(this, R.color.on_accent)
        buttons.forEachIndexed { idx, btn ->
            if (idx == index) {
                btn.setBackgroundResource(R.drawable.bg_button_primary)
                btn.setTextColor(onAccent)
            } else {
                btn.setBackgroundResource(R.drawable.bg_button_secondary)
                btn.setTextColor(primaryText)
            }
        }
    }

    /**
     * 使用标准 Android HOME Intent 返回原厂桌面，绝不修改默认 Launcher。
     */
    private fun returnToOemLauncher() {
        AppLog.info("App", "用户点击返回原厂桌面，发起标准 ACTION_MAIN + CATEGORY_HOME")
        stopH264Test()
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(homeIntent)
        } catch (e: Exception) {
            AppLog.warn("App", "拉起 HOME Intent 失败，回退为 moveTaskToBack: ${e.message}")
            moveTaskToBack(true)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSurfaceAndTouchProbe() {
        surfaceH264Preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                val w = surfaceH264Preview.width
                val h = surfaceH264Preview.height
                tvSurfaceSize.text = "Surface: ${w}x${h}"
                AppLog.info("Display", "SurfaceView 创建完成: ${w}x${h}")
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceReady = true
                tvSurfaceSize.text = "Surface: ${width}x${height}"
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                stopH264Test()
                AppLog.info("Display", "SurfaceView 已销毁，已安全停止 H.264 实测")
            }
        })

        touchProbeArea.setOnTouchListener { v, event ->
            touchEventCount++
            val action = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> "DOWN"
                MotionEvent.ACTION_MOVE -> "MOVE"
                MotionEvent.ACTION_UP -> "UP"
                MotionEvent.ACTION_POINTER_DOWN -> "PTR_DOWN"
                MotionEvent.ACTION_POINTER_UP -> "PTR_UP"
                MotionEvent.ACTION_CANCEL -> "CANCEL"
                else -> "ACT_${event.actionMasked}"
            }
            val nx = if (v.width > 0) event.x / v.width else 0f
            val ny = if (v.height > 0) event.y / v.height else 0f
            latestTouchSummary = String.format(
                Locale.US,
                "动作=%s | 坐标=(%.1f, %.1f) | 归一化=(%.3f, %.3f) | 触点数=%d | 累计=%d",
                action,
                event.x,
                event.y,
                nx,
                ny,
                event.pointerCount,
                touchEventCount
            )
            tvTouchProbeStatus.text = latestTouchSummary
            true
        }
    }

    private fun setupActions() {
        findViewById<Button>(R.id.btnHomeRunDetect).setOnClickListener { runDiagnostics() }
        findViewById<Button>(R.id.btnHomeGoH264Test).setOnClickListener { switchTab(1) }
        findViewById<Button>(R.id.btnRunDetect).setOnClickListener { runDiagnostics() }

        findViewById<Button>(R.id.btnRunH264Hw).setOnClickListener { startH264Test(preferHardware = true) }
        findViewById<Button>(R.id.btnRunH264Auto).setOnClickListener { startH264Test(preferHardware = false) }
        findViewById<Button>(R.id.btnStopH264).setOnClickListener { stopH264Test() }

        findViewById<Button>(R.id.btnCopyReport).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            if (ReportExporter.copyToClipboard(this, "ArrizoLinkHeadunitReport", report.toReadableText())) {
                AppLog.info("Export", "已复制车机检测报告到剪贴板")
                Toast.makeText(this, "检测报告已复制", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnExportJsonApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "json")
            ReportExporter.saveToAppDirectory(this, name, report.toJsonString())
                .onSuccess { file ->
                    AppLog.info("Export", "JSON 报告已保存: ${file.absolutePath}")
                    tvExportHint.text = "JSON 已保存: ${file.absolutePath}"
                    Toast.makeText(this, "JSON 导出成功", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    AppLog.error("Export", "JSON 导出失败", it)
                    Toast.makeText(this, "导出失败: ${it.message}", Toast.LENGTH_LONG).show()
                }
        }

        findViewById<Button>(R.id.btnExportTxtApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "txt")
            ReportExporter.saveToAppDirectory(this, name, report.toReadableText())
                .onSuccess { file ->
                    AppLog.info("Export", "TXT 报告已保存: ${file.absolutePath}")
                    tvExportHint.text = "TXT 已保存: ${file.absolutePath}"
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
            createJsonDocLauncher.launch(ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "json"))
        }

        findViewById<Button>(R.id.btnExportTxtSaf).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            pendingSafContent = report.toReadableText()
            createTxtDocLauncher.launch(ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "txt"))
        }

        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            if (ReportExporter.copyToClipboard(this, "ArrizoLinkHeadunitLogs", AppLog.getAllText())) {
                Toast.makeText(this, "运行日志已复制", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            AppLog.clear()
        }

        findViewById<Button>(R.id.btnThemeDark).setOnClickListener {
            saveAndApplyTheme(AppCompatDelegate.MODE_NIGHT_YES)
        }
        findViewById<Button>(R.id.btnThemeLight).setOnClickListener {
            saveAndApplyTheme(AppCompatDelegate.MODE_NIGHT_NO)
        }
        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            saveSettings()
        }
    }

    private fun startH264Test(preferHardware: Boolean) {
        if (h264Job?.isActive == true) {
            Toast.makeText(this, "H.264 解码测试正在运行中", Toast.LENGTH_SHORT).show()
            return
        }
        if (!surfaceReady || !surfaceH264Preview.holder.surface.isValid) {
            tvH264Result.text = "SurfaceView 尚未就绪，请先切换到能力检测页"
            Toast.makeText(this, "SurfaceView 尚未就绪", Toast.LENGTH_SHORT).show()
            return
        }

        val surface = surfaceH264Preview.holder.surface
        tvH264Result.text = "正在启动本地 H.264 解码实测..."
        AppLog.info("H264Test", "开始本地 H.264 解码实测 (preferHardware=$preferHardware)")

        h264Job = uiScope.launch {
            val result = withContext(Dispatchers.Default) {
                h264Tester.runTest(surface, preferHardware) { status ->
                    runOnUiThread { tvH264Result.text = status }
                }
            }
            latestH264Result = result
            val summary = result.toSummaryText()
            tvH264Result.text = summary
            tvHomeH264Status.text = "本地 H.264 解码实测：${if (result.success) "通过" else "失败"}（${result.decoderName}，渲染 ${result.framesDecodedAndRendered} 帧）"
            // 实测完成后自动刷新报告，使导出的 JSON/TXT 包含最新实测结果
            runDiagnostics()
        }
    }

    private fun stopH264Test() {
        h264Tester.cancel()
        h264Job?.cancel()
        h264Job = null
    }

    private fun runDiagnostics() {
        AppLog.info("Diag", "开始采集车机端设备能力...")
        tvWindowBadge.text = "窗口: ${rootContainer.width}x${rootContainer.height}"

        uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                HeadunitDiagnostics.collect(
                    activity = this@MainActivity,
                    rootView = rootContainer,
                    surfaceView = surfaceH264Preview,
                    touchSummary = latestTouchSummary,
                    lastH264Test = latestH264Result
                )
            }
            latestReport = report

            val avcHwDecoders = report.codecs.count {
                it.mimeType == "video/avc" && !it.isEncoder && it.isHardwareAccelerated
            }
            val avcTotalDecoders = report.codecs.count {
                it.mimeType == "video/avc" && !it.isEncoder
            }
            val ipSummary = report.network.localIpv4Addresses.ifEmpty { listOf("无 IPv4") }.joinToString(", ")

            tvHomeSummary.text = buildString {
                appendLine("系统：Android ${report.system.androidVersion} (API ${report.system.apiLevel})")
                appendLine("设备：${report.system.manufacturer} ${report.system.model} | HW=${report.system.hardware}")
                appendLine("逻辑分辨率：${report.display.logicalResolution}")
                appendLine("实际窗口：${report.display.currentWindowSize}")
                appendLine("可用区域：${report.display.usableDisplayArea}")
                appendLine("网络：${report.network.activeNetworkType} | Wi-Fi=${report.network.wifiState}")
                appendLine("IPv4：$ipSummary")
                appendLine("H.264 解码器声明：硬件 $avcHwDecoders 个 / 共 $avcTotalDecoders 个")
                append("OpenGL ES：${report.system.gpuRenderer}")
            }

            tvDiagnosticsReport.text = report.toReadableText()
            AppLog.info(
                "Diag",
                "车机检测完成：窗口=${report.display.currentWindowSize}，H.264 解码器(硬件 $avcHwDecoders/共 $avcTotalDecoders)，错误 ${report.errors.size} 条"
            )
        }
    }

    private fun saveAndApplyTheme(nightMode: Int) {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("night_mode", nightMode).apply()
        AppLog.info("Settings", "切换显示主题: nightMode=$nightMode")
        AppCompatDelegate.setDefaultNightMode(nightMode)
        recreate()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        etHeadunitName.setText(prefs.getString("headunit_name", "艾瑞泽8车机"))
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        val name = etHeadunitName.text.toString().trim().ifEmpty { "艾瑞泽8车机" }
        prefs.edit().putString("headunit_name", name).apply()
        AppLog.info("Settings", "保存车机名称: $name")
        Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
    }
}
