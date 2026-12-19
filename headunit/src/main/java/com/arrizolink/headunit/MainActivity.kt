package com.arrizolink.headunit

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.arrizolink.protocol.ConnectionState
import com.arrizolink.protocol.ProtocolConfig
import com.arrizolink.protocol.VideoSessionState
import com.arrizolink.protocol.WifiBandUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val h264Tester = H264LocalDecodeTester()
    private var h264Job: Job? = null

    private lateinit var securityStore: HeadunitSecurityStore
    private lateinit var commClient: HeadunitCommClient

    private var latestReport: HeadunitDiagnosticReport? = null
    private var latestH264Result: H264DecodeTestResult? = null
    private var latestClientSnapshot: ClientSnapshot = ClientSnapshot()
    private var latestNetSnapshot: HeadunitNetworkSnapshot? = null
    private var pendingSafContent: String? = null
    private var surfaceReady = false
    private var touchEventCount = 0
    private var latestTouchSummary = "尚未触发触摸检测"

    // 后台低频内存采样缓存（45s 周期），严禁在主线程或 3s 心跳回调中调用 Debug.getMemoryInfo()
    private data class MemorySample(
        val time: String,
        val javaHeapUsedMb: Double,
        val javaHeapMaxMb: Double,
        val pssMb: Double? // 系统不支持或 memtrack 失败时为 null（显示“未知”）
    )

    private var memorySamplerJob: Job? = null
    @Volatile private var latestMemorySample: MemorySample? = null
    private val memoryHistoryLock = Any()
    private val memoryHistory = ArrayDeque<MemorySample>(30)
    private val lifecycleLock = Any()
    private val lifecycleEvents = ArrayDeque<String>(40)

    private lateinit var rootContainer: View
    private lateinit var panelHome: View
    private lateinit var panelCast: View
    private lateinit var panelPerfTest: View
    private lateinit var panelDiagnostics: View
    private lateinit var panelLogs: View
    private lateinit var panelSettings: View

    private lateinit var btnNavHome: Button
    private lateinit var btnNavCast: Button
    private lateinit var btnNavPerf: Button
    private lateinit var btnNavDiagnostics: Button
    private lateinit var btnNavLogs: Button
    private lateinit var btnNavSettings: Button

    private lateinit var castVideoContainer: View
    private lateinit var castSurfaceView: SurfaceView
    private lateinit var tvCastHeaderStatus: TextView
    private lateinit var tvCastEmptyHint: TextView
    private lateinit var tvCastOverlayStats: TextView
    private lateinit var btnToggleCastStats: Button
    private var showCastStatsOverlay = true
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    // 缓存已渲染的发现设备签名，避免每秒视频统计回调重复销毁/重建首页按钮导致主线程 Davey 卡顿
    private var lastRenderedDiscoveryKey: String = ""

    private lateinit var tvWindowBadge: TextView
    private lateinit var tvHeadunitConnectionStatus: TextView
    private lateinit var tvHeadunitNetInfo: TextView
    private lateinit var etPhoneIp: EditText
    private lateinit var etPhonePort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var tvDiscoveryHint: TextView
    private lateinit var containerDiscoveredDevices: LinearLayout

    private lateinit var rgSpeedDirection: RadioGroup
    private lateinit var rgSpeedRate: RadioGroup
    private lateinit var rgSpeedDuration: RadioGroup
    private lateinit var tvHuPerfReport: TextView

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
    private lateinit var etHuDiscoveryPort: EditText
    private lateinit var cbKeepConnOnHome: CheckBox

    private val requestLocationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLog.info("Perm", "车机位置权限（仅用于读取 Wi-Fi SSID/扫描列表）授权结果: $granted")
        refreshHeadunitNetwork()
        runDiagnostics()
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
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedNightMode()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        securityStore = HeadunitSecurityStore(this)
        commClient = HeadunitCommClient(this, securityStore) { snapshot ->
            runOnUiThread {
                latestClientSnapshot = snapshot
                renderClientState(snapshot)
            }
        }.apply {
            onVideoSizeChanged = { w, h ->
                runOnUiThread {
                    lastVideoWidth = w
                    lastVideoHeight = h
                    applyCastAspectRatio()
                }
            }
            onVideoAutoOpenRequested = {
                runOnUiThread {
                    switchTab(1)
                }
            }
        }

        bindViews()
        setupNavigation()
        setupCastSurface()
        setupSurfaceAndTouchProbe()
        setupActions()
        loadSettings()

        AppLog.setListener { text ->
            runOnUiThread {
                // 仅在日志页可见时刷新长文本，避免投屏期间在主线程频繁排版整页日志
                if (panelLogs.visibility == View.VISIBLE) {
                    tvLogContent.text = text
                    scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        AppLog.info("App", "ArrizoLink 车机端启动 (${BuildConfig.VERSION_NAME}, P03)")
        recordLifecycleEvent("Activity.onCreate")

        renderClientState(latestClientSnapshot)

        // 优先渲染主界面：将 Keystore 解密读取、网络探测、首次诊断及后台内存采样全部异步执行，避免启动卡顿
        uiScope.launch {
            val recent = withContext(Dispatchers.IO) { securityStore.findMostRecent() }
            if (recent != null && recent.lastHostIp.isNotBlank() && etPhoneIp.text.isNullOrBlank()) {
                etPhoneIp.setText(recent.lastHostIp)
                etPhonePort.setText(recent.lastControlPort.toString())
            }
        }
        refreshHeadunitNetwork()
        startBackgroundMemorySampler()

        rootContainer.postDelayed({
            if (!isDestroyed) {
                tvWindowBadge.text = "窗口: ${rootContainer.width}x${rootContainer.height}"
                runDiagnostics(forceRefreshStatic = false)
            }
        }, 500L)
    }

    override fun onStart() {
        super.onStart()
        recordLifecycleEvent("Activity.onStart")
    }

    override fun onResume() {
        super.onResume()
        recordLifecycleEvent("Activity.onResume")
    }

    override fun onPause() {
        super.onPause()
        // 仅记录生命周期，不因原厂倒车影像/弹窗覆盖而销毁通信会话
        recordLifecycleEvent("Activity.onPause")
    }

    override fun onStop() {
        super.onStop()
        recordLifecycleEvent("Activity.onStop")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        recordLifecycleEvent("WindowFocus(hasFocus=$hasFocus)")
        // 原厂弹窗/倒车影像/启动发动机提示退出后窗口重获焦点时，主动请求一帧 IDR 防止短暂花屏
        if (hasFocus && latestClientSnapshot.videoState == VideoSessionState.STREAMING) {
            commClient.requestKeyFrame("车机窗口焦点恢复")
        }
    }

    override fun onDestroy() {
        recordLifecycleEvent("Activity.onDestroy")
        memorySamplerJob?.cancel()
        memorySamplerJob = null
        stopH264Test()
        commClient.destroy()
        AppLog.setListener(null)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun recordLifecycleEvent(event: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$ts $event"
        synchronized(lifecycleLock) {
            if (lifecycleEvents.size >= 40) lifecycleEvents.removeFirst()
            lifecycleEvents.addLast(line)
        }
        AppLog.info("Lifecycle", event)
    }

    /**
     * 后台低频内存采样（每 45 秒一次）：严格区分 Java Heap 与 PSS，避免高频触发 memtrack 日志刷屏。
     */
    private fun startBackgroundMemorySampler() {
        memorySamplerJob?.cancel()
        memorySamplerJob = uiScope.launch(Dispatchers.IO) {
            delay(2_000L)
            var pssSupported = true
            while (isActive) {
                val rt = Runtime.getRuntime()
                val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
                val heapMaxMb = rt.maxMemory() / (1024.0 * 1024.0)
                val pssMb: Double? = if (pssSupported) {
                    try {
                        val mi = Debug.MemoryInfo()
                        Debug.getMemoryInfo(mi)
                        if (mi.totalPss > 0) mi.totalPss / 1024.0 else null
                    } catch (_: Exception) {
                        pssSupported = false
                        null
                    }
                } else null
                val sample = MemorySample(
                    time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()),
                    javaHeapUsedMb = heapUsedMb,
                    javaHeapMaxMb = heapMaxMb,
                    pssMb = pssMb
                )
                latestMemorySample = sample
                synchronized(memoryHistoryLock) {
                    if (memoryHistory.size >= 30) memoryHistory.removeFirst()
                    memoryHistory.addLast(sample)
                }
                delay(45_000L)
            }
        }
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
        panelCast = findViewById(R.id.panelCast)
        panelPerfTest = findViewById(R.id.panelPerfTest)
        panelDiagnostics = findViewById(R.id.panelDiagnostics)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        btnNavHome = findViewById(R.id.btnNavHome)
        btnNavCast = findViewById(R.id.btnNavCast)
        btnNavPerf = findViewById(R.id.btnNavPerf)
        btnNavDiagnostics = findViewById(R.id.btnNavDiagnostics)
        btnNavLogs = findViewById(R.id.btnNavLogs)
        btnNavSettings = findViewById(R.id.btnNavSettings)

        castVideoContainer = findViewById(R.id.castVideoContainer)
        castSurfaceView = findViewById(R.id.castSurfaceView)
        tvCastHeaderStatus = findViewById(R.id.tvCastHeaderStatus)
        tvCastEmptyHint = findViewById(R.id.tvCastEmptyHint)
        tvCastOverlayStats = findViewById(R.id.tvCastOverlayStats)
        btnToggleCastStats = findViewById(R.id.btnToggleCastStats)

        tvWindowBadge = findViewById(R.id.tvWindowBadge)
        tvHeadunitConnectionStatus = findViewById(R.id.tvHeadunitConnectionStatus)
        tvHeadunitNetInfo = findViewById(R.id.tvHeadunitNetInfo)
        etPhoneIp = findViewById(R.id.etPhoneIp)
        etPhonePort = findViewById(R.id.etPhonePort)
        etPairingCode = findViewById(R.id.etPairingCode)
        tvDiscoveryHint = findViewById(R.id.tvDiscoveryHint)
        containerDiscoveredDevices = findViewById(R.id.containerDiscoveredDevices)

        rgSpeedDirection = findViewById(R.id.rgSpeedDirection)
        rgSpeedRate = findViewById(R.id.rgSpeedRate)
        rgSpeedDuration = findViewById(R.id.rgSpeedDuration)
        tvHuPerfReport = findViewById(R.id.tvHuPerfReport)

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
        etHuDiscoveryPort = findViewById(R.id.etHuDiscoveryPort)
        cbKeepConnOnHome = findViewById(R.id.cbKeepConnOnHome)
    }

    private fun setupNavigation() {
        btnNavHome.setOnClickListener { switchTab(0) }
        btnNavCast.setOnClickListener { switchTab(1) }
        btnNavPerf.setOnClickListener { switchTab(2) }
        btnNavDiagnostics.setOnClickListener { switchTab(3) }
        btnNavLogs.setOnClickListener { switchTab(4) }
        btnNavSettings.setOnClickListener { switchTab(5) }

        findViewById<Button>(R.id.btnReturnHome).setOnClickListener {
            returnToOemLauncher()
        }
    }

    private fun switchTab(index: Int) {
        panelHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelCast.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelPerfTest.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelDiagnostics.visibility = if (index == 3) View.VISIBLE else View.GONE
        panelLogs.visibility = if (index == 4) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 5) View.VISIBLE else View.GONE

        val buttons = listOf(btnNavHome, btnNavCast, btnNavPerf, btnNavDiagnostics, btnNavLogs, btnNavSettings)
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
        when (index) {
            0 -> renderClientState(latestClientSnapshot)
            1 -> castVideoContainer.post { applyCastAspectRatio() }
            2 -> tvHuPerfReport.text = buildPerfReportText()
            4 -> {
                tvLogContent.text = AppLog.getAllText()
                scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun setupCastSurface() {
        castVideoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // 通过 post 调整 SurfaceView 尺寸，避免在 layout 阶段同步触发二次 requestLayout 警告
            castSurfaceView.post { applyCastAspectRatio() }
        }
        castSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                recordLifecycleEvent("CastSurface.created(${castSurfaceView.width}x${castSurfaceView.height})")
                commClient.attachVideoSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                recordLifecycleEvent("CastSurface.changed(${width}x${height})")
                commClient.attachVideoSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                recordLifecycleEvent("CastSurface.destroyed")
                // 仅分离视频渲染 Surface，绝不销毁底层通信会话
                commClient.detachVideoSurface()
            }
        })
    }

    /**
     * 按视频实际宽高比在 1533x720 可用容器内居中缩放 SurfaceView，不拉伸、不裁切重要画面。
     */
    private fun applyCastAspectRatio() {
        val cw = castVideoContainer.width
        val ch = castVideoContainer.height
        val vw = lastVideoWidth
        val vh = lastVideoHeight
        if (cw <= 0 || ch <= 0 || vw <= 0 || vh <= 0) return

        val containerRatio = cw.toDouble() / ch.toDouble()
        val videoRatio = vw.toDouble() / vh.toDouble()
        val targetW: Int
        val targetH: Int
        if (videoRatio > containerRatio) {
            targetW = cw
            targetH = (cw / videoRatio).toInt().coerceIn(1, ch)
        } else {
            targetH = ch
            targetW = (ch * videoRatio).toInt().coerceIn(1, cw)
        }
        val lp = castSurfaceView.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            castSurfaceView.layoutParams = lp
        }
    }

    private fun returnToOemLauncher() {
        val keepConn = cbKeepConnOnHome.isChecked
        AppLog.info("App", "返回原厂桌面（保持后台通信=$keepConn，不抢占原厂桌面）")
        stopH264Test()
        if (!keepConn) {
            commClient.disconnect(manual = true)
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(homeIntent)
        } catch (e: Exception) {
            AppLog.warn("App", "拉起 HOME Intent 失败，回退 moveTaskToBack: ${e.message}")
            moveTaskToBack(true)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSurfaceAndTouchProbe() {
        surfaceH264Preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                tvSurfaceSize.text = "Surface: ${surfaceH264Preview.width}x${surfaceH264Preview.height}"
                recordLifecycleEvent("Surface.created(${surfaceH264Preview.width}x${surfaceH264Preview.height})")
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceReady = true
                tvSurfaceSize.text = "Surface: ${width}x${height}"
                recordLifecycleEvent("Surface.changed(${width}x${height})")
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                recordLifecycleEvent("Surface.destroyed")
                stopH264Test()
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
                action, event.x, event.y, nx, ny, event.pointerCount, touchEventCount
            )
            tvTouchProbeStatus.text = latestTouchSummary
            true
        }
    }

    private fun setupActions() {
        // P02 连接首页按钮
        findViewById<Button>(R.id.btnDiscoverDevices).setOnClickListener {
            val port = etHuDiscoveryPort.text.toString().trim().toIntOrNull() ?: ProtocolConfig.DEFAULT_DISCOVERY_PORT
            commClient.discoverDevices(port)
        }
        findViewById<Button>(R.id.btnRefreshHeadunitNet).setOnClickListener {
            refreshHeadunitNetwork()
        }
        findViewById<Button>(R.id.btnManualConnect).setOnClickListener {
            val ip = etPhoneIp.text.toString().trim()
            val port = etPhonePort.text.toString().trim().toIntOrNull() ?: ProtocolConfig.DEFAULT_CONTROL_PORT
            val code = etPairingCode.text.toString().trim().ifBlank { null }
            commClient.connect(ip, port, code)
            if (code != null) {
                etPairingCode.setText("")
            }
        }
        findViewById<Button>(R.id.btnReconnect).setOnClickListener {
            val ip = etPhoneIp.text.toString().trim().ifBlank { securityStore.findMostRecent()?.lastHostIp ?: "" }
            val port = etPhonePort.text.toString().trim().toIntOrNull()
                ?: securityStore.findMostRecent()?.lastControlPort
                ?: ProtocolConfig.DEFAULT_CONTROL_PORT
            commClient.connect(ip, port, null)
        }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            commClient.disconnect(manual = true)
        }
        findViewById<Button>(R.id.btnGoPerfFromHome).setOnClickListener { switchTab(2) }
        btnToggleCastStats.setOnClickListener {
            showCastStatsOverlay = !showCastStatsOverlay
            tvCastOverlayStats.visibility = if (showCastStatsOverlay) View.VISIBLE else View.GONE
            btnToggleCastStats.text = if (showCastStatsOverlay) "隐藏诊断" else "显示诊断"
        }
        findViewById<Button>(R.id.btnRequestKeyFrame).setOnClickListener {
            commClient.requestKeyFrame("用户手动刷新关键帧")
            Toast.makeText(this, "已向手机请求 IDR 关键帧", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnExitCast).setOnClickListener {
            commClient.requestVideoStop("车机端点击退出投屏")
            switchTab(0)
        }
        findViewById<Button>(R.id.btnClearTrustedMobiles).setOnClickListener {
            commClient.disconnect(manual = true)
            securityStore.clearAll()
            lastRenderedDiscoveryKey = ""
            AppLog.info("Security", "已删除车机端全部已配对手机记录")
            renderClientState(latestClientSnapshot)
            Toast.makeText(this, "已清除配对记录", Toast.LENGTH_SHORT).show()
        }

        // P02 通信测试页按钮
        findViewById<Button>(R.id.btnHuSendTestMsg).setOnClickListener {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            commClient.sendTestMessage("来自车机端测试消息 ($ts)")
        }
        findViewById<Button>(R.id.btnHuRtt20).setOnClickListener { commClient.startRttTest(20) }
        findViewById<Button>(R.id.btnHuRtt100).setOnClickListener { commClient.startRttTest(100) }
        findViewById<Button>(R.id.btnHuRttCont).setOnClickListener { commClient.startRttTest(0) }
        findViewById<Button>(R.id.btnStartSpeedTest).setOnClickListener {
            val direction = if (rgSpeedDirection.checkedRadioButtonId == R.id.rbDirHuToMobile) {
                "HEADUNIT_TO_MOBILE"
            } else {
                "MOBILE_TO_HEADUNIT"
            }
            val rateMbps = when (rgSpeedRate.checkedRadioButtonId) {
                R.id.rbRate2 -> 2.0
                R.id.rbRate4 -> 4.0
                R.id.rbRate8 -> 8.0
                R.id.rbRate10 -> 10.0
                R.id.rbRate15 -> 15.0
                else -> 6.0
            }
            val durationSec = when (rgSpeedDuration.checkedRadioButtonId) {
                R.id.rbDur30 -> 30
                R.id.rbDur60 -> 60
                R.id.rbDur300 -> 300
                else -> 10
            }
            commClient.startSpeedTest(direction, rateMbps, durationSec)
        }
        findViewById<Button>(R.id.btnStopAllPerfTests).setOnClickListener {
            commClient.stopRttTest()
            commClient.stopSpeedTest()
        }
        findViewById<Button>(R.id.btnHuCopyPerf).setOnClickListener {
            ReportExporter.copyToClipboard(this, "ArrizoLinkHeadunitPerf", buildPerfReportText())
            Toast.makeText(this, "通信测试报告已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnHuExportPerfJson).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_p02_comm", "json")
            ReportExporter.saveToAppDirectory(this, name, buildPerfReportJson())
                .onSuccess {
                    AppLog.info("Export", "车机端 P02 通信 JSON 已保存: ${it.absolutePath}")
                    Toast.makeText(this, "已导出至 ${it.name}", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnHuExportPerfTxt).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_p02_comm", "txt")
            ReportExporter.saveToAppDirectory(this, name, buildPerfReportText())
                .onSuccess {
                    AppLog.info("Export", "车机端 P02 通信 TXT 已保存: ${it.absolutePath}")
                    Toast.makeText(this, "已导出至 ${it.name}", Toast.LENGTH_SHORT).show()
                }
        }

        // P01 能力检测与 H.264 实测按钮
        findViewById<Button>(R.id.btnRunDetect).setOnClickListener { runDiagnostics(forceRefreshStatic = true) }
        findViewById<Button>(R.id.btnRunH264Hw).setOnClickListener { startH264Test(preferHardware = true) }
        findViewById<Button>(R.id.btnRunH264Auto).setOnClickListener { startH264Test(preferHardware = false) }
        findViewById<Button>(R.id.btnStopH264).setOnClickListener { stopH264Test() }
        findViewById<Button>(R.id.btnCopyReport).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            ReportExporter.copyToClipboard(this, "ArrizoLinkHeadunitReport", report.toReadableText())
            Toast.makeText(this, "检测报告已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnExportJsonApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "json")
            ReportExporter.saveToAppDirectory(this, name, report.toJsonString())
                .onSuccess { tvExportHint.text = "JSON 已保存: ${it.absolutePath}" }
        }
        findViewById<Button>(R.id.btnExportTxtApp).setOnClickListener {
            val report = latestReport ?: return@setOnClickListener
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_report", "txt")
            ReportExporter.saveToAppDirectory(this, name, report.toReadableText())
                .onSuccess { tvExportHint.text = "TXT 已保存: ${it.absolutePath}" }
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
        findViewById<Button>(R.id.btnHuRequestWifiScanPerm).setOnClickListener {
            requestLocationPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        findViewById<Button>(R.id.btnHuExportWifiJson).setOnClickListener {
            val snap = latestNetSnapshot ?: HeadunitNetworkHelper.inspect(this)
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_wifi", "json")
            ReportExporter.saveToAppDirectory(this, name, HeadunitNetworkHelper.buildWifiDiagnosticReportJson(snap))
                .onSuccess {
                    tvExportHint.text = "Wi-Fi JSON 已保存: ${it.absolutePath}"
                    Toast.makeText(this, "Wi-Fi 诊断 JSON 导出成功", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnHuExportWifiTxt).setOnClickListener {
            val snap = latestNetSnapshot ?: HeadunitNetworkHelper.inspect(this)
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_wifi", "txt")
            ReportExporter.saveToAppDirectory(this, name, HeadunitNetworkHelper.buildWifiDiagnosticReportText(snap))
                .onSuccess {
                    tvExportHint.text = "Wi-Fi TXT 已保存: ${it.absolutePath}"
                    Toast.makeText(this, "Wi-Fi 诊断 TXT 导出成功", Toast.LENGTH_SHORT).show()
                }
        }

        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            ReportExporter.copyToClipboard(this, "ArrizoLinkHeadunitLogs", AppLog.getAllText())
            Toast.makeText(this, "运行日志已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnHuExportLogsTxt).setOnClickListener {
            val name = ReportExporter.buildDefaultFileName("arrizolink_headunit_event_log", "txt")
            ReportExporter.saveToAppDirectory(this, name, AppLog.getAllText())
                .onSuccess { Toast.makeText(this, "连续日志已导出: ${it.name}", Toast.LENGTH_SHORT).show() }
        }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener { AppLog.clear() }
        findViewById<Button>(R.id.btnThemeDark).setOnClickListener { saveAndApplyTheme(AppCompatDelegate.MODE_NIGHT_YES) }
        findViewById<Button>(R.id.btnThemeLight).setOnClickListener { saveAndApplyTheme(AppCompatDelegate.MODE_NIGHT_NO) }
        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener { saveSettings() }
    }

    private fun refreshHeadunitNetwork() {
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) { HeadunitNetworkHelper.inspect(this@MainActivity) }
            latestNetSnapshot = snap
            val ips = snap.localIpv4List.ifEmpty { listOf("无可用 IPv4") }.joinToString(", ")
            tvHeadunitNetInfo.text = buildString {
                appendLine("阶段一（系统 Wi-Fi）：${snap.wifiStateText} | 5GHz声明=${if (snap.is5GHzSupported) "支持" else "不支持"} | 频段=${WifiBandUtils.formatFreqAndChannel(snap.currentFreqMhz)}")
                appendLine("当前 SSID：${snap.currentSsid} | RSSI=${snap.currentRssiDbm?.let { "${it}dBm" } ?: "-"} | 链路=${snap.currentLinkSpeedMbps?.let { "${it}Mbps" } ?: "-"}")
                append("车机本机 IPv4：$ips（默认推荐 2.4GHz 热点以优先保证稳定性）")
            }
        }
    }

    private fun renderClientState(s: ClientSnapshot) {
        // 投屏页可见时跳过隐藏首页的重绘与布局，避免在双核车机上引发主线程掉帧
        if (panelHome.visibility == View.VISIBLE) {
            val durSec = if (s.state == ConnectionState.CONNECTED && s.connectedSinceElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - s.connectedSinceElapsedMs) / 1000L
            } else 0L
            val hbAgo = if (s.lastHeartbeatMs > 0L && s.state == ConnectionState.CONNECTED) {
                "${(SystemClock.elapsedRealtime() - s.lastHeartbeatMs) / 1000L}s 前"
            } else "-"

            tvHeadunitConnectionStatus.text = buildString {
                appendLine("连接状态：${s.state.displayName}（配对状态：${if (s.paired) "已配对" else "未配对"}）")
                appendLine("目标手机：${s.serverDeviceName ?: "未指定"} (${s.targetHost.ifBlank { "-" }}:${s.targetControlPort})")
                appendLine("连接时长：${durSec}s | 当前 RTT：${String.format(Locale.US, "%.1f", s.lastRttMs)} ms | 心跳：$hbAgo")
                append("实时速率：发送 ${String.format(Locale.US, "%.2f", s.currentSendMbps)} Mbps / 接收 ${String.format(Locale.US, "%.2f", s.currentRecvMbps)} Mbps")
                if (!s.lastError.isNullOrBlank()) {
                    append("\n提示/错误：${s.lastError}")
                }
            }

            if (s.discoveryHint.isNotBlank()) {
                tvDiscoveryHint.text = s.discoveryHint
            }

            // 仅在发现设备或配对状态真正变化时重建设备列表按钮
            val discoveryKey = s.discoveredDevices.joinToString("|") { dev ->
                val isPaired = securityStore.findByDeviceId(dev.deviceId) != null
                "${dev.deviceId}:${dev.hostAddress}:${dev.controlPort}:${dev.deviceName}:$isPaired"
            }
            if (discoveryKey != lastRenderedDiscoveryKey) {
                lastRenderedDiscoveryKey = discoveryKey
                containerDiscoveredDevices.removeAllViews()
                for (dev in s.discoveredDevices) {
                    val isPaired = securityStore.findByDeviceId(dev.deviceId) != null
                    val btn = Button(this).apply {
                        text = "${dev.deviceName} | ${dev.hostAddress}:${dev.controlPort} | v${dev.protocolVersion} | ${if (isPaired) "已配对" else "未配对"}"
                        textSize = 14f
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        setBackgroundResource(R.drawable.bg_button_secondary)
                        setPadding(18, 12, 18, 12)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 8 }
                        setOnClickListener {
                            etPhoneIp.setText(dev.hostAddress)
                            etPhonePort.setText(dev.controlPort.toString())
                            Toast.makeText(this@MainActivity, "已填入 ${dev.deviceName} (${dev.hostAddress})", Toast.LENGTH_SHORT).show()
                        }
                    }
                    containerDiscoveredDevices.addView(btn)
                }
            }
        }

        // 仅在通信测试页可见时更新长报告文本，减少高频视频/心跳回调带来的无意义主线程刷新
        if (panelPerfTest.visibility == View.VISIBLE) {
            tvHuPerfReport.text = buildPerfReportText()
        }
        renderCastUi(s)
    }

    private fun renderCastUi(s: ClientSnapshot) {
        val vs = s.videoStats
        val cfg = s.videoConfig
        val statusText = when {
            s.state != ConnectionState.CONNECTED -> "未连接手机（当前：${s.state.displayName}）"
            s.videoState == VideoSessionState.STREAMING ->
                "正在投屏 · ${vs.videoWidth}x${vs.videoHeight}@${cfg?.fps ?: 0}fps | RTT ${String.format(Locale.US, "%.1f", s.lastRttMs)}ms"
            s.videoState == VideoSessionState.STARTING -> "正在建立视频流与硬件解码器..."
            s.videoState == VideoSessionState.PAUSED -> "手机采集暂停：${s.videoNotice ?: "手机可能已息屏或锁屏"}"
            s.videoState == VideoSessionState.ERROR -> "投屏异常：${s.videoNotice ?: "请检查网络或降低画质"}"
            else -> "等待手机端发起投屏${s.videoNotice?.let { "（$it）" } ?: ""}"
        }
        tvCastHeaderStatus.text = statusText

        val hasLiveVideo = s.videoState == VideoSessionState.STREAMING && vs.totalRenderedFrames > 0L
        tvCastEmptyHint.visibility = if (hasLiveVideo) View.GONE else View.VISIBLE
        if (!hasLiveVideo) {
            tvCastEmptyHint.text = when {
                s.state != ConnectionState.CONNECTED -> "尚未连接手机\n请先在「连接首页」完成手机连接"
                s.videoState == VideoSessionState.PAUSED -> "手机已息屏或暂停采集\n解锁亮屏后画面将自动恢复"
                s.videoState == VideoSessionState.ERROR -> "投屏中断或解码异常\n${s.videoNotice ?: ""}"
                s.videoState == VideoSessionState.STARTING -> "正在接收 SPS/PPS 与首帧关键帧..."
                s.videoNotice?.contains("撤销") == true -> "手机息屏或系统已停止录屏授权\n解锁亮屏后请在手机端重新点击「开始投屏」"
                else -> "等待手机端画面...\n请在已连接的手机上点击「开始投屏」"
            }
        }

        if (showCastStatsOverlay) {
            val mem = latestMemorySample
            val heapStr = mem?.let { String.format(Locale.US, "%.0f/%.0fMB", it.javaHeapUsedMb, it.javaHeapMaxMb) } ?: "-"
            val pssStr = mem?.pssMb?.let { String.format(Locale.US, "%.0fMB", it) } ?: "未知"
            tvCastOverlayStats.text = buildString {
                appendLine("解码器: ${vs.decoderName.ifBlank { "-" }} | 画面: ${vs.videoWidth}x${vs.videoHeight}")
                appendLine(
                    "收/解/渲: ${String.format(Locale.US, "%.1f", vs.receiveFps)} / ${
                        String.format(Locale.US, "%.1f", vs.decodeFps)
                    } / ${String.format(Locale.US, "%.1f", vs.renderFps)} FPS | 码率: ${
                        String.format(Locale.US, "%.2f", vs.receiveBitrateMbps)
                    } Mbps"
                )
                append(
                    "解码耗时: ${String.format(Locale.US, "%.1f", vs.avgDecodeMs)}ms | 网络RTT(非端到端): ${
                        String.format(Locale.US, "%.1f", s.lastRttMs)
                    }ms | 队列:${vs.queueDepth} 丢帧:${vs.droppedFrames} 异常:${vs.decodeErrors} | Heap:$heapStr PSS:$pssStr"
                )
            }
        }
    }

    private fun buildPerfReportText(): String {
        val s = latestClientSnapshot
        val mem = latestMemorySample
        val heapText = if (mem != null) {
            String.format(Locale.US, "JavaHeap %.1f/%.0f MB", mem.javaHeapUsedMb, mem.javaHeapMaxMb)
        } else {
            val rt = Runtime.getRuntime()
            String.format(Locale.US, "JavaHeap %.1f/%.0f MB", (rt.totalMemory() - rt.freeMemory()) / 1048576.0, rt.maxMemory() / 1048576.0)
        }
        val pssText = mem?.pssMb?.let { String.format(Locale.US, "PSS %.1f MB (后台采样 %s)", it, mem.time) } ?: "PSS 未知"
        val startStr = if (s.connectedSinceWallMs > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(s.connectedSinceWallMs))
        } else "-"
        val durSec = if (s.state == ConnectionState.CONNECTED && s.connectedSinceElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - s.connectedSinceElapsedMs) / 1000L
        } else 0L
        return buildString {
            appendLine("=== ArrizoLink P02.1 车机端通信与稳定性报告 (${BuildConfig.VERSION_NAME}) ===")
            appendLine("报告时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("连接状态: ${s.state.displayName} | 手机: ${s.serverDeviceName ?: "-"} (${s.targetHost}:${s.targetControlPort})")
            appendLine("连接开始: $startStr | 持续时长: ${durSec}s")
            appendLine("心跳统计: 发送 ${s.heartbeatsSent} / 接收 ${s.heartbeatsReceived} / 超时 ${s.heartbeatTimeouts} | 停止原因: ${s.heartbeatStopReason.ifBlank { "运行中/无" }}")
            appendLine("稳定性统计: 异常断开 ${s.abnormalDisconnects} | 自动重连 ${s.autoReconnects} | TLS认证异常 ${s.tlsAuthErrorCount}")
            appendLine("最近断开原因: ${s.lastDisconnectReason.ifBlank { "无" }}")
            appendLine("内存采样: $heapText | $pssText | 累计流量: 发 ${HeadunitDiagnosticReport.formatBytes(s.bytesSent)} / 收 ${HeadunitDiagnosticReport.formatBytes(s.bytesReceived)}")
            appendLine()
            val rtt = s.lastRttSummary
            if (rtt != null) {
                appendLine("[RTT 延迟测试] ${if (s.rttTestRunning) "(测试中...)" else ""}")
                appendLine("成功: ${rtt.successCount}/${rtt.totalSent} (成功率 ${String.format(Locale.US, "%.1f", rtt.successRatePercent)}%, 超时 ${rtt.timeoutCount})")
                appendLine("Min=${String.format(Locale.US, "%.2f", rtt.minMs)}ms | Avg=${String.format(Locale.US, "%.2f", rtt.avgMs)}ms | P95=${String.format(Locale.US, "%.2f", rtt.p95Ms)}ms | Max=${String.format(Locale.US, "%.2f", rtt.maxMs)}ms")
            } else {
                appendLine("[RTT 延迟测试] 尚未运行")
            }
            appendLine()
            val sp = s.lastSpeedTestResult
            if (s.speedTestRunning) {
                appendLine("[吞吐量测试] 正在运行中... 当前速率: 发 ${String.format(Locale.US, "%.2f", s.currentSendMbps)} Mbps / 收 ${String.format(Locale.US, "%.2f", s.currentRecvMbps)} Mbps | 实时 RTT: ${String.format(Locale.US, "%.1f", s.lastRttMs)} ms")
            } else if (sp != null) {
                appendLine("[吞吐量测试（以接收端实际收到数据量与耗时为准）]")
                appendLine("方向: ${sp.direction} | 目标: ${sp.targetMbps} Mbps | 完成: ${sp.completed}")
                appendLine("发送端实测: ${String.format(Locale.US, "%.2f", sp.actualSendMbps)} Mbps | 接收端实测: ${String.format(Locale.US, "%.2f", sp.actualReceiveMbps)} Mbps")
                appendLine("平均吞吐: ${String.format(Locale.US, "%.2f", sp.avgMbps)} Mbps | 峰值吞吐: ${String.format(Locale.US, "%.2f", sp.peakMbps)} Mbps")
                appendLine("接收字节: ${sp.receivedBytes} B | 持续时间: ${sp.durationMs} ms")
                appendLine("Wi-Fi: ${WifiBandUtils.formatFreqAndChannel(sp.wifiFreqMhz)} | RSSI=${sp.wifiRssiDbm?.let { "${it}dBm" } ?: "-"}")
                appendLine("序列号异常: ${sp.sequenceAnomalies} | CRC32 错误: ${sp.crcErrors} | 并发心跳超时: ${sp.controlHeartbeatTimeoutsDuringTest}")
                appendLine("异常断开/自动重连: ${sp.abnormalDisconnects} / ${sp.autoReconnects} | PSS: ${String.format(Locale.US, "%.1f", sp.processPssMb)} MB")
                if (sp.perSecondMbps.isNotEmpty()) {
                    val sampleStr = sp.perSecondMbps.take(20).joinToString(", ") { String.format(Locale.US, "%.2f", it) }
                    val suffix = if (sp.perSecondMbps.size > 20) " ... (共${sp.perSecondMbps.size}秒)" else ""
                    appendLine("每秒吞吐(Mbps): [$sampleStr$suffix]")
                }
                if (sp.p03Assessment.isNotBlank()) {
                    appendLine("P03 网络初步评估: ${sp.p03Assessment}")
                }
            } else {
                appendLine("[吞吐量测试] 尚未运行")
            }
            val history = commClient.getPerfHistory()
            if (history.isNotEmpty()) {
                appendLine()
                appendLine("[最近 ${history.size} 次测速历史对比（最多保留 20 次）]")
                history.forEachIndexed { idx, h ->
                    appendLine("${idx + 1}. ${h.collectedAt} | ${h.wifiBand} | ${h.direction} | 目标${h.targetMbps}M -> 实收${String.format(Locale.US, "%.2f", h.actualReceiveMbps)}M (峰值${String.format(Locale.US, "%.2f", h.peakMbps)}M) | ${h.durationMs / 1000}s | CRC=${h.crcErrors} | HB超时=${h.controlHeartbeatTimeoutsDuringTest}")
                }
            }
        }
    }

    private fun buildPerfReportJson(): String {
        val s = latestClientSnapshot
        val mem = latestMemorySample
        val histArr = JSONArray()
        commClient.getPerfHistory().forEach { histArr.put(HeadunitCommClient.throughputResultToJson(it)) }
        val memHistArr = JSONArray()
        synchronized(memoryHistoryLock) {
            memoryHistory.forEach { m ->
                memHistArr.put(JSONObject().apply {
                    put("time", m.time)
                    put("javaHeapUsedMb", m.javaHeapUsedMb)
                    put("javaHeapMaxMb", m.javaHeapMaxMb)
                    put("pssMb", m.pssMb ?: JSONObject.NULL)
                })
            }
        }
        val lifecycleArr = JSONArray(synchronized(lifecycleLock) { lifecycleEvents.toList() })
        return JSONObject().apply {
            put("collectedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("appVersion", BuildConfig.VERSION_NAME)
            put("deviceRole", "headunit")
            put("connectionState", s.state.name)
            put("targetHost", s.targetHost)
            put("targetControlPort", s.targetControlPort)
            put("connectedSinceWallMs", s.connectedSinceWallMs)
            put("heartbeatsSent", s.heartbeatsSent)
            put("heartbeatsReceived", s.heartbeatsReceived)
            put("heartbeatTimeouts", s.heartbeatTimeouts)
            put("heartbeatStopReason", s.heartbeatStopReason)
            put("abnormalDisconnects", s.abnormalDisconnects)
            put("autoReconnects", s.autoReconnects)
            put("tlsAuthErrorCount", s.tlsAuthErrorCount)
            put("lastDisconnectReason", s.lastDisconnectReason)
            put("javaHeapUsedMb", mem?.javaHeapUsedMb ?: 0.0)
            put("pssMb", mem?.pssMb ?: JSONObject.NULL)
            put("bytesSent", s.bytesSent)
            put("bytesReceived", s.bytesReceived)
            put("memoryHistory", memHistArr)
            put("networkEvents", JSONArray(commClient.getNetworkEvents()))
            put("lifecycleEvents", lifecycleArr)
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
            s.lastSpeedTestResult?.let { put("speedTest", HeadunitCommClient.throughputResultToJson(it)) }
            put("history", histArr)
        }.toString(2)
    }

    private fun startH264Test(preferHardware: Boolean) {
        if (h264Job?.isActive == true) return
        if (!surfaceReady || !surfaceH264Preview.holder.surface.isValid) {
            tvH264Result.text = "SurfaceView 尚未就绪"
            return
        }
        val surface = surfaceH264Preview.holder.surface
        tvH264Result.text = "正在启动本地 H.264 解码实测..."
        h264Job = uiScope.launch {
            val result = withContext(Dispatchers.Default) {
                h264Tester.runTest(surface, preferHardware) { status ->
                    runOnUiThread { tvH264Result.text = status }
                }
            }
            latestH264Result = result
            tvH264Result.text = result.toSummaryText()
            runDiagnostics()
        }
    }

    private fun stopH264Test() {
        h264Tester.cancel()
        h264Job?.cancel()
        h264Job = null
    }

    private fun runDiagnostics(forceRefreshStatic: Boolean = false) {
        tvWindowBadge.text = "窗口: ${rootContainer.width}x${rootContainer.height}"
        uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                HeadunitDiagnostics.collect(
                    activity = this@MainActivity,
                    rootView = rootContainer,
                    surfaceView = surfaceH264Preview,
                    touchSummary = latestTouchSummary,
                    lastH264Test = latestH264Result,
                    forceRefreshStatic = forceRefreshStatic
                )
            }
            val netSnap = withContext(Dispatchers.IO) { HeadunitNetworkHelper.inspect(this@MainActivity) }
            latestReport = report
            latestNetSnapshot = netSnap
            tvDiagnosticsReport.text = report.toReadableText() + "\n\n" +
                HeadunitNetworkHelper.buildWifiDiagnosticReportText(netSnap)
        }
    }

    private fun saveAndApplyTheme(nightMode: Int) {
        getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
            .edit().putInt("night_mode", nightMode).apply()
        AppCompatDelegate.setDefaultNightMode(nightMode)
        recreate()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        etHeadunitName.setText(prefs.getString("headunit_name", "艾瑞泽8车机"))
        etHuDiscoveryPort.setText(prefs.getInt("discovery_port", ProtocolConfig.DEFAULT_DISCOVERY_PORT).toString())
        cbKeepConnOnHome.isChecked = prefs.getBoolean("keep_conn_on_home", true)
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        val name = etHeadunitName.text.toString().trim().ifEmpty { "艾瑞泽8车机" }
        val disc = etHuDiscoveryPort.text.toString().trim().toIntOrNull() ?: ProtocolConfig.DEFAULT_DISCOVERY_PORT
        prefs.edit()
            .putString("headunit_name", name)
            .putInt("discovery_port", disc)
            .putBoolean("keep_conn_on_home", cbKeepConnOnHome.isChecked)
            .apply()
        AppLog.info("Settings", "保存车机端设置: 名称=$name, 发现端口=$disc, 后台保持=${cbKeepConnOnHome.isChecked}")
        Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
    }
}
