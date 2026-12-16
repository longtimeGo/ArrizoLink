package com.arrizolink.protocol

import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 控制通道消息类型（保留 UNKNOWN 兼容未来扩展，P03 可直接追加视频控制指令）。
 */
enum class ControlMessageType {
    HELLO,
    HELLO_ACK,
    PAIR_REQUEST,
    PAIR_RESPONSE,
    AUTH_REQUEST,
    AUTH_RESPONSE,
    DEVICE_INFO,
    PING,
    PONG,
    TEST_MESSAGE,
    TEST_MESSAGE_ACK,
    SPEED_TEST_START,
    SPEED_TEST_STOP,
    SPEED_TEST_RESULT,
    VIDEO_START,
    VIDEO_START_ACK,
    VIDEO_CONFIG,
    VIDEO_STOP,
    VIDEO_ERROR,
    VIDEO_KEYFRAME_REQUEST,
    VIDEO_STATS,
    VIDEO_PAUSE,
    VIDEO_RESUME,
    ERROR,
    DISCONNECT,
    UNKNOWN;

    companion object {
        fun fromRaw(raw: String?): ControlMessageType {
            if (raw.isNullOrBlank()) return UNKNOWN
            return entries.firstOrNull { it.name == raw } ?: UNKNOWN
        }
    }
}

/**
 * 控制通道 JSON 消息结构。
 */
data class ControlMessage(
    val protocolVersion: Int = ProtocolConfig.PROTOCOL_VERSION,
    val type: ControlMessageType,
    val rawType: String = type.name,
    val messageId: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val sessionId: String = "",
    val data: JSONObject = JSONObject()
) {
    fun toJsonString(): String {
        return JSONObject().apply {
            put("protocolVersion", protocolVersion)
            put("type", if (type == ControlMessageType.UNKNOWN) rawType else type.name)
            put("messageId", messageId)
            put("timestamp", timestamp)
            put("sessionId", sessionId)
            put("data", data)
        }.toString()
    }

    companion object {
        fun fromJsonString(json: String): ControlMessage {
            val obj = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw ProtocolException("控制消息 JSON 格式非法: ${e.message}", e)
            }
            if (!obj.has("protocolVersion") || !obj.has("type")) {
                throw ProtocolException("控制消息缺少必要字段 protocolVersion 或 type")
            }
            val version = obj.optInt("protocolVersion", -1)
            if (version != ProtocolConfig.PROTOCOL_VERSION) {
                throw IncompatibleProtocolVersionException(
                    expected = ProtocolConfig.PROTOCOL_VERSION,
                    actual = version
                )
            }
            val rawType = obj.optString("type", "")
            val parsedType = ControlMessageType.fromRaw(rawType)
            val messageId = obj.optString("messageId", "")
            val timestamp = obj.optLong("timestamp", 0L)
            val sessionId = obj.optString("sessionId", "")
            val dataObj = obj.optJSONObject("data") ?: JSONObject()
            return ControlMessage(
                protocolVersion = version,
                type = parsedType,
                rawType = rawType,
                messageId = messageId,
                timestamp = timestamp,
                sessionId = sessionId,
                data = dataObj
            )
        }
    }
}

open class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

class IncompatibleProtocolVersionException(
    val expected: Int,
    val actual: Int
) : ProtocolException("协议版本不兼容: 期望 v$expected，收到 v$actual")

/**
 * TCP 控制通道帧编解码器：4 字节大端长度 + UTF-8 JSON 消息体。
 * 严格校验长度上限，正确处理 TCP 粘包、拆包及流意外中断。
 */
object ControlFrameCodec {

    fun writeMessage(output: OutputStream, message: ControlMessage) {
        val payload = message.toJsonString().toByteArray(Charsets.UTF_8)
        if (payload.isEmpty() || payload.size > ProtocolConfig.MAX_CONTROL_MESSAGE_BYTES) {
            throw ProtocolException(
                "待发送控制消息长度非法: ${payload.size} bytes (上限 ${ProtocolConfig.MAX_CONTROL_MESSAGE_BYTES})"
            )
        }
        val dos = DataOutputStream(output)
        dos.writeInt(payload.size)
        dos.write(payload)
        dos.flush()
    }

    fun readMessage(input: InputStream): ControlMessage {
        val dis = DataInputStream(input)
        val length = try {
            dis.readInt()
        } catch (e: EOFException) {
            throw EOFException("控制通道连接已关闭")
        }
        if (length <= 0 || length > ProtocolConfig.MAX_CONTROL_MESSAGE_BYTES) {
            throw ProtocolException(
                "收到非法控制消息长度: $length bytes (允许 1..${ProtocolConfig.MAX_CONTROL_MESSAGE_BYTES})"
            )
        }
        val buffer = ByteArray(length)
        try {
            dis.readFully(buffer)
        } catch (e: EOFException) {
            throw ProtocolException("控制消息不完整，预期 $length 字节但对端提前关闭连接", e)
        }
        val json = String(buffer, Charsets.UTF_8)
        return ControlMessage.fromJsonString(json)
    }
}
