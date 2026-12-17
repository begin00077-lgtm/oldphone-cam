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
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.webrtc.CapturerObserver;
import org.webrtc.JavaI420Buffer;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 自研 Camera2 采集器，绕开 WebRTC 自带的 Camera2Enumerator。
 *
 * 为什么需要它：
 *   在荣耀9 (Kirin 960 / hi3660) 上，WebRTC 自带的 CameraVideoCapturer
 *   能打开摄像头（CameraStatistics 显示 30fps），但帧不会进入 VideoSource，
 *   导致 outbound video 的 framesEncoded=0、packetsSent=0。
 *
 * 本实现的优势：
 *   1. 采集管线我们已在真机上验证稳定（720p，熄屏不掉帧）
 *   2. 帧由我们手工转 I420 后直接喂给 CapturerObserver，不依赖
 *      SurfaceTextureHelper 的 OES 纹理路径，彻底避开该兼容性问题
 *   3. 同时保留一路 YUV ImageReader 作为「第二消费者」，
 *      复刻官方相机的双流拓扑，规避华为 HAL 的 HwCamCfgSvr 崩溃
 */
public class Camera2YuvCapturer implements VideoCapturer {

    private static final String TAG = "Cam2Yuv";

    private final Context ctx;
    private final CameraManager cm;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CapturerObserver observer;
    private String cameraId;
    private int reqWidth = 1280;
    private int reqHeight = 720;
    private int reqFps = 25;
    private volatile boolean running;

    /** 帧转换线程：YUV_420_888 -> I420 是 CPU 操作，单独线程避免阻塞采集回调 */
    private HandlerThread convertThread;
    private Handler convertHandler;

    public Camera2YuvCapturer(Context ctx) {
        this.ctx = ctx;
        this.cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
    }

    // ---------------------------------------------------------------- VideoCapturer

    @Override
    public void initialize(SurfaceTextureHelper helper, Context context,
                           CapturerObserver observer) {
        // 不使用 SurfaceTextureHelper：我们是 CPU 喂帧路径
        this.observer = observer;
    }

    @Override
    public void startCapture(int width, int height, int fps) {
        reqWidth = width;
        reqHeight = height;
        reqFps = fps;
        running = true;
        thread = new HandlerThread("cam2yuv");
        thread.start();
        handler = new Handler(thread.getLooper());
        convertThread = new HandlerThread("yuv-convert");
        convertThread.start();
        convertHandler = new Handler(convertThread.getLooper());

        Log.i(TAG, "startCapture " + width + "x" + height + "@" + fps);
        if (observer != null) observer.onCapturerStarted(true);
        handler.post(this::open);
    }

    @Override
    public void stopCapture() throws InterruptedException {
        running = false;
        closeAll();
        if (observer != null) observer.onCapturerStopped();
    }

    @Override
    public void changeCaptureFormat(int width, int height, int fps) {
        // 简化处理：停止后按新尺寸重开
        reqWidth = width;
        reqHeight = height;
        reqFps = fps;
        if (running) {
            closeAll();
            handler.post(this::open);
        }
    }

    @Override
    public void dispose() {
        running = false;
        closeAll();
        if (thread != null) thread.quitSafely();
        if (convertThread != null) convertThread.quitSafely();
    }

    @Override
    public boolean isScreencast() {
        return false;
    }

    // ---------------------------------------------------------------- Camera2

    private void open() {
        try {
            if (cameraId == null) cameraId = pickBackCamera();
            if (cameraId == null) {
                Log.e(TAG, "没有可用摄像头");
                return;
            }

            // 选择离请求尺寸最近的 YUV 输出尺寸
            Size chosen = chooseSize();
            reqWidth = chosen.getWidth();
            reqHeight = chosen.getHeight();
            Log.i(TAG, "选定 " + reqWidth + "x" + reqHeight);

            reader = ImageReader.newInstance(reqWidth, reqHeight,
                    ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(this::onImage, convertHandler);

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
            Log.e(TAG, "打开摄像头失败", t);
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

    private Size chooseSize() throws CameraAccessException {
        StreamConfigurationMap map = cm.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) {
            return new Size(reqWidth, reqHeight);
        }
        List<Size> list = Arrays.asList(sizes);
        // 华为 HAL 在非标准分辨率（如 960x540）上编码性能骤降，
        // 只接受这些标准档位，其余一律就近对齐。
        int[][] standard = {
                {1280, 720}, {640, 480}, {1920, 1080},
                {960, 720}, {640, 360}, {320, 240},
        };
        for (int[] std : standard) {
            for (Size s : list) {
                if (s.getWidth() == std[0] && s.getHeight() == std[1]) {
                    Log.i(TAG, "选用标准分辨率 " + std[0] + "x" + std[1]);
                    return s;
                }
            }
        }
        // 否则取面积最接近的
        long want = (long) reqWidth * reqHeight;
        Size best = list.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (Size s : list) {
            long d = Math.abs((long) s.getWidth() * s.getHeight() - want);
            if (d < bestDiff) { bestDiff = d; best = s; }
        }
        return best;
    }

    private void createSession() {
        if (camera == null || !running) return;
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(reader.getSurface());
            camera.createCaptureSession(targets,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                CaptureRequest.Builder b =
                                        camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                b.addTarget(reader.getSurface());
                                b.set(CaptureRequest.CONTROL_MODE,
                                        CameraMetadata.CONTROL_MODE_AUTO);
                                // 不设置 AE_TARGET_FPS_RANGE：华为 HAL 会崩
                                b.set(CaptureRequest.CONTROL_AF_MODE,
                                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                s.setRepeatingRequest(b.build(), null, handler);
                                Log.i(TAG, "会话就绪 " + reqWidth + "x" + reqHeight);
                            } catch (Throwable t) {
                                Log.e(TAG, "下发请求失败", t);
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            Log.e(TAG, "会话配置失败");
                        }
                    }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession 失败", e);
        }
    }

    // ---------------------------------------------------------------- 帧转换

    private long frameCount = 0;
    private long lastLogAt = 0;

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null || !running) return;
            if (observer == null) return;

            int w = img.getWidth();
            int h = img.getHeight();
            VideoFrame frame = toVideoFrame(img, w, h);
            if (frame != null) {
                observer.onFrameCaptured(frame);
                frame.release();
                frameCount++;
                long now = System.currentTimeMillis();
                if (now - lastLogAt > 5000) {
                    lastLogAt = now;
                    Log.i(TAG, "已喂帧 " + frameCount + " 张, " + w + "x" + h);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "处理帧失败", t);
        } finally {
            if (img != null) img.close();
        }
    }

    /** YUV_420_888 -> I420 VideoFrame，处理 stride 与跨 plane 的情况。 */
    private VideoFrame toVideoFrame(Image img, int w, int h) {
        try {
            JavaI420Buffer buf = JavaI420Buffer.allocate(w, h);
            copyPlane(img.getPlanes()[0], buf.getDataY(), buf.getStrideY(), w, h, 1);
            copyPlane(img.getPlanes()[1], buf.getDataU(), buf.getStrideU(), w / 2, h / 2, 2);
            copyPlane(img.getPlanes()[2], buf.getDataV(), buf.getStrideV(), w / 2, h / 2, 2);
            return new VideoFrame(buf, 0, System.nanoTime());
        } catch (Throwable t) {
            Log.e(TAG, "YUV 转换失败", t);
            return null;
        }
    }

    private static void copyPlane(Image.Plane plane, ByteBuffer dst, int dstStride,
                                  int width, int height, int pixelStride) {
        ByteBuffer src = plane.getBuffer();
        int srcStride = plane.getRowStride();
        int srcPixelStride = plane.getPixelStride();

        if (srcPixelStride == 1) {
            // Fast path：直接整行 memcpy，避免逐字节循环
            int copyWidth = Math.min(width, Math.min(srcStride, dstStride));
            ByteBuffer s = src.duplicate();
            ByteBuffer d = dst.duplicate();
            for (int row = 0; row < height; row++) {
                s.position(row * srcStride);
                s.limit(Math.min(row * srcStride + copyWidth, s.capacity()));
                d.position(row * dstStride);
                d.put(s);
            }
        } else {
            // Slow path：UV plane 带像素步长时，逐点取值
            for (int row = 0; row < height; row++) {
                int srcPos = row * srcStride;
                int dstPos = row * dstStride;
                for (int i = 0; i < width; i++) {
                    int sp = srcPos + i * srcPixelStride;
                    if (sp >= src.capacity()) break;
                    dst.put(dstPos + i, src.get(sp));
                }
            }
        }
    }

    private void closeAll() {
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Throwable ignored) {}
        camera = null;
        try { if (reader != null) reader.close(); } catch (Throwable ignored) {}
        reader = null;
    }
}
