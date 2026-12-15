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

### 未验证事项（留待 P01+）
- [ ] 当前本机无已连接的 ADB 设备（`adb devices` 为空），尚未连接艾瑞泽8车机与 iQOO Z11 Turbo 进行实机检测。
- [ ] 尚未创建 Gradle 工程与执行实际编译（按计划在 P01 实施）。

---

## P01：工程初始化及设备能力检测

- **日期**：2026-12-15
- **范围**：Gradle 多模块工程初始化（`mobile` / `headunit`）、手机端基础界面与设备检测、车机端 1920×720 轻量化界面与设备检测、车机本地 H.264 解码实测、报告复制/JSON/TXT 导出。

### 本地已验证项目（编译、单元测试、静态检查）
- [x] Gradle Wrapper `9.9.0` 生成成功，与 AGP `9.5.3` + JDK `21.0.12` + `compileSdk = 36` 兼容。
- [x] `:mobile:assembleDebug` 编译成功：`mobile/build/outputs/apk/debug/mobile-debug.apk`（8,879,505 bytes）。
- [x] `:headunit:assembleDebug` 编译成功：`headunit/build/outputs/apk/debug/headunit-debug.apk`（8,928,978 bytes）。
- [x] `:mobile:testDebugUnitTest` 全部通过（2/2，`DiagnosticReportTest`）。
- [x] `:headunit:testDebugUnitTest` 全部通过（2/2，`HeadunitDiagnosticsAndH264Test`）。
- [x] `:mobile:lintDebug` 与 `:headunit:lintDebug` 均通过（退出码 0）。
- [x] 合并后 Manifest 检查通过：双端仅声明 `ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` 最小普通权限；`android:allowBackup="false"`；仅主入口 `MainActivity` 为 `exported="true"`，无多余导出组件。

### 待用户手动实机验证事项（未验证）
> 注意：以上仅为本机编译、单元测试与 Lint 通过，**不代表实机运行通过**。当前未连接实机，需用户在安全停放状态下完成以下实机验证：

1. **手机端（iQOO Z11 Turbo）**：
   - [ ] 通过 ADB 安装并正常启动 `com.arrizolink.mobile`。
   - [ ] 核对首页连接/投屏状态明确显示未实现，未伪造连接成功。
   - [ ] 核对系统版本、型号、Wi-Fi/IPv4、H.264 编码器声明、`MediaProjection` 服务检测结果。
   - [ ] 测试复制文本、导出 JSON/TXT 到应用专属目录及系统文件选择器另存。
2. **车机端（艾瑞泽8 2024款卓越版 Android 10）**：
   - [ ] 通过 ADB 安装并正常启动 `com.arrizolink.headunit`。
   - [ ] 核对 1920×720 横屏及实际 Window 可用区域动态适配、深色/日间主题切换。
   - [ ] 点击「硬解优先实测」与「默认解码实测」，验证 `MediaCodec` 创建/配置/启动/解码/渲染到 `SurfaceView`/停止释放全链路，确认画面可见动效并无崩溃。
   - [ ] 在触摸检测区点击/滑动，验证坐标与多点触控采集正常。
   - [ ] 导出 JSON/TXT 报告并 `adb pull` 回传，用于更新 `docs/DEVICE_PROFILE.md`。
   - [ ] 点击「返回原厂桌面」，确认正常回到原厂 Launcher，且原厂 CarPlay、蓝牙、车辆设置等功能不受影响。
