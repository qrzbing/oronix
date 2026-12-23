package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.I18nAndroid;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/**
 * App-level settings sections: App Language, About, and Sponsor.
 */
final class SettingsAppSection implements SettingsSectionActivity.SectionController {
    private static final String URL_TELEGRAM = "https://t.me/oro_nix";
    private static final String URL_GITHUB = "https://github.com/qrzbing/oronix";
    private static final String URL_AFDIAN = "https://afdian.com/a/qrzbing";
    private static final String URL_ALIPAY_QR = "https://qr.alipay.com/fkx18110zkzbgh6rypcmw45";

    private final SettingsSectionActivity.Host host;

    SettingsAppSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    @Override
    public void render(String section, FormBuilder form) {
        switch (section) {
            case SettingsSectionActivity.SECTION_APP_LANG:
                renderAppLang(form);
                break;
            case SettingsSectionActivity.SECTION_ABOUT:
                renderAbout(form);
                break;
            case SettingsSectionActivity.SECTION_SPONSOR:
                renderSponsor(form);
                break;
            default:
                break;
        }
    }

    /* ======================== APP LANGUAGE ======================== */

    private void renderAppLang(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.setsec_app_lang_title));
        host.page().setSubtitle(I18n.t(S.setsec_app_lang_sub));

        String cfg = PrefsStore.getAppLang(act);
        List<I18n.LangInfo> langs = I18n.availableLanguages();
        String sysResolved = I18n.resolveSystemTag(I18nAndroid.systemLocale(act.getResources().getConfiguration()), langs);
        I18n.LangInfo sysInfo = I18n.findLanguage(sysResolved);
        String sysName = sysInfo != null ? sysInfo.nativeName : sysResolved;

        form.card(6, card -> {
            card.option(I18n.t(S.common_follow_system), I18n.t(S.setsec_app_lang_sys_sub, sysName),
                cfg.isEmpty(), () -> applyAppLang("", sysName));
            for (I18n.LangInfo info : langs) {
                String sub = info.englishName.equals(info.nativeName)
                    ? info.tag
                    : (info.englishName + " \u00b7 " + info.tag);
                card.option(info.nativeName, sub, info.tag.equalsIgnoreCase(cfg),
                    () -> applyAppLang(info.tag, info.nativeName));
            }
        }).footer(I18n.t(S.setsec_app_lang_footer));
    }

    private void applyAppLang(String tag, String displayLabel) {
        Activity act = host.activity();
        String prevCfg = PrefsStore.getAppLang(act);
        if (prevCfg.equalsIgnoreCase(I18n.normalizeConfiguredTag(tag))) return;
        I18nAndroid.setAppLang(act, tag);
        host.syncI18n();
        Toast.makeText(act, I18n.t(S.setsec_app_lang_switched, displayLabel), Toast.LENGTH_SHORT).show();
        host.render();
    }

    /* ======================== ABOUT & SPONSOR ======================== */

    private void renderAbout(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_about));
        host.page().setSubtitle(I18n.t(S.setsec_about_sub, host.versionName(), act.getPackageName()));

        form.section(I18n.t(S.setsec_about_sec_links), card -> {
            addLinkRow(card, I18n.t(S.setsec_about_tg), URL_TELEGRAM);
            addLinkRow(card, I18n.t(S.setsec_about_gh), URL_GITHUB);
        }).section(I18n.t(S.setsec_about_sec_support), card -> card.nav(
            I18n.t(S.setsec_about_sponsor), I18n.t(S.setsec_about_sponsor_sub),
            () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_SPONSOR))
        )).footer(I18n.t(S.setsec_about_copy_note));
    }

    private void renderSponsor(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.setsec_about_sponsor));
        host.page().setSubtitle(I18n.t(S.setsec_sponsor_sub));

        form.section(I18n.t(S.setsec_sponsor_afdian_sec),
            card -> addLinkRow(card, I18n.t(S.setsec_sponsor_afdian_home), URL_AFDIAN));

        form.header(I18n.t(S.setsec_sponsor_qr_sec));
        LinearLayout qrRow = new LinearLayout(act);
        qrRow.setOrientation(LinearLayout.HORIZONTAL);
        qrRow.setBaselineAligned(false);
        LinearLayout wechatCard = buildQrCard(I18n.t(S.setsec_sponsor_wechat), R.drawable.qr_wechat, null);
        LinearLayout alipayCard = buildQrCard(I18n.t(S.setsec_sponsor_alipay), R.drawable.qr_alipay, URL_ALIPAY_QR);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(host.dpPx(12));
        qrRow.addView(wechatCard, lp1);
        qrRow.addView(alipayCard, lp2);
        form.addView(qrRow, 0)
            .footer(I18n.t(S.setsec_sponsor_footer));
    }

    private void addLinkRow(FormBuilder.CardBuilder card, String title, String url) {
        card.nav(title, url, () -> openExternalUrl(url))
            .onLastLongClick(() -> copyLink(title, url));
    }

    private LinearLayout buildQrCard(String label, int drawableRes, String directUrl) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.rippleRound(act, p.surface, p.surfacePressed, 20f));
        card.setPadding(host.dpPx(14), host.dpPx(16), host.dpPx(14), host.dpPx(14));
        card.setClickable(true);
        card.setFocusable(true);

        /* Pure white quiet-zone pad keeps vector QR codes reliably scannable in dark mode. */
        LinearLayout pad = new LinearLayout(act);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(act, Color.WHITE, 14f));
        pad.setPadding(host.dpPx(10), host.dpPx(10), host.dpPx(10), host.dpPx(10));
        ImageView iv = new ImageView(act);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int colW = Math.min(host.dpPx(660), act.getResources().getDisplayMetrics().widthPixels) - host.dpPx(32);
        int qrPx = Math.min(host.dpPx(160), Math.max(host.dpPx(96), (colW - host.dpPx(12)) / 2 - host.dpPx(48)));
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        card.addView(pad, UiKit.lpWrap(act, 0, 0, 0, 0));

        TextView titleTv = UiKit.text(act, label, 15f, p.textPrimary, UiKit.SANS_MED);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, host.dpPx(10), 0, 0);
        card.addView(titleTv, UiKit.lpWrap(act, 0, 0, 0, 0));

        TextView hintTv = UiKit.text(act, I18n.t(S.setsec_sponsor_tap_qr), 11.5f, p.textTertiary, UiKit.SANS);
        hintTv.setGravity(Gravity.CENTER);
        hintTv.setPadding(0, host.dpPx(2), 0, 0);
        card.addView(hintTv, UiKit.lpWrap(act, 0, 0, 0, 0));

        card.setOnClickListener(v -> showEnlargedQr(label, drawableRes, directUrl));
        return card;
    }

    private void showEnlargedQr(String label, int drawableRes, String directUrl) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout pad = new LinearLayout(act);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(act, Color.WHITE, 16f));
        pad.setPadding(host.dpPx(14), host.dpPx(14), host.dpPx(14), host.dpPx(14));
        ImageView iv = new ImageView(act);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int qrPx = host.dpPx(236);
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        body.addView(pad, UiKit.lpWrap(act, 0, 4, 0, 0));

        TextView note = UiKit.text(act,
            directUrl != null ? I18n.t(S.setsec_sponsor_alipay_note) : I18n.t(S.setsec_sponsor_wechat_note),
            12.5f, p.textSecondary, UiKit.SANS);
        note.setGravity(Gravity.CENTER);
        note.setPadding(host.dpPx(4), host.dpPx(12), host.dpPx(4), 0);
        body.addView(note);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, label, body);
        if (directUrl != null) {
            sd.addPrimaryAction(p, I18n.t(S.setsec_sponsor_open_alipay), () -> {
                sd.dismiss();
                openExternalUrl(directUrl);
            });
        }
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private void openExternalUrl(String url) {
        Activity act = host.activity();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable e) {
            copyLink(I18n.t(S.setsec_link_label), url);
            Toast.makeText(act, I18n.t(S.setsec_link_no_app), Toast.LENGTH_LONG).show();
        }
    }

    private void copyLink(String label, String url) {
        Activity act = host.activity();
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, url));
            Toast.makeText(act, I18n.t(S.setsec_link_copied, label), Toast.LENGTH_SHORT).show();
        }
    }
}
