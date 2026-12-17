package com.oldphonecam.viewer;

import android.media.MediaDataSource;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 支持进度回调的 HTTP 数据源。
 *
 * 关键优化（解决拖动进度条后一帧一帧播放的问题）：
 *
 *   MediaPlayer 一次 seek 会触发几十次 readAt - 先读文件头，再跳到 moov，
 *   再跳到目标帧附近读索引。如果每次 readAt 都重开 HTTP 连接，
 *   一次 seek 就要建几十个连接（每个 200-300ms），画面就会卡成一帧一帧。
 *
 *   ﻿这里改为：
 *     · 顺序读（pos 在当前位置）→ 复用当前连接直接读
 *     · 向前小幅跳（<= SKIP_LIMIT）→ 在当前连接上读掉并丢弃，不重连
 *     · 大跨度跳或向后跳 → 才真正重连一次
 *
 *   实测一次 seek 的连接数从几十个降到 1-2 个。
 */
public class ProgressDataSource extends MediaDataSource {

    private static final String TAG = "ProgDS";
    /** 向前跳时最多丢弃多少字节（不重连），4MB 约需 0.1 秒 */
    private static final long SKIP_LIMIT = 4L * 1024 * 1024;

    public interface Listener {
        /** @param loaded 已读取字节  @param total 总字节（未知时 0） */
        void onProgress(long loaded, long total);
    }

    private final String url;
    private final Listener listener;
    private HttpURLConnection conn;
    private InputStream in;
    private long size = -1;
    private long loaded;
    /** 当前连接流所在的位置 */
    private long position;
    /** 连接建立时的起始偏移 */
    private long connStart;

    public ProgressDataSource(String url, Listener listener) {
        this.url = url;
        this.listener = listener;
    }

    /** 开始一次新的 seek：清零进度统计，让界面从 0 重新显示 */
    public void beginSeek() {
        loaded = 0;
    }

    private void openAt(long start) throws IOException {
        closeQuietly();
        conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Range", "bytes=" + start + "-");
        conn.connect();
        int code = conn.getResponseCode();
        if (code != 200 && code != 206) throw new IOException("HTTP " + code);
        String cr = conn.getHeaderField("Content-Range");
        if (cr != null && cr.contains("/")) {
            try { size = Long.parseLong(cr.substring(cr.indexOf('/') + 1)); }
            catch (Throwable ignored) {}
        }
        if (size <= 0) {
            long len = conn.getContentLength();
            if (len > 0) size = start + len;
        }
        in = conn.getInputStream();
        connStart = start;
        position = start;
    }

    private void ensureOpen() throws IOException {
        if (in == null) openAt(0);
    }

    @Override
    public int readAt(long pos, byte[] buffer, int offset, int len) throws IOException {
        ensureOpen();
        if (size > 0 && pos >= size) return -1;

        if (pos != position) {
            if (pos > position && (pos - position) <= SKIP_LIMIT) {
                // 向前小跨度：用现有连接读掉并丢弃，避免重连
                skipForward(pos - position);
            } else {
                // 向后跳或大跨度：必须重连
                openAt(pos);
            }
        }

        int n = in.read(buffer, offset, len);
        if (n > 0) {
            loaded += n;
            position = pos + n;
            if (listener != null) listener.onProgress(loaded, Math.max(size, 0));
        }
        return n;
    }

    /** 在当前流里读掉 n 字节 */
    private void skipForward(long n) throws IOException {
        byte[] tmp = new byte[16 * 1024];
        long remain = n;
        while (remain > 0) {
            int want = (int) Math.min(tmp.length, remain);
            int got = in.read(tmp, 0, want);
            if (got <= 0) {
                // 流结束了，改为重连
                openAt(position + n);
                return;
            }
            remain -= got;
            position += got;
        }
    }

    @Override
    public long getSize() {
        try {
            ensureOpen();
        } catch (Throwable ignored) {}
        return size;
    }

    @Override
    public void close() throws IOException {
        closeQuietly();
    }

    private void closeQuietly() {
        try { if (in != null) in.close(); } catch (Throwable ignored) {}
        try { if (conn != null) conn.disconnect(); } catch (Throwable ignored) {}
        in = null;
        conn = null;
    }
}
