package com.oldphonecam.sender.rtc;

import android.util.Log;

import org.webrtc.EncodedImage;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoFrame;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把 MediaCodec 已编码好的 H.264 码流「伪装」成 WebRTC 编码器的输出。
 *
 * 原理：
 *   WebRTC 内部本来是这样的：
 *     VideoFrame(原始像素) -> VideoEncoder.encode() -> EncodedImage(H.264) -> RTP 打包
 *
 *   我们改成：
 *     MediaCodec(硬件编码, 已跑通) -> 直接把码流封装成 EncodedImage -> RTP 打包
 *
 *   WebRTC 仍然会调用 initEncode() 和 encode()，
 *   但 encode() 收到 VideoFrame 后直接丢弃（不编码），
 *   转而从队列里取 MediaCodec 产出的帧丢给回调。
 *
 * 好处：
 *   - WebRTC 不再参与编码，也就不会缩放到 960x540 导致掉帧
 *   - 编码走系统相机的零拷贝路径，720p@30fps 实测 33°C
 *
 * 风险点（已处理）：
 *   - 时间戳必须用 MediaCodec 的真实 PTS，否则画面卡顿/花屏
 *   - 关键帧标记必须准确，否则新观看端黑屏
 *   - 队列满时必须丢帧而不是阻塞，否则拖垮采集
 */
public class EncodedFrameInjector implements VideoEncoder {

    private static final String TAG = "H264Injector";
    /** 队列上限：约 1 秒的帧量，超了说明下游卡住，直接丢 */
    private static final int MAX_QUEUE = 30;

    /** MediaCodec 产出的一帧。 */
    public static class EncodedFrame {
        final byte[] data;
        final boolean keyFrame;
        final long ptsUs;

        public EncodedFrame(byte[] data, boolean keyFrame, long ptsUs) {
            this.data = data;
            this.keyFrame = keyFrame;
            this.ptsUs = ptsUs;
        }
    }

    private final BlockingQueue<EncodedFrame> queue = new LinkedBlockingQueue<>(MAX_QUEUE);
    private volatile Callback callback;
    private volatile boolean initialized;
    private int width;
    private int height;

    private long framesInjected;
    private long framesDropped;
    private long lastLogAt;

    /** 自主投递线程：不等 WebRTC 调 encode()，直接把码流推给回调。 */
    private Thread pumpThread;
    private volatile boolean pumping;

    /** 由 MediaCodec 回调线程调用：投递一帧。 */
    public void pushFrame(byte[] data, boolean keyFrame, long ptsUs) {
        if (data == null || data.length == 0) return;
        EncodedFrame f = new EncodedFrame(data, keyFrame, ptsUs);
        if (!queue.offer(f)) {
            framesDropped++;
            // 关键帧不能丢，否则解码端会花屏很久
            if (keyFrame) {
                queue.poll();
                queue.offer(f);
            }
        }
    }

    public long getFramesInjected() { return framesInjected; }
    public long getFramesDropped() { return framesDropped; }

    // ---------------------------------------------------------------- VideoEncoder

    @Override
    public VideoCodecStatus initEncode(Settings settings, Callback callback) {
        this.callback = callback;
        this.width = settings == null ? 1280 : settings.width;
        this.height = settings == null ? 720 : settings.height;
        this.initialized = true;
        Log.i(TAG, "initEncode " + width + "x" + height);
        startPump();
        return VideoCodecStatus.OK;
    }

    /**
     * 启动自主投递线程。
     *
     * 为什么需要它：
     *   WebRTC 只在收到 VideoFrame 时才调 encode()。
     *   但我们的画面是「摄像头 -> MediaCodec」直通的，
     *   VideoSource 永远收不到帧，encode() 也就永远不触发。
     *   所以必须自己起线程把码流推给 callback。
     */
    private void startPump() {
        if (pumping) return;
        pumping = true;
        pumpThread = new Thread(() -> {
            Log.i(TAG, "投递线程启动");
            while (pumping) {
                try {
                    EncodedFrame ef = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (ef == null) continue;
                    deliver(ef);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable t) {
                    Log.e(TAG, "pump 异常", t);
                }
            }
            Log.i(TAG, "投递线程退出");
        }, "h264-pump");
        pumpThread.setPriority(Thread.NORM_PRIORITY + 1);
        pumpThread.start();
    }

    @Override
    public VideoCodecStatus release() {
        pumping = false;
        if (pumpThread != null) {
            try { pumpThread.join(500); } catch (Throwable ignored) {}
            pumpThread = null;
        }
        initialized = false;
        queue.clear();
        Log.i(TAG, "release, 共注入 " + framesInjected + " 帧, 丢弃 " + framesDropped);
        return VideoCodecStatus.OK;
    }

    /**
     * WebRTC 每来一个原始帧就会调用这里。
     * 由于我们的画面不走这条路，这里基本不会被调用；
     * 真正的投递由 pump 线程负责。保留此实现只为兼容 WebRTC 的调用约定。
     */
    @Override
    public VideoCodecStatus encode(VideoFrame frame, EncodeInfo info) {
        // 不做任何事：码流由 pump 线程独立投递
        return VideoCodecStatus.OK;
    }

    private void deliver(EncodedFrame ef) {
        try {
            ByteBuffer buf = ByteBuffer.allocateDirect(ef.data.length);
            buf.put(ef.data);
            buf.rewind();

            // 时间戳换算：MediaCodec 给的是微秒，WebRTC 要纳秒
            long captureNs = ef.ptsUs * 1000L;

            EncodedImage image = EncodedImage.builder()
                    .setBuffer(buf, null)
                    .setEncodedWidth(width)
                    .setEncodedHeight(height)
                    .setCaptureTimeNs(captureNs)
                    .setFrameType(ef.keyFrame
                            ? EncodedImage.FrameType.VideoFrameKey
                            : EncodedImage.FrameType.VideoFrameDelta)
                    .setRotation(0)
                    .createEncodedImage();

            callback.onEncodedFrame(image,
                    new CodecSpecificInfo());
            image.release();

            framesInjected++;
            long now = System.currentTimeMillis();
            if (now - lastLogAt > 5000) {
                lastLogAt = now;
                Log.i(TAG, "已注入 " + framesInjected + " 帧, 队列 "
                        + queue.size() + ", 丢弃 " + framesDropped);
            }
        } catch (Throwable t) {
            Log.e(TAG, "投递失败", t);
        }
    }

    @Override
    public VideoCodecStatus setRateAllocation(BitrateAllocation allocation, int framerate) {
        // 码率由 MediaCodec 控制，这里忽略 WebRTC 的请求
        return VideoCodecStatus.OK;
    }

    @Override
    public ScalingSettings getScalingSettings() {
        // 禁用 WebRTC 的自动降分辨率
        return new ScalingSettings(false);
    }

    @Override
    public String getImplementationName() {
        return "H264Injector";
    }

    @Override
    public boolean isHardwareEncoder() {
        return true;
    }
}
