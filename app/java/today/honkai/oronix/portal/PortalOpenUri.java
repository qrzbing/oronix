package today.honkai.oronix.portal;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

/**
 * XDG {@code org.freedesktop.portal.OpenURI} v1 request handler.
 * Handles {@code http/https/mailto/tel} links, local {@code file://} URIs, and {@code OpenFile} Unix FDs
 * inside the instance home via {@link OronixDocumentsProvider}.
 */
final class PortalOpenUri {
    private static final String TAG = "Oronix";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private PortalOpenUri() {}

    static void handle(PortalDbusSession dbus, DbusCodec.Message m, String member) throws IOException {
        try {
            DbusCodec.Reader r = m.bodyReader();
            if ("OpenURI".equals(member)) {
                r.readString(); /* parent_window */
                String uri = r.readString();
                Map<String, DbusCodec.Variant> opts = r.readVarDict();
                if (!DbusCodec.isAllowedOpenUri(uri)) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Unsupported URI scheme");
                    return;
                }
                boolean ask = PortalDbusSession.optBool(opts, "ask");
                if (uri.regionMatches(true, 0, "file:", 0, 5)) {
                    String guestPath = DocumentsLogic.parseFileUriPath(uri);
                    Instance inst = guestPath != null ? InstanceStore.find(dbus.ctx, dbus.instanceId) : null;
                    OronixDocumentsProvider.ResolvedDoc doc = (inst != null)
                        ? OronixDocumentsProvider.resolveGuestFileToDocUri(dbus.ctx, inst, guestPath)
                        : null;
                    if (doc == null) {
                        dbus.sendError(m, "org.freedesktop.DBus.Error.AccessDenied", "Local file access denied");
                        return;
                    }
                    String handle = DbusCodec.makeRequestHandle(
                        m.sender, PortalDbusSession.optString(opts, "handle_token"), dbus.nextRequestSeq());
                    dbus.sendReplyObjectPath(m, handle);
                    dispatchOpenLocalFile(dbus, handle, m.sender, doc, ask);
                    return;
                }
                String handle = DbusCodec.makeRequestHandle(
                    m.sender, PortalDbusSession.optString(opts, "handle_token"), dbus.nextRequestSeq());
                dbus.sendReplyObjectPath(m, handle);
                dispatchOpenUri(dbus, handle, m.sender, uri, ask);
            } else if ("OpenFile".equals(member)) {
                r.readString(); /* parent_window */
                int fdIdx = r.readUnixFd();
                Map<String, DbusCodec.Variant> opts = r.readVarDict();
                int fd = m.fdAt(fdIdx);
                OronixDocumentsProvider.ResolvedDoc doc = resolveFdToDoc(dbus, fd);
                if (doc == null) {
                    dbus.sendError(m, "org.freedesktop.DBus.Error.AccessDenied", "Local file access denied");
                    return;
                }
                boolean ask = PortalDbusSession.optBool(opts, "ask");
                String handle = DbusCodec.makeRequestHandle(
                    m.sender, PortalDbusSession.optString(opts, "handle_token"), dbus.nextRequestSeq());
                dbus.sendReplyObjectPath(m, handle);
                dispatchOpenLocalFile(dbus, handle, m.sender, doc, ask);
            } else if ("SchemeSupported".equals(member)) {
                String scheme = r.readString();
                r.readVarDict();
                DbusCodec.Writer w = new DbusCodec.Writer();
                w.writeBool(DbusCodec.isAllowedUriScheme(scheme));
                dbus.sendReply(m, "b", w.toByteArray());
            } else if ("OpenDirectory".equals(member)) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.NotSupported", "OpenDirectory is not supported");
            } else {
                dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        } finally {
            PortalDbusSession.closeMessageFds(m);
        }
    }

    private static OronixDocumentsProvider.ResolvedDoc resolveFdToDoc(PortalDbusSession dbus, int fd) {
        if (fd < 0) return null;
        try {
            String hostPath = Os.readlink("/proc/self/fd/" + fd);
            if (hostPath == null || !hostPath.startsWith("/")) return null;
            StructStat st = Os.lstat(hostPath);
            if (!OsConstants.S_ISREG(st.st_mode)) return null;
            Instance inst = InstanceStore.find(dbus.ctx, dbus.instanceId);
            if (inst == null || inst.rootfsPath == null || inst.rootfsPath.isEmpty()) return null;
            File rootfs = inst.rootfsDir();
            String rawRoot = rootfs.getAbsolutePath();
            String canonRoot = rootfs.getCanonicalPath();
            String guestPath = DocumentsLogic.hostPathToGuestPath(hostPath, rawRoot, canonRoot);
            if (guestPath == null) {
                String hostCanon = new File(hostPath).getCanonicalPath();
                guestPath = DocumentsLogic.hostPathToGuestPath(hostCanon, rawRoot, canonRoot);
            }
            if (guestPath == null) return null;
            return OronixDocumentsProvider.resolveGuestFileToDocUri(dbus.ctx, inst, guestPath);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void dispatchOpenLocalFile(PortalDbusSession dbus, String handle, String sender,
                                              OronixDocumentsProvider.ResolvedDoc doc, boolean ask) {
        MAIN.post(() -> {
            Intent target = new Intent(Intent.ACTION_VIEW);
            target.setDataAndType(doc.uri, doc.mimeType);
            target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            target.setClipData(ClipData.newRawUri(null, doc.uri));

            Intent launch;
            if (ask) {
                launch = Intent.createChooser(target, I18n.t(S.portal_open_with));
                launch.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                launch.setClipData(ClipData.newRawUri(null, doc.uri));
            } else {
                launch = target;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            Activity fg = WaylandServer.foregroundActivity();
            if (fg != null && !fg.isFinishing()) {
                try {
                    fg.startActivity(launch);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                        "OpenURI (file): " + doc.displayName + " (" + doc.mimeType + ")");
                    dbus.sendResponseAsync(handle, sender, 0, null);
                    return;
                } catch (ActivityNotFoundException e) {
                    if (!ask) {
                        try {
                            Intent chooser = Intent.createChooser(target, I18n.t(S.portal_open_with));
                            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                            chooser.setClipData(ClipData.newRawUri(null, doc.uri));
                            fg.startActivity(chooser);
                            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                                "OpenURI (file chooser): " + doc.displayName + " (" + doc.mimeType + ")");
                            dbus.sendResponseAsync(handle, sender, 0, null);
                            return;
                        } catch (Throwable t2) {
                            String msg = "OpenURI file chooser failed for " + doc.displayName + ": " + t2.getMessage();
                            Log.w(TAG, msg);
                            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", msg);
                            dbus.sendResponseAsync(handle, sender, 2, null);
                            return;
                        }
                    }
                    String msg = "OpenURI file failed for " + doc.displayName + ": " + e.getMessage();
                    Log.w(TAG, msg);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", msg);
                    dbus.sendResponseAsync(handle, sender, 2, null);
                    return;
                } catch (Throwable t) {
                    String msg = "OpenURI file failed for " + doc.displayName + ": " + t.getMessage();
                    Log.w(TAG, msg);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", msg);
                    dbus.sendResponseAsync(handle, sender, 2, null);
                    return;
                }
            }
            int nid = PortalDbusSession.nextNotifId();
            dbus.postPortalNotif(nid, I18n.t(S.portal_open_file), doc.displayName, launch);
            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                "Background OpenURI (file notification sent): " + doc.displayName);
            dbus.sendResponseAsync(handle, sender, 0, null);
        });
    }

    private static void dispatchOpenUri(PortalDbusSession dbus, String handle, String sender,
                                        String uri, boolean ask) {
        Uri parsed = Uri.parse(uri);
        String rawLabel = DocumentsLogic.formatOpenUriLogLabel(uri);
        if (rawLabel.isEmpty() && parsed.getScheme() != null) {
            rawLabel = DocumentsLogic.formatOpenUriLogLabel(parsed.getScheme(), parsed.getHost(), parsed.getPort());
        }
        final String label = rawLabel;
        MAIN.post(() -> {
            Intent target = new Intent(Intent.ACTION_VIEW, parsed);
            target.addCategory(Intent.CATEGORY_BROWSABLE);
            Intent launch = ask ? Intent.createChooser(target, I18n.t(S.portal_open_with)) : target;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity fg = WaylandServer.foregroundActivity();
            if (fg != null && !fg.isFinishing()) {
                try {
                    fg.startActivity(launch);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", "OpenURI: " + label);
                    dbus.sendResponseAsync(handle, sender, 0, null);
                    return;
                } catch (Throwable t) {
                    String msg = "OpenURI failed for " + label + ": " + t.getMessage();
                    Log.w(TAG, msg);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", msg);
                    dbus.sendResponseAsync(handle, sender, 2, null);
                    return;
                }
            }
            int nid = PortalDbusSession.nextNotifId();
            dbus.postPortalNotif(nid, I18n.t(S.portal_open_link), label, launch);
            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                "Background OpenURI (notification sent): " + label);
            dbus.sendResponseAsync(handle, sender, 0, null);
        });
    }
}
