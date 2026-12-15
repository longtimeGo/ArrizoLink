package com.arrizolink.headunit

import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车机本地 H.264 解码实测结果（严格区分于 MediaCodecList 的“声明支持”）。
 */
data class H264DecodeTestResult(
    val executed: Boolean,
    val success: Boolean,
    val modeLabel: String,
    val sourceGenerator: String,
    val videoWidth: Int,
    val videoHeight: Int,
    val decoderName: String,
    val isHardwareDecoder: Boolean?,
    val stepCreated: Boolean,
    val stepConfigured: Boolean,
    val stepStarted: Boolean,
    val framesInput: Int,
    val framesDecodedAndRendered: Int,
    val stepStoppedAndReleased: Boolean,
    val elapsedMs: Long,
    val errorMessage: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("executed", executed)
        put("success", success)
        put("modeLabel", modeLabel)
        put("sourceGenerator", sourceGenerator)
        put("videoSize", "${videoWidth}x${videoHeight}")
        put("decoderName", decoderName)
        put("isHardwareDecoder", isHardwareDecoder)
        put("stepCreated", stepCreated)
        put("stepConfigured", stepConfigured)
        put("stepStarted", stepStarted)
        put("framesInput", framesInput)
        put("framesDecodedAndRendered", framesDecodedAndRendered)
        put("stepStoppedAndReleased", stepStoppedAndReleased)
        put("elapsedMs", elapsedMs)
        put("errorMessage", errorMessage ?: "")
    }

    fun toSummaryText(): String {
        if (!executed) return "尚未运行本地 H.264 解码实测"
        val status = if (success) "通过" else "失败"
        val hw = when (isHardwareDecoder) {
            true -> "硬件解码器"
            false -> "软件解码器"
            null -> "未知类型"
        }
        return buildString {
            append("实测结果: $status ($modeLabel) | 解码器: $decoderName ($hw)\n")
            append("素材来源: $sourceGenerator (${videoWidth}x${videoHeight}) | ")
            append("送入帧: $framesInput / 渲染帧: $framesDecodedAndRendered | 耗时: ${elapsedMs}ms\n")
            append("生命周期: 创建=$stepCreated, 配置=$stepConfigured, 启动=$stepStarted, 释放=$stepStoppedAndReleased")
            if (!errorMessage.isNullOrBlank()) {
                append("\n错误: $errorMessage")
            }
        }
    }
}

data class EncodedSample(
    val data: ByteArray,
    val presentationTimeUs: Long,
    val flags: Int
)

data class TestH264Stream(
    val width: Int,
    val height: Int,
    val sourceLabel: String,
    val csd0: ByteArray?,
    val csd1: ByteArray?,
    val samples: List<EncodedSample>
)

/**
 * 车机本地 H.264 解码实测器：
 * 1. 优先用本机 MediaCodec H.264 编码器即时生成 640x360 动态彩条测试码流（合法自生成，无需外部版权视频）。
 * 2. 若本机无可用编码器，则回退到纯 Kotlin 构造的标准 H.264 Baseline Annex-B I_PCM 帧流。
 * 3. 完整验证 MediaCodec 创建、配置、启动、解码渲染到 SurfaceView、正常停止释放及错误处理。
 */
class H264LocalDecodeTester {

    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    fun runTest(
        surface: Surface,
        preferHardware: Boolean,
        onProgress: (String) -> Unit
    ): H264DecodeTestResult {
        cancelled.set(false)
        val startMs = SystemClock.elapsedRealtime()
        val modeLabel = if (preferHardware) "硬解优先" else "系统默认解码"

        if (!surface.isValid) {
            return H264DecodeTestResult(
                executed = true,
                success = false,
                modeLabel = modeLabel,
                sourceGenerator = "未生成",
                videoWidth = 0,
                videoHeight = 0,
                decoderName = "未创建",
                isHardwareDecoder = null,
                stepCreated = false,
                stepConfigured = false,
                stepStarted = false,
                framesInput = 0,
                framesDecodedAndRendered = 0,
                stepStoppedAndReleased = true,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                errorMessage = "SurfaceView 尚未就绪或已销毁"
            )
        }

        // 1. 生成自制合法 H.264 测试码流
        onProgress("正在生成本地 H.264 测试素材...")
        val stream = generateWithMediaCodecEncoder(onProgress)
            ?: buildSyntheticBaselineStream().also {
                AppLog.warn("H264Test", "本机 H.264 编码器不可用，回退至纯 Kotlin 合成 H.264 码流")
            }

        if (cancelled.get()) {
            return cancelledResult(modeLabel, stream, startMs)
        }

        // 2. 选择目标解码器
        var decoder: MediaCodec? = null
        var decoderName = "未知"
        var isHw: Boolean? = null
        var created = false
        var configured = false
        var started = false
        var released = false
        var framesInput = 0
        var framesRendered = 0
        var errorMsg: String? = null

        try {
            val selectedInfo = selectAvcDecoder(preferHardware)
            decoder = if (selectedInfo != null) {
                decoderName = selectedInfo.name
                isHw = selectedInfo.isHardwareAccelerated
                MediaCodec.createByCodecName(selectedInfo.name)
            } else {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                    decoderName = it.name
                    isHw = findHardwareFlagByName(it.name)
                }
            }
            created = true
            onProgress("已创建解码器: $decoderName，正在配置...")
            AppLog.info("H264Test", "创建解码器成功: $decoderName (hw=$isHw)")

            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                stream.width,
                stream.height
            )
            stream.csd0?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            stream.csd1?.let { format.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }

            decoder.configure(format, surface, null, 0)
            configured = true

            decoder.start()
            started = true
            onProgress("解码器已启动，正在渲染到 SurfaceView...")

            val bufferInfo = MediaCodec.BufferInfo()
            var sampleIndex = 0
            var inputDone = false
            var outputDone = false
            val decodeDeadlineMs = SystemClock.elapsedRealtime() + 12_000L

            while (!outputDone && !cancelled.get() && SystemClock.elapsedRealtime() < decodeDeadlineMs) {
                // 送入码流数据
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val inBuf = decoder.getInputBuffer(inIndex)
                        if (sampleIndex < stream.samples.size && inBuf != null) {
                            val sample = stream.samples[sampleIndex++]
                            inBuf.clear()
                            inBuf.put(sample.data)
                            decoder.queueInputBuffer(
                                inIndex,
                                0,
                                sample.data.size,
                                sample.presentationTimeUs,
                                sample.flags
                            )
                            framesInput++
                        } else {
                            decoder.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        }
                    }
                }

                // 取出解码帧并直接渲染到 SurfaceView
                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 15_000L)
                when {
                    outIndex >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val shouldRender = bufferInfo.size > 0 && surface.isValid
                        decoder.releaseOutputBuffer(outIndex, shouldRender)
                        if (shouldRender) {
                            framesRendered++
                            if (framesRendered == 1 || framesRendered % 5 == 0) {
                                onProgress("正在解码渲染: 第 $framesRendered / ${stream.samples.size} 帧 ($decoderName)")
                            }
                            // 轻微节流让肉眼清晰看到测试彩条与移动方块动画
                            SystemClock.sleep(28L)
                        }
                        if (isEos) {
                            outputDone = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        AppLog.info("H264Test", "解码输出格式变更: ${decoder.outputFormat}")
                    }
                }
            }

            if (cancelled.get()) {
                errorMsg = "用户或界面生命周期主动停止测试"
            } else if (framesRendered <= 0) {
                errorMsg = "解码器未输出任何可渲染帧（送入 $framesInput 帧，超时或码流不被当前解码器接受）"
            }
        } catch (e: MediaCodec.CodecException) {
            errorMsg = "CodecException: ${e.diagnosticInfo} (${e.message})"
            AppLog.error("H264Test", errorMsg, e)
        } catch (e: Exception) {
            errorMsg = "${e.javaClass.simpleName}: ${e.message}"
            AppLog.error("H264Test", "H.264 解码实测异常", e)
        } finally {
            try {
                if (started) {
                    decoder?.stop()
                }
            } catch (e: Exception) {
                AppLog.error("H264Test", "停止解码器异常", e)
            }
            try {
                decoder?.release()
                released = true
            } catch (e: Exception) {
                AppLog.error("H264Test", "释放解码器异常", e)
            }
        }

        val success = created && configured && started && framesRendered > 0 && released && errorMsg == null
        val elapsed = SystemClock.elapsedRealtime() - startMs
        AppLog.info(
            "H264Test",
            "本地 H.264 实测结束: success=$success, codec=$decoderName, rendered=$framesRendered/$framesInput, elapsed=${elapsed}ms"
        )
        return H264DecodeTestResult(
            executed = true,
            success = success,
            modeLabel = modeLabel,
            sourceGenerator = stream.sourceLabel,
            videoWidth = stream.width,
            videoHeight = stream.height,
            decoderName = decoderName,
            isHardwareDecoder = isHw,
            stepCreated = created,
            stepConfigured = configured,
            stepStarted = started,
            framesInput = framesInput,
            framesDecodedAndRendered = framesRendered,
            stepStoppedAndReleased = released,
            elapsedMs = elapsed,
            errorMessage = errorMsg
        )
    }

    private fun cancelledResult(
        modeLabel: String,
        stream: TestH264Stream,
        startMs: Long
    ): H264DecodeTestResult = H264DecodeTestResult(
        executed = true,
        success = false,
        modeLabel = modeLabel,
        sourceGenerator = stream.sourceLabel,
        videoWidth = stream.width,
        videoHeight = stream.height,
        decoderName = "已取消",
        isHardwareDecoder = null,
        stepCreated = false,
        stepConfigured = false,
        stepStarted = false,
        framesInput = 0,
        framesDecodedAndRendered = 0,
        stepStoppedAndReleased = true,
        elapsedMs = SystemClock.elapsedRealtime() - startMs,
        errorMessage = "测试在启动前已取消"
    )

    private fun selectAvcDecoder(preferHardware: Boolean): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val avcDecoders = all.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        return if (preferHardware) {
            avcDecoders.firstOrNull { it.isHardwareAccelerated } ?: avcDecoders.firstOrNull()
        } else {
            null
        }
    }

    private fun findHardwareFlagByName(codecName: String): Boolean? {
        return try {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .firstOrNull { it.name == codecName }
                ?.isHardwareAccelerated
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 使用本机 MediaCodec H.264 编码器生成 640x360、45 帧动态彩条测试码流。
     */
    private fun generateWithMediaCodecEncoder(onProgress: (String) -> Unit): TestH264Stream? {
        val width = 640
        val height = 360
        val totalFrames = 45
        val frameDurationUs = 33_333L
        var encoder: MediaCodec? = null
        var inputSurface: Surface? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_200_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()

            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 34f
                isFakeBoldText = true
            }
            val barColors = intArrayOf(
                Color.rgb(30, 64, 175),
                Color.rgb(15, 118, 110),
                Color.rgb(180, 83, 9),
                Color.rgb(153, 27, 27),
                Color.rgb(88, 28, 135),
                Color.rgb(30, 41, 59)
            )

            var csd0: ByteArray? = null
            var csd1: ByteArray? = null
            val samples = mutableListOf<EncodedSample>()
            val info = MediaCodec.BufferInfo()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                val timeoutUs = if (endOfStream) 20_000L else 5_000L
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = encoder.outputFormat
                            outFmt.getByteBuffer("csd-0")?.let { csd0 = copyByteBuffer(it) }
                            outFmt.getByteBuffer("csd-1")?.let { csd1 = copyByteBuffer(it) }
                        }
                        outIdx >= 0 -> {
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (isConfig) {
                                    if (csd0 == null) csd0 = bytes
                                } else {
                                    samples.add(
                                        EncodedSample(
                                            data = bytes,
                                            presentationTimeUs = info.presentationTimeUs,
                                            flags = info.flags
                                        )
                                    )
                                }
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            for (frame in 0 until totalFrames) {
                if (cancelled.get()) break
                val canvas = inputSurface.lockCanvas(null)
                try {
                    val barW = width.toFloat() / barColors.size
                    for (i in barColors.indices) {
                        paint.color = barColors[(i + frame / 8) % barColors.size]
                        canvas.drawRect(i * barW, 0f, (i + 1) * barW, height.toFloat(), paint)
                    }
                    // 底部进度条与移动滑块，便于肉眼确认连续解码无卡死
                    paint.color = Color.argb(180, 10, 15, 25)
                    canvas.drawRect(0f, height - 96f, width.toFloat(), height.toFloat(), paint)
                    val boxX = (frame.toFloat() / totalFrames) * (width - 80f)
                    paint.color = Color.rgb(56, 189, 248)
                    canvas.drawRect(boxX, height - 42f, boxX + 80f, height - 16f, paint)
                    canvas.drawText(
                        String.format(Locale.US, "ArrizoLink H.264 TEST #%02d/%02d", frame + 1, totalFrames),
                        24f,
                        height - 54f,
                        textPaint
                    )
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drainEncoder(false)
                if (frame % 15 == 0) {
                    onProgress("正在生成测试码流: ${frame + 1}/$totalFrames 帧")
                }
            }
            drainEncoder(true)

            if (samples.isEmpty()) {
                null
            } else {
                // 重新分配单调递增 PTS，确保解码端时序规整
                val normalized = samples.mapIndexed { index, s ->
                    s.copy(presentationTimeUs = index * frameDurationUs)
                }
                TestH264Stream(
                    width = width,
                    height = height,
                    sourceLabel = "本机 MediaCodec 编码自生成 (${encoder.name})",
                    csd0 = csd0,
                    csd1 = csd1,
                    samples = normalized
                )
            }
        } catch (e: Exception) {
            AppLog.warn("H264Test", "编码生成测试素材失败: ${e.message}")
            null
        } finally {
            try {
                encoder?.stop()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun copyByteBuffer(buffer: ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        dup.rewind()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        return bytes
    }

    companion object {
        /**
         * 兜底方案：纯 Kotlin 构造的标准 H.264 Baseline Profile Annex-B 极简测试流（160x96，I_PCM 宏块）。
         * 同时便于 JVM 单元测试验证 Annex-B NAL 构造与拆分逻辑。
         */
        fun buildSyntheticBaselineStream(frameCount: Int = 16): TestH264Stream {
            val width = 160
            val height = 96
            val sps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01,
                0x67, 0x42, 0xC0.toByte(), 0x1E,
                0xDA.toByte(), 0x02, 0x80.toByte(), 0xF6.toByte(), 0x40
            )
            val pps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01,
                0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
            )

            val samples = (0 until frameCount).map { idx ->
                val yVal = (40 + (idx * 12) % 180).toByte()
                val uVal = (90 + (idx * 8) % 80).toByte()
                val vVal = (160 - (idx * 6) % 80).toByte()
                val idr = buildMinimalIdrFrame(width / 16, height / 16, yVal, uVal, vVal, idx)
                EncodedSample(
                    data = idr,
                    presentationTimeUs = idx * 33_333L,
                    flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                )
            }
            return TestH264Stream(
                width = width,
                height = height,
                sourceLabel = "纯 Kotlin 合成 H.264 Baseline 兜底码流",
                csd0 = sps,
                csd1 = pps,
                samples = samples
            )
        }

        private fun buildMinimalIdrFrame(
            mbWidth: Int,
            mbHeight: Int,
            yVal: Byte,
            uVal: Byte,
            vVal: Byte,
            idrPicId: Int
        ): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65))
            val bw = BitWriter()
            // first_mb_in_slice = 0, slice_type = 7 (I), pic_parameter_set_id = 0
            bw.writeUe(0)
            bw.writeUe(7)
            bw.writeUe(0)
            // frame_num (4 bits, log2_max_frame_num_minus4 = 0)
            bw.writeBits(0, 4)
            // idr_pic_id
            bw.writeUe(idrPicId % 16)
            // pic_order_cnt_lsb (4 bits)
            bw.writeBits(0, 4)
            // dec_ref_pic_marking: no_output_of_prior_pics=0, long_term_reference_flag=0
            bw.writeBits(0, 2)
            // slice_qp_delta = 0
            bw.writeSe(0)

            val totalMb = mbWidth * mbHeight
            for (mb in 0 until totalMb) {
                // mb_type = 25 (I_PCM)
                bw.writeUe(25)
                bw.alignToByte()
                repeat(256) { bw.writeByte(yVal) }
                repeat(64) { bw.writeByte(uVal) }
                repeat(64) { bw.writeByte(vVal) }
            }
            // rbsp_trailing_bits
            bw.writeBits(1, 1)
            bw.alignToByte()

            val rbsp = bw.toByteArray()
            // 添加防竞争字节 0x03（EBSP 封装）
            var zeros = 0
            for (b in rbsp) {
                val ub = b.toInt() and 0xFF
                if (zeros == 2 && ub <= 3) {
                    out.write(0x03)
                    zeros = 0
                }
                out.write(ub)
                zeros = if (ub == 0) zeros + 1 else 0
            }
            return out.toByteArray()
        }

        /**
         * 解析 Annex-B 码流中的起始码位置（00 00 01 或 00 00 00 01），返回各 NAL 类型列表。
         */
        fun extractAnnexBNalTypes(data: ByteArray): List<Int> {
            val result = mutableListOf<Int>()
            var i = 0
            while (i + 3 < data.size) {
                val isStart4 = i + 4 < data.size &&
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
                val isStart3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte()
                if (isStart4) {
                    result.add(data[i + 4].toInt() and 0x1F)
                    i += 4
                } else if (isStart3) {
                    result.add(data[i + 3].toInt() and 0x1F)
                    i += 3
                } else {
                    i++
                }
            }
            return result
        }
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var currentByte = 0
        private var bitCount = 0

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                val bit = (value ushr i) and 1
                currentByte = (currentByte shl 1) or bit
                bitCount++
                if (bitCount == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitCount = 0
                }
            }
        }

        fun writeUe(value: Int) {
            val codeNum = value + 1
            var leadingZeros = 0
            var tmp = codeNum
            while (tmp > 1) {
                tmp = tmp ushr 1
                leadingZeros++
            }
            writeBits(0, leadingZeros)
            writeBits(codeNum, leadingZeros + 1)
        }

        fun writeSe(value: Int) {
            val mapped = if (value <= 0) -2 * value else 2 * value - 1
            writeUe(mapped)
        }

        fun alignToByte() {
            if (bitCount > 0) {
                currentByte = currentByte shl (8 - bitCount)
                out.write(currentByte)
                currentByte = 0
                bitCount = 0
            }
        }

        fun writeByte(b: Byte) {
            alignToByte()
            out.write(b.toInt() and 0xFF)
        }

        fun toByteArray(): ByteArray {
            alignToByte()
            return out.toByteArray()
        }
    }
}
