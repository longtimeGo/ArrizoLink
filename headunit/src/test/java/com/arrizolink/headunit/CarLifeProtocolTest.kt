package com.arrizolink.headunit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

class CarLifeProtocolTest {

    @Test
    fun commandAndMediaFrameRoundTrip() {
        val cmdPayload = CarLifeProtocol.videoInitPayload(1532, 720, 30)
        val cmdWire = CarLifeProtocol.encodeCommandFrame(CarLifeProtocol.VIDEO_ENCODER_INIT, cmdPayload)
        val decodedCmd = CarLifeProtocol.readFrame(ByteArrayInputStream(cmdWire), CarLifeProtocol.PORT_COMMAND)
        assertEquals(CarLifeProtocol.VIDEO_ENCODER_INIT, decodedCmd.kind)
        val fmt = CarLifeProtocol.parseVideoFormat(decodedCmd.payload)
        assertNotNull(fmt)
        assertEquals(1532, fmt?.width)
        assertEquals(720, fmt?.height)
        assertEquals(30, fmt?.fps)

        val mediaPayload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
        val mediaWire = CarLifeProtocol.encodeMediaFrame(CarLifeProtocol.VIDEO_FRAME, 12345, mediaPayload)
        val decodedMedia = CarLifeProtocol.readFrame(ByteArrayInputStream(mediaWire), CarLifeProtocol.PORT_VIDEO)
        assertEquals(CarLifeProtocol.VIDEO_FRAME, decodedMedia.kind)
        assertEquals(12345, decodedMedia.timestamp)
        assertArrayEquals(mediaPayload, decodedMedia.payload)
    }

    @Test
    fun featureMapAndAudioFormatParsing() {
        val featuresWire = CarLifeProtocol.featureResponsePayload(enableEncryption = true, preferVehicleResolution = true)
        val parsed = CarLifeProtocol.parseFeatures(featuresWire)
        assertEquals(1, parsed["CONTENT_ENCRYPTION"])
        assertEquals(1, parsed["DISABLE_RESOLUTION_OPTION"])
        assertEquals(0, parsed["AUDIO_TRANSMISSION_MODE"])

        val audioInit = CarLifeProtocol.pbInt(1, 48000) + CarLifeProtocol.pbInt(2, 12) + CarLifeProtocol.pbInt(3, 16)
        val audioFmt = CarLifeProtocol.parseAudioFormat(audioInit)
        assertNotNull(audioFmt)
        assertEquals(48000, audioFmt?.sampleRate)
        assertEquals(2, audioFmt?.channels)
        assertEquals(16, audioFmt?.bitsPerSample)
    }

    @Test
    fun rsaSeedExchangeAndAesRoundTrip() {
        val exchange = CarLifeSeedExchange()
        val pubB64 = exchange.createPublicKeyBase64()
        val pubKey = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)))
        val rawSeed = "0123456789abcdef".toByteArray(Charsets.UTF_8)
        val encryptedSeed = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.ENCRYPT_MODE, pubKey)
            Base64.getEncoder().encodeToString(doFinal(rawSeed))
        }
        val decrypted = exchange.decryptSeed(encryptedSeed)
        assertNotNull(decrypted)
        assertArrayEquals(rawSeed, decrypted)

        val cipher = CarLifePayloadCipher(decrypted!!)
        val plain = "ArrizoLink-CarLife-Test".toByteArray(Charsets.UTF_8)
        val sealed = cipher.encrypt(plain)
        assertTrue(!plain.contentEquals(sealed))
        assertArrayEquals(plain, cipher.decrypt(sealed))
    }

    @Test
    fun rsaPrewarmProducesValidKeyPair() {
        CarLifeSeedExchange.prewarmAsync()
        var waitedMs = 0
        while (!CarLifeSeedExchange.hasPrewarmedKey() && waitedMs < 5000) {
            Thread.sleep(50)
            waitedMs += 50
        }
        assertTrue("后台预热应在 5 秒内完成", CarLifeSeedExchange.hasPrewarmedKey())
        val exchange = CarLifeSeedExchange()
        val pubB64 = exchange.createPublicKeyBase64()
        assertTrue(pubB64.length > 200)
    }

    @Test
    fun hardKeyFrameRoundTrip() {
        val wire = CarLifeProtocol.encodeCommandFrame(
            CarLifeProtocol.TOUCH_CAR_HARD_KEY_CODE,
            CarLifeProtocol.hardKeyPayload(CarLifeProtocol.HARD_KEY_SEEK_ADD)
        )
        val decoded = CarLifeProtocol.readFrame(ByteArrayInputStream(wire), CarLifeProtocol.PORT_TOUCH)
        assertEquals(CarLifeProtocol.TOUCH_CAR_HARD_KEY_CODE, decoded.kind)
        assertEquals(CarLifeProtocol.HARD_KEY_SEEK_ADD, CarLifeProtocol.firstIntField(decoded.payload, 1))
    }

    @Test
    fun vehicleMicFeatureAndVrAudioFrameRoundTrip() {
        val mobileMic = CarLifeProtocol.parseFeatures(
            CarLifeProtocol.featureResponsePayload(enableEncryption = true, preferVehicleResolution = true, useVehicleMic = false)
        )
        assertEquals(1, mobileMic["VOICE_MIC"])
        assertEquals(0, mobileMic["VOICE_WAKEUP"])

        val vehicleMic = CarLifeProtocol.parseFeatures(
            CarLifeProtocol.featureResponsePayload(enableEncryption = true, preferVehicleResolution = true, useVehicleMic = true)
        )
        assertEquals(0, vehicleMic["VOICE_MIC"])
        assertEquals(0, vehicleMic["VOICE_WAKEUP"])

        val pcmSample = byteArrayOf(0x00, 0x10, 0x00, 0x20, 0x00, (-0x10).toByte(), 0x00, 0x00)
        assertEquals(0x2000, CarLifeVoiceRecorder.computePeakAmplitude(pcmSample))
        assertTrue(CarLifeVoiceRecorder.computeRmsDb(pcmSample) > -30.0)

        val vrWire = CarLifeProtocol.encodeMediaFrame(CarLifeProtocol.VR_MIC_DATA, 1234, pcmSample)
        val decodedVr = CarLifeProtocol.readFrame(ByteArrayInputStream(vrWire), CarLifeProtocol.PORT_VOICE)
        assertEquals(CarLifeProtocol.VR_MIC_DATA, decodedVr.kind)
        assertArrayEquals(pcmSample, decodedVr.payload)
    }

    @Test
    fun h264AnnexBSplitAndBoundedQueueCongestionRecovery() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val (parsedSps, parsedPps) = H264AnnexBHelper.splitSpsPps(sps + pps)
        assertArrayEquals(sps, parsedSps)
        assertArrayEquals(pps, parsedPps)

        val q = BoundedVideoFrameQueue(maxFrames = 2, maxBytes = 1024)
        q.offer(VideoFramePacket(1, DataFrameType.VIDEO_CONFIG_DATA, 1, 0L, sps + pps))
        q.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_IDR, 2, 100L, byteArrayOf(0, 0, 0, 1, 0x65)))
        // 触发拥塞丢帧，保留配置帧并进入等待下一个 IDR 状态
        val dropped = q.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_DELTA, 3, 200L, byteArrayOf(0, 0, 0, 1, 0x41)))
        assertTrue(dropped)
        assertTrue(q.totalDropped() >= 2L)
        // 新 IDR 到达后恢复入队
        q.offer(VideoFramePacket(1, DataFrameType.VIDEO_FRAME_IDR, 4, 300L, byteArrayOf(0, 0, 0, 1, 0x65)))
        assertEquals(2, q.size())
    }
}
