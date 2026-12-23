package today.honkai.oronix;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Pure Java helpers for .desktop parsing, symlink clamping, and launch wrapping (no Android deps). */
final class DesktopLogic {
    static final int RECIPE_NONE = 0;
    static final int RECIPE_FIREFOX = 1;
    static final int RECIPE_ELECTRON = 2;
    static final int RECIPE_ZED = 3;
    static final int RECIPE_X11 = 4;
    static final int RECIPE_WINE = 5;

    static final String RECIPE_KEY_NONE = "none";
    static final String RECIPE_KEY_FIREFOX = "firefox";
    static final String RECIPE_KEY_ELECTRON = "electron";
    static final String RECIPE_KEY_ZED = "zed";
    static final String RECIPE_KEY_X11 = "x11";
    static final String RECIPE_KEY_WINE = "wine";

    static final String ZINK_SHIM_GUEST = "/run/user/0/libzinkkopper.so";
    static final String EGL_MESA_VENDOR = "/run/opengl-driver/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = "/run/opengl-driver/lib/dri";
    static final String MANAGED_SH_MARKER = "# Managed by Oronix";
    static final String ENV_GPU_BLOCK_START = "# >>> oronix-gpu >>>";
    static final String ENV_GPU_BLOCK_END = "# <<< oronix-gpu <<<";

    static final String[] MOZ_SANDBOX_VARS = {
        "MOZ_DISABLE_CONTENT_SANDBOX",
        "MOZ_DISABLE_RDD_SANDBOX",
        "MOZ_DISABLE_GMP_SANDBOX",
        "MOZ_DISABLE_SOCKET_PROCESS_SANDBOX",
        "MOZ_DISABLE_UTILITY_SANDBOX",
        "MOZ_DISABLE_GPU_SANDBOX",
    };
    static final String[] APP_SANDBOX_VARS = {
        "ELECTRON_DISABLE_SANDBOX",
        "QTWEBENGINE_DISABLE_SANDBOX",
        "WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS",
        "ORONIX_NO_SANDBOX",
    };

    static final String DEFAULT_LANG = "en_US.UTF-8";
    static final String FALLBACK_LANG = "C.UTF-8";
    static final String DEFAULT_USERNAME = "user";
    private static final Pattern ENV_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern LANG_VALUE = Pattern.compile("^[A-Za-z][A-Za-z0-9._@-]{0,63}$");
    private static final Pattern TIMEZONE_ID = Pattern.compile("^[A-Za-z0-9_+.-]+(/[A-Za-z0-9_+.-]+)*$");
    private static final Pattern USERNAME = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");
    private static final Set<String> RESERVED_USERS = new HashSet<>(Arrays.asList(
        "root", "bin", "daemon", "adm", "lp", "sync", "shutdown", "halt", "mail", "news",
        "uucp", "operator", "man", "postmaster", "cron", "ftp", "sshd", "at", "squid", "xfs",
        "games", "postgres", "cyrus", "vpopmail", "ntp", "smmsp", "guest", "nobody", "nogroup",
        "users", "wheel", "tty", "disk", "kmem", "floppy", "audio", "cdrom", "dialout", "video",
        "input", "kvm", "render", "shadow", "utmp", "www-data", "messagebus", "dbus"
    ));
    private static final Pattern ELECTRON_WRAPPER_HINT = Pattern.compile(
        "(?<![A-Za-z0-9_])NIXOS_OZONE_WL(?![A-Za-z0-9_])|/libexec/electron(?:/|[\\s\"';|&]|$)|/bin/electron(?:[\\s\"';|&]|$)");
    private static final Set<String> FIREFOX_APPS = new HashSet<>(Arrays.asList(
        "firefox", "firefox-esr", "firefox-developer-edition", "firefox-nightly",
        "librewolf", "waterfox", "thunderbird", "zen", "zen-bin", "floorp"
    ));
    private static final Set<String> ELECTRON_APPS = new HashSet<>(Arrays.asList(
        "code", "code-oss", "code-insiders", "codium", "vscodium", "cursor", "windsurf",
        "electron", "chromium", "google-chrome", "google-chrome-stable", "brave",
        "brave-browser", "obsidian", "discord", "slack", "element-desktop",
        "signal-desktop", "spotify", "vesktop", "paseo-desktop"
    ));
    private static final Set<String> VSCODE_APPS = new HashSet<>(Arrays.asList(
        "code", "code-oss", "code-insiders", "codium", "vscodium", "cursor", "windsurf"
    ));
    private static final Set<String> ZED_APPS = new HashSet<>(Arrays.asList(
        "zed", "zeditor", "zed-editor", "zed-preview", "dev.zed.zed", "dev.zed.zed-preview"
    ));
    private static final Set<String> X11_APPS = new HashSet<>(Arrays.asList(
        "wps", "et", "wpp", "wpspdf", "wpsoffice",
        "wps-office-wps", "wps-office-et", "wps-office-wpp", "wps-office-pdf", "wps-office-prometheus"
    ));
    private static final Set<String> WINE_APPS = new HashSet<>(Arrays.asList(
        "wine", "wine64", "oronix-wine", "winecfg", "wineboot", "wineconsole",
        "box64", "oronix-box64",
        "explorer.exe", "regedit", "msiexec", "winefile", "notepad"
    ));

    static final class ParsedEntry {
        String name;
        String execRaw;
        String execClean;
        String execBase;
        String icon = "";
        String wmClass = "";
        String workDir = "";
        String categories = "";
        boolean terminal;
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

    static String extractExecLine(String script, String fallback) {
        if (script == null || script.isEmpty()) return fallback != null ? fallback : "";
        int nl = script.lastIndexOf('\n');
        String last = nl >= 0 ? script.substring(nl + 1) : script;
        return last.startsWith("exec ") ? last.substring(5) : (fallback != null ? fallback : "");
    }

    /** Paseo forwards unknown argv flags to its CLI parser; pass Chromium flags via PASEO_ELECTRON_FLAGS instead. */
    static boolean isPaseoApp(String execBase, String wmClass, String key) {
        String[] cands = {
            execBase != null ? execBase.toLowerCase(Locale.US) : "",
            wmClass != null ? wmClass.toLowerCase(Locale.US) : "",
            key != null ? key.toLowerCase(Locale.US).replace(".desktop", "") : ""
        };
        for (String c : cands) {
            if ("paseo".equals(c) || "paseo-desktop".equals(c)) return true;
        }
        return false;
    }

    private static int matchAppSet(String c) {
        if (c == null || c.isEmpty()) return RECIPE_NONE;
        if (FIREFOX_APPS.contains(c)) return RECIPE_FIREFOX;
        if (ELECTRON_APPS.contains(c)) return RECIPE_ELECTRON;
        if (ZED_APPS.contains(c)) return RECIPE_ZED;
        if (X11_APPS.contains(c)) return RECIPE_X11;
        if (WINE_APPS.contains(c) || (c.length() > 4 && c.endsWith(".exe"))) return RECIPE_WINE;
        return RECIPE_NONE;
    }

    static int matchRecipe(String execBase, String wmClass, String key) {
        String ex = execBase != null ? execBase.toLowerCase(Locale.US) : "";
        String wm = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
        String kb = key != null ? key.toLowerCase(Locale.US).replace(".desktop", "") : "";

        int r = matchAppSet(ex);
        if (r != RECIPE_NONE) return r;
        if (kb.startsWith("wine-") || kb.startsWith("builtin:wine-") || kb.startsWith("wine/")) {
            return RECIPE_WINE;
        }
        r = matchAppSet(wm);
        if (r != RECIPE_NONE) return r;
        return matchAppSet(kb);
    }

    static String normalizeRecipeOverride(String v) {
        if (RECIPE_KEY_NONE.equals(v)) return RECIPE_KEY_NONE;
        if (RECIPE_KEY_FIREFOX.equals(v)) return RECIPE_KEY_FIREFOX;
        if (RECIPE_KEY_ELECTRON.equals(v)) return RECIPE_KEY_ELECTRON;
        if (RECIPE_KEY_ZED.equals(v)) return RECIPE_KEY_ZED;
        if (RECIPE_KEY_X11.equals(v)) return RECIPE_KEY_X11;
        if (RECIPE_KEY_WINE.equals(v)) return RECIPE_KEY_WINE;
        return "";
    }

    static int resolveRecipe(int detectedRecipe, String overrideKey) {
        if (RECIPE_KEY_NONE.equals(overrideKey)) return RECIPE_NONE;
        if (RECIPE_KEY_FIREFOX.equals(overrideKey)) return RECIPE_FIREFOX;
        if (RECIPE_KEY_ELECTRON.equals(overrideKey)) return RECIPE_ELECTRON;
        if (RECIPE_KEY_ZED.equals(overrideKey)) return RECIPE_ZED;
        if (RECIPE_KEY_X11.equals(overrideKey)) return RECIPE_X11;
        if (RECIPE_KEY_WINE.equals(overrideKey)) return RECIPE_WINE;
        return detectedRecipe;
    }

    /** Returns >0 (higher is better) when an existing window matches a launched app in the same instance. */
    static int matchWindowScore(String winInstId, String winAppKey, String winAppId,
                                String instId, String appKey, String wmClass, String execBase) {
        String wi = winInstId != null ? winInstId : "";
        String ti = instId != null ? instId : "";
        if (!wi.isEmpty() && !ti.isEmpty() && !wi.equals(ti)) return 0;
        int bonus = !wi.isEmpty() ? 1 : 0;
        String wak = winAppKey != null ? winAppKey.toLowerCase(Locale.US) : "";
        String ak = appKey != null ? appKey.toLowerCase(Locale.US) : "";
        if (!ak.isEmpty() && ak.equals(wak)) return 6 + bonus;
        String aid = winAppId != null ? winAppId.toLowerCase(Locale.US) : "";
        if (aid.isEmpty()) return 0;
        String wm = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
        String ex = execBase != null ? execBase.toLowerCase(Locale.US) : "";
        String kb = ak.endsWith(".desktop") ? ak.substring(0, ak.length() - 8) : ak;
        if (aid.equals(wm) || aid.equals(ex) || aid.equals(kb)) return 4 + bonus;
        if ((!wm.isEmpty() && (aid.endsWith("." + wm) || wm.endsWith("." + aid)))
            || (!ex.isEmpty() && (aid.endsWith("." + ex) || ex.endsWith("." + aid)))
            || (!kb.isEmpty() && (aid.endsWith("." + kb) || kb.endsWith("." + aid)))) {
            return 2 + bonus;
        }
        return 0;
    }

    static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static String buildGpuProfile(String icd, boolean zink, boolean hasEglVendor, boolean hasDriDir) {
        String clean = icd != null ? icd.trim() : "";
        if (clean.isEmpty()) return "";
        String quoted = shQuote(clean);
        StringBuilder sb = new StringBuilder();
        sb.append("export VK_DRIVER_FILES=").append(quoted).append('\n');
        sb.append("export VK_ICD_FILENAMES=").append(quoted).append('\n');
        if (zink) {
            if (hasEglVendor) {
                sb.append("export __EGL_VENDOR_LIBRARY_FILENAMES=\"${__EGL_VENDOR_LIBRARY_FILENAMES:-")
                    .append(EGL_MESA_VENDOR).append("}\"\n");
            }
            if (hasDriDir) {
                sb.append("export LIBGL_DRIVERS_PATH=\"${LIBGL_DRIVERS_PATH:-")
                    .append(DRI_DRIVERS_DIR).append("}\"\n");
            }
            sb.append("export MESA_LOADER_DRIVER_OVERRIDE=zink\n");
            sb.append("export GALLIUM_DRIVER=zink\n");
        }
        /* libzinkkopper.so handles both Zink/Kopper EGL and KGSL Turnip VK_KHR_display filtering,
         * and passes through transparently on musl; keep LD_PRELOAD strictly inside login profile. */
        sb.append("if [ -r ").append(ZINK_SHIM_GUEST).append(" ]; then\n")
            .append("  case \":${LD_PRELOAD:-}:\" in\n")
            .append("    *:").append(ZINK_SHIM_GUEST).append(":*) ;;\n")
            .append("    *) export LD_PRELOAD=\"").append(ZINK_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
            .append("  esac\n")
            .append("fi\n");
        return sb.toString();
    }

    static String buildSshdGpuConf(String icd, String effectiveHome) {
        String home = effectiveHome != null ? effectiveHome.trim() : "";
        if (home.isEmpty() || !home.startsWith("/")) {
            home = "/root";
        } else {
            for (int i = 0; i < home.length(); i++) {
                char c = home.charAt(i);
                if (c <= 0x20 || c == 0x7f) {
                    home = "/root";
                    break;
                }
            }
            home = stripTrailingSlash(home);
            if ("/".equals(home)) home = "/root";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(MANAGED_SH_MARKER).append('\n');
        sb.append("SetEnv PATH=").append(home).append("/.nix-profile/bin:")
            .append(home).append("/.local/state/oronix/runtime/bin:")
            .append("/nix/var/nix/profiles/default/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        String normIcd = normalizeVkIcdSpec(icd);
        if (normIcd != null && !normIcd.isEmpty()) {
            sb.append(" VK_DRIVER_FILES=").append(normIcd)
                .append(" VK_ICD_FILENAMES=").append(normIcd);
        }
        sb.append('\n');
        return sb.toString();
    }

    static String updateManagedEnvBlock(String existingContent, String icd) {
        String normIcd = normalizeVkIcdSpec(icd);
        String cleanIcd = normIcd != null ? normIcd : "";
        String existing = existingContent != null ? existingContent : "";
        String norm = existing.indexOf('\r') >= 0
            ? existing.replace("\r\n", "\n").replace("\r", "\n") : existing;
        String[] rawLines = norm.isEmpty() ? new String[0] : norm.split("\n", -1);
        int lineCount = rawLines.length;
        if (lineCount > 0 && rawLines[lineCount - 1].isEmpty()) lineCount--;

        java.util.List<String> kept = new java.util.ArrayList<>(lineCount + 4);
        boolean foundBlock = false;
        int insertAt = -1;
        int i = 0;
        while (i < lineCount) {
            if (ENV_GPU_BLOCK_START.equals(rawLines[i].trim())) {
                int end = -1;
                for (int j = i + 1; j < lineCount; j++) {
                    if (ENV_GPU_BLOCK_END.equals(rawLines[j].trim())) {
                        end = j;
                        break;
                    }
                }
                if (end >= 0) {
                    if (!foundBlock) insertAt = kept.size();
                    foundBlock = true;
                    i = end + 1;
                    continue;
                }
            }
            kept.add(rawLines[i]);
            i++;
        }

        if (cleanIcd.isEmpty()) {
            if (!foundBlock) return existing;
            if (kept.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String l : kept) sb.append(l).append('\n');
            return sb.toString();
        }

        java.util.List<String> block = Arrays.asList(
            ENV_GPU_BLOCK_START,
            "VK_DRIVER_FILES=" + cleanIcd,
            "VK_ICD_FILENAMES=" + cleanIcd,
            ENV_GPU_BLOCK_END
        );
        if (insertAt >= 0 && insertAt <= kept.size()) {
            kept.addAll(insertAt, block);
        } else {
            kept.addAll(block);
        }
        StringBuilder sb = new StringBuilder();
        for (String l : kept) sb.append(l).append('\n');
        return sb.toString();
    }

    static String buildCompatProfile(boolean disableGlycinSandbox, boolean disableAppSandbox) {
        StringBuilder sb = new StringBuilder();
        if (disableGlycinSandbox) {
            /* Unrooted Android SELinux blocks /proc/sys/kernel/overflowuid, breaking glycin's bwrap probe fallback */
            sb.append("export GLYCIN_DISABLE_SANDBOX=i-know-the-risks\n");
        }
        if (disableAppSandbox) {
            /* Also cover Firefox/Electron/Chromium/QtWebEngine/WebKitGTK launched outside buildLaunchScript */
            for (String v : MOZ_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
            for (String v : APP_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
        }
        return sb.toString();
    }

    static String sanitizeLang(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("LANG=")) s = s.substring(5).trim();
        return LANG_VALUE.matcher(s).matches() ? s : "";
    }

    static String buildLocaleProfile(String lang) {
        String clean = sanitizeLang(lang);
        return clean.isEmpty() ? "" : ("export LANG=" + shQuote(clean) + "\n");
    }

    /** Default guest locale profile: uses en_US.UTF-8 when glibcLocales is present, else falls back to C.UTF-8. */
    static String buildDefaultLocaleProfile(String runtimeState) {
        String rt = (runtimeState != null && !runtimeState.isEmpty())
            ? runtimeState : "/root/.local/state/oronix/runtime";
        return "if [ -n \"${LOCALE_ARCHIVE:-}\" ] || [ -r /root/.nix-profile/lib/locale/locale-archive ] || [ -r "
            + shQuote(rt + "/lib/locale/locale-archive") + " ]; then\n"
            + "  export LANG=" + shQuote(DEFAULT_LANG) + "\n"
            + "else\n"
            + "  export LANG=" + shQuote(FALLBACK_LANG) + "\n"
            + "fi\n";
    }

    /** Validates an IANA timezone ID (e.g. Asia/Shanghai, UTC, Etc/GMT+8) against path traversal. */
    static String sanitizeTimezone(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64 || !TIMEZONE_ID.matcher(s).matches()) return "";
        for (String seg : s.split("/")) {
            if (".".equals(seg) || "..".equals(seg)) return "";
        }
        return s;
    }

    /** Formats a fixed-offset POSIX TZ fallback (e.g. UTC+8 -> {@code <+08>-8}) when tzdata is absent. */
    static String posixTzForOffsetMs(int offsetMs) {
        int totalSec = offsetMs / 1000;
        if (totalSec == 0 || Math.abs(totalSec) > 24 * 3600) return "UTC0";
        boolean east = totalSec > 0;
        int abs = Math.abs(totalSec);
        int h = abs / 3600;
        int m = (abs % 3600) / 60;
        int s = abs % 60;
        StringBuilder sb = new StringBuilder();
        sb.append('<').append(east ? '+' : '-').append(String.format(Locale.US, "%02d", h));
        if (m != 0 || s != 0) sb.append(String.format(Locale.US, "%02d", m));
        if (s != 0) sb.append(String.format(Locale.US, "%02d", s));
        sb.append('>');
        /* POSIX TZ offsets have inverted sign relative to ISO-8601 (east of UTC is negative). */
        if (east) sb.append('-');
        sb.append(h);
        if (m != 0 || s != 0) sb.append(':').append(String.format(Locale.US, "%02d", m));
        if (s != 0) sb.append(':').append(String.format(Locale.US, "%02d", s));
        return sb.toString();
    }

    static String buildTimezoneProfile(String tzValue, String tzDir) {
        if (tzValue == null || tzValue.isEmpty() || tzValue.indexOf('\n') >= 0 || tzValue.indexOf('\r') >= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("export TZ=").append(shQuote(tzValue)).append('\n');
        if (tzDir != null && tzDir.startsWith("/") && tzDir.indexOf('\n') < 0 && tzDir.indexOf('\r') < 0) {
            sb.append("export TZDIR=").append(shQuote(tzDir)).append('\n');
        }
        return sb.toString();
    }

    static String sanitizeUsername(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        return USERNAME.matcher(s).matches() && !RESERVED_USERS.contains(s) ? s : "";
    }

    /**
     * Upserts a single passwd/group entry for {@code id}, replacing prior entries with the same ID
     * or same name in Android's app-UID range (after APK reinstall). Returns {@code null} on conflict.
     */
    static String upsertIdEntry(String content, String name, int id, String newLine) {
        if (name == null || name.isEmpty() || id <= 0 || newLine == null || newLine.isEmpty()) return null;
        String idStr = Integer.toString(id);
        StringBuilder out = new StringBuilder();
        boolean replaced = false;
        if (content != null && !content.isEmpty()) {
            for (String line : content.split("\\r?\\n")) {
                if (line.isEmpty()) continue;
                String[] f = line.split(":", -1);
                if (f.length >= 3) {
                    boolean sameName = name.equals(f[0]);
                    boolean sameId = idStr.equals(f[2]);
                    if (sameName && !sameId) {
                        int existingId = -1;
                        try { existingId = Integer.parseInt(f[2]); } catch (NumberFormatException ignored) {}
                        if (existingId < 10000 || existingId == 65533 || existingId == 65534) return null;
                    }
                    if (sameName || sameId) {
                        if (!replaced) {
                            out.append(newLine).append('\n');
                            replaced = true;
                        }
                        continue;
                    }
                }
                out.append(line).append('\n');
            }
        }
        if (!replaced) out.append(newLine).append('\n');
        return out.toString();
    }

    static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        return buildLaunchScript(execClean, execBase, wmClass, key, matchRecipe(execBase, wmClass, key),
            workDir, fakeRoot, compatGlycin, compatSandbox, extraArgs, extraEnv);
    }

    static String buildLaunchScript(String execClean, String execBase, String wmClass,
                                    String key, int recipe, String workDir, boolean fakeRoot,
                                    boolean compatGlycin, boolean compatSandbox,
                                    String extraArgs, String extraEnv) {
        StringBuilder sb = new StringBuilder();
        sb.append("export XDG_SESSION_TYPE=\"${XDG_SESSION_TYPE:-wayland}\"\n");
        sb.append("export XDG_CURRENT_DESKTOP=\"${XDG_CURRENT_DESKTOP:-Oronix}\"\n");
        sb.append("export GDK_BACKEND=\"${GDK_BACKEND:-wayland}\"\n");
        sb.append("export QT_QPA_PLATFORM=\"${QT_QPA_PLATFORM:-wayland;xcb}\"\n");
        /* MuseScore / Muse Framework ignores QT_QPA_PLATFORM unless MU_QT_QPA_PLATFORM is set. */
        sb.append("export MU_QT_QPA_PLATFORM=\"${MU_QT_QPA_PLATFORM:-wayland;xcb}\"\n");
        sb.append("export SDL_VIDEODRIVER=\"${SDL_VIDEODRIVER:-wayland}\"\n");
        sb.append("export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\"\n");
        sb.append("export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\"\n");
        sb.append("export MOZ_ENABLE_WAYLAND=\"${MOZ_ENABLE_WAYLAND:-1}\"\n");
        sb.append("export ELECTRON_OZONE_PLATFORM_HINT=\"${ELECTRON_OZONE_PLATFORM_HINT:-auto}\"\n");

        if (compatGlycin) {
            sb.append("export GLYCIN_DISABLE_SANDBOX='i-know-the-risks'\n");
        } else {
            sb.append("unset GLYCIN_DISABLE_SANDBOX\n");
        }
        /* Electron checks env->HasVar("ELECTRON_DISABLE_SANDBOX"), so per-app disable must unset all vars. */
        if (compatSandbox) {
            for (String v : APP_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
        } else {
            sb.append("unset");
            for (String v : APP_SANDBOX_VARS) sb.append(' ').append(v);
            sb.append('\n');
        }

        boolean electronX11 = false;
        StringBuilder recipeArgs = new StringBuilder();
        if (recipe == RECIPE_FIREFOX) {
            /* Skip Mesa's pbuffer-only EGL_MESA_device_software and enable HW WebRender over Zink */
            sb.append("export ORONIX_EGL_HIDE_SW_DEVICE=\"${ORONIX_EGL_HIDE_SW_DEVICE:-1}\"\n");
            sb.append("if [ \"${MESA_LOADER_DRIVER_OVERRIDE:-}\" = zink ]; then export MOZ_WEBRENDER=\"${MOZ_WEBRENDER:-1}\"; fi\n");
            if (compatSandbox) {
                for (String v : MOZ_SANDBOX_VARS) sb.append("export ").append(v).append("=1\n");
            } else {
                sb.append("unset");
                for (String v : MOZ_SANDBOX_VARS) sb.append(' ').append(v);
                sb.append('\n');
            }
        } else if (recipe == RECIPE_ELECTRON) {
            boolean paseo = isPaseoApp(execBase, wmClass, key);
            String paseoEnv = paseo ? findEnvValue(extraEnv, "PASEO_ELECTRON_FLAGS") : null;
            boolean hasOzone = containsFlagOption(execClean, "--ozone-platform")
                || containsFlagOption(extraArgs, "--ozone-platform")
                || containsFlagOption(paseoEnv, "--ozone-platform");
            electronX11 = hasFlagValue(execClean, "--ozone-platform", "x11")
                || hasFlagValue(extraArgs, "--ozone-platform", "x11")
                || hasFlagValue(paseoEnv, "--ozone-platform", "x11")
                || "x11".equals(findEnvValue(extraEnv, "ELECTRON_OZONE_PLATFORM_HINT"));
            boolean wantAngle = !electronX11
                && !containsFlag(execClean, "--use-gl") && !containsFlag(extraArgs, "--use-gl") && !containsFlag(paseoEnv, "--use-gl")
                && !containsFlag(execClean, "--use-angle") && !containsFlag(extraArgs, "--use-angle") && !containsFlag(paseoEnv, "--use-angle")
                && !containsFlag(execClean, "--disable-gpu") && !containsFlag(extraArgs, "--disable-gpu") && !containsFlag(paseoEnv, "--disable-gpu");
            StringBuilder flagDst = paseo ? new StringBuilder() : recipeArgs;
            if (!hasOzone && !electronX11) {
                flagDst.append(" --ozone-platform=wayland --enable-wayland-ime");
                if (!containsFlag(execClean, "--wayland-text-input-version")
                    && !containsFlag(extraArgs, "--wayland-text-input-version")
                    && !containsFlag(paseoEnv, "--wayland-text-input-version")) {
                    flagDst.append(" --wayland-text-input-version=3");
                }
            }
            /* Route ANGLE straight to Vulkan (Turnip) when an ICD is configured, skipping Mesa GLES->Zink */
            if (paseo) {
                String baseFlags = flagDst.toString().trim();
                if (!baseFlags.isEmpty() || wantAngle) {
                    sb.append("ORONIX_PASEO_FLAGS=").append(shQuote(baseFlags)).append('\n');
                    if (wantAngle) {
                        sb.append("if [ -n \"${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}\" ]; then ORONIX_PASEO_FLAGS=\"${ORONIX_PASEO_FLAGS:+$ORONIX_PASEO_FLAGS }--use-gl=angle --use-angle=vulkan\"; fi\n");
                    }
                    sb.append("if [ -n \"$ORONIX_PASEO_FLAGS\" ]; then export PASEO_ELECTRON_FLAGS=\"${PASEO_ELECTRON_FLAGS:-$ORONIX_PASEO_FLAGS}\"; fi\n");
                }
            } else if (wantAngle) {
                sb.append("ORONIX_GPU_ARGS=''\n");
                sb.append("if [ -n \"${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}\" ]; then ORONIX_GPU_ARGS='--use-gl=angle --use-angle=vulkan'; fi\n");
                recipeArgs.append(" $ORONIX_GPU_ARGS");
            }
            if (compatSandbox && !containsFlag(execClean, "--no-sandbox") && !containsFlag(extraArgs, "--no-sandbox")) {
                recipeArgs.append(" --no-sandbox");
            }
            if (fakeRoot && execBase != null && VSCODE_APPS.contains(execBase.toLowerCase(Locale.US))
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
        if (recipe == RECIPE_X11 || electronX11 || isForcedX11Env(extraEnv)) {
            /* Unset Wayland-only Zink overrides for X11 apps on shm Xwayland; keep LD_PRELOAD so
             * zinkkopper's KGSL VK_KHR_display filter stays active while EGL hooks go inert. */
            sb.append("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n");
        }

        if (extraEnv != null && !extraEnv.trim().isEmpty()) {
            for (String line : extraEnv.split("\\r?\\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq <= 0) continue;
                String k = t.substring(0, eq).trim();
                String v = t.substring(eq + 1);
                if (ENV_KEY.matcher(k).matches()) {
                    sb.append("export ").append(k).append('=').append(shQuote(v)).append('\n');
                }
            }
        }

        if (workDir != null && !workDir.trim().isEmpty()) {
            sb.append("cd ").append(shQuote(workDir.trim())).append(" 2>/dev/null || true\n");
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

    private static String findEnvValue(String extraEnv, String key) {
        if (extraEnv == null || extraEnv.isEmpty()) return null;
        String found = null;
        for (String line : extraEnv.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq > 0 && key.equals(t.substring(0, eq).trim())) found = t.substring(eq + 1).trim();
        }
        return found;
    }

    private static String[] splitHeadTokens(String s, int limit) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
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

    private static boolean isForcedX11Env(String extraEnv) {
        if (extraEnv == null || extraEnv.isEmpty()) return false;
        for (String line : extraEnv.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String k = t.substring(0, eq).trim();
            String v = t.substring(eq + 1).trim();
            if (("GDK_BACKEND".equals(k) && "x11".equals(v))
                || ("QT_QPA_PLATFORM".equals(k) && "xcb".equals(v))
                || ("SDL_VIDEODRIVER".equals(k) && "x11".equals(v))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves a virtual path (and any symlinks returned by readlink) strictly inside rootfs '/'.
     * Returns normalized virtual path starting with '/', or null on symlink loop.
     */
    static String resolveVirtualPath(String vpath, Function<String, String> readlink) {
        if (vpath == null || vpath.isEmpty()) return "/";
        Deque<String> queue = new ArrayDeque<>();
        pushParts(queue, vpath, false);
        Deque<String> cur = new ArrayDeque<>();
        int hops = 0;

        while (!queue.isEmpty()) {
            String part = queue.pollFirst();
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!cur.isEmpty()) cur.pollLast();
                continue;
            }
            cur.addLast(part);
            String joined = joinParts(cur);
            String target = readlink != null ? readlink.apply(joined) : null;
            if (target != null && !target.isEmpty()) {
                if (++hops > 16) return null;
                cur.pollLast();
                if (target.startsWith("/")) cur.clear();
                pushParts(queue, target, true);
            }
        }
        return joinParts(cur);
    }

    /**
     * Returns the winId of the topmost descendant of {@code rootId} (picking the child with the
     * largest {@code seq} at each level), or 0 if none exists. Guards against parent cycles.
     */
    static int topmostChildWindow(int rootId, int[] ids, int[] parentIds, long[] seqs, int count) {
        return topmostLiftableChildWindow(rootId, ids, parentIds, null, seqs, count);
    }

    /**
     * Returns the winId of the topmost liftable descendant of {@code rootId}, traversing ONLY edges
     * where {@code liftable == null || liftable[i] == true} (picking the child with the largest
     * {@code seq} at each level), or 0 if none exists. Guards against parent cycles.
     */
    static int topmostLiftableChildWindow(int rootId, int[] ids, int[] parentIds,
                                          boolean[] liftable, long[] seqs, int count) {
        if (rootId <= 0 || count <= 0 || ids == null || parentIds == null || seqs == null) return 0;
        int n = Math.min(count, Math.min(ids.length, Math.min(parentIds.length, seqs.length)));
        if (liftable != null) n = Math.min(n, liftable.length);
        if (n <= 0) return 0;
        boolean[] visited = new boolean[n];
        int cur = rootId;
        for (int depth = 0; depth < n; depth++) {
            int best = -1;
            for (int i = 0; i < n; i++) {
                if (!visited[i]
                        && (liftable == null || liftable[i])
                        && parentIds[i] == cur
                        && ids[i] > 0 && ids[i] != cur && ids[i] != rootId) {
                    if (best < 0 || seqs[i] > seqs[best]) best = i;
                }
            }
            if (best < 0) break;
            visited[best] = true;
            cur = ids[best];
        }
        return cur == rootId ? 0 : cur;
    }

    private static final short[] ASCII_EVDEV = new short[128];
    static {
        mapKeyRow(2, "1234567890-=", "!@#$%^&*()_+");
        mapKeyRow(16, "qwertyuiop[]", "QWERTYUIOP{}");
        mapKeyRow(30, "asdfghjkl;'", "ASDFGHJKL:\"");
        mapKeyRow(41, "`", "~");
        mapKeyRow(43, "\\", "|");
        mapKeyRow(44, "zxcvbnm,./", "ZXCVBNM<>?");
        ASCII_EVDEV['\b'] = 14;
        ASCII_EVDEV['\t'] = 15;
        ASCII_EVDEV['\n'] = 28;
        ASCII_EVDEV['\r'] = 28;
        ASCII_EVDEV[' '] = 57;
        ASCII_EVDEV[0x7f] = 111;
    }

    private static void mapKeyRow(int baseEvdev, String normal, String shifted) {
        for (int i = 0; i < normal.length(); i++) {
            ASCII_EVDEV[normal.charAt(i)] = (short) (baseEvdev + i);
            ASCII_EVDEV[shifted.charAt(i)] = (short) ((baseEvdev + i) | 0x100);
        }
    }

    /**
     * Maps US-ASCII characters matching wlbridge's MIN_XKB_KEYMAP to {@code evdev | (shift ? 0x100 : 0)},
     * or 0 when unmapped (e.g. non-ASCII or unsupported control characters).
     */
    static int asciiToEvdev(char ch) {
        return ch < 128 ? ASCII_EVDEV[ch] : 0;
    }

    static final int[] SCALE_PRESETS_120 = { 120, 150, 180, 210, 240, 300, 360, 420, 480 };
    static final String ORIENT_LANDSCAPE = "landscape";
    static final String ORIENT_PORTRAIT = "portrait";

    static final String WIN_SIZE_FULL = "";
    static final String WIN_SIZE_CLIENT = "client";
    static final String WIN_SIZE_CLIENT_FIT = "client@fit";
    static final int WIN_SIZE_MIN_PX = 240;
    static final int WIN_SIZE_MAX_PX = 7680;
    static final String[] WIN_SIZE_PRESETS = {
        WIN_SIZE_FULL,
        "800x600",
        "800x600@fit",
        "1280x720",
        "1280x720@fit",
        "1920x1080",
        "1920x1080@fit",
        WIN_SIZE_CLIENT,
        WIN_SIZE_CLIENT_FIT
    };

    static final class ViewportSpec {
        static final int MODE_FULL = 0;
        static final int MODE_FIXED = 1;
        static final int MODE_CLIENT = 2;

        final int mode;
        final int width;
        final int height;
        final boolean aspectFit;

        ViewportSpec(int mode, int width, int height, boolean aspectFit) {
            this.mode = mode;
            this.width = width;
            this.height = height;
            this.aspectFit = aspectFit;
        }

        boolean isFullscreen() { return mode == MODE_FULL; }
        boolean isClientSize() { return mode == MODE_CLIENT; }

        String toCanonicalString() {
            if (mode == MODE_CLIENT) return aspectFit ? WIN_SIZE_CLIENT_FIT : WIN_SIZE_CLIENT;
            if (mode == MODE_FIXED && width >= WIN_SIZE_MIN_PX && width <= WIN_SIZE_MAX_PX
                    && height >= WIN_SIZE_MIN_PX && height <= WIN_SIZE_MAX_PX) {
                return width + "x" + height + (aspectFit ? "@fit" : "");
            }
            return WIN_SIZE_FULL;
        }
    }

    static final class ViewportLayout {
        final int viewW;
        final int viewH;
        final int virtW;
        final int virtH;
        final boolean fillParent;
        final boolean unmaximized;

        ViewportLayout(int viewW, int viewH, int virtW, int virtH, boolean fillParent, boolean unmaximized) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.virtW = virtW;
            this.virtH = virtH;
            this.fillParent = fillParent;
            this.unmaximized = unmaximized;
        }
    }

    private static final ViewportSpec VIEWPORT_FULL = new ViewportSpec(ViewportSpec.MODE_FULL, 0, 0, false);
    private static final ViewportSpec VIEWPORT_CLIENT = new ViewportSpec(ViewportSpec.MODE_CLIENT, 0, 0, false);
    private static final ViewportSpec VIEWPORT_CLIENT_FIT = new ViewportSpec(ViewportSpec.MODE_CLIENT, 0, 0, true);

    static ViewportSpec parseWindowSize(String raw) {
        if (raw == null) return VIEWPORT_FULL;
        String s = raw.trim();
        if (s.isEmpty() || "full".equalsIgnoreCase(s)) return VIEWPORT_FULL;
        boolean fit = false;
        String lower = s.toLowerCase(Locale.US);
        if (lower.endsWith("@fit")) {
            fit = true;
            s = s.substring(0, s.length() - 4).trim();
            lower = s.toLowerCase(Locale.US);
        }
        if (s.isEmpty() || "full".equals(lower)) return VIEWPORT_FULL;
        if (WIN_SIZE_CLIENT.equals(lower)) return fit ? VIEWPORT_CLIENT_FIT : VIEWPORT_CLIENT;
        int sep = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 'x' || c == 'X' || c == '\u00d7') {
                if (sep >= 0) return VIEWPORT_FULL;
                sep = i;
            }
        }
        if (sep <= 0 || sep >= s.length() - 1) return VIEWPORT_FULL;
        int w = parseBoundedPx(s.substring(0, sep).trim());
        int h = parseBoundedPx(s.substring(sep + 1).trim());
        if (w < 0 || h < 0) return VIEWPORT_FULL;
        return new ViewportSpec(ViewportSpec.MODE_FIXED, w, h, fit);
    }

    private static int parseBoundedPx(String s) {
        if (s.isEmpty() || s.length() > 5) return -1;
        int v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            v = v * 10 + (c - '0');
        }
        return (v >= WIN_SIZE_MIN_PX && v <= WIN_SIZE_MAX_PX) ? v : -1;
    }

    static String normalizeWindowSize(String raw) {
        return parseWindowSize(raw).toCanonicalString();
    }

    private static int[] fitAspect(int srcW, int srcH, int availW, int availH) {
        if (availW <= 0 || availH <= 0) return new int[]{ srcW, srcH };
        if ((long) availW * srcH <= (long) availH * srcW) {
            int h = Math.max(1, (int) (((long) availW * srcH + srcW / 2L) / srcW));
            return new int[]{ availW, Math.min(availH, h) };
        }
        int w = Math.max(1, (int) (((long) availH * srcW + srcH / 2L) / srcH));
        return new int[]{ Math.min(availW, w), availH };
    }

    static ViewportLayout computeViewportLayout(ViewportSpec spec, int availW, int availH, int clientW, int clientH) {
        if (spec == null || spec.isFullscreen()) {
            return new ViewportLayout(Math.max(0, availW), Math.max(0, availH), 0, 0, true, false);
        }
        if (spec.mode == ViewportSpec.MODE_FIXED) {
            if (!spec.aspectFit) {
                int vw = (availW > 0 && availH > 0) ? Math.min(spec.width, availW) : spec.width;
                int vh = (availW > 0 && availH > 0) ? Math.min(spec.height, availH) : spec.height;
                return new ViewportLayout(vw, vh, vw, vh, false, false);
            }
            int[] fit = fitAspect(spec.width, spec.height, availW, availH);
            return new ViewportLayout(fit[0], fit[1], spec.width, spec.height, false, false);
        }
        /* MODE_CLIENT */
        if (clientW <= 0 || clientH <= 0) {
            return new ViewportLayout(Math.max(0, availW), Math.max(0, availH), 0, 0, true, true);
        }
        if (!spec.aspectFit && ((availW <= 0 || availH <= 0) || (clientW <= availW && clientH <= availH))) {
            return new ViewportLayout(clientW, clientH, clientW, clientH, false, true);
        }
        int[] fit = fitAspect(clientW, clientH, availW, availH);
        return new ViewportLayout(fit[0], fit[1], clientW, clientH, false, true);
    }

    static int effectiveViewportScale120(String windowSize, int appExplicitScale120,
                                         int fallbackScale120, boolean liveOverride) {
        int fallback = fallbackScale120 > 0 ? clampScale120(fallbackScale120) : 120;
        if (parseWindowSize(windowSize).isFullscreen()) {
            return appExplicitScale120 > 0 ? clampScale120(appExplicitScale120) : fallback;
        }
        if (liveOverride) return 120;
        return appExplicitScale120 > 0 ? clampScale120(appExplicitScale120) : 120;
    }

    static String formatWindowSizeShort(String raw) {
        ViewportSpec s = parseWindowSize(raw);
        if (s.isFullscreen()) return "";
        if (s.mode == ViewportSpec.MODE_CLIENT) {
            return I18n.t(s.aspectFit ? S.desktop_winsize_short_client_fit : S.desktop_winsize_short_client);
        }
        return s.aspectFit
            ? I18n.t(S.desktop_winsize_short_fit, s.width, s.height)
            : (s.width + "\u00d7" + s.height);
    }

    static String formatWindowSizeLabel(String raw) {
        ViewportSpec s = parseWindowSize(raw);
        if (s.isFullscreen()) return I18n.t(S.desktop_winsize_full);
        if (s.mode == ViewportSpec.MODE_CLIENT) {
            return I18n.t(s.aspectFit ? S.desktop_winsize_client_fit : S.desktop_winsize_client);
        }
        return I18n.t(s.aspectFit ? S.desktop_winsize_fixed_fit : S.desktop_winsize_fixed_1to1, s.width, s.height);
    }

    static String formatViewportPreview(int physW, int physH, int appExplicitScale120,
                                        int fallbackScale120, String orient, String windowSize) {
        ViewportSpec spec = parseWindowSize(windowSize);
        int effS = effectiveViewportScale120(windowSize, appExplicitScale120, fallbackScale120, false);
        if (spec.isFullscreen()) {
            return formatLogicalPreview(physW, physH, effS, orient);
        }
        String scaleNote = appExplicitScale120 <= 0
            ? I18n.t(S.desktop_preview_scale_default_1x) : formatScale(effS);
        if (spec.isClientSize()) {
            String modeLbl = I18n.t(spec.aspectFit ? S.desktop_winsize_mode_fit : S.desktop_winsize_mode_1to1);
            return I18n.t(S.desktop_preview_client, modeLbl, scaleNote);
        }
        int lw = Math.max(1, (int) (((long) spec.width * 120L + effS / 2) / effS));
        int lh = Math.max(1, (int) (((long) spec.height * 120L + effS / 2) / effS));
        return I18n.t(spec.aspectFit ? S.desktop_preview_fixed_fit : S.desktop_preview_fixed_1to1,
            spec.width, spec.height, lw, lh, scaleNote);
    }

    /** Returns 0 for unset/inherit, otherwise clamps wp_fractional_scale_v1 units to [1.0x, 6.0x]. */
    static int clampScale120(int s120) {
        if (s120 <= 0) return 0;
        return Math.max(120, Math.min(720, s120));
    }

    static String normalizeOrientation(String v) {
        if (ORIENT_LANDSCAPE.equals(v)) return ORIENT_LANDSCAPE;
        if (ORIENT_PORTRAIT.equals(v)) return ORIENT_PORTRAIT;
        return "";
    }

    static final String STATUS_BAR_SHOW = "show";
    static final String STATUS_BAR_LANDSCAPE = "landscape";
    static final String STATUS_BAR_HIDE = "hide";
    static final String IME_MODE_RESIZE = "resize";
    static final String IME_MODE_OVERLAY = "overlay";
    static final String BACK_MODE_ESC = "esc";
    static final String BACK_MODE_NAV_BACK = "nav_back";
    static final String BACK_MODE_BACKGROUND = "background";
    static final String BACK_MODE_DOUBLE_CLOSE = "double_close";
    static final String BACK_MODE_IGNORE = "ignore";
    static final int CUTOUT_IGNORE_ALL = -1;
    static final int CUTOUT_MAX_DP_LIMIT = 200;

    static String normalizeImeMode(String v) {
        return IME_MODE_OVERLAY.equals(v) ? IME_MODE_OVERLAY : IME_MODE_RESIZE;
    }

    static String normalizeImeModeOverride(String v) {
        if (IME_MODE_RESIZE.equals(v)) return IME_MODE_RESIZE;
        if (IME_MODE_OVERLAY.equals(v)) return IME_MODE_OVERLAY;
        return "";
    }

    static String resolveImeMode(String globalMode, String appOverride) {
        String ov = normalizeImeModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeImeMode(globalMode);
    }

    static boolean isImeOverlay(String mode) {
        return IME_MODE_OVERLAY.equals(mode);
    }

    static String normalizeBackMode(String v) {
        if (BACK_MODE_NAV_BACK.equals(v)) return BACK_MODE_NAV_BACK;
        if (BACK_MODE_BACKGROUND.equals(v)) return BACK_MODE_BACKGROUND;
        if (BACK_MODE_DOUBLE_CLOSE.equals(v)) return BACK_MODE_DOUBLE_CLOSE;
        if (BACK_MODE_IGNORE.equals(v)) return BACK_MODE_IGNORE;
        return BACK_MODE_ESC;
    }

    static String normalizeBackModeOverride(String v) {
        if (BACK_MODE_ESC.equals(v)) return BACK_MODE_ESC;
        if (BACK_MODE_NAV_BACK.equals(v)) return BACK_MODE_NAV_BACK;
        if (BACK_MODE_BACKGROUND.equals(v)) return BACK_MODE_BACKGROUND;
        if (BACK_MODE_DOUBLE_CLOSE.equals(v)) return BACK_MODE_DOUBLE_CLOSE;
        if (BACK_MODE_IGNORE.equals(v)) return BACK_MODE_IGNORE;
        return "";
    }

    static String resolveBackMode(String globalMode, String appOverride) {
        String ov = normalizeBackModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeBackMode(globalMode);
    }

    /**
     * Returns true when a tap is near the client's zwp_text_input_v3 cursor rectangle.
     * Clients like SDL3/osu! report a zero-width left-edge caret for wide LTR search boxes,
     * so narrow carets extend further to the right while keeping a tight vertical band.
     */
    static boolean isTapNearImeCursor(float tapX, float tapY, int curX, int curY, int curW, int curH, float density) {
        float d = density > 0f ? density : 1f;
        float padY = 24f * d;
        float padLeft = 100f * d;
        float padRight = (curW <= Math.round(4f * d)) ? 960f * d : 120f * d;
        return tapY >= curY - padY && tapY <= curY + curH + padY
            && tapX >= curX - padLeft && tapX <= curX + curW + padRight;
    }

    /**
     * Returns true when a zwp_text_input_v3 enable commit matches Qt QAbstractItemView
     * (QListView/QTreeView/QTableView) type-ahead search rather than a text editor: no
     * surrounding text, default/unchanged content type (hint=0 or 7, purpose=0 — Qt omits
     * set_content_type when re-enabling with unchanged ImhNone), and a wide/square item
     * cell rect (logical w >= 24 && w >= h) instead of a narrow text caret.
     */
    static boolean isNonTextItemViewIme(boolean hasSurrounding, int hint, int purpose, int curLogW, int curLogH) {
        return !hasSurrounding && (hint == 0 || hint == 7) && purpose == 0
            && curLogW >= 24 && curLogH > 0 && curLogW >= curLogH;
    }

    /**
     * Binds an Android InputConnection for X11/Xwayland windows when a hardware keyboard is active
     * (so host IMEs can compose CJK and commit through X11ImeBridge without popping up a soft keyboard).
     */
    static boolean shouldBindHwX11Ime(boolean hasWindow, boolean hwKeyboard, boolean imeEnabled,
                                      boolean clientHasTextInput, boolean isX11Window,
                                      boolean hasX11Socket) {
        return hasWindow && hwKeyboard && !imeEnabled && !clientHasTextInput
            && isX11Window && hasX11Socket;
    }

    /**
     * Determines whether an active physical alphabetic keyboard is attached.
     * Combines Android Configuration state with an InputManager probe so OEM overrides
     * (e.g. ColorOS hardKeyboardHidden=YES) and USB-C/Bluetooth Configuration lag still
     * register as active while folded tablet pogo keyboards without an external alphabetic
     * device return false.
     */
    static boolean isHardwareKeyboardActive(boolean configHasHwKbd, boolean configHwKbdVisible,
                                            boolean hasEnabledExternalAlphaKeyboard) {
        return (configHasHwKbd && configHwKbdVisible) || hasEnabledExternalAlphaKeyboard;
    }

    /**
     * Suppresses Android InputConnection binding while projecting to an external display with an
     * active physical keyboard in {@code direct} mode (unless manually overridden via kbdBtn).
     * Single-screen hosts ({@code !externalDisplayHost}) always return false.
     */
    static boolean shouldSuppressAndroidImeBinding(boolean externalDisplayHost, boolean hwKeyboardActive,
                                                   String extHwKbdMode, boolean manualImeOverride) {
        return externalDisplayHost && hwKeyboardActive && !manualImeOverride
            && !ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(
                ExternalDisplayLogic.normalizeHwKbdMode(extHwKbdMode));
    }

    /**
     * Returns true only when soft IME should be auto-shown for a Wayland text-input field.
     * An active physical keyboard or suppressed editor binding always blocks auto-show.
     */
    static boolean shouldAutoShowSoftIme(boolean autoImeDisabled, boolean suppressAuto,
                                         boolean hwKeyboardActive, boolean suppressEditorBinding) {
        return !autoImeDisabled && !suppressAuto && !hwKeyboardActive && !suppressEditorBinding;
    }

    static String normalizeStatusBarMode(String v) {
        if (STATUS_BAR_SHOW.equals(v)) return STATUS_BAR_SHOW;
        if (STATUS_BAR_HIDE.equals(v)) return STATUS_BAR_HIDE;
        return STATUS_BAR_LANDSCAPE;
    }

    static boolean shouldHideStatusBar(String mode, boolean landscape, boolean multiWindow) {
        if (multiWindow) return false;
        String m = normalizeStatusBarMode(mode);
        return STATUS_BAR_HIDE.equals(m) || (STATUS_BAR_LANDSCAPE.equals(m) && landscape);
    }

    /** -1 = ignore all cutouts, 0 = always avoid, >0 = ignore edges with inset <= dp (clamped to 200). */
    static int normalizeCutoutMaxDp(int dp) {
        if (dp < 0) return CUTOUT_IGNORE_ALL;
        return Math.min(CUTOUT_MAX_DP_LIMIT, dp);
    }

    static int effectiveCutoutInset(int insetPx, int maxIgnoreDp, float density) {
        if (insetPx <= 0) return 0;
        int limit = normalizeCutoutMaxDp(maxIgnoreDp);
        if (limit == CUTOUT_IGNORE_ALL) return 0;
        if (limit == 0 || density <= 0f) return insetPx;
        return insetPx <= Math.round(limit * density) ? 0 : insetPx;
    }

    static String formatScale(int s120) {
        int s = s120 > 0 ? s120 : 120;
        double v = s / 120.0;
        String t = String.format(Locale.US, "%.2f", v);
        if (t.endsWith("0")) t = t.substring(0, t.length() - 1);
        return t + "×";
    }

    static String formatLogicalPreview(int physW, int physH, int s120, String orient) {
        if (physW <= 0 || physH <= 0) return "";
        int s = s120 > 0 ? s120 : 120;
        int lw = Math.max(1, (int) (((long) physW * 120L + s / 2) / s));
        int lh = Math.max(1, (int) (((long) physH * 120L + s / 2) / s));
        if (ORIENT_LANDSCAPE.equals(orient)) {
            return I18n.t(S.desktop_preview_landscape, Math.max(lw, lh), Math.min(lw, lh));
        }
        if (ORIENT_PORTRAIT.equals(orient)) {
            return I18n.t(S.desktop_preview_portrait, Math.min(lw, lh), Math.max(lw, lh));
        }
        int shortSide = Math.min(lw, lh), longSide = Math.max(lw, lh);
        return I18n.t(S.desktop_preview_both, shortSide, longSide, longSide, shortSide);
    }

    static boolean containsNonAscii(CharSequence s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7f) return true;
        }
        return false;
    }

    /** Returns remaining cooldown ms before reusing a recently typed X11 keycode slot, or 0 when safe. */
    static long x11SlotReuseWaitMs(long elapsedMs, long guardMs) {
        if (guardMs <= 0L) return 0L;
        long elapsed = Math.max(0L, elapsedMs);
        return elapsed >= guardMs ? 0L : (guardMs - elapsed);
    }

    /** Returns remaining pacing delay ms before emitting the next XTEST key event, or 0 when ready. */
    static long x11KeyStepWaitMs(long elapsedMs, long stepMs) {
        if (stepMs <= 0L) return 0L;
        long elapsed = Math.max(0L, elapsedMs);
        return elapsed >= stepMs ? 0L : (stepMs - elapsed);
    }

    /** Maps a printable Unicode scalar value to its X11 keysym (Latin-1 direct, else 0x01000000 | cp). */
    static int x11KeysymForCodePoint(int cp) {
        if ((cp >= 0x20 && cp <= 0x7e) || (cp >= 0xa0 && cp <= 0xff)) return cp;
        if (cp >= 0x100 && cp <= 0x10ffff) return 0x01000000 | cp;
        return 0;
    }

    static boolean x11IsUppercaseLatin1Keysym(int sym) {
        return (sym >= 0x41 && sym <= 0x5a) || (sym >= 0xc0 && sym <= 0xde && sym != 0xd7);
    }

    static byte[] x11QueryExtension(String name) {
        int nl = name.length();
        int pad = (4 - (nl & 3)) & 3;
        int words = 2 + (nl + pad) / 4;
        byte[] b = new byte[words * 4];
        b[0] = 98; /* QueryExtension */
        b[2] = (byte) words; b[3] = (byte) (words >>> 8);
        b[4] = (byte) nl; b[5] = (byte) (nl >>> 8);
        for (int i = 0; i < nl; i++) b[8 + i] = (byte) name.charAt(i);
        return b;
    }

    static byte[] x11ChangeKeyboardMapping(int firstKeycode, int[] keysyms, int offset, int count) {
        int words = 2 + count;
        byte[] b = new byte[words * 4];
        b[0] = 100; /* ChangeKeyboardMapping */
        b[1] = (byte) count;
        b[2] = (byte) words; b[3] = (byte) (words >>> 8);
        b[4] = (byte) firstKeycode;
        b[5] = 1; /* keysyms_per_keycode */
        for (int i = 0; i < count; i++) {
            int s = keysyms[offset + i];
            int p = 8 + i * 4;
            b[p] = (byte) s; b[p + 1] = (byte) (s >>> 8);
            b[p + 2] = (byte) (s >>> 16); b[p + 3] = (byte) (s >>> 24);
        }
        return b;
    }

    /**
     * Remaps a single keycode to keysym. Uppercase Latin-1 keysyms use keysyms_per_keycode=2
     * ([sym, sym]) because Xwayland's XkbUpdateMapFromCore normalizes spk=1 uppercase letters
     * into ALPHABETIC [lower, upper], which would emit lowercase on unshifted KeyPress.
     */
    static byte[] x11ChangeKeyboardMappingSingle(int keycode, int keysym) {
        int spk = x11IsUppercaseLatin1Keysym(keysym) ? 2 : 1;
        int words = 2 + spk;
        byte[] b = new byte[words * 4];
        b[0] = 100; /* ChangeKeyboardMapping */
        b[1] = 1; /* keycode_count */
        b[2] = (byte) words; b[3] = (byte) (words >>> 8);
        b[4] = (byte) keycode;
        b[5] = (byte) spk;
        for (int i = 0; i < spk; i++) {
            int p = 8 + i * 4;
            b[p] = (byte) keysym; b[p + 1] = (byte) (keysym >>> 8);
            b[p + 2] = (byte) (keysym >>> 16); b[p + 3] = (byte) (keysym >>> 24);
        }
        return b;
    }

    static final int X11_XKB_MAP_INSPECT_MASK = 0x16; /* KeySyms (0x02) | ModifierMap (0x04) | KeyActions (0x10) */

    static byte[] x11ListInputDevices(int xinputMajor) {
        return new byte[]{ (byte) xinputMajor, 2, 1, 0 }; /* XI_ListInputDevices */
    }

    /** Extracts unique keyboard device IDs (IsXKeyboard=1, IsXExtensionKeyboard=3) from ListInputDevices reply. */
    static int[] x11ParseKeyboardDeviceIds(byte[] hdr, byte[] body) {
        if (hdr == null || hdr.length < 32 || body == null) return new int[0];
        int nDev = hdr[8] & 0xff;
        int avail = Math.min(nDev, body.length / 8);
        boolean[] seen = new boolean[256];
        int[] tmp = new int[avail];
        int out = 0;
        for (int i = 0; i < avail; i++) {
            int off = i * 8;
            int id = body[off + 4] & 0xff;
            int use = body[off + 6] & 0xff;
            if (id > 0 && (use == 1 || use == 3) && !seen[id]) {
                seen[id] = true;
                tmp[out++] = id;
            }
        }
        return java.util.Arrays.copyOf(tmp, out);
    }

    static byte[] x11XkbGetMapRequest(int xkbMajor, int deviceSpec, int fullMask) {
        byte[] b = new byte[28];
        b[0] = (byte) xkbMajor;
        b[1] = 8; /* X_kbGetMap */
        b[2] = 7; /* 7 * 4 = 28 bytes */
        b[4] = (byte) deviceSpec; b[5] = (byte) (deviceSpec >>> 8);
        b[6] = (byte) fullMask; b[7] = (byte) (fullMask >>> 8);
        return b;
    }

    /** Marks occupied and single-Unicode-owned keycodes from a core GetKeyboardMapping reply body. */
    static void x11MarkCoreKeyboardMapping(
            int minKc, int count, int symsPerKeycode, byte[] body,
            boolean[] occupied, boolean[] unicodeOwned) {
        if (body == null || occupied == null || unicodeOwned == null || symsPerKeycode <= 0 || count <= 0) return;
        for (int i = 0; i < count; i++) {
            int kc = minKc + i;
            if (kc < 0 || kc >= 256) continue;
            int base = i * symsPerKeycode * 4;
            boolean anyNonZero = false;
            boolean firstUnicode = false;
            boolean otherNonZero = false;
            for (int j = 0; j < symsPerKeycode && base + j * 4 + 4 <= body.length; j++) {
                int p = base + j * 4;
                int sym = (body[p] & 0xff) | ((body[p + 1] & 0xff) << 8)
                    | ((body[p + 2] & 0xff) << 16) | ((body[p + 3] & 0xff) << 24);
                if (sym != 0) {
                    anyNonZero = true;
                    if (j == 0 && (sym & 0xff000000) == 0x01000000) firstUnicode = true;
                    else otherNonZero = true;
                }
            }
            if (anyNonZero) {
                if (firstUnicode && !otherNonZero) unicodeOwned[kc] = true;
                else occupied[kc] = true;
            }
        }
    }

    /**
     * Parses an XkbGetMap reply (without KeyTypes=0x01) and ORs per-keycode safety flags across devices:
     * - hardUnsafe: keycodes carrying XKB KeyActions or ModifierMap bits (e.g. XTEST dev 5 Mod5/Alt/Meta)
     * - softUnsafe: multi-level / non-ONE_LEVEL keycodes (ktIndex[0] != 0 || width > 1 || groups > 1)
     * - occupied: keycodes holding any non-Unicode keysym (e.g. Home/Up/ISO_Level3_Shift on XTEST dev 5)
     * - unicodeOwned: keycodes holding only a single Unicode keysym (0x01000000..0x0110ffff)
     */
    static boolean x11MarkXkbMapKeycodes(
            byte[] hdr, byte[] body,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied, boolean[] unicodeOwned) {
        if (hdr == null || hdr.length < 32 || body == null || body.length < 8
                || hardUnsafe == null || softUnsafe == null || occupied == null || unicodeOwned == null) {
            return false;
        }
        int present = (hdr[12] & 0xff) | ((hdr[13] & 0xff) << 8);
        if ((present & 0x01) != 0) return false; /* KeyTypes variable-length section not parsed */
        int pos = 8;

        if ((present & 0x02) != 0) { /* KeySyms */
            int firstKeySym = hdr[17] & 0xff;
            int nKeySyms = hdr[20] & 0xff;
            for (int i = 0; i < nKeySyms; i++) {
                if (pos + 8 > body.length) return false;
                int kt0 = body[pos] & 0xff;
                int groups = body[pos + 4] & 0x0f;
                int width = body[pos + 5] & 0xff;
                int nSyms = (body[pos + 6] & 0xff) | ((body[pos + 7] & 0xff) << 8);
                pos += 8;
                if (nSyms > (body.length - pos) / 4) return false;
                int kc = firstKeySym + i;
                if (kc >= 0 && kc < 256) {
                    if (kt0 != 0 || width > 1 || groups > 1) softUnsafe[kc] = true;
                    boolean anyNonZero = false;
                    boolean firstUnicode = false;
                    boolean otherNonZero = false;
                    for (int j = 0; j < nSyms; j++) {
                        int p = pos + j * 4;
                        int sym = (body[p] & 0xff) | ((body[p + 1] & 0xff) << 8)
                            | ((body[p + 2] & 0xff) << 16) | ((body[p + 3] & 0xff) << 24);
                        if (sym != 0) {
                            anyNonZero = true;
                            if (j == 0 && (sym & 0xff000000) == 0x01000000) firstUnicode = true;
                            else otherNonZero = true;
                        }
                    }
                    if (anyNonZero) {
                        if (firstUnicode && !otherNonZero) unicodeOwned[kc] = true;
                        else occupied[kc] = true;
                    }
                }
                pos += nSyms * 4;
            }
        }

        if ((present & 0x10) != 0) { /* KeyActions */
            int firstKeyAct = hdr[21] & 0xff;
            int totalActs = (hdr[22] & 0xff) | ((hdr[23] & 0xff) << 8);
            int nKeyAct = hdr[24] & 0xff;
            int countBytes = (nKeyAct + 3) & ~3;
            if (countBytes > body.length - pos) return false;
            for (int i = 0; i < nKeyAct; i++) {
                int kc = firstKeyAct + i;
                if (kc >= 0 && kc < 256 && (body[pos + i] & 0xff) > 0) hardUnsafe[kc] = true;
            }
            pos += countBytes;
            if (totalActs > (body.length - pos) / 8) return false;
            pos += totalActs * 8;
        }

        if ((present & 0x20) != 0) { /* KeyBehaviors */
            int totalBeh = hdr[27] & 0xff;
            int skip = totalBeh * 4;
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x40) != 0) { /* VirtualMods */
            int vmods = (body[6] & 0xff) | ((body[7] & 0xff) << 8);
            int skip = (Integer.bitCount(vmods) + 3) & ~3;
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x08) != 0) { /* ExplicitComponents */
            int totalExp = hdr[30] & 0xff;
            int skip = (totalExp * 2 + 3) & ~3;
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x04) != 0) { /* ModifierMap */
            int totalMod = body[1] & 0xff;
            int bytes = (totalMod * 2 + 3) & ~3;
            if (bytes > body.length - pos) return false;
            for (int i = 0; i < totalMod; i++) {
                int kc = body[pos + i * 2] & 0xff;
                int mods = body[pos + i * 2 + 1] & 0xff;
                if (kc > 0 && mods != 0) hardUnsafe[kc] = true;
            }
            pos += bytes;
        }

        return true;
    }

    /**
     * Selects up to maxSlots safe keycodes scanning descending from maxKc to max(minKc + 1, 9).
     * Tier 1 picks action-free, modifier-free, ONE_LEVEL, non-occupied slots (empty or unicode-owned).
     * If fewer than 4 Tier 1 slots exist, Tier 2 also allows softUnsafe slots, never hardUnsafe/occupied.
     */
    static int[] x11SelectKeycodeSlots(
            int minKc, int maxKc,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied,
            int maxSlots) {
        if (maxSlots <= 0 || hardUnsafe == null || softUnsafe == null || occupied == null) return new int[0];
        int hi = Math.min(maxKc, 255);
        int lo = Math.max(minKc + 1, 9);
        if (hi < lo) return new int[0];
        int[] out = new int[maxSlots];
        int n = 0;
        for (int kc = hi; kc >= lo && n < maxSlots; kc--) {
            if (!hardUnsafe[kc] && !softUnsafe[kc] && !occupied[kc]) out[n++] = kc;
        }
        if (n < 4) {
            for (int kc = hi; kc >= lo && n < maxSlots; kc--) {
                if (!hardUnsafe[kc] && softUnsafe[kc] && !occupied[kc]) out[n++] = kc;
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    static byte[] x11TestKeyEvent(int xtestMajor, boolean press, int keycode) {
        byte[] b = new byte[36];
        b[0] = (byte) xtestMajor;
        b[1] = 2; /* X_XTestFakeInput */
        b[2] = 9; /* 9 * 4 = 36 bytes */
        b[4] = (byte) (press ? 2 : 3); /* KeyPress / KeyRelease */
        b[5] = (byte) keycode;
        return b;
    }

    static byte[] x11SendXkbNewKeyboardNotify(int window, int xkbEventBase, int deviceId, int minKc, int maxKc) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent */
        b[2] = 11; /* 11 * 4 = 44 bytes */
        b[4] = (byte) window; b[5] = (byte) (window >>> 8);
        b[6] = (byte) (window >>> 16); b[7] = (byte) (window >>> 24);
        /* event-mask = 0 delivers directly to the client that created destination window. */
        int e = 12;
        b[e] = (byte) xkbEventBase;
        b[e + 1] = 0; /* XkbNewKeyboardNotify */
        b[e + 8] = (byte) deviceId;
        b[e + 9] = (byte) deviceId;
        b[e + 10] = (byte) minKc; b[e + 11] = (byte) maxKc;
        b[e + 12] = (byte) minKc; b[e + 13] = (byte) maxKc;
        b[e + 16] = 7; /* XkbNKN_KeycodesMask | GeometryMask | DeviceIDMask */
        return b;
    }

    /**
     * Converts Android stylus spherical tilt (AXIS_TILT in [0, pi/2], AXIS_ORIENTATION in [-pi, pi]
     * clockwise from screen-up -Y) into Wayland zwp_tablet_tool_v2 planar tilt angles (degrees in
     * [-90, 90], positive when tool top tilts toward +X right / +Y down).
     */
    static void stylusTiltToDeg(float tiltRad, float orientRad, float[] outXY) {
        if (outXY == null || outXY.length < 2) return;
        if (Float.isNaN(tiltRad) || Float.isInfinite(tiltRad) || tiltRad <= 0f) {
            outXY[0] = 0f;
            outXY[1] = 0f;
            return;
        }
        double t = Math.min((double) tiltRad, Math.PI * 0.5);
        double o = (Float.isNaN(orientRad) || Float.isInfinite(orientRad)) ? 0.0 : (double) orientRad;
        double sinT = Math.sin(t);
        double cosT = Math.cos(t);
        double tx = Math.toDegrees(Math.atan2(sinT * Math.sin(o), cosT));
        double ty = Math.toDegrees(Math.atan2(-sinT * Math.cos(o), cosT));
        outXY[0] = (float) Math.max(-90.0, Math.min(90.0, tx));
        outXY[1] = (float) Math.max(-90.0, Math.min(90.0, ty));
    }

    static final long SPLASH_MAX_OPEN_MS = 15_000L;

    static final int MAX_BINDS = 128;
    static final int RESERVED_SYSTEM_BINDS = 12;
    static final int MAX_USER_BINDS = MAX_BINDS - RESERVED_SYSTEM_BINDS;

    private static String bindGuestPath(String spec) {
        if (spec == null) return null;
        int c = spec.indexOf(':');
        if (c <= 0 || c >= spec.length() - 1) return null;
        String guest = stripTrailingSlash(spec.substring(c + 1).trim());
        return guest.startsWith("/") && !"/".equals(guest) ? guest : null;
    }

    /** Places system binds first so user binds cannot crowd them out, deduplicating system guest paths. */
    static String[] mergeBinds(java.util.List<String> systemBinds, String[] userBinds) {
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.Set<String> reservedGuests = new java.util.HashSet<>();
        if (systemBinds != null) {
            for (String b : systemBinds) {
                if (out.size() >= MAX_BINDS) break;
                if (b == null || b.isEmpty()) continue;
                String guest = bindGuestPath(b);
                if (guest == null || !reservedGuests.add(guest)) continue;
                out.add(b);
            }
        }
        if (userBinds != null) {
            for (String b : userBinds) {
                if (out.size() >= MAX_BINDS) break;
                if (b == null || b.isEmpty()) continue;
                String guest = bindGuestPath(b);
                if (guest == null || reservedGuests.contains(guest)) continue;
                out.add(b);
            }
        }
        return out.toArray(new String[0]);
    }

    /** Returns true if any parsed "host:guest" bind targets Android external storage. */
    static boolean usesExternalStorageBind(String[] binds, String extRoot) {
        if (binds == null || binds.length == 0) return false;
        String normRoot = stripTrailingSlash(extRoot);
        for (String spec : binds) {
            if (spec == null) continue;
            int sep = spec.indexOf(':');
            if (sep <= 0) continue;
            String host = stripTrailingSlash(spec.substring(0, sep).trim());
            if (host.isEmpty()) continue;
            if ((!normRoot.isEmpty() && (host.equals(normRoot) || host.startsWith(normRoot + "/")))
                || host.equals("/sdcard") || host.startsWith("/sdcard/")
                || host.equals("/storage/self/primary") || host.startsWith("/storage/self/primary/")) {
                return true;
            }
        }
        return false;
    }

    static final class BindEntry {
        final String host;
        final String guest;

        BindEntry(String host, String guest) {
            this.host = host;
            this.guest = guest;
        }
    }

    static java.util.List<BindEntry> parseBindEntries(String raw) {
        java.util.List<BindEntry> out = new java.util.ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int c = s.indexOf(':');
            if (c <= 0 || c >= s.length() - 1) continue;
            String host = s.substring(0, c).trim();
            String guest = s.substring(c + 1).trim();
            if (host.isEmpty() || !guest.startsWith("/")) continue;
            out.add(new BindEntry(host, guest));
        }
        return out;
    }

    static String formatBindEntries(java.util.List<BindEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (BindEntry e : entries) {
            if (e == null || e.host == null || e.guest == null) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.host).append(':').append(e.guest);
        }
        return sb.toString();
    }

    static final class BindValidationError {
        final boolean hostField;
        final String message;

        BindValidationError(boolean hostField, String message) {
            this.hostField = hostField;
            this.message = message;
        }
    }

    static BindValidationError validateBindPairDetailed(String hostRaw, String guestRaw) {
        String host = hostRaw != null ? hostRaw.trim() : "";
        String guest = guestRaw != null ? guestRaw.trim() : "";
        if (host.isEmpty()) return new BindValidationError(true, I18n.t(S.desktop_bind_err_host_empty));
        if (!host.startsWith("/")) return new BindValidationError(true, I18n.t(S.desktop_bind_err_host_abs));
        if (host.indexOf(':') >= 0 || host.indexOf('\n') >= 0 || host.indexOf('\r') >= 0 || host.indexOf('\0') >= 0) {
            return new BindValidationError(true, I18n.t(S.desktop_bind_err_host_chars));
        }
        if (guest.isEmpty()) return new BindValidationError(false, I18n.t(S.desktop_bind_err_guest_empty));
        if (!guest.startsWith("/")) return new BindValidationError(false, I18n.t(S.desktop_bind_err_guest_abs));
        if ("/".equals(stripTrailingSlash(guest))) return new BindValidationError(false, I18n.t(S.desktop_bind_err_guest_root));
        if (guest.indexOf(':') >= 0 || guest.indexOf('\n') >= 0 || guest.indexOf('\r') >= 0 || guest.indexOf('\0') >= 0) {
            return new BindValidationError(false, I18n.t(S.desktop_bind_err_guest_chars));
        }
        return null;
    }

    static String validateBindPair(String hostRaw, String guestRaw) {
        BindValidationError err = validateBindPairDetailed(hostRaw, guestRaw);
        return err != null ? err.message : null;
    }

    static boolean containsBind(java.util.List<BindEntry> entries, String host, String guest) {
        if (entries == null || host == null || guest == null) return false;
        String nh = stripTrailingSlash(host.trim());
        String ng = stripTrailingSlash(guest.trim());
        for (BindEntry e : entries) {
            if (e != null && stripTrailingSlash(e.host).equals(nh) && stripTrailingSlash(e.guest).equals(ng)) {
                return true;
            }
        }
        return false;
    }

    /** Normalizes an HTTP proxy spec (host:port or http(s)://host:port). Returns "" if empty, null if invalid. */
    static String normalizeProxySpec(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '"' || c == '\'' || c == '#') return null;
        }
        String scheme = "";
        String rest = s;
        int sep = s.indexOf("://");
        if (sep >= 0) {
            scheme = s.substring(0, sep + 3).toLowerCase(Locale.US);
            if (!"http://".equals(scheme) && !"https://".equals(scheme)) return null;
            rest = s.substring(sep + 3);
        }
        while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        if (rest.isEmpty() || rest.indexOf('/') >= 0 || rest.indexOf('?') >= 0) return null;
        int colon = rest.lastIndexOf(':');
        if (colon <= 0 || colon >= rest.length() - 1) return null;
        String host = rest.substring(0, colon);
        String portStr = rest.substring(colon + 1);
        if (host.isEmpty()) return null;
        if (host.startsWith("[")) {
            if (!host.endsWith("]") || host.length() <= 2) return null;
        } else if (host.indexOf(':') >= 0) {
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            return null;
        }
        if (port < 1 || port > 65535) return null;
        return scheme + host + ":" + port;
    }

    /** Validates a guest VK_DRIVER_FILES path (or colon-separated paths). Returns "" if empty, null if invalid. */
    static String normalizeVkIcdSpec(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return null;
        }
        String[] parts = s.split(":", -1);
        for (String part : parts) {
            if (part.isEmpty() || !part.startsWith("/") || "/".equals(part) || part.endsWith("/")) return null;
        }
        return s;
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) return "";
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
    }

    /** Hold a closing non-interactive top-level window briefly so splash->main handoff stays foreground under BAL. */
    static boolean shouldHoldSplashHandoff(int parentWinId, boolean closeRequested,
                                           boolean userInteracted, long openDurationMs,
                                           boolean hasNewerWindow) {
        return parentWinId <= 0 && !closeRequested && !userInteracted && !hasNewerWindow
            && openDurationMs >= 0L && openDurationMs < SPLASH_MAX_OPEN_MS;
    }

    static final String MANAGED_MENU_MARKER = "<!-- Managed by Oronix -->";
    static final String DEFAULT_APPLICATIONS_MENU_XML =
        "<?xml version=\"1.0\"?>\n"
        + "<!DOCTYPE Menu PUBLIC \"-//freedesktop//DTD Menu 1.0//EN\"\n"
        + " \"http://www.freedesktop.org/standards/menu-spec/1.0/menu.dtd\">\n"
        + MANAGED_MENU_MARKER + "\n"
        + "<Menu>\n"
        + "  <Name>Applications</Name>\n"
        + "  <DefaultAppDirs/>\n"
        + "  <DefaultDirectoryDirs/>\n"
        + "  <DefaultMergeDirs/>\n"
        + "  <Menu>\n"
        + "    <Name>Development</Name>\n"
        + "    <Include><Category>Development</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Games</Name>\n"
        + "    <Include><Category>Game</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Graphics</Name>\n"
        + "    <Include><Category>Graphics</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Internet</Name>\n"
        + "    <Include><Category>Network</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Multimedia</Name>\n"
        + "    <Include>\n"
        + "      <Or>\n"
        + "        <Category>AudioVideo</Category>\n"
        + "        <Category>Audio</Category>\n"
        + "        <Category>Video</Category>\n"
        + "      </Or>\n"
        + "    </Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Office</Name>\n"
        + "    <Include><Category>Office</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>System</Name>\n"
        + "    <Include><Category>System</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Utilities</Name>\n"
        + "    <Include><Category>Utility</Category></Include>\n"
        + "  </Menu>\n"
        + "  <Menu>\n"
        + "    <Name>Other</Name>\n"
        + "    <OnlyUnallocated/>\n"
        + "    <Include><All/></Include>\n"
        + "  </Menu>\n"
        + "</Menu>\n";

    /**
     * Returns true when a managed config file should be written: either missing ({@code existing == null})
     * or previously written by Oronix (contains {@code marker}) with different content.
     */
    static boolean shouldWriteManagedFile(String existing, String desired, String marker) {
        if (desired == null) return false;
        if (existing == null) return true;
        return marker != null && !marker.isEmpty() && existing.contains(marker) && !desired.equals(existing);
    }

    /** Appends Oronix Nix and /etc/xdg entries to XDG_CONFIG_DIRS without clobbering or duplicating existing paths. */
    static String buildXdgConfigDirsProfile(String runtimeState) {
        String rt = (runtimeState != null && !runtimeState.isEmpty()) ? runtimeState : "/root/.local/state/oronix/runtime";
        return "for _oronix_cd in /root/.nix-profile/etc/xdg " + shQuote(rt + "/etc/xdg")
            + " /nix/var/nix/profiles/default/etc/xdg /etc/xdg; do\n"
            + "  case \":${XDG_CONFIG_DIRS:-}:\" in\n"
            + "    *:\"$_oronix_cd\":*) ;;\n"
            + "    *) export XDG_CONFIG_DIRS=\"${XDG_CONFIG_DIRS:+$XDG_CONFIG_DIRS:}$_oronix_cd\" ;;\n"
            + "  esac\n"
            + "done\n"
            + "unset _oronix_cd\n";
    }

    /**
     * Parses {pgid, sid} from a Linux /proc/<pid>/stat line, tolerating spaces and ')' in comm.
     * Returns null when malformed or missing fields.
     */
    static int[] parseProcStatPgidSid(String statLine) {
        if (statLine == null || statLine.isEmpty()) return null;
        int rp = statLine.lastIndexOf(')');
        if (rp < 0 || rp + 1 >= statLine.length()) return null;
        String rest = statLine.substring(rp + 1).trim();
        if (rest.isEmpty()) return null;
        String[] parts = rest.split("\\s+");
        if (parts.length < 4) return null;
        try {
            int pgid = Integer.parseInt(parts[2]);
            int sid = Integer.parseInt(parts[3]);
            if (pgid < 0 || sid < 0 || (pgid == 0 && sid == 0)) return null;
            return new int[]{ pgid, sid };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static final class WindowMatchInput {
        final int winId;
        final String instanceId;
        final String appKey;
        final String appId;
        final int clientPid;
        final int clientPgid;
        final int clientSid;
        final boolean isX11;

        WindowMatchInput(int winId, String instanceId, String appKey, String appId,
                         int clientPid, int clientPgid, int clientSid, boolean isX11) {
            this.winId = winId;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.appId = appId != null ? appId : "";
            this.clientPid = clientPid;
            this.clientPgid = clientPgid;
            this.clientSid = clientSid;
            this.isX11 = isX11;
        }
    }

    static final class AppMatchInput {
        final int token;
        final int pid;
        final String instanceId;
        final String appKey;
        final String wmClass;
        final String execBase;
        final long startTimeMs;

        AppMatchInput(int token, int pid, String instanceId, String appKey,
                      String wmClass, String execBase, long startTimeMs) {
            this.token = token;
            this.pid = pid;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.wmClass = wmClass != null ? wmClass : "";
            this.execBase = execBase != null ? execBase : "";
            this.startTimeMs = startTimeMs;
        }
    }

    static final class TaskMatchResult {
        final int[] windowToApp;
        final boolean[] appHasWindow;

        TaskMatchResult(int[] windowToApp, boolean[] appHasWindow) {
            this.windowToApp = windowToApp;
            this.appHasWindow = appHasWindow;
        }
    }

    /**
     * Associates graphical windows with launched RunningApps for deduplication and kill-linking.
     * Pass 1 matches native Wayland windows by exact clientPid / pgid / sid == app.pid (never X11).
     * Pass 2 matches remaining windows via matchWindowScore, preferring unclaimed apps on ties so
     * multi-launch instances without a window remain visible as background processes.
     */
    static TaskMatchResult matchWindowsToApps(WindowMatchInput[] windows, AppMatchInput[] apps) {
        int wn = windows != null ? windows.length : 0;
        int an = apps != null ? apps.length : 0;
        int[] winToApp = new int[wn];
        Arrays.fill(winToApp, -1);
        boolean[] appHasWin = new boolean[an];
        if (wn == 0 || an == 0) return new TaskMatchResult(winToApp, appHasWin);

        boolean[] appMatchedByPid = new boolean[an];
        for (int wi = 0; wi < wn; wi++) {
            WindowMatchInput w = windows[wi];
            if (w == null || w.isX11) continue;
            int bestAi = -1;
            int bestRank = 0;
            for (int ai = 0; ai < an; ai++) {
                AppMatchInput a = apps[ai];
                if (a == null || a.pid <= 0) continue;
                if (!w.instanceId.isEmpty() && !a.instanceId.isEmpty() && !w.instanceId.equals(a.instanceId)) continue;
                int rank = 0;
                if (w.clientPid == a.pid) rank = 3;
                else if (w.clientPgid == a.pid) rank = 2;
                else if (w.clientSid == a.pid) rank = 1;
                if (rank > bestRank) {
                    bestRank = rank;
                    bestAi = ai;
                }
            }
            if (bestAi >= 0) {
                winToApp[wi] = bestAi;
                appHasWin[bestAi] = true;
                appMatchedByPid[bestAi] = true;
            }
        }

        for (int wi = 0; wi < wn; wi++) {
            if (winToApp[wi] >= 0) continue;
            WindowMatchInput w = windows[wi];
            if (w == null) continue;
            int bestAi = -1;
            int bestScore = 0;
            boolean bestUnclaimed = false;
            long bestStart = Long.MAX_VALUE;
            for (int ai = 0; ai < an; ai++) {
                AppMatchInput a = apps[ai];
                if (a == null) continue;
                if (!w.isX11 && w.clientPid > 0 && appMatchedByPid[ai]) continue;
                int sc = matchWindowScore(w.instanceId, w.appKey, w.appId,
                    a.instanceId, a.appKey, a.wmClass, a.execBase);
                if (sc <= 0) continue;
                boolean unclaimed = !appHasWin[ai];
                boolean better = sc > bestScore
                    || (sc == bestScore && unclaimed && !bestUnclaimed)
                    || (sc == bestScore && unclaimed == bestUnclaimed && a.startTimeMs < bestStart);
                if (better) {
                    bestAi = ai;
                    bestScore = sc;
                    bestUnclaimed = unclaimed;
                    bestStart = a.startTimeMs;
                }
            }
            if (bestAi >= 0) {
                winToApp[wi] = bestAi;
                appHasWin[bestAi] = true;
            }
        }
        return new TaskMatchResult(winToApp, appHasWin);
    }

    /** Guardrail preventing direct kill of X11 proxy (xwayland-satellite), host self, or terminal/daemon PIDs. */
    static boolean canForceKillWindowPid(boolean isX11, int pid, int selfPid, int[] protectedPids) {
        if (isX11 || pid <= 1 || pid == selfPid) return false;
        if (protectedPids != null) {
            for (int p : protectedPids) {
                if (p > 0 && p == pid) return false;
            }
        }
        return true;
    }

    /** Force-kill is allowed via linked RunningApp group kill (safe for X11 too) or guarded direct PID kill. */
    static boolean canForceKillWindow(boolean isX11, int clientPid, int linkedAppToken,
                                      int selfPid, int[] protectedPids) {
        return linkedAppToken > 0 || canForceKillWindowPid(isX11, clientPid, selfPid, protectedPids);
    }

    static int countActiveItems(int windowCount, int terminalCount, int backgroundAppCount) {
        return Math.max(0, windowCount) + Math.max(0, terminalCount) + Math.max(0, backgroundAppCount);
    }

    static String formatBannerRunningLabel(int runningInstances, int totalActiveItems) {
        if (totalActiveItems > 0) return I18n.p(S.common_running_item_one, S.common_running_item_other, totalActiveItems);
        if (runningInstances > 0) return I18n.p(S.common_instance_one, S.common_instance_other, runningInstances);
        return "";
    }

    static String formatInstanceChipLabel(int activeItems, boolean showZeroCount) {
        if (activeItems > 0) return I18n.p(S.common_running_item_one, S.common_running_item_other, activeItems);
        return showZeroCount ? I18n.p(S.common_running_item_one, S.common_running_item_other, 0) : I18n.t(S.common_ready);
    }

    static String formatConnectionStatusSubtitle(int runningInstances, int windowCount,
                                                 int terminalCount, int backgroundAppCount) {
        if (runningInstances <= 0) return I18n.t(S.desktop_status_idle);
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t(S.common_running)).append(" · ")
            .append(I18n.p(S.common_instance_one, S.common_instance_other, runningInstances));
        int w = Math.max(0, windowCount);
        int t = Math.max(0, terminalCount);
        int b = Math.max(0, backgroundAppCount);
        if (w == 0 && t == 0 && b == 0) {
            sb.append(" · ").append(I18n.p(S.common_running_item_one, S.common_running_item_other, 0));
        } else {
            if (w > 0) sb.append(" · ").append(I18n.p(S.common_window_one, S.common_window_other, w));
            if (t > 0) sb.append(" · ").append(I18n.p(S.common_terminal_one, S.common_terminal_other, t));
            if (b > 0) sb.append(" · ").append(I18n.p(S.common_bg_proc_one, S.common_bg_proc_other, b));
        }
        return sb.toString();
    }

    static final float MIN_VALID_REFRESH_HZ = 24f;
    static final float MAX_VALID_REFRESH_HZ = 480f;
    static final float MAX_PREFERRED_REFRESH_HZ = 240.5f;
    static final float DEFAULT_REFRESH_HZ = 60f;

    static final class DisplayModeSpec {
        final int modeId;
        final int physW;
        final int physH;
        final float refreshHz;

        DisplayModeSpec(int modeId, int physW, int physH, float refreshHz) {
            this.modeId = modeId;
            this.physW = physW;
            this.physH = physH;
            this.refreshHz = refreshHz;
        }
    }

    static final class DisplayRefreshChoice {
        final int modeId;
        final float refreshHz;

        DisplayRefreshChoice(int modeId, float refreshHz) {
            this.modeId = modeId;
            this.refreshHz = refreshHz;
        }

        int refreshMhz() {
            return Math.round(refreshHz * 1000f);
        }
    }

    private static boolean isValidRefreshHz(float hz) {
        return Float.isFinite(hz) && hz >= MIN_VALID_REFRESH_HZ && hz <= MAX_VALID_REFRESH_HZ;
    }

    /**
     * Selects the highest-refresh display mode matching {@code current}'s physical resolution
     * (capped at {@value #MAX_PREFERRED_REFRESH_HZ} Hz), seeding from {@code current.refreshHz}
     * rather than {@code Display.getRefreshRate()} so LTPO displays do not lock onto a 60 Hz mode.
     */
    static DisplayRefreshChoice selectPreferredDisplayMode(DisplayModeSpec current,
                                                           DisplayModeSpec[] supported,
                                                           float fallbackRefreshHz) {
        float fallback = isValidRefreshHz(fallbackRefreshHz) ? fallbackRefreshHz : DEFAULT_REFRESH_HZ;
        if (current == null) {
            return new DisplayRefreshChoice(0, fallback);
        }
        int bestModeId = Math.max(0, current.modeId);
        float bestHz = isValidRefreshHz(current.refreshHz) ? current.refreshHz : fallback;
        if (supported != null) {
            for (DisplayModeSpec m : supported) {
                if (m == null || m.modeId <= 0) continue;
                if (m.physW != current.physW || m.physH != current.physH) continue;
                if (!isValidRefreshHz(m.refreshHz) || m.refreshHz > MAX_PREFERRED_REFRESH_HZ) continue;
                if (m.refreshHz > bestHz + 0.5f) {
                    bestHz = m.refreshHz;
                    bestModeId = m.modeId;
                }
            }
        }
        return new DisplayRefreshChoice(bestModeId, bestHz);
    }

    static final float TOUCHPAD_CAPTURE_UNITS_PER_MM = 12.0f;
    static final float TOUCHPAD_DEFAULT_WIDTH_MM = 100.0f;
    static final float TOUCHPAD_DEFAULT_HEIGHT_MM = 65.0f;

    /**
     * Normalizes captured Android SOURCE_TOUCHPAD finger deltas to 12.0 logical units/mm so
     * touchpad deltas match mouse counts regardless of physical touchpad resolution.
     */
    static float touchpadCaptureScale(float res, float range, float defaultMm) {
        if (Float.isFinite(res) && res > 0f) {
            return TOUCHPAD_CAPTURE_UNITS_PER_MM / res;
        }
        if (Float.isFinite(range) && range > 0f && Float.isFinite(defaultMm) && defaultMm > 0f) {
            float unitsPerMm = range / defaultMm;
            if (Float.isFinite(unitsPerMm) && unitsPerMm > 0f) {
                return TOUCHPAD_CAPTURE_UNITS_PER_MM / unitsPerMm;
            }
        }
        return 1.0f;
    }

    private static void pushParts(Deque<String> q, String path, boolean front) {
        String[] parts = path.split("/");
        if (front) {
            for (int i = parts.length - 1; i >= 0; i--) {
                if (!parts[i].isEmpty()) q.addFirst(parts[i]);
            }
        } else {
            for (String p : parts) {
                if (!p.isEmpty()) q.addLast(p);
            }
        }
    }

    private static String joinParts(Deque<String> parts) {
        if (parts.isEmpty()) return "/";
        StringBuilder sb = new StringBuilder();
        for (String p : parts) sb.append('/').append(p);
        return sb.toString();
    }
}
