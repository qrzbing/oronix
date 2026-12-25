package today.honkai.oronix.input;

import java.util.Locale;

/**
 * Pure-JVM gamepad button mapping, axis/trigger normalization, Hat/D-Pad and
 * L2/R2 trigger deduplication state machines, device source classification,
 * and focus/rumble safety logic.
 *
 * Zero android.* imports so this class compiles and runs directly on host JDK 11.
 * Linux button/axis constants match app/jni/gp_proto.h and <linux/input-event-codes.h>
 * verbatim (notably BTN_NORTH == BTN_X == 0x133 and BTN_WEST == BTN_Y == 0x134).
 */
public final class GamepadLogic {
    private GamepadLogic() {}

    /* ---- Android KeyEvent keycode constants (verified against android.jar) ---- */
    static final int KEYCODE_BACK           = 4;
    static final int KEYCODE_DPAD_UP        = 19;
    static final int KEYCODE_DPAD_DOWN      = 20;
    static final int KEYCODE_DPAD_LEFT      = 21;
    static final int KEYCODE_DPAD_RIGHT     = 22;
    static final int KEYCODE_DPAD_CENTER    = 23;
    static final int KEYCODE_BUTTON_A       = 96;
    static final int KEYCODE_BUTTON_B       = 97;
    static final int KEYCODE_BUTTON_C       = 98;
    static final int KEYCODE_BUTTON_X       = 99;
    static final int KEYCODE_BUTTON_Y       = 100;
    static final int KEYCODE_BUTTON_Z       = 101;
    static final int KEYCODE_BUTTON_L1      = 102;
    static final int KEYCODE_BUTTON_R1      = 103;
    public static final int KEYCODE_BUTTON_L2      = 104;
    public static final int KEYCODE_BUTTON_R2      = 105;
    static final int KEYCODE_BUTTON_THUMBL  = 106;
    static final int KEYCODE_BUTTON_THUMBR  = 107;
    static final int KEYCODE_BUTTON_START   = 108;
    static final int KEYCODE_BUTTON_SELECT  = 109;
    static final int KEYCODE_BUTTON_MODE    = 110;

    /* ---- Android MotionEvent axis constants (verified against android.jar) ---- */
    static final int AXIS_X         = 0;
    static final int AXIS_Y         = 1;
    static final int AXIS_Z         = 11;
    static final int AXIS_RX        = 12;
    static final int AXIS_RY        = 13;
    static final int AXIS_RZ        = 14;
    static final int AXIS_HAT_X     = 15;
    static final int AXIS_HAT_Y     = 16;
    static final int AXIS_LTRIGGER  = 17;
    static final int AXIS_RTRIGGER  = 18;
    static final int AXIS_THROTTLE  = 19;
    static final int AXIS_GAS       = 22;
    static final int AXIS_BRAKE     = 23;

    /* ---- Android InputDevice source constants (verified against android.jar) ---- */
    static final int SOURCE_UNKNOWN        = 0x00000000;
    static final int SOURCE_CLASS_BUTTON   = 0x00000001;
    static final int SOURCE_CLASS_POINTER  = 0x00000002;
    static final int SOURCE_CLASS_TRACKBALL = 0x00000004;
    static final int SOURCE_CLASS_POSITION = 0x00000008;
    static final int SOURCE_CLASS_JOYSTICK = 0x00000010;
    static final int SOURCE_CLASS_MASK     = 0x000000FF;
    static final int SOURCE_KEYBOARD       = 0x00000101;
    static final int SOURCE_DPAD           = 0x00000201;
    static final int SOURCE_GAMEPAD        = 0x00000401;
    static final int SOURCE_TOUCHSCREEN    = 0x00001002;
    static final int SOURCE_MOUSE          = 0x00002002;
    static final int SOURCE_STYLUS         = 0x00004002;
    static final int SOURCE_TRACKBALL      = 0x00010004;
    static final int SOURCE_MOUSE_RELATIVE = 0x00020004;
    static final int SOURCE_TOUCHPAD       = 0x00100008;
    static final int SOURCE_ROTARY_ENCODER = 0x00400000;
    static final int SOURCE_JOYSTICK       = 0x01000010;
    static final int SOURCE_HDMI           = 0x02000001;
    static final int SOURCE_SENSOR         = 0x04000000;

    /* ---- Linux evdev event types & codes (frozen contract app/jni/gp_proto.h) ---- */
    public static final int GP_EV_SYN         = 0x00;
    public static final int GP_EV_KEY         = 0x01;
    public static final int GP_EV_ABS         = 0x03;
    static final int GP_EV_FF          = 0x15;

    public static final int GP_SYN_REPORT     = 0;
    static final int GP_SYN_DROPPED    = 3;

    /* Verified against <linux/input-event-codes.h> & SDL3 evdev mapping:
     *   BTN_A = BTN_SOUTH = 0x130 (304)
     *   BTN_B = BTN_EAST  = 0x131 (305)
     *   BTN_X = BTN_NORTH = 0x133 (307)
     *   BTN_Y = BTN_WEST  = 0x134 (308)
     */
    static final int GP_BTN_SOUTH      = 0x130; /* 304: A / Cross */
    static final int GP_BTN_EAST       = 0x131; /* 305: B / Circle */
    static final int GP_BTN_NORTH      = 0x133; /* 307: X / Triangle (BTN_NORTH == BTN_X) */
    static final int GP_BTN_WEST       = 0x134; /* 308: Y / Square (BTN_WEST == BTN_Y) */
    static final int GP_BTN_TL         = 0x136; /* 310: L1 / LB */
    static final int GP_BTN_TR         = 0x137; /* 311: R1 / RB */
    public static final int GP_BTN_TL2        = 0x138; /* 312: L2 digital */
    public static final int GP_BTN_TR2        = 0x139; /* 313: R2 digital */
    static final int GP_BTN_SELECT     = 0x13A; /* 314: Back / View / Share */
    static final int GP_BTN_START      = 0x13B; /* 315: Start / Menu / Options */
    static final int GP_BTN_MODE       = 0x13C; /* 316: Guide / Home / PS */
    static final int GP_BTN_THUMBL     = 0x13D; /* 317: L3 */
    static final int GP_BTN_THUMBR     = 0x13E; /* 318: R3 */
    static final int GP_BTN_DPAD_UP    = 0x220; /* 544 */
    static final int GP_BTN_DPAD_DOWN  = 0x221; /* 545 */
    static final int GP_BTN_DPAD_LEFT  = 0x222; /* 546 */
    static final int GP_BTN_DPAD_RIGHT = 0x223; /* 547 */

    /* Linux absolute axes (frozen contract app/jni/gp_proto.h) */
    public static final int GP_ABS_X          = 0x00;
    public static final int GP_ABS_Y          = 0x01;
    public static final int GP_ABS_Z          = 0x02;
    public static final int GP_ABS_RX         = 0x03;
    public static final int GP_ABS_RY         = 0x04;
    public static final int GP_ABS_RZ         = 0x05;
    public static final int GP_ABS_HAT0X      = 0x10;
    public static final int GP_ABS_HAT0Y      = 0x11;

    /* Normalization & device capability constants */
    static final int STICK_MIN         = -32768;
    static final int STICK_MAX         = 32767;
    static final int TRIGGER_MIN       = 0;
    static final int TRIGGER_MAX       = 1023;
    static final int HAT_MIN           = -1;
    static final int HAT_MAX           = 1;
    public static final int CAPS_HAS_RUMBLE   = 1;

    /* Trigger digital hysteresis thresholds (0..1023 scale) */
    static final int TRIGGER_DIGITAL_PRESS_THRESHOLD   = 512;
    static final int TRIGGER_DIGITAL_RELEASE_THRESHOLD = 256;

    /* Focus & rumble safety constants */
    static final int RUMBLE_WATCHDOG_MS         = 5000;
    static final int FOCUS_LOSS_DEBOUNCE_MS     = 80;
    static final int RUMBLE_THROTTLE_MIN_MS     = 8;
    static final int RUMBLE_THROTTLE_MAX_MS     = 16;
    static final int RUMBLE_THROTTLE_DEFAULT_MS = 12;

    /* Key dispatch classification outcomes */
    public static final int KEY_ACTION_IGNORE       = 0;
    public static final int KEY_ACTION_CONSUME_ONLY = 1;
    static final int KEY_ACTION_BUTTON       = 2;
    public static final int KEY_ACTION_DPAD         = 3;

    /* ---- Device Source Classification ---- */

    /**
     * Returns true iff sources contains full SOURCE_GAMEPAD or SOURCE_JOYSTICK bits.
     * Uses exact Android InputDevice.supportsSource() semantics: (sources & s) == s,
     * preventing SOURCE_KEYBOARD (0x101) from falsely matching SOURCE_GAMEPAD (0x401)
     * via the shared SOURCE_CLASS_BUTTON bit (0x01).
     */
    public static boolean isGamepadSource(int sources) {
        return (sources & SOURCE_GAMEPAD) == SOURCE_GAMEPAD
            || (sources & SOURCE_JOYSTICK) == SOURCE_JOYSTICK;
    }

    /**
     * Returns true iff sources contains full SOURCE_TOUCHSCREEN (0x00001002) bits.
     * Uses exact Android InputDevice.supportsSource() semantics so SOURCE_MOUSE (0x2002),
     * SOURCE_STYLUS (0x4002), and DualSense/DualShock 4 SOURCE_TOUCHPAD (0x00100008)
     * never falsely match.
     */
    public static boolean isTouchscreenSource(int sources) {
        return (sources & SOURCE_TOUCHSCREEN) == SOURCE_TOUCHSCREEN;
    }

    /**
     * Returns true when a device has a synthetic internal kernel identity (not external
     * and zero USB/Bluetooth VID/PID). OEM kernel /dev/uinput system injectors expose
     * this identity while Android's InputDevice.isVirtual() remains false (isVirtual()
     * is only true for deviceId < 0, i.e. VIRTUAL_KEYBOARD).
     *
     * Note: Built-in physical Android handheld controllers (AYN Odin, Retroid Pocket,
     * AYANEO, GPD, etc.) may also be internal with zero VID/PID over GPIO/I2C, so this
     * predicate must NEVER be used alone to reject a device.
     */
    static boolean isSyntheticInternalIdentity(boolean isExternal, int vendorId, int productId) {
        return !isExternal && vendorId == 0 && productId == 0;
    }

    /**
     * Returns true for OEM kernel /dev/uinput virtual input injectors (such as Xiaomi
     * HyperOS "uinput-xiaomi" and fingerprint/touch daemons "uinput-goodix", "uinput-fpc*",
     * "uinput-silead", "uinput-focal", "uinput-elan", "uinput-synaptics", "uinput-novatek",
     * "uinput-himax", etc.).
     *
     * Intentionally does NOT gate on !isExternal && vendorId == 0 && productId == 0 because
     * real Android OEM /dev/uinput HAL daemons routinely assign placeholder VID/PIDs (e.g.
     * 0x0001/0x0001, 0x1234, or the OEM's VID) and/or BUS_USB (making isExternal() true).
     * No physical USB/BT gamepad (including real Xiaomi Gamepad / MI Gamepad) or built-in
     * Android handheld controller uses a kernel name equal to "uinput" or prefixed with
     * "uinput-", "uinput_", or "uinput ".
     */
    public static boolean isOemUinputVirtualDevice(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return lower.equals("uinput")
            || lower.startsWith("uinput-")
            || lower.startsWith("uinput_")
            || lower.startsWith("uinput ");
    }

    /**
     * Returns true when an InputDevice is a non-physical OEM virtual injector or impossible
     * omni-injector that must never be misclassified as a physical hardware keyboard (or
     * gamepad):
     * - OEM kernel /dev/uinput daemons ("uinput", "uinput-*", "uinput_*", "uinput *")
     * - Any device declaring SOURCE_TOUCHSCREEN (trackpad SOURCE_TOUCHPAD 0x100008 and
     *   SOURCE_MOUSE 0x2002 never match)
     * - Internal zero-VID/PID omni-injectors (!isExternal && vid==0 && pid==0) advertising
     *   SOURCE_GAMEPAD or SOURCE_JOYSTICK alongside keyboard capabilities
     *
     * Real physical keyboards — external USB/BT keyboards (including BLE HOGP keyboards with
     * Consumer Control ABS_VOLUME -> SOURCE_JOYSTICK), tablet pogo-pin keyboards (with or
     * without SOURCE_TOUCHPAD), and built-in QWERTY phone keyboards — always return false.
     */
    public static boolean isNonPhysicalVirtualInputDevice(String name,
                                                          int sources,
                                                          boolean isExternal,
                                                          int vendorId,
                                                          int productId) {
        if (isOemUinputVirtualDevice(name)) {
            return true;
        }
        if (isTouchscreenSource(sources)) {
            return true;
        }
        return isSyntheticInternalIdentity(isExternal, vendorId, productId)
            && isGamepadSource(sources);
    }

    /**
     * Returns true when a rejected gamepad candidate's device name is safe to include in
     * diagnostics logcat. Allows OEM kernel/internal injector names ("oem_uinput",
     * "internal_alpha_keyboard", and internal "touchscreen_source") while omitting names
     * for external devices such as personal Bluetooth keyboards ("joystick_alpha_keyboard")
     * or accessories ("missing_capabilities") so diagnostics reports do not leak user aliases.
     */
    public static boolean shouldLogRejectedDeviceName(String rejectReason, boolean isExternal) {
        if ("oem_uinput".equals(rejectReason) || "internal_alpha_keyboard".equals(rejectReason)) {
            return true;
        }
        return !isExternal && "touchscreen_source".equals(rejectReason);
    }

    /**
     * Classifies whether an Android InputDevice should be registered as a virtual gamepad.
     * Filters out virtual devices, pure keyboards, mice, touchscreens, volume/power nodes,
     * and non-gamepad sensors reporting SOURCE_JOYSTICK without gamepad keys or axes.
     */
    public static boolean isGamepadDevice(int sources, boolean isVirtual, boolean hasGamepadKeysOrAxes) {
        if (isVirtual || !hasGamepadKeysOrAxes || isTouchscreenSource(sources)) {
            return false;
        }
        return isGamepadSource(sources);
    }

    /**
     * Evaluates whether a physical Android InputDevice has genuine gamepad/joystick
     * capabilities rather than being a sensor, touchscreen omni-injector, media knob,
     * or alphabetic keyboard (such as BLE HOGP keyboards whose Consumer Control HID
     * report exposes ABS_VOLUME -> SOURCE_JOYSTICK/AXIS_GENERIC_1 and
     * BTN_MISC -> KEYCODE_BUTTON_1).
     */
    public static boolean hasRealGamepadCapabilities(int sources,
                                                     boolean hasStandardGamepadKeys,
                                                     boolean hasGenericButtons,
                                                     boolean hasStick,
                                                     boolean hasHat,
                                                     boolean isAlphaKeyboard) {
        if (isTouchscreenSource(sources)) {
            return false;
        }
        boolean isExplicitGamepad = (sources & SOURCE_GAMEPAD) == SOURCE_GAMEPAD;
        boolean isJoystick = (sources & SOURCE_JOYSTICK) == SOURCE_JOYSTICK;
        if (!isExplicitGamepad && !isJoystick) {
            return false;
        }
        if (isExplicitGamepad) {
            return hasStandardGamepadKeys || hasStick || hasHat;
        }
        /* SOURCE_JOYSTICK without SOURCE_GAMEPAD: never hijack a full alphabetic keyboard. */
        if (isAlphaKeyboard) {
            return false;
        }
        /* Non-gamepad joysticks / flight sticks require either standard gamepad buttons
         * (BUTTON_A..MODE) or an X/Y analog stick paired with generic buttons (BUTTON_1..4)
         * or a hat switch. Generic BUTTON_1 (which aliases Linux BTN_MISC=256) alone without
         * a stick must not classify consumer/media devices as gamepads. */
        return hasStandardGamepadKeys || (hasStick && (hasGenericButtons || hasHat));
    }

    /**
     * Full capability-aware gamepad classification combining source flags, virtuality,
     * button/axis probes, and alphabetic-keyboard exclusion.
     */
    public static boolean isGamepadDevice(int sources, boolean isVirtual,
                                          boolean hasStandardGamepadKeys,
                                          boolean hasGenericButtons,
                                          boolean hasStick,
                                          boolean hasHat,
                                          boolean isAlphaKeyboard) {
        if (isVirtual) {
            return false;
        }
        return hasRealGamepadCapabilities(sources, hasStandardGamepadKeys, hasGenericButtons,
            hasStick, hasHat, isAlphaKeyboard);
    }

    /**
     * Returns a concise rejection reason if an Android InputDevice must NOT be admitted
     * as a virtual gamepad, or {@code null} when the device should be admitted.
     *
     * Guards against OEM kernel /dev/uinput system injectors (e.g. "uinput-xiaomi") and
     * impossible omni-injector combinations (SOURCE_TOUCHSCREEN, or internal zero-VID/PID
     * full alphabetic keyboards advertising SOURCE_GAMEPAD) while preserving built-in
     * physical handheld controllers, DualSense/DS4 touchpads, real non-rumble gamepads,
     * and external USB/BT gamepad-keyboard combos.
     */
    public static String gamepadRejectReason(String name,
                                             int sources,
                                             boolean isVirtual,
                                             boolean isExternal,
                                             int vendorId,
                                             int productId,
                                             boolean hasStandardGamepadKeys,
                                             boolean hasGenericButtons,
                                             boolean hasStick,
                                             boolean hasHat,
                                             boolean isAlphaKeyboard) {
        if (isVirtual) {
            return "virtual";
        }
        if (!isGamepadSource(sources)) {
            return "non_gamepad_source";
        }
        if (isOemUinputVirtualDevice(name)) {
            return "oem_uinput";
        }
        if (isTouchscreenSource(sources)) {
            return "touchscreen_source";
        }
        if (isAlphaKeyboard && isSyntheticInternalIdentity(isExternal, vendorId, productId)) {
            return "internal_alpha_keyboard";
        }
        if (!hasRealGamepadCapabilities(sources, hasStandardGamepadKeys, hasGenericButtons,
                hasStick, hasHat, isAlphaKeyboard)) {
            boolean isExplicitGamepad = (sources & SOURCE_GAMEPAD) == SOURCE_GAMEPAD;
            if (!isExplicitGamepad && isAlphaKeyboard) {
                return "joystick_alpha_keyboard";
            }
            return "missing_capabilities";
        }
        return null;
    }

    /**
     * Identity- and capability-aware gamepad classification combining device identity
     * (name, external bus flag, VID/PID), source flags, virtuality, button/axis probes,
     * OEM uinput filtering, and omni-injector / alphabetic-keyboard guards.
     */
    public static boolean isGamepadDevice(String name,
                                          int sources,
                                          boolean isVirtual,
                                          boolean isExternal,
                                          int vendorId,
                                          int productId,
                                          boolean hasStandardGamepadKeys,
                                          boolean hasGenericButtons,
                                          boolean hasStick,
                                          boolean hasHat,
                                          boolean isAlphaKeyboard) {
        return gamepadRejectReason(name, sources, isVirtual, isExternal, vendorId, productId,
            hasStandardGamepadKeys, hasGenericButtons, hasStick, hasHat, isAlphaKeyboard) == null;
    }

    /* ---- Standard Button Mapping ---- */

    /**
     * Maps Android KEYCODE_BUTTON_* and KEYCODE_DPAD_* to Linux GP_BTN_* codes.
     * Returns -1 if keyCode is not a standard gamepad button.
     */
    public static int mapAndroidKeyToLinuxBtn(int keyCode) {
        switch (keyCode) {
            case KEYCODE_BUTTON_A:      return GP_BTN_SOUTH;
            case KEYCODE_BUTTON_B:      return GP_BTN_EAST;
            case KEYCODE_BUTTON_X:      return GP_BTN_NORTH; /* BTN_X == BTN_NORTH == 0x133 */
            case KEYCODE_BUTTON_Y:      return GP_BTN_WEST;  /* BTN_Y == BTN_WEST  == 0x134 */
            case KEYCODE_BUTTON_L1:     return GP_BTN_TL;
            case KEYCODE_BUTTON_R1:     return GP_BTN_TR;
            case KEYCODE_BUTTON_L2:     return GP_BTN_TL2;
            case KEYCODE_BUTTON_R2:     return GP_BTN_TR2;
            case KEYCODE_BUTTON_THUMBL: return GP_BTN_THUMBL;
            case KEYCODE_BUTTON_THUMBR: return GP_BTN_THUMBR;
            case KEYCODE_BUTTON_START:  return GP_BTN_START;
            case KEYCODE_BUTTON_SELECT: return GP_BTN_SELECT;
            case KEYCODE_BUTTON_MODE:   return GP_BTN_MODE;
            case KEYCODE_DPAD_UP:       return GP_BTN_DPAD_UP;
            case KEYCODE_DPAD_DOWN:     return GP_BTN_DPAD_DOWN;
            case KEYCODE_DPAD_LEFT:     return GP_BTN_DPAD_LEFT;
            case KEYCODE_DPAD_RIGHT:    return GP_BTN_DPAD_RIGHT;
            default:                    return -1;
        }
    }

    /**
     * Source-aware key mapping that also handles gamepad KEYCODE_BACK (4) when coming
     * from SOURCE_GAMEPAD / SOURCE_JOYSTICK (e.g., Xbox Bluetooth View/Back button or
     * Android BUTTON_B fallback). Non-gamepad KEYCODE_BACK returns -1 so system Back
     * navigation works normally.
     */
    static int mapAndroidKeyToLinuxBtn(int keyCode, int eventSource) {
        return mapAndroidKeyToLinuxBtn(keyCode, eventSource, false);
    }

    public static int mapAndroidKeyToLinuxBtn(int keyCode, int eventSource, boolean isFallback) {
        if (keyCode == KEYCODE_BACK) {
            if (!isGamepadSource(eventSource) || isFallback) {
                return -1;
            }
            return GP_BTN_SELECT;
        }
        return mapAndroidKeyToLinuxBtn(keyCode);
    }

    static boolean isDpadKeyCode(int keyCode) {
        return keyCode == KEYCODE_DPAD_UP
            || keyCode == KEYCODE_DPAD_DOWN
            || keyCode == KEYCODE_DPAD_LEFT
            || keyCode == KEYCODE_DPAD_RIGHT;
    }

    static boolean isGamepadBack(int keyCode, int eventSource) {
        return keyCode == KEYCODE_BACK && isGamepadSource(eventSource);
    }

    /**
     * Determines how WaylandActivity should dispatch a KeyEvent:
     * - KEY_ACTION_IGNORE: pass through to Wayland keyboard / Android system.
     * - KEY_ACTION_CONSUME_ONLY: consume without emitting a duplicate button (e.g.,
     *   Android synthesized fallback KEYCODE_BACK from BUTTON_B, or gamepad DPAD_CENTER).
     * - KEY_ACTION_DPAD: feed into HatDpadState to emit deduplicated ABS_HAT0X/ABS_HAT0Y.
     * - KEY_ACTION_BUTTON: emit mapped Linux GP_BTN_* button.
     */
    public static int classifyGamepadKey(int keyCode, int eventSource, boolean isFallback) {
        if (!isGamepadSource(eventSource)) {
            return KEY_ACTION_IGNORE;
        }
        if (keyCode == KEYCODE_BACK) {
            return isFallback ? KEY_ACTION_CONSUME_ONLY : KEY_ACTION_BUTTON;
        }
        if (isDpadKeyCode(keyCode)) {
            return KEY_ACTION_DPAD;
        }
        if (keyCode == KEYCODE_DPAD_CENTER) {
            return KEY_ACTION_CONSUME_ONLY;
        }
        return mapAndroidKeyToLinuxBtn(keyCode) >= 0 ? KEY_ACTION_BUTTON : KEY_ACTION_IGNORE;
    }

    static boolean shouldConsumeGamepadKey(int keyCode, int eventSource, boolean isFallback) {
        return classifyGamepadKey(keyCode, eventSource, isFallback) != KEY_ACTION_IGNORE;
    }

    /* ---- Axis & Trigger Normalization ---- */

    /**
     * Normalizes an Android analog stick axis float in [-1.0, 1.0] to Linux
     * signed 16-bit range [-32768, 32767] with clamping and NaN/Infinity safety.
     */
    public static int normalizeStick(float raw) {
        if (Float.isNaN(raw) || raw == 0.0f) {
            return 0;
        }
        if (raw <= -1.0f) {
            return STICK_MIN;
        }
        if (raw >= 1.0f) {
            return STICK_MAX;
        }
        if (raw < 0.0f) {
            int v = Math.round(raw * 32768.0f);
            return Math.max(STICK_MIN, Math.min(0, v));
        }
        int v = Math.round(raw * 32767.0f);
        return Math.max(0, Math.min(STICK_MAX, v));
    }

    /**
     * Converts Android MotionRange.getFlat() (float in [0.0, 1.0]) to Linux
     * input_absinfo.flat integer in [0, 32767].
     */
    public static int normalizeFlat(float androidFlat) {
        if (Float.isNaN(androidFlat) || androidFlat <= 0.0f) {
            return 0;
        }
        if (androidFlat >= 1.0f) {
            return STICK_MAX;
        }
        int v = Math.round(androidFlat * 32767.0f);
        return Math.max(0, Math.min(STICK_MAX, v));
    }

    /**
     * Normalizes a standard [0.0, 1.0] Android trigger axis to Linux [0, 1023].
     */
    static int normalizeTrigger(float raw) {
        return normalizeTrigger(raw, 0.0f, 1.0f);
    }

    /**
     * Normalizes an Android trigger axis with arbitrary MotionRange [rangeMin, rangeMax]
     * (supporting both [0.0, 1.0] and [-1.0, 1.0] controllers) to Linux [0, 1023].
     */
    public static int normalizeTrigger(float raw, float rangeMin, float rangeMax) {
        if (Float.isNaN(raw)) {
            return TRIGGER_MIN;
        }
        float min = rangeMin;
        float max = rangeMax;
        if (Float.isNaN(min) || Float.isNaN(max) || Float.isInfinite(min) || Float.isInfinite(max) || max <= min) {
            min = 0.0f;
            max = 1.0f;
        }
        if (raw <= min) {
            return TRIGGER_MIN;
        }
        if (raw >= max) {
            return TRIGGER_MAX;
        }
        float norm = (raw - min) / (max - min);
        if (Float.isNaN(norm) || norm <= 0.0f) {
            return TRIGGER_MIN;
        }
        if (norm >= 1.0f) {
            return TRIGGER_MAX;
        }
        int v = Math.round(norm * (float) TRIGGER_MAX);
        return Math.max(TRIGGER_MIN, Math.min(TRIGGER_MAX, v));
    }

    /**
     * Unifies primary and alternate Android trigger axes (e.g. AXIS_LTRIGGER + AXIS_BRAKE,
     * or AXIS_RTRIGGER + AXIS_GAS) into a single [0, 1023] value.
     */
    public static int selectTriggerValue(float primaryRaw, boolean hasPrimary, float primaryMin, float primaryMax,
                                  float altRaw, boolean hasAlt, float altMin, float altMax) {
        int a = hasPrimary ? normalizeTrigger(primaryRaw, primaryMin, primaryMax) : 0;
        int b = hasAlt ? normalizeTrigger(altRaw, altMin, altMax) : 0;
        return Math.max(a, b);
    }

    /**
     * Quantizes a raw Android AXIS_HAT_X or AXIS_HAT_Y float into {-1, 0, 1}.
     */
    static int quantizeHat(float raw) {
        if (Float.isNaN(raw)) {
            return 0;
        }
        if (raw <= -0.5f) {
            return -1;
        }
        if (raw >= 0.5f) {
            return 1;
        }
        return 0;
    }

    /* ---- Trigger / Digital L2/R2 Deduplication State Machine ---- */

    /**
     * Deduplicates analog trigger axis (ABS_Z / ABS_RZ) and digital L2/R2 button
     * events (BTN_TL2 / BTN_TR2) for a single trigger (left or right).
     *
     * - Controllers reporting both analog axis and digital L2/R2: analog owns ABS_Z/RZ
     *   (digital press/release never clobbers partial analog pull), and BTN_TL2/TR2 only
     *   emits on true 0<->1 transitions without duplicate presses or key-repeat chatter.
     * - Digital-only controllers (e.g. Switch Pro): digital L2/R2 synthesizes full
     *   0/1023 ABS_Z/RZ alongside BTN_TL2/TR2.
     * - Analog-only controllers: hysteresis (press >= 512, release <= 256) synthesizes
     *   clean BTN_TL2/TR2 without jitter.
     */
    public static final class TriggerDedupState {
        private boolean hasAnalogSource;
        private boolean hasDigitalSource;
        private boolean digitalDown;
        private int emittedAbs;
        private int emittedBtn;
        private boolean lastAbsChanged;
        private boolean lastBtnChanged;

        public boolean onAnalog(int normalizedValue) {
            int v = Math.max(TRIGGER_MIN, Math.min(TRIGGER_MAX, normalizedValue));
            hasAnalogSource = true;

            int nextAbs = v;
            int nextBtn = emittedBtn;
            if (hasDigitalSource) {
                /* Digital source reported by hardware: keep digital state coherent, but
                 * ensure full release (0) clears any missed digital key-up. */
                if (v == 0 && !digitalDown) {
                    nextBtn = 0;
                } else if (digitalDown) {
                    nextBtn = 1;
                } else if (emittedBtn == 0 && v >= TRIGGER_DIGITAL_PRESS_THRESHOLD) {
                    nextBtn = 1;
                } else if (emittedBtn == 1 && v <= TRIGGER_DIGITAL_RELEASE_THRESHOLD) {
                    nextBtn = 0;
                }
            } else {
                if (emittedBtn == 0 && v >= TRIGGER_DIGITAL_PRESS_THRESHOLD) {
                    nextBtn = 1;
                } else if (emittedBtn == 1 && v <= TRIGGER_DIGITAL_RELEASE_THRESHOLD) {
                    nextBtn = 0;
                }
            }

            lastAbsChanged = (nextAbs != emittedAbs);
            lastBtnChanged = (nextBtn != emittedBtn);
            emittedAbs = nextAbs;
            emittedBtn = nextBtn;
            return lastAbsChanged || lastBtnChanged;
        }

        public boolean onDigital(boolean down) {
            hasDigitalSource = true;
            digitalDown = down;

            int nextAbs = emittedAbs;
            if (!hasAnalogSource) {
                nextAbs = down ? TRIGGER_MAX : TRIGGER_MIN;
            }
            int nextBtn = down ? 1 : 0;

            lastAbsChanged = (nextAbs != emittedAbs);
            lastBtnChanged = (nextBtn != emittedBtn);
            emittedAbs = nextAbs;
            emittedBtn = nextBtn;
            return lastAbsChanged || lastBtnChanged;
        }

        public boolean isAbsChanged() { return lastAbsChanged; }
        public boolean isBtnChanged() { return lastBtnChanged; }
        public int getAbsValue() { return emittedAbs; }
        public int getBtnValue() { return emittedBtn; }
        boolean hasAnalogSource() { return hasAnalogSource; }

        public void reset() {
            hasAnalogSource = false;
            hasDigitalSource = false;
            digitalDown = false;
            emittedAbs = 0;
            emittedBtn = 0;
            lastAbsChanged = false;
            lastBtnChanged = false;
        }
    }

    /* ---- Hat / D-Pad Deduplication State Machine ---- */

    /**
     * Unifies Android AXIS_HAT_X/AXIS_HAT_Y and digital KEYCODE_DPAD_UP/DOWN/LEFT/RIGHT
     * into deduplicated Linux ABS_HAT0X (-1..1) and ABS_HAT0Y (-1..1) without double
     * events, stuck directions, or unrelated analog-stick motion clobbering held keys.
     */
    public static final class HatDpadState {
        private int hatX;
        private int hatY;
        private boolean keyLeft;
        private boolean keyRight;
        private boolean keyUp;
        private boolean keyDown;
        private int emittedX;
        private int emittedY;
        private boolean lastXChanged;
        private boolean lastYChanged;

        public boolean onHatAxis(float rawHatX, float rawHatY) {
            int newHatX = quantizeHat(rawHatX);
            int newHatY = quantizeHat(rawHatY);

            /* Only clear synthetic/stale digital key latches when the physical hat axis
             * itself transitions away from a non-zero direction. Unrelated stick MotionEvents
             * reporting hat=(0, 0) while prevHat==(0, 0) MUST NOT clear held digital D-Pad keys. */
            if (hatX != 0 && newHatX != hatX) {
                if (hatX < 0) keyLeft = false;
                if (hatX > 0) keyRight = false;
            }
            if (hatY != 0 && newHatY != hatY) {
                if (hatY < 0) keyUp = false;
                if (hatY > 0) keyDown = false;
            }

            hatX = newHatX;
            hatY = newHatY;
            return recompute();
        }

        public boolean onDpadKey(int keyCode, boolean down) {
            switch (keyCode) {
                case KEYCODE_DPAD_LEFT:  keyLeft = down; break;
                case KEYCODE_DPAD_RIGHT: keyRight = down; break;
                case KEYCODE_DPAD_UP:    keyUp = down; break;
                case KEYCODE_DPAD_DOWN:  keyDown = down; break;
                default:
                    lastXChanged = false;
                    lastYChanged = false;
                    return false;
            }
            return recompute();
        }

        private boolean recompute() {
            int nextX;
            if (hatX != 0) {
                nextX = hatX;
            } else if (keyLeft != keyRight) {
                nextX = keyLeft ? -1 : 1;
            } else {
                nextX = 0;
            }

            int nextY;
            if (hatY != 0) {
                nextY = hatY;
            } else if (keyUp != keyDown) {
                nextY = keyUp ? -1 : 1;
            } else {
                nextY = 0;
            }

            lastXChanged = (nextX != emittedX);
            lastYChanged = (nextY != emittedY);
            emittedX = nextX;
            emittedY = nextY;
            return lastXChanged || lastYChanged;
        }

        public boolean isXChanged() { return lastXChanged; }
        public boolean isYChanged() { return lastYChanged; }
        public int getHatX() { return emittedX; }
        public int getHatY() { return emittedY; }

        public void reset() {
            hatX = 0;
            hatY = 0;
            keyLeft = false;
            keyRight = false;
            keyUp = false;
            keyDown = false;
            emittedX = 0;
            emittedY = 0;
            lastXChanged = false;
            lastYChanged = false;
        }
    }

    /* ---- Focus & Rumble Safety Logic ---- */

    /**
     * Maps Linux uint16 FF rumble magnitude [0, 65535] to Android VibrationEffect
     * amplitude [0, 255]. Guarantees any non-zero input maps to at least 1 (never
     * silently zero-truncated).
     */
    public static int mapRumbleAmplitude(int linuxMag) {
        if (linuxMag <= 0) {
            return 0;
        }
        if (linuxMag >= 65535) {
            return 255;
        }
        int amp = (linuxMag * 255 + 32767) / 65535;
        return amp < 1 ? 1 : amp;
    }

    /**
     * Combines strong and weak Linux FF rumble magnitudes into a single Android
     * VibrationEffect amplitude [0, 255] for single-motor fallback vibrators.
     */
    static int combineRumbleAmplitude(int strongMag, int weakMag) {
        return Math.max(mapRumbleAmplitude(strongMag), mapRumbleAmplitude(weakMag));
    }

    /**
     * Clamps a Linux FF duration (0 = infinite) to the anti-stuck-rumble watchdog
     * ceiling (RUMBLE_WATCHDOG_MS = 5000 ms).
     */
    public static int clampRumbleDurationMs(int durationMs) {
        if (durationMs <= 0 || durationMs > RUMBLE_WATCHDOG_MS) {
            return RUMBLE_WATCHDOG_MS;
        }
        return durationMs;
    }

    /**
     * Coalescing rumble throttle (8-16 ms window, default 12 ms) that ALWAYS dispatches
     * stop (0, 0) immediately without throttling and cancels any pending coalesced pulse.
     */
    public static final class RumbleThrottle {
        private final int windowMs;
        private boolean hasDispatched;
        private long lastDispatchMs;
        private boolean pending;
        private int pendingStrong;
        private int pendingWeak;
        private int pendingDurationMs;
        private int dispatchedStrong;
        private int dispatchedWeak;
        private int dispatchedDurationMs;

        public RumbleThrottle() {
            this(RUMBLE_THROTTLE_DEFAULT_MS);
        }

        public RumbleThrottle(int windowMs) {
            this.windowMs = Math.max(RUMBLE_THROTTLE_MIN_MS, Math.min(RUMBLE_THROTTLE_MAX_MS, windowMs));
        }

        int getWindowMs() {
            return windowMs;
        }

        private static int clampMag(int mag) {
            if (mag <= 0) return 0;
            return Math.min(65535, mag);
        }

        /**
         * Submits a rumble command at monotonic timestamp nowMs.
         * Returns true if the command should be dispatched immediately to Android Vibrator,
         * or false if coalesced until remainingDelayMs(nowMs) elapses.
         */
        public boolean submit(int strongMag, int weakMag, int durationMs, long nowMs) {
            int s = clampMag(strongMag);
            int w = clampMag(weakMag);
            boolean isStop = (s == 0 && w == 0);
            if (isStop) {
                pending = false;
                pendingStrong = 0;
                pendingWeak = 0;
                pendingDurationMs = 0;
                dispatchedStrong = 0;
                dispatchedWeak = 0;
                dispatchedDurationMs = 0;
                lastDispatchMs = nowMs;
                hasDispatched = true;
                return true;
            }

            int dur = clampRumbleDurationMs(durationMs);
            if (!hasDispatched || nowMs < lastDispatchMs || (nowMs - lastDispatchMs) >= windowMs) {
                pending = false;
                dispatchedStrong = s;
                dispatchedWeak = w;
                dispatchedDurationMs = dur;
                lastDispatchMs = nowMs;
                hasDispatched = true;
                return true;
            }

            pending = true;
            pendingStrong = s;
            pendingWeak = w;
            pendingDurationMs = dur;
            return false;
        }

        /**
         * Flushes a coalesced rumble command if the throttle window has elapsed.
         * Returns true iff a pending command was promoted to dispatched state.
         */
        public boolean flushDue(long nowMs) {
            if (!pending) {
                return false;
            }
            if (nowMs < lastDispatchMs || (nowMs - lastDispatchMs) >= windowMs) {
                pending = false;
                dispatchedStrong = pendingStrong;
                dispatchedWeak = pendingWeak;
                dispatchedDurationMs = pendingDurationMs;
                lastDispatchMs = nowMs;
                hasDispatched = true;
                return true;
            }
            return false;
        }

        public long remainingDelayMs(long nowMs) {
            if (!pending) {
                return 0L;
            }
            if (nowMs < lastDispatchMs) {
                return 0L;
            }
            long elapsed = nowMs - lastDispatchMs;
            return elapsed >= windowMs ? 0L : (windowMs - elapsed);
        }

        public boolean hasPending() { return pending; }
        int getDispatchedStrong() { return dispatchedStrong; }
        int getDispatchedWeak() { return dispatchedWeak; }
        public int getDispatchedDurationMs() { return dispatchedDurationMs; }
        public int getDispatchedStrongAmp() { return mapRumbleAmplitude(dispatchedStrong); }
        public int getDispatchedWeakAmp() { return mapRumbleAmplitude(dispatchedWeak); }

        public void reset() {
            hasDispatched = false;
            lastDispatchMs = 0L;
            pending = false;
            pendingStrong = 0;
            pendingWeak = 0;
            pendingDurationMs = 0;
            dispatchedStrong = 0;
            dispatchedWeak = 0;
            dispatchedDurationMs = 0;
        }
    }

    /**
     * Debounces transient window focus loss (FOCUS_LOSS_DEBOUNCE_MS = 80 ms) so
     * momentary system overlays do not interrupt gameplay, while real focus loss
     * neutralizes held buttons/axes and cancels active rumble.
     */
    public static final class FocusDebounce {
        private boolean focused;
        private boolean blurPending;
        private long blurStartedMs;

        public void onFocusGained() {
            focused = true;
            blurPending = false;
            blurStartedMs = 0L;
        }

        public boolean onFocusLost(long nowMs) {
            if (!focused || blurPending) {
                return false;
            }
            blurPending = true;
            blurStartedMs = nowMs;
            return true;
        }

        public boolean shouldNeutralize(long nowMs) {
            if (!blurPending) {
                return false;
            }
            if (nowMs < blurStartedMs || (nowMs - blurStartedMs) >= FOCUS_LOSS_DEBOUNCE_MS) {
                focused = false;
                blurPending = false;
                blurStartedMs = 0L;
                return true;
            }
            return false;
        }

        public long remainingDebounceMs(long nowMs) {
            if (!blurPending || nowMs < blurStartedMs) {
                return 0L;
            }
            long elapsed = nowMs - blurStartedMs;
            return elapsed >= FOCUS_LOSS_DEBOUNCE_MS ? 0L : (FOCUS_LOSS_DEBOUNCE_MS - elapsed);
        }

        public boolean isFocused() { return focused; }
        public boolean isBlurPending() { return blurPending; }

        public void reset() {
            focused = false;
            blurPending = false;
            blurStartedMs = 0L;
        }
    }
}
