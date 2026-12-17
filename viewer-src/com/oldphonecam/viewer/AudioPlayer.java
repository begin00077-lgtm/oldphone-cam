package com.oldphonecam.viewer;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * AAC 音频播放器。
 *
 * 链路：UDP 收到 AAC 帧 -> MediaCodec 解码 -> AudioTrack 播放
 *
 * 低延迟设计：
 *   - 队列上限 20 帧，积压时丢弃旧帧
 *   - AudioTrack 用 STREAM 模式 + 小缓冲
 */
public class AudioPlayer {

    private static final String TAG = "AudioPlayer";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 1;

    public interface Listener {
        void onPlaying();
        void onError(String msg);
    }

    private final Listener listener;
    private MediaCodec decoder;
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean muted;

    private final BlockingQueue<Frame> queue = new LinkedBlockingQueue<>(20);

    private byte[] csd0;
    private boolean started;

    private static class Frame {
        final byte[] data; final long pts; final boolean config;
        Frame(byte[] d, long p, boolean c) { data = d; pts = p; config = c; }
    }

    public AudioPlayer(Listener l) {
        this.listener = l;
    }

    public void feed(byte[] aac, long ptsUs, boolean isConfig) {
        if (!running) return;
        // 重复的配置帧：已初始化过就忽略，避免反复重建解码器
        if (isConfig && decoder != null) return;
        Frame f = new Frame(aac, ptsUs, isConfig);
        if (isConfig) csd0 = aac;
        if (!queue.offer(f)) {
            // 积压：丢弃旧的非配置帧，保持低延迟
            queue.poll();
            queue.offer(f);
        }
    }

    public void setMuted(boolean m) {
        muted = m;
        try {
            if (track != null) track.setVolume(m ? 0f : 1f);
        } catch (Throwable ignored) {}
    }

    public boolean isMuted() { return muted; }

    public void start() {
        running = true;
        thread = new Thread(this::loop, "audio-dec");
        thread.start();
    }

    private void loop() {
        android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
        while (running) {
            try {
                Frame f = queue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (f == null) continue;

                if (decoder == null) {
                    // 必须先拿到配置帧才能初始化解码器
                    if (f.config) {
                        initDecoder(f.data);
                    }
                    continue;
                }

                int inIdx = decoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer in = decoder.getInputBuffer(inIdx);
                    if (in != null && !f.config) {
                        in.clear();
                        in.put(f.data);
                        decoder.queueInputBuffer(inIdx, 0, f.data.length, f.pts, 0);
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, 0, f.pts, 0);
                    }
                }

                while (true) {
                    int outIdx = decoder.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "PCM 输出格式 " + decoder.getOutputFormat());
                        continue;
                    }
                    if (outIdx < 0) continue;

                    ByteBuffer out = decoder.getOutputBuffer(outIdx);
                    if (out != null && info.size > 0 && track != null) {
                        byte[] pcm = new byte[info.size];
                        out.position(info.offset);
                        out.get(pcm, 0, info.size);
                        track.write(pcm, 0, pcm.length);
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                }
            } catch (IllegalStateException e) {
                break;
            } catch (Throwable t) {
                Log.e(TAG, "音频解码异常", t);
            }
        }
        Log.i(TAG, "音频播放结束");
    }

    private void initDecoder(byte[] csd) {
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            decoder.configure(fmt, null, null, 0);
            decoder.start();

            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, SAMPLE_RATE / 5 * 2);

            track = new AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize, AudioTrack.MODE_STREAM);
            track.play();
            track.setVolume(muted ? 0f : 1f);

            started = true;
            Log.i(TAG, "音频播放器就绪 " + SAMPLE_RATE + "Hz");
            if (listener != null) listener.onPlaying();
        } catch (Throwable t) {
            Log.e(TAG, "初始化音频解码器失败", t);
            if (listener != null) listener.onError(String.valueOf(t));
        }
    }

    public void stop() {
        running = false;
        if (thread != null) {
            try { thread.join(500); } catch (Throwable ignored) {}
            thread = null;
        }
        try { if (track != null) { track.stop(); track.release(); } }
        catch (Throwable ignored) {}
        track = null;
        try { if (decoder != null) { decoder.stop(); decoder.release(); } }
        catch (Throwable ignored) {}
        decoder = null;
    }
}
