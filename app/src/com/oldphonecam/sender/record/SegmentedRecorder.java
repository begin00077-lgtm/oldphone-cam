package com.oldphonecam.sender.record;

import android.media.MediaCodec;
import android.media.MediaMuxer;
import android.util.Log;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * H.264 + AAC 分段录像器（异步写入）。
 *
 * 关键设计：
 *   · 编码回调只做「拷贝 + 入队」，绝不在编码线程里做 IO，
 *     否则 MediaMuxer.writeSampleData 会阻塞编码，导致掉帧和 SPS 错乱
 *   · 独立线程消费队列写 MP4
 *   · 队列有上限，积压时丢弃（录像允许丢帧，实时画面不能卡）
 *   · 按用户时长分段，空间不足删最旧
 */
public class SegmentedRecorder {

    private static final String TAG = "Recorder";
    /** 录像根目录（相对外部存储），用户可用文件管理器直接看到 */
    private static final String VISIBLE_DIR = "Movies/OldPhoneCam";

    private static volatile SegmentedRecorder sActive;

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                SegmentedRecorder r = sActive;
                if (r != null) {
                    Log.i(TAG, "进程退出，收尾当前分段");
                    r.release();
                }
            }, "rec-shutdown"));
        } catch (Throwable ignored) {}
    }

    private static final long MIN_FREE_BYTES = 2L * 1024 * 1024 * 1024;
    private static final long CLEANUP_TARGET_BYTES = 4L * 1024 * 1024 * 1024;
    /** 队列上限：约 3 秒的视频帧，超出丢弃 */
    private static final int QUEUE_LIMIT = 90;

    private final File baseDir;
    private volatile int segmentMinutes;
    private volatile boolean enabled = true;

    private final BlockingQueue<Item> queue = new LinkedBlockingQueue<>(QUEUE_LIMIT);
    private Thread writer;
    private volatile boolean running = true;

    private MediaMuxer muxer;
    private File currentFile;
    private int videoTrack = -1;
    private int audioTrack = -1;
    private boolean muxerStarted;
    private long segmentStartMs;
    private long segmentFirstPtsUs;
    /** 本分段第一帧音频的时间戳，作为音频相对时间基准 */
    private long audioFirstPtsUs;

    private volatile byte[] videoSps;
    private volatile byte[] videoPps;
    private volatile byte[] audioCsd;
    private volatile int videoWidth = 1280;
    private volatile int videoHeight = 720;

    private final AtomicLong writtenFrames = new AtomicLong();
    private final AtomicLong droppedItems = new AtomicLong();
    private long audioFrameCount;

    /** 队列元素 */
    private static class Item {
        final byte[] data;
        final long ptsUs;
        final boolean video;
        final boolean key;
        Item(byte[] d, long p, boolean v, boolean k) {
            data = d; ptsUs = p; video = v; key = k;
        }
    }

    public SegmentedRecorder(File storageRoot, int segmentMinutes) {
        this.baseDir = new File(android.os.Environment.getExternalStorageDirectory(),
                VISIBLE_DIR);
        this.segmentMinutes = segmentMinutes;
        if (!baseDir.exists()) baseDir.mkdirs();
        sActive = this;
        migrateOldNames();
        writer = new Thread(this::loop, "rec-writer");
        writer.setPriority(Thread.MIN_PRIORITY);   // 让出 CPU 给编码
        writer.start();
        startFastStartWorker();
        Log.i(TAG, "录像目录 " + baseDir.getAbsolutePath()
                + "，分段 " + segmentMinutes + " 分钟");
    }

    public void setEnabled(boolean on) {
        enabled = on;
        if (!on) {
            // 关闭时清空队列并收尾当前文件
            queue.clear();
            postClose();
        }
    }

    public boolean isEnabled() { return enabled; }

    public void setVideoSize(int w, int h) {
        this.videoWidth = w;
        this.videoHeight = h;
    }

    /** 运行时修改分段时长，下一个分段生效。 */
    public void setSegmentMinutes(int m) {
        if (m <= 0) return;
        this.segmentMinutes = m;
        Log.i(TAG, "分段时长改为 " + m + " 分钟（下一段生效）");
    }

    public void setVideoConfig(byte[] sps, byte[] pps) {
        this.videoSps = sps;
        this.videoPps = pps;
    }

    public void setAudioConfig(byte[] csd) {
        this.audioCsd = csd;
    }

    /** 视频帧入队（调用方已拷出数据，此处不再阻塞）。 */
    public void writeVideo(byte[] annexB, boolean isKey, long ptsUs) {
        if (!enabled || annexB == null || annexB.length == 0) return;
        if (!queue.offer(new Item(annexB, ptsUs, true, isKey))) {
            droppedItems.incrementAndGet();
        }
    }

    /** 音频帧入队。 */
    public void writeAudio(byte[] aac, long ptsUs, boolean isConfig) {
        if (!enabled || aac == null || aac.length == 0) return;
        if (isConfig) {
            audioCsd = aac;
            return;
        }
        if (!queue.offer(new Item(aac, ptsUs, false, true))) {
            droppedItems.incrementAndGet();
        }
    }

    private void postClose() {
        try {
            queue.offer(new Item(new byte[0], 0, true, false));
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- 写线程

    private void loop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                Item it = queue.poll(200, TimeUnit.MILLISECONDS);
                if (it == null) continue;
                if (it.data.length == 0) {
                    // 关闭信号
                    closeCurrent();
                    continue;
                }
                handleItem(it, info);
            } catch (Throwable t) {
                Log.w(TAG, "写线程异常", t);
            }
        }
        closeCurrent();
        Log.i(TAG, "录像线程退出，已写 " + writtenFrames.get()
                + " 帧，丢弃 " + droppedItems.get() + " 项");
    }

    private void handleItem(Item it, MediaCodec.BufferInfo info) {
        long now = System.currentTimeMillis();

        if (it.video) {
            // 分段切分
            if (muxer != null && it.key
                    && now - segmentStartMs >= segmentMinutes * 60_000L) {
                Log.i(TAG, "分段到达 " + segmentMinutes + " 分钟，切分");
                closeCurrent();
            }
            if (muxer == null) {
                if (!it.key) return;
                if (!openNewSegment(it.ptsUs)) return;
            }
        } else {
            if (muxer == null) return;
        }

        if (!muxerStarted && !tryStartMuxer()) return;

        int track = it.video ? videoTrack : audioTrack;
        if (track < 0) return;

        long pts;
        if (it.video) {
            pts = Math.max(0, it.ptsUs - segmentFirstPtsUs);
        } else {
            // 音频也用编码器给的绝对时间戳，减去同一基准，
            // 否则音频从 0 起算、视频从 segmentFirstPtsUs 起算，
            // 两个轨道原点不一致会让 MP4 时长被拉长（实测 5 分钟显示成 10 分钟）
            if (audioFirstPtsUs == 0 && it.ptsUs > 0) {
                audioFirstPtsUs = it.ptsUs;   // 记住本分段第一帧音频时间
            }
            if (it.ptsUs > 0 && audioFirstPtsUs > 0) {
                pts = Math.max(0, it.ptsUs - audioFirstPtsUs);
            } else {
                // 没有有效时间戳时才退回按帧数推算
                pts = (long) (audioFrameCount * (1024.0 / 48000.0 * 1_000_000));
            }
            audioFrameCount++;
        }

        try {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(it.data.length);
            buf.put(it.data);
            buf.position(0);
            info.offset = 0;
            info.size = it.data.length;
            info.presentationTimeUs = pts;
            info.flags = it.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            muxer.writeSampleData(track, buf, info);
            writtenFrames.incrementAndGet();
        } catch (Throwable t) {
            // 音频写失败不致命
            if (it.video) Log.w(TAG, "写视频失败", t);
        }
    }

    private boolean openNewSegment(long ptsUs) {
        try {
            ensureSpace();
            String name = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
                    .format(new Date()) + ".mp4";
            currentFile = new File(baseDir, name);
            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            videoTrack = -1;
            audioTrack = -1;
            muxerStarted = false;
            segmentFirstPtsUs = ptsUs;
            segmentStartMs = System.currentTimeMillis();
            audioFrameCount = 0;
            audioFirstPtsUs = 0;
            Log.i(TAG, "开始新分段 " + name);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "创建分段失败", t);
            muxer = null;
            return false;
        }
    }

    private boolean tryStartMuxer() {
        try {
            if (muxer == null) return false;
            if (videoTrack < 0 && videoSps != null && videoPps != null) {
                android.media.MediaFormat fmt = android.media.MediaFormat.createVideoFormat(
                        "video/avc", videoWidth, videoHeight);
                fmt.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(withStartCode(videoSps)));
                fmt.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(withStartCode(videoPps)));
                videoTrack = muxer.addTrack(fmt);
            }
            if (audioTrack < 0 && audioCsd != null) {
                android.media.MediaFormat fmt = android.media.MediaFormat.createAudioFormat(
                        "audio/mp4a-latm", 48000, 1);
                fmt.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(audioCsd));
                audioTrack = muxer.addTrack(fmt);
            }
            if (videoTrack >= 0 && audioTrack >= 0) {
                muxer.start();
                muxerStarted = true;
                return true;
            }
            // 音频还没就绪：只有视频也能先录
            if (videoTrack >= 0 && audioCsd == null) {
                muxer.start();
                muxerStarted = true;
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "启动 muxer 失败", t);
        }
        return false;
    }

    private void closeCurrent() {
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
                File done = currentFile;
                // 改名成时间区间：2026-12-15_21-33-51_到_21-38-54.mp4
                if (done != null && done.exists() && segmentStartMs > 0) {
                    try {
                        SimpleDateFormat df =
                                new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US);
                        String start = df.format(new Date(segmentStartMs));
                        String end = df.format(new Date(System.currentTimeMillis()));
                        // 结束时间只保留时分秒
                        String endShort = end.substring(end.indexOf('_') + 1);
                        File renamed = new File(baseDir,
                                start + "_到_" + endShort + ".mp4");
                        if (done.renameTo(renamed)) {
                            done = renamed;
                        }
                    } catch (Throwable ignored) {}
                }
                Log.i(TAG, "分段完成 " + (done == null ? "" : done.getName()));
                // 把 moov 前移，使在线播放可以边加载边看
                if (done != null && done.exists()) {
                    fastStartQueue.offer(done);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "关闭分段异常", t);
        }
        muxer = null;
        muxerStarted = false;
        videoTrack = -1;
        audioTrack = -1;
        currentFile = null;
    }

    /** Fast Start 待处理队列 */
    private final BlockingQueue<File> fastStartQueue =
            new LinkedBlockingQueue<>(8);
    private Thread fastStartWorker;

    private void startFastStartWorker() {
        if (fastStartWorker != null) return;
        fastStartWorker = new Thread(() -> {
            while (running || !fastStartQueue.isEmpty()) {
                try {
                    File f = fastStartQueue.poll(500, TimeUnit.MILLISECONDS);
                    if (f == null) continue;
                    if (!f.exists()) continue;
                    Log.i(TAG, "开始 Fast Start 处理 " + f.getName());
                    boolean ok = Mp4FastStart.convert(f);
                    Log.i(TAG, "Fast Start " + (ok ? "成功" : "失败") + " " + f.getName());
                } catch (Throwable t) {
                    Log.w(TAG, "Fast Start 异常", t);
                }
            }
        }, "rec-faststart");
        fastStartWorker.setPriority(Thread.MIN_PRIORITY);
        fastStartWorker.start();
    }

    // ---------------------------------------------------------------- 空间

    private void ensureSpace() {
        try {
            long free = baseDir.getUsableSpace();
            if (free > MIN_FREE_BYTES) return;
            Log.w(TAG, "空间不足（剩余 " + (free / 1024 / 1024) + "MB），清理旧录像");
            File[] files = baseDir.listFiles((d, n) -> n.endsWith(".mp4"));
            if (files == null || files.length == 0) return;
            java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            long need = CLEANUP_TARGET_BYTES - free;
            long freed = 0;
            for (File f : files) {
                if (currentFile != null && f.equals(currentFile)) continue;
                long size = f.length();
                if (f.delete()) {
                    freed += size;
                    Log.i(TAG, "删除旧录像 " + f.getName());
                    if (freed >= need) break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "空间清理失败", t);
        }
    }

    public java.util.List<File> listRecordings() {
        java.util.List<File> out = new java.util.ArrayList<>();
        File[] files = baseDir.listFiles((d, n) -> n.endsWith(".mp4"));
        if (files == null) return out;
        java.util.Arrays.sort(files,
                (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        // 排除正在写入的分段。
        // 两种判据并用：文件名匹配当前分段，或文件尚未写出 moov 索引。
        File writing = currentFile;
        String writingPath = writing == null ? null : writing.getAbsolutePath();
        for (File f : files) {
            if (writingPath != null && f.getAbsolutePath().equals(writingPath)) {
                continue;
            }
            // 还没有 moov 说明仍在录制中（MediaMuxer 只在 stop 时写索引）
            if (!hasMoov(f)) {
                continue;
            }
            out.add(f);
        }
        return out;
    }

    /**
     * 快速判断 MP4 是否已有 moov 索引。
     * 只扫描顶层 box 头，不做完整解析，开销很小。
     */
    /**
     * 把旧格式文件名（只有开始时间）补成时间区间。
     *
     * 旧：2026-12-15_21-38-54.mp4
     * 新：2026-12-15_21-38-54_到_21-43-51.mp4
     *
     * 结束时间无法从旧文件得知，用「文件修改时间」近似（即最后写入时刻）。
     * 启动时跑一次，失败不影响录制。
     */
    private void migrateOldNames() {
        try {
            File[] files = baseDir.listFiles((d, n) -> n.endsWith(".mp4"));
            if (files == null) return;
            SimpleDateFormat df =
                    new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US);
            int renamed = 0;
            for (File f : files) {
                String name = f.getName();
                if (name.contains("_到_")) continue;      // 已是新格式
                String base = name.substring(0, name.length() - 4);
                int us = base.indexOf('_');
                if (us <= 0) continue;                    // 不像我们的命名
                String datePart = base.substring(0, us);  // 2026-12-15
                String startTime = base.substring(us + 1); // 21-38-54
                // 用文件修改时间当作结束时间
                String endFull = df.format(new Date(f.lastModified()));
                int eus = endFull.indexOf('_');
                if (eus <= 0) continue;
                String endTime = endFull.substring(eus + 1);  // 21-43-51
                if (endTime.compareTo(startTime) < 0) continue;
                File target = new File(baseDir,
                        datePart + "_" + startTime + "_到_" + endTime + ".mp4");
                if (target.exists()) continue;
                if (f.renameTo(target)) renamed++;
            }
            if (renamed > 0) {
                Log.i(TAG, "旧文件名已迁移为时间区间格式: " + renamed + " 个");
            }
        } catch (Throwable t) {
            Log.w(TAG, "文件名迁移失败", t);
        }
    }

    private static boolean hasMoov(File f) {
        java.io.RandomAccessFile raf = null;
        try {
            long len = f.length();
            if (len < 16) return false;
            raf = new java.io.RandomAccessFile(f, "r");
            long pos = 0;
            byte[] hdr = new byte[16];
            int guard = 0;
            while (pos + 8 <= len && guard++ < 64) {
                raf.seek(pos);
                if (raf.read(hdr, 0, 8) < 8) break;
                long size = ((long) (hdr[0] & 0xFF) << 24)
                        | ((hdr[1] & 0xFF) << 16)
                        | ((hdr[2] & 0xFF) << 8)
                        | (hdr[3] & 0xFF);
                String type = new String(hdr, 4, 4, "US-ASCII");
                if ("moov".equals(type)) return true;
                if (size == 1) {
                    raf.seek(pos + 8);
                    if (raf.read(hdr, 0, 8) < 8) break;
                    size = 0;
                    for (int i = 0; i < 8; i++) size = (size << 8) | (hdr[i] & 0xFF);
                } else if (size == 0) {
                    size = len - pos;
                }
                if (size < 8) break;
                pos += size;
            }
            // 末尾也可能有 moov，扫最后 4KB
            long tail = Math.max(0, len - 4096);
            raf.seek(tail);
            byte[] buf = new byte[(int) (len - tail)];
            raf.readFully(buf);
            for (int i = 0; i + 4 <= buf.length; i++) {
                if (buf[i] == 'm' && buf[i + 1] == 'o'
                        && buf[i + 2] == 'o' && buf[i + 3] == 'v') return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    public long getWrittenFrames() { return writtenFrames.get(); }
    public long getDroppedItems() { return droppedItems.get(); }

    public String getStatusText() {
        int n = listRecordings().size();
        long total = 0;
        for (File f : listRecordings()) total += f.length();
        return n + " 个录像 · "
                + String.format(Locale.US, "%.1f", total / 1024.0 / 1024 / 1024) + " GB";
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

    public void release() {
        running = false;
        postClose();
        try { if (writer != null) writer.join(3000); } catch (Throwable ignored) {}
        closeCurrent();
        if (sActive == this) sActive = null;
    }
}
