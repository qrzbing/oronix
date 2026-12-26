package today.honkai.oronix.gpu;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONObject;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;

/**
 * Zero-Nix immutable Linux Guest GPU driver pack store mounted read-only at {@code /run/oronix/gpu}.
 *
 * <p>Storage layout under {@code <filesDir>/gpu-guest/}:
 * <ul>
 *   <li>{@code packs/<packId>/} ({@code 0555} dirs, {@code 0444} files — immutable once committed
 *       so running Linux guests never hit {@code SIGBUS} during driver updates)</li>
 *   <li>{@code packs/<packId>/{pack-meta.json, icd.json, [oronix-driver.json], lib/<libName>}}</li>
 *   <li>{@code current} relative symlink {@code -> packs/<packId>} flipped atomically via
 *       {@code symlink(current.tmp.<pid>) + Os.rename}</li>
 * </ul>
 *
 * <p>Lock invariant: {@code GUEST_GPU_LOCK} is NEVER nested inside {@link SharedNixStore#NIX_LOCK}
 * or {@link TurnipStore}'s host locks, and is NEVER held while calling {@link GuestFsSync},
 * {@link InstanceStore}, or {@link GuestCommandRunner}.
 */
public final class GuestGpuStore {
    private static final String TAG = "OronixGPU";
    private static final String ROOT_DIR_NAME = "gpu-guest";
    private static final String PACKS_DIR_NAME = "packs";
    private static final String CURRENT_LINK_NAME = "current";
    private static final String PACK_META_NAME = "pack-meta.json";
    private static final String SPEC_MANIFEST_NAME = "oronix-driver.json";
    private static final String ICD_JSON_NAME = "icd.json";
    private static final String LIB_DIR_NAME = "lib";
    private static final String SOURCE_CATALOG = "catalog";
    private static final String SOURCE_LOCAL = "local";

    private static final int MAX_LOCAL_ZIP_ENTRIES = 128;
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_ICD_JSON_BYTES = 64 * 1024;
    private static final int MAX_PACK_META_BYTES = 64 * 1024;
    private static final int MAX_CD_BYTES = 4 * 1024 * 1024;
    private static final long STALE_STAGE_AGE_MS = 5L * 60L * 1000L;

    /* Lock invariant: NEVER nested inside SharedNixStore.NIX_LOCK or TurnipStore.HOST_TURNIP_LOCK. */
    private static final Object GUEST_GPU_LOCK = new Object();

    private GuestGpuStore() {}

    /* ======================== MODELS & EXCEPTIONS ======================== */

    /**
     * Checked exception raised when a user imports an Android Bionic Host binary into the Linux
     * Guest importer (or a Linux glibc Guest binary into the Android Host importer), allowing the UI
     * to offer a 1-tap redirect to the matching importer.
     */
    public static final class WrongAbiException extends IOException {
        public final Elf64InspectLogic.AbiKind detectedAbi;
        public final Elf64InspectLogic.Report elfReport;

        public WrongAbiException(Elf64InspectLogic.AbiKind detectedAbi, String message) {
            this(detectedAbi, null, message);
        }

        public WrongAbiException(Elf64InspectLogic.AbiKind detectedAbi,
                                 Elf64InspectLogic.Report elfReport,
                                 String message) {
            super(message);
            this.detectedAbi = detectedAbi != null ? detectedAbi : Elf64InspectLogic.AbiKind.UNKNOWN;
            this.elfReport = elfReport;
        }
    }

    /** Result of the Option A runtime WSI library sentinel check under {@code /run/current-system/sw/share/nix-ld/lib}. */
    public static final class WsiLibCheckResult {
        public final boolean ready;
        public final List<String> missingLibs;

        public WsiLibCheckResult(boolean ready, List<String> missingLibs) {
            this.ready = ready;
            this.missingLibs = missingLibs == null || missingLibs.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(missingLibs));
        }
    }

    /** Immutable local metadata for a committed pack under {@code <filesDir>/gpu-guest/packs/<packId>/}. */
    public static final class InstalledPack {
        public final String packId;
        public final String family;
        public final String channel;
        public final String version;
        public final String sha256;
        public final String assetSha256;
        public final String libName;
        public final String vulkanApiVersion;
        public final String source;
        public final long installedAtMs;
        public final Map<String, String> guestEnv;

        public InstalledPack(String packId,
                             String family,
                             String channel,
                             String version,
                             String sha256,
                             String assetSha256,
                             String libName,
                             String vulkanApiVersion,
                             String source,
                             long installedAtMs,
                             Map<String, String> guestEnv) {
            this.packId = nn(packId);
            this.family = !nn(family).isEmpty() ? family.trim().toLowerCase(Locale.US) : TurnipLogic.FAMILY_TURNIP;
            this.channel = nn(channel);
            this.version = nn(version);
            this.sha256 = nn(sha256).trim().toLowerCase(Locale.US);
            this.assetSha256 = nn(assetSha256).trim().toLowerCase(Locale.US);
            this.libName = nn(libName);
            this.vulkanApiVersion = nn(vulkanApiVersion);
            this.source = SOURCE_CATALOG.equalsIgnoreCase(source) ? SOURCE_CATALOG : SOURCE_LOCAL;
            this.installedAtMs = Math.max(0L, installedAtMs);
            this.guestEnv = GpuCatalogLogic.filterSafeGpuEnv(guestEnv);
        }

        public boolean isCustomLocal() {
            return SOURCE_LOCAL.equals(source) || channel.isEmpty();
        }

        public String icdGuestPath() {
            return GpuCatalogLogic.guestPackIcdPath(packId);
        }

        public GpuCatalogLogic.InstalledDriverState toDriverState() {
            return new GpuCatalogLogic.InstalledDriverState(true, channel, version, assetSha256, isCustomLocal());
        }

        /** Human-readable display label for Catalog v2 UI rows and pickers. */
        public String displayName(GpuCatalogLogic.CatalogV2 catalog) {
            if (!channel.isEmpty()) {
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, channel);
                return !version.isEmpty() ? (chLbl + " \u00b7 " + version) : chLbl;
            }
            String famLbl = TurnipLogic.familyShortName(family);
            String verLbl = !version.isEmpty() ? version : packId;
            return !verLbl.isEmpty() ? (famLbl + " \u00b7 " + verLbl) : famLbl;
        }

        /** Compatibility projection for legacy UI callers awaiting Stage 3 migration. */
        public TurnipLogic.InstalledGuestInfo toLegacyGuestInfo(boolean fromGlobalDefault) {
            String slug = "";
            if (!channel.isEmpty()) {
                int slash = channel.indexOf('/');
                slug = (slash >= 0 && slash + 1 < channel.length()) ? channel.substring(slash + 1) : channel;
            } else if (isCustomLocal()) {
                slug = "local";
            }
            String tag = !version.isEmpty() ? version : packId;
            return new TurnipLogic.InstalledGuestInfo(
                family, slug, tag, true, isCustomLocal(), fromGlobalDefault);
        }
    }

    /* ======================== DIRECTORY & BIND MOUNT HELPERS ======================== */

    public static File guestGpuRootDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ROOT_DIR_NAME);
    }

    private static File packsDir(Context ctx) {
        return new File(guestGpuRootDir(ctx), PACKS_DIR_NAME);
    }

    private static File currentLink(Context ctx) {
        return new File(guestGpuRootDir(ctx), CURRENT_LINK_NAME);
    }

    /** Ensures {@code <filesDir>/gpu-guest} and {@code packs/} exist as non-symlink {@code 0755} dirs. */
    public static File ensureGuestGpuDirs(Context ctx) {
        if (ctx == null) return null;
        File root = guestGpuRootDir(ctx);
        File packs = new File(root, PACKS_DIR_NAME);
        synchronized (GUEST_GPU_LOCK) {
            if (!ensureNonSymlinkDir(root, 0755)) return null;
            if (!ensureNonSymlinkDir(packs, 0755)) return null;
        }
        return root;
    }

    /**
     * Ensures {@code <filesDir>/gpu-guest} and symlink-safe {@code <rootfs>/run/oronix/gpu} exist
     * and returns the read-only bind spec {@code <host>:/run/oronix/gpu:ro}, or {@code null} on error.
     */
    public static String guestGpuBindSpec(Context ctx, File rootfs) {
        if (ctx == null) return null;
        File hostDir = ensureGuestGpuDirs(ctx);
        if (hostDir == null || !hostDir.isDirectory() || PosixFs.isSymlink(hostDir)) return null;
        if (rootfs != null && rootfs.isDirectory()) {
            try {
                String canonRoot = rootfs.getCanonicalPath();
                String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
                File runDir = new File(rootfs, "run");
                File oronixDir = new File(runDir, "oronix");
                File gpuDir = new File(oronixDir, "gpu");
                if (!PosixFs.ensureSafeSubdir(runDir, rootPrefix, 0755)
                        || !PosixFs.ensureSafeSubdir(oronixDir, rootPrefix, 0755)
                        || !PosixFs.ensureSafeSubdir(gpuDir, rootPrefix, 0755)) {
                    Log.w(TAG, "Refusing unsafe guest mountpoint under " + rootfs.getPath() + "/run/oronix/gpu");
                    return null;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed preparing /run/oronix/gpu mountpoint", t);
                return null;
            }
        }
        return hostDir.getAbsolutePath() + ":" + GpuCatalogLogic.GUEST_GPU_MOUNT_POINT + ":ro";
    }

    private static boolean ensureNonSymlinkDir(File dir, int mode) {
        if (dir == null) return false;
        if (PosixFs.ensurePrivateDirNoFollow(dir, mode)) return true;
        if (PosixFs.isSymlink(dir)) {
            PosixFs.removeIfFileOrSymlink(dir);
            return PosixFs.ensurePrivateDirNoFollow(dir, mode);
        }
        return false;
    }

    /* ======================== OPTION A WSI SENTINEL CHECK ======================== */

    /**
     * Fast (< 1 ms) check verifying all 5 WSI runtime shared libraries required by zero-Nix Guest
     * Vulkan ICDs exist under {@code /run/current-system/sw/share/nix-ld/lib/}.
     */
    public static WsiLibCheckResult checkInstanceWsiLibs(Instance inst) {
        if (inst == null || inst.rootfsPath == null || inst.rootfsPath.isEmpty()) {
            return new WsiLibCheckResult(false, GpuCatalogLogic.REQUIRED_WSI_SENTINEL_LIBS);
        }
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) {
            return new WsiLibCheckResult(false, GpuCatalogLogic.REQUIRED_WSI_SENTINEL_LIBS);
        }
        List<String> missing = new ArrayList<>();
        for (String lib : GpuCatalogLogic.REQUIRED_WSI_SENTINEL_LIBS) {
            File resolved = GuestPathResolver.resolveGuestPath(
                rootfs, "/run/current-system/sw/share/nix-ld/lib/" + lib);
            if (resolved == null || !resolved.isFile()) {
                missing.add(lib);
            }
        }
        return new WsiLibCheckResult(missing.isEmpty(), missing);
    }

    /** Context-aware variant ensuring {@link GuestPathResolver}'s shared {@code /nix} path is initialized. */
    public static WsiLibCheckResult checkInstanceWsiLibs(Context ctx, Instance inst) {
        if (ctx != null) SharedNixStore.sharedNixDir(ctx);
        return checkInstanceWsiLibs(inst);
    }

    /* ======================== PACK INSTALLATION (SPEC V1 & LOCAL) ======================== */

    /**
     * Installs an Oronix Driver Spec v1 Guest or Unified ZIP into an immutable directory under
     * {@code <filesDir>/gpu-guest/packs/<packId>/}, verifying ZIP containment, {@code oronix-driver.json},
     * Guest {@code .so} SHA-256, and strict {@link Elf64InspectLogic#validateStrictGuest} rules.
     */
    public static InstalledPack installFromSpecV1Zip(Context ctx,
                                                     File zipFile,
                                                     GpuCatalogLogic.ReleaseEntry releaseOrNull,
                                                     boolean setAsGlobalCurrent,
                                                     String pinInstanceIdOrNull) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        requireArm64();
        if (zipFile == null || !zipFile.isFile() || PosixFs.isSymlink(zipFile)) {
            throw new IOException(I18n.t(S.distro_err_open_file));
        }

        Context app = ctx.getApplicationContext();
        validateZipContainment(zipFile, GpuCatalogLogic.MAX_PACK_ENTRIES, GpuCatalogLogic.MAX_PACK_BYTES);

        File tempSo = new File(app.getCacheDir(),
            "gpu-guest-spec-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".so");
        try {
            final String manifestRaw;
            final GpuCatalogLogic.PackManifest manifest;
            final String origIcdJson;
            final String extractedSoSha;

            try (ZipFile zf = new ZipFile(zipFile)) {
                long[] remaining = { GpuCatalogLogic.MAX_PACK_BYTES };
                ZipEntry manEntry = zf.getEntry(SPEC_MANIFEST_NAME);
                if (manEntry == null || manEntry.isDirectory()) {
                    throw new IOException("Spec v1 pack missing " + SPEC_MANIFEST_NAME);
                }
                manifestRaw = new String(
                    readZipEntryBounded(zf, manEntry, MAX_MANIFEST_BYTES, remaining),
                    StandardCharsets.UTF_8);
                try {
                    manifest = GpuCatalogLogic.parsePackManifest(manifestRaw);
                } catch (IllegalArgumentException iae) {
                    throw new IOException("Invalid " + SPEC_MANIFEST_NAME + ": " + iae.getMessage(), iae);
                }
                if (GpuCatalogLogic.TARGET_HOST.equals(manifest.target)) {
                    throw new WrongAbiException(
                        Elf64InspectLogic.AbiKind.HOST_BIONIC,
                        "Selected pack targets Android Host only (target=host), not Linux Guest");
                }
                if ((!GpuCatalogLogic.TARGET_GUEST.equals(manifest.target)
                        && !GpuCatalogLogic.TARGET_UNIFIED.equals(manifest.target))
                        || manifest.guest == null) {
                    throw new IOException("Spec v1 pack missing guest section (target=" + manifest.target + ")");
                }

                ZipEntry soEntry = zf.getEntry(manifest.guest.libraryPath);
                if (soEntry == null || soEntry.isDirectory()) {
                    throw new IOException("Spec v1 pack missing guest library: " + manifest.guest.libraryPath);
                }
                extractedSoSha = extractZipEntryToFileWithSha256(zf, soEntry, tempSo, remaining);
                if (!constantTimeEqualsAscii(manifest.guest.sha256, extractedSoSha)) {
                    throw new IOException("Guest driver .so SHA-256 mismatch against " + SPEC_MANIFEST_NAME);
                }

                ZipEntry icdEntry = zf.getEntry(manifest.guest.icdJsonPath);
                if (icdEntry != null && !icdEntry.isDirectory()) {
                    origIcdJson = new String(
                        readZipEntryBounded(zf, icdEntry, MAX_ICD_JSON_BYTES, remaining),
                        StandardCharsets.UTF_8);
                } else {
                    origIcdJson = null;
                }
            } catch (ZipException ze) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid), ze);
            }

            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(tempSo);
            if (report.validElf64 && report.abiKind == Elf64InspectLogic.AbiKind.HOST_BIONIC) {
                throw new WrongAbiException(
                    Elf64InspectLogic.AbiKind.HOST_BIONIC, report,
                    "Selected driver is an Android Bionic Host binary (libc.so), not a Linux glibc Guest driver");
            }
            Elf64InspectLogic.ValidationResult vr = Elf64InspectLogic.validateStrictGuest(report);
            if (!vr.ok) {
                throw new IOException("Guest driver failed strict ELF64 validation: " + vr.summary());
            }

            String libFileName = MirrorLogic.baseName(manifest.guest.libraryPath);
            if (!GpuCatalogLogic.isValidVulkanLibFileName(libFileName)) {
                throw new IOException("Invalid guest library name: " + libFileName);
            }
            if (!GpuCatalogLogic.isValidPackId(manifest.id)) {
                throw new IOException("Invalid Spec v1 pack id: " + manifest.id);
            }

            String version = (releaseOrNull != null && !releaseOrNull.tag.isEmpty())
                ? releaseOrNull.tag : manifest.version;
            String assetSha = "";
            if (releaseOrNull != null) {
                GpuCatalogLogic.ReleaseAsset ra = releaseOrNull.assetForTarget(GpuCatalogLogic.TARGET_GUEST);
                if (ra != null && GpuCatalogLogic.isValidSha256Hex(ra.sha256)) {
                    assetSha = ra.sha256;
                }
            }
            String source = releaseOrNull != null ? SOURCE_CATALOG : SOURCE_LOCAL;
            Map<String, String> guestEnv = resolveCatalogGuestEnvForPack(app, manifest.family, manifest.channel);

            InstalledPack committed = commitPackAtomically(
                app, manifest.id, tempSo, libFileName, origIcdJson, manifestRaw,
                manifest.family, manifest.channel, version, extractedSoSha, assetSha,
                manifest.vulkanApiVersion, source, guestEnv, setAsGlobalCurrent);

            applyPostInstallSync(app, committed.packId, setAsGlobalCurrent, pinInstanceIdOrNull);
            logGuestPackInstalled(committed, setAsGlobalCurrent, pinInstanceIdOrNull);
            return committed;
        } finally {
            tempSo.delete();
        }
    }

    /**
     * Installs a locally-selected Guest Vulkan {@code .so} or {@code .zip} (Spec v1 pack or raw
     * upstream glibc archive) directly into {@code <filesDir>/gpu-guest/packs/} with ZERO Nix build
     * and ZERO {@link SharedNixStore#NIX_LOCK} acquisition.
     *
     * <p>If the binary needs {@code DT_RUNPATH} or {@code libSPIRV-Tools.so} normalization, invokes
     * {@code patchelf --page-size 65536} inside an available instance on a private temp file and
     * re-validates via {@link Elf64InspectLogic#validateStrictGuest} before committing atomically.
     */
    public static InstalledPack installLocalGuestDriver(Context ctx,
                                                        File inputFile,
                                                        String displayName,
                                                        Instance patchelfHelperInstOrNull,
                                                        boolean setAsGlobalCurrent,
                                                        String pinInstanceIdOrNull) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        requireArm64();
        if (inputFile == null || !inputFile.isFile() || PosixFs.isSymlink(inputFile)) {
            throw new IOException(I18n.t(S.distro_err_open_file));
        }
        long inLen = inputFile.length();
        if (inLen <= 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
        if (inLen > GpuCatalogLogic.MAX_PACK_BYTES) throw new IOException(I18n.t(S.distro_err_turnip_too_large));

        Context app = ctx.getApplicationContext();
        File tempSo = new File(app.getCacheDir(),
            "gpu-guest-local-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".so");
        String origIcdJson = null;
        String origSoName = "";

        try {
            if (TurnipRepo.isZipFile(inputFile)) {
                /* Detect Spec v1 ZIP first (has oronix-driver.json at archive root). */
                boolean hasSpecManifest = zipHasSpecV1Manifest(inputFile);
                if (hasSpecManifest) {
                    return installFromSpecV1Zip(app, inputFile, null, setAsGlobalCurrent, pinInstanceIdOrNull);
                }

                /* Raw upstream glibc ZIP: enforce strict containment (zero symlinks / traversal / zip bomb). */
                List<String> entries = validateZipContainment(
                    inputFile, MAX_LOCAL_ZIP_ENTRIES, GpuCatalogLogic.MAX_PACK_BYTES);
                try (ZipFile zf = new ZipFile(inputFile)) {
                    long[] remaining = { GpuCatalogLogic.MAX_PACK_BYTES };
                    String chosenSo = TurnipLogic.chooseTurnipZipEntry(entries, "");
                    ZipEntry soEntry = chosenSo != null ? zf.getEntry(chosenSo) : null;
                    if (soEntry == null || soEntry.isDirectory()) {
                        throw new IOException(I18n.t(S.distro_err_zip_no_so));
                    }
                    origSoName = MirrorLogic.baseName(chosenSo);
                    extractZipEntryToFileWithSha256(zf, soEntry, tempSo, remaining);
                    origIcdJson = tryReadIcdJsonFromRawZip(zf, entries, remaining);
                } catch (ZipException ze) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid), ze);
                }
            } else {
                origSoName = MirrorLogic.baseName(displayName != null && !displayName.trim().isEmpty()
                    ? displayName.trim() : inputFile.getName());
                copyFileBounded(inputFile, tempSo, GpuCatalogLogic.MAX_PACK_BYTES);
            }

            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(tempSo);
            if (report.validElf64 && report.abiKind == Elf64InspectLogic.AbiKind.HOST_BIONIC) {
                throw new WrongAbiException(
                    Elf64InspectLogic.AbiKind.HOST_BIONIC, report,
                    "Selected file is an Android Bionic Host Vulkan driver (libc.so), not a Linux glibc Guest driver");
            }
            Elf64InspectLogic.ValidationResult pre = Elf64InspectLogic.validateLocalGuestBeforePatchelf(report);
            if (!pre.ok) {
                throw new IOException("Invalid Linux Guest Vulkan driver: " + pre.summary());
            }

            if (pre.needsPatchelf) {
                runPatchelfOnTempSo(app, tempSo, patchelfHelperInstOrNull, pre.needsSpirvToolsReplace);
                report = Elf64InspectLogic.inspect(tempSo);
            }

            Elf64InspectLogic.ValidationResult post = Elf64InspectLogic.validateStrictGuest(report);
            if (!post.ok) {
                throw new IOException("Guest driver failed strict ELF64 validation: " + post.summary());
            }

            String family = inferGuestFamily(report.soname, origSoName, displayName);
            String libFileName = resolveCanonicalGuestLibName(origSoName, report.soname, family);
            String soSha = PosixFs.fileSha256(tempSo);
            if (!GpuCatalogLogic.isValidSha256Hex(soSha)) {
                throw new IOException(I18n.t(S.turnip_err_sha256));
            }
            String packId = "local-" + soSha.substring(0, 12);
            String version = sanitizeLocalVersionLabel(displayName, soSha);
            String apiVer = extractIcdApiVersionOrDefault(origIcdJson, "1.4.370");
            Map<String, String> guestEnv = resolveCatalogGuestEnvForPack(app, family, "");

            InstalledPack committed = commitPackAtomically(
                app, packId, tempSo, libFileName, origIcdJson, null,
                family, "", version, soSha, "", apiVer, SOURCE_LOCAL, guestEnv, setAsGlobalCurrent);

            applyPostInstallSync(app, committed.packId, setAsGlobalCurrent, pinInstanceIdOrNull);
            logGuestPackInstalled(committed, setAsGlobalCurrent, pinInstanceIdOrNull);
            return committed;
        } finally {
            tempSo.delete();
        }
    }

    private static void applyPostInstallSync(Context app,
                                             String packId,
                                             boolean setAsGlobalCurrent,
                                             String pinInstanceIdOrNull) {
        if (pinInstanceIdOrNull != null && !pinInstanceIdOrNull.trim().isEmpty()) {
            Instance inst = InstanceStore.find(app, pinInstanceIdOrNull.trim());
            if (inst != null) {
                inst.guestGpuMode = GuestConfigLogic.GUEST_GPU_MODE_PINNED;
                inst.guestGpuPackId = packId;
                InstanceStore.save(app, inst);
                if (!setAsGlobalCurrent) {
                    GuestFsSync.syncRuntimeConfig(app, inst);
                }
            }
        }
        if (setAsGlobalCurrent) {
            GuestFsSync.syncAllInstalled(app);
        }
    }

    private static void logGuestPackInstalled(InstalledPack pack,
                                              boolean setAsGlobalCurrent,
                                              String pinInstanceIdOrNull) {
        if (pack == null) return;
        String targetInst = pinInstanceIdOrNull != null ? pinInstanceIdOrNull.trim() : "";
        StringBuilder sb = new StringBuilder("Installed Guest GPU pack: ");
        sb.append(pack.packId).append(" (family=").append(pack.family);
        if (!pack.channel.isEmpty()) sb.append(", channel=").append(pack.channel);
        sb.append(", source=").append(pack.source);
        if (setAsGlobalCurrent) sb.append(", global");
        if (!targetInst.isEmpty()) sb.append(", pinned");
        sb.append(')');
        AppLogStore.append(targetInst, AppLogStore.CAT_EVENT, "gpu", sb.toString());
    }

    private static InstalledPack commitPackAtomically(Context app,
                                                      String requestedPackId,
                                                      File verifiedSoFile,
                                                      String libFileName,
                                                      String origIcdJson,
                                                      String specManifestJsonOrNull,
                                                      String family,
                                                      String channel,
                                                      String version,
                                                      String soSha,
                                                      String assetSha,
                                                      String vulkanApiVersion,
                                                      String source,
                                                      Map<String, String> guestEnv,
                                                      boolean setAsGlobalCurrent) throws IOException {
        File root = ensureGuestGpuDirs(app);
        if (root == null) throw new IOException(I18n.t(S.distro_err_create_dir, guestGpuRootDir(app).getPath()));
        File packs = new File(root, PACKS_DIR_NAME);
        long installedAtMs = System.currentTimeMillis();
        Map<String, String> cleanEnv = GpuCatalogLogic.filterSafeGpuEnv(guestEnv);

        synchronized (GUEST_GPU_LOCK) {
            String packId = requestedPackId;
            File targetDir = new File(packs, packId);

            if (PosixFs.existsLstat(targetDir)) {
                InstalledPack existing = readPackLocked(packs, packId);
                if (existing != null && soSha.equals(existing.sha256)
                        && libFileName.equals(existing.libName)) {
                    /* Existing immutable pack has identical verified .so: reuse without touching files (zero SIGBUS). */
                    if (setAsGlobalCurrent) {
                        flipCurrentSymlinkLocked(root, packId);
                    }
                    return existing;
                }
                /* Different content or corrupt pack under same ID: allocate collision-free immutable packId. */
                packId = deriveCollisionFreePackId(packs, requestedPackId, soSha);
                targetDir = new File(packs, packId);
                InstalledPack existingAlt = readPackLocked(packs, packId);
                if (existingAlt != null && soSha.equals(existingAlt.sha256)
                        && libFileName.equals(existingAlt.libName)) {
                    if (setAsGlobalCurrent) {
                        flipCurrentSymlinkLocked(root, packId);
                    }
                    return existingAlt;
                }
            }

            String materializedIcd;
            try {
                materializedIcd = GpuCatalogLogic.materializeGuestIcdJson(origIcdJson, packId, libFileName);
            } catch (IllegalArgumentException iae) {
                throw new IOException("Failed to materialize guest icd.json: " + iae.getMessage(), iae);
            }

            InstalledPack pack = new InstalledPack(
                packId, family, channel, version, soSha, assetSha,
                libFileName, vulkanApiVersion, source, installedAtMs, cleanEnv);
            String metaJson = serializePackMeta(pack);

            File stageDir = new File(packs,
                ".stage-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet());
            boolean committed = false;
            try {
                if (!stageDir.mkdirs()) {
                    throw new IOException(I18n.t(S.distro_err_create_dir, stageDir.getPath()));
                }
                File stageLibDir = new File(stageDir, LIB_DIR_NAME);
                if (!stageLibDir.mkdirs()) {
                    throw new IOException(I18n.t(S.distro_err_create_dir, stageLibDir.getPath()));
                }

                File dstSo = new File(stageLibDir, libFileName);
                copyFileSynced(verifiedSoFile, dstSo);
                chmodSafe(dstSo, 0444);

                File dstIcd = new File(stageDir, ICD_JSON_NAME);
                writeUtf8Synced(dstIcd, materializedIcd);
                chmodSafe(dstIcd, 0444);

                if (specManifestJsonOrNull != null && !specManifestJsonOrNull.isEmpty()) {
                    File dstManifest = new File(stageDir, SPEC_MANIFEST_NAME);
                    writeUtf8Synced(dstManifest, specManifestJsonOrNull);
                    chmodSafe(dstManifest, 0444);
                }

                File dstMeta = new File(stageDir, PACK_META_NAME);
                writeUtf8Synced(dstMeta, metaJson);
                chmodSafe(dstMeta, 0444);

                chmodSafe(stageLibDir, 0555);
                chmodSafe(stageDir, 0555);

                try {
                    Os.rename(stageDir.getPath(), targetDir.getPath());
                } catch (ErrnoException e) {
                    throw new IOException("Atomic pack commit failed for " + packId + ": " + e.getMessage(), e);
                }
                committed = true;

                if (setAsGlobalCurrent) {
                    flipCurrentSymlinkLocked(root, packId);
                }
                return pack;
            } finally {
                if (!committed) PosixFs.deleteRecursive(stageDir);
            }
        }
    }

    private static void flipCurrentSymlinkLocked(File root, String packId) throws IOException {
        if (!GpuCatalogLogic.isValidPackId(packId)) {
            throw new IOException("Invalid packId: " + packId);
        }
        String relTarget = PACKS_DIR_NAME + "/" + packId;
        File link = new File(root, CURRENT_LINK_NAME);
        File tmpLink = new File(root,
            CURRENT_LINK_NAME + ".tmp." + Os.getpid() + "." + PosixFs.TMP_SEQ.incrementAndGet());
        boolean created = false;
        try {
            Os.symlink(relTarget, tmpLink.getPath());
            created = true;
            Os.rename(tmpLink.getPath(), link.getPath());
        } catch (ErrnoException e) {
            if (created) PosixFs.removeIfFileOrSymlink(tmpLink);
            throw new IOException("Failed to flip current guest GPU symlink: " + e.getMessage(), e);
        }
    }

    private static String deriveCollisionFreePackId(File packs, String baseId, String soSha) throws IOException {
        String shortSha = soSha.substring(0, 8);
        String suffix = "-" + shortSha;
        int maxBase = 96 - suffix.length();
        String trimmedBase = baseId.length() > maxBase ? baseId.substring(0, maxBase) : baseId;
        while (trimmedBase.endsWith(".") || trimmedBase.endsWith("-")) {
            trimmedBase = trimmedBase.substring(0, trimmedBase.length() - 1);
        }
        String candidate = trimmedBase + suffix;
        if (GpuCatalogLogic.isValidPackId(candidate) && !PosixFs.existsLstat(new File(packs, candidate))) {
            return candidate;
        }
        String baseFallback = "pack-" + soSha.substring(0, 12);
        if (!PosixFs.existsLstat(new File(packs, baseFallback))) {
            return baseFallback;
        }
        for (int i = 2; i <= 64; i++) {
            String numbered = baseFallback + "-" + i;
            if (GpuCatalogLogic.isValidPackId(numbered) && !PosixFs.existsLstat(new File(packs, numbered))) {
                return numbered;
            }
        }
        throw new IOException("Unable to allocate unique immutable packId for " + baseId);
    }

    /* ======================== QUERY, SWITCH & GC APIS ======================== */

    /** Lists all valid installed packs under {@code <filesDir>/gpu-guest/packs/}, newest first. */
    public static List<InstalledPack> listInstalledPacks(Context ctx) {
        if (ctx == null) return Collections.emptyList();
        File packs = packsDir(ctx);
        synchronized (GUEST_GPU_LOCK) {
            if (!packs.isDirectory() || PosixFs.isSymlink(packs)) return Collections.emptyList();
            File[] children = packs.listFiles();
            if (children == null || children.length == 0) return Collections.emptyList();
            List<InstalledPack> out = new ArrayList<>();
            for (File dir : children) {
                if (dir == null) continue;
                String name = dir.getName();
                if (name.startsWith(".") || !GpuCatalogLogic.isValidPackId(name)) continue;
                InstalledPack p = readPackLocked(packs, name);
                if (p != null) out.add(p);
            }
            out.sort(Comparator
                .comparingLong((InstalledPack p) -> p.installedAtMs).reversed()
                .thenComparing(p -> p.packId));
            return Collections.unmodifiableList(out);
        }
    }

    /** Reads a single valid immutable pack by {@code packId}, or {@code null} if missing/corrupt. */
    public static InstalledPack readPack(Context ctx, String packId) {
        if (ctx == null || !GpuCatalogLogic.isValidPackId(packId)) return null;
        File packs = packsDir(ctx);
        synchronized (GUEST_GPU_LOCK) {
            return readPackLocked(packs, packId);
        }
    }

    /** Reads the global {@code current} Guest pack pointed to by {@code gpu-guest/current}, or {@code null}. */
    public static InstalledPack readCurrentPack(Context ctx) {
        if (ctx == null) return null;
        File root = guestGpuRootDir(ctx);
        File packs = new File(root, PACKS_DIR_NAME);
        synchronized (GUEST_GPU_LOCK) {
            String packId = readCurrentPackIdLocked(root);
            if (packId.isEmpty()) return null;
            return readPackLocked(packs, packId);
        }
    }

    /**
     * Resolves the active {@code /run/oronix/gpu} pack configured for {@code inst} (ignoring legacy
     * Nix fallbacks and custom {@code vkIcd} overrides). Does not check WSI sentinel libs; callers
     * needing runtime readiness should also check {@link #checkInstanceWsiLibs(Context, Instance)}.
     */
    public static InstalledPack resolveInstancePack(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return null;
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return null;
        String mode = inst.effectiveGuestGpuMode(ctx);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return null;
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            String pid = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
            return GpuCatalogLogic.isValidPackId(pid) ? readPack(ctx, pid) : null;
        }
        return readCurrentPack(ctx);
    }

    /** Atomically switches the global {@code current} symlink to an already-installed {@code packId} and resyncs instances. */
    public static void setGlobalCurrentPack(Context ctx, String packId) throws IOException {
        if (ctx == null || !GpuCatalogLogic.isValidPackId(packId)) {
            throw new IOException("Invalid packId: " + packId);
        }
        Context app = ctx.getApplicationContext();
        File root = ensureGuestGpuDirs(app);
        if (root == null) throw new IOException(I18n.t(S.distro_err_create_dir, guestGpuRootDir(app).getPath()));
        File packs = new File(root, PACKS_DIR_NAME);
        synchronized (GUEST_GPU_LOCK) {
            if (readPackLocked(packs, packId) == null) {
                throw new IOException("Guest GPU pack not installed: " + packId);
            }
            flipCurrentSymlinkLocked(root, packId);
        }
        GuestFsSync.syncAllInstalled(app);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", "Switched global Guest GPU pack: " + packId);
    }

    /** Clears the global {@code current} Guest pack symlink and resyncs all installed instances. */
    public static void clearGlobalCurrentPack(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        File link = currentLink(app);
        boolean hadLink;
        synchronized (GUEST_GPU_LOCK) {
            hadLink = PosixFs.existsLstat(link);
            PosixFs.removeIfFileOrSymlink(link);
        }
        GuestFsSync.syncAllInstalled(app);
        if (hadLink) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", "Cleared global Guest GPU pack");
        }
    }

    /**
     * Deletes {@code packId} if and only if it is neither the global {@code current} target nor
     * pinned by any instance in {@code instances}. Returns {@code true} if removed.
     */
    public static boolean removePackIfUnused(Context ctx, String packId, List<Instance> instances) {
        if (ctx == null || !GpuCatalogLogic.isValidPackId(packId)) return false;
        File root = guestGpuRootDir(ctx);
        File packs = new File(root, PACKS_DIR_NAME);
        boolean removed;
        synchronized (GUEST_GPU_LOCK) {
            if (packId.equals(readCurrentPackIdLocked(root))) return false;
            if (instances != null) {
                for (Instance inst : instances) {
                    if (inst != null && inst.guestGpuPackId != null
                            && packId.equals(inst.guestGpuPackId.trim())) {
                        return false;
                    }
                }
            }
            File dir = new File(packs, packId);
            if (!PosixFs.existsLstat(dir)) return false;
            PosixFs.deleteRecursive(dir);
            removed = !PosixFs.existsLstat(dir);
        }
        if (removed) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", "Removed Guest GPU pack: " + packId);
        }
        return removed;
    }

    /**
     * Removes all installed packs under {@code <filesDir>/gpu-guest/packs/} that are neither
     * referenced by {@code current} nor pinned by any instance, plus stale abandoned staging dirs.
     * Returns the number of packs deleted.
     */
    public static int gcUnusedPacks(Context ctx, List<Instance> instances) {
        if (ctx == null) return 0;
        File root = guestGpuRootDir(ctx);
        File packs = new File(root, PACKS_DIR_NAME);
        int removed = 0;
        synchronized (GUEST_GPU_LOCK) {
            if (!packs.isDirectory() || PosixFs.isSymlink(packs)) return 0;
            Set<String> inUse = new HashSet<>();
            String curId = readCurrentPackIdLocked(root);
            if (!curId.isEmpty()) inUse.add(curId);
            if (instances != null) {
                for (Instance inst : instances) {
                    if (inst != null && inst.guestGpuPackId != null) {
                        String pid = inst.guestGpuPackId.trim();
                        if (GpuCatalogLogic.isValidPackId(pid)) inUse.add(pid);
                    }
                }
            }
            File[] children = packs.listFiles();
            if (children == null) return 0;
            long now = System.currentTimeMillis();
            for (File child : children) {
                if (child == null) continue;
                String name = child.getName();
                if (name.startsWith(".stage-")) {
                    if (now - child.lastModified() > STALE_STAGE_AGE_MS) {
                        PosixFs.deleteRecursive(child);
                    }
                    continue;
                }
                if (!inUse.contains(name)) {
                    PosixFs.deleteRecursive(child);
                    if (!PosixFs.existsLstat(child)) removed++;
                }
            }
        }
        if (removed > 0) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu",
                "Cleaned up " + removed + " unused Guest GPU pack(s)");
        }
        return removed;
    }

    private static String readCurrentPackIdLocked(File root) {
        File link = new File(root, CURRENT_LINK_NAME);
        String target = PosixFs.readlinkOrNull(link);
        if (target == null) return "";
        String prefix = PACKS_DIR_NAME + "/";
        if (!target.startsWith(prefix)) return "";
        String id = target.substring(prefix.length());
        return GpuCatalogLogic.isValidPackId(id) ? id : "";
    }

    private static InstalledPack readPackLocked(File packsDir, String packId) {
        if (!GpuCatalogLogic.isValidPackId(packId)) return null;
        File dir = new File(packsDir, packId);
        if (!dir.isDirectory() || PosixFs.isSymlink(dir)) return null;
        File metaFile = new File(dir, PACK_META_NAME);
        File icdFile = new File(dir, ICD_JSON_NAME);
        if (!metaFile.isFile() || PosixFs.isSymlink(metaFile) || metaFile.length() <= 0L
                || metaFile.length() > MAX_PACK_META_BYTES) {
            return null;
        }
        if (!icdFile.isFile() || PosixFs.isSymlink(icdFile) || icdFile.length() <= 0L) {
            return null;
        }
        try {
            String raw = new String(Files.readAllBytes(metaFile.toPath()), StandardCharsets.UTF_8);
            JSONObject o = new JSONObject(raw);
            String metaPackId = o.optString("packId", "").trim();
            if (!packId.equals(metaPackId)) return null;
            String libName = o.optString("libName", "").trim();
            if (!GpuCatalogLogic.isValidVulkanLibFileName(libName)) return null;
            File libDir = new File(dir, LIB_DIR_NAME);
            if (!libDir.isDirectory() || PosixFs.isSymlink(libDir)) return null;
            File soFile = new File(libDir, libName);
            if (!soFile.isFile() || PosixFs.isSymlink(soFile) || soFile.length() < 64L) return null;

            Map<String, String> env = new LinkedHashMap<>();
            JSONObject envObj = o.optJSONObject("guestEnv");
            if (envObj != null) {
                Iterator<String> keys = envObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    String v = envObj.optString(k, "");
                    if (!v.isEmpty()) env.put(k, v);
                }
            }
            return new InstalledPack(
                packId,
                o.optString("family", TurnipLogic.FAMILY_TURNIP),
                o.optString("channel", ""),
                o.optString("version", ""),
                o.optString("sha256", ""),
                o.optString("assetSha256", ""),
                libName,
                o.optString("vulkanApiVersion", ""),
                o.optString("source", SOURCE_LOCAL),
                o.optLong("installedAtMs", 0L),
                env);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String serializePackMeta(InstalledPack pack) throws IOException {
        try {
            JSONObject o = new JSONObject();
            o.put("packId", pack.packId);
            o.put("family", pack.family);
            o.put("channel", pack.channel);
            o.put("version", pack.version);
            o.put("sha256", pack.sha256);
            if (!pack.assetSha256.isEmpty()) o.put("assetSha256", pack.assetSha256);
            o.put("libName", pack.libName);
            o.put("vulkanApiVersion", pack.vulkanApiVersion);
            o.put("source", pack.source);
            o.put("installedAtMs", pack.installedAtMs);
            JSONObject envObj = new JSONObject();
            for (Map.Entry<String, String> e : pack.guestEnv.entrySet()) {
                envObj.put(e.getKey(), e.getValue());
            }
            o.put("guestEnv", envObj);
            return o.toString(2) + "\n";
        } catch (Throwable t) {
            throw new IOException("Failed serializing pack-meta.json", t);
        }
    }

    /* ======================== ZERO-NIX PATCHELF HELPER ======================== */

    private static void runPatchelfOnTempSo(Context app,
                                            File tempSo,
                                            Instance preferredInst,
                                            boolean replaceSpirvTools) throws IOException {
        Instance helper = findPatchelfHelperInstance(app, preferredInst);
        if (helper == null) {
            throw new IOException(
                "Local Guest driver requires patchelf normalization, but no Linux instance with patchelf is installed");
        }
        File rootfs = helper.rootfsDir();
        String canonRoot = rootfs.getCanonicalPath();
        String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
        File guestTmp = new File(rootfs, "tmp");
        String mountName = ".oronix-patchelf-" + Os.getpid() + "-" + PosixFs.TMP_SEQ.incrementAndGet();
        File guestMount = new File(guestTmp, mountName);
        String guestMountPath = "/tmp/" + mountName;
        if (!PosixFs.ensureSafeSubdir(guestTmp, rootPrefix, 01777)
                || !PosixFs.ensureSafeSubdir(guestMount, rootPrefix, 0700)) {
            throw new IOException("Unable to prepare safe " + guestMountPath + " mountpoint");
        }

        File workDir = new File(app.getCacheDir(),
            "gpu-patchelf-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet());
        if (!PosixFs.ensurePrivateDirNoFollow(workDir, 0700)) {
            guestMount.delete();
            throw new IOException("Unable to create patchelf staging directory");
        }
        try {
            File stagedSo = new File(workDir, "driver.so");
            copyFileSynced(tempSo, stagedSo);
            chmodSafe(stagedSo, 0644);

            StringBuilder cmd = new StringBuilder();
            cmd.append("set -e\n");
            cmd.append("PATCHELF=\"\"\n");
            cmd.append("for p in ")
                .append(InstanceProvisioner.RUNTIME_STATE).append("/bin/patchelf ")
                .append("/root/.nix-profile/bin/patchelf ")
                .append("/nix/var/nix/profiles/default/bin/patchelf ")
                .append("/usr/bin/patchelf; do\n");
            cmd.append("  if [ -x \"$p\" ]; then PATCHELF=\"$p\"; break; fi\n");
            cmd.append("done\n");
            cmd.append("[ -n \"$PATCHELF\" ] || PATCHELF=\"$(command -v patchelf 2>/dev/null || true)\"\n");
            cmd.append("[ -n \"$PATCHELF\" ] || { echo 'patchelf binary not found in guest instance' >&2; exit 127; }\n");
            cmd.append("\"$PATCHELF\" --page-size 65536 --set-rpath ")
                .append(GuestConfigLogic.shQuote(Elf64InspectLogic.CANONICAL_GUEST_RUNPATH));
            if (replaceSpirvTools) {
                cmd.append(" --replace-needed ")
                    .append(Elf64InspectLogic.RAW_SPIRV_TOOLS_NEEDED).append(' ')
                    .append(Elf64InspectLogic.SHARED_SPIRV_TOOLS_NEEDED);
            }
            cmd.append(' ').append(GuestConfigLogic.shQuote(guestMountPath + "/driver.so")).append('\n');

            String[] extraBinds = { workDir.getAbsolutePath() + ":" + guestMountPath };
            GuestCommandRunner.runGuestCmdChecked(app, rootfs, "", cmd.toString(), extraBinds, null, null);

            if (!stagedSo.isFile() || PosixFs.isSymlink(stagedSo)
                    || stagedSo.length() < 64L || stagedSo.length() > GpuCatalogLogic.MAX_PACK_BYTES) {
                throw new IOException("patchelf produced invalid output binary");
            }
            copyFileSynced(stagedSo, tempSo);
        } finally {
            PosixFs.deleteRecursive(workDir);
            guestMount.delete();
        }
    }

    private static Instance findPatchelfHelperInstance(Context app, Instance preferred) {
        SharedNixStore.sharedNixDir(app);
        if (preferred != null && instanceHasPatchelf(preferred)) return preferred;
        for (Instance inst : InstanceStore.list(app)) {
            if (inst != null && instanceHasPatchelf(inst)) return inst;
        }
        return null;
    }

    private static boolean instanceHasPatchelf(Instance inst) {
        if (inst == null || inst.rootfsPath == null || inst.rootfsPath.isEmpty()) return false;
        File rf = inst.rootfsDir();
        if (!rf.isDirectory()) return false;
        String[] candidates = {
            InstanceProvisioner.RUNTIME_STATE + "/bin/patchelf",
            "/root/.nix-profile/bin/patchelf",
            "/nix/var/nix/profiles/default/bin/patchelf",
            "/usr/bin/patchelf"
        };
        for (String c : candidates) {
            File f = GuestPathResolver.resolveGuestPath(rf, c);
            if (f != null && f.isFile()) return true;
        }
        return false;
    }

    /* ======================== STRICT ZIP CONTAINMENT & SYMLINK CHECK ======================== */

    /**
     * Parses a ZIP archive's Central Directory directly to enforce strict containment BEFORE any
     * entry is extracted:
     * <ul>
     *   <li>entry count {@code <= maxEntries}</li>
     *   <li>declared total uncompressed size {@code <= maxTotalUncompressed}</li>
     *   <li>zero UNIX symlinks or special device files ({@code (externalAttr >>> 16) & 0170000})</li>
     *   <li>zero {@code ..}, leading {@code /}, backslash, NUL, or duplicate normalized paths</li>
     * </ul>
     * Shared with {@link TurnipStore} for Spec v1 and local Host ZIP imports.
     */
    static List<String> validateZipContainment(File zipFile,
                                               int maxEntries,
                                               long maxTotalUncompressed) throws IOException {
        if (zipFile == null || !zipFile.isFile() || PosixFs.isSymlink(zipFile)) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid));
        }
        long fileSize = zipFile.length();
        if (fileSize < 22L || fileSize > maxTotalUncompressed) {
            throw new IOException(fileSize > maxTotalUncompressed
                ? I18n.t(S.distro_err_zip_too_large) : I18n.t(S.distro_err_zip_invalid));
        }

        try (RandomAccessFile raf = new RandomAccessFile(zipFile, "r")) {
            int tailLen = (int) Math.min(fileSize, 65557L);
            long tailStart = fileSize - tailLen;
            byte[] tail = new byte[tailLen];
            raf.seek(tailStart);
            raf.readFully(tail);

            int eocdOff = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b
                        && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    int commentLen = u16(tail, i + 20);
                    if (i + 22 + commentLen == tailLen) {
                        eocdOff = i;
                        break;
                    }
                }
            }
            if (eocdOff < 0) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid));
            }

            long eocdFilePos = tailStart + eocdOff;
            int diskNum = u16(tail, eocdOff + 4);
            int cdDisk = u16(tail, eocdOff + 6);
            int diskEntries = u16(tail, eocdOff + 8);
            int totalEntries = u16(tail, eocdOff + 10);
            long cdSize = u32(tail, eocdOff + 12);
            long cdOffset = u32(tail, eocdOff + 16);
            if (diskNum != 0 || cdDisk != 0 || diskEntries != totalEntries) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid));
            }
            if (totalEntries == 0xffff || cdSize == 0xffffffffL || cdOffset == 0xffffffffL) {
                throw new IOException("ZIP64 archives are not permitted for GPU driver packs");
            }
            if (totalEntries <= 0 || totalEntries > maxEntries) {
                throw new IOException("ZIP archive entry count (" + totalEntries
                    + ") exceeds limit (" + maxEntries + ")");
            }
            if (cdSize <= 0L || cdSize > MAX_CD_BYTES || cdOffset < 0L || cdOffset + cdSize > eocdFilePos) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid));
            }

            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOffset);
            raf.readFully(cd);

            List<String> names = new ArrayList<>(totalEntries);
            Set<String> seen = new HashSet<>(totalEntries * 2);
            long declaredTotal = 0L;
            int pos = 0;
            for (int i = 0; i < totalEntries; i++) {
                if (pos + 46 > cd.length) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                if (cd[pos] != 0x50 || cd[pos + 1] != 0x4b
                        || cd[pos + 2] != 0x01 || cd[pos + 3] != 0x02) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                long compSize = u32(cd, pos + 20);
                long uncompSize = u32(cd, pos + 24);
                int nameLen = u16(cd, pos + 28);
                int extraLen = u16(cd, pos + 30);
                int commentLen = u16(cd, pos + 32);
                long extAttr = u32(cd, pos + 38);
                long localOff = u32(cd, pos + 42);
                if (compSize == 0xffffffffL || uncompSize == 0xffffffffL || localOff == 0xffffffffL) {
                    throw new IOException("ZIP64 archives are not permitted for GPU driver packs");
                }

                if (pos + 46 + nameLen + extraLen + commentLen > cd.length) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                String name = new String(cd, pos + 46, nameLen, StandardCharsets.UTF_8);
                validateSafeZipEntryPath(name);

                /* Reject UNIX symlinks (S_IFLNK = 0120000) and special device/FIFO/socket entries. */
                int unixMode = (int) ((extAttr >>> 16) & 0xffffL);
                int fileType = unixMode & 0170000;
                if (fileType == 0120000) {
                    throw new IOException("ZIP archive contains forbidden symlink entry: " + name);
                }
                if (fileType != 0 && fileType != 0100000 && fileType != 0040000) {
                    throw new IOException("ZIP archive contains forbidden special file entry: " + name);
                }

                String dedupKey = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                if (!seen.add(dedupKey)) {
                    throw new IOException("ZIP archive contains duplicate entry: " + name);
                }
                if (uncompSize > maxTotalUncompressed - declaredTotal) {
                    throw new IOException(I18n.t(S.distro_err_zip_too_large));
                }
                declaredTotal += uncompSize;
                names.add(name);
                pos += 46 + nameLen + extraLen + commentLen;
            }
            if (pos != cd.length) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid));
            }
            return names;
        }
    }

    private static void validateSafeZipEntryPath(String name) throws IOException {
        if (name == null || name.isEmpty() || name.length() > 512) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid));
        }
        if (name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("Unsafe ZIP entry path: " + name);
        }
        String trimmed = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        if (trimmed.isEmpty()) throw new IOException("Unsafe ZIP entry path: " + name);
        for (String seg : trimmed.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IOException("Unsafe ZIP entry path: " + name);
            }
        }
    }

    static boolean zipHasSpecV1Manifest(File zipFile) {
        if (zipFile == null || !zipFile.isFile() || PosixFs.isSymlink(zipFile)
                || zipFile.length() > GpuCatalogLogic.MAX_PACK_BYTES) {
            return false;
        }
        try (ZipFile zf = new ZipFile(zipFile)) {
            ZipEntry e = zf.getEntry(SPEC_MANIFEST_NAME);
            return e != null && !e.isDirectory();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static byte[] readZipEntryBounded(ZipFile zf, ZipEntry entry, int entryCap, long[] totalRemaining)
            throws IOException {
        try (InputStream in = zf.getInputStream(entry)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(entryCap, 4096));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > entryCap || n > totalRemaining[0]) {
                    throw new IOException(I18n.t(S.distro_err_zip_too_large));
                }
                totalRemaining[0] -= n;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    static String extractZipEntryToFileWithSha256(ZipFile zf, ZipEntry entry, File dst, long[] totalRemaining)
            throws IOException {
        final MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream in = new BufferedInputStream(zf.getInputStream(entry), 65536);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 65536)) {
            byte[] buf = new byte[65536];
            long written = 0L;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (n > totalRemaining[0]) {
                    throw new IOException(I18n.t(S.distro_err_zip_too_large));
                }
                totalRemaining[0] -= n;
                written += n;
                md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            if (written == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
        }
        return hexLower(md.digest());
    }

    private static String tryReadIcdJsonFromRawZip(ZipFile zf, List<String> entries, long[] remaining) {
        for (String name : entries) {
            if (name == null || name.endsWith("/")) continue;
            String base = MirrorLogic.baseName(name).toLowerCase(Locale.US);
            if (!base.endsWith(".json") || "meta.json".equals(base) || SPEC_MANIFEST_NAME.equals(base)
                    || base.startsWith("lvp_") || base.startsWith("swrast")) {
                continue;
            }
            ZipEntry e = zf.getEntry(name);
            if (e == null || e.isDirectory()) continue;
            try {
                String text = new String(
                    readZipEntryBounded(zf, e, MAX_ICD_JSON_BYTES, remaining),
                    StandardCharsets.UTF_8);
                if (text.contains("\"ICD\"")) return text;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /* ======================== INTERNAL HELPERS ======================== */

    private static void requireArm64() throws IOException {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, InstanceProvisioner.deviceAbi()));
        }
    }

    private static Map<String, String> resolveCatalogGuestEnvForPack(Context app, String family, String channel) {
        GpuCatalogLogic.CatalogV2 cat = TurnipRepo.readCachedCatalogV2(app);
        if (cat != null) {
            if (channel != null && !channel.isEmpty()) {
                Map<String, String> env = GpuCatalogLogic.resolveEffectiveGuestEnv(cat, channel, null);
                if (!env.isEmpty()) return env;
            }
            GpuCatalogLogic.GpuFamily fam = cat.family(family);
            if (fam != null && !fam.defaultGuestEnv.isEmpty()) {
                return fam.defaultGuestEnv;
            }
        }
        if (TurnipLogic.FAMILY_PANVK.equalsIgnoreCase(nn(family))) {
            return Collections.singletonMap("PANVK_KBASE_DRI3", "1");
        }
        return Collections.emptyMap();
    }

    private static String inferGuestFamily(String soname, String origSoName, String displayName) {
        String combined = (nn(soname) + " " + nn(origSoName) + " " + nn(displayName)).toLowerCase(Locale.US);
        if (combined.contains("panfrost") || combined.contains("panvk") || combined.contains("mali")) {
            return TurnipLogic.FAMILY_PANVK;
        }
        return TurnipLogic.FAMILY_TURNIP;
    }

    private static String resolveCanonicalGuestLibName(String origSoName, String soname, String family) {
        if (GpuCatalogLogic.isValidVulkanLibFileName(origSoName)) return origSoName;
        if (GpuCatalogLogic.isValidVulkanLibFileName(soname)) return soname;
        return TurnipLogic.FAMILY_PANVK.equals(family)
            ? "libvulkan_panfrost.so" : "libvulkan_freedreno.so";
    }

    private static String sanitizeLocalVersionLabel(String displayName, String soSha) {
        String raw = displayName != null ? displayName.trim() : "";
        if (!raw.isEmpty()) {
            String base = MirrorLogic.baseName(raw.replace('\\', '/'));
            if (base.endsWith(".zip") || base.endsWith(".ZIP")) base = base.substring(0, base.length() - 4);
            else if (base.endsWith(".so") || base.endsWith(".SO")) base = base.substring(0, base.length() - 3);
            base = base.trim();
            if (base.length() > 64) base = base.substring(0, 64);
            if (!base.isEmpty()) return base;
        }
        return soSha.length() >= 8 ? soSha.substring(0, 8) : "local";
    }

    private static String extractIcdApiVersionOrDefault(String origIcdJson, String fallback) {
        if (origIcdJson == null || origIcdJson.trim().isEmpty()) return fallback;
        try {
            JSONObject root = new JSONObject(origIcdJson);
            JSONObject icd = root.optJSONObject("ICD");
            if (icd != null) {
                String v = icd.optString("api_version", "").trim();
                if (v.matches("^[0-9]+\\.[0-9]+\\.[0-9]+$")) return v;
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static void copyFileBounded(File src, File dst, long maxBytes) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 65536);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 65536)) {
            byte[] buf = new byte[65536];
            long total = 0L;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                out.write(buf, 0, n);
            }
            if (total == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
        }
    }

    private static void copyFileSynced(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 65536);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.getFD().sync();
        }
    }

    private static void writeUtf8Synced(File dst, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
    }

    private static void chmodSafe(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode);
        } catch (Throwable ignored) {}
    }

    static boolean constantTimeEqualsAscii(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
            a.getBytes(StandardCharsets.US_ASCII),
            b.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hexLower(byte[] bytes) {
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xffL)
            | ((b[off + 1] & 0xffL) << 8)
            | ((b[off + 2] & 0xffL) << 16)
            | ((b[off + 3] & 0xffL) << 24);
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
