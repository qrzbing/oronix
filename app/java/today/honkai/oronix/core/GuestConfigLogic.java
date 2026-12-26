package today.honkai.oronix.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Pure-JVM guest configuration generation, validation, shell quoting, bind management,
 * and chroot-clamped virtual path resolution (zero Android dependencies).
 */
public final class GuestConfigLogic {
    public static final String ZINK_SHIM_GUEST = "/run/user/0/libzinkkopper.so";
    public static final String VGBM_SHIM_GUEST = "/run/user/0/libvgbm.so";
    public static final String VGBM_RENDER_NODE = "/dev/dri/renderD191";
    public static final String VGBM_WRAPPER_NAME = "oronix-vgbm";
    public static final String PORTAL_USE_ANDROID_MARKER = "portal-use-android-filechooser";
    public static final String WL_DMABUF_MARKER = "wl-dmabuf";
    public static final String WL_DMABUF_NOSYNC_MARKER = "wl-dmabuf-nosync";
    public static final String WL_DMABUF_HEAP_MARKER = "wl-dmabuf-heap";
    public static final String USB_SDL_HID_MARKER = "usb-sdl-hid";
    public static final String HOST_GPU_MODE_AUTO = "auto";
    public static final String HOST_GPU_MODE_SYSTEM = "system";
    public static final String HOST_GPU_MODE_CUSTOM = "custom";
    public static final String HOST_GPU_MODE_OFF = "off";
    public static final String GUEST_GPU_MODE_DEFAULT = "default";
    public static final String GUEST_GPU_MODE_PINNED = "pinned";
    public static final String GUEST_GPU_MODE_MESA = "mesa";
    public static final String BASE_PROFILE_DESKTOP = "desktop";
    public static final String BASE_PROFILE_CLI = "cli";
    public static final String INSTANCE_ENV_PATH = "/etc/oronix/instance-env.sh";
    public static final String USER_PROFILE_REL_PATH = ".config/oronix/profile.sh";
    public static final String LVP_VK_ICD = "/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json";
    static final String EGL_MESA_VENDOR = "/run/opengl-driver/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = "/run/opengl-driver/lib/dri";
    public static final String MANAGED_SH_MARKER = "# Managed by Oronix";
    static final String ENV_GPU_BLOCK_START = "# >>> oronix-gpu >>>";
    static final String ENV_GPU_BLOCK_END = "# <<< oronix-gpu <<<";

    public static final String[] MOZ_SANDBOX_VARS = {
        "MOZ_DISABLE_CONTENT_SANDBOX",
        "MOZ_DISABLE_RDD_SANDBOX",
        "MOZ_DISABLE_GMP_SANDBOX",
        "MOZ_DISABLE_SOCKET_PROCESS_SANDBOX",
        "MOZ_DISABLE_UTILITY_SANDBOX",
        "MOZ_DISABLE_GPU_SANDBOX",
    };
    public static final String[] APP_SANDBOX_VARS = {
        "ELECTRON_DISABLE_SANDBOX",
        "QTWEBENGINE_DISABLE_SANDBOX",
        "WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS",
        "ORONIX_NO_SANDBOX",
    };

    public static final String DEFAULT_LANG = "en_US.UTF-8";
    public static final String FALLBACK_LANG = "C.UTF-8";
    public static final String DEFAULT_USERNAME = "user";

    static final int MAX_BINDS = 128;
    static final int RESERVED_SYSTEM_BINDS = 24;
    public static final int MAX_USER_BINDS = MAX_BINDS - RESERVED_SYSTEM_BINDS;

    public static final String MANAGED_MENU_MARKER = "<!-- Managed by Oronix -->";
    public static final String DEFAULT_APPLICATIONS_MENU_XML =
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

    private static final Pattern LANG_VALUE = Pattern.compile("^[A-Za-z][A-Za-z0-9._@-]{0,63}$");
    private static final Pattern TIMEZONE_ID = Pattern.compile("^[A-Za-z0-9_+.-]+(/[A-Za-z0-9_+.-]+)*$");
    private static final Pattern USERNAME = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");
    private static final Pattern ENV_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern SAFE_GPU_ENV_KEY_RE = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Pattern SAFE_GPU_ENV_VAL_RE = Pattern.compile("^[A-Za-z0-9_.,:/=+-]{1,256}$");
    private static final List<String> SAFE_GPU_ENV_PREFIXES = Collections.unmodifiableList(
        Arrays.asList(
            "TU_",
            "FD_",
            "IR3_",
            "PAN_",
            "PANVK_",
            "PANFROST_",
            "RADV_",
            "MESA_VK_",
            "MESA_SHADER_",
            "ZINK_",
            "DRI_"
        ));
    private static final Set<String> SAFE_GPU_ENV_EXACT = Collections.unmodifiableSet(
        new LinkedHashSet<>(Collections.singletonList("VK_LOADER_DEBUG")));
    private static final Set<String> DANGEROUS_ENV_KEYS = new HashSet<>(Arrays.asList(
        "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "LD_DEBUG",
        "PATH", "IFS", "SHELL", "ENV", "BASH_ENV", "PROMPT_COMMAND", "ZDOTDIR",
        "HOME", "USER",
        "NIX_CONF_DIR", "NIX_CONFIG", "NIX_USER_CONF_FILES",
        "ELECTRON_RUN_AS_NODE",
        "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
        "http_proxy", "https_proxy", "all_proxy",
        "VK_DRIVER_FILES", "VK_ICD_FILENAMES"
    ));
    private static final Set<String> RESERVED_USERS = new HashSet<>(Arrays.asList(
        "root", "bin", "daemon", "adm", "lp", "sync", "shutdown", "halt", "mail", "news",
        "uucp", "operator", "man", "postmaster", "cron", "ftp", "sshd", "at", "squid", "xfs",
        "games", "postgres", "cyrus", "vpopmail", "ntp", "smmsp", "guest", "nobody", "nogroup",
        "users", "wheel", "tty", "disk", "kmem", "floppy", "audio", "cdrom", "dialout", "video",
        "input", "kvm", "render", "shadow", "utmp", "www-data", "messagebus", "dbus"
    ));

    private GuestConfigLogic() {}

    public static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public static String normalizeHostGpuMode(String raw) {
        if (raw == null) return HOST_GPU_MODE_AUTO;
        String s = raw.trim().toLowerCase(Locale.US);
        if (HOST_GPU_MODE_SYSTEM.equals(s)) return HOST_GPU_MODE_SYSTEM;
        if (HOST_GPU_MODE_CUSTOM.equals(s)) return HOST_GPU_MODE_CUSTOM;
        if (HOST_GPU_MODE_OFF.equals(s)) return HOST_GPU_MODE_OFF;
        return HOST_GPU_MODE_AUTO;
    }

    /** Normalizes an instance managed base profile ({@code "cli"} or default {@code "desktop"}). */
    public static String normalizeBaseProfile(String raw) {
        if (raw != null && BASE_PROFILE_CLI.equals(raw.trim().toLowerCase(Locale.US))) {
            return BASE_PROFILE_CLI;
        }
        return BASE_PROFILE_DESKTOP;
    }

    /** Normalizes an explicit 3-state guest GPU mode ({@code "default"}, {@code "pinned"}, {@code "mesa"}), or {@code ""} if unset/unknown. */
    public static String normalizeExplicitGuestGpuMode(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (GUEST_GPU_MODE_DEFAULT.equals(s)) return GUEST_GPU_MODE_DEFAULT;
        if (GUEST_GPU_MODE_PINNED.equals(s)) return GUEST_GPU_MODE_PINNED;
        if (GUEST_GPU_MODE_MESA.equals(s)) return GUEST_GPU_MODE_MESA;
        return "";
    }

    /**
     * Resolves an instance's effective guest GPU mode, falling back to {@code "mesa"} for {@code cli}
     * and {@code "default"} for {@code desktop} when {@code raw} is empty/unknown.
     */
    public static String normalizeGuestGpuMode(String raw, String baseProfile) {
        String explicit = normalizeExplicitGuestGpuMode(raw);
        if (!explicit.isEmpty()) return explicit;
        return BASE_PROFILE_CLI.equals(normalizeBaseProfile(baseProfile))
            ? GUEST_GPU_MODE_MESA : GUEST_GPU_MODE_DEFAULT;
    }

    /**
     * Normalizes {@code guestGpuMode} for portable ConfigBundle export/import:
     * {@code "mesa"} -> {@code "mesa"}, {@code "default"} / {@code "pinned"} -> {@code "default"},
     * empty/unknown -> {@code ""}.
     */
    public static String normalizeBundleGuestGpuMode(String raw) {
        String explicit = normalizeExplicitGuestGpuMode(raw);
        if (GUEST_GPU_MODE_MESA.equals(explicit)) return GUEST_GPU_MODE_MESA;
        if (GUEST_GPU_MODE_DEFAULT.equals(explicit) || GUEST_GPU_MODE_PINNED.equals(explicit)) {
            return GUEST_GPU_MODE_DEFAULT;
        }
        return "";
    }

    /**
     * Migrates a legacy instance without an explicit {@code guestGpuMode}: preserves explicit mode if set,
     * marks instances with an existing per-instance driver as {@code "pinned"}, and otherwise defaults by baseProfile.
     */
    public static String resolveLegacyGuestGpuMode(String explicitMode, String baseProfile,
                                                   boolean hasPerInstanceDriver) {
        String explicit = normalizeExplicitGuestGpuMode(explicitMode);
        if (!explicit.isEmpty()) return explicit;
        if (hasPerInstanceDriver) return GUEST_GPU_MODE_PINNED;
        return normalizeGuestGpuMode("", baseProfile);
    }

    /** Validates a POSIX environment variable name ({@code [A-Za-z_][A-Za-z0-9_]*}). */
    public static boolean isValidEnvKey(String key) {
        return key != null && !key.isEmpty() && key.length() <= 128 && ENV_KEY.matcher(key).matches();
    }

    /**
     * Returns true for security-sensitive environment variable names that must never be injected
     * by external/remote compatibility rules, presets, or untrusted config imports.
     */
    public static boolean isDangerousEnvKey(String key) {
        if (key == null || key.isEmpty()) return false;
        String k = key.trim();
        return DANGEROUS_ENV_KEYS.contains(k) || k.startsWith("ORONIX_");
    }

    /**
     * Renders instance-level {@code extraEnv} text into a POSIX shell fragment ({@code /etc/oronix/instance-env.sh}).
     * Supports {@code KEY=VALUE} ({@code export KEY='...'}), {@code !KEY} and {@code unset KEY} ({@code unset KEY}),
     * ignoring blank lines, {@code #} comments, and invalid keys. Returns {@code ""} if no valid directives remain.
     */
    public static String renderInstanceEnvScript(String extraEnv) {
        if (extraEnv == null || extraEnv.trim().isEmpty()) return "";
        StringBuilder body = new StringBuilder();
        for (String raw : extraEnv.split("\\r?\\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            if (s.startsWith("!")) {
                String k = s.substring(1).trim();
                if (isValidEnvKey(k)) body.append("unset ").append(k).append('\n');
                continue;
            }
            if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                String k = s.substring(5).trim();
                if (isValidEnvKey(k)) body.append("unset ").append(k).append('\n');
                continue;
            }
            int eq = s.indexOf('=');
            if (eq <= 0) continue;
            String k = s.substring(0, eq).trim();
            String v = s.substring(eq + 1);
            if (!isValidEnvKey(k) || v.indexOf('\0') >= 0) continue;
            body.append("export ").append(k).append('=').append(shQuote(v)).append('\n');
        }
        if (body.length() == 0) return "";
        return MANAGED_SH_MARKER + "\n" + body;
    }

    /**
     * Filters multi-line {@code extraEnv} text from external sources (e.g. remote presets), keeping only
     * syntactically valid non-dangerous {@code KEY=VALUE}, {@code !KEY}, and {@code unset KEY} lines.
     */
    public static String filterSafeExtraEnv(String extraEnv) {
        if (extraEnv == null || extraEnv.trim().isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String raw : extraEnv.split("\\r?\\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            if (s.startsWith("!")) {
                String k = s.substring(1).trim();
                if (isValidEnvKey(k) && !isDangerousEnvKey(k)) {
                    if (out.length() > 0) out.append('\n');
                    out.append('!').append(k);
                }
                continue;
            }
            if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                String k = s.substring(5).trim();
                if (isValidEnvKey(k) && !isDangerousEnvKey(k)) {
                    if (out.length() > 0) out.append('\n');
                    out.append("!").append(k);
                }
                continue;
            }
            int eq = s.indexOf('=');
            if (eq <= 0) continue;
            String k = s.substring(0, eq).trim();
            String v = s.substring(eq + 1);
            if (!isValidEnvKey(k) || isDangerousEnvKey(k) || v.indexOf('\0') >= 0) continue;
            if (out.length() > 0) out.append('\n');
            out.append(k).append('=').append(v);
        }
        return out.toString();
    }

    /** Normalizes a guest home directory path, falling back to {@code "/root"} if invalid or root. */
    public static String normalizeHomePath(String effectiveHome) {
        String home = effectiveHome != null ? effectiveHome.trim() : "";
        if (home.isEmpty() || !home.startsWith("/")) return "/root";
        for (int i = 0; i < home.length(); i++) {
            char c = home.charAt(i);
            if (c <= 0x20 || c == 0x7f) return "/root";
        }
        home = stripTrailingSlash(home);
        return "/".equals(home) ? "/root" : home;
    }

    public static boolean isPanvkIcdSpec(String icd) {
        if (icd == null || icd.isEmpty()) return false;
        String lower = icd.toLowerCase(Locale.US);
        return lower.contains("panfrost") || lower.contains("panvk");
    }

    /**
     * Returns true when {@code icd} is non-empty and every colon-separated entry names a
     * Mesa software Vulkan ICD ({@code lvp_*} / {@code lvp.*} / {@code swrast*}).
     */
    public static boolean isSoftwareVkIcdSpec(String icd) {
        if (icd == null) return false;
        String s = icd.trim();
        if (s.isEmpty()) return false;
        boolean sawAny = false;
        for (String part : s.split(":")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            sawAny = true;
            int sl = t.lastIndexOf('/');
            String base = (sl >= 0 ? t.substring(sl + 1) : t).toLowerCase(Locale.US);
            if (!base.startsWith("lvp_") && !base.startsWith("lvp.") && !base.startsWith("swrast")) {
                return false;
            }
        }
        return sawAny;
    }

    /**
     * POSIX shell snippet setting {@code _oronix_hw_vk=1} iff {@code VK_DRIVER_FILES} /
     * {@code VK_ICD_FILENAMES} contains at least one non-software (non-Lavapipe / non-swrast)
     * Vulkan ICD entry.
     */
    public static String buildHwVkIcdCheckSnippet() {
        return "_oronix_vk=\"${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}\"\n"
            + "_oronix_hw_vk=0\n"
            + "_oronix_vk_rem=\"$_oronix_vk\"\n"
            + "while [ -n \"$_oronix_vk_rem\" ]; do\n"
            + "  case \"$_oronix_vk_rem\" in\n"
            + "    *:*) _oronix_vk_seg=\"${_oronix_vk_rem%%:*}\"; _oronix_vk_rem=\"${_oronix_vk_rem#*:}\" ;;\n"
            + "    *) _oronix_vk_seg=\"$_oronix_vk_rem\"; _oronix_vk_rem=\"\" ;;\n"
            + "  esac\n"
            + "  case \"$_oronix_vk_seg\" in\n"
            + "    \"\"|*/[Ll][Vv][Pp]_*|[Ll][Vv][Pp]_*|*/[Ll][Vv][Pp].*|[Ll][Vv][Pp].*|*/[Ss][Ww][Rr][Aa][Ss][Tt]*|[Ss][Ww][Rr][Aa][Ss][Tt]*) ;;\n"
            + "    *) _oronix_hw_vk=1; break ;;\n"
            + "  esac\n"
            + "done\n"
            + "unset _oronix_vk _oronix_vk_rem _oronix_vk_seg\n";
    }

    /** Closed safe GPU quirk environment variable key allowlist (mirrors {@code GpuCatalogLogic}). */
    public static boolean isSafeGpuEnvKey(String key) {
        if (key == null || !SAFE_GPU_ENV_KEY_RE.matcher(key).matches()) return false;
        if (SAFE_GPU_ENV_EXACT.contains(key)) return true;
        for (String prefix : SAFE_GPU_ENV_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Closed safe GPU quirk environment variable value validation (zero shell metacharacters). */
    public static boolean isSafeGpuEnvValue(String value) {
        return value != null && SAFE_GPU_ENV_VAL_RE.matcher(value).matches();
    }

    /** Filters an environment map through the closed safe GPU quirk env-var allowlist. */
    public static Map<String, String> filterSafeGpuEnv(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (isSafeGpuEnvKey(k) && isSafeGpuEnvValue(v)) {
                out.put(k, v);
            }
        }
        return out.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(out);
    }

    public static String buildGpuProfile(String icd, boolean zink, boolean hasEglVendor, boolean hasDriDir) {
        return buildGpuProfile(icd, zink, hasEglVendor, hasDriDir, false, null);
    }

    public static String buildGpuProfile(String icd, boolean zink, boolean hasEglVendor, boolean hasDriDir,
                                         boolean customIcd) {
        return buildGpuProfile(icd, zink, hasEglVendor, hasDriDir, customIcd, null);
    }

    public static String buildGpuProfile(String icd, boolean zink, boolean hasEglVendor, boolean hasDriDir,
                                         boolean customIcd, Map<String, String> extraSafeGpuEnv) {
        String clean = icd != null ? icd.trim() : "";
        if (clean.isEmpty()) return "";
        String quoted = shQuote(clean);
        if (!customIcd && isSoftwareVkIcdSpec(clean)) {
            /* Managed software Lavapipe ICD: bypass DRM-only Mesa ICDs (e.g. powervr_mesa) even
             * without wl-dmabuf, keep OpenGL on native llvmpipe (never Zink / libzinkkopper.so),
             * and strip any inherited libvgbm.so. */
            StringBuilder sb = new StringBuilder();
            sb.append("if [ -r ").append(quoted).append(" ]; then\n")
                .append("  export VK_DRIVER_FILES=").append(quoted).append('\n')
                .append("  export VK_ICD_FILENAMES=").append(quoted).append('\n')
                .append("else\n")
                .append("  unset VK_DRIVER_FILES VK_ICD_FILENAMES\n")
                .append("fi\n")
                .append("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n");
            appendVgbmPreloadStrip(sb);
            return sb.toString();
        }
        boolean isPanvk = isPanvkIcdSpec(clean);
        Map<String, String> safeEnv = filterSafeGpuEnv(extraSafeGpuEnv);
        boolean emitLegacyPanvkDri3 = isPanvk && !safeEnv.containsKey("PANVK_KBASE_DRI3");
        StringBuilder sb = new StringBuilder();
        if (customIcd) {
            /* Explicit user custom VK_DRIVER_FILES stays exported even without wl-dmabuf
             * (e.g. headless Vulkan compute or custom ICD testing). */
            sb.append("export VK_DRIVER_FILES=").append(quoted).append('\n');
            sb.append("export VK_ICD_FILENAMES=").append(quoted).append('\n');
            for (Map.Entry<String, String> e : safeEnv.entrySet()) {
                sb.append("export ").append(e.getKey()).append('=').append(shQuote(e.getValue())).append('\n');
            }
        }
        if (!customIcd || emitLegacyPanvkDri3 || zink) {
            sb.append("if [ -e /run/user/0/").append(WL_DMABUF_MARKER).append(" ]; then\n");
            if (!customIcd) {
                sb.append("  export VK_DRIVER_FILES=").append(quoted).append('\n');
                sb.append("  export VK_ICD_FILENAMES=").append(quoted).append('\n');
            }
            if (emitLegacyPanvkDri3) {
                sb.append("  export PANVK_KBASE_DRI3=\"${PANVK_KBASE_DRI3:-1}\"\n");
            }
            if (!customIcd) {
                for (Map.Entry<String, String> e : safeEnv.entrySet()) {
                    sb.append("  export ").append(e.getKey()).append('=').append(shQuote(e.getValue())).append('\n');
                }
            }
            if (zink) {
                if (hasEglVendor) {
                    sb.append("  export __EGL_VENDOR_LIBRARY_FILENAMES=\"${__EGL_VENDOR_LIBRARY_FILENAMES:-")
                        .append(EGL_MESA_VENDOR).append("}\"\n");
                }
                if (hasDriDir) {
                    sb.append("  export LIBGL_DRIVERS_PATH=\"${LIBGL_DRIVERS_PATH:-")
                        .append(DRI_DRIVERS_DIR).append("}\"\n");
                }
                sb.append("  export MESA_LOADER_DRIVER_OVERRIDE=zink\n");
                sb.append("  export GALLIUM_DRIVER=zink\n");
            }
            sb.append("else\n");
            if (!customIcd) {
                sb.append("  unset VK_DRIVER_FILES VK_ICD_FILENAMES\n");
            }
            if (emitLegacyPanvkDri3) {
                sb.append("  unset PANVK_KBASE_DRI3\n");
            }
            if (!customIcd && !safeEnv.isEmpty()) {
                sb.append("  unset");
                for (String k : safeEnv.keySet()) {
                    sb.append(' ').append(k);
                }
                sb.append('\n');
            }
            if (zink) {
                sb.append("  unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n");
            }
            sb.append("fi\n");
        }
        appendVgbmPreloadStrip(sb);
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

    private static void appendVgbmPreloadStrip(StringBuilder sb) {
        /* Layer 1 defense: strip libvgbm.so if inherited from a parent Electron/VS Code process into
         * an integrated login shell (never add libvgbm.so globally here), tokenizing on both ':' and
         * space while preserving glob state, IFS, and all other entries. */
        sb.append("case \":${LD_PRELOAD:-}:\" in\n")
            .append("  *:").append(VGBM_SHIM_GUEST).append(":*|*\" ").append(VGBM_SHIM_GUEST)
            .append(":\"*|*\":").append(VGBM_SHIM_GUEST).append(" \"*|*\" ").append(VGBM_SHIM_GUEST).append(" \"*)\n")
            .append("    case \"$-\" in *f*) _oronix_noglob=1 ;; *) _oronix_noglob=0; set -f ;; esac\n")
            .append("    if [ \"${IFS+x}\" = x ]; then _oronix_has_ifs=1; _oronix_ifs=\"$IFS\"; else _oronix_has_ifs=0; fi\n")
            .append("    _oronix_lp=\"\"\n")
            .append("    IFS=': '\n")
            .append("    for _oronix_e in $LD_PRELOAD; do\n")
            .append("      if [ -n \"$_oronix_e\" ] && [ \"$_oronix_e\" != \"").append(VGBM_SHIM_GUEST).append("\" ]; then\n")
            .append("        _oronix_lp=\"${_oronix_lp:+$_oronix_lp:}$_oronix_e\"\n")
            .append("      fi\n")
            .append("    done\n")
            .append("    if [ \"$_oronix_has_ifs\" -eq 1 ]; then IFS=\"$_oronix_ifs\"; else unset IFS; fi\n")
            .append("    if [ \"$_oronix_noglob\" -eq 0 ]; then set +f; fi\n")
            .append("    if [ -n \"$_oronix_lp\" ]; then export LD_PRELOAD=\"$_oronix_lp\"; else unset LD_PRELOAD; fi\n")
            .append("    unset _oronix_lp _oronix_e _oronix_ifs _oronix_has_ifs _oronix_noglob\n")
            .append("    ;;\n")
            .append("esac\n");
    }

    /** Generates the opt-in {@code /run/user/0/bin/oronix-vgbm} CLI wrapper for Chromium/Electron apps. */
    public static String buildVgbmWrapperScript() {
        return "#!/bin/sh\n"
            + MANAGED_SH_MARKER + "\n"
            + "if [ \"$#\" -eq 0 ]; then\n"
            + "  echo \"Usage: oronix-vgbm <chromium|code|obsidian|...> [args...]\" >&2\n"
            + "  exit 2\n"
            + "fi\n"
            + "cmd=\"$1\"\n"
            + "shift\n"
            + "_skip=0 _ozone=0 _gl=0 _angle=0 _prev=\"\"\n"
            + "for _a in \"$@\"; do\n"
            + "  case \"$_prev\" in\n"
            + "    --ozone-platform) _ozone=1; [ \"$_a\" = x11 ] && _skip=1; _prev=\"\"; continue ;;\n"
            + "    --use-gl) _gl=1; [ \"$_a\" != angle ] && _skip=1; _prev=\"\"; continue ;;\n"
            + "    --use-angle) _angle=1; [ \"$_a\" != vulkan ] && _skip=1; _prev=\"\"; continue ;;\n"
            + "  esac\n"
            + "  case \"$_a\" in\n"
            + "    --) break ;;\n"
            + "    --disable-gpu|--render-node-override|--render-node-override=*|--ozone-platform=x11) _skip=1 ;;\n"
            + "    --ozone-platform) _ozone=1; _prev=\"$_a\" ;;\n"
            + "    --ozone-platform=*) _ozone=1 ;;\n"
            + "    --use-gl) _gl=1; _prev=\"$_a\" ;;\n"
            + "    --use-gl=angle) _gl=1 ;;\n"
            + "    --use-gl=*) _gl=1; _skip=1 ;;\n"
            + "    --use-angle) _angle=1; _prev=\"$_a\" ;;\n"
            + "    --use-angle=vulkan) _angle=1 ;;\n"
            + "    --use-angle=*) _angle=1; _skip=1 ;;\n"
            + "  esac\n"
            + "done\n"
            + "[ -n \"$_prev\" ] && _skip=1\n"
            + buildHwVkIcdCheckSnippet()
            + "if [ \"$_skip\" -eq 0 ] && [ \"${ORONIX_DISABLE_VGBM:-0}\" != 1 ] \\\n"
            + "  && [ \"$_oronix_hw_vk\" -eq 1 ] \\\n"
            + "  && [ ! -r /dev/dri/renderD128 ] \\\n"
            + "  && [ -e /run/user/0/" + WL_DMABUF_MARKER + " ] && [ -e /run/user/0/" + WL_DMABUF_HEAP_MARKER + " ] \\\n"
            + "  && { [ -r /dev/kgsl-3d0 ] || [ -r /dev/mali0 ]; } \\\n"
            + "  && [ -r /dev/dma_heap/system ] && [ -r " + VGBM_SHIM_GUEST + " ]; then\n"
            + "  case \":${LD_PRELOAD:-}:\" in\n"
            + "    *:" + VGBM_SHIM_GUEST + ":*) ;;\n"
            + "    *) export LD_PRELOAD=\"" + VGBM_SHIM_GUEST + "${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n"
            + "  esac\n"
            + "  set -- --render-node-override=" + VGBM_RENDER_NODE + " \"$@\"\n"
            + "  [ \"$_angle\" -eq 0 ] && set -- --use-angle=vulkan \"$@\"\n"
            + "  [ \"$_gl\" -eq 0 ] && set -- --use-gl=angle \"$@\"\n"
            + "  [ \"$_ozone\" -eq 0 ] && set -- --ozone-platform=wayland \"$@\"\n"
            + "fi\n"
            + "exec \"$cmd\" \"$@\"\n";
    }

    public static String buildSshdGpuConf(String icd, String effectiveHome) {
        String home = normalizeHomePath(effectiveHome);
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

    public static String updateManagedEnvBlock(String existingContent, String icd) {
        String normIcd = normalizeVkIcdSpec(icd);
        String cleanIcd = normIcd != null ? normIcd : "";
        String existing = existingContent != null ? existingContent : "";
        String norm = existing.indexOf('\r') >= 0
            ? existing.replace("\r\n", "\n").replace("\r", "\n") : existing;
        String[] rawLines = norm.isEmpty() ? new String[0] : norm.split("\n", -1);
        int lineCount = rawLines.length;
        if (lineCount > 0 && rawLines[lineCount - 1].isEmpty()) lineCount--;

        List<String> kept = new ArrayList<>(lineCount + 4);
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

        List<String> block = Arrays.asList(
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

    public static String buildCompatProfile(boolean disableGlycinSandbox, boolean disableAppSandbox) {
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

    public static String sanitizeLang(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("LANG=")) s = s.substring(5).trim();
        return LANG_VALUE.matcher(s).matches() ? s : "";
    }

    public static String buildLocaleProfile(String lang) {
        String clean = sanitizeLang(lang);
        return clean.isEmpty() ? "" : ("export LANG=" + shQuote(clean) + "\n");
    }

    /** Default guest locale profile: uses en_US.UTF-8 when glibcLocales is present, else falls back to C.UTF-8. */
    public static String buildDefaultLocaleProfile(String runtimeState) {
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
    public static String sanitizeTimezone(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64 || !TIMEZONE_ID.matcher(s).matches()) return "";
        for (String seg : s.split("/")) {
            if (".".equals(seg) || "..".equals(seg)) return "";
        }
        return s;
    }

    /** Formats a fixed-offset POSIX TZ fallback (e.g. UTC+8 -> {@code <+08>-8}) when tzdata is absent. */
    public static String posixTzForOffsetMs(int offsetMs) {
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

    public static String buildTimezoneProfile(String tzValue, String tzDir) {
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

    public static String sanitizeUsername(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        return USERNAME.matcher(s).matches() && !RESERVED_USERS.contains(s) ? s : "";
    }

    /**
     * Upserts a single passwd/group entry for {@code id}, replacing prior entries with the same ID
     * or same name in Android's app-UID range (after APK reinstall). Returns {@code null} on conflict.
     */
    public static String upsertIdEntry(String content, String name, int id, String newLine) {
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

    /**
     * Resolves a virtual path (and any symlinks returned by readlink) strictly inside rootfs '/'.
     * Returns normalized virtual path starting with '/', or null on symlink loop.
     */
    public static String resolveVirtualPath(String vpath, Function<String, String> readlink) {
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

    private static String bindGuestPath(String spec) {
        if (spec == null) return null;
        int c = spec.indexOf(':');
        if (c <= 0 || c >= spec.length() - 1) return null;
        String rest = spec.substring(c + 1).trim();
        if (rest.endsWith(":ro") || rest.endsWith(":rw")) {
            rest = rest.substring(0, rest.length() - 3).trim();
        }
        String guest = stripTrailingSlash(rest);
        return guest.startsWith("/") && !"/".equals(guest) ? guest : null;
    }

    /** Places system binds first so user binds cannot crowd them out, deduplicating system guest paths. */
    public static String[] mergeBinds(List<String> systemBinds, String[] userBinds) {
        List<String> out = new ArrayList<>();
        Set<String> reservedGuests = new HashSet<>();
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
    public static boolean usesExternalStorageBind(String[] binds, String extRoot) {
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

    public static class BindEntry {
        public final String host;
        public final String guest;

        public BindEntry(String host, String guest) {
            this.host = host;
            this.guest = guest;
        }
    }

    public static List<BindEntry> parseBindEntries(String raw) {
        List<BindEntry> out = new ArrayList<>();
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

    public static String formatBindEntries(List<? extends BindEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (BindEntry e : entries) {
            if (e == null || e.host == null || e.guest == null) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.host).append(':').append(e.guest);
        }
        return sb.toString();
    }

    public static class BindValidationError {
        public final boolean hostField;
        public final String message;

        public BindValidationError(boolean hostField, String message) {
            this.hostField = hostField;
            this.message = message;
        }
    }

    public static BindValidationError validateBindPairDetailed(String hostRaw, String guestRaw) {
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

    public static boolean containsBind(List<? extends BindEntry> entries, String host, String guest) {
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
    public static String normalizeProxySpec(String raw) {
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
    public static String normalizeVkIcdSpec(String raw) {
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

    /**
     * Returns true when a managed config file should be written: either missing ({@code existing == null})
     * or previously written by Oronix (contains {@code marker}) with different content.
     */
    public static boolean shouldWriteManagedFile(String existing, String desired, String marker) {
        if (desired == null) return false;
        if (existing == null) return true;
        return marker != null && !marker.isEmpty() && existing.contains(marker) && !desired.equals(existing);
    }

    /**
     * Generates /etc/profile.d/oronix-portal.sh: puts /run/user/0/bin on PATH whenever xdg-open or
     * oronix-vgbm is present, exposes BROWSER=xdg-open when xdg-open exists, and enables GTK3
     * ({@code GTK_USE_PORTAL=1}) and GTK 4.18+ ({@code GDK_DEBUG=...portals}) portal file dialogs
     * only when xdg-open and the positive opt-in marker are present.
     */
    public static String buildPortalProfile() {
        return "if [ -x /run/user/0/bin/xdg-open ] || [ -x /run/user/0/bin/" + VGBM_WRAPPER_NAME + " ]; then\n"
            + "  case \":${PATH:-}:\" in\n"
            + "    *:/run/user/0/bin:*) ;;\n"
            + "    *) export PATH=\"/run/user/0/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
            + "  esac\n"
            + "fi\n"
            + "if [ -x /run/user/0/bin/xdg-open ]; then\n"
            + "  export BROWSER=\"${BROWSER:-/run/user/0/bin/xdg-open}\"\n"
            + "  if [ -e /run/user/0/" + PORTAL_USE_ANDROID_MARKER + " ]; then\n"
            + "    export GTK_USE_PORTAL=\"${GTK_USE_PORTAL:-1}\"\n"
            + "    case \",${GDK_DEBUG:-},\" in\n"
            + "      *,portals,*|*,no-portals,*|*:portals,*|*,portals:*|*:portals:*|*:no-portals,*|*,no-portals:*|*:no-portals:*) ;;\n"
            + "      *) export GDK_DEBUG=\"${GDK_DEBUG:+${GDK_DEBUG},}portals\" ;;\n"
            + "    esac\n"
            + "  fi\n"
            + "fi\n";
    }

    /** Appends Oronix Nix and /etc/xdg entries to XDG_CONFIG_DIRS without clobbering or duplicating existing paths. */
    public static String buildXdgConfigDirsProfile(String runtimeState) {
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
     * Generates an idempotent, {@code set -eu}-safe POSIX sh snippet that initializes
     * {@code ${XDG_CONFIG_HOME:-$HOME/.config}/user-dirs.dirs} and standard XDG user folders
     * when missing (fallback for pre-v0.5.7 instances whose managed {@code config/profile.d}
     * predates {@code user-dirs.dirs} initialization).
     */
    public static String buildFallbackUserDirsProfile() {
        return "if [ -n \"${HOME:-}\" ] && [ -d \"$HOME\" ] && [ -w \"$HOME\" ]; then\n"
            + "  _oronix_ucfg=\"${XDG_CONFIG_HOME:-$HOME/.config}\"\n"
            + "  if [ ! -e \"$_oronix_ucfg/user-dirs.dirs\" ]; then\n"
            + "    mkdir -p \"$_oronix_ucfg\" \"$HOME/Desktop\" \"$HOME/Downloads\" \"$HOME/Templates\" \"$HOME/Public\" \"$HOME/Documents\" \"$HOME/Music\" \"$HOME/Pictures\" \"$HOME/Videos\" 2>/dev/null || true\n"
            + "    if [ -d \"$_oronix_ucfg\" ] && [ -w \"$_oronix_ucfg\" ]; then\n"
            + "      printf '%s\\n' \\\n"
            + "        'XDG_DESKTOP_DIR=\"$HOME/Desktop\"' \\\n"
            + "        'XDG_DOWNLOAD_DIR=\"$HOME/Downloads\"' \\\n"
            + "        'XDG_TEMPLATES_DIR=\"$HOME/Templates\"' \\\n"
            + "        'XDG_PUBLICSHARE_DIR=\"$HOME/Public\"' \\\n"
            + "        'XDG_DOCUMENTS_DIR=\"$HOME/Documents\"' \\\n"
            + "        'XDG_MUSIC_DIR=\"$HOME/Music\"' \\\n"
            + "        'XDG_PICTURES_DIR=\"$HOME/Pictures\"' \\\n"
            + "        'XDG_VIDEOS_DIR=\"$HOME/Videos\"' \\\n"
            + "        > \"$_oronix_ucfg/user-dirs.dirs\" 2>/dev/null || true\n"
            + "    fi\n"
            + "  fi\n"
            + "  unset _oronix_ucfg\n"
            + "fi\n";
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) return "";
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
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
