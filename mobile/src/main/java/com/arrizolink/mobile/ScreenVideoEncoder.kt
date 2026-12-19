package com.arrizolink.mobile

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import com.arrizolink.protocol.DataFrameType
import com.arrizolink.protocol.H264AnnexBHelper
import com.arrizolink.protocol.VideoFramePacket
import com.arrizolink.protocol.VideoPreset
import com.arrizolink.protocol.VideoSizeCalculator
import com.arrizolink.protocol.VideoStreamConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class MobileVideoStats(
    val encoderName: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val targetFps: Int = 0,
    val targetBitrateBps: Int = 0,
    val actualFps: Double = 0.0,
    val actualSendBitrateMbps: Double = 0.0,
    val avgEncodeMs: Double = 0.0,
    val encodedFrames: Long = 0L,
    val keyFrameCount: Long = 0L,
    val sendQueueDepth: Int = 0,
    val droppedFrames: Long = 0L,
    val streamingDurationSec: Long = 0L
)

/**
 * 手机端 H.264 硬件编码器（MediaProjection -> VirtualDisplay -> COLOR_FormatSurface -> MediaCodec）：
 * - 零 Bitmap 截图、零 ImageReader 拷贝、严禁降级到 CPU 软编码。
 * - 支持横竖屏旋转时重建编码器与 VirtualDisplay，保持手机原始宽高比与 16 像素对齐。
 * - 支持随时请求 IDR 关键帧（PARAMETER_KEY_REQUEST_SYNC_FRAME）。
 */
class ScreenVideoEncoder(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val preset: VideoPreset,
    private val streamId: Int,
    private val onConfigReady: (VideoStreamConfig) -> Unit,
    private val onFrameEncoded: (VideoFramePacket) -> Unit,
    private val onStatsUpdated: (MobileVideoStats) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val restartRequested = AtomicBoolean(false)
    private val sequenceGen = AtomicInteger(1)
    private val encodedFramesTotal = AtomicLong(0L)
    private val keyFramesTotal = AtomicLong(0L)
    private val pipelineLock = Any()

    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encodeThread: Thread? = null
    @Volatile private var encoderName: String = ""
    @Volatile private var currentWidth: Int = 0
    @Volatile private var currentHeight: Int = 0
    @Volatile private var startElapsedMs: Long = 0L

    @Volatile private var lastSourceW = 0
    @Volatile private var lastSourceH = 0
    @Volatile private var lastPipelineSetupMs = 0L
    // 缓存当前分辨率对应的最新 SPS/PPS，在每个 IDR 关键帧前附带下发，彻底消除控制/数据双通道乱序导致车机缺 CSD 冻屏
    @Volatile private var latestConfigData: ByteArray? = null
    private var displayListenerRegistered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (!running.get()) return
            val (w, h, _) = readRealDisplayMetrics()
            if (w <= 0 || h <= 0) return
            // 启动初期尺寸未初始化时不误触发；同一次旋转只触发一次重建请求，避免重复刷屏
            if (lastSourceW > 0 && lastSourceH > 0 && (w != lastSourceW || h != lastSourceH)) {
                if (restartRequested.compareAndSet(false, true)) {
                    AppLog.info("VideoEnc", "检测到手机屏幕尺寸/方向变化: ${lastSourceW}x${lastSourceH} -> ${w}x${h}，复用 VirtualDisplay 重建编码器")
                }
            }
        }
    }

    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        startElapsedMs = SystemClock.elapsedRealtime()
        registerDisplayListener()

        val thread = Thread({ runEncodeLoop() }, "ArrizoLink-VideoEnc")
        encodeThread = thread
        thread.start()
        return true
    }

    fun requestKeyFrame() {
        val codec = encoder ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
            AppLog.info("VideoEnc", "已向硬件编码器请求 IDR 关键帧")
        } catch (e: Exception) {
            AppLog.warn("VideoEnc", "请求 IDR 关键帧失败: ${e.message}")
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        unregisterDisplayListener()
        releaseAllResources()
        try {
            encodeThread?.join(1_500L)
        } catch (_: InterruptedException) {
        }
        encodeThread = null
        AppLog.info("VideoEnc", "手机端 H.264 硬件编码器与 VirtualDisplay 已停止并释放")
    }

    private fun runEncodeLoop() {
        try {
            var statReportTicks = 0
            while (running.get()) {
                val isRestart = restartRequested.getAndSet(false)
                if (isRestart) {
                    // 等待系统旋转动画与多次 onDisplayChanged 回调收敛后再重建一次
                    try {
                        Thread.sleep(180L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (!running.get()) break
                    restartRequested.set(false)
                }

                if (!setupPipeline()) {
                    running.set(false)
                    return
                }

                val codec = encoder ?: break
                val bufferInfo = MediaCodec.BufferInfo()
                var statWinStartMs = SystemClock.elapsedRealtime()
                var statWinFrames = 0
                var statWinBytes = 0L
                var statWinEncodeUs = 0L

                try {
                    while (running.get() && !restartRequested.get()) {
                        val pollStartNs = SystemClock.elapsedRealtimeNanos()
                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, 25_000L)
                        when {
                            outIdx >= 0 -> {
                                val outBuf = codec.getOutputBuffer(outIdx)
                                if (outBuf != null && bufferInfo.size > 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val raw = ByteArray(bufferInfo.size)
                                    outBuf.get(raw)
                                    val annexB = H264AnnexBHelper.ensureAnnexBStartCode(raw)
                                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val frameType = when {
                                        isConfig -> DataFrameType.VIDEO_CONFIG_DATA
                                        isKey -> DataFrameType.VIDEO_FRAME_IDR
                                        else -> DataFrameType.VIDEO_FRAME_DELTA
                                    }
                                    if (isConfig) {
                                        latestConfigData = annexB
                                    } else {
                                        encodedFramesTotal.incrementAndGet()
                                        statWinFrames++
                                        if (isKey) {
                                            keyFramesTotal.incrementAndGet()
                                            // 在每个 IDR 关键帧前附带下发一次最新 SPS/PPS（约 31B），确保旋转/恢复零冻屏
                                            latestConfigData?.let { csd ->
                                                onFrameEncoded(
                                                    VideoFramePacket(
                                                        streamId = streamId,
                                                        frameType = DataFrameType.VIDEO_CONFIG_DATA,
                                                        sequence = sequenceGen.getAndIncrement(),
                                                        ptsUs = 0L,
                                                        data = csd
                                                    )
                                                )
                                            }
                                        }
                                    }
                                    statWinBytes += annexB.size
                                    val encUs = (SystemClock.elapsedRealtimeNanos() - pollStartNs) / 1000L
                                    statWinEncodeUs += encUs

                                    onFrameEncoded(
                                        VideoFramePacket(
                                            streamId = streamId,
                                            frameType = frameType,
                                            sequence = sequenceGen.getAndIncrement(),
                                            ptsUs = bufferInfo.presentationTimeUs,
                                            data = annexB
                                        )
                                    )
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val fmt = codec.outputFormat
                                val csd0 = fmt.getByteBuffer("csd-0")
                                val csd1 = fmt.getByteBuffer("csd-1")
                                if (csd0 != null) {
                                    val sps = copyByteBuffer(csd0)
                                    val pps = csd1?.let { copyByteBuffer(it) } ?: ByteArray(0)
                                    val combined = ByteArray(sps.size + pps.size)
                                    System.arraycopy(sps, 0, combined, 0, sps.size)
                                    System.arraycopy(pps, 0, combined, sps.size, pps.size)
                                    latestConfigData = combined
                                    onFrameEncoded(
                                        VideoFramePacket(
                                            streamId = streamId,
                                            frameType = DataFrameType.VIDEO_CONFIG_DATA,
                                            sequence = sequenceGen.getAndIncrement(),
                                            ptsUs = 0L,
                                            data = combined
                                        )
                                    )
                                }
                            }
                        }

                        val nowMs = SystemClock.elapsedRealtime()
                        val winMs = nowMs - statWinStartMs
                        if (winMs >= 1_000L) {
                            val fps = statWinFrames * 1000.0 / winMs
                            val mbps = (statWinBytes * 8.0) / (winMs / 1000.0) / 1_000_000.0
                            val avgEncMs = if (statWinFrames > 0) (statWinEncodeUs / 1000.0) / statWinFrames else 0.0
                            onStatsUpdated(
                                MobileVideoStats(
                                    encoderName = encoderName,
                                    width = currentWidth,
                                    height = currentHeight,
                                    targetFps = preset.fps,
                                    targetBitrateBps = preset.bitrateBps,
                                    actualFps = fps,
                                    actualSendBitrateMbps = mbps,
                                    avgEncodeMs = avgEncMs,
                                    encodedFrames = encodedFramesTotal.get(),
                                    keyFrameCount = keyFramesTotal.get(),
                                    streamingDurationSec = (nowMs - startElapsedMs) / 1000L
                                )
                            )
                            statReportTicks++
                            if (statReportTicks % 5 == 0) {
                                AppLog.info(
                                    "VideoEnc",
                                    String.format(
                                        java.util.Locale.US,
                                        "编码统计 %dx%d | fps=%.1f/%d | bitrate=%.2fMbps | frames=%d | idr=%d",
                                        currentWidth, currentHeight, fps, preset.fps, mbps,
                                        encodedFramesTotal.get(), keyFramesTotal.get()
                                    )
                                )
                            }
                            statWinStartMs = nowMs
                            statWinFrames = 0
                            statWinBytes = 0L
                            statWinEncodeUs = 0L
                        }
                    }
                } catch (e: Exception) {
                    if (running.get() && !restartRequested.get()) {
                        AppLog.error("VideoEnc", "H.264 硬件编码运行异常", e)
                        onFatalError("硬件编码异常: ${e.message}")
                        running.set(false)
                    }
                } finally {
                    // 仅释放编码器与输入 Surface，保留 VirtualDisplay 供旋转重建时 resize + setSurface 复用
                    // （Android 14/15/16 严禁对同一 MediaProjection 多次调用 createVirtualDisplay）
                    releaseEncoderOnly()
                }
            }
        } finally {
            releaseAllResources()
        }
    }

    private fun setupPipeline(): Boolean {
        val hwInfo = selectHardwareAvcEncoder()
        if (hwInfo == null) {
            val msg = "未找到可用的 H.264 硬件编码器（按 P03 约束不降级为 CPU 软编码）"
            AppLog.error("VideoEnc", msg)
            onFatalError(msg)
            return false
        }

        val (srcW, srcH, dpi) = readRealDisplayMetrics()
        lastSourceW = srcW
        lastSourceH = srcH
        var (targetW, targetH) = VideoSizeCalculator.computeAlignedSize(srcW, srcH, preset, alignment = 16)

        // 按实际编码器能力做安全夹紧，不支持的参数合理降级并记录
        val vcaps = try {
            hwInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
        } catch (_: Exception) {
            null
        }
        if (vcaps != null && !vcaps.isSizeSupported(targetW, targetH)) {
            val fallback = VideoSizeCalculator.computeAlignedSize(srcW, srcH, VideoPreset.P480, alignment = 16)
            AppLog.warn("VideoEnc", "编码器 ${hwInfo.name} 不支持 ${targetW}x${targetH}，降级为 ${fallback.first}x${fallback.second}")
            targetW = fallback.first
            targetH = fallback.second
        }

        return try {
            latestConfigData = null
            // 2.4GHz 热点实测上限 ~6Mbps：1080p 采用 4.5Mbps CBR 封顶，避免高通 VBR 拖动突发 11~18Mbps 堵死链路
            val effectiveBitrateBps = if (preset == VideoPreset.P1080) {
                minOf(preset.bitrateBps, 4_500_000)
            } else {
                preset.bitrateBps
            }
            val codec = MediaCodec.createByCodecName(hwInfo.name)
            val configured = configureEncoderLowLatency(codec, targetW, targetH, preset.fps, effectiveBitrateBps)
            if (!configured) {
                codec.release()
                onFatalError("硬件编码器 ${hwInfo.name} 配置失败 (${targetW}x${targetH})")
                return false
            }
            val surface = codec.createInputSurface()
            codec.start()

            // Android 14/15/16 严禁同一 MediaProjection 多次 createVirtualDisplay：
            // 首次创建 VirtualDisplay，后续横竖屏旋转重建编码器时直接 resize + setSurface 复用。
            val vd = synchronized(pipelineLock) {
                val existing = virtualDisplay
                if (existing == null) {
                    mediaProjection.createVirtualDisplay(
                        "ArrizoLinkCast",
                        targetW,
                        targetH,
                        dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface,
                        null,
                        null
                    ).also { virtualDisplay = it }
                } else {
                    existing.resize(targetW, targetH, dpi)
                    existing.surface = surface
                    existing
                }
            }

            encoder = codec
            inputSurface = surface
            virtualDisplay = vd
            encoderName = hwInfo.name
            currentWidth = targetW
            currentHeight = targetH
            lastPipelineSetupMs = SystemClock.elapsedRealtime()

            AppLog.info(
                "VideoEnc",
                "H.264 硬件编码启动成功: encoder=$encoderName, size=${targetW}x${targetH}, fps=${preset.fps}, bitrate=${effectiveBitrateBps / 1000}kbps(CBR), streamId=$streamId"
            )
            onConfigReady(
                VideoStreamConfig(
                    streamId = streamId,
                    width = targetW,
                    height = targetH,
                    fps = preset.fps,
                    bitrateBps = effectiveBitrateBps,
                    encoderName = encoderName
                )
            )
            true
        } catch (e: Exception) {
            AppLog.error("VideoEnc", "初始化硬件编码器/VirtualDisplay 失败", e)
            releaseAllResources()
            onFatalError("启动硬件编码失败: ${e.message}")
            false
        }
    }

    private fun configureEncoderLowLatency(
        codec: MediaCodec,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ): Boolean {
        val baseFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // 3 秒 GOP 配合按需 IDR 请求，显著降低地图拖动时的码率突发峰值
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
            // 无线 2.4GHz 优先使用 CBR 恒定码率，防止高通 VBR 突发 10~18Mbps 堵塞 TCP
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            // 关键：限制 VirtualDisplay 输入帧率，避免 90/120Hz 高刷手机向编码器灌入 60fps 导致码率飙升冲爆 2.4GHz 带宽
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        return try {
            codec.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            true
        } catch (e: Exception) {
            AppLog.warn("VideoEnc", "CBR/低延迟扩展参数不被编码器接受，回退基础硬编参数: ${e.message}")
            val fallbackFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                }
            }
            try {
                codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                true
            } catch (e2: Exception) {
                AppLog.error("VideoEnc", "基础硬编配置也失败", e2)
                false
            }
        }
    }

    private fun selectHardwareAvcEncoder(): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val hwEncoders = all.filter { info ->
            info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        return hwEncoders.firstOrNull { it.name.startsWith("c2.", ignoreCase = true) }
            ?: hwEncoders.firstOrNull()
    }

    private fun readRealDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = context.resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), dm.densityDpi.coerceAtLeast(160))
        } else {
            val out = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(out)
            Triple(out.widthPixels, out.heightPixels, out.densityDpi.coerceAtLeast(160))
        }
    }

    private fun copyByteBuffer(buf: java.nio.ByteBuffer): ByteArray {
        val dup = buf.duplicate()
        dup.rewind()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun registerDisplayListener() {
        if (!displayListenerRegistered) {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, null)
            displayListenerRegistered = true
        }
    }

    private fun unregisterDisplayListener() {
        if (displayListenerRegistered) {
            try {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                dm.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            displayListenerRegistered = false
        }
    }

    /**
     * 仅停止并释放 MediaCodec 与旧 InputSurface，解绑但不销毁 VirtualDisplay，
     * 供横竖屏切换时通过 resize + setSurface 无缝重建编码管线。
     */
    private fun releaseEncoderOnly() {
        synchronized(pipelineLock) {
            try {
                virtualDisplay?.surface = null
            } catch (_: Exception) {
            }
            try {
                encoder?.stop()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            encoder = null
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            inputSurface = null
        }
    }

    /**
     * 会话彻底结束时释放全部采集与编码资源（含 VirtualDisplay）。
     */
    private fun releaseAllResources() {
        synchronized(pipelineLock) {
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null
            try {
                encoder?.stop()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            encoder = null
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            inputSurface = null
        }
    }
}
