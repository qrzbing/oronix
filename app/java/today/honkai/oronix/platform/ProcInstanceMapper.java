package today.honkai.oronix.platform;

import android.system.Os;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.display.WindowTaskMatcher;

/**
 * {@code /proc} inspection utilities mapping Linux PIDs back to running Oronix instances,
 * parsing PGID/SID via {@link WindowTaskMatcher}, and collecting protected daemon/terminal PIDs.
 */
public final class ProcInstanceMapper {
    private static final int MAX_CMDLINE_BYTES = 16384;

    private ProcInstanceMapper() {}

    /** Returns PIDs that must never be force-killed individually (xwayland-satellite &amp; active terminals). */
    public static int[] protectedPids() {
        List<Integer> pids = new ArrayList<>();
        for (int p : SessionManager.activeXwaylandPids()) {
            if (p > 0) pids.add(p);
        }
        for (int sp : TerminalSessionManager.sharedTerminalPids()) {
            if (sp > 0) pids.add(sp);
        }
        for (int dp : TerminalSessionManager.dedicatedTerminalPids()) {
            if (dp > 0) pids.add(dp);
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    public static int[] readProcPgidSid(int pid) {
        if (pid <= 0) return null;
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/stat")) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) return null;
            return WindowTaskMatcher.parseProcStatPgidSid(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String xwaylandInstanceForPid(int pid) {
        return SessionManager.xwaylandInstanceForPid(pid);
    }

    public static String instanceIdForPid(int pid) {
        if (pid <= 0) return "";
        String xwlInst = SessionManager.xwaylandInstanceForPid(pid);
        if (!xwlInst.isEmpty()) return xwlInst;
        List<String[]> cands = buildPathCandidates();
        if (cands.isEmpty()) return "";

        /* janux unmaps initial argv during userspace execve, so check cmdline, cwd, maps, and fds. */
        byte[] raw = readProcCmdline(pid);
        if (raw != null) {
            int start = 0;
            for (int i = 0; i <= raw.length; i++) {
                if (i == raw.length || raw[i] == 0) {
                    if (i > start) {
                        String tok = new String(raw, start, i - start, StandardCharsets.UTF_8);
                        String hit = matchCandidatePath(cands, tok, true);
                        if (!hit.isEmpty()) return hit;
                    }
                    start = i + 1;
                }
            }
        }
        try {
            String cwd = Os.readlink("/proc/" + pid + "/cwd");
            String hit = matchCandidatePath(cands, cwd, false);
            if (!hit.isEmpty()) return hit;
        } catch (Throwable ignored) {}
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream("/proc/" + pid + "/maps"), StandardCharsets.UTF_8), 8192)) {
            String line;
            while ((line = br.readLine()) != null) {
                int sl = line.indexOf('/');
                if (sl < 0) continue;
                String hit = matchCandidatePath(cands, line.substring(sl), false);
                if (!hit.isEmpty()) return hit;
            }
        } catch (Throwable ignored) {}
        File fdDir = new File("/proc/" + pid + "/fd");
        File[] fds = fdDir.listFiles();
        if (fds != null) {
            for (File f : fds) {
                try {
                    String target = Os.readlink(f.getPath());
                    String hit = matchCandidatePath(cands, target, false);
                    if (!hit.isEmpty()) return hit;
                } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    private static List<String[]> buildPathCandidates() {
        List<SessionManager.InstancePathSpec> specs = SessionManager.snapshotPathSpecs();
        List<String[]> cands = new ArrayList<>(specs.size());
        for (SessionManager.InstancePathSpec spec : specs) {
            List<String> prefixes = new ArrayList<>(4);
            addPathPrefix(prefixes, spec.rtDirPath);
            addPathPrefix(prefixes, spec.rootfsPath);
            if (!prefixes.isEmpty()) {
                String[] entry = new String[1 + prefixes.size()];
                entry[0] = spec.instanceId;
                for (int i = 0; i < prefixes.size(); i++) entry[1 + i] = prefixes.get(i);
                cands.add(entry);
            }
        }
        return cands;
    }

    private static byte[] readProcCmdline(int pid) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buf = new byte[MAX_CMDLINE_BYTES];
            int total = 0;
            while (total < buf.length) {
                int r = in.read(buf, total, buf.length - total);
                if (r <= 0) break;
                total += r;
            }
            return total > 0 ? Arrays.copyOf(buf, total) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void addPathPrefix(List<String> out, String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return;
        String p1 = trimTrailingSlash(rawPath);
        if (p1.length() > 1 && !out.contains(p1)) out.add(p1);
        try {
            String canon = trimTrailingSlash(new File(rawPath).getCanonicalPath());
            if (canon.length() > 1 && !out.contains(canon)) out.add(canon);
        } catch (Throwable ignored) {}
    }

    private static String matchCandidatePath(List<String[]> cands, String path, boolean allowColon) {
        if (path == null || path.isEmpty()) return "";
        for (String[] cand : cands) {
            for (int i = 1; i < cand.length; i++) {
                if (matchesPathBoundary(path, cand[i], allowColon)) return cand[0];
            }
        }
        return "";
    }

    private static boolean matchesPathBoundary(String tok, String prefix, boolean allowColon) {
        if (prefix == null || prefix.length() <= 1 || !tok.startsWith(prefix)) return false;
        if (tok.length() == prefix.length()) return true;
        char next = tok.charAt(prefix.length());
        return next == '/' || (allowColon && next == ':');
    }

    private static String trimTrailingSlash(String p) {
        int end = p.length();
        while (end > 1 && p.charAt(end - 1) == '/') end--;
        return end == p.length() ? p : p.substring(0, end);
    }
}
