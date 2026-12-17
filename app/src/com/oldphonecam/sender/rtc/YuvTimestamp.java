package com.oldphonecam.sender.rtc;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.Image;
import android.util.Log;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 时间戳烧录器（无需 OpenGL）。
 *
 * 原理：直接在 YUV_420_888 帧的 Y 平面上绘制时间戳字形。
 *
 * 为什么这样做：
 *   · 不引入 GL 中间层，因此完全不涉及 SurfaceTexture 的旋转/镜像问题
 *   · Y 平面是亮度数据，在指定矩形区域内把字符像素写进去即可
 *   · 时间戳画在编码之前，因此实时画面和录像都会带上
 *
 * 性能：只改写左上角一小块区域，1080p 下开销可忽略。
 */
public class YuvTimestamp {

    private static final String TAG = "YuvTimestamp";

    private final SimpleDateFormat fmt =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    /** 预渲染的字形位图，每秒更新一次 */
    private Bitmap stampBitmap;
    private int stampW, stampH;
    private int lastStampSecond = -1;

    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public YuvTimestamp() {
        textPaint.setColor(Color.WHITE);
        textPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        bgPaint.setColor(0xFF000000);
    }

    /**
     * 把当前时间戳写入 YUV 帧。
     *
     * @param image  相机输出的 YUV_420_888 图像
     * @param rot90  是否需要考虑旋转（仅影响绘制区域选择，不影响数据）
     */
    public void draw(Image image, boolean rot90) {
        if (image == null) return;
        try {
            int w = image.getWidth();
            int h = image.getHeight();
            long now = System.currentTimeMillis();
            int sec = (int) (now / 1000);
            if (sec != lastStampSecond || stampBitmap == null) {
                lastStampSecond = sec;
                renderStamp(w, h, now);
            }
            if (stampBitmap == null) return;

            Image.Plane yPlane = image.getPlanes()[0];
            ByteBuffer buf = yPlane.getBuffer();
            int rowStride = yPlane.getRowStride();
            int pixStride = yPlane.getPixelStride();

            // 时间戳放在左上角（按显示方向）
            int startX = Math.max(0, w / 100);
            int startY = Math.max(0, h / 100);

            int[] pixels = new int[stampW * stampH];
            stampBitmap.getPixels(pixels, 0, stampW, 0, 0, stampW, stampH);

            for (int y = 0; y < stampH; y++) {
                int dy = startY + y;
                if (dy >= h) break;
                int rowBase = dy * rowStride;
                for (int x = 0; x < stampW; x++) {
                    int dx = startX + x;
                    if (dx >= w) break;
                    int argb = pixels[y * stampW + x];
                    int a = (argb >>> 24) & 0xFF;
                    if (a < 40) continue;   // 透明处跳过，保留原画面
                    // 取亮度：白字白底 → 用灰度值
                    int r = (argb >> 16) & 0xFF;
                    int g = (argb >> 8) & 0xFF;
                    int b = argb & 0xFF;
                    int lum = (r * 77 + g * 151 + b * 28) >> 8;
                    int pos = rowBase + dx * pixStride;
                    if (pos < buf.capacity() && pos >= 0) {
                        // 按 alpha 与原亮度混合
                        int orig = buf.get(pos) & 0xFF;
                        int out = (lum * a + orig * (255 - a)) / 255;
                        buf.put(pos, (byte) out);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "写时间戳失败", t);
        }
    }

    /** 按帧尺寸渲染时间戳位图 */
    private void renderStamp(int frameW, int frameH, long now) {
        try {
            // 字号约为画面高度的 1/28，1080p 下约 38px
            float textSize = Math.max(14f, frameH / 28f);
            textPaint.setTextSize(textSize);
            String text = fmt.format(new Date(now));
            float tw = textPaint.measureText(text);
            stampW = (int) Math.ceil(tw + textSize * 0.6f);
            stampH = (int) Math.ceil(textSize * 1.5f);
            if (stampW <= 0 || stampH <= 0) return;

            if (stampBitmap == null
                    || stampBitmap.getWidth() != stampW
                    || stampBitmap.getHeight() != stampH) {
                if (stampBitmap != null) stampBitmap.recycle();
                stampBitmap = Bitmap.createBitmap(stampW, stampH, Bitmap.Config.ARGB_8888);
            }
            Canvas c = new Canvas(stampBitmap);
            c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
            // 半透明黑底，保证白字在亮背景下也能看清
            bgPaint.setAlpha(150);
            c.drawRect(0, 0, stampW, stampH, bgPaint);
            textPaint.setColor(Color.WHITE);
            c.drawText(text, textSize * 0.3f, stampH - textSize * 0.28f, textPaint);
        } catch (Throwable t) {
            Log.w(TAG, "渲染时间戳失败", t);
        }
    }

    public void release() {
        try { if (stampBitmap != null) stampBitmap.recycle(); } catch (Throwable ignored) {}
        stampBitmap = null;
    }
}
