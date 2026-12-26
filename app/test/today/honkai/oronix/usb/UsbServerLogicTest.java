package today.honkai.oronix.usb;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Pure-JVM unit tests for UsbServerLogic (wire codec, payload bounds, errno mapping, VFS entry guards). */
public final class UsbServerLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testRequestCodec();
        testResponseCodec();
        testDeviceListPayloadAndCap();
        testStatusPayload();
        testPermErrnoMapping();
        testManagedVfsEntryGuards();
        testSubscribeUeventCodec();
        testDiffDevicesForUevent();
        testEncodeKernelUevent();
        testSubscriberErrorAndAuthorizedCount();

        System.out.println("UsbServerLogicTest: " + passed + " checks passed");
    }

    private static void testRequestCodec() {
        byte[] raw = UsbServerLogic.encodeRequest(
            UsbServerLogic.VUSB_OP_OPEN, 3, 42, 0x00020802);
        check(raw.length == UsbServerLogic.VUSB_REQ_SIZE, "encoded req is 16 bytes");
        /* Little-endian magic 0x55534231 -> 0x31, 0x42, 0x53, 0x55 */
        check((raw[0] & 0xFF) == 0x31 && (raw[1] & 0xFF) == 0x42
            && (raw[2] & 0xFF) == 0x53 && (raw[3] & 0xFF) == 0x55, "little-endian magic");

        UsbServerLogic.CtlRequest req = UsbServerLogic.parseRequest(raw, 0, raw.length);
        check(req != null && req.op == UsbServerLogic.VUSB_OP_OPEN
            && req.bus == 3 && req.dev == 42 && req.flags == 0x00020802, "request round-trip");

        /* Offset parsing */
        byte[] padded = new byte[20];
        System.arraycopy(raw, 0, padded, 4, 16);
        UsbServerLogic.CtlRequest offReq = UsbServerLogic.parseRequest(padded, 4, 16);
        check(offReq != null && offReq.bus == 3 && offReq.dev == 42, "request parse at offset");

        /* Reject bad magic / version / length */
        byte[] badMagic = raw.clone();
        badMagic[0] ^= 0x01;
        check(UsbServerLogic.parseRequest(badMagic, 0, 16) == null, "reject bad magic");

        byte[] badVer = raw.clone();
        badVer[4] = 2;
        check(UsbServerLogic.parseRequest(badVer, 0, 16) == null, "reject bad version");

        check(UsbServerLogic.parseRequest(raw, 0, 15) == null, "reject short req");
        check(UsbServerLogic.parseRequest(raw, 0, 17) == null, "reject long req");
        check(UsbServerLogic.parseRequest(null, 0, 16) == null, "reject null req");
        check(UsbServerLogic.parseRequest(raw, -1, 16) == null, "reject negative offset");
    }

    private static void testResponseCodec() {
        byte[] payload = "hello\n".getBytes(StandardCharsets.UTF_8);
        byte[] resp = UsbServerLogic.encodeResponse(UsbServerLogic.VUSB_RESP_F_HAS_FD, 0, payload);
        check(resp.length == UsbServerLogic.VUSB_RESP_SIZE + payload.length, "response length");
        check(UsbServerLogic.readLe32(resp, 0) == UsbServerLogic.VUSB_CTL_MAGIC, "resp magic");
        check(UsbServerLogic.readLe16(resp, 4) == UsbServerLogic.VUSB_PROTO_VER, "resp version");
        check(UsbServerLogic.readLe16(resp, 6) == UsbServerLogic.VUSB_RESP_F_HAS_FD, "resp flags");
        check(UsbServerLogic.readLe32(resp, 8) == 0, "resp err == 0");
        check(UsbServerLogic.readLe32(resp, 12) == payload.length, "resp payload_len");
        check("hello\n".equals(new String(resp, 16, payload.length, StandardCharsets.UTF_8)), "resp payload");

        /* Negative errno round-trip + sanitized hint */
        byte[] errResp = UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "denied\n\r\tnow");
        check(UsbServerLogic.readLe32(errResp, 8) == -13, "resp negative errno -EACCES");
        int hintLen = UsbServerLogic.readLe32(errResp, 12);
        String hint = new String(errResp, 16, hintLen, StandardCharsets.UTF_8);
        check("denied now".equals(hint), "error hint sanitized single-line: " + hint);

        /* Oversized payload capped cleanly */
        byte[] huge = new byte[UsbServerLogic.VUSB_MAX_PAYLOAD_LEN + 500];
        byte[] capped = UsbServerLogic.encodeResponse(0, 0, huge);
        check(capped.length == UsbServerLogic.VUSB_RESP_SIZE + UsbServerLogic.VUSB_MAX_PAYLOAD_LEN,
            "oversized payload capped to VUSB_MAX_PAYLOAD_LEN");
        check(UsbServerLogic.readLe32(capped, 12) == UsbServerLogic.VUSB_MAX_PAYLOAD_LEN,
            "capped payload_len header matches");
    }

    private static void testDeviceListPayloadAndCap() {
        check(UsbServerLogic.encodeDeviceListPayload(null).length == 0, "null list -> empty");
        check(UsbServerLogic.encodeDeviceListPayload(Collections.emptyList()).length == 0, "empty list -> empty");

        UsbBridgeLogic.UsbDeviceInfo d1 = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x18D1, 0x4EE0, 0xFF, 0x42, 0x03, 1, true, "Google", "Fastboot", "SN1", null);
        UsbBridgeLogic.UsbDeviceInfo d2 = new UsbBridgeLogic.UsbDeviceInfo(
            2, 10, 0x0483, 0x3748, 0x00, 0x00, 0x00, 1, false, "STMicro", "ST-LINK/V2", "", null);
        byte[] out = UsbServerLogic.encodeDeviceListPayload(Arrays.asList(d1, d2));
        String txt = new String(out, StandardCharsets.UTF_8);
        String[] lines = txt.split("\n");
        check(lines.length == 2 && txt.endsWith("\n"), "two newline-terminated CLI lines");
        check(lines[0].startsWith("/dev/bus/usb/001/002\t18d1:4ee0\t1\tff\t"), "first line formatted");
        check(lines[1].startsWith("/dev/bus/usb/002/010\t0483:3748\t0\t00\t"), "second line formatted");

        /* Cap at MAX_DEVICES */
        List<UsbBridgeLogic.UsbDeviceInfo> many = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            many.add(new UsbBridgeLogic.UsbDeviceInfo(
                1, i, 0x1234, i, 0, 0, 0, 1, false, "M", "P" + i, "", null));
        }
        String cappedTxt = new String(UsbServerLogic.encodeDeviceListPayload(many), StandardCharsets.UTF_8);
        check(cappedTxt.split("\n").length == UsbBridgeLogic.MAX_DEVICES, "capped to MAX_DEVICES");
    }

    private static void testStatusPayload() {
        int flags = UsbBridgeLogic.packStatusFlags(true, true, false, UsbBridgeLogic.POLICY_ASK, 2);
        byte[] raw = UsbServerLogic.formatStatusPayload("connected", true, true, true, true, 1, flags, 2);
        String s = new String(raw, StandardCharsets.UTF_8);
        check(s.contains("state=connected\n"), "status state");
        check(s.contains("enabled=1\n"), "status enabled");
        check(s.contains("installed=1\n"), "status installed");
        check(s.contains("verified=1\n"), "status verified");
        check(s.contains("bound=1\n"), "status bound");
        check(s.contains("protocol=1\n"), "status protocol");
        check(s.contains("usb_host=1\n"), "status usb_host");
        check(s.contains("policy=ask\n"), "status policy");
        check(s.contains("devices=2\n"), "status devices");

        byte[] unbound = UsbServerLogic.formatStatusPayload("disabled_in_oronix", false, true, true, false, 0, 0, 0);
        String us = new String(unbound, StandardCharsets.UTF_8);
        check(us.contains("bound=0\n") && us.contains("policy=unknown\n"), "unbound status policy=unknown");
    }

    private static void testPermErrnoMapping() {
        check(UsbServerLogic.mapPermResultToNegErrno(UsbBridgeLogic.PERM_GRANTED) == 0, "PERM_GRANTED -> 0");
        check(UsbServerLogic.mapPermResultToNegErrno(UsbBridgeLogic.PERM_PROMPT_SHOWN) == -110, "PERM_PROMPT_SHOWN -> -ETIMEDOUT");
        check(UsbServerLogic.mapPermResultToNegErrno(UsbBridgeLogic.PERM_DENIED_OR_DISABLED) == -13, "PERM_DENIED -> -EACCES");
        check(UsbServerLogic.mapPermResultToNegErrno(UsbBridgeLogic.PERM_NO_DEVICE) == -19, "PERM_NO_DEVICE -> -ENODEV");
        check(UsbServerLogic.mapPermResultToNegErrno(UsbBridgeLogic.PERM_SECURITY_ERROR) == -1, "PERM_SECURITY -> -EPERM");
        check(UsbServerLogic.mapPermResultToNegErrno(999) == -5, "unknown perm -> -EIO");
    }

    private static void testManagedVfsEntryGuards() {
        /* udev data: ONLY c189:<0..16255> */
        check(UsbServerLogic.isManagedUdevUsbEntry("c189:0"), "c189:0 valid");
        check(UsbServerLogic.isManagedUdevUsbEntry("c189:1"), "c189:1 valid");
        check(UsbServerLogic.isManagedUdevUsbEntry("c189:16255"), "c189:16255 valid");
        check(!UsbServerLogic.isManagedUdevUsbEntry("c189:16256"), "c189:16256 out of range");
        check(!UsbServerLogic.isManagedUdevUsbEntry("c189:01"), "leading zero rejected");
        check(!UsbServerLogic.isManagedUdevUsbEntry("c13:64"), "vinput evdev c13:64 untouched");
        check(!UsbServerLogic.isManagedUdevUsbEntry("c240:0"), "vinput hidraw c240:0 untouched");
        check(!UsbServerLogic.isManagedUdevUsbEntry("b189:0"), "block device rejected");
        check(!UsbServerLogic.isManagedUdevUsbEntry("../c189:0"), "traversal rejected");
        check(!UsbServerLogic.isManagedUdevUsbEntry(null), "null rejected");

        /* /sys/dev/char: ONLY 189:<0..16255> */
        check(UsbServerLogic.isManagedSysCharUsbEntry("189:0"), "189:0 valid");
        check(UsbServerLogic.isManagedSysCharUsbEntry("189:16255"), "189:16255 valid");
        check(!UsbServerLogic.isManagedSysCharUsbEntry("189:16256"), "189:16256 rejected");
        check(!UsbServerLogic.isManagedSysCharUsbEntry("189:00"), "189:00 rejected");
        check(!UsbServerLogic.isManagedSysCharUsbEntry("13:64"), "vinput 13:64 untouched");
        check(!UsbServerLogic.isManagedSysCharUsbEntry("240:0"), "vinput 240:0 untouched");

        /* /dev/bus/usb/<BBB> */
        check(UsbServerLogic.isManagedBusDirName("001"), "001 valid");
        check(UsbServerLogic.isManagedBusDirName("127"), "127 valid");
        check(!UsbServerLogic.isManagedBusDirName("000"), "000 invalid");
        check(!UsbServerLogic.isManagedBusDirName("128"), "128 invalid");
        check(!UsbServerLogic.isManagedBusDirName("1"), "1 invalid");
        check(!UsbServerLogic.isManagedBusDirName(".."), ".. invalid");

        /* /sys/bus/usb/devices/<bus>-<dev> */
        check(UsbServerLogic.isManagedSysUsbNodeName("1-2"), "1-2 valid");
        check(UsbServerLogic.isManagedSysUsbNodeName("127-127"), "127-127 valid");
        check(!UsbServerLogic.isManagedSysUsbNodeName("0-1"), "0-1 invalid");
        check(!UsbServerLogic.isManagedSysUsbNodeName("01-2"), "01-2 leading zero invalid");
        check(!UsbServerLogic.isManagedSysUsbNodeName("1-128"), "1-128 invalid");
        check(!UsbServerLogic.isManagedSysUsbNodeName("1-2-3"), "1-2-3 invalid");
        check(!UsbServerLogic.isManagedSysUsbNodeName("../1-2"), "../1-2 invalid");

        /* interface subdirs <bus>-<dev>:<cfg>.<ifnum> */
        check(UsbServerLogic.isManagedSysUsbIfaceDirName("1-2:1.0", "1-2"), "1-2:1.0 valid");
        check(UsbServerLogic.isManagedSysUsbIfaceDirName("1-2:2.15", "1-2"), "1-2:2.15 valid");
        check(!UsbServerLogic.isManagedSysUsbIfaceDirName("1-3:1.0", "1-2"), "mismatched node rejected");
        check(!UsbServerLogic.isManagedSysUsbIfaceDirName("1-2:1.256", "1-2"), "ifnum > 255 rejected");
        check(!UsbServerLogic.isManagedSysUsbIfaceDirName("1-2:01.0", "1-2"), "leading zero cfg rejected");
    }

    private static void testSubscribeUeventCodec() {
        check(UsbServerLogic.VUSB_OP_SUBSCRIBE_UEVENT == 5, "VUSB_OP_SUBSCRIBE_UEVENT == 5");
        check(UsbServerLogic.VUSB_MAX_UEVENT_LEN == 4096, "VUSB_MAX_UEVENT_LEN == 4096");
        check(UsbServerLogic.MAX_UEVENT_SUBSCRIBERS == 16, "MAX_UEVENT_SUBSCRIBERS == 16");

        byte[] raw = UsbServerLogic.encodeRequest(UsbServerLogic.VUSB_OP_SUBSCRIBE_UEVENT, 0, 0, 0);
        UsbServerLogic.CtlRequest req = UsbServerLogic.parseRequest(raw, 0, raw.length);
        check(req != null && req.op == UsbServerLogic.VUSB_OP_SUBSCRIBE_UEVENT
            && req.bus == 0 && req.dev == 0 && req.flags == 0,
            "subscribe uevent request round-trip");
    }

    private static void testDiffDevicesForUevent() {
        UsbBridgeLogic.UsbDeviceInfo d1Unauth = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x18D1, 0x4EE0, 0xFF, 0x42, 0x03, 1, false, "Google", "Fastboot", "", null);
        byte[] desc1 = new byte[18];
        desc1[0] = 18;
        desc1[1] = 1;
        desc1[12] = 0x10;
        desc1[13] = 0x02; /* bcdDevice = 0x0210 */
        UsbBridgeLogic.UsbDeviceInfo d1Auth = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x18D1, 0x4EE0, 0xFF, 0x42, 0x03, 1, true, "Google", "Fastboot", "SN123", desc1);
        UsbBridgeLogic.UsbDeviceInfo d2 = new UsbBridgeLogic.UsbDeviceInfo(
            1, 5, 0x0483, 0x3748, 0x00, 0x00, 0x00, 1, true, "STMicro", "ST-LINK", "ST1", null);
        UsbBridgeLogic.UsbDeviceInfo d1Replaced = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x1A86, 0x7523, 0xFF, 0x00, 0x00, 1, false, "WCH", "CH340", "", null);

        /* Empty -> empty: no events */
        check(UsbServerLogic.diffDevicesForUevent(Collections.emptyList(), Collections.emptyList()).isEmpty(),
            "empty -> empty produces no events");

        /* Empty -> [d1Unauth]: single add */
        List<UsbServerLogic.UeventEvent> evs = UsbServerLogic.diffDevicesForUevent(
            Collections.emptyList(), Collections.singletonList(d1Unauth));
        check(evs.size() == 1
            && UsbServerLogic.UEVENT_ACTION_ADD.equals(evs.get(0).action)
            && evs.get(0).device.devNum == 2,
            "new device emits add");

        /* Same snapshot -> no events */
        check(UsbServerLogic.diffDevicesForUevent(
            Collections.singletonList(d1Auth), Collections.singletonList(d1Auth)).isEmpty(),
            "unchanged snapshot emits no events");

        /* Unauthorized -> authorized + descriptors + serial -> add (libusb ignores change) */
        evs = UsbServerLogic.diffDevicesForUevent(
            Collections.singletonList(d1Unauth), Collections.singletonList(d1Auth));
        check(evs.size() == 1
            && UsbServerLogic.UEVENT_ACTION_ADD.equals(evs.get(0).action)
            && evs.get(0).device.hasPermission,
            "permission + descriptor upgrade re-emits add for libusb hotplug");

        /* Already-authorized metadata change (e.g. product string updated) -> change */
        UsbBridgeLogic.UsbDeviceInfo d1AuthUpdated = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x18D1, 0x4EE0, 0xFF, 0x42, 0x03, 1, true, "Google", "Fastboot v2", "SN123", desc1);
        evs = UsbServerLogic.diffDevicesForUevent(
            Collections.singletonList(d1Auth), Collections.singletonList(d1AuthUpdated));
        check(evs.size() == 1
            && UsbServerLogic.UEVENT_ACTION_CHANGE.equals(evs.get(0).action),
            "authorized device metadata update emits change");

        /* Permission revoked (authorized -> unauthorized) -> change */
        evs = UsbServerLogic.diffDevicesForUevent(
            Collections.singletonList(d1Auth), Collections.singletonList(d1Unauth));
        check(evs.size() == 1
            && UsbServerLogic.UEVENT_ACTION_CHANGE.equals(evs.get(0).action)
            && !evs.get(0).device.hasPermission,
            "permission revocation emits change");

        /* Same bus/dev slot replaced with different VID/PID -> remove old then add new */
        evs = UsbServerLogic.diffDevicesForUevent(
            Collections.singletonList(d1Auth), Collections.singletonList(d1Replaced));
        check(evs.size() == 2
            && UsbServerLogic.UEVENT_ACTION_REMOVE.equals(evs.get(0).action)
            && evs.get(0).device.vendorId == 0x18D1
            && UsbServerLogic.UEVENT_ACTION_ADD.equals(evs.get(1).action)
            && evs.get(1).device.vendorId == 0x1A86,
            "replaced device at same bus/dev emits remove then add");

        /* Disconnect all ([d1Auth, d2] -> []): two removes in deterministic order */
        evs = UsbServerLogic.diffDevicesForUevent(
            Arrays.asList(d1Auth, d2), Collections.emptyList());
        check(evs.size() == 2
            && UsbServerLogic.UEVENT_ACTION_REMOVE.equals(evs.get(0).action)
            && evs.get(0).device.devNum == 2
            && UsbServerLogic.UEVENT_ACTION_REMOVE.equals(evs.get(1).action)
            && evs.get(1).device.devNum == 5,
            "disconnect all emits deterministic removes");
    }

    private static void testEncodeKernelUevent() {
        byte[] rawDesc = new byte[18];
        rawDesc[0] = 18;
        rawDesc[1] = 1;
        rawDesc[12] = 0x34;
        rawDesc[13] = 0x12; /* bcdDevice = 0x1234 */
        UsbBridgeLogic.UsbDeviceInfo dev = new UsbBridgeLogic.UsbDeviceInfo(
            2, 7, 0x054C, 0x0CE6, 0x00, 0x00, 0x00, 3, true, "Sony", "DualSense", "DS1", rawDesc);

        byte[] frame = UsbServerLogic.encodeKernelUevent(UsbServerLogic.UEVENT_ACTION_ADD, dev, 42L);
        check(frame.length >= 32 && frame.length <= UsbServerLogic.VUSB_MAX_UEVENT_LEN,
            "uevent frame within [32, VUSB_MAX_UEVENT_LEN]");
        check(frame[frame.length - 1] == 0, "uevent frame NUL-terminated");

        String text = new String(frame, StandardCharsets.UTF_8);
        String[] parts = text.split("\0");
        check(parts.length == 13, "13 NUL-delimited fields (got " + parts.length + ")");
        check("add@/devices/virtual/usb/2-7".equals(parts[0]), "header line");
        check("ACTION=add".equals(parts[1]), "ACTION");
        check("DEVPATH=/devices/virtual/usb/2-7".equals(parts[2]), "DEVPATH");
        check("SUBSYSTEM=usb".equals(parts[3]), "SUBSYSTEM");
        check("DEVTYPE=usb_device".equals(parts[4]), "DEVTYPE");
        check("MAJOR=189".equals(parts[5]), "MAJOR");
        check(("MINOR=" + dev.charMinor()).equals(parts[6]), "MINOR");
        check("DEVNAME=bus/usb/002/007".equals(parts[7]), "DEVNAME");
        check("BUSNUM=002".equals(parts[8]), "BUSNUM");
        check("DEVNUM=007".equals(parts[9]), "DEVNUM");
        check("PRODUCT=54c/ce6/1234".equals(parts[10]), "PRODUCT");
        check("TYPE=0/0/0".equals(parts[11]), "TYPE");
        check("SEQNUM=42".equals(parts[12]), "SEQNUM");

        /* Non-positive seqNum clamped to 1 */
        byte[] rmFrame = UsbServerLogic.encodeKernelUevent(UsbServerLogic.UEVENT_ACTION_REMOVE, dev, 0L);
        String rmText = new String(rmFrame, StandardCharsets.UTF_8);
        check(rmText.startsWith("remove@/devices/virtual/usb/2-7\0ACTION=remove\0"), "remove header");
        check(rmText.contains("\0SEQNUM=1\0"), "non-positive seqNum clamped to 1");

        /* Reject invalid action */
        boolean threw = false;
        try {
            UsbServerLogic.encodeKernelUevent("bind", dev, 1L);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "invalid uevent action throws");
    }

    private static void testSubscriberErrorAndAuthorizedCount() {
        check(!UsbServerLogic.isFatalSubscriberSendError(128), "positive send rc not fatal");
        check(!UsbServerLogic.isFatalSubscriberSendError(0), "zero send rc not fatal");
        check(!UsbServerLogic.isFatalSubscriberSendError(UsbServerLogic.NEG_EAGAIN), "-EAGAIN transient");
        check(UsbServerLogic.isFatalSubscriberSendError(UsbServerLogic.NEG_EPIPE), "-EPIPE fatal");
        check(UsbServerLogic.isFatalSubscriberSendError(UsbServerLogic.NEG_ECONNRESET), "-ECONNRESET fatal");
        check(UsbServerLogic.isFatalSubscriberSendError(UsbServerLogic.NEG_EBADF), "-EBADF fatal");

        UsbBridgeLogic.UsbDeviceInfo a = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x1234, 0x5678, 0, 0, 0, 1, true, "A", "DevA", "", null);
        UsbBridgeLogic.UsbDeviceInfo b = new UsbBridgeLogic.UsbDeviceInfo(
            1, 3, 0x1234, 0x5679, 0, 0, 0, 1, false, "B", "DevB", "", null);
        check(UsbServerLogic.countAuthorizedDevices(Arrays.asList(a, b, a)) == 1,
            "deduplicated authorized count");
        check(UsbServerLogic.countAuthorizedDevices(null) == 0, "null authorized count");
    }
}
