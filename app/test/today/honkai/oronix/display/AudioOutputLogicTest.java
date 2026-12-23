package today.honkai.oronix.display;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class AudioOutputLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(int actual, int expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(long actual, long expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(String actual, String expected, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static AudioOutputLogic.DeviceSpec dev(int id, int type, String name, String addr) {
        return new AudioOutputLogic.DeviceSpec(id, type, name, addr, true);
    }

    private static void testCategoriesAndAllowlist() {
        int[] allowed = {
            AudioOutputLogic.TYPE_BUILTIN_SPEAKER,
            AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE,
            AudioOutputLogic.TYPE_HDMI,
            AudioOutputLogic.TYPE_HDMI_ARC,
            AudioOutputLogic.TYPE_HDMI_EARC,
            AudioOutputLogic.TYPE_BLUETOOTH_A2DP,
            AudioOutputLogic.TYPE_BLE_HEADSET,
            AudioOutputLogic.TYPE_BLE_SPEAKER,
            AudioOutputLogic.TYPE_HEARING_AID,
            AudioOutputLogic.TYPE_BLE_HEARING_AID,
            AudioOutputLogic.TYPE_USB_HEADSET,
            AudioOutputLogic.TYPE_USB_DEVICE,
            AudioOutputLogic.TYPE_USB_ACCESSORY,
            AudioOutputLogic.TYPE_WIRED_HEADSET,
            AudioOutputLogic.TYPE_WIRED_HEADPHONES,
            AudioOutputLogic.TYPE_LINE_ANALOG,
            AudioOutputLogic.TYPE_LINE_DIGITAL,
            AudioOutputLogic.TYPE_AUX_LINE,
            AudioOutputLogic.TYPE_DOCK,
            AudioOutputLogic.TYPE_DOCK_ANALOG
        };
        for (int t : allowed) {
            check(AudioOutputLogic.isSupportedOutputType(t), "allowed type=" + t);
            check(AudioOutputLogic.categoryForType(t) != AudioOutputLogic.CAT_OTHER, "allowed not CAT_OTHER type=" + t);
        }

        int[] rejected = {
            AudioOutputLogic.TYPE_UNKNOWN,
            AudioOutputLogic.TYPE_BUILTIN_EARPIECE,
            AudioOutputLogic.TYPE_BLUETOOTH_SCO,
            AudioOutputLogic.TYPE_FM,
            AudioOutputLogic.TYPE_BUILTIN_MIC,
            AudioOutputLogic.TYPE_FM_TUNER,
            AudioOutputLogic.TYPE_TV_TUNER,
            AudioOutputLogic.TYPE_TELEPHONY,
            AudioOutputLogic.TYPE_IP,
            AudioOutputLogic.TYPE_BUS,
            AudioOutputLogic.TYPE_REMOTE_SUBMIX,
            AudioOutputLogic.TYPE_BLE_BROADCAST,
            -1,
            28,
            32,
            999
        };
        for (int t : rejected) {
            check(!AudioOutputLogic.isSupportedOutputType(t), "rejected type=" + t);
            checkEq(AudioOutputLogic.categoryForType(t), AudioOutputLogic.CAT_OTHER, "rejected is CAT_OTHER type=" + t);
        }

        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_BUILTIN_SPEAKER), AudioOutputLogic.CAT_SPEAKER, "speaker cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE), AudioOutputLogic.CAT_SPEAKER, "speaker_safe cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_HDMI), AudioOutputLogic.CAT_HDMI, "hdmi cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_HDMI_EARC), AudioOutputLogic.CAT_HDMI, "hdmi_earc cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_BLUETOOTH_A2DP), AudioOutputLogic.CAT_BLUETOOTH, "a2dp cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_BLE_HEADSET), AudioOutputLogic.CAT_BLUETOOTH, "ble headset cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_BLE_HEARING_AID), AudioOutputLogic.CAT_BLUETOOTH, "ble hearing aid cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_USB_HEADSET), AudioOutputLogic.CAT_USB, "usb headset cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_USB_DEVICE), AudioOutputLogic.CAT_USB, "usb device cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_WIRED_HEADSET), AudioOutputLogic.CAT_WIRED, "wired headset cat");
        checkEq(AudioOutputLogic.categoryForType(AudioOutputLogic.TYPE_DOCK_ANALOG), AudioOutputLogic.CAT_WIRED, "dock analog cat");
    }

    private static void testNormalizationAndStableKeys() {
        checkEq(AudioOutputLogic.normalizeAddress(null), "", "null addr");
        checkEq(AudioOutputLogic.normalizeAddress("   "), "", "blank addr");
        checkEq(AudioOutputLogic.normalizeAddress("0"), "", "zero addr -> empty");
        checkEq(AudioOutputLogic.normalizeAddress("  0  "), "", "padded zero addr -> empty");
        checkEq(AudioOutputLogic.normalizeAddress("  XX:XX:XX:XX:EE:FF  "), "XX:XX:XX:XX:EE:FF", "trimmed anonymized BT addr");
        checkEq(AudioOutputLogic.normalizeAddress("card=1;  \t device=0"), "card=1; device=0", "collapsed ws addr");
        checkEq(AudioOutputLogic.normalizeAddress("a|b|c"), "a/b/c", "pipe replaced in addr");
        checkEq(AudioOutputLogic.normalizeAddress("00:11:22:33:44:55"), "00:11:22:33:44:55", "MAC starting with 0 preserved");

        checkEq(AudioOutputLogic.normalizeProductName(null), "", "null name");
        checkEq(AudioOutputLogic.normalizeProductName("  Sony   WH-1000XM5 \n"), "Sony WH-1000XM5", "collapsed ws name");
        checkEq(AudioOutputLogic.normalizeProductName("DAC | Amp"), "DAC / Amp", "pipe replaced in name");
        checkEq(AudioOutputLogic.normalizeProductName("0"), "0", "productName '0' preserved");

        String k = AudioOutputLogic.buildStableKey(AudioOutputLogic.TYPE_BLUETOOTH_A2DP, " XX:XX:XX:XX:EE:FF ", " Sony | XM5 ");
        checkEq(k, "8|XX:XX:XX:XX:EE:FF|Sony / XM5", "buildStableKey");
        checkEq(AudioOutputLogic.extractAddressFromKey(k), "XX:XX:XX:XX:EE:FF", "extractAddressFromKey");
        checkEq(AudioOutputLogic.extractProductFromKey(k), "Sony / XM5", "extractProductFromKey");

        String kSpeaker = AudioOutputLogic.buildStableKey(AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "0", "OPD2413");
        checkEq(kSpeaker, "2||OPD2413", "speaker stableKey drops addr 0");
        checkEq(AudioOutputLogic.extractAddressFromKey(kSpeaker), "", "speaker extract addr");
        checkEq(AudioOutputLogic.extractProductFromKey(kSpeaker), "OPD2413", "speaker extract prod");

        /* Malformed keys never throw */
        checkEq(AudioOutputLogic.extractAddressFromKey(null), "", "null key addr");
        checkEq(AudioOutputLogic.extractProductFromKey(null), "", "null key prod");
        checkEq(AudioOutputLogic.extractAddressFromKey("garbage"), "", "no-pipe key addr");
        checkEq(AudioOutputLogic.extractProductFromKey("garbage"), "", "no-pipe key prod");
        checkEq(AudioOutputLogic.extractAddressFromKey("8|AA:BB"), "AA:BB", "single-pipe key addr");
        checkEq(AudioOutputLogic.extractProductFromKey("8|AA:BB"), "", "single-pipe key prod");
        checkEq(AudioOutputLogic.extractAddressFromKey("11|0|DAC"), "", "zero addr in key normalized");

        /* DeviceSpec constructor normalization */
        AudioOutputLogic.DeviceSpec sp = new AudioOutputLogic.DeviceSpec(
            2, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "  OPD2413  ", "0", true);
        checkEq(sp.category, AudioOutputLogic.CAT_SPEAKER, "DeviceSpec category");
        checkEq(sp.productName, "OPD2413", "DeviceSpec trimmed productName");
        checkEq(sp.address, "", "DeviceSpec normalized address");
        checkEq(sp.stableKey, "2||OPD2413", "DeviceSpec stableKey");
    }

    private static void testSavedPreferenceFactories() {
        AudioOutputLogic.SavedPreference auto = AudioOutputLogic.SavedPreference.auto();
        check(auto.isAuto(), "auto() isAuto");
        checkEq(auto.mode, AudioOutputLogic.MODE_AUTO, "auto() mode");
        checkEq(auto.deviceKey, "", "auto() key");
        checkEq(auto.deviceType, AudioOutputLogic.TYPE_UNKNOWN, "auto() type");

        check(AudioOutputLogic.SavedPreference.of(null, "8|a|b", 8, "Sony").isAuto(), "null mode -> auto");
        check(AudioOutputLogic.SavedPreference.of("bogus", "8|a|b", 8, "Sony").isAuto(), "bogus mode -> auto");
        check(AudioOutputLogic.SavedPreference.of("auto", "8|a|b", 8, "Sony").isAuto(), "auto mode -> auto");
        check(AudioOutputLogic.SavedPreference.of("device", "   ", 8, "Sony").isAuto(), "blank key -> auto");
        check(AudioOutputLogic.SavedPreference.of("device", null, 8, "Sony").isAuto(), "null key -> auto");

        AudioOutputLogic.SavedPreference valid = AudioOutputLogic.SavedPreference.of(
            " DEVICE ", " 8|AA:BB|Sony ", AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "  Sony  ");
        check(!valid.isAuto(), "valid device pref not auto");
        checkEq(valid.mode, AudioOutputLogic.MODE_DEVICE, "normalized mode");
        checkEq(valid.deviceKey, "8|AA:BB|Sony", "trimmed key");
        checkEq(valid.deviceType, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "type preserved");
        checkEq(valid.deviceLabel, "Sony", "trimmed label");

        /* Type inferred from stableKey if type == 0 */
        AudioOutputLogic.SavedPreference inferred = AudioOutputLogic.SavedPreference.of(
            "device", "11|card=1|FiiO", 0, "FiiO");
        checkEq(inferred.deviceType, AudioOutputLogic.TYPE_USB_DEVICE, "type inferred from key");

        /* forDevice */
        check(AudioOutputLogic.SavedPreference.forDevice(null, "X").isAuto(), "forDevice null -> auto");
        AudioOutputLogic.DeviceSpec sp = dev(2, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0");
        AudioOutputLogic.SavedPreference prefSp = AudioOutputLogic.SavedPreference.forDevice(sp, "Built-in Speaker");
        check(!prefSp.isAuto(), "forDevice speaker not auto");
        checkEq(prefSp.deviceKey, sp.stableKey, "forDevice key");
        checkEq(prefSp.deviceType, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "forDevice type");
        checkEq(prefSp.deviceLabel, "Built-in Speaker", "forDevice uses fallbackLabel when provided");

        AudioOutputLogic.DeviceSpec bt = dev(10, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "WH-1000XM5", "AA:BB");
        AudioOutputLogic.SavedPreference prefBt = AudioOutputLogic.SavedPreference.forDevice(bt, "");
        checkEq(prefBt.deviceLabel, "WH-1000XM5", "forDevice falls back to productName when fallbackLabel empty");
    }

    private static void testFilteringAndSpeakerCollapse() {
        checkEq(AudioOutputLogic.filterAndSortDevices(null).size(), 0, "null list -> empty");
        checkEq(AudioOutputLogic.filterAndSortDevices(Collections.emptyList()).size(), 0, "empty list -> empty");

        List<AudioOutputLogic.DeviceSpec> raw = Arrays.asList(
            null,
            new AudioOutputLogic.DeviceSpec(0, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "BadId0", "", true),
            new AudioOutputLogic.DeviceSpec(-3, AudioOutputLogic.TYPE_HDMI, "NegId", "", true),
            new AudioOutputLogic.DeviceSpec(10, AudioOutputLogic.TYPE_BUILTIN_MIC, "Mic", "", false),
            new AudioOutputLogic.DeviceSpec(11, AudioOutputLogic.TYPE_USB_HEADSET, "UsbMic", "card=1", false),
            dev(12, AudioOutputLogic.TYPE_BLUETOOTH_SCO, "SCO", "AA:BB"),
            dev(13, AudioOutputLogic.TYPE_BUILTIN_EARPIECE, "Earpiece", ""),
            dev(14, AudioOutputLogic.TYPE_TELEPHONY, "Tel", ""),
            dev(15, AudioOutputLogic.TYPE_REMOTE_SUBMIX, "Submix", "0"),
            dev(16, AudioOutputLogic.TYPE_BUS, "Bus", "bus0"),
            dev(17, AudioOutputLogic.TYPE_BLE_BROADCAST, "Auracast", ""),
            dev(18, AudioOutputLogic.TYPE_FM, "FM", ""),
            dev(19, AudioOutputLogic.TYPE_IP, "IP", ""),
            dev(20, AudioOutputLogic.TYPE_UNKNOWN, "Unknown", ""),
            dev(21, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "OPD2413", "0"),
            dev(22, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0"),
            dev(23, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0"),
            dev(22, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "DuplicateId", "0")
        );
        List<AudioOutputLogic.DeviceSpec> out = AudioOutputLogic.filterAndSortDevices(raw);
        checkEq(out.size(), 1, "only single primary speaker survives rejected/non-sink/safe/dup");
        checkEq(out.get(0).id, 22, "smallest BUILTIN_SPEAKER id kept");
        checkEq(out.get(0).type, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "primary speaker type");

        /* SPEAKER_SAFE kept when BUILTIN_SPEAKER absent */
        List<AudioOutputLogic.DeviceSpec> safeOnly = AudioOutputLogic.filterAndSortDevices(Arrays.asList(
            dev(30, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "OPD2413", ""),
            dev(25, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "OPD2413", ""),
            new AudioOutputLogic.DeviceSpec(5, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "NonSinkSpeaker", "", false)
        ));
        checkEq(safeOnly.size(), 1, "single SPEAKER_SAFE kept when no sink BUILTIN_SPEAKER");
        checkEq(safeOnly.get(0).id, 25, "smallest SPEAKER_SAFE id kept");
        checkEq(safeOnly.get(0).type, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "SPEAKER_SAFE type");

        /* Multi-speaker with activeSystemMediaIds prefers uniquely active speaker */
        List<AudioOutputLogic.DeviceSpec> activeSpk = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(
                dev(22, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0"),
                dev(23, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0")),
            Collections.singleton(23));
        checkEq(activeSpk.size(), 1, "multi-speaker collapsed with active set");
        checkEq(activeSpk.get(0).id, 23, "active BUILTIN_SPEAKER preferred over smaller inactive id");
    }

    private static void testBluetoothDedup() {
        /* Dual-mode BT by same normalized address: default prefers A2DP > BLE_HEADSET > BLE_SPEAKER */
        AudioOutputLogic.DeviceSpec ble = dev(101, AudioOutputLogic.TYPE_BLE_HEADSET, "Pixel Buds Pro", "XX:XX:XX:XX:EE:FF");
        AudioOutputLogic.DeviceSpec a2dp = dev(102, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "Pixel Buds Pro", "xx:xx:xx:xx:ee:ff");
        AudioOutputLogic.DeviceSpec bleSpk = dev(103, AudioOutputLogic.TYPE_BLE_SPEAKER, "Pixel Buds Pro", "XX:XX:XX:XX:EE:FF");

        List<AudioOutputLogic.DeviceSpec> noActive = AudioOutputLogic.filterAndSortDevices(Arrays.asList(ble, bleSpk, a2dp));
        checkEq(noActive.size(), 1, "dual-mode BT collapsed by address");
        checkEq(noActive.get(0).id, 102, "A2DP preferred without activeSystemMediaIds");

        /* With activeSystemMediaIds containing exactly BLE headset -> picks BLE! */
        Set<Integer> activeBle = new HashSet<>(Collections.singletonList(101));
        List<AudioOutputLogic.DeviceSpec> withActive = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(a2dp, ble, bleSpk), activeBle);
        checkEq(withActive.size(), 1, "dual-mode BT collapsed with active set");
        checkEq(withActive.get(0).id, 101, "active BLE_HEADSET beats inactive A2DP");

        /* If BOTH are in activeSystemMediaIds (ambiguous), fall back to type priority */
        Set<Integer> activeBoth = new HashSet<>(Arrays.asList(101, 102));
        List<AudioOutputLogic.DeviceSpec> withBothActive = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(ble, a2dp), activeBoth);
        checkEq(withBothActive.size(), 1, "dual-mode BT collapsed when both active");
        checkEq(withBothActive.get(0).id, 102, "A2DP wins tie when multiple active");

        /* Dual-mode BT with empty addresses deduped by case-insensitive productName */
        AudioOutputLogic.DeviceSpec ha = dev(201, AudioOutputLogic.TYPE_BLE_HEARING_AID, "My Buds", "");
        AudioOutputLogic.DeviceSpec bleH = dev(202, AudioOutputLogic.TYPE_BLE_HEADSET, "my buds", "0");
        List<AudioOutputLogic.DeviceSpec> byName = AudioOutputLogic.filterAndSortDevices(Arrays.asList(ha, bleH));
        checkEq(byName.size(), 1, "BT deduped by case-insensitive productName when both addresses empty");
        checkEq(byName.get(0).id, 202, "BLE_HEADSET > BLE_HEARING_AID");

        /* Two distinct BT headsets with different addresses are both kept */
        AudioOutputLogic.DeviceSpec bt1 = dev(301, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "Sony XM5", "11:22:33:44:55:66");
        AudioOutputLogic.DeviceSpec bt2 = dev(302, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "Sony XM5", "AA:BB:CC:DD:EE:FF");
        List<AudioOutputLogic.DeviceSpec> twoBt = AudioOutputLogic.filterAndSortDevices(Arrays.asList(bt1, bt2));
        checkEq(twoBt.size(), 2, "two distinct BT devices with different addresses kept");
    }

    private static void testUsbHdmiWiredDedupAndMultiDac() {
        /* USB same address: USB_HEADSET > USB_DEVICE > USB_ACCESSORY */
        AudioOutputLogic.DeviceSpec uAcc = dev(10, AudioOutputLogic.TYPE_USB_ACCESSORY, "HyperX", "card=1;device=0");
        AudioOutputLogic.DeviceSpec uDev = dev(11, AudioOutputLogic.TYPE_USB_DEVICE, "HyperX", "card=1;device=0");
        AudioOutputLogic.DeviceSpec uHst = dev(12, AudioOutputLogic.TYPE_USB_HEADSET, "HyperX", "card=1;device=0");
        /* Second distinct USB DAC on card=2 */
        AudioOutputLogic.DeviceSpec dac2 = dev(13, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "card=2;device=0");
        /* Third distinct USB DAC with empty address & distinct name */
        AudioOutputLogic.DeviceSpec dac3 = dev(14, AudioOutputLogic.TYPE_USB_DEVICE, "Moondrop Dawn", "");

        List<AudioOutputLogic.DeviceSpec> usbOut = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(uAcc, uDev, uHst, dac2, dac3));
        checkEq(usbOut.size(), 3, "same-addr USB collapsed, distinct DACs preserved");
        checkEq(usbOut.get(0).id, 12, "USB_HEADSET beats USB_DEVICE/USB_ACCESSORY on same address & sorts first");
        checkEq(usbOut.get(1).id, 13, "FiiO K3 sorted before Moondrop Dawn");
        checkEq(usbOut.get(2).id, 14, "Moondrop Dawn preserved");

        /* HDMI same address: HDMI > HDMI_EARC > HDMI_ARC, while distinct HDMI kept */
        AudioOutputLogic.DeviceSpec hArc = dev(20, AudioOutputLogic.TYPE_HDMI_ARC, "LG C2", "hdmi0");
        AudioOutputLogic.DeviceSpec hEarc = dev(21, AudioOutputLogic.TYPE_HDMI_EARC, "LG C2", "hdmi0");
        AudioOutputLogic.DeviceSpec hStd = dev(22, AudioOutputLogic.TYPE_HDMI, "LG C2", "hdmi0");
        AudioOutputLogic.DeviceSpec hOther = dev(23, AudioOutputLogic.TYPE_HDMI, "Dell U2723QE", "hdmi1");
        List<AudioOutputLogic.DeviceSpec> hdmiOut = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(hArc, hEarc, hStd, hOther));
        checkEq(hdmiOut.size(), 2, "same-addr HDMI collapsed, distinct display kept");
        checkEq(hdmiOut.get(0).id, 23, "Dell U2723QE sorted before LG C2");
        checkEq(hdmiOut.get(1).id, 22, "HDMI wins over HDMI_EARC and HDMI_ARC on hdmi0");

        /* Wired same address: WIRED_HEADSET > WIRED_HEADPHONES > LINE_ANALOG > ... > DOCK_ANALOG */
        AudioOutputLogic.DeviceSpec dockA = dev(30, AudioOutputLogic.TYPE_DOCK_ANALOG, "Jack", "jack0");
        AudioOutputLogic.DeviceSpec hp = dev(31, AudioOutputLogic.TYPE_WIRED_HEADPHONES, "Jack", "jack0");
        AudioOutputLogic.DeviceSpec hs = dev(32, AudioOutputLogic.TYPE_WIRED_HEADSET, "Jack", "jack0");
        List<AudioOutputLogic.DeviceSpec> wiredOut = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(dockA, hp, hs));
        checkEq(wiredOut.size(), 1, "same-addr wired collapsed");
        checkEq(wiredOut.get(0).id, 32, "WIRED_HEADSET wins on same address");

        /* Identical stableKey with different IDs deduplicates deterministically (active or smallest id) */
        AudioOutputLogic.DeviceSpec dupKeyA = dev(41, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "");
        AudioOutputLogic.DeviceSpec dupKeyB = dev(40, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "");
        List<AudioOutputLogic.DeviceSpec> dupKeyOut = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(dupKeyA, dupKeyB));
        checkEq(dupKeyOut.size(), 1, "identical stableKey collapsed");
        checkEq(dupKeyOut.get(0).id, 40, "smallest id wins on identical stableKey");
        List<AudioOutputLogic.DeviceSpec> dupKeyActive = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(dupKeyA, dupKeyB), Collections.singleton(41));
        checkEq(dupKeyActive.size(), 1, "identical stableKey collapsed with active");
        checkEq(dupKeyActive.get(0).id, 41, "active id wins on identical stableKey");
    }

    private static void testDeterministicSortOrder() {
        AudioOutputLogic.DeviceSpec wired = dev(50, AudioOutputLogic.TYPE_WIRED_HEADPHONES, "3.5mm", "");
        AudioOutputLogic.DeviceSpec usb = dev(40, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO", "card=1");
        AudioOutputLogic.DeviceSpec bt = dev(30, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "Sony", "AA:BB");
        AudioOutputLogic.DeviceSpec hdmi = dev(20, AudioOutputLogic.TYPE_HDMI, "Monitor", "hdmi0");
        AudioOutputLogic.DeviceSpec spk = dev(10, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0");

        List<AudioOutputLogic.DeviceSpec> forward = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(wired, usb, bt, hdmi, spk));
        List<AudioOutputLogic.DeviceSpec> reverse = AudioOutputLogic.filterAndSortDevices(
            Arrays.asList(spk, hdmi, bt, usb, wired));

        checkEq(forward.size(), 5, "all 5 categories present");
        int[] expectedIds = {10, 20, 30, 40, 50};
        for (int i = 0; i < expectedIds.length; i++) {
            checkEq(forward.get(i).id, expectedIds[i], "sort order [" + i + "] forward");
            checkEq(reverse.get(i).id, expectedIds[i], "sort order [" + i + "] reverse");
        }
    }

    private static void testRouteSnapshotPacking() {
        checkEq(AudioOutputLogic.RouteSnapshot.pack(0, 0, 0, 0, false, false), 0L, "pack empty == 0");
        AudioOutputLogic.RouteSnapshot uEmpty = AudioOutputLogic.RouteSnapshot.unpack(0L);
        check(uEmpty == AudioOutputLogic.RouteSnapshot.EMPTY, "unpack(0) returns EMPTY");

        /* Normal values round-trip + exact bit-layout verification */
        long pExact = AudioOutputLogic.RouteSnapshot.pack(0x12345678, 0x11, 0x22, 0x33, true, true);
        checkEq(pExact, 0x0333221112345678L, "exact frozen 64-bit layout");
        long p1 = AudioOutputLogic.RouteSnapshot.pack(42, 3, 1, 2, true, false);
        AudioOutputLogic.RouteSnapshot s1 = AudioOutputLogic.RouteSnapshot.unpack(p1);
        checkEq(s1.actualDeviceId, 42, "s1 actualDeviceId");
        checkEq(s1.activeStreamCount, 3, "s1 activeStreamCount");
        checkEq(s1.mismatchCount, 1, "s1 mismatchCount");
        checkEq(s1.fallbackCount, 2, "s1 fallbackCount");
        check(s1.mixedActual, "s1 mixedActual");
        check(!s1.reopenPending, "s1 reopenPending");

        /* High-bit actualDeviceId (bit 31 set, negative signed int) -> ZERO sign extension into upper fields! */
        int highBitId = 0x80001234;
        long pHigh = AudioOutputLogic.RouteSnapshot.pack(highBitId, 0, 0, 0, false, true);
        AudioOutputLogic.RouteSnapshot sHigh = AudioOutputLogic.RouteSnapshot.unpack(pHigh);
        checkEq(sHigh.actualDeviceId, highBitId, "high-bit actualDeviceId preserved");
        checkEq(sHigh.activeStreamCount, 0, "high-bit id did not corrupt activeStreamCount");
        checkEq(sHigh.mismatchCount, 0, "high-bit id did not corrupt mismatchCount");
        checkEq(sHigh.fallbackCount, 0, "high-bit id did not corrupt fallbackCount");
        check(!sHigh.mixedActual, "high-bit id mixedActual false");
        check(sHigh.reopenPending, "high-bit id reopenPending true");

        /* Max counts (255) & both flags & -1 actualDeviceId (all 32 bits set) */
        long pMax = AudioOutputLogic.RouteSnapshot.pack(-1, 255, 255, 255, true, true);
        AudioOutputLogic.RouteSnapshot sMax = AudioOutputLogic.RouteSnapshot.unpack(pMax);
        checkEq(sMax.actualDeviceId, -1, "all-1s actualDeviceId");
        checkEq(sMax.activeStreamCount, 255, "max activeStreamCount");
        checkEq(sMax.mismatchCount, 255, "max mismatchCount");
        checkEq(sMax.fallbackCount, 255, "max fallbackCount");
        check(sMax.mixedActual, "max mixedActual");
        check(sMax.reopenPending, "max reopenPending");

        /* Out-of-range counts clamp to [0, 255] instead of wrapping to 0 */
        long pClamp = AudioOutputLogic.RouteSnapshot.pack(7, 256, -5, 999, false, false);
        AudioOutputLogic.RouteSnapshot sClamp = AudioOutputLogic.RouteSnapshot.unpack(pClamp);
        checkEq(sClamp.actualDeviceId, 7, "clamped actualDeviceId");
        checkEq(sClamp.activeStreamCount, 255, "256 clamps to 255 (never wraps to 0)");
        checkEq(sClamp.mismatchCount, 0, "negative count clamps to 0");
        checkEq(sClamp.fallbackCount, 255, "999 clamps to 255");

        /* Unpacking with bit 63 set (negative packed long) uses unsigned shift */
        long negPacked = (0x83L << 56) | (5L << 48) | (4L << 40) | (3L << 32) | 0xCAFEBABEL;
        AudioOutputLogic.RouteSnapshot sNeg = AudioOutputLogic.RouteSnapshot.unpack(negPacked);
        checkEq(sNeg.actualDeviceId, 0xCAFEBABE, "negPacked actualDeviceId");
        checkEq(sNeg.activeStreamCount, 3, "negPacked active");
        checkEq(sNeg.mismatchCount, 4, "negPacked mismatch");
        checkEq(sNeg.fallbackCount, 5, "negPacked fallback");
        check(sNeg.mixedActual, "negPacked mixedActual bit 0");
        check(sNeg.reopenPending, "negPacked reopenPending bit 1");
    }

    private static void testResolveTiersAndFallback() {
        AudioOutputLogic.DeviceSpec spk = dev(1, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0");
        AudioOutputLogic.DeviceSpec hdmi = dev(2, AudioOutputLogic.TYPE_HDMI, "LG OLED", "hdmi0");
        AudioOutputLogic.DeviceSpec bt = dev(3, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "WH-1000XM5", "XX:XX:XX:XX:EE:FF");
        AudioOutputLogic.DeviceSpec usb = dev(4, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "card=1;device=0");
        AudioOutputLogic.DeviceSpec wired = dev(5, AudioOutputLogic.TYPE_WIRED_HEADPHONES, "OPD2413", "");
        List<AudioOutputLogic.DeviceSpec> all = Arrays.asList(spk, hdmi, bt, usb, wired);

        /* Auto mode (null pref or auto pref) */
        AudioOutputLogic.RouteSnapshot activeOnHdmi = new AudioOutputLogic.RouteSnapshot(2, 1, 1, 0, false, false);
        AudioOutputLogic.ResolutionResult rNull = AudioOutputLogic.resolve(null, all, activeOnHdmi);
        checkEq(rNull.targetDeviceId, 0, "null pref -> target 0");
        checkEq(rNull.status, AudioOutputLogic.STATUS_AUTO, "null pref -> STATUS_AUTO");
        check(rNull.matchedDevice == null, "null pref -> matchedDevice null");
        check(rNull.actualDevice == hdmi, "actualDevice resolved from snapshot");
        check(rNull.hasActiveStreams, "hasActiveStreams true");
        check(!rNull.routeOverridden, "Auto never routeOverridden");

        AudioOutputLogic.ResolutionResult rAuto = AudioOutputLogic.resolve(
            AudioOutputLogic.SavedPreference.auto(), all, null);
        checkEq(rAuto.status, AudioOutputLogic.STATUS_AUTO, "auto pref -> STATUS_AUTO");
        check(!rAuto.hasActiveStreams, "null snap -> idle");
        check(rAuto.actualDevice == null, "null snap -> actualDevice null");

        /* Tier 1: Exact stableKey match */
        AudioOutputLogic.SavedPreference prefBt = AudioOutputLogic.SavedPreference.forDevice(bt, "WH-1000XM5");
        AudioOutputLogic.ResolutionResult rExact = AudioOutputLogic.resolve(prefBt, all, AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rExact.status, AudioOutputLogic.STATUS_MATCHED, "exact key matched");
        checkEq(rExact.targetDeviceId, 3, "exact key targetId");
        check(rExact.matchedDevice == bt, "exact key matchedDevice");

        /* Tier 2: Speaker across model name change and SAFE <-> primary */
        AudioOutputLogic.SavedPreference prefOldSpk = AudioOutputLogic.SavedPreference.of(
            AudioOutputLogic.MODE_DEVICE, "24||OldTabletModel", AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "Speaker");
        AudioOutputLogic.ResolutionResult rSpk = AudioOutputLogic.resolve(prefOldSpk, all, AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rSpk.status, AudioOutputLogic.STATUS_MATCHED, "speaker matches across model change & SAFE->PRIMARY");
        checkEq(rSpk.targetDeviceId, 1, "speaker id");

        AudioOutputLogic.DeviceSpec spkSafe = dev(9, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "NewModel", "");
        AudioOutputLogic.SavedPreference prefPrimarySpk = AudioOutputLogic.SavedPreference.forDevice(spk, "Speaker");
        AudioOutputLogic.ResolutionResult rSpkSafe = AudioOutputLogic.resolve(
            prefPrimarySpk, Collections.singletonList(spkSafe), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rSpkSafe.status, AudioOutputLogic.STATUS_MATCHED, "primary speaker falls back to SPEAKER_SAFE");
        checkEq(rSpkSafe.targetDeviceId, 9, "SPEAKER_SAFE id");

        /* Tier 3: BT across rename, anonymized address, and A2DP <-> BLE switch */
        AudioOutputLogic.DeviceSpec btRenamedBle = dev(33, AudioOutputLogic.TYPE_BLE_HEADSET, "My Renamed Sony", "XX:XX:XX:XX:EE:FF");
        AudioOutputLogic.ResolutionResult rBtAddr = AudioOutputLogic.resolve(
            prefBt, Arrays.asList(spk, btRenamedBle), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rBtAddr.status, AudioOutputLogic.STATUS_MATCHED, "BT matched by anonymized address across rename & A2DP->BLE");
        checkEq(rBtAddr.targetDeviceId, 33, "BT new id");

        AudioOutputLogic.DeviceSpec btNewAddrBle = dev(34, AudioOutputLogic.TYPE_BLE_SPEAKER, "wh-1000xm5", "XX:XX:XX:XX:11:22");
        AudioOutputLogic.ResolutionResult rBtName = AudioOutputLogic.resolve(
            prefBt, Arrays.asList(spk, btNewAddrBle), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rBtName.status, AudioOutputLogic.STATUS_MATCHED, "BT matched by case-insensitive productName across address change & BLE");
        checkEq(rBtName.targetDeviceId, 34, "BT name-matched id");

        /* Tier 4: USB across ALSA card shift + 2 identical DAC tie-break + USB_DEVICE <-> USB_HEADSET */
        AudioOutputLogic.SavedPreference prefUsb = AudioOutputLogic.SavedPreference.forDevice(usb, "FiiO K3");
        AudioOutputLogic.DeviceSpec usbShifted = dev(44, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "card=3;device=0");
        AudioOutputLogic.ResolutionResult rUsbShift = AudioOutputLogic.resolve(
            prefUsb, Arrays.asList(spk, usbShifted), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rUsbShift.status, AudioOutputLogic.STATUS_MATCHED, "USB survives ALSA card shift");
        checkEq(rUsbShift.targetDeviceId, 44, "shifted USB id");

        AudioOutputLogic.DeviceSpec usbAsHeadset = dev(45, AudioOutputLogic.TYPE_USB_HEADSET, "fiio k3", "card=4;device=0");
        AudioOutputLogic.ResolutionResult rUsbCat = AudioOutputLogic.resolve(
            prefUsb, Arrays.asList(spk, usbAsHeadset), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rUsbCat.status, AudioOutputLogic.STATUS_MATCHED, "USB matches across CAT_USB type change");
        checkEq(rUsbCat.targetDeviceId, 45, "CAT_USB matched id");

        /* Two identical USB DACs: tie-break by matching address */
        AudioOutputLogic.SavedPreference prefDac2Case = AudioOutputLogic.SavedPreference.of(
            AudioOutputLogic.MODE_DEVICE, "11|card=2;device=0|usb audio dac", AudioOutputLogic.TYPE_USB_DEVICE, "USB Audio DAC");
        AudioOutputLogic.DeviceSpec identical1 = dev(51, AudioOutputLogic.TYPE_USB_DEVICE, "USB Audio DAC", "card=1;device=0");
        AudioOutputLogic.DeviceSpec identical2 = dev(52, AudioOutputLogic.TYPE_USB_DEVICE, "USB Audio DAC", "card=2;device=0");
        AudioOutputLogic.ResolutionResult rTie = AudioOutputLogic.resolve(
            prefDac2Case, Arrays.asList(identical1, identical2), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rTie.status, AudioOutputLogic.STATUS_MATCHED, "identical DAC tie-break matched");
        checkEq(rTie.targetDeviceId, 52, "identical DAC tie-break selects card=2;device=0");

        /* Different USB DAC reusing ALSA card=1;device=0 must NOT falsely match FiiO K3 */
        AudioOutputLogic.DeviceSpec otherDacSameCard = dev(53, AudioOutputLogic.TYPE_USB_DEVICE, "Schiit Modi", "card=1;device=0");
        AudioOutputLogic.ResolutionResult rOtherDac = AudioOutputLogic.resolve(
            prefUsb, Arrays.asList(spk, otherDacSameCard), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rOtherDac.status, AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED, "different DAC on same ALSA card does not false-match");

        /* Tier 5: HDMI across port shift and ARC/eARC, and ambiguity when 2 displays connected */
        AudioOutputLogic.SavedPreference prefHdmi = AudioOutputLogic.SavedPreference.forDevice(hdmi, "LG OLED");
        AudioOutputLogic.DeviceSpec hdmiPortShift = dev(61, AudioOutputLogic.TYPE_HDMI, "USB-C DP", "hdmi2");
        AudioOutputLogic.ResolutionResult rHdmiShift = AudioOutputLogic.resolve(
            prefHdmi, Arrays.asList(spk, hdmiPortShift), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rHdmiShift.status, AudioOutputLogic.STATUS_MATCHED, "single HDMI matches across adapter port/name shift");
        checkEq(rHdmiShift.targetDeviceId, 61, "HDMI port shift id");

        AudioOutputLogic.DeviceSpec hdmiEarcOnly = dev(62, AudioOutputLogic.TYPE_HDMI_EARC, "Soundbar", "earc0");
        AudioOutputLogic.ResolutionResult rHdmiCat = AudioOutputLogic.resolve(
            prefHdmi, Arrays.asList(spk, hdmiEarcOnly), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rHdmiCat.status, AudioOutputLogic.STATUS_MATCHED, "single CAT_HDMI matches HDMI -> HDMI_EARC");
        checkEq(rHdmiCat.targetDeviceId, 62, "HDMI_EARC id");

        AudioOutputLogic.DeviceSpec hdmiA = dev(63, AudioOutputLogic.TYPE_HDMI, "Monitor A", "hdmi1");
        AudioOutputLogic.DeviceSpec hdmiB = dev(64, AudioOutputLogic.TYPE_HDMI, "Monitor B", "hdmi2");
        AudioOutputLogic.ResolutionResult rHdmiAmbig = AudioOutputLogic.resolve(
            prefHdmi, Arrays.asList(spk, hdmiA, hdmiB), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rHdmiAmbig.status, AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED, "2 unrelated HDMI displays -> fallback");

        /* HDMI Tier 5a: 2 displays connected, matches by same type + case-insensitive productName */
        AudioOutputLogic.DeviceSpec hdmiLgMoved = dev(65, AudioOutputLogic.TYPE_HDMI, "lg oled", "hdmi9");
        AudioOutputLogic.ResolutionResult rHdmiNamed = AudioOutputLogic.resolve(
            prefHdmi, Arrays.asList(spk, hdmiA, hdmiLgMoved), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rHdmiNamed.status, AudioOutputLogic.STATUS_MATCHED, "2 HDMI displays match named LG OLED");
        checkEq(rHdmiNamed.targetDeviceId, 65, "named HDMI matched id");

        /* HDMI Tier 5a cross-type: saved TYPE_HDMI "LG OLED" prefers TYPE_HDMI_EARC "LG OLED" over unrelated TYPE_HDMI "Monitor A" */
        AudioOutputLogic.DeviceSpec hdmiLgEarc = dev(66, AudioOutputLogic.TYPE_HDMI_EARC, "LG OLED", "earc0");
        AudioOutputLogic.ResolutionResult rHdmiCrossType = AudioOutputLogic.resolve(
            prefHdmi, Arrays.asList(spk, hdmiA, hdmiLgEarc), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rHdmiCrossType.status, AudioOutputLogic.STATUS_MATCHED, "HDMI cross-type productName match");
        checkEq(rHdmiCrossType.targetDeviceId, 66, "prefers LG OLED eARC over unrelated Monitor A");

        /* Tier 6: Wired matches same type even with different generic name, but not different wired type */
        AudioOutputLogic.SavedPreference prefWired = AudioOutputLogic.SavedPreference.forDevice(wired, "Wired Headphones");
        AudioOutputLogic.DeviceSpec wiredReplugged = dev(71, AudioOutputLogic.TYPE_WIRED_HEADPHONES, "NewJackName", "");
        AudioOutputLogic.ResolutionResult rWired = AudioOutputLogic.resolve(
            prefWired, Arrays.asList(spk, wiredReplugged), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rWired.status, AudioOutputLogic.STATUS_MATCHED, "wired matches same type across name change");
        checkEq(rWired.targetDeviceId, 71, "wired replugged id");

        AudioOutputLogic.DeviceSpec wiredHeadsetOther = dev(72, AudioOutputLogic.TYPE_WIRED_HEADSET, "MicHeadset", "");
        checkEq(AudioOutputLogic.resolve(prefWired, Arrays.asList(spk, wiredHeadsetOther),
            AudioOutputLogic.RouteSnapshot.EMPTY).status,
            AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED, "wired headphones does not match wired headset");

        /* Tier 7: Generic fallback for CAT_OTHER (by address, then by productName) */
        AudioOutputLogic.SavedPreference prefOther = AudioOutputLogic.SavedPreference.of(
            AudioOutputLogic.MODE_DEVICE, "99|bus0|CustomAudio", 99, "CustomAudio");
        AudioOutputLogic.DeviceSpec otherByAddr = dev(81, 99, "RenamedCustom", "bus0");
        checkEq(AudioOutputLogic.resolve(prefOther, Collections.singletonList(otherByAddr),
            AudioOutputLogic.RouteSnapshot.EMPTY).targetDeviceId, 81, "Tier 7 generic fallback by address");
        AudioOutputLogic.DeviceSpec otherByName = dev(82, 99, "customaudio", "bus9");
        checkEq(AudioOutputLogic.resolve(prefOther, Collections.singletonList(otherByName),
            AudioOutputLogic.RouteSnapshot.EMPTY).targetDeviceId, 82, "Tier 7 generic fallback by productName");

        /* findById helper */
        check(AudioOutputLogic.findById(all, 3) == bt, "findById hit");
        check(AudioOutputLogic.findById(all, 999) == null, "findById miss");
        check(AudioOutputLogic.findById(all, 0) == null, "findById id<=0 -> null");
        check(AudioOutputLogic.findById(null, 1) == null, "findById null list -> null");

        /* Unplug -> STATUS_FALLBACK_UNPLUGGED, then reconnect -> auto-reclaim with new id! */
        AudioOutputLogic.ResolutionResult rUnplugged = AudioOutputLogic.resolve(
            prefBt, Arrays.asList(spk, hdmi), activeOnHdmi);
        checkEq(rUnplugged.status, AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED, "unplugged -> FALLBACK_UNPLUGGED");
        checkEq(rUnplugged.targetDeviceId, AudioOutputLogic.DEVICE_ID_AUTO, "unplugged -> target 0 (Auto)");
        check(rUnplugged.matchedDevice == null, "unplugged -> matchedDevice null");
        check(rUnplugged.actualDevice == hdmi, "unplugged still reports actualDevice");
        check(!rUnplugged.routeOverridden, "unplugged never routeOverridden");

        AudioOutputLogic.DeviceSpec btReconnected = dev(99, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "WH-1000XM5", "XX:XX:XX:XX:EE:FF");
        AudioOutputLogic.ResolutionResult rReclaimed = AudioOutputLogic.resolve(
            prefBt, Arrays.asList(spk, hdmi, btReconnected), AudioOutputLogic.RouteSnapshot.EMPTY);
        checkEq(rReclaimed.status, AudioOutputLogic.STATUS_MATCHED, "reconnect auto-reclaims saved preference");
        checkEq(rReclaimed.targetDeviceId, 99, "reclaimed new device id");
    }

    private static void testRouteOverriddenLogic() {
        AudioOutputLogic.DeviceSpec spk = dev(1, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0");
        AudioOutputLogic.DeviceSpec hdmi = dev(2, AudioOutputLogic.TYPE_HDMI, "LG OLED", "hdmi0");
        List<AudioOutputLogic.DeviceSpec> list = Arrays.asList(spk, hdmi);
        AudioOutputLogic.SavedPreference prefSpk = AudioOutputLogic.SavedPreference.forDevice(spk, "Built-in Speaker");

        /* Active + mismatch + not reopenPending -> overridden */
        AudioOutputLogic.RouteSnapshot sMismatch = new AudioOutputLogic.RouteSnapshot(2, 1, 1, 0, false, false);
        AudioOutputLogic.ResolutionResult r1 = AudioOutputLogic.resolve(prefSpk, list, sMismatch);
        check(r1.routeOverridden, "active + mismatch + !reopenPending -> routeOverridden");
        check(r1.actualDevice == hdmi, "actualDevice is HDMI");

        /* Active + fallback + not reopenPending -> overridden */
        AudioOutputLogic.RouteSnapshot sFallback = new AudioOutputLogic.RouteSnapshot(2, 2, 0, 1, false, false);
        check(AudioOutputLogic.resolve(prefSpk, list, sFallback).routeOverridden,
            "active + fallback + !reopenPending -> routeOverridden");

        /* Active + clean match (mismatch==0 && fallback==0) -> NOT overridden */
        AudioOutputLogic.RouteSnapshot sClean = new AudioOutputLogic.RouteSnapshot(1, 2, 0, 0, false, false);
        check(!AudioOutputLogic.resolve(prefSpk, list, sClean).routeOverridden,
            "active + clean match -> !routeOverridden");

        /* Active + mismatch + reopenPending -> NOT overridden (transition in flight) */
        AudioOutputLogic.RouteSnapshot sPending = new AudioOutputLogic.RouteSnapshot(2, 1, 1, 1, false, true);
        check(!AudioOutputLogic.resolve(prefSpk, list, sPending).routeOverridden,
            "reopenPending suppresses routeOverridden");

        /* Idle (activeStreamCount == 0) + mismatch -> NOT overridden */
        AudioOutputLogic.RouteSnapshot sIdle = new AudioOutputLogic.RouteSnapshot(2, 0, 1, 1, false, false);
        check(!AudioOutputLogic.resolve(prefSpk, list, sIdle).routeOverridden,
            "idle suppresses routeOverridden");

        /* Auto mode + active + mismatch -> NOT overridden */
        check(!AudioOutputLogic.resolve(AudioOutputLogic.SavedPreference.auto(), list, sMismatch).routeOverridden,
            "Auto suppresses routeOverridden");
    }

    private static void testLabelFormatting() {
        check(AudioOutputLogic.isGenericProductName(null, "OPD2413"), "null generic");
        check(AudioOutputLogic.isGenericProductName("   ", "OPD2413"), "blank generic");
        check(AudioOutputLogic.isGenericProductName("Android", "OPD2413"), "Android generic");
        check(AudioOutputLogic.isGenericProductName("speaker", "OPD2413"), "speaker generic");
        check(AudioOutputLogic.isGenericProductName("Built-in Speaker", "OPD2413"), "Built-in Speaker generic");
        check(AudioOutputLogic.isGenericProductName("USB Audio", "OPD2413"), "USB Audio generic");
        check(AudioOutputLogic.isGenericProductName("OPD2413", "OPD2413"), "hostModel generic");
        check(AudioOutputLogic.isGenericProductName("opd2413", " OPD2413 "), "hostModel case-insensitive generic");
        check(!AudioOutputLogic.isGenericProductName("WH-1000XM5", "OPD2413"), "real BT name not generic");
        check(!AudioOutputLogic.isGenericProductName("FiiO K3", null), "real USB name with null hostModel");

        /* Speaker ALWAYS uses categoryLabel even if productName != hostModel */
        AudioOutputLogic.DeviceSpec spkModel = dev(1, AudioOutputLogic.TYPE_BUILTIN_SPEAKER, "OPD2413", "0");
        AudioOutputLogic.DeviceSpec spkCustom = dev(2, AudioOutputLogic.TYPE_BUILTIN_SPEAKER_SAFE, "Qualcomm Audio", "0");
        checkEq(AudioOutputLogic.formatPrimaryLabel(spkModel, "Built-in Speaker", "OPD2413"),
            "Built-in Speaker", "speaker suppresses Build.MODEL");
        checkEq(AudioOutputLogic.formatPrimaryLabel(spkCustom, "Built-in Speaker", "OPD2413"),
            "Built-in Speaker", "speaker_safe always uses categoryLabel");

        /* Generic HDMI (hostModel or blank) -> categoryLabel; named HDMI -> productName */
        AudioOutputLogic.DeviceSpec hdmiGeneric = dev(3, AudioOutputLogic.TYPE_HDMI, "OPD2413", "hdmi0");
        AudioOutputLogic.DeviceSpec hdmiNamed = dev(4, AudioOutputLogic.TYPE_HDMI, "LG OLED C2", "hdmi1");
        checkEq(AudioOutputLogic.formatPrimaryLabel(hdmiGeneric, "HDMI", "OPD2413"), "HDMI", "generic HDMI -> category");
        checkEq(AudioOutputLogic.formatPrimaryLabel(hdmiNamed, "HDMI", "OPD2413"), "LG OLED C2", "named HDMI -> productName");

        /* Meaningful BT & USB names */
        AudioOutputLogic.DeviceSpec bt = dev(5, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "Sony WH-1000XM5", "AA:BB");
        AudioOutputLogic.DeviceSpec usbGeneric = dev(6, AudioOutputLogic.TYPE_USB_DEVICE, "USB Audio", "card=1");
        AudioOutputLogic.DeviceSpec usbNamed = dev(7, AudioOutputLogic.TYPE_USB_DEVICE, "FiiO K3", "card=2");
        checkEq(AudioOutputLogic.formatPrimaryLabel(bt, "Bluetooth", "OPD2413"), "Sony WH-1000XM5", "BT name");
        checkEq(AudioOutputLogic.formatPrimaryLabel(usbGeneric, "USB Audio", "OPD2413"), "USB Audio", "generic USB -> category");
        checkEq(AudioOutputLogic.formatPrimaryLabel(usbNamed, "USB Audio", "OPD2413"), "FiiO K3", "named USB -> productName");

        /* formatShortLabel ellipsis truncation */
        checkEq(AudioOutputLogic.formatShortLabel(bt, "BT", "OPD2413", 10), "Sony WH-1\u2026", "truncate to 10 chars with ellipsis");
        checkEq(AudioOutputLogic.formatShortLabel(bt, "BT", "OPD2413", 6), "Sony\u2026", "trims trailing space before ellipsis");
        checkEq(AudioOutputLogic.formatShortLabel(bt, "BT", "OPD2413", 20), "Sony WH-1000XM5", "no truncation when fits");
        checkEq(AudioOutputLogic.formatShortLabel(bt, "BT", "OPD2413", 3), "Sony WH-1000XM5", "no truncation when maxChars < 4");
        checkEq(AudioOutputLogic.formatShortLabel(spkModel, "Speaker", "OPD2413", 12), "Speaker", "speaker short label");
        AudioOutputLogic.DeviceSpec btEmoji = dev(8, AudioOutputLogic.TYPE_BLUETOOTH_A2DP, "ABCD\uD83C\uDFA7Headset", "CC:DD");
        String truncEmoji = AudioOutputLogic.formatShortLabel(btEmoji, "BT", "OPD2413", 6);
        checkEq(truncEmoji, "ABCD\u2026", "surrogate pair not split during truncation");

        /* shouldShowCategorySubtitle */
        check(!AudioOutputLogic.shouldShowCategorySubtitle(spkModel, "Built-in Speaker", "Built-in Speaker"),
            "no subtitle when primary equals category");
        check(!AudioOutputLogic.shouldShowCategorySubtitle(hdmiGeneric, "hdmi", "HDMI"),
            "no subtitle case-insensitive match");
        check(!AudioOutputLogic.shouldShowCategorySubtitle(bt, "Sony WH-1000XM5", ""),
            "no subtitle when category blank");
        check(AudioOutputLogic.shouldShowCategorySubtitle(bt, "Sony WH-1000XM5", "Bluetooth"),
            "show subtitle when primary differs from category");
        check(AudioOutputLogic.shouldShowCategorySubtitle(hdmiNamed, "LG OLED C2", "HDMI"),
            "show subtitle for named HDMI");
    }

    public static void main(String[] args) {
        testCategoriesAndAllowlist();
        testNormalizationAndStableKeys();
        testSavedPreferenceFactories();
        testFilteringAndSpeakerCollapse();
        testBluetoothDedup();
        testUsbHdmiWiredDedupAndMultiDac();
        testDeterministicSortOrder();
        testRouteSnapshotPacking();
        testResolveTiersAndFallback();
        testRouteOverriddenLogic();
        testLabelFormatting();
        System.out.println("AudioOutputLogicTest: " + passed + " checks passed");
    }
}
