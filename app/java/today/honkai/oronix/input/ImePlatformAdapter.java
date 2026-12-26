package today.honkai.oronix.input;

import android.content.Context;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.core.PrefsStore;

/**
 * Thin Android API 29-35 platform adapter for IME visibility and session restarts.
 * Keeps API 30+ on a single WindowInsetsController channel (avoiding IMM/InsetsController
 * desync) and isolates API 29 InputMethodManager fallbacks in one place.
 * In Debug builds, respects {@link PrefsStore#getDebugImeApiSim(Context)} so low-API IME
 * behavior (API 29 / 30 / 32) can be exercised on newer Android devices.
 */
final class ImePlatformAdapter {
    private ImePlatformAdapter() {}

    static int effectiveApiLevel(Context ctx) {
        if (!BuildFlags.DEBUG || ctx == null) return Build.VERSION.SDK_INT;
        int sim = PrefsStore.getDebugImeApiSim(ctx);
        return sim > 0 ? Math.min(Build.VERSION.SDK_INT, sim) : Build.VERSION.SDK_INT;
    }

    static void restartInput(InputMethodManager imm, View target) {
        if (imm == null || target == null || target.getWindowToken() == null) return;
        imm.restartInput(target);
    }

    static boolean showSoftIme(InputMethodManager imm, View target) {
        if (target == null || target.getWindowToken() == null) return false;
        if (Build.VERSION.SDK_INT >= 30 && effectiveApiLevel(target.getContext()) >= 30) {
            WindowInsetsController wic = target.getWindowInsetsController();
            if (wic != null) {
                wic.show(WindowInsets.Type.ime());
                return true;
            }
        }
        return imm != null && imm.showSoftInput(target, 0);
    }

    static void hideSoftIme(InputMethodManager imm, View target) {
        if (target == null || target.getWindowToken() == null) return;
        if (Build.VERSION.SDK_INT >= 30 && effectiveApiLevel(target.getContext()) >= 30) {
            WindowInsetsController wic = target.getWindowInsetsController();
            if (wic != null) {
                wic.hide(WindowInsets.Type.ime());
                return;
            }
        }
        if (imm != null) {
            imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
        }
    }

    static boolean isImeInsetsVisible(View root, boolean fallback) {
        if (Build.VERSION.SDK_INT >= 30 && root != null
                && effectiveApiLevel(root.getContext()) >= 30) {
            WindowInsets rw = root.getRootWindowInsets();
            if (rw != null) return rw.isVisible(WindowInsets.Type.ime());
        }
        return fallback;
    }
}
