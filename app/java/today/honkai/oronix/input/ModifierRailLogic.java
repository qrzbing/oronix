package today.honkai.oronix.input;

/**
 * Pure-JVM state machine for the collapsible floating modifier & MMB rail.
 * Manages Ctrl/Shift/Alt/MMB one-shot, hold-chord, long-press/double-tap lock,
 * slow-chord demotion, separate-device stylus cancel promotion, instant keys,
 * and pointer-capture auto-collapse without any android.* dependencies.
 */
public final class ModifierRailLogic {
    public static final int SLOT_CTRL = 0;
    public static final int SLOT_SHIFT = 1;
    public static final int SLOT_ALT = 2;
    public static final int SLOT_MMB = 3;
    public static final int SLOT_SUPER = 4;
    public static final int SLOT_COUNT = 5;

    public static final int MOD_SHIFT = 0x01;
    public static final int MOD_CTRL = 0x04;
    static final int MOD_ALT = 0x08;
    static final int MOD_SUPER = 0x40;
    static final int MOD_MASK = MOD_SHIFT | MOD_CTRL | MOD_ALT | MOD_SUPER;

    static final int STATE_OFF = 0;
    static final int STATE_ONESHOT = 1;
    static final int STATE_LOCKED = 2;
    static final int STATE_HOLDING = 3;

    static final long LONG_PRESS_MS = 450L;
    static final long DOUBLE_TAP_WINDOW_MS = 350L;

    public interface Listener {
        void onVirtualModifiersChanged(int mask);
        void onEscRequested();
        void onUndoRequested();
        void onRedoRequested();
        void onUnlockRequested();
        void onHapticLock();
        void onVisualStateChanged();
        default void onTrackpadToggleRequested() {}
        default void onExternalProjectRequested() {}
    }

    private final Listener listener;
    private final int[] states = new int[SLOT_COUNT];
    private final boolean[] fingerDown = new boolean[SLOT_COUNT];
    private final int[] prevStateBeforeDown = new int[SLOT_COUNT];
    private final boolean[] actedDuringHold = new boolean[SLOT_COUNT];
    private final boolean[] lockedByCurrentPress = new boolean[SLOT_COUNT];
    private final boolean[] doubleTapCandidate = new boolean[SLOT_COUNT];
    private final long[] lastOneshotTapMs = new long[SLOT_COUNT];

    private boolean enabled = false;
    private boolean userExpanded = false;
    private boolean dockRight = false;
    private float yFraction = 0.5f;
    private boolean pointerCaptured = false;
    private boolean trackpadMode = false;
    private boolean externalDisplayAvailable = false;

    private int activeCanvasActions = 0;
    private int lastVirtModMask = 0;
    private boolean undoDown = false;
    private boolean undoLongPressed = false;

    public ModifierRailLogic(Listener listener) {
        this.listener = listener;
    }

    static int modBitForSlot(int slot) {
        switch (slot) {
            case SLOT_CTRL: return MOD_CTRL;
            case SLOT_SHIFT: return MOD_SHIFT;
            case SLOT_ALT: return MOD_ALT;
            case SLOT_SUPER: return MOD_SUPER;
            default: return 0;
        }
    }

    boolean isEnabled() { return enabled; }
    boolean isUserExpanded() { return userExpanded; }
    boolean isExpanded() { return enabled && userExpanded && !pointerCaptured; }
    boolean isDockRight() { return dockRight; }
    float getYFraction() { return yFraction; }
    boolean isPointerCaptured() { return pointerCaptured; }
    boolean isTrackpadMode() { return trackpadMode; }
    boolean isExternalDisplayAvailable() { return externalDisplayAvailable; }
    int getActiveCanvasActions() { return activeCanvasActions; }

    int getSlotState(int slot) {
        return (slot >= 0 && slot < SLOT_COUNT) ? states[slot] : STATE_OFF;
    }

    boolean isSlotActive(int slot) {
        return getSlotState(slot) != STATE_OFF;
    }

    public boolean isMmbActive() {
        return states[SLOT_MMB] != STATE_OFF;
    }

    boolean hasAnyActiveSlot() {
        for (int s = 0; s < SLOT_COUNT; s++) {
            if (states[s] != STATE_OFF) return true;
        }
        return false;
    }

    public int getActiveVirtualModMask() {
        int mask = 0;
        if (states[SLOT_CTRL] != STATE_OFF) mask |= MOD_CTRL;
        if (states[SLOT_SHIFT] != STATE_OFF) mask |= MOD_SHIFT;
        if (states[SLOT_ALT] != STATE_OFF) mask |= MOD_ALT;
        if (states[SLOT_SUPER] != STATE_OFF) mask |= MOD_SUPER;
        return mask;
    }

    public void setEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        if (!enabled) {
            resetAll(true);
        }
        if (listener != null) listener.onVisualStateChanged();
    }

    void setUserExpanded(boolean expanded) {
        if (this.userExpanded == expanded) return;
        this.userExpanded = expanded;
        if (listener != null) listener.onVisualStateChanged();
    }

    void toggleExpanded() {
        setUserExpanded(!userExpanded);
    }

    void setDockRight(boolean right) {
        if (this.dockRight == right) return;
        this.dockRight = right;
        if (listener != null) listener.onVisualStateChanged();
    }

    void setYFraction(float fraction) {
        float clamped = Float.isFinite(fraction) ? Math.max(0f, Math.min(1f, fraction)) : 0.5f;
        this.yFraction = clamped;
    }

    void setPointerCaptured(boolean captured) {
        if (this.pointerCaptured == captured) return;
        this.pointerCaptured = captured;
        if (listener != null) listener.onVisualStateChanged();
    }

    void setTrackpadMode(boolean trackpadMode) {
        if (this.trackpadMode == trackpadMode) return;
        this.trackpadMode = trackpadMode;
        if (listener != null) listener.onVisualStateChanged();
    }

    void setExternalDisplayAvailable(boolean available) {
        if (this.externalDisplayAvailable == available) return;
        this.externalDisplayAvailable = available;
        if (listener != null) listener.onVisualStateChanged();
    }

    void onSlotDown(int slot, long nowMs) {
        if (slot < 0 || slot >= SLOT_COUNT || fingerDown[slot]) return;
        int prev = states[slot];
        prevStateBeforeDown[slot] = prev;
        fingerDown[slot] = true;
        lockedByCurrentPress[slot] = false;
        actedDuringHold[slot] = activeCanvasActions > 0;
        doubleTapCandidate[slot] = (prev == STATE_ONESHOT)
            && lastOneshotTapMs[slot] > 0L
            && (nowMs - lastOneshotTapMs[slot]) <= DOUBLE_TAP_WINDOW_MS;
        if (prev == STATE_OFF || prev == STATE_ONESHOT) {
            states[slot] = STATE_HOLDING;
        }
        syncModifiersAndVisual();
    }

    void onSlotLongPress(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) return;
        if (!fingerDown[slot] || actedDuringHold[slot] || activeCanvasActions != 0) return;
        if (states[slot] == STATE_LOCKED) return;
        states[slot] = STATE_LOCKED;
        lockedByCurrentPress[slot] = true;
        lastOneshotTapMs[slot] = 0L;
        syncModifiersAndVisual();
        if (listener != null) listener.onHapticLock();
    }

    void onSlotUp(int slot, long nowMs) {
        if (slot < 0 || slot >= SLOT_COUNT || !fingerDown[slot]) return;
        fingerDown[slot] = false;
        boolean acted = actedDuringHold[slot];
        boolean lockedHere = lockedByCurrentPress[slot];
        boolean dtCand = doubleTapCandidate[slot];
        int prev = prevStateBeforeDown[slot];
        actedDuringHold[slot] = false;
        lockedByCurrentPress[slot] = false;
        doubleTapCandidate[slot] = false;

        boolean haptic = false;
        if (acted) {
            states[slot] = STATE_OFF;
            lastOneshotTapMs[slot] = 0L;
        } else if (lockedHere) {
            states[slot] = STATE_LOCKED;
            lastOneshotTapMs[slot] = 0L;
        } else if (prev == STATE_OFF) {
            states[slot] = STATE_ONESHOT;
            lastOneshotTapMs[slot] = nowMs;
        } else if (prev == STATE_ONESHOT) {
            if (dtCand) {
                states[slot] = STATE_LOCKED;
                lastOneshotTapMs[slot] = 0L;
                haptic = true;
            } else {
                states[slot] = STATE_OFF;
                lastOneshotTapMs[slot] = 0L;
            }
        } else {
            states[slot] = STATE_OFF;
            lastOneshotTapMs[slot] = 0L;
        }
        syncModifiersAndVisual();
        if (haptic && listener != null) listener.onHapticLock();
    }

    void onSlotCancel(int slot, long nowMs, boolean stylusNear) {
        if (slot < 0 || slot >= SLOT_COUNT || !fingerDown[slot]) return;
        fingerDown[slot] = false;
        boolean acted = actedDuringHold[slot];
        boolean lockedHere = lockedByCurrentPress[slot];
        int prev = prevStateBeforeDown[slot];
        int cur = states[slot];
        actedDuringHold[slot] = false;
        lockedByCurrentPress[slot] = false;
        doubleTapCandidate[slot] = false;

        if ((cur == STATE_HOLDING || lockedHere) && !acted && stylusNear) {
            states[slot] = STATE_ONESHOT;
            lastOneshotTapMs[slot] = nowMs;
        } else if (acted) {
            states[slot] = STATE_OFF;
            lastOneshotTapMs[slot] = 0L;
        } else {
            states[slot] = prev;
        }
        syncModifiersAndVisual();
    }

    void onCanvasActionStarted() {
        activeCanvasActions++;
        boolean visualChanged = false;
        for (int s = 0; s < SLOT_COUNT; s++) {
            if (fingerDown[s]) {
                actedDuringHold[s] = true;
                if (lockedByCurrentPress[s]) {
                    lockedByCurrentPress[s] = false;
                    states[s] = STATE_HOLDING;
                    visualChanged = true;
                }
            }
        }
        if (visualChanged && listener != null) listener.onVisualStateChanged();
    }

    void onCanvasActionEnded() {
        if (activeCanvasActions > 0) activeCanvasActions--;
        if (activeCanvasActions == 0) {
            boolean changed = false;
            for (int s = 0; s < SLOT_COUNT; s++) {
                if (states[s] == STATE_ONESHOT) {
                    states[s] = STATE_OFF;
                    lastOneshotTapMs[s] = 0L;
                    changed = true;
                }
            }
            if (changed) syncModifiersAndVisual();
        }
    }

    void onCanvasActionCancelled() {
        if (activeCanvasActions > 0) activeCanvasActions--;
        /* Do not consume ONESHOT slots on palm/gesture cancellation. */
    }

    void onNonModifierKeyCompleted() {
        boolean changed = false;
        for (int s = 0; s < SLOT_COUNT; s++) {
            if (s == SLOT_MMB) continue;
            if (fingerDown[s]) {
                actedDuringHold[s] = true;
                if (lockedByCurrentPress[s]) {
                    lockedByCurrentPress[s] = false;
                    states[s] = STATE_HOLDING;
                    changed = true;
                }
            }
            if (states[s] == STATE_ONESHOT) {
                states[s] = STATE_OFF;
                lastOneshotTapMs[s] = 0L;
                changed = true;
            }
        }
        if (changed) syncModifiersAndVisual();
    }

    public void onEscTap() {
        onNonModifierKeyCompleted();
        if (listener != null) listener.onEscRequested();
    }

    public void onRedoTap() {
        onNonModifierKeyCompleted();
        if (listener != null) listener.onRedoRequested();
    }

    void onUndoDown() {
        undoDown = true;
        undoLongPressed = false;
    }

    void onUndoLongPress() {
        if (!undoDown || undoLongPressed) return;
        undoLongPressed = true;
        onNonModifierKeyCompleted();
        if (listener != null) {
            listener.onHapticLock();
            listener.onRedoRequested();
        }
    }

    void onUndoUp() {
        if (!undoDown) return;
        boolean wasLong = undoLongPressed;
        undoDown = false;
        undoLongPressed = false;
        if (!wasLong) {
            onNonModifierKeyCompleted();
            if (listener != null) listener.onUndoRequested();
        }
    }

    void onUndoCancel() {
        undoDown = false;
        undoLongPressed = false;
    }

    public void onUnlockTap() {
        if (listener != null) listener.onUnlockRequested();
    }

    void onTrackpadToggleTap() {
        if (listener != null) listener.onTrackpadToggleRequested();
    }

    void onExternalProjectTap() {
        if (listener != null) listener.onExternalProjectRequested();
    }

    public void onFocusLost() {
        boolean changed = false;
        for (int s = 0; s < SLOT_COUNT; s++) {
            boolean keepLocked = (states[s] == STATE_LOCKED && !lockedByCurrentPress[s]);
            if (!keepLocked && states[s] != STATE_OFF) {
                states[s] = STATE_OFF;
                changed = true;
            }
            if (fingerDown[s]) {
                fingerDown[s] = false;
                changed = true;
            }
            prevStateBeforeDown[s] = STATE_OFF;
            actedDuringHold[s] = false;
            lockedByCurrentPress[s] = false;
            doubleTapCandidate[s] = false;
            lastOneshotTapMs[s] = 0L;
        }
        undoDown = false;
        undoLongPressed = false;
        activeCanvasActions = 0;
        lastVirtModMask = getActiveVirtualModMask();
        if (changed && listener != null) {
            listener.onVisualStateChanged();
        }
    }

    public void resetAll(boolean emitCallbacks) {
        boolean hadAny = false;
        for (int s = 0; s < SLOT_COUNT; s++) {
            if (states[s] != STATE_OFF || fingerDown[s]) hadAny = true;
            states[s] = STATE_OFF;
            fingerDown[s] = false;
            prevStateBeforeDown[s] = STATE_OFF;
            actedDuringHold[s] = false;
            lockedByCurrentPress[s] = false;
            doubleTapCandidate[s] = false;
            lastOneshotTapMs[s] = 0L;
        }
        undoDown = false;
        undoLongPressed = false;
        activeCanvasActions = 0;
        int prevMask = lastVirtModMask;
        lastVirtModMask = 0;
        if (emitCallbacks && prevMask != 0 && listener != null) {
            listener.onVirtualModifiersChanged(0);
        }
        if (hadAny && listener != null) {
            listener.onVisualStateChanged();
        }
    }

    private void syncModifiersAndVisual() {
        int mask = getActiveVirtualModMask();
        if (mask != lastVirtModMask) {
            lastVirtModMask = mask;
            if (listener != null) listener.onVirtualModifiersChanged(mask);
        }
        if (listener != null) listener.onVisualStateChanged();
    }
}
