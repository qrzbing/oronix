package today.honkai.oronix.usb;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JVM policy, strict volume validator, deterministic symlink name planner, and
 * diagnostics formatter for hot-plug removable USB storage mapping ({@code /mnt/usb}).
 *
 * Strictly zero {@code android.*} dependencies.
 */
public final class UsbStorageLogic {
    public static final String GUEST_MOUNT_DIR = "/mnt/usb";
    public static final String GUEST_STORAGE_BACKING_DIR = "/mnt/.android-storage";
    public static final String HOST_STORAGE_ROOT = "/storage";
    public static final int MAX_VOLUMES = 16;
    public static final int MAX_UUID_LEN = 64;
    public static final int MAX_LABEL_LEN = 40;

    private static final Set<String> RESERVED_UUIDS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(
            ".", "..", "emulated", "self", "enc_emulated", "persist"
        )));

    private static final Set<String> GENERIC_LABELS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(
            "usb drive",
            "usb storage",
            "usb disk",
            "sd card",
            "external storage",
            "portable storage",
            "removable storage",
            "internal shared storage",
            "shared storage",
            "usb 存储",
            "usb存储",
            "usb 驱动器",
            "sd 卡",
            "sd卡",
            "外部存储",
            "可移动存储",
            "便携式存储"
        )));

    private UsbStorageLogic() {}

    public static final class VolumeRecord {
        public final String uuid;
        public final String label;
        public final String hostPath;
        public final boolean removable;
        public final boolean primary;
        public final boolean mounted;

        public VolumeRecord(
                String uuid,
                String label,
                String hostPath,
                boolean removable,
                boolean primary,
                boolean mounted) {
            this.uuid = uuid != null ? uuid : "";
            this.label = label != null ? label : "";
            this.hostPath = hostPath != null ? hostPath : "";
            this.removable = removable;
            this.primary = primary;
            this.mounted = mounted;
        }
    }

    public static final class PlannedLink {
        public final String linkName;
        public final String uuid;
        public final String displayLabel;
        public final String guestPath;
        public final String symlinkTarget;

        public PlannedLink(
                String linkName,
                String uuid,
                String displayLabel,
                String guestPath,
                String symlinkTarget) {
            this.linkName = linkName != null ? linkName : "";
            this.uuid = uuid != null ? uuid : "";
            this.displayLabel = displayLabel != null ? displayLabel : "";
            this.guestPath = guestPath != null ? guestPath : "";
            this.symlinkTarget = symlinkTarget != null ? symlinkTarget : "";
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PlannedLink)) return false;
            PlannedLink that = (PlannedLink) o;
            return linkName.equals(that.linkName)
                && uuid.equals(that.uuid)
                && displayLabel.equals(that.displayLabel)
                && guestPath.equals(that.guestPath)
                && symlinkTarget.equals(that.symlinkTarget);
        }

        @Override
        public int hashCode() {
            return Objects.hash(linkName, uuid, displayLabel, guestPath, symlinkTarget);
        }

        @Override
        public String toString() {
            return "PlannedLink{" + linkName + " -> " + symlinkTarget + "}";
        }
    }

    /**
     * Validates a storage volume UUID: non-empty, {@code <= 64} chars, strictly
     * {@code [A-Za-z0-9._-]+}, never starting with {@code '.'}, and never a reserved
     * Android storage name ({@code .}, {@code ..}, {@code emulated}, {@code self},
     * {@code enc_emulated}, {@code persist} — case-insensitive).
     */
    public static boolean isValidVolumeUuid(String uuid) {
        if (uuid == null || uuid.isEmpty() || uuid.length() > MAX_UUID_LEN) {
            return false;
        }
        if (uuid.charAt(0) == '.') {
            return false;
        }
        for (int i = 0; i < uuid.length(); i++) {
            char c = uuid.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        String lower = uuid.toLowerCase(Locale.ROOT);
        return !RESERVED_UUIDS.contains(lower);
    }

    /**
     * Returns true iff {@code vol} is a mounted, non-primary removable volume with a valid UUID
     * and an exact host path of {@code "/storage/" + uuid}.
     */
    public static boolean isEligibleRemovableVolume(VolumeRecord vol) {
        if (vol == null || !vol.removable || vol.primary || !vol.mounted) {
            return false;
        }
        if (!isValidVolumeUuid(vol.uuid)) {
            return false;
        }
        String expectedPath = HOST_STORAGE_ROOT + "/" + vol.uuid;
        return expectedPath.equals(vol.hostPath);
    }

    /**
     * Validates that {@code name} is a safe, non-hidden single path segment suitable for a
     * managed symlink inside {@link #GUEST_MOUNT_DIR}.
     */
    public static boolean isManagedLinkName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_UUID_LEN) {
            return false;
        }
        if (".".equals(name) || "..".equals(name) || name.charAt(0) == '.') {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c < 0x20 || c == 0x7F
                    || Character.isISOControl(c) || Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns true iff {@code /mnt/usb} storage auto-mapping should be bound for an instance.
     */
    public static boolean shouldBindUsbStorage(
            boolean usbBridgeEnabled, boolean usbStorageEnabled, boolean hasStoragePermission) {
        return usbBridgeEnabled && usbStorageEnabled && hasStoragePermission;
    }

    /**
     * Returns true if {@code binds} already contains a bind targeting {@code targetGuestPath}
     * (ignoring surrounding whitespace and trailing slashes).
     */
    public static boolean hasGuestBind(String[] binds, String targetGuestPath) {
        if (binds == null || binds.length == 0 || targetGuestPath == null || targetGuestPath.isEmpty()) {
            return false;
        }
        String normTarget = stripTrailingSlash(targetGuestPath.trim());
        for (String spec : binds) {
            if (spec == null || spec.isEmpty()) continue;
            int sep = spec.indexOf(':');
            if (sep <= 0 || sep >= spec.length() - 1) continue;
            String guest = stripTrailingSlash(spec.substring(sep + 1).trim());
            if (normTarget.equals(guest)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Formats a concise, privacy-safe diagnostics summary (no raw labels or UUIDs).
     */
    public static String formatDiagnosticsStatus(
            boolean usbBridgeEnabled,
            boolean usbStorageEnabled,
            boolean hasStoragePermission,
            int mountedCount) {
        if (!usbBridgeEnabled) {
            return "off (usb-bridge disabled)";
        }
        if (!usbStorageEnabled) {
            return "off";
        }
        if (!hasStoragePermission) {
            return "needs-perm";
        }
        int safeCount = Math.max(0, Math.min(MAX_VOLUMES, mountedCount));
        return "enabled, " + safeCount + " volume(s)";
    }

    /**
     * Filters, deterministically sorts by UUID, caps at {@link #MAX_VOLUMES}, sanitizes labels,
     * and deduplicates colliding symlink names into a stable list of {@link PlannedLink}s.
     */
    public static List<PlannedLink> planLinks(List<VolumeRecord> volumes) {
        if (volumes == null || volumes.isEmpty()) {
            return Collections.emptyList();
        }

        /* Collect eligible volumes and deduplicate identical UUIDs deterministically. */
        List<VolumeRecord> eligible = new ArrayList<>();
        for (VolumeRecord v : volumes) {
            if (isEligibleRemovableVolume(v)) {
                eligible.add(v);
            }
        }
        if (eligible.isEmpty()) {
            return Collections.emptyList();
        }
        eligible.sort(Comparator.comparing(v -> v.uuid));

        Map<String, VolumeRecord> byUuid = new LinkedHashMap<>();
        for (VolumeRecord v : eligible) {
            VolumeRecord existing = byUuid.get(v.uuid);
            if (existing == null) {
                byUuid.put(v.uuid, v);
            } else if (isBlankOrGenericLabel(existing.label) && !isBlankOrGenericLabel(v.label)) {
                byUuid.put(v.uuid, v);
            }
        }

        List<VolumeRecord> capped = new ArrayList<>(Math.min(byUuid.size(), MAX_VOLUMES));
        for (VolumeRecord v : byUuid.values()) {
            if (capped.size() >= MAX_VOLUMES) break;
            capped.add(v);
        }

        int n = capped.size();
        String[] baseNames = new String[n];
        String[] displayLabels = new String[n];
        Map<String, Integer> baseCounts = new HashMap<>();

        for (int i = 0; i < n; i++) {
            VolumeRecord v = capped.get(i);
            String cleanDisplay = cleanDisplayLabel(v.label);
            String sanitized = isGenericLabel(cleanDisplay) ? "" : sanitizeLabelToLinkName(cleanDisplay);
            if (!sanitized.isEmpty() && isManagedLinkName(sanitized)) {
                baseNames[i] = sanitized;
                displayLabels[i] = cleanDisplay;
            } else {
                baseNames[i] = v.uuid;
                displayLabels[i] = v.uuid;
            }
            String key = baseNames[i].toLowerCase(Locale.ROOT);
            Integer cnt = baseCounts.get(key);
            baseCounts.put(key, cnt != null ? (cnt + 1) : 1);
        }

        Set<String> usedNames = new HashSet<>();
        List<PlannedLink> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            VolumeRecord v = capped.get(i);
            String candidate = baseNames[i];
            String baseKey = candidate.toLowerCase(Locale.ROOT);
            boolean collides = baseCounts.getOrDefault(baseKey, 0) > 1 || usedNames.contains(baseKey);
            if (collides) {
                candidate = buildDedupName(candidate, v.uuid);
                String candKey = candidate.toLowerCase(Locale.ROOT);
                if (!isManagedLinkName(candidate) || usedNames.contains(candKey)) {
                    candidate = v.uuid;
                }
            }
            if (!isManagedLinkName(candidate)) {
                candidate = v.uuid;
            }
            if (!isManagedLinkName(candidate)) {
                continue;
            }
            String finalKey = candidate.toLowerCase(Locale.ROOT);
            if (!usedNames.add(finalKey)) {
                continue;
            }
            String guestPath = GUEST_MOUNT_DIR + "/" + candidate;
            String symlinkTarget = GUEST_STORAGE_BACKING_DIR + "/" + v.uuid;
            out.add(new PlannedLink(candidate, v.uuid, displayLabels[i], guestPath, symlinkTarget));
        }

        return Collections.unmodifiableList(out);
    }

    static boolean isBlankOrGenericLabel(String raw) {
        String clean = cleanDisplayLabel(raw);
        return clean.isEmpty() || isGenericLabel(clean);
    }

    static boolean isGenericLabel(String cleanDisplay) {
        if (cleanDisplay == null || cleanDisplay.isEmpty()) return true;
        return GENERIC_LABELS.contains(cleanDisplay.toLowerCase(Locale.ROOT));
    }

    static String cleanDisplayLabel(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_UUID_LEN));
        boolean prevSpace = true;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            int cc = Character.charCount(cp);
            i += cc;
            if (cp < 0x20 || cp == 0x7F || Character.isISOControl(cp)) {
                continue;
            }
            if (Character.isWhitespace(cp)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.appendCodePoint(cp);
                prevSpace = false;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return sb.substring(0, end);
    }

    static String sanitizeLabelToLinkName(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_LABEL_LEN));
        boolean prevUnderscore = false;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            int cc = Character.charCount(cp);
            i += cc;
            /* Strip slashes, backslashes, NUL, and control chars outright. */
            if (cp == '/' || cp == '\\' || cp == 0 || cp < 0x20 || cp == 0x7F || Character.isISOControl(cp)) {
                continue;
            }
            boolean safe = (cp >= 'A' && cp <= 'Z')
                || (cp >= 'a' && cp <= 'z')
                || (cp >= '0' && cp <= '9')
                || cp == '-' || cp == '.'
                || (cp > 0x7F && Character.isLetterOrDigit(cp));
            if (safe) {
                if (sb.length() == 0 && cp == '.') {
                    continue; /* Strip leading dots. */
                }
                if (sb.length() + cc > MAX_LABEL_LEN) {
                    break;
                }
                sb.appendCodePoint(cp);
                prevUnderscore = false;
            } else {
                /* Collapse whitespace, '_', and other unsafe chars into a single '_'. */
                if (sb.length() > 0 && !prevUnderscore) {
                    if (sb.length() + 1 > MAX_LABEL_LEN) {
                        break;
                    }
                    sb.append('_');
                    prevUnderscore = true;
                }
            }
        }
        /* Strip leading dots/underscores and trailing underscores. */
        int start = 0;
        while (start < sb.length() && (sb.charAt(start) == '.' || sb.charAt(start) == '_')) {
            start++;
        }
        int end = sb.length();
        while (end > start && sb.charAt(end - 1) == '_') {
            end--;
        }
        if (start >= end) return "";
        String res = sb.substring(start, end);
        return (".".equals(res) || "..".equals(res)) ? "" : res;
    }

    private static String buildDedupName(String base, String uuid) {
        String shortUuid = shortUuidSuffix(uuid);
        int maxBase = MAX_UUID_LEN - 1 - shortUuid.length();
        if (maxBase <= 0) return uuid;
        String trimmedBase = truncateCodePoints(base, Math.min(MAX_LABEL_LEN, maxBase));
        while (trimmedBase.endsWith("_")) {
            trimmedBase = trimmedBase.substring(0, trimmedBase.length() - 1);
        }
        if (trimmedBase.isEmpty() || trimmedBase.charAt(0) == '.') {
            return uuid;
        }
        return trimmedBase + "_" + shortUuid;
    }

    private static String shortUuidSuffix(String uuid) {
        if (uuid.length() <= 9) return uuid;
        return uuid.substring(0, 8);
    }

    private static String truncateCodePoints(String s, int maxChars) {
        if (s == null || s.length() <= maxChars) return s != null ? s : "";
        int i = 0;
        while (i < s.length()) {
            int cc = Character.charCount(s.codePointAt(i));
            if (i + cc > maxChars) break;
            i += cc;
        }
        return s.substring(0, i);
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) return "";
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
    }
}
