package today.honkai.oronix;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Stateless guest rootfs projection and {@code /etc} configuration synchronization extracted from
 * {@link Distro}.
 */
final class GuestFsSync {
    private static final String[][] STATE_GC_LINKS = {
        { "runtime", "runtime" },
        { "opengl-driver", "opengl-driver" },
        { "fonts.conf", "fonts-conf" }
    };

    private static final String[] DBUS_CONF_CANDIDATES = {
        "/root/.nix-profile/share/dbus-1/session.conf",
        Distro.RUNTIME_STATE + "/share/dbus-1/session.conf",
        "/nix/var/nix/profiles/default/share/dbus-1/session.conf"
    };

    private static final String[] ALSA_PLUGIN_DIR_CANDIDATES = {
        Distro.RUNTIME_STATE + "/lib/alsa-lib",
        "/root/.nix-profile/lib/alsa-lib",
        "/nix/var/nix/profiles/default/lib/alsa-lib"
    };

    private static final String[] ZONEINFO_DIR_CANDIDATES = {
        Distro.RUNTIME_STATE + "/share/zoneinfo",
        "/root/.nix-profile/share/zoneinfo",
        "/nix/var/nix/profiles/default/share/zoneinfo",
        "/usr/share/zoneinfo"
    };

    private static final String DEFAULT_FONTS_CONF_XML =
        "<?xml version=\"1.0\"?>\n"
        + "<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n"
        + "<fontconfig>\n"
        + "  <dir>/usr/share/fonts/android</dir>\n"
        + "  <dir>/root/.nix-profile/share/fonts</dir>\n"
        + "  <dir>" + Distro.RUNTIME_STATE + "/share/fonts</dir>\n"
        + "  <dir>/usr/share/fonts</dir>\n"
        + "  <dir>/root/.local/share/fonts</dir>\n"
        + "  <dir prefix=\"xdg\">fonts</dir>\n"
        + "  <cachedir prefix=\"xdg\">fontconfig</cachedir>\n"
        + "  <cachedir>/root/.cache/fontconfig</cachedir>\n"
        + "  <include ignore_missing=\"yes\">/root/.nix-profile/etc/fonts/conf.d</include>\n"
        + "  <include ignore_missing=\"yes\">" + Distro.RUNTIME_STATE + "/etc/fonts/conf.d</include>\n"
        /* Strong-bind generic families so fontconfig picks Latin + SC instead of defaulting to CJK KR. */
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>sans-serif</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>Noto Sans</string><string>Roboto</string><string>Noto Sans CJK SC</string></edit></match>\n"
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>serif</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>Noto Serif</string><string>Noto Serif CJK SC</string></edit></match>\n"
        /* Strong-bind monospace families so LANG=zh_CN does not promote proportional Noto Sans CJK SC ahead of them. */
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>monospace</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>JetBrains Mono</string><string>Droid Sans Mono</string>"
        + "<string>Noto Sans Mono</string><string>Noto Sans Mono CJK SC</string></edit></match>\n"
        + "  <alias><family>monospace</family><prefer><family>Noto Sans CJK SC</family></prefer></alias>\n"
        + "</fontconfig>\n";

    private static final String NIX_PROFILE_SH =
        "export NIX_REMOTE=\n"
        + "export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export GC_NPROCS=\"${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}\"\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:" + Distro.RUNTIME_STATE + "/bin:*) ;;\n"
        + "  *) export PATH=\"" + Distro.RUNTIME_STATE + "/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "esac\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:/root/.nix-profile/bin:*) ;;\n"
        + "  *) export PATH=\"/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "esac\n"
        + "case \":${XDG_DATA_DIRS:-}:\" in\n"
        + "  *:/root/.local/share:*) ;;\n"
        + "  *)\n"
        /* Resolve profile symlink once so Qt/GTK icon scans hit immutable /nix/store directly. */
        + "    _oronix_np_share=/root/.nix-profile/share\n"
        + "    if _oronix_np_real=\"$(readlink -f /root/.nix-profile 2>/dev/null)\" && [ -n \"$_oronix_np_real\" ]; then\n"
        + "      _oronix_np_share=\"${_oronix_np_real}/share\"\n"
        + "    fi\n"
        + "    export XDG_DATA_DIRS=\"/root/.local/share:${_oronix_np_share}:" + Distro.RUNTIME_STATE + "/share:/nix/var/nix/profiles/default/share:/usr/local/share:/usr/share${XDG_DATA_DIRS:+:$XDG_DATA_DIRS}\"\n"
        + "    unset _oronix_np_share _oronix_np_real\n"
        + "    ;;\n"
        + "esac\n"
        + DesktopLogic.buildXdgConfigDirsProfile(Distro.RUNTIME_STATE)
        + "if [ -n \"${HOME:-}\" ] && [ \"$HOME\" != /root ]; then\n"
        + "  case \":${PATH:-}:\" in\n"
        + "    *:\"$HOME/.local/bin\":*) ;;\n"
        + "    *) export PATH=\"$HOME/.local/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "  esac\n"
        + "  case \":${XDG_DATA_DIRS:-}:\" in\n"
        + "    *:\"$HOME/.local/share\":*) ;;\n"
        + "    *) export XDG_DATA_DIRS=\"$HOME/.local/share:$XDG_DATA_DIRS\" ;;\n"
        + "  esac\n"
        + "fi\n"
        + "for _oronix_gs in /root/.nix-profile/share/gsettings-schemas/*/glib-2.0/schemas " + Distro.RUNTIME_STATE + "/share/gsettings-schemas/*/glib-2.0/schemas; do\n"
        + "  if [ -d \"$_oronix_gs\" ]; then\n"
        + "    _oronix_gd=\"${_oronix_gs%/glib-2.0/schemas}\"\n"
        + "    case \":${XDG_DATA_DIRS}:\" in\n"
        + "      *:\"$_oronix_gd\":*) ;;\n"
        + "      *) export XDG_DATA_DIRS=\"$_oronix_gd:$XDG_DATA_DIRS\" ;;\n"
        + "    esac\n"
        + "  fi\n"
        + "done\n"
        + "unset _oronix_gs _oronix_gd\n"
        + "if [ -z \"${FONTCONFIG_FILE:-}\" ]; then\n"
        + "  if [ -r " + Distro.STATE_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + Distro.STATE_FONTS_CONF + "\n"
        + "  elif [ -r " + Distro.DEFAULT_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + Distro.DEFAULT_FONTS_CONF + "\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -z \"${LOCALE_ARCHIVE:-}\" ]; then\n"
        + "  if [ -r /root/.nix-profile/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=/root/.nix-profile/lib/locale/locale-archive\n"
        + "  elif [ -r " + Distro.RUNTIME_STATE + "/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=" + Distro.RUNTIME_STATE + "/lib/locale/locale-archive\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -x /root/.nix-profile/bin/bash ]; then\n"
        + "  export SHELL=/root/.nix-profile/bin/bash\n"
        + "elif [ -x " + Distro.RUNTIME_STATE + "/bin/bash ]; then\n"
        + "  export SHELL=" + Distro.RUNTIME_STATE + "/bin/bash\n"
        + "fi\n"
        + "if [ -r " + Distro.NIX_LD_DIR + "/lib/ld.so ]; then\n"
        + "  export NIX_LD=\"${NIX_LD:-" + Distro.NIX_LD_DIR + "/lib/ld.so}\"\n"
        + "  export NIX_LD_LIBRARY_PATH=\"${NIX_LD_LIBRARY_PATH:-" + Distro.NIX_LD_DIR + "/lib}\"\n"
        + "fi\n";

    private static final String[] GLIBC_PROBE_BINS = {
        Distro.RUNTIME_STATE + "/bin/bash",
        Distro.RUNTIME_STATE + "/bin/dbus-daemon",
        "/root/.nix-profile/bin/bash",
        "/nix/var/nix/profiles/default/bin/bash"
    };

    private GuestFsSync() {}

    /** Pins per-instance profile and runtime GC roots directly inside shared /nix so cross-instance GC cannot drop them. */
    static void syncInstanceNixLinks(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !Distro.usesSharedNix(rootfs)) return;
        File shared = Distro.sharedNixDir(ctx);
        String safeId = Distro.safeNixId(inst.id);
        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
            File profDirHost = new File(shared, "var/nix/profiles/oronix/" + safeId);
            File gcDirHost = new File(shared, "var/nix/gcroots/oronix/" + safeId);
            profDirHost.mkdirs();
            gcDirHost.mkdirs();

            boolean prunedLegacyAuto = false;
            String profGuest = MirrorLogic.nixInstanceProfilePath(safeId);
            File rootProf = new File(rootfs, "root/.nix-profile");
            String curProf = Distro.readlinkOrNull(rootProf);
            if (MirrorLogic.LEGACY_NIX_PROFILE.equals(curProf)
                    && !Distro.existsLstat(new File(profDirHost, "profile"))) {
                File oldDir = new File(shared, "var/nix/profiles/per-user/root");
                File[] entries = oldDir.listFiles();
                if (entries != null) {
                    for (File e : entries) {
                        String n = e.getName();
                        if ("profile".equals(n) || n.startsWith("profile-")) {
                            e.renameTo(new File(profDirHost, n));
                        }
                    }
                    prunedLegacyAuto = true;
                }
            }
            if (needsProfileLink(rootProf, curProf, profGuest)) {
                Distro.replaceSymlink(rootProf, profGuest);
            }
            String user = inst.effectiveUsername();
            if (!user.isEmpty()) {
                File userHome = new File(rootfs, "home/" + user);
                if (userHome.isDirectory()) {
                    File userProf = new File(userHome, ".nix-profile");
                    if (needsProfileLink(userProf, Distro.readlinkOrNull(userProf), profGuest)) {
                        Distro.replaceSymlink(userProf, profGuest);
                    }
                }
            }

            File stateDir = new File(rootfs, "root/.local/state/oronix");
            for (String[] pair : STATE_GC_LINKS) {
                File stateLink = new File(stateDir, pair[0]);
                File gcLink = new File(gcDirHost, pair[1]);
                String gcGuest = MirrorLogic.nixInstanceGcRootPath(safeId, pair[1]);
                String cur = Distro.readlinkOrNull(stateLink);
                if (cur != null && cur.startsWith("/nix/store/")) {
                    if (!Distro.existsLstat(gcLink)) Distro.replaceSymlink(gcLink, cur);
                    Distro.replaceSymlink(stateLink, gcGuest);
                    prunedLegacyAuto = true;
                } else if (Distro.existsLstat(gcLink) && !gcGuest.equals(cur)) {
                    Distro.replaceSymlink(stateLink, gcGuest);
                }
            }
            if (prunedLegacyAuto) pruneLegacyAutoGcRoots(shared);
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    private static boolean needsProfileLink(File link, String cur, String target) {
        return !Distro.existsLstat(link)
            || MirrorLogic.LEGACY_NIX_PROFILE.equals(cur)
            || (cur != null && cur.startsWith(MirrorLogic.NIX_PROFILES_ROOT + "/") && !target.equals(cur));
    }

    private static void pruneLegacyAutoGcRoots(File shared) {
        File autoDir = new File(shared, "var/nix/gcroots/auto");
        File[] entries = autoDir.listFiles();
        if (entries == null) return;
        for (File e : entries) {
            String t = Distro.readlinkOrNull(e);
            if (t != null && (t.startsWith("/root/.local/state/oronix/")
                    || t.startsWith("/nix/var/nix/profiles/per-user/root/"))) {
                e.delete();
            }
        }
    }

    private static void syncInstanceFlake(Context ctx, File rootfs, boolean hasRuntime) {
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        flakeDir.mkdirs();
        Distro.readAssetFlakeShaAndSync(ctx, flakeDir, hasRuntime);
        Distro.copyAssetIfAbsent(ctx, "nix/flake.lock", new File(flakeDir, "flake.lock"));

        File instTurnip = new File(rootfs, "opt/turnip/libvulkan_freedreno.so");
        File sharedTurnip = TurnipStore.sharedTurnipFile(ctx);
        File srcTurnip = (instTurnip.isFile() && !Distro.isSymlink(instTurnip)) ? instTurnip
            : (sharedTurnip.isFile() && !Distro.isSymlink(sharedTurnip) ? sharedTurnip : null);
        File flakeTurnip = new File(flakeDir, "turnip/libvulkan_freedreno.so");
        File appliedTurnip = new File(flakeDir, TurnipStore.TURNIP_APPLIED_MARKER);
        /* Seed legacy instances before modifying flake/turnip so adding/upgrading/removing flags dirty accurately. */
        if (hasRuntime && !appliedTurnip.exists()) {
            try {
                if (!TurnipStore.hasBuiltInGuestTurnip(ctx, rootfs)) {
                    Distro.writeTextIfChanged(appliedTurnip, TurnipLogic.TURNIP_SHA_NONE + "\n");
                } else if (flakeTurnip.isFile() && !Distro.isSymlink(flakeTurnip)) {
                    String prevSha = TurnipLogic.normalizeTurnipSha(Distro.fileSha256(flakeTurnip));
                    if (!prevSha.isEmpty()) Distro.writeTextIfChanged(appliedTurnip, prevSha + "\n");
                }
            } catch (Throwable ignored) {}
        }
        if (srcTurnip != null) {
            Distro.copyFileIfDiff(srcTurnip, flakeTurnip);
        } else if (flakeTurnip.exists() || Distro.isSymlink(flakeTurnip)) {
            flakeTurnip.delete();
        }
    }

    static void syncRuntimeConfig(Context ctx, Instance inst) {
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        Distro.ensureSharedNix(ctx);
        syncGuestUser(rootfs, inst.effectiveUsername(), inst.shell, true);
        syncInstanceNixLinks(ctx, inst);
        syncInstanceFlake(ctx, rootfs, Distro.hasRuntimeGcRoot(ctx, inst.id));
        syncResolvConf(ctx, rootfs);
        syncOpenGlDriverLink(rootfs);
        syncGlibcLoaderLink(rootfs);
        syncGlibcToolsLinks(rootfs);
        syncGuestBaseFiles(rootfs);
        syncPackageMirrors(ctx, inst);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestLocale(inst.effectiveLang(ctx), rootfs);
        syncGuestTimezone(ctx, rootfs);
        syncGuestGpu(inst.effectiveVkIcd(ctx), inst.effectiveZink(ctx), inst, rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), inst.effectiveCompatSandbox(ctx), rootfs);
        for (String spec : inst.effectiveBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
    }

    static void syncAllInstalled(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            syncRuntimeConfig(ctx, inst);
        }
    }

    /** Points the FHS glibc loader at runtime's nix-ld (plus /run/current-system fallback), or glibc ld.so before flake rebuild. */
    static void syncGlibcLoaderLink(File rootfs) {
        String abi = Distro.deviceAbi();
        String linkGuest = "arm64-v8a".equals(abi) ? "/lib/ld-linux-aarch64.so.1"
            : ("x86_64".equals(abi) ? "/lib64/ld-linux-x86-64.so.2" : null);
        if (linkGuest == null) return;
        File link = new File(rootfs, linkGuest.substring(1));
        File nixLdBin = AppCatalog.resolveGuestPath(rootfs, Distro.NIX_LD_BIN);
        File nixLdSo = AppCatalog.resolveGuestPath(rootfs, Distro.NIX_LD_DIR + "/lib/ld.so");
        if (nixLdBin != null && nixLdBin.isFile() && nixLdSo != null && nixLdSo.isFile()) {
            if (!Distro.NIX_LD_BIN.equals(Distro.readlinkOrNull(link))) Distro.replaceSymlink(link, Distro.NIX_LD_BIN);
            File fallback = new File(rootfs, Distro.NIX_LD_LINK.substring(1));
            if (!Distro.NIX_LD_DIR.equals(Distro.readlinkOrNull(fallback))) Distro.replaceSymlink(fallback, Distro.NIX_LD_DIR);
            return;
        }
        String base = linkGuest.substring(linkGuest.lastIndexOf('/') + 1);
        byte[] buf = new byte[8192];
        for (String cand : GLIBC_PROBE_BINS) {
            File bin = AppCatalog.resolveGuestPath(rootfs, cand);
            if (bin == null || !bin.isFile()) continue;
            int n = 0;
            try (InputStream in = new FileInputStream(bin)) {
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            } catch (Throwable ignored) {
                continue;
            }
            String interp = MirrorLogic.readElf64Interp(buf, n);
            if (!interp.startsWith("/nix/store/") || !interp.endsWith("/" + base)) continue;
            File target = AppCatalog.resolveGuestPath(rootfs, interp);
            if (target == null || !target.isFile()) continue;
            if (interp.equals(Distro.readlinkOrNull(link))) return;
            Distro.replaceSymlink(link, interp);
            return;
        }
    }

    /** Aligns /usr/bin/ldd and /bin/sh to Nix glibc runtime tools with automatic Stage-0 Alpine fallbacks. */
    static void syncGlibcToolsLinks(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        syncRuntimeToolLink(rootfs, "/usr/bin/ldd", Distro.RUNTIME_STATE + "/bin/ldd",
            MirrorLogic.muslLoaderForAbi(Distro.deviceAbi()));
        syncRuntimeToolLink(rootfs, "/bin/sh", Distro.RUNTIME_STATE + "/bin/bash", "/bin/busybox");
    }

    private static void syncRuntimeToolLink(File rootfs, String guestLinkPath,
                                            String runtimeTarget, String fallbackTarget) {
        File link = new File(rootfs, guestLinkPath.substring(1));
        boolean linkExists = false;
        String currentTarget = null;
        try {
            int mode = Os.lstat(link.getPath()).st_mode;
            linkExists = true;
            if (OsConstants.S_ISLNK(mode)) {
                currentTarget = Distro.readlinkOrNull(link);
            } else if (!OsConstants.S_ISREG(mode)) {
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        } catch (Throwable t) {
            return;
        }
        File rtFile = AppCatalog.resolveGuestPath(rootfs, runtimeTarget);
        boolean hasRuntimeTool = rtFile != null && rtFile.isFile();
        boolean currentBroken = false;
        if (!hasRuntimeTool && currentTarget != null) {
            File curResolved = AppCatalog.resolveGuestPath(rootfs, guestLinkPath);
            currentBroken = curResolved == null || !curResolved.isFile();
        }
        boolean hasFallback = false;
        if (!hasRuntimeTool && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            File fbFile = AppCatalog.resolveGuestPath(rootfs, fallbackTarget);
            hasFallback = fbFile != null && fbFile.isFile();
        }
        String action = MirrorLogic.chooseRuntimeToolLink(
            hasRuntimeTool, runtimeTarget, Distro.RUNTIME_STATE + "/",
            linkExists, currentTarget, currentBroken,
            hasFallback, fallbackTarget);
        if (action == null) return;
        if (action.isEmpty()) {
            Distro.removeIfFileOrSymlink(link);
        } else {
            Distro.replaceFileWithSymlinkAtomic(link, action);
        }
    }

    private static void syncOpenGlDriverLink(File rootfs) {
        try {
            File target = AppCatalog.resolveGuestPath(rootfs, Distro.OPENGL_DRIVER_STATE);
            if (target == null || !target.exists()) return;
            File link = new File(rootfs, Distro.OPENGL_DRIVER_LINK.substring(1));
            try {
                Os.lstat(link.getPath());
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            Os.symlink(Distro.OPENGL_DRIVER_STATE, link.getPath());
        } catch (Throwable ignored) {}
    }

    /**
     * Validates or creates the single non-root user entry mapped to the host Android UID/GID
     * (no password; returns {@code false} if {@code username} is invalid or collides in passwd/group).
     */
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        if (username == null || username.isEmpty()) return true;
        String clean = DesktopLogic.sanitizeUsername(username);
        if (clean.isEmpty()) return false;
        try {
            File etc = new File(rootfs, "etc");
            File passwdFile = new File(etc, "passwd");
            File groupFile = new File(etc, "group");
            String curPasswd = passwdFile.isFile()
                ? new String(Files.readAllBytes(passwdFile.toPath()), StandardCharsets.UTF_8) : "";
            String curGroup = groupFile.isFile()
                ? new String(Files.readAllBytes(groupFile.toPath()), StandardCharsets.UTF_8) : "";
            int uid = Os.getuid();
            int gid = Os.getgid();
            String safeShell = (shell != null && shell.startsWith("/") && shell.indexOf(':') < 0
                && shell.indexOf('\n') < 0 && shell.indexOf('\r') < 0) ? shell : "/bin/sh";
            String newPasswd = DesktopLogic.upsertIdEntry(curPasswd, clean, uid,
                clean + ":x:" + uid + ":" + gid + "::/home/" + clean + ":" + safeShell);
            String newGroup = DesktopLogic.upsertIdEntry(curGroup, clean, gid,
                clean + ":x:" + gid + ":");
            if (newPasswd == null || newGroup == null) return false;
            if (!write) return true;
            etc.mkdirs();
            Distro.writeTextIfChanged(passwdFile, newPasswd);
            Distro.writeTextIfChanged(groupFile, newGroup);
            try {
                Os.chmod(passwdFile.getPath(), 0644);
                Os.chmod(groupFile.getPath(), 0644);
            } catch (Throwable ignored) {}
            /* Keep /root traversable so non-root tools reading /root/.local/state/oronix ignore Alpine's 0700 mode. */
            File rootDir = new File(rootfs, "root");
            if (rootDir.isDirectory()) {
                try { Os.chmod(rootDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            File homeBase = new File(rootfs, "home");
            File home = new File(homeBase, clean);
            home.mkdirs();
            try {
                Os.chmod(homeBase.getPath(), 0755);
                Os.chmod(home.getPath(), 0755);
            } catch (Throwable ignored) {}
            File bashrc = new File(home, ".bashrc");
            if (!bashrc.exists()) {
                Distro.writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[\\u@nix \\w]$ '\n");
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void syncGuestBaseFiles(File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                Distro.writeTextIfChanged(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            File fontsDir = new File(etc, "fonts");
            if (!Distro.isSymlink(fontsDir)) {
                fontsDir.mkdirs();
                Distro.writeTextIfChanged(new File(fontsDir, "oronix-fonts.conf"), DEFAULT_FONTS_CONF_XML);
            }
            syncGuestOsRelease(rootfs, etc);
            syncApplicationsMenu(rootfs, etc);
            syncDbusSessionConf(rootfs, etc);
            syncAlsaConf(rootfs, etc);
        } catch (Throwable ignored) {}
    }

    private static void syncGuestOsRelease(File rootfs, File etc) {
        try {
            File osRelease = new File(etc, "os-release");
            byte[] want = MirrorLogic.GUEST_OS_RELEASE.getBytes(StandardCharsets.UTF_8);
            boolean existsReg = false;
            boolean skipWrite = false;
            int existingMode = -1;
            long existingSize = -1L;
            try {
                StructStat st = Os.lstat(osRelease.getPath());
                if (OsConstants.S_ISREG(st.st_mode)) {
                    existsReg = true;
                    existingMode = st.st_mode & 0777;
                    existingSize = st.st_size;
                } else if (!OsConstants.S_ISLNK(st.st_mode)) {
                    skipWrite = true;
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) skipWrite = true;
            }
            if (!skipWrite) {
                boolean unchanged = false;
                if (existsReg && existingSize == want.length) {
                    byte[] cur = Files.readAllBytes(osRelease.toPath());
                    unchanged = java.util.Arrays.equals(cur, want);
                }
                if (unchanged) {
                    if (existingMode != 0644) {
                        try { Os.chmod(osRelease.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                } else {
                    File tmp = new File(etc, ".os-release.oronix."
                        + Distro.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
                    boolean created = false;
                    try {
                        try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                            created = true;
                            out.write(want);
                        }
                        try { Os.chmod(tmp.getPath(), 0644); } catch (Throwable ignored) {}
                        Os.rename(tmp.getPath(), osRelease.getPath());
                    } catch (Throwable ignored) {
                        if (created) Distro.removeIfFileOrSymlink(tmp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        Distro.removeIfFileOrSymlink(new File(etc, "alpine-release"));
        File usr = new File(rootfs, "usr");
        File usrLib = new File(usr, "lib");
        if (!Distro.isSymlink(usr) && !Distro.isSymlink(usrLib)) {
            Distro.removeIfFileOrSymlink(new File(usrLib, "os-release"));
        }
    }

    private static void syncApplicationsMenu(File rootfs, File etc) {
        try {
            File xdgDir = new File(etc, "xdg");
            if (Distro.isSymlink(xdgDir) || (xdgDir.exists() && !xdgDir.isDirectory())) return;
            File menusDir = new File(xdgDir, "menus");
            if (Distro.isSymlink(menusDir) || (menusDir.exists() && !menusDir.isDirectory())) return;
            File menuFile = new File(menusDir, "applications.menu");
            String existing = null;
            if (Distro.existsLstat(menuFile)) {
                if (Distro.isSymlink(menuFile) || !menuFile.isFile() || menuFile.length() > 65536) return;
                existing = new String(Files.readAllBytes(menuFile.toPath()), StandardCharsets.UTF_8);
            }
            if (!DesktopLogic.shouldWriteManagedFile(
                    existing, DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML, DesktopLogic.MANAGED_MENU_MARKER)) {
                return;
            }
            if (!xdgDir.exists()) {
                xdgDir.mkdirs();
                try { Os.chmod(xdgDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            if (!menusDir.exists()) {
                menusDir.mkdirs();
                try { Os.chmod(menusDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            Distro.writeTextIfChanged(menuFile, DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML);
            try { Os.chmod(menuFile.getPath(), 0644); } catch (Throwable ignored) {}
            /* KSycocaPrivate::needsRebuild() does not notice newly added menus, so drop stale caches. */
            invalidateKsycocaCaches(rootfs);
        } catch (Throwable ignored) {}
    }

    private static void invalidateKsycocaCaches(File rootfs) {
        File rootDir = new File(rootfs, "root");
        if (!Distro.isSymlink(rootDir) && rootDir.isDirectory()) {
            deleteKsycocaInCacheDir(new File(rootDir, ".cache"));
        }
        File homeDir = new File(rootfs, "home");
        if (Distro.isSymlink(homeDir) || !homeDir.isDirectory()) return;
        File[] users = homeDir.listFiles();
        if (users == null) return;
        for (File userDir : users) {
            if (userDir == null || Distro.isSymlink(userDir) || !userDir.isDirectory()) continue;
            deleteKsycocaInCacheDir(new File(userDir, ".cache"));
        }
    }

    private static void deleteKsycocaInCacheDir(File cacheDir) {
        try {
            if (cacheDir == null || Distro.isSymlink(cacheDir) || !cacheDir.isDirectory()) return;
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File f : entries) {
                try {
                    if (f != null && f.getName().startsWith("ksycoca6_") && !Distro.isSymlink(f) && f.isFile()) {
                        f.delete();
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void syncAlsaConf(File rootfs, File etc) throws IOException {
        String pcmLib = null;
        String ctlLib = null;
        for (String dir : ALSA_PLUGIN_DIR_CANDIDATES) {
            String pcmCand = dir + "/libasound_module_pcm_pulse.so";
            File f = AppCatalog.resolveGuestPath(rootfs, pcmCand);
            if (f != null && f.isFile()) {
                pcmLib = pcmCand;
                String ctlCand = dir + "/libasound_module_ctl_pulse.so";
                File cf = AppCatalog.resolveGuestPath(rootfs, ctlCand);
                if (cf != null && cf.isFile()) ctlLib = ctlCand;
                break;
            }
        }
        if (pcmLib == null) return;
        String conf = MirrorLogic.buildAlsaConf(pcmLib, ctlLib);
        if (conf.isEmpty()) return;
        File dst = new File(etc, "asound.conf");
        if (Distro.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        Distro.writeTextIfChanged(dst, conf);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncDbusSessionConf(File rootfs, File etc) throws IOException {
        File src = null;
        for (String cand : DBUS_CONF_CANDIDATES) {
            File f = AppCatalog.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) { src = f; break; }
        }
        if (src == null) return;
        String raw = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        String stripped = MirrorLogic.stripDbusSelfInclude(raw);
        if (stripped.isEmpty()) return;
        File dbusDir = new File(etc, "dbus-1");
        if (Distro.isSymlink(dbusDir)) {
            try { Os.remove(dbusDir.getPath()); } catch (Throwable ignored) {}
        }
        dbusDir.mkdirs();
        File dst = new File(dbusDir, "session.conf");
        if (Distro.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        Distro.writeTextIfChanged(dst, stripped);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, boolean disableAppSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-compat.sh");
            String body = DesktopLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
            if (!body.isEmpty()) Distro.writeTextIfChanged(pf, body);
            else pf.delete();
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            Distro.writeTextIfChanged(new File(profDir, "oronix-portal.sh"),
                "if [ -x /run/user/0/bin/xdg-open ]; then\n"
                + "  case \":${PATH:-}:\" in\n"
                + "    *:/run/user/0/bin:*) ;;\n"
                + "    *) export PATH=\"/run/user/0/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
                + "  esac\n"
                + "  export BROWSER=\"${BROWSER:-/run/user/0/bin/xdg-open}\"\n"
                + "  if [ ! -e /run/user/0/portal-no-filechooser ]; then\n"
                + "    export GTK_USE_PORTAL=\"${GTK_USE_PORTAL:-1}\"\n"
                + "  fi\n"
                + "fi\n");
        } catch (Throwable ignored) {}
    }

    static void syncPackageMirrors(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        boolean manual = Distro.isManualMirror(ctx, inst);
        MirrorLogic.MirrorSpec m = Distro.effectiveMirror(ctx, inst);
        try {
            if (!manual) {
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                Distro.writeTextIfChanged(new File(nixDir, "nix.conf"), MirrorLogic.buildNixConf(m, Distro.getExtraCaches(ctx)));
            }
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            Distro.writeTextIfChanged(new File(profDir, "zz-oronix-nix.sh"), NIX_PROFILE_SH);
            File bashrc = new File(rootfs, "root/.bashrc");
            if (!bashrc.exists()) {
                Distro.writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestProxy(String p, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "oronix-proxy.sh");
        try {
            if (p == null || p.isEmpty()) {
                pf.delete();
            } else {
                String url = DesktopLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                Distro.writeTextIfChanged(pf,
                    "export http_proxy=" + url + "\n"
                    + "export https_proxy=" + url + "\n"
                    + "export HTTP_PROXY=" + url + "\n"
                    + "export HTTPS_PROXY=" + url + "\n"
                    + "export NO_PROXY='127.0.0.1,localhost'\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestLocale(String lang, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            /* Sorts after Alpine's 20locale.sh so LANG overrides the default C.UTF-8. */
            File pf = new File(profDir, "oronix-locale.sh");
            String body = DesktopLogic.buildLocaleProfile(lang);
            if (body.isEmpty()) {
                body = DesktopLogic.buildDefaultLocaleProfile(Distro.RUNTIME_STATE);
            }
            Distro.writeTextIfChanged(pf, body);
            try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** Aligns guest /usr/share/zoneinfo, /etc/localtime, /etc/timezone, and TZ with Android's current timezone. */
    static void syncGuestTimezone(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        try {
            if (ctx != null) Distro.sharedNixDir(ctx);
            TimeZone tz = TimeZone.getDefault();
            String tzId = DesktopLogic.sanitizeTimezone(tz.getID());
            String zoneinfoGuest = null;
            for (String cand : ZONEINFO_DIR_CANDIDATES) {
                File d = AppCatalog.resolveGuestPath(rootfs, cand);
                if (d != null && d.isDirectory()) {
                    zoneinfoGuest = cand;
                    break;
                }
            }
            File etc = new File(rootfs, "etc");
            File profDir = new File(etc, "profile.d");
            profDir.mkdirs();
            File localtime = new File(etc, "localtime");
            File timezoneFile = new File(etc, "timezone");
            File profFile = new File(profDir, "oronix-tz.sh");

            String effectiveZoneDir = zoneinfoGuest;
            boolean hasZoneFile = false;
            if (zoneinfoGuest != null) {
                if (!"/usr/share/zoneinfo".equals(zoneinfoGuest)) {
                    File usrZone = new File(rootfs, "usr/share/zoneinfo");
                    if (!Distro.existsLstat(usrZone) || Distro.isSymlink(usrZone)) {
                        if (!zoneinfoGuest.equals(Distro.readlinkOrNull(usrZone))) {
                            Distro.replaceSymlink(usrZone, zoneinfoGuest);
                        }
                        effectiveZoneDir = "/usr/share/zoneinfo";
                    }
                }
                if (!tzId.isEmpty()) {
                    File zf = AppCatalog.resolveGuestPath(rootfs, zoneinfoGuest + "/" + tzId);
                    hasZoneFile = zf != null && zf.isFile();
                }
            }

            if (hasZoneFile) {
                String ltTarget = effectiveZoneDir + "/" + tzId;
                if (!ltTarget.equals(Distro.readlinkOrNull(localtime))) {
                    Distro.replaceSymlink(localtime, ltTarget);
                }
                Distro.writeTextIfChanged(timezoneFile, tzId + "\n");
                try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                String body = DesktopLogic.buildTimezoneProfile(tzId, effectiveZoneDir);
                if (!body.isEmpty()) {
                    Distro.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            } else {
                if (Distro.isSymlink(localtime)) {
                    try { Os.remove(localtime.getPath()); } catch (Throwable ignored) {}
                }
                if (!tzId.isEmpty()) {
                    Distro.writeTextIfChanged(timezoneFile, tzId + "\n");
                    try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
                String posix = DesktopLogic.posixTzForOffsetMs(tz.getOffset(System.currentTimeMillis()));
                String body = DesktopLogic.buildTimezoneProfile(posix, "");
                if (!body.isEmpty()) {
                    Distro.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String rawIcd, boolean zink, Instance inst, File rootfs) {
        String normIcd = DesktopLogic.normalizeVkIcdSpec(rawIcd);
        String icd = normIcd != null ? normIcd : "";

        /* 1. Login profile (/etc/profile.d/oronix-gpu.sh) — only layer exporting LD_PRELOAD / Zink. */
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-gpu.sh");
            if (icd.isEmpty()) {
                Distro.removeIfFileOrSymlink(pf);
            } else {
                boolean hasEglVendor = false;
                boolean hasDriDir = false;
                if (zink) {
                    File eglVendor = AppCatalog.resolveGuestPath(rootfs, Distro.EGL_MESA_VENDOR);
                    hasEglVendor = eglVendor != null && eglVendor.isFile();
                    File driDir = AppCatalog.resolveGuestPath(rootfs, Distro.DRI_DRIVERS_DIR);
                    hasDriDir = driDir != null && driDir.isDirectory();
                }
                String body = DesktopLogic.buildGpuProfile(icd, zink, hasEglVendor, hasDriDir);
                if (!body.isEmpty()) {
                    Distro.writeTextIfChanged(pf, body);
                    try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
                } else {
                    Distro.removeIfFileOrSymlink(pf);
                }
            }
        } catch (Throwable ignored) {}

        /* 2. Host-side spawn hint (<rootfs>/etc/oronix/vk-icd) read by ptybridge before fork(). */
        try {
            File oronixDir = new File(rootfs, "etc/oronix");
            File vkIcdFile = new File(oronixDir, "vk-icd");
            if (icd.isEmpty()) {
                Distro.removeIfFileOrSymlink(vkIcdFile);
            } else if (!Distro.isSymlink(oronixDir) && (!oronixDir.exists() || oronixDir.isDirectory())) {
                if (!oronixDir.exists()) {
                    oronixDir.mkdirs();
                    try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
                }
                if (Distro.isSymlink(vkIcdFile)) Distro.removeIfFileOrSymlink(vkIcdFile);
                Distro.writeTextIfChanged(vkIcdFile, icd + "\n");
                try { Os.chmod(vkIcdFile.getPath(), 0644); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        /* 3. System Vulkan ICD symlinks (<rootfs>/etc/vulkan/icd.d/00-oronix-<idx>.json). */
        try {
            File vkDir = new File(rootfs, "etc/vulkan");
            File icdDir = new File(vkDir, "icd.d");
            if (!Distro.isSymlink(vkDir) && (!vkDir.exists() || vkDir.isDirectory())
                    && !Distro.isSymlink(icdDir) && (!icdDir.exists() || icdDir.isDirectory())) {
                Set<String> keep = new HashSet<>();
                if (!icd.isEmpty()) {
                    if (!vkDir.exists()) {
                        vkDir.mkdirs();
                        try { Os.chmod(vkDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    if (!icdDir.exists()) {
                        icdDir.mkdirs();
                        try { Os.chmod(icdDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    String[] parts = icd.split(":");
                    int idx = 0;
                    for (String part : parts) {
                        if (part.isEmpty() || !part.startsWith("/")) continue;
                        String name = "00-oronix-" + idx + ".json";
                        idx++;
                        keep.add(name);
                        File link = new File(icdDir, name);
                        if (!Distro.existsLstat(link)) {
                            Distro.replaceSymlink(link, part);
                        } else if (Distro.isSymlink(link) && !part.equals(Distro.readlinkOrNull(link))) {
                            Distro.replaceSymlink(link, part);
                        }
                    }
                }
                if (icdDir.isDirectory() && !Distro.isSymlink(icdDir)) {
                    File[] entries = icdDir.listFiles();
                    if (entries != null) {
                        for (File e : entries) {
                            String n = e.getName();
                            if (n.startsWith("00-oronix-") && n.endsWith(".json")
                                    && !keep.contains(n) && Distro.isSymlink(e)) {
                                try { Os.remove(e.getPath()); } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 4. OpenSSH drop-in (<rootfs>/etc/ssh/sshd_config.d/90-oronix.conf), zero LD_PRELOAD/Zink. */
        try {
            File sshDir = new File(rootfs, "etc/ssh");
            File sshdDropIn = new File(sshDir, "sshd_config.d");
            if (!Distro.isSymlink(sshDir) && (!sshDir.exists() || sshDir.isDirectory())
                    && !Distro.isSymlink(sshdDropIn) && (!sshdDropIn.exists() || sshdDropIn.isDirectory())) {
                File confFile = new File(sshdDropIn, "90-oronix.conf");
                String existing = null;
                boolean canCheck = true;
                if (Distro.existsLstat(confFile)) {
                    if (Distro.isSymlink(confFile) || !confFile.isFile() || confFile.length() > 65536) {
                        canCheck = false;
                    } else {
                        existing = new String(Files.readAllBytes(confFile.toPath()), StandardCharsets.UTF_8);
                    }
                }
                if (canCheck) {
                    String home = inst != null ? inst.effectiveHome() : "/root";
                    String desired = DesktopLogic.buildSshdGpuConf(icd, home);
                    if (DesktopLogic.shouldWriteManagedFile(existing, desired, DesktopLogic.MANAGED_SH_MARKER)) {
                        if (!sshDir.exists()) {
                            sshDir.mkdirs();
                            try { Os.chmod(sshDir.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        if (!sshdDropIn.exists()) {
                            sshdDropIn.mkdirs();
                            try { Os.chmod(sshdDropIn.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        Distro.writeTextIfChanged(confFile, desired);
                        try { Os.chmod(confFile.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 5. Managed block inside <rootfs>/etc/environment, zero LD_PRELOAD/Zink. */
        try {
            File etc = new File(rootfs, "etc");
            File envFile = new File(etc, "environment");
            if (!Distro.isSymlink(envFile)) {
                boolean exists = Distro.existsLstat(envFile);
                if (!exists || (envFile.isFile() && envFile.length() <= 65536)) {
                    String existing = exists
                        ? new String(Files.readAllBytes(envFile.toPath()), StandardCharsets.UTF_8) : "";
                    String updated = DesktopLogic.updateManagedEnvBlock(existing, icd);
                    if ((exists && !updated.equals(existing)) || (!exists && !updated.isEmpty())) {
                        etc.mkdirs();
                        Distro.writeTextIfChanged(envFile, updated);
                        try { Os.chmod(envFile.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncResolvConf(Context ctx, File rootfs) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                LinkProperties lp = net != null ? cm.getLinkProperties(net) : null;
                if (lp != null) {
                    for (InetAddress addr : lp.getDnsServers()) {
                        if (addr instanceof Inet4Address) {
                            sb.append("nameserver ").append(addr.getHostAddress()).append('\n');
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (sb.length() == 0) sb.append("nameserver 223.5.5.5\nnameserver 8.8.8.8\n");
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File rc = new File(etc, "resolv.conf");
            if (Distro.isSymlink(rc)) {
                try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            }
            Distro.writeTextIfChanged(rc, sb.toString());
        } catch (Throwable ignored) {}
    }
}
