package today.honkai.oronix.ui;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import today.honkai.oronix.I18n;

public final class SettingsSearchLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void assertTopTarget(String localeTag, List<SettingsSearchLogic.Entry> catalog,
                                        String query, String expectedTarget) {
        List<SettingsSearchLogic.Entry> res = SettingsSearchLogic.search(query, catalog);
        check(!res.isEmpty(), "[" + localeTag + "] query '" + query + "' returned no results");
        String actual = res.get(0).targetId;
        check(expectedTarget.equals(actual),
            "[" + localeTag + "] query '" + query + "' top target expected '" + expectedTarget
                + "' but got '" + actual + "' (title='" + res.get(0).title + "')");
    }

    public static void main(String[] args) {
        /* 1. normalizeQuery */
        check("".equals(SettingsSearchLogic.normalizeQuery(null)), "normalize null");
        check("".equals(SettingsSearchLogic.normalizeQuery("")), "normalize empty");
        check("".equals(SettingsSearchLogic.normalizeQuery("  \t\n\u3000 ")), "normalize whitespace-only");
        check("zink opengl".equals(SettingsSearchLogic.normalizeQuery("  Zink   OpenGL\t")), "normalize collapse & lower");
        check("实体 键盘".equals(SettingsSearchLogic.normalizeQuery(" 实体\u3000\u3000键盘 ")), "normalize full-width space");

        /* 2. Entry null safety */
        SettingsSearchLogic.Entry nullSafe = new SettingsSearchLogic.Entry(null, null, null, null, null);
        check("".equals(nullSafe.targetId) && "".equals(nullSafe.groupTitle)
            && "".equals(nullSafe.title) && "".equals(nullSafe.subtitle) && "".equals(nullSafe.keywords),
            "Entry normalizes nulls to empty string");

        /* 3. formatBreadcrumb */
        check("Group \u203a Sub".equals(SettingsSearchLogic.formatBreadcrumb("Group", "Sub")), "breadcrumb both");
        check("Group".equals(SettingsSearchLogic.formatBreadcrumb("Group", "")), "breadcrumb group only");
        check("Group".equals(SettingsSearchLogic.formatBreadcrumb("Group", null)), "breadcrumb subtitle null");
        check("Sub".equals(SettingsSearchLogic.formatBreadcrumb("", "Sub")), "breadcrumb subtitle only");
        check("Sub".equals(SettingsSearchLogic.formatBreadcrumb(null, "Sub")), "breadcrumb group null");
        check("".equals(SettingsSearchLogic.formatBreadcrumb("", "")), "breadcrumb both empty");
        check("".equals(SettingsSearchLogic.formatBreadcrumb(null, "   ")), "breadcrumb null & blank");

        /* 4. Empty / blank query & null/empty catalog */
        List<SettingsSearchLogic.Entry> synthetic = Arrays.asList(
            new SettingsSearchLogic.Entry("kw", "Other", "Alpha", "desc", "zink vulkan"),
            new SettingsSearchLogic.Entry("sub", "Other", "Beta", "Contains zink support", "misc"),
            new SettingsSearchLogic.Entry("contains", "Other", "Enable Zink Mode", "desc", "misc"),
            new SettingsSearchLogic.Entry("prefix", "Other", "Zink Driver", "desc", "misc"),
            new SettingsSearchLogic.Entry("exact", "Other", "Zink", "desc", "misc"),
            new SettingsSearchLogic.Entry("tie1", "GroupA", "Foo", "bar", "same"),
            new SettingsSearchLogic.Entry("tie2", "GroupA", "Baz", "bar", "same")
        );
        check(SettingsSearchLogic.search("", synthetic).isEmpty(), "empty query returns empty list");
        check(SettingsSearchLogic.search("   ", synthetic).isEmpty(), "blank query returns empty list");
        check(SettingsSearchLogic.search(null, synthetic).isEmpty(), "null query returns empty list");
        check(SettingsSearchLogic.search("zink", null).isEmpty(), "null catalog returns empty list");
        check(SettingsSearchLogic.search("zink", Collections.emptyList()).isEmpty(), "empty catalog returns empty list");

        /* 5. Ranking priority (exact > prefix > substring > subtitle > keyword) */
        List<SettingsSearchLogic.Entry> ranked = SettingsSearchLogic.search("zink", synthetic);
        check(ranked.size() == 5, "all 5 zink entries matched, got " + ranked.size());
        check("exact".equals(ranked.get(0).targetId), "rank #1 exact title");
        check("prefix".equals(ranked.get(1).targetId), "rank #2 prefix title");
        check("contains".equals(ranked.get(2).targetId), "rank #3 contains title");
        check("sub".equals(ranked.get(3).targetId), "rank #4 subtitle match");
        check("kw".equals(ranked.get(4).targetId), "rank #5 keyword match");

        /* 6. Stable tie-breaking preserves original catalog order */
        List<SettingsSearchLogic.Entry> tied = SettingsSearchLogic.search("same", synthetic);
        check(tied.size() == 2 && "tie1".equals(tied.get(0).targetId) && "tie2".equals(tied.get(1).targetId),
            "ties preserve catalog order");

        /* 7. Multi-token AND matching across different fields */
        List<SettingsSearchLogic.Entry> multi = SettingsSearchLogic.search("groupa bar", synthetic);
        check(multi.size() == 2 && "tie1".equals(multi.get(0).targetId), "multi-token matches across group + subtitle");
        List<SettingsSearchLogic.Entry> multiNarrow = SettingsSearchLogic.search("alpha vulkan", synthetic);
        check(multiNarrow.size() == 1 && "kw".equals(multiNarrow.get(0).targetId), "multi-token AND narrows to single entry");
        check(SettingsSearchLogic.search("zink nonexistent", synthetic).isEmpty(), "unmatched token rejects entry");

        /* 8. Default catalog coverage (all 34 active targets + legacy constants + api31Plus/api33Plus gating) */
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets exist");
        I18n.initFromDirectory(i18nDir, "zh-CN", Locale.SIMPLIFIED_CHINESE);

        List<SettingsSearchLogic.Entry> zhCat33 = SettingsSearchLogic.buildDefaultCatalog(true, true);
        List<SettingsSearchLogic.Entry> zhCat30 = SettingsSearchLogic.buildDefaultCatalog(false, false);
        check(zhCat33.size() == zhCat30.size() + 1, "api33Plus adds Notifications sub-entry");

        /* Legacy constants remain defined and non-empty for backwards compatibility */
        check("guest_turnip".equals(SettingsSearchLogic.TARGET_GUEST_TURNIP)
            && "host_turnip".equals(SettingsSearchLogic.TARGET_HOST_TURNIP),
            "legacy host/guest turnip target constants preserved");

        Set<String> all34Targets = new HashSet<>(Arrays.asList(
            SettingsSearchLogic.TARGET_THEME,
            SettingsSearchLogic.TARGET_APP_LANG,
            SettingsSearchLogic.TARGET_STATUS_BAR,
            SettingsSearchLogic.TARGET_CUTOUT,
            SettingsSearchLogic.TARGET_EXT_DISPLAY,
            SettingsSearchLogic.TARGET_AQUICAST,
            SettingsSearchLogic.TARGET_INPUT_CONTROLS,
            SettingsSearchLogic.TARGET_KEYBINDINGS,
            SettingsSearchLogic.TARGET_IME_MODE,
            SettingsSearchLogic.TARGET_BACK_MODE,
            SettingsSearchLogic.TARGET_GAMEPAD,
            SettingsSearchLogic.TARGET_GPU_DRIVERS,
            SettingsSearchLogic.TARGET_COMPONENTS,
            SettingsSearchLogic.TARGET_USB,
            SettingsSearchLogic.TARGET_HUD,
            SettingsSearchLogic.TARGET_COMPAT,
            SettingsSearchLogic.TARGET_VK_ICD,
            SettingsSearchLogic.TARGET_UPDATES,
            SettingsSearchLogic.TARGET_NETWORK,
            SettingsSearchLogic.TARGET_MIRRORS,
            SettingsSearchLogic.TARGET_SOURCES,
            SettingsSearchLogic.TARGET_TEMPLATES,
            SettingsSearchLogic.TARGET_BINDS,
            SettingsSearchLogic.TARGET_LANG,
            SettingsSearchLogic.TARGET_FILE_DIALOG,
            SettingsSearchLogic.TARGET_STORAGE,
            SettingsSearchLogic.TARGET_BACKUP,
            SettingsSearchLogic.TARGET_TASKS,
            SettingsSearchLogic.TARGET_AUDIO,
            SettingsSearchLogic.TARGET_PERMISSIONS,
            SettingsSearchLogic.TARGET_RELIABILITY,
            SettingsSearchLogic.TARGET_LOGS,
            SettingsSearchLogic.TARGET_RESTART_WL,
            SettingsSearchLogic.TARGET_ABOUT
        ));
        check(all34Targets.size() == 34, "34 distinct active target constants");

        Set<String> presentTargets = new HashSet<>();
        for (SettingsSearchLogic.Entry e : zhCat33) {
            check(!e.targetId.isEmpty() && !e.title.isEmpty() && !e.groupTitle.isEmpty(),
                "catalog entry has non-empty target/title/group: " + e.targetId);
            presentTargets.add(e.targetId);
        }
        check(presentTargets.equals(all34Targets), "catalog covers all 34 active targets exactly");

        /* 9. Bilingual search verification across BOTH zh-CN and en locales */
        String[][] expectedQueries = {
            { "实体键盘", SettingsSearchLogic.TARGET_KEYBINDINGS },
            { "候选条", SettingsSearchLogic.TARGET_IME_MODE },
            { "自动弹出", SettingsSearchLogic.TARGET_IME_MODE },
            { "auto show", SettingsSearchLogic.TARGET_IME_MODE },
            { "candidate bar", SettingsSearchLogic.TARGET_IME_MODE },
            { "锁存", SettingsSearchLogic.TARGET_IME_MODE },
            { "keyboard", SettingsSearchLogic.TARGET_KEYBINDINGS },
            { "shortcuts", SettingsSearchLogic.TARGET_KEYBINDINGS },
            { "热键", SettingsSearchLogic.TARGET_KEYBINDINGS },
            { "keybridge", SettingsSearchLogic.TARGET_KEYBINDINGS },
            { "软键盘", SettingsSearchLogic.TARGET_IME_MODE },
            { "soft keyboard", SettingsSearchLogic.TARGET_IME_MODE },
            { "光标框", SettingsSearchLogic.TARGET_HUD },
            { "调试浮窗", SettingsSearchLogic.TARGET_HUD },
            { "zink", SettingsSearchLogic.TARGET_COMPAT },
            { "vgbm", SettingsSearchLogic.TARGET_COMPAT },
            { "glycin", SettingsSearchLogic.TARGET_COMPAT },
            { "沙盒", SettingsSearchLogic.TARGET_COMPAT },
            { "sandbox", SettingsSearchLogic.TARGET_COMPAT },
            { "剪贴板", SettingsSearchLogic.TARGET_COMPAT },
            { "clipboard", SettingsSearchLogic.TARGET_COMPAT },
            { "turnip", SettingsSearchLogic.TARGET_GPU_DRIVERS },
            { "panvk", SettingsSearchLogic.TARGET_GPU_DRIVERS },
            { "宿主驱动", SettingsSearchLogic.TARGET_GPU_DRIVERS },
            { "客体驱动", SettingsSearchLogic.TARGET_GPU_DRIVERS },
            { "gpu drivers", SettingsSearchLogic.TARGET_GPU_DRIVERS },
            { "aquicast web", SettingsSearchLogic.TARGET_COMPONENTS },
            { "应用兼容规则", SettingsSearchLogic.TARGET_COMPONENTS },
            { "兼容规则", SettingsSearchLogic.TARGET_COMPONENTS },
            { "基础环境", SettingsSearchLogic.TARGET_COMPONENTS },
            { "extensions", SettingsSearchLogic.TARGET_COMPONENTS },
            { "扩展", SettingsSearchLogic.TARGET_COMPONENTS },
            { "更新设置", SettingsSearchLogic.TARGET_UPDATES },
            { "自动检查更新", SettingsSearchLogic.TARGET_UPDATES },
            { "update settings", SettingsSearchLogic.TARGET_UPDATES },
            { "fps", SettingsSearchLogic.TARGET_HUD },
            { "hud", SettingsSearchLogic.TARGET_HUD },
            { "触控板", SettingsSearchLogic.TARGET_INPUT_CONTROLS },
            { "trackpad", SettingsSearchLogic.TARGET_INPUT_CONTROLS },
            { "修饰条", SettingsSearchLogic.TARGET_INPUT_CONTROLS },
            { "三指", SettingsSearchLogic.TARGET_INPUT_CONTROLS },
            { "快捷方式", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "shortcut", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "权限", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "电池", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "battery", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "通知", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "全部文件", SettingsSearchLogic.TARGET_PERMISSIONS },
            { "子进程", SettingsSearchLogic.TARGET_RELIABILITY },
            { "phantom", SettingsSearchLogic.TARGET_RELIABILITY },
            { "token", SettingsSearchLogic.TARGET_NETWORK },
            { "proxy", SettingsSearchLogic.TARGET_NETWORK },
            { "代理", SettingsSearchLogic.TARGET_NETWORK },
            { "网络与代理", SettingsSearchLogic.TARGET_NETWORK },
            { "mirror", SettingsSearchLogic.TARGET_MIRRORS },
            { "镜像", SettingsSearchLogic.TARGET_MIRRORS },
            { "镜像源", SettingsSearchLogic.TARGET_MIRRORS },
            { "cachix", SettingsSearchLogic.TARGET_MIRRORS },
            { "sources", SettingsSearchLogic.TARGET_SOURCES },
            { "软件源", SettingsSearchLogic.TARGET_SOURCES },
            { "模板源", SettingsSearchLogic.TARGET_SOURCES },
            { "binds", SettingsSearchLogic.TARGET_BINDS },
            { "文件对话框", SettingsSearchLogic.TARGET_FILE_DIALOG },
            { "storage", SettingsSearchLogic.TARGET_STORAGE },
            { "存储", SettingsSearchLogic.TARGET_STORAGE },
            { "gc", SettingsSearchLogic.TARGET_STORAGE },
            { "垃圾回收", SettingsSearchLogic.TARGET_STORAGE },
            { "引导", SettingsSearchLogic.TARGET_STORAGE },
            { "麦克风", SettingsSearchLogic.TARGET_AUDIO },
            { "mic", SettingsSearchLogic.TARGET_AUDIO },
            { "音频焦点", SettingsSearchLogic.TARGET_AUDIO },
            { "aquicast", SettingsSearchLogic.TARGET_AQUICAST },
            { "串流", SettingsSearchLogic.TARGET_AQUICAST },
            { "外接", SettingsSearchLogic.TARGET_EXT_DISPLAY },
            { "hdmi", SettingsSearchLogic.TARGET_EXT_DISPLAY },
            { "数位板", SettingsSearchLogic.TARGET_EXT_DISPLAY },
            { "stylus", SettingsSearchLogic.TARGET_EXT_DISPLAY },
            { "icd", SettingsSearchLogic.TARGET_VK_ICD },
            { "备份", SettingsSearchLogic.TARGET_BACKUP },
            { "backup", SettingsSearchLogic.TARGET_BACKUP },
            { "主题", SettingsSearchLogic.TARGET_THEME },
            { "内核", SettingsSearchLogic.TARGET_ABOUT },
            { "宿主内核", SettingsSearchLogic.TARGET_ABOUT },
            { "pid", SettingsSearchLogic.TARGET_ABOUT },
            { "开源仓库", SettingsSearchLogic.TARGET_ABOUT },
            { "手柄", SettingsSearchLogic.TARGET_GAMEPAD },
            { "gamepad", SettingsSearchLogic.TARGET_GAMEPAD },
            { "usb", SettingsSearchLogic.TARGET_USB },
            { "usbbridge", SettingsSearchLogic.TARGET_USB },
            { "fastboot", SettingsSearchLogic.TARGET_USB },
            { "dfu-util", SettingsSearchLogic.TARGET_USB },
            { "openocd", SettingsSearchLogic.TARGET_USB },
            { "libusb", SettingsSearchLogic.TARGET_USB },
            { "烧录", SettingsSearchLogic.TARGET_USB },
            { "串口", SettingsSearchLogic.TARGET_USB },
            { "otg", SettingsSearchLogic.TARGET_USB },
            { "/mnt/usb", SettingsSearchLogic.TARGET_USB },
            { "U盘", SettingsSearchLogic.TARGET_USB },
            { "移动硬盘", SettingsSearchLogic.TARGET_USB },
            { "USB 存储", SettingsSearchLogic.TARGET_USB },
            { "Dolphin", SettingsSearchLogic.TARGET_USB },
            { "removable storage", SettingsSearchLogic.TARGET_USB },
            { "DualSense", SettingsSearchLogic.TARGET_USB },
            { "Switch Pro", SettingsSearchLogic.TARGET_USB },
            { "SDL HID", SettingsSearchLogic.TARGET_USB },
            { "hidapi", SettingsSearchLogic.TARGET_USB },
            { "libusb HID", SettingsSearchLogic.TARGET_USB }
        };

        for (String tag : new String[]{ "zh-CN", "en" }) {
            I18n.setLanguage(tag, "zh-CN".equals(tag) ? Locale.SIMPLIFIED_CHINESE : Locale.US);
            List<SettingsSearchLogic.Entry> cat = SettingsSearchLogic.buildDefaultCatalog(true, true);
            for (SettingsSearchLogic.Entry e : cat) {
                check(!e.targetId.isEmpty() && !e.title.isEmpty() && !e.groupTitle.isEmpty(),
                    "[" + tag + "] catalog entry has non-empty fields: " + e.targetId);
            }
            for (String[] pair : expectedQueries) {
                assertTopTarget(tag, cat, pair[0], pair[1]);
            }
            /* Multi-token bilingual queries */
            assertTopTarget(tag, cat, "外接 键盘", SettingsSearchLogic.TARGET_EXT_DISPLAY);
            assertTopTarget(tag, cat, "github token", SettingsSearchLogic.TARGET_NETWORK);
            assertTopTarget(tag, cat, "vulkan icd", SettingsSearchLogic.TARGET_VK_ICD);
            assertTopTarget(tag, cat, "guest base", SettingsSearchLogic.TARGET_COMPONENTS);
            assertTopTarget(tag, cat, "auto update", SettingsSearchLogic.TARGET_UPDATES);
            if ("zh-CN".equals(tag)) {
                List<SettingsSearchLogic.Entry> extHits = SettingsSearchLogic.search("外接", cat);
                check(!extHits.isEmpty() && "外接显示器".equals(extHits.get(0).title),
                    "zh-CN '外接' ranks top-level External Display above child entries, got: "
                        + (extHits.isEmpty() ? "<empty>" : extHits.get(0).title));
            }

            /* Verify pre-API 31 catalog still finds reliability via phantom & 子进程 */
            List<SettingsSearchLogic.Entry> catOld = SettingsSearchLogic.buildDefaultCatalog(false, false);
            assertTopTarget(tag + "/api30", catOld, "phantom", SettingsSearchLogic.TARGET_RELIABILITY);
            assertTopTarget(tag + "/api30", catOld, "子进程", SettingsSearchLogic.TARGET_RELIABILITY);
        }

        System.out.println("SettingsSearchLogicTest: " + passed + " checks passed");
    }
}
