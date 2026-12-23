package today.honkai.oronix;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class I18nTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        File dir = new File("build/i18n-assets/i18n");
        check(dir.isDirectory(), "compiled i18n assets directory exists");

        /* 1. Language catalog & loading */
        I18n.initFromDirectory(dir, I18n.TAG_EN, Locale.US);
        check(I18n.availableLanguages().size() >= 2, "at least en + zh-CN available");
        check("en".equals(I18n.effectiveTag()), "effective en");
        check(!I18n.isChinese(), "en is not Chinese");
        check(I18n.findLanguage("zh-CN") != null, "zh-CN present in catalog");
        check("Oronix".equals(I18n.t(S.app_name)), "app_name loaded");

        /* 2. Switching languages bumps version and switches translations */
        int v1 = I18n.version();
        boolean changed = I18n.setLanguage("zh-CN", Locale.US);
        check(changed && I18n.version() == v1 + 1, "switching to zh-CN bumps version");
        check("zh-CN".equals(I18n.effectiveTag()) && I18n.isChinese(), "effective zh-CN");
        check("主页".equals(I18n.t(S.main_tab_home)), "zh-CN home tab");

        boolean same = I18n.setLanguage("zh-CN", Locale.US);
        check(!same && I18n.version() == v1 + 1, "no-op switch keeps version");

        I18n.setLanguage("en", Locale.SIMPLIFIED_CHINESE);
        check("Home".equals(I18n.t(S.main_tab_home)), "explicit en overrides system zh-CN");

        /* 3. Follow system resolution */
        I18n.setLanguage(I18n.TAG_SYSTEM, Locale.SIMPLIFIED_CHINESE);
        check("zh-CN".equals(I18n.effectiveTag()), "follow system zh_CN -> zh-CN");
        check(I18n.onSystemLocaleChanged(Locale.US), "system locale change updates when following system");
        check("en".equals(I18n.effectiveTag()), "follow system en_US -> en");

        List<I18n.LangInfo> mockLangs = Arrays.asList(
            new I18n.LangInfo("en", "English", "English"),
            new I18n.LangInfo("zh-CN", "简体中文", "Simplified Chinese"),
            new I18n.LangInfo("zh-TW", "繁體中文", "Traditional Chinese"),
            new I18n.LangInfo("ja", "日本語", "Japanese"),
            new I18n.LangInfo("pt-BR", "Português (Brasil)", "Portuguese (Brazil)")
        );
        check("zh-CN".equals(I18n.resolveSystemTag(Locale.forLanguageTag("zh-Hans-SG"), mockLangs)), "zh-Hans-SG -> zh-CN");
        check("zh-TW".equals(I18n.resolveSystemTag(Locale.forLanguageTag("zh-Hant-HK"), mockLangs)), "zh-Hant-HK -> zh-TW");
        check("ja".equals(I18n.resolveSystemTag(Locale.JAPAN, mockLangs)), "ja-JP -> ja");
        check("pt-BR".equals(I18n.resolveSystemTag(Locale.forLanguageTag("pt-PT"), mockLangs)), "pt-PT -> pt-BR prefix match");
        check("en".equals(I18n.resolveSystemTag(Locale.GERMANY, mockLangs)), "unsupported de-DE -> en fallback");

        List<I18n.LangInfo> noTw = Arrays.asList(
            new I18n.LangInfo("en", "English", "English"),
            new I18n.LangInfo("zh-CN", "简体中文", "Simplified Chinese")
        );
        check("zh-CN".equals(I18n.resolveSystemTag(Locale.TAIWAN, noTw)), "zh-TW falls back to zh-CN when zh-TW absent");

        /* 4. Pluralization, formatting & line unescaping */
        I18n.setLanguage("en", Locale.US);
        check("en".equals(I18n.currentLocale().getLanguage()), "en currentLocale");
        check("1 instance".equals(I18n.p(S.common_instance_one, S.common_instance_other, 1)), "en singular");
        check("3 instances".equals(I18n.p(S.common_instance_one, S.common_instance_other, 3)), "en plural");
        check("0 instances".equals(I18n.p(S.common_instance_one, S.common_instance_other, 0)), "en zero uses plural");
        check(I18n.p(S.store_cache_hit_fetch_one, S.store_cache_hit_fetch_other, 2, 2, ": 10 MB", "")
            .contains("100%"), "en escaped percent format");
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("zh".equals(I18n.currentLocale().getLanguage()), "zh currentLocale");
        check("1 个实例".equals(I18n.p(S.common_instance_one, S.common_instance_other, 1)), "zh-CN single form");
        check(I18n.p(S.store_cache_hit_fetch_one, S.store_cache_hit_fetch_other, 2, 2, ": 10 MB", "")
            .contains("100%"), "zh-CN escaped percent format");
        check("a\nb\tc\\d".equals(I18n.unescapeLine("a\\nb\\tc\\\\d")), "unescapeLine");

        /* 5. Every key in S must resolve to non-null string without missing-sentinel in both en and zh-CN */
        for (String tag : new String[]{ "en", "zh-CN" }) {
            I18n.setLanguage(tag, Locale.US);
            for (int id = 0; id < S.COUNT; id++) {
                String v = I18n.t(id);
                check(v != null && !v.isEmpty() && v.indexOf('\u0001') < 0, tag + " key #" + id + " valid");
            }
        }

        System.out.println("I18nTest: " + passed + " checks passed");
    }
}
