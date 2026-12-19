# ArrizoLink 设备档案与能力清单（DEVICE_PROFILE.md）

> 严格区分**已验证信息**、**历史记录**、**推测信息**与**待验证信息**，并明确区分编解码器**系统声明支持（Declared）**与**实机运行验证通过（Runtime Verified）**。不得编造未实测数据。

---

## 1. 车机端：奇瑞艾瑞泽8（2024款卓越版）

### 1.1 已验证信息（Verified，来源：P01 实机导出报告 `arrizolink_headunit_report_20261215_210349.json` / `.txt`、`headunit_cpu.txt`、`headunit_meminfo.txt`、`headunit_package.txt` 及用户实机记录）

- **车型**：奇瑞艾瑞泽8 2024款卓越版（原厂深度定制 Android 车机）
- **操作系统**：Android `10`（API Level `29`）
- **设备与板级标识**：
  - `Build.MANUFACTURER`：`SEMIDRIVE`
  - `Build.MODEL`：`x9 for arm64`
  - `Build.HARDWARE`：`x9e_ref`
  - `Build.BOARD`：`chery_m1e`
  - 支持 ABI：`arm64-v8a`、`armeabi-v7a`、`armeabi`
- **CPU**：系统可见 `2` 个 Cortex-A55 核心（`CPU part 0xd05`，`Runtime.availableProcessors = 2`，`top` 显示 `200%cpu`）
- **RAM 与应用内存**：
  - `MemTotal`：`2,962,196 kB`（约 `2.83 GiB` / `3,033,288,704 bytes`）
  - 实测可用内存：`MemAvailable 1,506,972 kB`（报告记录 `1.54 GB` / `1,653,129,216 bytes`）
  - 应用 Heap 上限：`192.0 MB`（`201,326,592 bytes`）
  - `com.arrizolink.headunit` 运行期内存实测（`headunit_meminfo.txt`）：Total PSS `68,729 KB`（约 `67.1 MB`，Java Heap `13.0 MB`，Native Heap `27.0 MB`，Graphics `8.5 MB`，Swap `0 KB`）
- **存储空间（`/data` 分区）**：总计约 `1.77 GB`（`1,905,340,416 bytes`，`df` 约 `1.7G`），可用约 `1.67 GB`（`1,792,344,064 bytes`，已用约 `76M`）
- **GPU 与图形接口**：
  - Vendor：`Imagination Technologies`
  - Renderer：`PowerVR Rogue GM9226`
  - OpenGL ES：`OpenGL ES 3.2 build 1.13@5824814`
- **显示与窗口实测**：
  - 逻辑分辨率：`1920×720`（比例 8:3）、密度 `160 dpi`（`x1.0`）、方向 `Landscape`、UI Mode `CAR`、夜间模式 `夜间模式`
  - **实际应用窗口尺寸**：`1533×720`
  - **实际可用显示区域**：`Rect(287, 0, 1820, 720)`（`1533×720`，左侧 287px、右侧 100px 被原厂系统界面占用）
  - 实测屏幕刷新率：`50.62 Hz`
  - 实测 `SurfaceView` 尺寸：`552×284`（检测页内嵌预览区）
  - 触摸事件检测区已实测捕获坐标与归一化坐标（报告记录：`动作=UP | 坐标=(243.6, 126.1) | 归一化=(0.420, 0.678) | 触点数=1 | 累计=10`）
- **无线与后台服务实测**：
  - 系统特性声明支持：**Wi-Fi Direct**、**经典蓝牙**、**BLE**
  - P01 采集报告时车机 Wi-Fi Client 状态为 `已关闭`、活动网络为 `无活动网络`（同时 P01 未声明 `INTERNET` 权限，导致 `NetworkInterface` 列表为空）
  - `headunit_cpu.txt` 进程快照观察到系统后台运行 `hostapd`、`dnsmasq`（含 `--dhcp-range=192.168.33.2,192.168.33.254,1h` 等多段）、`mdnsd`、`media.codec (hw/android.hardware.media.omx@1.0-service)`、`media.swcodec`、`CarPlayCommService`、`com.huawei.hicar`
- **MediaCodecList 编解码器清单（以下为系统声明支持，不等同于实际运行通过）**：
  - `[video/avc]` **`OMX.vpu.video_decoder.avc`**（硬件加速解码器）：声明 `16..4096 × 16..2304`，`0..960 fps`，最高 `62.5 Mbps`，`P1/P65536/P2/P8/P524288 L8192`；`640×360`、`854×480`、`1280×720`、`1920×1080` 均声明支持尺寸与 30fps
  - `[video/avc]` `OMX.google.h264.decoder`（软件解码器，Android 10 返回 `isHardwareAccelerated=false, isSoftwareOnly=false`）：声明 `2..4080 × 2..4080`
  - `[video/avc]` **`OMX.vpu.video_encoder.avc`**（硬件加速编码器）：声明 `96..4096 × 16..2304`，`1..120 fps`，最高 `40 Mbps`，支持 `Surface` 输入
  - `[video/avc]` `OMX.google.h264.encoder`（软件编码器）：声明 `16..2048 × 16..2048`
  - `[video/hevc]` 仅存在 `OMX.google.hevc.decoder`（软件解码器），**无 HEVC 硬件解码器** -> 确认后续投屏视频编码必须坚持使用 **H.264（`video/avc`）**
- **本地 H.264 视频解码实测（实际运行验证结果）**：
  - **硬解优先模式（`preferHardware=true`）**：解码器 `OMX.vpu.video_decoder.avc`（`hw=true`），素材 `640×360`，渲染 `45/45` 帧，耗时 `2912ms`，`success=true`
  - **默认解码模式（`preferHardware=false`）**：解码器 `OMX.vpu.video_decoder.avc`（`hw=true`），素材 `640×360`（由本机 `OMX.vpu.video_encoder.avc` 自生成），渲染 `45/45` 帧，耗时 `2882ms`（报告导出时重测为 `2799ms`），`success=true`
  - 两种模式均完整验证了 `MediaCodec` 创建、配置、启动、解码渲染到 `SurfaceView`（可见动态彩条与帧号）、正常停止与资源释放
  - **实时 H.264 网络视频解码实测（2026-12-19 P03 实机验证通过）**：
  - 360p / 480p / 720p / 1080p 均通过 `OMX.vpu.video_decoder.avc` 硬解直出 `SurfaceView` 跑通（0 解码错误，0 主线程 Davey 卡顿）：
    - **720p（`1280×592`）**：首帧 `646ms`，实测动图 `27.8 ~ 32.7 FPS`（静止省流 6 FPS），单帧硬解 `5.1 ~ 9.9ms`。
    - **1080p（`1920×880`）**：首帧 `550ms`，实测动图 `29.0 ~ 30.0 FPS`，单帧硬解 `8.0 ~ 9.1ms`，切横屏单次硬解重建耗时约 `531ms`。
  - 投屏期间实测车机内存 Total PSS 为 `59.0 ~ 72.6 MB`（Swap `0 KB`）；挂 R 档倒车影像接管与切回 P 档焦点恢复后自动补发 IDR 关键帧恢复正常（无断流、无重建）。
- **原厂无线 CarPlay 协议行为实测（2026-12-19 只读日志观察）**：
  - 车机 `wlan1` 承载原厂 CarPlay 热点（`192.168.33.1/24`），`CarPlayCommService` 使用 `AirPlay/450.14` 与 mDNS 发现 `_carplay-ctrl._tcp`。
  - 车机蓝牙 `bse_rfcomm` 回连 iAP2 时发送联合 SDP 搜索条件 `[0x1101 (SerialPort), 00000000-deca-fade-deca-deafdecacafe]`，要求单条 SDP 记录同时包含两个 UUID。
- **应用安装、启动与交互验证**：
  - `com.arrizolink.headunit`（已统一升级版本标识为 `0.2.1-p02.1`，`minSdk=29`，`targetSdk=36`）安装与启动成功，P01 冷启动耗时 `2414ms`
  - 车机日间与夜间主题均已有正常渲染截图
  - 返回原厂桌面操作已有日志记录
  - 权限与组件核查（`headunit_package.txt`）：仅请求最小必要权限，仅 `.MainActivity` 暴露为 `MAIN/LAUNCHER`
- **原厂倒车影像与电源模式实机观察（2026-12-16 日志验证）**：
  - 倒车影像切换前后双端通信均正常；原厂倒车影像自动接管显示层，退出倒车后自动恢复 ArrizoLink，期间未记录 `MainActivity` 暂停、停止或重建事件（注：尚未验证 P03 实时视频投屏期间的倒车影像兼容性）。
  - 观察到原厂电源状态：`WAIT_FOR_FINISH(3)`（`ListenerState=12`）、`PWR_MODE_TEMP_ON(6)`（`ListenerState=15`）、`PWR_MODE_TEMPRUN_ENDING(19)`（`ListenerState=19`）；发动机运行期间约 15 分钟未出现原厂关屏倒计时，熄火后单独开启车机存在原厂临时供电保护提示。
  - TLS 1.3 实机握手成功，耗时 `88ms`；手机端 19:47 与 19:56 两次成功握手的完整 SHA-256 证书指纹完全一致（证书持久化正常）。
- **车机软件/硬件版本信息（已有记录）**：
  - SOC 软件版本：`S03-1901R-241224`；MCU：`4501260047160`；ECU 应用：`02.03.00`；ECU 硬件：`1.1.0`；ECU 零件号：`703000576AA`；Bootloader：`47.1.6.0`；供应商代码：`9ED`

### 1.2 历史记录（仅供参考，进入 P02 需重新实测）

- **网络接口记录**：曾出现 `wlan0`、`wlan1`、`eth0`；存在 2.4GHz / 5GHz 相关记录
- **疑似车机热点信息**：曾记录疑似热点名称 `艾瑞泽8-000001`，候选热点 IP `192.168.33.1`（`headunit_cpu.txt` 见 `hostapd` 与 `dnsmasq` 含 `192.168.33.2~254` 网段，但实际可用热点 SSID、网关 IP、端口防火墙与客户端隔离策略仍须在 P02 实测验证）

### 1.3 推测信息（Hypotheses，未证实）

- 车机屏幕实测刷新率为 `50.62 Hz`，推测后续 P03 投屏采用 30fps 时序时需注意 `SurfaceView` 呈现节拍与抖动控制。
- 双无线接口（`wlan0`/`wlan1`）推测可能分别服务于 Wi-Fi Client 与热点/CarPlay/P2P 链路，具体角色与 TCP 可达性须在 P02 实测确认。

### 1.4 待验证信息（Pending Verification）

- [ ] 原厂功能兼容性实机检查结果（原厂无线 CarPlay、蓝牙、车辆设置、空调、倒车影像等，以用户另行提供的实机检查结果为准）
- [ ] 车机开启 Wi-Fi / 热点或连接手机热点时的实际网卡列表、IPv4 地址、频段、TCP 端口可达性、带宽与 RTT（P02）
- [x] 车机端 720p / 1080p 持续 30FPS 实时 H.264 网络解码帧率与内存表现（已于 2026-12-19 P03 实机验证通过，30~60 分钟长时温升仍待专项烤机）
- [ ] 车机端音频焦点（`AudioFocus`）与原厂媒体/导航播报的混音或打断行为（P04）

---

## 2. 手机端：iQOO Z11 Turbo

### 2.1 已验证信息（Verified，来源：P01 实机导出报告 `arrizolink_mobile_report_20261215_202718.json` / `205226.txt`）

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
  - Wi-Fi 已开启，`wlan0` 路由 `192.168.10.0/24`、默认网关 `192.168.10.1`，下行带宽估算 `234534 kbps`
  - 系统声明支持：**Wi-Fi Direct**、**经典蓝牙**、**BLE**
  - P01 未声明 `INTERNET` 权限时，`NetworkInterface.getNetworkInterfaces()` 返回空列表（P02 将补齐权限与 `LinkProperties.linkAddresses` 读取）
- **MediaProjection 支持**：系统提供 `MediaProjectionManager`（API 36），服务可用（P01 未触发授权弹窗）
- **视频编解码器能力（`MediaCodecList` 声明支持，尚未在手机端执行实际编码运行测试）**：
  - `video/avc` 硬件编码器（2 个）：`OMX.qcom.video.encoder.avc`、`c2.qti.avc.encoder`（`128..7680 × 128..7680`，`1..480 fps`，最高 `190 Mbps`，声明支持 `Surface` 输入及 360p/480p/720p/1080p @ 30fps）
  - `video/avc` 软件编码器（2 个）：`OMX.google.h264.encoder`、`c2.android.avc.encoder`
  - `video/avc` 硬件解码器（6 个，含 `low_latency`）与软件解码器（2 个）
  - `video/hevc` 硬件编码器（5 个）、软件编码器（1 个）、硬件解码器（6 个）与软件解码器（2 个）

### 2.2 待验证信息（Pending Verification）

- [ ] 手机与车机在局域网直连（车机热点或手机热点）下的 TCP 建连与并发蜂窝上网表现（P02）
- [x] `c2.qti.avc.encoder` 结合 `MediaProjection + VirtualDisplay` 的实际编码稳定性（2026-12-19 已验证：需设 `KEY_MAX_FPS_TO_ENCODER` 锁帧与 `CBR` 防止高刷 60fps / 18Mbps 突发；Android 16 旋转必须复用单个 `VirtualDisplay` 通过 `resize + setSurface` 重建编码器）
- [x] Android 16（API 36）下 `MediaProjection` 授权与息屏行为（2026-12-19 已验证：息屏时系统在 `ACTION_SCREEN_OFF` 前 ~200ms 触发 `Callback.onStop()` 撤销授权；Shizuku `13.6.0` 通过 USB ADB 正常启动且 `CarInputClient ping=true`）
- [ ] `AccessibilityService` 手势注入（`dispatchGesture`）与 `AudioPlaybackCapture` 实际表现（P04）

---

## 3. 本地开发主机环境（已验证）

- **系统**：Windows 10.0.26300
- **JDK**：Oracle JDK `21.0.12`（`F:\Develop_tools\Java\jdk-21.0.12`）
- **IDE**：Android Studio（`F:\Develop_tools\android-studio`）
- **Android SDK**：`E:\Sdk`（Platforms: `26/35/36/37.0`；Build-Tools: `35.0.0/36.0.0/37.0.0`）
- **Gradle / AGP 实测可用组合**：Gradle Wrapper `9.9.0` + AGP `9.5.3`（内置 Kotlin），`compileSdk = 36`，`minSdk = 29`，`targetSdk = 36`
- **ADB**：`E:\Sdk\platform-tools\adb.exe`（v1.0.41 / 37.0.1-15733141）
- **Git**：`2.53.0.windows.2`
