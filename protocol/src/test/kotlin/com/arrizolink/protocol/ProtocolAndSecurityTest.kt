package com.arrizolink.protocol

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream

class ProtocolAndSecurityTest {

    /** 模拟 TCP 极端拆包：每次 read 最多返回 1~3 字节 */
    private class FragmentedInputStream(private val raw: ByteArray, private val chunkSize: Int = 2) : InputStream() {
        private var pos = 0
        override fun read(): Int = if (pos < raw.size) raw[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= raw.size) return -1
            val toRead = minOf(len, chunkSize, raw.size - pos)
            System.arraycopy(raw, pos, b, off, toRead)
            pos += toRead
            return toRead
        }
    }

    @Test
    fun controlCodec_handlesCoalescedAndFragmentedFrames() {
        val baos = ByteArrayOutputStream()
        val m1 = ControlMessage(type = ControlMessageType.PING, messageId = "id-1", sessionId = "s-1", data = JSONObject().put("n", 1))
        val m2 = ControlMessage(type = ControlMessageType.TEST_MESSAGE, messageId = "id-2", sessionId = "s-1", data = JSONObject().put("text", "你好车机"))
        ControlFrameCodec.writeMessage(baos, m1)
        ControlFrameCodec.writeMessage(baos, m2)

        // 粘包 + 极端拆包读取
        val fragmented = FragmentedInputStream(baos.toByteArray(), chunkSize = 3)
        val r1 = ControlFrameCodec.readMessage(fragmented)
        val r2 = ControlFrameCodec.readMessage(fragmented)
        assertEquals(ControlMessageType.PING, r1.type)
        assertEquals("id-1", r1.messageId)
        assertEquals(ControlMessageType.TEST_MESSAGE, r2.type)
        assertEquals("你好车机", r2.data.getString("text"))
    }

    @Test
    fun controlCodec_rejectsInvalidLengthAndIncompleteFrame() {
        // 1. 超出 64KiB 上限必须直接拒绝
        val oversize = ByteArrayOutputStream().apply {
            DataOutputStream(this).writeInt(ProtocolConfig.MAX_CONTROL_MESSAGE_BYTES + 1)
        }.toByteArray()
        try {
            ControlFrameCodec.readMessage(ByteArrayInputStream(oversize))
            fail("应拒绝超长控制消息")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("非法控制消息长度"))
        }

        // 2. 0 或负长度拒绝
        val zeroLen = ByteArrayOutputStream().apply { DataOutputStream(this).writeInt(0) }.toByteArray()
        try {
            ControlFrameCodec.readMessage(ByteArrayInputStream(zeroLen))
            fail("应拒绝 0 长度消息")
        } catch (_: ProtocolException) {
        }

        // 3. 不完整消息体
        val truncated = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(50)
            dos.write("{\"protocolVersion\":1".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        try {
            ControlFrameCodec.readMessage(ByteArrayInputStream(truncated))
            fail("应拒绝不完整消息")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("不完整"))
        }
    }

    @Test
    fun controlCodec_handlesUnknownTypeAndVersionMismatchAndBadJson() {
        // 未知消息类型向后兼容为 UNKNOWN
        val unknownJson = """{"protocolVersion":1,"type":"FUTURE_P03_VIDEO_START","messageId":"m3","timestamp":1,"sessionId":"s","data":{}}"""
        val parsed = ControlMessage.fromJsonString(unknownJson)
        assertEquals(ControlMessageType.UNKNOWN, parsed.type)
        assertEquals("FUTURE_P03_VIDEO_START", parsed.rawType)

        // 协议版本不匹配
        val wrongVer = """{"protocolVersion":99,"type":"PING","messageId":"m4","timestamp":1,"sessionId":"","data":{}}"""
        try {
            ControlMessage.fromJsonString(wrongVer)
            fail("应抛出版本不兼容异常")
        } catch (e: IncompatibleProtocolVersionException) {
            assertEquals(99, e.actual)
        }

        // 非法 JSON
        try {
            ControlMessage.fromJsonString("{bad-json")
            fail("应抛出协议异常")
        } catch (_: ProtocolException) {
        }
    }

    @Test
    fun dataFrameCodec_roundtripAndCrcAndOversizeProtection() {
        val payload = ByteArray(1024) { (it * 13).toByte() }
        val baos = ByteArrayOutputStream()
        DataFrameCodec.writeFrame(
            output = baos,
            frameType = DataFrameType.SPEED_TEST_DATA,
            sequence = 42,
            timestampNs = 123456789L,
            payload = payload
        )
        val reusable = ByteArray(ProtocolConfig.MAX_DATA_PAYLOAD_BYTES)
        val frame = DataFrameCodec.readFrame(FragmentedInputStream(baos.toByteArray(), 7), reusable)
        assertEquals(DataFrameType.SPEED_TEST_DATA, frame.frameType)
        assertEquals(42, frame.sequence)
        assertEquals(123456789L, frame.timestampNs)
        assertEquals(1024, frame.payloadLength)
        assertTrue(frame.verifyCrc32())
        assertArrayEquals(payload, frame.payload.copyOf(frame.payloadLength))

        // 篡改载荷后 CRC32 必须校验失败
        frame.payload[10] = (frame.payload[10].toInt() xor 0xFF).toByte()
        assertFalse(frame.verifyCrc32())
    }

    @Test
    fun pairingGate_andHmacAuth_enforceTtlLockoutAndVerification() {
        val gate = PairingGate(maxFailures = 3, lockoutMs = 60_000L, codeTtlMs = 120_000L)
        val t0 = 1_000_000L
        val code = gate.issueNewCode(t0)
        assertEquals(6, code.length)

        // 错误 3 次触发锁定
        assertFalse(gate.verifyCode("000000", t0 + 1000).ok)
        assertFalse(gate.verifyCode("000001", t0 + 2000).ok)
        val lockRes = gate.verifyCode("000002", t0 + 3000)
        assertFalse(lockRes.ok)
        assertTrue(gate.isLocked(t0 + 4000))
        // 锁定期间即使输入正确配对码也拒绝
        assertFalse(gate.verifyCode(code, t0 + 5000).ok)

        // 解锁且未过期时正确配对码通过
        assertTrue(gate.verifyCode(code, t0 + 70_000L).ok)
        gate.consumeCode()
        assertNull(gate.currentValidCode(t0 + 71_000L))

        // 长期凭据 HMAC-SHA256 校验
        val token = PairingSecurity.generateDeviceToken()
        val challenge = PairingSecurity.generateNonce()
        val nonce = PairingSecurity.generateNonce()
        val hmac = PairingSecurity.computeAuthHmac(token, challenge, "hu-1", nonce)
        assertTrue(PairingSecurity.verifyAuthHmac(token, challenge, "hu-1", nonce, hmac))
        assertFalse(PairingSecurity.verifyAuthHmac(token, challenge, "hu-2", nonce, hmac))
        assertFalse(PairingSecurity.verifyAuthHmac("wrong-token", challenge, "hu-1", nonce, hmac))
    }

    @Test
    fun discoveryProtocol_buildsAndParsesWithoutSecrets() {
        val probe = DiscoveryProtocol.buildProbeRequest("艾瑞泽8车机")
        assertTrue(DiscoveryProtocol.isProbeRequest(probe, probe.size))

        val resp = DiscoveryProtocol.buildProbeResponse(
            deviceId = "mobile-abc",
            deviceName = "iQOO Z11 Turbo",
            controlPort = 18686,
            dataPort = 18687,
            certFingerprintShort = "ABCD-1234-EF56"
        )
        val parsed = DiscoveryProtocol.parseProbeResponse(resp, resp.size, "192.168.43.1")
        assertNotNull(parsed)
        assertEquals("mobile-abc", parsed!!.deviceId)
        assertEquals("192.168.43.1", parsed.hostAddress)
        assertEquals(18686, parsed.controlPort)
        assertEquals(18687, parsed.dataPort)
    }
}
