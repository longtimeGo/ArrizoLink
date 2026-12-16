package com.arrizolink.mobile

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.arrizolink.protocol.BoundedVideoFrameQueue
import com.arrizolink.protocol.ConnStage
import com.arrizolink.protocol.ConnectionState
import com.arrizolink.protocol.ControlFrameCodec
import com.arrizolink.protocol.ControlMessage
import com.arrizolink.protocol.ControlMessageType
import com.arrizolink.protocol.DataFrameCodec
import com.arrizolink.protocol.DataFrameType
import com.arrizolink.protocol.DiscoveryProtocol
import com.arrizolink.protocol.IncompatibleProtocolVersionException
import com.arrizolink.protocol.PairingGate
import com.arrizolink.protocol.PairingSecurity
import com.arrizolink.protocol.ProtocolConfig
import com.arrizolink.protocol.ProtocolException
import com.arrizolink.protocol.RttStats
import com.arrizolink.protocol.RttSummary
import com.arrizolink.protocol.ThroughputCalculator
import com.arrizolink.protocol.ThroughputResult
import com.arrizolink.protocol.TlsDiagnostics
import com.arrizolink.protocol.VideoFramePacket
import com.arrizolink.protocol.VideoStreamConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class PendingPairingRequest(
    val deviceId: String,
    val deviceName: String,
    val remoteIp: String,
    val certFingerprintShort: String
)

data class ServerSnapshot(
    val running: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val controlPort: Int = ProtocolConfig.DEFAULT_CONTROL_PORT,
    val dataPort: Int = ProtocolConfig.DEFAULT_DATA_PORT,
    val discoveryPort: Int = ProtocolConfig.DEFAULT_DISCOVERY_PORT,
    val certFingerprintShort: String = "",
    val activePairingCode: String? = null,
    val pairingCodeTtlSec: Long = 0L,
    val connectedDeviceId: String? = null,
    val connectedDeviceName: String? = null,
    val connectedRemoteIp: String? = null,
    val connectedSinceElapsedMs: Long = 0L,
    val connectedSinceWallMs: Long = 0L,
    val lastHeartbeatMs: Long = 0L,
    val lastHeartbeatSentMs: Long = 0L,
    val heartbeatsSent: Long = 0L,
    val heartbeatsReceived: Long = 0L,
    val heartbeatTimeouts: Long = 0L,
    val tlsAuthErrorCount: Long = 0L,
    val lastDisconnectReason: String = "",
    val lastRttMs: Double = 0.0,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val pendingPairing: PendingPairingRequest? = null,
    val lastSpeedTestResult: ThroughputResult? = null,
    val lastRttSummary: RttSummary? = null,
    val lastError: String? = null
)

/**
 * 手机端双通道 TLS 通信服务端（控制通道 18686 + 数据通道 18687 + UDP 发现 18688）。
 * 初期仅允许一台车机建立有效控制会话，防止多车机同时连接产生状态冲突。
 */
class MobileCommServer(
    context: Context,
    private val securityStore: MobileSecurityStore,
    private val onStateChanged: (ServerSnapshot) -> Unit
) {
    private val appContext = context.applicationContext
    private val pairingGate = PairingGate()
    private val rttStats = RttStats()

    private val running = AtomicBoolean(false)
    private val speedTestStopFlag = AtomicBoolean(false)
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val heartbeatsSent = AtomicLong(0L)
    private val heartbeatsReceived = AtomicLong(0L)
    private val heartbeatTimeouts = AtomicLong(0L)
    private val tlsAuthErrorCount = AtomicLong(0L)
    private val intentionalClose = AtomicBoolean(false)
    @Volatile
    private var intentionalCloseReason: String = ""
    @Volatile
    private var lastDisconnectReason: String = ""
    @Volatile
    private var connectedSinceWallMs: Long = 0L
    @Volatile
    private var lastHeartbeatSentMs: Long = 0L

    private var scope: CoroutineScope? = null
    private var controlServerSocket: SSLServerSocket? = null
    private var dataServerSocket: SSLServerSocket? = null
    private var discoverySocket: DatagramSocket? = null

    @Volatile
    private var sslContext: SSLContext? = null
    @Volatile
    private var serverCertSha256Hex: String = ""

    @Volatile
    private var activeControlSocket: SSLSocket? = null
    @Volatile
    private var activeSessionId: String? = null
    @Volatile
    private var activeDataToken: String? = null
    @Volatile
    private var activeDeviceId: String? = null
    @Volatile
    private var activeDeviceName: String? = null
    @Volatile
    private var activeRemoteIp: String? = null
    @Volatile
    private var connectedSinceElapsedMs: Long = 0L
    @Volatile
    private var lastHeartbeatMs: Long = 0L
    @Volatile
    private var lastRttMs: Double = 0.0

    @Volatile
    private var activeDataSocket: SSLSocket? = null
    @Volatile
    private var activeVideoSocket: SSLSocket? = null
    @Volatile
    private var videoSenderJob: Job? = null
    private val videoStreamIdGen = AtomicInteger(0)
    private val videoStreamingActive = AtomicBoolean(false)
    private val videoQueue = BoundedVideoFrameQueue()
    @Volatile
    private var activeVideoStreamId: Int = 0
    @Volatile
    private var activeVideoConfig: VideoStreamConfig? = null
    @Volatile
    var onKeyFrameRequested: (() -> Unit)? = null
    @Volatile
    var onRemoteVideoStopRequested: ((String) -> Unit)? = null
    @Volatile
    private var speedTestJob: Job? = null
    @Volatile
    private var rttTestJob: Job? = null
    @Volatile
    private var pendingPairingDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var pendingPairingRequest: PendingPairingRequest? = null

    @Volatile
    private var controlPort = ProtocolConfig.DEFAULT_CONTROL_PORT
    @Volatile
    private var dataPort = ProtocolConfig.DEFAULT_DATA_PORT
    @Volatile
    private var discoveryPort = ProtocolConfig.DEFAULT_DISCOVERY_PORT
    @Volatile
    private var currentState = ConnectionState.DISCONNECTED
    @Volatile
    private var lastError: String? = null
    @Volatile
    private var lastSpeedResult: ThroughputResult? = null
    @Volatile
    private var lastRttSummary: RttSummary? = null

    private val writeLock = Any()
    private val pendingPings = ConcurrentHashMap<String, Long>()

    fun isRunning(): Boolean = running.get()

    fun getDeviceDisplayName(): String {
        val prefs = appContext.getSharedPreferences("arrizolink_mobile_prefs", Context.MODE_PRIVATE)
        val fallback = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return prefs.getString("device_name", fallback)?.ifBlank { fallback } ?: fallback
    }

    @Synchronized
    fun start(
        ctrlPort: Int = ProtocolConfig.DEFAULT_CONTROL_PORT,
        dtPort: Int = ProtocolConfig.DEFAULT_DATA_PORT,
        discPort: Int = ProtocolConfig.DEFAULT_DISCOVERY_PORT
    ): Boolean {
        if (running.get()) {
            AppLog.warn("Server", "通信服务已在运行中，忽略重复启动")
            return true
        }
        controlPort = ctrlPort
        dataPort = dtPort
        discoveryPort = discPort
        lastError = null
        bytesSent.set(0L)
        bytesReceived.set(0L)

        try {
            val (ctx, fpHex) = securityStore.ensureTlsIdentity()
            sslContext = ctx
            serverCertSha256Hex = fpHex

            val ctrlSrv = (ctx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                bind(InetSocketAddress(controlPort))
            }
            val dataSrv = (ctx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                bind(InetSocketAddress(dataPort))
            }
            val udpSock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(discoveryPort))
            }

            controlServerSocket = ctrlSrv
            dataServerSocket = dataSrv
            discoverySocket = udpSock
            running.set(true)

            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = newScope

            newScope.launch { runDiscoveryLoop(udpSock) }
            newScope.launch { runControlAcceptLoop(ctrlSrv) }
            newScope.launch { runDataAcceptLoop(dataSrv) }
            newScope.launch { runHeartbeatMonitorLoop() }

            AppLog.info(
                "Server",
                "手机端 TLS 通信服务已启动: 控制=$controlPort, 数据=$dataPort, UDP发现=$discoveryPort, 指纹=${PairingSecurity.shortFingerprint(fpHex)}"
            )
            emitSnapshot()
            return true
        } catch (e: Exception) {
            lastError = "启动服务失败: ${e.message}"
            AppLog.error("Server", "启动通信服务失败", e)
            stop()
            return false
        }
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        speedTestStopFlag.set(true)
        speedTestJob?.cancel()
        speedTestJob = null
        rttTestJob?.cancel()
        rttTestJob = null

        pendingPairingDeferred?.complete(false)
        pendingPairingDeferred = null
        pendingPairingRequest = null

        closeActiveSession("服务端主动停止")
        closeQuietly(controlServerSocket)
        closeQuietly(dataServerSocket)
        closeQuietly(discoverySocket)
        controlServerSocket = null
        dataServerSocket = null
        discoverySocket = null

        scope?.cancel()
        scope = null
        currentState = ConnectionState.DISCONNECTED

        if (wasRunning) {
            AppLog.info("Server", "手机端通信服务已停止，全部 Socket 与协程已释放")
        }
        emitSnapshot()
    }

    fun issuePairingCode(): String {
        val code = pairingGate.issueNewCode()
        // 严禁在日志中输出配对码明文
        AppLog.info("Pairing", "已生成新的短时配对码（有效期 ${ProtocolConfig.PAIRING_CODE_TTL_MS / 1000}s）")
        emitSnapshot()
        return code
    }

    fun respondToPendingPairing(approve: Boolean) {
        val req = pendingPairingRequest
        val deferred = pendingPairingDeferred
        pendingPairingRequest = null
        pendingPairingDeferred = null
        if (req != null && deferred != null) {
            AppLog.info("Pairing", "用户${if (approve) "同意" else "拒绝"}车机 ${req.deviceName} 的配对请求")
            deferred.complete(approve)
            emitSnapshot()
        }
    }

    fun disconnectCurrentClient() {
        val sock = activeControlSocket
        val sid = activeSessionId
        if (sock != null && sid != null) {
            scope?.launch {
                try {
                    sendControlMessage(
                        sock,
                        ControlMessage(
                            type = ControlMessageType.DISCONNECT,
                            sessionId = sid,
                            data = JSONObject().put("reason", "手机端主动断开")
                        )
                    )
                } catch (_: Exception) {
                } finally {
                    closeActiveSession("手机端主动断开")
                }
            }
        } else {
            closeActiveSession("手机端主动断开")
        }
    }

    fun revokeTrustedDevice(deviceId: String) {
        securityStore.removeTrustedDevice(deviceId)
        AppLog.info("Security", "已删除可信车机记录: $deviceId")
        if (activeDeviceId == deviceId) {
            disconnectCurrentClient()
        }
        emitSnapshot()
    }

    fun sendTestMessage(text: String) {
        val sock = activeControlSocket ?: return
        val sid = activeSessionId ?: return
        scope?.launch {
            try {
                sendControlMessage(
                    sock,
                    ControlMessage(
                        type = ControlMessageType.TEST_MESSAGE,
                        sessionId = sid,
                        data = JSONObject().put("text", text)
                    )
                )
                AppLog.info("Control", "已向车机发送测试消息 (${text.length} 字符)")
            } catch (e: Exception) {
                AppLog.error("Control", "发送测试消息失败", e)
            }
        }
    }

    fun startRttTest(count: Int) {
        val sock = activeControlSocket
        val sid = activeSessionId
        if (sock == null || sid == null) {
            AppLog.warn("RttTest", "当前无已认证连接，无法执行 RTT 测试")
            return
        }
        rttTestJob?.cancel()
        rttStats.reset()
        rttTestJob = scope?.launch {
            AppLog.info("RttTest", "开始手机->车机 RTT 测试: 目标次数=$count")
            var sent = 0
            while (isActive && activeSessionId == sid && (count <= 0 || sent < count)) {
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
                    AppLog.error("RttTest", "发送 PING 失败", e)
                    break
                }
                sent++
                delay(120L)
                // 等待最多 1.5s 检查该条探针是否超时
                var waited = 0L
                while (pendingPings.containsKey(msgId) && waited < 1500L && isActive) {
                    delay(20L)
                    waited += 20L
                }
                if (pendingPings.remove(msgId) != null) {
                    rttStats.recordTimeout()
                }
                lastRttSummary = rttStats.snapshot()
                emitSnapshot()
            }
            lastRttSummary = rttStats.snapshot()
            AppLog.info("RttTest", "RTT 测试结束: 成功=${lastRttSummary?.successCount}/${lastRttSummary?.totalSent}, 平均=${String.format("%.1f", lastRttSummary?.avgMs ?: 0.0)}ms")
            emitSnapshot()
        }
    }

    fun stopRttTest() {
        rttTestJob?.cancel()
        rttTestJob = null
    }

    fun stopSpeedTest() {
        speedTestStopFlag.set(true)
        speedTestJob?.cancel()
        speedTestJob = null
        val sock = activeControlSocket
        val sid = activeSessionId
        if (sock != null && sid != null) {
            scope?.launch {
                try {
                    sendControlMessage(sock, ControlMessage(type = ControlMessageType.SPEED_TEST_STOP, sessionId = sid))
                } catch (_: Exception) {
                }
            }
        }
    }

    // ==================== P03 实时视频投屏会话与发送队列 ====================

    fun isClientConnected(): Boolean =
        currentState == ConnectionState.CONNECTED && activeControlSocket != null && activeSessionId != null

    fun beginVideoSession(): Int {
        // 停止可能正在进行的吞吐测试，避免与视频数据流争抢 18687 带宽
        if (speedTestJob?.isActive == true) {
            stopSpeedTest()
        }
        val nextId = (videoStreamIdGen.incrementAndGet() and 0x7FFF).let { if (it == 0) 1 else it }
        activeVideoStreamId = nextId
        activeVideoConfig = null
        videoQueue.clear()
        videoStreamingActive.set(true)

        sendControlAsync(
            ControlMessageType.VIDEO_START,
            JSONObject().apply {
                put("streamId", nextId)
                put("dataPort", dataPort)
                put("codec", "video/avc")
                put("format", "annexb")
            }
        )
        AppLog.info("Video", "已发起视频投屏会话 VIDEO_START: streamId=$nextId, dataPort=$dataPort")
        return nextId
    }

    fun endVideoSession() {
        videoStreamingActive.set(false)
        activeVideoStreamId = 0
        activeVideoConfig = null
        videoSenderJob?.cancel()
        videoSenderJob = null
        closeQuietly(activeVideoSocket)
        activeVideoSocket = null
        videoQueue.clear()
    }

    fun notifyVideoConfig(cfg: VideoStreamConfig) {
        activeVideoConfig = cfg
        sendControlAsync(ControlMessageType.VIDEO_CONFIG, cfg.toJson())
        AppLog.info(
            "Video",
            "已通知车机视频配置 VIDEO_CONFIG: streamId=${cfg.streamId}, ${cfg.width}x${cfg.height}@${cfg.fps}fps, ${cfg.bitrateBps / 1000}kbps"
        )
    }

    fun notifyVideoPaused(reason: String) {
        sendControlAsync(
            ControlMessageType.VIDEO_PAUSE,
            JSONObject().apply {
                put("streamId", activeVideoStreamId)
                put("reason", reason)
            }
        )
    }

    fun notifyVideoResumed() {
        sendControlAsync(
            ControlMessageType.VIDEO_RESUME,
            JSONObject().apply {
                put("streamId", activeVideoStreamId)
            }
        )
    }

    fun notifyVideoStopped(reason: String) {
        val sid = activeVideoStreamId
        sendControlAsync(
            ControlMessageType.VIDEO_STOP,
            JSONObject().apply {
                put("streamId", sid)
                put("reason", reason)
            }
        )
    }

    fun notifyVideoError(err: String) {
        val sid = activeVideoStreamId
        sendControlAsync(
            ControlMessageType.VIDEO_ERROR,
            JSONObject().apply {
                put("streamId", sid)
                put("reason", err)
            }
        )
    }

    fun enqueueVideoFrame(packet: VideoFramePacket) {
        if (!videoStreamingActive.get() || packet.streamId != activeVideoStreamId) return
        val droppedDueToCongestion = videoQueue.offer(packet)
        if (droppedDueToCongestion) {
            // 队列拥塞丢弃旧帧后，主动请求编码器尽快生成 IDR 关键帧，防止车机持续花屏
            onKeyFrameRequested?.invoke()
        }
    }

    fun videoQueueDepth(): Int = videoQueue.size()

    fun videoDroppedFrames(): Long = videoQueue.totalDropped()

    private fun sendControlAsync(type: ControlMessageType, data: JSONObject) {
        val sock = activeControlSocket ?: return
        val sid = activeSessionId ?: return
        scope?.launch {
            try {
                sendControlMessage(sock, ControlMessage(type = type, sessionId = sid, data = data))
            } catch (e: Exception) {
                AppLog.warn("Video", "发送视频控制消息 $type 失败: ${e.message}")
            }
        }
    }

    private fun runDiscoveryLoop(udpSocket: DatagramSocket) {
        val buf = ByteArray(DiscoveryProtocol.MAX_PACKET_BYTES)
        while (running.get() && !udpSocket.isClosed) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                udpSocket.receive(packet)
                if (DiscoveryProtocol.isProbeRequest(packet.data, packet.length)) {
                    val reply = DiscoveryProtocol.buildProbeResponse(
                        deviceId = securityStore.localDeviceId,
                        deviceName = getDeviceDisplayName(),
                        controlPort = controlPort,
                        dataPort = dataPort,
                        certFingerprintShort = PairingSecurity.shortFingerprint(serverCertSha256Hex)
                    )
                    val respPacket = DatagramPacket(reply, reply.size, packet.address, packet.port)
                    udpSocket.send(respPacket)
                    AppLog.info("Discovery", "响应局域网发现探测: ${packet.address.hostAddress}:${packet.port}")
                }
            } catch (e: SocketException) {
                if (running.get()) AppLog.warn("Discovery", "UDP 发现套接字关闭: ${e.message}")
                break
            } catch (e: Exception) {
                if (running.get()) AppLog.warn("Discovery", "UDP 发现处理异常: ${e.message}")
            }
        }
    }

    private fun runControlAcceptLoop(serverSocket: SSLServerSocket) {
        while (running.get() && !serverSocket.isClosed) {
            try {
                val client = serverSocket.accept() as SSLSocket
                client.tcpNoDelay = true
                client.soTimeout = ProtocolConfig.HEARTBEAT_TIMEOUT_MS.toInt() + 2_000
                val connId = TlsDiagnostics.newConnectionId()
                val remoteIp = client.inetAddress?.hostAddress ?: "unknown"
                AppLog.info(
                    "Server",
                    "[$connId] ${ConnStage.TCP_ACCEPT_SUCCESS} | remote=$remoteIp:${client.port} | localPort=$controlPort"
                )

                scope?.launch { handleControlClient(connId, client, remoteIp) }
            } catch (e: SocketException) {
                if (running.get()) AppLog.warn("Server", "控制通道监听结束: ${e.message}")
                break
            } catch (e: Exception) {
                if (running.get()) AppLog.error("Server", "接收控制通道连接异常", e)
            }
        }
    }

    private suspend fun handleControlClient(connId: String, socket: SSLSocket, remoteIp: String) {
        var authenticatedSessionId: String? = null
        var clientDeviceId: String? = null
        var currentStage = ConnStage.TLS_HANDSHAKE_START
        val challenge = PairingSecurity.generateNonce()

        try {
            val hsStartMs = SystemClock.elapsedRealtime()
            AppLog.info(
                "TLS",
                "[$connId] ${ConnStage.TLS_HANDSHAKE_START} | role=mobile-server<-headunit-client | remote=$remoteIp | enabledProtocols=${socket.enabledProtocols.joinToString(",")}"
            )
            try {
                socket.startHandshake()
            } catch (e: Exception) {
                currentStage = ConnStage.TLS_HANDSHAKE_FAILED
                val detail = TlsDiagnostics.formatExceptionDetail(
                    connId = connId,
                    stage = currentStage,
                    closeInfo = "TLS握手阶段中断(mobile-server, remote=$remoteIp)",
                    throwable = e
                )
                AppLog.error("TLS", detail, e)
                throw e
            }
            val hsElapsed = SystemClock.elapsedRealtime() - hsStartMs
            AppLog.info(
                "TLS",
                TlsDiagnostics.formatTlsSuccess(
                    connId = connId,
                    localRole = "mobile-server",
                    remoteRole = "headunit-client($remoteIp)",
                    socket = socket,
                    handshakeElapsedMs = hsElapsed,
                    fallbackCertSha256Hex = serverCertSha256Hex
                )
            )

            currentStage = ConnStage.APPLICATION_HELLO_START
            val input = socket.inputStream
            while (running.get() && !socket.isClosed) {
                val msg = ControlFrameCodec.readMessage(input)
                bytesReceived.addAndGet(msg.toJsonString().length.toLong() + 4L)

                when (msg.type) {
                    ControlMessageType.HELLO -> {
                        currentStage = ConnStage.APPLICATION_HELLO_RECEIVED
                        val devId = msg.data.optString("deviceId", "")
                        val devName = msg.data.optString("deviceName", "车机设备")
                        clientDeviceId = devId
                        val isPaired = devId.isNotBlank() && securityStore.findTrustedDevice(devId) != null
                        AppLog.info("Control", "[$connId] ${ConnStage.APPLICATION_HELLO_RECEIVED} | device=$devName ($remoteIp, paired=$isPaired)")
                        val ackData = JSONObject().apply {
                            put("serverDeviceId", securityStore.localDeviceId)
                            put("serverDeviceName", getDeviceDisplayName())
                            put("dataPort", dataPort)
                            put("challenge", challenge)
                            put("alreadyPaired", isPaired)
                            put("certFingerprintShort", PairingSecurity.shortFingerprint(serverCertSha256Hex))
                        }
                        sendControlMessage(
                            socket,
                            ControlMessage(
                                type = ControlMessageType.HELLO_ACK,
                                messageId = msg.messageId,
                                data = ackData
                            )
                        )
                        currentStage = ConnStage.APPLICATION_HELLO_ACK
                        AppLog.info("Control", "[$connId] ${ConnStage.APPLICATION_HELLO_ACK} | sent to $devName ($remoteIp)")
                    }

                    ControlMessageType.PAIR_REQUEST -> {
                        currentStage = ConnStage.PAIR_REQUEST_RECEIVED
                        AppLog.info("Pairing", "[$connId] ${ConnStage.PAIR_REQUEST_RECEIVED} | remote=$remoteIp")
                        handlePairRequest(connId, socket, msg, remoteIp)
                    }

                    ControlMessageType.AUTH_REQUEST -> {
                        currentStage = ConnStage.AUTHENTICATING
                        val devId = msg.data.optString("deviceId", "")
                        val devName = msg.data.optString("deviceName", "车机设备")
                        val nonce = msg.data.optString("nonce", "")
                        val hmac = msg.data.optString("hmac", "")
                        val trusted = securityStore.findTrustedDevice(devId)

                        if (trusted == null) {
                            tlsAuthErrorCount.incrementAndGet()
                            sendError(socket, msg.messageId, "DEVICE_NOT_TRUSTED", "车机未配对或已被解除信任")
                            AppLog.warn("Auth", "[$connId] 拒绝未配对设备认证请求: $remoteIp")
                            break
                        }
                        if (!PairingSecurity.verifyAuthHmac(trusted.deviceToken, challenge, devId, nonce, hmac)) {
                            tlsAuthErrorCount.incrementAndGet()
                            sendError(socket, msg.messageId, "AUTH_FAILED", "设备身份认证失败")
                            AppLog.warn("Auth", "[$connId] 拒绝凭据校验失败的认证请求: $remoteIp")
                            break
                        }
                        // 初期只允许一台车机建立有效会话
                        val existingId = activeDeviceId
                        if (existingId != null && existingId != devId && activeControlSocket?.isClosed == false) {
                            sendError(socket, msg.messageId, "SESSION_BUSY", "当前已有另一台车机连接，请先断开")
                            AppLog.warn("Auth", "[$connId] 拒绝并发第二台车机连接: $remoteIp")
                            break
                        }
                        if (activeControlSocket != null && activeControlSocket !== socket) {
                            closeActiveSession("同一设备重新连接替换旧会话")
                        }

                        val newSessionId = UUID.randomUUID().toString()
                        val newDataToken = PairingSecurity.generateDeviceToken()
                        intentionalClose.set(false)
                        intentionalCloseReason = ""
                        authenticatedSessionId = newSessionId
                        activeControlSocket = socket
                        activeSessionId = newSessionId
                        activeDataToken = newDataToken
                        activeDeviceId = devId
                        activeDeviceName = devName
                        activeRemoteIp = remoteIp
                        connectedSinceElapsedMs = SystemClock.elapsedRealtime()
                        connectedSinceWallMs = System.currentTimeMillis()
                        lastHeartbeatMs = SystemClock.elapsedRealtime()
                        currentState = ConnectionState.CONNECTED
                        currentStage = ConnStage.CONNECTED
                        lastError = null

                        securityStore.saveTrustedDevice(
                            trusted.copy(
                                deviceName = devName,
                                lastIp = remoteIp,
                                lastConnectedAtMs = System.currentTimeMillis()
                            )
                        )

                        sendControlMessage(
                            socket,
                            ControlMessage(
                                type = ControlMessageType.AUTH_RESPONSE,
                                messageId = msg.messageId,
                                sessionId = newSessionId,
                                data = JSONObject().apply {
                                    put("authenticated", true)
                                    put("sessionId", newSessionId)
                                    put("dataChannelToken", newDataToken)
                                    put("dataPort", dataPort)
                                    put("serverDeviceName", getDeviceDisplayName())
                                }
                            )
                        )
                        AppLog.info("Auth", "[$connId] ${ConnStage.CONNECTED} | 车机身份认证通过，会话已建立: $devName ($remoteIp)")
                        emitSnapshot()
                    }

                    ControlMessageType.PING -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        lastHeartbeatMs = SystemClock.elapsedRealtime()
                        heartbeatsReceived.incrementAndGet()
                        sendControlMessage(
                            socket,
                            ControlMessage(
                                type = ControlMessageType.PONG,
                                messageId = msg.messageId,
                                sessionId = authenticatedSessionId ?: "",
                                data = JSONObject().put("serverTimeMs", System.currentTimeMillis())
                            )
                        )
                        lastHeartbeatSentMs = SystemClock.elapsedRealtime()
                        heartbeatsSent.incrementAndGet()
                        emitSnapshot()
                    }

                    ControlMessageType.PONG -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        lastHeartbeatMs = SystemClock.elapsedRealtime()
                        heartbeatsReceived.incrementAndGet()
                        val sentNs = pendingPings.remove(msg.messageId)
                        if (sentNs != null) {
                            val rttMs = (SystemClock.elapsedRealtimeNanos() - sentNs) / 1_000_000.0
                            lastRttMs = rttMs
                            rttStats.recordSuccess(rttMs)
                            emitSnapshot()
                        }
                    }

                    ControlMessageType.DEVICE_INFO -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val name = msg.data.optString("deviceName", activeDeviceName ?: "车机设备")
                        activeDeviceName = name
                        AppLog.info("Control", "收到车机设备信息: $name (${msg.data.optString("windowSize", "")})")
                        emitSnapshot()
                    }

                    ControlMessageType.TEST_MESSAGE -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val text = msg.data.optString("text", "")
                        AppLog.info("Control", "收到车机测试消息: $text")
                        sendControlMessage(
                            socket,
                            ControlMessage(
                                type = ControlMessageType.TEST_MESSAGE_ACK,
                                messageId = msg.messageId,
                                sessionId = authenticatedSessionId ?: "",
                                data = JSONObject().put("echo", text)
                            )
                        )
                    }

                    ControlMessageType.TEST_MESSAGE_ACK -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        AppLog.info("Control", "收到车机测试消息回执")
                    }

                    ControlMessageType.SPEED_TEST_START -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val direction = msg.data.optString("direction", "MOBILE_TO_HEADUNIT")
                        val targetMbps = msg.data.optDouble("targetMbps", 6.0)
                        val durationSec = msg.data.optInt("durationSec", 10)
                        AppLog.info("SpeedTest", "收到吞吐测试指令: 方向=$direction, 目标=${targetMbps}Mbps, 时长=${durationSec}s")
                        startSpeedTestOnActiveDataChannel(direction, targetMbps, durationSec)
                    }

                    ControlMessageType.SPEED_TEST_STOP -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        speedTestStopFlag.set(true)
                        speedTestJob?.cancel()
                        AppLog.info("SpeedTest", "收到停止吞吐测试指令")
                    }

                    ControlMessageType.SPEED_TEST_RESULT -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val res = parseThroughputResult(msg.data)
                        lastSpeedResult = res
                        AppLog.info(
                            "SpeedTest",
                            "收到吞吐测试结果: 方向=${res.direction}, 实测接收=${String.format("%.2f", res.actualReceiveMbps)}Mbps, 峰值=${String.format("%.2f", res.peakMbps)}Mbps, CRC错误=${res.crcErrors}"
                        )
                        emitSnapshot()
                    }

                    ControlMessageType.VIDEO_START_ACK -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val accepted = msg.data.optBoolean("accepted", true)
                        val reason = msg.data.optString("reason", "")
                        AppLog.info("Video", "收到车机 VIDEO_START_ACK: accepted=$accepted ${if (reason.isNotBlank()) "($reason)" else ""}")
                        if (!accepted) {
                            onRemoteVideoStopRequested?.invoke(reason.ifBlank { "车机拒绝投屏请求" })
                        }
                    }

                    ControlMessageType.VIDEO_KEYFRAME_REQUEST -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val reason = msg.data.optString("reason", "车机请求关键帧")
                        AppLog.info("Video", "收到车机关键帧请求: $reason")
                        onKeyFrameRequested?.invoke()
                    }

                    ControlMessageType.VIDEO_STOP -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        val reason = msg.data.optString("reason", "车机端主动退出投屏")
                        AppLog.info("Video", "收到车机 VIDEO_STOP: $reason")
                        onRemoteVideoStopRequested?.invoke(reason)
                    }

                    ControlMessageType.VIDEO_STATS -> {
                        if (!requireAuthenticated(socket, msg, authenticatedSessionId)) break
                        // 车机端周期回报解码统计（按需记录）
                    }

                    ControlMessageType.DISCONNECT -> {
                        AppLog.info("Control", "车机主动断开连接: ${msg.data.optString("reason", "")}")
                        break
                    }

                    ControlMessageType.UNKNOWN -> {
                        AppLog.warn("Control", "收到未知控制消息类型: ${msg.rawType}，已忽略")
                    }

                    else -> {
                        AppLog.warn("Control", "收到非预期消息类型: ${msg.type}")
                    }
                }
            }
        } catch (_: EOFException) {
            AppLog.info("Control", "[$connId] 对端正常关闭控制通道 (stage=$currentStage, remote=$remoteIp)")
        } catch (e: IncompatibleProtocolVersionException) {
            AppLog.error("Control", TlsDiagnostics.formatExceptionDetail(connId, currentStage, "协议版本不兼容关闭", e), e)
            try {
                sendError(socket, "", "INCOMPATIBLE_VERSION", e.message ?: "协议版本不兼容")
            } catch (_: Exception) {
            }
        } catch (e: ProtocolException) {
            AppLog.error("Control", TlsDiagnostics.formatExceptionDetail(connId, currentStage, "协议帧异常关闭", e), e)
            try {
                sendError(socket, "", "PROTOCOL_ERROR", e.message ?: "协议错误")
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            if (intentionalClose.get() || !running.get()) {
                currentStage = ConnStage.CLOSING
                AppLog.info(
                    "Control",
                    "[$connId] stage=${ConnStage.CLOSING} | 主动关闭/清理会话结束读取循环: ${intentionalCloseReason.ifBlank { e.message ?: "closed" }}"
                )
            } else if (currentStage != ConnStage.TLS_HANDSHAKE_FAILED) {
                AppLog.error(
                    "Control",
                    TlsDiagnostics.formatExceptionDetail(connId, currentStage, "控制通道异常中断(remote=$remoteIp)", e),
                    e
                )
            }
        } finally {
            closeQuietly(socket)
            if (authenticatedSessionId != null && activeSessionId == authenticatedSessionId) {
                closeActiveSession("控制通道连接结束 (${clientDeviceId ?: remoteIp})")
            }
        }
    }

    private suspend fun handlePairRequest(connId: String, socket: SSLSocket, msg: ControlMessage, remoteIp: String) {
        val devId = msg.data.optString("deviceId", "")
        val devName = msg.data.optString("deviceName", "车机设备")
        val code = msg.data.optString("pairingCode", "")
        val seenFp = msg.data.optString("seenCertFingerprint", "")

        if (devId.isBlank()) {
            sendPairReject(socket, msg.messageId, "车机设备标识为空")
            return
        }
        // 严格绑定证书指纹，防止中间人截获配对码
        if (!seenFp.equals(serverCertSha256Hex, ignoreCase = true)) {
            AppLog.warn("Pairing", "拒绝配对：车机回传证书指纹与本机 TLS 证书不匹配 ($remoteIp)")
            sendPairReject(socket, msg.messageId, "TLS 证书指纹校验失败")
            return
        }
        val check = pairingGate.verifyCode(code)
        if (!check.ok) {
            AppLog.warn("Pairing", "配对码验证未通过 ($remoteIp): ${check.reason}")
            sendPairReject(socket, msg.messageId, check.reason)
            emitSnapshot()
            return
        }

        // 等待手机端用户显式确认信任该车机
        currentState = ConnectionState.PAIRING
        val deferred = CompletableDeferred<Boolean>()
        pendingPairingDeferred = deferred
        pendingPairingRequest = PendingPairingRequest(
            deviceId = devId,
            deviceName = devName,
            remoteIp = remoteIp,
            certFingerprintShort = PairingSecurity.shortFingerprint(serverCertSha256Hex)
        )
        AppLog.info("Pairing", "[$connId] ${ConnStage.PAIR_CONFIRM_SHOWN} | device=$devName ($remoteIp) 等待手机端用户确认")
        emitSnapshot()

        val approved = withTimeoutOrNull(45_000L) { deferred.await() } ?: false
        pendingPairingDeferred = null
        pendingPairingRequest = null
        if (!approved) {
            currentState = ConnectionState.DISCONNECTED
            sendPairReject(socket, msg.messageId, "手机端用户拒绝或确认超时")
            emitSnapshot()
            return
        }

        pairingGate.consumeCode()
        val deviceToken = PairingSecurity.generateDeviceToken()
        val now = System.currentTimeMillis()
        securityStore.saveTrustedDevice(
            TrustedHeadunit(
                deviceId = devId,
                deviceName = devName,
                deviceToken = deviceToken,
                lastIp = remoteIp,
                pairedAtMs = now,
                lastConnectedAtMs = now
            )
        )

        sendControlMessage(
            socket,
            ControlMessage(
                type = ControlMessageType.PAIR_RESPONSE,
                messageId = msg.messageId,
                data = JSONObject().apply {
                    put("accepted", true)
                    put("deviceToken", deviceToken)
                    put("serverDeviceId", securityStore.localDeviceId)
                    put("serverDeviceName", getDeviceDisplayName())
                    put("serverCertFingerprint", serverCertSha256Hex)
                }
            )
        )
        AppLog.info("Pairing", "配对成功，已使用 Keystore 加密保存车机信任记录: $devName")
        emitSnapshot()
    }

    private fun sendPairReject(socket: SSLSocket, msgId: String, reason: String) {
        sendControlMessage(
            socket,
            ControlMessage(
                type = ControlMessageType.PAIR_RESPONSE,
                messageId = msgId,
                data = JSONObject().apply {
                    put("accepted", false)
                    put("reason", reason)
                }
            )
        )
    }

    private fun requireAuthenticated(
        socket: SSLSocket,
        msg: ControlMessage,
        authenticatedSessionId: String?
    ): Boolean {
        if (authenticatedSessionId == null || msg.sessionId != authenticatedSessionId) {
            sendError(socket, msg.messageId, "NOT_AUTHENTICATED", "会话未认证，拒绝执行指令")
            AppLog.warn("Auth", "拒绝未认证控制消息: ${msg.type}")
            return false
        }
        return true
    }

    private fun sendError(socket: SSLSocket, msgId: String, code: String, reason: String) {
        sendControlMessage(
            socket,
            ControlMessage(
                type = ControlMessageType.ERROR,
                messageId = msgId,
                data = JSONObject().apply {
                    put("code", code)
                    put("reason", reason)
                }
            )
        )
    }

    private fun sendControlMessage(socket: SSLSocket, msg: ControlMessage) {
        synchronized(writeLock) {
            ControlFrameCodec.writeMessage(socket.outputStream, msg)
            bytesSent.addAndGet(msg.toJsonString().length.toLong() + 4L)
        }
    }

    private fun runDataAcceptLoop(serverSocket: SSLServerSocket) {
        while (running.get() && !serverSocket.isClosed) {
            try {
                val client = serverSocket.accept() as SSLSocket
                client.tcpNoDelay = true
                client.soTimeout = 10_000
                scope?.launch { handleDataClient(client) }
            } catch (e: SocketException) {
                if (running.get()) AppLog.warn("DataChan", "数据通道监听结束: ${e.message}")
                break
            } catch (e: Exception) {
                if (running.get()) AppLog.error("DataChan", "接收数据通道连接异常", e)
            }
        }
    }

    private fun handleDataClient(socket: SSLSocket) {
        try {
            socket.startHandshake()
            val authFrame = DataFrameCodec.readFrame(socket.inputStream)
            if (authFrame.frameType != DataFrameType.AUTH || !authFrame.verifyCrc32()) {
                DataFrameCodec.writeFrame(socket.outputStream, DataFrameType.AUTH_FAIL, 0, SystemClock.elapsedRealtimeNanos(), ByteArray(0))
                closeQuietly(socket)
                AppLog.warn("DataChan", "拒绝非法数据通道握手帧")
                return
            }
            val tokenPayload = String(authFrame.payload, 0, authFrame.payloadLength, Charsets.UTF_8)
            val parts = tokenPayload.split("|")
            val curSid = activeSessionId
            val curToken = activeDataToken
            if (parts.size !in 2..3 || curSid == null || curToken == null || parts[0] != curSid || parts[1] != curToken) {
                DataFrameCodec.writeFrame(socket.outputStream, DataFrameType.AUTH_FAIL, 0, SystemClock.elapsedRealtimeNanos(), ByteArray(0))
                closeQuietly(socket)
                AppLog.warn("DataChan", "拒绝未认证或会话不匹配的数据通道连接")
                return
            }
            val channelMode = if (parts.size == 3) parts[2] else "SPEED_TEST"

            DataFrameCodec.writeFrame(socket.outputStream, DataFrameType.AUTH_OK, 0, SystemClock.elapsedRealtimeNanos(), ByteArray(0))
            if (channelMode == "VIDEO") {
                videoSenderJob?.cancel()
                closeQuietly(activeVideoSocket)
                socket.soTimeout = 0
                activeVideoSocket = socket
                AppLog.info("Video", "视频专用数据通道已认证并绑定 (streamId=$activeVideoStreamId)")
                videoSenderJob = scope?.launch { runVideoSenderLoop(socket) }
                if (videoStreamingActive.get()) {
                    activeVideoConfig?.let { notifyVideoConfig(it) }
                    onKeyFrameRequested?.invoke()
                }
            } else {
                closeQuietly(activeDataSocket)
                activeDataSocket = socket
                AppLog.info("DataChan", "吞吐测速数据通道已绑定到当前认证会话")
            }
        } catch (e: Exception) {
            AppLog.warn("DataChan", "数据通道认证异常: ${e.message}")
            closeQuietly(socket)
        }
    }

    private fun runVideoSenderLoop(socket: SSLSocket) {
        val out = socket.outputStream
        var sentConfigForStream = -1
        try {
            while (running.get() && !socket.isClosed && activeVideoSocket === socket) {
                val pkt = videoQueue.pollBlocking(500L) ?: continue
                if (!videoStreamingActive.get() || pkt.streamId != activeVideoStreamId) {
                    continue
                }
                // 若新建立的视频通道尚未发过该流的 SPS/PPS，先补发最近缓存的配置帧
                if (sentConfigForStream != pkt.streamId && pkt.frameType != DataFrameType.VIDEO_CONFIG_DATA) {
                    val cfgPkt = videoQueue.latestConfigPacket()
                    if (cfgPkt != null && cfgPkt.streamId == pkt.streamId) {
                        DataFrameCodec.writeFrame(
                            output = out,
                            frameType = cfgPkt.frameType,
                            sequence = cfgPkt.sequence,
                            timestampNs = cfgPkt.ptsUs,
                            payload = cfgPkt.data,
                            payloadLength = cfgPkt.data.size,
                            flags = cfgPkt.streamId and 0xFFFF
                        )
                        bytesSent.addAndGet((cfgPkt.data.size + DataFrameCodec.HEADER_BYTES).toLong())
                        sentConfigForStream = pkt.streamId
                    }
                }
                DataFrameCodec.writeFrame(
                    output = out,
                    frameType = pkt.frameType,
                    sequence = pkt.sequence,
                    timestampNs = pkt.ptsUs,
                    payload = pkt.data,
                    payloadLength = pkt.data.size,
                    flags = pkt.streamId and 0xFFFF
                )
                if (pkt.frameType == DataFrameType.VIDEO_CONFIG_DATA) {
                    sentConfigForStream = pkt.streamId
                }
                bytesSent.addAndGet((pkt.data.size + DataFrameCodec.HEADER_BYTES).toLong())
            }
        } catch (e: Exception) {
            if (videoStreamingActive.get() && running.get()) {
                AppLog.warn("Video", "视频数据通道发送中断: ${e.message}")
            }
        } finally {
            closeQuietly(socket)
            if (activeVideoSocket === socket) {
                activeVideoSocket = null
            }
        }
    }

    private fun startSpeedTestOnActiveDataChannel(direction: String, targetMbps: Double, durationSec: Int) {
        speedTestJob?.cancel()
        speedTestStopFlag.set(false)
        speedTestJob = scope?.launch {
            // 等待车机连上数据通道（最多 5 秒）
            var waitMs = 0L
            while (activeDataSocket == null && waitMs < 5_000L && isActive && !speedTestStopFlag.get()) {
                delay(100L)
                waitMs += 100L
            }
            val dataSock = activeDataSocket
            val ctrlSock = activeControlSocket
            val sid = activeSessionId
            if (dataSock == null || dataSock.isClosed || ctrlSock == null || sid == null) {
                AppLog.warn("SpeedTest", "数据通道未就绪，无法启动吞吐测试")
                return@launch
            }

            if (direction == "MOBILE_TO_HEADUNIT") {
                runMobileSendSpeedTest(dataSock, targetMbps, durationSec)
            } else {
                runMobileReceiveSpeedTest(dataSock, ctrlSock, sid, targetMbps, durationSec)
            }
        }
    }

    /**
     * 手机发送 -> 车机接收：使用单一复用 16KiB 缓冲区按目标速率平滑发包，不写磁盘。
     */
    private suspend fun runMobileSendSpeedTest(socket: SSLSocket, targetMbps: Double, durationSec: Int) {
        val chunk = ByteArray(ProtocolConfig.SPEED_TEST_CHUNK_BYTES) { idx -> (idx * 31 + 7).toByte() }
        val chunkCrc = DataFrameCodec.computeCrc32(chunk)
        val out = socket.outputStream
        val startNs = SystemClock.elapsedRealtimeNanos()
        val endNs = startNs + durationSec * 1_000_000_000L
        val targetBytesPerSec = (targetMbps * 1_000_000.0) / 8.0
        var seq = 1
        var totalSent = 0L

        try {
            while (!speedTestStopFlag.get() && SystemClock.elapsedRealtimeNanos() < endNs && !socket.isClosed) {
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
                bytesSent.addAndGet((chunk.size + DataFrameCodec.HEADER_BYTES).toLong())

                // 基于已发字节数进行令牌桶式节流，避免无限堆积发送缓冲
                val expectedElapsedNs = ((totalSent / targetBytesPerSec) * 1_000_000_000.0).toLong()
                val actualElapsedNs = SystemClock.elapsedRealtimeNanos() - startNs
                val sleepMs = (expectedElapsedNs - actualElapsedNs) / 1_000_000L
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
            AppLog.info("SpeedTest", "手机端发送结束: 实际发送速率=${String.format("%.2f", actualSendMbps)}Mbps, 总计=${totalSent}B")
        } catch (e: Exception) {
            AppLog.warn("SpeedTest", "手机端发送测试中断: ${e.message}")
        } finally {
            closeQuietly(socket)
            if (activeDataSocket === socket) activeDataSocket = null
        }
    }

    /**
     * 车机发送 -> 手机接收：以手机实际收到的有效载荷字节与耗时计算真实吞吐量。
     */
    private fun runMobileReceiveSpeedTest(
        socket: SSLSocket,
        ctrlSock: SSLSocket,
        sid: String,
        targetMbps: Double,
        durationSec: Int
    ) {
        val reusableBuf = ByteArray(ProtocolConfig.MAX_DATA_PAYLOAD_BYTES)
        var startNs = 0L
        var windowStartNs = 0L
        var windowBytes = 0L
        var peakMbps = 0.0
        var totalBytes = 0L
        var expectedSeq = 1
        var seqAnomalies = 0
        var crcErrors = 0
        var senderMbps = 0.0
        var completed = false

        try {
            socket.soTimeout = 10_000
            val input = socket.inputStream
            while (!speedTestStopFlag.get() && !socket.isClosed) {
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
                        windowStartNs = nowNs
                    }
                    if (frame.sequence != expectedSeq) {
                        seqAnomalies++
                    }
                    expectedSeq = frame.sequence + 1
                    if (!frame.verifyCrc32()) {
                        crcErrors++
                    }
                    totalBytes += frame.payloadLength
                    windowBytes += frame.payloadLength
                    bytesReceived.addAndGet((frame.payloadLength + DataFrameCodec.HEADER_BYTES).toLong())

                    val winMs = (nowNs - windowStartNs) / 1_000_000L
                    if (winMs >= 1_000L) {
                        val curMbps = ThroughputCalculator.bytesToMbps(windowBytes, winMs)
                        if (curMbps > peakMbps) peakMbps = curMbps
                        windowStartNs = nowNs
                        windowBytes = 0L
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("SpeedTest", "手机端接收测试中断: ${e.message}")
        } finally {
            closeQuietly(socket)
            if (activeDataSocket === socket) activeDataSocket = null
        }

        val durationMs = if (startNs > 0L) {
            ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L)
        } else 0L
        val recvMbps = ThroughputCalculator.bytesToMbps(totalBytes, durationMs)
        if (recvMbps > peakMbps) peakMbps = recvMbps

        val result = ThroughputResult(
            direction = "HEADUNIT_TO_MOBILE",
            targetMbps = targetMbps,
            actualSendMbps = senderMbps,
            actualReceiveMbps = recvMbps,
            avgMbps = recvMbps,
            peakMbps = peakMbps,
            receivedBytes = totalBytes,
            sequenceAnomalies = seqAnomalies,
            crcErrors = crcErrors,
            durationMs = durationMs,
            completed = completed && !speedTestStopFlag.get(),
            note = "目标时长 ${durationSec}s"
        )
        lastSpeedResult = result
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
            "反向吞吐完成: 接收=${String.format("%.2f", recvMbps)}Mbps, 峰值=${String.format("%.2f", peakMbps)}Mbps, CRC错误=$crcErrors"
        )
        emitSnapshot()
    }

    private suspend fun runHeartbeatMonitorLoop() {
        while (running.get()) {
            delay(2_000L)
            val sid = activeSessionId
            val lastHb = lastHeartbeatMs
            if (sid != null && lastHb > 0L) {
                val silentMs = SystemClock.elapsedRealtime() - lastHb
                if (silentMs > ProtocolConfig.HEARTBEAT_TIMEOUT_MS) {
                    heartbeatTimeouts.incrementAndGet()
                    AppLog.warn("Heartbeat", "车机心跳超时 (${silentMs}ms > ${ProtocolConfig.HEARTBEAT_TIMEOUT_MS}ms，已收心跳=${heartbeatsReceived.get()})，主动清理旧会话")
                    closeActiveSession("心跳超时(${silentMs}ms)")
                }
            }
            // 定期刷新连接时长与配对码倒计时
            if (sid != null || pairingGate.currentValidCode() != null) {
                emitSnapshot()
            }
        }
    }

    private fun closeActiveSession(reason: String) {
        intentionalClose.set(true)
        intentionalCloseReason = reason
        lastDisconnectReason = reason
        speedTestStopFlag.set(true)
        speedTestJob?.cancel()
        speedTestJob = null
        rttTestJob?.cancel()
        rttTestJob = null
        pendingPings.clear()

        if (videoStreamingActive.get()) {
            val stopCb = onRemoteVideoStopRequested
            endVideoSession()
            stopCb?.invoke("控制会话已断开: $reason")
        } else {
            endVideoSession()
        }
        closeQuietly(activeDataSocket)
        closeQuietly(activeControlSocket)
        activeDataSocket = null
        activeControlSocket = null
        activeSessionId = null
        activeDataToken = null
        activeDeviceId = null
        activeDeviceName = null
        activeRemoteIp = null
        connectedSinceElapsedMs = 0L
        currentState = ConnectionState.DISCONNECTED
        AppLog.info("Server", "stage=${ConnStage.CLOSING} | 会话已清理: $reason")
        emitSnapshot()
    }

    private fun emitSnapshot() {
        onStateChanged(
            ServerSnapshot(
                running = running.get(),
                connectionState = currentState,
                controlPort = controlPort,
                dataPort = dataPort,
                discoveryPort = discoveryPort,
                certFingerprintShort = PairingSecurity.shortFingerprint(serverCertSha256Hex),
                activePairingCode = pairingGate.currentValidCode(),
                pairingCodeTtlSec = pairingGate.remainingTtlSec(),
                connectedDeviceId = activeDeviceId,
                connectedDeviceName = activeDeviceName,
                connectedRemoteIp = activeRemoteIp,
                connectedSinceElapsedMs = connectedSinceElapsedMs,
                connectedSinceWallMs = connectedSinceWallMs,
                lastHeartbeatMs = lastHeartbeatMs,
                lastHeartbeatSentMs = lastHeartbeatSentMs,
                heartbeatsSent = heartbeatsSent.get(),
                heartbeatsReceived = heartbeatsReceived.get(),
                heartbeatTimeouts = heartbeatTimeouts.get(),
                tlsAuthErrorCount = tlsAuthErrorCount.get(),
                lastDisconnectReason = lastDisconnectReason,
                lastRttMs = lastRttMs,
                bytesSent = bytesSent.get(),
                bytesReceived = bytesReceived.get(),
                pendingPairing = pendingPairingRequest,
                lastSpeedTestResult = lastSpeedResult,
                lastRttSummary = lastRttSummary,
                lastError = lastError
            )
        )
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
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
        }

        fun parseThroughputResult(obj: JSONObject): ThroughputResult = ThroughputResult(
            direction = obj.optString("direction", "MOBILE_TO_HEADUNIT"),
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
            note = obj.optString("note", "")
        )
    }
}
