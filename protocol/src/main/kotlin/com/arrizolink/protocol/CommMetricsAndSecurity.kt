package com.arrizolink.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.X509TrustManager
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * 指数退避 + 随机抖动重连策略，集中管理防止死循环高频重连。
 */
class ReconnectPolicy(
    private val baseDelaysMs: LongArray = ProtocolConfig.RECONNECT_BASE_DELAYS_MS,
    private val jitterRatio: Double = 0.2
) {
    private var attempt = 0
    @Volatile
    private var manualDisconnect = false

    fun onManualDisconnect() {
        manualDisconnect = true
        attempt = 0
    }

    fun onConnected() {
        manualDisconnect = false
        attempt = 0
    }

    fun onNewConnectIntent() {
        manualDisconnect = false
        attempt = 0
    }

    fun shouldReconnect(): Boolean = !manualDisconnect

    fun nextDelayMs(random: Random = Random.Default): Long {
        val idx = attempt.coerceAtMost(baseDelaysMs.lastIndex)
        val base = baseDelaysMs[idx]
        attempt++
        val jitterRange = (base * jitterRatio).roundToLong().coerceAtLeast(1L)
        val offset = random.nextLong(-jitterRange, jitterRange + 1)
        return (base + offset).coerceIn(500L, baseDelaysMs.last())
    }

    fun currentAttempt(): Int = attempt
}

/**
 * RTT 延迟统计器（基于本机单调时钟耗时，不依赖双端系统时间同步）。
 */
data class RttSummary(
    val totalSent: Int,
    val successCount: Int,
    val timeoutCount: Int,
    val minMs: Double,
    val avgMs: Double,
    val maxMs: Double,
    val p95Ms: Double,
    val successRatePercent: Double
)

class RttStats {
    private val samples = mutableListOf<Double>()
    private var timeouts = 0

    @Synchronized
    fun recordSuccess(rttMs: Double) {
        if (rttMs >= 0.0) {
            samples.add(rttMs)
        }
    }

    @Synchronized
    fun recordTimeout() {
        timeouts++
    }

    @Synchronized
    fun reset() {
        samples.clear()
        timeouts = 0
    }

    @Synchronized
    fun snapshot(): RttSummary {
        val total = samples.size + timeouts
        if (samples.isEmpty()) {
            return RttSummary(
                totalSent = total,
                successCount = 0,
                timeoutCount = timeouts,
                minMs = 0.0,
                avgMs = 0.0,
                maxMs = 0.0,
                p95Ms = 0.0,
                successRatePercent = 0.0
            )
        }
        val sorted = samples.sorted()
        val p95Index = (ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return RttSummary(
            totalSent = total,
            successCount = samples.size,
            timeoutCount = timeouts,
            minMs = sorted.first(),
            avgMs = sorted.average(),
            maxMs = sorted.last(),
            p95Ms = sorted[p95Index],
            successRatePercent = if (total > 0) samples.size * 100.0 / total else 0.0
        )
    }
}

/**
 * 吞吐量统计结果（以接收端实际收到的数据量与耗时作为核心依据）。
 */
data class ThroughputResult(
    val direction: String,
    val targetMbps: Double,
    val actualSendMbps: Double,
    val actualReceiveMbps: Double,
    val avgMbps: Double,
    val peakMbps: Double,
    val receivedBytes: Long,
    val sequenceAnomalies: Int,
    val crcErrors: Int,
    val durationMs: Long,
    val completed: Boolean,
    val controlHeartbeatTimeoutsDuringTest: Int = 0,
    val note: String = "",
    val collectedAt: String = "",
    val wifiBand: String = "未知",
    val wifiFreqMhz: Int = 0,
    val wifiChannel: Int? = null,
    val wifiRssiDbm: Int? = null,
    val perSecondMbps: List<Double> = emptyList(),
    val rttAvgMs: Double = 0.0,
    val rttP95Ms: Double = 0.0,
    val rttMaxMs: Double = 0.0,
    val abnormalDisconnects: Int = 0,
    val autoReconnects: Int = 0,
    val processPssMb: Double = 0.0,
    val p03Assessment: String = ""
)

object ThroughputCalculator {
    fun bytesToMbps(bytes: Long, durationMs: Long): Double {
        if (bytes <= 0L || durationMs <= 0L) return 0.0
        return (bytes * 8.0) / (durationMs / 1000.0) / 1_000_000.0
    }
}

/**
 * 配对安全与身份认证核心工具（纯标准 JDK 密码学，不手写加密算法）。
 * - 6 位短配对码仅用于首次配对窗口验证，绝不作为长期密钥。
 * - 长期设备凭据为 256-bit SecureRandom 随机字节。
 * - 会话认证采用标准 HMAC-SHA256 挑战-应答。
 */
object PairingSecurity {

    private val secureRandom = SecureRandom()

    fun generatePairingCode(): String {
        val code = secureRandom.nextInt(900_000) + 100_000
        return code.toString()
    }

    fun generateDeviceToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun computeAuthHmac(deviceToken: String, challenge: String, deviceId: String, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(deviceToken.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val payload = "$challenge|$deviceId|$nonce".toByteArray(Charsets.UTF_8)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload))
    }

    fun verifyAuthHmac(
        deviceToken: String,
        challenge: String,
        deviceId: String,
        nonce: String,
        providedHmac: String
    ): Boolean {
        val expected = computeAuthHmac(deviceToken, challenge, deviceId, nonce)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            providedHmac.toByteArray(Charsets.UTF_8)
        )
    }

    fun sha256FingerprintHex(cert: X509Certificate): String {
        return sha256Hex(cert.encoded)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format(Locale.US, "%02X", it) }
    }

    fun shortFingerprint(fullHex: String): String {
        val clean = fullHex.uppercase(Locale.US).take(12)
        return clean.chunked(4).joinToString("-")
    }
}

/**
 * 首次配对失败次数限制器与短时配对码状态管理。
 */
class PairingGate(
    private val maxFailures: Int = ProtocolConfig.MAX_PAIRING_FAILURES,
    private val lockoutMs: Long = ProtocolConfig.PAIRING_LOCKOUT_MS,
    private val codeTtlMs: Long = ProtocolConfig.PAIRING_CODE_TTL_MS
) {
    private var activeCode: String? = null
    private var codeExpiresAtMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var lockedUntilMs: Long = 0L

    @Synchronized
    fun issueNewCode(nowMs: Long = System.currentTimeMillis()): String {
        val code = PairingSecurity.generatePairingCode()
        activeCode = code
        codeExpiresAtMs = nowMs + codeTtlMs
        return code
    }

    @Synchronized
    fun currentValidCode(nowMs: Long = System.currentTimeMillis()): String? {
        val code = activeCode ?: return null
        return if (nowMs <= codeExpiresAtMs) code else null
    }

    @Synchronized
    fun remainingTtlSec(nowMs: Long = System.currentTimeMillis()): Long {
        if (activeCode == null) return 0L
        return ((codeExpiresAtMs - nowMs).coerceAtLeast(0L)) / 1000L
    }

    @Synchronized
    fun isLocked(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < lockedUntilMs

    @Synchronized
    fun verifyCode(inputCode: String, nowMs: Long = System.currentTimeMillis()): PairingCheckResult {
        if (nowMs < lockedUntilMs) {
            val waitSec = ((lockedUntilMs - nowMs) / 1000L).coerceAtLeast(1L)
            return PairingCheckResult(false, "连续配对失败过多，请 ${waitSec}s 后重试")
        }
        val expected = activeCode
        if (expected == null || nowMs > codeExpiresAtMs) {
            return PairingCheckResult(false, "手机端配对码未生成或已过期，请刷新配对码")
        }
        val matched = MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            inputCode.trim().toByteArray(Charsets.UTF_8)
        )
        if (!matched) {
            consecutiveFailures++
            if (consecutiveFailures >= maxFailures) {
                lockedUntilMs = nowMs + lockoutMs
                consecutiveFailures = 0
                return PairingCheckResult(false, "配对码错误次数过多，已临时锁定 ${lockoutMs / 1000} 秒")
            }
            return PairingCheckResult(false, "配对码错误（剩余尝试次数 ${maxFailures - consecutiveFailures}）")
        }
        consecutiveFailures = 0
        return PairingCheckResult(true, "配对码校验通过")
    }

    @Synchronized
    fun consumeCode() {
        activeCode = null
        codeExpiresAtMs = 0L
        consecutiveFailures = 0
    }
}

data class PairingCheckResult(val ok: Boolean, val reason: String)

/**
 * 不可自动恢复的 TLS 证书指纹不匹配异常，用于明确阻断自动重连并提示用户重新校验身份。
 */
class CertificateMismatchException(
    val expectedSha256Hex: String,
    val actualSha256Hex: String
) : CertificateException(
    "服务端 TLS 证书指纹不匹配（期望 ${PairingSecurity.shortFingerprint(expectedSha256Hex)}，实际 ${PairingSecurity.shortFingerprint(actualSha256Hex)}），拒绝连接"
)

/**
 * 严格证书指纹固定 TrustManager：仅信任与已配对记录 SHA-256 指纹完全一致的服务端证书，严禁信任任意证书。
 */
class PinnedCertTrustManager(
    private val expectedSha256Hex: String
) : X509TrustManager {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificate auth not used")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("服务端未提供证书")
        }
        val actual = PairingSecurity.sha256FingerprintHex(chain[0])
        if (!actual.equals(expectedSha256Hex, ignoreCase = true)) {
            throw CertificateMismatchException(expectedSha256Hex, actual)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * 仅用于首次显式配对会话的证书捕获 TrustManager：
 * 要求服务端提供有效 X.509 证书并记录其 SHA-256 指纹，供后续与手机端配对确认严格绑定；
 * 未经手机端用户确认并校验指纹前，绝不持久化信任。
 */
class PairingCaptureTrustManager : X509TrustManager {
    @Volatile
    var capturedSha256Hex: String? = null
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificate auth not used")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("服务端未提供 X.509 证书")
        }
        chain[0].checkValidity()
        capturedSha256Hex = PairingSecurity.sha256FingerprintHex(chain[0])
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
