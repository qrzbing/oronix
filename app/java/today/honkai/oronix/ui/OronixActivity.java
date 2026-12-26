package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import today.honkai.oronix.I18n;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.HttpClient;

/**
 * Shared base Activity for standard Oronix screens.
 * Handles theme/palette setup, automatic dark-mode & I18n recreation, Wayland foreground
 * tracking, SubPage horizontal padding refresh, and leak-free progress/cancel teardown.
 */
public abstract class OronixActivity extends Activity {
    private static final String FALLBACK_VERSION = "0.5.10-rc1";

    protected UiKit.Palette p;
    protected int i18nVer;
    protected UiKit.SubPage page;

    private UiKit.ProgressDialog activeProgress;
    private HttpClient.CancelToken activeCancel;
    private boolean waylandForegroundTracked;
    private boolean recreating;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();
    }

    @Override
    protected void onResume() {
        super.onResume();
        recreating = false;
        if (shouldAutoRecreate()) {
            recreating = true;
            recreate();
            return;
        }
        if (tracksWaylandForeground()) {
            WaylandServer.setForeground(this, true);
            waylandForegroundTracked = true;
        }
        onOronixResume();
    }

    @Override
    protected void onPause() {
        onOronixPause();
        if (waylandForegroundTracked) {
            waylandForegroundTracked = false;
            WaylandServer.setForeground(this, false);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissTrackedProgress();
        if (activeCancel != null) {
            activeCancel.cancel();
            activeCancel = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (canAutoRecreate() && (themeOrLangChanged() || needsRecreateOnConfigChange(newConfig))) {
            recreating = true;
            recreate();
            return;
        }
        if (page != null) page.refreshHorizontalPadding();
        onOronixConfigurationChanged(newConfig);
    }

    /** Override to suppress automatic recreate during active async ops or unsaved edits. */
    protected boolean canAutoRecreate() {
        return true;
    }

    /** Override to disable Wayland foreground activity registration on secondary screens. */
    protected boolean tracksWaylandForeground() {
        return true;
    }

    /** Override when layout changes (such as grid column count) require recreating the Activity. */
    protected boolean needsRecreateOnConfigChange(Configuration newConfig) {
        return false;
    }

    protected void onOronixResume() {}
    protected void onOronixPause() {}
    protected void onOronixConfigurationChanged(Configuration newConfig) {}

    protected final UiKit.SubPage initSubPage(String title, String subtitle, boolean allowWide) {
        page = UiKit.subPageScaffold(this, p, title, subtitle, allowWide);
        return page;
    }

    protected final void syncI18nVersion() {
        i18nVer = I18n.version();
    }

    protected final boolean isRecreating() {
        return recreating;
    }

    public final boolean isAlive() {
        return !isFinishing() && !isDestroyed();
    }

    protected final int dp(float v) {
        return UiKit.dp(this, v);
    }

    protected final String appVersionName() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Throwable ignored) {}
        return FALLBACK_VERSION;
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getPackageInfoLegacy(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(getPackageName(), 0);
    }

    private boolean themeOrLangChanged() {
        return p != null && (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer);
    }

    private boolean shouldAutoRecreate() {
        return canAutoRecreate() && themeOrLangChanged();
    }

    void trackProgress(UiKit.ProgressDialog pd) {
        if (activeProgress != null && activeProgress != pd) activeProgress.dismiss();
        activeProgress = pd;
    }

    void clearProgress(UiKit.ProgressDialog pd) {
        if (activeProgress == pd) activeProgress = null;
    }

    void dismissTrackedProgress() {
        if (activeProgress != null) {
            activeProgress.dismiss();
            activeProgress = null;
        }
    }

    protected final boolean hasActiveProgress() {
        return activeProgress != null && activeProgress.isShowing();
    }

    void trackCancel(HttpClient.CancelToken cancel) {
        activeCancel = cancel;
    }

    void clearCancel(HttpClient.CancelToken cancel) {
        if (activeCancel == cancel) activeCancel = null;
    }
}
