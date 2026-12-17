package com.oldphonecam.sender.rtc;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 时间戳水印渲染器（OpenGL 版）。
 *
 * 数据流：
 *   摄像头 → SurfaceTexture → [GL: 画到编码器 Surface + 叠加时间戳纹理] → MediaCodec
 *
 * 时间戳以 Bitmap 纹理形式每秒更新一次，叠加在左上角。
 * 整条链路零拷贝，GPU 完成，不占 CPU、不增加延迟。
 */
public class TimestampOverlay {

    private static final String TAG = "TimestampOverlay";

    // 顶点着色器：简单的四边形
    private static final String VERTEX_SHADER =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vRaw;\n" +
            "uniform mat4 uMvp;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "uniform int uMode;\n" +
            "void main() {\n" +
            "  gl_Position = uMvp * aPos;\n" +
            "  vec2 uv = aTex;\n" +
            "  if (uMode == 1) uv = vec2(aTex.y, aTex.x);\n" +
            "  else if (uMode == 2) uv = vec2(1.0 - aTex.y, 1.0 - aTex.x);\n" +
            "  else if (uMode == 3) uv = vec2(aTex.y, 1.0 - aTex.x);\n" +
            "  else if (uMode == 4) uv = vec2(1.0 - aTex.y, aTex.x);\n" +
            "  else if (uMode == 5) uv = vec2(aTex.x, 1.0 - aTex.y);\n" +
            "  else if (uMode == 6) uv = vec2(1.0 - aTex.x, aTex.y);\n" +
            "  else if (uMode == 7) uv = vec2(1.0 - aTex.x, 1.0 - aTex.y);\n" +
            "  vTex = uMode == 0 ? (uTexMatrix * vec4(aTex,0.0,1.0)).xy : uv;\n" +
            "  vRaw = aTex;\n" +
            "}\n";

    // 片元着色器：画面 + 水印叠加
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vRaw;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform sampler2D uWatermark;\n" +
            "uniform float uHasWm;\n" +
            "uniform vec2 uScreenSize;\n" +
            "uniform vec2 uWmSizePx;\n" +
            "void main() {\n" +
            "  vec3 base = texture2D(uTex, vTex).rgb;\n" +
            "  if (uHasWm > 0.5) {\n" +
            // 用屏幕像素坐标定位水印，完全绕开 texMatrix，
            // 因此不会被摄像头的旋转/镜像影响
            "    vec2 fc = gl_FragCoord.xy;\n" +
            // gl_FragCoord 原点在左下。左上角水印 → y 从 (h - wmH) 到 h
            "    vec2 origin = vec2(0.0, uScreenSize.y - uWmSizePx.y);\n" +
            "    vec2 rel = (fc - origin) / uWmSizePx;\n" +
            "    if (rel.x >= 0.0 && rel.x <= 1.0 && rel.y >= 0.0 && rel.y <= 1.0) {\n" +
            // 位图经 GLUtils 上传后 v=0 在底部，与 gl_FragCoord 一致，无需翻转
            "      vec2 wmTex = vec2(rel.x, rel.y);\n" +
            "      vec4 wm = texture2D(uWatermark, wmTex);\n" +
            "      base = mix(base, wm.rgb, wm.a);\n" +
            "    }\n" +
            "  }\n" +
            "  gl_FragColor = vec4(base, 1.0);\n" +
            "}\n";

    private final int width, height;
    /** 摄像头传感器方向（90 表示需顺时针旋转 90° 才能摆正） */
    private int sensorOrientation = 90;
    private final Object lock = new Object();
    private Runnable onFrame;   // 每帧回调（用于驱动编码器 PTS）

    private Surface inputSurface;
    private SurfaceTexture inputTexture;
    private final SimpleDateFormat fmt =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    // GL 对象
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int texId;
    private int wmTexId;
    private int program;
    private int uMvpLoc, uTexLoc, uWmLoc, uHasWmLoc;
    private int uScreenSizeLoc, uWmSizePxLoc;
    private int uModeLoc;
    /** 纹理映射模式 0..7，用于实测确定正确的方向补偿 */
    private volatile int mode = Integer.getInteger("oldphonecam.uvmode", 0);
    private int uTexMatrixLoc;
    private final float[] texMatrix = new float[16];

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running;
    private volatile boolean wmDirty;
    private long frameCount;
    private Bitmap wmBitmap;
    private float wmW = 1, wmH = 1;
    private long lastWmUpdate;

    // 渲染资源复用（每帧不再重新分配，避免 GC 掉帧）
    private FloatBuffer quadBuf;
    private int aPosLoc = -1, aTexLoc = -1;
    private final float[] mvpMatrix = new float[16];

    public TimestampOverlay(int width, int height) {
        this.width = width;
        this.height = height;
        // 必须在任何渲染前初始化为单位矩阵，
        // 否则 getTransformMatrix 前数组全是 0，纹理坐标被压成 0 → 条纹
        Matrix.setIdentityM(texMatrix, 0);
    }

    /**
     * 设置传感器方向。
     * 摄像头 sensor orientation 为 90 时，原始帧是横躺的，
     * 必须在 GL 里旋转回来，否则画面会变形。
     */
    public void setSensorOrientation(int deg) {
        this.sensorOrientation = ((deg % 360) + 360) % 360;
        Log.i(TAG, "传感器方向 " + sensorOrientation + "°");
    }

    /**
     * 根据传感器方向与目标宽高比，计算旋转矩阵和缩放。
     *
     * 传感器 90°：原始帧是 1088x1920（竖），需顺时针转 90° 得到 1920x1088（横）。
     * 目标画布 1280x720（16:9）。旋转后画面是 1920:1088 ≈ 1.765，
     * 与 16:9 = 1.778 接近，只需微调。
     *
     * 缩放策略：cover（填满，可能裁掉边缘），避免出现黑边和变形。
     */
    private void computeTransform() {
        // Camera2 已经把画面方向烘进 SurfaceTexture 的 texMatrix，
        // 这里不做任何额外变换，完全复现「摄像头直连编码器」的原始行为。
        Log.i(TAG, "变换: 仅应用 texMatrix（与原生 SurfaceView 行为一致）");
    }

    /**
     * 构建全屏四边形顶点（含 UV）。
     *
     * Camera2 把摄像头帧送进 SurfaceTexture 时，帧是按传感器方向"躺倒"的：
     * 传感器 90° → 帧内容在纹理里旋转了 90°。
     * 因此需要把 UV 旋转 -90°（顺时针 90°）才能摆正。
     *
     * 每个顶点 4 个 float: x, y, u, v
     */
    private float[] buildQuad() {
        int rot = sensorOrientation;
        // 4 个角在屏幕上的位置（固定）
        float[][] pos = {
                {-1f, -1f},   // 左下
                { 1f, -1f},   // 右下
                {-1f,  1f},   // 左上
                { 1f,  1f},   // 右上
        };
        // 对应的纹理坐标（未旋转时）
        float[][] uv = {
                {0f, 0f},
                {1f, 0f},
                {0f, 1f},
                {1f, 1f},
        };

        float[] out = new float[16];
        for (int i = 0; i < 4; i++) {
            float u = uv[i][0] - 0.5f;
            float v = uv[i][1] - 0.5f;
            float ru = u, rv = v;
            switch (rot) {
                case 90:
                    // 顺时针 90°
                    ru = v;
                    rv = -u;
                    break;
                case 180:
                    ru = -u;
                    rv = -v;
                    break;
                case 270:
                    ru = -v;
                    rv = u;
                    break;
                default:
                    break;
            }
            out[i * 4]     = pos[i][0];
            out[i * 4 + 1] = pos[i][1];
            out[i * 4 + 2] = ru + 0.5f;
            out[i * 4 + 3] = rv + 0.5f;
        }
        Log.i(TAG, "UV 旋转 " + rot + "°");
        return out;
    }

    /** 摄像头把画面送到这里。 */
    public Surface getInputSurface() {
        return inputSurface;
    }

    /** 每帧回调，编码器据此设置时间戳。 */
    public void setOnFrame(Runnable r) { this.onFrame = r; }

    public boolean start(Surface encoderSurface) {
        thread = new HandlerThread("ts-overlay");
        thread.start();
        handler = new Handler(thread.getLooper());
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        final boolean[] ok = {false};

        handler.post(() -> {
            try {
                initGl(encoderSurface);
                ok[0] = true;
            } catch (Throwable t) {
                Log.e(TAG, "初始化 GL 失败", t);
            } finally {
                latch.countDown();
            }
        });

        try { latch.await(); } catch (InterruptedException ignored) {}
        if (!ok[0]) {
            stop();
            return false;
        }

        try {
            inputTexture = new SurfaceTexture(texId);
            inputTexture.setDefaultBufferSize(width, height);
            inputSurface = new Surface(inputTexture);
            inputTexture.setOnFrameAvailableListener(st -> {
                if (running) handler.post(this::onFrameAvailable);
            }, handler);

            running = true;
            Log.i(TAG, "时间戳水印已启用 " + width + "x" + height);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "创建 SurfaceTexture 失败", t);
            stop();
            return false;
        }
    }

    private void initGl(Surface encoderSurface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("无 EGL display");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
            throw new RuntimeException("eglInitialize 失败");
        }

        int[] attrs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, num, 0)
                || num[0] == 0) {
            throw new RuntimeException("eglChooseConfig 失败");
        }

        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0],
                EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("创建 EGLContext 失败");

        int[] surfAttrs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0],
                encoderSurface, surfAttrs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("创建 EGLSurface 失败");

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent 失败");
        }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (program == 0) throw new RuntimeException("编译着色器失败");

        uMvpLoc = GLES20.glGetUniformLocation(program, "uMvp");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTexLoc = GLES20.glGetUniformLocation(program, "uTex");
        uWmLoc = GLES20.glGetUniformLocation(program, "uWatermark");
        uHasWmLoc = GLES20.glGetUniformLocation(program, "uHasWm");
        uScreenSizeLoc = GLES20.glGetUniformLocation(program, "uScreenSize");
        uWmSizePxLoc = GLES20.glGetUniformLocation(program, "uWmSizePx");
        uModeLoc = GLES20.glGetUniformLocation(program, "uMode");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        setTexParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);

        GLES20.glGenTextures(1, tex, 0);
        wmTexId = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
        setTexParams(GLES20.GL_TEXTURE_2D);

        prepareWatermarkBitmap();

        // 预分配顶点缓冲与顶点属性位置（每帧复用）
        // Android 官方 Camera2 GL 示例的标准顶点顺序
        quadBuf = floatBuffer(new float[]{
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f,
        });
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
        Matrix.setIdentityM(mvpMatrix, 0);
        computeTransform();
        Log.i(TAG, "GL 初始化完成");
    }

    private static void setTexParams(int target) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void prepareWatermarkBitmap() {
        try {
            String sample = "2026-01-01 00:00:00";
            float textSize = Math.max(20, width / 40f);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(textSize);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            float tw = p.measureText(sample);
            int bw = (int) (tw + textSize);
            int bh = (int) (textSize * 1.7f);
            // 对齐到 2 的幂，避免部分 GPU 的 NPOT 限制
            bw = Integer.highestOneBit(Math.max(2, bw)) << 1;
            bh = Integer.highestOneBit(Math.max(2, bh)) << 1;

            wmBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            wmW = (float) bw / width;
            wmH = (float) bh / height;
            wmDirty = true;
        } catch (Throwable t) {
            Log.w(TAG, "准备水印位图失败", t);
        }
    }

    private void updateWatermarkIfNeeded() {
        long now = System.currentTimeMillis();
        if (!wmDirty && now - lastWmUpdate < 500) return;
        wmDirty = false;
        lastWmUpdate = now;
        if (wmBitmap == null) return;
        try {
            Canvas c = new Canvas(wmBitmap);
            c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
            float textSize = wmBitmap.getHeight() / 1.7f;
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextSize(textSize);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setShadowLayer(textSize * 0.12f, 1.5f, 1.5f, Color.BLACK);
            float pad = textSize * 0.45f;
            c.drawText(fmt.format(new Date()), pad, wmBitmap.getHeight() - pad, p);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, wmBitmap, 0);
        } catch (Throwable t) {
            Log.w(TAG, "更新水印纹理失败", t);
        }
    }

    private void onFrameAvailable() {
        if (!running) return;
        try {
            inputTexture.updateTexImage();
            inputTexture.getTransformMatrix(texMatrix);
            if (frameCount < 3) {
                Log.i(TAG, "RAW texMatrix[" + frameCount + "]=["
                        + texMatrix[0] + "," + texMatrix[1] + ","
                        + texMatrix[2] + "," + texMatrix[3] + " | "
                        + texMatrix[4] + "," + texMatrix[5] + ","
                        + texMatrix[6] + "," + texMatrix[7] + " | "
                        + texMatrix[8] + "," + texMatrix[9] + ","
                        + texMatrix[10] + "," + texMatrix[11] + " | "
                        + texMatrix[12] + "," + texMatrix[13] + ","
                        + texMatrix[14] + "," + texMatrix[15] + "]");
            }
            updateWatermarkIfNeeded();
            drawFrame();
            frameCount++;
            if (onFrame != null) onFrame.run();
            long c = frameCount;
            if (c == 1 || c % 300 == 0) {
                float[] m = texMatrix;
                Log.i(TAG, "帧#" + c + " texMatrix=[" +
                        m[0] + "," + m[1] + "," + m[2] + "," + m[3] + " / " +
                        m[4] + "," + m[5] + "," + m[6] + "," + m[7] + "]");
            }
        } catch (Throwable t) {
            if (frameCount % 300 == 0) Log.w(TAG, "绘制帧失败", t);
        }
    }

    private void drawFrame() {
        GLES20.glViewport(0, 0, width, height);
        // 不清屏：摄像头帧铺满整个画面，清屏反而多余
        GLES20.glUseProgram(program);

        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        quadBuf.position(2);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);

        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0);
        GLES20.glUniform1i(uModeLoc, mode);

        // 摄像头纹理
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTexLoc, 0);

        // 水印纹理
        if (wmBitmap != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
            GLES20.glUniform1i(uWmLoc, 1);
            GLES20.glUniform1f(uHasWmLoc, 1f);
            // 水印用屏幕像素坐标定位，绕开所有纹理变换
            GLES20.glUniform2f(uScreenSizeLoc, width, height);
            GLES20.glUniform2f(uWmSizePxLoc,
                    wmBitmap.getWidth(), wmBitmap.getHeight());
            if (frameCount == 0) {
                Log.i(TAG, "水印: screen=" + width + "x" + height
                        + " wmSize=" + wmBitmap.getWidth() + "x" + wmBitmap.getHeight()
                        + " wmTexId=" + wmTexId);
            }
        } else {
            GLES20.glUniform1f(uHasWmLoc, 0f);
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aTexLoc);

        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    private static FloatBuffer floatBuffer(float[] data) {
        ByteBuffer bb = ByteBuffer.allocateDirect(data.length * 4);
        bb.order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        fb.put(data);
        fb.position(0);
        return fb;
    }

    private static int buildProgram(String vs, String fs) {
        int v = compileShader(GLES20.GL_VERTEX_SHADER, vs);
        int f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs);
        if (v == 0 || f == 0) return 0;
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "链接失败: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int compileShader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "编译失败: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    public long getFrameCount() { return frameCount; }

    public void stop() {
        running = false;
        try {
            if (handler != null) {
                handler.post(() -> {
                    try {
                        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                            }
                            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                                EGL14.eglDestroyContext(eglDisplay, eglContext);
                            }
                            EGL14.eglTerminate(eglDisplay);
                        }
                    } catch (Throwable ignored) {}
                });
            }
            if (thread != null) {
                thread.quitSafely();
                thread.join(800);
            }
        } catch (Throwable ignored) {}
        try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
        try { if (inputTexture != null) inputTexture.release(); } catch (Throwable ignored) {}
        try { if (wmBitmap != null) wmBitmap.recycle(); } catch (Throwable ignored) {}
        inputSurface = null;
        inputTexture = null;
        wmBitmap = null;
        Log.i(TAG, "水印已停止，共 " + frameCount + " 帧");
    }
}
