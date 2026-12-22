package today.honkai.oronix;

import android.os.SystemClock;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

/**
 * Translates Android keyboard events and synthetic evdev keys into Wayland seat key events
 * for any WaylandKeyHost (WaylandActivity or TouchpadControllerActivity), coordinating
 * ModifierRailLogic chords, Ctrl+Alt+G pointer-constraint escape, Alt+Tab switching,
 * stylus eraser keycodes, and mouse back/forward navigation suppression.
 */
final class WaylandKeyboardController {
    static final int EVDEV_ESC = 1;
    static final int EVDEV_Z = 44;
    static final int EVDEV_BACK = 158;
    static final int EVDEV_FORWARD = 159;
    private static final int KEYCODE_STYLUS_BUTTON_TAIL_CODE = 311;
    private static final int KEYCODE_OPLUS_PENCIL_BTN1 = 756;

    private static final SparseIntArray KEYMAP = new SparseIntArray();
    static {
        KEYMAP.put(KeyEvent.KEYCODE_ESCAPE, 1);
        KEYMAP.put(KeyEvent.KEYCODE_1, 2);  KEYMAP.put(KeyEvent.KEYCODE_2, 3);
        KEYMAP.put(KeyEvent.KEYCODE_3, 4);  KEYMAP.put(KeyEvent.KEYCODE_4, 5);
        KEYMAP.put(KeyEvent.KEYCODE_5, 6);  KEYMAP.put(KeyEvent.KEYCODE_6, 7);
        KEYMAP.put(KeyEvent.KEYCODE_7, 8);  KEYMAP.put(KeyEvent.KEYCODE_8, 9);
        KEYMAP.put(KeyEvent.KEYCODE_9, 10); KEYMAP.put(KeyEvent.KEYCODE_0, 11);
        KEYMAP.put(KeyEvent.KEYCODE_MINUS, 12); KEYMAP.put(KeyEvent.KEYCODE_EQUALS, 13);
        KEYMAP.put(KeyEvent.KEYCODE_DEL, 14);   KEYMAP.put(KeyEvent.KEYCODE_TAB, 15);
        KEYMAP.put(KeyEvent.KEYCODE_Q, 16); KEYMAP.put(KeyEvent.KEYCODE_W, 17);
        KEYMAP.put(KeyEvent.KEYCODE_E, 18); KEYMAP.put(KeyEvent.KEYCODE_R, 19);
        KEYMAP.put(KeyEvent.KEYCODE_T, 20); KEYMAP.put(KeyEvent.KEYCODE_Y, 21);
        KEYMAP.put(KeyEvent.KEYCODE_U, 22); KEYMAP.put(KeyEvent.KEYCODE_I, 23);
        KEYMAP.put(KeyEvent.KEYCODE_O, 24); KEYMAP.put(KeyEvent.KEYCODE_P, 25);
        KEYMAP.put(KeyEvent.KEYCODE_LEFT_BRACKET, 26); KEYMAP.put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27);
        KEYMAP.put(KeyEvent.KEYCODE_ENTER, 28); KEYMAP.put(KeyEvent.KEYCODE_CTRL_LEFT, 29);
        KEYMAP.put(KeyEvent.KEYCODE_A, 30); KEYMAP.put(KeyEvent.KEYCODE_S, 31);
        KEYMAP.put(KeyEvent.KEYCODE_D, 32); KEYMAP.put(KeyEvent.KEYCODE_F, 33);
        KEYMAP.put(KeyEvent.KEYCODE_G, 34); KEYMAP.put(KeyEvent.KEYCODE_H, 35);
        KEYMAP.put(KeyEvent.KEYCODE_J, 36); KEYMAP.put(KeyEvent.KEYCODE_K, 37);
        KEYMAP.put(KeyEvent.KEYCODE_L, 38); KEYMAP.put(KeyEvent.KEYCODE_SEMICOLON, 39);
        KEYMAP.put(KeyEvent.KEYCODE_APOSTROPHE, 40); KEYMAP.put(KeyEvent.KEYCODE_GRAVE, 41);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_LEFT, 42); KEYMAP.put(KeyEvent.KEYCODE_BACKSLASH, 43);
        KEYMAP.put(KeyEvent.KEYCODE_Z, 44); KEYMAP.put(KeyEvent.KEYCODE_X, 45);
        KEYMAP.put(KeyEvent.KEYCODE_C, 46); KEYMAP.put(KeyEvent.KEYCODE_V, 47);
        KEYMAP.put(KeyEvent.KEYCODE_B, 48); KEYMAP.put(KeyEvent.KEYCODE_N, 49);
        KEYMAP.put(KeyEvent.KEYCODE_M, 50); KEYMAP.put(KeyEvent.KEYCODE_COMMA, 51);
        KEYMAP.put(KeyEvent.KEYCODE_PERIOD, 52); KEYMAP.put(KeyEvent.KEYCODE_SLASH, 53);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54); KEYMAP.put(KeyEvent.KEYCODE_ALT_LEFT, 56);
        KEYMAP.put(KeyEvent.KEYCODE_SPACE, 57); KEYMAP.put(KeyEvent.KEYCODE_CAPS_LOCK, 58);
        KEYMAP.put(KeyEvent.KEYCODE_F1, 59); KEYMAP.put(KeyEvent.KEYCODE_F2, 60);
        KEYMAP.put(KeyEvent.KEYCODE_F3, 61); KEYMAP.put(KeyEvent.KEYCODE_F4, 62);
        KEYMAP.put(KeyEvent.KEYCODE_F5, 63); KEYMAP.put(KeyEvent.KEYCODE_F6, 64);
        KEYMAP.put(KeyEvent.KEYCODE_F7, 65); KEYMAP.put(KeyEvent.KEYCODE_F8, 66);
        KEYMAP.put(KeyEvent.KEYCODE_F9, 67); KEYMAP.put(KeyEvent.KEYCODE_F10, 68);
        KEYMAP.put(KeyEvent.KEYCODE_F11, 87); KEYMAP.put(KeyEvent.KEYCODE_F12, 88);
        KEYMAP.put(KeyEvent.KEYCODE_CTRL_RIGHT, 97); KEYMAP.put(KeyEvent.KEYCODE_ALT_RIGHT, 100);
        KEYMAP.put(KeyEvent.KEYCODE_MOVE_HOME, 102); KEYMAP.put(KeyEvent.KEYCODE_DPAD_UP, 103);
        KEYMAP.put(KeyEvent.KEYCODE_PAGE_UP, 104); KEYMAP.put(KeyEvent.KEYCODE_DPAD_LEFT, 105);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_RIGHT, 106); KEYMAP.put(KeyEvent.KEYCODE_MOVE_END, 107);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_DOWN, 108); KEYMAP.put(KeyEvent.KEYCODE_PAGE_DOWN, 109);
        KEYMAP.put(KeyEvent.KEYCODE_INSERT, 110); KEYMAP.put(KeyEvent.KEYCODE_FORWARD_DEL, 111);
        KEYMAP.put(KeyEvent.KEYCODE_META_LEFT, 125); KEYMAP.put(KeyEvent.KEYCODE_META_RIGHT, 126);
        KEYMAP.put(KeyEvent.KEYCODE_NUM_LOCK, 69);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 98); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 55);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 74); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_ADD, 78);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_7, 71); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_8, 72);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_9, 73);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_4, 75); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_5, 76);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_6, 77);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_1, 79); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_2, 80);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_3, 81);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_0, 82); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_DOT, 83);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_ENTER, 96);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_EQUALS, 117); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_COMMA, 121);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN, 179); KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN, 180);
        KEYMAP.put(KeyEvent.KEYCODE_FORWARD, EVDEV_FORWARD);
    }

    private final WaylandKeyHost host;
    private final ModifierRailLogic railLogic;
    private boolean swallowEscapeKeyUp = false;
    private boolean swallowAltTabKeyUp = false;

    WaylandKeyboardController(WaylandKeyHost host, ModifierRailLogic railLogic) {
        this.host = host;
        this.railLogic = railLogic;
    }

    private static boolean isModifierEvdev(int evdev) {
        return evdev == 29 || evdev == 42 || evdev == 54 || evdev == 56
            || evdev == 58 || evdev == 69 || evdev == 97 || evdev == 100
            || evdev == 125 || evdev == 126;
    }

    void resetEscapeState() {
        swallowEscapeKeyUp = false;
        swallowAltTabKeyUp = false;
    }

    void sendSyntheticKey(int evdev) {
        sendSyntheticKey(evdev, false);
    }

    void sendSyntheticKey(int evdev, boolean shift) {
        int wid = host.getKeyWinId();
        if (wid <= 0) return;
        int savedVirt = railLogic.getActiveVirtualModMask();
        boolean tempShift = shift && (savedVirt & ModifierRailLogic.MOD_SHIFT) == 0;
        if (tempShift) {
            WaylandServer.setVirtualModifiers(wid, savedVirt | ModifierRailLogic.MOD_SHIFT);
        }
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.key(wid, t, evdev, 1, -1, -1);
        WaylandServer.key(wid, t, evdev, 0, -1, -1);
        if (tempShift) {
            WaylandServer.setVirtualModifiers(wid, savedVirt);
        }
        if (!isModifierEvdev(evdev)) railLogic.onNonModifierKeyCompleted();
    }

    void sendIsolatedChord(int evdev, int chordMods) {
        int wid = host.getKeyWinId();
        if (wid <= 0 || evdev <= 0) return;
        railLogic.onNonModifierKeyCompleted();
        int savedVirt = railLogic.getActiveVirtualModMask();
        if (savedVirt != 0) WaylandServer.setVirtualModifiers(wid, 0);
        int t = (int) SystemClock.uptimeMillis();
        int mods = chordMods & ModifierRailLogic.MOD_MASK;
        int dep = 0;
        if ((mods & ModifierRailLogic.MOD_CTRL) != 0) {
            dep |= ModifierRailLogic.MOD_CTRL;
            WaylandServer.key(wid, t, 29, 1, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_SHIFT) != 0) {
            dep |= ModifierRailLogic.MOD_SHIFT;
            WaylandServer.key(wid, t, 42, 1, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_ALT) != 0) {
            dep |= ModifierRailLogic.MOD_ALT;
            WaylandServer.key(wid, t, 56, 1, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_SUPER) != 0) {
            dep |= ModifierRailLogic.MOD_SUPER;
            WaylandServer.key(wid, t, 125, 1, dep, -1);
        }
        WaylandServer.key(wid, t, evdev, 1, dep, -1);
        WaylandServer.key(wid, t, evdev, 0, dep, -1);
        if ((mods & ModifierRailLogic.MOD_SUPER) != 0) {
            dep &= ~ModifierRailLogic.MOD_SUPER;
            WaylandServer.key(wid, t, 125, 0, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_ALT) != 0) {
            dep &= ~ModifierRailLogic.MOD_ALT;
            WaylandServer.key(wid, t, 56, 0, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_SHIFT) != 0) {
            dep &= ~ModifierRailLogic.MOD_SHIFT;
            WaylandServer.key(wid, t, 42, 0, dep, -1);
        }
        if ((mods & ModifierRailLogic.MOD_CTRL) != 0) {
            dep &= ~ModifierRailLogic.MOD_CTRL;
            WaylandServer.key(wid, t, 29, 0, dep, -1);
        }
        if (savedVirt != 0) WaylandServer.setVirtualModifiers(wid, savedVirt);
    }

    @SuppressWarnings("deprecation")
    boolean dispatchKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        int wid = host.getKeyWinId();
        if (kc == KEYCODE_STYLUS_BUTTON_TAIL_CODE || kc == KEYCODE_OPLUS_PENCIL_BTN1) {
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) host.onStylusEraserToggle();
            return true;
        }
        if ((kc == KeyEvent.KEYCODE_ALT_LEFT || kc == KeyEvent.KEYCODE_ALT_RIGHT)
                && action == KeyEvent.ACTION_UP) {
            host.onAltKeyReleased();
        }
        if (kc == KeyEvent.KEYCODE_G) {
            if (action == KeyEvent.ACTION_UP && swallowEscapeKeyUp) {
                swallowEscapeKeyUp = false;
                return true;
            }
            if (action == KeyEvent.ACTION_DOWN && swallowEscapeKeyUp && ev.getRepeatCount() > 0) {
                return true;
            }
            if (action == KeyEvent.ACTION_DOWN
                && ev.isCtrlPressed() && ev.isAltPressed()
                && !ev.isShiftPressed() && !ev.isMetaPressed()
                && (host.isPointerLockedOrCaptured()
                    || (wid > 0 && WaylandServer.hasActivePointerConstraint(wid)))) {
                if (ev.getRepeatCount() == 0) {
                    swallowEscapeKeyUp = true;
                    long t = ev.getEventTime() > 0 ? ev.getEventTime() : SystemClock.uptimeMillis();
                    host.onEscapePointerConstraint(t);
                }
                return true;
            }
        }
        if (kc == KeyEvent.KEYCODE_TAB) {
            if (action == KeyEvent.ACTION_UP && swallowAltTabKeyUp) {
                swallowAltTabKeyUp = false;
                return true;
            }
            if (action == KeyEvent.ACTION_DOWN && swallowAltTabKeyUp && ev.getRepeatCount() > 0) {
                return true;
            }
            int virt = railLogic.getActiveVirtualModMask();
            boolean alt = ev.isAltPressed() || (virt & ModifierRailLogic.MOD_ALT) != 0;
            boolean ctrl = ev.isCtrlPressed() || (virt & ModifierRailLogic.MOD_CTRL) != 0;
            boolean meta = ev.isMetaPressed() || (virt & ModifierRailLogic.MOD_SUPER) != 0;
            if (action == KeyEvent.ACTION_DOWN && alt && !ctrl && !meta) {
                if (ev.getRepeatCount() == 0) {
                    boolean reverse = ev.isShiftPressed() || (virt & ModifierRailLogic.MOD_SHIFT) != 0;
                    if (host.onExternalAltTab(reverse)) {
                        swallowAltTabKeyUp = true;
                        railLogic.onNonModifierKeyCompleted();
                        return true;
                    }
                }
            }
        }
        if ((ev.isFromSource(InputDevice.SOURCE_MOUSE) || ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE))
            && host.shouldSuppressMouseNavKey(kc, SystemClock.uptimeMillis())) {
            return true;
        }
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH) {
            return false;
        }
        if (action == KeyEvent.ACTION_MULTIPLE && wid > 0) {
            String chars = ev.getCharacters();
            if (chars != null && !chars.isEmpty()
                    && (host.isImeTextEditor() || host.isWaylandImeEnabled() || DesktopLogic.containsNonAscii(chars))) {
                host.commitImeKeyChars(chars);
                return true;
            }
        }
        if ((action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) || wid <= 0) {
            return false;
        }
        if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) return true; /* client repeats via repeat_info */

        int scan = ev.getScanCode();
        int evdev = (scan > 0 && scan < 256) ? scan : KEYMAP.get(kc, 0);
        if (evdev == 0) {
            if (action == KeyEvent.ACTION_DOWN) {
                int uni = ev.getUnicodeChar();
                if (uni > 0 && (uni & KeyCharacterMap.COMBINING_ACCENT) == 0
                        && (host.isImeTextEditor() || host.isWaylandImeEnabled() || uni > 0x7f)) {
                    String s = new String(Character.toChars(uni));
                    host.commitImeKeyChars(s);
                    return true;
                }
            }
            return false;
        }

        int meta = ev.getMetaState();
        int dep = 0;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0) dep |= 1;
        if ((meta & KeyEvent.META_CTRL_ON) != 0)  dep |= 4;
        if ((meta & KeyEvent.META_ALT_ON) != 0)   dep |= 8;
        if ((meta & KeyEvent.META_META_ON) != 0)  dep |= 64;
        int lock = 0;
        if ((meta & KeyEvent.META_CAPS_LOCK_ON) != 0) lock |= 2;
        if ((meta & KeyEvent.META_NUM_LOCK_ON) != 0)  lock |= 16;
        if (scan == 0 && ((kc >= KeyEvent.KEYCODE_NUMPAD_0 && kc <= KeyEvent.KEYCODE_NUMPAD_9)
            || kc == KeyEvent.KEYCODE_NUMPAD_DOT)) {
            lock |= 16;
        }
        int t = (int) (ev.getEventTime() > 0 ? ev.getEventTime() : SystemClock.uptimeMillis());
        WaylandServer.key(wid, t, evdev, action == KeyEvent.ACTION_DOWN ? 1 : 0, dep, lock);
        if (action == KeyEvent.ACTION_UP && !isModifierEvdev(evdev)) {
            railLogic.onNonModifierKeyCompleted();
        }
        return true;
    }
}
