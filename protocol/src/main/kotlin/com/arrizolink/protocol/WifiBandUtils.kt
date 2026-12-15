package com.arrizolink.protocol

import java.util.Locale

/**
 * Wi-Fi 频率、信道、频段、DFS 提示与 P03 视频投屏网络能力初步评估工具。
 * 仅做纯计算与建议，不依赖隐藏 API，也不将网络评估等同于实际视频编解码通过。
 */
object WifiBandUtils {

    fun frequencyToBand(freqMhz: Int): String = when {
        freqMhz in 2412..2484 -> "2.4GHz"
        freqMhz in 5150..5895 -> "5GHz"
        freqMhz in 5925..7125 -> "6GHz"
        else -> "未知"
    }

    /**
     * 标准 IEEE 802.11 中心频率 (MHz) -> 信道号转换。
     * 特殊信道：2484 MHz -> 信道 14；未知频率返回 null。
     */
    fun frequencyToChannel(freqMhz: Int): Int? = when {
        freqMhz == 2484 -> 14
        freqMhz in 2412..2472 && (freqMhz - 2407) % 5 == 0 -> (freqMhz - 2407) / 5
        freqMhz in 5180..5885 && (freqMhz - 5000) % 5 == 0 -> (freqMhz - 5000) / 5
        freqMhz in 5955..7115 && (freqMhz - 5950) % 5 == 0 -> (freqMhz - 5950) / 5
        else -> null
    }

    /**
     * 判断 5GHz 信道是否位于常见 DFS（雷达动态频率选择）区间（52..144）。
     * 仅作兼容性排查提示，不能单凭此判定实际连接失败原因。
     */
    fun isDfsChannel(channel: Int?): Boolean {
        return channel != null && channel in 52..144
    }

    fun formatFreqAndChannel(freqMhz: Int): String {
        if (freqMhz <= 0) return "未知"
        val band = frequencyToBand(freqMhz)
        val ch = frequencyToChannel(freqMhz)
        val dfs = if (isDfsChannel(ch)) " (可能涉及DFS信道)" else ""
        return if (ch != null) {
            "$band / ${freqMhz}MHz / 信道$ch$dfs"
        } else {
            "$band / ${freqMhz}MHz / 信道未知"
        }
    }

    /**
     * 基于实测持续吞吐量、波动、RTT 与心跳稳定性，为 P03 给出初步 H.264 参数建议。
     * 注意：此结果仅为网络链路评估，不代表已通过实际 H.264 视频投屏测试。
     */
    fun evaluateForP03(
        avgReceiveMbps: Double,
        minSecondMbps: Double,
        avgRttMs: Double,
        p95RttMs: Double,
        heartbeatTimeouts: Int,
        crcErrors: Int
    ): String {
        if (avgReceiveMbps <= 0.0) {
            return "暂无有效吞吐实测数据，无法给出 P03 网络评估"
        }
        val stable = heartbeatTimeouts == 0 && crcErrors == 0 && (p95RttMs == 0.0 || p95RttMs <= 80.0)
        // 留出约 25%~30% 网络余量用于控制、触控、音频及无线波动
        val safeVideoBudgetMbps = minOf(avgReceiveMbps * 0.72, if (minSecondMbps > 0.0) minSecondMbps * 0.85 else avgReceiveMbps * 0.72)

        val recommendation = when {
            safeVideoBudgetMbps >= 6.0 && stable -> "建议优先试测 1280×720@30fps (3~5Mbps)，具备试测 1920×1080@30fps (6~10Mbps) 的网络余量"
            safeVideoBudgetMbps >= 3.0 && stable -> "建议初始采用 1280×720@30fps (3~5Mbps)"
            safeVideoBudgetMbps >= 2.0 -> "建议初始采用 854×480@30fps (2~3Mbps)"
            safeVideoBudgetMbps >= 1.0 -> "建议初始采用 640×360@30fps (1~2Mbps)"
            else -> "当前网络余量偏低（<1Mbps），建议先优化热点距离/干扰后再进入 P03"
        }
        val warning = buildString {
            if (heartbeatTimeouts > 0) append("；注意：高负载期间出现 $heartbeatTimeouts 次心跳超时")
            if (crcErrors > 0) append("；注意：出现 $crcErrors 次 CRC 校验错误")
            if (avgRttMs > 40.0) append("；注意：平均 RTT 偏高(${String.format(Locale.US, "%.1f", avgRttMs)}ms)")
        }
        return "$recommendation（网络可用视频预算约 ${String.format(Locale.US, "%.2f", safeVideoBudgetMbps)}Mbps，仅作网络评估，不代表已通过 P03 实际视频投屏测试$warning）"
    }
}
