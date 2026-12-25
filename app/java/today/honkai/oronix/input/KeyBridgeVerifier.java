package today.honkai.oronix.input;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Process;
import java.security.MessageDigest;

/**
 * Mutual UID, package-name, and SHA-256 signing-certificate verifier shared between
 * the main Oronix APK and the standalone KeyBridge companion APK.
 */
public final class KeyBridgeVerifier {
    private KeyBridgeVerifier() {}

    public static boolean isPackageInstalled(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        final long ident = Binder.clearCallingIdentity();
        try {
            return getApplicationInfoCompat(pm, pkg) != null;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static int getVerifiedPackageUid(Context ctx, String expectedPkg) {
        if (ctx == null || expectedPkg == null || expectedPkg.isEmpty()) return -1;
        String selfPkg = ctx.getPackageName();
        if (selfPkg == null || selfPkg.isEmpty() || selfPkg.equals(expectedPkg)) return -1;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return -1;
        final long ident = Binder.clearCallingIdentity();
        try {
            ApplicationInfo ai = getApplicationInfoCompat(pm, expectedPkg);
            if (ai == null || ai.uid < Process.FIRST_APPLICATION_UID || ai.uid == Process.myUid()) {
                return -1;
            }
            return verifySignatures(pm, selfPkg, expectedPkg) ? ai.uid : -1;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static boolean verifyInstalledPackage(Context ctx, String expectedPkg) {
        return getVerifiedPackageUid(ctx, expectedPkg) >= Process.FIRST_APPLICATION_UID;
    }

    public static boolean verifyPeer(Context ctx, int callingUid, String expectedPkg) {
        if (ctx == null || expectedPkg == null || expectedPkg.isEmpty()) return false;
        if (callingUid < Process.FIRST_APPLICATION_UID || callingUid == Process.myUid()) {
            return false;
        }
        String selfPkg = ctx.getPackageName();
        if (selfPkg == null || selfPkg.isEmpty() || selfPkg.equals(expectedPkg)) {
            return false;
        }
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;

        final long ident = Binder.clearCallingIdentity();
        try {
            String[] pkgs;
            try {
                pkgs = pm.getPackagesForUid(callingUid);
            } catch (Throwable ignored) {
                return false;
            }
            if (pkgs == null || pkgs.length != 1 || !expectedPkg.equals(pkgs[0])) {
                return false;
            }

            ApplicationInfo ai = getApplicationInfoCompat(pm, expectedPkg);
            if (ai == null || ai.uid != callingUid) {
                return false;
            }

            return verifySignatures(pm, selfPkg, expectedPkg);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static boolean verifySignatures(PackageManager pm, String selfPkg, String expectedPkg) {
        try {
            if (pm.checkSignatures(selfPkg, expectedPkg) != PackageManager.SIGNATURE_MATCH) {
                return false;
            }
            byte[] selfDigest = singleSignerSha256(pm, selfPkg);
            byte[] peerDigest = singleSignerSha256(pm, expectedPkg);
            if (selfDigest == null || peerDigest == null) {
                return false;
            }
            return MessageDigest.isEqual(selfDigest, peerDigest);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] singleSignerSha256(PackageManager pm, String pkg) throws Exception {
        PackageInfo pi = getSigningPackageInfoCompat(pm, pkg);
        if (pi == null) return null;
        SigningInfo signingInfo = pi.signingInfo;
        if (signingInfo == null) return null;
        Signature[] signers = signingInfo.getApkContentsSigners();
        if (signers == null || signers.length != 1 || signers[0] == null) {
            return null;
        }
        return MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
    }

    private static ApplicationInfo getApplicationInfoCompat(PackageManager pm, String pkg) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L));
            }
            return getApplicationInfoLegacy(pm, pkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static ApplicationInfo getApplicationInfoLegacy(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        return pm.getApplicationInfo(pkg, 0);
    }

    private static PackageInfo getSigningPackageInfoCompat(PackageManager pm, String pkg) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getPackageInfo(
                    pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
            }
            return getSigningPackageInfoLegacy(pm, pkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getSigningPackageInfoLegacy(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
    }
}
