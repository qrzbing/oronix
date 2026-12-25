package today.honkai.oronix.template;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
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

/**
 * Official & custom third-party Flake Presets catalog browser with source management
 * and strict official vs third-party trust isolation.
 */
public final class TemplatesActivity extends OronixActivity {
    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.tpl_title), catalogSubtitle(), false);

        ImageView sourcesBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.tpl_src_manage_cd));
        sourcesBtn.setOnClickListener(v -> showSourcesDialog());
        page.rightActions.addView(sourcesBtn);

        ImageView refreshBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.tpl_refresh_cd));
        refreshBtn.setOnClickListener(v -> refreshCatalog());
        page.rightActions.addView(refreshBtn);

        render();
    }

    @Override
    protected void onOronixResume() {
        render();
    }

    private int amberBg() {
        return p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
    }

    private int amberFg() {
        return p.dark ? 0xFFFBBF24 : 0xFFB45309;
    }

    private String catalogSubtitle() {
        long updatedAt = TemplateStore.lastUpdatedAtMs(this);
        int customCount = TemplateStore.listCustomSources(this).size();
        if (customCount > 0) {
            String timePart = updatedAt > 0L ? formatTime(updatedAt) : I18n.t(S.tpl_subtitle_seed_short);
            return I18n.p(S.tpl_subtitle_with_custom_one, S.tpl_subtitle_with_custom_other,
                customCount, customCount, timePart);
        }
        if (updatedAt > 0L) {
            return I18n.t(S.tpl_subtitle_updated, formatTime(updatedAt));
        }
        return I18n.t(S.tpl_subtitle_bundled);
    }

    private void render() {
        page.setSubtitle(catalogSubtitle());
        page.col.removeAllViews();

        List<TemplateLogic.TemplateSpec> official = new ArrayList<>(TemplateStore.listOfficialPresets(this));
        official.add(BuiltinTemplates.buildMinimal());
        List<TemplateSourceLogic.TemplateSourceSpec> customSources = TemplateStore.listCustomSources(this);
        String currentSys = NixStoreRepo.currentSystem();

        FormBuilder fb = FormBuilder.into(this, p, page.col);
        fb.section(I18n.t(S.tpl_sec_official_n, official.size()), card -> {
            for (TemplateLogic.TemplateSpec spec : official) {
                card.custom(buildPresetRow(spec, currentSys));
            }
        });

        for (TemplateSourceLogic.TemplateSourceSpec src : customSources) {
            List<TemplateLogic.TemplateSpec> srcPresets = TemplateStore.listCustomSourcePresets(this, src);
            fb.section(I18n.t(S.tpl_sec_custom_n, src.name, srcPresets.size()), card -> {
                if (srcPresets.isEmpty()) {
                    card.nav(I18n.t(S.tpl_src_empty_title), I18n.t(S.tpl_src_empty_sub, src.url),
                        () -> refreshSingleSource(src, null));
                } else {
                    for (TemplateLogic.TemplateSpec spec : srcPresets) {
                        card.custom(buildPresetRow(spec, currentSys));
                    }
                }
            });
        }

        fb.footer(I18n.t(S.tpl_footer_note));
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
        if (!spec.official) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_third_party),
                amberBg(), amberFg(), 0, 20, 10.5f, 999f));
            if (!spec.supportsSystem(currentSys)) {
                titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_unsupported_arch),
                    p.dangerSoft, p.danger, 0, 20, 10.5f, 999f), UiKit.lpWrap(this, 4, 0, 0, 0));
            }
        } else if (!spec.supportsSystem(currentSys)) {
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
        if (spec.official) {
            metaRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        } else {
            String srcName = (spec.sourceName != null && !spec.sourceName.isEmpty()) ? spec.sourceName : spec.sourceId;
            metaRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_third_party_source, srcName),
                amberBg(), amberFg(), 0, 22, 11f, 999f));
        }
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

        if (!spec.official) {
            TemplateSourceLogic.PresetRiskSummary risk = TemplateSourceLogic.inspectRisks(spec);
            String warnText = risk.hasSensitiveItems()
                ? I18n.t(S.tpl_detail_tp_sensitive_warn, formatRiskFlags(risk))
                : I18n.t(S.tpl_detail_tp_warn);
            TextView warnTv = UiKit.text(this, warnText, 12f, amberFg(), UiKit.SANS_MED);
            warnTv.setLineSpacing(dp(2), 1f);
            warnTv.setBackground(UiKit.roundRect(this, amberBg(), 10f));
            warnTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(warnTv, UiKit.lpMatchWrap(this, 10, 0));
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

        /* Explicit env vars & args preview for third-party presets */
        if (!spec.official) {
            TemplateSourceLogic.PresetRiskSummary risk = TemplateSourceLogic.inspectRisks(spec);
            if (risk.hasExtraEnvOrArgs()) {
                StringBuilder ea = new StringBuilder();
                for (String line : risk.extraEnvLines) {
                    if (ea.length() > 0) ea.append('\n');
                    ea.append("env: ").append(line);
                }
                for (String entry : risk.extraArgsEntries) {
                    if (ea.length() > 0) ea.append('\n');
                    ea.append("args: ").append(entry);
                }
                addDetailBlock(body, I18n.t(S.tapply_tp_sec_env_args), 10, ea.toString(), p.textSecondary, true);
            }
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

    private String formatRiskFlags(TemplateSourceLogic.PresetRiskSummary risk) {
        List<String> flags = new ArrayList<>();
        if (risk.hasCustomApps()) flags.add(I18n.t(S.tpl_risk_flag_custom_apps));
        if (risk.hasExtraEnvOrArgs()) flags.add(I18n.t(S.tpl_risk_flag_env_args));
        if (risk.hasUnfreePackages()) flags.add(I18n.t(S.tpl_risk_flag_unfree));
        if (risk.hasCustomSourcePackages()) flags.add(I18n.t(S.tpl_risk_flag_custom_sources));
        if (risk.hasStrippedDangerousEnvKeys()) flags.add(I18n.t(S.tpl_risk_flag_blocked_env));
        return String.join(" · ", flags);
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

    /* ======================== TEMPLATE SOURCES MANAGER ======================== */

    private void showSourcesDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        final UiKit.StyledDialog[] dlgRef = { null };

        /* Built-in official source */
        TextView offHdr = UiKit.text(this, I18n.t(S.tpl_src_sec_official), 12.5f, p.textSecondary, UiKit.SANS_MED);
        offHdr.setPadding(dp(2), 0, dp(2), dp(6));
        body.addView(offHdr);

        TemplateSourceLogic.TemplateSourceSpec official = TemplateSourceLogic.officialSource();
        long offUpdated = TemplateStore.sourceLastUpdatedAtMs(this, official.id);
        int offCount = TemplateStore.listOfficialPresets(this).size();
        String offMeta = I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, offCount, offCount)
            + " · " + (offUpdated > 0L ? I18n.t(S.tpl_src_updated_at, formatTime(offUpdated))
                : I18n.t(S.tpl_subtitle_seed_short));

        LinearLayout offCard = UiKit.groupedCard(this, p);
        offCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        offCard.addView(buildSourceRow(official, offMeta, true, () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            refreshSingleSource(official, this::showSourcesDialog);
        }, null));
        body.addView(offCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Custom third-party sources */
        List<TemplateSourceLogic.TemplateSourceSpec> customSources = TemplateStore.listCustomSources(this);
        TextView custHdr = UiKit.text(this,
            I18n.t(S.tpl_src_sec_custom_n, customSources.size(), TemplateSourceLogic.MAX_CUSTOM_SOURCES),
            12.5f, p.textSecondary, UiKit.SANS_MED);
        custHdr.setPadding(dp(2), dp(14), dp(2), dp(6));
        body.addView(custHdr);

        LinearLayout custCard = UiKit.groupedCard(this, p);
        custCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        if (customSources.isEmpty()) {
            TextView emptyTv = UiKit.text(this, I18n.t(S.tpl_src_none_hint), 13f, p.textTertiary, UiKit.SANS);
            emptyTv.setLineSpacing(dp(2), 1f);
            emptyTv.setPadding(dp(14), dp(12), dp(14), dp(12));
            custCard.addView(emptyTv);
        } else {
            for (int i = 0; i < customSources.size(); i++) {
                if (i > 0) custCard.addView(UiKit.hairline(this, p, 14));
                TemplateSourceLogic.TemplateSourceSpec src = customSources.get(i);
                int cnt = TemplateStore.listCustomSourcePresets(this, src).size();
                long upd = TemplateStore.sourceLastUpdatedAtMs(this, src.id);
                String meta = (upd > 0L)
                    ? (I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, cnt, cnt)
                        + " · " + I18n.t(S.tpl_src_updated_at, formatTime(upd)))
                    : I18n.t(S.tpl_src_not_cached);
                custCard.addView(buildSourceRow(src, meta, false,
                    () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        refreshSingleSource(src, this::showSourcesDialog);
                    },
                    () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        confirmDeleteSource(src);
                    }));
            }
        }
        body.addView(custCard, UiKit.lpMatchWrap(this, 0, 0));

        TextView secNote = UiKit.text(this, I18n.t(S.tpl_src_add_security_note), 11.5f, p.textTertiary, UiKit.SANS);
        secNote.setLineSpacing(dp(2), 1f);
        secNote.setPadding(dp(2), dp(10), dp(2), 0);
        body.addView(secNote);

        ScrollView sv = UiKit.cappedScrollView(this, 0.58f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_src_manage_title), sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (customSources.size() < TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            sd.addPrimaryAction(p, I18n.t(S.tpl_src_add_btn), () -> {
                sd.dismiss();
                showAddSourceDialog();
            });
        }
        sd.show();
    }

    private View buildSourceRow(TemplateSourceLogic.TemplateSourceSpec src, String metaLine,
                                boolean official, Runnable onRefresh, Runnable onDelete) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(10), dp(10));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView nameTv = UiKit.text(this, src.name, 14f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.setMarginEnd(dp(6));
        head.addView(nameTv, nlp);
        head.addView(UiKit.pill(this, I18n.t(official ? S.tpl_badge_official : S.tpl_badge_third_party),
            official ? p.accentSoft : amberBg(), official ? p.accentText : amberFg(), 0, 18, 10f, 999f));
        texts.addView(head, UiKit.lpMatchWrap(this, 0, 0));

        TextView urlTv = UiKit.text(this, src.url, 11.5f, p.textSecondary, Typeface.MONOSPACE);
        urlTv.setPadding(0, dp(3), 0, 0);
        texts.addView(urlTv);

        TextView metaTv = UiKit.text(this, metaLine, 11.5f, p.textTertiary, UiKit.SANS);
        metaTv.setPadding(0, dp(2), 0, 0);
        texts.addView(metaTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(6));
        row.addView(texts, tlp);

        if (official) {
            ImageView refBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textSecondary, I18n.t(S.tpl_src_act_refresh));
            refBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            refBtn.setPadding(dp(7), dp(7), dp(7), dp(7));
            refBtn.setOnClickListener(v -> { if (onRefresh != null) onRefresh.run(); });
            row.addView(refBtn);
        } else {
            ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
            dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            dots.setPadding(dp(7), dp(7), dp(7), dp(7));
            View.OnClickListener openMenu = anchor -> {
                PopupMenu pm = new PopupMenu(this, anchor);
                pm.getMenu().add(0, 1, 0, I18n.t(S.tpl_src_act_refresh));
                pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
                pm.setOnMenuItemClickListener(item -> {
                    if (item.getItemId() == 1 && onRefresh != null) onRefresh.run();
                    else if (item.getItemId() == 2 && onDelete != null) onDelete.run();
                    return true;
                });
                pm.show();
            };
            dots.setOnClickListener(openMenu);
            row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> openMenu.onClick(dots));
            row.addView(dots);
        }
        return row;
    }

    private void showAddSourceDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.tpl_src_field_name),
            I18n.t(S.tpl_src_field_name_hint), "", false);
        box.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.InputField urlField = UiKit.inputField(this, p, I18n.t(S.tpl_src_field_url),
            I18n.t(S.tpl_src_field_url_hint), "", false);
        urlField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlField.setMonospace();
        box.addView(urlField.root, UiKit.lpMatchWrap(this, 10, 0));

        TextView note = UiKit.text(this, I18n.t(S.tpl_src_add_security_note), 12f, p.textTertiary, UiKit.SANS);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(2), dp(10), dp(2), 0);
        box.addView(note);

        ScrollView sv = UiKit.cappedScrollView(this, 0.58f);
        sv.addView(box);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_src_add_title), sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.tpl_src_add_fetch_btn), () -> {
            String rawUrl = urlField.getText();
            String normUrl = TemplateSourceLogic.normalizeCatalogUrl(rawUrl);
            if (normUrl.isEmpty()) {
                urlField.setError(I18n.t(S.tpl_src_err_url_invalid));
                return;
            }
            List<TemplateSourceLogic.TemplateSourceSpec> existing = TemplateStore.listCustomSources(this);
            if (existing.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
                urlField.setError(I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
                return;
            }
            boolean dup = TemplateLogic.CATALOG_URL.equals(normUrl);
            for (TemplateSourceLogic.TemplateSourceSpec s : existing) {
                if (normUrl.equals(s.url)) { dup = true; break; }
            }
            if (dup) {
                urlField.setError(I18n.t(S.tpl_src_err_duplicate_url));
                return;
            }
            String rawName = nameField.getTrimmed();
            sd.dismiss();

            Context app = getApplicationContext();
            AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_src_adding_title),
                I18n.t(S.tpl_src_adding_msg, normUrl), true, I18n.t(S.tpl_src_add_failed),
                (cancel, progress) -> TemplateStore.fetchAndAddCustomSource(app, rawName, rawUrl, cancel),
                added -> {
                    render();
                    Toast.makeText(this, I18n.p(S.tpl_src_added_toast_one, S.tpl_src_added_toast_other,
                        added.refresh.count, added.source.name, added.refresh.count), Toast.LENGTH_LONG).show();
                },
                () -> {},
                e -> {
                    String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_src_add_failed), msg,
                        I18n.t(S.common_ok), false, null);
                });
        });
        sd.show();
    }

    private void confirmDeleteSource(TemplateSourceLogic.TemplateSourceSpec src) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_src_del_title, src.name),
            I18n.t(S.tpl_src_del_msg, src.url), I18n.t(S.common_delete), true, () -> {
                TemplateStore.removeCustomSource(this, src.id);
                render();
                Toast.makeText(this, I18n.t(S.tpl_src_deleted_toast, src.name), Toast.LENGTH_SHORT).show();
            });
    }

    /* ======================== CATALOG REFRESH ======================== */

    private void refreshSingleSource(TemplateSourceLogic.TemplateSourceSpec src, Runnable onDone) {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_refreshing_title),
            I18n.t(S.tpl_refreshing_source, src.name), true, I18n.t(S.tpl_refresh_failed),
            (cancel, progress) -> {
                TemplateStore.RefreshResult res = TemplateStore.refreshSource(app, src, cancel);
                if (src.isOfficial()) AppCompatStore.refreshBestEffort(app, cancel);
                return res;
            },
            res -> {
                render();
                Toast.makeText(this, res.notModified
                    ? I18n.t(S.tpl_src_refresh_up_to_date, src.name)
                    : I18n.p(S.tpl_src_refresh_updated_one, S.tpl_src_refresh_updated_other,
                        res.count, src.name, res.count), Toast.LENGTH_SHORT).show();
                if (onDone != null) onDone.run();
            },
            () -> {},
            e -> {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_refresh_failed), msg,
                    I18n.t(S.common_ok), false, null);
            });
    }

    private void refreshCatalog() {
        List<TemplateSourceLogic.TemplateSourceSpec> customSources = TemplateStore.listCustomSources(this);
        Context app = getApplicationContext();
        if (customSources.isEmpty()) {
            AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_refreshing_title),
                I18n.t(S.tpl_refreshing_msg), true, I18n.t(S.tpl_refresh_failed),
                (cancel, progress) -> {
                    TemplateStore.RefreshResult res = TemplateStore.refreshCatalog(app, cancel);
                    AppCompatStore.refreshBestEffort(app, cancel);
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
            return;
        }

        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_refreshing_title),
            I18n.t(S.tpl_refreshing_msg), true, I18n.t(S.tpl_refresh_failed),
            (cancel, progress) -> {
                TemplateStore.AllRefreshResult res = TemplateStore.refreshAllSources(app, cancel,
                    srcName -> progress.onStage(I18n.t(S.tpl_refreshing_source, srcName), 0));
                AppCompatStore.refreshBestEffort(app, cancel);
                return res;
            },
            res -> {
                render();
                if (res.failedSources == 0) {
                    if (res.updatedSources == 0) {
                        Toast.makeText(this, I18n.t(S.tpl_refresh_all_up_to_date), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, I18n.t(S.tpl_refresh_all_updated,
                            res.updatedSources, res.totalUpdatedPresets), Toast.LENGTH_SHORT).show();
                    }
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (TemplateStore.SourceRefreshOutcome o : res.outcomes) {
                        if (sb.length() > 0) sb.append('\n');
                        if (!o.success) {
                            sb.append("• ").append(o.source.name).append(": ").append(o.error);
                        } else if (o.notModified) {
                            sb.append("• ").append(o.source.name).append(": ")
                                .append(I18n.t(S.tpl_src_status_up_to_date));
                        } else {
                            sb.append("• ").append(o.source.name).append(": ")
                                .append(I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, o.count, o.count));
                        }
                    }
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_refresh_partial_title), sb.toString(),
                        I18n.t(S.common_ok), false, null);
                }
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
