package today.honkai.oronix.input;

import android.app.Activity;
import android.graphics.Rect;
import android.view.View;
import today.honkai.oronix.display.ExternalDisplayLogic;

/**
 * Minimal host contract allowing WaylandImeController to drive Android IME,
 * zwp_text_input_v3, and hardware-keyboard X11 IME coexistence identically for
 * both WaylandActivity and TouchpadControllerActivity.
 */
public interface WaylandImeHost {
    Activity getHostActivity();
    int getImeWinId();
    View getImeTargetView();
    View getImeRootView();
    void sendSyntheticKey(int evdev, boolean shift);
    boolean hasModalPopup();

    /** Sends a plain evdev key without inheriting or consuming virtual rail modifiers. */
    default void sendPlainKey(int evdev, boolean shift) {
        sendSyntheticKey(evdev, shift);
    }

    /** Sends an isolated evdev chord without consuming virtual rail modifiers (for deferred X11 ordering). */
    default void sendIsolatedChordNoConsume(int evdev, int chordMods) {
        sendSyntheticKey(evdev, (chordMods & ModifierRailLogic.MOD_SHIFT) != 0);
    }

    /** Consumes one-shot/held virtual rail modifiers immediately after scheduling a shortcut key. */
    default void consumeVirtualModifiersAfterKey() {}

    /** Display pixels per logical pixel of the surface emitting imeCur* and softCursorPos. */
    default float getImeCursorDensity() {
        Activity a = getHostActivity();
        return a != null ? a.getResources().getDisplayMetrics().density : 1f;
    }

    /** Optional callback for hosts using an integrated toolbar keyboard button instead of a floating button. */
    default void onImeButtonStateChanged(ImePolicyLogic.FloatingBtnState btnState,
                                         boolean imeEnabled, boolean autoDisabled) {}

    /** Optional floating-button viewport hooks (implemented only by WaylandActivity). */
    default int getImeGestureInsetLeft() { return 0; }
    default int getImeGestureInsetRight() { return 0; }
    default int getImeOverlayBottomInset() { return 0; }
    default void setImeButtonExclusionRect(Rect rect) {}

    /** Host hook for physical-keyboard IME suppression policy ("direct" or "android_ime"). */
    default String getHwKbdMode() { return ExternalDisplayLogic.HW_KBD_ANDROID_IME; }

    /** Host hook for physical-keyboard auto-show IME window policy (under android_ime). */
    default boolean isHwKbdAutoShowImeEnabled() { return false; }

    /** Host hook for floating IME button visibility ("auto", "always", or "never"). */
    default String getFloatingImeButtonMode() { return ImePolicyLogic.DEFAULT_FLOATING_BTN_MODE; }

    /** Host hook for floating IME button tap action. */
    default String getFloatingImeButtonTapAction() { return ImePolicyLogic.DEFAULT_FLOATING_BTN_TAP_ACTION; }

    /** Host hook for floating IME button long-press action. */
    default String getFloatingImeButtonLongPressAction() { return ImePolicyLogic.DEFAULT_FLOATING_BTN_LONG_PRESS_ACTION; }

    /** Host hook for IME viewport layout avoidance ("resize" or "overlay"). */
    default String getImeLayoutMode() { return ImePolicyLogic.IME_MODE_RESIZE; }

    /** Resolved touch auto-show threshold: {@code focus} / {@code tap} / {@code manual}. */
    default String getImeAutoShow() { return ImePolicyLogic.DEFAULT_AUTO_SHOW; }

    /** Host hook for manual-dismiss reset policy ("latch" or "auto_reset"). */
    default String getImeDismissPolicy() { return ImePolicyLogic.DEFAULT_IME_DISMISS_POLICY; }

    /** True when either IME Debug HUD or IME Cursor Visual Overlay is enabled. */
    default boolean isImeDebugActive() { return false; }

    /** True when the user opted into the logcat trace of IME state-machine events (Debug builds). */
    default boolean isImeDebugLogEnabled() { return false; }

    /** Receives reactive IME debug snapshots while {@link #isImeDebugActive()} is true. */
    default void onImeDebugSnapshotChanged(ImePolicyLogic.ImeDebugSnapshot snapshot) {}

    /** The guest caret rectangle (or whether one is known) changed; see {@code getImeCursorRectInTarget}. */
    default void onImeCursorRectChanged() {}

    /** A resize-layout keyboard bounce was detected ({@link ImePolicyLogic#isResizeLayoutBounce}). */
    default void onImeResizeLayoutBounce() {}

    /**
     * Called when guest Wayland focus was preserved across a transient window-focus loss
     * (e.g. an IME-owned dialog) and Android later deactivated our IME session while this
     * host Activity remained unfocused (e.g. another multi-window app took focus).
     */
    default void onImeSessionLostWhileUnfocused() {}

    /** Active virtual modifier bitmask (ModifierRailLogic.MOD_*) for soft-IME shortcut routing. */
    default int getActiveVirtualModMask() { return 0; }

    /** Returns false for cross-display controllers (e.g. phone touchpad driving an external monitor). */
    default boolean supportsCursorAnchorReporting() { return true; }

    /**
     * Populates {@code outOffsetScale = {offsetX, offsetY, scaleX, scaleY}} mapping window-local
     * physical cursor coordinates into {@link #getImeTargetView()} coordinates.
     * Return {@code false} if the focused window is not currently mapped on the target view.
     */
    default boolean getImeCursorTransform(float[] outOffsetScale) {
        outOffsetScale[0] = 0f;
        outOffsetScale[1] = 0f;
        outOffsetScale[2] = 1f;
        outOffsetScale[3] = 1f;
        return true;
    }
}
