package com.arrizolink.headunit

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 百度 CarLife / vivo Jovi InCar 车机端（HU）轻量协议编解码、精简 Protobuf 与 RSA/AES 加密工具。
 *
 * 协议帧格式与消息号参考 MIT 许可的公开 CarLife 协议实现（wangxso/mcarplay），按 ArrizoLink 车机端需求独立精简编写，
 * 不引入 protobuf-java 等外部依赖，保持轻量化与 Android 10 (API 29) 原生兼容。
 */
object CarLifeProtocol {
    // 手机端（MD）监听的 7 个标准 CarLife TCP 端口
    const val PORT_COMMAND = 7240
    const val PORT_VIDEO = 8240
    const val PORT_MEDIA = 9240
    const val PORT_TTS = 9241
    const val PORT_VOICE = 9242
    const val PORT_TOUCH = 9340
    const val PORT_DATA = 9440

    // 车机（HU）-> 手机（MD）控制命令
    const val HU_PROTOCOL_VERSION = 0x18001
    const val HU_INFO = 0x18003
    const val VIDEO_ENCODER_INIT = 0x18007
    const val VIDEO_ENCODER_START = 0x18009
    const val VIDEO_ENCODER_PAUSE = 0x1800A
    const val VIDEO_ENCODER_RESET = 0x1800B
    const val HU_GO_TO_FOREGROUND = 0x18025
    const val HU_STATISTICS = 0x18027
    const val HU_AUTH_REQUEST = 0x18048
    const val HU_AUTH_RESULT = 0x1804A
    const val HU_MD_AUTH_RESULT_ACK = 0x1804C
    const val HU_FEATURE_RESPONSE = 0x18052
    const val HU_RSA_PUBLIC_KEY = 0x1806B
    const val HU_AES_ACK = 0x1806D
    const val HU_THEME_CHANGE = 0x18078

    // 手机（MD）-> 车机（HU）控制命令
    const val MD_PROTOCOL_MATCH = 0x10002
    const val MD_INFO = 0x10004
    const val VIDEO_ENCODER_INIT_DONE = 0x10008
    const val MD_FOREGROUND = 0x1001B
    const val MD_RETURN_TO_CAR = 0x10021
    const val MD_MIC_RECORD_WAKEUP_START = 0x10022
    const val MD_MIC_RECORD_END = 0x10023
    const val MD_MIC_RECORD_RECOG_START = 0x10024
    const val MD_AUTH_RESPONSE = 0x10049
    const val MD_AUTH_RESULT = 0x1004B
    const val MD_FEATURE_REQUEST = 0x10051
    const val MD_RSA_KEY_REQUEST = 0x1006A
    const val MD_AES_SEED = 0x1006C
    const val MD_ENCRYPT_READY = 0x1006E

    // 视频通道（8240）帧类型
    const val VIDEO_FRAME = 0x20001
    const val VIDEO_HEARTBEAT = 0x20002

    // 媒体音频通道（9240）与导航 TTS 通道（9241）帧类型
    const val MEDIA_INIT = 196609
    const val MEDIA_STOP = 196610
    const val MEDIA_PAUSE = 196611
    const val MEDIA_RESUME_PLAY = 196612
    const val MEDIA_DATA = 196614

    const val NAVI_TTS_INIT = 262145
    const val NAVI_TTS_END = 262146
    const val NAVI_TTS_DATA = 262147

    // 语音通道（9242）：下行语音助手播报与上行车机麦克风 PCM 数据
    const val VR_AUDIO_INIT = 327682
    const val VR_AUDIO_DATA = 327683
    const val VR_AUDIO_STOP = 327684
    const val VR_AUDIO_END = 327686 // 0x00050006 (vivo Jovi InCar 语音播报结束帧)
    const val VR_MIC_DATA = 360449 // 0x00058001 (MSG_VR_DATA)
    const val VR_MIC_INTERRUPT = 360450 // 0x00058002 (MSG_VR_AUDIO_INTERRUPT)

    // 触摸与车载硬按键通道（9340）事件类型
    const val TOUCH_DOWN = 425986
    const val TOUCH_UP = 425987
    const val TOUCH_MOVE = 425988
    /** CarlifeCarHardKeyCode{int32 keycode=1}，与触摸同走 9340 通道 */
    const val TOUCH_CAR_HARD_KEY_CODE = 0x68008

    // 百度 CarLife 标准车载硬按键码（CommonParams）
    const val HARD_KEY_PHONE_CALL = 2
    const val HARD_KEY_PHONE_END = 3
    const val HARD_KEY_SEEK_SUB = 15
    const val HARD_KEY_SEEK_ADD = 16
    const val HARD_KEY_MEDIA_START = 31
    const val HARD_KEY_MEDIA_STOP = 32
    const val HARD_KEY_VR_START = 33

    private const val COMMAND_HEADER_SIZE = 8
    private const val MEDIA_HEADER_SIZE = 12
    private const val MAX_COMMAND_BODY = 256 * 1024
    private const val MAX_MEDIA_BODY = 4 * 1024 * 1024

    data class Frame(
        val port: Int,
        val kind: Int,
        val timestamp: Int,
        val payload: ByteArray
    )

    data class DeviceInfo(
        val brand: String,
        val model: String,
        val sdk: String
    )

    data class VideoFormat(
        val width: Int,
        val height: Int,
        val fps: Int
    )

    data class AudioFormat(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int
    )

    fun isMediaChannel(port: Int): Boolean =
        port == PORT_VIDEO || port == PORT_MEDIA || port == PORT_TTS || port == PORT_VOICE

    /** 编码 8 字节控制/触摸通道帧头（Big-Endian: u16 length, u16 reserved, u32 kind） */
    fun encodeCommandFrame(kind: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= 65_535) { "CarLife 控制帧过大: ${payload.size}" }
        return ByteBuffer.allocate(COMMAND_HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putShort(payload.size.toShort())
            .putShort(0)
            .putInt(kind)
            .put(payload)
            .array()
    }

    /** 编码 12 字节音视频通道帧头（Big-Endian: u32 length, u32 timestamp, u32 kind） */
    fun encodeMediaFrame(kind: Int, timestamp: Int = 0, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_MEDIA_BODY) { "CarLife 媒体帧过大: ${payload.size}" }
        return ByteBuffer.allocate(MEDIA_HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size)
            .putInt(timestamp)
            .putInt(kind)
            .put(payload)
            .array()
    }

    fun readFrame(input: InputStream, port: Int): Frame {
        return if (isMediaChannel(port)) {
            val header = readExact(input, MEDIA_HEADER_SIZE)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val length = buf.int
            val timestamp = buf.int
            val kind = buf.int
            require(length in 0..MAX_MEDIA_BODY) { "非法 CarLife 媒体帧长度: $length (port=$port, kind=0x${kind.toString(16)})" }
            Frame(port = port, kind = kind, timestamp = timestamp, payload = readExact(input, length))
        } else {
            val header = readExact(input, COMMAND_HEADER_SIZE)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val length = buf.short.toInt() and 0xFFFF
            buf.short // reserved
            val kind = buf.int
            require(length in 0..MAX_COMMAND_BODY) { "非法 CarLife 控制帧长度: $length" }
            Frame(port = port, kind = kind, timestamp = 0, payload = readExact(input, length))
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) throw EOFException("CarLife Socket 已关闭")
            offset += n
        }
        return out
    }

    // ---- 常用握手与控制 Protobuf 报文构造 ----

    fun protocolVersionPayload(): ByteArray = pbInt(1, 4) + pbInt(2, 1)

    fun huInfoPayload(): ByteArray =
        pbString(1, "Android") +
            pbString(4, "ArrizoLink") +
            pbString(14, "CheryArrizo8") +
            pbString(20, "Android10")

    fun statisticsPayload(): ByteArray =
        pbString(1, "arrizolink-hu") +
            pbString(2, "0.4.0") +
            pbInt(3, 1) +
            pbString(4, "20240001") +
            pbInt(5, 1) +
            pbInt(6, 0) +
            pbInt(7, 0)

    fun newAuthChallenge(): String {
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
        return "2.0;" + nonce.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun authRequestPayload(challenge: String): ByteArray = pbString(1, challenge)

    fun authResultPayload(success: Boolean): ByteArray = pbInt(1, if (success) 1 else 0)

    /** 校验 CarLife 2.0 MD5 摘要，仅用于日志诊断与规范核对 */
    fun verifyVersion2Proof(challenge: String, info: DeviceInfo?, proof: String?): Boolean {
        if (!challenge.startsWith("2.0;") || info == null || proof.isNullOrBlank()) return false
        val nonce = challenge.removePrefix("2.0;")
        val input = "CARLIFE${info.brand}${info.model}${info.sdk}$nonce".toByteArray(Charsets.UTF_8)
        val expected = MessageDigest.getInstance("MD5").digest(input)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return expected.equals(proof.trim(), ignoreCase = true)
    }

    fun featureResponsePayload(
        enableEncryption: Boolean,
        preferVehicleResolution: Boolean = true,
        useVehicleMic: Boolean = false
    ): ByteArray {
        val features = linkedMapOf(
            "CONTENT_ENCRYPTION" to if (enableEncryption) 1 else 0,
            "AUDIO_TRANSMISSION_MODE" to 0,
            // 始终关闭持续唤醒词监听（0），避免与奇瑞原厂“你好小奇”抢占车机麦克风
            "VOICE_WAKEUP" to 0,
            // CarLife 规范：VOICE_MIC 0=车机麦克风(USE_VEHICLE_MIC)，1=手机麦克风(USE_MOBILE_MIC)
            "VOICE_MIC" to if (useVehicleMic) 0 else 1,
            "BLUETOOTH_AUTO_PAIR" to 0,
            "BLUETOOTH_INTERNAL_UI" to 0
        )
        if (preferVehicleResolution) {
            features["DISABLE_RESOLUTION_OPTION"] = 1
        }
        val out = ByteArrayOutputStream()
        out.write(pbInt(1, features.size))
        features.forEach { (key, value) ->
            val entry = pbString(1, key) + pbInt(2, value)
            out.write(pbBytes(2, entry))
        }
        return out.toByteArray()
    }

    fun videoInitPayload(width: Int, height: Int, fps: Int = 30): ByteArray =
        pbInt(1, width) + pbInt(2, height) + pbInt(3, fps)

    fun touchPayload(x: Int, y: Int): ByteArray = pbInt(1, x) + pbInt(2, y)

    fun hardKeyPayload(keyCode: Int): ByteArray = pbInt(1, keyCode)

    /** CarlifeThemeChange{int32 themeModes=1}: 0=日间、1=夜间 */
    fun themeChangePayload(isNight: Boolean): ByteArray = pbInt(1, if (isNight) 1 else 0)

    // ---- Protobuf 字段解析 ----

    fun parseDeviceInfo(payload: ByteArray): DeviceInfo {
        val brand = firstStringField(payload, 4).orEmpty().trim()
        val model = firstStringField(payload, 14).orEmpty().trim()
        val sdk = firstStringField(payload, 20).orEmpty().trim()
        return DeviceInfo(brand = brand, model = model, sdk = sdk)
    }

    fun parseFeatures(payload: ByteArray): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset) ?: break
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (_, len) = readVarint(payload, offset) ?: break
                    offset += len
                }
                1 -> offset += 8
                2 -> {
                    val (lenLong, lenSize) = readVarint(payload, offset) ?: break
                    offset += lenSize
                    val len = lenLong.toInt()
                    if (len < 0 || offset + len > payload.size) break
                    if (field == 2) {
                        val entry = payload.copyOfRange(offset, offset + len)
                        val k = firstStringField(entry, 1)
                        val v = firstIntField(entry, 2)
                        if (k != null && v != null) result[k] = v
                    }
                    offset += len
                }
                5 -> offset += 4
                else -> break
            }
        }
        return result
    }

    fun parseVideoFormat(payload: ByteArray): VideoFormat? {
        val width = firstIntField(payload, 1) ?: return null
        val height = firstIntField(payload, 2) ?: return null
        val fps = firstIntField(payload, 3) ?: 30
        if (width !in 16..4096 || height !in 16..4096) return null
        return VideoFormat(width = width, height = height, fps = fps.coerceIn(1, 120))
    }

    fun parseAudioFormat(payload: ByteArray): AudioFormat? {
        val rate = firstIntField(payload, 1) ?: return null
        val channelField = firstIntField(payload, 2) ?: return null
        val formatField = firstIntField(payload, 3) ?: return null
        if (rate !in 8_000..192_000) return null
        val channels = when (channelField) {
            1, 4, 8 -> 1
            2, 12 -> 2
            else -> return null
        }
        val bits = when (formatField) {
            8, 3 -> 8
            16, 2 -> 16
            else -> return null
        }
        return AudioFormat(sampleRate = rate, channels = channels, bitsPerSample = bits)
    }

    fun firstStringField(payload: ByteArray, fieldNumber: Int): String? {
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset) ?: return null
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (_, len) = readVarint(payload, offset) ?: return null
                    offset += len
                }
                1 -> offset += 8
                2 -> {
                    val (lenLong, lenSize) = readVarint(payload, offset) ?: return null
                    offset += lenSize
                    val len = lenLong.toInt()
                    if (len < 0 || offset + len > payload.size) return null
                    if (field == fieldNumber) {
                        return payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8)
                    }
                    offset += len
                }
                5 -> offset += 4
                else -> return null
            }
        }
        return null
    }

    fun firstIntField(payload: ByteArray, fieldNumber: Int): Int? {
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset) ?: return null
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (value, len) = readVarint(payload, offset) ?: return null
                    offset += len
                    if (field == fieldNumber) return value.toInt()
                }
                1 -> offset += 8
                2 -> {
                    val (lenLong, lenSize) = readVarint(payload, offset) ?: return null
                    offset += lenSize
                    val len = lenLong.toInt()
                    if (len < 0 || offset + len > payload.size) return null
                    offset += len
                }
                5 -> offset += 4
                else -> return null
            }
        }
        return null
    }

    fun pbInt(fieldNumber: Int, value: Int): ByteArray =
        encodeVarint((fieldNumber shl 3).toLong()) + encodeVarint(value.toLong())

    fun pbString(fieldNumber: Int, value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return encodeVarint(((fieldNumber shl 3) or 2).toLong()) + encodeVarint(bytes.size.toLong()) + bytes
    }

    fun pbBytes(fieldNumber: Int, value: ByteArray): ByteArray =
        encodeVarint(((fieldNumber shl 3) or 2).toLong()) + encodeVarint(value.size.toLong()) + value

    private fun encodeVarint(value: Long): ByteArray {
        var remaining = value
        val out = ByteArrayOutputStream()
        while (remaining and 0x7FL.inv() != 0L) {
            out.write(((remaining and 0x7FL) or 0x80L).toInt())
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
        return out.toByteArray()
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var value = 0L
        var shift = 0
        var offset = start
        while (offset < bytes.size && shift < 64) {
            val b = bytes[offset].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            offset++
            if ((b and 0x80) == 0) return value to (offset - start)
            shift += 7
        }
        return null
    }

    fun looksLikeAnnexB(data: ByteArray): Boolean {
        if (data.size < 4) return false
        return (data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte()) ||
            (data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte())
    }
}

/**
 * CarLife 内容加密密钥协商器（RSA-2048 发布公钥，解密手机端下发的 AES Seed）。
 * 车机双核 Cortex-A55 同步生成 RSA-2048 约耗时 2.5~3.0s，因此提供后台预生成池把握手耗时压到毫秒级。
 */
class CarLifeSeedExchange {
    private var keyPair: KeyPair? = null

    fun createPublicKeyBase64(): String {
        val prewarmed = cachedKeyPair.getAndSet(null)
        val pair = prewarmed ?: generateRsa2048KeyPair()
        keyPair = pair
        // 消耗完预热密钥后，顺手在后台为下一次连接准备新的密钥对
        prewarmAsync()
        return Base64.getEncoder().encodeToString(pair.public.encoded)
    }

    fun decryptSeed(encryptedSeedBase64: String): ByteArray? {
        val pair = keyPair ?: return null
        return runCatching {
            val raw = Base64.getDecoder().decode(encryptedSeedBase64.trim())
            Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                init(Cipher.DECRYPT_MODE, pair.private)
                doFinal(raw)
            }
        }.getOrNull()?.takeIf { it.size == 16 || it.size == 24 || it.size == 32 }
    }

    fun clear() {
        keyPair = null
    }

    companion object {
        private val cachedKeyPair = java.util.concurrent.atomic.AtomicReference<KeyPair?>(null)
        private val prewarming = java.util.concurrent.atomic.AtomicBoolean(false)

        fun hasPrewarmedKey(): Boolean = cachedKeyPair.get() != null

        /**
         * 低优先级后台线程预生成一把 RSA-2048 密钥对，不阻塞主线程与解码线程。
         */
        fun prewarmAsync() {
            if (cachedKeyPair.get() != null) return
            if (!prewarming.compareAndSet(false, true)) return
            Thread({
                try {
                    if (cachedKeyPair.get() == null) {
                        val t0 = System.currentTimeMillis()
                        val pair = generateRsa2048KeyPair()
                        cachedKeyPair.set(pair)
                        val cost = System.currentTimeMillis() - t0
                        runCatching {
                            AppLog.info("CarLife", "后台 RSA-2048 密钥预生成完成 (${cost}ms)")
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    prewarming.set(false)
                }
            }, "ArrizoLink-RsaPrewarm").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }

        private fun generateRsa2048KeyPair(): KeyPair {
            return KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048, SecureRandom())
            }.generateKeyPair()
        }
    }
}

/**
 * CarLife 协议要求的内容加解密器（AES/ECB/PKCS5Padding，每次会话使用随机协商密钥）。
 */
class CarLifePayloadCipher(keyBytes: ByteArray) {
    private val keySpec = SecretKeySpec(keyBytes.copyOf(), "AES")

    fun encrypt(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return ByteArray(0)
        @Suppress("GetInstance")
        return Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, keySpec)
            doFinal(payload)
        }
    }

    fun decrypt(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return ByteArray(0)
        @Suppress("GetInstance")
        return Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, keySpec)
            doFinal(payload)
        }
    }
}
