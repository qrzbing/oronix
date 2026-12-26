package today.honkai.oronix.portal;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.ui.UiKit;

/**
 * Thin coordinator for the per-instance {@code xdg-desktop-portal} bridge.
 *
 * Delegates D-Bus supervision to {@link PortalDbusSession}, {@code OpenURI} to {@link PortalOpenUri},
 * and {@code FileChooser} / {@code SaveWatcher} to {@link PortalFileChooser}.
 *
 * shortcut: OpenURI supports URI schemes and OpenFile Unix FDs inside instance home via
 * OronixDocumentsProvider (OpenDirectory remains unsupported); add OpenDirectory if needed.
 * shortcut: SAF-staged OpenFile copies are one-way read snapshots, SaveFile syncs on
 * CLOSE_WRITE/MOVED_TO (not live FUSE), and directory=true requires a readable host bind
 * (e.g. MANAGE_EXTERNAL_STORAGE + /mnt/sdcard); replace with a FUSE document portal if needed.
 */
public final class PortalBridge {
    private static final String TAG = "Oronix";
    private static final ConcurrentHashMap<String, Session> SESSIONS = new ConcurrentHashMap<>();

    private PortalBridge() {}

    public static void refreshNotificationChannel(Context ctx) {
        PortalDbusSession.refreshNotificationChannel(ctx);
    }

    static String findDbusDaemon(File rootfs) {
        return PortalDbusSession.findDbusDaemon(rootfs);
    }

    static int currentColorScheme(Context ctx, Configuration cfg) {
        String pref = PrefsStore.getTheme(ctx);
        if (PrefsStore.THEME_DARK.equals(pref)) return 1;
        if (PrefsStore.THEME_LIGHT.equals(pref)) return 2;
        if (cfg == null) return UiKit.isDark(ctx) ? 1 : 2;
        int mode = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES ? 1 : 2;
    }

    static Boolean currentIs24HourFormat(Context ctx) {
        if (ctx == null) return null;
        try {
            return DateFormat.is24HourFormat(ctx);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean currentAnimationsEnabled(Context ctx) {
        if (ctx == null) return true;
        try {
            ContentResolver cr = ctx.getContentResolver();
            if (cr == null) return true;
            float scale = Settings.Global.getFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f);
            return Float.isNaN(scale) || scale > 0.0f;
        } catch (Throwable ignored) {
            return true;
        }
    }

    static DbusCodec.PortalSettings currentPortalSettings(Context ctx, Configuration cfg) {
        return new DbusCodec.PortalSettings(
            currentColorScheme(ctx, cfg),
            currentIs24HourFormat(ctx),
            currentAnimationsEnabled(ctx));
    }

    public static void notifyThemeChanged(Context ctx, Configuration cfg) {
        if (SESSIONS.isEmpty() || ctx == null) return;
        int scheme = currentColorScheme(ctx, cfg);
        for (Session s : SESSIONS.values()) s.dbus.maybeEmitColorScheme(scheme);
    }

    static boolean shouldUseNativeFileChooser(Context ctx) {
        String mode = ctx != null ? PrefsStore.getFileDialogMode(ctx) : ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE;
        return PortalFileChooserLogic.shouldUseNativeChooser(
            mode, ExternalDisplayController.isProjecting(), CastServer.isClientConnected());
    }

    static boolean shouldExportGtkUsePortal(Context ctx) {
        String mode = ctx != null ? PrefsStore.getFileDialogMode(ctx) : ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE;
        return PortalFileChooserLogic.shouldExportGtkUsePortal(
            mode, ExternalDisplayController.isProjecting(), CastServer.isClientConnected());
    }

    public static boolean hasActivePicker() {
        return PortalFileChooser.hasActivePicker();
    }

    public static int activeInstanceCount() {
        return SESSIONS.size();
    }

    public static void syncFileChooserPolicy(Context ctx) {
        boolean exportGtkPortal = shouldExportGtkUsePortal(ctx);
        for (Session s : SESSIONS.values()) s.dbus.syncGtkPortalMarker(exportGtkPortal);
    }

    public static Session start(Context ctx, Instance inst, String janux, File rtDir, String[] binds) {
        String dbusBin = PortalDbusSession.findDbusDaemon(inst.rootfsDir());
        if (dbusBin == null) return null;

        /* Close any previous session first so SaveWatchers flush before portalDir is cleaned. */
        Session prev = SESSIONS.remove(inst.id);
        if (prev != null) prev.close();

        File busFile = new File(rtDir, "bus");
        File xdgOpenFile = new File(new File(rtDir, "bin"), "xdg-open");
        File useAndroidMarker = new File(rtDir, PortalDbusSession.USE_ANDROID_FILECHOOSER_MARKER);
        File legacyNoFileChooserMarker = new File(rtDir, PortalDbusSession.LEGACY_NO_FILECHOOSER_MARKER);
        File portalDir = new File(rtDir, "portal");
        busFile.delete();
        xdgOpenFile.delete();
        useAndroidMarker.delete();
        legacyNoFileChooserMarker.delete();
        PortalFileChooser.cleanPortalDir(portalDir);

        int[] pair = PortalDbusSession.spawnDaemon(inst, dbusBin, janux, binds);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            Log.w(TAG, "Failed to spawn dbus-daemon for " + inst.id);
            return null;
        }

        String nixProfileDir = MirrorLogic.nixInstanceProfilePath(SharedNixStore.safeNixId(inst.id));
        PortalDbusSession dbus = new PortalDbusSession(
            ctx.getApplicationContext(), inst, janux, nixProfileDir, rtDir, busFile, xdgOpenFile,
            binds.clone(), pair[1], PortalDbusSession.readMachineId(inst.rootfsDir()));
        Session sess = new Session(dbus, portalDir);
        Session raced = SESSIONS.put(inst.id, sess);
        if (raced != null) raced.close();

        sess.start(pair[0]);
        return sess;
    }

    static boolean attachPickerActivity(int reqId, PortalActivity act) {
        return PortalFileChooser.attachPickerActivity(reqId, act);
    }

    static void onPickerResult(int reqId, int resultCode, Intent data, PortalActivity act) {
        PortalFileChooser.onPickerResult(reqId, resultCode, data, act);
    }

    static void onPickerActivityFinished(int reqId) {
        PortalFileChooser.onPickerActivityFinished(reqId);
    }

    public static final class Session implements PortalDbusSession.Listener {
        final PortalDbusSession dbus;
        final File portalDir;
        final PortalFileChooser fileChooser;

        Session(PortalDbusSession dbus, File portalDir) {
            this.dbus = dbus;
            this.portalDir = portalDir;
            this.fileChooser = new PortalFileChooser(dbus, portalDir);
        }

        void start(int pipeFd) {
            dbus.startReader(pipeFd, this);
        }

        public boolean awaitReady(long timeoutMs) {
            return dbus.awaitReady(timeoutMs);
        }

        public boolean isReady() {
            return dbus.isReady();
        }

        public void close() {
            if (!dbus.markClosed()) return;
            SESSIONS.remove(dbus.instanceId, this);
            fileChooser.cancelAllPending();
            dbus.closeTransportAndDaemon();
            boolean flushed = fileChooser.closeSaveWatchers(true);
            dbus.cleanRuntimeFiles();
            PortalFileChooser.cleanPortalDir(portalDir);
            if (!flushed) {
                Log.w(TAG, "Portal SaveFile flush timed out on close for " + dbus.instanceId + "; continuing in background");
                AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Some SaveFile writebacks are slow; continuing in background");
            }
        }

        @Override
        public void onDisconnected() {
            fileChooser.cancelAllPending();
        }

        @Override
        public void onDaemonExited() {
            SESSIONS.remove(dbus.instanceId, this);
            fileChooser.cancelAllPending();
        }

        @Override
        public void onMethodCall(DbusCodec.Message m) {
            try {
                String path = m.path != null ? m.path : "";
                String iface = m.iface != null ? m.iface : "";
                String member = m.member != null ? m.member : "";

                if (DbusCodec.IFACE_PEER.equals(iface)) {
                    if ("Ping".equals(member)) dbus.sendReply(m, null, null);
                    else if ("GetMachineId".equals(member)) dbus.sendReplyString(m, dbus.machineId);
                    else dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                    return;
                }
                if (DbusCodec.IFACE_INTROSPECT.equals(iface) && "Introspect".equals(member)) {
                    /* Always expose FileChooser so pure-portal apps (e.g. Zed) can reach native zenity/kdialog. */
                    dbus.sendReplyString(m, DbusCodec.introspectXml(path, true));
                    return;
                }
                if (path.startsWith(DbusCodec.REQUEST_PREFIX)) {
                    if ((iface.isEmpty() || PortalDbusSession.IFACE_REQUEST.equals(iface)) && "Close".equals(member)) {
                        fileChooser.handleRequestClose(m, path);
                    } else {
                        dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                    }
                    return;
                }
                if (!DbusCodec.PORTAL_PATH.equals(path)) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownObject", path);
                    return;
                }
                if (DbusCodec.IFACE_PROPS.equals(iface)) {
                    handleProperties(m, member);
                } else if (DbusCodec.IFACE_SETTINGS.equals(iface)) {
                    handleSettings(m, member);
                } else if (DbusCodec.IFACE_OPEN_URI.equals(iface)) {
                    PortalOpenUri.handle(dbus, m, member);
                } else if (DbusCodec.IFACE_FILE_CHOOSER.equals(iface)) {
                    fileChooser.handleCall(m, member);
                } else if (iface.isEmpty()) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                } else {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                }
            } catch (IOException e) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", String.valueOf(e.getMessage()));
            } catch (Throwable t) {
                Log.w(TAG, "Portal dispatch error", t);
                dbus.sendError(m, "org.freedesktop.DBus.Error.Failed", String.valueOf(t.getMessage()));
            }
        }

        private int interfaceVersion(String iface) {
            return DbusCodec.portalInterfaceVersion(iface, true);
        }

        private void handleProperties(DbusCodec.Message m, String member) throws IOException {
            DbusCodec.Reader r = m.bodyReader();
            if ("Get".equals(member)) {
                String iface = r.readString();
                String prop = r.readString();
                int ver = interfaceVersion(iface);
                if (ver < 0) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                } else if (ver > 0 && "version".equals(prop)) {
                    DbusCodec.Writer w = new DbusCodec.Writer();
                    w.writeVariantUint32(ver);
                    dbus.sendReply(m, "v", w.toByteArray());
                } else {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownProperty", prop);
                }
            } else if ("GetAll".equals(member)) {
                String iface = r.readString();
                int ver = interfaceVersion(iface);
                if (ver < 0) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                    return;
                }
                DbusCodec.Writer w = new DbusCodec.Writer();
                int[] arr = w.beginArray(8);
                if (ver > 0) {
                    w.align(8);
                    w.writeString("version");
                    w.writeVariantUint32(ver);
                }
                w.endArray(arr);
                dbus.sendReply(m, "a{sv}", w.toByteArray());
            } else if ("Set".equals(member)) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.PropertyReadOnly", "Read-only");
            } else {
                dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        }

        private void handleSettings(DbusCodec.Message m, String member) throws IOException {
            DbusCodec.Reader r = m.bodyReader();
            DbusCodec.PortalSettings settings = currentPortalSettings(dbus.ctx, null);
            dbus.lastColorScheme = settings.colorScheme;
            if ("ReadAll".equals(member)) {
                List<String> patterns = r.readStringArray();
                dbus.sendReply(m, "a{sa{sv}}", DbusCodec.encodeSettingsReadAll(settings, patterns));
            } else if ("Read".equals(member) || "ReadOne".equals(member)) {
                String ns = r.readString();
                String key = r.readString();
                byte[] body = DbusCodec.encodeSettingsValue(settings, ns, key, "Read".equals(member));
                if (body == null) {
                    dbus.sendError(m, "org.freedesktop.portal.Error.NotFound", "Requested setting not found");
                    return;
                }
                dbus.sendReply(m, "v", body);
            } else {
                dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        }
    }
}
