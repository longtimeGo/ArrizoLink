package com.arrizolink.headunit

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TrustedMobile(
    val serverDeviceId: String,
    val serverDeviceName: String,
    val deviceToken: String,
    val serverCertSha256Hex: String,
    val lastHostIp: String,
    val lastControlPort: Int,
    val pairedAtMs: Long,
    val lastConnectedAtMs: Long
)

/**
 * 车机端可信手机凭据存储：使用 AndroidKeyStore AES-256-GCM 加密保护设备 Token 与固定证书指纹。
 */
class HeadunitSecurityStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("arrizolink_headunit_sec_prefs", Context.MODE_PRIVATE)

    // 内存缓存可信手机列表：避免心跳、视频统计与 UI 刷新每秒重复触发 AndroidKeyStore Binder IPC 解密
    @Volatile
    private var cachedTrustedMobiles: List<TrustedMobile>? = null

    val localDeviceId: String by lazy {
        val existing = prefs.getString("local_device_id", null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            val generated = "headunit-${UUID.randomUUID().toString().take(12)}"
            prefs.edit().putString("local_device_id", generated).apply()
            generated
        }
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
        return "${Base64.encodeToString(iv, Base64.NO_WRAP)}:${Base64.encodeToString(cipherBytes, Base64.NO_WRAP)}"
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
            AppLog.warn("Security", "解密可信手机存储失败，已安全忽略")
            null
        }
    }

    @Synchronized
    fun listTrustedMobiles(): List<TrustedMobile> {
        cachedTrustedMobiles?.let { return it }
        val enc = prefs.getString(KEY_TRUSTED_MOBILES_ENC, null)
        if (enc == null) {
            cachedTrustedMobiles = emptyList()
            return emptyList()
        }
        val raw = decrypt(enc) ?: return emptyList()
        val parsed = try {
            val arr = JSONArray(raw)
            val list = mutableListOf<TrustedMobile>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    TrustedMobile(
                        serverDeviceId = obj.getString("serverDeviceId"),
                        serverDeviceName = obj.optString("serverDeviceName", "手机设备"),
                        deviceToken = obj.getString("deviceToken"),
                        serverCertSha256Hex = obj.getString("serverCertSha256Hex"),
                        lastHostIp = obj.optString("lastHostIp", ""),
                        lastControlPort = obj.optInt("lastControlPort", 18686),
                        pairedAtMs = obj.optLong("pairedAtMs", 0L),
                        lastConnectedAtMs = obj.optLong("lastConnectedAtMs", 0L)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
        cachedTrustedMobiles = parsed
        return parsed
    }

    @Synchronized
    fun findByDeviceId(serverDeviceId: String): TrustedMobile? =
        listTrustedMobiles().firstOrNull { it.serverDeviceId == serverDeviceId }

    @Synchronized
    fun findMostRecent(): TrustedMobile? =
        listTrustedMobiles().maxByOrNull { it.lastConnectedAtMs }

    @Synchronized
    fun saveTrustedMobile(mobile: TrustedMobile) {
        val updated = listTrustedMobiles().filterNot { it.serverDeviceId == mobile.serverDeviceId } + mobile
        persist(updated)
        cachedTrustedMobiles = updated
    }

    @Synchronized
    fun removeTrustedMobile(serverDeviceId: String) {
        val updated = listTrustedMobiles().filterNot { it.serverDeviceId == serverDeviceId }
        persist(updated)
        cachedTrustedMobiles = updated
    }

    @Synchronized
    fun clearAll() {
        prefs.edit().remove(KEY_TRUSTED_MOBILES_ENC).apply()
        cachedTrustedMobiles = emptyList()
    }

    private fun persist(list: List<TrustedMobile>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(JSONObject().apply {
                put("serverDeviceId", m.serverDeviceId)
                put("serverDeviceName", m.serverDeviceName)
                put("deviceToken", m.deviceToken)
                put("serverCertSha256Hex", m.serverCertSha256Hex)
                put("lastHostIp", m.lastHostIp)
                put("lastControlPort", m.lastControlPort)
                put("pairedAtMs", m.pairedAtMs)
                put("lastConnectedAtMs", m.lastConnectedAtMs)
            })
        }
        prefs.edit().putString(KEY_TRUSTED_MOBILES_ENC, encrypt(arr.toString())).apply()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_KEY_ALIAS = "arrizolink_headunit_prefs_key_v1"
        private const val KEY_TRUSTED_MOBILES_ENC = "trusted_mobiles_enc_v1"
    }
}
