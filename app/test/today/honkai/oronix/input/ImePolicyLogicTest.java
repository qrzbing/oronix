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
        check("pan".equals(ImePolicyLogic.normalizeImeMode("pan"))
            && "pan".equals(ImePolicyLogic.normalizeImeModeOverride("pan"))
            && "pan".equals(ImePolicyLogic.resolveImeMode("resize", "pan"))
            && "pan".equals(ImePolicyLogic.resolveImeMode("pan", ""))
            && "overlay".equals(ImePolicyLogic.resolveImeMode("pan", "overlay")), "pan layout mode normalize/resolve");
        check(ImePolicyLogic.isImeOverlay("pan") && ImePolicyLogic.isImePan("pan")
            && !ImePolicyLogic.isImePan("overlay") && !ImePolicyLogic.isImePan("resize"), "pan is a non-resizing layout");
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

        /* 7b. Hardware-keyboard IME window modes (off / manual / auto), floating button & manual override cleanup */
        check("off".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode(null))
            && "off".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode(""))
            && "off".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode("  "))
            && "off".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode("bogus"))
            && "off".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode("OFF"))
            && "manual".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode(" MANUAL "))
            && "auto".equals(ImePolicyLogic.normalizeHwKbdImeWindowMode("  Auto\t")),
            "normalizeHwKbdImeWindowMode");

        check(ImePolicyLogic.isAndroidImeHwKbdMode("android_ime")
            && ImePolicyLogic.isAndroidImeHwKbdMode("  ANDROID_IME ")
            && !ImePolicyLogic.isAndroidImeHwKbdMode("direct")
            && !ImePolicyLogic.isAndroidImeHwKbdMode(null)
            && !ImePolicyLogic.isAndroidImeHwKbdMode(""),
            "isAndroidImeHwKbdMode");

        String[] winModes = { null, "", "off", "manual", "auto", "AUTO", "bogus" };
        String[] kbdModes = { ExternalDisplayLogic.HW_KBD_DIRECT, ExternalDisplayLogic.HW_KBD_ANDROID_IME };
        for (boolean hw : new boolean[]{ false, true }) {
            for (boolean supBind : new boolean[]{ false, true }) {
                for (String km : kbdModes) {
                    for (String wm : winModes) {
                        boolean isAutoWin = ImePolicyLogic.HW_KBD_IME_WIN_AUTO.equals(
                            ImePolicyLogic.normalizeHwKbdImeWindowMode(wm));
                        boolean isAndroidIme = ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(km);
                        boolean expectedAllow = !supBind && (!hw || (isAndroidIme && isAutoWin));
                        check(ImePolicyLogic.shouldAllowAutoImeWindow(hw, supBind, km, wm) == expectedAllow,
                            "shouldAllowAutoImeWindow hw=" + hw + " supBind=" + supBind + " km=" + km + " wm=" + wm);
                        for (boolean autoDis : new boolean[]{ false, true }) {
                            for (boolean supAuto : new boolean[]{ false, true }) {
                                boolean expectedAuto = !autoDis && !supAuto && expectedAllow;
                                check(ImePolicyLogic.shouldAutoShowSoftIme(autoDis, supAuto, hw, supBind, km, wm) == expectedAuto,
                                    "shouldAutoShowSoftIme(6-arg)");
                            }
                        }
                    }
                }
            }
        }
        /* Direct mode never auto-shows with hwKbd even if stale winMode="auto" and suppressBind=false */
        check(!ImePolicyLogic.shouldAutoShowSoftIme(
                false, false, true, false, ExternalDisplayLogic.HW_KBD_DIRECT, ImePolicyLogic.HW_KBD_IME_WIN_AUTO),
            "direct mode with stale auto winMode still blocks hwKbd auto-show");
        /* android_ime + auto allows Wayland textbox auto-show */
        check(ImePolicyLogic.shouldAutoShowSoftIme(
                false, false, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO),
            "android_ime + auto allows hwKbd auto-show");
        /* android_ime + manual blocks auto-show */
        check(!ImePolicyLogic.shouldAutoShowSoftIme(
                false, false, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL),
            "android_ime + manual keeps auto-show disabled");

        /* Floating IME button visibility across touch-only, direct, off, manual, auto */
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                false, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                true, true, true, false, true),
            "floating button hidden when no window");
        /* Touch-only preserves legacy formula regardless of hwKbdMode / winMode */
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, false, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                false, true, false, true, false),
            "touch-only Kate (imeEnabled=true, autoDisabled=false) hides floating button");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, false, false, ExternalDisplayLogic.HW_KBD_DIRECT, ImePolicyLogic.HW_KBD_IME_WIN_OFF,
                false, false, false, false, false),
            "touch-only non-text-input window shows floating button");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, false, false, ExternalDisplayLogic.HW_KBD_DIRECT, ImePolicyLogic.HW_KBD_IME_WIN_OFF,
                true, true, false, true, false),
            "touch-only autoDisabled window shows floating button");
        /* hwKbd + direct always hides floating button (even with stale manual/auto winMode or manualOverride) */
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, true, ExternalDisplayLogic.HW_KBD_DIRECT, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                true, true, true, false, true),
            "hwKbd + direct (suppressed) hides floating button");
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_DIRECT, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                false, true, true, false, true),
            "hwKbd + direct (manual override) still hides floating button");
        /* hwKbd + android_ime + off hides floating button */
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_OFF,
                true, true, true, false, true),
            "hwKbd + android_ime + off hides floating button");
        /* hwKbd + android_ime + manual shows floating button even for active Wayland text editors (Kate) */
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                false, true, false, true, false),
            "hwKbd + android_ime + manual shows floating button in Kate (imeEnabled=true)");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                false, false, false, true, false),
            "hwKbd + android_ime + manual shows floating button before focus in Wayland app");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_MANUAL,
                false, false, false, false, true),
            "hwKbd + android_ime + manual shows floating button in X11 app");
        /* hwKbd + android_ime + auto hides floating button in Wayland editor, keeps it for X11/autoDisabled/manual */
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO,
                false, true, false, true, false),
            "hwKbd + android_ime + auto hides floating button in Wayland editor");
        check(!ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO,
                false, false, false, true, false),
            "hwKbd + android_ime + auto hides floating button in unfocused Wayland app with text-input");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO,
                false, false, false, false, true),
            "hwKbd + android_ime + auto keeps floating button for X11 window (imeHwX11=true)");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO,
                true, true, false, true, false),
            "hwKbd + android_ime + auto keeps floating button when per-app auto-IME disabled");
        check(ImePolicyLogic.shouldShowFloatingImeButton(
                true, true, false, ExternalDisplayLogic.HW_KBD_ANDROID_IME, ImePolicyLogic.HW_KBD_IME_WIN_AUTO,
                false, false, true, true, false),
            "hwKbd + android_ime + auto keeps floating button during active manual IME session");

        /* shouldKeepManualOverrideWhenImeHidden: direct + hwKbd only */
        check(ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(true, ExternalDisplayLogic.HW_KBD_DIRECT),
            "direct + hwKbd retains manual override when IME window stays hidden");
        check(!ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(true, ExternalDisplayLogic.HW_KBD_ANDROID_IME),
            "android_ime + hwKbd clears manual override when IME window stays hidden");
        check(!ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(false, ExternalDisplayLogic.HW_KBD_DIRECT),
            "touch-only clears manual override when IME window stays hidden");
        check(!ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(false, ExternalDisplayLogic.HW_KBD_ANDROID_IME),
            "touch-only android_ime clears manual override");

        /* 8. Pre-IME key interception guard */
        check(ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, false, true, false, false, false),
            "preIme: Ctrl/Alt/Meta shortcut intercepted");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, false, false, true, false, false),
            "preIme: Shift+Space intercepted");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, false, false, false, true, false),
            "preIme: forcePreImeKey seam intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, false, false, false, false, false),
            "preIme: bare Shift / normal typing passes to IME");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, true, true, false, false, false),
            "preIme: active CJK composing blocks new Ctrl/Alt/Meta intercept");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, true, false, true, false, false),
            "preIme: active CJK composing blocks new Shift+Space intercept");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, true, false, false, true, false),
            "preIme: active CJK composing blocks new forcePreImeKey intercept");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, false, false, false, false, true),
            "preIme: tracked DOWN pairs repeat/UP even after releasing modifiers");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, false, true, false, false, false, true),
            "preIme: tracked DOWN still pairs UP even if composing became active");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, true, false, false, false, true, true, true, true),
            "preIme: virtual keyboard never intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, true, false, false, true, true, true, true),
            "preIme: system keys never intercepted");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(true, false, false, true, false, true, true, true, true),
            "preIme: gamepad/joystick source never intercepted");

        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, false, false, false, false, false),
            "preIme: unbound (DIRECT) plain typing bypasses the IME");
        check(ImePolicyLogic.shouldInterceptKeyPreIme(false, false, false, false, true, false, false, false, false),
            "preIme: unbound bypasses the IME even if a stale composing flag is set");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, true, false, false, false, false, false, false, false),
            "preIme: unbound still leaves the soft keyboard's own keys alone");
        check(!ImePolicyLogic.shouldInterceptKeyPreIme(false, false, true, false, false, false, false, false, false),
            "preIme: unbound still leaves system keys alone");

        /* Exhaustive 9-bit truth table (512 combinations) */
        for (int mask = 0; mask < 512; mask++) {
            boolean imeBound = (mask & 256) != 0;
            boolean isVirtual = (mask & 1) != 0;
            boolean isSystem = (mask & 2) != 0;
            boolean isGamepad = (mask & 4) != 0;
            boolean imeComposing = (mask & 8) != 0;
            boolean hasCtrlAltMeta = (mask & 16) != 0;
            boolean isShiftSpace = (mask & 32) != 0;
            boolean forcePreIme = (mask & 64) != 0;
            boolean trackedDown = (mask & 128) != 0;
            boolean expected = !(isVirtual || isSystem || isGamepad)
                && (!imeBound || trackedDown || (!imeComposing && (hasCtrlAltMeta || isShiftSpace || forcePreIme)));
            boolean actual = ImePolicyLogic.shouldInterceptKeyPreIme(
                imeBound, isVirtual, isSystem, isGamepad, imeComposing,
                hasCtrlAltMeta, isShiftSpace, forcePreIme, trackedDown);
            check(actual == expected, "preIme truth table mask=" + mask);
        }

        /* 8b. Soft keyboard dismissed by the user vs. hidden for another reason */
        {
            ImePolicyLogic.EffectiveImeConfig onFocus = new ImePolicyLogic.EffectiveImeConfig(
                "resize", ImePolicyLogic.AUTO_SHOW_FOCUS, ExternalDisplayLogic.HW_KBD_ANDROID_IME, true,
                ImePolicyLogic.DEFAULT_FLOATING_BTN_MODE, ImePolicyLogic.DEFAULT_IME_DISMISS_POLICY);
            ImePolicyLogic.EffectiveImeConfig onTap = new ImePolicyLogic.EffectiveImeConfig(
                "resize", ImePolicyLogic.AUTO_SHOW_TAP, ExternalDisplayLogic.HW_KBD_ANDROID_IME, true,
                ImePolicyLogic.DEFAULT_FLOATING_BTN_MODE, ImePolicyLogic.DEFAULT_IME_DISMISS_POLICY);
            ImePolicyLogic.GuestTarget act = ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE;
            ImePolicyLogic.UserOverride AUTO = ImePolicyLogic.UserOverride.AUTO;
            ImePolicyLogic.UserOverride BRIDGE = ImePolicyLogic.UserOverride.PIN_BRIDGE;
            ImePolicyLogic.UserOverride SHOW = ImePolicyLogic.UserOverride.PIN_SHOW;
            check(ImePolicyLogic.isUserSoftUiDismissal(true, ImePolicyLogic.SoftUiIntent.SHOW),
                "dismissal: focused window + wanted SHOW is the user's doing");
            check(!ImePolicyLogic.isUserSoftUiDismissal(false, ImePolicyLogic.SoftUiIntent.SHOW),
                "dismissal: a focus loss hides the IME by itself");
            check(!ImePolicyLogic.isUserSoftUiDismissal(true, ImePolicyLogic.SoftUiIntent.PASSIVE)
                && !ImePolicyLogic.isUserSoftUiDismissal(true, ImePolicyLogic.SoftUiIntent.HIDE),
                "dismissal: our own hide is not a user dismissal");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(AUTO, act, false, onFocus, true) == BRIDGE,
                "dismissal: touch + focus threshold latches the keyboard down");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(SHOW, act, false, onFocus, true) == BRIDGE,
                "dismissal: releasing PIN_SHOW must not fall back into auto SHOW");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(AUTO, act, false, onFocus, false) == AUTO,
                "hidden by focus loss: no latch, keyboard returns with focus");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(SHOW, act, false, onTap, true) == AUTO,
                "dismissal: tap threshold just releases PIN_SHOW");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(AUTO, act, true, onFocus, true) == AUTO,
                "dismissal: hardware keyboard candidate bar hiding carries no intent");
            check(ImePolicyLogic.nextOverrideOnSoftUiHidden(ImePolicyLogic.UserOverride.PIN_DIRECT, act, false, onFocus, true)
                    == ImePolicyLogic.UserOverride.PIN_DIRECT,
                "dismissal: explicit PIN_DIRECT untouched");
            /* The latch is released by evidence at least as strong as the dismissal. */
            check(ImePolicyLogic.nextOverrideOnTextInputEnable(BRIDGE, onFocus.dismissPolicy, true, false) == AUTO,
                "dismissal latch: a fresh editor focus releases it");
            check(ImePolicyLogic.nextOverrideOnTextInputEnable(BRIDGE, onFocus.dismissPolicy, false, false) == BRIDGE,
                "dismissal latch: a re-enable of the same editor does not");
            check(ImePolicyLogic.nextOverrideOnEditTap(BRIDGE, act, false, onFocus, false) == AUTO,
                "dismissal latch: an edit tap releases it");
            check(ImePolicyLogic.evaluate(act, false, onFocus, BRIDGE, false).softUi == ImePolicyLogic.SoftUiIntent.PASSIVE,
                "dismissal latch: bound, keyboard stays down");
        }

        /* 8c. Resize-layout keyboard bounce & layout hint */
        check(ImePolicyLogic.isResizeLayoutBounce(false, false, true, false, 57L),
            "bounce: disable-hide then re-show 57 ms later without a touch");
        check(!ImePolicyLogic.isResizeLayoutBounce(true, false, true, false, 57L),
            "bounce: overlay layout never resizes, so never bounces");
        check(!ImePolicyLogic.isResizeLayoutBounce(false, true, true, false, 57L),
            "bounce: hardware keyboard has no resizing soft keyboard");
        check(!ImePolicyLogic.isResizeLayoutBounce(false, false, false, false, 57L),
            "bounce: editor re-enabled but keyboard not re-shown");
        check(!ImePolicyLogic.isResizeLayoutBounce(false, false, true, true, 57L),
            "bounce: the user tapped the editor again themselves");
        check(!ImePolicyLogic.isResizeLayoutBounce(false, false, true, false, ImePolicyLogic.RESIZE_BOUNCE_WINDOW_MS + 1L),
            "bounce: too late to be a reaction to the resize");
        check(!ImePolicyLogic.shouldShowLayoutHint(false, false, false, true, 1),
            "hint: one bounce may be a coincidence");
        check(ImePolicyLogic.shouldShowLayoutHint(false, false, false, true, 2),
            "hint: offered on the second bounce");
        check(!ImePolicyLogic.shouldShowLayoutHint(true, false, false, true, 5),
            "hint: muted for this session");
        check(!ImePolicyLogic.shouldShowLayoutHint(false, true, false, true, 5),
            "hint: shown at most once per app per session");
        check(!ImePolicyLogic.shouldShowLayoutHint(false, false, true, true, 5),
            "hint: never stacked");
        check(!ImePolicyLogic.shouldShowLayoutHint(false, false, false, false, 5),
            "hint: no app to apply the override to");

        /* 9. Virtual-modifier soft-IME single-char shortcut resolution */
        int CTRL = ModifierRailLogic.MOD_CTRL;
        int SHIFT = ModifierRailLogic.MOD_SHIFT;
        int ALT = ModifierRailLogic.MOD_ALT;
        int SUPER = ModifierRailLogic.MOD_SUPER;

        /* 9a. virtualModMask == 0 or unknown/stray bits never intercept */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("c", 0, false) == 0, "vmod=0 never intercepts");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("C", 0, false) == 0, "vmod=0 uppercase never intercepts");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\n", 0, false) == 0, "vmod=0 newline never intercepts");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("c", 0x82, false) == 0, "stray unknown mod bits ignored");

        /* 9b. Active prior composing blocks interception */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("c", CTRL, true) == 0, "prior composing blocks Ctrl+c");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("a", SHIFT, true) == 0, "prior composing blocks Shift+a");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("+", CTRL, true) == 0, "prior composing blocks Ctrl++");

        /* 9c. Non-ASCII, empty, null, multi-char, unmapped control chars never intercept */
        check(ImePolicyLogic.resolveVirtualModTextShortcut(null, CTRL, false) == 0, "null text");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("", CTRL, false) == 0, "empty text");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("cc", CTRL, false) == 0, "multi-char paste/swipe");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("hello", CTRL, false) == 0, "multi-char word");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("你", CTRL, false) == 0, "single CJK char");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("你", SHIFT, false) == 0, "single CJK char with Shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("，", CTRL, false) == 0, "fullwidth punctuation");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\uD83D\uDE00", CTRL, false) == 0, "emoji surrogate pair");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\0", CTRL, false) == 0, "unmapped NUL");

        /* 9d. Ctrl / Alt / Super with lowercase and auto-capitalized uppercase A..Z */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("c", CTRL, false) == 46, "Ctrl+c -> evdev 46, no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("v", CTRL, false) == 47, "Ctrl+v -> evdev 47, no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("a", CTRL, false) == 30, "Ctrl+a -> evdev 30, no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("z", CTRL, false) == 44, "Ctrl+z -> evdev 44, no shift");
        for (char upper = 'A'; upper <= 'Z'; upper++) {
            int lowerEvdev = ImePolicyLogic.asciiToEvdev((char) (upper + ('a' - 'A')));
            for (int mod : new int[]{ CTRL, ALT, SUPER, CTRL | ALT, CTRL | SUPER }) {
                int code = ImePolicyLogic.resolveVirtualModTextShortcut(String.valueOf(upper), mod, false);
                check(code == lowerEvdev, "auto-cap stripped for " + upper + " mod=" + mod);
            }
            for (int mod : new int[]{ CTRL | SHIFT, ALT | SHIFT, SUPER | SHIFT }) {
                int code = ImePolicyLogic.resolveVirtualModTextShortcut(String.valueOf(upper), mod, false);
                check(code == (lowerEvdev | 0x100), "virtual Shift preserved for " + upper + " mod=" + mod);
            }
        }
        /* Lowercase + virtual Shift + Ctrl also keeps shift bit */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("z", CTRL | SHIFT, false) == (44 | 0x100),
            "Ctrl+Shift+z -> evdev 44 + shift");

        /* 9e. Shifted ASCII punctuation preserves Shift even without virtual Shift */
        String shiftedPunct = "!@#$%^&*()_+{}:\"~|<>?";
        for (int i = 0; i < shiftedPunct.length(); i++) {
            char ch = shiftedPunct.charAt(i);
            int expected = ImePolicyLogic.asciiToEvdev(ch);
            check((expected & 0x100) != 0, "sanity shifted punct: " + ch);
            check(ImePolicyLogic.resolveVirtualModTextShortcut(String.valueOf(ch), CTRL, false) == expected,
                "Ctrl+" + ch + " preserves shift");
            check(ImePolicyLogic.resolveVirtualModTextShortcut(String.valueOf(ch), ALT, false) == expected,
                "Alt+" + ch + " preserves shift");
            check(ImePolicyLogic.resolveVirtualModTextShortcut(String.valueOf(ch), CTRL | SHIFT, false) == expected,
                "Ctrl+Shift+" + ch + " preserves shift");
        }
        /* Unshifted punctuation and whitespace */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("-", CTRL, false) == 12, "Ctrl+- -> 12 no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("=", CTRL, false) == 13, "Ctrl+= -> 13 no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut(" ", CTRL, false) == 57, "Ctrl+Space -> 57 no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\t", ALT, false) == 15, "Alt+Tab -> 15 no shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\n", CTRL, false) == 28, "Ctrl+Enter -> 28 no shift");

        /* 9f. Virtual Shift ONLY routes mapped ASCII with shift bit set */
        check(ImePolicyLogic.resolveVirtualModTextShortcut("a", SHIFT, false) == (30 | 0x100), "Shift+a -> 30+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("A", SHIFT, false) == (30 | 0x100), "Shift+A -> 30+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut(" ", SHIFT, false) == (57 | 0x100), "Shift+Space -> 57+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\n", SHIFT, false) == (28 | 0x100), "Shift+Enter -> 28+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("\t", SHIFT, false) == (15 | 0x100), "Shift+Tab -> 15+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("1", SHIFT, false) == (2 | 0x100), "Shift+1 -> 2+shift");
        check(ImePolicyLogic.resolveVirtualModTextShortcut("!", SHIFT, false) == (2 | 0x100), "Shift+! -> 2+shift");

        /* 10. Virtual-modifier soft-IME delete resolution */
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, CTRL, false) == ImePolicyLogic.EVDEV_BACKSPACE,
            "Ctrl+Backspace -> 14");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, ALT, false) == ImePolicyLogic.EVDEV_BACKSPACE,
            "Alt+Backspace -> 14");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, SUPER, false) == ImePolicyLogic.EVDEV_BACKSPACE,
            "Super+Backspace -> 14");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, CTRL | SHIFT, false) == ImePolicyLogic.EVDEV_BACKSPACE,
            "Ctrl+Shift+Backspace -> 14");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 1, CTRL, false) == ImePolicyLogic.EVDEV_DELETE,
            "Ctrl+Delete -> 111");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 1, ALT, false) == ImePolicyLogic.EVDEV_DELETE,
            "Alt+Delete -> 111");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 1, SUPER, false) == ImePolicyLogic.EVDEV_DELETE,
            "Super+Delete -> 111");
        /* Shift-only, mod=0, composing, multi-char, both>0, zero/negative do not intercept */
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, 0, false) == 0, "vmod=0 delete -> 0");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, SHIFT, false) == 0, "Shift-only backspace -> 0");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 1, SHIFT, false) == 0, "Shift-only forward del -> 0");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 0, CTRL, true) == 0, "composing blocks Ctrl+Backspace");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 1, CTRL, true) == 0, "composing blocks Ctrl+Delete");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(2, 0, CTRL, false) == 0, "before>1 falls through");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 2, CTRL, false) == 0, "after>1 falls through");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(1, 1, CTRL, false) == 0, "both>0 falls through");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, 0, CTRL, false) == 0, "0,0 -> 0");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(-1, 0, CTRL, false) == 0, "negative before -> 0");
        check(ImePolicyLogic.resolveVirtualModDeleteShortcut(0, -1, CTRL, false) == 0, "negative after -> 0");

        /* 10b. UTF-16 deleteSurroundingText surrogate-pair shortcut resolution (P2 #7) */
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, "\uD83D\uDE00", null, CTRL, false)
            == ImePolicyLogic.EVDEV_BACKSPACE, "Ctrl+Backspace on surrogate pair before cursor");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, "x\uD83D\uDE00", null, ALT, false)
            == ImePolicyLogic.EVDEV_BACKSPACE, "Alt+Backspace on trailing surrogate pair");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(0, 2, null, "\uD83D\uDE00", CTRL, false)
            == ImePolicyLogic.EVDEV_DELETE, "Ctrl+Delete on surrogate pair after cursor");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(0, 2, null, "\uD83D\uDE00y", SUPER, false)
            == ImePolicyLogic.EVDEV_DELETE, "Super+Delete on leading surrogate pair");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, "ab", null, CTRL, false) == 0,
            "2 BMP chars before cursor does not hijack as single delete");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(0, 2, null, "ab", CTRL, false) == 0,
            "2 BMP chars after cursor does not hijack as single delete");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, null, null, CTRL, false) == 0,
            "null surrounding text with len=2 falls through");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, "\uD83D\uDE00", null, SHIFT, false) == 0,
            "Shift-only never intercepts surrogate-pair delete");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(2, 0, "\uD83D\uDE00", null, CTRL, true) == 0,
            "prior composing blocks surrogate-pair delete");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(1, 0, "a", null, CTRL, false)
            == ImePolicyLogic.EVDEV_BACKSPACE, "1-char delete still resolves Backspace");
        check(ImePolicyLogic.resolveVirtualModDeleteChars(0, 1, null, "a", CTRL, false)
            == ImePolicyLogic.EVDEV_DELETE, "1-char forward delete still resolves Delete");

        /* 11. Composing & commit shortcut evaluation (deferred restart & locked-Ctrl rapid taps) */
        /* 11a. Locked Ctrl rapid taps before deferred restartInput runs: "z" -> "zz" -> "zzy" */
        ImePolicyLogic.SoftImeAction a1 = ImePolicyLogic.evaluateComposingShortcut("z", "", false, CTRL);
        check(a1.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && a1.evdev == 44 && !a1.shift
            && "z".equals(a1.nextSuppressedComposing) && a1.scheduleRestart,
            "locked Ctrl tap 1: setComposingText('z')");
        ImePolicyLogic.SoftImeAction a2 = ImePolicyLogic.evaluateComposingShortcut("zz", a1.nextSuppressedComposing, false, CTRL);
        check(a2.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && a2.evdev == 44 && !a2.shift
            && "zz".equals(a2.nextSuppressedComposing) && a2.scheduleRestart,
            "locked Ctrl rapid tap 2: setComposingText('zz') extracts delta 'z'");
        ImePolicyLogic.SoftImeAction a3 = ImePolicyLogic.evaluateComposingShortcut("zzy", a2.nextSuppressedComposing, false, CTRL);
        check(a3.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && a3.evdev == 21 && !a3.shift
            && "zzy".equals(a3.nextSuppressedComposing) && a3.scheduleRestart,
            "locked Ctrl rapid tap 3: setComposingText('zzy') extracts delta 'y'");

        /* 11b. Auto-cap locked Ctrl rapid taps: "Z" -> "Zz" */
        ImePolicyLogic.SoftImeAction cap1 = ImePolicyLogic.evaluateComposingShortcut("Z", "", false, CTRL);
        check(cap1.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && cap1.evdev == 44 && !cap1.shift
            && "Z".equals(cap1.nextSuppressedComposing) && cap1.scheduleRestart,
            "auto-cap tap 1: 'Z' strips shift, records 'Z'");
        ImePolicyLogic.SoftImeAction cap2 = ImePolicyLogic.evaluateComposingShortcut("Zz", cap1.nextSuppressedComposing, false, CTRL);
        check(cap2.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && cap2.evdev == 44 && !cap2.shift
            && "Zz".equals(cap2.nextSuppressedComposing) && cap2.scheduleRestart,
            "auto-cap rapid tap 2: 'Zz' extracts delta 'z'");

        /* 11c. Redundant echo & composing clear/shrink on suppressed span swallow without firing keys */
        ImePolicyLogic.SoftImeAction echo = ImePolicyLogic.evaluateComposingShortcut("z", "z", false, CTRL);
        check(echo.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && "z".equals(echo.nextSuppressedComposing)
            && echo.scheduleRestart, "redundant composing echo swallowed while locked");
        ImePolicyLogic.SoftImeAction echo0 = ImePolicyLogic.evaluateComposingShortcut("z", "z", false, 0);
        check(echo0.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && "z".equals(echo0.nextSuppressedComposing)
            && echo0.scheduleRestart, "redundant composing echo swallowed after oneshot consumed");
        ImePolicyLogic.SoftImeAction clr = ImePolicyLogic.evaluateComposingShortcut("", "z", false, CTRL);
        check(clr.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && clr.nextSuppressedComposing.isEmpty()
            && !clr.scheduleRestart, "clearing suppressed composing swallows without destructive Backspace");
        ImePolicyLogic.SoftImeAction shrink = ImePolicyLogic.evaluateComposingShortcut("z", "zz", false, CTRL);
        check(shrink.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && "z".equals(shrink.nextSuppressedComposing)
            && shrink.scheduleRestart, "shrinking suppressed composing swallows and keeps restart");

        /* 11d. Suppressed composing leak prevention via COMMIT_DELTA (P0 #1) & Shift-only gate (P1 #2) */
        /* After one-shot Ctrl+c consumed (mods=0), typing 'a' -> setComposingText("ca") commits delta "a" only */
        ImePolicyLogic.SoftImeAction afterOneshot = ImePolicyLogic.evaluateComposingShortcut("ca", "c", false, 0);
        check(afterOneshot.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "a".equals(afterOneshot.effectiveText)
            && "ca".equals(afterOneshot.nextSuppressedComposing)
            && afterOneshot.scheduleRestart,
            "setComposingText('ca') after oneshot Ctrl+c emits COMMIT_DELTA('a') without leaking 'c'");
        ImePolicyLogic.SoftImeAction afterOneshot2 = ImePolicyLogic.evaluateComposingShortcut("cat", afterOneshot.nextSuppressedComposing, false, 0);
        check(afterOneshot2.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "t".equals(afterOneshot2.effectiveText)
            && "cat".equals(afterOneshot2.nextSuppressedComposing)
            && afterOneshot2.scheduleRestart,
            "chained setComposingText('cat') before restart emits COMMIT_DELTA('t')");
        ImePolicyLogic.SoftImeAction afterOneshotCommit = ImePolicyLogic.evaluateCommitShortcut("cat", afterOneshot2.nextSuppressedComposing, false, 0);
        check(afterOneshotCommit.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW
            && afterOneshotCommit.nextSuppressedComposing.isEmpty(),
            "subsequent commitText('cat') swallows without duplicating 'a'/'t' or leaking 'c'");

        /* Non-ASCII, emoji surrogate pair, and multi-char auto-spaced deltas never leak sup into composing */
        ImePolicyLogic.SoftImeAction cjkDelta = ImePolicyLogic.evaluateComposingShortcut("z你", "z", false, CTRL);
        check(cjkDelta.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "你".equals(cjkDelta.effectiveText)
            && "z你".equals(cjkDelta.nextSuppressedComposing)
            && cjkDelta.scheduleRestart,
            "non-ASCII delta commits '你' without leaking 'z'");
        ImePolicyLogic.SoftImeAction emojiDelta0 = ImePolicyLogic.evaluateComposingShortcut("c\uD83D\uDE00", "c", false, 0);
        check(emojiDelta0.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "\uD83D\uDE00".equals(emojiDelta0.effectiveText)
            && "c\uD83D\uDE00".equals(emojiDelta0.nextSuppressedComposing)
            && emojiDelta0.scheduleRestart,
            "emoji surrogate-pair delta after oneshot commits emoji only");
        ImePolicyLogic.SoftImeAction emojiDeltaCtrl = ImePolicyLogic.evaluateComposingShortcut("c\uD83D\uDE00", "c", false, CTRL);
        check(emojiDeltaCtrl.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "\uD83D\uDE00".equals(emojiDeltaCtrl.effectiveText)
            && "c\uD83D\uDE00".equals(emojiDeltaCtrl.nextSuppressedComposing)
            && emojiDeltaCtrl.scheduleRestart,
            "emoji surrogate-pair delta while Ctrl locked commits emoji only");
        ImePolicyLogic.SoftImeAction autoSpacePunct = ImePolicyLogic.evaluateComposingShortcut("c, ", "c", false, 0);
        check(autoSpacePunct.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && ", ".equals(autoSpacePunct.effectiveText)
            && "c, ".equals(autoSpacePunct.nextSuppressedComposing)
            && autoSpacePunct.scheduleRestart,
            "Gboard auto-spaced ', ' delta never leaks 'c'");
        ImePolicyLogic.SoftImeAction prefixMulti = ImePolicyLogic.evaluateComposingShortcut("zebra", "z", false, CTRL);
        check(prefixMulti.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "ebra".equals(prefixMulti.effectiveText)
            && "zebra".equals(prefixMulti.nextSuppressedComposing)
            && prefixMulti.scheduleRestart,
            "multi-char delta starting with sup strips 'z' so sup never leaks into composing");
        ImePolicyLogic.SoftImeAction nonPrefixWord = ImePolicyLogic.evaluateComposingShortcut("hello", "z", false, CTRL);
        check(nonPrefixWord.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH
            && nonPrefixWord.nextSuppressedComposing.isEmpty(),
            "unrelated multi-char composing word passes through cleanly");

        /* Shift-only never hijacks setComposingText (preserves Pinyin & Gboard ?123), while Ctrl+Shift still intercepts */
        check(ImePolicyLogic.evaluateComposingShortcut("a", "", false, SHIFT) == ImePolicyLogic.SoftImeAction.PASS,
            "Shift-only setComposingText('a') passes through");
        check(ImePolicyLogic.evaluateComposingShortcut("A", "", false, SHIFT) == ImePolicyLogic.SoftImeAction.PASS,
            "Shift-only setComposingText('A') passes through");
        ImePolicyLogic.SoftImeAction shiftDelta = ImePolicyLogic.evaluateComposingShortcut("ca", "c", false, SHIFT);
        check(shiftDelta.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA
            && "a".equals(shiftDelta.effectiveText)
            && "ca".equals(shiftDelta.nextSuppressedComposing)
            && shiftDelta.scheduleRestart,
            "Shift-only delta on suppressed composing emits COMMIT_DELTA without firing Shift shortcut");
        ImePolicyLogic.SoftImeAction ctrlShiftZ = ImePolicyLogic.evaluateComposingShortcut("z", "", false, CTRL | SHIFT);
        check(ctrlShiftZ.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && ctrlShiftZ.evdev == 44 && ctrlShiftZ.shift
            && "z".equals(ctrlShiftZ.nextSuppressedComposing) && ctrlShiftZ.scheduleRestart,
            "Ctrl+Shift+z composing still intercepts with shift=true");
        ImePolicyLogic.SoftImeAction ctrlShiftZ2 = ImePolicyLogic.evaluateComposingShortcut("zz", "z", false, CTRL | SHIFT);
        check(ctrlShiftZ2.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && ctrlShiftZ2.evdev == 44 && ctrlShiftZ2.shift
            && "zz".equals(ctrlShiftZ2.nextSuppressedComposing) && ctrlShiftZ2.scheduleRestart,
            "Ctrl+Shift+z rapid composing tap 2 still intercepts with shift=true");

        /* IME reset its own composing span then sent fresh single char */
        ImePolicyLogic.SoftImeAction fresh = ImePolicyLogic.evaluateComposingShortcut("a", "z", false, CTRL);
        check(fresh.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && fresh.evdev == 30 && !fresh.shift
            && "a".equals(fresh.nextSuppressedComposing) && fresh.scheduleRestart,
            "fresh single char after implicit IME reset still intercepts");
        check(ImePolicyLogic.evaluateComposingShortcut("a", "z", false, 0) == ImePolicyLogic.SoftImeAction.PASS,
            "fresh single char after implicit IME reset with mods=0 passes through");

        /* 11e. Same-batch setComposingText('c') + commitText('c') swallows duplicate/leak */
        ImePolicyLogic.SoftImeAction cOneshot = ImePolicyLogic.evaluateCommitShortcut("c", "c", false, 0);
        check(cOneshot.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && cOneshot.nextSuppressedComposing.isEmpty(),
            "same-batch commit after oneshot Ctrl+c swallowed (no 'c' leak)");
        ImePolicyLogic.SoftImeAction cLocked = ImePolicyLogic.evaluateCommitShortcut("c", "c", false, CTRL);
        check(cLocked.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW && cLocked.nextSuppressedComposing.isEmpty(),
            "same-batch commit after locked Ctrl+c swallowed (no double Ctrl+c)");

        /* 11f. Trailing char/emoji/punctuation commit after suppressed composing (P2 #7) */
        ImePolicyLogic.SoftImeAction cSpace0 = ImePolicyLogic.evaluateCommitShortcut("c ", "c", false, 0);
        check(cSpace0.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && " ".equals(cSpace0.effectiveText)
            && cSpace0.nextSuppressedComposing.isEmpty(), "commit 'c ' after oneshot Ctrl+c strips 'c' -> ' '");
        ImePolicyLogic.SoftImeAction cSpaceCtrl = ImePolicyLogic.evaluateCommitShortcut("c ", "c", false, CTRL);
        check(cSpaceCtrl.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && cSpaceCtrl.evdev == 57
            && !cSpaceCtrl.shift && cSpaceCtrl.nextSuppressedComposing.isEmpty(),
            "commit 'c ' while Ctrl locked -> Ctrl+Space");
        ImePolicyLogic.SoftImeAction cSpaceShift = ImePolicyLogic.evaluateCommitShortcut("c ", "c", false, SHIFT);
        check(cSpaceShift.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && cSpaceShift.evdev == 57
            && cSpaceShift.shift && cSpaceShift.nextSuppressedComposing.isEmpty(),
            "commit 'c ' while Shift active -> Shift+Space");
        ImePolicyLogic.SoftImeAction cEmoji0 = ImePolicyLogic.evaluateCommitShortcut("c\uD83D\uDE00", "c", false, 0);
        check(cEmoji0.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && "\uD83D\uDE00".equals(cEmoji0.effectiveText)
            && cEmoji0.nextSuppressedComposing.isEmpty(), "commit 'c😀' strips 'c' -> '😀'");
        ImePolicyLogic.SoftImeAction cEmojiCtrl = ImePolicyLogic.evaluateCommitShortcut("c\uD83D\uDE00", "c", false, CTRL);
        check(cEmojiCtrl.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && "\uD83D\uDE00".equals(cEmojiCtrl.effectiveText),
            "commit 'c😀' while Ctrl locked strips 'c' -> '😀'");
        ImePolicyLogic.SoftImeAction cCommaSpace = ImePolicyLogic.evaluateCommitShortcut("c, ", "c", false, 0);
        check(cCommaSpace.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && ", ".equals(cCommaSpace.effectiveText),
            "commit 'c, ' strips 'c' -> ', '");
        ImePolicyLogic.SoftImeAction cDotSpaceCtrl = ImePolicyLogic.evaluateCommitShortcut("c. ", "c", false, CTRL);
        check(cDotSpaceCtrl.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && ". ".equals(cDotSpaceCtrl.effectiveText),
            "commit 'c. ' while Ctrl locked strips 'c' -> '. '");
        ImePolicyLogic.SoftImeAction cCrlf = ImePolicyLogic.evaluateCommitShortcut("c\r\n", "c", false, 0);
        check(cCrlf.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && "\r\n".equals(cCrlf.effectiveText),
            "commit 'c\\r\\n' strips 'c' -> '\\r\\n'");
        ImePolicyLogic.SoftImeAction cCompoundEmoji = ImePolicyLogic.evaluateCommitShortcut("c\uD83D\uDC4D\uD83C\uDFFD", "c", false, 0);
        check(cCompoundEmoji.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH
            && "\uD83D\uDC4D\uD83C\uDFFD".equals(cCompoundEmoji.effectiveText),
            "commit compound emoji strips 'c'");
        ImePolicyLogic.SoftImeAction zCjk = ImePolicyLogic.evaluateCommitShortcut("z你好", "z", false, 0);
        check(zCjk.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && "你好".equals(zCjk.effectiveText),
            "commit 'z你好' strips 'z' -> '你好'");
        ImePolicyLogic.SoftImeAction cPaste = ImePolicyLogic.evaluateCommitShortcut("clipboard", "c", false, 0);
        check(cPaste.kind == ImePolicyLogic.SoftImeAction.Kind.PASS_THROUGH && cPaste.effectiveText == null,
            "multi-char ASCII paste starting with 'c' is not stripped");

        /* 11g. Direct commitText shortcuts & pass-throughs (Shift-only stays active on commitText) */
        ImePolicyLogic.SoftImeAction directPlus = ImePolicyLogic.evaluateCommitShortcut("+", "", false, CTRL);
        check(directPlus.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && directPlus.evdev == 13
            && directPlus.shift && !directPlus.scheduleRestart, "commitText '+' with Ctrl -> Ctrl+Shift+=");
        ImePolicyLogic.SoftImeAction directShiftA = ImePolicyLogic.evaluateCommitShortcut("a", "", false, SHIFT);
        check(directShiftA.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && directShiftA.evdev == 30
            && directShiftA.shift && !directShiftA.scheduleRestart, "commitText 'a' with Shift -> Shift+a");
        ImePolicyLogic.SoftImeAction directShiftSpace = ImePolicyLogic.evaluateCommitShortcut(" ", "", false, SHIFT);
        check(directShiftSpace.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && directShiftSpace.evdev == 57
            && directShiftSpace.shift && !directShiftSpace.scheduleRestart, "commitText ' ' with Shift -> Shift+Space");
        ImePolicyLogic.SoftImeAction directShiftEnter = ImePolicyLogic.evaluateCommitShortcut("\n", "", false, SHIFT);
        check(directShiftEnter.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && directShiftEnter.evdev == 28
            && directShiftEnter.shift && !directShiftEnter.scheduleRestart, "commitText '\\n' with Shift -> Shift+Enter");
        ImePolicyLogic.SoftImeAction directShiftTab = ImePolicyLogic.evaluateCommitShortcut("\t", "", false, SHIFT);
        check(directShiftTab.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY && directShiftTab.evdev == 15
            && directShiftTab.shift && !directShiftTab.scheduleRestart, "commitText '\\t' with Shift -> Shift+Tab");
        ImePolicyLogic.SoftImeAction directPass = ImePolicyLogic.evaluateCommitShortcut("c", "", false, 0);
        check(directPass == ImePolicyLogic.SoftImeAction.PASS, "vmod=0 commitText uses PASS singleton");
        ImePolicyLogic.SoftImeAction directComp = ImePolicyLogic.evaluateCommitShortcut("c", "", true, CTRL);
        check(directComp == ImePolicyLogic.SoftImeAction.PASS, "prior composing commitText uses PASS singleton");

        /* 12. CursorAnchorInfo mode flags & coordinate mapping */
        check(!ImePolicyLogic.shouldEmitImmediateCursorUpdate(0)
            && !ImePolicyLogic.shouldMonitorCursorUpdates(0), "mode=0 disables immediate & monitor");
        check(ImePolicyLogic.shouldEmitImmediateCursorUpdate(ImePolicyLogic.CURSOR_UPDATE_IMMEDIATE)
            && !ImePolicyLogic.shouldMonitorCursorUpdates(ImePolicyLogic.CURSOR_UPDATE_IMMEDIATE),
            "IMMEDIATE only");
        check(!ImePolicyLogic.shouldEmitImmediateCursorUpdate(ImePolicyLogic.CURSOR_UPDATE_MONITOR)
            && ImePolicyLogic.shouldMonitorCursorUpdates(ImePolicyLogic.CURSOR_UPDATE_MONITOR),
            "MONITOR only");
        int bothModes = ImePolicyLogic.CURSOR_UPDATE_IMMEDIATE | ImePolicyLogic.CURSOR_UPDATE_MONITOR;
        check(ImePolicyLogic.shouldEmitImmediateCursorUpdate(bothModes)
            && ImePolicyLogic.shouldMonitorCursorUpdates(bothModes), "IMMEDIATE | MONITOR");

        check(ImePolicyLogic.computeCursorAnchorRect(10, 20, 0, 0, 0f, 0f, 1f, 1f, 1080, 2400, 2f) == null,
            "zero-size cursor rect rejected");
        check(ImePolicyLogic.computeCursorAnchorRect(10, 20, 2, 24, 0f, 0f, 0f, 1f, 1080, 2400, 2f) == null,
            "zero scaleX rejected");
        check(ImePolicyLogic.computeCursorAnchorRect(10, 20, 2, 24, Float.NaN, 0f, 1f, 1f, 1080, 2400, 2f) == null,
            "NaN offset rejected");
        ImePolicyLogic.CursorAnchorRect r1 = ImePolicyLogic.computeCursorAnchorRect(
            120, 300, 2, 40, 0f, 0f, 1f, 1f, 1080, 2400, 2f);
        check(r1 != null && r1.visible && r1.x == 120f && r1.top == 300f && r1.bottom == 340f
            && r1.baseline > r1.top && r1.baseline < r1.bottom,
            "rootless cursor rect mapped 1:1");
        ImePolicyLogic.CursorAnchorRect rDesk = ImePolicyLogic.computeCursorAnchorRect(
            50, 80, 2, 30, 400f, 120f, 1.5f, 1.5f, 2560, 1600, 2f);
        check(rDesk != null && rDesk.visible && rDesk.x == 475f && rDesk.top == 240f && rDesk.bottom == 285f,
            "desktop window offset + scale applied");
        ImePolicyLogic.CursorAnchorRect rZeroH = ImePolicyLogic.computeCursorAnchorRect(
            100, 200, 12, 0, 0f, 0f, 1f, 1f, 1080, 2400, 2f);
        check(rZeroH != null && rZeroH.visible && rZeroH.bottom > rZeroH.top,
            "width-only cursor rect uses fallback height");
        ImePolicyLogic.CursorAnchorRect rOff = ImePolicyLogic.computeCursorAnchorRect(
            100, 200, 2, 30, -500f, 0f, 1f, 1f, 1080, 2400, 2f);
        check(rOff != null && !rOff.visible, "off-screen desktop window marked invisible");

        /* 13. Unified Global/Display/Per-App config normalizers & resolvers */
        check("".equals(ImePolicyLogic.normalizeHwKbdModeOverride(null))
            && "".equals(ImePolicyLogic.normalizeHwKbdModeOverride("bogus"))
            && "direct".equals(ImePolicyLogic.normalizeHwKbdModeOverride(" DIRECT "))
            && "android_ime".equals(ImePolicyLogic.normalizeHwKbdModeOverride("android_ime")),
            "normalizeHwKbdModeOverride");
        check("direct".equals(ImePolicyLogic.resolveHwKbdMode("android_ime", "direct", ""))
            && "android_ime".equals(ImePolicyLogic.resolveHwKbdMode("direct", "direct", "android_ime"))
            && "android_ime".equals(ImePolicyLogic.resolveHwKbdMode("android_ime", "", "")),
            "resolveHwKbdMode precedence: app > display > global");
        check("".equals(ImePolicyLogic.normalizeHwKbdImeWindowModeOverride(""))
            && "off".equals(ImePolicyLogic.normalizeHwKbdImeWindowModeOverride("passive"))
            && "manual".equals(ImePolicyLogic.normalizeHwKbdImeWindowModeOverride("manual"))
            && "auto".equals(ImePolicyLogic.normalizeHwKbdImeWindowModeOverride("AUTO")),
            "normalizeHwKbdImeWindowModeOverride");
        check("manual".equals(ImePolicyLogic.resolveHwKbdImeWindowMode("off", "manual"))
            && "off".equals(ImePolicyLogic.resolveHwKbdImeWindowMode("off", "")),
            "resolveHwKbdImeWindowMode");
        check("latch".equals(ImePolicyLogic.normalizeDismissPolicy(null))
            && "latch".equals(ImePolicyLogic.normalizeDismissPolicy("bogus"))
            && "auto_reset".equals(ImePolicyLogic.normalizeDismissPolicy(" AUTO_RESET ")),
            "normalizeDismissPolicy defaults to latch");
        check("auto_reset".equals(ImePolicyLogic.resolveDismissPolicy("latch", "auto_reset"))
            && "latch".equals(ImePolicyLogic.resolveDismissPolicy("latch", "")),
            "resolveDismissPolicy");
        /* Touch auto-show threshold: focus < tap < manual */
        check("focus".equals(ImePolicyLogic.normalizeAutoShow(null))
            && "focus".equals(ImePolicyLogic.normalizeAutoShow("bogus"))
            && "tap".equals(ImePolicyLogic.normalizeAutoShow(" TAP "))
            && "manual".equals(ImePolicyLogic.normalizeAutoShow("manual")),
            "normalizeAutoShow defaults to focus");
        check("".equals(ImePolicyLogic.normalizeAutoShowOverride(null))
            && "".equals(ImePolicyLogic.normalizeAutoShowOverride("bogus"))
            && "focus".equals(ImePolicyLogic.normalizeAutoShowOverride("on"))
            && "tap".equals(ImePolicyLogic.normalizeAutoShowOverride("off"))
            && "manual".equals(ImePolicyLogic.normalizeAutoShowOverride("Manual")),
            "normalizeAutoShowOverride migrates legacy on/off to focus/tap");
        check("focus".equals(ImePolicyLogic.resolveAutoShow("focus", "", false))
            && "tap".equals(ImePolicyLogic.resolveAutoShow("focus", "", true))
            && "focus".equals(ImePolicyLogic.resolveAutoShow("manual", "on", true))
            && "manual".equals(ImePolicyLogic.resolveAutoShow("focus", "manual", false))
            && "tap".equals(ImePolicyLogic.resolveAutoShow("tap", "", false)),
            "resolveAutoShow handles explicit override and legacy disableAutoIme");
        check("focus".equals(ImePolicyLogic.migrateLegacyAutoShow(false, "", false, true))
            && "focus".equals(ImePolicyLogic.migrateLegacyAutoShow(false, "", true, true))
            && "tap".equals(ImePolicyLogic.migrateLegacyAutoShow(false, "", true, false))
            && "manual".equals(ImePolicyLogic.migrateLegacyAutoShow(true, "manual", true, true)),
            "migrateLegacyAutoShow maps the legacy boolean to focus/tap");

        ImePolicyLogic.EffectiveImeConfig asFocus = new ImePolicyLogic.EffectiveImeConfig(
            "resize", "focus", "android_ime", false, "auto", "latch");
        ImePolicyLogic.EffectiveImeConfig asTap = new ImePolicyLogic.EffectiveImeConfig(
            "resize", "tap", "android_ime", false, "auto", "latch");
        ImePolicyLogic.EffectiveImeConfig asManual = new ImePolicyLogic.EffectiveImeConfig(
            "resize", "manual", "android_ime", false, "auto", "latch");
        ImePolicyLogic.EffectiveImeConfig asHwAutoShow = new ImePolicyLogic.EffectiveImeConfig(
            "resize", "focus", "android_ime", true, "auto", "latch");
        ImePolicyLogic.EffectiveImeConfig asHwDirect = new ImePolicyLogic.EffectiveImeConfig(
            "resize", "focus", "direct", true, "auto", "latch");
        ImePolicyLogic.GuestTarget tActive = ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE;
        check(new ImePolicyLogic.EffectiveImeConfig("resize", true, "android_ime", false, "auto", "latch").showsOnFocus()
            && !new ImePolicyLogic.EffectiveImeConfig("resize", false, "android_ime", false, "auto", "latch").showsOnEditTap(),
            "boolean shorthand maps true -> focus and false -> manual");
        check(ImePolicyLogic.computeAutoLevel(tActive, false, asFocus) == ImePolicyLogic.ImeLevel.SHOW
            && ImePolicyLogic.computeAutoLevel(tActive, false, asTap) == ImePolicyLogic.ImeLevel.DIRECT
            && ImePolicyLogic.computeAutoLevel(tActive, false, asManual) == ImePolicyLogic.ImeLevel.DIRECT,
            "only the focus threshold shows the soft keyboard on focus alone");
        check(ImePolicyLogic.evaluate(tActive, false, asTap, ImePolicyLogic.UserOverride.AUTO, false).floatingBtn
                == ImePolicyLogic.FloatingBtnState.HIDDEN
            && ImePolicyLogic.evaluate(tActive, false, asManual, ImePolicyLogic.UserOverride.AUTO, false).floatingBtn
                == ImePolicyLogic.FloatingBtnState.DIRECT,
            "smart floating button appears on touch only when taps cannot summon the keyboard");

        check(!ImePolicyLogic.isEditTap(false, true, true, true, true)
            && ImePolicyLogic.isEditTap(true, true, false, true, false)
            && ImePolicyLogic.isEditTap(true, false, true, true, false)
            && ImePolicyLogic.isEditTap(true, false, false, true, true)
            && ImePolicyLogic.isEditTap(true, false, false, false, false)
            && !ImePolicyLogic.isEditTap(true, false, false, true, false),
            "isEditTap needs an active editor plus client response, caret proximity, or no way to locate the caret");

        ImePolicyLogic.UserOverride ovAuto = ImePolicyLogic.UserOverride.AUTO;
        ImePolicyLogic.UserOverride ovBridge = ImePolicyLogic.UserOverride.PIN_BRIDGE;
        ImePolicyLogic.UserOverride ovDirect = ImePolicyLogic.UserOverride.PIN_DIRECT;
        ImePolicyLogic.UserOverride ovShow = ImePolicyLogic.UserOverride.PIN_SHOW;
        check(ImePolicyLogic.nextOverrideOnEditTap(ovAuto, tActive, false, asTap, false) == ovShow,
            "tap threshold: edit tap pins SHOW for this editor session");
        check(ImePolicyLogic.evaluate(tActive, false, asTap, ovShow, false).softUi == ImePolicyLogic.SoftUiIntent.SHOW
            && ImePolicyLogic.evaluate(tActive, false, asTap, ovShow, false).binding == ImePolicyLogic.BindingState.BOUND_WAYLAND
            && ImePolicyLogic.nextOverrideOnImeInsetsHidden(ovShow, false, true) == ovAuto
            && ImePolicyLogic.evaluate(tActive, false, asTap, ovAuto, false).binding == ImePolicyLogic.BindingState.UNBOUND,
            "tap threshold: dismissing the keyboard returns to DIRECT until the next edit tap");
        check(ImePolicyLogic.shouldShowOnEditTap(ovBridge, tActive, false, asFocus, false)
            && ImePolicyLogic.nextOverrideOnEditTap(ovBridge, tActive, false, asFocus, false) == ovAuto
            && ImePolicyLogic.shouldShowOnEditTap(ovAuto, tActive, false, asFocus, false)
            && ImePolicyLogic.nextOverrideOnEditTap(ovAuto, tActive, false, asFocus, false) == ovAuto,
            "focus threshold: edit tap re-shows a dismissed keyboard by dropping the dismissal latch");
        check(!ImePolicyLogic.shouldShowOnEditTap(ovAuto, tActive, false, asManual, false)
            && ImePolicyLogic.nextOverrideOnEditTap(ovAuto, tActive, false, asManual, false) == ovAuto,
            "manual threshold: edit taps never show the keyboard");
        check(!ImePolicyLogic.shouldShowOnEditTap(ovDirect, tActive, false, asFocus, false)
            && !ImePolicyLogic.shouldShowOnEditTap(ovDirect, tActive, false, asTap, false)
            && ImePolicyLogic.nextOverrideOnEditTap(ovDirect, tActive, false, asTap, false) == ovDirect,
            "edit tap never overrides an explicit PIN_DIRECT latch");
        check(!ImePolicyLogic.shouldShowOnEditTap(ovAuto, tActive, false, asTap, true),
            "edit tap is a no-op while the IME window is already visible");
        check(!ImePolicyLogic.shouldShowOnEditTap(ovAuto, ImePolicyLogic.GuestTarget.WL_TEXT_IDLE, false, asTap, false)
            && !ImePolicyLogic.shouldShowOnEditTap(ovAuto, ImePolicyLogic.GuestTarget.WL_TEXT_SUPPRESSED, false, asTap, false)
            && !ImePolicyLogic.shouldShowOnEditTap(ovAuto, ImePolicyLogic.GuestTarget.WL_NO_PROTOCOL, false, asTap, false)
            && !ImePolicyLogic.shouldShowOnEditTap(ovAuto, ImePolicyLogic.GuestTarget.NONE, false, asTap, false),
            "edit tap requires an active protocol editor");
        check(ImePolicyLogic.shouldShowOnEditTap(ovBridge, tActive, true, asHwAutoShow, false)
            && ImePolicyLogic.nextOverrideOnEditTap(ovBridge, tActive, true, asHwAutoShow, false) == ovAuto
            && !ImePolicyLogic.shouldShowOnEditTap(ovAuto, tActive, true, asFocus, false)
            && !ImePolicyLogic.shouldShowOnEditTap(ovAuto, tActive, true, asHwDirect, false),
            "hardware keyboard: edit tap shows the IME window only with android_ime + auto-show");
        check(ImePolicyLogic.resolveHwKbdAutoShow(false, "on")
            && !ImePolicyLogic.resolveHwKbdAutoShow(true, "off")
            && ImePolicyLogic.resolveHwKbdAutoShow(true, ""),
            "resolveHwKbdAutoShow");
        check("auto".equals(ImePolicyLogic.normalizeFloatingBtnMode(null))
            && "always".equals(ImePolicyLogic.normalizeFloatingBtnMode(" ALWAYS "))
            && "never".equals(ImePolicyLogic.normalizeFloatingBtnMode("never"))
            && "auto".equals(ImePolicyLogic.normalizeFloatingBtnMode("bogus")),
            "normalizeFloatingBtnMode");
        check("always".equals(ImePolicyLogic.resolveFloatingBtnMode("auto", "always"))
            && "never".equals(ImePolicyLogic.resolveFloatingBtnMode("never", "")),
            "resolveFloatingBtnMode");
        check("toggle_soft_ui".equals(ImePolicyLogic.normalizeFloatingBtnTapAction(null))
            && "toggle_bridge".equals(ImePolicyLogic.normalizeFloatingBtnTapAction("TOGGLE_BRIDGE"))
            && "ime_picker".equals(ImePolicyLogic.normalizeFloatingBtnTapAction("ime_picker"))
            && "action_menu".equals(ImePolicyLogic.normalizeFloatingBtnTapAction("action_menu"))
            && "none".equals(ImePolicyLogic.normalizeFloatingBtnTapAction("none"))
            && "toggle_soft_ui".equals(ImePolicyLogic.normalizeFloatingBtnTapAction("bogus")),
            "normalizeFloatingBtnTapAction");
        check("action_menu".equals(ImePolicyLogic.normalizeFloatingBtnLongPressAction(null))
            && "ime_picker".equals(ImePolicyLogic.normalizeFloatingBtnLongPressAction("ime_picker"))
            && "none".equals(ImePolicyLogic.normalizeFloatingBtnLongPressAction("none"))
            && "action_menu".equals(ImePolicyLogic.normalizeFloatingBtnLongPressAction("bad")),
            "normalizeFloatingBtnLongPressAction");
        /* Lossless legacy migration from 3-way hwKbdImeWindowMode (off/manual/auto) */
        check(!ImePolicyLogic.migrateLegacyHwKbdAutoShow(false, false, true, "off")
            && !ImePolicyLogic.migrateLegacyHwKbdAutoShow(false, false, true, "manual")
            && ImePolicyLogic.migrateLegacyHwKbdAutoShow(false, false, true, "auto")
            && !ImePolicyLogic.migrateLegacyHwKbdAutoShow(true, false, true, "auto"),
            "migrateLegacyHwKbdAutoShow");
        check("auto".equals(ImePolicyLogic.migrateLegacyFloatingBtnMode(false, "", true, "off"))
            && "always".equals(ImePolicyLogic.migrateLegacyFloatingBtnMode(false, "", true, "manual"))
            && "always".equals(ImePolicyLogic.migrateLegacyFloatingBtnMode(false, "", true, "auto"))
            && "auto".equals(ImePolicyLogic.migrateLegacyFloatingBtnMode(false, "", false, "auto"))
            && "never".equals(ImePolicyLogic.migrateLegacyFloatingBtnMode(true, "never", true, "manual")),
            "migrateLegacyFloatingBtnMode");
        check("on".equals(ImePolicyLogic.migrateLegacyAppHwKbdAutoShow("", "auto"))
            && "off".equals(ImePolicyLogic.migrateLegacyAppHwKbdAutoShow("", "manual"))
            && "off".equals(ImePolicyLogic.migrateLegacyAppHwKbdAutoShow("", "off"))
            && "".equals(ImePolicyLogic.migrateLegacyAppHwKbdAutoShow("", ""))
            && "on".equals(ImePolicyLogic.migrateLegacyAppHwKbdAutoShow("on", "off")),
            "migrateLegacyAppHwKbdAutoShow");
        check("always".equals(ImePolicyLogic.migrateLegacyAppFloatingBtnMode("", "manual"))
            && "always".equals(ImePolicyLogic.migrateLegacyAppFloatingBtnMode("", "auto"))
            && "".equals(ImePolicyLogic.migrateLegacyAppFloatingBtnMode("", "off"))
            && "never".equals(ImePolicyLogic.migrateLegacyAppFloatingBtnMode("never", "manual")),
            "migrateLegacyAppFloatingBtnMode");

        /* 14. Orthogonal GuestTarget classification & 3-level lattice evaluate() invariants */
        check(ImePolicyLogic.classifyGuestTarget(false, true, false, true, true, true, true) == ImePolicyLogic.GuestTarget.NONE,
            "no window -> NONE");
        check(ImePolicyLogic.classifyGuestTarget(true, true, false, true, false, false, false) == ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE,
            "wl enabled -> WL_TEXT_ACTIVE");
        check(ImePolicyLogic.classifyGuestTarget(true, true, true, true, false, false, false) == ImePolicyLogic.GuestTarget.WL_TEXT_SUPPRESSED,
            "wl enabled + suppressAuto -> WL_TEXT_SUPPRESSED");
        check(ImePolicyLogic.classifyGuestTarget(true, false, false, true, false, false, false) == ImePolicyLogic.GuestTarget.WL_TEXT_IDLE,
            "wl client with text_input disabled -> WL_TEXT_IDLE");
        check(ImePolicyLogic.classifyGuestTarget(true, false, false, false, true, true, false) == ImePolicyLogic.GuestTarget.X11_XTEST,
            "x11 with socket -> X11_XTEST");
        check(ImePolicyLogic.classifyGuestTarget(true, false, false, false, true, true, true) == ImePolicyLogic.GuestTarget.X11_EXT_XIM,
            "x11 with ext xim focus -> X11_EXT_XIM");
        check(ImePolicyLogic.classifyGuestTarget(true, false, false, false, false, false, false) == ImePolicyLogic.GuestTarget.WL_NO_PROTOCOL,
            "wayland without text_input -> WL_NO_PROTOCOL");

        ImePolicyLogic.EffectiveImeConfig cfgAndroidPassive = new ImePolicyLogic.EffectiveImeConfig(
            "resize", true, "android_ime", false, "auto", "latch");
        ImePolicyLogic.EffectiveImeConfig cfgAndroidAlwaysBtn = new ImePolicyLogic.EffectiveImeConfig(
            "overlay", true, "android_ime", false, "always", "latch");
        ImePolicyLogic.EffectiveImeConfig cfgAndroidAutoShow = new ImePolicyLogic.EffectiveImeConfig(
            "resize", true, "android_ime", true, "auto", "auto_reset");
        ImePolicyLogic.EffectiveImeConfig cfgDirectAlwaysBtn = new ImePolicyLogic.EffectiveImeConfig(
            "resize", true, "direct", false, "always", "latch");
        ImePolicyLogic.EffectiveImeConfig cfgDirectNeverBtn = new ImePolicyLogic.EffectiveImeConfig(
            "resize", true, "direct", false, "never", "auto_reset");
        ImePolicyLogic.EffectiveImeConfig cfgNoTouchAuto = new ImePolicyLogic.EffectiveImeConfig(
            "resize", false, "android_ime", true, "auto", "latch");

        /* Exhaustive lattice invariants across ALL targets x hwKbd x configs x overrides x insets */
        ImePolicyLogic.EffectiveImeConfig[] allCfgs = {
            cfgAndroidPassive, cfgAndroidAlwaysBtn, cfgAndroidAutoShow,
            cfgDirectAlwaysBtn, cfgDirectNeverBtn, cfgNoTouchAuto
        };
        for (ImePolicyLogic.GuestTarget gt : ImePolicyLogic.GuestTarget.values()) {
            for (boolean hw : new boolean[]{ false, true }) {
                for (ImePolicyLogic.EffectiveImeConfig c : allCfgs) {
                    for (ImePolicyLogic.UserOverride ov : ImePolicyLogic.UserOverride.values()) {
                        for (boolean vis : new boolean[]{ false, true }) {
                            ImePolicyLogic.ImeDecision dec = ImePolicyLogic.evaluate(gt, hw, c, ov, vis);
                            if (dec.effectiveLevel == ImePolicyLogic.ImeLevel.DIRECT) {
                                check(dec.binding == ImePolicyLogic.BindingState.UNBOUND
                                        && dec.softUi == ImePolicyLogic.SoftUiIntent.HIDE,
                                    "invariant DIRECT => UNBOUND + HIDE");
                            }
                            if (gt != ImePolicyLogic.GuestTarget.NONE) {
                                if (dec.effectiveLevel == ImePolicyLogic.ImeLevel.BRIDGE) {
                                    check(dec.binding.isBound() && dec.softUi == ImePolicyLogic.SoftUiIntent.PASSIVE,
                                        "invariant BRIDGE => BOUND + PASSIVE");
                                }
                                if (dec.effectiveLevel == ImePolicyLogic.ImeLevel.SHOW) {
                                    check(dec.binding.isBound() && dec.softUi == ImePolicyLogic.SoftUiIntent.SHOW,
                                        "invariant SHOW => BOUND + SHOW");
                                }
                                if (ov == ImePolicyLogic.UserOverride.PIN_DIRECT) {
                                    check(dec.effectiveLevel == ImePolicyLogic.ImeLevel.DIRECT,
                                        "invariant PIN_DIRECT => DIRECT");
                                }
                                if (ov == ImePolicyLogic.UserOverride.PIN_BRIDGE) {
                                    check(dec.effectiveLevel == ImePolicyLogic.ImeLevel.BRIDGE,
                                        "invariant PIN_BRIDGE => BRIDGE");
                                }
                                if (ov == ImePolicyLogic.UserOverride.PIN_SHOW) {
                                    check(dec.effectiveLevel == ImePolicyLogic.ImeLevel.SHOW,
                                        "invariant PIN_SHOW => SHOW");
                                }
                                if (ImePolicyLogic.FLOATING_BTN_ALWAYS.equals(c.floatingBtnMode)) {
                                    check(dec.floatingBtn != ImePolicyLogic.FloatingBtnState.HIDDEN,
                                        "floatingBtnMode=always shows button regardless of direct/android_ime");
                                }
                                if (ImePolicyLogic.FLOATING_BTN_NEVER.equals(c.floatingBtnMode)) {
                                    check(dec.floatingBtn == ImePolicyLogic.FloatingBtnState.HIDDEN,
                                        "floatingBtnMode=never hides button");
                                }
                            } else {
                                check(dec.floatingBtn == ImePolicyLogic.FloatingBtnState.HIDDEN,
                                    "NONE target always hides floating button");
                            }
                        }
                    }
                }
            }
        }

        /* Specific key scenarios */
        ImePolicyLogic.ImeDecision dHwPass = ImePolicyLogic.evaluate(
            ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO, false);
        check(dHwPass.effectiveLevel == ImePolicyLogic.ImeLevel.BRIDGE
            && dHwPass.binding == ImePolicyLogic.BindingState.BOUND_WAYLAND
            && dHwPass.softUi == ImePolicyLogic.SoftUiIntent.PASSIVE
            && dHwPass.floatingBtn == ImePolicyLogic.FloatingBtnState.HIDDEN,
            "hwKbd android_ime + passive + btn=auto -> BRIDGE + HIDDEN");

        ImePolicyLogic.ImeDecision dHwDirectAlways = ImePolicyLogic.evaluate(
            ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgDirectAlwaysBtn, ImePolicyLogic.UserOverride.AUTO, false);
        check(dHwDirectAlways.effectiveLevel == ImePolicyLogic.ImeLevel.DIRECT
            && dHwDirectAlways.floatingBtn == ImePolicyLogic.FloatingBtnState.DIRECT,
            "hwKbd direct + btn=always shows floating button in DIRECT state (orthogonal!)");

        ImePolicyLogic.ImeDecision dHwDirectBridge = ImePolicyLogic.evaluate(
            ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgDirectAlwaysBtn, ImePolicyLogic.UserOverride.PIN_BRIDGE, false);
        check(dHwDirectBridge.effectiveLevel == ImePolicyLogic.ImeLevel.BRIDGE
            && dHwDirectBridge.binding == ImePolicyLogic.BindingState.BOUND_WAYLAND
            && dHwDirectBridge.softUi == ImePolicyLogic.SoftUiIntent.PASSIVE
            && dHwDirectBridge.floatingBtn == ImePolicyLogic.FloatingBtnState.BRIDGE,
            "hwKbd direct + PIN_BRIDGE -> BOUND_WAYLAND + PASSIVE + BRIDGE btn (no unwanted soft keyboard!)");

        /* Touch screen collapses autoLevel to {DIRECT, SHOW} */
        check(ImePolicyLogic.computeAutoLevel(ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, false, cfgNoTouchAuto)
            == ImePolicyLogic.ImeLevel.DIRECT, "touch autoPopup=false -> autoLevel DIRECT");
        check(ImePolicyLogic.computeAutoLevel(ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, false, cfgAndroidPassive)
            == ImePolicyLogic.ImeLevel.SHOW, "touch autoPopup=true -> autoLevel SHOW");

        /* 15. Pure trigger-agnostic ImeAction transitions */
        /* TOGGLE_BRIDGE in hwKbd android_ime passive: AUTO(BRIDGE) <-> PIN_DIRECT(DIRECT) */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.PIN_DIRECT,
            "TOGGLE_BRIDGE in bound PASSIVE -> PIN_DIRECT");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_DIRECT, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.AUTO,
            "TOGGLE_BRIDGE in PIN_DIRECT -> AUTO (BRIDGE)");

        /* TOGGLE_BRIDGE in hwKbd direct: AUTO(DIRECT) <-> PIN_BRIDGE(BRIDGE, NOT SHOW!) */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgDirectAlwaysBtn, false)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE,
            "TOGGLE_BRIDGE in hwKbd direct -> PIN_BRIDGE (no soft keyboard popup)");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_BRIDGE, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgDirectAlwaysBtn, false)
            == ImePolicyLogic.UserOverride.AUTO,
            "TOGGLE_BRIDGE in PIN_BRIDGE -> AUTO (DIRECT)");

        /* TOGGLE_SOFT_UI in hwKbd android_ime passive: AUTO(BRIDGE) -> PIN_SHOW(SHOW) -> AUTO(BRIDGE) */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidAlwaysBtn, false)
            == ImePolicyLogic.UserOverride.PIN_SHOW,
            "TOGGLE_SOFT_UI in BRIDGE -> PIN_SHOW");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_SHOW, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidAlwaysBtn, true)
            == ImePolicyLogic.UserOverride.AUTO,
            "TOGGLE_SOFT_UI dismissal from PIN_SHOW returns to AUTO (BRIDGE), preserving hwKbd IME!");

        /* TOGGLE_SOFT_UI in hwKbd autoShow (auto=SHOW): dismissing hides soft UI via PIN_BRIDGE, keeping L1 bound */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidAutoShow, true)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE,
            "TOGGLE_SOFT_UI hide when autoLevel=SHOW -> PIN_BRIDGE");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_BRIDGE, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidAutoShow, false)
            == ImePolicyLogic.UserOverride.AUTO,
            "TOGGLE_SOFT_UI show from PIN_BRIDGE when autoLevel=SHOW -> AUTO");

        /* Touch screen: TOGGLE_BRIDGE and TOGGLE_SOFT_UI collapse to 0 <-> 2 on WL_NO_PROTOCOL */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE,
                ImePolicyLogic.GuestTarget.WL_NO_PROTOCOL, false, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.PIN_SHOW,
            "touch TOGGLE_BRIDGE on WL_NO_PROTOCOL -> PIN_SHOW");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.AUTO, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI,
                ImePolicyLogic.GuestTarget.WL_NO_PROTOCOL, false, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.PIN_SHOW,
            "touch TOGGLE_SOFT_UI on WL_NO_PROTOCOL -> PIN_SHOW");

        /* Non-FSM actions leave override untouched; RESET_AUTO always clears */
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_BRIDGE, ImePolicyLogic.ImeAction.SHOW_IME_PICKER,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgDirectAlwaysBtn, false)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE,
            "SHOW_IME_PICKER preserves override");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_DIRECT, ImePolicyLogic.ImeAction.SHOW_ACTION_MENU,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.PIN_DIRECT,
            "SHOW_ACTION_MENU preserves override");
        check(ImePolicyLogic.nextOverrideOnAction(
                ImePolicyLogic.UserOverride.PIN_DIRECT, ImePolicyLogic.ImeAction.RESET_AUTO,
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, true, cfgAndroidPassive, false)
            == ImePolicyLogic.UserOverride.AUTO,
            "RESET_AUTO clears override");

        /* Symmetric latch vs auto_reset for BOTH PIN_DIRECT and PIN_BRIDGE on hwKbd */
        check(ImePolicyLogic.nextOverrideOnWindowChanged(ImePolicyLogic.UserOverride.PIN_DIRECT, "latch", true)
            == ImePolicyLogic.UserOverride.PIN_DIRECT, "latch keeps PIN_DIRECT across windows");
        check(ImePolicyLogic.nextOverrideOnWindowChanged(ImePolicyLogic.UserOverride.PIN_DIRECT, "auto_reset", true)
            == ImePolicyLogic.UserOverride.AUTO, "auto_reset clears PIN_DIRECT on window change");
        check(ImePolicyLogic.nextOverrideOnWindowChanged(ImePolicyLogic.UserOverride.PIN_BRIDGE, "latch", true)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE, "latch keeps hwKbd PIN_BRIDGE across windows");
        check(ImePolicyLogic.nextOverrideOnWindowChanged(ImePolicyLogic.UserOverride.PIN_BRIDGE, "auto_reset", true)
            == ImePolicyLogic.UserOverride.AUTO, "auto_reset clears hwKbd PIN_BRIDGE on window change");
        check(ImePolicyLogic.nextOverrideOnWindowChanged(ImePolicyLogic.UserOverride.PIN_BRIDGE, "latch", false)
            == ImePolicyLogic.UserOverride.AUTO, "touch PIN_BRIDGE always clears on window change");
        check(ImePolicyLogic.nextOverrideOnTextInputEnable(ImePolicyLogic.UserOverride.PIN_DIRECT, "latch", true, true)
            == ImePolicyLogic.UserOverride.PIN_DIRECT, "latch keeps PIN_DIRECT on new text input");
        check(ImePolicyLogic.nextOverrideOnTextInputEnable(ImePolicyLogic.UserOverride.PIN_DIRECT, "auto_reset", true, true)
            == ImePolicyLogic.UserOverride.AUTO, "auto_reset clears PIN_DIRECT on fresh text input");
        check(ImePolicyLogic.nextOverrideOnTextInputEnable(ImePolicyLogic.UserOverride.PIN_BRIDGE, "latch", true, true)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE, "latch keeps hwKbd PIN_BRIDGE on new text input");
        check(ImePolicyLogic.nextOverrideOnTextInputEnable(ImePolicyLogic.UserOverride.PIN_BRIDGE, "auto_reset", true, true)
            == ImePolicyLogic.UserOverride.AUTO, "auto_reset clears hwKbd PIN_BRIDGE on fresh text input");
        check(ImePolicyLogic.nextOverrideOnTextInputEnable(ImePolicyLogic.UserOverride.PIN_DIRECT, "auto_reset", false, true)
            == ImePolicyLogic.UserOverride.PIN_DIRECT, "auto_reset ignores debounced re-enable");
        /* Detaching physical keyboard always clears PIN_DIRECT and PIN_BRIDGE */
        check(ImePolicyLogic.nextOverrideOnHwKeyboardChanged(ImePolicyLogic.UserOverride.PIN_DIRECT, true, false)
            == ImePolicyLogic.UserOverride.AUTO, "unplugging hwKbd clears PIN_DIRECT");
        check(ImePolicyLogic.nextOverrideOnHwKeyboardChanged(ImePolicyLogic.UserOverride.PIN_BRIDGE, true, false)
            == ImePolicyLogic.UserOverride.AUTO, "unplugging hwKbd clears PIN_BRIDGE");
        check(ImePolicyLogic.nextOverrideOnHwKeyboardChanged(ImePolicyLogic.UserOverride.PIN_SHOW, false, true)
            == ImePolicyLogic.UserOverride.AUTO, "plugging hwKbd clears touch PIN_SHOW");
        /* Candidate bar hide (insets hidden) clears PIN_SHOW but NEVER kills PIN_BRIDGE */
        check(ImePolicyLogic.nextOverrideOnImeInsetsHidden(ImePolicyLogic.UserOverride.PIN_SHOW, true, true)
            == ImePolicyLogic.UserOverride.AUTO, "insets hidden clears PIN_SHOW");
        check(ImePolicyLogic.nextOverrideOnImeInsetsHidden(ImePolicyLogic.UserOverride.PIN_BRIDGE, true, true)
            == ImePolicyLogic.UserOverride.PIN_BRIDGE, "insets hidden preserves PIN_BRIDGE");

        /* Xime compatibility workaround: proactive show on hwKbd typing when bound & hidden */
        check(ImePolicyLogic.shouldAutoShowOnHwTyping(
                true, cfgAndroidAutoShow, ImePolicyLogic.BindingState.BOUND_WAYLAND, false),
            "hwKbdAutoShow + bound + hidden wakes IME on physical typing");
        check(!ImePolicyLogic.shouldAutoShowOnHwTyping(
                true, cfgAndroidAutoShow, ImePolicyLogic.BindingState.BOUND_WAYLAND, true),
            "already visible IME does not re-request show on typing");
        check(!ImePolicyLogic.shouldAutoShowOnHwTyping(
                true, cfgAndroidAutoShow, ImePolicyLogic.BindingState.UNBOUND, false),
            "UNBOUND (PIN_DIRECT / direct) never wakes IME on typing");
        check(!ImePolicyLogic.shouldAutoShowOnHwTyping(
                true, cfgAndroidPassive, ImePolicyLogic.BindingState.BOUND_WAYLAND, false),
            "hwKbdAutoShow=false never proactively wakes IME on typing");
        check(!ImePolicyLogic.shouldAutoShowOnHwTyping(
                false, cfgAndroidAutoShow, ImePolicyLogic.BindingState.BOUND_WAYLAND, false),
            "touch-only never triggers hwKbd typing auto-show");

        /* Transient IME dialog focus loss & unfocused platform-IME mutation guard */
        check(ImePolicyLogic.canMutatePlatformIme(true),
            "focused window can mutate platform IME");
        check(!ImePolicyLogic.canMutatePlatformIme(false),
            "unfocused window must never mutate platform IME (prevents killing Fcitx5/Gboard dialogs)");
        check(ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(true, true, true, true),
            "resumed + bound + visible IME dialog preserves Wayland focus");
        check(ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(true, true, false, true),
            "resumed + bound + immActive (e.g. hwKbd IME picker) preserves Wayland focus");
        check(ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(true, true, true, false),
            "resumed + bound + visible IME insets preserves Wayland focus");
        check(!ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(false, true, true, true),
            "paused Activity never preserves Wayland focus");
        check(!ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(true, false, true, true),
            "unbound IME session never preserves Wayland focus");
        check(!ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(true, true, false, false),
            "inactive hidden IME session releases Wayland focus");
        check(ImePolicyLogic.shouldReleaseDeferredGuestFocus(true, false, false),
            "deferred Wayland focus releases once Android deactivates IMM client while unfocused");
        check(!ImePolicyLogic.shouldReleaseDeferredGuestFocus(true, false, true),
            "IME switch (MSG_UNBIND keeps immActive=true) preserves deferred Wayland focus");
        check(!ImePolicyLogic.shouldReleaseDeferredGuestFocus(true, true, false),
            "regained window focus never releases deferred Wayland focus");
        check(!ImePolicyLogic.shouldReleaseDeferredGuestFocus(false, false, false),
            "non-preserved focus does not double-release");

        /* Split-screen / freeform synchronous provisional Wayland rebind on window focus gain */
        check(ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, false, false, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO),
            "resumed touch host with pre-focus-loss editor provisionally rebinds synchronously");
        check(ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, false, true, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO),
            "resumed hwKbd android_ime host with pre-focus-loss editor provisionally rebinds");
        check(ImePolicyLogic.shouldRevokeProvisionalBind(true, false)
            && !ImePolicyLogic.shouldRevokeProvisionalBind(true, true)
            && !ImePolicyLogic.shouldRevokeProvisionalBind(false, false)
            && !ImePolicyLogic.shouldRevokeProvisionalBind(false, true),
            "provisional rebind is revoked only when the client has no enabled text input");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, false, true, cfgDirectAlwaysBtn, ImePolicyLogic.UserOverride.AUTO),
            "hwKbd direct mode does not provisionally rebind");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, false, false, cfgNoTouchAuto, ImePolicyLogic.UserOverride.AUTO),
            "touch autoPopup=false does not provisionally rebind");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, false, false, cfgAndroidPassive, ImePolicyLogic.UserOverride.PIN_DIRECT),
            "PIN_DIRECT override blocks provisional rebind");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                false, true, false, false, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO),
            "paused Activity never provisionally rebinds");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, false, false, false, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO),
            "window without prior editor never provisionally rebinds");
        check(!ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                true, true, true, false, cfgAndroidPassive, ImePolicyLogic.UserOverride.AUTO),
            "already-enabled wlEnabled skips provisional rebind");

        /* Hidden-IME horizontal navigation key opt-in bypass (prevents invisible IME ghost-swallowing Left/Right) */
        check(ImePolicyLogic.shouldBypassHiddenImeForNavKey(true, true, true, false, false),
            "opt-in + API 30+ hidden IME + not composing bypasses nav key to Linux");
        check(!ImePolicyLogic.shouldBypassHiddenImeForNavKey(false, true, true, false, false),
            "opt-in disabled never bypasses nav keys");
        check(!ImePolicyLogic.shouldBypassHiddenImeForNavKey(true, true, true, true, false),
            "visible IME candidate bar keeps nav keys for candidate selection");
        check(!ImePolicyLogic.shouldBypassHiddenImeForNavKey(true, true, true, false, true),
            "active preedit composing keeps nav keys for IME");
        check(!ImePolicyLogic.shouldBypassHiddenImeForNavKey(true, true, false, false, false),
            "API 29 without exact IME visibility does not force nav bypass");
        check(!ImePolicyLogic.shouldBypassHiddenImeForNavKey(true, false, true, false, false),
            "non-nav keys never trigger hidden-IME nav bypass");

        /* 16. Debug overlay RectBox & ImeDebugSnapshot formatting */
        ImePolicyLogic.RectBox curBox = ImePolicyLogic.computeMappedCursorBox(100, 200, 2, 30, 10f, 20f, 1.5f, 1.5f, 2f);
        check(curBox != null && curBox.left == 160f && curBox.top == 320f && curBox.right == 163f && curBox.bottom == 365f,
            "computeMappedCursorBox");
        ImePolicyLogic.RectBox tapBox = ImePolicyLogic.computeTapNearCursorBox(160f, 320f, 3f, 45f, 2f);
        check(tapBox.left == -40f && tapBox.top == 272f && tapBox.right == 160f + 3f + 1920f && tapBox.bottom == 413f,
            "computeTapNearCursorBox narrow caret");
        ImePolicyLogic.ImeDebugSnapshot snap = new ImePolicyLogic.ImeDebugSnapshot(
            7, ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE,
            ImePolicyLogic.ImeLevel.BRIDGE, ImePolicyLogic.ImeLevel.DIRECT,
            ImePolicyLogic.UserOverride.PIN_DIRECT,
            ImePolicyLogic.BindingState.UNBOUND, ImePolicyLogic.SoftUiIntent.HIDE,
            true, cfgAndroidPassive, false, 0, 10, 4, 4, true, true,
            100, 200, 2, 30, r1, curBox, tapBox, 29);
        String hudTxt = snap.formatHudText();
        check(hudTxt.contains("IME WL_ACT #7")
            && hudTxt.contains("LVL:DIRECT(auto=BRIDGE,ovr=PIN_DIRECT)")
            && hudTxt.contains("CUR:(100,200 2x30)")
            && hudTxt.contains("API:29"), "default ImeDebugSnapshot formatHudText");

        /* Modular IME debug HUD bitmasks & helpers */
        check("URI/GO".equals(ImePolicyLogic.formatEditorInfoSummary(0x11, 2)), "EditorInfo URI/GO");
        check("PWD/NONE".equals(ImePolicyLogic.formatEditorInfoSummary(0x81, 1)), "EditorInfo PWD/NONE");
        check("TEXT_NOSUG/ASCII".equals(ImePolicyLogic.formatEditorInfoSummary(0x80001, 0x80000001)),
            "EditorInfo TEXT_NOSUG/ASCII");
        check("ab\\ncd..".equals(ImePolicyLogic.sanitizeDebugPreview("ab\ncdef", 5)), "sanitizeDebugPreview");
        check("CAM".equals(ImePolicyLogic.formatVirtualModMask(
            ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_ALT | ModifierRailLogic.MOD_SUPER)),
            "formatVirtualModMask");

        int dbgFlags = ImePolicyLogic.DBG_FLAG_WIN_FOCUS | ImePolicyLogic.DBG_FLAG_IC_OPEN
            | ImePolicyLogic.DBG_FLAG_IMM_ACTIVE | ImePolicyLogic.DBG_FLAG_MEM_EDITOR
            | ImePolicyLogic.DBG_FLAG_PROVISIONAL | ImePolicyLogic.DBG_FLAG_SENT_PREEDIT
            | ImePolicyLogic.DBG_FLAG_DEF_RESTART;
        ImePolicyLogic.ImeDebugSnapshot fullSnap = new ImePolicyLogic.ImeDebugSnapshot(
            3, ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE,
            ImePolicyLogic.ImeLevel.SHOW, ImePolicyLogic.ImeLevel.SHOW,
            ImePolicyLogic.UserOverride.AUTO,
            ImePolicyLogic.BindingState.BOUND_WAYLAND, ImePolicyLogic.SoftUiIntent.SHOW,
            false, cfgAndroidPassive, true, 3, 12, 6, 6, true, true,
            412, 188, 2, 36, r1, curBox, tapBox, 35,
            dbgFlags, 14, 0, 5, 764, "Fcitx5(zh_CN)", "URI/GO",
            "nih", 2, 1, ModifierRailLogic.MOD_CTRL, "focusGainSync(prov) -> wlEn(ok)");
        String onlyFsm = fullSnap.formatHudText(ImePolicyLogic.DEBUG_IME_MOD_FSM);
        check(onlyFsm.contains("seq=14 ct=0/5") && onlyFsm.contains("[memEd prov]")
            && !onlyFsm.contains("AND:") && !onlyFsm.contains("CUR:") && !onlyFsm.contains("EVT:"),
            "FSM-only debug mask isolates FSM + transition flags");
        String onlyAnd = fullSnap.formatHudText(ImePolicyLogic.DEBUG_IME_MOD_ANDROID);
        check(onlyAnd.contains("AND: Fcitx5(zh_CN) · imeH=764px · EI:URI/GO")
            && onlyAnd.contains("SES: WF=1 VF=0 IC=1 IMM=1 ACC=0 FS=0 ACT=0")
            && !onlyAnd.contains("IME ") && !onlyAnd.contains("CUR:"),
            "Android-only debug mask isolates IME/IMM/EditorInfo");
        String onlyBuf = fullSnap.formatHudText(ImePolicyLogic.DEBUG_IME_MOD_BUFFER);
        check(onlyBuf.contains("PRE:3\"nih\"(S)") && onlyBuf.contains("vMod:C")
            && onlyBuf.contains("sup:2") && onlyBuf.contains("defRst") && onlyBuf.contains("batch:1")
            && !onlyBuf.contains("AND:") && !onlyBuf.contains("EVT:"),
            "Buffer-only debug mask isolates cursor/preedit/vMod/batch");
        String onlyEvt = fullSnap.formatHudText(ImePolicyLogic.DEBUG_IME_MOD_EVENTS);
        check("EVT: focusGainSync(prov) -> wlEn(ok)".equals(onlyEvt),
            "Events-only debug mask isolates event trail");
        check("".equals(fullSnap.formatHudText(0)), "zero debug mask yields empty string");
        check(ImePolicyLogic.normalizeDebugImeApiSim(0) == 0
            && ImePolicyLogic.normalizeDebugImeApiSim(29) == 29
            && ImePolicyLogic.normalizeDebugImeApiSim(30) == 30
            && ImePolicyLogic.normalizeDebugImeApiSim(32) == 32
            && ImePolicyLogic.normalizeDebugImeApiSim(31) == 0
            && ImePolicyLogic.normalizeDebugImeApiSim(-1) == 0,
            "normalizeDebugImeApiSim");
        check(snap.formatOverlayBadge().contains("WL_ACT")
            && snap.formatOverlayBadge().contains("LVL:DIRECT")
            && snap.formatOverlayBadge().contains("PIN_DIRECT"),
            "ImeDebugSnapshot formatOverlayBadge");

        System.out.println("ImePolicyLogicTest: " + passed + " checks passed");
    }
}
