package today.honkai.oronix;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;
import android.util.Log;
import java.nio.charset.StandardCharsets;

/**
 * Bridges Android ClipboardManager primary clip updates with the Wayland compositor,
 * filtering sensitive clips and suppressing echo loops via timestamps and text tracking.
 */
final class WaylandClipboardBridge {
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private static ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private static boolean settingClip = false;
    private static long lastWrittenClipTs = -1L;
    private static String lastWrittenClipText = null;
    private static long lastSeenClipTs = -1L;
    private static String lastSeenClipText = null;

    static void registerListener() {
        WaylandServer.MAIN.post(() -> {
            Context appCtx = WaylandServer.appContext();
            if (!WaylandServer.isRunning() || appCtx == null || clipListener != null) return;
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    clipListener = () -> {
                        Activity fg = WaylandTaskController.foregroundActivity();
                        if (fg instanceof WaylandActivity && fg.hasWindowFocus()) {
                            syncClipboardFromAndroid(fg);
                        }
                    };
                    cm.addPrimaryClipChangedListener(clipListener);
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "Clipboard listener registration failed: " + t);
            }
        });
    }

    static void resetOnStop() {
        Context appCtx = WaylandServer.appContext();
        if (clipListener != null && appCtx != null) {
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.removePrimaryClipChangedListener(clipListener);
            } catch (Throwable ignored) {}
        }
        clipListener = null;
        lastWrittenClipTs = -1L;
        lastWrittenClipText = null;
        lastSeenClipTs = -1L;
        lastSeenClipText = null;
    }

    private static boolean isSensitiveClip(ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false);
    }

    static void syncClipboardFromAndroid(Context ctx) {
        if (!WaylandServer.isRunning() || ctx == null || settingClip) return;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return;
            ClipDescription desc = cd.getDescription();
            if (isSensitiveClip(desc)) return;
            long ts = desc != null ? desc.getTimestamp() : -1L;
            CharSequence cs = cd.getItemAt(0).coerceToText(ctx);
            String text = cs != null ? cs.toString() : "";
            if (text.equals(lastWrittenClipText) && (ts <= 0L || ts == lastWrittenClipTs)) return;
            if (text.equals(lastSeenClipText) && (ts <= 0L || ts == lastSeenClipTs)) return;
            lastSeenClipTs = ts;
            lastSeenClipText = text;
            WaylandServer.setHostClipboardNative(text.isEmpty() ? null : text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "getPrimaryClip failed: " + t);
        }
    }

    static void onGuestClipboard(byte[] utf8) {
        WaylandServer.MAIN.post(() -> {
            Context appCtx = WaylandServer.appContext();
            if (!WaylandServer.isRunning() || utf8 == null || utf8.length == 0 || appCtx == null) return;
            String text = new String(utf8, StandardCharsets.UTF_8);
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                settingClip = true;
                try {
                    lastWrittenClipText = text;
                    cm.setPrimaryClip(ClipData.newPlainText("Oronix", text));
                    ClipDescription desc = cm.getPrimaryClipDescription();
                    lastWrittenClipTs = desc != null ? desc.getTimestamp() : -1L;
                    lastSeenClipTs = lastWrittenClipTs;
                    lastSeenClipText = text;
                } finally {
                    settingClip = false;
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "setPrimaryClip failed: " + t);
            }
        });
    }
}
