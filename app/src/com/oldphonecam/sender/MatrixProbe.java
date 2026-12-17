package com.oldphonecam.sender;

import android.app.Activity;
import android.graphics.Color;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * texMatrix 测量工具。
 *
 * 目的：搞清楚华为 HAL 给 SurfaceTexture 的变换矩阵到底是什么，
 * 从而在 GL 里做精确补偿，而不是靠猜。
 *
 * 输出：把 4 个角的 (0,0)-(1,1) 经 texMatrix 变换后的结果打印出来，
 * 即可判断是否有旋转/镜像，以及需要什么补偿。
 */
public class MatrixProbe extends Activity {

    private static final String TAG = "MatrixProbe";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        StringBuilder sb = new StringBuilder();

        // 1. 传感器信息
        sb.append("=== 摄像头传感器 ===\n");
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                Integer ori = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                sb.append("camera ").append(id)
                  .append(" facing=").append(facing)
                  .append(" orientation=").append(ori).append('\n');
            }
        } catch (Throwable t) {
            sb.append("读取失败: ").append(t).append('\n');
        }
        sb.append('\n');

        // 2. SurfaceTexture 的实际变换矩阵（在 GL 线程里取样）
        sb.append("=== texMatrix 实测 ===\n");
        sb.append("(采集 5 帧，观察矩阵是否稳定)\n\n");

        final StringBuilder pending = new StringBuilder();
        sb.append(pending);

        TextView tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(11);
        tv.setBackgroundColor(Color.BLACK);
        tv.setText(sb.toString());
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
        Log.i(TAG, sb.toString());

        // 在后台线程跑一个离屏 GL，采样 texMatrix
        new Thread(() -> {
            String result = TexMatrixSampler.sample(5);
            Log.i(TAG, result);
            try {
                java.io.FileOutputStream fo =
                        new java.io.FileOutputStream("/sdcard/matrix_probe.txt");
                fo.write((sb.toString() + "\n" + result).getBytes("UTF-8"));
                fo.close();
            } catch (Throwable ignored) {}
        }, "probe").start();
    }
}
