package today.honkai.oronix.input;

import today.honkai.oronix.display.ExternalDisplayLogic;
/**
 * Pure-JVM IME mode resolution, Qt/SDL3/hardware-keyboard IME heuristics,
 * tap-near-IME-cursor geometry, ASCII-to-evdev mapping, and non-ASCII detection.
 */
public final class ImePolicyLogic {
    public static final String IME_MODE_RESIZE = "resize";
    public static final String IME_MODE_OVERLAY = "overlay";

    private static final short[] ASCII_EVDEV = new short[128];
    static {
        mapKeyRow(2, "1234567890-=", "!@#$%^&*()_+");
        mapKeyRow(16, "qwertyuiop[]", "QWERTYUIOP{}");
        mapKeyRow(30, "asdfghjkl;'", "ASDFGHJKL:\"");
        mapKeyRow(41, "`", "~");
        mapKeyRow(43, "\\", "|");
        mapKeyRow(44, "zxcvbnm,./", "ZXCVBNM<>?");
        ASCII_EVDEV['\b'] = 14;
        ASCII_EVDEV['\t'] = 15;
        ASCII_EVDEV['\n'] = 28;
        ASCII_EVDEV['\r'] = 28;
        ASCII_EVDEV[' '] = 57;
        ASCII_EVDEV[0x7f] = 111;
    }

    private ImePolicyLogic() {}

    private static void mapKeyRow(int baseEvdev, String normal, String shifted) {
        for (int i = 0; i < normal.length(); i++) {
            ASCII_EVDEV[normal.charAt(i)] = (short) (baseEvdev + i);
            ASCII_EVDEV[shifted.charAt(i)] = (short) ((baseEvdev + i) | 0x100);
        }
    }

    /**
     * Maps US-ASCII characters matching wlbridge's MIN_XKB_KEYMAP to {@code evdev | (shift ? 0x100 : 0)},
     * or 0 when unmapped (e.g. non-ASCII or unsupported control characters).
     */
    public static int asciiToEvdev(char ch) {
        return ch < 128 ? ASCII_EVDEV[ch] : 0;
    }

    public static boolean containsNonAscii(CharSequence s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7f) return true;
        }
        return false;
    }

    public static String normalizeImeMode(String v) {
        return IME_MODE_OVERLAY.equals(v) ? IME_MODE_OVERLAY : IME_MODE_RESIZE;
    }

    public static String normalizeImeModeOverride(String v) {
        if (IME_MODE_RESIZE.equals(v)) return IME_MODE_RESIZE;
        if (IME_MODE_OVERLAY.equals(v)) return IME_MODE_OVERLAY;
        return "";
    }

    public static String resolveImeMode(String globalMode, String appOverride) {
        String ov = normalizeImeModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeImeMode(globalMode);
    }

    public static boolean isImeOverlay(String mode) {
        return IME_MODE_OVERLAY.equals(mode);
    }

    /**
     * Returns true when a tap is near the client's zwp_text_input_v3 cursor rectangle.
     * Clients like SDL3/osu! report a zero-width left-edge caret for wide LTR search boxes,
     * so narrow carets extend further to the right while keeping a tight vertical band.
     */
    static boolean isTapNearImeCursor(float tapX, float tapY, int curX, int curY, int curW, int curH, float density) {
        float d = density > 0f ? density : 1f;
        float padY = 24f * d;
        float padLeft = 100f * d;
        float padRight = (curW <= Math.round(4f * d)) ? 960f * d : 120f * d;
        return tapY >= curY - padY && tapY <= curY + curH + padY
            && tapX >= curX - padLeft && tapX <= curX + curW + padRight;
    }

    /**
     * Returns true when a zwp_text_input_v3 enable commit matches Qt QAbstractItemView
     * (QListView/QTreeView/QTableView) type-ahead search rather than a text editor: no
     * surrounding text, default/unchanged content type (hint=0 or 7, purpose=0 — Qt omits
     * set_content_type when re-enabling with unchanged ImhNone), and a wide/square item
     * cell rect (logical w >= 24 && w >= h) instead of a narrow text caret.
     */
    public static boolean isNonTextItemViewIme(boolean hasSurrounding, int hint, int purpose, int curLogW, int curLogH) {
        return !hasSurrounding && (hint == 0 || hint == 7) && purpose == 0
            && curLogW >= 24 && curLogH > 0 && curLogW >= curLogH;
    }

    /**
     * Binds an Android InputConnection for X11/Xwayland windows when a hardware keyboard is active
     * (so host IMEs can compose CJK and commit through X11ImeBridge without popping up a soft keyboard).
     */
    static boolean shouldBindHwX11Ime(boolean hasWindow, boolean hwKeyboard, boolean imeEnabled,
                                      boolean clientHasTextInput, boolean isX11Window,
                                      boolean hasX11Socket) {
        return hasWindow && hwKeyboard && !imeEnabled && !clientHasTextInput
            && isX11Window && hasX11Socket;
    }

    /**
     * Determines whether an active physical alphabetic keyboard is attached.
     * Combines Android Configuration state with an InputManager probe so OEM overrides
     * (e.g. ColorOS hardKeyboardHidden=YES) and USB-C/Bluetooth Configuration lag still
     * register as active while folded tablet pogo keyboards without an external alphabetic
     * device return false.
     */
    static boolean isHardwareKeyboardActive(boolean configHasHwKbd, boolean configHwKbdVisible,
                                            boolean hasEnabledExternalAlphaKeyboard) {
        return (configHasHwKbd && configHwKbdVisible) || hasEnabledExternalAlphaKeyboard;
    }

    /**
     * Suppresses Android InputConnection binding when a physical keyboard is active in
     * {@code direct} mode (unless manually overridden via kbdBtn). Applies to both external
     * display projection hosts and single-screen/desktop/XR hosts configured for direct mode.
     */
    static boolean shouldSuppressAndroidImeBinding(boolean hwKeyboardActive,
                                                   String hwKbdMode, boolean manualImeOverride) {
        return hwKeyboardActive && !manualImeOverride
            && !ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(
                ExternalDisplayLogic.normalizeHwKbdMode(hwKbdMode));
    }

    /**
     * Returns true only when soft IME should be auto-shown for a Wayland text-input field.
     * An active physical keyboard or suppressed editor binding always blocks auto-show.
     */
    static boolean shouldAutoShowSoftIme(boolean autoImeDisabled, boolean suppressAuto,
                                         boolean hwKeyboardActive, boolean suppressEditorBinding) {
        return !autoImeDisabled && !suppressAuto && !hwKeyboardActive && !suppressEditorBinding;
    }

    /**
     * Decides whether a key event should be intercepted in View.onKeyPreIme() before Android IME
     * receives it. Protects Ctrl/Alt/Meta shortcuts, Shift+Space, and forced pre-IME keys (plus
     * paired repeat/UP of already-intercepted DOWN keys) from IME theft while preserving virtual
     * keyboards, system keys, gamepads, bare Shift EN/CN toggles, and active CJK composition.
     */
    public static boolean shouldInterceptKeyPreIme(boolean isVirtualKeyboard,
                                                   boolean isSystemKey,
                                                   boolean isGamepadSource,
                                                   boolean imeComposing,
                                                   boolean hasCtrlAltMeta,
                                                   boolean isShiftSpace,
                                                   boolean forcePreImeKey,
                                                   boolean trackedPreImeDown) {
        if (isVirtualKeyboard || isSystemKey || isGamepadSource) return false;
        if (trackedPreImeDown) return true;
        if (imeComposing) return false;
        return hasCtrlAltMeta || isShiftSpace || forcePreImeKey;
    }
}
