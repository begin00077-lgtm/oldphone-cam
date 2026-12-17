# 项目进度与问题记录（2026-12-15）

## 已完成并实测通过

| 模块 | 状态 | 证据 |
|---|---|---|
| 设备画像 | ✅ | 荣耀9 STF-AL10, Kirin 960, Android 7.0, Magisk 29 |
| 自研 Camera2 采集 | ✅ | 720p 稳定出帧，熄屏不停 |
| WebRTC 信令（手机本地 :8080） | ✅ | PC 跨网访问正常，令牌鉴权生效 |
| P2P 打洞 | ✅ | srflx `36.163.154.154` |
| ICE 连通 | ✅ | `state=succeeded rtt=0.001s` |
| 音频 RTP | ✅ | `packetsSent=404` 持续增长 |
| **视频端到端出画面** | ✅ | `framesEncoded=364`，观看端 `Frames received: 105` |
| 纯 P2P（无 TURN） | ✅ | 代码中不配置任何 TURN |

## 当前性能瓶颈（未解决）

**现象**：画面能出，但帧率只有 2–3 fps（冷机 30fps 只能维持前几秒）。

**已排除**：
- 采集侧正常：`Cam2Yuv 已喂帧` 显示 720p 约 14fps 稳定喂入
- 网络正常：RTT 0.001s，零丢包
- 渲染正常：`Average render time: 1512us`（很快）
- 温度已排除：冷机 28°C 起步同样 2–3fps，30 秒后到 50°C

**真实原因（判断）**：
同机双开测试的固有干扰。推流（采集+编码）与观看（解码+渲染）跑在同一台
Kirin 960 上，互相抢 CPU。真实场景两台设备各跑一半负载，性能会好得多。

**待验证**：需要第二台设备做观看端，才能测出真实帧率。

---

# ✅ 最终方案与实测结果（2026-12-15 定稿）

## 架构（已放弃 WebRTC 视频，完全自研）

```
摄像头 --Surface零拷贝--> MediaCodec 硬编码 720p@30fps (High Profile, CBR)
                              ↓
                    H.264 码流 → 自研 RTP 打包 (RFC 6184, FU-A 分片)
                              ↓
                    AES-128-CTR 加密 → UDP 直连 (端口 8081)
                              ↓
                    观看端 → MediaCodec 硬解码 → SurfaceView
```

WebRTC 仅保留音频通道（对讲用），视频完全不走 WebRTC。

## 实测对比（决定性数据）

| 网络条件 | 码率 | 帧率 | 画质 |
|---|---|---|---|
| 2.4GHz 802.11n（链路 78Mbps，重传率 51%） | 1.8 Mbps | 29fps | 糊，勉强可辨 |
| **5GHz** | **5.9 Mbps** | **29fps** | **清晰无马赛克** ✅ |

**结论：瓶颈始终是 WiFi，不是手机硬件。**
荣耀9 编码 720p@30fps 时温度仅 33°C，性能严重过剩。

## 马赛克修复（四个参数配合）

| 参数 | 原值 | 现值 | 作用 |
|---|---|---|---|
| 关键帧间隔 | 2s | **1s** | 运动后脏块 1 秒内自动恢复 |
| 码率模式 | VBR | **CBR** | 运动时不主动降质量 |
| Profile | Baseline | **High** | CABAC + 8x8 变换，同码率画质 +20% |
| 码率 | 2.5M | **5–6M（5G）/ 3M（2.4G）** | 运动场景必需 |
| B 帧 | 默认 | **禁用** | 降低延迟 |

## 运行时调参（无需重编译）

```bash
adb shell su -c "setprop oldphonecam.bitrate 5000000"   # 码率
adb shell su -c "setprop oldphonecam.adaptive 0"        # 0=锁定码率, 1=自适应(默认)
```

## 自适应与恢复机制

- 观看端每 2 秒上报丢包（`/congest`、`/networkok`）
- 连续 3 次拥塞 → 降码率 20%；连续 10 次正常 → 升 10%
- 丢包时请求 `/keyframe` 补 I 帧（限流 2 秒，否则会拖垮解码器）
- 心跳包每 5 秒一次，防止 30 秒超时被踢
- 解码队列积压超 8 帧则丢弃旧帧，防止延迟累积卡死

## 已踩过并解决的坑（华为 hi3660 专属）

1. Camera2 单流会触发 `HwCamCfgSvr` SIGSEGV → 必须双流或纯 YUV ImageReader
2. 不能在 handler 线程同步等摄像头回调 → 死锁
3. `isHardwareAccelerated()` 是 API 29 → Android 7 上直接杀进程
4. 华为把 H.264 硬编上报成 `H265` → 需 SDP 文本校正 + 补 fmtp
5. `MAXBUNDLE` 会导致 `a=rtcp:9` 与 `a=rtcp-mux` 冲突 → 报 RTCP mux 失败，改用 BALANCED
6. WebRTC 自带 CameraVideoCapturer 在 Kirin 960 上不出帧 → 改用自研 YUV 喂帧
7. **自定义 H264OnlyEncoderFactory 会导致 WebRTC 完全不创建编码器**（framesEncoded 恒为 0）
   → 必须用官方 DefaultVideoEncoderFactory
8. `RTPParameters.Encoding.maxFramerate` 会让帧率崩到 2fps → 不要设
