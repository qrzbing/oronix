package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;

public final class TarGzLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static TarGzLogic.FsOps jvmFs(boolean failHardlink) {
        return new TarGzLogic.FsOps() {
            @Override public void remove(File f) {
                try { Files.deleteIfExists(f.toPath()); } catch (IOException ignored) {}
            }
            @Override public void symlink(String target, File link) {
                try { Files.createSymbolicLink(link.toPath(), Paths.get(target)); } catch (IOException ignored) {}
            }
            @Override public void link(File target, File link) throws IOException {
                if (failHardlink) throw new IOException("SELinux EACCES");
                Files.createLink(link.toPath(), target.toPath());
            }
            @Override public void chmod(File f, int mode) {}
            @Override public int regularFileModeNoFollow(File f) {
                try {
                    BasicFileAttributes a = Files.readAttributes(
                        f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    return a.isRegularFile() ? 0644 : -1;
                } catch (IOException e) {
                    return -1;
                }
            }
        };
    }

    private static void writeTarEntry(ByteArrayOutputStream out, String name, byte type,
                                      String linkName, byte[] content) throws IOException {
        byte[] hdr = new byte[512];
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nb, 0, hdr, 0, Math.min(nb.length, 100));
        putOctal(hdr, 100, 8, type == '5' ? 0755 : 0644);
        long size = content != null ? content.length : 0;
        putOctal(hdr, 124, 12, size);
        putOctal(hdr, 136, 12, 1700000000L);
        hdr[156] = type;
        if (linkName != null) {
            byte[] lb = linkName.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(lb, 0, hdr, 157, Math.min(lb.length, 100));
        }
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, hdr, 257, 6);
        hdr[263] = '0';
        hdr[264] = '0';
        for (int i = 148; i < 156; i++) hdr[i] = ' ';
        long sum = 0;
        for (byte b : hdr) sum += (b & 0xff);
        putOctal(hdr, 148, 8, sum);
        out.write(hdr);
        if (content != null && content.length > 0) {
            out.write(content);
            int pad = (512 - (content.length % 512)) % 512;
            if (pad > 0) out.write(new byte[pad]);
        }
    }

    private static void putOctal(byte[] buf, int off, int len, long val) {
        String oct = Long.toOctalString(val);
        int digits = len - 1;
        while (oct.length() < digits) oct = "0" + oct;
        byte[] b = oct.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, b.length - digits, buf, off, digits);
        buf[off + digits] = 0;
    }

    private static String paxRecord(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int total = body.length() + 1;
        while (true) {
            String s = total + body;
            if (s.getBytes(StandardCharsets.UTF_8).length == total) return s;
            total = s.getBytes(StandardCharsets.UTF_8).length;
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (java.util.stream.Stream<Path> s = Files.list(p)) {
                for (Path c : (Iterable<Path>) s::iterator) deleteTree(c);
            }
        }
        Files.deleteIfExists(p);
    }

    public static void main(String[] args) throws Exception {
        /* 1. sanitizeRelPath guards */
        check("".equals(TarGzLogic.sanitizeRelPath("..")), "dotdot rejected");
        check("".equals(TarGzLogic.sanitizeRelPath("/./../etc/passwd")), "mixed prefix traversal rejected");
        check("".equals(TarGzLogic.sanitizeRelPath("a/b/../c")), "inner dotdot rejected");
        check("".equals(TarGzLogic.sanitizeRelPath("a\0b")), "NUL rejected");
        check("bin/sh".equals(TarGzLogic.sanitizeRelPath("./bin/sh")), "leading ./ trimmed");
        check("bin/sh".equals(TarGzLogic.sanitizeRelPath("/bin/sh/")), "leading/trailing / trimmed");

        Path tmp = Files.createTempDirectory("oronix_targz_test_");
        try {
            Path outside = tmp.resolve("outside");
            Files.createDirectories(outside);
            Path secret = outside.resolve("secret.txt");
            Files.write(secret, "TOP_SECRET".getBytes(StandardCharsets.UTF_8));

            /* 2. Bug 1: symlink + hardlink fallback escape & parent symlink escape blocked */
            for (boolean failHardlink : new boolean[]{ true, false }) {
                Path dest = tmp.resolve("dest_esc_" + failHardlink);
                Files.createDirectories(dest);

                ByteArrayOutputStream tar = new ByteArrayOutputStream();
                /* Attack A: direct symlink to outside file + hardlink pointing to that symlink */
                writeTarEntry(tar, "evil_link", (byte) '2', secret.toAbsolutePath().toString(), null);
                writeTarEntry(tar, "stolen_direct.txt", (byte) '1', "evil_link", null);
                /* Attack B: symlink to outside directory + hardlink through that symlink */
                writeTarEntry(tar, "dir_esc", (byte) '2', outside.toAbsolutePath().toString(), null);
                writeTarEntry(tar, "stolen_via_dir.txt", (byte) '1', "dir_esc/secret.txt", null);
                /* Attack C: regular file under escaped parent symlink (must not mkdir outside either) */
                writeTarEntry(tar, "dir_esc/sub/pwned.txt", (byte) '0', null,
                    "PWNED".getBytes(StandardCharsets.UTF_8));
                /* Control: legitimate regular file + hardlink inside destDir */
                writeTarEntry(tar, "bin", (byte) '5', null, null);
                writeTarEntry(tar, "bin/orig.txt", (byte) '0', null,
                    "LEGIT_DATA".getBytes(StandardCharsets.UTF_8));
                writeTarEntry(tar, "bin/hard.txt", (byte) '1', "bin/orig.txt", null);
                tar.write(new byte[1024]);

                TarGzLogic.extractTar(new ByteArrayInputStream(tar.toByteArray()),
                    dest.toFile(), jvmFs(failHardlink), null);

                check(!Files.exists(dest.resolve("stolen_direct.txt"), LinkOption.NOFOLLOW_LINKS),
                    "symlink+hardlink escape blocked (fallback=" + failHardlink + ")");
                check(!Files.exists(dest.resolve("stolen_via_dir.txt"), LinkOption.NOFOLLOW_LINKS),
                    "dir-symlink+hardlink escape blocked (fallback=" + failHardlink + ")");
                check(!Files.exists(outside.resolve("sub"), LinkOption.NOFOLLOW_LINKS),
                    "parent symlink mkdir escape blocked (fallback=" + failHardlink + ")");
                check(Files.isRegularFile(dest.resolve("bin/hard.txt"), LinkOption.NOFOLLOW_LINKS),
                    "legit hardlink extracted (fallback=" + failHardlink + ")");
                String copied = new String(Files.readAllBytes(dest.resolve("bin/hard.txt")), StandardCharsets.UTF_8);
                check("LEGIT_DATA".equals(copied),
                    "legit hardlink content intact (fallback=" + failHardlink + ")");
            }

            /* 3. Bug 2a: >1 MiB PAX ('x') entry (non-512 aligned) drained cleanly without desync */
            Path destPax = tmp.resolve("dest_pax");
            Files.createDirectories(destPax);
            ByteArrayOutputStream paxTar = new ByteArrayOutputStream();
            StringBuilder paxPayload = new StringBuilder(TarGzLogic.MAX_META_BYTES + 2048);
            paxPayload.append(paxRecord("path", "after_big_pax.txt"));
            String filler = paxRecord("SCHILY.xattr.user.pad",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
            while (paxPayload.length() < TarGzLogic.MAX_META_BYTES + 777) {
                paxPayload.append(filler);
            }
            byte[] paxBytes = paxPayload.toString().getBytes(StandardCharsets.UTF_8);
            check(paxBytes.length > TarGzLogic.MAX_META_BYTES && (paxBytes.length % 512) != 0,
                "PAX test payload >1 MiB and unaligned: " + paxBytes.length);
            writeTarEntry(paxTar, "PaxHeader/placeholder", (byte) 'x', null, paxBytes);
            writeTarEntry(paxTar, "placeholder.txt", (byte) '0', null,
                "INTACT_AFTER_BIG_PAX".getBytes(StandardCharsets.UTF_8));
            writeTarEntry(paxTar, "second.txt", (byte) '0', null,
                "SECOND_FILE_OK".getBytes(StandardCharsets.UTF_8));
            paxTar.write(new byte[1024]);

            TarGzLogic.extractTar(new ByteArrayInputStream(paxTar.toByteArray()),
                destPax.toFile(), jvmFs(true), null);

            check("INTACT_AFTER_BIG_PAX".equals(
                new String(Files.readAllBytes(destPax.resolve("after_big_pax.txt")), StandardCharsets.UTF_8)),
                "file right after >1 MiB PAX extracted intact");
            check("SECOND_FILE_OK".equals(
                new String(Files.readAllBytes(destPax.resolve("second.txt")), StandardCharsets.UTF_8)),
                "subsequent file after >1 MiB PAX extracted intact");

            /* 4. Bug 2b: >1 MiB GNU LongName ('L') entry (512-byte aligned) drained cleanly */
            Path destLong = tmp.resolve("dest_long");
            Files.createDirectories(destLong);
            ByteArrayOutputStream longTar = new ByteArrayOutputStream();
            byte[] longNameBytes = new byte[TarGzLogic.MAX_META_BYTES + 512];
            byte[] nm = "long_ok.txt\0".getBytes(StandardCharsets.UTF_8);
            System.arraycopy(nm, 0, longNameBytes, 0, nm.length);
            writeTarEntry(longTar, "././@LongLink", (byte) 'L', null, longNameBytes);
            writeTarEntry(longTar, "truncated", (byte) '0', null,
                "LONG_OK".getBytes(StandardCharsets.UTF_8));
            writeTarEntry(longTar, "after_long.txt", (byte) '0', null,
                "AFTER_LONG".getBytes(StandardCharsets.UTF_8));
            longTar.write(new byte[1024]);

            TarGzLogic.extractTar(new ByteArrayInputStream(longTar.toByteArray()),
                destLong.toFile(), jvmFs(true), null);

            check("LONG_OK".equals(
                new String(Files.readAllBytes(destLong.resolve("long_ok.txt")), StandardCharsets.UTF_8)),
                "file after >1 MiB LongName extracted intact");
            check("AFTER_LONG".equals(
                new String(Files.readAllBytes(destLong.resolve("after_long.txt")), StandardCharsets.UTF_8)),
                "subsequent file after >1 MiB LongName extracted intact");
        } finally {
            deleteTree(tmp);
        }

        System.out.println("TARGZ_LOGIC_TESTS_OK");
    }
}
