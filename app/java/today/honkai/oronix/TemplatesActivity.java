package today.honkai.oronix;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Dedicated sub-page for browsing, editing, importing, syncing, exporting, and applying install templates. */
public final class TemplatesActivity extends Activity {
    private static final int REQ_IMPORT_SAF = 501;
    private static final int REQ_EXPORT_SAF = 502;

    private UiKit.Palette p;
    private int i18nVer;
    private UiKit.SubPage page;
    private TemplateLogic.TemplateSpec pendingExportSpec;
    private Distro.CancelToken activeCancel;
    private UiKit.ProgressDialog activeProgress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);

        page = UiKit.subPageScaffold(this, p, I18n.t(S.tpl_title),
            I18n.t(S.tpl_subtitle), false);

        ImageView importBtn = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, I18n.t(S.tpl_import_btn));
        importBtn.setOnClickListener(v -> showImportChooser());
        ImageView addBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.tpl_new_btn));
        addBtn.setOnClickListener(v -> showEditDialog(null));
        page.rightActions.addView(importBtn);
        page.rightActions.addView(addBtn, UiKit.lpWrap(this, 2, 0, 0, 0));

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

    private void render() {
        page.col.removeAllViews();

        /* Top quick action buttons */
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout newBtn = UiKit.tonalButton(this, I18n.t(S.tpl_new_btn), R.drawable.ic_add,
            p.accentSoft, p.accentText, p.accentPressed);
        newBtn.setOnClickListener(v -> showEditDialog(null));
        LinearLayout impBtn = UiKit.tonalButton(this, I18n.t(S.tpl_import_btn), R.drawable.ic_download,
            p.surface, p.textPrimary, p.surfacePressed);
        impBtn.setOnClickListener(v -> showImportChooser());

        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.setMarginStart(dp(10));
        quickRow.addView(newBtn, b1);
        quickRow.addView(impBtn, b2);
        page.col.addView(quickRow, UiKit.lpMatchWrap(this, 4, 4));

        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        List<TemplateLogic.TemplateSpec> builtins = new ArrayList<>();
        List<TemplateLogic.TemplateSpec> locals = new ArrayList<>();
        List<TemplateLogic.TemplateSpec> remotes = new ArrayList<>();
        for (TemplateLogic.TemplateSpec s : all) {
            if (s.builtin) builtins.add(s);
            else if (s.isRemote()) remotes.add(s);
            else locals.add(s);
        }

        /* 1. Built-in templates */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.tpl_sec_builtin_n, builtins.size())));
        LinearLayout builtCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < builtins.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            builtCard.addView(buildTemplateRow(builtins.get(i)));
        }
        page.col.addView(builtCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2. Local custom templates */
        page.col.addView(UiKit.sectionHeader(this, p,
            locals.isEmpty() ? I18n.t(S.tpl_sec_local) : I18n.t(S.tpl_sec_local_n, locals.size())));
        LinearLayout localCard = UiKit.groupedCard(this, p);
        if (locals.isEmpty()) {
            localCard.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_empty_local),
                I18n.t(S.tpl_empty_local_sub),
                UiKit.chevron(this, p), v -> showEditDialog(null)));
        } else {
            for (int i = 0; i < locals.size(); i++) {
                if (i > 0) localCard.addView(UiKit.hairline(this, p, 18));
                localCard.addView(buildTemplateRow(locals.get(i)));
            }
        }
        page.col.addView(localCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Remote templates */
        page.col.addView(UiKit.sectionHeader(this, p,
            remotes.isEmpty() ? I18n.t(S.tpl_sec_remote) : I18n.t(S.tpl_sec_remote_n, remotes.size())));
        LinearLayout remoteCard = UiKit.groupedCard(this, p);
        if (remotes.isEmpty()) {
            remoteCard.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_empty_remote),
                I18n.t(S.tpl_empty_remote_sub),
                UiKit.chevron(this, p), v -> showRemoteImportDialog()));
        } else {
            for (int i = 0; i < remotes.size(); i++) {
                if (i > 0) remoteCard.addView(UiKit.hairline(this, p, 18));
                remoteCard.addView(buildTemplateRow(remotes.get(i)));
            }
        }
        page.col.addView(remoteCard, UiKit.lpMatchWrap(this, 0, 0));

        TextView note = UiKit.text(this, I18n.t(S.tpl_footer_note), 12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(14), dp(4), dp(8));
        page.col.addView(note);
    }

    private View buildTemplateRow(TemplateLogic.TemplateSpec spec) {
        StringBuilder sub = new StringBuilder();
        sub.append(formatPackageSummary(spec));
        if (spec.isRemote()) {
            sub.append('\n').append(shortenUrl(spec.remoteUrl));
            if (spec.updatedAtMs > 0) sub.append(I18n.t(S.tpl_synced_at, formatTime(spec.updatedAtMs)));
        } else if (!spec.description.isEmpty()) {
            sub.append('\n').append(spec.description);
        }

        View trailing;
        if (spec.isRemote()) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.CENTER_VERTICAL);
            ImageView syncBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.accentText, I18n.t(S.tpl_sync_cd));
            syncBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
            syncBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
            syncBtn.setOnClickListener(v -> syncRemote(spec));
            box.addView(syncBtn);
            box.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 2, 0, 0, 0));
            trailing = box;
        } else {
            trailing = UiKit.chevron(this, p);
        }

        if (!spec.builtin) {
            return UiKit.settingsRow(this, p, spec.name, sub.toString(), trailing, v -> showTemplateDetail(spec));
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(18), dp(12), dp(16), dp(12));
        row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> showTemplateDetail(spec));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, spec.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginEnd(dp(8));
        titleRow.addView(titleTv, titleLp);
        titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official), p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        texts.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, sub.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(3), 0, 0);
        texts.addView(subTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(12));
        row.addView(texts, tlp);
        row.addView(trailing);
        return row;
    }

    /* ======================== TEMPLATE DETAIL & ACTIONS ======================== */

    private void showTemplateDetail(TemplateLogic.TemplateSpec spec) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        /* Source & meta badges */
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        String srcLabel = I18n.t(spec.builtin ? S.tpl_badge_official : (spec.isRemote() ? S.tpl_badge_remote : S.tpl_badge_local));
        metaRow.addView(UiKit.pill(this, srcLabel, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        int pkgN = spec.packages.size();
        metaRow.addView(UiKit.pill(this, I18n.p(S.tpl_pkg_count_one, S.tpl_pkg_count_other, pkgN, pkgN), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
            UiKit.lpWrap(this, 6, 0, 0, 0));
        if (!spec.author.isEmpty()) {
            metaRow.addView(UiKit.pill(this, spec.author, p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        body.addView(metaRow);

        if (!spec.description.isEmpty()) {
            TextView desc = UiKit.text(this, spec.description, 13.5f, p.textSecondary, UiKit.SANS);
            desc.setPadding(dp(2), dp(10), dp(2), 0);
            body.addView(desc);
        }

        if (spec.isRemote()) {
            String remoteInfo = I18n.t(S.tpl_remote_origin, spec.remoteUrl)
                + (!spec.remoteEntryPath.isEmpty() ? ("\n" + I18n.t(S.tpl_remote_entry, spec.remoteEntryPath)) : "")
                + (spec.updatedAtMs > 0 ? ("\n" + I18n.t(S.tpl_remote_last_sync, formatTime(spec.updatedAtMs))) : "");
            TextView rtv = UiKit.text(this, remoteInfo, 11.5f, p.textTertiary, Typeface.MONOSPACE);
            rtv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            rtv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(rtv, UiKit.lpMatchWrap(this, 10, 0));
        }

        /* Package list */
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
                sb.append("• ");
                if (!NixStoreLogic.DEFAULT_SOURCE_ID.equals(pkg.sourceId)) {
                    sb.append(pkg.sourceId).append('#');
                }
                sb.append(pkg.attr);
                if (pkg.allowUnfree) sb.append(" [unfree]");
                if (!pkg.systems.isEmpty()) sb.append(" [").append(String.join(",", pkg.systems)).append(']');
            }
            TextView ptv = UiKit.text(this, sb.toString(), 12f, p.textPrimary, Typeface.MONOSPACE);
            ptv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            ptv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(ptv, UiKit.lpMatchWrap(this, 0, 0));
        }

        if (!spec.sources.isEmpty() || !spec.extraCaches.isEmpty()) {
            TextView sh = UiKit.text(this, I18n.t(S.tpl_sec_custom_sources_caches), 12.5f, p.textSecondary, UiKit.SANS_MED);
            sh.setPadding(dp(2), dp(10), dp(2), dp(6));
            body.addView(sh);
            StringBuilder sb = new StringBuilder();
            for (TemplateLogic.TemplateSource s : spec.sources) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(I18n.t(S.tpl_source_line, s.id, s.flakeUrl));
            }
            for (TemplateLogic.TemplateCache c : spec.extraCaches) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(I18n.t(S.tpl_cache_line, c.url, c.publicKey));
            }
            TextView stv = UiKit.text(this, sb.toString(), 11.5f, p.textSecondary, Typeface.MONOSPACE);
            stv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            stv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(stv, UiKit.lpMatchWrap(this, 0, 0));
        }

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

        /* Action menu card */
        LinearLayout actions = UiKit.groupedCard(this, p);
        actions.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_btn_create_instance),
            I18n.t(S.tpl_btn_create_instance_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(CreateInstanceActivity.intentWithTemplate(this, spec.id));
            }));
        boolean firstAct = false;

        if (spec.hasAnythingToApply()) {
            if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_apply),
                I18n.t(S.tpl_act_apply_sub),
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    pickInstanceAndApply(spec);
                }));
            firstAct = false;
        }
        if (spec.isRemote()) {
            if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_sync_now),
                I18n.t(S.tpl_act_sync_now_sub),
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    syncRemote(spec);
                }));
            firstAct = false;
        }
        if (!spec.builtin && !spec.isRemote()) {
            if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_edit),
                I18n.t(S.tpl_act_edit_sub),
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    showEditDialog(spec);
                }));
            firstAct = false;
        }
        if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
        actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_dup),
            I18n.t(spec.builtin ? S.tpl_act_dup_builtin_sub : S.tpl_act_dup_local_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                promptDuplicate(spec);
            }));

        actions.addView(UiKit.hairline(this, p, 16));
        actions.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_act_export),
            I18n.t(S.tpl_act_export_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showExportChooser(spec);
            }));

        if (!spec.builtin) {
            actions.addView(UiKit.hairline(this, p, 16));
            LinearLayout delRow = UiKit.settingsRow(this, p, I18n.t(S.tpl_act_delete),
                I18n.t(S.tpl_act_delete_sub), null, v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_del_title, spec.name),
                        I18n.t(S.tpl_del_msg),
                        I18n.t(S.common_delete), true, () -> {
                            TemplateStore.delete(this, spec.id);
                            Toast.makeText(this, I18n.t(S.tpl_deleted), Toast.LENGTH_SHORT).show();
                            render();
                        });
                });
            ((TextView) ((LinearLayout) delRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            actions.addView(delRow);
        }

        body.addView(actions, UiKit.lpMatchWrap(this, 14, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.64f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_close), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void pickInstanceAndApply(TemplateLogic.TemplateSpec spec) {
        List<Instance> instances = InstanceStore.list(this);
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

    private void promptDuplicate(TemplateLogic.TemplateSpec src) {
        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.tpl_dup_name_label), I18n.t(S.tpl_dup_name_hint),
            I18n.t(S.tpl_copy_suffix, src.name), false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_act_dup), nameField.root);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.tpl_dup_create_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError(I18n.t(S.tpl_err_name_empty));
                return;
            }
            try {
                TemplateStore.duplicate(this, src, name);
                sd.dismiss();
                Toast.makeText(this, I18n.t(S.tpl_dup_created, name), Toast.LENGTH_SHORT).show();
                render();
            } catch (Throwable t) {
                nameField.setError(t.getMessage());
            }
        });
        sd.show();
    }

    /* ======================== CREATE / EDIT LOCAL TEMPLATE ======================== */

    private void showEditDialog(TemplateLogic.TemplateSpec editing) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.tpl_field_name), I18n.t(S.tpl_field_name_hint),
            editing != null ? editing.name : "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField descField = UiKit.inputField(this, p, I18n.t(S.tpl_field_desc), I18n.t(S.tpl_field_desc_hint),
            editing != null ? editing.description : "", false);
        body.addView(descField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField authorField = UiKit.inputField(this, p, I18n.t(S.tpl_field_author), I18n.t(S.tpl_field_author_hint),
            editing != null ? editing.author : "", false);
        body.addView(authorField.root, UiKit.lpMatchWrap(this, 0, 10));

        StringBuilder pkgInit = new StringBuilder();
        Map<String, TemplateLogic.TemplatePkg> existingPkgMap = new HashMap<>();
        if (editing != null) {
            for (TemplateLogic.TemplatePkg pk : editing.packages) {
                existingPkgMap.put(pk.sourceId + "#" + pk.attr, pk);
                if (pkgInit.length() > 0) pkgInit.append('\n');
                if (!NixStoreLogic.DEFAULT_SOURCE_ID.equals(pk.sourceId)) pkgInit.append(pk.sourceId).append('#');
                pkgInit.append(pk.attr);
                if (pk.allowUnfree) pkgInit.append(" [unfree]");
            }
        }
        UiKit.InputField pkgsField = UiKit.inputField(this, p, I18n.t(S.tpl_field_pkgs),
            "kdePackages.dolphin\nripgrep\nqrzbing-nur-packages#wechat [unfree]",
            pkgInit.toString(), true);
        pkgsField.setMonospace();
        body.addView(pkgsField.root, UiKit.lpMatchWrap(this, 0, 4));

        TextView pkgHint = UiKit.text(this, I18n.t(S.tpl_field_pkgs_hint),
            11.5f, p.textTertiary, UiKit.SANS);
        pkgHint.setPadding(dp(2), 0, dp(2), dp(10));
        body.addView(pkgHint);

        UiKit.InputField langField = UiKit.inputField(this, p, I18n.t(S.tpl_field_lang),
            I18n.t(S.tpl_field_lang_hint), editing != null ? editing.lang : "", false);
        langField.setMonospace();
        body.addView(langField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField userField = UiKit.inputField(this, p, I18n.t(S.tpl_field_user),
            I18n.t(S.tpl_field_user_hint),
            editing == null ? "" : (Boolean.TRUE.equals(editing.fakeRoot) ? "root" : editing.username), false);
        userField.setMonospace();
        body.addView(userField.root, UiKit.lpMatchWrap(this, 0, 10));

        final Boolean[] zinkVal = { editing != null ? editing.zink : null };
        final Boolean[] glycinVal = { editing != null ? editing.compatGlycin : null };
        final Boolean[] sandboxVal = { editing != null ? editing.compatSandbox : null };

        LinearLayout togglesCard = UiKit.groupedCard(this, p);
        togglesCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        Runnable[] rebuildToggles = new Runnable[1];
        rebuildToggles[0] = () -> {
            togglesCard.removeAllViews();
            String[] triLabels = { I18n.t(S.tpl_tri_inherit), I18n.t(S.tapply_desc_on), I18n.t(S.tapply_desc_off) };
            togglesCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.tpl_toggle_zink), triLabels, triIdx(zinkVal[0]), idx -> {
                zinkVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
            togglesCard.addView(UiKit.hairline(this, p, 14));
            togglesCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.tpl_toggle_glycin), triLabels, triIdx(glycinVal[0]), idx -> {
                glycinVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
            togglesCard.addView(UiKit.hairline(this, p, 14));
            togglesCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.tpl_toggle_sandbox), triLabels, triIdx(sandboxVal[0]), idx -> {
                sandboxVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
        };
        rebuildToggles[0].run();
        body.addView(togglesCard, UiKit.lpMatchWrap(this, 0, 4));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(editing != null ? S.tpl_act_edit : S.tpl_new_btn), sv);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.common_save), p.accentSoft, p.accentText, p.accentPressed, () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError(I18n.t(S.tpl_err_name_empty));
                return;
            }
            String langRaw = langField.getTrimmed();
            String lang = DesktopLogic.sanitizeLang(langRaw);
            if (!langRaw.isEmpty() && lang.isEmpty()) {
                langField.setError(I18n.t(S.tpl_err_lang_invalid));
                return;
            }
            String userRaw = userField.getTrimmed();
            Boolean fakeRoot = null;
            String username = "";
            if ("root".equalsIgnoreCase(userRaw)) {
                fakeRoot = Boolean.TRUE;
            } else if (!userRaw.isEmpty()) {
                String cleanU = DesktopLogic.sanitizeUsername(userRaw);
                if (cleanU.isEmpty()) {
                    userField.setError(I18n.t(S.tpl_err_user_invalid));
                    return;
                }
                fakeRoot = Boolean.FALSE;
                username = cleanU;
            }

            List<TemplateLogic.TemplatePkg> parsedPkgs = new ArrayList<>();
            java.util.Set<String> seenPkgs = new java.util.HashSet<>();
            String rawPkgs = pkgsField.getText();
            for (String rawLine : rawPkgs.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                boolean unfree = false;
                if (line.endsWith("[unfree]")) {
                    unfree = true;
                    line = line.substring(0, line.length() - 8).trim();
                }
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                String attr = line;
                int hash = line.indexOf('#');
                if (hash > 0 && hash + 1 < line.length()) {
                    sid = line.substring(0, hash).trim();
                    attr = line.substring(hash + 1).trim();
                }
                if (!NixStoreLogic.isValidSourceId(sid)) {
                    pkgsField.setError(I18n.t(S.tpl_err_source_id, sid));
                    return;
                }
                TemplateLogic.TemplatePkg prev = existingPkgMap.get(sid + "#" + NixStoreLogic.stripSystemAttrPrefix(attr));
                TemplateLogic.TemplatePkg pkg = new TemplateLogic.TemplatePkg(
                    sid, attr, unfree, prev != null && prev.allowLocalBuild, prev != null ? prev.systems : null);
                if (!pkg.isValid()) {
                    pkgsField.setError(I18n.t(S.tpl_err_pkg_attr, attr));
                    return;
                }
                if (seenPkgs.add(pkg.sourceId + "#" + pkg.attr)) parsedPkgs.add(pkg);
            }

            TemplateLogic.TemplateSpec next = new TemplateLogic.TemplateSpec();
            next.id = editing != null ? editing.id : TemplateStore.uniqueId(this, name);
            next.name = name;
            next.description = descField.getTrimmed();
            next.author = authorField.getTrimmed();
            next.updatedAtMs = System.currentTimeMillis();
            next.packages.addAll(parsedPkgs);
            if (editing != null) {
                next.sources.addAll(editing.sources);
                next.extraCaches.addAll(editing.extraCaches);
                next.shell = editing.shell;
                next.scale120 = editing.scale120;
                next.appOverrides.putAll(editing.appOverrides);
                next.customApps.addAll(editing.customApps);
            }
            next.lang = lang;
            next.fakeRoot = fakeRoot;
            next.username = username;
            next.zink = zinkVal[0];
            next.compatGlycin = glycinVal[0];
            next.compatSandbox = sandboxVal[0];

            try {
                TemplateStore.save(this, next);
                sd.dismiss();
                Toast.makeText(this, I18n.t(S.tpl_saved, next.name), Toast.LENGTH_SHORT).show();
                render();
            } catch (Throwable t) {
                Toast.makeText(this, I18n.t(S.tpl_err_save, t.getMessage()), Toast.LENGTH_LONG).show();
            }
        });
        sd.show();
    }

    private static int triIdx(Boolean v) {
        return v == null ? 0 : (v ? 1 : 2);
    }

    private static Boolean idxToTri(int idx) {
        if (idx == 1) return Boolean.TRUE;
        if (idx == 2) return Boolean.FALSE;
        return null;
    }

    /* ======================== IMPORT & REMOTE SYNC ======================== */

    private void showImportChooser() {
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_imp_remote),
            I18n.t(S.tpl_imp_remote_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showRemoteImportDialog();
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_imp_file),
            I18n.t(S.tpl_imp_file_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openImportFilePicker();
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_imp_paste),
            I18n.t(S.tpl_imp_paste_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showPasteJsonDialog();
            }));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_imp_title), card);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void showRemoteImportDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField urlField = UiKit.inputField(this, p, I18n.t(S.tpl_remote_url_label),
            I18n.t(S.tpl_remote_url_hint), "", false);
        urlField.setMonospace();
        box.addView(urlField.root, UiKit.lpMatchWrap(this, 0, 8));

        String proxy = Distro.getProxy(this);
        String gh = Distro.getGithubMirror(this);
        TextView tip = UiKit.text(this,
            I18n.t(S.tpl_remote_tip,
                proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
                gh.isEmpty() ? I18n.t(S.tpl_remote_direct) : gh),
            12f, p.textSecondary, UiKit.SANS);
        tip.setLineSpacing(dp(2), 1f);
        box.addView(tip);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_remote_import_title), box);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.tpl_remote_fetch_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
            String raw = urlField.getTrimmed();
            if (TemplateLogic.resolveRemoteUrl(raw, Distro.getGithubMirror(this)) == null) {
                urlField.setError(I18n.t(S.tpl_remote_url_err));
                return;
            }
            sd.dismiss();
            fetchAndImportRemote(raw);
        });
        sd.show();
    }

    private void fetchAndImportRemote(String rawUrl) {
        if (activeCancel != null) activeCancel.cancel();
        Distro.CancelToken cancel = new Distro.CancelToken();
        activeCancel = cancel;
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.tpl_fetching_title),
            I18n.t(S.tpl_fetching_msg), cancel::cancel);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                TemplateStore.FetchResult res = TemplateStore.fetchRemoteTemplates(
                    getApplicationContext(), rawUrl, null, null, cancel);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    if (res.templates.size() == 1) {
                        saveImportedTemplates(res.templates);
                    } else {
                        showMultiTemplateImportPicker(res.templates);
                    }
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
                        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_remote_import_failed), msg, I18n.t(S.common_ok), false, null);
                    }
                });
            }
        }, "FetchRemoteTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showMultiTemplateImportPicker(List<TemplateLogic.TemplateSpec> list) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(UiKit.text(this, I18n.t(S.tpl_multi_found, list.size()),
            13f, p.textSecondary, UiKit.SANS));

        List<CheckBox> boxes = new ArrayList<>(list.size());
        for (TemplateLogic.TemplateSpec s : list) {
            CheckBox cb = new CheckBox(this);
            int pn = s.packages.size();
            String entrySuffix = !s.remoteEntryPath.isEmpty() ? (" · " + MirrorLogic.baseName(s.remoteEntryPath)) : "";
            cb.setText(I18n.p(S.tpl_multi_item_pkg_one, S.tpl_multi_item_pkg_other, pn, s.name, pn, entrySuffix));
            cb.setTextColor(p.textPrimary);
            cb.setTextSize(13.5f);
            cb.setChecked(true);
            body.addView(cb, UiKit.lpMatchWrap(this, 6, 0));
            boxes.add(cb);
        }

        ScrollView sv = UiKit.cappedScrollView(this, 0.52f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_multi_title), sv);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.tpl_import_selected), p.accentSoft, p.accentText, p.accentPressed, () -> {
            List<TemplateLogic.TemplateSpec> chosen = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                if (boxes.get(i).isChecked()) chosen.add(list.get(i));
            }
            if (chosen.isEmpty()) {
                Toast.makeText(this, I18n.t(S.tpl_err_select_one), Toast.LENGTH_SHORT).show();
                return;
            }
            sd.dismiss();
            saveImportedTemplates(chosen);
        });
        sd.show();
    }

    private void saveImportedTemplates(List<TemplateLogic.TemplateSpec> list) {
        int saved = 0;
        String lastErr = "";
        for (TemplateLogic.TemplateSpec s : list) {
            try {
                s.id = TemplateStore.uniqueId(this, !s.id.isEmpty() ? s.id : s.name);
                TemplateStore.save(this, s);
                saved++;
            } catch (Throwable t) {
                lastErr = t.getMessage() != null ? t.getMessage() : t.toString();
            }
        }
        render();
        if (saved > 0) {
            Toast.makeText(this, saved == 1 ? I18n.t(S.tpl_imported_one, list.get(0).name) : I18n.t(S.tpl_imported_many, saved),
                Toast.LENGTH_SHORT).show();
        } else {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_save_failed_title), lastErr, I18n.t(S.common_ok), false, null);
        }
    }

    private void syncRemote(TemplateLogic.TemplateSpec spec) {
        if (activeCancel != null) activeCancel.cancel();
        Distro.CancelToken cancel = new Distro.CancelToken();
        activeCancel = cancel;
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.tpl_syncing_title),
            I18n.t(S.tpl_syncing_msg, spec.name), cancel::cancel);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                TemplateStore.SyncResult res = TemplateStore.syncRemoteTemplate(getApplicationContext(), spec, cancel);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    if (res.notModified) {
                        Toast.makeText(this, I18n.t(S.tpl_sync_up_to_date, spec.name), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, I18n.t(S.tpl_sync_updated, res.template.name), Toast.LENGTH_SHORT).show();
                        render();
                    }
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
                        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_sync_failed), msg, I18n.t(S.common_ok), false, null);
                    }
                });
            }
        }, "SyncRemoteTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showPasteJsonDialog() {
        UiKit.InputField jsonField = UiKit.inputField(this, p, I18n.t(S.tpl_paste_label),
            I18n.t(S.tpl_paste_hint), "", true);
        jsonField.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_paste_title), jsonField.root);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.common_import), p.accentSoft, p.accentText, p.accentPressed, () -> {
            try {
                TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(jsonField.getText());
                spec.remoteUrl = "";
                spec.remoteKind = "";
                spec.remoteEtag = "";
                spec.remoteLastModified = "";
                spec.updatedAtMs = System.currentTimeMillis();
                sd.dismiss();
                saveImportedTemplates(java.util.Collections.singletonList(spec));
            } catch (Throwable t) {
                jsonField.setError(I18n.t(S.tpl_err_parse, t.getMessage()));
            }
        });
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void openImportFilePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "application/json", "text/plain" });
        try {
            startActivityForResult(i, REQ_IMPORT_SAF);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.log_err_picker), Toast.LENGTH_SHORT).show();
        }
    }

    /* ======================== EXPORT ======================== */

    private void showExportChooser(TemplateLogic.TemplateSpec spec) {
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_export_saf),
            I18n.t(S.tpl_export_saf_sub, spec.id),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                exportToSaf(spec);
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_export_share),
            I18n.t(S.tpl_export_share_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                shareTemplateJson(spec);
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, I18n.t(S.tpl_export_instance),
            I18n.t(S.tpl_export_instance_sub),
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                pickInstanceAndWriteSnapshot(spec);
            }));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_export_title, spec.name), card);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void exportToSaf(TemplateLogic.TemplateSpec spec) {
        pendingExportSpec = spec;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        String fname = (spec.id != null && !spec.id.isEmpty() ? spec.id : "template") + ".oronix-template.json";
        i.putExtra(Intent.EXTRA_TITLE, fname);
        try {
            startActivityForResult(i, REQ_EXPORT_SAF);
        } catch (Throwable t) {
            pendingExportSpec = null;
            Toast.makeText(this, I18n.t(S.log_err_picker), Toast.LENGTH_SHORT).show();
        }
    }

    private void shareTemplateJson(TemplateLogic.TemplateSpec spec) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, I18n.t(S.tpl_share_subject, spec.name));
        send.putExtra(Intent.EXTRA_TEXT, TemplateLogic.serializeTemplateJson(spec, false));
        try {
            startActivity(Intent.createChooser(send, I18n.t(S.tpl_share_chooser)));
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.tpl_err_share), Toast.LENGTH_SHORT).show();
        }
    }

    private void pickInstanceAndWriteSnapshot(TemplateLogic.TemplateSpec spec) {
        List<Instance> instances = InstanceStore.list(this);
        if (instances.isEmpty()) {
            Toast.makeText(this, I18n.t(S.tpl_no_instances_short), Toast.LENGTH_SHORT).show();
            return;
        }
        if (instances.size() == 1) {
            writeSnapshotWithNotice(instances.get(0), spec);
            return;
        }
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < instances.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            Instance inst = instances.get(i);
            card.addView(UiKit.settingsRow(this, p, inst.name,
                inst.effectiveHome() + "/.config/oronix/template.json",
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    writeSnapshotWithNotice(inst, spec);
                }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.5f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.tpl_pick_write_instance), sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void writeSnapshotWithNotice(Instance inst, TemplateLogic.TemplateSpec spec) {
        try {
            String path = TemplateStore.writeSnapshotToInstance(inst, spec);
            UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_snapshot_written_title),
                I18n.t(S.tpl_snapshot_written_msg, inst.name, path),
                I18n.t(S.common_ok), false, null);
        } catch (Throwable t) {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_write_failed), t.getMessage(), I18n.t(S.common_ok), false, null);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) {
            if (req == REQ_EXPORT_SAF) pendingExportSpec = null;
            return;
        }
        Uri uri = data.getData();
        if (req == REQ_IMPORT_SAF) {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException(I18n.t(S.tpl_err_read_file));
                String txt = TemplateStore.readCappedUtf8(in, TemplateLogic.MAX_TEMPLATE_JSON_BYTES, null);
                TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(txt);
                spec.remoteUrl = "";
                spec.remoteKind = "";
                spec.remoteEtag = "";
                spec.remoteLastModified = "";
                spec.updatedAtMs = System.currentTimeMillis();
                saveImportedTemplates(java.util.Collections.singletonList(spec));
            } catch (Throwable t) {
                UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_import_file_failed), t.getMessage(), I18n.t(S.common_ok), false, null);
            }
        } else if (req == REQ_EXPORT_SAF && pendingExportSpec != null) {
            TemplateLogic.TemplateSpec spec = pendingExportSpec;
            pendingExportSpec = null;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new java.io.IOException(I18n.t(S.tpl_err_write_file));
                os.write(TemplateLogic.serializeTemplateJson(spec, false).getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, I18n.t(S.tpl_exported, spec.name), Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_export_failed), t.getMessage(), I18n.t(S.common_ok), false, null);
            }
        }
    }

    /* ======================== FORMATTING HELPERS ======================== */

    static String formatPackageSummary(TemplateLogic.TemplateSpec spec) {
        int n = spec.packages.size();
        if (n == 0) return I18n.t(S.tpl_summary_zero);
        StringBuilder sb = new StringBuilder();
        int show = Math.min(3, n);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(", ");
            sb.append(spec.packages.get(i).attr);
        }
        String listStr = n > show ? I18n.t(S.tpl_summary_more, sb.toString()) : sb.toString();
        return I18n.p(S.tpl_summary_some_one, S.tpl_summary_some_other, n, n, listStr);
    }

    private static String describeAllSettings(TemplateLogic.TemplateSpec spec) {
        List<String> parts = new ArrayList<>();
        if (Boolean.TRUE.equals(spec.fakeRoot)) parts.add(I18n.t(S.tpl_suggested_user, "root (fake-root)"));
        else if (spec.username != null && !spec.username.isEmpty()) parts.add(I18n.t(S.tpl_suggested_user, spec.username));
        String portable = TemplateApplyHelper.describePortableSettings(spec);
        if (!portable.isEmpty()) parts.add(portable);
        return String.join(" · ", parts);
    }

    private static String shortenUrl(String url) {
        if (url == null) return "";
        String s = url.replaceFirst("^https?://", "");
        return s.length() > 48 ? (s.substring(0, 47) + "…") : s;
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
