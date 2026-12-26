package today.honkai.oronix.usb;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.core.PosixFs;

/**
 * Symlink-safe virtual USB filesystem projector for Linux containers:
 * <ul>
 *   <li>{@code <vusbDir>/dev/<BBB>/<DDD>} — 0-byte regular placeholder files patched by
 *       {@code libjanux.so} into char device {@code 189:<minor>} ({@code 0660})</li>
 *   <li>{@code <vusbDir>/sys-dev-usb/<bus>-<dev>/} — canonical {@code /sys/devices/virtual/usb/}
 *       device directories with sysfs attributes, raw binary {@code descriptors},
 *       {@code subsystem -> ../../../../bus/usb}, and interface subdirs
 *       {@code <bus>-<dev>:<cfg>.<ifnum>/} (required by {@code systemd}/{@code libudev} + {@code libusb})</li>
 *   <li>{@code <vusbDir>/sys-usb-devices/<bus>-<dev>} — symlinks to
 *       {@code ../../../devices/virtual/usb/<bus>-<dev>} bound at {@code /sys/bus/usb/devices}</li>
 *   <li>{@code <udevDataDir>/c189:<minor>} — udev database files (prunes ONLY {@code c189:*},
 *       never touching {@code c13:*} or {@code c240:*} owned by {@code vinput})</li>
 *   <li>{@code <sysDevCharDir>/189:<minor>} — symlinks to
 *       {@code ../../devices/virtual/usb/<bus>-<dev>} (prunes ONLY {@code 189:*})</li>
 * </ul>
 */
final class UsbVfsManager {
    private static final int DIR_MODE = 0700;
    private static final int FILE_MODE = 0600;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private UsbVfsManager() {}

    static boolean prepareDirectories(File vusbDir, File udevDataDir, File sysDevCharDir) {
        if (vusbDir == null || udevDataDir == null || sysDevCharDir == null) return false;
        File devDir = new File(vusbDir, "dev");
        File sysDevUsbDir = new File(vusbDir, "sys-dev-usb");
        File sysUsbDir = new File(vusbDir, "sys-usb-devices");
        return PosixFs.ensurePrivateDirNoFollow(vusbDir, DIR_MODE)
            && PosixFs.ensurePrivateDirNoFollow(devDir, DIR_MODE)
            && PosixFs.ensurePrivateDirNoFollow(sysDevUsbDir, DIR_MODE)
            && PosixFs.ensurePrivateDirNoFollow(sysUsbDir, DIR_MODE)
            && PosixFs.ensurePrivateDirNoFollow(udevDataDir, DIR_MODE)
            && PosixFs.ensurePrivateDirNoFollow(sysDevCharDir, DIR_MODE);
    }

    static void sync(
            File vusbDir,
            File udevDataDir,
            File sysDevCharDir,
            List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (!prepareDirectories(vusbDir, udevDataDir, sysDevCharDir)) return;

        Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> dedup = new LinkedHashMap<>();
        if (devices != null) {
            int limit = Math.min(devices.size(), UsbBridgeLogic.MAX_DEVICES);
            for (int i = 0; i < limit; i++) {
                UsbBridgeLogic.UsbDeviceInfo d = devices.get(i);
                if (d == null || !UsbBridgeLogic.isValidBusDev(d.busNum, d.devNum)) continue;
                dedup.put(new UsbBridgeLogic.BusDev(d.busNum, d.devNum), d);
            }
        }

        File devDir = new File(vusbDir, "dev");
        File sysDevUsbDir = new File(vusbDir, "sys-dev-usb");
        File sysUsbDir = new File(vusbDir, "sys-usb-devices");
        syncDevTree(devDir, dedup);
        syncSysUsbTree(sysDevUsbDir, dedup);
        syncSysUsbBusLinks(sysUsbDir, dedup);
        syncUdevData(udevDataDir, dedup);
        syncSysDevChar(sysDevCharDir, dedup);
    }

    /**
     * Removes ONLY USB-owned {@code c189:*} and {@code 189:*} entries from shared directories,
     * preserving any {@code vinput} ({@code c13:*} / {@code c240:*}) entries intact.
     */
    static void cleanupSharedEntries(File udevDataDir, File sysDevCharDir) {
        if (udevDataDir != null && udevDataDir.isDirectory() && !PosixFs.isSymlink(udevDataDir)) {
            File[] children = udevDataDir.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (UsbServerLogic.isManagedUdevUsbEntry(c.getName())) {
                        PosixFs.removeIfFileOrSymlink(c);
                    }
                }
            }
        }
        if (sysDevCharDir != null && sysDevCharDir.isDirectory() && !PosixFs.isSymlink(sysDevCharDir)) {
            File[] children = sysDevCharDir.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (UsbServerLogic.isManagedSysCharUsbEntry(c.getName())) {
                        PosixFs.removeIfFileOrSymlink(c);
                    }
                }
            }
        }
    }

    private static void syncDevTree(
            File devDir, Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> devs) {
        Map<String, Set<String>> expectedByBus = new HashMap<>();
        for (UsbBridgeLogic.UsbDeviceInfo d : devs.values()) {
            String busName = String.format(Locale.ROOT, "%03d", d.busNum);
            String devName = String.format(Locale.ROOT, "%03d", d.devNum);
            if (!UsbServerLogic.isManagedBusDirName(busName)
                    || !UsbServerLogic.isManagedBusDirName(devName)) {
                continue;
            }
            Set<String> devNames = expectedByBus.get(busName);
            if (devNames == null) {
                devNames = new HashSet<>();
                expectedByBus.put(busName, devNames);
            }
            devNames.add(devName);

            File busDir = new File(devDir, busName);
            if (PosixFs.ensurePrivateDirNoFollow(busDir, DIR_MODE)) {
                ensureZeroByteRegularFile(new File(busDir, devName));
            }
        }

        File[] busEntries = devDir.listFiles();
        if (busEntries == null) return;
        for (File busEntry : busEntries) {
            String busName = busEntry.getName();
            Set<String> expectedDevs = expectedByBus.get(busName);
            if (expectedDevs == null || expectedDevs.isEmpty() || PosixFs.isSymlink(busEntry) || !busEntry.isDirectory()) {
                PosixFs.deleteRecursive(busEntry);
                continue;
            }
            File[] devEntries = busEntry.listFiles();
            if (devEntries != null) {
                for (File de : devEntries) {
                    if (!expectedDevs.contains(de.getName())) {
                        PosixFs.deleteRecursive(de);
                    }
                }
            }
            if (PosixFs.isDirEmpty(busEntry)) {
                PosixFs.deleteRecursive(busEntry);
            }
        }
    }

    private static void syncSysUsbTree(
            File sysUsbDir, Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> devs) {
        Set<String> expectedNodes = new HashSet<>();
        for (UsbBridgeLogic.UsbDeviceInfo d : devs.values()) {
            String nodeName = d.sysfsNodeName();
            if (!UsbServerLogic.isManagedSysUsbNodeName(nodeName)) continue;
            expectedNodes.add(nodeName);

            File nodeDir = new File(sysUsbDir, nodeName);
            if (!PosixFs.ensurePrivateDirNoFollow(nodeDir, DIR_MODE)) continue;

            UsbBridgeLogic.DescriptorSummary sum = d.descriptorSummary();
            int numCfg = (sum.valid && sum.numConfigurations > 0) ? sum.numConfigurations : 1;
            int cfgVal = (sum.valid && sum.configValue > 0) ? sum.configValue : 1;
            String speed = sum.valid ? sum.speedString : "12";

            writeTextQuietly(new File(nodeDir, "busnum"), d.busNum + "\n");
            writeTextQuietly(new File(nodeDir, "devnum"), d.devNum + "\n");
            writeTextQuietly(new File(nodeDir, "idVendor"), UsbBridgeLogic.formatHex16(d.vendorId) + "\n");
            writeTextQuietly(new File(nodeDir, "idProduct"), UsbBridgeLogic.formatHex16(d.productId) + "\n");
            writeTextQuietly(new File(nodeDir, "bcdDevice"), UsbBridgeLogic.formatHex16(d.bcdDevice()) + "\n");
            writeTextQuietly(new File(nodeDir, "bDeviceClass"), UsbBridgeLogic.formatHex8(d.deviceClass) + "\n");
            writeTextQuietly(new File(nodeDir, "bDeviceSubClass"), UsbBridgeLogic.formatHex8(d.deviceSubclass) + "\n");
            writeTextQuietly(new File(nodeDir, "bDeviceProtocol"), UsbBridgeLogic.formatHex8(d.deviceProtocol) + "\n");
            writeTextQuietly(new File(nodeDir, "bNumConfigurations"), numCfg + "\n");
            writeTextQuietly(new File(nodeDir, "bConfigurationValue"), cfgVal + "\n");
            writeTextQuietly(new File(nodeDir, "speed"), speed + "\n");
            writeTextQuietly(new File(nodeDir, "authorized"), "1\n");
            writeTextQuietly(new File(nodeDir, "dev"),
                UsbBridgeLogic.USB_CHAR_MAJOR + ":" + d.charMinor() + "\n");
            writeTextQuietly(new File(nodeDir, "uevent"), UsbBridgeLogic.buildSysfsUeventText(d));
            ensureSymlinkTarget(new File(nodeDir, "subsystem"), "../../../../bus/usb");

            if (sum.valid) {
                writeTextQuietly(new File(nodeDir, "bMaxPacketSize0"), sum.maxPacketSize0 + "\n");
                writeTextQuietly(new File(nodeDir, "bmAttributes"),
                    UsbBridgeLogic.formatHex8(sum.bmAttributes) + "\n");
                writeTextQuietly(new File(nodeDir, "bMaxPower"), sum.maxPowerMa + "mA\n");
                writeTextQuietly(new File(nodeDir, "bNumInterfaces"),
                    String.format(Locale.ROOT, "%2d\n", Math.max(d.interfaceCount, sum.interfaces.size())));
            } else {
                PosixFs.removeIfFileOrSymlink(new File(nodeDir, "bMaxPacketSize0"));
                PosixFs.removeIfFileOrSymlink(new File(nodeDir, "bmAttributes"));
                PosixFs.removeIfFileOrSymlink(new File(nodeDir, "bMaxPower"));
                PosixFs.removeIfFileOrSymlink(new File(nodeDir, "bNumInterfaces"));
            }

            writeOptionalText(new File(nodeDir, "manufacturer"), d.manufacturer);
            writeOptionalText(new File(nodeDir, "product"), d.product);
            writeOptionalText(new File(nodeDir, "serial"), d.serial);

            File descFile = new File(nodeDir, "descriptors");
            if (d.rawDescriptorsLength() > 0) {
                writeBytesQuietly(descFile, d.rawDescriptorsCopy());
            } else {
                PosixFs.removeIfFileOrSymlink(descFile);
            }

            Set<String> expectedIfaceDirs = new HashSet<>();
            if (sum.valid && !sum.interfaces.isEmpty()) {
                String prodTuple = Integer.toHexString(d.vendorId)
                    + "/" + Integer.toHexString(d.productId)
                    + "/" + Integer.toHexString(d.bcdDevice());
                String typeTuple = d.deviceClass + "/" + d.deviceSubclass + "/" + d.deviceProtocol;
                for (UsbBridgeLogic.InterfaceDesc iface : sum.interfaces) {
                    String ifDirName = nodeName + ":" + cfgVal + "." + iface.interfaceNumber;
                    if (!UsbServerLogic.isManagedSysUsbIfaceDirName(ifDirName, nodeName)) continue;
                    expectedIfaceDirs.add(ifDirName);
                    File ifDir = new File(nodeDir, ifDirName);
                    if (!PosixFs.ensurePrivateDirNoFollow(ifDir, DIR_MODE)) continue;
                    writeTextQuietly(new File(ifDir, "bInterfaceNumber"),
                        UsbBridgeLogic.formatHex8(iface.interfaceNumber) + "\n");
                    writeTextQuietly(new File(ifDir, "bAlternateSetting"), " 0\n");
                    writeTextQuietly(new File(ifDir, "bInterfaceClass"),
                        UsbBridgeLogic.formatHex8(iface.interfaceClass) + "\n");
                    writeTextQuietly(new File(ifDir, "bInterfaceSubClass"),
                        UsbBridgeLogic.formatHex8(iface.interfaceSubclass) + "\n");
                    writeTextQuietly(new File(ifDir, "bInterfaceProtocol"),
                        UsbBridgeLogic.formatHex8(iface.interfaceProtocol) + "\n");
                    writeTextQuietly(new File(ifDir, "bNumEndpoints"),
                        UsbBridgeLogic.formatHex8(iface.numEndpoints) + "\n");
                    String ifUevent = "DEVTYPE=usb_interface\n"
                        + "PRODUCT=" + prodTuple + "\n"
                        + "TYPE=" + typeTuple + "\n"
                        + "INTERFACE=" + iface.interfaceClass + "/"
                        + iface.interfaceSubclass + "/" + iface.interfaceProtocol + "\n";
                    writeTextQuietly(new File(ifDir, "uevent"), ifUevent);
                    ensureSymlinkTarget(new File(ifDir, "subsystem"), "../../../../../bus/usb");
                }
            }

            File[] nodeChildren = nodeDir.listFiles();
            if (nodeChildren != null) {
                for (File child : nodeChildren) {
                    String cname = child.getName();
                    if (cname.startsWith(nodeName + ":") && !expectedIfaceDirs.contains(cname)) {
                        PosixFs.deleteRecursive(child);
                    }
                }
            }
        }

        File[] existingNodes = sysUsbDir.listFiles();
        if (existingNodes == null) return;
        for (File entry : existingNodes) {
            if (!expectedNodes.contains(entry.getName())) {
                PosixFs.deleteRecursive(entry);
            }
        }
    }

    private static void syncSysUsbBusLinks(
            File sysUsbBusDir, Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> devs) {
        Set<String> expected = new HashSet<>();
        for (UsbBridgeLogic.UsbDeviceInfo d : devs.values()) {
            String nodeName = d.sysfsNodeName();
            if (!UsbServerLogic.isManagedSysUsbNodeName(nodeName)) continue;
            expected.add(nodeName);
            ensureSymlinkTarget(
                new File(sysUsbBusDir, nodeName),
                "../../../devices/virtual/usb/" + nodeName);
        }
        File[] children = sysUsbBusDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (!expected.contains(c.getName())) {
                PosixFs.deleteRecursive(c);
            }
        }
    }

    private static void ensureSymlinkTarget(File link, String target) {
        if (target.equals(PosixFs.readlinkOrNull(link))) return;
        if (!PosixFs.isSymlink(link) && link.isDirectory()) {
            PosixFs.deleteRecursive(link);
        }
        PosixFs.replaceFileWithSymlinkAtomic(link, target);
    }

    private static void syncUdevData(
            File udevDataDir, Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> devs) {
        Set<String> expected = new HashSet<>();
        for (UsbBridgeLogic.UsbDeviceInfo d : devs.values()) {
            String name = "c" + UsbBridgeLogic.USB_CHAR_MAJOR + ":" + d.charMinor();
            if (!UsbServerLogic.isManagedUdevUsbEntry(name)) continue;
            expected.add(name);
            writeTextQuietly(new File(udevDataDir, name), UsbBridgeLogic.buildUdevDataText(d));
        }
        File[] children = udevDataDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (UsbServerLogic.isManagedUdevUsbEntry(name) && !expected.contains(name)) {
                PosixFs.removeIfFileOrSymlink(c);
            }
        }
    }

    private static void syncSysDevChar(
            File sysDevCharDir, Map<UsbBridgeLogic.BusDev, UsbBridgeLogic.UsbDeviceInfo> devs) {
        Set<String> expected = new HashSet<>();
        for (UsbBridgeLogic.UsbDeviceInfo d : devs.values()) {
            String name = UsbBridgeLogic.USB_CHAR_MAJOR + ":" + d.charMinor();
            String nodeName = d.sysfsNodeName();
            if (!UsbServerLogic.isManagedSysCharUsbEntry(name)
                    || !UsbServerLogic.isManagedSysUsbNodeName(nodeName)) {
                continue;
            }
            expected.add(name);
            String target = "../../devices/virtual/usb/" + nodeName;
            ensureSymlinkTarget(new File(sysDevCharDir, name), target);
        }
        File[] children = sysDevCharDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (UsbServerLogic.isManagedSysCharUsbEntry(name) && !expected.contains(name)) {
                PosixFs.removeIfFileOrSymlink(c);
            }
        }
    }

    private static void writeOptionalText(File f, String value) {
        if (value != null && !value.isEmpty()) {
            writeTextQuietly(f, value + "\n");
        } else {
            PosixFs.removeIfFileOrSymlink(f);
        }
    }

    private static void writeTextQuietly(File f, String content) {
        try {
            PosixFs.writePrivateTextIfChanged(f, content, FILE_MODE);
        } catch (Throwable ignored) {}
    }

    private static void ensureZeroByteRegularFile(File f) {
        try {
            writePrivateBytesIfChanged(f, EMPTY_BYTES, FILE_MODE);
        } catch (Throwable ignored) {}
    }

    private static void writeBytesQuietly(File f, byte[] data) {
        try {
            writePrivateBytesIfChanged(f, data != null ? data : EMPTY_BYTES, FILE_MODE);
        } catch (Throwable ignored) {}
    }

    private static void writePrivateBytesIfChanged(File f, byte[] bytes, int mode) throws IOException {
        try {
            StructStat st = Os.lstat(f.getPath());
            if (OsConstants.S_ISREG(st.st_mode) && st.st_size == bytes.length) {
                if (bytes.length == 0 || fileEqualsNoFollow(f, bytes)) {
                    if ((st.st_mode & 0777) != mode) {
                        Os.chmod(f.getPath(), mode);
                    }
                    return;
                }
            } else if (OsConstants.S_ISLNK(st.st_mode)) {
                Os.remove(f.getPath());
            } else if (OsConstants.S_ISDIR(st.st_mode)) {
                PosixFs.deleteRecursive(f);
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) {
                throw new IOException("lstat failed for " + f.getPath(), e);
            }
        }

        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            PosixFs.ensurePrivateDirNoFollow(parent, DIR_MODE);
        }
        File tmp = new File(parent, "." + f.getName() + "."
            + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        FileDescriptor fd = null;
        boolean committed = false;
        try {
            fd = Os.open(tmp.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW,
                mode);
            int off = 0;
            while (off < bytes.length) {
                int w = Os.write(fd, bytes, off, bytes.length - off);
                if (w <= 0) throw new IOException("Short write for " + f.getPath());
                off += w;
            }
            Os.close(fd);
            fd = null;
            Os.chmod(tmp.getPath(), mode);
            Os.rename(tmp.getPath(), f.getPath());
            committed = true;
        } catch (ErrnoException | InterruptedIOException e) {
            throw new IOException("Atomic write failed for " + f.getPath(), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            if (!committed) PosixFs.removeIfFileOrSymlink(tmp);
        }
    }

    private static boolean fileEqualsNoFollow(File f, byte[] expected) {
        FileDescriptor fd = null;
        try {
            fd = Os.open(f.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            byte[] cur = new byte[expected.length];
            int total = 0;
            while (total < cur.length) {
                int n = Os.read(fd, cur, total, cur.length - total);
                if (n <= 0) return false;
                total += n;
            }
            byte[] extra = new byte[1];
            if (Os.read(fd, extra, 0, 1) > 0) return false;
            return Arrays.equals(cur, expected);
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }
}
