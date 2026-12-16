package com.arrizolink.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32

/**
 * 数据通道二进制帧类型（大端序）。
 * 固定帧头 24 字节：
 * - [0]     version (1B, uint8)
 * - [1]     frameType (1B, uint8)
 * - [2..3]  flags (2B, uint16)
 * - [4..7]  sequence (4B, int32 BE)
 * - [8..15] timestampNs (8B, int64 BE)
 * - [16..19] crc32 (4B, int32 BE, 仅校验 payload)
 * - [20..23] payloadLength (4B, int32 BE, 0..MAX_DATA_PAYLOAD_BYTES)
 * - [24..]  payload (payloadLength bytes)
 */
object DataFrameType {
    const val AUTH: Int = 0x01
    const val AUTH_OK: Int = 0x02
    const val AUTH_FAIL: Int = 0x03
    const val SPEED_TEST_DATA: Int = 0x10
    const val SPEED_TEST_END: Int = 0x11
    // P03 实时 H.264 Annex-B 视频帧类型（flags 字段携带 16 位 streamId 隔离新旧会话）
    const val VIDEO_CONFIG_DATA: Int = 0x20
    const val VIDEO_FRAME_IDR: Int = 0x21
    const val VIDEO_FRAME_DELTA: Int = 0x22
}

data class DataFrame(
    val version: Int = ProtocolConfig.PROTOCOL_VERSION,
    val frameType: Int,
    val flags: Int = 0,
    val sequence: Int,
    val timestampNs: Long,
    val crc32: Int,
    val payload: ByteArray,
    val payloadLength: Int = payload.size
) {
    fun verifyCrc32(): Boolean {
        val calc = DataFrameCodec.computeCrc32(payload, 0, payloadLength)
        return calc == crc32
    }
}

/**
 * 数据通道二进制帧编解码器，支持复用缓冲区以减少吞吐测试 GC 压力。
 */
object DataFrameCodec {

    const val HEADER_BYTES = 24

    fun computeCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        if (length <= 0) return 0
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value.toInt()
    }

    fun writeFrame(
        output: OutputStream,
        frameType: Int,
        sequence: Int,
        timestampNs: Long,
        payload: ByteArray,
        payloadLength: Int = payload.size,
        flags: Int = 0,
        precomputedCrc32: Int? = null
    ) {
        if (payloadLength < 0 || payloadLength > ProtocolConfig.MAX_DATA_PAYLOAD_BYTES || payloadLength > payload.size) {
            throw ProtocolException("非法数据帧载荷长度: $payloadLength")
        }
        val crc = precomputedCrc32 ?: computeCrc32(payload, 0, payloadLength)
        val dos = DataOutputStream(output)
        dos.writeByte(ProtocolConfig.PROTOCOL_VERSION and 0xFF)
        dos.writeByte(frameType and 0xFF)
        dos.writeShort(flags and 0xFFFF)
        dos.writeInt(sequence)
        dos.writeLong(timestampNs)
        dos.writeInt(crc)
        dos.writeInt(payloadLength)
        if (payloadLength > 0) {
            dos.write(payload, 0, payloadLength)
        }
        dos.flush()
    }

    /**
     * 读取一个数据帧。可传入可复用缓冲区 [reusableBuffer]（长度 >= MAX_DATA_PAYLOAD_BYTES）避免高频分配内存。
     */
    fun readFrame(input: InputStream, reusableBuffer: ByteArray? = null): DataFrame {
        val dis = DataInputStream(input)
        val version = try {
            dis.readUnsignedByte()
        } catch (e: EOFException) {
            throw EOFException("数据通道连接已关闭")
        }
        if (version != ProtocolConfig.PROTOCOL_VERSION) {
            throw IncompatibleProtocolVersionException(ProtocolConfig.PROTOCOL_VERSION, version)
        }
        val frameType = dis.readUnsignedByte()
        val flags = dis.readUnsignedShort()
        val sequence = dis.readInt()
        val timestampNs = dis.readLong()
        val crc32 = dis.readInt()
        val payloadLength = dis.readInt()

        if (payloadLength < 0 || payloadLength > ProtocolConfig.MAX_DATA_PAYLOAD_BYTES) {
            throw ProtocolException(
                "收到非法数据帧载荷长度: $payloadLength (允许 0..${ProtocolConfig.MAX_DATA_PAYLOAD_BYTES})"
            )
        }
        val target = if (reusableBuffer != null && reusableBuffer.size >= payloadLength) {
            reusableBuffer
        } else {
            ByteArray(payloadLength)
        }
        if (payloadLength > 0) {
            try {
                dis.readFully(target, 0, payloadLength)
            } catch (e: EOFException) {
                throw ProtocolException("数据帧载荷不完整，预期 $payloadLength 字节但连接提前中断", e)
            }
        }
        return DataFrame(
            version = version,
            frameType = frameType,
            flags = flags,
            sequence = sequence,
            timestampNs = timestampNs,
            crc32 = crc32,
            payload = target,
            payloadLength = payloadLength
        )
    }
}
