package com.arrizolink.headunit

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

data class HeadunitNetworkSnapshot(
    val wifiEnabled: Boolean,
    val wifiStateText: String,
    val currentBandText: String,
    val linkSpeedMbps: Int?,
    val rssiDbm: Int?,
    val localIpv4: String?,
    val gatewayIp: String?,
    val preferredLanNetwork: Network?
)

/**
 * 车机端轻量化局域网探测工具：
 * 专用于获取手机热点网关 IPv4、Wi-Fi 链路状态与局域网绑定 Network，无额外位置权限需求。
 */
object HeadunitNetworkHelper {

    fun inspect(context: Context): HeadunitNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

        val wifiStateInt = runCatching { wm?.wifiState }.getOrNull()
        val wifiEnabled = wifiStateInt == WifiManager.WIFI_STATE_ENABLED
        val wifiStateText = when (wifiStateInt) {
            WifiManager.WIFI_STATE_ENABLED -> "已开启"
            WifiManager.WIFI_STATE_DISABLED -> "已关闭"
            WifiManager.WIFI_STATE_ENABLING -> "开启中"
            WifiManager.WIFI_STATE_DISABLING -> "关闭中"
            else -> "未知"
        }

        var freqMhz = 0
        var rssiDbm: Int? = null
        var linkSpeedMbps: Int? = null
        runCatching {
            @Suppress("DEPRECATION")
            val info = wm?.connectionInfo
            if (info != null && info.networkId != -1) {
                if (info.frequency > 0) freqMhz = info.frequency
                if (info.rssi != -127) rssiDbm = info.rssi
                if (info.linkSpeed > 0) linkSpeedMbps = info.linkSpeed
            }
        }

        var preferredLan: Network? = null
        var localIp: String? = null

        runCatching {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                val lp = cm.getLinkProperties(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val isEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (isWifi || isEth) {
                    if (preferredLan == null || isWifi) {
                        preferredLan = net
                    }
                    if (localIp == null || isWifi) {
                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                                localIp = addr.hostAddress
                                break
                            }
                        }
                    }
                }
            }
        }

        if (localIp == null) {
            runCatching {
                val nifs = NetworkInterface.getNetworkInterfaces()
                while (nifs != null && nifs.hasMoreElements()) {
                    val nif = nifs.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name?.lowercase() ?: continue
                    if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni")) continue
                    for (ia in nif.interfaceAddresses) {
                        val addr = ia.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            localIp = addr.hostAddress
                            break
                        }
                    }
                    if (localIp != null) break
                }
            }
        }

        return HeadunitNetworkSnapshot(
            wifiEnabled = wifiEnabled,
            wifiStateText = wifiStateText,
            currentBandText = if (freqMhz > 0) formatFreqAndChannel(freqMhz) else "未连接热点",
            linkSpeedMbps = linkSpeedMbps,
            rssiDbm = rssiDbm,
            localIpv4 = localIp,
            gatewayIp = findWifiGatewayIp(context),
            preferredLanNetwork = preferredLan
        )
    }

    private fun formatFreqAndChannel(freqMhz: Int): String {
        val band = when (freqMhz) {
            in 2412..2484 -> "2.4GHz"
            in 5150..5895 -> "5GHz"
            in 5925..7125 -> "6GHz"
            else -> "未知频段"
        }
        val channel = when {
            freqMhz == 2484 -> 14
            freqMhz in 2412..2472 && (freqMhz - 2407) % 5 == 0 -> (freqMhz - 2407) / 5
            freqMhz in 5180..5885 && (freqMhz - 5000) % 5 == 0 -> (freqMhz - 5000) / 5
            else -> null
        }
        return if (channel != null) "$band / CH$channel" else "$band / ${freqMhz}MHz"
    }

    /**
     * 获取车机当前所连 Wi-Fi（手机热点）的默认网关 IPv4（如 10.203.57.31），供一键直连 Jovi InCar / CarLife。
     */
    fun findWifiGatewayIp(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val gw = wm?.dhcpInfo?.gateway ?: 0
            if (gw == 0) return null
            val b0 = gw and 0xFF
            val b1 = (gw ushr 8) and 0xFF
            val b2 = (gw ushr 16) and 0xFF
            val b3 = (gw ushr 24) and 0xFF
            "$b0.$b1.$b2.$b3"
        } catch (_: Exception) {
            null
        }
    }
}
