package com.arrizolink.mobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {

    private fun sampleReport(): DiagnosticReport = DiagnosticReport(
        collectedAt = "2026-12-15 12:00:00",
        deviceRole = "mobile",
        appVersion = "0.1.0-p01",
        system = SystemHardwareInfo(
            androidVersion = "15",
            apiLevel = 35,
            model = "TestPhone",
            manufacturer = "iQOO",
            hardware = "qcom",
            board = "pineapple",
            supportedAbis = listOf("arm64-v8a"),
            availableProcessors = 8,
            cpuInfoSummary = "Hardware=qcom",
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            availableRamBytes = 6L * 1024 * 1024 * 1024,
            appHeapMaxBytes = 512L * 1024 * 1024,
            totalStorageBytes = 256L * 1024 * 1024 * 1024,
            availableStorageBytes = 100L * 1024 * 1024 * 1024,
            gpuVendor = "Qualcomm",
            gpuRenderer = "Adreno",
            gpuVersion = "OpenGL ES 3.2"
        ),
        display = DisplayCapabilitiesInfo(
            logicalResolution = "1260x2800",
            currentWindowSize = "1260x2800",
            usableDisplayArea = "1260x2680",
            densityDpi = 480,
            densityScale = 3.0f,
            refreshRateHz = 120.0f,
            orientation = "竖屏 (Portrait)",
            uiMode = "NORMAL",
            nightMode = "夜间模式"
        ),
        network = NetworkCapabilitiesInfo(
            activeNetworkType = "Wi-Fi",
            wifiState = "已开启",
            localIpv4Addresses = listOf("wlan0: 192.168.33.10"),
            availableInterfaces = listOf("wlan0(192.168.33.10)"),
            routes = listOf("0.0.0.0/0 -> 192.168.33.1 (wlan0)"),
            wifiDirectSupported = true,
            bluetoothClassicSupported = true,
            bleSupported = true,
            connectedNetworkDetail = "传输=Wi-Fi"
        ),
        projectionSupport = ProjectionSupportInfo(
            serviceAvailable = true,
            note = "MediaProjectionManager 可用"
        ),
        codecs = listOf(
            CodecEntry(
                mimeType = "video/avc",
                name = "c2.qti.avc.encoder",
                isEncoder = true,
                isHardwareAccelerated = true,
                isSoftwareOnly = false,
                widthRange = "128..3840",
                heightRange = "128..2160",
                frameRateRange = "1..120",
                bitrateRange = "1..60000000 bps",
                profilesAndLevels = listOf("P8/L4096"),
                colorFormats = listOf("Surface(0x7f000789)"),
                supportsSurfaceInput = true,
                surfaceCapabilityNote = "支持 Surface 输入 (声明含 COLOR_FormatSurface)",
                declarations = listOf(
                    ResolutionDeclaration("1280x720", 1280, 720, true, true)
                )
            )
        ),
        errors = listOf("示例告警")
    )

    @Test
    fun toJsonString_containsRequiredSectionsAndDeclaredSource() {
        val json = JSONObject(sampleReport().toJsonString())
        assertEquals("2026-12-15 12:00:00", json.getString("collectedAt"))
        assertEquals("mobile", json.getString("deviceRole"))
        assertEquals("TestPhone", json.getJSONObject("system").getString("model"))
        assertTrue(json.getJSONObject("mediaProjection").getBoolean("serviceAvailable"))
        val codec = json.getJSONArray("codecs").getJSONObject(0)
        assertEquals("declared", codec.getString("capabilitySource"))
        assertEquals("encoder", codec.getString("role"))
        assertEquals(1, json.getJSONArray("errors").length())
    }

    @Test
    fun toReadableText_andFormatBytes_workAsExpected() {
        val text = sampleReport().toReadableText()
        assertTrue(text.contains("ArrizoLink 手机端设备能力检测报告"))
        assertTrue(text.contains("c2.qti.avc.encoder"))
        assertTrue(text.contains("示例告警"))
        assertEquals("1.00 GB", DiagnosticReport.formatBytes(1024L * 1024L * 1024L))
        assertEquals("512.0 MB", DiagnosticReport.formatBytes(512L * 1024L * 1024L))
    }
}
