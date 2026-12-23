package today.honkai.oronix;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Pure Java Nix mirror presets, config builders, and URL/path helpers (no Android deps). */
final class MirrorLogic {
    static final String ID_NJU = "nju";
    static final String ID_CERNET = "cernet";
    static final String ID_TUNA = "tuna";
    static final String ID_BFSU = "bfsu";
    static final String ID_USTC = "ustc";
    static final String ID_OFFICIAL = "official";
    static final String MIRROR_MANUAL = "manual";

    static final String OFFICIAL_NIX = "https://cache.nixos.org";
    static final String OFFICIAL_NIX_CHANNELS = "https://channels.nixos.org";
    static final String OFFICIAL_NIX_KEY = "cache.nixos.org-1:6NCHdD59X431o0gWypbMrAURkbJ16ZPMQFGspcDShjY=";
    static final String OFFICIAL_ALPINE = "https://dl-cdn.alpinelinux.org/alpine";
    static final String DEFAULT_SOURCE_ID = "nixos-unstable";
    static final int PRIO_MIRROR = 10;
    static final int PRIO_OFFICIAL = 40;

    static final String NIX_CONF_PATH = "/etc/nix/nix.conf";
    static final String NIX_LOCAL_CONF_PATH = "/etc/nix/nix.local.conf";
    static final String FLAKE_DIR_PATH = "/etc/oronix/flake";
    static final String FLAKE_NIX_PATH = FLAKE_DIR_PATH + "/flake.nix";
    static final String DBUS_SESSION_CONF_PATH = "/etc/dbus-1/session.conf";
    static final String NIX_PROFILES_ROOT = "/nix/var/nix/profiles/oronix";
    static final String NIX_GCROOTS_ROOT = "/nix/var/nix/gcroots/oronix";
    static final String LEGACY_NIX_PROFILE = "/nix/var/nix/profiles/per-user/root/profile";
    /* Identify as a non-browser downloader so mirrors do not serve HTML browser-verification pages. */
    static final String DEFAULT_USER_AGENT = "Oronix/0.4.2";
    static final String ACCEPT_ANY = "*/*";
    static final String GUEST_OS_RELEASE =
        "NAME=\"Oronix Linux\"\n"
        + "ID=oronix\n"
        + "PRETTY_NAME=\"Oronix Linux\"\n"
        + "HOME_URL=\"https://github.com/qrzbing/oronix\"\n"
        + "BUG_REPORT_URL=\"https://github.com/qrzbing/oronix/issues\"\n";

    static final class ConfigFileSpec {
        final String label;
        final String path;

        ConfigFileSpec(String label, String path) {
            this.label = label;
            this.path = path;
        }
    }

    static final class MirrorSpec {
        final String id;
        final String name;
        final String baseUrl;
        final String alpine;
        final String nix;
        final boolean builtin;

        MirrorSpec(String id, String name, String baseUrl, boolean builtin) {
            this(id, name, baseUrl, "", "", builtin);
        }

        MirrorSpec(String id, String name, String baseUrl, String alpine, String nix, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : this.id;
            this.baseUrl = normalizeUrl(baseUrl);
            this.alpine = normalizeUrl(alpine);
            this.nix = normalizeUrl(nix);
            this.builtin = builtin;
        }

        boolean hasAnyUrl() {
            return ID_OFFICIAL.equals(id) || !baseUrl.isEmpty() || !alpine.isEmpty() || !nix.isEmpty();
        }
    }

    static final List<MirrorSpec> BUILTIN = Collections.unmodifiableList(Arrays.asList(
        new MirrorSpec(ID_NJU, "Nanjing University (NJU)", "https://mirrors.nju.edu.cn", true),
        new MirrorSpec(ID_CERNET, "CERNET", "https://mirrors.cernet.edu.cn", true),
        new MirrorSpec(ID_TUNA, "Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn", true),
        new MirrorSpec(ID_BFSU, "BFSU", "https://mirrors.bfsu.edu.cn", true),
        new MirrorSpec(ID_USTC, "USTC", "https://mirrors.ustc.edu.cn", true),
        new MirrorSpec(ID_OFFICIAL, "Official Upstream", "", true)
    ));

    static String displayName(MirrorSpec m) {
        if (m == null) return "";
        if (m.builtin) {
            if (ID_NJU.equals(m.id)) return I18n.t(S.mirror_name_nju);
            if (ID_CERNET.equals(m.id)) return I18n.t(S.mirror_name_cernet);
            if (ID_TUNA.equals(m.id)) return I18n.t(S.mirror_name_tuna);
            if (ID_BFSU.equals(m.id)) return I18n.t(S.mirror_name_bfsu);
            if (ID_USTC.equals(m.id)) return I18n.t(S.mirror_name_ustc);
            if (ID_OFFICIAL.equals(m.id)) return I18n.t(S.mirror_name_official);
        }
        return m.name;
    }

    static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\'') return "";
        }
        int schemeEnd = s.indexOf("://") + 3;
        while (s.length() > schemeEnd && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.length() > schemeEnd ? s : "";
    }

    static MirrorSpec find(List<MirrorSpec> custom, String id) {
        if (id != null && !id.isEmpty()) {
            for (MirrorSpec m : BUILTIN) {
                if (m.id.equals(id)) return m;
            }
            if (custom != null) {
                for (MirrorSpec m : custom) {
                    if (m.id.equals(id)) return m;
                }
            }
        }
        for (MirrorSpec m : BUILTIN) {
            if (ID_TUNA.equals(m.id)) return m;
        }
        return BUILTIN.get(0);
    }

    static boolean isBuiltinId(String id) {
        if (id == null) return false;
        for (MirrorSpec m : BUILTIN) if (m.id.equals(id)) return true;
        return false;
    }

    static String alpineBase(MirrorSpec m) {
        if (m != null && !m.alpine.isEmpty()) return m.alpine;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/alpine";
        return OFFICIAL_ALPINE;
    }

    static String withPriority(String url, int priority) {
        if (url == null || url.isEmpty() || url.contains("priority=")) return url != null ? url : "";
        return url + (url.indexOf('?') >= 0 ? "&priority=" : "?priority=") + priority;
    }

    /** Returns the mirror's own priority-tagged substituter, or "" when using only cache.nixos.org. */
    static String nixPrimarySubstituter(MirrorSpec m) {
        String primary = "";
        if (m != null && !m.nix.isEmpty()) primary = m.nix;
        else if (m != null && !m.baseUrl.isEmpty()) primary = m.baseUrl + "/nix-channels/store";
        if (primary.isEmpty() || primary.equals(OFFICIAL_NIX) || primary.startsWith(OFFICIAL_NIX + "?")) {
            return "";
        }
        /* Mirrors report Priority: 40 like cache.nixos.org; ?priority=10 keeps Nix on the chosen mirror first. */
        return withPriority(primary, PRIO_MIRROR);
    }

    static String nixSubstituters(MirrorSpec m) {
        String primary = nixPrimarySubstituter(m);
        String off = withPriority(OFFICIAL_NIX, PRIO_OFFICIAL);
        if (primary.isEmpty()) {
            if (m != null && m.nix.startsWith(OFFICIAL_NIX + "?")) return withPriority(m.nix, PRIO_OFFICIAL);
            return off;
        }
        return primary + " " + off;
    }

    static String nixChannelUrl(MirrorSpec m, String channel) {
        String ch = (channel != null && !channel.trim().isEmpty()) ? channel.trim() : DEFAULT_SOURCE_ID;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/nix-channels/" + ch;
        if (m != null && !m.nix.isEmpty()) {
            int q = m.nix.indexOf('?');
            String bare = q >= 0 ? m.nix.substring(0, q) : m.nix;
            if (bare.endsWith("/store")) return bare.substring(0, bare.length() - 6) + "/" + ch;
        }
        return OFFICIAL_NIX_CHANNELS + "/" + ch;
    }

    static String nixSystemForAbi(String abi) {
        if ("arm64-v8a".equals(abi)) return "aarch64-linux";
        if ("x86_64".equals(abi)) return "x86_64-linux";
        return null;
    }

    static String muslLoaderForAbi(String abi) {
        if ("arm64-v8a".equals(abi)) return "/lib/ld-musl-aarch64.so.1";
        if ("x86_64".equals(abi)) return "/lib/ld-musl-x86_64.so.1";
        return null;
    }

    /**
     * Decides the desired symlink action for a Stage-0/Stage-1 bridged tool (e.g. /usr/bin/ldd, /bin/sh).
     * Returns the new symlink target to write, "" to remove a dangling runtime symlink with no fallback,
     * or null when no change should be made.
     */
    static String chooseRuntimeToolLink(boolean hasRuntimeTool, String runtimeTarget, String runtimePrefix,
                                        boolean linkExists, String currentTarget, boolean currentBroken,
                                        boolean hasFallback, String fallbackTarget) {
        if (hasRuntimeTool) {
            if (runtimeTarget == null || runtimeTarget.isEmpty()) return null;
            return runtimeTarget.equals(currentTarget) ? null : runtimeTarget;
        }
        boolean pointsToRuntime = currentTarget != null && runtimePrefix != null && !runtimePrefix.isEmpty()
            && currentTarget.startsWith(runtimePrefix);
        boolean needFallback = !linkExists || pointsToRuntime || (currentTarget != null && currentBroken);
        if (!needFallback) return null;
        if (hasFallback && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            return fallbackTarget.equals(currentTarget) ? null : fallbackTarget;
        }
        return pointsToRuntime ? "" : null;
    }

    static final String EXTRA_CACHE_ID_HONKAI = "honkai";
    static final ExtraCacheSpec BUILTIN_HONKAI_CACHE = new ExtraCacheSpec(
        EXTRA_CACHE_ID_HONKAI, "Honkai Cachix",
        "https://honkai.cachix.org",
        "honkai.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=",
        0, true, true);
    static final List<ExtraCacheSpec> BUILTIN_EXTRA_CACHES = Collections.unmodifiableList(
        Collections.singletonList(BUILTIN_HONKAI_CACHE));

    static final class ExtraCacheSpec {
        final String id;
        final String name;
        final String url;
        final String publicKey;
        final int priority;
        final boolean enabled;
        final boolean builtin;

        ExtraCacheSpec(String id, String name, String url, String publicKey, int priority, boolean enabled) {
            this(id, name, url, publicKey, priority, enabled, false);
        }

        ExtraCacheSpec(String id, String name, String url, String publicKey, int priority, boolean enabled, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : "";
            this.url = normalizeUrl(url);
            this.publicKey = publicKey != null ? publicKey.trim() : "";
            this.priority = priority > 0 && priority <= 1000 ? priority : 0;
            this.enabled = enabled;
            this.builtin = builtin;
        }

        String displayName() {
            if (!name.isEmpty()) return name;
            if (url.isEmpty()) return id;
            int s = url.indexOf("://");
            return s >= 0 ? url.substring(s + 3) : url;
        }

        String effectiveUrl() {
            return priority > 0 ? withPriority(url, priority) : url;
        }
    }

    static boolean isBuiltinExtraCacheId(String id) {
        if (id == null || id.isEmpty()) return false;
        for (ExtraCacheSpec b : BUILTIN_EXTRA_CACHES) if (b.id.equals(id)) return true;
        return false;
    }

    /** Merges built-in extra caches ahead of user-defined caches while preserving persisted toggle/priority overrides. */
    static List<ExtraCacheSpec> mergeExtraCaches(List<ExtraCacheSpec> stored) {
        List<ExtraCacheSpec> out = new ArrayList<>();
        List<ExtraCacheSpec> matched = new ArrayList<>();
        for (ExtraCacheSpec b : BUILTIN_EXTRA_CACHES) {
            ExtraCacheSpec ov = findExtraCacheById(stored, b.id);
            if (ov == null) ov = findExtraCacheByUrl(stored, b.url, null);
            if (ov != null) {
                matched.add(ov);
                out.add(new ExtraCacheSpec(b.id, b.name, b.url, b.publicKey, ov.priority, ov.enabled, true));
            } else {
                out.add(b);
            }
        }
        if (stored != null) {
            for (ExtraCacheSpec c : stored) {
                if (c == null || c.id.isEmpty() || c.url.isEmpty()) continue;
                boolean consumed = false;
                for (ExtraCacheSpec m : matched) {
                    if (m == c) { consumed = true; break; }
                }
                if (!consumed && !isBuiltinExtraCacheId(c.id)) {
                    out.add(new ExtraCacheSpec(c.id, c.name, c.url, c.publicKey, c.priority, c.enabled, false));
                }
            }
        }
        return out;
    }

    static ExtraCacheSpec findExtraCacheById(List<ExtraCacheSpec> list, String id) {
        if (list == null || id == null || id.isEmpty()) return null;
        for (ExtraCacheSpec c : list) {
            if (c != null && id.equals(c.id)) return c;
        }
        return null;
    }

    static ExtraCacheSpec findExtraCacheByUrl(List<ExtraCacheSpec> list, String rawUrl, String excludeId) {
        String norm = normalizeUrl(rawUrl);
        if (list == null || norm.isEmpty()) return null;
        for (ExtraCacheSpec c : list) {
            if (c != null && norm.equals(c.url) && !c.id.equals(excludeId)) return c;
        }
        return null;
    }

    static boolean isValidPublicKey(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        int colon = s.indexOf(':');
        if (colon <= 0 || colon != s.lastIndexOf(':')) return false;
        if (s.length() - colon - 1 < 16 || s.length() > 256) return false;
        for (int i = 0; i < colon; i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\'' || c == '\\') return false;
        }
        for (int i = colon + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) return false;
        }
        return true;
    }

    static String buildNixConf(MirrorSpec m) {
        return buildNixConf(m, null);
    }

    static String buildNixConf(MirrorSpec m, List<ExtraCacheSpec> extraCaches) {
        StringBuilder sb = new StringBuilder();
        sb.append("experimental-features = nix-command flakes\n")
            .append("sandbox = false\n")
            .append("filter-syscalls = false\n")
            .append("build-users-group =\n")
            .append("auto-optimise-store = false\n")
            .append("connect-timeout = 5\n")
            .append("stalled-download-timeout = 20\n")
            .append("download-attempts = 3\n")
            .append("narinfo-cache-negative-ttl = 60\n")
            .append("substituters = ").append(nixSubstituters(m)).append('\n')
            .append("trusted-public-keys = ").append(OFFICIAL_NIX_KEY).append('\n');
        if (extraCaches != null && !extraCaches.isEmpty()) {
            StringBuilder subs = new StringBuilder();
            StringBuilder keys = new StringBuilder();
            for (ExtraCacheSpec c : extraCaches) {
                if (c == null || !c.enabled || c.url.isEmpty()) continue;
                if (subs.length() > 0) subs.append(' ');
                subs.append(c.effectiveUrl());
                if (isValidPublicKey(c.publicKey)) {
                    if (keys.length() > 0) keys.append(' ');
                    keys.append(c.publicKey);
                }
            }
            if (subs.length() > 0) sb.append("extra-substituters = ").append(subs).append('\n');
            if (keys.length() > 0) sb.append("extra-trusted-public-keys = ").append(keys).append('\n');
        }
        sb.append("!include ").append(NIX_LOCAL_CONF_PATH).append('\n');
        return sb.toString();
    }

    /** Generates fallback /etc/fonts/oronix-fonts.conf matching app/assets/nix/flake.nix fonts-conf. */
    static String buildDefaultFontsConf(String runtimeState) {
        String rt = (runtimeState != null && !runtimeState.isEmpty())
            ? runtimeState : "/root/.local/state/oronix/runtime";
        return "<?xml version=\"1.0\"?>\n"
            + "<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n"
            + "<fontconfig>\n"
            + "  <dir>/usr/share/fonts/android</dir>\n"
            + "  <dir>~/.nix-profile/share/fonts</dir>\n"
            + "  <dir>~/.local/state/oronix/runtime/share/fonts</dir>\n"
            + "  <dir>/root/.nix-profile/share/fonts</dir>\n"
            + "  <dir>" + rt + "/share/fonts</dir>\n"
            + "  <dir>/usr/share/fonts</dir>\n"
            + "  <dir>/root/.local/share/fonts</dir>\n"
            + "  <dir prefix=\"xdg\">fonts</dir>\n"
            + "  <cachedir prefix=\"xdg\">fontconfig</cachedir>\n"
            + "  <cachedir>/root/.cache/fontconfig</cachedir>\n"
            + "  <include ignore_missing=\"yes\">/root/.nix-profile/etc/fonts/conf.d</include>\n"
            + "  <include ignore_missing=\"yes\">" + rt + "/etc/fonts/conf.d</include>\n"
            /* Reject Android specialty/clock/small-caps fonts so missing-font fallbacks never render ALL CAPS or clock glyphs. */
            + "  <selectfont>\n"
            + "    <rejectfont>\n"
            + "      <glob>/usr/share/fonts/android/CarroisGothicSC*</glob>\n"
            + "      <glob>/usr/share/fonts/android/AndroidClock*</glob>\n"
            + "      <glob>/usr/share/fonts/android/Clockopia*</glob>\n"
            + "      <glob>/usr/share/fonts/android/ComingSoon*</glob>\n"
            + "      <glob>/usr/share/fonts/android/DancingScript*</glob>\n"
            + "      <pattern>\n"
            + "        <patelt name=\"family\"><string>Carrois Gothic SC</string></patelt>\n"
            + "      </pattern>\n"
            + "    </rejectfont>\n"
            + "  </selectfont>\n"
            /* Metric-compatible and Android fallbacks for common Windows Office fonts. */
            + "  <alias binding=\"same\">\n"
            + "    <family>Calibri</family>\n"
            + "    <accept>\n"
            + "      <family>Carlito</family>\n"
            + "      <family>Noto Sans</family>\n"
            + "      <family>Roboto</family>\n"
            + "      <family>Noto Sans CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Cambria</family>\n"
            + "    <accept>\n"
            + "      <family>Caladea</family>\n"
            + "      <family>Noto Serif</family>\n"
            + "      <family>Noto Serif CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Arial</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Sans</family>\n"
            + "      <family>Noto Sans</family>\n"
            + "      <family>Roboto</family>\n"
            + "      <family>Noto Sans CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Helvetica</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Sans</family>\n"
            + "      <family>Noto Sans</family>\n"
            + "      <family>Roboto</family>\n"
            + "      <family>Noto Sans CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Times New Roman</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Serif</family>\n"
            + "      <family>Noto Serif</family>\n"
            + "      <family>Noto Serif CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Times</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Serif</family>\n"
            + "      <family>Noto Serif</family>\n"
            + "      <family>Noto Serif CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Courier New</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Mono</family>\n"
            + "      <family>DejaVu Sans Mono</family>\n"
            + "      <family>Droid Sans Mono</family>\n"
            + "      <family>Noto Sans Mono</family>\n"
            + "      <family>Noto Sans Mono CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            + "  <alias binding=\"same\">\n"
            + "    <family>Courier</family>\n"
            + "    <accept>\n"
            + "      <family>Liberation Mono</family>\n"
            + "      <family>DejaVu Sans Mono</family>\n"
            + "      <family>Droid Sans Mono</family>\n"
            + "      <family>Noto Sans Mono</family>\n"
            + "      <family>Noto Sans Mono CJK SC</family>\n"
            + "    </accept>\n"
            + "  </alias>\n"
            /* Strong-bind generic families so fontconfig picks Latin + SC instead of defaulting to CJK KR. */
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>sans-serif</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\">\n"
            + "      <string>Noto Sans</string>\n"
            + "      <string>Roboto</string>\n"
            + "      <string>Noto Sans CJK SC</string>\n"
            + "    </edit>\n"
            + "  </match>\n"
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>serif</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\">\n"
            + "      <string>Noto Serif</string>\n"
            + "      <string>Noto Serif CJK SC</string>\n"
            + "    </edit>\n"
            + "  </match>\n"
            /* Strong-bind monospace families so LANG=zh_CN does not promote proportional Noto Sans CJK SC ahead of them. */
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>monospace</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\">\n"
            + "      <string>JetBrains Mono</string>\n"
            + "      <string>Droid Sans Mono</string>\n"
            + "      <string>Noto Sans Mono</string>\n"
            + "      <string>Noto Sans Mono CJK SC</string>\n"
            + "    </edit>\n"
            + "  </match>\n"
            + "  <alias>\n"
            + "    <family>monospace</family>\n"
            + "    <prefer>\n"
            + "      <family>Noto Sans CJK SC</family>\n"
            + "    </prefer>\n"
            + "  </alias>\n"
            + "</fontconfig>\n";
    }

    /** Generates /etc/asound.conf routing ALSA default/pulse devices to Oronix's PulseAudio bridge. */
    static String buildAlsaConf(String pcmLibPath, String ctlLibPath) {
        if (pcmLibPath == null || pcmLibPath.isEmpty() || pcmLibPath.indexOf('"') >= 0
                || pcmLibPath.indexOf('\n') >= 0 || pcmLibPath.indexOf('\r') >= 0) {
            return "";
        }
        boolean hasCtl = ctlLibPath != null && !ctlLibPath.isEmpty() && ctlLibPath.indexOf('"') < 0
            && ctlLibPath.indexOf('\n') < 0 && ctlLibPath.indexOf('\r') < 0;
        StringBuilder sb = new StringBuilder();
        sb.append("# Managed by Oronix (edit ~/.asoundrc for per-user overrides)\n")
            .append("pcm_type.pulse {\n")
            .append("    lib \"").append(pcmLibPath).append("\"\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl_type.pulse {\n")
                .append("    lib \"").append(ctlLibPath).append("\"\n")
                .append("}\n");
        }
        sb.append("pcm.pulse {\n")
            .append("    type pulse\n")
            .append("    hint {\n")
            .append("        show on\n")
            .append("        description \"PulseAudio Sound Server (Oronix)\"\n")
            .append("    }\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl.pulse {\n")
                .append("    type pulse\n")
                .append("}\n");
        }
        sb.append("pcm.!default {\n")
            .append("    type pulse\n")
            .append("    hint {\n")
            .append("        show on\n")
            .append("        description \"Default ALSA Output (Oronix PulseAudio)\"\n")
            .append("    }\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl.!default {\n")
                .append("    type pulse\n")
                .append("}\n");
        }
        return sb.toString();
    }

    /** Strips self-include lines so nixpkgs's share/dbus-1/session.conf does not loop when copied to /etc. */
    static String stripDbusSelfInclude(String text) {
        if (text == null || text.isEmpty()) return "";
        boolean trailing = text.endsWith("\n");
        String body = trailing ? text.substring(0, text.length() - 1) : text;
        StringBuilder out = new StringBuilder(text.length());
        boolean first = true;
        for (String raw : body.split("\n", -1)) {
            String line = raw.replace("\r", "");
            if (line.contains(DBUS_SESSION_CONF_PATH)) continue;
            if (!first) out.append('\n');
            first = false;
            out.append(line);
        }
        if (trailing && !first) out.append('\n');
        return out.toString();
    }

    static String bootstrapDownloadUrl(MirrorSpec m, String abi) {
        String arch;
        if ("arm64-v8a".equals(abi)) arch = "aarch64";
        else if ("x86_64".equals(abi)) arch = "x86_64";
        else return null;
        return alpineBase(m) + "/v3.21/releases/" + arch + "/alpine-minirootfs-3.21.3-" + arch + ".tar.gz";
    }

    static String buildAcceptLanguage(Locale locale) {
        Locale l = locale != null ? locale : Locale.US;
        String lang = l.getLanguage();
        String country = l.getCountry();
        if (lang == null || lang.isEmpty()) return "en-US,en;q=0.9";
        String tag = (country != null && !country.isEmpty()) ? (lang + "-" + country) : lang;
        if ("en".equals(lang)) return tag + (tag.equals("en") ? "" : ",en;q=0.9");
        return tag + (tag.equals(lang) ? "" : "," + lang + ";q=0.9") + ",en-US;q=0.8,en;q=0.7";
    }

    static String sanitizeHeaderValue(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    static String subtitle(MirrorSpec m) {
        if (m == null) return "";
        if (ID_OFFICIAL.equals(m.id)) return I18n.t(S.mirror_sub_official);
        if (!m.baseUrl.isEmpty()) return m.baseUrl;
        if (!m.nix.isEmpty()) return m.nix;
        return !m.alpine.isEmpty() ? m.alpine : I18n.t(S.mirror_sub_custom);
    }

    static boolean isGzipHeader(byte[] head, int len) {
        return head != null && len >= 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b;
    }

    static boolean isZipHeader(byte[] head, int len) {
        return head != null && len >= 4 && head[0] == 'P' && head[1] == 'K'
            && (head[2] == 3 || head[2] == 5 || head[2] == 7)
            && (head[3] == 4 || head[3] == 6 || head[3] == 8);
    }

    static String mapGuestNixSubpath(String vpath) {
        if ("/nix".equals(vpath)) return "";
        if (vpath != null && vpath.startsWith("/nix/")) return vpath.substring(5);
        return null;
    }

    static String nixInstanceProfilePath(String safeId) {
        return NIX_PROFILES_ROOT + "/" + safeId + "/profile";
    }

    static String nixInstanceGcRootPath(String safeId, String name) {
        return NIX_GCROOTS_ROOT + "/" + safeId + "/" + name;
    }

    /** Evaluates the instance flake once and pins runtime outputs directly under the shared /nix GC roots. */
    static String buildRuntimeInstallCmd(String safeId) {
        String gcDir = DesktopLogic.shQuote(NIX_GCROOTS_ROOT + "/" + safeId);
        return "set -eu\n"
            + "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
            + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
            + "GC=" + gcDir + "\n"
            + "mkdir -p \"$GC\"\n"
            + "OUT=$(nix build --max-jobs 1 --no-link --print-out-paths"
            + " path:" + FLAKE_DIR_PATH + "#runtime"
            + " path:" + FLAKE_DIR_PATH + "#opengl-driver"
            + " path:" + FLAKE_DIR_PATH + "#fonts-conf)\n"
            + "set -- $OUT\n"
            + "[ \"$#\" -eq 3 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n"
            + "ln -sfn \"$1\" \"$GC/runtime\"\n"
            + "ln -sfn \"$2\" \"$GC/opengl-driver\"\n"
            + "ln -sfn \"$3\" \"$GC/fonts-conf\"\n";
    }

    static List<ConfigFileSpec> defaultConfigFiles() {
        List<ConfigFileSpec> out = new ArrayList<>();
        out.add(new ConfigFileSpec("nix.conf", NIX_CONF_PATH));
        out.add(new ConfigFileSpec("nix.local.conf", NIX_LOCAL_CONF_PATH));
        out.add(new ConfigFileSpec("flake.nix", FLAKE_NIX_PATH));
        return out;
    }

    static boolean isManagedMirrorPath(String vpath) {
        return NIX_CONF_PATH.equals(vpath);
    }

    static String normalizeGuestPath(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.indexOf('\0') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) return "";
        if (s.endsWith("/")) return "";
        if (!s.startsWith("/")) s = "/" + s;
        String norm = DesktopLogic.resolveVirtualPath(s, null);
        return (norm == null || "/".equals(norm)) ? "" : norm;
    }

    static final int FLAKE_OK = 0;
    static final int FLAKE_NEED_REFRESH = 1;
    static final int FLAKE_CUSTOM_AVAILABLE = 2;
    /* SHA-256 digests of previously shipped app/assets/nix/flake.nix templates (for untouched-file detection). */
    private static final List<String> LEGACY_FLAKE_TEMPLATE_SHAS = Collections.unmodifiableList(Arrays.asList(
        "9810bf9dfd92a9f9af4364be1f41cde70f902ca5570cd8461efd3bf072f22793",
        "7d01361ba10407e8d467cfde641780adbb221d24c635ea083609f1c4f58d2e32",
        "904bc257e0f983490f20493ca3af15b1172d0c936080e5bbd791707a153b09f3",
        "cada2090b6fc66042d3089fbcda8d09a630b9642f496307ce97133666fabafd1",
        "9ec172df22ec9a799bf1bf82b83423cd28be84ced6f25e933506d3bf436aa70c",
        "519192c37b2996e9712233f02f1cef45bb4eb43cdd5b53e14d58a14526231a33",
        "e70fa1b31fef6d1f1e8fff3713d914ad0ba5eabc13a5ee0cdcb6050fd59f387e",
        "f10201ecd63846840bc39c6994d6cd18db3f1611a86e2fcc791eb0bd8ff831db",
        "ec90e80f0499ac9caf517c46e8454081fdeea37f04856b6274ad1498d0a1b775",
        "f4c299d3fb5a857d5bc2afec25e648be7846e6e9e8a37de690de4960b2288429",
        "7e18c3e7c723925c9956dc13a60eb2f6f3fe190ae7e9e5808bec283d7132fa4b",
        "1fd3c6ed1c5fa78ec7a127ead5b4738c5b3eec1d03ffee8795ba617a33238bdc",
        "8f069ceb519cf3ea44454382729096593e49dd5c416ec03160e38b349f0a0f2e"
    ));
    /* SHA-256 digests of previously shipped app/assets/nix/flake.lock templates (for untouched-file detection). */
    private static final List<String> LEGACY_FLAKE_LOCK_SHAS = Collections.unmodifiableList(Arrays.asList(
        "430e339874da2e6fd3989a8dbbb09331fbc026bf5bf5fda5bba4ad9ab2b4843f"
    ));

    static boolean isKnownFlakeTemplateSha(String sha, String markerSha) {
        if (sha == null || sha.isEmpty()) return false;
        return sha.equals(markerSha) || LEGACY_FLAKE_TEMPLATE_SHAS.contains(sha);
    }

    static boolean isKnownFlakeLockSha(String sha, String markerSha) {
        if (sha == null || sha.isEmpty()) return false;
        return sha.equals(markerSha) || LEGACY_FLAKE_LOCK_SHAS.contains(sha);
    }

    static int classifyFlakeTemplate(String curSha, String assetSha, String markerSha,
                                     String appliedSha, String dismissedSha, boolean hasRuntime) {
        if (curSha == null || curSha.isEmpty() || assetSha == null || assetSha.isEmpty()) return FLAKE_OK;
        if (curSha.equals(assetSha)) {
            if (hasRuntime && appliedSha != null && !appliedSha.isEmpty() && !appliedSha.equals(assetSha)) {
                return FLAKE_NEED_REFRESH;
            }
            return FLAKE_OK;
        }
        if (!assetSha.equals(markerSha) && !assetSha.equals(dismissedSha)) {
            return FLAKE_CUSTOM_AVAILABLE;
        }
        return FLAKE_OK;
    }

    static String baseName(String vpath) {
        if (vpath == null || vpath.isEmpty()) return "";
        int slash = vpath.lastIndexOf('/');
        return slash >= 0 ? vpath.substring(slash + 1) : vpath;
    }

    static final String TURNIP_DEFAULT_REPO = "The412Banner/Banners-Turnip";
    static final String TURNIP_RELEASES_URL =
        "https://api.github.com/repos/" + TURNIP_DEFAULT_REPO + "/releases?per_page=12";
    static final int TURNIP_PROBE_BYTES = 1024 * 1024;
    static final long TURNIP_MAX_BYTES = 64L * 1024 * 1024;

    private static final List<String> TURNIP_VARIANT_ORDER = Arrays.asList(
        "Standard", "A8xx", "Banners-AIO", "8G2-OneUI", "710-720-Test");

    /** Rewrites a GitHub HTTPS URL through an optional ghproxy-style prefix ({@code <prefix>/https://...}). */
    static String applyGithubMirror(String url, String mirrorPrefix) {
        String cleanUrl = normalizeUrl(url);
        if (cleanUrl.isEmpty()) return "";
        String prefix = normalizeUrl(mirrorPrefix);
        if (prefix.isEmpty()) return cleanUrl;
        if (!cleanUrl.startsWith("https://github.com/")
                && !cleanUrl.startsWith("https://api.github.com/")
                && !cleanUrl.startsWith("https://raw.githubusercontent.com/")
                && !cleanUrl.startsWith("https://gist.githubusercontent.com/")) {
            return cleanUrl;
        }
        return prefix + "/" + cleanUrl;
    }

    static String recommendTurnipVariant(String gpuRenderer, String socModel) {
        return TurnipLogic.recommendTurnipVariant(gpuRenderer, socModel);
    }

    /**
     * Classifies a Banners-Turnip GitHub release asset for the requested side (host Android Bionic vs
     * guest Linux glibc). Returns the variant name (e.g. "Standard", "A8xx"), or null if unrelated.
     */
    static String classifyTurnipVariant(String assetName, String tagName, boolean host) {
        if (assetName == null || assetName.isEmpty()) return null;
        String lower = assetName.toLowerCase(Locale.US);
        if (!lower.startsWith("turnip") || !lower.endsWith(".zip")) return null;
        if (lower.endsWith("-wayland.zip")) return null;
        boolean isLinux = lower.endsWith("-linux.zip");
        if (host == isLinux) return null;
        String stem = assetName.substring(0, assetName.length() - (isLinux ? 10 : 4));
        String stemLower = stem.toLowerCase(Locale.US);
        String prefix = (tagName != null && !tagName.isEmpty()) ? ("turnip-" + tagName.toLowerCase(Locale.US)) : "";
        String rest;
        if (!prefix.isEmpty() && stemLower.startsWith(prefix)
            && (stem.length() == prefix.length() || stem.charAt(prefix.length()) == '-' || stem.charAt(prefix.length()) == '_')) {
            rest = stem.substring(prefix.length());
        } else if (stemLower.startsWith("turnip-") || stemLower.startsWith("turnip_")) {
            rest = stem.substring(7);
        } else {
            rest = stem;
        }
        while (rest.startsWith("-") || rest.startsWith("_")) rest = rest.substring(1);
        return rest.isEmpty() ? "Standard" : rest;
    }

    static int turnipVariantRank(String variant) {
        int idx = TURNIP_VARIANT_ORDER.indexOf(variant);
        return idx >= 0 ? idx : TURNIP_VARIANT_ORDER.size();
    }

    static String turnipVariantDesc(String variant) {
        if ("Standard".equals(variant)) return I18n.t(S.turnip_var_standard);
        if ("A8xx".equals(variant)) return I18n.t(S.turnip_var_a8xx);
        if ("Banners-AIO".equals(variant)) return I18n.t(S.turnip_var_aio);
        if ("8G2-OneUI".equals(variant)) return I18n.t(S.turnip_var_8g2_oneui);
        if ("710-720-Test".equals(variant)) return I18n.t(S.turnip_var_710_720);
        return I18n.t(S.turnip_var_other);
    }

    static String normalizeSha256Digest(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.startsWith("sha256:")) s = s.substring(7);
        if (s.length() != 64) return "";
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return "";
        }
        return s;
    }

    /** Picks the Vulkan driver .so entry from a Turnip zip archive, rejecting unsafe paths. */
    static String chooseTurnipZipEntry(List<String> entries, String metaLibraryName) {
        if (entries == null || entries.isEmpty()) return null;
        String wantBase = (metaLibraryName != null && metaLibraryName.toLowerCase(Locale.US).endsWith(".so"))
            ? baseName(metaLibraryName.replace('\\', '/')) : "";
        String byMeta = null, byExact = null, byHint = null, onlySo = null;
        int soCount = 0;
        for (String raw : entries) {
            if (raw == null || raw.isEmpty() || raw.endsWith("/") || raw.indexOf('\0') >= 0) continue;
            String norm = raw.replace('\\', '/');
            if (norm.startsWith("/") || norm.equals("..") || norm.startsWith("../")
                || norm.endsWith("/..") || norm.contains("/../")) continue;
            String base = baseName(norm);
            String bl = base.toLowerCase(Locale.US);
            if (!bl.endsWith(".so")) continue;
            soCount++;
            if (onlySo == null) onlySo = raw;
            if (!wantBase.isEmpty() && base.equals(wantBase) && byMeta == null) byMeta = raw;
            if ("libvulkan_freedreno.so".equals(bl) && byExact == null) byExact = raw;
            if ((bl.contains("freedreno") || bl.contains("turnip") || bl.contains("vulkan")) && byHint == null) {
                byHint = raw;
            }
        }
        if (byMeta != null) return byMeta;
        if (byExact != null) return byExact;
        if (byHint != null) return byHint;
        return soCount == 1 ? onlySo : null;
    }

    static String pickTurnipUpdateTag(String installedRepo, String installedTag, String installedVariant,
                                      String latestTag, List<String> latestVariants) {
        if (!TURNIP_DEFAULT_REPO.equals(installedRepo)) return "";
        if (installedTag == null || installedTag.isEmpty() || latestTag == null || latestTag.isEmpty()) return "";
        if (installedTag.equals(latestTag)) return "";
        if (installedVariant != null && !installedVariant.isEmpty()
            && (latestVariants == null || !latestVariants.contains(installedVariant))) {
            return "";
        }
        return latestTag;
    }

    /* shortcut: scans up to 1 MiB for NUL-delimited .dynstr names instead of parsing PT_DYNAMIC,
       and requires EM_AARCH64 since Oronix only supports Turnip on ARM64 Adreno. */
    private static String validateAarch64SoHeader(byte[] head, int n, String archHint) {
        if (n < 64 || head[0] != 0x7f || head[1] != 'E' || head[2] != 'L' || head[3] != 'F') {
            return I18n.t(S.turnip_elf_invalid);
        }
        if (head[4] != 2 || head[5] != 1) {
            return I18n.t(S.turnip_elf_not_64le, archHint);
        }
        int eType = readLe16(head, 16);
        int eMachine = readLe16(head, 18);
        if (eType != 3) {
            return I18n.t(S.turnip_elf_not_dyn);
        }
        if (eMachine != 183) {
            return I18n.t(S.turnip_elf_not_arm64, archHint);
        }
        return null;
    }

    private static boolean hasBionicDynstr(byte[] head, int n) {
        return containsDynstr(head, n, "liblog.so")
            || containsDynstr(head, n, "libandroid.so")
            || containsDynstr(head, n, "libnativewindow.so")
            || (containsDynstr(head, n, "libc.so") && !containsDynstr(head, n, "libc.so.6"));
    }

    static String validateGuestTurnipElf(byte[] head, int len) {
        int n = head == null ? 0 : Math.min(len, head.length);
        String hdrErr = validateAarch64SoHeader(head, n, "aarch64-linux");
        if (hdrErr != null) return hdrErr;
        if (hasBionicDynstr(head, n)) {
            return I18n.t(S.turnip_elf_guest_got_android);
        }
        return null;
    }

    static String validateHostTurnipElf(byte[] head, int len) {
        int n = head == null ? 0 : Math.min(len, head.length);
        String hdrErr = validateAarch64SoHeader(head, n, "arm64-v8a Android");
        if (hdrErr != null) return hdrErr;
        if (containsDynstr(head, n, "libc.so.6") && !containsDynstr(head, n, "liblog.so")
                && !containsDynstr(head, n, "libnativewindow.so")) {
            return I18n.t(S.turnip_elf_host_got_linux);
        }
        if (!hasBionicDynstr(head, n)) {
            return I18n.t(S.turnip_elf_host_no_bionic);
        }
        if (!containsDynstr(head, n, "HMI") && !containsDynstr(head, n, "vk_icdGetInstanceProcAddr")) {
            return I18n.t(S.turnip_elf_host_no_vulkan);
        }
        return null;
    }

    /** Extracts the PT_INTERP path from an ELF64 little-endian header buffer, or "" if absent/invalid. */
    static String readElf64Interp(byte[] buf, int len) {
        int n = buf == null ? 0 : Math.min(len, buf.length);
        if (n < 64 || buf[0] != 0x7f || buf[1] != 'E' || buf[2] != 'L' || buf[3] != 'F') return "";
        if (buf[4] != 2 || buf[5] != 1) return "";
        long phoff = readLe64(buf, 32);
        int phent = readLe16(buf, 54);
        int phnum = readLe16(buf, 56);
        if (phoff < 64 || phent < 56 || phnum <= 0 || phnum > 64) return "";
        for (int i = 0; i < phnum; i++) {
            long off = phoff + (long) i * phent;
            if (off < 0 || off + 56 > n) break;
            int io = (int) off;
            if (readLe32(buf, io) != 3) continue; /* PT_INTERP */
            long pOff = readLe64(buf, io + 8);
            long pFilesz = readLe64(buf, io + 32);
            if (pOff < 0 || pFilesz <= 1 || pFilesz > 512 || pOff > n - pFilesz) return "";
            int start = (int) pOff;
            int end = start + (int) pFilesz;
            while (end > start && buf[end - 1] == 0) end--;
            if (end <= start) return "";
            String s = new String(buf, start, end - start, StandardCharsets.UTF_8);
            return (s.startsWith("/") && s.indexOf('\0') < 0) ? s : "";
        }
        return "";
    }

    private static int readLe16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static int readLe32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
            | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static long readLe64(byte[] b, int o) {
        return (readLe32(b, o) & 0xffffffffL) | ((long) readLe32(b, o + 4) << 32);
    }

    private static boolean containsDynstr(byte[] buf, int len, String name) {
        int m = name.length();
        int limit = len - m - 1;
        for (int i = 0; i <= limit; i++) {
            if (i > 0 && buf[i - 1] != 0) continue;
            if ((buf[i] & 0xff) != name.charAt(0) || buf[i + m] != 0) continue;
            boolean ok = true;
            for (int j = 1; j < m; j++) {
                if ((buf[i + j] & 0xff) != name.charAt(j)) { ok = false; break; }
            }
            if (ok) return true;
        }
        return false;
    }
}
