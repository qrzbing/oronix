package today.honkai.oronix.usb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM USB Bridge protocol constants, value models, USB descriptor parser,
 * sysfs/udev text formatters, errno mapper, and validators shared byte-for-byte
 * between {@code today.honkai.oronix} and {@code today.honkai.oronix.usbbridge}.
 *
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class UsbBridgeLogic {
    public static final String COMPANION_PACKAGE = "today.honkai.oronix.usbbridge";
    public static final String HOST_PACKAGE = "today.honkai.oronix";
    public static final String IPC_SERVICE_CLASS = "today.honkai.oronix.usbbridge.UsbBridgeIpcService";
    public static final String SETUP_ACTIVITY_CLASS = "today.honkai.oronix.usbbridge.UsbBridgeSetupActivity";
    public static final String ATTACH_ACTIVITY_CLASS = "today.honkai.oronix.usbbridge.UsbBridgeAttachActivity";
    public static final String META_PROTOCOL_VERSION = "today.honkai.oronix.usbbridge.PROTOCOL_VERSION";

    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_DEVICES = 32;
    public static final int MAX_RAW_DESC_BYTES = 16384;
    public static final int MAX_STRING_LEN = 128;
    public static final int USB_CHAR_MAJOR = 189;
    public static final int MAX_BUS_NUM = 127;
    public static final int MAX_DEV_NUM = 127;

    /* Companion-owned local policy ceiling. */
    public static final int POLICY_OFF = 0;
    public static final int POLICY_ASK = 1;
    public static final int POLICY_ALLOW_ATTACH = 2;

    /* Status flags bitmask. */
    public static final int STATUS_USB_HOST_SUPPORTED = 1 << 0;
    public static final int STATUS_SERVICE_READY = 1 << 1;
    public static final int STATUS_ATTACH_HANDLER_ENABLED = 1 << 2;
    public static final int STATUS_POLICY_SHIFT = 8;
    public static final int STATUS_POLICY_MASK = 0x3 << 8;
    public static final int STATUS_ATTACHED_COUNT_SHIFT = 16;
    public static final int STATUS_ATTACHED_COUNT_MASK = 0x3F << 16;

    /* Open result codes. */
    public static final int OPEN_OK = 0;
    public static final int OPEN_ERR_DISABLED = 1;
    public static final int OPEN_ERR_NO_DEVICE = 2;
    public static final int OPEN_ERR_NO_PERMISSION = 3;
    public static final int OPEN_ERR_OPEN_FAILED = 4;
    public static final int OPEN_ERR_BUSY_OR_LIMIT = 5;
    public static final int OPEN_ERR_INVALID_ARGS = 6;
    public static final int OPEN_ERR_SECURITY = 7;

    /* Permission request result codes. */
    public static final int PERM_GRANTED = 0;
    public static final int PERM_PROMPT_SHOWN = 1;
    public static final int PERM_DENIED_OR_DISABLED = 2;
    public static final int PERM_NO_DEVICE = 3;
    public static final int PERM_SECURITY_ERROR = 4;

    /* Device change reason codes. */
    public static final int REASON_ATTACHED = 1;
    public static final int REASON_DETACHED = 2;
    public static final int REASON_PERMISSION = 3;
    public static final int REASON_POLICY = 4;
    public static final int REASON_REFRESH = 5;

    private static final String DEV_BUS_USB_PREFIX = "/dev/bus/usb/";
    private static final int MAX_PARSED_INTERFACES = 64;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private UsbBridgeLogic() {}

    /* ======================== VALUE CLASSES ======================== */

    public static final class BusDev {
        public final int bus;
        public final int dev;

        public BusDev(int bus, int dev) {
            this.bus = bus;
            this.dev = dev;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BusDev)) return false;
            BusDev other = (BusDev) o;
            return bus == other.bus && dev == other.dev;
        }

        @Override
        public int hashCode() {
            return (bus * 31) + dev;
        }

        @Override
        public String toString() {
            return bus + ":" + dev;
        }
    }

    public static final class InterfaceDesc {
        public final int interfaceNumber;
        public final int interfaceClass;
        public final int interfaceSubclass;
        public final int interfaceProtocol;
        public final int numEndpoints;

        public InterfaceDesc(
                int interfaceNumber,
                int interfaceClass,
                int interfaceSubclass,
                int interfaceProtocol,
                int numEndpoints) {
            this.interfaceNumber = interfaceNumber & 0xFF;
            this.interfaceClass = interfaceClass & 0xFF;
            this.interfaceSubclass = interfaceSubclass & 0xFF;
            this.interfaceProtocol = interfaceProtocol & 0xFF;
            this.numEndpoints = numEndpoints & 0xFF;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof InterfaceDesc)) return false;
            InterfaceDesc that = (InterfaceDesc) o;
            return interfaceNumber == that.interfaceNumber
                && interfaceClass == that.interfaceClass
                && interfaceSubclass == that.interfaceSubclass
                && interfaceProtocol == that.interfaceProtocol
                && numEndpoints == that.numEndpoints;
        }

        @Override
        public int hashCode() {
            int h = interfaceNumber;
            h = 31 * h + interfaceClass;
            h = 31 * h + interfaceSubclass;
            h = 31 * h + interfaceProtocol;
            h = 31 * h + numEndpoints;
            return h;
        }

        @Override
        public String toString() {
            return "InterfaceDesc{"
                + "num=" + interfaceNumber
                + ", cls=0x" + formatHex8(interfaceClass)
                + ", sub=0x" + formatHex8(interfaceSubclass)
                + ", proto=0x" + formatHex8(interfaceProtocol)
                + ", eps=" + numEndpoints + '}';
        }
    }

    public static final class DescriptorSummary {
        public static final DescriptorSummary INVALID = new DescriptorSummary(
            false, 0, 0, 0, 0, 0, 0, "12", Collections.emptyList());

        public final boolean valid;
        public final int bcdUsb;
        public final int maxPacketSize0;
        public final int numConfigurations;
        public final int configValue;
        public final int bmAttributes;
        public final int maxPowerMa;
        public final String speedString;
        public final List<InterfaceDesc> interfaces;

        public DescriptorSummary(
                boolean valid,
                int bcdUsb,
                int maxPacketSize0,
                int numConfigurations,
                int configValue,
                int bmAttributes,
                int maxPowerMa,
                String speedString,
                List<InterfaceDesc> interfaces) {
            this.valid = valid;
            this.bcdUsb = bcdUsb & 0xFFFF;
            this.maxPacketSize0 = maxPacketSize0 & 0xFF;
            this.numConfigurations = numConfigurations & 0xFF;
            this.configValue = configValue & 0xFF;
            this.bmAttributes = bmAttributes & 0xFF;
            this.maxPowerMa = Math.max(0, maxPowerMa);
            this.speedString = (speedString != null && !speedString.isEmpty()) ? speedString : "12";
            if (interfaces == null || interfaces.isEmpty()) {
                this.interfaces = Collections.emptyList();
            } else {
                this.interfaces = Collections.unmodifiableList(new ArrayList<>(interfaces));
            }
        }
    }

    public static final class UsbDeviceInfo {
        public final int busNum;
        public final int devNum;
        public final int vendorId;
        public final int productId;
        public final int deviceClass;
        public final int deviceSubclass;
        public final int deviceProtocol;
        public final int interfaceCount;
        public final boolean hasPermission;
        public final String manufacturer;
        public final String product;
        public final String serial;
        private final byte[] rawDescriptors;
        private final DescriptorSummary summary;

        public UsbDeviceInfo(
                int busNum,
                int devNum,
                int vendorId,
                int productId,
                int deviceClass,
                int deviceSubclass,
                int deviceProtocol,
                int interfaceCount,
                boolean hasPermission,
                String manufacturer,
                String product,
                String serial,
                byte[] rawDescriptors) {
            if (!isValidBusDev(busNum, devNum)) {
                throw new IllegalArgumentException(
                    "Invalid USB bus/dev: " + busNum + "/" + devNum);
            }
            this.busNum = busNum;
            this.devNum = devNum;
            this.vendorId = vendorId & 0xFFFF;
            this.productId = productId & 0xFFFF;
            this.deviceClass = deviceClass & 0xFF;
            this.deviceSubclass = deviceSubclass & 0xFF;
            this.deviceProtocol = deviceProtocol & 0xFF;
            this.interfaceCount = Math.max(0, Math.min(255, interfaceCount));
            this.hasPermission = hasPermission;
            this.manufacturer = sanitizeSingleLine(manufacturer, MAX_STRING_LEN);
            this.product = sanitizeSingleLine(product, MAX_STRING_LEN);
            this.serial = sanitizeSingleLine(serial, MAX_STRING_LEN);
            if (rawDescriptors == null || rawDescriptors.length == 0) {
                this.rawDescriptors = EMPTY_BYTES;
            } else {
                int len = Math.min(rawDescriptors.length, MAX_RAW_DESC_BYTES);
                byte[] copy = new byte[len];
                System.arraycopy(rawDescriptors, 0, copy, 0, len);
                this.rawDescriptors = copy;
            }
            this.summary = parseDescriptorSummary(this.rawDescriptors);
        }

        public String devicePath() {
            return formatDevicePath(busNum, devNum);
        }

        public String sysfsNodeName() {
            return formatSysfsNodeName(busNum, devNum);
        }

        public int charMinor() {
            return usbCharMinor(busNum, devNum);
        }

        public String vidPidHex() {
            return formatHex16(vendorId) + ":" + formatHex16(productId);
        }

        public DescriptorSummary descriptorSummary() {
            return summary;
        }

        public byte[] rawDescriptorsCopy() {
            return rawDescriptors.length == 0 ? EMPTY_BYTES : rawDescriptors.clone();
        }

        public int rawDescriptorsLength() {
            return rawDescriptors.length;
        }

        public int bcdDevice() {
            return extractBcdDevice(rawDescriptors);
        }

        public String displayLabel() {
            if (!manufacturer.isEmpty() && !product.isEmpty()) {
                if (product.toLowerCase(Locale.ROOT).startsWith(manufacturer.toLowerCase(Locale.ROOT))) {
                    return product;
                }
                return sanitizeSingleLine(manufacturer + " " + product, MAX_STRING_LEN);
            }
            if (!product.isEmpty()) return product;
            if (!manufacturer.isEmpty()) return manufacturer;
            return "USB " + vidPidHex();
        }
    }

    /* ======================== STATUS FLAGS & POLICY ======================== */

    public static int packStatusFlags(
            boolean usbHostSupported,
            boolean serviceReady,
            boolean attachHandlerEnabled,
            int policy,
            int attachedCount) {
        int flags = 0;
        if (usbHostSupported) flags |= STATUS_USB_HOST_SUPPORTED;
        if (serviceReady) flags |= STATUS_SERVICE_READY;
        if (attachHandlerEnabled) flags |= STATUS_ATTACH_HANDLER_ENABLED;
        int normPolicy = normalizePolicy(policy);
        int clampedCount = Math.max(0, Math.min(MAX_DEVICES, attachedCount));
        flags |= (normPolicy & 0x3) << STATUS_POLICY_SHIFT;
        flags |= (clampedCount & 0x3F) << STATUS_ATTACHED_COUNT_SHIFT;
        return flags;
    }

    public static int statusPolicy(int statusFlags) {
        return normalizePolicy((statusFlags & STATUS_POLICY_MASK) >>> STATUS_POLICY_SHIFT);
    }

    public static int statusAttachedCount(int statusFlags) {
        return (statusFlags & STATUS_ATTACHED_COUNT_MASK) >>> STATUS_ATTACHED_COUNT_SHIFT;
    }

    public static boolean isUsbHostSupported(int statusFlags) {
        return (statusFlags & STATUS_USB_HOST_SUPPORTED) != 0;
    }

    public static boolean isServiceReady(int statusFlags) {
        return (statusFlags & STATUS_SERVICE_READY) != 0;
    }

    public static boolean isAttachHandlerEnabled(int statusFlags) {
        return (statusFlags & STATUS_ATTACH_HANDLER_ENABLED) != 0;
    }

    public static int normalizePolicy(int policy) {
        if (policy == POLICY_OFF || policy == POLICY_ASK || policy == POLICY_ALLOW_ATTACH) {
            return policy;
        }
        return POLICY_ASK;
    }

    public static String policyToPref(int policy) {
        int norm = normalizePolicy(policy);
        if (norm == POLICY_OFF) return "off";
        if (norm == POLICY_ALLOW_ATTACH) return "allow_attach";
        return "ask";
    }

    public static int policyFromPref(String raw) {
        if (raw == null) return POLICY_ASK;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("off".equals(s)) return POLICY_OFF;
        if ("allow_attach".equals(s)) return POLICY_ALLOW_ATTACH;
        return POLICY_ASK;
    }

    /* ======================== BUS / DEV / PATH HELPERS ======================== */

    public static boolean isValidBusDev(int bus, int dev) {
        return bus >= 1 && bus <= MAX_BUS_NUM && dev >= 1 && dev <= MAX_DEV_NUM;
    }

    /**
     * Strictly parses {@code /dev/bus/usb/BBB/DDD} (exact 3 ASCII digits each,
     * range {@code 001..127}). Returns {@code null} on any malformed input.
     */
    public static BusDev parseBusDevFromDeviceName(String name) {
        if (name == null || name.length() != DEV_BUS_USB_PREFIX.length() + 7) {
            return null;
        }
        if (!name.startsWith(DEV_BUS_USB_PREFIX)) {
            return null;
        }
        int base = DEV_BUS_USB_PREFIX.length();
        if (name.charAt(base + 3) != '/') {
            return null;
        }
        int bus = parseExact3AsciiDigits(name, base);
        int dev = parseExact3AsciiDigits(name, base + 4);
        if (!isValidBusDev(bus, dev)) {
            return null;
        }
        return new BusDev(bus, dev);
    }

    private static int parseExact3AsciiDigits(String s, int offset) {
        int val = 0;
        for (int i = 0; i < 3; i++) {
            char c = s.charAt(offset + i);
            if (c < '0' || c > '9') return -1;
            val = (val * 10) + (c - '0');
        }
        return val;
    }

    public static String formatDevicePath(int bus, int dev) {
        if (!isValidBusDev(bus, dev)) {
            throw new IllegalArgumentException("Invalid USB bus/dev: " + bus + "/" + dev);
        }
        return String.format(Locale.ROOT, "/dev/bus/usb/%03d/%03d", bus, dev);
    }

    public static String formatSysfsNodeName(int bus, int dev) {
        if (!isValidBusDev(bus, dev)) {
            throw new IllegalArgumentException("Invalid USB bus/dev: " + bus + "/" + dev);
        }
        return bus + "-" + dev;
    }

    public static int usbCharMinor(int bus, int dev) {
        if (!isValidBusDev(bus, dev)) {
            throw new IllegalArgumentException("Invalid USB bus/dev: " + bus + "/" + dev);
        }
        return ((bus - 1) * 128) + (dev - 1);
    }

    /* ======================== DESCRIPTOR PARSER ======================== */

    /**
     * Bounds-checked parser for raw USB descriptors returned by
     * {@code UsbDeviceConnection.getRawDescriptors()}: reads the 18-byte USB device
     * descriptor, the first configuration descriptor, and its interface descriptors.
     */
    public static DescriptorSummary parseDescriptorSummary(byte[] raw) {
        if (raw == null || raw.length < 18) {
            return DescriptorSummary.INVALID;
        }
        int devLen = raw[0] & 0xFF;
        int devType = raw[1] & 0xFF;
        if (devLen < 18 || devLen > raw.length || devType != 0x01) {
            return DescriptorSummary.INVALID;
        }

        int bcdUsb = (raw[2] & 0xFF) | ((raw[3] & 0xFF) << 8);
        int maxPacketSize0 = raw[7] & 0xFF;
        int numConfigurations = raw[17] & 0xFF;
        String speedString = inferSpeedString(bcdUsb, maxPacketSize0);

        int configValue = 0;
        int bmAttributes = 0;
        int maxPowerMa = 0;
        boolean seenFirstConfig = false;
        int configEnd = raw.length;
        Map<Integer, InterfaceDesc> ifaceByNum = new LinkedHashMap<>();

        int pos = devLen;
        while (pos + 2 <= raw.length) {
            int bLength = raw[pos] & 0xFF;
            int bDescType = raw[pos + 1] & 0xFF;
            if (bLength < 2 || pos + bLength > raw.length) {
                break;
            }
            if (bDescType == 0x02 && bLength >= 9) {
                if (seenFirstConfig) {
                    break;
                }
                seenFirstConfig = true;
                int wTotalLength = (raw[pos + 2] & 0xFF) | ((raw[pos + 3] & 0xFF) << 8);
                int cfgLen = Math.max(bLength, wTotalLength);
                configEnd = Math.min(raw.length, pos + cfgLen);
                configValue = raw[pos + 5] & 0xFF;
                bmAttributes = raw[pos + 7] & 0xFF;
                int bMaxPower = raw[pos + 8] & 0xFF;
                maxPowerMa = (bcdUsb >= 0x0300) ? (bMaxPower * 8) : (bMaxPower * 2);
            } else if (seenFirstConfig && bDescType == 0x04 && bLength >= 9) {
                if (pos + bLength > configEnd) {
                    break;
                }
                int ifaceNum = raw[pos + 2] & 0xFF;
                int altSetting = raw[pos + 3] & 0xFF;
                int numEndpoints = raw[pos + 4] & 0xFF;
                int ifaceClass = raw[pos + 5] & 0xFF;
                int ifaceSub = raw[pos + 6] & 0xFF;
                int ifaceProto = raw[pos + 7] & 0xFF;
                if (ifaceByNum.size() < MAX_PARSED_INTERFACES) {
                    if (altSetting == 0 || !ifaceByNum.containsKey(ifaceNum)) {
                        ifaceByNum.put(
                            ifaceNum,
                            new InterfaceDesc(ifaceNum, ifaceClass, ifaceSub, ifaceProto, numEndpoints));
                    }
                }
            }
            pos += bLength;
            if (seenFirstConfig && pos >= configEnd) {
                break;
            }
        }

        List<InterfaceDesc> ifaces = new ArrayList<>(ifaceByNum.values());
        return new DescriptorSummary(
            true, bcdUsb, maxPacketSize0, numConfigurations,
            configValue, bmAttributes, maxPowerMa, speedString, ifaces);
    }

    private static int extractBcdDevice(byte[] raw) {
        if (raw == null || raw.length < 18) return 0;
        int devLen = raw[0] & 0xFF;
        int devType = raw[1] & 0xFF;
        if (devLen < 18 || devLen > raw.length || devType != 0x01) return 0;
        return (raw[12] & 0xFF) | ((raw[13] & 0xFF) << 8);
    }

    private static String inferSpeedString(int bcdUsb, int maxPacketSize0) {
        if (bcdUsb >= 0x0310) return "10000";
        if (bcdUsb >= 0x0300) return "5000";
        if (bcdUsb >= 0x0200 && maxPacketSize0 == 64) return "480";
        return "12";
    }

    /* ======================== ERRNO & TEXT FORMATTERS ======================== */

    public static int mapOpenResultToNegErrno(int openResult) {
        switch (openResult) {
            case OPEN_OK:
                return 0;
            case OPEN_ERR_NO_DEVICE:
                return -19; /* -ENODEV */
            case OPEN_ERR_DISABLED:
            case OPEN_ERR_NO_PERMISSION:
                return -13; /* -EACCES */
            case OPEN_ERR_OPEN_FAILED:
                return -5;  /* -EIO */
            case OPEN_ERR_BUSY_OR_LIMIT:
                return -24; /* -EMFILE */
            case OPEN_ERR_INVALID_ARGS:
                return -22; /* -EINVAL */
            case OPEN_ERR_SECURITY:
                return -1;  /* -EPERM */
            default:
                return -5;  /* -EIO */
        }
    }

    public static String buildSysfsUeventText(UsbDeviceInfo dev) {
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        String bus3 = String.format(Locale.ROOT, "%03d", dev.busNum);
        String dev3 = String.format(Locale.ROOT, "%03d", dev.devNum);
        String productTuple = Integer.toHexString(dev.vendorId)
            + "/" + Integer.toHexString(dev.productId)
            + "/" + Integer.toHexString(dev.bcdDevice());
        StringBuilder sb = new StringBuilder(192);
        sb.append("MAJOR=").append(USB_CHAR_MAJOR).append('\n');
        sb.append("MINOR=").append(dev.charMinor()).append('\n');
        sb.append("DEVNAME=bus/usb/").append(bus3).append('/').append(dev3).append('\n');
        sb.append("DEVTYPE=usb_device\n");
        sb.append("DRIVER=usb\n");
        sb.append("PRODUCT=").append(productTuple).append('\n');
        sb.append("TYPE=").append(dev.deviceClass).append('/')
            .append(dev.deviceSubclass).append('/')
            .append(dev.deviceProtocol).append('\n');
        sb.append("BUSNUM=").append(bus3).append('\n');
        sb.append("DEVNUM=").append(dev3).append('\n');
        return sb.toString();
    }

    public static String buildUdevDataText(UsbDeviceInfo dev) {
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        String bus3 = String.format(Locale.ROOT, "%03d", dev.busNum);
        String dev3 = String.format(Locale.ROOT, "%03d", dev.devNum);
        StringBuilder sb = new StringBuilder(256);
        sb.append("E:MAJOR=").append(USB_CHAR_MAJOR).append('\n');
        sb.append("E:MINOR=").append(dev.charMinor()).append('\n');
        sb.append("E:SUBSYSTEM=usb\n");
        sb.append("E:DEVTYPE=usb_device\n");
        sb.append("E:DEVNAME=").append(dev.devicePath()).append('\n');
        sb.append("E:BUSNUM=").append(bus3).append('\n');
        sb.append("E:DEVNUM=").append(dev3).append('\n');
        sb.append("E:ID_BUS=usb\n");
        sb.append("E:ID_VENDOR_ID=").append(formatHex16(dev.vendorId)).append('\n');
        sb.append("E:ID_MODEL_ID=").append(formatHex16(dev.productId)).append('\n');
        if (!dev.manufacturer.isEmpty()) {
            sb.append("E:ID_VENDOR=").append(dev.manufacturer).append('\n');
        }
        if (!dev.product.isEmpty()) {
            sb.append("E:ID_MODEL=").append(dev.product).append('\n');
        }
        if (!dev.serial.isEmpty()) {
            sb.append("E:ID_SERIAL_SHORT=").append(dev.serial).append('\n');
        }
        DescriptorSummary sum = dev.descriptorSummary();
        if (sum.valid && !sum.interfaces.isEmpty()) {
            sb.append("E:ID_USB_INTERFACES=:");
            for (int i = 0; i < sum.interfaces.size(); i++) {
                InterfaceDesc id = sum.interfaces.get(i);
                sb.append(formatHex8(id.interfaceClass))
                    .append(formatHex8(id.interfaceSubclass))
                    .append(formatHex8(id.interfaceProtocol))
                    .append(':');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * Formats one tab-separated device list line:
     * {@code <path>\t<vid:pid>\t<perm:0|1>\t<class:02x>\t<label>}.
     */
    public static String formatCliListLine(UsbDeviceInfo dev) {
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        String label = sanitizeSingleLine(dev.displayLabel(), MAX_STRING_LEN);
        return dev.devicePath()
            + '\t' + dev.vidPidHex()
            + '\t' + (dev.hasPermission ? '1' : '0')
            + '\t' + formatHex8(dev.deviceClass)
            + '\t' + label;
    }

    public static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null || maxLen <= 0) return "";
        int n = raw.length();
        StringBuilder sb = new StringBuilder(Math.min(n, maxLen));
        boolean prevSpace = true;
        for (int i = 0; i < n && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else if (c == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return sb.substring(0, end);
    }

    public static String formatHex16(int v) {
        return String.format(Locale.ROOT, "%04x", v & 0xFFFF);
    }

    public static String formatHex8(int v) {
        return String.format(Locale.ROOT, "%02x", v & 0xFF);
    }
}
