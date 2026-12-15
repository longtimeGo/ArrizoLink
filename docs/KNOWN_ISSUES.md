# ArrizoLink 已知问题与风险跟踪（KNOWN_ISSUES.md）

本文件记录开发与实机测试过程中已发现的问题、潜在技术风险及应对方案。

---

## 环境与配置注意项

### 1. 系统环境变量未配置 `ANDROID_HOME` 与 `adb`
- **状态**：已确认（P00）
- **现象**：在 PowerShell 中直接执行 `adb` 报错未识别命令，`ANDROID_HOME` 与 `ANDROID_SDK_ROOT` 环境变量为空；实际 Android SDK 位于 `E:\Sdk`。
- **应对**：
  - P01 初始化 Gradle 工程时，在 `local.properties` 中显式写入 `sdk.dir=E\:\\Sdk`（不提交 Git）。
  - 后续提供的 Windows 实机调试命令均提供完整路径 `E:\Sdk\platform-tools\adb.exe`（如用户将其加入系统 `PATH`，也可直接用 `adb`）。

---

## 待实机确认的高风险项（将在 P01/P02 重点验证）

### 2. 车机 H.264 硬件解码能力（P01 实机已验证通过）
- **状态**：✅ P01 已验证通过（待补充完整解码器声明参数）
- **背景**：历史命令 `dumpsys media.codec` 返回 `Can't find service: media.codec`。
- **实测结果**：P01 车机实机测试已证实硬件解码器 `OMX.vpu.video_decoder.avc` 可正常创建、配置、启动、解码渲染 45/45 帧至 `SurfaceView` 并正常停止释放。

### 3. 车机第三方 Activity 实际可用窗口区域小于 1920×720（P01 实机已证实）
- **状态**：✅ P01 已证实，需在 P03/P06 持续遵守动态适配
- **实测结果**：逻辑分辨率为 `1920×720`，实际第三方应用窗口尺寸为 `1533×720`（宽度差约 387px）。
- **应对**：所有车机 UI、投屏视频缩放区域及触摸坐标归一化映射均严格以运行时实际窗口和 `SurfaceView` 尺寸为准，禁止硬编码 1920×720。

### 4. Android 16（API 36）无 `INTERNET` 权限时 `NetworkInterface.getNetworkInterfaces()` 返回空
- **状态**：⚠️ P01 手机端实机发现（已记录，待 P02 处理）
- **现象**：iQOO Z11 Turbo（Android 16 / API 36）在 P01 仅声明 `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` 时，`NetworkInterface.getNetworkInterfaces()` 返回空列表，导致本机 IPv4 与网卡列表为空；但 `ConnectivityManager.getLinkProperties()` 仍能读取 `wlan0` 路由信息。
- **应对**：P02 引入局域网通信时将声明 `INTERNET` 权限，并优先结合 `ConnectivityManager.getLinkProperties(network)?.linkAddresses` 获取本机 IPv4 地址。

### 5. 车机无线网络接口角色与热点直连策略未确认
- **背景**：历史记录包含 `wlan0`/`wlan1`/`eth0`、2.4G/5G 以及疑似热点 `艾瑞泽8-000001`（`192.168.33.1`），但车机固件可能对客户端隔离或端口访问存在限制，且不能干扰原厂 CarPlay 链路。
- **验证计划**：等待车机端 P01 完整报告中的网卡/路由信息，并在 P02 安全停放状态下实测手机与车机 TCP 连通性及并发蜂窝上网可行性。

### 6. 第三方 APK 可能不在原厂 Launcher 桌面直接显示
- **背景**：已知艾瑞泽8原厂 Launcher（`com.chery.launcher`）可能不自动展示普通第三方 APK 图标。
- **应对**：开发测试期使用 `adb shell am start -n com.arrizolink.headunit/.MainActivity` 启动；后续在不修改原厂系统前提下观察原厂应用列表的识别条件。
