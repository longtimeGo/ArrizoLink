package com.arrizolink.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CandidateIpv4(
    val interfaceName: String,
    val ipAddress: String,
    val category: String,
    val priority: Int
) {
    fun displayLabel(): String = "$ipAddress ($interfaceName · $category)"
}

data class MobileNetworkSnapshot(
    val activeNetworkSummary: String,
    val wifiEnabledText: String,
    val hotspotStatusText: String,
    val hotspotInterfaceName: String,
    val hotspotIpv4: String,
    val candidates: List<CandidateIpv4>,
    val primaryIp: String?,
    val hasCellularActive: Boolean,
    val hasMultipleInterfaces: Boolean
)

/**
 * 多网络环境 IPv4 检测与 Wi-Fi/热点诊断工具：
 * - 严格使用公开 API，不伪造热点频段/信道/加密方式。
 * - 不将手机连接外部 Wi-Fi（STA）的频段误认为手机自身热点（SoftAP）的工作频段。
 */
object NetworkHelper {

    fun inspect(context: Context): MobileNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val activeSummary = buildActiveSummary(cm)
        val wifiEnabledText = try {
            when (wm?.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> "已开启"
                WifiManager.WIFI_STATE_DISABLED -> "已关闭"
                WifiManager.WIFI_STATE_ENABLING -> "开启中"
                WifiManager.WIFI_STATE_DISABLING -> "关闭中"
                else -> "未知"
            }
        } catch (_: Exception) {
            "未知"
        }

        val map = LinkedHashMap<String, CandidateIpv4>()
        var hasCellular = false

        try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                val linkProps = cm.getLinkProperties(network) ?: continue
                val iface = linkProps.interfaceName ?: "unknown"
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val isCell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val isEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (isCell) hasCellular = true

                for (la in linkProps.linkAddresses) {
                    val addr = la.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val (cat, prio) = classifyInterface(iface, isWifi, isEth, isVpn, isCell)
                        map["$iface|$ip"] = CandidateIpv4(iface, ip, cat, prio)
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "读取 LinkProperties 失败: ${e.message}")
        }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val key = "$name|$ip"
                        if (!map.containsKey(key)) {
                            val (cat, prio) = classifyByName(name)
                            map[key] = CandidateIpv4(name, ip, cat, prio)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "枚举 NetworkInterface 失败: ${e.message}")
        }

        val sorted = map.values.sortedWith(compareBy<CandidateIpv4>({ it.priority }, { it.interfaceName }))
        val hotspotCandidate = sorted.firstOrNull { it.priority == 0 }
            ?: sorted.firstOrNull { it.interfaceName.lowercase().startsWith("wlan") && wifiEnabledText == "已关闭" }
        val preferred = hotspotCandidate ?: sorted.firstOrNull { it.priority <= 2 } ?: sorted.firstOrNull()

        val hotspotStatus = when {
            hotspotCandidate != null -> "检测到疑似活跃热点接口 (${hotspotCandidate.interfaceName})"
            else -> "未检测到独立 SoftAP 接口（系统限制：公开 API 无法直接查询 SoftAP 开关状态）"
        }

        return MobileNetworkSnapshot(
            activeNetworkSummary = activeSummary,
            wifiEnabledText = wifiEnabledText,
            hotspotStatusText = hotspotStatus,
            hotspotInterfaceName = hotspotCandidate?.interfaceName ?: "未知/未开启",
            hotspotIpv4 = hotspotCandidate?.ipAddress ?: "未知",
            candidates = sorted,
            primaryIp = preferred?.ipAddress,
            hasCellularActive = hasCellular,
            hasMultipleInterfaces = sorted.size > 1
        )
    }

    fun buildWifiDiagnosticReportText(
        snap: MobileNetworkSnapshot,
        serverSnapshot: ServerSnapshot
    ): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("=== ArrizoLink 手机端 Wi-Fi 与热点诊断报告 ===")
            appendLine("采集时间: $ts")
            appendLine("Android 版本: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Wi-Fi 客户端状态: ${snap.wifiEnabledText}")
            appendLine("当前默认活动网络: ${snap.activeNetworkSummary}")
            appendLine("蜂窝数据并发状态: ${if (snap.hasCellularActive) "活跃（与热点局域网独立）" else "未检测到活跃蜂窝接口"}")
            appendLine("是否存在多可用接口: ${if (snap.hasMultipleInterfaces) "是 (${snap.candidates.size}个)" else "否"}")
            appendLine()
            appendLine("[手机热点 SoftAP 信息（严格基于公开 API）]")
            appendLine("热点状态: ${snap.hotspotStatusText}")
            appendLine("热点接口名称: ${snap.hotspotInterfaceName}")
            appendLine("热点 IPv4 地址: ${snap.hotspotIpv4}")
            appendLine("热点频段: 系统限制，无法通过公开 API 读取（不以外部 Wi-Fi 频段冒充）")
            appendLine("热点工作频率: 系统限制，无法读取")
            appendLine("热点工作信道: 系统限制，无法读取")
            appendLine("热点加密方式: 系统限制，无法读取")
            appendLine()
            appendLine("[TLS 通信服务监听状态]")
            appendLine("运行状态: ${if (serverSnapshot.running) "运行中" else "已停止"}")
            appendLine("监听端口: 控制 TCP ${serverSnapshot.controlPort} / 数据 TCP ${serverSnapshot.dataPort} / 发现 UDP ${serverSnapshot.discoveryPort}")
            appendLine("推荐连接地址: ${snap.primaryIp ?: "无"}:${serverSnapshot.controlPort}")
            appendLine()
            appendLine("[全部候选 IPv4 接口]")
            if (snap.candidates.isEmpty()) {
                appendLine("无")
            } else {
                snap.candidates.forEach { appendLine("- ${it.displayLabel()}") }
            }
            appendLine()
            appendLine("[2.4GHz / 5GHz 双频兼容性建议]")
            appendLine("1. 当前默认推荐手机开启 2.4GHz 热点以优先保证艾瑞泽8车机兼容性与稳定性（已实测约 6Mbps 吞吐）。")
            appendLine("2. 若车机搜不到 5GHz 热点：请在手机热点设置检查兼容模式、优先使用 WPA2 加密（勿用开放热点）、若支持选信道优先非 DFS 信道，或切回 2.4GHz。")
            appendLine("3. 区分两个阶段：阶段一为车机系统 Wi-Fi 扫描连接热点；阶段二为连入热点后的 ArrizoLink UDP 18688 局域网发现。")
        }
    }

    fun buildWifiDiagnosticReportJson(
        snap: MobileNetworkSnapshot,
        serverSnapshot: ServerSnapshot
    ): String {
        return JSONObject().apply {
            put("collectedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("deviceRole", "mobile")
            put("androidVersion", Build.VERSION.RELEASE ?: "unknown")
            put("apiLevel", Build.VERSION.SDK_INT)
            put("wifiClientState", snap.wifiEnabledText)
            put("activeNetwork", snap.activeNetworkSummary)
            put("cellularActive", snap.hasCellularActive)
            put("multipleInterfaces", snap.hasMultipleInterfaces)
            put("hotspot", JSONObject().apply {
                put("status", snap.hotspotStatusText)
                put("interfaceName", snap.hotspotInterfaceName)
                put("ipv4", snap.hotspotIpv4)
                put("band", "系统限制，无法读取")
                put("frequencyMhz", "系统限制，无法读取")
                put("channel", "系统限制，无法读取")
                put("security", "系统限制，无法读取")
            })
            put("tlsServer", JSONObject().apply {
                put("running", serverSnapshot.running)
                put("primaryIp", snap.primaryIp ?: "")
                put("controlPort", serverSnapshot.controlPort)
                put("dataPort", serverSnapshot.dataPort)
                put("discoveryPort", serverSnapshot.discoveryPort)
            })
            val arr = JSONArray()
            snap.candidates.forEach {
                arr.put(JSONObject().apply {
                    put("interfaceName", it.interfaceName)
                    put("ipAddress", it.ipAddress)
                    put("category", it.category)
                })
            }
            put("candidateInterfaces", arr)
            put("apiLimitationNote", "普通第三方 Android 应用无权调用隐藏 SoftAP API 读取热点频段/信道/加密方式。")
        }.toString(2)
    }

    private fun buildActiveSummary(cm: ConnectivityManager): String {
        return try {
            val active = cm.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            if (caps == null) {
                "无默认活动网络（热点局域网仍可能可用）"
            } else {
                val list = mutableListOf<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) list.add("Wi-Fi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) list.add("蜂窝数据")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) list.add("以太网")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) list.add("VPN")
                list.joinToString(" + ").ifEmpty { "其他网络" }
            }
        } catch (_: Exception) {
            "未知"
        }
    }

    private fun classifyInterface(
        name: String,
        isWifi: Boolean,
        isEth: Boolean,
        isVpn: Boolean,
        isCell: Boolean
    ): Pair<String, Int> {
        val lower = name.lowercase()
        return when {
            isVpn || lower.startsWith("tun") || lower.startsWith("ppp") -> "VPN(不建议)" to 5
            isCell || lower.startsWith("rmnet") || lower.startsWith("ccmni") -> "蜂窝数据(非局域网)" to 4
            lower.startsWith("ap") || lower.startsWith("swlan") || lower.contains("softap") -> "热点接口(推荐)" to 0
            isWifi || lower.startsWith("wlan") -> "Wi-Fi / 热点" to 1
            isEth || lower.startsWith("eth") -> "以太网" to 2
            else -> "其他接口" to 3
        }
    }

    private fun classifyByName(name: String): Pair<String, Int> {
        val lower = name.lowercase()
        return when {
            lower.startsWith("ap") || lower.startsWith("swlan") || lower.contains("softap") -> "热点接口(推荐)" to 0
            lower.startsWith("wlan") -> "Wi-Fi / 热点" to 1
            lower.startsWith("eth") || lower.startsWith("rndis") -> "局域网接口" to 2
            lower.startsWith("tun") || lower.startsWith("ppp") -> "VPN(不建议)" to 5
            lower.startsWith("rmnet") || lower.startsWith("ccmni") -> "蜂窝数据(非局域网)" to 4
            else -> "其他接口" to 3
        }
    }
}
