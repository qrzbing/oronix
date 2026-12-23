package today.honkai.oronix.input;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;

/**
 * Draggable, edge-snapping floating IME toggle button attached to WaylandActivity's root FrameLayout.
 */
final class FloatingImeButton extends ImageButton {
    interface Host {
        View getRootView();
        int getGestureInsetLeft();
        int getGestureInsetRight();
        int getOverlayBottomInset();
        void setExclusionRect(Rect rect);
        void onToggleRequested();
    }

    private final Host host;
    private final GradientDrawable bg;
    private int dragSlopSq;
    private float downRawX, downRawY, startTx, startTy;
    private boolean dragging;

    FloatingImeButton(Context ctx, Host host, int dragSlopSq) {
        super(ctx);
        this.host = host;
        this.dragSlopSq = dragSlopSq;

        bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x991C1F26);
        bg.setStroke(dp(1), 0x4DFFFFFF);
        setBackground(bg);
        setImageResource(R.drawable.ic_keyboard);
        setColorFilter(Color.WHITE);
        setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(10);
        setPadding(pad, pad, pad, pad);
        setElevation(dp(4));
        setFocusable(false);
        setFocusableInTouchMode(false);
        setOnClickListener(v -> host.onToggleRequested());
    }

    void setDragSlopSq(int dragSlopSq) {
        this.dragSlopSq = dragSlopSq;
    }

    void attachTo(FrameLayout root) {
        if (root == null) return;
        int sz = dp(44);
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(sz, sz, Gravity.BOTTOM | Gravity.END);
        klp.setMargins(dp(12), dp(12), dp(12), dp(72));
        root.addView(this, klp);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (ev == null) return false;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                startTx = getTranslationX();
                startTy = getTranslationY();
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                if (!dragging && dx * dx + dy * dy > dragSlopSq) dragging = true;
                if (dragging) {
                    setTranslationX(startTx + dx);
                    setTranslationY(startTy + dy);
                    clampPosition(false);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (dragging) clampPosition(true);
                else performClick();
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) clampPosition(true);
                dragging = false;
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    void updateImeMargin(int liftPx) {
        View root = host.getRootView();
        if (root == null) return;
        ViewGroup.LayoutParams raw = getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        int baseBottom = dp(72);
        int want = liftPx > 0
            ? Math.max(baseBottom, Math.max(0, liftPx - root.getPaddingBottom()) + dp(12))
            : baseBottom;
        if (lp.bottomMargin != want) {
            lp.bottomMargin = want;
            setLayoutParams(lp);
        }
    }

    void clampPosition(boolean snapEdge) {
        View root = host.getRootView();
        if (root == null || getVisibility() != View.VISIBLE) return;
        int bw = getWidth(), bh = getHeight();
        int rw = root.getWidth(), rh = root.getHeight();
        if (bw <= 0 || bh <= 0 || rw <= 0 || rh <= 0) return;
        int m = dp(12);
        int leftBound = Math.max(root.getPaddingLeft() + m, host.getGestureInsetLeft() + dp(4));
        int rightBound = rw - Math.max(root.getPaddingRight() + m, host.getGestureInsetRight() + dp(4));
        int padBottom = Math.max(root.getPaddingBottom(), host.getOverlayBottomInset());
        float minTx = leftBound - getLeft();
        float maxTx = rightBound - getRight();
        float minTy = (root.getPaddingTop() + m) - getTop();
        float maxTy = (rh - padBottom - m) - getBottom();
        float tx = maxTx < minTx ? (minTx + maxTx) * 0.5f : Math.max(minTx, Math.min(maxTx, getTranslationX()));
        float ty = maxTy < minTy ? (minTy + maxTy) * 0.5f : Math.max(minTy, Math.min(maxTy, getTranslationY()));
        if (snapEdge && maxTx > minTx) {
            tx = (tx - minTx < maxTx - tx) ? minTx : maxTx;
        }
        setTranslationX(tx);
        setTranslationY(ty);
        int l = Math.round(getLeft() + tx);
        int t = Math.round(getTop() + ty);
        host.setExclusionRect(new Rect(l, t, l + bw, t + bh));
    }

    void syncState(boolean show, boolean active, boolean autoDisabled) {
        setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            host.setExclusionRect(null);
            return;
        }
        bg.setColor(active ? 0xE62563EB : (autoDisabled ? 0xCC1C1F26 : 0x991C1F26));
        bg.setStroke(dp(1), active ? 0x99FFFFFF : (autoDisabled ? 0x80FFFFFF : 0x4DFFFFFF));
        setAlpha(active ? 0.96f : (autoDisabled ? 0.86f : 0.72f));
        setContentDescription(I18n.t(active ? S.wayland_ime_hide : S.wayland_ime_show));
        View root = host.getRootView();
        if (root != null) root.post(() -> clampPosition(false));
    }

    private int dp(int v) {
        float d = getResources().getDisplayMetrics().density;
        return Math.max(1, Math.round(v * d));
    }
}
