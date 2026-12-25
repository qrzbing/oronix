package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-JVM host keybinding, physical key remapping, validation, serialization, and
 * unified runtime evaluation engine shared across Wayland and external display inputs.
 * Zero android.* and zero org.json.* dependencies so it runs directly under host JVM tests.
 */
public final class KeybindingLogic {
    /* Wayland/XKB modifier mask bits (matching ModifierRailLogic / XKB). */
    public static final int MOD_SHIFT = 0x01;
    public static final int MOD_CTRL  = 0x04;
    public static final int MOD_ALT   = 0x08;
    public static final int MOD_SUPER = 0x40;
    public static final int MOD_MASK  = MOD_SHIFT | MOD_CTRL | MOD_ALT | MOD_SUPER; /* 0x4D */

    /* Left/right separated raw modifier bits for accurate per-side modifier remapping. */
    public static final int RAW_SHIFT_L = 1 << 0;
    public static final int RAW_SHIFT_R = 1 << 1;
    public static final int RAW_CTRL_L  = 1 << 2;
    public static final int RAW_CTRL_R  = 1 << 3;
    public static final int RAW_ALT_L   = 1 << 4;
    public static final int RAW_ALT_R   = 1 << 5;
    public static final int RAW_SUPER_L = 1 << 6;
    public static final int RAW_SUPER_R = 1 << 7;

    /* Lock mask bits (Wayland/XKB). */
    public static final int LOCK_CAPS = 2;
    public static final int LOCK_NUM  = 16;

    /* Context flags. */
    public static final int CTX_POINTER_LOCKED   = 1 << 0;
    public static final int CTX_EXTERNAL_DISPLAY = 1 << 1;
    public static final int CTX_START_MENU_OPEN  = 1 << 2;

    /* Standard Linux evdev codes. */
    public static final int EVDEV_DISABLED  = -1;
    public static final int EVDEV_NONE      = 0;
    public static final int EVDEV_ESC       = 1;
    public static final int EVDEV_TAB       = 15;
    public static final int EVDEV_CTRL_L    = 29;
    public static final int EVDEV_G         = 34;
    public static final int EVDEV_GRAVE     = 41;
    public static final int EVDEV_SHIFT_L   = 42;
    public static final int EVDEV_SHIFT_R   = 54;
    public static final int EVDEV_ALT_L     = 56;
    public static final int EVDEV_SPACE     = 57;
    public static final int EVDEV_CAPS_LOCK = 58;
    public static final int EVDEV_NUM_LOCK  = 69;
    public static final int EVDEV_CTRL_R    = 97;
    public static final int EVDEV_ALT_R     = 100;
    public static final int EVDEV_PAUSE     = 119;
    public static final int EVDEV_META_L    = 125;
    public static final int EVDEV_META_R    = 126;
    public static final int EVDEV_MENU      = 139;

    private static final String FORMAT_VERSION = "v1";

    private KeybindingLogic() {}

    public enum Scope {
        POINTER_LOCKED_ONLY,
        EXTERNAL_ONLY,
        GLOBAL_WAYLAND;

        public boolean isActive(int contextFlags) {
            switch (this) {
                case POINTER_LOCKED_ONLY:
                    return (contextFlags & CTX_POINTER_LOCKED) != 0
                        && (contextFlags & CTX_START_MENU_OPEN) == 0;
                case EXTERNAL_ONLY:
                    return (contextFlags & CTX_EXTERNAL_DISPLAY) != 0;
                case GLOBAL_WAYLAND:
                    return true;
                default:
                    return false;
            }
        }
    }

    public static final class KeyChord {
        public static final KeyChord DISABLED = new KeyChord(0, 0);

        public final int mods;
        public final int evdev;

        private KeyChord(int mods, int evdev) {
            this.evdev = evdev <= 0 ? 0 : evdev;
            this.mods = this.evdev == 0 ? 0 : (mods & MOD_MASK);
        }

        public static KeyChord of(int mods, int evdev) {
            if (evdev <= 0) return DISABLED;
            return new KeyChord(mods, evdev);
        }

        public boolean isDisabled() {
            return evdev <= 0;
        }

        public String format() {
            if (isDisabled()) return "";
            StringBuilder sb = new StringBuilder();
            if ((mods & MOD_CTRL) != 0) sb.append("Ctrl+");
            if ((mods & MOD_ALT) != 0) sb.append("Alt+");
            if ((mods & MOD_SHIFT) != 0) sb.append("Shift+");
            if ((mods & MOD_SUPER) != 0) sb.append("Super+");
            sb.append(evdevLabel(evdev));
            return sb.toString();
        }

        public String encodeToken() {
            if (isDisabled()) return "off";
            StringBuilder sb = new StringBuilder();
            if ((mods & MOD_CTRL) != 0) sb.append("C+");
            if ((mods & MOD_ALT) != 0) sb.append("A+");
            if ((mods & MOD_SHIFT) != 0) sb.append("S+");
            if ((mods & MOD_SUPER) != 0) sb.append("M+");
            sb.append(evdev);
            return sb.toString();
        }

        public static KeyChord decodeToken(String token) {
            if (token == null) return null;
            String s = token.trim();
            if (s.isEmpty()) return null;
            if ("off".equalsIgnoreCase(s)) return DISABLED;

            String[] parts = s.split("\\+", -1);
            int mods = 0;
            for (int i = 0; i < parts.length - 1; i++) {
                String p = parts[i];
                if (p.length() != 1) return null;
                char ch = Character.toUpperCase(p.charAt(0));
                if (ch == 'C') mods |= MOD_CTRL;
                else if (ch == 'A') mods |= MOD_ALT;
                else if (ch == 'S') mods |= MOD_SHIFT;
                else if (ch == 'M') mods |= MOD_SUPER;
                else return null;
            }
            int code = parseUnsignedEvdev(parts[parts.length - 1]);
            if (code <= 0 || code >= 256) return null;
            return KeyChord.of(mods, code);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof KeyChord)) return false;
            KeyChord other = (KeyChord) o;
            return mods == other.mods && evdev == other.evdev;
        }

        @Override
        public int hashCode() {
            return 31 * mods + evdev;
        }

        @Override
        public String toString() {
            return isDisabled() ? "off" : format();
        }
    }

    public enum Action {
        UNLOCK_POINTER(
            "unlock_pointer",
            Scope.POINTER_LOCKED_ONLY,
            false,
            false,
            false,
            KeyChord.of(MOD_CTRL | MOD_ALT, EVDEV_G),
            new KeyChord[] {
                KeyChord.of(MOD_CTRL | MOD_ALT, EVDEV_G),
                KeyChord.of(MOD_CTRL | MOD_ALT, 22),
                KeyChord.of(MOD_CTRL | MOD_ALT, 14)
            }
        ),
        EXT_CYCLE_WINDOW(
            "ext_cycle_win",
            Scope.EXTERNAL_ONLY,
            true,
            true,
            false,
            KeyChord.of(MOD_ALT, EVDEV_TAB),
            new KeyChord[] {
                KeyChord.of(MOD_ALT, EVDEV_GRAVE),
                KeyChord.of(MOD_CTRL | MOD_ALT, EVDEV_TAB),
                KeyChord.of(MOD_ALT, EVDEV_TAB)
            }
        ),
        EXT_START_MENU(
            "ext_start_menu",
            Scope.EXTERNAL_ONLY,
            false,
            true,
            true,
            KeyChord.of(MOD_CTRL | MOD_ALT, EVDEV_SPACE),
            new KeyChord[] {
                KeyChord.of(MOD_CTRL | MOD_ALT, EVDEV_SPACE),
                KeyChord.of(MOD_CTRL | MOD_ALT, 50),
                KeyChord.of(MOD_ALT, EVDEV_SPACE)
            }
        ),
        TOGGLE_IME(
            "toggle_ime",
            Scope.GLOBAL_WAYLAND,
            false,
            false,
            false,
            KeyChord.DISABLED,
            new KeyChord[] {
                KeyChord.of(MOD_CTRL | MOD_ALT, 37),
                KeyChord.of(MOD_CTRL | MOD_ALT, 23),
                KeyChord.of(MOD_CTRL | MOD_ALT, 24)
            }
        );

        public final String id;
        public final Scope scope;
        public final boolean supportsShiftReverse;
        public final boolean allowVirtualMods;
        public final boolean activeWhenStartMenuOpen;
        public final KeyChord defaultChord;
        private final KeyChord[] presets;
        private final List<KeyChord> presetList;

        Action(
                String id,
                Scope scope,
                boolean supportsShiftReverse,
                boolean allowVirtualMods,
                boolean activeWhenStartMenuOpen,
                KeyChord defaultChord,
                KeyChord[] presets) {
            this.id = id;
            this.scope = scope;
            this.supportsShiftReverse = supportsShiftReverse;
            this.allowVirtualMods = allowVirtualMods;
            this.activeWhenStartMenuOpen = activeWhenStartMenuOpen;
            this.defaultChord = defaultChord;
            this.presets = presets.clone();
            this.presetList = Collections.unmodifiableList(Arrays.asList(this.presets));
        }

        public List<KeyChord> presets() {
            return presetList;
        }

        public static Action byId(String id) {
            if (id == null) return null;
            for (Action a : values()) {
                if (a.id.equals(id)) return a;
            }
            return null;
        }
    }

    public enum RemapSlot {
        CAPS_LOCK(EVDEV_CAPS_LOCK, new int[] {
            EVDEV_CAPS_LOCK, EVDEV_ESC, EVDEV_CTRL_L, EVDEV_META_L, EVDEV_DISABLED
        }),
        RIGHT_ALT(EVDEV_ALT_R, new int[] {
            EVDEV_ALT_R, EVDEV_META_L, EVDEV_CTRL_R, EVDEV_ESC
        }),
        RIGHT_CTRL(EVDEV_CTRL_R, new int[] {
            EVDEV_CTRL_R, EVDEV_META_L, EVDEV_ALT_R
        }),
        ESC(EVDEV_ESC, new int[] {
            EVDEV_ESC, EVDEV_CAPS_LOCK, EVDEV_GRAVE
        }),
        GRAVE(EVDEV_GRAVE, new int[] {
            EVDEV_GRAVE, EVDEV_ESC
        });

        public final int srcEvdev;
        private final int[] allowedTargets;

        RemapSlot(int srcEvdev, int[] allowedTargets) {
            this.srcEvdev = srcEvdev;
            this.allowedTargets = allowedTargets.clone();
        }

        public int[] allowedTargets() {
            return allowedTargets.clone();
        }

        public boolean isAllowedTarget(int dstEvdev) {
            for (int t : allowedTargets) {
                if (t == dstEvdev) return true;
            }
            return false;
        }

        public static RemapSlot bySrcEvdev(int evdev) {
            for (RemapSlot slot : values()) {
                if (slot.srcEvdev == evdev) return slot;
            }
            return null;
        }
    }

    public static String evdevLabel(int evdev) {
        switch (evdev) {
            case EVDEV_ESC: return "Esc";
            case 2: return "1";
            case 3: return "2";
            case 4: return "3";
            case 5: return "4";
            case 6: return "5";
            case 7: return "6";
            case 8: return "7";
            case 9: return "8";
            case 10: return "9";
            case 11: return "0";
            case 12: return "-";
            case 13: return "=";
            case 14: return "Backspace";
            case EVDEV_TAB: return "Tab";
            case 16: return "Q";
            case 17: return "W";
            case 18: return "E";
            case 19: return "R";
            case 20: return "T";
            case 21: return "Y";
            case 22: return "U";
            case 23: return "I";
            case 24: return "O";
            case 25: return "P";
            case 26: return "[";
            case 27: return "]";
            case 28: return "Enter";
            case EVDEV_CTRL_L: return "Left Ctrl";
            case 30: return "A";
            case 31: return "S";
            case 32: return "D";
            case 33: return "F";
            case EVDEV_G: return "G";
            case 35: return "H";
            case 36: return "J";
            case 37: return "K";
            case 38: return "L";
            case 39: return ";";
            case 40: return "'";
            case EVDEV_GRAVE: return "`";
            case EVDEV_SHIFT_L: return "Left Shift";
            case 43: return "\\";
            case 44: return "Z";
            case 45: return "X";
            case 46: return "C";
            case 47: return "V";
            case 48: return "B";
            case 49: return "N";
            case 50: return "M";
            case 51: return ",";
            case 52: return ".";
            case 53: return "/";
            case EVDEV_SHIFT_R: return "Right Shift";
            case 55: return "Num *";
            case EVDEV_ALT_L: return "Left Alt";
            case EVDEV_SPACE: return "Space";
            case EVDEV_CAPS_LOCK: return "CapsLock";
            case 59: return "F1";
            case 60: return "F2";
            case 61: return "F3";
            case 62: return "F4";
            case 63: return "F5";
            case 64: return "F6";
            case 65: return "F7";
            case 66: return "F8";
            case 67: return "F9";
            case 68: return "F10";
            case EVDEV_NUM_LOCK: return "NumLock";
            case 70: return "ScrollLock";
            case 71: return "Num 7";
            case 72: return "Num 8";
            case 73: return "Num 9";
            case 74: return "Num -";
            case 75: return "Num 4";
            case 76: return "Num 5";
            case 77: return "Num 6";
            case 78: return "Num +";
            case 79: return "Num 1";
            case 80: return "Num 2";
            case 81: return "Num 3";
            case 82: return "Num 0";
            case 83: return "Num .";
            case 87: return "F11";
            case 88: return "F12";
            case 96: return "Num Enter";
            case EVDEV_CTRL_R: return "Right Ctrl";
            case 98: return "Num /";
            case 99: return "PrintScreen";
            case EVDEV_ALT_R: return "Right Alt";
            case 102: return "Home";
            case 103: return "Up";
            case 104: return "PageUp";
            case 105: return "Left";
            case 106: return "Right";
            case 107: return "End";
            case 108: return "Down";
            case 109: return "PageDown";
            case 110: return "Insert";
            case 111: return "Delete";
            case 117: return "Num =";
            case EVDEV_PAUSE: return "Pause";
            case 121: return "Num ,";
            case EVDEV_META_L: return "Left Super";
            case EVDEV_META_R: return "Right Super";
            case EVDEV_MENU: return "Menu";
            case 179: return "Num (";
            case 180: return "Num )";
            default: return "Key#" + evdev;
        }
    }

    public static boolean isModifierEvdev(int evdev) {
        return evdev == EVDEV_CTRL_L
            || evdev == EVDEV_SHIFT_L
            || evdev == EVDEV_SHIFT_R
            || evdev == EVDEV_ALT_L
            || evdev == EVDEV_CAPS_LOCK
            || evdev == EVDEV_NUM_LOCK
            || evdev == EVDEV_CTRL_R
            || evdev == EVDEV_ALT_R
            || evdev == EVDEV_META_L
            || evdev == EVDEV_META_R;
    }

    public static boolean isStandaloneAllowedHostEvdev(int evdev) {
        return (evdev >= 59 && evdev <= 68)
            || evdev == 87
            || evdev == 88
            || evdev == EVDEV_PAUSE
            || evdev == EVDEV_MENU;
    }

    private static boolean isDisallowedHostEvdev(int evdev) {
        return evdev == 158
            || evdev == 159
            || (evdev >= 113 && evdev <= 116)
            || evdev == 172;
    }

    private static int parseUnsignedEvdev(String s) {
        if (s == null || s.isEmpty() || s.length() > 4) return -1;
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = val * 10 + (c - '0');
        }
        return val;
    }

    private static Integer parseSignedInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 6) return null;
        int start = 0;
        boolean neg = false;
        if (s.charAt(0) == '-') {
            neg = true;
            start = 1;
            if (s.length() == 1) return null;
        }
        int val = 0;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return null;
            val = val * 10 + (c - '0');
        }
        return neg ? -val : val;
    }

    private static int rawSideModBitForEvdev(int evdev) {
        switch (evdev) {
            case EVDEV_SHIFT_L: return RAW_SHIFT_L;
            case EVDEV_SHIFT_R: return RAW_SHIFT_R;
            case EVDEV_CTRL_L:  return RAW_CTRL_L;
            case EVDEV_CTRL_R:  return RAW_CTRL_R;
            case EVDEV_ALT_L:   return RAW_ALT_L;
            case EVDEV_ALT_R:   return RAW_ALT_R;
            case EVDEV_META_L:  return RAW_SUPER_L;
            case EVDEV_META_R:  return RAW_SUPER_R;
            default:            return 0;
        }
    }

    private static int modifierBitForEvdev(int evdev) {
        switch (evdev) {
            case EVDEV_SHIFT_L:
            case EVDEV_SHIFT_R:
                return MOD_SHIFT;
            case EVDEV_CTRL_L:
            case EVDEV_CTRL_R:
                return MOD_CTRL;
            case EVDEV_ALT_L:
            case EVDEV_ALT_R:
                return MOD_ALT;
            case EVDEV_META_L:
            case EVDEV_META_R:
                return MOD_SUPER;
            default:
                return 0;
        }
    }

    private static int collapseRawSideMods(int rawSideMods) {
        int dep = 0;
        if ((rawSideMods & (RAW_SHIFT_L | RAW_SHIFT_R)) != 0) dep |= MOD_SHIFT;
        if ((rawSideMods & (RAW_CTRL_L  | RAW_CTRL_R))  != 0) dep |= MOD_CTRL;
        if ((rawSideMods & (RAW_ALT_L   | RAW_ALT_R))   != 0) dep |= MOD_ALT;
        if ((rawSideMods & (RAW_SUPER_L | RAW_SUPER_R)) != 0) dep |= MOD_SUPER;
        return dep;
    }

    private static Reason hardErrorForChord(KeyChord chord) {
        if (chord == null || chord.isDisabled()) return Reason.NONE;
        if (chord.evdev <= 0 || chord.evdev >= 256) return Reason.INVALID_KEY;
        if (isModifierEvdev(chord.evdev)) return Reason.MODIFIER_ONLY;
        if (isDisallowedHostEvdev(chord.evdev)) return Reason.INVALID_KEY;
        if ((chord.mods & (MOD_CTRL | MOD_ALT | MOD_SUPER)) == 0) {
            if (!(chord.mods == 0 && isStandaloneAllowedHostEvdev(chord.evdev))) {
                return Reason.NEEDS_MODIFIER;
            }
        }
        return Reason.NONE;
    }

    private static Reason conflictBetween(Action target, KeyChord chord, Action other, KeyChord otherChord) {
        if (otherChord == null || otherChord.isDisabled() || chord == null || chord.isDisabled()) {
            return Reason.NONE;
        }
        if (otherChord.evdev != chord.evdev) return Reason.NONE;
        if (otherChord.mods == chord.mods) return Reason.CONFLICTS_ACTION;
        if (other.supportsShiftReverse
                && (otherChord.mods & MOD_SHIFT) == 0
                && (otherChord.mods | MOD_SHIFT) == chord.mods) {
            return Reason.CONFLICTS_SHIFT_REVERSE;
        }
        if (target != null
                && target.supportsShiftReverse
                && (chord.mods & MOD_SHIFT) == 0
                && (chord.mods | MOD_SHIFT) == otherChord.mods) {
            return Reason.CONFLICTS_SHIFT_REVERSE;
        }
        return Reason.NONE;
    }

    private static boolean isCommonLinuxShortcut(KeyChord chord) {
        if (chord == null || chord.isDisabled()) return false;
        int m = chord.mods;
        int e = chord.evdev;
        if (m == MOD_CTRL) {
            return e == 46 /* C */ || e == 47 /* V */ || e == 45 /* X */ || e == 44 /* Z */
                || e == 30 /* A */ || e == 31 /* S */ || e == 17 /* W */ || e == 16 /* Q */
                || e == 20 /* T */ || e == 33 /* F */ || e == EVDEV_TAB;
        }
        if (m == (MOD_CTRL | MOD_SHIFT)) {
            return e == 46 /* C */ || e == 47 /* V */ || e == 44 /* Z */;
        }
        if (m == MOD_ALT) {
            return e == 62 /* F4 */;
        }
        return false;
    }

    public enum Severity {
        OK,
        WARN,
        CONFLICT,
        ERROR
    }

    public enum Reason {
        NONE,
        INVALID_KEY,
        MODIFIER_ONLY,
        NEEDS_MODIFIER,
        CONFLICTS_ACTION,
        CONFLICTS_SHIFT_REVERSE,
        COMMON_LINUX_SHORTCUT,
        UNLOCK_DISABLE_CAUTION
    }

    public static final class ValidationResult {
        public static final ValidationResult OK_RESULT = new ValidationResult(Severity.OK, Reason.NONE, null);

        public final Severity severity;
        public final Reason reason;
        public final Action conflictingAction;

        public ValidationResult(Severity severity, Reason reason, Action conflictingAction) {
            this.severity = severity;
            this.reason = reason;
            this.conflictingAction = conflictingAction;
        }

        public boolean isOk() { return severity == Severity.OK; }
        public boolean isWarning() { return severity == Severity.WARN; }
        public boolean isConflict() { return severity == Severity.CONFLICT; }
        public boolean isError() { return severity == Severity.ERROR; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ValidationResult)) return false;
            ValidationResult other = (ValidationResult) o;
            return severity == other.severity
                && reason == other.reason
                && conflictingAction == other.conflictingAction;
        }

        @Override
        public int hashCode() {
            int h = severity.hashCode();
            h = 31 * h + reason.hashCode();
            h = 31 * h + (conflictingAction != null ? conflictingAction.hashCode() : 0);
            return h;
        }

        @Override
        public String toString() {
            return "ValidationResult{" + severity + "/" + reason
                + (conflictingAction != null ? ", conflict=" + conflictingAction.id : "") + "}";
        }
    }

    public static ValidationResult validateHostBinding(Config cfg, Action target, KeyChord chord) {
        Config effectiveCfg = cfg != null ? cfg : Config.DEFAULT;
        if (chord == null || chord.isDisabled()) {
            if (target == Action.UNLOCK_POINTER) {
                return new ValidationResult(Severity.WARN, Reason.UNLOCK_DISABLE_CAUTION, null);
            }
            return ValidationResult.OK_RESULT;
        }

        Reason hard = hardErrorForChord(chord);
        if (hard != Reason.NONE) {
            return new ValidationResult(Severity.ERROR, hard, null);
        }

        /* Exact collisions take priority over implicit Shift-reverse collisions. */
        Action shiftConflictAction = null;
        for (Action other : Action.values()) {
            if (other == target) continue;
            KeyChord otherChord = effectiveCfg.chordFor(other);
            Reason c = conflictBetween(target, chord, other, otherChord);
            if (c == Reason.CONFLICTS_ACTION) {
                return new ValidationResult(Severity.CONFLICT, Reason.CONFLICTS_ACTION, other);
            }
            if (c == Reason.CONFLICTS_SHIFT_REVERSE && shiftConflictAction == null) {
                shiftConflictAction = other;
            }
        }
        if (shiftConflictAction != null) {
            return new ValidationResult(Severity.CONFLICT, Reason.CONFLICTS_SHIFT_REVERSE, shiftConflictAction);
        }

        if (isCommonLinuxShortcut(chord)) {
            return new ValidationResult(Severity.WARN, Reason.COMMON_LINUX_SHORTCUT, null);
        }

        return ValidationResult.OK_RESULT;
    }

    /**
     * Packs up to {@link KeyBridgeLogic#MAX_CUSTOM_RULES} configured host shortcuts from
     * {@link Action#values()} for KeyBridge companion IPC, skipping disabled or invalid chords.
     */
    public static int[] packCustomRules(Config cfg) {
        Config effective = cfg != null ? cfg : Config.DEFAULT;
        int[] tmp = new int[KeyBridgeLogic.MAX_CUSTOM_RULES];
        int count = 0;
        for (Action action : Action.values()) {
            if (count >= KeyBridgeLogic.MAX_CUSTOM_RULES) break;
            KeyChord chord = effective.chordFor(action);
            if (chord == null || chord.isDisabled()) continue;
            int kc = KeyBridgeLogic.evdevToAndroidKeyCode(chord.evdev);
            if (kc <= 0 || KeyBridgeLogic.isPermanentSystemKey(kc)) continue;
            int mods = 0;
            if ((chord.mods & MOD_SHIFT) != 0) mods |= KeyBridgeLogic.RULE_MOD_SHIFT;
            if ((chord.mods & MOD_CTRL) != 0)  mods |= KeyBridgeLogic.RULE_MOD_CTRL;
            if ((chord.mods & MOD_ALT) != 0)   mods |= KeyBridgeLogic.RULE_MOD_ALT;
            if ((chord.mods & MOD_SUPER) != 0) mods |= KeyBridgeLogic.RULE_MOD_META;
            int packed = KeyBridgeLogic.packRule(kc, mods, action.supportsShiftReverse);
            if (packed == 0) continue;
            boolean dup = false;
            for (int i = 0; i < count; i++) {
                if (tmp[i] == packed) {
                    dup = true;
                    break;
                }
            }
            if (!dup) tmp[count++] = packed;
        }
        int[] out = new int[count];
        System.arraycopy(tmp, 0, out, 0, count);
        return out;
    }

    public static final class Config {
        private static final Action[] ACTIONS_BY_ID;
        private static final RemapSlot[] SLOTS_BY_SRC;

        static {
            Action[] sortedActions = Action.values().clone();
            Arrays.sort(sortedActions, new Comparator<Action>() {
                @Override
                public int compare(Action a, Action b) {
                    return a.id.compareTo(b.id);
                }
            });
            ACTIONS_BY_ID = sortedActions;

            RemapSlot[] sortedSlots = RemapSlot.values().clone();
            Arrays.sort(sortedSlots, new Comparator<RemapSlot>() {
                @Override
                public int compare(RemapSlot a, RemapSlot b) {
                    return Integer.compare(a.srcEvdev, b.srcEvdev);
                }
            });
            SLOTS_BY_SRC = sortedSlots;
        }

        public static final Config DEFAULT = new Config(defaultActionChords(), defaultRemapTargets());

        private final KeyChord[] actionChords;
        private final int[] remapTargets;

        private Config(KeyChord[] actionChords, int[] remapTargets) {
            this.actionChords = actionChords;
            this.remapTargets = remapTargets;
        }

        private static KeyChord[] defaultActionChords() {
            Action[] actions = Action.values();
            KeyChord[] chords = new KeyChord[actions.length];
            for (int i = 0; i < actions.length; i++) {
                chords[i] = actions[i].defaultChord;
            }
            return chords;
        }

        private static int[] defaultRemapTargets() {
            RemapSlot[] slots = RemapSlot.values();
            int[] targets = new int[slots.length];
            for (int i = 0; i < slots.length; i++) {
                targets[i] = slots[i].srcEvdev;
            }
            return targets;
        }

        private static Config fromArrays(KeyChord[] chords, int[] remaps) {
            boolean allDefault = true;
            Action[] actions = Action.values();
            for (int i = 0; i < actions.length; i++) {
                if (!chords[i].equals(actions[i].defaultChord)) {
                    allDefault = false;
                    break;
                }
            }
            if (allDefault) {
                RemapSlot[] slots = RemapSlot.values();
                for (int i = 0; i < slots.length; i++) {
                    if (remaps[i] != slots[i].srcEvdev) {
                        allDefault = false;
                        break;
                    }
                }
            }
            return allDefault ? DEFAULT : new Config(chords, remaps);
        }

        public KeyChord chordFor(Action action) {
            if (action == null) return KeyChord.DISABLED;
            return actionChords[action.ordinal()];
        }

        public int remapFor(int srcEvdev) {
            RemapSlot slot = RemapSlot.bySrcEvdev(srcEvdev);
            if (slot == null) return srcEvdev;
            return remapTargets[slot.ordinal()];
        }

        public boolean isRemapped(int srcEvdev) {
            return remapFor(srcEvdev) != srcEvdev;
        }

        public boolean hasAnyCapsLockRemapTarget() {
            RemapSlot[] slots = RemapSlot.values();
            for (int i = 0; i < slots.length; i++) {
                if (slots[i].srcEvdev != EVDEV_CAPS_LOCK && remapTargets[i] == EVDEV_CAPS_LOCK) {
                    return true;
                }
            }
            return false;
        }

        public int customCount() {
            int count = 0;
            Action[] actions = Action.values();
            for (int i = 0; i < actions.length; i++) {
                if (!actionChords[i].equals(actions[i].defaultChord)) count++;
            }
            RemapSlot[] slots = RemapSlot.values();
            for (int i = 0; i < slots.length; i++) {
                if (remapTargets[i] != slots[i].srcEvdev) count++;
            }
            return count;
        }

        public boolean isDefault() {
            return customCount() == 0;
        }

        public Config withAction(Action action, KeyChord chord) {
            if (action == null) return this;
            KeyChord effective = chord != null ? chord : action.defaultChord;
            if (actionChords[action.ordinal()].equals(effective)) return this;
            KeyChord[] next = actionChords.clone();
            next[action.ordinal()] = effective;
            return fromArrays(next, remapTargets);
        }

        public Config withActionReplacingConflict(Action action, KeyChord chord) {
            if (action == null) return this;
            KeyChord effective = chord != null ? chord : action.defaultChord;
            KeyChord[] next = actionChords.clone();
            if (!effective.isDisabled()) {
                for (Action other : Action.values()) {
                    if (other == action) continue;
                    if (conflictBetween(action, effective, other, next[other.ordinal()]) != Reason.NONE) {
                        next[other.ordinal()] = KeyChord.DISABLED;
                    }
                }
            }
            next[action.ordinal()] = effective;
            return fromArrays(next, remapTargets);
        }

        public Config withRemap(int srcEvdev, int dstEvdev) {
            RemapSlot slot = RemapSlot.bySrcEvdev(srcEvdev);
            if (slot == null || !slot.isAllowedTarget(dstEvdev)) return this;
            if (remapTargets[slot.ordinal()] == dstEvdev) return this;
            int[] next = remapTargets.clone();
            next[slot.ordinal()] = dstEvdev;
            return fromArrays(actionChords, next);
        }

        public String encode() {
            if (isDefault()) return "";
            List<String> segments = new ArrayList<>();
            segments.add(FORMAT_VERSION);
            for (Action a : ACTIONS_BY_ID) {
                KeyChord c = actionChords[a.ordinal()];
                if (!c.equals(a.defaultChord)) {
                    segments.add("h:" + a.id + "=" + c.encodeToken());
                }
            }
            for (RemapSlot s : SLOTS_BY_SRC) {
                int dst = remapTargets[s.ordinal()];
                if (dst != s.srcEvdev) {
                    segments.add("r:" + s.srcEvdev + "=" + dst);
                }
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segments.size(); i++) {
                if (i > 0) sb.append(';');
                sb.append(segments.get(i));
            }
            return sb.toString();
        }

        public static Config decode(String raw) {
            if (raw == null) return DEFAULT;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return DEFAULT;

            String[] parts = trimmed.split(";");
            if (parts.length == 0 || !FORMAT_VERSION.equals(parts[0].trim())) {
                return DEFAULT;
            }

            KeyChord[] chords = defaultActionChords();
            int[] remaps = defaultRemapTargets();

            for (int i = 1; i < parts.length; i++) {
                String seg = parts[i].trim();
                if (seg.isEmpty()) continue;
                int eq = seg.indexOf('=');
                if (eq <= 0 || eq >= seg.length() - 1) continue;
                String lhs = seg.substring(0, eq).trim();
                String rhs = seg.substring(eq + 1).trim();

                if (lhs.startsWith("h:")) {
                    String actionId = lhs.substring(2).trim();
                    Action action = Action.byId(actionId);
                    if (action == null) continue;
                    KeyChord decoded = KeyChord.decodeToken(rhs);
                    if (decoded == null) continue;
                    if (hardErrorForChord(decoded) != Reason.NONE) continue;
                    chords[action.ordinal()] = decoded;
                } else if (lhs.startsWith("r:")) {
                    String srcStr = lhs.substring(2).trim();
                    Integer src = parseSignedInt(srcStr);
                    Integer dst = parseSignedInt(rhs);
                    if (src == null || dst == null) continue;
                    RemapSlot slot = RemapSlot.bySrcEvdev(src);
                    if (slot == null || !slot.isAllowedTarget(dst)) continue;
                    remaps[slot.ordinal()] = dst;
                }
                /* Unknown segment prefixes are intentionally ignored for forward compatibility. */
            }
            return fromArrays(chords, remaps);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Config)) return false;
            Config other = (Config) o;
            return Arrays.equals(actionChords, other.actionChords)
                && Arrays.equals(remapTargets, other.remapTargets);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(actionChords) + Arrays.hashCode(remapTargets);
        }

        @Override
        public String toString() {
            String enc = encode();
            return enc.isEmpty() ? "Config{DEFAULT}" : "Config{" + enc + "}";
        }
    }

    public static final class EvalResult {
        public enum Kind {
            FORWARD,
            HOST_ACTION,
            SWALLOW
        }

        private static final EvalResult SWALLOW_RESULT =
            new EvalResult(Kind.SWALLOW, null, false, 0, 0, 0, false);

        public final Kind kind;
        public final Action action;
        public final boolean reverse;
        public final int evdev;
        public final int depressedMods;
        public final int lockedMods;
        public final boolean consumeVirtualOneShot;

        private EvalResult(
                Kind kind,
                Action action,
                boolean reverse,
                int evdev,
                int depressedMods,
                int lockedMods,
                boolean consumeVirtualOneShot) {
            this.kind = kind;
            this.action = action;
            this.reverse = reverse;
            this.evdev = evdev;
            this.depressedMods = depressedMods;
            this.lockedMods = lockedMods;
            this.consumeVirtualOneShot = consumeVirtualOneShot;
        }

        public static EvalResult forward(int evdev, int depressedMods, int lockedMods, boolean consumeVirtualOneShot) {
            return new EvalResult(Kind.FORWARD, null, false, evdev, depressedMods, lockedMods, consumeVirtualOneShot);
        }

        public static EvalResult hostAction(Action action, boolean reverse, boolean consumeVirtualOneShot) {
            return new EvalResult(Kind.HOST_ACTION, action, reverse, 0, 0, 0, consumeVirtualOneShot);
        }

        public static EvalResult swallow() {
            return SWALLOW_RESULT;
        }

        @Override
        public String toString() {
            if (kind == Kind.SWALLOW) return "EvalResult{SWALLOW}";
            if (kind == Kind.HOST_ACTION) {
                return "EvalResult{HOST_ACTION," + action + ",rev=" + reverse + ",consume=" + consumeVirtualOneShot + "}";
            }
            return "EvalResult{FORWARD,evdev=" + evdev + ",dep=" + depressedMods
                + ",lock=" + lockedMods + ",consume=" + consumeVirtualOneShot + "}";
        }
    }

    public static final class RuntimeState {
        private static final int CAP = 16;

        private final int[] pressedRaw = new int[CAP];
        private final int[] pressedEmitted = new int[CAP];
        private int pressedCount = 0;

        private final int[] swallowedRaw = new int[CAP];
        private int swallowedCount = 0;

        private boolean syntheticCapsLock = false;

        public void reset() {
            pressedCount = 0;
            swallowedCount = 0;
        }

        public void resetGuestPressed() {
            int keep = 0;
            for (int i = 0; i < pressedCount; i++) {
                if (pressedEmitted[i] != pressedRaw[i] && modifierBitForEvdev(pressedEmitted[i]) != 0) {
                    pressedRaw[keep] = pressedRaw[i];
                    pressedEmitted[keep] = pressedEmitted[i];
                    keep++;
                }
            }
            pressedCount = keep;
        }

        public boolean hasSwallowed(int rawEvdev) {
            return rawEvdev > 0 && isSwallowed(rawEvdev);
        }

        private int indexOfPressed(int rawEvdev) {
            for (int i = 0; i < pressedCount; i++) {
                if (pressedRaw[i] == rawEvdev) return i;
            }
            return -1;
        }

        private void recordPressed(int rawEvdev, int effEvdev) {
            int idx = indexOfPressed(rawEvdev);
            if (idx >= 0) {
                pressedEmitted[idx] = effEvdev;
                return;
            }
            if (pressedCount >= CAP) {
                for (int i = 1; i < pressedCount; i++) {
                    pressedRaw[i - 1] = pressedRaw[i];
                    pressedEmitted[i - 1] = pressedEmitted[i];
                }
                pressedCount = CAP - 1;
            }
            pressedRaw[pressedCount] = rawEvdev;
            pressedEmitted[pressedCount] = effEvdev;
            pressedCount++;
        }

        private int removePressed(int rawEvdev, int fallbackEff) {
            int idx = indexOfPressed(rawEvdev);
            if (idx < 0) return fallbackEff;
            int emitted = pressedEmitted[idx];
            for (int i = idx + 1; i < pressedCount; i++) {
                pressedRaw[i - 1] = pressedRaw[i];
                pressedEmitted[i - 1] = pressedEmitted[i];
            }
            pressedCount--;
            return emitted;
        }

        private boolean isSwallowed(int rawEvdev) {
            for (int i = 0; i < swallowedCount; i++) {
                if (swallowedRaw[i] == rawEvdev) return true;
            }
            return false;
        }

        private void addSwallowed(int rawEvdev) {
            if (isSwallowed(rawEvdev)) return;
            if (swallowedCount >= CAP) {
                for (int i = 1; i < swallowedCount; i++) {
                    swallowedRaw[i - 1] = swallowedRaw[i];
                }
                swallowedCount = CAP - 1;
            }
            swallowedRaw[swallowedCount++] = rawEvdev;
        }

        private void removeSwallowed(int rawEvdev) {
            for (int i = 0; i < swallowedCount; i++) {
                if (swallowedRaw[i] == rawEvdev) {
                    for (int j = i + 1; j < swallowedCount; j++) {
                        swallowedRaw[j - 1] = swallowedRaw[j];
                    }
                    swallowedCount--;
                    return;
                }
            }
        }

        public int computeCurrentEffectiveDepressed(Config config, int rawSideMods) {
            Config cfg = config != null ? config : Config.DEFAULT;
            return computeEffectiveDepressed(cfg, rawSideMods, EVDEV_NONE, EVDEV_NONE);
        }

        public int computeCurrentEffectiveLocked(Config config, int rawLockMods) {
            Config cfg = config != null ? config : Config.DEFAULT;
            return computeEffectiveLocked(cfg, rawLockMods);
        }

        private int computeEffectiveLocked(Config cfg, int rawLockMods) {
            int effLock = rawLockMods & (LOCK_CAPS | LOCK_NUM);
            if (cfg.isRemapped(EVDEV_CAPS_LOCK)) {
                effLock &= ~LOCK_CAPS;
                if (cfg.hasAnyCapsLockRemapTarget() && syntheticCapsLock) {
                    effLock |= LOCK_CAPS;
                }
            } else if (cfg.hasAnyCapsLockRemapTarget()) {
                boolean rawCaps = (effLock & LOCK_CAPS) != 0;
                if (rawCaps ^ syntheticCapsLock) {
                    effLock |= LOCK_CAPS;
                } else {
                    effLock &= ~LOCK_CAPS;
                }
            }
            return effLock;
        }

        private int computeEffectiveDepressed(Config cfg, int rawSideMods, int releasedRaw, int releasedEff) {
            int strippedRaw = rawSideMods;
            for (RemapSlot slot : RemapSlot.values()) {
                if (cfg.isRemapped(slot.srcEvdev)) {
                    strippedRaw &= ~rawSideModBitForEvdev(slot.srcEvdev);
                }
            }
            for (int i = 0; i < pressedCount; i++) {
                if (pressedEmitted[i] != pressedRaw[i]) {
                    strippedRaw &= ~rawSideModBitForEvdev(pressedRaw[i]);
                }
            }
            if (releasedRaw > 0 && releasedEff != releasedRaw) {
                strippedRaw &= ~rawSideModBitForEvdev(releasedRaw);
            }
            int effDep = collapseRawSideMods(strippedRaw);
            for (int i = 0; i < pressedCount; i++) {
                if (pressedEmitted[i] != pressedRaw[i] || cfg.isRemapped(pressedRaw[i])) {
                    effDep |= modifierBitForEvdev(pressedEmitted[i]);
                }
            }
            /* Cross-channel race recovery: if a remapped side modifier's raw bit is already set in
             * rawSideMods (e.g., Tab DOWN arrived via Binder before Right Alt DOWN via InputChannel),
             * synthesize the remapped target modifier bit until its DOWN is tracked in pressedRaw[]. */
            for (RemapSlot slot : RemapSlot.values()) {
                if (cfg.isRemapped(slot.srcEvdev) && slot.srcEvdev != releasedRaw) {
                    int rawBit = rawSideModBitForEvdev(slot.srcEvdev);
                    if (rawBit != 0 && (rawSideMods & rawBit) != 0 && indexOfPressed(slot.srcEvdev) < 0) {
                        effDep |= modifierBitForEvdev(cfg.remapFor(slot.srcEvdev));
                    }
                }
            }
            return effDep;
        }

        private static EvalResult matchHostAction(
                Config cfg,
                int effEvdev,
                int effDep,
                int virtualMods,
                int contextFlags) {
            if (effEvdev <= 0) return null;
            boolean startMenuOpen = (contextFlags & CTX_START_MENU_OPEN) != 0;
            for (Action action : Action.values()) {
                KeyChord chord = cfg.chordFor(action);
                if (chord.isDisabled() || chord.evdev != effEvdev) continue;
                if (!action.scope.isActive(contextFlags)) continue;
                if (startMenuOpen && !action.activeWhenStartMenuOpen) continue;

                int activeMods = effDep & MOD_MASK;
                if (action.allowVirtualMods) {
                    activeMods |= (virtualMods & MOD_MASK);
                }
                if (activeMods == chord.mods) {
                    return EvalResult.hostAction(action, false, action.allowVirtualMods);
                }
                if (action.supportsShiftReverse
                        && (chord.mods & MOD_SHIFT) == 0
                        && activeMods == (chord.mods | MOD_SHIFT)) {
                    return EvalResult.hostAction(action, true, action.allowVirtualMods);
                }
            }
            return null;
        }

        public EvalResult evaluate(
                Config config,
                int rawEvdev,
                boolean isDown,
                int repeatCount,
                int rawSideMods,
                int rawLockMods,
                int virtualMods,
                int contextFlags) {
            return evaluateInternal(
                config, rawEvdev, isDown, repeatCount, rawSideMods, rawLockMods,
                virtualMods, contextFlags, true);
        }

        public EvalResult evaluateRemapOnly(
                Config config,
                int rawEvdev,
                boolean isDown,
                int repeatCount,
                int rawSideMods,
                int rawLockMods) {
            return evaluateInternal(
                config, rawEvdev, isDown, repeatCount, rawSideMods, rawLockMods,
                0, 0, false);
        }

        private EvalResult evaluateInternal(
                Config config,
                int rawEvdev,
                boolean isDown,
                int repeatCount,
                int rawSideMods,
                int rawLockMods,
                int virtualMods,
                int contextFlags,
                boolean matchHostActions) {
            Config cfg = config != null ? config : Config.DEFAULT;
            if (rawEvdev <= 0) return EvalResult.swallow();

            /* 1. Client handles repeats via wl_keyboard.repeat_info; swallow host/guest repeats. */
            if (isDown && repeatCount > 0) {
                return EvalResult.swallow();
            }

            /* 2. Swallow key-up of any key previously consumed by a host action. */
            if (matchHostActions && !isDown && isSwallowed(rawEvdev)) {
                removeSwallowed(rawEvdev);
                removePressed(rawEvdev, EVDEV_NONE);
                return EvalResult.swallow();
            }

            /* 3. Resolve effective evdev with pair-locking across mid-press config reloads. */
            int effEvdev;
            if (isDown) {
                if (matchHostActions) removeSwallowed(rawEvdev);
                effEvdev = cfg.remapFor(rawEvdev);
                recordPressed(rawEvdev, effEvdev);
                if (rawEvdev != EVDEV_CAPS_LOCK && effEvdev == EVDEV_CAPS_LOCK) {
                    syntheticCapsLock = !syntheticCapsLock;
                }
            } else {
                effEvdev = removePressed(rawEvdev, cfg.remapFor(rawEvdev));
            }

            /* 4. Reconstruct effective XKB depressed modifiers after per-side remaps. */
            int effDep = computeEffectiveDepressed(
                cfg,
                rawSideMods,
                isDown ? EVDEV_NONE : rawEvdev,
                isDown ? EVDEV_NONE : effEvdev
            );

            /* 5. Reconstruct effective lock mask (stripping/synthesizing CapsLock as configured). */
            int effLock = computeEffectiveLocked(cfg, rawLockMods);

            /* 6. Match host actions on initial key-down using remapped effective evdev & modifiers. */
            if (matchHostActions && isDown && repeatCount == 0 && effEvdev > 0) {
                EvalResult hostMatch = matchHostAction(cfg, effEvdev, effDep, virtualMods, contextFlags);
                if (hostMatch != null) {
                    removePressed(rawEvdev, EVDEV_NONE);
                    addSwallowed(rawEvdev);
                    return hostMatch;
                }
            }

            /* 7. Swallow keys explicitly disabled via remap. */
            if (effEvdev == EVDEV_DISABLED) {
                return EvalResult.swallow();
            }

            /* 8. Forward remapped/normalized key event to Wayland guest. */
            return EvalResult.forward(effEvdev, effDep, effLock, !isDown && !isModifierEvdev(effEvdev));
        }

        public EvalResult evaluateModalStartMenu(
                Config config,
                int rawEvdev,
                boolean isDown,
                int repeatCount,
                int rawSideMods,
                int rawLockMods,
                int virtualMods,
                int contextFlags) {
            if (rawEvdev <= 0) return null;
            Config cfg = config != null ? config : Config.DEFAULT;

            /* 1. Swallow trailing repeats/UP of the chord that opened the Start Menu. */
            if (isSwallowed(rawEvdev)) {
                if (isDown && repeatCount > 0) {
                    return EvalResult.swallow();
                }
                if (!isDown) {
                    removeSwallowed(rawEvdev);
                    removePressed(rawEvdev, EVDEV_NONE);
                    return EvalResult.swallow();
                }
                /* Fresh initial DOWN after a missed UP: clear stale swallow entry and evaluate normally. */
                removeSwallowed(rawEvdev);
            }

            /* 2. Track remapped modifier keys held during modal so e.g. CapsLock(->Ctrl)+Alt+Space closes it. */
            int effEvdev;
            if (isDown) {
                effEvdev = cfg.remapFor(rawEvdev);
                if (repeatCount == 0 && effEvdev != rawEvdev && modifierBitForEvdev(effEvdev) != 0) {
                    recordPressed(rawEvdev, effEvdev);
                }
            } else {
                removePressed(rawEvdev, EVDEV_NONE);
                return null;
            }

            /* 3. Only intercept EXT_START_MENU on initial key-down to close the modal cleanly. */
            if (repeatCount == 0 && effEvdev > 0) {
                int effDep = computeEffectiveDepressed(cfg, rawSideMods, EVDEV_NONE, EVDEV_NONE);
                EvalResult hostMatch = matchHostAction(
                    cfg, effEvdev, effDep, virtualMods, contextFlags | CTX_START_MENU_OPEN);
                if (hostMatch != null && hostMatch.action == Action.EXT_START_MENU) {
                    removePressed(rawEvdev, EVDEV_NONE);
                    addSwallowed(rawEvdev);
                    return hostMatch;
                }
            }
            return null;
        }

        public boolean shouldForcePreIme(
                Config config,
                int rawEvdev,
                int rawSideMods,
                int virtualMods,
                int contextFlags) {
            if (rawEvdev <= 0) return false;
            Config cfg = config != null ? config : Config.DEFAULT;
            if (cfg.isRemapped(rawEvdev)) return true;
            if (isSwallowed(rawEvdev)) return true;
            int idx = indexOfPressed(rawEvdev);
            if (idx >= 0 && pressedEmitted[idx] != rawEvdev) return true;

            int effEvdev = cfg.remapFor(rawEvdev);
            if (effEvdev <= 0) return false;
            int effDep = computeEffectiveDepressed(cfg, rawSideMods, EVDEV_NONE, EVDEV_NONE);
            if (((effDep | (virtualMods & MOD_MASK)) & (MOD_CTRL | MOD_ALT | MOD_SUPER)) != 0) {
                return true;
            }
            return matchHostAction(cfg, effEvdev, effDep, virtualMods, contextFlags) != null;
        }
    }
}
