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

    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encodeThread: Thread? = null
    @Volatile private var encoderName: String = ""
    @Volatile private var currentWidth: Int = 0
    @Volatile private var currentHeight: Int = 0
    @Volatile private var startElapsedMs: Long = 0L

    private var lastSourceW = 0
    private var lastSourceH = 0
    private var displayListenerRegistered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (!running.get()) return
            val (w, h, _) = readRealDisplayMetrics()
            if ((w != lastSourceW || h != lastSourceH) && w > 0 && h > 0) {
                AppLog.info("VideoEnc", "检测到手机屏幕尺寸/方向变化: ${lastSourceW}x${lastSourceH} -> ${w}x${h}，触发编码重建")
                restartRequested.set(true)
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
        releasePipeline()
        try {
            encodeThread?.join(1_500L)
        } catch (_: InterruptedException) {
        }
        encodeThread = null
        AppLog.info("VideoEnc", "手机端 H.264 硬件编码器与 VirtualDisplay 已停止并释放")
    }

    private fun runEncodeLoop() {
        while (running.get()) {
            restartRequested.set(false)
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
                                if (!isConfig) {
                                    encodedFramesTotal.incrementAndGet()
                                    statWinFrames++
                                    if (isKey) keyFramesTotal.incrementAndGet()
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
                releasePipeline()
            }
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
            val codec = MediaCodec.createByCodecName(hwInfo.name)
            val configured = configureEncoderLowLatency(codec, targetW, targetH, preset.fps, preset.bitrateBps)
            if (!configured) {
                codec.release()
                onFatalError("硬件编码器 ${hwInfo.name} 配置失败 (${targetW}x${targetH})")
                return false
            }
            val surface = codec.createInputSurface()
            codec.start()

            val vd = mediaProjection.createVirtualDisplay(
                "ArrizoLinkCast",
                targetW,
                targetH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            encoder = codec
            inputSurface = surface
            virtualDisplay = vd
            encoderName = hwInfo.name
            currentWidth = targetW
            currentHeight = targetH

            AppLog.info(
                "VideoEnc",
                "H.264 硬件编码启动成功: encoder=$encoderName, size=${targetW}x${targetH}, fps=${preset.fps}, bitrate=${preset.bitrateBps / 1000}kbps, streamId=$streamId"
            )
            onConfigReady(
                VideoStreamConfig(
                    streamId = streamId,
                    width = targetW,
                    height = targetH,
                    fps = preset.fps,
                    bitrateBps = preset.bitrateBps,
                    encoderName = encoderName
                )
            )
            true
        } catch (e: Exception) {
            AppLog.error("VideoEnc", "初始化硬件编码器/VirtualDisplay 失败", e)
            releasePipeline()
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
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
            AppLog.warn("VideoEnc", "低延迟扩展参数不被编码器接受，回退基础硬编参数: ${e.message}")
            val fallbackFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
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

    private fun releasePipeline() {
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
