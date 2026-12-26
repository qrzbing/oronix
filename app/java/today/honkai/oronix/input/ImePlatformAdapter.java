package today.honkai.oronix.input;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import java.util.List;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.core.PrefsStore;

/**
 * Thin Android API 29-35 platform adapter for IME visibility, session restarts, and
 * active Android IME label/ID lookup.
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

    static int getImeInsetsBottomPx(View root) {
        if (Build.VERSION.SDK_INT >= 30 && root != null) {
            WindowInsets rw = root.getRootWindowInsets();
            if (rw != null) return Math.max(0, rw.getInsets(WindowInsets.Type.ime()).bottom);
        }
        return 0;
    }

    static String resolveCurrentImeWithSubtype(Context ctx) {
        String label = resolveCurrentImeLabel(ctx);
        if (ctx == null) return label;
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                InputMethodSubtype sub = imm.getCurrentInputMethodSubtype();
                if (sub != null) {
                    String tag = sub.getLanguageTag();
                    if (tag == null || tag.isEmpty()) tag = sub.getMode();
                    if (tag != null && !tag.isEmpty()) {
                        return !label.isEmpty() ? (label + "(" + tag + ")") : tag;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return label;
    }

    static String resolveCurrentImeId(Context ctx) {
        if (ctx == null) return "";
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (Build.VERSION.SDK_INT >= 34 && imm != null) {
                InputMethodInfo cur = imm.getCurrentInputMethodInfo();
                if (cur != null && cur.getId() != null) return cur.getId();
            }
            String id = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            return id != null ? id : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String resolveCurrentImeLabel(Context ctx) {
        if (ctx == null) return "";
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            PackageManager pm = ctx.getPackageManager();
            if (imm == null || pm == null) return "";
            if (Build.VERSION.SDK_INT >= 34) {
                InputMethodInfo cur = imm.getCurrentInputMethodInfo();
                if (cur != null) {
                    CharSequence lbl = cur.loadLabel(pm);
                    if (lbl != null && lbl.length() > 0) return lbl.toString().trim();
                }
            }
            String curId = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (curId != null && !curId.isEmpty()) {
                List<InputMethodInfo> list = imm.getEnabledInputMethodList();
                if (list != null) {
                    for (InputMethodInfo imi : list) {
                        if (imi != null && curId.equals(imi.getId())) {
                            CharSequence lbl = imi.loadLabel(pm);
                            if (lbl != null && lbl.length() > 0) return lbl.toString().trim();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
