package today.honkai.oronix.distro;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import today.honkai.oronix.core.GuestConfigLogic;

/** Pure-JVM .desktop parsing, app compatibility recipe matching, and launch script generation. */
public final class DesktopEntryLogic {
    public static final int RECIPE_NONE = 0;
    public static final int RECIPE_FIREFOX = 1;
    public static final int RECIPE_ELECTRON = 2;
    public static final int RECIPE_ZED = 3;
    public static final int RECIPE_X11 = 4;
    public static final int RECIPE_WINE = 5;

    public static final String RECIPE_KEY_NONE = "none";
    public static final String RECIPE_KEY_FIREFOX = "firefox";
    public static final String RECIPE_KEY_ELECTRON = "electron";
    public static final String RECIPE_KEY_ZED = "zed";
    public static final String RECIPE_KEY_X11 = "x11";
    public static final String RECIPE_KEY_WINE = "wine";

    public static final String KEY_DESKTOP_WM = "X-Oronix-Desktop-WM";

    private static final Pattern ELECTRON_WRAPPER_HINT = Pattern.compile(
        "(?<![A-Za-z0-9_])NIXOS_OZONE_WL(?![A-Za-z0-9_])|/libexec/electron(?:/|[\\s\"';|&]|$)|/bin/electron(?:[\\s\"';|&]|$)");
    private static volatile AppCompatLogic.Rules activeRules = AppCompatLogic.defaultRules();

    private DesktopEntryLogic() {}

    public static AppCompatLogic.Rules getActiveRules() {
        return activeRules;
    }

    public static void setActiveRules(AppCompatLogic.Rules rules) {
        activeRules = rules != null ? rules : AppCompatLogic.defaultRules();
    }

    static class ParsedEntry {
        String name;
        String execRaw;
        String execClean;
        String execBase;
        String icon = "";
        String wmClass = "";
        String workDir = "";
        String categories = "";
        boolean terminal;
        boolean desktopWm;
        boolean hidden;
        boolean noDisplay;
        String type = "";
    }

    static ParsedEntry parseDesktopEntry(String content, Locale locale) {
        if (content == null || content.isEmpty()) return null;
        boolean inMain = false;
        Map<String, String> vals = new HashMap<>();
        for (String raw : content.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                if (inMain) break; /* ignore [Desktop Action ...] and later groups */
                inMain = "[Desktop Entry]".equals(line);
                continue;
            }
            if (!inMain) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            if (!vals.containsKey(k)) vals.put(k, v);
        }
        String type = vals.getOrDefault("Type", "");
        String execRaw = vals.getOrDefault("Exec", "");
        if (!"Application".equals(type) || execRaw.isEmpty()) return null;

        String name = pickLocalized(vals, "Name", locale);
        if (name == null || name.isEmpty()) return null;

        ParsedEntry e = new ParsedEntry();
        e.type = type;
        e.name = unescapeDesktopValue(name);
        e.execRaw = execRaw;
        e.execClean = stripFieldCodes(execRaw);
        e.execBase = extractExecBase(e.execClean);
        e.icon = vals.getOrDefault("Icon", "");
        e.wmClass = vals.getOrDefault("StartupWMClass", "");
        e.workDir = unescapeDesktopValue(vals.getOrDefault("Path", ""));
        e.categories = vals.getOrDefault("Categories", "");
        e.terminal = "true".equalsIgnoreCase(vals.get("Terminal"));
        e.desktopWm = !e.terminal && "true".equalsIgnoreCase(vals.get(KEY_DESKTOP_WM));
        e.hidden = "true".equalsIgnoreCase(vals.get("Hidden"));
        e.noDisplay = "true".equalsIgnoreCase(vals.get("NoDisplay"));
        return e.execClean.isEmpty() ? null : e;
    }

    private static String pickLocalized(Map<String, String> vals, String key, Locale locale) {
        if (locale != null) {
            String lang = locale.getLanguage();
            String country = locale.getCountry();
            if (!lang.isEmpty() && !country.isEmpty()) {
                String v = vals.get(key + "[" + lang + "_" + country + "]");
                if (v != null && !v.isEmpty()) return v;
            }
            if ("zh".equals(lang)) {
                String v = vals.get(key + "[zh_CN]");
                if (v != null && !v.isEmpty()) return v;
            }
            if (!lang.isEmpty()) {
                String v = vals.get(key + "[" + lang + "]");
                if (v != null && !v.isEmpty()) return v;
            }
        }
        return vals.get(key);
    }

    private static String unescapeDesktopValue(String s) {
        if (s == null || s.indexOf('\\') < 0) return s != null ? s : "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 's') sb.append(' ');
                else if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Removes freedesktop Exec field codes (%u, %U, %f, %F, ...) while keeping quoting and inner whitespace intact. */
    static String stripFieldCodes(String exec) {
        if (exec == null) return "";
        StringBuilder out = new StringBuilder(exec.length());
        char quote = 0;
        boolean pendingSpace = false;
        int len = exec.length();
        for (int i = 0; i < len; i++) {
            char c = exec.charAt(i);
            if (quote == 0) {
                if (Character.isWhitespace(c)) {
                    if (out.length() > 0) pendingSpace = true;
                    continue;
                }
                /* Standalone top-level quoted field code like "%F" or '%u' (only outside any enclosing quote). */
                if ((c == '"' || c == '\'') && i + 3 < len
                        && exec.charAt(i + 1) == '%'
                        && "fFuUdDnNickvm".indexOf(exec.charAt(i + 2)) >= 0
                        && exec.charAt(i + 3) == c
                        && (i == 0 || Character.isWhitespace(exec.charAt(i - 1)))
                        && (i + 4 == len || Character.isWhitespace(exec.charAt(i + 4)))) {
                    i += 3;
                    continue;
                }
                if (c == '%' && i + 1 < len) {
                    char n = exec.charAt(i + 1);
                    if (n == '%') {
                        if (pendingSpace) { out.append(' '); pendingSpace = false; }
                        out.append('%');
                        i++;
                        continue;
                    } else if ("fFuUdDnNickvm".indexOf(n) >= 0) {
                        i++;
                        continue;
                    }
                }
                if (pendingSpace) { out.append(' '); pendingSpace = false; }
                if (c == '"' || c == '\'') {
                    quote = c;
                    out.append(c);
                } else if (c == '\\' && i + 1 < len) {
                    out.append(c).append(exec.charAt(++i));
                } else {
                    out.append(c);
                }
            } else {
                if (c == quote) {
                    quote = 0;
                    out.append(c);
                } else if (c == '\\' && quote != '\'' && i + 1 < len) {
                    out.append(c).append(exec.charAt(++i));
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    static String extractExecCmd(String execClean) {
        if (execClean == null || execClean.isEmpty()) return "";
        String[] toks = splitHeadTokens(execClean, 16);
        int idx = 0;
        if (idx < toks.length && ("env".equals(toks[idx]) || toks[idx].endsWith("/env"))) {
            idx++;
            while (idx < toks.length) {
                String t = toks[idx];
                if ("-u".equals(t) || "-C".equals(t) || "--unset".equals(t) || "--chdir".equals(t)) idx += 2;
                else if (t.contains("=") || t.startsWith("-")) idx++;
                else break;
            }
        }
        return idx < toks.length ? toks[idx] : "";
    }

    /**
     * Migrates persisted built-in preset vkcube launchers from the removed {@code vkcube-wayland}
     * binary (v0.5.4–v0.5.6) to {@code vkcube --wsi wayland}. Leaves all user custom apps and
     * edited built-in commands untouched.
     */
    public static String migrateLegacyPresetCustomAppExec(String key, String exec) {
        if (exec == null) return null;
        if (("builtin:starter-vkcube".equals(key) || "builtin:gpu-vkcube".equals(key))
                && "vkcube-wayland".equals(exec.trim())) {
            return "vkcube --wsi wayland";
        }
        return exec;
    }

    static String extractExecBase(String execClean) {
        String cmd = extractExecCmd(execClean);
        if (cmd.isEmpty()) return "";
        int sl = cmd.lastIndexOf('/');
        return (sl >= 0 ? cmd.substring(sl + 1) : cmd).toLowerCase(Locale.US);
    }

    static boolean isElectronBinaryName(String name) {
        if (name == null || name.isEmpty()) return false;
        String b = name.toLowerCase(Locale.US);
        return "electron".equals(b) || "chromium".equals(b) || "chrome".equals(b);
    }

    static boolean hasElectronWrapperHint(String script) {
        return script != null && !script.isEmpty() && ELECTRON_WRAPPER_HINT.matcher(script).find();
    }

    /** Extracts the absolute target path from the final {@code exec} line of a {@code #!} wrapper script. */
    static String extractWrapperExecTarget(String script) {
        if (script == null || !script.startsWith("#!")) return "";
        String[] lines = script.split("\\r?\\n");
        for (int li = lines.length - 1; li >= 1; li--) {
            String line = lines[li].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] toks = splitHeadTokens(line, 8);
            if (toks.length < 2 || !"exec".equals(toks[0])) continue;
            int i = 1;
            while (i < toks.length) {
                String t = toks[i];
                if ("-a".equals(t)) i += 2;
                else if ("-c".equals(t) || "-l".equals(t)) i++;
                else if ("--".equals(t)) { i++; break; }
                else break;
            }
            if (i < toks.length) {
                String target = toks[i];
                if (target.startsWith("/") && target.indexOf('$') < 0 && target.indexOf('`') < 0) return target;
            }
        }
        return "";
    }

    public static String extractExecLine(String script, String fallback) {
        if (script == null || script.isEmpty()) return fallback != null ? fallback : "";
        int nl = script.lastIndexOf('\n');
        String last = nl >= 0 ? script.substring(nl + 1) : script;
        return last.startsWith("exec ") ? last.substring(5) : (fallback != null ? fallback : "");
    }

    /** Paseo forwards unknown argv flags to its CLI parser; pass Chromium flags via PASEO_ELECTRON_FLAGS instead. */
    public static boolean isPaseoApp(String execBase, String wmClass, String key) {
        AppCompatLogic.Rules rules = activeRules;
        String[] cands = {
            execBase != null ? execBase.toLowerCase(Locale.US) : "",
            wmClass != null ? wmClass.toLowerCase(Locale.US) : "",
            key != null ? key.toLowerCase(Locale.US).replace(".desktop", "") : ""
        };
        for (String c : cands) {
            if (!c.isEmpty() && rules.paseoApps.contains(c)) return true;
        }
        return false;
    }

    private static int matchAppSet(AppCompatLogic.Rules rules, String c) {
        if (c == null || c.isEmpty()) return RECIPE_NONE;
        if (rules.firefoxApps.contains(c)) return RECIPE_FIREFOX;
        if (rules.electronApps.contains(c)) return RECIPE_ELECTRON;
        if (rules.zedApps.contains(c)) return RECIPE_ZED;
        if (rules.x11Apps.contains(c)) return RECIPE_X11;
        if (rules.wineApps.contains(c) || (c.length() > 4 && c.endsWith(".exe"))) return RECIPE_WINE;
        return RECIPE_NONE;
    }

    static int matchRecipe(String execBase, String wmClass, String key) {
        AppCompatLogic.Rules rules = activeRules;
        String ex = execBase != null ? execBase.toLowerCase(Locale.US) : "";
        String wm = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
        String kb = key != null ? key.toLowerCase(Locale.US).replace(".desktop", "") : "";

        int r = matchAppSet(rules, ex);
        if (r != RECIPE_NONE) return r;
        if (kb.startsWith("wine-") || kb.startsWith("builtin:wine-") || kb.startsWith("wine/")) {
            return RECIPE_WINE;
        }
        r = matchAppSet(rules, wm);
        if (r != RECIPE_NONE) return r;
        return matchAppSet(rules, kb);
    }

    public static String normalizeRecipeOverride(String v) {
        if (RECIPE_KEY_NONE.equals(v)) return RECIPE_KEY_NONE;
        if (RECIPE_KEY_FIREFOX.equals(v)) return RECIPE_KEY_FIREFOX;
        if (RECIPE_KEY_ELECTRON.equals(v)) return RECIPE_KEY_ELECTRON;
        if (RECIPE_KEY_ZED.equals(v)) return RECIPE_KEY_ZED;
        if (RECIPE_KEY_X11.equals(v)) return RECIPE_KEY_X11;
        if (RECIPE_KEY_WINE.equals(v)) return RECIPE_KEY_WINE;
        return "";
    }

    public static int resolveRecipe(int detectedRecipe, String overrideKey) {
        if (RECIPE_KEY_NONE.equals(overrideKey)) return RECIPE_NONE;
        if (RECIPE_KEY_FIREFOX.equals(overrideKey)) return RECIPE_FIREFOX;
        if (RECIPE_KEY_ELECTRON.equals(overrideKey)) return RECIPE_ELECTRON;
        if (RECIPE_KEY_ZED.equals(overrideKey)) return RECIPE_ZED;
        if (RECIPE_KEY_X11.equals(overrideKey)) return RECIPE_X11;
        if (RECIPE_KEY_WINE.equals(overrideKey)) return RECIPE_WINE;
        return detectedRecipe;
    }

    static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        return buildLaunchScript(execClean, execBase, wmClass, key, matchRecipe(execBase, wmClass, key),
            workDir, fakeRoot, compatGlycin, compatSandbox, extraArgs, extraEnv, false);
    }

    public static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, int recipe, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        return buildLaunchScript(execClean, execBase, wmClass, key, recipe, workDir, fakeRoot,
            compatGlycin, compatSandbox, extraArgs, extraEnv, false);
    }

    public static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, int recipe, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv, boolean experimentalVgbm) {
        AppCompatLogic.Rules rules = activeRules;
        Map<String, String> appDefaults = rules.resolveAppEnvDefaults(execBase, key);
        StringBuilder sb = new StringBuilder();
        /* Safe per-app defaults from compat/app-recipes.json run BEFORE generic fallbacks and user extraEnv,
         * preserving instance-level env vars via ${KEY+x} while letting recipe X11 and per-app extraEnv win. */
        if (!appDefaults.isEmpty()) {
            for (Map.Entry<String, String> e : appDefaults.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (!GuestConfigLogic.isValidEnvKey(k) || GuestConfigLogic.isDangerousEnvKey(k)
                        || v == null || v.indexOf('\0') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                    continue;
                }
                sb.append("[ -n \"${").append(k).append("+x}\" ] || export ")
                    .append(k).append('=').append(GuestConfigLogic.shQuote(v)).append('\n');
            }
        }
        sb.append("export XDG_SESSION_TYPE=\"${XDG_SESSION_TYPE:-wayland}\"\n");
        sb.append("export XDG_CURRENT_DESKTOP=\"${XDG_CURRENT_DESKTOP:-Oronix}\"\n");
        sb.append("export GDK_BACKEND=\"${GDK_BACKEND:-wayland}\"\n");
        sb.append("export QT_QPA_PLATFORM=\"${QT_QPA_PLATFORM:-wayland;xcb}\"\n");
        /* MuseScore / Muse Framework ignores QT_QPA_PLATFORM unless MU_QT_QPA_PLATFORM is set. */
        sb.append("export MU_QT_QPA_PLATFORM=\"${MU_QT_QPA_PLATFORM:-wayland;xcb}\"\n");
        sb.append("export SDL_VIDEODRIVER=\"${SDL_VIDEODRIVER:-wayland}\"\n");
        sb.append("export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\"\n");
        sb.append("export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\"\n");
        sb.append("export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"\n");
        sb.append("export MOZ_ENABLE_WAYLAND=\"${MOZ_ENABLE_WAYLAND:-1}\"\n");
        sb.append("export ELECTRON_OZONE_PLATFORM_HINT=\"${ELECTRON_OZONE_PLATFORM_HINT:-auto}\"\n");

        if (compatGlycin) {
            sb.append("export GLYCIN_DISABLE_SANDBOX='i-know-the-risks'\n");
        } else {
            sb.append("unset GLYCIN_DISABLE_SANDBOX\n");
        }
        /* Electron checks env->HasVar("ELECTRON_DISABLE_SANDBOX"), so per-app disable must unset all vars. */
        if (compatSandbox) {
            for (String v : GuestConfigLogic.APP_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
        } else {
            sb.append("unset");
            for (String v : GuestConfigLogic.APP_SANDBOX_VARS) sb.append(' ').append(v);
            sb.append('\n');
        }

        boolean electronX11 = false;
        boolean electronPaseo = false;
        boolean electronWantAngle = false;
        boolean electronWantRenderNode = false;
        String electronPaseoEnv = null;
        String electronPaseoBaseFlags = "";
        StringBuilder recipeArgs = new StringBuilder();
        if (recipe == RECIPE_FIREFOX) {
            /* Skip Mesa's pbuffer-only EGL_MESA_device_software and enable HW WebRender over Zink */
            sb.append("export ORONIX_EGL_HIDE_SW_DEVICE=\"${ORONIX_EGL_HIDE_SW_DEVICE:-1}\"\n");
            sb.append("if [ \"${MESA_LOADER_DRIVER_OVERRIDE:-}\" = zink ]; then export MOZ_WEBRENDER=\"${MOZ_WEBRENDER:-1}\"; fi\n");
            if (compatSandbox) {
                for (String v : GuestConfigLogic.MOZ_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
            } else {
                sb.append("unset");
                for (String v : GuestConfigLogic.MOZ_SANDBOX_VARS) sb.append(' ').append(v);
                sb.append('\n');
            }
        } else if (recipe == RECIPE_ELECTRON) {
            electronPaseo = isPaseoApp(execBase, wmClass, key);
            electronPaseoEnv = electronPaseo ? findEnvValue(appDefaults, extraEnv, "PASEO_ELECTRON_FLAGS") : null;
            boolean hasOzone = containsFlagOption(execClean, "--ozone-platform")
                || containsFlagOption(extraArgs, "--ozone-platform")
                || containsFlagOption(electronPaseoEnv, "--ozone-platform");
            electronX11 = hasFlagValue(execClean, "--ozone-platform", "x11")
                || hasFlagValue(extraArgs, "--ozone-platform", "x11")
                || hasFlagValue(electronPaseoEnv, "--ozone-platform", "x11")
                || "x11".equals(findEnvValue(appDefaults, extraEnv, "ELECTRON_OZONE_PLATFORM_HINT"));
            electronWantAngle = !electronX11
                && !containsFlagOption(execClean, "--use-gl") && !containsFlagOption(extraArgs, "--use-gl") && !containsFlagOption(electronPaseoEnv, "--use-gl")
                && !containsFlagOption(execClean, "--use-angle") && !containsFlagOption(extraArgs, "--use-angle") && !containsFlagOption(electronPaseoEnv, "--use-angle")
                && !containsFlagOption(execClean, "--disable-gpu") && !containsFlagOption(extraArgs, "--disable-gpu") && !containsFlagOption(electronPaseoEnv, "--disable-gpu");
            electronWantRenderNode = !electronX11
                && !containsFlagOption(execClean, "--disable-gpu")
                && !containsFlagOption(extraArgs, "--disable-gpu")
                && !containsFlagOption(electronPaseoEnv, "--disable-gpu")
                && !containsFlagOption(execClean, "--render-node-override")
                && !containsFlagOption(extraArgs, "--render-node-override")
                && !containsFlagOption(electronPaseoEnv, "--render-node-override")
                && !hasNonVulkanGlOrAngle(execClean, extraArgs, electronPaseoEnv);
            StringBuilder flagDst = electronPaseo ? new StringBuilder() : recipeArgs;
            if (!hasOzone && !electronX11) {
                flagDst.append(" --ozone-platform=wayland --enable-wayland-ime");
                if (!containsFlag(execClean, "--wayland-text-input-version")
                    && !containsFlag(extraArgs, "--wayland-text-input-version")
                    && !containsFlag(electronPaseoEnv, "--wayland-text-input-version")) {
                    flagDst.append(" --wayland-text-input-version=3");
                }
            }
            if (electronPaseo) {
                electronPaseoBaseFlags = flagDst.toString().trim();
            } else {
                if (electronWantAngle) recipeArgs.append(" $ORONIX_GPU_ARGS");
                if (electronWantRenderNode) recipeArgs.append(" $ORONIX_VGBM_ARGS");
            }
            if (compatSandbox && !containsFlag(execClean, "--no-sandbox") && !containsFlag(extraArgs, "--no-sandbox")) {
                recipeArgs.append(" --no-sandbox");
            }
            if (fakeRoot && execBase != null && rules.vscodeApps.contains(execBase.toLowerCase(Locale.US))
                && !containsFlag(execClean, "--user-data-dir") && !containsFlag(extraArgs, "--user-data-dir")) {
                recipeArgs.append(" --user-data-dir=/root/.config/Code");
            }
        } else if (recipe == RECIPE_ZED) {
            if (fakeRoot) sb.append("export ZED_ALLOW_ROOT=\"${ZED_ALLOW_ROOT:-true}\"\n");
            /* Keep Zed CLI attached so ShortcutLaunchActivity stays alive until the window opens and killGroup reaps it */
            if (!containsFlag(execClean, "--foreground") && !containsFlag(extraArgs, "--foreground")) {
                recipeArgs.append(" --foreground");
            }
        } else if (recipe == RECIPE_WINE) {
            /* Force winewayland.drv (never unaccelerated Xwayland) and avoid SELinux execheap;
             * keep LD_PRELOAD and MESA_LOADER_DRIVER_OVERRIDE=zink intact for Zink/Turnip OpenGL. */
            sb.append("unset DISPLAY\n");
            sb.append("export WAYLAND_DISPLAY=\"${WAYLAND_DISPLAY:-wayland-0}\"\n");
            sb.append("export MALLOC_MMAP_THRESHOLD_=\"${MALLOC_MMAP_THRESHOLD_:-0}\"\n");
            sb.append("export BOX64_LOG=\"${BOX64_LOG:-0}\"\n");
            sb.append("export BOX64_NOBANNER=\"${BOX64_NOBANNER:-1}\"\n");
        }

        if (recipe == RECIPE_X11) {
            sb.append("export GDK_BACKEND='x11'\n");
            sb.append("export QT_QPA_PLATFORM='xcb'\n");
            sb.append("export MU_QT_QPA_PLATFORM='xcb'\n");
            sb.append("export SDL_VIDEODRIVER='x11'\n");
            sb.append("export MOZ_ENABLE_WAYLAND='0'\n");
            sb.append("export ELECTRON_OZONE_PLATFORM_HINT='x11'\n");
        }
        if (recipe == RECIPE_X11 || electronX11 || isForcedX11Env(appDefaults, extraEnv)) {
            /* Unset Wayland-only Zink overrides for X11 apps on shm Xwayland; keep LD_PRELOAD so
             * zinkkopper's KGSL VK_KHR_display filter stays active while EGL hooks go inert.
             * Also append Mesa Lavapipe fallback when VK_DRIVER_FILES/VK_ICD_FILENAMES pins a
             * hardware ICD, since xwayland-satellite -glamor none lacks DRI3 for hardware WSI. */
            sb.append("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n");
            sb.append("if [ -r ").append(GuestConfigLogic.LVP_VK_ICD).append(" ]; then\n")
                .append("  if [ -n \"${VK_DRIVER_FILES:-}\" ]; then\n")
                .append("    case \":${VK_DRIVER_FILES}:\" in\n")
                .append("      *:").append(GuestConfigLogic.LVP_VK_ICD).append(":*) ;;\n")
                .append("      *) export VK_DRIVER_FILES=\"${VK_DRIVER_FILES}:").append(GuestConfigLogic.LVP_VK_ICD).append("\" ;;\n")
                .append("    esac\n")
                .append("  fi\n")
                .append("  if [ -n \"${VK_ICD_FILENAMES:-}\" ]; then\n")
                .append("    case \":${VK_ICD_FILENAMES}:\" in\n")
                .append("      *:").append(GuestConfigLogic.LVP_VK_ICD).append(":*) ;;\n")
                .append("      *) export VK_ICD_FILENAMES=\"${VK_ICD_FILENAMES}:").append(GuestConfigLogic.LVP_VK_ICD).append("\" ;;\n")
                .append("    esac\n")
                .append("  fi\n")
                .append("fi\n");
        }

        if (extraEnv != null && !extraEnv.trim().isEmpty()) {
            for (String line : extraEnv.split("\\r?\\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                if (t.startsWith("!")) {
                    String k = t.substring(1).trim();
                    if (GuestConfigLogic.isValidEnvKey(k)) sb.append("unset ").append(k).append('\n');
                    continue;
                }
                if (t.startsWith("unset ") || t.startsWith("unset\t")) {
                    String k = t.substring(5).trim();
                    if (GuestConfigLogic.isValidEnvKey(k)) sb.append("unset ").append(k).append('\n');
                    continue;
                }
                int eq = t.indexOf('=');
                if (eq <= 0) continue;
                String k = t.substring(0, eq).trim();
                String v = t.substring(eq + 1);
                if (GuestConfigLogic.isValidEnvKey(k) && v.indexOf('\0') < 0) {
                    sb.append("export ").append(k).append('=').append(GuestConfigLogic.shQuote(v)).append('\n');
                }
            }
        }

        /* Route ANGLE straight to Vulkan (Turnip/PanVK) and evaluate opt-in virtual DRM/GBM
         * AFTER extraEnv so per-app VK_DRIVER_FILES, ORONIX_ENABLE_VGBM, ORONIX_DISABLE_VGBM,
         * and PASEO_ELECTRON_FLAGS overrides take effect cleanly. */
        if (recipe == RECIPE_ELECTRON) {
            boolean needHwVkCheck = electronWantRenderNode
                || (electronPaseo
                    ? (electronPaseoEnv == null && electronWantAngle)
                    : electronWantAngle);
            if (needHwVkCheck) {
                sb.append(GuestConfigLogic.buildHwVkIcdCheckSnippet());
            }
            if (electronPaseo) {
                if (electronPaseoEnv == null && (!electronPaseoBaseFlags.isEmpty() || electronWantAngle)) {
                    sb.append("ORONIX_PASEO_FLAGS=").append(GuestConfigLogic.shQuote(electronPaseoBaseFlags)).append('\n');
                    if (electronWantAngle) {
                        sb.append("if [ \"$_oronix_hw_vk\" -eq 1 ]; then ORONIX_PASEO_FLAGS=\"${ORONIX_PASEO_FLAGS:+$ORONIX_PASEO_FLAGS }--use-gl=angle --use-angle=vulkan\"; fi\n");
                    }
                    sb.append("if [ -n \"$ORONIX_PASEO_FLAGS\" ]; then export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:-$ORONIX_PASEO_FLAGS}\"; fi\n");
                }
            } else if (electronWantAngle) {
                sb.append("ORONIX_GPU_ARGS=''\n");
                sb.append("if [ \"$_oronix_hw_vk\" -eq 1 ]; then ORONIX_GPU_ARGS='--use-gl=angle --use-angle=vulkan'; fi\n");
            }
            if (electronWantRenderNode) {
                if (!electronPaseo) {
                    sb.append("ORONIX_VGBM_ARGS=''\n");
                }
                String enableCond = experimentalVgbm
                    ? "[ \"${ORONIX_DISABLE_VGBM:-0}\" != 1 ]"
                    : "[ \"${ORONIX_ENABLE_VGBM:-0}\" = 1 ] && [ \"${ORONIX_DISABLE_VGBM:-0}\" != 1 ]";
                sb.append("if ").append(enableCond)
                    .append(" && [ \"$_oronix_hw_vk\" -eq 1 ]")
                    .append(" && [ ! -r /dev/dri/renderD128 ]")
                    .append(" && [ -e /run/user/0/").append(GuestConfigLogic.WL_DMABUF_MARKER).append(" ]")
                    .append(" && [ -e /run/user/0/").append(GuestConfigLogic.WL_DMABUF_HEAP_MARKER).append(" ]")
                    .append(" && { [ -r /dev/kgsl-3d0 ] || [ -r /dev/mali0 ]; }")
                    .append(" && [ -r /dev/dma_heap/system ]")
                    .append(" && [ -r ").append(GuestConfigLogic.VGBM_SHIM_GUEST).append(" ]; then\n");
                if (electronPaseo) {
                    sb.append("  case \" ${PASEO_ELECTRON_FLAGS:-} \" in\n")
                        .append("    *\" --render-node-override \"*|*\" --render-node-override=\"*|*\" --disable-gpu \"*|*\" --ozone-platform=x11 \"*|*\" --ozone-platform x11 \"*) ;;\n")
                        .append("    *\" --use-angle=vulkan \"*|*\" --use-angle vulkan \"*)\n")
                        .append("      case \":${LD_PRELOAD:-}:\" in\n")
                        .append("        *:").append(GuestConfigLogic.VGBM_SHIM_GUEST).append(":*) ;;\n")
                        .append("        *) export LD_PRELOAD=\"").append(GuestConfigLogic.VGBM_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
                        .append("      esac\n")
                        .append("      export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:+$PASEO_ELECTRON_FLAGS }--render-node-override=").append(GuestConfigLogic.VGBM_RENDER_NODE).append("\"\n")
                        .append("      ;;\n")
                        .append("  esac\n");
                } else {
                    sb.append("  case \":${LD_PRELOAD:-}:\" in\n")
                        .append("    *:").append(GuestConfigLogic.VGBM_SHIM_GUEST).append(":*) ;;\n")
                        .append("    *) export LD_PRELOAD=\"").append(GuestConfigLogic.VGBM_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
                        .append("  esac\n")
                        .append("  ORONIX_VGBM_ARGS='--render-node-override=").append(GuestConfigLogic.VGBM_RENDER_NODE).append("'\n");
                }
                sb.append("fi\n");
            }
        }

        if (workDir != null && !workDir.trim().isEmpty()) {
            sb.append("cd ").append(GuestConfigLogic.shQuote(workDir.trim())).append(" 2>/dev/null || true\n");
        }

        String mergedExtra = (recipeArgs.toString()
            + (extraArgs != null && !extraArgs.trim().isEmpty() ? (" " + extraArgs.trim()) : "")).trim();
        String cmd = execClean.trim();
        if (!mergedExtra.isEmpty()) {
            if (cmd.endsWith(" --")) {
                cmd = cmd.substring(0, cmd.length() - 3) + " " + mergedExtra + " --";
            } else {
                cmd = cmd + " " + mergedExtra;
            }
        }
        sb.append("exec ").append(cmd);
        return sb.toString();
    }

    private static boolean hasNonVulkanGlOrAngle(String... sources) {
        boolean sawGlAngle = false;
        boolean sawAngleVulkan = false;
        for (String s : sources) {
            if (s == null || s.isEmpty()) continue;
            String[] toks = splitHeadTokens(s, 64);
            for (int i = 0; i < toks.length; i++) {
                String t = toks[i];
                if ("--".equals(t)) break;
                if (t.startsWith("--use-gl=")) {
                    if (!"angle".equals(t.substring(9))) return true;
                    sawGlAngle = true;
                } else if ("--use-gl".equals(t)) {
                    if (i + 1 >= toks.length || !"angle".equals(toks[i + 1])) return true;
                    sawGlAngle = true;
                    i++;
                } else if (t.startsWith("--use-angle=")) {
                    if (!"vulkan".equals(t.substring(12))) return true;
                    sawAngleVulkan = true;
                } else if ("--use-angle".equals(t)) {
                    if (i + 1 >= toks.length || !"vulkan".equals(toks[i + 1])) return true;
                    sawAngleVulkan = true;
                    i++;
                }
            }
        }
        return sawGlAngle && !sawAngleVulkan;
    }

    private static boolean containsFlag(String s, String flag) {
        if (s == null || s.isEmpty()) return false;
        return s.contains(flag);
    }

    private static boolean containsFlagOption(String s, String flag) {
        if (s == null || s.isEmpty()) return false;
        int from = 0;
        while ((from = s.indexOf(flag, from)) >= 0) {
            boolean leftOk = from == 0 || Character.isWhitespace(s.charAt(from - 1));
            int end = from + flag.length();
            boolean rightOk = end == s.length() || Character.isWhitespace(s.charAt(end)) || s.charAt(end) == '=';
            if (leftOk && rightOk) return true;
            from = end;
        }
        return false;
    }

    private static boolean hasFlagValue(String s, String flag, String value) {
        if (s == null || s.isEmpty()) return false;
        String[] toks = splitHeadTokens(s, 64);
        String prefix = flag + "=";
        for (int i = 0; i < toks.length; i++) {
            if (toks[i].startsWith(prefix) && value.equals(toks[i].substring(prefix.length()))) return true;
            if (flag.equals(toks[i]) && i + 1 < toks.length && value.equals(toks[i + 1])) return true;
        }
        return false;
    }

    private static String findEnvValue(Map<String, String> appDefaults, String extraEnv, String key) {
        String found = (appDefaults != null && appDefaults.containsKey(key))
            ? appDefaults.get(key) : null;
        if (found != null) found = found.trim();
        if (extraEnv == null || extraEnv.isEmpty()) return found;
        for (String line : extraEnv.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("!")) {
                if (key.equals(t.substring(1).trim())) found = null;
                continue;
            }
            if (t.startsWith("unset ") || t.startsWith("unset\t")) {
                if (key.equals(t.substring(5).trim())) found = null;
                continue;
            }
            int eq = t.indexOf('=');
            if (eq > 0 && key.equals(t.substring(0, eq).trim())) found = t.substring(eq + 1).trim();
        }
        return found;
    }

    private static String[] splitHeadTokens(String s, int limit) {
        ArrayList<String> out = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n && out.size() < limit) {
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= n) break;
            StringBuilder tok = new StringBuilder();
            char quote = 0;
            while (i < n) {
                char c = s.charAt(i);
                if (quote == 0) {
                    if (Character.isWhitespace(c)) break;
                    if (c == '"' || c == '\'') { quote = c; i++; continue; }
                    if (c == '\\' && i + 1 < n) { tok.append(s.charAt(i + 1)); i += 2; continue; }
                    tok.append(c);
                    i++;
                } else {
                    if (c == quote) { quote = 0; i++; continue; }
                    if (quote == '"' && c == '\\' && i + 1 < n) {
                        char nx = s.charAt(i + 1);
                        if (nx == '"' || nx == '\\' || nx == '$' || nx == '`') { tok.append(nx); i += 2; continue; }
                    }
                    tok.append(c);
                    i++;
                }
            }
            out.add(tok.toString());
        }
        return out.toArray(new String[0]);
    }

    private static boolean isForcedX11Env(Map<String, String> appDefaults, String extraEnv) {
        return "x11".equals(findEnvValue(appDefaults, extraEnv, "GDK_BACKEND"))
            || "xcb".equals(findEnvValue(appDefaults, extraEnv, "QT_QPA_PLATFORM"))
            || "x11".equals(findEnvValue(appDefaults, extraEnv, "SDL_VIDEODRIVER"));
    }
}
