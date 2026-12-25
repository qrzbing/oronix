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
    default boolean isKeyHostActive() { return true; }

    /** Returns true when an active desktop WM plugin intercepts remapped keys (D2 §1.7 L5). */
    default boolean hasDesktopKeyInterceptor() { return false; }

    /**
     * Delivers a post-ModWatermark, post-remap normalized key event to the desktop WM plugin.
     *
     * @param action           {@code DesktopSession.KEY_DOWN} (0) or {@code KEY_UP} (1)
     * @param effEvdev         remapped Linux evdev keycode
     * @param effMods          normalized XKB modifier mask ({@code DesktopSpiVersion.MOD_*})
     *                         merged with virtual modifier rail bits
     * @param lockedMods       normalized XKB lock mask ({@code LOCK_CAPS | LOCK_NUM})
     * @param repeatCount      Android KeyEvent repeat count
     * @param eventTimeMs      event timestamp in ms
     * @param fromBridge       true when delivered via KeyBridge companion
     * @param syntheticRelease true when synthesized by KeyBridge on focus/disconnect recovery
     * @return true if consumed by the desktop WM plugin
     */
    default boolean onDesktopKeyEvent(
            int action, int effEvdev, int effMods, int lockedMods,
            int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
        return false;
    }
}
