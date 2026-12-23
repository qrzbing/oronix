package today.honkai.oronix;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Pure-JVM compatibility facade over {@link DesktopEntryLogic}, {@link GuestConfigLogic},
 * {@link ViewportLayoutLogic}, {@link WindowTaskMatcher}, {@link ImePolicyLogic},
 * {@link X11WireCodec}, and {@link GraphicsTabletLogic}.
 */
final class DesktopLogic {
    private DesktopLogic() {}

    /* ======================== DESKTOP ENTRIES & RECIPES ======================== */

    static final int RECIPE_NONE = DesktopEntryLogic.RECIPE_NONE;
    static final int RECIPE_FIREFOX = DesktopEntryLogic.RECIPE_FIREFOX;
    static final int RECIPE_ELECTRON = DesktopEntryLogic.RECIPE_ELECTRON;
    static final int RECIPE_ZED = DesktopEntryLogic.RECIPE_ZED;
    static final int RECIPE_X11 = DesktopEntryLogic.RECIPE_X11;
    static final int RECIPE_WINE = DesktopEntryLogic.RECIPE_WINE;

    static final String RECIPE_KEY_NONE = DesktopEntryLogic.RECIPE_KEY_NONE;
    static final String RECIPE_KEY_FIREFOX = DesktopEntryLogic.RECIPE_KEY_FIREFOX;
    static final String RECIPE_KEY_ELECTRON = DesktopEntryLogic.RECIPE_KEY_ELECTRON;
    static final String RECIPE_KEY_ZED = DesktopEntryLogic.RECIPE_KEY_ZED;
    static final String RECIPE_KEY_X11 = DesktopEntryLogic.RECIPE_KEY_X11;
    static final String RECIPE_KEY_WINE = DesktopEntryLogic.RECIPE_KEY_WINE;

    static final class ParsedEntry extends DesktopEntryLogic.ParsedEntry {
        static ParsedEntry from(DesktopEntryLogic.ParsedEntry src) {
            if (src == null) return null;
            ParsedEntry e = new ParsedEntry();
            e.name = src.name;
            e.execRaw = src.execRaw;
            e.execClean = src.execClean;
            e.execBase = src.execBase;
            e.icon = src.icon;
            e.wmClass = src.wmClass;
            e.workDir = src.workDir;
            e.categories = src.categories;
            e.terminal = src.terminal;
            e.hidden = src.hidden;
            e.noDisplay = src.noDisplay;
            e.type = src.type;
            return e;
        }
    }

    static ParsedEntry parseDesktopEntry(String content, Locale locale) {
        return ParsedEntry.from(DesktopEntryLogic.parseDesktopEntry(content, locale));
    }

    static String stripFieldCodes(String exec) { return DesktopEntryLogic.stripFieldCodes(exec); }
    static String extractExecCmd(String execClean) { return DesktopEntryLogic.extractExecCmd(execClean); }
    static String extractExecBase(String execClean) { return DesktopEntryLogic.extractExecBase(execClean); }
    static boolean isElectronBinaryName(String name) { return DesktopEntryLogic.isElectronBinaryName(name); }
    static boolean hasElectronWrapperHint(String script) { return DesktopEntryLogic.hasElectronWrapperHint(script); }
    static String extractWrapperExecTarget(String script) { return DesktopEntryLogic.extractWrapperExecTarget(script); }
    static String extractExecLine(String script, String fallback) { return DesktopEntryLogic.extractExecLine(script, fallback); }
    static boolean isPaseoApp(String execBase, String wmClass, String key) { return DesktopEntryLogic.isPaseoApp(execBase, wmClass, key); }
    static int matchRecipe(String execBase, String wmClass, String key) { return DesktopEntryLogic.matchRecipe(execBase, wmClass, key); }
    static String normalizeRecipeOverride(String v) { return DesktopEntryLogic.normalizeRecipeOverride(v); }
    static int resolveRecipe(int detectedRecipe, String overrideKey) { return DesktopEntryLogic.resolveRecipe(detectedRecipe, overrideKey); }

    static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        return DesktopEntryLogic.buildLaunchScript(execClean, execBase, wmClass, key,
            workDir, fakeRoot, compatGlycin, compatSandbox, extraArgs, extraEnv);
    }

    static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, int recipe, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        return DesktopEntryLogic.buildLaunchScript(execClean, execBase, wmClass, key, recipe,
            workDir, fakeRoot, compatGlycin, compatSandbox, extraArgs, extraEnv);
    }

    /* ======================== GUEST CONFIG, BINDS & PATHS ======================== */

    static final String ZINK_SHIM_GUEST = GuestConfigLogic.ZINK_SHIM_GUEST;
    static final String EGL_MESA_VENDOR = GuestConfigLogic.EGL_MESA_VENDOR;
    static final String DRI_DRIVERS_DIR = GuestConfigLogic.DRI_DRIVERS_DIR;
    static final String MANAGED_SH_MARKER = GuestConfigLogic.MANAGED_SH_MARKER;
    static final String ENV_GPU_BLOCK_START = GuestConfigLogic.ENV_GPU_BLOCK_START;
    static final String ENV_GPU_BLOCK_END = GuestConfigLogic.ENV_GPU_BLOCK_END;
    static final String[] MOZ_SANDBOX_VARS = GuestConfigLogic.MOZ_SANDBOX_VARS;
    static final String[] APP_SANDBOX_VARS = GuestConfigLogic.APP_SANDBOX_VARS;
    static final String DEFAULT_LANG = GuestConfigLogic.DEFAULT_LANG;
    static final String FALLBACK_LANG = GuestConfigLogic.FALLBACK_LANG;
    static final String DEFAULT_USERNAME = GuestConfigLogic.DEFAULT_USERNAME;
    static final int MAX_BINDS = GuestConfigLogic.MAX_BINDS;
    static final int RESERVED_SYSTEM_BINDS = GuestConfigLogic.RESERVED_SYSTEM_BINDS;
    static final int MAX_USER_BINDS = GuestConfigLogic.MAX_USER_BINDS;
    static final String MANAGED_MENU_MARKER = GuestConfigLogic.MANAGED_MENU_MARKER;
    static final String DEFAULT_APPLICATIONS_MENU_XML = GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML;

    static final class BindEntry extends GuestConfigLogic.BindEntry {
        BindEntry(String host, String guest) { super(host, guest); }
    }

    static final class BindValidationError extends GuestConfigLogic.BindValidationError {
        BindValidationError(boolean hostField, String message) { super(hostField, message); }
    }

    static String shQuote(String s) { return GuestConfigLogic.shQuote(s); }
    static String buildGpuProfile(String icd, boolean zink, boolean hasEglVendor, boolean hasDriDir) {
        return GuestConfigLogic.buildGpuProfile(icd, zink, hasEglVendor, hasDriDir);
    }
    static String buildSshdGpuConf(String icd, String effectiveHome) { return GuestConfigLogic.buildSshdGpuConf(icd, effectiveHome); }
    static String updateManagedEnvBlock(String existingContent, String icd) { return GuestConfigLogic.updateManagedEnvBlock(existingContent, icd); }
    static String buildCompatProfile(boolean disableGlycinSandbox, boolean disableAppSandbox) {
        return GuestConfigLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
    }
    static String sanitizeLang(String raw) { return GuestConfigLogic.sanitizeLang(raw); }
    static String buildLocaleProfile(String lang) { return GuestConfigLogic.buildLocaleProfile(lang); }
    static String buildDefaultLocaleProfile(String runtimeState) { return GuestConfigLogic.buildDefaultLocaleProfile(runtimeState); }
    static String sanitizeTimezone(String raw) { return GuestConfigLogic.sanitizeTimezone(raw); }
    static String posixTzForOffsetMs(int offsetMs) { return GuestConfigLogic.posixTzForOffsetMs(offsetMs); }
    static String buildTimezoneProfile(String tzValue, String tzDir) { return GuestConfigLogic.buildTimezoneProfile(tzValue, tzDir); }
    static String sanitizeUsername(String raw) { return GuestConfigLogic.sanitizeUsername(raw); }
    static String upsertIdEntry(String content, String name, int id, String newLine) {
        return GuestConfigLogic.upsertIdEntry(content, name, id, newLine);
    }
    static String resolveVirtualPath(String vpath, Function<String, String> readlink) {
        return GuestConfigLogic.resolveVirtualPath(vpath, readlink);
    }
    static String[] mergeBinds(List<String> systemBinds, String[] userBinds) {
        return GuestConfigLogic.mergeBinds(systemBinds, userBinds);
    }
    static boolean usesExternalStorageBind(String[] binds, String extRoot) {
        return GuestConfigLogic.usesExternalStorageBind(binds, extRoot);
    }
    static List<BindEntry> parseBindEntries(String raw) {
        List<GuestConfigLogic.BindEntry> src = GuestConfigLogic.parseBindEntries(raw);
        List<BindEntry> out = new ArrayList<>(src.size());
        for (GuestConfigLogic.BindEntry e : src) out.add(new BindEntry(e.host, e.guest));
        return out;
    }
    static String formatBindEntries(List<BindEntry> entries) { return GuestConfigLogic.formatBindEntries(entries); }
    static BindValidationError validateBindPairDetailed(String hostRaw, String guestRaw) {
        GuestConfigLogic.BindValidationError err = GuestConfigLogic.validateBindPairDetailed(hostRaw, guestRaw);
        return err != null ? new BindValidationError(err.hostField, err.message) : null;
    }
    static String validateBindPair(String hostRaw, String guestRaw) { return GuestConfigLogic.validateBindPair(hostRaw, guestRaw); }
    static boolean containsBind(List<BindEntry> entries, String host, String guest) {
        return GuestConfigLogic.containsBind(entries, host, guest);
    }
    static String normalizeProxySpec(String raw) { return GuestConfigLogic.normalizeProxySpec(raw); }
    static String normalizeVkIcdSpec(String raw) { return GuestConfigLogic.normalizeVkIcdSpec(raw); }
    static boolean shouldWriteManagedFile(String existing, String desired, String marker) {
        return GuestConfigLogic.shouldWriteManagedFile(existing, desired, marker);
    }
    static String buildXdgConfigDirsProfile(String runtimeState) { return GuestConfigLogic.buildXdgConfigDirsProfile(runtimeState); }

    /* ======================== VIEWPORT, DISPLAY & NAVIGATION ======================== */

    static final int[] SCALE_PRESETS_120 = ViewportLayoutLogic.SCALE_PRESETS_120;
    static final String ORIENT_LANDSCAPE = ViewportLayoutLogic.ORIENT_LANDSCAPE;
    static final String ORIENT_PORTRAIT = ViewportLayoutLogic.ORIENT_PORTRAIT;
    static final String WIN_SIZE_FULL = ViewportLayoutLogic.WIN_SIZE_FULL;
    static final String WIN_SIZE_CLIENT = ViewportLayoutLogic.WIN_SIZE_CLIENT;
    static final String WIN_SIZE_CLIENT_FIT = ViewportLayoutLogic.WIN_SIZE_CLIENT_FIT;
    static final int WIN_SIZE_MIN_PX = ViewportLayoutLogic.WIN_SIZE_MIN_PX;
    static final int WIN_SIZE_MAX_PX = ViewportLayoutLogic.WIN_SIZE_MAX_PX;
    static final String[] WIN_SIZE_PRESETS = ViewportLayoutLogic.WIN_SIZE_PRESETS;

    static final String STATUS_BAR_SHOW = ViewportLayoutLogic.STATUS_BAR_SHOW;
    static final String STATUS_BAR_LANDSCAPE = ViewportLayoutLogic.STATUS_BAR_LANDSCAPE;
    static final String STATUS_BAR_HIDE = ViewportLayoutLogic.STATUS_BAR_HIDE;
    static final String BACK_MODE_ESC = ViewportLayoutLogic.BACK_MODE_ESC;
    static final String BACK_MODE_NAV_BACK = ViewportLayoutLogic.BACK_MODE_NAV_BACK;
    static final String BACK_MODE_BACKGROUND = ViewportLayoutLogic.BACK_MODE_BACKGROUND;
    static final String BACK_MODE_DOUBLE_CLOSE = ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE;
    static final String BACK_MODE_IGNORE = ViewportLayoutLogic.BACK_MODE_IGNORE;
    static final int CUTOUT_IGNORE_ALL = ViewportLayoutLogic.CUTOUT_IGNORE_ALL;
    static final int CUTOUT_MAX_DP_LIMIT = ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT;

    static final float MIN_VALID_REFRESH_HZ = ViewportLayoutLogic.MIN_VALID_REFRESH_HZ;
    static final float MAX_VALID_REFRESH_HZ = ViewportLayoutLogic.MAX_VALID_REFRESH_HZ;
    static final float MAX_PREFERRED_REFRESH_HZ = ViewportLayoutLogic.MAX_PREFERRED_REFRESH_HZ;
    static final float DEFAULT_REFRESH_HZ = ViewportLayoutLogic.DEFAULT_REFRESH_HZ;

    static final float TOUCHPAD_CAPTURE_UNITS_PER_MM = ViewportLayoutLogic.TOUCHPAD_CAPTURE_UNITS_PER_MM;
    static final float TOUCHPAD_DEFAULT_WIDTH_MM = ViewportLayoutLogic.TOUCHPAD_DEFAULT_WIDTH_MM;
    static final float TOUCHPAD_DEFAULT_HEIGHT_MM = ViewportLayoutLogic.TOUCHPAD_DEFAULT_HEIGHT_MM;

    static final class ViewportSpec extends ViewportLayoutLogic.ViewportSpec {
        ViewportSpec(int mode, int width, int height, boolean aspectFit) {
            super(mode, width, height, aspectFit);
        }
        static ViewportSpec from(ViewportLayoutLogic.ViewportSpec s) {
            return new ViewportSpec(s.mode, s.width, s.height, s.aspectFit);
        }
    }

    static final class ViewportLayout extends ViewportLayoutLogic.ViewportLayout {
        ViewportLayout(int viewW, int viewH, int virtW, int virtH, boolean fillParent, boolean unmaximized) {
            super(viewW, viewH, virtW, virtH, fillParent, unmaximized);
        }
        static ViewportLayout from(ViewportLayoutLogic.ViewportLayout l) {
            return new ViewportLayout(l.viewW, l.viewH, l.virtW, l.virtH, l.fillParent, l.unmaximized);
        }
    }

    static final class DisplayModeSpec extends ViewportLayoutLogic.DisplayModeSpec {
        DisplayModeSpec(int modeId, int physW, int physH, float refreshHz) {
            super(modeId, physW, physH, refreshHz);
        }
    }

    static final class DisplayRefreshChoice extends ViewportLayoutLogic.DisplayRefreshChoice {
        DisplayRefreshChoice(int modeId, float refreshHz) { super(modeId, refreshHz); }
        static DisplayRefreshChoice from(ViewportLayoutLogic.DisplayRefreshChoice c) {
            return new DisplayRefreshChoice(c.modeId, c.refreshHz);
        }
    }

    static ViewportSpec parseWindowSize(String raw) { return ViewportSpec.from(ViewportLayoutLogic.parseWindowSize(raw)); }
    static String normalizeWindowSize(String raw) { return ViewportLayoutLogic.normalizeWindowSize(raw); }
    static ViewportLayout computeViewportLayout(ViewportSpec spec, int availW, int availH, int clientW, int clientH) {
        return ViewportLayout.from(ViewportLayoutLogic.computeViewportLayout(spec, availW, availH, clientW, clientH));
    }
    static int effectiveViewportScale120(String windowSize, int appExplicitScale120,
                                         int fallbackScale120, boolean liveOverride) {
        return ViewportLayoutLogic.effectiveViewportScale120(windowSize, appExplicitScale120, fallbackScale120, liveOverride);
    }
    static String formatWindowSizeShort(String raw) { return ViewportLayoutLogic.formatWindowSizeShort(raw); }
    static String formatWindowSizeLabel(String raw) { return ViewportLayoutLogic.formatWindowSizeLabel(raw); }
    static String formatViewportPreview(int physW, int physH, int appExplicitScale120,
                                        int fallbackScale120, String orient, String windowSize) {
        return ViewportLayoutLogic.formatViewportPreview(physW, physH, appExplicitScale120, fallbackScale120, orient, windowSize);
    }
    static int clampScale120(int s120) { return ViewportLayoutLogic.clampScale120(s120); }
    static String normalizeOrientation(String v) { return ViewportLayoutLogic.normalizeOrientation(v); }
    static String normalizeBackMode(String v) { return ViewportLayoutLogic.normalizeBackMode(v); }
    static String normalizeBackModeOverride(String v) { return ViewportLayoutLogic.normalizeBackModeOverride(v); }
    static String resolveBackMode(String globalMode, String appOverride) {
        return ViewportLayoutLogic.resolveBackMode(globalMode, appOverride);
    }
    static String normalizeStatusBarMode(String v) { return ViewportLayoutLogic.normalizeStatusBarMode(v); }
    static boolean shouldHideStatusBar(String mode, boolean landscape, boolean multiWindow) {
        return ViewportLayoutLogic.shouldHideStatusBar(mode, landscape, multiWindow);
    }
    static int normalizeCutoutMaxDp(int dp) { return ViewportLayoutLogic.normalizeCutoutMaxDp(dp); }
    static int effectiveCutoutInset(int insetPx, int maxIgnoreDp, float density) {
        return ViewportLayoutLogic.effectiveCutoutInset(insetPx, maxIgnoreDp, density);
    }
    static String formatScale(int s120) { return ViewportLayoutLogic.formatScale(s120); }
    static String formatLogicalPreview(int physW, int physH, int s120, String orient) {
        return ViewportLayoutLogic.formatLogicalPreview(physW, physH, s120, orient);
    }
    static DisplayRefreshChoice selectPreferredDisplayMode(DisplayModeSpec current,
                                                           DisplayModeSpec[] supported,
                                                           float fallbackRefreshHz) {
        return DisplayRefreshChoice.from(
            ViewportLayoutLogic.selectPreferredDisplayMode(current, supported, fallbackRefreshHz));
    }
    static float touchpadCaptureScale(float res, float range, float defaultMm) {
        return ViewportLayoutLogic.touchpadCaptureScale(res, range, defaultMm);
    }

    /* ======================== WINDOW & TASK MATCHING ======================== */

    static final long SPLASH_MAX_OPEN_MS = WindowTaskMatcher.SPLASH_MAX_OPEN_MS;

    static final class WindowMatchInput extends WindowTaskMatcher.WindowMatchInput {
        WindowMatchInput(int winId, String instanceId, String appKey, String appId,
                         int clientPid, int clientPgid, int clientSid, boolean isX11) {
            super(winId, instanceId, appKey, appId, clientPid, clientPgid, clientSid, isX11);
        }
    }

    static final class AppMatchInput extends WindowTaskMatcher.AppMatchInput {
        AppMatchInput(int token, int pid, String instanceId, String appKey,
                      String wmClass, String execBase, long startTimeMs) {
            super(token, pid, instanceId, appKey, wmClass, execBase, startTimeMs);
        }
    }

    static final class TaskMatchResult extends WindowTaskMatcher.TaskMatchResult {
        TaskMatchResult(int[] windowToApp, boolean[] appHasWindow) { super(windowToApp, appHasWindow); }
    }

    static int matchWindowScore(String winInstId, String winAppKey, String winAppId,
                                String instId, String appKey, String wmClass, String execBase) {
        return WindowTaskMatcher.matchWindowScore(winInstId, winAppKey, winAppId, instId, appKey, wmClass, execBase);
    }
    static int topmostChildWindow(int rootId, int[] ids, int[] parentIds, long[] seqs, int count) {
        return WindowTaskMatcher.topmostChildWindow(rootId, ids, parentIds, seqs, count);
    }
    static int topmostLiftableChildWindow(int rootId, int[] ids, int[] parentIds,
                                          boolean[] liftable, long[] seqs, int count) {
        return WindowTaskMatcher.topmostLiftableChildWindow(rootId, ids, parentIds, liftable, seqs, count);
    }
    static boolean shouldHoldSplashHandoff(int parentWinId, boolean closeRequested,
                                           boolean userInteracted, long openDurationMs,
                                           boolean hasNewerWindow) {
        return WindowTaskMatcher.shouldHoldSplashHandoff(parentWinId, closeRequested, userInteracted, openDurationMs, hasNewerWindow);
    }
    static int[] parseProcStatPgidSid(String statLine) { return WindowTaskMatcher.parseProcStatPgidSid(statLine); }
    static TaskMatchResult matchWindowsToApps(WindowMatchInput[] windows, AppMatchInput[] apps) {
        WindowTaskMatcher.TaskMatchResult r = WindowTaskMatcher.matchWindowsToApps(windows, apps);
        return new TaskMatchResult(r.windowToApp, r.appHasWindow);
    }
    static boolean canForceKillWindowPid(boolean isX11, int pid, int selfPid, int[] protectedPids) {
        return WindowTaskMatcher.canForceKillWindowPid(isX11, pid, selfPid, protectedPids);
    }
    static boolean canForceKillWindow(boolean isX11, int clientPid, int linkedAppToken,
                                      int selfPid, int[] protectedPids) {
        return WindowTaskMatcher.canForceKillWindow(isX11, clientPid, linkedAppToken, selfPid, protectedPids);
    }
    static int countActiveItems(int windowCount, int terminalCount, int backgroundAppCount) {
        return WindowTaskMatcher.countActiveItems(windowCount, terminalCount, backgroundAppCount);
    }
    static String formatBannerRunningLabel(int runningInstances, int totalActiveItems) {
        return WindowTaskMatcher.formatBannerRunningLabel(runningInstances, totalActiveItems);
    }
    static String formatInstanceChipLabel(int activeItems, boolean showZeroCount) {
        return WindowTaskMatcher.formatInstanceChipLabel(activeItems, showZeroCount);
    }
    static String formatConnectionStatusSubtitle(int runningInstances, int windowCount,
                                                 int terminalCount, int backgroundAppCount) {
        return WindowTaskMatcher.formatConnectionStatusSubtitle(runningInstances, windowCount, terminalCount, backgroundAppCount);
    }

    /* ======================== IME POLICY & KEYBOARD ======================== */

    static final String IME_MODE_RESIZE = ImePolicyLogic.IME_MODE_RESIZE;
    static final String IME_MODE_OVERLAY = ImePolicyLogic.IME_MODE_OVERLAY;

    static int asciiToEvdev(char ch) { return ImePolicyLogic.asciiToEvdev(ch); }
    static boolean containsNonAscii(CharSequence s) { return ImePolicyLogic.containsNonAscii(s); }
    static String normalizeImeMode(String v) { return ImePolicyLogic.normalizeImeMode(v); }
    static String normalizeImeModeOverride(String v) { return ImePolicyLogic.normalizeImeModeOverride(v); }
    static String resolveImeMode(String globalMode, String appOverride) {
        return ImePolicyLogic.resolveImeMode(globalMode, appOverride);
    }
    static boolean isImeOverlay(String mode) { return ImePolicyLogic.isImeOverlay(mode); }
    static boolean isTapNearImeCursor(float tapX, float tapY, int curX, int curY, int curW, int curH, float density) {
        return ImePolicyLogic.isTapNearImeCursor(tapX, tapY, curX, curY, curW, curH, density);
    }
    static boolean isNonTextItemViewIme(boolean hasSurrounding, int hint, int purpose, int curLogW, int curLogH) {
        return ImePolicyLogic.isNonTextItemViewIme(hasSurrounding, hint, purpose, curLogW, curLogH);
    }
    static boolean shouldBindHwX11Ime(boolean hasWindow, boolean hwKeyboard, boolean imeEnabled,
                                      boolean clientHasTextInput, boolean isX11Window, boolean hasX11Socket) {
        return ImePolicyLogic.shouldBindHwX11Ime(hasWindow, hwKeyboard, imeEnabled, clientHasTextInput, isX11Window, hasX11Socket);
    }
    static boolean isHardwareKeyboardActive(boolean configHasHwKbd, boolean configHwKbdVisible,
                                            boolean hasEnabledExternalAlphaKeyboard) {
        return ImePolicyLogic.isHardwareKeyboardActive(configHasHwKbd, configHwKbdVisible, hasEnabledExternalAlphaKeyboard);
    }
    static boolean shouldSuppressAndroidImeBinding(boolean externalDisplayHost, boolean hwKeyboardActive,
                                                   String extHwKbdMode, boolean manualImeOverride) {
        return ImePolicyLogic.shouldSuppressAndroidImeBinding(externalDisplayHost, hwKeyboardActive, extHwKbdMode, manualImeOverride);
    }
    static boolean shouldAutoShowSoftIme(boolean autoImeDisabled, boolean suppressAuto,
                                         boolean hwKeyboardActive, boolean suppressEditorBinding) {
        return ImePolicyLogic.shouldAutoShowSoftIme(autoImeDisabled, suppressAuto, hwKeyboardActive, suppressEditorBinding);
    }

    /* ======================== X11 WIRE CODEC ======================== */

    static final int X11_XKB_MAP_INSPECT_MASK = X11WireCodec.X11_XKB_MAP_INSPECT_MASK;

    static long x11SlotReuseWaitMs(long elapsedMs, long guardMs) { return X11WireCodec.x11SlotReuseWaitMs(elapsedMs, guardMs); }
    static long x11KeyStepWaitMs(long elapsedMs, long stepMs) { return X11WireCodec.x11KeyStepWaitMs(elapsedMs, stepMs); }
    static int x11KeysymForCodePoint(int cp) { return X11WireCodec.x11KeysymForCodePoint(cp); }
    static boolean x11IsUppercaseLatin1Keysym(int sym) { return X11WireCodec.x11IsUppercaseLatin1Keysym(sym); }
    static byte[] x11QueryExtension(String name) { return X11WireCodec.x11QueryExtension(name); }
    static byte[] x11ChangeKeyboardMapping(int firstKeycode, int[] keysyms, int offset, int count) {
        return X11WireCodec.x11ChangeKeyboardMapping(firstKeycode, keysyms, offset, count);
    }
    static byte[] x11ChangeKeyboardMappingSingle(int keycode, int keysym) {
        return X11WireCodec.x11ChangeKeyboardMappingSingle(keycode, keysym);
    }
    static byte[] x11ListInputDevices(int xinputMajor) { return X11WireCodec.x11ListInputDevices(xinputMajor); }
    static int[] x11ParseKeyboardDeviceIds(byte[] hdr, byte[] body) { return X11WireCodec.x11ParseKeyboardDeviceIds(hdr, body); }
    static byte[] x11XkbGetMapRequest(int xkbMajor, int deviceSpec, int fullMask) {
        return X11WireCodec.x11XkbGetMapRequest(xkbMajor, deviceSpec, fullMask);
    }
    static void x11MarkCoreKeyboardMapping(
            int minKc, int count, int symsPerKeycode, byte[] body,
            boolean[] occupied, boolean[] unicodeOwned) {
        X11WireCodec.x11MarkCoreKeyboardMapping(minKc, count, symsPerKeycode, body, occupied, unicodeOwned);
    }
    static boolean x11MarkXkbMapKeycodes(
            byte[] hdr, byte[] body,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied, boolean[] unicodeOwned) {
        return X11WireCodec.x11MarkXkbMapKeycodes(hdr, body, hardUnsafe, softUnsafe, occupied, unicodeOwned);
    }
    static int[] x11SelectKeycodeSlots(
            int minKc, int maxKc,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied,
            int maxSlots) {
        return X11WireCodec.x11SelectKeycodeSlots(minKc, maxKc, hardUnsafe, softUnsafe, occupied, maxSlots);
    }
    static byte[] x11TestKeyEvent(int xtestMajor, boolean press, int keycode) {
        return X11WireCodec.x11TestKeyEvent(xtestMajor, press, keycode);
    }
    static byte[] x11SendXkbNewKeyboardNotify(int window, int xkbEventBase, int deviceId, int minKc, int maxKc) {
        return X11WireCodec.x11SendXkbNewKeyboardNotify(window, xkbEventBase, deviceId, minKc, maxKc);
    }

    /* ======================== STYLUS / GRAPHICS TABLET ======================== */

    static void stylusTiltToDeg(float tiltRad, float orientRad, float[] outXY) {
        GraphicsTabletLogic.stylusTiltToDeg(tiltRad, orientRad, outXY);
    }
}
