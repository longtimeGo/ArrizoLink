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
