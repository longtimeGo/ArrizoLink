# ArrizoLink

**ArrizoLink** 是一款轻量、开源、零广告的 **Android 车机原生无线百度 CarLife 接收端**（当前主力模块为 `headunit` `0.4.1-carlife-mic`），首发并深度实车验证于 **2024 款奇瑞艾瑞泽8 卓越版（Android 10 / SEMIDRIVE X9 车机）+ iQOO Z11 Turbo（Android 16 / vivo Jovi InCar）**。

无需 Root、无需 Shizuku、无需外接互联盒子、**不修改原厂系统分区与原厂桌面**，即可让支持无线 CarLife 协议的安卓手机直连 Android 车机，获得**独立横屏导航、手机息屏保持、大屏反向触控、车机双路出声（音乐 + 导航语音）、方向盘按键切歌与接挂电话、开机自启无感直连**等接近原厂的车载互联体验。

> **安全与合规声明**
> - 本项目仅作为普通第三方 Android APK 运行，严禁且不会修改原厂系统分区、Launcher、CarPlay、HiCar、MCU、CAN、ECU 或电源管理策略。
> - 任何安装、调试与配置操作均应在**车辆安全停放状态**下进行，行车过程中请严格遵守交通法规。

---

## 目录

- [一、支持的核心功能](#一支持的核心功能)
- [二、实车运行性能数据](#二实车运行性能数据)
- [三、设备与生态兼容性矩阵](#三设备与生态兼容性矩阵)
- [四、已知局限性与待验证项](#四已知局限性与待验证项)
- [五、从零安装与使用指南](#五从零安装与使用指南)
- [六、从源码自行编译](#六从源码自行编译)
- [七、仓库结构与技术文档](#七仓库结构与技术文档)
- [八、开源致谢](#八开源致谢)

---

## 一、支持的核心功能

| 功能模块 | 说明 | 验证状态 |
| :--- | :--- | :---: |
| **无线 CarLife 4.1 协议直连** | 原生实现 7 条 TCP 通道（`7240` 控制 / `8240` 视频 / `9240` 媒体 / `9241` 导航 TTS / `9242` 语音 / `9340` 触控与硬按键 / `9440` 数据），自动兼容明文与 `CONTENT_ENCRYPTION`（RSA-2048 + AES-ECB）加密通道 | ✅ 已实车验证 |
| **RSA-2048 后台预热极速握手** | 启动待命服务后在低优先级后台线程预生成 RSA-2048 密钥，将双核 A55 车机上的加密握手耗时从 ~2.76s 压至 **40–65ms** | ✅ 已实车验证 |
| **H.264 硬件解码满屏直出** | 基于 `MediaCodec`（艾瑞泽8 实测 `OMX.vpu.video_decoder.avc`）直出 `SurfaceView`，动态适配窗口尺寸并按 16 像素对齐 | ✅ 已实车验证 |
| **沉浸全屏 & 左侧“小奇”避让双模式** | 支持标准 Android 沉浸全屏自动隐藏奇瑞左右边栏（`1920×720`）；内置开关支持**左侧留白 192px 避让奇瑞“小奇”悬浮语音球（`1728×720`）**，不遮挡左侧菜单按钮 | ✅ 已实车验证 |
| **车机双路 PCM 音频 & 物理音量联动** | 独立播放媒体音乐（`9240`，`USAGE_MEDIA` → `bus0_media_out`）与导航语音（`9241`，`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` → `bus3_navi_out`），完整适配 Android Automotive `CarAudioService` 音频焦点，支持方向盘/中控物理音量调节 | ✅ 已实车验证 |
| **大屏反向触控 & 手机息屏保持** | 车机触摸坐标精准映射注入 CarLife `9340` 通道；手机息屏、锁屏或退回桌面处理其他应用时，车机端独立虚拟横屏导航持续运行 | ✅ 已实车验证 |
| **倒车影像切换自动恢复** | 挂 R 档原厂倒车影像接管、切回 P 档重获窗口焦点时自动发送 `VIDEO_ENCODER_RESET` 刷新 IDR 关键帧，不断链、不黑屏 | ✅ 已实车验证 |
| **开机自启 + 热点后台自动直连** | 通过标准 `BOOT_COMPLETED` 拉起前台待命服务，检测到手机热点网关开启 `7240` 端口时直接接管会话并自动全屏进入，支持轮询等待 | ✅ 已实车验证（含过夜断电冷启） |
| **边缘可拖动悬浮入口（解决桌面白名单）** | 返回奇瑞原厂桌面后在屏幕边缘显示半透明可拖动胶囊（空闲显示 `● 互联`，后台播放中显示 `● 互联中`），点击 0.5 秒无断连切回全屏，进入前台自动隐藏 | ✅ 已实车验证 |
| **方向盘实体按键接管** | 监听奇瑞方向盘按键广播（`com.saic.keyevent.hardkey.report`）及标准 `MediaSession`，转发上一首（`88`）、下一首（`87`）、接听（`5`）、挂断（`6`/长按 `5`）以及**短按方向盘语音键（`290`）一键唤醒 Jovi 小V**至 CarLife `9340` 通道（内置 400ms 去重防抖；仅在 CarLife 会话连接中生效，长按 `290` 保留给原厂蓝牙配对，完全不影响 Apple CarPlay） | ✅ 已接入（语音键待复测） |
| **原生「车机桌面」图标返回** | 响应手机端 `MD_RETURN_TO_CAR (0x10021)`，直接点击 Jovi InCar 界面内蓝色「车机桌面」图标即可返回原厂桌面并保持后台声音 | 🔧 已实现（待实车目视复测） |
| **静音/来电自动暂停 & 日夜主题同步** | 监听 `AUDIOFOCUS_LOSS_TRANSIENT / GAIN` 自动暂停与续播音乐；监听车机 `UiModeManager` 同步日间/夜间主题（`HU_THEME_CHANGE = 0x18078`）给导航地图 | 🔧 已实现（待实车目视复测） |
| **车机顶棚麦克风收音（实验开关）** | 默认关闭，不抢占原厂“你好小奇”；在设置中手动授权 `RECORD_AUDIO` 并开启后，仅在触发 Jovi 语音识别（`0x10024`）时短时录制 `16kHz` PCM（默认 AES 加密）上送 `9242`（内置通话避让、15 秒硬超时保护、1.5 秒本地自测），并播报 `9242` 下行语音回复 | ✅ 已实车验证（打开高德等指令跑通） |

---

## 二、实车运行性能数据

测试环境：**2024 款奇瑞艾瑞泽8 卓越版**（Android 10 / API 29，双核 Cortex-A55，RAM ~2.83 GiB，`OMX.vpu.video_decoder.avc`）+ **iQOO Z11 Turbo**（Android 16，OriginOS，Jovi InCar），手机热点直连（`2026-12-19` 实车日志与 `dumpsys` 采集）：

| 实测指标 | 实测数值 |
| :--- | :--- |
| **实测硬解分辨率** | `1920×720@30fps`（纯满屏） / `1728×720@30fps`（避让小奇） / `1520×720@30fps` |
| **加密握手耗时（RSA 预热后）** | **`40 ~ 65 ms`**（完整 7 通道建链 + 鉴权 + 加密 + 视频初始化约 `0.49s`） |
| **首帧硬解渲染耗时** | **`641 ~ 1,122 ms`** |
| **平均单帧硬件解码耗时** | **`4.4 ~ 8.8 ms`** |
| **连续运行帧数与异常率** | 连续渲染 **`2,800+` 帧**，队列 `q = 0`，**`drop = 0`**，**`err = 0`**，0 崩溃 |
| **返回原厂桌面切回耗时** | 约 **`0.49 s`**（会话不断连、音乐/导航音频零中断） |
| **车机内存占用（`dumpsys meminfo`）** | **Total PSS `59.2 MB`**（Java Heap `10.2 MB` / Native Heap `18.3 MB` / Swap `0 KB`） |
| **车机 CPU 占用（`top -n 1`）** | App 主进程 **`11.4%`**（占双核 200% 总算力的 ~5.7%），`media.codec` `2.8%`，`audioserver` `2.8%` |

---

## 三、设备与生态兼容性矩阵

### 3.1 手机端兼容性（安卓自带智能车载 & 第三方 App）

`ArrizoLink` 实现的是**标准百度 CarLife 4.1 协议**，**并非只限 iQOO**，理论上所有具备无线 CarLife 发射能力的安卓手机均可连接：

| 手机品牌 / 系统 | 内置车联名称 / 使用方式 | 兼容性状态 | 说明 |
| :--- | :--- | :---: | :--- |
| **vivo / iQOO**（OriginOS） | 系统自带 **Jovi InCar** →「百度 CarLife」无线连接 | ✅ **已实机完整验证** | 已在 iQOO Z11 Turbo（Android 16）完整实测通过；原生独立虚拟横屏、息屏保持、双路声音体验极佳 |
| **小米 / 红米**（HyperOS / MIUI） | 系统自带 **Xiaomi CarWith**（CarLife 无线通道） | 🟡 **待实机验证** | 协议高度同源（本实现参考了 CarWith 的 CarLife 4.1 与加密规范），理论兼容；欢迎实测反馈 |
| **OPPO / 一加 / 真我**（ColorOS） | 系统自带 **OPPO Car+ 车联**（CarLife 无线通道） | 🟡 **待实机验证** | 支持标准 CarLife 无线通道，理论兼容；欢迎实测反馈 |
| **荣耀**（MagicOS） | 系统自带 **荣耀车联**（支持 CarLife 的版本） | 🟡 **待实机验证** | 部分机型/版本提供 CarLife 无线通道，待实机验证 |
| **三星 / Pixel / 摩托 / 其他安卓** | 应用商店安装官方 **「百度 CarLife+」App**（Wi-Fi 无线连接） | 🟡 **待实机验证** | 走标准 CarLife 无线端口 `7240~9440`，理论可用，功能完整度取决于百度 CarLife+ App 自身 |
| **苹果 iPhone**（iOS） | — | ❌ **不支持 / 不推荐** | 艾瑞泽8 等车型本身已带原厂无线 CarPlay，iPhone 请直接使用原厂 CarPlay |
| **华为鸿蒙**（纯 HiCar 协议） | — | ❌ **不走本项目** | 2024 款艾瑞泽8 原厂已预装华为 HiCar，请直接使用原厂 HiCar |

> **关于 ICCOA Carlink 与 亿连（CarbitLink）**
> - **不支持 ICCOA Carlink**：ICCOA 协议不公开，且握手要求联盟车厂 CA 证书双向鉴权，普通无证书开源 App 无法直连 ICCOA。
> - **不支持亿连（CarbitLink）**：亿连为闭源商业私有协议，与 CarLife 协议不互通。

### 3.2 车机 / 车型兼容性

| 车机 / 车型类别 | 兼容性状态 | 说明 |
| :--- | :---: | :--- |
| **2024 款奇瑞艾瑞泽8 卓越版**（Android 10，SEMIDRIVE X9） | ✅ **已深度适配与实车验证** | 已完整解决奇瑞桌面白名单、左上角“小奇”遮挡、X9 `CarAudioService` 音频焦点与奇瑞方向盘广播按键 |
| **其他奇瑞 / 星途 / 捷途 Android 10+ 车机** | 🟡 **高度兼容，待实测** | 同源系统架构；若屏幕无左上角“小奇”语音球，在设置中取消勾选「左侧留白 192px 避让小奇」即可纯满屏 |
| **其他品牌 Android 10+（API 29+）车机 / 后装安卓大屏** | 🟡 **核心通用，待实测** | 视频硬解、触摸、双路音频、自适应分辨率与标准 `MediaSession` 均使用 Android 公开 API；若车机桌面不锁白名单，安装后会直接显示桌面图标；方向盘私有广播需按具体车厂补充 |
| **Android 8 / 9（API 26–28）老款车机** | ❌ **当前 `minSdk = 29`** | 当前工程配置为 `minSdk = 29`（Android 10+），如需兼容 Android 8/9 可在 `headunit/build.gradle.kts` 降低 `minSdk` 并微调少量 API 后自行编译 |

---

## 四、已知局限性与待验证项

为保证信息真实透明，以下局限性与未闭环测试项全部如实列出：

1. **仅支持百度 CarLife 无线协议**：不支持 ICCOA Carlink、亿连、Apple CarPlay 或 Android Auto。
2. **接打电话依赖车机原厂蓝牙免提（Bluetooth HFP）**：
   - 遵循百度 CarLife / Jovi InCar 原始设计，拨号界面与来电显示走 CarLife，**实际双向通话语音与车机麦克风走手机与车机的原厂蓝牙 HFP**。
   - 若手机未连接车机原厂蓝牙，通话声音只能走手机听筒/扬声器。
3. **车机顶棚麦克风回传语音助手（`9242` VR 通道，默认关闭开关）**：
   - `0.4.1-carlife-mic` 已实车验证通过奇瑞 X9 顶棚麦（`VOICE_RECOGNITION`，峰值 `6,387~10,383`）+ AES 加密上送 `9242` 唤醒 Jovi 小V 并执行「打开高德」及播报回复；默认关闭，按需在设置页手动授权并勾选开启，说完立即释放麦克风，不干扰原厂小奇及蓝牙通话。
4. **奇瑞原厂桌面白名单限制**：
   - 实机分析证实奇瑞原厂桌面 `M1EDVDLauncher` 使用硬编码白名单（固定展示 9 个原厂图标），任何普通第三方 APK 都不会出现在原厂桌面上；且原厂系统精简了 Android 标准悬浮窗权限设置页。
   - 本项目通过**开机自启后台自动直连 + 边缘悬浮入口**合规绕开找图标难题，但首次安装需在连接 ADB 时经车主确认授权一次 `SYSTEM_ALERT_WINDOW`（Android 10 下重启持久有效，之后可彻底脱离电脑）。
5. **待继续实车长测项**：
   - 方向盘按键 400ms 去重防抖、原生「车机桌面」图标返回、静音/来电自动暂停续播、大灯日夜主题联动最终目视复测；
   - 车机彻底断电冷启动 `BOOT_COMPLETED` 自启验证；
   - 连续 30–60 分钟行车导航温升与长稳烤机；
   - 小米 CarWith / OPPO Car+ / 百度 CarLife+ 等更多安卓手机实机验证。

---

## 五、从零安装与使用指南

> 以下操作均在**车辆安全驻车状态**下完成。电脑只需在首次安装和授权时连接一次，完成后即可完全脱离电脑使用。

### 第 1 步：通过 ADB 安装车机端 APK
准备一根 USB 数据线连接笔记本电脑与车机（需按车型常规方法开启车机 USB 调试），确认 `adb devices` 已识别到车机后执行：

```bash
# 1. 安装或覆盖安装车机端 APK
adb install -r headunit/build/outputs/apk/debug/headunit-debug.apk

# 2. 首次启动一次应用
adb shell am start -n com.arrizolink.headunit/.MainActivity
```

### 第 2 步：（奇瑞等封闭桌面车机强烈推荐）一次性授予悬浮窗权限
由于奇瑞原厂精简了系统“悬浮窗权限设置页”，若希望**返回奇瑞原厂桌面后在屏幕边缘显示可拖动的 `● 互联` / `● 互联中` 入口**，且支持**在原厂桌面时后台自动全屏弹出 Jovi InCar**，可在征得车主确认后执行一次标准授权命令（重启持久生效，以后无需再插电脑）：

```bash
adb shell appops set com.arrizolink.headunit SYSTEM_ALERT_WINDOW allow
```

> 若你的车机本身自带“应用悬浮窗权限”设置页（如开放型安卓大屏），直接在车机系统设置或 `ArrizoLink` 内「设置 → 检查/申请悬浮权限」开启即可，无需 ADB 命令。

### 第 3 步：手机蓝牙与热点准备（推荐配置）
1. **蓝牙通话配置（确保接打电话走车机麦克风）**：
   - 手机正常配对并连接车机原厂蓝牙；
   - 在手机该蓝牙设备的设置里，**保持开启「通话音频」**，**建议关闭「媒体音频」**（让音乐和导航语音稳定走 CarLife Wi-Fi 通道，避免蓝牙 A2DP 争抢声源）。
2. **开启手机个人热点**：
   - 推荐 **5GHz** 热点（带宽更足、延迟更低）；若车机搜不到 5GHz，可切回 2.4GHz 兼容模式。
   - 在车机原厂「设置 → Wi-Fi」中连接你的手机热点，并设为自动连接。

### 第 4 步：日常上车使用流程（彻底脱离电脑）
1. **上车自动连网**：手机开启热点（可用手机自带快捷指令/自动化设置“连上车机蓝牙自动开热点”），车机自动连入热点。
2. **开启手机车联**：
   - **vivo / iQOO**：打开「设置 → 更多连接 → 智能车载（Jovi InCar）→ 百度 CarLife → 开始连接」（也可把 Jovi InCar 放到手机桌面快捷方式）；
   - **小米 / OPPO / 其他安卓**：打开自带 CarWith / Car+ 的 CarLife 无线连接，或打开「百度 CarLife+」App 的 Wi-Fi 连接。
3. **车机自动满屏接入**：
   - `ArrizoLink` 后台服务会自动探测到手机热点网关 `7240` 端口并**自动全屏弹出**（或点击桌面右侧边缘的 **`● 互联`** 悬浮小胶囊进入）；
   - 进入画面后，手机即可**直接锁屏息屏**放一边，全程在车机大屏触控操作导航与音乐。
4. **随时切回原厂车机界面**：
   - 直接点击 Jovi 画面里的蓝色 **「车机桌面」** 图标，或点击右上角极简半透明 **`···` → `返回桌面`**；
   - 返回原厂桌面/空调/车辆设置期间，音乐和导航语音继续播放，右侧边缘会高亮显示 **`● 互联中`**，随时一点 0.5 秒秒回。
5. **自定义设置（按需调整）**：
   - 点击右上角 **`···` → `设置`**，可按自己车型自由勾选/取消：
     - 开机后台待命并自动直连；
     - 返回原厂桌面后显示边缘 `● 互联` 悬浮入口；
     - 请求沉浸全屏模式；
     - **左侧留白 192px 避让左上角“小奇”图标**（艾瑞泽8 推荐开启；其他无左侧语音球车型可取消勾选以纯满屏）；
     - 备用手机 IP（默认自动识别热点网关，一般留空即可）。

### 卸载与彻底清理（零残留）
如果不想继续使用，只需一条标准命令即可彻底卸载，车机恢复 100% 出厂状态：

```bash
adb uninstall com.arrizolink.headunit
```

---

## 六、从源码自行编译

### 环境要求
- **JDK 21**（已验证 Oracle JDK `21.0.12`）
- **Android SDK**（`compileSdk = 36`，Android Build-Tools `35+` / `36`）
- **Gradle Wrapper**：仓库内置 `9.9.0`（AGP `9.5.3`）

### 编译与校验命令

在仓库根目录配置好 `local.properties`（指向本机 `sdk.dir`）后执行：

```bash
# 编译车机端 Debug APK + 运行全部单元测试 + Lint 检查
./gradlew :headunit:assembleDebug :headunit:testDebugUnitTest :headunit:lintDebug
```

Windows PowerShell：

```powershell
$env:JAVA_HOME = "<你的 JDK 21 路径>"
.\gradlew.bat :headunit:assembleDebug :headunit:testDebugUnitTest :headunit:lintDebug
```

编译产物位于：`headunit/build/outputs/apk/debug/headunit-debug.apk`（纯 Kotlin + 原生 XML，无 C/C++ native 库，全 ABI 兼容）。

---

## 七、仓库结构与技术文档

仓库已精简为**单一车机端 Android 模块（`:headunit`）**，彻底移除早期无用的手机端与独立协议模块，代码简洁易读（全量仅 12 个 Kotlin 核心文件）：

- **`headunit`（`com.arrizolink.headunit`，`0.4.1-carlife-mic`）**：
  - `MainActivity.kt`：纯净满屏 CarLife 承接页（`1920×720` / `1728×720` 避让小奇、设置与日志弹窗、本地 1.5 秒顶棚麦自测）
  - `CarLifeProtocol.kt`：百度 CarLife 4.1 帧编解码、精简 Protobuf、RSA-2048 后台预热与 AES-ECB 加解密
  - `CarLifeHeadunitReceiver.kt`：7 通道 TCP 无线客户端、自动轮询、反向触控、方向盘硬按键转发与日夜主题同步
  - `HeadunitVideoDecoder.kt` + `VideoStreamSupport.kt`：H.264 Annex-B 拆分、有界帧队列与 `MediaCodec` 硬解直出 `SurfaceView`
  - `CarLifeAudioPlayer.kt`：双路 PCM 播放（媒体 `9240` / 导航与语音 `9241`&`9242`）与 Android Automotive `CarAudioService` 音频焦点管理
  - `CarLifeVoiceRecorder.kt`：实验性车机顶棚麦克风 16kHz 按需短时收音与防干扰安全保护
  - `CarLifeEntryService.kt` + `BootCompletedReceiver.kt` + `CarLifeSessionHolder.kt`：开机自启、热点后台自动直连、方向盘广播监听与可拖动边缘悬浮入口
  - `HeadunitNetworkHelper.kt` + `AppLog.kt`：热点网关探测、局域网绑定与轻量内存日志

### 详细工程文档索引
- [开发规范与安全红线（GEMINI.md）](GEMINI.md)
- [实车测试记录与量化数据（docs/TEST_RECORDS.md）](docs/TEST_RECORDS.md)
- [已知问题、平台边界与根因分析（docs/KNOWN_ISSUES.md）](docs/KNOWN_ISSUES.md)
- [2024 款艾瑞泽8 硬件与设备档案（docs/DEVICE_PROFILE.md）](docs/DEVICE_PROFILE.md)
- [开源方案路线对比与调研（docs/OPEN_SOURCE_RESEARCH.md）](docs/OPEN_SOURCE_RESEARCH.md)

---

## 八、开源致谢与说明

- 本项目车机端 CarLife 4.1 协议帧格式、消息号及硬按键定义参考了 MIT 许可的开源项目 [wangxso/mcarplay](https://github.com/wangxso/mcarplay)，并结合 2024 款奇瑞艾瑞泽8 Android 10 车机需求独立精简重构。
- 欢迎其他车型和不同品牌安卓手机（小米 CarWith、OPPO Car+、荣耀车联、百度 CarLife+ 等）的车主通过 Issue / PR 补充兼容性实测记录！
