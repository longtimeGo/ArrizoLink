package com.arrizolink.protocol

import org.json.JSONObject

/**
 * UDP 局域网设备发现报文（仅用于发现服务端端点，绝不包含认证凭据或配对码）。
 */
data class DiscoveredDevice(
    val deviceId: String,
    val deviceName: String,
    val hostAddress: String,
    val controlPort: Int,
    val dataPort: Int,
    val protocolVersion: Int,
    val certFingerprintShort: String,
    val discoveredAtMs: Long = System.currentTimeMillis()
)

object DiscoveryProtocol {
    const val MAGIC = "ARRIZOLINK_DISCOVER_V1"
    const val MAX_PACKET_BYTES = 1024

    fun buildProbeRequest(clientName: String): ByteArray {
        return JSONObject().apply {
            put("magic", MAGIC)
            put("kind", "PROBE")
            put("protocolVersion", ProtocolConfig.PROTOCOL_VERSION)
            put("clientName", clientName)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    fun isProbeRequest(bytes: ByteArray, length: Int): Boolean {
        return try {
            val obj = JSONObject(String(bytes, 0, length, Charsets.UTF_8))
            obj.optString("magic") == MAGIC && obj.optString("kind") == "PROBE"
        } catch (_: Exception) {
            false
        }
    }

    fun buildProbeResponse(
        deviceId: String,
        deviceName: String,
        controlPort: Int,
        dataPort: Int,
        certFingerprintShort: String
    ): ByteArray {
        return JSONObject().apply {
            put("magic", MAGIC)
            put("kind", "ANNOUNCE")
            put("protocolVersion", ProtocolConfig.PROTOCOL_VERSION)
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("controlPort", controlPort)
            put("dataPort", dataPort)
            put("certFingerprintShort", certFingerprintShort)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    fun parseProbeResponse(bytes: ByteArray, length: Int, senderIp: String): DiscoveredDevice? {
        return try {
            val obj = JSONObject(String(bytes, 0, length, Charsets.UTF_8))
            if (obj.optString("magic") != MAGIC || obj.optString("kind") != "ANNOUNCE") {
                return null
            }
            val deviceId = obj.optString("deviceId", "")
            val deviceName = obj.optString("deviceName", "ArrizoLink 手机")
            val controlPort = obj.optInt("controlPort", ProtocolConfig.DEFAULT_CONTROL_PORT)
            val dataPort = obj.optInt("dataPort", ProtocolConfig.DEFAULT_DATA_PORT)
            val version = obj.optInt("protocolVersion", 0)
            val fpShort = obj.optString("certFingerprintShort", "")
            if (deviceId.isBlank() || controlPort !in 1..65535 || dataPort !in 1..65535) {
                return null
            }
            DiscoveredDevice(
                deviceId = deviceId,
                deviceName = deviceName,
                hostAddress = senderIp,
                controlPort = controlPort,
                dataPort = dataPort,
                protocolVersion = version,
                certFingerprintShort = fpShort
            )
        } catch (_: Exception) {
            null
        }
    }
}
