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

### 2.1 P02 首次实机联调 TLS 握手 34~71ms 内中断（2.4GHz 实机已验证通过）
- **状态**：✅ 已解决（iQOO 2.4GHz 热点与艾瑞泽8车机已成功配对建连并实测约 6.03Mbps 有效吞吐）

### 2.2 Android 16（`targetSdk 36`）手机端顶部状态栏/挖孔区遮挡标题（P02.1 代码已修复，待实机复测）
- **状态**：🔧 代码已修复，待 iQOO Z11 Turbo 实机目视确认
- **根因**：Android 15/16 在 `targetSdk >= 35` 时强制启用 Edge-to-Edge，原手机端布局未监听 `WindowInsetsCompat.Type.statusBars() or displayCutout()` / `navigationBars()` / `ime()`。
- **修复**：在 `mobile/MainActivity.kt` 中通过 `WindowCompat.setDecorFitsSystemWindows(window, false)` + `ViewCompat.setOnApplyWindowInsetsListener` 动态注入顶部、底部与软键盘安全区 padding，保留系统状态栏，不硬编码高度。

### 2.3 5GHz 手机热点车机不易搜索到（待实机 Wi-Fi 扫描诊断定位）
- **状态**：⏳ 已知现象，当前默认推荐 2.4GHz 热点（已实测 ~6.03Mbps）；5GHz 待 P02.1 Wi-Fi 诊断报告采集分析
- **背景**：普通第三方应用在手机端无法通过公开 API 读取 SoftAP 频段/信道/加密方式；车机端需在 P02.1 授权位置权限后读取 `WifiManager.scanResults` 区分 2.4GHz 与 5GHz 列表及 DFS 信道提示，且明确区分「系统 Wi-Fi 热点扫描」与「ArrizoLink UDP 18688 局域网发现」。

### 2.4 主线程高频调用 `Debug.getMemoryInfo()` 引发 326 次 `memtrack` 报错与主线程卡顿（已修复，待实机复测）
- **状态**：🔧 代码已修复，待车机实机复测确认
- **根因**：车机端 `MainActivity.buildPerfReportText()` 在主线程每次收到 3 秒心跳 `PONG` 时调用 `Debug.getMemoryInfo()`，导致每 3 秒触发一次 `E memtrack: Couldn't load memtrack module` 与 UI 阻塞（配合启动期主线程 Keystore 解密与全量诊断引发 `Skipped 72 frames` / `Davey 2093ms`）。
- **修复**：移至后台 45s 定时采样并区分 Java Heap 与 PSS，异步加载启动数据并缓存静态硬件/测速历史。

### 2.5 手机息屏第 3 次（~30s）出现车机心跳超时 `11291ms`（根因待持续定位）
- **状态**：⚠️ 尚未确认根因（前两次息屏 38s / 167s 均正常保持，第 3 次 ~30s 出现 `11291ms > 10000ms` 超时）
- **应对**：双端心跳超时统一调整为 `15s`（仅提高短时波动容忍度，不代表根因已解决），新增心跳收发计数、停止原因、阶段状态 `CONNECTED`/`CLOSING` 及正常关闭区分，便于后续实机精确定位。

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

### 8. 奇瑞原厂桌面 `M1EDVDLauncher` 白名单与悬浮窗设置页精简（已定位根因）
- **状态**：✅ 2026-12-19 实机只读分析证实（永久原厂系统特性，严禁修改原厂桌面或冒充白名单包名）
- **现象与根因**：
  1. `/system/priv-app/M1EDVDLauncher` 内部通过 `com.chery.appmenu.WhiteList` 固定仅展示 9 个原厂图标（`LAU.AppMenuActivity: tempAppList.size=9`），任何普通第三方 APK（含 `ArrizoLink`、百度 CarLife、亿连）均不会自动出现在奇瑞桌面。
  2. 原厂系统以 `com.chery.settings` 替代了 AOSP 设置并精简了 `ACTION_MANAGE_OVERLAY_PERMISSION` 页面（`resolve-activity` 返回 `No activity found`）。
- **合规应对**：
  - `ArrizoLink` 车机端已实现标准 `BOOT_COMPLETED` 前台待命服务（`CarLifeEntryService`）、热点后台自动直连与标准 `SYSTEM_ALERT_WINDOW` 边缘可拖动悬浮入口（`● 互联` / `● 互联中`）；
  - 未获悬浮窗权限时不崩溃、不静默绕过；经车主本人明确确认后，可在连车 ADB 时一次性通过标准 `adb shell appops set com.arrizolink.headunit SYSTEM_ALERT_WINDOW allow` 授权（Android 10 下重启持久生效）。

---

## 四、P02.1 遗留技术债务与 P03 实机风险登记

### TD-P02.1-01：手机息屏长时稳定性与第 3 次息屏 ~30s 心跳超时根因
- **状态**：📋 登记为技术债务（P02.1 已将心跳超时放宽至 15s 并补充收发计数与阶段日志，但 1/5/15/30 分钟息屏实测与根因定位尚未全部闭环）
- **后续处理**：在 P03 投屏实机验证及 P05 后台稳定性阶段结合双端日志继续排查。

### TD-P02.1-02：5GHz 手机热点车机扫描兼容性
- **状态**：📋 登记为技术债务（当前默认推荐 2.4GHz 热点；车机 5GHz 扫描报告与信道/DFS/WPA2 兼容性实测尚未完成）
- **后续处理**：不影响 P03 基于 2.4GHz（实测 ~6.03Mbps）开展 360p/480p/720p 投屏验证。

### TD-P02.1-03：P02.1 启动卡顿对比、30 分钟持续连接与 4/6/10Mbps 吞吐复测
- **状态**：📋 登记为技术债务（后台 45s 内存采样、异步启动、证书不匹配停止重连已在代码中实现并通过单测，但尚未完成全量车机复测）

### P03 实机发现、已修复问题与现存平台边界（2026-12-19 实测更新）
1. **Android 14/15/16 旋转/重配重复 `createVirtualDisplay()` 导致授权撤销（已修复并实机验证）**：
   - **现象**：第 1 轮实测旋转屏幕或重配编码器必报 `Don't take multiple captures by invoking MediaProjection#createVirtualDisplay multiple times on the same instance`。
   - **修复**：`ScreenVideoEncoder` 改为单次创建 `VirtualDisplay`，重建 `MediaCodec` 时仅解绑 Surface 并调用 `virtualDisplay.resize(...) + surface = newSurface` 复用。
2. **车机投屏期间主线程 `Davey 1.0~2.8s` 与 KeyStore 解密中断（已修复并实机验证）**：
   - **根因**：`HeadunitSecurityStore` 无缓存导致每秒视频统计在解码线程与主线程高频触发 KeyStore IPC，且主线程每秒销毁重建隐藏首页按钮。
   - **修复**：增加内存缓存并跳过不可见面板刷新，第 2~4 轮投屏期间 `Davey` 与 KeyStore 报错均降为 0。
3. **120Hz 高刷手机帧率与 VBR 码率突发冲爆 2.4GHz 带宽（已修复并实机验证）**：
   - **现象**：第 2 轮输出达 `60.5 FPS / 9.14 Mbps`，第 3 轮锁 30FPS 后 VBR 拖动高德仍突发 `11~18.9 Mbps` 引起间歇卡顿。
   - **修复**：设置 `KEY_MAX_FPS_TO_ENCODER` + `BITRATE_MODE_CBR` + `KEY_I_FRAME_INTERVAL = 3`，1080p 封顶 `4.5 Mbps CBR`。
4. **控制/数据双通道乱序导致 720p 旋转后偶发 `dec=0.0` 冻屏（已修复并实机验证）**：
   - **修复**：手机端每次 IDR 前附带最新 SPS/PPS，车机端仅由数据流内字节变化的新 SPS/PPS 单线程触发单次解码器重建（实测 1080p 旋转重建 `531ms`，0 报错）。
5. **Android 16（OriginOS）息屏自动撤销 `MediaProjection`（平台硬边界）**：
   - **实测现象**：按下息屏键后系统比 `ACTION_SCREEN_OFF` 早 ~200ms 即回调 `MediaProjection.Callback.onStop()` 撤销授权；按安全红线不绕过，车机端已改为明确提示用户亮屏后重新点击开始投屏。
6. **物理屏录屏无法独立横屏（方案 A 平台边界）**：
   - 手机端新增基于标准 `SYSTEM_ALERT_WINDOW` 的可选「投屏锁定横屏」开关，可实现开播直接横屏显示高德，但会连同手机物理屏一起锁定横屏（停止投屏自动恢复）；若要“手机保持竖屏、车机独立横屏”，需独立虚拟屏能力。
7. **2024 款艾瑞泽8 `mcarplay v0.1.9` 开箱直连受阻（2026-12-19 实车日志实锤）**：
   - 车机 `bse_rfcomm` 要求同一条 SDP 记录同时包含 `0x1101 (SerialPort)` 与 `iAP2 UUID`，Android 公开 RFCOMM API 无法同时写入导致车机蓝牙 iAP2 回连失败；Wi-Fi 侧车机虽主动发出 4 次 `GET /ctrl-int/1/connect` 并开启 `onNotifyCPReadyToAuth`，但 `mcarplay v0.1.9` 因未过蓝牙执行 `INVITE_IGNORE_UNOWNED` 忽略，尚未进入 `pair-verify` 实测。
8. **跨设备端到端延迟**：目前未做跨设备时钟同步，车机界面严格标注「网络 RTT（非端到端）」，不得将 RTT 等同于端到端画面延迟。
