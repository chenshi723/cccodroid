package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

/** 0-1000 参考网格绘制。App 进程与 VsCore（shell）共用，避免两套实现漂移。 */
final class ScreenGrid {

    private ScreenGrid() {
    }

    /** 返回叠加网格后的新位图；失败时返回原图。 */
    static Bitmap draw(Bitmap source) {
        if (source == null) {
            return null;
        }
        Bitmap out;
        try {
            out = source.copy(Bitmap.Config.ARGB_8888, true);
        } catch (Throwable t) {
            return source;
        }
        if (out == null) {
            return source;
        }
        Canvas canvas = new Canvas(out);
        int width = out.getWidth();
        int height = out.getHeight();
        if (width <= 0 || height <= 0) {
            return out;
        }

        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(0x4E00E5FF);
        line.setStrokeWidth(Math.max(1f, width / 1700f));
        for (int i = 0; i <= 10; i++) {
            float x = i * (width - 1) / 10f;
            float y = i * (height - 1) / 10f;
            canvas.drawLine(x, 0f, x, height - 1f, line);
            canvas.drawLine(0f, y, width - 1f, y, line);
        }

        // VsCore 跑在 app_process 里，MIUI/HyperOS 的字体桩会让 setTypeface 抛
        // "The Typeface is not fully initialized"。此时保留网格线、跳过刻度文字，
        // 坐标仍可按 11 条等分线换算。
        try {
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(0xFFFFFFFF);
            text.setTextSize(Math.max(14f, width / 80f));
            text.setTypeface(Typeface.DEFAULT_BOLD);
            Paint background = new Paint();
            background.setColor(0x91000000);
            float pad = Math.max(2f, text.getTextSize() / 6f);
            Paint.FontMetrics metrics = text.getFontMetrics();
            float textHeight = metrics.descent - metrics.ascent;

            for (int i = 0; i <= 10; i++) {
                String label = String.valueOf(i * 100);
                float textWidth = text.measureText(label);
                float x = i * (width - 1) / 10f;
                float y = i * (height - 1) / 10f;

                float tx = Math.min(Math.max(2f, x - textWidth / 2f),
                        Math.max(2f, width - textWidth - 2f));
                float ty = 2f - metrics.ascent;
                canvas.drawRect(tx - pad, 2f - pad, tx + textWidth + pad,
                        2f + textHeight + pad, background);
                canvas.drawText(label, tx, ty, text);

                if (i == 0) {
                    continue;
                }
                tx = 2f;
                ty = y - textHeight / 2f - metrics.ascent;
                ty = Math.min(Math.max(2f - metrics.ascent, ty),
                        Math.max(2f - metrics.ascent, height - 2f - metrics.descent));
                canvas.drawRect(tx - pad, ty + metrics.ascent - pad,
                        tx + textWidth + pad, ty + metrics.descent + pad, background);
                canvas.drawText(label, tx, ty, text);
            }
        } catch (Throwable ignored) {
            // 字体不可用时只保留网格线。
        }
        return out;
    }
}
