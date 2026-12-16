package com.arrizolink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class VideoProtocolTest {

    @Test
    fun `video binary frame round trip preserves streamId and payload`() {
        val idrPayload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x11, 0x22)
        val out = ByteArrayOutputStream()
        DataFrameCodec.writeFrame(
            output = out,
            frameType = DataFrameType.VIDEO_FRAME_IDR,
            sequence = 42,
            timestampNs = 123_456_789L,
            payload = idrPayload,
            flags = 7
        )

        val frame = DataFrameCodec.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(DataFrameType.VIDEO_FRAME_IDR, frame.frameType)
        assertEquals(7, frame.flags)
        assertEquals(42, frame.sequence)
        assertEquals(123_456_789L, frame.timestampNs)
        assertTrue(frame.verifyCrc32())
        assertArrayEquals(idrPayload, frame.payload.copyOf(frame.payloadLength))
    }

    @Test(expected = ProtocolException::class)
    fun `video frame rejects payload exceeding 2MiB limit`() {
        val out = ByteArrayOutputStream()
        val oversized = ByteArray(ProtocolConfig.MAX_DATA_PAYLOAD_BYTES + 1)
        DataFrameCodec.writeFrame(out, DataFrameType.VIDEO_FRAME_IDR, 1, 0L, oversized)
    }

    @Test
    fun `tcp fragmented read reconstructs multiple video frames`() {
        val out = ByteArrayOutputStream()
        val cfg = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val idr = ByteArray(512) { (it and 0xFF).toByte() }
        DataFrameCodec.writeFrame(out, DataFrameType.VIDEO_CONFIG_DATA, 0, 0L, cfg, flags = 3)
        DataFrameCodec.writeFrame(out, DataFrameType.VIDEO_FRAME_IDR, 1, 1000L, idr, flags = 3)

        val bytes = out.toByteArray()
        val fragmentedInput = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= bytes.size) return -1
                val chunk = minOf(len, 11, bytes.size - pos)
                System.arraycopy(bytes, pos, b, off, chunk)
                pos += chunk
                return chunk
            }
        }

        val f1 = DataFrameCodec.readFrame(fragmentedInput)
        val f2 = DataFrameCodec.readFrame(fragmentedInput)
        assertEquals(DataFrameType.VIDEO_CONFIG_DATA, f1.frameType)
        assertEquals(3, f1.flags)
        assertArrayEquals(cfg, f1.payload.copyOf(f1.payloadLength))
        assertEquals(DataFrameType.VIDEO_FRAME_IDR, f2.frameType)
        assertArrayEquals(idr, f2.payload.copyOf(f2.payloadLength))
    }

    @Test
    fun `video stream config json serialization and aspect aligned size`() {
        val cfg = VideoStreamConfig(
            streamId = 5,
            width = 1280,
            height = 576,
            fps = 30,
            bitrateBps = 3_500_000,
            encoderName = "c2.qti.avc.encoder"
        )
        val parsed = VideoStreamConfig.fromJson(cfg.toJson())
        assertEquals(cfg, parsed)

        // 竖屏手机 1260x2800 适配 720p(maxLong=1280, maxShort=720) 应保持比例且 16 像素对齐
        val (pw, ph) = VideoSizeCalculator.computeAlignedSize(1260, 2800, VideoPreset.P720)
        assertEquals(0, pw % 16)
        assertEquals(0, ph % 16)
        assertTrue(ph > pw)
        assertTrue(ph <= 1280)

        // 横屏手机 2800x1260 适配 720p 应保持横向且 16 像素对齐
        val (lw, lh) = VideoSizeCalculator.computeAlignedSize(2800, 1260, VideoPreset.P720)
        assertEquals(0, lw % 16)
        assertEquals(0, lh % 16)
        assertTrue(lw > lh)
        assertTrue(lw <= 1280)
    }

    @Test
    fun `h264 annex b helper splits sps and pps accurately`() {
        val combined = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x1F,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
        )
        val (sps, pps) = H264AnnexBHelper.splitSpsPps(combined)
        assertNotNull(sps)
        assertNotNull(pps)
        assertEquals(7, H264AnnexBHelper.extractNalType(sps!!))
        assertEquals(8, H264AnnexBHelper.extractNalType(pps!!))
    }

    @Test
    fun `bounded video queue drops stale delta frames on congestion and recovers on next idr`() {
        val queue = BoundedVideoFrameQueue(maxFrames = 4, maxBytes = 1024)
        val cfgPkt = VideoFramePacket(1, DataFrameType.VIDEO_CONFIG_DATA, 0, 0L, byteArrayOf(0, 0, 0, 1, 0x67, 0x42))
        assertFalse(queue.offer(cfgPkt))

        val idr1 = VideoFramePacket(1, DataFrameType.VIDEO_FRAME_IDR, 1, 100L, ByteArray(100))
        assertFalse(queue.offer(idr1))
        assertFalse(queue.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_DELTA, 2, 200L, ByteArray(100))))
        assertFalse(queue.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_DELTA, 3, 300L, ByteArray(100))))

        // 第 5 帧触发有界队列拥塞丢弃，并进入 waitingForKeyFrame 状态
        val congestionTriggered = queue.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_DELTA, 4, 400L, ByteArray(100)))
        assertTrue(congestionTriggered)
        assertTrue(queue.totalDropped() >= 1L)

        // 拥塞后新来的 P 帧应被丢弃，防止花屏
        assertFalse(queue.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_DELTA, 5, 500L, ByteArray(100))))
        assertNotNull(queue.latestConfigPacket())

        // 新的 IDR 关键帧到来后恢复正常入队
        val idr2 = VideoFramePacket(1, DataFrameType.VIDEO_FRAME_IDR, 6, 600L, ByteArray(100))
        assertFalse(queue.offer(idr2))
        // 队列中保留了配置帧，先出队配置帧，再出队新的 IDR 关键帧
        val p1 = queue.pollBlocking(50L)
        assertNotNull(p1)
        val polled = if (p1!!.isConfig) queue.pollBlocking(50L) else p1
        assertNotNull(polled)
        assertEquals(DataFrameType.VIDEO_FRAME_IDR, polled!!.frameType)
        assertEquals(6, polled.sequence)

        // 停止会话后 clear 彻底释放队列
        queue.clear()
        assertEquals(0, queue.size())
        assertNull(queue.latestConfigPacket())
    }

    @Test
    fun `video control messages serialize and deserialize cleanly`() {
        val msg = ControlMessage(
            type = ControlMessageType.VIDEO_KEYFRAME_REQUEST,
            sessionId = "sess-1",
            data = org.json.JSONObject().put("streamId", 3).put("reason", "Surface重建")
        )
        val out = ByteArrayOutputStream()
        ControlFrameCodec.writeMessage(out, msg)
        val read = ControlFrameCodec.readMessage(ByteArrayInputStream(out.toByteArray()))
        assertEquals(ControlMessageType.VIDEO_KEYFRAME_REQUEST, read.type)
        assertEquals("sess-1", read.sessionId)
        assertEquals(3, read.data.getInt("streamId"))
    }
}
