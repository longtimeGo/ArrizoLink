package com.arrizolink.protocol

/**
 * ArrizoLink P02 集中通信配置参数，避免超时与端口常量散落在各处。
 */
object ProtocolConfig {
    const val PROTOCOL_VERSION = 1

    const val DEFAULT_CONTROL_PORT = 18686
    const val DEFAULT_DATA_PORT = 18687
    const val DEFAULT_DISCOVERY_PORT = 18688

    /** 控制通道单条消息最大长度：64 KiB，严禁按外部输入任意分配内存 */
    const val MAX_CONTROL_MESSAGE_BYTES = 64 * 1024

    /** 数据通道单帧最大载荷长度：2 MiB（支持 720p/1080p H.264 IDR 关键帧，同时严格防 OOM） */
    const val MAX_DATA_PAYLOAD_BYTES = 2 * 1024 * 1024

    /** 心跳周期（毫秒） */
    const val HEARTBEAT_INTERVAL_MS = 3_000L

    /** 心跳超时（毫秒）：P02.1 双端统一调整为 15 秒以提高短时无线波动容忍度 */
    const val HEARTBEAT_TIMEOUT_MS = 15_000L

    /** TCP 建连超时（毫秒） */
    const val TCP_CONNECT_TIMEOUT_MS = 5_000L

    /** 指数退避重连基础间隔（毫秒），最大 15 秒 */
    val RECONNECT_BASE_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

    /** 首次配对短时验证码有效期（毫秒）：2 分钟 */
    const val PAIRING_CODE_TTL_MS = 120_000L

    /** 连续配对失败上限 */
    const val MAX_PAIRING_FAILURES = 5

    /** 触发配对锁定后的冷却时间（毫秒） */
    const val PAIRING_LOCKOUT_MS = 60_000L

    /** 吞吐量测试默认分块大小：16 KiB（复用缓冲区，不写磁盘） */
    const val SPEED_TEST_CHUNK_BYTES = 16 * 1024
}

/**
 * 双端统一的连接生命周期状态。
 */
enum class ConnectionState(val displayName: String) {
    DISCONNECTED("未连接"),
    DISCOVERING("正在搜索设备"),
    CONNECTING("正在连接"),
    PAIRING("正在配对"),
    AUTHENTICATING("正在身份认证"),
    CONNECTED("已连接"),
    RECONNECTING("断线重连中"),
    ERROR("连接异常")
}
