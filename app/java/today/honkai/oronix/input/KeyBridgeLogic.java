package today.honkai.oronix.input;

import java.util.Locale;

/**
 * Pure-JVM policy, dual-foreground window gate, anti-stuck-key interceptor state machine,
 * and cross-channel modifier watermark shared between the main Oronix APK and the standalone
 * zero-network KeyBridge companion APK. Zero android.* dependencies.
 */
public final class KeyBridgeLogic {
    public static final int PROTOCOL_VERSION = 1;

    public static final String COMPANION_PACKAGE = "today.honkai.oronix.keybridge";
    public static final String MAIN_PACKAGE = "today.honkai.oronix";
    public static final String COMPANION_A11Y_SERVICE_CLASS =
        "today.honkai.oronix.keybridge.KeyBridgeAccessibilityService";
    public static final String COMPANION_IPC_SERVICE_CLASS =
        "today.honkai.oronix.keybridge.KeyBridgeIpcService";
    public static final String COMPANION_SETUP_ACTIVITY_CLASS =
        "today.honkai.oronix.keybridge.KeyBridgeSetupActivity";

    /* Interception scopes. */
    public static final int SCOPE_OFF = 0;
    public static final int SCOPE_SHORTCUTS = 1;
    public static final int SCOPE_EXTENDED = 2;
    public static final int SCOPE_ALL = 3;

    public static final String SCOPE_KEY_OFF = "off";
    public static final String SCOPE_KEY_SHORTCUTS = "shortcuts";
    public static final String SCOPE_KEY_EXTENDED = "extended";
    public static final String SCOPE_KEY_ALL = "all";
    public static final String DEFAULT_SCOPE = SCOPE_KEY_SHORTCUTS;

    /* Host roles. */
    public static final int HOST_ROLE_NONE = 0;
    public static final int HOST_ROLE_WAYLAND = 1;
    public static final int HOST_ROLE_TOUCHPAD = 2;
    public static final int HOST_ROLE_RECORDER = 3;

    /* Host state flags. */
    public static final int HOST_FLAG_ACTIVE = 1 << 0;
    public static final int HOST_FLAG_MULTI_WINDOW = 1 << 1;
    public static final int HOST_FLAG_EXTERNAL_DISPLAY = 1 << 2;
    public static final int HOST_FLAG_POINTER_LOCKED = 1 << 3;
    public static final int HOST_FLAG_START_MENU_OPEN = 1 << 4;
    public static final int HOST_FLAG_VALID_MASK =
        HOST_FLAG_ACTIVE
        | HOST_FLAG_MULTI_WINDOW
        | HOST_FLAG_EXTERNAL_DISPLAY
        | HOST_FLAG_POINTER_LOCKED
        | HOST_FLAG_START_MENU_OPEN; /* 0x1F */

    /* Companion status flags (low 3 bits = booleans, bits 3..4 = maxAllowedScope, bits 5..6 = effectiveScope). */
    public static final int STATUS_A11Y_CONNECTED = 1 << 0;
    public static final int STATUS_A11Y_CONFIRMED = 1 << 1;
    public static final int STATUS_A11Y_FULLSCREEN = 1 << 2;
    public static final int STATUS_MAX_SCOPE_SHIFT = 3;
    public static final int STATUS_MAX_SCOPE_MASK = 0x3 << STATUS_MAX_SCOPE_SHIFT;
    public static final int STATUS_EFF_SCOPE_SHIFT = 5;
    public static final int STATUS_EFF_SCOPE_MASK = 0x3 << STATUS_EFF_SCOPE_SHIFT;

    /* Bridged key-event flags. */
    public static final int BRIDGE_FLAG_SYNTHETIC_RELEASE = 1 << 0;

    /* Canonical modifier & flag bits for packed custom rules (shifted << 16). */
    public static final int RULE_MOD_SHIFT = 1;
    public static final int RULE_MOD_CTRL = 2;
    public static final int RULE_MOD_ALT = 4;
    public static final int RULE_MOD_META = 8;
    public static final int RULE_SUPPORTS_SHIFT_REVERSE = 16;
    public static final int RULE_MOD_MASK = RULE_MOD_SHIFT | RULE_MOD_CTRL | RULE_MOD_ALT | RULE_MOD_META;
    public static final int MAX_CUSTOM_RULES = 8;
    public static final int MAX_KEYCODE = 1024;

    /* Pure-JVM copies of AOSP KeyEvent / InputDevice numeric constants. */
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int VIRTUAL_KEYBOARD_DEVICE_ID = -1;
    public static final int SOURCE_KEYBOARD = 0x00000101;
    public static final int SOURCE_GAMEPAD = 0x00000401;
    public static final int SOURCE_MOUSE = 0x00002002;
    public static final int SOURCE_STYLUS = 0x00004002;
    public static final int SOURCE_BLUETOOTH_STYLUS = 0x0000C002;
    public static final int SOURCE_MOUSE_RELATIVE = 0x00020004;
    public static final int SOURCE_JOYSTICK = 0x01000010;
    public static final int KEYCODE_STYLUS_BUTTON_TAIL = 311;
    public static final int KEYCODE_OPLUS_PENCIL_BTN1 = 756;
    public static final int META_SHIFT_ON = 0x00000001;
    public static final int META_ALT_ON = 0x00000002;
    public static final int META_CTRL_ON = 0x00001000;
    public static final int META_META_ON = 0x00010000;

    /* Permanent system-key allowlist keycodes (27 keys). */
    public static final int KEYCODE_HOME = 3;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_CALL = 5;
    public static final int KEYCODE_ENDCALL = 6;
    public static final int KEYCODE_VOLUME_UP = 24;
    public static final int KEYCODE_VOLUME_DOWN = 25;
    public static final int KEYCODE_POWER = 26;
    public static final int KEYCODE_CAMERA = 27;
    public static final int KEYCODE_HEADSETHOOK = 79;
    public static final int KEYCODE_MEDIA_PLAY_PAUSE = 85;
    public static final int KEYCODE_MEDIA_STOP = 86;
    public static final int KEYCODE_MEDIA_NEXT = 87;
    public static final int KEYCODE_MEDIA_PREVIOUS = 88;
    public static final int KEYCODE_MEDIA_REWIND = 89;
    public static final int KEYCODE_MEDIA_FAST_FORWARD = 90;
    public static final int KEYCODE_MUTE = 91;
    public static final int KEYCODE_MEDIA_PLAY = 126;
    public static final int KEYCODE_MEDIA_PAUSE = 127;
    public static final int KEYCODE_VOLUME_MUTE = 164;
    public static final int KEYCODE_APP_SWITCH = 187;
    public static final int KEYCODE_ASSIST = 219;
    public static final int KEYCODE_BRIGHTNESS_DOWN = 220;
    public static final int KEYCODE_BRIGHTNESS_UP = 221;
    public static final int KEYCODE_SLEEP = 223;
    public static final int KEYCODE_WAKEUP = 224;
    public static final int KEYCODE_VOICE_ASSIST = 231;
    public static final int KEYCODE_ALL_APPS = 284;

    /* Additional AOSP keycodes used in scope rules & evdev reverse map. */
    public static final int KEYCODE_TAB = 61;
    public static final int KEYCODE_SPACE = 62;
    public static final int KEYCODE_GRAVE = 68;
    public static final int KEYCODE_MENU = 82;
    public static final int KEYCODE_SEARCH = 84;
    public static final int KEYCODE_ESCAPE = 111;
    public static final int KEYCODE_FORWARD_DEL = 112;
    public static final int KEYCODE_CTRL_LEFT = 113;
    public static final int KEYCODE_CTRL_RIGHT = 114;
    public static final int KEYCODE_CAPS_LOCK = 115;
    public static final int KEYCODE_SCROLL_LOCK = 116;
    public static final int KEYCODE_META_LEFT = 117;
    public static final int KEYCODE_META_RIGHT = 118;
    public static final int KEYCODE_SYSRQ = 120;
    public static final int KEYCODE_BREAK = 121;
    public static final int KEYCODE_F1 = 131;
    public static final int KEYCODE_F4 = 134;
    public static final int KEYCODE_F12 = 142;

    private static final String SYSTEMUI_PKG = "com.android.systemui";
    private static final String ANDROID_PKG = "android";

    private KeyBridgeLogic() {}

    /* ======================== SCOPE HELPERS ======================== */

    public static String normalizeScope(String raw) {
        if (raw == null) return DEFAULT_SCOPE;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (SCOPE_KEY_OFF.equals(s)) return SCOPE_KEY_OFF;
        if (SCOPE_KEY_SHORTCUTS.equals(s)) return SCOPE_KEY_SHORTCUTS;
        if (SCOPE_KEY_EXTENDED.equals(s)) return SCOPE_KEY_EXTENDED;
        if (SCOPE_KEY_ALL.equals(s)) return SCOPE_KEY_ALL;
        return DEFAULT_SCOPE;
    }

    public static String scopeFromId(int id) {
        switch (id) {
            case SCOPE_OFF:       return SCOPE_KEY_OFF;
            case SCOPE_SHORTCUTS: return SCOPE_KEY_SHORTCUTS;
            case SCOPE_EXTENDED:  return SCOPE_KEY_EXTENDED;
            case SCOPE_ALL:       return SCOPE_KEY_ALL;
            default:              return DEFAULT_SCOPE;
        }
    }

    public static int scopeToId(String raw) {
        String norm = normalizeScope(raw);
        if (SCOPE_KEY_OFF.equals(norm)) return SCOPE_OFF;
        if (SCOPE_KEY_EXTENDED.equals(norm)) return SCOPE_EXTENDED;
        if (SCOPE_KEY_ALL.equals(norm)) return SCOPE_ALL;
        return SCOPE_SHORTCUTS;
    }

    public static int clampMaxAllowedScope(int scope) {
        if (scope <= SCOPE_SHORTCUTS) return SCOPE_SHORTCUTS;
        if (scope >= SCOPE_ALL) return SCOPE_ALL;
        return scope;
    }

    public static int packStatusFlags(
            boolean a11yConnected,
            boolean a11yConfirmed,
            boolean a11yFullscreen,
            int maxAllowedScope,
            int activeEffectiveScope) {
        int s = 0;
        if (a11yConnected) s |= STATUS_A11Y_CONNECTED;
        if (a11yConfirmed) s |= STATUS_A11Y_CONFIRMED;
        if (a11yFullscreen) s |= STATUS_A11Y_FULLSCREEN;
        int ceiling = clampMaxAllowedScope(maxAllowedScope);
        int eff = (activeEffectiveScope >= SCOPE_OFF && activeEffectiveScope <= SCOPE_ALL)
            ? activeEffectiveScope : SCOPE_OFF;
        s |= (ceiling & 0x3) << STATUS_MAX_SCOPE_SHIFT;
        s |= (eff & 0x3) << STATUS_EFF_SCOPE_SHIFT;
        return s;
    }

    public static int statusMaxAllowedScope(int statusFlags) {
        int v = (statusFlags & STATUS_MAX_SCOPE_MASK) >>> STATUS_MAX_SCOPE_SHIFT;
        return (v >= SCOPE_SHORTCUTS && v <= SCOPE_ALL) ? v : SCOPE_SHORTCUTS;
    }

    public static int statusEffectiveScope(int statusFlags) {
        int v = (statusFlags & STATUS_EFF_SCOPE_MASK) >>> STATUS_EFF_SCOPE_SHIFT;
        return (v >= SCOPE_OFF && v <= SCOPE_ALL) ? v : SCOPE_OFF;
    }

    /* ======================== SETTINGS PARSER ======================== */

    /**
     * Parses colon-separated ENABLED_ACCESSIBILITY_SERVICES entries matching both
     * {@code pkg/fullClassName} and {@code pkg/.ShortClassName}.
     */
    public static boolean isServiceEnabledInSettingsString(
            String enabledServices, String pkg, String fullClassName) {
        if (enabledServices == null || enabledServices.isEmpty()
                || pkg == null || pkg.isEmpty()
                || fullClassName == null || fullClassName.isEmpty()) {
            return false;
        }
        String fullFlat = pkg + "/" + fullClassName;
        String shortFlat = null;
        String prefix = pkg + ".";
        if (fullClassName.startsWith(prefix) && fullClassName.length() > prefix.length()) {
            shortFlat = pkg + "/" + fullClassName.substring(pkg.length());
        }
        int len = enabledServices.length();
        int start = 0;
        while (start <= len) {
            int colon = enabledServices.indexOf(':', start);
            int end = colon >= 0 ? colon : len;
            String entry = enabledServices.substring(start, end).trim();
            if (!entry.isEmpty()) {
                if (fullFlat.equals(entry)) return true;
                if (shortFlat != null && shortFlat.equals(entry)) return true;
            }
            if (colon < 0) break;
            start = colon + 1;
        }
        return false;
    }

    /* ======================== EVDEV <-> KEYCODE & CUSTOM RULES ======================== */

    public static int evdevToAndroidKeyCode(int evdev) {
        switch (evdev) {
            case 1:   return KEYCODE_ESCAPE;
            case 2:   return 8;   /* 1 */
            case 3:   return 9;   /* 2 */
            case 4:   return 10;  /* 3 */
            case 5:   return 11;  /* 4 */
            case 6:   return 12;  /* 5 */
            case 7:   return 13;  /* 6 */
            case 8:   return 14;  /* 7 */
            case 9:   return 15;  /* 8 */
            case 10:  return 16;  /* 9 */
            case 11:  return 7;   /* 0 */
            case 12:  return 69;  /* MINUS */
            case 13:  return 70;  /* EQUALS */
            case 14:  return 67;  /* DEL (Backspace) */
            case 15:  return KEYCODE_TAB;
            case 16:  return 45;  /* Q */
            case 17:  return 51;  /* W */
            case 18:  return 33;  /* E */
            case 19:  return 46;  /* R */
            case 20:  return 48;  /* T */
            case 21:  return 53;  /* Y */
            case 22:  return 49;  /* U */
            case 23:  return 37;  /* I */
            case 24:  return 43;  /* O */
            case 25:  return 44;  /* P */
            case 26:  return 71;  /* LEFT_BRACKET */
            case 27:  return 72;  /* RIGHT_BRACKET */
            case 28:  return 66;  /* ENTER */
            case 29:  return KEYCODE_CTRL_LEFT;
            case 30:  return 29;  /* A */
            case 31:  return 47;  /* S */
            case 32:  return 32;  /* D */
            case 33:  return 34;  /* F */
            case 34:  return 35;  /* G */
            case 35:  return 36;  /* H */
            case 36:  return 38;  /* J */
            case 37:  return 39;  /* K */
            case 38:  return 40;  /* L */
            case 39:  return 74;  /* SEMICOLON */
            case 40:  return 75;  /* APOSTROPHE */
            case 41:  return KEYCODE_GRAVE;
            case 42:  return 59;  /* SHIFT_LEFT */
            case 43:  return 73;  /* BACKSLASH */
            case 44:  return 54;  /* Z */
            case 45:  return 52;  /* X */
            case 46:  return 31;  /* C */
            case 47:  return 50;  /* V */
            case 48:  return 30;  /* B */
            case 49:  return 42;  /* N */
            case 50:  return 41;  /* M */
            case 51:  return 55;  /* COMMA */
            case 52:  return 56;  /* PERIOD */
            case 53:  return 76;  /* SLASH */
            case 54:  return 60;  /* SHIFT_RIGHT */
            case 55:  return 155; /* NUMPAD_MULTIPLY */
            case 56:  return 57;  /* ALT_LEFT */
            case 57:  return KEYCODE_SPACE;
            case 58:  return KEYCODE_CAPS_LOCK;
            case 59:  return 131; /* F1 */
            case 60:  return 132; /* F2 */
            case 61:  return 133; /* F3 */
            case 62:  return 134; /* F4 */
            case 63:  return 135; /* F5 */
            case 64:  return 136; /* F6 */
            case 65:  return 137; /* F7 */
            case 66:  return 138; /* F8 */
            case 67:  return 139; /* F9 */
            case 68:  return 140; /* F10 */
            case 69:  return 143; /* NUM_LOCK */
            case 70:  return KEYCODE_SCROLL_LOCK;
            case 71:  return 151; /* NUMPAD_7 */
            case 72:  return 152; /* NUMPAD_8 */
            case 73:  return 153; /* NUMPAD_9 */
            case 74:  return 156; /* NUMPAD_SUBTRACT */
            case 75:  return 148; /* NUMPAD_4 */
            case 76:  return 149; /* NUMPAD_5 */
            case 77:  return 150; /* NUMPAD_6 */
            case 78:  return 157; /* NUMPAD_ADD */
            case 79:  return 145; /* NUMPAD_1 */
            case 80:  return 146; /* NUMPAD_2 */
            case 81:  return 147; /* NUMPAD_3 */
            case 82:  return 144; /* NUMPAD_0 */
            case 83:  return 158; /* NUMPAD_DOT */
            case 87:  return 141; /* F11 */
            case 88:  return 142; /* F12 */
            case 96:  return 160; /* NUMPAD_ENTER */
            case 97:  return KEYCODE_CTRL_RIGHT;
            case 98:  return 154; /* NUMPAD_DIVIDE */
            case 99:  return KEYCODE_SYSRQ;
            case 100: return 58;  /* ALT_RIGHT */
            case 102: return 122; /* MOVE_HOME */
            case 103: return 19;  /* DPAD_UP */
            case 104: return 92;  /* PAGE_UP */
            case 105: return 21;  /* DPAD_LEFT */
            case 106: return 22;  /* DPAD_RIGHT */
            case 107: return 123; /* MOVE_END */
            case 108: return 20;  /* DPAD_DOWN */
            case 109: return 93;  /* PAGE_DOWN */
            case 110: return 124; /* INSERT */
            case 111: return KEYCODE_FORWARD_DEL;
            case 117: return 161; /* NUMPAD_EQUALS */
            case 119: return KEYCODE_BREAK;
            case 121: return 159; /* NUMPAD_COMMA */
            case 125: return KEYCODE_META_LEFT;
            case 126: return KEYCODE_META_RIGHT;
            case 139: return KEYCODE_MENU;
            case 159: return 125; /* FORWARD */
            case 179: return 162; /* NUMPAD_LEFT_PAREN */
            case 180: return 163; /* NUMPAD_RIGHT_PAREN */
            default:  return 0;
        }
    }

    public static boolean isStandaloneAllowedKeyCode(int keyCode) {
        return (keyCode >= KEYCODE_F1 && keyCode <= KEYCODE_F12)
            || keyCode == KEYCODE_MENU
            || keyCode == KEYCODE_BREAK;
    }

    public static boolean isValidCustomRule(int packed) {
        if (packed == 0) return false;
        int keyCode = unpackRuleKeyCode(packed);
        if (keyCode < 1 || keyCode > MAX_KEYCODE) return false;
        if (isPermanentSystemKey(keyCode)) return false;
        int ruleMods = unpackRuleMods(packed);
        if ((ruleMods & (RULE_MOD_CTRL | RULE_MOD_ALT | RULE_MOD_META)) != 0) {
            return true;
        }
        return isStandaloneAllowedKeyCode(keyCode);
    }

    public static int packRule(int keyCode, int ruleMods, boolean supportsShiftReverse) {
        if (keyCode < 1 || keyCode > MAX_KEYCODE || isPermanentSystemKey(keyCode)) return 0;
        int flags = ruleMods & RULE_MOD_MASK;
        if (supportsShiftReverse) flags |= RULE_SUPPORTS_SHIFT_REVERSE;
        int packed = (flags << 16) | (keyCode & 0xFFFF);
        return isValidCustomRule(packed) ? packed : 0;
    }

    public static int unpackRuleKeyCode(int rule) {
        return rule & 0xFFFF;
    }

    public static int unpackRuleMods(int rule) {
        return (rule >>> 16) & RULE_MOD_MASK;
    }

    public static boolean ruleSupportsShiftReverse(int rule) {
        return ((rule >>> 16) & RULE_SUPPORTS_SHIFT_REVERSE) != 0;
    }

    /* ======================== ALLOWLIST & EXCLUSION ======================== */

    /**
     * 27 permanent Android system keys that must NEVER be intercepted in any scope or recorder.
     */
    public static boolean isPermanentSystemKey(int keyCode) {
        switch (keyCode) {
            case KEYCODE_HOME:
            case KEYCODE_BACK:
            case KEYCODE_CALL:
            case KEYCODE_ENDCALL:
            case KEYCODE_VOLUME_UP:
            case KEYCODE_VOLUME_DOWN:
            case KEYCODE_POWER:
            case KEYCODE_CAMERA:
            case KEYCODE_HEADSETHOOK:
            case KEYCODE_MEDIA_PLAY_PAUSE:
            case KEYCODE_MEDIA_STOP:
            case KEYCODE_MEDIA_NEXT:
            case KEYCODE_MEDIA_PREVIOUS:
            case KEYCODE_MEDIA_REWIND:
            case KEYCODE_MEDIA_FAST_FORWARD:
            case KEYCODE_MUTE:
            case KEYCODE_MEDIA_PLAY:
            case KEYCODE_MEDIA_PAUSE:
            case KEYCODE_VOLUME_MUTE:
            case KEYCODE_APP_SWITCH:
            case KEYCODE_ASSIST:
            case KEYCODE_BRIGHTNESS_DOWN:
            case KEYCODE_BRIGHTNESS_UP:
            case KEYCODE_SLEEP:
            case KEYCODE_WAKEUP:
            case KEYCODE_VOICE_ASSIST:
            case KEYCODE_ALL_APPS:
                return true;
            default:
                return false;
        }
    }

    public static boolean isExcludedSourceOrDevice(int keyCode, int deviceId, int source) {
        if (keyCode <= 0) return true;
        if (keyCode == KEYCODE_STYLUS_BUTTON_TAIL || keyCode == KEYCODE_OPLUS_PENCIL_BTN1) return true;
        if (deviceId == VIRTUAL_KEYBOARD_DEVICE_ID) return true;
        if (source != 0 && (source & SOURCE_KEYBOARD) != SOURCE_KEYBOARD) return true;
        if ((source & SOURCE_GAMEPAD) == SOURCE_GAMEPAD) return true;
        if ((source & SOURCE_JOYSTICK) == SOURCE_JOYSTICK) return true;
        if ((source & SOURCE_MOUSE) == SOURCE_MOUSE) return true;
        if ((source & SOURCE_MOUSE_RELATIVE) == SOURCE_MOUSE_RELATIVE) return true;
        if ((source & SOURCE_STYLUS) == SOURCE_STYLUS) return true;
        if ((source & SOURCE_BLUETOOTH_STYLUS) == SOURCE_BLUETOOTH_STYLUS) return true;
        return false;
    }

    /* ======================== DUAL-FOREGROUND WINDOW GATE ======================== */

    public static final class WindowGate {
        public enum GateState {
            UNKNOWN,
            CONFIRMED_ORONIX,
            CONFIRMED_OTHER
        }

        private GateState state = GateState.UNKNOWN;
        private boolean confirmedFullScreen = false;

        public GateState getState() {
            return state;
        }

        public boolean isConfirmedOronix() {
            return state == GateState.CONFIRMED_ORONIX;
        }

        public boolean isConfirmedFullScreen() {
            return state == GateState.CONFIRMED_ORONIX && confirmedFullScreen;
        }

        public void reset() {
            state = GateState.UNKNOWN;
            confirmedFullScreen = false;
        }

        /**
         * Processes a TYPE_WINDOW_STATE_CHANGED event.
         *
         * @return {@code true} if the gate just transitioned out of {@code CONFIRMED_ORONIX},
         *         signaling the caller to flush unreleased tracked keys to the host.
         */
        public boolean onWindowStateChanged(
                String pkg, String className, boolean isFullScreen, int windowId, String defaultImePkg) {
            boolean wasOronix = (state == GateState.CONFIRMED_ORONIX);

            if (MAIN_PACKAGE.equals(pkg)) {
                if (windowId < 0) {
                    /* Reject synthetic/unattached AccessibilityEvents (UNDEFINED_WINDOW_ID < 0).
                     * Real View.sendAccessibilityEvent() nudges from attached views get windowId >= 0. */
                    return false;
                }
                state = GateState.CONFIRMED_ORONIX;
                confirmedFullScreen = isFullScreen;
                return false;
            }

            if (defaultImePkg != null && !defaultImePkg.isEmpty() && defaultImePkg.equals(pkg)) {
                if (!isFullScreen) {
                    /* Soft keyboard / IME overlay: preserve current state, never promote. */
                    return false;
                }
                state = GateState.CONFIRMED_OTHER;
                confirmedFullScreen = false;
                return wasOronix;
            }

            if ((SYSTEMUI_PKG.equals(pkg) || ANDROID_PKG.equals(pkg))
                    && !isFullScreen && classNameContainsVolume(className)) {
                /* Transient Volume OSD overlay: preserve current state, never promote. */
                return false;
            }

            /* Everything else (other apps, SystemUI shade/lockscreen/recents, null/empty pkg): close gate. */
            state = GateState.CONFIRMED_OTHER;
            confirmedFullScreen = false;
            return wasOronix;
        }

        private static boolean classNameContainsVolume(String className) {
            if (className == null || className.isEmpty()) return false;
            return className.toLowerCase(Locale.ROOT).contains("volume");
        }
    }

    /* ======================== SCOPE RESOLUTION & MATCHING ======================== */

    public static int resolveEffectiveScope(
            int requestedScope,
            int maxAllowedScope,
            int hostRole,
            int hostFlags,
            boolean a11yConfirmedFullScreen) {
        if (requestedScope <= SCOPE_OFF || requestedScope > SCOPE_ALL) return SCOPE_OFF;
        if (maxAllowedScope <= SCOPE_OFF) return SCOPE_OFF;
        int ceiling = Math.min(maxAllowedScope, SCOPE_ALL);
        if (hostRole == HOST_ROLE_NONE || (hostFlags & HOST_FLAG_ACTIVE) == 0) return SCOPE_OFF;

        if (hostRole == HOST_ROLE_RECORDER) {
            /* Recorder dialog is never fullscreen on all ROMs; cap at EXTENDED and companion ceiling. */
            return Math.min(SCOPE_EXTENDED, ceiling);
        }

        int clampedReq = Math.min(requestedScope, ceiling);
        if ((hostFlags & HOST_FLAG_START_MENU_OPEN) != 0) {
            /* Start Menu search EditText needs typing/Esc/Enter/Backspace via InputChannel. */
            return Math.min(clampedReq, SCOPE_SHORTCUTS);
        }

        if (clampedReq == SCOPE_ALL) {
            boolean safeFullscreen = a11yConfirmedFullScreen && (hostFlags & HOST_FLAG_MULTI_WINDOW) == 0;
            return safeFullscreen ? SCOPE_ALL : SCOPE_SHORTCUTS;
        }

        return clampedReq;
    }

    public static boolean shouldInterceptDown(
            int effectiveScope, int keyCode, int metaState, int[] packedCustomRules, int customRuleCount) {
        if (effectiveScope <= SCOPE_OFF) return false;
        if (keyCode <= 0 || isPermanentSystemKey(keyCode)) return false;

        if (effectiveScope == SCOPE_ALL) return true;

        /* SCOPE_SHORTCUTS (also included in SCOPE_EXTENDED). */
        if (keyCode == KEYCODE_META_LEFT || keyCode == KEYCODE_META_RIGHT) return true;
        if ((metaState & META_META_ON) != 0) return true;

        boolean alt = (metaState & META_ALT_ON) != 0;
        boolean ctrl = (metaState & META_CTRL_ON) != 0;

        if (alt && (keyCode == KEYCODE_TAB
                || keyCode == KEYCODE_F4
                || keyCode == KEYCODE_SPACE
                || keyCode == KEYCODE_ESCAPE
                || keyCode == KEYCODE_GRAVE)) {
            return true;
        }
        if (ctrl && keyCode == KEYCODE_ESCAPE) return true;
        if (ctrl && alt && keyCode == KEYCODE_FORWARD_DEL) return true;

        if (matchesCustomRule(keyCode, metaState, packedCustomRules, customRuleCount)) {
            return true;
        }

        if (effectiveScope == SCOPE_SHORTCUTS) return false;

        /* SCOPE_EXTENDED additions. */
        if (keyCode == KEYCODE_ESCAPE) return true;
        if (ctrl && keyCode == KEYCODE_SPACE) return true;
        if (keyCode >= KEYCODE_F1 && keyCode <= KEYCODE_F12) return true;
        if (keyCode == KEYCODE_CAPS_LOCK
                || keyCode == KEYCODE_MENU
                || keyCode == KEYCODE_SYSRQ
                || keyCode == KEYCODE_BREAK
                || keyCode == KEYCODE_SCROLL_LOCK
                || keyCode == KEYCODE_SEARCH) {
            return true;
        }
        if (alt) return true;

        return false;
    }

    private static boolean matchesCustomRule(
            int keyCode, int metaState, int[] packedCustomRules, int customRuleCount) {
        if (packedCustomRules == null || customRuleCount <= 0) return false;
        int limit = Math.min(customRuleCount, packedCustomRules.length);
        int evMods = canonicalRuleMods(metaState);
        for (int i = 0; i < limit; i++) {
            int rule = packedCustomRules[i];
            if (!isValidCustomRule(rule)) continue;
            if ((rule & 0xFFFF) != keyCode) continue;
            int ruleMods = (rule >>> 16) & RULE_MOD_MASK;
            if (evMods == ruleMods) return true;
            boolean shiftRev = ((rule >>> 16) & RULE_SUPPORTS_SHIFT_REVERSE) != 0;
            if (shiftRev && (ruleMods & RULE_MOD_SHIFT) == 0 && evMods == (ruleMods | RULE_MOD_SHIFT)) {
                return true;
            }
        }
        return false;
    }

    private static int canonicalRuleMods(int metaState) {
        int mods = 0;
        if ((metaState & META_SHIFT_ON) != 0) mods |= RULE_MOD_SHIFT;
        if ((metaState & META_CTRL_ON) != 0)  mods |= RULE_MOD_CTRL;
        if ((metaState & META_ALT_ON) != 0)   mods |= RULE_MOD_ALT;
        if ((metaState & META_META_ON) != 0)  mods |= RULE_MOD_META;
        return mods;
    }

    /* ======================== ANTI-STUCK-KEY INTERCEPTOR STATE ======================== */

    public static final class InterceptorState {
        public static final int MAX_TRACKED_KEYS = 32;

        public static final int RESULT_PASS_THROUGH = 0;
        public static final int RESULT_CONSUME_ONLY = 1;
        public static final int RESULT_CONSUME_AND_FORWARD = 2;

        public static final class TrackedKey {
            public int deviceId;
            public int keyCode;
            public int scanCode;
            public int source;
            public long downTime;
        }

        public static final class Decision {
            public int disposition;
            public boolean hasSyntheticRelease;
            public int synDeviceId;
            public int synKeyCode;
            public int synScanCode;
            public int synSource;
            public long synDownTime;

            void reset() {
                disposition = RESULT_PASS_THROUGH;
                hasSyntheticRelease = false;
                synDeviceId = 0;
                synKeyCode = 0;
                synScanCode = 0;
                synSource = 0;
                synDownTime = 0L;
            }
        }

        private final int[] downDeviceIds = new int[MAX_TRACKED_KEYS];
        private final int[] downKeyCodes = new int[MAX_TRACKED_KEYS];
        private final int[] downScanCodes = new int[MAX_TRACKED_KEYS];
        private final int[] downSources = new int[MAX_TRACKED_KEYS];
        private final long[] downTimes = new long[MAX_TRACKED_KEYS];
        private final boolean[] releaseSentToHost = new boolean[MAX_TRACKED_KEYS];
        private int downCount = 0;

        public int trackedCount() {
            return downCount;
        }

        public void resetAll() {
            downCount = 0;
        }

        private int findSlot(int deviceId, int keyCode) {
            for (int i = 0; i < downCount; i++) {
                if (downDeviceIds[i] == deviceId && downKeyCodes[i] == keyCode) {
                    return i;
                }
            }
            return -1;
        }

        private void removeSlot(int idx) {
            int remaining = downCount - 1 - idx;
            if (remaining > 0) {
                System.arraycopy(downDeviceIds, idx + 1, downDeviceIds, idx, remaining);
                System.arraycopy(downKeyCodes, idx + 1, downKeyCodes, idx, remaining);
                System.arraycopy(downScanCodes, idx + 1, downScanCodes, idx, remaining);
                System.arraycopy(downSources, idx + 1, downSources, idx, remaining);
                System.arraycopy(downTimes, idx + 1, downTimes, idx, remaining);
                System.arraycopy(releaseSentToHost, idx + 1, releaseSentToHost, idx, remaining);
            }
            downCount--;
        }

        private void fillSyntheticFromSlot(int idx, Decision out) {
            out.hasSyntheticRelease = true;
            out.synDeviceId = downDeviceIds[idx];
            out.synKeyCode = downKeyCodes[idx];
            out.synScanCode = downScanCodes[idx];
            out.synSource = downSources[idx];
            out.synDownTime = downTimes[idx];
        }

        /**
         * Evaluates a key event with zero heap allocations on the hot path.
         */
        public void onKey(
                boolean gateOpen,
                int effectiveScope,
                int action,
                int deviceId,
                int keyCode,
                int scanCode,
                int metaState,
                int repeatCount,
                int source,
                long downTime,
                int[] packedCustomRules,
                int customRuleCount,
                Decision out) {
            out.reset();
            if (isExcludedSourceOrDevice(keyCode, deviceId, source) || isPermanentSystemKey(keyCode)) {
                return;
            }
            if (action != ACTION_DOWN && action != ACTION_UP) {
                return;
            }

            int idx = findSlot(deviceId, keyCode);
            boolean active = gateOpen && effectiveScope > SCOPE_OFF;

            if (action == ACTION_UP) {
                if (idx < 0) {
                    /* Key was never intercepted on DOWN: let Android handle its UP. */
                    return;
                }
                boolean alreadyReleased = releaseSentToHost[idx];
                removeSlot(idx);
                if (alreadyReleased || !gateOpen) {
                    /* Absorb physical UP so it never leaks into Android or double-releases host. */
                    out.disposition = RESULT_CONSUME_ONLY;
                } else {
                    /* Always pair an intercepted DOWN with its forwarded UP while gate is open. */
                    out.disposition = RESULT_CONSUME_AND_FORWARD;
                }
                return;
            }

            /* ACTION_DOWN */
            if (idx >= 0) {
                if (repeatCount > 0) {
                    if (releaseSentToHost[idx] || !active) {
                        out.disposition = RESULT_CONSUME_ONLY;
                    } else {
                        out.disposition = RESULT_CONSUME_AND_FORWARD;
                    }
                    return;
                }
                /* Lost UP recovery: fresh initial DOWN while prior press is still tracked. */
                if (!releaseSentToHost[idx] && gateOpen) {
                    fillSyntheticFromSlot(idx, out);
                }
                removeSlot(idx);
                /* Fall through to evaluate fresh initial DOWN below. */
            }

            if (!active) {
                return;
            }
            if (repeatCount > 0) {
                /* Never hijack mid-repeat of a key whose initial DOWN passed through to Android. */
                return;
            }
            if (!shouldInterceptDown(effectiveScope, keyCode, metaState, packedCustomRules, customRuleCount)) {
                return;
            }

            if (downCount >= MAX_TRACKED_KEYS) {
                if (!releaseSentToHost[0] && !out.hasSyntheticRelease) {
                    fillSyntheticFromSlot(0, out);
                }
                removeSlot(0);
            }

            int slot = downCount++;
            downDeviceIds[slot] = deviceId;
            downKeyCodes[slot] = keyCode;
            downScanCodes[slot] = scanCode;
            downSources[slot] = source;
            downTimes[slot] = downTime;
            releaseSentToHost[slot] = false;
            out.disposition = RESULT_CONSUME_AND_FORWARD;
        }

        /**
         * Marks every unreleased tracked key as released-to-host while retaining its slot so
         * the subsequent real physical ACTION_UP is absorbed as {@link #RESULT_CONSUME_ONLY}.
         *
         * @return number of entries populated into {@code outBuf} (up to {@code outBuf.length}).
         */
        public int drainUnreleasedForGateClose(TrackedKey[] outBuf) {
            int count = 0;
            for (int i = 0; i < downCount; i++) {
                if (releaseSentToHost[i]) continue;
                releaseSentToHost[i] = true;
                if (outBuf != null && count < outBuf.length) {
                    TrackedKey dst = outBuf[count];
                    if (dst == null) {
                        dst = new TrackedKey();
                        outBuf[count] = dst;
                    }
                    dst.deviceId = downDeviceIds[i];
                    dst.keyCode = downKeyCodes[i];
                    dst.scanCode = downScanCodes[i];
                    dst.source = downSources[i];
                    dst.downTime = downTimes[i];
                    count++;
                }
            }
            return count;
        }
    }

    /* ======================== CROSS-CHANNEL MODIFIER WATERMARK ======================== */

    public static final class ModWatermark {
        public static final class ModResolution {
            public int evalRawSideMods;
            public int evalRawLockMods;
            public boolean needsPostModSync;
            public int syncRawSideMods;
            public int syncRawLockMods;
        }

        private long lastModEventTimeMs = Long.MIN_VALUE;
        private int lastRawSideMods = 0;
        private int lastRawLockMods = 0;

        public void reset() {
            lastModEventTimeMs = Long.MIN_VALUE;
            lastRawSideMods = 0;
            lastRawLockMods = 0;
        }

        public long getLastModEventTimeMs() {
            return lastModEventTimeMs;
        }

        public int getLastRawSideMods() {
            return lastRawSideMods;
        }

        public int getLastRawLockMods() {
            return lastRawLockMods;
        }

        private static final int WM_EVDEV_CTRL_L  = 29;
        private static final int WM_EVDEV_SHIFT_L = 42;
        private static final int WM_EVDEV_SHIFT_R = 54;
        private static final int WM_EVDEV_ALT_L   = 56;
        private static final int WM_EVDEV_CTRL_R  = 97;
        private static final int WM_EVDEV_ALT_R   = 100;
        private static final int WM_EVDEV_META_L  = 125;
        private static final int WM_EVDEV_META_R  = 126;

        private static final int WM_RAW_SHIFT_L = 1 << 0;
        private static final int WM_RAW_SHIFT_R = 1 << 1;
        private static final int WM_RAW_CTRL_L  = 1 << 2;
        private static final int WM_RAW_CTRL_R  = 1 << 3;
        private static final int WM_RAW_ALT_L   = 1 << 4;
        private static final int WM_RAW_ALT_R   = 1 << 5;
        private static final int WM_RAW_SUPER_L = 1 << 6;
        private static final int WM_RAW_SUPER_R = 1 << 7;

        public void resolve(
                long eventTimeMs,
                int rawEvdev,
                boolean isDown,
                int rawSideMods,
                int rawLockMods,
                boolean syntheticRelease,
                ModResolution out) {
            int selfModBit = rawSideModBitForEvdev(rawEvdev);
            if (syntheticRelease) {
                /* Synthetic release events carry zeroed metaState (0, 0); never overwrite live
                 * InputChannel modifiers or lock LEDs — only strip the released modifier itself. */
                lastRawSideMods &= ~selfModBit;
                out.evalRawSideMods = lastRawSideMods;
                out.evalRawLockMods = lastRawLockMods;
                out.needsPostModSync = false;
                out.syncRawSideMods = lastRawSideMods;
                out.syncRawLockMods = lastRawLockMods;
                return;
            }

            if (eventTimeMs <= 0L) {
                /* Timestamp unavailable: use incoming mods without regressing watermark. */
                out.evalRawSideMods = rawSideMods;
                out.evalRawLockMods = rawLockMods;
                out.needsPostModSync = false;
                out.syncRawSideMods = rawSideMods;
                out.syncRawLockMods = rawLockMods;
                return;
            }

            if (lastModEventTimeMs == Long.MIN_VALUE || eventTimeMs >= lastModEventTimeMs) {
                lastModEventTimeMs = eventTimeMs;
                lastRawSideMods = rawSideMods;
                lastRawLockMods = rawLockMods;
                out.evalRawSideMods = rawSideMods;
                out.evalRawLockMods = rawLockMods;
                out.needsPostModSync = false;
                out.syncRawSideMods = rawSideMods;
                out.syncRawLockMods = rawLockMods;
                return;
            }

            /* Reordered older event (eventTimeMs < lastModEventTimeMs). */
            if (!isDown) {
                /* Stale UP must never resurrect modifiers already released by a newer event. */
                out.evalRawSideMods = lastRawSideMods;
                out.evalRawLockMods = lastRawLockMods;
                out.needsPostModSync = false;
                out.syncRawSideMods = lastRawSideMods;
                out.syncRawLockMods = lastRawLockMods;
            } else {
                /* Reordered DOWN: evaluate with its own historical mods, then resync host mods after forward. */
                out.evalRawSideMods = rawSideMods;
                out.evalRawLockMods = rawLockMods;
                out.needsPostModSync = (rawSideMods != lastRawSideMods || rawLockMods != lastRawLockMods);
                out.syncRawSideMods = lastRawSideMods;
                out.syncRawLockMods = lastRawLockMods;
            }
        }

        private static int rawSideModBitForEvdev(int evdev) {
            switch (evdev) {
                case WM_EVDEV_SHIFT_L: return WM_RAW_SHIFT_L;
                case WM_EVDEV_SHIFT_R: return WM_RAW_SHIFT_R;
                case WM_EVDEV_CTRL_L:  return WM_RAW_CTRL_L;
                case WM_EVDEV_CTRL_R:  return WM_RAW_CTRL_R;
                case WM_EVDEV_ALT_L:   return WM_RAW_ALT_L;
                case WM_EVDEV_ALT_R:   return WM_RAW_ALT_R;
                case WM_EVDEV_META_L:  return WM_RAW_SUPER_L;
                case WM_EVDEV_META_R:  return WM_RAW_SUPER_R;
                default:               return 0;
            }
        }
    }
}
