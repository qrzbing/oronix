package today.honkai.oronix.gpu;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.GuestConfigLogic;

/**
 * Pure-JVM unit tests for {@link GpuCatalogLogic}:
 * ECDSA P-256 verification, official URL &amp; safe GPU env allowlists, Catalog v2 &amp; Pack v1 parsers,
 * all 22 golden device rules fixtures against bundled {@code app/assets/gpu/rules-seed.json},
 * ICD JSON materialization, logical-channel updates, and unified one-tap GPU planning.
 */
public final class GpuCatalogLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectIllegalArg(Runnable action, String msg) {
        try {
            action.run();
            throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    private static final String SHA_D = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
    private static final String SHA_E = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String SHA_F = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String SHA_1 = "1111111111111111111111111111111111111111111111111111111111111111";
    private static final String SHA_2 = "2222222222222222222222222222222222222222222222222222222222222222";
    private static final String SHA_3 = "3333333333333333333333333333333333333333333333333333333333333333";

    private static final String REL_PREFIX = GpuCatalogLogic.OFFICIAL_RELEASE_PREFIX;

    public static void main(String[] args) throws Exception {
        File i18nDir = new File("build/i18n-assets/i18n");
        if (i18nDir.isDirectory()) {
            I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);
        }
        testConstants();
        testEcdsaP256VerificationAndRotation();
        testLiveProductionCatalogIfPresent();
        testOfficialUrlAllowlist();
        testClosedSafeGpuEnvAllowlist();
        testBundledRulesSeedAndAll22GoldenFixtures();
        testDeviceMatchingEdgeCases();
        testParseFullCatalogAndMaliciousFiltering();
        testParsePackManifest();
        testPackPathsAndMaterializeGuestIcdJson();
        testFindLatestCompatibleReleaseAndChannelUpdates();
        testPlanOneTapGpuScenarios();
        testChannelDisplayAndMismatchEvaluation();

        System.out.println("GpuCatalogLogicTest: " + passed + " checks passed");
    }

    /* ======================== 1. CONSTANTS ======================== */

    private static void testConstants() {
        check("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEbpobz9ReiX/YOJHl9pXDEP8wUdF9XBbdWCvzp0YuIUSATr6yxmCYiHGA60PGgjUyBMMpxyJzF/xd+FzM8dQyCw=="
            .equals(GpuCatalogLogic.CATALOG_PUBKEY_K1_SPKI_B64), "k1 SPKI pinned");
        check("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE4Aa/RUr91rbsR7iZ6uuIz8mxh2Eoxe4nc82mGngb9QZdqsIuNmCU/ao2PFAyvrwJkROJ/hby2NtgqHUXX6tfWw=="
            .equals(GpuCatalogLogic.CATALOG_PUBKEY_K2_SPKI_B64), "k2 SPKI pinned");
        check("https://raw.githubusercontent.com/Era-Nova/oronix-gpu/main/catalog/v2/index.json"
            .equals(GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL), "OFFICIAL_CATALOG_INDEX_URL");
        check("https://raw.githubusercontent.com/Era-Nova/oronix-gpu/main/catalog/v2/index.json.sig"
            .equals(GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL), "OFFICIAL_CATALOG_SIG_URL");
        check("https://github.com/Era-Nova/oronix-gpu/releases/download/"
            .equals(GpuCatalogLogic.OFFICIAL_RELEASE_PREFIX), "OFFICIAL_RELEASE_PREFIX");
        check(GpuCatalogLogic.MAX_CATALOG_BYTES == 2 * 1024 * 1024, "MAX_CATALOG_BYTES == 2 MiB");
        check(GpuCatalogLogic.MAX_PACK_BYTES == 128L * 1024L * 1024L, "MAX_PACK_BYTES == 128 MiB");
        check(GpuCatalogLogic.MAX_PACK_ENTRIES == 32, "MAX_PACK_ENTRIES == 32");
        check("/run/oronix/gpu".equals(GpuCatalogLogic.GUEST_GPU_MOUNT_POINT), "GUEST_GPU_MOUNT_POINT");
        check("/run/oronix/gpu/current/icd.json".equals(GpuCatalogLogic.GUEST_GPU_CURRENT_ICD),
            "GUEST_GPU_CURRENT_ICD");
        check(GpuCatalogLogic.REQUIRED_WSI_SENTINEL_LIBS.equals(Arrays.asList(
            "libdrm.so.2",
            "libwayland-client.so.0",
            "libxcb-dri3.so.0",
            "libX11-xcb.so.1",
            "libxshmfence.so.1")), "REQUIRED_WSI_SENTINEL_LIBS exact match");
    }

    /* ======================== 2. ECDSA P-256 VERIFICATION ======================== */

    private static void testEcdsaP256VerificationAndRotation() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp1 = kpg.generateKeyPair();
        KeyPair kp2 = kpg.generateKeyPair();
        KeyPair kpOther = kpg.generateKeyPair();

        String pub1 = Base64.getEncoder().encodeToString(kp1.getPublic().getEncoded());
        String pub2 = Base64.getEncoder().encodeToString(kp2.getPublic().getEncoded());
        String pubOther = Base64.getEncoder().encodeToString(kpOther.getPublic().getEncoded());
        List<String> pinned = Arrays.asList(pub1, pub2);

        byte[] payload = "{\"schemaVersion\":2,\"catalogSeq\":42}\n".getBytes(StandardCharsets.UTF_8);

        Signature s1 = Signature.getInstance("SHA256withECDSA");
        s1.initSign(kp1.getPrivate());
        s1.update(payload);
        String sig1 = Base64.getEncoder().encodeToString(s1.sign());

        Signature s2 = Signature.getInstance("SHA256withECDSA");
        s2.initSign(kp2.getPrivate());
        s2.update(payload);
        String sig2 = Base64.getEncoder().encodeToString(s2.sign());

        check(GpuCatalogLogic.verifyCatalogSignature(payload, sig1, pinned), "k1 signature verifies");
        check(GpuCatalogLogic.verifyCatalogSignature(payload, sig1 + "\n", pinned),
            "trailing newline on signature file accepted");
        check(GpuCatalogLogic.verifyCatalogSignature(payload, sig2, pinned),
            "key rotation: k2 signature verifies");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, sig1, Collections.singletonList(pubOther)),
            "wrong public key rejected");

        /* Tamper single byte of payload -> MUST fail */
        byte[] tampered = Arrays.copyOf(payload, payload.length);
        tampered[tampered.length - 3] ^= 0x01;
        check(!GpuCatalogLogic.verifyCatalogSignature(tampered, sig1, pinned),
            "tampered payload rejected");

        /* Tamper signature bytes -> MUST fail */
        byte[] rawSig = Base64.getDecoder().decode(sig1);
        rawSig[rawSig.length - 1] ^= 0x01;
        String badSig = Base64.getEncoder().encodeToString(rawSig);
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, badSig, pinned),
            "tampered signature rejected");

        /* Malformed inputs */
        check(!GpuCatalogLogic.verifyCatalogSignature(null, sig1, pinned), "null payload rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(new byte[0], sig1, pinned), "empty payload rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, "", pinned), "empty sig rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, "not!valid@base64", pinned), "garbage sig rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, sig1.substring(0, 10) + " " + sig1.substring(10), pinned),
            "internal whitespace in sig rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, sig1 + "\0", pinned),
            "trailing NUL in sig rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, Collections.emptyList().isEmpty() ? sig1 : sig1,
            Collections.emptyList()), "empty key list rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(payload, sig1),
            "ephemeral test sig rejected by real pinned Era-Nova keys");

        /* Strict canonical Base64 & ASN.1 DER malleability defenses */
        byte[] validDer = Base64.getDecoder().decode(sig1);
        check(GpuCatalogLogic.isCanonicalP256DerSignature(validDer), "valid DER passes structural check");

        /* Unpadded Base64 must be rejected (find or synthesize a padded sig) */
        String paddedSig = sig1;
        for (int attempt = 0; attempt < 32 && !paddedSig.endsWith("="); attempt++) {
            Signature sx = Signature.getInstance("SHA256withECDSA");
            sx.initSign(kp1.getPrivate());
            sx.update(payload);
            paddedSig = Base64.getEncoder().encodeToString(sx.sign());
        }
        if (paddedSig.endsWith("=")) {
            String unpadded = paddedSig.replace("=", "");
            check(!GpuCatalogLogic.verifyCatalogSignature(payload, unpadded, pinned),
                "unpadded Base64 signature rejected");
            /* Non-canonical trailing unused bits before '=' must be rejected */
            int padIdx = paddedSig.indexOf('=');
            char beforePad = paddedSig.charAt(padIdx - 1);
            String b64Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            int idx = b64Alphabet.indexOf(beforePad);
            char mutated = b64Alphabet.charAt(idx ^ 1);
            String nonCanonB64 = paddedSig.substring(0, padIdx - 1) + mutated + paddedSig.substring(padIdx);
            check(!GpuCatalogLogic.verifyCatalogSignature(payload, nonCanonB64, pinned),
                "non-canonical Base64 trailing bits rejected");
        }

        /* Trailing garbage byte after DER SEQUENCE must be rejected */
        byte[] trailingDer = Arrays.copyOf(validDer, validDer.length + 1);
        trailingDer[trailingDer.length - 1] = 0x00;
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(trailingDer), "DER trailing garbage rejected structurally");
        check(!GpuCatalogLogic.verifyCatalogSignature(
            payload, Base64.getEncoder().encodeToString(trailingDer), pinned),
            "DER trailing garbage rejected by verifier");

        /* Non-minimal long-form DER length (0x30 0x81 <len>) must be rejected */
        byte[] longLenDer = new byte[validDer.length + 1];
        longLenDer[0] = 0x30;
        longLenDer[1] = (byte) 0x81;
        longLenDer[2] = validDer[1];
        System.arraycopy(validDer, 2, longLenDer, 3, validDer.length - 2);
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(longLenDer), "non-minimal DER length rejected");
        check(!GpuCatalogLogic.verifyCatalogSignature(
            payload, Base64.getEncoder().encodeToString(longLenDer), pinned),
            "non-minimal DER length rejected by verifier");

        /* Non-minimal leading zero in INTEGER r must be rejected */
        byte[] nonMinZeroR = new byte[]{ 0x30, 0x07, 0x02, 0x02, 0x00, 0x01, 0x02, 0x01, 0x01 };
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(nonMinZeroR), "non-minimal leading zero in r rejected");
        /* Negative INTEGER in r (MSB=1 without 0x00 prefix) must be rejected */
        byte[] negR = new byte[]{ 0x30, 0x06, 0x02, 0x01, (byte) 0x80, 0x02, 0x01, 0x01 };
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(negR), "negative DER integer r rejected");
        /* Zero scalar r=0 must be rejected */
        byte[] zeroR = new byte[]{ 0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x01 };
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(zeroR), "zero scalar r rejected");
        /* Scalar r == P256_ORDER must be rejected */
        byte[] orderBytes = new byte[]{
            0x00,
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00,
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
            (byte) 0xBC, (byte) 0xE6, (byte) 0xFA, (byte) 0xAD, (byte) 0xA7, 0x17, (byte) 0x9E, (byte) 0x84,
            (byte) 0xF3, (byte) 0xB9, (byte) 0xCA, (byte) 0xC2, (byte) 0xFC, 0x63, 0x25, 0x51
        };
        byte[] orderDer = new byte[2 + 2 + orderBytes.length + 3];
        orderDer[0] = 0x30;
        orderDer[1] = (byte) (orderDer.length - 2);
        orderDer[2] = 0x02;
        orderDer[3] = (byte) orderBytes.length;
        System.arraycopy(orderBytes, 0, orderDer, 4, orderBytes.length);
        orderDer[4 + orderBytes.length] = 0x02;
        orderDer[5 + orderBytes.length] = 0x01;
        orderDer[6 + orderBytes.length] = 0x01;
        check(!GpuCatalogLogic.isCanonicalP256DerSignature(orderDer), "scalar r == P256_ORDER rejected");
        /* Scalar r == P256_ORDER - 1 is structurally valid */
        orderDer[4 + orderBytes.length - 1] = 0x50;
        check(GpuCatalogLogic.isCanonicalP256DerSignature(orderDer), "scalar r == P256_ORDER - 1 accepted structurally");
    }

    private static void testLiveProductionCatalogIfPresent() throws IOException {
        File idxFile = new File("/home/hack/dev/Era-Nova/oronix-gpu/catalog/v2/index.json");
        File sigFile = new File("/home/hack/dev/Era-Nova/oronix-gpu/catalog/v2/index.json.sig");
        if (!idxFile.isFile() || !sigFile.isFile()) return;

        byte[] indexBytes = Files.readAllBytes(idxFile.toPath());
        String sigText = new String(Files.readAllBytes(sigFile.toPath()), StandardCharsets.UTF_8);
        check(GpuCatalogLogic.verifyCatalogSignature(indexBytes, sigText),
            "real production catalog/v2/index.json verifies against pinned k1");

        GpuCatalogLogic.CatalogV2 cat =
            GpuCatalogLogic.parseCatalog(new String(indexBytes, StandardCharsets.UTF_8));
        check(cat.schemaVersion == 2 && !cat.isRulesSeedOnly(), "real production catalog parsed");
        check(cat.families.size() >= 2 && cat.channels.size() >= 8 && !cat.releases.isEmpty(),
            "real production catalog has families/channels/releases");
    }

    /* ======================== 3. OFFICIAL URL ALLOWLIST ======================== */

    private static void testOfficialUrlAllowlist() {
        check(GpuCatalogLogic.isOfficialGpuReleaseUrl(
            REL_PREFIX + "turnip-banner-v27.0.0/turnip-standard-v27.0.0-host.zip"),
            "valid official host zip URL");
        check(GpuCatalogLogic.isOfficialGpuReleaseUrl(
            REL_PREFIX + "panvk-kirin990-v1.0.004-oronix.1/panvk-kirin990-guest.zip"),
            "valid official guest zip URL");

        String[] badUrls = {
            null,
            "",
            REL_PREFIX,
            REL_PREFIX + "only-tag-no-file",
            REL_PREFIX + "tag/",
            REL_PREFIX + "/leading-slash.zip",
            REL_PREFIX + "tag//double-slash.zip",
            REL_PREFIX + "tag/../evil.zip",
            REL_PREFIX + "tag/%2e%2e/evil.zip",
            REL_PREFIX + "tag/%2f/evil.zip",
            REL_PREFIX + "tag/evil.zip?token=abc",
            REL_PREFIX + "tag/evil.zip#frag",
            REL_PREFIX + "tag/evil\\zip",
            REL_PREFIX + "tag/has space.zip",
            REL_PREFIX + "tag/ctrl\n.zip",
            "https://github.com/Era-Nova/oronix-gpu@evil.com/releases/download/v1/a.zip",
            "https://github.com/The412Banner/Banners-Turnip/releases/download/v1/a.zip",
            "http://github.com/Era-Nova/oronix-gpu/releases/download/v1/a.zip",
        };
        for (String bad : badUrls) {
            check(!GpuCatalogLogic.isOfficialGpuReleaseUrl(bad), "rejected bad URL: " + bad);
        }
    }

    /* ======================== 4. CLOSED SAFE GPU ENV ALLOWLIST ======================== */

    private static void testClosedSafeGpuEnvAllowlist() {
        String[] goodKeys = {
            "TU_DEBUG", "FD_MESA_DEBUG", "IR3_SHADER_DEBUG", "PAN_MESA_DEBUG",
            "PANVK_KBASE_DRI3", "PANFROST_DEBUG", "RADV_PERFTEST",
            "MESA_VK_WSI_PRESENT_MODE", "MESA_SHADER_CACHE_DISABLE",
            "ZINK_DESCRIPTORS", "DRI_PRIME", "VK_LOADER_DEBUG"
        };
        for (String k : goodKeys) {
            check(GpuCatalogLogic.isSafeGpuEnvKey(k), "allowed GPU env key: " + k);
            check(GuestConfigLogic.isSafeGpuEnvKey(k), "GuestConfigLogic parity allowed key: " + k);
        }

        String[] badKeys = {
            null, "", "A", "tu_debug", "LD_PRELOAD", "LD_LIBRARY_PATH", "PATH",
            "VK_DRIVER_FILES", "VK_ICD_FILENAMES", "ORONIX_TOKEN", "HOME",
            "XDG_RUNTIME_DIR", "VK_LOADER_DEBUG_EXTRA", "TU_BAD-CHAR"
        };
        for (String k : badKeys) {
            check(!GpuCatalogLogic.isSafeGpuEnvKey(k), "blocked env key: " + k);
            check(!GuestConfigLogic.isSafeGpuEnvKey(k), "GuestConfigLogic parity blocked key: " + k);
        }

        check(GpuCatalogLogic.isSafeGpuEnvValue("1") && GuestConfigLogic.isSafeGpuEnvValue("1"),
            "simple value allowed (parity)");
        check(GpuCatalogLogic.isSafeGpuEnvValue("sysmem,noconform") && GuestConfigLogic.isSafeGpuEnvValue("sysmem,noconform"),
            "comma value allowed (parity)");
        check(GpuCatalogLogic.isSafeGpuEnvValue("a=1:b/2+c-d.e") && GuestConfigLogic.isSafeGpuEnvValue("a=1:b/2+c-d.e"),
            "safe chars allowed (parity)");

        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 257; i++) tooLong.append('a');
        String[] badVals = {
            null, "", tooLong.toString(),
            "1\nLD_PRELOAD=/evil.so", "1\r2", "1\0",
            "has space", "a;id", "a&id", "a|cat", "$(id)", "`id`",
            "(sub)", "a<b", "a>b", "a\\b", "a'b", "a\"b"
        };
        for (String v : badVals) {
            check(!GpuCatalogLogic.isSafeGpuEnvValue(v), "blocked env val: " + v);
            check(!GuestConfigLogic.isSafeGpuEnvValue(v), "GuestConfigLogic parity blocked val: " + v);
        }

        Map<String, String> raw = new LinkedHashMap<>();
        raw.put("PANVK_KBASE_DRI3", "1");
        raw.put("LD_PRELOAD", "/tmp/evil.so");
        raw.put("TU_DEBUG", "$(id)");
        raw.put("VK_LOADER_DEBUG", "error,warn");
        Map<String, String> filtered = GpuCatalogLogic.filterSafeGpuEnv(raw);
        check(filtered.size() == 2
            && "1".equals(filtered.get("PANVK_KBASE_DRI3"))
            && "error,warn".equals(filtered.get("VK_LOADER_DEBUG"))
            && !filtered.containsKey("LD_PRELOAD")
            && !filtered.containsKey("TU_DEBUG"),
            "filterSafeGpuEnv keeps only valid safe pairs");
    }

    /* ======================== 5. BUNDLED RULES-SEED & 22 GOLDEN FIXTURES ======================== */

    private static void testBundledRulesSeedAndAll22GoldenFixtures() throws IOException {
        File seedFile = new File("app/assets/gpu/rules-seed.json");
        check(seedFile.isFile(), "bundled app/assets/gpu/rules-seed.json exists");
        String seedJson = new String(Files.readAllBytes(seedFile.toPath()), StandardCharsets.UTF_8);
        GpuCatalogLogic.CatalogV2 seed = GpuCatalogLogic.parseCatalog(seedJson);

        check(seed.schemaVersion == 2, "seed schemaVersion == 2");
        check(seed.isRulesSeedOnly(), "seed isRulesSeedOnly == true");
        check(seed.minHostVersionCode == 27, "seed minHostVersionCode == 27");
        check(seed.families.size() == 2, "seed has 2 families (turnip, panvk)");
        check(seed.channels.size() == 8, "seed has 8 channels");
        check(seed.quirks.size() == 2, "seed has 2 quirks");
        check(seed.deviceRules.size() == 14, "seed has 14 deviceRules");
        check("1".equals(seed.family("panvk").defaultGuestEnv.get("PANVK_KBASE_DRI3")),
            "panvk family defaultGuestEnv parsed");

        /* All 22 golden device fixtures mirroring oronix-gpu/tests/device_fixtures.json verbatim */
        Object[][] fixtures = {
            /* name, renderer, soc, manufacturer, isOneUi, kernelDevices, expAction, expRuleId, expChannel, expQuirks */
            {
                "Snapdragon 8 Gen 2 on Samsung One UI",
                "Adreno (TM) 740", "SM8550", "samsung", true, null,
                "recommend", "adreno-8g2-oneui", "turnip/8g2-oneui", Collections.emptyList()
            },
            {
                "Snapdragon 8 Gen 2 on Xiaomi (non-Samsung) -> Standard",
                "Adreno (TM) 740", "SM8550", "Xiaomi", false, null,
                "recommend", "adreno-6xx-7xx-standard", "turnip/standard", Collections.emptyList()
            },
            {
                "Snapdragon 8 Elite (Adreno 830) -> A8xx",
                "Adreno (TM) 830", "SM8750", "OnePlus", false, null,
                "recommend", "adreno-8xx", "turnip/a8xx", Collections.emptyList()
            },
            {
                "Adreno 710 / Snapdragon 7s Gen 2 -> 710-720-Test",
                "Adreno (TM) 710", "SM7435", "Xiaomi", false, null,
                "recommend", "adreno-710-720", "turnip/710-720-test", Collections.emptyList()
            },
            {
                "Snapdragon 8 Gen 3 (Adreno 750) -> Standard",
                "Adreno (TM) 750", "SM8650", "Xiaomi", false, null,
                "recommend", "adreno-6xx-7xx-standard", "turnip/standard", Collections.emptyList()
            },
            {
                "Snapdragon 865 (Adreno 650) -> Standard",
                "Adreno (TM) 650", "SM8250", "Sony", false, null,
                "recommend", "adreno-6xx-7xx-standard", "turnip/standard", Collections.emptyList()
            },
            {
                "Adreno 540 legacy -> unsupported",
                "Adreno (TM) 540", "MSM8998", "OnePlus", false, null,
                "unsupported", "adreno-legacy-unsupported", "", Collections.emptyList()
            },
            {
                "Huawei Mate 30 (Kirin 990, Mali-G76, HarmonyOS 4.2 API 31)",
                "Mali-G76", "KIRIN990", "HUAWEI", false, Collections.singletonList("/dev/mali0"),
                "recommend", "kirin990-mali-g76", "panvk/kirin990", Collections.singletonList("kirin990-kbase")
            },
            {
                "Huawei Mate 30 on API 29/30 with empty SOC_MODEL (renderer + manufacturer)",
                "Mali-G76", "", "HUAWEI", false, null,
                "recommend", "kirin990-mali-g76", "panvk/kirin990", Collections.singletonList("kirin990-kbase")
            },
            {
                "Honor Kirin 990 with hi3690 board platform fallback",
                "", "hi3690", "HONOR", false, null,
                "recommend", "kirin990-soc", "panvk/kirin990", Collections.singletonList("kirin990-kbase")
            },
            {
                "MediaTek Helio G90T Mali-G76 must NOT match Huawei Kirin 990 rule",
                "Mali-G76 MC4", "MT6785", "Xiaomi", false, null,
                "recommend", "panvk-mali-universal", "panvk/universal", Collections.emptyList()
            },
            {
                "Dimensity 9400 Immortalis-G925 -> PanVK-Universal",
                "Immortalis-G925 MC12", "MT6991", "vivo", false, null,
                "recommend", "panvk-mali-universal", "panvk/universal", Collections.emptyList()
            },
            {
                "Xiaomi XRing O1 Immortalis-G925 -> PanVK-Universal",
                "Immortalis-G925", "XRING O1", "Xiaomi", false, null,
                "recommend", "panvk-mali-universal", "panvk/universal", Collections.emptyList()
            },
            {
                "Xiaomi XRing O3 / Mali-G2 (v15) -> unsupported",
                "Immortalis-G2", "XRING O3", "Xiaomi", false, null,
                "unsupported", "mali-v15-unsupported", "", Collections.emptyList()
            },
            {
                "Mali-G1 Ultra (v14) must match PanVK-Universal, NOT G2 v15",
                "Mali-G1 Ultra MC12", "MT6993", "OPPO", false, null,
                "recommend", "panvk-mali-universal", "panvk/universal", Collections.emptyList()
            },
            {
                "Google Pixel 9 Tensor G4 Mali-G715 -> PanVK-Universal",
                "Mali-G715", "Tensor G4", "Google", false, null,
                "recommend", "panvk-mali-universal", "panvk/universal", Collections.emptyList()
            },
            {
                "Google Pixel 10 Tensor G5 PowerVR -> unsupported",
                "PowerVR DXT-48-1536", "Tensor G5", "Google", false, null,
                "unsupported", "powervr-unsupported", "", Collections.emptyList()
            },
            {
                "Huawei Mate 60 Pro Kirin 9000S Maleoon -> unsupported",
                "Maleoon 910", "KIRIN9000S", "HUAWEI", false, null,
                "unsupported", "maleoon-unsupported", "", Collections.emptyList()
            },
            {
                "Samsung Exynos 2400 Xclipse 940 -> unsupported",
                "ANGLE (Samsung Xclipse 940)", "S5E9945", "samsung", false, null,
                "unsupported", "xclipse-unsupported", "", Collections.emptyList()
            },
            {
                "Legacy Mali-T880 Midgard -> unsupported",
                "Mali-T880", "HI3650", "HUAWEI", false, null,
                "unsupported", "mali-legacy-unsupported", "", Collections.emptyList()
            },
            {
                "Software renderer SwiftShader -> unsupported",
                "Android Emulator OpenGL ES Translator (SwiftShader)", "", "Google", false, null,
                "unsupported", "software-unsupported", "", Collections.emptyList()
            },
            {
                "Completely unknown GPU -> unknown",
                "FutureGPU 9000", "FUTURE1", "Acme", false, null,
                "unknown", "", "", Collections.emptyList()
            },
        };

        check(fixtures.length == 22, "all 22 golden device fixtures included");
        for (Object[] f : fixtures) {
            String name = (String) f[0];
            String renderer = (String) f[1];
            String soc = (String) f[2];
            String mfr = (String) f[3];
            boolean isOneUi = (Boolean) f[4];
            @SuppressWarnings("unchecked")
            List<String> kdevs = (List<String>) f[5];
            String expAction = (String) f[6];
            String expRuleId = (String) f[7];
            String expChannel = (String) f[8];
            @SuppressWarnings("unchecked")
            List<String> expQuirks = (List<String>) f[9];

            GpuCatalogLogic.DeviceProbeInput probe = new GpuCatalogLogic.DeviceProbeInput(
                true, renderer, soc, mfr, "", isOneUi, kdevs);
            GpuCatalogLogic.DeviceMatchResult res = GpuCatalogLogic.matchDevice(seed, probe);

            check(expAction.equals(res.action), "[" + name + "] action=" + res.action + " expected=" + expAction);
            check("recommend".equals(expAction) == res.supported, "[" + name + "] supported flag");
            check(expRuleId.equals(res.ruleId), "[" + name + "] ruleId=" + res.ruleId + " expected=" + expRuleId);
            check(expChannel.equals(res.channelId), "[" + name + "] channel=" + res.channelId + " expected=" + expChannel);
            check(expQuirks.equals(res.quirkIds), "[" + name + "] quirks=" + res.quirkIds + " expected=" + expQuirks);

            if ("unsupported".equals(expAction)) {
                check(!res.reasonEn.isEmpty() && !res.reasonZh.isEmpty(),
                    "[" + name + "] unsupported provides EN & ZH reasons");
            }
            if ("panvk/kirin990".equals(expChannel)) {
                check(res.effectiveHostPolicy.autoSysVkEligible && res.effectiveHostPolicy.preferSysVkBeforeCustomHost,
                    "[" + name + "] Kirin 990 effectiveHostPolicy prefers SysVk");
                check("1".equals(res.effectiveGuestEnv.get("PANVK_KBASE_DRI3")),
                    "[" + name + "] Kirin 990 effectiveGuestEnv has PANVK_KBASE_DRI3=1");
                check(!res.noticesEn.isEmpty() && !res.noticesZh.isEmpty(),
                    "[" + name + "] Kirin 990 quirk notice populated");
            }
        }
    }

    private static void testDeviceMatchingEdgeCases() throws IOException {
        String seedJson = new String(
            Files.readAllBytes(new File("app/assets/gpu/rules-seed.json").toPath()),
            StandardCharsets.UTF_8);
        GpuCatalogLogic.CatalogV2 seed = GpuCatalogLogic.parseCatalog(seedJson);

        /* Non-ARM64 immediately rejected */
        GpuCatalogLogic.DeviceMatchResult x86 = GpuCatalogLogic.matchDevice(
            seed,
            new GpuCatalogLogic.DeviceProbeInput(false, "Adreno (TM) 750", "SM8650", "Xiaomi", "", false, null));
        check(!x86.supported && x86.isExplicitlyUnsupported() && "non-arm64-unsupported".equals(x86.ruleId),
            "non-arm64 rejected");

        /* Brand fallback for manufacturers constraint (manufacturer empty, brand = HONOR) */
        GpuCatalogLogic.DeviceMatchResult brandHit = GpuCatalogLogic.matchDevice(
            seed,
            new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G76", "", "", "HONOR", false, null));
        check(brandHit.supported && "kirin990-mali-g76".equals(brandHit.ruleId),
            "brand matches manufacturers constraint case-insensitively");

        /* kernelDevicesPresent constraint: omitted (null) skips check; empty list fails; present passes */
        String kdevCatalogJson = "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"officialReleasePrefix\": \"" + REL_PREFIX + "\",\n"
            + "  \"families\": {\"panvk\": {\"displayName\":{\"en\":\"PanVK\",\"zh-CN\":\"PanVK\"},\"hostBackend\":\"panvk\",\"hostPolicy\":{\"autoSysVkEligible\":true,\"preferSysVkBeforeCustomHost\":true},\"hostLibPrefix\":\"libvulkan_panfrost\",\"guestLibName\":\"libvulkan_panfrost.so\",\"icdFileName\":\"panfrost_icd.aarch64.json\"}},\n"
            + "  \"channels\": {\"panvk/universal\": {\"family\":\"panvk\",\"slug\":\"universal\",\"displayName\":\"Universal\",\"status\":\"recommended\",\"targets\":[\"host\",\"guest\"]}},\n"
            + "  \"quirks\": {},\n"
            + "  \"adrenoRegex\": \"adreno[^0-9]*([6-9][0-9]{2})\",\n"
            + "  \"deviceRules\": [{\n"
            + "    \"id\": \"mali-kdev-rule\",\n"
            + "    \"action\": \"recommend\",\n"
            + "    \"when\": {\"rendererRegex\": \"mali-g715\", \"kernelDevicesPresent\": [\"/dev/mali0\"]},\n"
            + "    \"channel\": \"panvk/universal\"\n"
            + "  }]\n"
            + "}\n";
        GpuCatalogLogic.CatalogV2 kcat = GpuCatalogLogic.parseCatalog(kdevCatalogJson);
        check(GpuCatalogLogic.matchDevice(kcat,
            new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G715", "", "Google", "", false, null)).supported,
            "null kernelDevices skips kernelDevicesPresent constraint");
        check(!GpuCatalogLogic.matchDevice(kcat,
            new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G715", "", "Google", "", false, Collections.emptyList())).supported,
            "empty kernelDevices fails kernelDevicesPresent constraint");
        check(GpuCatalogLogic.matchDevice(kcat,
            new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G715", "", "Google", "", false, Collections.singletonList("/dev/mali0"))).supported,
            "matching kernelDevices passes kernelDevicesPresent constraint");
    }

    /* ======================== 6. FULL CATALOG PARSER & MALICIOUS FILTERING ======================== */

    private static String buildSampleFullCatalogJson() {
        return "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"catalogSeq\": 10,\n"
            + "  \"generatedAt\": \"2026-12-26T05:00:00Z\",\n"
            + "  \"minHostVersionCode\": 27,\n"
            + "  \"officialReleasePrefix\": \"" + REL_PREFIX + "\",\n"
            + "  \"families\": {\n"
            + "    \"turnip\": {\n"
            + "      \"displayName\": {\"en\": \"Turnip (Adreno)\", \"zh-CN\": \"Turnip（Adreno）\"},\n"
            + "      \"hostBackend\": \"turnip\",\n"
            + "      \"hostPolicy\": {\"autoSysVkEligible\": false, \"preferSysVkBeforeCustomHost\": false},\n"
            + "      \"hostLibPrefix\": \"libvulkan_freedreno\",\n"
            + "      \"guestLibName\": \"libvulkan_freedreno.so\",\n"
            + "      \"icdFileName\": \"freedreno_icd.aarch64.json\",\n"
            + "      \"kernelDevices\": [\"/dev/kgsl-3d0\"],\n"
            + "      \"defaultGuestEnv\": {\"TU_DEBUG\": \"noconform\", \"LD_PRELOAD\": \"/evil.so\"}\n"
            + "    },\n"
            + "    \"panvk\": {\n"
            + "      \"displayName\": {\"en\": \"PanVK (Mali)\", \"zh-CN\": \"PanVK（Mali）\"},\n"
            + "      \"hostBackend\": \"panvk\",\n"
            + "      \"hostPolicy\": {\"autoSysVkEligible\": true, \"preferSysVkBeforeCustomHost\": true},\n"
            + "      \"hostLibPrefix\": \"libvulkan_panfrost\",\n"
            + "      \"guestLibName\": \"libvulkan_panfrost.so\",\n"
            + "      \"icdFileName\": \"panfrost_icd.aarch64.json\",\n"
            + "      \"kernelDevices\": [\"/dev/mali0\"],\n"
            + "      \"defaultGuestEnv\": {\"PANVK_KBASE_DRI3\": \"1\"}\n"
            + "    }\n"
            + "  },\n"
            + "  \"channels\": {\n"
            + "    \"turnip/standard\": {\n"
            + "      \"family\": \"turnip\", \"slug\": \"standard\", \"displayName\": \"Standard\",\n"
            + "      \"description\": {\"en\": \"Adreno 6xx/7xx\", \"zh-CN\": \"Adreno 6xx/7xx\"},\n"
            + "      \"status\": \"recommended\", \"experimental\": false,\n"
            + "      \"targets\": [\"host\", \"guest\"],\n"
            + "      \"fallbackChannels\": [\"turnip/standard\"],\n"
            + "      \"guestEnv\": {\"TU_DEBUG\": \"sysmem\"},\n"
            + "      \"quirks\": [],\n"
            + "      \"latestReleaseId\": \"turnip/standard@v27.0.0-r3\",\n"
            + "      \"releaseIds\": [\"turnip/standard@v27.0.0-r4-yanked\", \"turnip/standard@v27.0.0-r3\", \"turnip/standard@v27.0.0-r2\", \"turnip/standard@v28.0.0-future\"]\n"
            + "    },\n"
            + "    \"turnip/unified-test\": {\n"
            + "      \"family\": \"turnip\", \"slug\": \"unified-test\", \"displayName\": \"Unified\",\n"
            + "      \"description\": {\"en\": \"Unified\", \"zh-CN\": \"合并包\"},\n"
            + "      \"status\": \"available\", \"experimental\": true,\n"
            + "      \"targets\": [\"host\", \"guest\"],\n"
            + "      \"fallbackChannels\": [\"turnip/unified-test\"],\n"
            + "      \"latestReleaseId\": \"turnip/unified-test@v27.1.0\",\n"
            + "      \"releaseIds\": [\"turnip/unified-test@v27.1.0\"]\n"
            + "    },\n"
            + "    \"turnip/mrpurple\": {\n"
            + "      \"family\": \"turnip\", \"slug\": \"mrpurple\", \"displayName\": \"MrPurple (Host-only)\",\n"
            + "      \"description\": {\"en\": \"Host-only\", \"zh-CN\": \"仅宿主\"},\n"
            + "      \"status\": \"available\", \"experimental\": true,\n"
            + "      \"targets\": [\"host\"],\n"
            + "      \"fallbackChannels\": [\"turnip/mrpurple\", \"turnip/standard\"],\n"
            + "      \"quirks\": [\"host-only-turnip\"],\n"
            + "      \"latestReleaseId\": \"turnip/mrpurple@mrp-1\",\n"
            + "      \"releaseIds\": [\"turnip/mrpurple@mrp-1\"]\n"
            + "    },\n"
            + "    \"panvk/universal\": {\n"
            + "      \"family\": \"panvk\", \"slug\": \"universal\", \"displayName\": \"PanVK-Universal\",\n"
            + "      \"description\": {\"en\": \"Mali\", \"zh-CN\": \"Mali\"},\n"
            + "      \"status\": \"recommended\", \"experimental\": false,\n"
            + "      \"targets\": [\"host\", \"guest\"],\n"
            + "      \"fallbackChannels\": [\"panvk/universal\"],\n"
            + "      \"guestEnv\": {\"PANVK_KBASE_DRI3\": \"1\"},\n"
            + "      \"latestReleaseId\": \"panvk/universal@panvk-v27\",\n"
            + "      \"releaseIds\": [\"panvk/universal@panvk-v27\"]\n"
            + "    },\n"
            + "    \"panvk/kirin990\": {\n"
            + "      \"family\": \"panvk\", \"slug\": \"kirin990\", \"displayName\": \"PanVK-Kirin990\",\n"
            + "      \"description\": {\"en\": \"Kirin 990\", \"zh-CN\": \"麒麟 990\"},\n"
            + "      \"status\": \"available\", \"experimental\": true,\n"
            + "      \"targets\": [\"host\", \"guest\"],\n"
            + "      \"fallbackChannels\": [\"panvk/kirin990\", \"panvk/universal\"],\n"
            + "      \"guestEnv\": {\"PANVK_KBASE_DRI3\": \"1\"},\n"
            + "      \"quirks\": [\"kirin990-kbase\"],\n"
            + "      \"latestReleaseId\": \"panvk/kirin990@kirin-1\",\n"
            + "      \"releaseIds\": [\"panvk/kirin990@kirin-1\"]\n"
            + "    },\n"
            + "    \"turnip/yanked-chan\": {\n"
            + "      \"family\": \"turnip\", \"slug\": \"yanked-chan\", \"displayName\": \"Old\",\n"
            + "      \"description\": {\"en\": \"Old\", \"zh-CN\": \"旧频道\"},\n"
            + "      \"status\": \"yanked\", \"yankReason\": \"Broken on Android 15\",\n"
            + "      \"targets\": [\"host\", \"guest\"],\n"
            + "      \"fallbackChannels\": [\"turnip/standard\"],\n"
            + "      \"latestReleaseId\": \"turnip/yanked-chan@v1\",\n"
            + "      \"releaseIds\": [\"turnip/yanked-chan@v1\"]\n"
            + "    }\n"
            + "  },\n"
            + "  \"quirks\": {\n"
            + "    \"kirin990-kbase\": {\n"
            + "      \"hostPolicyOverride\": {\"autoSysVkEligible\": true, \"preferSysVkBeforeCustomHost\": true},\n"
            + "      \"guestEnv\": {\"PANVK_KBASE_DRI3\": \"1\"},\n"
            + "      \"compat\": {\"minHostVersionCode\": 27},\n"
            + "      \"notice\": {\"en\": \"Kirin 990 kbase 11.38 notice\", \"zh-CN\": \"麒麟 990 kbase 11.38 说明\"}\n"
            + "    },\n"
            + "    \"host-only-turnip\": {\n"
            + "      \"hostPolicyOverride\": {},\n"
            + "      \"guestEnv\": {},\n"
            + "      \"compat\": {},\n"
            + "      \"notice\": {\"en\": \"Host only channel\", \"zh-CN\": \"仅宿主频道\"}\n"
            + "    }\n"
            + "  },\n"
            + "  \"adrenoRegex\": \"adreno[^0-9]*([6-9][0-9]{2})\",\n"
            + "  \"deviceRules\": [\n"
            + "    {\"id\": \"maleoon-unsupported\", \"action\": \"unsupported\", \"when\": {\"rendererRegex\": \"maleoon\"}, \"reason\": {\"en\": \"Unsupported\", \"zh-CN\": \"不支持\"}},\n"
            + "    {\"id\": \"kirin990-mali-g76\", \"action\": \"recommend\", \"when\": {\"allOf\": true, \"rendererRegex\": \"mali[^a-z0-9]*g76\", \"manufacturers\": [\"huawei\", \"honor\"]}, \"channel\": \"panvk/kirin990\", \"quirks\": [\"kirin990-kbase\"]},\n"
            + "    {\"id\": \"panvk-mali-universal\", \"action\": \"recommend\", \"when\": {\"rendererRegex\": \"(?:mali|immortalis)\"}, \"channel\": \"panvk/universal\", \"quirks\": []},\n"
            + "    {\"id\": \"adreno-6xx-7xx-standard\", \"action\": \"recommend\", \"when\": {\"adrenoRange\": [600, 799]}, \"channel\": \"turnip/standard\", \"quirks\": []}\n"
            + "  ],\n"
            + "  \"releases\": {\n"
            + "    \"turnip/standard@v27.0.0-r4-yanked\": {\n"
            + "      \"channel\": \"turnip/standard\", \"tag\": \"v27.0.0-r4-yanked\", \"date\": \"2026-12-26\",\n"
            + "      \"status\": \"yanked\", \"yankReason\": \"Regression\",\n"
            + "      \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"host\": {\"name\": \"h4.zip\", \"url\": \"" + REL_PREFIX + "r4/h4.zip\", \"sha256\": \"" + SHA_1 + "\", \"size\": 2000000, \"minApi\": 30, \"needsLibHardware\": true}\n"
            + "    },\n"
            + "    \"turnip/standard@v27.0.0-r3\": {\n"
            + "      \"channel\": \"turnip/standard\", \"tag\": \"v27.0.0-r3\", \"date\": \"2026-12-25\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"provenance\": {\"recipeId\": \"turnip-successor\", \"kind\": \"ingest\", \"upstreamRepo\": \"SuccessorOrg/Turnip-Next\", \"upstreamTag\": \"v27.0.0-r3\", \"releaseTag\": \"turnip-r3\"},\n"
            + "      \"host\": {\"name\": \"h3.zip\", \"url\": \"" + REL_PREFIX + "r3/h3.zip\", \"sha256\": \"" + SHA_A + "\", \"size\": 2600000, \"minApi\": 30, \"needsLibHardware\": true},\n"
            + "      \"guest\": {\"name\": \"g3.zip\", \"url\": \"" + REL_PREFIX + "r3/g3.zip\", \"sha256\": \"" + SHA_B + "\", \"size\": 3200000, \"minGlibc\": \"2.38\"}\n"
            + "    },\n"
            + "    \"turnip/standard@v27.0.0-r2\": {\n"
            + "      \"channel\": \"turnip/standard\", \"tag\": \"v27.0.0-r2\", \"date\": \"2026-12-24\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"provenance\": {\"recipeId\": \"turnip-banner\", \"kind\": \"ingest\", \"upstreamRepo\": \"The412Banner/Banners-Turnip\", \"upstreamTag\": \"v27.0.0-r2\", \"releaseTag\": \"turnip-r2\"},\n"
            + "      \"host\": {\"name\": \"h2.zip\", \"url\": \"" + REL_PREFIX + "r2/h2.zip\", \"sha256\": \"" + SHA_C + "\", \"size\": 2500000, \"minApi\": 30, \"needsLibHardware\": true},\n"
            + "      \"guest\": {\"name\": \"g2.zip\", \"url\": \"" + REL_PREFIX + "r2/g2.zip\", \"sha256\": \"" + SHA_D + "\", \"size\": 3100000, \"minGlibc\": \"2.38\"}\n"
            + "    },\n"
            + "    \"turnip/standard@v28.0.0-future\": {\n"
            + "      \"channel\": \"turnip/standard\", \"tag\": \"v28.0.0-future\", \"date\": \"2026-12-27\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 99, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"host\": {\"name\": \"hf.zip\", \"url\": \"" + REL_PREFIX + "rf/hf.zip\", \"sha256\": \"" + SHA_2 + "\", \"size\": 2500000, \"minApi\": 28, \"needsLibHardware\": false}\n"
            + "    },\n"
            + "    \"turnip/unified-test@v27.1.0\": {\n"
            + "      \"channel\": \"turnip/unified-test\", \"tag\": \"v27.1.0\", \"date\": \"2026-12-25\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"unified\": {\"name\": \"u1.zip\", \"url\": \"" + REL_PREFIX + "u1/u1.zip\", \"sha256\": \"" + SHA_E + "\", \"size\": 5000000, \"minApi\": 29, \"needsLibHardware\": true, \"minGlibc\": \"2.38\"}\n"
            + "    },\n"
            + "    \"turnip/mrpurple@mrp-1\": {\n"
            + "      \"channel\": \"turnip/mrpurple\", \"tag\": \"mrp-1\", \"date\": \"2026-12-25\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"host\": {\"name\": \"mrp.zip\", \"url\": \"" + REL_PREFIX + "mrp/mrp.zip\", \"sha256\": \"" + SHA_F + "\", \"size\": 2400000, \"minApi\": 29, \"needsLibHardware\": true}\n"
            + "    },\n"
            + "    \"panvk/universal@panvk-v27\": {\n"
            + "      \"channel\": \"panvk/universal\", \"tag\": \"panvk-v27\", \"date\": \"2026-12-26\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"host\": {\"name\": \"ph.zip\", \"url\": \"" + REL_PREFIX + "pv/ph.zip\", \"sha256\": \"" + SHA_1 + "\", \"size\": 10000000, \"minApi\": 28, \"needsLibHardware\": false},\n"
            + "      \"guest\": {\"name\": \"pg.zip\", \"url\": \"" + REL_PREFIX + "pv/pg.zip\", \"sha256\": \"" + SHA_2 + "\", \"size\": 10500000, \"minGlibc\": \"2.38\"}\n"
            + "    },\n"
            + "    \"panvk/kirin990@kirin-1\": {\n"
            + "      \"channel\": \"panvk/kirin990\", \"tag\": \"kirin-1\", \"date\": \"2026-12-26\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27, \"vulkanApiVersion\": \"1.4.370\",\n"
            + "      \"host\": {\"name\": \"kh.zip\", \"url\": \"" + REL_PREFIX + "k1/kh.zip\", \"sha256\": \"" + SHA_3 + "\", \"size\": 8100000, \"minApi\": 28, \"needsLibHardware\": false},\n"
            + "      \"guest\": {\"name\": \"kg.zip\", \"url\": \"" + REL_PREFIX + "k1/kg.zip\", \"sha256\": \"" + SHA_A + "\", \"size\": 8500000, \"minGlibc\": \"2.38\"}\n"
            + "    },\n"
            + "    \"turnip/standard@evil-untrusted\": {\n"
            + "      \"channel\": \"turnip/standard\", \"tag\": \"evil-untrusted\", \"date\": \"2026-12-26\",\n"
            + "      \"status\": \"available\", \"minHostVersionCode\": 27,\n"
            + "      \"host\": {\"name\": \"evil.zip\", \"url\": \"https://github.com/attacker/evil/releases/download/v1/evil.zip\", \"sha256\": \"" + SHA_A + "\", \"size\": 1000, \"minApi\": 28},\n"
            + "      \"guest\": {\"name\": \"badsha.zip\", \"url\": \"" + REL_PREFIX + "v1/badsha.zip\", \"sha256\": \"not-hex\", \"size\": 1000}\n"
            + "    }\n"
            + "  }\n"
            + "}\n";
    }

    private static void testParseFullCatalogAndMaliciousFiltering() {
        GpuCatalogLogic.CatalogV2 cat = GpuCatalogLogic.parseCatalog(buildSampleFullCatalogJson());
        check(cat.catalogSeq == 10 && "2026-12-26T05:00:00Z".equals(cat.generatedAt), "catalog header parsed");
        check(!cat.isRulesSeedOnly(), "full catalog is not rules-seed-only");
        check(cat.release("turnip/standard@evil-untrusted") == null,
            "release with malicious URL & invalid SHA-256 dropped completely");

        /* LD_PRELOAD dropped from family env, channel TU_DEBUG overrides family TU_DEBUG */
        check(!cat.family("turnip").defaultGuestEnv.containsKey("LD_PRELOAD"),
            "LD_PRELOAD stripped from family defaultGuestEnv");
        Map<String, String> eff = GpuCatalogLogic.resolveEffectiveGuestEnv(
            cat, "turnip/standard", Collections.emptyList());
        check("sysmem".equals(eff.get("TU_DEBUG")), "channel guestEnv overrides family defaultGuestEnv");

        /* Invalid schemaVersion / officialReleasePrefix rejected */
        expectIllegalArg(() -> GpuCatalogLogic.parseCatalog(
            "{\"schemaVersion\":1,\"officialReleasePrefix\":\"" + REL_PREFIX + "\"}"),
            "schemaVersion != 2 rejected");
        expectIllegalArg(() -> GpuCatalogLogic.parseCatalog(
            "{\"schemaVersion\":2,\"officialReleasePrefix\":\"https://evil.example/\"}"),
            "wrong officialReleasePrefix rejected");
    }

    /* ======================== 7. PACK MANIFEST PARSER ======================== */

    private static void testParsePackManifest() {
        String unifiedJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"id\": \"turnip-standard-v27.0.0\",\n"
            + "  \"family\": \"turnip\",\n"
            + "  \"channel\": \"turnip/standard\",\n"
            + "  \"target\": \"unified\",\n"
            + "  \"arch\": \"aarch64\",\n"
            + "  \"version\": \"v27.0.0\",\n"
            + "  \"vulkanApiVersion\": \"1.4.370\",\n"
            + "  \"license\": \"MIT\",\n"
            + "  \"upstream\": {\"repo\": \"The412Banner/Banners-Turnip\", \"tag\": \"v27.0.0\", \"sourceUrl\": \"https://github.com/The412Banner/Banners-Turnip/releases/tag/v27.0.0\"},\n"
            + "  \"host\": {\"libraryPath\": \"host/libvulkan_freedreno.so\", \"soname\": \"vulkan.adreno.so\", \"sha256\": \"" + SHA_A + "\", \"minApi\": 30, \"entryPoints\": [\"HMI\"], \"needsLibHardware\": true},\n"
            + "  \"guest\": {\"icdJsonPath\": \"guest/icd.json\", \"libraryPath\": \"guest/lib/libvulkan_freedreno.so\", \"soname\": \"libvulkan_freedreno.so\", \"sha256\": \"" + SHA_B + "\", \"minGlibc\": \"2.38\", \"runpath\": \"" + Elf64InspectLogic.CANONICAL_GUEST_RUNPATH + "\", \"entryPoints\": [\"vk_icdGetInstanceProcAddr\", \"vk_icdNegotiateLoaderICDInterfaceVersion\"]}\n"
            + "}\n";
        GpuCatalogLogic.PackManifest m = GpuCatalogLogic.parsePackManifest(unifiedJson);
        check(m.schemaVersion == 1 && "turnip-standard-v27.0.0".equals(m.id), "pack manifest id & schemaVersion");
        check("unified".equals(m.target) && "aarch64".equals(m.arch), "pack target & arch");
        check(m.host != null && m.host.minApi == 30 && m.host.needsLibHardware, "pack host section");
        check(m.guest != null && "2.38".equals(m.guest.minGlibc), "pack guest section");

        /* Reject bad arch, traversal pack id, missing required host section */
        expectIllegalArg(() -> GpuCatalogLogic.parsePackManifest(unifiedJson.replace("\"aarch64\"", "\"x86_64\"")),
            "x86_64 arch rejected");
        expectIllegalArg(() -> GpuCatalogLogic.parsePackManifest(unifiedJson.replace("turnip-standard-v27.0.0", "bad..id")),
            "pack id with .. rejected");
        expectIllegalArg(() -> GpuCatalogLogic.parsePackManifest(unifiedJson.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")),
            "pack schemaVersion != 1 rejected");
        expectIllegalArg(() -> GpuCatalogLogic.parsePackManifest(
            "{\"schemaVersion\":1,\"id\":\"abc-123\",\"family\":\"turnip\",\"channel\":\"turnip/standard\","
                + "\"target\":\"host\",\"arch\":\"aarch64\",\"version\":\"v1\",\"vulkanApiVersion\":\"1.4.370\","
                + "\"license\":\"MIT\",\"upstream\":{\"repo\":\"a/b\",\"tag\":\"v1\"}}"),
            "host target missing host section rejected");
    }

    /* ======================== 8. PACK PATHS & ICD MATERIALIZATION ======================== */

    private static void testPackPathsAndMaterializeGuestIcdJson() {
        check(GpuCatalogLogic.isValidPackId("turnip-standard-v27.0.0"), "valid packId");
        check(!GpuCatalogLogic.isValidPackId("a..b"), "packId rejects ..");
        check(!GpuCatalogLogic.isValidPackId("../escape"), "packId rejects traversal");
        check(!GpuCatalogLogic.isValidPackId("UPPER"), "packId rejects uppercase");
        check(!GpuCatalogLogic.isValidPackId("ab"), "packId rejects < 3 chars");

        check("/run/oronix/gpu/packs/turnip-std-v27/icd.json"
            .equals(GpuCatalogLogic.guestPackIcdPath("turnip-std-v27")), "guestPackIcdPath");

        String orig = "{\n"
            + "  \"file_format_version\": \"1.0.1\",\n"
            + "  \"ICD\": {\n"
            + "    \"library_path\": \"./lib/libvulkan_freedreno.so\",\n"
            + "    \"api_version\": \"1.4.370\"\n"
            + "  }\n"
            + "}\n";
        String mat = GpuCatalogLogic.materializeGuestIcdJson(orig, "turnip-std-v27", "libvulkan_freedreno.so");
        check(mat.contains("\"file_format_version\": \"1.0.1\""), "preserves file_format_version");
        check(mat.contains("\"api_version\": \"1.4.370\""), "preserves api_version");
        check(mat.contains("\"library_path\": \"/run/oronix/gpu/packs/turnip-std-v27/lib/libvulkan_freedreno.so\""),
            "rewrites library_path to immutable /run/oronix/gpu/packs/<id>/lib/<name>");

        expectIllegalArg(() -> GpuCatalogLogic.materializeGuestIcdJson(orig, "../bad", "libvulkan_freedreno.so"),
            "rejects bad packId in materializeGuestIcdJson");
        expectIllegalArg(() -> GpuCatalogLogic.materializeGuestIcdJson(orig, "turnip-std-v27", "libc.so.6"),
            "rejects non-libvulkan_*.so in materializeGuestIcdJson");
        expectIllegalArg(() -> GpuCatalogLogic.materializeGuestIcdJson("{\"file_format_version\":\"1.0.0\"}",
            "turnip-std-v27", "libvulkan_freedreno.so"),
            "rejects ICD JSON missing ICD object");
    }

    /* ======================== 9. COMPATIBLE RELEASE & CHANNEL UPDATE ======================== */

    private static void testFindLatestCompatibleReleaseAndChannelUpdates() {
        GpuCatalogLogic.CatalogV2 cat = GpuCatalogLogic.parseCatalog(buildSampleFullCatalogJson());

        /* Skips yanked r4 and minHostVersionCode=99 future, returns r3 on API 30+ */
        GpuCatalogLogic.ReleaseEntry rHost = GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/standard", GpuCatalogLogic.TARGET_HOST, 30, 27);
        check(rHost != null && "v27.0.0-r3".equals(rHost.tag), "picks latest non-yanked compatible Host release");

        /* API 29 cannot run Host minApi=30 -> returns null */
        GpuCatalogLogic.ReleaseEntry rHostApi29 = GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/standard", GpuCatalogLogic.TARGET_HOST, 29, 27);
        check(rHostApi29 == null, "Host minApi=30 filtered out on API 29");

        /* Guest has no Android minApi restriction -> still resolves on API 29 */
        GpuCatalogLogic.ReleaseEntry rGuestApi29 = GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/standard", GpuCatalogLogic.TARGET_GUEST, 29, 27);
        check(rGuestApi29 != null && "v27.0.0-r3".equals(rGuestApi29.tag), "Guest resolves on API 29");

        /* Host-only channel mrpurple: exact guest -> null, fallback guest -> turnip/standard */
        check(GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/mrpurple", GpuCatalogLogic.TARGET_GUEST, 30, 27, false) == null,
            "exact mrpurple has no Guest");
        GpuCatalogLogic.ReleaseEntry mrpGuestFb = GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/mrpurple", GpuCatalogLogic.TARGET_GUEST, 30, 27, true);
        check(mrpGuestFb != null && "turnip/standard".equals(mrpGuestFb.channel),
            "mrpurple falls back to turnip/standard for Guest");

        /* minHostVersionCode=26 cannot use releases requiring 27 */
        check(GpuCatalogLogic.findLatestCompatibleRelease(
            cat, "turnip/standard", GpuCatalogLogic.TARGET_HOST, 34, 26) == null,
            "minHostVersionCode=27 skips older Oronix hostVersionCode=26");

        /* Channel update across upstream repo succession (The412Banner -> SuccessorOrg within turnip/standard) */
        GpuCatalogLogic.ChannelUpdateResult upd = GpuCatalogLogic.findChannelUpdate(
            cat, "turnip/standard", "v27.0.0-r2", SHA_C, GpuCatalogLogic.TARGET_HOST, 34, 27);
        check(upd.updateAvailable && !upd.installedYanked && "v27.0.0-r3".equals(upd.latestVersion)
            && "SuccessorOrg/Turnip-Next".equals(upd.targetRelease.provenance.upstreamRepo),
            "detects update across upstream succession within same logical channel");

        /* Already on latest sha256 -> no update */
        GpuCatalogLogic.ChannelUpdateResult upToDate = GpuCatalogLogic.findChannelUpdate(
            cat, "turnip/standard", "v27.0.0-r3", SHA_A, GpuCatalogLogic.TARGET_HOST, 34, 27);
        check(!upToDate.updateAvailable && !upToDate.installedYanked, "same sha256 -> up to date");

        /* Installed on yanked channel -> flags installedYanked and offers fallback channel */
        GpuCatalogLogic.ChannelUpdateResult yankedCh = GpuCatalogLogic.findChannelUpdate(
            cat, "turnip/yanked-chan", "v1", SHA_1, GpuCatalogLogic.TARGET_HOST, 34, 27);
        check(yankedCh.installedYanked && yankedCh.updateAvailable
            && "Broken on Android 15".equals(yankedCh.yankReason)
            && "turnip/standard".equals(yankedCh.targetChannelId),
            "yanked channel detected and offers fallback channel");
    }

    /* ======================== 10. UNIFIED ONE-TAP GPU PLANNER ======================== */

    private static void testPlanOneTapGpuScenarios() {
        GpuCatalogLogic.CatalogV2 cat = GpuCatalogLogic.parseCatalog(buildSampleFullCatalogJson());

        /* 1. Adreno 750 on API 34, fresh -> INSTALL_RECOMMENDED (split Host + Guest) */
        GpuCatalogLogic.DeviceMatchResult adrenoMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Adreno (TM) 750", "SM8650", "Xiaomi", "", false, null));
        GpuCatalogLogic.OneTapGpuPlan p1 = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                adrenoMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                false, false, false, null, null, true, false));
        check(p1.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED, "Adreno fresh -> INSTALL_RECOMMENDED");
        check(p1.needsHostAction && p1.needsGuestAction && !p1.hostAlreadySysVk && !p1.useUnifiedDownload,
            "Adreno needs split Host + Guest");
        check("turnip/standard".equals(p1.resolvedHostChannelId) && "turnip/standard".equals(p1.resolvedGuestChannelId),
            "Adreno resolves to turnip/standard");

        /* 2. Adreno 750 on API 29 -> INCOMPATIBLE_API (Host minApi=30) */
        GpuCatalogLogic.OneTapGpuPlan pApi29 = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                adrenoMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 29, 27,
                false, false, false, null, null, true, false));
        check(pApi29.actionType == GpuCatalogLogic.OneTapActionType.INCOMPATIBLE_API
            && pApi29.hostBlockedByMinApi && pApi29.requiredHostMinApi == 30,
            "Adreno on API 29 blocked by Host minApi=30");

        /* 3. Unified pack channel -> useUnifiedDownload == true */
        GpuCatalogLogic.DeviceMatchResult unifiedMatch = new GpuCatalogLogic.DeviceMatchResult(
            true, "rule-uni", "turnip/unified-test", "turnip", Collections.emptyList(), "", "",
            GpuCatalogLogic.HostPolicy.DEFAULT, Collections.emptyMap(), Collections.emptyList(), Collections.emptyList());
        GpuCatalogLogic.OneTapGpuPlan pUni = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                unifiedMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                false, false, false, null, null, true, false));
        check(pUni.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED
            && pUni.useUnifiedDownload && pUni.unifiedAsset != null && SHA_E.equals(pUni.unifiedAsset.sha256),
            "unified release selects single unified download");

        /* 4. Mali Immortalis-G925, auto mode, SysVk healthy -> hostAlreadySysVk=true, Guest only */
        GpuCatalogLogic.DeviceMatchResult maliMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Immortalis-G925", "MT6991", "vivo", "", false, null));
        GpuCatalogLogic.OneTapGpuPlan pMaliSysVk = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                maliMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                true, false, false, null, null, true, true));
        check(pMaliSysVk.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED
            && pMaliSysVk.hostAlreadySysVk && !pMaliSysVk.needsHostAction && pMaliSysVk.needsGuestAction,
            "Mali SysVk healthy -> skips Host download, installs Guest");
        check("1".equals(pMaliSysVk.effectiveGuestEnv.get("PANVK_KBASE_DRI3")),
            "Mali plan carries PANVK_KBASE_DRI3=1");
        check(pMaliSysVk.anyInstanceMissingWsiLibs, "Option A anyInstanceMissingWsiLibs flag propagated");

        /* 5. Mali Immortalis-G925, auto mode, SysVk TRIPPED -> falls back to Custom Host PanVK */
        GpuCatalogLogic.OneTapGpuPlan pMaliTripped = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                maliMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                true, true, false, null, null, true, false));
        check(!pMaliTripped.hostAlreadySysVk && pMaliTripped.needsHostAction && pMaliTripped.needsGuestAction,
            "Mali SysVk tripped -> falls back to Custom Host PanVK");

        /* 6. Kirin 990 Mali-G76 -> SysVk host + panvk/kirin990 guest + Kirin 990 notice */
        GpuCatalogLogic.DeviceMatchResult kirinMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G76", "KIRIN990", "HUAWEI", "", false, null));
        GpuCatalogLogic.OneTapGpuPlan pKirin = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                kirinMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 31, 27,
                true, false, false, null, null, true, false));
        check(pKirin.hostAlreadySysVk && "panvk/kirin990".equals(pKirin.resolvedGuestChannelId)
            && !pKirin.noticesEn.isEmpty(),
            "Kirin 990 uses SysVk Host + panvk/kirin990 Guest + kbase notice");

        /* 7. Host-only channel (turnip/mrpurple) -> Host from mrpurple, Guest fallback to turnip/standard */
        GpuCatalogLogic.DeviceMatchResult mrpMatch = new GpuCatalogLogic.DeviceMatchResult(
            true, "rule-mrp", "turnip/mrpurple", "turnip", Collections.singletonList("host-only-turnip"), "", "",
            GpuCatalogLogic.HostPolicy.DEFAULT, Collections.emptyMap(), Collections.singletonList("Host only"), Collections.singletonList("仅宿主"));
        GpuCatalogLogic.OneTapGpuPlan pMrp = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                mrpMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                false, false, false, null, null, true, false));
        check(pMrp.hostOnlyChannel && pMrp.needsHostAction && pMrp.needsGuestAction
            && "turnip/mrpurple".equals(pMrp.resolvedHostChannelId)
            && "turnip/standard".equals(pMrp.resolvedGuestChannelId),
            "Host-only channel pairs Host mrpurple with fallback Guest turnip/standard");

        /* 8. Unsupported GPU -> UNSUPPORTED_DEVICE */
        GpuCatalogLogic.DeviceMatchResult unsupMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Maleoon 910", "KIRIN9000S", "HUAWEI", "", false, null));
        GpuCatalogLogic.OneTapGpuPlan pUnsup = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                unsupMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                true, false, false, null, null, true, false));
        check(pUnsup.actionType == GpuCatalogLogic.OneTapActionType.UNSUPPORTED_DEVICE,
            "Unsupported GPU -> UNSUPPORTED_DEVICE");

        /* 9. Up-to-date + custom local Guest preserved + hostTripped repair */
        GpuCatalogLogic.InstalledDriverState latestHost = new GpuCatalogLogic.InstalledDriverState(
            true, "turnip/standard", "v27.0.0-r3", SHA_A, false);
        GpuCatalogLogic.InstalledDriverState customGuest = new GpuCatalogLogic.InstalledDriverState(
            true, "local/custom", "my-build", SHA_D, true);
        GpuCatalogLogic.OneTapGpuPlan pUpToDate = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                adrenoMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                false, false, false, latestHost, customGuest, true, false));
        check(pUpToDate.actionType == GpuCatalogLogic.OneTapActionType.UP_TO_DATE
            && pUpToDate.guestPreservedCustomLocal && !pUpToDate.needsHostAction && !pUpToDate.needsGuestAction,
            "latest Host + custom local Guest -> UP_TO_DATE without nagging");

        GpuCatalogLogic.OneTapGpuPlan pHostTripped = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                adrenoMatch, GuestConfigLogic.HOST_GPU_MODE_AUTO, 34, 27,
                false, false, true, latestHost, customGuest, true, false));
        check(pHostTripped.needsHostAction && pHostTripped.actionType == GpuCatalogLogic.OneTapActionType.SYNC_AND_UPDATE,
            "hostTripped triggers Host repair action");

        /* 10. HOST_GPU_MODE_OFF -> HOST_DISABLED */
        GpuCatalogLogic.OneTapGpuPlan pOff = GpuCatalogLogic.planOneTapGpu(
            cat,
            new GpuCatalogLogic.OneTapGpuInput(
                adrenoMatch, GuestConfigLogic.HOST_GPU_MODE_OFF, 34, 27,
                false, false, false, null, null, true, false));
        check(pOff.actionType == GpuCatalogLogic.OneTapActionType.HOST_DISABLED, "off mode -> HOST_DISABLED");
    }

    /* ======================== 11. CHANNEL DISPLAY & MISMATCH EVALUATION ======================== */

    private static void testChannelDisplayAndMismatchEvaluation() {
        GpuCatalogLogic.CatalogV2 cat = GpuCatalogLogic.parseCatalog(buildSampleFullCatalogJson());
        check("Standard".equals(GpuCatalogLogic.channelDisplayName(cat, "turnip/standard")),
            "channelDisplayName uses catalog displayName");
        check("MrPurple (Host-only)".equals(GpuCatalogLogic.channelDisplayName(cat, "turnip/mrpurple")),
            "channelDisplayName for mrpurple");
        check("custom-slug".equals(GpuCatalogLogic.channelDisplayName(null, "turnip/custom-slug")),
            "channelDisplayName falls back to slug when catalog is null");

        GpuCatalogLogic.DeviceMatchResult adrenoMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Adreno (TM) 750", "SM8650", "Xiaomi", "", false, null));

        /* Matching host + guest == recommended -> NONE */
        GpuCatalogLogic.ChannelMismatch ok = GpuCatalogLogic.evaluateChannelMismatch(
            cat, adrenoMatch, "turnip", "turnip/standard", "turnip", "turnip/standard");
        check(!ok.hasMismatch() && ok.kind == GpuCatalogLogic.ChannelMismatchKind.NONE,
            "matching channels produce NONE");

        /* Host-only turnip/mrpurple paired with fallback Guest turnip/standard -> HOST_NOT_RECOMMENDED only (no host-guest conflict!) */
        GpuCatalogLogic.ChannelMismatch mrpPaired = GpuCatalogLogic.evaluateChannelMismatch(
            cat, adrenoMatch, "turnip", "turnip/mrpurple", "turnip", "turnip/standard");
        check(mrpPaired.hasMismatch() && !mrpPaired.hostGuestMismatch
            && mrpPaired.hostNotRecommended && !mrpPaired.guestNotRecommended
            && mrpPaired.kind == GpuCatalogLogic.ChannelMismatchKind.HOST_NOT_RECOMMENDED,
            "Host-only mrpurple paired with fallback turnip/standard avoids false host-guest mismatch");

        /* Different non-fallback channels -> HOST_GUEST_AND_RECOMMENDED_MISMATCH */
        GpuCatalogLogic.ChannelMismatch conflict = GpuCatalogLogic.evaluateChannelMismatch(
            cat, adrenoMatch, "turnip", "turnip/standard", "turnip", "turnip/unified-test");
        check(conflict.hasMismatch() && conflict.hostGuestMismatch && conflict.guestNotRecommended
            && !conflict.hostNotRecommended
            && conflict.kind == GpuCatalogLogic.ChannelMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH,
            "Standard host vs Unified guest triggers HOST_GUEST_AND_RECOMMENDED_MISMATCH");

        /* Diagnostic string formatting */
        String diag = GpuCatalogLogic.formatChannelMismatchDiagnostic(conflict);
        check(diag.contains("HOST_GUEST_AND_RECOMMENDED_MISMATCH")
            && diag.contains("host=turnip/standard")
            && diag.contains("guest=turnip/unified-test")
            && diag.contains("rec=turnip/standard"),
            "formatChannelMismatchDiagnostic formats channel IDs: " + diag);

        /* Localized summary formatting (EN & zh-CN) */
        I18n.setLanguage("en", Locale.US);
        String enSum = GpuCatalogLogic.formatChannelMismatchSummary(cat, conflict);
        check(enSum.contains("Standard") && enSum.contains("Unified"),
            "EN channel mismatch summary includes display names: " + enSum);
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        String zhSum = GpuCatalogLogic.formatChannelMismatchSummary(cat, conflict);
        check(zhSum.contains("Standard") && zhSum.contains("Unified"),
            "zh-CN channel mismatch summary includes display names: " + zhSum);
        I18n.setLanguage("en", Locale.US);

        /* SysVk host (empty hostChannel) + Kirin 990 guest != rec panvk/kirin990 -> GUEST_NOT_RECOMMENDED */
        GpuCatalogLogic.DeviceMatchResult kirinMatch = GpuCatalogLogic.matchDevice(
            cat, new GpuCatalogLogic.DeviceProbeInput(true, "Mali-G76", "KIRIN990", "HUAWEI", "", false, null));
        GpuCatalogLogic.ChannelMismatch guestOnly = GpuCatalogLogic.evaluateChannelMismatch(
            cat, kirinMatch, "", "", "panvk", "panvk/universal");
        check(guestOnly.hasMismatch() && guestOnly.kind == GpuCatalogLogic.ChannelMismatchKind.GUEST_NOT_RECOMMENDED
            && !guestOnly.hostGuestMismatch,
            "SysVk host + non-recommended Guest channel triggers GUEST_NOT_RECOMMENDED");
    }
}
