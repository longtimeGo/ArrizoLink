# ArrizoLink P02 / P03 通信与视频传输协议规范（COMMUNICATION_PROTOCOL.md）

> 协议实现位于共享纯 JVM 模块 `protocol`（`com.arrizolink.protocol`），双端（`mobile` / `headunit`）直接复用同一套编解码器，确保协议完全一致。

---

## 1. 控制通道协议（TLS over TCP，默认端口 `18686`）

### 1.1 帧封装

```text
+-----------------------------------+------------------------------------------+
| Length (4 bytes, Big-Endian Int)  | UTF-8 JSON Payload (1 .. 65536 bytes)    |
+-----------------------------------+------------------------------------------+
```

- **最大长度限制**：`MAX_CONTROL_MESSAGE_BYTES = 65536`（64 KiB）。接收端先校验 `length in 1..65536` 再分配缓冲区，防止恶意或损坏长度导致 OOM。
- **粘包/拆包处理**：`ControlFrameCodec.readMessage` 使用 `DataInputStream.readInt()` + `readFully(buffer)` 精确读取完整报文；流提前中断或 JSON 语法错误抛出 `ProtocolException`。
- **版本校验**：`protocolVersion` 当前固定为 `1`，不匹配时抛出 `IncompatibleProtocolVersionException`。

### 1.2 JSON 消息结构

```json
{
  "protocolVersion": 1,
  "type": "PING",
  "messageId": "uuid",
  "timestamp": 1734260000000,
  "sessionId": "session-uuid",
  "data": {}
}
```

### 1.3 消息类型清单

| 类型 | 方向 | 是否要求已认证 | 说明 |
| :--- | :--- | :--- | :--- |
| `HELLO` | 车机 → 手机 | 否 | 携带车机 `deviceId`、`deviceName`、`platform` |
| `HELLO_ACK` | 手机 → 车机 | 否 | 返回 `serverDeviceId`、`serverDeviceName`、`dataPort`、随机 `challenge`、`alreadyPaired`、`certFingerprintShort` |
| `PAIR_REQUEST` | 车机 → 手机 | 否 | 携带 `deviceId`、`deviceName`、`pairingCode`、`seenCertFingerprint` |
| `PAIR_RESPONSE` | 手机 → 车机 | 否 | 经用户确认后返回 `accepted`、`deviceToken`、`serverCertFingerprint`（或 `reason`） |
| `AUTH_REQUEST` | 车机 → 手机 | 否 | 携带 `deviceId`、`deviceName`、`nonce`、`hmac`（`HMAC-SHA256(deviceToken, challenge|deviceId|nonce)`） |
| `AUTH_RESPONSE` | 手机 → 车机 | 否 | 返回 `authenticated`、`sessionId`、`dataChannelToken`、`dataPort` |
| `DEVICE_INFO` | 车机 ↔ 手机 | 是 | 同步设备名称、平台及实际窗口尺寸 |
| `PING` / `PONG` | 双向 | 是 | 3s 心跳保活与 RTT 单调时钟探测 |
| `TEST_MESSAGE` / `TEST_MESSAGE_ACK` | 双向 | 是 | 双向文本消息验证与回执 |
| `SPEED_TEST_START` | 车机 → 手机 | 是 | 协商方向（`MOBILE_TO_HEADUNIT` / `HEADUNIT_TO_MOBILE`）、目标速率（Mbps）、时长（s） |
| `SPEED_TEST_STOP` | 双向 | 是 | 立即终止当前吞吐量测试 |
| `SPEED_TEST_RESULT` | 接收端 → 发送端 | 是 | 汇报接收侧实测吞吐率、峰值、序列异常、CRC32 错误与并发心跳超时数 |
| `ERROR` | 双向 | 否 | 错误码（如 `NOT_AUTHENTICATED`、`AUTH_FAILED`、`SESSION_BUSY`、`PROTOCOL_ERROR`）与原因 |
| `DISCONNECT` | 双向 | 否 | 通知对端主动断开连接 |
| `VIDEO_START` | 手机 → 车机 | 是 | 发起投屏会话（携带 `streamId`、`dataPort`、`codec`、`format`） |
| `VIDEO_START_ACK` | 车机 → 手机 | 是 | 确认接受/拒绝投屏会话（`streamId`、`accepted`、`reason`） |
| `VIDEO_CONFIG` | 手机 → 车机 | 是 | 同步编码器输出分辨率、FPS、码率、编码器名（分辨率变化/旋转时重发） |
| `VIDEO_PAUSE` / `VIDEO_RESUME` | 手机 → 车机 | 是 | 手机息屏/锁屏暂停与亮屏恢复通知 |
| `VIDEO_STOP` | 双向 | 是 | 任意一端主动停止视频投屏（不销毁控制会话） |
| `VIDEO_ERROR` | 手机 → 车机 | 是 | 硬件编码或采集异常上报 |
| `VIDEO_KEYFRAME_REQUEST` | 车机 → 手机 | 是 | Surface 重建、解码异常或队列拥塞时请求立即下发 IDR 关键帧 |
| `VIDEO_STATS` | 车机 → 手机 | 是 | 预留解码侧统计上报 |
| `UNKNOWN` | 内部兼容 | - | 收到未知未来消息类型时安全降级忽略，不崩溃 |

---

## 2. 数据通道二进制帧协议（TLS over TCP，默认端口 `18687`）

### 2.1 帧结构（大端字节序，固定 24 字节头）

| 偏移 | 字段 | 长度 | 类型 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0` | `version` | 1 B | uint8 | 协议版本（当前为 `1`） |
| `1` | `frameType` | 1 B | uint8 | `0x01=AUTH`, `0x02=AUTH_OK`, `0x03=AUTH_FAIL`, `0x10=SPEED_TEST_DATA`, `0x11=SPEED_TEST_END`, `0x20=VIDEO_CONFIG_DATA (SPS/PPS)`, `0x21=VIDEO_FRAME_IDR`, `0x22=VIDEO_FRAME_DELTA` |
| `2..3` | `flags` | 2 B | uint16 | 视频帧中承载 16 位无符号 `streamId`，用于隔离新旧视频会话 |
| `4..7` | `sequence` | 4 B | int32 BE | 单调递增帧序列号 |
| `8..15` | `timestampNs` | 8 B | int64 BE | 测速帧为单调时钟纳秒；视频帧为 MediaCodec PTS（微秒） |
| `16..19` | `crc32` | 4 B | int32 BE | 载荷 CRC32 校验和 |
| `20..23` | `payloadLength` | 4 B | int32 BE | 载荷长度（P03 调整上限为 `0..2097152`，即最大 2 MiB，覆盖 720p/1080p IDR 关键帧） |
| `24..` | `payload` | N B | bytes | 二进制载荷（测速使用 16 KiB 复用缓冲；视频使用 H.264 Annex-B 码流 `00 00 00 01`） |

### 2.2 会话绑定与模式隔离规则

- 数据通道建连后，首帧必须发送 `frameType = 0x01 (AUTH)`：
  - 吞吐测速通道：`sessionId|dataChannelToken`（或 `sessionId|dataChannelToken|SPEED_TEST`）
  - 实时视频通道：`sessionId|dataChannelToken|VIDEO`
- 手机端校验 `sessionId` 与 `dataChannelToken` 与当前已认证控制会话一致后回复 `0x02 (AUTH_OK)`，并将视频通道与测速通道严格隔离；校验失败回复 `0x03 (AUTH_FAIL)` 并立即关闭 Socket。
- 视频发送端与接收端均使用有界队列（最大 24 帧 / 4 MiB），网络拥塞时整批清理失效媒体帧并保留最新 SPS/PPS，同时通过 `VIDEO_KEYFRAME_REQUEST` 请求新的 IDR 关键帧，防止随意丢弃 P 帧引发持续花屏。

---

## 3. UDP 局域网设备发现协议（默认端口 `18688`）

- 报文最大 1024 字节 UTF-8 JSON，魔数 `"ARRIZOLINK_DISCOVER_V1"`。
- 探测请求：`{"magic":"ARRIZOLINK_DISCOVER_V1","kind":"PROBE","protocolVersion":1,"clientName":"..."}`。
- 探测响应：`{"magic":"ARRIZOLINK_DISCOVER_V1","kind":"ANNOUNCE","protocolVersion":1,"deviceId":"...","deviceName":"...","controlPort":18686,"dataPort":18687,"certFingerprintShort":"XXXX-XXXX-XXXX"}`。
- **安全约束**：绝不传输配对码、设备 Token 或任何私密凭据；仅作为发现提示，不作为身份信任依据。
