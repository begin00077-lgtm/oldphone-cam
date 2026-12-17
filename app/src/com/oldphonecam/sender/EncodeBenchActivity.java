package com.oldphonecam.sender;

import android.app.Activity;
import android.graphics.Color;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 编码性能验证工具。
 *
 * 目的：回答一个关键问题——
 *   「摄像头 Surface 直通 MediaCodec 硬编码」在 720p 下的真实帧率是多少？
 *
 * 这个数据决定路线 2（H.264 码流注入 WebRTC）是否值得做。
 *
 * 对比维度：
 *   1. 分辨率：640x480 / 1280x720 / 1920x1080
 *   2. 采集尺寸与编码尺寸是否一致（一致 = 零缩放，最省 CPU）
 *   3. 双流 vs 单流（华为 HAL 单流会崩，已验证）
 *
 * 输出：每秒统计编码帧数、码率、CPU 温度，写入文件便于分析。
 */
public class EncodeBenchActivity extends Activity {

    private static final String TAG = "EncodeBench";

    private TextView status;
    private final Handler ui = new Handler(android.os.Looper.getMainLooper());
    private HandlerThread thread;
    private Handler handler;

    private CameraDevice camera;
    private CameraCaptureSession session;
    private MediaCodec encoder;
    private Surface inputSurface;
    private android.media.ImageReader previewReader;
    private Surface previewSurface;

    private final AtomicLong encodedFrames = new AtomicLong();
    private final AtomicLong encodedBytes = new AtomicLong();
    private long lastFrames;
    private long lastBytes;
    private long lastTick;
    private final StringBuilder report = new StringBuilder();

    private volatile boolean running;
    private int testW = 1280, testH = 720;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(buildUi());
    }

    private android.view.View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        status = new TextView(this);
        status.setTextColor(Color.parseColor("#8fdf9b"));
        status.setTextSize(12);
        status.setTypeface(android.graphics.Typeface.MONOSPACE);
        status.setPadding(16, 30, 16, 10);
        root.addView(status);
        write("编码性能验证工具\n点击下方按钮开始测试\n");

        Button b1 = new Button(this);
        b1.setText("测试 640x480 (VGA)");
        b1.setOnClickListener(v -> runTest(640, 480));

        Button b2 = new Button(this);
        b2.setText("测试 1280x720 (HD)");
        b2.setOnClickListener(v -> runTest(1280, 720));

        Button b3 = new Button(this);
        b3.setText("测试 1920x1080 (FHD)");
        b3.setOnClickListener(v -> runTest(1920, 1080));

        Button b4 = new Button(this);
        b4.setText("停止");
        b4.setOnClickListener(v -> stopTest());

        root.addView(b1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        root.addView(b2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        root.addView(b3, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        root.addView(b4, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        return sv;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void write(String s) {
        Log.i(TAG, s);
        ui.post(() -> status.append(s + "\n"));
    }

    // ---------------------------------------------------------------- 测试主体

    private void runTest(int w, int h) {
        stopTest();
        testW = w;
        testH = h;
        running = true;
        encodedFrames.set(0);
        encodedBytes.set(0);
        lastFrames = 0;
        lastBytes = 0;
        lastTick = System.currentTimeMillis();
        report.setLength(0);
        ui.post(() -> status.setText(""));

        thread = new HandlerThread("bench");
        thread.start();
        handler = new Handler(thread.getLooper());

        write("===== 开始测试 " + w + "x" + h + " =====");
        handler.post(() -> startPipeline(w, h));

        ui.postDelayed(this::tick, 1000);
    }

    private void tick() {
        if (!running) return;
        long now = System.currentTimeMillis();
        long f = encodedFrames.get();
        long by = encodedBytes.get();
        double dt = (now - lastTick) / 1000.0;

        double fps = (f - lastFrames) / dt;
        double kbps = (by - lastBytes) * 8 / dt / 1000.0;
        int temp = readTemp();

        write(String.format("fps=%.1f  kbps=%.0f  温度=%.1f°C  累计帧=%d",
                fps, kbps, temp / 1000.0, f));

        lastFrames = f;
        lastBytes = by;
        lastTick = now;

        // 写盘，方便后续分析
        saveReport(String.format("%dx%d fps=%.1f kbps=%.0f temp=%.1f",
                testW, testH, fps, kbps, temp / 1000.0));

        ui.postDelayed(this::tick, 1000);
    }

    private void saveReport(String line) {
        try {
            File f = new File("/sdcard/encode_bench.txt");
            FileOutputStream fo = new FileOutputStream(f, true);
            fo.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            fo.close();
        } catch (Throwable ignored) {}
    }

    private int readTemp() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/sys/class/thermal/thermal_zone0/temp"));
            int t = Integer.parseInt(r.readLine().trim());
            r.close();
            return t;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 管线

    private void startPipeline(int w, int h) {
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            String camId = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer f = cc.get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) { camId = id; break; }
            }
            if (camId == null) camId = cm.getCameraIdList()[0];

            // 检查 HAL 是否支持该尺寸
            StreamConfigurationMap map = cm.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] recSizes = map.getOutputSizes(MediaRecorder.class);
            boolean supported = false;
            for (Size s : recSizes) {
                if (s.getWidth() == w && s.getHeight() == h) { supported = true; break; }
            }
            write("HAL 支持 " + w + "x" + h + " : " + (supported ? "是" : "否(将被调整)"));
            if (!supported) {
                // 找最接近的
                Size best = recSizes[0];
                long bd = Long.MAX_VALUE;
                for (Size s : recSizes) {
                    long d = Math.abs((long) s.getWidth() * s.getHeight() - (long) w * h);
                    if (d < bd) { bd = d; best = s; }
                }
                w = best.getWidth();
                h = best.getHeight();
                write("改用最近尺寸 " + w + "x" + h);
            }

            // 1) 创建编码器，输入用 Surface
            MediaFormat fmt = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, pickBitrate(w, h));
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = encoder.createInputSurface();
            encoder.start();
            write("编码器已启动 " + w + "x" + h + " @" + pickBitrate(w, h) + "bps");

            // 2) 统计线程
            Thread drain = new Thread(this::drainLoop, "bench-drain");
            drain.start();

            // 3) 创建预览流（规避华为单流 SIGSEGV）
            previewReader = android.media.ImageReader.newInstance(
                    Math.min(w, 1280), Math.min(h, 720),
                    android.graphics.ImageFormat.YUV_420_888, 2);
            previewReader.setOnImageAvailableListener(rd -> {
                android.media.Image im = null;
                try { im = rd.acquireLatestImage(); } catch (Throwable ignored) {}
                finally { if (im != null) im.close(); }
            }, handler);

            final int fw = w, fh = h;
            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice dev) {
                    camera = dev;
                    createSession(fw, fh);
                }
                @Override public void onDisconnected(CameraDevice dev) {
                    try { dev.close(); } catch (Throwable ignored) {}
                }
                @Override public void onError(CameraDevice dev, int e) {
                    write("摄像头错误 " + e);
                    try { dev.close(); } catch (Throwable ignored) {}
                }
            }, handler);

        } catch (Throwable t) {
            write("启动失败: " + t);
            Log.e(TAG, "startPipeline", t);
        }
    }

    private static int pickBitrate(int w, int h) {
        long px = (long) w * h;
        if (px >= 1920L * 1080) return 8_000_000;
        if (px >= 1280L * 720) return 3_000_000;
        return 1_500_000;
    }

    private void createSession(int w, int h) {
        if (camera == null) return;
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(inputSurface);
            previewSurface = previewReader.getSurface();
            targets.add(previewSurface);

            camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        CaptureRequest.Builder b =
                                camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        b.addTarget(inputSurface);
                        b.addTarget(previewSurface);
                        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                        s.setRepeatingRequest(b.build(), null, handler);
                        write("采集已开始，稳定后再看数据…");
                    } catch (Throwable t) {
                        write("下发请求失败: " + t);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    write("会话配置失败");
                }
            }, handler);
        } catch (Throwable t) {
            write("创建会话失败: " + t);
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = encoder.dequeueOutputBuffer(info, 10_000);
                if (idx >= 0) {
                    if (info.size > 0) {
                        encodedFrames.incrementAndGet();
                        encodedBytes.addAndGet(info.size);
                    }
                    encoder.releaseOutputBuffer(idx, false);
                }
            } catch (Throwable t) {
                break;
            }
        }
    }

    private void stopTest() {
        running = false;
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Throwable ignored) {}
        camera = null;
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Throwable ignored) {}
        encoder = null;
        if (inputSurface != null) { try { inputSurface.release(); } catch (Throwable ignored) {} inputSurface = null; }
        try { if (previewReader != null) previewReader.close(); } catch (Throwable ignored) {}
        previewReader = null;
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
        write("测试已停止\n");
    }

    @Override
    protected void onDestroy() {
        stopTest();
        super.onDestroy();
    }
}
