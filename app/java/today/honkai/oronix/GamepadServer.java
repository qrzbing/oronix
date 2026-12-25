package today.honkai.oronix;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.system.Os;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseBooleanArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReferenceArray;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.input.GamepadApi31;
import today.honkai.oronix.input.GamepadLogic;

/**
 * Reference-counted virtual gamepad bridge singleton (libgpbridge.so).
 *
 * Tracks physical Android gamepads via InputManager, translates KeyEvent and
 * MotionEvent streams on the UI thread into atomic evdev frames, routes focus
 * across running Linux instances with 80ms blur debounce, and dispatches Linux
 * FF_RUMBLE upcalls to API 31+ dual-motor VibratorManager or legacy Vibrator.
 */
public final class GamepadServer {
    private static final String TAG = "OronixGP";
    private static final int MAX_DEVICES = 16;
    private static final int MAX_FRAME_EVENTS = 32;

    private static final class Native {
        static { System.loadLibrary("gpbridge"); }
        static void ensureLoaded() {}
    }

    public static final class DeviceInfo {
        public final int slot;
        final int androidDeviceId;
        public final String name;
        public final int motorCount;
        public final boolean rumbleSupported;

        public DeviceInfo(int slot, int androidDeviceId, String name, int motorCount, boolean rumbleSupported) {
            this.slot = slot;
            this.androidDeviceId = androidDeviceId;
            this.name = name != null ? name : "";
            this.motorCount = motorCount;
            this.rumbleSupported = rumbleSupported;
        }
    }

    private static final class AxisSpec {
        final int sources;
        final int motorCount;
        final boolean rumbleSupported;
        final int flatX;
        final int flatY;
        final boolean hasAxisZ;
        final boolean hasAxisRZ;
        final boolean hasLTrigger;
        final float lTrigMin, lTrigMax;
        final boolean hasBrake;
        final float brakeMin, brakeMax;
        final boolean hasRTrigger;
        final float rTrigMin, rTrigMax;
        final boolean hasGas;
        final float gasMin, gasMax;
        final boolean hasRx;
        final float rxMin, rxMax;
        final boolean hasRy;
        final float ryMin, ryMax;
        final boolean useRxAsLTrigger;
        final boolean useRyAsRTrigger;
        final boolean useRxRyAsRightStick;
        final boolean hasHatX;
        final boolean hasHatY;

        AxisSpec(InputDevice dev) {
            this.sources = dev.getSources();
            this.motorCount = queryMotorCount(dev);
            this.rumbleSupported = this.motorCount > 0;

            InputDevice.MotionRange mrX = getJoystickRange(dev, MotionEvent.AXIS_X);
            InputDevice.MotionRange mrY = getJoystickRange(dev, MotionEvent.AXIS_Y);
            this.flatX = mrX != null ? GamepadLogic.normalizeFlat(mrX.getFlat()) : 0;
            this.flatY = mrY != null ? GamepadLogic.normalizeFlat(mrY.getFlat()) : 0;

            InputDevice.MotionRange mrZ = getJoystickRange(dev, MotionEvent.AXIS_Z);
            InputDevice.MotionRange mrRZ = getJoystickRange(dev, MotionEvent.AXIS_RZ);
            this.hasAxisZ = mrZ != null;
            this.hasAxisRZ = mrRZ != null;

            InputDevice.MotionRange mrLT = getJoystickRange(dev, MotionEvent.AXIS_LTRIGGER);
            this.hasLTrigger = mrLT != null;
            this.lTrigMin = mrLT != null ? mrLT.getMin() : 0f;
            this.lTrigMax = mrLT != null ? mrLT.getMax() : 1f;

            InputDevice.MotionRange mrBrk = getJoystickRange(dev, MotionEvent.AXIS_BRAKE);
            this.hasBrake = mrBrk != null;
            this.brakeMin = mrBrk != null ? mrBrk.getMin() : 0f;
            this.brakeMax = mrBrk != null ? mrBrk.getMax() : 1f;

            InputDevice.MotionRange mrRT = getJoystickRange(dev, MotionEvent.AXIS_RTRIGGER);
            this.hasRTrigger = mrRT != null;
            this.rTrigMin = mrRT != null ? mrRT.getMin() : 0f;
            this.rTrigMax = mrRT != null ? mrRT.getMax() : 1f;

            InputDevice.MotionRange mrGas = getJoystickRange(dev, MotionEvent.AXIS_GAS);
            this.hasGas = mrGas != null;
            this.gasMin = mrGas != null ? mrGas.getMin() : 0f;
            this.gasMax = mrGas != null ? mrGas.getMax() : 1f;

            InputDevice.MotionRange mrRX = getJoystickRange(dev, MotionEvent.AXIS_RX);
            this.hasRx = mrRX != null;
            this.rxMin = mrRX != null ? mrRX.getMin() : 0f;
            this.rxMax = mrRX != null ? mrRX.getMax() : 1f;

            InputDevice.MotionRange mrRY = getJoystickRange(dev, MotionEvent.AXIS_RY);
            this.hasRy = mrRY != null;
            this.ryMin = mrRY != null ? mrRY.getMin() : 0f;
            this.ryMax = mrRY != null ? mrRY.getMax() : 1f;

            this.useRxAsLTrigger = !hasLTrigger && !hasBrake && hasRx && (hasAxisZ || rxMin >= 0f);
            this.useRyAsRTrigger = !hasRTrigger && !hasGas && hasRy && (hasAxisRZ || ryMin >= 0f);
            this.useRxRyAsRightStick = !hasAxisZ && !hasAxisRZ && hasRx && hasRy
                && !useRxAsLTrigger && !useRyAsRTrigger;

            this.hasHatX = getJoystickRange(dev, MotionEvent.AXIS_HAT_X) != null;
            this.hasHatY = getJoystickRange(dev, MotionEvent.AXIS_HAT_Y) != null;
        }
    }

    private static final class TrackedDevice {
        final int slot;
        final int androidDeviceId;
        final String name;
        final AxisSpec spec;
        final int sources;
        final int motorCount;
        final boolean rumbleSupported;

        /* UI-thread input deduplication & diff state (guarded by UI_FRAME_LOCK) */
        final GamepadLogic.TriggerDedupState leftTrigger = new GamepadLogic.TriggerDedupState();
        final GamepadLogic.TriggerDedupState rightTrigger = new GamepadLogic.TriggerDedupState();
        final GamepadLogic.HatDpadState hatDpad = new GamepadLogic.HatDpadState();
        int lastAbsX;
        int lastAbsY;
        int lastAbsRX;
        int lastAbsRY;

        /* Per-device rumble mailbox (leaf lock; NEVER acquire any other lock while held) */
        final Object rumbleLock = new Object();
        int pendingStrong;
        int pendingWeak;
        int pendingDur;
        int rumbleGen;
        boolean rumblePending;
        boolean rumbleScheduled;

        /* bgHandler-owned rumble throttling & motor transition state */
        final GamepadLogic.RumbleThrottle rumbleThrottle = new GamepadLogic.RumbleThrottle();
        boolean rumbleFlushScheduled;
        int rumbleFlushGen;
        int lastStrongAmp;
        int lastWeakAmp;
        final Runnable rumbleTask = () -> runRumbleOnBg(this);
        final Runnable rumbleFlushTask = () -> flushRumbleOnBg(this);

        TrackedDevice(int slot, int androidDeviceId, String name, AxisSpec spec) {
            this.slot = slot;
            this.androidDeviceId = androidDeviceId;
            this.name = name != null && !name.isEmpty() ? name : "Oronix Virtual Gamepad";
            this.spec = spec;
            this.sources = spec.sources;
            this.motorCount = spec.motorCount;
            this.rumbleSupported = spec.rumbleSupported;
        }

        void resetInputState() {
            leftTrigger.reset();
            rightTrigger.reset();
            hatDpad.reset();
            lastAbsX = 0;
            lastAbsY = 0;
            lastAbsRX = 0;
            lastAbsRY = 0;
        }
    }

    private static final int[] STANDARD_GAMEPAD_PROBE_KEYS = {
        KeyEvent.KEYCODE_BUTTON_A,
        KeyEvent.KEYCODE_BUTTON_B,
        KeyEvent.KEYCODE_BUTTON_X,
        KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_C,
        KeyEvent.KEYCODE_BUTTON_Z,
        KeyEvent.KEYCODE_BUTTON_L1,
        KeyEvent.KEYCODE_BUTTON_R1,
        KeyEvent.KEYCODE_BUTTON_L2,
        KeyEvent.KEYCODE_BUTTON_R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_START,
        KeyEvent.KEYCODE_BUTTON_SELECT,
        KeyEvent.KEYCODE_BUTTON_MODE,
    };

    /* Generic.kl maps Linux BTN_MISC (256) as well as BTN_TRIGGER..BTN_TOP (288..291) to
     * KEYCODE_BUTTON_1..4, so these only count as joystick evidence when paired with an X/Y stick. */
    private static final int[] GENERIC_BUTTON_PROBE_KEYS = {
        KeyEvent.KEYCODE_BUTTON_1,
        KeyEvent.KEYCODE_BUTTON_2,
        KeyEvent.KEYCODE_BUTTON_3,
        KeyEvent.KEYCODE_BUTTON_4,
    };

    private static final int[] ALPHA_KEYBOARD_PROBE_KEYS = {
        KeyEvent.KEYCODE_A,
        KeyEvent.KEYCODE_Z,
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_ENTER,
    };

    /* Lock order: LIFECYCLE_LOCK -> STATE_LOCK / FOCUS_LOCK -> UI_FRAME_LOCK.
     * NEVER acquire LIFECYCLE_LOCK on the C worker thread (onNativeRumble) or UI hot path! */
    private static final Object LIFECYCLE_LOCK = new Object();
    private static final Object STATE_LOCK = new Object();
    private static final Object FOCUS_LOCK = new Object();
    private static final Object UI_FRAME_LOCK = new Object();

    private static final AtomicReferenceArray<TrackedDevice> SLOTS = new AtomicReferenceArray<>(MAX_DEVICES);
    private static final SparseArray<TrackedDevice> BY_DEV_ID = new SparseArray<>();
    private static final SparseBooleanArray PROBE_PENDING = new SparseBooleanArray();
    private static final SparseBooleanArray PROBE_FAILED = new SparseBooleanArray();
    private static final SparseBooleanArray LOGGED_REJECTED_IDS = new SparseBooleanArray();
    private static final CopyOnWriteArrayList<Runnable> DEVICE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    /* Preallocated UI-thread frame scratch buffers (zero heap allocation per event) */
    private static final int[] UI_TYPES = new int[MAX_FRAME_EVENTS];
    private static final int[] UI_CODES = new int[MAX_FRAME_EVENTS];
    private static final int[] UI_VALUES = new int[MAX_FRAME_EVENTS];

    private static int refCount = 0;
    private static volatile boolean running = false;
    private static volatile boolean enabled = true;
    private static volatile boolean rumbleEnabled = true;

    private static Context appCtx;
    private static InputManager inputManager;
    private static HandlerThread bgThread;
    private static volatile Handler bgHandler;
    private static boolean inputListenerRegistered = false;
    private static boolean screenOffReceiverRegistered = false;

    private static final GamepadLogic.FocusDebounce FOCUS_DEBOUNCE = new GamepadLogic.FocusDebounce();
    private static String focusedInstId = "";
    private static int focusedWinId = 0;
    private static final Runnable FOCUS_BLUR_TASK = GamepadServer::onFocusBlurTick;

    private static final InputManager.InputDeviceListener INPUT_LISTENER = new InputManager.InputDeviceListener() {
        @Override
        public void onInputDeviceAdded(int deviceId) {
            handleDeviceAddedOrChanged(deviceId);
        }

        @Override
        public void onInputDeviceRemoved(int deviceId) {
            handleDeviceRemoved(deviceId);
        }

        @Override
        public void onInputDeviceChanged(int deviceId) {
            handleDeviceAddedOrChanged(deviceId);
        }
    };

    private static final BroadcastReceiver SCREEN_OFF_RECEIVER = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                onScreenOff();
            }
        }
    };

    private GamepadServer() {}

    /* ======================== LIFECYCLE ======================== */

    public static boolean acquire(Context ctx) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        synchronized (LIFECYCLE_LOCK) {
            appCtx = app;
            enabled = PrefsStore.isGamepadEnabled(app);
            rumbleEnabled = PrefsStore.isGamepadRumbleEnabled(app);
            if (running) {
                refCount++;
                return true;
            }
            Native.ensureLoaded();
            if (!nativeStart()) {
                Log.w(TAG, "libgpbridge nativeStart failed");
                AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad", "Gamepad bridge failed to start");
                return false;
            }

            HandlerThread ht = new HandlerThread("OronixGamepad");
            ht.start();
            Handler h = new Handler(ht.getLooper());
            bgThread = ht;
            bgHandler = h;
            running = true;
            refCount = 1;

            inputManager = (InputManager) app.getSystemService(Context.INPUT_SERVICE);
            if (inputManager != null) {
                try {
                    inputManager.registerInputDeviceListener(INPUT_LISTENER, h);
                    inputListenerRegistered = true;
                } catch (Throwable t) {
                    Log.w(TAG, "registerInputDeviceListener failed: " + t.getMessage());
                }
            }
            registerScreenOffReceiverLocked(app);

            synchronized (STATE_LOCK) {
                PROBE_PENDING.clear();
                PROBE_FAILED.clear();
                LOGGED_REJECTED_IDS.clear();
            }
            if (enabled) {
                scanConnectedDevicesLocked();
            }
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad",
                "Gamepad bridge started (devices=" + trackedCount() + ")");
            notifyDeviceListeners();
            return true;
        }
    }

    public static void release() {
        HandlerThread oldThread = null;
        synchronized (LIFECYCLE_LOCK) {
            if (refCount > 0) refCount--;
            if (refCount > 0 || !running) return;

            Handler h = bgHandler;
            running = false;
            synchronized (FOCUS_LOCK) {
                if (h != null) h.removeCallbacks(FOCUS_BLUR_TASK);
                FOCUS_DEBOUNCE.reset();
                focusedInstId = "";
                focusedWinId = 0;
                resetAllInputCaches();
            }

            List<TrackedDevice> snapshot = snapshotTrackedDevices();
            synchronized (STATE_LOCK) {
                for (int i = 0; i < MAX_DEVICES; i++) SLOTS.set(i, null);
                BY_DEV_ID.clear();
                PROBE_PENDING.clear();
                PROBE_FAILED.clear();
                LOGGED_REJECTED_IDS.clear();
            }
            for (TrackedDevice td : snapshot) {
                invalidateDeviceRumble(td);
                if (h != null) {
                    h.removeCallbacks(td.rumbleTask);
                    h.removeCallbacks(td.rumbleFlushTask);
                }
                cancelPhysicalDevice(td.androidDeviceId);
            }

            if (inputListenerRegistered && inputManager != null) {
                try {
                    inputManager.unregisterInputDeviceListener(INPUT_LISTENER);
                } catch (Throwable ignored) {}
                inputListenerRegistered = false;
            }
            unregisterScreenOffReceiverLocked();

            nativeStopAllRumble();
            nativeStop();

            /* Re-cancel physical motors after worker join in case a vibrate finished concurrently. */
            for (TrackedDevice td : snapshot) {
                cancelPhysicalDevice(td.androidDeviceId);
            }

            bgHandler = null;
            oldThread = bgThread;
            bgThread = null;
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad", "Gamepad bridge stopped");
        }
        if (oldThread != null) {
            try {
                oldThread.quitSafely();
            } catch (Throwable ignored) {}
        }
        notifyDeviceListeners();
    }

    public static boolean isRunning() {
        return running;
    }

    public static int connectedDeviceCount() {
        return running ? trackedCount() : 0;
    }

    public static boolean registerInstance(Context ctx, String instId, File vinputDir) {
        if (instId == null || instId.isEmpty() || vinputDir == null) return false;
        synchronized (LIFECYCLE_LOCK) {
            if (!running) return false;
            try {
                File parent = vinputDir.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                    try { Os.chmod(parent.getPath(), 0700); } catch (Throwable ignored) {}
                }
                vinputDir.mkdirs();
                try { Os.chmod(vinputDir.getPath(), 0700); } catch (Throwable ignored) {}
            } catch (Throwable t) {
                Log.w(TAG, "Failed to prepare vinputDir " + vinputDir + ": " + t.getMessage());
                return false;
            }
            boolean ok = nativeRegisterInstance(instId, vinputDir.getAbsolutePath());
            if (!ok) {
                Log.w(TAG, "nativeRegisterInstance failed for " + instId + " at " + vinputDir);
            }
            return ok;
        }
    }

    public static void unregisterInstance(String instId) {
        if (instId == null || instId.isEmpty()) return;
        synchronized (LIFECYCLE_LOCK) {
            synchronized (FOCUS_LOCK) {
                if (instId.equals(focusedInstId)) {
                    Handler h = bgHandler;
                    if (h != null) h.removeCallbacks(FOCUS_BLUR_TASK);
                    FOCUS_DEBOUNCE.reset();
                    focusedInstId = "";
                    focusedWinId = 0;
                    resetAllInputCaches();
                }
            }
            if (running) {
                nativeUnregisterInstance(instId);
            }
        }
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        enabled = on;
        if (!running) {
            notifyDeviceListeners();
            return;
        }
        if (!on) {
            stopAllPhysicalRumbleAsync();
        }
        Handler h = bgHandler;
        if (h != null) {
            h.post(() -> {
                synchronized (LIFECYCLE_LOCK) {
                    if (!running) return;
                    if (enabled) {
                        synchronized (STATE_LOCK) {
                            PROBE_PENDING.clear();
                            PROBE_FAILED.clear();
                            LOGGED_REJECTED_IDS.clear();
                        }
                        scanConnectedDevicesLocked();
                        synchronized (FOCUS_LOCK) {
                            String curFocus = FOCUS_DEBOUNCE.isFocused() ? focusedInstId : "";
                            if (!curFocus.isEmpty()) {
                                nativeSetFocusedInstance(curFocus);
                            }
                        }
                    } else {
                        clearFocusImmediateLocked();
                        removeAllTrackedDevicesLocked();
                    }
                }
                notifyDeviceListeners();
            });
        }
    }

    public static void setRumbleEnabled(boolean on) {
        rumbleEnabled = on;
        if (!on) {
            if (running) nativeStopAllRumble();
            stopAllPhysicalRumbleAsync();
        }
    }

    public static void addDeviceListener(Runnable r) {
        if (r != null) DEVICE_LISTENERS.addIfAbsent(r);
    }

    public static void removeDeviceListener(Runnable r) {
        if (r != null) DEVICE_LISTENERS.remove(r);
    }

    private static void notifyDeviceListeners() {
        if (DEVICE_LISTENERS.isEmpty()) return;
        MAIN_HANDLER.post(() -> {
            for (Runnable r : DEVICE_LISTENERS) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        });
    }

    /* ======================== FOCUS & SCREEN-OFF SAFETY ======================== */

    public static void setFocusedInstance(String instId, int winId) {
        String norm = instId != null ? instId : "";
        if (norm.isEmpty()) {
            clearFocusedWindow(winId);
            return;
        }
        synchronized (FOCUS_LOCK) {
            Handler h = bgHandler;
            if (h != null) h.removeCallbacks(FOCUS_BLUR_TASK);
            FOCUS_DEBOUNCE.onFocusGained();
            boolean instChanged = !norm.equals(focusedInstId);
            focusedInstId = norm;
            focusedWinId = winId;
            if (instChanged) {
                resetAllInputCaches();
            }
            if (running && enabled) {
                nativeSetFocusedInstance(norm);
            }
        }
    }

    public static void clearFocusedWindow(int winId) {
        boolean clearNow = false;
        synchronized (FOCUS_LOCK) {
            if (focusedWinId != 0 && winId != 0 && focusedWinId != winId) {
                return;
            }
            if (!FOCUS_DEBOUNCE.isFocused() && focusedInstId.isEmpty()) {
                return;
            }
            Handler h = bgHandler;
            long now = SystemClock.uptimeMillis();
            if (h == null) {
                FOCUS_DEBOUNCE.reset();
                focusedInstId = "";
                focusedWinId = 0;
                resetAllInputCaches();
                if (running) {
                    nativeSetFocusedInstance("");
                    nativeStopAllRumble();
                }
                clearNow = true;
            } else if (FOCUS_DEBOUNCE.onFocusLost(now)) {
                long delayMs = Math.max(1L, FOCUS_DEBOUNCE.remainingDebounceMs(now));
                h.removeCallbacks(FOCUS_BLUR_TASK);
                h.postDelayed(FOCUS_BLUR_TASK, delayMs);
            }
        }
        if (clearNow) {
            stopAllPhysicalRumbleNow();
        }
    }

    private static void onFocusBlurTick() {
        boolean neutralize = false;
        synchronized (FOCUS_LOCK) {
            long now = SystemClock.uptimeMillis();
            if (FOCUS_DEBOUNCE.shouldNeutralize(now)) {
                focusedInstId = "";
                focusedWinId = 0;
                resetAllInputCaches();
                if (running) {
                    nativeSetFocusedInstance("");
                    nativeStopAllRumble();
                }
                neutralize = true;
            } else if (FOCUS_DEBOUNCE.isBlurPending()) {
                long retryDelay = Math.max(1L, FOCUS_DEBOUNCE.remainingDebounceMs(now));
                Handler h = bgHandler;
                if (h != null) h.postDelayed(FOCUS_BLUR_TASK, retryDelay);
            }
        }
        if (neutralize) {
            stopAllPhysicalRumbleNow();
        }
    }

    static void onScreenOff() {
        synchronized (FOCUS_LOCK) {
            Handler h = bgHandler;
            if (h != null) h.removeCallbacks(FOCUS_BLUR_TASK);
            FOCUS_DEBOUNCE.reset();
            focusedInstId = "";
            focusedWinId = 0;
            resetAllInputCaches();
            if (running) {
                nativeSetFocusedInstance("");
                nativeStopAllRumble();
            }
        }
        stopAllPhysicalRumbleAsync();
    }

    private static void clearFocusImmediateLocked() {
        synchronized (FOCUS_LOCK) {
            Handler h = bgHandler;
            if (h != null) h.removeCallbacks(FOCUS_BLUR_TASK);
            FOCUS_DEBOUNCE.reset();
            focusedInstId = "";
            focusedWinId = 0;
            resetAllInputCaches();
            if (running) {
                nativeSetFocusedInstance("");
                nativeStopAllRumble();
            }
        }
        stopAllPhysicalRumbleAsync();
    }

    private static void resetAllInputCaches() {
        synchronized (UI_FRAME_LOCK) {
            for (int i = 0; i < MAX_DEVICES; i++) {
                TrackedDevice td = SLOTS.get(i);
                if (td != null) td.resetInputState();
            }
        }
    }

    /* ======================== DEVICE TRACKING ======================== */

    private static void registerScreenOffReceiverLocked(Context ctx) {
        if (screenOffReceiverRegistered || ctx == null) return;
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(SCREEN_OFF_RECEIVER, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiverLegacy(ctx, SCREEN_OFF_RECEIVER, filter);
            }
            screenOffReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "registerScreenOffReceiver failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private static void registerReceiverLegacy(Context ctx, BroadcastReceiver r, IntentFilter f) {
        ctx.registerReceiver(r, f);
    }

    private static void unregisterScreenOffReceiverLocked() {
        if (!screenOffReceiverRegistered || appCtx == null) return;
        screenOffReceiverRegistered = false;
        try {
            appCtx.unregisterReceiver(SCREEN_OFF_RECEIVER);
        } catch (Throwable ignored) {}
    }

    private static InputDevice.MotionRange getJoystickRange(InputDevice dev, int axis) {
        if (dev == null) return null;
        InputDevice.MotionRange mr = dev.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK);
        if (mr != null) return mr;
        mr = dev.getMotionRange(axis);
        if (mr != null && (mr.getSource() & InputDevice.SOURCE_CLASS_JOYSTICK) != 0) {
            return mr;
        }
        return null;
    }

    private static boolean hasAnyKey(InputDevice dev, int[] keyCodes) {
        if (dev == null || keyCodes == null || keyCodes.length == 0) return false;
        try {
            boolean[] keys = dev.hasKeys(keyCodes);
            if (keys != null) {
                for (boolean k : keys) {
                    if (k) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean hasAllKeys(InputDevice dev, int[] keyCodes) {
        if (dev == null || keyCodes == null || keyCodes.length == 0) return false;
        try {
            boolean[] keys = dev.hasKeys(keyCodes);
            if (keys == null || keys.length != keyCodes.length) return false;
            for (boolean k : keys) {
                if (!k) return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String classifyGamepadRejectReason(InputDevice dev) {
        if (dev == null) return "null";
        boolean isVirtual = dev.isVirtual();
        if (isVirtual) return "virtual";
        if (!dev.isEnabled()) return "disabled";
        int sources = dev.getSources();
        if (!GamepadLogic.isGamepadSource(sources)) return "non_gamepad_source";

        String name = dev.getName();
        if (GamepadLogic.isOemUinputVirtualDevice(name)) {
            return "oem_uinput";
        }
        if (GamepadLogic.isTouchscreenSource(sources)) {
            return "touchscreen_source";
        }

        boolean isExternal = dev.isExternal();
        int vendorId = dev.getVendorId();
        int productId = dev.getProductId();

        boolean hasStandardKeys = hasAnyKey(dev, STANDARD_GAMEPAD_PROBE_KEYS);
        boolean hasStick = getJoystickRange(dev, MotionEvent.AXIS_X) != null
            && getJoystickRange(dev, MotionEvent.AXIS_Y) != null;
        boolean hasHat = getJoystickRange(dev, MotionEvent.AXIS_HAT_X) != null
            || getJoystickRange(dev, MotionEvent.AXIS_HAT_Y) != null;
        boolean hasGenericButtons = hasStick && !hasStandardKeys && !hasHat
            && hasAnyKey(dev, GENERIC_BUTTON_PROBE_KEYS);
        boolean isAlphaKeyboard = (sources & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
            && dev.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            && hasAllKeys(dev, ALPHA_KEYBOARD_PROBE_KEYS);

        return GamepadLogic.gamepadRejectReason(name, sources, isVirtual, isExternal,
            vendorId, productId, hasStandardKeys, hasGenericButtons, hasStick, hasHat,
            isAlphaKeyboard);
    }

    public static boolean isGamepadInputDevice(InputDevice dev) {
        return classifyGamepadRejectReason(dev) == null;
    }

    private static boolean admitGamepadDeviceLocked(InputDevice dev) {
        String reason = classifyGamepadRejectReason(dev);
        if (reason == null) {
            int devId = dev.getId();
            synchronized (STATE_LOCK) {
                LOGGED_REJECTED_IDS.delete(devId);
            }
            return true;
        }
        if (dev != null && !dev.isVirtual() && dev.isEnabled()
                && GamepadLogic.isGamepadSource(dev.getSources())) {
            int devId = dev.getId();
            boolean shouldLog = false;
            synchronized (STATE_LOCK) {
                if (!LOGGED_REJECTED_IDS.get(devId)) {
                    LOGGED_REJECTED_IDS.put(devId, true);
                    shouldLog = true;
                }
            }
            if (shouldLog) {
                boolean isExternal = dev.isExternal();
                StringBuilder sb = new StringBuilder(96);
                sb.append("Ignored gamepad candidate devId=").append(devId);
                if (GamepadLogic.shouldLogRejectedDeviceName(reason, isExternal)) {
                    String rawName = dev.getName();
                    String safeName = rawName != null
                        ? rawName.replace('\n', ' ').replace('\r', ' ') : "";
                    sb.append(" name='").append(safeName).append('\'');
                }
                sb.append(" sources=0x").append(Integer.toHexString(dev.getSources()))
                    .append(" ext=").append(isExternal)
                    .append(" vid=0x").append(Integer.toHexString(dev.getVendorId()))
                    .append(" pid=0x").append(Integer.toHexString(dev.getProductId()))
                    .append(" reason=").append(reason);
                Log.i(TAG, sb.toString());
            }
        }
        return false;
    }

    private static void scanConnectedDevicesLocked() {
        int[] ids;
        try {
            ids = inputManager != null ? inputManager.getInputDeviceIds() : InputDevice.getDeviceIds();
        } catch (Throwable ignored) {
            ids = null;
        }
        if (ids == null) return;
        for (int id : ids) {
            InputDevice dev = getInputDeviceSafe(id);
            if (dev != null && admitGamepadDeviceLocked(dev)) {
                addOrUpdateDeviceLocked(dev);
            } else if (dev != null && id > 0) {
                synchronized (STATE_LOCK) {
                    PROBE_FAILED.put(id, true);
                }
            }
        }
    }

    private static void removeAllTrackedDevicesLocked() {
        List<TrackedDevice> snapshot = snapshotTrackedDevices();
        synchronized (STATE_LOCK) {
            for (int i = 0; i < MAX_DEVICES; i++) SLOTS.set(i, null);
            BY_DEV_ID.clear();
            PROBE_PENDING.clear();
            PROBE_FAILED.clear();
            LOGGED_REJECTED_IDS.clear();
        }
        Handler h = bgHandler;
        for (TrackedDevice td : snapshot) {
            invalidateDeviceRumble(td);
            if (h != null) {
                h.removeCallbacks(td.rumbleTask);
                h.removeCallbacks(td.rumbleFlushTask);
            }
            cancelPhysicalDevice(td.androidDeviceId);
            if (running) {
                nativeRemoveDevice(td.slot);
            }
        }
    }

    private static void handleDeviceAddedOrChanged(int deviceId) {
        boolean changed = false;
        synchronized (LIFECYCLE_LOCK) {
            if (!running || !enabled) return;
            synchronized (STATE_LOCK) {
                PROBE_PENDING.delete(deviceId);
                PROBE_FAILED.delete(deviceId);
            }
            InputDevice dev = getInputDeviceSafe(deviceId);
            if (dev != null && admitGamepadDeviceLocked(dev)) {
                changed = addOrUpdateDeviceLocked(dev) != null;
            } else {
                changed = removeDeviceByIdLocked(deviceId);
                if (dev != null && deviceId > 0) {
                    synchronized (STATE_LOCK) {
                        PROBE_FAILED.put(deviceId, true);
                    }
                }
            }
        }
        if (changed) notifyDeviceListeners();
    }

    private static void handleDeviceRemoved(int deviceId) {
        boolean removed;
        synchronized (LIFECYCLE_LOCK) {
            if (!running) return;
            synchronized (STATE_LOCK) {
                PROBE_PENDING.delete(deviceId);
                PROBE_FAILED.delete(deviceId);
                LOGGED_REJECTED_IDS.delete(deviceId);
            }
            removed = removeDeviceByIdLocked(deviceId);
        }
        if (removed) notifyDeviceListeners();
    }

    private static TrackedDevice addOrUpdateDeviceLocked(InputDevice dev) {
        if (dev == null || !running || !enabled) return null;
        int devId = dev.getId();
        TrackedDevice existing;
        synchronized (STATE_LOCK) {
            existing = BY_DEV_ID.get(devId);
        }
        AxisSpec spec = new AxisSpec(dev);
        String name = dev.getName();
        if (name == null || name.isEmpty()) name = "Oronix Virtual Gamepad";

        if (existing != null) {
            if (existing.name.equals(name)
                    && existing.rumbleSupported == spec.rumbleSupported
                    && existing.motorCount == spec.motorCount
                    && existing.spec.flatX == spec.flatX
                    && existing.spec.flatY == spec.flatY) {
                return existing;
            }
            /* Device properties changed (e.g., rumble/name updated): re-register cleanly. */
            removeDeviceByIdLocked(devId);
        }

        int caps = spec.rumbleSupported ? GamepadLogic.CAPS_HAS_RUMBLE : 0;
        int slot = nativeAddDevice(devId, name, caps, spec.flatX, spec.flatY);
        if (slot < 0 || slot >= MAX_DEVICES) {
            Log.w(TAG, "nativeAddDevice failed for devId=" + devId + " name=" + name);
            return null;
        }
        TrackedDevice td = new TrackedDevice(slot, devId, name, spec);
        synchronized (STATE_LOCK) {
            SLOTS.set(slot, td);
            BY_DEV_ID.put(devId, td);
            PROBE_PENDING.delete(devId);
            PROBE_FAILED.delete(devId);
        }
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad",
            "Gamepad connected: event" + slot + " (" + td.name + ", motors=" + td.motorCount + ")");
        return td;
    }

    private static boolean removeDeviceByIdLocked(int deviceId) {
        TrackedDevice td;
        synchronized (STATE_LOCK) {
            td = BY_DEV_ID.get(deviceId);
            if (td == null) return false;
            BY_DEV_ID.remove(deviceId);
            if (td.slot >= 0 && td.slot < MAX_DEVICES && SLOTS.get(td.slot) == td) {
                SLOTS.set(td.slot, null);
            }
            PROBE_PENDING.delete(deviceId);
            /* Freeing a slot may let previously rejected gamepads succeed on retry. */
            PROBE_FAILED.clear();
        }
        invalidateDeviceRumble(td);
        Handler h = bgHandler;
        if (h != null) {
            h.removeCallbacks(td.rumbleTask);
            h.removeCallbacks(td.rumbleFlushTask);
        }
        cancelPhysicalDevice(deviceId);
        if (running) {
            nativeRemoveDevice(td.slot);
        }
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad",
            "Gamepad disconnected: event" + td.slot + " (" + td.name + ")");
        return true;
    }

    private static TrackedDevice findTrackedByDeviceId(int devId) {
        synchronized (STATE_LOCK) {
            return BY_DEV_ID.get(devId);
        }
    }

    /**
     * Schedules an asynchronous probe on bgHandler for an unseen device ID without ever
     * acquiring LIFECYCLE_LOCK or blocking the UI thread in nativeAddDevice().
     */
    private static void scheduleAsyncProbe(int devId) {
        if (devId <= 0 || !running || !enabled) return;
        Handler h = bgHandler;
        if (h == null) return;
        synchronized (STATE_LOCK) {
            if (BY_DEV_ID.get(devId) != null
                    || PROBE_PENDING.get(devId)
                    || PROBE_FAILED.get(devId)) {
                return;
            }
            PROBE_PENDING.put(devId, true);
        }
        if (!h.post(() -> runAsyncProbeOnBg(devId))) {
            synchronized (STATE_LOCK) {
                PROBE_PENDING.delete(devId);
            }
        }
    }

    private static void runAsyncProbeOnBg(int devId) {
        boolean changed = false;
        synchronized (LIFECYCLE_LOCK) {
            if (!running || !enabled) {
                synchronized (STATE_LOCK) {
                    PROBE_PENDING.delete(devId);
                }
                return;
            }
            TrackedDevice existing = findTrackedByDeviceId(devId);
            if (existing != null) {
                synchronized (STATE_LOCK) {
                    PROBE_PENDING.delete(devId);
                    PROBE_FAILED.delete(devId);
                }
                return;
            }
            InputDevice dev = getInputDeviceSafe(devId);
            TrackedDevice added = (dev != null && admitGamepadDeviceLocked(dev))
                ? addOrUpdateDeviceLocked(dev) : null;
            synchronized (STATE_LOCK) {
                PROBE_PENDING.delete(devId);
                if (added == null) {
                    PROBE_FAILED.put(devId, true);
                } else {
                    PROBE_FAILED.delete(devId);
                }
            }
            changed = (added != null);
        }
        if (changed) notifyDeviceListeners();
    }

    private static InputDevice getInputDeviceSafe(int devId) {
        try {
            InputManager im = inputManager;
            return im != null ? im.getInputDevice(devId) : InputDevice.getDevice(devId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<TrackedDevice> snapshotTrackedDevices() {
        List<TrackedDevice> out = new ArrayList<>();
        for (int i = 0; i < MAX_DEVICES; i++) {
            TrackedDevice td = SLOTS.get(i);
            if (td != null) out.add(td);
        }
        return out;
    }

    private static int trackedCount() {
        int n = 0;
        for (int i = 0; i < MAX_DEVICES; i++) {
            if (SLOTS.get(i) != null) n++;
        }
        return n;
    }

    /* ======================== UI INPUT DISPATCH (ZERO-ALLOC HOT PATH) ======================== */

    public static boolean dispatchKeyEvent(KeyEvent ev) {
        if (!running || !enabled || ev == null) return false;
        int devId = ev.getDeviceId();
        int source = ev.getSource();
        int kc = ev.getKeyCode();
        TrackedDevice td;
        boolean probeFailed;
        synchronized (STATE_LOCK) {
            td = BY_DEV_ID.get(devId);
            probeFailed = (td == null && devId > 0 && PROBE_FAILED.get(devId));
        }
        if (probeFailed) {
            return false;
        }
        int devSources = 0;
        if (td != null) {
            devSources = td.sources;
        } else if (devId > 0) {
            /* Lazily probe on bgHandler if hotplug listener hasn't processed a just-connected gamepad yet. */
            if (GamepadLogic.isGamepadSource(source)
                    || kc == KeyEvent.KEYCODE_BACK
                    || GamepadLogic.mapAndroidKeyToLinuxBtn(kc) >= 0) {
                InputDevice evDev = ev.getDevice();
                if (evDev == null) {
                    scheduleAsyncProbe(devId);
                } else if (isGamepadInputDevice(evDev)) {
                    devSources = evDev.getSources();
                    scheduleAsyncProbe(devId);
                } else {
                    synchronized (STATE_LOCK) {
                        if (BY_DEV_ID.get(devId) == null) {
                            PROBE_FAILED.put(devId, true);
                        }
                    }
                    return false;
                }
            }
        }
        int effectiveSource = source | devSources;
        boolean isFallback = (ev.getFlags() & KeyEvent.FLAG_FALLBACK) != 0;
        int cls = GamepadLogic.classifyGamepadKey(kc, effectiveSource, isFallback);
        if (cls == GamepadLogic.KEY_ACTION_IGNORE) {
            return false;
        }
        if (cls == GamepadLogic.KEY_ACTION_CONSUME_ONLY) {
            return true;
        }
        int action = ev.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return true;
        }
        if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) {
            return true;
        }
        if (td == null) {
            return true;
        }

        boolean down = (action == KeyEvent.ACTION_DOWN);
        synchronized (UI_FRAME_LOCK) {
            int n = 0;
            if (cls == GamepadLogic.KEY_ACTION_DPAD) {
                if (td.hatDpad.onDpadKey(kc, down)) {
                    if (td.hatDpad.isXChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                        UI_CODES[n] = GamepadLogic.GP_ABS_HAT0X;
                        UI_VALUES[n] = td.hatDpad.getHatX();
                        n++;
                    }
                    if (td.hatDpad.isYChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                        UI_CODES[n] = GamepadLogic.GP_ABS_HAT0Y;
                        UI_VALUES[n] = td.hatDpad.getHatY();
                        n++;
                    }
                }
            } else if (kc == GamepadLogic.KEYCODE_BUTTON_L2) {
                if (td.leftTrigger.onDigital(down)) {
                    if (td.leftTrigger.isAbsChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                        UI_CODES[n] = GamepadLogic.GP_ABS_Z;
                        UI_VALUES[n] = td.leftTrigger.getAbsValue();
                        n++;
                    }
                    if (td.leftTrigger.isBtnChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_KEY;
                        UI_CODES[n] = GamepadLogic.GP_BTN_TL2;
                        UI_VALUES[n] = td.leftTrigger.getBtnValue();
                        n++;
                    }
                }
            } else if (kc == GamepadLogic.KEYCODE_BUTTON_R2) {
                if (td.rightTrigger.onDigital(down)) {
                    if (td.rightTrigger.isAbsChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                        UI_CODES[n] = GamepadLogic.GP_ABS_RZ;
                        UI_VALUES[n] = td.rightTrigger.getAbsValue();
                        n++;
                    }
                    if (td.rightTrigger.isBtnChanged()) {
                        UI_TYPES[n] = GamepadLogic.GP_EV_KEY;
                        UI_CODES[n] = GamepadLogic.GP_BTN_TR2;
                        UI_VALUES[n] = td.rightTrigger.getBtnValue();
                        n++;
                    }
                }
            } else {
                int linuxBtn = GamepadLogic.mapAndroidKeyToLinuxBtn(kc, effectiveSource, isFallback);
                if (linuxBtn >= 0) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_KEY;
                    UI_CODES[n] = linuxBtn;
                    UI_VALUES[n] = down ? 1 : 0;
                    n++;
                }
            }
            if (n > 0) {
                UI_TYPES[n] = GamepadLogic.GP_EV_SYN;
                UI_CODES[n] = GamepadLogic.GP_SYN_REPORT;
                UI_VALUES[n] = 0;
                n++;
                nativeSendFrame(td.slot, UI_TYPES, UI_CODES, UI_VALUES, n);
            }
        }
        return true;
    }

    public static boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (!running || !enabled || ev == null) return false;
        if (!GamepadLogic.isGamepadSource(ev.getSource())) return false;
        if (ev.getActionMasked() != MotionEvent.ACTION_MOVE) return false;

        int devId = ev.getDeviceId();
        TrackedDevice td;
        boolean probeFailed;
        synchronized (STATE_LOCK) {
            td = BY_DEV_ID.get(devId);
            probeFailed = (td == null && devId > 0 && PROBE_FAILED.get(devId));
        }
        if (probeFailed) return false;
        if (td == null) {
            if (devId > 0) {
                InputDevice evDev = ev.getDevice();
                if (evDev != null && !isGamepadInputDevice(evDev)) {
                    synchronized (STATE_LOCK) {
                        if (BY_DEV_ID.get(devId) == null) {
                            PROBE_FAILED.put(devId, true);
                        }
                    }
                    return false;
                }
                scheduleAsyncProbe(devId);
            }
            return true;
        }

        int hist = ev.getHistorySize();
        synchronized (UI_FRAME_LOCK) {
            for (int h = 0; h <= hist; h++) {
                processMotionSampleLocked(td, ev, h, h < hist);
            }
        }
        return true;
    }

    private static float sampleAxis(MotionEvent ev, int axis, int histIdx, boolean historical) {
        return historical ? ev.getHistoricalAxisValue(axis, 0, histIdx) : ev.getAxisValue(axis);
    }

    private static void processMotionSampleLocked(TrackedDevice td, MotionEvent ev, int histIdx, boolean historical) {
        AxisSpec s = td.spec;
        int n = 0;

        int ax = GamepadLogic.normalizeStick(sampleAxis(ev, MotionEvent.AXIS_X, histIdx, historical));
        if (ax != td.lastAbsX) {
            td.lastAbsX = ax;
            UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
            UI_CODES[n] = GamepadLogic.GP_ABS_X;
            UI_VALUES[n] = ax;
            n++;
        }

        int ay = GamepadLogic.normalizeStick(sampleAxis(ev, MotionEvent.AXIS_Y, histIdx, historical));
        if (ay != td.lastAbsY) {
            td.lastAbsY = ay;
            UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
            UI_CODES[n] = GamepadLogic.GP_ABS_Y;
            UI_VALUES[n] = ay;
            n++;
        }

        if (s.hasAxisZ || s.useRxRyAsRightStick) {
            int rawAxis = s.useRxRyAsRightStick ? MotionEvent.AXIS_RX : MotionEvent.AXIS_Z;
            int arx = GamepadLogic.normalizeStick(sampleAxis(ev, rawAxis, histIdx, historical));
            if (arx != td.lastAbsRX) {
                td.lastAbsRX = arx;
                UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                UI_CODES[n] = GamepadLogic.GP_ABS_RX;
                UI_VALUES[n] = arx;
                n++;
            }
        }

        if (s.hasAxisRZ || s.useRxRyAsRightStick) {
            int rawAxis = s.useRxRyAsRightStick ? MotionEvent.AXIS_RY : MotionEvent.AXIS_RZ;
            int ary = GamepadLogic.normalizeStick(sampleAxis(ev, rawAxis, histIdx, historical));
            if (ary != td.lastAbsRY) {
                td.lastAbsRY = ary;
                UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                UI_CODES[n] = GamepadLogic.GP_ABS_RY;
                UI_VALUES[n] = ary;
                n++;
            }
        }

        /* Left trigger: LTRIGGER / BRAKE, or RX fallback per MotionRange */
        if (s.hasLTrigger || s.hasBrake || s.useRxAsLTrigger) {
            int lt;
            if (s.hasLTrigger || s.hasBrake) {
                float pRaw = s.hasLTrigger ? sampleAxis(ev, MotionEvent.AXIS_LTRIGGER, histIdx, historical) : 0f;
                float aRaw = s.hasBrake ? sampleAxis(ev, MotionEvent.AXIS_BRAKE, histIdx, historical) : 0f;
                lt = GamepadLogic.selectTriggerValue(
                    pRaw, s.hasLTrigger, s.lTrigMin, s.lTrigMax,
                    aRaw, s.hasBrake, s.brakeMin, s.brakeMax);
            } else {
                lt = GamepadLogic.normalizeTrigger(
                    sampleAxis(ev, MotionEvent.AXIS_RX, histIdx, historical), s.rxMin, s.rxMax);
            }
            if (td.leftTrigger.onAnalog(lt)) {
                if (td.leftTrigger.isAbsChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                    UI_CODES[n] = GamepadLogic.GP_ABS_Z;
                    UI_VALUES[n] = td.leftTrigger.getAbsValue();
                    n++;
                }
                if (td.leftTrigger.isBtnChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_KEY;
                    UI_CODES[n] = GamepadLogic.GP_BTN_TL2;
                    UI_VALUES[n] = td.leftTrigger.getBtnValue();
                    n++;
                }
            }
        }

        /* Right trigger: RTRIGGER / GAS, or RY fallback per MotionRange */
        if (s.hasRTrigger || s.hasGas || s.useRyAsRTrigger) {
            int rt;
            if (s.hasRTrigger || s.hasGas) {
                float pRaw = s.hasRTrigger ? sampleAxis(ev, MotionEvent.AXIS_RTRIGGER, histIdx, historical) : 0f;
                float aRaw = s.hasGas ? sampleAxis(ev, MotionEvent.AXIS_GAS, histIdx, historical) : 0f;
                rt = GamepadLogic.selectTriggerValue(
                    pRaw, s.hasRTrigger, s.rTrigMin, s.rTrigMax,
                    aRaw, s.hasGas, s.gasMin, s.gasMax);
            } else {
                rt = GamepadLogic.normalizeTrigger(
                    sampleAxis(ev, MotionEvent.AXIS_RY, histIdx, historical), s.ryMin, s.ryMax);
            }
            if (td.rightTrigger.onAnalog(rt)) {
                if (td.rightTrigger.isAbsChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                    UI_CODES[n] = GamepadLogic.GP_ABS_RZ;
                    UI_VALUES[n] = td.rightTrigger.getAbsValue();
                    n++;
                }
                if (td.rightTrigger.isBtnChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_KEY;
                    UI_CODES[n] = GamepadLogic.GP_BTN_TR2;
                    UI_VALUES[n] = td.rightTrigger.getBtnValue();
                    n++;
                }
            }
        }

        /* Hat / D-Pad */
        if (s.hasHatX || s.hasHatY) {
            float hx = s.hasHatX ? sampleAxis(ev, MotionEvent.AXIS_HAT_X, histIdx, historical) : 0f;
            float hy = s.hasHatY ? sampleAxis(ev, MotionEvent.AXIS_HAT_Y, histIdx, historical) : 0f;
            if (td.hatDpad.onHatAxis(hx, hy)) {
                if (td.hatDpad.isXChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                    UI_CODES[n] = GamepadLogic.GP_ABS_HAT0X;
                    UI_VALUES[n] = td.hatDpad.getHatX();
                    n++;
                }
                if (td.hatDpad.isYChanged()) {
                    UI_TYPES[n] = GamepadLogic.GP_EV_ABS;
                    UI_CODES[n] = GamepadLogic.GP_ABS_HAT0Y;
                    UI_VALUES[n] = td.hatDpad.getHatY();
                    n++;
                }
            }
        }

        if (n > 0) {
            UI_TYPES[n] = GamepadLogic.GP_EV_SYN;
            UI_CODES[n] = GamepadLogic.GP_SYN_REPORT;
            UI_VALUES[n] = 0;
            n++;
            nativeSendFrame(td.slot, UI_TYPES, UI_CODES, UI_VALUES, n);
        }
    }

    /* ======================== RUMBLE UPCALL & MOTORS ======================== */

    private static int getRumbleGen(TrackedDevice td) {
        synchronized (td.rumbleLock) {
            return td.rumbleGen;
        }
    }

    private static void invalidateDeviceRumble(TrackedDevice td) {
        synchronized (td.rumbleLock) {
            td.rumbleGen++;
            td.pendingStrong = 0;
            td.pendingWeak = 0;
            td.pendingDur = 0;
            td.rumblePending = false;
        }
    }

    private static void stopDeviceRumble(TrackedDevice td, boolean cancelImmediately) {
        Handler h = bgHandler;
        boolean needPost = false;
        synchronized (td.rumbleLock) {
            td.rumbleGen++;
            td.pendingStrong = 0;
            td.pendingWeak = 0;
            td.pendingDur = 0;
            if (h != null) {
                td.rumblePending = true;
                if (!td.rumbleScheduled) {
                    td.rumbleScheduled = true;
                    needPost = true;
                }
            } else {
                td.rumblePending = false;
            }
        }
        if (cancelImmediately) {
            cancelPhysicalDevice(td.androidDeviceId);
        }
        if (needPost && !h.post(td.rumbleTask)) {
            synchronized (td.rumbleLock) {
                td.rumbleScheduled = false;
            }
        }
    }

    /** Invoked by libgpbridge.so worker thread (exact JNI signature "(IIII)V"). */
    private static void onNativeRumble(int slot, int strongMag, int weakMag, int durationMs) {
        if (slot < 0 || slot >= MAX_DEVICES) return;
        Handler h = bgHandler;
        if (h == null) return;
        boolean isStop = strongMag <= 0 && weakMag <= 0;
        if (!isStop && (!running || !enabled || !rumbleEnabled)) return;
        TrackedDevice td = SLOTS.get(slot);
        if (td == null) return;
        if (!isStop && !td.rumbleSupported) return;
        boolean needPost = false;
        synchronized (td.rumbleLock) {
            if (isStop) {
                td.rumbleGen++;
                td.pendingStrong = 0;
                td.pendingWeak = 0;
                td.pendingDur = 0;
            } else {
                td.pendingStrong = strongMag;
                td.pendingWeak = weakMag;
                td.pendingDur = durationMs;
            }
            td.rumblePending = true;
            if (!td.rumbleScheduled) {
                td.rumbleScheduled = true;
                needPost = true;
            }
        }
        if (needPost && !h.post(td.rumbleTask)) {
            synchronized (td.rumbleLock) {
                td.rumbleScheduled = false;
            }
        }
    }

    private static void runRumbleOnBg(TrackedDevice td) {
        int strongMag;
        int weakMag;
        int durationMs;
        int gen;
        boolean hasPending;
        synchronized (td.rumbleLock) {
            td.rumbleScheduled = false;
            hasPending = td.rumblePending;
            td.rumblePending = false;
            strongMag = td.pendingStrong;
            weakMag = td.pendingWeak;
            durationMs = td.pendingDur;
            gen = td.rumbleGen;
        }
        if (!hasPending) return;

        Handler h = bgHandler;
        boolean isStop = strongMag <= 0 && weakMag <= 0;
        if (isStop || !rumbleEnabled) {
            if (h != null && td.rumbleFlushScheduled) {
                h.removeCallbacks(td.rumbleFlushTask);
                td.rumbleFlushScheduled = false;
            }
            td.rumbleThrottle.reset();
            td.lastStrongAmp = 0;
            td.lastWeakAmp = 0;
            cancelPhysicalDevice(td.androidDeviceId);
            return;
        }

        if (!running || !enabled || SLOTS.get(td.slot) != td || getRumbleGen(td) != gen) {
            if (h != null && td.rumbleFlushScheduled) {
                h.removeCallbacks(td.rumbleFlushTask);
                td.rumbleFlushScheduled = false;
            }
            td.rumbleThrottle.reset();
            return;
        }

        long now = SystemClock.uptimeMillis();
        if (td.rumbleThrottle.submit(strongMag, weakMag, durationMs, now)) {
            if (h != null && td.rumbleFlushScheduled) {
                h.removeCallbacks(td.rumbleFlushTask);
                td.rumbleFlushScheduled = false;
            }
            if (!running || !enabled || !rumbleEnabled || SLOTS.get(td.slot) != td || getRumbleGen(td) != gen) {
                td.rumbleThrottle.reset();
                return;
            }
            applyPhysicalRumbleOnBg(td,
                td.rumbleThrottle.getDispatchedStrongAmp(),
                td.rumbleThrottle.getDispatchedWeakAmp(),
                td.rumbleThrottle.getDispatchedDurationMs());
        } else if (h != null) {
            td.rumbleFlushGen = gen;
            if (!td.rumbleFlushScheduled) {
                long delay = Math.max(1L, td.rumbleThrottle.remainingDelayMs(now));
                td.rumbleFlushScheduled = true;
                h.postDelayed(td.rumbleFlushTask, delay);
            }
        }
    }

    private static void flushRumbleOnBg(TrackedDevice td) {
        td.rumbleFlushScheduled = false;
        int gen = td.rumbleFlushGen;
        if (!running || !enabled || !rumbleEnabled || SLOTS.get(td.slot) != td || getRumbleGen(td) != gen) {
            td.rumbleThrottle.reset();
            return;
        }
        Handler h = bgHandler;
        long now = SystemClock.uptimeMillis();
        if (td.rumbleThrottle.flushDue(now)) {
            if (!running || !enabled || !rumbleEnabled || SLOTS.get(td.slot) != td || getRumbleGen(td) != gen) {
                td.rumbleThrottle.reset();
                return;
            }
            applyPhysicalRumbleOnBg(td,
                td.rumbleThrottle.getDispatchedStrongAmp(),
                td.rumbleThrottle.getDispatchedWeakAmp(),
                td.rumbleThrottle.getDispatchedDurationMs());
        } else if (td.rumbleThrottle.hasPending() && h != null) {
            long delay = Math.max(1L, td.rumbleThrottle.remainingDelayMs(now));
            td.rumbleFlushScheduled = true;
            h.postDelayed(td.rumbleFlushTask, delay);
        }
    }

    private static void applyPhysicalRumbleOnBg(TrackedDevice td, int strongAmp, int weakAmp, int durationMs) {
        InputDevice dev = getInputDeviceSafe(td.androidDeviceId);
        if (dev == null) {
            td.lastStrongAmp = 0;
            td.lastWeakAmp = 0;
            return;
        }
        if (strongAmp <= 0 && weakAmp <= 0) {
            cancelPhysicalDevice(dev);
            td.lastStrongAmp = 0;
            td.lastWeakAmp = 0;
            return;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (td.motorCount >= 2
                    && ((td.lastStrongAmp > 0 && strongAmp == 0) || (td.lastWeakAmp > 0 && weakAmp == 0))) {
                GamepadApi31.cancel(dev);
            }
            GamepadApi31.vibrate(dev, strongAmp, weakAmp, durationMs);
        } else {
            legacyVibrate(dev, strongAmp, weakAmp, durationMs);
        }
        td.lastStrongAmp = strongAmp;
        td.lastWeakAmp = weakAmp;
    }

    private static void stopAllPhysicalRumbleAsync() {
        List<TrackedDevice> snapshot = snapshotTrackedDevices();
        for (TrackedDevice td : snapshot) {
            stopDeviceRumble(td, true);
        }
    }

    private static void stopAllPhysicalRumbleNow() {
        Handler h = bgHandler;
        List<TrackedDevice> snapshot = snapshotTrackedDevices();
        for (TrackedDevice td : snapshot) {
            invalidateDeviceRumble(td);
            if (h != null) {
                h.removeCallbacks(td.rumbleFlushTask);
                td.rumbleFlushScheduled = false;
            }
            td.rumbleThrottle.reset();
            td.lastStrongAmp = 0;
            td.lastWeakAmp = 0;
            cancelPhysicalDevice(td.androidDeviceId);
        }
    }

    private static int queryMotorCount(InputDevice dev) {
        if (dev == null) return 0;
        if (Build.VERSION.SDK_INT >= 31) {
            return GamepadApi31.motorCount(dev);
        }
        return legacyHasVibrator(dev) ? 1 : 0;
    }

    private static void cancelPhysicalDevice(int deviceId) {
        InputDevice dev = getInputDeviceSafe(deviceId);
        if (dev != null) cancelPhysicalDevice(dev);
    }

    private static void cancelPhysicalDevice(InputDevice dev) {
        if (dev == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            GamepadApi31.cancel(dev);
        } else {
            legacyCancel(dev);
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean legacyHasVibrator(InputDevice dev) {
        if (dev == null) return false;
        try {
            Vibrator v = dev.getVibrator();
            return v != null && v.hasVibrator();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static void legacyVibrate(InputDevice dev, int strongAmp, int weakAmp, int durationMs) {
        if (dev == null) return;
        try {
            Vibrator v = dev.getVibrator();
            if (v == null || !v.hasVibrator()) return;
            int amp = Math.max(strongAmp, weakAmp);
            if (amp <= 0) {
                v.cancel();
                return;
            }
            int effAmp = v.hasAmplitudeControl()
                ? Math.max(1, Math.min(255, amp))
                : VibrationEffect.DEFAULT_AMPLITUDE;
            int dur = GamepadLogic.clampRumbleDurationMs(durationMs);
            v.vibrate(VibrationEffect.createOneShot(dur, effAmp));
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static void legacyCancel(InputDevice dev) {
        if (dev == null) return;
        try {
            Vibrator v = dev.getVibrator();
            if (v != null) v.cancel();
        } catch (Throwable ignored) {}
    }

    /* ======================== DIAGNOSTICS FOR SETTINGS UI ======================== */

    public static List<DeviceInfo> listDevices() {
        List<DeviceInfo> out = new ArrayList<>();
        if (running && enabled) {
            for (int i = 0; i < MAX_DEVICES; i++) {
                TrackedDevice td = SLOTS.get(i);
                if (td != null) {
                    out.add(new DeviceInfo(td.slot, td.androidDeviceId, td.name, td.motorCount, td.rumbleSupported));
                }
            }
            return out;
        }
        /* When no Linux instance is running (or bridge disabled), still inspect connected hardware for Settings UI. */
        int[] ids;
        try {
            ids = InputDevice.getDeviceIds();
        } catch (Throwable ignored) {
            ids = null;
        }
        if (ids == null) return out;
        int slot = 0;
        for (int id : ids) {
            if (slot >= MAX_DEVICES) break;
            InputDevice dev = getInputDeviceSafe(id);
            if (dev == null || !isGamepadInputDevice(dev)) continue;
            int motors = queryMotorCount(dev);
            String name = dev.getName();
            if (name == null || name.isEmpty()) name = "Oronix Virtual Gamepad";
            out.add(new DeviceInfo(slot, id, name, motors, motors > 0));
            slot++;
        }
        return out;
    }

    public static boolean testRumble(int slot, int strongMag, int weakMag, int durationMs) {
        if (slot < 0 || slot >= MAX_DEVICES) return false;
        int devId = -1;
        TrackedDevice td = (running && enabled) ? SLOTS.get(slot) : null;
        if (td != null) {
            if (!td.rumbleSupported) return false;
            devId = td.androidDeviceId;
        } else {
            List<DeviceInfo> devs = listDevices();
            for (DeviceInfo d : devs) {
                if (d.slot == slot) {
                    if (!d.rumbleSupported) return false;
                    devId = d.androidDeviceId;
                    break;
                }
            }
        }
        if (devId < 0) return false;
        InputDevice dev = getInputDeviceSafe(devId);
        if (dev == null) return false;
        int sAmp = GamepadLogic.mapRumbleAmplitude(strongMag);
        int wAmp = GamepadLogic.mapRumbleAmplitude(weakMag);
        int dur = GamepadLogic.clampRumbleDurationMs(durationMs);
        if (sAmp <= 0 && wAmp <= 0) {
            cancelPhysicalDevice(dev);
            return true;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            GamepadApi31.vibrate(dev, sAmp, wAmp, dur);
        } else {
            legacyVibrate(dev, sAmp, wAmp, dur);
        }
        return true;
    }

    /* ======================== JNI EXPORTS (libgpbridge.so) ======================== */

    private static native boolean nativeStart();
    private static native void nativeStop();
    private static native boolean nativeRegisterInstance(String instId, String vinputDir);
    private static native void nativeUnregisterInstance(String instId);
    private static native void nativeSetFocusedInstance(String instId);
    private static native int nativeAddDevice(int androidDevId, String name, int caps, int flatX, int flatY);
    private static native void nativeRemoveDevice(int slot);
    private static native void nativeSendButton(int slot, int linuxCode, int value);
    private static native void nativeSendAxis(int slot, int linuxAbsCode, int value);
    private static native void nativeSendSync(int slot);
    private static native void nativeSendFrame(int slot, int[] types, int[] codes, int[] values, int count);
    private static native void nativeNeutralizeSlot(int slot);
    private static native void nativeStopAllRumble();
}
