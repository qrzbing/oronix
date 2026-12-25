package today.honkai.oronix.input;

/**
 * Minimal host contract allowing WaylandKeyboardController to share its Android->evdev
 * keymap, ModifierRailLogic chord handling, and Ctrl+Alt+G escape across both
 * WaylandActivity and TouchpadControllerActivity.
 */
public interface WaylandKeyHost {
    int getKeyWinId();
    boolean isImeTextEditor();
    default boolean isWaylandImeEnabled() { return false; }
    default boolean isImeComposing() { return false; }
    void commitImeKeyChars(String text);
    boolean isPointerLockedOrCaptured();
    void onEscapePointerConstraint(long timeMs);
    boolean shouldSuppressMouseNavKey(int keyCode, long nowMs);

    default void onStylusEraserToggle() {}

    /** External display mode: cycle windows on Alt+Tab / Alt+Shift+Tab. Return true if consumed. */
    default boolean onExternalAltTab(boolean reverse) { return false; }

    default KeybindingLogic.Config getKeybindingConfig() { return KeybindingLogic.Config.DEFAULT; }
    default int getKeyContextFlags() { return 0; }
    default boolean onToggleStartMenu() { return false; }
    default boolean onToggleIme() { return false; }
    default boolean isKeyHostActive() { return true; }
}
