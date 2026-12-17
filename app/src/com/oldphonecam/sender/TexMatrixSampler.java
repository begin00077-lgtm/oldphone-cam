package com.oldphonecam.sender;

import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CameraMetadata;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * texMatrix 采样器：启动一个最小化的摄像头会话，
 * 连续采样 SurfaceTexture 的变换矩阵，并把它对 4 个角点的作用算出来。
 */
public class TexMatrixSampler {

    private static final String TAG = "MatrixProbe";

    public static String sample(int frames) {
        StringBuilder out = new StringBuilder();
        android.content.Context ctx = AppContextHolder.get();
        if (ctx == null) return "无 Context\n";

        HandlerThread thread = new HandlerThread("probe-cam");
        thread.start();
        Handler handler = new Handler(thread.getLooper());

        final SurfaceTexture[] stHolder = new SurfaceTexture[1];
        final CameraDevice[] camHolder = new CameraDevice[1];
        final CountDownLatch ready = new CountDownLatch(1);
        final float[] matrix = new float[16];
        final int[] got = {0};

        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(
                    android.content.Context.CAMERA_SERVICE);
            String backId = null;
            for (String id : cm.getCameraIdList()) {
                Integer f = cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) {
                    backId = id;
                    break;
                }
            }
            if (backId == null) return "找不到后置摄像头\n";

            stHolder[0] = new SurfaceTexture(0);
            stHolder[0].setDefaultBufferSize(1280, 720);
            final Surface surface = new Surface(stHolder[0]);

            stHolder[0].setOnFrameAvailableListener(st -> {
                synchronized (matrix) {
                    // 不能在这里 updateTexImage —— 需要 GL 上下文。
                    // 但 getTransformMatrix 可以在没有 GL 上下文时调用。
                    st.getTransformMatrix(matrix);
                    got[0]++;
                    matrix.notifyAll();
                }
            }, handler);

            cm.openCamera(backId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    camHolder[0] = d;
                    ready.countDown();
                }
                @Override public void onDisconnected(CameraDevice d) { ready.countDown(); }
                @Override public void onError(CameraDevice d, int e) { ready.countDown(); }
            }, handler);

            if (!ready.await(5, TimeUnit.SECONDS)) {
                thread.quitSafely();
                return "摄像头打开超时\n";
            }

            List<Surface> targets = new ArrayList<>();
            targets.add(surface);
            CountDownLatch configured = new CountDownLatch(1);
            camHolder[0].createCaptureSession(targets,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            try {
                                CaptureRequest.Builder b = camHolder[0]
                                        .createCaptureRequest(
                                                CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(surface);
                                b.set(CaptureRequest.CONTROL_MODE,
                                        CameraMetadata.CONTROL_MODE_AUTO);
                                s.setRepeatingRequest(b.build(), null, handler);
                            } catch (Throwable t) {
                                Log.w(TAG, "下发请求失败", t);
                            }
                            configured.countDown();
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            configured.countDown();
                        }
                    }, handler);
            configured.await(5, TimeUnit.SECONDS);

            out.append("等待采集 ").append(frames).append(" 帧...\n\n");
            List<String> samples = new ArrayList<>();
            int last = 0;
            long deadline = System.currentTimeMillis() + 15000;
            while (samples.size() < frames && System.currentTimeMillis() < deadline) {
                synchronized (matrix) {
                    if (got[0] != last) {
                        last = got[0];
                        String line = formatMatrix(matrix.clone(), last);
                        samples.add(line);
                        Log.i(TAG, line);      // 直接进 logcat
                    } else {
                        matrix.wait(300);
                    }
                }
            }

            out.append("=== 采样结果 ===\n");
            for (String s : samples) out.append(s).append('\n');

            if (!samples.isEmpty()) {
                String d = describe(matrix);
                out.append('\n').append(d);
                for (String line : d.split("\n")) Log.i(TAG, line);
            }

        } catch (Throwable t) {
            out.append("异常: ").append(t).append('\n');
        } finally {
            try { if (camHolder[0] != null) camHolder[0].close(); } catch (Throwable ignored) {}
            try { if (stHolder[0] != null) stHolder[0].release(); } catch (Throwable ignored) {}
            try { thread.quitSafely(); } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    private static String formatMatrix(float[] m, int n) {
        return "帧#" + n + ": [" + f(m[0]) + "," + f(m[1]) + "," + f(m[2]) + "," + f(m[3])
                + " | " + f(m[4]) + "," + f(m[5]) + "," + f(m[6]) + "," + f(m[7]) + "]";
    }

    private static String f(float v) {
        return String.format("%.3f", v);
    }

    /**
     * 关键分析：把 4 个角的 UV 经矩阵变换后打印出来，
     * 直接看出画面被旋转/镜像成了什么样。
     */
    private static String describe(float[] m) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== 4 角变换分析 ===\n");
        sb.append("(源 UV -> 变换后)\n");
        float[][] corners = {
                {0f, 0f, 'A'},   // 左上（纹理坐标）
                {1f, 0f, 'B'},   // 右上
                {0f, 1f, 'C'},   // 左下
                {1f, 1f, 'D'},   // 右下
        };
        float[] xs = new float[4], ys = new float[4];
        for (int i = 0; i < 4; i++) {
            float u = corners[i][0], v = corners[i][1];
            // 与 vertex 一致：先把 uv 做 1-x 补偿？不，这里测的是原始行为
            float tu = m[0] * u + m[4] * v + m[12];
            float tv = m[1] * u + m[5] * v + m[13];
            xs[i] = tu; ys[i] = tv;
            sb.append("  ").append((char) corners[i][2])
              .append("(").append(f(u)).append(",").append(f(v)).append(")")
              .append(" -> (").append(f(tu)).append(",").append(f(tv)).append(")\n");
        }

        sb.append("\n=== 推断 ===\n");
        // 看 u 轴方向
        float dx = xs[1] - xs[0];   // A->B 的 u 增量
        float dy = ys[1] - ys[0];
        sb.append("u 轴映射到: dx=").append(f(dx)).append(" dy=").append(f(dy)).append('\n');
        float dx2 = xs[2] - xs[0];  // A->C 的 v 增量
        float dy2 = ys[2] - ys[0];
        sb.append("v 轴映射到: dx=").append(f(dx2)).append(" dy=").append(f(dy2)).append('\n');

        if (Math.abs(dx) > 0.5 && Math.abs(dy) < 0.5) {
            sb.append("→ u 轴保持水平");
            sb.append(dx > 0 ? "（未镜像）" : "（水平镜像）").append('\n');
        } else if (Math.abs(dy) > 0.5 && Math.abs(dx) < 0.5) {
            sb.append("→ u 轴变成垂直（旋转 90°）");
            sb.append(dy > 0 ? "，向下" : "，向上").append('\n');
        }
        if (Math.abs(dx2) < 0.5 && Math.abs(dy2) > 0.5) {
            sb.append("→ v 轴保持垂直");
            sb.append(dy2 > 0 ? "（向下）" : "（向上，翻转）").append('\n');
        } else if (Math.abs(dx2) > 0.5 && Math.abs(dy2) < 0.5) {
            sb.append("→ v 轴变成水平（旋转 90°）");
            sb.append(dx2 > 0 ? "，向右" : "，向左").append('\n');
        }
        return sb.toString();
    }
}
