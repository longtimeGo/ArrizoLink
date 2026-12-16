# ArrizoLink

ArrizoLink 是一套独立开发的 Android 手机与车载 Android 车机无线互联系统，面向**奇瑞艾瑞泽8（2024款卓越版，原厂 Android 10 车机）**与 **iQOO Z11 Turbo 安卓手机**，用于实现高德地图导航投屏、音频播放及车机反向触控等车载互联体验。

> 本项目作为普通第三方 Android 应用独立运行，不修改原厂系统，不影响原厂 CarPlay、HiCar、蓝牙及车辆原厂功能。

---

## 项目模块规划

- `mobile`（`com.arrizolink.mobile`）：手机端 APK，负责设备发现、连接管理、屏幕采集与 H.264 编码、音频采集、接收车机触控事件（经用户授权的无障碍服务）与前台服务管理。
- `headunit`（`com.arrizolink.headunit`）：车机端 APK，负责无线通信、H.264 视频接收与 `MediaCodec + SurfaceView` 解码显示、车机触摸事件采集、音频播放、车载适配 UI 及诊断信息展示。
- `protocol`（按需建立）：仅在双端出现实际共享协议代码时建立的公共模块。

---

## 当前进度

- **当前阶段**：P03（H.264 实时无线投屏，`0.3.0-p03`）本地代码开发、编译、23/23 单元测试、Lint 与 APK 签名完整性校验已通过，等待手机与车机实机投屏验证。
- **工程模块**：`protocol`（共享协议、TLS 校验、H.264 Annex-B 与有界帧队列）、`mobile`（手机端 TLS 服务端 + `MediaProjection` 前台服务 + H.264 硬件编码器）、`headunit`（车机端 TLS 客户端 + `OMX.vpu.video_decoder.avc` 硬解直出 `SurfaceView` + 1533×720 实时投屏页）。
- **构建产物（`versionCode = 3`, `versionName = 0.3.0-p03`）**：
  - 手机端 Debug APK：`mobile/build/outputs/apk/debug/mobile-debug.apk`
  - 车机端 Debug APK：`headunit/build/outputs/apk/debug/headunit-debug.apk`
- **协议与文档**：[COMMUNICATION_PROTOCOL.md](docs/COMMUNICATION_PROTOCOL.md)、[P02_NETWORK_DESIGN.md](docs/P02_NETWORK_DESIGN.md)、[TEST_RECORDS.md](docs/TEST_RECORDS.md)、[KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md)。
- **工具链组合（已验证可编译）**：Gradle `9.9.0` + AGP `9.5.3`（内置 Kotlin）+ JDK `21.0.12` + `compileSdk = 36` + `minSdk = 29` + `targetSdk = 36`。

---

## 快速安装与实机调试命令（Windows PowerShell）

> 注意：本机 `adb` 位于 `E:\Sdk\platform-tools\adb.exe`。以下测试请在车辆安全停放状态下进行。

```powershell
# 查看已连接设备
& "E:\Sdk\platform-tools\adb.exe" devices -l

# 安装并启动手机端（若连接多台设备请加 -s <设备序列号>）
& "E:\Sdk\platform-tools\adb.exe" install -r "f:\Gemini\arrizo\mobile\build\outputs\apk\debug\mobile-debug.apk"
& "E:\Sdk\platform-tools\adb.exe" shell am start -n com.arrizolink.mobile/.MainActivity

# 安装并启动车机端
& "E:\Sdk\platform-tools\adb.exe" install -r "f:\Gemini\arrizo\headunit\build\outputs\apk\debug\headunit-debug.apk"
& "E:\Sdk\platform-tools\adb.exe" shell am start -n com.arrizolink.headunit/.MainActivity

# 拉取应用专属目录导出的检测报告（示例）
& "E:\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.arrizolink.headunit/files/Documents/reports .\headunit_reports
& "E:\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.arrizolink.mobile/files/Documents/reports .\mobile_reports
```

---

## 本地开发环境检查结果（已验证）

| 检查项 | 实际状态 |
| :--- | :--- |
| 操作系统 | Windows 10.0.26300 |
| 工作空间 | `f:\Gemini\arrizo` |
| Git | `git version 2.53.0.windows.2` |
| JDK | Oracle JDK `21.0.12`（`JAVA_HOME=F:\Develop_tools\Java\jdk-21.0.12`） |
| Android Studio | 已安装于 `F:\Develop_tools\android-studio`（含 JBR） |
| Android SDK | `E:\Sdk`（已安装 Platforms：`android-26`、`android-35`、`android-36`、`android-37.0`；Build-Tools：`35.0.0`、`36.0.0`、`37.0.0`） |
| ADB | `E:\Sdk\platform-tools\adb.exe`（ADB 1.0.41 / 37.0.1-15733141；当前未连接设备） |
| 环境变量提示 | `ANDROID_HOME`、`ANDROID_SDK_ROOT` 及 `adb` 尚未加入系统环境变量；后续工程将通过 `local.properties` 指定 `sdk.dir`，实机命令可直接调用 `E:\Sdk\platform-tools\adb.exe` |
| 本地 Gradle / AGP 缓存 | Gradle Wrapper 缓存：`9.6.0`、`9.9.0`；AGP 缓存：`9.4.1`、`9.5.2`、`9.5.3`；Kotlin 缓存：`2.2.10`、`2.4.10` |

---

## 项目文档索引

- [开发规则与约束（GEMINI.md）](GEMINI.md)
- [系统架构设计（docs/ARCHITECTURE.md）](docs/ARCHITECTURE.md)
- [设备档案与能力清单（docs/DEVICE_PROFILE.md）](docs/DEVICE_PROFILE.md)
- [通信协议设计（docs/PROTOCOL.md）](docs/PROTOCOL.md)
- [分阶段开发计划（docs/DEVELOPMENT_PLAN.md）](docs/DEVELOPMENT_PLAN.md)
- [测试与实机验证记录（docs/TEST_RECORDS.md）](docs/TEST_RECORDS.md)
- [已知问题与风险跟踪（docs/KNOWN_ISSUES.md）](docs/KNOWN_ISSUES.md)
