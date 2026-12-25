package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.core.GuestPathResolver;

public final class InstanceStore {
    private static final Object LOCK = new Object();
    private static List<Instance> cache;
    /* Keep non-Nix entries intact in instances.json so switching back or retaining legacy data never loses them. */
    private static final List<JSONObject> PRESERVED_OTHER = new ArrayList<>();

    private static File storeFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "instances.json");
    }

    static File instancesRoot(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "instances");
    }

    public static List<Instance> list(Context ctx) {
        synchronized (LOCK) {
            if (cache == null) {
                cache = loadAndMigrate(ctx.getApplicationContext());
            }
            return new ArrayList<>(cache);
        }
    }

    static void reload(Context ctx) {
        synchronized (LOCK) {
            cache = loadAndMigrate(ctx.getApplicationContext());
        }
    }

    public static Instance find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        synchronized (LOCK) {
            if (cache == null) cache = loadAndMigrate(ctx.getApplicationContext());
            for (Instance i : cache) {
                if (id.equals(i.id)) return i;
            }
            return null;
        }
    }

    static void upsert(Context ctx, Instance inst) {
        synchronized (LOCK) {
            if (cache == null) cache = loadAndMigrate(ctx.getApplicationContext());
            boolean replaced = false;
            for (int i = 0; i < cache.size(); i++) {
                if (cache.get(i).id.equals(inst.id)) {
                    cache.set(i, inst);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) cache.add(inst);
            saveLocked(ctx);
        }
        OronixDocumentsProvider.notifyRootsChanged(ctx);
    }

    public static void remove(Context ctx, String id) {
        synchronized (LOCK) {
            if (cache == null) cache = loadAndMigrate(ctx.getApplicationContext());
            cache.removeIf(i -> i.id.equals(id));
            saveLocked(ctx);
        }
        OronixDocumentsProvider.notifyRootsChanged(ctx);
    }

    public static void save(Context ctx) {
        synchronized (LOCK) {
            if (cache != null) saveLocked(ctx);
        }
    }

    public static void save(Context ctx, Instance inst) {
        if (inst == null) {
            save(ctx);
            return;
        }
        synchronized (LOCK) {
            if (cache == null) cache = loadAndMigrate(ctx.getApplicationContext());
            for (int i = 0; i < cache.size(); i++) {
                if (cache.get(i).id.equals(inst.id)) {
                    cache.set(i, inst);
                    break;
                }
            }
            saveLocked(ctx);
        }
    }

    static String uniqueId(Context ctx, String desired) {
        String base = sanitizeId(desired);
        if (base.isEmpty()) base = "nix";
        Set<String> used = new HashSet<>();
        synchronized (LOCK) {
            if (cache == null) cache = loadAndMigrate(ctx.getApplicationContext());
            for (Instance i : cache) used.add(i.id);
            for (JSONObject o : PRESERVED_OTHER) {
                String oid = o.optString("id", "");
                if (!oid.isEmpty()) used.add(oid);
            }
        }
        if (!used.contains(base)) return base;
        for (int n = 2; n < 1000; n++) {
            String cand = base + "-" + n;
            if (!used.contains(cand)) return cand;
        }
        return base + "-" + (System.currentTimeMillis() % 100000);
    }

    public static String sanitizeId(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder();
        boolean dash = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                dash = false;
            } else if ((c == '-' || c == '_' || c == ' ') && sb.length() > 0 && !dash) {
                sb.append('-');
                dash = true;
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') sb.setLength(sb.length() - 1);
        if (sb.length() > 40) sb.setLength(40);
        return sb.toString();
    }

    private static boolean guestBinExists(File rootfs, String vpath) {
        File f = GuestPathResolver.resolveGuestPath(rootfs, vpath);
        return f != null && f.isFile();
    }

    static String detectShell(File rootfs, String fallback) {
        if (guestBinExists(rootfs, "/bin/bash") || guestBinExists(rootfs, "/usr/bin/bash")) {
            return "/bin/bash";
        }
        if (guestBinExists(rootfs, "/bin/sh") || guestBinExists(rootfs, "/usr/bin/sh")) {
            return "/bin/sh";
        }
        return fallback != null ? fallback : "/bin/sh";
    }

    private static List<Instance> loadAndMigrate(Context ctx) {
        SharedNixStore.ensureSharedNix(ctx);
        List<Instance> list = new ArrayList<>();
        PRESERVED_OTHER.clear();
        Set<String> knownPaths = new HashSet<>();
        Set<String> knownIds = new HashSet<>();
        boolean dirty = false;

        File f = storeFile(ctx);
        if (f.isFile()) {
            try {
                String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                JSONArray arr = new JSONArray(txt);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String did = o.optString("distroId", "");
                    if (!InstanceProvisioner.ID_NIX.equals(did)) {
                        PRESERVED_OTHER.add(o);
                        String oid = o.optString("id", "");
                        String op = o.optString("rootfsPath", "");
                        if (!oid.isEmpty()) knownIds.add(oid);
                        if (!op.isEmpty()) knownPaths.add(op);
                        continue;
                    }
                    Instance inst = Instance.fromJson(o);
                    if (inst.id.isEmpty() || inst.rootfsPath.isEmpty()) continue;
                    if (!inst.rootfsDir().isDirectory()) { dirty = true; continue; }
                    for (Instance.CustomApp ca : inst.customApps) {
                        if (ca == null) continue;
                        String migrated = DesktopEntryLogic.migrateLegacyPresetCustomAppExec(ca.key, ca.exec);
                        if (migrated != null && !migrated.equals(ca.exec)) {
                            ca.exec = migrated;
                            dirty = true;
                        }
                    }
                    list.add(inst);
                    knownIds.add(inst.id);
                    knownPaths.add(inst.rootfsPath);
                }
            } catch (Throwable ignored) {}
        }

        /* Non-destructive migration of legacy files/distros/nix directory */
        File legacyDir = new File(ctx.getFilesDir(), "distros");
        File[] children = legacyDir.isDirectory() ? legacyDir.listFiles() : null;
        if (children != null) {
            for (File dir : children) {
                if (!dir.isDirectory()) continue;
                String dirName = dir.getName();
                boolean isNix = InstanceProvisioner.ID_NIX.equals(dirName) || new File(dir, "nix/var/nix").isDirectory();
                if (!isNix) continue;
                String abs = dir.getAbsolutePath();
                if (knownPaths.contains(abs)) continue;
                if (!new File(dir, "etc").isDirectory() && !new File(dir, "bin").isDirectory()) continue;

                String id = sanitizeId(dirName);
                if (id.isEmpty()) id = "nix";
                String finalId = id;
                int suffix = 2;
                while (knownIds.contains(finalId)) finalId = id + "-" + (suffix++);

                Instance inst = new Instance();
                inst.id = finalId;
                inst.distroId = InstanceProvisioner.ID_NIX;
                inst.imageId = InstanceProvisioner.ID_NIX;
                inst.name = InstanceProvisioner.ID_NIX.equals(dirName) ? "Nix" : dirName;
                inst.rootfsPath = abs;
                inst.shell = detectShell(dir, "/bin/bash");
                list.add(inst);
                knownIds.add(finalId);
                knownPaths.add(abs);
                dirty = true;
            }
        }

        if (dirty) {
            cache = list;
            saveLocked(ctx);
        }
        for (Instance inst : list) SharedNixStore.syncInstanceNixLinks(ctx, inst);
        return list;
    }

    private static void saveLocked(Context ctx) {
        try {
            JSONArray arr = new JSONArray();
            for (Instance i : cache) arr.put(i.toJson());
            for (JSONObject o : PRESERVED_OTHER) arr.put(o);
            File f = storeFile(ctx);
            File tmp = new File(f.getParentFile(), "instances.json.tmp");
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        } catch (Throwable ignored) {}
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0f KB", Math.max(1, bytes / 1024.0));
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
