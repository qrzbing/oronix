package today.honkai.oronix.portal;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class DocumentsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testDocIdCodecAndSecurity();
        testTreeAndAncestors();
        testMimeTypes();
        testThumbnails();
        testSanitizeAndCollisionNames();
        testFileUriAndGuestHomeMapping();
        testOpenUriLogLabel();
        System.out.println("DocumentsLogicTest: " + passed + " checks passed");
    }

    private static void testDocIdCodecAndSecurity() {
        /* Root and nested paths, including Linux filenames with colons and Unicode */
        DocumentsLogic.ParsedDocId root = DocumentsLogic.parseDocId("nix:");
        check(root != null && "nix".equals(root.instanceId) && "".equals(root.relPath) && root.isRoot(),
            "parse root docId");
        check("nix:".equals(DocumentsLogic.rootDocId("nix")), "rootDocId");
        check("nix_dev-1:".equals(DocumentsLogic.rootDocId("nix_dev-1")), "rootDocId with _ and -");

        DocumentsLogic.ParsedDocId colonName = DocumentsLogic.parseDocId("nix-1:renders/scene:2026:v1.blend");
        check(colonName != null && "nix-1".equals(colonName.instanceId)
            && "renders/scene:2026:v1.blend".equals(colonName.relPath) && !colonName.isRoot(),
            "first-colon split preserves colons in filenames");
        check("nix-1:renders/scene:2026:v1.blend".equals(
            DocumentsLogic.encodeDocId("nix-1", "renders/scene:2026:v1.blend")),
            "encodeDocId roundtrip");

        DocumentsLogic.ParsedDocId unicode = DocumentsLogic.parseDocId("nix:文档/作品 (1).kra");
        check(unicode != null && "文档/作品 (1).kra".equals(unicode.relPath), "unicode relPath");

        /* Normal dotfiles stay accessible */
        check(DocumentsLogic.parseDocId("nix:.bashrc") != null, ".bashrc allowed");
        check(DocumentsLogic.parseDocId("nix:.config/nix/nix.conf") != null, ".config/* allowed");
        check(DocumentsLogic.parseDocId("nix:.ssh_backup/key.pub") != null, ".ssh_backup allowed");
        check(!DocumentsLogic.isBlockedRelPath(".bashrc"), ".bashrc not blocked");
        check(!DocumentsLogic.isBlockedRelPath(".config/oronix/template.json"), ".config not blocked");
        check(!DocumentsLogic.isBlockedRelPath(".ssh_backup"), ".ssh_backup not blocked");

        /* .ssh and .ssh/* strictly blocked */
        check(DocumentsLogic.isBlockedRelPath(".ssh"), ".ssh blocked");
        check(DocumentsLogic.isBlockedRelPath(".ssh/id_ed25519"), ".ssh/id_ed25519 blocked");
        check(DocumentsLogic.isBlockedRelPath(".ssh/sub/config"), ".ssh/sub/config blocked");
        check(DocumentsLogic.parseDocId("nix:.ssh") == null, "parseDocId rejects .ssh");
        check(DocumentsLogic.parseDocId("nix:.ssh/id_rsa") == null, "parseDocId rejects .ssh/*");
        check(DocumentsLogic.encodeDocId("nix", ".ssh") == null, "encodeDocId rejects .ssh");
        check(DocumentsLogic.encodeDocId("nix", ".ssh/config") == null, "encodeDocId rejects .ssh/*");
        check(DocumentsLogic.childDocId("nix:", ".ssh") == null, "childDocId rejects .ssh at root");

        /* Parent and child helpers */
        check(DocumentsLogic.parentDocId("nix:") == null, "root has no parent");
        check("nix:".equals(DocumentsLogic.parentDocId("nix:a.txt")), "top-level parent is root");
        check("nix:a/b".equals(DocumentsLogic.parentDocId("nix:a/b/c:d.txt")), "nested parent");
        check("nix:docs".equals(DocumentsLogic.childDocId("nix:", "docs")), "child of root");
        check("nix:docs/a:b.txt".equals(DocumentsLogic.childDocId("nix:docs", "a:b.txt")), "child with colon");
        check(DocumentsLogic.childDocId("nix:", "a/b") == null, "child rejects slash");
        check(DocumentsLogic.childDocId("nix:", "a\\b") == null, "child rejects backslash");
        check(DocumentsLogic.childDocId("nix:", ".") == null, "child rejects dot");
        check(DocumentsLogic.childDocId("nix:", "..") == null, "child rejects dotdot");
        check(DocumentsLogic.childDocId("nix:", "a\0b") == null, "child rejects NUL");

        /* Invalid docId inputs */
        check(DocumentsLogic.parseDocId(null) == null, "null docId");
        check(DocumentsLogic.parseDocId("") == null, "empty docId");
        check(DocumentsLogic.parseDocId("nocolon") == null, "missing colon");
        check(DocumentsLogic.parseDocId(":rel") == null, "empty instId");
        check(DocumentsLogic.parseDocId("bad.id:a") == null, "dot in instId");
        check(DocumentsLogic.parseDocId("bad/id:a") == null, "slash in instId");
        check(DocumentsLogic.parseDocId("bad id:a") == null, "space in instId");
        StringBuilder id65 = new StringBuilder();
        for (int i = 0; i < 65; i++) id65.append('a');
        check(!DocumentsLogic.isValidInstanceId(id65.toString()), "65-char instId rejected");
        check(DocumentsLogic.isValidInstanceId(id65.substring(0, 64)), "64-char instId accepted");

        check(DocumentsLogic.parseDocId("nix:/leading") == null, "leading slash rejected");
        check(DocumentsLogic.parseDocId("nix:trailing/") == null, "trailing slash rejected");
        check(DocumentsLogic.parseDocId("nix:a//b") == null, "double slash rejected");
        check(DocumentsLogic.parseDocId("nix:a\\b") == null, "backslash rejected");
        check(DocumentsLogic.parseDocId("nix:.") == null, "dot segment rejected");
        check(DocumentsLogic.parseDocId("nix:..") == null, "dotdot segment rejected");
        check(DocumentsLogic.parseDocId("nix:a/./b") == null, "mid dot rejected");
        check(DocumentsLogic.parseDocId("nix:a/../b") == null, "mid dotdot rejected");
        check(DocumentsLogic.parseDocId("nix:a\nb") == null, "LF control char rejected");
        check(DocumentsLogic.parseDocId("nix:a\u0000b") == null, "NUL control char rejected");
        check(DocumentsLogic.parseDocId("nix:a\u001fb") == null, "0x1f control char rejected");
        check(DocumentsLogic.parseDocId("nix:a\u007fb") == null, "0x7f DEL rejected");

        StringBuilder tooLong = new StringBuilder("nix:");
        for (int i = 0; i < 4093; i++) tooLong.append('a');
        check(tooLong.length() == 4097, "test string is 4097 chars");
        check(DocumentsLogic.parseDocId(tooLong.toString()) == null, ">4096 docId rejected");
        check(DocumentsLogic.parseDocId(tooLong.substring(0, 4096)) != null, "4096 docId accepted");
    }

    private static void testTreeAndAncestors() {
        check(DocumentsLogic.isChildDocId("nix:", "nix:"), "root is child of self");
        check(DocumentsLogic.isChildDocId("nix:", "nix:a/b/c.txt"), "root contains nested");
        check(DocumentsLogic.isChildDocId("nix:doc", "nix:doc"), "equal docId is child");
        check(DocumentsLogic.isChildDocId("nix:doc", "nix:doc/a.txt"), "strict descendant");
        check(!DocumentsLogic.isChildDocId("nix:doc", "nix:docs/a.txt"), "segment boundary respected");
        check(!DocumentsLogic.isChildDocId("nix:doc/a", "nix:doc"), "parent is not child of descendant");
        check(!DocumentsLogic.isChildDocId("nix:", "other:a"), "cross-instance rejected");
        check(!DocumentsLogic.isChildDocId("nix:", "nix:.ssh"), ".ssh rejected by isChildDocId");
        check(!DocumentsLogic.isChildDocId("nix:", "nix:.ssh/id_ed25519"), ".ssh/* rejected by isChildDocId");

        List<String> fromRoot = DocumentsLogic.ancestorDocIds(null, "nix:a/b/c.txt");
        check(Arrays.asList("nix:", "nix:a", "nix:a/b", "nix:a/b/c.txt").equals(fromRoot),
            "ancestors from null parent start at root");
        check(Collections.singletonList("nix:").equals(DocumentsLogic.ancestorDocIds(null, "nix:")),
            "ancestors of root");
        List<String> fromSub = DocumentsLogic.ancestorDocIds("nix:a", "nix:a/b/c.txt");
        check(Arrays.asList("nix:a", "nix:a/b", "nix:a/b/c.txt").equals(fromSub),
            "ancestors from explicit parent");
        check(Collections.singletonList("nix:a").equals(DocumentsLogic.ancestorDocIds("nix:a", "nix:a")),
            "ancestors when parent == child");
        check(DocumentsLogic.ancestorDocIds("nix:doc", "nix:docs/a") == null,
            "ancestors rejects non-ancestor prefix");
        check(DocumentsLogic.ancestorDocIds("other:", "nix:a") == null,
            "ancestors rejects cross-instance");
        check(DocumentsLogic.ancestorDocIds(null, "nix:.ssh/id_ed25519") == null,
            "ancestors rejects .ssh");
    }

    private static void testMimeTypes() {
        check("application/x-blender".equals(DocumentsLogic.inferMimeType("scene.blend", null)), ".blend");
        check("application/x-blender".equals(DocumentsLogic.inferMimeType("scene.BLEND1", null)), ".blend1 uppercase");
        check("application/x-krita".equals(DocumentsLogic.inferMimeType("art.kra", null)), ".kra");
        check("application/x-krita".equals(DocumentsLogic.inferMimeType("art.krz", null)), ".krz");
        check("image/openraster".equals(DocumentsLogic.inferMimeType("layers.ora", null)), ".ora");
        check("image/x-xcf".equals(DocumentsLogic.inferMimeType("edit.xcf", null)), ".xcf");
        check("image/vnd.adobe.photoshop".equals(DocumentsLogic.inferMimeType("mock.psd", null)), ".psd");
        check("image/x-exr".equals(DocumentsLogic.inferMimeType("render.exr", null)), ".exr");
        check("image/vnd.radiance".equals(DocumentsLogic.inferMimeType("env.hdr", null)), ".hdr");
        check("model/gltf-binary".equals(DocumentsLogic.inferMimeType("mesh.glb", null)), ".glb");
        check("model/gltf+json".equals(DocumentsLogic.inferMimeType("mesh.gltf", null)), ".gltf");
        check("model/obj".equals(DocumentsLogic.inferMimeType("mesh.obj", null)), ".obj");
        check("model/stl".equals(DocumentsLogic.inferMimeType("print.stl", null)), ".stl");

        check("image/png".equals(DocumentsLogic.inferMimeType("a.png", null)), ".png");
        check("image/jpeg".equals(DocumentsLogic.inferMimeType("a.jpg", null)), ".jpg");
        check("image/jpeg".equals(DocumentsLogic.inferMimeType("a.jpeg", null)), ".jpeg");
        check("image/webp".equals(DocumentsLogic.inferMimeType("a.webp", null)), ".webp");
        check("image/gif".equals(DocumentsLogic.inferMimeType("a.gif", null)), ".gif");
        check("image/bmp".equals(DocumentsLogic.inferMimeType("a.bmp", null)), ".bmp");
        check("image/svg+xml".equals(DocumentsLogic.inferMimeType("a.svg", null)), ".svg");
        check("image/tiff".equals(DocumentsLogic.inferMimeType("a.tif", null)), ".tif");
        check("image/tiff".equals(DocumentsLogic.inferMimeType("a.tiff", null)), ".tiff");
        check("image/avif".equals(DocumentsLogic.inferMimeType("a.avif", null)), ".avif");
        check("image/heic".equals(DocumentsLogic.inferMimeType("a.heic", null)), ".heic");

        check("application/pdf".equals(DocumentsLogic.inferMimeType("doc.pdf", null)), ".pdf");
        check("application/epub+zip".equals(DocumentsLogic.inferMimeType("book.epub", null)), ".epub");
        check("application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(
            DocumentsLogic.inferMimeType("doc.docx", null)), ".docx");
        check("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet".equals(
            DocumentsLogic.inferMimeType("sheet.xlsx", null)), ".xlsx");
        check("application/vnd.openxmlformats-officedocument.presentationml.presentation".equals(
            DocumentsLogic.inferMimeType("deck.pptx", null)), ".pptx");
        check("application/vnd.oasis.opendocument.text".equals(
            DocumentsLogic.inferMimeType("doc.odt", null)), ".odt");
        check("text/csv".equals(DocumentsLogic.inferMimeType("data.csv", null)), ".csv");

        check("video/mp4".equals(DocumentsLogic.inferMimeType("v.mp4", null)), ".mp4");
        check("video/x-matroska".equals(DocumentsLogic.inferMimeType("v.mkv", null)), ".mkv");
        check("video/webm".equals(DocumentsLogic.inferMimeType("v.webm", null)), ".webm");
        check("video/quicktime".equals(DocumentsLogic.inferMimeType("v.mov", null)), ".mov");
        check("audio/mpeg".equals(DocumentsLogic.inferMimeType("a.mp3", null)), ".mp3");
        check("audio/wav".equals(DocumentsLogic.inferMimeType("a.wav", null)), ".wav");
        check("audio/ogg".equals(DocumentsLogic.inferMimeType("a.ogg", null)), ".ogg");
        check("audio/opus".equals(DocumentsLogic.inferMimeType("a.opus", null)), ".opus");
        check("audio/flac".equals(DocumentsLogic.inferMimeType("a.flac", null)), ".flac");
        check("audio/mp4".equals(DocumentsLogic.inferMimeType("a.m4a", null)), ".m4a");

        check("text/markdown".equals(DocumentsLogic.inferMimeType("README.md", null)), ".md");
        check("application/json".equals(DocumentsLogic.inferMimeType(".config.json", null)), ".json");
        check("application/xml".equals(DocumentsLogic.inferMimeType("a.xml", null)), ".xml");
        check("text/html".equals(DocumentsLogic.inferMimeType("index.html", null)), ".html");
        check("text/css".equals(DocumentsLogic.inferMimeType("style.css", null)), ".css");
        check("text/javascript".equals(DocumentsLogic.inferMimeType("app.js", null)), ".js");
        check("text/typescript".equals(DocumentsLogic.inferMimeType("app.ts", null)), ".ts");
        check("application/yaml".equals(DocumentsLogic.inferMimeType("a.yaml", null)), ".yaml");
        check("application/yaml".equals(DocumentsLogic.inferMimeType("a.yml", null)), ".yml");
        check("application/toml".equals(DocumentsLogic.inferMimeType("Cargo.toml", null)), ".toml");

        for (String ext : new String[]{
            "nix", "rs", "c", "h", "cpp", "py", "go", "java", "kt", "sh", "txt", "log", "conf", "ini"
        }) {
            check("text/plain".equals(DocumentsLogic.inferMimeType("file." + ext, null)), "." + ext + " -> text/plain");
        }

        check("application/zip".equals(DocumentsLogic.inferMimeType("a.zip", null)), ".zip");
        check("application/x-tar".equals(DocumentsLogic.inferMimeType("a.tar", null)), ".tar");
        check("application/gzip".equals(DocumentsLogic.inferMimeType("a.gz", null)), ".gz");
        check("application/x-xz".equals(DocumentsLogic.inferMimeType("a.xz", null)), ".xz");
        check("application/zstd".equals(DocumentsLogic.inferMimeType("a.zst", null)), ".zst");
        check("application/x-bzip2".equals(DocumentsLogic.inferMimeType("a.bz2", null)), ".bz2");
        check("application/x-7z-compressed".equals(DocumentsLogic.inferMimeType("a.7z", null)), ".7z");
        check("application/vnd.rar".equals(DocumentsLogic.inferMimeType("a.rar", null)), ".rar");
        check("application/vnd.android.package-archive".equals(DocumentsLogic.inferMimeType("a.apk", null)), ".apk");

        /* Fallback and edge cases */
        Map<String, String> platform = new HashMap<>();
        platform.put("customext", "application/x-custom");
        check("application/x-custom".equals(DocumentsLogic.inferMimeType("foo.customext", platform::get)),
            "platform fallback used");
        check("application/octet-stream".equals(DocumentsLogic.inferMimeType("foo.unknown", platform::get)),
            "default octet-stream fallback");
        check("application/octet-stream".equals(DocumentsLogic.inferMimeType("Makefile", platform::get)),
            "extensionless -> octet-stream");
        check("application/octet-stream".equals(DocumentsLogic.inferMimeType(".bashrc", platform::get)),
            "leading-dot extensionless -> octet-stream");
        check("application/octet-stream".equals(DocumentsLogic.inferMimeType(null, null)),
            "null filename -> octet-stream");
    }

    private static void testThumbnails() {
        check(DocumentsLogic.isThumbnailSupported("image/png"), "png thumb");
        check(DocumentsLogic.isThumbnailSupported("image/jpeg"), "jpeg thumb");
        check(DocumentsLogic.isThumbnailSupported("image/webp"), "webp thumb");
        check(DocumentsLogic.isThumbnailSupported("image/gif"), "gif thumb");
        check(DocumentsLogic.isThumbnailSupported("image/bmp"), "bmp thumb");
        check(DocumentsLogic.isThumbnailSupported("IMAGE/PNG"), "case-insensitive thumb");
        check(!DocumentsLogic.isThumbnailSupported("image/svg+xml"), "svg not bitmap thumb");
        check(!DocumentsLogic.isThumbnailSupported("application/pdf"), "pdf not bitmap thumb");
        check(!DocumentsLogic.isThumbnailSupported(null), "null mime not thumb");

        check(DocumentsLogic.computeThumbnailInSampleSize(200, 200, 256, 256) == 1, "small image sample=1");
        check(DocumentsLogic.computeThumbnailInSampleSize(512, 512, 256, 256) == 2, "2x image sample=2");
        check(DocumentsLogic.computeThumbnailInSampleSize(1024, 1024, 256, 256) == 4, "4x image sample=4");
        check(DocumentsLogic.computeThumbnailInSampleSize(4000, 3000, 256, 256) == 8, "4000x3000 sample=8");
        check(DocumentsLogic.computeThumbnailInSampleSize(0, 100, 256, 256) == 1, "zero dim sample=1");
        int pano = DocumentsLogic.computeThumbnailInSampleSize(16000, 200, 256, 256);
        check(pano >= 8 && (pano & (pano - 1)) == 0, "extreme panorama power-of-two OOM guard: " + pano);
        int zeroTarget = DocumentsLogic.computeThumbnailInSampleSize(4000, 3000, 0, 0);
        check(zeroTarget == 8, "zero target falls back to 256");
    }

    private static void testSanitizeAndCollisionNames() {
        check(DocumentsLogic.sanitizeNewFileName(null, "text/plain", null) == null, "null rejected");
        check(DocumentsLogic.sanitizeNewFileName("   ", "text/plain", null) == null, "blank rejected");
        check(DocumentsLogic.sanitizeNewFileName("a/b", "text/plain", null) == null, "slash rejected");
        check(DocumentsLogic.sanitizeNewFileName("a\\b", "text/plain", null) == null, "backslash rejected");
        check(DocumentsLogic.sanitizeNewFileName(".", "text/plain", null) == null, "dot rejected");
        check(DocumentsLogic.sanitizeNewFileName("..", "text/plain", null) == null, "dotdot rejected");
        check(DocumentsLogic.sanitizeNewFileName("bad\nname", "text/plain", null) == null, "LF rejected");
        check(DocumentsLogic.sanitizeNewFileName("bad\0name", "text/plain", null) == null, "NUL rejected");
        check(DocumentsLogic.sanitizeNewFileName("\tname", "text/plain", null) == null, "TAB rejected");

        /* >255 UTF-8 bytes rejected */
        StringBuilder utf8Long = new StringBuilder();
        for (int i = 0; i < 86; i++) utf8Long.append('中'); // 86 * 3 = 258 bytes
        check(DocumentsLogic.sanitizeNewFileName(utf8Long.toString(), "text/plain", null) == null,
            ">255 UTF-8 bytes rejected");
        String okUtf8 = utf8Long.substring(0, 85); // 255 bytes
        check(okUtf8.equals(DocumentsLogic.sanitizeNewFileName(okUtf8, "text/plain", null)),
            "255 UTF-8 bytes accepted without overflowing via ext");

        /* Extension appending rules */
        check("notes.txt".equals(DocumentsLogic.sanitizeNewFileName("notes", "text/plain", null)),
            "extension appended for concrete MIME");
        check("notes.md".equals(DocumentsLogic.sanitizeNewFileName("notes.md", "text/plain", null)),
            "existing extension preserved");
        check("folder".equals(DocumentsLogic.sanitizeNewFileName("folder", DocumentsLogic.MIME_TYPE_DIR, null)),
            "dir never gets extension");
        check("blob".equals(DocumentsLogic.sanitizeNewFileName("blob", "application/octet-stream", null)),
            "octet-stream never appends extension");
        check("any".equals(DocumentsLogic.sanitizeNewFileName("any", "*/*", null)),
            "wildcard never appends extension");
        check(".bashrc".equals(DocumentsLogic.sanitizeNewFileName(".bashrc", "text/plain", null)),
            "dotfile not mutated");
        check("doc.custom".equals(DocumentsLogic.sanitizeNewFileName("doc", "application/x-foo", m -> "custom")),
            "extFromMime callback used");
        check("render.blend".equals(DocumentsLogic.sanitizeNewFileName("render", "application/x-blender", m -> null)),
            "built-in reverse MIME fallback used");

        /* Collision naming */
        check("photo (1).png".equals(DocumentsLogic.numberedFileName("photo.png", 1)), "normal ext collision");
        check("archive.tar (2).gz".equals(DocumentsLogic.numberedFileName("archive.tar.gz", 2)), "multi-dot collision");
        check("notes (1)".equals(DocumentsLogic.numberedFileName("notes", 1)), "extensionless collision");
        check(".bashrc (1)".equals(DocumentsLogic.numberedFileName(".bashrc", 1)), "leading-dot collision");
        check(".config (3).json".equals(DocumentsLogic.numberedFileName(".config.json", 3)), "leading-dot with ext");
        check("trailing. (1)".equals(DocumentsLogic.numberedFileName("trailing.", 1)), "trailing-dot collision");
        String longCollision = DocumentsLogic.numberedFileName(okUtf8, 12);
        check(longCollision.getBytes(StandardCharsets.UTF_8).length <= 255 && longCollision.endsWith(" (12)"),
            "collision name stays within 255 UTF-8 bytes");
    }

    private static void testFileUriAndGuestHomeMapping() {
        /* file:// URI parsing */
        check("/home/alice/report.pdf".equals(
            DocumentsLogic.parseFileUriPath("file:///home/alice/report.pdf")), "basic file:///");
        check("/home/alice/report.pdf".equals(
            DocumentsLogic.parseFileUriPath("file://localhost/home/alice/report.pdf")), "file://localhost/");
        check("/home/alice/report.pdf".equals(
            DocumentsLogic.parseFileUriPath("FILE://LOCALHOST/home/alice/report.pdf")), "case-insensitive scheme+host");
        check("/home/alice/report.pdf".equals(
            DocumentsLogic.parseFileUriPath("file:///home/alice/report.pdf?download=1#page=3")), "strips query & fragment");
        check("/home/alice/a b#c?d%e:中.txt".equals(
            DocumentsLogic.parseFileUriPath("file:///home/alice/a%20b%23c%3Fd%25e%3A%E4%B8%AD.txt")),
            "UTF-8 percent decoding");
        check("/root/文档.pdf".equals(
            DocumentsLogic.parseFileUriPath("file:///root/文档.pdf")), "raw UTF-8 path accepted");

        check(DocumentsLogic.parseFileUriPath("file://evil.com/home/alice/a.txt") == null, "remote host rejected");
        check(DocumentsLogic.parseFileUriPath("file://127.0.0.1/home/alice/a.txt") == null, "IP host rejected");
        check(DocumentsLogic.parseFileUriPath("file:/home/alice/a.txt") == null, "single-slash file URI rejected");
        check(DocumentsLogic.parseFileUriPath("http://localhost/a.txt") == null, "non-file scheme rejected");
        check(DocumentsLogic.parseFileUriPath("file://localhost") == null, "missing path rejected");
        check(DocumentsLogic.parseFileUriPath("file://") == null, "empty file:// rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a%2") == null, "truncated percent rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a%ZZ.txt") == null, "non-hex percent rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/%FF%FE") == null, "invalid UTF-8 rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a%00b") == null, "encoded NUL rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a%0Ab") == null, "encoded LF rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a%7Fb") == null, "encoded DEL rejected");
        check(DocumentsLogic.parseFileUriPath("file:///home/a\nb") == null, "raw LF rejected");
        check(DocumentsLogic.parseFileUriPath(null) == null, "null URI rejected");

        /* Guest path -> home relative path */
        check("docs/report.pdf".equals(
            DocumentsLogic.guestPathToHomeRelPath("/home/alice/docs/report.pdf", "/home/alice")),
            "normal user home child");
        check("scene:1.blend".equals(
            DocumentsLogic.guestPathToHomeRelPath("/root/scene:1.blend", "/root")),
            "root home child with colon");
        check(".bashrc".equals(
            DocumentsLogic.guestPathToHomeRelPath("/home/alice/.bashrc", "/home/alice")),
            "normal dotfile inside home");
        check(DocumentsLogic.guestPathToHomeRelPath("/etc/passwd", "/root") == null, "/etc/passwd rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user2/a.txt", "/home/user") == null,
            "prefix boundary /home/user2 rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user", "/home/user") == null,
            "effectiveHome itself rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user/", "/home/user") == null,
            "effectiveHome trailing slash rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user/.ssh", "/home/user") == null,
            ".ssh dir rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user/.ssh/id_ed25519", "/home/user") == null,
            ".ssh private key rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user/../etc/passwd", "/home/user") == null,
            "dotdot traversal rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/home/user/a\\b", "/home/user") == null,
            "backslash rejected");
        check(DocumentsLogic.guestPathToHomeRelPath("/a.txt", "/") == null,
            "root / as effectiveHome rejected");

        /* Host /proc/self/fd path -> guest path mapping */
        String rawRoot = "/data/user/0/today.honkai.oronix/files/instances/nix-1";
        String canonRoot = "/data/data/today.honkai.oronix/files/instances/nix-1";
        check("/root/docs/report.pdf".equals(
            DocumentsLogic.hostPathToGuestPath(rawRoot + "/root/docs/report.pdf", rawRoot, canonRoot)),
            "raw root host path mapped");
        check("/root/docs/report.pdf".equals(
            DocumentsLogic.hostPathToGuestPath(canonRoot + "/root/docs/report.pdf", rawRoot, canonRoot + "/")),
            "canon root with trailing slash mapped");
        check(DocumentsLogic.hostPathToGuestPath(rawRoot + "0/root/a.pdf", rawRoot, canonRoot) == null,
            "sibling instance prefix rejected");
        check(DocumentsLogic.hostPathToGuestPath(rawRoot, rawRoot, canonRoot) == null,
            "exact rootfs without subpath rejected");
        check(DocumentsLogic.hostPathToGuestPath("/etc/passwd", "/", "/") == null,
            "root / never stripped");
        check(DocumentsLogic.hostPathToGuestPath(rawRoot + "/root/a\0b.pdf", rawRoot, canonRoot) == null,
            "control char in host path rejected");
    }

    private static void testOpenUriLogLabel() {
        /* Loopback hosts preserve valid ports while stripping userinfo/path/query/fragment */
        check("http://127.0.0.1:8080".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1:8080/chat?token=secret#frag")),
            "127.0.0.1 preserves port and strips path/query/fragment");
        check("http://127.0.0.1:8080".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://alice:pw@127.0.0.1:8080/api")),
            "127.0.0.1 strips userinfo");
        check("http://localhost:3000".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://localhost:3000/login")),
            "localhost preserves port");
        check("https://localhost:11434".equals(
            DocumentsLogic.formatOpenUriLogLabel("HTTPS://LOCALHOST:11434/v1/models")),
            "case-insensitive scheme and localhost normalized");
        check("http://[::1]:8080".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://[::1]:8080/ui?k=v")),
            "IPv6 loopback bracketed with port");
        check("http://[::1]:8080".equals(
            DocumentsLogic.formatOpenUriLogLabel("http", "::1", 8080)),
            "bare ::1 formatted as [::1]:port");
        check("http://[::1]:8080".equals(
            DocumentsLogic.formatOpenUriLogLabel("http", "[::1]", 8080)),
            "bracketed [::1] formatted as [::1]:port");

        /* Loopback without port or with invalid port omits port */
        check("http://127.0.0.1".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1/ui")),
            "127.0.0.1 without port");
        check("http://127.0.0.1".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1:0/ui")),
            "port 0 omitted");
        check("http://127.0.0.1".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1:65536/ui")),
            "port >65535 omitted");
        check("http://127.0.0.1".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1:08080/ui")),
            "leading-zero port omitted");
        check("http://[::1]".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://[::1]/ui")),
            "IPv6 loopback without port");

        /* Non-loopback hosts strip port, userinfo, path, query, fragment */
        check("https://example.com".equals(
            DocumentsLogic.formatOpenUriLogLabel("https://example.com:8443/secret/path?a=1#frag")),
            "non-loopback strips port and path");
        check("https://corp.internal".equals(
            DocumentsLogic.formatOpenUriLogLabel("https://alice:pw@corp.internal:9000/foo")),
            "non-loopback strips userinfo and port");
        check("http://127.0.0.1.evil.com".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://127.0.0.1.evil.com:8080/x")),
            "loopback prefix spoof treated as non-loopback");
        check("http://localhost.evil.com".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://localhost.evil.com:8080/x")),
            "localhost prefix spoof treated as non-loopback");
        check("http://[2001:db8::1]".equals(
            DocumentsLogic.formatOpenUriLogLabel("http://[2001:db8::1]:8443/foo")),
            "non-loopback IPv6 strips port");

        /* Authority-less & invalid URIs */
        check("mailto".equals(DocumentsLogic.formatOpenUriLogLabel("mailto:alice@example.com")),
            "mailto logs scheme only");
        check("tel".equals(DocumentsLogic.formatOpenUriLogLabel("tel:+15551234567")),
            "tel logs scheme only");
        check("".equals(DocumentsLogic.formatOpenUriLogLabel(null)), "null -> empty");
        check("".equals(DocumentsLogic.formatOpenUriLogLabel("")), "empty -> empty");
        check("".equals(DocumentsLogic.formatOpenUriLogLabel("no-scheme-here")), "missing colon -> empty");
    }
}
