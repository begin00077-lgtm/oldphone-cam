package com.oldphonecam.viewer;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 带圆形进度条的下载器。
 *
 * 弹出一个浮层，每个文件一个圆形进度，实时显示百分比。
 * 下载完成后自动保存到相册目录。
 */
public class DownloadProgressView extends FrameLayout {

    /** 下载进度回调 */
    public interface ProgressListener {
        /**
         * @param pct    百分比，-1 表示未知
         * @param done   完成
         * @param failed 失败
         */
        void onProgress(int pct, boolean done, boolean failed);
    }

    /**
     * 下载到相册目录，带进度回调。
     * 供列表行内使用：按钮原地变成圆圈进度。
     */
    public static void downloadToAlbum(Context ctx, String url, String name,
                                       ProgressListener listener) {
        new Thread(() -> {
            HttpURLConnection c = null;
            FileOutputStream fo = null;
            InputStream in = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Range", "bytes=0-");
                c.connect();
                int code = c.getResponseCode();
                if (code != 200 && code != 206) {
                    throw new IllegalStateException("HTTP " + code);
                }
                long total = c.getContentLength();
                if (total <= 0) {
                    String cr = c.getHeaderField("Content-Range");
                    if (cr != null && cr.contains("/")) {
                        try { total = Long.parseLong(cr.substring(cr.indexOf('/') + 1)); }
                        catch (Throwable ignored) {}
                    }
                }

                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES), "OldPhoneCam");
                if (!dir.exists()) dir.mkdirs();
                File out = uniqueFile(dir, name);

                in = c.getInputStream();
                fo = new FileOutputStream(out);
                byte[] buf = new byte[64 * 1024];
                long got = 0;
                int n;
                long last = 0;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    got += n;
                    long now = System.currentTimeMillis();
                    if (now - last > 150) {
                        last = now;
                        final int pct = total > 0 ? (int) (got * 100 / total) : -1;
                        listener.onProgress(pct, false, false);
                    }
                }
                fo.flush();

                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.DATA, out.getAbsolutePath());
                    ctx.getContentResolver().insert(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                } catch (Throwable ignored) {}

                listener.onProgress(100, true, false);
            } catch (Throwable t) {
                listener.onProgress(-1, false, true);
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignored) {}
                try { if (fo != null) fo.close(); } catch (Throwable ignored) {}
                try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
            }
        }, "dl-" + name).start();
    }

    private final List<Item> items = new ArrayList<>();
    private final LinearLayout list;
    private final TextView title;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private int finished;
    private Runnable onAllDone;

    private static class Item {
        String name;
        String url;
        CircleProgress circle;
        TextView label;
        boolean done;
        boolean failed;
    }

    public DownloadProgressView(Context ctx) {
        super(ctx);
        setBackgroundColor(0xCC000000);
        setClickable(true);

        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ViewerActivity.roundedStroke(0xFF1B2230, 0xFF2F3B4D, dp(16)));
        panel.setPadding(dp(18), dp(16), dp(18), dp(16));

        title = new TextView(ctx);
        title.setText("下载中…");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(0, 0, 0, dp(12));
        panel.addView(title);

        android.widget.ScrollView sv = new android.widget.ScrollView(ctx);
        list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.weight = 1f;
        panel.addView(sv, slp);

        LayoutParams plp = new LayoutParams(
                (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.82f),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER;
        addView(panel, plp);
    }

    /** 添加一个下载任务 */
    public void add(String url, String name) {
        Item it = new Item();
        it.url = url;
        it.name = name;

        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        it.circle = new CircleProgress(getContext());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(44), dp(44));
        clp.rightMargin = dp(12);
        row.addView(it.circle, clp);

        LinearLayout info = new LinearLayout(getContext());
        info.setOrientation(LinearLayout.VERTICAL);
        TextView nm = new TextView(getContext());
        nm.setText(pretty(name));
        nm.setTextColor(0xFFE9EFF7);
        nm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        nm.setSingleLine(true);
        info.addView(nm);
        it.label = new TextView(getContext());
        it.label.setText("等待中");
        it.label.setTextColor(0xFF8494A8);
        it.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        info.addView(it.label);
        row.addView(info, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        list.addView(row);
        items.add(it);
        startDownload(it);
    }

    private void startDownload(Item it) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(it.url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Range", "bytes=0-");
                c.connect();
                int code = c.getResponseCode();
                if (code != 200 && code != 206) throw new IllegalStateException("HTTP " + code);
                long total = c.getContentLength();
                if (total <= 0) {
                    String cr = c.getHeaderField("Content-Range");
                    if (cr != null && cr.contains("/")) {
                        try { total = Long.parseLong(cr.substring(cr.indexOf('/') + 1)); }
                        catch (Throwable ignored) {}
                    }
                }

                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES), "OldPhoneCam");
                if (!dir.exists()) dir.mkdirs();
                File out = uniqueFile(dir, it.name);

                InputStream in = c.getInputStream();
                FileOutputStream fo = new FileOutputStream(out);
                byte[] buf = new byte[64 * 1024];
                long got = 0;
                int n;
                long lastUpdate = 0;
                final long ftotal = total;
                final File fout = out;
                final HttpURLConnection fc = c;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    got += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUpdate > 120) {
                        lastUpdate = now;
                        final int pct = ftotal > 0 ? (int) (got * 100 / ftotal) : -1;
                        final long fgot = got;
                        ui.post(() -> {
                            it.circle.setProgress(pct);
                            it.label.setText(pct >= 0 ? pct + "%" : fmt(fgot));
                        });
                    }
                }
                fo.flush();
                fo.close();
                in.close();
                fc.disconnect();

                // 通知相册
                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.DATA, fout.getAbsolutePath());
                    getContext().getContentResolver().insert(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                } catch (Throwable ignored) {}

                ui.post(() -> {
                    it.done = true;
                    it.circle.setProgress(100);
                    it.label.setText("已完成");
                    it.label.setTextColor(0xFF22C55E);
                    tick();
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    it.failed = true;
                    it.label.setText("失败");
                    it.label.setTextColor(0xFFEF4444);
                    tick();
                });
            }
        }, "dl-" + it.name).start();
    }

    private void tick() {
        finished++;
        title.setText("下载中 " + finished + " / " + items.size());
        if (finished >= items.size()) {
            int ok = 0;
            for (Item i : items) if (i.done) ok++;
            title.setText("完成 " + ok + " / " + items.size());
            title.setTextColor(0xFF22C55E);
            ui.postDelayed(() -> {
                if (onAllDone != null) onAllDone.run();
                removeSelf();
            }, 1500);
        }
    }

    public void setOnAllDone(Runnable r) { onAllDone = r; }

    private void removeSelf() {
        ViewGroup p = (ViewGroup) getParent();
        if (p != null) p.removeView(this);
    }

    private static String fmt(long bytes) {
        if (bytes > 1024 * 1024) return String.format(java.util.Locale.US,
                "%.1f MB", bytes / 1024.0 / 1024);
        return (bytes / 1024) + " KB";
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, base + "(" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return f;
    }

    private static String pretty(String name) {
        if (name == null) return "录像";
        String base = name.endsWith(".mp4") ? name.substring(0, name.length() - 4) : name;
        int idx = base.indexOf("_到_");
        if (idx > 0) {
            String s = base.substring(0, idx);
            String e = base.substring(idx + 3);
            int us = s.indexOf('_');
            if (us > 0) {
                return s.substring(0, us) + " " + s.substring(us + 1).replace('-', ':')
                        + "-" + e.replace('-', ':');
            }
        }
        return base;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 圆形进度条：外圈轨道 + 弧形进度 + 中心百分比 */
    public static class CircleProgress extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private int progress = -1;   // -1 表示不确定，显示转圈
        private float angle;
        private boolean paused;

        /** 暂停态：进度条变暗，中心显示暂停符号 */
        public void setPaused(boolean p) {
            paused = p;
            bar.setColor(p ? 0xFF6B7280 : 0xFF3B82F6);
            invalidate();
        }

        public CircleProgress(Context ctx) {
            super(ctx);
            // 必须可点击，否则事件会穿透到整行触发播放
            setClickable(true);
            setFocusable(false);
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(dp(4));
            track.setColor(0xFF2F3B4D);
            bar.setStyle(Paint.Style.STROKE);
            bar.setStrokeWidth(dp(4));
            bar.setStrokeCap(Paint.Cap.ROUND);
            bar.setColor(0xFF3B82F6);
            text.setColor(0xFFFFFFFF);
            text.setTextSize(dp(11));
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.DEFAULT_BOLD);
        }

        public void setProgress(int p) {
            progress = p;
            invalidate();
        }

        /** 不确定进度时转圈动画 */
        public void spin() {
            angle = (angle + 12) % 360;
            invalidate();
            postDelayed(this::spin, 40);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            float inset = dp(4);
            float size = Math.min(w, h) - inset * 2;
            oval.set((w - size) / 2, (h - size) / 2, (w + size) / 2, (h + size) / 2);

            c.drawArc(oval, 0, 360, false, track);

            float sweep;
            if (progress < 0) {
                sweep = 90;
                c.drawArc(oval, angle, sweep, false, bar);
                return;
            }
            sweep = 360f * progress / 100f;
            if (sweep > 0) c.drawArc(oval, -90, sweep, false, bar);

            if (paused) {
                // 中心画暂停符号
                float cx = w / 2f, cy = h / 2f;
                float bw = dp(2.5f), bh = dp(9), gap = dp(2);
                Paint pz = new Paint(Paint.ANTI_ALIAS_FLAG);
                pz.setColor(0xFFFFFFFF);
                c.drawRect(cx - gap - bw, cy - bh / 2, cx - gap, cy + bh / 2, pz);
                c.drawRect(cx + gap, cy - bh / 2, cx + gap + bw, cy + bh / 2, pz);
                return;
            }
            String t = progress + "%";
            float ty = h / 2f - (text.descent() + text.ascent()) / 2f;
            c.drawText(t, w / 2f, ty, text);
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }
}
