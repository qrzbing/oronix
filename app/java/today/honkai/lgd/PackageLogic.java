package today.honkai.lgd;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Pure Java package-manager abstraction, command builders, and output parsers (no Android deps). */
final class PackageLogic {
    static final String QUERY_MARKER = "__LGD_PKG_BEGIN__";

    private static final Pattern PKG_NAME = Pattern.compile("^[a-zA-Z0-9@_][a-zA-Z0-9@._+-]{0,127}$");
    private static final Pattern REPO_NAME = Pattern.compile("^[a-zA-Z0-9._-]+$");

    static final class PkgEntry {
        final String repo;
        final String name;
        final String version;
        final String description;
        final boolean installed;
        final String installedVersion;
        final String groups;
        final String pkgBase;
        final int votes;
        final boolean outOfDate;
        final boolean isAur;

        PkgEntry(String repo, String name, String version, String description,
                 boolean installed, String installedVersion, String groups) {
            this(repo, name, version, description, installed, installedVersion, groups, name, 0, false, false);
        }

        PkgEntry(String repo, String name, String version, String description,
                 boolean installed, String installedVersion, String groups,
                 String pkgBase, int votes, boolean outOfDate, boolean isAur) {
            this.repo = repo != null ? repo : "";
            this.name = name != null ? name : "";
            this.version = version != null ? version : "";
            this.description = description != null ? description : "";
            this.installed = installed;
            this.installedVersion = installedVersion != null ? installedVersion : "";
            this.groups = groups != null ? groups : "";
            this.pkgBase = (pkgBase != null && !pkgBase.isEmpty()) ? pkgBase : this.name;
            this.votes = Math.max(0, votes);
            this.outOfDate = outOfDate;
            this.isAur = isAur;
        }

        boolean isOutdated() {
            return installed && !installedVersion.isEmpty() && !version.isEmpty()
                && !installedVersion.equals(version);
        }
    }

    interface Backend {
        String id();
        String label();
        String syncDbDir();
        String searchCmd(String query);
        String listInstalledCmd();
        String infoCmd(String pkgName);
        String syncDbCmd();
        String installCmd(String pkgName, boolean upgradeFirst);
        String removeCmd(String pkgName);
        List<PkgEntry> parseSearch(String output);
        List<PkgEntry> parseInstalled(String output);
    }

    static Backend detectBackend(Function<String, Boolean> hasFile) {
        if (hasFile != null && Boolean.TRUE.equals(hasFile.apply("/usr/bin/pacman"))) {
            return new PacmanBackend();
        }
        return null;
    }

    static boolean isValidPkgName(String name) {
        return name != null && PKG_NAME.matcher(name).matches();
    }

    static String requirePkgName(String name) {
        if (!isValidPkgName(name)) throw new IllegalArgumentException("Invalid package name: " + name);
        return name;
    }

    static String sanitizeSearchQuery(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 120));
        boolean prevSpace = true;
        for (int i = 0; i < raw.length() && sb.length() < 120; i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        int len = sb.length();
        while (len > 0 && sb.charAt(len - 1) == ' ') len--;
        return sb.substring(0, len);
    }

    static String wrapQueryCmd(String cmd) {
        return "export LC_ALL=C; printf '%s\\n' '" + QUERY_MARKER + "'; " + cmd;
    }

    static String extractQueryBody(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String needle = QUERY_MARKER + "\n";
        int idx = raw.indexOf(needle);
        if (idx >= 0) return raw.substring(idx + needle.length());
        String needleCr = QUERY_MARKER + "\r\n";
        idx = raw.indexOf(needleCr);
        if (idx >= 0) return raw.substring(idx + needleCr.length());
        return raw;
    }

    static String wrapInteractiveCmd(String cmd) {
        return wrapInteractiveCmd(cmd, cmd);
    }

    static String wrapInteractiveCmd(String displayLabel, String cmd) {
        return "printf '\\033[1m$ %s\\033[0m\\n\\n' " + DesktopLogic.shQuote(displayLabel)
            + "; " + cmd
            + "; rc=$?; printf '\\n\\033[1m[完成，退出码 %d，可按返回键退出]\\033[0m\\n' \"$rc\"; exit \"$rc\"";
    }

    private static String urlEncodeUtf8(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String aurSearchUrl(String query) {
        return aurSearchUrl(MirrorLogic.DEFAULT_AUR_URL, query);
    }

    static String aurSearchUrl(String baseUrl, String query) {
        String clean = sanitizeSearchQuery(query);
        if (clean.isEmpty()) return "";
        return MirrorLogic.normalizeAurUrl(baseUrl) + "/rpc/v5/search/" + urlEncodeUtf8(clean).replace("+", "%20");
    }

    static String aurInfoUrl(String pkgName) {
        return aurInfoUrl(MirrorLogic.DEFAULT_AUR_URL, pkgName);
    }

    static String aurInfoUrl(String baseUrl, String pkgName) {
        return MirrorLogic.normalizeAurUrl(baseUrl) + "/rpc/v5/info?arg[]=" + urlEncodeUtf8(requirePkgName(pkgName));
    }

    static String syncSourcesCmd(String distroId, boolean archlinuxcn) {
        if ("archarm".equals(distroId) || "pacman".equals(distroId)) {
            /* Use -Syyu so mirror switches or outdated archive mtimes never stay on stale .db files */
            if (!archlinuxcn) return "pacman -Syyu";
            return "(if ! pacman -Q archlinuxcn-keyring >/dev/null 2>&1; then\n"
                + "  if [ ! -f /etc/pacman.d/gnupg/pubring.gpg ] && [ ! -f /etc/pacman.d/gnupg/pubring.kbx ]; then\n"
                + "    pacman-key --init || exit $?\n"
                + "    pacman-key --populate archlinuxarm || true\n"
                + "  fi\n"
                + "  SY='-Syyu'\n"
                + "  if ! pacman -Q archlinux-keyring >/dev/null 2>&1; then\n"
                + "    pacman -Syy --needed archlinux-keyring || exit $?\n"
                + "    SY='-Syu'\n"
                + "  fi\n"
                + "  pacman-key --populate archlinux || true\n"
                + "  pacman-key --lsign-key 'farseerfc@archlinux.org' || true\n"
                + "  pacman \"$SY\" --needed archlinuxcn-keyring || exit $?\n"
                + "else\n"
                + "  pacman -Syyu || exit $?\n"
                + "fi)";
        }
        if ("ubuntu".equals(distroId)) return "apt-get update";
        if ("alpine".equals(distroId)) return "apk update";
        return "";
    }

    /**
     * Builds an interactive POSIX sh script that clones an AUR package, lets the user inspect
     * PKGBUILD, installs repo dependencies as root, builds via makepkg as UID 1000 (setpriv),
     * and installs the built .pkg.tar.* archive as root via pacman -U (no sudo required).
     */
    static String aurInstallCmd(String pkgName, String pkgBase) {
        return aurInstallCmd(MirrorLogic.DEFAULT_AUR_URL, pkgName, pkgBase);
    }

    static String aurInstallCmd(String baseUrl, String pkgName, String pkgBase) {
        String pkg = requirePkgName(pkgName);
        String base = requirePkgName((pkgBase != null && !pkgBase.isEmpty()) ? pkgBase : pkg);
        String aurBase = MirrorLogic.normalizeAurUrl(baseUrl);
        String qPkg = DesktopLogic.shQuote(pkg);
        String qBase = DesktopLogic.shQuote(base);
        String qUrl = DesktopLogic.shQuote(aurBase + "/" + base + ".git");
        /* shortcut: Android kernels omit SysV msgget needed by fakeroot-sysv; inject a pass-through
         * fakeroot shim only when `fakeroot -- true` fails (lkernel already fakes chown/fchown).
         * Remove the shim once lkernel emulates SysV msg* or fakeroot-tcp is preinstalled. */
        return "(set -u\n"
            + "PKG=" + qPkg + "\n"
            + "BASE=" + qBase + "\n"
            + "if ! command -v git >/dev/null 2>&1 || ! command -v makepkg >/dev/null 2>&1 "
            + "|| ! command -v gcc >/dev/null 2>&1 || ! command -v make >/dev/null 2>&1 "
            + "|| ! command -v patch >/dev/null 2>&1; then\n"
            + "  echo '缺少构建工具，正在安装 base-devel git...'\n"
            + "  pacman -Syu --needed base-devel git || exit $?\n"
            + "fi\n"
            + "if [ \"$(id -u)\" -eq 0 ] && ! command -v setpriv >/dev/null 2>&1; then\n"
            + "  echo '缺少 setpriv（util-linux），无法以非 root 身份运行 makepkg。'\n"
            + "  exit 1\n"
            + "fi\n"
            + "DIR=\"/tmp/lgd-aur/$BASE\"\n"
            + "rm -rf \"$DIR\"\n"
            + "mkdir -p /tmp/lgd-aur/home\n"
            + "git clone --depth=1 -- " + qUrl + " \"$DIR\" || exit $?\n"
            + "cd \"$DIR\" || exit 1\n"
            + "MP_FLAGS=''\n"
            + "if [ -f .SRCINFO ]; then\n"
            + "  ARCHES=$(awk -F' = ' '/^[ \\t]*arch = /{print $2}' .SRCINFO | sort -u | tr '\\n' ' ')\n"
            + "  MYARCH=$(uname -m)\n"
            + "  case \" $ARCHES \" in\n"
            + "    *' any '*|*\" $MYARCH \"*) ;;\n"
            + "    *)\n"
            + "      printf '\\n警告：该 AUR 包未声明支持 %s（仅列出：%s）。\\n' \"$MYARCH\" \"$ARCHES\"\n"
            + "      printf '若是 x86_64 二进制可能无法在 ARM 运行；是否附加 -A 强制尝试？[y/N]: '\n"
            + "      read -r yn || exit 130\n"
            + "      case \"$yn\" in y|Y) MP_FLAGS='-A' ;; *) exit 1 ;; esac\n"
            + "      ;;\n"
            + "  esac\n"
            + "fi\n"
            + "while true; do\n"
            + "  printf '\\nAUR 包来自社区，构建前建议检查 PKGBUILD。[Enter 继续 / v 查看 / q 取消]: '\n"
            + "  read -r ans || exit 130\n"
            + "  case \"$ans\" in\n"
            + "    v|V) less PKGBUILD 2>/dev/null || cat PKGBUILD ;;\n"
            + "    q|Q) exit 130 ;;\n"
            + "    '') break ;;\n"
            + "  esac\n"
            + "done\n"
            + "if [ -f .SRCINFO ]; then\n"
            + "  RAW_DEPS=$(awk -F' = ' -v a=\"$(uname -m)\" "
            + "'/^[ \\t]*(depends|makedepends|checkdepends) = / || ($0 ~ \"^[ \\t]*(depends|makedepends|checkdepends)_\" a \" = \") "
            + "{gsub(/[>=<].*/, \"\", $2); if ($2 != \"\") print $2}' .SRCINFO | sort -u)\n"
            + "  REPO_DEPS=''; AUR_DEPS=''\n"
            + "  for d in $RAW_DEPS; do\n"
            + "    case \"$d\" in *[!a-zA-Z0-9@._+-]*|-*|.*|'') continue ;; esac\n"
            + "    if pacman -T -- \"$d\" >/dev/null 2>&1; then continue; fi\n"
            + "    if pacman -Sp -- \"$d\" >/dev/null 2>&1; then REPO_DEPS=\"$REPO_DEPS $d\"; else AUR_DEPS=\"$AUR_DEPS $d\"; fi\n"
            + "  done\n"
            + "  if [ -n \"$REPO_DEPS\" ]; then\n"
            + "    echo \"安装缺失的仓库依赖:$REPO_DEPS\"\n"
            + "    pacman -Syu --needed --asdeps -- $REPO_DEPS || exit $?\n"
            + "  fi\n"
            + "  if [ -n \"$AUR_DEPS\" ]; then\n"
            + "    echo \"提示：以下依赖不在当前 pacman 源中（可能同属 AUR，需先单独安装）:$AUR_DEPS\"\n"
            + "  fi\n"
            + "fi\n"
            + "if fakeroot -- true >/dev/null 2>&1; then\n"
            + "  BUILD_PATH=\"$PATH\"\n"
            + "else\n"
            + "  echo '提示：当前内核不支持 SysV 消息队列，使用 lkernel 兼容 fakeroot 垫片。'\n"
            + "  mkdir -p /tmp/lgd-aur/bin\n"
            + "  cat > /tmp/lgd-aur/bin/fakeroot <<'LGD_FR_EOF'\n"
            + "#!/bin/sh\n"
            + "if [ \"$1\" = '--version' ] || [ \"$1\" = '-v' ]; then echo 'fakeroot version 1.36'; exit 0; fi\n"
            + "while [ $# -gt 0 ]; do\n"
            + "  case \"$1\" in\n"
            + "    --) shift; break ;;\n"
            + "    -s|-i|-l|-f|-b) shift; [ $# -gt 0 ] && shift ;;\n"
            + "    -*) shift ;;\n"
            + "    *) break ;;\n"
            + "  esac\n"
            + "done\n"
            + "exec \"$@\"\n"
            + "LGD_FR_EOF\n"
            + "  chmod +x /tmp/lgd-aur/bin/fakeroot\n"
            + "  BUILD_PATH=\"/tmp/lgd-aur/bin:$PATH\"\n"
            + "fi\n"
            + "if [ \"$(id -u)\" -eq 0 ]; then\n"
            + "  setpriv --reuid=1000 --regid=1000 --clear-groups -- env HOME=/tmp/lgd-aur/home USER=builder PATH=\"$BUILD_PATH\" makepkg -f $MP_FLAGS || exit $?\n"
            + "else\n"
            + "  env PATH=\"$BUILD_PATH\" makepkg -f $MP_FLAGS || exit $?\n"
            + "fi\n"
            + "found=0\n"
            + "for f in *.pkg.tar.*; do\n"
            + "  [ -e \"$f\" ] || continue\n"
            + "  case \"$f\" in *-debug-*.pkg.tar.*|*.sig) continue ;; esac\n"
            + "  if [ \"$found\" -eq 0 ]; then set -- \"$f\"; else set -- \"$@\" \"$f\"; fi\n"
            + "  found=1\n"
            + "done\n"
            + "if [ \"$found\" -eq 0 ]; then\n"
            + "  for f in *.pkg.tar.*; do\n"
            + "    [ -e \"$f\" ] || continue\n"
            + "    case \"$f\" in *.sig) continue ;; esac\n"
            + "    if [ \"$found\" -eq 0 ]; then set -- \"$f\"; else set -- \"$@\" \"$f\"; fi\n"
            + "    found=1\n"
            + "  done\n"
            + "fi\n"
            + "if [ \"$found\" -eq 0 ]; then echo '未找到构建产物 *.pkg.tar.*'; exit 1; fi\n"
            + "pacman -U -- \"$@\")";
    }

    static String extractDiagnostics(String body) {
        if (body == null || body.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\n")) {
            String t = stripCr(line).trim();
            if (t.startsWith("error:") || t.startsWith("warning:")) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
                if (sb.length() >= 400) break;
            }
        }
        return sb.toString();
    }

    private static String stripCr(String s) {
        return (!s.isEmpty() && s.charAt(s.length() - 1) == '\r') ? s.substring(0, s.length() - 1) : s;
    }

    static final class PacmanBackend implements Backend {
        @Override public String id() { return "pacman"; }
        @Override public String label() { return "Pacman (Arch)"; }
        @Override public String syncDbDir() { return "/var/lib/pacman/sync"; }

        @Override
        public String searchCmd(String query) {
            String clean = sanitizeSearchQuery(query);
            if (clean.isEmpty()) return "";
            StringBuilder sb = new StringBuilder("pacman --color=never -Ss --");
            for (String tok : clean.split(" ")) {
                if (!tok.isEmpty()) sb.append(' ').append(DesktopLogic.shQuote(tok));
            }
            return sb.toString();
        }

        @Override public String listInstalledCmd() { return "pacman --color=never -Qe"; }

        @Override
        public String infoCmd(String pkgName) {
            String q = DesktopLogic.shQuote(requirePkgName(pkgName));
            return "pacman --color=never -Si -- " + q + " 2>/dev/null || pacman --color=never -Qi -- " + q;
        }

        @Override public String syncDbCmd() { return "pacman -Syyu"; }

        @Override
        public String installCmd(String pkgName, boolean upgradeFirst) {
            String q = DesktopLogic.shQuote(requirePkgName(pkgName));
            return (upgradeFirst ? "pacman -Syu --needed -- " : "pacman -S --needed -- ") + q;
        }

        @Override
        public String removeCmd(String pkgName) {
            return "pacman -Rns -- " + DesktopLogic.shQuote(requirePkgName(pkgName));
        }

        @Override
        public List<PkgEntry> parseSearch(String output) {
            List<PkgEntry> out = new ArrayList<>();
            if (output == null || output.isEmpty()) return out;
            String repo = null, name = null, ver = null, instVer = "", groups = "";
            boolean installed = false;
            StringBuilder desc = new StringBuilder();

            for (String rawLine : output.split("\n", -1)) {
                String line = stripCr(rawLine);
                if (line.isEmpty()) continue;
                char c0 = line.charAt(0);
                if (c0 == ' ' || c0 == '\t') {
                    if (name != null) {
                        String d = line.trim();
                        if (!d.isEmpty()) {
                            if (desc.length() > 0) desc.append(' ');
                            desc.append(d);
                        }
                    }
                    continue;
                }
                if (name != null) {
                    out.add(new PkgEntry(repo, name, ver, desc.toString(), installed, instVer, groups));
                    name = null;
                    desc.setLength(0);
                }
                int sp1 = line.indexOf(' ');
                if (sp1 <= 0) continue;
                String repoPkg = line.substring(0, sp1);
                int slash = repoPkg.indexOf('/');
                if (slash <= 0 || slash >= repoPkg.length() - 1) continue;
                String r = repoPkg.substring(0, slash);
                String p = repoPkg.substring(slash + 1);
                if (!REPO_NAME.matcher(r).matches() || !isValidPkgName(p)) continue;

                String rest = line.substring(sp1 + 1).trim();
                if (rest.isEmpty()) continue;
                int sp2 = rest.indexOf(' ');
                String v = sp2 < 0 ? rest : rest.substring(0, sp2);
                String tail = sp2 < 0 ? "" : rest.substring(sp2 + 1).trim();

                boolean inst = false;
                String iv = "";
                String grp = "";
                if (tail.endsWith("]")) {
                    int lb = tail.lastIndexOf('[');
                    if (lb >= 0) {
                        String br = tail.substring(lb + 1, tail.length() - 1).trim();
                        if ("installed".equals(br)) {
                            inst = true;
                            tail = tail.substring(0, lb).trim();
                        } else if (br.startsWith("installed:")) {
                            inst = true;
                            iv = br.substring("installed:".length()).trim();
                            tail = tail.substring(0, lb).trim();
                        }
                    }
                }
                if (tail.startsWith("(") && tail.endsWith(")")) {
                    grp = tail.substring(1, tail.length() - 1).trim();
                }
                repo = r; name = p; ver = v; installed = inst; instVer = iv; groups = grp;
            }
            if (name != null) {
                out.add(new PkgEntry(repo, name, ver, desc.toString(), installed, instVer, groups));
            }
            return out;
        }

        @Override
        public List<PkgEntry> parseInstalled(String output) {
            List<PkgEntry> out = new ArrayList<>();
            if (output == null || output.isEmpty()) return out;
            for (String rawLine : output.split("\n", -1)) {
                String line = stripCr(rawLine).trim();
                if (line.isEmpty()) continue;
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                String p = line.substring(0, sp);
                String v = line.substring(sp + 1).trim();
                if (!isValidPkgName(p) || v.isEmpty()) continue;
                out.add(new PkgEntry("", p, v, "", true, v, ""));
            }
            return out;
        }
    }
}
