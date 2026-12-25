package today.honkai.oronix;

import android.app.Application;
import android.content.res.Configuration;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.SessionManager;

public final class OronixApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        I18nAndroid.init(this);
        ReliabilityMonitor.init(this);
        SharedNixStore.sharedNixDir(this);
        AppCompatStore.ensureLoaded(this);
        SessionManager.cleanupStaleRuntimeDirsAsync(this);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        I18nAndroid.onSystemConfigChanged(this, newConfig);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ReliabilityMonitor.onMemoryTrim(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        ReliabilityMonitor.onMemoryTrim(ReliabilityMonitor.TRIM_COMPLETE);
    }
}
