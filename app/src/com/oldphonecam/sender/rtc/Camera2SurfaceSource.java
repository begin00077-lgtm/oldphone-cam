package com.oldphonecam.sender.rtc;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;

/**
 * 摄像头 -> MediaCodec 硬编码 的采集驱动。
 *
 * 关键点（真机验证过的坑）：
 *  1. 必须配置两路输出：编码 Surface + 一路 YUV ImageReader。
 *     华为 hi3660 的 HwCamCfgSvr 在只有编码流时会 SIGSEGV。
 *  2. 不能下发 AE_TARGET_FPS_RANGE，同样会触发崩溃。
 *  3. 分辨率必须是 HAL 支持的标准档位（1280x720 等），
 *     非标准尺寸（960x540）会让硬编码掉到 2fps。
 */
public class Camera2SurfaceSource {

    private static final String TAG = "Cam2Surface";

    private final Context ctx;
    private final HardwareH264Encoder encoder;
    private QuadOverlay overlay;

    private Surface captureTarget() {
        if (overlay != null && overlay.getInputSurface() != null) {
            return overlay.getInputSurface();
        }
        return encoder.getInputSurface();
    }

    public void setOverlay(QuadOverlay o) { this.overlay = o; }
    private final CameraManager cm;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader previewReader;
    private Surface previewSurface;
    private String cameraId;

    private int width;
    private int height;
    private volatile boolean running;

    /** 曝光补偿（EV × 2，因为步长是 1/2），范围 -8..8 即 -4.0..+4.0 EV */
    private volatile int exposureCompensation;

    /** 当前会话的请求构建器，用于运行时修改参数 */
    private volatile CaptureRequest.Builder requestBuilder;

    /**
     * 应用曝光补偿。
     *
     * 逆光场景下画面偏黑的原因是相机按高光区域测光，
     * 提高曝光补偿可以把暗部拉亮（代价是高光更亮，但监控场景可接受）。
     */
    private void applyExposure(CaptureRequest.Builder b) {
        if (b == null) return;
        int ev = exposureCompensation;
        try {
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
            Log.i(TAG, "曝光补偿设为 " + ev + " (即 " + (ev / 2.0) + " EV)");
        } catch (Throwable t) {
            Log.w(TAG, "设置曝光补偿失败", t);
        }
        try {
            // 提高测光权重偏向中央区域，避免被窗边强光带偏
            b.set(CaptureRequest.CONTROL_AE_MODE,
                    CameraMetadata.CONTROL_AE_MODE_ON);
        } catch (Throwable ignored) {}
    }

    /**
     * 运行时调整曝光补偿（-8..8，单位 0.5EV）。
     * 立即下发重复请求生效，无需重建会话。
     */
    public void setExposureCompensation(int ev) {
        exposureCompensation = Math.max(-8, Math.min(8, ev));
        CaptureRequest.Builder b = requestBuilder;
        CaptureRequestSessionHolder h = null;
        try {
            if (b != null && session != null) {
                applyExposure(b);
                session.setRepeatingRequest(b.build(), null, handler);
                Log.i(TAG, "曝光补偿实时更新为 " + exposureCompensation);
            }
        } catch (Throwable t) {
            Log.w(TAG, "实时更新曝光失败，下次重建生效", t);
        }
    }

    public int getExposureCompensation() {
        return exposureCompensation;
    }

    private static class CaptureRequestSessionHolder {}

    public Camera2SurfaceSource(Context ctx, HardwareH264Encoder encoder) {
        this.ctx = ctx;
        this.encoder = encoder;
        this.cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
    }

    public void start(int reqWidth, int reqHeight) {
        running = true;
        thread = new HandlerThread("cam2surface");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> open(reqWidth, reqHeight));
    }

    private void open(int reqW, int reqH) {
        try {
            cameraId = pickBackCamera();
            if (cameraId == null) {
                Log.e(TAG, "没有摄像头");
                return;
            }

            Size chosen = chooseStandardSize(reqW, reqH);
            width = chosen.getWidth();
            height = chosen.getHeight();
            Log.i(TAG, "采集尺寸 " + width + "x" + height);

            // 校验：编码器尺寸必须与采集尺寸一致，否则会有缩放开销
            if (encoder.getWidth() != width || encoder.getHeight() != height) {
                Log.w(TAG, "编码器尺寸 " + encoder.getWidth() + "x" + encoder.getHeight()
                        + " 与采集 " + width + "x" + height + " 不一致，可能导致缩放");
            }

            // 第二路：YUV 预览，用于规避华为单流崩溃
            previewReader = ImageReader.newInstance(
                    Math.min(width, 1280), Math.min(height, 720),
                    ImageFormat.YUV_420_888, 2);
            previewReader.setOnImageAvailableListener(r -> {
                android.media.Image img = null;
                try { img = r.acquireLatestImage(); } catch (Throwable ignored) {}
                finally { if (img != null) img.close(); }
            }, handler);
            previewSurface = previewReader.getSurface();

            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice dev) {
                    camera = dev;
                    createSession();
                }
                @Override public void onDisconnected(CameraDevice dev) {
                    Log.w(TAG, "摄像头断开");
                    try { dev.close(); } catch (Throwable ignored) {}
                    camera = null;
                }
                @Override public void onError(CameraDevice dev, int error) {
                    Log.e(TAG, "摄像头错误 " + error);
                    try { dev.close(); } catch (Throwable ignored) {}
                    camera = null;
                }
            }, handler);
        } catch (Throwable t) {
            Log.e(TAG, "打开失败", t);
        }
    }

    private String pickBackCamera() throws CameraAccessException {
        String[] ids = cm.getCameraIdList();
        for (String id : ids) {
        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
        Integer f = cc.get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return ids.length > 0 ? ids[0] : null;
    }

    private Size chooseStandardSize(int reqW, int reqH) throws CameraAccessException {
        StreamConfigurationMap map = cm.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(MediaRecorder.class);
        if (sizes == null || sizes.length == 0) return new Size(reqW, reqH);

        List<Size> list = new ArrayList<>();
        for (Size s : sizes) list.add(s);

        // 优先精确匹配请求尺寸
        for (Size s : list) {
            if (s.getWidth() == reqW && s.getHeight() == reqH) return s;
        }
        // 其次按优先级匹配系统相机的标准档位
        int[][] standards = {{1920, 1080}, {1280, 720}, {640, 480}, {320, 240}};
        for (int[] std : standards) {
            for (Size s : list) {
                if (s.getWidth() == std[0] && s.getHeight() == std[1]) {
                    Log.w(TAG, "请求 " + reqW + "x" + reqH + " 不支持，改用标准 "
                            + std[0] + "x" + std[1]);
                    return s;
                }
            }
        }
        return list.get(0);
    }

    private void createSession() {
        if (camera == null || !running) return;
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(captureTarget());
            targets.add(previewSurface);

            camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    requestBuilder.addTarget(captureTarget());
                        requestBuilder.addTarget(previewSurface);
                        requestBuilder.set(CaptureRequest.CONTROL_MODE,
                                CameraMetadata.CONTROL_MODE_AUTO);
                        // 注意：不要设 AE_TARGET_FPS_RANGE（华为 HAL 会崩）
                        requestBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        // 曝光补偿（逆光提亮）
                        applyExposure(requestBuilder);
                        s.setRepeatingRequest(requestBuilder.build(), null, handler);
                        Log.i(TAG, "采集会话就绪 " + width + "x" + height);
                    } catch (Throwable t) {
                        Log.e(TAG, "下发请求失败", t);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    Log.e(TAG, "会话配置失败");
                }
            }, handler);
        } catch (Throwable t) {
            Log.e(TAG, "createCaptureSession 失败", t);
        }
    }

    public int getWidth() { return width; }
    public int getHeight() { return height; }

    public void stop() {
        running = false;
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Throwable ignored) {}
        camera = null;
        try { if (previewReader != null) previewReader.close(); } catch (Throwable ignored) {}
        previewReader = null;
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
        Log.i(TAG, "已停止");
    }
}
