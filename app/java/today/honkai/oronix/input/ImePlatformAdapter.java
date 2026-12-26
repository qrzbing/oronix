package today.honkai.oronix.input;

import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;

/**
 * Thin Android API 29-35 platform adapter for IME visibility and session restarts.
 * Keeps API 30+ on a single WindowInsetsController channel (avoiding IMM/InsetsController
 * desync) and isolates API 29 InputMethodManager fallbacks in one place.
 */
final class ImePlatformAdapter {
    private ImePlatformAdapter() {}

    static void restartInput(InputMethodManager imm, View target) {
        if (imm == null || target == null || target.getWindowToken() == null) return;
        imm.restartInput(target);
    }

    static boolean showSoftIme(InputMethodManager imm, View target) {
        if (target == null || target.getWindowToken() == null) return false;
        if (Build.VERSION.SDK_INT >= 30) {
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
        if (Build.VERSION.SDK_INT >= 30) {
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
        if (Build.VERSION.SDK_INT >= 30 && root != null) {
            WindowInsets rw = root.getRootWindowInsets();
            if (rw != null) return rw.isVisible(WindowInsets.Type.ime());
        }
        return fallback;
    }
}
