package today.honkai.oronix.input;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared modifier press/hold/long-press/palm-rejection/visual-sync engine used by both
 * WaylandModifierRailView (floating vertical edge rail) and TouchpadModifierBarView (horizontal OLED bar).
 */
public final class ModifierBarTouchBinder {
    public interface StylusNearProbe {
        boolean isStylusNear(long nowMs);
    }

    interface InstantStyler {
        void applyStyle(TextView btn, boolean pressed);
    }

    static final int COLOR_BTN_ONESHOT    = 0xCC2563EB;
    static final int COLOR_BTN_HOLDING    = 0xE61D4ED8;
    static final int COLOR_BTN_LOCKED     = 0xE6D97706;
    static final int COLOR_STROKE_ONESHOT = 0xCC93C5FD;
    static final int COLOR_STROKE_LOCKED  = 0xFFFDE68A;
    static final int COLOR_TEXT_IDLE      = 0xFFE5E7EB;

    private static final class InstantBinding {
        final TextView btn;
        final Runnable onTap;
        final InstantStyler styler;
        boolean touchDown = false;

        InstantBinding(TextView btn, Runnable onTap, InstantStyler styler) {
            this.btn = btn;
            this.onTap = onTap;
            this.styler = styler;
        }
    }

    private final View timerHost;
    private final ModifierRailLogic logic;
    private final StylusNearProbe stylusNearProbe;
    private final int offBgColor;
    private final int offStrokeColor;
    private final int pressedBgColor;
    private final int stroke1Px;
    private final int stroke2Px;

    private final TextView[] slotBtns = new TextView[ModifierRailLogic.SLOT_COUNT];
    private final boolean[] slotTouchDown = new boolean[ModifierRailLogic.SLOT_COUNT];
    private final Runnable[] slotLongPressTasks = new Runnable[ModifierRailLogic.SLOT_COUNT];

    private TextView undoBtn;
    private boolean undoTouchDown = false;
    private final Runnable undoLongPressTask;

    private final List<InstantBinding> instantBindings = new ArrayList<>(4);

    public ModifierBarTouchBinder(View timerHost, ModifierRailLogic logic, StylusNearProbe stylusNearProbe,
                           int offBgColor, int offStrokeColor, int pressedBgColor,
                           int stroke1Px, int stroke2Px) {
        this.timerHost = timerHost;
        this.logic = logic;
        this.stylusNearProbe = stylusNearProbe;
        this.offBgColor = offBgColor;
        this.offStrokeColor = offStrokeColor;
        this.pressedBgColor = pressedBgColor;
        this.stroke1Px = stroke1Px;
        this.stroke2Px = stroke2Px;

        for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
            final int slot = s;
            slotLongPressTasks[s] = () -> {
                if (slotTouchDown[slot]) logic.onSlotLongPress(slot);
            };
        }
        undoLongPressTask = () -> {
            if (undoTouchDown) logic.onUndoLongPress();
        };
    }

    public static boolean isCanceledEvent(MotionEvent ev) {
        return ev != null && Build.VERSION.SDK_INT >= 33
            && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    public static boolean isPalmActionPointer(MotionEvent ev) {
        if (ev == null) return false;
        int idx = ev.getActionIndex();
        return idx >= 0 && idx < ev.getPointerCount()
            && WaylandInputLogic.isPalmToolType(ev.getToolType(idx));
    }

    public static boolean hasStylusPointer(MotionEvent ev) {
        if (ev == null) return false;
        if (ev.isFromSource(InputDevice.SOURCE_STYLUS)
                || ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)) {
            return true;
        }
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
    }

    boolean isStylusNear(MotionEvent ev) {
        if (hasStylusPointer(ev)) return true;
        if (stylusNearProbe == null) return false;
        long t = ev != null && ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        return stylusNearProbe.isStylusNear(t);
    }

    public void bindSlotButton(int slot, TextView btn) {
        if (slot < 0 || slot >= ModifierRailLogic.SLOT_COUNT || btn == null) return;
        slotBtns[slot] = btn;
        btn.setOnTouchListener((v, ev) -> handleSlotTouch(slot, ev));
    }

    public void bindUndoButton(TextView btn) {
        undoBtn = btn;
        if (btn == null) return;
        btn.setOnTouchListener((v, ev) -> handleUndoTouch(ev));
    }

    public void bindInstantButton(TextView btn, Runnable onTap) {
        bindInstantButton(btn, onTap, this::applyDefaultInstantStyle);
    }

    void bindInstantButton(TextView btn, Runnable onTap, InstantStyler styler) {
        if (btn == null) return;
        InstantStyler effectiveStyler = styler != null ? styler : this::applyDefaultInstantStyle;
        InstantBinding binding = new InstantBinding(btn, onTap, effectiveStyler);
        instantBindings.add(binding);
        btn.setOnTouchListener((v, ev) -> handleInstantTouch(binding, ev));
    }

    void setInstantPressed(TextView btn, boolean pressed) {
        applyDefaultInstantStyle(btn, pressed);
    }

    public void syncSlotVisuals() {
        if (logic == null) return;
        for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
            TextView btn = slotBtns[s];
            if (btn == null) continue;
            styleSlotButton(btn, logic.getSlotState(s));
        }
    }

    void styleSlotButton(TextView btn, int state) {
        if (btn == null) return;
        GradientDrawable bg = (GradientDrawable) btn.getBackground();
        switch (state) {
            case ModifierRailLogic.STATE_ONESHOT:
                bg.setColor(COLOR_BTN_ONESHOT);
                bg.setStroke(stroke1Px, COLOR_STROKE_ONESHOT);
                btn.setTextColor(Color.WHITE);
                break;
            case ModifierRailLogic.STATE_HOLDING:
                bg.setColor(COLOR_BTN_HOLDING);
                bg.setStroke(stroke1Px, Color.WHITE);
                btn.setTextColor(Color.WHITE);
                break;
            case ModifierRailLogic.STATE_LOCKED:
                bg.setColor(COLOR_BTN_LOCKED);
                bg.setStroke(stroke2Px, COLOR_STROKE_LOCKED);
                btn.setTextColor(Color.WHITE);
                break;
            default:
                bg.setColor(offBgColor);
                bg.setStroke(stroke1Px, offStrokeColor);
                btn.setTextColor(COLOR_TEXT_IDLE);
                break;
        }
    }

    public void cancelActiveTouchesIntoLogic(long nowMs) {
        if (logic != null) {
            for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
                if (slotTouchDown[s]) {
                    logic.onSlotCancel(s, nowMs, false);
                }
            }
            if (undoTouchDown) {
                logic.onUndoCancel();
            }
        }
        cancelPendingTimers();
    }

    public void cancelPendingTimers() {
        for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
            if (timerHost != null) timerHost.removeCallbacks(slotLongPressTasks[s]);
            slotTouchDown[s] = false;
        }
        if (timerHost != null) timerHost.removeCallbacks(undoLongPressTask);
        undoTouchDown = false;
        applyDefaultInstantStyle(undoBtn, false);
        for (int i = 0; i < instantBindings.size(); i++) {
            InstantBinding b = instantBindings.get(i);
            b.touchDown = false;
            b.styler.applyStyle(b.btn, false);
        }
    }

    private void applyDefaultInstantStyle(TextView btn, boolean pressed) {
        if (btn == null) return;
        GradientDrawable bg = (GradientDrawable) btn.getBackground();
        bg.setColor(pressed ? pressedBgColor : offBgColor);
    }

    private boolean handleSlotTouch(int slot, MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                slotTouchDown[slot] = true;
                logic.onSlotDown(slot, ev.getEventTime());
                if (timerHost != null) {
                    timerHost.removeCallbacks(slotLongPressTasks[slot]);
                    timerHost.postDelayed(slotLongPressTasks[slot], ModifierRailLogic.LONG_PRESS_MS);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                return slotTouchDown[slot];
            case MotionEvent.ACTION_UP:
                if (timerHost != null) timerHost.removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                if (isCanceledEvent(ev)) {
                    logic.onSlotCancel(slot, ev.getEventTime(), isStylusNear(ev));
                } else {
                    logic.onSlotUp(slot, ev.getEventTime());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (timerHost != null) timerHost.removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                logic.onSlotCancel(slot, ev.getEventTime(), isStylusNear(ev));
                return true;
            default:
                return false;
        }
    }

    private boolean handleUndoTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                undoTouchDown = true;
                applyDefaultInstantStyle(undoBtn, true);
                logic.onUndoDown();
                if (timerHost != null) {
                    timerHost.removeCallbacks(undoLongPressTask);
                    timerHost.postDelayed(undoLongPressTask, ModifierRailLogic.LONG_PRESS_MS);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                return undoTouchDown;
            case MotionEvent.ACTION_UP:
                if (timerHost != null) timerHost.removeCallbacks(undoLongPressTask);
                applyDefaultInstantStyle(undoBtn, false);
                if (!undoTouchDown) return true;
                undoTouchDown = false;
                if (isCanceledEvent(ev)) logic.onUndoCancel();
                else logic.onUndoUp();
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (timerHost != null) timerHost.removeCallbacks(undoLongPressTask);
                applyDefaultInstantStyle(undoBtn, false);
                if (undoTouchDown) {
                    undoTouchDown = false;
                    logic.onUndoCancel();
                }
                return true;
            default:
                return false;
        }
    }

    private boolean handleInstantTouch(InstantBinding b, MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                b.touchDown = true;
                b.styler.applyStyle(b.btn, true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return b.touchDown;
            case MotionEvent.ACTION_UP:
                if (!b.touchDown) {
                    b.styler.applyStyle(b.btn, false);
                    return true;
                }
                b.touchDown = false;
                b.styler.applyStyle(b.btn, false);
                if (!isCanceledEvent(ev) && b.onTap != null) b.onTap.run();
                return true;
            case MotionEvent.ACTION_CANCEL:
                b.touchDown = false;
                b.styler.applyStyle(b.btn, false);
                return true;
            default:
                return false;
        }
    }
}
