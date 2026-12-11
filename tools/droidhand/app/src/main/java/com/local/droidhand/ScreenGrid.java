package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

/** 0-1000 参考网格绘制。App 进程与 VsCore（shell）共用，避免两套实现漂移。 */
final class ScreenGrid {

    // 7-segment bitmask: bit0=a(top), bit1=b(top-right), bit2=c(bottom-right),
    // bit3=d(bottom), bit4=e(bottom-left), bit5=f(top-left), bit6=g(middle).
    private static final int[] DIGIT_SEGMENTS = new int[]{
            0x3F, // 0
            0x06, // 1
            0x5B, // 2
            0x4F, // 3
            0x66, // 4
            0x6D, // 5
            0x7D, // 6
            0x07, // 7
            0x7F, // 8
            0x6F  // 9
    };

    private ScreenGrid() {
    }

    /** 在可变 ARGB_8888 位图上直接叠加高对比度 0-1000 网格；失败时返回原图。 */
    static Bitmap draw(Bitmap source) {
        if (source == null) {
            return null;
        }
        int srcWidth = source.getWidth();
        int srcHeight = source.getHeight();
        if (srcWidth <= 0 || srcHeight <= 0) {
            return source;
        }
        Bitmap out;
        if (source.isMutable() && source.getConfig() == Bitmap.Config.ARGB_8888) {
            out = source;
        } else {
            try {
                out = source.copy(Bitmap.Config.ARGB_8888, true);
            } catch (Throwable t) {
                return source;
            }
            if (out == null) {
                return source;
            }
        }
        Canvas canvas = new Canvas(out);
        int width = out.getWidth();
        int height = out.getHeight();
        if (width <= 0 || height <= 0) {
            return out;
        }

        // 高对比度双层网格线（暗色外描边 + 亮青色内线），保证白底/黑底均清晰可见。
        Paint haloLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        haloLine.setColor(0x58000000);
        haloLine.setStrokeWidth(Math.max(2f, width / 900f));

        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(0x8800E5FF);
        line.setStrokeWidth(Math.max(1f, width / 1700f));

        for (int i = 0; i <= 10; i++) {
            float x = i * (width - 1) / 10f;
            float y = i * (height - 1) / 10f;
            canvas.drawLine(x, 0f, x, height - 1f, haloLine);
            canvas.drawLine(0f, y, width - 1f, y, haloLine);
            canvas.drawLine(x, 0f, x, height - 1f, line);
            canvas.drawLine(0f, y, width - 1f, y, line);
        }

        float labelSize = Math.max(14f, width / 80f);
        float pad = Math.max(2f, labelSize / 6f);

        Paint background = new Paint();
        background.setStyle(Paint.Style.FILL);
        background.setColor(0xD8000000);

        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(Math.max(1f, width / 1200f));
        border.setColor(0x9900E5FF);

        // 优先尝试系统字体，若 Typeface 抛异常或 measureText 返回 0（HyperOS app_process 常见异常），
        // 自动退化到内置 7 段矢量数字绘制器。
        Paint textPaint = tryCreateTextPaint(labelSize);
        Paint vectorPaint = createVectorTextPaint(0xFFFFFFFF, labelSize);

        Paint.FontMetrics metrics = null;
        float fontTextHeight = 0f;
        if (textPaint != null) {
            try {
                metrics = textPaint.getFontMetrics();
                fontTextHeight = metrics.descent - metrics.ascent;
                if (fontTextHeight <= 0f || textPaint.measureText("1000") <= 0f) {
                    textPaint = null;
                }
            } catch (Throwable ignored) {
                textPaint = null;
            }
        }

        boolean skipOddX = width < 600;
        boolean skipOddY = height < 600;

        for (int i = 0; i <= 10; i++) {
            String label = String.valueOf(i * 100);
            float x = i * (width - 1) / 10f;
            float y = i * (height - 1) / 10f;

            if (!(skipOddX && (i & 1) == 1)) {
                drawLabel(canvas, label, x, 2f, true, width, height,
                        pad, labelSize, textPaint, metrics, fontTextHeight,
                        background, border, vectorPaint);
            }

            if (i == 0 || (skipOddY && (i & 1) == 1)) {
                continue;
            }
            drawLabel(canvas, label, 2f, y, false, width, height,
                    pad, labelSize, textPaint, metrics, fontTextHeight,
                    background, border, vectorPaint);
        }
        return out;
    }

    private static void drawLabel(Canvas canvas, String label, float anchorX, float anchorY,
                                  boolean horizontalTop, int width, int height,
                                  float pad, float labelSize, Paint textPaint,
                                  Paint.FontMetrics metrics, float fontTextHeight,
                                  Paint background, Paint border, Paint vectorPaint) {
        boolean useFont = textPaint != null && metrics != null && fontTextHeight > 0f;
        float textWidth = 0f;
        if (useFont) {
            try {
                textWidth = textPaint.measureText(label);
                if (textWidth <= 0f) {
                    useFont = false;
                }
            } catch (Throwable ignored) {
                useFont = false;
            }
        }
        float boxW = useFont ? textWidth : measureVectorTextWidth(label, labelSize);
        float boxH = useFont ? fontTextHeight : labelSize;

        float left;
        float top;
        if (horizontalTop) {
            left = Math.min(Math.max(2f, anchorX - boxW / 2f),
                    Math.max(2f, width - boxW - 2f));
            top = 2f;
        } else {
            left = 2f;
            top = Math.min(Math.max(2f, anchorY - boxH / 2f),
                    Math.max(2f, height - boxH - 2f));
        }

        float bgLeft = left - pad;
        float bgTop = top - pad;
        float bgRight = left + boxW + pad;
        float bgBottom = top + boxH + pad;
        canvas.drawRect(bgLeft, bgTop, bgRight, bgBottom, background);
        canvas.drawRect(bgLeft, bgTop, bgRight, bgBottom, border);

        if (useFont) {
            try {
                float baseline = top - metrics.ascent;
                canvas.drawText(label, left, baseline, textPaint);
                return;
            } catch (Throwable ignored) {
                // 运行期 drawText 失败时平滑退化到矢量数字。
            }
        }
        drawVectorText(canvas, label, left, top, labelSize, vectorPaint);
    }

    static Paint tryCreateTextPaint(float textSize) {
        try {
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(0xFFFFFFFF);
            text.setTextSize(textSize);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            return text;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Paint createVectorTextPaint(int color, float digitHeight) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(Math.max(1.5f, digitHeight / 8.0f));
        return paint;
    }

    static float measureVectorTextWidth(String text, float digitHeight) {
        if (text == null || text.isEmpty()) {
            return 0f;
        }
        float dw = digitHeight * 0.54f;
        float gap = Math.max(2f, digitHeight * 0.20f);
        int len = text.length();
        float total = 0f;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            float charW = (c == '[' || c == ']') ? dw * 0.72f : dw;
            total += charW;
            if (i + 1 < len) {
                total += gap;
            }
        }
        return total;
    }

    static void drawVectorText(Canvas canvas, String text, float x, float topY,
                               float digitHeight, Paint paint) {
        if (canvas == null || text == null || text.isEmpty()) {
            return;
        }
        Paint strokePaint = paint != null ? paint : createVectorTextPaint(0xFFFFFFFF, digitHeight);
        float dw = digitHeight * 0.54f;
        float gap = Math.max(2f, digitHeight * 0.20f);
        float sw = strokePaint.getStrokeWidth();
        float inset = Math.max(0.8f, sw * 0.5f);
        float ty = topY + inset;
        float my = topY + digitHeight * 0.5f;
        float by = topY + digitHeight - inset;

        float curX = x;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                float lx = curX + inset;
                float rx = curX + dw - inset;
                int mask = DIGIT_SEGMENTS[c - '0'];
                if ((mask & 0x01) != 0) canvas.drawLine(lx, ty, rx, ty, strokePaint); // a
                if ((mask & 0x02) != 0) canvas.drawLine(rx, ty, rx, my, strokePaint); // b
                if ((mask & 0x04) != 0) canvas.drawLine(rx, my, rx, by, strokePaint); // c
                if ((mask & 0x08) != 0) canvas.drawLine(lx, by, rx, by, strokePaint); // d
                if ((mask & 0x10) != 0) canvas.drawLine(lx, my, lx, by, strokePaint); // e
                if ((mask & 0x20) != 0) canvas.drawLine(lx, ty, lx, my, strokePaint); // f
                if ((mask & 0x40) != 0) canvas.drawLine(lx, my, rx, my, strokePaint); // g
                curX += dw + gap;
            } else if (c == '[') {
                float charW = dw * 0.72f;
                float lx = curX + inset;
                float rx = curX + charW - inset;
                canvas.drawLine(lx, ty, rx, ty, strokePaint);
                canvas.drawLine(lx, ty, lx, by, strokePaint);
                canvas.drawLine(lx, by, rx, by, strokePaint);
                curX += charW + gap;
            } else if (c == ']') {
                float charW = dw * 0.72f;
                float lx = curX + inset;
                float rx = curX + charW - inset;
                canvas.drawLine(lx, ty, rx, ty, strokePaint);
                canvas.drawLine(rx, ty, rx, by, strokePaint);
                canvas.drawLine(lx, by, rx, by, strokePaint);
                curX += charW + gap;
            } else if (c == '-') {
                float lx = curX + inset;
                float rx = curX + dw - inset;
                canvas.drawLine(lx, my, rx, my, strokePaint);
                curX += dw + gap;
            } else {
                curX += dw + gap;
            }
        }
    }
}
