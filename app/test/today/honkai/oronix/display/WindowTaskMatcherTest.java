package today.honkai.oronix.display;

import java.io.File;
import java.util.Locale;
import today.honkai.oronix.I18n;

public final class WindowTaskMatcherTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        /* 1. Existing window matching for single-instance relaunch */
        int sKey = WindowTaskMatcher.matchWindowScore("archarm", "wps-office-wps.desktop", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sExact = WindowTaskMatcher.matchWindowScore("archarm", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sTerm = WindowTaskMatcher.matchWindowScore("", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sSuffix = WindowTaskMatcher.matchWindowScore("archarm", "", "org.mozilla.firefox",
            "archarm", "firefox.desktop", "firefox", "firefox");
        int sKeySuffix = WindowTaskMatcher.matchWindowScore("archarm", "", "firefox",
            "archarm", "org.mozilla.firefox.desktop", "", "");
        check(sKey > sExact && sExact > sTerm && sTerm > sSuffix && sSuffix > 0 && sKeySuffix > 0,
            "score order: " + sKey + "," + sExact + "," + sTerm + "," + sSuffix + "," + sKeySuffix);
        check(WindowTaskMatcher.matchWindowScore("archarm", "ghidra.desktop", "",
            "archarm", "ghidra.desktop", "", "ghidrarun") > 0, "appKey fallback when appId empty");
        check(WindowTaskMatcher.matchWindowScore("ubuntu", "firefox.desktop", "firefox",
            "archarm", "firefox.desktop", "firefox", "firefox") == 0, "cross-instance isolated");
        check(WindowTaskMatcher.matchWindowScore("archarm", "wps-office-pdf.desktop", "wpspdf",
            "archarm", "wps-office-wps.desktop", "wps", "wps") == 0, "no substring false match");

        /* 2. Topmost child lookup for xdg_toplevel.set_parent */
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2}, new int[]{0, 1}, new long[]{10, 2}, 2) == 2,
            "direct child wins even with smaller seq than parent");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{10, 9, 1}, 3) == 3,
            "descends full chain");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 3,
            "picks most recently active direct child");
        check(WindowTaskMatcher.topmostChildWindow(2, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 4,
            "descends from sibling without jumping across");
        check(WindowTaskMatcher.topmostChildWindow(3, new int[]{1, 2, 3}, new int[]{0, 1, 1}, new long[]{1, 2, 8}, 3) == 0,
            "leaf returns 0");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{1, 2, 3}, 0) == 0,
            "empty returns 0");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{3, 1, 2}, new long[]{1, 2, 3}, 3) == 3,
            "cycle terminates safely");
        check(WindowTaskMatcher.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 3, 2}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected cycle ignored");

        /* 2b. Selective modal-edge traversal for xdg-dialog-v1 3-state Z-order */
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 0,
            "A -> B(non-modal) -> C(modal of B) must NOT lift C when selecting A");
        check(WindowTaskMatcher.topmostLiftableChildWindow(2,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 3,
            "A -> B(non-modal) -> C(modal of B) DOES lift C when selecting B");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, true}, new long[]{10, 5, 1}, 3) == 3,
            "A -> B(modal) -> C(modal) lifts through full modal chain to C");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, false}, new long[]{10, 5, 99}, 3) == 2,
            "A -> B(modal) -> C(non-modal) stops at B");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4, 5}, new int[]{0, 1, 1, 2, 3},
                new boolean[]{false, false, true, true, true}, new long[]{1, 100, 5, 200, 2}, 5) == 5,
            "skips higher-seq non-modal sibling B->D and follows modal sibling C->E");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 3},
                new boolean[]{false, true, true, false}, new long[]{1, 5, 10, 50}, 4) == 3,
            "picks higher-seq modal sibling C and stops before non-modal child D");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 3,
            "liftable cycle terminates safely");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, false}, new long[]{1, 2, 3}, 3) == 2,
            "mixed cycle stops before non-liftable edge");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 3, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected liftable cycle ignored");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{1, 2}, new boolean[]{true, true}, new long[]{10, 20}, 2) == 0,
            "self-parent edges ignored");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{false, false}, new long[]{1, 2}, 2) == 0,
            "all non-liftable returns 0");
        check(WindowTaskMatcher.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, null, new long[]{1, 2, 3}, 3) == 3,
            "null liftable matches topmostChildWindow");
        check(WindowTaskMatcher.topmostLiftableChildWindow(0,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{true, true}, new long[]{1, 2}, 2) == 0,
            "non-positive rootId returns 0");

        /* 3. Splash-to-main handoff hold eligibility */
        check(WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, 780L, false),
            "non-interactive splash close holds for handoff");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(12, false, false, 780L, false),
            "child dialog does not hold");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, true, false, 780L, false),
            "user-requested close finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, true, 780L, false),
            "interacted window finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, 780L, true),
            "splash with newer window already mapped finishes immediately");
        check(!WindowTaskMatcher.shouldHoldSplashHandoff(0, false, false, WindowTaskMatcher.SPLASH_MAX_OPEN_MS, false),
            "long-lived window finishes immediately");

        /* 4. /proc/<pid>/stat PGID/SID parsing */
        int[] ps1 = WindowTaskMatcher.parseProcStatPgidSid("4321 (firefox-bin) S 1000 4300 4200 0 -1 4194304");
        check(ps1 != null && ps1[0] == 4300 && ps1[1] == 4200, "standard /proc/stat pgid/sid");
        int[] ps2 = WindowTaskMatcher.parseProcStatPgidSid("9876 (Web Content (1)) R 1234 9000 8888 0 -1");
        check(ps2 != null && ps2[0] == 9000 && ps2[1] == 8888, "comm with spaces and nested parens");
        check(WindowTaskMatcher.parseProcStatPgidSid(null) == null
            && WindowTaskMatcher.parseProcStatPgidSid("") == null
            && WindowTaskMatcher.parseProcStatPgidSid("123 (no-close S 1 2 3") == null
            && WindowTaskMatcher.parseProcStatPgidSid("123 (short) S 1 2") == null
            && WindowTaskMatcher.parseProcStatPgidSid("123 (bad) S 1 abc 3") == null
            && WindowTaskMatcher.parseProcStatPgidSid("123 (neg) S 1 -5 3") == null
            && WindowTaskMatcher.parseProcStatPgidSid("123 (zero) S 1 0 0") == null,
            "malformed /proc/stat rejected");

        /* 5. Window <-> RunningApp deduplication & association */
        WindowTaskMatcher.TaskMatchResult emptyMatch = WindowTaskMatcher.matchWindowsToApps(
            new WindowTaskMatcher.WindowMatchInput[0], new WindowTaskMatcher.AppMatchInput[0]);
        check(emptyMatch.windowToApp.length == 0 && emptyMatch.appHasWindow.length == 0, "empty match");

        WindowTaskMatcher.AppMatchInput[] wlApps = {
            new WindowTaskMatcher.AppMatchInput(1, 5000, "arch", "firefox.desktop", "firefox", "firefox", 1000L),
            new WindowTaskMatcher.AppMatchInput(2, 6000, "arch", "firefox.desktop", "firefox", "firefox", 2000L),
            new WindowTaskMatcher.AppMatchInput(3, 7000, "arch", "zed.desktop", "dev.zed.Zed", "zed", 3000L)
        };
        WindowTaskMatcher.WindowMatchInput[] wlWins = {
            new WindowTaskMatcher.WindowMatchInput(10, "arch", "firefox.desktop", "firefox", 5000, 5000, 5000, false),
            new WindowTaskMatcher.WindowMatchInput(11, "arch", "", "firefox", 5022, 5000, 5000, false),
            new WindowTaskMatcher.WindowMatchInput(12, "arch", "", "dev.zed.Zed", 7099, 7050, 7000, false)
        };
        WindowTaskMatcher.TaskMatchResult mWl = WindowTaskMatcher.matchWindowsToApps(wlWins, wlApps);
        check(mWl.windowToApp[0] == 0 && mWl.windowToApp[1] == 0, "multi-window native Wayland linked by pid/pgid");
        check(mWl.windowToApp[2] == 2, "child process matched by sid");
        check(mWl.appHasWindow[0] && !mWl.appHasWindow[1] && mWl.appHasWindow[2],
            "two windows of launch #1 keep unwindowed launch #2 as background process");

        WindowTaskMatcher.TaskMatchResult mTermWin = WindowTaskMatcher.matchWindowsToApps(
            new WindowTaskMatcher.WindowMatchInput[]{
                new WindowTaskMatcher.WindowMatchInput(10, "arch", "foo.desktop", "foo", 5000, 5000, 5000, false),
                new WindowTaskMatcher.WindowMatchInput(11, "arch", "", "foo", 8100, 8000, 8000, false)
            },
            new WindowTaskMatcher.AppMatchInput[]{
                new WindowTaskMatcher.AppMatchInput(1, 5000, "arch", "foo.desktop", "foo", "foo", 1000L)
            });
        check(mTermWin.windowToApp[0] == 0 && mTermWin.windowToApp[1] == -1,
            "terminal-launched native Wayland window stays unlinked from PID-matched RunningApp");

        WindowTaskMatcher.AppMatchInput[] x11Apps = {
            new WindowTaskMatcher.AppMatchInput(10, 4000, "arch", "other.desktop", "other", "other", 500L),
            new WindowTaskMatcher.AppMatchInput(11, 5001, "arch", "wps.desktop", "wps", "wps", 1000L),
            new WindowTaskMatcher.AppMatchInput(12, 5002, "arch", "wps.desktop", "wps", "wps", 2000L)
        };
        WindowTaskMatcher.WindowMatchInput[] x11OneWin = {
            new WindowTaskMatcher.WindowMatchInput(20, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true)
        };
        WindowTaskMatcher.TaskMatchResult mX1 = WindowTaskMatcher.matchWindowsToApps(x11OneWin, x11Apps);
        check(mX1.windowToApp[0] == 1 && !mX1.appHasWindow[0] && mX1.appHasWindow[1] && !mX1.appHasWindow[2],
            "X11 ignores xwayland pid collision, FIFO matches first launch, leaves 2nd launch as background");

        WindowTaskMatcher.WindowMatchInput[] x11TwoWins = {
            new WindowTaskMatcher.WindowMatchInput(20, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true),
            new WindowTaskMatcher.WindowMatchInput(21, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true)
        };
        WindowTaskMatcher.TaskMatchResult mX2 = WindowTaskMatcher.matchWindowsToApps(x11TwoWins, x11Apps);
        check(mX2.windowToApp[0] == 1 && mX2.windowToApp[1] == 2
            && !mX2.appHasWindow[0] && mX2.appHasWindow[1] && mX2.appHasWindow[2],
            "two X11 windows claim two separate launches");

        WindowTaskMatcher.TaskMatchResult mX1MultiWin = WindowTaskMatcher.matchWindowsToApps(x11TwoWins,
            new WindowTaskMatcher.AppMatchInput[]{ x11Apps[1] });
        check(mX1MultiWin.windowToApp[0] == 0 && mX1MultiWin.windowToApp[1] == 0 && mX1MultiWin.appHasWindow[0],
            "single X11 app with two windows links both");

        WindowTaskMatcher.TaskMatchResult mCross = WindowTaskMatcher.matchWindowsToApps(
            new WindowTaskMatcher.WindowMatchInput[]{
                new WindowTaskMatcher.WindowMatchInput(30, "ubuntu", "firefox.desktop", "firefox", 5000, 5000, 5000, false),
                new WindowTaskMatcher.WindowMatchInput(31, "ubuntu", "wps.desktop", "wps", 4000, 4000, 4000, true)
            },
            new WindowTaskMatcher.AppMatchInput[]{
                new WindowTaskMatcher.AppMatchInput(1, 5000, "arch", "firefox.desktop", "firefox", "firefox", 1000L),
                new WindowTaskMatcher.AppMatchInput(2, 5001, "arch", "wps.desktop", "wps", "wps", 1000L)
            });
        check(mCross.windowToApp[0] == -1 && mCross.windowToApp[1] == -1
            && !mCross.appHasWindow[0] && !mCross.appHasWindow[1],
            "cross-instance windows never match apps in another instance");

        WindowTaskMatcher.TaskMatchResult mDaemon = WindowTaskMatcher.matchWindowsToApps(
            new WindowTaskMatcher.WindowMatchInput[]{
                new WindowTaskMatcher.WindowMatchInput(40, "arch", "ghidra.desktop", "ghidra", 9999, 9999, 9999, false)
            },
            new WindowTaskMatcher.AppMatchInput[]{
                new WindowTaskMatcher.AppMatchInput(5, 5555, "arch", "ghidra.desktop", "ghidra", "ghidrarun", 1000L)
            });
        check(mDaemon.windowToApp[0] == 0 && mDaemon.appHasWindow[0], "daemonized Wayland app matched via score");

        /* 6. Force-kill safety guardrails */
        int[] prot = { 4000, 5000, 6000 };
        check(WindowTaskMatcher.canForceKillWindowPid(false, 7777, 1000, prot), "normal Wayland pid allowed");
        check(!WindowTaskMatcher.canForceKillWindowPid(true, 7777, 1000, prot), "X11 direct pid kill always blocked");
        check(!WindowTaskMatcher.canForceKillWindowPid(false, 0, 1000, prot)
            && !WindowTaskMatcher.canForceKillWindowPid(false, 1, 1000, prot)
            && !WindowTaskMatcher.canForceKillWindowPid(false, -1, 1000, prot), "invalid/init pids blocked");
        check(!WindowTaskMatcher.canForceKillWindowPid(false, 1000, 1000, prot), "selfPid blocked");
        check(!WindowTaskMatcher.canForceKillWindowPid(false, 4000, 1000, prot), "xwayland pid blocked");
        check(!WindowTaskMatcher.canForceKillWindowPid(false, 5000, 1000, prot), "shared terminal pid blocked");
        check(!WindowTaskMatcher.canForceKillWindowPid(false, 6000, 1000, prot), "dedicated terminal pid blocked");
        check(!WindowTaskMatcher.canForceKillWindow(true, 4000, 0, 1000, prot),
            "unlinked X11 window cannot force-kill xwayland-satellite");
        check(WindowTaskMatcher.canForceKillWindow(true, 4000, 12, 1000, prot),
            "X11 window linked to RunningApp may stopApp group");
        check(WindowTaskMatcher.canForceKillWindow(false, 7777, 0, 1000, prot),
            "unlinked native Wayland window with safe pid allowed");

        /* 7. Unified active count and UI labels (tested in both zh-CN and en) */
        I18n.initFromDirectory(new File("build/i18n-assets/i18n"), "zh-CN", Locale.SIMPLIFIED_CHINESE);
        check(WindowTaskMatcher.countActiveItems(2, 1, 3) == 6, "sum active items");
        check(WindowTaskMatcher.countActiveItems(-1, 0, 2) == 2, "negative clamped to 0");
        check("5 个运行中".equals(WindowTaskMatcher.formatBannerRunningLabel(2, 5)), "banner with active items");
        check("2 个实例".equals(WindowTaskMatcher.formatBannerRunningLabel(2, 0)), "banner with running instances only");
        check("".equals(WindowTaskMatcher.formatBannerRunningLabel(0, 0)), "banner idle empty");
        check("3 个运行中".equals(WindowTaskMatcher.formatInstanceChipLabel(3, false)), "chip non-zero");
        check("已就绪".equals(WindowTaskMatcher.formatInstanceChipLabel(0, false)), "card chip zero");
        check("0 个运行中".equals(WindowTaskMatcher.formatInstanceChipLabel(0, true)), "hero chip zero");
        check("空闲（无运行中实例）".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(0, 0, 0, 0)),
            "conn status idle");
        check("运行中 · 1 个实例 · 0 个运行中".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "conn status running zero items");
        check("运行中 · 2 个实例 · 3 个窗口 · 1 个终端 · 2 个后台进程".equals(
            WindowTaskMatcher.formatConnectionStatusSubtitle(2, 3, 1, 2)), "conn status itemized");

        I18n.setLanguage("en", Locale.US);
        check("Running · 1 instance · 0 running".equals(WindowTaskMatcher.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "en conn status singular");
        check("Running · 2 instances · 3 windows · 1 terminal · 2 background processes".equals(
            WindowTaskMatcher.formatConnectionStatusSubtitle(2, 3, 1, 2)), "en conn status itemized");

        /* 8. Multi-Resume FocusStack lifecycle & focus sync */
        WindowTaskMatcher.FocusStack<String[]> stack = new WindowTaskMatcher.FocusStack<>();
        String[] actA = { "A", "alive" };
        String[] actB = { "B", "alive" };
        String[] actC = { "C", "alive" };
        java.util.function.Predicate<String[]> alive = a -> a != null && "alive".equals(a[1]);

        check(stack.top(alive) == null && stack.size(alive) == 0, "focusStack initially empty");
        stack.onResumed(actA, alive);
        check(stack.top(alive) == actA && stack.size(alive) == 1, "resume A -> top A");
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB && stack.size(alive) == 2, "multi-resume A+B -> top B");

        /* Close/pause B -> falls back to A without emptying stack */
        check(!stack.onPaused(actB, alive), "pausing B leaves A active");
        check(stack.top(alive) == actA && stack.size(alive) == 1, "after closing B -> top falls back to A");

        /* Re-resume B, focus A without pausing B -> A promoted to top */
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB, "re-resume B -> top B");
        check(stack.onFocused(actA, alive), "focus resumed A returns true");
        check(stack.top(alive) == actA && stack.size(alive) == 2, "focus A promotes A above B");

        /* Stray focus on non-resumed C is ignored */
        check(!stack.onFocused(actC, alive), "focus non-resumed C returns false");
        check(stack.top(alive) == actA && stack.size(alive) == 2, "stray focus leaves stack intact");

        /* Duplicate resume moves to top without duplicating */
        stack.onResumed(actB, alive);
        check(stack.top(alive) == actB && stack.size(alive) == 2, "duplicate resume deduplicates");

        /* Finishing/destroyed ref automatically pruned */
        actB[1] = "finishing";
        check(stack.top(alive) == actA && stack.size(alive) == 1, "finishing B pruned -> falls back to A");

        /* Close remaining A -> stack empties and top returns null */
        check(stack.onPaused(actA, alive), "pausing last activity A empties stack");
        check(stack.top(alive) == null && stack.size(alive) == 0, "close all -> null");

        /* 9. BAL transition grace delay during brief onPause -> onResume window launch gaps */
        long grace = WindowTaskMatcher.BAL_TRANSITION_GRACE_MS;
        check(grace > 0L, "BAL_TRANSITION_GRACE_MS positive");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 1000L, grace) == grace - 9L,
            "in-flight launch 9ms ago returns remaining grace");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L, 1000L, grace) == grace,
            "in-flight launch at exact launch timestamp returns full grace");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 995L, 1000L, grace) == 0L,
            "negative elapsed returns 0 (no deferral on invalid timestamp)");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L + grace, 1000L, grace) == 0L,
            "elapsed == grace returns 0 (no further deferral)");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1000L + grace + 50L, 1000L, grace) == 0L,
            "elapsed > grace returns 0");
        check(WindowTaskMatcher.balTransitionDelayMs(false, 1009L, 1000L, grace) == 0L,
            "no in-flight launch returns 0 immediately");
        check(WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 0L, grace) == 0L
            && WindowTaskMatcher.balTransitionDelayMs(true, 1009L, -5L, grace) == 0L
            && WindowTaskMatcher.balTransitionDelayMs(true, 1009L, 1000L, 0L) == 0L,
            "non-positive lastLaunch or grace returns 0");

        System.out.println("WindowTaskMatcherTest: " + passed + " checks passed");
    }
}
