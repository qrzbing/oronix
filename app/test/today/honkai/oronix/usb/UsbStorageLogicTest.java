package today.honkai.oronix.usb;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Pure-JVM unit tests for UsbStorageLogic (UUID/path guards, label sanitization, dedup, caps). */
public final class UsbStorageLogicTest {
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

    public static void main(String[] args) {
        testConstantsAndPolicy();
        testUuidValidation();
        testVolumeEligibility();
        testManagedLinkName();
        testPlanLinksBasicAndGenericFallback();
        testLabelSanitization();
        testDeterministicSortAndCollisionDedup();
        testMaxVolumesCap();
        testGuestBindHelperAndDiagnostics();

        System.out.println("UsbStorageLogicTest: " + passed + " checks passed");
    }

    private static void testConstantsAndPolicy() {
        checkEq("/mnt/usb", UsbStorageLogic.GUEST_MOUNT_DIR, "GUEST_MOUNT_DIR");
        checkEq("/mnt/.android-storage", UsbStorageLogic.GUEST_STORAGE_BACKING_DIR, "GUEST_STORAGE_BACKING_DIR");
        checkEq("/storage", UsbStorageLogic.HOST_STORAGE_ROOT, "HOST_STORAGE_ROOT");
        checkEq(16, UsbStorageLogic.MAX_VOLUMES, "MAX_VOLUMES");

        check(UsbStorageLogic.shouldBindUsbStorage(true, true, true), "bind when all 3 true");
        check(!UsbStorageLogic.shouldBindUsbStorage(false, true, true), "no bind when usbBridge off");
        check(!UsbStorageLogic.shouldBindUsbStorage(true, false, true), "no bind when usbStorage off");
        check(!UsbStorageLogic.shouldBindUsbStorage(true, true, false), "no bind when storage perm missing");
        check(!UsbStorageLogic.shouldBindUsbStorage(false, false, false), "no bind when all false");
    }

    private static void testUuidValidation() {
        check(UsbStorageLogic.isValidVolumeUuid("DAF0-3652"), "FAT32 8-hex UUID");
        check(UsbStorageLogic.isValidVolumeUuid("DAF03652F03634DB"), "NTFS/exFAT 16-hex UUID");
        check(UsbStorageLogic.isValidVolumeUuid("12345678-1234-5678-9abc-def012345678"), "ext4 RFC4122 UUID");
        check(UsbStorageLogic.isValidVolumeUuid("vol_1.2-a"), "alphanumeric._- allowed");
        check(UsbStorageLogic.isValidVolumeUuid("A".repeat(64)), "64-char UUID allowed");

        check(!UsbStorageLogic.isValidVolumeUuid(null), "null UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid(""), "empty UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("A".repeat(65)), "65-char UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("."), "dot rejected");
        check(!UsbStorageLogic.isValidVolumeUuid(".."), "dotdot rejected");
        check(!UsbStorageLogic.isValidVolumeUuid(".hidden"), "leading dot rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("emulated"), "emulated rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("EMULATED"), "EMULATED case-insensitive rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("self"), "self rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("SELF"), "SELF rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("enc_emulated"), "enc_emulated rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("Enc_Emulated"), "Enc_Emulated rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("persist"), "persist rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("PERSIST"), "PERSIST rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("a/b"), "slash in UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("a\\b"), "backslash in UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("a b"), "space in UUID rejected");
        check(!UsbStorageLogic.isValidVolumeUuid("abc\0def"), "NUL in UUID rejected");

        /* API 30+ UUID / hostPath reconciliation */
        checkEq("DAF0-3652", UsbStorageLogic.resolveVolumeUuid(null, "/storage/DAF0-3652"),
            "null uuid falls back to /storage segment");
        checkEq("DAF0-3652", UsbStorageLogic.resolveVolumeUuid("", "/storage/DAF0-3652"),
            "empty uuid falls back to /storage segment");
        checkEq("daf0-3652", UsbStorageLogic.resolveVolumeUuid("DAF0-3652", "/storage/daf0-3652"),
            "case mismatch adopts exact on-disk /storage segment");
        checkEq("OTHER-UUID", UsbStorageLogic.resolveVolumeUuid("OTHER-UUID", "/storage/DAF0-3652"),
            "non-matching uuid preserved so eligibility rejects mismatch");
        checkEq("DAF0-3652", UsbStorageLogic.resolveVolumeUuid("DAF0-3652", "/storage/emulated/0"),
            "multi-segment /storage path ignored");
    }

    private static void testVolumeEligibility() {
        check(UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "SanDisk", "/storage/DAF0-3652", true, false, true)),
            "mounted removable non-primary volume eligible");

        check(!UsbStorageLogic.isEligibleRemovableVolume(null), "null volume rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "Internal", "/storage/DAF0-3652", true, true, true)),
            "primary volume rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "Fixed", "/storage/DAF0-3652", false, false, true)),
            "non-removable volume rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "Ejected", "/storage/DAF0-3652", true, false, false)),
            "unmounted volume rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("emulated", "Emulated", "/storage/emulated", true, false, true)),
            "emulated rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "TrailingSlash", "/storage/DAF0-3652/", true, false, true)),
            "trailing slash hostPath rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "DoubleSlash", "/storage//DAF0-3652", true, false, true)),
            "double slash hostPath rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "Subdir", "/storage/DAF0-3652/sub", true, false, true)),
            "subpath hostPath rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "Traversal", "/storage/../data", true, false, true)),
            "traversal hostPath rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "WrongRoot", "/mnt/media_rw/DAF0-3652", true, false, true)),
            "non-/storage root rejected");
        check(!UsbStorageLogic.isEligibleRemovableVolume(
            new UsbStorageLogic.VolumeRecord("DAF0-3652", "NulPath", "/storage/DAF0-3652\0", true, false, true)),
            "NUL in hostPath rejected");
    }

    private static void testManagedLinkName() {
        check(UsbStorageLogic.isManagedLinkName("DAF0-3652"), "UUID linkName valid");
        check(UsbStorageLogic.isManagedLinkName("SanDisk_USB"), "label linkName valid");
        check(UsbStorageLogic.isManagedLinkName("USB_3.2"), "internal dot valid");
        check(UsbStorageLogic.isManagedLinkName("工作_U盘"), "CJK linkName valid");

        check(!UsbStorageLogic.isManagedLinkName(null), "null linkName rejected");
        check(!UsbStorageLogic.isManagedLinkName(""), "empty linkName rejected");
        check(!UsbStorageLogic.isManagedLinkName("."), "dot rejected");
        check(!UsbStorageLogic.isManagedLinkName(".."), "dotdot rejected");
        check(!UsbStorageLogic.isManagedLinkName(".hidden"), "leading dot rejected");
        check(!UsbStorageLogic.isManagedLinkName(".SanDisk.oronix.1.tmp"), "temp file rejected");
        check(!UsbStorageLogic.isManagedLinkName("a/b"), "slash rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\\b"), "backslash rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\0b"), "NUL rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\nb"), "newline rejected");
        check(!UsbStorageLogic.isManagedLinkName("a b"), "whitespace rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\u00A0b"), "NBSP rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\u202Eb"), "BiDi RLO rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\u200Bb"), "ZWSP rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\uFEFFb"), "BOM rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\u2028b"), "line separator rejected");
        check(!UsbStorageLogic.isManagedLinkName("a\uD800b"), "unpaired surrogate rejected");
        check(!UsbStorageLogic.isManagedLinkName("A".repeat(65)), ">64 chars rejected");
    }

    private static void testPlanLinksBasicAndGenericFallback() {
        check(UsbStorageLogic.planLinks(null).isEmpty(), "null list -> empty");
        check(UsbStorageLogic.planLinks(Collections.emptyList()).isEmpty(), "empty list -> empty");

        List<UsbStorageLogic.VolumeRecord> recs = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("1111-AAAA", "SanDisk Extreme", "/storage/1111-AAAA", true, false, true),
            new UsbStorageLogic.VolumeRecord("2222-BBBB", "USB drive", "/storage/2222-BBBB", true, false, true),
            new UsbStorageLogic.VolumeRecord("3333-CCCC", "USB 存储", "/storage/3333-CCCC", true, false, true),
            new UsbStorageLogic.VolumeRecord("4444-DDDD", "External storage", "/storage/4444-DDDD", true, false, true),
            new UsbStorageLogic.VolumeRecord("5555-EEEE", "可移动存储", "/storage/5555-EEEE", true, false, true),
            new UsbStorageLogic.VolumeRecord("6666-FFFF", "", "/storage/6666-FFFF", true, false, true),
            new UsbStorageLogic.VolumeRecord("emulated", "Internal", "/storage/emulated", true, false, true),
            new UsbStorageLogic.VolumeRecord("7777-0000", "Unmounted", "/storage/7777-0000", true, false, false)
        );

        List<UsbStorageLogic.PlannedLink> planned = UsbStorageLogic.planLinks(recs);
        checkEq(6, planned.size(), "6 eligible volumes planned");

        checkEq("SanDisk_Extreme", planned.get(0).linkName, "human label sanitized");
        checkEq("SanDisk Extreme", planned.get(0).displayLabel, "human displayLabel preserved");
        checkEq("/mnt/usb/SanDisk_Extreme", planned.get(0).guestPath, "guestPath");
        checkEq("/mnt/.android-storage/1111-AAAA", planned.get(0).symlinkTarget, "symlinkTarget");

        checkEq("2222-BBBB", planned.get(1).linkName, "generic 'USB drive' falls back to uuid");
        checkEq("2222-BBBB", planned.get(1).displayLabel, "generic displayLabel falls back to uuid");
        checkEq("3333-CCCC", planned.get(2).linkName, "generic 'USB 存储' falls back to uuid");
        checkEq("4444-DDDD", planned.get(3).linkName, "generic 'External storage' falls back to uuid");
        checkEq("5555-EEEE", planned.get(4).linkName, "generic '可移动存储' falls back to uuid");
        checkEq("6666-FFFF", planned.get(5).linkName, "empty label falls back to uuid");
    }

    private static void testLabelSanitization() {
        List<UsbStorageLogic.VolumeRecord> recs = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("AA01", "...leading/dot\\and\0ctrl\tname!!", "/storage/AA01", true, false, true),
            new UsbStorageLogic.VolumeRecord("AA02", "///...\\\\\\", "/storage/AA02", true, false, true),
            new UsbStorageLogic.VolumeRecord("AA03", "VeryLongDriveLabelNameExceedingFortyCharacters1234567890", "/storage/AA03", true, false, true),
            new UsbStorageLogic.VolumeRecord("AA04", "工作 备份:2026", "/storage/AA04", true, false, true),
            new UsbStorageLogic.VolumeRecord("AA05", "San\u202EDisk\u200B\u00A0Pro\uD800" + "X".repeat(80), "/storage/AA05", true, false, true)
        );
        List<UsbStorageLogic.PlannedLink> planned = UsbStorageLogic.planLinks(recs);
        checkEq(5, planned.size(), "5 sanitized volumes");

        checkEq("leadingdotandctrlname", planned.get(0).linkName, "slashes/ctrl/leading dots stripped, unsafe collapsed");
        check(UsbStorageLogic.isManagedLinkName(planned.get(0).linkName), "sanitized name is managed");

        checkEq("AA02", planned.get(1).linkName, "all-unsafe label falls back to uuid");

        checkEq(40, planned.get(2).linkName.length(), "long label truncated to 40 chars");
        checkEq("VeryLongDriveLabelNameExceedingFortyChar", planned.get(2).linkName, "exact 40-char prefix");

        checkEq("工作_备份_2026", planned.get(3).linkName, "CJK + punctuation sanitized cleanly");

        check(planned.get(4).displayLabel.length() <= UsbStorageLogic.MAX_UUID_LEN, "displayLabel capped to MAX_UUID_LEN");
        check(planned.get(4).displayLabel.startsWith("SanDisk Pro"), "BiDi/ZWSP/surrogate stripped & NBSP normalized in displayLabel");
        check(planned.get(4).linkName.startsWith("SanDisk_Pro"), "BiDi/ZWSP/surrogate stripped cleanly in linkName");
        check(UsbStorageLogic.isManagedLinkName(planned.get(4).linkName), "BiDi-cleaned linkName is managed");
    }

    private static void testDeterministicSortAndCollisionDedup() {
        /* Input order reversed to verify sorting by UUID */
        List<UsbStorageLogic.VolumeRecord> recs = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("ZZZZ-9999", "Work Drive", "/storage/ZZZZ-9999", true, false, true),
            new UsbStorageLogic.VolumeRecord("AAAA-1111", "Work Drive", "/storage/AAAA-1111", true, false, true),
            new UsbStorageLogic.VolumeRecord("MMMM-5555", "work drive", "/storage/MMMM-5555", true, false, true),
            /* Duplicate UUID record should be deduplicated cleanly */
            new UsbStorageLogic.VolumeRecord("AAAA-1111", "USB drive", "/storage/AAAA-1111", true, false, true)
        );
        List<UsbStorageLogic.PlannedLink> planned = UsbStorageLogic.planLinks(recs);
        checkEq(3, planned.size(), "3 unique UUIDs");
        checkEq("AAAA-1111", planned.get(0).uuid, "sorted #1 AAAA-1111");
        checkEq("MMMM-5555", planned.get(1).uuid, "sorted #2 MMMM-5555");
        checkEq("ZZZZ-9999", planned.get(2).uuid, "sorted #3 ZZZZ-9999");

        checkEq("Work_Drive_AAAA-1111", planned.get(0).linkName, "collision #1 suffixed with shortUuid");
        checkEq("work_drive_MMMM-5555", planned.get(1).linkName, "case-insensitive collision #2 suffixed");
        checkEq("Work_Drive_ZZZZ-9999", planned.get(2).linkName, "collision #3 suffixed with shortUuid");

        /* Two UUIDs sharing the same 8-char prefix fall back to full UUID cleanly without duplicate linkName */
        List<UsbStorageLogic.VolumeRecord> samePrefix = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("ABCDEFGH-0001", "Shared", "/storage/ABCDEFGH-0001", true, false, true),
            new UsbStorageLogic.VolumeRecord("ABCDEFGH-0002", "Shared", "/storage/ABCDEFGH-0002", true, false, true)
        );
        List<UsbStorageLogic.PlannedLink> sp = UsbStorageLogic.planLinks(samePrefix);
        checkEq(2, sp.size(), "same-prefix collision keeps both volumes");
        check(!sp.get(0).linkName.equals(sp.get(1).linkName), "same-prefix collision yields distinct linkNames");
        checkEq("Shared_ABCDEFGH", sp.get(0).linkName, "first gets short suffix");
        checkEq("ABCDEFGH-0002", sp.get(1).linkName, "second falls back to full unique UUID");

        /* Adversarial label matching another volume's UUID + colliding same-prefix UUIDs: zero volumes dropped */
        List<UsbStorageLogic.VolumeRecord> adversarial = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("AAAA-0001", "BBBB0002-0002", "/storage/AAAA-0001", true, false, true),
            new UsbStorageLogic.VolumeRecord("BBBB0002-0001", "Shared", "/storage/BBBB0002-0001", true, false, true),
            new UsbStorageLogic.VolumeRecord("BBBB0002-0002", "Shared", "/storage/BBBB0002-0002", true, false, true)
        );
        List<UsbStorageLogic.PlannedLink> adv = UsbStorageLogic.planLinks(adversarial);
        checkEq(3, adv.size(), "adversarial label-vs-UUID collision drops zero volumes");
        check(!adv.get(0).linkName.equalsIgnoreCase(adv.get(1).linkName)
            && !adv.get(0).linkName.equalsIgnoreCase(adv.get(2).linkName)
            && !adv.get(1).linkName.equalsIgnoreCase(adv.get(2).linkName),
            "adversarial collision yields 3 distinct linkNames");

        /* Two UUIDs differing only in ASCII case: neither is dropped */
        List<UsbStorageLogic.VolumeRecord> caseDiff = Arrays.asList(
            new UsbStorageLogic.VolumeRecord("abcd-1234", "", "/storage/abcd-1234", true, false, true),
            new UsbStorageLogic.VolumeRecord("ABCD-1234", "", "/storage/ABCD-1234", true, false, true)
        );
        List<UsbStorageLogic.PlannedLink> cd = UsbStorageLogic.planLinks(caseDiff);
        checkEq(2, cd.size(), "case-only distinct UUIDs both survive");
        check(!cd.get(0).linkName.equalsIgnoreCase(cd.get(1).linkName),
            "case-only distinct UUIDs get case-insensitively distinct linkNames");
    }

    private static void testMaxVolumesCap() {
        List<UsbStorageLogic.VolumeRecord> many = new ArrayList<>();
        for (int i = 25; i >= 1; i--) {
            String uuid = String.format("VOL-%02d", i);
            many.add(new UsbStorageLogic.VolumeRecord(uuid, "Drive " + i, "/storage/" + uuid, true, false, true));
        }
        List<UsbStorageLogic.PlannedLink> planned = UsbStorageLogic.planLinks(many);
        checkEq(UsbStorageLogic.MAX_VOLUMES, planned.size(), "capped to MAX_VOLUMES (16)");
        checkEq("VOL-01", planned.get(0).uuid, "keeps lowest UUID first");
        checkEq("VOL-16", planned.get(15).uuid, "keeps 16th UUID last");
    }

    private static void testGuestBindHelperAndDiagnostics() {
        String[] binds = {
            "/storage/emulated/0:/mnt/sdcard",
            "/data/custom:/mnt/usb/",
            "invalid",
            null
        };
        check(UsbStorageLogic.hasGuestBind(binds, "/mnt/usb"), "detects /mnt/usb override with trailing slash");
        check(UsbStorageLogic.hasGuestBind(new String[]{ "/data/custom://mnt//usb//" }, "/mnt/usb"),
            "detects /mnt/usb override with duplicate slashes");
        check(UsbStorageLogic.hasGuestBind(binds, "/mnt/sdcard"), "detects /mnt/sdcard");
        check(!UsbStorageLogic.hasGuestBind(binds, "/mnt/.android-storage"), "absent /mnt/.android-storage");
        check(!UsbStorageLogic.hasGuestBind(null, "/mnt/usb"), "null binds returns false");
        check(!UsbStorageLogic.canAutoBindUsbStorage(binds), "canAutoBindUsbStorage false when /mnt/usb overridden");
        check(!UsbStorageLogic.canAutoBindUsbStorage(new String[]{ "/tmp/foo:/mnt/.android-storage/" }),
            "canAutoBindUsbStorage false when /mnt/.android-storage overridden");
        check(UsbStorageLogic.canAutoBindUsbStorage(new String[]{ "/storage/emulated/0:/mnt/sdcard", "/tmp/a:/mnt/usb/sub", "/tmp/b:/mnt/usb2" }),
            "canAutoBindUsbStorage true for non-conflicting binds");
        check(UsbStorageLogic.canAutoBindUsbStorage(null), "canAutoBindUsbStorage true for null binds");

        checkEq("off (usb-bridge disabled)",
            UsbStorageLogic.formatDiagnosticsStatus(false, true, true, 2), "diag usb-bridge off");
        checkEq("off",
            UsbStorageLogic.formatDiagnosticsStatus(true, false, true, 2), "diag storage off");
        checkEq("needs-perm",
            UsbStorageLogic.formatDiagnosticsStatus(true, true, false, 0), "diag needs-perm");
        checkEq("enabled, 2 volume(s)",
            UsbStorageLogic.formatDiagnosticsStatus(true, true, true, 2), "diag enabled with 2 volumes");
        checkEq("enabled, 0 volume(s)",
            UsbStorageLogic.formatDiagnosticsStatus(true, true, true, -5), "diag negative clamped to 0");
    }
}
