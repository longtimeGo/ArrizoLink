package com.arrizolink.headunit

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.arrizolink.protocol.BoundedVideoFrameQueue
import com.arrizolink.protocol.DataFrameType
import com.arrizolink.protocol.H264AnnexBHelper
import com.arrizolink.protocol.VideoFramePacket
import com.arrizolink.protocol.VideoStreamConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class HeadunitVideoStats(
    val decoderName: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val receiveFps: Double = 0.0,
    val decodeFps: Double = 0.0,
    val renderFps: Double = 0.0,
    val receiveBitrateMbps: Double = 0.0,
    val avgDecodeMs: Double = 0.0,
    val queueDepth: Int = 0,
    val droppedFrames: Long = 0L,
    val decodeErrors: Long = 0L,
    val totalRenderedFrames: Long = 0L
)

/**
 * 车机端 H.264 实时硬件解码器：
 * - 优先使用已实测通过的 OMX.vpu.video_decoder.avc（不默认降级软件解码器）
 * - MediaCodec 直接输出至 SurfaceView（零 YUV/RGB 转换、零 Bitmap 绘制）
 * - 自动缓存 SPS/PPS、处理分辨率变更、INFO_OUTPUT_FORMAT_CHANGED 裁剪区与 Surface 重建恢复
 * - 使用有界队列防止高负载堆积，异常或丢帧时主动请求手机端下发 IDR 关键帧
 */
class HeadunitVideoDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onStatsUpdated: (HeadunitVideoStats) -> Unit,
    private val onRequestKeyFrame: (reason: String) -> Unit,
    private val onDecoderError: (message: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val queue = BoundedVideoFrameQueue()
    private val codecLock = Any()

    @Volatile
    private var activeSurface: Surface? = null
    @Volatile
    private var activeConfig: VideoStreamConfig? = null
    @Volatile
    private var activeStreamId: Int = 0
    @Volatile
    private var cachedSps: ByteArray? = null
    @Volatile
    private var cachedPps: ByteArray? = null
    // 记录当前运行中解码器已配置的 SPS/PPS，仅在数据流内出现新 CSD 时才重建解码器，避免与控制通道乱序冲突
    @Volatile
    private var configuredSps: ByteArray? = null
    @Volatile
    private var configuredPps: ByteArray? = null
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var codecName: String = ""
    @Volatile
    private var configuredWidth: Int = 0
    @Volatile
    private var configuredHeight: Int = 0
    @Volatile
    private var actualOutputWidth: Int = 0
    @Volatile
    private var actualOutputHeight: Int = 0
    @Volatile
    private var waitingForIdrAfterReset = true
    // 由外部控制/UI线程置位，交由解码单线程统一安全重置 MediaCodec，杜绝跨线程释放触发 IllegalStateException
    private val pendingCodecReset = AtomicBoolean(false)
    private val pendingClearCsd = AtomicBoolean(false)
    private val pendingClearQueue = AtomicBoolean(false)

    private var workerThread: Thread? = null

    private val rxFrameCountWindow = AtomicLong(0L)
    private val rxBytesWindow = AtomicLong(0L)
    private val decodeErrorCount = AtomicLong(0L)
    private val totalRendered = AtomicLong(0L)
    @Volatile
    private var sessionStartElapsedMs: Long = 0L
    @Volatile
    private var firstFrameLogged = false

    fun startSession(streamId: Int) {
        activeStreamId = streamId
        cachedSps = null
        cachedPps = null
        configuredSps = null
        configuredPps = null
        waitingForIdrAfterReset = true
        pendingCodecReset.set(false)
        pendingClearCsd.set(false)
        pendingClearQueue.set(false)
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        firstFrameLogged = false
        totalRendered.set(0L)
        queue.clear()
        releaseCodecLocked()
        if (running.compareAndSet(false, true)) {
            workerThread = Thread({ decodeLoop() }, "ArrizoLink-H264Decoder").apply { start() }
        }
    }

    fun updateConfig(config: VideoStreamConfig) {
        val prev = activeConfig
        activeConfig = config
        activeStreamId = config.streamId
        if (prev != null && (prev.width != config.width || prev.height != config.height || prev.streamId != config.streamId)) {
            // 仅记录分辨率变更，不主动清空队列或 SPS/PPS：
            // 控制通道(18686)与数据通道(18687)为独立 TCP，到达顺序可能倒挂；
            // 由数据流内严格保序的新 SPS/PPS 触发单次解码器重建，彻底消除旋转冻屏(dec=0)。
            AppLog.info("VideoDec", "收到视频流配置变化: ${prev.width}x${prev.height} -> ${config.width}x${config.height}（等待数据流新 SPS/PPS 同步切换）")
        }
        if (actualOutputWidth == 0 && config.width > 0 && config.height > 0) {
            onVideoSizeChanged(config.width, config.height)
        }
    }

    fun attachSurface(surface: Surface?) {
        val changed = activeSurface !== surface
        activeSurface = surface
        if (changed) {
            pendingCodecReset.set(true)
            waitingForIdrAfterReset = true
            if (surface != null && surface.isValid && running.get()) {
                AppLog.info("VideoDec", "投屏 Surface 已就绪/重建，请求关键帧以恢复画面")
                onRequestKeyFrame("Surface就绪或重建")
            }
        }
    }

    fun detachSurface() {
        activeSurface = null
        // Surface 销毁前必须同步解绑，防止系统销毁底层 GraphicBuffer 后解码器继续渲染
        if (!running.get()) {
            releaseCodecLocked()
        } else {
            pendingCodecReset.set(true)
            releaseCodecLocked()
        }
        waitingForIdrAfterReset = true
    }

    fun enqueuePacket(packet: VideoFramePacket) {
        if (!running.get()) return
        if (activeStreamId != 0 && packet.streamId != activeStreamId) return

        rxBytesWindow.addAndGet(packet.data.size.toLong())
        if (packet.frameType != DataFrameType.VIDEO_CONFIG_DATA) {
            rxFrameCountWindow.incrementAndGet()
        }
        val dropped = queue.offer(packet)
        if (dropped) {
            waitingForIdrAfterReset = true
            onRequestKeyFrame("车机接收队列拥塞丢帧")
        }
    }

    fun stopSession() {
        running.set(false)
        queue.clear()
        workerThread?.interrupt()
        try {
            workerThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        workerThread = null
        releaseCodecLocked()
        activeConfig = null
        activeStreamId = 0
        cachedSps = null
        cachedPps = null
        actualOutputWidth = 0
        actualOutputHeight = 0
    }

    private fun decodeLoop() {
        val bufferInfo = MediaCodec.BufferInfo()
        val enqueueTimeByPts = HashMap<Long, Long>(64)

        var statWinStartNs = SystemClock.elapsedRealtimeNanos()
        var decodedWindow = 0
        var renderedWindow = 0
        var decodeLatencySumMs = 0.0
        var decodeLatencySamples = 0
        var statLogTicks = 0

        while (running.get()) {
            // 在解码线程内统一处理分辨率变化/Surface 变更触发的安全重置，彻底消除跨线程抢占 MediaCodec 导致的 IllegalStateException
            if (pendingCodecReset.getAndSet(false)) {
                releaseCodecLocked()
                if (pendingClearQueue.getAndSet(false)) {
                    queue.clear()
                }
                if (pendingClearCsd.getAndSet(false)) {
                    cachedSps = null
                    cachedPps = null
                }
                enqueueTimeByPts.clear()
                waitingForIdrAfterReset = true
            }

            // 有活跃硬解器时缩短空队列等待，避免解码输出排空被 50ms 阻塞
            val pollWaitMs = if (codec != null) 8L else 50L
            val pkt = queue.pollBlocking(pollWaitMs)
            if (pkt != null) {
                if (pkt.frameType == DataFrameType.VIDEO_CONFIG_DATA) {
                    val (sps, pps) = H264AnnexBHelper.splitSpsPps(pkt.data)
                    val spsChanged = sps != null && !sps.contentEquals(configuredSps)
                    val ppsChanged = pps != null && !pps.contentEquals(configuredPps)
                    if (sps != null) cachedSps = sps
                    if (pps != null) cachedPps = pps
                    if (codec == null) {
                        AppLog.info("VideoDec", "收到 SPS/PPS 配置帧 (sps=${sps?.size ?: 0}B, pps=${pps?.size ?: 0}B)")
                        ensureCodecConfigured()
                    } else if (spsChanged || ppsChanged) {
                        // 数据流内真正出现新分辨率/新参数的 SPS/PPS，单线程内一次性重建解码器
                        AppLog.info("VideoDec", "检测到流内新 SPS/PPS 变化 (sps=${sps?.size ?: 0}B, pps=${pps?.size ?: 0}B)，单次重建硬解器")
                        releaseCodecLocked()
                        enqueueTimeByPts.clear()
                        waitingForIdrAfterReset = true
                        ensureCodecConfigured()
                    }
                } else {
                    val surface = activeSurface
                    if (surface == null || !surface.isValid) {
                        waitingForIdrAfterReset = true
                    } else {
                        if (codec == null) {
                            ensureCodecConfigured()
                        }
                        val c = codec
                        if (c != null) {
                            if (waitingForIdrAfterReset && pkt.frameType != DataFrameType.VIDEO_FRAME_IDR) {
                                // 等待新关键帧，跳过依赖失效的 P 帧
                            } else {
                                try {
                                    val inIdx = c.dequeueInputBuffer(15_000L)
                                    if (inIdx >= 0) {
                                        val inBuf = c.getInputBuffer(inIdx)
                                        if (inBuf != null) {
                                            inBuf.clear()
                                            inBuf.put(pkt.data)
                                            val flags = if (pkt.frameType == DataFrameType.VIDEO_FRAME_IDR) {
                                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                                            } else 0
                                            enqueueTimeByPts[pkt.ptsUs] = SystemClock.elapsedRealtimeNanos()
                                            c.queueInputBuffer(inIdx, 0, pkt.data.size, pkt.ptsUs, flags)
                                            if (pkt.frameType == DataFrameType.VIDEO_FRAME_IDR) {
                                                waitingForIdrAfterReset = false
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    // 若恰逢外部主动重置/解绑 Surface，不算解码异常
                                    if (!pendingCodecReset.get() && activeSurface?.isValid == true) {
                                        handleDecodeFailure("送入解码缓冲区异常: ${e.javaClass.simpleName}(${e.message})")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 持续排空解码输出并直接渲染至 Surface
            val c = codec
            if (c != null && !pendingCodecReset.get()) {
                try {
                    var outIdx = c.dequeueOutputBuffer(bufferInfo, 5_000L)
                    while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            handleOutputFormatChanged(c.outputFormat)
                        } else if (outIdx >= 0) {
                            val nowNs = SystemClock.elapsedRealtimeNanos()
                            val queuedNs = enqueueTimeByPts.remove(bufferInfo.presentationTimeUs)
                            if (queuedNs != null) {
                                decodeLatencySumMs += (nowNs - queuedNs) / 1_000_000.0
                                decodeLatencySamples++
                            }
                            decodedWindow++
                            val render = bufferInfo.size > 0 && activeSurface?.isValid == true
                            c.releaseOutputBuffer(outIdx, render)
                            if (render) {
                                renderedWindow++
                                val total = totalRendered.incrementAndGet()
                                if (!firstFrameLogged) {
                                    firstFrameLogged = true
                                    val firstFrameMs = (SystemClock.elapsedRealtime() - sessionStartElapsedMs).coerceAtLeast(0L)
                                    val vw = if (actualOutputWidth > 0) actualOutputWidth else (activeConfig?.width ?: 0)
                                    val vh = if (actualOutputHeight > 0) actualOutputHeight else (activeConfig?.height ?: 0)
                                    AppLog.info(
                                        "VideoDec",
                                        "首帧渲染成功: streamId=$activeStreamId, decoder=$codecName, size=${vw}x${vh}, elapsed=${firstFrameMs}ms, frame=$total"
                                    )
                                }
                            }
                        }
                        outIdx = c.dequeueOutputBuffer(bufferInfo, 0L)
                    }
                } catch (e: Exception) {
                    if (!pendingCodecReset.get() && activeSurface?.isValid == true) {
                        handleDecodeFailure("解码输出渲染异常: ${e.javaClass.simpleName}(${e.message})")
                    }
                }
            }

            val nowNs = SystemClock.elapsedRealtimeNanos()
            val winSec = (nowNs - statWinStartNs) / 1_000_000_000.0
            if (winSec >= 1.0) {
                val rxFrames = rxFrameCountWindow.getAndSet(0L)
                val rxBytes = rxBytesWindow.getAndSet(0L)
                val avgDecMs = if (decodeLatencySamples > 0) decodeLatencySumMs / decodeLatencySamples else 0.0
                val rxFps = rxFrames / winSec
                val decFps = decodedWindow / winSec
                val renFps = renderedWindow / winSec
                val rxMbps = (rxBytes * 8.0) / (winSec * 1_000_000.0)
                val vw = if (actualOutputWidth > 0) actualOutputWidth else (activeConfig?.width ?: 0)
                val vh = if (actualOutputHeight > 0) actualOutputHeight else (activeConfig?.height ?: 0)
                onStatsUpdated(
                    HeadunitVideoStats(
                        decoderName = codecName,
                        videoWidth = vw,
                        videoHeight = vh,
                        receiveFps = rxFps,
                        decodeFps = decFps,
                        renderFps = renFps,
                        receiveBitrateMbps = rxMbps,
                        avgDecodeMs = avgDecMs,
                        queueDepth = queue.size(),
                        droppedFrames = queue.totalDropped(),
                        decodeErrors = decodeErrorCount.get(),
                        totalRenderedFrames = totalRendered.get()
                    )
                )
                statLogTicks++
                if (statLogTicks % 5 == 0 && (rxFrames > 0 || renderedWindow > 0)) {
                    AppLog.info(
                        "VideoDec",
                        String.format(
                            java.util.Locale.US,
                            "解码统计 %dx%d | rx=%.1f dec=%.1f ren=%.1f fps | bitrate=%.2fMbps | avgDec=%.1fms | q=%d drop=%d err=%d total=%d",
                            vw, vh, rxFps, decFps, renFps, rxMbps, avgDecMs,
                            queue.size(), queue.totalDropped(), decodeErrorCount.get(), totalRendered.get()
                        )
                    )
                }
                statWinStartNs = nowNs
                decodedWindow = 0
                renderedWindow = 0
                decodeLatencySumMs = 0.0
                decodeLatencySamples = 0
                if (enqueueTimeByPts.size > 60) enqueueTimeByPts.clear()
            }
        }
        releaseCodecLocked()
    }

    private fun ensureCodecConfigured() {
        val surface = activeSurface ?: return
        if (!surface.isValid) return
        val cfg = activeConfig
        val w = cfg?.width?.takeIf { it > 0 } ?: 1280
        val h = cfg?.height?.takeIf { it > 0 } ?: 720
        val sps = cachedSps
        val pps = cachedPps
        if (sps == null && pps == null) return

        synchronized(codecLock) {
            if (codec != null && configuredWidth == w && configuredHeight == h) return
            releaseCodecInternal()
            val hwName = selectHardwareAvcDecoder()
            if (hwName == null) {
                val msg = "未找到可用的 H.264 硬件解码器（按规范不默认降级软件解码）"
                AppLog.error("VideoDec", msg)
                onDecoderError(msg)
                return
            }
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    if (sps != null) setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    if (pps != null) setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
                }
                val mc = MediaCodec.createByCodecName(hwName)
                mc.configure(format, surface, null, 0)
                mc.start()
                codec = mc
                codecName = hwName
                configuredWidth = w
                configuredHeight = h
                configuredSps = sps?.copyOf()
                configuredPps = pps?.copyOf()
                waitingForIdrAfterReset = true
                AppLog.info("VideoDec", "车机硬件解码器已启动: $hwName (${w}x${h}) -> SurfaceView 直出")
            } catch (e: Exception) {
                decodeErrorCount.incrementAndGet()
                val msg = "初始化硬件解码器 $hwName 失败 (${w}x${h}): ${e.message}"
                AppLog.error("VideoDec", msg, e)
                releaseCodecInternal()
                onDecoderError(msg)
            }
        }
    }

    private fun handleOutputFormatChanged(fmt: MediaFormat) {
        val w = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
        } else {
            fmt.getInteger(MediaFormat.KEY_WIDTH)
        }
        val h = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
        } else {
            fmt.getInteger(MediaFormat.KEY_HEIGHT)
        }
        if (w > 0 && h > 0 && (w != actualOutputWidth || h != actualOutputHeight)) {
            actualOutputWidth = w
            actualOutputHeight = h
            AppLog.info("VideoDec", "解码输出格式确定 (INFO_OUTPUT_FORMAT_CHANGED): 实际画面=${w}x${h}")
            onVideoSizeChanged(w, h)
        }
    }

    private fun handleDecodeFailure(reason: String) {
        decodeErrorCount.incrementAndGet()
        AppLog.warn("VideoDec", "$reason，重置解码器并请求关键帧")
        releaseCodecLocked()
        waitingForIdrAfterReset = true
        onRequestKeyFrame("解码异常恢复")
    }

    private fun releaseCodecLocked() {
        synchronized(codecLock) {
            releaseCodecInternal()
        }
    }

    private fun releaseCodecInternal() {
        val c = codec
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        configuredSps = null
        configuredPps = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun selectHardwareAvcDecoder(): String? {
        val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
        // 优先选择已实测通过的艾瑞泽8车机硬件解码器
        codecs.firstOrNull { it.name.equals(PREFERRED_DECODER, ignoreCase = true) }?.let { return it.name }
        // 其次选择其他硬件加速解码器（绝不默认降级软件解码）
        return codecs.firstOrNull { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true)
            }
        }?.name
    }

    companion object {
        const val PREFERRED_DECODER = "OMX.vpu.video_decoder.avc"
    }
}
