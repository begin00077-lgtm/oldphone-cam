package com.oldphonecam.sender;

import android.app.Activity;
import android.graphics.Color;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.os.Bundle;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 摄像头能力探测：导出 AE 模式、场景模式、HDR 支持情况。
 */
public class CameraCapProbe extends Activity {

    private static final String TAG = "CamCap";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        StringBuilder sb = new StringBuilder();
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                sb.append("=== camera ").append(id).append(" ")
                  .append(facing != null && facing == CameraCharacteristics.LENS_FACING_BACK
                          ? "后置" : "前置").append(" ===\n\n");

                int[] aeModes = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
                sb.append("AE 可用模式: ").append(arr(aeModes)).append('\n');
                sb.append("  含 ON_AUTO_FLASH_HDR? ")
                  .append(has(aeModes, CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE))
                  .append('\n');

                int[] sceneModes = cc.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
                sb.append("场景模式: ").append(arr(sceneModes)).append('\n');
                sb.append("  含 HDR? ")
                  .append(has(sceneModes, CameraMetadata.CONTROL_SCENE_MODE_HDR))
                  .append('\n');

                int[] afModes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                sb.append("对焦模式: ").append(arr(afModes)).append('\n');

                Boolean fae = cc.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
                sb.append("AE 锁定可用: ").append(fae).append('\n');

                // 曝光补偿范围（关键：逆光时提高曝光）
                android.util.Range<Integer> ec =
                        cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                android.util.Rational step =
                        cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                sb.append("曝光补偿范围: ").append(ec).append('\n');
                sb.append("曝光补偿步长: ").append(step).append('\n');

                // 华为私有 tag（hdrMovieSupported = 0x80010012）
                try {
                    android.hardware.camera2.CameraCharacteristics.Key<Byte> k =
                            new android.hardware.camera2.CameraCharacteristics.Key<>(
                                    "com.huawei.device.capabilities.hdrMovieSupported", Byte.class);
                    Byte v = cc.get(k);
                    sb.append("华为 hdrMovieSupported: ").append(v).append('\n');
                } catch (Throwable t) {
                    sb.append("华为 hdrMovieSupported: 不可读\n");
                }

                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("探测失败: ").append(Log.getStackTraceString(t));
        }

        try {
            java.io.FileOutputStream fo =
                    new java.io.FileOutputStream("/sdcard/camcap.txt");
            fo.write(sb.toString().getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {}

        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(11);
        tv.setTextColor(Color.WHITE);
        tv.setBackgroundColor(Color.BLACK);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
        Log.i(TAG, sb.toString());
    }

    private static boolean has(int[] a, int v) {
        if (a == null) return false;
        for (int x : a) if (x == v) return true;
        return false;
    }

    private static String arr(int[] a) {
        if (a == null) return "null";
        StringBuilder s = new StringBuilder();
        for (int x : a) s.append(x).append(' ');
        return s.toString().trim();
    }
}
