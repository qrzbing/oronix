package today.honkai.oronix.portal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.display.ExternalDisplayLogic;

/**
 * Pure-JVM policy, D-Bus FileChooser option extraction, safe {@code zenity}/{@code kdialog}
 * argv and wrapper script generation, output parsing, exit classification, and race-free
 * cancel/reap coordination (zero Android deps).
 */
public final class PortalFileChooserLogic {
    static final String RUNTIME_STATE_DIR = "/root/.local/state/oronix/runtime";
    static final String GUEST_PORTAL_PREFIX = "/run/user/0/portal/";
    static final int EXIT_NOT_FOUND = 127;
    static final int MAX_FILTERS = DbusCodec.MAX_FILE_FILTERS;
    static final int MAX_PATTERNS_PER_FILTER = DbusCodec.MAX_PATTERNS_PER_FILTER;

    public enum Backend {
        ZENITY("zenity"),
        KDIALOG("kdialog");

        public final String cmdName;

        Backend(String cmdName) {
            this.cmdName = cmdName;
        }
    }

    public static final Backend[] BACKEND_ORDER = { Backend.ZENITY, Backend.KDIALOG };

    private static final Map<String, List<String>> MIME_TO_GLOBS = buildMimeToGlobs();

    private static final String[] FATAL_STDERR_HINTS = {
        "cannot open display",
        "failed to open display",
        "could not connect to display",
        "could not load the qt platform plugin",
        "no wayland display",
        "failed to connect to wayland",
        "unknown option",
        "this option is not available",
        "error while loading shared libraries",
        "gtk-error",
        "gdk-error",
        "glib-gio-error",
        "gsettings",
        "no schemas",
        "failed to realize",
        "qt.qpa."
    };

    /* Qt6 Wayland prints this benign warning on normal dialogs; never treat it as fatal on Cancel. */
    private static final String BENIGN_QT_WAYLAND_ACTIVATE = "does not support qwindow::requestactivate";

    private PortalFileChooserLogic() {}

    public enum ResultKind {
        SELECTED,
        CANCELLED,
        NOT_INSTALLED,
        ERROR
    }

    /**
     * Coordinates async {@code killGroup(pid, false)} with the worker's {@code waitPidDetailed(pid)}:
     * prevents {@code killGroup} from starting after reaping begins, and holds the zombie unreaped
     * until any in-flight {@code killGroup} completes so {@code SIGKILL} can never hit a reused PID.
     */
    public static final class CancelGate {
        private final Object lock = new Object();
        private boolean killScheduled;
        private boolean killFinished;
        private boolean reapStarted;

        /** Non-blocking; returns true iff caller now owns running {@code killGroup} + {@link #finishKill()}. */
        public boolean tryBeginKill() {
            synchronized (lock) {
                if (reapStarted || killScheduled) return false;
                killScheduled = true;
                return true;
            }
        }

        /** Must be called in a {@code finally} block once {@code killGroup} finishes (or fails to start). */
        public void finishKill() {
            synchronized (lock) {
                killFinished = true;
                lock.notifyAll();
            }
        }

        /**
         * Atomically blocks any future {@link #tryBeginKill()} and waits for an in-flight kill to
         * complete before the caller invokes {@code waitpid(pid)}.
         */
        public void awaitKillAndMarkReaping() {
            boolean interrupted = false;
            synchronized (lock) {
                reapStarted = true;
                while (killScheduled && !killFinished) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public static final class ChooserRequest {
        public final boolean save;
        public final String title;
        public final String acceptLabel;
        public final boolean multiple;
        public final boolean directory;
        public final String currentName;
        public final String currentFolder;
        public final String currentFile;
        public final List<DbusCodec.FileFilter> filters;

        public ChooserRequest(boolean save, String title, String acceptLabel,
                              boolean multiple, boolean directory,
                              String currentName, String currentFolder, String currentFile,
                              List<DbusCodec.FileFilter> filters) {
            this.save = save;
            this.title = sanitizeUiText(title);
            this.acceptLabel = sanitizeUiText(acceptLabel);
            this.multiple = !save && multiple;
            this.directory = !save && directory;
            this.currentName = save ? sanitizeSaveName(currentName) : "";
            this.currentFolder = sanitizeAbsolutePath(currentFolder);
            this.currentFile = save ? sanitizeAbsolutePath(currentFile) : "";
            if (filters == null || filters.isEmpty()) {
                this.filters = Collections.emptyList();
            } else {
                int cap = Math.min(filters.size(), MAX_FILTERS);
                this.filters = Collections.unmodifiableList(new ArrayList<>(filters.subList(0, cap)));
            }
        }

        static ChooserRequest fromDbusCall(boolean save, String title, Map<String, DbusCodec.Variant> opts) {
            String acceptLabel = optString(opts, "accept_label");
            boolean multiple = !save && optBool(opts, "multiple");
            boolean directory = !save && optBool(opts, "directory");
            String currentName = save ? optString(opts, "current_name") : "";
            String currentFolder = DbusCodec.extractBytePath(opts, "current_folder");
            String currentFile = save ? DbusCodec.extractBytePath(opts, "current_file") : "";
            List<DbusCodec.FileFilter> filters = DbusCodec.extractFileFilters(opts);
            return new ChooserRequest(save, title, acceptLabel, multiple, directory,
                currentName, currentFolder, currentFile, filters);
        }
    }

    public static final class NativeResult {
        public final ResultKind kind;
        public final List<String> paths;
        public final List<String> uris;
        public final int exitCode;
        public final String stderrSummary;

        NativeResult(ResultKind kind, List<String> paths, List<String> uris,
                     int exitCode, String stderrSummary) {
            this.kind = kind;
            this.paths = paths != null ? Collections.unmodifiableList(paths) : Collections.emptyList();
            this.uris = uris != null ? Collections.unmodifiableList(uris) : Collections.emptyList();
            this.exitCode = exitCode;
            this.stderrSummary = stderrSummary != null ? stderrSummary : "";
        }
    }

    /**
     * Returns true when a {@code FileChooser} portal request should try the in-container native
     * Wayland backend ({@code zenity}/{@code kdialog}) first rather than Android SAF directly.
     */
    public static boolean shouldUseNativeChooser(String mode, boolean projecting, boolean casting) {
        return projecting || casting
            || !ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF.equals(
                ExternalDisplayLogic.normalizeFileDialogMode(mode));
    }

    /**
     * Returns true only when GTK apps should receive {@code GTK_USE_PORTAL=1} / {@code GDK_DEBUG=portals}
     * (explicit Android SAF opt-in while neither projecting to an external display nor streaming via Aquicast).
     */
    public static boolean shouldExportGtkUsePortal(String mode, boolean projecting, boolean casting) {
        return !shouldUseNativeChooser(mode, projecting, casting);
    }

    /** Returns true when {@code runNativeChooser} should proceed to the next backend after {@code kind}. */
    public static boolean shouldTryNextBackend(ResultKind kind) {
        return kind == ResultKind.NOT_INSTALLED || kind == ResultKind.ERROR;
    }

    /** Resolves the initial directory or save file path passed to {@code zenity} / {@code kdialog}. */
    public static String resolveInitialPath(ChooserRequest req, String defaultHome) {
        String home = sanitizeAbsolutePath(defaultHome);
        if (home.isEmpty()) home = "/root";
        home = trimTrailingSlashes(home);
        if (req == null) return ensureTrailingSlash(home);

        if (req.save) {
            if (!req.currentFile.isEmpty()) return req.currentFile;
            String baseDir = !req.currentFolder.isEmpty() ? trimTrailingSlashes(req.currentFolder) : home;
            if (!req.currentName.isEmpty()) {
                return "/".equals(baseDir) ? ("/" + req.currentName) : (baseDir + "/" + req.currentName);
            }
            return ensureTrailingSlash(baseDir);
        }
        String startDir = !req.currentFolder.isEmpty() ? trimTrailingSlashes(req.currentFolder) : home;
        return ensureTrailingSlash(startDir);
    }

    /**
     * Builds a Zenity 3.x &amp; 4.x compatible argv list (omits {@code --confirm-overwrite} and
     * {@code --ok-label}, both removed from Zenity 4's {@code --file-selection}).
     */
    public static List<String> buildZenityArgv(ChooserRequest req, String defaultHome) {
        List<String> argv = new ArrayList<>();
        argv.add("zenity");
        argv.add("--file-selection");
        if (req != null) {
            if (req.save) {
                argv.add("--save");
            } else {
                if (req.directory) argv.add("--directory");
                if (req.multiple) {
                    argv.add("--multiple");
                    argv.add("--separator=\n");
                }
            }
            if (!req.title.isEmpty()) {
                argv.add("--title=" + req.title);
            }
        }
        String initPath = resolveInitialPath(req, defaultHome);
        if (!initPath.isEmpty()) {
            argv.add("--filename=" + initPath);
        }
        if (req != null && !req.directory && !req.filters.isEmpty()) {
            boolean hadUnmappedMime = false;
            boolean hasWildcard = false;
            List<String> filterFlags = new ArrayList<>();
            int count = Math.min(req.filters.size(), MAX_FILTERS);
            for (int i = 0; i < count; i++) {
                DbusCodec.FileFilter f = req.filters.get(i);
                GlobExpansion exp = expandFilterToGlobs(f);
                if (exp.hadUnmappedMime) hadUnmappedMime = true;
                if (exp.globs.isEmpty()) continue;
                if (exp.hasWildcard) hasWildcard = true;
                String name = sanitizeZenityFilterName(f.name);
                String pats = String.join(" ", exp.globs);
                String spec = name.isEmpty() ? pats : (name + " | " + pats);
                filterFlags.add("--file-filter=" + spec);
            }
            if (!filterFlags.isEmpty()) {
                argv.addAll(filterFlags);
                if (hadUnmappedMime && !hasWildcard) {
                    argv.add("--file-filter=All Files | *");
                }
            }
        }
        return argv;
    }

    /**
     * Builds a KF5/KF6 {@code kdialog} argv list, terminating options with {@code --} so
     * positional paths and filters starting with {@code -} are never parsed as flags.
     */
    public static List<String> buildKdialogArgv(ChooserRequest req, String defaultHome) {
        List<String> argv = new ArrayList<>();
        argv.add("kdialog");
        if (req != null && !req.title.isEmpty()) {
            if (req.title.startsWith("-")) {
                argv.add("--title=" + req.title);
            } else {
                argv.add("--title");
                argv.add(req.title);
            }
        }
        if (req != null && req.save) {
            argv.add("--getsavefilename");
        } else if (req != null && req.directory) {
            argv.add("--getexistingdirectory");
        } else {
            if (req != null && req.multiple) {
                argv.add("--multiple");
                argv.add("--separate-output");
            }
            argv.add("--getopenfilename");
        }
        argv.add("--");
        argv.add(resolveInitialPath(req, defaultHome));
        if (req != null && !req.directory && !req.filters.isEmpty()) {
            String kFilter = formatKdialogFilter(req.filters);
            if (!kFilter.isEmpty()) argv.add(kFilter);
        }
        return argv;
    }

    /**
     * Formats XDG filters for {@code kdialog}: Qt {@code Name (*.rs *.toml);;All Files (*)} syntax
     * for glob/mapped filters (appending {@code All Files (*)} when exact-filename globs contain no
     * {@code *} so {@code kdialog.cpp}'s {@code filter.contains("*")} classifies it as name filters),
     * falling back to space-separated MIME types when only unmapped MIME types are supplied.
     */
    static String formatKdialogFilter(List<DbusCodec.FileFilter> filters) {
        if (filters == null || filters.isEmpty()) return "";
        List<String> entries = new ArrayList<>();
        Set<String> pureMimes = new LinkedHashSet<>();
        boolean hasAnyGlob = false;
        boolean hasWildcard = false;
        boolean hasAsterisk = false;
        boolean hadUnmappedMime = false;
        boolean mimeWildcard = false;

        int count = Math.min(filters.size(), MAX_FILTERS);
        for (int i = 0; i < count; i++) {
            DbusCodec.FileFilter f = filters.get(i);
            if (!f.globs.isEmpty()) hasAnyGlob = true;
            for (String m : f.mimes) {
                if ("*/*".equals(m)) mimeWildcard = true;
                else if (isSafeMimeType(m) && pureMimes.size() < MAX_PATTERNS_PER_FILTER) pureMimes.add(m);
            }
            GlobExpansion exp = expandFilterToGlobs(f);
            if (exp.hadUnmappedMime) hadUnmappedMime = true;
            if (exp.globs.isEmpty()) continue;
            if (exp.hasWildcard) hasWildcard = true;
            if (exp.hasAsterisk) hasAsterisk = true;
            String name = sanitizeKdialogFilterName(f.name);
            String pats = String.join(" ", exp.globs);
            entries.add(name.isEmpty() ? pats : (name + " (" + pats + ")"));
        }
        if (!entries.isEmpty()) {
            if ((hadUnmappedMime && !hasWildcard) || !hasAsterisk) {
                entries.add("All Files (*)");
            }
            return String.join(";;", entries);
        }
        if (!hasAnyGlob && !mimeWildcard && !pureMimes.isEmpty()) {
            return String.join(" ", pureMimes);
        }
        return "";
    }

    /**
     * Generates a shell-injection-free POSIX {@code /bin/sh} script for a single backend
     * ({@code zenity} or {@code kdialog}): sets Wayland (with X11 fallback) &amp; anti-portal-recursion
     * env vars, ensures Nix/XDG search paths with instance Nix profile highest in {@code PATH},
     * redirects dialog stdout to {@code outGuestPath} (keeping stderr cleanly on the pipe), and
     * {@code exec}s the backend directly (or exits {@code 127} if absent).
     */
    public static String buildBackendScript(Backend backend, ChooserRequest req, String defaultHome,
                                            String nixProfileDir, String outGuestPath) {
        if (backend == null) throw new IllegalArgumentException("backend is null");
        if (outGuestPath == null || !outGuestPath.startsWith(GUEST_PORTAL_PREFIX)
                || !isSingleLineSafePath(outGuestPath)) {
            throw new IllegalArgumentException("Invalid portal output path");
        }
        String home = sanitizeAbsolutePath(defaultHome);
        if (home.isEmpty()) home = "/root";
        home = trimTrailingSlashes(home);
        String prof = sanitizeAbsolutePath(nixProfileDir);
        prof = prof.isEmpty() ? "" : trimTrailingSlashes(prof);

        List<String> argv = (backend == Backend.ZENITY)
            ? buildZenityArgv(req, home)
            : buildKdialogArgv(req, home);

        /* Highest-priority first; loop below iterates in reverse so highest-priority ends up FIRST in PATH. */
        List<String> binDirs = new ArrayList<>();
        if (!prof.isEmpty()) binDirs.add(prof + "/bin");
        if (!"/root".equals(home)) {
            binDirs.add(home + "/.nix-profile/bin");
            binDirs.add(home + "/.local/bin");
        }
        binDirs.add("/root/.nix-profile/bin");
        binDirs.add(RUNTIME_STATE_DIR + "/bin");
        binDirs.add("/nix/var/nix/profiles/default/bin");

        List<String> dataDirs = new ArrayList<>();
        if (!"/root".equals(home)) {
            dataDirs.add(home + "/.local/share");
            dataDirs.add(home + "/.nix-profile/share");
        }
        if (!prof.isEmpty()) dataDirs.add(prof + "/share");
        dataDirs.add("/root/.local/share");
        dataDirs.add("/root/.nix-profile/share");
        dataDirs.add(RUNTIME_STATE_DIR + "/share");
        dataDirs.add("/nix/var/nix/profiles/default/share");
        dataDirs.add("/usr/local/share");
        dataDirs.add("/usr/share");

        /* Reversed on prepend so instance Nix profile schemas take priority over runtime schemas. */
        List<String> schemaRoots = new ArrayList<>();
        schemaRoots.add(RUNTIME_STATE_DIR + "/share/gsettings-schemas");
        schemaRoots.add("/root/.nix-profile/share/gsettings-schemas");
        if (!prof.isEmpty()) schemaRoots.add(prof + "/share/gsettings-schemas");

        StringBuilder sb = new StringBuilder(1024);
        sb.append("export WAYLAND_DISPLAY=\"${WAYLAND_DISPLAY:-wayland-0}\"\n");
        sb.append("export XDG_RUNTIME_DIR=\"${XDG_RUNTIME_DIR:-/run/user/0}\"\n");
        sb.append("if [ -z \"${HOME:-}\" ]; then export HOME=").append(GuestConfigLogic.shQuote(home)).append("; fi\n");
        sb.append("export XDG_SESSION_TYPE='wayland'\n");
        sb.append("export XDG_CURRENT_DESKTOP=\"${XDG_CURRENT_DESKTOP:-Oronix}\"\n");
        sb.append("export GDK_BACKEND='wayland,x11'\n");
        sb.append("export QT_QPA_PLATFORM='wayland;xcb'\n");
        sb.append("export GTK_USE_PORTAL='0'\n");
        sb.append("export GDK_DEBUG='no-portals'\n");
        sb.append("unset QT_QPA_PLATFORMTHEME\n");

        sb.append("for _d in");
        for (int i = binDirs.size() - 1; i >= 0; i--) {
            sb.append(' ').append(GuestConfigLogic.shQuote(binDirs.get(i)));
        }
        sb.append("; do\n")
            .append("  if [ -d \"$_d\" ]; then\n")
            .append("    case \":${PATH:-}:\" in\n")
            .append("      *\":$_d:\"*) ;;\n")
            .append("      *) export PATH=\"$_d:${PATH:-/usr/bin:/bin}\" ;;\n")
            .append("    esac\n")
            .append("  fi\n")
            .append("done\n");

        sb.append("for _s in");
        for (String s : dataDirs) sb.append(' ').append(GuestConfigLogic.shQuote(s));
        sb.append("; do\n")
            .append("  if [ -d \"$_s\" ]; then\n")
            .append("    case \":${XDG_DATA_DIRS:-}:\" in\n")
            .append("      *\":$_s:\"*) ;;\n")
            .append("      *) export XDG_DATA_DIRS=\"${XDG_DATA_DIRS:+$XDG_DATA_DIRS:}$_s\" ;;\n")
            .append("    esac\n")
            .append("  fi\n")
            .append("done\n");

        sb.append("for _gs in");
        for (String sr : schemaRoots) {
            sb.append(' ').append(GuestConfigLogic.shQuote(sr)).append("/*/glib-2.0/schemas");
        }
        sb.append("; do\n")
            .append("  if [ -d \"$_gs\" ]; then\n")
            .append("    _gd=\"${_gs%/glib-2.0/schemas}\"\n")
            .append("    case \":${XDG_DATA_DIRS:-}:\" in\n")
            .append("      *\":$_gd:\"*) ;;\n")
            .append("      *) export XDG_DATA_DIRS=\"$_gd:${XDG_DATA_DIRS:-/usr/share}\" ;;\n")
            .append("    esac\n")
            .append("  fi\n")
            .append("done\n");
        sb.append("unset _d _s _gs _gd\n");

        sb.append("if ! command -v ").append(backend.cmdName).append(" >/dev/null 2>&1; then exit 127; fi\n");
        sb.append("_out=").append(GuestConfigLogic.shQuote(outGuestPath)).append('\n');
        sb.append("set --");
        for (int i = 1; i < argv.size(); i++) {
            sb.append(' ').append(GuestConfigLogic.shQuote(stripNul(argv.get(i))));
        }
        sb.append('\n');
        sb.append("exec ").append(backend.cmdName).append(" \"$@\" > \"$_out\"\n");
        return sb.toString();
    }

    /**
     * Parses newline-separated absolute paths emitted by {@code zenity} / {@code kdialog}.
     * Preserves spaces and UTF-8 characters inside filenames while ignoring blank or non-absolute lines.
     */
    public static List<String> parseOutputPaths(String rawOutput, boolean multiple) {
        if (rawOutput == null || rawOutput.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        int start = 0;
        int n = rawOutput.length();
        while (start < n) {
            int nl = rawOutput.indexOf('\n', start);
            int end = nl >= 0 ? nl : n;
            if (end > start && rawOutput.charAt(end - 1) == '\r') end--;
            if (end > start) {
                String line = rawOutput.substring(start, end);
                if (line.startsWith("/") && line.indexOf('\0') < 0) {
                    out.add(line);
                    if (!multiple) break;
                }
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return out;
    }

    /** Encodes absolute guest paths to RFC 3986 {@code file://} URIs via {@link DbusCodec#fileUri}. */
    public static List<String> encodeFileUris(List<String> paths) {
        if (paths == null || paths.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>(paths.size());
        for (String p : paths) {
            if (p != null && p.startsWith("/") && p.indexOf('\0') < 0) {
                out.add(DbusCodec.fileUri(p));
            }
        }
        return out;
    }

    /** Classifies the native chooser process exit status, stdout output, and stderr diagnostics. */
    public static NativeResult classifyResult(int exitCode, String rawOutput,
                                              String stderrOutput, boolean multiple) {
        String stderrSum = summarizeStderr(stderrOutput);
        if (exitCode == EXIT_NOT_FOUND) {
            return new NativeResult(ResultKind.NOT_INSTALLED, Collections.emptyList(),
                Collections.emptyList(), exitCode, stderrSum);
        }
        if (exitCode == 0) {
            List<String> paths = parseOutputPaths(rawOutput, multiple);
            if (!paths.isEmpty()) {
                return new NativeResult(ResultKind.SELECTED, paths, encodeFileUris(paths), exitCode, stderrSum);
            }
            if (rawOutput == null || rawOutput.trim().isEmpty()) {
                return new NativeResult(ResultKind.CANCELLED, Collections.emptyList(),
                    Collections.emptyList(), exitCode, stderrSum);
            }
            return new NativeResult(ResultKind.ERROR, Collections.emptyList(),
                Collections.emptyList(), exitCode, stderrSum);
        }
        if (exitCode == 1 && !hasFatalBackendError(stderrOutput)) {
            return new NativeResult(ResultKind.CANCELLED, Collections.emptyList(),
                Collections.emptyList(), exitCode, stderrSum);
        }
        return new NativeResult(ResultKind.ERROR, Collections.emptyList(),
            Collections.emptyList(), exitCode, stderrSum);
    }

    static boolean hasFatalBackendError(String stderrOutput) {
        if (stderrOutput == null || stderrOutput.isEmpty()) return false;
        String[] lines = stderrOutput.split("\\r?\\n");
        for (String line : lines) {
            String lower = line.toLowerCase(Locale.US);
            if (lower.contains(BENIGN_QT_WAYLAND_ACTIVATE)) continue;
            for (String hint : FATAL_STDERR_HINTS) {
                if (lower.contains(hint)) return true;
            }
        }
        return false;
    }

    static String summarizeStderr(String stderrOutput) {
        if (stderrOutput == null || stderrOutput.isEmpty()) return "";
        String cleaned = stderrOutput.replace('\r', '\n').trim();
        if (cleaned.length() > 400) cleaned = cleaned.substring(cleaned.length() - 400);
        return cleaned;
    }

    private static final class GlobExpansion {
        final List<String> globs;
        final boolean hasWildcard;
        final boolean hasAsterisk;
        final boolean hadUnmappedMime;

        GlobExpansion(List<String> globs, boolean hasWildcard, boolean hasAsterisk, boolean hadUnmappedMime) {
            this.globs = globs;
            this.hasWildcard = hasWildcard;
            this.hasAsterisk = hasAsterisk;
            this.hadUnmappedMime = hadUnmappedMime;
        }
    }

    private static GlobExpansion expandFilterToGlobs(DbusCodec.FileFilter filter) {
        Set<String> globs = new LinkedHashSet<>();
        boolean wildcard = false;
        boolean asterisk = false;
        boolean unmappedMime = false;
        for (String g : filter.globs) {
            if (globs.size() >= MAX_PATTERNS_PER_FILTER) break;
            if (!isSafeGlobPattern(g)) continue;
            if ("*".equals(g) || "*.*".equals(g)) wildcard = true;
            if (g.indexOf('*') >= 0) asterisk = true;
            globs.add(g);
        }
        for (String m : filter.mimes) {
            if (globs.size() >= MAX_PATTERNS_PER_FILTER) break;
            String ml = m.trim().toLowerCase(Locale.US);
            if ("*/*".equals(ml)) {
                globs.add("*");
                wildcard = true;
                asterisk = true;
            } else {
                List<String> mapped = MIME_TO_GLOBS.get(ml);
                if (mapped != null) {
                    for (String mg : mapped) {
                        if (globs.size() >= MAX_PATTERNS_PER_FILTER) break;
                        if (mg.indexOf('*') >= 0) asterisk = true;
                        globs.add(mg);
                    }
                } else {
                    unmappedMime = true;
                }
            }
        }
        return new GlobExpansion(new ArrayList<>(globs), wildcard, asterisk, unmappedMime);
    }

    private static boolean isSafeGlobPattern(String p) {
        if (p == null || p.isEmpty() || p.length() > 128) return false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '|' || c == '(' || c == ')' || c == ';' || c == '\\') return false;
        }
        return true;
    }

    private static boolean isSafeMimeType(String m) {
        if (m == null || m.length() < 3 || m.length() > 128) return false;
        int slash = m.indexOf('/');
        if (slash <= 0 || slash >= m.length() - 1 || m.indexOf('/', slash + 1) >= 0) return false;
        for (int i = 0; i < m.length(); i++) {
            char c = m.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '/' || c == '-' || c == '.' || c == '+' || c == '_' || c == '*';
            if (!ok) return false;
        }
        return true;
    }

    private static String sanitizeUiText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 256));
        for (int i = 0; i < raw.length() && sb.length() < 256; i++) {
            char c = raw.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20 && c != 0x7f) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String sanitizeZenityFilterName(String raw) {
        return sanitizeUiText(raw).replace('|', '-').trim();
    }

    private static String sanitizeKdialogFilterName(String raw) {
        String s = sanitizeUiText(raw)
            .replace('\\', ' ')
            .replace('|', '-')
            .replace('(', '[')
            .replace(')', ']');
        while (s.contains(";;")) s = s.replace(";;", ";");
        return s.trim();
    }

    private static String sanitizeSaveName(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return DbusCodec.sanitizeFileName(raw, "");
    }

    private static String sanitizeAbsolutePath(String raw) {
        if (raw == null || raw.isEmpty() || !raw.startsWith("/")) return "";
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') return "";
        }
        return raw;
    }

    private static boolean isSingleLineSafePath(String p) {
        if (p == null || p.isEmpty() || !p.startsWith("/")) return false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    private static String trimTrailingSlashes(String p) {
        int end = p.length();
        while (end > 1 && p.charAt(end - 1) == '/') end--;
        return end == p.length() ? p : p.substring(0, end);
    }

    private static String ensureTrailingSlash(String p) {
        return p.endsWith("/") ? p : (p + "/");
    }

    private static String stripNul(String s) {
        return s == null ? "" : s.replace("\0", "");
    }

    private static String optString(Map<String, DbusCodec.Variant> opts, String key) {
        if (opts == null) return "";
        DbusCodec.Variant v = opts.get(key);
        return (v != null && "s".equals(v.sig) && v.value instanceof String) ? (String) v.value : "";
    }

    private static boolean optBool(Map<String, DbusCodec.Variant> opts, String key) {
        if (opts == null) return false;
        DbusCodec.Variant v = opts.get(key);
        return v != null && "b".equals(v.sig) && Boolean.TRUE.equals(v.value);
    }

    private static Map<String, List<String>> buildMimeToGlobs() {
        Map<String, List<String>> m = new HashMap<>();
        m.put("text/plain", Arrays.asList("*.txt", "*.log", "*.conf"));
        m.put("text/markdown", Arrays.asList("*.md", "*.markdown"));
        m.put("text/html", Arrays.asList("*.html", "*.htm"));
        m.put("text/css", Collections.singletonList("*.css"));
        m.put("text/csv", Collections.singletonList("*.csv"));
        m.put("text/xml", Collections.singletonList("*.xml"));
        m.put("application/xml", Collections.singletonList("*.xml"));
        m.put("application/json", Collections.singletonList("*.json"));
        m.put("application/pdf", Collections.singletonList("*.pdf"));
        m.put("application/zip", Collections.singletonList("*.zip"));
        m.put("application/gzip", Arrays.asList("*.gz", "*.tgz"));
        m.put("application/x-tar", Collections.singletonList("*.tar"));
        m.put("application/x-yaml", Arrays.asList("*.yaml", "*.yml"));
        m.put("text/yaml", Arrays.asList("*.yaml", "*.yml"));
        m.put("image/png", Collections.singletonList("*.png"));
        m.put("image/jpeg", Arrays.asList("*.jpg", "*.jpeg"));
        m.put("image/webp", Collections.singletonList("*.webp"));
        m.put("image/gif", Collections.singletonList("*.gif"));
        m.put("image/bmp", Collections.singletonList("*.bmp"));
        m.put("image/svg+xml", Collections.singletonList("*.svg"));
        m.put("image/*", Arrays.asList("*.png", "*.jpg", "*.jpeg", "*.webp", "*.gif", "*.bmp", "*.svg"));
        m.put("audio/*", Arrays.asList("*.mp3", "*.flac", "*.wav", "*.ogg", "*.m4a", "*.opus"));
        m.put("video/*", Arrays.asList("*.mp4", "*.mkv", "*.webm", "*.avi", "*.mov"));
        return Collections.unmodifiableMap(m);
    }
}
