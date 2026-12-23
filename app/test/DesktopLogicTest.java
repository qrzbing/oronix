package today.honkai.oronix;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Facade compatibility tests verifying that every legacy {@link DesktopLogic} entry point,
 * constant, and nested type forwards cleanly to the decomposed pure-JVM domain classes.
 */
public final class DesktopLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        I18n.initFromDirectory(new File("build/i18n-assets/i18n"), "en", Locale.US);

        /* 1. DesktopEntryLogic forwarding & ParsedEntry compatibility */
        String desktop = "[Desktop Entry]\nType=Application\nName=Firefox\nExec=/usr/bin/firefox %u\nStartupWMClass=firefox\n";
        DesktopLogic.ParsedEntry pe = DesktopLogic.parseDesktopEntry(desktop, Locale.US);
        check(pe != null && "Firefox".equals(pe.name) && "/usr/bin/firefox".equals(pe.execClean)
            && "firefox".equals(pe.execBase), "parseDesktopEntry facade");
        check("code".equals(DesktopLogic.extractExecBase(DesktopLogic.stripFieldCodes("env FOO=1 /opt/code %U"))),
            "stripFieldCodes/extractExecBase facade");
        check("/opt/a".equals(DesktopLogic.extractExecCmd("/opt/a --x")), "extractExecCmd facade");
        check(DesktopLogic.isElectronBinaryName("electron") && DesktopLogic.hasElectronWrapperHint("NIXOS_OZONE_WL=1")
            && "/bin/app".equals(DesktopLogic.extractWrapperExecTarget("#!/bin/sh\nexec /bin/app\n")),
            "electron wrapper helpers facade");
        check(DesktopLogic.matchRecipe("firefox", "firefox", "firefox.desktop") == DesktopLogic.RECIPE_FIREFOX
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_NONE, DesktopLogic.normalizeRecipeOverride("wine")) == DesktopLogic.RECIPE_WINE
            && DesktopLogic.isPaseoApp("paseo-desktop", "", ""), "recipe facade");
        String ls = DesktopLogic.buildLaunchScript("mpv", "mpv", "mpv", "mpv.desktop", "", true, true, true, "--fs", "A=1");
        check("mpv --fs".equals(DesktopLogic.extractExecLine(ls, "")), "buildLaunchScript/extractExecLine facade");

        /* 2. GuestConfigLogic forwarding & BindEntry / BindValidationError compatibility */
        check("'a'\\''b'".equals(DesktopLogic.shQuote("a'b")), "shQuote facade");
        check(DesktopLogic.buildGpuProfile("/a.json", true, true, true).contains("VK_DRIVER_FILES"), "buildGpuProfile facade");
        check(DesktopLogic.buildSshdGpuConf("/a.json", "/root").startsWith(DesktopLogic.MANAGED_SH_MARKER), "buildSshdGpuConf facade");
        check(DesktopLogic.updateManagedEnvBlock("", "/a.json").contains(DesktopLogic.ENV_GPU_BLOCK_START), "updateManagedEnvBlock facade");
        check(DesktopLogic.buildCompatProfile(true, true).contains("GLYCIN_DISABLE_SANDBOX"), "buildCompatProfile facade");
        check("en_US.UTF-8".equals(DesktopLogic.sanitizeLang("LANG=en_US.UTF-8"))
            && DesktopLogic.buildLocaleProfile("en_US.UTF-8").contains("LANG=")
            && DesktopLogic.buildDefaultLocaleProfile("").contains(DesktopLogic.DEFAULT_LANG), "locale facade");
        check("UTC".equals(DesktopLogic.sanitizeTimezone("UTC"))
            && "<+08>-8".equals(DesktopLogic.posixTzForOffsetMs(8 * 3600 * 1000))
            && DesktopLogic.buildTimezoneProfile("UTC", "/usr/share/zoneinfo").contains("TZDIR="), "timezone facade");
        check("alice".equals(DesktopLogic.sanitizeUsername("alice"))
            && DesktopLogic.upsertIdEntry("", "alice", 10001, "alice:x:10001:10001::/home/alice:/bin/sh") != null, "user facade");
        Map<String, String> links = new HashMap<>();
        links.put("/a", "/b");
        check("/b".equals(DesktopLogic.resolveVirtualPath("/a", links::get)), "resolveVirtualPath facade");
        check(DesktopLogic.mergeBinds(Collections.singletonList("/h:/g"), new String[]{ "/x:/y" }).length == 2
            && DesktopLogic.usesExternalStorageBind(new String[]{ "/sdcard:/mnt/sd" }, "/storage/emulated/0"), "bind merge facade");
        List<DesktopLogic.BindEntry> binds = DesktopLogic.parseBindEntries("/a:/b");
        check(binds.size() == 1 && "/a:/b".equals(DesktopLogic.formatBindEntries(binds))
            && DesktopLogic.containsBind(binds, "/a/", "/b/"), "BindEntry list facade");
        DesktopLogic.BindValidationError berr = DesktopLogic.validateBindPairDetailed("", "/b");
        check(berr != null && berr.hostField && DesktopLogic.validateBindPair("", "/b") != null, "BindValidationError facade");
        check("127.0.0.1:7890".equals(DesktopLogic.normalizeProxySpec("127.0.0.1:7890"))
            && "/a/b.json".equals(DesktopLogic.normalizeVkIcdSpec("/a/b.json")), "proxy/icd facade");
        check(DesktopLogic.shouldWriteManagedFile(null, DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML, DesktopLogic.MANAGED_MENU_MARKER)
            && DesktopLogic.buildXdgConfigDirsProfile("").contains("XDG_CONFIG_DIRS"), "managed menu/xdg facade");

        /* 3. ViewportLayoutLogic forwarding & ViewportSpec/ViewportLayout/DisplayModeSpec/DisplayRefreshChoice */
        DesktopLogic.ViewportSpec vs = DesktopLogic.parseWindowSize("800x600@fit");
        check(vs.mode == DesktopLogic.ViewportSpec.MODE_FIXED && "800x600@fit".equals(DesktopLogic.normalizeWindowSize("800x600@fit")),
            "ViewportSpec facade");
        DesktopLogic.ViewportLayout vl = DesktopLogic.computeViewportLayout(vs, 1600, 1200, 0, 0);
        check(vl.viewW == 1600 && vl.viewH == 1200 && vl.virtW == 800 && vl.virtH == 600, "ViewportLayout facade");
        check(DesktopLogic.effectiveViewportScale120("", 0, 240, false) == 240
            && DesktopLogic.clampScale120(240) == 240
            && "2.0\u00d7".equals(DesktopLogic.formatScale(240))
            && !DesktopLogic.formatWindowSizeShort("800x600").isEmpty()
            && !DesktopLogic.formatWindowSizeLabel("").isEmpty()
            && !DesktopLogic.formatViewportPreview(1920, 1080, 0, 240, "", "").isEmpty()
            && !DesktopLogic.formatLogicalPreview(1920, 1080, 240, DesktopLogic.ORIENT_LANDSCAPE).isEmpty()
            && DesktopLogic.ORIENT_PORTRAIT.equals(DesktopLogic.normalizeOrientation("portrait")), "scale/preview facade");
        check(DesktopLogic.shouldHideStatusBar(DesktopLogic.normalizeStatusBarMode("landscape"), true, false)
            && DesktopLogic.effectiveCutoutInset(100, DesktopLogic.normalizeCutoutMaxDp(-1), 2f) == 0
            && DesktopLogic.BACK_MODE_NAV_BACK.equals(DesktopLogic.resolveBackMode(
                DesktopLogic.normalizeBackMode(null), DesktopLogic.normalizeBackModeOverride("nav_back"))), "viewport policy facade");
        DesktopLogic.DisplayRefreshChoice drc = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(1, 1920, 1080, 60f),
            new DesktopLogic.DisplayModeSpec[]{ new DesktopLogic.DisplayModeSpec(2, 1920, 1080, 120f) },
            60f);
        check(drc.modeId == 2 && drc.refreshMhz() == 120000, "DisplayModeSpec/DisplayRefreshChoice facade");
        check(Math.abs(DesktopLogic.touchpadCaptureScale(24f, 0f, DesktopLogic.TOUCHPAD_DEFAULT_WIDTH_MM) - 0.5f) < 1e-5f,
            "touchpadCaptureScale facade");

        /* 4. WindowTaskMatcher forwarding & WindowMatchInput/AppMatchInput/TaskMatchResult */
        check(DesktopLogic.matchWindowScore("a", "ff.desktop", "ff", "a", "ff.desktop", "ff", "ff") > 0
            && DesktopLogic.topmostChildWindow(1, new int[]{ 1, 2 }, new int[]{ 0, 1 }, new long[]{ 1, 2 }, 2) == 2
            && DesktopLogic.topmostLiftableChildWindow(1, new int[]{ 1, 2 }, new int[]{ 0, 1 }, new boolean[]{ false, true }, new long[]{ 1, 2 }, 2) == 2
            && DesktopLogic.shouldHoldSplashHandoff(0, false, false, 100L, false), "window score/hierarchy/splash facade");
        int[] pgSid = DesktopLogic.parseProcStatPgidSid("10 (sh) S 1 10 10 0");
        check(pgSid != null && pgSid[0] == 10 && pgSid[1] == 10, "parseProcStatPgidSid facade");
        DesktopLogic.TaskMatchResult tmr = DesktopLogic.matchWindowsToApps(
            new DesktopLogic.WindowMatchInput[]{ new DesktopLogic.WindowMatchInput(1, "a", "ff.desktop", "ff", 100, 100, 100, false) },
            new DesktopLogic.AppMatchInput[]{ new DesktopLogic.AppMatchInput(1, 100, "a", "ff.desktop", "ff", "ff", 1L) });
        check(tmr.windowToApp[0] == 0 && tmr.appHasWindow[0], "TaskMatchResult facade");
        check(DesktopLogic.canForceKillWindowPid(false, 500, 10, new int[]{ 20 })
            && DesktopLogic.canForceKillWindow(true, 20, 1, 10, new int[]{ 20 })
            && DesktopLogic.countActiveItems(1, 2, 3) == 6
            && !DesktopLogic.formatBannerRunningLabel(1, 1).isEmpty()
            && !DesktopLogic.formatInstanceChipLabel(1, false).isEmpty()
            && !DesktopLogic.formatConnectionStatusSubtitle(1, 1, 0, 0).isEmpty(), "kill guardrail & labels facade");

        /* 5. ImePolicyLogic forwarding */
        check(DesktopLogic.asciiToEvdev('a') == 30
            && DesktopLogic.containsNonAscii("中")
            && DesktopLogic.isImeOverlay(DesktopLogic.resolveImeMode(
                DesktopLogic.normalizeImeMode("resize"), DesktopLogic.normalizeImeModeOverride("overlay")))
            && DesktopLogic.isTapNearImeCursor(100f, 100f, 100, 100, 10, 20, 1f)
            && DesktopLogic.isNonTextItemViewIme(false, 0, 0, 40, 40)
            && DesktopLogic.shouldBindHwX11Ime(true, true, false, false, true, true)
            && DesktopLogic.isHardwareKeyboardActive(true, true, false)
            && DesktopLogic.shouldSuppressAndroidImeBinding(true, true, ExternalDisplayLogic.HW_KBD_DIRECT, false)
            && DesktopLogic.shouldAutoShowSoftIme(false, false, false, false), "ImePolicyLogic facade");

        /* 6. X11WireCodec forwarding */
        check(DesktopLogic.x11SlotReuseWaitMs(10L, 40L) == 30L
            && DesktopLogic.x11KeyStepWaitMs(10L, 16L) == 6L
            && DesktopLogic.x11KeysymForCodePoint('你') == 0x01004f60
            && DesktopLogic.x11IsUppercaseLatin1Keysym('A')
            && DesktopLogic.x11QueryExtension("XTEST").length == 16
            && DesktopLogic.x11ChangeKeyboardMapping(200, new int[]{ 'a' }, 0, 1).length == 12
            && DesktopLogic.x11ChangeKeyboardMappingSingle(200, 'A').length == 16
            && DesktopLogic.x11ListInputDevices(131).length == 4
            && DesktopLogic.x11ParseKeyboardDeviceIds(null, null).length == 0
            && DesktopLogic.x11XkbGetMapRequest(135, 3, DesktopLogic.X11_XKB_MAP_INSPECT_MASK).length == 28
            && DesktopLogic.x11TestKeyEvent(132, true, 200).length == 36
            && DesktopLogic.x11SendXkbNewKeyboardNotify(1, 85, 3, 8, 255).length == 44, "X11WireCodec facade");
        boolean[] occ = new boolean[256], uni = new boolean[256], hard = new boolean[256], soft = new boolean[256];
        DesktopLogic.x11MarkCoreKeyboardMapping(8, 1, 1, new byte[4], occ, uni);
        check(!DesktopLogic.x11MarkXkbMapKeycodes(null, null, hard, soft, occ, uni)
            && DesktopLogic.x11SelectKeycodeSlots(8, 255, hard, soft, occ, 4).length == 4, "X11 keymap helpers facade");

        /* 7. GraphicsTabletLogic.stylusTiltToDeg forwarding */
        float[] tilt = new float[2];
        DesktopLogic.stylusTiltToDeg((float) Math.toRadians(30.0), (float) (Math.PI * 0.5), tilt);
        check(Math.abs(tilt[0] - 30f) < 1e-3f && Math.abs(tilt[1]) < 1e-3f, "stylusTiltToDeg facade");

        System.out.println("DesktopLogicTest: " + passed + " facade checks passed");
    }
}
