package today.honkai.oronix;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class DesktopLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        /* 1. Multi-section .desktop must stop at [Desktop Action ...] and prefer zh_CN */
        String ff = "[Desktop Entry]\n"
            + "Type=Application\n"
            + "Name=Firefox\n"
            + "Name[zh_CN]=火狐浏览器\n"
            + "Exec=/usr/lib/firefox/firefox %u\n"
            + "Icon=firefox\n"
            + "StartupWMClass=firefox\n"
            + "Terminal=false\n"
            + "[Desktop Action new-window]\n"
            + "Name=New Window\n"
            + "Exec=/usr/lib/firefox/firefox --new-window %u\n";
        DesktopLogic.ParsedEntry e = DesktopLogic.parseDesktopEntry(ff, Locale.SIMPLIFIED_CHINESE);
        check(e != null, "firefox parsed");
        check("火狐浏览器".equals(e.name), "localized zh_CN name: " + e.name);
        check("/usr/lib/firefox/firefox".equals(e.execClean), "stripped %u: " + e.execClean);
        check("firefox".equals(e.execBase), "execBase: " + e.execBase);
        check(!e.terminal && !e.noDisplay, "flags");

        /* 2. mpv trailing -- and quoted field codes */
        String mpv = "[Desktop Entry]\nType=Application\nName=mpv\nExec=mpv --player-operation-mode=pseudo-gui -- %U\n";
        DesktopLogic.ParsedEntry me = DesktopLogic.parseDesktopEntry(mpv, Locale.US);
        check("mpv --player-operation-mode=pseudo-gui --".equals(me.execClean), "mpv exec: " + me.execClean);
        String mpvScript = DesktopLogic.buildLaunchScript(
            me.execClean, me.execBase, "mpv", "mpv.desktop", "", true, true, true, "--fs", "FOO=a'b\n1BAD=x\n");
        check(mpvScript.contains("export GLYCIN_DISABLE_SANDBOX='i-know-the-risks'"), "glycin set");
        check(mpvScript.contains("export ELECTRON_DISABLE_SANDBOX=1"), "electron sandbox env set when compatSandbox on");
        check(mpvScript.contains("export QTWEBENGINE_DISABLE_SANDBOX=1"), "qtwebengine sandbox env set when compatSandbox on");
        check(mpvScript.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1"), "webkit sandbox env set when compatSandbox on");
        check(mpvScript.contains("export ORONIX_NO_SANDBOX=1"), "oronix no-sandbox env set when compatSandbox on");
        check(!mpvScript.contains("MOZ_DISABLE"), "mpv has no moz flags");
        check(mpvScript.contains("export FOO='a'\\''b'"), "quoted env: " + mpvScript);
        check(!mpvScript.contains("1BAD"), "invalid env key ignored");
        check(mpvScript.endsWith("exec mpv --player-operation-mode=pseudo-gui --fs --"), "arg before --: " + mpvScript);

        /* 3. Firefox sandbox enabled vs disabled, glycin override off */
        String ffOn = DesktopLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, false, true, "", "");
        check(ffOn.contains("unset GLYCIN_DISABLE_SANDBOX"), "glycin unset override");
        check(ffOn.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice");
        check(ffOn.contains("MOZ_WEBRENDER"), "firefox enables webrender under zink");
        check(ffOn.contains("MOZ_DISABLE_CONTENT_SANDBOX=1"), "moz sandbox disabled");
        String ffOff = DesktopLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, true, false, "", "");
        check(ffOff.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice even with sandbox");
        check(!ffOff.contains("export MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox not exported");
        check(ffOff.contains("unset MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox unset override");
        check(!ffOff.contains("export ELECTRON_DISABLE_SANDBOX"), "electron sandbox env not exported when off");
        check(ffOff.contains("unset ELECTRON_DISABLE_SANDBOX"), "electron sandbox env unset override");
        check(ffOff.contains("QTWEBENGINE_DISABLE_SANDBOX") && !ffOff.contains("export QTWEBENGINE_DISABLE_SANDBOX"), "qtwebengine unset override");
        check(ffOff.contains("WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS") && !ffOff.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS"), "webkit unset override");
        check(ffOff.contains("ORONIX_NO_SANDBOX") && !ffOff.contains("export ORONIX_NO_SANDBOX"), "oronix no-sandbox unset override");
        String profBoth = DesktopLogic.buildCompatProfile(true, true);
        check(profBoth.contains("export GLYCIN_DISABLE_SANDBOX=i-know-the-risks"), "profile glycin");
        check(profBoth.contains("export MOZ_DISABLE_CONTENT_SANDBOX=1"), "profile moz content");
        check(profBoth.contains("export MOZ_DISABLE_GPU_SANDBOX=1"), "profile moz gpu");
        check(profBoth.contains("export ELECTRON_DISABLE_SANDBOX=1"), "profile electron sandbox");
        check(profBoth.contains("export QTWEBENGINE_DISABLE_SANDBOX=1"), "profile qtwebengine sandbox");
        check(profBoth.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1"), "profile webkit sandbox");
        check(profBoth.contains("export ORONIX_NO_SANDBOX=1"), "profile oronix no-sandbox");
        check(DesktopLogic.buildCompatProfile(false, false).isEmpty(), "profile empty when both off");
        check(!DesktopLogic.buildCompatProfile(true, false).contains("MOZ_DISABLE"), "profile glycin only");
        check(!DesktopLogic.buildCompatProfile(true, false).contains("ELECTRON_DISABLE_SANDBOX"), "profile no electron when off");
        check(!DesktopLogic.buildCompatProfile(true, false).contains("ORONIX_NO_SANDBOX"), "profile no oronix no-sandbox when off");

        /* 4. VS Code / Electron recipe + quoted %F + env prefix + quote-safe stripFieldCodes */
        String stripped = DesktopLogic.stripFieldCodes("env FOO=1 \"/opt/code/code\" \"%F\" %%");
        check("env FOO=1 \"/opt/code/code\" %".equals(stripped), "quoted field strip: " + stripped);
        check("wine \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"".equals(
                DesktopLogic.stripFieldCodes("  wine   \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"   \"%F\"  '%u'  ")),
            "stripFieldCodes preserves spaces inside quotes and strips standalone quoted field codes");
        String shWithQuotedPct = "sh -c 'echo \"%f\"   \"a  b\"'";
        check(shWithQuotedPct.equals(DesktopLogic.stripFieldCodes(shWithQuotedPct)),
            "stripFieldCodes preserves quoted %f and multiple spaces inside single-quoted shell script");
        check("code".equals(DesktopLogic.extractExecBase(stripped)), "env execBase");
        String vsScript = DesktopLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "/root/proj", true, true, true, "", "");
        check(vsScript.contains("--ozone-platform=wayland"), "electron wayland");
        check(vsScript.contains("--wayland-text-input-version=3"), "electron text-input v3");
        check(vsScript.contains("--use-gl=angle --use-angle=vulkan"), "electron angle vulkan");
        check(vsScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"), "electron checks both VK_DRIVER_FILES and VK_ICD_FILENAMES");
        check(!vsScript.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "electron keeps EGLDevice for ANGLE");
        String vsSw = DesktopLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "", true, true, true, "--disable-gpu", "");
        check(!vsSw.contains("--use-angle=vulkan"), "electron respects --disable-gpu");
        check(vsScript.contains("--no-sandbox"), "electron no-sandbox");
        check(vsScript.contains("--user-data-dir=/root/.config/Code"), "vscode user-data-dir");
        check(vsScript.contains("cd '/root/proj'"), "workdir");
        String vsExec = DesktopLogic.extractExecLine(vsScript, "fallback");
        check(vsExec.startsWith("/usr/bin/code ") && vsExec.contains("--no-sandbox") && !vsExec.contains("export "),
            "extractExecLine returns command without env: " + vsExec);
        check("fallback".equals(DesktopLogic.extractExecLine("echo hi", "fallback")), "extractExecLine fallback");

        /* 4a. Auto-detected Electron helpers, recipe overload, and X11/ozone escape hatch */
        check("/opt/My App/app".equals(DesktopLogic.extractExecCmd("env -u FOO BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecCmd quoted path with spaces");
        check("app".equals(DesktopLogic.extractExecBase("env BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecBase quoted path");
        check(DesktopLogic.isElectronBinaryName("electron") && DesktopLogic.isElectronBinaryName("Chromium")
            && !DesktopLogic.isElectronBinaryName("winc"), "electron binary names");
        String qqWrap = "#! /nix/store/bash/bin/bash -e\n"
            + "exec -a \"$0\" \"/nix/store/h-qq/opt/QQ/qq\" ${NIXOS_OZONE_WL:+--ozone-platform=wayland} \"$@\"\n";
        check(DesktopLogic.hasElectronWrapperHint(qqWrap), "qq wrapper NIXOS_OZONE_WL hint");
        check("/nix/store/h-qq/opt/QQ/qq".equals(DesktopLogic.extractWrapperExecTarget(qqWrap)), "qq exec target");
        String paseoWrap = "#!/bin/sh\nexec \"/nix/store/h-electron-35/bin/electron\" /nix/store/h-paseo/app \"$@\"\n";
        check(DesktopLogic.hasElectronWrapperHint(paseoWrap), "electron bin hint");
        check("/nix/store/h-electron-35/bin/electron".equals(DesktopLogic.extractWrapperExecTarget(paseoWrap)), "paseo exec target");
        check(!DesktopLogic.hasElectronWrapperHint("#!/bin/sh\nexec /usr/bin/electronics \"$@\"\n"), "no partial bin/electron match");
        check(!DesktopLogic.hasElectronWrapperHint("#!/bin/sh\nexport MY_NIXOS_OZONE_WL_X=1\n"), "no partial env hint match");
        check("".equals(DesktopLogic.extractWrapperExecTarget("#!/bin/sh\nexec \"$VAR/bin/app\"\n")), "rejects var exec target");
        check("".equals(DesktopLogic.extractWrapperExecTarget("not a script\nexec /bin/electron\n")), "requires shebang");
        String qqScript = DesktopLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopLogic.RECIPE_ELECTRON, "", true, true, true, "", "");
        check(qqScript.contains("--ozone-platform=wayland") && qqScript.contains("--no-sandbox"),
            "explicit recipe overload applies electron args");
        check(!qqScript.contains("--user-data-dir"), "non-vscode electron has no vscode user-data-dir");
        String qqHintOnly = DesktopLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform-hint=auto", "");
        check(qqHintOnly.contains("--ozone-platform=wayland"), "ozone-platform-hint does not mask --ozone-platform");
        String qqX11Arg = DesktopLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform=x11", "");
        check(!qqX11Arg.contains("--ozone-platform=wayland") && !qqX11Arg.contains("--use-angle=vulkan")
            && qqX11Arg.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER") && qqX11Arg.contains("--no-sandbox"),
            "electron --ozone-platform=x11 skips wayland/angle and strips zink");
        String qqX11Env = DesktopLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopLogic.RECIPE_ELECTRON, "", true, true, false, "", "ELECTRON_OZONE_PLATFORM_HINT=x11\n");
        check(!qqX11Env.contains("--ozone-platform=wayland") && !qqX11Env.contains("--no-sandbox")
            && qqX11Env.contains("unset ELECTRON_DISABLE_SANDBOX")
            && qqX11Env.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "electron x11 env skips wayland and honors compatSandbox=false");

        /* 4a2. Paseo desktop routes Chromium flags via PASEO_ELECTRON_FLAGS instead of CLI argv */
        check(DesktopLogic.matchRecipe("paseo-desktop", "Paseo", "Paseo.desktop") == DesktopLogic.RECIPE_ELECTRON,
            "paseo-desktop matches electron recipe");
        check(DesktopLogic.matchRecipe("paseo", "", "paseo") == DesktopLogic.RECIPE_NONE,
            "bare paseo CLI does not match electron recipe");
        String paseoScript = DesktopLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "", "");
        String paseoExec = DesktopLogic.extractExecLine(paseoScript, "");
        check("paseo-desktop --no-sandbox".equals(paseoExec),
            "paseo keeps only --no-sandbox on argv: " + paseoExec);
        check(paseoScript.contains("export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:-$ORONIX_PASEO_FLAGS}\"")
            && paseoScript.contains("--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3")
            && paseoScript.contains("--use-gl=angle --use-angle=vulkan")
            && paseoScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"),
            "paseo exports Wayland/IME/ANGLE flags via PASEO_ELECTRON_FLAGS and checks both VK env vars");
        String paseoNoSb = DesktopLogic.buildLaunchScript(
            "paseo", "paseo", "Paseo", "Paseo.desktop", DesktopLogic.RECIPE_ELECTRON, "", false, true, false, "", "");
        check("paseo".equals(DesktopLogic.extractExecLine(paseoNoSb, "")),
            "paseo without compatSandbox appends no argv");
        String paseoX11 = DesktopLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "",
            "PASEO_ELECTRON_FLAGS=--ozone-platform=x11\n");
        check(!paseoX11.contains("ORONIX_PASEO_FLAGS")
            && paseoX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "paseo x11 env skips wayland/angle and strips zink");

        /* 4b. Zed recipe: ZED_ALLOW_ROOT only when fakeRoot, --foreground without duplication */
        String zedRoot = DesktopLogic.buildLaunchScript(
            "/opt/zed/bin/zed", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", true, true, true, "", "");
        check(zedRoot.contains("ZED_ALLOW_ROOT"), "zed fakeRoot env");
        check(zedRoot.contains("--foreground"), "zed foreground");
        String zedUser = DesktopLogic.buildLaunchScript(
            "/opt/zed/bin/zed --foreground", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", false, true, true, "", "");
        check(!zedUser.contains("ZED_ALLOW_ROOT"), "zed no root env when !fakeRoot");
        check(zedUser.indexOf("--foreground") == zedUser.lastIndexOf("--foreground"), "zed no dup foreground");
        check(zedUser.contains("QT_QPA_PLATFORM=\"${QT_QPA_PLATFORM:-wayland;xcb}\""), "qt wayland;xcb fallback");
        check(!zedUser.contains("unset MESA_LOADER_DRIVER_OVERRIDE"), "wayland app keeps zink");

        /* 4c. Pure X11 recipe (WPS) and explicit X11 extraEnv unset Zink while keeping LD_PRELOAD intact (Fix A) */
        check(DesktopLogic.matchRecipe("wps", "wpsoffice", "wps-office-prometheus.desktop") == DesktopLogic.RECIPE_X11, "wps recipe");
        check(DesktopLogic.matchRecipe("et", "et", "wps-office-et.desktop") == DesktopLogic.RECIPE_X11, "et recipe");
        String wpsScript = DesktopLogic.buildLaunchScript(
            "/usr/bin/wps", "wps", "wpsoffice", "wps-office-prometheus.desktop", "", true, true, true, "", "");
        check(wpsScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "wps unsets zink");
        check(!wpsScript.contains("LD_PRELOAD") && !wpsScript.contains(DesktopLogic.ZINK_SHIM_GUEST),
            "Fix A: wps keeps LD_PRELOAD intact for KGSL VK_KHR_display filter");
        String x11Override = DesktopLogic.buildLaunchScript(
            "/usr/bin/ristretto", "ristretto", "Ristretto", "org.xfce.ristretto.desktop",
            "", true, true, true, "", "GDK_BACKEND=x11\nMESA_LOADER_DRIVER_OVERRIDE=llvmpipe\n");
        check(x11Override.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "forced x11 unsets zink");
        check(!x11Override.contains("LD_PRELOAD") && !x11Override.contains(DesktopLogic.ZINK_SHIM_GUEST),
            "Fix A: forced x11 keeps LD_PRELOAD intact");
        check(x11Override.indexOf("unset MESA_LOADER_DRIVER_OVERRIDE") < x11Override.indexOf("export MESA_LOADER_DRIVER_OVERRIDE='llvmpipe'"),
            "extraEnv overrides zink unset");

        /* 5. Symlink resolution clamped inside rootfs & loop protection */
        Map<String, String> links = new HashMap<>();
        links.put("/root/.nix-profile", "/nix/var/nix/profiles/per-user/root/profile");
        links.put("/nix/var/nix/profiles/per-user/root/profile/share/applications/a.desktop",
            "../../../../../../../../../nix/store/hash-a/share/applications/a.desktop");
        links.put("/nix/store/hash-a/share/applications/b.desktop",
            "/nix/store/hash-b/share/applications/b.desktop");
        links.put("/loop-a", "/loop-b");
        links.put("/loop-b", "/loop-a");
        links.put("/escape", "../../../../etc/passwd");

        String r1 = DesktopLogic.resolveVirtualPath("/root/.nix-profile/share/applications/a.desktop", links::get);
        check("/nix/store/hash-a/share/applications/a.desktop".equals(r1), "nix symlink: " + r1);
        String r1b = DesktopLogic.resolveVirtualPath("/nix/store/hash-a/share/applications/b.desktop", links::get);
        check("/nix/store/hash-b/share/applications/b.desktop".equals(r1b), "nix abs symlink: " + r1b);
        String r2 = DesktopLogic.resolveVirtualPath("/loop-a", links::get);
        check(r2 == null, "loop detected");
        String r3 = DesktopLogic.resolveVirtualPath("/escape", links::get);
        check("/etc/passwd".equals(r3), "clamped to virtual root: " + r3);

        /* 6. Existing window matching for single-instance relaunch */
        int sKey = DesktopLogic.matchWindowScore("archarm", "wps-office-wps.desktop", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sExact = DesktopLogic.matchWindowScore("archarm", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sTerm = DesktopLogic.matchWindowScore("", "", "wps",
            "archarm", "wps-office-wps.desktop", "wps", "wps");
        int sSuffix = DesktopLogic.matchWindowScore("archarm", "", "org.mozilla.firefox",
            "archarm", "firefox.desktop", "firefox", "firefox");
        int sKeySuffix = DesktopLogic.matchWindowScore("archarm", "", "firefox",
            "archarm", "org.mozilla.firefox.desktop", "", "");
        check(sKey > sExact && sExact > sTerm && sTerm > sSuffix && sSuffix > 0 && sKeySuffix > 0,
            "score order: " + sKey + "," + sExact + "," + sTerm + "," + sSuffix + "," + sKeySuffix);
        check(DesktopLogic.matchWindowScore("archarm", "ghidra.desktop", "",
            "archarm", "ghidra.desktop", "", "ghidrarun") > 0, "appKey fallback when appId empty");
        check(DesktopLogic.matchWindowScore("ubuntu", "firefox.desktop", "firefox",
            "archarm", "firefox.desktop", "firefox", "firefox") == 0, "cross-instance isolated");
        check(DesktopLogic.matchWindowScore("archarm", "wps-office-pdf.desktop", "wpspdf",
            "archarm", "wps-office-wps.desktop", "wps", "wps") == 0, "no substring false match");

        /* 7. Topmost child lookup for xdg_toplevel.set_parent */
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2}, new int[]{0, 1}, new long[]{10, 2}, 2) == 2,
            "direct child wins even with smaller seq than parent");
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{10, 9, 1}, 3) == 3,
            "descends full chain");
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 3,
            "picks most recently active direct child");
        check(DesktopLogic.topmostChildWindow(2, new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 2}, new long[]{1, 2, 8, 9}, 4) == 4,
            "descends from sibling without jumping across");
        check(DesktopLogic.topmostChildWindow(3, new int[]{1, 2, 3}, new int[]{0, 1, 1}, new long[]{1, 2, 8}, 3) == 0,
            "leaf returns 0");
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 1, 2}, new long[]{1, 2, 3}, 0) == 0,
            "empty returns 0");
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{3, 1, 2}, new long[]{1, 2, 3}, 3) == 3,
            "cycle terminates safely");
        check(DesktopLogic.topmostChildWindow(1, new int[]{1, 2, 3}, new int[]{0, 3, 2}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected cycle ignored");

        /* 7b. Selective modal-edge traversal for xdg-dialog-v1 3-state Z-order */
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 0,
            "A -> B(non-modal) -> C(modal of B) must NOT lift C when selecting A");
        check(DesktopLogic.topmostLiftableChildWindow(2,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, false, true}, new long[]{1, 2, 3}, 3) == 3,
            "A -> B(non-modal) -> C(modal of B) DOES lift C when selecting B");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, true}, new long[]{10, 5, 1}, 3) == 3,
            "A -> B(modal) -> C(modal) lifts through full modal chain to C");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, new boolean[]{false, true, false}, new long[]{10, 5, 99}, 3) == 2,
            "A -> B(modal) -> C(non-modal) stops at B");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4, 5}, new int[]{0, 1, 1, 2, 3},
                new boolean[]{false, false, true, true, true}, new long[]{1, 100, 5, 200, 2}, 5) == 5,
            "skips higher-seq non-modal sibling B->D and follows modal sibling C->E");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3, 4}, new int[]{0, 1, 1, 3},
                new boolean[]{false, true, true, false}, new long[]{1, 5, 10, 50}, 4) == 3,
            "picks higher-seq modal sibling C and stops before non-modal child D");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 3,
            "liftable cycle terminates safely");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{3, 1, 2}, new boolean[]{true, true, false}, new long[]{1, 2, 3}, 3) == 2,
            "mixed cycle stops before non-liftable edge");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 3, 2}, new boolean[]{true, true, true}, new long[]{1, 2, 3}, 3) == 0,
            "disconnected liftable cycle ignored");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{1, 2}, new boolean[]{true, true}, new long[]{10, 20}, 2) == 0,
            "self-parent edges ignored");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{false, false}, new long[]{1, 2}, 2) == 0,
            "all non-liftable returns 0");
        check(DesktopLogic.topmostLiftableChildWindow(1,
                new int[]{1, 2, 3}, new int[]{0, 1, 2}, null, new long[]{1, 2, 3}, 3) == 3,
            "null liftable matches topmostChildWindow");
        check(DesktopLogic.topmostLiftableChildWindow(0,
                new int[]{1, 2}, new int[]{0, 1}, new boolean[]{true, true}, new long[]{1, 2}, 2) == 0,
            "non-positive rootId returns 0");

        /* 8. US-ASCII to evdev mapping matching MIN_XKB_KEYMAP */
        java.util.HashSet<Integer> seenKeys = new java.util.HashSet<>();
        for (char ch = 0x20; ch <= 0x7E; ch++) {
            int code = DesktopLogic.asciiToEvdev(ch);
            check(code != 0 && (code & 0xFF) > 0, "printable ASCII mapped: " + ch);
            check(seenKeys.add(code), "unique (evdev, shift) for: " + ch);
        }
        check(seenKeys.size() == 95, "all 95 printable ASCII chars mapped");
        check(DesktopLogic.asciiToEvdev('a') == 30, "a -> 30");
        check(DesktopLogic.asciiToEvdev('A') == (30 | 0x100), "A -> shift+30");
        check(DesktopLogic.asciiToEvdev('!') == (2 | 0x100), "! -> shift+2");
        check(DesktopLogic.asciiToEvdev('~') == (41 | 0x100), "~ -> shift+41");
        check(DesktopLogic.asciiToEvdev('|') == (43 | 0x100), "| -> shift+43");
        check(DesktopLogic.asciiToEvdev('\n') == 28 && DesktopLogic.asciiToEvdev('\r') == 28, "enter -> 28");
        check(DesktopLogic.asciiToEvdev('\t') == 15 && DesktopLogic.asciiToEvdev('\b') == 14, "tab/bs");
        check(DesktopLogic.asciiToEvdev((char) 0x7f) == 111, "del -> 111");
        check(DesktopLogic.asciiToEvdev('\0') == 0 && DesktopLogic.asciiToEvdev('中') == 0, "unmapped -> 0");

        /* 9. Scale and orientation override helpers */
        check(DesktopLogic.clampScale120(0) == 0 && DesktopLogic.clampScale120(-50) == 0, "unset scale stays 0");
        check(DesktopLogic.clampScale120(60) == 120, "scale floor 1.0x");
        check(DesktopLogic.clampScale120(240) == 240 && DesktopLogic.clampScale120(480) == 480, "valid scale preserved");
        check(DesktopLogic.clampScale120(999) == 720, "scale ceiling 6.0x");
        check(DesktopLogic.formatScale(120).equals("1.0×"), "format 1.0x");
        check(DesktopLogic.formatScale(150).equals("1.25×"), "format 1.25x");
        check(DesktopLogic.formatScale(210).equals("1.75×"), "format 1.75x");
        check(DesktopLogic.formatScale(300).equals("2.5×"), "format 2.5x");
        check(DesktopLogic.normalizeOrientation("landscape").equals("landscape"), "orient landscape");
        check(DesktopLogic.normalizeOrientation("portrait").equals("portrait"), "orient portrait");
        check(DesktopLogic.normalizeOrientation("auto").isEmpty() && DesktopLogic.normalizeOrientation(null).isEmpty(),
            "orient unknown -> empty");
        check(DesktopLogic.formatLogicalPreview(1440, 3168, 240, "landscape").contains("1584×720"),
            "preview 2.0x landscape on OnePlus 12");
        check(DesktopLogic.formatLogicalPreview(1440, 3168, 480, "portrait").contains("360×792"),
            "preview 4.0x portrait on OnePlus 12");
        check(DesktopLogic.formatLogicalPreview(1440, 3168, 300, "").contains("576×1267")
            && DesktopLogic.formatLogicalPreview(1440, 3168, 300, "").contains("1267×576"),
            "preview 2.5x both orientations");

        /* 10. Locale (LANG) sanitization and profile builder */
        check(DesktopLogic.sanitizeLang("zh_CN.UTF-8").equals("zh_CN.UTF-8"), "valid zh_CN.UTF-8");
        check(DesktopLogic.sanitizeLang("  LANG=C.UTF-8 ").equals("C.UTF-8"), "strips LANG= prefix");
        check(DesktopLogic.sanitizeLang("sr_RS@latin").equals("sr_RS@latin"), "allows @modifier");
        check(DesktopLogic.sanitizeLang("").isEmpty() && DesktopLogic.sanitizeLang(null).isEmpty(), "empty lang");
        check(DesktopLogic.sanitizeLang("zh_CN;id").isEmpty() && DesktopLogic.sanitizeLang("a b").isEmpty()
            && DesktopLogic.sanitizeLang("1bad").isEmpty() && DesktopLogic.sanitizeLang("a'b").isEmpty(),
            "rejects unsafe lang values");
        check(DesktopLogic.buildLocaleProfile("zh_CN.UTF-8").equals("export LANG='zh_CN.UTF-8'\n"), "locale profile");
        check(DesktopLogic.buildLocaleProfile("bad;cmd").isEmpty(), "invalid locale profile empty");
        String defLoc = DesktopLogic.buildDefaultLocaleProfile("/root/.local/state/oronix/runtime");
        check(defLoc.contains("export LANG='en_US.UTF-8'") && defLoc.contains("export LANG='C.UTF-8'")
            && defLoc.contains("locale-archive"), "default locale profile uses en_US.UTF-8 with C.UTF-8 fallback");
        String msScript = DesktopLogic.buildLaunchScript("mscore", "mscore", "MuseScore4",
            "org.musescore.MuseScore.desktop", "", true, true, true, "", "");
        check(msScript.contains("MU_QT_QPA_PLATFORM=\"${MU_QT_QPA_PLATFORM:-wayland;xcb}\""),
            "exports MU_QT_QPA_PLATFORM for MuseScore");

        /* 11. X11 Unicode/CJK IME wire helpers */
        check(!DesktopLogic.containsNonAscii("hello 123!~") && !DesktopLogic.containsNonAscii(""), "ascii only");
        check(DesktopLogic.containsNonAscii("你好") && DesktopLogic.containsNonAscii("a，b"), "detects non-ascii");
        check(DesktopLogic.x11KeysymForCodePoint('A') == 0x41, "latin1 ascii keysym");
        check(DesktopLogic.x11KeysymForCodePoint(0x00e9) == 0x00e9, "latin1 accented keysym");
        check(DesktopLogic.x11KeysymForCodePoint('你') == 0x01004f60, "cjk unicode keysym");
        check(DesktopLogic.x11KeysymForCodePoint(0x1f600) == 0x0101f600, "supplementary emoji keysym");
        check(DesktopLogic.x11KeysymForCodePoint('\n') == 0 && DesktopLogic.x11KeysymForCodePoint(0x7f) == 0, "control chars return 0");
        byte[] qx = DesktopLogic.x11QueryExtension("XTEST");
        check(qx.length == 16 && qx[0] == 98 && qx[2] == 4 && qx[4] == 5 && qx[8] == 'X' && qx[12] == 'T' && qx[15] == 0,
            "QueryExtension 4-byte padded packet");
        byte[] ckm = DesktopLogic.x11ChangeKeyboardMapping(200, new int[]{ 0x01004f60, 0x0100597d }, 0, 2);
        check(ckm.length == 16 && ckm[0] == 100 && ckm[1] == 2 && ckm[2] == 4 && (ckm[4] & 0xff) == 200 && ckm[5] == 1
            && (ckm[8] & 0xff) == 0x60 && (ckm[9] & 0xff) == 0x4f && ckm[10] == 0 && ckm[11] == 1,
            "ChangeKeyboardMapping little-endian packet");
        byte[] xt = DesktopLogic.x11TestKeyEvent(132, true, 200);
        check(xt.length == 36 && (xt[0] & 0xff) == 132 && xt[1] == 2 && xt[2] == 9 && xt[4] == 2 && (xt[5] & 0xff) == 200,
            "XTestFakeInput KeyPress packet");
        byte[] nkn = DesktopLogic.x11SendXkbNewKeyboardNotify(0x01400004, 85, 3, 8, 255);
        check(nkn.length == 44 && nkn[0] == 25 && nkn[2] == 11 && nkn[4] == 4 && nkn[7] == 1
            && (nkn[12] & 0xff) == 85 && nkn[13] == 0 && nkn[20] == 3 && (nkn[23] & 0xff) == 255 && nkn[28] == 7,
            "SendEvent XkbNewKeyboardNotify packet");

        /* 12. Username sanitization and passwd/group entry upsert */
        check("user".equals(DesktopLogic.sanitizeUsername("user")), "default user valid");
        check("alice_1-2".equals(DesktopLogic.sanitizeUsername("  alice_1-2 ")), "trims valid username");
        check("_dev".equals(DesktopLogic.sanitizeUsername("_dev")), "leading underscore valid");
        check(DesktopLogic.sanitizeUsername("root").isEmpty()
            && DesktopLogic.sanitizeUsername("nobody").isEmpty()
            && DesktopLogic.sanitizeUsername("users").isEmpty()
            && DesktopLogic.sanitizeUsername("1bad").isEmpty()
            && DesktopLogic.sanitizeUsername("Alice").isEmpty()
            && DesktopLogic.sanitizeUsername("a/b").isEmpty()
            && DesktopLogic.sanitizeUsername("a:b").isEmpty()
            && DesktopLogic.sanitizeUsername("").isEmpty()
            && DesktopLogic.sanitizeUsername(null).isEmpty()
            && DesktopLogic.sanitizeUsername("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").isEmpty(),
            "rejects reserved, empty, malformed, and >32-char usernames");
        String pw0 = "root:x:0:0:root:/root:/bin/sh\nnobody:x:65534:65534:nobody:/:/sbin/nologin\n";
        String pw1 = DesktopLogic.upsertIdEntry(pw0, "user", 10234, "user:x:10234:10234::/home/user:/bin/bash");
        check(pw1 != null && pw1.equals(pw0 + "user:x:10234:10234::/home/user:/bin/bash\n"), "append new user");
        String pw2 = DesktopLogic.upsertIdEntry(pw1, "alice", 10234, "alice:x:10234:10234::/home/alice:/bin/bash");
        check(pw2 != null && pw2.equals(pw0 + "alice:x:10234:10234::/home/alice:/bin/bash\n"), "rename replaces matching UID");
        String pw3 = DesktopLogic.upsertIdEntry(pw2, "alice", 10287, "alice:x:10287:10287::/home/alice:/bin/zsh");
        check(pw3 != null && pw3.equals(pw0 + "alice:x:10287:10287::/home/alice:/bin/zsh\n"), "updates app-UID after reinstall");
        check(DesktopLogic.upsertIdEntry(pw3, "nobody", 10287, "nobody:x:10287:10287::/home/nobody:/bin/sh") == null,
            "rejects conflict with system UID even after replacing UID line");
        String pwCustom = "user:x:10234:10234::/home/user:/bin/sh\nmyservice:x:500:500::/:/sbin/nologin\n";
        check(DesktopLogic.upsertIdEntry(pwCustom, "myservice", 10234, "myservice:x:10234:10234::/home/myservice:/bin/sh") == null,
            "rejects conflict with custom low-UID entry");
        check(DesktopLogic.upsertIdEntry("", "user", 0, "user:x:0:0::/home/user:/bin/sh") == null, "rejects uid 0");
        check("user:x:10234:\n".equals(DesktopLogic.upsertIdEntry("", "user", 10234, "user:x:10234:")), "append on empty group");

        /* 13. Per-app recipe override, forced X11 env, status bar mode, and cutout threshold */
        check("none".equals(DesktopLogic.normalizeRecipeOverride("none"))
            && "electron".equals(DesktopLogic.normalizeRecipeOverride("electron"))
            && "firefox".equals(DesktopLogic.normalizeRecipeOverride("firefox"))
            && "zed".equals(DesktopLogic.normalizeRecipeOverride("zed"))
            && "x11".equals(DesktopLogic.normalizeRecipeOverride("x11"))
            && "wine".equals(DesktopLogic.normalizeRecipeOverride("wine"))
            && DesktopLogic.normalizeRecipeOverride("bogus").isEmpty()
            && DesktopLogic.normalizeRecipeOverride(null).isEmpty(), "normalizeRecipeOverride");
        check(DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_ELECTRON, "") == DesktopLogic.RECIPE_ELECTRON
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_ELECTRON, "none") == DesktopLogic.RECIPE_NONE
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_NONE, "electron") == DesktopLogic.RECIPE_ELECTRON
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_NONE, "firefox") == DesktopLogic.RECIPE_FIREFOX
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_NONE, "zed") == DesktopLogic.RECIPE_ZED
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_ELECTRON, "x11") == DesktopLogic.RECIPE_X11
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_NONE, "wine") == DesktopLogic.RECIPE_WINE
            && DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_WINE, "none") == DesktopLogic.RECIPE_NONE,
            "resolveRecipe overrides");
        String disabledPaseo = DesktopLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop",
            DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_ELECTRON, "none"), "", false, true, true, "", "");
        check("paseo-desktop".equals(DesktopLogic.extractExecLine(disabledPaseo, ""))
            && !disabledPaseo.contains("PASEO_ELECTRON_FLAGS"), "disabled recipe strips paseo flags");
        String forcedX11 = DesktopLogic.buildLaunchScript(
            "code", "code", "Code", "code.desktop",
            DesktopLogic.resolveRecipe(DesktopLogic.RECIPE_ELECTRON, "x11"), "", false, true, true, "", "GDK_BACKEND=wayland\n");
        check(forcedX11.contains("export GDK_BACKEND='x11'")
            && forcedX11.contains("export QT_QPA_PLATFORM='xcb'")
            && forcedX11.contains("export ELECTRON_OZONE_PLATFORM_HINT='x11'")
            && forcedX11.contains("export MOZ_ENABLE_WAYLAND='0'")
            && forcedX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER")
            && forcedX11.indexOf("export GDK_BACKEND='x11'") < forcedX11.indexOf("export GDK_BACKEND='wayland'"),
            "forced X11 exports toolkit vars before extraEnv and strips zink");

        check("landscape".equals(DesktopLogic.normalizeStatusBarMode(null))
            && "landscape".equals(DesktopLogic.normalizeStatusBarMode("weird"))
            && "show".equals(DesktopLogic.normalizeStatusBarMode("show"))
            && "hide".equals(DesktopLogic.normalizeStatusBarMode("hide")), "normalizeStatusBarMode");
        check(DesktopLogic.shouldHideStatusBar("landscape", true, false)
            && !DesktopLogic.shouldHideStatusBar("landscape", false, false)
            && !DesktopLogic.shouldHideStatusBar("landscape", true, true)
            && DesktopLogic.shouldHideStatusBar("hide", false, false)
            && !DesktopLogic.shouldHideStatusBar("hide", false, true)
            && !DesktopLogic.shouldHideStatusBar("show", true, false), "shouldHideStatusBar");
        check(DesktopLogic.normalizeCutoutMaxDp(-5) == -1
            && DesktopLogic.normalizeCutoutMaxDp(0) == 0
            && DesktopLogic.normalizeCutoutMaxDp(48) == 48
            && DesktopLogic.normalizeCutoutMaxDp(999) == DesktopLogic.CUTOUT_MAX_DP_LIMIT, "normalizeCutoutMaxDp");
        check(DesktopLogic.effectiveCutoutInset(110, 0, 2.625f) == 110
            && DesktopLogic.effectiveCutoutInset(110, -1, 2.625f) == 0
            && DesktopLogic.effectiveCutoutInset(110, 42, 2.625f) == 0
            && DesktopLogic.effectiveCutoutInset(111, 42, 2.625f) == 111
            && DesktopLogic.effectiveCutoutInset(111, 43, 2.625f) == 0
            && DesktopLogic.effectiveCutoutInset(0, 0, 2.625f) == 0, "effectiveCutoutInset");

        /* 14. Timezone sync helpers and soft keyboard mode helpers */
        check("Asia/Shanghai".equals(DesktopLogic.sanitizeTimezone("  Asia/Shanghai "))
            && "UTC".equals(DesktopLogic.sanitizeTimezone("UTC"))
            && "Etc/GMT+8".equals(DesktopLogic.sanitizeTimezone("Etc/GMT+8"))
            && "America/Argentina/Buenos_Aires".equals(DesktopLogic.sanitizeTimezone("America/Argentina/Buenos_Aires")),
            "valid IANA timezone IDs");
        check(DesktopLogic.sanitizeTimezone("").isEmpty()
            && DesktopLogic.sanitizeTimezone(null).isEmpty()
            && DesktopLogic.sanitizeTimezone("../etc/passwd").isEmpty()
            && DesktopLogic.sanitizeTimezone("Asia/..").isEmpty()
            && DesktopLogic.sanitizeTimezone("/Asia/Shanghai").isEmpty()
            && DesktopLogic.sanitizeTimezone("Asia/Shanghai;id").isEmpty()
            && DesktopLogic.sanitizeTimezone("GMT+08:00").isEmpty(),
            "rejects unsafe or non-IANA timezone IDs");
        check("UTC0".equals(DesktopLogic.posixTzForOffsetMs(0)), "UTC offset");
        check("<+08>-8".equals(DesktopLogic.posixTzForOffsetMs(8 * 3600 * 1000)), "UTC+8 posix tz");
        check("<-05>5".equals(DesktopLogic.posixTzForOffsetMs(-5 * 3600 * 1000)), "UTC-5 posix tz");
        check("<+0530>-5:30".equals(DesktopLogic.posixTzForOffsetMs((5 * 60 + 30) * 60 * 1000)), "UTC+5:30 posix tz");
        check("<-0330>3:30".equals(DesktopLogic.posixTzForOffsetMs(-(3 * 60 + 30) * 60 * 1000)), "UTC-3:30 posix tz");
        check("<+0545>-5:45".equals(DesktopLogic.posixTzForOffsetMs((5 * 60 + 45) * 60 * 1000)), "UTC+5:45 posix tz");
        check("UTC0".equals(DesktopLogic.posixTzForOffsetMs(30 * 3600 * 1000)), "out-of-range offset -> UTC0");
        String tzIana = DesktopLogic.buildTimezoneProfile("Asia/Shanghai", "/usr/share/zoneinfo");
        check(tzIana.equals("export TZ='Asia/Shanghai'\nexport TZDIR='/usr/share/zoneinfo'\n"), "iana tz profile");
        String tzPosix = DesktopLogic.buildTimezoneProfile("<+08>-8", "");
        check(tzPosix.equals("export TZ='<+08>-8'\n"), "posix tz profile");
        check(DesktopLogic.buildTimezoneProfile("bad\nline", "").isEmpty(), "rejects newline tz");

        check("resize".equals(DesktopLogic.normalizeImeMode(null))
            && "resize".equals(DesktopLogic.normalizeImeMode("bogus"))
            && "overlay".equals(DesktopLogic.normalizeImeMode("overlay")), "normalizeImeMode");
        check("".equals(DesktopLogic.normalizeImeModeOverride(null))
            && "".equals(DesktopLogic.normalizeImeModeOverride("bogus"))
            && "resize".equals(DesktopLogic.normalizeImeModeOverride("resize"))
            && "overlay".equals(DesktopLogic.normalizeImeModeOverride("overlay")), "normalizeImeModeOverride");
        check("overlay".equals(DesktopLogic.resolveImeMode("resize", "overlay"))
            && "resize".equals(DesktopLogic.resolveImeMode("overlay", "resize"))
            && "overlay".equals(DesktopLogic.resolveImeMode("overlay", ""))
            && "resize".equals(DesktopLogic.resolveImeMode("resize", "")), "resolveImeMode");
        check(DesktopLogic.isImeOverlay("overlay") && !DesktopLogic.isImeOverlay("resize") && !DesktopLogic.isImeOverlay(""),
            "isImeOverlay");
        /* Narrow caret (curW=0, like osu! SearchTextBox) extends +960dp rightward for tablet-width search bars, tight vertically (+/-24dp) */
        check(DesktopLogic.isTapNearImeCursor(1800f, 180f, 1700, 150, 0, 50, 2.5f), "tap near caret");
        check(DesktopLogic.isTapNearImeCursor(2800f, 410f, 435, 380, 0, 50, 2.625f), "tap right side of wide tablet search bar");
        check(!DesktopLogic.isTapNearImeCursor(3100f, 410f, 435, 380, 0, 50, 2.625f), "tap beyond +960dp right of caret");
        check(!DesktopLogic.isTapNearImeCursor(1800f, 320f, 1700, 150, 0, 50, 2.5f), "tap below search box row");
        check(!DesktopLogic.isTapNearImeCursor(1696f, 1200f, 1700, 150, 0, 50, 2.5f), "tap center screen Play button");
        /* Wide box rect uses normal +/-120dp horizontal padding */
        check(DesktopLogic.isTapNearImeCursor(500f, 110f, 100, 100, 300, 40, 2.0f), "tap near wide box");
        check(!DesktopLogic.isTapNearImeCursor(700f, 110f, 100, 100, 300, 40, 2.0f), "tap outside wide box");

        /* Qt QAbstractItemView (QListView/QTreeView) type-ahead IME vs real text editors/terminals */
        check(DesktopLogic.isNonTextItemViewIme(false, 7, 0, 60, 60), "Krita brush preset cell suppressed");
        check(DesktopLogic.isNonTextItemViewIme(false, 0, 0, 60, 60), "Krita brush preset re-enable (omitted content_type) suppressed");
        check(DesktopLogic.isNonTextItemViewIme(false, 7, 0, 214, 27), "Krita layer row suppressed");
        check(!DesktopLogic.isNonTextItemViewIme(true, 7, 0, 60, 60), "surrounding text present -> real editor");
        check(!DesktopLogic.isNonTextItemViewIme(true, 4, 0, 10, 17), "Krita Save QLineEdit allowed");
        check(!DesktopLogic.isNonTextItemViewIme(false, 0, 0, 10, 17), "Krita empty Search QLineEdit narrow caret allowed");
        check(!DesktopLogic.isNonTextItemViewIme(false, 0, 0, 0, 40), "SDL3/osu! zero-width caret allowed");
        check(!DesktopLogic.isNonTextItemViewIme(false, 7, 13, 60, 60), "terminal purpose=13 allowed");
        check(!DesktopLogic.isNonTextItemViewIme(false, 7, 0, -1, -1), "no cursor rect allowed");

        /* Hardware-keyboard X11 IME binding eligibility */
        check(DesktopLogic.shouldBindHwX11Ime(true, true, false, false, true, true),
            "binds InputConnection for X11 window with hardware keyboard");
        check(!DesktopLogic.shouldBindHwX11Ime(false, true, false, false, true, true),
            "skips when no window");
        check(!DesktopLogic.shouldBindHwX11Ime(true, false, false, false, true, true),
            "skips without hardware keyboard (uses manual button)");
        check(!DesktopLogic.shouldBindHwX11Ime(true, true, true, false, true, true),
            "skips when native Wayland text-input is already active");
        check(!DesktopLogic.shouldBindHwX11Ime(true, true, false, true, true, true),
            "skips when Wayland client implements text-input-v3");
        check(!DesktopLogic.shouldBindHwX11Ime(true, true, false, false, false, true),
            "skips native Wayland window even when Xwayland socket is active (coexistence)");
        check(!DesktopLogic.shouldBindHwX11Ime(true, true, false, false, true, false),
            "skips when no Xwayland socket is running");

        /* 15. Stylus spherical tilt -> Wayland planar tilt_x / tilt_y conversion */
        float[] tilt = new float[2];
        DesktopLogic.stylusTiltToDeg(0f, 0f, tilt);
        check(Math.abs(tilt[0]) < 1e-4f && Math.abs(tilt[1]) < 1e-4f, "vertical stylus -> (0, 0)");
        float deg30 = (float) Math.toRadians(30.0);
        DesktopLogic.stylusTiltToDeg(deg30, (float) (Math.PI * 0.5), tilt);
        check(Math.abs(tilt[0] - 30f) < 1e-3f && Math.abs(tilt[1]) < 1e-3f,
            "tilted right (+X): " + tilt[0] + "," + tilt[1]);
        DesktopLogic.stylusTiltToDeg(deg30, (float) (-Math.PI * 0.5), tilt);
        check(Math.abs(tilt[0] + 30f) < 1e-3f && Math.abs(tilt[1]) < 1e-3f,
            "tilted left (-X): " + tilt[0] + "," + tilt[1]);
        DesktopLogic.stylusTiltToDeg(deg30, 0f, tilt);
        check(Math.abs(tilt[0]) < 1e-3f && Math.abs(tilt[1] + 30f) < 1e-3f,
            "tilted screen-up (-Y): " + tilt[0] + "," + tilt[1]);
        DesktopLogic.stylusTiltToDeg(deg30, (float) Math.PI, tilt);
        check(Math.abs(tilt[0]) < 1e-3f && Math.abs(tilt[1] - 30f) < 1e-3f,
            "tilted screen-down (+Y): " + tilt[0] + "," + tilt[1]);
        DesktopLogic.stylusTiltToDeg(Float.NaN, Float.NaN, tilt);
        check(tilt[0] == 0f && tilt[1] == 0f, "NaN tilt guarded");
        DesktopLogic.stylusTiltToDeg((float) (Math.PI * 0.5), (float) (Math.PI * 0.25), tilt);
        check(Math.abs(tilt[0] - 90f) < 1e-3f && Math.abs(tilt[1] + 90f) < 1e-3f,
            "flat 90 deg tilt clamped cleanly: " + tilt[0] + "," + tilt[1]);

        /* 16. Wayland back navigation mode helpers */
        check("esc".equals(DesktopLogic.normalizeBackMode(null))
            && "esc".equals(DesktopLogic.normalizeBackMode("bogus"))
            && "esc".equals(DesktopLogic.normalizeBackMode("esc"))
            && "nav_back".equals(DesktopLogic.normalizeBackMode("nav_back"))
            && "background".equals(DesktopLogic.normalizeBackMode("background"))
            && "double_close".equals(DesktopLogic.normalizeBackMode("double_close"))
            && "ignore".equals(DesktopLogic.normalizeBackMode("ignore")), "normalizeBackMode");
        check("".equals(DesktopLogic.normalizeBackModeOverride(null))
            && "".equals(DesktopLogic.normalizeBackModeOverride("bogus"))
            && "esc".equals(DesktopLogic.normalizeBackModeOverride("esc"))
            && "nav_back".equals(DesktopLogic.normalizeBackModeOverride("nav_back"))
            && "background".equals(DesktopLogic.normalizeBackModeOverride("background"))
            && "double_close".equals(DesktopLogic.normalizeBackModeOverride("double_close"))
            && "ignore".equals(DesktopLogic.normalizeBackModeOverride("ignore")), "normalizeBackModeOverride");
        check("nav_back".equals(DesktopLogic.resolveBackMode("esc", "nav_back"))
            && "esc".equals(DesktopLogic.resolveBackMode("ignore", "esc"))
            && "background".equals(DesktopLogic.resolveBackMode("background", ""))
            && "double_close".equals(DesktopLogic.resolveBackMode("double_close", "bogus"))
            && "esc".equals(DesktopLogic.resolveBackMode(null, null)), "resolveBackMode");

        /* 17. Splash-to-main handoff hold eligibility */
        check(DesktopLogic.shouldHoldSplashHandoff(0, false, false, 780L, false),
            "non-interactive splash close holds for handoff");
        check(!DesktopLogic.shouldHoldSplashHandoff(12, false, false, 780L, false),
            "child dialog does not hold");
        check(!DesktopLogic.shouldHoldSplashHandoff(0, true, false, 780L, false),
            "user-requested close finishes immediately");
        check(!DesktopLogic.shouldHoldSplashHandoff(0, false, true, 780L, false),
            "interacted window finishes immediately");
        check(!DesktopLogic.shouldHoldSplashHandoff(0, false, false, 780L, true),
            "splash with newer window already mapped finishes immediately");
        check(!DesktopLogic.shouldHoldSplashHandoff(0, false, false, DesktopLogic.SPLASH_MAX_OPEN_MS, false),
            "long-lived window finishes immediately");

        /* 18. External storage bind detection */
        check(DesktopLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/0:/mnt/sdcard", "/system/fonts:/usr/share/fonts/android" },
            "/storage/emulated/0"), "default sdcard bind detected");
        check(DesktopLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/0/Download:/mnt/dl" },
            "/storage/emulated/0"), "external storage subdir detected");
        check(DesktopLogic.usesExternalStorageBind(
            new String[]{ "/sdcard/Documents:/mnt/docs" },
            "/storage/emulated/0"), "/sdcard alias detected");
        check(!DesktopLogic.usesExternalStorageBind(
            new String[]{ "/system/fonts:/usr/share/fonts/android" },
            "/storage/emulated/0"), "fonts-only bind does not need all-files access");
        check(!DesktopLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/00:/mnt/other" },
            "/storage/emulated/0"), "prefix boundary respected");

        /* 19. Managed XDG applications.menu & XDG_CONFIG_DIRS profile helpers */
        String menuXml = DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML;
        String marker = DesktopLogic.MANAGED_MENU_MARKER;
        check(DesktopLogic.shouldWriteManagedFile(null, menuXml, marker),
            "missing applications.menu should be written");
        check(DesktopLogic.shouldWriteManagedFile(marker + "\n<Menu/>", menuXml, marker),
            "outdated Oronix-managed menu should be updated");
        check(!DesktopLogic.shouldWriteManagedFile(menuXml, menuXml, marker),
            "unchanged Oronix-managed menu must not rewrite or drop cache");
        check(!DesktopLogic.shouldWriteManagedFile("<Menu><Name>Custom</Name></Menu>", menuXml, marker),
            "user or distro menu without marker must never be overwritten");
        check(!DesktopLogic.shouldWriteManagedFile("", menuXml, marker),
            "empty unmanaged menu must not be overwritten");
        check(menuXml.contains("<!DOCTYPE Menu PUBLIC \"-//freedesktop//DTD Menu 1.0//EN\"")
            && menuXml.contains(marker)
            && menuXml.contains("<Name>Applications</Name>")
            && menuXml.contains("<DefaultAppDirs/>")
            && menuXml.contains("<DefaultDirectoryDirs/>")
            && menuXml.contains("<DefaultMergeDirs/>")
            && menuXml.contains("<Category>Development</Category>")
            && menuXml.contains("<Category>Game</Category>")
            && menuXml.contains("<Category>Graphics</Category>")
            && menuXml.contains("<Category>Network</Category>")
            && menuXml.contains("<Category>AudioVideo</Category>")
            && menuXml.contains("<Category>Office</Category>")
            && menuXml.contains("<Category>System</Category>")
            && menuXml.contains("<Category>Utility</Category>")
            && menuXml.contains("<OnlyUnallocated/>")
            && menuXml.contains("<All/>"),
            "applications.menu has Freedesktop 1.0 structure and catch-all");
        check(countSubstr(menuXml, "<Menu>") == countSubstr(menuXml, "</Menu>"),
            "applications.menu <Menu> tags balanced");

        String xdgCfgProf = DesktopLogic.buildXdgConfigDirsProfile("/root/.local/state/oronix/runtime");
        check(xdgCfgProf.contains("/root/.nix-profile/etc/xdg")
            && xdgCfgProf.contains("/root/.local/state/oronix/runtime/etc/xdg")
            && xdgCfgProf.contains("/nix/var/nix/profiles/default/etc/xdg")
            && xdgCfgProf.contains("/etc/xdg")
            && xdgCfgProf.contains("export XDG_CONFIG_DIRS="),
            "XDG_CONFIG_DIRS profile exports Nix and /etc/xdg paths");
        if (new java.io.File("/bin/sh").canExecute()) {
            String expectedDefault = "/root/.nix-profile/etc/xdg:/root/.local/state/oronix/runtime/etc/xdg"
                + ":/nix/var/nix/profiles/default/etc/xdg:/etc/xdg";
            check(expectedDefault.equals(evalXdgConfigDirs(null, xdgCfgProf)),
                "unset XDG_CONFIG_DIRS gets full default list");
            check(("/custom/xdg:" + expectedDefault).equals(evalXdgConfigDirs("/custom/xdg", xdgCfgProf)),
                "existing XDG_CONFIG_DIRS preserved before defaults");
            check(expectedDefault.equals(evalXdgConfigDirs(null, xdgCfgProf + xdgCfgProf)),
                "sourcing twice does not duplicate XDG_CONFIG_DIRS entries");
            String keptEtc = evalXdgConfigDirs("/custom/xdg:/etc/xdg", xdgCfgProf);
            check(keptEtc.startsWith("/custom/xdg:/etc/xdg:")
                && countSubstr(":" + keptEtc + ":", ":/etc/xdg:") == 1,
                "pre-existing /etc/xdg preserved without duplication: " + keptEtc);
        }

        /* 20. /proc/<pid>/stat PGID/SID parsing */
        int[] ps1 = DesktopLogic.parseProcStatPgidSid("4321 (firefox-bin) S 1000 4300 4200 0 -1 4194304");
        check(ps1 != null && ps1[0] == 4300 && ps1[1] == 4200, "standard /proc/stat pgid/sid");
        int[] ps2 = DesktopLogic.parseProcStatPgidSid("9876 (Web Content (1)) R 1234 9000 8888 0 -1");
        check(ps2 != null && ps2[0] == 9000 && ps2[1] == 8888, "comm with spaces and nested parens");
        check(DesktopLogic.parseProcStatPgidSid(null) == null
            && DesktopLogic.parseProcStatPgidSid("") == null
            && DesktopLogic.parseProcStatPgidSid("123 (no-close S 1 2 3") == null
            && DesktopLogic.parseProcStatPgidSid("123 (short) S 1 2") == null
            && DesktopLogic.parseProcStatPgidSid("123 (bad) S 1 abc 3") == null
            && DesktopLogic.parseProcStatPgidSid("123 (neg) S 1 -5 3") == null
            && DesktopLogic.parseProcStatPgidSid("123 (zero) S 1 0 0") == null,
            "malformed /proc/stat rejected");

        /* 21. Window <-> RunningApp deduplication & association */
        DesktopLogic.TaskMatchResult emptyMatch = DesktopLogic.matchWindowsToApps(
            new DesktopLogic.WindowMatchInput[0], new DesktopLogic.AppMatchInput[0]);
        check(emptyMatch.windowToApp.length == 0 && emptyMatch.appHasWindow.length == 0, "empty match");

        /* 21a. Native Wayland exact pid/pgid/sid + multi-window + multi-launch with 1 unwindowed */
        DesktopLogic.AppMatchInput[] wlApps = {
            new DesktopLogic.AppMatchInput(1, 5000, "arch", "firefox.desktop", "firefox", "firefox", 1000L),
            new DesktopLogic.AppMatchInput(2, 6000, "arch", "firefox.desktop", "firefox", "firefox", 2000L),
            new DesktopLogic.AppMatchInput(3, 7000, "arch", "zed.desktop", "dev.zed.Zed", "zed", 3000L)
        };
        DesktopLogic.WindowMatchInput[] wlWins = {
            new DesktopLogic.WindowMatchInput(10, "arch", "firefox.desktop", "firefox", 5000, 5000, 5000, false),
            new DesktopLogic.WindowMatchInput(11, "arch", "", "firefox", 5022, 5000, 5000, false),
            new DesktopLogic.WindowMatchInput(12, "arch", "", "dev.zed.Zed", 7099, 7050, 7000, false)
        };
        DesktopLogic.TaskMatchResult mWl = DesktopLogic.matchWindowsToApps(wlWins, wlApps);
        check(mWl.windowToApp[0] == 0 && mWl.windowToApp[1] == 0, "multi-window native Wayland linked by pid/pgid");
        check(mWl.windowToApp[2] == 2, "child process matched by sid");
        check(mWl.appHasWindow[0] && !mWl.appHasWindow[1] && mWl.appHasWindow[2],
            "two windows of launch #1 keep unwindowed launch #2 as background process");

        /* Native Wayland terminal window does not steal already-PID-matched RunningApp */
        DesktopLogic.TaskMatchResult mTermWin = DesktopLogic.matchWindowsToApps(
            new DesktopLogic.WindowMatchInput[]{
                new DesktopLogic.WindowMatchInput(10, "arch", "foo.desktop", "foo", 5000, 5000, 5000, false),
                new DesktopLogic.WindowMatchInput(11, "arch", "", "foo", 8100, 8000, 8000, false)
            },
            new DesktopLogic.AppMatchInput[]{
                new DesktopLogic.AppMatchInput(1, 5000, "arch", "foo.desktop", "foo", "foo", 1000L)
            });
        check(mTermWin.windowToApp[0] == 0 && mTermWin.windowToApp[1] == -1,
            "terminal-launched native Wayland window stays unlinked from PID-matched RunningApp");

        /* 21b. X11 never matches by PID (xwayland-satellite) and uses matchWindowScore with multi-launch FIFO */
        DesktopLogic.AppMatchInput[] x11Apps = {
            new DesktopLogic.AppMatchInput(10, 4000, "arch", "other.desktop", "other", "other", 500L),
            new DesktopLogic.AppMatchInput(11, 5001, "arch", "wps.desktop", "wps", "wps", 1000L),
            new DesktopLogic.AppMatchInput(12, 5002, "arch", "wps.desktop", "wps", "wps", 2000L)
        };
        DesktopLogic.WindowMatchInput[] x11OneWin = {
            new DesktopLogic.WindowMatchInput(20, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true)
        };
        DesktopLogic.TaskMatchResult mX1 = DesktopLogic.matchWindowsToApps(x11OneWin, x11Apps);
        check(mX1.windowToApp[0] == 1 && !mX1.appHasWindow[0] && mX1.appHasWindow[1] && !mX1.appHasWindow[2],
            "X11 ignores xwayland pid collision, FIFO matches first launch, leaves 2nd launch as background");

        DesktopLogic.WindowMatchInput[] x11TwoWins = {
            new DesktopLogic.WindowMatchInput(20, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true),
            new DesktopLogic.WindowMatchInput(21, "arch", "wps.desktop", "wps", 4000, 4000, 4000, true)
        };
        DesktopLogic.TaskMatchResult mX2 = DesktopLogic.matchWindowsToApps(x11TwoWins, x11Apps);
        check(mX2.windowToApp[0] == 1 && mX2.windowToApp[1] == 2
            && !mX2.appHasWindow[0] && mX2.appHasWindow[1] && mX2.appHasWindow[2],
            "two X11 windows claim two separate launches");

        /* Single X11 app opening two windows links both windows to that one app */
        DesktopLogic.TaskMatchResult mX1MultiWin = DesktopLogic.matchWindowsToApps(x11TwoWins,
            new DesktopLogic.AppMatchInput[]{ x11Apps[1] });
        check(mX1MultiWin.windowToApp[0] == 0 && mX1MultiWin.windowToApp[1] == 0 && mX1MultiWin.appHasWindow[0],
            "single X11 app with two windows links both");

        /* 21c. Cross-instance strict isolation (both PID and score) */
        DesktopLogic.TaskMatchResult mCross = DesktopLogic.matchWindowsToApps(
            new DesktopLogic.WindowMatchInput[]{
                new DesktopLogic.WindowMatchInput(30, "ubuntu", "firefox.desktop", "firefox", 5000, 5000, 5000, false),
                new DesktopLogic.WindowMatchInput(31, "ubuntu", "wps.desktop", "wps", 4000, 4000, 4000, true)
            },
            new DesktopLogic.AppMatchInput[]{
                new DesktopLogic.AppMatchInput(1, 5000, "arch", "firefox.desktop", "firefox", "firefox", 1000L),
                new DesktopLogic.AppMatchInput(2, 5001, "arch", "wps.desktop", "wps", "wps", 1000L)
            });
        check(mCross.windowToApp[0] == -1 && mCross.windowToApp[1] == -1
            && !mCross.appHasWindow[0] && !mCross.appHasWindow[1],
            "cross-instance windows never match apps in another instance");

        /* 21d. Daemonized native Wayland launcher (changed sid) falls back to matchWindowScore */
        DesktopLogic.TaskMatchResult mDaemon = DesktopLogic.matchWindowsToApps(
            new DesktopLogic.WindowMatchInput[]{
                new DesktopLogic.WindowMatchInput(40, "arch", "ghidra.desktop", "ghidra", 9999, 9999, 9999, false)
            },
            new DesktopLogic.AppMatchInput[]{
                new DesktopLogic.AppMatchInput(5, 5555, "arch", "ghidra.desktop", "ghidra", "ghidrarun", 1000L)
            });
        check(mDaemon.windowToApp[0] == 0 && mDaemon.appHasWindow[0], "daemonized Wayland app matched via score");

        /* 22. Force-kill safety guardrails */
        int[] prot = { 4000, 5000, 6000 }; /* xwlPid, sharedTermPid, dedicatedTermPid */
        check(DesktopLogic.canForceKillWindowPid(false, 7777, 1000, prot), "normal Wayland pid allowed");
        check(!DesktopLogic.canForceKillWindowPid(true, 7777, 1000, prot), "X11 direct pid kill always blocked");
        check(!DesktopLogic.canForceKillWindowPid(false, 0, 1000, prot)
            && !DesktopLogic.canForceKillWindowPid(false, 1, 1000, prot)
            && !DesktopLogic.canForceKillWindowPid(false, -1, 1000, prot), "invalid/init pids blocked");
        check(!DesktopLogic.canForceKillWindowPid(false, 1000, 1000, prot), "selfPid blocked");
        check(!DesktopLogic.canForceKillWindowPid(false, 4000, 1000, prot), "xwayland pid blocked");
        check(!DesktopLogic.canForceKillWindowPid(false, 5000, 1000, prot), "shared terminal pid blocked");
        check(!DesktopLogic.canForceKillWindowPid(false, 6000, 1000, prot), "dedicated terminal pid blocked");
        check(!DesktopLogic.canForceKillWindow(true, 4000, 0, 1000, prot),
            "unlinked X11 window cannot force-kill xwayland-satellite");
        check(DesktopLogic.canForceKillWindow(true, 4000, 12, 1000, prot),
            "X11 window linked to RunningApp may stopApp group");
        check(DesktopLogic.canForceKillWindow(false, 7777, 0, 1000, prot),
            "unlinked native Wayland window with safe pid allowed");

        /* 23. Unified active count and UI labels (tested in both zh-CN and en) */
        I18n.initFromDirectory(new java.io.File("build/i18n-assets/i18n"), "zh-CN", Locale.SIMPLIFIED_CHINESE);
        check(DesktopLogic.countActiveItems(2, 1, 3) == 6, "sum active items");
        check(DesktopLogic.countActiveItems(-1, 0, 2) == 2, "negative clamped to 0");
        check("5 个运行中".equals(DesktopLogic.formatBannerRunningLabel(2, 5)), "banner with active items");
        check("2 个实例".equals(DesktopLogic.formatBannerRunningLabel(2, 0)), "banner with running instances only");
        check("".equals(DesktopLogic.formatBannerRunningLabel(0, 0)), "banner idle empty");
        check("3 个运行中".equals(DesktopLogic.formatInstanceChipLabel(3, false)), "chip non-zero");
        check("已就绪".equals(DesktopLogic.formatInstanceChipLabel(0, false)), "card chip zero");
        check("0 个运行中".equals(DesktopLogic.formatInstanceChipLabel(0, true)), "hero chip zero");
        check("空闲（无运行中实例）".equals(DesktopLogic.formatConnectionStatusSubtitle(0, 0, 0, 0)),
            "conn status idle");
        check("运行中 · 1 个实例 · 0 个运行中".equals(DesktopLogic.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "conn status running zero items");
        check("运行中 · 2 个实例 · 3 个窗口 · 1 个终端 · 2 个后台进程".equals(
            DesktopLogic.formatConnectionStatusSubtitle(2, 3, 1, 2)), "conn status itemized");

        I18n.setLanguage("en", Locale.US);
        check("Running · 1 instance · 0 running".equals(DesktopLogic.formatConnectionStatusSubtitle(1, 0, 0, 0)),
            "en conn status singular");
        check("Running · 2 instances · 3 windows · 1 terminal · 2 background processes".equals(
            DesktopLogic.formatConnectionStatusSubtitle(2, 3, 1, 2)), "en conn status itemized");

        /* 24. Structured bind mounts, proxy spec, and VK_DRIVER_FILES validation */
        java.util.List<DesktopLogic.BindEntry> binds = DesktopLogic.parseBindEntries(
            "# comment\n\n/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android\nbadline\n/a:relative\n");
        check(binds.size() == 2, "parsed 2 valid bind entries: " + binds.size());
        check("/storage/emulated/0".equals(binds.get(0).host) && "/mnt/sdcard".equals(binds.get(0).guest), "bind 0");
        check("/system/fonts".equals(binds.get(1).host) && "/usr/share/fonts/android".equals(binds.get(1).guest), "bind 1");
        check("/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android".equals(
            DesktopLogic.formatBindEntries(binds)), "format binds");
        check(DesktopLogic.containsBind(binds, "/storage/emulated/0/", "/mnt/sdcard/"), "containsBind ignores trailing slash");
        check(!DesktopLogic.containsBind(binds, "/storage/emulated/0/Download", "/mnt/downloads"), "containsBind false");
        check(DesktopLogic.validateBindPair("/storage/emulated/0/Download", "/mnt/downloads") == null, "valid bind pair");
        check(DesktopLogic.validateBindPair("", "/mnt/a") != null, "empty host rejected");
        check(DesktopLogic.validateBindPair("relative", "/mnt/a") != null, "relative host rejected");
        check(DesktopLogic.validateBindPair("/a:b", "/mnt/a") != null, "colon in host rejected");
        check(DesktopLogic.validateBindPair("/a", "mnt/a") != null, "relative guest rejected");
        check(DesktopLogic.validateBindPair("/a", "/") != null, "root guest rejected");
        check(DesktopLogic.MAX_BINDS == 128 && DesktopLogic.MAX_USER_BINDS == 116, "bind limits 128/116");
        check(mpvScript.contains("export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\""),
            "launch script exports SDL_JOYSTICK_DISABLE_UDEV=1");
        check(mpvScript.contains("export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\""),
            "launch script exports SDL_HINT_HIDAPI_LIBUSB=0");
        java.util.List<String> sysBinds = java.util.Arrays.asList(
            "/data/nix:/nix",
            "/cache/rt:/run/user/0",
            "/cache/wl/wayland-0:/run/user/0/wayland-0",
            "/cache/wl/pulse-cookie:/run/user/0/pulse-cookie",
            "/lib/libzinkkopper.so:" + DesktopLogic.ZINK_SHIM_GUEST
        );
        java.util.List<String> manyUser = new java.util.ArrayList<>();
        manyUser.add("/dup/nix:/nix/");
        manyUser.add("/dup/rt:/run/user/0");
        manyUser.add("/bad/root:/");
        for (int i = 0; i < 140; i++) manyUser.add("/host/d" + i + ":/mnt/d" + i);
        String[] merged = DesktopLogic.mergeBinds(sysBinds, manyUser.toArray(new String[0]));
        check(merged.length == DesktopLogic.MAX_BINDS, "merged binds capped at 128: " + merged.length);
        for (int i = 0; i < sysBinds.size(); i++) {
            check(sysBinds.get(i).equals(merged[i]), "system bind preserved at index " + i);
        }
        check("/host/d0:/mnt/d0".equals(merged[5]), "first non-conflicting user bind after system binds");
        check("/host/d122:/mnt/d122".equals(merged[127]), "123rd user bind fills slot 127");

        /* Shared ~/.ssh bind deduplication and user-bind preservation */
        java.util.List<String> sshSysBinds = java.util.Arrays.asList(
            "/data/nix:/nix",
            "/data/files/shared_ssh:/home/user/.ssh",
            "/cache/rt:/run/user/0"
        );
        String[] sshUserBinds = {
            "/sdcard/my_ssh:/home/user/.ssh",
            "/sdcard/my_ssh2:/home/user/.ssh/",
            "/storage/emulated/0:/mnt/sdcard",
            "/host/sub:/home/user/.ssh/extra"
        };
        String[] sshMerged = DesktopLogic.mergeBinds(sshSysBinds, sshUserBinds);
        check(sshMerged.length == 5, "shared ~/.ssh deduplicates exact & trailing-slash user binds: " + sshMerged.length);
        check("/data/files/shared_ssh:/home/user/.ssh".equals(sshMerged[1]), "shared ~/.ssh system bind kept");
        check("/storage/emulated/0:/mnt/sdcard".equals(sshMerged[3]), "unrelated user bind preserved");
        check("/host/sub:/home/user/.ssh/extra".equals(sshMerged[4]), "child ~/.ssh subpath user bind preserved");

        String[] noSharedSshMerged = DesktopLogic.mergeBinds(
            java.util.Collections.singletonList("/data/nix:/nix"),
            new String[]{ "/sdcard/my_ssh:/home/user/.ssh", "/storage/emulated/0:/mnt/sdcard" });
        check(noSharedSshMerged.length == 3
            && "/sdcard/my_ssh:/home/user/.ssh".equals(noSharedSshMerged[1]),
            "explicit user ~/.ssh bind preserved when shared ~/.ssh is disabled");

        java.util.List<String> fullSysBinds = java.util.Arrays.asList(
            "/data/nix:/nix",
            "/data/files/shared_ssh:/root/.ssh",
            "/cache/rt:/run/user/0",
            "/cache/wl/wayland-0:/run/user/0/wayland-0",
            "/cache/wl/pulse-cookie:/run/user/0/pulse-cookie",
            "/lib/libzinkkopper.so:" + DesktopLogic.ZINK_SHIM_GUEST,
            "/in/dev:/dev/input",
            "/in/sci:/sys/class/input",
            "/in/sdi:/sys/devices/virtual/input",
            "/in/sdc:/sys/dev/char",
            "/in/ud:/run/udev/data"
        );
        check(fullSysBinds.size() <= DesktopLogic.RESERVED_SYSTEM_BINDS,
            "full system bind set including shared ~/.ssh fits within RESERVED_SYSTEM_BINDS");

        check("".equals(DesktopLogic.normalizeProxySpec("")) && "".equals(DesktopLogic.normalizeProxySpec("   ")), "empty proxy");
        check("127.0.0.1:7890".equals(DesktopLogic.normalizeProxySpec(" 127.0.0.1:7890 ")), "bare host:port proxy");
        check("http://127.0.0.1:7890".equals(DesktopLogic.normalizeProxySpec("HTTP://127.0.0.1:7890/")), "http scheme normalized");
        check("https://proxy.local:8443".equals(DesktopLogic.normalizeProxySpec("https://proxy.local:8443")), "https proxy");
        check("[::1]:7890".equals(DesktopLogic.normalizeProxySpec("[::1]:7890")), "ipv6 proxy");
        check(DesktopLogic.normalizeProxySpec("127.0.0.1") == null, "missing port rejected");
        check(DesktopLogic.normalizeProxySpec("127.0.0.1:0") == null && DesktopLogic.normalizeProxySpec("127.0.0.1:70000") == null,
            "out-of-range port rejected");
        check(DesktopLogic.normalizeProxySpec("socks5://127.0.0.1:1080") == null, "unsupported scheme rejected");
        check(DesktopLogic.normalizeProxySpec("127.0.0.1:7890/path") == null, "path in proxy rejected");
        check(DesktopLogic.normalizeProxySpec("127.0.0.1:7890 bad") == null, "space in proxy rejected");

        check("".equals(DesktopLogic.normalizeVkIcdSpec("  ")), "empty vk icd");
        check("/opt/turnip/freedreno_icd.aarch64.json".equals(
            DesktopLogic.normalizeVkIcdSpec(" /opt/turnip/freedreno_icd.aarch64.json ")), "valid single vk icd");
        check("/a/x.json:/b/y.json".equals(DesktopLogic.normalizeVkIcdSpec("/a/x.json:/b/y.json")), "valid multi vk icd");
        check(DesktopLogic.normalizeVkIcdSpec("relative/icd.json") == null, "relative vk icd rejected");
        check(DesktopLogic.normalizeVkIcdSpec("/dir/") == null && DesktopLogic.normalizeVkIcdSpec("/") == null, "dir vk icd rejected");
        check(DesktopLogic.normalizeVkIcdSpec("/a/x.json::/b/y.json") == null, "empty colon segment rejected");
        check(DesktopLogic.normalizeVkIcdSpec("/a/my icd.json") == null, "space in vk icd rejected");

        /* 25. Viewport windowSize parsing, layout math, effective scale, and formatting */
        check("".equals(DesktopLogic.normalizeWindowSize(null))
            && "".equals(DesktopLogic.normalizeWindowSize(""))
            && "".equals(DesktopLogic.normalizeWindowSize("   "))
            && "".equals(DesktopLogic.normalizeWindowSize("full"))
            && "".equals(DesktopLogic.normalizeWindowSize("FULL")), "fullscreen specs normalize to empty");
        for (String preset : DesktopLogic.WIN_SIZE_PRESETS) {
            check(preset.equals(DesktopLogic.normalizeWindowSize(preset)), "preset round-trips: " + preset);
        }
        check("800x600".equals(DesktopLogic.normalizeWindowSize("  800\u00d7600  ")), "unicode multiply normalized");
        check("1280x720@fit".equals(DesktopLogic.normalizeWindowSize("1280 X 720@FIT")), "uppercase X and @FIT");
        check("client".equals(DesktopLogic.normalizeWindowSize("CLIENT")), "case-insensitive client");
        check("client@fit".equals(DesktopLogic.normalizeWindowSize(" Client@Fit ")), "case-insensitive client@fit");
        check("240x240".equals(DesktopLogic.normalizeWindowSize("240x240")), "lower bound 240");
        check("7680x4320".equals(DesktopLogic.normalizeWindowSize("7680x4320")), "upper bound 7680");
        check("".equals(DesktopLogic.normalizeWindowSize("239x600"))
            && "".equals(DesktopLogic.normalizeWindowSize("800x239"))
            && "".equals(DesktopLogic.normalizeWindowSize("7681x600"))
            && "".equals(DesktopLogic.normalizeWindowSize("800x7681"))
            && "".equals(DesktopLogic.normalizeWindowSize("full@fit"))
            && "".equals(DesktopLogic.normalizeWindowSize("@fit"))
            && "".equals(DesktopLogic.normalizeWindowSize("800x600@stretch"))
            && "".equals(DesktopLogic.normalizeWindowSize("800x600x32"))
            && "".equals(DesktopLogic.normalizeWindowSize("+800x600"))
            && "".equals(DesktopLogic.normalizeWindowSize("-800x600"))
            && "".equals(DesktopLogic.normalizeWindowSize("99999999x600"))
            && "".equals(DesktopLogic.normalizeWindowSize("bogus")), "invalid windowSize values rejected");

        DesktopLogic.ViewportSpec sFull = DesktopLogic.parseWindowSize("");
        check(sFull.isFullscreen() && !sFull.isClientSize() && "".equals(sFull.toCanonicalString()), "parse full");
        DesktopLogic.ViewportSpec sFixed = DesktopLogic.parseWindowSize("800x600");
        check(sFixed.mode == DesktopLogic.ViewportSpec.MODE_FIXED && sFixed.width == 800 && sFixed.height == 600
            && !sFixed.aspectFit && !sFixed.isFullscreen() && !sFixed.isClientSize(), "parse 800x600");
        DesktopLogic.ViewportSpec sClientFit = DesktopLogic.parseWindowSize("client@fit");
        check(sClientFit.isClientSize() && sClientFit.aspectFit && "client@fit".equals(sClientFit.toCanonicalString()),
            "parse client@fit");

        DesktopLogic.ViewportLayout lFull = DesktopLogic.computeViewportLayout(sFull, 3392, 2400, 800, 600);
        check(lFull.fillParent && !lFull.unmaximized && lFull.viewW == 3392 && lFull.viewH == 2400
            && lFull.virtW == 0 && lFull.virtH == 0, "fullscreen layout");

        DesktopLogic.ViewportLayout lFixedFit = DesktopLogic.computeViewportLayout(sFixed, 3392, 2400, 0, 0);
        check(!lFixedFit.fillParent && !lFixedFit.unmaximized && lFixedFit.viewW == 800 && lFixedFit.viewH == 600
            && lFixedFit.virtW == 800 && lFixedFit.virtH == 600, "1:1 fitting layout");

        DesktopLogic.ViewportLayout lFixedClamp = DesktopLogic.computeViewportLayout(
            DesktopLogic.parseWindowSize("1920x1080"), 1080, 2400, 0, 0);
        check(!lFixedClamp.fillParent && !lFixedClamp.unmaximized && lFixedClamp.viewW == 1080 && lFixedClamp.viewH == 1080
            && lFixedClamp.virtW == 1080 && lFixedClamp.virtH == 1080, "1:1 clamped layout");

        DesktopLogic.ViewportLayout lFixedNoAvail = DesktopLogic.computeViewportLayout(sFixed, 0, 0, 0, 0);
        check(!lFixedNoAvail.fillParent && lFixedNoAvail.viewW == 800 && lFixedNoAvail.viewH == 600
            && lFixedNoAvail.virtW == 800 && lFixedNoAvail.virtH == 600, "1:1 fallback when avail=0");

        DesktopLogic.ViewportLayout lFit800 = DesktopLogic.computeViewportLayout(
            DesktopLogic.parseWindowSize("800x600@fit"), 3392, 2400, 0, 0);
        check(!lFit800.fillParent && !lFit800.unmaximized && lFit800.viewW == 3200 && lFit800.viewH == 2400
            && lFit800.virtW == 800 && lFit800.virtH == 600,
            "800x600@fit on 3392x2400 -> 3200x2400: " + lFit800.viewW + "x" + lFit800.viewH);

        DesktopLogic.ViewportLayout lFit720 = DesktopLogic.computeViewportLayout(
            DesktopLogic.parseWindowSize("1280x720@fit"), 3392, 2400, 0, 0);
        check(!lFit720.fillParent && !lFit720.unmaximized && lFit720.viewW == 3392 && lFit720.viewH == 1908
            && lFit720.virtW == 1280 && lFit720.virtH == 720,
            "1280x720@fit on 3392x2400 -> 3392x1908: " + lFit720.viewW + "x" + lFit720.viewH);

        DesktopLogic.ViewportLayout lFit1080Port = DesktopLogic.computeViewportLayout(
            DesktopLogic.parseWindowSize("1920x1080@fit"), 1080, 2400, 0, 0);
        check(!lFit1080Port.fillParent && !lFit1080Port.unmaximized && lFit1080Port.viewW == 1080 && lFit1080Port.viewH == 608
            && lFit1080Port.virtW == 1920 && lFit1080Port.virtH == 1080,
            "1920x1080@fit on 1080x2400 -> 1080x608: " + lFit1080Port.viewW + "x" + lFit1080Port.viewH);

        DesktopLogic.ViewportSpec sClient = DesktopLogic.parseWindowSize("client");
        DesktopLogic.ViewportLayout lCliPending = DesktopLogic.computeViewportLayout(sClient, 3392, 2400, 0, 0);
        check(lCliPending.fillParent && lCliPending.unmaximized && lCliPending.viewW == 3392 && lCliPending.viewH == 2400
            && lCliPending.virtW == 0 && lCliPending.virtH == 0, "client before commit fills parent unmaximized");

        DesktopLogic.ViewportLayout lCli1to1 = DesktopLogic.computeViewportLayout(sClient, 3392, 2400, 1024, 768);
        check(!lCli1to1.fillParent && lCli1to1.unmaximized && lCli1to1.viewW == 1024 && lCli1to1.viewH == 768
            && lCli1to1.virtW == 1024 && lCli1to1.virtH == 768, "client 1:1 after commit");

        DesktopLogic.ViewportLayout lCliOver = DesktopLogic.computeViewportLayout(sClient, 3392, 2400, 4000, 3000);
        check(!lCliOver.fillParent && lCliOver.unmaximized && lCliOver.viewW == 3200 && lCliOver.viewH == 2400
            && lCliOver.virtW == 4000 && lCliOver.virtH == 3000, "oversized client scales proportionally");

        DesktopLogic.ViewportLayout lCliFit = DesktopLogic.computeViewportLayout(sClientFit, 3392, 2400, 800, 600);
        check(!lCliFit.fillParent && lCliFit.unmaximized && lCliFit.viewW == 3200 && lCliFit.viewH == 2400
            && lCliFit.virtW == 800 && lCliFit.virtH == 600, "client@fit scales up proportionally");

        check(DesktopLogic.effectiveViewportScale120("", 0, 315, false) == 315, "fullscreen inherits fallback scale");
        check(DesktopLogic.effectiveViewportScale120("", 180, 315, false) == 180, "fullscreen uses app explicit scale");
        check(DesktopLogic.effectiveViewportScale120("", 0, 315, true) == 315, "live fullscreen restores inherited scale");
        check(DesktopLogic.effectiveViewportScale120("800x600", 0, 315, false) == 120,
            "custom viewport defaults to 1.0x instead of inheriting 2.63x");
        check(DesktopLogic.effectiveViewportScale120("800x600@fit", 180, 315, false) == 180,
            "custom viewport honors explicit per-app scale");
        check(DesktopLogic.effectiveViewportScale120("800x600", 180, 315, true) == 120,
            "live override always enforces 1.0x on custom viewport");
        check(DesktopLogic.effectiveViewportScale120("client", 0, 315, false) == 120,
            "client viewport defaults to 1.0x when scale inherited");
        check(DesktopLogic.effectiveViewportScale120("client@fit", 240, 315, true) == 120,
            "live client@fit enforces 1.0x");

        I18n.setLanguage("en", Locale.US);
        check("".equals(DesktopLogic.formatWindowSizeShort("")), "short full empty");
        check("800\u00d7600".equals(DesktopLogic.formatWindowSizeShort("800x600")), "short fixed 1:1");
        check(DesktopLogic.formatWindowSizeShort("800x600@fit").contains("800\u00d7600"), "short fixed fit");
        check(!DesktopLogic.formatWindowSizeLabel("").isEmpty()
            && DesktopLogic.formatWindowSizeLabel("1280x720@fit").contains("1280\u00d7720"), "label formatting");
        check(DesktopLogic.formatViewportPreview(3392, 2400, 0, 315, "", "800x600@fit").contains("800\u00d7600")
            && DesktopLogic.formatViewportPreview(3392, 2400, 0, 315, "", "800x600@fit").contains("1.0\u00d7"),
            "viewport preview notes 1.0x default");
        check(DesktopLogic.formatViewportPreview(3392, 2400, 240, 315, "", "1920x1080").contains("960\u00d7540"),
            "viewport preview computes logical size for explicit 2.0x");

        /* 26. Multi-hop guest symlink resolution for aligned /bin/sh and /usr/bin/ldd */
        java.util.Map<String, String> guestLinks = new java.util.HashMap<>();
        guestLinks.put("/bin/sh", "/root/.local/state/oronix/runtime/bin/bash");
        guestLinks.put("/usr/bin/ldd", "/root/.local/state/oronix/runtime/bin/ldd");
        guestLinks.put("/root/.local/state/oronix/runtime", "/nix/var/nix/gcroots/oronix/nix/runtime");
        guestLinks.put("/nix/var/nix/gcroots/oronix/nix/runtime", "/nix/store/aaa-oronix-runtime");
        guestLinks.put("/nix/store/aaa-oronix-runtime/bin/bash", "/nix/store/bbb-bash/bin/bash");
        guestLinks.put("/nix/store/aaa-oronix-runtime/bin/ldd", "/nix/store/ccc-glibc-bin/bin/ldd");
        check("/nix/store/bbb-bash/bin/bash".equals(DesktopLogic.resolveVirtualPath("/bin/sh", guestLinks::get)),
            "resolves multi-hop /bin/sh symlink into /nix/store");
        check("/nix/store/ccc-glibc-bin/bin/ldd".equals(DesktopLogic.resolveVirtualPath("/usr/bin/ldd", guestLinks::get)),
            "resolves multi-hop /usr/bin/ldd symlink into /nix/store");
        guestLinks.put("/bin/sh", "busybox");
        guestLinks.put("/usr/bin/ldd", "../../lib/ld-musl-aarch64.so.1");
        check("/bin/busybox".equals(DesktopLogic.resolveVirtualPath("/bin/sh", guestLinks::get)),
            "resolves relative Stage-0 /bin/sh -> busybox");
        check("/lib/ld-musl-aarch64.so.1".equals(DesktopLogic.resolveVirtualPath("/usr/bin/ldd", guestLinks::get)),
            "resolves relative Stage-0 /usr/bin/ldd -> musl loader");

        /* 27. Captured touchpad delta normalization */
        check(Math.abs(DesktopLogic.touchpadCaptureScale(24.0f, 2400.0f, 100.0f) - 0.5f) < 1e-5f,
            "touchpadCaptureScale prefers positive resolution (12/res)");
        check(Math.abs(DesktopLogic.touchpadCaptureScale(12.0f, 0.0f, 100.0f) - 1.0f) < 1e-5f,
            "touchpadCaptureScale 12 units/mm yields 1.0x");
        check(Math.abs(DesktopLogic.touchpadCaptureScale(0.0f, 2400.0f, DesktopLogic.TOUCHPAD_DEFAULT_WIDTH_MM) - 0.5f) < 1e-5f,
            "touchpadCaptureScale falls back to range/defaultMm for X (100mm)");
        check(Math.abs(DesktopLogic.touchpadCaptureScale(0.0f, 1300.0f, DesktopLogic.TOUCHPAD_DEFAULT_HEIGHT_MM) - 0.6f) < 1e-5f,
            "touchpadCaptureScale falls back to range/defaultMm for Y (65mm)");
        check(DesktopLogic.touchpadCaptureScale(0.0f, 0.0f, 100.0f) == 1.0f,
            "touchpadCaptureScale defaults to 1.0f when res and range absent");
        check(DesktopLogic.touchpadCaptureScale(-5.0f, -10.0f, 100.0f) == 1.0f,
            "touchpadCaptureScale defaults to 1.0f on negative values");
        check(Math.abs(DesktopLogic.touchpadCaptureScale(Float.NaN, 1200.0f, 100.0f) - 1.0f) < 1e-5f,
            "touchpadCaptureScale ignores NaN res and uses range");
        check(DesktopLogic.touchpadCaptureScale(Float.POSITIVE_INFINITY, Float.NaN, 100.0f) == 1.0f,
            "touchpadCaptureScale ignores non-finite values");
        check(DesktopLogic.touchpadCaptureScale(0.0f, 1200.0f, 0.0f) == 1.0f,
            "touchpadCaptureScale guards zero defaultMm");

        /* 28. GPU environment parity builders (profile.d, sshd_config.d, /etc/environment) */
        String sampleIcd = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        check(DesktopLogic.buildGpuProfile("", true, true, true).isEmpty()
            && DesktopLogic.buildGpuProfile(null, true, true, true).isEmpty(), "empty icd -> empty gpu profile");
        String gpFull = DesktopLogic.buildGpuProfile(sampleIcd, true, true, true);
        check(gpFull.contains("export VK_DRIVER_FILES='" + sampleIcd + "'\n")
            && gpFull.contains("export VK_ICD_FILENAMES='" + sampleIcd + "'\n")
            && gpFull.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && gpFull.contains("LIBGL_DRIVERS_PATH")
            && gpFull.contains("export MESA_LOADER_DRIVER_OVERRIDE=zink\n")
            && gpFull.contains("export GALLIUM_DRIVER=zink\n")
            && gpFull.contains("if [ -r " + DesktopLogic.ZINK_SHIM_GUEST + " ]; then")
            && gpFull.contains("export LD_PRELOAD=\"" + DesktopLogic.ZINK_SHIM_GUEST),
            "buildGpuProfile full zink + both VK vars + gated LD_PRELOAD");
        String gpNoZink = DesktopLogic.buildGpuProfile(sampleIcd, false, true, true);
        check(gpNoZink.contains("export VK_DRIVER_FILES='" + sampleIcd + "'\n")
            && gpNoZink.contains("export VK_ICD_FILENAMES='" + sampleIcd + "'\n")
            && !gpNoZink.contains("MESA_LOADER_DRIVER_OVERRIDE")
            && !gpNoZink.contains("GALLIUM_DRIVER")
            && !gpNoZink.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && !gpNoZink.contains("LIBGL_DRIVERS_PATH")
            && gpNoZink.contains("if [ -r " + DesktopLogic.ZINK_SHIM_GUEST + " ]; then"),
            "buildGpuProfile zink=false omits zink/EGL/DRI while keeping VK vars and LD_PRELOAD guard");
        String gpZinkNoDirs = DesktopLogic.buildGpuProfile(sampleIcd, true, false, false);
        check(!gpZinkNoDirs.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && !gpZinkNoDirs.contains("LIBGL_DRIVERS_PATH")
            && gpZinkNoDirs.contains("export MESA_LOADER_DRIVER_OVERRIDE=zink\n"),
            "buildGpuProfile gates EGL/DRI exports on existence flags");

        String sshRoot = DesktopLogic.buildSshdGpuConf(sampleIcd, "/root");
        check(sshRoot.startsWith(DesktopLogic.MANAGED_SH_MARKER + "\n")
            && sshRoot.contains("SetEnv PATH=/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:"
                + "/nix/var/nix/profiles/default/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            && sshRoot.contains("VK_DRIVER_FILES=" + sampleIcd + " VK_ICD_FILENAMES=" + sampleIcd)
            && !sshRoot.contains("LD_PRELOAD")
            && !sshRoot.contains("MESA_LOADER_DRIVER_OVERRIDE")
            && !sshRoot.contains("GALLIUM_DRIVER"),
            "buildSshdGpuConf root with icd and zero LD_PRELOAD/Zink");
        String sshDevNoIcd = DesktopLogic.buildSshdGpuConf("", "/home/dev/");
        check(sshDevNoIcd.startsWith(DesktopLogic.MANAGED_SH_MARKER + "\n")
            && sshDevNoIcd.contains("SetEnv PATH=/home/dev/.nix-profile/bin:/home/dev/.local/state/oronix/runtime/bin:")
            && !sshDevNoIcd.contains("VK_DRIVER_FILES")
            && !sshDevNoIcd.contains("VK_ICD_FILENAMES")
            && !sshDevNoIcd.contains("LD_PRELOAD"),
            "buildSshdGpuConf non-root without icd");
        check(DesktopLogic.buildSshdGpuConf(sampleIcd, "bad home").contains("SetEnv PATH=/root/.nix-profile/bin:"),
            "buildSshdGpuConf sanitizes invalid home to /root");
        check(DesktopLogic.shouldWriteManagedFile(null, sshRoot, DesktopLogic.MANAGED_SH_MARKER)
            && DesktopLogic.shouldWriteManagedFile(sshDevNoIcd, sshRoot, DesktopLogic.MANAGED_SH_MARKER)
            && !DesktopLogic.shouldWriteManagedFile(sshRoot, sshRoot, DesktopLogic.MANAGED_SH_MARKER)
            && !DesktopLogic.shouldWriteManagedFile("SetEnv FOO=bar\n", sshRoot, DesktopLogic.MANAGED_SH_MARKER),
            "buildSshdGpuConf integrates with shouldWriteManagedFile guard");

        String envFresh = DesktopLogic.updateManagedEnvBlock(null, sampleIcd);
        check(envFresh.equals(DesktopLogic.ENV_GPU_BLOCK_START + "\n"
                + "VK_DRIVER_FILES=" + sampleIcd + "\n"
                + "VK_ICD_FILENAMES=" + sampleIcd + "\n"
                + DesktopLogic.ENV_GPU_BLOCK_END + "\n")
            && !envFresh.contains("LD_PRELOAD")
            && !envFresh.contains("zink"),
            "updateManagedEnvBlock creates fresh block with zero LD_PRELOAD/Zink");
        String userEnv = "# custom env\nFOO=bar\n";
        String envWithUser = DesktopLogic.updateManagedEnvBlock(userEnv, sampleIcd);
        check(envWithUser.startsWith(userEnv)
            && envWithUser.contains("VK_DRIVER_FILES=" + sampleIcd + "\nVK_ICD_FILENAMES=" + sampleIcd + "\n")
            && envWithUser.equals(DesktopLogic.updateManagedEnvBlock(envWithUser, sampleIcd)),
            "updateManagedEnvBlock preserves user lines and is idempotent");
        String envUpdated = DesktopLogic.updateManagedEnvBlock(
            "TOP=1\n" + envFresh + "BOT=2\n", "/opt/turnip/freedreno_icd.aarch64.json");
        check(envUpdated.equals("TOP=1\n"
            + DesktopLogic.ENV_GPU_BLOCK_START + "\n"
            + "VK_DRIVER_FILES=/opt/turnip/freedreno_icd.aarch64.json\n"
            + "VK_ICD_FILENAMES=/opt/turnip/freedreno_icd.aarch64.json\n"
            + DesktopLogic.ENV_GPU_BLOCK_END + "\n"
            + "BOT=2\n"),
            "updateManagedEnvBlock replaces middle block in-place");
        check("TOP=1\nBOT=2\n".equals(DesktopLogic.updateManagedEnvBlock(envUpdated, "")),
            "updateManagedEnvBlock removes block cleanly when icd cleared");
        check("".equals(DesktopLogic.updateManagedEnvBlock(envFresh, "")),
            "updateManagedEnvBlock yields empty when only managed block existed");
        check(userEnv.equals(DesktopLogic.updateManagedEnvBlock(userEnv, "")),
            "updateManagedEnvBlock leaves unmanaged file untouched when icd empty");

        /* 29. Surgical Fix B: X11 IME keycode slot reuse cooldown helper */
        check(DesktopLogic.x11SlotReuseWaitMs(0L, 40L) == 40L, "0ms elapsed -> full 40ms guard");
        check(DesktopLogic.x11SlotReuseWaitMs(15L, 40L) == 25L, "15ms elapsed -> 25ms remaining");
        check(DesktopLogic.x11SlotReuseWaitMs(39L, 40L) == 1L, "39ms elapsed -> 1ms remaining");
        check(DesktopLogic.x11SlotReuseWaitMs(40L, 40L) == 0L, "40ms elapsed -> 0ms");
        check(DesktopLogic.x11SlotReuseWaitMs(60L, 40L) == 0L, "60ms elapsed -> 0ms");
        check(DesktopLogic.x11SlotReuseWaitMs(-5L, 40L) == 40L, "negative elapsed clamped -> full guard");
        check(DesktopLogic.x11SlotReuseWaitMs(10L, 0L) == 0L
            && DesktopLogic.x11SlotReuseWaitMs(10L, -10L) == 0L, "non-positive guard -> 0ms");

        /* 30. Per-display refresh mode selection (Fix 0.2) */
        /* LTPO regression: getRefreshRate()=120f while current mode is 60f must still pick 120Hz modeId=2 */
        DesktopLogic.DisplayRefreshChoice ltpo = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(1, 1440, 3168, 60f),
            new DesktopLogic.DisplayModeSpec[]{
                new DesktopLogic.DisplayModeSpec(1, 1440, 3168, 60f),
                new DesktopLogic.DisplayModeSpec(2, 1440, 3168, 120f),
            },
            120f);
        check(ltpo.modeId == 2 && Math.abs(ltpo.refreshHz - 120f) < 1e-3f && ltpo.refreshMhz() == 120000,
            "LTPO selects 120Hz modeId=2 instead of sticking on 60Hz modeId=1: " + ltpo.modeId + "@" + ltpo.refreshHz);

        /* 4K@60 current with 1080p@120 supported must NOT downgrade resolution */
        DesktopLogic.DisplayRefreshChoice keep4k = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(10, 3840, 2160, 60f),
            new DesktopLogic.DisplayModeSpec[]{
                new DesktopLogic.DisplayModeSpec(10, 3840, 2160, 60f),
                new DesktopLogic.DisplayModeSpec(11, 1920, 1080, 120f),
            },
            60f);
        check(keep4k.modeId == 10 && Math.abs(keep4k.refreshHz - 60f) < 1e-3f && keep4k.refreshMhz() == 60000,
            "4K@60 ignores 1080p@120: " + keep4k.modeId + "@" + keep4k.refreshHz);

        /* 1440p@144 chooses highest supported same-resolution mode */
        DesktopLogic.DisplayRefreshChoice qhd144 = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(1, 2560, 1440, 60f),
            new DesktopLogic.DisplayModeSpec[]{
                new DesktopLogic.DisplayModeSpec(1, 2560, 1440, 60f),
                new DesktopLogic.DisplayModeSpec(2, 2560, 1440, 120f),
                new DesktopLogic.DisplayModeSpec(3, 2560, 1440, 144f),
            },
            60f);
        check(qhd144.modeId == 3 && Math.abs(qhd144.refreshHz - 144f) < 1e-3f && qhd144.refreshMhz() == 144000,
            "1440p picks 144Hz modeId=3: " + qhd144.modeId + "@" + qhd144.refreshHz);

        /* 59.94 vs 60.0 stays on current mode within 0.5Hz tolerance */
        DesktopLogic.DisplayRefreshChoice ntsc = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(5, 1920, 1080, 59.94f),
            new DesktopLogic.DisplayModeSpec[]{
                new DesktopLogic.DisplayModeSpec(5, 1920, 1080, 59.94f),
                new DesktopLogic.DisplayModeSpec(6, 1920, 1080, 60.0f),
            },
            60.0f);
        check(ntsc.modeId == 5 && Math.abs(ntsc.refreshHz - 59.94f) < 1e-3f && ntsc.refreshMhz() == 59940,
            "59.94 vs 60.0 stays on current mode within 0.5Hz tolerance");

        /* 240.5Hz preferred cap ignores 360Hz and selects 240Hz */
        DesktopLogic.DisplayRefreshChoice cap240 = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(1, 1920, 1080, 60f),
            new DesktopLogic.DisplayModeSpec[]{
                new DesktopLogic.DisplayModeSpec(1, 1920, 1080, 60f),
                new DesktopLogic.DisplayModeSpec(2, 1920, 1080, 240f),
                new DesktopLogic.DisplayModeSpec(3, 1920, 1080, 360f),
            },
            60f);
        check(cap240.modeId == 2 && Math.abs(cap240.refreshHz - 240f) < 1e-3f,
            "240.5Hz cap selects 240Hz and skips 360Hz");

        /* Null/invalid fallbacks and malformed supported entries */
        DesktopLogic.DisplayRefreshChoice nullCur = DesktopLogic.selectPreferredDisplayMode(null, null, 90f);
        check(nullCur.modeId == 0 && Math.abs(nullCur.refreshHz - 90f) < 1e-3f && nullCur.refreshMhz() == 90000,
            "null current uses valid fallback");
        DesktopLogic.DisplayRefreshChoice badFallback = DesktopLogic.selectPreferredDisplayMode(null, null, Float.NaN);
        check(badFallback.modeId == 0 && Math.abs(badFallback.refreshHz - 60f) < 1e-3f,
            "NaN fallback defaults to 60Hz");
        DesktopLogic.DisplayRefreshChoice lowFallback = DesktopLogic.selectPreferredDisplayMode(null, null, 10f);
        DesktopLogic.DisplayRefreshChoice highFallback = DesktopLogic.selectPreferredDisplayMode(null, null, 600f);
        check(Math.abs(lowFallback.refreshHz - 60f) < 1e-3f && Math.abs(highFallback.refreshHz - 60f) < 1e-3f,
            "out-of-range fallback defaults to 60Hz");
        DesktopLogic.DisplayRefreshChoice badEntries = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(-1, 1920, 1080, 0f),
            new DesktopLogic.DisplayModeSpec[]{
                null,
                new DesktopLogic.DisplayModeSpec(0, 1920, 1080, 120f),
                new DesktopLogic.DisplayModeSpec(4, 1920, 1080, Float.NaN),
                new DesktopLogic.DisplayModeSpec(5, 1920, 1080, 90f),
            },
            75f);
        check(badEntries.modeId == 5 && Math.abs(badEntries.refreshHz - 90f) < 1e-3f,
            "skips null/invalid entries and picks valid 90Hz mode");
        DesktopLogic.DisplayRefreshChoice negIdOnly = DesktopLogic.selectPreferredDisplayMode(
            new DesktopLogic.DisplayModeSpec(-3, 1920, 1080, Float.POSITIVE_INFINITY), null, 75f);
        check(negIdOnly.modeId == 0 && Math.abs(negIdOnly.refreshHz - 75f) < 1e-3f,
            "clamps negative current modeId to 0 and uses valid fallback");

        /* 31. Hardware keyboard detection, external IME binding suppression, and soft-IME auto-show policy */
        check(!DesktopLogic.isHardwareKeyboardActive(false, false, false),
            "hwKbd: touch-only -> false");
        check(DesktopLogic.isHardwareKeyboardActive(false, false, true),
            "hwKbd: USB-C/BT config lag with external alpha keyboard -> true");
        check(!DesktopLogic.isHardwareKeyboardActive(false, true, false),
            "hwKbd: NOKEYS without external alpha keyboard -> false");
        check(DesktopLogic.isHardwareKeyboardActive(false, true, true),
            "hwKbd: NOKEYS with external alpha keyboard -> true");
        check(!DesktopLogic.isHardwareKeyboardActive(true, false, false),
            "hwKbd: folded tablet pogo keyboard without external alpha device -> false");
        check(DesktopLogic.isHardwareKeyboardActive(true, false, true),
            "hwKbd: ColorOS hardKeyboardHidden=YES override with external alpha keyboard -> true");
        check(DesktopLogic.isHardwareKeyboardActive(true, true, false),
            "hwKbd: standard visible config keyboard -> true");
        check(DesktopLogic.isHardwareKeyboardActive(true, true, true),
            "hwKbd: both config and external alpha keyboard active -> true");

        String[] hwModes = { null, "", "   ", "direct", "  DIRECT ", "unknown", "android_ime", "  ANDROID_IME " };
        for (boolean hw : new boolean[]{ false, true }) {
            for (boolean ov : new boolean[]{ false, true }) {
                for (String mode : hwModes) {
                    check(!DesktopLogic.shouldSuppressAndroidImeBinding(false, hw, mode, ov),
                        "suppressBind: single-screen always false (hw=" + hw + ", mode=" + mode + ", ov=" + ov + ")");
                    check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, false, mode, ov),
                        "suppressBind: external touchpad-only always false (mode=" + mode + ", ov=" + ov + ")");
                }
            }
        }
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, ExternalDisplayLogic.HW_KBD_DIRECT, false),
            "suppressBind: external + hwKbd + direct -> true");
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, "  DIRECT ", false),
            "suppressBind: external + hwKbd + padded DIRECT -> true");
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, null, false),
            "suppressBind: null normalizes to direct -> true");
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, "", false),
            "suppressBind: empty normalizes to direct -> true");
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, "   ", false),
            "suppressBind: blank normalizes to direct -> true");
        check(DesktopLogic.shouldSuppressAndroidImeBinding(true, true, "unknown", false),
            "suppressBind: unknown normalizes to direct -> true");
        check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, true, ExternalDisplayLogic.HW_KBD_DIRECT, true),
            "suppressBind: manual override disables suppression in direct mode");
        check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, true, null, true),
            "suppressBind: manual override disables suppression even when mode is null");
        check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, true, ExternalDisplayLogic.HW_KBD_ANDROID_IME, false),
            "suppressBind: android_ime mode does not suppress binding");
        check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, true, "  ANDROID_IME ", false),
            "suppressBind: padded uppercase ANDROID_IME does not suppress binding");
        check(!DesktopLogic.shouldSuppressAndroidImeBinding(true, true, ExternalDisplayLogic.HW_KBD_ANDROID_IME, true),
            "suppressBind: android_ime with manual override -> false");

        for (boolean autoDis : new boolean[]{ false, true }) {
            for (boolean supAuto : new boolean[]{ false, true }) {
                for (boolean hw : new boolean[]{ false, true }) {
                    for (boolean supBind : new boolean[]{ false, true }) {
                        boolean expected = !autoDis && !supAuto && !hw && !supBind;
                        boolean actual = DesktopLogic.shouldAutoShowSoftIme(autoDis, supAuto, hw, supBind);
                        check(actual == expected,
                            "autoShowSoftIme(" + autoDis + "," + supAuto + "," + hw + "," + supBind + ")=" + actual);
                        if (hw) {
                            check(!actual, "autoShowSoftIme: hwKbd ALWAYS blocks auto-show");
                        }
                    }
                }
            }
        }
        check(DesktopLogic.shouldAutoShowSoftIme(false, false, false, false),
            "autoShowSoftIme: touch-only unrestricted field allows auto-show");

        /* 31. X11 IME CJK ordering, pacing, uppercase Latin-1, and multi-device XKB slot safety */
        check(DesktopLogic.x11KeyStepWaitMs(0L, 16L) == 16L, "keyStepWait: 0ms -> 16ms");
        check(DesktopLogic.x11KeyStepWaitMs(5L, 16L) == 11L, "keyStepWait: 5ms -> 11ms");
        check(DesktopLogic.x11KeyStepWaitMs(16L, 16L) == 0L, "keyStepWait: 16ms -> 0ms");
        check(DesktopLogic.x11KeyStepWaitMs(25L, 16L) == 0L, "keyStepWait: 25ms -> 0ms");
        check(DesktopLogic.x11KeyStepWaitMs(-3L, 16L) == 16L, "keyStepWait: negative elapsed clamped");
        check(DesktopLogic.x11KeyStepWaitMs(4L, 0L) == 0L
            && DesktopLogic.x11KeyStepWaitMs(4L, -1L) == 0L, "keyStepWait: non-positive step -> 0ms");

        /* Uppercase Latin-1 single-keycode remap uses spk=2 [sym, sym]; lowercase/CJK/symbol use spk=1 */
        check(DesktopLogic.x11IsUppercaseLatin1Keysym('A')
            && DesktopLogic.x11IsUppercaseLatin1Keysym('H')
            && DesktopLogic.x11IsUppercaseLatin1Keysym('Z')
            && DesktopLogic.x11IsUppercaseLatin1Keysym(0x00c0)
            && DesktopLogic.x11IsUppercaseLatin1Keysym(0x00de)
            && !DesktopLogic.x11IsUppercaseLatin1Keysym(0x00d7) /* multiplication sign */
            && !DesktopLogic.x11IsUppercaseLatin1Keysym('a')
            && !DesktopLogic.x11IsUppercaseLatin1Keysym('0')
            && !DesktopLogic.x11IsUppercaseLatin1Keysym(0x01004e2d),
            "uppercase Latin-1 keysym detection");
        byte[] mapUpperH = DesktopLogic.x11ChangeKeyboardMappingSingle(248, 'H');
        check(mapUpperH.length == 16 && mapUpperH[0] == 100 && mapUpperH[1] == 1 && mapUpperH[2] == 4
            && (mapUpperH[4] & 0xff) == 248 && mapUpperH[5] == 2
            && (mapUpperH[8] & 0xff) == 'H' && mapUpperH[9] == 0
            && (mapUpperH[12] & 0xff) == 'H' && mapUpperH[13] == 0,
            "uppercase H uses spk=2 [H, H] to prevent ALPHABETIC lowercasing");
        byte[] mapMul = DesktopLogic.x11ChangeKeyboardMappingSingle(247, 0x00d7);
        check(mapMul.length == 12 && mapMul[2] == 3 && mapMul[5] == 1 && (mapMul[8] & 0xff) == 0xd7,
            "0x00d7 multiplication sign uses spk=1");
        byte[] mapCjk = DesktopLogic.x11ChangeKeyboardMappingSingle(246, DesktopLogic.x11KeysymForCodePoint('中'));
        check(mapCjk.length == 12 && mapCjk[0] == 100 && mapCjk[1] == 1 && mapCjk[2] == 3
            && (mapCjk[4] & 0xff) == 246 && mapCjk[5] == 1
            && (mapCjk[8] & 0xff) == 0x2d && (mapCjk[9] & 0xff) == 0x4e && mapCjk[10] == 0 && mapCjk[11] == 1,
            "CJK char uses spk=1 [0x01004e2d]");
        byte[] mapEmoji = DesktopLogic.x11ChangeKeyboardMappingSingle(245, DesktopLogic.x11KeysymForCodePoint(0x1f600));
        check(mapEmoji.length == 12 && mapEmoji[5] == 1
            && (mapEmoji[8] & 0xff) == 0x00 && (mapEmoji[9] & 0xff) == 0xf6
            && (mapEmoji[10] & 0xff) == 0x01 && (mapEmoji[11] & 0xff) == 0x01,
            "supplementary emoji uses spk=1 [0x0101f600]");

        /* XInput ListInputDevices wire request and keyboard device ID extraction */
        byte[] xiReq = DesktopLogic.x11ListInputDevices(131);
        check(xiReq.length == 4 && (xiReq[0] & 0xff) == 131 && xiReq[1] == 2 && xiReq[2] == 1 && xiReq[3] == 0,
            "XI_ListInputDevices request packet");
        byte[] xiHdr = new byte[32];
        xiHdr[0] = 1; xiHdr[8] = 6; /* 6 devices: pointers + keyboards + duplicate */
        byte[] xiBody = new byte[6 * 8];
        /* dev 2: IsXPointer(0), dev 3: IsXKeyboard(1), dev 4: IsXExtensionPointer(4),
         * dev 5: IsXExtensionKeyboard(3), dev 9: IsXExtensionKeyboard(3), dev 5 dup */
        xiBody[0 * 8 + 4] = 2; xiBody[0 * 8 + 6] = 0;
        xiBody[1 * 8 + 4] = 3; xiBody[1 * 8 + 6] = 1;
        xiBody[2 * 8 + 4] = 4; xiBody[2 * 8 + 6] = 4;
        xiBody[3 * 8 + 4] = 5; xiBody[3 * 8 + 6] = 3;
        xiBody[4 * 8 + 4] = 9; xiBody[4 * 8 + 6] = 3;
        xiBody[5 * 8 + 4] = 5; xiBody[5 * 8 + 6] = 3;
        int[] kbdDevs = DesktopLogic.x11ParseKeyboardDeviceIds(xiHdr, xiBody);
        check(java.util.Arrays.equals(kbdDevs, new int[]{ 3, 5, 9 }),
            "parses unique X11 keyboard device IDs [3, 5, 9]: " + java.util.Arrays.toString(kbdDevs));
        check(DesktopLogic.x11ParseKeyboardDeviceIds(null, xiBody).length == 0
            && DesktopLogic.x11ParseKeyboardDeviceIds(new byte[8], xiBody).length == 0,
            "handles null/short ListInputDevices reply safely");

        /* XkbGetMap wire request */
        byte[] xkbReq = DesktopLogic.x11XkbGetMapRequest(135, 5, DesktopLogic.X11_XKB_MAP_INSPECT_MASK);
        check(xkbReq.length == 28 && (xkbReq[0] & 0xff) == 135 && xkbReq[1] == 8 && xkbReq[2] == 7
            && xkbReq[4] == 5 && xkbReq[5] == 0 && xkbReq[6] == 0x16 && xkbReq[7] == 0,
            "XkbGetMap full=0x16 request packet");

        /* Multi-device XKB map intersection (modeling live Xwayland dev 5 XTEST vs dev 9 MIN_XKB_KEYMAP) */
        boolean[] hardUnsafe = new boolean[256];
        boolean[] softUnsafe = new boolean[256];
        boolean[] occupied = new boolean[256];
        boolean[] unicodeOwned = new boolean[256];
        hardUnsafe[23] = true; /* Tab */
        hardUnsafe[36] = true; /* Return */

        /* Core GetKeyboardMapping from active dev 9: kc=92 looks empty, kc=248 has leftover Unicode '中',
         * kc=249 has non-Unicode multi-sym [Unicode, Latin-1] (must count as occupied, not unicodeOwned). */
        int coreLo = 8, coreCnt = 248, coreSpk = 2;
        byte[] coreBody = new byte[coreCnt * coreSpk * 4];
        putLe32(coreBody, (248 - coreLo) * coreSpk * 4, 0x01004e2d);
        putLe32(coreBody, (249 - coreLo) * coreSpk * 4, 0x01006587);
        putLe32(coreBody, (249 - coreLo) * coreSpk * 4 + 4, 'x');
        DesktopLogic.x11MarkCoreKeyboardMapping(coreLo, coreCnt, coreSpk, coreBody, occupied, unicodeOwned);
        check(unicodeOwned[248] && !occupied[248], "core single Unicode slot marked unicodeOwned, not occupied");
        check(occupied[249] && !unicodeOwned[249], "core mixed [Unicode, x] slot marked occupied");

        /* XkbGetMap reply for XTEST dev 5 covering kc=92..97 + ModMap(92=Mod5, 203=Mod1, 204=Mod1):
         * kc=92: ISO_Level3_Shift + KeyAction + Mod5 (MUST be rejected!)
         * kc=93: kt0=8, width=2, empty syms (softUnsafe)
         * kc=94: kt0=11, width=4, empty syms (softUnsafe)
         * kc=95: clean ONE_LEVEL empty
         * kc=96: clean ONE_LEVEL leftover Unicode '文'
         * kc=97: Home (0xff50) (occupied) */
        byte[][] dev5Reply = buildSyntheticXkbMapReply(
            5, 92,
            new int[][]{
                { 0, 1, 1, 0xfe03 },          /* kc=92 ISO_Level3_Shift */
                { 8, 1, 2, 0, 0 },            /* kc=93 multi-level type 8 */
                { 11, 1, 4, 0, 0, 0, 0 },     /* kc=94 multi-level type 11 */
                { 0, 0, 0 },                  /* kc=95 clean empty */
                { 0, 1, 1, 0x01006587 },      /* kc=96 clean unicodeOwned */
                { 0, 1, 1, 0xff50 },          /* kc=97 Home */
            },
            92, new int[]{ 1, 0, 0, 0, 0, 0 }, /* kc=92 has 1 KeyAction */
            new int[][]{ { 92, 0x80 }, { 203, 0x08 }, { 204, 0x08 } } /* ModMap */
        );
        check(DesktopLogic.x11MarkXkbMapKeycodes(dev5Reply[0], dev5Reply[1],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "parses synthetic dev 5 XkbGetMap reply");
        check(hardUnsafe[92] && occupied[92], "dev 5 marks kc=92 hardUnsafe + occupied");
        check(softUnsafe[93] && softUnsafe[94] && !hardUnsafe[93], "dev 5 marks kc=93,94 softUnsafe");
        check(!hardUnsafe[95] && !softUnsafe[95] && !occupied[95], "dev 5 leaves kc=95 clean");
        check(unicodeOwned[96] && !occupied[96] && !hardUnsafe[96], "dev 5 marks kc=96 unicodeOwned");
        check(occupied[97], "dev 5 marks kc=97 Home occupied");
        check(hardUnsafe[203] && hardUnsafe[204], "dev 5 marks ModMap kc=203,204 hardUnsafe");

        /* Reject replies containing unparsed KeyTypes (present & 0x01) or truncated bodies */
        byte[] badHdr = dev5Reply[0].clone();
        badHdr[12] |= 0x01;
        check(!DesktopLogic.x11MarkXkbMapKeycodes(badHdr, dev5Reply[1],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "rejects KeyTypes present=0x01");
        check(!DesktopLogic.x11MarkXkbMapKeycodes(dev5Reply[0], new byte[4],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "rejects truncated XkbGetMap body");

        /* Mark lower keycodes occupied so slot selection focuses on our test range [92..249] */
        for (int kc = 9; kc < 92; kc++) occupied[kc] = true;
        for (int kc = 98; kc <= 247; kc++) {
            if (kc < 240 && kc != 203 && kc != 204) occupied[kc] = true;
        }
        int[] picked = DesktopLogic.x11SelectKeycodeSlots(8, 255, hardUnsafe, softUnsafe, occupied, 32);
        /* Expect descending clean slots: 255..250 (6), 248 (1, unicodeOwned), 247..240 (8), 96 (1), 95 (1) = 17 */
        check(picked.length == 17 && picked[0] == 255 && picked[5] == 250 && picked[6] == 248
            && picked[7] == 247 && picked[14] == 240 && picked[15] == 96 && picked[16] == 95,
            "selects descending clean high slots and rejects kc=92,93,94,97,203,204,249: "
                + java.util.Arrays.toString(picked));

        /* Tier 2 fallback: when < 4 Tier 1 slots exist, allow softUnsafe but NEVER hardUnsafe/occupied */
        boolean[] t2Hard = new boolean[256];
        boolean[] t2Soft = new boolean[256];
        boolean[] t2Occ = new boolean[256];
        for (int kc = 0; kc < 256; kc++) t2Occ[kc] = true;
        t2Occ[240] = false; t2Occ[241] = false; /* 2 clean Tier 1 slots */
        t2Occ[93] = false; t2Soft[93] = true;   /* softUnsafe */
        t2Occ[94] = false; t2Soft[94] = true;   /* softUnsafe */
        t2Occ[92] = false; t2Hard[92] = true;   /* hardUnsafe: must NEVER be picked */
        int[] t2Picked = DesktopLogic.x11SelectKeycodeSlots(8, 255, t2Hard, t2Soft, t2Occ, 8);
        check(java.util.Arrays.equals(t2Picked, new int[]{ 241, 240, 94, 93 }),
            "Tier 2 fallback adds softUnsafe slots without ever picking hardUnsafe kc=92: "
                + java.util.Arrays.toString(t2Picked));

        /* End-to-end slot/cooldown/pacing simulation:
         * 1. Multi-char CJK ("中文输入"), repeated chars ("哈哈哈哈"), mixed ASCII+uppercase+CJK+newlines,
         *    >slotCount wrap-around, rapid back-to-back commits ("中文" + "输入"), and MappingNotify clearing syms
         *    WITHOUT defeating slot reuse guard. */
        checkX11PacingAndSlotSimulation();

        /* RECIPE_WINE matching and launch script hygiene */
        for (String w : new String[]{
                "wine", "wine64", "oronix-wine", "winecfg", "wineboot", "wineconsole",
                "box64", "oronix-box64",
                "explorer.exe", "regedit", "msiexec", "winefile", "notepad", "game.exe" }) {
            check(DesktopLogic.matchRecipe(w, "", "") == DesktopLogic.RECIPE_WINE, "wine recipe execBase: " + w);
            check(DesktopLogic.matchRecipe(w.toUpperCase(Locale.US), "", "") == DesktopLogic.RECIPE_WINE,
                "wine recipe uppercase execBase: " + w);
            check(DesktopLogic.matchRecipe("", w, "") == DesktopLogic.RECIPE_WINE, "wine recipe wmClass: " + w);
        }
        check(DesktopLogic.matchRecipe(".exe", "", "") == DesktopLogic.RECIPE_NONE,
            "bare .exe does not match RECIPE_WINE");
        check(DesktopLogic.matchRecipe("sh", "", "wine-extension-txt.desktop") == DesktopLogic.RECIPE_WINE,
            "wine- prefix desktop key matches RECIPE_WINE");
        check(DesktopLogic.matchRecipe("sh", "", "builtin:wine-run") == DesktopLogic.RECIPE_WINE
            && DesktopLogic.matchRecipe("sh", "", "builtin:wine-dxvk") == DesktopLogic.RECIPE_WINE
            && DesktopLogic.matchRecipe("oronix-wine", "", "builtin:wine-cfg") == DesktopLogic.RECIPE_WINE,
            "builtin:wine- keys match RECIPE_WINE");
        check(DesktopLogic.matchRecipe("sh", "code", "wine-vscode.desktop") == DesktopLogic.RECIPE_WINE
            && DesktopLogic.matchRecipe("sh", "discord", "builtin:wine-run") == DesktopLogic.RECIPE_WINE
            && DesktopLogic.matchRecipe("sh", "wps", "wine-Programs-WPS-WPS.desktop") == DesktopLogic.RECIPE_WINE,
            "wine-/builtin:wine- prefix wins before wmClass Electron/X11 fallback");
        check(DesktopLogic.matchRecipe("oronix-wine", "code", "app.desktop") == DesktopLogic.RECIPE_WINE,
            "execBase oronix-wine wins over Electron wmClass");
        check(DesktopLogic.matchRecipe("wineglass", "", "swine.desktop") == DesktopLogic.RECIPE_NONE
            && DesktopLogic.matchRecipe("sh", "", "my-wine-tool.desktop") == DesktopLogic.RECIPE_NONE,
            "non-wine names do not falsely match RECIPE_WINE");

        String wineScript = DesktopLogic.buildLaunchScript(
            "oronix-wine winecfg", "oronix-wine", "", "builtin:wine-cfg", "", false, true, true, "", "BOX64_LOG=1\n");
        check(wineScript.contains("unset DISPLAY\n"), "wine recipe unsets DISPLAY for winewayland.drv");
        check(wineScript.contains("export WAYLAND_DISPLAY=\"${WAYLAND_DISPLAY:-wayland-0}\"\n"),
            "wine recipe sets WAYLAND_DISPLAY default");
        check(wineScript.contains("export MALLOC_MMAP_THRESHOLD_=\"${MALLOC_MMAP_THRESHOLD_:-0}\"\n"),
            "wine recipe avoids Android SELinux execheap");
        check(wineScript.contains("export BOX64_LOG=\"${BOX64_LOG:-0}\"\n")
            && wineScript.contains("export BOX64_NOBANNER=\"${BOX64_NOBANNER:-1}\"\n"),
            "wine recipe sets quiet Box64 defaults");
        check(!wineScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE")
            && !wineScript.contains("unset LD_PRELOAD")
            && !wineScript.contains("--ozone-platform"),
            "wine recipe preserves Zink/LD_PRELOAD and injects no Electron/X11 flags");
        check(wineScript.indexOf("export BOX64_LOG=\"${BOX64_LOG:-0}\"") < wineScript.indexOf("export BOX64_LOG='1'"),
            "wine recipe allows extraEnv to override default BOX64_LOG");
        check(wineScript.endsWith("exec oronix-wine winecfg"), "wine recipe preserves exact exec line");

        System.out.println("DesktopLogicTest: ALL PASSED");
    }

    private static void putLe32(byte[] buf, int off, int v) {
        buf[off] = (byte) v;
        buf[off + 1] = (byte) (v >>> 8);
        buf[off + 2] = (byte) (v >>> 16);
        buf[off + 3] = (byte) (v >>> 24);
    }

    /** Builds a wire-accurate synthetic XkbGetMap reply (present = 0x16: KeySyms | KeyActions | ModifierMap). */
    private static byte[][] buildSyntheticXkbMapReply(
            int devId, int firstKc, int[][] symRows, int firstActKc, int[] actCounts, int[][] modPairs) {
        byte[] hdr = new byte[32];
        hdr[0] = 1;
        hdr[1] = (byte) devId;
        hdr[10] = 8;
        hdr[11] = (byte) 255;
        hdr[12] = 0x16; /* KeySyms | ModifierMap | KeyActions */
        hdr[17] = (byte) firstKc;
        hdr[20] = (byte) symRows.length;
        int totalSyms = 0;
        for (int[] row : symRows) totalSyms += row.length - 3;
        hdr[18] = (byte) totalSyms; hdr[19] = (byte) (totalSyms >>> 8);
        hdr[21] = (byte) firstActKc;
        int totalActs = 0;
        for (int c : actCounts) totalActs += c;
        hdr[22] = (byte) totalActs; hdr[23] = (byte) (totalActs >>> 8);
        hdr[24] = (byte) actCounts.length;

        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        /* Extra 8-byte XKB fixed header (bytes 32..39) */
        bos.write(modPairs.length); /* nModMapKeys */
        bos.write(modPairs.length); /* totalModMapKeys */
        for (int z = 0; z < 6; z++) bos.write(0);
        /* Section 1: KeySyms */
        for (int[] row : symRows) {
            int kt0 = row[0], groups = row[1], width = row[2];
            int nSyms = row.length - 3;
            bos.write(kt0); bos.write(0); bos.write(0); bos.write(0);
            bos.write(groups); bos.write(width);
            bos.write(nSyms & 0xff); bos.write((nSyms >>> 8) & 0xff);
            for (int j = 0; j < nSyms; j++) {
                int s = row[3 + j];
                bos.write(s & 0xff); bos.write((s >>> 8) & 0xff);
                bos.write((s >>> 16) & 0xff); bos.write((s >>> 24) & 0xff);
            }
        }
        /* Section 2: KeyActions (counts padded to 4 + totalActs * 8 bytes) */
        int actPad = (actCounts.length + 3) & ~3;
        for (int i = 0; i < actPad; i++) bos.write(i < actCounts.length ? actCounts[i] : 0);
        for (int i = 0; i < totalActs * 8; i++) bos.write(0);
        /* Section 3: ModifierMap ((kc, mods) pairs padded to 4) */
        int modPad = (modPairs.length * 2 + 3) & ~3;
        for (int i = 0; i < modPairs.length; i++) {
            bos.write(modPairs[i][0]);
            bos.write(modPairs[i][1]);
        }
        for (int i = modPairs.length * 2; i < modPad; i++) bos.write(0);
        return new byte[][]{ hdr, bos.toByteArray() };
    }

    /**
     * Simulates X11ImeBridge.Conn.typeText's slot allocation, MappingNotify handling, per-key 16ms
     * pacing, and 40ms slot-reuse guard against a virtual 1-entry-cache XEmbed receiver (WPS model).
     */
    private static void checkX11PacingAndSlotSimulation() {
        final int[] slotKcs = { 248, 247, 246, 245, 244, 243 }; /* small 6-slot pool to force wraparound */
        final int slotCount = slotKcs.length;
        final int[] syms = new int[slotCount];
        final long[] slotUsedMs = new long[slotCount];
        final java.util.Map<Integer, Integer> liveKeymap = new java.util.HashMap<>();
        liveKeymap.put(36, (int) '\n');
        liveKeymap.put(23, (int) '\t');
        int nextSlot = 0;
        long nowMs = 100L;
        long lastKeyEmitMs = -1L;
        long minInterKeyGapMs = Long.MAX_VALUE;
        long minSlotReuseGapMs = Long.MAX_VALUE;
        StringBuilder received = new StringBuilder();

        String[] commits = {
            "中文",                         /* commit 1 */
            "输入",                         /* commit 2 (0ms gap after commit 1!) */
            "哈哈哈哈",                     /* repeated chars */
            "Hello, 世界!\r\n第二行\t测试", /* mixed uppercase/lowercase/ASCII/CJK/CRLF/tab */
            "一二三四五六七八九十甲乙丙丁"  /* 14 unique chars > 6 slots (forces wraparound) */
        };
        for (int cIdx = 0; cIdx < commits.length; cIdx++) {
            /* Simulate an external MappingNotify arriving between commits 0 and 1 (clears syms, NOT slotUsedMs). */
            if (cIdx == 1) java.util.Arrays.fill(syms, 0);

            String text = commits[cIdx];
            int len = text.length();
            int i = 0;
            while (i < len) {
                int[] kcs = new int[Math.min(slotCount, len - i)];
                int[] kSlots = new int[kcs.length];
                int kLen = 0;
                boolean[] touched = new boolean[slotCount];
                boolean[] dirty = new boolean[slotCount];
                int touchedCount = 0;
                while (i < len && kLen < kcs.length) {
                    int cp = Character.codePointAt(text, i);
                    int step = Character.charCount(cp);
                    if (cp == '\r') {
                        if (i + 1 < len && text.charAt(i + 1) == '\n') {
                            i += 2; kSlots[kLen] = -1; kcs[kLen++] = 36; continue;
                        }
                        i += step; continue;
                    }
                    if (cp == '\n') { i += step; kSlots[kLen] = -1; kcs[kLen++] = 36; continue; }
                    if (cp == '\t') { i += step; kSlots[kLen] = -1; kcs[kLen++] = 23; continue; }
                    int sym = DesktopLogic.x11KeysymForCodePoint(cp);
                    if (sym == 0) { i += step; continue; }
                    int slot = -1;
                    for (int s = 0; s < slotCount; s++) if (syms[s] == sym) { slot = s; break; }
                    if (slot < 0) {
                        if (touchedCount >= slotCount) break;
                        slot = nextSlot;
                        while (touched[slot]) slot = (slot + 1) % slotCount;
                        syms[slot] = sym;
                        dirty[slot] = true;
                        nextSlot = (slot + 1) % slotCount;
                    }
                    if (!touched[slot]) { touched[slot] = true; touchedCount++; }
                    kSlots[kLen] = slot;
                    kcs[kLen++] = slotKcs[slot];
                    i += step;
                }

                long reuseWait = 0L;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s] && slotUsedMs[s] != 0L) {
                        long w = DesktopLogic.x11SlotReuseWaitMs(nowMs - slotUsedMs[s], 40L);
                        if (w > reuseWait) reuseWait = w;
                    }
                }
                nowMs += reuseWait;

                boolean remapped = false;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s]) {
                        if (slotUsedMs[s] != 0L) {
                            minSlotReuseGapMs = Math.min(minSlotReuseGapMs, nowMs - slotUsedMs[s]);
                        }
                        byte[] pkt = DesktopLogic.x11ChangeKeyboardMappingSingle(slotKcs[s], syms[s]);
                        /* Verify uppercase Latin-1 uses spk=2 [sym, sym] so level-0 stays uppercase */
                        int spk = pkt[5] & 0xff;
                        int decodedSym = (pkt[8] & 0xff) | ((pkt[9] & 0xff) << 8)
                            | ((pkt[10] & 0xff) << 16) | ((pkt[11] & 0xff) << 24);
                        if (DesktopLogic.x11IsUppercaseLatin1Keysym(decodedSym)) {
                            check(spk == 2, "uppercase remap must use spk=2");
                        }
                        liveKeymap.put(slotKcs[s], decodedSym);
                        remapped = true;
                    }
                }
                if (remapped) nowMs += 15L; /* MAP_SYNC_DELAY_MS */

                for (int k = 0; k < kLen; k++) {
                    if (lastKeyEmitMs >= 0L) {
                        nowMs += DesktopLogic.x11KeyStepWaitMs(nowMs - lastKeyEmitMs, 16L);
                        minInterKeyGapMs = Math.min(minInterKeyGapMs, nowMs - lastKeyEmitMs);
                    }
                    int sym = liveKeymap.get(kcs[k]);
                    int cp = (sym & 0xff000000) == 0x01000000 ? (sym & 0x00ffffff) : sym;
                    received.appendCodePoint(cp);
                    lastKeyEmitMs = nowMs;
                    if (kSlots[k] >= 0) slotUsedMs[kSlots[k]] = nowMs;
                }
            }
        }
        String expected = "中文输入哈哈哈哈Hello, 世界!\n第二行\t测试一二三四五六七八九十甲乙丙丁";
        check(expected.equals(received.toString()),
            "X11 IME simulation exact text order: got=" + received);
        check(minInterKeyGapMs >= 16L,
            "every XTEST key pair spaced by >= 16ms (min=" + minInterKeyGapMs + "ms)");
        check(minSlotReuseGapMs >= 40L,
            "every slot remap respects >= 40ms reuse guard even across MappingNotify (min=" + minSlotReuseGapMs + "ms)");

        /* Regression test for Bug #3: after MappingNotify clears syms (without clearing slotUsedMs),
         * remapping a slot used 5ms ago MUST still wait 35ms even though syms[slot] was 0. */
        long postNotifyUsedMs = 500L;
        long postNotifyNowMs = 505L;
        long postNotifyWait = DesktopLogic.x11SlotReuseWaitMs(postNotifyNowMs - postNotifyUsedMs, 40L);
        check(postNotifyWait == 35L, "post-MappingNotify slot reuse waits remaining 35ms: got=" + postNotifyWait);
    }

    private static int countSubstr(String text, String sub) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static String evalXdgConfigDirs(String initial, String snippet) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", snippet + "printf '%s' \"$XDG_CONFIG_DIRS\"");
            if (initial == null) pb.environment().remove("XDG_CONFIG_DIRS");
            else pb.environment().put("XDG_CONFIG_DIRS", initial);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "sh exit " + rc);
            return new String(out, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("sh eval failed: " + e.getMessage(), e);
        }
    }
}
