package today.honkai.oronix;

import android.app.Application;
import android.content.res.Configuration;

public final class OronixApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        I18nAndroid.init(this);
        Distro.sharedNixDir(this);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        I18nAndroid.onSystemConfigChanged(this, newConfig);
    }
}
