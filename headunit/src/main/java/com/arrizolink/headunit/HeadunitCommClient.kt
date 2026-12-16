package com.arrizolink.headunit

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Debug
import android.os.SystemClock
import android.view.Surface
import com.arrizolink.protocol.CertificateMismatchException
import com.arrizolink.protocol.ConnStage
import com.arrizolink.protocol.ConnectionState
import com.arrizolink.protocol.ControlFrameCodec
import com.arrizolink.protocol.ControlMessage
import com.arrizolink.protocol.ControlMessageType
import com.arrizolink.protocol.DataFrameCodec
import com.arrizolink.protocol.DataFrameType
import com.arrizolink.protocol.DiscoveredDevice
import com.arrizolink.protocol.DiscoveryProtocol
import com.arrizolink.protocol.PairingCaptureTrustManager
import com.arrizolink.protocol.PairingSecurity
import com.arrizolink.protocol.PinnedCertTrustManager
import com.arrizolink.protocol.ProtocolConfig
import com.arrizolink.protocol.ReconnectPolicy
import com.arrizolink.protocol.RttStats
import com.arrizolink.protocol.RttSummary
import com.arrizolink.protocol.ThroughputCalculator
import com.arrizolink.protocol.ThroughputResult
import com.arrizolink.protocol.TlsDiagnostics
import com.arrizolink.protocol.VideoFramePacket
import com.arrizolink.protocol.VideoSessionState
import com.arrizolink.protocol.VideoStreamConfig
import com.arrizolink.protocol.WifiBandUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager

data class ClientSnapshot(
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val targetHost: String = "",
    val targetControlPort: Int = ProtocolConfig.DEFAULT_CONTROL_PORT,
    val targetDataPort: Int = ProtocolConfig.DEFAULT_DATA_PORT,
    val serverDeviceId: String? = null,
    val serverDeviceName: String? = null,
    val paired: Boolean = false,
    val connectedSinceElapsedMs: Long = 0L,
    val connectedSinceWallMs: Long = 0L,
    val lastHeartbeatMs: Long = 0L,
    val lastHeartbeatSentMs: Long = 0L,
    val heartbeatsSent: Long = 0L,
    val heartbeatsReceived: Long = 0L,
    val heartbeatTimeouts: Long = 0L,
    val heartbeatStopReason: String = "",
    val abnormalDisconnects: Int = 0,
    val autoReconnects: Int = 0,
    val tlsAuthErrorCount: Int = 0,
    val lastDisconnectReason: String = "",
    val lastRttMs: Double = 0.0,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val currentSendMbps: Double = 0.0,
    val currentRecvMbps: Double = 0.0,
    val discoveredDevices: List<DiscoveredDevice> = emptyList(),
    val discoveryHint: String = "",
    val lastRttSummary: RttSummary? = null,
    val lastSpeedTestResult: ThroughputResult? = null,
    val speedTestRunning: Boolean = false,
    val rttTestRunning: Boolean = false,
    val videoState: VideoSessionState = VideoSessionState.IDLE,
    val videoConfig: VideoStreamConfig? = null,
    val videoStats: HeadunitVideoStats = HeadunitVideoStats(),
    val videoNotice: String? = null,
    val lastError: String? = null
)

/**
 * 车机端双通道 TLS 客户端：
 * - UDP 局域网发现 + 手动 IP 连接
 * - 首次显式配对（证书指纹绑定 + 6 位短码 + 手机端确认）+ 后续严格证书固定（PinnedCertTrustManager）
 * - 心跳检测（3s 周期 / 10s 超时）+ 指数退避自动重连（主动断开即停）
 * - 独立数据通道吞吐量测试（双向 2~20Mbps，10/30/60s）与并发 RTT 测试
 */
class HeadunitCommClient(
    context: Context,
    private val securityStore: HeadunitSecurityStore,
    private val onStateChanged: (ClientSnapshot) -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconnectPolicy = ReconnectPolicy()
    private val rttStats = RttStats()
    private val connectionGeneration = AtomicLong(0L)
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val heartbeatTimeoutsDuringSpeedTest = AtomicInteger(0)
    private val abnormalDisconnectCount = AtomicInteger(0)
    private val autoReconnectCount = AtomicInteger(0)
    private val tlsAuthErrorCount = AtomicInteger(0)
    private val heartbeatsSent = AtomicLong(0L)
    private val heartbeatsReceived = AtomicLong(0L)
    private val heartbeatTimeoutsTotal = AtomicLong(0L)
    private val speedTestStopFlag = AtomicBoolean(false)
    private val intentionalClose = AtomicBoolean(false)
    private val historyPrefs = appContext.getSharedPreferences("arrizolink_headunit_perf_history", Context.MODE_PRIVATE)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var cachedPerfHistory: List<ThroughputResult>? = null
    private val networkEventsLock = Any()
    private val networkEvents = ArrayDeque<String>(30)

    init {
        registerLanNetworkRecoveryCallback()
    }

    private val writeLock = Any()
    private val pendingPings = ConcurrentHashMap<String, Long>()

    @Volatile private var controlSocket: SSLSocket? = null
    @Volatile private var dataSocket: SSLSocket? = null
    @Volatile private var videoSocket: SSLSocket? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var dataChannelToken: String? = null
    @Volatile private var pinnedCertHex: String? = null
    @Volatile private var activeVideoStreamId: Int = 0
    @Volatile private var videoState: VideoSessionState = VideoSessionState.IDLE
    @Volatile private var videoConfig: VideoStreamConfig? = null
    @Volatile private var videoStats: HeadunitVideoStats = HeadunitVideoStats()
    @Volatile private var videoNotice: String? = null
    @Volatile var onVideoSizeChanged: ((Int, Int) -> Unit)? = null
    @Volatile var onVideoAutoOpenRequested: (() -> Unit)? = null

    private val videoDecoder = HeadunitVideoDecoder(
        onVideoSizeChanged = { w, h -> onVideoSizeChanged?.invoke(w, h) },
        onStatsUpdated = { st ->
            videoStats = st
            emitSnapshot()
        },
        onRequestKeyFrame = { reason -> requestKeyFrame(reason) },
        onDecoderError = { err ->
            videoState = VideoSessionState.ERROR
            videoNotice = err
            emitSnapshot()
        }
    )

    @Volatile private var state = ConnectionState.DISCONNECTED
    @Volatile private var targetHost = ""
    @Volatile private var targetControlPort = ProtocolConfig.DEFAULT_CONTROL_PORT
    @Volatile private var targetDataPort = ProtocolConfig.DEFAULT_DATA_PORT
    @Volatile private var serverDeviceId: String? = null
    @Volatile private var serverDeviceName: String? = null
    @Volatile private var connectedSinceElapsedMs = 0L
    @Volatile private var connectedSinceWallMs = 0L
    @Volatile private var lastHeartbeatMs = 0L
    @Volatile private var lastHeartbeatSentMs = 0L
    @Volatile private var heartbeatStopReason = ""
    @Volatile private var lastDisconnectReason = ""
    @Volatile private var lastRttMs = 0.0
    @Volatile private var currentSendMbps = 0.0
    @Volatile private var currentRecvMbps = 0.0
    @Volatile private var discoveredDevices: List<DiscoveredDevice> = emptyList()
    @Volatile private var discoveryHint = ""
    @Volatile private var lastRttSummary: RttSummary? = null
    @Volatile private var lastSpeedTestResult: ThroughputResult? = null
    @Volatile private var speedTestRunning = false
    @Volatile private var rttTestRunning = false
    @Volatile private var lastError: String? = null

    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var discoveryJob: Job? = null
    private var rttTestJob: Job? = null
    private var speedTestJob: Job? = null
    private var videoReceiveJob: Job? = null

    fun getHeadunitDisplayName(): String {
        val prefs = appContext.getSharedPreferences("arrizolink_headunit_prefs", Context.MODE_PRIVATE)
        return prefs.getString("headunit_name", "艾瑞泽8车机")?.ifBlank { "艾瑞泽8车机" } ?: "艾瑞泽8车机"
    }

    /**
     * UDP 局域网设备发现（自动发现失败绝不影响手动 IP 连接）。
     */
    fun discoverDevices(discoveryPort: Int = ProtocolConfig.DEFAULT_DISCOVERY_PORT) {
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            val prevState = state
            if (prevState == ConnectionState.DISCONNECTED || prevState == ConnectionState.ERROR) {
                state = ConnectionState.DISCOVERING
            }
            discoveryHint = "正在通过 UDP 端口 $discoveryPort 搜索局域网内的手机端..."
            emitSnapshot()

            val netSnap = HeadunitNetworkHelper.inspect(appContext)
            if (netSnap.localIpv4List.isEmpty()) {
                discoveryHint = "当前未检测到可用局域网 IPv4（Wi-Fi: ${netSnap.wifiStateText}），请先在车机系统连接手机热点，或直接使用手动 IP 连接。"
                if (state == ConnectionState.DISCOVERING) state = ConnectionState.DISCONNECTED
                emitSnapshot()
                return@launch
            }

            val found = LinkedHashMap<String, DiscoveredDevice>()
            var udpSocket: DatagramSocket? = null
            try {
                udpSocket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 450
                }
                val probe = DiscoveryProtocol.buildProbeRequest(getHeadunitDisplayName())
                repeat(2) {
                    for (bcast in netSnap.broadcastAddresses) {
                        try {
                            udpSocket.send(DatagramPacket(probe, probe.size, bcast, discoveryPort))
                        } catch (_: Exception) {
                        }
                    }
                    delay(200L)
                }

                val deadline = SystemClock.elapsedRealtime() + 2_200L
                val buf = ByteArray(DiscoveryProtocol.MAX_PACKET_BYTES)
                while (isActive && SystemClock.elapsedRealtime() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        udpSocket.receive(packet)
                        val senderIp = packet.address?.hostAddress ?: continue
                        val dev = DiscoveryProtocol.parseProbeResponse(packet.data, packet.length, senderIp)
                        if (dev != null) {
                            found[dev.deviceId] = dev
                            discoveredDevices = found.values.toList()
                            emitSnapshot()
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            } catch (e: Exception) {
                AppLog.warn("Discovery", "UDP 搜索异常: ${e.message}")
            } finally {
                try { udpSocket?.close() } catch (_: Exception) { }
            }

            discoveredDevices = found.values.toList()
            discoveryHint = if (discoveredDevices.isEmpty()) {
                "未发现手机端。可能原因：1) 手机端服务尚未启动；2) 当前热点或路由器限制了 UDP 广播；3) 不在同一局域网。请直接使用下方“手动 IP 连接”。"
            } else {
                "已发现 ${discoveredDevices.size} 台手机设备，点击设备或直接连接。"
            }
            if (state == ConnectionState.DISCOVERING) {
                state = ConnectionState.DISCONNECTED
            }
            AppLog.info("Discovery", "UDP 搜索结束: 发现 ${discoveredDevices.size} 台设备")
            emitSnapshot()
        }
    }

    /**
     * 连接到指定手机端（若提供 6 位配对码则执行首次配对流程，否则使用已保存的可信凭据与固定证书直连）。
     */
    fun connect(
        host: String,
        controlPort: Int = ProtocolConfig.DEFAULT_CONTROL_PORT,
        pairingCode: String? = null,
        expectedServerDeviceId: String? = null
    ) {
        val trimmedHost = host.trim()
        if (trimmedHost.isBlank() || controlPort !in 1..65535) {
            lastError = "请输入有效的手机 IPv4 地址和端口号"
            state = ConnectionState.ERROR
            emitSnapshot()
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null
        reconnectPolicy.onNewConnectIntent()
        targetHost = trimmedHost
        targetControlPort = controlPort
        lastError = null

        val gen = connectionGeneration.incrementAndGet()
        closeSocketsOnly()
        connectJob?.cancel()
        connectJob = scope.launch {
            runConnectAndReadLoop(gen, trimmedHost, controlPort, pairingCode?.trim()?.ifBlank { null }, expectedServerDeviceId)
        }
    }

    /**
     * 用户主动断开连接：立即停止自动重连与所有测试任务。
     */
    fun disconnect(manual: Boolean = true) {
        intentionalClose.set(true)
        lastDisconnectReason = if (manual) "MANUAL_DISCONNECT: 车机端主动断开" else "CLOSING: 会话关闭"
        heartbeatStopReason = lastDisconnectReason
        if (manual) {
            reconnectPolicy.onManualDisconnect()
        }
        val gen = connectionGeneration.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        rttTestJob?.cancel()
        rttTestJob = null
        speedTestStopFlag.set(true)
        speedTestJob?.cancel()
        speedTestJob = null
        speedTestRunning = false
        rttTestRunning = false

        val sock = controlSocket
        val sid = sessionId
        if (sock != null && sid != null) {
            scope.launch {
                try {
                    sendControlMessage(
                        sock,
                        ControlMessage(
                            type = ControlMessageType.DISCONNECT,
                            sessionId = sid,
                            data = JSONObject().put("reason", if (manual) "车机端主动断开" else "会话关闭")
                        )
                    )
                } catch (_: Exception) {
                } finally {
                    if (connectionGeneration.get() == gen) {
                        closeSocketsOnly()
                    }
                }
            }
        } else {
            closeSocketsOnly()
        }

        connectJob?.cancel()
        connectJob = null
        state = ConnectionState.DISCONNECTED
        connectedSinceElapsedMs = 0L
        currentSendMbps = 0.0
        currentRecvMbps = 0.0
        AppLog.info("Client", if (manual) "车机端主动断开连接，已停止自动重连" else "连接已关闭")
        emitSnapshot()
    }

    fun destroy() {
        unregisterLanNetworkCallback()
        disconnect(manual = true)
        discoveryJob?.cancel()
        scope.cancel()
    }

    /**
     * 监听车机 Wi-Fi / 以太网恢复事件：若当前处于自动重连等待中，网络恢复后立即唤醒重连，缩短恢复耗时。
     */
    private fun registerLanNetworkRecoveryCallback() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    recordNetworkEvent("网络可用: $network")
                    AppLog.info("NetEvent", "车机局域网网络已可用: net=$network")
                    if (state == ConnectionState.RECONNECTING && reconnectPolicy.shouldReconnect() && targetHost.isNotBlank()) {
                        AppLog.info("Reconnect", "检测到车机网络恢复，立即触发快速重连至 $targetHost:$targetControlPort")
                        reconnectJob?.cancel()
                        reconnectJob = scope.launch {
                            delay(400L)
                            if (reconnectPolicy.shouldReconnect() && state == ConnectionState.RECONNECTING) {
                                autoReconnectCount.incrementAndGet()
                                val nextGen = connectionGeneration.incrementAndGet()
                                connectJob = scope.launch {
                                    runConnectAndReadLoop(nextGen, targetHost, targetControlPort, null, serverDeviceId)
                                }
                            }
                        }
                    }
                }

                override fun onLost(network: Network) {
                    recordNetworkEvent("网络断开: $network")
                    AppLog.warn("NetEvent", "车机局域网网络已断开: net=$network")
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (e: Exception) {
            AppLog.warn("NetEvent", "注册车机网络监听失败: ${e.message}")
        }
    }

    private fun unregisterLanNetworkCallback() {
        networkCallback?.let { cb ->
            try {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
            networkCallback = null
        }
    }

    fun recordNetworkEvent(event: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(networkEventsLock) {
            if (networkEvents.size >= 30) networkEvents.removeFirst()
            networkEvents.addLast("$ts $event")
        }
    }

    fun getNetworkEvents(): List<String> = synchronized(networkEventsLock) { networkEvents.toList() }

    fun getPerfHistory(): List<ThroughputResult> {
        cachedPerfHistory?.let { return it }
        val raw = historyPrefs.getString("history_json", null) ?: return emptyList<ThroughputResult>().also { cachedPerfHistory = it }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { parseThroughputResult(arr.getJSONObject(it)) }.also { cachedPerfHistory = it }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearPerfHistory() {
        cachedPerfHistory = emptyList()
        historyPrefs.edit().remove("history_json").apply()
    }

    private fun appendPerfHistory(result: ThroughputResult) {
        val list = (listOf(result) + getPerfHistory()).take(20)
        cachedPerfHistory = list
        val arr = JSONArray()
        list.forEach { arr.put(throughputResultToJson(it)) }
        historyPrefs.edit().putString("history_json", arr.toString()).apply()
    }

    fun sendTestMessage(text: String) {
        val sock = controlSocket ?: return
        val sid = sessionId ?: return
        scope.launch {
            try {
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.TEST_MESSAGE,
                        sessionId = sid,
                        data = JSONObject().put("text", text)
                    )
                )
                AppLog.info("Control", "已向手机发送测试消息")
            } catch (e: Exception) {
                AppLog.error("Control", "发送测试消息失败", e)
            }
        }
    }

    fun startRttTest(count: Int) {
        val sock = controlSocket
        val sid = sessionId
        if (sock == null || sid == null || state != ConnectionState.CONNECTED) {
            AppLog.warn("RttTest", "当前未建立已认证连接，无法启动 RTT 测试")
            return
        }
        rttTestJob?.cancel()
        rttStats.reset()
        rttTestRunning = true
        emitSnapshot()

        rttTestJob = scope.launch {
            AppLog.info("RttTest", "开始车机->手机 RTT 测试: 次数=${if (count <= 0) "持续" else count}")
            var sent = 0
            while (isActive && sessionId == sid && (count <= 0 || sent < count)) {
                val msgId = UUID.randomUUID().toString()
                val startNs = SystemClock.elapsedRealtimeNanos()
                pendingPings[msgId] = startNs
                try {
                    sendControlMessage(
                        sock,
                        ControlMessage(
                            type = ControlMessageType.PING,
                            messageId = msgId,
                            sessionId = sid,
                            data = JSONObject().put("probe", true)
                        )
                    )
                } catch (e: Exception) {
                    pendingPings.remove(msgId)
                    AppLog.error("RttTest", "RTT 探针发送失败", e)
                    break
                }
                sent++
                var waited = 0L
                while (pendingPings.containsKey(msgId) && waited < 1_500L && isActive) {
                    delay(15L)
                    waited += 15L
                }
                if (pendingPings.remove(msgId) != null) {
                    rttStats.recordTimeout()
                }
                lastRttSummary = rttStats.snapshot()
                emitSnapshot()
                delay(60L)
            }
            rttTestRunning = false
            lastRttSummary = rttStats.snapshot()
            AppLog.info(
                "RttTest",
                "RTT 测试完成: 成功=${lastRttSummary?.successCount}/${lastRttSummary?.totalSent}, 平均=${String.format("%.1f", lastRttSummary?.avgMs ?: 0.0)}ms, P95=${String.format("%.1f", lastRttSummary?.p95Ms ?: 0.0)}ms"
            )
            emitSnapshot()
        }
    }

    fun stopRttTest() {
        rttTestJob?.cancel()
        rttTestJob = null
        rttTestRunning = false
        emitSnapshot()
    }

    /**
     * 启动独立数据通道吞吐量测试（支持 MOBILE_TO_HEADUNIT 与 HEADUNIT_TO_MOBILE）。
     */
    fun startSpeedTest(direction: String, targetMbps: Double, durationSec: Int) {
        val ctrlSock = controlSocket
        val sid = sessionId
        val token = dataChannelToken
        val certHex = pinnedCertHex
        if (ctrlSock == null || sid == null || token == null || certHex == null || state != ConnectionState.CONNECTED) {
            AppLog.warn("SpeedTest", "当前未认证连接，无法启动吞吐量测试")
            return
        }
        speedTestJob?.cancel()
        speedTestStopFlag.set(false)
        heartbeatTimeoutsDuringSpeedTest.set(0)
        speedTestRunning = true
        currentSendMbps = 0.0
        currentRecvMbps = 0.0
        emitSnapshot()

        speedTestJob = scope.launch {
            AppLog.info("SpeedTest", "启动吞吐量测试: 方向=$direction, 目标=${targetMbps}Mbps, 时长=${durationSec}s")
            var ds: SSLSocket? = null
            try {
                // 1. 先通过控制通道通知手机端准备
                sendControlMessage(
                    ctrlSock,
                    ControlMessage(
                        type = ControlMessageType.SPEED_TEST_START,
                        sessionId = sid,
                        data = JSONObject().apply {
                            put("direction", direction)
                            put("targetMbps", targetMbps)
                            put("durationSec", durationSec)
                        }
                    )
                )

                // 2. 建立独立数据通道 TLS 连接（使用相同固定证书指纹校验）
                ds = openTlsSocket(TlsDiagnostics.newConnectionId(), targetHost, targetDataPort, PinnedCertTrustManager(certHex))
                dataSocket = ds
                val authBytes = "$sid|$token".toByteArray(Charsets.UTF_8)
                DataFrameCodec.writeFrame(ds.outputStream, DataFrameType.AUTH, 0, SystemClock.elapsedRealtimeNanos(), authBytes)
                val authAck = DataFrameCodec.readFrame(ds.inputStream)
                if (authAck.frameType != DataFrameType.AUTH_OK) {
                    throw IllegalStateException("数据通道会话认证被手机端拒绝")
                }

                // 3. 按方向执行二进制收发测试（测试期间控制通道心跳继续运行）
                if (direction == "MOBILE_TO_HEADUNIT") {
                    runHeadunitReceiveSpeedTest(ds, ctrlSock, sid, targetMbps, durationSec)
                } else {
                    runHeadunitSendSpeedTest(ds, targetMbps, durationSec)
                }
            } catch (e: Exception) {
                AppLog.error("SpeedTest", "吞吐量测试异常", e)
                lastError = "吞吐量测试异常: ${e.message}"
            } finally {
                closeQuietly(ds)
                if (dataSocket === ds) dataSocket = null
                speedTestRunning = false
                currentSendMbps = 0.0
                currentRecvMbps = 0.0
                emitSnapshot()
            }
        }
    }

    fun stopSpeedTest() {
        speedTestStopFlag.set(true)
        speedTestJob?.cancel()
        speedTestJob = null
        speedTestRunning = false
        closeQuietly(dataSocket)
        dataSocket = null
        val sock = controlSocket
        val sid = sessionId
        if (sock != null && sid != null) {
            scope.launch {
                try {
                    sendControlMessage(sock, ControlMessage(type = ControlMessageType.SPEED_TEST_STOP, sessionId = sid))
                } catch (_: Exception) {
                }
            }
        }
        emitSnapshot()
    }

    // ==================== P03 实时视频投屏接收与解码管理 ====================

    fun attachVideoSurface(surface: Surface?) {
        videoDecoder.attachSurface(surface)
    }

    fun detachVideoSurface() {
        videoDecoder.detachSurface()
    }

    fun requestKeyFrame(reason: String = "车机请求关键帧") {
        val sock = controlSocket ?: return
        val sid = sessionId ?: return
        if (state != ConnectionState.CONNECTED || activeVideoStreamId == 0) return
        scope.launch {
            try {
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.VIDEO_KEYFRAME_REQUEST,
                        sessionId = sid,
                        data = JSONObject().apply {
                            put("streamId", activeVideoStreamId)
                            put("reason", reason)
                        }
                    )
                )
            } catch (_: Exception) {
            }
        }
    }

    fun requestVideoStop(reason: String = "车机端主动退出投屏") {
        val sock = controlSocket
        val sid = sessionId
        val streamId = activeVideoStreamId
        stopVideoReceivingOnly(reason)
        if (sock != null && sid != null && streamId != 0) {
            scope.launch {
                try {
                    sendControlMessage(
                        sock,
                        ControlMessage(
                            type = ControlMessageType.VIDEO_STOP,
                            sessionId = sid,
                            data = JSONObject().apply {
                                put("streamId", streamId)
                                put("reason", reason)
                            }
                        )
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startVideoReceiving(streamId: Int, videoDataPort: Int) {
        if (speedTestRunning) {
            stopSpeedTest()
        }
        stopVideoReceivingOnly(null)
        activeVideoStreamId = streamId
        videoState = VideoSessionState.STARTING
        videoNotice = "正在建立视频专用 TLS 数据通道..."
        videoStats = HeadunitVideoStats()
        videoDecoder.startSession(streamId)
        emitSnapshot()
        onVideoAutoOpenRequested?.invoke()

        val sid = sessionId ?: return
        val token = dataChannelToken ?: return
        val certHex = pinnedCertHex ?: return

        videoReceiveJob = scope.launch {
            var vs: SSLSocket? = null
            try {
                vs = openTlsSocket(
                    TlsDiagnostics.newConnectionId(),
                    targetHost,
                    videoDataPort,
                    PinnedCertTrustManager(certHex)
                )
                videoSocket = vs
                val authBytes = "$sid|$token|VIDEO".toByteArray(Charsets.UTF_8)
                DataFrameCodec.writeFrame(vs.outputStream, DataFrameType.AUTH, 0, SystemClock.elapsedRealtimeNanos(), authBytes)
                val ack = DataFrameCodec.readFrame(vs.inputStream)
                if (ack.frameType != DataFrameType.AUTH_OK) {
                    throw IllegalStateException("视频数据通道会话认证被拒绝")
                }
                vs.soTimeout = 10_000
                videoState = VideoSessionState.STREAMING
                videoNotice = null
                AppLog.info("Video", "车机视频数据通道已认证就绪 (streamId=$streamId, port=$videoDataPort)")
                emitSnapshot()

                val reusableBuf = ByteArray(ProtocolConfig.MAX_DATA_PAYLOAD_BYTES)
                val input = vs.inputStream
                while (isActive && activeVideoStreamId == streamId && !vs.isClosed) {
                    val frame = try {
                        DataFrameCodec.readFrame(input, reusableBuf)
                    } catch (_: SocketTimeoutException) {
                        // 手机息屏或静态画面无新帧时允许读超时，继续等待
                        continue
                    }
                    bytesReceived.addAndGet((frame.payloadLength + DataFrameCodec.HEADER_BYTES).toLong())
                    val frameStreamId = frame.flags and 0xFFFF
                    if (frameStreamId != 0 && frameStreamId != streamId) continue
                    when (frame.frameType) {
                        DataFrameType.VIDEO_CONFIG_DATA,
                        DataFrameType.VIDEO_FRAME_IDR,
                        DataFrameType.VIDEO_FRAME_DELTA -> {
                            val payloadCopy = frame.payload.copyOf(frame.payloadLength)
                            videoDecoder.enqueuePacket(
                                VideoFramePacket(
                                    streamId = streamId,
                                    sequence = frame.sequence,
                                    ptsUs = frame.timestampNs,
                                    frameType = frame.frameType,
                                    data = payloadCopy
                                )
                            )
                        }
                        else -> Unit
                    }
                }
            } catch (e: Exception) {
                if (activeVideoStreamId == streamId && !intentionalClose.get()) {
                    AppLog.warn("Video", "车机视频数据通道中断: ${e.message}")
                    videoState = VideoSessionState.ERROR
                    videoNotice = "视频流中断: ${e.message}"
                    emitSnapshot()
                }
            } finally {
                closeQuietly(vs)
                if (videoSocket === vs) videoSocket = null
            }
        }
    }

    private fun stopVideoReceivingOnly(notice: String?) {
        activeVideoStreamId = 0
        videoReceiveJob?.cancel()
        videoReceiveJob = null
        closeQuietly(videoSocket)
        videoSocket = null
        videoDecoder.stopSession()
        videoState = VideoSessionState.IDLE
        videoConfig = null
        videoStats = HeadunitVideoStats()
        videoNotice = notice
        emitSnapshot()
    }

    private suspend fun runConnectAndReadLoop(
        gen: Long,
        host: String,
        port: Int,
        pairingCode: String?,
        expectedServerDeviceId: String?
    ) {
        val rawCandidate = if (expectedServerDeviceId != null) {
            securityStore.findByDeviceId(expectedServerDeviceId)
        } else {
            securityStore.listTrustedMobiles().firstOrNull { it.lastHostIp == host }
                ?: securityStore.findMostRecent()
        }
        // 严格校验本地信任记录有效性（必须同时具备非空凭据与 64 位 SHA-256 指纹）
        val trustedCandidate = rawCandidate?.takeIf {
            it.deviceToken.isNotBlank() && it.serverCertSha256Hex.length == 64
        }

        val isPairingAttempt = !pairingCode.isNullOrBlank()
        if (!isPairingAttempt && trustedCandidate == null) {
            if (connectionGeneration.get() == gen) {
                reconnectPolicy.onManualDisconnect()
                state = ConnectionState.ERROR
                lastDisconnectReason = "UNPAIRED_NO_CODE: 未配对且未输入配对码"
                lastError = "未配对设备：请先在手机端生成 6 位配对码并在此输入后再连接（未发起 TCP/TLS 连接）"
                AppLog.warn("Client", "阻止连接：$lastError")
                emitSnapshot()
            }
            return
        }
        intentionalClose.set(false)

        state = if (isPairingAttempt) ConnectionState.PAIRING else ConnectionState.CONNECTING
        emitSnapshot()

        val captureTm = if (isPairingAttempt) PairingCaptureTrustManager() else null
        val tm: TrustManager = captureTm ?: PinnedCertTrustManager(trustedCandidate!!.serverCertSha256Hex)

        val connId = TlsDiagnostics.newConnectionId()
        var currentStage = ConnStage.TCP_CONNECT_START
        var sock: SSLSocket? = null
        try {
            sock = openTlsSocket(connId, host, port, tm) { stage -> currentStage = stage }
            if (connectionGeneration.get() != gen) {
                closeQuietly(sock)
                return
            }
            controlSocket = sock
            val input = sock.inputStream

            // 1. 发送 HELLO
            currentStage = ConnStage.APPLICATION_HELLO_START
            AppLog.info("Control", "[$connId] ${ConnStage.APPLICATION_HELLO_START} | target=$host:$port")
            sendControlMessage(
                sock,
                ControlMessage(
                    type = ControlMessageType.HELLO,
                    data = JSONObject().apply {
                        put("deviceId", securityStore.localDeviceId)
                        put("deviceName", getHeadunitDisplayName())
                        put("platform", "Android 10 Headunit")
                    }
                )
            )
            currentStage = ConnStage.APPLICATION_HELLO_SENT
            AppLog.info("Control", "[$connId] ${ConnStage.APPLICATION_HELLO_SENT}")
            val helloAck = ControlFrameCodec.readMessage(input)
            if (helloAck.type != ControlMessageType.HELLO_ACK) {
                throw IllegalStateException("握手失败，收到非预期响应: ${helloAck.type}")
            }
            currentStage = ConnStage.APPLICATION_HELLO_ACK
            AppLog.info("Control", "[$connId] ${ConnStage.APPLICATION_HELLO_ACK} | server=${helloAck.data.optString("serverDeviceName")}")
            val srvDeviceId = helloAck.data.optString("serverDeviceId", "")
            val srvName = helloAck.data.optString("serverDeviceName", "ArrizoLink 手机")
            val challenge = helloAck.data.optString("challenge", "")
            targetDataPort = helloAck.data.optInt("dataPort", ProtocolConfig.DEFAULT_DATA_PORT)
            serverDeviceId = srvDeviceId
            serverDeviceName = srvName

            // 2. 首次配对流程（需要手机端用户显式确认）
            var activeTrusted = securityStore.findByDeviceId(srvDeviceId)
            if (isPairingAttempt) {
                val seenFp = captureTm?.capturedSha256Hex
                    ?: throw IllegalStateException("未捕获服务端 TLS 证书指纹")
                state = ConnectionState.PAIRING
                emitSnapshot()
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.PAIR_REQUEST,
                        data = JSONObject().apply {
                            put("deviceId", securityStore.localDeviceId)
                            put("deviceName", getHeadunitDisplayName())
                            put("pairingCode", pairingCode)
                            put("seenCertFingerprint", seenFp)
                        }
                    )
                )
                currentStage = ConnStage.PAIR_REQUEST_SENT
                AppLog.info("Pairing", "[$connId] ${ConnStage.PAIR_REQUEST_SENT} | 等待手机端确认 (seenFpShort=${PairingSecurity.shortFingerprint(seenFp)})")
                // 等待手机端用户点击确认（最长 50s）
                sock.soTimeout = 50_000
                val pairResp = ControlFrameCodec.readMessage(input)
                sock.soTimeout = ProtocolConfig.HEARTBEAT_TIMEOUT_MS.toInt() + 2_000
                if (pairResp.type != ControlMessageType.PAIR_RESPONSE || !pairResp.data.optBoolean("accepted", false)) {
                    val reason = pairResp.data.optString("reason", "手机端拒绝配对")
                    throw IllegalStateException("配对未通过: $reason")
                }
                val newToken = pairResp.data.getString("deviceToken")
                val confirmedFp = pairResp.data.getString("serverCertFingerprint")
                if (!confirmedFp.equals(seenFp, ignoreCase = true)) {
                    throw IllegalStateException("服务端回传证书指纹不一致，中止信任建立")
                }
                val now = System.currentTimeMillis()
                activeTrusted = TrustedMobile(
                    serverDeviceId = srvDeviceId,
                    serverDeviceName = srvName,
                    deviceToken = newToken,
                    serverCertSha256Hex = confirmedFp,
                    lastHostIp = host,
                    lastControlPort = port,
                    pairedAtMs = now,
                    lastConnectedAtMs = now
                )
                securityStore.saveTrustedMobile(activeTrusted)
                AppLog.info("Pairing", "首次配对成功，已使用 Keystore 加密保存手机信任凭据与证书指纹")
            }

            val trusted = activeTrusted
                ?: throw IllegalStateException("未找到该手机的本地信任凭据，请先完成首次配对")

            // 3. 挑战-应答 HMAC-SHA256 身份认证
            state = ConnectionState.AUTHENTICATING
            emitSnapshot()
            val nonce = PairingSecurity.generateNonce()
            val hmac = PairingSecurity.computeAuthHmac(
                deviceToken = trusted.deviceToken,
                challenge = challenge,
                deviceId = securityStore.localDeviceId,
                nonce = nonce
            )
            sendControlMessage(
                sock,
                ControlMessage(
                    type = ControlMessageType.AUTH_REQUEST,
                    data = JSONObject().apply {
                        put("deviceId", securityStore.localDeviceId)
                        put("deviceName", getHeadunitDisplayName())
                        put("nonce", nonce)
                        put("hmac", hmac)
                    }
                )
            )
            val authResp = ControlFrameCodec.readMessage(input)
            if (authResp.type != ControlMessageType.AUTH_RESPONSE || !authResp.data.optBoolean("authenticated", false)) {
                val reason = authResp.data.optString("reason", "身份认证被拒绝")
                throw IllegalStateException(reason)
            }

            sessionId = authResp.data.getString("sessionId")
            dataChannelToken = authResp.data.getString("dataChannelToken")
            targetDataPort = authResp.data.optInt("dataPort", targetDataPort)
            pinnedCertHex = trusted.serverCertSha256Hex
            connectedSinceElapsedMs = SystemClock.elapsedRealtime()
            connectedSinceWallMs = System.currentTimeMillis()
            lastHeartbeatMs = SystemClock.elapsedRealtime()
            heartbeatStopReason = ""
            state = ConnectionState.CONNECTED
            currentStage = ConnStage.CONNECTED
            lastError = null
            reconnectPolicy.onConnected()

            securityStore.saveTrustedMobile(
                trusted.copy(
                    serverDeviceName = srvName,
                    lastHostIp = host,
                    lastControlPort = port,
                    lastConnectedAtMs = System.currentTimeMillis()
                )
            )

            // 上报车机基础信息
            sendControlMessage(
                sock,
                ControlMessage(
                    type = ControlMessageType.DEVICE_INFO,
                    sessionId = sessionId ?: "",
                    data = JSONObject().apply {
                        put("deviceName", getHeadunitDisplayName())
                        put("platform", "SEMIDRIVE x9 Android 10")
                        put("windowSize", "1533x720")
                    }
                )
            )

            AppLog.info("Client", "已通过 TLS 证书固定与身份认证，成功连接手机: $srvName ($host:$port)")
            emitSnapshot()

            // 4. 启动单一心跳协程
            startHeartbeatLoop(gen, sock, sessionId!!)

            // 5. 持续读取控制通道消息
            sock.soTimeout = ProtocolConfig.HEARTBEAT_TIMEOUT_MS.toInt() + 2_000
            while (scope.isActive && connectionGeneration.get() == gen && !sock.isClosed) {
                val msg = ControlFrameCodec.readMessage(input)
                bytesReceived.addAndGet(msg.toJsonString().length.toLong() + 4L)
                handleControlMessage(msg, sock)
            }
        } catch (_: EOFException) {
            if (connectionGeneration.get() == gen) {
                AppLog.warn("Client", "[$connId] 控制通道被手机端关闭 (stage=$currentStage)")
                scheduleReconnectIfAllowed(gen, "手机端关闭连接")
            }
        } catch (e: Exception) {
            if (connectionGeneration.get() == gen) {
                if (intentionalClose.get()) {
                    AppLog.info("Client", "[$connId] stage=${ConnStage.CLOSING} | 主动关闭连接结束读取循环: $lastDisconnectReason")
                    return
                }
                val certMismatch = hasCauseOfType(e, CertificateMismatchException::class.java) ||
                    hasCauseOfType(e, java.security.cert.CertificateException::class.java)
                val detail = TlsDiagnostics.formatExceptionDetail(
                    connId = connId,
                    stage = currentStage,
                    closeInfo = "headunit-client 异常中断(target=$host:$port, isPairing=$isPairingAttempt, certMismatch=$certMismatch)",
                    throwable = e
                )
                AppLog.error("Client", detail, e)

                if (certMismatch) {
                    // 证书指纹不匹配属于不可自动恢复的身份认证异常：立即停止自动重连，不自动覆盖旧信任记录
                    tlsAuthErrorCount.incrementAndGet()
                    reconnectPolicy.onManualDisconnect()
                    lastDisconnectReason = "AUTH_ERROR: TLS证书指纹不匹配"
                    lastError = "服务端 TLS 证书指纹与已保存记录不匹配，已停止自动重连。请核对手机身份后输入新配对码重新配对（未自动覆盖旧信任记录）"
                    state = ConnectionState.ERROR
                    closeSocketsOnly()
                    emitSnapshot()
                } else {
                    val msg = "${e.javaClass.simpleName}: ${e.message ?: "连接中断"} ($currentStage)"
                    lastError = msg
                    if (isPairingAttempt || msg.contains("配对") || msg.contains("认证")) {
                        tlsAuthErrorCount.incrementAndGet()
                        reconnectPolicy.onManualDisconnect()
                        lastDisconnectReason = "AUTH_ERROR: $msg"
                        state = ConnectionState.ERROR
                        closeSocketsOnly()
                        emitSnapshot()
                    } else {
                        lastDisconnectReason = "NETWORK_ERROR: $msg"
                        scheduleReconnectIfAllowed(gen, msg)
                    }
                }
            }
        } finally {
            if (connectionGeneration.get() == gen) {
                heartbeatJob?.cancel()
                heartbeatJob = null
                closeQuietly(sock)
                if (controlSocket === sock) controlSocket = null
            }
        }
    }

    private fun handleControlMessage(msg: ControlMessage, sock: SSLSocket) {
        when (msg.type) {
            ControlMessageType.PONG -> {
                lastHeartbeatMs = SystemClock.elapsedRealtime()
                heartbeatsReceived.incrementAndGet()
                val sentNs = pendingPings.remove(msg.messageId)
                if (sentNs != null) {
                    val rttMs = (SystemClock.elapsedRealtimeNanos() - sentNs) / 1_000_000.0
                    lastRttMs = rttMs
                    if (rttTestRunning) {
                        rttStats.recordSuccess(rttMs)
                        lastRttSummary = rttStats.snapshot()
                    }
                    emitSnapshot()
                }
            }
            ControlMessageType.PING -> {
                lastHeartbeatMs = SystemClock.elapsedRealtime()
                heartbeatsReceived.incrementAndGet()
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.PONG,
                        messageId = msg.messageId,
                        sessionId = sessionId ?: ""
                    )
                )
            }
            ControlMessageType.TEST_MESSAGE -> {
                val text = msg.data.optString("text", "")
                AppLog.info("Control", "收到手机测试消息: $text")
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.TEST_MESSAGE_ACK,
                        messageId = msg.messageId,
                        sessionId = sessionId ?: "",
                        data = JSONObject().put("echo", text)
                    )
                )
            }
            ControlMessageType.TEST_MESSAGE_ACK -> {
                AppLog.info("Control", "收到手机测试消息回执: ${msg.data.optString("echo", "")}")
            }
            ControlMessageType.SPEED_TEST_RESULT -> {
                val res = parseThroughputResult(msg.data)
                lastSpeedTestResult = res
                AppLog.info(
                    "SpeedTest",
                    "收到手机端汇总吞吐结果: 接收=${String.format("%.2f", res.actualReceiveMbps)}Mbps, 峰值=${String.format("%.2f", res.peakMbps)}Mbps, CRC错误=${res.crcErrors}"
                )
                emitSnapshot()
            }
            ControlMessageType.VIDEO_START -> {
                val streamId = msg.data.optInt("streamId", 1)
                val vPort = msg.data.optInt("dataPort", targetDataPort)
                AppLog.info("Video", "收到手机端 VIDEO_START: streamId=$streamId, dataPort=$vPort")
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.VIDEO_START_ACK,
                        messageId = msg.messageId,
                        sessionId = sessionId ?: "",
                        data = JSONObject().apply {
                            put("streamId", streamId)
                            put("accepted", true)
                        }
                    )
                )
                startVideoReceiving(streamId, vPort)
            }
            ControlMessageType.VIDEO_CONFIG -> {
                val cfg = VideoStreamConfig.fromJson(msg.data)
                videoConfig = cfg
                videoDecoder.updateConfig(cfg)
                if (videoState == VideoSessionState.STARTING) {
                    videoState = VideoSessionState.STREAMING
                }
                AppLog.info("Video", "收到视频流配置: ${cfg.width}x${cfg.height}@${cfg.fps}fps (${cfg.encoderName.ifBlank { cfg.codecMime }})")
                emitSnapshot()
            }
            ControlMessageType.VIDEO_PAUSE -> {
                val reason = msg.data.optString("reason", "手机端暂停采集")
                videoState = VideoSessionState.PAUSED
                videoNotice = reason
                AppLog.info("Video", "视频采集暂停: $reason")
                emitSnapshot()
            }
            ControlMessageType.VIDEO_RESUME -> {
                videoState = VideoSessionState.STREAMING
                videoNotice = null
                AppLog.info("Video", "视频采集恢复")
                requestKeyFrame("手机端亮屏恢复")
                emitSnapshot()
            }
            ControlMessageType.VIDEO_STOP -> {
                val reason = msg.data.optString("reason", "手机端已停止投屏")
                AppLog.info("Video", "收到手机端 VIDEO_STOP: $reason")
                stopVideoReceivingOnly(reason)
            }
            ControlMessageType.VIDEO_ERROR -> {
                val reason = msg.data.optString("reason", "手机端编码异常")
                AppLog.warn("Video", "收到手机端 VIDEO_ERROR: $reason")
                stopVideoReceivingOnly("手机端视频异常: $reason")
            }
            ControlMessageType.DISCONNECT -> {
                AppLog.info("Client", "手机端通知断开: ${msg.data.optString("reason", "")}")
                disconnect(manual = true)
            }
            ControlMessageType.ERROR -> {
                lastError = "${msg.data.optString("code")}: ${msg.data.optString("reason")}"
                AppLog.warn("Control", "收到服务端错误: $lastError")
                emitSnapshot()
            }
            ControlMessageType.UNKNOWN -> {
                AppLog.warn("Control", "收到未知消息类型: ${msg.rawType}，已忽略")
            }
            else -> Unit
        }
    }

    private fun startHeartbeatLoop(gen: Long, sock: SSLSocket, sid: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && connectionGeneration.get() == gen && !sock.isClosed) {
                delay(ProtocolConfig.HEARTBEAT_INTERVAL_MS)
                val silentMs = SystemClock.elapsedRealtime() - lastHeartbeatMs
                if (silentMs > ProtocolConfig.HEARTBEAT_TIMEOUT_MS) {
                    heartbeatTimeoutsTotal.incrementAndGet()
                    if (speedTestRunning) {
                        heartbeatTimeoutsDuringSpeedTest.incrementAndGet()
                    }
                    heartbeatStopReason = "HEARTBEAT_TIMEOUT(${silentMs}ms > ${ProtocolConfig.HEARTBEAT_TIMEOUT_MS}ms)"
                    AppLog.warn("Heartbeat", "控制通道心跳超时 ($heartbeatStopReason，已发=${heartbeatsSent.get()}，已收=${heartbeatsReceived.get()})，触发重连")
                    closeQuietly(sock)
                    break
                }
                try {
                    val msgId = UUID.randomUUID().toString()
                    pendingPings[msgId] = SystemClock.elapsedRealtimeNanos()
                    sendControlMessage(
                        sock,
                        ControlMessage(
                            type = ControlMessageType.PING,
                            messageId = msgId,
                            sessionId = sid
                        )
                    )
                    lastHeartbeatSentMs = SystemClock.elapsedRealtime()
                    heartbeatsSent.incrementAndGet()
                } catch (e: Exception) {
                    heartbeatStopReason = "SEND_FAILED(${e.javaClass.simpleName}: ${e.message})"
                    AppLog.warn("Heartbeat", "心跳发送失败: $heartbeatStopReason")
                    closeQuietly(sock)
                    break
                }
            }
            if (heartbeatStopReason.isBlank()) {
                heartbeatStopReason = "LOOP_ENDED(genChanged=${connectionGeneration.get() != gen}, closed=${sock.isClosed})"
            }
            AppLog.info("Heartbeat", "心跳任务结束: reason=$heartbeatStopReason")
        }
    }

    private fun <T : Throwable> hasCauseOfType(throwable: Throwable?, target: Class<T>): Boolean {
        var cur = throwable
        var depth = 0
        while (cur != null && depth < 10) {
            if (target.isInstance(cur)) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun scheduleReconnectIfAllowed(gen: Long, reason: String) {
        closeSocketsOnly()
        if (!reconnectPolicy.shouldReconnect()) {
            state = ConnectionState.DISCONNECTED
            emitSnapshot()
            return
        }
        val delayMs = reconnectPolicy.nextDelayMs()
        abnormalDisconnectCount.incrementAndGet()
        state = ConnectionState.RECONNECTING
        lastError = "$reason（${delayMs / 1000.0}s 后自动重连，第 ${reconnectPolicy.currentAttempt()} 次）"
        AppLog.info("Reconnect", lastError!!)
        emitSnapshot()

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (connectionGeneration.get() != gen || !reconnectPolicy.shouldReconnect()) return@launch
            autoReconnectCount.incrementAndGet()
            // 若连续多次连接旧 IP 失败，尝试通过 UDP 重新发现已配对手机的新 IP
            if (reconnectPolicy.currentAttempt() % 3 == 0) {
                val rediscoveredIp = quickRediscoverPairedIp(serverDeviceId)
                if (rediscoveredIp != null && rediscoveredIp != targetHost) {
                    AppLog.info("Reconnect", "检测到已配对手机 IP 变更: $targetHost -> $rediscoveredIp")
                    targetHost = rediscoveredIp
                }
            }
            val nextGen = connectionGeneration.incrementAndGet()
            connectJob = scope.launch {
                runConnectAndReadLoop(nextGen, targetHost, targetControlPort, null, serverDeviceId)
            }
        }
    }

    private fun quickRediscoverPairedIp(expectedDeviceId: String?): String? {
        if (expectedDeviceId.isNullOrBlank()) return null
        val netSnap = HeadunitNetworkHelper.inspect(appContext)
        var udp: DatagramSocket? = null
        return try {
            udp = DatagramSocket().apply {
                broadcast = true
                soTimeout = 400
            }
            val probe = DiscoveryProtocol.buildProbeRequest(getHeadunitDisplayName())
            for (bcast in netSnap.broadcastAddresses) {
                try { udp.send(DatagramPacket(probe, probe.size, bcast, ProtocolConfig.DEFAULT_DISCOVERY_PORT)) } catch (_: Exception) {}
            }
            val buf = ByteArray(DiscoveryProtocol.MAX_PACKET_BYTES)
            val end = SystemClock.elapsedRealtime() + 1_000L
            while (SystemClock.elapsedRealtime() < end) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    udp.receive(p)
                    val dev = DiscoveryProtocol.parseProbeResponse(p.data, p.length, p.address.hostAddress ?: "")
                    if (dev != null && dev.deviceId == expectedDeviceId) {
                        return dev.hostAddress
                    }
                } catch (_: SocketTimeoutException) {
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { udp?.close() } catch (_: Exception) { }
        }
    }

    /**
     * 手机发送 -> 车机接收：以车机实际收到的字节与耗时作为真实吞吐量指标。
     */
    private fun runHeadunitReceiveSpeedTest(
        ds: SSLSocket,
        ctrlSock: SSLSocket,
        sid: String,
        targetMbps: Double,
        durationSec: Int
    ) {
        val reusableBuf = ByteArray(ProtocolConfig.MAX_DATA_PAYLOAD_BYTES)
        val perSecondMbps = mutableListOf<Double>()
        var startNs = 0L
        var winStartNs = 0L
        var winBytes = 0L
        var peakMbps = 0.0
        var totalBytes = 0L
        var expectedSeq = 1
        var seqAnomalies = 0
        var crcErrors = 0
        var senderMbps = 0.0
        var completed = false

        ds.soTimeout = 10_000
        val input = ds.inputStream
        while (!speedTestStopFlag.get() && !ds.isClosed) {
            val frame = DataFrameCodec.readFrame(input, reusableBuf)
            if (frame.frameType == DataFrameType.SPEED_TEST_END) {
                val metaStr = String(frame.payload, 0, frame.payloadLength, Charsets.UTF_8)
                val meta = try { JSONObject(metaStr) } catch (_: Exception) { JSONObject() }
                senderMbps = meta.optDouble("actualSendMbps", 0.0)
                completed = meta.optBoolean("completed", true)
                break
            }
            if (frame.frameType == DataFrameType.SPEED_TEST_DATA) {
                val nowNs = SystemClock.elapsedRealtimeNanos()
                if (startNs == 0L) {
                    startNs = nowNs
                    winStartNs = nowNs
                }
                if (frame.sequence != expectedSeq) seqAnomalies++
                expectedSeq = frame.sequence + 1
                if (!frame.verifyCrc32()) crcErrors++

                totalBytes += frame.payloadLength
                winBytes += frame.payloadLength
                bytesReceived.addAndGet((frame.payloadLength + DataFrameCodec.HEADER_BYTES).toLong())

                val winMs = (nowNs - winStartNs) / 1_000_000L
                if (winMs >= 1_000L) {
                    val mbps = ThroughputCalculator.bytesToMbps(winBytes, winMs)
                    if (mbps > peakMbps) peakMbps = mbps
                    if (perSecondMbps.size < 360) perSecondMbps.add(mbps)
                    currentRecvMbps = mbps
                    winStartNs = nowNs
                    winBytes = 0L
                    emitSnapshot()
                }
            }
        }

        val durationMs = if (startNs > 0L) ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L) else 0L
        val avgMbps = ThroughputCalculator.bytesToMbps(totalBytes, durationMs)
        if (avgMbps > peakMbps) peakMbps = avgMbps
        val minSecMbps = perSecondMbps.minOrNull() ?: avgMbps

        val netSnap = HeadunitNetworkHelper.inspect(appContext)
        val rttSnap = lastRttSummary
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = memInfo.totalPss / 1024.0
        val hbTimeouts = heartbeatTimeoutsDuringSpeedTest.get()
        val p03Eval = WifiBandUtils.evaluateForP03(
            avgReceiveMbps = avgMbps,
            minSecondMbps = minSecMbps,
            avgRttMs = rttSnap?.avgMs ?: lastRttMs,
            p95RttMs = rttSnap?.p95Ms ?: lastRttMs,
            heartbeatTimeouts = hbTimeouts,
            crcErrors = crcErrors
        )

        val result = ThroughputResult(
            direction = "MOBILE_TO_HEADUNIT",
            targetMbps = targetMbps,
            actualSendMbps = senderMbps,
            actualReceiveMbps = avgMbps,
            avgMbps = avgMbps,
            peakMbps = peakMbps,
            receivedBytes = totalBytes,
            sequenceAnomalies = seqAnomalies,
            crcErrors = crcErrors,
            durationMs = durationMs,
            completed = completed && !speedTestStopFlag.get(),
            controlHeartbeatTimeoutsDuringTest = hbTimeouts,
            note = "目标时长 ${durationSec}s",
            collectedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
            wifiBand = netSnap.currentBand,
            wifiFreqMhz = netSnap.currentFreqMhz,
            wifiChannel = netSnap.currentChannel,
            wifiRssiDbm = netSnap.currentRssiDbm,
            perSecondMbps = perSecondMbps,
            rttAvgMs = rttSnap?.avgMs ?: lastRttMs,
            rttP95Ms = rttSnap?.p95Ms ?: lastRttMs,
            rttMaxMs = rttSnap?.maxMs ?: lastRttMs,
            abnormalDisconnects = abnormalDisconnectCount.get(),
            autoReconnects = autoReconnectCount.get(),
            processPssMb = pssMb,
            p03Assessment = p03Eval
        )
        lastSpeedTestResult = result
        appendPerfHistory(result)
        try {
            sendControlMessage(
                ctrlSock,
                ControlMessage(
                    type = ControlMessageType.SPEED_TEST_RESULT,
                    sessionId = sid,
                    data = throughputResultToJson(result)
                )
            )
        } catch (_: Exception) {
        }
        AppLog.info(
            "SpeedTest",
            "车机接收吞吐测试完成: 实测=${String.format("%.2f", avgMbps)}Mbps, 峰值=${String.format("%.2f", peakMbps)}Mbps, 序列异常=$seqAnomalies, CRC错误=$crcErrors, 心跳超时=${result.controlHeartbeatTimeoutsDuringTest}"
        )
        emitSnapshot()
    }

    /**
     * 车机发送 -> 手机接收：复用 16KiB 缓冲区发送，最终由手机端返回接收侧实际吞吐结果。
     */
    private suspend fun runHeadunitSendSpeedTest(ds: SSLSocket, targetMbps: Double, durationSec: Int) {
        val chunk = ByteArray(ProtocolConfig.SPEED_TEST_CHUNK_BYTES) { idx -> (idx * 17 + 3).toByte() }
        val chunkCrc = DataFrameCodec.computeCrc32(chunk)
        val out = ds.outputStream
        val startNs = SystemClock.elapsedRealtimeNanos()
        val endNs = startNs + durationSec * 1_000_000_000L
        val targetBytesPerSec = (targetMbps * 1_000_000.0) / 8.0
        var winStartNs = startNs
        var winBytes = 0L
        var seq = 1
        var totalSent = 0L

        while (!speedTestStopFlag.get() && SystemClock.elapsedRealtimeNanos() < endNs && !ds.isClosed) {
            DataFrameCodec.writeFrame(
                output = out,
                frameType = DataFrameType.SPEED_TEST_DATA,
                sequence = seq++,
                timestampNs = SystemClock.elapsedRealtimeNanos(),
                payload = chunk,
                payloadLength = chunk.size,
                precomputedCrc32 = chunkCrc
            )
            totalSent += chunk.size
            winBytes += chunk.size
            bytesSent.addAndGet((chunk.size + DataFrameCodec.HEADER_BYTES).toLong())

            val nowNs = SystemClock.elapsedRealtimeNanos()
            val winMs = (nowNs - winStartNs) / 1_000_000L
            if (winMs >= 1_000L) {
                currentSendMbps = ThroughputCalculator.bytesToMbps(winBytes, winMs)
                winStartNs = nowNs
                winBytes = 0L
                emitSnapshot()
            }

            val expectedNs = ((totalSent / targetBytesPerSec) * 1_000_000_000.0).toLong()
            val sleepMs = (expectedNs - (nowNs - startNs)) / 1_000_000L
            if (sleepMs >= 2L) {
                delay(sleepMs.coerceAtMost(50L))
            }
        }

        val elapsedMs = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L)
        val actualSendMbps = ThroughputCalculator.bytesToMbps(totalSent, elapsedMs)
        val meta = JSONObject().apply {
            put("actualSendMbps", actualSendMbps)
            put("sentBytes", totalSent)
            put("completed", !speedTestStopFlag.get())
        }.toString().toByteArray(Charsets.UTF_8)
        DataFrameCodec.writeFrame(out, DataFrameType.SPEED_TEST_END, seq, SystemClock.elapsedRealtimeNanos(), meta)
        AppLog.info("SpeedTest", "车机端反向发送结束: 实际发送=${String.format("%.2f", actualSendMbps)}Mbps，等待手机端接收侧统计")
    }

    /**
     * 打开绑定到局域网 Network（如 Wi-Fi）的 TLS Socket，避免误走移动数据或 VPN，并输出完整阶段日志。
     */
    private fun openTlsSocket(
        connId: String,
        host: String,
        port: Int,
        trustManager: TrustManager,
        onStage: (String) -> Unit = {}
    ): SSLSocket {
        onStage(ConnStage.TCP_CONNECT_START)
        AppLog.info("Net", "[$connId] ${ConnStage.TCP_CONNECT_START} | target=$host:$port")
        val rawSocket = Socket()
        val lanNet = HeadunitNetworkHelper.inspect(appContext).preferredLanNetwork
        if (lanNet != null) {
            try {
                lanNet.bindSocket(rawSocket)
            } catch (e: Exception) {
                AppLog.warn("Net", "[$connId] 绑定局域网 Network 失败，回退默认路由: ${e.message}")
            }
        }
        rawSocket.connect(InetSocketAddress(host, port), ProtocolConfig.TCP_CONNECT_TIMEOUT_MS.toInt())
        rawSocket.tcpNoDelay = true
        rawSocket.soTimeout = ProtocolConfig.TCP_CONNECT_TIMEOUT_MS.toInt() + 3_000
        onStage(ConnStage.TCP_CONNECT_SUCCESS)
        AppLog.info("Net", "[$connId] ${ConnStage.TCP_CONNECT_SUCCESS} | local=${rawSocket.localAddress?.hostAddress}:${rawSocket.localPort} -> $host:$port")

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        val sslSocket = (sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        }

        onStage(ConnStage.TLS_HANDSHAKE_START)
        val hsStartMs = SystemClock.elapsedRealtime()
        AppLog.info(
            "TLS",
            "[$connId] ${ConnStage.TLS_HANDSHAKE_START} | role=headunit-client->mobile-server | target=$host:$port | enabledProtocols=${sslSocket.enabledProtocols.joinToString(",")}"
        )
        try {
            sslSocket.startHandshake()
        } catch (e: Exception) {
            onStage(ConnStage.TLS_HANDSHAKE_FAILED)
            val detail = TlsDiagnostics.formatExceptionDetail(
                connId = connId,
                stage = ConnStage.TLS_HANDSHAKE_FAILED,
                closeInfo = "TLS握手失败(headunit-client, target=$host:$port)",
                throwable = e
            )
            AppLog.error("TLS", detail, e)
            closeQuietly(sslSocket)
            throw e
        }
        val hsElapsed = SystemClock.elapsedRealtime() - hsStartMs
        onStage(ConnStage.TLS_HANDSHAKE_SUCCESS)
        AppLog.info(
            "TLS",
            TlsDiagnostics.formatTlsSuccess(
                connId = connId,
                localRole = "headunit-client",
                remoteRole = "mobile-server($host:$port)",
                socket = sslSocket,
                handshakeElapsedMs = hsElapsed
            )
        )
        return sslSocket
    }

    private fun sendControlMessage(socket: SSLSocket, msg: ControlMessage) {
        synchronized(writeLock) {
            ControlFrameCodec.writeMessage(socket.outputStream, msg)
            bytesSent.addAndGet(msg.toJsonString().length.toLong() + 4L)
        }
    }

    private fun closeSocketsOnly() {
        stopVideoReceivingOnly(null)
        closeQuietly(dataSocket)
        closeQuietly(controlSocket)
        dataSocket = null
        controlSocket = null
        sessionId = null
        dataChannelToken = null
        pendingPings.clear()
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private fun emitSnapshot() {
        val paired = serverDeviceId?.let { securityStore.findByDeviceId(it) != null }
            ?: securityStore.listTrustedMobiles().isNotEmpty()
        onStateChanged(
            ClientSnapshot(
                state = state,
                targetHost = targetHost,
                targetControlPort = targetControlPort,
                targetDataPort = targetDataPort,
                serverDeviceId = serverDeviceId,
                serverDeviceName = serverDeviceName,
                paired = paired,
                connectedSinceElapsedMs = connectedSinceElapsedMs,
                connectedSinceWallMs = connectedSinceWallMs,
                lastHeartbeatMs = lastHeartbeatMs,
                lastHeartbeatSentMs = lastHeartbeatSentMs,
                heartbeatsSent = heartbeatsSent.get(),
                heartbeatsReceived = heartbeatsReceived.get(),
                heartbeatTimeouts = heartbeatTimeoutsTotal.get(),
                heartbeatStopReason = heartbeatStopReason,
                abnormalDisconnects = abnormalDisconnectCount.get(),
                autoReconnects = autoReconnectCount.get(),
                tlsAuthErrorCount = tlsAuthErrorCount.get(),
                lastDisconnectReason = lastDisconnectReason,
                lastRttMs = lastRttMs,
                bytesSent = bytesSent.get(),
                bytesReceived = bytesReceived.get(),
                currentSendMbps = currentSendMbps,
                currentRecvMbps = currentRecvMbps,
                discoveredDevices = discoveredDevices,
                discoveryHint = discoveryHint,
                lastRttSummary = lastRttSummary,
                lastSpeedTestResult = lastSpeedTestResult,
                speedTestRunning = speedTestRunning,
                rttTestRunning = rttTestRunning,
                videoState = videoState,
                videoConfig = videoConfig,
                videoStats = videoStats,
                videoNotice = videoNotice,
                lastError = lastError
            )
        )
    }

    companion object {
        fun throughputResultToJson(r: ThroughputResult): JSONObject = JSONObject().apply {
            put("direction", r.direction)
            put("targetMbps", r.targetMbps)
            put("actualSendMbps", r.actualSendMbps)
            put("actualReceiveMbps", r.actualReceiveMbps)
            put("avgMbps", r.avgMbps)
            put("peakMbps", r.peakMbps)
            put("receivedBytes", r.receivedBytes)
            put("sequenceAnomalies", r.sequenceAnomalies)
            put("crcErrors", r.crcErrors)
            put("durationMs", r.durationMs)
            put("completed", r.completed)
            put("controlHeartbeatTimeoutsDuringTest", r.controlHeartbeatTimeoutsDuringTest)
            put("note", r.note)
            put("collectedAt", r.collectedAt)
            put("wifiBand", r.wifiBand)
            put("wifiFreqMhz", r.wifiFreqMhz)
            put("wifiChannel", r.wifiChannel ?: JSONObject.NULL)
            put("wifiRssiDbm", r.wifiRssiDbm ?: JSONObject.NULL)
            put("perSecondMbps", JSONArray(r.perSecondMbps))
            put("rttAvgMs", r.rttAvgMs)
            put("rttP95Ms", r.rttP95Ms)
            put("rttMaxMs", r.rttMaxMs)
            put("abnormalDisconnects", r.abnormalDisconnects)
            put("autoReconnects", r.autoReconnects)
            put("processPssMb", r.processPssMb)
            put("p03Assessment", r.p03Assessment)
        }

        fun parseThroughputResult(obj: JSONObject): ThroughputResult {
            val perSec = mutableListOf<Double>()
            obj.optJSONArray("perSecondMbps")?.let { arr ->
                for (i in 0 until arr.length()) perSec.add(arr.optDouble(i, 0.0))
            }
            return ThroughputResult(
                direction = obj.optString("direction", "HEADUNIT_TO_MOBILE"),
                targetMbps = obj.optDouble("targetMbps", 0.0),
                actualSendMbps = obj.optDouble("actualSendMbps", 0.0),
                actualReceiveMbps = obj.optDouble("actualReceiveMbps", 0.0),
                avgMbps = obj.optDouble("avgMbps", 0.0),
                peakMbps = obj.optDouble("peakMbps", 0.0),
                receivedBytes = obj.optLong("receivedBytes", 0L),
                sequenceAnomalies = obj.optInt("sequenceAnomalies", 0),
                crcErrors = obj.optInt("crcErrors", 0),
                durationMs = obj.optLong("durationMs", 0L),
                completed = obj.optBoolean("completed", false),
                controlHeartbeatTimeoutsDuringTest = obj.optInt("controlHeartbeatTimeoutsDuringTest", 0),
                note = obj.optString("note", ""),
                collectedAt = obj.optString("collectedAt", ""),
                wifiBand = obj.optString("wifiBand", "未知"),
                wifiFreqMhz = obj.optInt("wifiFreqMhz", 0),
                wifiChannel = if (obj.has("wifiChannel") && !obj.isNull("wifiChannel")) obj.optInt("wifiChannel") else null,
                wifiRssiDbm = if (obj.has("wifiRssiDbm") && !obj.isNull("wifiRssiDbm")) obj.optInt("wifiRssiDbm") else null,
                perSecondMbps = perSec,
                rttAvgMs = obj.optDouble("rttAvgMs", 0.0),
                rttP95Ms = obj.optDouble("rttP95Ms", 0.0),
                rttMaxMs = obj.optDouble("rttMaxMs", 0.0),
                abnormalDisconnects = obj.optInt("abnormalDisconnects", 0),
                autoReconnects = obj.optInt("autoReconnects", 0),
                processPssMb = obj.optDouble("processPssMb", 0.0),
                p03Assessment = obj.optString("p03Assessment", "")
            )
        }
    }
}
