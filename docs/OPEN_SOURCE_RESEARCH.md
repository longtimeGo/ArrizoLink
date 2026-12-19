# ArrizoLink 开源竞品调研与技术路线评估（OPEN_SOURCE_RESEARCH.md）

> **调研日期**：2026-12-17  
> **目标设备**：奇瑞艾瑞泽8 2024款卓越版（Android 10 / API 29，SEMIDRIVE x9 / arm64-v8a，SOC `S03-1901R-241224`，MCU `4501260047160`，1920×720 / 可用窗口 1533×720，2核 Cortex-A55，2.82 GiB RAM，原厂无线 Apple CarPlay 已实测正常）+ **iQOO Z11 Turbo**（`vivo V2536A`，Android 16 / API 36，非小米手机，无 Root）。  
> **调研约束**：所有参考仓库均克隆于独立临时参考目录，未污染 ArrizoLink Git 仓库，未修改现有业务代码，未将未经实测的功能标记为可用。

---

## 一、五款开源项目总览与成熟度对比

| 项目 | 仓库与角色 | Stars / Forks | 最近更新 | 许可证 | 最新 Release / 预发布 | 成熟度评估 | 与艾瑞泽8 + iQOO 相关性 |
| :--- | :--- | :---: | :---: | :---: | :--- | :--- | :--- |
| **mcarplay** | [wangxso/mcarplay](https://github.com/wangxso/mcarplay)<br>Android 手机侧 **无线 CarPlay 发送端** | 141 / 31 | 2026-12-17 | **MIT** | 正式版 `v0.1.7`<br>测试版 `v0.1.9-test.4` (`mcarplay-0.1.9.apk`) | **中高（工程化极强）**<br>2,332+ JVM 单测、协议回放、完整诊断与艾瑞泽8专项回归 | **★★★★★ 最高**<br>直接复用车机原厂无线 CarPlay，无需车机装任何 App，已有艾瑞泽8实车音画触控记录 |
| **open-headunit** | [andreknieriem/open-headunit](https://github.com/andreknieriem/open-headunit)<br>Android 车机侧 **Android Auto / CarPlay 接收端** | 3,808 / 394 | 2026-12-16 | **AGPL-3.0** | `v.4.2.1` (`com.andrerinas.headunitrevived_4.2.1.apk`) | **极高（成熟产品）**<br>长期维护、支持 Android 4.1~16、26 种语言、内置硬件+FFmpeg 解码 | **★★★☆☆ 中等**<br>车机端可装，但国内 iQOO 手机运行 Android Auto 依赖 GMS/AA 且不含高德车机生态 |
| **AnyAuto** | [GitMag/AnyAuto](https://github.com/GitMag/AnyAuto)<br>运行于 **Android Auto 内部**的手机应用映射器 | 181 / 13 | 2026-12-09 | **GPL-3.0** | `v0.16` (`AnyAuto-0.16.apk`) | **中等（工具型）**<br>依赖 Android Auto + Shizuku + UnknownAuto | **★★☆☆☆ 较低**<br>必须以 Android Auto 为前提，可作为方案 C 的补充（在 AA 里投任意手机 App） |
| **AASuite** | [iAlias/AASuite](https://github.com/iAlias/AASuite)<br>运行于 **Android Auto 内部**的投屏/浏览器/仪表盘套件 | 9 / 6 | 2026-12-16 | **MIT** | 无预编译 Release（需自行构建或 Play 内测轨道） | **中低（个人项目）**<br>依赖 Android Auto + AccessibilityService / MediaProjection | **★★☆☆☆ 较低**<br>必须以 Android Auto 为前提；其 `MediaProjection + AccessibilityService` 思路可供 P04 参考 |
| **AA-Bridge** | [alimorgaan/AA-Bridge](https://github.com/alimorgaan/AA-Bridge)<br>手机侧 **Android Auto → CarbitLink/QDLink 桥接器** | 149 / 61 | 2026-12-15 | **GPL-3.0** | `v1.3.0` (`AA-Bridge-1.3.0.apk`) | **中等**<br>面向仅支持亿连（CarbitLink/EasyConnection）或 QDLink 的海外车机 | **★☆☆☆☆ 不匹配**<br>艾瑞泽8 2024款卓越版原厂搭载 CarPlay + HiCar，非 CarbitLink/QDLink 路线 |

---

## 二、最高优先级深度研究：`wangxso/mcarplay`

### 2.1 奇瑞艾瑞泽8 同车型真实测试证据（严格区分已验证与待验证）

源码核对 [mcarplay/README.md](https://github.com/wangxso/mcarplay/blob/main/README.md) 与专项文档 `docs/ARRIZO8-PROTOCOL-REGRESSION.md` 证实：

- **实车成功证据**：
  - 实测车机为 **2022 款奇瑞艾瑞泽8**（SOC `M1E_IC2172/82_03_21.387_250619_R`，协议画像 `CHERY / Tiggo / srcvers=320.17.7`）。
  - 手动无线连接路径已完整跑通：**画面、声音、触摸控制均实车确认可用**。
  - 日志覆盖两轮实车会话合计约 **107 分钟**，最长单次连续运行约 **99 分钟**（导航、音乐、天气与路口转向卡片均正常到达原厂车机）。
- **奇瑞车机专属协议适配要点（源码已实现）**：
  - 蓝牙侧同时注册 iAP2 UUID（`00000000-deca-fade-deca-deafdecacafe`）与 CarPlay 能力公告 UUID（`2d8d2466-e14d-451c-88bc-7301abea291a`）（`bt/PhoneSdpRecords.kt`），实测缺少后者时艾瑞泽8 `isSupportCarplay()` 返回 `false`。
  - 固定使用 **32 字节 MFi 挑战**、`X-Apple-HKP: 0`、会话内 `auth-setup`、真实 Wi-Fi MAC、跳过 `type-130` 隧道，每条控制连接仅发送一次 `RECORD`（规避原厂库 `_PerformPeriodTasks` 断开后约 20 秒 SIGSEGV 的候选触发）。
  - 针对奇瑞 `1280×720` 与 `1920×720` 分辨率/触控偏移问题，实现了 `DisplayGeometry`、HID 描述符逻辑坐标范围优先映射（不盲用 `displays[0]`）以及宽高比超 10% 时自动手机端转码。
  - 默认关闭 `disableBluetooth`（避免直接熄火下车导致下次上车车机蓝牙保持关闭）。
- **证据边界（重要）**：
  - 上述实车记录来自 **2022 款艾瑞泽8（`M1E_IC2172`）+ 小米 17 Pro Max（CarWith 源）**。
  - **你的车机为 2024 款卓越版（SOC `S03-1901R-241224` / SEMIDRIVE x9）+ iQOO Z11 Turbo（Android 16）**，属于新硬件组合，**尚未有实车验收记录**，必须实车验证。

### 2.2 核心 CarPlay 发送端模块拆解

| 协议层 | mcarplay 核心源码路径（位于 `app/src/main/java/com/mcarplay/app/`） | 技术实现摘要 |
| :--- | :--- | :--- |
| **蓝牙 SDP / RFCOMM** | `bt/PhoneSdpRecords.kt`, `bt/Iap2BluetoothServer.kt`, `bt/Iap2BluetoothClient.kt`, `bt/CarBluetoothReceiver.kt` | 使用 Android 公开蓝牙 RFCOMM API 同时注册 iAP2 与 CarPlay SDP 记录；支持车机回连与主动探测；内置 ACL 自动连接、冷却与重连保护。 |
| **iAP2 协议与 Wi-Fi 交接** | `iap2/Iap2LinkEngine.kt`, `iap2/Iap2SenderSession.kt`, `iap2/MfiLengthMemory.kt`, `iap2/WifiCredentialCache.kt` | 完整实现 iAP2 链路层（SYN/ACK/重传/窗口）、身份识别（`0x1D01`/`0x1D02`）、无线 CarPlay 能力通告（`0x4300`/`0x4301`）、Wi-Fi 凭据下发（`0x5702`/`0x5703`）及实验性 MFi 应答。 |
| **局域网发现与入网** | `net/CarWifiJoiner.kt`, `net/CarPlayCtrlAdvertiser.kt`, `net/CarPlayServiceBrowser.kt`, `net/NetworkBinding.kt` | 通过 `WifiNetworkSpecifier`（或实验性 Shizuku `cmd wifi`）仅将投屏流量绑定至车机热点，**保留手机蜂窝移动数据上网**；使用 JmDNS 发布 `_carplay-ctrl._tcp` 响应车机 `/ctrl-int/1/connect` 反向邀请并解析 `_airplay._tcp`。 |
| **AirPlay / RTSP / 加密** | `airplay/AirPlayClient.kt`, `airplay/PairingHandshake.kt`, `airplay/Srp6aClient.kt`, `airplay/ControlCipher.kt`, `airplay/StreamFrameCipher.kt`, `airplay/RtspFramer.kt`, `airplay/BinaryPlist.kt`, `airplay/Tlv8.kt` | 纯 Kotlin + BouncyCastle 实现 SRP-6a/Ed25519 `pair-setup`/`pair-verify`、ChaCha20-Poly1305 控制/媒体帧加密（及 `et=NONE` AES-CTR 兜底）、Binary Plist 与 TLV8 编解码、RTSP `SETUP`/`RECORD`/`FEEDBACK`/`TEARDOWN` 与 `ModeArbiter` 屏幕归属仲裁。 |
| **H.264 视频发送与转码** | `video/VideoSender.kt`, `video/CarWithTranscoder.kt`, `video/ExternalVideoSource.kt`, `video/PassthroughFrameQueue.kt` | 支持两条输入路线：① **Surface 输入**（内置 `MediaCodec` H.264 硬编）；② **ExternalVideoSource 外部 Annex-B H.264 透传**（支持尺寸不符时自动手机端转码）。封装 CarPlay 128 字节头 + AVCC 长度前缀 + ChaCha20 加密，带每秒 KeepAlive 存活帧。 |
| **音频采集与发送** | `audio/AudioSender.kt`, `audio/AacLcEncoder.kt`, `audio/PcmResampler.kt`, `audio/AudioDuckingMixer.kt`, `audio/NavigationAudioPipe.kt`, `audio/SilentProjectionActivity.kt` | 按车机 `/info` 动态协商 AAC-LC (44.1/48kHz) 或 PCM；Custom Dashboard 模式下通过标准 `MediaProjection` + `AudioPlaybackCapture` 捕获手机播放音频，支持导航混音闪避（Ducking）。 |
| **HID 触摸与按键** | `input/TouchReports.kt`, `input/HidNavigation.kt`, `input/ConsumerKeys.kt` | 解析车机下发的 USB HID 报告描述符，按真实 Logical Min/Max 将多点触控与方向盘媒体键映射为逻辑坐标与按键事件。 |
| **会话编排与恢复** | `SessionController.kt`, `session/ConnectionSession.kt`, `session/AttemptRunner.kt`, `session/StreamPipeline.kt` | 统一管理连接代次（epoch）、超时取消、蓝牙断开后保护已建成的网络视频流、以及断开后的有序 TEARDOWN 清理。 |

### 2.3 对小米 CarWith / CarLife / HyperOS 的实际依赖程度

经全局检索 `mcarplay` 源码（`VideoSourcePrefs.kt`、`SessionController.kt`、`CarLifeLauncher.kt`、`DeviceEnvironment.kt`）：

1. **无品牌硬锁定**：源码中**没有任何 `Build.MANUFACTURER` 检查来阻止非小米手机运行**。`CarLifeLauncher.kt` 对 MIUI 私有权限（`app-op 10021` 后台弹出界面）的检测在非小米设备上会安全返回 `null` 并跳过。
2. **双内容源架构（`VideoSource` 枚举）**：
   - **`VideoSource.CAR_WITH`（默认）**：强依赖小米 `com.miui.carlink`（CarWith）与小米 CarLife 组件（本地 7 通道 Socket），**在 iQOO / vivo 手机上不可用**。
   - **`VideoSource.DASHBOARD`（Custom Dashboard 自定义车机桌面，实验性）**：**完全脱离小米 CarWith、CarLife 与 HyperOS！** 只要在连接前将「显示源 / Display source」切换为 **Custom dashboard**，就会彻底绕过 `CarLifeLauncher` 与全部 `carlife/*` 模块。

### 2.4 Custom Dashboard 模式与 Shizuku 在 iQOO Z11 Turbo（非 Root）上的可行性

源码核对 `ui/car/DashboardProjection.kt`、`shizuku/Shizuku.kt`、`shizuku/CarInputServiceImpl.kt`：

- **Custom Dashboard 的真实工作原理**：
  1. 通过 **Shizuku** 启动常驻 UserService（`CarInputServiceImpl`，运行于 ADB shell UID 2000）。
  2. 调用 `ICarInput.createOwnedDisplay(...)` 创建受信任的**隐藏虚拟屏 1**（`CarPlayDashboard`），直接输出至 `VideoSender` 的 `MediaCodec` 输入 `Surface`，并启动自带的横屏车载桌面 `CarDashboardActivity`（左侧 Dock 显示时间/信号/电量 + 宽屏分屏地图 + 音乐控制卡片）。
  3. 当用户点击地图（支持**高德地图车机模式入口**、百度地图、Google Maps、Waze）或音乐 App 时，再创建**虚拟屏 2**（`AppDisplay`）将第三方 App 渲染到 `CarDashboardActivity` 内部的 `TextureView` 中。
  4. 车机回传的 CarPlay HID 触摸坐标，经 `ICarInput.pointerDown/Move/Up`（底层反射 `InputManagerGlobal.injectInputEvent`）以**毫秒级延迟直接注入对应虚拟屏**——**不依赖无障碍服务，也不占用手机物理屏幕**！
  5. 音频通过标准 `MediaProjection` + `AudioPlaybackCapture` 捕获（受高德/音乐 App 自身是否允许音频捕获限制）。
- **Shizuku 是否必要？非 Root 手机可行吗？**
  - **Custom Dashboard 模式下 Shizuku 是强依赖**（`SessionController.kt:1814` 显式校验 `ShizukuGate.state(context) == READY`，否则拒绝启动）。
  - **普通非 Root 手机完全可行**：Android 11+ 原生支持通过「开发者选项 → 无线调试」在手机本机直接激活 Shizuku（无需 Root、无需电脑，仅每次手机重启后需重新激活一次）。
  - **iQOO / OriginOS（Android 16 / API 36）潜在风险点（待实机验证）**：
    1. `CarInputServiceImpl.kt` 使用反射调用 `InputManagerGlobal.injectInputEvent` 及创建受信任 `VirtualDisplay`；Android 16 或 OriginOS 的 Hidden API 限制 / 安全策略可能导致反射失败（代码内已有 `ping()/diag()` 诊断及 `input -d` 命令回退，但具体表现需 iQOO 实机验证）。
    2. OriginOS 后台省电与「无线调试」在锁屏/切网时是否自动关闭 Shizuku 服务，需关闭省电限制并实机验证。
    3. 蓝牙真实 MAC 地址读取：有 Shizuku 时自动读取；也可在 mcarplay 首页「本机蓝牙地址」手动填入。

### 2.5 能否用 `MediaProjection + MediaCodec` 替代 CarWith，复用 mcarplay 发送端？

**结论：技术上完全可行，且接口已高度解耦。**
- `VideoSender.kt` 已同时支持两种模式：
  - **方式 1（零二次编解码，推荐）**：直接获取 `VideoSender` 内部的 `MediaCodec` 输入 `Surface`，将 ArrizoLink 手机端的 `MediaProjection.createVirtualDisplay(..., surface, ...)` 绑定上去——即把手机屏幕直接编码并走 CarPlay AirPlay/ChaCha20 链路发给艾瑞泽8原厂车机。
  - **方式 2（透传模式）**：实现 `ExternalVideoSource` 接口，直接将 ArrizoLink `ScreenVideoEncoder` 输出的 Annex-B H.264 帧喂给 `VideoSender`。
- **优势**：可完全摆脱 Shizuku 依赖（改用标准 `MediaProjection` 录屏 + `AudioPlaybackCapture` 音频 + P04 `AccessibilityService` 触摸反控）。
- **代价**：失去 Custom Dashboard 独立的虚拟屏双屏体验（镜像模式会随手机物理屏一起亮灭/旋转，且无法像虚拟屏那样手机独立聊天、车机独立导航）。

---

## 三、其他四款开源项目分析

### 3.1 `andreknieriem/open-headunit`（AGPL-3.0）
- **定位与能力**：将任意 Android 车机/平板变为 **Android Auto 接收端**（并含实验性 Apple CarPlay 接收端），支持 USB 有线、Native 无线（Wi-Fi Direct / 车机热点）、Headunit Server（免 Root 开发者模式）及 USB 无线盒子。
- **在艾瑞泽8（Android 10 / SEMIDRIVE x9 / 2核 A55 / 2.82 GiB RAM）上的运行条件**：
  - `minSdk = 16`，`targetSdk = 36`，含原生 C++/CMake（内置 FFmpeg 软解兜底 + 系统 `MediaCodec` 硬解），**完全满足 Android 10 安装运行条件**。
  - 针对弱 CPU 车机，4.2.0 版本专门做了低开销优化；但由于艾瑞泽8无 HEVC 硬解，必须在设置中将视频编码锁定为 **H.264**（README 明确指出不支持 H.265 的车机会卡在 `"Android Auto is starting"`）。
- **核心短板（对你的场景）**：
  1. **强依赖 Android Auto 生态**：国内版 iQOO Z11 Turbo 需手动配置 Google 服务框架（GMS）+ Android Auto，且 Android Auto 原生不支持高德地图国内版车机导航与 QQ音乐/网易云国内生态（除非再叠加 AnyAuto）。
  2. **许可证传染性**：**AGPL-3.0**，不能将其源码闭源或按非 AGPL 协议合入 ArrizoLink；只能作为独立第三方 APK 安装使用。

### 3.2 `GitMag/AnyAuto`（GPL-3.0）与 `iAlias/AASuite`（MIT）
- **共同前提**：两者都是 **Android Auto 内部插件应用**（伪装为 Navigation 类车机 App 获取 `ACCESS_SURFACE`），**无法独立向艾瑞泽8车机投屏**，必须先有 Android Auto 链路（例如配合 Open Headunit）。
- **技术参考价值**：
  - **AnyAuto（GPL-3.0）**：展示了用 Shizuku 创建可信虚拟屏并支持 Android 15+ 强行拉伸竖屏 App（如高德、B站）的实用技巧，并解决虚拟屏独立于手机息屏运行的问题。
  - **AASuite（MIT）**：许可证宽松（MIT），其 `MediaProjection + VirtualDisplay + AccessibilityService` 屏幕镜像与手势回放实现、以及最小化手机屏幕亮度同时保持车机亮度的策略，**可直接作为 ArrizoLink P04 触摸反控与交互优化的参考**。

### 3.3 `alimorgaan/AA-Bridge`（GPL-3.0）
- **定位**：将手机本地 Android Auto 会话通过 USB 或 Wi-Fi Direct 桥接到 **CarbitLink（亿连）/ QDLink** 协议的车机。
- **适用性评估**：艾瑞泽8 2024款卓越版原厂搭载无线 CarPlay 与华为 HiCar，不含 CarbitLink/QDLink 协议栈，因此 **AA-Bridge 不适用于本车型**。

---

## 四、横向技术对比与开源许可证约束

### 4.1 关键技术维度横向对比

| 维度 | ArrizoLink（当前 P03） | mcarplay（CarPlay 发送端） | open-headunit（AA 接收端） | AnyAuto / AASuite |
| :--- | :--- | :--- | :--- | :--- |
| **车机端部署** | 需 ADB 安装 `headunit.apk` | **零安装（直接用原厂无线 CarPlay）** | 需 ADB 安装 `open-headunit.apk` | 依赖 AA 接收端 |
| **视频传输** | 自研 TLS 1.3 TCP (18687) + H.264 Annex-B | AirPlay RTSP + ChaCha20 H.264（支持 Surface 硬编与外部透传/转码） | Android Auto GAL/AAP + MediaCodec/FFmpeg | 直接绘制到 AA `Surface`（无二次编码） |
| **触摸映射** | 待 P04 实现 | 原厂 CarPlay HID 描述符精确映射 + Shizuku 虚拟屏直注（毫秒级） | AA 原生触摸/旋钮协议 | AnyAuto 用 Shizuku 注入；AASuite 用无障碍手势 |
| **音频链路** | 待 P04 实现 | AirPlay AAC-LC/PCM + 导航混音闪避（Custom Dashboard 用 AudioPlaybackCapture） | AA 原生多通道音频（媒体/导航/系统） | 走 Android Auto 原生音频 |
| **原厂集成度** | 需手动启动 App，倒车影像兼容待实测 | **原生级**：方向盘按键、仪表/原厂 UI 切换、原厂倒车影像与音频焦点天然兼容 | 第三方 App，需手动切回或配置 HOME 拦截 | 依赖 AA 宿主 |
| **内存与车机负载** | 极轻（原生 XML + 硬解，约 67MB PSS） | **车机端零额外内存占用**（全走原厂 CarPlay 进程） | 中等（含原生库与 FFmpeg） | 运行在手机侧 |
| **自动重连与网络** | 指数退避 + UDP 发现（需手机开热点，暂无外网隔离） | 蓝牙 iAP2 自动唤醒 + `WifiNetworkSpecifier` 仅绑车机热点（**手机保持 5G 上网**） | 蓝牙唤醒 Native AA / Wi-Fi Direct / Headunit Server | 随 AA 生命周期 |

### 4.2 开源许可证约束与复用合规性

| 项目 | 许可证 | 代码直接复用规则 | 必须履行的义务 |
| :--- | :--- | :--- | :--- |
| **mcarplay** | **MIT** | ✅ **可自由借鉴、修改、集成至 ArrizoLink**（含闭源或不同开源协议） | 保留上游 `LICENSE` 与 `NOTICE` 版权声明（含其上游 `CarDeck` 版权 `Copyright (c) 2026 lizhihua` 及 BouncyCastle/JmDNS/Shizuku 第三方声明）；**不得包含任何 Apple 私有 MFi 证书或密钥**。 |
| **AASuite** | **MIT** | ✅ **可自由参考与复用**（如 P04 触摸反控/屏幕调暗逻辑） | 保留原 MIT 版权声明与许可文本。 |
| **open-headunit** | **AGPL-3.0** | ❌ **严禁直接拷贝源码进非 AGPL 项目** | 仅可作为独立 APK 安装测试，或仅学习协议概念而不复制代码。 |
| **AnyAuto / AA-Bridge** | **GPL-3.0** | ❌ **严禁直接拷贝源码进非 GPL 项目** | 仅可作为独立 APK 安装测试或阅读设计思路。 |

> **合规与安全红线提醒**：`mcarplay` 源码明确标注其**不是 Apple MFi 认证产品**，不含 Apple 私有资产，其 iAP2 `0xAA05` 与 `auth-setup` 属于实验性发送端行为。若在 ArrizoLink 中复用或衍生 CarPlay 协议，须遵守项目 `GEMINI.md` 边界定位——此前全局规则明确“不逆向实现 Apple CarPlay 私有协议”，若决定采用方案 B 或方案 D，需由你明确确认是否放宽该项路线约束。

---

## 五、四大候选技术路线综合评估（方案 A / B / C / D）

| 评估维度 | 方案 A：继续现有 ArrizoLink 双端自研 | 方案 B：直接基于 mcarplay（Custom Dashboard）适配 iQOO | 方案 C：车机装 Open Headunit 接收 Android Auto | 方案 D：ArrizoLink 手机采集 + mcarplay CarPlay 发送端融合 |
| :--- | :--- | :--- | :--- | :--- |
| **艾瑞泽8 车机改动** | 需安装 `headunit.apk` | **零安装，直接进原厂 CarPlay** | 需安装 `open-headunit.apk` | **零安装，直接进原厂 CarPlay** |
| **iQOO 适配可行性** | **100% 可控**（纯标准 Android API，无 Root/Shizuku） | **高（但需实机验证）**：Custom Dashboard 已脱离小米，但依赖无线调试激活 Shizuku 及 OriginOS Hidden API 反射 | **中低**：需折腾 GMS + AA，国内导航（高德）与音乐体验差 | **很高**：用标准 `MediaProjection` + `AccessibilityService` 替代 Shizuku，保留 mcarplay MIT 发送端 |
| **原厂体验（音频/触控/方向盘/倒车/5G上网）** | 中等（需自行完成 P04~P06，且手机开热点耗电发热） | **最佳**：独立虚拟屏（手机可同时干别的）、毫秒级触控、车机热点不占手机 5G 上网、原生倒车与音频焦点 | 较好（但偏海外 Google 生态） | **优秀**：复用原厂 CarPlay 显示/音频/5G 上网，但镜像模式占用手机物理屏 |
| **预计适配工作量** | **大（4~6 周）**：需完成 P03 实测、P04 触控+音频、P05 自动重连、P06 体验打磨 | **极小（0.5~2 天验证，若需修复 OriginOS 兼容约 1~2 周）**：直接装官方 APK 实测即可出结论 | **小（1~2 天验证）**：装 APK + 手机配 AA/AnyAuto | **中等（2~3 周）**：抽取 `mcarplay` MIT 协议栈（`bt/`+`iap2/`+`airplay/`+`net/`+`video/`+`audio/`）接入 ArrizoLink |
| **核心风险** | 车机端长期稳定性、P04 音频捕获与无障碍延迟、热点模式无外网隔离 | 1) iQOO Android 16 上 Shizuku 反射 `injectInputEvent`/创建虚拟屏可能被 OriginOS 拦截；2) 2024款新固件与 2022款 CarPlay 认证行为差异；3) 依赖原厂 CarPlay 协议边界 | 国内手机 Android Auto 生态受限、AA 17.4+ 限制无线拉起 | 需调整 `GEMINI.md` 中“不实现 CarPlay 协议”的约束；且仍需验证 2024 款艾瑞泽8 CarPlay 握手 |

### 推荐技术路线（分步决策，最低试错成本）

1. **第一步（零代码成本，立即执行，1 小时内得出实车结论）——先验证方案 B（`mcarplay` Custom Dashboard）与方案 A（ArrizoLink P03）**：
   - 直接下载安装 `mcarplay` 官方测试版 APK（`v0.1.9-test.4`）+ Shizuku 到 iQOO Z11 Turbo，切换为 **Custom dashboard** 模式实测连接你的 2024 款艾瑞泽8 原厂无线 CarPlay。
   - **如果方案 B 在 iQOO + 2024款艾瑞泽8 上能直接跑通画面、声音与触摸**：你将以接近零开发成本获得最接近原生 CarPlay 的双屏独立导航体验；后续仅需针对 iQOO OriginOS 的小问题做定向微调（如保活、高德入口、分辨率适配）。
2. **第二步（若方案 B 的 CarPlay 链路在 2024 款艾瑞泽8 跑通，但 iQOO 的 Shizuku 虚拟屏/触摸注入受阻）——转入方案 D**：
   - 利用 `mcarplay` 的 **MIT 协议**，将其已验证通过的 CarPlay 发送端（蓝牙 iAP2 + Wi-Fi 绑定 + AirPlay/RTSP + H.264/AAC）与 ArrizoLink 手机端已写好的 `MediaProjection + MediaCodec` 采集及无障碍触摸整合，实现**免 Shizuku、免车机安装 App** 的无线投屏。
3. **第三步（若 2024 款艾瑞泽8 `S03-1901R-241224` 原厂 CarPlay 严格校验证书/签名导致 mcarplay 无法通过 pair/MFi）——坚定推进方案 A（ArrizoLink 自研双端）**：
   - 现有 ArrizoLink P03 双端 APK 已构建完成且完全自主可控，不依赖任何原厂私有协议或 Shizuku，实测 P03 后按计划进入 P04（触摸反控 + 音频传输）。
4. **方案 C（Open Headunit）定位**：不作为主路线，仅作为备选验证（适合偏好 Google Maps / 海外 Android Auto 生态的用户）。

---

## 六、可直接安装测试的官方 APK 与实机验证计划

### 6.1 官方可安装 APK 来源

| 软件 | 推荐测试版本 | 官方下载来源 | 安装目标设备 |
| :--- | :--- | :--- | :--- |
| **mcarplay** | `v0.1.9-test.4` (`mcarplay-0.1.9.apk`) | [github.com/wangxso/mcarplay/releases](https://github.com/wangxso/mcarplay/releases) | iQOO Z11 Turbo 手机 |
| **Shizuku** | 最新正式版 | [github.com/RikkaApps/Shizuku/releases](https://github.com/RikkaApps/Shizuku/releases) | iQOO Z11 Turbo 手机（Custom Dashboard 必需） |
| **Open Headunit**（选测） | `v.4.2.1` (`com.andrerinas.headunitrevived_4.2.1.apk`) | [github.com/andreknieriem/open-headunit/releases](https://github.com/andreknieriem/open-headunit/releases) | 艾瑞泽8 车机（通过 ADB 安装） |
| **ArrizoLink P03**（对照） | `0.3.0-p03` | 本地已构建：`mobile-debug.apk` / `headunit-debug.apk` | 手机 + 车机双端 |

### 6.2 `mcarplay`（Custom Dashboard）在 iQOO + 艾瑞泽8 上的实机测试流程

> 请在车辆安全停放状态下执行，不修改车机系统设置。

1. **手机端准备（iQOO Z11 Turbo）**：
   - 安装 `Shizuku` 与 `mcarplay-0.1.9.apk`。
   - 开启手机「开发者选项 → 无线调试」，在 Shizuku 内完成配对并启动 Shizuku 服务。
   - 打开 `mcarplay`，授予蓝牙、附近设备、通知、定位及 Shizuku 授权；在手机系统电池设置中将 `mcarplay` 与 `Shizuku` 设为「允许高耗电 / 不限制后台」。
   - 进入 `mcarplay` **设置 → 显示源（Display source）→ 选择「Custom dashboard（自定义车机桌面）」**（关键：切勿保持默认 CarWith）。
2. **车机配对与连接（2024 款艾瑞泽8）**：
   - 在手机系统蓝牙中与艾瑞泽8原厂蓝牙完成配对（或沿用已有配对，若车机侧看不到 CarPlay 图标则删除旧配对后在开启 `mcarplay` 状态下重新配对）。
   - 在 `mcarplay` 首页选择目标艾瑞泽8设备，开启「启用声音（Enable audio）」，点击开始连接；弹窗请求录屏/音频捕获权限时点击允许。
   - 观察车机是否弹出或自动进入原厂无线 CarPlay 界面。
3. **验证记录清单（全部待实机确认）**：
   - [ ] **阶段 1（Shizuku 与虚拟屏）**：iQOO Android 16 上 Shizuku `CarInputServiceImpl` 能否成功创建虚拟屏并启动 `CarDashboardActivity`（无 Hidden API 崩溃）。
   - [ ] **阶段 2（蓝牙 iAP2 与认证）**：2024 款艾瑞泽8（`S03-1901R-241224`）能否识别手机 CarPlay 能力（`2d8d2466…`），并完成 iAP2 32B 挑战、Wi-Fi 凭据交接与 AirPlay `pair-verify`/`SETUP`/`RECORD`。
   - [ ] **阶段 3（画面与比例）**：原厂屏幕是否全屏或正确比例显示 Custom Dashboard 与高德地图，无黑屏/拉伸/裁切。
   - [ ] **阶段 4（触摸与声音）**：车机触摸点击、拖动高德地图是否精准响应；手机音乐/高德导航语音是否从车机扬声器正常输出。
   - [ ] **阶段 5（5G 上网与稳定性）**：连上车机热点后，手机 5G/4G 移动数据是否仍可正常导航联网；测试挂 R 档倒车影像切换及连续运行 15~30 分钟稳定性；断开后观察 60 秒确认原厂 CarPlay 进程无异常崩溃。
   - [ ] **诊断导出**：无论成功或失败，均点击 `mcarplay` 首页「导出脱敏诊断报告」保存日志，用于决定下一步走方案 B、D 还是方案 A。
