# ArrizoLink 测试与实机验证记录（TEST_RECORDS.md）

> 严格区分**本地构建/单元测试结果**、**系统能力声明**与**实机运行验证结果**。严禁将编译通过或能力声明记录为实机验证通过，严禁虚构测试数据。

---

## P00：工作空间检查与项目规划

- **日期**：2026-12-15
- **状态**：✅ 已完成
- **结果**：完成本地 JDK 21.0.12、Android Studio、Android SDK（`E:\Sdk`）、ADB、Gradle/AGP 缓存检查，并建立 `GEMINI.md`、`README.md` 与 `docs/` 规划文档体系。

---

## P01：工程初始化及设备能力检测（收尾验收记录）

- **日期**：2026-12-15
- **阶段结论**：✅ **P01 核心目标已达成（附带已记录遗留项）**

### 1. 本地构建、单元测试与静态检查（已通过）
- [x] Gradle Wrapper `9.9.0` + AGP `9.5.3` + JDK `21.0.12` + `compileSdk = 36` 构建链路验证通过。
- [x] `:mobile:assembleDebug` 与 `:headunit:assembleDebug` 编译通过，生成独立双端 Debug APK。
- [x] `:mobile:testDebugUnitTest`（2/2）与 `:headunit:testDebugUnitTest`（2/2）通过。
- [x] `:mobile:lintDebug` 与 `:headunit:lintDebug` 通过（退出码 0）。
- [x] Manifest 权限与导出审计通过（实机 `headunit_package.txt` 二次印证：仅声明 `ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` 及 AndroidX 签名权限，`allowBackup=false`，仅 `.MainActivity` 为 `MAIN/LAUNCHER`）。
- [x] **P01 收尾缺陷修复**：修复双端 `MediaCodecList` 报告中将编码器 `COLOR_FormatSurface` 误用于解码器 Surface 输出判断的问题，以及 Android 10 `OMX.google.*` 未标明 `isSoftwareOnly` 的展示文案问题，并重新通过本地编译与单元测试。

### 2. 手机端实机验证记录（iQOO Z11 Turbo / `vivo V2536A`）
- **实测证据**：`arrizolink_mobile_report_20261215_202718.json`（`2026-12-15 20:22:12`）、`arrizolink_mobile_report_20261215_205226.txt`（`2026-12-15 20:52:00`）。

#### 已实机验证通过
- [x] `com.arrizolink.mobile`（`0.1.0-p01`）安装、启动并完成全量设备检测（`errors: []`）。
- [x] 系统/硬件/GPU/显示/无线特性/`MediaProjectionManager` 服务状态采集通过。
- [x] `MediaCodecList` 编解码器声明枚举通过（含 `OMX.qcom.video.encoder.avc`、`c2.qti.avc.encoder` 等硬件 H.264 编码器声明）。
- [x] JSON 与 TXT 报告导出验证通过。

#### 未验证 / 实机发现项
- [ ] 手机端本机 IPv4 与网卡接口在 P01 报告中为空（原因：P01 未申请 `INTERNET` 权限导致 Android 16 `NetworkInterface.getNetworkInterfaces()` 返回空，但 `LinkProperties` 已读取 `wlan0` 路由；待 P02 补齐验证）。
- [ ] 手机端实际 H.264 编码与 `MediaProjection` 授权采集尚未测试（按计划在 P03 实施）。

### 3. 车机端实机验证记录（奇瑞艾瑞泽8 2024款卓越版 Android 10）
- **实测证据**：`arrizolink_headunit_report_20261215_210349.json` / `210352.txt`、`headunit_cpu.txt`、`headunit_meminfo.txt`、`headunit_package.txt`、`headunit_log.txt` 及用户实机测试记录。

#### 已实机验证通过
- [x] `com.arrizolink.headunit`（`0.1.0-p01`）安装与启动成功，冷启动耗时 `2414ms`，运行期 Total PSS `68,729 KB`（约 `67.1 MB`，Swap `0 KB`）。
- [x] 系统与硬件实测确认：`SEMIDRIVE x9 for arm64`、`x9e_ref / chery_m1e`、Android 10（API 29）、2 核 Cortex-A55（`part 0xd05`）、RAM `2.83 GiB`（可用 `1.54 GB`）、`/data` `1.77 GB`（可用 `1.67 GB`）、`PowerVR Rogue GM9226`（OpenGL ES 3.2 `1.13@5824814`）。
- [x] 显示与窗口实测确认：逻辑分辨率 `1920×720`，实际应用窗口 `1533×720`，实际可用区域 `Rect(287, 0, 1820, 720)`，刷新率 `50.62 Hz`，`SurfaceView` 预览尺寸 `552×284`。
- [x] **本地 H.264 硬解优先模式（`preferHardware=true`）实测通过**：`OMX.vpu.video_decoder.avc`（`hw=true`），`640×360`，渲染 `45/45` 帧，耗时 `2912ms`，`success=true`。
- [x] **本地 H.264 默认解码模式（`preferHardware=false`）实测通过**：`OMX.vpu.video_decoder.avc`（`hw=true`），`640×360`，渲染 `45/45` 帧，耗时 `2882ms`（报告导出重测 `2799ms`），`success=true`。
- [x] `SurfaceView` 正常显示动态彩条及帧号；解码器创建、配置、启动、停止、释放全生命周期均有成功记录。
- [x] 日间与夜间主题均已有正常渲染截图。
- [x] 触摸检测区实测捕获坐标与归一化坐标（累计 10 次事件）。
- [x] 返回原厂桌面操作已有日志记录。
- [x] JSON 与 TXT 报告导出成功（`errors: []`）。

#### 未验证项目（严格不标记为通过）
- [ ] **原厂功能兼容性回归检查**：原厂 CarPlay、蓝牙、车辆设置、空调、倒车影像等，以用户另行提供的实机检查结果为准（当前尚未收齐最终结果）。
- [ ] **车机 Wi-Fi / 热点开启状态下的网络接口与 IPv4 实测**：P01 导出报告时车机 Wi-Fi Client 为关闭状态，且 P01 未声明 `INTERNET` 权限，尚未验证车机 `wlan0/wlan1` 实际 IP 及手机-车机 TCP 连通性（将在 P02 实测）。
- [ ] **720p / 1080p 持续 30FPS 实时解码能力**：P01 仅验证了本地 `640×360` 45 帧短序列解码，不能等同于高分辨率持续实时解码通过（将在 P03 实测）。
- [ ] `headunit_log.txt` 本次抓取仅含 `beginning of system/main` 头部行，无完整历史 logcat 流水（不影响上述已导出 JSON/TXT 与 `meminfo/cpu/package` 证据，但后续 P02 抓日志时建议在触发操作前开启 `adb logcat` 持续重定向）。
