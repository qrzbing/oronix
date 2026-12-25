package today.honkai.oronix.input;

public final class GamepadLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void checkEq(int actual, int expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(long actual, long expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(String actual, String expected, String msg) {
        boolean eq = (actual == null && expected == null)
            || (actual != null && actual.equals(expected));
        if (!eq) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testButtonMappingAndLinuxConstants() {
        /* Exact Linux <linux/input-event-codes.h> & app/jni/gp_proto.h verification:
         * BTN_A == BTN_SOUTH == 0x130 (304)
         * BTN_B == BTN_EAST  == 0x131 (305)
         * BTN_X == BTN_NORTH == 0x133 (307)
         * BTN_Y == BTN_WEST  == 0x134 (308)
         */
        checkEq(GamepadLogic.GP_BTN_SOUTH, 0x130, "GP_BTN_SOUTH == 0x130");
        checkEq(GamepadLogic.GP_BTN_EAST, 0x131, "GP_BTN_EAST == 0x131");
        checkEq(GamepadLogic.GP_BTN_NORTH, 0x133, "GP_BTN_NORTH == 0x133 (BTN_X)");
        checkEq(GamepadLogic.GP_BTN_WEST, 0x134, "GP_BTN_WEST == 0x134 (BTN_Y)");
        checkEq(GamepadLogic.GP_BTN_TL, 310, "GP_BTN_TL == 310");
        checkEq(GamepadLogic.GP_BTN_TR, 311, "GP_BTN_TR == 311");
        checkEq(GamepadLogic.GP_BTN_TL2, 312, "GP_BTN_TL2 == 312");
        checkEq(GamepadLogic.GP_BTN_TR2, 313, "GP_BTN_TR2 == 313");
        checkEq(GamepadLogic.GP_BTN_SELECT, 314, "GP_BTN_SELECT == 314");
        checkEq(GamepadLogic.GP_BTN_START, 315, "GP_BTN_START == 315");
        checkEq(GamepadLogic.GP_BTN_MODE, 316, "GP_BTN_MODE == 316");
        checkEq(GamepadLogic.GP_BTN_THUMBL, 317, "GP_BTN_THUMBL == 317");
        checkEq(GamepadLogic.GP_BTN_THUMBR, 318, "GP_BTN_THUMBR == 318");
        checkEq(GamepadLogic.GP_BTN_DPAD_UP, 544, "GP_BTN_DPAD_UP == 544");
        checkEq(GamepadLogic.GP_BTN_DPAD_DOWN, 545, "GP_BTN_DPAD_DOWN == 545");
        checkEq(GamepadLogic.GP_BTN_DPAD_LEFT, 546, "GP_BTN_DPAD_LEFT == 546");
        checkEq(GamepadLogic.GP_BTN_DPAD_RIGHT, 547, "GP_BTN_DPAD_RIGHT == 547");

        /* Android KEYCODE_BUTTON_* -> Linux GP_BTN_* */
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_A), GamepadLogic.GP_BTN_SOUTH, "BUTTON_A -> BTN_SOUTH (0x130)");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_B), GamepadLogic.GP_BTN_EAST, "BUTTON_B -> BTN_EAST (0x131)");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_X), GamepadLogic.GP_BTN_NORTH, "BUTTON_X -> BTN_NORTH (0x133)");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_Y), GamepadLogic.GP_BTN_WEST, "BUTTON_Y -> BTN_WEST (0x134)");
        check(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_X) != GamepadLogic.GP_BTN_WEST, "X must never map to BTN_WEST (0x134)");
        check(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_Y) != GamepadLogic.GP_BTN_NORTH, "Y must never map to BTN_NORTH (0x133)");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_L1), GamepadLogic.GP_BTN_TL, "L1 -> BTN_TL");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_R1), GamepadLogic.GP_BTN_TR, "R1 -> BTN_TR");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_L2), GamepadLogic.GP_BTN_TL2, "L2 -> BTN_TL2");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_R2), GamepadLogic.GP_BTN_TR2, "R2 -> BTN_TR2");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_SELECT), GamepadLogic.GP_BTN_SELECT, "SELECT -> BTN_SELECT");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_START), GamepadLogic.GP_BTN_START, "START -> BTN_START");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_MODE), GamepadLogic.GP_BTN_MODE, "MODE -> BTN_MODE");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_THUMBL), GamepadLogic.GP_BTN_THUMBL, "THUMBL -> BTN_THUMBL");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BUTTON_THUMBR), GamepadLogic.GP_BTN_THUMBR, "THUMBR -> BTN_THUMBR");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_DPAD_UP), GamepadLogic.GP_BTN_DPAD_UP, "DPAD_UP");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_DPAD_DOWN), GamepadLogic.GP_BTN_DPAD_DOWN, "DPAD_DOWN");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_DPAD_LEFT), GamepadLogic.GP_BTN_DPAD_LEFT, "DPAD_LEFT");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_DPAD_RIGHT), GamepadLogic.GP_BTN_DPAD_RIGHT, "DPAD_RIGHT");

        /* Unmapped keys */
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(0), -1, "unknown 0 -> -1");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(29), -1, "KEYCODE_A -> -1");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BACK), -1, "source-less KEYCODE_BACK -> -1");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(-1), -1, "negative keyCode -> -1");
    }

    private static void testGamepadBackAndKeyClassification() {
        int padSrc = GamepadLogic.SOURCE_GAMEPAD;
        int joySrc = GamepadLogic.SOURCE_JOYSTICK;
        int comboSrc = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_DPAD;

        /* Gamepad KEYCODE_BACK must be cleanly consumed and never exit WaylandActivity */
        check(GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BACK, padSrc), "BACK from SOURCE_GAMEPAD");
        check(GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BACK, joySrc), "BACK from SOURCE_JOYSTICK");
        check(GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BACK, comboSrc), "BACK from combined gamepad");
        check(!GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BACK, GamepadLogic.SOURCE_KEYBOARD), "keyboard BACK not gamepad");
        check(!GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BACK, GamepadLogic.SOURCE_UNKNOWN), "system BACK not gamepad");
        check(!GamepadLogic.isGamepadBack(GamepadLogic.KEYCODE_BUTTON_B, padSrc), "BUTTON_B is not KEYCODE_BACK");

        /* Non-fallback gamepad BACK -> BTN_SELECT & consumed */
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BACK, padSrc), GamepadLogic.GP_BTN_SELECT, "gamepad BACK -> BTN_SELECT");
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BACK, joySrc, false), GamepadLogic.GP_BTN_SELECT, "joystick BACK -> BTN_SELECT");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_BACK, padSrc, false), GamepadLogic.KEY_ACTION_BUTTON, "native gamepad BACK action");
        check(GamepadLogic.shouldConsumeGamepadKey(GamepadLogic.KEYCODE_BACK, padSrc, false), "native gamepad BACK consumed");

        /* Android fallback BACK (from BUTTON_B) -> consumed without duplicate button */
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BACK, padSrc, true), -1, "fallback BACK emits no button");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_BACK, padSrc, true), GamepadLogic.KEY_ACTION_CONSUME_ONLY, "fallback BACK consume-only");
        check(GamepadLogic.shouldConsumeGamepadKey(GamepadLogic.KEYCODE_BACK, padSrc, true), "fallback BACK still consumed");

        /* Non-gamepad BACK must NOT be consumed */
        checkEq(GamepadLogic.mapAndroidKeyToLinuxBtn(GamepadLogic.KEYCODE_BACK, GamepadLogic.SOURCE_KEYBOARD), -1, "keyboard BACK unmapped");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_BACK, GamepadLogic.SOURCE_KEYBOARD, false), GamepadLogic.KEY_ACTION_IGNORE, "keyboard BACK ignored");
        check(!GamepadLogic.shouldConsumeGamepadKey(GamepadLogic.KEYCODE_BACK, GamepadLogic.SOURCE_KEYBOARD, false), "keyboard BACK not consumed");

        /* DPAD & BUTTON_B classification */
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_BUTTON_B, padSrc, false), GamepadLogic.KEY_ACTION_BUTTON, "BUTTON_B -> BUTTON");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_DPAD_UP, padSrc, false), GamepadLogic.KEY_ACTION_DPAD, "gamepad DPAD_UP -> DPAD");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_DPAD_UP, GamepadLogic.SOURCE_KEYBOARD, false), GamepadLogic.KEY_ACTION_IGNORE, "keyboard arrow ignored");
        checkEq(GamepadLogic.classifyGamepadKey(GamepadLogic.KEYCODE_DPAD_CENTER, padSrc, false), GamepadLogic.KEY_ACTION_CONSUME_ONLY, "gamepad DPAD_CENTER consume-only");
        checkEq(GamepadLogic.classifyGamepadKey(29, comboSrc, false), GamepadLogic.KEY_ACTION_IGNORE, "keyboard letter on combo device ignored");
    }

    private static void testDeviceSourceClassification() {
        int xbox = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD;
        int dualSense = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_TOUCHPAD;
        int digitalPad = GamepadLogic.SOURCE_GAMEPAD;
        int flightStick = GamepadLogic.SOURCE_JOYSTICK;

        check(GamepadLogic.isGamepadDevice(xbox, false, true), "Xbox gamepad accepted");
        check(GamepadLogic.isGamepadDevice(dualSense, false, true), "DualSense with touchpad accepted");
        check(GamepadLogic.isGamepadDevice(digitalPad, false, true), "digital-only gamepad accepted");
        check(GamepadLogic.isGamepadDevice(flightStick, false, true), "joystick with axes accepted");

        /* Virtual devices rejected */
        check(!GamepadLogic.isGamepadDevice(xbox, true, true), "virtual gamepad rejected");
        check(!GamepadLogic.isGamepadDevice(digitalPad, true, true), "virtual digital pad rejected");

        /* Non-gamepad input devices rejected */
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_KEYBOARD, false, true), "pure keyboard rejected (no bit0 false positive)");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_DPAD, false, true), "pure DPAD/remote rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_MOUSE, false, true), "mouse rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_TOUCHSCREEN, false, true), "touchscreen rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_STYLUS, false, true), "stylus rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_TOUCHPAD, false, true), "standalone touchpad rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_SENSOR, false, true), "sensor rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_ROTARY_ENCODER, false, true), "rotary encoder rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_HDMI, false, true), "HDMI CEC rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_UNKNOWN, false, true), "unknown source rejected");

        /* Volume/power/accelerometer nodes without gamepad keys or axes rejected */
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_KEYBOARD, false, false), "volume/power node rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_JOYSTICK, false, false), "sensor claiming joystick without gamepad keys/axes rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_GAMEPAD, false, false), "empty gamepad node rejected");

        /* Capability-aware classification: BLE HOGP keyboards with Consumer Control
         * (ABS_VOLUME -> SOURCE_JOYSTICK/GENERIC_1 and BTN_MISC -> KEYCODE_BUTTON_1)
         * MUST NOT be misidentified as gamepads (which would hijack DPAD arrow keys). */
        int btKbdWithVolumeKnob = GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD
            | GamepadLogic.SOURCE_MOUSE | GamepadLogic.SOURCE_JOYSTICK;
        check(!GamepadLogic.isGamepadDevice(btKbdWithVolumeKnob, false, false, true, false, false, true),
            "BT keyboard with ABS_VOLUME (JOYSTICK) + BTN_MISC (BUTTON_1) rejected");
        check(!GamepadLogic.isGamepadDevice(btKbdWithVolumeKnob, false, false, true, true, true, true),
            "full alphabetic keyboard with JOYSTICK but no SOURCE_GAMEPAD rejected");
        check(!GamepadLogic.isGamepadDevice(btKbdWithVolumeKnob, false, true, false, false, false, true),
            "full alphabetic keyboard with JOYSTICK (no SOURCE_GAMEPAD) rejected even with stray button");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_JOYSTICK,
            false, false, true, false, false, false),
            "non-alpha keypad/media remote with ABS_VOLUME + BTN_MISC (no stick) rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_JOYSTICK, false, false, false, true, false, false),
            "accelerometer/sensor with X/Y axes only (no buttons, no hat) rejected");
        check(!GamepadLogic.isGamepadDevice(GamepadLogic.SOURCE_GAMEPAD, false, false, true, false, false, false),
            "empty SOURCE_GAMEPAD with only BTN_MISC (no standard buttons, no stick, no hat) rejected");

        /* Real controllers & joysticks remain accepted */
        check(GamepadLogic.isGamepadDevice(xbox, false, true, false, true, true, false),
            "Xbox controller accepted");
        check(GamepadLogic.isGamepadDevice(xbox, false, true, false, true, true, true),
            "real SOURCE_GAMEPAD controller with fake alpha keyboard flag still accepted");
        check(GamepadLogic.isGamepadDevice(dualSense, false, true, false, true, true, false),
            "DualSense accepted");
        check(GamepadLogic.isGamepadDevice(digitalPad, false, true, false, false, false, false),
            "digital-only gamepad accepted");
        check(GamepadLogic.isGamepadDevice(flightStick, false, false, true, true, false, false),
            "DirectInput flight stick (JOYSTICK + stick + BUTTON_1..4) accepted");
        check(GamepadLogic.isGamepadDevice(flightStick, false, false, false, true, true, false),
            "analog joystick with stick + hat accepted");
        check(GamepadLogic.isGamepadDevice(flightStick, false, true, false, false, false, false),
            "DirectInput gamepad (JOYSTICK + standard BUTTON_A..MODE, non-alpha) accepted");
        check(!GamepadLogic.isGamepadDevice(xbox, true, true, false, true, true, false),
            "virtual Xbox controller rejected");

        /* Touchscreen source bitmask exactness (never collides with DualSense TOUCHPAD or MOUSE) */
        check(GamepadLogic.isTouchscreenSource(GamepadLogic.SOURCE_TOUCHSCREEN), "SOURCE_TOUCHSCREEN matched");
        check(GamepadLogic.isTouchscreenSource(GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_TOUCHSCREEN),
            "GAMEPAD|TOUCHSCREEN matched as touchscreen");
        check(!GamepadLogic.isTouchscreenSource(GamepadLogic.SOURCE_TOUCHPAD),
            "SOURCE_TOUCHPAD (0x100008) must NOT match SOURCE_TOUCHSCREEN (0x1002)");
        check(!GamepadLogic.isTouchscreenSource(dualSense),
            "DualSense with SOURCE_TOUCHPAD must NOT match SOURCE_TOUCHSCREEN");
        check(!GamepadLogic.isTouchscreenSource(dualSense | GamepadLogic.SOURCE_MOUSE),
            "DualSense with SOURCE_TOUCHPAD|SOURCE_MOUSE must NOT match SOURCE_TOUCHSCREEN");
        check(!GamepadLogic.isTouchscreenSource(GamepadLogic.SOURCE_STYLUS),
            "SOURCE_STYLUS must NOT match SOURCE_TOUCHSCREEN");

        /* SOURCE_TOUCHSCREEN omni-injectors rejected across all overloads */
        int gamepadPlusTouchscreen = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_TOUCHSCREEN;
        int omniSources = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK
            | GamepadLogic.SOURCE_TOUCHSCREEN | GamepadLogic.SOURCE_KEYBOARD;
        check(!GamepadLogic.isGamepadDevice(gamepadPlusTouchscreen, false, true),
            "3-arg: GAMEPAD|TOUCHSCREEN rejected");
        check(!GamepadLogic.hasRealGamepadCapabilities(gamepadPlusTouchscreen, true, false, true, true, false),
            "capabilities: GAMEPAD|TOUCHSCREEN rejected");
        check(!GamepadLogic.isGamepadDevice(gamepadPlusTouchscreen, false, true, false, true, true, false),
            "7-arg: GAMEPAD|TOUCHSCREEN rejected");
        check(!GamepadLogic.isGamepadDevice(omniSources, false, true, true, true, true, true),
            "7-arg: omni GAMEPAD|JOYSTICK|TOUCHSCREEN|KEYBOARD rejected");
        check(!GamepadLogic.isGamepadDevice("vendor-touch-injector", gamepadPlusTouchscreen,
            false, false, 0, 0, true, false, true, true, false),
            "internal GAMEPAD|TOUCHSCREEN injector rejected");
        checkEq(GamepadLogic.gamepadRejectReason("vendor-touch-injector", gamepadPlusTouchscreen,
            false, false, 0, 0, true, false, true, true, false), "touchscreen_source",
            "GAMEPAD|TOUCHSCREEN rejection reason");
        check(!GamepadLogic.isGamepadDevice("ext-touch-injector", gamepadPlusTouchscreen,
            false, true, 0x1234, 0x5678, true, false, true, true, false),
            "even external GAMEPAD|TOUCHSCREEN injector rejected");
        check(!GamepadLogic.isGamepadDevice("touch-joystick",
            GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_TOUCHSCREEN,
            false, false, 0, 0, true, false, true, true, false),
            "JOYSTICK|TOUCHSCREEN rejected");
    }

    private static void testOemUinputAndOmniInjectorFiltering() {
        int padAndJoy = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_DPAD;
        int padAndKbd = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD;
        int omniPad = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK
            | GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHSCREEN;
        int dualSense = GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_TOUCHPAD;

        /* 1. OEM kernel /dev/uinput virtual injectors (regardless of BUS_USB/isExternal or placeholder VID/PID) */
        String[] oemUinputNames = {
            "uinput-xiaomi",
            "UINPUT-XIAOMI",
            "  uinput-xiaomi  ",
            "uinput-goodix",
            "uinput-fpc",
            "uinput-fpc_irq",
            "uinput-silead",
            "uinput-focal",
            "uinput-elan",
            "uinput-synaptics",
            "uinput-novatek",
            "uinput-himax",
            "uinput_xiaomi",
            "uinput goodix",
            "uinput",
        };
        for (String name : oemUinputNames) {
            check(GamepadLogic.isOemUinputVirtualDevice(name),
                "OEM uinput guard matches '" + name + "'");
            check(!GamepadLogic.isGamepadDevice(name, padAndJoy, false, false, 0, 0,
                true, false, true, true, false),
                "OEM uinput '" + name + "' (internal 0:0) rejected even with full gamepad capabilities");
            checkEq(GamepadLogic.gamepadRejectReason(name, padAndJoy, false, false, 0, 0,
                true, false, true, true, false), "oem_uinput",
                "OEM uinput '" + name + "' reports oem_uinput reason");
        }

        /* Exact reproduction of Xiaomi Pad 7S Pro diagnostics report (OX-CD3EA7), including
         * OEM HAL variants that set non-zero placeholder VID/PID and/or BUS_USB (isExternal=true)
         * and advertise BTN_C without SOURCE_TOUCHSCREEN or KEYBOARD_TYPE_ALPHABETIC. */
        check(!GamepadLogic.isGamepadDevice("uinput-xiaomi", padAndKbd, false, false, 0, 0,
            true, false, false, false, false),
            "Xiaomi Pad 7S Pro uinput-xiaomi (internal 0:0, GAMEPAD|KEYBOARD) rejected");
        check(!GamepadLogic.isGamepadDevice("uinput-xiaomi", GamepadLogic.SOURCE_GAMEPAD,
            false, true, 0x2717, 0x0001, true, false, false, false, false),
            "uinput-xiaomi with isExternal=true and non-zero VID=0x2717/PID=0x0001 rejected");
        checkEq(GamepadLogic.gamepadRejectReason("uinput-xiaomi", GamepadLogic.SOURCE_GAMEPAD,
            false, true, 0x2717, 0x0001, true, false, false, false, false), "oem_uinput",
            "uinput-xiaomi (external, non-zero VID/PID) rejection reason");
        check(!GamepadLogic.isGamepadDevice("uinput-goodix", GamepadLogic.SOURCE_GAMEPAD,
            false, false, 0x0001, 0x0001, true, false, false, false, false),
            "uinput-goodix with placeholder VID=1/PID=1 rejected");
        check(!GamepadLogic.isGamepadDevice("uinput-fpc", padAndJoy,
            false, true, 0x1234, 0x5678, true, false, true, true, false),
            "uinput-fpc with BUS_USB isExternal=true and VID/PID rejected");
        check(!GamepadLogic.isGamepadDevice("uinput-xiaomi", omniPad, false, false, 0, 0,
            true, true, true, true, true),
            "Xiaomi Pad 7S Pro uinput-xiaomi (omni sources) rejected");

        /* Non-uinput names never match OEM uinput guard */
        check(!GamepadLogic.isOemUinputVirtualDevice(null),
            "null name not flagged as OEM uinput");
        check(!GamepadLogic.isOemUinputVirtualDevice(""),
            "empty name not flagged as OEM uinput");
        check(!GamepadLogic.isOemUinputVirtualDevice("my-uinput-pad"),
            "non-prefix uinput substring not flagged as OEM uinput");
        check(!GamepadLogic.isOemUinputVirtualDevice("Xiaomi Gamepad"),
            "Xiaomi Gamepad not flagged as OEM uinput");
        check(!GamepadLogic.isOemUinputVirtualDevice("MI Gamepad"),
            "MI Gamepad not flagged as OEM uinput");

        /* 2. Internal zero-VID/PID full alphabetic keyboard advertising SOURCE_GAMEPAD (omni-injector) */
        check(!GamepadLogic.isGamepadDevice("oplus-virtual-input", padAndKbd, false, false, 0, 0,
            true, false, true, true, true),
            "internal zero-VID/PID omni-keyboard+gamepad rejected");
        checkEq(GamepadLogic.gamepadRejectReason("oplus-virtual-input", padAndKbd, false, false, 0, 0,
            true, false, true, true, true), "internal_alpha_keyboard",
            "internal omni-keyboard+gamepad rejection reason");
        check(!GamepadLogic.isGamepadDevice("vivo-input-inject",
            GamepadLogic.SOURCE_JOYSTICK | GamepadLogic.SOURCE_KEYBOARD,
            false, false, 0, 0, true, false, true, true, true),
            "internal zero-VID/PID omni-keyboard+joystick rejected");

        /* 3. ZERO-FALSE-POSITIVE INVARIANTS: Built-in physical Android handheld controllers
         *    (!isExternal, VID=0, PID=0 over GPIO/I2C/SoC, NOT uinput-*, NOT touchscreen, NOT alpha kbd) */
        String[] handheldNames = {
            "odin-gamepad",
            "retroid-pocket",
            "gpio-keys",
            "sunxi-gamepad",
            "ayaneo_gamepad",
            "Odin Controller",
            "Retroid Pocket Controller",
            null,
            "",
        };
        for (String name : handheldNames) {
            check(!GamepadLogic.isOemUinputVirtualDevice(name),
                "handheld '" + name + "' not flagged as OEM uinput");
            check(GamepadLogic.isGamepadDevice(name, padAndJoy, false, false, 0, 0,
                true, false, true, true, false),
                "built-in handheld '" + name + "' (!isExternal, VID=0, PID=0) MUST be accepted");
            checkEq(GamepadLogic.gamepadRejectReason(name, padAndJoy, false, false, 0, 0,
                true, false, true, true, false), null,
                "built-in handheld '" + name + "' reject reason is null");
        }
        /* Digital-only GPIO built-in gamepad (!isExternal, VID=0, PID=0) */
        check(GamepadLogic.isGamepadDevice("gpio-keys", GamepadLogic.SOURCE_GAMEPAD,
            false, false, 0, 0, true, false, false, false, false),
            "built-in digital-only gpio-keys gamepad accepted");
        /* Internal handheld with real USB/HID VID/PID even if fake alpha-keyboard flag set */
        check(GamepadLogic.isGamepadDevice("AYN Odin2 Gamepad", padAndKbd,
            false, false, 0x045e, 0x028e, true, false, true, true, true),
            "internal handheld with real VID/PID and fake alpha-kbd flag accepted");

        /* 4. ZERO-FALSE-POSITIVE INVARIANTS: Real Xiaomi Bluetooth/USB gamepads */
        check(GamepadLogic.isGamepadDevice("Xiaomi Gamepad", padAndJoy,
            false, true, 0x2717, 0x3144, true, false, true, true, false),
            "real Xiaomi Gamepad (BT/USB, VID 0x2717) accepted");
        check(GamepadLogic.isGamepadDevice("MI Gamepad", padAndJoy,
            false, true, 0x2717, 0x3144, true, false, true, true, false),
            "real MI Gamepad (BT/USB, VID 0x2717) accepted");

        /* 5. ZERO-FALSE-POSITIVE INVARIANTS: Real non-rumble gamepads (digital / retro / BT) */
        check(GamepadLogic.isGamepadDevice("8BitDo Zero 2", GamepadLogic.SOURCE_GAMEPAD | GamepadLogic.SOURCE_DPAD,
            false, true, 0x2dc8, 0x9018, true, false, false, false, false),
            "external non-rumble digital retro gamepad accepted");
        check(GamepadLogic.isGamepadDevice("Generic USB Gamepad", GamepadLogic.SOURCE_GAMEPAD,
            false, true, 0x0079, 0x0011, true, false, false, false, false),
            "external non-rumble USB gamepad accepted");

        /* 6. ZERO-FALSE-POSITIVE INVARIANTS: DualSense / DualShock 4 with SOURCE_TOUCHPAD */
        check(GamepadLogic.isGamepadDevice("Wireless Controller", dualSense,
            false, true, 0x054c, 0x0ce6, true, false, true, true, false),
            "DualSense with SOURCE_TOUCHPAD (0x100008) accepted");
        check(GamepadLogic.isGamepadDevice("DualSense Wireless Controller",
            dualSense | GamepadLogic.SOURCE_MOUSE,
            false, true, 0x054c, 0x0ce6, true, false, true, true, false),
            "DualSense with SOURCE_TOUCHPAD|SOURCE_MOUSE accepted");

        /* 7. External USB/BT gamepad-keyboard combos remain accepted when SOURCE_GAMEPAD is set,
         *    while BLE HOGP keyboards with SOURCE_JOYSTICK only remain rejected */
        check(GamepadLogic.isGamepadDevice("Flydigi Vader 4 Pro", padAndKbd,
            false, true, 0x045e, 0x028e, true, false, true, true, true),
            "external USB/BT gamepad+keyboard combo with real VID/PID accepted");
        check(GamepadLogic.isGamepadDevice("Mini BT Gamepad Keyboard", padAndKbd,
            false, true, 0, 0, true, false, false, false, true),
            "external gamepad+keyboard combo (isExternal=true) accepted");
        check(!GamepadLogic.isGamepadDevice("Keychron K3",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD | GamepadLogic.SOURCE_JOYSTICK,
            false, true, 0x05ac, 0x024f, false, true, false, false, true),
            "external BLE HOGP keyboard with SOURCE_JOYSTICK (no SOURCE_GAMEPAD) still rejected");
        checkEq(GamepadLogic.gamepadRejectReason("Keychron K3",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD | GamepadLogic.SOURCE_JOYSTICK,
            false, true, 0x05ac, 0x024f, false, true, false, false, true), "joystick_alpha_keyboard",
            "external BLE HOGP keyboard rejection reason");
        check(GamepadLogic.isGamepadDevice("Logitech Extreme 3D", GamepadLogic.SOURCE_JOYSTICK,
            false, true, 0x046d, 0xc215, false, true, true, false, false),
            "external DirectInput flight stick accepted");
        check(!GamepadLogic.isGamepadDevice("Virtual", padAndJoy,
            true, false, 0, 0, true, false, true, true, false),
            "Android virtual device still rejected");

        /* 8. HardwareKeyboardObserver helper: exclude non-physical OEM uinput / touchscreen /
         *    internal zero-VID/PID omni-injectors while preserving all real physical keyboards */
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("uinput-xiaomi",
            GamepadLogic.SOURCE_KEYBOARD, false, 0, 0),
            "hwKbd filter: internal uinput-xiaomi excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("uinput-xiaomi",
            GamepadLogic.SOURCE_KEYBOARD, true, 0x2717, 0x0001),
            "hwKbd filter: external non-zero VID/PID uinput-xiaomi excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("uinput-goodix",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_GAMEPAD, false, 1, 1),
            "hwKbd filter: uinput-goodix excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("vendor-touch-kbd",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHSCREEN, false, 0, 0),
            "hwKbd filter: touchscreen omni-injector excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("ext-touch-kbd",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHSCREEN, true, 0x1234, 0x5678),
            "hwKbd filter: external touchscreen omni-injector excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("oplus-virtual-input",
            padAndKbd, false, 0, 0),
            "hwKbd filter: internal zero-VID/PID gamepad+keyboard omni-injector excluded");
        check(GamepadLogic.isNonPhysicalVirtualInputDevice("vivo-input-inject",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_JOYSTICK, false, 0, 0),
            "hwKbd filter: internal zero-VID/PID joystick+keyboard omni-injector excluded");

        /* Real physical keyboards MUST NOT be excluded */
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("HHKB Professional",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD, true, 0x04fe, 0x0021),
            "hwKbd filter: external USB keyboard preserved");
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("Alice's Keychron K3",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_DPAD | GamepadLogic.SOURCE_JOYSTICK,
            true, 0x05ac, 0x024f),
            "hwKbd filter: external BLE HOGP keyboard with ABS_VOLUME (SOURCE_JOYSTICK) preserved");
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("Logitech K400 Plus",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHPAD | GamepadLogic.SOURCE_MOUSE,
            true, 0x046d, 0x404d),
            "hwKbd filter: external keyboard with SOURCE_TOUCHPAD|SOURCE_MOUSE preserved");
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("Xiaomi Keyboard",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHPAD, false, 0, 0),
            "hwKbd filter: internal zero-VID/PID tablet pogo keyboard with touchpad preserved");
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("Xiaomi Keyboard",
            GamepadLogic.SOURCE_KEYBOARD | GamepadLogic.SOURCE_TOUCHPAD, true, 0x2717, 0x5011),
            "hwKbd filter: external tablet pogo keyboard preserved");
        check(!GamepadLogic.isNonPhysicalVirtualInputDevice("stmpe-keypad",
            GamepadLogic.SOURCE_KEYBOARD, false, 0, 0),
            "hwKbd filter: built-in QWERTY phone keyboard (!isExternal, 0:0) preserved");

        /* 9. Diagnostics logcat privacy: never log personal BT keyboard/accessory aliases */
        check(GamepadLogic.shouldLogRejectedDeviceName("oem_uinput", false),
            "log name allowed for internal oem_uinput");
        check(GamepadLogic.shouldLogRejectedDeviceName("oem_uinput", true),
            "log name allowed for BUS_USB oem_uinput");
        check(GamepadLogic.shouldLogRejectedDeviceName("internal_alpha_keyboard", false),
            "log name allowed for internal_alpha_keyboard");
        check(GamepadLogic.shouldLogRejectedDeviceName("touchscreen_source", false),
            "log name allowed for internal touchscreen_source");
        check(!GamepadLogic.shouldLogRejectedDeviceName("touchscreen_source", true),
            "log name suppressed for external touchscreen_source");
        check(!GamepadLogic.shouldLogRejectedDeviceName("joystick_alpha_keyboard", true),
            "log name suppressed for external BT keyboard (joystick_alpha_keyboard)");
        check(!GamepadLogic.shouldLogRejectedDeviceName("joystick_alpha_keyboard", false),
            "log name suppressed for joystick_alpha_keyboard");
        check(!GamepadLogic.shouldLogRejectedDeviceName("missing_capabilities", true),
            "log name suppressed for external missing_capabilities accessory");
        check(!GamepadLogic.shouldLogRejectedDeviceName("missing_capabilities", false),
            "log name suppressed for missing_capabilities");
        check(!GamepadLogic.shouldLogRejectedDeviceName(null, false),
            "log name suppressed for null reason");
    }

    private static void testStickAndTriggerNormalization() {
        /* Stick normalization */
        checkEq(GamepadLogic.normalizeStick(0.0f), 0, "stick 0.0");
        checkEq(GamepadLogic.normalizeStick(-0.0f), 0, "stick -0.0");
        checkEq(GamepadLogic.normalizeStick(1.0f), 32767, "stick +1.0");
        checkEq(GamepadLogic.normalizeStick(-1.0f), -32768, "stick -1.0");
        checkEq(GamepadLogic.normalizeStick(0.5f), 16384, "stick +0.5");
        checkEq(GamepadLogic.normalizeStick(-0.5f), -16384, "stick -0.5");
        checkEq(GamepadLogic.normalizeStick(1.5f), 32767, "stick clamp > +1.0");
        checkEq(GamepadLogic.normalizeStick(-2.5f), -32768, "stick clamp < -1.0");
        checkEq(GamepadLogic.normalizeStick(Float.NaN), 0, "stick NaN -> 0");
        checkEq(GamepadLogic.normalizeStick(Float.POSITIVE_INFINITY), 32767, "stick +Inf -> 32767");
        checkEq(GamepadLogic.normalizeStick(Float.NEGATIVE_INFINITY), -32768, "stick -Inf -> -32768");

        /* Flat deadzone conversion */
        checkEq(GamepadLogic.normalizeFlat(0.0f), 0, "flat 0.0");
        checkEq(GamepadLogic.normalizeFlat(-0.1f), 0, "flat negative -> 0");
        checkEq(GamepadLogic.normalizeFlat(Float.NaN), 0, "flat NaN -> 0");
        checkEq(GamepadLogic.normalizeFlat(0.1f), 3277, "flat 0.1");
        checkEq(GamepadLogic.normalizeFlat(1.0f), 32767, "flat 1.0");
        checkEq(GamepadLogic.normalizeFlat(2.0f), 32767, "flat > 1.0 clamped");

        /* Trigger normalization [0.0, 1.0] */
        checkEq(GamepadLogic.normalizeTrigger(0.0f), 0, "trigger 0.0");
        checkEq(GamepadLogic.normalizeTrigger(0.5f), 512, "trigger 0.5");
        checkEq(GamepadLogic.normalizeTrigger(1.0f), 1023, "trigger 1.0");
        checkEq(GamepadLogic.normalizeTrigger(-0.2f), 0, "trigger < 0 clamped");
        checkEq(GamepadLogic.normalizeTrigger(1.5f), 1023, "trigger > 1 clamped");
        checkEq(GamepadLogic.normalizeTrigger(Float.NaN), 0, "trigger NaN -> 0");
        checkEq(GamepadLogic.normalizeTrigger(Float.POSITIVE_INFINITY), 1023, "trigger +Inf -> 1023");
        checkEq(GamepadLogic.normalizeTrigger(Float.NEGATIVE_INFINITY), 0, "trigger -Inf -> 0");

        /* Trigger normalization [-1.0, 1.0] via MotionRange min/max */
        checkEq(GamepadLogic.normalizeTrigger(-1.0f, -1.0f, 1.0f), 0, "signed trigger -1.0 -> 0");
        checkEq(GamepadLogic.normalizeTrigger(0.0f, -1.0f, 1.0f), 512, "signed trigger 0.0 -> 512");
        checkEq(GamepadLogic.normalizeTrigger(1.0f, -1.0f, 1.0f), 1023, "signed trigger +1.0 -> 1023");
        checkEq(GamepadLogic.normalizeTrigger(-2.0f, -1.0f, 1.0f), 0, "signed trigger clamp low");
        checkEq(GamepadLogic.normalizeTrigger(2.0f, -1.0f, 1.0f), 1023, "signed trigger clamp high");
        checkEq(GamepadLogic.normalizeTrigger(Float.NaN, -1.0f, 1.0f), 0, "signed trigger NaN -> 0");

        /* Degenerate range falls back safely to [0.0, 1.0] */
        checkEq(GamepadLogic.normalizeTrigger(0.5f, 1.0f, 1.0f), 512, "degenerate min==max fallback");
        checkEq(GamepadLogic.normalizeTrigger(0.5f, 2.0f, -1.0f), 512, "inverted min>max fallback");
        checkEq(GamepadLogic.normalizeTrigger(0.5f, Float.NaN, 1.0f), 512, "NaN min fallback");

        /* Primary / alternate trigger axis selection (LTRIGGER + BRAKE) */
        checkEq(GamepadLogic.selectTriggerValue(0.0f, true, 0f, 1f, 0.75f, true, 0f, 1f), 767, "select max of LTRIGGER and BRAKE");
        checkEq(GamepadLogic.selectTriggerValue(0.8f, true, 0f, 1f, 0.0f, false, 0f, 1f), 818, "primary only");
        checkEq(GamepadLogic.selectTriggerValue(0.0f, false, 0f, 1f, 0.0f, true, -1f, 1f), 512, "alt signed only");
        checkEq(GamepadLogic.selectTriggerValue(0.9f, false, 0f, 1f, 0.9f, false, 0f, 1f), 0, "neither present -> 0");
    }

    private static void testTriggerDeduplication() {
        /* Case 1: DualSense/Xbox controller reporting BOTH analog trigger & digital L2 */
        GamepadLogic.TriggerDedupState trig = new GamepadLogic.TriggerDedupState();
        check(!trig.onAnalog(0), "initial analog 0 produces no change");
        check(trig.hasAnalogSource(), "analog source latched");
        check(trig.onAnalog(40), "slight pull emits abs");
        check(trig.isAbsChanged() && !trig.isBtnChanged(), "slight pull changes abs only");
        checkEq(trig.getAbsValue(), 40, "abs=40");
        checkEq(trig.getBtnValue(), 0, "btn still 0");

        /* Hardware fires digital L2 down while analog is at 40: MUST NOT clobber abs to 1023! */
        check(trig.onDigital(true), "digital down transitions btn 0->1");
        check(!trig.isAbsChanged() && trig.isBtnChanged(), "digital down leaves abs untouched");
        checkEq(trig.getAbsValue(), 40, "abs preserved at 40");
        checkEq(trig.getBtnValue(), 1, "btn=1");

        /* Key repeat digital L2 down: deduplicated! */
        check(!trig.onDigital(true), "digital repeat suppressed");

        /* Analog increases past 512: btn ALREADY 1, no duplicate BTN_TL2=1 */
        check(trig.onAnalog(700), "analog 700 changes abs");
        check(trig.isAbsChanged() && !trig.isBtnChanged(), "no duplicate btn on crossing threshold");
        checkEq(trig.getAbsValue(), 700, "abs=700");
        checkEq(trig.getBtnValue(), 1, "btn remains 1");

        /* Release digital + analog back to 0 */
        check(trig.onDigital(false), "digital up transitions btn 1->0");
        checkEq(trig.getAbsValue(), 700, "digital up doesn't clobber analog");
        checkEq(trig.getBtnValue(), 0, "btn=0");
        check(trig.onAnalog(0), "analog returns to 0");
        checkEq(trig.getAbsValue(), 0, "abs=0");
        checkEq(trig.getBtnValue(), 0, "btn=0");

        /* Case 2: Digital-only controller (Switch Pro) */
        trig.reset();
        check(!trig.hasAnalogSource(), "reset clears analog flag");
        check(trig.onDigital(true), "digital-only press");
        check(trig.isAbsChanged() && trig.isBtnChanged(), "synthesizes both abs=1023 and btn=1");
        checkEq(trig.getAbsValue(), 1023, "digital-only abs=1023");
        checkEq(trig.getBtnValue(), 1, "digital-only btn=1");
        check(!trig.onDigital(true), "digital-only repeat suppressed");
        check(trig.onDigital(false), "digital-only release");
        checkEq(trig.getAbsValue(), 0, "digital-only abs=0");
        checkEq(trig.getBtnValue(), 0, "digital-only btn=0");

        /* Case 3: Analog-only controller with hysteresis */
        trig.reset();
        check(trig.onAnalog(511), "just below press threshold");
        checkEq(trig.getBtnValue(), 0, "btn still 0 at 511");
        check(trig.onAnalog(512), "hits press threshold");
        checkEq(trig.getBtnValue(), 1, "btn=1 at 512");
        check(trig.onAnalog(300), "hysteresis band keeps btn=1");
        checkEq(trig.getBtnValue(), 1, "btn stays 1 at 300");
        check(trig.onAnalog(256), "hits release threshold");
        checkEq(trig.getBtnValue(), 0, "btn=0 at 256");
    }

    private static void testHatDpadDeduplication() {
        GamepadLogic.HatDpadState dpad = new GamepadLogic.HatDpadState();

        /* Scenario 1: Dual-reporting pad (AXIS_HAT first, then synthetic DPAD key) */
        check(dpad.onHatAxis(-1.0f, 0.0f), "hat left emits");
        check(dpad.isXChanged() && !dpad.isYChanged(), "only X changed");
        checkEq(dpad.getHatX(), -1, "hatX=-1");
        checkEq(dpad.getHatY(), 0, "hatY=0");

        check(!dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_LEFT, true), "duplicate DPAD_LEFT down suppressed");
        checkEq(dpad.getHatX(), -1, "still -1");

        check(dpad.onHatAxis(0.0f, 0.0f), "hat center emits release and clears synthetic key latch");
        check(dpad.isXChanged() && !dpad.isYChanged(), "X released");
        checkEq(dpad.getHatX(), 0, "hatX=0");

        check(!dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_LEFT, false), "trailing DPAD_LEFT up suppressed");

        /* Scenario 2: Lost DPAD key-up on dual-reporting pad MUST NOT stick */
        check(dpad.onHatAxis(0.0f, 1.0f), "hat down");
        check(!dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_DOWN, true), "duplicate DPAD_DOWN suppressed");
        /* Simulate lost KEYCODE_DPAD_DOWN up; only hat returns to 0 */
        check(dpad.onHatAxis(0.0f, 0.0f), "hat return to 0 releases even without key-up");
        checkEq(dpad.getHatY(), 0, "not stuck down");

        /* Scenario 3: Digital-only pad while analog stick sends hat=(0, 0) every frame */
        dpad.reset();
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_RIGHT, true), "digital right down");
        checkEq(dpad.getHatX(), 1, "hatX=+1");
        check(!dpad.onHatAxis(0.0f, 0.0f), "unrelated stick MotionEvent with hat=0 MUST NOT cancel digital D-Pad");
        checkEq(dpad.getHatX(), 1, "digital right still held");
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_RIGHT, false), "digital right up");
        checkEq(dpad.getHatX(), 0, "hatX=0");

        /* Scenario 4: Opposing digital keys (Left + Right simultaneously) */
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_LEFT, true), "left down -> -1");
        checkEq(dpad.getHatX(), -1, "left=-1");
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_RIGHT, true), "left+right -> 0");
        checkEq(dpad.getHatX(), 0, "opposing resolves to 0");
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_LEFT, false), "release left while right held -> +1");
        checkEq(dpad.getHatX(), 1, "right=+1 restored");
        check(dpad.onDpadKey(GamepadLogic.KEYCODE_DPAD_RIGHT, false), "release right -> 0");
        checkEq(dpad.getHatX(), 0, "back to 0");

        /* Scenario 5: Diagonal + direct flip -1 -> +1 */
        check(dpad.onHatAxis(-1.0f, -1.0f), "diagonal up-left");
        check(dpad.isXChanged() && dpad.isYChanged(), "both axes changed");
        checkEq(dpad.getHatX(), -1, "diag X=-1");
        checkEq(dpad.getHatY(), -1, "diag Y=-1");
        check(dpad.onHatAxis(1.0f, -1.0f), "flip X directly -1 -> +1");
        check(dpad.isXChanged() && !dpad.isYChanged(), "only X changed on flip");
        checkEq(dpad.getHatX(), 1, "flipped X=+1");
        checkEq(dpad.getHatY(), -1, "Y stays -1");

        /* NaN / deadzone quantization safety */
        checkEq(GamepadLogic.quantizeHat(Float.NaN), 0, "NaN hat -> 0");
        checkEq(GamepadLogic.quantizeHat(0.49f), 0, "0.49 -> 0");
        checkEq(GamepadLogic.quantizeHat(-0.49f), 0, "-0.49 -> 0");
        checkEq(GamepadLogic.quantizeHat(0.5f), 1, "0.5 -> +1");
        checkEq(GamepadLogic.quantizeHat(-0.5f), -1, "-0.5 -> -1");
    }

    private static void testRumbleMappingThrottleAndFocusSafety() {
        /* Safety constants */
        checkEq(GamepadLogic.RUMBLE_WATCHDOG_MS, 5000, "RUMBLE_WATCHDOG_MS == 5000");
        checkEq(GamepadLogic.FOCUS_LOSS_DEBOUNCE_MS, 80, "FOCUS_LOSS_DEBOUNCE_MS == 80");

        /* Amplitude mapping: 0 -> 0, ANY non-zero -> >= 1, 65535 -> 255 */
        checkEq(GamepadLogic.mapRumbleAmplitude(0), 0, "mag 0 -> amp 0");
        checkEq(GamepadLogic.mapRumbleAmplitude(-10), 0, "mag <0 -> amp 0");
        checkEq(GamepadLogic.mapRumbleAmplitude(1), 1, "mag 1 -> amp 1 (never zero-truncated!)");
        checkEq(GamepadLogic.mapRumbleAmplitude(10), 1, "mag 10 -> amp 1");
        checkEq(GamepadLogic.mapRumbleAmplitude(128), 1, "mag 128 -> amp 1");
        checkEq(GamepadLogic.mapRumbleAmplitude(257), 1, "mag 257 -> amp 1");
        checkEq(GamepadLogic.mapRumbleAmplitude(32768), 128, "mag 32768 -> amp 128");
        checkEq(GamepadLogic.mapRumbleAmplitude(65535), 255, "mag 65535 -> amp 255");
        checkEq(GamepadLogic.mapRumbleAmplitude(99999), 255, "mag >65535 clamped to 255");

        /* Verify monotonicity and zero-truncation absence across all 1..65535 */
        int prevAmp = 0;
        for (int mag = 1; mag <= 65535; mag++) {
            int amp = GamepadLogic.mapRumbleAmplitude(mag);
            if (amp < 1 || amp > 255 || amp < prevAmp) {
                throw new AssertionError("FAIL: invalid amp=" + amp + " at mag=" + mag);
            }
            prevAmp = amp;
        }
        passed++;

        checkEq(GamepadLogic.combineRumbleAmplitude(0, 0), 0, "combine (0,0) -> 0");
        checkEq(GamepadLogic.combineRumbleAmplitude(0, 1), 1, "combine (0,1) -> 1");
        checkEq(GamepadLogic.combineRumbleAmplitude(65535, 100), 255, "combine (65535,100) -> 255");

        checkEq(GamepadLogic.clampRumbleDurationMs(0), 5000, "infinite duration clamped to watchdog 5000ms");
        checkEq(GamepadLogic.clampRumbleDurationMs(-5), 5000, "negative duration clamped to 5000ms");
        checkEq(GamepadLogic.clampRumbleDurationMs(250), 250, "normal duration 250ms preserved");
        checkEq(GamepadLogic.clampRumbleDurationMs(12000), 5000, "excessive duration clamped to 5000ms");

        /* Coalescing throttle (8..16 ms window, default 12 ms) */
        GamepadLogic.RumbleThrottle th = new GamepadLogic.RumbleThrottle(12);
        checkEq(th.getWindowMs(), 12, "throttle window 12ms");
        checkEq(new GamepadLogic.RumbleThrottle(2).getWindowMs(), 8, "window clamped to min 8ms");
        checkEq(new GamepadLogic.RumbleThrottle(50).getWindowMs(), 16, "window clamped to max 16ms");

        /* First non-zero dispatches immediately */
        check(th.submit(20000, 10000, 300, 1000L), "first rumble dispatches immediately");
        checkEq(th.getDispatchedStrong(), 20000, "strong=20000");
        checkEq(th.getDispatchedWeak(), 10000, "weak=10000");
        check(!th.hasPending(), "no pending after immediate dispatch");

        /* Rapid updates within 12 ms window coalesce instead of flooding Vibrator */
        check(!th.submit(30000, 15000, 300, 1004L), "4ms later coalesced");
        check(th.hasPending(), "pending=true");
        checkEq(th.remainingDelayMs(1004L), 8L, "8ms remaining");
        check(!th.submit(50000, 25000, 400, 1008L), "8ms later overwrites pending");
        checkEq(th.remainingDelayMs(1008L), 4L, "4ms remaining");
        check(!th.flushDue(1011L), "not due at 11ms");
        check(th.flushDue(1012L), "flushes coalesced latest value at 12ms");
        checkEq(th.getDispatchedStrong(), 50000, "flushed latest strong=50000");
        checkEq(th.getDispatchedWeak(), 25000, "flushed latest weak=25000");
        checkEq(th.getDispatchedDurationMs(), 400, "flushed latest dur=400");
        check(!th.hasPending(), "pending cleared after flush");

        /* CRITICAL: stop (0, 0) ALWAYS dispatches immediately even 0 ms later & cancels pending! */
        check(!th.submit(40000, 40000, 500, 1014L), "2ms later queued as pending");
        check(th.hasPending(), "pending before stop");
        check(th.submit(0, 0, 0, 1014L), "stop (0,0) ALWAYS immediately dispatched with 0ms gap!");
        check(!th.hasPending(), "stop cancels pending pulse");
        checkEq(th.getDispatchedStrong(), 0, "stopped strong=0");
        checkEq(th.getDispatchedWeak(), 0, "stopped weak=0");
        checkEq(th.getDispatchedStrongAmp(), 0, "stopped strongAmp=0");
        checkEq(th.getDispatchedWeakAmp(), 0, "stopped weakAmp=0");

        /* Focus loss 80 ms debounce */
        GamepadLogic.FocusDebounce fd = new GamepadLogic.FocusDebounce();
        fd.onFocusGained();
        check(fd.isFocused() && !fd.isBlurPending(), "focused initially");
        check(fd.onFocusLost(2000L), "blur starts debounce");
        check(fd.isBlurPending(), "blur pending");
        checkEq(fd.remainingDebounceMs(2030L), 50L, "50ms remaining");
        check(!fd.shouldNeutralize(2079L), "79ms does not neutralize yet");

        /* Transient overlay returns focus before 80 ms -> cancels blur! */
        fd.onFocusGained();
        check(fd.isFocused() && !fd.isBlurPending(), "focus regained cancels blur");
        check(!fd.shouldNeutralize(2500L), "no neutralization after regain");

        /* Real focus loss >= 80 ms -> neutralizes! */
        check(fd.onFocusLost(3000L), "second blur starts");
        check(fd.shouldNeutralize(3080L), "neutralizes at 80ms");
        check(!fd.isFocused() && !fd.isBlurPending(), "unfocused after neutralize");
        check(!fd.shouldNeutralize(3200L), "neutralize fires once");
    }

    public static void main(String[] args) {
        testButtonMappingAndLinuxConstants();
        testGamepadBackAndKeyClassification();
        testDeviceSourceClassification();
        testOemUinputAndOmniInjectorFiltering();
        testStickAndTriggerNormalization();
        testTriggerDeduplication();
        testHatDpadDeduplication();
        testRumbleMappingThrottleAndFocusSafety();
        System.out.println("GamepadLogicTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
