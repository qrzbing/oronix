package today.honkai.oronix.template;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/**
 * Persists a single optional remembered configuration sync target (either a persisted Android
 * SAF document URI for Syncthing/Nextcloud/Drive push+pull, or an HTTPS/GitHub URL for pull).
 */
public final class ConfigSyncStore {
    public static final String MODE_NONE = "";
    public static final String MODE_SAF = "saf";
    public static final String MODE_URL = "url";

    private static final String KEY_MODE = "config_sync_mode";
    private static final String KEY_TARGET = "config_sync_target";
    private static final String KEY_LABEL = "config_sync_label";
    private static final String KEY_LAST_MS = "config_sync_last_ms";

    private ConfigSyncStore() {}

    public static final class SyncTarget {
        public final String mode;
        public final String uriOrUrl;
        public final String label;
        public final long lastSyncMs;

        public SyncTarget(String mode, String uriOrUrl, String label, long lastSyncMs) {
            this.mode = mode != null ? mode : MODE_NONE;
            this.uriOrUrl = uriOrUrl != null ? uriOrUrl : "";
            this.label = label != null ? label : "";
            this.lastSyncMs = Math.max(0L, lastSyncMs);
        }

        public boolean isConfigured() {
            return (MODE_SAF.equals(mode) || MODE_URL.equals(mode)) && !uriOrUrl.isEmpty();
        }

        public boolean isSaf() {
            return MODE_SAF.equals(mode) && !uriOrUrl.isEmpty();
        }

        public boolean isUrl() {
            return MODE_URL.equals(mode) && !uriOrUrl.isEmpty();
        }

        public String displayLabel() {
            if (!label.isEmpty()) return label;
            if (isUrl()) return ConfigBundleLogic.shortUrlLabel(uriOrUrl);
            return uriOrUrl;
        }
    }

    public static SyncTarget load(Context ctx) {
        if (ctx == null) return new SyncTarget(MODE_NONE, "", "", 0L);
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String mode = sp.getString(KEY_MODE, MODE_NONE);
        String target = sp.getString(KEY_TARGET, "");
        String label = sp.getString(KEY_LABEL, "");
        long lastMs = sp.getLong(KEY_LAST_MS, 0L);
        if (!MODE_SAF.equals(mode) && !MODE_URL.equals(mode)) {
            return new SyncTarget(MODE_NONE, "", "", 0L);
        }
        if (target == null || target.trim().isEmpty()) {
            return new SyncTarget(MODE_NONE, "", "", 0L);
        }
        if (MODE_URL.equals(mode)) {
            String norm = ConfigBundleLogic.normalizeSyncUrl(target);
            if (norm.isEmpty()) return new SyncTarget(MODE_NONE, "", "", 0L);
            String lbl = (label != null && !label.trim().isEmpty()) ? label.trim() : ConfigBundleLogic.shortUrlLabel(norm);
            return new SyncTarget(MODE_URL, norm, lbl, lastMs);
        }
        return new SyncTarget(MODE_SAF, target.trim(), label != null ? label.trim() : "", lastMs);
    }

    public static void saveSafTarget(Context ctx, Uri uri, String optionalLabel) {
        if (ctx == null || uri == null) return;
        Context app = ctx.getApplicationContext();
        ContentResolver cr = app.getContentResolver();
        try {
            cr.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignored) {
            try {
                cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored2) {}
        }
        String label = (optionalLabel != null && !optionalLabel.trim().isEmpty())
            ? optionalLabel.trim()
            : resolveDisplayName(app, uri);
        String targetStr = uri.toString();
        SyncTarget prev = load(app);
        long lastMs = (prev.isSaf() && targetStr.equals(prev.uriOrUrl)) ? prev.lastSyncMs : 0L;
        PrefsStore.prefs(app).edit()
            .putString(KEY_MODE, MODE_SAF)
            .putString(KEY_TARGET, targetStr)
            .putString(KEY_LABEL, label)
            .putLong(KEY_LAST_MS, lastMs)
            .apply();
    }

    public static boolean saveUrlTarget(Context ctx, String rawUrl) {
        if (ctx == null) return false;
        String norm = ConfigBundleLogic.normalizeSyncUrl(rawUrl);
        if (norm.isEmpty()) return false;
        Context app = ctx.getApplicationContext();
        String label = ConfigBundleLogic.shortUrlLabel(norm);
        SyncTarget prev = load(app);
        long lastMs = (prev.isUrl() && norm.equals(prev.uriOrUrl)) ? prev.lastSyncMs : 0L;
        PrefsStore.prefs(app).edit()
            .putString(KEY_MODE, MODE_URL)
            .putString(KEY_TARGET, norm)
            .putString(KEY_LABEL, label)
            .putLong(KEY_LAST_MS, lastMs)
            .apply();
        return true;
    }

    public static void markSyncedNow(Context ctx) {
        if (ctx == null) return;
        PrefsStore.prefs(ctx).edit().putLong(KEY_LAST_MS, System.currentTimeMillis()).apply();
    }

    public static void clear(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        SyncTarget prev = load(app);
        if (prev.isSaf()) {
            try {
                app.getContentResolver().releasePersistableUriPermission(Uri.parse(prev.uriOrUrl),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Throwable ignored) {}
        }
        PrefsStore.prefs(app).edit()
            .remove(KEY_MODE)
            .remove(KEY_TARGET)
            .remove(KEY_LABEL)
            .remove(KEY_LAST_MS)
            .apply();
    }

    public static boolean hasSafPermission(Context ctx, Uri uri, boolean requireWrite) {
        if (ctx == null || uri == null) return false;
        try {
            List<UriPermission> perms = ctx.getApplicationContext().getContentResolver().getPersistedUriPermissions();
            if (perms == null) return false;
            for (UriPermission p : perms) {
                if (p != null && uri.equals(p.getUri())) {
                    if (!p.isReadPermission()) return false;
                    return !requireWrite || p.isWritePermission();
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static String resolveDisplayName(Context ctx, Uri uri) {
        if (ctx != null && uri != null) {
            try (Cursor c = ctx.getContentResolver().query(
                    uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    if (name != null && !name.trim().isEmpty()) return name.trim();
                }
            } catch (Throwable ignored) {}
            String seg = uri.getLastPathSegment();
            if (seg != null && !seg.trim().isEmpty()) {
                int slash = seg.lastIndexOf('/');
                String tail = slash >= 0 ? seg.substring(slash + 1) : seg;
                int colon = tail.lastIndexOf(':');
                if (colon >= 0 && colon + 1 < tail.length()) tail = tail.substring(colon + 1);
                if (!tail.trim().isEmpty()) return tail.trim();
            }
        }
        return "oronix-backup.oronix.json";
    }

    public static String formatLastSync(long lastSyncMs) {
        if (lastSyncMs <= 0L) return I18n.t(S.setsec_backup_sync_last_never);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        return I18n.t(S.setsec_backup_sync_last_time, fmt.format(new Date(lastSyncMs)));
    }

    public static String summaryForSettingsRow(Context ctx) {
        SyncTarget t = load(ctx);
        if (!t.isConfigured()) return "";
        String lbl = t.displayLabel();
        if (lbl.length() > 24) lbl = lbl.substring(0, 21) + "...";
        return I18n.t(S.setsec_backup_sync_short_set, lbl);
    }
}
