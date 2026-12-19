package com.arrizolink.headunit

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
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

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        startForegroundInternal()
        CarLifeSeedExchange.prewarmAsync()
        startAutoConnectLoop()
        AppLog.info("EntrySvc", "车机入口与自动直连服务已启动")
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
        hideFloatingPill()
        AppLog.info("EntrySvc", "车机入口服务已停止")
        super.onDestroy()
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
            val pill = floatingView ?: return@post
            val isStreaming = CarLifeSessionHolder.get(this).let { it.isActive() && it.currentSnapshot().streaming }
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
