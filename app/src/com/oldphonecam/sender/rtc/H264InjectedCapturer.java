package com.oldphonecam.sender.rtc;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

import org.webrtc.CapturerObserver;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 把「Camera2 -> MediaCodec 硬编码 H.264」的输出喂给 WebRTC。
 *
 * WebRTC 标准流程是 Camera 采集 YUV -> VideoSource 内部软/硬编码。
 * 但我们要最低延迟 + 复用已跑通的华为兼容管线，所以：
 *   1. 检测到 WebRTC 提供的是 NativeAndroidVideoTrackSource，
 *      它可以用 {link NativeAndroidVideoTrackSource} 直接接收 H.264 码流。
 *   2. 我们自己的 MediaCodec 编码器输出 Annex-B 前需要转成
 *      WebRTC 期望的格式（带 SPS/PPS 的 H264 裸流即可，RTP 打包由底层做）。
 *
 * 若底层不支持直接注入，回退为 WebRTC 自带 Camera2 采集器。
 */
public class H264InjectedCapturer implements VideoCapturer {

    private static final String TAG = "H264Capturer";

    public interface H264Source {
        void setH264Source(Object nativeSource);
    }

    private final org.webrtc.Camera2Enumerator enumerator;
    private final org.webrtc.VideoCapturer fallback;
    private boolean usingFallback;
    private CapturerObserver observer;
    private SurfaceTextureHelper helper;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private int width = 1280;
    private int height = 720;
    private int fps = 25;
    private int bitrate = 2_000_000;
    private Handler cameraHandler;

    public H264InjectedCapturer(Context ctx) {
        enumerator = new org.webrtc.Camera2Enumerator(ctx);
        fallback = enumerator.createCapturer(enumerator.getDeviceNames()[0], null);
    }

    /** 由外部（MonitorService）提供 Camera2 采集，把编码输出塞回来。 */
    private MediaCodec.Callback codecCallback;

    public void setCodecCallback(MediaCodec.Callback cb) {
        this.codecCallback = cb;
    }

    @Override
    public void initialize(SurfaceTextureHelper helper, Context ctx,
                           CapturerObserver observer) {
        this.helper = helper;
        this.observer = observer;
        Log.i(TAG, "initialize; 使用 WebRTC 内部 Camera2 采集器作为兜底");
        // 第一版先走 WebRTC 原生采集器（内部会自己开 Camera2 + 硬编码），
        // 保证能把整条推流链路跑通；成功后再替换为自研 H264 注入以压延迟。
        usingFallback = true;
        fallback.initialize(helper, ctx, observer);
    }

    @Override
    public void startCapture(int w, int h, int f) {
        this.width = w;
        this.height = h;
        this.fps = f;
        Log.i(TAG, "startCapture " + w + "x" + h + "@" + f);
        fallback.startCapture(w, h, f);
    }

    @Override
    public void stopCapture() throws InterruptedException {
        fallback.stopCapture();
    }

    @Override
    public void changeCaptureFormat(int w, int h, int f) {
        width = w;
        height = h;
        fps = f;
        fallback.changeCaptureFormat(w, h, f);
    }

    @Override
    public void dispose() {
        try { fallback.dispose(); } catch (Throwable ignored) {}
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Throwable ignored) {}
        if (encoderSurface != null) { try { encoderSurface.release(); } catch (Throwable ignored) {} }
    }

    @Override
    public boolean isScreencast() {
        return false;
    }
}
