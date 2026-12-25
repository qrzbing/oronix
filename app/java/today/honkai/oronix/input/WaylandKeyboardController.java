package today.honkai.oronix.input;

import android.os.SystemClock;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

/**
 * Translates Android keyboard events and synthetic evdev keys into Wayland seat key events
 * for any WaylandKeyHost (WaylandActivity or TouchpadControllerActivity), coordinating
 * ModifierRailLogic chords, Ctrl+Alt+G pointer-constraint escape, Alt+Tab switching,
 * stylus eraser keycodes, and mouse back/forward navigation suppression.
 */
public final class WaylandKeyboardController {
    public static final int EVDEV_ESC = 1;
    public static final int EVDEV_Z = 44;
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
        KEYMAP.put(KeyEvent.KEYCODE_MENU, KeybindingLogic.EVDEV_MENU);
        KEYMAP.put(KeyEvent.KEYCODE_BREAK, KeybindingLogic.EVDEV_PAUSE);
        KEYMAP.put(KeyEvent.KEYCODE_SYSRQ, 99);
        KEYMAP.put(KeyEvent.KEYCODE_SCROLL_LOCK, 70);
    }

    private static final int MAX_PRE_IME_TRACKED_KEYS = 16;
    private static final int MAX_BRIDGED_PRESSED_KEYS = 32;
    private static final int MAX_DESKTOP_TRACKED_KEYS = 16;
    private static final int MAX_GUEST_PRESSED_KEYS = 32;

    private final WaylandKeyHost host;
    private final ModifierRailLogic railLogic;
    private final KeybindingLogic.RuntimeState runtimeState = new KeybindingLogic.RuntimeState();
    private final KeyBridgeLogic.ModWatermark modWatermark = new KeyBridgeLogic.ModWatermark();
    private final KeyBridgeLogic.ModWatermark.ModResolution modRes = new KeyBridgeLogic.ModWatermark.ModResolution();
    private final int[] preImeInterceptedKeyCodes = new int[MAX_PRE_IME_TRACKED_KEYS];
    private int preImeInterceptedCount = 0;
    private final int[] bridgedPressedEvdev = new int[MAX_BRIDGED_PRESSED_KEYS];
    private int bridgedPressedCount = 0;
    private final int[] desktopSwallowedRaw = new int[MAX_DESKTOP_TRACKED_KEYS];
    private int desktopSwallowedCount = 0;
    private final int[] desktopConsumedModRaw = new int[MAX_DESKTOP_TRACKED_KEYS];
    private int desktopConsumedModCount = 0;
    private final int[] guestPressedEvdev = new int[MAX_GUEST_PRESSED_KEYS];
    private final int[] guestPressedWinId = new int[MAX_GUEST_PRESSED_KEYS];
    private int guestPressedCount = 0;

    private boolean hasPreImeUnhandledStamp = false;
    private long preImeUnhandledEventTime = 0L;
    private long preImeUnhandledDownTime = 0L;
    private int preImeUnhandledAction = -1;
    private int preImeUnhandledKeyCode = 0;
    private int preImeUnhandledScanCode = 0;
    private int preImeUnhandledRepeat = 0;

    public WaylandKeyboardController(WaylandKeyHost host, ModifierRailLogic railLogic) {
        this.host = host;
        this.railLogic = railLogic;
    }

    public static int resolveRawEvdev(KeyEvent ev) {
        if (ev == null) return 0;
        int scan = ev.getScanCode();
        if (scan > 0 && scan < 256) return scan;
        return KEYMAP.get(ev.getKeyCode(), 0);
    }

    public static int extractRawSideMods(KeyEvent ev) {
        if (ev == null) return 0;
        int meta = ev.getMetaState();
        int raw = 0;
        if ((meta & KeyEvent.META_SHIFT_LEFT_ON) != 0) raw |= KeybindingLogic.RAW_SHIFT_L;
        if ((meta & KeyEvent.META_SHIFT_RIGHT_ON) != 0) raw |= KeybindingLogic.RAW_SHIFT_R;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0
                && (raw & (KeybindingLogic.RAW_SHIFT_L | KeybindingLogic.RAW_SHIFT_R)) == 0) {
            raw |= KeybindingLogic.RAW_SHIFT_L;
        }
        if ((meta & KeyEvent.META_CTRL_LEFT_ON) != 0) raw |= KeybindingLogic.RAW_CTRL_L;
        if ((meta & KeyEvent.META_CTRL_RIGHT_ON) != 0) raw |= KeybindingLogic.RAW_CTRL_R;
        if ((meta & KeyEvent.META_CTRL_ON) != 0
                && (raw & (KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_CTRL_R)) == 0) {
            raw |= KeybindingLogic.RAW_CTRL_L;
        }
        if ((meta & KeyEvent.META_ALT_LEFT_ON) != 0) raw |= KeybindingLogic.RAW_ALT_L;
        if ((meta & KeyEvent.META_ALT_RIGHT_ON) != 0) raw |= KeybindingLogic.RAW_ALT_R;
        if ((meta & KeyEvent.META_ALT_ON) != 0
                && (raw & (KeybindingLogic.RAW_ALT_L | KeybindingLogic.RAW_ALT_R)) == 0) {
            raw |= KeybindingLogic.RAW_ALT_L;
        }
        if ((meta & KeyEvent.META_META_LEFT_ON) != 0) raw |= KeybindingLogic.RAW_SUPER_L;
        if ((meta & KeyEvent.META_META_RIGHT_ON) != 0) raw |= KeybindingLogic.RAW_SUPER_R;
        if ((meta & KeyEvent.META_META_ON) != 0
                && (raw & (KeybindingLogic.RAW_SUPER_L | KeybindingLogic.RAW_SUPER_R)) == 0) {
            raw |= KeybindingLogic.RAW_SUPER_L;
        }
        return raw;
    }

    public static int extractRawLockMods(KeyEvent ev, int scan, int kc) {
        if (ev == null) return 0;
        int meta = ev.getMetaState();
        int lock = 0;
        if ((meta & KeyEvent.META_CAPS_LOCK_ON) != 0) lock |= KeybindingLogic.LOCK_CAPS;
        if ((meta & KeyEvent.META_NUM_LOCK_ON) != 0) lock |= KeybindingLogic.LOCK_NUM;
        if (scan == 0 && ((kc >= KeyEvent.KEYCODE_NUMPAD_0 && kc <= KeyEvent.KEYCODE_NUMPAD_9)
                || kc == KeyEvent.KEYCODE_NUMPAD_DOT)) {
            lock |= KeybindingLogic.LOCK_NUM;
        }
        return lock;
    }

    private int resolveContextFlags(int wid) {
        int flags = host.getKeyContextFlags();
        if (host.isPointerLockedOrCaptured()
                || (wid > 0 && WaylandServer.hasActivePointerConstraint(wid))) {
            flags |= KeybindingLogic.CTX_POINTER_LOCKED;
        }
        return flags;
    }

    private static boolean isSystemKey(int kc) {
        return kc == KeyEvent.KEYCODE_BACK
            || kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN
            || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER
            || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH;
    }

    private boolean isPreImeKeyTracked(int kc) {
        for (int i = 0; i < preImeInterceptedCount; i++) {
            if (preImeInterceptedKeyCodes[i] == kc) return true;
        }
        return false;
    }

    private void trackPreImeKeyDown(int kc) {
        if (isPreImeKeyTracked(kc)) return;
        if (preImeInterceptedCount < preImeInterceptedKeyCodes.length) {
            preImeInterceptedKeyCodes[preImeInterceptedCount++] = kc;
        } else {
            System.arraycopy(preImeInterceptedKeyCodes, 1, preImeInterceptedKeyCodes, 0,
                preImeInterceptedKeyCodes.length - 1);
            preImeInterceptedKeyCodes[preImeInterceptedKeyCodes.length - 1] = kc;
        }
    }

    private void untrackPreImeKeyDown(int kc) {
        for (int i = 0; i < preImeInterceptedCount; i++) {
            if (preImeInterceptedKeyCodes[i] == kc) {
                int remaining = --preImeInterceptedCount - i;
                if (remaining > 0) {
                    System.arraycopy(preImeInterceptedKeyCodes, i + 1, preImeInterceptedKeyCodes, i, remaining);
                }
                preImeInterceptedKeyCodes[preImeInterceptedCount] = 0;
                return;
            }
        }
    }

    public void resetEscapeState() {
        runtimeState.reset();
        modWatermark.reset();
        preImeInterceptedCount = 0;
        bridgedPressedCount = 0;
        desktopSwallowedCount = 0;
        desktopConsumedModCount = 0;
        guestPressedCount = 0;
        clearPreImeUnhandledStamp();
    }

    public void resetForModalOverlay() {
        runtimeState.resetGuestPressed();
        modWatermark.reset();
        preImeInterceptedCount = 0;
        bridgedPressedCount = 0;
        desktopSwallowedCount = 0;
        desktopConsumedModCount = 0;
        guestPressedCount = 0;
        clearPreImeUnhandledStamp();
    }

    private void clearPreImeUnhandledStamp() {
        hasPreImeUnhandledStamp = false;
    }

    private void recordPreImeUnhandledStamp(KeyEvent ev) {
        hasPreImeUnhandledStamp = true;
        preImeUnhandledEventTime = ev.getEventTime();
        preImeUnhandledDownTime = ev.getDownTime();
        preImeUnhandledAction = ev.getAction();
        preImeUnhandledKeyCode = ev.getKeyCode();
        preImeUnhandledScanCode = ev.getScanCode();
        preImeUnhandledRepeat = ev.getRepeatCount();
    }

    private boolean consumePreImeUnhandledStamp(KeyEvent ev) {
        if (!hasPreImeUnhandledStamp) return false;
        boolean match = ev.getEventTime() == preImeUnhandledEventTime
            && ev.getDownTime() == preImeUnhandledDownTime
            && ev.getAction() == preImeUnhandledAction
            && ev.getKeyCode() == preImeUnhandledKeyCode
            && ev.getScanCode() == preImeUnhandledScanCode
            && ev.getRepeatCount() == preImeUnhandledRepeat;
        hasPreImeUnhandledStamp = false;
        return match;
    }

    private boolean isDesktopSwallowed(int rawEvdev) {
        if (rawEvdev <= 0) return false;
        for (int i = 0; i < desktopSwallowedCount; i++) {
            if (desktopSwallowedRaw[i] == rawEvdev) return true;
        }
        return false;
    }

    private void addDesktopSwallowed(int rawEvdev) {
        if (rawEvdev <= 0 || isDesktopSwallowed(rawEvdev)) return;
        if (desktopSwallowedCount < desktopSwallowedRaw.length) {
            desktopSwallowedRaw[desktopSwallowedCount++] = rawEvdev;
        } else {
            System.arraycopy(desktopSwallowedRaw, 1, desktopSwallowedRaw, 0,
                desktopSwallowedRaw.length - 1);
            desktopSwallowedRaw[desktopSwallowedRaw.length - 1] = rawEvdev;
        }
    }

    private boolean removeDesktopSwallowed(int rawEvdev) {
        if (rawEvdev <= 0) return false;
        for (int i = 0; i < desktopSwallowedCount; i++) {
            if (desktopSwallowedRaw[i] == rawEvdev) {
                int remaining = --desktopSwallowedCount - i;
                if (remaining > 0) {
                    System.arraycopy(desktopSwallowedRaw, i + 1, desktopSwallowedRaw, i, remaining);
                }
                desktopSwallowedRaw[desktopSwallowedCount] = 0;
                return true;
            }
        }
        return false;
    }

    private void addDesktopConsumedMod(int rawEvdev) {
        if (rawEvdev <= 0) return;
        for (int i = 0; i < desktopConsumedModCount; i++) {
            if (desktopConsumedModRaw[i] == rawEvdev) return;
        }
        if (desktopConsumedModCount < desktopConsumedModRaw.length) {
            desktopConsumedModRaw[desktopConsumedModCount++] = rawEvdev;
        } else {
            System.arraycopy(desktopConsumedModRaw, 1, desktopConsumedModRaw, 0,
                desktopConsumedModRaw.length - 1);
            desktopConsumedModRaw[desktopConsumedModRaw.length - 1] = rawEvdev;
        }
    }

    private boolean removeDesktopConsumedMod(int rawEvdev) {
        if (rawEvdev <= 0) return false;
        for (int i = 0; i < desktopConsumedModCount; i++) {
            if (desktopConsumedModRaw[i] == rawEvdev) {
                int remaining = --desktopConsumedModCount - i;
                if (remaining > 0) {
                    System.arraycopy(desktopConsumedModRaw, i + 1, desktopConsumedModRaw, i, remaining);
                }
                desktopConsumedModRaw[desktopConsumedModCount] = 0;
                return true;
            }
        }
        return false;
    }

    private void trackGuestPressed(int effEvdev, int winId) {
        if (effEvdev <= 0 || winId <= 0) return;
        for (int i = 0; i < guestPressedCount; i++) {
            if (guestPressedEvdev[i] == effEvdev) {
                guestPressedWinId[i] = winId;
                return;
            }
        }
        if (guestPressedCount < guestPressedEvdev.length) {
            guestPressedEvdev[guestPressedCount] = effEvdev;
            guestPressedWinId[guestPressedCount] = winId;
            guestPressedCount++;
        } else {
            System.arraycopy(guestPressedEvdev, 1, guestPressedEvdev, 0, guestPressedEvdev.length - 1);
            System.arraycopy(guestPressedWinId, 1, guestPressedWinId, 0, guestPressedWinId.length - 1);
            guestPressedEvdev[guestPressedEvdev.length - 1] = effEvdev;
            guestPressedWinId[guestPressedWinId.length - 1] = winId;
        }
    }

    private int untrackGuestPressed(int effEvdev) {
        if (effEvdev <= 0) return 0;
        for (int i = 0; i < guestPressedCount; i++) {
            if (guestPressedEvdev[i] == effEvdev) {
                int sentWinId = guestPressedWinId[i];
                int remaining = --guestPressedCount - i;
                if (remaining > 0) {
                    System.arraycopy(guestPressedEvdev, i + 1, guestPressedEvdev, i, remaining);
                    System.arraycopy(guestPressedWinId, i + 1, guestPressedWinId, i, remaining);
                }
                guestPressedEvdev[guestPressedCount] = 0;
                guestPressedWinId[guestPressedCount] = 0;
                return sentWinId;
            }
        }
        return 0;
    }

    private boolean isBridgedPressed(int rawEvdev) {
        if (rawEvdev <= 0) return false;
        for (int i = 0; i < bridgedPressedCount; i++) {
            if (bridgedPressedEvdev[i] == rawEvdev) return true;
        }
        return false;
    }

    private void trackBridgedPressed(int rawEvdev) {
        if (rawEvdev <= 0) return;
        for (int i = 0; i < bridgedPressedCount; i++) {
            if (bridgedPressedEvdev[i] == rawEvdev) return;
        }
        if (bridgedPressedCount < bridgedPressedEvdev.length) {
            bridgedPressedEvdev[bridgedPressedCount++] = rawEvdev;
        } else {
            System.arraycopy(bridgedPressedEvdev, 1, bridgedPressedEvdev, 0,
                bridgedPressedEvdev.length - 1);
            bridgedPressedEvdev[bridgedPressedEvdev.length - 1] = rawEvdev;
        }
    }

    private void untrackBridgedPressed(int rawEvdev) {
        for (int i = 0; i < bridgedPressedCount; i++) {
            if (bridgedPressedEvdev[i] == rawEvdev) {
                int remaining = --bridgedPressedCount - i;
                if (remaining > 0) {
                    System.arraycopy(bridgedPressedEvdev, i + 1, bridgedPressedEvdev, i, remaining);
                }
                bridgedPressedEvdev[bridgedPressedCount] = 0;
                return;
            }
        }
    }

    public boolean dispatchBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease) {
        if (ev == null) return false;
        return dispatchKeyEventInternal(ev, true, syntheticRelease);
    }

    public boolean dispatchBridgedStartMenuModalKeyEvent(KeyEvent ev, boolean syntheticRelease) {
        if (ev == null) return false;
        if (syntheticRelease) {
            int rawEvdev = resolveRawEvdev(ev);
            if (rawEvdev > 0) {
                untrackBridgedPressed(rawEvdev);
                long evTime = ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
                modWatermark.resolve(evTime, rawEvdev, false, 0, 0, true, modRes);
                runtimeState.evaluateModalStartMenu(
                    host.getKeybindingConfig(), rawEvdev, false, 0,
                    modRes.evalRawSideMods, modRes.evalRawLockMods,
                    railLogic.getActiveVirtualModMask(),
                    resolveContextFlags(host.getKeyWinId()) | KeybindingLogic.CTX_START_MENU_OPEN);
            }
            return true;
        }
        return dispatchStartMenuModalKeyEvent(ev);
    }

    public void onKeyBridgeDisconnected() {
        int count = bridgedPressedCount;
        if (count <= 0) return;
        int[] toRelease = new int[count];
        System.arraycopy(bridgedPressedEvdev, 0, toRelease, 0, count);
        bridgedPressedCount = 0;

        int wid = host.getKeyWinId();
        KeybindingLogic.Config cfg = host.getKeybindingConfig();
        int virtualMods = railLogic.getActiveVirtualModMask();
        int contextFlags = resolveContextFlags(wid);
        long nowMs = SystemClock.uptimeMillis();
        int t = (int) nowMs;
        for (int i = 0; i < count; i++) {
            int rawEvdev = toRelease[i];
            if (rawEvdev <= 0) continue;
            modWatermark.resolve(
                nowMs, rawEvdev, false,
                modWatermark.getLastRawSideMods(), modWatermark.getLastRawLockMods(),
                true, modRes);
            KeybindingLogic.EvalResult res = runtimeState.evaluate(
                cfg, rawEvdev, false, 0,
                modRes.evalRawSideMods, modRes.evalRawLockMods, virtualMods, contextFlags);
            if (removeDesktopSwallowed(rawEvdev)) {
                continue;
            }
            if (res.kind == KeybindingLogic.EvalResult.Kind.FORWARD) {
                boolean isMod = KeybindingLogic.isModifierEvdev(res.evdev);
                boolean allowDesktop = host.hasDesktopKeyInterceptor()
                    && (contextFlags & (KeybindingLogic.CTX_POINTER_LOCKED | KeybindingLogic.CTX_START_MENU_OPEN)) == 0;
                if (allowDesktop) {
                    int effMods = (res.depressedMods | virtualMods) & DesktopSpiVersion.MOD_MASK;
                    boolean consumed = host.onDesktopKeyEvent(
                        DesktopSession.KEY_UP, res.evdev, effMods, res.lockedMods,
                        0, nowMs, true, true);
                    if (isMod) removeDesktopConsumedMod(rawEvdev);
                    int sentWinId = untrackGuestPressed(res.evdev);
                    if (consumed) {
                        int afterWid = host.getKeyWinId();
                        if (sentWinId > 0 && host.isKeyHostActive()) {
                            if (afterWid == sentWinId && afterWid > 0) {
                                WaylandServer.key(afterWid, t, res.evdev, 0, res.depressedMods, res.lockedMods);
                            } else if (afterWid > 0) {
                                WaylandServer.key(afterWid, t, 0, 0, res.depressedMods, res.lockedMods);
                            }
                        }
                        continue;
                    }
                    if (isMod && sentWinId <= 0) {
                        continue;
                    }
                } else {
                    untrackGuestPressed(res.evdev);
                }
                int targetWid = host.getKeyWinId();
                if (targetWid > 0 && host.isKeyHostActive()) {
                    WaylandServer.key(targetWid, t, res.evdev, 0, res.depressedMods, res.lockedMods);
                }
            }
        }
    }

    public boolean dispatchKeyEventPreIme(KeyEvent ev) {
        if (ev == null) return false;
        int action = ev.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;

        int wid = host.getKeyWinId();
        boolean hasDesktopInterceptor = host.hasDesktopKeyInterceptor();
        /* Allow Pre-IME shortcut interception on empty desktop workspaces when a WM plugin is active (D2 §1.7 L2). */
        if (wid <= 0 && !hasDesktopInterceptor) return false;

        int kc = ev.getKeyCode();
        int src = ev.getSource();
        boolean isVirtualKeyboard = ev.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD;
        boolean sysKey = isSystemKey(kc);
        boolean isGamepadSource =
            (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        boolean imeComposing = host.isImeComposing();
        boolean hasCtrlAltMeta = ev.isCtrlPressed() || ev.isAltPressed() || ev.isMetaPressed();
        boolean isShiftSpace = kc == KeyEvent.KEYCODE_SPACE && ev.isShiftPressed() && !hasCtrlAltMeta;
        int rawEvdev = resolveRawEvdev(ev);
        int rawSideMods = extractRawSideMods(ev);
        int contextFlags = resolveContextFlags(wid);
        KeybindingLogic.Config cfg = host.getKeybindingConfig();
        boolean forcePreImeKey = isDesktopSwallowed(rawEvdev)
            || runtimeState.shouldForcePreIme(
                cfg, rawEvdev, rawSideMods, railLogic.getActiveVirtualModMask(), contextFlags);
        boolean trackedPreImeDown = isPreImeKeyTracked(kc);

        if (!ImePolicyLogic.shouldInterceptKeyPreIme(
                isVirtualKeyboard, sysKey, isGamepadSource, imeComposing,
                hasCtrlAltMeta, isShiftSpace, forcePreImeKey, trackedPreImeDown)) {
            return false;
        }

        clearPreImeUnhandledStamp();
        boolean handled = dispatchKeyEvent(ev);
        if (!handled) {
            recordPreImeUnhandledStamp(ev);
        }
        if (action == KeyEvent.ACTION_UP) {
            untrackPreImeKeyDown(kc);
        } else if (handled && (host.getKeyContextFlags() & KeybindingLogic.CTX_START_MENU_OPEN) == 0) {
            trackPreImeKeyDown(kc);
        }
        return handled;
    }

    public boolean dispatchStartMenuModalKeyEvent(KeyEvent ev) {
        if (ev == null) return false;
        int action = ev.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;

        int kc = ev.getKeyCode();
        if (isSystemKey(kc)) return false;
        if (ev.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        int src = ev.getSource();
        if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            return false;
        }

        int rawEvdev = resolveRawEvdev(ev);
        if (rawEvdev <= 0) return false;

        int wid = host.getKeyWinId();
        KeybindingLogic.Config cfg = host.getKeybindingConfig();
        long evTime = ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        int rawSideMods = extractRawSideMods(ev);
        int rawLockMods = extractRawLockMods(ev, ev.getScanCode(), kc);
        boolean isDown = action == KeyEvent.ACTION_DOWN;
        modWatermark.resolve(evTime, rawEvdev, isDown, rawSideMods, rawLockMods, false, modRes);
        int contextFlags = resolveContextFlags(wid) | KeybindingLogic.CTX_START_MENU_OPEN;
        KeybindingLogic.EvalResult res = runtimeState.evaluateModalStartMenu(
            cfg, rawEvdev, isDown, ev.getRepeatCount(),
            modRes.evalRawSideMods, modRes.evalRawLockMods, railLogic.getActiveVirtualModMask(), contextFlags);
        if (res == null) return false;
        if (res.kind == KeybindingLogic.EvalResult.Kind.SWALLOW) return true;
        if (res.kind == KeybindingLogic.EvalResult.Kind.HOST_ACTION
                && res.action == KeybindingLogic.Action.EXT_START_MENU) {
            if (host.onToggleStartMenu() && res.consumeVirtualOneShot) {
                railLogic.onNonModifierKeyCompleted();
            }
            return true;
        }
        return false;
    }

    public void sendSyntheticKey(int evdev, boolean shift) {
        int wid = host.getKeyWinId();
        if (wid <= 0 || evdev <= 0) return;
        int savedVirt = railLogic.getActiveVirtualModMask();
        boolean tempShift = shift && (savedVirt & ModifierRailLogic.MOD_SHIFT) == 0;
        if (tempShift) {
            WaylandServer.setVirtualModifiers(wid, savedVirt | ModifierRailLogic.MOD_SHIFT);
        } else if (savedVirt != 0) {
            WaylandServer.setVirtualModifiers(wid, savedVirt);
        }
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.key(wid, t, evdev, 1, -1, -1);
        WaylandServer.key(wid, t, evdev, 0, -1, -1);
        if (tempShift) {
            WaylandServer.setVirtualModifiers(wid, savedVirt);
        }
        if (!KeybindingLogic.isModifierEvdev(evdev)) railLogic.onNonModifierKeyCompleted();
    }

    public void sendPlainKey(int evdev, boolean shift) {
        int wid = host.getKeyWinId();
        if (wid <= 0 || evdev <= 0) return;
        int savedVirt = railLogic.getActiveVirtualModMask();
        int plainMask = shift ? ModifierRailLogic.MOD_SHIFT : 0;
        boolean needSwap = savedVirt != plainMask;
        if (needSwap || plainMask != 0) {
            WaylandServer.setVirtualModifiers(wid, plainMask);
        }
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.key(wid, t, evdev, 1, -1, -1);
        WaylandServer.key(wid, t, evdev, 0, -1, -1);
        if (needSwap) {
            WaylandServer.setVirtualModifiers(wid, savedVirt);
        }
    }

    public void consumeVirtualModifiersAfterKey() {
        railLogic.onNonModifierKeyCompleted();
    }

    public void sendIsolatedChord(int evdev, int chordMods) {
        sendIsolatedChord(evdev, chordMods, true);
    }

    public void sendIsolatedChord(int evdev, int chordMods, boolean consumeVirtualMods) {
        int wid = host.getKeyWinId();
        if (wid <= 0 || evdev <= 0) return;
        if (consumeVirtualMods) {
            railLogic.onNonModifierKeyCompleted();
        }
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

    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (ev == null) return false;
        if (consumePreImeUnhandledStamp(ev)) return false;
        return dispatchKeyEventInternal(ev, false, false);
    }

    @SuppressWarnings("deprecation")
    private boolean dispatchKeyEventInternal(KeyEvent ev, boolean fromBridge, boolean syntheticRelease) {
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        int wid = host.getKeyWinId();
        if (!fromBridge && (kc == KEYCODE_STYLUS_BUTTON_TAIL_CODE || kc == KEYCODE_OPLUS_PENCIL_BTN1)) {
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) host.onStylusEraserToggle();
            return true;
        }
        if (!fromBridge
                && (ev.isFromSource(InputDevice.SOURCE_MOUSE) || ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE))
                && host.shouldSuppressMouseNavKey(kc, SystemClock.uptimeMillis())) {
            return true;
        }
        if (isSystemKey(kc)) {
            return false;
        }
        if (!fromBridge && action == KeyEvent.ACTION_MULTIPLE && wid > 0) {
            String chars = ev.getCharacters();
            if (chars != null && !chars.isEmpty()
                    && (host.isImeTextEditor() || host.isWaylandImeEnabled() || ImePolicyLogic.containsNonAscii(chars))) {
                host.commitImeKeyChars(chars);
                return true;
            }
        }
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }

        int rawEvdev = resolveRawEvdev(ev);
        if (rawEvdev == 0) {
            if (fromBridge || wid <= 0) return false;
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) return true;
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

        boolean isDown = action == KeyEvent.ACTION_DOWN;
        if (syntheticRelease) isDown = false;
        boolean wasBridgedPressed = syntheticRelease && isBridgedPressed(rawEvdev);

        KeybindingLogic.Config cfg = host.getKeybindingConfig();
        int scan = ev.getScanCode();
        long evTime = ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        int rawSideMods = extractRawSideMods(ev);
        int rawLockMods = extractRawLockMods(ev, scan, kc);
        modWatermark.resolve(evTime, rawEvdev, isDown, rawSideMods, rawLockMods, syntheticRelease, modRes);

        int virtualMods = railLogic.getActiveVirtualModMask();
        int contextFlags = resolveContextFlags(wid);

        KeybindingLogic.EvalResult res = runtimeState.evaluate(
            cfg, rawEvdev, isDown, ev.getRepeatCount(),
            modRes.evalRawSideMods, modRes.evalRawLockMods, virtualMods, contextFlags);

        if (res.kind == KeybindingLogic.EvalResult.Kind.HOST_ACTION) {
            if (syntheticRelease) {
                untrackBridgedPressed(rawEvdev);
                return true;
            }
            if (res.action == KeybindingLogic.Action.UNLOCK_POINTER) {
                host.onEscapePointerConstraint(evTime);
                return true;
            }
            if (res.action == KeybindingLogic.Action.EXT_CYCLE_WINDOW) {
                boolean cycled = host.onExternalAltTab(res.reverse);
                if (cycled && res.consumeVirtualOneShot) {
                    railLogic.onNonModifierKeyCompleted();
                }
                return true;
            }
            if (res.action == KeybindingLogic.Action.EXT_START_MENU) {
                if (host.onToggleStartMenu() && res.consumeVirtualOneShot) {
                    railLogic.onNonModifierKeyCompleted();
                }
                return true;
            }
            return true;
        }
        if (res.kind == KeybindingLogic.EvalResult.Kind.SWALLOW) {
            if (!isDown) untrackBridgedPressed(rawEvdev);
            return true;
        }

        if (fromBridge) {
            if (isDown) trackBridgedPressed(rawEvdev);
            else untrackBridgedPressed(rawEvdev);
        } else if (!isDown) {
            untrackBridgedPressed(rawEvdev);
        }

        /* L3 swallowed key-up absorption for keys previously consumed by the desktop WM plugin. */
        if (isDown) {
            removeDesktopSwallowed(rawEvdev);
        } else if (removeDesktopSwallowed(rawEvdev)) {
            untrackBridgedPressed(rawEvdev);
            if (modRes.needsPostModSync && wid > 0 && !(syntheticRelease && !host.isKeyHostActive())) {
                int syncDep = runtimeState.computeCurrentEffectiveDepressed(cfg, modRes.syncRawSideMods);
                int syncLock = runtimeState.computeCurrentEffectiveLocked(cfg, modRes.syncRawLockMods);
                WaylandServer.key(wid, (int) evTime, 0, 0, syncDep, syncLock);
            }
            return true;
        }

        /* Drop stale/redundant synthetic releases that were never tracked as bridged-pressed. */
        if (syntheticRelease && !wasBridgedPressed) {
            return true;
        }

        /* L4/L5: Pointer-locked games bypass desktop WM shortcuts; otherwise route post-remap
         * normalized (effEvdev, effMods) to the desktop WM plugin even on empty workspaces (wid <= 0). */
        boolean allowDesktopInterceptor = host.hasDesktopKeyInterceptor()
            && (contextFlags & (KeybindingLogic.CTX_POINTER_LOCKED | KeybindingLogic.CTX_START_MENU_OPEN)) == 0;
        if (allowDesktopInterceptor) {
            int effMods = (res.depressedMods | virtualMods) & DesktopSpiVersion.MOD_MASK;
            int spiAction = isDown ? DesktopSession.KEY_DOWN : DesktopSession.KEY_UP;
            boolean isMod = KeybindingLogic.isModifierEvdev(res.evdev);
            boolean desktopConsumed = host.onDesktopKeyEvent(
                spiAction, res.evdev, effMods, res.lockedMods,
                ev.getRepeatCount(), evTime, fromBridge, syntheticRelease);
            if (desktopConsumed) {
                if (isDown) {
                    if (!isMod) {
                        addDesktopSwallowed(rawEvdev);
                        if (!syntheticRelease) railLogic.onNonModifierKeyCompleted();
                    } else {
                        addDesktopConsumedMod(rawEvdev);
                    }
                } else {
                    if (isMod) removeDesktopConsumedMod(rawEvdev);
                    int sentWinId = untrackGuestPressed(res.evdev);
                    int afterWid = host.getKeyWinId();
                    if (sentWinId > 0 && !(syntheticRelease && !host.isKeyHostActive())) {
                        int t = (int) evTime;
                        if (afterWid == sentWinId && afterWid > 0) {
                            WaylandServer.key(afterWid, t, res.evdev, 0, res.depressedMods, res.lockedMods);
                            if (modRes.needsPostModSync) {
                                int syncDep = runtimeState.computeCurrentEffectiveDepressed(cfg, modRes.syncRawSideMods);
                                int syncLock = runtimeState.computeCurrentEffectiveLocked(cfg, modRes.syncRawLockMods);
                                WaylandServer.key(afterWid, t, 0, 0, syncDep, syncLock);
                            }
                        } else if (afterWid > 0) {
                            int syncDep = modRes.needsPostModSync
                                ? runtimeState.computeCurrentEffectiveDepressed(cfg, modRes.syncRawSideMods)
                                : res.depressedMods;
                            int syncLock = modRes.needsPostModSync
                                ? runtimeState.computeCurrentEffectiveLocked(cfg, modRes.syncRawLockMods)
                                : res.lockedMods;
                            WaylandServer.key(afterWid, t, 0, 0, syncDep, syncLock);
                        }
                    }
                }
                return true;
            }
            if (!isDown && isMod && removeDesktopConsumedMod(rawEvdev)) {
                /* Modifier DOWN was consumed by desktop plugin and never sent to Linux; do not leak orphan UP. */
                return true;
            }
        }

        /* Never let a stale/inactive synthetic release call WaylandServer.key() and re-focus
         * an unfocused Wayland surface (nativeKey() calls focus_win_keyboard()). */
        if (syntheticRelease && !host.isKeyHostActive()) {
            return true;
        }

        /* L7: Forward to focused Wayland window (re-read wid in case plugin updated focus). */
        int targetWid = host.getKeyWinId();
        if (targetWid <= 0) {
            return false;
        }
        int t = (int) evTime;
        WaylandServer.key(targetWid, t, res.evdev, isDown ? 1 : 0, res.depressedMods, res.lockedMods);
        if (isDown) trackGuestPressed(res.evdev, targetWid);
        else untrackGuestPressed(res.evdev);
        if (modRes.needsPostModSync) {
            int syncDep = runtimeState.computeCurrentEffectiveDepressed(cfg, modRes.syncRawSideMods);
            int syncLock = runtimeState.computeCurrentEffectiveLocked(cfg, modRes.syncRawLockMods);
            WaylandServer.key(targetWid, t, 0, 0, syncDep, syncLock);
        }
        if (res.consumeVirtualOneShot && !syntheticRelease) {
            railLogic.onNonModifierKeyCompleted();
        }
        return true;
    }
}
