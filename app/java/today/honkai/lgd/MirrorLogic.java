package today.honkai.lgd;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Pure Java mirror presets, custom mirror model, and URL/config builders (no Android deps). */
final class MirrorLogic {
    static final String ID_NJU = "nju";
    static final String ID_ALIYUN = "aliyun";
    static final String ID_CERNET = "cernet";
    static final String ID_TUNA = "tuna";
    static final String ID_BFSU = "bfsu";
    static final String ID_USTC = "ustc";
    static final String ID_OFFICIAL = "official";
    static final String MIRROR_MANUAL = "manual";

    static final String DEFAULT_AUR_URL = "https://aur.archlinux.org";
    static final String OFFICIAL_ARCH_CN = "https://repo.archlinuxcn.org";
    static final String BLOCK_BEGIN = "# LGD-REPOS-BEGIN (managed by LGD; do not edit)";
    static final String BLOCK_END = "# LGD-REPOS-END";

    static final class ConfigFileSpec {
        final String label;
        final String path;

        ConfigFileSpec(String label, String path) {
            this.label = label;
            this.path = path;
        }
    }

    static final String OFFICIAL_NIX = "https://cache.nixos.org";
    static final String OFFICIAL_ARCH_IMG = "http://os.archlinuxarm.org";
    static final String OFFICIAL_ARCH_PKG = "http://mirror.archlinuxarm.org";
    static final String OFFICIAL_ALPINE = "https://dl-cdn.alpinelinux.org/alpine";
    static final String OFFICIAL_UBUNTU_CD = "https://cdimage.ubuntu.com/ubuntu-base";
    static final String OFFICIAL_UBUNTU_PORTS = "http://ports.ubuntu.com/ubuntu-ports";
    static final String OFFICIAL_UBUNTU_AMD64 = "http://archive.ubuntu.com/ubuntu";

    static final class MirrorSpec {
        final String id;
        final String name;
        final String baseUrl;
        final String archarm;
        final String ubuntuCd;
        final String ubuntuPkg;
        final String alpine;
        final String nix;
        final boolean noNix;
        final boolean builtin;

        MirrorSpec(String id, String name, String baseUrl, boolean noNix, boolean builtin) {
            this(id, name, baseUrl, "", "", "", "", "", noNix, builtin);
        }

        MirrorSpec(String id, String name, String baseUrl, String archarm, String ubuntuCd,
                   String ubuntuPkg, String alpine, String nix, boolean noNix, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : this.id;
            this.baseUrl = normalizeUrl(baseUrl);
            this.archarm = normalizeUrl(archarm);
            this.ubuntuCd = normalizeUrl(ubuntuCd);
            this.ubuntuPkg = normalizeUrl(ubuntuPkg);
            this.alpine = normalizeUrl(alpine);
            this.nix = normalizeUrl(nix);
            this.noNix = noNix;
            this.builtin = builtin;
        }

        boolean hasAnyUrl() {
            return ID_OFFICIAL.equals(id) || !baseUrl.isEmpty() || !archarm.isEmpty()
                || !ubuntuCd.isEmpty() || !ubuntuPkg.isEmpty() || !alpine.isEmpty() || !nix.isEmpty();
        }
    }

    static final List<MirrorSpec> BUILTIN = Collections.unmodifiableList(Arrays.asList(
        new MirrorSpec(ID_NJU, "南京大学 NJU", "https://mirrors.nju.edu.cn", false, true),
        new MirrorSpec(ID_ALIYUN, "阿里云 Aliyun", "https://mirrors.aliyun.com", true, true),
        new MirrorSpec(ID_CERNET, "校园网联合 CERNET", "https://mirrors.cernet.edu.cn", false, true),
        new MirrorSpec(ID_TUNA, "清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn", false, true),
        new MirrorSpec(ID_BFSU, "北外 BFSU", "https://mirrors.bfsu.edu.cn", false, true),
        new MirrorSpec(ID_USTC, "中科大 USTC", "https://mirrors.ustc.edu.cn", false, true),
        new MirrorSpec(ID_OFFICIAL, "官方上游 Official", "", false, true)
    ));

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

    static String archarmBase(MirrorSpec m, boolean forImage) {
        if (m != null && !m.archarm.isEmpty()) return m.archarm;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/archlinuxarm";
        return forImage ? OFFICIAL_ARCH_IMG : OFFICIAL_ARCH_PKG;
    }

    static String alpineBase(MirrorSpec m) {
        if (m != null && !m.alpine.isEmpty()) return m.alpine;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/alpine";
        return OFFICIAL_ALPINE;
    }

    static String ubuntuCdBase(MirrorSpec m) {
        if (m != null && !m.ubuntuCd.isEmpty()) return m.ubuntuCd;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/ubuntu-cdimage/ubuntu-base";
        return OFFICIAL_UBUNTU_CD;
    }

    static String ubuntuPkgBase(MirrorSpec m, boolean arm) {
        if (m != null && !m.ubuntuPkg.isEmpty()) return m.ubuntuPkg;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + (arm ? "/ubuntu-ports" : "/ubuntu");
        return arm ? OFFICIAL_UBUNTU_PORTS : OFFICIAL_UBUNTU_AMD64;
    }

    static String nixSubstituters(MirrorSpec m) {
        if (m != null && !m.nix.isEmpty()) return m.nix + " " + OFFICIAL_NIX;
        if (m != null && !m.noNix && !m.baseUrl.isEmpty()) return m.baseUrl + "/nix-channels/store " + OFFICIAL_NIX;
        return OFFICIAL_NIX;
    }

    static String imageDownloadUrl(MirrorSpec m, String distroId, String abi) {
        boolean arm = "arm64-v8a".equals(abi);
        if ("alpine".equals(distroId) || "nix".equals(distroId)) {
            String arch = arm ? "aarch64" : "x86_64";
            return alpineBase(m) + "/v3.21/releases/" + arch + "/alpine-minirootfs-3.21.3-" + arch + ".tar.gz";
        }
        if ("ubuntu".equals(distroId)) {
            String arch = arm ? "arm64" : "amd64";
            return ubuntuCdBase(m) + "/releases/24.04/release/ubuntu-base-24.04.5-base-" + arch + ".tar.gz";
        }
        if ("archarm".equals(distroId)) {
            return archarmBase(m, true) + "/os/ArchLinuxARM-aarch64-latest.tar.gz";
        }
        return null;
    }

    static String archarmMirrorlist(MirrorSpec m) {
        String b = archarmBase(m, false);
        if (OFFICIAL_ARCH_PKG.equals(b)) return "Server = " + OFFICIAL_ARCH_PKG + "/$arch/$repo\n";
        return "Server = " + b + "/$arch/$repo\nServer = " + OFFICIAL_ARCH_PKG + "/$arch/$repo\n";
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
        if (ID_OFFICIAL.equals(m.id)) return "各发行版官方上游地址";
        String base = !m.baseUrl.isEmpty() ? m.baseUrl : "按发行版自定义地址";
        return m.noNix ? (base + " · Nix 自动走官方") : base;
    }

    static String normalizeAurUrl(String raw) {
        String u = normalizeUrl(raw);
        return u.isEmpty() ? DEFAULT_AUR_URL : u;
    }

    static String archlinuxcnBase(MirrorSpec m) {
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/archlinuxcn";
        return OFFICIAL_ARCH_CN;
    }

    static String buildPacmanManagedBlock(MirrorSpec m, boolean enableArchCn) {
        if (!enableArchCn) return "";
        return "[archlinuxcn]\nServer = " + archlinuxcnBase(m) + "/$arch";
    }

    static List<ConfigFileSpec> defaultConfigFiles(String distroId, boolean hasPacman, boolean hasApt, boolean hasApk) {
        List<ConfigFileSpec> out = new ArrayList<>();
        if ("nix".equals(distroId)) {
            out.add(new ConfigFileSpec("nix.conf", "/etc/nix/nix.conf"));
            out.add(new ConfigFileSpec("repositories", "/etc/apk/repositories"));
        } else if ("archarm".equals(distroId) || hasPacman) {
            out.add(new ConfigFileSpec("pacman.conf", "/etc/pacman.conf"));
            out.add(new ConfigFileSpec("mirrorlist", "/etc/pacman.d/mirrorlist"));
            out.add(new ConfigFileSpec("makepkg.conf", "/etc/makepkg.conf"));
        } else if ("ubuntu".equals(distroId) || hasApt) {
            out.add(new ConfigFileSpec("ubuntu.sources", "/etc/apt/sources.list.d/ubuntu.sources"));
            out.add(new ConfigFileSpec("sources.list", "/etc/apt/sources.list"));
            out.add(new ConfigFileSpec("99-lgd-custom.list", "/etc/apt/sources.list.d/99-lgd-custom.list"));
        } else if ("alpine".equals(distroId) || hasApk) {
            out.add(new ConfigFileSpec("repositories", "/etc/apk/repositories"));
        }
        return out;
    }

    static boolean isManagedMirrorPath(String distroId, String vpath) {
        if (vpath == null) return false;
        if ("archarm".equals(distroId)) return "/etc/pacman.d/mirrorlist".equals(vpath);
        if ("ubuntu".equals(distroId)) return "/etc/apt/sources.list.d/ubuntu.sources".equals(vpath);
        if ("alpine".equals(distroId)) return "/etc/apk/repositories".equals(vpath);
        if ("nix".equals(distroId)) return "/etc/nix/nix.conf".equals(vpath) || "/etc/apk/repositories".equals(vpath);
        return false;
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

    static String baseName(String vpath) {
        if (vpath == null || vpath.isEmpty()) return "";
        int slash = vpath.lastIndexOf('/');
        return slash >= 0 ? vpath.substring(slash + 1) : vpath;
    }

    static boolean hasPacmanSection(String text, String section) {
        if (text == null || section == null || section.isEmpty()) return false;
        String target = "[" + section + "]";
        for (String line : text.split("\n", -1)) {
            if (line.replace("\r", "").trim().equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    static boolean hasExactManagedBlock(String text, String innerBlock) {
        if (text == null || innerBlock == null) return false;
        String[] lines = text.split("\n", -1);
        int begin = -1, end = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].replace("\r", "").trim();
            if (begin < 0 && t.equals(BLOCK_BEGIN)) begin = i;
            else if (begin >= 0 && t.equals(BLOCK_END)) { end = i; break; }
        }
        if (begin < 0 || end <= begin) return false;
        StringBuilder sb = new StringBuilder();
        for (int i = begin + 1; i < end; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i].replace("\r", ""));
        }
        return sb.toString().trim().equals(innerBlock.trim());
    }

    /** Removes only the managed marker lines so user-edited entries inside are kept intact. */
    static String stripManagedMarkers(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        boolean first = true;
        for (String raw : text.split("\n", -1)) {
            String line = raw.replace("\r", "");
            String t = line.trim();
            if (t.equals(BLOCK_BEGIN) || t.equals(BLOCK_END)) continue;
            if (!first) out.append('\n');
            first = false;
            out.append(line);
        }
        return out.length() == 0 ? "" : out.toString();
    }

    /** Replaces or removes the # LGD-REPOS-BEGIN/END block while preserving all surrounding text. */
    static String applyManagedBlock(String existing, String innerBlock) {
        String src = existing != null ? existing : "";
        String[] lines = src.split("\n", -1);
        int begin = -1, end = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].replace("\r", "").trim();
            if (begin < 0 && t.equals(BLOCK_BEGIN)) begin = i;
            else if (begin >= 0 && t.equals(BLOCK_END)) { end = i; break; }
        }
        StringBuilder out = new StringBuilder(src.length() + 128);
        if (begin >= 0 && end > begin) {
            for (int i = 0; i < begin; i++) out.append(lines[i]).append('\n');
            for (int i = end + 1; i < lines.length; i++) out.append(lines[i]).append('\n');
        } else {
            out.append(src);
        }
        int len = out.length();
        while (len > 0 && (out.charAt(len - 1) == '\n' || out.charAt(len - 1) == '\r')) len--;
        out.setLength(len);
        if (len > 0) out.append('\n');
        String inner = innerBlock != null ? innerBlock.trim() : "";
        if (!inner.isEmpty()) {
            if (len > 0) out.append('\n');
            out.append(BLOCK_BEGIN).append('\n').append(inner).append('\n').append(BLOCK_END).append('\n');
        }
        return out.toString();
    }
}
