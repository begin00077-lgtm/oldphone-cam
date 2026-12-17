package com.oldphonecam.viewer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 内嵌实时画面控件。
 *
 * 直接在主界面里播放监控画面，不需要二级页面。
 * 包含：UDP 接收、硬解码、等比显示、状态与统计。
 */
public class LiveView extends FrameLayout {

    private static final String TAG = "LiveView";

    private TextureView texture;
    private TextView statusText;
    private TextView statsText;
    private LinearLayout btnRow;
    private LinearLayout bottomBar;
    private LinearLayout btnQuality, btnRotate, btnMute;

    private UdpVideoReceiver receiver;
    private AudioPlayer audioPlayer;
    private android.media.MediaCodec decoder;
    private Surface surface;
    private Thread decodeThread;
    private final BlockingQueue<Frame> queue = new LinkedBlockingQueue<>(60);
    private volatile boolean running;

    private byte[] sps, pps, lastSps, lastPps;
    private int videoW = 1280, videoH = 720;

    private String host, token;
    private int port = 8081;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private boolean landscape;
    private boolean online;
    private int thisFps, thisKbps;
    /** 最近一次收到视频帧的时间，用于判断是否真的在线 */
    private volatile long lastFrameAt;
    private int profile = 1;
    private static final Object[][] PROFILES = {
            {"流畅", 640, 480, 2_000_000},
            {"标清", 1280, 720, 5_000_000},
            {"高清", 1920, 1080, 10_000_000},
            {"超清", 1920, 1080, 16_000_000},
    };

    private static class Frame {
        final byte[] data; final long pts; final boolean key;
        Frame(byte[] d, long p, boolean k) { data = d; pts = p; key = k; }
    }

    public LiveView(Context ctx) {
        super(ctx);
        buildUi();
    }

    private void buildUi() {
        setBackgroundColor(Color.BLACK);

        texture = new TextureView(getContext());
        addView(texture, new LayoutParams(1, 1));
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyAspect());

        // 状态提示（连接中/未连接）
        statusText = new TextView(getContext());
        statusText.setText("连接中…");
        statusText.setVisibility(View.GONE);   // 由统计行统一显示

        // 底部：统计 + 操作按钮
        LinearLayout bottom = new LinearLayout(getContext());
        bottomBar = bottom;
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(10), dp(8), dp(10), dp(10));
        // 底部控制区半透明，让画面透出来
        bottom.setBackgroundColor(0x55000000);

        statsText = new TextView(getContext());
        statsText.setTextColor(0xFFCCCCCC);
        statsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        statsText.setTypeface(Typeface.MONOSPACE);
        statsText.setGravity(Gravity.CENTER);
        statsText.setText("— fps   — Mbps");
        statsText.setPadding(0, 0, 0, dp(6));
        bottom.addView(statsText);

        btnRow = new LinearLayout(getContext());
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        btnQuality = makeButton("画质", "标清", v -> pickQuality());
        btnRow.addView(btnQuality);
        btnRotate = makeButton("横屏", null, v -> toggleRotate());
        btnRow.addView(btnRotate);
        btnMute = makeButton("声音", "开", v -> toggleMute());
        btnRow.addView(btnMute);

        bottom.addView(btnRow);

        LayoutParams blp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        addView(bottom, blp);
    }

    /** 统一样式的底部小按钮（44dp 高，四个等宽） */
    private LinearLayout makeButton(String label, String sub,
                                    android.view.View.OnClickListener onClick) {
        LinearLayout wrap = new LinearLayout(getContext());
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER);
        // 半透明背景，不完全遮挡画面
        wrap.setBackground(ViewerActivity.roundedStroke(0x661B2230, 0x55FFFFFF, dp(9)));
        wrap.setPadding(dp(2), dp(4), dp(2), dp(4));

        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextColor(0xFFE9EFF7);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(null, Typeface.BOLD);
        wrap.addView(tv);

        if (sub != null) {
            TextView s = new TextView(getContext());
            s.setText(sub);
            s.setTextColor(0xFF8494A8);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
            s.setGravity(Gravity.CENTER);
            wrap.addView(s);
            tv.setTag(s);   // 副标题存在 tag 里，便于后续更新
        }
        wrap.setClickable(true);
        wrap.setOnClickListener(onClick);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(44), 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        wrap.setLayoutParams(lp);
        return wrap;
    }

    public void setHost(String host, String token, int port) {
        this.host = host;
        this.token = token;
        this.port = port;
        start();
        // 每秒检查一次：超过 3 秒没收到视频帧就判为离线
        ui.post(new Runnable() {
            @Override public void run() {
                if (!running) return;
                long now = System.currentTimeMillis();
                boolean alive = lastFrameAt > 0 && (now - lastFrameAt) < 3000;
                if (alive != online) {
                    online = alive;
                    updateStats();
                }
                ui.postDelayed(this, 1000);
            }
        });
    }

    private void start() {
        if (host == null || token == null) {
            statusText.setText("参数错误");
            return;
        }
        running = true;

        audioPlayer = new AudioPlayer(new AudioPlayer.Listener() {
            @Override public void onPlaying() {}
            @Override public void onError(String msg) {}
        });
        audioPlayer.start();

        receiver = new UdpVideoReceiver(host, port, token, new UdpVideoReceiver.Listener() {
            @Override public void onConnected() {
                // 握手成功不代表真的在推流，以是否收到视频帧为准
            }
            @Override public void onError(String msg) {
                ui.post(() -> {
                    online = false;
                    updateStats();
                });
            }
            @Override public void onCodecConfig(byte[] s, byte[] p) {
                sps = s; pps = p;
                if (decoder != null && same(s, lastSps) && same(p, lastPps)) return;
                lastSps = s == null ? null : s.clone();
                lastPps = p == null ? null : p.clone();
                configureDecoder();
            }
            @Override public void onFrame(byte[] data, boolean key, long pts) {
                lastFrameAt = System.currentTimeMillis();
                if (queue.size() > 8) {
                    if (!key) return;
                    queue.clear();
                }
                while (!queue.offer(new Frame(data, pts, key))) queue.poll();
            }
            @Override public void onAudio(byte[] aac, long pts, boolean cfg) {
                if (audioPlayer != null) audioPlayer.feed(aac, pts, cfg);
            }
            @Override public void onStats(int fps, int kbps, int lost) {
                thisFps = fps;
                thisKbps = kbps;
                ui.post(LiveView.this::updateStats);
            }
            @Override public void onPacketLoss(int count) {}
        });

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surface = new Surface(st);
                startDecode();
                receiver.start();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                ui.post(LiveView.this::applyAspect);
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Surface old = surface; surface = null;
                if (old != null) old.release();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
    }

    private void configureDecoder() {
        try {
            if (decoder != null) {
                try { decoder.stop(); decoder.release(); } catch (Throwable ignored) {}
                decoder = null;
            }
            queue.clear();
            parseSps(sps);

            android.media.MediaFormat fmt = android.media.MediaFormat.createVideoFormat(
                    android.media.MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(withStart(sps)));
            if (pps != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(withStart(pps)));
            decoder = android.media.MediaCodec.createDecoderByType(
                    android.media.MediaFormat.MIMETYPE_VIDEO_AVC);
            decoder.configure(fmt, surface, null, 0);
            decoder.start();
            ui.post(this::applyAspect);
        } catch (Throwable t) {
            Log.e(TAG, "解码器配置失败", t);
        }
    }

    private void startDecode() {
        if (decodeThread != null) return;
        decodeThread = new Thread(this::decodeLoop, "live-dec");
        decodeThread.start();
    }

    private void decodeLoop() {
        android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
        while (running) {
            try {
                if (decoder == null) { Thread.sleep(50); continue; }
                Frame f = queue.poll(20, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                int inIdx = decoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer in = decoder.getInputBuffer(inIdx);
                    if (in != null) {
                        in.clear();
                        in.put(f.data);
                        decoder.queueInputBuffer(inIdx, 0, f.data.length, f.pts, 0);
                    }
                }
                while (true) {
                    int outIdx = decoder.dequeueOutputBuffer(info, 0);
                    if (outIdx == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        android.media.MediaFormat of = decoder.getOutputFormat();
                        videoW = of.getInteger("width");
                        videoH = of.getInteger("height");
                        ui.post(this::applyAspect);
                        continue;
                    }
                    if (outIdx < 0) continue;
                    decoder.releaseOutputBuffer(outIdx, true);
                }
            } catch (Throwable t) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            }
        }
    }

    /** 按视频比例等比显示，绝不拉伸 */
    private void applyAspect() {
        if (texture == null || getWidth() <= 0 || getHeight() <= 0) return;
        int availW = getWidth();
        int availH = getHeight() - dp(60);   // 给底部按钮留空间
        if (availH <= 0) return;

        if (landscape) {
            // 横屏观看：画面旋转 90°，铺满整个区域
            // 旋转后视频的视觉宽高对调
            int visW = videoH, visH = videoW;
            int outW, outH;
            if (availW * (long) visH <= availH * (long) visW) {
                outH = availW;
                outW = (int) ((long) availW * visH / visW);
            } else {
                outW = availH;
                outH = (int) ((long) availH * visW / visH);
            }
            LayoutParams lp = (LayoutParams) texture.getLayoutParams();
            lp.width = outW;
            lp.height = outH;
            lp.gravity = Gravity.CENTER;
            texture.setLayoutParams(lp);
            texture.setRotation(90f);
            texture.setPivotX(outW / 2f);
            texture.setPivotY(outH / 2f);
            return;
        }

        int outW, outH;
        if (availW * (long) videoH <= availH * (long) videoW) {
            outW = availW;
            outH = (int) ((long) availW * videoH / videoW);
        } else {
            outH = availH;
            outW = (int) ((long) availH * videoW / videoH);
        }
        LayoutParams lp = (LayoutParams) texture.getLayoutParams();
        lp.width = outW;
        lp.height = outH;
        lp.gravity = Gravity.CENTER;
        texture.setLayoutParams(lp);
        texture.setRotation(0f);
    }

    private void toggleRotate() {
        landscape = !landscape;
        ((TextView) btnRotate.getChildAt(0)).setText(landscape ? "竖屏" : "横屏");
        // 旋转后布局要重算，延后一帧
        post(this::applyAspect);
    }

    /** 刷新统计行：帧率、码率、分辨率 + 在线状态 */
    private void updateStats() {
        if (statsText == null) return;
        String base = thisFps + " fps   " + (thisKbps / 1000.0) + " Mbps   "
                + videoW + "×" + videoH;
        // 状态单独着色：在线绿、离线红
        android.text.SpannableString sp = new android.text.SpannableString(
                base + "   " + (online ? "● 在线" : "● 离线"));
        int color = online ? 0xFF22C55E : 0xFFEF4444;
        sp.setSpan(new android.text.style.ForegroundColorSpan(color),
                base.length() + 3, sp.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sp.setSpan(new android.text.style.ForegroundColorSpan(0xFFAAAAAA),
                0, base.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        statsText.setText(sp);
    }

    private void toggleMute() {
        if (audioPlayer == null) return;
        boolean m = !audioPlayer.isMuted();
        audioPlayer.setMuted(m);
        if (btnMute.getChildCount() > 1) {
            ((TextView) btnMute.getChildAt(1)).setText(m ? "关" : "开");
        }
    }

    private void pickQuality() {
        String[] items = new String[PROFILES.length];
        for (int i = 0; i < PROFILES.length; i++) {
            items[i] = PROFILES[i][0] + "  " + PROFILES[i][1] + "×"
                    + PROFILES[i][2] + (i == profile ? "  ✓" : "");
        }
        new android.app.AlertDialog.Builder(getContext())
                .setTitle("画质")
                .setItems(items, (d, which) -> applyQuality(which))
                .show();
    }

    private void applyQuality(int idx) {
        profile = idx;
        if (btnQuality.getChildCount() > 1) {
            ((TextView) btnQuality.getChildAt(1)).setText((String) PROFILES[idx][0]);
        }
        Object[] p = PROFILES[idx];
        new Thread(() -> {
            try {
                String url = "http://" + host + ":8080/quality?token=" + token
                        + "&w=" + p[1] + "&h=" + p[2] + "&br=" + p[3];
                Http.get(url);
            } catch (Throwable ignored) {}
        }).start();
    }

    private void parseSps(byte[] sps) {
        try {
            if (sps == null || sps.length < 5) return;
            int off = 0;
            while (off + 3 < sps.length
                    && !(sps[off] == 0 && sps[off + 1] == 0
                         && (sps[off + 2] == 1 || (sps[off + 2] == 0 && sps[off + 3] == 1)))) off++;
            if (off + 3 >= sps.length) return;
            off += ((sps[off + 2] & 0xFF) == 1) ? 3 : 4;
            if (off >= sps.length || (sps[off] & 0x1F) != 7) return;
            off++;
            int profileIdc = sps[off] & 0xFF;
            off += 3;
            Eg br = new Eg(sps, off);
            br.ue();
            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122
                    || profileIdc == 244 || profileIdc == 44 || profileIdc == 83
                    || profileIdc == 86 || profileIdc == 118 || profileIdc == 128) {
                int cf = br.ue();
                if (cf == 3) br.skip(1);
                br.ue(); br.ue(); br.skip(1);
                if (br.read() == 1) {
                    int n = (cf != 3) ? 8 : 12;
                    for (int i = 0; i < n; i++) if (br.read() == 1) br.se();
                }
            }
            br.ue();
            int poc = br.ue();
            if (poc == 0) br.ue();
            else if (poc == 1) {
                br.skip(1); br.se(); br.se();
                int n = br.ue();
                for (int i = 0; i < n; i++) br.se();
            }
            br.ue(); br.skip(1);
            int wMbs = br.ue() + 1;
            int hMap = br.ue() + 1;
            int fmbo = br.read();
            if (fmbo == 0) br.skip(1);
            br.skip(1);
            int cl = 0, cr = 0, ct = 0, cb = 0;
            if (br.read() == 1) {
                cl = br.ue(); cr = br.ue(); ct = br.ue(); cb = br.ue();
            }
            int w = wMbs * 16 - (cl + cr) * 2;
            int h = hMap * 16 * (2 - fmbo) - (ct + cb) * 2;
            if (w > 0 && h > 0 && w < 8192 && h < 8192) {
                videoW = w; videoH = h;
            }
        } catch (Throwable ignored) {}
    }

    private static class Eg {
        final byte[] d; int bit;
        Eg(byte[] d, int off) { this.d = d; bit = off * 8; }
        int read() {
            int i = bit >> 3;
            if (i >= d.length) return 0;
            int b = (d[i] >> (7 - (bit & 7))) & 1;
            bit++;
            return b;
        }
        void skip(int n) { bit += n; }
        int ue() {
            int z = 0;
            while (read() == 0 && z < 32) z++;
            int v = 0;
            for (int i = 0; i < z; i++) v = (v << 1) | read();
            return (1 << z) - 1 + v;
        }
        int se() {
            int u = ue();
            int v = (u + 1) / 2;
            return (u % 2 == 1) ? v : -v;
        }
    }

    private static byte[] withStart(byte[] nal) {
        if (nal == null) return null;
        boolean has = nal.length >= 4 && nal[0] == 0 && nal[1] == 0
                && (nal[2] == 1 || (nal[2] == 0 && nal[3] == 1));
        if (has) return nal;
        byte[] out = new byte[4 + nal.length];
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    private static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null) return a == b;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    public void stop() {
        running = false;
        try { if (receiver != null) receiver.stop(); } catch (Throwable ignored) {}
        try { if (audioPlayer != null) audioPlayer.stop(); } catch (Throwable ignored) {}
        try { if (decoder != null) { decoder.stop(); decoder.release(); } }
        catch (Throwable ignored) {}
    }
}
