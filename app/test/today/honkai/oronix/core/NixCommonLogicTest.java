package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Pure-JVM unit tests for NixCommonLogic and JsonStream. */
public final class NixCommonLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static JsonStream stream(String s) {
        return new JsonStream(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static void testNixCommonLogic() {
        check("github:qrzbing/oronix-packages".equals(NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL), "flake url");
        check("https://raw.githubusercontent.com/qrzbing/oronix-packages/master".equals(NixCommonLogic.ORONIX_PACKAGES_RAW_BASE), "raw base");
        check(NixCommonLogic.NIX_ENV_PREFIX.contains("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"), "env prefix");

        check(NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source"), "valid store path");
        check(!NixCommonLogic.isValidStorePath(null), "null store path");
        check(!NixCommonLogic.isValidStorePath("/nix/store/short-name"), "short hash rejected");
        check(!NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-a/b"), "nested slash rejected");
        check(!NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-a b"), "space rejected");

        check("github:qrzbing/oronix-packages".equals(NixCommonLogic.normalizeFlakeUrl("  github:qrzbing/oronix-packages  ")), "trim github url");
        check("path:/etc/oronix/flake".equals(NixCommonLogic.normalizeFlakeUrl("path:/etc/oronix/flake")), "path url");
        check(NixCommonLogic.normalizeFlakeUrl("github:a/b#attr").isEmpty(), "reject # fragment");
        check(NixCommonLogic.normalizeFlakeUrl("github:a/b;id").isEmpty(), "reject shell metachar");
        check(NixCommonLogic.normalizeFlakeUrl("file:///etc/passwd").isEmpty(), "reject file://");

        check("boom".equals(NixCommonLogic.extractError(1, "\u001b[31merror:\u001b[0m boom\n")), "extracts ANSI error line");
        String kill = NixCommonLogic.extractError(137, "building...");
        check(kill.contains("137") && kill.contains("SIGKILL") && kill.contains("building..."), "137 prefixes SIGKILL");
        check("exit 137 (SIGKILL)".equals(NixCommonLogic.extractError(137, "")), "137 empty output");
        check("tail line".equals(NixCommonLogic.extractError(2, "tail line\n")), "falls back to tail output");
    }

    private static void testJsonStream() throws Exception {
        String doc = " { \"k\": \"hi\\n\\u2014\\ud83d\\ude80\", \"b\": true, \"f\": false, "
            + "\"n\": -42, \"skip\": [1, {\"a\": null}, \"x\\\"y\"], \"end\": 7 } ";
        JsonStream js = stream(doc);
        js.expect('{');
        check(js.readStringBytes() == 1 && js.bufEquals("k".getBytes(StandardCharsets.UTF_8)), "bufEquals key");
        js.expect(':');
        check("hi\n\u2014\uD83D\uDE80".equals(js.readString()), "escapes and surrogate pair");
        check(js.tryConsume(','), "comma 1");
        check("b".equals(js.readString()), "key b");
        js.expect(':');
        check(js.readBooleanOrSkip(), "read true");
        check(js.tryConsume(','), "comma 2");
        check("f".equals(js.readString()), "key f");
        js.expect(':');
        check(!js.readBooleanOrSkip(), "read false");
        check(js.tryConsume(','), "comma 3");
        check("n".equals(js.readString()), "key n");
        js.expect(':');
        check(js.readLongOrSkip() == -42L, "read negative long");
        check(js.tryConsume(','), "comma 4");
        check("skip".equals(js.readString()), "key skip");
        js.expect(':');
        js.skipValue(0);
        check(js.tryConsume(','), "comma 5");
        check("end".equals(js.readString()), "key end");
        js.expect(':');
        check(js.readLongOrSkip() == 7L, "read trailing long");
        js.expect('}');

        boolean eofErr = false;
        try { stream("\"unterminated").readString(); } catch (IOException e) { eofErr = true; }
        check(eofErr, "rejects unterminated string");

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 70; i++) deep.append('[');
        for (int i = 0; i < 70; i++) deep.append(']');
        boolean depthErr = false;
        try { stream(deep.toString()).skipValue(0); } catch (IOException e) { depthErr = true; }
        check(depthErr, "rejects excessive nesting");
    }

    public static void main(String[] args) throws Exception {
        testNixCommonLogic();
        testJsonStream();
        System.out.println("NixCommonLogicTest: " + passed + " checks passed");
    }
}
