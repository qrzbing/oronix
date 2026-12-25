package today.honkai.oronix.template;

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
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.store.NixStoreRepo;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.CreateInstanceActivity;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.UiKit;

/** Official Flake Presets catalog browser backed by github:qrzbing/oronix-packages/templates/index.json. */
public final class TemplatesActivity extends OronixActivity {
    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.tpl_title), catalogSubtitle(), false);

        ImageView refreshBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.tpl_refresh_cd));
        refreshBtn.setOnClickListener(v -> refreshCatalog());
        page.rightActions.addView(refreshBtn);

        render();
    }

    @Override
    protected void onOronixResume() {
        render();
    }

    private String catalogSubtitle() {
        long updatedAt = TemplateStore.lastUpdatedAtMs(this);
        if (updatedAt > 0L) {
            return I18n.t(S.tpl_subtitle_updated, formatTime(updatedAt));
        }
        return I18n.t(S.tpl_subtitle_bundled);
    }

    private void render() {
        page.setSubtitle(catalogSubtitle());
        page.col.removeAllViews();

        List<TemplateLogic.TemplateSpec> presets = TemplateStore.listAll(this);
        String currentSys = NixStoreRepo.currentSystem();

        FormBuilder.into(this, p, page.col)
            .section(I18n.t(S.tpl_sec_official_n, presets.size()), card -> {
                for (TemplateLogic.TemplateSpec spec : presets) {
                    card.custom(buildPresetRow(spec, currentSys));
                }
            })
            .footer(I18n.t(S.tpl_footer_note));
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

        LinearLayout metaRow = UiKit.buttonRow(this);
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
        addDetailBlock(body, I18n.t(S.tpl_sec_pkg_list), 12,
            spec.packages.isEmpty() ? I18n.t(S.tpl_no_extra_pkgs) : formatPackageList(spec),
            spec.packages.isEmpty() ? p.textTertiary : p.textPrimary,
            !spec.packages.isEmpty());

        /* Portable settings */
        String settingsDesc = describeAllSettings(spec);
        if (!settingsDesc.isEmpty()) {
            addDetailBlock(body, I18n.t(S.tpl_sec_settings_overrides), 10, settingsDesc, p.textSecondary, false);
        }

        /* Custom app launchers */
        if (!spec.customApps.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spec.customApps.size(); i++) {
                TemplateLogic.TemplateCustomApp ca = spec.customApps.get(i);
                if (i > 0) sb.append('\n');
                sb.append("• ").append(ca.name).append("  (").append(ca.exec).append(')');
            }
            addDetailBlock(body, I18n.t(S.tpl_sec_custom_apps), 10, sb.toString(), p.textSecondary, true);
        }

        /* Actions */
        LinearLayout actions = UiKit.groupedCard(this, p);
        actions.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        FormBuilder.CardBuilder actCard = new FormBuilder.CardBuilder(this, p, actions);
        actCard.nav(I18n.t(S.tpl_btn_create_instance), I18n.t(S.tpl_btn_create_instance_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            startActivity(CreateInstanceActivity.intentWithPreset(this, spec.id));
        });

        List<Instance> nixInstances = listNixInstances();
        if (spec.hasAnythingToApply() && !nixInstances.isEmpty()) {
            actCard.nav(I18n.t(S.tpl_act_apply), I18n.t(S.tpl_act_apply_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                pickInstanceAndApply(spec, nixInstances);
            });
        }
        body.addView(actions, UiKit.lpMatchWrap(this, 14, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.64f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private void addDetailBlock(LinearLayout parent, String header, int topMarginDp,
                                String content, int textColor, boolean monospace) {
        TextView hdr = UiKit.text(this, header, 12.5f, p.textSecondary, UiKit.SANS_MED);
        hdr.setPadding(dp(2), dp(topMarginDp), dp(2), dp(6));
        parent.addView(hdr);
        TextView tv = UiKit.text(this, content, monospace ? 12f : 12.5f, textColor,
            monospace ? Typeface.MONOSPACE : UiKit.SANS);
        tv.setBackground(UiKit.roundRect(this, p.bg, 10f));
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        parent.addView(tv, UiKit.lpMatchWrap(this, 0, 0));
    }

    private static String formatPackageList(TemplateLogic.TemplateSpec spec) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < spec.packages.size(); i++) {
            TemplateLogic.TemplatePkg pkg = spec.packages.get(i);
            if (i > 0) sb.append('\n');
            sb.append("• ").append(pkg.sourceId).append('#').append(pkg.attr);
            if (pkg.allowUnfree) sb.append(" [unfree]");
            if (pkg.systems.size() == 1) sb.append(" [").append(pkg.systems.get(0)).append(']');
        }
        return sb.toString();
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
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.tpl_pick_target_instance));
        for (Instance inst : instances) {
            sb.addOption(inst.id, inst.name, inst.id + " · " + inst.effectiveHome());
        }
        sb.onSelectIndex(idx -> TemplateApplyHelper.apply(this, p, instances.get(idx), spec, false, null))
            .show();
    }

    /* ======================== CATALOG REFRESH ======================== */

    private void refreshCatalog() {
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_refreshing_title),
            I18n.t(S.tpl_refreshing_msg), true, I18n.t(S.tpl_refresh_failed),
            (cancel, progress) -> {
                TemplateStore.RefreshResult res = TemplateStore.refreshCatalog(getApplicationContext(), cancel);
                AppCompatStore.refreshBestEffort(getApplicationContext(), cancel);
                return res;
            },
            res -> {
                render();
                Toast.makeText(this, res.notModified
                    ? I18n.t(S.tpl_refresh_up_to_date)
                    : I18n.t(S.tpl_refresh_updated, res.count), Toast.LENGTH_SHORT).show();
            },
            () -> {},
            e -> {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_refresh_failed), msg,
                    I18n.t(S.common_ok), false, null);
            });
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
}
