package com.arrizolink.protocol

import java.io.PrintWriter
import java.io.StringWriter
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLSocket

/**
 * 统一的双端连接诊断阶段常量与异常/TLS 详情格式化工具。
 */
object ConnStage {
    const val TCP_CONNECT_START = "TCP_CONNECT_START"
    const val TCP_CONNECT_SUCCESS = "TCP_CONNECT_SUCCESS"
    const val TCP_ACCEPT_SUCCESS = "TCP_ACCEPT_SUCCESS"
    const val TLS_HANDSHAKE_START = "TLS_HANDSHAKE_START"
    const val TLS_HANDSHAKE_SUCCESS = "TLS_HANDSHAKE_SUCCESS"
    const val TLS_HANDSHAKE_FAILED = "TLS_HANDSHAKE_FAILED"
    const val APPLICATION_HELLO_START = "APPLICATION_HELLO_START"
    const val APPLICATION_HELLO_SENT = "APPLICATION_HELLO_SENT"
    const val APPLICATION_HELLO_RECEIVED = "APPLICATION_HELLO_RECEIVED"
    const val APPLICATION_HELLO_ACK = "APPLICATION_HELLO_ACK"
    const val PAIR_REQUEST_SENT = "PAIR_REQUEST_SENT"
    const val PAIR_REQUEST_RECEIVED = "PAIR_REQUEST_RECEIVED"
    const val PAIR_CONFIRM_SHOWN = "PAIR_CONFIRM_SHOWN"
    const val AUTHENTICATING = "AUTHENTICATING"
    const val CONNECTED = "CONNECTED"
    const val CLOSING = "CLOSING"
}

object TlsDiagnostics {

    fun newConnectionId(): String = "conn-${UUID.randomUUID().toString().take(8)}"

    /**
     * 格式化 TLS 握手成功摘要：TLS 版本、Cipher Suite、对端/本端证书 SHA-256、角色与耗时。
     */
    fun formatTlsSuccess(
        connId: String,
        localRole: String,
        remoteRole: String,
        socket: SSLSocket,
        handshakeElapsedMs: Long,
        fallbackCertSha256Hex: String = ""
    ): String {
        val session = socket.session
        val peerCertHex = try {
            val certs = session.peerCertificates
            val x509 = certs.firstOrNull() as? X509Certificate
            if (x509 != null) PairingSecurity.sha256FingerprintHex(x509) else ""
        } catch (_: Exception) {
            ""
        }
        val certDisplay = when {
            peerCertHex.isNotBlank() -> "peerCertSha256=$peerCertHex"
            fallbackCertSha256Hex.isNotBlank() -> "localServerCertSha256=$fallbackCertSha256Hex (单向TLS无客户端证书)"
            else -> "peerCertSha256=无"
        }
        return "[$connId] ${ConnStage.TLS_HANDSHAKE_SUCCESS} | role=$localRole->$remoteRole | " +
            "tls=${session.protocol} | cipher=${session.cipherSuite} | $certDisplay | elapsed=${handshakeElapsedMs}ms"
    }

    /**
     * 格式化完整异常诊断：完整类名、message、cause 链、当前阶段、关闭原因及完整堆栈。
     */
    fun formatExceptionDetail(
        connId: String,
        stage: String,
        closeInfo: String,
        throwable: Throwable
    ): String {
        val causes = mutableListOf<String>()
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 8) {
            causes.add("${cur.javaClass.name}: ${cur.message ?: "(null)"}")
            cur = cur.cause
            depth++
        }
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return buildString {
            appendLine("[$connId] stage=$stage | closeInfo=$closeInfo")
            appendLine("exception=${throwable.javaClass.name}: ${throwable.message ?: "(null)"}")
            appendLine("causeChain=${causes.joinToString(" -> ")}")
            append(sw.toString().trimEnd())
        }
    }
}
