package today.honkai.oronix.distro;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import today.honkai.oronix.core.GuestConfigLogic;

public final class DesktopEntryLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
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
        DesktopEntryLogic.ParsedEntry e = DesktopEntryLogic.parseDesktopEntry(ff, Locale.SIMPLIFIED_CHINESE);
        check(e != null, "firefox parsed");
        check("火狐浏览器".equals(e.name), "localized zh_CN name: " + e.name);
        check("/usr/lib/firefox/firefox".equals(e.execClean), "stripped %u: " + e.execClean);
        check("firefox".equals(e.execBase), "execBase: " + e.execBase);
        check(!e.terminal && !e.noDisplay, "flags");

        /* 2. mpv trailing -- and quoted field codes */
        String mpv = "[Desktop Entry]\nType=Application\nName=mpv\nExec=mpv --player-operation-mode=pseudo-gui -- %U\n";
        DesktopEntryLogic.ParsedEntry me = DesktopEntryLogic.parseDesktopEntry(mpv, Locale.US);
        check("mpv --player-operation-mode=pseudo-gui --".equals(me.execClean), "mpv exec: " + me.execClean);
        String mpvScript = DesktopEntryLogic.buildLaunchScript(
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
        check(mpvScript.contains("export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\""),
            "launch script exports SDL_JOYSTICK_DISABLE_UDEV=1");
        check(mpvScript.contains("export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\""),
            "launch script exports SDL_HINT_HIDAPI_LIBUSB=0");
        check(mpvScript.contains("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\""),
            "launch script exports APPIMAGE_EXTRACT_AND_RUN=1");

        /* 3. Firefox sandbox enabled vs disabled, glycin override off */
        String ffOn = DesktopEntryLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, false, true, "", "");
        check(ffOn.contains("unset GLYCIN_DISABLE_SANDBOX"), "glycin unset override");
        check(ffOn.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice");
        check(ffOn.contains("MOZ_WEBRENDER"), "firefox enables webrender under zink");
        check(ffOn.contains("MOZ_DISABLE_CONTENT_SANDBOX=1"), "moz sandbox disabled");
        String ffOff = DesktopEntryLogic.buildLaunchScript(
            e.execClean, e.execBase, e.wmClass, "firefox.desktop", "", true, true, false, "", "");
        check(ffOff.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "firefox hides sw EGLDevice even with sandbox");
        check(!ffOff.contains("export MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox not exported");
        check(ffOff.contains("unset MOZ_DISABLE_CONTENT_SANDBOX"), "moz sandbox unset override");
        check(!ffOff.contains("export ELECTRON_DISABLE_SANDBOX"), "electron sandbox env not exported when off");
        check(ffOff.contains("unset ELECTRON_DISABLE_SANDBOX"), "electron sandbox env unset override");
        check(ffOff.contains("QTWEBENGINE_DISABLE_SANDBOX") && !ffOff.contains("export QTWEBENGINE_DISABLE_SANDBOX"), "qtwebengine unset override");
        check(ffOff.contains("WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS") && !ffOff.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS"), "webkit unset override");
        check(ffOff.contains("ORONIX_NO_SANDBOX") && !ffOff.contains("export ORONIX_NO_SANDBOX"), "oronix no-sandbox unset override");

        /* MuseScore MU_QT_QPA_PLATFORM */
        String msScript = DesktopEntryLogic.buildLaunchScript("mscore", "mscore", "MuseScore4",
            "org.musescore.MuseScore.desktop", "", true, true, true, "", "");
        check(msScript.contains("MU_QT_QPA_PLATFORM=\"${MU_QT_QPA_PLATFORM:-wayland;xcb}\""),
            "exports MU_QT_QPA_PLATFORM for MuseScore");

        /* 4. VS Code / Electron recipe + quoted %F + env prefix + quote-safe stripFieldCodes */
        String stripped = DesktopEntryLogic.stripFieldCodes("env FOO=1 \"/opt/code/code\" \"%F\" %%");
        check("env FOO=1 \"/opt/code/code\" %".equals(stripped), "quoted field strip: " + stripped);
        check("wine \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"".equals(
                DesktopEntryLogic.stripFieldCodes("  wine   \"C:\\\\Program  Files\\\\My  App\\\\app.exe\"   \"%F\"  '%u'  ")),
            "stripFieldCodes preserves spaces inside quotes and strips standalone quoted field codes");
        String shWithQuotedPct = "sh -c 'echo \"%f\"   \"a  b\"'";
        check(shWithQuotedPct.equals(DesktopEntryLogic.stripFieldCodes(shWithQuotedPct)),
            "stripFieldCodes preserves quoted %f and multiple spaces inside single-quoted shell script");
        check("code".equals(DesktopEntryLogic.extractExecBase(stripped)), "env execBase");
        String vsScript = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "/root/proj", true, true, true, "", "");
        check(vsScript.contains("--ozone-platform=wayland"), "electron wayland");
        check(vsScript.contains("--wayland-text-input-version=3"), "electron text-input v3");
        check(vsScript.contains("--use-gl=angle --use-angle=vulkan"), "electron angle vulkan");
        check(vsScript.contains("--render-node-override=/dev/dri/renderD191"), "electron virtual render node");
        check(vsScript.contains("/run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER), "electron virtual render node checks wl-dmabuf marker");
        check(vsScript.contains("/dev/mali0"), "electron virtual render node supports Mali PanVK devices");
        check(vsScript.contains("ORONIX_DISABLE_VGBM"), "electron virtual render node respects disable env");
        check(vsScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"), "electron checks both VK_DRIVER_FILES and VK_ICD_FILENAMES");
        check(!vsScript.contains("ORONIX_EGL_HIDE_SW_DEVICE"), "electron keeps EGLDevice for ANGLE");
        String vsSw = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "", true, true, true, "--disable-gpu", "");
        check(!vsSw.contains("--use-angle=vulkan"), "electron respects --disable-gpu");
        check(!vsSw.contains("--render-node-override"), "electron --disable-gpu skips virtual render node");
        String vsOverride = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/code", "code", "Code", "code.desktop", "", true, true, true, "--render-node-override=/dev/dri/renderD129", "");
        check(!vsOverride.contains("/dev/dri/renderD191"), "electron respects explicit --render-node-override");
        check(vsScript.contains("--no-sandbox"), "electron no-sandbox");
        check(vsScript.contains("--user-data-dir=/root/.config/Code"), "vscode user-data-dir");
        check(vsScript.contains("cd '/root/proj'"), "workdir");
        String vsExec = DesktopEntryLogic.extractExecLine(vsScript, "fallback");
        check(vsExec.startsWith("/usr/bin/code ") && vsExec.contains("--no-sandbox") && !vsExec.contains("export "),
            "extractExecLine returns command without env: " + vsExec);
        check("fallback".equals(DesktopEntryLogic.extractExecLine("echo hi", "fallback")), "extractExecLine fallback");

        /* 4a. Auto-detected Electron helpers, recipe overload, and X11/ozone escape hatch */
        check("/opt/My App/app".equals(DesktopEntryLogic.extractExecCmd("env -u FOO BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecCmd quoted path with spaces");
        check("app".equals(DesktopEntryLogic.extractExecBase("env BAR=1 \"/opt/My App/app\" --flag")),
            "extractExecBase quoted path");
        check(DesktopEntryLogic.isElectronBinaryName("electron") && DesktopEntryLogic.isElectronBinaryName("Chromium")
            && !DesktopEntryLogic.isElectronBinaryName("winc"), "electron binary names");
        String qqWrap = "#! /nix/store/bash/bin/bash -e\n"
            + "exec -a \"$0\" \"/nix/store/h-qq/opt/QQ/qq\" ${NIXOS_OZONE_WL:+--ozone-platform=wayland} \"$@\"\n";
        check(DesktopEntryLogic.hasElectronWrapperHint(qqWrap), "qq wrapper NIXOS_OZONE_WL hint");
        check("/nix/store/h-qq/opt/QQ/qq".equals(DesktopEntryLogic.extractWrapperExecTarget(qqWrap)), "qq exec target");
        String paseoWrap = "#!/bin/sh\nexec \"/nix/store/h-electron-35/bin/electron\" /nix/store/h-paseo/app \"$@\"\n";
        check(DesktopEntryLogic.hasElectronWrapperHint(paseoWrap), "electron bin hint");
        check("/nix/store/h-electron-35/bin/electron".equals(DesktopEntryLogic.extractWrapperExecTarget(paseoWrap)), "paseo exec target");
        check(!DesktopEntryLogic.hasElectronWrapperHint("#!/bin/sh\nexec /usr/bin/electronics \"$@\"\n"), "no partial bin/electron match");
        check(!DesktopEntryLogic.hasElectronWrapperHint("#!/bin/sh\nexport MY_NIXOS_OZONE_WL_X=1\n"), "no partial env hint match");
        check("".equals(DesktopEntryLogic.extractWrapperExecTarget("#!/bin/sh\nexec \"$VAR/bin/app\"\n")), "rejects var exec target");
        check("".equals(DesktopEntryLogic.extractWrapperExecTarget("not a script\nexec /bin/electron\n")), "requires shebang");
        String qqScript = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "", "");
        check(qqScript.contains("--ozone-platform=wayland") && qqScript.contains("--no-sandbox"),
            "explicit recipe overload applies electron args");
        check(!qqScript.contains("--user-data-dir"), "non-vscode electron has no vscode user-data-dir");
        String qqHintOnly = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform-hint=auto", "");
        check(qqHintOnly.contains("--ozone-platform=wayland"), "ozone-platform-hint does not mask --ozone-platform");
        String qqX11Arg = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, true, "--ozone-platform=x11", "");
        check(!qqX11Arg.contains("--ozone-platform=wayland") && !qqX11Arg.contains("--use-angle=vulkan")
            && qqX11Arg.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER") && qqX11Arg.contains("--no-sandbox"),
            "electron --ozone-platform=x11 skips wayland/angle and strips zink");
        String qqX11Env = DesktopEntryLogic.buildLaunchScript(
            "qq", "qq", "QQ", "qq.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", true, true, false, "", "ELECTRON_OZONE_PLATFORM_HINT=x11\n");
        check(!qqX11Env.contains("--ozone-platform=wayland") && !qqX11Env.contains("--no-sandbox")
            && qqX11Env.contains("unset ELECTRON_DISABLE_SANDBOX")
            && qqX11Env.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "electron x11 env skips wayland and honors compatSandbox=false");

        /* 4a2. Paseo desktop routes Chromium flags via PASEO_ELECTRON_FLAGS instead of CLI argv */
        check(DesktopEntryLogic.matchRecipe("paseo-desktop", "Paseo", "Paseo.desktop") == DesktopEntryLogic.RECIPE_ELECTRON,
            "paseo-desktop matches electron recipe");
        check(DesktopEntryLogic.matchRecipe("paseo", "", "paseo") == DesktopEntryLogic.RECIPE_NONE,
            "bare paseo CLI does not match electron recipe");
        String paseoScript = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "", "");
        String paseoExec = DesktopEntryLogic.extractExecLine(paseoScript, "");
        check("paseo-desktop --no-sandbox".equals(paseoExec),
            "paseo keeps only --no-sandbox on argv: " + paseoExec);
        check(paseoScript.contains("export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:-$ORONIX_PASEO_FLAGS}\"")
            && paseoScript.contains("--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3")
            && paseoScript.contains("--use-gl=angle --use-angle=vulkan")
            && paseoScript.contains("${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"),
            "paseo exports Wayland/IME/ANGLE flags via PASEO_ELECTRON_FLAGS and checks both VK env vars");
        String paseoNoSb = DesktopEntryLogic.buildLaunchScript(
            "paseo", "paseo", "Paseo", "Paseo.desktop", DesktopEntryLogic.RECIPE_ELECTRON, "", false, true, false, "", "");
        check("paseo".equals(DesktopEntryLogic.extractExecLine(paseoNoSb, "")),
            "paseo without compatSandbox appends no argv");
        String paseoX11 = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop", "", false, true, true, "",
            "PASEO_ELECTRON_FLAGS=--ozone-platform=x11\n");
        check(!paseoX11.contains("ORONIX_PASEO_FLAGS")
            && paseoX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"),
            "paseo x11 env skips wayland/angle and strips zink");

        /* 4b. Zed recipe: ZED_ALLOW_ROOT only when fakeRoot, --foreground without duplication */
        String zedRoot = DesktopEntryLogic.buildLaunchScript(
            "/opt/zed/bin/zed", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", true, true, true, "", "");
        check(zedRoot.contains("ZED_ALLOW_ROOT"), "zed fakeRoot env");
        check(zedRoot.contains("--foreground"), "zed foreground");
        String zedUser = DesktopEntryLogic.buildLaunchScript(
            "/opt/zed/bin/zed --foreground", "zed", "dev.zed.Zed", "dev.zed.Zed.desktop", "", false, true, true, "", "");
        check(!zedUser.contains("ZED_ALLOW_ROOT"), "zed no root env when !fakeRoot");
        check(zedUser.indexOf("--foreground") == zedUser.lastIndexOf("--foreground"), "zed no dup foreground");
        check(zedUser.contains("QT_QPA_PLATFORM=\"${QT_QPA_PLATFORM:-wayland;xcb}\""), "qt wayland;xcb fallback");
        check(!zedUser.contains("unset MESA_LOADER_DRIVER_OVERRIDE"), "wayland app keeps zink");

        /* 4c. Pure X11 recipe (WPS) and explicit X11 extraEnv unset Zink while keeping LD_PRELOAD intact */
        check(DesktopEntryLogic.matchRecipe("wps", "wpsoffice", "wps-office-prometheus.desktop") == DesktopEntryLogic.RECIPE_X11, "wps recipe");
        check(DesktopEntryLogic.matchRecipe("et", "et", "wps-office-et.desktop") == DesktopEntryLogic.RECIPE_X11, "et recipe");
        String wpsScript = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/wps", "wps", "wpsoffice", "wps-office-prometheus.desktop", "", true, true, true, "", "");
        check(wpsScript.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "wps unsets zink");
        check(!wpsScript.contains("LD_PRELOAD") && !wpsScript.contains(GuestConfigLogic.ZINK_SHIM_GUEST),
            "wps keeps LD_PRELOAD intact for KGSL VK_KHR_display filter");
        String x11Override = DesktopEntryLogic.buildLaunchScript(
            "/usr/bin/ristretto", "ristretto", "Ristretto", "org.xfce.ristretto.desktop",
            "", true, true, true, "", "GDK_BACKEND=x11\nMESA_LOADER_DRIVER_OVERRIDE=llvmpipe\n");
        check(x11Override.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER"), "forced x11 unsets zink");
        check(!x11Override.contains("LD_PRELOAD") && !x11Override.contains(GuestConfigLogic.ZINK_SHIM_GUEST),
            "forced x11 keeps LD_PRELOAD intact");
        check(x11Override.indexOf("unset MESA_LOADER_DRIVER_OVERRIDE") < x11Override.indexOf("export MESA_LOADER_DRIVER_OVERRIDE='llvmpipe'"),
            "extraEnv overrides zink unset");

        /* 5. Per-app recipe override */
        check("none".equals(DesktopEntryLogic.normalizeRecipeOverride("none"))
            && "electron".equals(DesktopEntryLogic.normalizeRecipeOverride("electron"))
            && "firefox".equals(DesktopEntryLogic.normalizeRecipeOverride("firefox"))
            && "zed".equals(DesktopEntryLogic.normalizeRecipeOverride("zed"))
            && "x11".equals(DesktopEntryLogic.normalizeRecipeOverride("x11"))
            && "wine".equals(DesktopEntryLogic.normalizeRecipeOverride("wine"))
            && DesktopEntryLogic.normalizeRecipeOverride("bogus").isEmpty()
            && DesktopEntryLogic.normalizeRecipeOverride(null).isEmpty(), "normalizeRecipeOverride");
        check(DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "") == DesktopEntryLogic.RECIPE_ELECTRON
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "none") == DesktopEntryLogic.RECIPE_NONE
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "electron") == DesktopEntryLogic.RECIPE_ELECTRON
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "firefox") == DesktopEntryLogic.RECIPE_FIREFOX
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "zed") == DesktopEntryLogic.RECIPE_ZED
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "x11") == DesktopEntryLogic.RECIPE_X11
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_NONE, "wine") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_WINE, "none") == DesktopEntryLogic.RECIPE_NONE,
            "resolveRecipe overrides");
        String disabledPaseo = DesktopEntryLogic.buildLaunchScript(
            "paseo-desktop", "paseo-desktop", "Paseo", "Paseo.desktop",
            DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "none"), "", false, true, true, "", "");
        check("paseo-desktop".equals(DesktopEntryLogic.extractExecLine(disabledPaseo, ""))
            && !disabledPaseo.contains("PASEO_ELECTRON_FLAGS"), "disabled recipe strips paseo flags");
        String forcedX11 = DesktopEntryLogic.buildLaunchScript(
            "code", "code", "Code", "code.desktop",
            DesktopEntryLogic.resolveRecipe(DesktopEntryLogic.RECIPE_ELECTRON, "x11"), "", false, true, true, "", "GDK_BACKEND=wayland\n");
        check(forcedX11.contains("export GDK_BACKEND='x11'")
            && forcedX11.contains("export QT_QPA_PLATFORM='xcb'")
            && forcedX11.contains("export ELECTRON_OZONE_PLATFORM_HINT='x11'")
            && forcedX11.contains("export MOZ_ENABLE_WAYLAND='0'")
            && forcedX11.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER")
            && forcedX11.indexOf("export GDK_BACKEND='x11'") < forcedX11.indexOf("export GDK_BACKEND='wayland'"),
            "forced X11 exports toolkit vars before extraEnv and strips zink");

        /* 6. RECIPE_WINE matching and launch script hygiene */
        for (String w : new String[]{
                "wine", "wine64", "oronix-wine", "winecfg", "wineboot", "wineconsole",
                "box64", "oronix-box64",
                "explorer.exe", "regedit", "msiexec", "winefile", "notepad", "game.exe" }) {
            check(DesktopEntryLogic.matchRecipe(w, "", "") == DesktopEntryLogic.RECIPE_WINE, "wine recipe execBase: " + w);
            check(DesktopEntryLogic.matchRecipe(w.toUpperCase(Locale.US), "", "") == DesktopEntryLogic.RECIPE_WINE,
                "wine recipe uppercase execBase: " + w);
            check(DesktopEntryLogic.matchRecipe("", w, "") == DesktopEntryLogic.RECIPE_WINE, "wine recipe wmClass: " + w);
        }
        check(DesktopEntryLogic.matchRecipe(".exe", "", "") == DesktopEntryLogic.RECIPE_NONE,
            "bare .exe does not match RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "", "wine-extension-txt.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "wine- prefix desktop key matches RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "", "builtin:wine-run") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "", "builtin:wine-dxvk") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("oronix-wine", "", "builtin:wine-cfg") == DesktopEntryLogic.RECIPE_WINE,
            "builtin:wine- keys match RECIPE_WINE");
        check(DesktopEntryLogic.matchRecipe("sh", "code", "wine-vscode.desktop") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "discord", "builtin:wine-run") == DesktopEntryLogic.RECIPE_WINE
            && DesktopEntryLogic.matchRecipe("sh", "wps", "wine-Programs-WPS-WPS.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "wine-/builtin:wine- prefix wins before wmClass Electron/X11 fallback");
        check(DesktopEntryLogic.matchRecipe("oronix-wine", "code", "app.desktop") == DesktopEntryLogic.RECIPE_WINE,
            "execBase oronix-wine wins over Electron wmClass");
        check(DesktopEntryLogic.matchRecipe("wineglass", "", "swine.desktop") == DesktopEntryLogic.RECIPE_NONE
            && DesktopEntryLogic.matchRecipe("sh", "", "my-wine-tool.desktop") == DesktopEntryLogic.RECIPE_NONE,
            "non-wine names do not falsely match RECIPE_WINE");

        String wineScript = DesktopEntryLogic.buildLaunchScript(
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

        /* 7. APPIMAGE_EXTRACT_AND_RUN default and override ordering (inherited env & per-app extraEnv) */
        String appImgDefault = DesktopEntryLogic.buildLaunchScript(
            "/bin/sh -c 'printf %s \"$APPIMAGE_EXTRACT_AND_RUN\"'", "sh", "", "appimage.desktop",
            "", false, false, false, "", "");
        String appImgOverride = DesktopEntryLogic.buildLaunchScript(
            "/bin/sh -c 'printf %s \"$APPIMAGE_EXTRACT_AND_RUN\"'", "sh", "", "appimage.desktop",
            "", false, false, false, "", "APPIMAGE_EXTRACT_AND_RUN=0\n");
        check(appImgDefault.contains("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"\n"),
            "launch script exports APPIMAGE_EXTRACT_AND_RUN default even when compat toggles are off");
        check(appImgOverride.indexOf("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"")
                < appImgOverride.indexOf("export APPIMAGE_EXTRACT_AND_RUN='0'"),
            "extraEnv APPIMAGE_EXTRACT_AND_RUN=0 is emitted after default export");
        if (new File("/bin/sh").canExecute()) {
            check("1".equals(evalLaunchScript(null, appImgDefault)),
                "unset APPIMAGE_EXTRACT_AND_RUN evaluates to 1 in /bin/sh");
            check("0".equals(evalLaunchScript("0", appImgDefault)),
                "inherited APPIMAGE_EXTRACT_AND_RUN=0 preserved by default export in /bin/sh");
            check("0".equals(evalLaunchScript("1", appImgOverride)),
                "per-app extraEnv APPIMAGE_EXTRACT_AND_RUN=0 overrides inherited value in /bin/sh");
        }

        System.out.println("DesktopEntryLogicTest: " + passed + " checks passed");
    }

    private static String evalLaunchScript(String initialAppImageEnv, String script) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
            if (initialAppImageEnv == null) pb.environment().remove("APPIMAGE_EXTRACT_AND_RUN");
            else pb.environment().put("APPIMAGE_EXTRACT_AND_RUN", initialAppImageEnv);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("sh eval failed: " + e.getMessage(), e);
        }
    }
}
