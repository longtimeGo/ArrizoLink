package com.arrizolink.headunit

/**
 * 车机端 H.264 视频帧类型标识（与 CarLife 视频解码管线解耦）。
 */
object DataFrameType {
    const val VIDEO_CONFIG_DATA = 1
    const val VIDEO_FRAME_IDR = 2
    const val VIDEO_FRAME_DELTA = 3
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
)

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
 * H.264 Annex-B 辅助工具：拆分 NAL 单元并提取 SPS (NAL 7) 与 PPS (NAL 8) 供解码器 csd-0 / csd-1 使用。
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
}

/**
 * 面向 H.264 帧间依赖的有界视频帧队列（限制最大帧数与最大内存字节数）：
 * - 队列拥塞时不会随意丢弃单个 P 帧导致花屏，而是整批清理过期非配置帧并等待下一个 IDR 关键帧；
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

    fun offer(packet: VideoFramePacket): Boolean {
        synchronized(lock) {
            if (closed) return false
            if (packet.isConfig) {
                latestConfig = packet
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

    fun size(): Int = synchronized(lock) { queue.size }

    fun totalDropped(): Long = synchronized(lock) { droppedCount }
}
