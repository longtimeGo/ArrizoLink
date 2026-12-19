package com.arrizolink.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.arrizolink.protocol.VideoPreset
import com.arrizolink.protocol.VideoSessionState

/**
 * Android 14/15/16 (targetSdk 36) 合规的 MediaProjection 前台采集服务：
 * - 仅在用户通过系统弹窗显式授予 MediaProjection 权限后启动。
 * - 先调用 startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) 再获取 MediaProjection。
 * - 监听 MediaProjection.Callback.onStop() 与息屏/亮屏状态；停止时彻底释放全部资源且绝不复用失效授权。
 */
class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var videoEncoder: ScreenVideoEncoder? = null
    private var screenReceiverRegistered = false
    private var activeStreamId: Int = 0
    private var orientationOverlayView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            AppLog.warn("Cast", "系统或用户已撤销 MediaProjection 屏幕采集授权 (Callback.onStop)")
            MobileLinkService.activeServerInstance?.notifyVideoStopped("系统撤销屏幕采集授权")
            stopCaptureAndSelf("系统撤销屏幕采集授权")
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    AppLog.info("Cast", "投屏期间手机息屏：画面采集可能暂停或变黑，已通知车机 VIDEO_PAUSE")
                    currentVideoState = VideoSessionState.PAUSED
                    MobileLinkService.activeServerInstance?.notifyVideoPaused("手机已息屏或锁屏")
                    videoStateListener?.invoke(currentVideoState, latestVideoStats, "手机已息屏，画面可能暂停")
                }
                Intent.ACTION_SCREEN_ON -> {
                    AppLog.info("Cast", "投屏期间手机亮屏：通知车机 VIDEO_RESUME 并请求关键帧")
                    currentVideoState = VideoSessionState.STREAMING
                    MobileLinkService.activeServerInstance?.notifyVideoResumed()
                    videoEncoder?.requestKeyFrame()
                    videoStateListener?.invoke(currentVideoState, latestVideoStats, null)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAST -> {
                AppLog.info("Cast", "收到停止投屏指令")
                MobileLinkService.activeServerInstance?.notifyVideoStopped("手机端主动停止投屏")
                stopCaptureAndSelf("手机端主动停止投屏")
                return START_NOT_STICKY
            }
            ACTION_START_CAST -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID) ?: VideoPreset.P720.id
                val lockLandscape = intent.getBooleanExtra(EXTRA_LOCK_LANDSCAPE, false)
                val preset = VideoPreset.fromId(presetId)
                val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                // 必须先启动 mediaProjection 前台服务，再调用 getMediaProjection
                startForegroundProjection(buildNotification("ArrizoLink 正在无线投屏", "画质：${preset.label}"))

                if (resultCode != Activity.RESULT_OK || projectionData == null) {
                    stopCaptureAndSelf("MediaProjection 授权无效或已取消")
                    return START_NOT_STICKY
                }
                val server = MobileLinkService.activeServerInstance
                if (server == null || !server.isRunning()) {
                    stopCaptureAndSelf("手机通信服务未运行，请先启动连接服务并连接车机")
                    return START_NOT_STICKY
                }

                // 停止旧采集实例（如有）
                releaseCaptureOnly()

                try {
                    val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val mp = pm.getMediaProjection(resultCode, projectionData)
                    if (mp == null) {
                        stopCaptureAndSelf("无法创建 MediaProjection 实例")
                        return START_NOT_STICKY
                    }
                    mp.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
                    mediaProjection = mp

                    val streamId = server.beginVideoSession()
                    activeStreamId = streamId
                    currentVideoState = VideoSessionState.STARTING
                    videoStateListener?.invoke(currentVideoState, latestVideoStats, null)

                    registerScreenReceiver()
                    if (lockLandscape) {
                        enableLandscapeOverlayIfAllowed()
                    }

                    val enc = ScreenVideoEncoder(
                        context = this,
                        mediaProjection = mp,
                        preset = preset,
                        streamId = streamId,
                        onConfigReady = { cfg ->
                            currentVideoState = VideoSessionState.STREAMING
                            server.notifyVideoConfig(cfg)
                            videoStateListener?.invoke(currentVideoState, latestVideoStats, null)
                        },
                        onFrameEncoded = { packet ->
                            server.enqueueVideoFrame(packet)
                        },
                        onStatsUpdated = { stats ->
                            val enriched = stats.copy(
                                sendQueueDepth = server.videoQueueDepth(),
                                droppedFrames = server.videoDroppedFrames()
                            )
                            latestVideoStats = enriched
                            videoStateListener?.invoke(currentVideoState, enriched, null)
                        },
                        onFatalError = { err ->
                            currentVideoState = VideoSessionState.ERROR
                            server.notifyVideoError(err)
                            videoStateListener?.invoke(currentVideoState, latestVideoStats, err)
                            stopCaptureAndSelf(err)
                        }
                    )
                    videoEncoder = enc
                    server.onKeyFrameRequested = { enc.requestKeyFrame() }
                    server.onRemoteVideoStopRequested = { reason ->
                        stopCaptureAndSelf("车机端停止投屏: $reason")
                    }
                    if (lockLandscape && orientationOverlayView != null) {
                        // 等待系统切换为横屏后再初始化编码器，尽量直接以横屏分辨率起播
                        mainHandler.postDelayed({
                            if (videoEncoder === enc) {
                                enc.start()
                            }
                        }, 280L)
                    } else {
                        enc.start()
                    }
                } catch (e: Exception) {
                    AppLog.error("Cast", "启动 MediaProjection 采集失败", e)
                    stopCaptureAndSelf("启动投屏失败: ${e.message}")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseCaptureOnly()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopCaptureAndSelf(reason: String) {
        releaseCaptureOnly()
        currentVideoState = VideoSessionState.IDLE
        latestVideoStats = MobileVideoStats()
        videoStateListener?.invoke(currentVideoState, latestVideoStats, reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCaptureOnly() {
        disableLandscapeOverlay()
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
            }
            screenReceiverRegistered = false
        }
        MobileLinkService.activeServerInstance?.let { srv ->
            srv.onKeyFrameRequested = null
            srv.onRemoteVideoStopRequested = null
            srv.endVideoSession()
        }
        videoEncoder?.stop()
        videoEncoder = null
        mediaProjection?.let { mp ->
            try {
                mp.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                mp.stop()
            } catch (_: Exception) {
            }
        }
        mediaProjection = null
    }

    private fun registerScreenReceiver() {
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
    }

    /**
     * 当用户显式开启「投屏锁定横屏」且已授予系统悬浮窗权限时，添加一个 0x0 透明不可交互覆盖层请求横屏，
     * 停止投屏时立即移除恢复手机原方向。
     */
    private fun enableLandscapeOverlayIfAllowed() {
        if (!Settings.canDrawOverlays(this)) {
            AppLog.warn("Cast", "未授予悬浮窗权限，跳过投屏锁定横屏")
            return
        }
        disableLandscapeOverlay()
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this)
            val lp = WindowManager.LayoutParams(
                0,
                0,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            wm.addView(view, lp)
            orientationOverlayView = view
            AppLog.info("Cast", "已启用投屏横屏锁定覆盖层（停止投屏后自动恢复）")
        } catch (e: Exception) {
            AppLog.warn("Cast", "启用投屏横屏锁定失败，回退跟随手机自然方向: ${e.message}")
        }
    }

    private fun disableLandscapeOverlay() {
        val view = orientationOverlayView ?: return
        orientationOverlayView = null
        mainHandler.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(view)
                AppLog.info("Cast", "已释放投屏横屏锁定，恢复手机自然方向")
            } catch (_: Exception) {
            }
        }
    }

    private fun startForegroundProjection(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "ArrizoLink 屏幕投屏服务",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP_CAST },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .addAction(0, "停止投屏", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START_CAST = "com.arrizolink.mobile.ACTION_START_CAST"
        const val ACTION_STOP_CAST = "com.arrizolink.mobile.ACTION_STOP_CAST"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PRESET_ID = "preset_id"
        const val EXTRA_LOCK_LANDSCAPE = "lock_landscape"

        private const val CHANNEL_ID = "arrizolink_screen_cast"
        private const val NOTIFICATION_ID = 18687

        @Volatile
        var currentVideoState: VideoSessionState = VideoSessionState.IDLE
            private set

        @Volatile
        var latestVideoStats: MobileVideoStats = MobileVideoStats()
            private set

        @Volatile
        var videoStateListener: ((VideoSessionState, MobileVideoStats, String?) -> Unit)? = null

        fun startCast(
            context: Context,
            resultCode: Int,
            data: Intent,
            preset: VideoPreset,
            lockLandscape: Boolean = false
        ) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_CAST
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_PRESET_ID, preset.id)
                putExtra(EXTRA_LOCK_LANDSCAPE, lockLandscape)
            }
            context.startForegroundService(intent)
        }

        fun stopCast(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP_CAST
            }
            context.startService(intent)
        }
    }
}
