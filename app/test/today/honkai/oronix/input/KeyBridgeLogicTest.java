package today.honkai.oronix.input;

import today.honkai.oronix.input.KeyBridgeLogic.InterceptorState;
import today.honkai.oronix.input.KeyBridgeLogic.ModWatermark;
import today.honkai.oronix.input.KeyBridgeLogic.WindowGate;
import today.honkai.oronix.input.KeybindingLogic.Action;
import today.honkai.oronix.input.KeybindingLogic.Config;
import today.honkai.oronix.input.KeybindingLogic.KeyChord;
import today.honkai.oronix.input.KeybindingLogic.RuntimeState;

public final class KeyBridgeLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final int[] ALL_27_PERMANENT_SYSTEM_KEYS = {
        KeyBridgeLogic.KEYCODE_HOME,
        KeyBridgeLogic.KEYCODE_BACK,
        KeyBridgeLogic.KEYCODE_CALL,
        KeyBridgeLogic.KEYCODE_ENDCALL,
        KeyBridgeLogic.KEYCODE_VOLUME_UP,
        KeyBridgeLogic.KEYCODE_VOLUME_DOWN,
        KeyBridgeLogic.KEYCODE_POWER,
        KeyBridgeLogic.KEYCODE_CAMERA,
        KeyBridgeLogic.KEYCODE_HEADSETHOOK,
        KeyBridgeLogic.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyBridgeLogic.KEYCODE_MEDIA_STOP,
        KeyBridgeLogic.KEYCODE_MEDIA_NEXT,
        KeyBridgeLogic.KEYCODE_MEDIA_PREVIOUS,
        KeyBridgeLogic.KEYCODE_MEDIA_REWIND,
        KeyBridgeLogic.KEYCODE_MEDIA_FAST_FORWARD,
        KeyBridgeLogic.KEYCODE_MUTE,
        KeyBridgeLogic.KEYCODE_MEDIA_PLAY,
        KeyBridgeLogic.KEYCODE_MEDIA_PAUSE,
        KeyBridgeLogic.KEYCODE_VOLUME_MUTE,
        KeyBridgeLogic.KEYCODE_APP_SWITCH,
        KeyBridgeLogic.KEYCODE_ASSIST,
        KeyBridgeLogic.KEYCODE_BRIGHTNESS_DOWN,
        KeyBridgeLogic.KEYCODE_BRIGHTNESS_UP,
        KeyBridgeLogic.KEYCODE_SLEEP,
        KeyBridgeLogic.KEYCODE_WAKEUP,
        KeyBridgeLogic.KEYCODE_VOICE_ASSIST,
        KeyBridgeLogic.KEYCODE_ALL_APPS
    };

    private static final int KEYCODE_A = 29;
    private static final int KEYCODE_C = 31;
    private static final int KEYCODE_G = 35;
    private static final int KEYCODE_U = 49;
    private static final int KEYCODE_ENTER = 66;
    private static final int KEYCODE_ALT_LEFT = 57;
    private static final int KEYCODE_CTRL_LEFT = KeyBridgeLogic.KEYCODE_CTRL_LEFT;

    private static void testScopesAndSettingsParser() {
        check(KeyBridgeLogic.DEFAULT_SCOPE.equals("shortcuts"), "default scope is shortcuts");
        check(KeyBridgeLogic.normalizeScope(null).equals("shortcuts"), "null scope -> shortcuts");
        check(KeyBridgeLogic.normalizeScope("").equals("shortcuts"), "empty scope -> shortcuts");
        check(KeyBridgeLogic.normalizeScope("unknown").equals("shortcuts"), "unknown scope -> shortcuts");
        check(KeyBridgeLogic.normalizeScope(" OFF ").equals("off"), "normalize OFF");
        check(KeyBridgeLogic.normalizeScope("Shortcuts").equals("shortcuts"), "normalize Shortcuts");
        check(KeyBridgeLogic.normalizeScope("extended").equals("extended"), "normalize extended");
        check(KeyBridgeLogic.normalizeScope("ALL").equals("all"), "normalize ALL");

        check(KeyBridgeLogic.scopeToId("off") == KeyBridgeLogic.SCOPE_OFF, "scopeToId off");
        check(KeyBridgeLogic.scopeToId("shortcuts") == KeyBridgeLogic.SCOPE_SHORTCUTS, "scopeToId shortcuts");
        check(KeyBridgeLogic.scopeToId("extended") == KeyBridgeLogic.SCOPE_EXTENDED, "scopeToId extended");
        check(KeyBridgeLogic.scopeToId("all") == KeyBridgeLogic.SCOPE_ALL, "scopeToId all");
        check(KeyBridgeLogic.scopeToId("bogus") == KeyBridgeLogic.SCOPE_SHORTCUTS, "scopeToId bogus -> shortcuts");

        check(KeyBridgeLogic.scopeFromId(KeyBridgeLogic.SCOPE_OFF).equals("off"), "scopeFromId 0");
        check(KeyBridgeLogic.scopeFromId(KeyBridgeLogic.SCOPE_SHORTCUTS).equals("shortcuts"), "scopeFromId 1");
        check(KeyBridgeLogic.scopeFromId(KeyBridgeLogic.SCOPE_EXTENDED).equals("extended"), "scopeFromId 2");
        check(KeyBridgeLogic.scopeFromId(KeyBridgeLogic.SCOPE_ALL).equals("all"), "scopeFromId 3");
        check(KeyBridgeLogic.scopeFromId(99).equals("shortcuts"), "scopeFromId invalid -> shortcuts");

        String pkg = KeyBridgeLogic.COMPANION_PACKAGE;
        String cls = KeyBridgeLogic.COMPANION_A11Y_SERVICE_CLASS;
        check(!KeyBridgeLogic.isServiceEnabledInSettingsString(null, pkg, cls), "null enabled string");
        check(!KeyBridgeLogic.isServiceEnabledInSettingsString("", pkg, cls), "empty enabled string");
        check(KeyBridgeLogic.isServiceEnabledInSettingsString(pkg + "/" + cls, pkg, cls),
            "full component name matches");
        check(KeyBridgeLogic.isServiceEnabledInSettingsString(
            "com.other/com.other.Svc:" + pkg + "/.KeyBridgeAccessibilityService:com.foo/.Bar", pkg, cls),
            "short component name matches inside colon-separated list");
        check(KeyBridgeLogic.isServiceEnabledInSettingsString(
            "com.other/.A : " + pkg + "/" + cls + " ", pkg, cls),
            "trimmed full component name matches");
        check(!KeyBridgeLogic.isServiceEnabledInSettingsString(
            pkg + ".evil/.KeyBridgeAccessibilityService", pkg, cls),
            "prefix-spoofed package does not match");
        check(!KeyBridgeLogic.isServiceEnabledInSettingsString(
            pkg + "/.OtherService", pkg, cls),
            "wrong service class does not match");
    }

    private static void testPermanentSystemKeysAndExcludedSources() {
        check(ALL_27_PERMANENT_SYSTEM_KEYS.length == 27, "exactly 27 permanent system keys");

        InterceptorState st = new InterceptorState();
        InterceptorState.Decision dec = new InterceptorState.Decision();
        for (int kc : ALL_27_PERMANENT_SYSTEM_KEYS) {
            check(KeyBridgeLogic.isPermanentSystemKey(kc), "permanent system key " + kc);
            check(!KeyBridgeLogic.shouldInterceptDown(KeyBridgeLogic.SCOPE_ALL, kc, 0, null, 0),
                "SCOPE_ALL never intercepts system key " + kc);
            check(!KeyBridgeLogic.shouldInterceptDown(
                KeyBridgeLogic.SCOPE_ALL, kc, KeyBridgeLogic.META_META_ON | KeyBridgeLogic.META_ALT_ON, null, 0),
                "SCOPE_ALL+META+ALT never intercepts system key " + kc);
            check(!KeyBridgeLogic.shouldInterceptDown(KeyBridgeLogic.SCOPE_EXTENDED, kc, 0, null, 0),
                "SCOPE_EXTENDED/RECORDER never intercepts system key " + kc);
            check(KeyBridgeLogic.packRule(kc, KeyBridgeLogic.RULE_MOD_CTRL, false) == 0,
                "packRule rejects permanent system key " + kc);

            st.onKey(true, KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.ACTION_DOWN,
                5, kc, 0, KeyBridgeLogic.META_META_ON, 0, 0x101, 100L, null, 0, dec);
            check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH,
                "InterceptorState passes through permanent system key " + kc);
        }
        check(st.trackedCount() == 0, "no permanent system key tracked");

        /* Excluded device/source checks */
        check(KeyBridgeLogic.isExcludedSourceOrDevice(0, 5, 0x101), "keyCode 0 excluded");
        check(KeyBridgeLogic.isExcludedSourceOrDevice(-5, 5, 0x101), "negative keyCode excluded");
        check(KeyBridgeLogic.isExcludedSourceOrDevice(KEYCODE_A, KeyBridgeLogic.VIRTUAL_KEYBOARD_DEVICE_ID, 0x101),
            "VIRTUAL_KEYBOARD (-1) excluded");
        check(KeyBridgeLogic.isExcludedSourceOrDevice(KEYCODE_A, 5, KeyBridgeLogic.SOURCE_GAMEPAD),
            "SOURCE_GAMEPAD excluded");
        check(KeyBridgeLogic.isExcludedSourceOrDevice(KEYCODE_A, 5, KeyBridgeLogic.SOURCE_JOYSTICK),
            "SOURCE_JOYSTICK excluded");
        check(KeyBridgeLogic.isExcludedSourceOrDevice(
            KEYCODE_A, 5, KeyBridgeLogic.SOURCE_GAMEPAD | 0x101),
            "combined keyboard+gamepad source excluded");
        check(!KeyBridgeLogic.isExcludedSourceOrDevice(KEYCODE_A, 5, 0x101),
            "physical keyboard device allowed");

        st.onKey(true, KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.ACTION_DOWN,
            KeyBridgeLogic.VIRTUAL_KEYBOARD_DEVICE_ID, KeyBridgeLogic.KEYCODE_META_LEFT,
            125, 0, 0, 0x101, 100L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH, "virtual keyboard never intercepted");

        st.onKey(true, KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.ACTION_DOWN,
            7, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0,
            KeyBridgeLogic.SOURCE_GAMEPAD, 100L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH, "gamepad source never intercepted");
    }

    private static void testEffectiveScopeAndInterceptionRules() {
        int active = KeyBridgeLogic.HOST_FLAG_ACTIVE;
        int mw = KeyBridgeLogic.HOST_FLAG_MULTI_WINDOW;
        int startMenu = KeyBridgeLogic.HOST_FLAG_START_MENU_OPEN;

        /* Inactive or OFF */
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.HOST_ROLE_WAYLAND, active, true) == KeyBridgeLogic.SCOPE_OFF,
            "requested OFF -> OFF");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_NONE, active, true) == KeyBridgeLogic.SCOPE_OFF,
            "HOST_ROLE_NONE -> OFF");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_WAYLAND, 0, true) == KeyBridgeLogic.SCOPE_OFF,
            "inactive host -> OFF");

        /* ALL requires fullscreen AND non-multi-window */
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_WAYLAND, active, true) == KeyBridgeLogic.SCOPE_ALL,
            "ALL allowed when fullscreen & non-multi-window");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_WAYLAND, active, false) == KeyBridgeLogic.SCOPE_SHORTCUTS,
            "ALL downgrades to SHORTCUTS when not confirmed fullscreen");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_WAYLAND, active | mw, true) == KeyBridgeLogic.SCOPE_SHORTCUTS,
            "ALL downgrades to SHORTCUTS in multi-window");

        /* EXTENDED stays EXTENDED in multi-window */
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.HOST_ROLE_WAYLAND, active | mw, false)
            == KeyBridgeLogic.SCOPE_EXTENDED,
            "EXTENDED stays EXTENDED in multi-window");

        /* Start Menu caps scope to SHORTCUTS so typing/Esc/Enter hit EditText */
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_TOUCHPAD, active | startMenu, true)
            == KeyBridgeLogic.SCOPE_SHORTCUTS,
            "Start Menu caps ALL to SHORTCUTS");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.HOST_ROLE_TOUCHPAD, active | startMenu, true)
            == KeyBridgeLogic.SCOPE_SHORTCUTS,
            "Start Menu caps EXTENDED to SHORTCUTS");

        /* Recorder uses EXTENDED whenever requested != OFF */
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.HOST_ROLE_RECORDER, active, false)
            == KeyBridgeLogic.SCOPE_EXTENDED,
            "RECORDER upgrades SHORTCUTS to EXTENDED");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.HOST_ROLE_RECORDER, active | mw, false)
            == KeyBridgeLogic.SCOPE_EXTENDED,
            "RECORDER caps ALL to EXTENDED");
        check(KeyBridgeLogic.resolveEffectiveScope(
            KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.HOST_ROLE_RECORDER, active, true)
            == KeyBridgeLogic.SCOPE_OFF,
            "RECORDER respects OFF");

        /* SCOPE_SHORTCUTS rules */
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_META_LEFT, 0, null, 0),
            "SHORTCUTS intercepts META_LEFT");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_META_RIGHT, 0, null, 0),
            "SHORTCUTS intercepts META_RIGHT");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_A, KeyBridgeLogic.META_META_ON, null, 0),
            "SHORTCUTS intercepts Super+A");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_TAB, KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Alt+Tab");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_F4, KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Alt+F4");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_SPACE, KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Alt+Space");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_ESCAPE, KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Alt+Esc");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_GRAVE, KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Alt+`");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_ESCAPE, KeyBridgeLogic.META_CTRL_ON, null, 0),
            "SHORTCUTS intercepts Ctrl+Esc");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_FORWARD_DEL,
            KeyBridgeLogic.META_CTRL_ON | KeyBridgeLogic.META_ALT_ON, null, 0),
            "SHORTCUTS intercepts Ctrl+Alt+Del");

        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_ESCAPE, 0, null, 0),
            "SHORTCUTS does NOT intercept bare Esc (safe for Start Menu)");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_SPACE, KeyBridgeLogic.META_CTRL_ON, null, 0),
            "SHORTCUTS does NOT intercept Ctrl+Space");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.KEYCODE_F1, 0, null, 0),
            "SHORTCUTS does NOT intercept F1");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_A, 0, null, 0),
            "SHORTCUTS does NOT intercept plain A");

        /* SCOPE_EXTENDED additions */
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_ESCAPE, 0, null, 0),
            "EXTENDED intercepts bare Esc");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_SPACE, KeyBridgeLogic.META_CTRL_ON, null, 0),
            "EXTENDED intercepts Ctrl+Space");
        for (int f = KeyBridgeLogic.KEYCODE_F1; f <= KeyBridgeLogic.KEYCODE_F12; f++) {
            check(KeyBridgeLogic.shouldInterceptDown(KeyBridgeLogic.SCOPE_EXTENDED, f, 0, null, 0),
                "EXTENDED intercepts F-key " + f);
        }
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_CAPS_LOCK, 0, null, 0),
            "EXTENDED intercepts CapsLock");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_MENU, 0, null, 0),
            "EXTENDED intercepts Menu");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_SYSRQ, 0, null, 0),
            "EXTENDED intercepts SysRq");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_BREAK, 0, null, 0),
            "EXTENDED intercepts Break/Pause");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_SCROLL_LOCK, 0, null, 0),
            "EXTENDED intercepts ScrollLock");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KeyBridgeLogic.KEYCODE_SEARCH, 0, null, 0),
            "EXTENDED intercepts Search");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KEYCODE_ENTER, KeyBridgeLogic.META_ALT_ON, null, 0),
            "EXTENDED intercepts Alt+Enter");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KEYCODE_A, 0, null, 0),
            "EXTENDED does NOT intercept plain A");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_EXTENDED, KEYCODE_C, KeyBridgeLogic.META_CTRL_ON, null, 0),
            "EXTENDED does NOT intercept Ctrl+C");

        /* SCOPE_ALL intercepts plain keys */
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_ALL, KEYCODE_A, 0, null, 0),
            "ALL intercepts plain A");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_ALL, KEYCODE_C, KeyBridgeLogic.META_CTRL_ON, null, 0),
            "ALL intercepts Ctrl+C");
    }

    private static void testPackCustomRulesAndMatching() {
        check(KeyBridgeLogic.evdevToAndroidKeyCode(KeybindingLogic.EVDEV_G) == KEYCODE_G, "evdev G -> KEYCODE_G");
        check(KeyBridgeLogic.evdevToAndroidKeyCode(KeybindingLogic.EVDEV_TAB) == KeyBridgeLogic.KEYCODE_TAB, "evdev Tab");
        check(KeyBridgeLogic.evdevToAndroidKeyCode(KeybindingLogic.EVDEV_SPACE) == KeyBridgeLogic.KEYCODE_SPACE, "evdev Space");
        check(KeyBridgeLogic.evdevToAndroidKeyCode(KeybindingLogic.EVDEV_ESC) == KeyBridgeLogic.KEYCODE_ESCAPE, "evdev Esc");
        check(KeyBridgeLogic.evdevToAndroidKeyCode(999) == 0, "unknown evdev -> 0");

        int[] defaultRules = KeyBridgeLogic.packCustomRules(Config.DEFAULT);
        check(defaultRules.length == 3, "default config packs all 3 host actions");

        /* Default UNLOCK_POINTER is Ctrl+Alt+G -> must match in SCOPE_SHORTCUTS */
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_G,
            KeyBridgeLogic.META_CTRL_ON | KeyBridgeLogic.META_ALT_ON, defaultRules, defaultRules.length),
            "custom rule matches Ctrl+Alt+G in SHORTCUTS");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_G,
            KeyBridgeLogic.META_CTRL_ON | KeyBridgeLogic.META_ALT_ON | KeyBridgeLogic.META_SHIFT_ON,
            defaultRules, defaultRules.length),
            "UNLOCK_POINTER does not match extra Shift");

        /* Custom EXT_CYCLE_WINDOW = Ctrl+U with Shift-reverse enabled */
        Config custom = Config.DEFAULT
            .withAction(Action.UNLOCK_POINTER, KeyChord.DISABLED)
            .withAction(Action.EXT_CYCLE_WINDOW, KeyChord.of(KeybindingLogic.MOD_CTRL, 22 /* U */));
        int[] customRules = KeyBridgeLogic.packCustomRules(custom);
        check(customRules.length == 2, "disabled action skipped when packing custom rules");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_U, KeyBridgeLogic.META_CTRL_ON, customRules, customRules.length),
            "custom Ctrl+U matches in SHORTCUTS");
        check(KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_U,
            KeyBridgeLogic.META_CTRL_ON | KeyBridgeLogic.META_SHIFT_ON, customRules, customRules.length),
            "custom Ctrl+Shift+U matches via Shift-reverse");
        check(!KeyBridgeLogic.shouldInterceptDown(
            KeyBridgeLogic.SCOPE_SHORTCUTS, KEYCODE_G,
            KeyBridgeLogic.META_CTRL_ON | KeyBridgeLogic.META_ALT_ON, customRules, customRules.length),
            "disabled Ctrl+Alt+G no longer intercepted in SHORTCUTS");
    }

    private static void testWindowGateTransitions() {
        WindowGate gate = new WindowGate();
        String imePkg = "com.google.android.inputmethod.latin";

        check(gate.getState() == WindowGate.GateState.UNKNOWN, "initial UNKNOWN");
        check(!gate.isConfirmedOronix() && !gate.isConfirmedFullScreen(), "initial closed");

        /* IME overlay while UNKNOWN must NEVER promote to Oronix */
        check(!gate.onWindowStateChanged(imePkg, "SoftInputWindow", false, 10, imePkg),
            "IME overlay in UNKNOWN does not report gate-closed transition");
        check(gate.getState() == WindowGate.GateState.UNKNOWN, "IME overlay never promotes UNKNOWN");

        /* Volume OSD while UNKNOWN must NEVER promote */
        check(!gate.onWindowStateChanged("com.android.systemui", "VolumeDialogImpl", false, 11, imePkg),
            "Volume OSD in UNKNOWN preserves UNKNOWN");
        check(gate.getState() == WindowGate.GateState.UNKNOWN, "Volume OSD never promotes UNKNOWN");

        /* Oronix fullscreen enters CONFIRMED_ORONIX (even with windowId == -1) */
        check(!gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, -1, imePkg),
            "entering Oronix does not close gate");
        check(gate.isConfirmedOronix() && gate.isConfirmedFullScreen(), "Oronix fullscreen confirmed");

        /* IME non-fullscreen overlay preserves CONFIRMED_ORONIX & fullscreen */
        check(!gate.onWindowStateChanged(imePkg, "SoftInputWindow", false, 20, imePkg),
            "IME non-fullscreen preserves Oronix");
        check(gate.isConfirmedOronix() && gate.isConfirmedFullScreen(), "still Oronix fullscreen after IME overlay");

        /* Volume OSD from systemui or android preserves CONFIRMED_ORONIX */
        check(!gate.onWindowStateChanged("com.android.systemui", "com.android.systemui.volume.VolumeDialog", false, 21, imePkg),
            "SystemUI volume OSD preserves Oronix");
        check(!gate.onWindowStateChanged("android", "VolumePanel", false, 22, imePkg),
            "android volume OSD preserves Oronix");
        check(gate.isConfirmedOronix() && gate.isConfirmedFullScreen(), "still Oronix fullscreen after Volume OSD");

        /* Oronix non-fullscreen (split-screen/dialog) stays CONFIRMED_ORONIX with fullscreen=false */
        check(!gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "KeyRecorderDialog", false, 23, imePkg),
            "Oronix non-fullscreen stays confirmed");
        check(gate.isConfirmedOronix() && !gate.isConfirmedFullScreen(), "Oronix confirmed non-fullscreen");

        /* Back to fullscreen, then SystemUI notification shade closes gate */
        gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, 24, imePkg);
        check(gate.onWindowStateChanged("com.android.systemui", "NotificationShade", false, 25, imePkg),
            "SystemUI notification shade closes gate and triggers flush");
        check(gate.getState() == WindowGate.GateState.CONFIRMED_OTHER && !gate.isConfirmedFullScreen(),
            "gate is CONFIRMED_OTHER after shade");

        /* IME overlay while CONFIRMED_OTHER must NEVER promote to Oronix */
        check(!gate.onWindowStateChanged(imePkg, "SoftInputWindow", false, 26, imePkg),
            "IME overlay in OTHER does not trigger close");
        check(gate.getState() == WindowGate.GateState.CONFIRMED_OTHER, "IME overlay never promotes OTHER");

        /* Fullscreen IME settings closes gate from Oronix */
        gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, 27, imePkg);
        check(gate.onWindowStateChanged(imePkg, "ImeSettingsActivity", true, 28, imePkg),
            "fullscreen IME settings closes gate");
        check(gate.getState() == WindowGate.GateState.CONFIRMED_OTHER, "CONFIRMED_OTHER after fullscreen IME");

        /* Other app & null pkg close gate */
        gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, 29, imePkg);
        check(gate.onWindowStateChanged("com.android.settings", "Settings", true, 30, imePkg),
            "switching to other app closes gate");
        check(!gate.onWindowStateChanged(null, null, false, -1, imePkg),
            "null pkg while already OTHER does not double-report close transition");

        gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, 31, imePkg);
        check(gate.onWindowStateChanged("", "", false, -1, imePkg), "empty pkg closes gate from Oronix");

        /* reset() returns to UNKNOWN */
        gate.onWindowStateChanged(KeyBridgeLogic.MAIN_PACKAGE, "WaylandActivity", true, 32, imePkg);
        gate.reset();
        check(gate.getState() == WindowGate.GateState.UNKNOWN && !gate.isConfirmedOronix(), "reset -> UNKNOWN");
    }

    private static void testInterceptorStateAntiStuckKeys() {
        InterceptorState st = new InterceptorState();
        InterceptorState.Decision dec = new InterceptorState.Decision();
        InterceptorState.TrackedKey[] flush = new InterceptorState.TrackedKey[InterceptorState.MAX_TRACKED_KEYS];

        /* 1. Normal DOWN -> repeat -> UP */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 100L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && !dec.hasSyntheticRelease,
            "Alt+Tab DOWN consumed & forwarded");
        check(st.trackedCount() == 1, "trackedCount == 1");

        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 1, 0x101, 100L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && !dec.hasSyntheticRelease,
            "Alt+Tab repeat consumed & forwarded");

        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_UP,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 100L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && !dec.hasSyntheticRelease,
            "Alt+Tab UP consumed & forwarded");
        check(st.trackedCount() == 0, "trackedCount == 0 after UP");

        /* 2. Modifier released BEFORE main key (Alt DOWN/UP passthrough, Tab UP arrives with metaState=0) */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KEYCODE_ALT_LEFT, 56, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 200L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH, "Alt DOWN passes through in SHORTCUTS");
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 210L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD, "Tab DOWN intercepted");
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_UP,
            4, KEYCODE_ALT_LEFT, 56, 0, 0, 0x101, 200L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH, "Alt UP passes through");
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_UP,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, 0, 0, 0x101, 210L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD,
            "Tab UP still consumed & forwarded after Alt already released");
        check(st.trackedCount() == 0, "trackedCount == 0 after Tab UP");

        /* 3. Gate closed mid-chord -> synthetic release -> subsequent physical UP absorbed as CONSUME_ONLY */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_META_LEFT, 125, KeyBridgeLogic.META_META_ON, 0, 0x101, 300L, null, 0, dec);
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_SPACE, 57, KeyBridgeLogic.META_META_ON, 0, 0x101, 310L, null, 0, dec);
        check(st.trackedCount() == 2, "2 keys tracked mid-chord");

        int flushed = st.drainUnreleasedForGateClose(flush);
        check(flushed == 2, "drainUnreleasedForGateClose emits 2 synthetic releases");
        check(flush[0].keyCode == KeyBridgeLogic.KEYCODE_META_LEFT && flush[1].keyCode == KeyBridgeLogic.KEYCODE_SPACE,
            "flushed keys match tracked order");
        check(st.trackedCount() == 2, "slots retained after gate-close drain");
        check(st.drainUnreleasedForGateClose(flush) == 0, "second drain emits 0");

        /* Trailing repeat while gate closed -> CONSUME_ONLY */
        st.onKey(false, KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_SPACE, 57, KeyBridgeLogic.META_META_ON, 1, 0x101, 310L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_ONLY, "trailing repeat after drain -> CONSUME_ONLY");

        /* Physical UPs after gate close -> CONSUME_ONLY (absorbed, never leaked to Android) */
        st.onKey(false, KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.ACTION_UP,
            4, KeyBridgeLogic.KEYCODE_SPACE, 57, KeyBridgeLogic.META_META_ON, 0, 0x101, 310L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_ONLY, "Space UP after drain -> CONSUME_ONLY");
        st.onKey(false, KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.ACTION_UP,
            4, KeyBridgeLogic.KEYCODE_META_LEFT, 125, 0, 0, 0x101, 300L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_ONLY, "Meta UP after drain -> CONSUME_ONLY");
        check(st.trackedCount() == 0, "all drained slots cleared after physical UPs");

        /* 4. Lost UP recovery: fresh DOWN (repeat=0) emits synthetic release for old press */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 400L, null, 0, dec);
        check(st.trackedCount() == 1, "tracked Tab");
        /* Fresh Tab DOWN WITHOUT Alt (not intercepted in SHORTCUTS) -> synthetic release + PASS_THROUGH */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, 0, 0, 0x101, 450L, null, 0, dec);
        check(dec.hasSyntheticRelease && dec.synKeyCode == KeyBridgeLogic.KEYCODE_TAB && dec.synDownTime == 400L,
            "lost UP emits synthetic release for stale Tab press");
        check(dec.disposition == InterceptorState.RESULT_PASS_THROUGH,
            "fresh bare Tab passes through in SHORTCUTS");
        check(st.trackedCount() == 0, "stale Tab removed on lost UP");

        /* Lost UP when fresh DOWN IS also intercepted */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 500L, null, 0, dec);
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            4, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 550L, null, 0, dec);
        check(dec.hasSyntheticRelease && dec.synDownTime == 500L, "lost UP synthetic release before re-track");
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && st.trackedCount() == 1,
            "re-tracks fresh Alt+Tab DOWN");
        st.resetAll();

        /* 5. Multi-device (deviceId, keyCode) isolation */
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            1, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 600L, null, 0, dec);
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_DOWN,
            2, KeyBridgeLogic.KEYCODE_TAB, 15, KeyBridgeLogic.META_ALT_ON, 0, 0x101, 610L, null, 0, dec);
        check(st.trackedCount() == 2, "two devices pressing same key tracked separately");
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_UP,
            2, KeyBridgeLogic.KEYCODE_TAB, 15, 0, 0, 0x101, 610L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && st.trackedCount() == 1,
            "device 2 UP leaves device 1 tracked");
        st.onKey(true, KeyBridgeLogic.SCOPE_SHORTCUTS, KeyBridgeLogic.ACTION_UP,
            1, KeyBridgeLogic.KEYCODE_TAB, 15, 0, 0, 0x101, 600L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && st.trackedCount() == 0,
            "device 1 UP finishes cleanly");

        /* 6. 32-slot overflow eviction */
        for (int i = 0; i < InterceptorState.MAX_TRACKED_KEYS; i++) {
            int kc = 29 + i; /* KEYCODE_A .. (all non-system keys 29..60) */
            st.onKey(true, KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.ACTION_DOWN,
                9, kc, i + 1, 0, 0, 0x101, 700L + i, null, 0, dec);
            check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD && !dec.hasSyntheticRelease,
                "fill slot " + i);
        }
        check(st.trackedCount() == InterceptorState.MAX_TRACKED_KEYS, "32 slots full");

        /* 33rd key evicts oldest slot (keyCode 29) with synthetic release */
        st.onKey(true, KeyBridgeLogic.SCOPE_ALL, KeyBridgeLogic.ACTION_DOWN,
            9, KeyBridgeLogic.KEYCODE_TAB, 15, 0, 0, 0x101, 800L, null, 0, dec);
        check(dec.disposition == InterceptorState.RESULT_CONSUME_AND_FORWARD, "33rd key intercepted");
        check(dec.hasSyntheticRelease && dec.synKeyCode == 29 && dec.synDeviceId == 9 && dec.synDownTime == 700L,
            "33rd key evicts oldest slot 0 with synthetic release");
        check(st.trackedCount() == InterceptorState.MAX_TRACKED_KEYS, "trackedCount stays capped at 32");

        /* resetAll clears everything */
        st.resetAll();
        check(st.trackedCount() == 0, "resetAll clears tracked slots");
    }

    private static void testModWatermarkReordering() {
        ModWatermark wm = new ModWatermark();
        ModWatermark.ModResolution res = new ModWatermark.ModResolution();

        /* 1. Stale Tab UP (t=80, ALT) arriving AFTER Alt UP (t=81, 0) cannot resurrect MOD_ALT */
        wm.resolve(10L, KeybindingLogic.EVDEV_ALT_L, true, KeybindingLogic.RAW_ALT_L, 0, false, res);
        check(res.evalRawSideMods == KeybindingLogic.RAW_ALT_L && !res.needsPostModSync, "Alt DOWN t=10");

        wm.resolve(20L, KeybindingLogic.EVDEV_TAB, true, KeybindingLogic.RAW_ALT_L, 0, false, res);
        check(res.evalRawSideMods == KeybindingLogic.RAW_ALT_L && !res.needsPostModSync, "Tab DOWN t=20");

        wm.resolve(81L, KeybindingLogic.EVDEV_ALT_L, false, 0, 0, false, res);
        check(res.evalRawSideMods == 0 && !res.needsPostModSync, "Alt UP t=81 advances watermark to 0");

        wm.resolve(80L, KeybindingLogic.EVDEV_TAB, false, KeybindingLogic.RAW_ALT_L, 0, false, res);
        check(res.evalRawSideMods == 0 && !res.needsPostModSync,
            "stale Tab UP t=80 uses watermark=0 and cannot resurrect MOD_ALT");

        /* 2. Reordered Tab DOWN (t=50, ALT) arriving AFTER Alt UP (t=51, 0) requests follow-up sync */
        wm.reset();
        wm.resolve(10L, KeybindingLogic.EVDEV_ALT_L, true, KeybindingLogic.RAW_ALT_L, 0, false, res);
        wm.resolve(51L, KeybindingLogic.EVDEV_ALT_L, false, 0, 0, false, res);
        wm.resolve(50L, KeybindingLogic.EVDEV_TAB, true, KeybindingLogic.RAW_ALT_L, 0, false, res);
        check(res.evalRawSideMods == KeybindingLogic.RAW_ALT_L,
            "reordered Tab DOWN evaluates with its own ALT mod so Alt+Tab still works");
        check(res.needsPostModSync && res.syncRawSideMods == 0 && res.syncRawLockMods == 0,
            "reordered Tab DOWN requests follow-up modifier sync back to 0");

        /* Verify RuntimeState helper computes synced effective modifiers accurately */
        RuntimeState rt = new RuntimeState();
        check(rt.computeCurrentEffectiveDepressed(Config.DEFAULT, res.syncRawSideMods) == 0,
            "computeCurrentEffectiveDepressed returns 0 for synced mods");
        check(rt.computeCurrentEffectiveLocked(Config.DEFAULT, KeybindingLogic.LOCK_CAPS)
            == KeybindingLogic.LOCK_CAPS,
            "computeCurrentEffectiveLocked preserves CapsLock when unremapped");
        Config capsToCtrl = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CTRL_L);
        check(rt.computeCurrentEffectiveLocked(capsToCtrl, KeybindingLogic.LOCK_CAPS) == 0,
            "computeCurrentEffectiveLocked strips CapsLock when remapped");

        /* 3. syntheticRelease strips released modifier key's own side-mod bit */
        wm.reset();
        int ctrlAndSuper = KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_SUPER_L;
        wm.resolve(100L, KeybindingLogic.EVDEV_META_L, true, ctrlAndSuper, 0, false, res);
        wm.resolve(110L, KeybindingLogic.EVDEV_META_L, false, ctrlAndSuper, 0, true, res);
        check(res.evalRawSideMods == KeybindingLogic.RAW_CTRL_L && !res.needsPostModSync,
            "syntheticRelease strips RAW_SUPER_L while keeping RAW_CTRL_L");
        check(wm.getLastRawSideMods() == KeybindingLogic.RAW_CTRL_L,
            "watermark state also strips RAW_SUPER_L");

        /* Stale-timestamp syntheticRelease also strips modifier from watermark */
        wm.resolve(105L, KeybindingLogic.EVDEV_CTRL_L, false, ctrlAndSuper, 0, true, res);
        check(res.evalRawSideMods == 0 && wm.getLastRawSideMods() == 0,
            "older-timestamp syntheticRelease strips RAW_CTRL_L from watermark");
    }

    public static void main(String[] args) {
        testScopesAndSettingsParser();
        testPermanentSystemKeysAndExcludedSources();
        testEffectiveScopeAndInterceptionRules();
        testPackCustomRulesAndMatching();
        testWindowGateTransitions();
        testInterceptorStateAntiStuckKeys();
        testModWatermarkReordering();
        System.out.println("KeyBridgeLogicTest: " + passed + " checks passed");
    }
}
