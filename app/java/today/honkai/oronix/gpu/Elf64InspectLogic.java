package today.honkai.oronix.gpu;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM ELF64 binary inspector and Oronix Driver Spec v1 ABI gate
 * (zero Android dependencies, zero third-party libraries).
 *
 * <p>Validates Android Bionic Host and Linux glibc Guest aarch64 Vulkan ICD shared objects
 * with strict file/table bounds checks so malformed, truncated, or oversized files never
 * trigger OOM or unchecked exceptions.
 */
public final class Elf64InspectLogic {
    private Elf64InspectLogic() {}

    public static final int ELFCLASS64 = 2;
    public static final int ELFDATA2LSB = 1;
    public static final int ET_DYN = 3;
    public static final int EM_AARCH64 = 183;

    public static final int PT_LOAD = 1;
    public static final int PT_DYNAMIC = 2;
    public static final int PT_INTERP = 3;
    public static final int PT_GNU_STACK = 0x6474e551;

    public static final int PF_X = 0x1;
    public static final int PF_W = 0x2;
    public static final int PF_R = 0x4;

    private static final int SHT_STRTAB = 3;
    private static final int SHT_DYNAMIC = 6;
    private static final int SHT_DYNSYM = 11;
    private static final int SHT_GNU_VERNEED = 0x6ffffffe;

    private static final long DT_NULL = 0L;
    private static final long DT_NEEDED = 1L;
    private static final long DT_HASH = 4L;
    private static final long DT_STRTAB = 5L;
    private static final long DT_SYMTAB = 6L;
    private static final long DT_STRSZ = 10L;
    private static final long DT_SYMENT = 11L;
    private static final long DT_SONAME = 14L;
    private static final long DT_RPATH = 15L;
    private static final long DT_TEXTREL = 22L;
    private static final long DT_RUNPATH = 29L;
    private static final long DT_FLAGS = 30L;
    private static final long DT_GNU_HASH = 0x6ffffef5L;
    private static final long DT_VERNEED = 0x6ffffffeL;
    private static final long DT_VERNEEDNUM = 0x6fffffffL;
    private static final long DF_TEXTREL = 0x4L;

    private static final int SHN_UNDEF = 0;
    private static final int STB_GLOBAL = 1;
    private static final int STB_WEAK = 2;
    private static final int STV_DEFAULT = 0;
    private static final int STV_PROTECTED = 3;

    public static final long MIN_PT_LOAD_ALIGN = 16384L;
    public static final long MAX_INSPECT_FILE_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_PH_TABLE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SH_TABLE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_DYNAMIC_BYTES = 2 * 1024 * 1024;
    private static final int MAX_STRTAB_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DYNSYM_BYTES = 32 * 1024 * 1024;
    private static final int MAX_VERNEED_BYTES = 4 * 1024 * 1024;
    private static final int MAX_HASH_BYTES = 4 * 1024 * 1024;
    private static final int MAX_VERNEED_NODES = 4096;
    private static final int MAX_VERNEED_AUX = 4096;
    private static final int MAX_DYNSYM_FALLBACK_COUNT = 262144;

    public static final String CANONICAL_GUEST_RUNPATH =
        "/run/current-system/sw/share/nix-ld/lib:$ORIGIN/lib";
    public static final String RAW_SPIRV_TOOLS_NEEDED = "libSPIRV-Tools.so";
    public static final String SHARED_SPIRV_TOOLS_NEEDED = "libSPIRV-Tools-shared.so";

    public static final String SYM_HMI = "HMI";
    public static final String SYM_GET_INSTANCE_PROC_ADDR = "vk_icdGetInstanceProcAddr";
    public static final String SYM_GET_PHYS_DEV_PROC_ADDR = "vk_icdGetPhysicalDeviceProcAddr";
    public static final String SYM_NEGOTIATE_ICD_VERSION = "vk_icdNegotiateLoaderICDInterfaceVersion";

    public static final int DEFAULT_HOST_MIN_API = 28;
    public static final int UNKNOWN_LIBC_MIN_API = 99;

    public static final String DEFAULT_MAX_GLIBC_STR = "2.38";
    public static final String DEFAULT_MAX_GLIBCXX_STR = "3.4.29";
    public static final String DEFAULT_MAX_CXXABI_STR = "1.3.13";
    private static final int[] DEFAULT_MAX_GLIBC = { 2, 38 };
    private static final int[] DEFAULT_MAX_GLIBCXX = { 3, 4, 29 };
    private static final int[] DEFAULT_MAX_CXXABI = { 1, 3, 13 };

    public static final Set<String> ALLOWED_HOST_DT_NEEDED = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "libc.so",
            "libm.so",
            "libdl.so",
            "liblog.so",
            "libz.so",
            "libnativewindow.so",
            "libsync.so",
            "libhardware.so"
        )));

    public static final Set<String> ALLOWED_GUEST_DT_NEEDED = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "libc.so.6",
            "libm.so.6",
            "ld-linux-aarch64.so.1",
            "libdrm.so.2",
            "libwayland-client.so.0",
            "libxcb.so.1",
            "libX11-xcb.so.1",
            "libxcb-dri3.so.0",
            "libxcb-present.so.0",
            "libxcb-xfixes.so.0",
            "libxcb-sync.so.1",
            "libxcb-randr.so.0",
            "libxcb-shm.so.0",
            "libxshmfence.so.1",
            "libz.so.1",
            "libzstd.so.1",
            "libexpat.so.1",
            "libstdc++.so.6",
            "libgcc_s.so.1",
            "libSPIRV-Tools-shared.so"
        )));

    public static final List<String> FORBIDDEN_PATH_FRAGMENTS = Collections.unmodifiableList(
        Arrays.asList(
            "/nix/store",
            "/var/tmp",
            "/home/",
            "/usr/local",
            "/data/data/com.termux",
            "android_stub"
        ));

    private static final Set<String> TRACKED_ENTRY_POINTS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            SYM_HMI,
            SYM_GET_INSTANCE_PROC_ADDR,
            SYM_GET_PHYS_DEV_PROC_ADDR,
            SYM_NEGOTIATE_ICD_VERSION
        )));

    private static final Map<String, Integer> BIONIC_VERNEED_API;
    static {
        Map<String, Integer> m = new HashMap<>();
        m.put("LIBC", 28);
        m.put("LIBC_N", 28);
        m.put("LIBC_O", 28);
        m.put("LIBC_P", 28);
        m.put("LIBC_Q", 29);
        m.put("LIBC_R", 30);
        m.put("LIBC_S", 31);
        m.put("LIBC_T", 33);
        m.put("LIBC_U", 34);
        m.put("LIBC_V", 35);
        m.put("LIBC_W", 36);
        BIONIC_VERNEED_API = Collections.unmodifiableMap(m);
    }

    private static final Pattern GLIBC_VER_RE = Pattern.compile("^GLIBC_([0-9]+(?:\\.[0-9]+)*)$");
    private static final Pattern GLIBCXX_VER_RE = Pattern.compile("^GLIBCXX_([0-9]+(?:\\.[0-9]+)*)$");
    private static final Pattern CXXABI_VER_RE = Pattern.compile("^CXXABI_([0-9]+(?:\\.[0-9]+)*)$");

    public enum AbiKind {
        HOST_BIONIC,
        GUEST_GLIBC,
        UNKNOWN
    }

    public static final class PtLoadSegment {
        public final int index;
        public final int flags;
        public final long offset;
        public final long vaddr;
        public final long filesz;
        public final long memsz;
        public final long align;

        public PtLoadSegment(int index, int flags, long offset, long vaddr,
                             long filesz, long memsz, long align) {
            this.index = index;
            this.flags = flags;
            this.offset = offset;
            this.vaddr = vaddr;
            this.filesz = filesz;
            this.memsz = memsz;
            this.align = align;
        }

        public boolean isWritableExecutable() {
            return (flags & PF_W) != 0 && (flags & PF_X) != 0;
        }

        public boolean isAligned(long minAlign) {
            return align >= minAlign && align > 0 && (align & (align - 1L)) == 0L;
        }

        public boolean isCongruent() {
            if (align <= 0L || (align & (align - 1L)) != 0L) return false;
            return Long.remainderUnsigned(offset, align) == Long.remainderUnsigned(vaddr, align);
        }
    }

    public static final class Report {
        public final boolean validElf64;
        public final String parseError;
        public final int elfClass;
        public final int elfData;
        public final int eType;
        public final int eMachine;
        public final boolean hasPtInterp;
        public final boolean hasPtGnuStack;
        public final boolean gnuStackExecutable;
        public final List<PtLoadSegment> ptLoads;
        public final boolean hasDynamic;
        public final boolean hasDynsym;
        public final boolean hasTextrel;
        public final String soname;
        public final List<String> dtNeeded;
        public final List<String> dtRpath;
        public final List<String> dtRunpath;
        public final Set<String> exportedEntryPoints;
        public final Map<String, List<String>> verneed;
        public final AbiKind abiKind;
        public final int derivedMinApi;
        public final List<String> unknownLibcTags;
        public final String maxGlibcVersion;
        public final String maxGlibcxxVersion;
        public final String maxCxxabiVersion;
        public final boolean needsLibHardware;
        public final boolean hasRawSpirvTools;

        Report(boolean validElf64,
               String parseError,
               int elfClass,
               int elfData,
               int eType,
               int eMachine,
               boolean hasPtInterp,
               boolean hasPtGnuStack,
               boolean gnuStackExecutable,
               List<PtLoadSegment> ptLoads,
               boolean hasDynamic,
               boolean hasDynsym,
               boolean hasTextrel,
               String soname,
               List<String> dtNeeded,
               List<String> dtRpath,
               List<String> dtRunpath,
               Set<String> exportedEntryPoints,
               Map<String, List<String>> verneed,
               AbiKind abiKind,
               int derivedMinApi,
               List<String> unknownLibcTags,
               String maxGlibcVersion,
               String maxGlibcxxVersion,
               String maxCxxabiVersion,
               boolean needsLibHardware,
               boolean hasRawSpirvTools) {
            this.validElf64 = validElf64;
            this.parseError = nn(parseError);
            this.elfClass = elfClass;
            this.elfData = elfData;
            this.eType = eType;
            this.eMachine = eMachine;
            this.hasPtInterp = hasPtInterp;
            this.hasPtGnuStack = hasPtGnuStack;
            this.gnuStackExecutable = gnuStackExecutable;
            this.ptLoads = immList(ptLoads);
            this.hasDynamic = hasDynamic;
            this.hasDynsym = hasDynsym;
            this.hasTextrel = hasTextrel;
            this.soname = nn(soname);
            this.dtNeeded = immList(dtNeeded);
            this.dtRpath = immList(dtRpath);
            this.dtRunpath = immList(dtRunpath);
            this.exportedEntryPoints = exportedEntryPoints == null || exportedEntryPoints.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(exportedEntryPoints));
            this.verneed = immVerneedMap(verneed);
            this.abiKind = abiKind != null ? abiKind : AbiKind.UNKNOWN;
            this.derivedMinApi = derivedMinApi;
            this.unknownLibcTags = immList(unknownLibcTags);
            this.maxGlibcVersion = nn(maxGlibcVersion);
            this.maxGlibcxxVersion = nn(maxGlibcxxVersion);
            this.maxCxxabiVersion = nn(maxCxxabiVersion);
            this.needsLibHardware = needsLibHardware;
            this.hasRawSpirvTools = hasRawSpirvTools;
        }

        public boolean hasExport(String symbolName) {
            return symbolName != null && exportedEntryPoints.contains(symbolName);
        }

        public boolean hasCanonicalGuestRunpath() {
            return dtRpath.isEmpty()
                && dtRunpath.size() == 1
                && CANONICAL_GUEST_RUNPATH.equals(dtRunpath.get(0));
        }

        public boolean needsGuestPatchelf() {
            return !hasCanonicalGuestRunpath() || hasRawSpirvTools;
        }
    }

    public static final class ValidationResult {
        public final boolean ok;
        public final List<String> errors;
        public final List<String> warnings;
        public final boolean needsPatchelf;
        public final boolean needsSpirvToolsReplace;

        public ValidationResult(boolean ok,
                                List<String> errors,
                                List<String> warnings,
                                boolean needsPatchelf,
                                boolean needsSpirvToolsReplace) {
            this.ok = ok;
            this.errors = immList(errors);
            this.warnings = immList(warnings);
            this.needsPatchelf = needsPatchelf;
            this.needsSpirvToolsReplace = needsSpirvToolsReplace;
        }

        public String summary() {
            if (errors.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < errors.size(); i++) {
                if (i > 0) sb.append("; ");
                sb.append(errors.get(i));
            }
            return sb.toString();
        }
    }

    /* ======================== PUBLIC INSPECTION ENTRY POINTS ======================== */

    public static Report inspect(byte[] elfBytes) {
        if (elfBytes == null) {
            return parseFailure("ELF input buffer is null", 0, 0);
        }
        if (elfBytes.length > MAX_INSPECT_FILE_BYTES) {
            return parseFailure("ELF buffer exceeds max size (" + elfBytes.length + " bytes)", 0, 0);
        }
        try {
            return inspectSource(new ArrayByteSource(elfBytes));
        } catch (Throwable t) {
            return parseFailure("ELF inspection error: " + safeMsg(t), 0, 0);
        }
    }

    public static Report inspect(File elfFile) {
        if (elfFile == null) {
            return parseFailure("ELF file is null", 0, 0);
        }
        if (!elfFile.isFile()) {
            return parseFailure("ELF file does not exist or is not a regular file", 0, 0);
        }
        long len = elfFile.length();
        if (len < 64L) {
            return parseFailure("File too small to be ELF64 (" + len + " bytes)", 0, 0);
        }
        if (len > MAX_INSPECT_FILE_BYTES) {
            return parseFailure("ELF file exceeds max inspect size (" + len + " bytes)", 0, 0);
        }
        try (RandomAccessFile raf = new RandomAccessFile(elfFile, "r")) {
            return inspectSource(new ChannelByteSource(raf.getChannel(), len));
        } catch (Throwable t) {
            return parseFailure("Cannot read ELF file: " + safeMsg(t), 0, 0);
        }
    }

    /* ======================== PUBLIC VALIDATION GATES ======================== */

    public static ValidationResult validateStrictHost(Report report) {
        return validateStrictHost(report, 0);
    }

    public static ValidationResult validateStrictHost(Report report, int maxAllowedApi) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!validateCommon(report, errors)) {
            return new ValidationResult(false, errors, warnings, false, false);
        }

        if (!report.dtRpath.isEmpty()) {
            errors.add("Host binary contains forbidden DT_RPATH: " + report.dtRpath);
        }
        if (!report.dtRunpath.isEmpty()) {
            errors.add("Host binary must have empty DT_RUNPATH (found: " + report.dtRunpath + ")");
            checkForbiddenRunpathFragments(report.dtRunpath, errors);
        }

        if (report.abiKind == AbiKind.GUEST_GLIBC || report.dtNeeded.contains("libc.so.6")) {
            errors.add("Host binary links Linux glibc (libc.so.6) instead of Android Bionic (libc.so)");
        }
        if (!report.dtNeeded.contains("libc.so")) {
            errors.add("Host binary missing Android Bionic libc.so (found: " + report.dtNeeded + ")");
        }
        List<String> disallowed = findDisallowedNeeded(report.dtNeeded, ALLOWED_HOST_DT_NEEDED, false);
        if (!disallowed.isEmpty()) {
            errors.add("Host binary has disallowed DT_NEEDED outside closed allowlist: " + disallowed);
        }

        if (!report.hasExport(SYM_HMI) && !report.hasExport(SYM_GET_INSTANCE_PROC_ADDR)) {
            errors.add("Host binary must export 'HMI' and/or 'vk_icdGetInstanceProcAddr'");
        }

        if (!report.unknownLibcTags.isEmpty()) {
            warnings.add("Unknown Bionic libc.so version tag(s): " + report.unknownLibcTags);
        }
        if (maxAllowedApi > 0 && report.derivedMinApi > maxAllowedApi) {
            errors.add("Host binary requires Android API " + report.derivedMinApi
                + " via libc.so DT_VERNEED (exceeds device/max API " + maxAllowedApi + ")");
        }

        return new ValidationResult(errors.isEmpty(), errors, warnings, false, false);
    }

    public static ValidationResult validateStrictGuest(Report report) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!validateCommon(report, errors)) {
            return new ValidationResult(false, errors, warnings, false, false);
        }

        if (!report.dtRpath.isEmpty()) {
            errors.add("Guest binary contains forbidden DT_RPATH: " + report.dtRpath);
        }
        checkForbiddenRunpathFragments(report.dtRunpath, errors);
        if (!report.hasCanonicalGuestRunpath()) {
            errors.add("Guest binary DT_RUNPATH must equal '" + CANONICAL_GUEST_RUNPATH
                + "' (found: " + report.dtRunpath + ")");
        }

        if (report.abiKind == AbiKind.HOST_BIONIC || report.dtNeeded.contains("libc.so")) {
            errors.add("Guest binary links Android Bionic (libc.so) instead of Linux glibc (libc.so.6)");
        }
        if (!report.dtNeeded.contains("libc.so.6")) {
            errors.add("Guest binary missing Linux glibc libc.so.6 (found: " + report.dtNeeded + ")");
        }
        List<String> disallowed = findDisallowedNeeded(report.dtNeeded, ALLOWED_GUEST_DT_NEEDED, false);
        if (!disallowed.isEmpty()) {
            errors.add("Guest binary has disallowed DT_NEEDED outside closed allowlist: " + disallowed);
        }

        validateGuestVersionCeilings(report, errors);
        validateGuestExports(report, errors);

        return new ValidationResult(errors.isEmpty(), errors, warnings, false, false);
    }

    /**
     * Validates a raw locally-imported Guest {@code .so} before on-device {@code patchelf} normalization.
     *
     * <p>Allows empty or non-canonical {@code DT_RUNPATH}/{@code DT_RPATH} and upstream
     * {@code libSPIRV-Tools.so} (signaling {@code needsPatchelf=true} and/or
     * {@code needsSpirvToolsReplace=true}), while still enforcing all structural ELF64, 16 KiB
     * alignment, W^X, non-exec stack, ABI, symbol version ceiling, and ICD export gates.
     */
    public static ValidationResult validateLocalGuestBeforePatchelf(Report report) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!validateCommon(report, errors)) {
            return new ValidationResult(false, errors, warnings, false, false);
        }

        if (report.abiKind == AbiKind.HOST_BIONIC || report.dtNeeded.contains("libc.so")) {
            errors.add("Guest binary links Android Bionic (libc.so) instead of Linux glibc (libc.so.6)");
        }
        if (!report.dtNeeded.contains("libc.so.6")) {
            errors.add("Guest binary missing Linux glibc libc.so.6 (found: " + report.dtNeeded + ")");
        }

        List<String> disallowed = findDisallowedNeeded(report.dtNeeded, ALLOWED_GUEST_DT_NEEDED, true);
        if (!disallowed.isEmpty()) {
            errors.add("Guest binary has disallowed DT_NEEDED outside closed allowlist: " + disallowed);
        }

        validateGuestVersionCeilings(report, errors);
        validateGuestExports(report, errors);

        boolean needsSpirvReplace = report.hasRawSpirvTools;
        boolean needsPatchelf = needsSpirvReplace || !report.hasCanonicalGuestRunpath();
        return new ValidationResult(errors.isEmpty(), errors, warnings, needsPatchelf, needsSpirvReplace);
    }

    /* ======================== VERSION TUPLE HELPERS ======================== */

    public static int[] parseVersionTuple(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) return null;
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length == 0 || parts.length > 8) return null;
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 9) return null;
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') return null;
                val = val * 10 + (c - '0');
            }
            out[i] = val;
        }
        return out;
    }

    public static int compareVersionTuples(int[] a, int[] b) {
        int maxLen = Math.max(a != null ? a.length : 0, b != null ? b.length : 0);
        for (int i = 0; i < maxLen; i++) {
            int va = (a != null && i < a.length) ? a[i] : 0;
            int vb = (b != null && i < b.length) ? b[i] : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    public static String formatVersionTuple(int[] v) {
        if (v == null || v.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0) sb.append('.');
            sb.append(v[i]);
        }
        return sb.toString();
    }

    /* ======================== INTERNAL VALIDATION HELPERS ======================== */

    private static boolean validateCommon(Report r, List<String> errors) {
        if (r == null) {
            errors.add("ELF report is null");
            return false;
        }
        if (!r.validElf64) {
            errors.add(r.parseError.isEmpty() ? "Not a valid ELF64 little-endian binary" : r.parseError);
            return false;
        }
        if (r.eType != ET_DYN) {
            errors.add("Expected ET_DYN (" + ET_DYN + "), got e_type=" + r.eType);
        }
        if (r.eMachine != EM_AARCH64) {
            errors.add("Expected EM_AARCH64 (" + EM_AARCH64 + "), got e_machine=" + r.eMachine);
        }
        if (r.ptLoads.isEmpty()) {
            errors.add("ELF contains no PT_LOAD segments");
        } else {
            for (PtLoadSegment seg : r.ptLoads) {
                if (seg.isWritableExecutable()) {
                    errors.add("PT_LOAD[" + seg.index + "] has forbidden PF_W|PF_X flags");
                }
                if (!seg.isAligned(MIN_PT_LOAD_ALIGN)) {
                    errors.add("PT_LOAD[" + seg.index + "] alignment 0x" + Long.toHexString(seg.align)
                        + " (" + seg.align + ") < required " + MIN_PT_LOAD_ALIGN
                        + " bytes (or not power of two)");
                } else if (!seg.isCongruent()) {
                    errors.add("PT_LOAD[" + seg.index + "] misaligned: p_offset=0x"
                        + Long.toHexString(seg.offset) + " % 0x" + Long.toHexString(seg.align)
                        + " != p_vaddr=0x" + Long.toHexString(seg.vaddr)
                        + " % 0x" + Long.toHexString(seg.align));
                }
            }
        }
        if (r.hasPtInterp) {
            errors.add("Shared library must not contain PT_INTERP");
        }
        if (r.gnuStackExecutable) {
            errors.add("PT_GNU_STACK has forbidden PF_X (executable stack)");
        }
        if (!r.hasDynamic) {
            errors.add("Missing .dynamic / PT_DYNAMIC section");
        }
        if (r.hasTextrel) {
            errors.add("ELF contains forbidden DT_TEXTREL (text relocations)");
        }
        if (!r.hasDynsym) {
            errors.add("Missing .dynsym dynamic symbol table");
        }
        return true;
    }

    private static void validateGuestVersionCeilings(Report r, List<String> errors) {
        if (!r.maxGlibcVersion.isEmpty()) {
            int[] v = parseVersionTuple(r.maxGlibcVersion);
            if (v == null || compareVersionTuples(v, DEFAULT_MAX_GLIBC) > 0) {
                errors.add("Guest binary requires GLIBC_" + r.maxGlibcVersion
                    + " (exceeds max allowed GLIBC_" + DEFAULT_MAX_GLIBC_STR + ")");
            }
        }
        if (!r.maxGlibcxxVersion.isEmpty()) {
            int[] v = parseVersionTuple(r.maxGlibcxxVersion);
            if (v == null || compareVersionTuples(v, DEFAULT_MAX_GLIBCXX) > 0) {
                errors.add("Guest binary requires GLIBCXX_" + r.maxGlibcxxVersion
                    + " (exceeds max allowed GLIBCXX_" + DEFAULT_MAX_GLIBCXX_STR + ")");
            }
        }
        if (!r.maxCxxabiVersion.isEmpty()) {
            int[] v = parseVersionTuple(r.maxCxxabiVersion);
            if (v == null || compareVersionTuples(v, DEFAULT_MAX_CXXABI) > 0) {
                errors.add("Guest binary requires CXXABI_" + r.maxCxxabiVersion
                    + " (exceeds max allowed CXXABI_" + DEFAULT_MAX_CXXABI_STR + ")");
            }
        }
    }

    private static void validateGuestExports(Report r, List<String> errors) {
        if (!r.hasExport(SYM_GET_INSTANCE_PROC_ADDR)) {
            errors.add("Guest binary missing exported '" + SYM_GET_INSTANCE_PROC_ADDR + "'");
        }
        if (!r.hasExport(SYM_NEGOTIATE_ICD_VERSION)) {
            errors.add("Guest binary missing exported '" + SYM_NEGOTIATE_ICD_VERSION + "'");
        }
    }

    private static List<String> findDisallowedNeeded(List<String> needed,
                                                     Set<String> allowlist,
                                                     boolean allowRawSpirvTools) {
        List<String> disallowed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String lib : needed) {
            if (allowlist.contains(lib)) continue;
            if (allowRawSpirvTools && RAW_SPIRV_TOOLS_NEEDED.equals(lib)) continue;
            if (seen.add(lib)) disallowed.add(lib);
        }
        Collections.sort(disallowed);
        return disallowed;
    }

    private static void checkForbiddenRunpathFragments(List<String> runpaths, List<String> errors) {
        for (String rp : runpaths) {
            for (String frag : FORBIDDEN_PATH_FRAGMENTS) {
                if (rp.contains(frag)) {
                    errors.add("DT_RUNPATH contains forbidden path fragment '" + frag + "': " + rp);
                }
            }
            for (String seg : rp.split(":", -1)) {
                if ("/home".equals(seg)) {
                    errors.add("DT_RUNPATH contains forbidden path '/home': " + rp);
                }
            }
        }
    }

    /* ======================== ELF64 PARSING ENGINE ======================== */

    private interface ByteSource {
        long size();
        byte[] readExact(long offset, int length, int maxAllowed, String label) throws IOException;
    }

    private static final class ArrayByteSource implements ByteSource {
        private final byte[] data;

        ArrayByteSource(byte[] data) {
            this.data = data;
        }

        @Override
        public long size() {
            return data.length;
        }

        @Override
        public byte[] readExact(long offset, int length, int maxAllowed, String label) throws IOException {
            validateRange(offset, length, data.length, maxAllowed, label);
            byte[] out = new byte[length];
            System.arraycopy(data, (int) offset, out, 0, length);
            return out;
        }
    }

    private static final class ChannelByteSource implements ByteSource {
        private final FileChannel channel;
        private final long fileSize;

        ChannelByteSource(FileChannel channel, long fileSize) {
            this.channel = channel;
            this.fileSize = fileSize;
        }

        @Override
        public long size() {
            return fileSize;
        }

        @Override
        public byte[] readExact(long offset, int length, int maxAllowed, String label) throws IOException {
            validateRange(offset, length, fileSize, maxAllowed, label);
            byte[] out = new byte[length];
            ByteBuffer bb = ByteBuffer.wrap(out);
            long pos = offset;
            while (bb.hasRemaining()) {
                int n = channel.read(bb, pos);
                if (n < 0) {
                    throw new IOException("Truncated ELF while reading " + label
                        + " at offset " + offset + " (size " + length + ")");
                }
                pos += n;
            }
            return out;
        }
    }

    private static void validateRange(long offset, int length, long fileSize, int maxAllowed, String label)
            throws IOException {
        if (offset < 0L || length < 0) {
            throw new IOException("Invalid bounds for " + label
                + ": offset=" + offset + ", size=" + length);
        }
        if (length > maxAllowed) {
            throw new IOException(label + " exceeds safety cap (" + length + " > " + maxAllowed + ")");
        }
        if (offset > fileSize || length > fileSize - offset) {
            throw new IOException(label + " extends past EOF (offset=" + offset
                + ", size=" + length + ", fileSize=" + fileSize + ")");
        }
    }

    private static final class SectionHeader {
        final int shType;
        final long shOffset;
        final long shSize;
        final int shLink;
        final int shInfo;
        final long shEntsize;

        SectionHeader(int shType, long shOffset, long shSize, int shLink, int shInfo, long shEntsize) {
            this.shType = shType;
            this.shOffset = shOffset;
            this.shSize = shSize;
            this.shLink = shLink;
            this.shInfo = shInfo;
            this.shEntsize = shEntsize;
        }
    }

    private static final class VaddrRegion {
        final long fileOffset;
        final long availBytes;

        VaddrRegion(long fileOffset, long availBytes) {
            this.fileOffset = fileOffset;
            this.availBytes = availBytes;
        }
    }

    private static Report inspectSource(ByteSource src) throws IOException {
        long fileSize = src.size();
        if (fileSize < 64L) {
            return parseFailure("File too small to be ELF64 (" + fileSize + " bytes)", 0, 0);
        }

        byte[] ehdr = src.readExact(0L, 64, 64, "ELF64 header");
        if (ehdr[0] != 0x7f || ehdr[1] != 'E' || ehdr[2] != 'L' || ehdr[3] != 'F') {
            return parseFailure("Not an ELF file (invalid magic)", 0, 0);
        }
        int eiClass = ehdr[4] & 0xff;
        int eiData = ehdr[5] & 0xff;
        if (eiClass != ELFCLASS64) {
            return parseFailure("Expected ELFCLASS64 (2), got " + eiClass, eiClass, eiData);
        }
        if (eiData != ELFDATA2LSB) {
            return parseFailure("Expected little-endian ELFDATA2LSB (1), got " + eiData, eiClass, eiData);
        }

        int eType = u16(ehdr, 16);
        int eMachine = u16(ehdr, 18);
        long ePhoff = i64(ehdr, 32);
        long eShoff = i64(ehdr, 40);
        int ePhentsize = u16(ehdr, 54);
        int ePhnum = u16(ehdr, 56);
        int eShentsize = u16(ehdr, 58);
        int eShnum = u16(ehdr, 60);

        /* 1. Program headers */
        List<PtLoadSegment> ptLoads = new ArrayList<>();
        boolean hasPtInterp = false;
        boolean hasPtGnuStack = false;
        boolean gnuStackExec = false;
        long ptDynamicOff = -1L;
        long ptDynamicSize = 0L;

        if (ePhnum > 0 && ePhoff > 0L) {
            if (ePhentsize < 56) {
                return parseFailure("Invalid ELF64 program header entry size: " + ePhentsize, eiClass, eiData);
            }
            long phBytesLong = (long) ePhnum * (long) ePhentsize;
            if (phBytesLong > MAX_PH_TABLE_BYTES || ePhoff > fileSize || phBytesLong > fileSize - ePhoff) {
                return parseFailure("Program header table out of bounds", eiClass, eiData);
            }
            byte[] phTable = src.readExact(ePhoff, (int) phBytesLong, MAX_PH_TABLE_BYTES, "program headers");
            for (int idx = 0; idx < ePhnum; idx++) {
                int base = idx * ePhentsize;
                int pType = i32(phTable, base);
                int pFlags = i32(phTable, base + 4);
                long pOffset = i64(phTable, base + 8);
                long pVaddr = i64(phTable, base + 16);
                long pFilesz = i64(phTable, base + 32);
                long pMemsz = i64(phTable, base + 40);
                long pAlign = i64(phTable, base + 48);

                if (pType == PT_INTERP) {
                    hasPtInterp = true;
                } else if (pType == PT_GNU_STACK) {
                    hasPtGnuStack = true;
                    if ((pFlags & PF_X) != 0) gnuStackExec = true;
                } else if (pType == PT_LOAD) {
                    ptLoads.add(new PtLoadSegment(idx, pFlags, pOffset, pVaddr, pFilesz, pMemsz, pAlign));
                } else if (pType == PT_DYNAMIC && ptDynamicOff < 0L) {
                    ptDynamicOff = pOffset;
                    ptDynamicSize = pFilesz;
                }
            }
        }

        /* 2. Section headers (optional; falls back to PT_DYNAMIC when stripped) */
        List<SectionHeader> sections = Collections.emptyList();
        if (eShnum > 0 && eShoff > 0L) {
            if (eShentsize < 64) {
                return parseFailure("Invalid ELF64 section header entry size: " + eShentsize, eiClass, eiData);
            }
            long shBytesLong = (long) eShnum * (long) eShentsize;
            if (shBytesLong > MAX_SH_TABLE_BYTES || eShoff > fileSize || shBytesLong > fileSize - eShoff) {
                return parseFailure("Section header table out of bounds", eiClass, eiData);
            }
            byte[] shTable = src.readExact(eShoff, (int) shBytesLong, MAX_SH_TABLE_BYTES, "section headers");
            List<SectionHeader> parsed = new ArrayList<>(eShnum);
            for (int idx = 0; idx < eShnum; idx++) {
                int base = idx * eShentsize;
                int shType = i32(shTable, base + 4);
                long shOffset = i64(shTable, base + 24);
                long shSize = i64(shTable, base + 32);
                int shLink = i32(shTable, base + 40);
                int shInfo = i32(shTable, base + 44);
                long shEntsize = i64(shTable, base + 56);
                parsed.add(new SectionHeader(shType, shOffset, shSize, shLink, shInfo, shEntsize));
            }
            sections = parsed;
        }

        SectionHeader dynSec = findSectionByType(sections, SHT_DYNAMIC);
        SectionHeader dynsymSec = findSectionByType(sections, SHT_DYNSYM);
        SectionHeader verneedSec = findSectionByType(sections, SHT_GNU_VERNEED);

        /* 3. Dynamic section (.dynamic via SHT_DYNAMIC, fallback PT_DYNAMIC) */
        boolean hasDynamic = false;
        boolean hasTextrel = false;
        String soname = "";
        List<String> dtNeeded = new ArrayList<>();
        List<String> dtRpath = new ArrayList<>();
        List<String> dtRunpath = new ArrayList<>();
        byte[] dynstrBytes = null;

        long dtStrtabVaddr = -1L;
        long dtStrsz = -1L;
        long dtSymtabVaddr = -1L;
        long dtSyment = 24L;
        long dtHashVaddr = -1L;
        long dtGnuHashVaddr = -1L;
        long dtVerneedVaddr = -1L;
        long dtVerneedNum = 0L;

        byte[] dynBytes = null;
        int dynEntsize = 16;
        if (dynSec != null) {
            if (dynSec.shSize < 0L || dynSec.shSize > MAX_DYNAMIC_BYTES) {
                return parseFailure(".dynamic section size invalid: " + dynSec.shSize, eiClass, eiData);
            }
            dynBytes = src.readExact(dynSec.shOffset, (int) dynSec.shSize, MAX_DYNAMIC_BYTES, ".dynamic");
            if (dynSec.shEntsize >= 16L && dynSec.shEntsize <= 256L) {
                dynEntsize = (int) dynSec.shEntsize;
            }
            SectionHeader dynstrSec = linkedStrtab(sections, dynSec.shLink);
            if (dynstrSec != null) {
                if (dynstrSec.shSize < 0L || dynstrSec.shSize > MAX_STRTAB_BYTES) {
                    return parseFailure(".dynstr section size invalid: " + dynstrSec.shSize, eiClass, eiData);
                }
                dynstrBytes = src.readExact(
                    dynstrSec.shOffset, (int) dynstrSec.shSize, MAX_STRTAB_BYTES, ".dynstr");
            }
        } else if (ptDynamicOff >= 0L && ptDynamicSize > 0L) {
            if (ptDynamicSize > MAX_DYNAMIC_BYTES) {
                return parseFailure("PT_DYNAMIC size invalid: " + ptDynamicSize, eiClass, eiData);
            }
            dynBytes = src.readExact(ptDynamicOff, (int) ptDynamicSize, MAX_DYNAMIC_BYTES, "PT_DYNAMIC");
        }

        List<Long> neededOffs = new ArrayList<>();
        List<Long> rpathOffs = new ArrayList<>();
        List<Long> runpathOffs = new ArrayList<>();
        long sonameOff = -1L;

        if (dynBytes != null) {
            hasDynamic = true;
            for (int off = 0; off + 16 <= dynBytes.length; off += dynEntsize) {
                long dTag = i64(dynBytes, off);
                long dVal = i64(dynBytes, off + 8);
                if (dTag == DT_NULL) break;
                if (dTag == DT_NEEDED) {
                    neededOffs.add(dVal);
                } else if (dTag == DT_RPATH) {
                    rpathOffs.add(dVal);
                } else if (dTag == DT_RUNPATH) {
                    runpathOffs.add(dVal);
                } else if (dTag == DT_SONAME) {
                    sonameOff = dVal;
                } else if (dTag == DT_TEXTREL || (dTag == DT_FLAGS && (dVal & DF_TEXTREL) != 0L)) {
                    hasTextrel = true;
                } else if (dTag == DT_STRTAB) {
                    dtStrtabVaddr = dVal;
                } else if (dTag == DT_STRSZ) {
                    dtStrsz = dVal;
                } else if (dTag == DT_SYMTAB) {
                    dtSymtabVaddr = dVal;
                } else if (dTag == DT_SYMENT) {
                    if (dVal >= 24L && dVal <= 256L) dtSyment = dVal;
                } else if (dTag == DT_HASH) {
                    dtHashVaddr = dVal;
                } else if (dTag == DT_GNU_HASH) {
                    dtGnuHashVaddr = dVal;
                } else if (dTag == DT_VERNEED) {
                    dtVerneedVaddr = dVal;
                } else if (dTag == DT_VERNEEDNUM) {
                    dtVerneedNum = dVal;
                }
            }

            if (dynstrBytes == null && dtStrtabVaddr >= 0L && dtStrsz > 0L && dtStrsz <= MAX_STRTAB_BYTES) {
                VaddrRegion reg = vaddrToFile(ptLoads, dtStrtabVaddr);
                if (reg != null && dtStrsz <= reg.availBytes) {
                    dynstrBytes = src.readExact(reg.fileOffset, (int) dtStrsz, MAX_STRTAB_BYTES, "DT_STRTAB");
                }
            }

            if (dynstrBytes != null) {
                for (Long offVal : neededOffs) {
                    String s = readCstr(dynstrBytes, offVal);
                    if (!s.isEmpty()) dtNeeded.add(s);
                }
                for (Long offVal : rpathOffs) {
                    String s = readCstr(dynstrBytes, offVal);
                    if (!s.isEmpty()) dtRpath.add(s);
                }
                for (Long offVal : runpathOffs) {
                    String s = readCstr(dynstrBytes, offVal);
                    if (!s.isEmpty()) dtRunpath.add(s);
                }
                if (sonameOff >= 0L) {
                    soname = readCstr(dynstrBytes, sonameOff);
                }
            }
        }

        /* 4. Dynamic symbols (.dynsym via SHT_DYNSYM, fallback DT_SYMTAB/DT_STRTAB) */
        boolean hasDynsym = false;
        Set<String> exportedEntryPoints = new LinkedHashSet<>();

        if (dynsymSec != null) {
            SectionHeader symStrSec = linkedStrtab(sections, dynsymSec.shLink);
            byte[] symStrBytes = null;
            if (symStrSec != null) {
                if (symStrSec.shSize < 0L || symStrSec.shSize > MAX_STRTAB_BYTES) {
                    return parseFailure(".dynsym strtab size invalid: " + symStrSec.shSize, eiClass, eiData);
                }
                symStrBytes = src.readExact(
                    symStrSec.shOffset, (int) symStrSec.shSize, MAX_STRTAB_BYTES, ".dynsym strtab");
            } else {
                symStrBytes = dynstrBytes;
            }
            if (symStrBytes != null && dynsymSec.shSize >= 0L && dynsymSec.shSize <= MAX_DYNSYM_BYTES) {
                byte[] dynsymBytes = src.readExact(
                    dynsymSec.shOffset, (int) dynsymSec.shSize, MAX_DYNSYM_BYTES, ".dynsym");
                int symEnt = (dynsymSec.shEntsize >= 24L && dynsymSec.shEntsize <= 256L)
                    ? (int) dynsymSec.shEntsize : 24;
                hasDynsym = true;
                scanExportedSymbols(dynsymBytes, symEnt, symStrBytes, exportedEntryPoints);
            }
        } else if (dtSymtabVaddr >= 0L && dynstrBytes != null) {
            VaddrRegion symReg = vaddrToFile(ptLoads, dtSymtabVaddr);
            if (symReg != null) {
                int symEnt = (int) dtSyment;
                long symCount = estimateDynsymCountFromHash(src, ptLoads, dtHashVaddr, dtGnuHashVaddr);
                long symBytesLen;
                if (symCount > 0L) {
                    symBytesLen = Math.min(symCount * symEnt, Math.min(symReg.availBytes, MAX_DYNSYM_BYTES));
                } else if (Long.compareUnsigned(dtStrtabVaddr, dtSymtabVaddr) > 0) {
                    long gap = dtStrtabVaddr - dtSymtabVaddr;
                    symBytesLen = (gap > 0L)
                        ? Math.min(gap, Math.min(symReg.availBytes, MAX_DYNSYM_BYTES)) : 0L;
                } else {
                    symBytesLen = 0L;
                }
                if (symBytesLen >= symEnt) {
                    byte[] dynsymBytes = src.readExact(
                        symReg.fileOffset, (int) symBytesLen, MAX_DYNSYM_BYTES, "DT_SYMTAB");
                    hasDynsym = true;
                    scanExportedSymbols(dynsymBytes, symEnt, dynstrBytes, exportedEntryPoints);
                }
            }
        }

        /* 5. Symbol version requirements (.gnu.version_r via SHT_GNU_VERNEED, fallback DT_VERNEED) */
        Map<String, List<String>> verneedMap = new LinkedHashMap<>();
        if (verneedSec != null && verneedSec.shSize > 0L) {
            if (verneedSec.shSize > MAX_VERNEED_BYTES) {
                return parseFailure(".gnu.version_r size invalid: " + verneedSec.shSize, eiClass, eiData);
            }
            byte[] vnBytes = src.readExact(
                verneedSec.shOffset, (int) verneedSec.shSize, MAX_VERNEED_BYTES, ".gnu.version_r");
            SectionHeader vnStrSec = linkedStrtab(sections, verneedSec.shLink);
            byte[] vnStrBytes = dynstrBytes;
            if (vnStrSec != null && vnStrSec.shSize >= 0L && vnStrSec.shSize <= MAX_STRTAB_BYTES) {
                vnStrBytes = src.readExact(
                    vnStrSec.shOffset, (int) vnStrSec.shSize, MAX_STRTAB_BYTES, ".gnu.version_r strtab");
            }
            if (vnStrBytes != null) {
                verneedMap = parseVerneed(vnBytes, vnStrBytes, verneedSec.shInfo);
            }
        } else if (dtVerneedVaddr >= 0L && dtVerneedNum > 0L && dynstrBytes != null) {
            VaddrRegion vnReg = vaddrToFile(ptLoads, dtVerneedVaddr);
            if (vnReg != null && vnReg.availBytes >= 16L) {
                int len = (int) Math.min(vnReg.availBytes, MAX_VERNEED_BYTES);
                byte[] vnBytes = src.readExact(vnReg.fileOffset, len, MAX_VERNEED_BYTES, "DT_VERNEED");
                int expected = (int) Math.min(dtVerneedNum, MAX_VERNEED_NODES);
                verneedMap = parseVerneed(vnBytes, dynstrBytes, expected);
            }
        }

        /* 6. Derived ABI classification, Host minApi, and Guest version ceilings */
        boolean hasBionic = dtNeeded.contains("libc.so");
        boolean hasGlibc = dtNeeded.contains("libc.so.6");
        AbiKind abiKind;
        if (hasBionic && !hasGlibc) {
            abiKind = AbiKind.HOST_BIONIC;
        } else if (hasGlibc && !hasBionic) {
            abiKind = AbiKind.GUEST_GLIBC;
        } else {
            abiKind = AbiKind.UNKNOWN;
        }

        int derivedMinApi = DEFAULT_HOST_MIN_API;
        List<String> unknownLibcTags = new ArrayList<>();
        List<String> libcTags = verneedMap.get("libc.so");
        if (libcTags != null) {
            for (String tag : libcTags) {
                Integer mapped = BIONIC_VERNEED_API.get(tag);
                if (mapped != null) {
                    if (mapped > derivedMinApi) derivedMinApi = mapped;
                } else if (tag.startsWith("LIBC_")) {
                    unknownLibcTags.add(tag);
                    if (UNKNOWN_LIBC_MIN_API > derivedMinApi) derivedMinApi = UNKNOWN_LIBC_MIN_API;
                }
            }
        }

        int[] maxGlibc = null;
        int[] maxGlibcxx = null;
        int[] maxCxxabi = null;
        for (List<String> tags : verneedMap.values()) {
            for (String tag : tags) {
                Matcher mg = GLIBC_VER_RE.matcher(tag);
                if (mg.matches()) {
                    int[] v = parseVersionTuple(mg.group(1));
                    if (v != null && (maxGlibc == null || compareVersionTuples(v, maxGlibc) > 0)) {
                        maxGlibc = v;
                    }
                    continue;
                }
                Matcher mx = GLIBCXX_VER_RE.matcher(tag);
                if (mx.matches()) {
                    int[] v = parseVersionTuple(mx.group(1));
                    if (v != null && (maxGlibcxx == null || compareVersionTuples(v, maxGlibcxx) > 0)) {
                        maxGlibcxx = v;
                    }
                    continue;
                }
                Matcher mc = CXXABI_VER_RE.matcher(tag);
                if (mc.matches()) {
                    int[] v = parseVersionTuple(mc.group(1));
                    if (v != null && (maxCxxabi == null || compareVersionTuples(v, maxCxxabi) > 0)) {
                        maxCxxabi = v;
                    }
                }
            }
        }

        boolean needsLibHardware = dtNeeded.contains("libhardware.so");
        boolean hasRawSpirvTools = dtNeeded.contains(RAW_SPIRV_TOOLS_NEEDED);

        return new Report(
            true,
            "",
            eiClass,
            eiData,
            eType,
            eMachine,
            hasPtInterp,
            hasPtGnuStack,
            gnuStackExec,
            ptLoads,
            hasDynamic,
            hasDynsym,
            hasTextrel,
            soname,
            dtNeeded,
            dtRpath,
            dtRunpath,
            exportedEntryPoints,
            verneedMap,
            abiKind,
            derivedMinApi,
            unknownLibcTags,
            formatVersionTuple(maxGlibc),
            formatVersionTuple(maxGlibcxx),
            formatVersionTuple(maxCxxabi),
            needsLibHardware,
            hasRawSpirvTools
        );
    }

    private static void scanExportedSymbols(byte[] dynsymBytes,
                                            int symEnt,
                                            byte[] strtabBytes,
                                            Set<String> out) {
        for (int off = 0; off + 24 <= dynsymBytes.length; off += symEnt) {
            long stName = u32(dynsymBytes, off);
            int stInfo = dynsymBytes[off + 4] & 0xff;
            int stOther = dynsymBytes[off + 5] & 0xff;
            int stShndx = u16(dynsymBytes, off + 6);

            if (stShndx == SHN_UNDEF) continue;
            int bind = (stInfo >>> 4) & 0xf;
            if (bind != STB_GLOBAL && bind != STB_WEAK) continue;
            int vis = stOther & 0x3;
            if (vis != STV_DEFAULT && vis != STV_PROTECTED) continue;

            String name = readCstr(strtabBytes, stName);
            if (TRACKED_ENTRY_POINTS.contains(name)) {
                out.add(name);
            }
        }
    }

    private static Map<String, List<String>> parseVerneed(byte[] verneedBytes,
                                                          byte[] strtabBytes,
                                                          int expectedEntries) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (verneedBytes == null || verneedBytes.length < 16 || strtabBytes == null) {
            return result;
        }
        int limit = (expectedEntries > 0 && expectedEntries <= MAX_VERNEED_NODES)
            ? expectedEntries : MAX_VERNEED_NODES;
        Set<Integer> seen = new HashSet<>();
        int off = 0;
        int count = 0;
        while (off >= 0 && off + 16 <= verneedBytes.length && count < limit) {
            if (!seen.add(off)) break;
            count++;
            int vnCnt = u16(verneedBytes, off + 2);
            long vnFile = u32(verneedBytes, off + 4);
            long vnAux = u32(verneedBytes, off + 8);
            long vnNext = u32(verneedBytes, off + 12);

            String soname = readCstr(strtabBytes, vnFile);
            List<String> tags = result.get(soname);
            if (tags == null) {
                tags = new ArrayList<>();
                result.put(soname, tags);
            }

            long auxOffLong = (long) off + vnAux;
            Set<Integer> seenAux = new HashSet<>();
            int auxLimit = Math.min(vnCnt, MAX_VERNEED_AUX);
            for (int i = 0; i < auxLimit; i++) {
                if (auxOffLong < 0L || auxOffLong + 16L > verneedBytes.length) break;
                int auxOff = (int) auxOffLong;
                if (!seenAux.add(auxOff)) break;
                long vnaName = u32(verneedBytes, auxOff + 8);
                long vnaNext = u32(verneedBytes, auxOff + 12);
                String tag = readCstr(strtabBytes, vnaName);
                if (!tag.isEmpty()) tags.add(tag);
                if (vnaNext == 0L) break;
                auxOffLong += vnaNext;
            }

            if (vnNext == 0L) break;
            long nextOffLong = (long) off + vnNext;
            if (nextOffLong < 0L || nextOffLong > verneedBytes.length) break;
            off = (int) nextOffLong;
        }
        return result;
    }

    private static long estimateDynsymCountFromHash(ByteSource src,
                                                    List<PtLoadSegment> ptLoads,
                                                    long dtHashVaddr,
                                                    long dtGnuHashVaddr) throws IOException {
        if (dtHashVaddr >= 0L) {
            VaddrRegion reg = vaddrToFile(ptLoads, dtHashVaddr);
            if (reg != null && reg.availBytes >= 8L) {
                byte[] hdr = src.readExact(reg.fileOffset, 8, 8, "DT_HASH");
                long nchain = u32(hdr, 4);
                if (nchain > 0L && nchain <= MAX_DYNSYM_FALLBACK_COUNT) {
                    return nchain;
                }
            }
        }
        if (dtGnuHashVaddr >= 0L) {
            VaddrRegion reg = vaddrToFile(ptLoads, dtGnuHashVaddr);
            if (reg != null && reg.availBytes >= 16L) {
                int toRead = (int) Math.min(reg.availBytes, MAX_HASH_BYTES);
                byte[] buf = src.readExact(reg.fileOffset, toRead, MAX_HASH_BYTES, "DT_GNU_HASH");
                long nbuckets = u32(buf, 0);
                long symoffset = u32(buf, 4);
                long bloomSize = u32(buf, 8);
                long bucketsOff = 16L + bloomSize * 8L;
                long chainsOff = bucketsOff + nbuckets * 4L;
                if (nbuckets <= 65536L && bloomSize <= 65536L
                        && bucketsOff >= 16L && chainsOff >= bucketsOff && chainsOff <= buf.length) {
                    long maxSym = 0L;
                    for (int i = 0; i < nbuckets; i++) {
                        long b = u32(buf, (int) bucketsOff + i * 4);
                        if (b > maxSym) maxSym = b;
                    }
                    if (maxSym < symoffset) {
                        return symoffset <= MAX_DYNSYM_FALLBACK_COUNT ? symoffset : 0L;
                    }
                    long cur = maxSym;
                    int steps = 0;
                    while (steps < MAX_DYNSYM_FALLBACK_COUNT) {
                        long chainIdx = cur - symoffset;
                        long wordOff = chainsOff + chainIdx * 4L;
                        if (chainIdx < 0L || wordOff + 4L > buf.length) break;
                        long word = u32(buf, (int) wordOff);
                        if ((word & 1L) != 0L) {
                            return Math.min(cur + 1L, MAX_DYNSYM_FALLBACK_COUNT);
                        }
                        cur++;
                        steps++;
                    }
                }
            }
        }
        return 0L;
    }

    private static VaddrRegion vaddrToFile(List<PtLoadSegment> ptLoads, long vaddr) {
        for (PtLoadSegment seg : ptLoads) {
            if (seg.filesz <= 0L || seg.offset < 0L) continue;
            if (Long.compareUnsigned(vaddr, seg.vaddr) >= 0) {
                long delta = vaddr - seg.vaddr;
                if (Long.compareUnsigned(delta, seg.filesz) < 0) {
                    long fileOff = seg.offset + delta;
                    long avail = seg.filesz - delta;
                    if (fileOff >= 0L && avail > 0L) {
                        return new VaddrRegion(fileOff, avail);
                    }
                }
            }
        }
        return null;
    }

    private static SectionHeader findSectionByType(List<SectionHeader> sections, int type) {
        for (SectionHeader sh : sections) {
            if (sh.shType == type) return sh;
        }
        return null;
    }

    private static SectionHeader linkedStrtab(List<SectionHeader> sections, int shLink) {
        if (shLink > 0 && shLink < sections.size()) {
            SectionHeader candidate = sections.get(shLink);
            if (candidate.shType == SHT_STRTAB) return candidate;
        }
        return null;
    }

    private static Report parseFailure(String msg, int elfClass, int elfData) {
        return new Report(
            false, msg, elfClass, elfData, 0, 0,
            false, false, false, Collections.emptyList(),
            false, false, false, "",
            Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
            Collections.emptySet(), Collections.emptyMap(),
            AbiKind.UNKNOWN, DEFAULT_HOST_MIN_API, Collections.emptyList(),
            "", "", "", false, false
        );
    }

    private static String readCstr(byte[] blob, long offsetLong) {
        if (blob == null || offsetLong < 0L || offsetLong >= blob.length) return "";
        int start = (int) offsetLong;
        int end = start;
        int maxEnd = Math.min(blob.length, start + 4096);
        while (end < maxEnd && blob[end] != 0) end++;
        if (end == start) return "";
        return new String(blob, start, end - start, StandardCharsets.UTF_8);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int i32(byte[] b, int off) {
        return (b[off] & 0xff)
            | ((b[off + 1] & 0xff) << 8)
            | ((b[off + 2] & 0xff) << 16)
            | ((b[off + 3] & 0xff) << 24);
    }

    private static long u32(byte[] b, int off) {
        return i32(b, off) & 0xffffffffL;
    }

    private static long i64(byte[] b, int off) {
        return (b[off] & 0xffL)
            | ((b[off + 1] & 0xffL) << 8)
            | ((b[off + 2] & 0xffL) << 16)
            | ((b[off + 3] & 0xffL) << 24)
            | ((b[off + 4] & 0xffL) << 32)
            | ((b[off + 5] & 0xffL) << 40)
            | ((b[off + 6] & 0xffL) << 48)
            | ((b[off + 7] & 0xffL) << 56);
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return (m != null && !m.isEmpty()) ? m : t.getClass().getSimpleName();
    }

    private static <T> List<T> immList(List<T> src) {
        if (src == null || src.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(src));
    }

    private static Map<String, List<String>> immVerneedMap(Map<String, List<String>> src) {
        if (src == null || src.isEmpty()) return Collections.emptyMap();
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : src.entrySet()) {
            copy.put(nn(e.getKey()), immList(e.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }
}
