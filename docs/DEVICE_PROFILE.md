# ArrizoLink 设备档案与能力清单（DEVICE_PROFILE.md）

> 严格区分**已验证信息**、**历史记录**、**推测信息**与**待验证信息**。不得将未实测的推测或历史记录直接当作当前已验证事实。

---

## 1. 车机端：奇瑞艾瑞泽8（2024款卓越版）

### 1.1 已验证信息（Verified）

- **车型**：奇瑞艾瑞泽8 2024款卓越版（原厂深度定制 Android 车机）
- **操作系统**：Android 10（API Level 29）
- **CPU 架构与核心**：ARM64，双核 Cortex-A55；CPU 平台标识 `x9`；支持 ABI：`arm64-v8a`、`armeabi-v7a`、`armeabi`
- **RAM 容量**：约 3 GB（P01 实机确认）
- **GPU 与图形接口**：PowerVR Rogue GM9226，OpenGL ES 3.2（P01 实机确认）
- **屏幕与窗口实测**：
  - 逻辑分辨率：`1920×720`（比例 8:3）、显示密度 `160dpi`、方向 `Landscape`、UI Mode `Car`、Display ID `0`
  - **实际应用窗口尺寸**：`1533×720`（P01 实机确认，证实原厂系统栏/侧边区域占用约 387px 宽度，第三方应用不可假设 1920px 全宽可用）
- **H.264 硬件解码实测（P01 已实机验证）**：
  - 硬件解码器 `OMX.vpu.video_decoder.avc` 创建、配置、启动、停止及资源释放均成功并有完整日志。
  - 本地 H.264 测试码流 **45/45 帧**成功解码并渲染至 `SurfaceView`，画面正常显示动态彩条及帧号。
  - 已推翻此前因 `dumpsys media.codec` 未找到服务而产生的“可能不支持 MediaCodec”顾虑。
- **基础硬件与连接能力**：支持触摸、Wi-Fi、蓝牙；系统声明支持 Wi-Fi Direct、Wi-Fi Passpoint
- **原厂互联状态**：原厂无线 Apple CarPlay 实机验证正常；原厂预装华为 HiCar
- **调试、安装与基础交互**：
  - 已成功进入工程模式并开启 ADB 调试，无需 Root 即可安装与启动第三方 APK
  - `ArrizoLink 车机端`（`com.arrizolink.headunit`）已实机安装并成功启动
  - 车机触摸检测及返回原厂桌面操作已实机执行
  - 第三方 APK 不一定自动显示在原厂 Launcher 桌面中
- **车机软件/硬件版本信息**：
  - SOC 软件版本：`S03-1901R-241224`
  - MCU 版本：`4501260047160`
  - ECU 应用软件版本：`02.03.00`
  - ECU 硬件版本：`1.1.0`
  - ECU 零件号：`703000576AA`
  - Bootloader 版本：`47.1.6.0`
  - 供应商代码：`9ED`
- **已知原厂系统包名**：
  - `com.chery.launcher`（Activity：`com.chery.appmenu.activity.AppMenuActivity`，APK：`/system/priv-app/M1EDVDLauncher/M1EDVDLauncher.apk`）
  - `com.chery.vehicle`、`com.chery.settings`、`com.chery.semidrivelab`
  - `com.yfve.engineeringmode`
  - `com.yfve.t19c.projection.carplay.service`、`com.yfve.t19c.projection.devicemanager`
  - `com.huawei.hicar`、`com.huawei.dmsdpdevice`、`com.huawei.nearby`
  - `com.android.car`
- **已观察到的媒体系统服务**：存在 `media_projection`、`media_router`、`media_session`、`media.player`、`media.extractor`、`media.resource_manager`

### 1.2 历史记录（仅供参考，必须重新检测）

- **网络接口记录**：曾出现 `wlan0`、`wlan1`、`eth0`
- **Wi-Fi 频段记录**：存在 2.4GHz、5GHz 相关记录
- **疑似车机热点信息**：曾记录疑似热点名称 `艾瑞泽8-000001`，候选热点 IP `192.168.33.1`
- **历史 Activity 窗口信息**：`mBounds=Rect(0, 0 - 1920, 720)`、`mAppBounds=Rect(287, 0 - 2111, 720)`、`w1724dp`、`h720dp`、`160dpi`、`land`、`car`、`night`（P01 实测第三方应用实际窗口为 `1533×720`）
- **媒体服务查询现象**：`dumpsys media.codec` 返回 `Can't find service: media.codec`（P01 已实测证实 `MediaCodec` 硬解 `OMX.vpu.video_decoder.avc` 正常可用）

### 1.3 推测信息（Hypotheses，未证实）

- 双无线接口（`wlan0`/`wlan1`）推测可能分别服务于 Wi-Fi Client 与热点/CarPlay/P2P 链路，具体角色需通过车机端完整检测报告及 P02 网络实测确认。
- 车机实际应用窗口为 `1533×720`，推测剩余约 387px 宽度被原厂侧边栏/快捷栏长期占用，后续 P03 投屏与 P06 UI 布局应以运行时动态窗口尺寸为准。

### 1.4 待验证信息（Pending Verification）

- [ ] 车机端完整 JSON/TXT 检测报告（精确 RAM/ROM 容量、Heap 上限、刷新率、具体 `WindowInsets`、`SurfaceView` 尺寸）
- [ ] `MediaCodecList` 完整编解码器清单（含 `OMX.vpu.video_decoder.avc` 的分辨率/帧率/码率/Profile/Level 声明及 HEVC 支持情况）
- [ ] 车机端「默认解码实测」结果
- [ ] 车机端日间/夜间主题切换实机验证结果
- [ ] 原厂功能回归检查（原厂 CarPlay、蓝牙、车辆设置、空调、倒车影像不受影响）
- [ ] 车机当前各网络接口（`wlan0`/`wlan1`/`eth0`）的实际 IP、频段、热点开启方式及是否允许手机直连 TCP（P01 报告 / P02 实测）
- [ ] 车机与手机同一 Wi-Fi 热点或 Wi-Fi Direct 下的实际带宽、RTT 与丢包表现（P02）
- [ ] 车机端音频焦点（`AudioFocus`）与原厂媒体/导航播报的混音或打断行为（P04）

---

## 2. 手机端：iQOO Z11 Turbo

### 2.1 已验证信息（Verified，来源：P01 实机导出 JSON/TXT 报告 `2026-12-15 20:22:12` / `20:52:00`）

- **设备型号**：`vivo V2536A`（iQOO Z11 Turbo）
- **操作系统**：Android `16`（API Level `36`）
- **硬件平台**：`Hardware=qcom`、`Board=canoe`、支持 ABI：`arm64-v8a`（纯 64 位）
- **CPU / 内存 / 存储**：
  - 可用处理器数：`8`（`/proc/cpuinfo` 条目数=8）
  - 总 RAM：`14.87 GB`（`15,968,534,528 bytes`），检测时可用约 `4.63 GB ~ 5.64 GB`；应用 Heap 上限：`256.0 MB`
  - 内部存储：总计 `217.82 GB`（`233,877,090,304 bytes`），检测时可用约 `47.74 GB ~ 47.82 GB`
- **GPU**：`Qualcomm` / `Adreno (TM) 829` / `OpenGL ES 3.2 V@0842.27.3`
- **显示能力**：
  - 逻辑分辨率 / 当前 Window 尺寸：`1260×2750`
  - 应用可用区域：`1260×2547`（`insets L:0 T:140 R:0 B:63`）
  - 屏幕密度：`560 dpi`（`x3.5`），动态刷新率实测 `90.0 Hz ~ 120.0 Hz`
- **网络与无线能力**：
  - Wi-Fi：已开启，实测路由表存在 `wlan0`（`192.168.10.0/24`、默认网关 `192.168.10.1`），下行带宽估算 `234534 kbps`
  - 系统硬件特性声明：支持 **Wi-Fi Direct**、**经典蓝牙**、**BLE**
  - **已观察到的 API 36 权限差异**：P01 未声明 `INTERNET` 权限时，`NetworkInterface.getNetworkInterfaces()` 返回空列表（`localIpv4Addresses=[]`、`availableInterfaces=[]`），但 `ConnectivityManager.getLinkProperties()` 仍可获取 `wlan0` 路由信息（P02 引入网络通信权限与 `LinkProperties.linkAddresses` 后可正常获取本机 IPv4）
- **MediaProjection 支持**：系统提供 `MediaProjectionManager`（API 36），服务可用（P01 不触发授权弹窗）
- **视频编解码器能力（以下为 `MediaCodecList` 声明支持，尚未在手机端执行实际编码运行测试）**：
  - `video/avc` 硬件编码器（2 个）：`OMX.qcom.video.encoder.avc`、`c2.qti.avc.encoder` — 声明分辨率 `128..7680 × 128..7680`、帧率 `1..480`、码率最高 `190 Mbps`、支持 `Surface` 输入；`640×360`、`854×480`、`1280×720`、`1920×1080` 均声明支持尺寸与 30fps
  - `video/avc` 软件编码器（2 个）：`OMX.google.h264.encoder`、`c2.android.avc.encoder`
  - `video/avc` 硬件解码器（6 个，含 `c2.qti.avc.decoder.low_latency` / `OMX.qcom.video.decoder.avc.low_latency`）与软件解码器（2 个）
  - `video/hevc` 硬件编码器（5 个，含 `c2.qti.hevc.encoder`、`c2.qti.hevc.encoder.hdr`）、软件编码器（1 个）、硬件解码器（6 个）与软件解码器（2 个）
- **报告导出验证**：手机端已成功运行并导出有效 JSON 与 TXT 检测报告，检测过程错误数为 `0`。

### 2.2 待验证信息（Pending Verification）

- [ ] OriginOS 具体版本号（标准 Android API 未暴露，不强行采集）
- [ ] `c2.qti.avc.encoder` 在 `MediaProjection` + `VirtualDisplay` 链路下的实际低延迟编码表现（P03）
- [ ] Android 16（API 36）下 `MediaProjection` 授权弹窗行为（整屏 vs 单应用）及前台服务保活表现（P03）
- [ ] `AccessibilityService` 手势注入（`dispatchGesture`）在高德地图及切后台场景下的实际表现（P04）
- [ ] `AudioPlaybackCapture` 对主流音乐与导航 App 的实际可捕获范围（P04）
- [ ] 手机连接车机无外网 Wi-Fi 时，蜂窝数据并发可用性（`NetworkRequest` 绑定，P02）

---

## 3. 本地开发主机环境（已验证）

- **系统**：Windows 10.0.26300
- **JDK**：Oracle JDK `21.0.12`（`F:\Develop_tools\Java\jdk-21.0.12`）
- **IDE**：Android Studio（`F:\Develop_tools\android-studio`）
- **Android SDK**：`E:\Sdk`（Platforms: `26/35/36/37.0`；Build-Tools: `35.0.0/36.0.0/37.0.0`）
- **Gradle / AGP 实测可用组合**：Gradle Wrapper `9.9.0` + AGP `9.5.3`（内置 Kotlin），`compileSdk = 36`，`minSdk = 29`，`targetSdk = 36`
- **ADB**：`E:\Sdk\platform-tools\adb.exe`（v1.0.41 / 37.0.1-15733141）
- **Git**：`2.53.0.windows.2`
