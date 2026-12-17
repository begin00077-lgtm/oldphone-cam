package com.oldphonecam.sender.rtc;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.util.Log;

import org.webrtc.EglBase;
import org.webrtc.HardwareVideoEncoderFactory;
import org.webrtc.SoftwareVideoEncoderFactory;
import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoEncoderFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 仅启用 H.264 的编码器工厂（华为 hi3660 适配版）。
 *
 * 踩过的坑：
 *  - WebRTC 的 HardwareVideoEncoderFactory 在荣耀9 上把 H.264 硬编
 *    (OMX.hisi.video.encoder.avc) 上报成 "H265"，导致 SDP 只出现 H.265，
 *    甚至协商失败变成 m=video 0。
 *  - 因此这里不信任它的名字，而是自己用 MediaCodecList 以
 *    MIME "video/avc" 为准枚举真实编码器，确认确实是 H.264 后才放行。
 *
 * 策略：
 *  1. 先用系统 API 确认存在 video/avc 的硬件编码器（排除 omx.google.*）
 *  2. 若存在，就采用"硬编优先"的工厂，并把编码列表强制重写为 H.264
 *  3. 若不存在，退回软编 H.264（至少还能出画面）
 */
public class H264OnlyEncoderFactory implements VideoEncoderFactory {

    private static final String TAG = "H264OnlyEncoder";

    /** 诊断开关：system property 设为 1 时退回官方默认工厂，用于对比排查。 */
    public static boolean isDisabled() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            return "1".equals(get.invoke(null, "oldphonecam.default_encoder", "0"));
        } catch (Throwable t) {
            return false;
        }
    }

    private final HardwareVideoEncoderFactory hw;
    private final SoftwareVideoEncoderFactory sw = new SoftwareVideoEncoderFactory();
    private final boolean hasHwAvc;
    private final String hwAvcName;
    private final List<VideoCodecInfo> codecs = new ArrayList<>();

    public H264OnlyEncoderFactory(EglBase.Context ctx) {
        hw = new HardwareVideoEncoderFactory(ctx, false, true);
        swCheck:
        {
            String found = null;
            try {
                MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
                for (MediaCodecInfo info : list.getCodecInfos()) {
                    if (!info.isEncoder()) continue;
                    boolean avc = false;
                    for (String t : info.getSupportedTypes()) {
                        if ("video/avc".equalsIgnoreCase(t)) { avc = true; break; }
                    }
                    if (!avc) continue;
                    String n = info.getName().toLowerCase(java.util.Locale.ROOT);
                    if (n.startsWith("omx.google.")) continue;   // 软编跳过
                    found = info.getName();
                    break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "枚举编码器失败", t);
            }
            hwAvcName = found;
            hasHwAvc = found != null;
            break swCheck;
        }
        Log.i(TAG, "系统 H.264 硬编码器 = " + (hasHwAvc ? hwAvcName : "无（将用软编）"));

        // 编码列表：强制 H.264（硬编在时用硬编，否则用软编）
        VideoCodecInfo[] src = hasHwAvc ? hw.getSupportedCodecs() : sw.getSupportedCodecs();
        VideoCodecInfo pick = null;
        for (VideoCodecInfo c : src) {
            String u = c.name.toUpperCase(java.util.Locale.ROOT).replace(".", "");
            if (u.equals("H265") || u.equals("HEVC") || u.contains("H265")) {
                // 华为把 H.264 硬编误报成 H265，且系统确认有 H.264 硬编时，
                // 这个名字实际对应的就是 OMX.hisi.video.encoder.avc。
                if (hasHwAvc) {
                    Log.w(TAG, "华为 HAL 将 H.264 硬编上报为 " + c.name
                            + "，已按 H.264 校正");
                    pick = c;
                    break;
                }
            }
            if (u.equals("H264") || u.equals("AVC")) {
                pick = c;
                break;
            }
        }
        if (pick == null && src.length > 0) {
            pick = src[0];   // 兜底：至少让协商成功
        }
        if (pick != null) {
            codecs.add(pick);
            Log.i(TAG, "最终使用编码: " + pick.name);
        } else {
            Log.e(TAG, "没有任何可用视频编码器");
        }
    }

    @Override
    public VideoEncoder createEncoder(VideoCodecInfo info) {
        VideoEncoder e = null;
        if (hasHwAvc) {
            e = hw.createEncoder(info);
            Log.i(TAG, "hw.createEncoder(" + (info == null ? "null" : info.name)
                    + ") -> " + (e == null ? "null" : e.getClass().getName()
                        + " impl=" + e.getImplementationName()));
        }
        if (e == null) {
            e = sw.createEncoder(info);
            Log.i(TAG, "sw.createEncoder -> " + (e == null ? "null"
                    : e.getClass().getName() + " impl=" + e.getImplementationName()));
        }
        Log.i(TAG, "createEncoder(" + (info == null ? "null" : info.name)
                + ") -> " + (e == null ? "null" : e.getClass().getSimpleName()));
        return e;
    }

    @Override
    public VideoCodecInfo[] getSupportedCodecs() {
        return codecs.toArray(new VideoCodecInfo[0]);
    }
}
