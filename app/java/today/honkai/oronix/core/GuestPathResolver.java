package today.honkai.oronix.core;

import android.system.Os;
import android.system.OsConstants;
import java.io.File;

/**
 * Low-level safe chroot/rootfs virtual path resolution with shared {@code /nix} mapping and
 * symlink clamping inside the guest rootfs (extracted down from {@link AppCatalog}).
 */
public final class GuestPathResolver {
    private static volatile File sharedNixDir;

    private GuestPathResolver() {}

    public static void setSharedNixDir(File dir) {
        sharedNixDir = dir;
    }

    public static File getSharedNixDir() {
        return sharedNixDir;
    }

    public static File mapGuestPath(File rootfs, File nixDir, String vp) {
        if ("/".equals(vp)) return rootfs;
        if (nixDir != null) {
            String sub = MirrorLogic.mapGuestNixSubpath(vp);
            if (sub != null) return sub.isEmpty() ? nixDir : new File(nixDir, sub);
        }
        return new File(rootfs, vp.substring(1));
    }

    public static String resolveVirtualGuestPath(File rootfs, File nixDir, String vpath) {
        if (rootfs == null || vpath == null || vpath.isEmpty()) return null;
        return GuestConfigLogic.resolveVirtualPath(vpath, vp -> {
            File f = mapGuestPath(rootfs, nixDir, vp);
            try {
                int mode = Os.lstat(f.getPath()).st_mode;
                if (OsConstants.S_ISLNK(mode)) return Os.readlink(f.getPath());
            } catch (Throwable ignored) {}
            return null;
        });
    }

    public static File resolveGuestPath(File rootfs, String vpath) {
        File nixDir = (rootfs != null && new File(rootfs, "nix/var/nix/db").isDirectory()) ? null : sharedNixDir;
        return resolveGuestPath(rootfs, nixDir, vpath);
    }

    static File resolveGuestPath(File rootfs, File nixDir, String vpath) {
        String norm = resolveVirtualGuestPath(rootfs, nixDir, vpath);
        return norm == null ? null : mapGuestPath(rootfs, nixDir, norm);
    }

    public static boolean guestIsFile(File rootfs, File nixDir, String vpath) {
        File f = resolveGuestPath(rootfs, nixDir, vpath);
        return f != null && f.isFile();
    }
}
