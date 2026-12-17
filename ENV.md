# oldphone-cam 开发环境

旧手机当家庭监控（公网访问，无公网 IP）项目。

## 1. 项目根目录

```
F:\DeepSeekHarness\default-workspace\oldphone-cam\
├── ENV.md                 本文件
├── JOURNAL.md             每轮任务/结果记录
├── docs\                  设计文档、设备画像
├── app\                   监控端 App（荣耀9，Android 7.0）
├── viewer\                观看端 App（家人手机）
└── tmp\                   临时构建产物
```

## 2. 怎么构建 / 运行 / 打包

工具链不在 PATH，必须显式设置：

```powershell
$t = 'F:\DeepSeekHarness\default-workspace\tools'
$env:JAVA_HOME = "$t\jdk"
$adb = "$t\platform-tools\adb.exe"
```

直接用 aapt2 + javac + d8 + apksigner 手工构建（**没有 Gradle**，见第 8 节）。

## 3. 工具链位置（绝对路径）

| 工具 | 路径 |
|---|---|
| JDK 17 (Zulu) | `F:\DeepSeekHarness\default-workspace\tools\jdk\` |
| build-tools 34 | `F:\DeepSeekHarness\default-workspace\tools\build-tools\android-14\` |
| android.jar (API 34) | `F:\DeepSeekHarness\default-workspace\tools\platform\android-34\android.jar` |
| adb | `F:\DeepSeekHarness\default-workspace\tools\platform-tools\adb.exe` |
| Gradle | **没有安装** |

## 4. 凭据 / 签名 / 密钥

- 签名 keystore：`F:\DeepSeekHarness\default-workspace\signing-repo\` 下（见该目录）
- 签名密码不写进文档，见 `signing-repo` 内的说明文件

## 5. 设备 / 服务器

| 项 | 值 |
|---|---|
| 监控端设备 | 荣耀9 STF-AL10，serial `CSX0217B07005608` |
| 连接方式 | USB adb（`adb -s CSX0217B07005608`） |
| 无线网段 | 需现场确认，手机连 WiFi 后问用户 |
| 服务器 | **无 VPS**，靠 Tailscale 免费中继 |

验证连通：

```powershell
& $adb devices -l
& $adb -s CSX0217B07005608 shell getprop ro.build.version.release
```

## 6. 项目关键事实与历史包袱

**设备硬指标（2026-12-15 实测）**

| 项 | 值 |
|---|---|
| 型号 | 荣耀9 STF-AL10，Kirin 960 (hi3660)，8核 big 2.36GHz |
| Android | **7.0 / SDK 24**（这是硬约束） |
| Root | **Magisk 29.0**，`/sbin/su` -> `./magisk`，`su -c id` 返回 `u:r:magisk:s0` |
| RAM | 5.6 GB（可用 3.2 GB） |
| 存储 | 52 GB，剩余 41 GB |
| 屏幕 | 1080x1920 @480dpi |
| 编码器 | `OMX.hisi.video.encoder.avc`（硬件 H264），720p@175fps，1080p@97fps |
| 编码器(HEVC) | `OMX.hisi.video.encoder.hevc`，720p@190fps，1080p@91fps |
| 解码器 | `OMX.hisi.video.decoder.avc`，720p@200fps，1080p@160fps |
| 摄像头 | Camera0=BACK，Camera1=FRONT（2 路） |
| SELinux | enforcing |
| 分区加密 | 是（`ro.crypto.state=encrypted`） |

**包名约定**：`com.oldphonecam`
**版本号**：见 `app\AndroidManifest.xml` 的 versionName

## 7. 业务规则与容易搞错的点

1. **Android 7.0 无 Camera2 的 `TEMPLATE_RECORD` 兼容保证**，华为 HAL 有私有 vendor tag，必须实测。
2. 华为 EMUI 有「受保护应用」机制会杀后台，**不 root 无解**；本机已 root，用 Magisk 处理。
3. 前台服务是 Android 7 唯一的保活手段（无 JobScheduler 灵活保活）。
4. 应用出站不要绑死 IPv4，运营商环境可能只有 IPv6。
5. **电池现在只剩 6%**，动手前必须充电，否则测试中随时关机。

## 8. 已知限制 / 别浪费时间重试

| 试过 | 结果 / 原因 |
|---|---|
| `gradle` 命令行 | **未安装**，不要假设有 Gradle；用 aapt2/javac/d8 手工链路 |
| `java` / `adb` 在 PATH 里 | 都没有，必须用绝对路径 |
| `dumpsys media.camera` 抓摄像头分辨率 | 输出只有 vendor tag 定义，抓不到支持尺寸；要用 App 内 `CameraCharacteristics` 打印 |
| `dumpsys battery` 抓电量 | 能抓到（level=6） |
| `dumpsys webviewupdate` 抓 WebView 版本 | 输出为空，抓不到 |
| `javac -bootclasspath android.jar` | **会丢 LambdaMetafactory**，lambda 报"找不到 metafactory"。改用 `-classpath` + `--release 8` |
| PowerShell 脚本里有中文 | 必须存成 **UTF-8 带 BOM**，否则按 GBK 解析出现乱码+语法错误。`edit` 工具会去掉 BOM，改完要重新加 |
| 单路编码流 `singletonList(inputSurface)` | **华为 HAL 必崩**：`HwCamCfgSvr` SIGSEGV。必须开**双流**（编码流 + 一路 YUV ImageReader） |
| 下发 `CONTROL_AE_TARGET_FPS_RANGE` | 崩溃的诱因之一，本机默认关闭（见 `FORCE_FPS_RANGE`） |
| `MediaCodecInfo.isHardwareAccelerated()` | **API 29 才有**，Android 7 调用抛 `NoSuchMethodError` 且直接杀进程。必须反射+try/catch |

## 9. 关键坑（华为 hi3660 专有，2026-12-15 实测）

### 9.1 摄像头必须双流
```
✅ targets = [encoderSurface, yuvImageReaderSurface]   // 复刻官方相机 preview+record
❌ targets = [encoderSurface]                            // HwCamCfgSvr SIGSEGV
```
崩溃特征：`Fatal signal 11 >>> /vendor/bin/HwCamCfgSvr` +
`E DataTable: hwcam_data_table_set_entry_data failed, error id : 22`

### 9.2 不能在 handler 线程同步等待摄像头回调
`openCamera()` 跑在 `handler` 线程，若在里面 `latch.await()`，
`onOpened` 回调投递到同一个被阻塞的 Looper → 永不执行 → 5 秒超时误报"摄像头打开超时"。
**必须改成纯异步回调链**（onOpened 里直接 createCaptureSession）。

### 9.3 探测类代码一律包 try/catch(Throwable)
Android 7 缺很多新 API，直接调用抛 `NoSuchMethodError` 会杀整个进程。
MainActivity.probeAll 已整体包了 try/catch。

## 10. 实测基线（2026-12-15）

| 指标 | 值 |
|---|---|
| 视频 | 1280x720，**实测 ~17 fps**，2 Mbps，H.264 baseline |
| 音频 | AAC 48kHz 单声道 64kbps |
| 熄屏 | ✅ 帧数继续增长，进程存活 |
| 连续运行 | 40s+ 无崩溃，HwCamCfgSvr 零崩溃 |
| 温度 | SoC 28.8°C（冷机），电池 22°C |

## 11. WebRTC 集成（方案 A）—— 2026-12-15

### 11.1 依赖

| 项 | 值 |
|---|---|
| 库 | `io.github.webrtc-sdk:android:150.7871.10`（47 MB AAR） |
| 来源 | Maven Central `https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/` |
| 本地位置 | `app/libs/webrtc.aar` |
| **minSdk** | **21**（AAR 自带 manifest 声明，设备 SDK 24 满足） |
| ABI | arm64-v8a / armeabi-v7a / x86 / x86_64，各 1 个 `libjingle_peerconnection_so.so`(12.3 MB) |
| 无 libc++_shared | 静态链接，不需要额外打包依赖 |

构建脚本（`build.ps1`）已自动处理 AAR：解包 → classes.jar 进 javac/d8 classpath → jni/*/**.so 打进 APK 的 `lib/<abi>/`。

### 11.2 架构

```
Camera2(WebRTC 自带采集器) -> VideoSource -> VideoTrack ─┐
麦克风 -> AudioSource -> AudioTrack ────────────────────┼-> PeerConnection
                                                         │
SignalingServer(手机本地 HTTP :8080) <-> 观看端 <---------┘
```

**信令接口**（全部要 `?token=<32位hex>`，无令牌返回 `{"error":"forbidden"}`）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 无鉴权探活，返回 `{"ok":true}` |
| GET | `/offer?token=` | 取 SDP offer |
| POST | `/answer?token=` | 提交 answer（body 里 `{"sdp":"..."}`） |
| GET | `/ice?token=` | 取本端候选（增量，取完即清） |
| POST | `/ice?token=` | 提交观看端候选 |

### 11.3 华为 hi3660 的三个 WebRTC 大坑

**坑 1：H.264 硬编被上报成 "H265"**
```
系统媒体层真实存在: OMX.hisi.video.encoder.avc   (video/avc H.264 硬编)
WebRTC 的 HardwareVideoEncoderFactory 却报告: ["H265"]
```
后果：SDP 里 `a=rtpmap:43 H265/90000`，观看端（浏览器等）不支持 H265 → 黑屏；
若过滤掉 H265 则变成 `m=video 0`（无可用编码）。
**解法**（已实现，见 `H264OnlyEncoderFactory` + `WebRtcSender.fixCodecName`）：
1. 不信任 WebRTC 的名字，自己用 `MediaCodecList` 按 MIME `video/avc` 枚举真实编码器
2. `getSupportedCodecs()` 只回一个条目
3. **SDP 生成后把 `H265/90000` 文本替换成 `H264/90000`** ← 这一步是决定性的

**坑 2：VP8 会被优先协商**
默认工厂会把 VP8 排在前面，而本机 VP8 只能软编（720p 软编在老机上延迟爆炸）。
已用自定义工厂排除 VP8/VP9/AV1。

**坑 3：`iceCandidatePoolSize` 不设时可能长时间不出候选**
已设 `iceCandidatePoolSize=2`、`iceCheckMinInterval=100`，
实测约 60ms 内出全部候选。

### 11.4 实测：STUN 打洞成功（关键验证）

```
host   192.168.0.102:57274        ← 局域网直连
host   127.0.0.1:47888            ← 回环（可忽略）
srflx  36.163.154.154:34467       ← 公网映射（STUN 探测到的真实出口 IP+端口）
```

`36.163.154.154` 就是家里宽带经 NAT 后的公网出口。
**结论：即使家里没有公网 IP，P2P 打洞在正常宽带下是可用的**；
打洞失败时再由 Tailscale 中继兜底。

### 11.5 当前状态

| 项 | 状态 |
|---|---|
| 信令服务 | ✅ 从 PC 跨网访问正常，鉴权生效 |
| SDP offer | ✅ 合法，H264 已校正 |
| ICE 候选 | ✅ host + srflx 均产出 |
| 摄像头 | ✅ 30 fps 稳定 |
| 端到端观看 | ❌ **尚未完成**（还没写观看端） |
