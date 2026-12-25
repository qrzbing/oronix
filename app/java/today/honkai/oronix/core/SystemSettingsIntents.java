package today.honkai.oronix.core;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Android system permission checks and Settings intents (all-files storage access,
 * microphone permission, and battery optimization exemptions), isolating Activity/Toast
 * calls out of core platform logic.
 */
public final class SystemSettingsIntents {
    private SystemSettingsIntents() {}

    public static boolean hasAllFilesAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    public static void openAllFilesAccessSettings(Activity act, int legacyReqCode) {
        if (act == null) return;
        String pkg = act.getPackageName();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + pkg)));
                return;
            } catch (Throwable ignored) {}
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                Toast.makeText(act, I18n.t(S.distro_storage_perm_hint), Toast.LENGTH_LONG).show();
                return;
            } catch (Throwable ignored) {}
        } else if (!hasAllFilesAccess(act)) {
            act.requestPermissions(new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, legacyReqCode);
            return;
        }
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg)));
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.distro_storage_perm_open_failed), Toast.LENGTH_LONG).show();
        }
    }

    public static boolean hasRecordAudioPermission(Context ctx) {
        return ctx != null
            && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    public static void openAppDetailsSettings(Activity act) {
        if (act == null) return;
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + act.getPackageName())));
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.common_open_app_settings_failed), Toast.LENGTH_LONG).show();
        }
    }

    public static void openNotificationSettings(Activity act) {
        if (act == null) return;
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
            act.startActivity(i);
            return;
        } catch (Throwable ignored) {}
        openAppDetailsSettings(act);
    }

    public static void openAccessibilitySettings(Activity act) {
        if (act == null) return;
        try {
            act.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        } catch (Throwable ignored) {}
        try {
            act.startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.common_open_app_settings_failed), Toast.LENGTH_LONG).show();
        }
    }

    public static boolean isIgnoringBatteryOptimizations(Context ctx) {
        if (ctx == null) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void openBatteryOptimizationSettings(Activity act) {
        if (act == null) return;
        String pkg = act.getPackageName();
        try {
            act.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + pkg)));
            return;
        } catch (Throwable ignored) {}
        try {
            act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            Toast.makeText(act, I18n.t(S.rel_battery_settings_hint), Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable ignored) {}
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg)));
            Toast.makeText(act, I18n.t(S.rel_battery_app_info_hint), Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.rel_battery_open_failed), Toast.LENGTH_LONG).show();
        }
    }
}
