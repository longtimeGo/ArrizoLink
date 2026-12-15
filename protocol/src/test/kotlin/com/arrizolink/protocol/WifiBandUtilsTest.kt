package com.arrizolink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiBandUtilsTest {

    @Test
    fun frequencyToChannelAndBand_covers24G5G6GAndSpecialChannels() {
        assertEquals("2.4GHz", WifiBandUtils.frequencyToBand(2412))
        assertEquals(1, WifiBandUtils.frequencyToChannel(2412))
        assertEquals(6, WifiBandUtils.frequencyToChannel(2437))
        assertEquals(11, WifiBandUtils.frequencyToChannel(2462))
        assertEquals(14, WifiBandUtils.frequencyToChannel(2484))

        assertEquals("5GHz", WifiBandUtils.frequencyToBand(5180))
        assertEquals(36, WifiBandUtils.frequencyToChannel(5180))
        assertEquals(40, WifiBandUtils.frequencyToChannel(5200))
        assertEquals(44, WifiBandUtils.frequencyToChannel(5220))
        assertEquals(48, WifiBandUtils.frequencyToChannel(5240))
        assertEquals(149, WifiBandUtils.frequencyToChannel(5745))

        assertFalse(WifiBandUtils.isDfsChannel(36))
        assertFalse(WifiBandUtils.isDfsChannel(149))
        assertTrue(WifiBandUtils.isDfsChannel(52))
        assertTrue(WifiBandUtils.isDfsChannel(100))

        assertEquals("6GHz", WifiBandUtils.frequencyToBand(5955))
        assertEquals(1, WifiBandUtils.frequencyToChannel(5955))

        assertEquals("未知", WifiBandUtils.frequencyToBand(0))
        assertNull(WifiBandUtils.frequencyToChannel(2413))
        assertNull(WifiBandUtils.frequencyToChannel(-1))
    }

    @Test
    fun evaluateForP03_recommendsConservativeParametersWithDisclaimer() {
        val eval6m = WifiBandUtils.evaluateForP03(
            avgReceiveMbps = 6.03,
            minSecondMbps = 5.4,
            avgRttMs = 15.0,
            p95RttMs = 28.0,
            heartbeatTimeouts = 0,
            crcErrors = 0
        )
        assertTrue(eval6m.contains("1280×720"))
        assertTrue(eval6m.contains("不代表已通过 P03 实际视频投屏测试"))

        val evalLow = WifiBandUtils.evaluateForP03(
            avgReceiveMbps = 1.6,
            minSecondMbps = 1.4,
            avgRttMs = 20.0,
            p95RttMs = 35.0,
            heartbeatTimeouts = 1,
            crcErrors = 0
        )
        assertTrue(evalLow.contains("640×360"))
        assertTrue(evalLow.contains("心跳超时"))
    }
}
