package com.arrizolink.headunit

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class HeadunitNetworkSnapshot(
    val wifiStateText: String,
    val activeNetworkSummary: String,
    val localIpv4List: List<String>,
    val primaryIp: String?,
    val broadcastAddresses: List<InetAddress>,
    val preferredLanNetwork: Network?
)

/**
 * 车机端多网络探测与局域网 Socket 绑定辅助工具：
 * 即使所连手机热点或局域网没有互联网访问能力，也能正确定位 Wi-Fi/以太网接口与广播地址。
 */
object HeadunitNetworkHelper {

    fun inspect(context: Context): HeadunitNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

        val wifiState = try {
            when (wm?.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> "已开启"
                WifiManager.WIFI_STATE_DISABLED -> "已关闭"
                WifiManager.WIFI_STATE_ENABLING -> "开启中"
                WifiManager.WIFI_STATE_DISABLING -> "关闭中"
                else -> "未知"
            }
        } catch (_: Exception) {
            "读取失败"
        }

        var preferredLan: Network? = null
        val ipList = LinkedHashSet<String>()
        val broadcasts = LinkedHashSet<InetAddress>()
        val activeSummary = mutableListOf<String>()

        try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                val lp = cm.getLinkProperties(net) ?: continue
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val isEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if ((isWifi || isEth) && !isVpn) {
                    if (preferredLan == null || isWifi) {
                        preferredLan = net
                    }
                    activeSummary.add(if (isWifi) "Wi-Fi(${lp.interfaceName ?: "wlan"})" else "以太网(${lp.interfaceName ?: "eth"})")
                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { ipList.add("${lp.interfaceName ?: "lan"}: $it") }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "读取车机 LinkProperties 失败: ${e.message}")
        }

        // 枚举 NetworkInterface 获取全部活动 IPv4 及子网广播地址（覆盖车机热点 wlan1/ap0 等场景）
        try {
            val nifs = NetworkInterface.getNetworkInterfaces()
            while (nifs != null && nifs.hasMoreElements()) {
                val nif = nifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: continue
                val lower = name.lowercase()
                if (lower.startsWith("tun") || lower.startsWith("rmnet") || lower.startsWith("ccmni")) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let { ipList.add("$name: $it") }
                        ia.broadcast?.let { broadcasts.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "枚举车机 NetworkInterface 失败: ${e.message}")
        }

        try {
            broadcasts.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }

        val list = ipList.toList()
        val primaryIp = list.firstOrNull()?.substringAfter(": ")?.trim()
        return HeadunitNetworkSnapshot(
            wifiStateText = wifiState,
            activeNetworkSummary = activeSummary.distinct().joinToString(" + ").ifEmpty { "无 Wi-Fi 活动连接（热点/局域网仍可检测）" },
            localIpv4List = list,
            primaryIp = primaryIp,
            broadcastAddresses = broadcasts.toList(),
            preferredLanNetwork = preferredLan
        )
    }
}
