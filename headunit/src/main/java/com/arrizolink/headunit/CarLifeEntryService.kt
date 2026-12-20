package com.arrizolink.headunit

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 车机端常驻入口与无感自动直连服务（普通第三方前台服务，不修改任何原厂桌面或系统分区）：
 * 1. 开机自启后后台预热 RSA-2048 密钥，将首次 CarLife 握手耗时压至 1 秒以内；
 * 2. 若已获系统标准悬浮窗权限（SYSTEM_ALERT_WINDOW），在返回奇瑞原厂桌面时于屏幕边缘显示可拖动小入口，
 *    点击即可一键切回 ArrizoLink / Jovi InCar，回到 ArrizoLink 前台后自动隐藏；
 * 3. 若开启“后台自动直连”，每 2.5s 静默探测热点网关 7240 端口，检测到手机开启 Jovi InCar 时直接建链并自动全屏拉起。
 */
class CarLifeEntryService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeRunning = AtomicBoolean(false)
    private var probeThread: Thread? = null

    private var windowManager: WindowManager? = null
    private var floatingView: TextView? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var mediaSession: MediaSession? = null
    private var swcReceiverRegistered = false
    private var callLongPressHandled = false
    private var voiceLongPressHandled = false

    /**
     * 监听奇瑞车机方向盘实体按键广播（com.saic.keyevent.hardkey.report）：
     * - 仅在 CarLife 会话连接期间将上一首(88)、下一首(87)、接电话(5)、挂电话(6/长按5)转发至手机 CarLife；
     * - 未连接 CarLife 时不干预原厂任何行为。
     */
    private val steeringWheelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != ACTION_CHERY_HARDKEY_REPORT) return
            val keyCode = intent.getIntExtra(EXTRA_HARDKEY_KEYCODE, -1)
            val isDown = intent.getBooleanExtra(EXTRA_HARDKEY_DOWN, false)
            val isLongPress = intent.getBooleanExtra(EXTRA_HARDKEY_LONGPRESS, false)
            val receiver = CarLifeSessionHolder.get(this@CarLifeEntryService)
            if (!receiver.isActive()) return

            AppLog.info("SWC", "收到车机方向盘按键: keyCode=$keyCode down=$isDown longPress=$isLongPress")
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (!isDown && !isLongPress) {
                        receiver.sendHardKey(CarLifeProtocol.HARD_KEY_SEEK_SUB, "上一首")
                    }
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (!isDown && !isLongPress) {
                        receiver.sendHardKey(CarLifeProtocol.HARD_KEY_SEEK_ADD, "下一首")
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (!isDown && !isLongPress) {
                        val playing = receiver.currentSnapshot().mediaAudioActive
                        val code = if (playing) CarLifeProtocol.HARD_KEY_MEDIA_STOP else CarLifeProtocol.HARD_KEY_MEDIA_START
                        receiver.sendHardKey(code, if (playing) "暂停" else "播放")
                    }
                }
                KeyEvent.KEYCODE_CALL -> {
                    if (isDown && isLongPress) {
                        callLongPressHandled = true
                        receiver.sendHardKey(CarLifeProtocol.HARD_KEY_PHONE_END, "长按挂断电话")
                    } else if (!isDown) {
                        if (callLongPressHandled) {
                            callLongPressHandled = false
                        } else if (!isLongPress) {
                            receiver.sendHardKey(CarLifeProtocol.HARD_KEY_PHONE_CALL, "接听/打开电话")
                        }
                    }
                }
                KeyEvent.KEYCODE_ENDCALL -> {
                    if (!isDown) {
                        receiver.sendHardKey(CarLifeProtocol.HARD_KEY_PHONE_END, "挂断电话")
                    }
                }
                KEYCODE_CHERY_VOICE -> {
                    // 仅在 CarLife 已连接时响应短按唤醒小V，长按留给原厂蓝牙配对；未连 CarLife（如使用 Apple CarPlay）完全不介入
                    if (isDown && isLongPress) {
                        voiceLongPressHandled = true
                    } else if (!isDown) {
                        if (voiceLongPressHandled) {
                            voiceLongPressHandled = false
                        } else if (!isLongPress) {
                            receiver.triggerVoiceAssistant()
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        startForegroundInternal()
        registerSteeringWheelControls()
        CarLifeSeedExchange.prewarmAsync()
        startAutoConnectLoop()
        AppLog.info("EntrySvc", "车机入口、方向盘按键监听与自动直连服务已启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UI_FOREGROUND -> {
                CarLifeSessionHolder.isUiInForeground.set(true)
                hideFloatingPill()
            }
            ACTION_UI_BACKGROUND -> {
                CarLifeSessionHolder.isUiInForeground.set(false)
                refreshFloatingPill()
            }
            ACTION_REFRESH_CONFIG -> {
                refreshFloatingPill()
            }
            ACTION_UPDATE_STATUS -> {
                updateFloatingPillAppearance()
            }
            else -> {
                refreshFloatingPill()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        probeRunning.set(false)
        probeThread?.interrupt()
        probeThread = null
        unregisterSteeringWheelControls()
        hideFloatingPill()
        AppLog.info("EntrySvc", "车机入口服务已停止")
        super.onDestroy()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSteeringWheelControls() {
        if (!swcReceiverRegistered) {
            val filter = IntentFilter(ACTION_CHERY_HARDKEY_REPORT)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(steeringWheelReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    registerReceiver(steeringWheelReceiver, filter)
                }
                swcReceiverRegistered = true
            } catch (e: Exception) {
                AppLog.warn("SWC", "注册方向盘按键广播接收器失败: ${e.message}")
            }
        }
        // 同时注册标准 Android MediaSession，兼容系统媒体键路由
        if (mediaSession == null) {
            mediaSession = MediaSession(this, "ArrizoLinkCarLife").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onSkipToPrevious() {
                        CarLifeSessionHolder.get(this@CarLifeEntryService)
                            .sendHardKey(CarLifeProtocol.HARD_KEY_SEEK_SUB, "MediaSession上一首")
                    }

                    override fun onSkipToNext() {
                        CarLifeSessionHolder.get(this@CarLifeEntryService)
                            .sendHardKey(CarLifeProtocol.HARD_KEY_SEEK_ADD, "MediaSession下一首")
                    }

                    override fun onPlay() {
                        CarLifeSessionHolder.get(this@CarLifeEntryService)
                            .sendHardKey(CarLifeProtocol.HARD_KEY_MEDIA_START, "MediaSession播放")
                    }

                    override fun onPause() {
                        CarLifeSessionHolder.get(this@CarLifeEntryService)
                            .sendHardKey(CarLifeProtocol.HARD_KEY_MEDIA_STOP, "MediaSession暂停")
                    }
                })
                setPlaybackState(
                    PlaybackState.Builder()
                        .setActions(
                            PlaybackState.ACTION_PLAY or
                                PlaybackState.ACTION_PAUSE or
                                PlaybackState.ACTION_PLAY_PAUSE or
                                PlaybackState.ACTION_SKIP_TO_NEXT or
                                PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        )
                        .setState(PlaybackState.STATE_PAUSED, 0L, 1f)
                        .build()
                )
            }
        }
    }

    private fun unregisterSteeringWheelControls() {
        if (swcReceiverRegistered) {
            swcReceiverRegistered = false
            runCatching { unregisterReceiver(steeringWheelReceiver) }
        }
        mediaSession?.let {
            runCatching {
                it.isActive = false
                it.release()
            }
        }
        mediaSession = null
    }

    private fun syncMediaSessionActiveState(active: Boolean) {
        val session = mediaSession ?: return
        runCatching {
            session.isActive = active
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(
                        if (active) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        0L,
                        if (active) 1f else 0f
                    )
                    .build()
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundInternal() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ArrizoLink 车载互联入口",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 Jovi InCar / CarLife 自动检测与车机悬浮入口可用"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("ArrizoLink 互联待命")
            .setContentText("点击打开车机互联，支持自动直连 Jovi InCar / CarLife")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startAutoConnectLoop() {
        if (!probeRunning.compareAndSet(false, true)) return
        probeThread = Thread({
            // 开机后稍等 2s 让车机 Wi-Fi 就绪
            try {
                Thread.sleep(2_000L)
            } catch (_: InterruptedException) {
                return@Thread
            }
            while (probeRunning.get()) {
                try {
                    if (CarLifeSessionHolder.isAutoConnectEnabled(this)) {
                        val receiver = CarLifeSessionHolder.get(this)
                        if (!receiver.isActive() && !receiver.isInManualCooldown()) {
                            val targetIp = HeadunitNetworkHelper.findWifiGatewayIp(this)
                                ?: CarLifeSessionHolder.getManualPhoneIp(this).ifBlank { null }
                            if (!targetIp.isNullOrBlank()) {
                                val (reqW, reqH) = CarLifeSessionHolder.preferredCarLifeSize(this)
                                val connected = receiver.tryConnectIfListening(targetIp, reqW, reqH)
                                if (connected) {
                                    mainHandler.post {
                                        updateFloatingPillAppearance()
                                        launchMainForCarLife(autoConnect = false)
                                    }
                                }
                            }
                        }
                    }
                    Thread.sleep(2_500L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try {
                        Thread.sleep(3_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "ArrizoLink-AutoProbe").apply {
            isDaemon = true
            start()
        }
    }

    private fun refreshFloatingPill() {
        mainHandler.post {
            val shouldShow = !CarLifeSessionHolder.isUiInForeground.get() &&
                CarLifeSessionHolder.isFloatingEntryEnabled(this) &&
                Settings.canDrawOverlays(this)
            if (shouldShow) {
                showFloatingPill()
                updateFloatingPillAppearance()
            } else {
                hideFloatingPill()
            }
        }
    }

    /**
     * 按当前 CarLife 后台会话状态刷新边缘悬浮入口样式：
     * 已连接/后台播放导航或音乐时高亮“● 互联中”，空闲时显示低调半透明“● 互联”。
     */
    private fun updateFloatingPillAppearance() {
        mainHandler.post {
            val isStreaming = CarLifeSessionHolder.get(this).let { it.isActive() && it.currentSnapshot().streaming }
            syncMediaSessionActiveState(isStreaming)
            val pill = floatingView ?: return@post
            val dm = resources.displayMetrics
            val dp = { value: Float ->
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, dm).toInt()
            }
            pill.text = if (isStreaming) "● 互联中" else "● 互联"
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22f).toFloat()
                if (isStreaming) {
                    setColor(Color.argb(225, 13, 148, 136))
                    setStroke(dp(1.5f), Color.argb(245, 94, 234, 212))
                } else {
                    setColor(Color.argb(195, 15, 23, 42))
                    setStroke(dp(1.5f), Color.argb(220, 20, 184, 166))
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showFloatingPill() {
        if (floatingView != null) return
        val wm = windowManager ?: return
        if (!Settings.canDrawOverlays(this)) return

        val dm = resources.displayMetrics
        val dp = { value: Float ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, dm).toInt()
        }

        val prefs = getSharedPreferences(CarLifeSessionHolder.PREFS_NAME, Context.MODE_PRIVATE)
        // 默认停靠在右侧状态栏内侧边缘（避开左侧奇瑞主控栏 287px 与右侧状态栏 100px）
        val defaultX = (dm.widthPixels - dp(176f)).coerceAtLeast(300)
        val defaultY = dp(260f)
        val savedX = prefs.getInt(KEY_PILL_X, defaultX)
        val savedY = prefs.getInt(KEY_PILL_Y, defaultY)

        val pill = TextView(this).apply {
            text = "● 互联"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22f).toFloat()
                setColor(Color.argb(205, 15, 23, 42))
                setStroke(dp(1.5f), Color.argb(230, 20, 184, 166))
            }
            elevation = dp(4f).toFloat()
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        pill.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                    }
                    params.x = (startX + dx).coerceIn(0, (dm.widthPixels - dp(72f)).coerceAtLeast(0))
                    params.y = (startY + dy).coerceIn(dp(16f), (dm.heightPixels - dp(56f)).coerceAtLeast(dp(16f)))
                    runCatching { wm.updateViewLayout(pill, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit()
                            .putInt(KEY_PILL_X, params.x)
                            .putInt(KEY_PILL_Y, params.y)
                            .apply()
                    } else {
                        launchMainForCarLife(autoConnect = true)
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(pill, params)
            floatingView = pill
            floatingParams = params
            AppLog.info("EntrySvc", "边缘悬浮入口已显示 (x=${params.x}, y=${params.y})")
        } catch (e: Exception) {
            AppLog.warn("EntrySvc", "显示边缘悬浮入口失败: ${e.message}")
        }
    }

    private fun hideFloatingPill() {
        val view = floatingView ?: return
        floatingView = null
        floatingParams = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun launchMainForCarLife(autoConnect: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(EXTRA_OPEN_CARLIFE_CAST, true)
            putExtra(EXTRA_TRIGGER_CARLIFE_CONNECT, autoConnect)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            AppLog.warn("EntrySvc", "拉起 ArrizoLink 主界面失败: ${e.message}")
        }
    }

    companion object {
        private const val CHANNEL_ID = "arrizolink_carlife_entry"
        private const val NOTIFICATION_ID = 3011
        private const val KEY_PILL_X = "floating_pill_x"
        private const val KEY_PILL_Y = "floating_pill_y"

        const val ACTION_UI_FOREGROUND = "com.arrizolink.headunit.ACTION_UI_FOREGROUND"
        const val ACTION_UI_BACKGROUND = "com.arrizolink.headunit.ACTION_UI_BACKGROUND"
        const val ACTION_REFRESH_CONFIG = "com.arrizolink.headunit.ACTION_REFRESH_CONFIG"
        const val ACTION_UPDATE_STATUS = "com.arrizolink.headunit.ACTION_UPDATE_STATUS"
        const val EXTRA_OPEN_CARLIFE_CAST = "extra_open_carlife_cast"
        const val EXTRA_TRIGGER_CARLIFE_CONNECT = "extra_trigger_carlife_connect"

        private const val ACTION_CHERY_HARDKEY_REPORT = "com.saic.keyevent.hardkey.report"
        private const val EXTRA_HARDKEY_KEYCODE = "android.intent.extra.hardkey.keycode"
        private const val EXTRA_HARDKEY_DOWN = "android.intent.extra.hardkey.down"
        private const val EXTRA_HARDKEY_LONGPRESS = "android.intent.extra.hardkey.longpress"
        private const val KEYCODE_CHERY_VOICE = 290

        fun startOrUpdate(context: Context, action: String = ACTION_REFRESH_CONFIG) {
            val intent = Intent(context.applicationContext, CarLifeEntryService::class.java).apply {
                this.action = action
            }
            try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (e: Exception) {
                AppLog.warn("EntrySvc", "启动车机入口服务失败: ${e.message}")
            }
        }
    }
}
