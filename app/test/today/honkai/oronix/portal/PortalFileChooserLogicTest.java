package today.honkai.oronix.portal;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.display.ExternalDisplayLogic;

public final class PortalFileChooserLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object actual, Object expected, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testPolicyMatrix() {
        String nat = ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE;
        String saf = ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF;

        /* Linux native mode (default): native chooser always, never export GTK_USE_PORTAL=1 */
        check(PortalFileChooserLogic.shouldUseNativeChooser(nat, false, false), "native local -> native");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(nat, false, false), "native local -> no GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(nat, true, false), "native projecting -> native");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(nat, true, false), "native projecting -> no GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(nat, false, true), "native casting -> native");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(nat, false, true), "native casting -> no GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(nat, true, true), "native both -> native");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(nat, true, true), "native both -> no GTK_USE_PORTAL");

        /* Android SAF opt-in: SAF only on local display when neither projecting nor casting */
        check(!PortalFileChooserLogic.shouldUseNativeChooser(saf, false, false), "saf local -> SAF");
        check(PortalFileChooserLogic.shouldExportGtkUsePortal(saf, false, false), "saf local -> export GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(saf, true, false), "saf projecting -> native override");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(saf, true, false), "saf projecting -> no GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(saf, false, true), "saf casting -> native override");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(saf, false, true), "saf casting -> no GTK_USE_PORTAL");
        check(PortalFileChooserLogic.shouldUseNativeChooser(saf, true, true), "saf both -> native override");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal(saf, true, true), "saf both -> no GTK_USE_PORTAL");

        /* Null / unknown mode normalizes to Linux native */
        check(PortalFileChooserLogic.shouldUseNativeChooser(null, false, false), "null -> native");
        check(!PortalFileChooserLogic.shouldExportGtkUsePortal("unknown", false, false), "unknown -> no GTK_USE_PORTAL");
        check(!PortalFileChooserLogic.shouldUseNativeChooser("  ANDROID_SAF ", false, false), "trim/case android_saf");

        /* Sequential backend retry policy */
        check(PortalFileChooserLogic.shouldTryNextBackend(PortalFileChooserLogic.ResultKind.NOT_INSTALLED),
            "NOT_INSTALLED retries next backend");
        check(PortalFileChooserLogic.shouldTryNextBackend(PortalFileChooserLogic.ResultKind.ERROR),
            "ERROR retries next backend");
        check(!PortalFileChooserLogic.shouldTryNextBackend(PortalFileChooserLogic.ResultKind.SELECTED),
            "SELECTED stops backend loop");
        check(!PortalFileChooserLogic.shouldTryNextBackend(PortalFileChooserLogic.ResultKind.CANCELLED),
            "CANCELLED stops backend loop");
    }

    private static void testCancelGateConcurrency() throws Exception {
        /* 1. Normal exit: reap starts before cancel -> tryBeginKill() refuses to kill recycled PID */
        PortalFileChooserLogic.CancelGate g1 = new PortalFileChooserLogic.CancelGate();
        g1.awaitKillAndMarkReaping();
        check(!g1.tryBeginKill(), "kill rejected once reap started");

        /* 2. Cancel in flight: awaitKillAndMarkReaping() waits until finishKill() completes */
        PortalFileChooserLogic.CancelGate g2 = new PortalFileChooserLogic.CancelGate();
        check(g2.tryBeginKill(), "first tryBeginKill succeeds");
        check(!g2.tryBeginKill(), "duplicate tryBeginKill rejected");
        AtomicBoolean killDone = new AtomicBoolean(false);
        AtomicBoolean reapObservedKillDone = new AtomicBoolean(false);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerDone = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            workerStarted.countDown();
            g2.awaitKillAndMarkReaping();
            reapObservedKillDone.set(killDone.get());
            workerDone.countDown();
        });
        worker.start();
        check(workerStarted.await(2, TimeUnit.SECONDS), "worker started");
        Thread.sleep(25);
        check(!workerDone.await(1, TimeUnit.MILLISECONDS), "worker holds zombie until kill finishes");
        killDone.set(true);
        g2.finishKill();
        check(workerDone.await(2, TimeUnit.SECONDS), "worker unblocked after finishKill");
        check(reapObservedKillDone.get(), "reap waited for kill completion");

        /* 3. Stress test 200 concurrent cancel-vs-reap races */
        for (int i = 0; i < 200; i++) {
            PortalFileChooserLogic.CancelGate gate = new PortalFileChooserLogic.CancelGate();
            AtomicBoolean reaped = new AtomicBoolean(false);
            AtomicBoolean killRunning = new AtomicBoolean(false);
            AtomicBoolean violation = new AtomicBoolean(false);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            Thread tKill = new Thread(() -> {
                try {
                    start.await();
                    if (gate.tryBeginKill()) {
                        try {
                            killRunning.set(true);
                            if (reaped.get()) violation.set(true);
                            Thread.yield();
                            if (reaped.get()) violation.set(true);
                        } finally {
                            killRunning.set(false);
                            gate.finishKill();
                        }
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
            Thread tReap = new Thread(() -> {
                try {
                    start.await();
                    gate.awaitKillAndMarkReaping();
                    if (killRunning.get()) violation.set(true);
                    reaped.set(true);
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
            tKill.start();
            tReap.start();
            start.countDown();
            check(done.await(5, TimeUnit.SECONDS), "stress iteration " + i + " finished");
            check(!violation.get(), "zero PID-reuse race violation on iteration " + i);
        }
    }

    private static void testDbusOptionExtractionAndInitialPath() {
        Map<String, DbusCodec.Variant> opts = new LinkedHashMap<>();
        opts.put("accept_label", new DbusCodec.Variant("s", "Open Project"));
        opts.put("multiple", new DbusCodec.Variant("b", Boolean.TRUE));
        opts.put("directory", new DbusCodec.Variant("b", Boolean.TRUE));
        opts.put("current_folder", new DbusCodec.Variant("ay", "/home/alice/my repo\0".getBytes(StandardCharsets.UTF_8)));
        opts.put("current_name", new DbusCodec.Variant("s", "ignored.txt"));

        PortalFileChooserLogic.ChooserRequest openDir =
            PortalFileChooserLogic.ChooserRequest.fromDbusCall(false, "Select Folder\nLine2", opts);
        check(!openDir.save, "openDir.save=false");
        checkEq(openDir.title, "Select Folder Line2", "title control chars sanitized");
        checkEq(openDir.acceptLabel, "Open Project", "accept_label extracted");
        check(openDir.multiple, "multiple=true");
        check(openDir.directory, "directory=true");
        checkEq(openDir.currentFolder, "/home/alice/my repo", "current_folder decoded");
        checkEq(openDir.currentName, "", "OpenFile ignores current_name");
        checkEq(PortalFileChooserLogic.resolveInitialPath(openDir, "/home/alice"),
            "/home/alice/my repo/", "OpenFile appends trailing slash");

        /* SaveFile precedence: current_file > current_folder + current_name > defaultHome + current_name */
        Map<String, DbusCodec.Variant> saveOpts = new LinkedHashMap<>();
        saveOpts.put("multiple", new DbusCodec.Variant("b", Boolean.TRUE));
        saveOpts.put("directory", new DbusCodec.Variant("b", Boolean.TRUE));
        saveOpts.put("current_name", new DbusCodec.Variant("s", "../../notes.md"));
        saveOpts.put("current_folder", new DbusCodec.Variant("ay", "/root/docs/\0".getBytes(StandardCharsets.UTF_8)));
        PortalFileChooserLogic.ChooserRequest saveFolderName =
            PortalFileChooserLogic.ChooserRequest.fromDbusCall(true, "Save As", saveOpts);
        check(saveFolderName.save && !saveFolderName.multiple && !saveFolderName.directory,
            "SaveFile clears multiple/directory");
        checkEq(saveFolderName.currentName, "notes.md", "SaveFile sanitizes current_name traversal");
        checkEq(PortalFileChooserLogic.resolveInitialPath(saveFolderName, "/root"),
            "/root/docs/notes.md", "SaveFile joins current_folder + current_name");

        saveOpts.put("current_file", new DbusCodec.Variant("ay", "/mnt/sdcard/existing.rs\0".getBytes(StandardCharsets.UTF_8)));
        PortalFileChooserLogic.ChooserRequest saveCurFile =
            PortalFileChooserLogic.ChooserRequest.fromDbusCall(true, "Save", saveOpts);
        checkEq(PortalFileChooserLogic.resolveInitialPath(saveCurFile, "/root"),
            "/mnt/sdcard/existing.rs", "SaveFile current_file takes precedence");

        PortalFileChooserLogic.ChooserRequest saveOnlyName =
            new PortalFileChooserLogic.ChooserRequest(true, "", "", false, false, "out.txt", "", "", null);
        checkEq(PortalFileChooserLogic.resolveInitialPath(saveOnlyName, "/home/dev"),
            "/home/dev/out.txt", "SaveFile falls back to home + current_name");

        PortalFileChooserLogic.ChooserRequest openRoot =
            new PortalFileChooserLogic.ChooserRequest(false, "", "", false, false, "", "/", "", null);
        checkEq(PortalFileChooserLogic.resolveInitialPath(openRoot, "/root"), "/", "root stays /");

        PortalFileChooserLogic.ChooserRequest openRelativeBad =
            new PortalFileChooserLogic.ChooserRequest(false, "", "", false, false, "", "relative/path", "", null);
        checkEq(PortalFileChooserLogic.resolveInitialPath(openRelativeBad, "/home/dev/"),
            "/home/dev/", "relative current_folder ignored -> home/");
    }

    private static void testZenityArgvAndFilterCaps() {
        List<DbusCodec.FileFilter> filters = Arrays.asList(
            new DbusCodec.FileFilter("Rust | Source", Arrays.asList("*.rs", "*.toml"), Collections.emptyList()),
            new DbusCodec.FileFilter("Images", Collections.emptyList(), Arrays.asList("image/png", "image/jpeg")),
            new DbusCodec.FileFilter("Custom", Collections.emptyList(), Collections.singletonList("application/x-custom-foo"))
        );

        /* Open multiple files with filters + leading-dash title */
        PortalFileChooserLogic.ChooserRequest openMulti = new PortalFileChooserLogic.ChooserRequest(
            false, "-Open Files", "", true, false, "", "/root/src", "", filters);
        List<String> zOpen = PortalFileChooserLogic.buildZenityArgv(openMulti, "/root");
        checkEq(zOpen.get(0), "zenity", "z0");
        check(zOpen.contains("--file-selection"), "has --file-selection");
        check(zOpen.contains("--multiple"), "has --multiple");
        check(zOpen.contains("--separator=\n"), "has --separator=LF");
        check(zOpen.contains("--title=-Open Files"), "single-token --title= handles leading dash");
        check(zOpen.contains("--filename=/root/src/"), "trailing slash on open folder");
        check(zOpen.contains("--file-filter=Rust - Source | *.rs *.toml"), "pipe sanitized in filter name");
        check(zOpen.contains("--file-filter=Images | *.png *.jpg *.jpeg"), "known MIME mapped to globs");
        check(zOpen.contains("--file-filter=All Files | *"), "unmapped MIME adds All Files fallback");
        check(!zOpen.contains("--confirm-overwrite"), "no --confirm-overwrite");
        check(!zOpen.contains("--save"), "open has no --save");

        /* Save file: Zenity 4 compatible (NO --confirm-overwrite, NO --ok-label) */
        PortalFileChooserLogic.ChooserRequest saveReq = new PortalFileChooserLogic.ChooserRequest(
            true, "Save File", "Export", false, false, "-draft.rs", "/root/src", "",
            Collections.singletonList(new DbusCodec.FileFilter("Rust", Collections.singletonList("*.rs"), null)));
        List<String> zSave = PortalFileChooserLogic.buildZenityArgv(saveReq, "/root");
        check(zSave.contains("--file-selection") && zSave.contains("--save"), "save flags present");
        check(zSave.contains("--filename=/root/src/-draft.rs"), "save filename joined safely");
        check(zSave.contains("--file-filter=Rust | *.rs"), "save filter");
        for (String arg : zSave) {
            check(!arg.contains("confirm-overwrite"), "Zenity 4 forbidden flag absent: " + arg);
            check(!arg.contains("ok-label"), "Zenity 4 forbidden ok-label absent: " + arg);
        }

        /* Directory mode omits file filters */
        PortalFileChooserLogic.ChooserRequest dirReq = new PortalFileChooserLogic.ChooserRequest(
            false, "Pick Folder", "", true, true, "", "/mnt/sdcard", "", filters);
        List<String> zDir = PortalFileChooserLogic.buildZenityArgv(dirReq, "/root");
        check(zDir.contains("--directory") && zDir.contains("--multiple"), "directory + multiple");
        for (String arg : zDir) {
            check(!arg.startsWith("--file-filter="), "directory mode omits file-filter: " + arg);
        }

        /* Defense-in-depth cap on filters & patterns per filter in PortalFileChooserLogic */
        List<DbusCodec.FileFilter> hugeFilters = new ArrayList<>();
        List<String> hugeGlobs = new ArrayList<>();
        for (int i = 0; i < 100; i++) hugeGlobs.add("*.g" + i);
        for (int i = 0; i < 100; i++) {
            hugeFilters.add(new DbusCodec.FileFilter("F" + i, i == 0 ? hugeGlobs : Collections.singletonList("*.x" + i), null));
        }
        PortalFileChooserLogic.ChooserRequest hugeReq = new PortalFileChooserLogic.ChooserRequest(
            false, "Many", "", false, false, "", "/root", "", hugeFilters);
        checkEq(hugeReq.filters.size(), PortalFileChooserLogic.MAX_FILTERS, "ChooserRequest caps filter count");
        List<String> zHuge = PortalFileChooserLogic.buildZenityArgv(hugeReq, "/root");
        int filterFlagCount = 0;
        for (String arg : zHuge) {
            if (arg.startsWith("--file-filter=")) {
                filterFlagCount++;
                if (arg.startsWith("--file-filter=F0 | ")) {
                    String[] pats = arg.substring("--file-filter=F0 | ".length()).split(" ");
                    checkEq(pats.length, PortalFileChooserLogic.MAX_PATTERNS_PER_FILTER, "Zenity caps patterns per filter");
                }
            }
        }
        checkEq(filterFlagCount, PortalFileChooserLogic.MAX_FILTERS, "Zenity emits at most MAX_FILTERS");
    }

    private static void testKdialogArgv() {
        List<DbusCodec.FileFilter> filters = Arrays.asList(
            new DbusCodec.FileFilter("Rust (2024)", Arrays.asList("*.rs", "*.toml"), Collections.emptyList()),
            new DbusCodec.FileFilter("All Files", Collections.singletonList("*"), Collections.emptyList())
        );

        /* Open multiple */
        PortalFileChooserLogic.ChooserRequest openMulti = new PortalFileChooserLogic.ChooserRequest(
            false, "Open", "", true, false, "", "/root/proj", "", filters);
        List<String> kOpen = PortalFileChooserLogic.buildKdialogArgv(openMulti, "/root");
        checkEq(kOpen, Arrays.asList(
            "kdialog", "--title", "Open", "--multiple", "--separate-output",
            "--getopenfilename", "--", "/root/proj/", "Rust [2024] (*.rs *.toml);;All Files (*)"),
            "kdialog open multiple argv");

        /* Leading-dash title uses --title=... */
        PortalFileChooserLogic.ChooserRequest dashTitle = new PortalFileChooserLogic.ChooserRequest(
            true, "-Save", "", false, false, "-out.txt", "/root", "", Collections.emptyList());
        List<String> kSave = PortalFileChooserLogic.buildKdialogArgv(dashTitle, "/root");
        checkEq(kSave, Arrays.asList(
            "kdialog", "--title=-Save", "--getsavefilename", "--", "/root/-out.txt"),
            "kdialog save with leading-dash title & filename");

        /* Open directory omits filter */
        PortalFileChooserLogic.ChooserRequest openDir = new PortalFileChooserLogic.ChooserRequest(
            false, "Folder", "", false, true, "", "/mnt/sdcard", "", filters);
        List<String> kDir = PortalFileChooserLogic.buildKdialogArgv(openDir, "/root");
        checkEq(kDir, Arrays.asList(
            "kdialog", "--title", "Folder", "--getexistingdirectory", "--", "/mnt/sdcard/"),
            "kdialog directory argv");

        /* Exact-filename filters lacking '*' append All Files (*) so kdialog.cpp's filter.contains("*") holds */
        List<DbusCodec.FileFilter> exactNames = Collections.singletonList(
            new DbusCodec.FileFilter("Build\\nManifest\\File",
                Arrays.asList("Cargo.toml", "Makefile", "flake.nix", "bad\\pat"), Collections.emptyList()));
        String kExact = PortalFileChooserLogic.formatKdialogFilter(exactNames);
        checkEq(kExact, "Build nManifest File (Cargo.toml Makefile flake.nix);;All Files (*)",
            "kdialog exact-filename filter appends All Files (*) and sanitizes backslashes");
        check(kExact.contains("*") && !kExact.contains("\\"), "kdialog filter has '*' and zero backslashes");

        /* Pure unmapped MIME filter passed space-separated */
        List<DbusCodec.FileFilter> pureMime = Collections.singletonList(
            new DbusCodec.FileFilter("Blender", Collections.emptyList(),
                Arrays.asList("application/x-blender", "application/x-blend2")));
        checkEq(PortalFileChooserLogic.formatKdialogFilter(pureMime),
            "application/x-blender application/x-blend2", "kdialog pure MIME filter");
    }

    private static void testOutputParsingAndClassification() {
        List<String> multi = PortalFileChooserLogic.parseOutputPaths(
            "/root/file one.rs\n\n/mnt/sdcard/中文 #1?%.png\r\nrelative/junk\n/root/trailing \n", true);
        checkEq(multi, Arrays.asList("/root/file one.rs", "/mnt/sdcard/中文 #1?%.png", "/root/trailing "),
            "parseOutputPaths preserves spaces/UTF-8 and drops blank/relative");

        List<String> single = PortalFileChooserLogic.parseOutputPaths("/root/a.txt\n/root/b.txt\n", false);
        checkEq(single, Collections.singletonList("/root/a.txt"), "multiple=false keeps first path only");

        PortalFileChooserLogic.NativeResult sel = PortalFileChooserLogic.classifyResult(
            0, "/root/a b.rs\n/mnt/sdcard/测试#1.txt\n", "Gtk-WARNING: harmless", true);
        checkEq(sel.kind, PortalFileChooserLogic.ResultKind.SELECTED, "exit 0 valid paths -> SELECTED");
        checkEq(sel.uris, Arrays.asList(
            "file:///root/a%20b.rs",
            "file:///mnt/sdcard/%E6%B5%8B%E8%AF%95%231.txt"), "RFC 3986 file:// URIs");

        PortalFileChooserLogic.NativeResult cancel1 = PortalFileChooserLogic.classifyResult(1, "", "", false);
        checkEq(cancel1.kind, PortalFileChooserLogic.ResultKind.CANCELLED, "exit 1 -> CANCELLED");

        /* Benign Qt6 Wayland requestActivate warning on Cancel must remain CANCELLED */
        PortalFileChooserLogic.NativeResult cancelQtWayland = PortalFileChooserLogic.classifyResult(
            1, "", "qt.qpa.wayland: Wayland does not support QWindow::requestActivate()\n", false);
        checkEq(cancelQtWayland.kind, PortalFileChooserLogic.ResultKind.CANCELLED,
            "benign qt.qpa.wayland requestActivate warning remains CANCELLED");

        PortalFileChooserLogic.NativeResult cancelEmpty = PortalFileChooserLogic.classifyResult(0, "\n\n", "", false);
        checkEq(cancelEmpty.kind, PortalFileChooserLogic.ResultKind.CANCELLED, "exit 0 empty -> CANCELLED");

        PortalFileChooserLogic.NativeResult notInstalled = PortalFileChooserLogic.classifyResult(127, "", "", false);
        checkEq(notInstalled.kind, PortalFileChooserLogic.ResultKind.NOT_INSTALLED, "exit 127 -> NOT_INSTALLED");

        /* Locale-invariant fatal startup stderr prefixes on exit 1 -> ERROR */
        String[] fatalStderrs = {
            "Gtk-WARNING **: Failed to open display",
            "This option is not available. Please see --help",
            "Gtk-ERROR **: failed to init",
            "Gdk-ERROR **: lost connection",
            "GLib-GIO-ERROR **: Settings schema missing",
            "gsettings schema org.gtk.Settings.FileChooser not installed",
            "No schemas installed",
            "Failed to realize surface",
            "qt.qpa.xcb: could not connect to display",
            "qt.qpa.plugin: Could not find platform plugin",
            "qt.qpa.wayland: Failed to initialize EGL display"
        };
        for (String err : fatalStderrs) {
            PortalFileChooserLogic.NativeResult r = PortalFileChooserLogic.classifyResult(1, "", err, false);
            checkEq(r.kind, PortalFileChooserLogic.ResultKind.ERROR, "exit 1 fatal stderr -> ERROR: " + err);
        }

        PortalFileChooserLogic.NativeResult crash = PortalFileChooserLogic.classifyResult(
            139, "", "Segmentation fault", false);
        checkEq(crash.kind, PortalFileChooserLogic.ResultKind.ERROR, "exit 139 -> ERROR");

        PortalFileChooserLogic.NativeResult garbageOut = PortalFileChooserLogic.classifyResult(
            0, "not-a-path\n", "", false);
        checkEq(garbageOut.kind, PortalFileChooserLogic.ResultKind.ERROR, "exit 0 garbage -> ERROR");
    }

    private static void testShellScriptSafetyEnvPathAndFallback() throws Exception {
        if (!new File("/bin/sh").canExecute()) return;

        Path tmp = Files.createTempDirectory("oronix-fc-test-");
        try {
            Path profDir = tmp.resolve("nix-prof");
            Path profBin = profDir.resolve("bin");
            Path homeDir = tmp.resolve("o'neil home");
            Path homeNixBin = homeDir.resolve(".nix-profile/bin");
            Path homeLocalBin = homeDir.resolve(".local/bin");
            Files.createDirectories(profBin);
            Files.createDirectories(homeNixBin);
            Files.createDirectories(homeLocalBin);

            Path outZ = tmp.resolve("native-1-zenity.out");
            Path outK = tmp.resolve("native-1-kdialog.out");
            Path pwnFile = tmp.resolve("pwned");
            Path argsDump = tmp.resolve("args.dump");

            /* Adversarial payload attempting command substitution, backticks, quote breakout, var expansion */
            String evilTitle = "Open $(touch " + pwnFile + ") `touch " + pwnFile + "` 'q' \"dq\" ; $HOME";
            String evilFolder = "/root/dir 'with' $(touch " + pwnFile + ") $HOME";
            PortalFileChooserLogic.ChooserRequest req = new PortalFileChooserLogic.ChooserRequest(
                false, evilTitle, "", true, false, "", evilFolder, "",
                Collections.singletonList(new DbusCodec.FileFilter("Code $(id)", Collections.singletonList("*.rs"), null)));

            String zScript = PortalFileChooserLogic.buildBackendScript(
                PortalFileChooserLogic.Backend.ZENITY, req, homeDir.toString(),
                profDir.toString(), "/run/user/0/portal/native-1-zenity.out");
            String kScript = PortalFileChooserLogic.buildBackendScript(
                PortalFileChooserLogic.Backend.KDIALOG, req, homeDir.toString(),
                profDir.toString(), "/run/user/0/portal/native-1-kdialog.out");

            check(zScript.contains("export GTK_USE_PORTAL='0'"), "script sets GTK_USE_PORTAL=0");
            check(zScript.contains("export GDK_DEBUG='no-portals'"), "script sets GDK_DEBUG=no-portals");
            check(zScript.contains("unset QT_QPA_PLATFORMTHEME"), "script unsets QT_QPA_PLATFORMTHEME");
            check(zScript.contains("export GDK_BACKEND='wayland,x11'"), "script sets GDK_BACKEND=wayland,x11");
            check(zScript.contains("export QT_QPA_PLATFORM='wayland;xcb'"), "script sets QT_QPA_PLATFORM=wayland;xcb");
            check(zScript.contains("if [ -z \"${HOME:-}\" ]; then export HOME="), "HOME fallback uses POSIX if guard");

            String zRunnable = zScript.replace("'/run/user/0/portal/native-1-zenity.out'",
                "'" + outZ.toAbsolutePath().toString().replace("'", "'\\''") + "'");
            String kRunnable = kScript.replace("'/run/user/0/portal/native-1-kdialog.out'",
                "'" + outK.toAbsolutePath().toString().replace("'", "'\\''") + "'");

            /* 1. Put a shadowing zenity in homeLocalBin and preferred zenity in profBin to prove PATH precedence! */
            Path shadowZenity = homeLocalBin.resolve("zenity");
            Files.write(shadowZenity, "#!/bin/sh\necho 'WRONG_SHADOW_ZENITY' >&2\nexit 99\n".getBytes(StandardCharsets.UTF_8));
            shadowZenity.toFile().setExecutable(true);

            Path mockZenity = profBin.resolve("zenity");
            String zenityBody = "#!/bin/sh\n"
                + "{\n"
                + "  printf 'HOME=[%s]\\n' \"${HOME:-}\"\n"
                + "  printf 'PATH=[%s]\\n' \"${PATH:-}\"\n"
                + "  printf 'GTK_USE_PORTAL=%s\\n' \"${GTK_USE_PORTAL:-}\"\n"
                + "  printf 'GDK_DEBUG=%s\\n' \"${GDK_DEBUG:-}\"\n"
                + "  printf 'QT_QPA_PLATFORMTHEME=%s\\n' \"${QT_QPA_PLATFORMTHEME:-UNSET}\"\n"
                + "  printf 'GDK_BACKEND=%s\\n' \"${GDK_BACKEND:-}\"\n"
                + "  printf 'QT_QPA_PLATFORM=%s\\n' \"${QT_QPA_PLATFORM:-}\"\n"
                + "  for a in \"$@\"; do printf 'ARG:[%s]\\n' \"$a\"; done\n"
                + "} > '" + argsDump.toAbsolutePath().toString().replace("'", "'\\''") + "'\n"
                + "printf 'Gtk-Message: noisy stderr warning\\n' >&2\n"
                + "printf '/root/hello world.rs\\n/mnt/sdcard/文档.txt\\n'\n"
                + "exit 0\n";
            Files.write(mockZenity, zenityBody.getBytes(StandardCharsets.UTF_8));
            mockZenity.toFile().setExecutable(true);

            /* Run with HOME UNSET to verify MEDIUM-1 fix (no literal single quotes around HOME!) */
            ProcRes r1 = runSh(zRunnable, "/usr/bin:/bin", null);
            checkEq(r1.exitCode, 0, "preferred profBin zenity ran instead of homeLocalBin shadow");
            check(!Files.exists(pwnFile), "zero shell injection executed");
            check(r1.stderr.contains("Gtk-Message: noisy stderr warning"), "stderr captured on pipe");
            String out1 = new String(Files.readAllBytes(outZ), StandardCharsets.UTF_8);
            PortalFileChooserLogic.NativeResult nr1 = PortalFileChooserLogic.classifyResult(r1.exitCode, out1, r1.stderr, true);
            checkEq(nr1.kind, PortalFileChooserLogic.ResultKind.SELECTED, "mock zenity selected");
            checkEq(nr1.paths, Arrays.asList("/root/hello world.rs", "/mnt/sdcard/文档.txt"),
                "stdout cleanly separated from stderr");

            String dumped = new String(Files.readAllBytes(argsDump), StandardCharsets.UTF_8);
            check(dumped.contains("HOME=[" + homeDir.toString() + "]\n"),
                "unset HOME receives exact unquoted path with apostrophe & space: " + dumped);
            int idxProf = dumped.indexOf(profBin.toString());
            int idxHomeNix = dumped.indexOf(homeNixBin.toString());
            int idxHomeLocal = dumped.indexOf(homeLocalBin.toString());
            check(idxProf > 0 && idxHomeNix > idxProf && idxHomeLocal > idxHomeNix,
                "PATH precedence: profBin > homeNixBin > homeLocalBin");
            check(dumped.contains("GTK_USE_PORTAL=0\n"), "child env GTK_USE_PORTAL=0");
            check(dumped.contains("GDK_DEBUG=no-portals\n"), "child env GDK_DEBUG=no-portals");
            check(dumped.contains("QT_QPA_PLATFORMTHEME=UNSET\n"), "child env QT_QPA_PLATFORMTHEME unset");
            check(dumped.contains("GDK_BACKEND=wayland,x11\n"), "child env GDK_BACKEND=wayland,x11");
            check(dumped.contains("QT_QPA_PLATFORM=wayland;xcb\n"), "child env QT_QPA_PLATFORM=wayland;xcb");
            check(dumped.contains("ARG:[--title=" + evilTitle + "]\n"), "literal evil title delivered verbatim");
            check(dumped.contains("ARG:[--filename=" + evilFolder + "/]\n"), "literal evil folder delivered verbatim");
            check(dumped.contains("ARG:[--separator=\n]\n"), "literal LF separator delivered verbatim");

            /* Preset HOME is preserved */
            ProcRes rHomeKeep = runSh(zRunnable, "/usr/bin:/bin", "/custom/preset");
            checkEq(rHomeKeep.exitCode, 0, "preset HOME run exit 0");
            String dumpedKeep = new String(Files.readAllBytes(argsDump), StandardCharsets.UTF_8);
            check(dumpedKeep.contains("HOME=[/custom/preset]\n"), "preset HOME preserved unchanged");

            /* 2. HIGH-3: zenity exits 1 with GTK display error -> classified ERROR -> tries kdialog -> succeeds! */
            Files.write(mockZenity,
                "#!/bin/sh\necho 'Gtk-WARNING **: Failed to open display' >&2\nexit 1\n".getBytes(StandardCharsets.UTF_8));
            Path mockKdialog = profBin.resolve("kdialog");
            Files.write(mockKdialog,
                "#!/bin/sh\nprintf '/home/alice/from-kdialog.rs\\n'\nexit 0\n".getBytes(StandardCharsets.UTF_8));
            mockKdialog.toFile().setExecutable(true);
            Files.deleteIfExists(outZ);
            Files.deleteIfExists(outK);

            ProcRes rZFail = runSh(zRunnable, "/usr/bin:/bin", null);
            PortalFileChooserLogic.NativeResult nrZFail =
                PortalFileChooserLogic.classifyResult(rZFail.exitCode, "", rZFail.stderr, true);
            checkEq(nrZFail.kind, PortalFileChooserLogic.ResultKind.ERROR, "zenity exit-1 display failure -> ERROR");
            check(PortalFileChooserLogic.shouldTryNextBackend(nrZFail.kind), "zenity exit-1 ERROR triggers kdialog retry");

            ProcRes rKOk = runSh(kRunnable, "/usr/bin:/bin", null);
            checkEq(rKOk.exitCode, 0, "kdialog fallback exit 0");
            String out2 = new String(Files.readAllBytes(outK), StandardCharsets.UTF_8);
            PortalFileChooserLogic.NativeResult nrKOk =
                PortalFileChooserLogic.classifyResult(rKOk.exitCode, out2, rKOk.stderr, true);
            checkEq(nrKOk.kind, PortalFileChooserLogic.ResultKind.SELECTED, "kdialog fallback SELECTED");
            checkEq(nrKOk.paths, Collections.singletonList("/home/alice/from-kdialog.rs"), "kdialog output captured");

            /* 3. Neither zenity nor kdialog present -> both exit 127 (use empty PATH so host /usr/bin/zenity is never invoked) */
            Files.deleteIfExists(mockZenity);
            Files.deleteIfExists(shadowZenity);
            Files.deleteIfExists(mockKdialog);
            Path emptyBin = tmp.resolve("empty-bin");
            Files.createDirectories(emptyBin);
            ProcRes rZMiss = runSh(zRunnable, emptyBin.toString(), null);
            ProcRes rKMiss = runSh(kRunnable, emptyBin.toString(), null);
            checkEq(rZMiss.exitCode, 127, "missing zenity -> exit 127");
            checkEq(rKMiss.exitCode, 127, "missing kdialog -> exit 127");
            checkEq(PortalFileChooserLogic.classifyResult(rZMiss.exitCode, "", rZMiss.stderr, true).kind,
                PortalFileChooserLogic.ResultKind.NOT_INSTALLED, "zenity 127 -> NOT_INSTALLED");
            checkEq(PortalFileChooserLogic.classifyResult(rKMiss.exitCode, "", rKMiss.stderr, true).kind,
                PortalFileChooserLogic.ResultKind.NOT_INSTALLED, "kdialog 127 -> NOT_INSTALLED");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static final class ProcRes {
        final int exitCode;
        final String stderr;
        ProcRes(int exitCode, String stderr) { this.exitCode = exitCode; this.stderr = stderr; }
    }

    private static ProcRes runSh(String script, String pathEnv, String homeEnv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
        pb.environment().put("PATH", pathEnv);
        pb.environment().remove("DISPLAY");
        pb.environment().remove("WAYLAND_DISPLAY");
        pb.environment().remove("XDG_RUNTIME_DIR");
        if (homeEnv == null) pb.environment().remove("HOME");
        else pb.environment().put("HOME", homeEnv);
        pb.environment().put("GTK_USE_PORTAL", "1");
        pb.environment().put("QT_QPA_PLATFORMTHEME", "xdgdesktopportal");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
        }
        int rc = p.waitFor();
        return new ProcRes(rc, new String(baos.toByteArray(), StandardCharsets.UTF_8));
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        testPolicyMatrix();
        testCancelGateConcurrency();
        testDbusOptionExtractionAndInitialPath();
        testZenityArgvAndFilterCaps();
        testKdialogArgv();
        testOutputParsingAndClassification();
        testShellScriptSafetyEnvPathAndFallback();
        System.out.println("PortalFileChooserLogicTest: " + passed + " checks passed");
    }
}
