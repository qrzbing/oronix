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
    default boolean isImeWindowHiddenExact() { return false; }
    default void onPhysicalTypingKeyToIme() {}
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

    int KEY_DOWN = 0;
    int KEY_UP = 1;

    /** Returns true when an active external desktop WM intercepts remapped keys. */
    default boolean hasDesktopKeyInterceptor() { return false; }

    /**
     * Delivers a post-ModWatermark, post-remap normalized key event to the external desktop WM.
     *
     * @param action           {@link #KEY_DOWN} (0) or {@link #KEY_UP} (1)
     * @param effEvdev         remapped Linux evdev keycode
     * @param effMods          normalized XKB modifier mask ({@code KeybindingLogic.MOD_*})
     *                         merged with virtual modifier rail bits
     * @param lockedMods       normalized XKB lock mask ({@code LOCK_CAPS | LOCK_NUM})
     * @param repeatCount      Android KeyEvent repeat count
     * @param eventTimeMs      event timestamp in ms
     * @param fromBridge       true when delivered via KeyBridge companion
     * @param syntheticRelease true when synthesized by KeyBridge on focus/disconnect recovery
     * @return true if dispatched to the desktop WM
     */
    default boolean onDesktopKeyEvent(
            int action, int effEvdev, int effMods, int lockedMods,
            int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
        return false;
    }
}
