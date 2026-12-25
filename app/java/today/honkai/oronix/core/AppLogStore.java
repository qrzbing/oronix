package today.honkai.oronix.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

public final class AppLogStore {
    public static final int CAT_APP = 0;
    public static final int CAT_WAYLAND = 1;
    public static final int CAT_EVENT = 2;
    private static final int MAX_ENTRIES = 1000;
    private static final int DEFAULT_LOGCAT_LIMIT = 400;
    static final String[] LOGCAT_TAGS = {
        "Oronix:V",
        "OronixWL:V",
        "OronixGPU:V",
        "OronixPA:V",
        "OronixGP:V",
        "OronixCast:V",
        "Oronix.Reliability:V",
        "Oronix.Distro:V"
    };

    static final class Entry {
        final long ts;
        final String instanceId;
        final int category;
        final String source;
        final String line;

        Entry(long ts, String instanceId, int category, String source, String line) {
            this.ts = ts;
            this.instanceId = instanceId;
            this.category = category;
            this.source = source;
            this.line = line;
        }
    }

    private static final Deque<Entry> APP_LOGS = new ArrayDeque<>(MAX_ENTRIES);
    private static final Deque<Entry> EVENT_LOGS = new ArrayDeque<>(MAX_ENTRIES);
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    public static void addListener(Runnable r) {
        if (r != null) LISTENERS.addIfAbsent(r);
    }

    public static void removeListener(Runnable r) {
        if (r != null) LISTENERS.remove(r);
    }

    public static void append(String instanceId, int category, String source, String line) {
        if (line == null) return;
        String clean = line.replace("\r", "");
        if (clean.isEmpty()) return;
        Entry e = new Entry(System.currentTimeMillis(), instanceId != null ? instanceId : "",
            category, source != null ? source : "", clean);
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        synchronized (target) {
            while (target.size() >= MAX_ENTRIES) target.pollFirst();
            target.addLast(e);
        }
        for (Runnable r : LISTENERS) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    public static String format(String instanceId, int category, boolean newestFirst) {
        if (category == CAT_WAYLAND) {
            return readWaylandLogcat(newestFirst);
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        List<Entry> snap = new ArrayList<>();
        synchronized (target) {
            for (Entry e : target) {
                if (instanceId == null || instanceId.isEmpty()
                    || e.instanceId.isEmpty() || instanceId.equals(e.instanceId)) {
                    snap.add(e);
                }
            }
        }
        if (snap.isEmpty()) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        StringBuilder sb = new StringBuilder(snap.size() * 64);
        int start = newestFirst ? snap.size() - 1 : 0;
        int end = newestFirst ? -1 : snap.size();
        int step = newestFirst ? -1 : 1;
        for (int i = start; i != end; i += step) {
            Entry e = snap.get(i);
            sb.append('[').append(fmt.format(new Date(e.ts))).append("] ");
            if (!e.source.isEmpty()) sb.append('[').append(e.source).append("] ");
            sb.append(e.line).append('\n');
        }
        return sb.toString();
    }

    static void clear(String instanceId, int category) {
        if (category == CAT_WAYLAND) {
            try { Runtime.getRuntime().exec(new String[]{"logcat", "-c"}).waitFor(); }
            catch (Throwable ignored) {}
            return;
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        synchronized (target) {
            if (instanceId == null || instanceId.isEmpty()) {
                target.clear();
            } else {
                target.removeIf(e -> instanceId.equals(e.instanceId));
            }
        }
    }

    /** Returns up to {@code maxLines} most recent formatted lines in chronological order. */
    public static List<String> recentLines(String instanceId, int category, int maxLines) {
        if (maxLines <= 0) return Collections.emptyList();
        if (category == CAT_WAYLAND) {
            return recentLogcatLines(maxLines);
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        List<Entry> snap = new ArrayList<>();
        synchronized (target) {
            for (Entry e : target) {
                if (instanceId == null || instanceId.isEmpty()
                    || e.instanceId.isEmpty() || instanceId.equals(e.instanceId)) {
                    snap.add(e);
                }
            }
        }
        if (snap.isEmpty()) return Collections.emptyList();
        int from = Math.max(0, snap.size() - maxLines);
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        List<String> out = new ArrayList<>(snap.size() - from);
        for (int i = from; i < snap.size(); i++) {
            Entry e = snap.get(i);
            StringBuilder sb = new StringBuilder(64);
            sb.append('[').append(fmt.format(new Date(e.ts))).append("] ");
            if (!e.source.isEmpty()) sb.append('[').append(e.source).append("] ");
            sb.append(e.line);
            out.add(sb.toString());
        }
        return out;
    }

    /** Reads up to {@code maxLines} most recent logcat lines across Oronix tags in chronological order. */
    public static List<String> recentLogcatLines(int maxLines) {
        if (maxLines <= 0) return Collections.emptyList();
        List<String> lines = new ArrayList<>();
        Process p = null;
        try {
            List<String> cmd = new ArrayList<>(7 + LOGCAT_TAGS.length);
            Collections.addAll(cmd, "logcat", "-d", "-b", "main", "-v", "time", "-s");
            Collections.addAll(cmd, LOGCAT_TAGS);
            /* Omit -t so logcat filters by tag across the full own-UID buffer rather than only the last N noisy lines */
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.startsWith("--------- beginning of") && !line.trim().isEmpty()) lines.add(line);
                }
            }
            if (lines.size() > maxLines) {
                lines = new ArrayList<>(lines.subList(lines.size() - maxLines, lines.size()));
            }
            p.waitFor();
            return lines;
        } catch (Throwable t) {
            return Collections.singletonList(I18n.t(S.log_err_read_logcat, t.getMessage()).trim());
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String readWaylandLogcat(boolean newestFirst) {
        List<String> lines = recentLogcatLines(DEFAULT_LOGCAT_LIMIT);
        if (lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (newestFirst) {
            for (int i = lines.size() - 1; i >= 0; i--) sb.append(lines.get(i)).append('\n');
        } else {
            for (String l : lines) sb.append(l).append('\n');
        }
        return sb.toString();
    }
}
