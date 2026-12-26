package today.honkai.oronix.distro;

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
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.gpu.GuestGpuStore;

/**
 * Stateless guest rootfs projection and {@code /etc} configuration synchronization.
 */
public final class GuestFsSync {
    private static final String[][] STATE_GC_LINKS = {
        { "runtime", "runtime" },
        { "config", "config" },
        { "opengl-driver", "opengl-driver" },
        { "fonts.conf", "fonts-conf" }
    };

    private static final String[] DBUS_CONF_CANDIDATES = {
        "/root/.nix-profile/share/dbus-1/session.conf",
        InstanceProvisioner.RUNTIME_STATE + "/share/dbus-1/session.conf",
        "/nix/var/nix/profiles/default/share/dbus-1/session.conf"
    };

    private static final String[] ALSA_PLUGIN_DIR_CANDIDATES = {
        InstanceProvisioner.RUNTIME_STATE + "/lib/alsa-lib",
        "/root/.nix-profile/lib/alsa-lib",
        "/nix/var/nix/profiles/default/lib/alsa-lib"
    };

    private static final String[] ZONEINFO_DIR_CANDIDATES = {
        InstanceProvisioner.RUNTIME_STATE + "/share/zoneinfo",
        "/root/.nix-profile/share/zoneinfo",
        "/nix/var/nix/profiles/default/share/zoneinfo",
        "/usr/share/zoneinfo"
    };

    private static final String DEFAULT_FONTS_CONF_XML =
        MirrorLogic.buildDefaultFontsConf(InstanceProvisioner.RUNTIME_STATE);

    private static final String NIX_PROFILE_SH =
        "export NIX_REMOTE=\n"
        + "export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export GC_NPROCS=\"${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}\"\n"
        + "_oronix_cfg_dir=\"\"\n"
        + "if [ -n \"${HOME:-}\" ] && [ -d \"$HOME/.local/state/oronix/config\" ]; then\n"
        + "  _oronix_cfg_dir=\"$HOME/.local/state/oronix/config\"\n"
        + "elif [ -d " + InstanceProvisioner.CONFIG_STATE + " ]; then\n"
        + "  _oronix_cfg_dir=" + InstanceProvisioner.CONFIG_STATE + "\n"
        + "fi\n"
        + "if [ -n \"$_oronix_cfg_dir\" ]; then\n"
        + "  export ORONIX_CONFIG_DIR=\"$_oronix_cfg_dir\"\n"
        + "fi\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:" + InstanceProvisioner.RUNTIME_STATE + "/bin:*) ;;\n"
        + "  *) export PATH=\"" + InstanceProvisioner.RUNTIME_STATE + "/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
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
        + "    export XDG_DATA_DIRS=\"/root/.local/share:${_oronix_np_share}:" + InstanceProvisioner.RUNTIME_STATE + "/share:/nix/var/nix/profiles/default/share:/usr/local/share:/usr/share${XDG_DATA_DIRS:+:$XDG_DATA_DIRS}\"\n"
        + "    unset _oronix_np_share _oronix_np_real\n"
        + "    ;;\n"
        + "esac\n"
        + "if [ -n \"$_oronix_cfg_dir\" ] && [ -d \"$_oronix_cfg_dir/xdg\" ]; then\n"
        + "  case \":${XDG_CONFIG_DIRS:-}:\" in\n"
        + "    *:\"$_oronix_cfg_dir/xdg\":*) ;;\n"
        + "    *) export XDG_CONFIG_DIRS=\"$_oronix_cfg_dir/xdg${XDG_CONFIG_DIRS:+:$XDG_CONFIG_DIRS}\" ;;\n"
        + "  esac\n"
        + "fi\n"
        + GuestConfigLogic.buildXdgConfigDirsProfile(InstanceProvisioner.RUNTIME_STATE)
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
        + "for _oronix_gs in /root/.nix-profile/share/gsettings-schemas/*/glib-2.0/schemas " + InstanceProvisioner.RUNTIME_STATE + "/share/gsettings-schemas/*/glib-2.0/schemas; do\n"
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
        + "  if [ -n \"${HOME:-}\" ] && [ -r \"$HOME/.local/state/oronix/fonts.conf\" ]; then\n"
        + "    export FONTCONFIG_FILE=\"$HOME/.local/state/oronix/fonts.conf\"\n"
        + "  elif [ -r " + InstanceProvisioner.STATE_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + InstanceProvisioner.STATE_FONTS_CONF + "\n"
        + "  elif [ -r " + InstanceProvisioner.DEFAULT_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + InstanceProvisioner.DEFAULT_FONTS_CONF + "\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -z \"${LOCALE_ARCHIVE:-}\" ]; then\n"
        + "  if [ -r /root/.nix-profile/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=/root/.nix-profile/lib/locale/locale-archive\n"
        + "  elif [ -r " + InstanceProvisioner.RUNTIME_STATE + "/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=" + InstanceProvisioner.RUNTIME_STATE + "/lib/locale/locale-archive\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -x /root/.nix-profile/bin/bash ]; then\n"
        + "  export SHELL=/root/.nix-profile/bin/bash\n"
        + "elif [ -x " + InstanceProvisioner.RUNTIME_STATE + "/bin/bash ]; then\n"
        + "  export SHELL=" + InstanceProvisioner.RUNTIME_STATE + "/bin/bash\n"
        + "fi\n"
        + "if [ -r " + InstanceProvisioner.NIX_LD_DIR + "/lib/ld.so ]; then\n"
        + "  export NIX_LD=\"${NIX_LD:-" + InstanceProvisioner.NIX_LD_DIR + "/lib/ld.so}\"\n"
        + "  export NIX_LD_LIBRARY_PATH=\"${NIX_LD_LIBRARY_PATH:-" + InstanceProvisioner.NIX_LD_DIR + "/lib}\"\n"
        + "fi\n"
        + "export SDL_JOYSTICK_DISABLE_UDEV=\"${SDL_JOYSTICK_DISABLE_UDEV:-1}\"\n"
        + "export SDL_HINT_HIDAPI_LIBUSB=\"${SDL_HINT_HIDAPI_LIBUSB:-0}\"\n"
        + "export APPIMAGE_EXTRACT_AND_RUN=\"${APPIMAGE_EXTRACT_AND_RUN:-1}\"\n"
        + "_oronix_has_cfg_prof=0\n"
        + "if [ -n \"${ORONIX_CONFIG_DIR:-}\" ] && [ -d \"$ORONIX_CONFIG_DIR/profile.d\" ]; then\n"
        + "  for _oronix_cf in \"$ORONIX_CONFIG_DIR\"/profile.d/*.sh; do\n"
        + "    if [ -r \"$_oronix_cf\" ]; then\n"
        + "      _oronix_has_cfg_prof=1\n"
        + "      . \"$_oronix_cf\"\n"
        + "    fi\n"
        + "  done\n"
        + "  unset _oronix_cf\n"
        + "fi\n"
        + "if [ \"$_oronix_has_cfg_prof\" -eq 0 ]; then\n"
        + "  export GSETTINGS_BACKEND=\"${GSETTINGS_BACKEND:-keyfile}\"\n"
        + "  export GTK_A11Y=\"${GTK_A11Y:-none}\"\n"
        + GuestConfigLogic.buildFallbackUserDirsProfile()
        + "  if [ -f " + GuestConfigLogic.INSTANCE_ENV_PATH + " ] && [ -r " + GuestConfigLogic.INSTANCE_ENV_PATH + " ]; then . " + GuestConfigLogic.INSTANCE_ENV_PATH + "; fi\n"
        + "  if [ -f \"${HOME:-/root}/" + GuestConfigLogic.USER_PROFILE_REL_PATH + "\" ] && [ -r \"${HOME:-/root}/" + GuestConfigLogic.USER_PROFILE_REL_PATH + "\" ]; then . \"${HOME:-/root}/" + GuestConfigLogic.USER_PROFILE_REL_PATH + "\"; fi\n"
        + "fi\n"
        + "unset _oronix_has_cfg_prof _oronix_cfg_dir\n";

    private static final String[] GLIBC_PROBE_BINS = {
        InstanceProvisioner.RUNTIME_STATE + "/bin/bash",
        InstanceProvisioner.RUNTIME_STATE + "/bin/dbus-daemon",
        "/root/.nix-profile/bin/bash",
        "/nix/var/nix/profiles/default/bin/bash"
    };

    private GuestFsSync() {}

    /** Pins per-instance profile and runtime GC roots directly inside shared /nix so cross-instance GC cannot drop them. */
    static void syncInstanceNixLinks(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !SharedNixStore.usesSharedNix(rootfs)) return;
        File shared = SharedNixStore.sharedNixDir(ctx);
        String safeId = SharedNixStore.safeNixId(inst.id);
        /* Resolve effective guest GPU mode and usable zero-Nix pack presence BEFORE acquiring NIX_LOCK.
         * Keep legacy Nix fallback intact if the instance base is missing Option A WSI sentinel libs. */
        String gpuMode = inst.effectiveGuestGpuMode(ctx);
        boolean hasGuestGpuPack = GuestGpuStore.readCurrentPack(ctx) != null
            && GuestGpuStore.checkInstanceWsiLibs(ctx, inst).ready;
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
            File profDirHost = new File(shared, "var/nix/profiles/oronix/" + safeId);
            File gcDirHost = new File(shared, "var/nix/gcroots/oronix/" + safeId);
            profDirHost.mkdirs();
            gcDirHost.mkdirs();

            File globalDefaultGlLink = new File(shared,
                "var/nix/gcroots/oronix/" + NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME);
            String globalDefaultTarget = PosixFs.readlinkOrNull(globalDefaultGlLink);
            String globalSub = NixCommonLogic.isValidStorePath(globalDefaultTarget)
                ? MirrorLogic.mapGuestNixSubpath(globalDefaultTarget) : null;
            boolean hasGlobalDefault = globalSub != null && !globalSub.isEmpty()
                && new File(shared, globalSub).exists();

            boolean prunedLegacyAuto = false;
            String profGuest = MirrorLogic.nixInstanceProfilePath(safeId);
            File rootProf = new File(rootfs, "root/.nix-profile");
            String curProf = PosixFs.readlinkOrNull(rootProf);
            if (MirrorLogic.LEGACY_NIX_PROFILE.equals(curProf)
                    && !PosixFs.existsLstat(new File(profDirHost, "profile"))) {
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
                PosixFs.replaceSymlink(rootProf, profGuest);
            }
            String user = inst.effectiveUsername();
            File userStateDir = null;
            if (!user.isEmpty()) {
                File userHome = new File(rootfs, "home/" + user);
                if (userHome.isDirectory()) {
                    File userProf = new File(userHome, ".nix-profile");
                    if (needsProfileLink(userProf, PosixFs.readlinkOrNull(userProf), profGuest)) {
                        PosixFs.replaceSymlink(userProf, profGuest);
                    }
                    userStateDir = new File(userHome, ".local/state/oronix");
                }
            }

            File stateDir = new File(rootfs, "root/.local/state/oronix");
            for (String[] pair : STATE_GC_LINKS) {
                File stateLink = new File(stateDir, pair[0]);
                File gcLink = new File(gcDirHost, pair[1]);
                String gcGuest = MirrorLogic.nixInstanceGcRootPath(safeId, pair[1]);
                String cur = PosixFs.readlinkOrNull(stateLink);
                boolean hasGc = PosixFs.existsLstat(gcLink);
                if ("opengl-driver".equals(pair[0])
                        && !hasGuestGpuPack
                        && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(gpuMode)
                        && hasGlobalDefault) {
                    /* Read-only legacy fallback when no /run/oronix/gpu pack is installed yet:
                     * keep per-instance gcLink intact (pins stock Mesa); point state link at legacy global default. */
                    if (cur != null && cur.startsWith("/nix/store/")) {
                        if (!hasGc) {
                            PosixFs.replaceSymlink(gcLink, cur);
                            hasGc = true;
                        }
                        prunedLegacyAuto = true;
                    }
                    if (!NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(cur)) {
                        PosixFs.replaceSymlink(stateLink, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH);
                    }
                } else {
                    if (cur != null && cur.startsWith("/nix/store/")) {
                        if (!hasGc) {
                            PosixFs.replaceSymlink(gcLink, cur);
                            hasGc = true;
                        }
                        PosixFs.replaceSymlink(stateLink, gcGuest);
                        prunedLegacyAuto = true;
                    } else if (hasGc && !gcGuest.equals(cur)) {
                        PosixFs.replaceSymlink(stateLink, gcGuest);
                    } else if (!hasGc && (gcGuest.equals(cur)
                            || ("opengl-driver".equals(pair[0])
                                && NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(cur)))) {
                        PosixFs.removeIfFileOrSymlink(stateLink);
                    }
                }
                if (userStateDir != null
                        && ("runtime".equals(pair[0]) || "config".equals(pair[0]) || "fonts.conf".equals(pair[0]))) {
                    File userStateLink = new File(userStateDir, pair[0]);
                    String userCur = PosixFs.readlinkOrNull(userStateLink);
                    if (hasGc) {
                        if (!gcGuest.equals(userCur)) {
                            PosixFs.replaceSymlink(userStateLink, gcGuest);
                        }
                    } else if (gcGuest.equals(userCur)) {
                        PosixFs.removeIfFileOrSymlink(userStateLink);
                    }
                }
            }
            if (prunedLegacyAuto) pruneLegacyAutoGcRoots(shared);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    private static boolean needsProfileLink(File link, String cur, String target) {
        return !PosixFs.existsLstat(link)
            || MirrorLogic.LEGACY_NIX_PROFILE.equals(cur)
            || (cur != null && cur.startsWith(MirrorLogic.NIX_PROFILES_ROOT + "/") && !target.equals(cur));
    }

    private static void pruneLegacyAutoGcRoots(File shared) {
        File autoDir = new File(shared, "var/nix/gcroots/auto");
        File[] entries = autoDir.listFiles();
        if (entries == null) return;
        for (File e : entries) {
            String t = PosixFs.readlinkOrNull(e);
            if (t != null && (t.startsWith("/root/.local/state/oronix/")
                    || t.startsWith("/nix/var/nix/profiles/per-user/root/"))) {
                e.delete();
            }
        }
    }

    public static void syncRuntimeConfig(Context ctx, Instance inst) {
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        SharedNixStore.ensureSharedNix(ctx);
        syncGuestUser(rootfs, inst.effectiveUsername(), inst.shell, true);
        syncInstanceNixLinks(ctx, inst);
        syncResolvConf(ctx, rootfs);
        syncOpenGlDriverLink(rootfs);
        syncGlibcLoaderLink(rootfs);
        syncGlibcToolsLinks(rootfs);
        syncGuestBaseFiles(rootfs);
        syncPackageMirrors(ctx, inst);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestLocale(inst.effectiveLang(ctx), rootfs);
        syncGuestTimezone(ctx, rootfs);
        Instance.EffectiveVkIcd vk = inst.resolveEffectiveVkIcd(ctx);
        syncGuestGpu(vk.path, vk.custom, inst.effectiveZink(ctx), vk.guestEnv, inst, rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), inst.effectiveCompatSandbox(ctx), rootfs);
        syncInstanceEnv(inst.extraEnv, rootfs);
        for (String spec : inst.effectiveBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
        if (inst.sharedSsh) {
            InstanceProvisioner.sharedSshBindSpec(ctx, inst);
        }
    }

    public static void syncAllInstalled(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            syncRuntimeConfig(ctx, inst);
        }
    }

    /** Points the FHS glibc loader at runtime's nix-ld (plus /run/current-system fallback), or glibc ld.so before flake rebuild. */
    static void syncGlibcLoaderLink(File rootfs) {
        String abi = InstanceProvisioner.deviceAbi();
        String linkGuest = "arm64-v8a".equals(abi) ? "/lib/ld-linux-aarch64.so.1"
            : ("x86_64".equals(abi) ? "/lib64/ld-linux-x86-64.so.2" : null);
        if (linkGuest == null) return;
        File link = new File(rootfs, linkGuest.substring(1));
        File nixLdBin = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.NIX_LD_BIN);
        File nixLdSo = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.NIX_LD_DIR + "/lib/ld.so");
        if (nixLdBin != null && nixLdBin.isFile() && nixLdSo != null && nixLdSo.isFile()) {
            if (!InstanceProvisioner.NIX_LD_BIN.equals(PosixFs.readlinkOrNull(link))) PosixFs.replaceSymlink(link, InstanceProvisioner.NIX_LD_BIN);
            File fallback = new File(rootfs, InstanceProvisioner.NIX_LD_LINK.substring(1));
            if (!InstanceProvisioner.NIX_LD_DIR.equals(PosixFs.readlinkOrNull(fallback))) PosixFs.replaceSymlink(fallback, InstanceProvisioner.NIX_LD_DIR);
            return;
        }
        String base = linkGuest.substring(linkGuest.lastIndexOf('/') + 1);
        byte[] buf = new byte[8192];
        for (String cand : GLIBC_PROBE_BINS) {
            File bin = GuestPathResolver.resolveGuestPath(rootfs, cand);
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
            File target = GuestPathResolver.resolveGuestPath(rootfs, interp);
            if (target == null || !target.isFile()) continue;
            if (interp.equals(PosixFs.readlinkOrNull(link))) return;
            PosixFs.replaceSymlink(link, interp);
            return;
        }
    }

    /** Aligns /usr/bin/ldd and /bin/sh to Nix glibc runtime tools with automatic Stage-0 Alpine fallbacks. */
    static void syncGlibcToolsLinks(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        syncRuntimeToolLink(rootfs, "/usr/bin/ldd", InstanceProvisioner.RUNTIME_STATE + "/bin/ldd",
            MirrorLogic.muslLoaderForAbi(InstanceProvisioner.deviceAbi()));
        syncRuntimeToolLink(rootfs, "/bin/sh", InstanceProvisioner.RUNTIME_STATE + "/bin/bash", "/bin/busybox");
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
                currentTarget = PosixFs.readlinkOrNull(link);
            } else if (!OsConstants.S_ISREG(mode)) {
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        } catch (Throwable t) {
            return;
        }
        File rtFile = GuestPathResolver.resolveGuestPath(rootfs, runtimeTarget);
        boolean hasRuntimeTool = rtFile != null && rtFile.isFile();
        boolean currentBroken = false;
        if (!hasRuntimeTool && currentTarget != null) {
            File curResolved = GuestPathResolver.resolveGuestPath(rootfs, guestLinkPath);
            currentBroken = curResolved == null || !curResolved.isFile();
        }
        boolean hasFallback = false;
        if (!hasRuntimeTool && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            File fbFile = GuestPathResolver.resolveGuestPath(rootfs, fallbackTarget);
            hasFallback = fbFile != null && fbFile.isFile();
        }
        String action = MirrorLogic.chooseRuntimeToolLink(
            hasRuntimeTool, runtimeTarget, InstanceProvisioner.RUNTIME_STATE + "/",
            linkExists, currentTarget, currentBroken,
            hasFallback, fallbackTarget);
        if (action == null) return;
        if (action.isEmpty()) {
            PosixFs.removeIfFileOrSymlink(link);
        } else {
            PosixFs.replaceFileWithSymlinkAtomic(link, action);
        }
    }

    private static void syncOpenGlDriverLink(File rootfs) {
        try {
            File link = new File(rootfs, InstanceProvisioner.OPENGL_DRIVER_LINK.substring(1));
            File target = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.OPENGL_DRIVER_STATE);
            if (target == null || !target.exists()) {
                if (InstanceProvisioner.OPENGL_DRIVER_STATE.equals(PosixFs.readlinkOrNull(link))) {
                    PosixFs.removeIfFileOrSymlink(link);
                }
                return;
            }
            try {
                Os.lstat(link.getPath());
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            Os.symlink(InstanceProvisioner.OPENGL_DRIVER_STATE, link.getPath());
        } catch (Throwable ignored) {}
    }

    /**
     * Validates or creates the single non-root user entry mapped to the host Android UID/GID
     * (no password; returns {@code false} if {@code username} is invalid or collides in passwd/group).
     */
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        if (username == null || username.isEmpty()) return true;
        String clean = GuestConfigLogic.sanitizeUsername(username);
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
            String newPasswd = GuestConfigLogic.upsertIdEntry(curPasswd, clean, uid,
                clean + ":x:" + uid + ":" + gid + "::/home/" + clean + ":" + safeShell);
            String newGroup = GuestConfigLogic.upsertIdEntry(curGroup, clean, gid,
                clean + ":x:" + gid + ":");
            if (newPasswd == null || newGroup == null) return false;
            if (!write) return true;
            etc.mkdirs();
            PosixFs.writeTextIfChanged(passwdFile, newPasswd);
            PosixFs.writeTextIfChanged(groupFile, newGroup);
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
                PosixFs.writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[\\u@nix \\w]$ '\n");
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
                PosixFs.writeTextIfChanged(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            File fontsDir = new File(etc, "fonts");
            if (!PosixFs.isSymlink(fontsDir)) {
                fontsDir.mkdirs();
                PosixFs.writeTextIfChanged(new File(fontsDir, "oronix-fonts.conf"), DEFAULT_FONTS_CONF_XML);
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
                        + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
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
                        if (created) PosixFs.removeIfFileOrSymlink(tmp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        PosixFs.removeIfFileOrSymlink(new File(etc, "alpine-release"));
        File usr = new File(rootfs, "usr");
        File usrLib = new File(usr, "lib");
        if (!PosixFs.isSymlink(usr) && !PosixFs.isSymlink(usrLib)) {
            PosixFs.removeIfFileOrSymlink(new File(usrLib, "os-release"));
        }
    }

    private static void syncApplicationsMenu(File rootfs, File etc) {
        try {
            File xdgDir = new File(etc, "xdg");
            if (PosixFs.isSymlink(xdgDir) || (xdgDir.exists() && !xdgDir.isDirectory())) return;
            File menusDir = new File(xdgDir, "menus");
            if (PosixFs.isSymlink(menusDir) || (menusDir.exists() && !menusDir.isDirectory())) return;
            File menuFile = new File(menusDir, "applications.menu");
            String existing = null;
            if (PosixFs.existsLstat(menuFile)) {
                if (PosixFs.isSymlink(menuFile) || !menuFile.isFile() || menuFile.length() > 65536) return;
                existing = new String(Files.readAllBytes(menuFile.toPath()), StandardCharsets.UTF_8);
            }
            /* Once managed $GC/config ships xdg/menus/applications.menu, drop our legacy managed /etc copy. */
            File managedCfgMenu = GuestPathResolver.resolveGuestPath(
                rootfs, InstanceProvisioner.CONFIG_STATE + "/xdg/menus/applications.menu");
            if (managedCfgMenu != null && managedCfgMenu.isFile()) {
                if (existing != null && existing.contains(GuestConfigLogic.MANAGED_MENU_MARKER)) {
                    PosixFs.removeIfFileOrSymlink(menuFile);
                    invalidateKsycocaCaches(rootfs);
                }
                return;
            }
            if (!GuestConfigLogic.shouldWriteManagedFile(
                    existing, GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML, GuestConfigLogic.MANAGED_MENU_MARKER)) {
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
            PosixFs.writeTextIfChanged(menuFile, GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML);
            try { Os.chmod(menuFile.getPath(), 0644); } catch (Throwable ignored) {}
            /* KSycocaPrivate::needsRebuild() does not notice newly added menus, so drop stale caches. */
            invalidateKsycocaCaches(rootfs);
        } catch (Throwable ignored) {}
    }

    private static void invalidateKsycocaCaches(File rootfs) {
        File rootDir = new File(rootfs, "root");
        if (!PosixFs.isSymlink(rootDir) && rootDir.isDirectory()) {
            deleteKsycocaInCacheDir(new File(rootDir, ".cache"));
        }
        File homeDir = new File(rootfs, "home");
        if (PosixFs.isSymlink(homeDir) || !homeDir.isDirectory()) return;
        File[] users = homeDir.listFiles();
        if (users == null) return;
        for (File userDir : users) {
            if (userDir == null || PosixFs.isSymlink(userDir) || !userDir.isDirectory()) continue;
            deleteKsycocaInCacheDir(new File(userDir, ".cache"));
        }
    }

    private static void deleteKsycocaInCacheDir(File cacheDir) {
        try {
            if (cacheDir == null || PosixFs.isSymlink(cacheDir) || !cacheDir.isDirectory()) return;
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File f : entries) {
                try {
                    if (f != null && f.getName().startsWith("ksycoca6_") && !PosixFs.isSymlink(f) && f.isFile()) {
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
            File f = GuestPathResolver.resolveGuestPath(rootfs, pcmCand);
            if (f != null && f.isFile()) {
                pcmLib = pcmCand;
                String ctlCand = dir + "/libasound_module_ctl_pulse.so";
                File cf = GuestPathResolver.resolveGuestPath(rootfs, ctlCand);
                if (cf != null && cf.isFile()) ctlLib = ctlCand;
                break;
            }
        }
        if (pcmLib == null) return;
        String conf = MirrorLogic.buildAlsaConf(pcmLib, ctlLib);
        if (conf.isEmpty()) return;
        File dst = new File(etc, "asound.conf");
        if (PosixFs.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        PosixFs.writeTextIfChanged(dst, conf);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncDbusSessionConf(File rootfs, File etc) throws IOException {
        File src = null;
        for (String cand : DBUS_CONF_CANDIDATES) {
            File f = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) { src = f; break; }
        }
        if (src == null) return;
        String raw = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        String stripped = MirrorLogic.stripDbusSelfInclude(raw);
        if (stripped.isEmpty()) return;
        File dbusDir = new File(etc, "dbus-1");
        if (PosixFs.isSymlink(dbusDir)) {
            try { Os.remove(dbusDir.getPath()); } catch (Throwable ignored) {}
        }
        dbusDir.mkdirs();
        File dst = new File(dbusDir, "session.conf");
        if (PosixFs.isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        PosixFs.writeTextIfChanged(dst, stripped);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, boolean disableAppSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-compat.sh");
            String body = GuestConfigLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
            if (!body.isEmpty()) PosixFs.writeTextIfChanged(pf, body);
            else pf.delete();
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            PosixFs.writeTextIfChanged(new File(profDir, "oronix-portal.sh"), GuestConfigLogic.buildPortalProfile());
        } catch (Throwable ignored) {}
    }

    private static void syncInstanceEnv(String extraEnv, File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) return;
            File oronixDir = new File(etc, "oronix");
            if (PosixFs.isSymlink(oronixDir) || (oronixDir.exists() && !oronixDir.isDirectory())) return;
            File dst = new File(oronixDir, "instance-env.sh");
            String script = GuestConfigLogic.renderInstanceEnvScript(extraEnv);
            if (script.isEmpty()) {
                if (PosixFs.existsLstat(dst) && !dst.isDirectory()) {
                    PosixFs.removeIfFileOrSymlink(dst);
                }
                return;
            }
            if (!etc.exists()) {
                etc.mkdirs();
                try { Os.chmod(etc.getPath(), 0755); } catch (Throwable ignored) {}
            }
            if (!oronixDir.exists()) {
                oronixDir.mkdirs();
                try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            byte[] want = script.getBytes(StandardCharsets.UTF_8);
            try {
                StructStat st = Os.lstat(dst.getPath());
                if (OsConstants.S_ISREG(st.st_mode) && st.st_size == want.length) {
                    byte[] cur = Files.readAllBytes(dst.toPath());
                    if (java.util.Arrays.equals(cur, want)) {
                        if ((st.st_mode & 0777) != 0644) {
                            try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
                        }
                        return;
                    }
                } else if (!OsConstants.S_ISREG(st.st_mode) && !OsConstants.S_ISLNK(st.st_mode)) {
                    return;
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            File tmp = new File(oronixDir, ".instance-env.sh.oronix."
                + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
            boolean created = false;
            try {
                try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    created = true;
                    out.write(want);
                }
                try { Os.chmod(tmp.getPath(), 0644); } catch (Throwable ignored) {}
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (Throwable ignored) {
                if (created) PosixFs.removeIfFileOrSymlink(tmp);
            }
        } catch (Throwable ignored) {}
    }

    static void syncPackageMirrors(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        boolean manual = PrefsStore.isManualMirror(ctx, inst);
        MirrorLogic.MirrorSpec m = PrefsStore.effectiveMirror(ctx, inst);
        try {
            if (!manual) {
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                PosixFs.writeTextIfChanged(new File(nixDir, "nix.conf"), MirrorLogic.buildNixConf(m, PrefsStore.getExtraCaches(ctx)));
            }
            syncGuestGithubToken(ctx, rootfs);
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            PosixFs.writeTextIfChanged(new File(profDir, "zz-oronix-nix.sh"), NIX_PROFILE_SH);
            File bashrc = new File(rootfs, "root/.bashrc");
            if (!bashrc.exists()) {
                PosixFs.writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGithubToken(Context ctx, File rootfs) {
        if (ctx == null || rootfs == null || !rootfs.isDirectory()) return;
        try {
            File etc = new File(rootfs, "etc");
            if (PosixFs.isSymlink(etc) || (etc.exists() && !etc.isDirectory())) return;
            File nixDir = new File(etc, "nix");
            if (PosixFs.isSymlink(nixDir) || (nixDir.exists() && !nixDir.isDirectory())) return;
            File tokFile = new File(nixDir, "oronix-access-tokens.conf");
            String body = MirrorLogic.buildNixAccessTokensConf(PrefsStore.getGithubToken(ctx));
            if (body.isEmpty()) {
                PosixFs.removeIfFileOrSymlink(tokFile);
            } else {
                if (!etc.exists()) etc.mkdirs();
                if (!nixDir.exists()) nixDir.mkdirs();
                PosixFs.writePrivateTextIfChanged(tokFile, body, 0600);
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
                String url = GuestConfigLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                PosixFs.writeTextIfChanged(pf,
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
            String body = GuestConfigLogic.buildLocaleProfile(lang);
            if (body.isEmpty()) {
                body = GuestConfigLogic.buildDefaultLocaleProfile(InstanceProvisioner.RUNTIME_STATE);
            }
            PosixFs.writeTextIfChanged(pf, body);
            try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** Aligns guest /usr/share/zoneinfo, /etc/localtime, /etc/timezone, and TZ with Android's current timezone. */
    public static void syncGuestTimezone(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        try {
            if (ctx != null) SharedNixStore.sharedNixDir(ctx);
            TimeZone tz = TimeZone.getDefault();
            String tzId = GuestConfigLogic.sanitizeTimezone(tz.getID());
            String zoneinfoGuest = null;
            for (String cand : ZONEINFO_DIR_CANDIDATES) {
                File d = GuestPathResolver.resolveGuestPath(rootfs, cand);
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
                    if (!PosixFs.existsLstat(usrZone) || PosixFs.isSymlink(usrZone)) {
                        if (!zoneinfoGuest.equals(PosixFs.readlinkOrNull(usrZone))) {
                            PosixFs.replaceSymlink(usrZone, zoneinfoGuest);
                        }
                        effectiveZoneDir = "/usr/share/zoneinfo";
                    }
                }
                if (!tzId.isEmpty()) {
                    File zf = GuestPathResolver.resolveGuestPath(rootfs, zoneinfoGuest + "/" + tzId);
                    hasZoneFile = zf != null && zf.isFile();
                }
            }

            if (hasZoneFile) {
                String ltTarget = effectiveZoneDir + "/" + tzId;
                if (!ltTarget.equals(PosixFs.readlinkOrNull(localtime))) {
                    PosixFs.replaceSymlink(localtime, ltTarget);
                }
                PosixFs.writeTextIfChanged(timezoneFile, tzId + "\n");
                try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                String body = GuestConfigLogic.buildTimezoneProfile(tzId, effectiveZoneDir);
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            } else {
                if (PosixFs.isSymlink(localtime)) {
                    try { Os.remove(localtime.getPath()); } catch (Throwable ignored) {}
                }
                if (!tzId.isEmpty()) {
                    PosixFs.writeTextIfChanged(timezoneFile, tzId + "\n");
                    try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
                String posix = GuestConfigLogic.posixTzForOffsetMs(tz.getOffset(System.currentTimeMillis()));
                String body = GuestConfigLogic.buildTimezoneProfile(posix, "");
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String rawIcd, boolean customIcd, boolean zink,
                                     Map<String, String> extraSafeGpuEnv, Instance inst, File rootfs) {
        String normIcd = GuestConfigLogic.normalizeVkIcdSpec(rawIcd);
        String icd = normIcd != null ? normIcd : "";
        /* Sections 3, 4, and 5 cannot check /run/user/0/wl-dmabuf dynamically, so ONLY populate
         * them for explicit user customIcd; for ALL managed GPU configs pass "" so stale symlinks
         * and managed sshd/environment blocks are actively removed (eliminates Mate 30 wl-dmabuf leak). */
        String ungatedIcd = customIcd ? icd : "";

        /* 1. Login profile (/etc/profile.d/oronix-gpu.sh) — only layer exporting LD_PRELOAD / Zink / quirk env. */
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-gpu.sh");
            if (icd.isEmpty()) {
                PosixFs.removeIfFileOrSymlink(pf);
            } else {
                boolean hasEglVendor = false;
                boolean hasDriDir = false;
                if (zink) {
                    File eglVendor = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.EGL_MESA_VENDOR);
                    hasEglVendor = eglVendor != null && eglVendor.isFile();
                    File driDir = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DRI_DRIVERS_DIR);
                    hasDriDir = driDir != null && driDir.isDirectory();
                }
                String body = GuestConfigLogic.buildGpuProfile(
                    icd, zink, hasEglVendor, hasDriDir, customIcd, extraSafeGpuEnv);
                if (!body.isEmpty()) {
                    PosixFs.writeTextIfChanged(pf, body);
                    try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
                } else {
                    PosixFs.removeIfFileOrSymlink(pf);
                }
            }
        } catch (Throwable ignored) {}

        /* 2. Host-side spawn hint (<rootfs>/etc/oronix/vk-icd + optional vk-icd-custom marker)
         * read by ptybridge before fork(). Managed ICDs are gated on <rtDir>/wl-dmabuf; custom
         * user vkIcd overrides remain active even without wl-dmabuf. */
        try {
            File oronixDir = new File(rootfs, "etc/oronix");
            if (!PosixFs.isSymlink(oronixDir) && (!oronixDir.exists() || oronixDir.isDirectory())) {
                File vkIcdFile = new File(oronixDir, "vk-icd");
                File vkIcdCustomFile = new File(oronixDir, "vk-icd-custom");
                if (icd.isEmpty()) {
                    PosixFs.removeIfFileOrSymlink(vkIcdFile);
                    PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                } else {
                    if (!oronixDir.exists()) {
                        oronixDir.mkdirs();
                        try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    if (PosixFs.isSymlink(vkIcdFile)) PosixFs.removeIfFileOrSymlink(vkIcdFile);
                    PosixFs.writeTextIfChanged(vkIcdFile, icd + "\n");
                    try { Os.chmod(vkIcdFile.getPath(), 0644); } catch (Throwable ignored) {}
                    if (customIcd) {
                        if (PosixFs.isSymlink(vkIcdCustomFile)) PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                        PosixFs.writeTextIfChanged(vkIcdCustomFile, "1\n");
                        try { Os.chmod(vkIcdCustomFile.getPath(), 0644); } catch (Throwable ignored) {}
                    } else {
                        PosixFs.removeIfFileOrSymlink(vkIcdCustomFile);
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 3. System Vulkan ICD symlinks (<rootfs>/etc/vulkan/icd.d/00-oronix-<idx>.json): customIcd only. */
        try {
            File vkDir = new File(rootfs, "etc/vulkan");
            File icdDir = new File(vkDir, "icd.d");
            if (!PosixFs.isSymlink(vkDir) && (!vkDir.exists() || vkDir.isDirectory())
                    && !PosixFs.isSymlink(icdDir) && (!icdDir.exists() || icdDir.isDirectory())) {
                Set<String> keep = new HashSet<>();
                if (!ungatedIcd.isEmpty()) {
                    if (!vkDir.exists()) {
                        vkDir.mkdirs();
                        try { Os.chmod(vkDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    if (!icdDir.exists()) {
                        icdDir.mkdirs();
                        try { Os.chmod(icdDir.getPath(), 0755); } catch (Throwable ignored) {}
                    }
                    String[] parts = ungatedIcd.split(":");
                    int idx = 0;
                    for (String part : parts) {
                        if (part.isEmpty() || !part.startsWith("/")) continue;
                        String name = "00-oronix-" + idx + ".json";
                        idx++;
                        keep.add(name);
                        File link = new File(icdDir, name);
                        if (!PosixFs.existsLstat(link)) {
                            PosixFs.replaceSymlink(link, part);
                        } else if (PosixFs.isSymlink(link) && !part.equals(PosixFs.readlinkOrNull(link))) {
                            PosixFs.replaceSymlink(link, part);
                        }
                    }
                }
                if (icdDir.isDirectory() && !PosixFs.isSymlink(icdDir)) {
                    File[] entries = icdDir.listFiles();
                    if (entries != null) {
                        for (File e : entries) {
                            String n = e.getName();
                            if (n.startsWith("00-oronix-") && n.endsWith(".json")
                                    && !keep.contains(n) && PosixFs.isSymlink(e)) {
                                try { Os.remove(e.getPath()); } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 4. OpenSSH drop-in (<rootfs>/etc/ssh/sshd_config.d/90-oronix.conf), zero LD_PRELOAD/Zink; ICD customIcd only. */
        try {
            File sshDir = new File(rootfs, "etc/ssh");
            File sshdDropIn = new File(sshDir, "sshd_config.d");
            if (!PosixFs.isSymlink(sshDir) && (!sshDir.exists() || sshDir.isDirectory())
                    && !PosixFs.isSymlink(sshdDropIn) && (!sshdDropIn.exists() || sshdDropIn.isDirectory())) {
                File confFile = new File(sshdDropIn, "90-oronix.conf");
                String existing = null;
                boolean canCheck = true;
                if (PosixFs.existsLstat(confFile)) {
                    if (PosixFs.isSymlink(confFile) || !confFile.isFile() || confFile.length() > 65536) {
                        canCheck = false;
                    } else {
                        existing = new String(Files.readAllBytes(confFile.toPath()), StandardCharsets.UTF_8);
                    }
                }
                if (canCheck) {
                    String home = inst != null ? inst.effectiveHome() : "/root";
                    String desired = GuestConfigLogic.buildSshdGpuConf(ungatedIcd, home);
                    if (GuestConfigLogic.shouldWriteManagedFile(existing, desired, GuestConfigLogic.MANAGED_SH_MARKER)) {
                        if (!sshDir.exists()) {
                            sshDir.mkdirs();
                            try { Os.chmod(sshDir.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        if (!sshdDropIn.exists()) {
                            sshdDropIn.mkdirs();
                            try { Os.chmod(sshdDropIn.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        PosixFs.writeTextIfChanged(confFile, desired);
                        try { Os.chmod(confFile.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* 5. Managed block inside <rootfs>/etc/environment, zero LD_PRELOAD/Zink; ICD customIcd only. */
        try {
            File etc = new File(rootfs, "etc");
            File envFile = new File(etc, "environment");
            if (!PosixFs.isSymlink(envFile)) {
                boolean exists = PosixFs.existsLstat(envFile);
                if (!exists || (envFile.isFile() && envFile.length() <= 65536)) {
                    String existing = exists
                        ? new String(Files.readAllBytes(envFile.toPath()), StandardCharsets.UTF_8) : "";
                    String updated = GuestConfigLogic.updateManagedEnvBlock(existing, ungatedIcd);
                    if ((exists && !updated.equals(existing)) || (!exists && !updated.isEmpty())) {
                        etc.mkdirs();
                        PosixFs.writeTextIfChanged(envFile, updated);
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
            if (PosixFs.isSymlink(rc)) {
                try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            }
            PosixFs.writeTextIfChanged(rc, sb.toString());
        } catch (Throwable ignored) {}
    }
}
