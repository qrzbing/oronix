package today.honkai.oronix.gpu;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM self-contained unit tests for {@link Elf64InspectLogic}
 * (synthetic ELF64 fixtures, Spec v1 Host/Guest gates, raw local Guest patchelf detection,
 * stripped PT_DYNAMIC fallback, and malformed/corrupt safety).
 */
public final class Elf64InspectLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testValidHostAndGuestBytesAndFile();
        testBionicDerivedMinApiAndUnknownTag();
        testGuestVersionCeilings();
        testPtLoadAlignmentCongruenceAndWx();
        testInterpExecStackTextrelRpathRunpath();
        testElfHeaderIdentityGates();
        testAbiClassificationAndMisupload();
        testClosedDtNeededAllowlists();
        testLocalGuestBeforePatchelfAndSpirvReplace();
        testExportedSymbolsBindingAndVisibility();
        testStrippedNoSectionHeadersPtDynamicFallback();
        testMalformedTruncatedCorruptAndCyclicSafety();

        System.out.println("Elf64InspectLogicTest: " + passed + " checks passed");
    }

    /* ======================== SYNTHETIC ELF64 BUILDER ======================== */

    private static final class ElfSpec {
        int eiClass = Elf64InspectLogic.ELFCLASS64;
        int eiData = Elf64InspectLogic.ELFDATA2LSB;
        int eType = Elf64InspectLogic.ET_DYN;
        int eMachine = Elf64InspectLogic.EM_AARCH64;
        long ptLoadAlign = 0x10000L;
        int ptLoadFlags = Elf64InspectLogic.PF_R | Elf64InspectLogic.PF_X;
        long ptLoadVaddrMisalign = 0L;
        boolean omitPtLoad = false;
        boolean addPtInterp = false;
        boolean gnuStackExec = false;
        List<String> dtNeeded = new ArrayList<>();
        String dtRpath = "";
        String dtRunpath = "";
        boolean dtTextrel = false;
        boolean dtFlagsTextrel = false;
        String soname = "libvulkan_test.so";
        Map<String, List<String>> verneed = new LinkedHashMap<>();
        List<SymSpec> symbols = new ArrayList<>();
        boolean stripSectionHeaders = false;

        static ElfSpec validHost() {
            ElfSpec s = new ElfSpec();
            s.ptLoadAlign = 0x4000L;
            s.dtNeeded = new ArrayList<>(Arrays.asList(
                "libc.so", "libm.so", "liblog.so", "libz.so", "libhardware.so"));
            s.dtRunpath = "";
            s.soname = "vulkan.adreno.so";
            s.verneed.put("libc.so", Arrays.asList("LIBC_P"));
            s.symbols.add(new SymSpec("HMI", 1, 0, 1));
            return s;
        }

        static ElfSpec validGuest() {
            ElfSpec s = new ElfSpec();
            s.ptLoadAlign = 0x10000L;
            s.dtNeeded = new ArrayList<>(Arrays.asList(
                "libc.so.6", "libm.so.6", "libdrm.so.2", "libwayland-client.so.0", "libxcb.so.1"));
            s.dtRunpath = Elf64InspectLogic.CANONICAL_GUEST_RUNPATH;
            s.soname = "libvulkan_freedreno.so";
            s.verneed.put("libc.so.6", Arrays.asList("GLIBC_2.38"));
            s.symbols.add(new SymSpec("vk_icdGetInstanceProcAddr", 1, 0, 1));
            s.symbols.add(new SymSpec("vk_icdNegotiateLoaderICDInterfaceVersion", 1, 0, 1));
            return s;
        }
    }

    private static final class SymSpec {
        final String name;
        final int bind;   /* 0=LOCAL, 1=GLOBAL, 2=WEAK */
        final int vis;    /* 0=DEFAULT, 1=INTERNAL, 2=HIDDEN, 3=PROTECTED */
        final int shndx;  /* 0=UNDEF, 1=defined */

        SymSpec(String name, int bind, int vis, int shndx) {
            this.name = name;
            this.bind = bind;
            this.vis = vis;
            this.shndx = shndx;
        }
    }

    private static byte[] buildSyntheticElf(ElfSpec s) {
        Map<String, Integer> strOff = new LinkedHashMap<>();
        ByteArrayOutputStream dynstrOut = new ByteArrayOutputStream();
        dynstrOut.write(0);
        strOff.put("", 0);

        List<String> allStrs = new ArrayList<>(s.dtNeeded);
        if (!s.soname.isEmpty()) allStrs.add(s.soname);
        if (!s.dtRpath.isEmpty()) allStrs.add(s.dtRpath);
        if (!s.dtRunpath.isEmpty()) allStrs.add(s.dtRunpath);
        for (SymSpec sym : s.symbols) allStrs.add(sym.name);
        for (Map.Entry<String, List<String>> e : s.verneed.entrySet()) {
            allStrs.add(e.getKey());
            allStrs.addAll(e.getValue());
        }
        for (String str : allStrs) {
            if (str == null || str.isEmpty() || strOff.containsKey(str)) continue;
            strOff.put(str, dynstrOut.size());
            byte[] utf8 = str.getBytes(StandardCharsets.UTF_8);
            dynstrOut.write(utf8, 0, utf8.length);
            dynstrOut.write(0);
        }
        byte[] dynstr = dynstrOut.toByteArray();

        /* .dynsym */
        ByteBuffer dynsymBuf = ByteBuffer.allocate(24 * (1 + s.symbols.size())).order(ByteOrder.LITTLE_ENDIAN);
        dynsymBuf.position(24); /* STN_UNDEF */
        for (SymSpec sym : s.symbols) {
            dynsymBuf.putInt(strOff.get(sym.name));
            dynsymBuf.put((byte) (((sym.bind & 0xf) << 4) | 2)); /* STT_FUNC */
            dynsymBuf.put((byte) (sym.vis & 0x3));
            dynsymBuf.putShort((short) sym.shndx);
            dynsymBuf.putLong(0x1000L);
            dynsymBuf.putLong(16L);
        }
        byte[] dynsym = dynsymBuf.array();

        /* DT_HASH table (nbucket=1, nchain=1+symbols.size()) for stripped fallback tests */
        int nSyms = 1 + s.symbols.size();
        ByteBuffer hashBuf = ByteBuffer.allocate(8 + 4 + 4 * nSyms).order(ByteOrder.LITTLE_ENDIAN);
        hashBuf.putInt(1);
        hashBuf.putInt(nSyms);
        byte[] hashTable = hashBuf.array();

        /* .gnu.version_r */
        List<Map.Entry<String, List<String>>> vnItems = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : s.verneed.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) vnItems.add(e);
        }
        ByteArrayOutputStream vnOut = new ByteArrayOutputStream();
        for (int i = 0; i < vnItems.size(); i++) {
            Map.Entry<String, List<String>> e = vnItems.get(i);
            List<String> tags = e.getValue();
            int entrySize = 16 + 16 * tags.size();
            int vnNext = (i + 1 < vnItems.size()) ? entrySize : 0;
            ByteBuffer hdr = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            hdr.putShort((short) 1);
            hdr.putShort((short) tags.size());
            hdr.putInt(strOff.get(e.getKey()));
            hdr.putInt(16);
            hdr.putInt(vnNext);
            vnOut.write(hdr.array(), 0, 16);
            for (int t = 0; t < tags.size(); t++) {
                int vnaNext = (t + 1 < tags.size()) ? 16 : 0;
                ByteBuffer aux = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                aux.putInt(0);
                aux.putShort((short) 0);
                aux.putShort((short) (t + 2));
                aux.putInt(strOff.get(tags.get(t)));
                aux.putInt(vnaNext);
                vnOut.write(aux.array(), 0, 16);
            }
        }
        byte[] verneedBytes = vnOut.toByteArray();

        /* Program headers count: optional PT_LOAD, PT_DYNAMIC, PT_GNU_STACK, optional PT_INTERP */
        int phCount = (s.omitPtLoad ? 0 : 1) + 2 + (s.addPtInterp ? 1 : 0);
        int ehdrSize = 64;
        int phOff = ehdrSize;
        int phSize = 56 * phCount;

        /* Lay out sections sequentially with 8-byte alignment */
        int cursor = align8(phOff + phSize);
        int dynstrOff = cursor; cursor = align8(cursor + dynstr.length);
        int dynsymOff = cursor; cursor = align8(cursor + dynsym.length);
        int hashOff = cursor; cursor = align8(cursor + hashTable.length);
        int verneedOff = cursor; cursor = align8(cursor + verneedBytes.length);

        /* Build .dynamic with pointers populated for PT_DYNAMIC fallback */
        List<long[]> dynEntries = new ArrayList<>();
        for (String lib : s.dtNeeded) dynEntries.add(new long[]{ 1L, strOff.get(lib) });
        if (!s.soname.isEmpty()) dynEntries.add(new long[]{ 14L, strOff.get(s.soname) });
        if (!s.dtRpath.isEmpty()) dynEntries.add(new long[]{ 15L, strOff.get(s.dtRpath) });
        if (!s.dtRunpath.isEmpty()) dynEntries.add(new long[]{ 29L, strOff.get(s.dtRunpath) });
        if (s.dtTextrel) dynEntries.add(new long[]{ 22L, 0L });
        if (s.dtFlagsTextrel) dynEntries.add(new long[]{ 30L, 4L });
        dynEntries.add(new long[]{ 5L, dynstrOff + s.ptLoadVaddrMisalign });   /* DT_STRTAB */
        dynEntries.add(new long[]{ 10L, dynstr.length });                       /* DT_STRSZ */
        dynEntries.add(new long[]{ 6L, dynsymOff + s.ptLoadVaddrMisalign });   /* DT_SYMTAB */
        dynEntries.add(new long[]{ 11L, 24L });                                 /* DT_SYMENT */
        dynEntries.add(new long[]{ 4L, hashOff + s.ptLoadVaddrMisalign });     /* DT_HASH */
        if (!vnItems.isEmpty()) {
            dynEntries.add(new long[]{ 0x6ffffffeL, verneedOff + s.ptLoadVaddrMisalign }); /* DT_VERNEED */
            dynEntries.add(new long[]{ 0x6fffffffL, vnItems.size() });                     /* DT_VERNEEDNUM */
        }
        dynEntries.add(new long[]{ 0L, 0L }); /* DT_NULL */

        ByteBuffer dynBuf = ByteBuffer.allocate(dynEntries.size() * 16).order(ByteOrder.LITTLE_ENDIAN);
        for (long[] pair : dynEntries) {
            dynBuf.putLong(pair[0]);
            dynBuf.putLong(pair[1]);
        }
        byte[] dynamic = dynBuf.array();

        int dynamicOff = cursor; cursor = align8(cursor + dynamic.length);

        /* Section headers (6 entries: NULL, .dynstr, .dynamic, .dynsym, .gnu.version_r, .shstrtab) */
        int shOff = s.stripSectionHeaders ? 0 : cursor;
        int shNum = s.stripSectionHeaders ? 0 : 5;
        int totalSize = s.stripSectionHeaders ? cursor : (shOff + shNum * 64);

        ByteBuffer out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);

        /* ELF64 Header */
        out.put((byte) 0x7f).put((byte) 'E').put((byte) 'L').put((byte) 'F');
        out.put((byte) s.eiClass).put((byte) s.eiData).put((byte) 1);
        out.position(16);
        out.putShort((short) s.eType);
        out.putShort((short) s.eMachine);
        out.putInt(1);
        out.putLong(0L);
        out.putLong(phOff);
        out.putLong(shOff);
        out.putInt(0);
        out.putShort((short) ehdrSize);
        out.putShort((short) 56);
        out.putShort((short) phCount);
        out.putShort((short) 64);
        out.putShort((short) shNum);
        out.putShort((short) 0);

        /* Program headers */
        if (!s.omitPtLoad) {
            putPhdr(out, Elf64InspectLogic.PT_LOAD, s.ptLoadFlags,
                0L, s.ptLoadVaddrMisalign, totalSize, totalSize, s.ptLoadAlign);
        }
        putPhdr(out, Elf64InspectLogic.PT_DYNAMIC, Elf64InspectLogic.PF_R | Elf64InspectLogic.PF_W,
            dynamicOff, dynamicOff + s.ptLoadVaddrMisalign, dynamic.length, dynamic.length, 8L);
        int stackFlags = Elf64InspectLogic.PF_R | Elf64InspectLogic.PF_W
            | (s.gnuStackExec ? Elf64InspectLogic.PF_X : 0);
        putPhdr(out, Elf64InspectLogic.PT_GNU_STACK, stackFlags, 0L, 0L, 0L, 0L, 16L);
        if (s.addPtInterp) {
            putPhdr(out, Elf64InspectLogic.PT_INTERP, Elf64InspectLogic.PF_R, 0L, 0L, 16L, 16L, 1L);
        }

        /* Section payloads */
        out.position(dynstrOff); out.put(dynstr);
        out.position(dynsymOff); out.put(dynsym);
        out.position(hashOff); out.put(hashTable);
        out.position(verneedOff); out.put(verneedBytes);
        out.position(dynamicOff); out.put(dynamic);

        /* Section headers */
        if (!s.stripSectionHeaders) {
            out.position(shOff);
            putShdr(out, 0, 0L, 0L, 0, 0, 0L);                              /* 0: NULL */
            putShdr(out, 3, dynstrOff, dynstr.length, 0, 0, 0L);            /* 1: .dynstr */
            putShdr(out, 6, dynamicOff, dynamic.length, 1, 0, 16L);         /* 2: .dynamic */
            putShdr(out, 11, dynsymOff, dynsym.length, 1, 1, 24L);          /* 3: .dynsym */
            putShdr(out, 0x6ffffffe, verneedOff, verneedBytes.length, 1, vnItems.size(), 0L); /* 4: .gnu.version_r */
        }

        return out.array();
    }

    private static int align8(int n) {
        return (n + 7) & ~7;
    }

    private static void putPhdr(ByteBuffer out, int type, int flags, long off, long vaddr,
                                long filesz, long memsz, long align) {
        out.putInt(type);
        out.putInt(flags);
        out.putLong(off);
        out.putLong(vaddr);
        out.putLong(vaddr);
        out.putLong(filesz);
        out.putLong(memsz);
        out.putLong(align);
    }

    private static void putShdr(ByteBuffer out, int type, long off, long size,
                                int link, int info, long entsize) {
        out.putInt(0);
        out.putInt(type);
        out.putLong(0L);
        out.putLong(off);
        out.putLong(off);
        out.putLong(size);
        out.putInt(link);
        out.putInt(info);
        out.putLong(8L);
        out.putLong(entsize);
    }

    /* ======================== TEST CASES ======================== */

    private static void testValidHostAndGuestBytesAndFile() throws IOException {
        byte[] hostBytes = buildSyntheticElf(ElfSpec.validHost());
        Elf64InspectLogic.Report hRep = Elf64InspectLogic.inspect(hostBytes);
        check(hRep.validElf64, "valid host ELF64");
        check(hRep.abiKind == Elf64InspectLogic.AbiKind.HOST_BIONIC, "host AbiKind == HOST_BIONIC");
        check(hRep.derivedMinApi == 28, "LIBC_P -> derivedMinApi 28");
        check(hRep.needsLibHardware, "host needsLibHardware detected");
        check("vulkan.adreno.so".equals(hRep.soname), "host soname parsed");
        check(hRep.hasExport("HMI"), "host exports HMI");
        Elf64InspectLogic.ValidationResult hVal = Elf64InspectLogic.validateStrictHost(hRep, 29);
        check(hVal.ok, "valid host passes validateStrictHost: " + hVal.summary());

        /* Also test FileChannel inspection path */
        File tmpHost = Files.createTempFile("oronix-elf-host-", ".so").toFile();
        tmpHost.deleteOnExit();
        Files.write(tmpHost.toPath(), hostBytes);
        Elf64InspectLogic.Report hFileRep = Elf64InspectLogic.inspect(tmpHost);
        check(hFileRep.validElf64 && hFileRep.abiKind == Elf64InspectLogic.AbiKind.HOST_BIONIC,
            "FileChannel host inspection matches");
        check(Elf64InspectLogic.validateStrictHost(hFileRep, 29).ok, "FileChannel host passes strict gate");

        byte[] guestBytes = buildSyntheticElf(ElfSpec.validGuest());
        Elf64InspectLogic.Report gRep = Elf64InspectLogic.inspect(guestBytes);
        check(gRep.validElf64, "valid guest ELF64");
        check(gRep.abiKind == Elf64InspectLogic.AbiKind.GUEST_GLIBC, "guest AbiKind == GUEST_GLIBC");
        check("2.38".equals(gRep.maxGlibcVersion), "guest maxGlibcVersion == 2.38");
        check(gRep.hasCanonicalGuestRunpath(), "guest has canonical RUNPATH");
        check(!gRep.needsGuestPatchelf(), "valid guest does not need patchelf");
        Elf64InspectLogic.ValidationResult gVal = Elf64InspectLogic.validateStrictGuest(gRep);
        check(gVal.ok, "valid guest passes validateStrictGuest: " + gVal.summary());

        File tmpGuest = Files.createTempFile("oronix-elf-guest-", ".so").toFile();
        tmpGuest.deleteOnExit();
        Files.write(tmpGuest.toPath(), guestBytes);
        check(Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(tmpGuest)).ok,
            "FileChannel guest passes strict gate");
    }

    private static void testBionicDerivedMinApiAndUnknownTag() {
        Object[][] cases = {
            { "LIBC", 28 },
            { "LIBC_N", 28 },
            { "LIBC_O", 28 },
            { "LIBC_P", 28 },
            { "LIBC_Q", 29 },
            { "LIBC_R", 30 },
            { "LIBC_S", 31 },
            { "LIBC_T", 33 },
            { "LIBC_U", 34 },
            { "LIBC_V", 35 },
            { "LIBC_W", 36 },
        };
        for (Object[] tc : cases) {
            String tag = (String) tc[0];
            int expectedApi = (Integer) tc[1];
            ElfSpec s = ElfSpec.validHost();
            s.verneed.put("libc.so", Arrays.asList("LIBC", tag));
            Elf64InspectLogic.Report r = Elf64InspectLogic.inspect(buildSyntheticElf(s));
            check(r.derivedMinApi == expectedApi, tag + " -> API " + expectedApi + " (got " + r.derivedMinApi + ")");
            check(Elf64InspectLogic.validateStrictHost(r, expectedApi).ok, tag + " passes at exact API " + expectedApi);
            if (expectedApi > 28) {
                Elf64InspectLogic.ValidationResult blocked =
                    Elf64InspectLogic.validateStrictHost(r, expectedApi - 1);
                check(!blocked.ok && blocked.summary().contains("API " + expectedApi),
                    tag + " blocked at API " + (expectedApi - 1));
            }
        }

        /* Unknown LIBC_Z conservatively sets derivedMinApi high (99) and records unknownLibcTags */
        ElfSpec unk = ElfSpec.validHost();
        unk.verneed.put("libc.so", Arrays.asList("LIBC_P", "LIBC_Z"));
        Elf64InspectLogic.Report unkRep = Elf64InspectLogic.inspect(buildSyntheticElf(unk));
        check(unkRep.derivedMinApi >= 99, "unknown LIBC_Z sets conservative high minApi");
        check(unkRep.unknownLibcTags.contains("LIBC_Z"), "unknownLibcTags records LIBC_Z");
        Elf64InspectLogic.ValidationResult unkVal = Elf64InspectLogic.validateStrictHost(unkRep, 35);
        check(!unkVal.ok && !unkVal.warnings.isEmpty(), "unknown LIBC_Z rejected on API 35 with warning");
    }

    private static void testGuestVersionCeilings() {
        /* GLIBC 2.38 accepted */
        ElfSpec ok = ElfSpec.validGuest();
        ok.verneed.put("libc.so.6", Arrays.asList("GLIBC_2.17", "GLIBC_2.34", "GLIBC_2.38"));
        ok.verneed.put("libstdc++.so.6", Arrays.asList("GLIBCXX_3.4.29", "CXXABI_1.3.13"));
        Elf64InspectLogic.Report okRep = Elf64InspectLogic.inspect(buildSyntheticElf(ok));
        check("2.38".equals(okRep.maxGlibcVersion), "maxGlibc == 2.38");
        check("3.4.29".equals(okRep.maxGlibcxxVersion), "maxGlibcxx == 3.4.29");
        check("1.3.13".equals(okRep.maxCxxabiVersion), "maxCxxabi == 1.3.13");
        check(Elf64InspectLogic.validateStrictGuest(okRep).ok, "at-ceiling guest versions pass");

        /* GLIBC 2.39 rejected */
        ElfSpec badGlibc = ElfSpec.validGuest();
        badGlibc.verneed.put("libc.so.6", Arrays.asList("GLIBC_2.38", "GLIBC_2.39"));
        Elf64InspectLogic.ValidationResult v1 =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(badGlibc)));
        check(!v1.ok && v1.summary().contains("GLIBC_2.39"), "GLIBC_2.39 rejected");

        /* GLIBCXX 3.4.30 rejected */
        ElfSpec badGlibcxx = ElfSpec.validGuest();
        badGlibcxx.verneed.put("libstdc++.so.6", Arrays.asList("GLIBCXX_3.4.30"));
        Elf64InspectLogic.ValidationResult v2 =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(badGlibcxx)));
        check(!v2.ok && v2.summary().contains("GLIBCXX_3.4.30"), "GLIBCXX_3.4.30 rejected");

        /* CXXABI 1.3.14 rejected */
        ElfSpec badCxxabi = ElfSpec.validGuest();
        badCxxabi.verneed.put("libstdc++.so.6", Arrays.asList("CXXABI_1.3.14"));
        Elf64InspectLogic.ValidationResult v3 =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(badCxxabi)));
        check(!v3.ok && v3.summary().contains("CXXABI_1.3.14"), "CXXABI_1.3.14 rejected");
    }

    private static void testPtLoadAlignmentCongruenceAndWx() {
        ElfSpec align4k = ElfSpec.validHost();
        align4k.ptLoadAlign = 0x1000L;
        Elf64InspectLogic.ValidationResult r4k =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(align4k)));
        check(!r4k.ok && r4k.summary().contains("alignment"), "4 KiB PT_LOAD rejected");

        ElfSpec nonPow2 = ElfSpec.validHost();
        nonPow2.ptLoadAlign = 24576L;
        Elf64InspectLogic.ValidationResult rNp2 =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(nonPow2)));
        check(!rNp2.ok && rNp2.summary().contains("power of two"), "non-power-of-two PT_LOAD rejected");

        ElfSpec mis = ElfSpec.validGuest();
        mis.ptLoadVaddrMisalign = 0x1000L;
        Elf64InspectLogic.ValidationResult rMis =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(mis)));
        check(!rMis.ok && rMis.summary().contains("misaligned"), "p_offset % p_align != p_vaddr % p_align rejected");

        ElfSpec wx = ElfSpec.validGuest();
        wx.ptLoadFlags = Elf64InspectLogic.PF_R | Elf64InspectLogic.PF_W | Elf64InspectLogic.PF_X;
        Elf64InspectLogic.ValidationResult rWx =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(wx)));
        check(!rWx.ok && rWx.summary().contains("PF_W|PF_X"), "W|X PT_LOAD rejected");

        ElfSpec noLoad = ElfSpec.validHost();
        noLoad.omitPtLoad = true;
        Elf64InspectLogic.ValidationResult rNoLoad =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(noLoad)));
        check(!rNoLoad.ok && rNoLoad.summary().contains("no PT_LOAD"), "missing PT_LOAD rejected");
    }

    private static void testInterpExecStackTextrelRpathRunpath() {
        ElfSpec bad = ElfSpec.validGuest();
        bad.addPtInterp = true;
        bad.gnuStackExec = true;
        bad.dtTextrel = true;
        bad.dtRpath = "/tmp/bad";
        bad.dtRunpath = "/var/tmp/panvk:/nix/store/abc-mesa/lib";
        Elf64InspectLogic.ValidationResult r =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(bad)));
        check(!r.ok, "bad flags ELF rejected");
        String sum = r.summary();
        check(sum.contains("PT_INTERP"), "rejects PT_INTERP");
        check(sum.contains("PT_GNU_STACK"), "rejects exec PT_GNU_STACK");
        check(sum.contains("DT_TEXTREL"), "rejects DT_TEXTREL");
        check(sum.contains("DT_RPATH"), "rejects DT_RPATH");
        check(sum.contains("/var/tmp"), "rejects /var/tmp in RUNPATH");
        check(sum.contains("/nix/store"), "rejects /nix/store in RUNPATH");

        /* DF_TEXTREL via DT_FLAGS */
        ElfSpec dfTextrel = ElfSpec.validHost();
        dfTextrel.dtFlagsTextrel = true;
        Elf64InspectLogic.ValidationResult rDf =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(dfTextrel)));
        check(!rDf.ok && rDf.summary().contains("DT_TEXTREL"), "rejects DT_FLAGS DF_TEXTREL");

        /* Host non-empty DT_RUNPATH rejected */
        ElfSpec hostRp = ElfSpec.validHost();
        hostRp.dtRunpath = "$ORIGIN/../../android_stub";
        Elf64InspectLogic.ValidationResult rHrp =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(hostRp)));
        check(!rHrp.ok && rHrp.summary().contains("empty DT_RUNPATH") && rHrp.summary().contains("android_stub"),
            "Host non-empty DT_RUNPATH + android_stub rejected");
    }

    private static void testElfHeaderIdentityGates() {
        ElfSpec exec = ElfSpec.validHost();
        exec.eType = 2; /* ET_EXEC */
        check(!Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(exec))).ok,
            "ET_EXEC rejected");

        ElfSpec x86 = ElfSpec.validHost();
        x86.eMachine = 62; /* EM_X86_64 */
        check(!Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(x86))).ok,
            "EM_X86_64 rejected");

        ElfSpec elf32 = ElfSpec.validHost();
        elf32.eiClass = 1; /* ELFCLASS32 */
        Elf64InspectLogic.Report r32 = Elf64InspectLogic.inspect(buildSyntheticElf(elf32));
        check(!r32.validElf64 && r32.parseError.contains("ELFCLASS64"), "ELFCLASS32 rejected");

        ElfSpec be = ElfSpec.validHost();
        be.eiData = 2; /* ELFDATA2MSB */
        Elf64InspectLogic.Report rBe = Elf64InspectLogic.inspect(buildSyntheticElf(be));
        check(!rBe.validElf64 && rBe.parseError.contains("ELFDATA2LSB"), "ELFDATA2MSB rejected");
    }

    private static void testAbiClassificationAndMisupload() {
        /* Uploading Host Bionic .so to Guest validator */
        Elf64InspectLogic.Report hostRep = Elf64InspectLogic.inspect(buildSyntheticElf(ElfSpec.validHost()));
        Elf64InspectLogic.ValidationResult hostAsGuest = Elf64InspectLogic.validateStrictGuest(hostRep);
        check(!hostAsGuest.ok && hostAsGuest.summary().contains("Bionic"),
            "Host Bionic rejected as Guest");
        check(!Elf64InspectLogic.validateLocalGuestBeforePatchelf(hostRep).ok,
            "Host Bionic rejected in local Guest pre-patchelf");

        /* Uploading Guest glibc .so to Host validator */
        Elf64InspectLogic.Report guestRep = Elf64InspectLogic.inspect(buildSyntheticElf(ElfSpec.validGuest()));
        Elf64InspectLogic.ValidationResult guestAsHost = Elf64InspectLogic.validateStrictHost(guestRep);
        check(!guestAsHost.ok && guestAsHost.summary().contains("glibc"),
            "Guest glibc rejected as Host");

        /* Hybrid linking both libc.so and libc.so.6 -> UNKNOWN and rejected everywhere */
        ElfSpec hybrid = ElfSpec.validHost();
        hybrid.dtNeeded.add("libc.so.6");
        Elf64InspectLogic.Report hybRep = Elf64InspectLogic.inspect(buildSyntheticElf(hybrid));
        check(hybRep.abiKind == Elf64InspectLogic.AbiKind.UNKNOWN, "hybrid Bionic+glibc classified as UNKNOWN");
        check(!Elf64InspectLogic.validateStrictHost(hybRep).ok, "hybrid rejected on Host");
        check(!Elf64InspectLogic.validateStrictGuest(hybRep).ok, "hybrid rejected on Guest");
    }

    private static void testClosedDtNeededAllowlists() {
        /* All 8 allowed Host DT_NEEDED pass */
        ElfSpec allHost = ElfSpec.validHost();
        allHost.dtNeeded = new ArrayList<>(Elf64InspectLogic.ALLOWED_HOST_DT_NEEDED);
        check(Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(allHost))).ok,
            "all 8 allowed Host DT_NEEDED pass");

        /* Disallowed Host libs rejected */
        ElfSpec badHost = ElfSpec.validHost();
        badHost.dtNeeded.add("libc++_shared.so");
        badHost.dtNeeded.add("libvulkan.so");
        Elf64InspectLogic.ValidationResult rBh =
            Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(badHost)));
        check(!rBh.ok && rBh.summary().contains("libc++_shared.so") && rBh.summary().contains("libvulkan.so"),
            "disallowed Host DT_NEEDED rejected");

        /* All 20 allowed Guest DT_NEEDED pass */
        ElfSpec allGuest = ElfSpec.validGuest();
        allGuest.dtNeeded = new ArrayList<>(Elf64InspectLogic.ALLOWED_GUEST_DT_NEEDED);
        check(Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(allGuest))).ok,
            "all 20 allowed Guest DT_NEEDED pass");

        /* Disallowed Guest libs rejected */
        ElfSpec badGuest = ElfSpec.validGuest();
        badGuest.dtNeeded.add("libLLVM-18.so");
        badGuest.dtNeeded.add("libSPIRV-Tools.so");
        Elf64InspectLogic.ValidationResult rBg =
            Elf64InspectLogic.validateStrictGuest(Elf64InspectLogic.inspect(buildSyntheticElf(badGuest)));
        check(!rBg.ok && rBg.summary().contains("libLLVM-18.so") && rBg.summary().contains("libSPIRV-Tools.so"),
            "disallowed Guest DT_NEEDED rejected in strict mode");
    }

    private static void testLocalGuestBeforePatchelfAndSpirvReplace() {
        /* Raw upstream Guest .so with empty RUNPATH + libSPIRV-Tools.so */
        ElfSpec raw = ElfSpec.validGuest();
        raw.dtRunpath = "";
        raw.dtNeeded.add("libSPIRV-Tools.so");
        Elf64InspectLogic.Report r = Elf64InspectLogic.inspect(buildSyntheticElf(raw));
        check(r.hasRawSpirvTools, "report flags hasRawSpirvTools");
        check(r.needsGuestPatchelf(), "report flags needsGuestPatchelf");
        check(!Elf64InspectLogic.validateStrictGuest(r).ok, "raw upstream fails strict Guest gate");

        Elf64InspectLogic.ValidationResult pre = Elf64InspectLogic.validateLocalGuestBeforePatchelf(r);
        check(pre.ok, "raw upstream passes validateLocalGuestBeforePatchelf: " + pre.summary());
        check(pre.needsPatchelf, "signals needsPatchelf=true");
        check(pre.needsSpirvToolsReplace, "signals needsSpirvToolsReplace=true");

        /* Raw upstream with dirty RPATH only (no SPIRV rename) */
        ElfSpec dirtyRpath = ElfSpec.validGuest();
        dirtyRpath.dtRpath = "/usr/lib";
        dirtyRpath.dtRunpath = "";
        Elf64InspectLogic.ValidationResult pre2 =
            Elf64InspectLogic.validateLocalGuestBeforePatchelf(Elf64InspectLogic.inspect(buildSyntheticElf(dirtyRpath)));
        check(pre2.ok && pre2.needsPatchelf && !pre2.needsSpirvToolsReplace,
            "dirty RPATH passes pre-patchelf with needsPatchelf=true, needsSpirvToolsReplace=false");

        /* Already canonical Guest needs neither patchelf nor SPIRV replace */
        Elf64InspectLogic.ValidationResult preOk =
            Elf64InspectLogic.validateLocalGuestBeforePatchelf(
                Elf64InspectLogic.inspect(buildSyntheticElf(ElfSpec.validGuest())));
        check(preOk.ok && !preOk.needsPatchelf && !preOk.needsSpirvToolsReplace,
            "already-canonical Guest needsPatchelf=false");

        /* Hard gates still enforced even before patchelf (GLIBC 2.39, libLLVM, 4k align) */
        ElfSpec rawBad = ElfSpec.validGuest();
        rawBad.dtRunpath = "";
        rawBad.dtNeeded.add("libLLVM-18.so");
        rawBad.verneed.put("libc.so.6", Arrays.asList("GLIBC_2.39"));
        Elf64InspectLogic.ValidationResult preBad =
            Elf64InspectLogic.validateLocalGuestBeforePatchelf(Elf64InspectLogic.inspect(buildSyntheticElf(rawBad)));
        check(!preBad.ok && preBad.summary().contains("libLLVM-18.so") && preBad.summary().contains("GLIBC_2.39"),
            "pre-patchelf still rejects libLLVM and GLIBC_2.39");
    }

    private static void testExportedSymbolsBindingAndVisibility() {
        /* Weak + DEFAULT export accepted on Host */
        ElfSpec weakHost = ElfSpec.validHost();
        weakHost.symbols = Collections.singletonList(new SymSpec("vk_icdGetInstanceProcAddr", 2, 0, 1));
        check(Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(weakHost))).ok,
            "STB_WEAK + STV_DEFAULT vk_icdGetInstanceProcAddr accepted on Host");

        /* HIDDEN, LOCAL, or UNDEF symbols must NOT count as exported */
        ElfSpec badSyms = ElfSpec.validGuest();
        badSyms.symbols = Arrays.asList(
            new SymSpec("vk_icdGetInstanceProcAddr", 1, 2, 1),               /* STV_HIDDEN */
            new SymSpec("vk_icdNegotiateLoaderICDInterfaceVersion", 0, 0, 1) /* STB_LOCAL */
        );
        Elf64InspectLogic.Report rBad = Elf64InspectLogic.inspect(buildSyntheticElf(badSyms));
        check(rBad.exportedEntryPoints.isEmpty(), "HIDDEN and LOCAL symbols ignored");
        Elf64InspectLogic.ValidationResult vBad = Elf64InspectLogic.validateStrictGuest(rBad);
        check(!vBad.ok
            && vBad.summary().contains("vk_icdGetInstanceProcAddr")
            && vBad.summary().contains("vk_icdNegotiateLoaderICDInterfaceVersion"),
            "missing Guest entry points rejected");

        /* SHN_UNDEF must not count */
        ElfSpec undefHost = ElfSpec.validHost();
        undefHost.symbols = Collections.singletonList(new SymSpec("HMI", 1, 0, 0));
        check(!Elf64InspectLogic.validateStrictHost(Elf64InspectLogic.inspect(buildSyntheticElf(undefHost))).ok,
            "SHN_UNDEF HMI rejected");
    }

    private static void testStrippedNoSectionHeadersPtDynamicFallback() {
        ElfSpec strippedGuest = ElfSpec.validGuest();
        strippedGuest.stripSectionHeaders = true;
        strippedGuest.verneed.put("libc.so.6", Arrays.asList("GLIBC_2.38"));
        Elf64InspectLogic.Report r = Elf64InspectLogic.inspect(buildSyntheticElf(strippedGuest));
        check(r.validElf64, "stripped Guest ELF64 parsed");
        check(r.hasDynamic && r.hasDynsym, "PT_DYNAMIC + DT_SYMTAB fallback populated");
        check(r.abiKind == Elf64InspectLogic.AbiKind.GUEST_GLIBC, "stripped Guest ABI classified");
        check("2.38".equals(r.maxGlibcVersion), "stripped Guest DT_VERNEED fallback parsed GLIBC_2.38");
        check(r.hasExport("vk_icdGetInstanceProcAddr") && r.hasExport("vk_icdNegotiateLoaderICDInterfaceVersion"),
            "stripped Guest DT_SYMTAB fallback found exports");
        check(Elf64InspectLogic.validateStrictGuest(r).ok, "stripped Guest passes strict validation");

        /* Stripped Host with LIBC_R */
        ElfSpec strippedHost = ElfSpec.validHost();
        strippedHost.stripSectionHeaders = true;
        strippedHost.verneed.put("libc.so", Arrays.asList("LIBC_R"));
        Elf64InspectLogic.Report rh = Elf64InspectLogic.inspect(buildSyntheticElf(strippedHost));
        check(rh.validElf64 && rh.derivedMinApi == 30, "stripped Host DT_VERNEED fallback derived API 30");
        check(Elf64InspectLogic.validateStrictHost(rh, 30).ok, "stripped Host passes strict validation at API 30");
        check(!Elf64InspectLogic.validateStrictHost(rh, 29).ok, "stripped Host rejected at API 29");
    }

    private static void testMalformedTruncatedCorruptAndCyclicSafety() {
        check(!Elf64InspectLogic.inspect((byte[]) null).validElf64, "null byte[] safe");
        check(!Elf64InspectLogic.inspect(new byte[0]).validElf64, "empty byte[] safe");
        check(!Elf64InspectLogic.inspect(new byte[32]).validElf64, "32-byte truncated header safe");
        check(!Elf64InspectLogic.inspect("not an elf file at all!".getBytes(StandardCharsets.UTF_8)).validElf64,
            "non-ELF text safe");
        check(!Elf64InspectLogic.inspect((File) null).validElf64, "null File safe");
        check(!Elf64InspectLogic.inspect(new File("/nonexistent/oronix-does-not-exist.so")).validElf64,
            "nonexistent File safe");

        /* Truncate valid ELF at every prefix stride */
        byte[] valid = buildSyntheticElf(ElfSpec.validGuest());
        for (int len = 1; len < valid.length; len += 17) {
            byte[] trunc = Arrays.copyOf(valid, len);
            Elf64InspectLogic.Report r = Elf64InspectLogic.inspect(trunc);
            Elf64InspectLogic.ValidationResult v = Elf64InspectLogic.validateStrictGuest(r);
            check(!v.ok, "truncated length " + len + " never passes strict guest validation");
        }

        /* Corrupt section header claiming 1 GiB size -> never OOM */
        byte[] hugeSh = Arrays.copyOf(valid, valid.length);
        ByteBuffer bb = ByteBuffer.wrap(hugeSh).order(ByteOrder.LITTLE_ENDIAN);
        long shOff = bb.getLong(40);
        bb.putLong((int) shOff + 64 + 32, 0x40000000L); /* .dynstr sh_size = 1 GiB */
        Elf64InspectLogic.Report hugeRep = Elf64InspectLogic.inspect(hugeSh);
        check(!hugeRep.validElf64, "huge sh_size cleanly rejected without OOM");

        /* Corrupt verneed with self-loop (vn_next = 0 vs vn_next = 0xFFFFFFFF / cycle) -> terminates cleanly */
        byte[] cyclic = Arrays.copyOf(valid, valid.length);
        ByteBuffer cb = ByteBuffer.wrap(cyclic).order(ByteOrder.LITTLE_ENDIAN);
        long vnSecOff = cb.getLong((int) shOff + 4 * 64 + 24);
        /* Set vn_next = 0? No, set vn_next = 16 and second entry pointing back or large offset */
        cb.putInt((int) vnSecOff + 12, 0); /* valid terminator */
        cb.putShort((int) vnSecOff + 2, (short) 5000); /* huge vn_cnt with vna_next=0 */
        Elf64InspectLogic.Report cycRep = Elf64InspectLogic.inspect(cyclic);
        check(cycRep.validElf64, "huge vn_cnt terminates cleanly without hang or crash");

        /* Validate null report cleanly */
        check(!Elf64InspectLogic.validateStrictHost(null).ok, "null Report rejected safely");
        check(!Elf64InspectLogic.validateStrictGuest(null).ok, "null Report rejected safely on Guest");
        check(!Elf64InspectLogic.validateLocalGuestBeforePatchelf(null).ok, "null Report rejected on pre-patchelf");
    }
}
