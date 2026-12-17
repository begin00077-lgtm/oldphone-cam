package com.oldphonecam.sender;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ImageReader;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 采集核心服务。
 *
 * 第一版职责（先跑通"能长时间稳定采集并硬编码"）：
 *  - Camera2 采集 -> Surface 直通 MediaCodec 硬编码 H.264（1080p/720p 可调）
 *  - AudioRecord -> MediaCodec 硬编码 AAC（48k/单声道）
 *  - 前台服务 + WakeLock，保证熄屏、后台不被杀
 *  - 编码输出统一交给 FrameSink，后续 WebRTC 推流接在这里
 *
 * 编码器全链路使用 Surface 输入，避免 CPU 拷贝，老机器功耗和延迟都最优。
 */
public class MonitorService extends Service {

    public static final String ACTION_START = "com.oldphonecam.sender.START";
    public static final String ACTION_STOP = "com.oldphonecam.sender.STOP";
    /** 启动 WebRTC 推流（在采集已就绪的前提下追加） */
    public static final String ACTION_START_RTC = "com.oldphonecam.sender.START_RTC";
    /** 附加参数：是否带音频（双向对讲需要） */
    public static final String EXTRA_AUDIO = "audio";

    /** 供 UI 读取的运行时状态 */
    public static volatile String rtcState = "未启动";
    public static volatile String pairToken = null;
    public static volatile String localIp = null;

    private com.oldphonecam.sender.rtc.WebRtcSender rtc;
    private com.oldphonecam.sender.rtc.SignalingServer signaling;
    private com.oldphonecam.sender.rtp.HighDefVideoPipeline hdVideo;
    private com.oldphonecam.sender.record.SegmentedRecorder recorder;
    private com.oldphonecam.sender.account.AccountManager accounts;

    /** 录像分段时长（分钟），从偏好读取 */
    private int recordSegmentMinutes = 10;
    /** 是否启用录像 */
    private boolean recordEnabled = true;
    private final java.util.ArrayList<String> pendingLocalIce = new java.util.ArrayList<>();
    private volatile String pendingOffer = null;
    private boolean rtcWithAudio = true;
    private static final String TAG = "MonitorService";
    private static final int NOTIF_ID = 4101;

    public static volatile boolean isRunning = false;

    /** 视频编码输出回调，后续推流层实现它。 */
    public interface FrameSink {
        void onVideo(ByteBuffer data, MediaCodec.BufferInfo info);
        void onAudio(ByteBuffer data, MediaCodec.BufferInfo info);
        void onError(String where, Throwable e);
    }

    /** 默认掉帧兜底：外部没有接 sink 时，只在本地计数，不做网络发送。 */
    private static final FrameSink DISCARD_SINK = new FrameSink() {
        final AtomicLong videoFrames = new AtomicLong();
        final AtomicLong audioFrames = new AtomicLong();
        long lastLog;

        @Override public void onVideo(ByteBuffer data, MediaCodec.BufferInfo info) {
            long n = videoFrames.incrementAndGet();
            long now = System.currentTimeMillis();
            if (now - lastLog > 5000) {
                lastLog = now;
                Log.i(TAG, "video frames=" + n + " audio=" + audioFrames.get()
                        + " size=" + info.size + " flags=" + info.flags);
            }
        }

        @Override public void onAudio(ByteBuffer data, MediaCodec.BufferInfo info) {
            audioFrames.incrementAndGet();
        }

        @Override public void onError(String where, Throwable e) {
            Log.e(TAG, "sink error @" + where, e);
        }
    };

    private static FrameSink sink = DISCARD_SINK;

    public static void setSink(FrameSink s) {
        sink = s == null ? DISCARD_SINK : s;
    }

    // ---- 运行态
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private MediaCodec videoEncoder;
    private Surface inputSurface;
    private MediaCodec audioEncoder;
    private AudioRecord audioRecord;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean stopping;

    private int videoWidth = 1280;
    private int videoHeight = 720;
    private int videoFps = 25;
    private int videoBitrate = 2_000_000;
    private String cameraId = null;   // null = 自动选后置

    /**
     * 华为 hi3660 (Kirin 960) 的相机 HAL 缺陷开关。
     * false = 不下发 AE_TARGET_FPS_RANGE（默认，实测必须关，否则 HwCamCfgSvr 段错误）
     */
    private static volatile boolean FORCE_FPS_RANGE = false;

    /** 复刻官方相机的双流拓扑：编码流 + YUV 预览流。 */
    private static volatile boolean DUAL_STREAM = true;
    private boolean triedSingleStream = false;
    private ImageReader previewReader;
    private Surface previewSurface;

    private void ensurePreviewSurface() {
        if (previewSurface != null) return;
        // 预览尺寸取官方相机的惯例，并保证不超过 HAL 支持范围
        int pw = Math.min(videoWidth, 1280);
        int ph = Math.min(videoHeight, 720);
        previewReader = ImageReader.newInstance(pw, ph,
                android.graphics.ImageFormat.YUV_420_888, 2);
        previewReader.setOnImageAvailableListener(reader -> {
            // 只做"有人消费"用，立刻释放，绝不阻塞
            android.media.Image img = null;
            try {
                img = reader.acquireLatestImage();
            } catch (Throwable ignored) {
            } finally {
                if (img != null) img.close();
            }
        }, handler);
        previewSurface = previewReader.getSurface();
        Log.i(TAG, "预览流已创建 " + pw + "x" + ph);
    }

    private void releasePreviewSurface() {
        if (previewReader != null) {
            try { previewReader.close(); } catch (Throwable ignored) {}
        }
        previewReader = null;
        previewSurface = null;
    }

    /** 下发重复请求。 */
    private void submitRepeating(CameraCaptureSession s) {
        try {
            CaptureRequest.Builder b =
                    camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(inputSurface);
            if (previewSurface != null) {
                b.addTarget(previewSurface);
            }
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            // ⚠️ 不要在华为 hi3660 上下发 AE_TARGET_FPS_RANGE：
            // HwCamCfgSvr 会 DataTable 写入错ID(22) 后 SIGSEGV。
            if (FORCE_FPS_RANGE) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                        new Range<>(videoFps, videoFps));
            }
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            b.set(CaptureRequest.CONTROL_AE_MODE,
                    CameraMetadata.CONTROL_AE_MODE_ON);
            s.setRepeatingRequest(b.build(), null, handler);
            Log.i(TAG, "采集会话已就绪 " + videoWidth + "x" + videoHeight
                    + (previewSurface != null ? " (双流)" : " (单流)"));
        } catch (Throwable t) {
            Log.e(TAG, "下发重复请求失败", t);
            sink.onError("repeating", t);
            stopSelfSafe();
        }
    }

    /** 由实验脚本通过 system property 覆盖，便于真机对比验证。 */
    private static boolean readForceFpsFlag() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            return "1".equals(get.invoke(null, "oldphonecam.force_fps_range", "0"));
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        // 账号系统
        accounts = new com.oldphonecam.sender.account.AccountManager(this);
        // 读取偏好
        android.content.SharedPreferences sp =
                getSharedPreferences("sender_prefs", MODE_PRIVATE);
        recordSegmentMinutes = sp.getInt("seg_min", 10);
        recordEnabled = sp.getBoolean("rec_on", true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelfSafe();
            return START_NOT_STICKY;
        }
        if (ACTION_START_RTC.equals(action)) {
            if (intent != null) rtcWithAudio = intent.getBooleanExtra(EXTRA_AUDIO, true);
            // 服务可能是被系统重启后带着 START_RTC 进来的，此时 handler/thread 还没建。
            // 先把基础管线拉起来（会创建 handler），再在 handler 上启动推流。
            if (handler == null) {
                ensureWorker();
            }
            if (!isRunning) {
                startForeground(NOTIF_ID, buildNotification("监控运行中"));
                isRunning = true;
                stopping = false;
                FORCE_FPS_RANGE = readForceFpsFlag();
                acquireWakeLock();
            }
            boolean wantRtc = true;
            if (handler != null) {
                handler.post(this::startRtc);
            } else {
                wantRtc = false;
            }
            return START_STICKY;
        }
        if (isRunning) return START_STICKY;

        startForeground(NOTIF_ID, buildNotification("监控运行中"));
        isRunning = true;
        stopping = false;
        FORCE_FPS_RANGE = readForceFpsFlag();

        ensureWorker();

        acquireWakeLock();
        handler.post(this::startAll);
        return START_STICKY;
    }

    // ---------------------------------------------------------------- 启动链路

    // ================================================================ WebRTC 推流

    /** 确保工作线程与 handler 已就绪（服务可能被系统重启后直接以 START_RTC 进入）。 */
    private void ensureWorker() {
        if (handler != null) return;
        thread = new HandlerThread("cam-worker");
        thread.start();
        handler = new Handler(thread.getLooper());
        Log.i(TAG, "工作线程已建立");
    }

    /**
     * 启动 WebRTC 推流 + 内置信令服务。
     *
     * 之所以只用 WebRTC 自带的 Camera2 采集器（而不是我们自己的编码器）：
     * 自研编码器跑的是「原始 H.264 码流」，要注入 WebRTC 需要 RTP 打包、
     * SPS/PPS 处理、时间戳映射，第一版先保证端到端能通，再优化。
     * 注意：WebRTC 自带采集器走的是标准 Camera2，不会触发华为 HAL 双流问题。
     */
    private void startRtc() {
        if (rtc != null) {
            Log.i(TAG, "推流已在运行，忽略重复启动");
            return;
        }
        try {
            rtcState = "初始化 WebRTC…";
            stopEncoderPipeline();

            // 实测（编码性能基准测试，2026-12-15）：
            //   Surface 直通硬编码 720p：29.9fps，温度稳定 33°C
            //   WebRTC 缩放重编码 720p：2fps，温度 52°C
            // 因此改用「硬编码直通 + 码流注入」链路，取 720p。
            int[] res = com.oldphonecam.sender.rtp.HighDefVideoPipeline
                    .readResolutionOverride(new int[]{1280, 720});
            final int rtcW = res[0], rtcH = res[1];

            rtc = new com.oldphonecam.sender.rtc.WebRtcSender(
                    new com.oldphonecam.sender.rtc.WebRtcSender.Listener() {
                @Override public void onLocalSdp(org.webrtc.SessionDescription sdp) {
                    pendingOffer = "{\"type\":\"offer\",\"sdp\":\""
                            + com.oldphonecam.sender.rtc.SignalingServer.esc(
                                    sdp.description) + "\"}";
                    rtcState = "等待观看端连接";
                }

                @Override public void onLocalIce(org.webrtc.IceCandidate c) {
                    synchronized (pendingLocalIce) {
                        pendingLocalIce.add("{\"sdpMid\":\""
                                + com.oldphonecam.sender.rtc.SignalingServer.esc(c.sdpMid)
                                + "\",\"sdpMLineIndex\":" + c.sdpMLineIndex
                                + ",\"candidate\":\""
                                + com.oldphonecam.sender.rtc.SignalingServer.esc(c.sdp)
                                + "\"}");
                    }
                }

                @Override public void onIceState(org.webrtc.PeerConnection.IceConnectionState s) {
                    rtcState = "ICE " + s;
                }

                @Override public void onConnected() {
                    rtcState = "已连接（推流中）";
                    Log.i(TAG, "WebRTC 已连通");
                    // 注意：这里不要强行改 scaleResolutionDownBy=1.0，
                    // 会让 WebRTC 用 960x540（非标准档）→ 华为 H264 硬编掉到 2fps。
                    // 分辨率锁定由 WebRtcSender.lockStandardResolution 负责。
                    // 连通后周期性打印出站统计，确认画面是否真的在发
                    handler.postDelayed(new Runnable() {
                        int n = 0;
                        @Override public void run() {
                            if (rtc == null || stopping || n++ > 30) return;
                            try { rtc.dumpOutboundStats(); } catch (Throwable ignored) {}
                            handler.postDelayed(this, 3000);
                        }
                    }, 2000);
                }

                @Override public void onDisconnected(String reason) {
                    rtcState = "连接断开: " + reason;
                    Log.w(TAG, "WebRTC 断开: " + reason);
                }

                @Override public void onStats(String stats) {
                    Log.i(TAG, "stats: " + stats);
                }
            });

            // 顺序很重要：
            //   1) 先起 RTP 视频服务（需要配对令牌，先生成）
            //   2) 再建「摄像头 -> 硬编码 720p -> 加密 RTP」高清链路
            //   3) WebRTC 只保留音频通道（对讲），完全不碰视频

            // 先生成配对令牌
            // 令牌持久化：只在首次生成，之后固定不变，
            // 否则监控端重启后观看端存的旧令牌会失效（表现为有声音没画面）
            android.content.SharedPreferences tsp =
                    getSharedPreferences("sender_prefs", MODE_PRIVATE);
            String saved = tsp.getString("pair_token", null);
            if (saved == null || saved.length() != 32) {
                byte[] rnd = new byte[16];
                new java.security.SecureRandom().nextBytes(rnd);
                StringBuilder hex = new StringBuilder();
                for (byte b : rnd) hex.append(String.format("%02x", b));
                saved = hex.toString();
                tsp.edit().putString("pair_token", saved).apply();
                Log.i(TAG, "已生成新的配对令牌并持久化");
            } else {
                Log.i(TAG, "复用已保存的配对令牌");
            }
            pairToken = saved;
            localIp = resolveLocalIp();

            // 恢复固定码率设置
            boolean fixedBr = getSharedPreferences("sender_prefs", MODE_PRIVATE)
                    .getBoolean("fixed_bitrate", false);
            com.oldphonecam.sender.rtp.HighDefVideoPipeline.setFixedBitrate(fixedBr);
            Log.i(TAG, "固定码率模式: " + (fixedBr ? "开" : "关"));

            // 高清视频链路（绕开 WebRTC）
            com.oldphonecam.sender.rtp.SecureUdpVideoServer udpServer =
                    new com.oldphonecam.sender.rtp.SecureUdpVideoServer(
                            com.oldphonecam.sender.rtp.HighDefVideoPipeline.VIDEO_PORT,
                            pairToken);
            hdVideo = new com.oldphonecam.sender.rtp.HighDefVideoPipeline(
                    this, rtcW, rtcH, videoFps,
                    com.oldphonecam.sender.rtp.HighDefVideoPipeline.readBitrateOverride(
                            com.oldphonecam.sender.rtp.HighDefVideoPipeline.DEFAULT_BITRATE_720P),
                    udpServer);
            com.oldphonecam.sender.rtp.HighDefVideoPipeline.setAdaptiveEnabled(
                    com.oldphonecam.sender.rtp.HighDefVideoPipeline.readAdaptiveOverride(true));

            // 录像器：存到应用外部私有目录，应用卸载随之清理
            java.io.File recRoot = getExternalFilesDir(null);
            if (recRoot == null) recRoot = getFilesDir();
            recorder = new com.oldphonecam.sender.record.SegmentedRecorder(
                    recRoot, recordSegmentMinutes);
            recorder.setEnabled(recordEnabled);
            hdVideo.setRecorder(recorder);
            Log.i(TAG, "录像 " + (recordEnabled ? "开启" : "关闭")
                    + "，分段 " + recordSegmentMinutes + " 分钟，目录 "
                    + recRoot.getAbsolutePath());
            if (!hdVideo.start()) {
                rtcState = "高清视频链路启动失败";
                hdVideo = null;
                rtc.close(); rtc = null;
                return;
            }

            rtc.init(this);
            rtc.createPeerConnection(this, rtcWithAudio);

            // 令牌持久化到文件，便于 adb / 界面随时读取（不依赖会滚动的 logcat）
            try {
                java.io.File f = new java.io.File(getFilesDir(), "pairing.txt");
                String content = "ip=" + localIp + "\n"
                        + "token=" + pairToken + "\n"
                        + "url=http://" + localIp + ":" + com.oldphonecam.sender.rtc.SignalingServer.PORT + "\n"
                        + "videoPort=" + com.oldphonecam.sender.rtp.HighDefVideoPipeline.VIDEO_PORT + "\n"
                        + "resolution=" + rtcW + "x" + rtcH + "\n";
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                fo.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fo.close();
                // 同时放到外部可读位置，方便 adb pull
                java.io.File ext = new java.io.File(getExternalFilesDir(null), "pairing.txt");
                if (ext.getParentFile() != null && !ext.getParentFile().exists()) {
                    ext.getParentFile().mkdirs();
                }
                java.io.FileOutputStream fo2 = new java.io.FileOutputStream(ext);
                fo2.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fo2.close();
            } catch (Throwable t) {
                Log.w(TAG, "写配对信息失败", t);
            }

            startSignaling();
            rtc.createOffer();
            rtcState = "已启动，等待连接";
            Log.i(TAG, "WebRTC 推流已启动 ip=" + localIp + " token=" + pairToken);
        } catch (Throwable t) {
            Log.e(TAG, "启动 WebRTC 失败", t);
            rtcState = "启动失败: " + t;
            if (rtc != null) { rtc.close(); rtc = null; }
        }
    }

    private void startSignaling() {
        signaling = new com.oldphonecam.sender.rtc.SignalingServer(
                new com.oldphonecam.sender.rtc.SignalingServer.Handler() {
            @Override public String onGetOffer() {
                if (pendingOffer == null) {
                    // offer 还没生成，等最多 3 秒
                    for (int i = 0; i < 30 && pendingOffer == null; i++) {
                        try { Thread.sleep(100); } catch (Throwable ignored) {}
                    }
                }
                return pendingOffer != null ? pendingOffer : "{\"error\":\"offer not ready\"}";
            }

            @Override public String onAnswer(String body) {
                String sdp = com.oldphonecam.sender.rtc.SignalingServer.field(body, "sdp");
                if (sdp == null) return "{\"error\":\"no sdp\"}";
                rtc.setRemoteAnswer(new org.webrtc.SessionDescription(
                        org.webrtc.SessionDescription.Type.ANSWER, sdp));
                return "{\"ok\":true}";
            }

            @Override public String onLocalIce() {
                StringBuilder sb = new StringBuilder("{\"candidates\":[");
                synchronized (pendingLocalIce) {
                    for (int i = 0; i < pendingLocalIce.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append(pendingLocalIce.get(i));
                    }
                    pendingLocalIce.clear();
                }
                sb.append("]}");
                return sb.toString();
            }

            @Override public String onRemoteIce(String body) {
                String cand = com.oldphonecam.sender.rtc.SignalingServer.field(body, "candidate");
                String mid = com.oldphonecam.sender.rtc.SignalingServer.field(body, "sdpMid");
                int idx = com.oldphonecam.sender.rtc.SignalingServer.intField(body, "sdpMLineIndex", 0);
                if (cand != null) {
                    rtc.addRemoteIce(new org.webrtc.IceCandidate(mid, idx, cand));
                }
                return "{\"ok\":true}";
            }

            @Override public String onViewerHtml() {
                // 直接从 assets 读取观看页，避免跨域与混合内容问题
                try (java.io.InputStream in = getAssets().open("viewer.html")) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    return bo.toString("UTF-8");
                } catch (Throwable t) {
                    Log.e(TAG, "读取观看页失败", t);
                    return "<h1>观看页加载失败</h1><pre>" + t + "</pre>";
                }
            }

            @Override public String onKeyFrameRequest() {
                // 观看端检测到丢包，立刻补一个 I 帧让画面恢复
                try {
                    if (hdVideo != null) hdVideo.requestKeyFrame();
                } catch (Throwable t) {
                    Log.w(TAG, "请求关键帧失败", t);
                }
                return "{\"ok\":true}";
            }

            @Override public String onCongestion(int lost) {
                try { if (hdVideo != null) hdVideo.onNetworkCongestion(lost); }
                catch (Throwable ignored) {}
                return "{\"ok\":true}";
            }

            @Override public String onNetworkOk() {
                try { if (hdVideo != null) hdVideo.onNetworkGood(); }
                catch (Throwable ignored) {}
                return "{\"ok\":true}";
            }

            @Override public String onQualityChange(int w, int h, int br) {
                // 观看端要求切换画质：重建视频管线（分辨率变化必须重建编码器）
                if (w < 320 || w > 3840 || h < 240 || h > 2160
                        || br < 300_000 || br > 30_000_000) {
                    return "{\"ok\":false,\"error\":\"invalid params\"}";
                }
                Log.i(TAG, "画质切换请求: " + w + "x" + h + " @" + br + "bps");
                // 立刻返回，切换在后台进行（切换要 1-2 秒，不能让 HTTP 请求阻塞）
                new Thread(() -> restartHdVideo(w, h, br), "quality-switch").start();
                return "{\"ok\":true}";
            }

            @Override public String onExposure(int ev) {
                // 逆光提亮：调整 AE 曝光补偿，范围 -8..8（0.5EV 步进）
                if (ev < -8 || ev > 8) return "{\"ok\":false,\"error\":\"range -8..8\"}";
                try {
                    if (hdVideo != null) hdVideo.setExposure(ev);
                } catch (Throwable t) {
                    Log.w(TAG, "设置曝光失败", t);
                }
                return "{\"ok\":true,\"ev\":" + ev + "}";
            }

            @Override public String onLogin(String body) {
                String user = com.oldphonecam.sender.rtc.SignalingServer.field(body, "user");
                String pass = com.oldphonecam.sender.rtc.SignalingServer.field(body, "pass");
                if (user == null || pass == null) {
                    return "{\"ok\":false,\"error\":\"missing fields\"}";
                }
                String session = accounts.login(user, pass);
                if (session == null) {
                    String err = accounts.getLastError();
                    Log.w(TAG, "登录失败 " + user + ": " + err);
                    return "{\"ok\":false,\"error\":\""
                            + com.oldphonecam.sender.rtc.SignalingServer.esc(
                                err == null ? "登录失败" : err) + "\"}";
                }
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.get(user);
                return "{\"ok\":true,\"session\":\"" + session + "\""
                        + ",\"live\":" + (a.canViewLive ? "true" : "false")
                        + ",\"record\":" + (a.canViewRecord ? "true" : "false")
                        + ",\"admin\":" + (a.admin ? "true" : "false")
                        + ",\"online\":" + accounts.onlineCount() + "}";
            }

            @Override public String onChangePassword(String body) {
                String user = com.oldphonecam.sender.rtc.SignalingServer.field(body, "user");
                String oldPass = com.oldphonecam.sender.rtc.SignalingServer.field(body, "old");
                String newPass = com.oldphonecam.sender.rtc.SignalingServer.field(body, "new");
                if (user == null || oldPass == null || newPass == null) {
                    return "{\"ok\":false,\"error\":\"参数不完整\"}";
                }
                // 用旧密码验证身份
                if (accounts.login(user, oldPass) == null) {
                    return "{\"ok\":false,\"error\":\"原密码错误\"}";
                }
                String err = accounts.changePassword(user, newPass);
                if (err != null) {
                    return "{\"ok\":false,\"error\":\""
                            + com.oldphonecam.sender.rtc.SignalingServer.esc(err) + "\"}";
                }
                Log.i(TAG, "账号 " + user + " 密码已修改");
                return "{\"ok\":true}";
            }

            @Override public String onPair(String session) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null || !a.canViewLive) {
                    return "{\"ok\":false,\"error\":\"unauthorized\"}";
                }
                return "{\"ok\":true,\"token\":\"" + pairToken
                        + "\",\"videoPort\":8081}";
            }

            @Override public String onRecordDelete(String session, String name) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null) {
                    return "{\"ok\":false,\"error\":\"unauthorized\"}";
                }
                if (name == null || name.contains("/") || name.contains("..")) {
                    return "{\"ok\":false,\"error\":\"bad name\"}";
                }
                if (recorder == null) return "{\"ok\":false,\"error\":\"no recorder\"}";
                for (java.io.File f : recorder.listRecordings()) {
                    if (f.getName().equals(name)) {
                        boolean del = f.delete();
                        Log.i(TAG, "删除录像 " + name + " -> " + del);
                        return del ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"delete failed\"}";
                    }
                }
                return "{\"ok\":false,\"error\":\"not found\"}";
            }

            @Override public String onBitrateMode(String session, boolean fixed) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null) {
                    return "{\"ok\":false,\"error\":\"unauthorized\"}";
                }
                com.oldphonecam.sender.rtp.HighDefVideoPipeline.setFixedBitrate(fixed);
                getSharedPreferences("sender_prefs", MODE_PRIVATE)
                        .edit().putBoolean("fixed_bitrate", fixed).apply();
                Log.i(TAG, "固定码率模式: " + (fixed ? "开" : "关"));
                return "{\"ok\":true,\"fixed\":" + fixed + "}";
            }

            @Override public String onRecordList(String session) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null || !a.canViewRecord) {
                    return "{\"ok\":false,\"error\":\"unauthorized\"}";
                }
                if (recorder == null) return "{\"ok\":true,\"files\":[]}";
                StringBuilder sb = new StringBuilder("{\"ok\":true,\"files\":[");
                java.util.List<java.io.File> files = recorder.listRecordings();
                for (int i = 0; i < files.size(); i++) {
                    java.io.File f = files.get(i);
                    if (i > 0) sb.append(',');
                    sb.append("{\"name\":\"").append(
                            com.oldphonecam.sender.rtc.SignalingServer.esc(f.getName()))
                      .append("\",\"size\":").append(f.length())
                      .append(",\"time\":").append(f.lastModified()).append('}');
                }
                sb.append("]}");
                return sb.toString();
            }

            @Override public java.io.File onRecordFile(String session, String name) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null || !a.canViewRecord) return null;
                if (name == null || name.contains("/") || name.contains("..")) return null;
                if (recorder == null) return null;
                for (java.io.File f : recorder.listRecordings()) {
                    if (f.getName().equals(name)) return f;
                }
                return null;
            }

            @Override public String onRecordSettings(String session, String body) {
                com.oldphonecam.sender.account.AccountManager.Account a =
                        accounts.validateToken(session);
                if (a == null || !a.admin) {
                    return "{\"ok\":false,\"error\":\"需要管理员权限\"}";
                }
                int seg = com.oldphonecam.sender.rtc.SignalingServer.intField(body, "seg", 0);
                if (seg > 0) {
                    // 只接受 5/10/20/30/60
                    if (seg != 5 && seg != 10 && seg != 20 && seg != 30 && seg != 60) {
                        return "{\"ok\":false,\"error\":\"只支持 5/10/20/30/60\"}";
                    }
                    recordSegmentMinutes = seg;
                    getSharedPreferences("sender_prefs", MODE_PRIVATE)
                            .edit().putInt("seg_min", seg).apply();
                    // 直接改分段时长，不重建录像器（重建会打断正在写的文件）
                    if (recorder != null) recorder.setSegmentMinutes(seg);
                    Log.i(TAG, "录像分段已改为 " + seg + " 分钟");
                }
                String on = com.oldphonecam.sender.rtc.SignalingServer.field(body, "on");
                if (on != null) {
                    boolean enable = "1".equals(on) || "true".equals(on);
                    recordEnabled = enable;
                    if (recorder != null) recorder.setEnabled(enable);
                    getSharedPreferences("sender_prefs", MODE_PRIVATE)
                            .edit().putBoolean("rec_on", enable).apply();
                }
                return "{\"ok\":true,\"seg\":" + recordSegmentMinutes
                        + ",\"on\":" + recordEnabled + "}";
            }
        }, pairToken);
        signaling.start();

        // 局域网自动发现：每秒广播自己的 IP，观看端据此自动连接
        try {
            if (broadcaster == null) {
                broadcaster = new com.oldphonecam.sender.discovery.LanBroadcaster(
                        this, "旧手机监控", 8080);
                broadcaster.start();
            }
        } catch (Throwable t) {
            Log.w(TAG, "启动局域网广播失败", t);
        }
    }

    private com.oldphonecam.sender.discovery.LanBroadcaster broadcaster;

    /** 拿到本机 wlan0 的 IPv4，用于界面上显示连接地址。 */
    private String resolveLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (!name.startsWith("wlan") && !name.startsWith("eth")) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "取本机 IP 失败", t);
        }
        return "127.0.0.1";
    }

    /** 关闭自研采集管线，避免与 WebRTC 采集器抢摄像头。 */
    private void stopEncoderPipeline() {
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Throwable ignored) {}
        camera = null;
        releasePreviewSurface();
        try { if (videoEncoder != null) { videoEncoder.stop(); videoEncoder.release(); } }
        catch (Throwable ignored) {}
        videoEncoder = null;
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
        }
    }

    private void stopRtc() {
        try { if (signaling != null) signaling.stop(); } catch (Throwable ignored) {}
        signaling = null;
        try { if (rtc != null) rtc.close(); } catch (Throwable ignored) {}
        rtc = null;
        rtcState = "已停止";
        pairToken = null;
    }

    /**
     * 按观看端要求重建视频管线（切换分辨率/码率）。
     *
     * 分辨率变化必须重建 MediaCodec + 摄像头会话，
     * 因为 MediaFormat 在 configure 后不可变。
     * 整个过程约 1-2 秒，期间观看端会短暂黑屏，
     * 之后新参数生效并补发关键帧。
     */
    private void restartHdVideo(int w, int h, int bitrate) {
        try {
            Log.i(TAG, "切换画质 " + w + "x" + h + " @" + bitrate);
            if (hdVideo == null) {
                Log.w(TAG, "视频管线未启动，忽略切换");
                return;
            }
            // 关键：只重建编码器与摄像头，
            // UDP 服务端和客户端连接保持不变，否则观看端会掉线卡死
            if (hdVideo.switchResolution(w, h, bitrate)) {
                Log.i(TAG, "画质已切换为 " + w + "x" + h + " @" + bitrate);
            } else {
                Log.e(TAG, "画质切换失败");
            }
        } catch (Throwable t) {
            Log.e(TAG, "restartHdVideo 异常", t);
        }
    }

    private void startAll() {
        try {
            pickCamera();
            openVideoEncoder();
            startAudio();
            openCamera();
        } catch (Throwable t) {
            Log.e(TAG, "启动失败", t);
            sink.onError("startAll", t);
            stopSelfSafe();
        }
    }

    private void pickCamera() throws CameraAccessException {
        if (cameraId != null) return;
        CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                cameraId = id;
                break;
            }
        }
        if (cameraId == null && cm.getCameraIdList().length > 0) {
            cameraId = cm.getCameraIdList()[0];
        }
        if (cameraId == null) throw new IllegalStateException("没有可用摄像头");
        Log.i(TAG, "选定摄像头 " + cameraId);
    }

    private void openVideoEncoder() throws IOException {
        MediaFormat fmt = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, videoFps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        // 低延迟档位：这些键在 API 23+ 存在，SDK 24 可用；老 HAL 不认识会忽略
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);            // 0 = realtime
            fmt.setInteger(MediaFormat.KEY_LATENCY, 0);             // 不缓冲
            try {
                fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);    // 关 B 帧
            } catch (Throwable ignored) {
                // 部分 HAL 拒绝该键
            }
        }
        // 基线档 + 无 B 帧，最大化兼容性
        fmt.setInteger(MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        videoEncoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = videoEncoder.createInputSurface();
        videoEncoder.start();

        Thread vt = new Thread(() -> drainEncoder(videoEncoder, true), "video-drain");
        vt.setPriority(Thread.NORM_PRIORITY + 1);
        vt.start();
        Log.i(TAG, "视频编码器已启动 " + videoWidth + "x" + videoHeight
                + "@" + videoFps + " " + videoBitrate + "bps");
    }

    private void startAudio() {
        new Thread(this::audioLoop, "audio-enc").start();
    }

    private void audioLoop() {
        final int rate = 48000;
        final int repeatMs = 60;
        MediaCodec codec = null;
        AudioRecord rec = null;
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            audioEncoder = codec;

            int minBuf = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf < 0) throw new IllegalStateException("AudioRecord 不可用");
            int bufSize = Math.max(minBuf, rate / 1000 * 2 * repeatMs);

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException("缺少录音权限");
            }

            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            audioRecord = rec;
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord 初始化失败");
            }
            rec.startRecording();
            Log.i(TAG, "音频编码器已启动 48k 单声道 AAC");

            byte[] pcm = new byte[bufSize];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!stopping) {
                int inIdx = codec.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer in = codec.getInputBuffer(inIdx);
                    int n = rec.read(pcm, 0, pcm.length);
                    if (n > 0 && in != null) {
                        in.clear();
                        in.put(pcm, 0, n);
                        codec.queueInputBuffer(inIdx, 0, n, System.nanoTime() / 1000, 0);
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, System.nanoTime() / 1000, 0);
                    }
                }
                while (true) {
                    int outIdx = codec.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "audio fmt=" + codec.getOutputFormat());
                        continue;
                    }
                    if (outIdx < 0) continue;
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    if (out != null && info.size > 0) {
                        sink.onAudio(out, info);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "音频链路失败", t);
            sink.onError("audio", t);
        } finally {
            try { if (rec != null) rec.stop(); } catch (Throwable ignored) {}
            try { if (rec != null) rec.release(); } catch (Throwable ignored) {}
            try { codec.stop(); codec.release(); } catch (Throwable ignored) {}
            audioEncoder = null;
        }
    }

    private void openCamera() throws CameraAccessException {
        CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("缺少摄像头权限");
        }

        Size chosen = null;
        StreamConfigurationMap map = cm.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            Size[] sizes = map.getOutputSizes(MediaRecorder.class);
            if (sizes != null) {
                List<Size> list = Arrays.asList(sizes);
                // 优先 1280x720，没有就退到最接近目标面积的
                if (list.contains(new Size(1280, 720))) {
                    chosen = new Size(1280, 720);
                } else {
                    long want = (long) videoWidth * videoHeight;
                    long best = Long.MAX_VALUE;
                    for (Size s : list) {
                        long d = Math.abs((long) s.getWidth() * s.getHeight() - want);
                        if (d < best) { best = d; chosen = s; }
                    }
                }
            }
        }
        if (chosen != null) {
            videoWidth = chosen.getWidth();
            videoHeight = chosen.getHeight();
        }

        // 关键：不能在这个 handler 线程里阻塞等待 onOpened。
        // openCamera 本身运行在 handler 线程上，若在此 await，
        // 回调投递到同一 Looper 永远无法执行 -> 死锁超时。
        // 因此这里改为纯异步回调链：onOpened 里直接开会话。
        cm.openCamera(cameraId, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice dev) {
                camera = dev;
                Log.i(TAG, "摄像头已打开 id=" + cameraId);
                createSessionAsync();
            }

            @Override public void onDisconnected(CameraDevice dev) {
                Log.w(TAG, "摄像头被抢占/断开");
                try { dev.close(); } catch (Throwable ignored) {}
                camera = null;
                // 被别的应用抢占时，稍后自动重开
                if (!stopping) {
                    handler.postDelayed(() -> {
                        if (!stopping && camera == null) {
                            Log.i(TAG, "尝试重新打开摄像头");
                            openCameraQuiet();
                        }
                    }, 3000);
                }
            }

            @Override public void onError(CameraDevice dev, int error) {
                Log.e(TAG, "摄像头打开失败 " + error);
                try { dev.close(); } catch (Throwable ignored) {}
                camera = null;
                sink.onError("camera", new IllegalStateException("open error " + error));
                stopSelfSafe();
            }
        }, handler);
    }

    /** 不抛异常的 openCamera，供断线重连使用。 */
    private void openCameraQuiet() {
        try {
            openCamera();
        } catch (Throwable t) {
            Log.e(TAG, "重开摄像头失败", t);
        }
    }

    /** onOpened 之后建立采集会话。 */
    private void createSessionAsync() {
        if (camera == null || stopping) return;
        Log.i(TAG, "开始建立会话 target=" + videoWidth + "x" + videoHeight
                + " dualStream=" + DUAL_STREAM);
        // 华为 HAL 要求摄像头至少还有一路"非编码器"消费者时才稳定：
        // 官方相机同时开 preview(YUV) + record(Surface)，单开 record 会触发
        // HwCamCfgSvr 段错误。这里复刻官方拓扑。
        List<Surface> targets = new java.util.ArrayList<>();
        targets.add(inputSurface);
        if (DUAL_STREAM) {
            try {
                ensurePreviewSurface();
                if (previewSurface != null) targets.add(previewSurface);
            } catch (Throwable t) {
                Log.w(TAG, "预览流创建失败，回退单流", t);
            }
        }
        try {
        camera.createCaptureSession(
                targets,
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) {
                        session = s;
                        submitRepeating(s);
                    }

                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                        Log.e(TAG, "会话配置失败");
                        // 双流配置失败时自动降级单流重试一次
                        if (DUAL_STREAM && !triedSingleStream) {
                            triedSingleStream = true;
                            Log.w(TAG, "降级为单编码流重试");
                            releasePreviewSurface();
                            createSessionAsync();
                            return;
                        }
                        sink.onError("session", new IllegalStateException("configure failed"));
                        stopSelfSafe();
                    }
                }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession 失败", e);
            sink.onError("createSession", e);
            stopSelfSafe();
        }
    }

    private void drainEncoder(MediaCodec codec, boolean isVideo) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping) {
            try {
                int idx = codec.dequeueOutputBuffer(info, 20_000);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, (isVideo ? "video" : "audio")
                            + " fmt=" + codec.getOutputFormat());
                    continue;
                }
                if (idx < 0) continue;
                ByteBuffer buf = codec.getOutputBuffer(idx);
                if (buf != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    if (isVideo) sink.onVideo(buf, info);
                    else sink.onAudio(buf, info);
                }
                codec.releaseOutputBuffer(idx, false);
            } catch (IllegalStateException e) {
                break; // 已停止
            } catch (Throwable t) {
                sink.onError("drain", t);
                break;
            }
        }
        Log.i(TAG, "drain 线程退出 isVideo=" + isVideo);
    }

    // ---------------------------------------------------------------- 停止

    private void stopSelfSafe() {
        if (stopping) return;
        stopping = true;
        handler.post(this::releaseAll);
    }

    private void releaseAll() {
        stopRtc();
        try { if (hdVideo != null) hdVideo.stop(); } catch (Throwable ignored) {}
        hdVideo = null;
        try { if (audioRecord != null) audioRecord.stop(); } catch (Throwable ignored) {}
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Throwable ignored) {}
        camera = null;
        try { if (videoEncoder != null) { videoEncoder.stop(); videoEncoder.release(); } }
        catch (Throwable ignored) {}
        videoEncoder = null;
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
        }
        isRunning = false;
        releaseWakeLock();
        if (thread != null) thread.quitSafely();
        stopForeground(true);
        stopSelf();
    }

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "oldphonecam:monitor");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }
        wakeLock = null;
    }

    // ---------------------------------------------------------------- 通知

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel("monitor",
                    "监控服务", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, "monitor")
                : new Notification.Builder(this);
        return b.setContentTitle("旧手机监控")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopping = true;
        try { if (broadcaster != null) broadcaster.stop(); } catch (Throwable ignored) {}
        broadcaster = null;
        // 先收尾录像，保证 MP4 的 moov 写入（否则录像是坏文件）
        try {
            if (recorder != null) {
                recorder.release();
                Log.i(TAG, "录像已收尾: " + recorder.getStatusText());
            }
        } catch (Throwable t) {
            Log.w(TAG, "录像收尾失败", t);
        }
        releaseAll();
        super.onDestroy();
        // 被系统杀掉时尝试拉回
        if (isRunning) {
            startService(new Intent(this, MonitorService.class).setAction(ACTION_START));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
