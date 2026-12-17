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
 * 时间戳叠加渲染器（四角可调版）。
 *
 * 核心思路：不信任 HAL 给的 texMatrix，直接用四个角的纹理坐标控制画面方向。
 * 用户看画面后告诉我要把哪个角放到哪个位置，改 8 个数字即可。
 *
 * 顶点定义（屏幕坐标固定）：
 *   1 = 左上 (-1, +1)
 *   2 = 右上 (+1, +1)
 *   3 = 左下 (-1, -1)
 *   4 = 右下 (+1, -1)
 *
 * 每个顶点配一个纹理坐标 (u,v)，用系统属性 oldphonecam.uv 调整：
 *   "u1,v1,u2,v2,u3,v3,u4,v4"
 *   例如 "0,0,1,0,0,1,1,1" 表示纹理左上给屏幕左上
 */
public class QuadOverlay {

    private static final String TAG = "QuadOverlay";

    private static final String VERTEX_SHADER =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "  vTex = aTex;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform sampler2D uWatermark;\n" +
            "uniform vec2 uScreenSize;\n" +
            "uniform vec2 uWmSize;\n" +
            "uniform float uHasWm;\n" +
            "void main() {\n" +
            "  vec3 base = texture2D(uTex, vTex).rgb;\n" +
            "  if (uHasWm > 0.5) {\n" +
            // 用屏幕像素坐标定位，完全独立于纹理变换
            "    vec2 fc = gl_FragCoord.xy;\n" +
            "    vec2 rel = vec2(fc.x, uScreenSize.y - fc.y) / uWmSize;\n" +
            "    if (rel.x >= 0.0 && rel.x <= 1.0 && rel.y >= 0.0 && rel.y <= 1.0) {\n" +
            "      vec4 wm = texture2D(uWatermark, rel);\n" +
            "      base = mix(base, wm.rgb, wm.a);\n" +
            "    }\n" +
            "  }\n" +
            "  gl_FragColor = vec4(base, 1.0);\n" +
            "}\n";

    private final int width, height;

    private Surface inputSurface;
    private SurfaceTexture inputTexture;
    private final SimpleDateFormat fmt =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int texId, wmTexId, program;
    private int aPosLoc, aTexLoc, uTexLoc, uWmLoc, uScreenSizeLoc, uWmSizeLoc, uHasWmLoc;

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running;
    private long frameCount;

    private Bitmap wmBitmap;
    private FloatBuffer quadBuf;
    private long lastWmUpdate;

    public QuadOverlay(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public Surface getInputSurface() { return inputSurface; }

    public boolean start(Surface encoderSurface) {
        thread = new HandlerThread("quad-overlay");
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
                Log.e(TAG, "初始化失败", t);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(); } catch (InterruptedException ignored) {}
        if (!ok[0]) { stop(); return false; }

        try {
            inputTexture = new SurfaceTexture(texId);
            inputTexture.setDefaultBufferSize(width, height);
            inputSurface = new Surface(inputTexture);
            inputTexture.setOnFrameAvailableListener(st -> {
                if (running) handler.post(this::onFrame);
            }, handler);
            running = true;
            Log.i(TAG, "已启动 " + width + "x" + height);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "创建纹理失败", t);
            stop();
            return false;
        }
    }

    private void initGl(Surface encoderSurface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1);

        int[] attrs = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(eglDisplay, attrs, 0, cfgs, 0, 1, num, 0);

        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0],
                EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);

        int[] surfAttrs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0],
                encoderSurface, surfAttrs, 0);

        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);

        program = buildProgram();
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
        uTexLoc = GLES20.glGetUniformLocation(program, "uTex");
        uWmLoc = GLES20.glGetUniformLocation(program, "uWatermark");
        uScreenSizeLoc = GLES20.glGetUniformLocation(program, "uScreenSize");
        uWmSizeLoc = GLES20.glGetUniformLocation(program, "uWmSize");
        uHasWmLoc = GLES20.glGetUniformLocation(program, "uHasWm");

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        texId = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        setParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);

        GLES20.glGenTextures(1, t, 0);
        wmTexId = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
        setParams(GLES20.GL_TEXTURE_2D);

        prepareWatermark();
        buildQuad();
        Log.i(TAG, "GL 就绪");
    }

    private static void setParams(int target) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    /**
     * 构建四边形：屏幕位置固定，纹理坐标从系统属性读取。
     *
     * 属性格式：oldphonecam.uv = "u1,v1,u2,v2,u3,v3,u4,v4"
     *   对应 1=左上 2=右上 3=左下 4=右下
     * 默认值 "0,0 1,0 0,1 1,1"（纹理左上给屏幕左上）
     */
    private void buildQuad() {
        float[] uv = readUv();
        quadBuf = floatBuffer(new float[]{
                // x,  y,   u,        v
                -1f,  1f, uv[0], uv[1],   // 1 左上
                 1f,  1f, uv[2], uv[3],   // 2 右上
                -1f, -1f, uv[4], uv[5],   // 3 左下
                 1f, -1f, uv[6], uv[7],   // 4 右下
        });
        Log.i(TAG, "UV = [" + uv[0] + "," + uv[1] + " | " + uv[2] + "," + uv[3]
                + " | " + uv[4] + "," + uv[5] + " | " + uv[6] + "," + uv[7] + "]");
    }

    private float[] readUv() {
        float[] def = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"getprop", "oldphonecam.uv"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            r.close();
            if (line != null) {
                line = line.trim();
                if (!line.isEmpty()) {
                    String[] parts = line.split(",");
                    if (parts.length == 8) {
                        float[] out = new float[8];
                        for (int i = 0; i < 8; i++) {
                            out[i] = Float.parseFloat(parts[i].trim());
                        }
                        return out;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 UV 属性失败，用默认值", t);
        }
        return def;
    }

    private void prepareWatermark() {
        try {
            // 字号取画面高度的 1/20，1080p 下约 54px，720p 下约 36px
            float textSize = Math.max(22f, height / 20f);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(textSize);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            String sample = "2026-12-15 00:00:00";
            float tw = p.measureText(sample);
            int bw = (int) Math.ceil(tw + textSize * 0.6f);
            int bh = (int) Math.ceil(textSize * 1.5f);
            wmBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            lastWmUpdate = 0;
        } catch (Throwable t) {
            Log.w(TAG, "准备水印失败", t);
        }
    }

    private void updateWatermark(long now) {
        if (now - lastWmUpdate < 500 || wmBitmap == null) return;
        lastWmUpdate = now;
        try {
            Canvas c = new Canvas(wmBitmap);
            c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
            float textSize = wmBitmap.getHeight() / 1.5f;
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextSize(textSize);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setShadowLayer(textSize * 0.15f, 2f, 2f, Color.BLACK);
            float pad = textSize * 0.3f;
            c.drawText(fmt.format(new Date()), pad, wmBitmap.getHeight() - pad, p);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, wmBitmap, 0);
        } catch (Throwable t) {
            Log.w(TAG, "更新水印失败", t);
        }
    }

    private void onFrame() {
        if (!running) return;
        try {
            inputTexture.updateTexImage();
            updateWatermark(System.currentTimeMillis());
            draw();
            frameCount++;
            // 每 300 帧重读一次 UV，支持运行时 setprop 调整
            if (frameCount % 300 == 0) buildQuad();
        } catch (Throwable t) {
            if (frameCount % 300 == 0) Log.w(TAG, "绘制失败", t);
        }
    }

    private void draw() {
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(program);

        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        quadBuf.position(2);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTexLoc, 0);

        if (wmBitmap != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId);
            GLES20.glUniform1i(uWmLoc, 1);
            GLES20.glUniform1f(uHasWmLoc, 1f);
            GLES20.glUniform2f(uScreenSizeLoc, width, height);
            GLES20.glUniform2f(uWmSizeLoc, wmBitmap.getWidth(), wmBitmap.getHeight());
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

    private static int buildProgram() {
        int v = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (v == 0 || f == 0) throw new RuntimeException("编译着色器失败");
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "链接失败: " + GLES20.glGetProgramInfoLog(p));
            throw new RuntimeException("链接失败");
        }
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "编译失败: " + GLES20.glGetShaderInfoLog(s));
            return 0;
        }
        return s;
    }

    public long getFrameCount() { return frameCount; }

    public void stop() {
        running = false;
        try {
            if (handler != null) handler.post(() -> {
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
            if (thread != null) { thread.quitSafely(); thread.join(800); }
        } catch (Throwable ignored) {}
        try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
        try { if (inputTexture != null) inputTexture.release(); } catch (Throwable ignored) {}
        try { if (wmBitmap != null) wmBitmap.recycle(); } catch (Throwable ignored) {}
        inputSurface = null;
        inputTexture = null;
        wmBitmap = null;
        Log.i(TAG, "已停止，共 " + frameCount + " 帧");
    }
}
