package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 视觉标注与帧特征工具：
 * - drawSom: 与 @eN 句柄严格对齐的 [N] Set-of-Marks 框线与角标叠加（空列表时回退 ScreenGrid.draw）。
 * - computeDHash: 9x8 灰度水平梯度 64-bit dHash（16 位小写十六进制）。
 * - cropBitmap: 边界安全钳位的原生分辨率局部裁剪。
 */
final class ScreenAnnotator {

    static final class SomBox {
        final int index;
        final Rect bounds;
        final String label;
        final String role;

        SomBox(int index, Rect bounds) {
            this(index, bounds, "", "");
        }

        SomBox(int index, Rect bounds, String label, String role) {
            this.index = index;
            this.bounds = bounds == null ? null : new Rect(bounds);
            this.label = label == null ? "" : label;
            this.role = role == null ? "" : role;
        }
    }

    private static final int[] PALETTE = new int[]{
            0xFF00E5FF, // Cyan
            0xFFFF9100, // Amber
            0xFF00E676, // Green
            0xFFFF4081, // Pink
            0xFF40C4FF, // Light Blue
            0xFFFFEA00, // Yellow
            0xFFE040FB, // Purple
            0xFFFF5252  // Coral Red
    };

    private ScreenAnnotator() {
    }

    /** 在截图中绘制与 @eN 一一对应的 [N] 标号框；若 boxes 为空则回退到 ScreenGrid.draw。 */
    static Bitmap drawSom(Bitmap source, List<SomBox> boxes) {
        if (source == null) {
            return null;
        }
        int srcWidth = source.getWidth();
        int srcHeight = source.getHeight();
        if (srcWidth <= 0 || srcHeight <= 0) {
            return source;
        }
        if (boxes == null || boxes.isEmpty()) {
            return ScreenGrid.draw(source);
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

        int width = out.getWidth();
        int height = out.getHeight();
        if (width <= 0 || height <= 0) {
            return out;
        }

        Canvas canvas = new Canvas(out);
        float strokeW = Math.max(2f, width / 420f);
        float labelSize = Math.max(13f, Math.min(24f, width / 56f));
        float padX = Math.max(4f, labelSize * 0.28f);
        float padY = Math.max(2f, labelSize * 0.16f);

        Paint haloStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        haloStroke.setStyle(Paint.Style.STROKE);
        haloStroke.setColor(0xB0000000);
        haloStroke.setStrokeWidth(strokeW + 2f);

        Paint boxStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        boxStroke.setStyle(Paint.Style.STROKE);
        boxStroke.setStrokeWidth(strokeW);

        Paint badgeBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        badgeBg.setStyle(Paint.Style.FILL);

        Paint badgeBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        badgeBorder.setStyle(Paint.Style.STROKE);
        badgeBorder.setColor(0xE6000000);
        badgeBorder.setStrokeWidth(Math.max(1f, strokeW * 0.6f));

        Paint textPaint = ScreenGrid.tryCreateTextPaint(labelSize);
        Paint.FontMetrics metrics = null;
        float fontTextHeight = 0f;
        if (textPaint != null) {
            textPaint.setColor(0xFF000000);
            try {
                metrics = textPaint.getFontMetrics();
                fontTextHeight = metrics.descent - metrics.ascent;
                if (fontTextHeight <= 0f || textPaint.measureText("[88]") <= 0f) {
                    textPaint = null;
                }
            } catch (Throwable ignored) {
                textPaint = null;
            }
        }
        Paint vectorPaint = ScreenGrid.createVectorTextPaint(0xFF000000, labelSize);

        List<RectF> placedBadges = new ArrayList<>();

        for (SomBox box : boxes) {
            if (box == null || box.bounds == null || box.index < 0) {
                continue;
            }
            int left = Math.max(0, Math.min(box.bounds.left, width - 1));
            int top = Math.max(0, Math.min(box.bounds.top, height - 1));
            int right = Math.max(left, Math.min(box.bounds.right, width));
            int bottom = Math.max(top, Math.min(box.bounds.bottom, height));
            if (right - left < 2 || bottom - top < 2) {
                continue;
            }

            int color = PALETTE[Math.abs(box.index) % PALETTE.length];
            RectF boxRect = new RectF(left, top, right, bottom);
            canvas.drawRect(boxRect, haloStroke);
            boxStroke.setColor(color);
            canvas.drawRect(boxRect, boxStroke);

            String tag = "[" + box.index + "]";
            boolean useFont = textPaint != null && metrics != null && fontTextHeight > 0f;
            float textW = 0f;
            if (useFont) {
                try {
                    textW = textPaint.measureText(tag);
                    if (textW <= 0f) {
                        useFont = false;
                    }
                } catch (Throwable ignored) {
                    useFont = false;
                }
            }
            float contentW = useFont ? textW : ScreenGrid.measureVectorTextWidth(tag, labelSize);
            float contentH = useFont ? fontTextHeight : labelSize;
            float badgeW = contentW + padX * 2f;
            float badgeH = contentH + padY * 2f;

            RectF badgeRect = placeBadge(left, top, right, bottom, badgeW, badgeH,
                    width, height, placedBadges);
            placedBadges.add(badgeRect);

            badgeBg.setColor(color);
            canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBg);
            canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBorder);

            float textLeft = badgeRect.left + padX;
            float textTop = badgeRect.top + padY;
            if (useFont) {
                try {
                    canvas.drawText(tag, textLeft, textTop - metrics.ascent, textPaint);
                    continue;
                } catch (Throwable ignored) {
                }
            }
            ScreenGrid.drawVectorText(canvas, tag, textLeft, textTop, labelSize, vectorPaint);
        }
        return out;
    }

    private static RectF placeBadge(float left, float top, float right, float bottom,
                                    float badgeW, float badgeH, int screenW, int screenH,
                                    List<RectF> placed) {
        float maxL = Math.max(0f, screenW - badgeW);
        float maxT = Math.max(0f, screenH - badgeH);
        float[][] candidates = new float[][]{
                {left, Math.max(0f, top - badgeH)},     // 上方左对齐
                {left, top},                             // 框内左上角
                {right - badgeW, Math.max(0f, top - badgeH)}, // 上方右对齐
                {left, bottom},                          // 下方左对齐
                {right - badgeW, bottom - badgeH}        // 框内右下角
        };
        RectF best = null;
        for (float[] cand : candidates) {
            float cl = Math.max(0f, Math.min(cand[0], maxL));
            float ct = Math.max(0f, Math.min(cand[1], maxT));
            RectF r = new RectF(cl, ct, cl + badgeW, ct + badgeH);
            if (!overlapsAny(r, placed)) {
                return r;
            }
            if (best == null) {
                best = r;
            }
        }
        return best;
    }

    private static boolean overlapsAny(RectF candidate, List<RectF> placed) {
        for (int i = 0; i < placed.size(); i++) {
            if (RectF.intersects(candidate, placed.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** 计算 64-bit 感知差值哈希（9x8 灰度水平梯度），返回 16 位十六进制字符串。 */
    static String computeDHash(Bitmap source) {
        if (source == null || source.isRecycled()
                || source.getWidth() <= 0 || source.getHeight() <= 0) {
            return "";
        }
        Bitmap scaled = null;
        boolean needRecycle = false;
        try {
            if (source.getWidth() == 9 && source.getHeight() == 8) {
                scaled = source;
            } else {
                scaled = Bitmap.createScaledBitmap(source, 9, 8, true);
                needRecycle = (scaled != null && scaled != source);
            }
            if (scaled == null) {
                return "";
            }
            int[] pixels = new int[9 * 8];
            scaled.getPixels(pixels, 0, 9, 0, 0, 9, 8);
            int[] luma = new int[72];
            for (int i = 0; i < 72; i++) {
                int c = pixels[i];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                luma[i] = (r * 77 + g * 150 + b * 29) >> 8;
            }
            long hash = 0L;
            int bit = 0;
            for (int y = 0; y < 8; y++) {
                int row = y * 9;
                for (int x = 0; x < 8; x++) {
                    if (luma[row + x] > luma[row + x + 1]) {
                        hash |= (1L << bit);
                    }
                    bit++;
                }
            }
            return String.format(Locale.US, "%016x", hash);
        } catch (Throwable t) {
            return "";
        } finally {
            if (needRecycle && !scaled.isRecycled()) {
                scaled.recycle();
            }
        }
    }

    /** 按屏幕坐标安全裁剪位图（自动钳位到源图范围；空区域返回 null）。 */
    static Bitmap cropBitmap(Bitmap source, Rect crop) {
        if (source == null || source.isRecycled()) {
            return null;
        }
        int w = source.getWidth();
        int h = source.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }
        if (crop == null) {
            return source;
        }
        int left = Math.max(0, Math.min(crop.left, crop.right));
        int top = Math.max(0, Math.min(crop.top, crop.bottom));
        int right = Math.min(w, Math.max(crop.left, crop.right));
        int bottom = Math.min(h, Math.max(crop.top, crop.bottom));
        if (right <= left || bottom <= top) {
            return null;
        }
        if (left == 0 && top == 0 && right == w && bottom == h) {
            return source;
        }
        try {
            return Bitmap.createBitmap(source, left, top, right - left, bottom - top);
        } catch (Throwable t) {
            return null;
        }
    }
}
