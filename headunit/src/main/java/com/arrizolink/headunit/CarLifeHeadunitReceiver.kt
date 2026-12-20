package com.arrizolink.headunit

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import android.view.Surface
import com.arrizolink.protocol.DataFrameType
import com.arrizolink.protocol.H264AnnexBHelper
import com.arrizolink.protocol.VideoFramePacket
import com.arrizolink.protocol.VideoStreamConfig
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class CarLifeStatusSnapshot(
    val active: Boolean = false,
    val connected: Boolean = false,
    val streaming: Boolean = false,
    val hostIp: String = "",
    val stageText: String = "未连接",
    val deviceSummary: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoFps: Int = 0,
    val videoStats: HeadunitVideoStats = HeadunitVideoStats(),
    val touchSentCount: Long = 0L,
    val mediaAudioActive: Boolean = false,
    val ttsAudioActive: Boolean = false,
    val micRecording: Boolean = false
)

/**
 * 车机端百度 CarLife / vivo Jovi InCar 无线接收器：
 * - 直连手机侧已开启的 CarLife 7 通道（7240 控制 / 8240 视频 / 9240 媒体 / 9241 导航 / 9340 触控等）
 * - 复用 ArrizoLink 已验证通过的 HeadunitVideoDecoder（OMX.vpu.video_decoder.avc 硬解直出 SurfaceView）
 * - 自动兼容明文模式与 CONTENT_ENCRYPTION (RSA-2048 + AES-ECB) 加密模式
 * - 支持车机大屏反向触控与音乐/导航双路 PCM 实时播放
 */
class CarLifeHeadunitReceiver(
    private val context: Context,
    @Volatile private var onStatusChanged: (CarLifeStatusSnapshot) -> Unit = {},
    @Volatile private var onVideoSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
    @Volatile private var onSessionConnected: () -> Unit = {},
    @Volatile private var onReturnToCarRequested: () -> Unit = {}
) {
    private val active = AtomicBoolean(false)
    private val videoInitSent = AtomicBoolean(false)
    private val frameSeq = AtomicInteger(0)
    private val streamIdGen = AtomicInteger(100)
    private val sessionSeq = AtomicInteger(0)

    private val cmdWriteLock = Any()
    private val videoWriteLock = Any()
    private val touchWriteLock = Any()
    private val voiceWriteLock = Any()
    private val touchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ArrizoLink-CarLifeTouch").apply { isDaemon = true }
    }

    private var cmdSocket: Socket? = null
    private var videoSocket: Socket? = null
    private var mediaSocket: Socket? = null
    private var ttsSocket: Socket? = null
    private var voiceSocket: Socket? = null
    private var touchSocket: Socket? = null
    private var dataSocket: Socket? = null

    private var seedExchange: CarLifeSeedExchange? = null
    @Volatile
    private var cipher: CarLifePayloadCipher? = null
    @Volatile
    private var encryptionActive = false
    @Volatile
    private var authChallenge: String = ""
    @Volatile
    private var phoneDeviceInfo: CarLifeProtocol.DeviceInfo? = null
    @Volatile
    private var requestedWidth: Int = 1520
    @Volatile
    private var requestedHeight: Int = 720
    @Volatile
    private var negotiatedWidth: Int = 1520
    @Volatile
    private var negotiatedHeight: Int = 720
    @Volatile
    private var negotiatedFps: Int = 30
    @Volatile
    private var activeSurface: Surface? = null
    @Volatile
    private var currentStreamId: Int = 100
    @Volatile
    private var touchDownActive = false
    @Volatile
    private var lastTouchX = 0
    @Volatile
    private var lastTouchY = 0
    @Volatile
    private var touchSentCount = 0L
    @Volatile
    private var lastManualDisconnectElapsedMs = 0L
    @Volatile
    private var lastKeyFrameRequestElapsedMs = 0L
    private val hardKeyDedupeLock = Any()
    private var lastHardKeyCode = -1
    private var lastHardKeyElapsedMs = 0L

    @Volatile
    private var snapshot = CarLifeStatusSnapshot()

    private val mediaAudioPlayer = CarLifeAudioPlayer(
        context = context,
        channelLabel = "媒体音乐(9240)",
        isNavigationTts = false,
        onTransientPauseChanged = { paused ->
            if (active.get()) {
                val key = if (paused) CarLifeProtocol.HARD_KEY_MEDIA_STOP else CarLifeProtocol.HARD_KEY_MEDIA_START
                val label = if (paused) "静音/来电自动暂停" else "焦点恢复自动续播"
                sendHardKey(key, label)
            }
        }
    )
    private val ttsAudioPlayer = CarLifeAudioPlayer(context, "导航语音(9241)", isNavigationTts = true)
    private val voiceRecorder = CarLifeVoiceRecorder(context)

    private val videoDecoder = HeadunitVideoDecoder(
        onVideoSizeChanged = { w, h ->
            if (w > 0 && h > 0) {
                negotiatedWidth = w
                negotiatedHeight = h
                updateSnapshot { it.copy(videoWidth = w, videoHeight = h) }
                onVideoSizeChanged(w, h)
            }
        },
        onStatsUpdated = { stats ->
            updateSnapshot {
                it.copy(
                    streaming = active.get() && (it.streaming || stats.totalRenderedFrames > 0L),
                    videoStats = stats
                )
            }
        },
        onRequestKeyFrame = { reason ->
            requestKeyFrame(reason)
        },
        onDecoderError = { err ->
            AppLog.error("CarLife", "CarLife 硬件解码器异常: $err")
        }
    )

    fun setListeners(
        statusListener: (CarLifeStatusSnapshot) -> Unit,
        videoSizeListener: (Int, Int) -> Unit,
        sessionConnectedListener: () -> Unit = {},
        returnToCarListener: () -> Unit = {}
    ) {
        onStatusChanged = statusListener
        onVideoSizeChanged = videoSizeListener
        onSessionConnected = sessionConnectedListener
        onReturnToCarRequested = returnToCarListener
        statusListener(snapshot)
    }

    fun isActive(): Boolean = active.get()

    fun isInManualCooldown(cooldownMs: Long = 25_000L): Boolean {
        val last = lastManualDisconnectElapsedMs
        return last > 0L && (SystemClock.elapsedRealtime() - last) < cooldownMs
    }

    fun currentSnapshot(): CarLifeStatusSnapshot = snapshot

    fun attachSurface(surface: Surface?) {
        activeSurface = surface
        videoDecoder.attachSurface(surface)
        if (surface != null && active.get() && snapshot.streaming) {
            requestKeyFrame("Surface 重新挂载")
        }
    }

    fun detachSurface() {
        activeSurface = null
        videoDecoder.detachSurface()
    }

    /**
     * 连接手机端 Jovi InCar / 百度 CarLife 无线服务。
     * @param hostIp 手机 IPv4（如热点网关 10.203.57.31）
     * @param targetWidth 期望车机横屏宽（按 16 像素对齐，如 1520 或 1280）
     * @param targetHeight 期望车机横屏高（按 16 像素对齐，如 720）
     * @param autoRetry 若 7240 暂未监听（手机尚未点“开始连接”），是否每 1.5s 自动轮询等待
     */
    fun connect(hostIp: String, targetWidth: Int, targetHeight: Int, autoRetry: Boolean = true) {
        val ip = hostIp.trim()
        if (ip.isBlank()) {
            AppLog.warn("CarLife", "未指定手机 IP，无法连接 Jovi InCar / CarLife")
            return
        }
        lastManualDisconnectElapsedMs = 0L
        disconnect("重新发起 CarLife 连接", markManual = false)
        val mySession = sessionSeq.incrementAndGet()
        prepareSessionState(ip, targetWidth, targetHeight, "正在连接 $ip (CarLife 7240~9440)...")

        Thread({ runSession(mySession, ip, preConnectedCmd = null, autoRetry = autoRetry) }, "ArrizoLink-CarLifeMain").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 后台静默探测一次 7240 端口：若手机端未开启则直接返回 false（无任何副作用）；
     * 若手机端已就绪，则直接接管该已建链的 7240 Socket 启动完整 CarLife 会话并返回 true。
     */
    fun tryConnectIfListening(hostIp: String, targetWidth: Int, targetHeight: Int): Boolean {
        if (active.get()) return false
        val ip = hostIp.trim()
        if (ip.isBlank()) return false

        val netSnap = HeadunitNetworkHelper.inspect(context)
        val lanNet = netSnap.preferredLanNetwork
        val probeSocket = try {
            openTcp(ip, CarLifeProtocol.PORT_COMMAND, lanNet, 800)
        } catch (_: Exception) {
            return false
        }

        if (!active.compareAndSet(false, true)) {
            runCatching { probeSocket.close() }
            return false
        }

        val mySession = sessionSeq.incrementAndGet()
        prepareSessionStateInternal(ip, targetWidth, targetHeight, "检测到手机 Jovi InCar，正在自动直连...")
        AppLog.info("CarLife", "后台自动检测到手机 Jovi InCar ($ip:7240)，直接接管会话")
        Thread({ runSession(mySession, ip, preConnectedCmd = probeSocket, autoRetry = false) }, "ArrizoLink-CarLifeAuto").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun prepareSessionState(ip: String, targetWidth: Int, targetHeight: Int, stageText: String) {
        active.set(true)
        prepareSessionStateInternal(ip, targetWidth, targetHeight, stageText)
    }

    private fun prepareSessionStateInternal(ip: String, targetWidth: Int, targetHeight: Int, stageText: String) {
        videoInitSent.set(false)
        encryptionActive = false
        cipher = null
        seedExchange?.clear()
        seedExchange = null
        phoneDeviceInfo = null
        touchDownActive = false
        touchSentCount = 0L
        CarLifeSeedExchange.prewarmAsync()

        val safeW = ((targetWidth.coerceIn(800, 1920) / 16) * 16).coerceAtLeast(800)
        val safeH = ((targetHeight.coerceIn(480, 1080) / 16) * 16).coerceAtLeast(480)
        requestedWidth = safeW
        requestedHeight = safeH
        negotiatedWidth = safeW
        negotiatedHeight = safeH
        currentStreamId = streamIdGen.incrementAndGet()

        updateSnapshot {
            CarLifeStatusSnapshot(
                active = true,
                connected = false,
                streaming = false,
                hostIp = ip,
                stageText = stageText,
                videoWidth = safeW,
                videoHeight = safeH
            )
        }
    }

    fun disconnect(reason: String = "主动断开", markManual: Boolean = true) {
        if (markManual) {
            lastManualDisconnectElapsedMs = SystemClock.elapsedRealtime()
        }
        sessionSeq.incrementAndGet()
        val wasActive = active.getAndSet(false)
        voiceRecorder.stop("CarLife 会话断开")
        if (wasActive && touchDownActive) {
            sendTouchSync(CarLifeProtocol.TOUCH_UP, lastTouchX, lastTouchY)
            touchDownActive = false
        }
        closeAllSockets()
        seedExchange?.clear()
        seedExchange = null
        cipher = null
        encryptionActive = false
        videoDecoder.stopSession()
        mediaAudioPlayer.release()
        ttsAudioPlayer.release()
        if (wasActive) {
            AppLog.info("CarLife", "CarLife 会话已断开: $reason")
        }
        updateSnapshot {
            CarLifeStatusSnapshot(
                active = false,
                connected = false,
                streaming = false,
                hostIp = it.hostIp,
                stageText = "已断开（$reason）"
            )
        }
    }

    fun requestKeyFrame(reason: String) {
        if (!active.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyFrameRequestElapsedMs < 300L) return
        lastKeyFrameRequestElapsedMs = now
        Thread({
            if (!active.get()) return@Thread
            AppLog.info("CarLife", "向手机端发送 VIDEO_ENCODER_RESET 刷新关键帧: $reason")
            sendCommand(CarLifeProtocol.VIDEO_ENCODER_RESET)
        }, "ArrizoLink-CarLifeIdr").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 将车机 SurfaceView 上的归一化坐标 [0,1] 映射为手机端视频分辨率坐标并注入 CarLife 9340 触摸通道。
     */
    fun sendTouchNormalized(actionMasked: Int, normX: Float, normY: Float) {
        if (!active.get()) return
        val w = negotiatedWidth.coerceAtLeast(1)
        val h = negotiatedHeight.coerceAtLeast(1)
        val x = (normX.coerceIn(0f, 1f) * (w - 1)).toInt().coerceIn(0, w - 1)
        val y = (normY.coerceIn(0f, 1f) * (h - 1)).toInt().coerceIn(0, h - 1)
        touchExecutor.execute {
            if (!active.get()) return@execute
            val kind = when (actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    touchDownActive = true
                    CarLifeProtocol.TOUCH_DOWN
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!touchDownActive) {
                        touchDownActive = true
                        CarLifeProtocol.TOUCH_DOWN
                    } else {
                        CarLifeProtocol.TOUCH_MOVE
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (!touchDownActive) return@execute
                    touchDownActive = false
                    CarLifeProtocol.TOUCH_UP
                }
                else -> return@execute
            }
            lastTouchX = x
            lastTouchY = y
            sendTouchSync(kind, x, y)
        }
    }

    /**
     * 通过 CarLife 9340 通道向手机发送车载实体硬按键事件（方向盘上一首/下一首/接听/挂断/播放暂停）。
     * 内置 400ms 同键去重防抖，避免 MediaSession 与奇瑞按键广播同时触发导致“按一次切两首”。
     */
    fun sendHardKey(carLifeKeyCode: Int, label: String) {
        if (!active.get()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(hardKeyDedupeLock) {
            if (carLifeKeyCode == lastHardKeyCode && (now - lastHardKeyElapsedMs) < 400L) {
                return
            }
            lastHardKeyCode = carLifeKeyCode
            lastHardKeyElapsedMs = now
        }
        touchExecutor.execute {
            if (!active.get()) return@execute
            val out: OutputStream = touchSocket?.getOutputStream() ?: return@execute
            val plain = CarLifeProtocol.hardKeyPayload(carLifeKeyCode)
            val wirePayload = if (encryptionActive) {
                cipher?.encrypt(plain) ?: plain
            } else {
                plain
            }
            val frame = CarLifeProtocol.encodeCommandFrame(CarLifeProtocol.TOUCH_CAR_HARD_KEY_CODE, wirePayload)
            synchronized(touchWriteLock) {
                try {
                    out.write(frame)
                    out.flush()
                    AppLog.info("SWC", "已转发方向盘按键至 CarLife: $label (hardKey=$carLifeKeyCode)")
                } catch (e: Exception) {
                    AppLog.warn("SWC", "转发方向盘按键失败 ($label): ${e.message}")
                }
            }
        }
    }

    /**
     * 触发手机端语音助手（如 Jovi 小V），配合已开启的车机顶棚麦克风或手机麦克风使用。
     */
    fun triggerVoiceAssistant() {
        sendHardKey(CarLifeProtocol.HARD_KEY_VR_START, "唤醒手机语音助手")
    }

    fun runMicSelfTest(): MicSelfTestResult = voiceRecorder.runSelfTest()

    /**
     * 向手机同步车机日间/夜间主题模式（HU_THEME_CHANGE = 0x18078），供高德地图与 Jovi 界面自动切换深浅色。
     */
    fun sendThemeMode(isNight: Boolean) {
        if (!active.get()) return
        Thread({
            if (!active.get()) return@Thread
            sendCommand(CarLifeProtocol.HU_THEME_CHANGE, CarLifeProtocol.themeChangePayload(isNight))
            AppLog.info("CarLife", "已同步车机日夜主题至手机: ${if (isNight) "夜间深色" else "日间浅色"}")
        }, "ArrizoLink-CarLifeTheme").apply {
            isDaemon = true
            start()
        }
    }

    private fun isSystemNightMode(): Boolean {
        val umm = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return when (umm?.nightMode) {
            UiModeManager.MODE_NIGHT_YES -> true
            UiModeManager.MODE_NIGHT_NO -> false
            else -> (context.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun runSession(
        mySession: Int,
        initialHostIp: String,
        preConnectedCmd: Socket?,
        autoRetry: Boolean
    ) {
        try {
            var hostIp = initialHostIp
            var netSnap = HeadunitNetworkHelper.inspect(context)
            var lanNet = netSnap.preferredLanNetwork
            AppLog.info(
                "CarLife",
                "开始连接手机 Jovi InCar / CarLife: host=$hostIp, 请求分辨率=${requestedWidth}x${requestedHeight}, 绑定局域网=${lanNet != null}, 自动轮询=$autoRetry, RSA预热=${CarLifeSeedExchange.hasPrewarmedKey()}"
            )

            // 1. 建立 7240 控制通道（若开启自动轮询，手机尚未点“开始连接”时每 1.5s 静默重试）
            var cmd = preConnectedCmd
            var retryCount = 0
            while (cmd == null && active.get() && sessionSeq.get() == mySession) {
                try {
                    cmd = openTcp(hostIp, CarLifeProtocol.PORT_COMMAND, lanNet, 2_000)
                } catch (e: Exception) {
                    if (!autoRetry || !active.get() || sessionSeq.get() != mySession) {
                        throw e
                    }
                    retryCount++
                    // 每次轮询刷新热点网关，防止车机刚连上手机热点时 IP 变化
                    val latestGw = HeadunitNetworkHelper.findWifiGatewayIp(context)
                    if (!latestGw.isNullOrBlank() && latestGw != hostIp) {
                        hostIp = latestGw
                    }
                    netSnap = HeadunitNetworkHelper.inspect(context)
                    lanNet = netSnap.preferredLanNetwork
                    if (retryCount == 1 || retryCount % 10 == 0) {
                        AppLog.info("CarLife", "等待手机端开启 Jovi InCar ($hostIp:7240, 已轮询 ${retryCount} 次)")
                    }
                    updateSnapshot {
                        it.copy(
                            hostIp = hostIp,
                            stageText = "等待手机开启 Jovi InCar / CarLife ($hostIp:7240，已等待 ${retryCount} 次)..."
                        )
                    }
                    try {
                        Thread.sleep(1_500L)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
            if (cmd == null || !active.get() || sessionSeq.get() != mySession) {
                runCatching { cmd?.close() }
                return
            }

            // 2. 建立其余 6 条 CarLife TCP 通道（核心 5 条必须成功，9242/9440 可选）
            cmdSocket = cmd
            val vid = openTcp(hostIp, CarLifeProtocol.PORT_VIDEO, lanNet, 4_000)
            videoSocket = vid
            val media = openTcp(hostIp, CarLifeProtocol.PORT_MEDIA, lanNet, 4_000)
            mediaSocket = media
            val tts = openTcp(hostIp, CarLifeProtocol.PORT_TTS, lanNet, 4_000)
            ttsSocket = tts
            voiceSocket = runCatching { openTcp(hostIp, CarLifeProtocol.PORT_VOICE, lanNet, 2_500) }.getOrNull()
            val touch = openTcp(hostIp, CarLifeProtocol.PORT_TOUCH, lanNet, 4_000)
            touchSocket = touch
            dataSocket = runCatching { openTcp(hostIp, CarLifeProtocol.PORT_DATA, lanNet, 2_000) }.getOrNull()

            AppLog.info("CarLife", "CarLife TCP 多通道建链成功 (cmd/video/media/tts/touch 已连通, voice=${voiceSocket != null}, data=${dataSocket != null})")
            updateSnapshot {
                it.copy(
                    hostIp = hostIp,
                    connected = true,
                    stageText = "TCP 已连通，正在执行 CarLife 协议握手..."
                )
            }
            onSessionConnected()

            // 3. 启动视频读取、音频读取、语音下行/上行监听、心跳与辅助通道消费线程
            startVideoReader(vid)
            startVideoHeartbeatLoop()
            startAudioReader(media, CarLifeProtocol.PORT_MEDIA, mediaAudioPlayer, isTts = false)
            startAudioReader(tts, CarLifeProtocol.PORT_TTS, ttsAudioPlayer, isTts = true)
            voiceSocket?.let { startVoiceChannelReader(it) }
            dataSocket?.let { startDrainReader(it, CarLifeProtocol.PORT_DATA, "DATA") }

            // 4. 发起第一步握手：发送协议版本 4.1
            sendCommand(CarLifeProtocol.HU_PROTOCOL_VERSION, CarLifeProtocol.protocolVersionPayload())
            AppLog.info("CarLife", "已发送 HU_PROTOCOL_VERSION (4.1)")

            // 5. 在当前线程阻塞循环读取控制通道（7240）
            val input = cmd.getInputStream()
            while (active.get() && sessionSeq.get() == mySession) {
                val frame = CarLifeProtocol.readFrame(input, CarLifeProtocol.PORT_COMMAND)
                handleCommandFrame(frame)
            }
        } catch (e: Exception) {
            if (active.get() && sessionSeq.get() == mySession) {
                AppLog.error("CarLife", "CarLife 连接或会话中断: ${e.message}", e)
                disconnect("连接异常: ${e.message ?: "未知错误"}", markManual = false)
            }
        }
    }

    private fun handleCommandFrame(frame: CarLifeProtocol.Frame) {
        val rawPayload = frame.payload
        val payload = if (encryptionActive && rawPayload.isNotEmpty()) {
            runCatching { cipher?.decrypt(rawPayload) ?: rawPayload }.getOrElse { rawPayload }
        } else {
            rawPayload
        }

        when (frame.kind) {
            CarLifeProtocol.MD_PROTOCOL_MATCH -> {
                AppLog.info("CarLife", "收到 MD_PROTOCOL_MATCH (0x10002)，发送统计信息")
                sendCommand(CarLifeProtocol.HU_STATISTICS, CarLifeProtocol.statisticsPayload())
            }

            CarLifeProtocol.MD_INFO -> {
                val info = CarLifeProtocol.parseDeviceInfo(payload)
                phoneDeviceInfo = info
                val challenge = CarLifeProtocol.newAuthChallenge()
                authChallenge = challenge
                val summary = listOf(info.brand, info.model, info.sdk).filter { it.isNotBlank() }.joinToString(" / ")
                AppLog.info("CarLife", "收到 MD_INFO: $summary (payload=${payload.size}B)，发送 HU_INFO + HU_AUTH_REQUEST")
                updateSnapshot { it.copy(deviceSummary = summary, stageText = "已识别手机：$summary，正在认证...") }
                sendCommand(CarLifeProtocol.HU_INFO, CarLifeProtocol.huInfoPayload())
                sendCommand(CarLifeProtocol.HU_AUTH_REQUEST, CarLifeProtocol.authRequestPayload(challenge))
            }

            CarLifeProtocol.MD_AUTH_RESPONSE -> {
                val proof = CarLifeProtocol.firstStringField(payload, 1)
                val v2Ok = CarLifeProtocol.verifyVersion2Proof(authChallenge, phoneDeviceInfo, proof)
                AppLog.info("CarLife", "收到 MD_AUTH_RESPONSE (len=${payload.size}B, v2ProofMatch=$v2Ok)，回复 HU_AUTH_RESULT(true)")
                sendCommand(CarLifeProtocol.HU_AUTH_RESULT, CarLifeProtocol.authResultPayload(true))
            }

            CarLifeProtocol.MD_AUTH_RESULT -> {
                val code = CarLifeProtocol.firstIntField(payload, 1) ?: -1
                AppLog.info("CarLife", "收到 MD_AUTH_RESULT (code=$code)，回复 HU_MD_AUTH_RESULT_ACK")
                sendCommand(CarLifeProtocol.HU_MD_AUTH_RESULT_ACK)
            }

            CarLifeProtocol.MD_FEATURE_REQUEST -> {
                val mdFeatures = CarLifeProtocol.parseFeatures(payload)
                val wantEncryption = (mdFeatures["CONTENT_ENCRYPTION"] ?: 1) != 0
                val useVehicleMic = CarLifeSessionHolder.isVehicleMicReady(context)
                AppLog.info(
                    "CarLife",
                    "收到 MD_FEATURE_REQUEST: $mdFeatures -> 回复 HU_FEATURE_RESPONSE(CONTENT_ENCRYPTION=$wantEncryption, VOICE_MIC=${if (useVehicleMic) "0(车机麦)" else "1(手机麦)"})"
                )
                sendCommand(
                    CarLifeProtocol.HU_FEATURE_RESPONSE,
                    CarLifeProtocol.featureResponsePayload(
                        enableEncryption = wantEncryption,
                        preferVehicleResolution = true,
                        useVehicleMic = useVehicleMic
                    )
                )
                // 若手机端不要求 RSA/AES 加密流程，延迟 450ms 自动发起视频编码初始化
                if (!wantEncryption) {
                    scheduleFallbackVideoInit(450L)
                } else {
                    // 兜底：部分定制版 CarLife 虽声明但跳过 RSA，1.5s 后若仍未进加密则自动发起视频初始化
                    scheduleFallbackVideoInit(1_500L)
                }
            }

            CarLifeProtocol.MD_RSA_KEY_REQUEST -> {
                AppLog.info("CarLife", "收到 MD_RSA_KEY_REQUEST (0x1006A)，生成 RSA-2048 公钥并发送 HU_RSA_PUBLIC_KEY")
                val exchange = CarLifeSeedExchange().also { seedExchange = it }
                val pubKeyB64 = exchange.createPublicKeyBase64()
                sendCommand(CarLifeProtocol.HU_RSA_PUBLIC_KEY, CarLifeProtocol.pbString(1, pubKeyB64))
            }

            CarLifeProtocol.MD_AES_SEED -> {
                val encSeed = CarLifeProtocol.firstStringField(payload, 1)
                val seed = encSeed?.let { seedExchange?.decryptSeed(it) }
                if (seed == null) {
                    AppLog.error("CarLife", "解密 MD_AES_SEED 失败 (payload=${payload.size}B)")
                    disconnect("AES 密钥解密失败", markManual = false)
                    return
                }
                cipher = CarLifePayloadCipher(seed)
                seed.fill(0)
                AppLog.info("CarLife", "AES 会话密钥解密成功，发送 HU_AES_ACK")
                sendCommand(CarLifeProtocol.HU_AES_ACK)
            }

            CarLifeProtocol.MD_ENCRYPT_READY -> {
                encryptionActive = true
                AppLog.info("CarLife", "收到 MD_ENCRYPT_READY (0x1006E)，加密通道已激活，请求视频编码 ${requestedWidth}x${requestedHeight}@30")
                sendVideoInitOnce()
            }

            CarLifeProtocol.VIDEO_ENCODER_INIT_DONE -> {
                val fmt = CarLifeProtocol.parseVideoFormat(payload)
                val w = fmt?.width ?: requestedWidth
                val h = fmt?.height ?: requestedHeight
                val fps = fmt?.fps ?: 30
                negotiatedWidth = w
                negotiatedHeight = h
                negotiatedFps = fps
                AppLog.info("CarLife", "收到 VIDEO_ENCODER_INIT_DONE: 手机实际编码 ${w}x${h}@${fps}fps，启动硬件解码并发送 VIDEO_ENCODER_START")
                updateSnapshot {
                    it.copy(
                        streaming = true,
                        stageText = "已连接 Jovi InCar / CarLife (${w}x${h}@${fps}fps)",
                        videoWidth = w,
                        videoHeight = h,
                        videoFps = fps
                    )
                }
                onVideoSizeChanged(w, h)
                videoDecoder.startSession(currentStreamId)
                videoDecoder.updateConfig(
                    VideoStreamConfig(
                        streamId = currentStreamId,
                        width = w,
                        height = h,
                        fps = fps,
                        bitrateBps = 6_000_000,
                        codecMime = "video/avc",
                        format = "ANNEX_B",
                        encoderName = "CarLife-MD"
                    )
                )
                activeSurface?.let { videoDecoder.attachSurface(it) }
                sendCommand(CarLifeProtocol.VIDEO_ENCODER_START)
                sendCommand(CarLifeProtocol.HU_GO_TO_FOREGROUND)
                sendCommand(CarLifeProtocol.HU_THEME_CHANGE, CarLifeProtocol.themeChangePayload(isSystemNightMode()))
            }

            CarLifeProtocol.MD_FOREGROUND -> {
                AppLog.info("CarLife", "收到 MD_FOREGROUND (0x1001B)，回复 HU_GO_TO_FOREGROUND")
                sendCommand(CarLifeProtocol.HU_GO_TO_FOREGROUND)
            }

            CarLifeProtocol.MD_RETURN_TO_CAR -> {
                AppLog.info("CarLife", "手机端请求返回原车界面 (MD_RETURN_TO_CAR)，切回奇瑞原厂桌面")
                onReturnToCarRequested()
            }

            CarLifeProtocol.MD_MIC_RECORD_WAKEUP_START -> {
                // 明确忽略持续热词唤醒请求，绝不长占车机顶棚麦克风，保证奇瑞原厂“你好小奇”不受干扰
                AppLog.info("CarLifeMic", "收到持续唤醒录音请求 (0x10022)，已按防干扰策略忽略")
            }

            CarLifeProtocol.MD_MIC_RECORD_RECOG_START -> {
                if (!CarLifeSessionHolder.isVehicleMicReady(context)) {
                    AppLog.info("CarLifeMic", "收到语音识别录音请求 (0x10024)，但车机麦克风实验开关未开启或未授权，保持由手机端收音")
                    return
                }
                if (voiceSocket == null) {
                    AppLog.warn("CarLifeMic", "收到语音识别录音请求 (0x10024)，但 9242 语音通道未建立")
                    return
                }
                AppLog.info("CarLifeMic", "收到手机端语音识别录音请求 (0x10024)，启动车机顶棚麦克风采集")
                val started = voiceRecorder.start(
                    onPcmChunk = { pcm -> sendVoiceMicPcm(pcm) },
                    onFinished = { _, interrupted ->
                        updateSnapshot { it.copy(micRecording = false) }
                        if (interrupted && active.get()) {
                            sendVoiceMicInterrupt()
                        }
                    }
                )
                if (started) {
                    updateSnapshot { it.copy(micRecording = true) }
                } else {
                    sendVoiceMicInterrupt()
                }
            }

            CarLifeProtocol.MD_MIC_RECORD_END -> {
                AppLog.info("CarLifeMic", "收到手机端结束录音指令 (0x10023)，立即释放车机麦克风")
                voiceRecorder.stop("手机端指令 0x10023")
                updateSnapshot { it.copy(micRecording = false) }
            }

            else -> {
                val hexPreview = payload.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
                AppLog.info("CarLife", "收到未处理控制命令 kind=0x${frame.kind.toString(16)} len=${payload.size} head=[$hexPreview]")
            }
        }
    }

    private fun scheduleFallbackVideoInit(delayMs: Long) {
        Thread({
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (active.get() && !videoInitSent.get() && seedExchange == null) {
                AppLog.info("CarLife", "手机未发起 RSA 加密交换，按明文模式请求视频编码 ${requestedWidth}x${requestedHeight}@30")
                sendVideoInitOnce()
            }
        }, "ArrizoLink-CarLifeInitFallback").apply {
            isDaemon = true
            start()
        }
    }

    private fun sendVideoInitOnce() {
        if (!videoInitSent.compareAndSet(false, true)) return
        updateSnapshot { it.copy(stageText = "正在初始化手机视频流 (${requestedWidth}x${requestedHeight}@30)...") }
        sendCommand(
            CarLifeProtocol.VIDEO_ENCODER_INIT,
            CarLifeProtocol.videoInitPayload(requestedWidth, requestedHeight, 30)
        )
    }

    private fun startVideoReader(socket: Socket) {
        Thread({
            val input = socket.getInputStream()
            var loggedFirstFrame = false
            try {
                while (active.get()) {
                    val frame = CarLifeProtocol.readFrame(input, CarLifeProtocol.PORT_VIDEO)
                    when (frame.kind) {
                        CarLifeProtocol.VIDEO_FRAME -> {
                            val annexB = decryptMediaIfNeeded(frame.payload, expectAnnexB = true)
                            if (annexB.isEmpty()) continue
                            if (!loggedFirstFrame) {
                                loggedFirstFrame = true
                                val head = annexB.take(12).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
                                AppLog.info("CarLife", "收到首包 CarLife 视频数据: len=${annexB.size}B, encrypted=$encryptionActive, head=[$head]")
                            }
                            feedAnnexBToDecoder(annexB)
                        }
                        CarLifeProtocol.VIDEO_HEARTBEAT -> {
                            // 忽略手机回传心跳
                        }
                    }
                }
            } catch (e: Exception) {
                if (active.get()) {
                    AppLog.warn("CarLife", "视频通道(8240)读取中断: ${e.message}")
                    disconnect("视频通道断开", markManual = false)
                }
            }
        }, "ArrizoLink-CarLifeVideoRx").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 将 CarLife 收到的 Annex-B 数据包拆分为配置帧（SPS/PPS）与视频帧（IDR/Non-IDR）喂给硬解管线。
     */
    private fun feedAnnexBToDecoder(annexB: ByteArray) {
        val nals = H264AnnexBHelper.splitNalUnits(annexB)
        if (nals.isEmpty()) return

        val configOut = ByteArrayOutputStream()
        val vclOut = ByteArrayOutputStream()
        var hasIdr = false
        var hasVcl = false

        for (nal in nals) {
            val type = H264AnnexBHelper.extractNalType(nal)
            when (type) {
                7, 8 -> configOut.write(nal)
                5 -> {
                    hasIdr = true
                    hasVcl = true
                    vclOut.write(nal)
                }
                1 -> {
                    hasVcl = true
                    vclOut.write(nal)
                }
                else -> {
                    // AUD / SEI 等附随当前帧保留
                    if (hasVcl) vclOut.write(nal)
                }
            }
        }

        val ptsUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        if (configOut.size() > 0) {
            videoDecoder.enqueuePacket(
                VideoFramePacket(
                    streamId = currentStreamId,
                    frameType = DataFrameType.VIDEO_CONFIG_DATA,
                    sequence = frameSeq.incrementAndGet(),
                    ptsUs = ptsUs,
                    data = configOut.toByteArray()
                )
            )
        }
        if (hasVcl && vclOut.size() > 0) {
            videoDecoder.enqueuePacket(
                VideoFramePacket(
                    streamId = currentStreamId,
                    frameType = if (hasIdr) DataFrameType.VIDEO_FRAME_IDR else DataFrameType.VIDEO_FRAME_DELTA,
                    sequence = frameSeq.incrementAndGet(),
                    ptsUs = ptsUs,
                    data = vclOut.toByteArray()
                )
            )
        }
    }

    private fun startVideoHeartbeatLoop() {
        Thread({
            try {
                while (active.get()) {
                    Thread.sleep(1_000L)
                    if (!active.get()) break
                    val out = videoSocket?.getOutputStream() ?: continue
                    val hb = CarLifeProtocol.encodeMediaFrame(
                        kind = CarLifeProtocol.VIDEO_HEARTBEAT,
                        timestamp = (System.currentTimeMillis() / 1000L).toInt()
                    )
                    synchronized(videoWriteLock) {
                        out.write(hb)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
            }
        }, "ArrizoLink-CarLifeHb").apply {
            isDaemon = true
            start()
        }
    }

    private fun startAudioReader(
        socket: Socket,
        port: Int,
        player: CarLifeAudioPlayer,
        isTts: Boolean
    ) {
        Thread({
            val input = socket.getInputStream()
            var loggedFirstPcm = false
            try {
                while (active.get()) {
                    val frame = CarLifeProtocol.readFrame(input, port)
                    when (frame.kind) {
                        CarLifeProtocol.MEDIA_INIT,
                        CarLifeProtocol.NAVI_TTS_INIT -> {
                            val initBytes = decryptControlOrInitIfNeeded(frame.payload)
                            val fmt = CarLifeProtocol.parseAudioFormat(initBytes)
                            if (fmt != null) {
                                player.configure(fmt.sampleRate, fmt.channels, fmt.bitsPerSample)
                                updateSnapshot {
                                    if (isTts) it.copy(ttsAudioActive = true) else it.copy(mediaAudioActive = true)
                                }
                            } else {
                                AppLog.warn("CarLifeAudio", "port=$port 音频 INIT 解析失败 len=${initBytes.size}")
                            }
                        }

                        CarLifeProtocol.MEDIA_RESUME_PLAY -> {
                            player.resume()
                            updateSnapshot {
                                if (isTts) it.copy(ttsAudioActive = true) else it.copy(mediaAudioActive = true)
                            }
                        }

                        CarLifeProtocol.MEDIA_DATA,
                        CarLifeProtocol.NAVI_TTS_DATA -> {
                            val pcm = decryptAudioPcmIfNeeded(frame.payload)
                            if (pcm.isNotEmpty()) {
                                if (!loggedFirstPcm) {
                                    loggedFirstPcm = true
                                    AppLog.info("CarLifeAudio", "port=$port 收到首包音频 PCM: raw=${frame.payload.size}B -> pcm=${pcm.size}B")
                                }
                                player.writePcm(pcm)
                            }
                        }

                        CarLifeProtocol.MEDIA_STOP,
                        CarLifeProtocol.MEDIA_PAUSE,
                        CarLifeProtocol.NAVI_TTS_END -> {
                            // 导航播报结束后释放瞬态焦点让音乐恢复音量；媒体暂停/停止时暂停缓冲
                            player.pauseAndFlush(releaseFocus = isTts || frame.kind == CarLifeProtocol.MEDIA_STOP)
                            updateSnapshot {
                                if (isTts) it.copy(ttsAudioActive = false) else it.copy(mediaAudioActive = false)
                            }
                        }

                        else -> {
                            AppLog.info("CarLifeAudio", "port=$port 收到未识别音频帧 kind=0x${frame.kind.toString(16)} len=${frame.payload.size}")
                        }
                    }
                }
            } catch (e: Exception) {
                if (active.get()) {
                    AppLog.warn("CarLifeAudio", "音频通道(port=$port)中断: ${e.message}")
                }
            }
        }, "ArrizoLink-CarLifeAudio-$port").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 消费 9242 语音通道下行帧：若手机端通过 9242 下发语音助手播报（VR_AUDIO_*），直接复用导航音频通道播报。
     */
    private fun startVoiceChannelReader(socket: Socket) {
        Thread({
            val input = socket.getInputStream()
            var loggedFirstVr = false
            try {
                while (active.get()) {
                    val frame = CarLifeProtocol.readFrame(input, CarLifeProtocol.PORT_VOICE)
                    when (frame.kind) {
                        CarLifeProtocol.VR_AUDIO_INIT -> {
                            // 收到小V回复播报前先立即停止录音并释放 bus=1 焦点，避免 bus=3 播报首帧被 DENIED(0)
                            if (voiceRecorder.isRecording()) {
                                voiceRecorder.stop("收到语音助手下行播报")
                                updateSnapshot { it.copy(micRecording = false) }
                            }
                            val initBytes = decryptControlOrInitIfNeeded(frame.payload)
                            val fmt = CarLifeProtocol.parseAudioFormat(initBytes)
                            if (fmt != null) {
                                AppLog.info("CarLifeMic", "9242 收到语音助手播报 INIT: ${fmt.sampleRate}Hz ${fmt.channels}ch")
                                ttsAudioPlayer.configure(fmt.sampleRate, fmt.channels, fmt.bitsPerSample)
                            }
                        }
                        CarLifeProtocol.VR_AUDIO_DATA -> {
                            val pcm = decryptAudioPcmIfNeeded(frame.payload)
                            if (pcm.isNotEmpty()) {
                                if (!loggedFirstVr) {
                                    loggedFirstVr = true
                                    AppLog.info("CarLifeMic", "9242 收到首包语音助手下行 PCM: ${pcm.size}B")
                                }
                                ttsAudioPlayer.writePcm(pcm)
                            }
                        }
                        CarLifeProtocol.VR_AUDIO_STOP,
                        CarLifeProtocol.VR_AUDIO_END -> {
                            ttsAudioPlayer.pauseAndFlush(releaseFocus = true)
                        }
                        else -> {
                            AppLog.info("CarLifeMic", "9242 收到其他语音帧 kind=0x${frame.kind.toString(16)} len=${frame.payload.size}")
                        }
                    }
                }
            } catch (_: Exception) {
                AppLog.info("CarLife", "语音通道 VR(9242) 结束")
            }
        }, "ArrizoLink-CarLifeVrRx").apply {
            isDaemon = true
            start()
        }
    }

    private fun sendVoiceMicPcm(pcm: ByteArray) {
        val out = voiceSocket?.getOutputStream() ?: return
        val encrypt = encryptionActive && CarLifeSessionHolder.isEncryptVrMicEnabled(context)
        val wirePayload = if (encrypt) {
            cipher?.encrypt(pcm) ?: pcm
        } else {
            pcm
        }
        val frame = CarLifeProtocol.encodeMediaFrame(
            kind = CarLifeProtocol.VR_MIC_DATA,
            timestamp = (System.currentTimeMillis() and 0x7FFFFFFFL).toInt(),
            payload = wirePayload
        )
        synchronized(voiceWriteLock) {
            try {
                out.write(frame)
                out.flush()
            } catch (e: Exception) {
                AppLog.warn("CarLifeMic", "发送 9242 麦克风语音数据失败: ${e.message}")
                voiceRecorder.stop("9242 写入中断")
            }
        }
    }

    private fun sendVoiceMicInterrupt() {
        val out = voiceSocket?.getOutputStream() ?: return
        val frame = CarLifeProtocol.encodeMediaFrame(
            kind = CarLifeProtocol.VR_MIC_INTERRUPT,
            timestamp = (System.currentTimeMillis() and 0x7FFFFFFFL).toInt()
        )
        synchronized(voiceWriteLock) {
            runCatching {
                out.write(frame)
                out.flush()
            }
        }
    }

    private fun startDrainReader(socket: Socket, port: Int, name: String) {
        Thread({
            val input = socket.getInputStream()
            try {
                while (active.get()) {
                    CarLifeProtocol.readFrame(input, port)
                }
            } catch (_: Exception) {
                AppLog.info("CarLife", "辅助通道 $name($port) 结束")
            }
        }, "ArrizoLink-CarLifeDrain-$name").apply {
            isDaemon = true
            start()
        }
    }

    private fun decryptMediaIfNeeded(payload: ByteArray, expectAnnexB: Boolean): ByteArray {
        if (payload.isEmpty()) return payload
        if (expectAnnexB && CarLifeProtocol.looksLikeAnnexB(payload)) return payload
        val activeCipher = if (encryptionActive) cipher else null
        if (activeCipher == null) return payload
        return runCatching { activeCipher.decrypt(payload) }.getOrElse { payload }
    }

    private fun decryptControlOrInitIfNeeded(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return payload
        if (CarLifeProtocol.parseAudioFormat(payload) != null) return payload
        val activeCipher = if (encryptionActive) cipher else null
        if (activeCipher == null) return payload
        return runCatching { activeCipher.decrypt(payload) }.getOrElse { payload }
    }

    private fun decryptAudioPcmIfNeeded(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return payload
        val activeCipher = if (encryptionActive) cipher else null
        if (activeCipher == null) return payload
        // 部分手机端对 PCM 加密（长度必为 16 字节倍数），部分手机端发裸 PCM；解密失败自动回退原文
        if (payload.size % 16 != 0) return payload
        return runCatching { activeCipher.decrypt(payload) }.getOrElse { payload }
    }

    private fun sendCommand(kind: Int, plainPayload: ByteArray = ByteArray(0)) {
        val out: OutputStream = cmdSocket?.getOutputStream() ?: return
        val wirePayload = if (encryptionActive && plainPayload.isNotEmpty()) {
            cipher?.encrypt(plainPayload) ?: plainPayload
        } else {
            plainPayload
        }
        val frame = CarLifeProtocol.encodeCommandFrame(kind, wirePayload)
        synchronized(cmdWriteLock) {
            try {
                out.write(frame)
                out.flush()
            } catch (e: Exception) {
                AppLog.warn("CarLife", "发送控制命令 0x${kind.toString(16)} 失败: ${e.message}")
            }
        }
    }

    private fun sendTouchSync(kind: Int, x: Int, y: Int) {
        val out: OutputStream = touchSocket?.getOutputStream() ?: return
        val plain = CarLifeProtocol.touchPayload(x, y)
        val wirePayload = if (encryptionActive) {
            cipher?.encrypt(plain) ?: plain
        } else {
            plain
        }
        val frame = CarLifeProtocol.encodeCommandFrame(kind, wirePayload)
        synchronized(touchWriteLock) {
            try {
                out.write(frame)
                out.flush()
                touchSentCount++
            } catch (e: Exception) {
                AppLog.warn("CarLife", "发送触摸事件失败: ${e.message}")
            }
        }
    }

    private fun openTcp(host: String, port: Int, lanNetwork: android.net.Network?, timeoutMs: Int): Socket {
        val socket = if (lanNetwork != null) {
            lanNetwork.socketFactory.createSocket()
        } else {
            Socket()
        }
        socket.tcpNoDelay = true
        socket.receiveBufferSize = 512 * 1024
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = 0
        return socket
    }

    private fun closeAllSockets() {
        listOf(cmdSocket, videoSocket, mediaSocket, ttsSocket, voiceSocket, touchSocket, dataSocket).forEach { s ->
            try {
                s?.close()
            } catch (_: Exception) {
            }
        }
        cmdSocket = null
        videoSocket = null
        mediaSocket = null
        ttsSocket = null
        voiceSocket = null
        touchSocket = null
        dataSocket = null
    }

    private fun updateSnapshot(transform: (CarLifeStatusSnapshot) -> CarLifeStatusSnapshot) {
        val next = transform(snapshot)
        snapshot = next
        onStatusChanged(next)
    }
}
