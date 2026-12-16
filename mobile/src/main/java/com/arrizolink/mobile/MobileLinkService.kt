package com.arrizolink.mobile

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
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.arrizolink.protocol.ConnectionState
import com.arrizolink.protocol.ProtocolConfig

/**
 * 手机端前台通信服务（connectedDevice 类型）：
 * - 用户主动启动，状态栏常驻可见，并提供“停止服务”快捷操作。
 * - P02.1 息屏保活增强：运行期间持有 PARTIAL_WAKE_LOCK 与 WIFI_MODE_FULL_LOW_LATENCY，
 *   并监听息屏/亮屏与网络变化事件写入连续日志；服务停止时完整释放全部锁、回调、Socket 与协程。
 */
class MobileLinkService : Service() {

    private var commServer: MobileCommServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF ->
                    AppLog.info("KeepAlive", "手机屏幕已熄灭 (ACTION_SCREEN_OFF)，前台服务与 WakeLock/WifiLock 保持运行")
                Intent.ACTION_SCREEN_ON ->
                    AppLog.info("KeepAlive", "手机屏幕已点亮 (ACTION_SCREEN_ON)，当前会话=${latestSnapshot.connectionState.displayName}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AppLog.info("Service", "收到停止前台服务指令")
                stopServerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val ctrlPort = intent?.getIntExtra(EXTRA_CONTROL_PORT, ProtocolConfig.DEFAULT_CONTROL_PORT)
                    ?: ProtocolConfig.DEFAULT_CONTROL_PORT
                val dataPort = intent?.getIntExtra(EXTRA_DATA_PORT, ProtocolConfig.DEFAULT_DATA_PORT)
                    ?: ProtocolConfig.DEFAULT_DATA_PORT
                val discPort = intent?.getIntExtra(EXTRA_DISCOVERY_PORT, ProtocolConfig.DEFAULT_DISCOVERY_PORT)
                    ?: ProtocolConfig.DEFAULT_DISCOVERY_PORT

                startForegroundSafe(buildNotification("ArrizoLink 通信服务运行中", "等待车机连接 (端口 $ctrlPort)"))
                if (commServer?.isRunning() == true) {
                    AppLog.info("Service", "前台服务已在运行中，复用现有服务端实例")
                    return START_NOT_STICKY
                }
                acquireKeepAliveLocks()
                registerSystemMonitors()

                val store = MobileSecurityStore(this)
                val server = MobileCommServer(this, store) { snapshot ->
                    latestSnapshot = snapshot
                    updateNotification(snapshot)
                    stateListener?.invoke(snapshot)
                }
                commServer = server
                activeServerInstance = server
                if (!server.start(ctrlPort, dataPort, discPort)) {
                    stopServerAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseKeepAliveAndMonitors()
        commServer?.stop()
        if (activeServerInstance === commServer) {
            activeServerInstance = null
        }
        commServer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopServerAndSelf() {
        releaseKeepAliveAndMonitors()
        commServer?.stop()
        if (activeServerInstance === commServer) {
            activeServerInstance = null
        }
        commServer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireKeepAliveLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ArrizoLink:MobileLinkWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                // 设定 4 小时安全上限，服务停止时主动 release，不重复申请
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ArrizoLink:MobileWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
            AppLog.info("KeepAlive", "保活锁已就绪 (wakeLock=${wakeLock?.isHeld}, wifiLock=${wifiLock?.isHeld})")
        } catch (e: Exception) {
            AppLog.warn("KeepAlive", "申请保活锁异常: ${e.message}")
        }
    }

    private fun registerSystemMonitors() {
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
        if (networkCallback == null) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        AppLog.info("NetEvent", "手机网络可用: net=$network")
                    }

                    override fun onLost(network: Network) {
                        AppLog.warn("NetEvent", "手机网络断开: net=$network")
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        AppLog.info("NetEvent", "手机网络链路变化: iface=${linkProperties.interfaceName}")
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                networkCallback = cb
            } catch (e: Exception) {
                AppLog.warn("NetEvent", "注册网络监听失败: ${e.message}")
            }
        }
    }

    private fun releaseKeepAliveAndMonitors() {
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
            }
            screenReceiverRegistered = false
        }
        networkCallback?.let { cb ->
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
            networkCallback = null
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ArrizoLink 无线互联服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持手机与车机局域网通信及状态监控"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(snapshot: ServerSnapshot) {
        val title = when (snapshot.connectionState) {
            ConnectionState.CONNECTED -> "ArrizoLink 已连接车机"
            ConnectionState.PAIRING -> "ArrizoLink 等待配对确认"
            else -> "ArrizoLink 服务运行中"
        }
        val content = when (snapshot.connectionState) {
            ConnectionState.CONNECTED ->
                "${snapshot.connectedDeviceName ?: "车机"} (${snapshot.connectedRemoteIp ?: ""}) | RTT ${String.format("%.1f", snapshot.lastRttMs)}ms"
            else -> "控制端口 ${snapshot.controlPort} / 数据端口 ${snapshot.dataPort}，等待车机连接"
        }
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(title, content))
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MobileLinkService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止服务", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.arrizolink.mobile.ACTION_START_LINK_SERVICE"
        const val ACTION_STOP = "com.arrizolink.mobile.ACTION_STOP_LINK_SERVICE"
        const val EXTRA_CONTROL_PORT = "control_port"
        const val EXTRA_DATA_PORT = "data_port"
        const val EXTRA_DISCOVERY_PORT = "discovery_port"

        private const val CHANNEL_ID = "arrizolink_link_service"
        private const val NOTIFICATION_ID = 18686

        @Volatile
        var activeServerInstance: MobileCommServer? = null
            private set

        @Volatile
        var latestSnapshot: ServerSnapshot = ServerSnapshot()
            private set

        @Volatile
        var stateListener: ((ServerSnapshot) -> Unit)? = null

        fun startService(
            context: Context,
            controlPort: Int = ProtocolConfig.DEFAULT_CONTROL_PORT,
            dataPort: Int = ProtocolConfig.DEFAULT_DATA_PORT,
            discoveryPort: Int = ProtocolConfig.DEFAULT_DISCOVERY_PORT
        ) {
            val intent = Intent(context, MobileLinkService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONTROL_PORT, controlPort)
                putExtra(EXTRA_DATA_PORT, dataPort)
                putExtra(EXTRA_DISCOVERY_PORT, discoveryPort)
            }
            context.startForegroundService(intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, MobileLinkService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
