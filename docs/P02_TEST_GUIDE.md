# ArrizoLink P02 实机测试指南与验收清单（P02_TEST_GUIDE.md）

> 所有实机测试请在车辆安全停放状态下进行，不得在行驶中操作。本机 `adb` 路径为 `E:\Sdk\platform-tools\adb.exe`。

---

## 1. 安装与启动步骤

### 1.1 手机端（iQOO Z11 Turbo）
```powershell
& "E:\Sdk\platform-tools\adb.exe" devices -l
& "E:\Sdk\platform-tools\adb.exe" install -r "f:\Gemini\arrizo\mobile\build\outputs\apk\debug\mobile-debug.apk"
& "E:\Sdk\platform-tools\adb.exe" shell am start -n com.arrizolink.mobile/.MainActivity
```

### 1.2 车机端（奇瑞艾瑞泽8 Android 10）
```powershell
& "E:\Sdk\platform-tools\adb.exe" install -r "f:\Gemini\arrizo\headunit\build\outputs\apk\debug\headunit-debug.apk"
& "E:\Sdk\platform-tools\adb.exe" shell am start -n com.arrizolink.headunit/.MainActivity
```

---

## 2. 首次连接与配对操作步骤（优先验证方案 A：手机热点）

1. **建立局域网（方案 A）**：
   - 在 iQOO 手机系统设置中手动开启**个人热点**（建议优先测试 5GHz 频段）。
   - 在艾瑞泽8车机原厂系统 Wi-Fi 设置中连接该手机热点。
2. **启动手机端服务端**：
   - 打开手机端 `ArrizoLink 手机端` -> 首页点击**「启动连接服务」**（如弹出通知权限请允许，以便状态栏常驻可见）。
   - 点击**「重新检测网络」**，记录手机端显示的热点/Wi-Fi 候选 IPv4 地址与 TLS 证书短指纹。
   - 点击**「生成配对码」**，记录屏幕显示的 6 位短时配对码（有效期 120s）。
3. **车机端发现并首次配对**：
   - 打开车机端 `ArrizoLink 车机端` -> 首页先点击**「搜索附近手机」**测试 UDP 发现；若发现设备则点击自动填入 IP，若热点限制广播则直接手动输入手机候选 IPv4 与端口 `18686`。
   - 在配对码输入框填入手机端显示的 6 位配对码，点击**「连接 / 配对」**。
4. **手机端确认信任**：
   - 手机端首页顶部弹出**「车机请求配对确认」**卡片，核对车机名称与证书指纹后点击**「确认信任配对」**。
   - 双端均显示**「已连接」**，并开始 3 秒周期心跳与 RTT 刷新。

---

## 3. 网络性能测试操作步骤

1. 在车机端左侧栏切换到**「通信测试」**页签。
2. **双向消息验证**：点击「测试消息」，确认双端日志均有收发与回执记录。
3. **空闲 RTT 测试**：依次点击「RTT 20次」和「RTT 100次」，记录 Min / Avg / P95 / Max RTT 与成功率（设计目标：Avg ≤ 30ms，P95 ≤ 60ms）。
4. **吞吐量与并发心跳测试**：
   - 方向选「手机发 → 车机收」，先跑 `6Mbps / 10秒` 验证链路，再跑 `6Mbps / 60秒`、`12Mbps / 60秒` 及 `20Mbps / 10秒`。
   - 切换方向为「车机发 → 手机收」，测试反向 `6Mbps / 10秒`。
   - 观察吞吐期间控制通道心跳超时数（目标为 `0`）、CRC32 错误数（目标为 `0`）、序列异常数与车机 PSS 内存。
5. **导出测试报告**：双端均点击「导出JSON」和「导出TXT」，通过 ADB 拉取：
```powershell
& "E:\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.arrizolink.headunit/files/Documents/reports .\p02_headunit_reports
& "E:\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.arrizolink.mobile/files/Documents/reports .\p02_mobile_reports
```

---

## 4. P02 实机验收检查清单（当前均为待实机验证）

- [ ] 方案 A：手机热点连接建链成功
- [ ] 方案 B：车机热点连接建链成功（若原厂支持）
- [ ] 手动 IP 连接成功
- [ ] UDP 自动设备发现成功（或记录热点限制广播的现象）
- [ ] 首次配对流程正常（错误配对码被拒、手机端确认后通过）
- [ ] 双向测试消息收发正常
- [ ] 持续心跳 ≥ 10 分钟无异常断线
- [ ] 空闲 RTT 100 次测试（记录真实 Min/Avg/P95/Max）
- [ ] 2Mbps / 4Mbps / 6Mbps / 8Mbps / 12Mbps / 20Mbps 吞吐测试（含 6Mbps 与 12Mbps 持续 60s）
- [ ] 吞吐期间控制通道无心跳超时、CRC32 校验 0 错误、UI 无明显卡顿
- [ ] 手机锁屏及切后台后连接保持（OriginOS 后台设置确认）
- [ ] 车机点击「返回原厂桌面」后行为符合设置且不抢占桌面
- [ ] 车机 Wi-Fi 关闭再恢复后自动重连（目标 ≤ 15s）
- [ ] 手机热点关闭再恢复 / 手机 IP 变化后重新发现或手动更新重连
- [ ] 车机应用重启 / 手机服务重启后自动认证重连（无需重复配对）
- [ ] 用户主动点击「断开连接」后确认不再自动重连
- [ ] 删除配对设备后旧设备无法再通过认证
- [ ] 重复连接/断开 ≥ 10 次与持续连接 30 分钟稳定性验证
- [ ] 原厂功能兼容性回归检查（CarPlay、HiCar、蓝牙、音乐、电话、车辆设置、空调、倒车影像）
