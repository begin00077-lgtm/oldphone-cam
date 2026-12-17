package com.oldphonecam.viewer;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下载管理器（单例，跨页面存活）。
 *
 * 解决的问题：
 *   · 切到别的页签再回来，下载进度不丢
 *   · 后台继续下载
 *   · 下载中可暂停 / 继续
 *   · 已下载的文件，按钮显示灰色
 *   · 文件被用户从相册/文件管理删掉后，按钮自动恢复可下载
 *
 * 机制：
 *   · 正在下载的任务存在内存 Map 里，Activity 重建也不丢（单例）
 *   · 已下载记录存在 SharedPreferences，记录文件名 + 大小
 *   · 每次刷新列表时校验文件是否还存在，不存在就清掉记录
 */
public class DownloadManager {

    private static final String TAG = "DownloadMgr";
    private static final String PREF = "downloaded_files";

    public static final int STATE_IDLE = 0;       // 未下载
    public static final int STATE_WAIT = 1;       // 排队
    public static final int STATE_RUNNING = 2;    // 下载中
    public static final int STATE_PAUSED = 3;     // 已暂停
    public static final int STATE_DONE = 4;       // 已完成
    public static final int STATE_FAILED = 5;     // 失败

    /** 一个下载任务 */
    public static class Task {
        public String name;
        public String url;
        public long total;          // 总字节，-1 未知
        public long got;            // 已下载字节
        public int state = STATE_WAIT;
        public File target;
        public volatile boolean pauseRequested;
        public volatile boolean cancelRequested;
        public Thread worker;

        public int percent() {
            if (state == STATE_DONE) return 100;
            if (total <= 0) return -1;
            return (int) Math.min(99, got * 100 / total);
        }
    }

    private static DownloadManager instance;

    public static synchronized DownloadManager get(Context ctx) {
        if (instance == null) instance = new DownloadManager(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<Runnable> listeners = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<Runnable, Boolean>());

    private DownloadManager(Context c) {
        this.ctx = c;
    }

    /** 注册界面刷新回调 */
    public void addListener(Runnable r) {
        if (r != null) listeners.add(r);
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }

    private void notifyAll0() {
        ui.removeCallbacks(notifyRunnable);
        ui.post(notifyRunnable);
    }

    private final Runnable notifyRunnable = () -> {
        for (Runnable r : new java.util.ArrayList<>(listeners)) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    };

    // ================= 下载目录与已下载记录 =================

    public static File downloadDir() {
        File d = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), "OldPhoneCam");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 记录文件已下载（用 文件名 -> 字节数） */
    private void markDownloaded(String name, long size) {
        prefs().edit().putLong(name, size).apply();
    }

    /** 该文件是否已下载且文件仍在 */
    public boolean isDownloaded(String name) {
        long expect = prefs().getLong(name, -1);
        if (expect < 0) return false;
        File f = findDownloaded(name);
        if (f == null) {
            // 文件被删了，清掉记录
            prefs().edit().remove(name).apply();
            return false;
        }
        return true;
    }

    /**
     * 在下载目录里找文件。
     * 兼容重名副本（xxx(1).mp4）与实际写入大小（可能因压缩/截断略有差异）。
     */
    private File findDownloaded(String name) {
        File dir = downloadDir();
        File exact = new File(dir, name);
        if (exact.exists() && exact.length() > 0) return exact;
        // 查找 xxx(1).mp4 这类副本
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        File[] all = dir.listFiles();
        if (all != null) {
            for (File f : all) {
                String n = f.getName();
                if (n.startsWith(base + "(") && n.endsWith(")" + ext)) {
                    return f;
                }
            }
        }
        return null;
    }

    /** 清理所有记录中已不存在的文件（供刷新时调用） */
    public void pruneMissing() {
        SharedPreferences p = prefs();
        Map<String, ?> all = p.getAll();
        SharedPreferences.Editor e = null;
        for (String name : all.keySet()) {
            if (findDownloaded(name) == null) {
                if (e == null) e = p.edit();
                e.remove(name);
                Log.i(TAG, "文件已不存在，恢复可下载: " + name);
            }
        }
        if (e != null) e.apply();
    }

    // ================= 任务状态查询 =================

    public Task getTask(String name) {
        return tasks.get(name);
    }

    /** 综合状态：优先返回进行中的任务状态，其次看是否已下载 */
    public int stateOf(String name) {
        Task t = tasks.get(name);
        if (t != null) {
            if (t.state == STATE_DONE) {
                return STATE_DONE;
            }
            return t.state;
        }
        return isDownloaded(name) ? STATE_DONE : STATE_IDLE;
    }

    public int percentOf(String name) {
        Task t = tasks.get(name);
        if (t == null) return isDownloaded(name) ? 100 : -1;
        return t.percent();
    }

    // ================= 开始 / 暂停 / 继续 =================

    public void start(String url, String name) {
        Task existing = tasks.get(name);
        if (existing != null) {
            if (existing.state == STATE_PAUSED) resume(name);
            return;
        }
        if (isDownloaded(name)) return;

        Task t = new Task();
        t.name = name;
        t.url = url;
        t.state = STATE_WAIT;
        tasks.put(name, t);
        notifyAll0();

        t.worker = new Thread(() -> run(t), "dl-" + name);
        t.worker.setDaemon(true);
        t.worker.start();
    }

    public void pause(String name) {
        Task t = tasks.get(name);
        if (t == null || t.state != STATE_RUNNING) return;
        t.pauseRequested = true;
        t.state = STATE_PAUSED;
        notifyAll0();
    }

    public void resume(String name) {
        Task t = tasks.get(name);
        if (t == null || t.state != STATE_PAUSED) return;
        t.pauseRequested = false;
        t.state = STATE_RUNNING;
        notifyAll0();
        t.worker = new Thread(() -> run(t), "dl-" + name);
        t.worker.setDaemon(true);
        t.worker.start();
    }

    /** 取消并删除临时文件 */
    public void cancel(String name) {
        Task t = tasks.get(name);
        if (t == null) return;
        t.cancelRequested = true;
        t.pauseRequested = false;
        tasks.remove(name);
        try {
            File part = new File(downloadDir(), t.name + ".part");
            if (part.exists()) part.delete();
        } catch (Throwable ignored) {}
        notifyAll0();
    }

    // ================= 下载主循环（支持断点续传） =================

    private void run(Task t) {
        HttpURLConnection c = null;
        RandomAccessFile raf = null;
        try {
            File dir = downloadDir();
            File part = new File(dir, t.name + ".part");

            t.state = STATE_RUNNING;
            notifyAll0();

            long startFrom = part.exists() ? part.length() : 0;
            if (t.got == 0) t.got = startFrom;

            c = (HttpURLConnection) new URL(t.url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(30000);
            if (startFrom > 0) {
                c.setRequestProperty("Range", "bytes=" + startFrom + "-");
            }
            c.connect();
            int code = c.getResponseCode();

            if (startFrom > 0 && code == 200) {
                // 服务端不支持 Range，只能从头开始
                startFrom = 0;
                t.got = 0;
                if (part.exists()) part.delete();
            } else if (code != 200 && code != 206) {
                throw new IllegalStateException("HTTP " + code);
            }

            long total = c.getContentLength();
            if (total > 0) {
                t.total = total + startFrom;
            } else {
                String cr = c.getHeaderField("Content-Range");
                if (cr != null && cr.contains("/")) {
                    try { t.total = Long.parseLong(cr.substring(cr.indexOf('/') + 1)); }
                    catch (Throwable ignored) {}
                }
            }

            raf = new RandomAccessFile(part, startFrom > 0 ? "rw" : "rw");
            raf.seek(startFrom);

            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[64 * 1024];
            long lastNotify = 0;

            while (true) {
                if (t.cancelRequested) {
                    return;
                }
                if (t.pauseRequested) {
                    // 暂停：保留 .part 文件，下次续传
                    break;
                }
                int n = in.read(buf);
                if (n <= 0) break;
                raf.write(buf, 0, n);
                t.got += n;
                long now = System.currentTimeMillis();
                if (now - lastNotify > 200) {
                    lastNotify = now;
                    notifyAll0();
                }
            }
            in.close();
            raf.close();
            raf = null;

            if (t.cancelRequested) {
                part.delete();
                return;
            }
            if (t.pauseRequested) {
                t.state = STATE_PAUSED;
                notifyAll0();
                return;
            }

            // 完成后改名为正式文件
            File out = uniqueFile(dir, t.name);
            if (part.renameTo(out)) {
                t.target = out;
                t.state = STATE_DONE;
                t.total = t.got;
                markDownloaded(t.name, t.got);
                notifyMedia(out);
                tasks.remove(t.name);
                Log.i(TAG, "下载完成 " + t.name + " -> " + out.getAbsolutePath());
            } else {
                t.state = STATE_FAILED;
            }
            notifyAll0();

        } catch (Throwable e) {
            Log.w(TAG, "下载失败 " + t.name, e);
            if (!t.cancelRequested) {
                t.state = t.pauseRequested ? STATE_PAUSED : STATE_FAILED;
            }
            notifyAll0();
        } finally {
            try { if (raf != null) raf.close(); } catch (Throwable ignored) {}
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void notifyMedia(File f) {
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.Video.Media.DATA, f.getAbsolutePath());
            ctx.getContentResolver().insert(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        } catch (Throwable ignored) {}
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
        return new File(dir, System.currentTimeMillis() + ext);
    }

    /** 有多少任务正在进行 */
    public int runningCount() {
        int n = 0;
        for (Task t : tasks.values()) {
            if (t.state == STATE_RUNNING || t.state == STATE_WAIT) n++;
        }
        return n;
    }

    /** 所有进行中的任务名 */
    public java.util.List<String> activeNames() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Task t : tasks.values()) out.add(t.name);
        return out;
    }
}
