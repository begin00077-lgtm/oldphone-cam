package com.oldphonecam.viewer;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * 录像在线播放器（边加载边播）。
 *
 * 特性：
 *   · 依赖监控端的 HTTP Range 支持，读文件头即可起播
 *   · 底部进度条可拖动
 *   · 缓冲提示只在真正停下时显示，起播后立即隐藏
 */
public class RecordPlayerActivity extends Activity {

    private MediaPlayer player;
    private SurfaceView surfaceView;
    private TextView status;
    private TextView timeText;
    private TextView playBtn;
    private SeekBar seekBar;
    private FrameLayout root;
    private LinearLayout controlBar;
    private String videoUrl;
    private ProgressDataSource dataSource;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean userSeeking;
    /** 正在 seek，期间忽略进度刷新，避免进度条跳回 */
    private boolean seeking;
    /** seek 目标位置，用于卡住检测与重试 */
    private int seekTargetMs;
    private boolean started;
    private int durationMs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);

        videoUrl = getIntent().getStringExtra("url");
        String name = getIntent().getStringExtra("name");

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(dp(1), dp(1)));

        status = new TextView(this);
        status.setText("加载中…");
        status.setTextColor(Color.WHITE);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.CENTER;
        root.addView(status, slp);

        // 顶部标题
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(14), dp(16), dp(14));
        topBar.setBackgroundColor(0x99000000);

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextColor(Color.WHITE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        back.setPadding(dp(8), 0, dp(12), dp(6));
        back.setOnClickListener(v -> finish());
        topBar.addView(back);

        TextView title = new TextView(this);
        title.setText(prettyName(name));
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        title.setSingleLine(true);
        topBar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.TOP;
        root.addView(topBar, tlp);

        // 底部控制栏
        controlBar = buildControlBar();
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        root.addView(controlBar, blp);

        setContentView(root);

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder sh) { startPlayer(sh); }
            @Override public void surfaceChanged(SurfaceHolder sh, int f, int w, int h) {}
            @Override public void surfaceDestroyed(SurfaceHolder sh) {}
        });
    }

    private LinearLayout buildControlBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(16), dp(16));
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xEE000000, 0x00000000});
        bar.setBackground(g);

        playBtn = new TextView(this);
        playBtn.setText("⏸");
        playBtn.setTextColor(Color.WHITE);
        playBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        playBtn.setPadding(0, 0, dp(12), 0);
        playBtn.setClickable(true);
        playBtn.setOnClickListener(v -> togglePlay());
        bar.addView(playBtn);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(seekBar, slp);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && durationMs > 0) {
                    int ms = (int) ((long) progress * durationMs / 1000);
                    timeText.setText(formatMs(ms) + " / " + formatMs(durationMs));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                userSeeking = true;
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                if (player != null && durationMs > 0) {
                int ms = (int) ((long) sb.getProgress() * durationMs / 1000);
                seeking = true;
                seekTargetMs = ms;
                status.setText("跳转中…");
                status.setVisibility(View.VISIBLE);
                armSeekWatchdog();
                try {
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            player.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
                        } else {
                            player.seekTo(ms);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        });

        timeText = new TextView(this);
        timeText.setText("00:00 / 00:00");
        timeText.setTextColor(0xFFCCCCCC);
        timeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        timeText.setTypeface(android.graphics.Typeface.MONOSPACE);
        timeText.setPadding(dp(12), 0, 0, 0);
        bar.addView(timeText);

        // 倍速按钮
        TextView speedBtn = new TextView(this);
        speedBtn.setText(speedLabel);
        speedBtn.setTextColor(Color.WHITE);
        speedBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        speedBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        speedBtn.setPadding(dp(14), dp(6), 0, dp(6));
        speedBtn.setClickable(true);
        speedBtn.setOnClickListener(v -> pickSpeed(speedBtn));
        bar.addView(speedBtn);

        return bar;
    }

    private float speed = 1f;
    private String speedLabel = "1.0×";

    /** 选择播放速度 */
    private void pickSpeed(TextView btn) {
        final float[] values = {0.5f, 1f, 1.5f, 3f, 10f};
        final String[] labels = {"0.5×", "1.0×", "1.5×", "3.0×", "10×"};
        int cur = 1;
        for (int i = 0; i < values.length; i++) {
            if (Math.abs(values[i] - speed) < 0.01f) { cur = i; break; }
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("播放速度")
                .setSingleChoiceItems(labels, cur, (d, which) -> {
                    d.dismiss();
                    applySpeed(values[which], labels[which], btn);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applySpeed(float v, String label, TextView btn) {
        speed = v;
        speedLabel = label;
        btn.setText(label);
        try {
            if (player != null) {
                boolean playing = player.isPlaying();
                android.media.PlaybackParams pp = player.getPlaybackParams();
                pp.setSpeed(v);
                player.setPlaybackParams(pp);
                // setPlaybackParams 会自动开始播放，原本暂停的要恢复暂停
                if (!playing) player.pause();
            }
        } catch (Throwable t) {
            android.widget.Toast.makeText(this,
                    "该速度不支持", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void togglePlay() {
        if (player == null) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                playBtn.setText("▶");
            } else {
                player.start();
                playBtn.setText("⏸");
            }
        } catch (Throwable ignored) {}
    }

    private void startPlayer(SurfaceHolder holder) {
        try {
            player = new MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            // 用 MediaPlayer 原生 HTTP 数据源：
            // 它自带预缓冲与多线程预取，比自定义 MediaDataSource 流畅得多。
            // （自定义数据源会同步阻塞在 readAt，实测解码掉到 4fps）
            player.setDataSource(videoUrl);
            player.setSurface(holder.getSurface());

            // 缓冲进度回调，用于起播与 seek 期间提示
            player.setOnBufferingUpdateListener((mp, percent) -> {
                if (!started) {
                    ui.post(() -> status.setText("加载中 " + percent + "%"));
                } else if (seeking) {
                    ui.post(() -> {
                        if (seeking) status.setText("跳转中…");
                    });
                }
            });

            player.setOnPreparedListener(mp -> {
                started = true;
                durationMs = mp.getDuration();
                status.setVisibility(View.GONE);
                applyAspect(mp.getVideoWidth(), mp.getVideoHeight());
                mp.start();
                playBtn.setText("⏸");
                progressTicker.run();
            });

        // seek 完成后恢复播放：部分机型 seek 会进入逐帧模式
        player.setOnSeekCompleteListener(mp -> {
            seeking = false;
            ui.postDelayed(() -> {
                try {
                    if (mp != null && !mp.isPlaying()) mp.start();
                } catch (Throwable ignored) {}
            }, 60);
            // 提示保留到下一帧真正渲染，最多 1.5 秒兜底
            ui.postDelayed(() -> {
                if (!seeking) status.setVisibility(View.GONE);
            }, 1500);
        });

        player.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    // 起播前不显示任何百分比，只说"加载中"
                    if (!started) status.setText("加载中…");
                    else status.setText("缓冲中…");
                    status.setVisibility(View.VISIBLE);
                } else if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // 第一帧真正渲染出来了，立刻隐藏提示
                    started = true;
                    status.setVisibility(View.GONE);
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    if (started) status.setVisibility(View.GONE);
                }
                return false;
            });

            player.setOnErrorListener((mp, what, extra) -> {
                status.setText("播放失败\n文件可能已损坏或已被清理");
                status.setVisibility(View.VISIBLE);
                return true;
            });

            player.setOnCompletionListener(mp -> {
                status.setText("播放结束");
                status.setVisibility(View.VISIBLE);
                playBtn.setText("▶");
            });

            player.setOnVideoSizeChangedListener((mp, w, h) -> applyAspect(w, h));
            player.prepareAsync();
        } catch (Throwable t) {
            status.setText("无法打开：" + t.getClass().getSimpleName());
            status.setVisibility(View.VISIBLE);
        }
    }

    /** 每 200ms 更新进度条 */
    private final Runnable progressTicker = new Runnable() {
        @Override public void run() {
            try {
                if (player != null && durationMs > 0) {
                int pos = player.getCurrentPosition();
                if (!userSeeking) {
                    int p = (int) ((long) pos * 1000 / durationMs);
                    seekBar.setProgress(Math.max(0, Math.min(1000, p)));
                }
                // 播放位置已经接近/越过目标点 → 说明 seek 完成了，收起提示
                if (seeking && Math.abs(pos - seekTargetMs) < 1500) {
                    seeking = false;
                    status.setVisibility(View.GONE);
                }
                    timeText.setText(formatMs(pos) + " / " + formatMs(durationMs));
                }
            } catch (Throwable ignored) {}
            ui.postDelayed(this, 200);
        }
    };

    private static String formatMs(int ms) {
        if (ms < 0) ms = 0;
        // 用总秒数统一拆分，避免出现 02:149 这种秒数不规整的显示
        long totalSec = ms / 1000L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** seek 看门狗：4 秒还没出画面就重试一次，5.5 秒放弃提示 */
    private void armSeekWatchdog() {
        ui.postDelayed(() -> {
            if (!seeking || player == null) return;
            // 第一次重试
            try { player.seekTo(seekTargetMs); } catch (Throwable ignored) {}
            ui.postDelayed(() -> {
                if (!seeking) return;
                // 仍未恢复：放弃等待，允许继续播放
                seeking = false;
                status.setVisibility(View.GONE);
                try { if (player != null && !player.isPlaying()) player.start(); }
                catch (Throwable ignored) {}
            }, 1500);
        }, 2500);
    }

    private void applyAspect(int vw, int vh) {
        if (vw <= 0 || vh <= 0 || root == null) return;
        int availW = root.getWidth();
        int availH = root.getHeight();
        if (availW <= 0 || availH <= 0) return;
        int outW, outH;
        if (availW * (long) vh <= availH * (long) vw) {
            outW = availW;
            outH = (int) ((long) availW * vh / vw);
        } else {
            outH = availH;
            outW = (int) ((long) availH * vw / vh);
        }
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        lp.width = outW;
        lp.height = outH;
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 文件名转成易读格式：
     *   2026-12-15_22-04-20_到_22-09-21.mp4  →  2026-12-15 22:04:20-22:09:21
     *   2026-12-15_21-33-51.mp4              →  2026-12-15 21:33:51
     */
    private static String prettyName(String name) {
        if (name == null || name.isEmpty()) return "录像回放";
        try {
            String base = name.endsWith(".mp4")
                    ? name.substring(0, name.length() - 4) : name;
            int idx = base.indexOf("_到_");
            if (idx > 0) {
                String startPart = base.substring(0, idx);
                String endPart = base.substring(idx + 3);
                int us = startPart.indexOf('_');
                String date = startPart.substring(0, us);
                String startTime = startPart.substring(us + 1);
                return date + " " + startTime.replace('-', ':')
                        + "-" + endPart.replace('-', ':');
            }
            int us = base.indexOf('_');
            if (us > 0) {
                return base.substring(0, us) + " "
                        + base.substring(us + 1).replace('-', ':');
            }
            return base;
        } catch (Throwable t) {
            return name;
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(progressTicker);
        try { if (player != null) { player.stop(); player.release(); } }
        catch (Throwable ignored) {}
        super.onDestroy();
    }
}
