# ArrizoLink 测试与实机验证记录（TEST_RECORDS.md）

> 严格区分**本地构建/单元测试结果**与**实机验证结果**。严禁将编译通过记录为实机验证通过，严禁虚构测试数据。

---

## P00：工作空间检查与项目规划

- **日期**：2026-12-15
- **检查范围**：工作空间状态、本地 Android 开发工具链（Git / JDK / Android Studio / SDK / ADB / Gradle 缓存）

### 本地已验证项目
- [x] 工作空间 `f:\Gemini\arrizo` 初始为空目录，无冲突文件。
- [x] Git 可用：`git version 2.53.0.windows.2`。
- [x] JDK 21 可用：Oracle JDK `21.0.12`（`F:\Develop_tools\Java\jdk-21.0.12`）。
- [x] Android Studio 已安装：`F:\Develop_tools\android-studio`。
- [x] Android SDK 位于 `E:\Sdk`，已包含 `android-36`（与 `android-26`、`35`、`37.0`）及 `build-tools 36.0.0`。
- [x] ADB 位于 `E:\Sdk\platform-tools\adb.exe`（v1.0.41 / 37.0.1-15733141）。
- [x] 本机已缓存 Gradle Wrapper `9.6.0` / `9.9.0`、AGP `9.4.1` / `9.5.2` / `9.5.3`、Kotlin `2.2.10` / `2.4.10`。

---

## P01：工程初始化及设备能力检测

- **日期**：2026-12-15
- **范围**：Gradle 多模块工程初始化（`mobile` / `headunit`）、手机端基础界面与设备检测、车机端 1920×720 轻量化界面与设备检测、车机本地 H.264 解码实测、报告复制/JSON/TXT 导出。

### 1. 本地构建与静态检查（已通过）
- [x] Gradle Wrapper `9.9.0` + AGP `9.5.3` + JDK `21.0.12` + `compileSdk = 36` 配置通过。
- [x] `:mobile:assembleDebug` 编译成功：`mobile/build/outputs/apk/debug/mobile-debug.apk`（8,879,505 bytes）。
- [x] `:headunit:assembleDebug` 编译成功：`headunit/build/outputs/apk/debug/headunit-debug.apk`（8,928,978 bytes）。
- [x] `:mobile:testDebugUnitTest` 通过（2/2，`DiagnosticReportTest`）。
- [x] `:headunit:testDebugUnitTest` 通过（2/2，`HeadunitDiagnosticsAndH264Test`）。
- [x] `:mobile:lintDebug` 与 `:headunit:lintDebug` 均通过（退出码 0）。
- [x] 合并后 Manifest 检查通过：双端仅声明 `ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` 最小普通权限，`android:allowBackup="false"`，仅主入口 `MainActivity` 导出。

### 2. 手机端实机验证记录（iQOO Z11 Turbo / `vivo V2536A`）
- **报告来源**：`arrizolink_mobile_report_20261215_202718.json`（采集时间 `2026-12-15 20:22:12`）、`arrizolink_mobile_report_20261215_205226.txt`（采集时间 `2026-12-15 20:52:00`）。

#### 已实机验证通过
- [x] 安装并启动 `com.arrizolink.mobile`（`0.1.0-p01`），完整采集并无报错（`errors: []`）。
- [x] 系统与硬件采集通过：Android 16（API 36）、`vivo V2536A`、`qcom/canoe`、8 核、RAM 14.87 GB、存储 217.82 GB、GPU `Adreno (TM) 829`（OpenGL ES 3.2）。
- [x] 显示能力采集通过：`1260×2750`、可用区域 `1260×2547`（`insets T:140 B:63`）、`560 dpi`、动态刷新率 `90~120 Hz`。
- [x] 无线能力采集通过：Wi-Fi 已开启（`wlan0` 路由 `192.168.10.0/24 -> gw 192.168.10.1`），支持 Wi-Fi Direct / 经典蓝牙 / BLE。
- [x] `MediaProjection` 系统服务可用性检测通过（API 36，`MediaProjectionManager` 可用）。
- [x] `MediaCodecList` 枚举通过：检测到 2 个 H.264 硬件编码器（`OMX.qcom.video.encoder.avc`、`c2.qti.avc.encoder`），支持 Surface 输入且声明支持 `640×360`、`854×480`、`1280×720`、`1920×1080` @ 30fps。
- [x] 报告导出 JSON 与 TXT 均实机验证通过。
- **实机发现项**：Android 16（API 36）下未申请 `INTERNET` 权限时，`NetworkInterface.getNetworkInterfaces()` 返回空（`localIpv4Addresses` / `availableInterfaces` 为空），已记入 `docs/KNOWN_ISSUES.md`，将在 P02 补齐 `INTERNET` 权限并兼容 `LinkProperties.linkAddresses`。

#### 手机端待补充确认
- [ ] 剪贴板复制文本、SAF 系统文件选择器另存、基础设置保存及运行日志页面交互确认（如已测可反馈勾选）。

### 3. 车机端实机验证记录（奇瑞艾瑞泽8 2024款卓越版 Android 10）

#### 已实机验证通过（用户阶段同步）
- [x] `com.arrizolink.headunit` 已成功安装并启动。
- [x] 系统与硬件实测确认：Android 10（API 29）、ARM64、双核 Cortex-A55、RAM 约 3 GB、GPU `PowerVR Rogue GM9226`（OpenGL ES 3.2）。
- [x] 显示与窗口实测确认：逻辑分辨率 `1920×720`，实际应用窗口 `1533×720`。
- [x] **本地 H.264 硬件解码实测通过**：
  - 硬件解码器 `OMX.vpu.video_decoder.avc` 创建成功。
  - 45/45 帧成功解码并渲染至 `SurfaceView`，画面正常显示动态彩条及帧号。
  - 解码器创建、配置、启动、停止及资源释放全生命周期均有成功日志。
- [x] 车机触摸检测及返回原厂桌面操作已执行。

#### 车机端待实机验证 / 待补充报告（未验证）
- [ ] 车机端完整导出的 JSON / TXT 检测报告（含完整 `MediaCodecList` 声明、网络接口/IP/路由、存储容量、错误日志等）。
- [ ] 车机端「默认解码实测」结果。
- [ ] 车机端日间/夜间主题切换实机验证结果。
- [ ] 车机端返回原厂桌面后的完整原厂功能回归检查（原厂 CarPlay、蓝牙、车辆设置、空调、倒车影像均不受影响）。
