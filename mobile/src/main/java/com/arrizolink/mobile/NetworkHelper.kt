package com.arrizolink.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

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
    val candidates: List<CandidateIpv4>,
    val primaryIp: String?
)

/**
 * 多网络环境 IPv4 检测工具：
 * 结合 NetworkInterface 与 ConnectivityManager/LinkProperties，
 * 兼容手机热点（ap0/wlan1/swlan0）、普通 Wi-Fi、无外网局域网、蜂窝并发及 VPN 并存场景。
 */
object NetworkHelper {

    fun inspect(context: Context): MobileNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeSummary = buildActiveSummary(cm)
        val map = LinkedHashMap<String, CandidateIpv4>()

        // 1. 先通过 ConnectivityManager + LinkProperties 收集系统网络接口 IPv4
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

        // 2. 再通过 NetworkInterface 枚举全部活动接口（可覆盖手机热点 ap0 / swlan0 / wlan1 等未出现在 allNetworks 的接口）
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
        val preferred = sorted.firstOrNull { it.priority <= 2 } ?: sorted.firstOrNull()
        return MobileNetworkSnapshot(
            activeNetworkSummary = activeSummary,
            candidates = sorted,
            primaryIp = preferred?.ipAddress
        )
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
            isCell || lower.startsWith("rmnet") || lower.startsWith("ccmni") -> "蜂窝数据(不建议)" to 4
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
            lower.startsWith("rmnet") || lower.startsWith("ccmni") -> "蜂窝数据(不建议)" to 4
            else -> "其他接口" to 3
        }
    }
}
