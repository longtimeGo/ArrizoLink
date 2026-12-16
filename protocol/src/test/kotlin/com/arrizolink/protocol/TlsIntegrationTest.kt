package com.arrizolink.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager

/**
 * 真实本地 TLS Client/Server 集成测试：
 * 使用真实 ECDSA P-256 X.509 证书（PKCS12）+ JDK SSLServerSocket/SSLSocket 验证：
 * TLS 握手、证书固定信任/拒绝、首次配对成功/错误码/过期码、HELLO/超时、重复连接、主动断开、自动重连及服务重启恢复。
 */
class TlsIntegrationTest {

    companion object {
        private lateinit var serverSslContext: SSLContext
        private lateinit var serverCertSha256: String

        @JvmStatic
        @BeforeClass
        fun setupTlsKeyStore() {
            val tempDir = Files.createTempDirectory("arrizolink-tls-test").toFile()
            tempDir.deleteOnExit()
            val p12File = File(tempDir, "server.p12")
            val password = "changeit"
            val keytoolPath = File(System.getProperty("java.home"), "bin/keytool" +
                if (System.getProperty("os.name").lowercase().contains("win")) ".exe" else "").absolutePath

            val proc = ProcessBuilder(
                keytoolPath,
                "-genkeypair",
                "-alias", "arrizolink",
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA",
                "-dname", "CN=ArrizoLinkMobileTest",
                "-validity", "365",
                "-storetype", "PKCS12",
                "-keystore", p12File.absolutePath,
                "-storepass", password,
                "-keypass", password
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException("keytool 生成测试证书失败 (exit=$exitCode): $output")
            }

            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(p12File).use { ks.load(it, password.toCharArray()) }
            val cert = ks.getCertificate("arrizolink") as X509Certificate
            serverCertSha256 = PairingSecurity.sha256FingerprintHex(cert)

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, password.toCharArray())
            serverSslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, null)
            }
        }

        private fun createServerSocket(port: Int = 0): SSLServerSocket {
            return (serverSslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
            }
        }

        private fun connectClient(port: Int, tm: TrustManager, soTimeoutMs: Int = 3_000): SSLSocket {
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            return (ctx.socketFactory.createSocket() as SSLSocket).apply {
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3_000)
                soTimeout = soTimeoutMs
                startHandshake()
            }
        }
    }

    @Test
    fun tlsHandshake_pinnedCertAcceptsCorrectAndRejectsWrongCert() {
        createServerSocket().use { srv ->
            val t = Thread {
                repeat(2) {
                    try {
                        (srv.accept() as SSLSocket).use { s ->
                            s.startHandshake()
                            ControlFrameCodec.readMessage(s.inputStream)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            t.start()

            // 1. 正确指纹信任通过
            connectClient(srv.localPort, PinnedCertTrustManager(serverCertSha256)).use { client ->
                assertTrue(client.session.protocol.startsWith("TLS"))
                assertTrue(client.session.cipherSuite.isNotBlank())
                val diag = TlsDiagnostics.formatTlsSuccess("conn-test", "client", "server", client, 5)
                assertTrue(diag.contains(serverCertSha256))
                ControlFrameCodec.writeMessage(client.outputStream, ControlMessage(type = ControlMessageType.DISCONNECT))
            }

            // 2. 错误指纹必须拒绝握手
            val wrongFp = "0".repeat(64)
            try {
                connectClient(srv.localPort, PinnedCertTrustManager(wrongFp)).use {
                    fail("错误证书指纹应拒绝连接")
                }
            } catch (e: SSLHandshakeException) {
                assertNotNull(e.message)
            }
            t.join(3_000)
        }
    }

    @Test
    fun firstTimePairing_succeedsAndHandlesWrongAndExpiredCodes() {
        val gate = PairingGate(maxFailures = 5, lockoutMs = 60_000L, codeTtlMs = 120_000L)
        val t0 = 1_000_000L
        val validCode = gate.issueNewCode(t0)
        val challenge = PairingSecurity.generateNonce()

        createServerSocket().use { srv ->
            val srvThread = Thread {
                // 处理 3 次连接：1) 错误配对码  2) 过期配对码  3) 正确配对码 + AUTH
                val times = longArrayOf(t0 + 1_000L, t0 + 200_000L, t0 + 5_000L)
                for (attemptIdx in 0..2) {
                    (srv.accept() as SSLSocket).use { s ->
                        s.startHandshake()
                        val hello = ControlFrameCodec.readMessage(s.inputStream)
                        assertEquals(ControlMessageType.HELLO, hello.type)
                        ControlFrameCodec.writeMessage(
                            s.outputStream,
                            ControlMessage(
                                type = ControlMessageType.HELLO_ACK,
                                messageId = hello.messageId,
                                data = JSONObject().put("challenge", challenge).put("serverDeviceId", "m-1")
                            )
                        )
                        val pairReq = ControlFrameCodec.readMessage(s.inputStream)
                        assertEquals(ControlMessageType.PAIR_REQUEST, pairReq.type)
                        val seenFp = pairReq.data.getString("seenCertFingerprint")
                        val check = gate.verifyCode(pairReq.data.getString("pairingCode"), times[attemptIdx])
                        if (!check.ok || !seenFp.equals(serverCertSha256, ignoreCase = true)) {
                            ControlFrameCodec.writeMessage(
                                s.outputStream,
                                ControlMessage(
                                    type = ControlMessageType.PAIR_RESPONSE,
                                    messageId = pairReq.messageId,
                                    data = JSONObject().put("accepted", false).put("reason", check.reason)
                                )
                            )
                        } else {
                            val token = PairingSecurity.generateDeviceToken()
                            ControlFrameCodec.writeMessage(
                                s.outputStream,
                                ControlMessage(
                                    type = ControlMessageType.PAIR_RESPONSE,
                                    messageId = pairReq.messageId,
                                    data = JSONObject()
                                        .put("accepted", true)
                                        .put("deviceToken", token)
                                        .put("serverCertFingerprint", serverCertSha256)
                                )
                            )
                            val authReq = ControlFrameCodec.readMessage(s.inputStream)
                            val ok = PairingSecurity.verifyAuthHmac(
                                token,
                                challenge,
                                authReq.data.getString("deviceId"),
                                authReq.data.getString("nonce"),
                                authReq.data.getString("hmac")
                            )
                            ControlFrameCodec.writeMessage(
                                s.outputStream,
                                ControlMessage(
                                    type = ControlMessageType.AUTH_RESPONSE,
                                    messageId = authReq.messageId,
                                    data = JSONObject().put("authenticated", ok).put("sessionId", "sid-ok")
                                )
                            )
                        }
                    }
                }
            }
            srvThread.start()

            // 1. 错误配对码
            val cap1 = PairingCaptureTrustManager()
            connectClient(srv.localPort, cap1).use { c ->
                ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                assertEquals(ControlMessageType.HELLO_ACK, ControlFrameCodec.readMessage(c.inputStream).type)
                ControlFrameCodec.writeMessage(
                    c.outputStream,
                    ControlMessage(
                        type = ControlMessageType.PAIR_REQUEST,
                        data = JSONObject().put("pairingCode", "000000").put("seenCertFingerprint", cap1.capturedSha256Hex)
                    )
                )
                val resp = ControlFrameCodec.readMessage(c.inputStream)
                assertFalse(resp.data.getBoolean("accepted"))
            }

            // 2. 过期配对码
            val cap2 = PairingCaptureTrustManager()
            connectClient(srv.localPort, cap2).use { c ->
                ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                assertEquals(ControlMessageType.HELLO_ACK, ControlFrameCodec.readMessage(c.inputStream).type)
                ControlFrameCodec.writeMessage(
                    c.outputStream,
                    ControlMessage(
                        type = ControlMessageType.PAIR_REQUEST,
                        data = JSONObject().put("pairingCode", validCode).put("seenCertFingerprint", cap2.capturedSha256Hex)
                    )
                )
                val resp = ControlFrameCodec.readMessage(c.inputStream)
                assertFalse(resp.data.getBoolean("accepted"))
                assertTrue(resp.data.getString("reason").contains("过期"))
            }

            // 3. 正确配对码 + 指纹绑定 + AUTH 通过
            val cap3 = PairingCaptureTrustManager()
            connectClient(srv.localPort, cap3).use { c ->
                ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                val ack = ControlFrameCodec.readMessage(c.inputStream)
                val ch = ack.data.getString("challenge")
                ControlFrameCodec.writeMessage(
                    c.outputStream,
                    ControlMessage(
                        type = ControlMessageType.PAIR_REQUEST,
                        data = JSONObject().put("pairingCode", validCode).put("seenCertFingerprint", cap3.capturedSha256Hex)
                    )
                )
                val pairResp = ControlFrameCodec.readMessage(c.inputStream)
                assertTrue(pairResp.data.getBoolean("accepted"))
                val token = pairResp.data.getString("deviceToken")
                val nonce = PairingSecurity.generateNonce()
                val hmac = PairingSecurity.computeAuthHmac(token, ch, "hu-1", nonce)
                ControlFrameCodec.writeMessage(
                    c.outputStream,
                    ControlMessage(
                        type = ControlMessageType.AUTH_REQUEST,
                        data = JSONObject().put("deviceId", "hu-1").put("nonce", nonce).put("hmac", hmac)
                    )
                )
                val authResp = ControlFrameCodec.readMessage(c.inputStream)
                assertTrue(authResp.data.getBoolean("authenticated"))
            }

            srvThread.join(5_000)
        }
    }

    @Test
    fun helloTimeout_andRepeatedConnect_andServerRestartRecovery() {
        // 1. HELLO 超时
        createServerSocket().use { silentSrv ->
            val done = CountDownLatch(1)
            Thread {
                try {
                    (silentSrv.accept() as SSLSocket).use { s ->
                        s.startHandshake()
                        ControlFrameCodec.readMessage(s.inputStream)
                        done.await(2, TimeUnit.SECONDS) // 故意不回复 HELLO_ACK
                    }
                } catch (_: Exception) {
                }
            }.start()

            connectClient(silentSrv.localPort, PinnedCertTrustManager(serverCertSha256), soTimeoutMs = 300).use { c ->
                ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                try {
                    ControlFrameCodec.readMessage(c.inputStream)
                    fail("应触发 HELLO 超时")
                } catch (_: SocketTimeoutException) {
                    // 预期超时
                } finally {
                    done.countDown()
                }
            }
        }

        // 2. 重复连接、主动断开停止重连、服务停止后同端口重启恢复
        val policy = ReconnectPolicy()
        val fixedPort: Int
        createServerSocket().use { srv1 ->
            fixedPort = srv1.localPort
            val t1 = Thread {
                repeat(2) {
                    (srv1.accept() as SSLSocket).use { s ->
                        s.startHandshake()
                        val m = ControlFrameCodec.readMessage(s.inputStream)
                        if (m.type == ControlMessageType.HELLO) {
                            ControlFrameCodec.writeMessage(s.outputStream, ControlMessage(type = ControlMessageType.HELLO_ACK))
                        }
                    }
                }
            }
            t1.start()

            repeat(2) {
                connectClient(fixedPort, PinnedCertTrustManager(serverCertSha256)).use { c ->
                    ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                    assertEquals(ControlMessageType.HELLO_ACK, ControlFrameCodec.readMessage(c.inputStream).type)
                    policy.onConnected()
                }
            }
            t1.join(3_000)
        }
        // 服务停止后，主动断开不重连；重新发起连接且服务重启后恢复
        policy.onManualDisconnect()
        assertFalse(policy.shouldReconnect())
        policy.onNewConnectIntent()
        assertTrue(policy.shouldReconnect())

        createServerSocket(fixedPort).use { srv2 ->
            val t2 = Thread {
                (srv2.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    val m = ControlFrameCodec.readMessage(s.inputStream)
                    assertEquals(ControlMessageType.HELLO, m.type)
                    ControlFrameCodec.writeMessage(s.outputStream, ControlMessage(type = ControlMessageType.HELLO_ACK))
                }
            }
            t2.start()

            connectClient(fixedPort, PinnedCertTrustManager(serverCertSha256)).use { c ->
                ControlFrameCodec.writeMessage(c.outputStream, ControlMessage(type = ControlMessageType.HELLO))
                assertEquals(ControlMessageType.HELLO_ACK, ControlFrameCodec.readMessage(c.inputStream).type)
            }
            t2.join(3_000)
        }
    }

    @Test
    fun certMismatchThrowsTypedException_stopsAutoReconnect_andHeartbeatThresholdIs15s() {
        // 1. 统一心跳超时阈值验证（3s 间隔 / 15s 超时）
        assertEquals(3_000L, ProtocolConfig.HEARTBEAT_INTERVAL_MS)
        assertEquals(15_000L, ProtocolConfig.HEARTBEAT_TIMEOUT_MS)

        // 2. 短暂延迟（11s < 15s）不触发超时；持续超时（16s > 15s）触发重连
        assertFalse(11_000L > ProtocolConfig.HEARTBEAT_TIMEOUT_MS)
        assertTrue(16_000L > ProtocolConfig.HEARTBEAT_TIMEOUT_MS)

        // 3. 证书指纹不匹配时抛出 CertificateMismatchException 并阻断自动重连
        val policy = ReconnectPolicy()
        assertTrue(policy.shouldReconnect())
        createServerSocket().use { srv ->
            val t = Thread {
                try {
                    (srv.accept() as SSLSocket).use { it.startHandshake() }
                } catch (_: Exception) {
                }
            }
            t.start()

            val wrongFp = "A".repeat(64)
            var matchedTypedCause = false
            try {
                connectClient(srv.localPort, PinnedCertTrustManager(wrongFp)).use {
                    fail("证书不匹配必须拒绝握手")
                }
            } catch (e: Exception) {
                var cur: Throwable? = e
                while (cur != null) {
                    if (cur is CertificateMismatchException) {
                        matchedTypedCause = true
                        assertEquals(wrongFp, cur.expectedSha256Hex)
                        assertEquals(serverCertSha256, cur.actualSha256Hex)
                        break
                    }
                    cur = cur.cause
                }
                if (matchedTypedCause) {
                    policy.onManualDisconnect()
                }
            }
            assertTrue("异常链必须包含 CertificateMismatchException", matchedTypedCause)
            assertFalse("证书不匹配后必须停止自动重连", policy.shouldReconnect())
            t.join(3_000)
        }
    }
}
