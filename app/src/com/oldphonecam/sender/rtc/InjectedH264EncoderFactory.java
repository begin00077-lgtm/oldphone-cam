package com.oldphonecam.sender.rtc;

import android.util.Log;

import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoEncoderFactory;

/**
 * 只返回一个 H.264 编码器的工厂，且该编码器是「码流注入器」。
 *
 * 为什么要自己发编码器：
 *   华为 hi3660 把 H.264 硬编上报成 "H265"，官方的
 *   HardwareVideoEncoderFactory 会因此给出错误的编码列表，
 *   导致 SDP 里出现 H.265，对端无法解码。
 *   这里完全不依赖 WebRTC 的硬件探测，直接声明 "H264"。
 *
 * 注意（踩过的坑）：
 *   之前用自定义工厂过滤官方工厂的列表，导致 WebRTC 内部
 *   完全不创建编码器（createEncoder 从不被调用，framesEncoded=0）。
 *   那个问题的根源是「过滤后列表为空」。
 *   本类自己构造 CodecInfo，不依赖官方探测，因此不会出现该问题。
 */
public class InjectedH264EncoderFactory implements VideoEncoderFactory {

    private static final String TAG = "Injected264Factory";

    private final EncodedFrameInjector injector;
    private final VideoCodecInfo[] codecs;

    public InjectedH264EncoderFactory(EncodedFrameInjector injector) {
        this.injector = injector;

        // 手工构造 H.264 CodecInfo（Baseline profile，兼容性最好）
        java.util.Map<String, String> params = new java.util.HashMap<>();
        params.put("profile-level-id", "42e01f");
        params.put("packetization-mode", "1");
        params.put("level-asymmetry-allowed", "1");
        org.webrtc.VideoCodecInfo h264 =
                new org.webrtc.VideoCodecInfo("H264", params, null);
        codecs = new VideoCodecInfo[]{h264};
        Log.i(TAG, "编码器工厂就绪，仅提供 H264");
    }

    @Override
    public VideoEncoder createEncoder(VideoCodecInfo info) {
        Log.i(TAG, "createEncoder(" + (info == null ? "null" : info.name)
                + ") -> 返回注入器");
        // 无论请求什么，都返回同一个注入器（我们只会协商 H.264）
        return injector;
    }

    @Override
    public VideoCodecInfo[] getSupportedCodecs() {
        return codecs;
    }
}
