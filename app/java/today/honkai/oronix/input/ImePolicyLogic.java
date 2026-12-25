package today.honkai.oronix.input;

import today.honkai.oronix.display.ExternalDisplayLogic;
/**
 * Pure-JVM IME mode resolution, Qt/SDL3/hardware-keyboard IME heuristics,
 * tap-near-IME-cursor geometry, ASCII-to-evdev mapping, and non-ASCII detection.
 */
public final class ImePolicyLogic {
    public static final String IME_MODE_RESIZE = "resize";
    public static final String IME_MODE_OVERLAY = "overlay";

    public static final int EVDEV_BACKSPACE = 14;
    public static final int EVDEV_ENTER = 28;
    public static final int EVDEV_DELETE = 111;
    private static final int SHIFT_FLAG = 0x100;
    private static final int NON_SHIFT_VIRT_MODS =
        ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_ALT | ModifierRailLogic.MOD_SUPER;

    /** Result of evaluating soft-IME setComposingText / commitText against active virtual modifiers. */
    public static final class SoftImeAction {
        public enum Kind {
            PASS_THROUGH,
            SWALLOW,
            SEND_KEY
        }

        public static final SoftImeAction PASS =
            new SoftImeAction(Kind.PASS_THROUGH, 0, false, "", null, false);
        public static final SoftImeAction SWALLOW_CLEAR =
            new SoftImeAction(Kind.SWALLOW, 0, false, "", null, false);

        public final Kind kind;
        public final int evdev;
        public final boolean shift;
        public final String nextSuppressedComposing;
        /** Non-null only when PASS_THROUGH strips an already-intercepted composing prefix on commitText. */
        public final String effectiveText;
        public final boolean scheduleRestart;

        private SoftImeAction(Kind kind, int evdev, boolean shift,
                              String nextSuppressedComposing, String effectiveText,
                              boolean scheduleRestart) {
            this.kind = kind;
            this.evdev = evdev;
            this.shift = shift;
            this.nextSuppressedComposing = nextSuppressedComposing != null ? nextSuppressedComposing : "";
            this.effectiveText = effectiveText;
            this.scheduleRestart = scheduleRestart;
        }

        static SoftImeAction passThroughWithText(String effectiveText) {
            return new SoftImeAction(Kind.PASS_THROUGH, 0, false, "", effectiveText, false);
        }

        static SoftImeAction swallow(String nextSuppressedComposing, boolean scheduleRestart) {
            if ((nextSuppressedComposing == null || nextSuppressedComposing.isEmpty()) && !scheduleRestart) {
                return SWALLOW_CLEAR;
            }
            return new SoftImeAction(Kind.SWALLOW, 0, false, nextSuppressedComposing, null, scheduleRestart);
        }

        static SoftImeAction sendKey(int evdev, boolean shift,
                                     String nextSuppressedComposing, boolean scheduleRestart) {
            return new SoftImeAction(Kind.SEND_KEY, evdev, shift, nextSuppressedComposing, null, scheduleRestart);
        }
    }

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

    private static int resolveVirtualModChar(char ch, int mods) {
        int code = asciiToEvdev(ch);
        if (code == 0) return 0;
        int evdev = code & 0xFF;
        boolean needShift = (code & SHIFT_FLAG) != 0;
        boolean hasNonShift = (mods & NON_SHIFT_VIRT_MODS) != 0;
        boolean hasShift = (mods & ModifierRailLogic.MOD_SHIFT) != 0;
        if (hasNonShift) {
            if (!hasShift && ch >= 'A' && ch <= 'Z') {
                needShift = false;
            }
            if (hasShift) {
                needShift = true;
            }
        } else {
            needShift = true;
        }
        return evdev | (needShift ? SHIFT_FLAG : 0);
    }

    /**
     * Resolves a single ASCII character to a synthetic evdev shortcut {@code evdev | (shift ? 0x100 : 0)}
     * when a virtual modifier is active and no prior IME composition is in progress, or 0 otherwise.
     * Strips soft-keyboard auto-capitalization Shift for {@code 'A'..'Z'} when a non-Shift virtual
     * modifier is active without virtual Shift, while preserving shifted ASCII punctuation.
     */
    public static int resolveVirtualModTextShortcut(CharSequence text, int virtualModMask,
                                                    boolean hadPriorComposing) {
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;
        if (mods == 0 || hadPriorComposing || text == null || text.length() != 1) return 0;
        return resolveVirtualModChar(text.charAt(0), mods);
    }

    /**
     * Resolves single-step soft-IME delete operations ({@code before=1, after=0} -> Backspace;
     * {@code before=0, after=1} -> Forward Delete) to an evdev code when a non-Shift virtual
     * modifier (Ctrl/Alt/Super) is active and no prior IME composition is in progress, or 0 otherwise.
     */
    public static int resolveVirtualModDeleteShortcut(int beforeLength, int afterLength,
                                                      int virtualModMask, boolean hadPriorComposing) {
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;
        if ((mods & NON_SHIFT_VIRT_MODS) == 0 || hadPriorComposing) return 0;
        if (beforeLength == 1 && afterLength == 0) return EVDEV_BACKSPACE;
        if (beforeLength == 0 && afterLength == 1) return EVDEV_DELETE;
        return 0;
    }

    /**
     * Evaluates {@code InputConnection.setComposingText()} against active virtual modifiers and any
     * already-intercepted composing text awaiting a deferred {@code restartInput()}.
     */
    public static SoftImeAction evaluateComposingShortcut(CharSequence text,
                                                          String suppressedComposing,
                                                          boolean hadPriorComposing,
                                                          int virtualModMask) {
        if (hadPriorComposing) return SoftImeAction.PASS;
        String s = text != null ? text.toString() : "";
        String sup = suppressedComposing != null ? suppressedComposing : "";
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;

        if (!sup.isEmpty()) {
            if (s.equals(sup)) {
                return SoftImeAction.swallow(sup, true);
            }
            if (s.isEmpty()) {
                return SoftImeAction.SWALLOW_CLEAR;
            }
            if (s.length() < sup.length() && sup.startsWith(s)) {
                return SoftImeAction.swallow(s, true);
            }
            if (mods != 0 && s.length() == sup.length() + 1 && s.startsWith(sup)) {
                int code = resolveVirtualModChar(s.charAt(sup.length()), mods);
                if (code != 0) {
                    return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, s, true);
                }
            }
            /* Fall through to single-char shortcut check in case the IME reset its own composing span. */
        }

        if (mods == 0 || s.length() != 1) return SoftImeAction.PASS;
        int code = resolveVirtualModChar(s.charAt(0), mods);
        if (code == 0) return SoftImeAction.PASS;
        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, s, true);
    }

    /**
     * Evaluates {@code InputConnection.commitText()} against active virtual modifiers and any
     * already-intercepted composing text awaiting a deferred {@code restartInput()}.
     */
    public static SoftImeAction evaluateCommitShortcut(CharSequence text,
                                                       String suppressedComposing,
                                                       boolean hadPriorComposing,
                                                       int virtualModMask) {
        if (hadPriorComposing) return SoftImeAction.PASS;
        String s = text != null ? text.toString() : "";
        String sup = suppressedComposing != null ? suppressedComposing : "";
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;

        if (!sup.isEmpty()) {
            if (s.equals(sup)) {
                return SoftImeAction.SWALLOW_CLEAR;
            }
            if (s.length() == sup.length() + 1 && s.startsWith(sup)) {
                char delta = s.charAt(sup.length());
                if (mods != 0) {
                    int code = resolveVirtualModChar(delta, mods);
                    if (code != 0) {
                        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, "", false);
                    }
                }
                return SoftImeAction.passThroughWithText(String.valueOf(delta));
            }
            /* Fall through to single-char shortcut check in case the IME reset its own composing span. */
        }

        if (mods == 0 || s.length() != 1) return SoftImeAction.PASS;
        int code = resolveVirtualModChar(s.charAt(0), mods);
        if (code == 0) return SoftImeAction.PASS;
        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, "", false);
    }
}
