package com.oldphonecam.sender.rtp;

import android.content.Context;
import android.util.Log;

import com.oldphonecam.sender.rtc.Camera2SurfaceSource;
import com.oldphonecam.sender.rtc.HardwareH264Encoder;

/**
 * 高清视频链路总装：摄像头 -> 硬编码 720p -> 加密 RTP -> UDP 直发。
 *
 * 完全绕开 WebRTC 的视频编码/缩放：
 *   - 编码走系统相机的零拷贝路径（实测 720p@30fps，33°C）
 *   - RTP 由我们自己的打包器生成（标准 RFC 6184）
 *   - 传输走加密 UDP，带令牌鉴权与防重放
 *
 * WebRTC 仅保留音频（对讲）用途，互不干扰。
 */
public class HighDefVideoPipeline {

    private static final String TAG = "HDVideo";

    /** 视频 UDP 端口（信令 HTTP 用 8080，视频用 8081） */
    public static final int VIDEO_PORT = 8081;

    /**
     * 720p@30fps 的推荐码率。
     *
     * 实测调整过程：
     *   2.5Mbps → 运动时马赛克（码率不足）
     *   4.0Mbps → 画面清晰，但 2.4GHz WiFi 丢包严重（重传率 51%）
     *
     * 2.4GHz / 802.11n 单流环境下的现实上限约 2.5-3Mbps。
     * 这里取 3Mbps 作为起点，并配合自适应降码率兜底。
     */
    public static final int DEFAULT_BITRATE_720P = 3_000_000;

    /** 自适应下限：再低画质就无法接受了 */
    public static final int MIN_BITRATE_720P = 1_200_000;

    /**
     * 是否允许自适应降码率。
     *
     * 2.4GHz 实测：降码率能保画面不花屏，但画质会明显变糊。
     * 用户选择「锁定 3Mbps 接受偶尔马赛克」时关掉自适应。
     * 通过 system property oldphonecam.adaptive 控制（默认开）。
     */
    private static boolean adaptiveEnabled = true;
    public static void setAdaptiveEnabled(boolean on) { adaptiveEnabled = on; }
    public static boolean isAdaptiveEnabled() { return adaptiveEnabled; }

    /**
     * 固定码率模式。
     *
     * 开启后不再自适应降码率，始终用设定的码率编码：
     *   · 文件大小可预测（3Mbps × 300秒 ≈ 113MB / 5分钟）
     *   · 夜间静止画面也保持同样体积，不会突然只有几十 MB
     *   · 代价：网络差时可能出现马赛克
     *
     * 由观看端设置页控制，持久化在 SharedPreferences。
     */
    private static volatile boolean fixedBitrate = false;
    public static void setFixedBitrate(boolean on) { fixedBitrate = on; }
    public static boolean isFixedBitrate() { return fixedBitrate; }

    /** 通过 system property 覆盖初始码率（便于现场调参对比）。 */
    public static int readBitrateOverride(int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, "oldphonecam.bitrate", "");
            if (v != null && !v.isEmpty()) {
                int n = Integer.parseInt(v.trim());
                if (n >= 200_000 && n <= 20_000_000) {
                    Log.i("HDVideo", "码率被 property 覆盖为 " + n);
                    return n;
                }
            }
        } catch (Throwable ignored) {}
        return def;
    }

    /** 是否关闭自适应（锁定码率）。 */
    public static boolean readAdaptiveOverride(boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, "oldphonecam.adaptive", "");
            if ("0".equals(v)) return false;
            if ("1".equals(v)) return true;
        } catch (Throwable ignored) {}
        return def;
    }

    /** 通过 property 覆盖分辨率，格式 1920x1080。 */
    public static int[] readResolutionOverride(int[] def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, "oldphonecam.resolution", "");
            if (v != null && v.contains("x")) {
                String[] p = v.trim().split("x");
                int w = Integer.parseInt(p[0].trim());
                int h = Integer.parseInt(p[1].trim());
                if (w >= 320 && w <= 3840 && h >= 240 && h <= 2160) {
                    Log.i("HDVideo", "分辨率被 property 覆盖为 " + w + "x" + h);
                    return new int[]{w, h};
                }
            }
        } catch (Throwable ignored) {}
        return def;
    }

    private final Context ctx;
    private volatile int width;
    private volatile int height;
    private final int fps;
    private volatile int bitrate;
    private final SecureUdpVideoServer server;

    private HardwareH264Encoder encoder;
    private Camera2SurfaceSource camera;
    private com.oldphonecam.sender.rtc.QuadOverlay overlay;
    private AudioCapture audio;
    private com.oldphonecam.sender.record.SegmentedRecorder recorder;
    private volatile boolean running;

    private long framesSent;
    private long lastLogAt;

    public HighDefVideoPipeline(Context ctx, int width, int height, int fps,
                                int bitrate, SecureUdpVideoServer server) {
        this.ctx = ctx;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
        this.server = server;
    }

    public boolean start() {
        try {
            server.initPacketizer();
            server.start();
            return startEncoderPipeline();
        } catch (Throwable t) {
            Log.e(TAG, "启动失败", t);
            stop();
            return false;
        }
    }

    /**
     * 只重建「编码器 + 摄像头」，保留 UDP 服务端与客户端连接。
     *
     * 这是画质切换的正确做法：
     *   分辨率变化必须重建 MediaCodec，但 UDP socket、AES 会话、
     *   客户端列表都必须保持不变，否则观看端握手失效、画面卡死。
     */
    public boolean switchResolution(int newW, int newH, int newBitrate) {
        try {
            if (newW == width && newH == height && newBitrate == bitrate) {
                Log.i(TAG, "参数未变，忽略切换");
                return true;
            }
            Log.i(TAG, "切换分辨率 " + width + "x" + height
                    + " -> " + newW + "x" + newH + " @" + newBitrate);

            // 1) 只停编码器与摄像头
            running = false;
            try { if (camera != null) camera.stop(); } catch (Throwable ignored) {}
            camera = null;
            try { if (encoder != null) encoder.stop(); } catch (Throwable ignored) {}
            encoder = null;
            Thread.sleep(200);

            // 2) 更新参数并重建
            this.width = newW;
            this.height = newH;
            this.bitrate = newBitrate;
            boolean ok = startEncoderPipeline();
            if (ok) {
                // 等编码器产出 CSD 再推送
                Thread.sleep(250);
                // 通知观看端新参数（推给所有在线客户端，让它们重建解码器），
                // 并立刻补一个关键帧
                server.setCodecConfig(encoder.getSps(), encoder.getPps());
                server.pushCodecConfigToAll();
                encoder.requestKeyFrame();
                Log.i(TAG, "已推送新 SPS/PPS 并请求关键帧");
            }
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "切换分辨率失败", t);
            return false;
        }
    }

    /** 启动编码器与摄像头（不动 UDP 服务端）。 */
    private boolean startEncoderPipeline() {
        try {
            encoder = new HardwareH264Encoder(width, height, fps, bitrate,
                    (data, offset, size, isKeyFrame, ptsUs) -> {
                        if (!running) return;
                        try {
                            byte[] frame = new byte[size];
                            data.position(offset);
                            data.get(frame, 0, size);

                            // 录像：把同一份码流写入 MP4，零额外编码开销
                            if (recorder != null) {
                                try {
                                    byte[] sps = encoder.getSps();
                                    byte[] pps = encoder.getPps();
                                    if (sps != null && pps != null) {
                                        recorder.setVideoConfig(sps, pps);
                                        recorder.setVideoSize(
                                                encoder.getWidth(), encoder.getHeight());
                                    }
                                    recorder.writeVideo(frame, isKeyFrame, ptsUs);
                                } catch (Throwable ignored) {}
                            }

                            // 首帧到达时把 SPS/PPS 登记给服务端，供新客户端补发
                            if (server != null && encoder != null) {
                                byte[] sps = encoder.getSps();
                                byte[] pps = encoder.getPps();
                                if (sps != null || pps != null) {
                                    server.setCodecConfig(sps, pps);
                                }
                            }

                            server.sendVideoFrame(frame, ptsUs);
                            framesSent++;
                            long now = System.currentTimeMillis();
                            if (now - lastLogAt > 5000) {
                                lastLogAt = now;
                                Log.i(TAG, "已发送 " + framesSent + " 帧，在线客户端 "
                                        + server.getClientCount());
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "发送帧失败", t);
                        }
                    });
            encoder.start();

        camera = new Camera2SurfaceSource(ctx, encoder);

        // 时间戳叠加：四角纹理坐标可调，避免 HAL 方向问题
        try {
            overlay = new com.oldphonecam.sender.rtc.QuadOverlay(width, height);
            if (overlay.start(encoder.getInputSurface())) {
                camera.setOverlay(overlay);
                Log.i(TAG, "时间戳叠加已接入");
            } else {
                Log.w(TAG, "叠加启动失败");
                overlay = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "叠加异常", t);
            overlay = null;
        }

        camera.start(width, height);

            // 音频：与视频共用同一条 UDP 通道
            if (audio == null) {
                audio = new AudioCapture((data, ptsUs, isConfig) -> {
                    try {
                        server.sendAudioFrame(data, ptsUs, isConfig);
                    } catch (Throwable ignored) {}
                    // 音频也写进录像
                    if (recorder != null) {
                        try {
                            if (isConfig) recorder.setAudioConfig(data);
                            else recorder.writeAudio(data, ptsUs, false);
                        } catch (Throwable ignored) {}
                    }
                });
                if (!audio.start()) {
                    Log.w(TAG, "音频启动失败，仅发送视频");
                    audio = null;
                }
            }

            running = true;
            Log.i(TAG, "高清链路已启动 " + width + "x" + height + "@" + fps
                    + " " + bitrate + "bps, 端口 " + server.getPort());
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "startEncoderPipeline 失败", t);
            return false;
        }
    }

    public long getFramesSent() { return framesSent; }

    /** 请求立即产生关键帧（观看端丢包恢复用）。 */
    public void requestKeyFrame() {
        try { if (encoder != null) encoder.requestKeyFrame(); } catch (Throwable ignored) {}
    }

    /**
     * 调整曝光补偿（解决逆光画面偏黑）。
     * @param ev 以 0.5EV 为单位，范围 -8..8（即 -4.0 ~ +4.0 EV）
     */
    public void setExposure(int ev) {
        try {
            if (camera != null) camera.setExposureCompensation(ev);
        } catch (Throwable t) {
            Log.w(TAG, "设置曝光失败", t);
        }
    }

    public int getExposure() {
        try { return camera == null ? 0 : camera.getExposureCompensation(); }
        catch (Throwable t) { return 0; }
    }

    /** 设置录像器（可为 null 表示不录像）。 */
    public void setRecorder(com.oldphonecam.sender.record.SegmentedRecorder r) {
        this.recorder = r;
        Log.i(TAG, "录像器已" + (r == null ? "移除" : "接入"));
    }

    public com.oldphonecam.sender.record.SegmentedRecorder getRecorder() {
        return recorder;
    }

    /**
     * 自适应码率控制。
     *
     * 2.4GHz WiFi 下的核心矛盾：
     *   码率高 → 画质好，但丢包→重传→帧残缺→马赛克
     *   码率低 → 不丢包，但画面糊
     *
     * 策略：从 3Mbps 起步，根据观看端反馈的丢包率动态调整。
     * 宁可画质略降，也要保证画面完整无花屏。
     */
    private int currentBitrateBps = DEFAULT_BITRATE_720P;
    private int stableTicks = 0;
    private int lossTicks = 0;

    /** 观看端报告丢包时调用。 */
    public void onNetworkCongestion(int lostPackets) {
        if (encoder == null) return;
        if (!adaptiveEnabled) return;
        lossTicks++;
        stableTicks = 0;
        if (lossTicks >= 3) {
            // 连续 3 个周期都在丢包 → 降码率 20%
            int next = (int) (currentBitrateBps * 0.8);
            if (next < MIN_BITRATE_720P) next = MIN_BITRATE_720P;
            if (fixedBitrate) {
                // 固定码率模式：不降码率，宁可马赛克也不变画质档位
                Log.i(TAG, "固定码率模式，忽略拥塞降码率");
            } else if (next < currentBitrateBps) {
                currentBitrateBps = next;
                encoder.setBitrate(next);
                Log.w(TAG, "网络拥塞，降码率至 " + next + "bps");
            }
            lossTicks = 0;
        }
    }

    /** 观看端报告网络顺畅时调用。 */
    public void onNetworkGood() {
        if (encoder == null) return;
        if (!adaptiveEnabled) return;
        lossTicks = 0;
        stableTicks++;
        if (stableTicks >= 10) {
            // 稳定 10 个周期后试着升回 10%
            int next = (int) (currentBitrateBps * 1.1);
            if (next > DEFAULT_BITRATE_720P) next = DEFAULT_BITRATE_720P;
            if (next > currentBitrateBps) {
                currentBitrateBps = next;
                encoder.setBitrate(next);
                Log.i(TAG, "网络良好，升码率至 " + next + "bps");
            }
            stableTicks = 0;
        }
    }

    public int getCurrentBitrate() { return currentBitrateBps; }

    public void stop() {
        running = false;
        try { if (overlay != null) overlay.stop(); } catch (Throwable ignored) {}
        overlay = null;
        try { if (recorder != null) recorder.release(); } catch (Throwable ignored) {}
        try { if (audio != null) audio.stop(); } catch (Throwable ignored) {}
        audio = null;
        try { if (camera != null) camera.stop(); } catch (Throwable ignored) {}
        camera = null;
        try { if (encoder != null) encoder.stop(); } catch (Throwable ignored) {}
        encoder = null;
        try { if (server != null) server.stop(); } catch (Throwable ignored) {}
        Log.i(TAG, "高清链路已停止，共发送 " + framesSent + " 帧");
    }
}
