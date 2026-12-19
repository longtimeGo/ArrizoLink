package com.arrizolink.mobile

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.arrizolink.protocol.ConnectionState
import com.arrizolink.protocol.ProtocolConfig
import com.arrizolink.protocol.VideoPreset
import com.arrizolink.protocol.VideoSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var securityStore: MobileSecurityStore

    private var latestReport: DiagnosticReport? = null
    private var latestNetworkSnapshot: MobileNetworkSnapshot? = null
    private var latestServerSnapshot: ServerSnapshot = MobileLinkService.latestSnapshot
    private var pendingSafContent: String? = null

    private lateinit var rootContainer: View
    private lateinit var panelHome: View
    private lateinit var panelPerfTest: View
    private lateinit var panelDiagnostics: View
    private lateinit var panelLogs: View
    private lateinit var panelSettings: View

    private lateinit var btnTabHome: Button
    private lateinit var btnTabPerf: Button
    private lateinit var btnTabDiagnostics: Button
    private lateinit var btnTabLogs: Button
    private lateinit var btnTabSettings: Button

    private lateinit var cardPendingPairing: View
    private lateinit var tvPendingPairingInfo: TextView
    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvNetworkCandidates: TextView
    private lateinit var tvPairingCodeDisplay: TextView
    private lateinit var tvTrustedDevices: TextView
    private lateinit var tvSessionMetrics: TextView
    private lateinit var tvPerfTestSummary: TextView
    private lateinit var tvCastStatus: TextView
    private lateinit var tvCastMetrics: TextView
    private lateinit var rgCastPreset: RadioGroup
    private lateinit var cbLockLandscape: CheckBox
    private lateinit var btnStartCast: Button
    private lateinit var btnStopCast: Button

    private lateinit var tvDiagnosticsReport: TextView
    private lateinit var tvExportHint: TextView
    private lateinit var tvLogContent: TextView
    private lateinit var scrollLogs: ScrollView
    private lateinit var etDeviceName: EditText
    private lateinit var etControlPort: EditText
    private lateinit var etDataPort: EditText
    private lateinit var etDiscoveryPort: EditText
    private lateinit var rgVideoPreset: RadioGroup

    private val requestMediaProjection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val preset = selectedCastPreset()
            val lockLandscape = cbLockLandscape.isChecked && Settings.canDrawOverlays(this)
            AppLog.info("Cast", "用户已授予 MediaProjection 权限，启动前台投屏服务 (画质=${preset.label}, 锁定横屏=$lockLandscape)")
            ScreenCaptureService.startCast(this, result.resultCode, data, preset, lockLandscape)
        } else {
            AppLog.warn("Cast", "用户取消了 MediaProjection 屏幕采集授权")
            Toast.makeText(this, "已取消屏幕采集授权", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            AppLog.warn("Perm", "未授予通知权限，前台服务通知可能不可见")
        }
        startLinkServiceNow()
    }

    private val createJsonDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val content = pendingSafContent
        pendingSafContent = null
        if (uri != null && content != null) {
            ReportExporter.writeToUri(this, uri, content)
                .onSuccess {
                    AppLog.info("Export", "已通过文件选择器保存 JSON")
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
                    AppLog.info("Export", "已通过文件选择器保存 TXT")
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
        // Android 15/16 (targetSdk 36) 默认强制 Edge-to-Edge：统一通过 WindowInsetsCompat 动态适配安全区
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        securityStore = MobileSecurityStore(this)

        bindViews()
        applyWindowInsetsSafely()
        setupNavigation()
        setupActions()
        loadSettings()

        AppLog.setListener { text ->
            runOnUiThread {
                tvLogContent.text = text
                scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
            }
        }
        MobileLinkService.stateListener = { snapshot ->
            runOnUiThread {
                latestServerSnapshot = snapshot
                renderServerState(snapshot)
            }
        }
        ScreenCaptureService.videoStateListener = { state, stats, msg ->
            runOnUiThread {
                renderCastState(state, stats, msg)
            }
        }

        AppLog.info("App", "ArrizoLink 手机端启动 (${BuildConfig.VERSION_NAME}, P03)")
        renderServerState(MobileLinkService.latestSnapshot)
        renderCastState(ScreenCaptureService.currentVideoState, ScreenCaptureService.latestVideoStats, null)
        refreshNetworkInfo()

        rootContainer.post { runDiagnostics() }
    }

    override fun onDestroy() {
        AppLog.setListener(null)
        MobileLinkService.stateListener = null
        ScreenCaptureService.videoStateListener = null
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        panelHome = findViewById(R.id.panelHome)
        panelPerfTest = findViewById(R.id.panelPerfTest)
        panelDiagnostics = findViewById(R.id.panelDiagnostics)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        btnTabHome = findViewById(R.id.btnTabHome)
        btnTabPerf = findViewById(R.id.btnTabPerf)
        btnTabDiagnostics = findViewById(R.id.btnTabDiagnostics)
        btnTabLogs = findViewById(R.id.btnTabLogs)
        btnTabSettings = findViewById(R.id.btnTabSettings)

        cardPendingPairing = findViewById(R.id.cardPendingPairing)
        tvPendingPairingInfo = findViewById(R.id.tvPendingPairingInfo)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        tvNetworkCandidates = findViewById(R.id.tvNetworkCandidates)
        tvPairingCodeDisplay = findViewById(R.id.tvPairingCodeDisplay)
        tvTrustedDevices = findViewById(R.id.tvTrustedDevices)
        tvSessionMetrics = findViewById(R.id.tvSessionMetrics)
        tvPerfTestSummary = findViewById(R.id.tvPerfTestSummary)
        tvCastStatus = findViewById(R.id.tvCastStatus)
        tvCastMetrics = findViewById(R.id.tvCastMetrics)
        rgCastPreset = findViewById(R.id.rgCastPreset)
        cbLockLandscape = findViewById(R.id.cbLockLandscape)
        btnStartCast = findViewById(R.id.btnStartCast)
        btnStopCast = findViewById(R.id.btnStopCast)

        tvDiagnosticsReport = findViewById(R.id.tvDiagnosticsReport)
        tvExportHint = findViewById(R.id.tvExportHint)
        tvLogContent = findViewById(R.id.tvLogContent)
        scrollLogs = findViewById(R.id.scrollLogs)
        etDeviceName = findViewById(R.id.etDeviceName)
        etControlPort = findViewById(R.id.etControlPort)
        etDataPort = findViewById(R.id.etDataPort)
        etDiscoveryPort = findViewById(R.id.etDiscoveryPort)
        rgVideoPreset = findViewById(R.id.rgVideoPreset)
    }

    /**
     * 动态处理顶部状态栏、原子岛/挖孔区（displayCutout）、底部手势/三键导航栏及软键盘 IME Insets。
     * 记录原始 padding 避免多次回调导致 Insets 重复叠加，且不硬编码状态栏高度。
     */
    private fun applyWindowInsetsSafely() {
        val headerBar = findViewById<View>(R.id.headerBar)
        val contentContainer = findViewById<View>(R.id.contentContainer)
        val bottomNavBar = findViewById<View>(R.id.bottomNavBar)

        val headerInitLeft = headerBar.paddingLeft
        val headerInitTop = headerBar.paddingTop
        val headerInitRight = headerBar.paddingRight
        val headerInitBottom = headerBar.paddingBottom

        val navInitLeft = bottomNavBar.paddingLeft
        val navInitTop = bottomNavBar.paddingTop
        val navInitRight = bottomNavBar.paddingRight
        val navInitBottom = bottomNavBar.paddingBottom

        // 深色主题下将状态栏与导航栏图标设为浅色高对比度
        WindowInsetsControllerCompat(window, rootContainer).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, windowInsets ->
            val topSafe = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())

            headerBar.setPadding(
                headerInitLeft + topSafe.left,
                headerInitTop + topSafe.top,
                headerInitRight + topSafe.right,
                headerInitBottom
            )

            // 软键盘弹出时为内容区留出 IME 高度并隐藏底部导航栏安全区叠加，避免遮挡输入框
            if (imeVisible) {
                contentContainer.setPadding(topSafe.left, 0, topSafe.right, ime.bottom)
                bottomNavBar.visibility = View.GONE
            } else {
                contentContainer.setPadding(topSafe.left, 0, topSafe.right, 0)
                bottomNavBar.visibility = View.VISIBLE
                bottomNavBar.setPadding(
                    navInitLeft + navBars.left,
                    navInitTop,
                    navInitRight + navBars.right,
                    navInitBottom + navBars.bottom
                )
            }
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun setupNavigation() {
        btnTabHome.setOnClickListener { switchTab(0) }
        btnTabPerf.setOnClickListener { switchTab(1) }
        btnTabDiagnostics.setOnClickListener { switchTab(2) }
        btnTabLogs.setOnClickListener { switchTab(3) }
        btnTabSettings.setOnClickListener { switchTab(4) }
    }

    private fun switchTab(index: Int) {
        panelHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelPerfTest.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelDiagnostics.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelLogs.visibility = if (index == 3) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 4) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.accent_blue)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(btnTabHome, btnTabPerf, btnTabDiagnostics, btnTabLogs, btnTabSettings)
        tabs.forEachIndexed { idx, btn ->
            btn.setTextColor(if (idx == index) activeColor else idleColor)
        }
    }

    private fun setupActions() {
        findViewById<Button>(R.id.btnStartServer).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startLinkServiceNow()
            }
        }
        findViewById<Button>(R.id.btnStopServer).setOnClickListener {
            ScreenCaptureService.stopCast(this)
            MobileLinkService.stopService(this)
        }
        cbLockLandscape.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("lock_landscape_on_cast", isChecked)
                .apply()
            if (isChecked && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请授予悬浮窗权限以启用投屏自动横屏锁定", Toast.LENGTH_LONG).show()
                try {
                    val overlayIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(overlayIntent)
                } catch (e: Exception) {
                    AppLog.warn("Perm", "打开悬浮窗权限设置失败: ${e.message}")
                }
            }
        }
        btnStartCast.setOnClickListener {
            val server = MobileLinkService.activeServerInstance
            if (server == null || !server.isClientConnected()) {
                Toast.makeText(this, "请先启动连接服务并等待车机连接成功", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            requestMediaProjection.launch(pm.createScreenCaptureIntent())
        }
        btnStopCast.setOnClickListener {
            ScreenCaptureService.stopCast(this)
        }
        findViewById<Button>(R.id.btnRefreshNet).setOnClickListener {
            refreshNetworkInfo()
        }
        findViewById<Button>(R.id.btnCopyAddress).setOnClickListener {
            val ip = latestNetworkSnapshot?.primaryIp
            val port = readPort(etControlPort, ProtocolConfig.DEFAULT_CONTROL_PORT)
            if (ip.isNullOrBlank()) {
                Toast.makeText(this, "未检测到可用 IPv4 地址", Toast.LENGTH_SHORT).show()
            } else {
                ReportExporter.copyToClipboard(this, "ArrizoLinkAddress", "$ip:$port")
                Toast.makeText(this, "已复制: $ip:$port", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnGeneratePairCode).setOnClickListener {
            val server = MobileLinkService.activeServerInstance
            if (server == null || !server.isRunning()) {
                Toast.makeText(this, "请先启动连接服务", Toast.LENGTH_SHORT).show()
            } else {
                server.issuePairingCode()
            }
        }
        findViewById<Button>(R.id.btnApprovePairing).setOnClickListener {
            MobileLinkService.activeServerInstance?.respondToPendingPairing(true)
        }
        findViewById<Button>(R.id.btnRejectPairing).setOnClickListener {
            MobileLinkService.activeServerInstance?.respondToPendingPairing(false)
        }
        findViewById<Button>(R.id.btnDisconnectClient).setOnClickListener {
            MobileLinkService.activeServerInstance?.disconnectCurrentClient()
        }
        findViewById<Button>(R.id.btnClearTrustedDevices).setOnClickListener {
            securityStore.clearAllTrustedDevices()
            MobileLinkService.activeServerInstance?.disconnectCurrentClient()
            AppLog.info("Security", "已清空全部已配对车机记录")
            renderServerState(latestServerSnapshot)
            Toast.makeText(this, "已解除全部车机信任", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnGoPerfTest).setOnClickListener { switchTab(1) }

        // 通信测试页按钮
        findViewById<Button>(R.id.btnSendTestMsg).setOnClickListener {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            MobileLinkService.activeServerInstance?.sendTestMessage("来自手机端测试消息 ($ts)")
                ?: Toast.makeText(this, "请先启动服务并连接车机", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnRtt20).setOnClickListener {
            MobileLinkService.activeServerInstance?.startRttTest(20)
                ?: Toast.makeText(this, "请先启动服务并连接车机", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnRtt100).setOnClickListener {
            MobileLinkService.activeServerInstance?.startRttTest(100)
                ?: Toast.makeText(this, "请先启动服务并连接车机", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnStopTests).setOnClickListener {
            MobileLinkService.activeServerInstance?.stopRttTest()
            MobileLinkService.activeServerInstance?.stopSpeedTest()
        }
        findViewById<Button>(R.id.btnCopyPerfReport).setOnClickListener {
            ReportExporter.copyToClipboard(this, "ArrizoLinkMobilePerf", buildPerfReportText())
            Toast.makeText(this, "通信测试报告已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnExportPerfJson).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_p02_comm", "json")
            ReportExporter.saveToAppDirectory(this, name, buildPerfReportJson())
                .onSuccess {
                    AppLog.info("Export", "手机端 P02 通信 JSON 已保存: ${it.absolutePath}")
                    Toast.makeText(this, "已导出至 ${it.name}", Toast.LENGTH_SHORT).show()
                }
                .onFailure { Toast.makeText(this, "导出失败: ${it.message}", Toast.LENGTH_LONG).show() }
        }
        findViewById<Button>(R.id.btnExportPerfTxt).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_p02_comm", "txt")
            ReportExporter.saveToAppDirectory(this, name, buildPerfReportText())
                .onSuccess {
                    AppLog.info("Export", "手机端 P02 通信 TXT 已保存: ${it.absolutePath}")
                    Toast.makeText(this, "已导出至 ${it.name}", Toast.LENGTH_SHORT).show()
                }
                .onFailure { Toast.makeText(this, "导出失败: ${it.message}", Toast.LENGTH_LONG).show() }
        }

        // P01 能力检测页按钮
        findViewById<Button>(R.id.btnRunDetect).setOnClickListener { runDiagnostics() }
        findViewById<Button>(R.id.btnCopyReport).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            if (ReportExporter.copyToClipboard(this, "ArrizoLinkMobileReport", report.toReadableText())) {
                Toast.makeText(this, "检测报告已复制", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnExportJsonApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "json")
            ReportExporter.saveToAppDirectory(this, name, report.toJsonString())
                .onSuccess {
                    tvExportHint.text = "JSON 已保存至: ${it.absolutePath}"
                    Toast.makeText(this, "JSON 导出成功", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnExportTxtApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_report", "txt")
            ReportExporter.saveToAppDirectory(this, name, report.toReadableText())
                .onSuccess {
                    tvExportHint.text = "TXT 已保存至: ${it.absolutePath}"
                    Toast.makeText(this, "TXT 导出成功", Toast.LENGTH_SHORT).show()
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
        findViewById<Button>(R.id.btnExportWifiJson).setOnClickListener {
            val netSnap = latestNetworkSnapshot ?: NetworkHelper.inspect(this)
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_wifi", "json")
            val json = NetworkHelper.buildWifiDiagnosticReportJson(netSnap, latestServerSnapshot)
            ReportExporter.saveToAppDirectory(this, name, json)
                .onSuccess {
                    tvExportHint.text = "Wi-Fi 诊断 JSON 已保存: ${it.absolutePath}"
                    Toast.makeText(this, "Wi-Fi JSON 导出成功", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnExportWifiTxt).setOnClickListener {
            val netSnap = latestNetworkSnapshot ?: NetworkHelper.inspect(this)
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_wifi", "txt")
            val txt = NetworkHelper.buildWifiDiagnosticReportText(netSnap, latestServerSnapshot)
            ReportExporter.saveToAppDirectory(this, name, txt)
                .onSuccess {
                    tvExportHint.text = "Wi-Fi 诊断 TXT 已保存: ${it.absolutePath}"
                    Toast.makeText(this, "Wi-Fi TXT 导出成功", Toast.LENGTH_SHORT).show()
                }
        }

        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            ReportExporter.copyToClipboard(this, "ArrizoLinkMobileLogs", AppLog.getAllText())
            Toast.makeText(this, "运行日志已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnExportLogsTxt).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_mobile_event_log", "txt")
            ReportExporter.saveToAppDirectory(this, name, AppLog.getAllText())
                .onSuccess {
                    Toast.makeText(this, "连续日志已导出: ${it.name}", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener { AppLog.clear() }
        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener { saveSettings() }
    }

    private fun selectedCastPreset(): VideoPreset = when (rgCastPreset.checkedRadioButtonId) {
        R.id.rbCast360p -> VideoPreset.P360
        R.id.rbCast480p -> VideoPreset.P480
        R.id.rbCast1080p -> VideoPreset.P1080
        else -> VideoPreset.P720
    }

    private fun renderCastState(state: VideoSessionState, stats: MobileVideoStats, notice: String?) {
        val casting = state == VideoSessionState.STARTING ||
            state == VideoSessionState.STREAMING ||
            state == VideoSessionState.PAUSED
        btnStartCast.isEnabled = !casting
        btnStopCast.isEnabled = casting
        tvCastStatus.text = buildString {
            append("投屏状态：${state.displayName}")
            if (stats.streamingDurationSec > 0) {
                append(" | 已持续 ${stats.streamingDurationSec}s")
            }
            if (!notice.isNullOrBlank()) {
                append("\n提示：$notice")
            }
        }
        tvCastMetrics.text = buildString {
            appendLine("编码器：${stats.encoderName.ifBlank { "-" }} | 实际分辨率：${stats.width}x${stats.height}")
            appendLine(
                "实际帧率：${String.format(Locale.US, "%.1f", stats.actualFps)} FPS | 发送码率：${
                    String.format(Locale.US, "%.2f", stats.actualSendBitrateMbps)
                } Mbps | 编码耗时：${String.format(Locale.US, "%.1f", stats.avgEncodeMs)} ms"
            )
            append(
                "已编码帧：${stats.encodedFrames} | 关键帧：${stats.keyFrameCount} | 队列：${stats.sendQueueDepth} | 丢弃：${stats.droppedFrames}"
            )
        }
    }

    private fun startLinkServiceNow() {
        val ctrlPort = readPort(etControlPort, ProtocolConfig.DEFAULT_CONTROL_PORT)
        val dataPort = readPort(etDataPort, ProtocolConfig.DEFAULT_DATA_PORT)
        val discPort = readPort(etDiscoveryPort, ProtocolConfig.DEFAULT_DISCOVERY_PORT)
        MobileLinkService.startService(this, ctrlPort, dataPort, discPort)
        refreshNetworkInfo()
    }

    private fun refreshNetworkInfo() {
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) { NetworkHelper.inspect(this@MainActivity) }
            latestNetworkSnapshot = snap
            val lines = if (snap.candidates.isEmpty()) {
                "当前网络：${snap.activeNetworkSummary}\n候选 IPv4：未检测到（请开启手机个人热点或连接局域网 Wi-Fi）"
            } else {
                buildString {
                    appendLine("当前网络：${snap.activeNetworkSummary}")
                    appendLine("候选 IPv4 地址（车机端手动连接可任选其一）：")
                    snap.candidates.forEach { appendLine("• ${it.displayLabel()}") }
                }.trimEnd()
            }
            tvNetworkCandidates.text = lines
        }
    }

    private fun renderServerState(s: ServerSnapshot) {
        tvConnectionStatus.text = buildString {
            appendLine("服务状态：${if (s.running) "运行中 (TLS 加密)" else "已停止"} | 会话：${s.connectionState.displayName}")
            appendLine("端口：控制 ${s.controlPort} / 数据 ${s.dataPort} / 发现 UDP ${s.discoveryPort}")
            if (s.certFingerprintShort.isNotBlank()) {
                append("TLS 证书短指纹：${s.certFingerprintShort}")
            }
            if (!s.lastError.isNullOrBlank()) {
                append("\n最近提示：${s.lastError}")
            }
        }

        val pending = s.pendingPairing
        if (pending != null) {
            cardPendingPairing.visibility = View.VISIBLE
            tvPendingPairingInfo.text =
                "设备名称：${pending.deviceName}\n来源 IP：${pending.remoteIp}\nTLS 证书指纹：${pending.certFingerprintShort}\n请确认该车机为你本人车辆后再点击信任。"
        } else {
            cardPendingPairing.visibility = View.GONE
        }

        tvPairingCodeDisplay.text = if (!s.activePairingCode.isNullOrBlank()) {
            "短时配对码：${s.activePairingCode}（剩余 ${s.pairingCodeTtlSec}s，仅用于首次配对）"
        } else {
            "短时配对码：未生成或已过期（首次连接时点击下方生成）"
        }

        val trustedList = securityStore.listTrustedDevices()
        tvTrustedDevices.text = if (trustedList.isEmpty()) {
            "已配对可信车机：无"
        } else {
            buildString {
                appendLine("已配对可信车机（Keystore 加密存储，共 ${trustedList.size} 台）：")
                trustedList.forEach { d ->
                    val status = if (s.connectedDeviceId == d.deviceId && s.connectionState == ConnectionState.CONNECTED) "在线" else "离线"
                    val timeStr = if (d.lastConnectedAtMs > 0) SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(d.lastConnectedAtMs)) else "-"
                    appendLine("• ${d.deviceName} [$status] | ID=${d.deviceId} | IP=${d.lastIp} | 最近=$timeStr")
                }
            }.trimEnd()
        }

        tvSessionMetrics.text = if (s.connectionState == ConnectionState.CONNECTED) {
            val durSec = if (s.connectedSinceElapsedMs > 0) (SystemClock.elapsedRealtime() - s.connectedSinceElapsedMs) / 1000L else 0L
            val hbAgo = if (s.lastHeartbeatMs > 0) (SystemClock.elapsedRealtime() - s.lastHeartbeatMs) / 1000L else -1L
            buildString {
                appendLine("当前连接车机：${s.connectedDeviceName ?: "未知"} (${s.connectedRemoteIp ?: ""})")
                appendLine("连接持续时长：${durSec}s | 当前 RTT：${String.format(Locale.US, "%.1f", s.lastRttMs)} ms")
                appendLine("最近心跳：${if (hbAgo >= 0) "${hbAgo}s 前" else "无"}")
                append("累计流量：发送 ${DiagnosticReport.formatBytes(s.bytesSent)} / 接收 ${DiagnosticReport.formatBytes(s.bytesReceived)}")
            }
        } else {
            "当前无已连接车机 | 累计流量：发送 ${DiagnosticReport.formatBytes(s.bytesSent)} / 接收 ${DiagnosticReport.formatBytes(s.bytesReceived)}"
        }

        tvPerfTestSummary.text = buildPerfReportText()
    }

    private fun buildPerfReportText(): String {
        val s = latestServerSnapshot
        val durSec = if (s.connectionState == ConnectionState.CONNECTED && s.connectedSinceElapsedMs > 0) {
            (SystemClock.elapsedRealtime() - s.connectedSinceElapsedMs) / 1000L
        } else 0L
        val startStr = if (s.connectedSinceWallMs > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(s.connectedSinceWallMs))
        } else "-"
        return buildString {
            appendLine("=== ArrizoLink P02.1 手机端通信与稳定性报告 (${BuildConfig.VERSION_NAME}) ===")
            appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("连接状态: ${s.connectionState.displayName} | 车机: ${s.connectedDeviceName ?: "无"} (${s.connectedRemoteIp ?: "-"})")
            appendLine("连接开始: $startStr | 持续时长: ${durSec}s")
            appendLine("心跳统计: 发 ${s.heartbeatsSent} / 收 ${s.heartbeatsReceived} / 超时 ${s.heartbeatTimeouts} | TLS认证异常: ${s.tlsAuthErrorCount}")
            appendLine("最近断开原因: ${s.lastDisconnectReason.ifBlank { "无" }}")
            appendLine("累计字节: 发送 ${s.bytesSent} B / 接收 ${s.bytesReceived} B")
            appendLine()
            val rtt = s.lastRttSummary
            if (rtt != null) {
                appendLine("[RTT 延迟测试]")
                appendLine("成功: ${rtt.successCount}/${rtt.totalSent} (成功率 ${String.format(Locale.US, "%.1f", rtt.successRatePercent)}%, 超时 ${rtt.timeoutCount})")
                appendLine("Min=${String.format(Locale.US, "%.2f", rtt.minMs)}ms | Avg=${String.format(Locale.US, "%.2f", rtt.avgMs)}ms | P95=${String.format(Locale.US, "%.2f", rtt.p95Ms)}ms | Max=${String.format(Locale.US, "%.2f", rtt.maxMs)}ms")
            } else {
                appendLine("[RTT 延迟测试] 尚未执行")
            }
            appendLine()
            val sp = s.lastSpeedTestResult
            if (sp != null) {
                appendLine("[吞吐量测试]")
                appendLine("方向: ${sp.direction} | 目标: ${sp.targetMbps} Mbps | 完成: ${sp.completed}")
                appendLine("发送端实测: ${String.format(Locale.US, "%.2f", sp.actualSendMbps)} Mbps | 接收端实测: ${String.format(Locale.US, "%.2f", sp.actualReceiveMbps)} Mbps")
                appendLine("平均: ${String.format(Locale.US, "%.2f", sp.avgMbps)} Mbps | 峰值: ${String.format(Locale.US, "%.2f", sp.peakMbps)} Mbps")
                appendLine("接收字节: ${sp.receivedBytes} B | 时长: ${sp.durationMs} ms | 序列异常: ${sp.sequenceAnomalies} | CRC 错误: ${sp.crcErrors}")
                appendLine("测试期间控制通道心跳超时: ${sp.controlHeartbeatTimeoutsDuringTest}")
            } else {
                appendLine("[吞吐量测试] 尚未执行（连接后可在车机端发起 2~20Mbps 双向测速）")
            }
        }
    }

    private fun buildPerfReportJson(): String {
        val s = latestServerSnapshot
        return JSONObject().apply {
            put("collectedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("appVersion", BuildConfig.VERSION_NAME)
            put("deviceRole", "mobile")
            put("connectionState", s.connectionState.name)
            put("connectedDeviceName", s.connectedDeviceName ?: "")
            put("connectedSinceWallMs", s.connectedSinceWallMs)
            put("heartbeatsSent", s.heartbeatsSent)
            put("heartbeatsReceived", s.heartbeatsReceived)
            put("heartbeatTimeouts", s.heartbeatTimeouts)
            put("tlsAuthErrorCount", s.tlsAuthErrorCount)
            put("lastDisconnectReason", s.lastDisconnectReason)
            put("bytesSent", s.bytesSent)
            put("bytesReceived", s.bytesReceived)
            s.lastRttSummary?.let { rtt ->
                put("rttTest", JSONObject().apply {
                    put("totalSent", rtt.totalSent)
                    put("successCount", rtt.successCount)
                    put("timeoutCount", rtt.timeoutCount)
                    put("minMs", rtt.minMs)
                    put("avgMs", rtt.avgMs)
                    put("p95Ms", rtt.p95Ms)
                    put("maxMs", rtt.maxMs)
                    put("successRatePercent", rtt.successRatePercent)
                })
            }
            s.lastSpeedTestResult?.let { put("speedTest", MobileCommServer.throughputResultToJson(it)) }
        }.toString(2)
    }

    private fun runDiagnostics() {
        uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                DeviceDiagnostics.collect(this@MainActivity, rootContainer)
            }
            val netSnap = withContext(Dispatchers.IO) { NetworkHelper.inspect(this@MainActivity) }
            latestReport = report
            latestNetworkSnapshot = netSnap
            tvDiagnosticsReport.text = report.toReadableText() + "\n\n" +
                NetworkHelper.buildWifiDiagnosticReportText(netSnap, latestServerSnapshot)
        }
    }

    private fun readPort(editText: EditText, fallback: Int): Int {
        val parsed = editText.text.toString().trim().toIntOrNull()
        return if (parsed != null && parsed in 1024..65535) parsed else fallback
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
        val defaultName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        etDeviceName.setText(prefs.getString("device_name", defaultName))
        etControlPort.setText(prefs.getInt("control_port", ProtocolConfig.DEFAULT_CONTROL_PORT).toString())
        etDataPort.setText(prefs.getInt("data_port", ProtocolConfig.DEFAULT_DATA_PORT).toString())
        etDiscoveryPort.setText(prefs.getInt("discovery_port", ProtocolConfig.DEFAULT_DISCOVERY_PORT).toString())
        when (prefs.getString("video_preset", "720p")) {
            "480p" -> rgVideoPreset.check(R.id.rbPreset480p)
            "1080p" -> rgVideoPreset.check(R.id.rbPreset1080p)
            else -> rgVideoPreset.check(R.id.rbPreset720p)
        }
        cbLockLandscape.isChecked = prefs.getBoolean("lock_landscape_on_cast", false)
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
        val name = etDeviceName.text.toString().trim().ifEmpty { "${Build.MANUFACTURER} ${Build.MODEL}" }
        val ctrl = readPort(etControlPort, ProtocolConfig.DEFAULT_CONTROL_PORT)
        val data = readPort(etDataPort, ProtocolConfig.DEFAULT_DATA_PORT)
        val disc = readPort(etDiscoveryPort, ProtocolConfig.DEFAULT_DISCOVERY_PORT)
        val preset = when (rgVideoPreset.checkedRadioButtonId) {
            R.id.rbPreset480p -> "480p"
            R.id.rbPreset1080p -> "1080p"
            else -> "720p"
        }
        prefs.edit()
            .putString("device_name", name)
            .putInt("control_port", ctrl)
            .putInt("data_port", data)
            .putInt("discovery_port", disc)
            .putString("video_preset", preset)
            .apply()
        AppLog.info("Settings", "已保存手机端设置: 名称=$name, 端口=$ctrl/$data/$disc")
        Toast.makeText(this, "设置已保存（重启服务后端口生效）", Toast.LENGTH_SHORT).show()
    }
}
