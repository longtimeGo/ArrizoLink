package com.arrizolink.headunit

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.arrizolink.protocol.WifiBandUtils
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WifiScanEntry(
    val ssid: String,
    val frequencyMhz: Int,
    val channel: Int?,
    val band: String,
    val isDfs: Boolean,
    val rssiDbm: Int,
    val capabilities: String,
    val ageSec: Long
)

data class HeadunitNetworkSnapshot(
    val wifiStateText: String,
    val is5GHzSupported: Boolean,
    val locationPermissionGranted: Boolean,
    val currentSsid: String,
    val currentFreqMhz: Int,
    val currentChannel: Int?,
    val currentBand: String,
    val currentRssiDbm: Int?,
    val currentLinkSpeedMbps: Int?,
    val wifiInterfaceName: String,
    val activeNetworkSummary: String,
    val localIpv4List: List<String>,
    val primaryIp: String?,
    val routes: List<String>,
    val broadcastAddresses: List<InetAddress>,
    val preferredLanNetwork: Network?,
    val lastScanTimeText: String,
    val scanStatusNote: String,
    val scan24GHz: List<WifiScanEntry>,
    val scan5GHz: List<WifiScanEntry>,
    val scanOther: List<WifiScanEntry>
)

/**
 * 车机端多网络探测、Wi-Fi 双频能力诊断与局域网 Socket 绑定辅助工具。
 * 明确区分「阶段一：Android 系统 Wi-Fi 扫描与连接」和「阶段二：ArrizoLink UDP 18688 局域网发现」。
 */
object HeadunitNetworkHelper {

    fun inspect(context: Context): HeadunitNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val hasFineLocation = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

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

        val is5GHzSupported = try {
            wm?.is5GHzBandSupported == true
        } catch (_: Exception) {
            false
        }

        var currentSsid = if (hasFineLocation) "未连接或未知" else "系统权限限制，需定位权限方可读取 SSID"
        var currentFreq = 0
        var currentRssi: Int? = null
        var currentLinkSpeed: Int? = null
        try {
            @Suppress("DEPRECATION")
            val info = wm?.connectionInfo
            if (info != null && info.networkId != -1) {
                if (hasFineLocation) {
                    val rawSsid = info.ssid?.removePrefix("\"")?.removeSuffix("\"")
                    if (!rawSsid.isNullOrBlank() && rawSsid != "<unknown ssid>") {
                        currentSsid = rawSsid
                    }
                }
                if (info.frequency > 0) currentFreq = info.frequency
                if (info.rssi != -127) currentRssi = info.rssi
                if (info.linkSpeed > 0) currentLinkSpeed = info.linkSpeed
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "读取 WifiInfo 失败: ${e.message}")
        }

        var preferredLan: Network? = null
        var wifiIface = "未知"
        val ipList = LinkedHashSet<String>()
        val routes = mutableListOf<String>()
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
                    val iface = lp.interfaceName ?: if (isWifi) "wlan" else "eth"
                    if (isWifi) wifiIface = iface
                    activeSummary.add(if (isWifi) "Wi-Fi($iface)" else "以太网($iface)")
                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { ipList.add("$iface: $it") }
                        }
                    }
                    lp.routes.forEach { r ->
                        val gw = r.gateway?.hostAddress ?: "direct"
                        val rIface = r.`interface` ?: iface
                        routes.add("${r.destination} -> $gw ($rIface)")
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.warn("Net", "读取车机 LinkProperties 失败: ${e.message}")
        }

        try {
            val nifs = NetworkInterface.getNetworkInterfaces()
            while (nifs != null && nifs.hasMoreElements()) {
                val nif = nifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: continue
                val lower = name.lowercase()
                if (lower.startsWith("tun") || lower.startsWith("rmnet") || lower.startsWith("ccmni")) continue
                if (wifiIface == "未知" && lower.startsWith("wlan")) wifiIface = name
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

        val list24 = mutableListOf<WifiScanEntry>()
        val list5 = mutableListOf<WifiScanEntry>()
        val listOther = mutableListOf<WifiScanEntry>()
        var scanNote = if (hasFineLocation) "已授予位置权限，可读取系统最近扫描缓存" else "未授予位置权限，Android 10 禁止读取系统 Wi-Fi 扫描列表（可在能力检测页手动授权）"
        var lastScanTimeText = "未知"

        if (hasFineLocation && wm != null) {
            try {
                @Suppress("DEPRECATION")
                val results = wm.scanResults ?: emptyList()
                val nowUs = SystemClock.elapsedRealtimeNanos() / 1000L
                var freshestAgeSec = Long.MAX_VALUE
                for (sr in results) {
                    val freq = sr.frequency
                    val band = WifiBandUtils.frequencyToBand(freq)
                    val ch = WifiBandUtils.frequencyToChannel(freq)
                    val ageSec = ((nowUs - sr.timestamp).coerceAtLeast(0L)) / 1_000_000L
                    if (ageSec < freshestAgeSec) freshestAgeSec = ageSec
                    @Suppress("DEPRECATION")
                    val ssid = sr.SSID?.ifBlank { "<隐藏SSID>" } ?: "<未知>"
                    val entry = WifiScanEntry(
                        ssid = ssid,
                        frequencyMhz = freq,
                        channel = ch,
                        band = band,
                        isDfs = WifiBandUtils.isDfsChannel(ch),
                        rssiDbm = sr.level,
                        capabilities = sr.capabilities ?: "",
                        ageSec = ageSec
                    )
                    when (band) {
                        "2.4GHz" -> list24.add(entry)
                        "5GHz" -> list5.add(entry)
                        else -> listOther.add(entry)
                    }
                }
                list24.sortByDescending { it.rssiDbm }
                list5.sortByDescending { it.rssiDbm }
                if (results.isNotEmpty() && freshestAgeSec < Long.MAX_VALUE) {
                    lastScanTimeText = "约 ${freshestAgeSec}s 前（共 ${results.size} 个热点：2.4G=${list24.size} / 5G=${list5.size}）"
                } else {
                    lastScanTimeText = "系统扫描缓存为空"
                }
            } catch (e: SecurityException) {
                scanNote = "系统权限拒绝读取 Wi-Fi 扫描列表: ${e.message}"
            } catch (e: Exception) {
                scanNote = "读取 Wi-Fi 扫描列表失败: ${e.message}"
            }
        }

        val list = ipList.toList()
        val primaryIp = list.firstOrNull()?.substringAfter(": ")?.trim()
        return HeadunitNetworkSnapshot(
            wifiStateText = wifiState,
            is5GHzSupported = is5GHzSupported,
            locationPermissionGranted = hasFineLocation,
            currentSsid = currentSsid,
            currentFreqMhz = currentFreq,
            currentChannel = WifiBandUtils.frequencyToChannel(currentFreq),
            currentBand = WifiBandUtils.frequencyToBand(currentFreq),
            currentRssiDbm = currentRssi,
            currentLinkSpeedMbps = currentLinkSpeed,
            wifiInterfaceName = wifiIface,
            activeNetworkSummary = activeSummary.distinct().joinToString(" + ").ifEmpty { "无 Wi-Fi 活动连接" },
            localIpv4List = list,
            primaryIp = primaryIp,
            routes = routes,
            broadcastAddresses = broadcasts.toList(),
            preferredLanNetwork = preferredLan,
            lastScanTimeText = lastScanTimeText,
            scanStatusNote = scanNote,
            scan24GHz = list24,
            scan5GHz = list5,
            scanOther = listOther
        )
    }

    fun buildWifiDiagnosticReportText(snap: HeadunitNetworkSnapshot): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("=== ArrizoLink 车机端 Wi-Fi 双频诊断报告 ===")
            appendLine("采集时间: $ts")
            appendLine("WifiManager.is5GHzBandSupported（仅系统声明，不等同于全部 5GHz 信道均可连接）: ${if (snap.is5GHzSupported) "声明支持" else "不支持"}")
            appendLine("Wi-Fi 状态: ${snap.wifiStateText} | 活动网络: ${snap.activeNetworkSummary}")
            appendLine("当前 Wi-Fi 接口: ${snap.wifiInterfaceName} | 本机 IPv4: ${snap.localIpv4List.ifEmpty { listOf("无") }.joinToString(", ")}")
            appendLine("当前连接 SSID: ${snap.currentSsid}")
            appendLine("当前频段/频率/信道: ${WifiBandUtils.formatFreqAndChannel(snap.currentFreqMhz)}")
            appendLine("当前 RSSI: ${snap.currentRssiDbm?.let { "${it} dBm" } ?: "未知"} | 协商链路速率: ${snap.currentLinkSpeedMbps?.let { "${it} Mbps" } ?: "未知"}")
            appendLine("网关与路由: ${snap.routes.ifEmpty { listOf("无") }.joinToString("; ")}")
            appendLine("Wi-Fi 扫描状态: ${snap.scanStatusNote}")
            appendLine("最近扫描时间: ${snap.lastScanTimeText}")
            appendLine()
            appendLine("[系统 Wi-Fi 扫描结果 - 2.4GHz (${snap.scan24GHz.size}个)]")
            if (snap.scan24GHz.isEmpty()) appendLine("无（或受权限限制）")
            snap.scan24GHz.take(15).forEach {
                appendLine("- ${it.ssid} | ${it.frequencyMhz}MHz (CH${it.channel ?: "?"}) | ${it.rssiDbm}dBm | ${it.capabilities} | ${it.ageSec}s前")
            }
            appendLine()
            appendLine("[系统 Wi-Fi 扫描结果 - 5GHz (${snap.scan5GHz.size}个)]")
            if (snap.scan5GHz.isEmpty()) appendLine("无（若手机开了 5GHz 热点但此处未见，属底层 Wi-Fi 扫描阶段问题，与 UDP 发现无关）")
            snap.scan5GHz.take(15).forEach {
                val dfsTag = if (it.isDfs) " [可能涉及DFS]" else ""
                appendLine("- ${it.ssid} | ${it.frequencyMhz}MHz (CH${it.channel ?: "?"})$dfsTag | ${it.rssiDbm}dBm | ${it.capabilities} | ${it.ageSec}s前")
            }
            if (snap.scanOther.isNotEmpty()) {
                appendLine()
                appendLine("[其他/未知频段 (${snap.scanOther.size}个)]")
                snap.scanOther.take(10).forEach {
                    appendLine("- ${it.ssid} | ${it.frequencyMhz}MHz (${it.band}) | ${it.rssiDbm}dBm")
                }
            }
            appendLine()
            appendLine("[2.4GHz / 5GHz 策略与故障区分]")
            appendLine("• 默认推荐 2.4GHz 手机热点（兼容性与稳定性优先）；5GHz 仅作可选性能优化。")
            appendLine("• 阶段一（系统 Wi-Fi 热点扫描）：若车机搜不到 5GHz 热点，请检查手机热点兼容模式/非 DFS 信道/WPA2 加密，或切回 2.4GHz。")
            appendLine("• 阶段二（ArrizoLink UDP 18688 发现）：仅在车机已连入热点后生效；若 UDP 发现失败可直接用手动 IP 连接。")
        }
    }

    fun buildWifiDiagnosticReportJson(snap: HeadunitNetworkSnapshot): String {
        fun entriesToJson(list: List<WifiScanEntry>): JSONArray = JSONArray().apply {
            list.forEach {
                put(JSONObject().apply {
                    put("ssid", it.ssid)
                    put("frequencyMhz", it.frequencyMhz)
                    put("channel", it.channel ?: JSONObject.NULL)
                    put("band", it.band)
                    put("isDfs", it.isDfs)
                    put("rssiDbm", it.rssiDbm)
                    put("capabilities", it.capabilities)
                    put("ageSec", it.ageSec)
                })
            }
        }
        return JSONObject().apply {
            put("collectedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("deviceRole", "headunit")
            put("wifiState", snap.wifiStateText)
            put("is5GHzBandSupportedDeclared", snap.is5GHzSupported)
            put("locationPermissionGranted", snap.locationPermissionGranted)
            put("currentSsid", snap.currentSsid)
            put("currentFreqMhz", snap.currentFreqMhz)
            put("currentChannel", snap.currentChannel ?: JSONObject.NULL)
            put("currentBand", snap.currentBand)
            put("currentRssiDbm", snap.currentRssiDbm ?: JSONObject.NULL)
            put("currentLinkSpeedMbps", snap.currentLinkSpeedMbps ?: JSONObject.NULL)
            put("wifiInterfaceName", snap.wifiInterfaceName)
            put("localIpv4List", JSONArray(snap.localIpv4List))
            put("routes", JSONArray(snap.routes))
            put("lastScanTime", snap.lastScanTimeText)
            put("scanStatusNote", snap.scanStatusNote)
            put("scan24GHz", entriesToJson(snap.scan24GHz))
            put("scan5GHz", entriesToJson(snap.scan5GHz))
            put("scanOther", entriesToJson(snap.scanOther))
        }.toString(2)
    }
}
