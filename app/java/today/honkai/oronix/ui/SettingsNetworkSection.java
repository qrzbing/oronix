package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.text.InputType;
import android.widget.Toast;
import java.net.Proxy;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.InstanceProvisioner;

/**
 * Network & environment override settings sections: HTTP Proxy & GitHub Mirror,
 * Guest Locale (LANG), and Vulkan ICD JSON.
 */
final class SettingsNetworkSection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;

    private boolean proxyCustomMode;
    private String proxyDraft = "";
    private String mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
    private String mirrorDraft = "";
    private boolean tokenCustomMode;
    private String tokenDraft = "";
    private boolean langCustomMode;
    private String langDraft = "";
    private boolean vkCustomMode;
    private String vkDraft = "";

    SettingsNetworkSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    @Override
    public void onCreate(String section) {
        Activity act = host.activity();
        String proxy = PrefsStore.getProxy(act);
        proxyCustomMode = !proxy.isEmpty();
        proxyDraft = proxy;
        mirrorModeDraft = PrefsStore.getGithubMirrorMode(act);
        mirrorDraft = PrefsStore.getGithubCustomMirror(act);
        tokenCustomMode = PrefsStore.hasGithubToken(act);
        tokenDraft = "";

        String lang = PrefsStore.getLang(act);
        langCustomMode = isCustomLangValue(lang);
        langDraft = lang;

        String vk = PrefsStore.getVkIcd(act);
        vkCustomMode = !vk.isEmpty();
        vkDraft = vk;
    }

    @Override
    public void onDestroy(String section) {
        tokenDraft = "";
    }

    @Override
    public void render(String section, FormBuilder form) {
        switch (section) {
            case SettingsSectionActivity.SECTION_NETWORK:
                renderNetwork(form);
                break;
            case SettingsSectionActivity.SECTION_LANG:
                renderLang(form);
                break;
            case SettingsSectionActivity.SECTION_VK_ICD:
                renderVkIcd(form);
                break;
            default:
                break;
        }
    }

    /* ======================== NETWORK & PROXY ======================== */

    private void renderNetwork(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_network));
        host.page().setSubtitle(I18n.t(S.setsec_net_sub));

        /* HTTP Proxy */
        String savedProxy = PrefsStore.getProxy(act);
        form.section(I18n.t(S.setsec_net_sec_proxy), card -> card
            .option(I18n.t(S.setsec_net_proxy_sys_title), I18n.t(S.setsec_net_proxy_sys_sub), !proxyCustomMode, () -> {
                if (proxyCustomMode || !PrefsStore.getProxy(act).isEmpty()) {
                    proxyCustomMode = false;
                    PrefsStore.setProxy(act, "");
                    host.syncAllAsync();
                    Toast.makeText(act, I18n.t(S.setsec_net_proxy_sys_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                }
            })
            .option(I18n.t(S.setsec_net_proxy_custom_title),
                savedProxy.isEmpty() ? I18n.t(S.setsec_net_proxy_custom_sub)
                    : I18n.t(S.setsec_net_proxy_active, savedProxy),
                proxyCustomMode, () -> {
                    if (!proxyCustomMode) {
                        proxyCustomMode = true;
                        host.render();
                    }
                }));

        if (proxyCustomMode) {
            form.inlineCustomForm(f -> f
                .label(I18n.t(S.setsec_net_proxy_label))
                .hint(I18n.t(S.setsec_net_proxy_hint))
                .value(proxyDraft)
                .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI)
                .onDraftChanged(v -> proxyDraft = v)
                .liveValidator(text -> {
                    String t = text.trim();
                    if (!t.isEmpty() && (t.contains(" ") || t.contains("\t")
                            || (t.contains("://")
                                && !t.toLowerCase(Locale.US).startsWith("http://")
                                && !t.toLowerCase(Locale.US).startsWith("https://")))) {
                        return I18n.t(S.setsec_net_proxy_err_scheme);
                    }
                    return null;
                })
                .primary(I18n.t(S.setsec_net_proxy_save), raw -> {
                    if (raw.isEmpty()) {
                        proxyDraft = "";
                        proxyCustomMode = false;
                        PrefsStore.setProxy(act, "");
                        host.syncAllAsync();
                        Toast.makeText(act, I18n.t(S.setsec_net_proxy_cleared_sys), Toast.LENGTH_SHORT).show();
                        host.render();
                        return null;
                    }
                    String norm = GuestConfigLogic.normalizeProxySpec(raw);
                    if (norm == null) return I18n.t(S.setsec_net_proxy_err_fmt);
                    proxyDraft = norm;
                    PrefsStore.setProxy(act, norm);
                    host.syncAllAsync();
                    Toast.makeText(act, I18n.t(S.setsec_net_proxy_saved, norm), Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                })
                .secondary(I18n.t(S.common_clear), () -> {
                    proxyDraft = "";
                    proxyCustomMode = false;
                    PrefsStore.setProxy(act, "");
                    host.syncAllAsync();
                    Toast.makeText(act, I18n.t(S.setsec_net_proxy_cleared), Toast.LENGTH_SHORT).show();
                    host.render();
                }));
        }

        /* GitHub Mirror Mode (Auto / Direct / Custom) */
        String savedCustomMirror = PrefsStore.getGithubCustomMirror(act);
        boolean isGhAuto = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(mirrorModeDraft);
        boolean isGhDirect = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mirrorModeDraft);
        boolean isGhCustom = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorModeDraft);

        form.section(I18n.t(S.setsec_net_sec_gh), card -> card
            .option(I18n.t(S.setsec_net_gh_auto_title), I18n.t(S.setsec_net_gh_auto_sub), isGhAuto, () -> {
                if (!isGhAuto || !GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(PrefsStore.getGithubMirrorMode(act))) {
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
                    PrefsStore.setGithubMirrorConfig(act, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "");
                    Toast.makeText(act, I18n.t(S.setsec_net_gh_auto_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                }
            })
            .option(I18n.t(S.setsec_net_gh_direct_title), I18n.t(S.setsec_net_gh_direct_sub), isGhDirect, () -> {
                if (!isGhDirect || !GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(PrefsStore.getGithubMirrorMode(act))) {
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
                    PrefsStore.setGithubMirrorConfig(act, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, "");
                    Toast.makeText(act, I18n.t(S.setsec_net_gh_direct_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                }
            })
            .option(I18n.t(S.setsec_net_gh_custom_title),
                (isGhCustom && !savedCustomMirror.isEmpty())
                    ? I18n.t(S.setsec_net_proxy_active, savedCustomMirror)
                    : I18n.t(S.setsec_net_gh_custom_sub),
                isGhCustom, () -> {
                    if (!isGhCustom) {
                        mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
                        host.render();
                    }
                }));

        if (isGhCustom) {
            form.inlineCustomForm(f -> f
                .label(I18n.t(S.setsec_net_gh_label))
                .hint(I18n.t(S.setsec_net_gh_hint))
                .value(mirrorDraft)
                .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI)
                .onDraftChanged(v -> mirrorDraft = v)
                .primary(I18n.t(S.common_save), raw -> {
                    if (raw.isEmpty()) {
                        mirrorDraft = "";
                        mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
                        PrefsStore.setGithubMirrorConfig(act, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, "");
                        Toast.makeText(act, I18n.t(S.setsec_net_gh_direct_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return null;
                    }
                    String norm = MirrorLogic.normalizeUrl(raw);
                    if (norm.isEmpty()) return I18n.t(S.setsec_net_gh_err);
                    mirrorDraft = norm;
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
                    PrefsStore.setGithubMirrorConfig(act, GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM, norm);
                    Toast.makeText(act, I18n.t(S.setsec_net_gh_saved), Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                })
                .secondary(I18n.t(S.common_reset_default), () -> {
                    mirrorDraft = "";
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
                    PrefsStore.setGithubMirrorConfig(act, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "");
                    Toast.makeText(act, I18n.t(S.setsec_net_gh_auto_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                }));
        }

        /* GitHub Access Token (PAT) */
        String savedToken = PrefsStore.getGithubToken(act);
        boolean hasSavedToken = !savedToken.isEmpty();
        String maskedToken = hasSavedToken ? GithubMirrorPolicy.maskGithubToken(savedToken) : "";
        form.section(I18n.t(S.setsec_net_sec_gh_token), card -> {
            card.option(I18n.t(S.setsec_net_gh_token_none_title),
                    I18n.t(S.setsec_net_gh_token_none_sub), !tokenCustomMode, () -> {
                        if (tokenCustomMode || PrefsStore.hasGithubToken(act)) {
                            clearGithubToken();
                        }
                    })
                .option(I18n.t(S.setsec_net_gh_token_custom_title),
                    hasSavedToken ? I18n.t(S.setsec_net_gh_token_active, maskedToken)
                        : I18n.t(S.setsec_net_gh_token_custom_sub),
                    tokenCustomMode, () -> {
                        if (!tokenCustomMode) {
                            tokenCustomMode = true;
                            host.render();
                        }
                    });
            if (hasSavedToken) {
                card.nav(I18n.t(S.setsec_net_gh_token_test_title),
                    I18n.t(S.setsec_net_gh_token_test_sub),
                    this::testSavedGithubToken);
            }
        });

        if (tokenCustomMode) {
            form.inlineCustomForm(f -> f
                .label(I18n.t(S.setsec_net_gh_token_label))
                .hint(hasSavedToken
                    ? I18n.t(S.setsec_net_gh_token_hint_replace, maskedToken)
                    : I18n.t(S.setsec_net_gh_token_hint))
                .value(tokenDraft)
                .inputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                .monospace()
                .tip(I18n.t(S.setsec_net_gh_token_tip))
                .onDraftChanged(v -> tokenDraft = v)
                .primary(I18n.t(S.setsec_net_gh_token_save), raw -> {
                    if (raw.isEmpty()) {
                        return I18n.t(S.setsec_net_gh_token_err_empty);
                    }
                    String norm = GithubMirrorPolicy.normalizeGithubToken(raw);
                    if (norm.isEmpty()) {
                        return I18n.t(S.setsec_net_gh_token_err_fmt);
                    }
                    tokenDraft = "";
                    tokenCustomMode = true;
                    PrefsStore.setGithubToken(act, norm);
                    host.syncAllAsync();
                    Toast.makeText(act,
                        I18n.t(S.setsec_net_gh_token_saved, GithubMirrorPolicy.maskGithubToken(norm)),
                        Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                })
                .secondary(I18n.t(S.common_clear), this::clearGithubToken));
        }

        form.section(I18n.t(S.setsec_net_sec_related), card -> card
            .nav(I18n.t(S.main_set_mirrors_caches), I18n.t(S.setsec_net_mirrors_nav_sub),
                PrefsStore.mirrorLabel(act),
                () -> act.startActivity(new Intent(act, MirrorsActivity.class))));

        form.footer(I18n.t(S.setsec_net_footer));
    }

    private void clearGithubToken() {
        Activity act = host.activity();
        boolean hadSaved = PrefsStore.hasGithubToken(act);
        tokenDraft = "";
        tokenCustomMode = false;
        if (hadSaved) {
            PrefsStore.setGithubToken(act, "");
            host.syncAllAsync();
            Toast.makeText(act, I18n.t(S.setsec_net_gh_token_cleared), Toast.LENGTH_SHORT).show();
        }
        host.render();
    }

    private void testSavedGithubToken() {
        Activity act = host.activity();
        String saved = PrefsStore.getGithubToken(act);
        if (saved.isEmpty()) return;
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, host.palette(),
            I18n.t(S.setsec_net_gh_token_test_title),
            I18n.t(S.setsec_net_gh_token_testing),
            true, I18n.t(S.setsec_net_gh_token_test_title),
            (cancel, progress) -> {
                Proxy proxy = HttpClient.parseProxy(PrefsStore.getProxy(app));
                return HttpClient.probeGithubRateLimit(app, saved, proxy, cancel);
            },
            status -> {
                if (!host.isAlive() || status == null) return;
                String msg;
                if (status.isValid()) {
                    if (status.limit > 0 && status.remaining >= 0) {
                        String resetPart = status.resetWaitSec > 0L
                            ? I18n.t(S.setsec_net_gh_token_test_reset,
                                GithubMirrorPolicy.formatWaitDuration(status.resetWaitSec))
                            : "";
                        msg = I18n.t(S.setsec_net_gh_token_test_ok_quota,
                            status.remaining, status.limit, resetPart);
                    } else {
                        msg = I18n.t(S.setsec_net_gh_token_test_ok);
                    }
                } else if (status.isUnauthorized()) {
                    msg = I18n.t(S.setsec_net_gh_token_test_invalid);
                } else if (status.isRateLimited()) {
                    String waitPart = status.resetWaitSec > 0L
                        ? I18n.t(S.distro_err_rate_limit_wait,
                            GithubMirrorPolicy.formatWaitDuration(status.resetWaitSec))
                        : "";
                    msg = I18n.t(S.setsec_net_gh_token_test_limited, status.httpCode, waitPart);
                } else {
                    msg = I18n.t(S.setsec_net_gh_token_test_http, status.httpCode);
                }
                UiKit.styledConfirmDialog(act, host.palette(),
                    I18n.t(S.setsec_net_gh_token_test_title),
                    msg, I18n.t(S.common_ok), false, null);
            },
            null, null);
    }

    /* ======================== LOCALE (LANG) ======================== */

    private void renderLang(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_lang));
        host.page().setSubtitle(I18n.t(S.setsec_lang_sub));

        String cur = PrefsStore.getLang(act);
        boolean isDefault = !langCustomMode && (cur.isEmpty() || GuestConfigLogic.DEFAULT_LANG.equals(cur));
        boolean isZh = !langCustomMode && "zh_CN.UTF-8".equals(cur);
        boolean isPosix = !langCustomMode && GuestConfigLogic.FALLBACK_LANG.equals(cur);
        boolean isCustom = langCustomMode || isCustomLangValue(cur);
        String customSub = isCustomLangValue(cur)
            ? I18n.t(S.setsec_lang_cur, cur)
            : I18n.t(S.setsec_lang_custom_sub);

        form.card(6, card -> card
            .option(I18n.t(S.setsec_lang_def_title, GuestConfigLogic.DEFAULT_LANG),
                I18n.t(S.setsec_lang_def_sub), isDefault, () -> applyLangPreset(""))
            .option(I18n.t(S.setsec_lang_zh_title),
                I18n.t(S.setsec_lang_zh_sub), isZh, () -> applyLangPreset("zh_CN.UTF-8"))
            .option(I18n.t(S.setsec_lang_c_title),
                I18n.t(S.setsec_lang_c_sub), isPosix, () -> applyLangPreset(GuestConfigLogic.FALLBACK_LANG))
            .option(I18n.t(S.common_custom), customSub, isCustom, () -> {
                if (!langCustomMode) {
                    langCustomMode = true;
                    host.render();
                }
            }));

        if (isCustom) {
            form.inlineCustomForm(f -> f
                .label(I18n.t(S.setsec_lang_custom_label))
                .hint(I18n.t(S.setsec_lang_custom_hint))
                .value(langDraft)
                .monospace()
                .onDraftChanged(v -> langDraft = v)
                .primary(I18n.t(S.common_save), raw -> {
                    if (raw.isEmpty()) {
                        applyLangPreset("");
                        return null;
                    }
                    String clean = GuestConfigLogic.sanitizeLang(raw);
                    if (clean.isEmpty()) return I18n.t(S.setsec_lang_err_fmt);
                    langDraft = clean;
                    langCustomMode = isCustomLangValue(clean);
                    PrefsStore.setLang(act, clean);
                    host.syncAllAsync();
                    Toast.makeText(act, I18n.t(S.setsec_lang_saved, clean), Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                })
                .secondary(I18n.t(S.common_reset_default), () -> applyLangPreset("")));
        }

        form.footer(I18n.t(S.setsec_lang_footer));
    }

    private void applyLangPreset(String val) {
        Activity act = host.activity();
        langCustomMode = false;
        langDraft = val;
        PrefsStore.setLang(act, val);
        host.syncAllAsync();
        Toast.makeText(act, val.isEmpty()
            ? I18n.t(S.setsec_lang_preset_def, GuestConfigLogic.DEFAULT_LANG)
            : I18n.t(S.setsec_lang_preset_val, val),
            Toast.LENGTH_SHORT).show();
        host.render();
    }

    private static boolean isCustomLangValue(String lang) {
        return !lang.isEmpty() && !"zh_CN.UTF-8".equals(lang)
            && !GuestConfigLogic.DEFAULT_LANG.equals(lang) && !GuestConfigLogic.FALLBACK_LANG.equals(lang);
    }

    /* ======================== VULKAN ICD JSON ======================== */

    private void renderVkIcd(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_vk_icd));
        host.page().setSubtitle(I18n.t(S.setsec_vk_sub));

        String saved = PrefsStore.getVkIcd(act);
        form.card(6, card -> card
            .option(I18n.t(S.setsec_vk_auto_title),
                I18n.t(S.setsec_vk_auto_sub, InstanceProvisioner.DEFAULT_VK_ICD_DIR, InstanceProvisioner.FALLBACK_VK_ICD),
                !vkCustomMode, () -> {
                    if (vkCustomMode || !saved.isEmpty()) {
                        resetVkIcdAuto();
                    }
                })
            .option(I18n.t(S.setsec_vk_custom_title),
                saved.isEmpty() ? I18n.t(S.setsec_vk_custom_sub) : I18n.t(S.setsec_lang_cur, saved),
                vkCustomMode, () -> {
                    if (!vkCustomMode) {
                        vkCustomMode = true;
                        host.render();
                    }
                }));

        if (vkCustomMode) {
            form.inlineCustomForm(f -> f
                .label(I18n.t(S.setsec_vk_input_label))
                .hint(InstanceProvisioner.DEFAULT_VK_ICD_DIR + "/<driver>_icd.aarch64.json")
                .value(vkDraft)
                .monospace()
                .onDraftChanged(v -> vkDraft = v)
                .primary(I18n.t(S.common_save), raw -> {
                    if (raw.isEmpty()) {
                        resetVkIcdAuto();
                        return null;
                    }
                    String norm = GuestConfigLogic.normalizeVkIcdSpec(raw);
                    if (norm == null) return I18n.t(S.setsec_vk_err_path);
                    vkDraft = norm;
                    PrefsStore.setVkIcd(act, norm);
                    host.syncAllAsync();
                    Toast.makeText(act, I18n.t(S.setsec_vk_saved_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                })
                .secondary(I18n.t(S.setsec_vk_reset_auto), this::resetVkIcdAuto));
        }

        form.footer(I18n.t(S.setsec_vk_footer));
    }

    private void resetVkIcdAuto() {
        Activity act = host.activity();
        vkDraft = "";
        vkCustomMode = false;
        PrefsStore.setVkIcd(act, "");
        host.syncAllAsync();
        Toast.makeText(act, I18n.t(S.setsec_vk_auto_toast), Toast.LENGTH_SHORT).show();
        host.render();
    }
}
