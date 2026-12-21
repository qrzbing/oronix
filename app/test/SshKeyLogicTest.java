package today.honkai.oronix;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

public final class SshKeyLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void checkThrows(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static String runCmd(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        int rc = p.waitFor();
        String out = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (rc != 0) throw new AssertionError("Command failed (" + rc + "): " + Arrays.toString(cmd) + "\n" + out);
        return out.trim();
    }

    private static String findSshKeygen() {
        for (String cand : new String[]{ "/run/current-system/sw/bin/ssh-keygen", "/usr/bin/ssh-keygen", "/bin/ssh-keygen" }) {
            if (new File(cand).canExecute()) return cand;
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                File f = new File(dir, "ssh-keygen");
                if (f.canExecute()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    private static byte[] buildEncryptedOpenSshV1Sample(byte[] pubBlob) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] magic = "openssh-key-v1\0".getBytes(StandardCharsets.US_ASCII);
        out.write(magic, 0, magic.length);
        writeSshString(out, "aes256-ctr");
        writeSshString(out, "bcrypt");
        writeSshBytes(out, new byte[]{ 0, 0, 0, 16, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 0, 0, 0, 16 });
        writeUint32(out, 1);
        writeSshBytes(out, pubBlob);
        writeSshBytes(out, new byte[128]);
        return out.toByteArray();
    }

    private static void writeUint32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static void writeSshBytes(ByteArrayOutputStream out, byte[] b) {
        writeUint32(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeSshString(ByteArrayOutputStream out, String s) {
        writeSshBytes(out, s.getBytes(StandardCharsets.US_ASCII));
    }

    public static void main(String[] args) throws Exception {
        /* 1. RFC 8032 §7.1 official Ed25519 test vectors (seed -> public key) */
        String[][] rfcVectors = {
            {
                "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
            },
            {
                "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
            },
            {
                "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"
            },
            {
                "833fe62409237b9d62ec77587520911e9a759cec1d19755b7da901b96dca3d42",
                "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf"
            }
        };
        for (int i = 0; i < rfcVectors.length; i++) {
            byte[] pk = SshKeyLogic.ed25519PublicKeyFromSeed(hex(rfcVectors[i][0]));
            String actual = toHex(pk);
            check(rfcVectors[i][1].equals(actual), "RFC 8032 vector " + (i + 1) + ": got " + actual);
        }

        /* 2. Ed25519 generation -> OpenSSH v1 PEM -> parse round-trip */
        SshKeyLogic.KeyMaterial ed = SshKeyLogic.generateEd25519("oronix-test@phone");
        check(SshKeyLogic.ALG_ED25519.equals(ed.algorithm), "ed alg");
        check(!ed.encrypted, "ed unencrypted");
        check(ed.fingerprint.startsWith("SHA256:") && !ed.fingerprint.contains("="), "ed fp format: " + ed.fingerprint);
        check(ed.publicKey.startsWith("ssh-ed25519 ") && ed.publicKey.endsWith(" oronix-test@phone"), "ed publine");
        check(ed.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"), "ed pem header");
        check(ed.privateKeyPem.endsWith("-----END OPENSSH PRIVATE KEY-----\n"), "ed pem footer");

        SshKeyLogic.KeyMaterial edParsed = SshKeyLogic.parsePrivateKey(ed.privateKeyPem, null);
        check(ed.algorithm.equals(edParsed.algorithm), "ed roundtrip alg");
        check(ed.publicKey.equals(edParsed.publicKey), "ed roundtrip pub");
        check(ed.fingerprint.equals(edParsed.fingerprint), "ed roundtrip fp");
        check(ed.comment.equals(edParsed.comment), "ed roundtrip comment");
        check(!edParsed.encrypted, "ed roundtrip unencrypted");

        /* 3. RSA 2048 generation -> OpenSSH v1 PEM -> parse round-trip */
        SshKeyLogic.KeyMaterial rsa = SshKeyLogic.generateRsa(2048, "rsa-test");
        check(SshKeyLogic.ALG_RSA.equals(rsa.algorithm), "rsa alg");
        check(!rsa.encrypted, "rsa unencrypted");
        check(rsa.fingerprint.startsWith("SHA256:") && !rsa.fingerprint.contains("="), "rsa fp format");
        check(rsa.publicKey.startsWith("ssh-rsa ") && rsa.publicKey.endsWith(" rsa-test"), "rsa publine");

        SshKeyLogic.KeyMaterial rsaParsed = SshKeyLogic.parsePrivateKey(rsa.privateKeyPem, null);
        check(rsa.algorithm.equals(rsaParsed.algorithm), "rsa roundtrip alg");
        check(rsa.publicKey.equals(rsaParsed.publicKey), "rsa roundtrip pub");
        check(rsa.fingerprint.equals(rsaParsed.fingerprint), "rsa roundtrip fp");
        check("rsa-test".equals(rsaParsed.comment), "rsa roundtrip comment");
        check(!rsaParsed.encrypted, "rsa roundtrip unencrypted");

        /* 4. Synthetic encrypted OpenSSH v1 private key parsing without passphrase */
        SshKeyLogic.ParsedPublicKey edPubParsed = SshKeyLogic.parsePublicKeyLine(ed.publicKey);
        byte[] encEnvelope = buildEncryptedOpenSshV1Sample(edPubParsed.blob);
        String encPem = "-----BEGIN OPENSSH PRIVATE KEY-----\n"
            + Base64.getEncoder().encodeToString(encEnvelope) + "\n"
            + "-----END OPENSSH PRIVATE KEY-----\n";
        SshKeyLogic.KeyMaterial encParsed = SshKeyLogic.parsePrivateKey(encPem, null);
        check(encParsed.encrypted, "synthetic encrypted flag");
        check(SshKeyLogic.ALG_ED25519.equals(encParsed.algorithm), "synthetic encrypted alg");
        check(ed.fingerprint.equals(encParsed.fingerprint), "synthetic encrypted fp");
        check(encParsed.publicKey.startsWith("ssh-ed25519 "), "synthetic encrypted pub");
        check(encPem.equals(encParsed.privateKeyPem), "synthetic encrypted raw bytes preserved");

        /* 5. Legacy encrypted PEM with and without optional .pub */
        String legacyEncPem = "-----BEGIN RSA PRIVATE KEY-----\n"
            + "Proc-Type: 4,ENCRYPTED\n"
            + "DEK-Info: AES-128-CBC,0123456789ABCDEF0123456789ABCDEF\n\n"
            + Base64.getEncoder().encodeToString(new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 }) + "\n"
            + "-----END RSA PRIVATE KEY-----\n";
        SshKeyLogic.KeyMaterial legNoPub = SshKeyLogic.parsePrivateKey(legacyEncPem, null);
        check(legNoPub.encrypted && legNoPub.publicKey.isEmpty() && legNoPub.fingerprint.isEmpty(), "legacy no pub");
        check("pem-rsa".equals(legNoPub.algorithm), "legacy alg");
        SshKeyLogic.KeyMaterial legWithPub = SshKeyLogic.parsePrivateKey(legacyEncPem, rsa.publicKey);
        check(legWithPub.encrypted && rsa.fingerprint.equals(legWithPub.fingerprint)
            && rsa.publicKey.equals(legWithPub.publicKey), "legacy with pub");

        /* 6. Error handling on invalid inputs */
        checkThrows(() -> SshKeyLogic.parsePrivateKey("", null), "empty pem");
        checkThrows(() -> SshKeyLogic.parsePrivateKey(ed.publicKey, null), "pubkey in privkey box");
        checkThrows(() -> SshKeyLogic.parsePrivateKey("not a key", null), "garbage pem");
        checkThrows(() -> SshKeyLogic.parsePrivateKey(encPem, rsa.publicKey), "mismatched optional .pub");

        /* 7. Real ssh-keygen cross-verification (Ed25519, RSA 2048, and real passphrase-encrypted OpenSSH v1) */
        String sshKeygen = findSshKeygen();
        if (sshKeygen != null) {
            Path tmpDir = Files.createTempDirectory("oronix-ssh-test");
            try {
                Path edFile = tmpDir.resolve("id_ed25519");
                Files.write(edFile, ed.privateKeyPem.getBytes(StandardCharsets.UTF_8));
                Files.setPosixFilePermissions(edFile, PosixFilePermissions.fromString("rw-------"));
                String edPubOut = runCmd(sshKeygen, "-y", "-f", edFile.toString());
                check(ed.publicKey.startsWith(edPubOut), "ssh-keygen -y ed25519 mismatch: " + edPubOut);
                String edFpOut = runCmd(sshKeygen, "-lf", edFile.toString());
                check(edFpOut.contains(ed.fingerprint), "ssh-keygen -lf ed25519 mismatch: " + edFpOut);

                Path rsaFile = tmpDir.resolve("id_rsa");
                Files.write(rsaFile, rsa.privateKeyPem.getBytes(StandardCharsets.UTF_8));
                Files.setPosixFilePermissions(rsaFile, PosixFilePermissions.fromString("rw-------"));
                String rsaPubOut = runCmd(sshKeygen, "-y", "-f", rsaFile.toString());
                check(rsa.publicKey.startsWith(rsaPubOut), "ssh-keygen -y rsa mismatch: " + rsaPubOut);
                String rsaFpOut = runCmd(sshKeygen, "-lf", rsaFile.toString());
                check(rsaFpOut.contains(rsa.fingerprint), "ssh-keygen -lf rsa mismatch: " + rsaFpOut);

                /* Generate a real passphrase-protected OpenSSH v1 key via ssh-keygen and parse WITHOUT passphrase */
                Path encFile = tmpDir.resolve("id_enc_ed25519");
                runCmd(sshKeygen, "-t", "ed25519", "-N", "test-passphrase-123", "-C", "real-enc", "-f", encFile.toString());
                String realEncPem = new String(Files.readAllBytes(encFile), StandardCharsets.UTF_8);
                String realEncPub = new String(Files.readAllBytes(tmpDir.resolve("id_enc_ed25519.pub")), StandardCharsets.UTF_8).trim();
                String realEncFp = runCmd(sshKeygen, "-lf", tmpDir.resolve("id_enc_ed25519.pub").toString());

                SshKeyLogic.KeyMaterial realParsed = SshKeyLogic.parsePrivateKey(realEncPem, null);
                check(realParsed.encrypted, "real ssh-keygen encrypted=true");
                check(SshKeyLogic.ALG_ED25519.equals(realParsed.algorithm), "real ssh-keygen alg");
                check(realEncPub.startsWith(realParsed.publicKey), "real ssh-keygen pubkey matches: " + realParsed.publicKey);
                check(realEncFp.contains(realParsed.fingerprint), "real ssh-keygen fp matches: " + realParsed.fingerprint);
                check(realEncPem.equals(realParsed.privateKeyPem), "real ssh-keygen raw bytes preserved");

                /* Verify CRLF input still parses and preserves exact bytes */
                String crlfPem = realEncPem.replace("\n", "\r\n");
                SshKeyLogic.KeyMaterial crlfParsed = SshKeyLogic.parsePrivateKey(crlfPem, null);
                check(crlfParsed.encrypted && realParsed.fingerprint.equals(crlfParsed.fingerprint), "crlf encrypted parse");
                check(crlfPem.equals(crlfParsed.privateKeyPem), "crlf raw bytes preserved");

                /* Also verify passphrase-protected ECDSA key via ssh-keygen */
                Path ecdsaFile = tmpDir.resolve("id_ecdsa");
                runCmd(sshKeygen, "-t", "ecdsa", "-b", "256", "-N", "ecdsa-pass", "-f", ecdsaFile.toString());
                String ecdsaPem = new String(Files.readAllBytes(ecdsaFile), StandardCharsets.UTF_8);
                String ecdsaFp = runCmd(sshKeygen, "-lf", tmpDir.resolve("id_ecdsa.pub").toString());
                SshKeyLogic.KeyMaterial ecdsaParsed = SshKeyLogic.parsePrivateKey(ecdsaPem, null);
                check(ecdsaParsed.encrypted && "ecdsa-sha2-nistp256".equals(ecdsaParsed.algorithm), "real ecdsa alg/enc");
                check(ecdsaFp.contains(ecdsaParsed.fingerprint), "real ecdsa fp matches");

                System.out.println("SSH_KEYGEN_CROSSCHECK_OK (" + sshKeygen + ")");
            } finally {
                File[] files = tmpDir.toFile().listFiles();
                if (files != null) for (File f : files) f.delete();
                tmpDir.toFile().delete();
            }
        }

        /* 8. Sanitization & ~/.ssh/config managed block tests */
        check("oronix_github_work".equals(SshKeyLogic.sanitizeKeyFilename("../../GitHub/Work!!")), "sanitize traversal");
        check("oronix_key".equals(SshKeyLogic.sanitizeKeyFilename("../..")), "sanitize dotdot");
        check("*".equals(SshKeyLogic.sanitizeHostPattern("")), "empty host -> *");
        check("*".equals(SshKeyLogic.sanitizeHostPattern("   \n  ")), "blank host -> *");
        check("github.com".equals(SshKeyLogic.sanitizeHostPattern("github.com\nProxyCommand evil")), "strip newline injection");
        check("github.com gitlab.com".equals(SshKeyLogic.sanitizeHostPattern("github.com   gitlab.com # comment")), "multi host");

        List<SshKeyLogic.ManagedEntry> entries = Arrays.asList(
            new SshKeyLogic.ManagedEntry("default-key", "*"),
            new SshKeyLogic.ManagedEntry("gh-key", "github.com"),
            new SshKeyLogic.ManagedEntry("gh-key-2", "github.com"),
            new SshKeyLogic.ManagedEntry("lab-key", "gitlab.com")
        );

        String userCfg = "Host my-server\n    HostName 10.0.0.2\n    User alice\n";
        String merged1 = SshKeyLogic.mergeManagedSshConfig(userCfg, entries);
        check(merged1.startsWith(userCfg + "\n" + SshKeyLogic.MANAGED_START + "\n"), "preserves user config");
        check(merged1.indexOf("Host github.com\n    IdentityFile ~/.ssh/oronix_gh_key\n    IdentityFile ~/.ssh/oronix_gh_key_2\n") > 0, "groups github.com");
        check(merged1.indexOf("Host gitlab.com\n    IdentityFile ~/.ssh/oronix_lab_key\n") > 0, "has gitlab.com");
        check(merged1.indexOf("Host *\n    IdentityFile ~/.ssh/oronix_default_key\n") > merged1.indexOf("Host gitlab.com"), "wildcard placed last");
        check(SshKeyLogic.hasManagedSshConfigBlock(merged1), "detects managed block");

        /* Idempotent update */
        String merged2 = SshKeyLogic.mergeManagedSshConfig(merged1, entries);
        check(merged1.equals(merged2), "idempotent config merge");

        /* Removing all keys cleanly restores exact user config */
        String cleaned = SshKeyLogic.mergeManagedSshConfig(merged2, Collections.emptyList());
        check(userCfg.equals(cleaned), "cleanly restores user config, got:\n" + cleaned);
        check(!SshKeyLogic.hasManagedSshConfigBlock(cleaned), "managed block removed");

        /* Empty initial config -> add -> remove -> empty */
        String fresh = SshKeyLogic.mergeManagedSshConfig("", Collections.singletonList(new SshKeyLogic.ManagedEntry("k1", "*")));
        check(fresh.startsWith(SshKeyLogic.MANAGED_START + "\nHost *\n    IdentityFile ~/.ssh/oronix_k1\n" + SshKeyLogic.MANAGED_END + "\n"), "fresh config");
        check("".equals(SshKeyLogic.mergeManagedSshConfig(fresh, Collections.emptyList())), "fresh cleared to empty");

        /* Wildcard key count */
        List<SshKeyLogic.ManagedEntry> manyWild = Arrays.asList(
            new SshKeyLogic.ManagedEntry("k1", "*"),
            new SshKeyLogic.ManagedEntry("k2", ""),
            new SshKeyLogic.ManagedEntry("k3", "github.com"),
            new SshKeyLogic.ManagedEntry("k4", "*"),
            new SshKeyLogic.ManagedEntry("k5", "foo.com *"),
            new SshKeyLogic.ManagedEntry("k6", "*")
        );
        check(SshKeyLogic.countWildcardKeys(manyWild) == 5, "wildcard count: " + SshKeyLogic.countWildcardKeys(manyWild));

        System.out.println("SSH_KEY_LOGIC_TESTS_OK");
    }
}
