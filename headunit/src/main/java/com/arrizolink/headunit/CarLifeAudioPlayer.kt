package com.arrizolink.headunit

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/**
 * CarLife 车机端轻量 PCM 实时播放器（适配 Android Automotive CarAudioService 总线焦点机制）：
 * - 媒体音乐通道（9240）：USAGE_MEDIA + AUDIOFOCUS_GAIN -> 路由至车机 bus0_media_out
 * - 导航语音通道（9241）：USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> 路由至车机 bus3_navi_out
 * - 奇瑞 X9 车机功放/MCU 仅在应用持有对应 AudioFocus 时打开对应音频总线通路，因此播前必须申请标准焦点。
 */
class CarLifeAudioPlayer(
    context: Context,
    private val channelLabel: String,
    private val isNavigationTts: Boolean,
    private val onTransientPauseChanged: ((paused: Boolean) -> Unit)? = null
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val lock = Any()
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false
    private var pausedByTransientLoss = false
    private var currentSampleRate = 0
    private var currentChannels = 0
    private var totalPcmBytes = 0L

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(
            if (isNavigationTts) {
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            } else {
                AudioAttributes.USAGE_MEDIA
            }
        )
        .setContentType(
            if (isNavigationTts) {
                AudioAttributes.CONTENT_TYPE_SPEECH
            } else {
                AudioAttributes.CONTENT_TYPE_MUSIC
            }
        )
        .build()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        AppLog.info("CarLifeAudio", "$channelLabel 收到系统音频焦点变化: change=$change")
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                synchronized(lock) {
                    focusHeld = false
                    pausedByTransientLoss = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                var shouldNotifyPause = false
                synchronized(lock) {
                    focusHeld = false
                    if (!isNavigationTts && track?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        pausedByTransientLoss = true
                        runCatching { track?.pause() }
                        shouldNotifyPause = true
                    }
                }
                if (shouldNotifyPause) {
                    onTransientPauseChanged?.invoke(true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                var shouldNotifyResume = false
                synchronized(lock) {
                    focusHeld = true
                    if (pausedByTransientLoss) {
                        pausedByTransientLoss = false
                        runCatching { track?.play() }
                        shouldNotifyResume = true
                    }
                }
                if (shouldNotifyResume) {
                    onTransientPauseChanged?.invoke(false)
                }
            }
        }
    }

    fun configure(sampleRate: Int, channels: Int, bitsPerSample: Int) {
        if (bitsPerSample != 16) {
            AppLog.warn("CarLifeAudio", "$channelLabel 暂不支持 ${bitsPerSample}bit 采样位深")
            return
        }
        synchronized(lock) {
            ensureAudioFocusLocked()
            if (track != null && currentSampleRate == sampleRate && currentChannels == channels) {
                try {
                    if (track?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track?.play()
                    }
                } catch (_: Exception) {
                }
                return
            }
            releaseTrackLocked()
            val channelMask = if (channels >= 2) {
                AudioFormat.CHANNEL_OUT_STEREO
            } else {
                AudioFormat.CHANNEL_OUT_MONO
            }
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            try {
                val created = AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(fmt)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(minBuf * 3)
                    .build()
                created.play()
                track = created
                currentSampleRate = sampleRate
                currentChannels = channels
                totalPcmBytes = 0L
                AppLog.info(
                    "CarLifeAudio",
                    "$channelLabel AudioTrack 启动成功: ${sampleRate}Hz ${channels}ch buf=${minBuf * 3}B focusHeld=$focusHeld"
                )
            } catch (e: Exception) {
                AppLog.error("CarLifeAudio", "$channelLabel 创建 AudioTrack 失败", e)
            }
        }
    }

    fun resume() {
        synchronized(lock) {
            ensureAudioFocusLocked()
            try {
                if (track != null && track?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track?.play()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun writePcm(pcmData: ByteArray) {
        if (pcmData.isEmpty()) return
        val activeTrack: AudioTrack
        synchronized(lock) {
            if (!focusHeld) {
                ensureAudioFocusLocked()
            }
            val t = track ?: return
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                runCatching { t.play() }
            }
            activeTrack = t
        }
        try {
            // 在音频专用读取线程中使用阻塞写入，防止突发包被非阻塞丢弃产生杂音或断续
            val written = activeTrack.write(pcmData, 0, pcmData.size, AudioTrack.WRITE_BLOCKING)
            if (written > 0) {
                totalPcmBytes += written
            } else if (written < 0) {
                AppLog.warn("CarLifeAudio", "$channelLabel AudioTrack.write 返回错误码: $written")
            }
        } catch (e: Exception) {
            AppLog.warn("CarLifeAudio", "$channelLabel 写入 PCM 异常: ${e.message}")
        }
    }

    fun pauseAndFlush(releaseFocus: Boolean = false) {
        synchronized(lock) {
            val active = track
            if (active != null) {
                try {
                    active.pause()
                    active.flush()
                } catch (_: Exception) {
                }
            }
            if (releaseFocus) {
                abandonAudioFocusLocked()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseTrackLocked()
            abandonAudioFocusLocked()
        }
    }

    private fun ensureAudioFocusLocked() {
        if (focusHeld) return
        val gainType = if (isNavigationTts) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }
        val req = AudioFocusRequest.Builder(gainType)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        val result = try {
            audioManager.requestAudioFocus(req)
        } catch (e: Exception) {
            AppLog.warn("CarLifeAudio", "$channelLabel 申请 AudioFocus 异常: ${e.message}")
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        focusRequest = req
        focusHeld = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        AppLog.info(
            "CarLifeAudio",
            "$channelLabel 申请车机 AudioFocus(gain=$gainType) 结果: ${if (focusHeld) "GRANTED" else "DENIED($result)"}"
        )
    }

    private fun abandonAudioFocusLocked() {
        val req = focusRequest
        focusRequest = null
        focusHeld = false
        if (req != null) {
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
    }

    private fun releaseTrackLocked() {
        val existing = track
        track = null
        currentSampleRate = 0
        currentChannels = 0
        if (existing != null) {
            try {
                existing.pause()
                existing.flush()
                existing.release()
            } catch (_: Exception) {
            }
        }
    }
}
