package today.honkai.oronix;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * Lightweight API 26-28 Canvas arrow fallback overlay when ASurfaceControl hardware
 * cursor layers are unavailable. Never allocated on API 29+ (WaylandServer.hasSurfaceControl()).
 */
final class FallbackCursorView extends View {
    private final View anchorView;
    private final Path arrow = new Path();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float cursorX = -1f, cursorY = -1f;

    FallbackCursorView(Context ctx, View anchorView) {
        super(ctx);
        this.anchorView = anchorView;
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        float d = Math.max(1f, ctx.getResources().getDisplayMetrics().density);
        arrow.moveTo(0f, 0f);
        arrow.lineTo(0f, 17f * d);
        arrow.lineTo(4.2f * d, 13.0f * d);
        arrow.lineTo(7.2f * d, 19.2f * d);
        arrow.lineTo(9.8f * d, 18.0f * d);
        arrow.lineTo(6.8f * d, 11.8f * d);
        arrow.lineTo(12.2f * d, 11.8f * d);
        arrow.close();
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(Color.WHITE);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(Color.BLACK);
        stroke.setStrokeWidth(Math.max(1.5f, 1.4f * d));
        stroke.setStrokeJoin(Paint.Join.MITER);
        stroke.setStrokeCap(Paint.Cap.ROUND);
    }

    void update(float x, float y) {
        cursorX = x;
        cursorY = y;
        if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
        invalidate();
    }

    void hide() {
        cursorX = -1f;
        cursorY = -1f;
        if (getVisibility() != View.GONE) setVisibility(View.GONE);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (anchorView == null || cursorX < 0f || cursorY < 0f) return;
        canvas.save();
        canvas.translate(anchorView.getLeft() - getLeft() + cursorX, anchorView.getTop() - getTop() + cursorY);
        canvas.drawPath(arrow, fill);
        canvas.drawPath(arrow, stroke);
        canvas.restore();
    }
}
