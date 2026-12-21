package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.function.Consumer;

/** Dedicated page for choosing built-in mirrors, defining custom mirrors, and configuring HTTP headers. */
public final class MirrorsActivity extends Activity {
    private UiKit.Palette p;
    private int i18nVer;
    private LinearLayout col;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
        back.setOnClickListener(v -> finish());
        topBar.addView(back);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.mirror_add_custom));
        add.setOnClickListener(v -> showMirrorDialog(null));
        topBar.addView(add);
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        col = UiKit.centeredColumn(this, false);
        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(dp(10) + l, t + dp(6), dp(10) + r, dp(4));
            scroll.setPadding(l, 0, r, b + dp(12));
        });

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) recreate();
    }

    private void render() {
        col.removeAllViews();
        MirrorLogic.MirrorSpec active = Distro.activeMirror(this);
        List<MirrorLogic.MirrorSpec> custom = Distro.getCustomMirrors(this);

        TextView title = UiKit.text(this, I18n.t(S.mirror_title), 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        TextView sub = UiKit.text(this, I18n.t(S.mirror_subtitle), 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        /* Built-in mirrors */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.mirror_sec_builtin)));
        LinearLayout builtCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < MirrorLogic.BUILTIN.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            builtCard.addView(buildMirrorRow(MirrorLogic.BUILTIN.get(i), active.id));
        }
        col.addView(builtCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Custom mirrors */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.mirror_sec_custom)));
        LinearLayout custCard = UiKit.groupedCard(this, p);
        if (custom.isEmpty()) {
            custCard.addView(UiKit.settingsRow(this, p, I18n.t(S.mirror_add_custom),
                I18n.t(S.mirror_add_custom_sub),
                UiKit.chevron(this, p), v -> showMirrorDialog(null)));
        } else {
            for (int i = 0; i < custom.size(); i++) {
                if (i > 0) custCard.addView(UiKit.hairline(this, p, 18));
                custCard.addView(buildMirrorRow(custom.get(i), active.id));
            }
            custCard.addView(UiKit.hairline(this, p, 18));
            custCard.addView(UiKit.settingsRow(this, p, I18n.t(S.mirror_add_custom), null,
                UiKit.chevron(this, p), v -> showMirrorDialog(null)));
        }
        col.addView(custCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Extra binary caches (Attic / Cachix) */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.mirror_sec_extra_caches)));
        LinearLayout extraCard = UiKit.groupedCard(this, p);
        List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);
        if (extras.isEmpty()) {
            extraCard.addView(UiKit.settingsRow(this, p, I18n.t(S.mirror_add_extra_cache),
                I18n.t(S.mirror_add_extra_cache_sub),
                UiKit.chevron(this, p), v -> showExtraCacheDialog(null)));
        } else {
            for (int i = 0; i < extras.size(); i++) {
                if (i > 0) extraCard.addView(UiKit.hairline(this, p, 18));
                extraCard.addView(buildExtraCacheRow(extras.get(i)));
            }
            extraCard.addView(UiKit.hairline(this, p, 18));
            extraCard.addView(UiKit.settingsRow(this, p, I18n.t(S.mirror_add_extra_cache), null,
                UiKit.chevron(this, p), v -> showExtraCacheDialog(null)));
        }
        col.addView(extraCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Sync & HTTP headers */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.mirror_sec_sync_headers)));
        LinearLayout optCard = UiKit.groupedCard(this, p);
        Switch syncSw = new Switch(this);
        syncSw.setChecked(Distro.isSyncMirrorsEnabled(this));
        syncSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setSyncMirrorsEnabled(this, on);
            if (on) syncAllAsync();
        });
        optCard.addView(UiKit.settingsRow(this, p, I18n.t(S.mirror_sync_on_start),
            I18n.t(S.mirror_sync_on_start_sub),
            syncSw, v -> syncSw.toggle()));
        optCard.addView(UiKit.hairline(this, p, 18));

        String customUa = Distro.getCustomUserAgent(this);
        String uaSub = customUa.isEmpty()
            ? I18n.t(S.mirror_ua_default, Distro.defaultUserAgent())
            : I18n.t(S.mirror_ua_custom, customUa);
        optCard.addView(UiKit.settingsRow(this, p, "User-Agent", uaSub,
            UiKit.chevron(this, p), v -> showUserAgentDialog()));
        col.addView(optCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = UiKit.text(this,
            I18n.t(S.mirror_footer_note, Distro.defaultUserAgent()),
            12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(note);
    }

    private View buildMirrorRow(MirrorLogic.MirrorSpec m, String activeId) {
        boolean sel = m.id.equals(activeId);
        LinearLayout trailing = new LinearLayout(this);
        trailing.setOrientation(LinearLayout.HORIZONTAL);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        if (sel) {
            ImageView chk = new ImageView(this);
            chk.setImageResource(R.drawable.ic_check);
            chk.setImageTintList(ColorStateList.valueOf(p.accent));
            trailing.addView(chk, new LinearLayout.LayoutParams(dp(20), dp(20)));
        }
        if (!m.builtin) {
            ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
            dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            dots.setPadding(dp(7), dp(7), dp(7), dp(7));
            dots.setOnClickListener(v -> showCustomMenu(v, m));
            trailing.addView(dots, UiKit.lpWrap(this, 4, 0, 0, 0));
        }
        LinearLayout row = UiKit.settingsRow(this, p, MirrorLogic.displayName(m), MirrorLogic.subtitle(m), trailing, v -> selectMirror(m));
        if (sel) row.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 0));
        return row;
    }

    private void selectMirror(MirrorLogic.MirrorSpec m) {
        Distro.setMirror(this, m.id);
        render();
        String label = MirrorLogic.displayName(m);
        if (Distro.isSyncMirrorsEnabled(this)) {
            syncAllAsync();
            Toast.makeText(this, I18n.t(S.mirror_switched_synced, label), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, I18n.t(S.mirror_switched_only_new, label), Toast.LENGTH_SHORT).show();
        }
    }

    private void showCustomMenu(View anchor, MirrorLogic.MirrorSpec m) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                showMirrorDialog(m);
            } else if (item.getItemId() == 2) {
                List<MirrorLogic.MirrorSpec> list = Distro.getCustomMirrors(this);
                list.removeIf(x -> x.id.equals(m.id));
                Distro.saveCustomMirrors(this, list);
                boolean instChanged = false;
                for (Instance inst : InstanceStore.list(this)) {
                    if (m.id.equals(inst.mirrorId)) { inst.mirrorId = null; instChanged = true; }
                }
                if (instChanged) InstanceStore.save(this);
                if (m.id.equals(Distro.getMirror(this))) {
                    Distro.setMirror(this, Distro.defaultMirrorId());
                    if (Distro.isSyncMirrorsEnabled(this)) syncAllAsync();
                } else if (instChanged) {
                    syncAllAsync();
                }
                render();
            }
            return true;
        });
        pm.show();
    }

    private void showMirrorDialog(MirrorLogic.MirrorSpec editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText nameEt = addField(box, I18n.t(S.mirror_field_name), I18n.t(S.mirror_field_name_hint), editing != null ? editing.name : "", false);
        EditText baseEt = addField(box, I18n.t(S.mirror_field_base), "https://mirrors.example.com", editing != null ? editing.baseUrl : "", true);
        EditText nixEt = addField(box, I18n.t(S.mirror_field_nix), "https://.../nix-channels/store", editing != null ? editing.nix : "", true);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(I18n.t(editing != null ? S.mirror_edit_title : S.mirror_add_custom))
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), null)
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameEt.getText().toString().trim();
            if (name.isEmpty()) {
                Toast.makeText(this, I18n.t(S.mirror_err_name_empty), Toast.LENGTH_SHORT).show();
                return;
            }
            String[] raws = { baseEt.getText().toString(), nixEt.getText().toString() };
            String[] norms = new String[raws.length];
            for (int i = 0; i < raws.length; i++) {
                String t = raws[i].trim();
                if (t.isEmpty()) { norms[i] = ""; continue; }
                norms[i] = MirrorLogic.normalizeUrl(t);
                if (norms[i].isEmpty()) {
                    Toast.makeText(this, I18n.t(S.mirror_err_url_invalid, t), Toast.LENGTH_LONG).show();
                    return;
                }
            }
            List<MirrorLogic.MirrorSpec> list = Distro.getCustomMirrors(this);
            String id = editing != null ? editing.id : uniqueCustomId(list, name);
            String alpine = editing != null ? editing.alpine : "";
            MirrorLogic.MirrorSpec spec = new MirrorLogic.MirrorSpec(id, name, norms[0], alpine, norms[1], false);
            if (!spec.hasAnyUrl()) {
                Toast.makeText(this, I18n.t(S.mirror_err_need_url), Toast.LENGTH_SHORT).show();
                return;
            }
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveCustomMirrors(this, list);
            if (editing == null || editing.id.equals(Distro.getMirror(this))) {
                Distro.setMirror(this, spec.id);
                if (Distro.isSyncMirrorsEnabled(this)) syncAllAsync();
            }
            dlg.dismiss();
            render();
        }));
        dlg.show();
    }

    private View buildExtraCacheRow(MirrorLogic.ExtraCacheSpec c) {
        LinearLayout trailing = new LinearLayout(this);
        trailing.setOrientation(LinearLayout.HORIZONTAL);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        Switch sw = new Switch(this);
        sw.setChecked(c.enabled);
        sw.setOnCheckedChangeListener((b, on) -> {
            List<MirrorLogic.ExtraCacheSpec> list = Distro.getExtraCaches(this);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(c.id)) {
                    MirrorLogic.ExtraCacheSpec o = list.get(i);
                    list.set(i, new MirrorLogic.ExtraCacheSpec(o.id, o.name, o.url, o.publicKey, o.priority, on, o.builtin));
                    break;
                }
            }
            Distro.saveExtraCaches(this, list);
            syncCachesWithNotice(this, null);
        });
        trailing.addView(sw);
        if (!c.builtin) {
            ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
            dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            dots.setPadding(dp(7), dp(7), dp(7), dp(7));
            dots.setOnClickListener(v -> showExtraCacheMenu(v, c));
            trailing.addView(dots, UiKit.lpWrap(this, 4, 0, 0, 0));
        }

        String keyShort = c.publicKey.length() > 30 ? (c.publicKey.substring(0, 30) + "…") : c.publicKey;
        String sub = (c.builtin ? I18n.t(S.mirror_builtin_prefix) : "") + c.effectiveUrl()
            + (keyShort.isEmpty() ? "" : ("\n" + keyShort));
        return UiKit.settingsRow(this, p, c.displayName(), sub, trailing,
            c.builtin ? (v -> sw.toggle()) : (v -> showExtraCacheDialog(c)));
    }

    private void showExtraCacheMenu(View anchor, MirrorLogic.ExtraCacheSpec c) {
        if (c.builtin) return;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                showExtraCacheDialog(c);
            } else if (item.getItemId() == 2) {
                List<MirrorLogic.ExtraCacheSpec> list = Distro.getExtraCaches(this);
                list.removeIf(x -> x.id.equals(c.id));
                Distro.saveExtraCaches(this, list);
                Distro.clearSourceCacheRefs(this, c.id);
                syncCachesWithNotice(this, I18n.t(S.mirror_extra_deleted));
                render();
            }
            return true;
        });
        pm.show();
    }

    private void showExtraCacheDialog(MirrorLogic.ExtraCacheSpec editing) {
        showExtraCacheDialog(this, p, editing, null, spec -> render());
    }

    static void showExtraCacheDialog(Activity act, UiKit.Palette p, MirrorLogic.ExtraCacheSpec editing,
                                     String extraNote, Consumer<MirrorLogic.ExtraCacheSpec> onSaved) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(UiKit.dp(act, 20), UiKit.dp(act, 12), UiKit.dp(act, 20), UiKit.dp(act, 4));
        if (extraNote != null && !extraNote.isEmpty()) {
            TextView nv = UiKit.text(act, extraNote, 12f, p.textSecondary, UiKit.SANS);
            nv.setPadding(0, 0, 0, UiKit.dp(act, 4));
            box.addView(nv);
        }

        EditText nameEt = addField(act, p, box, I18n.t(S.mirror_extra_field_name), I18n.t(S.mirror_extra_field_name_hint),
            editing != null ? editing.name : "", false);
        EditText urlEt = addField(act, p, box, I18n.t(S.mirror_extra_field_url), "https://xxx.cachix.org",
            editing != null ? editing.url : "", true);
        EditText keyEt = addField(act, p, box, I18n.t(S.mirror_extra_field_key), "name-1:base64...",
            editing != null ? editing.publicKey : "", false);
        EditText prioEt = addField(act, p, box, I18n.t(S.mirror_extra_field_prio), I18n.t(S.mirror_extra_field_prio_hint),
            editing != null && editing.priority > 0 ? String.valueOf(editing.priority) : "", false);
        prioEt.setInputType(InputType.TYPE_CLASS_NUMBER);

        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(act)
            .setTitle(I18n.t(editing != null ? S.mirror_extra_edit_title : S.mirror_add_extra_cache))
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), null)
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String url = MirrorLogic.normalizeUrl(urlEt.getText().toString());
            if (url.isEmpty()) {
                Toast.makeText(act, I18n.t(S.mirror_extra_err_url), Toast.LENGTH_LONG).show();
                return;
            }
            String key = keyEt.getText().toString().trim();
            if (!MirrorLogic.isValidPublicKey(key)) {
                Toast.makeText(act, I18n.t(S.mirror_extra_err_key), Toast.LENGTH_LONG).show();
                return;
            }
            int prio = 0;
            String pRaw = prioEt.getText().toString().trim();
            if (!pRaw.isEmpty()) {
                try { prio = Integer.parseInt(pRaw); } catch (NumberFormatException ignored) {}
                if (prio < 1 || prio > 1000) {
                    Toast.makeText(act, I18n.t(S.mirror_extra_err_prio), Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            List<MirrorLogic.ExtraCacheSpec> list = Distro.getExtraCaches(act);
            String excludeId = editing != null ? editing.id : null;
            if (MirrorLogic.findExtraCacheByUrl(list, url, excludeId) != null) {
                Toast.makeText(act, I18n.t(S.mirror_extra_err_dup), Toast.LENGTH_LONG).show();
                return;
            }
            String name = nameEt.getText().toString().trim();
            String id = editing != null ? editing.id : ("cache-" + System.currentTimeMillis());
            boolean enabled = editing == null || editing.enabled;
            MirrorLogic.ExtraCacheSpec spec = new MirrorLogic.ExtraCacheSpec(id, name, url, key, prio, enabled);
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveExtraCaches(act, list);
            syncCachesWithNotice(act, I18n.t(S.mirror_saved_label));
            dlg.dismiss();
            if (onSaved != null) onSaved.accept(spec);
        }));
        dlg.show();
    }

    private void showUserAgentDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        EditText et = new EditText(this);
        et.setMinLines(2);
        et.setMaxLines(4);
        et.setHint(I18n.t(S.mirror_ua_hint, Distro.defaultUserAgent()));
        et.setText(Distro.getCustomUserAgent(this));
        et.setTextSize(13f);
        box.addView(et);
        TextView def = UiKit.text(this, I18n.t(S.mirror_ua_current_default, Distro.defaultUserAgent()), 11.5f, p.textTertiary, UiKit.SANS);
        def.setPadding(0, dp(8), 0, 0);
        box.addView(def);
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.mirror_ua_dialog_title))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                Distro.setCustomUserAgent(this, et.getText().toString());
                render();
            })
            .setNeutralButton(I18n.t(S.common_reset_default), (d, w) -> {
                Distro.setCustomUserAgent(this, "");
                render();
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private EditText addField(LinearLayout box, String label, String hint, String value, boolean isUrl) {
        return addField(this, p, box, label, hint, value, isUrl);
    }

    static EditText addField(Context ctx, UiKit.Palette p, LinearLayout box,
                             String label, String hint, String value, boolean isUrl) {
        TextView tv = UiKit.text(ctx, label, 12f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, UiKit.dp(ctx, 10), 0, UiKit.dp(ctx, 2));
        box.addView(tv);
        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(value);
        et.setTextSize(13.5f);
        if (isUrl) et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(et);
        return et;
    }

    private static String uniqueCustomId(List<MirrorLogic.MirrorSpec> list, String name) {
        String base = "custom-" + InstanceStore.sanitizeId(name);
        if ("custom-".equals(base)) base = "custom-" + (System.currentTimeMillis() % 100000);
        String cand = base;
        int n = 2;
        while (MirrorLogic.isBuiltinId(cand) || containsId(list, cand)) {
            cand = base + "-" + (n++);
        }
        return cand;
    }

    private static boolean containsId(List<MirrorLogic.MirrorSpec> list, String id) {
        for (MirrorLogic.MirrorSpec m : list) if (m.id.equals(id)) return true;
        return false;
    }

    static void syncCachesWithNotice(Context ctx, String actionLabel) {
        Context app = ctx.getApplicationContext();
        String prefix = (actionLabel != null && !actionLabel.isEmpty()) ? actionLabel : I18n.t(S.mirror_updated_label);
        if (!Distro.isSyncMirrorsEnabled(app)) {
            if (actionLabel != null) {
                Toast.makeText(ctx, I18n.t(S.mirror_sync_disabled_notice, prefix), Toast.LENGTH_LONG).show();
            }
            return;
        }
        Thread t = new Thread(() -> Distro.syncAllInstalled(app), "SyncMirrors");
        t.setDaemon(true);
        t.start();
        int manual = Distro.countManualMirrorInstances(app);
        if (manual > 0) {
            Toast.makeText(ctx, I18n.p(S.mirror_sync_manual_one, S.mirror_sync_manual_other, manual, prefix, manual), Toast.LENGTH_LONG).show();
        } else if (actionLabel != null) {
            Toast.makeText(ctx, I18n.t(S.mirror_sync_done_notice, prefix), Toast.LENGTH_SHORT).show();
        }
    }

    private void syncAllAsync() {
        Context app = getApplicationContext();
        Thread t = new Thread(() -> Distro.syncAllInstalled(app), "SyncMirrors");
        t.setDaemon(true);
        t.start();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
