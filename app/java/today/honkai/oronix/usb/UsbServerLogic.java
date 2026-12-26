package today.honkai.oronix.usb;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM wire codec, payload formatters, errno mapping, and strict managed VFS entry
 * predicates for the {@code jx_vusb_proto.h} {@code SOCK_SEQPACKET} control protocol.
 *
 * Strictly zero {@code android.*} dependencies.
 */
public final class UsbServerLogic {
    public static final int VUSB_CTL_MAGIC = 0x55534231; /* "USB1" */
    public static final int VUSB_PROTO_VER = 1;
    public static final int VUSB_REQ_SIZE = 16;
    public static final int VUSB_RESP_SIZE = 16;
    public static final int VUSB_MAX_PAYLOAD_LEN = 16384;
    public static final int VUSB_MAX_UEVENT_LEN = 4096;
    public static final int VUSB_MAX_MINOR = UsbBridgeLogic.MAX_BUS_NUM * 128; /* 16256 */

    public static final int VUSB_CTL_TIMEOUT_MS = 5000;
    public static final long VUSB_PERM_WAIT_MS = 60_000L;
    public static final int MAX_UEVENT_SUBSCRIBERS = 16;
    public static final int MAX_UEVENT_CONSECUTIVE_EAGAIN = 8;

    public static final int VUSB_OP_OPEN = 1;
    public static final int VUSB_OP_LIST = 2;
    public static final int VUSB_OP_REQ_PERM = 3;
    public static final int VUSB_OP_STATUS = 4;
    public static final int VUSB_OP_SUBSCRIBE_UEVENT = 5;

    public static final int VUSB_RESP_F_HAS_FD = 1 << 0;

    public static final String UEVENT_ACTION_ADD = "add";
    public static final String UEVENT_ACTION_CHANGE = "change";
    public static final String UEVENT_ACTION_REMOVE = "remove";

    /* Negative Linux errno values used on the wire. */
    public static final int NEG_EPERM = -1;
    public static final int NEG_EIO = -5;
    public static final int NEG_EBADF = -9;
    public static final int NEG_EAGAIN = -11;
    public static final int NEG_EACCES = -13;
    public static final int NEG_ENODEV = -19;
    public static final int NEG_EINVAL = -22;
    public static final int NEG_EMFILE = -24;
    public static final int NEG_EPIPE = -32;
    public static final int NEG_EPROTO = -71;
    public static final int NEG_EOPNOTSUPP = -95;
    public static final int NEG_ECONNRESET = -104;
    public static final int NEG_ETIMEDOUT = -110;

    private static final int MAX_ERROR_HINT_BYTES = 256;

    private UsbServerLogic() {}

    public static final class CtlRequest {
        public final int magic;
        public final int version;
        public final int op;
        public final int bus;
        public final int dev;
        public final int flags;

        public CtlRequest(int magic, int version, int op, int bus, int dev, int flags) {
            this.magic = magic;
            this.version = version;
            this.op = op;
            this.bus = bus;
            this.dev = dev;
            this.flags = flags;
        }
    }

    public static final class UeventEvent {
        public final String action;
        public final UsbBridgeLogic.UsbDeviceInfo device;

        public UeventEvent(String action, UsbBridgeLogic.UsbDeviceInfo device) {
            if (!isValidUeventAction(action)) {
                throw new IllegalArgumentException("Invalid uevent action: " + action);
            }
            if (device == null) {
                throw new IllegalArgumentException("device must not be null");
            }
            this.action = action;
            this.device = device;
        }
    }

    public static boolean isValidUeventAction(String action) {
        return UEVENT_ACTION_ADD.equals(action)
            || UEVENT_ACTION_CHANGE.equals(action)
            || UEVENT_ACTION_REMOVE.equals(action);
    }

    /**
     * Computes deterministic Linux hotplug uevents transitioning from {@code prev} to {@code next}:
     * emits {@code remove} for detached or replaced devices first, then {@code add} for newly
     * attached, replacement, or newly authorized ({@code !hasPermission -> hasPermission}) devices
     * (since {@code libusb} ignores {@code ACTION=change} and discards initial unauthorized nodes
     * lacking raw descriptors), and {@code change} for other metadata updates on existing devices.
     */
    public static List<UeventEvent> diffDevicesForUevent(
            List<UsbBridgeLogic.UsbDeviceInfo> prev,
            List<UsbBridgeLogic.UsbDeviceInfo> next) {
        Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> prevMap = indexByBusDev(prev);
        Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> nextMap = indexByBusDev(next);
        if (prevMap.isEmpty() && nextMap.isEmpty()) {
            return Collections.emptyList();
        }
        List<UeventEvent> out = new ArrayList<>();
        for (Map.Entry<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> e : prevMap.entrySet()) {
            UsbBridgeLogic.UsbDeviceInfo oldDev = e.getValue();
            UsbBridgeLogic.UsbDeviceInfo newDev = nextMap.get(e.getKey());
            if (newDev == null || isDeviceIdentityReplaced(oldDev, newDev)) {
                out.add(new UeventEvent(UEVENT_ACTION_REMOVE, oldDev));
            }
        }
        for (Map.Entry<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> e : nextMap.entrySet()) {
            UsbBridgeLogic.UsbDeviceInfo newDev = e.getValue();
            UsbBridgeLogic.UsbDeviceInfo oldDev = prevMap.get(e.getKey());
            if (oldDev == null || isDeviceIdentityReplaced(oldDev, newDev)) {
                out.add(new UeventEvent(UEVENT_ACTION_ADD, newDev));
            } else if (!oldDev.hasPermission && newDev.hasPermission) {
                /* Re-emit add when a device transitions unauthorized -> authorized so libusb
                 * (both linux_udev.c and linux_netlink.c, which explicitly drop ACTION=change)
                 * enumerates the newly populated descriptors and fires DEVICE_ARRIVED. */
                out.add(new UeventEvent(UEVENT_ACTION_ADD, newDev));
            } else if (hasDeviceMetadataChanged(oldDev, newDev)) {
                out.add(new UeventEvent(UEVENT_ACTION_CHANGE, newDev));
            }
        }
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    /**
     * Encodes one Linux kernel-format NUL-delimited {@code NETLINK_KOBJECT_UEVENT} datagram
     * ({@code <= VUSB_MAX_UEVENT_LEN}) accepted directly by both {@code libudev}/{@code sd-device}
     * and {@code libusb} {@code linux_netlink.c}.
     */
    public static byte[] encodeKernelUevent(
            String action, UsbBridgeLogic.UsbDeviceInfo dev, long seqNum) {
        if (!isValidUeventAction(action)) {
            throw new IllegalArgumentException("Invalid uevent action: " + action);
        }
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        String node = dev.sysfsNodeName();
        String devPath = "/devices/virtual/usb/" + node;
        String bus3 = String.format(Locale.ROOT, "%03d", dev.busNum);
        String dev3 = String.format(Locale.ROOT, "%03d", dev.devNum);
        String productTuple = Integer.toHexString(dev.vendorId)
            + "/" + Integer.toHexString(dev.productId)
            + "/" + Integer.toHexString(dev.bcdDevice());
        long safeSeq = Math.max(1L, seqNum);

        StringBuilder sb = new StringBuilder(256);
        sb.append(action).append('@').append(devPath).append('\0');
        sb.append("ACTION=").append(action).append('\0');
        sb.append("DEVPATH=").append(devPath).append('\0');
        sb.append("SUBSYSTEM=usb\0");
        sb.append("DEVTYPE=usb_device\0");
        sb.append("MAJOR=").append(UsbBridgeLogic.USB_CHAR_MAJOR).append('\0');
        sb.append("MINOR=").append(dev.charMinor()).append('\0');
        sb.append("DEVNAME=bus/usb/").append(bus3).append('/').append(dev3).append('\0');
        sb.append("BUSNUM=").append(bus3).append('\0');
        sb.append("DEVNUM=").append(dev3).append('\0');
        sb.append("PRODUCT=").append(productTuple).append('\0');
        sb.append("TYPE=").append(dev.deviceClass).append('/')
            .append(dev.deviceSubclass).append('/')
            .append(dev.deviceProtocol).append('\0');
        sb.append("SEQNUM=").append(safeSeq).append('\0');

        byte[] raw = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (raw.length <= VUSB_MAX_UEVENT_LEN) {
            return raw;
        }
        int cut = VUSB_MAX_UEVENT_LEN;
        while (cut > 0 && raw[cut - 1] != 0) {
            cut--;
        }
        return Arrays.copyOf(raw, cut);
    }

    /**
     * Returns {@code true} when a non-blocking {@code sendUnixPacketNoWait} return code indicates
     * a permanently dead subscriber socket (any error other than transient {@code -EAGAIN}).
     */
    public static boolean isFatalSubscriberSendError(int sendRc) {
        return sendRc < 0 && sendRc != NEG_EAGAIN;
    }

    /** Counts unique valid USB devices that currently have Android USB permission granted. */
    public static int countAuthorizedDevices(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> map = indexByBusDev(devices);
        int count = 0;
        for (UsbBridgeLogic.UsbDeviceInfo d : map.values()) {
            if (d.hasPermission) count++;
        }
        return count;
    }

    private static Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> indexByBusDev(
            List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (devices == null || devices.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> map = new LinkedHashMap<>();
        int limit = Math.min(devices.size(), UsbBridgeLogic.MAX_DEVICES);
        for (int i = 0; i < limit; i++) {
            UsbBridgeLogic.UsbDeviceInfo d = devices.get(i);
            if (d == null || !UsbBridgeLogic.isValidBusDev(d.busNum, d.devNum)) continue;
            map.put(new UsbBridgeLogic.BusDev(d.busNum, d.devNum), d);
        }
        return map;
    }

    private static boolean isDeviceIdentityReplaced(
            UsbBridgeLogic.UsbDeviceInfo prev, UsbBridgeLogic.UsbDeviceInfo next) {
        if (prev.vendorId != next.vendorId || prev.productId != next.productId) {
            return true;
        }
        return !prev.serial.isEmpty() && !next.serial.isEmpty()
            && !prev.serial.equals(next.serial);
    }

    private static boolean hasDeviceMetadataChanged(
            UsbBridgeLogic.UsbDeviceInfo prev, UsbBridgeLogic.UsbDeviceInfo next) {
        if (prev.hasPermission != next.hasPermission
                || prev.deviceClass != next.deviceClass
                || prev.deviceSubclass != next.deviceSubclass
                || prev.deviceProtocol != next.deviceProtocol
                || prev.interfaceCount != next.interfaceCount
                || !prev.manufacturer.equals(next.manufacturer)
                || !prev.product.equals(next.product)
                || !prev.serial.equals(next.serial)
                || prev.rawDescriptorsLength() != next.rawDescriptorsLength()) {
            return true;
        }
        if (prev.rawDescriptorsLength() == 0) {
            return false;
        }
        return !Arrays.equals(prev.rawDescriptorsCopy(), next.rawDescriptorsCopy());
    }

    /**
     * Parses a 16-byte little-endian {@code struct vusb_ctl_req}.
     * Returns {@code null} on invalid size, magic, or protocol version.
     */
    public static CtlRequest parseRequest(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len != VUSB_REQ_SIZE || off + len > buf.length) {
            return null;
        }
        int magic = readLe32(buf, off);
        int version = readLe16(buf, off + 4);
        int op = readLe16(buf, off + 6);
        int bus = readLe16(buf, off + 8);
        int dev = readLe16(buf, off + 10);
        int flags = readLe32(buf, off + 12);
        if (magic != VUSB_CTL_MAGIC || version != VUSB_PROTO_VER) {
            return null;
        }
        return new CtlRequest(magic, version, op, bus, dev, flags);
    }

    public static byte[] encodeRequest(int op, int bus, int dev, int flags) {
        byte[] out = new byte[VUSB_REQ_SIZE];
        writeLe32(out, 0, VUSB_CTL_MAGIC);
        writeLe16(out, 4, VUSB_PROTO_VER);
        writeLe16(out, 6, op);
        writeLe16(out, 8, bus);
        writeLe16(out, 10, dev);
        writeLe32(out, 12, flags);
        return out;
    }

    /**
     * Encodes a 16-byte little-endian {@code struct vusb_ctl_resp} plus optional UTF-8 payload
     * capped to {@link #VUSB_MAX_PAYLOAD_LEN}.
     */
    public static byte[] encodeResponse(int flags, int err, byte[] payload) {
        int payloadLen = (payload != null) ? Math.min(payload.length, VUSB_MAX_PAYLOAD_LEN) : 0;
        byte[] out = new byte[VUSB_RESP_SIZE + payloadLen];
        writeLe32(out, 0, VUSB_CTL_MAGIC);
        writeLe16(out, 4, VUSB_PROTO_VER);
        writeLe16(out, 6, flags);
        writeLe32(out, 8, err);
        writeLe32(out, 12, payloadLen);
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, out, VUSB_RESP_SIZE, payloadLen);
        }
        return out;
    }

    public static byte[] encodeErrorResponse(int negErrno, String asciiHint) {
        if (asciiHint == null || asciiHint.isEmpty()) {
            return encodeResponse(0, negErrno, null);
        }
        String clean = UsbBridgeLogic.sanitizeSingleLine(asciiHint, MAX_ERROR_HINT_BYTES);
        if (clean.isEmpty()) {
            return encodeResponse(0, negErrno, null);
        }
        byte[] raw = clean.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_ERROR_HINT_BYTES) {
            byte[] clipped = new byte[MAX_ERROR_HINT_BYTES];
            System.arraycopy(raw, 0, clipped, 0, MAX_ERROR_HINT_BYTES);
            raw = clipped;
        }
        return encodeResponse(0, negErrno, raw);
    }

    /**
     * Encodes UTF-8 tab-separated lines for {@code VUSB_OP_LIST}, never splitting a line or
     * multibyte UTF-8 sequence when reaching {@link #VUSB_MAX_PAYLOAD_LEN}.
     */
    public static byte[] encodeDeviceListPayload(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (devices == null || devices.isEmpty()) {
            return new byte[0];
        }
        byte[] buf = new byte[VUSB_MAX_PAYLOAD_LEN];
        int used = 0;
        int limit = Math.min(devices.size(), UsbBridgeLogic.MAX_DEVICES);
        for (int i = 0; i < limit; i++) {
            UsbBridgeLogic.UsbDeviceInfo dev = devices.get(i);
            if (dev == null) continue;
            byte[] line = (UsbBridgeLogic.formatCliListLine(dev) + "\n").getBytes(StandardCharsets.UTF_8);
            if (used + line.length > VUSB_MAX_PAYLOAD_LEN) {
                break;
            }
            System.arraycopy(line, 0, buf, used, line.length);
            used += line.length;
        }
        byte[] out = new byte[used];
        System.arraycopy(buf, 0, out, 0, used);
        return out;
    }

    public static byte[] formatStatusPayload(
            String stateName,
            boolean enabledInOronix,
            boolean installed,
            boolean signatureValid,
            boolean bound,
            int protocolVersion,
            int statusFlags,
            int deviceCount) {
        String safeState = (stateName != null && !stateName.isEmpty())
            ? UsbBridgeLogic.sanitizeSingleLine(stateName, 64)
            : "unknown";
        String policy = bound
            ? UsbBridgeLogic.policyToPref(UsbBridgeLogic.statusPolicy(statusFlags))
            : "unknown";
        int hostSupported = (bound && UsbBridgeLogic.isUsbHostSupported(statusFlags)) ? 1 : 0;
        int safeCount = Math.max(0, Math.min(UsbBridgeLogic.MAX_DEVICES, deviceCount));
        StringBuilder sb = new StringBuilder(160);
        sb.append("state=").append(safeState).append('\n');
        sb.append("enabled=").append(enabledInOronix ? '1' : '0').append('\n');
        sb.append("installed=").append(installed ? '1' : '0').append('\n');
        sb.append("verified=").append(signatureValid ? '1' : '0').append('\n');
        sb.append("bound=").append(bound ? '1' : '0').append('\n');
        sb.append("protocol=").append(Math.max(0, protocolVersion)).append('\n');
        sb.append("usb_host=").append(hostSupported).append('\n');
        sb.append("policy=").append(policy).append('\n');
        sb.append("devices=").append(safeCount).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static int mapPermResultToNegErrno(int permResult) {
        switch (permResult) {
            case UsbBridgeLogic.PERM_GRANTED:
                return 0;
            case UsbBridgeLogic.PERM_PROMPT_SHOWN:
                return NEG_ETIMEDOUT;
            case UsbBridgeLogic.PERM_DENIED_OR_DISABLED:
                return NEG_EACCES;
            case UsbBridgeLogic.PERM_NO_DEVICE:
                return NEG_ENODEV;
            case UsbBridgeLogic.PERM_SECURITY_ERROR:
                return NEG_EPERM;
            default:
                return NEG_EIO;
        }
    }

    /**
     * Strictly matches {@code c189:<minor>} where {@code 0 <= minor < 16256} with canonical
     * decimal encoding. Ensures {@code UsbVfsManager} never touches {@code c13:*} or {@code c240:*}.
     */
    public static boolean isManagedUdevUsbEntry(String name) {
        if (name == null || !name.startsWith("c189:")) return false;
        return parseCanonicalMinor(name, 5) >= 0;
    }

    /**
     * Strictly matches {@code 189:<minor>} where {@code 0 <= minor < 16256} with canonical
     * decimal encoding. Ensures {@code UsbVfsManager} never touches {@code 13:*} or {@code 240:*}.
     */
    public static boolean isManagedSysCharUsbEntry(String name) {
        if (name == null || !name.startsWith("189:")) return false;
        return parseCanonicalMinor(name, 4) >= 0;
    }

    /** Strictly matches a 3-digit bus directory name {@code "001".."127"}. */
    public static boolean isManagedBusDirName(String name) {
        if (name == null || name.length() != 3) return false;
        int val = 0;
        for (int i = 0; i < 3; i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') return false;
            val = (val * 10) + (c - '0');
        }
        return val >= 1 && val <= UsbBridgeLogic.MAX_BUS_NUM;
    }

    /** Strictly matches a canonical sysfs USB device directory name {@code "<bus>-<dev>"}. */
    public static boolean isManagedSysUsbNodeName(String name) {
        if (name == null || name.length() < 3 || name.length() > 7) return false;
        int dash = name.indexOf('-');
        if (dash <= 0 || dash >= name.length() - 1 || name.indexOf('-', dash + 1) >= 0) {
            return false;
        }
        int bus = parseCanonicalPositiveRange(name, 0, dash, UsbBridgeLogic.MAX_BUS_NUM);
        int dev = parseCanonicalPositiveRange(name, dash + 1, name.length(), UsbBridgeLogic.MAX_DEV_NUM);
        return UsbBridgeLogic.isValidBusDev(bus, dev);
    }

    /** Strictly matches an interface directory name {@code "<nodeName>:<cfg>.<ifnum>"}. */
    public static boolean isManagedSysUsbIfaceDirName(String name, String nodeName) {
        if (name == null || !isManagedSysUsbNodeName(nodeName)) return false;
        String prefix = nodeName + ":";
        if (!name.startsWith(prefix)) return false;
        int dot = name.indexOf('.', prefix.length());
        if (dot <= prefix.length() || dot >= name.length() - 1 || name.indexOf('.', dot + 1) >= 0) {
            return false;
        }
        int cfg = parseCanonicalNonNegRange(name, prefix.length(), dot, 255);
        int ifnum = parseCanonicalNonNegRange(name, dot + 1, name.length(), 255);
        return cfg >= 0 && ifnum >= 0;
    }

    private static int parseCanonicalMinor(String s, int start) {
        return parseCanonicalNonNegRange(s, start, s.length(), VUSB_MAX_MINOR - 1);
    }

    private static int parseCanonicalPositiveRange(String s, int start, int end, int max) {
        int v = parseCanonicalNonNegRange(s, start, end, max);
        return v >= 1 ? v : -1;
    }

    private static int parseCanonicalNonNegRange(String s, int start, int end, int max) {
        int len = end - start;
        if (len <= 0 || len > 5) return -1;
        if (len > 1 && s.charAt(start) == '0') return -1;
        int val = 0;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = (val * 10) + (c - '0');
            if (val > max) return -1;
        }
        return val;
    }

    static int readLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static int readLe32(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    static void writeLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    static void writeLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}
