package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.DragEvent;
import android.view.MotionEvent;
import android.view.View;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * Full-surface, 100% touch-passthrough visual debug overlay that highlights the active
 * Wayland zwp_text_input_v3 cursor rectangle, CursorAnchorInfo insertion marker + baseline,
 * and tap-to-reshow hit zone using colored translucent overlays.
 */
final class ImeDebugOverlayView extends View {
    private final float density;
    private final Paint tapFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tapStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint anchorLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpRect = new RectF();

    private ImePolicyLogic.ImeDebugSnapshot snapshot;

    ImeDebugOverlayView(Context ctx) {
        super(ctx);
        this.density = Math.max(1f, ctx.getResources().getDisplayMetrics().density);
        setClickable(false);
        setLongClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setWillNotDraw(false);

        tapFillPaint.setStyle(Paint.Style.FILL);
        tapFillPaint.setColor(0x16FFD54F);

        tapStrokePaint.setStyle(Paint.Style.STROKE);
        tapStrokePaint.setColor(0x88FFD54F);
        tapStrokePaint.setStrokeWidth(1f * density);
        tapStrokePaint.setPathEffect(new DashPathEffect(new float[]{ 6f * density, 4f * density }, 0f));

        haloFillPaint.setStyle(Paint.Style.FILL);
        haloFillPaint.setColor(0x2800E5FF);

        curFillPaint.setStyle(Paint.Style.FILL);
        curFillPaint.setColor(0x4000E5FF);

        curStrokePaint.setStyle(Paint.Style.STROKE);
        curStrokePaint.setColor(0xE600E5FF);
        curStrokePaint.setStrokeWidth(1.5f * density);

        anchorLinePaint.setStyle(Paint.Style.STROKE);
        anchorLinePaint.setColor(0xFFFF4081);
        anchorLinePaint.setStrokeWidth(2.5f * density);
        anchorLinePaint.setStrokeCap(Paint.Cap.ROUND);

        badgeBgPaint.setStyle(Paint.Style.FILL);
        badgeBgPaint.setColor(0xCC111419);

        badgeStrokePaint.setStyle(Paint.Style.STROKE);
        badgeStrokePaint.setColor(0xCC00E5FF);
        badgeStrokePaint.setStrokeWidth(1f * density);

        badgeTextPaint.setColor(0xFFF3F4F6);
        badgeTextPaint.setTypeface(Typeface.MONOSPACE);
        badgeTextPaint.setTextSize(10.5f * density);
    }

    void setSnapshot(ImePolicyLogic.ImeDebugSnapshot snap) {
        this.snapshot = snap;
        if (getVisibility() == View.VISIBLE) {
            invalidate();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        return false;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        return false;
    }

    @Override
    public boolean dispatchDragEvent(DragEvent event) {
        return false;
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        ImePolicyLogic.ImeDebugSnapshot s = snapshot;
        if (s == null) return;
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0) return;

        if (s.hasCursor && s.mappedCursorBox != null) {
            /* 1. Tap-to-reshow hit zone (translucent yellow + dashed border) */
            if (s.tapZone != null) {
                tmpRect.set(
                    Math.max(0f, s.tapZone.left),
                    Math.max(0f, s.tapZone.top),
                    Math.min(vw, s.tapZone.right),
                    Math.min(vh, s.tapZone.bottom));
                if (tmpRect.width() > 0f && tmpRect.height() > 0f) {
                    c.drawRect(tmpRect, tapFillPaint);
                    c.drawRect(tmpRect, tapStrokePaint);
                }
            }

            /* 2. Mapped Wayland cursor / input rectangle (translucent cyan + border) */
            ImePolicyLogic.RectBox b = s.mappedCursorBox;
            float bw = b.right - b.left;
            if (bw < 10f * density) {
                float padX = 6f * density;
                float padY = 2f * density;
                tmpRect.set(b.left - padX, b.top - padY, b.right + padX, b.bottom + padY);
                c.drawRoundRect(tmpRect, 3f * density, 3f * density, haloFillPaint);
            }
            tmpRect.set(b.left, b.top, b.right, b.bottom);
            c.drawRect(tmpRect, curFillPaint);
            c.drawRect(tmpRect, curStrokePaint);

            /* 3. CursorAnchorInfo insertion marker line + baseline tick (bright magenta) */
            if (s.mappedAnchor != null) {
                ImePolicyLogic.CursorAnchorRect a = s.mappedAnchor;
                c.drawLine(a.x, a.top, a.x, a.bottom, anchorLinePaint);
                float tick = 5f * density;
                c.drawLine(a.x - tick, a.baseline, a.x + tick, a.baseline, anchorLinePaint);
            }

            /* 4. Floating coordinate/state pill near the cursor rect */
            drawBadge(c, s.formatOverlayBadge(), b.left, b.top, b.bottom, vw, vh);
        } else if (s.binding.isBound() || s.override != ImePolicyLogic.UserOverride.AUTO) {
            /* Bound or manually pinned without a cursor rect (e.g. X11, terminal, PIN_DIRECT): subtle status chip */
            String txt = "NO CURSOR · " + s.formatOverlayBadge();
            float tw = badgeTextPaint.measureText(txt);
            float x = Math.max(8f * density, (vw - tw) * 0.5f);
            float y = vh - 36f * density;
            drawBadge(c, txt, x, y, y, vw, vh);
        }
    }

    private void drawBadge(Canvas c, String text, float anchorLeft, float anchorTop,
                           float anchorBottom, int vw, int vh) {
        if (text == null || text.isEmpty()) return;
        Paint.FontMetrics fm = badgeTextPaint.getFontMetrics();
        float textW = badgeTextPaint.measureText(text);
        float textH = fm.descent - fm.ascent;
        float padH = 6f * density;
        float padV = 3f * density;
        float pillW = textW + padH * 2f;
        float pillH = textH + padV * 2f;
        float gap = 5f * density;

        float left = Math.max(4f * density, Math.min(vw - pillW - 4f * density, anchorLeft));
        float top = anchorTop - pillH - gap;
        if (top < 4f * density) {
            top = Math.min(vh - pillH - 4f * density, anchorBottom + gap);
        }
        tmpRect.set(left, top, left + pillW, top + pillH);
        float r = 5f * density;
        c.drawRoundRect(tmpRect, r, r, badgeBgPaint);
        c.drawRoundRect(tmpRect, r, r, badgeStrokePaint);
        c.drawText(text, left + padH, top + padV - fm.ascent, badgeTextPaint);
    }
}
