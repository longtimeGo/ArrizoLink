package com.arrizolink.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * P03 H.264 投屏画质档位配置（默认 720p，1080p 标注为实验档位）。
 */
enum class VideoPreset(
    val id: String,
    val label: String,
    val maxShortEdge: Int,
    val maxLongEdge: Int,
    val fps: Int,
    val bitrateBps: Int
) {
    P360("360p", "360p · 20FPS · 1Mbps", 360, 640, 20, 1_000_000),
    P480("480p", "480p · 30FPS · 2Mbps", 480, 854, 30, 2_000_000),
    P720("720p", "720p · 30FPS · 3.5Mbps (默认)", 720, 1280, 30, 3_500_000),
    P1080("1080p", "1080p · 30FPS · 6Mbps (实验)", 1080, 1920, 30, 6_000_000);

    companion object {
        fun fromId(id: String?): VideoPreset = entries.firstOrNull { it.id == id } ?: P720
    }
}

enum class VideoSessionState(val displayName: String) {
    IDLE("等待投屏"),
    STARTING("正在启动投屏"),
    STREAMING("正在播放"),
    PAUSED("已暂停/手机息屏"),
    STOPPING("正在停止"),
    ERROR("视频异常")
}

data class VideoStreamConfig(
    val streamId: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val codecMime: String = "video/avc",
    val format: String = "ANNEX_B",
    val encoderName: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("streamId", streamId)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("bitrateBps", bitrateBps)
        put("codecMime", codecMime)
        put("format", format)
        put("encoderName", encoderName)
    }

    companion object {
        fun fromJson(obj: JSONObject): VideoStreamConfig = VideoStreamConfig(
            streamId = obj.optInt("streamId", 1),
            width = obj.optInt("width", 1280),
            height = obj.optInt("height", 720),
            fps = obj.optInt("fps", 30),
            bitrateBps = obj.optInt("bitrateBps", 3_500_000),
            codecMime = obj.optString("codecMime", "video/avc"),
            format = obj.optString("format", "ANNEX_B"),
            encoderName = obj.optString("encoderName", "")
        )
    }
}

data class VideoFramePacket(
    val streamId: Int,
    val frameType: Int,
    val sequence: Int,
    val ptsUs: Long,
    val data: ByteArray,
    val enqueuedAtMs: Long = System.currentTimeMillis()
) {
    val isConfig: Boolean get() = frameType == DataFrameType.VIDEO_CONFIG_DATA
    val isKeyFrame: Boolean get() = frameType == DataFrameType.VIDEO_FRAME_IDR
}

/**
 * 保持手机原始宽高比并按宏块（默认 16 像素）对齐计算编码分辨率，绝不强制拉伸为 16:9。
 */
object VideoSizeCalculator {

    fun computeAlignedSize(
        sourceWidth: Int,
        sourceHeight: Int,
        preset: VideoPreset,
        alignment: Int = 16
    ): Pair<Int, Int> {
        val safeW = sourceWidth.coerceAtLeast(alignment)
        val safeH = sourceHeight.coerceAtLeast(alignment)
        val isLandscape = safeW >= safeH
        val targetMaxW = if (isLandscape) preset.maxLongEdge else preset.maxShortEdge
        val targetMaxH = if (isLandscape) preset.maxShortEdge else preset.maxLongEdge

        val scale = minOf(
            1.0,
            targetMaxW.toDouble() / safeW.toDouble(),
            targetMaxH.toDouble() / safeH.toDouble()
        )
        val rawW = (safeW * scale).toInt().coerceAtLeast(alignment)
        val rawH = (safeH * scale).toInt().coerceAtLeast(alignment)
        val alignedW = ((rawW + alignment / 2) / alignment * alignment).coerceAtLeast(alignment)
        val alignedH = ((rawH + alignment / 2) / alignment * alignment).coerceAtLeast(alignment)
        return alignedW to alignedH
    }
}

/**
 * H.264 Annex-B 辅助工具：确保 00 00 00 01 起始码一致，并拆分 SPS (NAL 7) 与 PPS (NAL 8) 供解码器 csd-0 / csd-1 使用。
 */
object H264AnnexBHelper {

    fun splitSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        val nals = splitNalUnits(annexB)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in nals) {
            val nalType = extractNalType(nal)
            if (nalType == 7 && sps == null) sps = nal
            if (nalType == 8 && pps == null) pps = nal
        }
        return sps to pps
    }

    fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 < data.size) {
            val is4 = i + 4 <= data.size &&
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val is3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (is4) {
                starts.add(i)
                i += 4
            } else if (is3) {
                starts.add(i)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        val result = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val start = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            if (end > start) {
                result.add(data.copyOfRange(start, end))
            }
        }
        return result
    }

    fun extractNalType(nalWithStartCode: ByteArray): Int {
        if (nalWithStartCode.size >= 5 &&
            nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
            nalWithStartCode[2] == 0.toByte() && nalWithStartCode[3] == 1.toByte()
        ) {
            return nalWithStartCode[4].toInt() and 0x1F
        }
        if (nalWithStartCode.size >= 4 &&
            nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
            nalWithStartCode[2] == 1.toByte()
        ) {
            return nalWithStartCode[3].toInt() and 0x1F
        }
        return -1
    }

    fun ensureAnnexBStartCode(raw: ByteArray): ByteArray {
        if (raw.size >= 4 && raw[0] == 0.toByte() && raw[1] == 0.toByte() &&
            ((raw[2] == 0.toByte() && raw[3] == 1.toByte()) || raw[2] == 1.toByte())
        ) {
            return raw
        }
        val out = ByteArrayOutputStream(raw.size + 4)
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x01))
        out.write(raw)
        return out.toByteArray()
    }
}

/**
 * 面向 H.264 帧间依赖的有界视频帧队列（限制最大帧数与最大内存字节数）：
 * - 队列拥塞时不会随意丢弃单个 P 帧导致持续花屏，而是整批清理过期非配置帧并标记需要新关键帧（waitingForKeyFrame）。
 * - 始终保留最新 SPS/PPS 配置帧。
 */
class BoundedVideoFrameQueue(
    private val maxFrames: Int = 24,
    private val maxBytes: Int = 4 * 1024 * 1024
) {
    private val lock = Object()
    private val queue = ArrayDeque<VideoFramePacket>(maxFrames)
    private var latestConfig: VideoFramePacket? = null
    private var totalBytes = 0
    private var droppedCount = 0L
    private var waitingForKeyFrame = false
    private var closed = false

    /**
     * 入队视频帧。返回 true 表示触发了拥塞丢帧，调用方应请求新的 IDR 关键帧。
     */
    fun offer(packet: VideoFramePacket): Boolean {
        synchronized(lock) {
            if (closed) return false
            if (packet.isConfig) {
                latestConfig = packet
                // 配置帧始终保留，优先移除旧的同流配置帧
                val it = queue.iterator()
                while (it.hasNext()) {
                    val old = it.next()
                    if (old.isConfig) {
                        totalBytes -= old.data.size
                        it.remove()
                    }
                }
                queue.addLast(packet)
                totalBytes += packet.data.size
                lock.notifyAll()
                return false
            }

            if (waitingForKeyFrame) {
                if (!packet.isKeyFrame) {
                    droppedCount++
                    return false
                }
                waitingForKeyFrame = false
            }

            var triggeredDrop = false
            if (queue.size >= maxFrames || totalBytes + packet.data.size > maxBytes) {
                // 拥塞时清理全部旧媒体帧（保留 SPS/PPS 配置帧），避免单丢 P 帧引起花屏
                val it = queue.iterator()
                while (it.hasNext()) {
                    val old = it.next()
                    if (!old.isConfig) {
                        totalBytes -= old.data.size
                        it.remove()
                        droppedCount++
                    }
                }
                triggeredDrop = true
                if (!packet.isKeyFrame) {
                    waitingForKeyFrame = true
                    droppedCount++
                    lock.notifyAll()
                    return true
                }
            }

            queue.addLast(packet)
            totalBytes += packet.data.size
            lock.notifyAll()
            return triggeredDrop
        }
    }

    fun pollBlocking(timeoutMs: Long = 200L): VideoFramePacket? {
        synchronized(lock) {
            if (queue.isEmpty() && !closed) {
                try {
                    lock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            val item = if (queue.isNotEmpty()) queue.removeFirst() else null
            if (item != null) {
                totalBytes = (totalBytes - item.data.size).coerceAtLeast(0)
            }
            return item
        }
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
            latestConfig = null
            totalBytes = 0
            waitingForKeyFrame = false
            lock.notifyAll()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            queue.clear()
            latestConfig = null
            totalBytes = 0
            lock.notifyAll()
        }
    }

    fun reopen() {
        synchronized(lock) {
            closed = false
            queue.clear()
            latestConfig = null
            totalBytes = 0
            waitingForKeyFrame = false
            droppedCount = 0L
        }
    }

    fun latestConfigPacket(): VideoFramePacket? = synchronized(lock) { latestConfig }

    fun size(): Int = depth()

    fun totalDropped(): Long = droppedCount()

    fun depth(): Int = synchronized(lock) { queue.size }

    fun droppedCount(): Long = synchronized(lock) { droppedCount }
}
