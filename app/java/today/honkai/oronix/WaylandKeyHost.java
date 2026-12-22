package today.honkai.oronix;

/**
 * Minimal host contract allowing WaylandKeyboardController to share its Android->evdev
 * keymap, ModifierRailLogic chord handling, and Ctrl+Alt+G escape across both
 * WaylandActivity and TouchpadControllerActivity.
 */
interface WaylandKeyHost {
    int getKeyWinId();
    boolean isImeTextEditor();
    default boolean isWaylandImeEnabled() { return false; }
    void commitImeKeyChars(String text);
    boolean isPointerLockedOrCaptured();
    void onEscapePointerConstraint(long timeMs);
    boolean shouldSuppressMouseNavKey(int keyCode, long nowMs);

    default void onStylusEraserToggle() {}

    /** External display mode: cycle windows on Alt+Tab / Alt+Shift+Tab. Return true if consumed. */
    default boolean onExternalAltTab(boolean reverse) { return false; }

    /** External display mode: notified on Alt key-up to reset frozen Alt+Tab cycle state. */
    default void onAltKeyReleased() {}
}
