package today.honkai.oronix.input;

import java.util.HashSet;
import today.honkai.oronix.display.ExternalDisplayLogic;

public final class ImePolicyLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        /* 1. US-ASCII to evdev mapping matching MIN_XKB_KEYMAP */
        HashSet<Integer> seenKeys = new HashSet<>();
        for (char ch = 0x20; ch <= 0x7E; ch++) {
            int code = ImePolicyLogic.asciiToEvdev(ch);
            check(code != 0 && (code & 0xFF) > 0, "printable ASCII mapped: " + ch);
            check(seenKeys.add(code), "unique (evdev, shift) for: " + ch);
        }
        check(seenKeys.size() == 95, "all 95 printable ASCII chars mapped");
        check(ImePolicyLogic.asciiToEvdev('a') == 30, "a -> 30");
        check(ImePolicyLogic.asciiToEvdev('A') == (30 | 0x100), "A -> shift+30");
        check(ImePolicyLogic.asciiToEvdev('!') == (2 | 0x100), "! -> shift+2");
        check(ImePolicyLogic.asciiToEvdev('~') == (41 | 0x100), "~ -> shift+41");
        check(ImePolicyLogic.asciiToEvdev('|') == (43 | 0x100), "| -> shift+43");
        check(ImePolicyLogic.asciiToEvdev('\n') == 28 && ImePolicyLogic.asciiToEvdev('\r') == 28, "enter -> 28");
        check(ImePolicyLogic.asciiToEvdev('\t') == 15 && ImePolicyLogic.asciiToEvdev('\b') == 14, "tab/bs");
        check(ImePolicyLogic.asciiToEvdev((char) 0x7f) == 111, "del -> 111");
        check(ImePolicyLogic.asciiToEvdev('\0') == 0 && ImePolicyLogic.asciiToEvdev('中') == 0, "unmapped -> 0");

        /* 2. containsNonAscii */
        check(!ImePolicyLogic.containsNonAscii("hello 123!~") && !ImePolicyLogic.containsNonAscii("")
            && !ImePolicyLogic.containsNonAscii(null), "ascii/empty/null only");
        check(ImePolicyLogic.containsNonAscii("你好") && ImePolicyLogic.containsNonAscii("a，b"), "detects non-ascii");

        /* 3. IME mode normalization & overrides */
        check("resize".equals(ImePolicyLogic.normalizeImeMode(null))
            && "resize".equals(ImePolicyLogic.normalizeImeMode("bogus"))
            && "overlay".equals(ImePolicyLogic.normalizeImeMode("overlay")), "normalizeImeMode");
        check("".equals(ImePolicyLogic.normalizeImeModeOverride(null))
            && "".equals(ImePolicyLogic.normalizeImeModeOverride("bogus"))
            && "resize".equals(ImePolicyLogic.normalizeImeModeOverride("resize"))
            && "overlay".equals(ImePolicyLogic.normalizeImeModeOverride("overlay")), "normalizeImeModeOverride");
        check("overlay".equals(ImePolicyLogic.resolveImeMode("resize", "overlay"))
            && "resize".equals(ImePolicyLogic.resolveImeMode("overlay", "resize"))
            && "overlay".equals(ImePolicyLogic.resolveImeMode("overlay", ""))
            && "resize".equals(ImePolicyLogic.resolveImeMode("resize", "")), "resolveImeMode");
        check(ImePolicyLogic.isImeOverlay("overlay") && !ImePolicyLogic.isImeOverlay("resize") && !ImePolicyLogic.isImeOverlay(""),
            "isImeOverlay");

        /* 4. Tap-near-IME-cursor geometry */
        check(ImePolicyLogic.isTapNearImeCursor(1800f, 180f, 1700, 150, 0, 50, 2.5f), "tap near caret");
        check(ImePolicyLogic.isTapNearImeCursor(2800f, 410f, 435, 380, 0, 50, 2.625f), "tap right side of wide tablet search bar");
        check(!ImePolicyLogic.isTapNearImeCursor(3100f, 410f, 435, 380, 0, 50, 2.625f), "tap beyond +960dp right of caret");
        check(!ImePolicyLogic.isTapNearImeCursor(1800f, 320f, 1700, 150, 0, 50, 2.5f), "tap below search box row");
        check(!ImePolicyLogic.isTapNearImeCursor(1696f, 1200f, 1700, 150, 0, 50, 2.5f), "tap center screen Play button");
        check(ImePolicyLogic.isTapNearImeCursor(500f, 110f, 100, 100, 300, 40, 2.0f), "tap near wide box");
        check(!ImePolicyLogic.isTapNearImeCursor(700f, 110f, 100, 100, 300, 40, 2.0f), "tap outside wide box");

        /* 5. Qt QAbstractItemView type-ahead IME vs real text editors/terminals */
        check(ImePolicyLogic.isNonTextItemViewIme(false, 7, 0, 60, 60), "Krita brush preset cell suppressed");
        check(ImePolicyLogic.isNonTextItemViewIme(false, 0, 0, 60, 60), "Krita brush preset re-enable suppressed");
        check(ImePolicyLogic.isNonTextItemViewIme(false, 7, 0, 214, 27), "Krita layer row suppressed");
        check(!ImePolicyLogic.isNonTextItemViewIme(true, 7, 0, 60, 60), "surrounding text present -> real editor");
        check(!ImePolicyLogic.isNonTextItemViewIme(true, 4, 0, 10, 17), "Krita Save QLineEdit allowed");
        check(!ImePolicyLogic.isNonTextItemViewIme(false, 0, 0, 10, 17), "Krita empty Search QLineEdit narrow caret allowed");
        check(!ImePolicyLogic.isNonTextItemViewIme(false, 0, 0, 0, 40), "SDL3/osu! zero-width caret allowed");
        check(!ImePolicyLogic.isNonTextItemViewIme(false, 7, 13, 60, 60), "terminal purpose=13 allowed");
        check(!ImePolicyLogic.isNonTextItemViewIme(false, 7, 0, -1, -1), "no cursor rect allowed");

        /* 6. Hardware-keyboard X11 IME binding eligibility */
        check(ImePolicyLogic.shouldBindHwX11Ime(true, true, false, false, true, true),
            "binds InputConnection for X11 window with hardware keyboard");
        check(!ImePolicyLogic.shouldBindHwX11Ime(false, true, false, false, true, true), "skips when no window");
        check(!ImePolicyLogic.shouldBindHwX11Ime(true, false, false, false, true, true), "skips without hardware keyboard");
        check(!ImePolicyLogic.shouldBindHwX11Ime(true, true, true, false, true, true), "skips when native Wayland text-input active");
        check(!ImePolicyLogic.shouldBindHwX11Ime(true, true, false, true, true, true), "skips when Wayland client implements text-input-v3");
        check(!ImePolicyLogic.shouldBindHwX11Ime(true, true, false, false, false, true), "skips native Wayland window");
        check(!ImePolicyLogic.shouldBindHwX11Ime(true, true, false, false, true, false), "skips when no Xwayland socket");

        /* 7. Hardware keyboard detection, external IME binding suppression, and soft-IME auto-show policy */
        check(!ImePolicyLogic.isHardwareKeyboardActive(false, false, false), "hwKbd: touch-only -> false");
        check(ImePolicyLogic.isHardwareKeyboardActive(false, false, true), "hwKbd: USB-C/BT config lag -> true");
        check(!ImePolicyLogic.isHardwareKeyboardActive(false, true, false), "hwKbd: NOKEYS without external -> false");
        check(ImePolicyLogic.isHardwareKeyboardActive(false, true, true), "hwKbd: NOKEYS with external -> true");
        check(!ImePolicyLogic.isHardwareKeyboardActive(true, false, false), "hwKbd: folded tablet pogo -> false");
        check(ImePolicyLogic.isHardwareKeyboardActive(true, false, true), "hwKbd: ColorOS override with external -> true");
        check(ImePolicyLogic.isHardwareKeyboardActive(true, true, false), "hwKbd: standard visible config -> true");
        check(ImePolicyLogic.isHardwareKeyboardActive(true, true, true), "hwKbd: both active -> true");

        String[] hwModes = { null, "", "   ", "direct", "  DIRECT ", "unknown", "android_ime", "  ANDROID_IME " };
        for (boolean ov : new boolean[]{ false, true }) {
            for (String mode : hwModes) {
                check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(false, mode, ov),
                    "suppressBind: touch-only (no physical keyboard) always false");
            }
        }
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, ExternalDisplayLogic.HW_KBD_DIRECT, false),
            "suppressBind: hwKbd + direct -> true (single-screen, desktop, XR, and external)");
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, "  DIRECT ", false),
            "suppressBind: hwKbd + padded DIRECT -> true");
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, null, false),
            "suppressBind: null normalizes to direct -> true");
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, "", false),
            "suppressBind: empty normalizes to direct -> true");
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, "   ", false),
            "suppressBind: blank normalizes to direct -> true");
        check(ImePolicyLogic.shouldSuppressAndroidImeBinding(true, "unknown", false),
            "suppressBind: unknown normalizes to direct -> true");
        check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(true, ExternalDisplayLogic.HW_KBD_DIRECT, true),
            "suppressBind: manual override disables suppression in direct mode");
        check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(true, null, true),
            "suppressBind: manual override disables suppression when mode is null");
        check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(true, ExternalDisplayLogic.HW_KBD_ANDROID_IME, false),
            "suppressBind: android_ime mode does not suppress binding");
        check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(true, "  ANDROID_IME ", false),
            "suppressBind: padded uppercase ANDROID_IME does not suppress binding");
        check(!ImePolicyLogic.shouldSuppressAndroidImeBinding(true, ExternalDisplayLogic.HW_KBD_ANDROID_IME, true),
            "suppressBind: android_ime with manual override -> false");

        for (boolean autoDis : new boolean[]{ false, true }) {
            for (boolean supAuto : new boolean[]{ false, true }) {
                for (boolean hw : new boolean[]{ false, true }) {
                    for (boolean supBind : new boolean[]{ false, true }) {
                        boolean expected = !autoDis && !supAuto && !hw && !supBind;
                        boolean actual = ImePolicyLogic.shouldAutoShowSoftIme(autoDis, supAuto, hw, supBind);
                        check(actual == expected, "autoShowSoftIme truth table");
                        if (hw) check(!actual, "autoShowSoftIme: hwKbd ALWAYS blocks auto-show");
                    }
                }
            }
        }
        check(ImePolicyLogic.shouldAutoShowSoftIme(false, false, false, false),
            "autoShowSoftIme: touch-only unrestricted field allows auto-show");

        /* 8. Pre-IME key interception guard */
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, true, false, false, false),
            "preIme: Ctrl/Alt/Meta shortcut intercepted");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, false, true, false, false),
            "preIme: Shift+Space intercepted");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, false, false, true, false),
            "preIme: forcePreImeKey seam intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, false, false, false, false),
            "preIme: bare Shift / normal typing passes to IME");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, true, true, false, false, false),
            "preIme: active CJK composing blocks new Ctrl/Alt/Meta intercept");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, true, false, true, false, false),
            "preIme: active CJK composing blocks new Shift+Space intercept");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, true, false, false, true, false),
            "preIme: active CJK composing blocks new forcePreImeKey intercept");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, false, false, false, true),
            "preIme: tracked DOWN pairs repeat/UP even after releasing modifiers");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, true, false, false, false, true),
            "preIme: tracked DOWN still pairs UP even if composing became active");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, true, true, true, true),
            "preIme: virtual keyboard never intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, true, false, false, true, true, true, true),
            "preIme: system keys never intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, true, false, true, true, true, true),
            "preIme: gamepad/joystick source never intercepted");

        /* Exhaustive 8-bit truth table (256 combinations) */
        for (int mask = 0; mask < 256; mask++) {
            boolean isVirtual = (mask & 1) != 0;
            boolean isSystem = (mask & 2) != 0;
            boolean isGamepad = (mask & 4) != 0;
            boolean imeComposing = (mask & 8) != 0;
            boolean hasCtrlAltMeta = (mask & 16) != 0;
            boolean isShiftSpace = (mask & 32) != 0;
            boolean forcePreIme = (mask & 64) != 0;
            boolean trackedDown = (mask & 128) != 0;
            boolean expected = !(isVirtual || isSystem || isGamepad)
                && (trackedDown || (!imeComposing && (hasCtrlAltMeta || isShiftSpace || forcePreIme)));
            boolean actual = ImePolicyLogic.shouldInterceptKeyPreIme(
                isVirtual, isSystem, isGamepad, imeComposing,
                hasCtrlAltMeta, isShiftSpace, forcePreIme, trackedDown);
            check(actual == expected, "preIme truth table mask=" + mask);
        }

        System.out.println("ImePolicyLogicTest: " + passed + " checks passed");
    }
}
