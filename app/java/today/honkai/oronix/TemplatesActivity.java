package today.honkai.oronix;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Official Flake Presets catalog browser backed by github:qrzbing/oronix-packages/templates/index.json. */
public final class TemplatesActivity extends Activity {
    private UiKit.Palette p;
    private int i18nVer;
    private UiKit.SubPage page;
    private Distro.CancelToken activeCancel;
    private UiKit.ProgressDialog activeProgress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);

        page = UiKit.subPageScaffold(this, p, I18n.t(S.tpl_title), catalogSubtitle(), false);

        ImageView refreshBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.tpl_refresh_cd));
        refreshBtn.setOnClickListener(v -> refreshCatalog());
        page.rightActions.addView(refreshBtn);

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        render();
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeCancel != null) activeCancel.cancel();
        if (activeProgress != null && activeProgress.isShowing()) activeProgress.dismiss();
        activeProgress = null;
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        page.refreshHorizontalPadding();
    }

    private String catalogSubtitle() {
        long updatedAt = TemplateStore.lastUpdatedAtMs(this);
        if (updatedAt > 0L) {
            return I18n.t(S.tpl_subtitle_updated, formatTime(updatedAt));
        }
        return I18n.t(S.tpl_subtitle_bundled);
    }

    private void render() {
        if (page.bigSub != null) page.bigSub.setText(catalogSubtitle());
        page.col.removeAllViews();

        List<TemplateLogic.TemplateSpec> presets = TemplateStore.listAll(this);
        String currentSys = NixStoreRepo.currentSystem();

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.tpl_sec_official_n, presets.size())));
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < presets.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            card.addView(buildPresetRow(presets.get(i), currentSys));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 0, 0));

        TextView note = UiKit.text(this, I18n.t(S.tpl_footer_note), 12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(14), dp(4), dp(8));
        page.col.addView(note);
    }

    private View buildPresetRow(TemplateLogic.TemplateSpec spec, String currentSys) {
        StringBuilder sub = new StringBuilder();
        sub.append(TemplateLogic.formatPackageSummary(spec));
        if (!spec.description.isEmpty()) sub.append('\n').append(spec.description);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(18), dp(12), dp(16), dp(12));
        row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> showPresetDetail(spec, currentSys));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, spec.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginEnd(dp(8));
        titleRow.addView(titleTv, titleLp);

        boolean arm64Only = spec.systems.size() == 1 && "aarch64-linux".equals(spec.systems.get(0));
        if (!spec.supportsSystem(currentSys)) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_unsupported_arch),
                p.dangerSoft, p.danger, 0, 20, 10.5f, 999f));
        } else if (arm64Only) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_arm64_only),
                p.surfaceMuted, p.textSecondary, 0, 20, 10.5f, 999f));
        } else {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official),
                p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        }
        texts.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, sub.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(3), 0, 0);
        texts.addView(subTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(12));
        row.addView(texts, tlp);
        row.addView(UiKit.chevron(this, p));
        return row;
    }

    /* ======================== DETAIL & ACTIONS ======================== */

    private void showPresetDetail(TemplateLogic.TemplateSpec spec, String currentSys) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        int pkgN = spec.packages.size();
        metaRow.addView(UiKit.pill(this, I18n.p(S.tpl_pkg_count_one, S.tpl_pkg_count_other, pkgN, pkgN),
            p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f), UiKit.lpWrap(this, 6, 0, 0, 0));
        if (!spec.systems.isEmpty()) {
            boolean ok = spec.supportsSystem(currentSys);
            String sysLabel = spec.systems.size() == 1 && "aarch64-linux".equals(spec.systems.get(0))
                ? I18n.t(ok ? S.tpl_badge_arm64_only : S.tpl_badge_unsupported_arch)
                : String.join(", ", spec.systems);
            metaRow.addView(UiKit.pill(this, sysLabel,
                ok ? p.surfaceMuted : p.dangerSoft, ok ? p.textSecondary : p.danger, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        body.addView(metaRow);

        if (!spec.description.isEmpty()) {
            TextView desc = UiKit.text(this, spec.description, 13.5f, p.textSecondary, UiKit.SANS);
            desc.setPadding(dp(2), dp(10), dp(2), 0);
            body.addView(desc);
        }

        /* Packages */
        TextView pkgHdr = UiKit.text(this, I18n.t(S.tpl_sec_pkg_list), 12.5f, p.textSecondary, UiKit.SANS_MED);
        pkgHdr.setPadding(dp(2), dp(12), dp(2), dp(6));
        body.addView(pkgHdr);
        if (spec.packages.isEmpty()) {
            TextView emptyPkg = UiKit.text(this, I18n.t(S.tpl_no_extra_pkgs), 12.5f, p.textTertiary, UiKit.SANS);
            emptyPkg.setBackground(UiKit.roundRect(this, p.bg, 10f));
            emptyPkg.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(emptyPkg, UiKit.lpMatchWrap(this, 0, 0));
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spec.packages.size(); i++) {
                TemplateLogic.TemplatePkg pkg = spec.packages.get(i);
                if (i > 0) sb.append('\n');
                sb.append("• ").append(pkg.sourceId).append('#').append(pkg.attr);
                if (pkg.allowUnfree) sb.append(" [unfree]");
                if (pkg.systems.size() == 1) sb.append(" [").append(pkg.systems.get(0)).append(']');
            }
            TextView ptv = UiKit.text(this, sb.toString(), 12f, p.textPrimary, Typeface.MONOSPACE);
            ptv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            ptv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(ptv, UiKit.lpMatchWrap(this, 0, 0));
        }

        /* Portable settings */
        String settingsDesc = describeAllSettings(spec);
        if (!settingsDesc.isEmpty()) {
            TextView cfgHdr = UiKit.text(this, I18n.t(S.tpl_sec_settings_overrides), 12.5f, p.textSecondary, UiKit.SANS_MED);
            cfgHdr.setPadding(dp(2), dp(10), dp(2), dp(6));
            body.addView(cfgHdr);
            TextView ctv = UiKit.text(this, settingsDesc, 12.5f, p.textSecondary, UiKit.SANS);
            ctv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            ctv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(ctv, UiKit.lpMatchWrap(this, 0, 0));
        }

        /* Custom app launchers */
        if (!spec.customApps.isEmpty()) {
            TextView appsHdr = UiKit.text(this, I18n.t(S.tpl_sec_custom_apps), 12.5f, p.textSecondary, UiKit.SANS_MED);
            appsHdr.setPadding(dp(2), dp(10), dp(2), dp(6));
            body.addView(appsHdr);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spec.customApps.size(); i++) {
                TemplateLogic.TemplateCustomApp ca = spec.customApps.get(i);
                if (i > 0) sb.append('\n');
                sb.append("• ").append(ca.name).append("  (").append(ca.exec).append(')');
            }
            TextView atv = UiKit.text(this, sb.toString(), 12f, p.textSecondary, Typeface.MONOSPACE);
            atv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            atv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(atv, UiKit.lpMatchWrap(this, 0, 0));
        }

        /* Actions */
        LinearLayout actions = UiKit.groupedCard(this, p);
        actions.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_btn_create_instance),
            I18n.t(S.tpl_btn_create_instance_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(CreateInstanceActivity.intentWithPreset(this, spec.id));
            }));

        List<Instance> nixInstances = listNixInstances();
        if (spec.hasAnythingToApply() && !nixInstances.isEmpty()) {
            actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_apply),
                I18n.t(S.tpl_act_apply_sub),
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    pickInstanceAndApply(spec, nixInstances);
                }));
        }
        body.addView(actions, UiKit.lpMatchWrap(this, 14, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.64f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_close), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private List<Instance> listNixInstances() {
        List<Instance> out = new ArrayList<>();
        for (Instance inst : InstanceStore.list(this)) {
            if (inst != null && new File(inst.rootfsDir(), "usr/bin/nix").exists()) out.add(inst);
        }
        return out;
    }

    private void pickInstanceAndApply(TemplateLogic.TemplateSpec spec, List<Instance> instances) {
        if (instances.isEmpty()) {
            Toast.makeText(this, I18n.t(S.tpl_no_instances), Toast.LENGTH_LONG).show();
            return;
        }
        if (instances.size() == 1) {
            TemplateApplyHelper.apply(this, p, instances.get(0), spec, false, null);
            return;
        }
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < instances.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            Instance inst = instances.get(i);
            card.addView(UiKit.settingsRow(this, p, inst.name,
                inst.id + " · " + inst.effectiveHome(), UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    TemplateApplyHelper.apply(this, p, inst, spec, false, null);
                }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.5f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_pick_target_instance), sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    /* ======================== CATALOG REFRESH ======================== */

    private void refreshCatalog() {
        if (activeCancel != null) activeCancel.cancel();
        Distro.CancelToken cancel = new Distro.CancelToken();
        activeCancel = cancel;
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.tpl_refreshing_title),
            I18n.t(S.tpl_refreshing_msg), cancel::cancel);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                TemplateStore.RefreshResult res = TemplateStore.refreshCatalog(getApplicationContext(), cancel);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    render();
                    Toast.makeText(this, res.notModified
                        ? I18n.t(S.tpl_refresh_up_to_date)
                        : I18n.t(S.tpl_refresh_updated, res.count), Toast.LENGTH_SHORT).show();
                });
            } catch (Distro.CancelledException ignored) {
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_refresh_failed), msg,
                            I18n.t(S.common_ok), false, null);
                    }
                });
            }
        }, "RefreshPresetsCatalog");
        t.setDaemon(true);
        t.start();
    }

    private static String describeAllSettings(TemplateLogic.TemplateSpec spec) {
        List<String> parts = new ArrayList<>();
        if (Boolean.TRUE.equals(spec.fakeRoot)) parts.add(I18n.t(S.tpl_suggested_user, "root (fake-root)"));
        else if (spec.username != null && !spec.username.isEmpty()) parts.add(I18n.t(S.tpl_suggested_user, spec.username));
        String portable = TemplateApplyHelper.describePortableSettings(spec);
        if (!portable.isEmpty()) parts.add(portable);
        return String.join(" · ", parts);
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
