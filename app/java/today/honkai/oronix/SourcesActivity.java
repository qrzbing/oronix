package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Dedicated page for managing Nix store package sources and linking global extra binary caches. */
public final class SourcesActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger loadGen = new AtomicInteger();

    private UiKit.Palette p;
    private int i18nVer;
    private LinearLayout col;
    private Map<String, NixStoreLogic.SourceState> states = new HashMap<>();
    private Map<String, Integer> counts = new HashMap<>();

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
        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.source_add_custom_cd));
        add.setOnClickListener(v -> showSourceDialog(null));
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
        render();
        reloadStatusesAsync();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) recreate();
    }

    private void reloadStatusesAsync() {
        int gen = loadGen.incrementAndGet();
        Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(app);
            Map<String, NixStoreLogic.SourceState> nextStates = new HashMap<>();
            Map<String, Integer> nextCounts = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : all) {
                NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, s.id);
                nextStates.put(s.id, st);
                nextCounts.put(s.id, NixStoreRepo.countIndexedPackages(app, st));
            }
            main.post(() -> {
                if (isFinishing() || isDestroyed() || gen != loadGen.get()) return;
                states = nextStates;
                counts = nextCounts;
                render();
            });
        }, "LoadSources");
        t.setDaemon(true);
        t.start();
    }

    private void render() {
        col.removeAllViews();
        List<NixStoreLogic.SourceSpec> custom = Distro.getCustomSources(this);
        List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);

        TextView title = UiKit.text(this, I18n.t(S.source_title), 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        TextView sub = UiKit.text(this, I18n.t(S.source_subtitle), 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        /* Built-in sources */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.source_sec_builtin)));
        LinearLayout builtCard = UiKit.groupedCard(this, p);
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();
        for (int i = 0; i < builtins.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            NixStoreLogic.SourceSpec b = builtins.get(i);
            String bSub;
            if (b.isChannel()) {
                bSub = I18n.t(S.source_builtin_channel_sub, formatStatus(b.id));
            } else {
                StringBuilder sb = new StringBuilder();
                sb.append(b.flakeUrl).append('\n').append(I18n.t(S.source_builtin_flake_prefix, formatStatus(b.id)));
                MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, b.cacheId);
                if (cache != null) {
                    sb.append('\n').append(I18n.t(S.source_cache_line, cache.displayName()));
                    if (!cache.enabled) sb.append(I18n.t(S.source_cache_disabled_suffix));
                }
                bSub = sb.toString();
            }
            builtCard.addView(UiKit.settingsRow(this, p, b.name, bSub,
                UiKit.chevron(this, p), v -> showBuiltinInfo(b)));
        }
        col.addView(builtCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Custom Flake sources */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.source_sec_custom)));
        LinearLayout custCard = UiKit.groupedCard(this, p);
        if (custom.isEmpty()) {
            custCard.addView(UiKit.settingsRow(this, p, I18n.t(S.source_add_flake),
                I18n.t(S.source_add_flake_sub),
                UiKit.chevron(this, p), v -> showSourceDialog(null)));
        } else {
            for (int i = 0; i < custom.size(); i++) {
                if (i > 0) custCard.addView(UiKit.hairline(this, p, 18));
                custCard.addView(buildCustomRow(custom.get(i), extras));
            }
            custCard.addView(UiKit.hairline(this, p, 18));
            custCard.addView(UiKit.settingsRow(this, p, I18n.t(S.source_add_flake), null,
                UiKit.chevron(this, p), v -> showSourceDialog(null)));
        }
        col.addView(custCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Related mirror & binary caches link */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.source_sec_mirrors_caches)));
        LinearLayout linkCard = UiKit.groupedCard(this, p);
        int enabledCaches = 0;
        for (MirrorLogic.ExtraCacheSpec c : extras) if (c.enabled && !c.url.isEmpty()) enabledCaches++;
        String activeMirrorName = MirrorLogic.displayName(Distro.activeMirror(this));
        String cacheSub = extras.isEmpty()
            ? I18n.t(S.source_cache_summary_none, activeMirrorName)
            : I18n.t(S.source_cache_summary_some, activeMirrorName, enabledCaches, extras.size());
        linkCard.addView(UiKit.settingsRow(this, p, I18n.t(S.source_manage_mirrors_caches), cacheSub,
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        col.addView(linkCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = UiKit.text(this, I18n.t(S.source_footer_note),
            12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(note);
    }

    private View buildCustomRow(NixStoreLogic.SourceSpec spec, List<MirrorLogic.ExtraCacheSpec> extras) {
        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(v -> showSourceMenu(v, spec));

        StringBuilder sub = new StringBuilder();
        sub.append(spec.flakeUrl).append('\n').append(formatStatus(spec.id));
        MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, spec.cacheId);
        if (cache != null) {
            sub.append('\n').append(I18n.t(S.source_cache_line, cache.displayName()));
            if (!cache.enabled) sub.append(I18n.t(S.source_cache_disabled_suffix));
        }
        return UiKit.settingsRow(this, p, spec.name, sub.toString(), dots, v -> showSourceDialog(spec));
    }

    private String formatStatus(String sourceId) {
        NixStoreLogic.SourceState st = states.get(sourceId);
        if (st == null) st = NixStoreLogic.SourceState.defaultFor(sourceId);
        Integer cnt = counts.get(sourceId);
        String countPart = cnt == null ? I18n.t(S.source_status_reading)
            : (cnt >= 0 ? I18n.p(S.source_pkg_short_one, S.source_pkg_short_other, cnt, cnt) : I18n.t(S.source_index_not_fetched));
        return st.shortRev() + " · " + countPart;
    }

    private void showBuiltinInfo(NixStoreLogic.SourceSpec spec) {
        NixStoreLogic.SourceState st = states.get(spec.id);
        if (st == null) st = NixStoreRepo.loadSource(this, spec.id);
        Integer cnt = counts.get(spec.id);
        String countStr = (cnt != null && cnt >= 0)
            ? I18n.p(S.source_pkg_full_one, S.source_pkg_full_other, cnt, cnt)
            : I18n.t(S.source_index_not_fetched);
        String revStr = st.rev.isEmpty() ? I18n.t(S.nix_rev_unpinned) : st.rev;
        String msg;
        if (spec.isChannel()) {
            msg = I18n.t(S.source_info_channel, revStr, countStr, MirrorLogic.displayName(Distro.activeMirror(this)));
        } else {
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), spec.cacheId);
            String cacheStr = cache == null ? I18n.t(S.common_none)
                : (cache.displayName() + I18n.t(cache.enabled ? S.source_cache_enabled_suffix : S.source_cache_disabled_suffix) + " · " + cache.url);
            msg = I18n.t(S.source_info_flake, spec.flakeUrl, revStr, countStr, cacheStr);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(spec.name)
            .setMessage(msg)
            .setPositiveButton(I18n.t(S.common_ok), null);
        if (spec.isFlake() && !spec.cacheId.isEmpty()) {
            b.setNeutralButton(I18n.t(S.source_manage_caches), (d, w) -> startActivity(new Intent(this, MirrorsActivity.class)));
        }
        b.show();
    }

    private void showSourceMenu(View anchor, NixStoreLogic.SourceSpec spec) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 1, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) showSourceDialog(spec);
            else if (item.getItemId() == 2) confirmDeleteSource(spec);
            return true;
        });
        pm.show();
    }

    private void showSourceDialog(NixStoreLogic.SourceSpec editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText nameEt = MirrorsActivity.addField(this, p, box, I18n.t(S.mirror_field_name), I18n.t(S.source_field_name_hint),
            editing != null ? editing.name : "", false);
        EditText flakeEt = MirrorsActivity.addField(this, p, box, I18n.t(S.source_field_flake_url), I18n.t(S.source_field_flake_hint),
            editing != null ? editing.flakeUrl : "", true);

        /* Optional linked global binary cache */
        final String[] selectedCacheId = { "" };
        if (editing != null && MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), editing.cacheId) != null) {
            selectedCacheId[0] = editing.cacheId;
        }
        final boolean[] cacheTouched = { false };

        LinearLayout cacheHeader = new LinearLayout(this);
        cacheHeader.setOrientation(LinearLayout.HORIZONTAL);
        cacheHeader.setGravity(Gravity.CENTER_VERTICAL);
        cacheHeader.setPadding(0, dp(14), 0, dp(4));
        TextView cacheLabel = UiKit.text(this, I18n.t(S.source_cache_label), 12f, p.textSecondary, UiKit.SANS_MED);
        cacheHeader.addView(cacheLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView editCacheBtn = UiKit.text(this, I18n.t(S.source_cache_edit), 12f, p.accentText, UiKit.SANS_MED);
        editCacheBtn.setPadding(dp(8), dp(2), dp(2), dp(2));
        editCacheBtn.setClickable(true);
        cacheHeader.addView(editCacheBtn);
        box.addView(cacheHeader);

        LinearLayout cacheBox = new LinearLayout(this);
        cacheBox.setOrientation(LinearLayout.HORIZONTAL);
        cacheBox.setGravity(Gravity.CENTER_VERTICAL);
        cacheBox.setBackground(UiKit.rippleRound(this, p.surfaceMuted, p.surfacePressed, 12f));
        cacheBox.setPadding(dp(12), dp(10), dp(8), dp(10));
        cacheBox.setClickable(true);
        TextView cacheText = UiKit.text(this, "", 13f, p.textPrimary, UiKit.SANS);
        cacheBox.addView(cacheText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cacheBox.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
        box.addView(cacheBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Runnable updateCacheBox = () -> {
            MirrorLogic.ExtraCacheSpec c = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), selectedCacheId[0]);
            if (c == null) {
                selectedCacheId[0] = "";
                cacheText.setTextColor(p.textSecondary);
                cacheText.setText(I18n.t(S.source_cache_unlinked));
                editCacheBtn.setVisibility(View.GONE);
            } else {
                cacheText.setTextColor(p.textPrimary);
                cacheText.setText(c.displayName() + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix)) + "\n" + c.effectiveUrl());
                editCacheBtn.setVisibility(c.builtin ? View.GONE : View.VISIBLE);
            }
        };
        updateCacheBox.run();

        cacheBox.setOnClickListener(v -> {
            List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);
            String[] labels = new String[extras.size() + 2];
            labels[0] = (selectedCacheId[0].isEmpty() ? "✓ " : "") + I18n.t(S.source_cache_none_opt);
            for (int i = 0; i < extras.size(); i++) {
                MirrorLogic.ExtraCacheSpec c = extras.get(i);
                labels[i + 1] = (c.id.equals(selectedCacheId[0]) ? "✓ " : "")
                    + c.displayName() + " · " + c.url + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix));
            }
            labels[extras.size() + 1] = I18n.t(S.source_cache_new_opt);
            new AlertDialog.Builder(this)
                .setTitle(I18n.t(S.source_cache_pick_title))
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        selectedCacheId[0] = "";
                        updateCacheBox.run();
                    } else if (which <= extras.size()) {
                        selectedCacheId[0] = extras.get(which - 1).id;
                        updateCacheBox.run();
                    } else {
                        MirrorsActivity.showExtraCacheDialog(this, p, null,
                            I18n.t(S.source_cache_create_note),
                            created -> {
                                selectedCacheId[0] = created.id;
                                cacheTouched[0] = true;
                                updateCacheBox.run();
                            });
                    }
                })
                .show();
        });

        editCacheBtn.setOnClickListener(v -> {
            MirrorLogic.ExtraCacheSpec cur = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), selectedCacheId[0]);
            if (cur == null || cur.builtin) return;
            MirrorsActivity.showExtraCacheDialog(this, p, cur,
                I18n.t(S.source_cache_edit_note),
                updated -> {
                    cacheTouched[0] = true;
                    updateCacheBox.run();
                });
        });

        /* Collapsible advanced options */
        boolean hasAdv = editing != null && (!editing.indexUrl.isEmpty() || !editing.attrStripPrefix.isEmpty());
        final boolean[] advOpen = { hasAdv };
        TextView advToggle = UiKit.text(this, "", 12.5f, p.accentText, UiKit.SANS_MED);
        advToggle.setPadding(0, dp(16), 0, dp(4));
        advToggle.setClickable(true);
        box.addView(advToggle);

        LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        EditText idxEt = MirrorsActivity.addField(this, p, advBox,
            I18n.t(S.source_field_index_url),
            I18n.t(S.source_field_index_hint),
            editing != null ? editing.indexUrl : "", true);
        EditText stripEt = MirrorsActivity.addField(this, p, advBox,
            I18n.t(S.source_field_strip),
            I18n.t(S.source_field_strip_hint),
            editing != null ? editing.attrStripPrefix : "", false);
        box.addView(advBox);

        Runnable syncAdv = () -> {
            advToggle.setText((advOpen[0] ? "▾ " : "▸ ") + I18n.t(S.source_adv_toggle));
            advBox.setVisibility(advOpen[0] ? View.VISIBLE : View.GONE);
        };
        syncAdv.run();
        advToggle.setOnClickListener(v -> {
            advOpen[0] = !advOpen[0];
            syncAdv.run();
        });

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(I18n.t(editing != null ? S.source_edit_title : S.source_add_flake))
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), null)
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .create();
        dlg.setOnDismissListener(d -> {
            if (cacheTouched[0]) render();
        });
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameEt.getText().toString().trim();
            if (name.isEmpty()) {
                Toast.makeText(this, I18n.t(S.source_err_name_empty), Toast.LENGTH_SHORT).show();
                return;
            }
            String flakeUrl = NixStoreLogic.normalizeFlakeUrl(flakeEt.getText().toString());
            if (flakeUrl.isEmpty()) {
                Toast.makeText(this, I18n.t(S.source_err_flake_invalid), Toast.LENGTH_LONG).show();
                return;
            }
            String idxRaw = idxEt.getText().toString().trim();
            String idxUrl = idxRaw.isEmpty() ? "" : MirrorLogic.normalizeUrl(idxRaw);
            if (!idxRaw.isEmpty() && idxUrl.isEmpty()) {
                Toast.makeText(this, I18n.t(S.source_err_index_invalid), Toast.LENGTH_LONG).show();
                return;
            }
            String strip = stripEt.getText().toString().trim();
            String cacheId = selectedCacheId[0];
            if (!cacheId.isEmpty() && MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), cacheId) == null) {
                cacheId = "";
            }
            List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
            String id = editing != null ? editing.id : uniqueSourceId(list, name);
            NixStoreLogic.SourceSpec spec = new NixStoreLogic.SourceSpec(
                id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, idxUrl, strip, cacheId, false);
            boolean indexChanged = editing != null && editing.indexConfigChanged(spec);
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveCustomSources(this, list);
            if (indexChanged) {
                states.remove(spec.id);
                counts.remove(spec.id);
                Toast.makeText(this, I18n.t(S.source_saved_cleared), Toast.LENGTH_LONG).show();
            }
            cacheTouched[0] = false;
            dlg.dismiss();
            render();
            if (indexChanged) {
                Context app = getApplicationContext();
                String sid = spec.id;
                Thread t = new Thread(() -> {
                    NixStoreRepo.deleteCustomSourceState(app, sid);
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) reloadStatusesAsync();
                    });
                }, "DelSourceState");
                t.setDaemon(true);
                t.start();
            } else {
                reloadStatusesAsync();
            }
        }));
        dlg.show();
    }

    private void confirmDeleteSource(NixStoreLogic.SourceSpec spec) {
        List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(this);
        MirrorLogic.ExtraCacheSpec linked = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), spec.cacheId);
        int others = linked != null ? NixStoreLogic.countSourcesUsingCache(all, linked.id, spec.id) : 0;

        String msg = I18n.t(S.source_del_msg_base);
        if (linked != null && linked.builtin) {
            msg += "\n\n" + I18n.t(S.source_del_msg_builtin_cache, linked.displayName());
        } else if (linked != null && others > 0) {
            msg += "\n\n" + I18n.p(S.source_del_msg_shared_cache_one, S.source_del_msg_shared_cache_other,
                others, linked.displayName(), others);
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(12), dp(22), dp(4));
        box.addView(UiKit.text(this, msg, 13.5f, p.textSecondary, UiKit.SANS));

        final CheckBox rmCacheCb;
        if (linked != null && !linked.builtin && others == 0) {
            rmCacheCb = new CheckBox(this);
            rmCacheCb.setText(I18n.t(S.source_del_cb_cache, linked.displayName()));
            rmCacheCb.setChecked(false);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.topMargin = dp(12);
            box.addView(rmCacheCb, clp);
        } else {
            rmCacheCb = null;
        }

        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.source_del_title, spec.name))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_delete), (d, w) -> {
                List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
                list.removeIf(x -> x.id.equals(spec.id));
                Distro.saveCustomSources(this, list);
                Context app = getApplicationContext();
                String sid = spec.id;
                Thread delT = new Thread(() -> NixStoreRepo.deleteCustomSourceState(app, sid), "DelSourceState");
                delT.setDaemon(true);
                delT.start();
                states.remove(spec.id);
                counts.remove(spec.id);
                if (spec.id.equals(Distro.getLastStoreSource(this))) {
                    Distro.setLastStoreSource(this, NixStoreLogic.DEFAULT_SOURCE_ID);
                }
                if (rmCacheCb != null && rmCacheCb.isChecked() && linked != null) {
                    List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);
                    extras.removeIf(c -> c.id.equals(linked.id));
                    Distro.saveExtraCaches(this, extras);
                    MirrorsActivity.syncCachesWithNotice(this, I18n.t(S.source_deleted_with_cache));
                } else {
                    Toast.makeText(this, I18n.t(S.source_deleted, spec.name), Toast.LENGTH_SHORT).show();
                }
                render();
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static String uniqueSourceId(List<NixStoreLogic.SourceSpec> list, String name) {
        String base = NixStoreLogic.sanitizeSourceId(name);
        if (base.isEmpty() || NixStoreLogic.isBuiltinSourceId(base)) base = "src";
        String cand = base;
        int n = 2;
        while (true) {
            boolean used = NixStoreLogic.isBuiltinSourceId(cand);
            for (NixStoreLogic.SourceSpec s : list) if (s.id.equals(cand)) { used = true; break; }
            if (!used) return cand;
            cand = base + "-" + (n++);
        }
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
