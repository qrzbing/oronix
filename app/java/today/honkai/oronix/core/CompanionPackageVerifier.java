package today.honkai.oronix.core;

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
 * Shared same-signature, exclusive-UID, multi-user appId, and single-signer SHA-256
 * companion package verifier used by KeyBridge (including the standalone keybridge APK)
 * and the in-process Oronix Desktop plugin loader.
 */
public final class CompanionPackageVerifier {
    /** Android per-user UID stride ({@code UserHandle.PER_USER_RANGE}). */
    public static final int USER_UID_RANGE = 100_000;

    public enum Status {
        OK,
        INVALID_ARGS,
        NOT_INSTALLED,
        DISABLED,
        UID_INVALID,
        SIGNATURE_MISMATCH
    }

    public static final class VerifiedPackage {
        public final Status status;
        public final String packageName;
        public final int uid;
        public final ApplicationInfo applicationInfo;
        public final PackageInfo packageInfo;
        private final byte[] signerSha256;

        private VerifiedPackage(
                Status status, String packageName, int uid,
                ApplicationInfo applicationInfo, PackageInfo packageInfo, byte[] signerSha256) {
            this.status = status;
            this.packageName = packageName != null ? packageName : "";
            this.uid = uid;
            this.applicationInfo = applicationInfo;
            this.packageInfo = packageInfo;
            this.signerSha256 = signerSha256 != null ? signerSha256.clone() : null;
        }

        public boolean isOk() {
            return status == Status.OK;
        }

        public byte[] signerSha256Copy() {
            return signerSha256 != null ? signerSha256.clone() : null;
        }

        private static VerifiedPackage ok(
                String pkg, int uid, ApplicationInfo ai, PackageInfo pi, byte[] sha256) {
            return new VerifiedPackage(Status.OK, pkg, uid, ai, pi, sha256);
        }

        private static VerifiedPackage fail(
                Status status, String pkg, int uid, ApplicationInfo ai, PackageInfo pi) {
            return new VerifiedPackage(status, pkg, uid, ai, pi, null);
        }
    }

    private CompanionPackageVerifier() {}

    /**
     * Multi-user / work-profile safe application UID check: prevents system UIDs on secondary
     * users (e.g. {@code 1001000}) from passing a naive {@code uid >= FIRST_APPLICATION_UID} check.
     */
    public static boolean isApplicationUid(int uid) {
        return uid >= Process.FIRST_APPLICATION_UID
            && (uid % USER_UID_RANGE) >= Process.FIRST_APPLICATION_UID;
    }

    public static boolean isPackageInstalled(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        final long ident = Binder.clearCallingIdentity();
        try {
            return getApplicationInfoCompat(pm, pkg, 0) != null;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static boolean isPackageEnabled(PackageManager pm, String pkg, ApplicationInfo ai) {
        if (pm == null || pkg == null || pkg.isEmpty() || ai == null || !ai.enabled) {
            return false;
        }
        try {
            int state = pm.getApplicationEnabledSetting(pkg);
            return state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                || state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static VerifiedPackage verifySameSignaturePackage(Context ctx, String expectedPkg) {
        return verifySameSignaturePackage(ctx, expectedPkg, 0, true);
    }

    public static VerifiedPackage verifySameSignaturePackage(
            Context ctx, String expectedPkg, int extraPackageInfoFlags) {
        return verifySameSignaturePackage(ctx, expectedPkg, extraPackageInfoFlags, true);
    }

    public static VerifiedPackage verifySameSignaturePackage(
            Context ctx, String expectedPkg, int extraPackageInfoFlags, boolean requireEnabled) {
        if (ctx == null || expectedPkg == null || expectedPkg.isEmpty()) {
            return VerifiedPackage.fail(Status.INVALID_ARGS, expectedPkg, -1, null, null);
        }
        String selfPkg = ctx.getPackageName();
        if (selfPkg == null || selfPkg.isEmpty() || selfPkg.equals(expectedPkg)) {
            return VerifiedPackage.fail(Status.INVALID_ARGS, expectedPkg, -1, null, null);
        }
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) {
            return VerifiedPackage.fail(Status.INVALID_ARGS, expectedPkg, -1, null, null);
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            return verifySameSignaturePackageLocked(
                pm, selfPkg, expectedPkg, extraPackageInfoFlags, requireEnabled);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    /**
     * Returns the verified exclusive UID of {@code expectedPkg} if it shares our exact single
     * SHA-256 signing certificate and holds a valid exclusive application UID, or {@code -1}.
     */
    public static int getVerifiedPackageUid(Context ctx, String expectedPkg) {
        VerifiedPackage vp = verifySameSignaturePackage(ctx, expectedPkg, 0, false);
        return vp.isOk() ? vp.uid : -1;
    }

    /**
     * Verifies an incoming Binder peer UID against {@code expectedPkg}, enforcing multi-user
     * appId validity, exclusive UID ownership, and single-signer constant-time SHA-256 equality.
     */
    public static boolean verifyPeerUid(Context ctx, int callingUid, String expectedPkg) {
        if (ctx == null || expectedPkg == null || expectedPkg.isEmpty()) return false;
        if (!isApplicationUid(callingUid) || callingUid == Process.myUid()) {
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
            String[] pkgs = getPackagesForUidSafe(pm, callingUid);
            if (pkgs == null || pkgs.length != 1 || !expectedPkg.equals(pkgs[0])) {
                return false;
            }
            VerifiedPackage vp = verifySameSignaturePackageLocked(
                pm, selfPkg, expectedPkg, 0, false);
            return vp.isOk() && vp.uid == callingUid;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static VerifiedPackage verifySameSignaturePackageLocked(
            PackageManager pm, String selfPkg, String expectedPkg,
            int extraPackageInfoFlags, boolean requireEnabled) {
        int flags = PackageManager.GET_SIGNING_CERTIFICATES | extraPackageInfoFlags;
        PackageInfo pi = getPackageInfoCompat(pm, expectedPkg, flags);
        if (pi == null || pi.applicationInfo == null) {
            return VerifiedPackage.fail(Status.NOT_INSTALLED, expectedPkg, -1, null, null);
        }
        ApplicationInfo ai = pi.applicationInfo;
        if (requireEnabled && !isPackageEnabled(pm, expectedPkg, ai)) {
            return VerifiedPackage.fail(Status.DISABLED, expectedPkg, ai.uid, ai, pi);
        }
        if (!isApplicationUid(ai.uid) || ai.uid == Process.myUid()) {
            return VerifiedPackage.fail(Status.UID_INVALID, expectedPkg, ai.uid, ai, pi);
        }
        String[] pkgs = getPackagesForUidSafe(pm, ai.uid);
        if (pkgs == null || pkgs.length != 1 || !expectedPkg.equals(pkgs[0])) {
            return VerifiedPackage.fail(Status.UID_INVALID, expectedPkg, ai.uid, ai, pi);
        }
        byte[] peerDigest = verifySameSingleSigner(pm, selfPkg, expectedPkg, pi);
        if (peerDigest == null) {
            return VerifiedPackage.fail(Status.SIGNATURE_MISMATCH, expectedPkg, ai.uid, ai, pi);
        }
        return VerifiedPackage.ok(expectedPkg, ai.uid, ai, pi, peerDigest);
    }

    private static byte[] verifySameSingleSigner(
            PackageManager pm, String selfPkg, String expectedPkg, PackageInfo peerPi) {
        try {
            if (pm.checkSignatures(selfPkg, expectedPkg) != PackageManager.SIGNATURE_MATCH) {
                return null;
            }
            PackageInfo selfPi = getPackageInfoCompat(
                pm, selfPkg, PackageManager.GET_SIGNING_CERTIFICATES);
            byte[] selfDigest = singleSignerSha256(selfPi);
            byte[] peerDigest = singleSignerSha256(peerPi);
            if (selfDigest == null || peerDigest == null) {
                return null;
            }
            return MessageDigest.isEqual(selfDigest, peerDigest) ? peerDigest : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Extracts the SHA-256 digest of the package's sole APK signer, explicitly rejecting
     * multi-signer packages ({@link SigningInfo#hasMultipleSigners()}).
     */
    public static byte[] singleSignerSha256(PackageInfo pi) {
        if (pi == null) return null;
        SigningInfo signingInfo = pi.signingInfo;
        if (signingInfo == null || signingInfo.hasMultipleSigners()) {
            return null;
        }
        Signature[] signers = signingInfo.getApkContentsSigners();
        if (signers == null || signers.length != 1 || signers[0] == null) {
            return null;
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String[] getPackagesForUidSafe(PackageManager pm, int uid) {
        try {
            return pm.getPackagesForUid(uid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static ApplicationInfo getApplicationInfoCompat(
            PackageManager pm, String pkg, int flags) {
        if (pm == null || pkg == null || pkg.isEmpty()) return null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getApplicationInfo(
                    pkg, PackageManager.ApplicationInfoFlags.of(flags & 0xFFFFFFFFL));
            }
            return getApplicationInfoLegacy(pm, pkg, flags);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static ApplicationInfo getApplicationInfoLegacy(
            PackageManager pm, String pkg, int flags) throws PackageManager.NameNotFoundException {
        return pm.getApplicationInfo(pkg, flags);
    }

    public static PackageInfo getPackageInfoCompat(PackageManager pm, String pkg, int flags) {
        if (pm == null || pkg == null || pkg.isEmpty()) return null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getPackageInfo(
                    pkg, PackageManager.PackageInfoFlags.of(flags & 0xFFFFFFFFL));
            }
            return getPackageInfoLegacy(pm, pkg, flags);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoLegacy(PackageManager pm, String pkg, int flags)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(pkg, flags);
    }
}
