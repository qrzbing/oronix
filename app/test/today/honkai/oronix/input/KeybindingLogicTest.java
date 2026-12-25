package today.honkai.oronix.input;

import java.util.List;
import today.honkai.oronix.input.KeybindingLogic.Action;
import today.honkai.oronix.input.KeybindingLogic.Config;
import today.honkai.oronix.input.KeybindingLogic.EvalResult;
import today.honkai.oronix.input.KeybindingLogic.KeyChord;
import today.honkai.oronix.input.KeybindingLogic.Reason;
import today.honkai.oronix.input.KeybindingLogic.RemapSlot;
import today.honkai.oronix.input.KeybindingLogic.RuntimeState;
import today.honkai.oronix.input.KeybindingLogic.Scope;
import today.honkai.oronix.input.KeybindingLogic.Severity;
import today.honkai.oronix.input.KeybindingLogic.ValidationResult;

public final class KeybindingLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testConstantsAndModels() {
        check(KeybindingLogic.MOD_SHIFT == 0x01, "MOD_SHIFT is 0x01");
        check(KeybindingLogic.MOD_CTRL == 0x04, "MOD_CTRL is 0x04");
        check(KeybindingLogic.MOD_ALT == 0x08, "MOD_ALT is 0x08");
        check(KeybindingLogic.MOD_SUPER == 0x40, "MOD_SUPER is 0x40");
        check(KeybindingLogic.MOD_MASK == 0x4D, "MOD_MASK is 0x4D");
        check(KeybindingLogic.LOCK_CAPS == 2, "LOCK_CAPS is 2");
        check(KeybindingLogic.LOCK_NUM == 16, "LOCK_NUM is 16");

        /* Scope activation rules */
        check(!Scope.POINTER_LOCKED_ONLY.isActive(0), "POINTER_LOCKED_ONLY inactive at 0");
        check(Scope.POINTER_LOCKED_ONLY.isActive(KeybindingLogic.CTX_POINTER_LOCKED),
            "POINTER_LOCKED_ONLY active when locked");
        check(!Scope.POINTER_LOCKED_ONLY.isActive(
            KeybindingLogic.CTX_POINTER_LOCKED | KeybindingLogic.CTX_START_MENU_OPEN),
            "POINTER_LOCKED_ONLY inactive when start menu open");
        check(!Scope.EXTERNAL_ONLY.isActive(0), "EXTERNAL_ONLY inactive on local");
        check(Scope.EXTERNAL_ONLY.isActive(KeybindingLogic.CTX_EXTERNAL_DISPLAY),
            "EXTERNAL_ONLY active on external");
        check(Scope.EXTERNAL_ONLY.isActive(
            KeybindingLogic.CTX_EXTERNAL_DISPLAY | KeybindingLogic.CTX_START_MENU_OPEN),
            "EXTERNAL_ONLY stays active with start menu open");
        check(Scope.GLOBAL_WAYLAND.isActive(0), "GLOBAL_WAYLAND always active");

        /* Action defaults & presets */
        check(Action.byId("unlock_pointer") == Action.UNLOCK_POINTER, "byId unlock_pointer");
        check(Action.byId("ext_cycle_win") == Action.EXT_CYCLE_WINDOW, "byId ext_cycle_win");
        check(Action.byId("ext_start_menu") == Action.EXT_START_MENU, "byId ext_start_menu");
        check(Action.byId("toggle_ime") == Action.TOGGLE_IME, "byId toggle_ime");
        check(Action.byId("missing") == null && Action.byId(null) == null, "byId unknown/null");

        check(Action.UNLOCK_POINTER.defaultChord.equals(KeyChord.of(
            KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_G)),
            "UNLOCK_POINTER default Ctrl+Alt+G");
        check(Action.UNLOCK_POINTER.defaultChord.format().equals("Ctrl+Alt+G"), "format Ctrl+Alt+G");
        check(!Action.UNLOCK_POINTER.supportsShiftReverse && !Action.UNLOCK_POINTER.allowVirtualMods
            && !Action.UNLOCK_POINTER.activeWhenStartMenuOpen, "UNLOCK_POINTER flags");
        List<KeyChord> unlockPresets = Action.UNLOCK_POINTER.presets();
        check(unlockPresets.size() == 3, "UNLOCK_POINTER has 3 presets");
        check(unlockPresets.get(0).format().equals("Ctrl+Alt+G"), "unlock preset 0");
        check(unlockPresets.get(1).format().equals("Ctrl+Alt+U"), "unlock preset 1");
        check(unlockPresets.get(2).format().equals("Ctrl+Alt+Backspace"), "unlock preset 2");

        check(Action.EXT_CYCLE_WINDOW.defaultChord.equals(KeyChord.of(
            KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_TAB)),
            "EXT_CYCLE_WINDOW default Alt+Tab");
        check(Action.EXT_CYCLE_WINDOW.supportsShiftReverse && Action.EXT_CYCLE_WINDOW.allowVirtualMods
            && !Action.EXT_CYCLE_WINDOW.activeWhenStartMenuOpen, "EXT_CYCLE_WINDOW flags");
        List<KeyChord> cyclePresets = Action.EXT_CYCLE_WINDOW.presets();
        check(cyclePresets.size() == 3, "EXT_CYCLE_WINDOW has 3 presets");
        check(cyclePresets.get(0).format().equals("Alt+`"), "cycle preset 0 Alt+`");
        check(cyclePresets.get(1).format().equals("Ctrl+Alt+Tab"), "cycle preset 1 Ctrl+Alt+Tab");
        check(cyclePresets.get(2).format().equals("Alt+Tab"), "cycle preset 2 Alt+Tab");

        check(Action.EXT_START_MENU.defaultChord.equals(KeyChord.of(
            KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_SPACE)),
            "EXT_START_MENU default Ctrl+Alt+Space");
        check(!Action.EXT_START_MENU.supportsShiftReverse && Action.EXT_START_MENU.allowVirtualMods
            && Action.EXT_START_MENU.activeWhenStartMenuOpen, "EXT_START_MENU flags");
        List<KeyChord> menuPresets = Action.EXT_START_MENU.presets();
        check(menuPresets.size() == 3, "EXT_START_MENU has 3 presets");
        check(menuPresets.get(0).format().equals("Ctrl+Alt+Space"), "menu preset 0");
        check(menuPresets.get(1).format().equals("Ctrl+Alt+M"), "menu preset 1");
        check(menuPresets.get(2).format().equals("Alt+Space"), "menu preset 2");

        check(Action.TOGGLE_IME.scope == Scope.GLOBAL_WAYLAND, "TOGGLE_IME scope GLOBAL_WAYLAND");
        check(Action.TOGGLE_IME.defaultChord.isDisabled(), "TOGGLE_IME default disabled");
        check(!Action.TOGGLE_IME.supportsShiftReverse && !Action.TOGGLE_IME.allowVirtualMods
            && !Action.TOGGLE_IME.activeWhenStartMenuOpen, "TOGGLE_IME flags");
        List<KeyChord> imePresets = Action.TOGGLE_IME.presets();
        check(imePresets.size() == 3, "TOGGLE_IME has 3 presets");
        check(imePresets.get(0).format().equals("Ctrl+Alt+K"), "ime preset 0 Ctrl+Alt+K");
        check(imePresets.get(1).format().equals("Ctrl+Alt+I"), "ime preset 1 Ctrl+Alt+I");
        check(imePresets.get(2).format().equals("Ctrl+Alt+O"), "ime preset 2 Ctrl+Alt+O");

        boolean threw = false;
        try {
            unlockPresets.add(KeyChord.DISABLED);
        } catch (UnsupportedOperationException expected) {
            threw = true;
        }
        check(threw, "presets() list is unmodifiable");

        /* RemapSlot metadata & defensive copy */
        check(RemapSlot.values().length == 5, "5 curated RemapSlots");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_CAPS_LOCK) == RemapSlot.CAPS_LOCK, "slot CAPS_LOCK");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_ALT_R) == RemapSlot.RIGHT_ALT, "slot RIGHT_ALT");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_CTRL_R) == RemapSlot.RIGHT_CTRL, "slot RIGHT_CTRL");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_ESC) == RemapSlot.ESC, "slot ESC");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_GRAVE) == RemapSlot.GRAVE, "slot GRAVE");
        check(RemapSlot.bySrcEvdev(KeybindingLogic.EVDEV_G) == null, "unlisted key has no RemapSlot");

        int[] copy = RemapSlot.CAPS_LOCK.allowedTargets();
        copy[0] = 999;
        check(RemapSlot.CAPS_LOCK.allowedTargets()[0] == KeybindingLogic.EVDEV_CAPS_LOCK,
            "allowedTargets returns defensive copy");
        check(RemapSlot.CAPS_LOCK.isAllowedTarget(KeybindingLogic.EVDEV_DISABLED), "CapsLock allows DISABLED");
        check(!RemapSlot.GRAVE.isAllowedTarget(KeybindingLogic.EVDEV_DISABLED), "Grave disallows DISABLED");
        check(RemapSlot.RIGHT_ALT.isAllowedTarget(KeybindingLogic.EVDEV_META_L), "RightAlt allows META_L");
        check(!RemapSlot.RIGHT_ALT.isAllowedTarget(KeybindingLogic.EVDEV_CTRL_L), "RightAlt disallows CTRL_L");
    }

    private static void testLabelsAndKeyChordCodec() {
        check(KeybindingLogic.evdevLabel(KeybindingLogic.EVDEV_ESC).equals("Esc"), "label Esc");
        check(KeybindingLogic.evdevLabel(2).equals("1") && KeybindingLogic.evdevLabel(11).equals("0"), "label digits");
        check(KeybindingLogic.evdevLabel(14).equals("Backspace"), "label Backspace");
        check(KeybindingLogic.evdevLabel(15).equals("Tab"), "label Tab");
        check(KeybindingLogic.evdevLabel(34).equals("G"), "label G");
        check(KeybindingLogic.evdevLabel(41).equals("`"), "label `");
        check(KeybindingLogic.evdevLabel(43).equals("\\"), "label \\");
        check(KeybindingLogic.evdevLabel(57).equals("Space"), "label Space");
        check(KeybindingLogic.evdevLabel(58).equals("CapsLock"), "label CapsLock");
        check(KeybindingLogic.evdevLabel(59).equals("F1") && KeybindingLogic.evdevLabel(68).equals("F10"), "label F1..F10");
        check(KeybindingLogic.evdevLabel(87).equals("F11") && KeybindingLogic.evdevLabel(88).equals("F12"), "label F11..F12");
        check(KeybindingLogic.evdevLabel(102).equals("Home") && KeybindingLogic.evdevLabel(111).equals("Delete"), "label nav");
        check(KeybindingLogic.evdevLabel(119).equals("Pause") && KeybindingLogic.evdevLabel(139).equals("Menu"), "label Pause/Menu");
        check(KeybindingLogic.evdevLabel(125).equals("Left Super") && KeybindingLogic.evdevLabel(126).equals("Right Super"), "label Super");
        check(KeybindingLogic.evdevLabel(82).equals("Num 0") && KeybindingLogic.evdevLabel(96).equals("Num Enter"), "label numpad");
        check(KeybindingLogic.evdevLabel(222).equals("Key#222"), "label fallback");

        /* Modifier & standalone checks */
        int[] mods = {29, 42, 54, 56, 58, 69, 97, 100, 125, 126};
        for (int m : mods) {
            check(KeybindingLogic.isModifierEvdev(m), "evdev " + m + " is modifier");
        }
        check(!KeybindingLogic.isModifierEvdev(KeybindingLogic.EVDEV_ESC), "Esc is not modifier");
        check(!KeybindingLogic.isModifierEvdev(KeybindingLogic.EVDEV_G), "G is not modifier");

        for (int f = 59; f <= 68; f++) {
            check(KeybindingLogic.isStandaloneAllowedHostEvdev(f), "F-key " + f + " standalone allowed");
        }
        check(KeybindingLogic.isStandaloneAllowedHostEvdev(87), "F11 standalone allowed");
        check(KeybindingLogic.isStandaloneAllowedHostEvdev(88), "F12 standalone allowed");
        check(KeybindingLogic.isStandaloneAllowedHostEvdev(KeybindingLogic.EVDEV_PAUSE), "Pause standalone allowed");
        check(KeybindingLogic.isStandaloneAllowedHostEvdev(KeybindingLogic.EVDEV_MENU), "Menu standalone allowed");
        check(!KeybindingLogic.isStandaloneAllowedHostEvdev(KeybindingLogic.EVDEV_ESC), "Esc not standalone allowed");
        check(!KeybindingLogic.isStandaloneAllowedHostEvdev(KeybindingLogic.EVDEV_G), "G not standalone allowed");

        /* KeyChord normalization & token codec */
        check(KeyChord.of(KeybindingLogic.MOD_CTRL, 0) == KeyChord.DISABLED, "evdev 0 -> DISABLED");
        check(KeyChord.of(KeybindingLogic.MOD_CTRL, -5) == KeyChord.DISABLED, "evdev < 0 -> DISABLED");
        check(KeyChord.DISABLED.isDisabled() && KeyChord.DISABLED.mods == 0 && KeyChord.DISABLED.evdev == 0,
            "DISABLED invariants");
        check(KeyChord.DISABLED.format().equals(""), "DISABLED formats to empty");
        check(KeyChord.DISABLED.encodeToken().equals("off"), "DISABLED encodes to off");

        KeyChord masked = KeyChord.of(0xFFFF, 88);
        check(masked.mods == KeybindingLogic.MOD_MASK && masked.evdev == 88, "mods masked to MOD_MASK");
        check(KeyChord.of(0, 88).format().equals("F12"), "standalone F12 format");
        check(KeyChord.of(0, 88).encodeToken().equals("88"), "standalone F12 token");
        check(KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, 34).encodeToken().equals("C+A+34"),
            "canonical C+A+34");
        check(KeyChord.of(KeybindingLogic.MOD_MASK, 15).encodeToken().equals("C+A+S+M+15"),
            "canonical C+A+S+M order");

        check(KeyChord.decodeToken("off").equals(KeyChord.DISABLED), "decode off");
        check(KeyChord.decodeToken("OFF").equals(KeyChord.DISABLED), "decode OFF");
        check(KeyChord.decodeToken("C+A+34").equals(KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, 34)),
            "decode C+A+34");
        check(KeyChord.decodeToken("a+c+34").equals(KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, 34)),
            "decode lowercase reordered a+c+34");
        check(KeyChord.decodeToken("m+s+a+c+15").equals(KeyChord.of(KeybindingLogic.MOD_MASK, 15)),
            "decode all 4 mods reversed");
        check(KeyChord.decodeToken("88").equals(KeyChord.of(0, 88)), "decode bare 88");

        /* Malformed / out-of-range tokens rejected */
        String[] badTokens = {
            null, "", "   ", "0", "-1", "256", "999", "C+", "+34", "C++34",
            "X+34", "CA+34", "Ctrl+34", "C+abc", "C+34+1", "C+0", "C+256", "C+-5"
        };
        for (String bad : badTokens) {
            check(KeyChord.decodeToken(bad) == null, "reject malformed token: " + bad);
        }
    }

    private static void testConfigDeltaSerializationAndForwardCompat() {
        check(Config.DEFAULT.isDefault(), "DEFAULT isDefault");
        check(Config.DEFAULT.customCount() == 0, "DEFAULT customCount 0");
        check(Config.DEFAULT.encode().equals(""), "DEFAULT encodes to empty string");
        check(!Config.DEFAULT.hasAnyCapsLockRemapTarget(), "DEFAULT has no CapsLock remap target");
        check(Config.decode(null).equals(Config.DEFAULT), "decode null -> DEFAULT");
        check(Config.decode("").equals(Config.DEFAULT), "decode empty -> DEFAULT");
        check(Config.decode("   ").equals(Config.DEFAULT), "decode blank -> DEFAULT");
        check(Config.decode("v2;r:58=1").equals(Config.DEFAULT), "unsupported version -> DEFAULT");
        check(Config.decode("garbage").equals(Config.DEFAULT), "garbage -> DEFAULT");

        /* Delta encoding & canonical sort order */
        Config c = Config.DEFAULT
            .withAction(Action.UNLOCK_POINTER, KeyChord.DISABLED)
            .withAction(Action.EXT_CYCLE_WINDOW, KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_GRAVE))
            .withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_META_L)
            .withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_ESC)
            .withRemap(KeybindingLogic.EVDEV_ESC, KeybindingLogic.EVDEV_CAPS_LOCK);

        check(!c.isDefault(), "modified config not default");
        check(c.customCount() == 5, "customCount == 5");
        check(c.hasAnyCapsLockRemapTarget(), "Esc->CapsLock sets hasAnyCapsLockRemapTarget");
        check(c.remapFor(KeybindingLogic.EVDEV_CAPS_LOCK) == KeybindingLogic.EVDEV_ESC, "single-hop Caps->Esc");
        check(c.remapFor(KeybindingLogic.EVDEV_ESC) == KeybindingLogic.EVDEV_CAPS_LOCK, "single-hop Esc->Caps");
        check(c.remapFor(KeybindingLogic.EVDEV_G) == KeybindingLogic.EVDEV_G, "unmapped key unchanged");

        String enc = c.encode();
        check(enc.equals("v1;h:ext_cycle_win=A+41;h:unlock_pointer=off;r:1=58;r:58=1;r:100=125"),
            "canonical delta encoding: " + enc);
        Config roundTrip = Config.decode(enc);
        check(roundTrip.equals(c), "decode(encode(c)) equals c");

        /* Resetting overrides back to default collapses back to DEFAULT */
        Config reset = c
            .withAction(Action.UNLOCK_POINTER, null)
            .withAction(Action.EXT_CYCLE_WINDOW, Action.EXT_CYCLE_WINDOW.defaultChord)
            .withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_ALT_R)
            .withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CAPS_LOCK)
            .withRemap(KeybindingLogic.EVDEV_ESC, KeybindingLogic.EVDEV_ESC);
        check(reset.isDefault() && reset.encode().equals(""), "restoring defaults returns empty delta");

        /* Invalid remap target ignored by withRemap */
        Config unchanged = Config.DEFAULT
            .withRemap(KeybindingLogic.EVDEV_G, KeybindingLogic.EVDEV_ESC)
            .withRemap(KeybindingLogic.EVDEV_GRAVE, KeybindingLogic.EVDEV_DISABLED);
        check(unchanged.isDefault(), "disallowed remaps ignored");

        /* Forward compatibility & malformed segment resilience */
        String messy = "v1;p:profile_future=1;unknown_seg;h:no_such=C+34;"
            + "h:unlock_pointer=34;h:ext_start_menu=C+29;h:ext_cycle_win=C+158;"
            + "r:58=999;r:abc=1;r:999=1;r:41=-1;"
            + "h:ext_start_menu=88;r:58=-1;;";
        Config decodedMessy = Config.decode(messy);
        check(decodedMessy.chordFor(Action.UNLOCK_POINTER).equals(Action.UNLOCK_POINTER.defaultChord),
            "hard-error bare G skipped on decode");
        check(decodedMessy.chordFor(Action.EXT_CYCLE_WINDOW).equals(Action.EXT_CYCLE_WINDOW.defaultChord),
            "hard-error EVDEV_BACK skipped on decode");
        check(decodedMessy.chordFor(Action.EXT_START_MENU).equals(KeyChord.of(0, 88)),
            "valid standalone F12 applied despite surrounding malformed/future segments");
        check(decodedMessy.remapFor(KeybindingLogic.EVDEV_CAPS_LOCK) == KeybindingLogic.EVDEV_DISABLED,
            "valid CapsLock->Disabled applied");
        check(decodedMessy.remapFor(KeybindingLogic.EVDEV_GRAVE) == KeybindingLogic.EVDEV_GRAVE,
            "invalid Grave->Disabled skipped");

        /* Swapping two actions round-trips cleanly without order-dependent conflict rejection */
        Config swapped = Config.DEFAULT
            .withAction(Action.EXT_CYCLE_WINDOW, Action.EXT_START_MENU.defaultChord)
            .withAction(Action.EXT_START_MENU, Action.EXT_CYCLE_WINDOW.defaultChord);
        check(Config.decode(swapped.encode()).equals(swapped), "swapped actions decode cleanly");
    }

    private static void testValidationAndConflictReplacement() {
        /* Disabling actions */
        ValidationResult r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.UNLOCK_POINTER, KeyChord.DISABLED);
        check(r.severity == Severity.WARN && r.reason == Reason.UNLOCK_DISABLE_CAUTION && r.conflictingAction == null,
            "disabling UNLOCK_POINTER warns UNLOCK_DISABLE_CAUTION");
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.UNLOCK_POINTER, null);
        check(r.severity == Severity.WARN && r.reason == Reason.UNLOCK_DISABLE_CAUTION,
            "null chord for UNLOCK_POINTER warns UNLOCK_DISABLE_CAUTION");
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.EXT_START_MENU, KeyChord.DISABLED);
        check(r.severity == Severity.OK && r.reason == Reason.NONE,
            "disabling EXT_START_MENU is OK");

        /* Hard errors: INVALID_KEY */
        int[] disallowed = {114, 115, 116, 158, 159, 172, 256, 300};
        for (int badEv : disallowed) {
            r = KeybindingLogic.validateHostBinding(
                Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_CTRL, badEv));
            check(r.severity == Severity.ERROR && r.reason == Reason.INVALID_KEY,
                "evdev " + badEv + " rejected as INVALID_KEY");
        }

        /* Hard errors: MODIFIER_ONLY */
        int[] modKeys = {29, 42, 54, 56, 58, 69, 97, 100, 125, 126};
        for (int mk : modKeys) {
            r = KeybindingLogic.validateHostBinding(
                Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_CTRL, mk));
            check(r.severity == Severity.ERROR && r.reason == Reason.MODIFIER_ONLY,
                "modifier evdev " + mk + " rejected as MODIFIER_ONLY");
        }

        /* Hard errors: NEEDS_MODIFIER vs standalone allowlist */
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(0, KeybindingLogic.EVDEV_G));
        check(r.severity == Severity.ERROR && r.reason == Reason.NEEDS_MODIFIER, "bare G needs modifier");
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_SHIFT, KeybindingLogic.EVDEV_G));
        check(r.severity == Severity.ERROR && r.reason == Reason.NEEDS_MODIFIER, "Shift+G needs non-shift modifier");
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_SHIFT, 88));
        check(r.severity == Severity.ERROR && r.reason == Reason.NEEDS_MODIFIER, "Shift+F12 rejected");
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(0, 88));
        check(r.severity == Severity.OK && r.reason == Reason.NONE, "bare F12 allowed");
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(0, KeybindingLogic.EVDEV_PAUSE));
        check(r.severity == Severity.OK && r.reason == Reason.NONE, "bare Pause allowed");
        r = KeybindingLogic.validateHostBinding(Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(0, KeybindingLogic.EVDEV_MENU));
        check(r.severity == Severity.OK && r.reason == Reason.NONE, "bare Menu allowed");

        /* Exact action conflict */
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, Action.UNLOCK_POINTER.defaultChord);
        check(r.severity == Severity.CONFLICT && r.reason == Reason.CONFLICTS_ACTION
            && r.conflictingAction == Action.UNLOCK_POINTER, "exact conflict detected");
        /* Re-binding same action to its own chord is NOT a self-conflict */
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.UNLOCK_POINTER, Action.UNLOCK_POINTER.defaultChord);
        check(r.severity == Severity.OK && r.reason == Reason.NONE, "self binding OK");

        /* Bidirectional Shift-reverse conflicts */
        /* Direction 1: other (EXT_CYCLE_WINDOW = Alt+Tab) supports Shift-reverse; target tries Alt+Shift+Tab */
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU,
            KeyChord.of(KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SHIFT, KeybindingLogic.EVDEV_TAB));
        check(r.severity == Severity.CONFLICT && r.reason == Reason.CONFLICTS_SHIFT_REVERSE
            && r.conflictingAction == Action.EXT_CYCLE_WINDOW,
            "Shift-reverse conflict when other supportsShiftReverse");

        /* Direction 2: other (EXT_START_MENU = Alt+Shift+G); target (EXT_CYCLE_WINDOW) tries Alt+G */
        Config cfgWithShiftMenu = Config.DEFAULT.withAction(
            Action.EXT_START_MENU,
            KeyChord.of(KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SHIFT, KeybindingLogic.EVDEV_G));
        r = KeybindingLogic.validateHostBinding(
            cfgWithShiftMenu, Action.EXT_CYCLE_WINDOW,
            KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_G));
        check(r.severity == Severity.CONFLICT && r.reason == Reason.CONFLICTS_SHIFT_REVERSE
            && r.conflictingAction == Action.EXT_START_MENU,
            "Shift-reverse conflict when target supportsShiftReverse");

        /* Disabled action does not cause conflict */
        Config cycleDisabled = Config.DEFAULT.withAction(Action.EXT_CYCLE_WINDOW, KeyChord.DISABLED);
        r = KeybindingLogic.validateHostBinding(
            cycleDisabled, Action.EXT_START_MENU,
            KeyChord.of(KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SHIFT, KeybindingLogic.EVDEV_TAB));
        check(r.severity == Severity.OK, "disabled action does not conflict");

        /* Common Linux shortcut warnings */
        int[] ctrlKeys = {46, 47, 45, 44, 30, 31, 17, 16, 20, 33, 15};
        for (int ck : ctrlKeys) {
            r = KeybindingLogic.validateHostBinding(
                Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_CTRL, ck));
            check(r.severity == Severity.WARN && r.reason == Reason.COMMON_LINUX_SHORTCUT,
                "Ctrl+" + KeybindingLogic.evdevLabel(ck) + " warns COMMON_LINUX_SHORTCUT");
        }
        int[] ctrlShiftKeys = {46, 47, 44};
        for (int csk : ctrlShiftKeys) {
            r = KeybindingLogic.validateHostBinding(
                Config.DEFAULT, Action.EXT_START_MENU,
                KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_SHIFT, csk));
            check(r.severity == Severity.WARN && r.reason == Reason.COMMON_LINUX_SHORTCUT,
                "Ctrl+Shift+" + KeybindingLogic.evdevLabel(csk) + " warns COMMON_LINUX_SHORTCUT");
        }
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_ALT, 62));
        check(r.severity == Severity.WARN && r.reason == Reason.COMMON_LINUX_SHORTCUT,
            "Alt+F4 warns COMMON_LINUX_SHORTCUT");
        r = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_SUPER, 46));
        check(r.severity == Severity.OK, "Super+C is OK");

        /* withActionReplacingConflict clears exact and Shift-reverse collisions */
        Config replacedExact = Config.DEFAULT.withActionReplacingConflict(
            Action.EXT_START_MENU, Action.UNLOCK_POINTER.defaultChord);
        check(replacedExact.chordFor(Action.EXT_START_MENU).equals(Action.UNLOCK_POINTER.defaultChord),
            "target action updated");
        check(replacedExact.chordFor(Action.UNLOCK_POINTER).isDisabled(),
            "exact conflicting action cleared to DISABLED");

        /* Dual conflict: UNLOCK_POINTER=Alt+G, EXT_START_MENU=Alt+Shift+G, EXT_CYCLE_WINDOW grabs Alt+G */
        Config dual = Config.DEFAULT
            .withAction(Action.UNLOCK_POINTER, KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_G))
            .withAction(Action.EXT_START_MENU,
                KeyChord.of(KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SHIFT, KeybindingLogic.EVDEV_G));
        Config resolved = dual.withActionReplacingConflict(
            Action.EXT_CYCLE_WINDOW, KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_G));
        check(resolved.chordFor(Action.EXT_CYCLE_WINDOW).equals(KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_G)),
            "EXT_CYCLE_WINDOW took Alt+G");
        check(resolved.chordFor(Action.UNLOCK_POINTER).isDisabled(), "exact conflict UNLOCK_POINTER cleared");
        check(resolved.chordFor(Action.EXT_START_MENU).isDisabled(), "Shift-reverse conflict EXT_START_MENU cleared");
    }

    private static void testRuntimeScopesVirtualModsAndStartMenu() {
        RuntimeState rt = new RuntimeState();
        Config cfg = Config.DEFAULT;

        /* Ctrl+Alt+G when pointer NOT locked -> forwarded to guest */
        EvalResult res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_G
            && res.depressedMods == (KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT)
            && !res.consumeVirtualOneShot, "Ctrl+Alt+G forwarded when not locked");
        res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_G, false, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.consumeVirtualOneShot,
            "non-modifier UP consumes virtual one-shot");

        /* Ctrl+Alt+G when pointer locked -> HOST_ACTION UNLOCK_POINTER, ignores virtual mods */
        res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_CTRL_L, 0, KeybindingLogic.MOD_ALT, KeybindingLogic.CTX_POINTER_LOCKED);
        check(res.kind == EvalResult.Kind.FORWARD, "UNLOCK_POINTER ignores virtual Alt");
        rt.evaluate(cfg, KeybindingLogic.EVDEV_G, false, 0, KeybindingLogic.RAW_CTRL_L, 0, 0,
            KeybindingLogic.CTX_POINTER_LOCKED);

        res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.UNLOCK_POINTER
            && !res.reverse && !res.consumeVirtualOneShot, "Ctrl+Alt+G unlocks pointer");
        /* Repeat and UP swallowed even after modifiers released */
        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_G, true, 1, 0, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(res.kind == EvalResult.Kind.SWALLOW, "repeat swallowed");
        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_G, false, 0, 0, 0, 0, 0);
        check(res.kind == EvalResult.Kind.SWALLOW, "key-up after host action swallowed");

        /* Alt+Tab on local vs external, forward & Shift-reverse + virtual mods */
        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, true, 0, KeybindingLogic.RAW_ALT_L, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD, "Alt+Tab forwarded on local display");
        rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, false, 0, KeybindingLogic.RAW_ALT_L, 0, 0, 0);

        res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_TAB, true, 0, 0, 0,
            KeybindingLogic.MOD_ALT, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.EXT_CYCLE_WINDOW
            && !res.reverse && res.consumeVirtualOneShot, "virtual Alt+Tab triggers EXT_CYCLE_WINDOW forward");
        check(rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, false, 0, 0, 0, 0,
            KeybindingLogic.CTX_EXTERNAL_DISPLAY).kind == EvalResult.Kind.SWALLOW, "Alt+Tab UP swallowed");

        res = rt.evaluate(
            cfg, KeybindingLogic.EVDEV_TAB, true, 0, KeybindingLogic.RAW_ALT_L, 0,
            KeybindingLogic.MOD_SHIFT, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.EXT_CYCLE_WINDOW
            && res.reverse && res.consumeVirtualOneShot, "Alt + virtual Shift + Tab triggers reverse cycle");
        rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, false, 0, 0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);

        /* Start Menu open blocks UNLOCK_POINTER and EXT_CYCLE_WINDOW, allows EXT_START_MENU toggle */
        int extMenuCtx = KeybindingLogic.CTX_EXTERNAL_DISPLAY
            | KeybindingLogic.CTX_POINTER_LOCKED
            | KeybindingLogic.CTX_START_MENU_OPEN;
        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, extMenuCtx);
        check(res.kind == EvalResult.Kind.FORWARD, "UNLOCK_POINTER suppressed while Start Menu open");
        rt.evaluate(cfg, KeybindingLogic.EVDEV_G, false, 0, 0, 0, 0, extMenuCtx);

        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, extMenuCtx);
        check(res.kind == EvalResult.Kind.FORWARD, "EXT_CYCLE_WINDOW suppressed while Start Menu open");
        rt.evaluate(cfg, KeybindingLogic.EVDEV_TAB, false, 0, 0, 0, 0, extMenuCtx);

        res = rt.evaluate(cfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, extMenuCtx);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.EXT_START_MENU
            && res.consumeVirtualOneShot, "EXT_START_MENU still active to toggle Start Menu closed");
        check(rt.evaluate(cfg, KeybindingLogic.EVDEV_SPACE, false, 0, 0, 0, 0, extMenuCtx).kind == EvalResult.Kind.SWALLOW,
            "EXT_START_MENU UP swallowed");
    }

    private static void testCapsLockRemapsAndBidirectionalSwap() {
        /* 1. CapsLock -> Esc strips LOCK_CAPS while preserving LOCK_NUM */
        Config capsToEsc = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_ESC);
        RuntimeState rt = new RuntimeState();
        EvalResult res = rt.evaluate(
            capsToEsc, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0,
            KeybindingLogic.LOCK_CAPS | KeybindingLogic.LOCK_NUM, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_ESC
            && res.lockedMods == KeybindingLogic.LOCK_NUM && !res.consumeVirtualOneShot,
            "CapsLock->Esc DOWN strips LOCK_CAPS and keeps LOCK_NUM");
        res = rt.evaluate(
            capsToEsc, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0,
            KeybindingLogic.LOCK_CAPS | KeybindingLogic.LOCK_NUM, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_ESC
            && res.lockedMods == KeybindingLogic.LOCK_NUM && res.consumeVirtualOneShot,
            "CapsLock->Esc UP emits Esc and consumes one-shot");

        /* 2. CapsLock <-> Esc bidirectional swap uses syntheticCapsLock */
        Config swap = Config.DEFAULT
            .withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_ESC)
            .withRemap(KeybindingLogic.EVDEV_ESC, KeybindingLogic.EVDEV_CAPS_LOCK);
        RuntimeState swapRt = new RuntimeState();

        /* Physical CapsLock sends Esc, LOCK_CAPS remains off despite Android reporting LOCK_CAPS */
        res = swapRt.evaluate(swap, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_ESC && res.lockedMods == 0,
            "swap: physical CapsLock emits Esc with LOCK_CAPS cleared");
        swapRt.evaluate(swap, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0);

        /* Physical Esc sends CapsLock and toggles syntheticCapsLock -> true */
        res = swapRt.evaluate(swap, KeybindingLogic.EVDEV_ESC, true, 0, 0, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_CAPS_LOCK
            && res.lockedMods == KeybindingLogic.LOCK_CAPS && !res.consumeVirtualOneShot,
            "swap: physical Esc 1st DOWN turns syntheticCapsLock ON");
        /* Repeat must NOT toggle syntheticCapsLock */
        res = swapRt.evaluate(swap, KeybindingLogic.EVDEV_ESC, true, 1, 0, 0, 0, 0);
        check(res.kind == EvalResult.Kind.SWALLOW, "swap: physical Esc repeat swallowed");
        /* UP emits CapsLock (modifier) with syntheticCapsLock still ON */
        res = swapRt.evaluate(swap, KeybindingLogic.EVDEV_ESC, false, 0, 0, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_CAPS_LOCK
            && res.lockedMods == KeybindingLogic.LOCK_CAPS && !res.consumeVirtualOneShot,
            "swap: physical Esc UP keeps syntheticCapsLock ON and does not consume one-shot");
        /* Subsequent normal key carries synthetic LOCK_CAPS + LOCK_NUM */
        res = swapRt.evaluate(swap, 30 /* A */, true, 0, 0, KeybindingLogic.LOCK_NUM, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == 30
            && res.lockedMods == (KeybindingLogic.LOCK_CAPS | KeybindingLogic.LOCK_NUM),
            "swap: normal key sees synthetic LOCK_CAPS | LOCK_NUM");
        swapRt.evaluate(swap, 30, false, 0, 0, KeybindingLogic.LOCK_NUM, 0, 0);
        /* Physical Esc 2nd DOWN toggles syntheticCapsLock -> false */
        res = swapRt.evaluate(swap, KeybindingLogic.EVDEV_ESC, true, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_CAPS_LOCK
            && res.lockedMods == 0, "swap: physical Esc 2nd DOWN turns syntheticCapsLock OFF");
        swapRt.evaluate(swap, KeybindingLogic.EVDEV_ESC, false, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0);

        /* 3. CapsLock -> Disabled swallows both DOWN and UP and strips LOCK_CAPS */
        Config capsOff = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_DISABLED);
        RuntimeState offRt = new RuntimeState();
        check(offRt.evaluate(capsOff, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0)
            .kind == EvalResult.Kind.SWALLOW, "CapsLock->Disabled DOWN swallowed");
        check(offRt.evaluate(capsOff, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, KeybindingLogic.LOCK_CAPS, 0, 0)
            .kind == EvalResult.Kind.SWALLOW, "CapsLock->Disabled UP swallowed");
        res = offRt.evaluate(capsOff, 30, true, 0, 0, KeybindingLogic.LOCK_CAPS | KeybindingLogic.LOCK_NUM, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.lockedMods == KeybindingLogic.LOCK_NUM,
            "CapsLock->Disabled strips LOCK_CAPS on normal keys");
    }

    private static void testPerSideModifierRemapAndChaining() {
        /* RightAlt -> Super preserves LeftAlt */
        Config rAltSuper = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_META_L);
        RuntimeState rt = new RuntimeState();

        EvalResult res = rt.evaluate(
            rAltSuper, KeybindingLogic.EVDEV_ALT_R, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_META_L
            && res.depressedMods == KeybindingLogic.MOD_SUPER,
            "RightAlt->Super strips RAW_ALT_R and emits MOD_SUPER");

        /* Hold LeftAlt simultaneously with remapped RightAlt */
        res = rt.evaluate(
            rAltSuper, KeybindingLogic.EVDEV_ALT_L, true, 0,
            KeybindingLogic.RAW_ALT_L | KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_ALT_L
            && res.depressedMods == (KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SUPER),
            "LeftAlt preserved alongside RightAlt->Super");

        /* Press A while both held */
        res = rt.evaluate(
            rAltSuper, 30, true, 0,
            KeybindingLogic.RAW_ALT_L | KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == 30
            && res.depressedMods == (KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SUPER),
            "A sees both MOD_ALT and MOD_SUPER");
        rt.evaluate(rAltSuper, 30, false, 0, KeybindingLogic.RAW_ALT_L | KeybindingLogic.RAW_ALT_R, 0, 0, 0);

        /* Release RightAlt while LeftAlt still held */
        res = rt.evaluate(
            rAltSuper, KeybindingLogic.EVDEV_ALT_R, false, 0, KeybindingLogic.RAW_ALT_L, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_META_L
            && res.depressedMods == KeybindingLogic.MOD_ALT,
            "Releasing RightAlt->Super clears MOD_SUPER and keeps MOD_ALT");
        rt.evaluate(rAltSuper, KeybindingLogic.EVDEV_ALT_L, false, 0, 0, 0, 0, 0);

        /* RightAlt -> Esc emits no MOD_ALT */
        Config rAltEsc = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_ESC);
        res = rt.evaluate(rAltEsc, KeybindingLogic.EVDEV_ALT_R, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_ESC && res.depressedMods == 0,
            "RightAlt->Esc suppresses MOD_ALT");
        rt.evaluate(rAltEsc, KeybindingLogic.EVDEV_ALT_R, false, 0, 0, 0, 0, 0);

        /* Remap-before-host-action chaining #1: CapsLock->Ctrl + Alt + G triggers UNLOCK_POINTER */
        Config capsCtrl = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CTRL_L);
        RuntimeState chainRt = new RuntimeState();
        res = chainRt.evaluate(capsCtrl, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(res.kind == EvalResult.Kind.FORWARD && res.evdev == KeybindingLogic.EVDEV_CTRL_L
            && res.depressedMods == KeybindingLogic.MOD_CTRL, "CapsLock->Ctrl sets MOD_CTRL");
        res = chainRt.evaluate(capsCtrl, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.UNLOCK_POINTER,
            "CapsLock(->Ctrl) + Alt + G triggers UNLOCK_POINTER");
        check(chainRt.evaluate(capsCtrl, KeybindingLogic.EVDEV_G, false, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED).kind == EvalResult.Kind.SWALLOW,
            "chained G UP swallowed");
        chainRt.evaluate(capsCtrl, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, 0, 0, 0);

        /* Remap-before-host-action chaining #2: Grave->Esc + Alt triggers EXT_START_MENU bound to Alt+Esc */
        Config graveEscMenu = Config.DEFAULT
            .withRemap(KeybindingLogic.EVDEV_GRAVE, KeybindingLogic.EVDEV_ESC)
            .withAction(Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_ALT, KeybindingLogic.EVDEV_ESC));
        res = chainRt.evaluate(graveEscMenu, KeybindingLogic.EVDEV_GRAVE, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(res.kind == EvalResult.Kind.HOST_ACTION && res.action == Action.EXT_START_MENU,
            "Alt + Grave(->Esc) triggers EXT_START_MENU bound to Alt+Esc");
        check(chainRt.evaluate(graveEscMenu, KeybindingLogic.EVDEV_GRAVE, false, 0, 0, 0, 0,
            KeybindingLogic.CTX_EXTERNAL_DISPLAY).kind == EvalResult.Kind.SWALLOW,
            "chained Grave UP swallowed");
    }

    private static void testMidPressConfigReloadResetAndPreIme() {
        /* 1. Pair-locking across mid-press config reload (CapsLock->Esc -> DEFAULT) */
        Config capsEsc = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_ESC);
        RuntimeState rt = new RuntimeState();
        EvalResult down = rt.evaluate(capsEsc, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, 0);
        check(down.kind == EvalResult.Kind.FORWARD && down.evdev == KeybindingLogic.EVDEV_ESC,
            "mid-press: CapsLock DOWN emits Esc");
        EvalResult up = rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, 0, 0, 0);
        check(up.kind == EvalResult.Kind.FORWARD && up.evdev == KeybindingLogic.EVDEV_ESC,
            "mid-press reload to DEFAULT: CapsLock UP stays pair-locked to Esc");

        /* 2. Pair-locking modifier remap reload (RightAlt->Super -> DEFAULT while held) */
        Config rAltSuper = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_META_L);
        rt.evaluate(rAltSuper, KeybindingLogic.EVDEV_ALT_R, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        EvalResult midKey = rt.evaluate(Config.DEFAULT, 30, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(midKey.kind == EvalResult.Kind.FORWARD && midKey.depressedMods == KeybindingLogic.MOD_SUPER,
            "mid-press reload to DEFAULT keeps MOD_SUPER for locked RightAlt");
        rt.evaluate(Config.DEFAULT, 30, false, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        EvalResult rAltUp = rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_ALT_R, false, 0, 0, 0, 0, 0);
        check(rAltUp.kind == EvalResult.Kind.FORWARD && rAltUp.evdev == KeybindingLogic.EVDEV_META_L
            && rAltUp.depressedMods == 0, "mid-press reload: RightAlt UP emits META_L");

        /* 3. Reverse mid-press reload (DEFAULT -> RightAlt->Super while held) */
        rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_ALT_R, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        midKey = rt.evaluate(rAltSuper, 30, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(midKey.kind == EvalResult.Kind.FORWARD && midKey.depressedMods == KeybindingLogic.MOD_ALT,
            "mid-press reload from DEFAULT to RightAlt->Super keeps MOD_ALT while held");
        rt.evaluate(rAltSuper, 30, false, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        rAltUp = rt.evaluate(rAltSuper, KeybindingLogic.EVDEV_ALT_R, false, 0, 0, 0, 0, 0);
        check(rAltUp.kind == EvalResult.Kind.FORWARD && rAltUp.evdev == KeybindingLogic.EVDEV_ALT_R,
            "mid-press reload from DEFAULT: RightAlt UP emits ALT_R");

        /* 4. Mid-press reload for CapsLock->Disabled -> DEFAULT still swallows UP */
        Config capsOff = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_DISABLED);
        check(rt.evaluate(capsOff, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, 0)
            .kind == EvalResult.Kind.SWALLOW, "CapsLock->Disabled DOWN swallowed");
        check(rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, 0, 0, 0)
            .kind == EvalResult.Kind.SWALLOW, "mid-press reload to DEFAULT: disabled CapsLock UP stays swallowed");

        /* 5. reset() clears pressed & swallowed tables */
        rt.evaluate(capsEsc, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, 0);
        rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        rt.reset();
        /* After reset, CapsLock UP uses current config (DEFAULT -> 58), and G UP is not swallowed */
        EvalResult postResetCaps = rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, 0, 0, 0);
        check(postResetCaps.kind == EvalResult.Kind.FORWARD && postResetCaps.evdev == KeybindingLogic.EVDEV_CAPS_LOCK,
            "reset clears pressed pair-lock table");
        EvalResult postResetG = rt.evaluate(Config.DEFAULT, KeybindingLogic.EVDEV_G, false, 0, 0, 0, 0, 0);
        check(postResetG.kind == EvalResult.Kind.FORWARD && postResetG.evdev == KeybindingLogic.EVDEV_G,
            "reset clears swallowed table");

        /* 6. shouldForcePreIme */
        Config f12Menu = Config.DEFAULT
            .withAction(Action.EXT_START_MENU, KeyChord.of(0, 88))
            .withAction(Action.UNLOCK_POINTER, KeyChord.of(0, KeybindingLogic.EVDEV_MENU))
            .withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CTRL_L);
        RuntimeState preRt = new RuntimeState();
        check(preRt.shouldForcePreIme(f12Menu, KeybindingLogic.EVDEV_CAPS_LOCK, 0, 0, 0),
            "shouldForcePreIme true for remapped key");
        check(preRt.shouldForcePreIme(f12Menu, 88, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY),
            "shouldForcePreIme true for bare F12 when EXTERNAL_ONLY active");
        check(!preRt.shouldForcePreIme(f12Menu, 88, 0, 0, 0),
            "shouldForcePreIme false for bare F12 when EXTERNAL_ONLY inactive");
        check(preRt.shouldForcePreIme(f12Menu, KeybindingLogic.EVDEV_MENU, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED),
            "shouldForcePreIme true for bare Menu when pointer locked");
        check(!preRt.shouldForcePreIme(f12Menu, KeybindingLogic.EVDEV_MENU, 0, 0,
            KeybindingLogic.CTX_POINTER_LOCKED | KeybindingLogic.CTX_START_MENU_OPEN),
            "shouldForcePreIme false for Menu when start menu open");
        check(!preRt.shouldForcePreIme(f12Menu, 30 /* A */, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY),
            "shouldForcePreIme false for normal key A");

        /* shouldForcePreIme sees held remapped modifier & swallowed key without mutating state */
        Config capsCtrlUnlock = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CTRL_L);
        preRt.evaluate(capsCtrlUnlock, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(preRt.shouldForcePreIme(capsCtrlUnlock, 46 /* C */, 0, 0, 0),
            "shouldForcePreIme true for CapsLock(->Ctrl) held + C even with rawSideMods == 0");
        check(preRt.shouldForcePreIme(capsCtrlUnlock, KeybindingLogic.EVDEV_G, KeybindingLogic.RAW_ALT_L, 0,
            KeybindingLogic.CTX_POINTER_LOCKED),
            "shouldForcePreIme true for remap-chained CapsLock(->Ctrl)+Alt+G");
        /* Calling shouldForcePreIme must not swallow or corrupt subsequent evaluate() */
        EvalResult afterPre = preRt.evaluate(capsCtrlUnlock, KeybindingLogic.EVDEV_G, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_POINTER_LOCKED);
        check(afterPre.kind == EvalResult.Kind.HOST_ACTION && afterPre.action == Action.UNLOCK_POINTER,
            "shouldForcePreIme is side-effect free");
        check(preRt.hasSwallowed(KeybindingLogic.EVDEV_G), "hasSwallowed reports EVDEV_G");
        preRt.evaluate(capsCtrlUnlock, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0, 0, 0, 0, 0);
        check(!preRt.shouldForcePreIme(capsCtrlUnlock, 46 /* C */, 0, 0, 0),
            "shouldForcePreIme false for C once CapsLock(->Ctrl) released");
        check(preRt.shouldForcePreIme(capsCtrlUnlock, KeybindingLogic.EVDEV_G, 0, 0, 0),
            "shouldForcePreIme true for swallowed key's upcoming UP");
        preRt.evaluate(capsCtrlUnlock, KeybindingLogic.EVDEV_G, false, 0, 0, 0, 0, 0);
        check(!preRt.hasSwallowed(KeybindingLogic.EVDEV_G), "hasSwallowed clears on UP");
        check(!preRt.shouldForcePreIme(capsCtrlUnlock, KeybindingLogic.EVDEV_G, 0, 0, 0),
            "shouldForcePreIme false once swallowed key UP completed");
    }

    private static void testModalStartMenuAndResetGuestPressed() {
        RuntimeState rt = new RuntimeState();
        Config cfg = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CAPS_LOCK, KeybindingLogic.EVDEV_CTRL_L);

        /* Hold CapsLock(->Ctrl) + Alt + Space to open Start Menu */
        rt.evaluate(cfg, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0, 0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        EvalResult openRes = rt.evaluate(cfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(openRes.kind == EvalResult.Kind.HOST_ACTION && openRes.action == Action.EXT_START_MENU,
            "CapsLock(->Ctrl)+Alt+Space opens Start Menu");
        check(rt.hasSwallowed(KeybindingLogic.EVDEV_SPACE), "Space recorded as swallowed on open");

        /* Opening modal clears non-modifier guest keys while preserving held remapped modifiers & swallowed Space UP */
        rt.evaluate(cfg, 30 /* A */, true, 0, 0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        rt.resetGuestPressed();
        check(rt.hasSwallowed(KeybindingLogic.EVDEV_SPACE), "resetGuestPressed preserves swallowed entries");
        check(rt.shouldForcePreIme(cfg, 46 /* C */, 0, 0, 0),
            "resetGuestPressed preserves held remapped modifier CapsLock(->Ctrl)");

        /* Space repeat and Space UP while Start Menu is open are swallowed (never leaked into searchEt) */
        EvalResult modalRep = rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, true, 1,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(modalRep != null && modalRep.kind == EvalResult.Kind.SWALLOW,
            "modal swallows Space repeat from opening chord");
        EvalResult modalUp = rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, false, 0,
            0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(modalUp != null && modalUp.kind == EvalResult.Kind.SWALLOW,
            "modal swallows Space UP from opening chord");
        check(!rt.hasSwallowed(KeybindingLogic.EVDEV_SPACE), "Space removed from swallowed after modal UP");

        /* Still holding CapsLock(->Ctrl) across Start Menu open: pressing Alt+Space closes Start Menu immediately */
        EvalResult heldCloseRes = rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(heldCloseRes != null && heldCloseRes.kind == EvalResult.Kind.HOST_ACTION
            && heldCloseRes.action == Action.EXT_START_MENU,
            "keeping CapsLock(->Ctrl) held across open still closes Start Menu");
        rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, false, 0,
            0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        /* Release CapsLock(->Ctrl) inside modal clears it cleanly */
        check(rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0,
            0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY) == null, "remapped modifier UP returns null in modal");
        check(!rt.shouldForcePreIme(cfg, 46 /* C */, 0, 0, 0),
            "releasing CapsLock(->Ctrl) clears held remapped modifier");

        /* Normal keys while Start Menu is open return null so TouchpadStartMenu handles typing/Esc */
        check(rt.evaluateModalStartMenu(cfg, 30 /* A */, true, 0, 0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY) == null,
            "modal returns null for normal letter A");
        check(rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_ESC, true, 0, 0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY) == null,
            "modal returns null for Esc");
        check(rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_TAB, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY) == null,
            "modal ignores EXT_CYCLE_WINDOW while Start Menu is open");

        /* Pressing Ctrl+Alt+Space again inside modal matches EXT_START_MENU to close */
        EvalResult closeRes = rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(closeRes != null && closeRes.kind == EvalResult.Kind.HOST_ACTION
            && closeRes.action == Action.EXT_START_MENU && closeRes.consumeVirtualOneShot,
            "Ctrl+Alt+Space in modal closes Start Menu");
        check(rt.hasSwallowed(KeybindingLogic.EVDEV_SPACE), "closing chord records Space as swallowed");

        /* After Start Menu closes, trailing Space UP arrives at normal evaluate() and is swallowed */
        rt.resetGuestPressed();
        EvalResult postCloseUp = rt.evaluate(cfg, KeybindingLogic.EVDEV_SPACE, false, 0,
            0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(postCloseUp.kind == EvalResult.Kind.SWALLOW,
            "trailing Space UP after closing Start Menu swallowed by evaluate()");
        check(!rt.hasSwallowed(KeybindingLogic.EVDEV_SPACE), "Space swallow cleared after post-close UP");

        /* Remapped CapsLock(->Ctrl) pressed fresh inside modal can also close Start Menu */
        check(rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0,
            0, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY) == null, "remapped modifier DOWN returns null in modal");
        EvalResult remapClose = rt.evaluateModalStartMenu(cfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_L, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(remapClose != null && remapClose.kind == EvalResult.Kind.HOST_ACTION
            && remapClose.action == Action.EXT_START_MENU,
            "CapsLock(->Ctrl)+Alt+Space inside modal closes Start Menu");

        /* Continuous RightAlt(->Super) held across Start Menu open + close */
        RuntimeState superRt = new RuntimeState();
        Config superCfg = Config.DEFAULT
            .withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_META_L)
            .withAction(Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_SUPER, KeybindingLogic.EVDEV_SPACE));
        superRt.evaluate(superCfg, KeybindingLogic.EVDEV_ALT_R, true, 0,
            KeybindingLogic.RAW_ALT_R, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        EvalResult superOpen = superRt.evaluate(superCfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_R, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(superOpen.kind == EvalResult.Kind.HOST_ACTION && superOpen.action == Action.EXT_START_MENU,
            "RightAlt(->Super)+Space opens Start Menu");
        superRt.resetGuestPressed();
        EvalResult superOpenUp = superRt.evaluateModalStartMenu(superCfg, KeybindingLogic.EVDEV_SPACE, false, 0,
            KeybindingLogic.RAW_ALT_R, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(superOpenUp != null && superOpenUp.kind == EvalResult.Kind.SWALLOW,
            "RightAlt(->Super)+Space open UP swallowed");
        EvalResult superClose = superRt.evaluateModalStartMenu(superCfg, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_R, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(superClose != null && superClose.kind == EvalResult.Kind.HOST_ACTION
            && superClose.action == Action.EXT_START_MENU,
            "keeping RightAlt(->Super) held across open closes Start Menu");
    }

    private static void testQaEdgeCases() {
        /* 1. Standalone Esc -> CapsLock (leaving physical CapsLock unremapped) XORs syntheticCapsLock with raw LOCK_CAPS */
        RuntimeState capsRt = new RuntimeState();
        Config escCaps = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ESC, KeybindingLogic.EVDEV_CAPS_LOCK);
        EvalResult escDown = capsRt.evaluate(escCaps, KeybindingLogic.EVDEV_ESC, true, 0, 0, 0, 0, 0);
        check(escDown.kind == EvalResult.Kind.FORWARD
            && escDown.evdev == KeybindingLogic.EVDEV_CAPS_LOCK
            && (escDown.lockedMods & KeybindingLogic.LOCK_CAPS) != 0,
            "standalone Esc->CapsLock toggles LOCK_CAPS ON");
        capsRt.evaluate(escCaps, KeybindingLogic.EVDEV_ESC, false, 0, 0, 0, 0, 0);
        EvalResult aWhileOn = capsRt.evaluate(escCaps, 30 /* A */, true, 0, 0, 0, 0, 0);
        check((aWhileOn.lockedMods & KeybindingLogic.LOCK_CAPS) != 0,
            "LOCK_CAPS stays ON for subsequent letter A");
        capsRt.evaluate(escCaps, 30 /* A */, false, 0, 0, 0, 0, 0);
        /* Physical CapsLock toggled ON by Android now XORs with syntheticCapsLock -> OFF */
        EvalResult physCaps = capsRt.evaluate(escCaps, KeybindingLogic.EVDEV_CAPS_LOCK, true, 0,
            0, KeybindingLogic.LOCK_CAPS, 0, 0);
        check((physCaps.lockedMods & KeybindingLogic.LOCK_CAPS) == 0,
            "physical CapsLock XORs with syntheticCapsLock to turn LOCK_CAPS OFF");
        capsRt.evaluate(escCaps, KeybindingLogic.EVDEV_CAPS_LOCK, false, 0,
            0, KeybindingLogic.LOCK_CAPS, 0, 0);
        /* Pressing Esc again flips syntheticCapsLock to false while Android raw LOCK_CAPS is true -> ON */
        EvalResult escAgain = capsRt.evaluate(escCaps, KeybindingLogic.EVDEV_ESC, true, 0,
            0, KeybindingLogic.LOCK_CAPS, 0, 0);
        check((escAgain.lockedMods & KeybindingLogic.LOCK_CAPS) != 0,
            "second Esc->CapsLock press XORs with raw LOCK_CAPS to turn LOCK_CAPS back ON");

        /* 2. KEY_MUTE (113) rejected by validateHostBinding */
        ValidationResult muteRes = KeybindingLogic.validateHostBinding(
            Config.DEFAULT, Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, 113));
        check(muteRes.isError() && muteRes.reason == Reason.INVALID_KEY, "KEY_MUTE (113) rejected");

        /* 3. evaluateRemapOnly never matches host actions (safe for KeyRecorderDialog) */
        RuntimeState recRt = new RuntimeState();
        EvalResult recRes = recRt.evaluateRemapOnly(
            Config.DEFAULT, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L, 0);
        check(recRes.kind == EvalResult.Kind.FORWARD
            && recRes.evdev == KeybindingLogic.EVDEV_SPACE
            && recRes.depressedMods == (KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT),
            "evaluateRemapOnly forwards default EXT_START_MENU chord instead of swallowing");

        /* 4. Virtual modifier rail Ctrl/Alt/Super forces pre-IME interception on physical keys */
        RuntimeState virtRt = new RuntimeState();
        check(virtRt.shouldForcePreIme(Config.DEFAULT, 46 /* C */, 0, KeybindingLogic.MOD_CTRL, 0),
            "virtual Ctrl forces pre-IME on physical C");
        check(!virtRt.shouldForcePreIme(Config.DEFAULT, 46 /* C */, 0, KeybindingLogic.MOD_SHIFT, 0),
            "virtual Shift alone does not force pre-IME on physical C");

        /* 5. P2-4: Remapped modifier cross-channel race (Binder Tab DOWN arrives before InputChannel RightAlt DOWN) */
        Config rAltToSuper = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_META_L);
        RuntimeState raceRt = new RuntimeState();
        EvalResult racedTab = raceRt.evaluate(
            rAltToSuper, KeybindingLogic.EVDEV_TAB, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(racedTab.kind == EvalResult.Kind.FORWARD
            && racedTab.evdev == KeybindingLogic.EVDEV_TAB
            && racedTab.depressedMods == KeybindingLogic.MOD_SUPER,
            "raced RightAlt(->Super)+Tab synthesizes MOD_SUPER before RightAlt DOWN arrives");
        /* Stale RightAlt UP carrying RAW_ALT_R does not re-synthesize MOD_SUPER */
        EvalResult staleRAltUp = raceRt.evaluate(
            rAltToSuper, KeybindingLogic.EVDEV_ALT_R, false, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(staleRAltUp.kind == EvalResult.Kind.FORWARD
            && staleRAltUp.evdev == KeybindingLogic.EVDEV_META_L
            && staleRAltUp.depressedMods == 0,
            "RightAlt UP with stale RAW_ALT_R does not synthesize MOD_SUPER");

        /* Raced RightAlt(->Super)+Space triggers EXT_START_MENU bound to Super+Space */
        Config rAltSuperMenu = rAltToSuper.withAction(
            Action.EXT_START_MENU, KeyChord.of(KeybindingLogic.MOD_SUPER, KeybindingLogic.EVDEV_SPACE));
        RuntimeState raceMenuRt = new RuntimeState();
        EvalResult racedMenu = raceMenuRt.evaluate(
            rAltSuperMenu, KeybindingLogic.EVDEV_SPACE, true, 0,
            KeybindingLogic.RAW_ALT_R, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(racedMenu.kind == EvalResult.Kind.HOST_ACTION && racedMenu.action == Action.EXT_START_MENU,
            "raced RightAlt(->Super)+Space triggers Super+Space host action");

        /* Raced RightCtrl(->RightAlt)+Tab synthesizes MOD_ALT */
        Config rCtrlToAlt = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_CTRL_R, KeybindingLogic.EVDEV_ALT_R);
        RuntimeState raceCtrlRt = new RuntimeState();
        EvalResult racedCtrlTab = raceCtrlRt.evaluate(
            rCtrlToAlt, KeybindingLogic.EVDEV_TAB, true, 0, KeybindingLogic.RAW_CTRL_R, 0, 0, 0);
        check(racedCtrlTab.kind == EvalResult.Kind.FORWARD
            && racedCtrlTab.depressedMods == KeybindingLogic.MOD_ALT,
            "raced RightCtrl(->Alt)+Tab synthesizes MOD_ALT before RightCtrl DOWN arrives");

        /* Raced RightAlt(->Esc)+Tab suppresses MOD_ALT and synthesizes nothing */
        Config rAltToEsc = Config.DEFAULT.withRemap(KeybindingLogic.EVDEV_ALT_R, KeybindingLogic.EVDEV_ESC);
        RuntimeState raceEscRt = new RuntimeState();
        EvalResult racedEscTab = raceEscRt.evaluate(
            rAltToEsc, KeybindingLogic.EVDEV_TAB, true, 0, KeybindingLogic.RAW_ALT_R, 0, 0, 0);
        check(racedEscTab.kind == EvalResult.Kind.FORWARD && racedEscTab.depressedMods == 0,
            "raced RightAlt(->Esc)+Tab suppresses MOD_ALT");

        /* TOGGLE_IME global shortcut: default disabled (no delta/custom rule), active locally & externally when bound */
        check("".equals(Config.DEFAULT.encode()), "Config.DEFAULT still encodes empty with TOGGLE_IME disabled");
        check(KeybindingLogic.packCustomRules(Config.DEFAULT).length == 3,
            "packCustomRules(DEFAULT) skips disabled TOGGLE_IME");
        Config imeCfg = Config.DEFAULT.withAction(
            Action.TOGGLE_IME, KeyChord.of(KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT, 37 /* K */));
        check(!imeCfg.isDefault() && imeCfg.customCount() == 1, "TOGGLE_IME increments customCount");
        String encodedIme = imeCfg.encode();
        check("v1;h:toggle_ime=C+A+37".equals(encodedIme), "TOGGLE_IME delta encode: " + encodedIme);
        check(Config.decode(encodedIme).equals(imeCfg), "TOGGLE_IME delta round-trip");
        check(KeybindingLogic.packCustomRules(imeCfg).length == 4, "TOGGLE_IME packed into customRules");

        RuntimeState imeRt = new RuntimeState();
        int ctrlAltRaw = KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_ALT_L;
        check(imeRt.shouldForcePreIme(imeCfg, 37, ctrlAltRaw, 0, 0), "TOGGLE_IME forces pre-IME on local");
        EvalResult imeLocal = imeRt.evaluate(imeCfg, 37, true, 0, ctrlAltRaw, 0, 0, 0);
        check(imeLocal.kind == EvalResult.Kind.HOST_ACTION && imeLocal.action == Action.TOGGLE_IME
            && !imeLocal.consumeVirtualOneShot, "TOGGLE_IME fires on local Wayland window");
        EvalResult imeLocalUp = imeRt.evaluate(imeCfg, 37, false, 0, ctrlAltRaw, 0, 0, 0);
        check(imeLocalUp.kind == EvalResult.Kind.SWALLOW, "TOGGLE_IME UP swallowed");
        EvalResult imeExt = imeRt.evaluate(imeCfg, 37, true, 0, ctrlAltRaw, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        check(imeExt.kind == EvalResult.Kind.HOST_ACTION && imeExt.action == Action.TOGGLE_IME,
            "TOGGLE_IME fires on external display");
        imeRt.evaluate(imeCfg, 37, false, 0, ctrlAltRaw, 0, 0, KeybindingLogic.CTX_EXTERNAL_DISPLAY);
        EvalResult imeInMenu = imeRt.evaluate(imeCfg, 37, true, 0, ctrlAltRaw, 0, 0,
            KeybindingLogic.CTX_EXTERNAL_DISPLAY | KeybindingLogic.CTX_START_MENU_OPEN);
        check(imeInMenu.kind == EvalResult.Kind.FORWARD, "TOGGLE_IME suppressed while Start Menu is open");
    }

    public static void main(String[] args) {
        testConstantsAndModels();
        testLabelsAndKeyChordCodec();
        testConfigDeltaSerializationAndForwardCompat();
        testValidationAndConflictReplacement();
        testRuntimeScopesVirtualModsAndStartMenu();
        testCapsLockRemapsAndBidirectionalSwap();
        testPerSideModifierRemapAndChaining();
        testMidPressConfigReloadResetAndPreIme();
        testModalStartMenuAndResetGuestPressed();
        testQaEdgeCases();
        System.out.println("KeybindingLogicTest: " + passed + " checks passed");
    }
}
