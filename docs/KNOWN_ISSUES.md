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

### 2. 车机 H.264 硬件解码能力尚未实测
- **背景**：历史命令 `dumpsys media.codec` 返回 `Can't find service: media.codec`。
- **风险**：若车机缺乏可用 H.264 硬件解码器，纯软解在高分辨率/高帧率下可能导致延迟或发热。
- **验证计划**：P01 在车机端通过 `MediaCodecList` 枚举全部视频解码器，并执行真实 H.264 码流到 `SurfaceView` 的解码自检。

### 3. 车机第三方 Activity 实际可用窗口区域可能小于 1920×720
- **背景**：历史窗口信息中 `mBounds=Rect(0, 0 - 1920, 720)`，而 `mAppBounds=Rect(287, 0 - 2111, 720)`。
- **风险**：若按固定 1920×720 布局，可能导致 UI 被裁切或触摸反控坐标偏移。
- **验证计划**：P01 实测车机端普通第三方 Activity 运行时的真实 Window 尺寸与 `WindowInsets`，所有 UI 与触摸坐标映射均按运行时实测尺寸动态计算。

### 4. 车机无线网络接口角色与热点直连策略未确认
- **背景**：历史记录包含 `wlan0`/`wlan1`/`eth0`、2.4G/5G 以及疑似热点 `艾瑞泽8-000001`（`192.168.33.1`），但车机固件可能对客户端隔离或端口访问存在限制，且不能干扰原厂 CarPlay 链路。
- **验证计划**：P01 采集车机各网卡实时状态；P02 在安全停放状态下实测手机与车机 TCP 连通性及并发蜂窝上网可行性。

### 5. 第三方 APK 可能不在原厂 Launcher 桌面直接显示
- **背景**：已知艾瑞泽8原厂 Launcher（`com.chery.launcher`）可能不自动展示普通第三方 APK 图标。
- **应对**：开发测试期使用 `adb shell am start -n com.arrizolink.headunit/.MainActivity` 启动；后续在不修改原厂系统前提下观察原厂应用列表的识别条件。
