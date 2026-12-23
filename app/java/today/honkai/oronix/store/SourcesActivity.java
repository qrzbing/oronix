package today.honkai.oronix.store;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.UiKit;

/** Dedicated page for managing Nix store package sources and linking global extra binary caches. */
public final class SourcesActivity extends OronixActivity {
    private static final String CACHE_NEW_KEY = "__new__";

    private static final class LoadResult {
        final Map<String, NixStoreLogic.SourceState> states;
        final Map<String, Integer> counts;
        LoadResult(Map<String, NixStoreLogic.SourceState> states, Map<String, Integer> counts) {
            this.states = states;
            this.counts = counts;
        }
    }

    private final AtomicInteger loadGen = new AtomicInteger();
    private Map<String, NixStoreLogic.SourceState> states = new HashMap<>();
    private Map<String, Integer> counts = new HashMap<>();

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.source_title), I18n.t(S.source_subtitle), false);

        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.source_add_custom_cd));
        add.setOnClickListener(v -> showSourceDialog(null));
        page.rightActions.addView(add);

        render();
    }

    @Override
    protected void onOronixResume() {
        render();
        reloadStatusesAsync();
    }

    private void reloadStatusesAsync() {
        int gen = loadGen.incrementAndGet();
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(app);
            Map<String, NixStoreLogic.SourceState> nextStates = new HashMap<>();
            Map<String, Integer> nextCounts = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : all) {
                NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, s.id);
                nextStates.put(s.id, st);
                nextCounts.put(s.id, NixStoreRepo.countIndexedPackages(app, st));
            }
            return new LoadResult(nextStates, nextCounts);
        }, res -> {
            if (gen != loadGen.get()) return;
            states = res.states;
            counts = res.counts;
            render();
        }, null);
    }

    private void render() {
        page.col.removeAllViews();
        List<NixStoreLogic.SourceSpec> custom = StorePrefs.getCustomSources(this);
        List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();

        int enabledCaches = 0;
        for (MirrorLogic.ExtraCacheSpec c : extras) if (c.enabled && !c.url.isEmpty()) enabledCaches++;
        String activeMirrorName = MirrorLogic.displayName(PrefsStore.activeMirror(this));
        String cacheSub = extras.isEmpty()
            ? I18n.t(S.source_cache_summary_none, activeMirrorName)
            : I18n.t(S.source_cache_summary_some, activeMirrorName, enabledCaches, extras.size());

        FormBuilder.into(this, p, page.col)
            .section(I18n.t(S.source_sec_builtin), card -> {
                for (NixStoreLogic.SourceSpec b : builtins) {
                    card.nav(b.name, builtinSubtitle(b, extras), () -> showBuiltinInfo(b));
                }
            })
            .section(I18n.t(S.source_sec_custom), card -> {
                if (custom.isEmpty()) {
                    card.nav(I18n.t(S.source_add_flake), I18n.t(S.source_add_flake_sub), () -> showSourceDialog(null));
                } else {
                    for (NixStoreLogic.SourceSpec spec : custom) {
                        addCustomRow(card, spec, extras);
                    }
                    card.nav(I18n.t(S.source_add_flake), null, () -> showSourceDialog(null));
                }
            })
            .section(I18n.t(S.source_sec_mirrors_caches), card -> card
                .nav(I18n.t(S.source_manage_mirrors_caches), cacheSub,
                    () -> startActivity(new Intent(this, MirrorsActivity.class))))
            .footer(I18n.t(S.source_footer_note));
    }

    private String builtinSubtitle(NixStoreLogic.SourceSpec b, List<MirrorLogic.ExtraCacheSpec> extras) {
        if (b.isChannel()) {
            return I18n.t(S.source_builtin_channel_sub, formatStatus(b.id));
        }
        StringBuilder sb = new StringBuilder();
        sb.append(b.flakeUrl).append('\n').append(I18n.t(S.source_builtin_flake_prefix, formatStatus(b.id)));
        MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, b.cacheId);
        if (cache != null) {
            sb.append('\n').append(I18n.t(S.source_cache_line, cache.displayName()));
            if (!cache.enabled) sb.append(I18n.t(S.source_cache_disabled_suffix));
        }
        return sb.toString();
    }

    private void addCustomRow(FormBuilder.CardBuilder card, NixStoreLogic.SourceSpec spec,
                              List<MirrorLogic.ExtraCacheSpec> extras) {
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
        card.row(spec.name, sub.toString(), dots, () -> showSourceDialog(spec));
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
            msg = I18n.t(S.source_info_channel, revStr, countStr, MirrorLogic.displayName(PrefsStore.activeMirror(this)));
        } else {
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), spec.cacheId);
            String cacheStr = cache == null ? I18n.t(S.common_none)
                : (cache.displayName() + I18n.t(cache.enabled ? S.source_cache_enabled_suffix : S.source_cache_disabled_suffix) + " · " + cache.url);
            msg = I18n.t(S.source_info_flake, spec.flakeUrl, revStr, countStr, cacheStr);
        }
        TextView msgTv = UiKit.text(this, msg, 14f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, msgTv);
        if (spec.isFlake() && !spec.cacheId.isEmpty()) {
            sd.addSecondaryAction(p, I18n.t(S.source_manage_caches), () -> {
                sd.dismiss();
                startActivity(new Intent(this, MirrorsActivity.class));
            });
        }
        sd.addPrimaryAction(p, I18n.t(S.common_ok), sd::dismiss);
        sd.show();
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

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.mirror_field_name),
            I18n.t(S.source_field_name_hint), editing != null ? editing.name : "", false);
        box.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.InputField flakeField = UiKit.inputField(this, p, I18n.t(S.source_field_flake_url),
            I18n.t(S.source_field_flake_hint), editing != null ? editing.flakeUrl : "", false);
        flakeField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(flakeField.root, UiKit.lpMatchWrap(this, 10, 0));

        /* Optional linked global binary cache */
        final String[] selectedCacheId = { "" };
        if (editing != null && MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), editing.cacheId) != null) {
            selectedCacheId[0] = editing.cacheId;
        }
        final boolean[] cacheTouched = { false };

        LinearLayout cacheHeader = new LinearLayout(this);
        cacheHeader.setOrientation(LinearLayout.HORIZONTAL);
        cacheHeader.setGravity(Gravity.CENTER_VERTICAL);
        cacheHeader.setPadding(dp(2), dp(14), dp(2), dp(6));
        TextView cacheLabel = UiKit.text(this, I18n.t(S.source_cache_label), 12.5f, p.textSecondary, UiKit.SANS_MED);
        cacheHeader.addView(cacheLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView editCacheBtn = UiKit.text(this, I18n.t(S.source_cache_edit), 12.5f, p.accentText, UiKit.SANS_MED);
        editCacheBtn.setPadding(dp(8), dp(2), dp(2), dp(2));
        editCacheBtn.setClickable(true);
        cacheHeader.addView(editCacheBtn);
        box.addView(cacheHeader);

        LinearLayout cacheBox = new LinearLayout(this);
        cacheBox.setOrientation(LinearLayout.HORIZONTAL);
        cacheBox.setGravity(Gravity.CENTER_VERTICAL);
        cacheBox.setMinimumHeight(dp(44));
        cacheBox.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 12f));
        cacheBox.setPadding(dp(14), dp(10), dp(10), dp(10));
        cacheBox.setClickable(true);
        cacheBox.setFocusable(true);
        TextView cacheText = UiKit.text(this, "", 13.5f, p.textPrimary, UiKit.SANS);
        cacheBox.addView(cacheText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cacheBox.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
        box.addView(cacheBox, UiKit.lpMatchWrap(this, 0, 0));

        Runnable updateCacheBox = () -> {
            MirrorLogic.ExtraCacheSpec c = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), selectedCacheId[0]);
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
            List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
            SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.source_cache_pick_title))
                .addOption("", I18n.t(S.source_cache_none_opt), null)
                .selectedKey(selectedCacheId[0]);
            for (MirrorLogic.ExtraCacheSpec c : extras) {
                sb.addOption(c.id, c.displayName(),
                    c.url + (c.enabled ? "" : I18n.t(S.source_cache_disabled_suffix)));
            }
            sb.addOption(SelectionDialog.Option.withIcon(CACHE_NEW_KEY, I18n.t(S.source_cache_new_opt), null, R.drawable.ic_add))
                .onSelect(opt -> {
                    if (CACHE_NEW_KEY.equals(opt.key)) {
                        MirrorsActivity.showExtraCacheDialog(this, p, null,
                            I18n.t(S.source_cache_create_note),
                            created -> {
                                selectedCacheId[0] = created.id;
                                cacheTouched[0] = true;
                                updateCacheBox.run();
                            });
                    } else {
                        selectedCacheId[0] = opt.key;
                        updateCacheBox.run();
                    }
                })
                .show();
        });

        editCacheBtn.setOnClickListener(v -> {
            MirrorLogic.ExtraCacheSpec cur = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), selectedCacheId[0]);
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
        advToggle.setPadding(dp(2), dp(14), dp(2), dp(6));
        advToggle.setClickable(true);
        box.addView(advToggle);

        LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        UiKit.InputField idxField = UiKit.inputField(this, p, I18n.t(S.source_field_index_url),
            I18n.t(S.source_field_index_hint), editing != null ? editing.indexUrl : "", false);
        idxField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advBox.addView(idxField.root, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.InputField stripField = UiKit.inputField(this, p, I18n.t(S.source_field_strip),
            I18n.t(S.source_field_strip_hint), editing != null ? editing.attrStripPrefix : "", false);
        advBox.addView(stripField.root, UiKit.lpMatchWrap(this, 10, 0));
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

        ScrollView sv = UiKit.cappedScrollView(this, 0.65f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p,
            I18n.t(editing != null ? S.source_edit_title : S.source_add_flake), sv);
        sd.dialog.setOnDismissListener(d -> {
            if (cacheTouched[0]) render();
        });
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError(I18n.t(S.source_err_name_empty));
                return;
            }
            String flakeUrl = NixStoreLogic.normalizeFlakeUrl(flakeField.getText());
            if (flakeUrl.isEmpty()) {
                flakeField.setError(I18n.t(S.source_err_flake_invalid));
                return;
            }
            String idxRaw = idxField.getTrimmed();
            String idxUrl = idxRaw.isEmpty() ? "" : MirrorLogic.normalizeUrl(idxRaw);
            if (!idxRaw.isEmpty() && idxUrl.isEmpty()) {
                advOpen[0] = true;
                syncAdv.run();
                idxField.setError(I18n.t(S.source_err_index_invalid));
                return;
            }
            String strip = stripField.getTrimmed();
            String cacheId = selectedCacheId[0];
            if (!cacheId.isEmpty() && MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), cacheId) == null) {
                cacheId = "";
            }
            List<NixStoreLogic.SourceSpec> list = StorePrefs.getCustomSources(this);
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
            StorePrefs.saveCustomSources(this, list);
            if (indexChanged) {
                states.remove(spec.id);
                counts.remove(spec.id);
                Toast.makeText(this, I18n.t(S.source_saved_cleared), Toast.LENGTH_LONG).show();
            }
            cacheTouched[0] = false;
            sd.dismiss();
            render();
            if (indexChanged) {
                Context app = getApplicationContext();
                String sid = spec.id;
                AsyncActionRunner.runAsync(this, () -> {
                    NixStoreRepo.deleteCustomSourceState(app, sid);
                    return null;
                }, ignored -> reloadStatusesAsync(), null);
            } else {
                reloadStatusesAsync();
            }
        });
        sd.show();
    }

    private void confirmDeleteSource(NixStoreLogic.SourceSpec spec) {
        List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(this);
        MirrorLogic.ExtraCacheSpec linked = MirrorLogic.findExtraCacheById(PrefsStore.getExtraCaches(this), spec.cacheId);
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
        TextView msgTv = UiKit.text(this, msg, 13.5f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        box.addView(msgTv);

        final CheckBox rmCacheCb;
        if (linked != null && !linked.builtin && others == 0) {
            rmCacheCb = new CheckBox(this);
            rmCacheCb.setText(I18n.t(S.source_del_cb_cache, linked.displayName()));
            rmCacheCb.setTextColor(p.textPrimary);
            rmCacheCb.setTextSize(13.5f);
            rmCacheCb.setChecked(false);
            box.addView(rmCacheCb, UiKit.lpMatchWrap(this, 12, 0));
        } else {
            rmCacheCb = null;
        }

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.source_del_title, spec.name), box);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addDangerAction(p, I18n.t(S.common_delete), () -> {
            sd.dismiss();
            List<NixStoreLogic.SourceSpec> list = StorePrefs.getCustomSources(this);
            list.removeIf(x -> x.id.equals(spec.id));
            StorePrefs.saveCustomSources(this, list);
            Context app = getApplicationContext();
            String sid = spec.id;
            AsyncActionRunner.runBackground(() -> NixStoreRepo.deleteCustomSourceState(app, sid));
            states.remove(spec.id);
            counts.remove(spec.id);
            if (spec.id.equals(StorePrefs.getLastStoreSource(this))) {
                StorePrefs.setLastStoreSource(this, NixStoreLogic.DEFAULT_SOURCE_ID);
            }
            if (rmCacheCb != null && rmCacheCb.isChecked() && linked != null) {
                List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
                extras.removeIf(c -> c.id.equals(linked.id));
                PrefsStore.saveExtraCaches(this, extras);
                MirrorsActivity.syncCachesWithNotice(this, I18n.t(S.source_deleted_with_cache));
            } else {
                Toast.makeText(this, I18n.t(S.source_deleted, spec.name), Toast.LENGTH_SHORT).show();
            }
            render();
        });
        sd.show();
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
}
