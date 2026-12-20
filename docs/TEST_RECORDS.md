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

---

## P02：无线连接与双端通信开发

- **日期**：2026-12-15
- **阶段状态**：🔄 **本地代码实现、构建、14/14 单元测试与 Lint 已通过，等待手机与车机实机验证**

### 1. 本地构建、自动化单元测试与静态检查（已通过）
- [x] 新增共享纯 JVM 协议模块 `protocol`，双端复用同一套控制通道/数据通道/UDP 发现/安全与统计代码。
- [x] `:protocol:test` 全部通过（**10/10**）：
  - `ProtocolAndSecurityTest`（6/6）：TCP 粘包/极端拆包、超长/0 长度/不完整帧拒绝、未知消息类型降级、协议版本不匹配、非法 JSON、二进制数据帧 CRC32 完整性校验、配对码 TTL 与连续失败锁定、HMAC-SHA256 认证校验、UDP 发现无密钥报文解析。
  - `SocketLifecycleAndMetricsTest`（4/4）：RTT Min/Avg/Max/P95 与成功率统计、指数退避重连与主动断开停止重连、吞吐量 Mbps 计算、本地回环 TCP 控制未认证拒绝与数据通道会话 Token 认证及 Socket 清理。
- [x] `:mobile:testDebugUnitTest` 通过（2/2，`DiagnosticReportTest`）。
- [x] `:headunit:testDebugUnitTest` 通过（2/2，`HeadunitDiagnosticsAndH264Test`）。
- [x] `:mobile:assembleDebug` 编译成功：`F:\Gemini\arrizo\mobile\build\outputs\apk\debug\mobile-debug.apk`（9,268,584 bytes）。
- [x] `:headunit:assembleDebug` 编译成功：`F:\Gemini\arrizo\headunit\build\outputs\apk\debug\headunit-debug.apk`（9,291,701 bytes）。
- [x] `:mobile:lintDebug` 与 `:headunit:lintDebug` 均通过（退出码 0）。

### 2. 待实机验证项目（未验证，严禁标为通过）
> 以上仅为本机编译、JVM 单元测试与 Lint 通过，**尚未进行手机与车机实机联调**。完整实机测试步骤与验收项详见 [P02_TEST_GUIDE.md](P02_TEST_GUIDE.md)：

- [ ] 方案 A（iQOO 手机热点）与方案 B（车机热点，若原厂支持）无线建连
- [ ] 手动 IP 连接与 UDP 局域网自动发现
- [ ] 首次配对（短时配对码 + 证书指纹绑定 + 手机端用户确认）与后续固定证书直连
- [ ] 双向测试消息、持续心跳（≥ 10 分钟）与断线自动重连（≤ 15s）
- [ ] 空闲 RTT（20/100 次）与 2~20Mbps 双向吞吐测试（含 6Mbps / 12Mbps 持续 60s 及并发心跳稳定性）
- [ ] 手机锁屏后台保活（OriginOS 电池策略）与车机返回原厂桌面行为
- [ ] 主动断开停止重连、删除配对记录后拒绝重连、原厂功能兼容性回归检查

### 3. P02 第二轮实机联调故障诊断与修复（2026-12-15）
- **实测现象（方案 A：手机热点 `10.246.16.197` ↔ 车机 `10.246.16.116`）**：
  - UDP 局域网发现成功（手机 `21:44:36.914` 收到车机探测并响应）。
  - TCP 建连成功（手机 `21:44:57.920`、`21:45:21.440`、`21:46:10.730` 三次 `accept` 到车机连接）。
  - 三次均在 **34~71ms 内于 `TLS_HANDSHAKE` 阶段中断**（未进入 `HELLO`）：手机报 `Read error: I/O error during system call, Success`，车机报 `Connection closed by peer`，手机未弹出配对确认。
- **代码审计定位到的已确认缺陷**：
  1. `MobileSecurityStore.generateTlsKeyPair()` 未在 `KeyGenParameterSpec.setDigests(...)` 中包含 `KeyProperties.DIGEST_NONE`，而 Android Conscrypt/BoringSSL 在服务端使用 `AndroidKeyStore` ECDSA 私钥签名 TLS 握手消息时会调用 `NONEwithECDSA`，导致 `startHandshake()` 签名失败。
  2. `MobileSecurityStore.ensureTlsIdentity()` 通过 `KeyManagerFactory.init(AndroidKeyStore, null)` 加载整个 Keystore（与 AES 密钥混存），且证书 `notBefore` 设为当前时刻无时钟容差。
  3. `HeadunitCommClient`（原第 667 行）与 `MobileCommServer`（原第 664 行）异常日志仅打印 `e.message`，未输出异常类名、cause 链、完整堆栈与通信阶段。
- **本轮已实施修复与本地验证**：
  - [x] `MobileSecurityStore` 升级证书别名为 `arrizolink_mobile_tls_v2`，补齐 `DIGEST_NONE`、`DIGEST_SHA256/384/512`，`notBefore` 前移 1 天，改为显式 `SingleAliasServerKeyManager`。
  - [x] 双端全链路接入 `connectionId` 阶段日志（`TCP_*` / `TLS_HANDSHAKE_*` / `APPLICATION_HELLO_*` / `PAIR_*`）、TLS 版本/Cipher/指纹/耗时日志及完整异常堆栈日志。
  - [x] 新增真实本地 ECDSA P-256 TLS Client/Server 集成测试 `TlsIntegrationTest`（3/3 通过），总计 **17/17** 自动化测试全部通过，双端 Debug APK 与 Lint 均通过。
- **待实机复测确认**：上述修复是否彻底消除 iQOO（Android 16）与艾瑞泽8（Android 10）之间的实机 TLS 握手中断，仍**待实机安装新版 APK 复测验证**。

### 4. P02.1 补充开发：手机端 UI 安全区适配、Wi-Fi 双频诊断、息屏保活与持续测速（2026-12-15）
- **实机阶段反馈（已核实）**：
  - [x] iQOO Z11 Turbo 2.4GHz 手机热点 + 艾瑞泽8车机已成功完成 TLS 配对、连接与通信测试，实测取得约 **6.03 Mbps** 有效吞吐量（证明 P02 TLS `DIGEST_NONE` 修复生效）。
  - 发现新问题 1：iQOO Z11 Turbo（Android 16 / `targetSdk 36`）顶部系统状态栏/挖孔区重叠遮挡应用标题。
  - 发现新问题 2：手机切换 5GHz 热点时车机不易搜索到热点（原因待实机 Wi-Fi 扫描诊断进一步确认）。
- **P02.1 本地实现、编译与自动化测试（已通过）**：
  - [x] 手机端通过 `WindowCompat.setDecorFitsSystemWindows(window, false)` + `ViewCompat.setOnApplyWindowInsetsListener` 动态适配 `statusBars`、`displayCutout`、`navigationBars` 及 `ime` 安全区，并匹配深色主题状态栏图标颜色。
  - [x] 手机端 `MobileLinkService` 新增 `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` 保活锁，以及息屏/亮屏与网络变化连续事件日志监听；车机端 `HeadunitCommClient` 新增 `NetworkCallback` 网络恢复快速重连与异常断开/重连计数。
  - [x] 新增 `WifiBandUtils`（2.4G/5G/6G 频率-信道转换、DFS 提示与 P03 网络初步评估）、手机端 Wi-Fi/热点诊断报告（明确标注公开 API 限制）与车机端 `is5GHzBandSupported` / SSID / RSSI / 2.4G & 5G 分类扫描报告。
  - [x] 升级车机端持续性能测试为 `2/4/6/8/10/15 Mbps` × `10/30/60/300 秒` 流式测速，记录每秒吞吐与最近 20 次历史对比，支持分别导出设备能力、通信性能、连续事件日志与 Wi-Fi 诊断 4 类报告。
  - [x] 全量自动化测试 **19/19 通过**（`ProtocolAndSecurityTest` 6/6、`SocketLifecycleAndMetricsTest` 4/4、`TlsIntegrationTest` 3/3、`WifiBandUtilsTest` 2/2、`DiagnosticReportTest` 2/2、`HeadunitDiagnosticsAndH264Test` 2/2），双端 Debug APK 编译及 Android Lint 均通过。
- **P02.1 待实机验收项（未验证，严禁标为通过）**：
  - [ ] iQOO Z11 Turbo 五个页面顶部状态栏/挖孔区、底部手势/三键导航栏与软键盘弹出不遮挡验证。
  - [ ] 2.4GHz 热点 6Mbps / 10Mbps 持续 60s~300s 吞吐量与并发心跳验证。
  - [ ] 5GHz 热点扫描诊断（车机授权位置权限后导出 Wi-Fi 诊断 JSON/TXT，确认是否见 5GHz 热点与信道/DFS 情况）。
  - [ ] 手机息屏 10 分钟以上保活、亮屏恢复、Wi-Fi 开关快速重连实机验证。

### 5. P02.1 稳定性修复、性能优化与验收准备（2026-12-16）
- **2026-12-16 实机日志已确认结果**：
  - [x] TLS 1.3 实机握手成功，耗时 `88ms`；手机端 19:47 与 19:56 两次成功握手的完整 SHA-256 证书指纹一致（未发现手机证书无故变化）。
  - [x] `20:13:32` 成功配对连接并持续至 `20:29:21`（期间未记录重连）；`20:16:26` 与 `20:26:12` 均成功收到手机测试消息；无 `FATAL EXCEPTION` 或 `ANR`。
  - [x] 倒车影像切换前后通信均正常，退出倒车自动恢复 ArrizoLink，期间未触发 `MainActivity` 暂停/停止/重建（注：不代表每个心跳均正常，也未验证 P03 实时视频期间倒车兼容性）。
  - [x] 手机息屏实测：第 1 次息屏 ~38s 连接保持，第 2 次息屏 ~167s 连接保持，第 3 次息屏 ~30s 后出现车机心跳超时 `11291ms > 10000ms`（根因待持续定位，已将双端超时阈值统一放宽至 15s 以提高短时波动容忍度）。
- **本轮代码修复与本地验证（已通过）**：
  - [x] `CertificateMismatchException` 阻断自动重连 + 未配对且配对码为空时前置拦截（不发起 TCP/TLS，不自动清除或覆盖旧信任记录）。
  - [x] 修复主线程每 3 秒调用 `Debug.getMemoryInfo()` 引发 326 次 `memtrack` 错误与 UI 卡顿的问题：改为后台 45s 低频采样，严格区分 `Java Heap` 与 `PSS`（不支持时显示“未知”）。
  - [x] 优化车机启动与 UI 刷新：异步加载 Keystore 信任记录与延迟 500ms 后台诊断，缓存静态 GPU/编解码器信息，缓存测速历史，非测速页不重复渲染长报告。
  - [x] 修复手机端认证完成后 `currentStage` 仍滞留 `PAIR_REQUEST_RECEIVED` 的缺陷，统一流转至 `CONNECTED` / `CLOSING`，正常关闭 Socket 不再输出误导性 `ERROR` 堆栈。
  - [x] 补充 `Activity` / `WindowFocus` / `SurfaceHolder` / `NetworkCallback` 生命周期日志、心跳收发/超时/停止原因统计与版本号统一为 `0.2.1-p02.1`。
  - [x] 全量自动化测试 **20/20 通过**（含 `TlsIntegrationTest` 4/4），双端 Debug APK 编译及 Android Lint 均通过。
- **P02.1 阶段验收待实机验证清单（未验证，严禁标为通过）**：
  - [ ] 正常供电（发动机运行）状态持续连接 30 分钟（并与熄火后临时供电场景区分记录）
  - [ ] 手机息屏 1 / 5 / 15 / 30 分钟保活稳定性
  - [ ] 倒车影像切换前后通信与焦点/生命周期日志验证
  - [ ] 手机服务重启后可信设备无配对码自动恢复连接
  - [ ] 已配对设备证书不匹配时确认立即停止自动重连且不覆盖旧记录
  - [ ] 手机向车机持续 4 / 6 / 10 Mbps 吞吐测试
  - [ ] 新版应用启动耗时、主线程跳帧（Davey）对比及 `memtrack` 刷屏消除确认
  - [ ] 长时间运行下 Java Heap / PSS 内存采样与日志容量趋势检查


---

## 五、P03 阶段本地构建、单元测试与 APK 校验记录（2026-12-16）

### 5.1 本机已验证项目
- **版本标识**：双端均已更新为 `versionCode = 3`、`versionName = "0.3.0-p03"`，`compileSdk = 36`、`minSdk = 29`、`targetSdk = 36`。
- **全量构建与 Lint**：`.\gradlew.bat :protocol:test :mobile:assembleDebug :headunit:assembleDebug :mobile:testDebugUnitTest :headunit:testDebugUnitTest :mobile:lintDebug :headunit:lintDebug --console=plain` **通过（0 错误）**。
- **JVM 单元测试（23/23 通过，0 失败）**：
  - `ProtocolAndSecurityTest`：6/6 通过
  - `SocketLifecycleAndMetricsTest`：4/4 通过
  - `TlsIntegrationTest`：4/4 通过
  - `VideoProtocolTest`：7/7 通过（覆盖视频二进制帧编解码与 `streamId`、2 MiB 载荷上限校验、TCP 分片读取、宽高比+16 像素对齐计算、SPS/PPS 拆分、有界队列拥塞丢帧与 IDR 恢复、视频控制消息序列化）
  - `WifiBandUtilsTest`：2/2 通过
- **APK 完整性与签名校验（`apksigner` + `aapt2`）**：
  - 手机端：`f:\Gemini\arrizo\mobile\build\outputs\apk\debug\mobile-debug.apk`（9,406,472 字节，包名 `com.arrizolink.mobile`，无 C/C++ native 库全 ABI 兼容）
  - 车机端：`f:\Gemini\arrizo\headunit\build\outputs\apk\debug\headunit-debug.apk`（9,447,437 字节，包名 `com.arrizolink.headunit`，无 C/C++ native 库全 ABI 兼容）
  - 双端均沿用默认 Android Debug 签名（SHA-256: `5854ed3ab45f11692864eaa9a0d1e164ae7b2ada685022950b5da1f5dcdc8d44`），支持 `adb install -r` 覆盖安装，保留已有配对信任记录。

### 5.2 P03 实机联调、四轮现场优化与验收记录（2026-12-19，车机 `0123459876` + iQOO Z11 Turbo `10CG8J07FM000ZJ`）

> 所有测试均在安全驻车状态下进行；严格区分已实测通过项与待后续验证项，不将网络 RTT 等同于端到端投屏延迟。

#### 5.2.1 实测环境与链路
- **车机**：奇瑞艾瑞泽8 2024款卓越版（Android 10 / API 29，`x9_for_arm64 / chery_m1e`，`OMX.vpu.video_decoder.avc`，可用窗口 `1533×720`，实际投屏 `SurfaceView` 容器 `1294×628`）。
- **手机**：iQOO Z11 Turbo（`vivo V2536A`，Android 16 / API 36，`c2.qti.avc.encoder`）。
- **无线链路**：iQOO 2.4GHz 热点（`2437 MHz`，RSSI `-36 ~ -37 dBm`，Link speed `72~86 Mbps`，手机 `10.203.57.31` ↔ 车机 `10.203.57.116`）；控制通道 18686 与视频通道 18687 均走 TLS 1.3（`TLS_CHACHA20_POLY1305_SHA256`，握手 `43~158ms`）。

#### 5.2.2 现场发现并修复的 6 个真实缺陷
1. **Android 14/15/16 `MediaProjection` 旋转/重配崩溃**（第 1 轮暴露 → 第 2 轮实测消除）：原代码在横竖屏切换时销毁并重复调用 `createVirtualDisplay()`，触发系统 `SecurityException` 并撤销授权；改为单次创建 `VirtualDisplay`，重建编码器时仅通过 `virtualDisplay.resize(...) + surface = newSurface` 复用。
2. **车机主线程 `Davey 1.0~2.8s` 与 KeyStore 解密中断异常**（第 1 轮暴露 → 第 2~4 轮实测 0 次）：`HeadunitSecurityStore` 补齐内存缓存；`MainActivity.renderClientState()` 投屏期间跳过隐藏首页与日志页的无效重绘及按钮重建；`CastSurface` 缩放改 `post` 消除二次 layout 警告。
3. **120Hz 高刷手机未限采集帧率冲爆带宽**（第 2 轮暴露 `60.5 FPS / 9.14 Mbps` → 第 3 轮实测锁至 `29~31 FPS`）：编码器配置补齐 `MediaFormat.KEY_MAX_FPS_TO_ENCODER`。
4. **旋转时控制/数据双通道乱序清空新 SPS/PPS 导致 `dec=0.0` 冻屏与跨线程 `IllegalStateException`**（第 2~3 轮暴露 → 第 4 轮实测 0 报错、单次重建 `531ms`）：手机端在每个 IDR 前附带最新 SPS/PPS；车机端改为仅由数据流内字节变化的新 SPS/PPS 在解码单线程内触发单次重建。
5. **高通 VBR 拖动高德地图码率突发 `10.8~18.9 Mbps` 引发间歇性卡顿**（第 3 轮暴露 → 第 4 轮显著改善）：改用 `BITRATE_MODE_CBR` + `KEY_I_FRAME_INTERVAL = 3`，并将 1080p 码率封顶至 `4.5 Mbps CBR`。
6. **窗口焦点恢复主动刷新 IDR 与可选「投屏锁定横屏」开关**（第 3~4 轮实测通过）：车机 `WindowFocus(hasFocus=true)` 自动请求关键帧；手机端新增基于标准 `SYSTEM_ALERT_WINDOW` 的可选横屏锁定开关（注：会连同手机物理屏一起锁定横屏，停止投屏自动恢复）。

#### 5.2.3 各画质档位实机量化数据（来自双端实时 `logcat` 与 `dumpsys meminfo`）
| 测试档位 | 编码器 → 解码器 | 首帧渲染耗时 | 实测稳定解码/渲染 FPS | 实测码率 | 平均单帧硬解耗时 | 解码错误 | 实测结论 |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **360p** (`288×640` / `640×288`) | `c2.qti.avc.encoder` → `OMX.vpu.video_decoder.avc` | 未单独打点（第 1 轮） | 20fps 档位流畅运行（81s 竖屏 + 30s 横屏） | ≤1 Mbps | — | 0 | ✅ 流畅可用 |
| **480p** (`848×384`) | `c2.qti.avc.encoder` → `OMX.vpu.video_decoder.avc` | 未单独打点（第 1 轮） | 30fps 档位流畅运行（53s） | ≤2 Mbps | — | 0 | ✅ 流畅可用 |
| **720p 默认** (`1280×592` / `592×1280`) | `c2.qti.avc.encoder` → `OMX.vpu.video_decoder.avc` | **`646ms`**（第 4 轮横屏）/ `719ms`（第 2 轮竖屏） | 动图 **`27.8 ~ 32.7 FPS`**（静止省流 6 FPS） | `1.9 ~ 3.9 Mbps`（峰值 5.4 Mbps） | **`5.1 ~ 9.9 ms`** | **0** | ✅ **推荐主力档位，流畅稳定** |
| **1080p 实验** (`1920×880` / `880×1920`) | `c2.qti.avc.encoder` → `OMX.vpu.video_decoder.avc` | **`550ms`**（第 4 轮） | 动图 **`29.0 ~ 30.0 FPS`**（静止省流 6 FPS） | `4.14 ~ 5.50 Mbps`（偶发拖动瞬峰 9.7 Mbps） | **`8.0 ~ 9.1 ms`** | **0** | ⚠️ 可用，但切横屏硬解单次重建约 `531ms` 仍有可见顿挫 |

- **内存占用实测（车机 `dumpsys meminfo com.arrizolink.headunit`）**：多轮投屏与旋转后 Total PSS 为 **`59.0 ~ 72.6 MB`**（`60,463 ~ 74,322 KB`，Swap `0 KB`），无崩溃、无 ANR。
- **已实机验证通过项**：
  - [x] `360p / 480p / 720p / 1080p` 四档 H.264 硬件编解码直出 `SurfaceView` 全链路跑通
  - [x] `1533×720` 窗口自适应居中缩放（竖屏 `287~290×628`，横屏 `1294×582~598`，无拉伸裁切）
  - [x] 高德地图导航界面横屏与竖屏实测、横竖屏连续旋转零崩断零冻屏
  - [x] 投屏期间挂 R 档原厂倒车影像接管，切回 P 档后窗口焦点恢复并自动补发 IDR 关键帧恢复画面（0 断流、0 报错）
  - [x] 手机息屏实测记录：Android 16（OriginOS）在按下息屏键后比 `ACTION_SCREEN_OFF` 早 ~200ms 即触发 `MediaProjection.Callback.onStop()` 撤销录屏授权（尤其单应用模式必撤），车机已明确提示用户亮屏后重新发起投屏
  - [x] 手机端主动停止投屏、反复多次开关投屏会话无崩溃无 ANR
- **仍待后续验证项（严禁标为通过）**：
  - [ ] 连续投屏 `30 分钟 / 60 分钟` 长时烤机稳定性与温升观察
  - [ ] 连续「开始投屏 -> 停止投屏」10 次专项计数压测
  - [ ] 真实端到端画面延迟（秒表拍照法）量化测试（当前仅记录解码单帧耗时与网络 RTT）
  - [ ] 音频传输与反向触控（规划于 **P04 阶段**；当前导航语音需走车机原厂蓝牙通道）

---

## 六、开源方案 B/D 现场实车验证记录：`mcarplay v0.1.9` Custom Dashboard（2026-12-19）

- **测试组合**：奇瑞艾瑞泽8 2024款卓越版（SOC `S03-1901R-241224`，原厂 `CarPlayCommService` + `com.yfve.t19c.projection.carplay.service`，`wlan1=192.168.33.1/24`）+ iQOO Z11 Turbo（Android 16，`mcarplay v0.1.9` + `Shizuku 13.6.0.r1086` USB ADB 启动）。
- **已实车证实的积极结论**：
  1. **iQOO Android 16 上 Shizuku 虚拟屏/触摸注入服务完全可用**：`shizuku_server` 与 `com.mcarplay.app:car_input`（UID `shell`）启动成功，`CarInputClient: connected ping=true`，未触发 OriginOS 拦截崩溃。
  2. **2024 款艾瑞泽8 车机端识别 `mcarplay` 蓝牙 CarPlay 能力成功**：双端删除旧蓝牙配对并在 `mcarplay` 监听状态下重新配对后，车机成功扫到 `00000000-deca-fade-deca-deafdecacafe` 与 `2d8d2466-e14d-451c-88bc-7301abea291a`，车机将 iQOO 识别为 **`wirelessCP = true / isSupportWirelessCarPlay = true`** 并主动发起蓝牙 iAP2 回连。
  3. **2024 款艾瑞泽8 Wi-Fi 侧主动发现并发起 AirPlay 邀请成功**：当手机连入车机热点 `192.168.33.1`（手机获 IP `192.168.33.52`）时，车机 `CarPlayCommService` 通过 mDNS 发现 `sender._carplay-ctrl._tcp`，连续 4 次主动向手机发送 `GET /ctrl-int/1/connect`（`User-Agent: AirPlay/450.14`）并触发 `onNotifyCPReadyToAuth` 打开 AirPlay 会话窗口。
- **开箱直连失败的字节级实锤根因（双重阻断）**：
  1. **蓝牙侧被车机 `bse_rfcomm` 联合 SDP 搜索拦死**：抓获车机原始 HCI SDP 发包（`16:47:23.948`）：`35 14 [19 11 01] [1C 00 00 00 00 DE CA FA DE DE CA DE AF DE CA CA FE]`——车机要求**同一条 SDP 记录同时包含 `0x1101 (SerialPort)` 和 `iAP2 UUID`**；而 Android 公开 API `listenUsingRfcommWithServiceRecord` 仅写入单个 128-bit UUID（不含 `0x1101`），导致手机回复 0 条匹配记录（`03 00 00 00 05 00 00 00 00 00`），车机 `RfcommImpl: mSdpChannels length: 0` 连续 5 次失败并终止蓝牙 iAP2。
  2. **Wi-Fi 侧被 `mcarplay v0.1.9` 状态机主动忽略**：由于蓝牙 iAP2 未建立，`mcarplay` 状态机停留在 `LISTENING`，收到车机 4 次 `GET /ctrl-int/1/connect` 邀请后均执行 `INVITE_IGNORE_UNOWNED` 忽略，**因此本轮尚未进入 AirPlay `pair-verify` / `SETUP` / `RECORD` 实测阶段**。
- **阶段路线评估与后续 9 轮魔改实车定论（同日完成）**：
  - 通过补丁放行 `ctrl-int/1/connect` 并在 5GHz (`192.168.33.1:7000`) 直连后，**证实 2024 款艾瑞泽8 可无 MFi 硬件通过 `pair-setup`/`pair-verify`/`auth-setup`/`SETUP`/`RECORD` 与 Wi-Fi iAP2**，且屏蔽奇瑞 `requestUI` 回退释放（`skipScreenRetakeRelease`）后 `CarplayActivity` 不再闪退、触控与 AAC-LC 音频协商正常。
  - **致命阻断**：与真机 iPhone CarPlay 日志逐帧比对发现，真机 iPhone 的 `VideoConfig`（`len=32`）会触发车机原生 `VideoPlayer::feedData start because this is configure data`，而 `mcarplay` 无论改 Baseline 66 或 `0x27/0x28` SPS/PPS（`len=29/31`），车机 `VideoPlayer` 均始终不初始化 `AMediaCodec`（`SurfaceView activeBuffer=[0x0]`、`media.codec` 0% CPU），持续黑屏。因此**放弃方案 B（伪装 CarPlay）**，并已按用户要求彻底卸载手机端 `com.mcarplay.app` 与 `moe.shizuku.privileged.api`。

---

## 七、路线 1：ArrizoLink 车机端原生无线百度 CarLife / Jovi InCar 接收器实测记录（2026-12-19）

### 7.1 方案背景与第三方 APK 兼容核查
- **手机原生能力**：iQOO Z11 Turbo（OriginOS / Android 16）系统预装 **vivo Jovi InCar**（含 `com.baidu.carlife.vivo`），开启“智能车载 → 百度 CarLife → 开始连接”后，在手机热点网关（实测 `10.203.57.31`）监听标准 CarLife 7 条 TCP 端口（`7240/8240/9240/9241/9242/9340/9440`），自带独立虚拟横屏导航、手机息屏保持、反向触控与双路 PCM 音频（无需 Root、无需 Shizuku、无需 MediaProjection）。
- **第三方开源 CarLife 车机 APK 实测**：
  - `taksssss/carone`（`CarOne-1.0.0.apk`，GPL-3.0）推装 2024 款艾瑞泽8 车机失败：`INSTALL_FAILED_OLDER_SDK: Requires newer sdk version #32 (current version is #29)`。
  - 百度官方仅公开发布手机端 `com.baidu.carlife`，车机端 `com.baidu.carlifevehicle` 无公开官网直链下载。

### 7.2 ArrizoLink 原生 CarLife 接收端实车测试（车机 `0123459876` + iQOO `10CG8J07FM000ZJ`）
- **第 1 轮（`1280×624`，同步 RSA-2048，2026-12-19 18:44）**：
  - 7 条 TCP 通道全部 `ESTAB`（建链 **80ms**），CarLife 4.1 协议 + MD5 鉴权 + `CONTENT_ENCRYPTION=1`（RSA-2048 + AES-ECB）一次通过。
  - 首帧硬解渲染成功（`OMX.vpu.video_decoder.avc`，`1280×624@30fps`，首帧 `1248ms`），动态画面 **12.0~29.8 fps**，平均单帧硬解 **`3.5~6.5 ms`**，连续渲染 **1832+ 帧**，`drop=0`、`err=0`。
  - 媒体通道（`9240`）`AudioTrack (44100Hz 2ch)` 启动并收到首包 PCM（`3528B`）；用户现场确认画面、触控、声音、息屏、倒车恢复均可正常使用。
  - 发现优化点：双核 Cortex-A55 同步生成 RSA-2048 耗时约 **2.76 秒**；投屏界面仍被旧左侧导航栏占用，仅显示 `1288×628`。
- **第 2 轮（`1520×720` 满屏 + 后台自动直连 + RSA-2048 预热，2026-12-19 19:02）**：
  - `BootCompletedReceiver` 收到 `MY_PACKAGE_REPLACED` 后自动拉起前台待命服务 `CarLifeEntryService`；后台 `MIN_PRIORITY` 线程预生成 RSA-2048 完成。
  - 服务在用户未点任何按钮的情况下于 `19:02:30.376` 自动探测到 `10.203.57.31:7240` 并直接接管会话；RSA-2048 握手耗时由 **2758ms 降至 65ms（提速 ~42 倍）**，完整 7 通道建链 + 鉴权 + 加密 + 视频初始化仅 **491ms**。
  - 手机实际按 **`1520×720@30fps`** 编码，`CastSurface` 铺满可用窗口，硬解 `avgDec=5.7ms`，`drop=0`、`err=0`。

### 7.3 `0.4.0-carlife`（`versionCode = 4`）纯粹车机 CarLife 接收器实车验收记录（2026-12-19 21:04 ~ 21:21）
- **改动内容**：
  1. 移除旧 P01/P02/P03 多标签调试界面及 5 个冗余旧类，移除定位权限依赖；`MainActivity` 重构为纯粹满屏 CarLife 承接页（收到首帧即完全隐藏待机页，右上角仅留极简 `···` 快捷栏）。
  2. 新增标准 Android 沉浸式全屏（`SYSTEM_UI_FLAG_IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN | LAYOUT_HIDE_NAVIGATION | LAYOUT_FULLSCREEN`），并针对奇瑞原厂左上角“小奇”悬浮语音球（`com.chery.cerence`，实测占 `x=0..188px, y=42..280px`）提供可选**左侧 192px 避让安全区（`1728×720`）**开关。
  3. 升级 `CarLifeEntryService` 边缘悬浮入口（空闲 `● 互联` / 后台会话中 `● 互联中`），经车主确认授予标准 `SYSTEM_ALERT_WINDOW` 权限后，返回原厂桌面自动显示并支持拖动记忆位置。
  4. **音频无声根因修复（实车定位并闭环）**：奇瑞 X9 的 `CarAudioService` / 功放 MCU 仅在应用持有 `AudioFocus` 时才打开 `bus0_media_out` / `bus3_navi_out` 扬声器通路；在 `CarLifeAudioPlayer` 补齐 `USAGE_MEDIA (AUDIOFOCUS_GAIN)` 与 `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)` 标准焦点申请及 `AudioTrack.WRITE_BLOCKING` 后，媒体音乐、高德导航语音播报及方向盘/中控物理音量调节全部恢复正常。
- **实车验收量化指标（2026-12-19 21:05 ~ 21:21，车机 `0123459876` + iQOO `10CG8J07FM000ZJ`）**：
  - **沉浸全屏与分辨率实测**：奇瑞 `LeftNavigationBar (287px)` 与 `StatusBar (100px)` 在标准沉浸标志下均隐藏（`isOnScreen=false`）；**`1920×720@30fps`**（首帧 `969ms`）与 **`1728×720@30fps`** 避让小奇模式（首帧 `1122ms`）双双硬解直出通过。
  - **RSA-2048 后台预热实测**：预热命中后 `MD_RSA_KEY_REQUEST → AES 解密成功` 仅 **`40~65 ms`**。
  - **边缘悬浮入口与无断连切回实测**：点击 `··· → 返回桌面` 后右侧边缘自动显示 `● 互联中`（`x=1561, y=34`），点击后 **0.49 秒**无缝切回 `1920×720` 画面且全程不断链、音频不中断。
  - **连续运行稳定性与资源占用实测（`21:21` 现场抓取）**：
    - `1920×720` 连续硬解渲染 **`2,800+` 帧**，平均单帧硬解 **`4.7 ~ 8.8 ms`**，队列 `q = 0`，**`drop = 0`、`err = 0`**，7 条 CarLife TCP 通道全部 `ESTAB`。
    - 车机内存（`dumpsys meminfo com.arrizolink.headunit`）：**Total PSS = `59.2 MB`（`60,622 KB`）**，Java Heap `10.2 MB`，Native Heap `18.3 MB`，**Swap `0 KB`**。
    - 车机 CPU（`top -n 1`）：`com.arrizolink.headunit` 仅占 **`11.4%`**（双核合计 200% 中的约 5.7%），`media.codec` `2.8%`，`audioserver` `2.8%`。
  - **已实车验证通过项**：
    - [x] `1920×720` 纯满屏 & `1728×720` 避让小奇双模式硬件解码直出（0 丢帧、0 报错）
    - [x] 媒体音乐（`9240` → `bus0_media_out`）+ 高德导航 TTS 播报（`9241` → `bus3_navi_out`）+ 车机物理音量键联动
    - [x] 反向触控、手机息屏保持、倒车影像切换恢复
    - [x] 开机/覆盖安装自启服务、后台无感自动直连与返回桌面边缘 `● 互联` / `● 互联中` 悬浮入口
  - **方向盘实体按键与收尾打磨（2026-12-19 21:25 ~ 21:39）**：
    - 实车抓取奇瑞 `WindowManager: reportHardKeyEvent` / `com.saic.keyevent.hardkey.report` 精确键码：上一首 `88`、下一首 `87`、接听 `5`、静音 `164`、音量 `24/25`。
    - 已接入 `CarLifeEntryService` 方向盘按键转发（`TOUCH_CAR_HARD_KEY_CODE = 0x68008`）与标准 `MediaSession`，并修复现场日志发现的 `MediaSession + HardKey` 双触发问题（400ms 同键去重防抖）。
    - 已打通 Jovi InCar 画面原生「车机桌面」图标（`MD_RETURN_TO_CAR = 0x10021`）、静音/来电 `AUDIOFOCUS_LOSS_TRANSIENT` 自动暂停与 `AUDIOFOCUS_GAIN` 自动续播、以及 `UiModeManager` 车机日夜主题同步（`HU_THEME_CHANGE = 0x18078`）；全量单测与 Lint 0 错误并已推装至车机，待日常行车体验验证。
  - **过夜断电冷启 & 车机顶棚麦克风 `0.4.1-carlife-mic` 实车验证（2026-12-20 09:53 ~ 10:08）**：
    - **冷启动自启与权限持久化实测通过**：车机过夜断电冷启后于 `09:53:56.805` 收到 `BOOT_COMPLETED`，自动拉起 `CarLifeEntryService`，`SYSTEM_ALERT_WINDOW` 保持 `allow`，`0.27 秒` 内自动在记忆位置（`x=1561, y=504`）显示边缘 `● 互联` 悬浮入口。
    - **奇瑞 X9 顶棚麦克风 + CarLife `9242` 端到端语音助手实测通过**：
      - 车机 `audio_hw_x9` 成功打开 `VOICE_RECOGNITION` 输入通道（4ch 48kHz 底层采音转 16kHz 1ch 16-bit PCM），实测人声峰值 **`6,322 ~ 10,383`**（RMS `-27.4 ~ -30.4 dB`，底噪 `-57 dB`，信噪比约 `30 dB`）。
      - 实测证实 vivo Jovi InCar 的 `9242` 语音上行要求 **AES 加密**（明文模式无法识别，开启 AES 后精准转写中文）；实测口令 **「打开高德」** 触发小V 语音回复「已打开」（走 `9242` 下行 `VR_AUDIO_INIT/DATA/END` 经 `bus3_navi_out` 清晰播报并自动压低媒体音量）且车机画面实际打开高德地图。
      - 修复实测日志暴露的 `VR_AUDIO_INIT` 到达瞬间与录音 `bus=1` 焦点竞争导致的 80ms `DENIED(0)` 问题，将 AES 语音上行设为默认开启并兼容 `0x50006` 结束帧；同时查验 `AudioFlinger` 确认录音结束后全部输入通道 `Standby: yes / No active record clients`，未对原厂 `com.chery.cerence` 造成占用。
  - **仍待后续验证项（严禁标为已通过）**：
    - [ ] 方向盘去重切歌、原生「车机桌面」图标点击、静音/来电自动暂停续播与大灯日夜主题联动完整复测
    - [ ] 连续 30~60 分钟长途导航温升与稳定性烤机
    - [ ] 小米 CarWith / OPPO Car+ / 百度 CarLife+ 等更多安卓品牌手机实机验证
