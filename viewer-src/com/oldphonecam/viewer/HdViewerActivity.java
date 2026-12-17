package com.oldphonecam.viewer;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.graphics.SurfaceTexture;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;

/**
 * 监控观看界面 —— 竖屏主体 + 横屏全屏。
 *
 * 交互（已按要求简化）：
 *   · 不响应单击/双击切换控制栏
 *   · 底部「横屏」按钮 → 切到横屏全屏观看
 *   · 横屏时「竖屏」按钮 → 切回竖屏
 *   · 「画质」按钮 → 选档位
 *   · 「声音」按钮 → 静音/取消
 *   · 「断开」按钮 → 返回列表
 */
public class HdViewerActivity extends Activity {

    private static final String TAG = "HdViewer";
    private static final String PREF = "viewer_prefs";
    private static final String KEY_PROFILE = "quality_profile";

    private static final Object[][] PROFILES = {
            {"流畅", "VGA  640×480",   640,  480,  2_000_000},
            {"标清", "HD  1280×720",   1280, 720,  5_000_000},
            {"高清", "FHD  1920×1080", 1920, 1080, 10_000_000},
            {"超清", "FHD  1920×1080", 1920, 1080, 16_000_000},
    };
    private static final int DEFAULT_PROFILE = 1;

    private static final int BG = 0xFF0E1117;
    private static final int TEXT = 0xFFE9EFF7;
    private static final int TEXT_DIM = 0xFF8494A8;
    private static final int OK = 0xFF22C55E;
    private static final int ERR = 0xFFEF4444;
    private static final int WARN = 0xFFF59E0B;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private TextureView surfaceView;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private TextView tvTitle, tvState, tvStats, tvToast;
    /** 画面左上角的时间戳叠加层（不写进视频） */
    private TextView timeOverlay;
    /** 服务器时间与本机时间的偏差（毫秒），用于校准 */
    private volatile long serverTimeOffset = 0;
    private volatile boolean timeSyncOk;
    private LinearLayout btnQuality, btnRotate, btnMute, btnBright;
    /** 当前曝光补偿（0.5EV 步进） */
    private int exposureEv = 0;

    private UdpVideoReceiver receiver;
    private AudioPlayer audioPlayer;
    private android.media.MediaCodec decoder;
    private Surface surface;
    private Thread decodeThread;
    private final java.util.concurrent.BlockingQueue<Frame> frameQueue =
            new java.util.concurrent.LinkedBlockingQueue<>(60);
    private volatile boolean running;

    private byte[] sps, pps, lastSps, lastPps;
    private int width = 1280, height = 720;

    private String host, token;
    private int port = 8081, signalPort = 8080;

    private int currentProfile = DEFAULT_PROFILE;
    private boolean landscape;
    private boolean waitingProfileChange;
    private long lastKeyFrameReq, lastLossReport;
    private long prevLost = -1;
    private TextureView.SurfaceTextureListener stl;

    private static class Frame {
        final byte[] data; final long ptsUs; final boolean key;
        Frame(byte[] d, long p, boolean k) { data = d; ptsUs = p; key = k; }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);

        currentProfile = getSharedPreferences(PREF, MODE_PRIVATE)
                .getInt(KEY_PROFILE, DEFAULT_PROFILE);

        host = getIntent().getStringExtra("host");
        token = getIntent().getStringExtra("token");
        port = getIntent().getIntExtra("port", 8081);

        buildUi();
        if (host == null || token == null) {
            setState("参数错误", ERR);
            return;
        }
        startPlayback();
        startTimeSync();
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // 用 TextureView 而不是 SurfaceView：
        // SurfaceView 在独立 Surface 层，会被 FrameLayout 的其它子 View 遮挡，
        // TextureView 是普通 View，层叠与裁剪行为可控。
        surfaceView = new TextureView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(dp(1), dp(1)));
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> applyVideoAspect());

        // 时间戳叠加层：只显示在观看端，不写进视频流
        timeOverlay = new TextView(this);
        // 时间戳已由监控端烧进视频，这里不再重复显示
        timeOverlay.setVisibility(View.GONE);
        timeOverlay.setTextColor(Color.WHITE);
        timeOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        timeOverlay.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timeOverlay.setShadowLayer(4f, 1.5f, 1.5f, 0xCC000000);
        timeOverlay.setPadding(dp(8), dp(4), dp(8), dp(4));
        // 背景全透明，只留文字和阴影
        timeOverlay.setBackgroundColor(Color.TRANSPARENT);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP | Gravity.LEFT;
        root.addView(timeOverlay, topLp);

        // 顶部栏
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(14), dp(16), dp(14));
        topBar.setBackground(gradientTop());

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextColor(TEXT);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        back.setPadding(dp(8), 0, dp(12), dp(6));
        back.setOnClickListener(v -> finish());
        topBar.addView(back);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvTitle = new TextView(this);
        tvTitle.setText("我的监控");
        tvTitle.setTextColor(TEXT);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvTitle.setTypeface(null, Typeface.BOLD);
        titleBox.addView(tvTitle);

        tvState = new TextView(this);
        tvState.setText("连接中…");
        tvState.setTextColor(TEXT_DIM);
        tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvState.setPadding(0, dp(2), 0, 0);
        titleBox.addView(tvState);

        topBar.addView(titleBox);

        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.gravity = Gravity.TOP;
        root.addView(topBar, tp);

        // 底部栏
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackground(gradientBottom());
        bottomBar.setPadding(dp(16), dp(10), dp(16), dp(24));

        tvStats = new TextView(this);
        tvStats.setTextColor(TEXT_DIM);
        tvStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvStats.setTypeface(Typeface.MONOSPACE);
        tvStats.setGravity(Gravity.CENTER);
        tvStats.setText("— fps   — Mbps   —");
        tvStats.setPadding(0, 0, 0, dp(10));
        bottomBar.addView(tvStats);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        btnQuality = actionButton(btnRow, "画质", "标清");
        btnQuality.setOnClickListener(v -> showQualityDialog());

        btnRotate = actionButton(btnRow, "横屏", null);
        btnRotate.setOnClickListener(v -> toggleOrientation());

        btnMute = actionButton(btnRow, "声音", "开");
        btnMute.setOnClickListener(v -> toggleMute());

        btnBright = actionButton(btnRow, "亮度", "0");
        btnBright.setOnClickListener(v -> showBrightnessDialog());

        LinearLayout hang = actionButton(btnRow, "断开", null);
        hang.setOnClickListener(v -> finish());

        bottomBar.addView(btnRow);

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.BOTTOM;
        root.addView(bottomBar, bp);

        tvToast = new TextView(this);
        tvToast.setTextColor(Color.WHITE);
        tvToast.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvToast.setBackground(ViewerActivity.rounded(0xDD1F2937, dp(20)));
        tvToast.setPadding(dp(20), dp(10), dp(20), dp(10));
        tvToast.setVisibility(View.GONE);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM;
        tlp.bottomMargin = dp(140);
        root.addView(tvToast, tlp);

        setContentView(root);
        topBar.bringToFront();
        bottomBar.bringToFront();
        tvToast.bringToFront();
        updateProfileLabel();
    }

    /**
     * 统一规格的底部按钮。
     *   - 固定尺寸，四个按钮完全一致
     *   - 带按压反馈（按下变暗 + 轻微缩放）
     */
    private LinearLayout actionButton(LinearLayout parent, String label, String sub) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER);
        wrap.setPadding(dp(2), dp(6), dp(2), dp(6));
        wrap.setClickable(true);
        wrap.setFocusable(true);

        final GradientDrawable normal =
                ViewerActivity.roundedStroke(0xFF1B2230, 0xFF2F3B4D, dp(11));
        final GradientDrawable pressed =
                ViewerActivity.roundedStroke(0xFF2C3A4F, 0xFF4A8DF8, dp(11));
        wrap.setBackground(normal);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(TEXT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(null, Typeface.BOLD);
        wrap.addView(tv);

        if (sub != null) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(TEXT_DIM);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            s.setGravity(Gravity.CENTER);
            s.setPadding(0, dp(1), 0, 0);
            wrap.addView(s);
        }

        // 按压效果
        wrap.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    v.setBackground(pressed);
                    v.animate().scaleX(0.94f).scaleY(0.94f)
                            .setDuration(70).start();
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    v.setBackground(normal);
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(90).start();
                    break;
            }
            return false;
        });

        // 固定尺寸，四个按钮完全一致
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(52), 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        parent.addView(wrap, lp);
        return wrap;
    }

    // ---------------------------------------------------------------- 横竖屏

    private void toggleOrientation() {
        // 只旋转视频画面，界面（按钮/文字）始终保持竖屏不变。
        // 做法：Activity 固定竖屏，仅对 TextureView 施加 90° 旋转。
        landscape = !landscape;
        ((TextView) ((LinearLayout) btnRotate).getChildAt(0))
                .setText(landscape ? "竖屏" : "横屏");
        applyVideoAspect();
        toast(landscape ? "横屏观看" : "竖屏观看", true);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        ui.postDelayed(this::applyVideoAspect, 120);
    }

    /**
     * 按视频真实宽高比等比布局，绝不拉伸。
     * 横屏时几乎铺满全屏；竖屏时中间横条，上下留黑。
     */
    private void applyVideoAspect() {
        if (surfaceView == null || root == null) return;
        int vw = width > 0 ? width : 1280;
        int vh = height > 0 ? height : 720;

        int availW = root.getWidth();
        int availH = root.getHeight();
        if (availW <= 0 || availH <= 0) return;

        if (!landscape) {
            int topH = topBar != null && topBar.getVisibility() == View.VISIBLE
                    ? Math.max(topBar.getHeight(), dp(64)) : 0;
            int botH = bottomBar != null && bottomBar.getVisibility() == View.VISIBLE
                    ? Math.max(bottomBar.getHeight(), dp(150)) : 0;
            availH = Math.max(dp(120), availH - topH - botH);
        }

        int outW, outH;
        if (landscape) {
            // 横屏观看：视频旋转 90°，占据屏幕中部的矩形区域。
            // 旋转后视频的"视觉宽高"是 vh x vw（交换）。
            // 可用区域：除底部控制栏外的全部宽度与高度。
            int bottomH = bottomBar != null && bottomBar.getVisibility() == View.VISIBLE
                    ? Math.max(bottomBar.getHeight(), dp(150)) : 0;
            int areaH = Math.max(dp(160), availH - bottomH);

            // 视频旋转后：显示宽度 = vh，显示高度 = vw
            // 需要在 areaH x availW 区域内 contain
            int visW = vh, visH = vw;
            if (availW * (long) visH <= areaH * (long) visW) {
                outH = availW;                       // 旋转后宽=屏幕宽
                outW = (int) ((long) availW * visH / visW);
            } else {
                outW = areaH;
                outH = (int) ((long) areaH * visW / visH);
            }
            // TextureView 本体需要按旋转前的宽高设置
            int realW = outW;
            int realH = outH;
            applyLayout(realW, realH, 90f);
            return;
        }

        if (availW * (long) vh <= availH * (long) vw) {
            outW = availW;
            outH = (int) ((long) availW * vh / vw);
        } else {
            outH = availH;
            outW = (int) ((long) availH * vw / vh);
        }
        applyLayout(outW, outH, 0f);
    }

    private void applyLayout(int outW, int outH, float rotation) {
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        surfaceView.setRotation(rotation);
        // 旋转 90° 时，需要以中心为锚点，否则会偏出屏幕
        surfaceView.setPivotX(outW / 2f);
        surfaceView.setPivotY(outH / 2f);
        if (lp.width == outW && lp.height == outH) return;
        lp.width = outW;
        lp.height = outH;
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
        positionTimeOverlay(outW, outH);
        Log.i(TAG, "视频布局 " + outW + "x" + outH + " rot=" + rotation);
    }

    /** 把时间戳贴到视频画面左上角（竖屏时视频居中，需计算偏移） */
    private void positionTimeOverlay(int videoW, int videoH) {
        if (timeOverlay == null || root == null) return;
        FrameLayout.LayoutParams tlp =
                (FrameLayout.LayoutParams) timeOverlay.getLayoutParams();
        int left = Math.max(0, (root.getWidth() - videoW) / 2);
        int top = Math.max(0, (root.getHeight() - videoH) / 2);
        tlp.leftMargin = left;
        tlp.topMargin = top;
        tlp.gravity = Gravity.TOP | Gravity.LEFT;
        timeOverlay.setLayoutParams(tlp);
    }

    // ---------------------------------------------------------------- 画质 / 声音

    private void showQualityDialog() {
        String[] items = new String[PROFILES.length];
        for (int i = 0; i < PROFILES.length; i++) {
            items[i] = PROFILES[i][0] + "    " + PROFILES[i][1]
                    + (i == currentProfile ? "  ✓" : "");
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("画质")
                .setItems(items, (d, which) -> applyProfile(which))
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyProfile(int idx) {
        if (idx == currentProfile) return;
        currentProfile = idx;
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putInt(KEY_PROFILE, idx).apply();
        updateProfileLabel();

        Object[] p = PROFILES[idx];
        int w = (int) p[2], h = (int) p[3], br = (int) p[4];
        setState("切换中…", WARN);
        waitingProfileChange = true;

        new Thread(() -> {
            try {
                String url = "http://" + host + ":" + signalPort
                        + "/quality?token=" + token + "&w=" + w + "&h=" + h + "&br=" + br;
                java.net.HttpURLConnection c =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.getResponseCode();
                c.getInputStream().close();
                c.disconnect();
            } catch (Throwable ignored) {}
        }, "quality").start();

        // 兜底：仅码率变化时 SPS 不变，不会有回调
        ui.postDelayed(() -> {
            if (waitingProfileChange) {
                waitingProfileChange = false;
                finishProfileSwitch();
            }
        }, 3500);
    }

    private void finishProfileSwitch() {
        String name = (String) PROFILES[currentProfile][0];
        setState("● 在线", OK);
        toast("已切换到" + name, true);
    }

    private void updateProfileLabel() {
        LinearLayout v = btnQuality;
        if (v != null && v.getChildCount() > 1) {
            ((TextView) v.getChildAt(1)).setText((String) PROFILES[currentProfile][0]);
        }
    }

    private void toggleMute() {
        if (audioPlayer == null) {
            toast("音频未就绪", false);
            return;
        }
        boolean m = !audioPlayer.isMuted();
        audioPlayer.setMuted(m);
        LinearLayout v = btnMute;
        if (v != null && v.getChildCount() > 1) {
            ((TextView) v.getChildAt(1)).setText(m ? "关" : "开");
        }
        toast(m ? "已静音" : "已开启声音", true);
    }

    /**
     * 亮度/曝光调节。
     *
     * 荣耀9 的 Camera2 不支持真正的 HDR（多帧合成），
     * 但曝光补偿范围达 ±4 EV，足以把逆光的暗部拉亮。
     */
    private void showBrightnessDialog() {
        final String[] labels = {
                "−2.0 EV  很暗",
                "−1.0 EV",
                "±0  默认",
                "+0.5 EV",
                "+1.0 EV  推荐（逆光）",
                "+1.5 EV",
                "+2.0 EV  强逆光",
                "+3.0 EV",
                "+4.0 EV  极限",
        };
        // 对应到 0.5EV 步进值
        final int[] evValues = {-4, -2, 0, 1, 2, 3, 4, 6, 8};
        int cur = 2;
        for (int i = 0; i < evValues.length; i++) {
            if (evValues[i] == exposureEv) { cur = i; break; }
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("画面亮度（逆光提亮）")
                .setSingleChoiceItems(labels, cur, (d, which) -> {
                    d.dismiss();
                    applyExposure(evValues[which]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyExposure(final int ev) {
        exposureEv = ev;
        if (btnBright != null && btnBright.getChildCount() > 1) {
            String txt = (ev == 0) ? "0"
                    : (ev > 0 ? "+" + (ev / 2.0 == (int) (ev / 2.0)
                        ? String.valueOf(ev / 2) : String.valueOf(ev / 2.0))
                       : String.valueOf(ev / 2.0));
            ((TextView) btnBright.getChildAt(1)).setText(txt);
        }
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL("http://" + host + ":" + signalPort
                                + "/exposure?token=" + token + "&ev=" + ev).openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                c.getInputStream().close();
                c.disconnect();
                ui.post(() -> toast("亮度已调整", true));
            } catch (Throwable t) {
                ui.post(() -> toast("调整失败", false));
            }
        }, "exposure").start();
    }

    // ---------------------------------------------------------------- 播放

    private void startPlayback() {
        running = true;

        audioPlayer = new AudioPlayer(new AudioPlayer.Listener() {
            @Override public void onPlaying() {}
            @Override public void onError(String msg) {
                Log.w(TAG, "音频错误: " + msg);
            }
        });
        audioPlayer.start();

        receiver = new UdpVideoReceiver(host, port, token, new UdpVideoReceiver.Listener() {
            @Override public void onConnected() {
                setState("● 在线", OK);
            }

            @Override public void onError(String msg) {
                setState("连接失败", ERR);
            }

            @Override public void onCodecConfig(byte[] s, byte[] pp) {
                sps = s; pps = pp;
                if (decoder != null && sameBytes(s, lastSps) && sameBytes(pp, lastPps)) {
                    return;
                }
                lastSps = s == null ? null : s.clone();
                lastPps = pp == null ? null : pp.clone();
                configureDecoder();
                if (waitingProfileChange) {
                    waitingProfileChange = false;
                    ui.post(HdViewerActivity.this::finishProfileSwitch);
                }
            }

            @Override public void onFrame(byte[] annexB, boolean key, long ptsUs) {
                if (frameQueue.size() > 8) {
                    if (!key) return;
                    frameQueue.clear();
                }
                while (!frameQueue.offer(new Frame(annexB, ptsUs, key))) {
                    frameQueue.poll();
                }
            }

            @Override public void onAudio(byte[] aac, long ptsUs, boolean isConfig) {
                if (audioPlayer != null) audioPlayer.feed(aac, ptsUs, isConfig);
            }

            @Override public void onStats(int fps, int kbps, int lost) {
                ui.post(() -> tvStats.setText(String.format(
                        "%d fps   %.1f Mbps   %d×%d",
                        fps, kbps / 1000.0, width, height)));
                reportNetworkState(lost);
            }

            @Override public void onPacketLoss(int count) {
                requestKeyFrame();
            }
        });

        stl = new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surface = new Surface(st);
                startDecode();
                receiver.start();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                ui.post(HdViewerActivity.this::applyVideoAspect);
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Surface old = surface;
                surface = null;
                if (old != null) old.release();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        };
        surfaceView.setSurfaceTextureListener(stl);
    }

    private void requestKeyFrame() {
        long now = System.currentTimeMillis();
        if (now - lastKeyFrameReq < 2000) return;
        lastKeyFrameReq = now;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL("http://" + host + ":" + signalPort
                                + "/keyframe?token=" + token).openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                c.getInputStream().close();
                c.disconnect();
            } catch (Throwable ignored) {}
        }, "kf").start();
    }

    private void reportNetworkState(int lostNow) {
        long now = System.currentTimeMillis();
        if (now - lastLossReport < 2000) return;
        lastLossReport = now;
        long lost = receiver == null ? 0 : receiver.getLostPackets();
        long delta = (prevLost < 0) ? 0 : (lost - prevLost);
        prevLost = lost;
        final String path = (delta > 0) ? "/congest" : "/networkok";
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL("http://" + host + ":" + signalPort + path
                                + "?token=" + token + "&lost=" + delta).openConnection();
                c.setConnectTimeout(1500);
                c.setReadTimeout(1500);
                c.getInputStream().close();
                c.disconnect();
            } catch (Throwable ignored) {}
        }, "net").start();
    }

    // ---------------------------------------------------------------- 解码

    private void startDecode() {
        if (decodeThread != null) return;
        decodeThread = new Thread(this::decodeLoop, "dec");
        decodeThread.start();
    }

    private void configureDecoder() {
        try {
            if (decoder != null) {
                try { decoder.stop(); decoder.release(); } catch (Throwable ignored) {}
                decoder = null;
            }
            frameQueue.clear();
            parseSps(sps);

            android.media.MediaFormat fmt = android.media.MediaFormat.createVideoFormat(
                    android.media.MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)));
            if (pps != null) {
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(pps)));
            }
            decoder = android.media.MediaCodec.createDecoderByType(
                    android.media.MediaFormat.MIMETYPE_VIDEO_AVC);
            decoder.configure(fmt, surface, null, 0);
            decoder.start();
            ui.post(this::applyVideoAspect);
        } catch (Throwable t) {
            Log.e(TAG, "配置解码器失败", t);
            setState("解码失败", ERR);
        }
    }

    private static byte[] withStartCode(byte[] nal) {
        if (nal == null) return null;
        boolean has = nal.length >= 4 && nal[0] == 0 && nal[1] == 0
                && (nal[2] == 1 || (nal[2] == 0 && nal[3] == 1));
        if (has) return nal;
        byte[] out = new byte[4 + nal.length];
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    private static boolean sameBytes(byte[] a, byte[] b) {
        if (a == null || b == null) return a == b;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private void parseSps(byte[] sps) {
        try {
            if (sps == null || sps.length < 5) return;
            int off = 0;
            while (off + 3 < sps.length
                    && !(sps[off] == 0 && sps[off + 1] == 0
                         && (sps[off + 2] == 1
                             || (sps[off + 2] == 0 && sps[off + 3] == 1)))) off++;
            if (off + 3 >= sps.length) return;
            off += ((sps[off + 2] & 0xFF) == 1) ? 3 : 4;
            if (off >= sps.length || (sps[off] & 0x1F) != 7) return;
            off++;
            if (off + 3 > sps.length) return;
            int profile = sps[off] & 0xFF;
            off += 3;

            ExpGolomb br = new ExpGolomb(sps, off);
            br.readUe();
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244
                    || profile == 44 || profile == 83 || profile == 86
                    || profile == 118 || profile == 128 || profile == 138
                    || profile == 139 || profile == 134 || profile == 135) {
                int cf = br.readUe();
                if (cf == 3) br.skip(1);
                br.readUe(); br.readUe(); br.skip(1);
                if (br.read() == 1) {
                    int n = (cf != 3) ? 8 : 12;
                    for (int i = 0; i < n; i++) if (br.read() == 1) br.readSe();
                }
            }
            br.readUe();
            int poc = br.readUe();
            if (poc == 0) br.readUe();
            else if (poc == 1) {
                br.skip(1); br.readSe(); br.readSe();
                int n = br.readUe();
                for (int i = 0; i < n; i++) br.readSe();
            }
            br.readUe(); br.skip(1);
            int wMbs = br.readUe() + 1;
            int hMap = br.readUe() + 1;
            int fmbo = br.read();
            if (fmbo == 0) br.skip(1);
            br.skip(1);
            int cl = 0, cr = 0, ct = 0, cb = 0;
            if (br.read() == 1) {
                cl = br.readUe(); cr = br.readUe(); ct = br.readUe(); cb = br.readUe();
            }
            int w = wMbs * 16 - (cl + cr) * 2;
            int h = hMap * 16 * (2 - fmbo) - (ct + cb) * 2;
            if (w > 0 && h > 0 && w < 8192 && h < 8192) {
                width = w; height = h;
            }
        } catch (Throwable t) {
            Log.w(TAG, "SPS 解析失败", t);
        }
    }

    private static class ExpGolomb {
        private final byte[] d; private int bitPos;
        ExpGolomb(byte[] d, int off) { this.d = d; bitPos = off * 8; }
        int read() {
            int i = bitPos >> 3;
            if (i >= d.length) return 0;
            int b = (d[i] >> (7 - (bitPos & 7))) & 1;
            bitPos++;
            return b;
        }
        void skip(int n) { bitPos += n; }
        int readUe() {
            int z = 0;
            while (read() == 0 && z < 32) z++;
            int v = 0;
            for (int i = 0; i < z; i++) v = (v << 1) | read();
            return (1 << z) - 1 + v;
        }
        int readSe() {
            int ue = readUe();
            int v = (ue + 1) / 2;
            return (ue % 2 == 1) ? v : -v;
        }
    }

    private void decodeLoop() {
        android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
        while (running) {
            try {
                if (decoder == null) { Thread.sleep(50); continue; }
                Frame f = frameQueue.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (f == null) continue;
                int inIdx = decoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer in = decoder.getInputBuffer(inIdx);
                    if (in != null) {
                        in.clear();
                        in.put(f.data);
                        decoder.queueInputBuffer(inIdx, 0, f.data.length, f.ptsUs, 0);
                    }
                }
                drainDecoder(info);
            } catch (IllegalStateException e) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            } catch (Throwable t) {
                Log.e(TAG, "解码异常", t);
            }
        }
    }

    private void drainDecoder(android.media.MediaCodec.BufferInfo info) {
        while (true) {
            int outIdx = decoder.dequeueOutputBuffer(info, 0);
            if (outIdx == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (outIdx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                android.media.MediaFormat of = decoder.getOutputFormat();
                final int nw = of.getInteger("width");
                final int nh = of.getInteger("height");
                if (nw != width || nh != height) {
                    width = nw; height = nh;
                    ui.post(this::applyVideoAspect);
                }
                continue;
            }
            if (outIdx < 0) continue;
            decoder.releaseOutputBuffer(outIdx, true);
        }
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 时间戳同步：每秒向监控端取一次时间，校准后显示在画面左上角。
     *
     * 时间只是叠加在观看端界面上，完全不改动视频流，
     * 因此不会影响画面质量和性能。
     */
    private void startTimeSync() {
        final String url = "http://" + host + ":8080/now";
        new Thread(() -> {
            while (running) {
                try {
                    long t0 = System.currentTimeMillis();
                    String resp = Http.get(url);
                    long t1 = System.currentTimeMillis();
                    org.json.JSONObject j = new org.json.JSONObject(resp);
                    long serverNow = j.optLong("t", 0);
                    if (serverNow > 0) {
                        // 用往返时间的一半估算单向延迟
                        serverTimeOffset = serverNow + (t1 - t0) / 2 - t1;
                        timeSyncOk = true;
                    }
                } catch (Throwable ignored) {
                    // 单次失败不影响，下次重试
                }
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }, "time-sync").start();

        // UI 每秒刷新一次显示
        ui.post(new Runnable() {
            private final java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US);
            @Override public void run() {
                // 时间戳已烧进视频流，观看端不再叠加
                ui.postDelayed(this, 1000);
            }
        });
    }

    private void setState(String s, int color) {
        ui.post(() -> {
            tvState.setText(s);
            tvState.setTextColor(color);
        });
    }

    private void toast(String msg, boolean ok) {
        ui.post(() -> {
            tvToast.setText(msg);
            tvToast.setVisibility(View.VISIBLE);
            ui.removeCallbacks(hideToast);
            ui.postDelayed(hideToast, 1600);
        });
    }

    private final Runnable hideToast = () -> tvToast.setVisibility(View.GONE);

    private GradientDrawable gradientTop() {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xE6000000, 0x00000000});
    }

    private GradientDrawable gradientBottom() {
        return new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xF2000000, 0x99000000, 0x00000000});
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        running = false;
        try { if (receiver != null) receiver.stop(); } catch (Throwable ignored) {}
        try { if (audioPlayer != null) audioPlayer.stop(); } catch (Throwable ignored) {}
        try { if (decoder != null) { decoder.stop(); decoder.release(); } }
        catch (Throwable ignored) {}
        try { if (decodeThread != null) decodeThread.join(500); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
