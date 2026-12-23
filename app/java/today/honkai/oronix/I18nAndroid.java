package today.honkai.oronix;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.os.LocaleList;
import java.util.Locale;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.portal.PortalBridge;

/** Android lifecycle bridge for {@link I18n}. */
public final class I18nAndroid {
    private I18nAndroid() {}

    public static void init(Context ctx) {
        Context app = ctx.getApplicationContext();
        AssetManager am = app.getAssets();
        String saved = PrefsStore.getAppLang(app);
        Locale sys = systemLocale(app.getResources().getConfiguration());
        I18n.init(name -> am.open("i18n/" + name), saved, sys);
    }

    public static boolean setAppLang(Context ctx, String tag) {
        Context app = ctx.getApplicationContext();
        String norm = I18n.normalizeConfiguredTag(tag);
        PrefsStore.setAppLang(app, norm);
        Locale sys = systemLocale(app.getResources().getConfiguration());
        boolean changed = I18n.setLanguage(norm, sys);
        if (changed) onEffectiveLanguageChanged(app);
        return changed;
    }

    public static void onSystemConfigChanged(Context ctx, Configuration newConfig) {
        Context app = ctx.getApplicationContext();
        if (I18n.onSystemLocaleChanged(systemLocale(newConfig))) {
            onEffectiveLanguageChanged(app);
        }
    }

    private static void onEffectiveLanguageChanged(Context app) {
        AppCatalog.invalidateAll();
        LinuxService.refreshLocale(app);
        WaylandServer.refreshNotificationChannel(app);
        PortalBridge.refreshNotificationChannel(app);
    }

    public static Locale systemLocale(Configuration cfg) {
        if (cfg != null) {
            LocaleList list = cfg.getLocales();
            if (list != null && !list.isEmpty()) return list.get(0);
        }
        return Locale.getDefault();
    }
}
