package com.arrizolink.headunit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadunitDiagnosticsAndH264Test {

    @Test
    fun syntheticH264Stream_containsValidSpsPpsAndIdrNals() {
        val stream = H264LocalDecodeTester.buildSyntheticBaselineStream(frameCount = 4)
        assertEquals(160, stream.width)
        assertEquals(96, stream.height)
        assertNotNull(stream.csd0)
        assertNotNull(stream.csd1)
        assertEquals(4, stream.samples.size)

        val spsNals = H264LocalDecodeTester.extractAnnexBNalTypes(stream.csd0!!)
        val ppsNals = H264LocalDecodeTester.extractAnnexBNalTypes(stream.csd1!!)
        val firstFrameNals = H264LocalDecodeTester.extractAnnexBNalTypes(stream.samples[0].data)

        assertEquals(listOf(7), spsNals) // SPS = 7
        assertEquals(listOf(8), ppsNals) // PPS = 8
        assertEquals(listOf(5), firstFrameNals) // IDR = 5
    }

    @Test
    fun headunitReport_distinguishesDeclaredCodecsFromRuntimeH264Result() {
        val testResult = H264DecodeTestResult(
            executed = true,
            success = true,
            modeLabel = "硬解优先",
            sourceGenerator = "测试生成",
            videoWidth = 640,
            videoHeight = 360,
            decoderName = "OMX.test.avc.decoder",
            isHardwareDecoder = true,
            stepCreated = true,
            stepConfigured = true,
            stepStarted = true,
            framesInput = 45,
            framesDecodedAndRendered = 45,
            stepStoppedAndReleased = true,
            elapsedMs = 1520L,
            errorMessage = null
        )

        val report = HeadunitDiagnosticReport(
            collectedAt = "2026-12-15 12:05:00",
            deviceRole = "headunit",
            appVersion = "0.1.0-p01",
            system = SystemHardwareInfo(
                androidVersion = "10",
                apiLevel = 29,
                model = "x9_headunit",
                manufacturer = "Chery",
                hardware = "x9",
                board = "x9",
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
                availableProcessors = 2,
                cpuInfoSummary = "条目数=2",
                totalRamBytes = 4L * 1024 * 1024 * 1024,
                availableRamBytes = 2L * 1024 * 1024 * 1024,
                appHeapMaxBytes = 256L * 1024 * 1024,
                totalStorageBytes = 64L * 1024 * 1024 * 1024,
                availableStorageBytes = 20L * 1024 * 1024 * 1024,
                gpuVendor = "Imagination",
                gpuRenderer = "PowerVR",
                gpuVersion = "OpenGL ES 3.2"
            ),
            display = DisplayCapabilitiesInfo(
                logicalResolution = "1920x720",
                currentWindowSize = "1724x720",
                usableDisplayArea = "1724x720",
                densityDpi = 160,
                densityScale = 1.0f,
                refreshRateHz = 60.0f,
                orientation = "横屏 (Landscape)",
                uiMode = "CAR",
                nightMode = "夜间模式",
                surfaceViewSize = "640x360",
                touchDetectionSummary = "动作=DOWN | 坐标=(100.0, 50.0)"
            ),
            network = NetworkCapabilitiesInfo(
                activeNetworkType = "Wi-Fi",
                wifiState = "已开启",
                localIpv4Addresses = listOf("wlan0: 192.168.33.1"),
                availableInterfaces = listOf("wlan0(192.168.33.1)"),
                routes = listOf("192.168.33.0/24 -> direct (wlan0)"),
                wifiDirectSupported = true,
                bluetoothClassicSupported = true,
                bleSupported = true,
                connectedNetworkDetail = "传输=Wi-Fi"
            ),
            codecs = listOf(
                CodecEntry(
                    mimeType = "video/avc",
                    name = "OMX.test.avc.decoder",
                    isEncoder = false,
                    isHardwareAccelerated = true,
                    isSoftwareOnly = false,
                    widthRange = "64..1920",
                    heightRange = "64..1080",
                    frameRateRange = "1..60",
                    bitrateRange = "1..20000000 bps",
                    profilesAndLevels = listOf("P1/L512"),
                    colorFormats = listOf("YUV420Flexible", "YUV420SemiPlanar"),
                    supportsSurfaceInput = null,
                    surfaceCapabilityNote = "解码器通过 configure(Surface) 输出（不以 COLOR_FormatSurface 判定，需以实测渲染为准）",
                    declarations = listOf(
                        ResolutionDeclaration("1280x720", 1280, 720, true, true)
                    )
                )
            ),
            h264LocalDecodeTest = testResult,
            errors = emptyList()
        )

        val json = JSONObject(report.toJsonString())
        assertEquals("headunit", json.getString("deviceRole"))
        assertEquals("declared", json.getJSONArray("codecs").getJSONObject(0).getString("capabilitySource"))
        val runtimeObj = json.getJSONObject("h264LocalDecodeTest")
        assertTrue(runtimeObj.getBoolean("executed"))
        assertTrue(runtimeObj.getBoolean("success"))
        assertEquals(45, runtimeObj.getInt("framesDecodedAndRendered"))

        val txt = report.toReadableText()
        assertTrue(txt.contains("本地 H.264 视频解码实测（实际运行结果）"))
        assertTrue(txt.contains("仅代表系统声明支持，不等同于实际运行通过"))
    }
}
