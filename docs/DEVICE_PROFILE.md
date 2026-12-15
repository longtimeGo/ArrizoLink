# ArrizoLink 设备档案与能力清单（DEVICE_PROFILE.md）

> 严格区分**已验证信息**、**历史记录**、**推测信息**与**待验证信息**。不得将未实测的推测或历史记录直接当作当前已验证事实。

---

## 1. 车机端：奇瑞艾瑞泽8（2024款卓越版）

### 1.1 已验证信息（Verified）

- **车型**：奇瑞艾瑞泽8 2024款卓越版（原厂深度定制 Android 车机）
- **操作系统**：Android 10（API Level 29）
- **CPU 平台标识**：`x9`
- **CPU ABI**：`arm64-v8a`、`armeabi-v7a`、`armeabi`
- **屏幕逻辑参数**：逻辑分辨率 `1920×720`（比例 8:3）、显示密度 `160dpi`、方向 `Landscape`、UI Mode `Car`、Display ID `0`
- **基础硬件与连接能力**：支持触摸、Wi-Fi、蓝牙；系统声明支持 Wi-Fi Direct、Wi-Fi Passpoint
- **原厂互联状态**：原厂无线 Apple CarPlay 实机验证正常；原厂预装华为 HiCar
- **调试与安装能力**：
  - 已成功进入工程模式并开启 ADB 调试
  - 已成功通过 ADB 安装普通第三方 APK（无需 Root）
  - 已成功通过 `adb shell am start` 启动第三方 Activity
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
- **历史 Activity 窗口信息**：
  - `mBounds=Rect(0, 0 - 1920, 720)`
  - `mAppBounds=Rect(287, 0 - 2111, 720)`
  - `w1724dp`、`h720dp`、`160dpi`、`land`、`car`、`night`
- **CPU 编号现象**：系统当前呈现 CPU 编号 `0-1`（不能据此断定完整物理核心数量）
- **媒体服务查询现象**：`dumpsys media.codec` 返回 `Can't find service: media.codec`

### 1.3 推测信息（Hypotheses，未证实）

- 尽管 `dumpsys media.codec` 未返回服务，但在 Android 10 上编解码器可能通过标准 Codec2 / OMX HAL 服务提供，`MediaCodecList` 仍可能枚举出可用的 H.264 硬件解码器。
- 历史 `mAppBounds` 左侧存在偏移，推测原厂系统栏/侧边 Dock 可能占用部分屏幕区域，第三方全屏/常规 Activity 实际可用区域可能小于 `1920×720`。
- 双无线接口（`wlan0`/`wlan1`）推测可能分别服务于 Wi-Fi Client 与热点/CarPlay/P2P 链路，但具体角色需实测确认。

### 1.4 待验证信息（Pending Verification，计划在 P01/P02 实测）

- [ ] 实际 CPU 型号、完整物理核心数与频率（`/proc/cpuinfo` 等）
- [ ] GPU 型号与 OpenGL ES 版本
- [ ] 总 RAM、可用内存、ROM 总容量与可用存储空间
- [ ] 第三方 Activity 在车机上的真实 Window 尺寸、可用显示区域与 `WindowInsets`
- [ ] `MediaCodecList` 实际列出的 H.264 解码器清单（硬解/软解名称、支持的 Profile/Level/分辨率/帧率）
- [ ] 车机端实际 H.264 解码到 `SurfaceView` 的端到端验证（帧率、延迟、稳定性）
- [ ] 车机当前各网络接口（`wlan0`/`wlan1`/`eth0`）的实际 IP、频段、热点开启方式及是否允许手机直连 TCP
- [ ] 车机与手机处于同一 Wi-Fi 热点或 Wi-Fi Direct 下的实际带宽、RTT 与丢包表现
- [ ] 车机端安装后是否出现在原厂应用列表，以及退出后返回原厂界面的行为验证
- [ ] 车机端音频焦点（`AudioFocus`）与原厂媒体/导航播报的混音或打断行为

---

## 2. 手机端：iQOO Z11 Turbo

### 2.1 已验证信息（Verified）

- **设备型号**：iQOO Z11 Turbo（用户主力 Android 手机）
- **使用场景**：运行高德地图导航、音乐播放，作为 ArrizoLink 投屏与控制源端

### 2.2 待验证信息（Pending Verification）

- [ ] 实际 Android 系统版本与 API Level、OriginOS 版本
- [ ] `MediaCodecList` 实际 H.264 硬件编码器能力及低延迟参数支持情况
- [ ] `MediaProjection` 在该系统上的授权弹窗行为（整屏 vs 单应用）及后台保活表现
- [ ] `AccessibilityService` 手势注入（`dispatchGesture`）在锁屏/息屏/切后台及高德地图界面下的实际表现
- [ ] `AudioPlaybackCapture` 对主流音乐与导航 App 的实际可捕获范围
- [ ] 手机连接车机无外网 Wi-Fi 时，蜂窝数据是否能保持可用（多网络并发 / `NetworkRequest` 绑定）

---

## 3. 本地开发主机环境（已验证）

- **系统**：Windows 10.0.26300
- **JDK**：Oracle JDK `21.0.12`（`F:\Develop_tools\Java\jdk-21.0.12`）
- **IDE**：Android Studio（`F:\Develop_tools\android-studio`）
- **Android SDK**：`E:\Sdk`（Platforms: `26/35/36/37.0`；Build-Tools: `35.0.0/36.0.0/37.0.0`）
- **Gradle / AGP 实测可用组合**：Gradle Wrapper `9.9.0` + AGP `9.5.3`（内置 Kotlin），`compileSdk = 36`，`minSdk = 29`，`targetSdk = 36`
- **ADB**：`E:\Sdk\platform-tools\adb.exe`（v1.0.41 / 37.0.1-15733141）
- **Git**：`2.53.0.windows.2`

> 说明：P01 阶段本机尚未连接艾瑞泽8车机与 iQOO Z11 Turbo 实机，上述两台设备的“待验证信息”需在实机安装运行 P01 APK 并导出 JSON/TXT 报告后回填至本文件，本阶段不编造任何实机硬件参数。
