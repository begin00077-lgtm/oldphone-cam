package com.oldphonecam.sender.rtp;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 音频采集与 AAC 编码。
 *
 * 采集：48kHz 单声道 PCM（兼容性最好，功耗低）
 * 编码：AAC-LC 64kbps
 *
 * 输出通过 sink 交给 RTP 通道发送。
 */
public class AudioCapture {

    private static final String TAG = "AudioCap";

    public interface AacSink {
        void onAacFrame(byte[] data, long ptsUs, boolean isConfig);
    }

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 1;
    private static final int BITRATE = 64_000;

    private final AacSink sink;
    private AudioRecord record;
    private MediaCodec codec;
    private Thread thread;
    private volatile boolean running;
    private final AtomicLong frameCount = new AtomicLong();
    private long lastLogAt;
    /** 音频配置帧（ESDS），需周期性重发以便晚接入的客户端初始化解码器 */
    private volatile byte[] csd;
    private long lastCsdResend;
    private long ptsBase;

    public AudioCapture(AacSink sink) {
        this.sink = sink;
    }

    public boolean start() {
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();

            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf < 0) {
                Log.e(TAG, "AudioRecord 不可用");
                return false;
            }
            int bufSize = Math.max(minBuf * 2, SAMPLE_RATE / 50 * 2);

            record = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord 初始化失败");
                return false;
            }
            record.startRecording();

            running = true;
            thread = new Thread(this::loop, "audio-enc");
            thread.start();
            Log.i(TAG, "音频采集启动 " + SAMPLE_RATE + "Hz 单声道 AAC " + BITRATE + "bps");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "音频启动失败", t);
            stop();
            return false;
        }
    }

    private void loop() {
        byte[] pcm = new byte[8192];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long ptsUs = 0;
        long bytesPerUs = (long) SAMPLE_RATE * 2 / 1_000_000L;

        while (running) {
            try {
                int inIdx = codec.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer in = codec.getInputBuffer(inIdx);
                    int n = record.read(pcm, 0, pcm.length);
                    if (n > 0 && in != null) {
                        in.clear();
                        in.put(pcm, 0, n);
                        long frameUs = n / Math.max(1, bytesPerUs);
                        codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0);
                        ptsUs += frameUs;
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
                    }
                }

                while (true) {
                    int outIdx = codec.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "AAC 输出格式 " + codec.getOutputFormat());
                        continue;
                    }
                    if (outIdx < 0) continue;

                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    if (out != null && info.size > 0) {
                        boolean config = (info.flags
                                & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        // 配置帧（ESDS 头）也要发给接收端做初始化解码器
                        byte[] frame = new byte[info.size];
                        out.position(info.offset);
                        out.get(frame, 0, info.size);
                        if (config) {
                            csd = frame;
                        }
                        sink.onAacFrame(frame, info.presentationTimeUs, config);

                        if (!config) {
                            long c = frameCount.incrementAndGet();
                            long now = System.currentTimeMillis();
                            // 每 2 秒重发一次配置帧
                            if (csd != null && now - lastCsdResend > 2000) {
                                lastCsdResend = now;
                                sink.onAacFrame(csd, info.presentationTimeUs, true);
                            }
                            if (now - lastLogAt > 5000) {
                                lastLogAt = now;
                                Log.i(TAG, "已编码音频 " + c + " 帧");
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            } catch (IllegalStateException e) {
                break;
            } catch (Throwable t) {
                Log.e(TAG, "音频循环异常", t);
            }
        }
        Log.i(TAG, "音频循环退出，共 " + frameCount.get() + " 帧");
    }

    public long getFrameCount() { return frameCount.get(); }

    public void stop() {
        running = false;
        if (thread != null) {
            try { thread.join(500); } catch (Throwable ignored) {}
            thread = null;
        }
        try { if (record != null) { record.stop(); record.release(); } }
        catch (Throwable ignored) {}
        record = null;
        try { if (codec != null) { codec.stop(); codec.release(); } }
        catch (Throwable ignored) {}
        codec = null;
        Log.i(TAG, "音频已停止");
    }
}
