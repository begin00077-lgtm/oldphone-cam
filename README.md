# oldphone-cam · 旧手机监控

把闲置的荣耀9 变成家庭监控摄像头：**自研 H.264 推流、1080p 低延迟、录像回放、局域网自动发现**。

## 架构

```
荣耀9（监控端）                          真我（观看端）
─────────────────                       ─────────────────
Camera2 采集                              UDP 接收 + AES 解密
    ↓                                         ↓
MediaCodec 硬编码 H.264                  MediaCodec 硬解码
    ↓                                         ↓
GL 叠印时间戳（烧进视频）                  TextureView 显示
    ↓                                         ↑
AES-128-CTR 加密  ──── UDP :8081 ─────────────┘
    ↓
MediaMuxer 分段录像（MP4）
    ↓
HTTP :8080（登录/列表/回放/下载/删除）
    ↑
UDP :9527 局域网广播 ──→ 自动发现
```

## 已实现功能

### 实时画面

| 功能 | 实现 |
|---|---|
| 1080p / 720p / 480p 切换 | 观看端请求，监控端重建编码器 |
| 低延迟 | 自研 RTP 打包（RFC 6184 FU-A），无 B 帧，GOP=1s |
| 时间戳烧进视频 | GL 着色器合成，录制和下载的文件里都有 |
| 声音 | AAC 48kHz 单声道 64kbps，同一 UDP 通道 |
| 在线状态 | 3 秒无数据即判离线，绿/红显示 |
| 断线自愈 | 监控端重启后 4 秒内自动重连 |
| 半透明控制按钮 | 画质 / 横屏 / 声音 |

### 录像与回放

| 功能 | 实现 |
|---|---|
| 分段录像 | 5/10/20/30/60 分钟可选 |
| 空间管理 | 剩余 <2GB 自动删除最旧文件 |
| Fast Start | moov 前移，在线播放可秒开 |
| 文件名 | `2026-12-16_21-06-48_到_21-11-48.mp4`（时间区间） |
| 日期目录 | 一级按天分组，点进去看当天视频 |
| 在线播放 | 支持 HTTP Range、拖动进度、0.5~10 倍速 |
| 下载 | 圆形进度条，支持暂停/续传，已下载显示灰色 |
| 删除 | 单条删除 + 批量删除 |

### 网络与安全

| 功能 | 实现 |
|---|---|
| 局域网自动发现 | 监控端每秒 UDP 广播，换 WiFi/IP 变化自动跟上 |
| 免登录 | 首次登录后保存会话，之后直接进主页 |
| 视频流加密 | AES-128-CTR + 配对令牌鉴权 |
| 账号 | PBKDF2 哈希，单账号 10 会话并发 |

## 目录结构

```
oldphone-cam/
├── app/                     监控端（荣耀9）
│   ├── AndroidManifest.xml
│   └── src/com/oldphonecam/sender/
│       ├── MonitorService.java        主服务，HTTP 路由
│       ├── account/AccountManager.java 账号与会话
│       ├── discovery/LanBroadcaster.java 局域网广播
│       ├── record/
│       │   ├── SegmentedRecorder.java 分段录像
│       │   └── Mp4FastStart.java      moov 前移
│       ├── rtc/
│       │   ├── Camera2SurfaceSource.java Camera2 采集
│       │   ├── HardwareH264Encoder.java  硬编码
│       │   ├── QuadOverlay.java          四角可调 GL 叠加
│       │   └── SignalingServer.java      HTTP 服务
│       └── rtp/
│           ├── HighDefVideoPipeline.java 管线总装
│           ├── SecureUdpVideoServer.java UDP 服务端
│           └── AudioCapture.java         AAC 采集
├── viewer-src/com/oldphonecam/viewer/  观看端（任意安卓机）
│   ├── SplashActivity.java        启动中转（不闪登录页）
│   ├── LoginActivity.java         登录
│   ├── MonitorHomeActivity.java   三页签主页
│   ├── LiveView.java              内嵌实时画面
│   ├── LanDiscovery.java          局域网发现
│   ├── RecordPlayerActivity.java  录像播放器
│   ├── DownloadManager.java       下载管理（单例，跨页面）
│   ├── DownloadProgressView.java  圆形进度条
│   ├── UdpVideoReceiver.java      UDP 接收
│   └── AudioPlayer.java           AAC 播放
├── build.ps1                构建监控端
├── build-viewer.ps1         构建观看端
├── ENV.md                   开发环境说明
└── STATUS.md                本文档
```

## 构建

需要 JDK 17、Android SDK build-tools 34、android.jar（API 34）。不使用 Gradle，手工链路：`aapt2 + javac + d8 + apksigner`。

```powershell
# 监控端
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1

# 观看端
powershell -NoProfile -ExecutionPolicy Bypass -File .\build-viewer.ps1
```

产物在 `build/` 下。

## 部署

```powershell
# 安装
adb -s <serial> install -r -t build\oldphonecam-sender.apk
adb -s <serial> install -r -t build\viewer\oldphonecam-viewer.apk

# 启动监控（root）
adb -s <serial> shell "su -c 'am startservice -n com.oldphonecam.sender/.MonitorService -a com.oldphonecam.sender.START_RTC --ez audio true'"
```

## HTTP 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 健康检查，无鉴权 |
| GET | `/now` | 时间信标 |
| POST | `/login` | `{user,pass}` → `{ok,session,...}` |
| POST | `/passwd` | 修改密码 |
| GET | `/pair?session=` | 会话换配对令牌 |
| GET | `/records?token=&session=` | 录像列表 |
| GET | `/record/file?token=&session=&name=` | 下载（支持 Range） |
| POST | `/record/settings?token=&session=` | `{on,seg}` 录像开关/分段 |
| GET | `/record/delete?session=&name=` | 删除录像 |
| GET | `/bitrate?session=&fixed=0\|1` | 固定码率开关 |
| GET | `/keyframe?token=` | 请求关键帧 |
| GET | `/exposure?token=&ev=` | 曝光补偿 -8..8 |

## 局域网自动发现

监控端每秒向 `255.255.255.255:9527` 广播：

```
OLDPHONECAM|v1|ip=192.168.0.102|port=8080|name=旧手机监控|t=<毫秒时间戳>
```

观看端监听同一端口，10 秒未收到即判离线。**换 WiFi、IP 被重新分配都能自动跟上，无需手动配置。**

## 关键实现要点

### 为什么不用 WebRTC

早期版本用 WebRTC 做推流，实测只有 2–3fps。原因是 WebRTC 的拥塞控制、jitter buffer、NACK 重传在局域网低延迟场景下反而拖累性能。改为自研 RTP over UDP 后稳定 30fps。

### 为什么不用 texMatrix 做画面方向

华为 HAL 返回的 `texMatrix` 是 `[0,-1,0,0 | -1,0,0,0 | ...]`，属于对角线翻转而非标准旋转，用它渲染会得到镜像或倒转的画面。`QuadOverlay` 改为直接指定四个角的纹理坐标，不依赖 HAL：

```java
// 系统属性可运行时调整，10 秒生效，无需重装
setprop oldphonecam.uv "0,0,1,0,0,1,1,1"
```

### 为什么下载进度要用自定义实现

系统的 `DownloadManager` 无法在列表行内显示进度。改为自建 `DownloadManager` 单例，任务在内存中跨页面存活，支持 Range 断点续传。

### 视频时长虚拟化问题（已修）

早期音频轨道用帧数推算 PTS、视频轨用编码器绝对 PTS，两轨原点不一致导致 5 分钟视频显示成 10 分钟。修复方式：两条轨道统一减去各自第一帧的绝对时间戳。

### 播放流畅度

**不要用自定义 `MediaDataSource`**。它在 `readAt()` 里同步阻塞网络 IO，MediaPlayer 无法预取，实测解码掉到 4fps，画面一帧一帧。必须用 `setDataSource(url)` 走原生 HTTP 数据源，它自带预缓冲和多线程预取。

## 硬件限制

### 荣耀9（STF-AL10）

- 只有 2 颗摄像头：后置（camera 0，方向 90°）、前置（camera 1，方向 270°）
- **没有独立广角镜头**，双摄是彩色 + 黑白辅助，同焦段
- Camera2 单流会 SIGSEGV → 必须双流（编码 Surface + YUV ImageReader）
- 非标准分辨率（960x540 等）会让 HAL 掉到 2fps → 只能用 4K/1080p/720p/VGA/QVGA
- `MediaCodecInfo.isHardwareAccelerated()` 是 API 29 → Android 7 直接崩
- 把 H.264 硬编上报成 "H265"
- **内核不暴露充电控制接口**，`/sys/class/power_supply` 下无任何可写节点，无法做自动充断电

## 已知限制

| 限制 | 原因 |
|---|---|
| 无法公网访问 | 双层 NAT，光猫超管密码未知；Tailscale 在 Android 7 装不上；实测对称型 NAT，P2P 打洞不可行 |
| 无法控制充电 | 见上，内核无接口 |
| 固定码率下网络差会花屏 | 不降码率换取文件大小稳定，可随时在设置里关掉 |
| CBR 未完全生效 | 华为 HAL 可能内部仍用 VBR，同为 5 分钟的视频大小会因场景复杂度不同而差异较大 |

## 开发踩坑记录

1. **脚本必须 UTF-8 带 BOM**，否则 PowerShell 5.1 按 936 代码页解析中文报错
2. `javac -bootclasspath android.jar` 会丢 LambdaMetafactory → 用 `--release 8` + `-classpath`
3. `javac -encoding UTF-8` 必须显式指定，否则中文注释导致乱码
4. Android 7 不支持 `PBKDF2WithHmacSHA256`（API 26 才有）→ 需 SHA1 回退
5. `MediaMuxer` 只在 `stop()` 时写 moov，`force-stop` 会产出坏文件 → 需 `onDestroy` + JVM 关闭钩子
6. GLSL 里 `fixed` 是保留字，不能当变量名
7. `updateTexImage()` 必须在 GL 上下文里调用，否则抛 `IllegalStateException`
8. `getTransformMatrix()` 在没调用 `updateTexImage` 时返回单位矩阵
