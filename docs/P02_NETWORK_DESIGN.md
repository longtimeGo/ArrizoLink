# ArrizoLink P02 无线网络架构设计（P02_NETWORK_DESIGN.md）

## 1. 目标与边界

P02 阶段在手机端（iQOO Z11 Turbo，Android 16）与车机端（奇瑞艾瑞泽8，Android 10）之间建立**安全、低延迟、可诊断、可自动恢复**的局域网双向通信通道，用于验证后续 P03 实时视频投屏所需的网络带宽与稳定性。

- **本阶段不实现**：MediaProjection 屏幕采集、实时 H.264 传输、触摸反控、音频传输、高德 SDK、蓝牙/Wi-Fi Direct 自动建链、Root 或隐藏 API。

---

## 2. 兼容的三种组网方案

| 方案 | 组网方式 | 服务端 / 客户端角色 | 推荐级别 |
| :--- | :--- | :--- | :--- |
| 方案 A：手机热点 | iQOO 手动开启个人热点 -> 车机原厂 Wi-Fi 连接手机热点 | 手机端 TCP Server / 车机端 TCP Client | ⭐ P02 首选验证 |
| 方案 B：车机热点 | 车机原厂设置开启热点 -> 手机连接车机热点 | 手机端 TCP Server / 车机端 TCP Client | 备选兼容 |
| 方案 C：普通局域网 | 手机与车机连入同一路由器 Wi-Fi | 手机端 TCP Server / 车机端 TCP Client | 开发调试兼容 |

---

## 3. 多网络检测与 Socket 绑定策略

- **不假设固定热点 IP**：结合 `ConnectivityManager.allNetworks` + `LinkProperties.linkAddresses` + `NetworkInterface.getNetworkInterfaces()` 共同枚举所有活动 IPv4 地址，优先推荐热点接口（`ap*`/`swlan*`）与 Wi-Fi 接口（`wlan*`），并明确标注 VPN（`tun*`）与蜂窝（`rmnet*`）不建议用于局域网互联。
- **不依赖互联网连通校验**：车机连入无外网局域网或热点时，`NET_CAPABILITY_VALIDATED` 可能为 `false`，系统绝不据此拒绝通信。
- **客户端网络绑定**：车机端 `HeadunitCommClient.openTlsSocket()` 优先查找活动 Wi-Fi / 以太网 `Network` 并调用 `network.bindSocket(rawSocket)`，防止流量误走蜂窝或 VPN 路由。

---

## 4. 双通道与发现端口规划

| 通道 | 传输协议 | 默认端口 | 职责 |
| :--- | :--- | :--- | :--- |
| 控制通道 | TLS 1.2/1.3 over TCP | `18686`（可配置） | 握手、首次配对、HMAC 认证、心跳、RTT 测速、测试消息、吞吐测试控制、后续 P03 控制指令 |
| 数据通道 | TLS 1.2/1.3 over TCP | `18687`（可配置） | P02 独立二进制吞吐量测试（严格绑定已认证控制会话）；预留 P03 实时视频流 |
| 设备发现 | UDP 广播 | `18688`（可配置） | 局域网端点发现（仅广播非敏感信息，不含认证密钥；发现失败不影响手动 IP 连接） |

控制通道与数据通道严格分离，避免高带宽吞吐测试阻塞控制通道心跳与 RTT 探测。

---

## 5. 安全与首次配对架构

1. **服务端 TLS 身份**：手机端通过 `AndroidKeyStore` 生成并持有 ECDSA P-256 密钥对与 X.509 证书（私钥不导出），构建标准 JDK `SSLContext`。
2. **首次配对（TOFU + 显式双端验证）**：
   - 手机端生成 6 位 `SecureRandom` 短时配对码（有效期 120s，连续失败 5 次锁定 60s），**绝不写日志**，也不作为长期密钥。
   - 车机端使用 `PairingCaptureTrustManager` 捕获服务端 X.509 证书 SHA-256 指纹，并在 `PAIR_REQUEST` 中回传 `pairingCode` + `seenCertFingerprint`。
   - 手机端校验配对码与证书指纹一致后，界面弹出显式确认卡片，**必须由用户点击“确认信任配对”**，才会签发 256-bit 随机长期 `deviceToken`。
3. **后续连接（严格证书固定 + 挑战应答）**：
   - 双端使用 `AndroidKeyStore` AES-256-GCM 密钥加密保存可信设备记录与服务端证书 SHA-256 指纹。
   - 车机端后续连接及数据通道建连均使用 `PinnedCertTrustManager`，**仅信任完全匹配的固定证书指纹**，严禁信任任意证书。
   - 控制通道通过随机 `challenge + nonce` 执行 `HMAC-SHA256` 认证；数据通道首帧必须提交 `sessionId|dataChannelToken`，未认证连接一律拒绝。

---

## 6. 心跳、状态机与自动重连

- **统一状态机**：`DISCONNECTED`、`DISCOVERING`、`CONNECTING`、`PAIRING`、`AUTHENTICATING`、`CONNECTED`、`RECONNECTING`、`ERROR`。
- **集中参数（`ProtocolConfig`）**：心跳间隔 `3s`、心跳超时 `10s`、TCP 建连超时 `5s`、指数退避重连 `1s -> 2s -> 4s -> 8s -> max 15s`（带 ±20% 随机抖动）。
- **防冲突与防死循环**：
  - 使用单调递增 `connectionGeneration` 防止旧 Socket 回调覆盖新连接状态。
  - 用户主动断开后立即调用 `reconnectPolicy.onManualDisconnect()` 停止自动重连。
  - 连续 3 次重连旧 IP 失败后自动触发一次短时 UDP 重发现，适配手机热点 IP 变更场景。

---

## 7. 后台运行与原厂兼容性

- **手机端**：采用 `connectedDevice` 前台服务（`MobileLinkService`），通知栏常驻展示连接状态并提供“停止服务”操作；针对 iQOO / OriginOS 后台策略在设置页提供明确手动引导说明，不绕过系统限制。
- **车机端**：保留原厂「返回原厂桌面」能力（`ACTION_MAIN + CATEGORY_HOME`），在设置页提供“返回桌面时保持后台通信”可选项，绝不抢占原厂桌面或干扰原厂 CarPlay / HiCar / 蓝牙 / 车辆设置。
