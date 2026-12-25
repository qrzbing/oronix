package today.honkai.oronix.desktop;

import today.honkai.oronix.template.ConfigBundleLogic;

public final class DesktopWmLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object actual, Object expected, String msg) {
        if (actual == null ? expected != null : !actual.equals(expected)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testNormalizeAndModes();
        testBuildLaunchCommand();
        testCrashBackoff();
        testProtocolHelpers();
        testConfigBundleDesktopWm();
        System.out.println("DesktopWmLogicTest: " + passed + " checks passed");
    }

    private static void testNormalizeAndModes() {
        checkEq(DesktopWmLogic.normalizeDesktopWm(null), "", "null -> empty");
        checkEq(DesktopWmLogic.normalizeDesktopWm("   "), "", "blank -> empty");
        checkEq(DesktopWmLogic.normalizeDesktopWm("  oronix-wm-niri  "), "oronix-wm-niri", "trim command");
        checkEq(DesktopWmLogic.normalizeDesktopWm("MANUAL"), "manual", "canonicalize manual");
        checkEq(DesktopWmLogic.normalizeDesktopWm("  Manual "), "manual", "canonicalize mixed-case manual");
        checkEq(DesktopWmLogic.normalizeDesktopWm("my-wm\r\n--gap\0\t8"), "my-wm--gap 8", "strip CR/LF/NUL, tab->space");

        String nixPath = "/nix/store/0123456789abcdef0123456789abcdef-oronix-wm-niri-0.1.0/bin/oronix-wm-niri --config /nix/store/fedcba9876543210fedcba9876543210-cfg/niri.toml";
        checkEq(DesktopWmLogic.normalizeDesktopWm(nixPath), nixPath, "long Nix store path preserved");

        StringBuilder longCmd = new StringBuilder();
        for (int i = 0; i < 1200; i++) longCmd.append('a');
        checkEq(DesktopWmLogic.normalizeDesktopWm(longCmd.toString()).length(),
            DesktopWmLogic.MAX_WM_CMD_LEN, "cap at MAX_WM_CMD_LEN");

        check(!DesktopWmLogic.isEnabled(""), "empty disabled");
        check(!DesktopWmLogic.isEnabled("  \r\n  "), "blank disabled");
        check(DesktopWmLogic.isEnabled("oronix-wm-niri"), "niri enabled");
        check(DesktopWmLogic.isEnabled(DesktopWmLogic.MODE_MANUAL), "manual enabled");
        check(DesktopWmLogic.isEnabled("/usr/local/bin/custom-wm"), "custom enabled");

        check(!DesktopWmLogic.isManual(""), "empty not manual");
        check(!DesktopWmLogic.isManual("oronix-wm-niri"), "niri not manual");
        check(DesktopWmLogic.isManual("manual"), "manual true");
        check(DesktopWmLogic.isManual(" MANUAL "), "trimmed manual true");
    }

    private static void testBuildLaunchCommand() {
        String pfx = "export PATH=\"$HOME/.nix-profile/bin:/root/.nix-profile/bin:/usr/local/bin:/nix/var/nix/profiles/default/bin:$PATH\" ORONIX_WM_SOCKET=";
        checkEq(
            DesktopWmLogic.buildLaunchCommand("oronix-wm-niri", null),
            pfx + "'/run/user/0/oronix-wm.sock' WAYLAND_DISPLAY=wayland-0; exec 'oronix-wm-niri'",
            "default socket + preset");

        checkEq(
            DesktopWmLogic.buildLaunchCommand("my-wm --config '/root/my wm.toml' --gap 8", "/run/user/0/oronix-wm.sock"),
            pfx + "'/run/user/0/oronix-wm.sock' WAYLAND_DISPLAY=wayland-0; exec 'my-wm' '--config' '/root/my wm.toml' '--gap' '8'",
            "args with quoted spaces");

        checkEq(
            DesktopWmLogic.buildLaunchCommand("env RUST_LOG=debug \"/opt/wm/my wm\" --flag", "/tmp/test.sock"),
            pfx + "'/tmp/test.sock' WAYLAND_DISPLAY=wayland-0; exec 'env' 'RUST_LOG=debug' '/opt/wm/my wm' '--flag'",
            "double-quoted path + env wrapper");

        /* Shell metacharacters must remain safely single-quoted as literal argv tokens */
        String metacharCmd = DesktopWmLogic.buildLaunchCommand("oronix-wm-niri; rm -rf /", "/run/user/0/oronix-wm.sock");
        checkEq(
            metacharCmd,
            pfx + "'/run/user/0/oronix-wm.sock' WAYLAND_DISPLAY=wayland-0; exec 'oronix-wm-niri;' 'rm' '-rf' '/'",
            "shell metacharacters quoted");

        /* Reject invalid inputs */
        checkEq(DesktopWmLogic.buildLaunchCommand("", "/run/user/0/oronix-wm.sock"), "", "reject empty");
        checkEq(DesktopWmLogic.buildLaunchCommand("manual", "/run/user/0/oronix-wm.sock"), "", "reject manual");
        checkEq(DesktopWmLogic.buildLaunchCommand("MANUAL", "/run/user/0/oronix-wm.sock"), "", "reject MANUAL");
        checkEq(DesktopWmLogic.buildLaunchCommand("wm\nid", "/run/user/0/oronix-wm.sock"), "", "reject LF");
        checkEq(DesktopWmLogic.buildLaunchCommand("wm\rid", "/run/user/0/oronix-wm.sock"), "", "reject CR");
        checkEq(DesktopWmLogic.buildLaunchCommand("wm\0id", "/run/user/0/oronix-wm.sock"), "", "reject NUL");
        checkEq(DesktopWmLogic.buildLaunchCommand("wm 'unclosed", "/run/user/0/oronix-wm.sock"), "", "reject unclosed single quote");
        checkEq(DesktopWmLogic.buildLaunchCommand("wm \"unclosed", "/run/user/0/oronix-wm.sock"), "", "reject unclosed double quote");
        checkEq(DesktopWmLogic.buildLaunchCommand("oronix-wm-niri", "relative.sock"), "", "reject relative socket path");
        checkEq(DesktopWmLogic.buildLaunchCommand("oronix-wm-niri", "/tmp/a\nb.sock"), "", "reject LF in socket path");
    }

    private static void testCrashBackoff() {
        checkEq(DesktopWmLogic.nextBackoffMs(0), 0L, "0 crashes -> 0ms");
        checkEq(DesktopWmLogic.nextBackoffMs(1), 300L, "1 crash -> 300ms");
        checkEq(DesktopWmLogic.nextBackoffMs(2), 800L, "2 crashes -> 800ms");
        checkEq(DesktopWmLogic.nextBackoffMs(3), 2000L, "3 crashes -> 2000ms");
        checkEq(DesktopWmLogic.nextBackoffMs(10), 2000L, "clamped max backoff");

        check(!DesktopWmLogic.shouldStopRestarting(0), "0 crashes keeps restarting");
        check(!DesktopWmLogic.shouldStopRestarting(1), "1 crash keeps restarting");
        check(!DesktopWmLogic.shouldStopRestarting(2), "2 crashes keeps restarting");
        check(DesktopWmLogic.shouldStopRestarting(3), "3 rapid crashes stops restarting");
        check(DesktopWmLogic.shouldStopRestarting(5), ">3 rapid crashes stops restarting");

        checkEq(DesktopWmLogic.updateCrashCount(0, 500L), 1, "rapid crash 0->1");
        checkEq(DesktopWmLogic.updateCrashCount(2, 1000L), 3, "rapid crash 2->3");
        checkEq(DesktopWmLogic.updateCrashCount(2, DesktopWmLogic.CRASH_UPTIME_RESET_MS), 1, "long uptime resets to 1");
    }

    private static void testProtocolHelpers() {
        checkEq(DesktopWmLogic.mapAndroidTouchAction(0), DesktopWmLogic.TOUCH_DOWN, "ACTION_DOWN -> TOUCH_DOWN");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(2), DesktopWmLogic.TOUCH_MOVE, "ACTION_MOVE -> TOUCH_MOVE");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(1), DesktopWmLogic.TOUCH_UP, "ACTION_UP -> TOUCH_UP");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(3), DesktopWmLogic.TOUCH_CANCEL, "ACTION_CANCEL -> TOUCH_CANCEL");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(5), DesktopWmLogic.TOUCH_PTR_DOWN, "ACTION_POINTER_DOWN -> TOUCH_PTR_DOWN");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(6), DesktopWmLogic.TOUCH_PTR_UP, "ACTION_POINTER_UP -> TOUCH_PTR_UP");
        checkEq(DesktopWmLogic.mapAndroidTouchAction(99), -1, "unknown touch action -> -1");

        checkEq(DesktopWmLogic.buildWinFlags(false, false, false, false), 0, "no flags");
        checkEq(DesktopWmLogic.buildWinFlags(true, true, true, true),
            DesktopWmLogic.WIN_FLAG_X11 | DesktopWmLogic.WIN_FLAG_MODAL
                | DesktopWmLogic.WIN_FLAG_DECO_BOUND | DesktopWmLogic.WIN_FLAG_CLIENT_SSD,
            "all win flags");
    }

    private static void testConfigBundleDesktopWm() throws Exception {
        /* Legacy backups carrying removed "desktopWm" instance field must parse cleanly and ignore it. */
        String legacyJson = "{\"schemaVersion\":1,\"kind\":\"instance\",\"name\":\"LegacyNiri\","
            + "\"baseProfile\":\"desktop\",\"packages\":[],"
            + "\"instance\":{\"name\":\"LegacyNiri\",\"desktopWm\":\"oronix-wm-niri\"},"
            + "\"appOverrides\":{},\"customApps\":[]}";
        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(legacyJson);
        checkEq(parsed.instance.name, "LegacyNiri", "legacy bundle with desktopWm parses instance name");
        checkEq(parsed.instance.effectiveBaseProfile(), "desktop", "legacy bundle preserves baseProfile");
        check(!ConfigBundleLogic.inspectRisks(parsed).hasCustomApps(), "ignored legacy desktopWm adds no custom-app risk");
    }
}
