package com.oldphonecam.sender;

import android.app.Activity;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.util.Log;
import android.util.Size;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;

/**
 * 分辨率枚举小工具：把摄像头 HAL 支持的所有输出尺寸导出到文件，
 * 用于挑选录像/编码的最佳分辨率。
 */
public class ResProbeActivity extends Activity {

    private static final String TAG = "ResProbe";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        StringBuilder sb = new StringBuilder();
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                String dir = facing == null ? "?" :
                        (facing == CameraCharacteristics.LENS_FACING_BACK ? "后置" : "前置");
                sb.append("===== camera ").append(id).append(" (").append(dir).append(") =====\n\n");

                StreamConfigurationMap map =
                        cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);

                sb.append("-- MediaRecorder（录像，硬编码用这个）--\n");
                dumpSizes(sb, map == null ? null : map.getOutputSizes(MediaRecorder.class));

                sb.append("-- SurfaceTexture（预览）--\n");
                dumpSizes(sb, map == null ? null : map.getOutputSizes(android.graphics.SurfaceTexture.class));

                sb.append("-- YUV_420_888（我们采集用的）--\n");
                dumpSizes(sb, map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888));

                sb.append("-- JPEG（拍照，仅供参考）--\n");
                dumpSizes(sb, map == null ? null : map.getOutputSizes(ImageFormat.JPEG));

                // 帧率范围
                android.util.Range<Integer>[] fps =
                        cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                sb.append("\n-- 支持的帧率范围 --\n");
                if (fps != null) {
                    for (android.util.Range<Integer> r : fps) {
                        sb.append("  ").append(r.getLower()).append(" - ")
                          .append(r.getUpper()).append(" fps\n");
                    }
                }
                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("枚举失败: ").append(Log.getStackTraceString(t));
        }

        // 写文件，方便 adb 拉取
        String text = sb.toString();
        try {
            File f = new File("/sdcard/resolutions.txt");
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(text.getBytes(StandardCharsets.UTF_8));
            fo.close();
            Log.i(TAG, "已写入 /sdcard/resolutions.txt");
        } catch (Throwable t) {
            Log.e(TAG, "写文件失败", t);
        }
        try {
            File f2 = new File(getExternalFilesDir(null), "resolutions.txt");
            FileOutputStream fo2 = new FileOutputStream(f2);
            fo2.write(text.getBytes(StandardCharsets.UTF_8));
            fo2.close();
        } catch (Throwable ignored) {}

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
    }

    private static void dumpSizes(StringBuilder sb, Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            sb.append("  (无)\n");
            return;
        }
        Size[] copy = sizes.clone();
        Arrays.sort(copy, new Comparator<Size>() {
            @Override public int compare(Size a, Size b) {
                return Long.compare((long) b.getWidth() * b.getHeight(),
                        (long) a.getWidth() * a.getHeight());
            }
        });
        for (Size s : copy) {
            double mp = s.getWidth() * (double) s.getHeight() / 1_000_000.0;
            sb.append("  ").append(s.getWidth()).append('x').append(s.getHeight())
              .append("  (").append(String.format("%.2f", mp)).append(" MP)")
              .append(s.getWidth() * 9 == s.getHeight() * 16 ? "  [16:9]" : "")
              .append(s.getWidth() * 3 == s.getHeight() * 4 ? "  [4:3]" : "")
              .append('\n');
        }
    }
}
