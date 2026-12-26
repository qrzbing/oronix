package today.honkai.oronix.input;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import today.honkai.oronix.GamepadServer;

/**
 * Observes InputManager device additions/removals/changes, probes physical alphabetic keyboards
 * (filtering gamepads), and tracks hardware-keyboard IME binding suppression transitions.
 */
final class HardwareKeyboardObserver {
    interface Host {
        Activity getHostActivity();
        boolean isHostAlive();
        String getHwKbdMode();
        void onHardwareKeyboardChanged();
    }

    static final class BindTransition {
        final boolean suppressBind;
        final boolean newlySuppressed;
        final boolean newlyUnsuppressed;

        BindTransition(boolean suppressBind, boolean newlySuppressed, boolean newlyUnsuppressed) {
            this.suppressBind = suppressBind;
            this.newlySuppressed = newlySuppressed;
            this.newlyUnsuppressed = newlyUnsuppressed;
        }
    }

    private final Host host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final InputManager.InputDeviceListener inputDeviceListener =
        new InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int deviceId) { handleInputDevicesChanged(); }
            @Override public void onInputDeviceRemoved(int deviceId) { handleInputDevicesChanged(); }
            @Override public void onInputDeviceChanged(int deviceId) { handleInputDevicesChanged(); }
        };

    private boolean cachedExternalAlphaKeyboard = false;
    private boolean cachedSuppressConfigHwKbd = false;
    private boolean externalKeyboardCacheInitialized = false;
    private boolean registered = false;
    private boolean lastHwKbdActive = false;
    private boolean lastSuppressBind = false;
    private boolean pendingUnsuppressFlush = false;

    HardwareKeyboardObserver(Host host) {
        this.host = host;
    }

    private InputManager getInputManager() {
        Activity a = host.getHostActivity();
        return a != null ? (InputManager) a.getSystemService(Context.INPUT_SERVICE) : null;
    }

    void initBaseline(Configuration cfg) {
        refreshCache();
        boolean hwKbd = isHardKeyboardActive(cfg);
        lastHwKbdActive = hwKbd;
        lastSuppressBind = isEditorBindingSuppressed(hwKbd, false);
    }

    void register() {
        if (registered) return;
        InputManager im = getInputManager();
        if (im == null) return;
        try {
            im.registerInputDeviceListener(inputDeviceListener, mainHandler);
            registered = true;
        } catch (Throwable ignored) {}
    }

    void unregister() {
        if (!registered) return;
        registered = false;
        InputManager im = getInputManager();
        if (im == null) return;
        try {
            im.unregisterInputDeviceListener(inputDeviceListener);
        } catch (Throwable ignored) {}
    }

    private void handleInputDevicesChanged() {
        if (!registered || !host.isHostAlive()) return;
        refreshCache();
        host.onHardwareKeyboardChanged();
    }

    void refreshCache() {
        externalKeyboardCacheInitialized = true;
        boolean foundExternal = false;
        boolean foundAnyRealAlpha = false;
        boolean foundNonPhysicalAlpha = false;
        try {
            InputManager im = getInputManager();
            int[] ids = im != null ? im.getInputDeviceIds() : InputDevice.getDeviceIds();
            if (ids != null) {
                for (int id : ids) {
                    InputDevice dev = im != null ? im.getInputDevice(id) : InputDevice.getDevice(id);
                    if (dev == null || dev.isVirtual() || !dev.isEnabled()) continue;
                    int sources = dev.getSources();
                    if (dev.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC) continue;
                    if (GamepadLogic.isNonPhysicalVirtualInputDevice(
                                dev.getName(), sources, dev.isExternal(),
                                dev.getVendorId(), dev.getProductId())
                            || GamepadServer.isGamepadInputDevice(dev)) {
                        foundNonPhysicalAlpha = true;
                        continue;
                    }
                    if ((sources & InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) continue;
                    boolean[] keys = dev.hasKeys(
                        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER);
                    if (keys != null && keys.length == 4 && keys[0] && keys[1] && keys[2] && keys[3]) {
                        foundAnyRealAlpha = true;
                        if (dev.isExternal()) foundExternal = true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        cachedExternalAlphaKeyboard = foundExternal;
        cachedSuppressConfigHwKbd = foundNonPhysicalAlpha && !foundAnyRealAlpha;
    }

    boolean isHardKeyboardActive(Configuration cfg) {
        if (!externalKeyboardCacheInitialized) refreshCache();
        boolean configHasHwKbd = !cachedSuppressConfigHwKbd
            && cfg != null
            && cfg.keyboard != Configuration.KEYBOARD_NOKEYS
            && cfg.keyboard != Configuration.KEYBOARD_UNDEFINED;
        boolean configHwKbdVisible = cfg != null
            && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
        return ImePolicyLogic.isHardwareKeyboardActive(
            configHasHwKbd, configHwKbdVisible, cachedExternalAlphaKeyboard);
    }

    boolean isEditorBindingSuppressed(boolean hwKbd, boolean manualOverride) {
        return ImePolicyLogic.shouldSuppressAndroidImeBinding(
            hwKbd, host.getHwKbdMode(), manualOverride);
    }

    boolean getLastHwKbdActive() {
        return lastHwKbdActive;
    }

    boolean consumeNewlyConnected(boolean hwKbd) {
        boolean newlyConnected = !lastHwKbdActive && hwKbd;
        lastHwKbdActive = hwKbd;
        return newlyConnected;
    }

    BindTransition evaluateBindTransition(boolean hwKbd, boolean manualOverride) {
        boolean suppressBind = isEditorBindingSuppressed(hwKbd, manualOverride);
        boolean newlySuppressed = !lastSuppressBind && suppressBind;
        boolean newlyUnsuppressed = lastSuppressBind && !suppressBind;
        lastSuppressBind = suppressBind;
        if (suppressBind) {
            pendingUnsuppressFlush = false;
        } else if (newlyUnsuppressed) {
            pendingUnsuppressFlush = true;
        }
        return new BindTransition(suppressBind, newlySuppressed, newlyUnsuppressed);
    }

    void recordPolicy(boolean hwKbd, boolean suppressBind) {
        lastHwKbdActive = hwKbd;
        lastSuppressBind = suppressBind;
        if (suppressBind) pendingUnsuppressFlush = false;
    }

    void recordSuppressBind(boolean suppressBind) {
        lastSuppressBind = suppressBind;
        if (suppressBind) pendingUnsuppressFlush = false;
    }

    boolean isPendingUnsuppressFlush() {
        return pendingUnsuppressFlush;
    }

    void clearPendingUnsuppressFlush() {
        pendingUnsuppressFlush = false;
    }
}
