package today.honkai.oronix.display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JVM audio output device filtering, deduplication, sorting, stable-key
 * tiered resolution, route snapshot bit-packing, and label formatting logic.
 * Zero android.* imports, zero org.json.* imports, and zero I18n/S dependencies.
 */
public final class AudioOutputLogic {
    private AudioOutputLogic() {}

    /* Mirrors android.media.AudioDeviceInfo.TYPE_* numeric constants (pure JVM). */
    public static final int TYPE_UNKNOWN              = 0;
    static final int TYPE_BUILTIN_EARPIECE     = 1;
    static final int TYPE_BUILTIN_SPEAKER      = 2;
    static final int TYPE_WIRED_HEADSET        = 3;
    static final int TYPE_WIRED_HEADPHONES     = 4;
    static final int TYPE_LINE_ANALOG          = 5;
    static final int TYPE_LINE_DIGITAL         = 6;
    static final int TYPE_BLUETOOTH_SCO        = 7;
    static final int TYPE_BLUETOOTH_A2DP       = 8;
    static final int TYPE_HDMI                 = 9;
    static final int TYPE_HDMI_ARC             = 10;
    static final int TYPE_USB_DEVICE           = 11;
    static final int TYPE_USB_ACCESSORY        = 12;
    static final int TYPE_DOCK                 = 13;
    static final int TYPE_FM                   = 14;
    static final int TYPE_BUILTIN_MIC          = 15;
    static final int TYPE_FM_TUNER             = 16;
    static final int TYPE_TV_TUNER             = 17;
    static final int TYPE_TELEPHONY            = 18;
    static final int TYPE_AUX_LINE             = 19;
    static final int TYPE_IP                   = 20;
    static final int TYPE_BUS                  = 21;
    static final int TYPE_USB_HEADSET          = 22;
    static final int TYPE_HEARING_AID          = 23;
    static final int TYPE_BUILTIN_SPEAKER_SAFE = 24;
    static final int TYPE_REMOTE_SUBMIX        = 25;
    static final int TYPE_BLE_HEADSET          = 26;
    static final int TYPE_BLE_SPEAKER          = 27;
    static final int TYPE_HDMI_EARC            = 29;
    static final int TYPE_BLE_BROADCAST        = 30;
    static final int TYPE_DOCK_ANALOG          = 31;
    static final int TYPE_BLE_HEARING_AID      = 33;

    /* Preference modes. */
    static final String MODE_AUTO    = "auto";
    static final String MODE_DEVICE  = "device";
    public static final String DEFAULT_MODE = MODE_AUTO;
    static final int DEVICE_ID_AUTO  = 0;

    /* Device categories. */
    static final int CAT_AUTO      = 0;
    static final int CAT_SPEAKER   = 1;
    static final int CAT_WIRED     = 2;
    static final int CAT_BLUETOOTH = 3;
    static final int CAT_USB       = 4;
    static final int CAT_HDMI      = 5;
    static final int CAT_OTHER     = 6;

    /* Resolution statuses. */
    public static final int STATUS_AUTO               = 0;
    public static final int STATUS_MATCHED            = 1;
    public static final int STATUS_FALLBACK_UNPLUGGED = 2;

    /* RouteSnapshot bit flags (bits 56..63). */
    static final int FLAG_MIXED_ACTUAL   = 1;
    static final int FLAG_REOPEN_PENDING = 2;

    static int categoryForType(int type) {
        switch (type) {
            case TYPE_BUILTIN_SPEAKER:
            case TYPE_BUILTIN_SPEAKER_SAFE:
                return CAT_SPEAKER;
            case TYPE_HDMI:
            case TYPE_HDMI_ARC:
            case TYPE_HDMI_EARC:
                return CAT_HDMI;
            case TYPE_BLUETOOTH_A2DP:
            case TYPE_BLE_HEADSET:
            case TYPE_BLE_SPEAKER:
            case TYPE_HEARING_AID:
            case TYPE_BLE_HEARING_AID:
                return CAT_BLUETOOTH;
            case TYPE_USB_HEADSET:
            case TYPE_USB_DEVICE:
            case TYPE_USB_ACCESSORY:
                return CAT_USB;
            case TYPE_WIRED_HEADSET:
            case TYPE_WIRED_HEADPHONES:
            case TYPE_LINE_ANALOG:
            case TYPE_LINE_DIGITAL:
            case TYPE_AUX_LINE:
            case TYPE_DOCK:
            case TYPE_DOCK_ANALOG:
                return CAT_WIRED;
            default:
                return CAT_OTHER;
        }
    }

    static boolean isSupportedOutputType(int type) {
        return categoryForType(type) != CAT_OTHER;
    }

    public static final class DeviceSpec {
        public final int id;
        public final int type;
        final int category;
        final String productName;
        final String address;
        final String stableKey;
        final boolean isSink;

        public DeviceSpec(int id, int type, String productName, String address, boolean isSink) {
            this.id = id;
            this.type = type;
            this.category = categoryForType(type);
            this.productName = productName != null ? productName.trim() : "";
            this.address = normalizeAddress(address);
            this.stableKey = buildStableKey(type, this.address, this.productName);
            this.isSink = isSink;
        }
    }

    public static final class SavedPreference {
        private static final SavedPreference AUTO =
            new SavedPreference(MODE_AUTO, "", TYPE_UNKNOWN, "");

        public final String mode;
        public final String deviceKey;
        public final int deviceType;
        public final String deviceLabel;

        public SavedPreference(String mode, String deviceKey, int deviceType, String deviceLabel) {
            this.mode = mode != null ? mode : MODE_AUTO;
            this.deviceKey = deviceKey != null ? deviceKey : "";
            this.deviceType = deviceType;
            this.deviceLabel = deviceLabel != null ? deviceLabel : "";
        }

        public boolean isAuto() {
            return MODE_AUTO.equals(mode) || deviceKey.isEmpty();
        }

        public static SavedPreference auto() {
            return AUTO;
        }

        public static SavedPreference of(String mode, String key, int type, String label) {
            String m = mode != null ? mode.trim().toLowerCase(Locale.US) : "";
            String k = key != null ? key.trim() : "";
            if (!MODE_DEVICE.equals(m) || k.isEmpty()) {
                return AUTO;
            }
            int resolvedType = type > 0 ? type : extractTypeFromKey(k);
            String l = label != null ? label.trim() : "";
            return new SavedPreference(MODE_DEVICE, k, resolvedType, l);
        }

        static SavedPreference forDevice(DeviceSpec d, String fallbackLabel) {
            if (d == null || d.stableKey.isEmpty()) {
                return AUTO;
            }
            String label = fallbackLabel != null ? fallbackLabel.trim() : "";
            if (label.isEmpty()) {
                label = d.productName;
            }
            return new SavedPreference(MODE_DEVICE, d.stableKey, d.type, label);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SavedPreference)) return false;
            SavedPreference that = (SavedPreference) o;
            return deviceType == that.deviceType
                && mode.equals(that.mode)
                && deviceKey.equals(that.deviceKey)
                && deviceLabel.equals(that.deviceLabel);
        }

        @Override
        public int hashCode() {
            return Objects.hash(mode, deviceKey, deviceType, deviceLabel);
        }
    }

    public static final class RouteSnapshot {
        public static final RouteSnapshot EMPTY = new RouteSnapshot(0, 0, 0, 0, false, false);

        final int actualDeviceId;
        final int activeStreamCount;
        final int mismatchCount;
        final int fallbackCount;
        final boolean mixedActual;
        final boolean reopenPending;

        RouteSnapshot(int actualDeviceId, int activeStreamCount, int mismatchCount,
                      int fallbackCount, boolean mixedActual, boolean reopenPending) {
            this.actualDeviceId = actualDeviceId;
            this.activeStreamCount = Math.max(0, activeStreamCount);
            this.mismatchCount = Math.max(0, mismatchCount);
            this.fallbackCount = Math.max(0, fallbackCount);
            this.mixedActual = mixedActual;
            this.reopenPending = reopenPending;
        }

        private static long clampU8(int v) {
            if (v <= 0) return 0L;
            if (v >= 255) return 255L;
            return (long) v;
        }

        static long pack(int actualDeviceId, int activeStreamCount, int mismatchCount,
                         int fallbackCount, boolean mixedActual, boolean reopenPending) {
            long flags = (mixedActual ? (long) FLAG_MIXED_ACTUAL : 0L)
                       | (reopenPending ? (long) FLAG_REOPEN_PENDING : 0L);
            return (((long) actualDeviceId) & 0xFFFFFFFFL)
                | (clampU8(activeStreamCount) << 32)
                | (clampU8(mismatchCount) << 40)
                | (clampU8(fallbackCount) << 48)
                | ((flags & 0xFFL) << 56);
        }

        public static RouteSnapshot unpack(long packed) {
            if (packed == 0L) return EMPTY;
            int actualId = (int) (packed & 0xFFFFFFFFL);
            int active = (int) ((packed >>> 32) & 0xFFL);
            int mismatch = (int) ((packed >>> 40) & 0xFFL);
            int fallback = (int) ((packed >>> 48) & 0xFFL);
            int flags = (int) ((packed >>> 56) & 0xFFL);
            return new RouteSnapshot(
                actualId,
                active,
                mismatch,
                fallback,
                (flags & FLAG_MIXED_ACTUAL) != 0,
                (flags & FLAG_REOPEN_PENDING) != 0
            );
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RouteSnapshot)) return false;
            RouteSnapshot that = (RouteSnapshot) o;
            return actualDeviceId == that.actualDeviceId
                && activeStreamCount == that.activeStreamCount
                && mismatchCount == that.mismatchCount
                && fallbackCount == that.fallbackCount
                && mixedActual == that.mixedActual
                && reopenPending == that.reopenPending;
        }

        @Override
        public int hashCode() {
            return Objects.hash(actualDeviceId, activeStreamCount, mismatchCount,
                                fallbackCount, mixedActual, reopenPending);
        }
    }

    public static final class ResolutionResult {
        final int targetDeviceId;
        public final int status;
        public final DeviceSpec matchedDevice;
        public final DeviceSpec actualDevice;
        public final boolean hasActiveStreams;
        public final boolean routeOverridden;

        public ResolutionResult(int targetDeviceId, int status, DeviceSpec matchedDevice,
                         DeviceSpec actualDevice, boolean hasActiveStreams,
                         boolean routeOverridden) {
            this.targetDeviceId = targetDeviceId;
            this.status = status;
            this.matchedDevice = matchedDevice;
            this.actualDevice = actualDevice;
            this.hasActiveStreams = hasActiveStreams;
            this.routeOverridden = routeOverridden;
        }
    }

    /* ---- Normalization & Stable Key Helpers ---- */

    private static String normalizeToken(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int len = raw.length();
        int start = 0;
        while (start < len && Character.isWhitespace(raw.charAt(start))) start++;
        int end = len;
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
        if (start >= end) return "";

        StringBuilder sb = new StringBuilder(end - start);
        boolean inSpace = false;
        for (int i = start; i < end; i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!inSpace) {
                    sb.append(' ');
                    inSpace = true;
                }
            } else {
                sb.append(c == '|' ? '/' : c);
                inSpace = false;
            }
        }
        return sb.toString();
    }

    static String normalizeAddress(String addr) {
        String s = normalizeToken(addr);
        return "0".equals(s) ? "" : s;
    }

    static String normalizeProductName(String name) {
        return normalizeToken(name);
    }

    static String buildStableKey(int type, String address, String productName) {
        return type + "|" + normalizeAddress(address) + "|" + normalizeProductName(productName);
    }

    static String extractAddressFromKey(String key) {
        if (key == null || key.isEmpty()) return "";
        int p1 = key.indexOf('|');
        if (p1 < 0) return "";
        int p2 = key.indexOf('|', p1 + 1);
        String raw = p2 < 0 ? key.substring(p1 + 1) : key.substring(p1 + 1, p2);
        return normalizeAddress(raw);
    }

    static String extractProductFromKey(String key) {
        if (key == null || key.isEmpty()) return "";
        int p1 = key.indexOf('|');
        if (p1 < 0) return "";
        int p2 = key.indexOf('|', p1 + 1);
        if (p2 < 0) return "";
        return normalizeProductName(key.substring(p2 + 1));
    }

    private static int extractTypeFromKey(String key) {
        if (key == null || key.isEmpty()) return TYPE_UNKNOWN;
        int p1 = key.indexOf('|');
        String prefix = (p1 < 0 ? key : key.substring(0, p1)).trim();
        if (prefix.isEmpty()) return TYPE_UNKNOWN;
        try {
            int parsed = Integer.parseInt(prefix);
            return parsed > 0 ? parsed : TYPE_UNKNOWN;
        } catch (NumberFormatException ignored) {
            return TYPE_UNKNOWN;
        }
    }

    static DeviceSpec findById(List<DeviceSpec> devices, int id) {
        if (devices == null || id <= 0) return null;
        for (DeviceSpec d : devices) {
            if (d != null && d.id == id) return d;
        }
        return null;
    }

    /* ---- Filtering, Deduplication, Sorting ---- */

    private static int categorySortOrder(int category) {
        switch (category) {
            case CAT_AUTO:      return 0;
            case CAT_SPEAKER:   return 10;
            case CAT_HDMI:      return 20;
            case CAT_BLUETOOTH: return 30;
            case CAT_USB:       return 40;
            case CAT_WIRED:     return 50;
            case CAT_OTHER:
            default:            return 60;
        }
    }

    private static int typePriority(int type) {
        switch (type) {
            /* CAT_SPEAKER */
            case TYPE_BUILTIN_SPEAKER:      return 1;
            case TYPE_BUILTIN_SPEAKER_SAFE: return 2;

            /* CAT_HDMI */
            case TYPE_HDMI:                 return 1;
            case TYPE_HDMI_EARC:            return 2;
            case TYPE_HDMI_ARC:             return 3;

            /* CAT_BLUETOOTH */
            case TYPE_BLUETOOTH_A2DP:       return 1;
            case TYPE_BLE_HEADSET:          return 2;
            case TYPE_BLE_SPEAKER:          return 3;
            case TYPE_HEARING_AID:          return 4;
            case TYPE_BLE_HEARING_AID:      return 5;

            /* CAT_USB */
            case TYPE_USB_HEADSET:          return 1;
            case TYPE_USB_DEVICE:           return 2;
            case TYPE_USB_ACCESSORY:        return 3;

            /* CAT_WIRED */
            case TYPE_WIRED_HEADSET:        return 1;
            case TYPE_WIRED_HEADPHONES:     return 2;
            case TYPE_LINE_ANALOG:          return 3;
            case TYPE_LINE_DIGITAL:         return 4;
            case TYPE_AUX_LINE:             return 5;
            case TYPE_DOCK:                 return 6;
            case TYPE_DOCK_ANALOG:          return 7;

            default:                        return 99;
        }
    }

    private static final Comparator<DeviceSpec> DEVICE_COMPARATOR = (a, b) -> {
        int c = Integer.compare(categorySortOrder(a.category), categorySortOrder(b.category));
        if (c != 0) return c;
        c = Integer.compare(typePriority(a.type), typePriority(b.type));
        if (c != 0) return c;
        c = a.productName.compareToIgnoreCase(b.productName);
        if (c != 0) return c;
        return Integer.compare(a.id, b.id);
    };

    private static DeviceSpec pickUniqueActive(List<DeviceSpec> group, Set<Integer> activeSystemMediaIds) {
        if (activeSystemMediaIds == null || activeSystemMediaIds.isEmpty()) return null;
        DeviceSpec activeMatch = null;
        int activeCount = 0;
        for (DeviceSpec d : group) {
            if (activeSystemMediaIds.contains(d.id)) {
                activeMatch = d;
                activeCount++;
            }
        }
        return activeCount == 1 ? activeMatch : null;
    }

    private static DeviceSpec pickBestByActiveThenId(List<DeviceSpec> group, Set<Integer> activeSystemMediaIds) {
        if (group.size() == 1) return group.get(0);
        DeviceSpec active = pickUniqueActive(group, activeSystemMediaIds);
        if (active != null) return active;
        DeviceSpec best = group.get(0);
        for (int i = 1; i < group.size(); i++) {
            DeviceSpec cand = group.get(i);
            if (cand.id < best.id) best = cand;
        }
        return best;
    }

    private static DeviceSpec pickBestBluetooth(List<DeviceSpec> group, Set<Integer> activeSystemMediaIds) {
        if (group.size() == 1) return group.get(0);
        DeviceSpec active = pickUniqueActive(group, activeSystemMediaIds);
        if (active != null) return active;
        return pickBestByTypePriority(group, null);
    }

    private static DeviceSpec pickBestByTypePriority(List<DeviceSpec> group, Set<Integer> activeSystemMediaIds) {
        if (group.size() == 1) return group.get(0);
        int bestPrio = Integer.MAX_VALUE;
        for (DeviceSpec d : group) {
            int p = typePriority(d.type);
            if (p < bestPrio) bestPrio = p;
        }
        List<DeviceSpec> tied = new ArrayList<>(group.size());
        for (DeviceSpec d : group) {
            if (typePriority(d.type) == bestPrio) tied.add(d);
        }
        return pickBestByActiveThenId(tied, activeSystemMediaIds);
    }

    private static String bluetoothDedupKey(DeviceSpec d) {
        String addr = normalizeAddress(d.address);
        if (!addr.isEmpty()) {
            return "addr:" + addr.toLowerCase(Locale.US);
        }
        String prod = normalizeProductName(d.productName);
        if (!prod.isEmpty()) {
            return "name:" + prod.toLowerCase(Locale.US);
        }
        return null;
    }

    static List<DeviceSpec> filterAndSortDevices(List<DeviceSpec> raw) {
        return filterAndSortDevices(raw, null);
    }

    static List<DeviceSpec> filterAndSortDevices(List<DeviceSpec> raw, Set<Integer> activeSystemMediaIds) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();

        /* 1. Allowlist, sink-only, positive ID, deduplicate identical ID. */
        List<DeviceSpec> valid = new ArrayList<>(raw.size());
        Set<Integer> seenIds = new HashSet<>();
        boolean hasPrimarySpeaker = false;
        for (DeviceSpec d : raw) {
            if (d == null || d.id <= 0 || !d.isSink || !isSupportedOutputType(d.type)) {
                continue;
            }
            if (!seenIds.add(d.id)) {
                continue;
            }
            if (d.type == TYPE_BUILTIN_SPEAKER) {
                hasPrimarySpeaker = true;
            }
            valid.add(d);
        }
        if (valid.isEmpty()) return Collections.emptyList();

        /* 2. Built-in speaker collapse: drop SPEAKER_SAFE when SPEAKER present; keep at most one. */
        List<DeviceSpec> speakers = new ArrayList<>(2);
        List<DeviceSpec> nonSpeakers = new ArrayList<>(valid.size());
        for (DeviceSpec d : valid) {
            if (d.category == CAT_SPEAKER) {
                if (hasPrimarySpeaker && d.type == TYPE_BUILTIN_SPEAKER_SAFE) {
                    continue;
                }
                speakers.add(d);
            } else {
                nonSpeakers.add(d);
            }
        }
        DeviceSpec bestSpeaker = speakers.isEmpty()
            ? null : pickBestByActiveThenId(speakers, activeSystemMediaIds);

        /* 3. Deduplicate identical stableKey among non-speakers. */
        Map<String, List<DeviceSpec>> byStableKey = new LinkedHashMap<>();
        for (DeviceSpec d : nonSpeakers) {
            byStableKey.computeIfAbsent(d.stableKey, k -> new ArrayList<>(2)).add(d);
        }
        List<DeviceSpec> uniqueKeys = new ArrayList<>(byStableKey.size());
        for (List<DeviceSpec> group : byStableKey.values()) {
            uniqueKeys.add(pickBestByActiveThenId(group, activeSystemMediaIds));
        }

        /* 4 & 5. Dual-mode Bluetooth dedup and USB/HDMI/Wired same-address dedup. */
        Map<String, List<DeviceSpec>> btGroups = new LinkedHashMap<>();
        Map<String, List<DeviceSpec>> addrGroups = new LinkedHashMap<>();
        List<DeviceSpec> passThrough = new ArrayList<>(uniqueKeys.size());
        for (DeviceSpec d : uniqueKeys) {
            if (d.category == CAT_BLUETOOTH) {
                String key = bluetoothDedupKey(d);
                if (key != null) {
                    btGroups.computeIfAbsent(key, k -> new ArrayList<>(2)).add(d);
                } else {
                    passThrough.add(d);
                }
            } else if (d.category == CAT_USB || d.category == CAT_HDMI || d.category == CAT_WIRED) {
                String addr = normalizeAddress(d.address);
                if (!addr.isEmpty()) {
                    String key = d.category + "|" + addr.toLowerCase(Locale.US);
                    addrGroups.computeIfAbsent(key, k -> new ArrayList<>(2)).add(d);
                } else {
                    passThrough.add(d);
                }
            } else {
                passThrough.add(d);
            }
        }

        List<DeviceSpec> result = new ArrayList<>(uniqueKeys.size() + 1);
        if (bestSpeaker != null) {
            result.add(bestSpeaker);
        }
        for (List<DeviceSpec> group : btGroups.values()) {
            result.add(pickBestBluetooth(group, activeSystemMediaIds));
        }
        for (List<DeviceSpec> group : addrGroups.values()) {
            result.add(pickBestByTypePriority(group, activeSystemMediaIds));
        }
        result.addAll(passThrough);

        /* 6. Deterministic sort. */
        result.sort(DEVICE_COMPARATOR);
        return Collections.unmodifiableList(result);
    }

    /* ---- Tiered Resolution ---- */

    private static DeviceSpec findBestByAddress(List<DeviceSpec> candidates, int category,
                                                int prefType, String prefAddr) {
        DeviceSpec best = null;
        for (DeviceSpec d : candidates) {
            if (d.category != category) continue;
            String addr = normalizeAddress(d.address);
            if (addr.isEmpty() || !prefAddr.equalsIgnoreCase(addr)) continue;
            if (d.type == prefType) return d;
            if (best == null || typePriority(d.type) < typePriority(best.type)) {
                best = d;
            }
        }
        return best;
    }

    private static DeviceSpec findBestByTypeAndProduct(List<DeviceSpec> candidates, int prefType,
                                                       String prefProd, String prefAddr) {
        DeviceSpec first = null;
        for (DeviceSpec d : candidates) {
            if (d.type != prefType) continue;
            String prod = normalizeProductName(d.productName);
            if (prod.isEmpty() || !prefProd.equalsIgnoreCase(prod)) continue;
            if (!prefAddr.isEmpty() && prefAddr.equalsIgnoreCase(normalizeAddress(d.address))) {
                return d;
            }
            if (first == null) first = d;
        }
        return first;
    }

    private static DeviceSpec findBestByProduct(List<DeviceSpec> candidates, int category,
                                                int prefType, String prefProd, String prefAddr) {
        DeviceSpec bestSameType = null;
        DeviceSpec bestAnyAddr = null;
        DeviceSpec bestAny = null;
        for (DeviceSpec d : candidates) {
            if (d.category != category) continue;
            String prod = normalizeProductName(d.productName);
            if (prod.isEmpty() || !prefProd.equalsIgnoreCase(prod)) continue;
            boolean addrMatch = !prefAddr.isEmpty() && prefAddr.equalsIgnoreCase(normalizeAddress(d.address));
            if (d.type == prefType) {
                if (addrMatch) return d;
                if (bestSameType == null) bestSameType = d;
            } else {
                if (addrMatch && bestAnyAddr == null) {
                    bestAnyAddr = d;
                }
                if (bestAny == null) {
                    bestAny = d;
                }
            }
        }
        if (bestSameType != null) return bestSameType;
        return bestAnyAddr != null ? bestAnyAddr : bestAny;
    }

    private static DeviceSpec findUniqueByType(List<DeviceSpec> candidates, int type) {
        DeviceSpec match = null;
        for (DeviceSpec d : candidates) {
            if (d.type != type) continue;
            if (match != null) return null;
            match = d;
        }
        return match;
    }

    private static DeviceSpec findUniqueByCategory(List<DeviceSpec> candidates, int category) {
        DeviceSpec match = null;
        for (DeviceSpec d : candidates) {
            if (d.category != category) continue;
            if (match != null) return null;
            match = d;
        }
        return match;
    }

    private static DeviceSpec findByTypeAndAddress(List<DeviceSpec> candidates, int prefType,
                                                   String prefAddr, String prefProd,
                                                   boolean allowProductConflict) {
        for (DeviceSpec d : candidates) {
            if (d.type != prefType) continue;
            String addr = normalizeAddress(d.address);
            if (addr.isEmpty() || !prefAddr.equalsIgnoreCase(addr)) continue;
            if (!allowProductConflict && !prefProd.isEmpty()) {
                String prod = normalizeProductName(d.productName);
                if (!prod.isEmpty() && !prefProd.equalsIgnoreCase(prod)) {
                    continue;
                }
            }
            return d;
        }
        return null;
    }

    private static DeviceSpec matchDevice(SavedPreference pref, List<DeviceSpec> available) {
        if (available.isEmpty()) return null;

        List<DeviceSpec> candidates = new ArrayList<>(available.size());
        for (DeviceSpec d : available) {
            if (d != null && d.id > 0 && d.isSink) {
                candidates.add(d);
            }
        }
        if (candidates.isEmpty()) return null;

        String prefKey = pref.deviceKey;
        int prefType = pref.deviceType > 0 ? pref.deviceType : extractTypeFromKey(prefKey);
        int prefCat = categoryForType(prefType);
        String prefAddr = extractAddressFromKey(prefKey);
        String prefProd = extractProductFromKey(prefKey);

        /* Tier 1: Exact stableKey match. */
        for (DeviceSpec d : candidates) {
            if (prefKey.equals(d.stableKey)) {
                return d;
            }
        }

        /* Tier 2: Speaker. */
        if (prefType == TYPE_BUILTIN_SPEAKER || prefType == TYPE_BUILTIN_SPEAKER_SAFE) {
            DeviceSpec safeFallback = null;
            for (DeviceSpec d : candidates) {
                if (d.type == TYPE_BUILTIN_SPEAKER) return d;
                if (d.type == TYPE_BUILTIN_SPEAKER_SAFE && safeFallback == null) safeFallback = d;
            }
            return safeFallback;
        }

        /* Tier 3: Bluetooth. */
        if (prefCat == CAT_BLUETOOTH) {
            if (!prefAddr.isEmpty()) {
                DeviceSpec byAddr = findBestByAddress(candidates, CAT_BLUETOOTH, prefType, prefAddr);
                if (byAddr != null) return byAddr;
            }
            if (!prefProd.isEmpty()) {
                DeviceSpec byProd = findBestByProduct(candidates, CAT_BLUETOOTH, prefType, prefProd, prefAddr);
                if (byProd != null) return byProd;
            }
            return null;
        }

        /* Tier 4: USB. */
        if (prefCat == CAT_USB) {
            if (!prefProd.isEmpty()) {
                DeviceSpec sameType = findBestByTypeAndProduct(candidates, prefType, prefProd, prefAddr);
                if (sameType != null) return sameType;
                DeviceSpec sameCat = findBestByProduct(candidates, CAT_USB, prefType, prefProd, prefAddr);
                if (sameCat != null) return sameCat;
            }
            if (!prefAddr.isEmpty()) {
                return findByTypeAndAddress(candidates, prefType, prefAddr, prefProd, false);
            }
            return null;
        }

        /* Tier 5: HDMI. */
        if (prefCat == CAT_HDMI) {
            if (!prefProd.isEmpty()) {
                DeviceSpec byProd = findBestByProduct(candidates, CAT_HDMI, prefType, prefProd, prefAddr);
                if (byProd != null) return byProd;
            }
            DeviceSpec uniqueType = findUniqueByType(candidates, prefType);
            if (uniqueType != null) return uniqueType;
            DeviceSpec uniqueCat = findUniqueByCategory(candidates, CAT_HDMI);
            if (uniqueCat != null) return uniqueCat;
            if (!prefAddr.isEmpty()) {
                return findByTypeAndAddress(candidates, prefType, prefAddr, prefProd, false);
            }
            return null;
        }

        /* Tier 6: Wired. */
        if (prefCat == CAT_WIRED) {
            if (!prefProd.isEmpty()) {
                DeviceSpec sameType = findBestByTypeAndProduct(candidates, prefType, prefProd, prefAddr);
                if (sameType != null) return sameType;
            }
            for (DeviceSpec d : candidates) {
                if (d.type == prefType) return d;
            }
            return null;
        }

        /* Tier 7: Generic fallback. */
        if (!prefAddr.isEmpty()) {
            DeviceSpec byAddr = findByTypeAndAddress(candidates, prefType, prefAddr, prefProd, true);
            if (byAddr != null) return byAddr;
        }
        if (!prefProd.isEmpty()) {
            return findBestByTypeAndProduct(candidates, prefType, prefProd, prefAddr);
        }
        return null;
    }

    static ResolutionResult resolve(SavedPreference pref, List<DeviceSpec> available, RouteSnapshot snap) {
        RouteSnapshot s = snap != null ? snap : RouteSnapshot.EMPTY;
        List<DeviceSpec> list = available != null ? available : Collections.emptyList();
        DeviceSpec actual = findById(list, s.actualDeviceId);
        boolean hasActive = s.activeStreamCount > 0;

        if (pref == null || pref.isAuto()) {
            return new ResolutionResult(DEVICE_ID_AUTO, STATUS_AUTO, null, actual, hasActive, false);
        }

        DeviceSpec matched = matchDevice(pref, list);
        if (matched != null) {
            boolean overridden = hasActive
                && matched.id > 0
                && !s.reopenPending
                && (s.mismatchCount > 0 || s.fallbackCount > 0);
            return new ResolutionResult(matched.id, STATUS_MATCHED, matched, actual, hasActive, overridden);
        }
        return new ResolutionResult(DEVICE_ID_AUTO, STATUS_FALLBACK_UNPLUGGED, null, actual, hasActive, false);
    }

    /* ---- Label Formatting Helpers ---- */

    static boolean isGenericProductName(String productName, String hostModel) {
        String p = productName != null ? productName.trim() : "";
        if (p.isEmpty()) return true;
        if (p.equalsIgnoreCase("Android")
            || p.equalsIgnoreCase("Speaker")
            || p.equalsIgnoreCase("Built-in Speaker")
            || p.equalsIgnoreCase("USB Audio")) {
            return true;
        }
        String m = hostModel != null ? hostModel.trim() : "";
        return !m.isEmpty() && p.equalsIgnoreCase(m);
    }

    static String formatPrimaryLabel(DeviceSpec d, String categoryLabel, String hostModel) {
        String cat = categoryLabel != null ? categoryLabel.trim() : "";
        if (d == null) return cat;
        if (d.type == TYPE_BUILTIN_SPEAKER || d.type == TYPE_BUILTIN_SPEAKER_SAFE) {
            return cat;
        }
        if (!isGenericProductName(d.productName, hostModel)) {
            return d.productName;
        }
        return cat;
    }

    static String formatShortLabel(DeviceSpec d, String shortCategoryLabel, String hostModel, int maxChars) {
        String label = formatPrimaryLabel(d, shortCategoryLabel, hostModel);
        if (maxChars >= 4 && label.length() > maxChars) {
            int cut = maxChars - 1;
            if (cut > 0 && Character.isHighSurrogate(label.charAt(cut - 1))) {
                cut--;
            }
            while (cut > 0 && Character.isWhitespace(label.charAt(cut - 1))) {
                cut--;
            }
            return label.substring(0, cut) + "\u2026";
        }
        return label;
    }

    static boolean shouldShowCategorySubtitle(DeviceSpec d, String primaryLabel, String categoryLabel) {
        String cat = categoryLabel != null ? categoryLabel.trim() : "";
        if (cat.isEmpty()) return false;
        String pri = primaryLabel != null ? primaryLabel.trim() : "";
        return !cat.equalsIgnoreCase(pri);
    }
}
