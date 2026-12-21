package today.honkai.oronix;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Pure Java SSH key generation, OpenSSH v1 codec/parser, and ~/.ssh/config managed-block renderer. */
final class SshKeyLogic {
    static final String ALG_ED25519 = "ssh-ed25519";
    static final String ALG_RSA = "ssh-rsa";
    static final String ALG_RSA_2048 = "ssh-rsa-2048";
    static final String ALG_RSA_4096 = "ssh-rsa-4096";

    static final String MANAGED_START = "# >>> Oronix managed SSH keys >>>";
    static final String MANAGED_END = "# <<< Oronix managed SSH keys <<<";
    static final int WILDCARD_KEY_WARN_THRESHOLD = 4;

    private static final String OPENSSH_BEGIN = "-----BEGIN OPENSSH PRIVATE KEY-----";
    private static final String OPENSSH_END = "-----END OPENSSH PRIVATE KEY-----";
    private static final byte[] OPENSSH_MAGIC = "openssh-key-v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int PEM_LINE_WIDTH = 70;

    static final class KeyMaterial {
        final String algorithm;
        final String publicKey;
        final String fingerprint;
        final String comment;
        final boolean encrypted;
        final String privateKeyPem;

        KeyMaterial(String algorithm, String publicKey, String fingerprint,
                    String comment, boolean encrypted, String privateKeyPem) {
            this.algorithm = algorithm;
            this.publicKey = publicKey;
            this.fingerprint = fingerprint;
            this.comment = comment;
            this.encrypted = encrypted;
            this.privateKeyPem = privateKeyPem;
        }
    }

    static final class ParsedPublicKey {
        final String algorithm;
        final byte[] blob;
        final String normalizedLine;
        final String fingerprint;
        final String comment;

        ParsedPublicKey(String algorithm, byte[] blob, String normalizedLine,
                        String fingerprint, String comment) {
            this.algorithm = algorithm;
            this.blob = blob;
            this.normalizedLine = normalizedLine;
            this.fingerprint = fingerprint;
            this.comment = comment;
        }
    }

    static final class ManagedEntry {
        final String keyId;
        final String hostPattern;

        ManagedEntry(String keyId, String hostPattern) {
            this.keyId = keyId;
            this.hostPattern = hostPattern;
        }
    }

    private SshKeyLogic() {}

    /* ======================== Key Generation ======================== */

    static KeyMaterial generateEd25519(String comment) {
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        try {
            return generateEd25519FromSeed(seed, comment);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    static KeyMaterial generateEd25519FromSeed(byte[] seed, String comment) {
        if (seed == null || seed.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        String cleanComment = sanitizeComment(comment);
        byte[] pub = ed25519PublicKeyFromSeed(seed);
        byte[] sk64 = new byte[64];
        byte[] pubBlob = null;
        byte[] privSection = null;
        byte[] envelope = null;
        try {
            System.arraycopy(seed, 0, sk64, 0, 32);
            System.arraycopy(pub, 0, sk64, 32, 32);

            SshWriter pubW = new SshWriter();
            pubW.writeString(ALG_ED25519);
            pubW.writeBytes(pub);
            pubBlob = pubW.toByteArray();

            int checkInt = new SecureRandom().nextInt();
            SshWriter privW = new SshWriter();
            privW.writeUint32(checkInt);
            privW.writeUint32(checkInt);
            privW.writeString(ALG_ED25519);
            privW.writeBytes(pub);
            privW.writeBytes(sk64);
            privW.writeString(cleanComment);
            privW.padToBlock(8);
            privSection = privW.toByteArray();

            envelope = encodeOpenSshV1Envelope(pubBlob, privSection);
            String pem = wrapPem(OPENSSH_BEGIN, OPENSSH_END, envelope);
            String pubLine = formatAuthorizedKey(ALG_ED25519, pubBlob, cleanComment);
            String fp = sha256Fingerprint(pubBlob);
            return new KeyMaterial(ALG_ED25519, pubLine, fp, cleanComment, false, pem);
        } finally {
            Arrays.fill(sk64, (byte) 0);
            if (privSection != null) Arrays.fill(privSection, (byte) 0);
            if (envelope != null) Arrays.fill(envelope, (byte) 0);
        }
    }

    static final class PublicKeyFormatException extends IllegalArgumentException {
        PublicKeyFormatException(String message) { super(message); }
        PublicKeyFormatException(String message, Throwable cause) { super(message, cause); }
    }

    static KeyMaterial generateRsa(int bits, String comment) {
        if (bits != 2048 && bits != 4096) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_rsa_bits));
        }
        String cleanComment = sanitizeComment(comment);
        byte[] privSection = null;
        byte[] envelope = null;
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(bits, new SecureRandom());
            KeyPair kp = kpg.generateKeyPair();
            RSAPrivateCrtKey priv = (RSAPrivateCrtKey) kp.getPrivate();

            BigInteger n = priv.getModulus();
            BigInteger e = priv.getPublicExponent();
            BigInteger d = priv.getPrivateExponent();
            BigInteger p = priv.getPrimeP();
            BigInteger q = priv.getPrimeQ();
            BigInteger iqmp = priv.getCrtCoefficient();
            if (iqmp == null) iqmp = q.modInverse(p);

            byte[] pubBlob = encodeRsaPublicBlob(e, n);
            int checkInt = new SecureRandom().nextInt();
            SshWriter privW = new SshWriter();
            privW.writeUint32(checkInt);
            privW.writeUint32(checkInt);
            privW.writeString(ALG_RSA);
            privW.writeMpint(n);
            privW.writeMpint(e);
            privW.writeMpint(d);
            privW.writeMpint(iqmp);
            privW.writeMpint(p);
            privW.writeMpint(q);
            privW.writeString(cleanComment);
            privW.padToBlock(8);
            privSection = privW.toByteArray();

            envelope = encodeOpenSshV1Envelope(pubBlob, privSection);
            String pem = wrapPem(OPENSSH_BEGIN, OPENSSH_END, envelope);
            String pubLine = formatAuthorizedKey(ALG_RSA, pubBlob, cleanComment);
            String fp = sha256Fingerprint(pubBlob);
            return new KeyMaterial(ALG_RSA, pubLine, fp, cleanComment, false, pem);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(I18n.t(S.ssh_err_rsa_unavailable), ex);
        } finally {
            if (privSection != null) Arrays.fill(privSection, (byte) 0);
            if (envelope != null) Arrays.fill(envelope, (byte) 0);
        }
    }

    private static byte[] encodeRsaPublicBlob(BigInteger e, BigInteger n) {
        SshWriter w = new SshWriter();
        w.writeString(ALG_RSA);
        w.writeMpint(e);
        w.writeMpint(n);
        return w.toByteArray();
    }

    private static byte[] encodeOpenSshV1Envelope(byte[] pubBlob, byte[] privSection) {
        SshWriter w = new SshWriter();
        w.writeRaw(OPENSSH_MAGIC);
        w.writeString("none");
        w.writeString("none");
        w.writeBytes(new byte[0]);
        w.writeUint32(1);
        w.writeBytes(pubBlob);
        w.writeBytes(privSection);
        return w.toByteArray();
    }

    /* ======================== Private & Public Key Parsing ======================== */

    static KeyMaterial parsePrivateKey(String pemText, String optionalPubText) {
        if (pemText == null || pemText.trim().isEmpty()) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_priv_empty));
        }
        String norm = normalizeLf(pemText).trim();
        if (norm.startsWith("ssh-") || norm.startsWith("ecdsa-sha2-") || norm.startsWith("sk-ssh-")
                || norm.startsWith("sk-ecdsa-")) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_priv_is_pub));
        }

        ParsedPublicKey optPub = null;
        if (optionalPubText != null && !optionalPubText.trim().isEmpty()) {
            optPub = parsePublicKeyLine(optionalPubText);
        }

        if (norm.contains(OPENSSH_BEGIN)) {
            return parseOpenSshV1(pemText, norm, optPub);
        }
        return parseLegacyPem(pemText, norm, optPub);
    }

    private static KeyMaterial parseOpenSshV1(String rawPem, String norm, ParsedPublicKey optPub) {
        byte[] decoded = decodePemBlock(norm, OPENSSH_BEGIN, OPENSSH_END, false);
        byte[] privBlob = null;
        try {
            if (decoded.length < OPENSSH_MAGIC.length) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_short));
            }
            for (int i = 0; i < OPENSSH_MAGIC.length; i++) {
                if (decoded[i] != OPENSSH_MAGIC[i]) {
                    throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_magic));
                }
            }
            SshReader r = new SshReader(decoded, OPENSSH_MAGIC.length, decoded.length);
            String cipher = r.readAsciiToken(I18n.t(S.ssh_field_cipher));
            String kdf = r.readAsciiToken(I18n.t(S.ssh_field_kdf));
            r.readBytes(I18n.t(S.ssh_field_kdf_opts));
            int numKeys = r.readUint32(I18n.t(S.ssh_field_num_keys));
            if (numKeys < 1 || numKeys > 16) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_num_keys, numKeys));
            }
            byte[] pubBlob = r.readBytes(I18n.t(S.ssh_field_pub_blob));
            privBlob = r.readBytes(I18n.t(S.ssh_field_priv_blob));
            if (privBlob.length == 0) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_empty_body));
            }
            String keyType = validateAndExtractPubKeyType(pubBlob);
            boolean encrypted = !"none".equals(cipher);
            if (!encrypted && !"none".equals(kdf)) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_kdf_mismatch, kdf));
            }

            String comment = "";
            if (!encrypted) {
                comment = validatePlaintextOpenSshPrivateSection(privBlob, keyType);
            }
            if (optPub != null) {
                if (!Arrays.equals(optPub.blob, pubBlob)) {
                    throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_mismatch));
                }
                if (comment.isEmpty()) comment = optPub.comment;
            }
            comment = sanitizeComment(comment);
            String pubLine = formatAuthorizedKey(keyType, pubBlob, comment);
            String fp = sha256Fingerprint(pubBlob);
            return new KeyMaterial(keyType, pubLine, fp, comment, encrypted, rawPem);
        } finally {
            Arrays.fill(decoded, (byte) 0);
            if (privBlob != null) Arrays.fill(privBlob, (byte) 0);
        }
    }

    private static String validatePlaintextOpenSshPrivateSection(byte[] privBlob, String expectedType) {
        if (privBlob.length < 8) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_truncated));
        }
        SshReader pr = new SshReader(privBlob, 0, privBlob.length);
        int c1 = pr.readUint32("checkint1");
        int c2 = pr.readUint32("checkint2");
        if (c1 != c2) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_checkint));
        }
        String privType = pr.readAsciiToken(I18n.t(S.ssh_field_priv_alg));
        if (!expectedType.equals(privType)) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_priv_alg_mismatch, privType));
        }
        String comment = "";
        if (ALG_ED25519.equals(privType)) {
            byte[] pk = pr.readBytes(I18n.t(S.ssh_field_ed25519_pub));
            byte[] sk = pr.readBytes(I18n.t(S.ssh_field_ed25519_priv));
            try {
                if (pk.length != 32 || sk.length != 64) {
                    throw new IllegalArgumentException(I18n.t(S.ssh_err_ed25519_priv_len));
                }
            } finally {
                Arrays.fill(sk, (byte) 0);
            }
            comment = pr.readUtf8String(I18n.t(S.ssh_field_comment));
            verifyPadding(pr);
        } else if (ALG_RSA.equals(privType)) {
            for (int i = 0; i < 6; i++) Arrays.fill(pr.readBytes(I18n.t(S.ssh_field_rsa_params)), (byte) 0);
            comment = pr.readUtf8String(I18n.t(S.ssh_field_comment));
            verifyPadding(pr);
        } else if (privType.startsWith("ecdsa-sha2-")) {
            for (int i = 0; i < 3; i++) Arrays.fill(pr.readBytes(I18n.t(S.ssh_field_ecdsa_params)), (byte) 0);
            comment = pr.readUtf8String(I18n.t(S.ssh_field_comment));
            verifyPadding(pr);
        } else if ("ssh-dss".equals(privType)) {
            for (int i = 0; i < 5; i++) Arrays.fill(pr.readBytes(I18n.t(S.ssh_field_dsa_params)), (byte) 0);
            comment = pr.readUtf8String(I18n.t(S.ssh_field_comment));
            verifyPadding(pr);
        }
        return comment;
    }

    private static void verifyPadding(SshReader pr) {
        int expected = 1;
        while (pr.remaining() > 0) {
            int b = pr.readByte() & 0xff;
            if (b != expected) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_openssh_padding));
            }
            expected++;
        }
    }

    private static KeyMaterial parseLegacyPem(String rawPem, String norm, ParsedPublicKey optPub) {
        String[] lines = norm.split("\n");
        String beginLine = null;
        int beginIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("-----BEGIN ") && t.endsWith(" PRIVATE KEY-----")) {
                beginLine = t;
                beginIdx = i;
                break;
            }
        }
        if (beginLine == null) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_unrecognized_priv));
        }
        String label = beginLine.substring("-----BEGIN ".length(), beginLine.length() - "-----".length());
        String endLine = "-----END " + label + "-----";

        boolean encrypted = "ENCRYPTED PRIVATE KEY".equals(label);
        for (int i = beginIdx + 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.equals(endLine)) break;
            if (t.isEmpty()) continue;
            if (t.contains(":")) {
                String upper = t.toUpperCase(Locale.US);
                if (upper.startsWith("PROC-TYPE:") && upper.contains("ENCRYPTED")) encrypted = true;
                if (upper.startsWith("DEK-INFO:")) encrypted = true;
            }
        }
        byte[] der = decodePemBlock(norm, beginLine, endLine, true);
        try {
            if (optPub != null) {
                return new KeyMaterial(optPub.algorithm, optPub.normalizedLine, optPub.fingerprint,
                    optPub.comment, encrypted, rawPem);
            }
            /* Unencrypted PKCS#8 RSA keys can yield their exact OpenSSH public key without needing a .pub file. */
            if (!encrypted && "PRIVATE KEY".equals(label)) {
                KeyMaterial extracted = tryExtractPkcs8Rsa(der, rawPem);
                if (extracted != null) return extracted;
            }
            String alg;
            if (label.startsWith("RSA ")) alg = "pem-rsa";
            else if (label.startsWith("EC ")) alg = "pem-ec";
            else if (label.startsWith("DSA ")) alg = "pem-dsa";
            else alg = "pem-pkcs8";
            return new KeyMaterial(alg, "", "", "", encrypted, rawPem);
        } finally {
            Arrays.fill(der, (byte) 0);
        }
    }

    private static KeyMaterial tryExtractPkcs8Rsa(byte[] der, String rawPem) {
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PrivateKey pk = kf.generatePrivate(new PKCS8EncodedKeySpec(der));
            if (pk instanceof RSAPrivateCrtKey) {
                RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) pk;
                byte[] pubBlob = encodeRsaPublicBlob(rsa.getPublicExponent(), rsa.getModulus());
                return new KeyMaterial(ALG_RSA, formatAuthorizedKey(ALG_RSA, pubBlob, ""),
                    sha256Fingerprint(pubBlob), "", false, rawPem);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static byte[] decodePemBlock(String norm, String beginMarker, String endMarker, boolean allowHeaders) {
        String[] lines = norm.split("\n");
        int start = -1, end = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (start < 0) {
                if (t.equals(beginMarker)) start = i;
            } else if (t.equals(endMarker)) {
                end = i;
                break;
            }
        }
        if (start < 0 || end < 0 || end <= start + 1) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_pem_markers));
        }
        StringBuilder b64 = new StringBuilder();
        boolean inHeaders = allowHeaders;
        for (int i = start + 1; i < end; i++) {
            String t = lines[i].trim();
            if (t.isEmpty()) {
                inHeaders = false;
                continue;
            }
            if (inHeaders && t.contains(":")) continue;
            inHeaders = false;
            b64.append(t);
        }
        if (b64.length() == 0) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_pem_empty));
        }
        try {
            return Base64.getDecoder().decode(b64.toString());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(I18n.t(S.ssh_err_pem_base64), e);
        }
    }

    static ParsedPublicKey parsePublicKeyLine(String pubText) {
        if (pubText == null || pubText.trim().isEmpty()) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_empty));
        }
        String line = "";
        for (String rawLine : normalizeLf(pubText).split("\n")) {
            String t = rawLine.trim();
            if (!t.isEmpty() && !t.startsWith("#")) {
                line = t;
                break;
            }
        }
        if (line.isEmpty()) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_blank));
        }
        String[] parts = line.split("\\s+", 3);
        if (parts.length < 2) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_format));
        }
        String declaredAlg = parts[0];
        byte[] blob;
        try {
            blob = Base64.getDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_base64), e);
        }
        String innerAlg;
        try {
            innerAlg = validateAndExtractPubKeyType(blob);
        } catch (IllegalArgumentException e) {
            throw (e instanceof PublicKeyFormatException) ? e : new PublicKeyFormatException(e.getMessage(), e);
        }
        if (!declaredAlg.equals(innerAlg)) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_alg_mismatch, declaredAlg, innerAlg));
        }
        String comment = parts.length >= 3 ? sanitizeComment(parts[2]) : "";
        String normalized = formatAuthorizedKey(innerAlg, blob, comment);
        return new ParsedPublicKey(innerAlg, blob, normalized, sha256Fingerprint(blob), comment);
    }

    private static String validateAndExtractPubKeyType(byte[] pubBlob) {
        if (pubBlob == null || pubBlob.length < 8) {
            throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_struct));
        }
        SshReader r = new SshReader(pubBlob, 0, pubBlob.length);
        String keyType = r.readAsciiToken(I18n.t(S.ssh_field_pub_alg));
        if (ALG_ED25519.equals(keyType)) {
            byte[] pk = r.readBytes(I18n.t(S.ssh_field_ed25519_pub));
            if (pk.length != 32 || r.remaining() != 0) {
                throw new PublicKeyFormatException(I18n.t(S.ssh_err_ed25519_pub_len));
            }
        } else if (ALG_RSA.equals(keyType)) {
            byte[] e = r.readBytes(I18n.t(S.ssh_field_rsa_exp));
            byte[] n = r.readBytes(I18n.t(S.ssh_field_rsa_mod));
            if (e.length == 0 || n.length == 0 || r.remaining() != 0) {
                throw new PublicKeyFormatException(I18n.t(S.ssh_err_rsa_pub_fields));
            }
        } else if (keyType.startsWith("ecdsa-sha2-")) {
            r.readAsciiToken(I18n.t(S.ssh_field_ecdsa_curve));
            byte[] q = r.readBytes(I18n.t(S.ssh_field_ecdsa_point));
            if (q.length == 0 || r.remaining() != 0) {
                throw new PublicKeyFormatException(I18n.t(S.ssh_err_ecdsa_pub_fields));
            }
        } else {
            if (r.remaining() == 0) {
                throw new PublicKeyFormatException(I18n.t(S.ssh_err_pub_body_empty, keyType));
            }
        }
        return keyType;
    }

    static String sha256Fingerprint(byte[] pubBlob) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(pubBlob);
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String formatAuthorizedKey(String algorithm, byte[] pubBlob, String comment) {
        String b64 = Base64.getEncoder().encodeToString(pubBlob);
        String c = sanitizeComment(comment);
        return c.isEmpty() ? (algorithm + " " + b64) : (algorithm + " " + b64 + " " + c);
    }

    private static String wrapPem(String begin, String end, byte[] bytes) {
        String b64 = Base64.getEncoder().encodeToString(bytes);
        StringBuilder sb = new StringBuilder(begin.length() + end.length() + b64.length() + b64.length() / PEM_LINE_WIDTH + 8);
        sb.append(begin).append('\n');
        for (int i = 0; i < b64.length(); i += PEM_LINE_WIDTH) {
            sb.append(b64, i, Math.min(b64.length(), i + PEM_LINE_WIDTH)).append('\n');
        }
        sb.append(end).append('\n');
        return sb.toString();
    }

    /* ======================== Sanitization & ~/.ssh/config ======================== */

    static String sanitizeKeyId(String raw) {
        if (raw == null) return "key";
        String s = raw.trim().toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder();
        boolean sep = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                sep = false;
            } else if (sb.length() > 0 && !sep) {
                sb.append('_');
                sep = true;
            }
        }
        while (sb.length() > 0 && (sb.charAt(sb.length() - 1) == '_' || sb.charAt(sb.length() - 1) == '-')) {
            sb.setLength(sb.length() - 1);
        }
        if (sb.length() > 32) sb.setLength(32);
        while (sb.length() > 0 && (sb.charAt(sb.length() - 1) == '_' || sb.charAt(sb.length() - 1) == '-')) {
            sb.setLength(sb.length() - 1);
        }
        return sb.length() == 0 ? "key" : sb.toString();
    }

    static String sanitizeKeyFilename(String keyId) {
        return "oronix_" + sanitizeKeyId(keyId);
    }

    static String sanitizeComment(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;
            if (c == ' ') {
                if (sb.length() > 0 && !space) {
                    sb.append(' ');
                    space = true;
                }
            } else {
                sb.append(c);
                space = false;
            }
            if (sb.length() >= 128) break;
        }
        return sb.toString().trim();
    }

    static String sanitizeHostPattern(String raw) {
        if (raw == null) return "*";
        String firstLine = raw;
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl);
        int cr = firstLine.indexOf('\r');
        if (cr >= 0) firstLine = firstLine.substring(0, cr);
        int hash = firstLine.indexOf('#');
        if (hash >= 0) firstLine = firstLine.substring(0, hash);

        String[] rawTokens = firstLine.trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        for (String tok : rawTokens) {
            if (tok.isEmpty()) continue;
            StringBuilder clean = new StringBuilder();
            for (int i = 0; i < tok.length(); i++) {
                char c = tok.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '.' || c == '-' || c == '_' || c == '*' || c == '?'
                        || c == '!' || c == ':' || c == '[' || c == ']') {
                    clean.append(c);
                }
            }
            if (clean.length() > 0) {
                if (out.length() > 0) out.append(' ');
                out.append(clean);
            }
            if (out.length() >= 200) break;
        }
        return out.length() == 0 ? "*" : out.toString();
    }

    static String algorithmBadge(String algorithm) {
        if (algorithm == null || algorithm.isEmpty()) return "SSH";
        if (ALG_ED25519.equals(algorithm)) return "Ed25519";
        if (ALG_RSA.equals(algorithm) || ALG_RSA_2048.equals(algorithm) || ALG_RSA_4096.equals(algorithm)) return "RSA";
        if (algorithm.startsWith("ecdsa-sha2-")) return "ECDSA";
        if (algorithm.startsWith("sk-ssh-ed25519")) return "Ed25519-SK";
        if (algorithm.startsWith("sk-ecdsa-")) return "ECDSA-SK";
        if ("ssh-dss".equals(algorithm)) return "DSA";
        if ("pem-rsa".equals(algorithm)) return "RSA (PEM)";
        if ("pem-ec".equals(algorithm)) return "EC (PEM)";
        if ("pem-dsa".equals(algorithm)) return "DSA (PEM)";
        if ("pem-pkcs8".equals(algorithm)) return "PEM";
        return algorithm;
    }

    static boolean hasManagedSshConfigBlock(String content) {
        if (content == null || content.isEmpty()) return false;
        String[] lines = normalizeLf(content).split("\n", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (start < 0) {
                if (MANAGED_START.equals(t)) start = i;
            } else if (MANAGED_END.equals(t)) {
                return true;
            }
        }
        return false;
    }

    static int countWildcardKeys(List<ManagedEntry> entries) {
        if (entries == null || entries.isEmpty()) return 0;
        Set<String> seen = new LinkedHashSet<>();
        int count = 0;
        for (ManagedEntry e : entries) {
            if (e == null || e.keyId == null || e.keyId.trim().isEmpty()) continue;
            String fname = sanitizeKeyFilename(e.keyId);
            if (!seen.add(fname)) continue;
            String host = sanitizeHostPattern(e.hostPattern);
            for (String tok : host.split(" ")) {
                if ("*".equals(tok)) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    static String mergeManagedSshConfig(String existing, List<ManagedEntry> entries) {
        String userPart = stripManagedBlock(existing);
        String managedBlock = renderManagedBlock(entries);
        if (managedBlock.isEmpty()) {
            return userPart;
        }
        if (userPart.isEmpty()) {
            return managedBlock;
        }
        return userPart + "\n" + managedBlock;
    }

    private static String stripManagedBlock(String existing) {
        if (existing == null || existing.isEmpty()) return "";
        String norm = normalizeLf(existing);
        String[] lines = norm.split("\n", -1);
        int lineCount = lines.length;
        if (lineCount > 0 && lines[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        List<String> kept = new ArrayList<>(lineCount);
        int i = 0;
        while (i < lineCount) {
            if (MANAGED_START.equals(lines[i].trim())) {
                int end = -1;
                for (int j = i + 1; j < lineCount; j++) {
                    if (MANAGED_END.equals(lines[j].trim())) {
                        end = j;
                        break;
                    }
                }
                if (end >= 0) {
                    /* Drop the single blank separator line inserted before our managed block. */
                    if (!kept.isEmpty() && kept.get(kept.size() - 1).trim().isEmpty()) {
                        kept.remove(kept.size() - 1);
                    }
                    i = end + 1;
                    continue;
                }
            }
            kept.add(lines[i]);
            i++;
        }
        while (!kept.isEmpty() && kept.get(kept.size() - 1).trim().isEmpty()) {
            kept.remove(kept.size() - 1);
        }
        if (kept.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String l : kept) sb.append(l).append('\n');
        return sb.toString();
    }

    private static String renderManagedBlock(List<ManagedEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        Map<String, List<String>> specific = new LinkedHashMap<>();
        List<String> wildcard = new ArrayList<>();
        Set<String> seenPairs = new LinkedHashSet<>();

        for (ManagedEntry e : entries) {
            if (e == null || e.keyId == null || e.keyId.trim().isEmpty()) continue;
            String fname = sanitizeKeyFilename(e.keyId);
            String host = sanitizeHostPattern(e.hostPattern);
            if (!seenPairs.add(host + "\0" + fname)) continue;
            if ("*".equals(host)) {
                wildcard.add(fname);
            } else {
                specific.computeIfAbsent(host, k -> new ArrayList<>()).add(fname);
            }
        }
        if (specific.isEmpty() && wildcard.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        sb.append(MANAGED_START).append('\n');
        boolean firstGroup = true;
        for (Map.Entry<String, List<String>> g : specific.entrySet()) {
            if (!firstGroup) sb.append('\n');
            firstGroup = false;
            sb.append("Host ").append(g.getKey()).append('\n');
            for (String fname : g.getValue()) {
                sb.append("    IdentityFile ~/.ssh/").append(fname).append('\n');
            }
        }
        if (!wildcard.isEmpty()) {
            if (!firstGroup) sb.append('\n');
            sb.append("Host *\n");
            for (String fname : wildcard) {
                sb.append("    IdentityFile ~/.ssh/").append(fname).append('\n');
            }
        }
        sb.append(MANAGED_END).append('\n');
        return sb.toString();
    }

    private static String normalizeLf(String s) {
        return s.indexOf('\r') >= 0 ? s.replace("\r\n", "\n").replace("\r", "\n") : s;
    }

    /* ======================== SSH Wire Codec ======================== */

    private static final class SshWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void writeRaw(byte[] data) {
            out.write(data, 0, data.length);
        }

        void writeUint32(int v) {
            out.write((v >>> 24) & 0xff);
            out.write((v >>> 16) & 0xff);
            out.write((v >>> 8) & 0xff);
            out.write(v & 0xff);
        }

        void writeBytes(byte[] data) {
            writeUint32(data.length);
            out.write(data, 0, data.length);
        }

        void writeString(String s) {
            writeBytes(s.getBytes(StandardCharsets.UTF_8));
        }

        void writeMpint(BigInteger v) {
            if (v.signum() == 0) {
                writeUint32(0);
            } else {
                writeBytes(v.toByteArray());
            }
        }

        void padToBlock(int blockSize) {
            int pad = 1;
            while (out.size() % blockSize != 0) {
                out.write(pad++ & 0xff);
            }
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    private static final class SshReader {
        private final byte[] buf;
        private int pos;
        private final int end;

        SshReader(byte[] buf, int off, int end) {
            this.buf = buf;
            this.pos = off;
            this.end = end;
        }

        int remaining() {
            return end - pos;
        }

        byte readByte() {
            if (pos >= end) throw new IllegalArgumentException(I18n.t(S.ssh_err_eof));
            return buf[pos++];
        }

        int readUint32(String field) {
            if (remaining() < 4) throw new IllegalArgumentException(I18n.t(S.ssh_err_truncated, field));
            int v = ((buf[pos] & 0xff) << 24)
                | ((buf[pos + 1] & 0xff) << 16)
                | ((buf[pos + 2] & 0xff) << 8)
                | (buf[pos + 3] & 0xff);
            pos += 4;
            return v;
        }

        byte[] readBytes(String field) {
            int len = readUint32(field);
            if (len < 0 || len > remaining()) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_length_oob, field));
            }
            byte[] out = Arrays.copyOfRange(buf, pos, pos + len);
            pos += len;
            return out;
        }

        String readUtf8String(String field) {
            return new String(readBytes(field), StandardCharsets.UTF_8);
        }

        String readAsciiToken(String field) {
            byte[] raw = readBytes(field);
            if (raw.length == 0 || raw.length > 128) {
                throw new IllegalArgumentException(I18n.t(S.ssh_err_invalid_field, field));
            }
            for (byte b : raw) {
                int c = b & 0xff;
                if (c <= 0x20 || c >= 0x7f) {
                    throw new IllegalArgumentException(I18n.t(S.ssh_err_invalid_field, field));
                }
            }
            return new String(raw, StandardCharsets.US_ASCII);
        }
    }

    /* ======================== Constant-Time Ed25519 (RFC 8032 §5.1.5, TweetNaCl 16-limb) ======================== */

    private static final long[] GF0 = new long[16];
    private static final long[] GF1 = { 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    private static final long[] ED_D2 = {
        0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0,
        0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406
    };
    private static final long[] ED_BX = {
        0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c,
        0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169
    };
    private static final long[] ED_BY = {
        0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
        0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666
    };

    static byte[] ed25519PublicKeyFromSeed(byte[] seed) {
        if (seed == null || seed.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        byte[] h;
        try {
            h = MessageDigest.getInstance("SHA-512").digest(seed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
        long[][] p = new long[4][16];
        long[][] q = new long[4][16];
        try {
            h[0] &= (byte) 248;
            h[31] &= 127;
            h[31] |= 64;

            set25519(q[0], ED_BX);
            set25519(q[1], ED_BY);
            set25519(q[2], GF1);
            gfMul(q[3], ED_BX, ED_BY);

            scalarmult(p, q, h);
            byte[] pk = new byte[32];
            packPoint(pk, p);
            return pk;
        } finally {
            Arrays.fill(h, (byte) 0);
            for (long[] limb : p) Arrays.fill(limb, 0L);
            for (long[] limb : q) Arrays.fill(limb, 0L);
        }
    }

    private static void set25519(long[] r, long[] a) {
        System.arraycopy(a, 0, r, 0, 16);
    }

    private static void car25519(long[] o) {
        for (int i = 0; i < 16; i++) {
            o[i] += 1L << 16;
            long c = o[i] >> 16;
            if (i < 15) {
                o[i + 1] += c - 1L;
            } else {
                o[0] += 38L * (c - 1L);
            }
            o[i] -= c << 16;
        }
    }

    private static void sel25519(long[] p, long[] q, long b) {
        long c = ~(b - 1L);
        for (int i = 0; i < 16; i++) {
            long t = c & (p[i] ^ q[i]);
            p[i] ^= t;
            q[i] ^= t;
        }
    }

    private static void pack25519(byte[] o, long[] n) {
        long[] t = new long[16];
        long[] m = new long[16];
        set25519(t, n);
        car25519(t);
        car25519(t);
        car25519(t);
        for (int j = 0; j < 2; j++) {
            m[0] = t[0] - 0xffedL;
            for (int i = 1; i < 15; i++) {
                m[i] = t[i] - 0xffffL - ((m[i - 1] >> 16) & 1L);
                m[i - 1] &= 0xffffL;
            }
            m[15] = t[15] - 0x7fffL - ((m[14] >> 16) & 1L);
            long b = (m[15] >> 16) & 1L;
            m[14] &= 0xffffL;
            sel25519(t, m, 1L - b);
        }
        for (int i = 0; i < 16; i++) {
            o[2 * i] = (byte) (t[i] & 0xffL);
            o[2 * i + 1] = (byte) ((t[i] >>> 8) & 0xffL);
        }
    }

    private static int par25519(long[] a) {
        byte[] d = new byte[32];
        pack25519(d, a);
        return d[0] & 1;
    }

    private static void gfAdd(long[] o, long[] a, long[] b) {
        for (int i = 0; i < 16; i++) o[i] = a[i] + b[i];
    }

    private static void gfSub(long[] o, long[] a, long[] b) {
        for (int i = 0; i < 16; i++) o[i] = a[i] - b[i];
    }

    private static void gfMul(long[] o, long[] a, long[] b) {
        long[] t = new long[31];
        for (int i = 0; i < 16; i++) {
            for (int j = 0; j < 16; j++) {
                t[i + j] += a[i] * b[j];
            }
        }
        for (int i = 0; i < 15; i++) t[i] += 38L * t[i + 16];
        System.arraycopy(t, 0, o, 0, 16);
        car25519(o);
        car25519(o);
    }

    private static void gfSqr(long[] o, long[] a) {
        gfMul(o, a, a);
    }

    private static void inv25519(long[] o, long[] i) {
        long[] c = new long[16];
        set25519(c, i);
        for (int a = 253; a >= 0; a--) {
            gfSqr(c, c);
            if (a != 2 && a != 4) gfMul(c, c, i);
        }
        set25519(o, c);
    }

    private static void cswap(long[][] p, long[][] q, long b) {
        for (int i = 0; i < 4; i++) sel25519(p[i], q[i], b);
    }

    private static void pointAdd(long[][] p, long[][] q) {
        long[] a = new long[16], b = new long[16], c = new long[16], d = new long[16];
        long[] t = new long[16], e = new long[16], f = new long[16], g = new long[16], h = new long[16];
        gfSub(a, p[1], p[0]);
        gfSub(t, q[1], q[0]);
        gfMul(a, a, t);
        gfAdd(b, p[0], p[1]);
        gfAdd(t, q[0], q[1]);
        gfMul(b, b, t);
        gfMul(c, p[3], q[3]);
        gfMul(c, c, ED_D2);
        gfMul(d, p[2], q[2]);
        gfAdd(d, d, d);
        gfSub(e, b, a);
        gfSub(f, d, c);
        gfAdd(g, d, c);
        gfAdd(h, b, a);
        gfMul(p[0], e, f);
        gfMul(p[1], h, g);
        gfMul(p[2], g, f);
        gfMul(p[3], e, h);
    }

    private static void scalarmult(long[][] p, long[][] q, byte[] s) {
        set25519(p[0], GF0);
        set25519(p[1], GF1);
        set25519(p[2], GF1);
        set25519(p[3], GF0);
        for (int i = 255; i >= 0; i--) {
            long b = ((s[i >>> 3] & 0xff) >>> (i & 7)) & 1L;
            cswap(p, q, b);
            pointAdd(q, p);
            pointAdd(p, p);
            cswap(p, q, b);
        }
    }

    private static void packPoint(byte[] r, long[][] p) {
        long[] tx = new long[16], ty = new long[16], zi = new long[16];
        inv25519(zi, p[2]);
        gfMul(tx, p[0], zi);
        gfMul(ty, p[1], zi);
        pack25519(r, ty);
        r[31] ^= (byte) (par25519(tx) << 7);
    }
}
