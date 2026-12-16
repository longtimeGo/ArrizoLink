package com.arrizolink.headunit

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.DisplayMetrics
import android.view.SurfaceView
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ResolutionDeclaration(
    val label: String,
    val width: Int,
    val height: Int,
    val sizeSupported: Boolean,
    val fps30Supported: Boolean
)

data class CodecEntry(
    val mimeType: String,
    val name: String,
    val isEncoder: Boolean,
    val isHardwareAccelerated: Boolean,
    val isSoftwareOnly: Boolean,
    val widthRange: String,
    val heightRange: String,
    val frameRateRange: String,
    val bitrateRange: String,
    val profilesAndLevels: List<String>,
    val colorFormats: List<String>,
    // 编码器：按 COLOR_FormatSurface 判定 Surface 输入支持；解码器：通过 configure(..., surface, ...) 输出，不以 COLOR_FormatSurface 判定
    val supportsSurfaceInput: Boolean?,
    val surfaceCapabilityNote: String,
    val declarations: List<ResolutionDeclaration>
)

data class SystemHardwareInfo(
    val androidVersion: String,
    val apiLevel: Int,
    val model: String,
    val manufacturer: String,
    val hardware: String,
    val board: String,
    val supportedAbis: List<String>,
    val availableProcessors: Int,
    val cpuInfoSummary: String,
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val appHeapMaxBytes: Long,
    val totalStorageBytes: Long,
    val availableStorageBytes: Long,
    val gpuVendor: String,
    val gpuRenderer: String,
    val gpuVersion: String
)

data class DisplayCapabilitiesInfo(
    val logicalResolution: String,
    val currentWindowSize: String,
    val usableDisplayArea: String,
    val densityDpi: Int,
    val densityScale: Float,
    val refreshRateHz: Float,
    val orientation: String,
    val uiMode: String,
    val nightMode: String,
    val surfaceViewSize: String,
    val touchDetectionSummary: String
)

data class NetworkCapabilitiesInfo(
    val activeNetworkType: String,
    val wifiState: String,
    val localIpv4Addresses: List<String>,
    val availableInterfaces: List<String>,
    val routes: List<String>,
    val wifiDirectSupported: Boolean,
    val bluetoothClassicSupported: Boolean,
    val bleSupported: Boolean,
    val connectedNetworkDetail: String
)

data class HeadunitDiagnosticReport(
    val collectedAt: String,
    val deviceRole: String,
    val appVersion: String,
    val system: SystemHardwareInfo,
    val display: DisplayCapabilitiesInfo,
    val network: NetworkCapabilitiesInfo,
    val codecs: List<CodecEntry>,
    val h264LocalDecodeTest: H264DecodeTestResult?,
    val errors: List<String>
) {

    fun toJsonString(): String {
        val root = JSONObject()
        root.put("collectedAt", collectedAt)
        root.put("deviceRole", deviceRole)
        root.put("appVersion", appVersion)

        root.put("system", JSONObject().apply {
            put("androidVersion", system.androidVersion)
            put("apiLevel", system.apiLevel)
            put("model", system.model)
            put("manufacturer", system.manufacturer)
            put("hardware", system.hardware)
            put("board", system.board)
            put("supportedAbis", JSONArray(system.supportedAbis))
            put("availableProcessors", system.availableProcessors)
            put("cpuInfoSummary", system.cpuInfoSummary)
            put("totalRamBytes", system.totalRamBytes)
            put("availableRamBytes", system.availableRamBytes)
            put("appHeapMaxBytes", system.appHeapMaxBytes)
            put("totalStorageBytes", system.totalStorageBytes)
            put("availableStorageBytes", system.availableStorageBytes)
            put("gpuVendor", system.gpuVendor)
            put("gpuRenderer", system.gpuRenderer)
            put("gpuVersion", system.gpuVersion)
        })

        root.put("display", JSONObject().apply {
            put("logicalResolution", display.logicalResolution)
            put("currentWindowSize", display.currentWindowSize)
            put("usableDisplayArea", display.usableDisplayArea)
            put("densityDpi", display.densityDpi)
            put("densityScale", display.densityScale.toDouble())
            put("refreshRateHz", display.refreshRateHz.toDouble())
            put("orientation", display.orientation)
            put("uiMode", display.uiMode)
            put("nightMode", display.nightMode)
            put("surfaceViewSize", display.surfaceViewSize)
            put("touchDetectionSummary", display.touchDetectionSummary)
        })

        root.put("network", JSONObject().apply {
            put("activeNetworkType", network.activeNetworkType)
            put("wifiState", network.wifiState)
            put("localIpv4Addresses", JSONArray(network.localIpv4Addresses))
            put("availableInterfaces", JSONArray(network.availableInterfaces))
            put("routes", JSONArray(network.routes))
            put("wifiDirectSupported", network.wifiDirectSupported)
            put("bluetoothClassicSupported", network.bluetoothClassicSupported)
            put("bleSupported", network.bleSupported)
            put("connectedNetworkDetail", network.connectedNetworkDetail)
        })

        val codecsArr = JSONArray()
        for (c in codecs) {
            val obj = JSONObject()
            obj.put("mimeType", c.mimeType)
            obj.put("name", c.name)
            obj.put("role", if (c.isEncoder) "encoder" else "decoder")
            obj.put("capabilitySource", "declared")
            obj.put("isHardwareAccelerated", c.isHardwareAccelerated)
            obj.put("isSoftwareOnly", c.isSoftwareOnly)
            obj.put("widthRange", c.widthRange)
            obj.put("heightRange", c.heightRange)
            obj.put("frameRateRange", c.frameRateRange)
            obj.put("bitrateRange", c.bitrateRange)
            obj.put("profilesAndLevels", JSONArray(c.profilesAndLevels))
            obj.put("colorFormats", JSONArray(c.colorFormats))
            obj.put("supportsSurfaceInput", c.supportsSurfaceInput ?: JSONObject.NULL)
            obj.put("surfaceCapabilityNote", c.surfaceCapabilityNote)
            val declArr = JSONArray()
            for (d in c.declarations) {
                declArr.put(JSONObject().apply {
                    put("resolution", d.label)
                    put("sizeSupported", d.sizeSupported)
                    put("fps30Supported", d.fps30Supported)
                })
            }
            obj.put("resolutionDeclarations", declArr)
            codecsArr.put(obj)
        }
        root.put("codecs", codecsArr)
        root.put("h264LocalDecodeTest", h264LocalDecodeTest?.toJson() ?: JSONObject().put("executed", false))
        root.put("errors", JSONArray(errors))
        return root.toString(2)
    }

    fun toReadableText(): String {
        val sb = StringBuilder()
        sb.appendLine("=== ArrizoLink 车机端设备能力检测报告 ===")
        sb.appendLine("采集时间: $collectedAt")
        sb.appendLine("应用版本: $appVersion")
        sb.appendLine()

        sb.appendLine("[1. 系统与硬件]")
        sb.appendLine("Android 版本: ${system.androidVersion} (API ${system.apiLevel})")
        sb.appendLine("设备型号: ${system.manufacturer} ${system.model}")
        sb.appendLine("Hardware / Board: ${system.hardware} / ${system.board}")
        sb.appendLine("支持 ABI: ${system.supportedAbis.joinToString(", ")}")
        sb.appendLine("可用处理器数: ${system.availableProcessors}")
        sb.appendLine("CPU 信息: ${system.cpuInfoSummary}")
        sb.appendLine("RAM: 可用 ${formatBytes(system.availableRamBytes)} / 总计 ${formatBytes(system.totalRamBytes)}")
        sb.appendLine("应用 Heap 上限: ${formatBytes(system.appHeapMaxBytes)}")
        sb.appendLine("内部存储: 可用 ${formatBytes(system.availableStorageBytes)} / 总计 ${formatBytes(system.totalStorageBytes)}")
        sb.appendLine("GPU Vendor: ${system.gpuVendor}")
        sb.appendLine("GPU Renderer: ${system.gpuRenderer}")
        sb.appendLine("OpenGL ES: ${system.gpuVersion}")
        sb.appendLine()

        sb.appendLine("[2. 显示与触摸能力]")
        sb.appendLine("屏幕逻辑分辨率: ${display.logicalResolution}")
        sb.appendLine("当前 Window 尺寸: ${display.currentWindowSize}")
        sb.appendLine("应用可用显示区域: ${display.usableDisplayArea}")
        sb.appendLine("屏幕密度: ${display.densityDpi} dpi (x${display.densityScale})")
        sb.appendLine("刷新率: ${String.format(Locale.US, "%.1f", display.refreshRateHz)} Hz")
        sb.appendLine("屏幕方向: ${display.orientation}")
        sb.appendLine("UI Mode: ${display.uiMode} | 夜间模式: ${display.nightMode}")
        sb.appendLine("SurfaceView 实际尺寸: ${display.surfaceViewSize}")
        sb.appendLine("触摸事件检测: ${display.touchDetectionSummary}")
        sb.appendLine()

        sb.appendLine("[3. 网络与无线能力]")
        sb.appendLine("当前网络类型: ${network.activeNetworkType}")
        sb.appendLine("Wi-Fi 状态: ${network.wifiState}")
        sb.appendLine("本机 IPv4: ${network.localIpv4Addresses.ifEmpty { listOf("无") }.joinToString(", ")}")
        sb.appendLine("可用网络接口: ${network.availableInterfaces.ifEmpty { listOf("无") }.joinToString(", ")}")
        sb.appendLine("路由信息: ${network.routes.ifEmpty { listOf("无") }.joinToString("; ")}")
        sb.appendLine("Wi-Fi Direct: ${boolText(network.wifiDirectSupported)} | 经典蓝牙: ${boolText(network.bluetoothClassicSupported)} | BLE: ${boolText(network.bleSupported)}")
        sb.appendLine("当前连接详情: ${network.connectedNetworkDetail}")
        sb.appendLine()

        sb.appendLine("[4. 本地 H.264 视频解码实测（实际运行结果）]")
        sb.appendLine(h264LocalDecodeTest?.toSummaryText() ?: "尚未运行本地 H.264 解码实测（请在左侧点击实测按钮）")
        sb.appendLine()

        sb.appendLine("[5. MediaCodecList 编解码器清单（仅代表系统声明支持，不等同于实际运行通过）]")
        if (codecs.isEmpty()) {
            sb.appendLine("未枚举到 video/avc 或 video/hevc 编解码器")
        } else {
            for (c in codecs) {
                val role = if (c.isEncoder) "编码器" else "解码器"
                val accel = when {
                    c.isHardwareAccelerated -> "硬件加速"
                    c.isSoftwareOnly -> "纯软件"
                    c.name.startsWith("OMX.google.", ignoreCase = true) ||
                        c.name.startsWith("c2.android.", ignoreCase = true) -> "软件实现(系统未标明 isSoftwareOnly)"
                    else -> "未标明/混合"
                }
                sb.appendLine("- [${c.mimeType}] ${c.name} ($role / $accel)")
                sb.appendLine("  分辨率范围: ${c.widthRange} x ${c.heightRange} | 帧率: ${c.frameRateRange} | 码率: ${c.bitrateRange}")
                sb.appendLine("  Surface 能力: ${c.surfaceCapabilityNote}")
                sb.appendLine("  Profile/Level: ${c.profilesAndLevels.take(6).joinToString(", ").ifEmpty { "无" }}")
                sb.appendLine("  ColorFormat: ${c.colorFormats.take(6).joinToString(", ").ifEmpty { "无" }}")
                val resText = c.declarations.joinToString(" | ") {
                    "${it.label}:${if (it.sizeSupported) "尺寸支持" else "不支持"}/${if (it.fps30Supported) "30fps支持" else "30fps否"}"
                }
                sb.appendLine("  分辨率声明: $resText")
            }
        }
        sb.appendLine()

        sb.appendLine("[6. 检测过程错误记录]")
        if (errors.isEmpty()) {
            sb.appendLine("无")
        } else {
            errors.forEachIndexed { idx, err -> sb.appendLine("${idx + 1}. $err") }
        }
        return sb.toString()
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 0) return "未知"
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1024.0) {
                String.format(Locale.US, "%.2f GB", mb / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MB", mb)
            }
        }

        private fun boolText(value: Boolean): String = if (value) "支持" else "不支持"
    }
}

/**
 * 车机端设备能力检测收集器。
 */
object HeadunitDiagnostics {

    @Volatile private var cachedGpuInfo: Triple<String, String, String>? = null
    @Volatile private var cachedCodecs: List<CodecEntry>? = null

    private val targetResolutions = listOf(
        Triple("640x360", 640, 360),
        Triple("854x480", 854, 480),
        Triple("1280x720", 1280, 720),
        Triple("1920x1080", 1920, 1080)
    )

    fun collect(
        activity: Activity,
        rootView: View,
        surfaceView: SurfaceView,
        touchSummary: String,
        lastH264Test: H264DecodeTestResult?,
        forceRefreshStatic: Boolean = false
    ): HeadunitDiagnosticReport {
        val errors = mutableListOf<String>()
        val collectedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        val systemInfo = collectSystemInfo(activity, errors, forceRefreshStatic)
        val displayInfo = collectDisplayInfo(activity, rootView, surfaceView, touchSummary, errors)
        val networkInfo = collectNetworkInfo(activity, errors)
        val codecs = if (!forceRefreshStatic && cachedCodecs != null) {
            cachedCodecs!!
        } else {
            collectCodecs(errors).also { cachedCodecs = it }
        }

        return HeadunitDiagnosticReport(
            collectedAt = collectedAt,
            deviceRole = "headunit",
            appVersion = BuildConfig.VERSION_NAME,
            system = systemInfo,
            display = displayInfo,
            network = networkInfo,
            codecs = codecs,
            h264LocalDecodeTest = lastH264Test,
            errors = errors
        )
    }

    private fun collectSystemInfo(
        context: Context,
        errors: MutableList<String>,
        forceRefreshStatic: Boolean
    ): SystemHardwareInfo {
        val memInfo = ActivityManager.MemoryInfo()
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getMemoryInfo(memInfo)
        } catch (e: Exception) {
            errors.add("读取内存信息失败: ${e.message}")
        }

        var totalStorage = -1L
        var availStorage = -1L
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            totalStorage = stat.totalBytes
            availStorage = stat.availableBytes
        } catch (e: Exception) {
            errors.add("读取内部存储失败: ${e.message}")
        }

        val cpuSummary = readCpuInfoSummary(errors)
        val gpuTriple = if (!forceRefreshStatic && cachedGpuInfo != null) {
            cachedGpuInfo!!
        } else {
            queryOpenGlInfo(errors).also { cachedGpuInfo = it }
        }

        return SystemHardwareInfo(
            androidVersion = Build.VERSION.RELEASE ?: "unknown",
            apiLevel = Build.VERSION.SDK_INT,
            model = Build.MODEL ?: "unknown",
            manufacturer = Build.MANUFACTURER ?: "unknown",
            hardware = Build.HARDWARE ?: "unknown",
            board = Build.BOARD ?: "unknown",
            supportedAbis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            availableProcessors = Runtime.getRuntime().availableProcessors(),
            cpuInfoSummary = cpuSummary,
            totalRamBytes = memInfo.totalMem,
            availableRamBytes = memInfo.availMem,
            appHeapMaxBytes = Runtime.getRuntime().maxMemory(),
            totalStorageBytes = totalStorage,
            availableStorageBytes = availStorage,
            gpuVendor = gpuTriple.first,
            gpuRenderer = gpuTriple.second,
            gpuVersion = gpuTriple.third
        )
    }

    private fun readCpuInfoSummary(errors: MutableList<String>): String {
        return try {
            val file = File("/proc/cpuinfo")
            if (!file.canRead()) {
                "权限受限，无法读取 /proc/cpuinfo"
            } else {
                val lines = file.readLines()
                val hardware = lines.firstOrNull { it.startsWith("Hardware", ignoreCase = true) }
                    ?.substringAfter(":")?.trim()
                val model = lines.firstOrNull { it.startsWith("model name", ignoreCase = true) }
                    ?.substringAfter(":")?.trim()
                val processorCount = lines.count { it.startsWith("processor", ignoreCase = true) }
                listOfNotNull(
                    hardware?.let { "Hardware=$it" },
                    model?.let { "Model=$it" },
                    if (processorCount > 0) "条目数=$processorCount" else null
                ).joinToString(", ").ifEmpty { "已读取但无摘要字段" }
            }
        } catch (e: Exception) {
            errors.add("读取 /proc/cpuinfo 失败: ${e.message}")
            "读取失败"
        }
    }

    private fun queryOpenGlInfo(errors: MutableList<String>): Triple<String, String, String> {
        var display = EGL14.EGL_NO_DISPLAY
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return Triple("未知", "未知", "EGL_NO_DISPLAY")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return Triple("未知", "未知", "eglInitialize 失败")
            }
            val configAttrs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                return Triple("未知", "未知", "无可用 EGLConfig")
            }
            val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
            val pbufferAttrs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], pbufferAttrs, 0)
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
                return Triple("未知", "未知", "创建离屏 EGL 失败")
            }
            EGL14.eglMakeCurrent(display, surface, surface, context)
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "未知"
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "未知"
            val glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "未知"
            Triple(vendor, renderer, glVersion)
        } catch (e: Exception) {
            errors.add("查询 OpenGL ES 信息失败: ${e.message}")
            Triple("查询失败", "查询失败", e.message ?: "error")
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }

    private fun collectDisplayInfo(
        activity: Activity,
        rootView: View,
        surfaceView: SurfaceView,
        touchSummary: String,
        errors: MutableList<String>
    ): DisplayCapabilitiesInfo {
        val dm = activity.resources.displayMetrics
        var logicalRes = "${dm.widthPixels}x${dm.heightPixels}"
        var windowSize = "${rootView.width}x${rootView.height}"
        var usableArea = "待测量"
        var refreshRate = 0f

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val maxBounds = activity.windowManager.maximumWindowMetrics.bounds
                val curBounds = activity.windowManager.currentWindowMetrics.bounds
                logicalRes = "${maxBounds.width()}x${maxBounds.height()}"
                windowSize = "${curBounds.width()}x${curBounds.height()}"
                val insets = activity.windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())
                val usableW = curBounds.width() - insets.left - insets.right
                val usableH = curBounds.height() - insets.top - insets.bottom
                usableArea = "${usableW}x${usableH} (insets L:${insets.left} T:${insets.top} R:${insets.right} B:${insets.bottom})"
                refreshRate = activity.display?.refreshRate ?: 0f
            } else {
                // Android 10 (API 29) 车机路径：分别采集真实屏幕尺寸与当前窗口可见区域
                @Suppress("DEPRECATION")
                val display = activity.windowManager.defaultDisplay
                val realMetrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(realMetrics)
                logicalRes = "${realMetrics.widthPixels}x${realMetrics.heightPixels}"
                val rect = Rect()
                activity.window.decorView.getWindowVisibleDisplayFrame(rect)
                windowSize = "${rootView.width}x${rootView.height}"
                usableArea = "${rect.width()}x${rect.height()} (${rect.left},${rect.top}-${rect.right},${rect.bottom})"
                @Suppress("DEPRECATION")
                refreshRate = display.refreshRate
            }
        } catch (e: Exception) {
            errors.add("读取显示尺寸失败: ${e.message}")
        }

        val config = activity.resources.configuration
        val orientation = when (config.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> "横屏 (Landscape)"
            Configuration.ORIENTATION_PORTRAIT -> "竖屏 (Portrait)"
            else -> "未定义"
        }
        val uiModeType = when (config.uiMode and Configuration.UI_MODE_TYPE_MASK) {
            Configuration.UI_MODE_TYPE_CAR -> "CAR"
            Configuration.UI_MODE_TYPE_NORMAL -> "NORMAL"
            Configuration.UI_MODE_TYPE_TELEVISION -> "TV"
            else -> "OTHER(${config.uiMode and Configuration.UI_MODE_TYPE_MASK})"
        }
        val nightMode = when (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) {
            Configuration.UI_MODE_NIGHT_YES -> "夜间模式"
            Configuration.UI_MODE_NIGHT_NO -> "日间模式"
            else -> "未定义"
        }

        return DisplayCapabilitiesInfo(
            logicalResolution = logicalRes,
            currentWindowSize = windowSize,
            usableDisplayArea = usableArea,
            densityDpi = dm.densityDpi,
            densityScale = dm.density,
            refreshRateHz = refreshRate,
            orientation = orientation,
            uiMode = uiModeType,
            nightMode = nightMode,
            surfaceViewSize = "${surfaceView.width}x${surfaceView.height}",
            touchDetectionSummary = touchSummary
        )
    }

    private fun collectNetworkInfo(context: Context, errors: MutableList<String>): NetworkCapabilitiesInfo {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val pm = context.packageManager

        var activeType = "无活动网络"
        val routes = mutableListOf<String>()
        var connectedDetail = "无可用详情"

        try {
            val activeNetwork = cm.activeNetwork
            val caps = if (activeNetwork != null) cm.getNetworkCapabilities(activeNetwork) else null
            if (caps != null) {
                val types = mutableListOf<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) types.add("Wi-Fi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) types.add("蜂窝网络")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) types.add("以太网")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) types.add("VPN")
                activeType = types.joinToString(" + ").ifEmpty { "其他" }
                val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                connectedDetail = "传输=$activeType, 声明可联网=$hasInternet, 系统连通校验=$validated, 下行估算=${caps.linkDownstreamBandwidthKbps}kbps"
            }
            val linkProps = if (activeNetwork != null) cm.getLinkProperties(activeNetwork) else null
            if (linkProps != null) {
                linkProps.routes.forEach { route ->
                    val gw = route.gateway?.hostAddress ?: "direct"
                    val iface = route.`interface` ?: linkProps.interfaceName ?: "?"
                    routes.add("${route.destination} -> $gw ($iface)")
                }
            }
        } catch (e: Exception) {
            errors.add("读取活动网络/路由信息失败: ${e.message}")
        }

        val wifiState = try {
            when (wm?.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> "已开启"
                WifiManager.WIFI_STATE_DISABLED -> "已关闭"
                WifiManager.WIFI_STATE_ENABLING -> "开启中"
                WifiManager.WIFI_STATE_DISABLING -> "关闭中"
                else -> "未知"
            }
        } catch (e: Exception) {
            errors.add("读取 Wi-Fi 状态失败: ${e.message}")
            "读取失败"
        }

        val ipv4List = mutableListOf<String>()
        val interfaceList = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses.toList().filterIsInstance<Inet4Address>()
                if (addrs.isNotEmpty()) {
                    val ipStr = addrs.joinToString(",") { it.hostAddress ?: "" }
                    interfaceList.add("${nif.name}($ipStr)")
                    addrs.forEach { addr ->
                        addr.hostAddress?.let { ipv4List.add("${nif.name}: $it") }
                    }
                } else {
                    interfaceList.add("${nif.name}(无IPv4)")
                }
            }
        } catch (e: Exception) {
            errors.add("枚举网络接口失败: ${e.message}")
        }

        return NetworkCapabilitiesInfo(
            activeNetworkType = activeType,
            wifiState = wifiState,
            localIpv4Addresses = ipv4List,
            availableInterfaces = interfaceList,
            routes = routes,
            wifiDirectSupported = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
            bluetoothClassicSupported = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH),
            bleSupported = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            connectedNetworkDetail = connectedDetail
        )
    }

    private fun collectCodecs(errors: MutableList<String>): List<CodecEntry> {
        val result = mutableListOf<CodecEntry>()
        val targetMimes = setOf("video/avc", "video/hevc")
        try {
            val codecInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            for (info in codecInfos) {
                for (mime in info.supportedTypes) {
                    if (mime.lowercase(Locale.US) !in targetMimes) continue
                    try {
                        val caps = info.getCapabilitiesForType(mime)
                        val vcaps = caps.videoCapabilities
                        val widthRange = vcaps?.supportedWidths?.let { "${it.lower}..${it.upper}" } ?: "未知"
                        val heightRange = vcaps?.supportedHeights?.let { "${it.lower}..${it.upper}" } ?: "未知"
                        val fpsRange = vcaps?.supportedFrameRates?.let { "${it.lower}..${it.upper}" } ?: "未知"
                        val bitrateRange = vcaps?.bitrateRange?.let { "${it.lower}..${it.upper} bps" } ?: "未知"
                        val profiles = caps.profileLevels.map { "P${it.profile}/L${it.level}" }.distinct()
                        val colors = caps.colorFormats.map { colorFormatName(it) }.distinct()
                        val hasSurfaceColorFormat = caps.colorFormats.contains(
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                        )
                        val supportsSurfaceInput: Boolean? = if (info.isEncoder) hasSurfaceColorFormat else null
                        val surfaceNote = if (info.isEncoder) {
                            if (hasSurfaceColorFormat) {
                                "支持 Surface 输入 (声明含 COLOR_FormatSurface)"
                            } else {
                                "未声明 Surface 输入 (不含 COLOR_FormatSurface)"
                            }
                        } else {
                            "解码器通过 configure(Surface) 输出（不以 COLOR_FormatSurface 判定，需以实测渲染为准）"
                        }
                        val declarations = targetResolutions.map { (label, w, h) ->
                            val sizeOk = vcaps?.isSizeSupported(w, h) == true
                            val fps30Ok = vcaps?.areSizeAndRateSupported(w, h, 30.0) == true
                            ResolutionDeclaration(label, w, h, sizeOk, fps30Ok)
                        }
                        result.add(
                            CodecEntry(
                                mimeType = mime.lowercase(Locale.US),
                                name = info.name,
                                isEncoder = info.isEncoder,
                                isHardwareAccelerated = info.isHardwareAccelerated,
                                isSoftwareOnly = info.isSoftwareOnly,
                                widthRange = widthRange,
                                heightRange = heightRange,
                                frameRateRange = fpsRange,
                                bitrateRange = bitrateRange,
                                profilesAndLevels = profiles,
                                colorFormats = colors,
                                supportsSurfaceInput = supportsSurfaceInput,
                                surfaceCapabilityNote = surfaceNote,
                                declarations = declarations
                            )
                        )
                    } catch (e: Exception) {
                        errors.add("读取编解码器 ${info.name} ($mime) 能力失败: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            errors.add("枚举 MediaCodecList 失败: ${e.message}")
        }
        return result.sortedWith(
            compareBy<CodecEntry>({ it.mimeType }, { it.isEncoder }, { !it.isHardwareAccelerated }, { it.name })
        )
    }

    private fun colorFormatName(format: Int): String {
        return when (format) {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface -> "Surface(0x7f000789)"
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible -> "YUV420Flexible"
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> "YUV420Planar"
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar -> "YUV420SemiPlanar"
            else -> "0x${format.toString(16)}"
        }
    }
}
