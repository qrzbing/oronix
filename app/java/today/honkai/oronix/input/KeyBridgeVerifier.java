package today.honkai.oronix.input;

import android.content.Context;
import today.honkai.oronix.core.CompanionPackageVerifier;

/**
 * Mutual UID, package-name, and SHA-256 signing-certificate verifier shared between
 * the main Oronix APK and the standalone KeyBridge companion APK.
 * Delegates all verification checks to {@link CompanionPackageVerifier}.
 */
public final class KeyBridgeVerifier {
    private KeyBridgeVerifier() {}

    public static boolean isPackageInstalled(Context ctx, String pkg) {
        return CompanionPackageVerifier.isPackageInstalled(ctx, pkg);
    }

    public static int getVerifiedPackageUid(Context ctx, String expectedPkg) {
        return CompanionPackageVerifier.getVerifiedPackageUid(ctx, expectedPkg);
    }

    public static boolean verifyInstalledPackage(Context ctx, String expectedPkg) {
        return CompanionPackageVerifier.isApplicationUid(getVerifiedPackageUid(ctx, expectedPkg));
    }

    public static boolean verifyPeer(Context ctx, int callingUid, String expectedPkg) {
        return CompanionPackageVerifier.verifyPeerUid(ctx, callingUid, expectedPkg);
    }
}
