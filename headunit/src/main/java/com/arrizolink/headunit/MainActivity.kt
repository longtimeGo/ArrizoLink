package com.arrizolink.headunit

import android.Manifest
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * ArrizoLink 车机端主界面：
 * 专注作为 vivo Jovi InCar / 百度 CarLife 无线满屏承接入口，
 * 启动后自动检测手机热点并连接，收到首帧视频后完全隐藏待机界面，以边缘到边缘全屏运行。
 */
class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideQuickBarRunnable = Runnable { setQuickBarVisible(false) }

    private lateinit var carLifeReceiver: CarLifeHeadunitReceiver

    private lateinit var rootContainer: View
    private lateinit var castVideoContainer: View
    private lateinit var castSurfaceView: SurfaceView
    private lateinit var tvCastOverlayStats: TextView
    private lateinit var btnCastMenu: Button
    private lateinit var castQuickBar: View
    private lateinit var tvQuickBarInfo: TextView

    private lateinit var panelStandby: View
    private lateinit var tvStandbyBadge: TextView
    private lateinit var tvStandbyStage: TextView
    private lateinit var tvStandbyNetInfo: TextView
    private lateinit var tvStandbyFooter: TextView
    private lateinit var btnConnectCarLife: Button

    private lateinit var panelSettingsOverlay: View
    private lateinit var cbAutoConnectCarLife: CheckBox
    private lateinit var cbEnableFloatingEntry: CheckBox
    private lateinit var cbImmersiveFullscreen: CheckBox
    private lateinit var cbAvoidLeftAvatar: CheckBox
    private lateinit var cbKeepConnOnHome: CheckBox
    private lateinit var cbEnableVehicleMic: CheckBox
    private lateinit var cbEncryptVrMic: CheckBox
    private lateinit var tvMicPermStatus: TextView
    private lateinit var btnMicPermOrTest: Button
    private lateinit var tvOverlayPermStatus: TextView
    private lateinit var etManualPhoneIp: EditText
    private lateinit var scrollLogs: ScrollView
    private lateinit var tvLogContent: TextView

    private var showCastStatsOverlay = false
    private var micSelfTestRunning = false
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var latestSnapshot = CarLifeStatusSnapshot()

    private val requestMicPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLog.info("Perm", "车机麦克风权限 (RECORD_AUDIO) 授权结果: $granted")
        refreshMicPermissionStatus()
        if (granted) {
            Toast.makeText(this, "麦克风权限已授权，可点击“自测顶棚麦”或重新连接体验语音助手", Toast.LENGTH_LONG).show()
        } else {
            cbEnableVehicleMic.isChecked = false
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_ENABLE_VEHICLE_MIC, false)
            Toast.makeText(this, "未授予麦克风权限，将继续使用手机端麦克风（不影响原厂通话）", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 统一深色车载夜间模式，避免白底刺眼
        if (AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_YES) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        }
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        carLifeReceiver = CarLifeSessionHolder.get(this)
        CarLifeSeedExchange.prewarmAsync()

        bindViews()
        setupCastSurface()
        setupActions()
        loadSettings()
        applyImmersiveFullscreen()
        applyLeftAvatarSafeMargin()

        // 绑定 CarLife 状态监听（必须在 bindViews 之后）
        carLifeReceiver.setListeners(
            statusListener = { snap ->
                runOnUiThread {
                    latestSnapshot = snap
                    renderCarLifeUi(snap)
                }
            },
            videoSizeListener = { w, h ->
                runOnUiThread {
                    lastVideoWidth = w
                    lastVideoHeight = h
                    applyCastAspectRatio()
                }
            },
            sessionConnectedListener = {
                runOnUiThread {
                    applyImmersiveFullscreen()
                    CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_UPDATE_STATUS)
                }
            },
            returnToCarListener = {
                runOnUiThread {
                    returnToOemLauncher()
                }
            }
        )

        AppLog.setListener { text ->
            runOnUiThread {
                if (panelSettingsOverlay.visibility == View.VISIBLE) {
                    tvLogContent.text = text
                    scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        AppLog.info("App", "ArrizoLink CarLife 车机端启动 (${BuildConfig.VERSION_NAME})")

        CarLifeSessionHolder.isUiInForeground.set(true)
        CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_UI_FOREGROUND)

        // 监听根容器尺寸变化：若原厂系统隐藏边栏后窗口扩至 1920x720，实时记录并同步缩放 SurfaceView
        rootContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val w = rootContainer.width
            val h = rootContainer.height
            if (w >= 800 && h >= 480) {
                CarLifeSessionHolder.saveWindowSize(this, w, h)
                applyLeftAvatarSafeMargin()
                updateFooterBadge(w, h)
            }
        }

        refreshNetworkAndMaybeAutoConnect(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyImmersiveFullscreen()
        handleEntryIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        CarLifeSessionHolder.isUiInForeground.set(true)
        CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_UI_FOREGROUND)
        refreshOverlayPermissionStatus()
        refreshNetworkInfo()
        renderCarLifeUi(carLifeReceiver.currentSnapshot())
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(hideQuickBarRunnable)
        CarLifeSessionHolder.isUiInForeground.set(false)
        CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_UI_BACKGROUND)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
            // 倒车影像 / 原厂弹窗退出重获焦点时，主动请求一帧 IDR 防止花屏
            if (carLifeReceiver.isActive()) {
                carLifeReceiver.requestKeyFrame("车机窗口焦点恢复")
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (carLifeReceiver.isActive()) {
            val umm = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val isNight = when (umm?.nightMode) {
                UiModeManager.MODE_NIGHT_YES -> true
                UiModeManager.MODE_NIGHT_NO -> false
                else -> (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
            carLifeReceiver.sendThemeMode(isNight)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideQuickBarRunnable)
        carLifeReceiver.detachSurface()
        carLifeReceiver.setListeners({}, { _, _ -> }, {}, {})
        if (isFinishing && !CarLifeSessionHolder.isKeepConnOnHomeEnabled(this)) {
            carLifeReceiver.disconnect("应用退出", markManual = true)
        }
        AppLog.setListener(null)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        castVideoContainer = findViewById(R.id.castVideoContainer)
        castSurfaceView = findViewById(R.id.castSurfaceView)
        tvCastOverlayStats = findViewById(R.id.tvCastOverlayStats)
        btnCastMenu = findViewById(R.id.btnCastMenu)
        castQuickBar = findViewById(R.id.castQuickBar)
        tvQuickBarInfo = findViewById(R.id.tvQuickBarInfo)

        panelStandby = findViewById(R.id.panelStandby)
        tvStandbyBadge = findViewById(R.id.tvStandbyBadge)
        tvStandbyStage = findViewById(R.id.tvStandbyStage)
        tvStandbyNetInfo = findViewById(R.id.tvStandbyNetInfo)
        tvStandbyFooter = findViewById(R.id.tvStandbyFooter)
        btnConnectCarLife = findViewById(R.id.btnConnectCarLife)

        panelSettingsOverlay = findViewById(R.id.panelSettingsOverlay)
        cbAutoConnectCarLife = findViewById(R.id.cbAutoConnectCarLife)
        cbEnableFloatingEntry = findViewById(R.id.cbEnableFloatingEntry)
        cbImmersiveFullscreen = findViewById(R.id.cbImmersiveFullscreen)
        cbAvoidLeftAvatar = findViewById(R.id.cbAvoidLeftAvatar)
        cbKeepConnOnHome = findViewById(R.id.cbKeepConnOnHome)
        cbEnableVehicleMic = findViewById(R.id.cbEnableVehicleMic)
        cbEncryptVrMic = findViewById(R.id.cbEncryptVrMic)
        tvMicPermStatus = findViewById(R.id.tvMicPermStatus)
        btnMicPermOrTest = findViewById(R.id.btnMicPermOrTest)
        tvOverlayPermStatus = findViewById(R.id.tvOverlayPermStatus)
        etManualPhoneIp = findViewById(R.id.etManualPhoneIp)
        scrollLogs = findViewById(R.id.scrollLogs)
        tvLogContent = findViewById(R.id.tvLogContent)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCastSurface() {
        castVideoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            castSurfaceView.post { applyCastAspectRatio() }
        }
        castSurfaceView.setOnTouchListener { v, event ->
            if (!carLifeReceiver.isActive()) return@setOnTouchListener false
            // 触摸视频画面时自动收起顶部快捷栏，保持界面纯粹
            if (castQuickBar.visibility == View.VISIBLE) {
                setQuickBarVisible(false)
            }
            val w = v.width
            val h = v.height
            if (w > 0 && h > 0) {
                val nx = (event.x / w.toFloat()).coerceIn(0f, 1f)
                val ny = (event.y / h.toFloat()).coerceIn(0f, 1f)
                carLifeReceiver.sendTouchNormalized(event.actionMasked, nx, ny)
            }
            true
        }
        castSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                AppLog.info("Lifecycle", "CastSurface.created(${castSurfaceView.width}x${castSurfaceView.height})")
                carLifeReceiver.attachSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                AppLog.info("Lifecycle", "CastSurface.changed(${width}x${height})")
                carLifeReceiver.attachSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                AppLog.info("Lifecycle", "CastSurface.destroyed")
                // 仅分离渲染 Surface，返回原厂桌面时保持后台音乐/导航不断开
                carLifeReceiver.detachSurface()
            }
        })
    }

    private fun setupActions() {
        btnConnectCarLife.setOnClickListener {
            if (carLifeReceiver.isActive()) {
                carLifeReceiver.disconnect("用户手动取消", markManual = true)
            } else {
                startCarLifeConnect(autoRetry = true)
            }
        }
        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener { openSettingsOverlay() }
        findViewById<Button>(R.id.btnRefreshNet).setOnClickListener {
            refreshNetworkInfo()
            Toast.makeText(this, "已刷新网络与热点网关", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnReturnHome).setOnClickListener { returnToOemLauncher() }

        // 投屏期间极简呼出按钮与快捷操作栏
        btnCastMenu.setOnClickListener { setQuickBarVisible(true) }
        findViewById<Button>(R.id.btnQuickHome).setOnClickListener {
            setQuickBarVisible(false)
            returnToOemLauncher()
        }
        findViewById<Button>(R.id.btnQuickVoice).setOnClickListener {
            setQuickBarVisible(false)
            carLifeReceiver.triggerVoiceAssistant()
            Toast.makeText(this, "已唤醒手机语音助手", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnQuickKeyFrame).setOnClickListener {
            carLifeReceiver.requestKeyFrame("用户手动刷新画面")
            Toast.makeText(this, "已请求刷新关键帧", Toast.LENGTH_SHORT).show()
            scheduleQuickBarAutoHide()
        }
        findViewById<Button>(R.id.btnQuickStats).setOnClickListener {
            showCastStatsOverlay = !showCastStatsOverlay
            tvCastOverlayStats.visibility = if (showCastStatsOverlay) View.VISIBLE else View.GONE
            scheduleQuickBarAutoHide()
        }
        findViewById<Button>(R.id.btnQuickSettings).setOnClickListener {
            setQuickBarVisible(false)
            openSettingsOverlay()
        }
        findViewById<Button>(R.id.btnQuickDisconnect).setOnClickListener {
            setQuickBarVisible(false)
            carLifeReceiver.disconnect("车机端点击断开", markManual = true)
            CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_UPDATE_STATUS)
        }

        // 设置弹窗项（勾选即生效并保存）
        findViewById<Button>(R.id.btnCloseSettings).setOnClickListener {
            panelSettingsOverlay.visibility = View.GONE
            applyImmersiveFullscreen()
        }
        cbAutoConnectCarLife.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_AUTO_CONNECT_CARLIFE, checked)
            CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_REFRESH_CONFIG)
        }
        cbEnableFloatingEntry.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_ENABLE_FLOATING_ENTRY, checked)
            CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_REFRESH_CONFIG)
        }
        cbImmersiveFullscreen.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_IMMERSIVE_FULLSCREEN, checked)
            applyImmersiveFullscreen()
            applyLeftAvatarSafeMargin()
        }
        cbAvoidLeftAvatar.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_AVOID_LEFT_AVATAR, checked)
            applyLeftAvatarSafeMargin()
            if (carLifeReceiver.isActive()) {
                Toast.makeText(this, "避让区域已切换，断开重连后将按新分辨率满屏编码", Toast.LENGTH_SHORT).show()
            }
        }
        cbKeepConnOnHome.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_KEEP_CONN_ON_HOME, checked)
        }
        cbEnableVehicleMic.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_ENABLE_VEHICLE_MIC, checked)
            cbEncryptVrMic.isEnabled = checked
            if (checked && !hasRecordAudioPermission()) {
                requestMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else if (carLifeReceiver.isActive()) {
                Toast.makeText(
                    this,
                    if (checked) "已开启车机麦克风（实验），断开重连后生效" else "已关闭车机麦克风，断开重连后切回手机麦",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshMicPermissionStatus()
        }
        cbEncryptVrMic.setOnCheckedChangeListener { _, checked ->
            CarLifeSessionHolder.setBoolean(this, CarLifeSessionHolder.KEY_ENCRYPT_VR_MIC, checked)
            Toast.makeText(
                this,
                if (checked) "语音上行已切换为 AES 加密模式（即刻生效）" else "语音上行已切换为明文 PCM 模式（即刻生效）",
                Toast.LENGTH_SHORT
            ).show()
        }
        btnMicPermOrTest.setOnClickListener { handleMicPermissionOrSelfTest() }
        findViewById<Button>(R.id.btnSaveManualIp).setOnClickListener {
            val ip = etManualPhoneIp.text.toString().trim()
            CarLifeSessionHolder.saveManualPhoneIp(this, ip)
            Toast.makeText(
                this,
                if (ip.isBlank()) "已清除备用 IP，将自动使用热点网关" else "已保存备用手机 IP: $ip",
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<Button>(R.id.btnCheckOverlayPerm).setOnClickListener {
            requestOrExplainOverlayPermission()
        }
        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ArrizoLinkLogs", AppLog.getAllText()))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            AppLog.clear()
            tvLogContent.text = ""
        }
    }

    /**
     * 使用标准 Android 沉浸式全屏标志请求隐藏系统导航栏与状态栏：
     * - 若奇瑞系统允许隐藏左右边栏，窗口会自动撑满至 1920x720；
     * - 若奇瑞系统出于安全策略保留左侧栏，系统自动回退为 1533x720 可用区，不遮挡 Jovi InCar 触控按钮。
     */
    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        val enable = CarLifeSessionHolder.isImmersiveFullscreenEnabled(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (enable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    private fun refreshNetworkAndMaybeAutoConnect(launchIntent: Intent?) {
        refreshNetworkInfo()
        rootContainer.postDelayed({
            if (isDestroyed) return@postDelayed
            if (rootContainer.width >= 800 && rootContainer.height >= 480) {
                CarLifeSessionHolder.saveWindowSize(this, rootContainer.width, rootContainer.height)
                updateFooterBadge(rootContainer.width, rootContainer.height)
            }
            handleEntryIntent(launchIntent)
            // 若开启自动直连且当前空闲，打开 App 后直接自动轮询连接手机热点网关，无需手动点按钮
            if (!carLifeReceiver.isActive() && CarLifeSessionHolder.isAutoConnectEnabled(this)) {
                val gw = HeadunitNetworkHelper.findWifiGatewayIp(this)
                    ?: CarLifeSessionHolder.getManualPhoneIp(this).ifBlank { null }
                if (!gw.isNullOrBlank()) {
                    startCarLifeConnect(autoRetry = true)
                }
            }
        }, 250L)
    }

    private fun handleEntryIntent(intent: Intent?) {
        val triggerConnect = intent?.getBooleanExtra(CarLifeEntryService.EXTRA_TRIGGER_CARLIFE_CONNECT, false) == true
        if (carLifeReceiver.isActive()) {
            val snap = carLifeReceiver.currentSnapshot()
            if (snap.videoWidth > 0 && snap.videoHeight > 0) {
                lastVideoWidth = snap.videoWidth
                lastVideoHeight = snap.videoHeight
            }
            renderCarLifeUi(snap)
            applyCastAspectRatio()
            return
        }
        if (triggerConnect) {
            startCarLifeConnect(autoRetry = true)
        }
    }

    /**
     * 当处于 1920x720 沉浸全屏且开启“避让左上角小奇”时，为视频区左侧留出 192px 安全区（小奇实测占 0..188px），
     * 画面精确显示在 [192..1920] x [0..720]（1728x720），避免 CarLife 左侧菜单被遮挡。
     */
    private fun applyLeftAvatarSafeMargin() {
        val rootW = rootContainer.width
        val needMargin = CarLifeSessionHolder.isImmersiveFullscreenEnabled(this) &&
            CarLifeSessionHolder.isAvoidLeftAvatarEnabled(this) &&
            (rootW == 0 || rootW >= 1800)
        val marginLeft = if (needMargin) CarLifeSessionHolder.LEFT_AVATAR_MARGIN_PX else 0
        val lp = castVideoContainer.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin != marginLeft) {
            lp.leftMargin = marginLeft
            castVideoContainer.layoutParams = lp
            castVideoContainer.post { applyCastAspectRatio() }
        }
    }

    private fun startCarLifeConnect(autoRetry: Boolean) {
        val gatewayIp = HeadunitNetworkHelper.findWifiGatewayIp(this)
        val manualIp = CarLifeSessionHolder.getManualPhoneIp(this)
        val targetIp = gatewayIp?.takeIf { it.isNotBlank() } ?: manualIp
        if (targetIp.isBlank()) {
            tvStandbyStage.text = "未检测到手机热点网关，请先将车机 Wi-Fi 连接到手机热点"
            Toast.makeText(this, "请先将车机 Wi-Fi 连接到手机热点", Toast.LENGTH_LONG).show()
            return
        }
        val (savedW, savedH) = CarLifeSessionHolder.preferredCarLifeSize(this)
        val reqW = if (castVideoContainer.width >= 800) castVideoContainer.width else savedW
        val reqH = if (castVideoContainer.height >= 480) castVideoContainer.height else savedH
        carLifeReceiver.connect(targetIp, reqW, reqH, autoRetry = autoRetry)
    }

    private fun renderCarLifeUi(cl: CarLifeStatusSnapshot) {
        val vs = cl.videoStats
        val hasLiveVideo = cl.active && cl.streaming && vs.totalRenderedFrames > 0L

        // 收到首帧画面后完全隐藏待机页，让 Jovi InCar / CarLife 边缘到边缘满屏显示
        panelStandby.visibility = if (hasLiveVideo) View.GONE else View.VISIBLE
        if (!hasLiveVideo) {
            setQuickBarVisible(false)
            btnCastMenu.visibility = View.GONE
            tvCastOverlayStats.visibility = View.GONE

            tvStandbyBadge.text = when {
                cl.connected -> "握手中"
                cl.active -> "自动连接中"
                else -> "待机中"
            }
            tvStandbyBadge.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (cl.connected) R.color.accent_teal else R.color.accent_amber
                )
            )
            tvStandbyStage.text = if (cl.active) {
                cl.stageText
            } else {
                "等待连接手机 Jovi InCar / 百度 CarLife（${cl.stageText}）"
            }
            btnConnectCarLife.text = if (cl.active) {
                "正在等待手机开启 CarLife（点击取消）"
            } else {
                "立即连接 Jovi InCar / 百度 CarLife"
            }
            return
        }

        // 已出画：仅显示极简右上角呼出按钮（快捷条隐藏时）
        if (castQuickBar.visibility != View.VISIBLE) {
            btnCastMenu.visibility = View.VISIBLE
        }
        val w = vs.videoWidth.takeIf { it > 0 } ?: cl.videoWidth
        val h = vs.videoHeight.takeIf { it > 0 } ?: cl.videoHeight
        tvQuickBarInfo.text = "CarLife ${w}×${h}"

        if (showCastStatsOverlay) {
            tvCastOverlayStats.visibility = View.VISIBLE
            val audioState = buildString {
                append(if (cl.mediaAudioActive) "音乐" else "-")
                append("/")
                append(if (cl.ttsAudioActive) "导航" else "-")
                if (cl.micRecording) append("/收音中")
            }
            tvCastOverlayStats.text = String.format(
                Locale.US,
                "%dx%d | %.1f fps | %.2f Mbps | 解码 %.1fms | 丢:%d | 音频:%s",
                w, h, vs.renderFps, vs.receiveBitrateMbps, vs.avgDecodeMs, vs.droppedFrames, audioState
            )
        } else {
            tvCastOverlayStats.visibility = View.GONE
        }
    }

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

    private fun setQuickBarVisible(visible: Boolean) {
        mainHandler.removeCallbacks(hideQuickBarRunnable)
        if (visible) {
            castQuickBar.visibility = View.VISIBLE
            btnCastMenu.visibility = View.GONE
            scheduleQuickBarAutoHide()
        } else {
            castQuickBar.visibility = View.GONE
            val hasLive = latestSnapshot.active && latestSnapshot.streaming && latestSnapshot.videoStats.totalRenderedFrames > 0L
            btnCastMenu.visibility = if (hasLive) View.VISIBLE else View.GONE
        }
    }

    private fun scheduleQuickBarAutoHide() {
        mainHandler.removeCallbacks(hideQuickBarRunnable)
        mainHandler.postDelayed(hideQuickBarRunnable, 6_000L)
    }

    private fun openSettingsOverlay() {
        loadSettings()
        refreshOverlayPermissionStatus()
        refreshMicPermissionStatus()
        tvLogContent.text = AppLog.getAllText()
        panelSettingsOverlay.visibility = View.VISIBLE
        scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
    }

    private fun loadSettings() {
        cbAutoConnectCarLife.isChecked = CarLifeSessionHolder.isAutoConnectEnabled(this)
        cbEnableFloatingEntry.isChecked = CarLifeSessionHolder.isFloatingEntryEnabled(this)
        cbImmersiveFullscreen.isChecked = CarLifeSessionHolder.isImmersiveFullscreenEnabled(this)
        cbAvoidLeftAvatar.isChecked = CarLifeSessionHolder.isAvoidLeftAvatarEnabled(this)
        cbKeepConnOnHome.isChecked = CarLifeSessionHolder.isKeepConnOnHomeEnabled(this)
        val micEnabled = CarLifeSessionHolder.isVehicleMicEnabled(this)
        cbEnableVehicleMic.isChecked = micEnabled
        cbEncryptVrMic.isChecked = CarLifeSessionHolder.isEncryptVrMicEnabled(this)
        cbEncryptVrMic.isEnabled = micEnabled
        etManualPhoneIp.setText(CarLifeSessionHolder.getManualPhoneIp(this))
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refreshMicPermissionStatus() {
        val granted = hasRecordAudioPermission()
        val enabled = CarLifeSessionHolder.isVehicleMicEnabled(this)
        tvMicPermStatus.text = when {
            !granted -> "麦克风权限：未授权（未开启时保持由手机麦收音，不干扰原厂小奇）"
            enabled -> "麦克风权限：已授权且已启用（点 Jovi 语音助手时短时收音，说完自动归还）"
            else -> "麦克风权限：已授权（当前开关关闭，勾选上方即可测试车机顶棚麦）"
        }
        tvMicPermStatus.setTextColor(
            ContextCompat.getColor(this, if (granted) R.color.accent_teal else R.color.text_secondary)
        )
        btnMicPermOrTest.text = if (granted) "自测顶棚麦 (1.5秒)" else "申请麦克风权限"
    }

    private fun handleMicPermissionOrSelfTest() {
        if (!hasRecordAudioPermission()) {
            requestMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (micSelfTestRunning) return
        micSelfTestRunning = true
        btnMicPermOrTest.isEnabled = false
        tvMicPermStatus.text = "正在录音自测（1.5 秒），请正常说一句话..."
        tvMicPermStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        uiScope.launch {
            val result = withContext(Dispatchers.IO) { carLifeReceiver.runMicSelfTest() }
            micSelfTestRunning = false
            btnMicPermOrTest.isEnabled = true
            tvMicPermStatus.text = result.message
            tvMicPermStatus.setTextColor(
                ContextCompat.getColor(this@MainActivity, if (result.success) R.color.accent_teal else R.color.accent_amber)
            )
            Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshNetworkInfo() {
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) { HeadunitNetworkHelper.inspect(this@MainActivity) }
            val speedStr = snap.linkSpeedMbps?.let { "${it}Mbps" } ?: "-"
            val gwStr = snap.gatewayIp ?: "未检测到（请连接手机热点）"
            val ipStr = snap.localIpv4 ?: "-"
            tvStandbyNetInfo.text = "Wi-Fi：${snap.wifiStateText} (${snap.currentBandText} · $speedStr)  |  车机 IP：$ipStr  |  手机热点网关：$gwStr"
        }
    }

    private fun updateFooterBadge(w: Int, h: Int) {
        val overlayGranted = Settings.canDrawOverlays(this)
        val (targetW, targetH) = CarLifeSessionHolder.preferredCarLifeSize(this)
        val avatarNote = if (CarLifeSessionHolder.isAvoidLeftAvatarEnabled(this)) "避让小奇" else "全宽"
        tvStandbyFooter.text = "当前窗口：${w}×${h}（$avatarNote -> 编码 ${targetW}×${targetH}）  |  桌面边缘悬浮入口：${if (overlayGranted) "已就绪" else "待授权"}"
    }

    private fun refreshOverlayPermissionStatus() {
        val granted = Settings.canDrawOverlays(this)
        tvOverlayPermStatus.text = if (granted) {
            "悬浮窗权限：已授权（返回原厂桌面后自动显示边缘“● 互联”入口，并支持后台自动弹屏）"
        } else {
            "悬浮窗权限：未授权（奇瑞原厂系统隐藏了悬浮窗设置页，需在连车 ADB 时确认授权一次即可永久生效）"
        }
        tvOverlayPermStatus.setTextColor(
            ContextCompat.getColor(this, if (granted) R.color.accent_teal else R.color.accent_amber)
        )
        if (rootContainer.width >= 800 && rootContainer.height >= 480) {
            updateFooterBadge(rootContainer.width, rootContainer.height)
        }
    }

    private fun requestOrExplainOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            refreshOverlayPermissionStatus()
            CarLifeEntryService.startOrUpdate(this, CarLifeEntryService.ACTION_REFRESH_CONFIG)
            Toast.makeText(this, "悬浮窗权限已授权，返回原厂桌面即可看到“● 互联”入口", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
        } else {
            AppLog.warn("Perm", "原厂系统精简了悬浮窗系统设置页，无法拉起 ACTION_MANAGE_OVERLAY_PERMISSION")
            Toast.makeText(
                this,
                "奇瑞车机原厂精简了悬浮窗设置页，请下次连接电脑 ADB 确认开启一次即可永久生效",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun returnToOemLauncher() {
        val keepConn = CarLifeSessionHolder.isKeepConnOnHomeEnabled(this)
        AppLog.info("App", "返回奇瑞原厂桌面（保持 CarLife 后台会话=$keepConn）")
        if (!keepConn && carLifeReceiver.isActive()) {
            carLifeReceiver.disconnect("返回桌面时断开", markManual = true)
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
}
