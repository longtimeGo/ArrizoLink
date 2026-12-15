package com.arrizolink.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

class SocketLifecycleAndMetricsTest {

    @Test
    fun rttStats_computesMinAvgMaxP95AndSuccessRate() {
        val stats = RttStats()
        val values = listOf(5.0, 10.0, 12.0, 15.0, 18.0, 20.0, 22.0, 25.0, 30.0, 100.0)
        values.forEach { stats.recordSuccess(it) }
        stats.recordTimeout()

        val s = stats.snapshot()
        assertEquals(11, s.totalSent)
        assertEquals(10, s.successCount)
        assertEquals(1, s.timeoutCount)
        assertEquals(5.0, s.minMs, 0.001)
        assertEquals(100.0, s.maxMs, 0.001)
        assertEquals(25.7, s.avgMs, 0.01)
        assertEquals(100.0, s.p95Ms, 0.001)
        assertTrue(s.successRatePercent > 90.0 && s.successRatePercent < 91.5)
    }

    @Test
    fun reconnectPolicy_backsOffAndStopsOnManualDisconnect() {
        val policy = ReconnectPolicy()
        val rng = Random(42)
        assertTrue(policy.shouldReconnect())

        val d1 = policy.nextDelayMs(rng)
        val d2 = policy.nextDelayMs(rng)
        val d3 = policy.nextDelayMs(rng)
        val d4 = policy.nextDelayMs(rng)
        val d5 = policy.nextDelayMs(rng)
        val d6 = policy.nextDelayMs(rng)

        assertTrue(d1 in 800L..1200L)
        assertTrue(d2 in 1600L..2400L)
        assertTrue(d3 in 3200L..4800L)
        assertTrue(d4 in 6400L..9600L)
        assertTrue(d5 <= 15_000L)
        assertTrue(d6 <= 15_000L)

        // 主动断开后必须禁止自动重连
        policy.onManualDisconnect()
        assertFalse(policy.shouldReconnect())
        assertEquals(0, policy.currentAttempt())

        // 新的连接意图后恢复允许重连
        policy.onNewConnectIntent()
        assertTrue(policy.shouldReconnect())
    }

    @Test
    fun throughputCalculator_computesAccurateMbps() {
        // 1,000,000 bytes in 1000 ms = 8.0 Mbps
        assertEquals(8.0, ThroughputCalculator.bytesToMbps(1_000_000L, 1_000L), 0.0001)
        // 15,000,000 bytes in 10,000 ms = 12.0 Mbps
        assertEquals(12.0, ThroughputCalculator.bytesToMbps(15_000_000L, 10_000L), 0.0001)
        assertEquals(0.0, ThroughputCalculator.bytesToMbps(0L, 1_000L), 0.0001)
        assertEquals(0.0, ThroughputCalculator.bytesToMbps(1024L, 0L), 0.0001)
    }

    @Test
    fun loopbackTcpControlAndDataChannel_authRejectionAndCleanRelease() {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val serverDone = CountDownLatch(1)
        val unauthRejected = AtomicBoolean(false)
        val dataAuthVerified = AtomicBoolean(false)

        val t = Thread {
            server.use { srv ->
                srv.accept().use { client ->
                    // 1. 收到未认证 PING，服务端拒绝并返回 ERROR
                    val msg = ControlFrameCodec.readMessage(client.getInputStream())
                    if (msg.type == ControlMessageType.PING && msg.sessionId.isEmpty()) {
                        unauthRejected.set(true)
                        ControlFrameCodec.writeMessage(
                            client.getOutputStream(),
                            ControlMessage(
                                type = ControlMessageType.ERROR,
                                messageId = msg.messageId,
                                data = JSONObject().put("code", "NOT_AUTHENTICATED")
                            )
                        )
                    }
                }
                // 2. 数据通道会话 Token 验证测试
                srv.accept().use { dataClient ->
                    val frame = DataFrameCodec.readFrame(dataClient.getInputStream())
                    val tokenStr = String(frame.payload, 0, frame.payloadLength, Charsets.UTF_8)
                    val ok = frame.frameType == DataFrameType.AUTH && frame.verifyCrc32() && tokenStr == "sid-1|tok-secret"
                    dataAuthVerified.set(ok)
                    DataFrameCodec.writeFrame(
                        dataClient.getOutputStream(),
                        if (ok) DataFrameType.AUTH_OK else DataFrameType.AUTH_FAIL,
                        0,
                        System.nanoTime(),
                        ByteArray(0)
                    )
                }
            }
            serverDone.countDown()
        }
        t.start()

        Socket(InetAddress.getLoopbackAddress(), port).use { sock ->
            ControlFrameCodec.writeMessage(sock.getOutputStream(), ControlMessage(type = ControlMessageType.PING))
            val resp = ControlFrameCodec.readMessage(sock.getInputStream())
            assertEquals(ControlMessageType.ERROR, resp.type)
            assertEquals("NOT_AUTHENTICATED", resp.data.getString("code"))
        }

        Socket(InetAddress.getLoopbackAddress(), port).use { dataSock ->
            val authPayload = "sid-1|tok-secret".toByteArray(Charsets.UTF_8)
            DataFrameCodec.writeFrame(dataSock.getOutputStream(), DataFrameType.AUTH, 0, System.nanoTime(), authPayload)
            val ack = DataFrameCodec.readFrame(dataSock.getInputStream())
            assertEquals(DataFrameType.AUTH_OK, ack.frameType)
        }

        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertTrue(unauthRejected.get())
        assertTrue(dataAuthVerified.get())
        assertTrue(server.isClosed)
    }
}
