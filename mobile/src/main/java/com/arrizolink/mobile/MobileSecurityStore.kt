package com.arrizolink.mobile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.arrizolink.protocol.PairingSecurity
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

data class TrustedHeadunit(
    val deviceId: String,
    val deviceName: String,
    val deviceToken: String,
    val lastIp: String,
    val pairedAtMs: Long,
    val lastConnectedAtMs: Long
)

/**
 * 显式绑定单一 AndroidKeyStore 别名的服务端 KeyManager，
 * 避免 KeyManagerFactory 扫描整个 AndroidKeyStore 时受其他密钥条目（如 AES 密钥）干扰。
 */
private class SingleAliasServerKeyManager(
    private val alias: String,
    private val privateKey: PrivateKey,
    private val certChain: Array<X509Certificate>
) : X509ExtendedKeyManager() {

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = emptyArray()

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(alias)

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = alias

    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String = alias

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == this.alias) certChain else null

    override fun getPrivateKey(alias: String?): PrivateKey? =
        if (alias == this.alias) privateKey else null
}

/**
 * 手机端安全与凭据存储：
 * 1. 使用 AndroidKeyStore 生成/持有 ECDSA P-256 证书，构建标准 TLS 1.2/1.3 服务端上下文。
 *    关键修复：必须声明 KeyProperties.DIGEST_NONE，因为 Android Conscrypt/BoringSSL 在 TLS 握手签名时
 *    会先计算摘要再调用 NONEwithECDSA；同时将证书起始时间前移 1 天避免双端时钟轻微偏差导致校验失败。
 * 2. 使用 AndroidKeyStore AES-256-GCM 密钥加密保存可信车机凭据，绝不明文落盘或写入日志。
 */
class MobileSecurityStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("arrizolink_mobile_sec_prefs", Context.MODE_PRIVATE)

    val localDeviceId: String by lazy {
        val existing = prefs.getString("local_device_id", null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            val generated = "mobile-${UUID.randomUUID().toString().take(12)}"
            prefs.edit().putString("local_device_id", generated).apply()
            generated
        }
    }

    @Synchronized
    fun ensureTlsIdentity(): Pair<SSLContext, String> {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(TLS_KEY_ALIAS)) {
            generateTlsKeyPair()
        }
        val privateKey = ks.getKey(TLS_KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("AndroidKeyStore 未找到 TLS 私钥: $TLS_KEY_ALIAS")
        val rawChain = ks.getCertificateChain(TLS_KEY_ALIAS)
        val certChain = rawChain?.mapNotNull { it as? X509Certificate }?.toTypedArray()
            ?: throw IllegalStateException("AndroidKeyStore 未生成有效 X.509 证书链")
        if (certChain.isEmpty()) {
            throw IllegalStateException("AndroidKeyStore 证书链为空")
        }
        val fingerprintHex = PairingSecurity.sha256FingerprintHex(certChain[0])

        val keyManager = SingleAliasServerKeyManager(TLS_KEY_ALIAS, privateKey, certChain)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(arrayOf(keyManager), null, null)
        return sslContext to fingerprintHex
    }

    private fun generateTlsKeyPair() {
        // 起始时间前移 1 天，避免手机与车机时钟存在数秒~数分钟偏差时触发 CertificateNotYetValidException
        val notBefore = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 5) }
        val spec = KeyGenParameterSpec.Builder(
            TLS_KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setCertificateSubject(X500Principal("CN=ArrizoLinkMobile"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(notBefore.time)
            .setCertificateNotAfter(notAfter.time)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }

    private fun getOrCreateAesKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(AES_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            AES_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(spec)
        return kg.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64:$dataB64"
    }

    private fun decrypt(encoded: String): String? {
        return try {
            val parts = encoded.split(":")
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (_: Exception) {
            AppLog.warn("Security", "解密可信设备存储失败，已安全忽略")
            null
        }
    }

    @Synchronized
    fun listTrustedDevices(): List<TrustedHeadunit> {
        val enc = prefs.getString(KEY_TRUSTED_DEVICES_ENC, null) ?: return emptyList()
        val raw = decrypt(enc) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<TrustedHeadunit>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    TrustedHeadunit(
                        deviceId = obj.getString("deviceId"),
                        deviceName = obj.optString("deviceName", "车机设备"),
                        deviceToken = obj.getString("deviceToken"),
                        lastIp = obj.optString("lastIp", ""),
                        pairedAtMs = obj.optLong("pairedAtMs", 0L),
                        lastConnectedAtMs = obj.optLong("lastConnectedAtMs", 0L)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun findTrustedDevice(deviceId: String): TrustedHeadunit? {
        return listTrustedDevices().firstOrNull { it.deviceId == deviceId }
    }

    @Synchronized
    fun saveTrustedDevice(device: TrustedHeadunit) {
        val updated = listTrustedDevices().filterNot { it.deviceId == device.deviceId } + device
        persistList(updated)
    }

    @Synchronized
    fun removeTrustedDevice(deviceId: String) {
        val updated = listTrustedDevices().filterNot { it.deviceId == deviceId }
        persistList(updated)
    }

    @Synchronized
    fun clearAllTrustedDevices() {
        prefs.edit().remove(KEY_TRUSTED_DEVICES_ENC).apply()
    }

    private fun persistList(list: List<TrustedHeadunit>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(JSONObject().apply {
                put("deviceId", d.deviceId)
                put("deviceName", d.deviceName)
                put("deviceToken", d.deviceToken)
                put("lastIp", d.lastIp)
                put("pairedAtMs", d.pairedAtMs)
                put("lastConnectedAtMs", d.lastConnectedAtMs)
            })
        }
        prefs.edit().putString(KEY_TRUSTED_DEVICES_ENC, encrypt(arr.toString())).apply()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        // 升级为 v2，确保已安装旧版 APK 的手机重新生成包含 DIGEST_NONE 的 ECDSA 密钥
        private const val TLS_KEY_ALIAS = "arrizolink_mobile_tls_v2"
        private const val AES_KEY_ALIAS = "arrizolink_mobile_prefs_key_v1"
        private const val KEY_TRUSTED_DEVICES_ENC = "trusted_headunits_enc_v1"
    }
}
