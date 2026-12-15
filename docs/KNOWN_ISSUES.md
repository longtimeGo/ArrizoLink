# ArrizoLink 已知问题与风险跟踪（KNOWN_ISSUES.md）

本文件记录开发与实机测试过程中已发现的问题、缺陷修复记录、潜在技术风险及应对方案。

---

## 一、P01 实机发现并已修复的能力检测缺陷

### 1. 解码器 `Surface` 支持误判（已修复）
- **状态**：✅ P01 收尾阶段已在代码中修复（待下次安装验证生效）
- **现象**：P01 车机报告中 `OMX.vpu.video_decoder.avc`、`OMX.google.h264.decoder`、`OMX.google.hevc.decoder` 均显示 `Surface 支持: 不支持`（`supportsSurface: false`），但实际本地 H.264 解码已成功渲染 45/45 帧到 `SurfaceView`。
- **根因**：原检测代码统一使用 `caps.colorFormats.contains(COLOR_FormatSurface)` 判断 Surface 支持。但 `COLOR_FormatSurface`（`0x7f000789`）仅用于**编码器 Surface 输入**（`createInputSurface()`）；Android OMX 解码器通过 `configure(format, surface, null, 0)` 输出到 `Surface`，并不会在 `colorFormats` 中声明 `COLOR_FormatSurface`。
- **修复**：在 `HeadunitDiagnostics.kt` 与 `DeviceDiagnostics.kt` 中拆分 `supportsSurfaceInput`（仅编码器按 `COLOR_FormatSurface` 判定，解码器为 `null`）与 `surfaceCapabilityNote`（解码器明确标注通过 `configure(Surface)` 输出，需以实测渲染为准）。

### 2. Android 10 `OMX.google.*` 编解码器 `isSoftwareOnly=false` 导致展示为“未标明/混合”（已修复）
- **状态**：✅ P01 收尾阶段已在代码中修复
- **现象**：车机 Android 10 上 `OMX.google.h264.decoder`、`OMX.google.h264.encoder`、`OMX.google.hevc.decoder` 返回 `isHardwareAccelerated=false` 且 `isSoftwareOnly=false`，原报告将其展示为 `未标明/混合`。
- **修复**：保留原始 API 字段，同时对 `OMX.google.*` / `c2.android.*` 且非硬件加速的条目在可读报告中明确标注为 `软件实现(系统未标明 isSoftwareOnly)`。

### 2.1 P02 首次实机联调 TLS 握手 34~71ms 内中断（代码缺陷已修复，待实机复测）
- **状态**：🔧 代码缺陷已定位修复，待双端实机复测验证
- **现象**：iQOO 手机热点（`10.246.16.197`）与艾瑞泽8车机（`10.246.16.116`）UDP 发现与 TCP 三次握手均成功，但连续 3 次均在 `startHandshake()` 阶段 34~71ms 内中断，未到达 `HELLO`。
- **定位缺陷**：`MobileSecurityStore.generateTlsKeyPair()` 遗漏 `KeyProperties.DIGEST_NONE`（Android Conscrypt 使用 `NONEwithECDSA` 签名 TLS 握手），且未显式绑定单一 `X509ExtendedKeyManager` 别名、日志未打印异常类名与堆栈。
- **应对**：升级 Keystore 别名为 `arrizolink_mobile_tls_v2` 强制重新生成含 `DIGEST_NONE` 的 ECDSA P-256 证书，使用 `SingleAliasServerKeyManager` 与 `notBefore - 1d` 时钟容差，并在双端加入带 `connectionId` 的全阶段与完整堆栈诊断日志。

---

## 二、已确认的平台约束与架构风险（P02/P03 重点应对）

### 3. P01 未声明 `INTERNET` 权限导致 `NetworkInterface` 列表为空（P02 已补齐权限）
- **状态**：✅ P02 已在双端补齐 `INTERNET` / `CHANGE_NETWORK_STATE` 权限并结合 `LinkProperties` + `NetworkInterface` 枚举，待实机验证
- **现象**：P01 仅声明 `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` 时，双端 `NetworkInterface.getNetworkInterfaces()` 返回空列表。
- **应对**：P02 已实现 `NetworkHelper`（手机端）与 `HeadunitNetworkHelper`（车机端），兼容手机热点接口（`ap*`/`swlan*`）、Wi-Fi 与无外网局域网。

### 4. 车机实际应用窗口为 `1533×720`，且屏幕刷新率约 `50.62 Hz`
- **状态**：✅ P01 实机证实（永久架构约束）
- **现象**：车机逻辑分辨率为 `1920×720`，实际应用窗口及可用区域为 `1533×720`（`Rect(287, 0, 1820, 720)`），系统刷新率为 `50.62 Hz`。
- **应对**：禁止硬编码 `1920×720`，所有 UI、视频缩放与触摸坐标映射均按运行时实际窗口与 `SurfaceView` 尺寸动态计算；P03 投屏需兼顾 `50.62 Hz` 显示节拍。

### 5. 车机仅有 2 核 Cortex-A55、2.83 GiB RAM、`/data` 1.77 GB 且无 HEVC 硬解
- **状态**：✅ P01 实机证实（永久性能边界）
- **风险**：车机 CPU 与存储资源偏紧凑，且无 HEVC（H.265）硬件解码器；P01 仅验证了 `640×360` 45 帧短序列硬解，尚未验证 `720p` / `1080p` 持续 30FPS 实时网络解码。
- **应对**：
  - 视频编码路线明确锁定 **H.264（`video/avc`）+ 硬件解码 `OMX.vpu.video_decoder.avc`**。
  - 车机端保持轻量化 XML + 原生 View，严格控制内存占用（P01 实测约 67 MB PSS）与 APK 体积。
  - P03 实机压测从 `1280×720`（或适配 1533×720 的低延迟分辨率）@ 30fps 起步评估实际帧率、延迟与 CPU 占用。

### 6. 车机无线网络接口角色与热点直连策略尚未实测
- **状态**：⏳ 待 P02 实机验证
- **背景**：`headunit_cpu.txt` 观察到系统后台运行 `hostapd` 与 `dnsmasq`（含 `192.168.33.2~254`），但 P01 采集时车机 Wi-Fi Client 处于关闭状态，尚未实测手机与车机的实际 IP 路由与 TCP 端口连通性，也不能干扰原厂 CarPlay 链路。

---

## 三、开发主机环境提示

### 7. 系统环境变量未配置 `ANDROID_HOME` 与 `adb`
- **状态**：已确认（P00）
- **应对**：工程通过 `local.properties` 指定 `sdk.dir=E\:\\Sdk`，Windows 实机调试命令统一使用 `E:\Sdk\platform-tools\adb.exe`。

### 8. 第三方 APK 可能不在原厂 Launcher 桌面直接显示
- **状态**：已知原厂特性
- **应对**：开发测试期通过 `adb shell am start -n com.arrizolink.headunit/.MainActivity` 启动，不修改原厂 Launcher。
