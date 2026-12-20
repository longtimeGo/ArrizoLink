package com.arrizolink.headunit

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class MicSelfTestResult(
    val success: Boolean,
    val audioSourceName: String,
    val peakAmplitude: Int,
    val rmsDb: Double,
    val bytesRead: Int,
    val message: String
)

/**
 * 车机端实验性 CarLife 顶棚麦克风采集器（16kHz / 单声道 / 16-bit LE PCM -> 9242 通道）：
 *
 * 防干扰安全设计：
 * 1. 默认关闭，仅在用户主动开启开关且授予 RECORD_AUDIO 权限后，收到手机端 0x10024（主动语音识别）才启动；
 * 2. 忽略 0x10022（持续热词唤醒），绝不常驻占用麦克风，避免与奇瑞原厂“你好小奇”冲突；
 * 3. 若当前正处于蓝牙通话（MODE_IN_CALL / MODE_IN_COMMUNICATION / MODE_RINGTONE），直接拒绝录音不干扰通话；
 * 4. 录音期间申请瞬态语音焦点自动暂停/压低音乐，结束或异常时立即释放 AudioRecord 与焦点；
 * 5. 内置 15 秒硬超时保护，防止丢失结束指令导致麦克风被长期占用。
 */
class CarLifeVoiceRecorder(private val context: Context) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val recording = AtomicBoolean(false)
    private val stateLock = Any()

    private var recordThread: Thread? = null
    private var activeRecorder: AudioRecord? = null
    private var vrFocusRequest: AudioFocusRequest? = null

    fun isRecording(): Boolean = recording.get()

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * 启动一次按需语音识别录音，每采集到 1024B（32ms）PCM 数据即通过 onPcmChunk 回调上送。
     */
    @SuppressLint("MissingPermission")
    fun start(
        onPcmChunk: (ByteArray) -> Unit,
        onFinished: (reason: String, interrupted: Boolean) -> Unit = { _, _ -> }
    ): Boolean {
        if (!hasRecordPermission()) {
            AppLog.warn("CarLifeMic", "未授予 RECORD_AUDIO 权限，无法开启车机麦克风")
            return false
        }
        if (isPhoneCallActive()) {
            AppLog.info("CarLifeMic", "检测到当前处于通话/振铃状态，跳过车机麦克风录音以免干扰蓝牙通话")
            return false
        }
        if (!recording.compareAndSet(false, true)) {
            AppLog.info("CarLifeMic", "车机麦克风已在录音中，忽略重复启动")
            return true
        }

        val thread = Thread({
            var recorder: AudioRecord? = null
            var finishReason = "正常结束"
            var interruptedByError = false
            try {
                requestVoiceFocus()
                val created = createBestAudioRecord()
                if (created == null) {
                    finishReason = "无法初始化车机 AudioRecord（可能被原厂语音占用）"
                    interruptedByError = true
                    AppLog.warn("CarLifeMic", finishReason)
                    return@Thread
                }
                val (audioRecord, sourceName) = created
                recorder = audioRecord
                synchronized(stateLock) { activeRecorder = audioRecord }

                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    finishReason = "AudioRecord.startRecording 未进入录音态 (source=$sourceName)"
                    interruptedByError = true
                    AppLog.warn("CarLifeMic", finishReason)
                    return@Thread
                }

                AppLog.info("CarLifeMic", "车机麦克风启动录音: ${SAMPLE_RATE}Hz 1ch 16bit (source=$sourceName)")
                val chunkBuf = ByteArray(CHUNK_BYTES)
                val startElapsed = SystemClock.elapsedRealtime()
                var lastLogElapsed = startElapsed
                var totalBytes = 0L
                var windowPeak = 0

                while (recording.get()) {
                    val elapsed = SystemClock.elapsedRealtime() - startElapsed
                    if (elapsed >= MAX_RECORD_DURATION_MS) {
                        finishReason = "达到 15 秒安全时长上限自动停止"
                        AppLog.info("CarLifeMic", finishReason)
                        break
                    }
                    if (isPhoneCallActive()) {
                        finishReason = "检测到蓝牙来电/通话，立即释放麦克风"
                        interruptedByError = true
                        AppLog.info("CarLifeMic", finishReason)
                        break
                    }
                    val n = audioRecord.read(chunkBuf, 0, chunkBuf.size)
                    if (n > 0) {
                        val copy = if (n == chunkBuf.size) chunkBuf.copyOf() else chunkBuf.copyOf(n)
                        totalBytes += n
                        val peak = computePeakAmplitude(copy)
                        if (peak > windowPeak) windowPeak = peak
                        onPcmChunk(copy)

                        val now = SystemClock.elapsedRealtime()
                        if (now - lastLogElapsed >= 1_000L) {
                            val rmsDb = computeRmsDb(copy)
                            AppLog.info(
                                "CarLifeMic",
                                "车机收音中: 已发送 ${totalBytes}B | 峰值=$windowPeak | RMS=${String.format(java.util.Locale.US, "%.1f", rmsDb)}dB"
                            )
                            lastLogElapsed = now
                            windowPeak = 0
                        }
                    } else if (n < 0) {
                        finishReason = "AudioRecord.read 返回错误码: $n"
                        interruptedByError = true
                        AppLog.warn("CarLifeMic", finishReason)
                        break
                    }
                }
                AppLog.info("CarLifeMic", "车机麦克风录音结束: $finishReason (累计 ${totalBytes}B)")
            } catch (e: Exception) {
                finishReason = "录音线程异常: ${e.message}"
                interruptedByError = true
                AppLog.warn("CarLifeMic", finishReason)
            } finally {
                recording.set(false)
                synchronized(stateLock) {
                    if (activeRecorder === recorder) {
                        activeRecorder = null
                    }
                }
                releaseAudioRecordSafe(recorder)
                abandonVoiceFocus()
                onFinished(finishReason, interruptedByError)
            }
        }, "ArrizoLink-CarLifeMic").apply {
            isDaemon = true
        }
        synchronized(stateLock) { recordThread = thread }
        thread.start()
        return true
    }

    fun stop(reason: String = "主动停止") {
        val wasRecording = recording.getAndSet(false)
        val rec: AudioRecord?
        val thr: Thread?
        synchronized(stateLock) {
            rec = activeRecorder
            thr = recordThread
            recordThread = null
        }
        if (wasRecording) {
            AppLog.info("CarLifeMic", "停止车机麦克风录音: $reason")
        }
        // 主动调用 stop 并立即归还 bus=1 语音焦点，避免紧随其后的小V下行播报（bus=3）短暂被拒
        runCatching { rec?.stop() }
        abandonVoiceFocus()
        thr?.interrupt()
    }

    /**
     * 本地 1.5 秒麦克风收音自测（不发网络数据）：用于车上快速验证奇瑞 X9 顶棚麦能否录到清晰人声。
     */
    @SuppressLint("MissingPermission")
    fun runSelfTest(durationMs: Long = 1_500L): MicSelfTestResult {
        if (!hasRecordPermission()) {
            return MicSelfTestResult(false, "-", 0, -96.0, 0, "未授予 RECORD_AUDIO 权限")
        }
        if (isRecording()) {
            return MicSelfTestResult(false, "-", 0, -96.0, 0, "当前正在语音识别录音中，请稍后再试")
        }
        if (isPhoneCallActive()) {
            return MicSelfTestResult(false, "-", 0, -96.0, 0, "通话中禁止自测麦克风")
        }

        val created = createBestAudioRecord()
            ?: return MicSelfTestResult(false, "-", 0, -96.0, 0, "车机 AudioRecord 初始化失败（可能被原厂系统占用）")
        val (recorder, sourceName) = created
        return try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return MicSelfTestResult(false, sourceName, 0, -96.0, 0, "无法进入录音状态 ($sourceName)")
            }
            val buf = ByteArray(CHUNK_BYTES)
            val deadline = SystemClock.elapsedRealtime() + durationMs
            var totalBytes = 0
            var maxPeak = 0
            var bestRmsDb = -96.0
            while (SystemClock.elapsedRealtime() < deadline) {
                val n = recorder.read(buf, 0, buf.size)
                if (n > 0) {
                    totalBytes += n
                    val slice = if (n == buf.size) buf else buf.copyOf(n)
                    val peak = computePeakAmplitude(slice)
                    val rms = computeRmsDb(slice)
                    if (peak > maxPeak) maxPeak = peak
                    if (rms > bestRmsDb) bestRmsDb = rms
                } else if (n < 0) {
                    break
                }
            }
            val ok = totalBytes > 0 && maxPeak > 50
            val msg = when {
                totalBytes <= 0 -> "未采集到任何音频字节 ($sourceName)"
                maxPeak <= 50 -> "已开启录音但全程接近全零静音 (peak=$maxPeak, source=$sourceName)，请对着顶棚麦说话再测"
                else -> "车机顶棚麦收音正常！(音源=$sourceName, 峰值=$maxPeak, RMS=${String.format(java.util.Locale.US, "%.1f", bestRmsDb)}dB)"
            }
            AppLog.info("CarLifeMic", "本地麦克风自测结果: ok=$ok, $msg")
            MicSelfTestResult(ok, sourceName, maxPeak, bestRmsDb, totalBytes, msg)
        } catch (e: Exception) {
            MicSelfTestResult(false, sourceName, 0, -96.0, 0, "自测异常: ${e.message}")
        } finally {
            releaseAudioRecordSafe(recorder)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(): Pair<AudioRecord, String>? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 4)
        val bufSize = (minBuf * 2).coerceAtLeast(CHUNK_BYTES * 8)

        // 优先 VOICE_RECOGNITION（车载语音降噪/AEC 通道），不可用时自动回退 MIC
        val candidates = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.MIC to "MIC"
        )
        for ((src, name) in candidates) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec to name
            }
            releaseAudioRecordSafe(rec)
        }
        return null
    }

    private fun isPhoneCallActive(): Boolean {
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
    }

    private fun requestVoiceFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    stop("语音焦点被系统抢占(change=$change)")
                }
            }
            .build()
        val res = runCatching { audioManager.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        synchronized(stateLock) { vrFocusRequest = req }
        AppLog.info("CarLifeMic", "申请语音识别瞬态焦点结果: ${if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "GRANTED" else "DENIED($res)"}")
    }

    private fun abandonVoiceFocus() {
        val req = synchronized(stateLock) {
            val r = vrFocusRequest
            vrFocusRequest = null
            r
        }
        if (req != null) {
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
    }

    private fun releaseAudioRecordSafe(recorder: AudioRecord?) {
        if (recorder == null) return
        runCatching {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        }
        runCatching { recorder.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_BYTES = 1024 // 16kHz * 1ch * 2B = 32000 B/s -> 1024B = 32ms
        private const val MAX_RECORD_DURATION_MS = 15_000L

        fun computePeakAmplitude(pcm16Le: ByteArray): Int {
            var peak = 0
            var i = 0
            while (i + 1 < pcm16Le.size) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val mag = abs(sample)
                if (mag > peak) peak = mag
                i += 2
            }
            return peak
        }

        fun computeRmsDb(pcm16Le: ByteArray): Double {
            val count = pcm16Le.size / 2
            if (count <= 0) return -96.0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < pcm16Le.size) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toDouble()
                sumSq += sample * sample
                i += 2
            }
            val rms = sqrt(sumSq / count)
            return if (rms <= 1.0) -96.0 else 20.0 * log10(rms / 32768.0)
        }
    }
}
