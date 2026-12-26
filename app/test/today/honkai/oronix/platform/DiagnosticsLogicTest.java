package today.honkai.oronix.platform;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class DiagnosticsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testTermWsOriginValidation() {
        int port = 43210;

        /* Allowed: absent/blank Origin (non-browser loopback clients) */
        check(DiagnosticsLogic.isAllowedTermWsOrigin(null, port), "null header allowed");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("", port), "empty header allowed");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("   \t ", port), "blank header allowed");

        /* Allowed: exact same-origin 127.0.0.1 or localhost with exact port (case-insensitive scheme/host) */
        check(DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210", port), "exact 127.0.0.1");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("http://localhost:43210", port), "exact localhost");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("HTTP://127.0.0.1:43210", port), "uppercase scheme 127.0.0.1");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("Http://LocalHost:43210", port), "mixed case localhost");
        check(DiagnosticsLogic.isAllowedTermWsOrigin("  http://127.0.0.1:43210  ", port), "OWS trimmed");

        /* Rejected: literal "null" (sandboxed iframe) & other origins */
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("null", port), "literal null rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("NULL", port), "uppercase NULL rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://evil.com", port), "remote origin rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("file://", port), "file scheme rejected");

        /* Rejected: wrong scheme or port */
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("https://127.0.0.1:43210", port), "https rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("ws://127.0.0.1:43210", port), "ws scheme rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43211", port), "wrong port rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://localhost:8080", port), "wrong localhost port rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1", port), "missing port rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:043210", port), "leading-zero port rejected");

        /* Rejected: prefix spoofing, userinfo, trailing path/query/fragment, control chars */
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210.evil.com", port), "prefix spoof rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://localhost:43210.evil.com", port), "localhost prefix spoof rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210@evil.com", port), "userinfo spoof rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://user@127.0.0.1:43210", port), "userinfo prefix rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210/", port), "trailing slash rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210/ws", port), "path rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210?x=1", port), "query rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210#frag", port), "fragment rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210\r\nX-Foo: 1", port), "CRLF rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210\0", port), "NUL rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://[::1]:43210", port), "IPv6 rejected (server binds IPv4)");

        /* Rejected: invalid bound ports */
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:0", 0), "port 0 rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin(null, 0), "port 0 rejected even with null origin");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:70000", 70000), "port >65535 rejected");
        check(!DiagnosticsLogic.isAllowedTermWsOrigin("http://127.0.0.1:43210", -1), "negative port rejected");
    }

    private static void testRedactionRules() {
        checkEq("", DiagnosticsLogic.redact(null), "null -> empty");
        checkEq("", DiagnosticsLogic.redact(""), "empty -> empty");

        /* URL credentials */
        checkEq("proxy http://<redacted>@corp.example.com:8080/nix",
            DiagnosticsLogic.redact("proxy http://alice:s3cr3t!@corp.example.com:8080/nix"),
            "redact user:pass in http URL");
        checkEq("git https://<redacted>@github.com/qrzbing/oronix.git",
            DiagnosticsLogic.redact("git https://ghp_abcdef123456@github.com/qrzbing/oronix.git"),
            "redact token userinfo in https URL");
        checkEq("https://cache.nixos.org/abc123.narinfo",
            DiagnosticsLogic.redact("https://cache.nixos.org/abc123.narinfo"),
            "preserve credential-free URL");

        /* Proxy env assignments */
        String envRedacted = DiagnosticsLogic.redact(
            "export http_proxy='http://10.0.0.8:7890' HTTPS_PROXY=http://u:p@proxy.local:8080");
        check(!envRedacted.contains("10.0.0.8") && !envRedacted.contains("proxy.local") && !envRedacted.contains("u:p"),
            "redact proxy env values: " + envRedacted);

        /* Auth / Cookie / Token headers */
        String hdrs = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig\n"
            + "Cookie: session=abc123; csrftoken=xyz789\n"
            + "X-Auth-Token: deadbeefcafebabe\n"
            + "Proxy-Authorization: Basic dXNlcjpwYXNz";
        String hdrRedacted = DiagnosticsLogic.redact(hdrs);
        check(!hdrRedacted.contains("eyJhbGciOiJIUzI1NiJ9"), "Authorization redacted");
        check(!hdrRedacted.contains("abc123") && !hdrRedacted.contains("xyz789"), "Cookie redacted");
        check(!hdrRedacted.contains("deadbeefcafebabe"), "X-Auth-Token redacted");
        check(!hdrRedacted.contains("dXNlcjpwYXNz"), "Proxy-Authorization redacted");

        /* Query/KV secrets and pulse-cookie */
        String kvs = "GET /ws?token=0123456789abcdef0123456789abcdef&v=1 password=hunter2 passwd=\"my pass\" secret=topsecret99";
        String kvRedacted = DiagnosticsLogic.redact(kvs);
        check(!kvRedacted.contains("0123456789abcdef"), "token= redacted: " + kvRedacted);
        check(!kvRedacted.contains("hunter2"), "password= redacted: " + kvRedacted);
        check(!kvRedacted.contains("my pass"), "quoted passwd= redacted: " + kvRedacted);
        check(!kvRedacted.contains("topsecret99"), "secret= redacted: " + kvRedacted);
        check(kvRedacted.contains("&v=1"), "non-secret query param preserved: " + kvRedacted);

        String pa = "PULSE_COOKIE=/run/user/0/pulse-cookie pulse-cookie=deadbeef0123456789abcdef "
            + "pulse-cookie: 0123456789abcdef0123456789abcdef";
        String paRedacted = DiagnosticsLogic.redact(pa);
        check(!paRedacted.contains("deadbeef0123456789abcdef"), "pulse-cookie= redacted");
        check(!paRedacted.contains("0123456789abcdef0123456789abcdef"), "pulse-cookie: hex redacted");

        /* Nix access-tokens and raw GitHub PAT literals */
        String ghSecrets = "extra-access-tokens = github.com=ghp_0123456789abcdef0123456789abcdef0123 gitlab.com=glpat-secret999\n"
            + "access-tokens = github.com=github_pat_11ABCDEF0123456789_secretpayloadXYZ\n"
            + "raw leak ghp_abcdef0123456789abcdef0123456789abcd and github_pat_11XYZ9876543210_tokenvalue1234";
        String ghRedacted = DiagnosticsLogic.redact(ghSecrets);
        check(!ghRedacted.contains("ghp_0123456789abcdef"), "extra-access-tokens github token redacted");
        check(!ghRedacted.contains("glpat-secret999"), "extra-access-tokens gitlab token redacted");
        check(!ghRedacted.contains("github_pat_11ABCDEF"), "access-tokens github_pat redacted");
        check(!ghRedacted.contains("ghp_abcdef0123456789"), "standalone ghp_ token redacted");
        check(!ghRedacted.contains("github_pat_11XYZ9876"), "standalone github_pat_ token redacted");
        checkEq(ghRedacted, DiagnosticsLogic.redact(ghRedacted), "GitHub token redaction is idempotent");

        /* Benign PulseAudio logs must remain intact */
        String benignPa = "W OronixPA: Rejected client with invalid PulseAudio cookie (EACCES)";
        checkEq(benignPa, DiagnosticsLogic.redact(benignPa), "benign PA log preserved");
        String benignPaErr = "Failed to open /run/user/0/pulse-cookie: EACCES";
        checkEq(benignPaErr, DiagnosticsLogic.redact(benignPaErr), "errno after pulse-cookie path preserved");

        /* /home/<username> & personal storage paths */
        String paths = "open /home/alice/.ssh/id_ed25519 and /storage/emulated/0/Documents/taxes.pdf "
            + "and /mnt/sdcard/Private/notes.txt";
        String pathsRedacted = DiagnosticsLogic.redact(paths);
        check(!pathsRedacted.contains("alice") && pathsRedacted.contains("/home/<redacted>/.ssh/id_ed25519"),
            "redact /home/<user>: " + pathsRedacted);
        check(!pathsRedacted.contains("taxes.pdf") && pathsRedacted.contains("/storage/emulated/0/<redacted>"),
            "redact /storage/emulated/0 subpath: " + pathsRedacted);
        check(!pathsRedacted.contains("notes.txt") && pathsRedacted.contains("/mnt/sdcard/<redacted>"),
            "redact /mnt/sdcard subpath: " + pathsRedacted);

        /* Technical diagnostics MUST be preserved verbatim */
        String tech = "SoC=SM8750 API=35 kernel=6.6.118-android15 /nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-mesa-26.3.2/lib "
            + "/etc/profile.d/oronix-gpu.sh /proc/1234/status /root/.local/state/oronix/runtime "
            + "today.honkai.oronix.platform.TermServer: errno=13 (EACCES)";
        checkEq(tech, DiagnosticsLogic.redact(tech), "technical diagnostics preserved verbatim");

        /* ANSI stripping & idempotency */
        String ansi = "\u001b[31mERROR\u001b[0m /home/bob/work token=secret123456";
        String once = DiagnosticsLogic.redact(ansi);
        check(!once.contains("\u001b[") && !once.contains("bob") && !once.contains("secret123456"),
            "ANSI stripped and secrets redacted: " + once);
        checkEq(once, DiagnosticsLogic.redact(once), "redaction is idempotent");
    }

    private static void testReportBuildingAndHelpers() {
        checkEq("tuna", DiagnosticsLogic.sanitizeMirrorId("TUNA"), "builtin mirror kept");
        checkEq("official", DiagnosticsLogic.sanitizeMirrorId("official"), "official kept");
        checkEq("manual", DiagnosticsLogic.sanitizeMirrorId("manual"), "manual kept");
        checkEq("custom", DiagnosticsLogic.sanitizeMirrorId("my-private-corp-mirror"), "custom mirror collapsed");
        checkEq("default", DiagnosticsLogic.sanitizeMirrorId(""), "blank mirror -> default");

        checkEq("oronix-diagnostics-20261223-180500.txt",
            DiagnosticsLogic.exportFileName("20261223-180500"), "export filename");
        checkEq("oronix-diagnostics-report.txt",
            DiagnosticsLogic.exportFileName("../bad/"), "export filename sanitized");

        checkEq("LOW_MEMORY", DiagnosticsLogic.exitReasonLabel(ReliabilityLogic.EXIT_REASON_LOW_MEMORY), "exit reason");
        checkEq("FREEZER", DiagnosticsLogic.exitReasonLabel(ReliabilityLogic.EXIT_REASON_FREEZER), "freezer reason");
        checkEq("severe", DiagnosticsLogic.thermalLabel(ReliabilityLogic.THERMAL_SEVERE), "thermal severe");
        checkEq("n/a (API < 31)", DiagnosticsLogic.phantomStatusLabel(30, ReliabilityLogic.PHANTOM_SETTING_UNKNOWN), "API 30 phantom");
        checkEq("disabled", DiagnosticsLogic.phantomStatusLabel(34, ReliabilityLogic.PHANTOM_SETTING_DISABLED), "disabled phantom");

        DiagnosticsLogic.Snapshot snap = DiagnosticsLogic.Snapshot.builder()
            .generatedAtUtc("2026-12-23T18:00:00Z")
            .appVersion("0.4.4")
            .appVersionCode(15)
            .appLang("en")
            .manufacturer("OnePlus")
            .brand("OnePlus")
            .model("OPD2413")
            .socModel("SM8750P")
            .abi("arm64-v8a")
            .sdkInt(35)
            .androidRelease("15")
            .kernelRelease("6.6.118-android15")
            .kernelMachine("aarch64")
            .availMemBytes(4L * 1024 * 1024 * 1024)
            .totalMemBytes(12L * 1024 * 1024 * 1024)
            .computeHealthLevel("OK")
            .thermalStatus(ReliabilityLogic.THERMAL_NONE)
            .gpuRenderer("Adreno (TM) 830")
            .recommendedTurnipVariant("A8xx")
            .globalGpuStateLabel("TURNIP_ZINK (Turnip + Zink)")
            .waylandGpuStatusDetail("Turnip dmabuf (UBWC, async sync_fd)")
            .hostTurnipVersion("v27.0.0-A8xx · 4.2 MB · SHA-256 1234abcd")
            .hostTurnipBreakerError("")
            .globalZinkEnabled(true)
            .customVkIcdSet(false)
            .compatGlycinDisabled(true)
            .compatSandboxDisabled(true)
            .allowDataControl(false)
            .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_DISABLED)
            .liveChildProcs(8)
            .peakChildProcs(14)
            .batteryOptIgnored(true)
            .keepCpuAwake(false)
            .wakeLockHeld(false)
            .allFilesAccessGranted(false)
            .latestIncidentSummary("")
            .recentAppExits(Collections.singletonList(
                new DiagnosticsLogic.ExitSummary("2026-12-23T17:50:00Z",
                    ReliabilityLogic.EXIT_REASON_LOW_MEMORY, 0, "lmkd kill /home/secretuser/app")))
            .mirrorPresetId("my-secret-mirror")
            .syncMirrorsEnabled(true)
            .customProxyEnabled(true)
            .githubMirrorMode("auto")
            .githubTokenConfigured(true)
            .extraCachesEnabled(true)
            .waylandRunning(true)
            .pulseRunning(true)
            .gamepadRunning(true)
            .connectedGamepadCount(2)
            .usbBridgeSummary("on · state=connected · sig=ok · proto=v1 · policy=ask · devices=1 · server=running")
            .usbStorageSummary("enabled, 2 volume(s)")
            .activePortalCount(1)
            .runningInstanceCount(1)
            .openWindowCount(2)
            .runningAppCount(1)
            .runningTerminalCount(1)
            .sharedNixSizeBytes(2L * 1024 * 1024 * 1024)
            .instances(Collections.singletonList(
                new DiagnosticsLogic.InstanceSummary("Nix", "janux", false, true, true,
                    "TURNIP_ZINK", "v27.0.0 · A8xx", 12, 512L * 1024 * 1024, 2, false, true, "global")))
            .eventLogs(Collections.singletonList("[17:59:00] [net] proxy http://alice:pass123@10.0.0.1:7890"))
            .appLogs(Collections.singletonList("[17:59:01] [app] loading /nix/store/abc-mesa/lib from /home/alice/work"))
            .nativeLogcat(Arrays.asList(
                "12-23 17:59:02 I OronixWL: Turnip dmabuf ready",
                "12-23 17:59:03 I OronixPA: AAudio started (token=supersecret999)",
                "12-23 17:59:04 I OronixGP: Virtual gamepad ready"))
            .build();

        String report = DiagnosticsLogic.buildReport(snap);
        check(report.contains("Oronix Diagnostics Report (Redacted)"), "header present");
        check(report.contains("SM8750P") && report.contains("API 35") && report.contains("6.6.118-android15"), "device/kernel present");
        check(report.contains("TURNIP_ZINK") && report.contains("Turnip dmabuf (UBWC, async sync_fd)"), "GPU state present");
        check(report.contains("Host Circuit Breaker: ok"), "breaker ok");
        check(report.contains("Chromium/Electron vGBM: disabled (experimental; host dma-heap import: no)\n"),
            "vGBM default disabled telemetry present");
        check(report.contains("Guest Present Sync: not needed\n"),
            "guest present sync default telemetry present");
        check(report.contains("Wayland CLI Clipboard (data_control): disabled (default)"), "data_control default off");
        check(report.contains("Phantom Process Monitor: disabled\n"), "phantom monitor disabled line present");
        check(report.contains("Child Processes: live=8 · 30s peak=14\n"),
            "disabled phantom monitor omits 32-proc cap suffix");
        check(!report.contains("(Android cap: 32)"), "disabled phantom monitor report has no 32-proc cap suffix");
        check(report.contains("Mirror Preset: custom"), "custom mirror sanitized");
        check(report.contains("HTTP Proxy: custom (redacted)"), "proxy summary sanitized");
        check(report.contains("GitHub Mirror Mode: auto · GitHub Auth: PAT configured · Extra Binary Caches: enabled\n"),
            "GitHub token configured flag sanitized in report");
        check(report.contains("LOW_MEMORY (reason=3, status=0)"), "ApplicationExitInfo present");
        check(report.contains("Services: Wayland=running · PulseAudio=running · Gamepad=running (2 connected) · Portal=1 active"),
            "services summary includes Gamepad & Portal live state");
        check(report.contains("Microphone: off · preset=voice_comm · perm=denied"),
            "microphone default off summary present");
        check(report.contains("UsbBridge: on · state=connected · sig=ok · proto=v1 · policy=ask · devices=1 · server=running\n"),
            "UsbBridge summary line present in report");
        check(report.contains("USB Storage (/mnt/usb): enabled, 2 volume(s)\n"),
            "USB Storage summary line present in report");
        String sdlHidReport = DiagnosticsLogic.buildReport(DiagnosticsLogic.Snapshot.builder()
            .usbBridgeSummary("on · state=connected · server=running")
            .usbSdlHidLibusb(true)
            .build());
        check(sdlHidReport.contains("UsbBridge: on · state=connected · server=running · SDL HID libusb=on\n"),
            "UsbBridge line appends SDL HID libusb=on when enabled");
        String sdlHidNoDup = DiagnosticsLogic.buildReport(DiagnosticsLogic.Snapshot.builder()
            .usbBridgeSummary("on · state=connected · SDL HID libusb=on")
            .usbSdlHidLibusb(true)
            .build());
        check(sdlHidNoDup.contains("UsbBridge: on · state=connected · SDL HID libusb=on\n")
            && !sdlHidNoDup.contains("SDL HID libusb=on · SDL HID libusb=on"),
            "UsbBridge line does not duplicate SDL HID libusb status");
        check(report.contains("user=non-root") && report.contains("apps=12") && report.contains("size=512.0 MiB"), "instance summary present");
        check(report.contains("/nix/store/abc-mesa/lib"), "nix store path preserved");
        check(report.contains("OronixPA") && report.contains("OronixGP"), "PA/GP logcat lines present");

        /* Sensitive data must NOT appear anywhere in report */
        check(!report.contains("secretuser"), "exit desc username redacted");
        check(!report.contains("my-secret-mirror"), "custom mirror name redacted");
        check(!report.contains("alice") && !report.contains("pass123"), "log URL creds & username redacted");
        check(!report.contains("supersecret999"), "log token redacted");

        /* Stopped/clamped defaults for Gamepad & Portal */
        DiagnosticsLogic.Snapshot idle = DiagnosticsLogic.Snapshot.builder()
            .connectedGamepadCount(-3)
            .activePortalCount(-1)
            .build();
        checkEq(0, idle.connectedGamepadCount, "negative gamepad count clamped to 0");
        checkEq(0, idle.activePortalCount, "negative portal count clamped to 0");
        String idleReport = DiagnosticsLogic.buildReport(idle);
        check(idleReport.contains("GitHub Mirror Mode: auto · GitHub Auth: none · Extra Binary Caches: disabled\n"),
            "default GitHub token reported as none");
        check(idleReport.contains("Services: Wayland=stopped · PulseAudio=stopped · Gamepad=stopped (0 connected) · Portal=0 active"),
            "stopped services report formats Gamepad & Portal cleanly");

        /* Active phantom cap includes (Android cap: 32); API 30 omits it */
        String activeCapReport = DiagnosticsLogic.buildReport(DiagnosticsLogic.Snapshot.builder()
            .sdkInt(34)
            .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT)
            .liveChildProcs(10)
            .peakChildProcs(20)
            .build());
        check(activeCapReport.contains("Child Processes: live=10 · 30s peak=20 (Android cap: 32)\n"),
            "active phantom cap appends Android cap 32");
        String api30Report = DiagnosticsLogic.buildReport(DiagnosticsLogic.Snapshot.builder()
            .sdkInt(30)
            .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_UNKNOWN)
            .liveChildProcs(10)
            .peakChildProcs(20)
            .build());
        check(api30Report.contains("Child Processes: live=10 · 30s peak=20\n"),
            "API 30 omits Android cap 32");

        /* GPU mode, System Vulkan probe & device-node probes in report */
        DiagnosticsLogic.Snapshot gpuSnap = DiagnosticsLogic.Snapshot.builder()
            .generatedAtUtc("2026-12-24T12:00:00Z")
            .appVersion("0.5.4")
            .gpuRenderer("Immortalis-G925 MC12")
            .recommendedTurnipVariant("panvk/PanVK-Universal")
            .hostGpuMode("auto")
            .hostSysVkBreakerError("vk_missing_drm_mod")
            .systemVulkanProbe("dev=Immortalis-G925 api=1.3.296 drv=0x5200 dmabuf=1 drm_mod=1 ahb=1 sync_fd=1")
            .deviceNodeProbes(Arrays.asList(
                "/dev/kgsl-3d0: missing (ENOENT)",
                "/dev/mali0: mode=0666 open(O_RDONLY)=ok",
                "/dev/dma_heap/system: mode=0444 open(O_RDONLY)=ok"))
            .experimentalVgbmEnabled(true)
            .hostDmaheapImport(true)
            .hostNeedsGuestPresentSync(true)
            .build();
        String gpuReport = DiagnosticsLogic.buildReport(gpuSnap);
        check(gpuReport.startsWith(DiagnosticsLogic.REPORT_HEADER_PREFIX), "report starts with CONTRACT_DIAG header");
        check(gpuReport.contains("Host GPU Mode: auto"), "hostGpuMode present");
        check(gpuReport.contains("Host SysVk Circuit Breaker: TRIPPED (vk_missing_drm_mod)"), "sysvk breaker present");
        check(gpuReport.contains("System Vulkan Probe: dev=Immortalis-G925 api=1.3.296"), "sysvk probe present");
        check(gpuReport.contains("GPU Device Nodes:") && gpuReport.contains("/dev/mali0: mode=0666 open(O_RDONLY)=ok"),
            "device nodes section present");
        check(gpuReport.contains("Chromium/Electron vGBM: enabled (experimental; host dma-heap import: ok)\n"),
            "vGBM enabled + dma-heap import ok telemetry present");
        check(gpuReport.contains("Guest Present Sync: active\n"),
            "guest present sync active telemetry present");
    }

    private static void testDiagUploadContract() {
        /* 1. HTTPS-only URL validation & endpoint resolution */
        check(DiagnosticsLogic.isValidDiagUploadUrl("https://diag.example.workers.dev/diag"), "accepts https /diag");
        check(DiagnosticsLogic.isValidDiagUploadUrl("https://diag.example.workers.dev"), "accepts bare https origin");
        checkEq("https://diag.example.workers.dev/diag",
            DiagnosticsLogic.resolveDiagEndpointUrl("https://diag.example.workers.dev/"), "appends /diag on bare origin");
        checkEq("https://diag.example.workers.dev/custom/diag",
            DiagnosticsLogic.resolveDiagEndpointUrl("https://diag.example.workers.dev/custom/diag"), "preserves explicit path");
        check(!DiagnosticsLogic.isValidDiagUploadUrl("http://diag.example.workers.dev/diag"), "rejects plaintext http");
        check(!DiagnosticsLogic.isValidDiagUploadUrl("https://user:pass@diag.example.workers.dev/diag"), "rejects userinfo");
        check(!DiagnosticsLogic.isValidDiagUploadUrl("https://diag.example.workers.dev/diag?a=1"), "rejects query");
        check(!DiagnosticsLogic.isValidDiagUploadUrl("https://diag.example.workers.dev/diag#x"), "rejects fragment");
        check(!DiagnosticsLogic.isValidDiagUploadUrl("file:///etc/passwd"), "rejects file scheme");
        check(!DiagnosticsLogic.isValidDiagUploadUrl(""), "rejects empty url");
        checkEq("", DiagnosticsLogic.resolveDiagEndpointUrl("http://insecure.example/diag"), "resolve rejects http");

        /* 2. 64 KiB safe truncation preserving header + GPU/device nodes + tail logs + UTF-8 integrity */
        StringBuilder huge = new StringBuilder();
        huge.append("=== Oronix Diagnostics Report (Redacted) ===\n")
            .append("Generated (UTC): 2026-12-24T12:00:00Z\n\n")
            .append("[Graphics & Turnip]\n")
            .append("GPU Renderer: Immortalis-G925 MC12\n")
            .append("System Vulkan Probe: dev=Immortalis-G925 dmabuf=1 drm_mod=1\n")
            .append("GPU Device Nodes:\n")
            .append("  - /dev/mali0: mode=0666 open(O_RDONLY)=ok\n\n")
            .append("[Recent Event Logs]\n");
        for (int i = 0; i < 1400; i++) {
            huge.append("[12:00:").append(i).append("] 日志行中文测试 /home/alice/secret token=abcd1234567890 line=")
                .append(i).append("\u0007\n");
        }
        huge.append("[Recent Native/System Logcat]\n")
            .append("TAIL_SENTINEL_LINE_FINAL_9999\n");

        String out = DiagnosticsLogic.truncateForUpload(huge.toString(), DiagnosticsLogic.MAX_UPLOAD_BYTES);
        byte[] truncated = out.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        check(truncated.length <= DiagnosticsLogic.MAX_UPLOAD_BYTES && truncated.length >= DiagnosticsLogic.MIN_UPLOAD_BYTES,
            "truncated payload fits 128..65536 B: " + truncated.length);
        check(out.startsWith(DiagnosticsLogic.REPORT_HEADER_PREFIX), "truncated output preserves header prefix");
        check(out.contains("System Vulkan Probe: dev=Immortalis-G925")
            && out.contains("/dev/mali0: mode=0666 open(O_RDONLY)=ok"),
            "truncated output preserves GPU & device node probes");
        check(out.contains("TAIL_SENTINEL_LINE_FINAL_9999"), "truncated output preserves tail logcat");
        check(out.contains("truncated ") && out.contains("upload limit"), "truncated output includes marker");
        check(!out.contains("alice") && !out.contains("abcd1234567890"), "truncated output redacted");
        check(out.indexOf('\u0007') < 0, "control chars stripped");
        check(out.indexOf('\uFFFD') < 0, "no broken UTF-8 multibyte sequences after truncation");

        /* Small report stays intact */
        String small = "=== Oronix Diagnostics Report (Redacted) ===\nGPU: Mali-G715\n" + "x".repeat(120) + "\n";
        String smallOut = DiagnosticsLogic.truncateForUpload(small, DiagnosticsLogic.MAX_UPLOAD_BYTES);
        checkEq(small, smallOut, "small report unchanged");

        /* 3. Response JSON parser (OX-XXXX short codes & error mappings) */
        check(DiagnosticsLogic.isValidDiagCode("OX-7F3A") && DiagnosticsLogic.isValidDiagCode("OX-7F3A12BC"), "valid codes");
        check(!DiagnosticsLogic.isValidDiagCode("OX-7F3G") && !DiagnosticsLogic.isValidDiagCode("OX-12")
            && !DiagnosticsLogic.isValidDiagCode("BAD-1234"), "rejects invalid codes");

        DiagnosticsLogic.UploadResult rOk = DiagnosticsLogic.parseDiagUploadResponse(200, "{\"ok\":true,\"code\":\"OX-7F3A\"}");
        check(rOk.ok && "OX-7F3A".equals(rOk.code) && rOk.error.isEmpty(), "parses 200 ok + OX-7F3A");
        DiagnosticsLogic.UploadResult rRate = DiagnosticsLogic.parseDiagUploadResponse(429, "{\"ok\":false,\"error\":\"rate_limited\"}");
        check(!rRate.ok && "rate_limited".equals(rRate.error) && rRate.httpCode == 429, "parses 429 rate_limited");
        DiagnosticsLogic.UploadResult rLarge = DiagnosticsLogic.parseDiagUploadResponse(413, "{\"ok\":false,\"error\":\"too_large\"}");
        check(!rLarge.ok && "too_large".equals(rLarge.error), "parses 413 too_large");
        DiagnosticsLogic.UploadResult rDis = DiagnosticsLogic.parseDiagUploadResponse(404, "{\"ok\":false,\"error\":\"disabled\"}");
        check(!rDis.ok && "disabled".equals(rDis.error), "parses 404 disabled");
        DiagnosticsLogic.UploadResult rBadCode = DiagnosticsLogic.parseDiagUploadResponse(200, "{\"ok\":true,\"code\":\"NOT_A_CODE\"}");
        check(!rBadCode.ok && "invalid_response".equals(rBadCode.error), "rejects malformed code");
        DiagnosticsLogic.UploadResult rPlainErr = DiagnosticsLogic.parseDiagUploadResponse(502, "Bad Gateway");
        check(!rPlainErr.ok && "http_502".equals(rPlainErr.error), "maps non-JSON 502 to http_502");
    }

    private static void testDedicatedTerminalsNativeRingAndTailExtraction() {
        /* Dedicated terminal counts in snapshot & report */
        DiagnosticsLogic.Snapshot dedicatedOnly = DiagnosticsLogic.Snapshot.builder()
            .runningTerminalCount(0)
            .runningDedicatedTerminalCount(1)
            .build();
        String dedReport = DiagnosticsLogic.buildReport(dedicatedOnly);
        check(dedReport.contains("Terminals: 1 (0 shared, 1 dedicated)\n"),
            "dedicated-only terminal breakdown shown: " + dedReport);

        DiagnosticsLogic.Snapshot mixedTerms = DiagnosticsLogic.Snapshot.builder()
            .runningTerminalCount(1)
            .runningDedicatedTerminalCount(2)
            .build();
        check(DiagnosticsLogic.buildReport(mixedTerms).contains("Terminals: 3 (1 shared, 2 dedicated)\n"),
            "shared + dedicated terminal breakdown shown");

        DiagnosticsLogic.Snapshot sharedOnly = DiagnosticsLogic.Snapshot.builder()
            .runningTerminalCount(2)
            .runningDedicatedTerminalCount(-4)
            .build();
        checkEq(0, sharedOnly.runningDedicatedTerminalCount, "negative dedicated terminal count clamped to 0");
        check(DiagnosticsLogic.buildReport(sharedOnly).contains("Terminals: 2\n"),
            "shared-only terminal format stays concise");

        /* MagicOS empty logcat fallback to in-process Wayland/GPU native ring + redaction */
        DiagnosticsLogic.Snapshot emptyLogcatWithRing = DiagnosticsLogic.Snapshot.builder()
            .waylandNativeLogs(Arrays.asList(
                "12:34:56.789 I/OronixWL: GPU presenter ready [Turnip]: Adreno 830",
                "12:34:57.001 W/OronixWL: failed /home/alice/drv token=supersecret12345"))
            .build();
        String ringReport = DiagnosticsLogic.buildReport(emptyLogcatWithRing);
        check(ringReport.contains("[Recent Native/System Logcat]\n(empty; logcat unavailable or suppressed by OEM)\n"),
            "empty logcat notes OEM suppression when ring is present");
        check(ringReport.contains("[Recent Wayland/GPU Native Ring (2 lines)]\n"),
            "Wayland/GPU native ring section rendered");
        check(ringReport.contains("GPU presenter ready [Turnip]: Adreno 830"),
            "ring log content present");
        check(!ringReport.contains("alice") && !ringReport.contains("supersecret12345"),
            "ring logs pass through redaction");

        /* When logcat already includes OronixWL lines, do not duplicate ring section */
        DiagnosticsLogic.Snapshot logcatHasWl = DiagnosticsLogic.Snapshot.builder()
            .nativeLogcat(Collections.singletonList("12-25 12:00:00 I OronixWL: ready"))
            .waylandNativeLogs(Collections.singletonList("12:00:00.000 I/OronixWL: ready"))
            .build();
        String noDupReport = DiagnosticsLogic.buildReport(logcatHasWl);
        check(!noDupReport.contains("[Recent Wayland/GPU Native Ring"),
            "ring omitted when logcat already captured OronixWL");

        /* When logcat is non-empty (e.g. error or Java tags) but lacks OronixWL, supplement with ring */
        DiagnosticsLogic.Snapshot logcatNoWl = DiagnosticsLogic.Snapshot.builder()
            .nativeLogcat(Collections.singletonList("12-25 12:00:00 I Oronix: Started instance"))
            .waylandNativeLogs(Collections.singletonList("12:00:00.123 W/OronixWL: vkCreateInstance failed: -9"))
            .build();
        String suppReport = DiagnosticsLogic.buildReport(logcatNoWl);
        check(suppReport.contains("[Recent Native/System Logcat (1 lines)]"), "logcat preserved");
        check(suppReport.contains("[Recent Wayland/GPU Native Ring (1 lines)]")
            && suppReport.contains("vkCreateInstance failed: -9"),
            "ring supplements non-WL logcat");

        /* When both logcat and ring are empty, keep exact legacy empty section */
        DiagnosticsLogic.Snapshot bothEmpty = DiagnosticsLogic.Snapshot.builder().build();
        String emptyReport = DiagnosticsLogic.buildReport(bothEmpty);
        check(emptyReport.contains("[Recent Native/System Logcat]\n(empty)\n"), "legacy empty logcat format");
        check(!emptyReport.contains("[Recent Wayland/GPU Native Ring"), "no ring section when ring empty");

        /* PTY tail extraction for dedicated terminal non-zero exit diagnostics */
        String rawTail = "\uFFFD\uFFFD\u001b]0;llama-server\u0007\u001b[31merror:\u001b[0m bind failed\r\n"
            + "   \r\n"
            + "loading 10%\rloading 50%\rloading 100% done\r\n"
            + "line-with-\t-tab\u0007bell\n"
            + "012345678901234567890123456789\n"
            + "final crash line";
        List<String> extracted = DiagnosticsLogic.extractBoundedTailLines(rawTail, 3, 20);
        checkEq(3, extracted.size(), "tail clamped to last 3 non-empty lines");
        checkEq("line-with- -tabbell", extracted.get(0), "tab->space and control chars stripped");
        checkEq("01234567890123456...", extracted.get(1), "overlong line truncated to 20 chars");
        checkEq("final crash line", extracted.get(2), "last line preserved");

        List<String> firstTwo = DiagnosticsLogic.extractBoundedTailLines(rawTail, 10, 100);
        checkEq(5, firstTwo.size(), "blank line skipped, 5 non-empty lines extracted");
        checkEq("error: bind failed", firstTwo.get(0), "OSC, CSI, and leading U+FFFD stripped");
        checkEq("loading 100% done", firstTwo.get(1), "carriage-return overwrite keeps final frame");

        check(DiagnosticsLogic.extractBoundedTailLines(null, 15, 240).isEmpty(), "null tail -> empty");
        check(DiagnosticsLogic.extractBoundedTailLines("  \r\n\t ", 15, 240).isEmpty(), "blank tail -> empty");
        check(DiagnosticsLogic.extractBoundedTailLines("abc", 0, 240).isEmpty(), "zero maxLines -> empty");

        /* GPU variant mismatch + isolated process exit tag rendering */
        DiagnosticsLogic.Snapshot mismatchSnap = DiagnosticsLogic.Snapshot.builder()
            .gpuRenderer("Adreno (TM) 720")
            .recommendedTurnipVariant("turnip/710-720-Test")
            .gpuVariantWarning("HOST_GUEST_AND_RECOMMENDED_MISMATCH (host=710-720-Test, guest=Standard, rec=710-720-Test)")
            .recentAppExits(Arrays.asList(
                new DiagnosticsLogic.ExitSummary("2026-12-24T23:59:15Z", 13, 0, "[ISOLATED NOT NEEDED]", "isolated"),
                new DiagnosticsLogic.ExitSummary("2026-12-24T23:59:15Z", 10, 0, "iAwareF[SystemManagerSwipeUp]")))
            .instances(Collections.singletonList(new DiagnosticsLogic.InstanceSummary(
                "Nix", "janux", false, true, true, "TURNIP_ZINK", "v27.0.0 · Standard",
                4, -1L, 2, false, false, "global",
                "HOST_GUEST_AND_RECOMMENDED_MISMATCH (host=710-720-Test, guest=Standard, rec=710-720-Test)")))
            .build();
        String mismatchReport = DiagnosticsLogic.buildReport(mismatchSnap);
        check(mismatchReport.contains("GPU Variant Warning: HOST_GUEST_AND_RECOMMENDED_MISMATCH (host=710-720-Test, guest=Standard, rec=710-720-Test)\n"),
            "top-level GPU Variant Warning line rendered");
        check(mismatchReport.contains(" · variantWarn=HOST_GUEST_AND_RECOMMENDED_MISMATCH (host=710-720-Test, guest=Standard, rec=710-720-Test) · apps=4"),
            "per-instance variantWarn rendered");
        check(mismatchReport.contains("[2026-12-24T23:59:15Z] [isolated] OTHER (reason=13, status=0): [ISOLATED NOT NEEDED]"),
            "isolated exit tag rendered");
        check(mismatchReport.contains("[2026-12-24T23:59:15Z] USER_REQUESTED (reason=10, status=0): iAwareF[SystemManagerSwipeUp]"),
            "main process exit omits tag");

        /* Runtime ABI mismatch & bootstrap cache telemetry */
        DiagnosticsLogic.Snapshot abiSnap = DiagnosticsLogic.Snapshot.builder()
            .socModel("Tensor G3")
            .abi("x86_64")
            .supported64BitAbis("x86_64, arm64-v8a")
            .packagedJanuxAbi("arm64-v8a")
            .abiWarning("TRANSLATED_MISMATCH (kernel=x86_64, janux=arm64-v8a)")
            .kernelRelease("5.15.41-android13")
            .kernelMachine("x86_64")
            .bootstrapCacheLabel("not cached")
            .build();
        String abiReport = DiagnosticsLogic.buildReport(abiSnap);
        check(abiReport.contains("Runtime ABI: janux=arm64-v8a · 64-bit ABIs=x86_64, arm64-v8a · WARN: TRANSLATED_MISMATCH (kernel=x86_64, janux=arm64-v8a)\n"),
            "Runtime ABI mismatch line rendered: " + abiReport);
        check(abiReport.contains("Bootstrap Cache: not cached\n"),
            "Bootstrap Cache line rendered");
    }

    private static void testRuntimeProbeDiagnostics() {
        /* Wayland service socket state formatting */
        checkEq("stopped",
            DiagnosticsLogic.formatWaylandServiceState(false, DiagnosticsLogic.PROBE_UNPROBED),
            "stopped Wayland ignores unprobed");
        checkEq("stopped",
            DiagnosticsLogic.formatWaylandServiceState(false, DiagnosticsLogic.PROBE_MISSING),
            "stopped Wayland ignores missing socket");
        checkEq("running",
            DiagnosticsLogic.formatWaylandServiceState(true, DiagnosticsLogic.PROBE_UNPROBED),
            "running Wayland unprobed stays concise");
        checkEq("running (socket ok)",
            DiagnosticsLogic.formatWaylandServiceState(true, DiagnosticsLogic.PROBE_OK),
            "running Wayland with live socket");
        checkEq("running (SOCKET MISSING!)",
            DiagnosticsLogic.formatWaylandServiceState(true, DiagnosticsLogic.PROBE_MISSING),
            "running Wayland with missing socket flagged clearly");

        /* Per-instance RuntimeProbe formatting */
        checkEq("", DiagnosticsLogic.formatInstanceRuntimeProbe(null), "null probe -> empty");
        checkEq("custom-rt",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(false, false, false, false, false, false, false, false)),
            "unmanaged custom rt bind -> custom-rt");
        checkEq("MISSING(rtDir)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, false, true, false, true, false, true, false)),
            "missing rtDir reports MISSING(rtDir)");
        checkEq("ok(xwl,bus,dmabuf)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, true, true, true, true, true, true)),
            "all healthy desktop markers");
        checkEq("ok(xwl,bus)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, true, true, true, true, false, false)),
            "healthy wl_shm desktop without dmabuf");
        checkEq("ok",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, false, false, false, false, false, false)),
            "healthy minimal CLI instance");
        checkEq("MISSING(xwayland-display)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, true, false, true, true, true, true)),
            "missing xwayland-display surfaced");
        checkEq("MISSING(bus,wl-dmabuf)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, true, true, true, false, true, false)),
            "missing bus and wl-dmabuf surfaced");
        checkEq("MISSING(xwayland-display,bus,wl-dmabuf)",
            DiagnosticsLogic.formatInstanceRuntimeProbe(
                new DiagnosticsLogic.RuntimeProbe(true, true, true, false, true, false, true, false)),
            "all three missing markers surfaced");

        /* End-to-end report rendering: healthy vs broken vs stopped */
        DiagnosticsLogic.Snapshot healthySnap = DiagnosticsLogic.Snapshot.builder()
            .waylandRunning(true)
            .waylandSocketState(DiagnosticsLogic.PROBE_OK)
            .pulseRunning(true)
            .runningInstanceCount(1)
            .instances(Collections.singletonList(new DiagnosticsLogic.InstanceSummary(
                "Nix", "janux", false, true, true, "TURNIP_ZINK", "v27.0.0 · Standard",
                5, 1024L * 1024L, 2, false, false, "global", "",
                new DiagnosticsLogic.RuntimeProbe(true, true, true, true, true, true, true, true))))
            .build();
        String healthyReport = DiagnosticsLogic.buildReport(healthySnap);
        check(healthyReport.contains("Services: Wayland=running (socket ok) · PulseAudio=running"),
            "healthy report shows Wayland socket ok: " + healthyReport);
        check(healthyReport.contains("running=yes · rt=ok(xwl,bus,dmabuf) · user=non-root"),
            "healthy running instance renders concise rt=ok(xwl,bus,dmabuf)");

        DiagnosticsLogic.Snapshot brokenSnap = DiagnosticsLogic.Snapshot.builder()
            .waylandRunning(true)
            .waylandSocketState(DiagnosticsLogic.PROBE_MISSING)
            .pulseRunning(true)
            .runningInstanceCount(2)
            .instances(Arrays.asList(
                new DiagnosticsLogic.InstanceSummary(
                    "Nix", "janux", false, true, true, "TURNIP_ZINK", "v27.0.0 · Standard",
                    5, -1L, 2, false, false, "global", "",
                    new DiagnosticsLogic.RuntimeProbe(true, false, true, false, true, false, true, false)),
                new DiagnosticsLogic.InstanceSummary(
                    "Nix", "janux", true, false, true, "SW_SHM", "none",
                    2, -1L, 1, false, false, "global", "",
                    new DiagnosticsLogic.RuntimeProbe(true, true, true, false, true, true, true, false)),
                new DiagnosticsLogic.InstanceSummary(
                    "Nix", "janux", true, false, false, "SW_SHM", "none",
                    0, -1L, 0, false, false, "global", "",
                    new DiagnosticsLogic.RuntimeProbe(true, false, true, false, false, false, false, false))))
            .build();
        String brokenReport = DiagnosticsLogic.buildReport(brokenSnap);
        check(brokenReport.contains("Services: Wayland=running (SOCKET MISSING!) · PulseAudio=running"),
            "broken report flags SOCKET MISSING!");
        check(brokenReport.contains("#1 [Nix · janux] running=yes · rt=MISSING(rtDir) · user=non-root"),
            "broken #1 flags MISSING(rtDir)");
        check(brokenReport.contains("#2 [Nix · janux] running=yes · rt=MISSING(xwayland-display,wl-dmabuf) · user=fake-root"),
            "broken #2 flags MISSING(xwayland-display,wl-dmabuf)");
        check(brokenReport.contains("#3 [Nix · janux] running=no · user=fake-root"),
            "stopped #3 omits rt probe field cleanly");
    }

    private static void testGpuCatalogV2AndWsiSentinelDiagnostics() {
        /* 1. Format helpers */
        checkEq("verified (seq=42, generated=2026-12-26T05:00:00Z, source=Era-Nova/oronix-gpu)",
            DiagnosticsLogic.formatCatalogV2Status(true, 42L, "2026-12-26T05:00:00Z"),
            "verified Catalog v2 status format");
        checkEq("seed-only fallback (no verified online catalog cached)",
            DiagnosticsLogic.formatCatalogV2Status(false, 0L, ""),
            "seed-only fallback format");
        checkEq("family=turnip · channel=turnip/standard · ver=v27.0.0-r3 · minApi=30 · libhardware=yes · sha256=abcdef012345 · source=catalog",
            DiagnosticsLogic.formatHostDriverV2Meta(
                "turnip", "turnip/standard", "v27.0.0-r3", 30, true,
                "ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef0123456789", "catalog"),
            "Host v2 meta format truncates sha256 to 12 hex prefix");
        checkEq("not installed",
            DiagnosticsLogic.formatHostDriverV2Meta("", "", "", 0, false, "", ""),
            "empty Host v2 meta -> not installed");
        checkEq("current=panvk-kirin990-v1 · family=panvk · channel=panvk/kirin990 · ver=kirin-1 · sha256=112233445566 · installedPacks=3",
            DiagnosticsLogic.formatGuestGpuStoreSummary(
                "panvk-kirin990-v1", "panvk", "panvk/kirin990", "kirin-1",
                "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff", 3),
            "Guest GPU store summary with current pack");
        checkEq("current=none · installedPacks=0",
            DiagnosticsLogic.formatGuestGpuStoreSummary("", "", "", "", "", -2),
            "empty Guest GPU store summary clamps negative count");
        checkEq("n/a", DiagnosticsLogic.formatWsiSentinelStatus(false, Collections.singletonList("libwayland-client.so.0")),
            "WSI check not applicable -> n/a");
        checkEq("ready", DiagnosticsLogic.formatWsiSentinelStatus(true, Collections.emptyList()),
            "WSI check ready");
        checkEq("MISSING(libwayland-client.so.0,libxcb.so.1)",
            DiagnosticsLogic.formatWsiSentinelStatus(true, Arrays.asList("libwayland-client.so.0", "libxcb.so.1")),
            "WSI check missing list");

        /* 2. Report rendering & Update Base hint detection */
        DiagnosticsLogic.Snapshot snapWithMissingWsi = DiagnosticsLogic.Snapshot.builder()
            .generatedAtUtc("2026-12-26T12:00:00Z")
            .appVersion("0.6.0")
            .gpuRenderer("Mali-G76")
            .recommendedTurnipVariant("panvk/kirin990 quirks=kirin990-kbase")
            .gpuCatalogV2Status(DiagnosticsLogic.formatCatalogV2Status(true, 17L, "2026-12-26T11:00:00Z"))
            .hostDriverV2Meta(DiagnosticsLogic.formatHostDriverV2Meta(
                "panvk", "panvk/kirin990", "kirin-1", 28, false,
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "catalog"))
            .guestGpuStoreStatus(DiagnosticsLogic.formatGuestGpuStoreSummary(
                "panvk-kirin990-k1", "panvk", "panvk/kirin990", "kirin-1",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", 2))
            .activeGpuQuirkEnvKeys(Arrays.asList("PANVK_KBASE_DRI3", "MESA_DEBUG"))
            .instances(Arrays.asList(
                new DiagnosticsLogic.InstanceSummary(
                    "Nix", "janux", false, true, false, "HOST_ONLY", "PanVK-Kirin990 · kirin-1",
                    5, -1L, 1, false, false, "global", "", null,
                    "default", "panvk-kirin990-k1", true,
                    Arrays.asList("libwayland-client.so.0", "libX11-xcb.so.1"),
                    Collections.singletonList("PANVK_KBASE_DRI3")),
                new DiagnosticsLogic.InstanceSummary(
                    "Nix", "janux", false, true, false, "TURNIP_ZINK", "PanVK-Kirin990 · kirin-1",
                    3, -1L, 1, false, false, "global", "", null,
                    "pinned", "panvk-kirin990-k1", true,
                    Collections.emptyList(),
                    Collections.singletonList("PANVK_KBASE_DRI3"))))
            .build();

        List<String> hints = DiagnosticsLogic.detectDiagnosticHints(snapWithMissingWsi);
        checkEq(1, hints.size(), "one Update Base hint detected for missing WSI sentinel libs");
        check(hints.get(0).contains("Update Base")
            && hints.get(0).contains("libwayland-client.so.0")
            && hints.get(0).contains("libX11-xcb.so.1")
            && hints.get(0).contains("1 instance(s)"),
            "Update Base hint lists missing libs and affected count: " + hints.get(0));

        String report = DiagnosticsLogic.buildReport(snapWithMissingWsi);
        check(report.contains("GPU Catalog v2: verified (seq=17, generated=2026-12-26T11:00:00Z, source=Era-Nova/oronix-gpu)\n"),
            "report includes verified Catalog v2 line");
        check(report.contains("Host Driver v2 Meta: family=panvk · channel=panvk/kirin990 · ver=kirin-1 · minApi=28 · libhardware=no · sha256=aaaaaaaaaaaa · source=catalog\n"),
            "report includes Host v2 meta line");
        check(report.contains("Guest GPU Store (/run/oronix/gpu): current=panvk-kirin990-k1 · family=panvk · channel=panvk/kirin990 · ver=kirin-1 · sha256=bbbbbbbbbbbb · installedPacks=2\n"),
            "report includes Guest GPU store line");
        check(report.contains("Active GPU Quirk Env Keys: PANVK_KBASE_DRI3, MESA_DEBUG\n"),
            "report includes active safe quirk env keys");
        check(report.contains("Diagnostic Hints:\n  - Option A WSI sentinel libs missing"),
            "report includes Diagnostic Hints section in [Graphics & Turnip]");
        check(report.contains("gpuMode=default · pack=panvk-kirin990-k1 · wsi=MISSING(libwayland-client.so.0,libX11-xcb.so.1) · quirkEnv=PANVK_KBASE_DRI3"),
            "per-instance missing WSI + pack + quirkEnv rendered");
        check(report.contains("gpuMode=pinned · pack=panvk-kirin990-k1 · wsi=ready · quirkEnv=PANVK_KBASE_DRI3"),
            "per-instance ready WSI rendered");

        /* Ready snapshot produces zero hints */
        DiagnosticsLogic.Snapshot readySnap = DiagnosticsLogic.Snapshot.builder()
            .instances(Collections.singletonList(new DiagnosticsLogic.InstanceSummary(
                "Nix", "janux", false, true, false, "TURNIP_ZINK", "Standard · v27",
                2, -1L, 0, false, false, "global", "", null,
                "default", "turnip-std-v27", true, Collections.emptyList(), Collections.emptyList())))
            .build();
        check(DiagnosticsLogic.detectDiagnosticHints(readySnap).isEmpty(), "ready WSI -> zero hints");
        check(!DiagnosticsLogic.buildReport(readySnap).contains("Diagnostic Hints:"),
            "no Diagnostic Hints section when all instances ready");
    }

    public static void main(String[] args) {
        testTermWsOriginValidation();
        testRedactionRules();
        testReportBuildingAndHelpers();
        testDiagUploadContract();
        testDedicatedTerminalsNativeRingAndTailExtraction();
        testRuntimeProbeDiagnostics();
        testGpuCatalogV2AndWsiSentinelDiagnostics();
        System.out.println("DiagnosticsLogicTest: " + passed + " checks passed");
    }
}
