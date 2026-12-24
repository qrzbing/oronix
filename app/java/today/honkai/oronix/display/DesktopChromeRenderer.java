package today.honkai.oronix.display;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import java.nio.ByteBuffer;

/**
 * Lightweight CPU renderer producing premultiplied RGBA8888 SSD window frames
 * (titlebar, icon, Unicode title, min/max/close buttons, border, and opaque content backing)
 * uploaded once per state change to a window's ASurfaceControl decoration layer.
 */
final class DesktopChromeRenderer {
    private static final int COLOR_BG_FOCUSED = 0xFF1E2433;
    private static final int COLOR_BG_UNFOCUSED = 0xFF151924;
    private static final int COLOR_BORDER_FOCUSED = 0xFF4F6B9B;
    private static final int COLOR_BORDER_UNFOCUSED = 0xFF283145;
    private static final int COLOR_CONTENT_BACKING = 0xFF0E1118;
    private static final int COLOR_TITLE_FOCUSED = 0xFFF1F5F9;
    private static final int COLOR_TITLE_UNFOCUSED = 0xFF94A3B8;
    private static final int COLOR_GLYPH_FOCUSED = 0xFFE2E8F0;
    private static final int COLOR_GLYPH_UNFOCUSED = 0xFF64748B;
    private static final int COLOR_CLOSE_PILL = 0x33EF4444;
    private static final int COLOR_CLOSE_GLYPH = 0xFFFCA5A5;
    private static final int COLOR_DIVIDER = 0x26FFFFFF;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    DesktopChromeRenderer() {
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
    }

    /**
     * Renders an SSD frame of size {@code decoW x decoH} into premultiplied RGBA8888 bytes
     * suitable for {@code WaylandServer.setDesktopDeco()}.
     */
    byte[] render(DesktopWindowManagerLogic.ChromeMetrics m,
                  int decoW, int decoH, boolean floating,
                  boolean focused, boolean maximizedOrSnapped,
                  String title, Bitmap icon, float density) {
        if (decoW <= 0 || decoH <= 0 || decoW > 8192 || decoH > 8192) return null;
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(decoW, decoH, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);

            int titleH = Math.min(m.titleBarH, decoH);
            int border = floating ? m.borderPx : 0;
            float d = Math.max(0.75f, density);

            /* 1. Outer frame / border backing */
            fillPaint.setColor(focused ? COLOR_BORDER_FOCUSED : COLOR_BORDER_UNFOCUSED);
            c.drawRect(0f, 0f, decoW, decoH, fillPaint);

            /* 2. Titlebar fill */
            fillPaint.setColor(focused ? COLOR_BG_FOCUSED : COLOR_BG_UNFOCUSED);
            c.drawRect(border, floating ? border : 0f, decoW - border, titleH, fillPaint);

            /* 3. Opaque dark backing behind client area (prevents resize/first-frame flicker) */
            if (decoH > titleH + border) {
                fillPaint.setColor(COLOR_CONTENT_BACKING);
                c.drawRect(border, titleH, decoW - border, decoH - border, fillPaint);
            }

            /* 4. Subtle divider between titlebar and content */
            fillPaint.setColor(COLOR_DIVIDER);
            c.drawRect(border, Math.max(0, titleH - 1), decoW - border, titleH, fillPaint);

            /* 5. Left icon + ellipsized title */
            int padX = Math.round(8f * d);
            int textLeft = border + padX;
            int btnsRight = decoW - border;
            int btnsLeft = Math.max(textLeft, btnsRight - m.btnWidthPx * 3);

            if (icon != null && !icon.isRecycled()) {
                int iconSz = Math.max(12, Math.min(Math.round(16f * d), titleH - Math.round(8f * d)));
                int iy = (titleH - iconSz) / 2;
                if (textLeft + iconSz + Math.round(6f * d) < btnsLeft) {
                    c.drawBitmap(icon, null, new Rect(textLeft, iy, textLeft + iconSz, iy + iconSz), bmpPaint);
                    textLeft += iconSz + Math.round(6f * d);
                }
            }

            int availTitleW = btnsLeft - textLeft - padX;
            if (availTitleW > Math.round(12f * d)) {
                titlePaint.setColor(focused ? COLOR_TITLE_FOCUSED : COLOR_TITLE_UNFOCUSED);
                titlePaint.setTextSize(Math.max(10f, 12.5f * d));
                String safeTitle = (title != null && !title.isEmpty()) ? title : "Linux";
                CharSequence ellip = TextUtils.ellipsize(safeTitle, titlePaint, availTitleW, TextUtils.TruncateAt.END);
                Paint.FontMetrics fm = titlePaint.getFontMetrics();
                float baseline = (titleH - (fm.ascent + fm.descent)) * 0.5f;
                c.drawText(ellip, 0, ellip.length(), textLeft, baseline, titlePaint);
            }

            /* 6. Right window control buttons: [ - ] [ □ ] [ × ] */
            float bw = m.btnWidthPx;
            float cy = titleH * 0.5f;
            float glyphR = Math.max(3.5f, Math.min(4.8f * d, titleH * 0.22f));
            strokePaint.setStrokeWidth(Math.max(1.4f, 1.6f * d));

            /* Minimize button */
            float minCx = btnsRight - bw * 2.5f;
            if (minCx - glyphR > border) {
                strokePaint.setColor(focused ? COLOR_GLYPH_FOCUSED : COLOR_GLYPH_UNFOCUSED);
                c.drawLine(minCx - glyphR, cy + glyphR * 0.35f, minCx + glyphR, cy + glyphR * 0.35f, strokePaint);
            }

            /* Maximize / Restore button */
            float maxCx = btnsRight - bw * 1.5f;
            if (maxCx - glyphR > border) {
                strokePaint.setColor(focused ? COLOR_GLYPH_FOCUSED : COLOR_GLYPH_UNFOCUSED);
                if (maximizedOrSnapped) {
                    float off = glyphR * 0.38f;
                    float sz = glyphR * 1.45f;
                    c.drawRect(maxCx - sz * 0.5f - off * 0.4f, cy - sz * 0.5f + off * 0.5f,
                        maxCx + sz * 0.5f - off * 0.4f, cy + sz * 0.5f + off * 0.5f, strokePaint);
                    c.drawLine(maxCx - sz * 0.5f + off * 0.6f, cy - sz * 0.5f - off * 0.5f,
                        maxCx + sz * 0.5f + off * 0.6f, cy - sz * 0.5f - off * 0.5f, strokePaint);
                    c.drawLine(maxCx + sz * 0.5f + off * 0.6f, cy - sz * 0.5f - off * 0.5f,
                        maxCx + sz * 0.5f + off * 0.6f, cy + sz * 0.5f - off * 0.5f, strokePaint);
                } else {
                    c.drawRect(maxCx - glyphR, cy - glyphR * 0.85f, maxCx + glyphR, cy + glyphR * 0.85f, strokePaint);
                }
            }

            /* Close button */
            float closeCx = btnsRight - bw * 0.5f;
            if (closeCx - glyphR > border) {
                if (focused) {
                    fillPaint.setColor(COLOR_CLOSE_PILL);
                    float pillR = Math.min(bw * 0.36f, titleH * 0.38f);
                    c.drawRoundRect(new RectF(closeCx - pillR, cy - pillR, closeCx + pillR, cy + pillR),
                        pillR * 0.5f, pillR * 0.5f, fillPaint);
                }
                strokePaint.setColor(focused ? COLOR_CLOSE_GLYPH : COLOR_GLYPH_UNFOCUSED);
                c.drawLine(closeCx - glyphR * 0.85f, cy - glyphR * 0.85f, closeCx + glyphR * 0.85f, cy + glyphR * 0.85f, strokePaint);
                c.drawLine(closeCx + glyphR * 0.85f, cy - glyphR * 0.85f, closeCx - glyphR * 0.85f, cy + glyphR * 0.85f, strokePaint);
            }

            byte[] out = new byte[decoW * decoH * 4];
            bmp.copyPixelsToBuffer(ByteBuffer.wrap(out));
            return out;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }
}
