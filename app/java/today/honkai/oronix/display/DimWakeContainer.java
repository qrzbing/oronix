package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import today.honkai.oronix.input.ModifierBarTouchBinder;

/**
 * Unified OLED-dim wake and palm/near-stylus touch-guard container shared across
 * TouchpadTopBarView, TouchpadModifierBarView, and TouchpadDockView.
 *
 * When oledDimmed is active, intercepts all child touches and wakes the UI on a clean
 * non-palm tap. Optionally filters palm/near-stylus touches while awake and consumes
 * background taps so gaps inside floating overlays never leak to TrackpadView.
 */
class DimWakeContainer extends FrameLayout {
    interface DimHost {
        boolean isOledDimmed();
        boolean isStylusNear(long eventTimeMs);
        void onWakeFromDim();
    }

    private final DimHost dimHost;
    private final boolean rejectPalmWhenAwake;
    private final boolean consumeBackgroundTouches;

    private boolean wakingTap = false;
    private boolean swallowingInvalid = false;

    DimWakeContainer(Context ctx, DimHost dimHost,
                     boolean rejectPalmWhenAwake, boolean consumeBackgroundTouches) {
        super(ctx);
        this.dimHost = dimHost;
        this.rejectPalmWhenAwake = rejectPalmWhenAwake;
        this.consumeBackgroundTouches = consumeBackgroundTouches;
    }

    static int dp(Context ctx, int v) {
        return Math.max(1, Math.round(v * ctx.getResources().getDisplayMetrics().density));
    }

    static GradientDrawable makeRoundBg(Context ctx, int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(ctx, radiusDp));
        bg.setColor(fillColor);
        bg.setStroke(dp(ctx, 1), strokeColor);
        return bg;
    }

    static View makeDivider(Context ctx, int color) {
        View d = new View(ctx);
        d.setBackgroundColor(color);
        d.setFocusable(false);
        d.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1))));
        return d;
    }

    @SuppressWarnings("deprecation")
    static void configureOledWindow(Window w, int bgColor) {
        if (w == null) return;
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        w.setStatusBarColor(bgColor);
        w.setNavigationBarColor(bgColor);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            w.setAttributes(lp);
            w.getDecorView().post(() -> {
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            });
        } else {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
    }

    static void applyOledWindowBrightness(Window w, boolean dimActive) {
        if (w == null) return;
        WindowManager.LayoutParams lp = w.getAttributes();
        float want = dimActive ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        if (lp.screenBrightness != want) {
            lp.screenBrightness = want;
            w.setAttributes(lp);
        }
    }

    boolean isStylusNearHost(long eventTimeMs) {
        return dimHost != null && dimHost.isStylusNear(eventTimeMs);
    }

    private boolean isInvalidTouch(MotionEvent ev) {
        if (ModifierBarTouchBinder.isPalmActionPointer(ev)
                || ModifierBarTouchBinder.isCanceledEvent(ev)) {
            return true;
        }
        return !ModifierBarTouchBinder.hasStylusPointer(ev)
            && dimHost != null
            && dimHost.isStylusNear(ev.getEventTime());
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        boolean dimmed = dimHost != null && dimHost.isOledDimmed();
        int action = ev.getActionMasked();

        if (rejectPalmWhenAwake) {
            if (action == MotionEvent.ACTION_DOWN) {
                if (isInvalidTouch(ev)) {
                    swallowingInvalid = true;
                    wakingTap = false;
                    return true;
                }
                swallowingInvalid = false;
                if (dimmed) {
                    wakingTap = true;
                    return true;
                }
                wakingTap = false;
                return false;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                swallowingInvalid = false;
                wakingTap = false;
                return dimmed;
            }
            if (swallowingInvalid) {
                if (action == MotionEvent.ACTION_UP) {
                    swallowingInvalid = false;
                }
                return true;
            }
            return dimmed || wakingTap;
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            wakingTap = false;
            swallowingInvalid = false;
            return dimmed;
        }
        if (!dimmed) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                wakingTap = false;
                swallowingInvalid = false;
            }
            return false;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            if (isInvalidTouch(ev)) {
                swallowingInvalid = true;
                wakingTap = false;
            } else {
                swallowingInvalid = false;
                wakingTap = true;
            }
        }
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        boolean dimmed = dimHost != null && dimHost.isOledDimmed();
        int action = ev.getActionMasked();
        if (swallowingInvalid) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swallowingInvalid = false;
            }
            return true;
        }
        if (dimmed || wakingTap) {
            if (action == MotionEvent.ACTION_UP) {
                boolean shouldWake = wakingTap && dimmed && !ModifierBarTouchBinder.isCanceledEvent(ev);
                wakingTap = false;
                if (shouldWake && dimHost != null) {
                    dimHost.onWakeFromDim();
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                wakingTap = false;
                return true;
            }
            return true;
        }
        return consumeBackgroundTouches;
    }
}
