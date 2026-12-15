# ArrizoLink 系统架构设计（ARCHITECTURE.md）

> 状态：规划阶段（P00）。本文档定义 ArrizoLink 的总体架构与技术边界，随 P01～P06 的实机验证结果持续修订。

---

## 1. 总体拓扑

ArrizoLink 采用局域网直连（Wi-Fi 热点 / Wi-Fi Direct，待 P01/P02 实机确认最佳链路）的端到端双端架构，无需互联网、云服务或中间服务器：

```
+-----------------------------------+          局域网 Wi-Fi (TCP)          +-----------------------------------+
|  ArrizoLink Mobile (iQOO 手机)     | <=================================> |  ArrizoLink Headunit (艾瑞泽8车机) |
|  com.arrizolink.mobile            |   控制/心跳 + 视频流 + 音频流 + 触控  |  com.arrizolink.headunit          |
+-----------------------------------+                                      +-----------------------------------+
```

---

## 2. 工程模块结构（规划）

采用单仓库 Gradle 多模块工程（Gradle Kotlin DSL）：

```text
arrizo/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── local.properties                 # 本地 SDK 路径 (E:\Sdk)，不提交到 Git
├── mobile/                          # 手机端 Android Application (com.arrizolink.mobile)
├── headunit/                        # 车机端 Android Application (com.arrizolink.headunit)
└── protocol/                        # [按需建立] 纯 Kotlin/JVM 公共协议模块，仅在 P02+ 存在共享协议代码时引入
```

---

## 3. 双端核心职责

### 3.1 手机端（`mobile`）

- **连接与会话管理**：设备发现、局域网连接建立、设备配对与基础身份校验、心跳与断线恢复。
- **屏幕采集与编码**：基于用户显式授权的 `MediaProjection` + `VirtualDisplay` 采集画面，经 `MediaCodec`（H.264 硬件编码，低延迟配置）输出 Annex-B/NALU 码流。
- **音频采集**：基于 Android 10+ 允许的 `AudioPlaybackCapture`（仅采集允许捕获的应用音频）编码/封包发送。
- **反向触控执行**：接收车机上报的归一化触摸坐标，通过用户显式开启的 `AccessibilityService`（`dispatchGesture`）执行点击、滑动等允许的手势操作。
- **前台服务保活**：使用符合 Android 规范的前台服务（`mediaProjection` / `connectedDevice` 等声明）承载投屏与通信生命周期，保证状态可见、可随时停止。
- **导航与常用入口**：提供高德地图等常用导航应用快捷启动、投屏参数设置与诊断面板。

### 3.2 车机端（`headunit`）

- **车载轻量化 UI**：使用 XML + 原生 View 构建，针对 `1920×720`（8:3）超宽横屏及动态 Window 区域自适应布局，默认深色主题并支持日/夜模式切换，避免高开销动效。
- **无线通信服务**：提供局域网监听/发现能力、连接状态监控、心跳检测与自动重连。
- **视频解码与渲染**：接收 H.264 码流，送入 `MediaCodec` 硬件解码器，直接绑定 `SurfaceView` 输出，避免额外的 GPU 拷贝与合成开销。
- **触摸事件采集**：捕获投屏区域触摸坐标，结合视频源分辨率与显示区域做坐标映射与归一化，回传手机端。
- **音频播放**：通过 `AudioTrack` 低延迟播放接收到的音频流，并正确处理车机 `AudioFocus`。
- **设备诊断能力（P01 优先落地）**：检测系统信息、实际 Window/Display 尺寸、`MediaCodecList` 编解码器清单、H.264 实测解码能力、网络接口与 Wi-Fi 状态，为后续阶段提供真实硬件依据。

---

## 4. 线程与资源生命周期策略

- **UI 线程零阻塞**：所有 Socket 读写、连接握手、H.264 编解码循环、音频采集与播放均在独立协程调度器（`Dispatchers.IO`）或专用单线程（如解码器/编码器专用线程）中运行。
- **明确的所有权与释放顺序**：
  - 停止投屏或断开连接时，按「停止输入流 -> 释放 `VirtualDisplay` / `MediaProjection` -> 停止并释放 `MediaCodec` -> 关闭 `Socket` -> 更新 UI 状态」的顺序清理资源。
  - `SurfaceView` 销毁时必须安全暂停/释放解码器输出绑定，避免 `Surface` 失效引发异常。
- **低延迟与背压策略（P03 细化）**：视频帧传输与解码优先保证实时性，避免在队列积压时无限缓存旧帧导致导航画面明显滞后。

---

## 5. 车机超宽屏与窗口动态适配策略

- 历史信息显示车机逻辑分辨率为 `1920×720`（160dpi，Landscape，Car 模式），但历史 `mAppBounds` 与屏幕逻辑尺寸存在差异，表明原厂系统可能存在常驻侧栏或状态栏。
- 因此车机端所有布局**禁止写死 1920×720 绝对像素**，必须：
  1. 在运行时读取实际 Window 宽高与 `WindowInsets`。
  2. 投屏显示区按视频源实际宽高比自适应计算可见渲染区域，并将真实渲染矩形同步用于触摸坐标反算。
  3. 关键操作区保持大触摸热区与高对比度，不遮挡原厂系统安全提示区域。

---

## 6. 安全与权限边界

- 所有敏感能力（`MediaProjection`、`AccessibilityService`、音频捕获、通知/位置/附近设备权限）均由用户手动明确授权，应用界面清晰展示当前授权与运行状态。
- 局域网内通过首次配对码/会话令牌建立基础设备认证，防止局域网内未知设备误连或未授权操控。
- 车机端退出后正常返回原厂界面，不劫持 `HOME`、不修改原厂系统服务或配置。
