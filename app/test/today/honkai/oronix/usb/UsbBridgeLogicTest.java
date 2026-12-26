package today.honkai.oronix.usb;

import java.util.Arrays;

/**
 * Exhaustive pure-JVM unit test suite for {@link UsbBridgeLogic}.
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class UsbBridgeLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testConstants() {
        check("today.honkai.oronix.usbbridge".equals(UsbBridgeLogic.COMPANION_PACKAGE),
            "COMPANION_PACKAGE exact match");
        check("today.honkai.oronix".equals(UsbBridgeLogic.HOST_PACKAGE),
            "HOST_PACKAGE exact match");
        check("today.honkai.oronix.usbbridge.UsbBridgeIpcService".equals(UsbBridgeLogic.IPC_SERVICE_CLASS),
            "IPC_SERVICE_CLASS exact match");
        check("today.honkai.oronix.usbbridge.UsbBridgeSetupActivity".equals(UsbBridgeLogic.SETUP_ACTIVITY_CLASS),
            "SETUP_ACTIVITY_CLASS exact match");
        check("today.honkai.oronix.usbbridge.UsbBridgeAttachActivity".equals(UsbBridgeLogic.ATTACH_ACTIVITY_CLASS),
            "ATTACH_ACTIVITY_CLASS exact match");
        check("today.honkai.oronix.usbbridge.PROTOCOL_VERSION".equals(UsbBridgeLogic.META_PROTOCOL_VERSION),
            "META_PROTOCOL_VERSION exact match");

        check(UsbBridgeLogic.PROTOCOL_VERSION == 1, "PROTOCOL_VERSION == 1");
        check(UsbBridgeLogic.MAX_DEVICES == 32, "MAX_DEVICES == 32");
        check(UsbBridgeLogic.MAX_RAW_DESC_BYTES == 16384, "MAX_RAW_DESC_BYTES == 16384");
        check(UsbBridgeLogic.MAX_STRING_LEN == 128, "MAX_STRING_LEN == 128");
        check(UsbBridgeLogic.USB_CHAR_MAJOR == 189, "USB_CHAR_MAJOR == 189");
        check(UsbBridgeLogic.MAX_BUS_NUM == 127, "MAX_BUS_NUM == 127");
        check(UsbBridgeLogic.MAX_DEV_NUM == 127, "MAX_DEV_NUM == 127");

        check(UsbBridgeLogic.POLICY_OFF == 0, "POLICY_OFF == 0");
        check(UsbBridgeLogic.POLICY_ASK == 1, "POLICY_ASK == 1");
        check(UsbBridgeLogic.POLICY_ALLOW_ATTACH == 2, "POLICY_ALLOW_ATTACH == 2");

        check(UsbBridgeLogic.STATUS_USB_HOST_SUPPORTED == 1, "STATUS_USB_HOST_SUPPORTED");
        check(UsbBridgeLogic.STATUS_SERVICE_READY == 2, "STATUS_SERVICE_READY");
        check(UsbBridgeLogic.STATUS_ATTACH_HANDLER_ENABLED == 4, "STATUS_ATTACH_HANDLER_ENABLED");
        check(UsbBridgeLogic.STATUS_POLICY_SHIFT == 8, "STATUS_POLICY_SHIFT");
        check(UsbBridgeLogic.STATUS_POLICY_MASK == (0x3 << 8), "STATUS_POLICY_MASK");
        check(UsbBridgeLogic.STATUS_ATTACHED_COUNT_SHIFT == 16, "STATUS_ATTACHED_COUNT_SHIFT");
        check(UsbBridgeLogic.STATUS_ATTACHED_COUNT_MASK == (0x3F << 16), "STATUS_ATTACHED_COUNT_MASK");

        check(UsbBridgeLogic.REASON_ATTACHED == 1, "REASON_ATTACHED");
        check(UsbBridgeLogic.REASON_DETACHED == 2, "REASON_DETACHED");
        check(UsbBridgeLogic.REASON_PERMISSION == 3, "REASON_PERMISSION");
        check(UsbBridgeLogic.REASON_POLICY == 4, "REASON_POLICY");
        check(UsbBridgeLogic.REASON_REFRESH == 5, "REASON_REFRESH");
    }

    private static void testStatusFlagsAndPolicy() {
        check(UsbBridgeLogic.normalizePolicy(UsbBridgeLogic.POLICY_OFF) == UsbBridgeLogic.POLICY_OFF,
            "normalize POLICY_OFF");
        check(UsbBridgeLogic.normalizePolicy(UsbBridgeLogic.POLICY_ASK) == UsbBridgeLogic.POLICY_ASK,
            "normalize POLICY_ASK");
        check(UsbBridgeLogic.normalizePolicy(UsbBridgeLogic.POLICY_ALLOW_ATTACH) == UsbBridgeLogic.POLICY_ALLOW_ATTACH,
            "normalize POLICY_ALLOW_ATTACH");
        check(UsbBridgeLogic.normalizePolicy(-1) == UsbBridgeLogic.POLICY_ASK, "normalize -1 -> ASK");
        check(UsbBridgeLogic.normalizePolicy(3) == UsbBridgeLogic.POLICY_ASK, "normalize 3 -> ASK");
        check(UsbBridgeLogic.normalizePolicy(99) == UsbBridgeLogic.POLICY_ASK, "normalize 99 -> ASK");

        check("off".equals(UsbBridgeLogic.policyToPref(UsbBridgeLogic.POLICY_OFF)), "policyToPref off");
        check("ask".equals(UsbBridgeLogic.policyToPref(UsbBridgeLogic.POLICY_ASK)), "policyToPref ask");
        check("allow_attach".equals(UsbBridgeLogic.policyToPref(UsbBridgeLogic.POLICY_ALLOW_ATTACH)),
            "policyToPref allow_attach");
        check("ask".equals(UsbBridgeLogic.policyToPref(42)), "policyToPref invalid -> ask");

        check(UsbBridgeLogic.policyFromPref(null) == UsbBridgeLogic.POLICY_ASK, "policyFromPref null -> ASK");
        check(UsbBridgeLogic.policyFromPref("") == UsbBridgeLogic.POLICY_ASK, "policyFromPref empty -> ASK");
        check(UsbBridgeLogic.policyFromPref("  OFF  ") == UsbBridgeLogic.POLICY_OFF, "policyFromPref OFF");
        check(UsbBridgeLogic.policyFromPref("Ask") == UsbBridgeLogic.POLICY_ASK, "policyFromPref Ask");
        check(UsbBridgeLogic.policyFromPref("ALLOW_ATTACH") == UsbBridgeLogic.POLICY_ALLOW_ATTACH,
            "policyFromPref ALLOW_ATTACH");
        check(UsbBridgeLogic.policyFromPref("bogus") == UsbBridgeLogic.POLICY_ASK, "policyFromPref bogus -> ASK");

        int sf = UsbBridgeLogic.packStatusFlags(
            true, true, true, UsbBridgeLogic.POLICY_ALLOW_ATTACH, 7);
        check(UsbBridgeLogic.isUsbHostSupported(sf), "isUsbHostSupported true");
        check(UsbBridgeLogic.isServiceReady(sf), "isServiceReady true");
        check(UsbBridgeLogic.isAttachHandlerEnabled(sf), "isAttachHandlerEnabled true");
        check(UsbBridgeLogic.statusPolicy(sf) == UsbBridgeLogic.POLICY_ALLOW_ATTACH,
            "statusPolicy ALLOW_ATTACH");
        check(UsbBridgeLogic.statusAttachedCount(sf) == 7, "statusAttachedCount 7");

        int sfOff = UsbBridgeLogic.packStatusFlags(
            false, false, false, UsbBridgeLogic.POLICY_OFF, -5);
        check(!UsbBridgeLogic.isUsbHostSupported(sfOff), "isUsbHostSupported false");
        check(!UsbBridgeLogic.isServiceReady(sfOff), "isServiceReady false");
        check(!UsbBridgeLogic.isAttachHandlerEnabled(sfOff), "isAttachHandlerEnabled false");
        check(UsbBridgeLogic.statusPolicy(sfOff) == UsbBridgeLogic.POLICY_OFF, "statusPolicy OFF");
        check(UsbBridgeLogic.statusAttachedCount(sfOff) == 0, "negative count clamped to 0");

        int sfCap = UsbBridgeLogic.packStatusFlags(true, true, false, 999, 999);
        check(UsbBridgeLogic.statusPolicy(sfCap) == UsbBridgeLogic.POLICY_ASK,
            "invalid policy normalized in packStatusFlags");
        check(UsbBridgeLogic.statusAttachedCount(sfCap) == UsbBridgeLogic.MAX_DEVICES,
            "excessive count clamped to MAX_DEVICES");

        /* Raw bit pattern with reserved policy=3 normalizes to POLICY_ASK */
        check(UsbBridgeLogic.statusPolicy(0x3 << UsbBridgeLogic.STATUS_POLICY_SHIFT) == UsbBridgeLogic.POLICY_ASK,
            "reserved policy bits 3 normalize to POLICY_ASK");
    }

    private static void testBusDevPathAndMinor() {
        check(UsbBridgeLogic.isValidBusDev(1, 1), "1,1 valid");
        check(UsbBridgeLogic.isValidBusDev(127, 127), "127,127 valid");
        check(!UsbBridgeLogic.isValidBusDev(0, 1), "0,1 invalid");
        check(!UsbBridgeLogic.isValidBusDev(1, 0), "1,0 invalid");
        check(!UsbBridgeLogic.isValidBusDev(128, 1), "128,1 invalid");
        check(!UsbBridgeLogic.isValidBusDev(1, 128), "1,128 invalid");
        check(!UsbBridgeLogic.isValidBusDev(-1, 1), "-1,1 invalid");

        UsbBridgeLogic.BusDev bd1 = UsbBridgeLogic.parseBusDevFromDeviceName("/dev/bus/usb/001/002");
        check(bd1 != null && bd1.bus == 1 && bd1.dev == 2, "parse /dev/bus/usb/001/002");
        check(bd1.equals(new UsbBridgeLogic.BusDev(1, 2)), "BusDev equals");
        check(bd1.hashCode() == new UsbBridgeLogic.BusDev(1, 2).hashCode(), "BusDev hashCode");

        UsbBridgeLogic.BusDev bdMax = UsbBridgeLogic.parseBusDevFromDeviceName("/dev/bus/usb/127/127");
        check(bdMax != null && bdMax.bus == 127 && bdMax.dev == 127, "parse 127/127");

        String[] invalidNames = {
            null,
            "",
            "/dev/bus/usb/000/001",
            "/dev/bus/usb/001/000",
            "/dev/bus/usb/128/001",
            "/dev/bus/usb/001/128",
            "/dev/bus/usb/01/002",
            "/dev/bus/usb/001/02",
            "/dev/bus/usb/0001/002",
            "/dev/bus/usb/001/002/",
            " /dev/bus/usb/001/002",
            "/dev/bus/usb/001/002 ",
            "/dev/bus/usb/001-002",
            "/dev/bus/usb/../001/002",
            "/dev/bus/usb/00a/002",
            "/dev/bus/usb/\u0660\u0660\u0661/002", /* Arabic-Indic digits */
            "001:002"
        };
        for (String bad : invalidNames) {
            check(UsbBridgeLogic.parseBusDevFromDeviceName(bad) == null,
                "reject malformed device name: " + bad);
        }

        check("/dev/bus/usb/001/002".equals(UsbBridgeLogic.formatDevicePath(1, 2)), "formatDevicePath 1,2");
        check("/dev/bus/usb/127/099".equals(UsbBridgeLogic.formatDevicePath(127, 99)), "formatDevicePath 127,99");
        check("1-2".equals(UsbBridgeLogic.formatSysfsNodeName(1, 2)), "formatSysfsNodeName 1,2");
        check("127-127".equals(UsbBridgeLogic.formatSysfsNodeName(127, 127)), "formatSysfsNodeName 127,127");

        check(UsbBridgeLogic.usbCharMinor(1, 1) == 0, "minor(1,1) == 0");
        check(UsbBridgeLogic.usbCharMinor(1, 127) == 126, "minor(1,127) == 126");
        check(UsbBridgeLogic.usbCharMinor(2, 1) == 128, "minor(2,1) == 128");
        check(UsbBridgeLogic.usbCharMinor(127, 127) == 16254, "minor(127,127) == 16254");

        boolean threw = false;
        try {
            UsbBridgeLogic.formatDevicePath(0, 1);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "formatDevicePath throws on invalid bus");

        threw = false;
        try {
            UsbBridgeLogic.usbCharMinor(1, 128);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "usbCharMinor throws on invalid dev");
    }

    private static byte[] buildSampleUsb2Descriptors() {
        /* 18-byte device descriptor + 9-byte config 1 + two 9-byte interfaces + alt setting + config 2 */
        return new byte[] {
            /* Device descriptor (18 B) */
            18, 0x01,
            0x00, 0x02,       /* bcdUSB = 0x0200 (USB 2.0) */
            0x00, 0x00, 0x00, /* class/sub/proto */
            64,               /* bMaxPacketSize0 = 64 -> high-speed 480 */
            (byte) 0x86, 0x1a,/* idVendor = 0x1a86 */
            0x23, 0x75,       /* idProduct = 0x7523 */
            0x64, 0x02,       /* bcdDevice = 0x0264 */
            1, 2, 3,          /* iManufacturer, iProduct, iSerialNumber */
            2,                /* bNumConfigurations = 2 */

            /* Config 1 descriptor (9 B), wTotalLength = 9 + 9 + 9 + 9 = 36 */
            9, 0x02,
            36, 0x00,         /* wTotalLength = 36 */
            2,                /* bNumInterfaces = 2 */
            1,                /* bConfigurationValue = 1 */
            0,                /* iConfiguration */
            (byte) 0x80,      /* bmAttributes = 0x80 (bus-powered) */
            (byte) 250,       /* bMaxPower = 250 * 2mA = 500 mA */

            /* Interface 0 alt 0: CDC/Vendor 0xff/0x01/0x02, 3 endpoints */
            9, 0x04, 0, 0, 3, (byte) 0xFF, 0x01, 0x02, 0,
            /* Interface 0 alt 1: should NOT overwrite alt 0 */
            9, 0x04, 0, 1, 1, 0x0A, 0x00, 0x00, 0,
            /* Interface 1 alt 0: DFU 0xfe/0x01/0x02, 0 endpoints */
            9, 0x04, 1, 0, 0, (byte) 0xFE, 0x01, 0x02, 0,

            /* Config 2 descriptor (should stop before parsing this) */
            9, 0x02, 18, 0x00, 1, 2, 0, (byte) 0xA0, 50,
            9, 0x04, 5, 0, 2, 0x03, 0x00, 0x00, 0
        };
    }

    private static void testDescriptorParser() {
        /* Invalid / truncated inputs */
        check(!UsbBridgeLogic.parseDescriptorSummary(null).valid, "null raw -> invalid");
        check(!UsbBridgeLogic.parseDescriptorSummary(new byte[0]).valid, "empty raw -> invalid");
        check(!UsbBridgeLogic.parseDescriptorSummary(new byte[17]).valid, "17-byte raw -> invalid");

        byte[] wrongType = new byte[18];
        wrongType[0] = 18;
        wrongType[1] = 0x02;
        check(!UsbBridgeLogic.parseDescriptorSummary(wrongType).valid, "wrong desc type -> invalid");

        byte[] badLen = new byte[18];
        badLen[0] = 16;
        badLen[1] = 0x01;
        check(!UsbBridgeLogic.parseDescriptorSummary(badLen).valid, "devLen < 18 -> invalid");

        byte[] oobLen = new byte[18];
        oobLen[0] = 32;
        oobLen[1] = 0x01;
        check(!UsbBridgeLogic.parseDescriptorSummary(oobLen).valid, "devLen > raw.length -> invalid");

        /* Valid USB 2.0 high-speed multi-interface + second config */
        UsbBridgeLogic.DescriptorSummary s2 =
            UsbBridgeLogic.parseDescriptorSummary(buildSampleUsb2Descriptors());
        check(s2.valid, "USB 2.0 descriptor valid");
        check(s2.bcdUsb == 0x0200, "bcdUsb == 0x0200");
        check(s2.maxPacketSize0 == 64, "maxPacketSize0 == 64");
        check(s2.numConfigurations == 2, "numConfigurations == 2");
        check(s2.configValue == 1, "first configValue == 1");
        check(s2.bmAttributes == 0x80, "bmAttributes == 0x80");
        check(s2.maxPowerMa == 500, "USB 2.0 maxPowerMa == 500");
        check("480".equals(s2.speedString), "USB 2.0 high-speed string == 480");
        check(s2.interfaces.size() == 2, "only 2 unique interfaces from first config");
        check(s2.interfaces.get(0).equals(new UsbBridgeLogic.InterfaceDesc(0, 0xFF, 0x01, 0x02, 3)),
            "iface 0 kept alt 0");
        check(s2.interfaces.get(1).equals(new UsbBridgeLogic.InterfaceDesc(1, 0xFE, 0x01, 0x02, 0)),
            "iface 1 parsed");

        /* USB 3.0 SuperSpeed: bMaxPower in 8 mA units, speed == 5000 */
        byte[] usb3 = new byte[18 + 9];
        usb3[0] = 18; usb3[1] = 0x01; usb3[2] = 0x00; usb3[3] = 0x03; usb3[7] = 9; usb3[17] = 1;
        usb3[18] = 9; usb3[19] = 0x02; usb3[20] = 9; usb3[21] = 0; usb3[23] = 1; usb3[25] = (byte) 0x80; usb3[26] = 50;
        UsbBridgeLogic.DescriptorSummary s3 = UsbBridgeLogic.parseDescriptorSummary(usb3);
        check(s3.valid, "USB 3.0 valid");
        check("5000".equals(s3.speedString), "USB 3.0 speed == 5000");
        check(s3.maxPowerMa == 400, "USB 3.0 maxPowerMa == 50 * 8 == 400");

        /* USB 3.1 SuperSpeed+ */
        usb3[2] = 0x10; usb3[3] = 0x03;
        check("10000".equals(UsbBridgeLogic.parseDescriptorSummary(usb3).speedString),
            "USB 3.1 speed == 10000");

        /* USB 2.0 full-speed (maxPacketSize0 = 8 -> speed 12) */
        usb3[2] = 0x00; usb3[3] = 0x02; usb3[7] = 8;
        check("12".equals(UsbBridgeLogic.parseDescriptorSummary(usb3).speedString),
            "USB 2.0 full-speed == 12");

        /* Adversarial zero-length trailing descriptor must terminate safely without infinite loop */
        byte[] zeroLoop = new byte[18 + 4];
        zeroLoop[0] = 18; zeroLoop[1] = 0x01; zeroLoop[2] = 0x00; zeroLoop[3] = 0x02; zeroLoop[7] = 64; zeroLoop[17] = 1;
        zeroLoop[18] = 0; zeroLoop[19] = 0x02; /* bLength == 0! */
        UsbBridgeLogic.DescriptorSummary sz = UsbBridgeLogic.parseDescriptorSummary(zeroLoop);
        check(sz.valid && sz.interfaces.isEmpty(), "bLength==0 breaks safely");

        /* Truncated config length overflowing buffer must terminate safely */
        byte[] truncCfg = new byte[18 + 5];
        truncCfg[0] = 18; truncCfg[1] = 0x01; truncCfg[2] = 0x00; truncCfg[3] = 0x02; truncCfg[7] = 64; truncCfg[17] = 1;
        truncCfg[18] = 9; truncCfg[19] = 0x02; /* claims 9 bytes, only 5 remain */
        UsbBridgeLogic.DescriptorSummary st = UsbBridgeLogic.parseDescriptorSummary(truncCfg);
        check(st.valid && st.configValue == 0, "truncated config stops safely");
    }

    private static void testUsbDeviceInfoAndFormatters() {
        byte[] raw = buildSampleUsb2Descriptors();
        byte[] rawOrig = raw.clone();

        UsbBridgeLogic.UsbDeviceInfo dev = new UsbBridgeLogic.UsbDeviceInfo(
            1, 2, 0x1A86, 0x7523, 0xFF, 0x01, 0x02, 2, true,
            "QinHeng\nElectronics", "CH340\tSerial\r\0Adapter", "SN-001\nEVIL=1", raw);

        /* Immutability check */
        Arrays.fill(raw, (byte) 0);
        check(Arrays.equals(dev.rawDescriptorsCopy(), rawOrig),
            "UsbDeviceInfo defensively copies input rawDescriptors");
        byte[] copyOut = dev.rawDescriptorsCopy();
        copyOut[0] = 0;
        check(dev.rawDescriptorsCopy()[0] == 18,
            "rawDescriptorsCopy returns defensive clone");

        check("/dev/bus/usb/001/002".equals(dev.devicePath()), "devicePath");
        check("1-2".equals(dev.sysfsNodeName()), "sysfsNodeName");
        check(dev.charMinor() == 1, "charMinor(1,2) == 1");
        check("1a86:7523".equals(dev.vidPidHex()), "vidPidHex");
        check(dev.bcdDevice() == 0x0264, "bcdDevice from rawDescriptors");
        check("QinHeng Electronics".equals(dev.manufacturer), "sanitized manufacturer");
        check("CH340 Serial Adapter".equals(dev.product), "sanitized product");
        check("SN-001 EVIL=1".equals(dev.serial), "sanitized serial");
        check(dev.descriptorSummary().valid, "descriptorSummary valid");

        /* Oversized rawDescriptors capped at MAX_RAW_DESC_BYTES */
        byte[] huge = new byte[UsbBridgeLogic.MAX_RAW_DESC_BYTES + 512];
        UsbBridgeLogic.UsbDeviceInfo hugeDev = new UsbBridgeLogic.UsbDeviceInfo(
            2, 3, 0x1234, 0x5678, 0, 0, 0, 1, false, null, null, null, huge);
        check(hugeDev.rawDescriptorsLength() == UsbBridgeLogic.MAX_RAW_DESC_BYTES,
            "rawDescriptors capped at MAX_RAW_DESC_BYTES");
        check("USB 1234:5678".equals(hugeDev.displayLabel()), "fallback displayLabel");

        /* Invalid bus/dev rejected */
        boolean threw = false;
        try {
            new UsbBridgeLogic.UsbDeviceInfo(0, 1, 0, 0, 0, 0, 0, 0, false, "", "", "", null);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "UsbDeviceInfo rejects invalid bus/dev");

        /* Sysfs uevent text */
        String uevent = UsbBridgeLogic.buildSysfsUeventText(dev);
        check(uevent.contains("MAJOR=189\n"), "uevent MAJOR=189");
        check(uevent.contains("MINOR=1\n"), "uevent MINOR=1");
        check(uevent.contains("DEVNAME=bus/usb/001/002\n"), "uevent DEVNAME");
        check(uevent.contains("DEVTYPE=usb_device\n"), "uevent DEVTYPE");
        check(uevent.contains("PRODUCT=1a86/7523/264\n"), "uevent PRODUCT");
        check(uevent.contains("TYPE=255/1/2\n"), "uevent TYPE");
        check(uevent.contains("BUSNUM=001\n"), "uevent BUSNUM");
        check(uevent.contains("DEVNUM=002\n"), "uevent DEVNUM");

        /* Udev data text */
        String udev = UsbBridgeLogic.buildUdevDataText(dev);
        check(udev.contains("E:MAJOR=189\n"), "udev MAJOR");
        check(udev.contains("E:MINOR=1\n"), "udev MINOR");
        check(udev.contains("E:ID_BUS=usb\n"), "udev ID_BUS");
        check(udev.contains("E:ID_VENDOR_ID=1a86\n"), "udev ID_VENDOR_ID");
        check(udev.contains("E:ID_MODEL_ID=7523\n"), "udev ID_MODEL_ID");
        check(udev.contains("E:ID_VENDOR=QinHeng Electronics\n"), "udev ID_VENDOR");
        check(udev.contains("E:ID_MODEL=CH340 Serial Adapter\n"), "udev ID_MODEL");
        check(udev.contains("E:ID_SERIAL_SHORT=SN-001 EVIL=1\n"), "udev ID_SERIAL_SHORT sanitized");
        check(!udev.contains("\nEVIL=1\n"), "udev prevents newline injection");
        check(udev.contains("E:ID_USB_INTERFACES=:ff0102:fe0102:\n"), "udev ID_USB_INTERFACES");

        /* CLI list line: strictly 5 tab-separated columns */
        String cliLine = UsbBridgeLogic.formatCliListLine(dev);
        String[] parts = cliLine.split("\t", -1);
        check(parts.length == 5, "CLI list line has exactly 5 tab-separated columns");
        check("/dev/bus/usb/001/002".equals(parts[0]), "CLI col 0 path");
        check("1a86:7523".equals(parts[1]), "CLI col 1 vid:pid");
        check("1".equals(parts[2]), "CLI col 2 perm=1");
        check("ff".equals(parts[3]), "CLI col 3 class=ff");
        check("QinHeng Electronics CH340 Serial Adapter".equals(parts[4]), "CLI col 4 label");
        check(!cliLine.contains("\n") && !cliLine.contains("\r"), "CLI line single line");
    }

    private static void testErrnoAndHelpers() {
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_OK) == 0, "OPEN_OK -> 0");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_NO_DEVICE) == -19,
            "NO_DEVICE -> -ENODEV (-19)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_DISABLED) == -13,
            "DISABLED -> -EACCES (-13)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_NO_PERMISSION) == -13,
            "NO_PERMISSION -> -EACCES (-13)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_OPEN_FAILED) == -5,
            "OPEN_FAILED -> -EIO (-5)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_BUSY_OR_LIMIT) == -24,
            "BUSY_OR_LIMIT -> -EMFILE (-24)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_INVALID_ARGS) == -22,
            "INVALID_ARGS -> -EINVAL (-22)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(UsbBridgeLogic.OPEN_ERR_SECURITY) == -1,
            "SECURITY -> -EPERM (-1)");
        check(UsbBridgeLogic.mapOpenResultToNegErrno(999) == -5, "unknown -> -EIO (-5)");

        check("".equals(UsbBridgeLogic.sanitizeSingleLine(null, 10)), "sanitize null");
        check("".equals(UsbBridgeLogic.sanitizeSingleLine("abc", 0)), "sanitize maxLen 0");
        check("hello world".equals(UsbBridgeLogic.sanitizeSingleLine("  hello\t\n\r  world  ", 32)),
            "sanitize whitespace and controls");
        check("abcde".equals(UsbBridgeLogic.sanitizeSingleLine("abcdefghij", 5)),
            "sanitize maxLen truncation");

        check("0000".equals(UsbBridgeLogic.formatHex16(0)), "formatHex16 0");
        check("0483".equals(UsbBridgeLogic.formatHex16(0x0483)), "formatHex16 0483");
        check("ffff".equals(UsbBridgeLogic.formatHex16(-1)), "formatHex16 masks 16 bits");
        check("00".equals(UsbBridgeLogic.formatHex8(0)), "formatHex8 0");
        check("0a".equals(UsbBridgeLogic.formatHex8(0x0a)), "formatHex8 0a");
        check("ff".equals(UsbBridgeLogic.formatHex8(0x1FF)), "formatHex8 masks 8 bits");
    }

    public static void main(String[] args) {
        testConstants();
        testStatusFlagsAndPolicy();
        testBusDevPathAndMinor();
        testDescriptorParser();
        testUsbDeviceInfoAndFormatters();
        testErrnoAndHelpers();
        System.out.println("UsbBridgeLogicTest PASSED (" + passed + " assertions)");
    }
}
