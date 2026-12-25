package today.honkai.oronix.store;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.template.TemplateSourceLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

/**
 * Unified Package & Template Sources page:
 * 1. Built-in Nix Package Sources
 * 2. Custom Nix Flake Sources (with linked global binary caches)
 * 3. Template & Preset Sources (Official + up to 16 custom third-party catalogs)
 * 4. Download Acceleration cross-links (Primary Mirror & Binary Caches, Proxy & GitHub Acceleration)
 */
public final class SourcesActivity extends OronixActivity {
    private static final String CACHE_NEW_KEY = "__new__";
    private static final String ADD_FLAKE_KEY = "flake";
    private static final String ADD_TEMPLATE_KEY = "template";

    private static final class LoadResult {
        final Map<String, NixStoreLogic.SourceState> states;
        final Map<String, Integer> counts;
        final Map<String, Integer> tplCounts;
        final Map<String, Long> tplUpdatedMs;

        LoadResult(Map<String, NixStoreLogic.SourceState> states, Map<String, Integer> counts,
                   Map<String, Integer> tplCounts, Map<String, Long> tplUpdatedMs) {
            this.states = states;
            this.counts = counts;
            this.tplCounts = tplCounts;
            this.tplUpdatedMs = tplUpdatedMs;
        }
    }

    private final AtomicInteger loadGen = new AtomicInteger();
    private Map<String, NixStoreLogic.SourceState> states = new HashMap<>();
    private Map<String, Integer> counts = new HashMap<>();
    private Map<String, Integer> tplCounts = new HashMap<>();
    private Map<String, Long> tplUpdatedMs = new HashMap<>();
    private boolean tplMetaLoaded;
    private int pendingScrollY = -1;

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    private static final class BatchOutcome {
        final String name;
        final boolean isNix;
        final boolean success;
        final boolean updated;
        final String shortRev;
        final int count;
        final String error;

        BatchOutcome(String name, boolean isNix, boolean success, boolean updated,
                     String shortRev, int count, String error) {
            this.name = name != null ? name : "";
            this.isNix = isNix;
            this.success = success;
            this.updated = updated;
            this.shortRev = shortRev != null ? shortRev : "";
            this.count = count;
            this.error = error != null ? error : "";
        }
    }

    private static final class BatchRefreshResult {
        final List<BatchOutcome> outcomes;
        final boolean skippedNixNoInstance;
        final boolean cancelled;

        BatchRefreshResult(List<BatchOutcome> outcomes, boolean skippedNixNoInstance, boolean cancelled) {
            this.outcomes = outcomes;
            this.skippedNixNoInstance = skippedNixNoInstance;
            this.cancelled = cancelled;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.source_title), I18n.t(S.source_subtitle), false);

        ImageView refreshAll = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.source_refresh_all_cd));
        refreshAll.setOnClickListener(v -> refreshBatchSources(true, true));
        page.rightActions.addView(refreshAll);

        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.source_add_custom_cd));
        add.setOnClickListener(v -> showAddSourceChooser());
        page.rightActions.addView(add);

        render();
    }

    @Override
    protected void onOronixResume() {
        render();
        reloadStatusesAsync();
    }

    private ScrollView pageScrollView() {
        if (page == null || page.col == null) return null;
        ViewParent p1 = page.col.getParent();
        ViewParent p2 = p1 != null ? p1.getParent() : null;
        return p2 instanceof ScrollView ? (ScrollView) p2 : null;
    }

    private int amberBg() {
        return p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
    }

    private int amberFg() {
        return p.dark ? 0xFFFBBF24 : 0xFFB45309;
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
            Map<String, Integer> nextTplCounts = new HashMap<>();
            Map<String, Long> nextTplUpdated = new HashMap<>();
            for (TemplateSourceLogic.TemplateSourceSpec src : TemplateStore.listSources(app)) {
                nextTplCounts.put(src.id, TemplatesActivity.templateSourcePresetCount(app, src));
                nextTplUpdated.put(src.id, TemplatesActivity.templateSourceLastUpdatedAtMs(app, src.id));
            }
            return new LoadResult(nextStates, nextCounts, nextTplCounts, nextTplUpdated);
        }, res -> {
            if (gen != loadGen.get()) return;
            states = res.states;
            counts = res.counts;
            tplCounts = res.tplCounts;
            tplUpdatedMs = res.tplUpdatedMs;
            tplMetaLoaded = true;
            render();
        }, null);
    }

    private void showAddSourceChooser() {
        int customTplCount = TemplateStore.listCustomSources(this).size();
        SelectionDialog.builder(this, p, I18n.t(S.source_add_menu_title))
            .addOption(ADD_FLAKE_KEY, I18n.t(S.source_add_flake), I18n.t(S.source_add_flake_sub))
            .addOption(ADD_TEMPLATE_KEY, I18n.t(S.tpl_src_add_title),
                I18n.t(S.tpl_src_sec_custom_n, customTplCount, TemplateSourceLogic.MAX_CUSTOM_SOURCES))
            .onSelect(opt -> {
                if (ADD_FLAKE_KEY.equals(opt.key)) {
                    showSourceDialog(null);
                } else if (ADD_TEMPLATE_KEY.equals(opt.key)) {
                    showAddTemplateSourceDialog();
                }
            })
            .show();
    }

    private void render() {
        if (!isAlive() || page == null) return;
        ScrollView sv = pageScrollView();
        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : (sv != null ? sv.getScrollY() : 0);
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();

        List<NixStoreLogic.SourceSpec> custom = StorePrefs.getCustomSources(this);
        List<MirrorLogic.ExtraCacheSpec> extras = PrefsStore.getExtraCaches(this);
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();
        List<TemplateSourceLogic.TemplateSourceSpec> customTemplateSources = TemplateStore.listCustomSources(this);

        int enabledCaches = 0;
        for (MirrorLogic.ExtraCacheSpec c : extras) if (c.enabled && !c.url.isEmpty()) enabledCaches++;
        String activeMirrorName = MirrorLogic.displayName(PrefsStore.activeMirror(this));
        String cacheSub = extras.isEmpty()
            ? I18n.t(S.source_cache_summary_none, activeMirrorName)
            : I18n.t(S.source_cache_summary_some, activeMirrorName, enabledCaches, extras.size());

        String proxy = PrefsStore.getProxy(this);
        String netSub = I18n.t(S.main_set_network_sub,
            proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
            PrefsStore.githubMirrorSummaryLabel(this, proxy));

        FormBuilder fb = FormBuilder.into(this, p, page.col);

        /* 1. Built-in Nix Package Sources (+ one-tap update all Nix sources) */
        addSectionHeaderWithAction(I18n.t(S.source_sec_builtin), I18n.t(S.source_refresh_all_nix_btn),
            18, () -> refreshBatchSources(true, false));
        fb.card(0, card -> {
            for (NixStoreLogic.SourceSpec b : builtins) {
                addBuiltinRow(card, b, extras);
            }
        });

        /* 2. Custom Nix Flake Sources */
        fb.section(I18n.t(S.source_sec_custom), card -> {
            if (custom.isEmpty()) {
                card.nav(I18n.t(S.source_add_flake), I18n.t(S.source_add_flake_sub), () -> showSourceDialog(null));
            } else {
                for (NixStoreLogic.SourceSpec spec : custom) {
                    addCustomRow(card, spec, extras);
                }
                card.nav(I18n.t(S.source_add_flake), null, () -> showSourceDialog(null));
            }
        });

        /* 3. Template & Preset Sources (+ one-tap update all template sources) */
        addSectionHeaderWithAction(I18n.t(S.source_sec_template_sources), I18n.t(S.source_refresh_all_tpl_btn),
            18, () -> refreshBatchSources(false, true));
        fb.card(0, card -> {
            TemplateSourceLogic.TemplateSourceSpec official = TemplateSourceLogic.officialSource();
            long offUpdated = tplUpdatedMs.containsKey(official.id) ? tplUpdatedMs.get(official.id) : 0L;
            int offCount = tplCounts.containsKey(official.id) ? tplCounts.get(official.id) : 0;
            String offMeta = tplMetaLoaded
                ? (I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, offCount, offCount)
                    + " · " + (offUpdated > 0L ? I18n.t(S.tpl_src_updated_at, formatTime(offUpdated))
                        : I18n.t(S.tpl_subtitle_seed_short)))
                : I18n.t(S.common_preparing);
            card.custom(buildTemplateSourceRow(official, offMeta, true,
                () -> refreshSingleTemplateSource(official), null));

            for (TemplateSourceLogic.TemplateSourceSpec src : customTemplateSources) {
                boolean known = tplMetaLoaded && tplUpdatedMs.containsKey(src.id);
                int cnt = tplCounts.containsKey(src.id) ? tplCounts.get(src.id) : 0;
                long upd = tplUpdatedMs.containsKey(src.id) ? tplUpdatedMs.get(src.id) : 0L;
                String meta = !known
                    ? I18n.t(S.common_preparing)
                    : ((upd > 0L)
                        ? (I18n.p(S.tpl_src_preset_count_one, S.tpl_src_preset_count_other, cnt, cnt)
                            + " · " + I18n.t(S.tpl_src_updated_at, formatTime(upd)))
                        : I18n.t(S.tpl_src_not_cached));
                card.custom(buildTemplateSourceRow(src, meta, false,
                    () -> refreshSingleTemplateSource(src),
                    () -> confirmDeleteTemplateSource(src)));
            }

            if (customTemplateSources.size() < TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
                String addTplSub = customTemplateSources.isEmpty()
                    ? I18n.t(S.tpl_src_add_security_note)
                    : I18n.t(S.tpl_src_sec_custom_n, customTemplateSources.size(), TemplateSourceLogic.MAX_CUSTOM_SOURCES);
                card.nav(I18n.t(S.tpl_src_add_title), addTplSub, this::showAddTemplateSourceDialog);
            } else {
                card.info(
                    I18n.t(S.tpl_src_sec_custom_n, customTemplateSources.size(), TemplateSourceLogic.MAX_CUSTOM_SOURCES),
                    I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
            }
        });

        /* 4. Download Acceleration */
        fb.section(I18n.t(S.source_sec_download_accel), card -> card
                .nav(I18n.t(S.mirror_title), cacheSub,
                    () -> startActivity(new Intent(this, MirrorsActivity.class)))
                .nav(I18n.t(S.source_proxy_github_title), netSub,
                    () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK))))
            .footer(I18n.t(S.source_footer_note));

        if (sv != null && savedScrollY > 0) {
            sv.post(() -> {
                int targetY = pendingScrollY;
                pendingScrollY = -1;
                if (targetY > 0 && isAlive()) sv.scrollTo(0, targetY);
            });
        } else {
            pendingScrollY = -1;
        }
    }

    private void addSectionHeaderWithAction(String title, String actionLabel, int topMarginDp, Runnable onAction) {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = UiKit.lpMatchWrap(this, topMarginDp, 8);
        hlp.setMarginStart(dp(4));
        hlp.setMarginEnd(dp(4));
        TextView titleTv = UiKit.text(this, title, 12.5f, p.textSecondary, UiKit.SANS_MED);
        hdr.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (actionLabel != null && !actionLabel.isEmpty() && onAction != null) {
            LinearLayout pill = UiKit.pill(this, actionLabel, p.accentSoft, p.accentText,
                R.drawable.ic_refresh, 26, 11.5f, 999f);
            pill.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 999f));
            pill.setClickable(true);
            pill.setFocusable(true);
            pill.setOnClickListener(v -> onAction.run());
            hdr.addView(pill, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        page.col.addView(hdr, hlp);
    }

    private ImageView makeRefreshButton(Runnable onClick) {
        ImageView ref = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.accentText, I18n.t(S.store_refresh_source_cd));
        ref.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        ref.setPadding(dp(7), dp(7), dp(7), dp(7));
        ref.setOnClickListener(v -> { if (onClick != null) onClick.run(); });
        return ref;
    }

    /* ======================== NIX PACKAGE SOURCES ======================== */

    private void addBuiltinRow(FormBuilder.CardBuilder card, NixStoreLogic.SourceSpec b,
                               List<MirrorLogic.ExtraCacheSpec> extras) {
        ImageView ref = makeRefreshButton(() -> refreshSingleNixSource(b));
        card.row(b.name, builtinSubtitle(b, extras), ref, () -> showBuiltinInfo(b));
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
        LinearLayout trailing = new LinearLayout(this);
        trailing.setOrientation(LinearLayout.HORIZONTAL);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        trailing.addView(makeRefreshButton(() -> refreshSingleNixSource(spec)));

        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(v -> showSourceMenu(v, spec));
        trailing.addView(dots, UiKit.lpWrap(this, 2, 0, 0, 0));

        StringBuilder sub = new StringBuilder();
        sub.append(spec.flakeUrl).append('\n').append(formatStatus(spec.id));
        MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, spec.cacheId);
        if (cache != null) {
            sub.append('\n').append(I18n.t(S.source_cache_line, cache.displayName()));
            if (!cache.enabled) sub.append(I18n.t(S.source_cache_disabled_suffix));
        }
        card.row(spec.name, sub.toString(), trailing, () -> showSourceDialog(spec));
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
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.source_refresh_one_btn), () -> {
            sd.dismiss();
            refreshSingleNixSource(spec);
        });
        sd.show();
    }

    private void showSourceMenu(View anchor, NixStoreLogic.SourceSpec spec) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 3, 0, I18n.t(S.source_refresh_one_btn));
        pm.getMenu().add(0, 1, 1, I18n.t(S.common_edit));
        pm.getMenu().add(0, 2, 2, I18n.t(S.common_delete));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 3) refreshSingleNixSource(spec);
            else if (item.getItemId() == 1) showSourceDialog(spec);
            else if (item.getItemId() == 2) confirmDeleteSource(spec);
            return true;
        });
        pm.show();
    }

    /* ======================== DIRECT & BATCH SOURCE REFRESH ======================== */

    private static Instance pickHelperNixInstance(Context app) {
        Instance fallback = null;
        for (Instance inst : InstanceStore.list(app)) {
            if (inst == null || !new File(inst.rootfsDir(), "usr/bin/nix").exists()) continue;
            boolean usesGlobalMirror = inst.mirrorId == null || inst.mirrorId.trim().isEmpty();
            boolean usesGlobalProxy = inst.proxy == null || inst.proxy.trim().isEmpty();
            if (usesGlobalMirror && usesGlobalProxy) return inst;
            if (fallback == null) fallback = inst;
        }
        return fallback;
    }

    private void refreshSingleNixSource(NixStoreLogic.SourceSpec spec) {
        if (spec == null) return;
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.store_op_refresh),
            I18n.t(S.tpl_refreshing_source, spec.name), true, I18n.t(S.store_op_refresh),
            (cancel, progress) -> {
                Instance helper = pickHelperNixInstance(app);
                if (helper == null) {
                    throw new IOException(I18n.t(S.source_refresh_no_nix_instance));
                }
                return NixStoreRepo.refreshSource(app, helper, spec.id, cancel,
                    line -> progress.onStage(line, 0));
            },
            res -> {
                if (res != null && res.source != null) {
                    states.put(spec.id, res.source);
                    counts.put(spec.id, res.packageCount);
                }
                render();
                reloadStatusesAsync();
                if (res != null) {
                    String msg;
                    if (!res.revChanged) {
                        msg = I18n.t(S.store_refresh_latest, res.source.shortRev(), res.packageCount);
                    } else if (res.previousRev.isEmpty()) {
                        msg = I18n.t(S.store_refresh_fetched, res.source.shortRev(), res.packageCount);
                    } else {
                        msg = I18n.t(S.store_refresh_updated, NixStoreLogic.shortRev(res.previousRev),
                            res.source.shortRev(), res.packageCount);
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                }
            },
            this::reloadStatusesAsync,
            e -> showRefreshErrorDialog(I18n.t(S.store_op_refresh),
                e.getMessage() != null ? e.getMessage() : e.toString()));
    }

    private void refreshBatchSources(boolean includeNix, boolean includeTemplates) {
        Context app = getApplicationContext();
        String title = includeNix && includeTemplates
            ? I18n.t(S.source_refresh_all_title)
            : (includeNix ? I18n.t(S.source_refresh_all_nix_title) : I18n.t(S.source_refresh_all_tpl_title));
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), true, title,
            (cancel, progress) -> {
                List<NixStoreLogic.SourceSpec> nixSources = includeNix
                    ? NixStoreRepo.allSources(app) : new ArrayList<>();
                List<TemplateSourceLogic.TemplateSourceSpec> tplSources = includeTemplates
                    ? TemplateStore.listSources(app) : new ArrayList<>();
                Instance helper = includeNix ? pickHelperNixInstance(app) : null;
                boolean skippedNixNoInst = includeNix && helper == null;
                if (includeNix && !includeTemplates && helper == null) {
                    throw new IOException(I18n.t(S.source_refresh_no_nix_instance));
                }

                int totalSteps = (skippedNixNoInst ? 0 : nixSources.size()) + tplSources.size();
                int step = 0;
                List<BatchOutcome> outcomes = new ArrayList<>(Math.max(1, totalSteps));
                boolean cancelled = false;

                if (includeNix && helper != null) {
                    for (NixStoreLogic.SourceSpec s : nixSources) {
                        if (cancel != null && cancel.isCancelled()) {
                            cancelled = true;
                            break;
                        }
                        step++;
                        final int curStep = step;
                        final int allSteps = Math.max(1, totalSteps);
                        progress.onStage(I18n.t(S.source_refresh_step, curStep, allSteps, s.name), 0);
                        try {
                            NixStoreRepo.RefreshResult r = NixStoreRepo.refreshSource(app, helper, s.id, cancel,
                                line -> progress.onStage(
                                    I18n.t(S.source_refresh_step_detail, curStep, allSteps, s.name, line), 0));
                            outcomes.add(new BatchOutcome(s.name, true, true, r.revChanged,
                                r.source.shortRev(), r.packageCount, ""));
                        } catch (HttpClient.CancelledException ce) {
                            cancelled = true;
                            break;
                        } catch (Throwable e) {
                            if (cancel != null && cancel.isCancelled()) {
                                cancelled = true;
                                break;
                            }
                            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                            outcomes.add(new BatchOutcome(s.name, true, false, false, "", 0, msg));
                        }
                    }
                }

                if (includeTemplates && !cancelled) {
                    boolean refreshedOfficial = false;
                    for (TemplateSourceLogic.TemplateSourceSpec src : tplSources) {
                        if (cancel != null && cancel.isCancelled()) {
                            cancelled = true;
                            break;
                        }
                        step++;
                        progress.onStage(I18n.t(S.source_refresh_step, step, Math.max(1, totalSteps), src.name), 0);
                        try {
                            TemplateStore.RefreshResult r = TemplatesActivity.refreshTemplateSource(app, src, cancel);
                            if (src.isOfficial()) refreshedOfficial = true;
                            outcomes.add(new BatchOutcome(src.name, false, true, !r.notModified, "", r.count, ""));
                        } catch (HttpClient.CancelledException ce) {
                            cancelled = true;
                            break;
                        } catch (Throwable e) {
                            if (cancel != null && cancel.isCancelled()) {
                                cancelled = true;
                                break;
                            }
                            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                            outcomes.add(new BatchOutcome(src.name, false, false, false, "", 0, msg));
                        }
                    }
                    if (refreshedOfficial && (cancel == null || !cancel.isCancelled())) {
                        AppCompatStore.refreshBestEffort(app, cancel);
                    }
                    UpdateHubStore.refreshSnapshotAsync(app);
                }

                return new BatchRefreshResult(outcomes, skippedNixNoInst, cancelled);
            },
            res -> {
                reloadStatusesAsync();
                if (res == null || res.cancelled) return;
                int total = res.outcomes.size();
                int updated = 0;
                int failed = 0;
                for (BatchOutcome o : res.outcomes) {
                    if (!o.success) failed++;
                    else if (o.updated) updated++;
                }
                if (failed == 0 && !res.skippedNixNoInstance) {
                    if (updated == 0) {
                        Toast.makeText(this, I18n.t(S.source_refresh_all_up_to_date, total), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, I18n.t(S.source_refresh_all_done_toast, updated, total), Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                StringBuilder sb = new StringBuilder();
                if (res.skippedNixNoInstance) {
                    sb.append(I18n.t(S.source_refresh_skipped_no_nix));
                }
                for (BatchOutcome o : res.outcomes) {
                    if (sb.length() > 0) sb.append('\n');
                    if (!o.success) {
                        sb.append(I18n.t(S.source_refresh_row_failed, o.name, o.error));
                    } else if (o.isNix) {
                        sb.append(o.updated
                            ? I18n.t(S.source_refresh_row_updated_nix, o.name, o.shortRev, o.count)
                            : I18n.t(S.source_refresh_row_latest_nix, o.name, o.shortRev, o.count));
                    } else {
                        sb.append(o.updated
                            ? I18n.t(S.source_refresh_row_updated_tpl, o.name, o.count)
                            : I18n.t(S.source_refresh_row_latest_tpl, o.name));
                    }
                }
                if (failed > 0) {
                    showRefreshErrorDialog(I18n.t(S.source_refresh_summary_title), sb.toString());
                } else {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.source_refresh_summary_title),
                        sb.toString(), I18n.t(S.common_ok), false, null);
                }
            },
            this::reloadStatusesAsync,
            e -> showRefreshErrorDialog(title, e.getMessage() != null ? e.getMessage() : e.toString()));
    }

    private void showRefreshErrorDialog(String title, String message) {
        TextView tv = UiKit.text(this, message, 13.5f, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(3), 1f);
        tv.setPadding(dp(2), 0, dp(2), 0);
        ScrollView sv = UiKit.cappedScrollView(this, 0.55f);
        sv.addView(tv);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, sv);
        sd.addSecondaryAction(p, I18n.t(S.source_proxy_github_title), () -> {
            sd.dismiss();
            startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
        });
        sd.addPrimaryAction(p, I18n.t(S.common_ok), sd::dismiss);
        sd.show();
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

    /* ======================== TEMPLATE / PRESET SOURCES ======================== */

    private View buildTemplateSourceRow(TemplateSourceLogic.TemplateSourceSpec src, String metaLine,
                                        boolean official, Runnable onRefresh, Runnable onDelete) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(12), dp(12), dp(12));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView nameTv = UiKit.text(this, src.name, 15f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.setMarginEnd(dp(6));
        head.addView(nameTv, nlp);
        head.addView(UiKit.pill(this, I18n.t(official ? S.tpl_badge_official : S.tpl_badge_third_party),
            official ? p.accentSoft : amberBg(), official ? p.accentText : amberFg(), 0, 19, 10f, 999f));
        texts.addView(head, UiKit.lpMatchWrap(this, 0, 0));

        TextView urlTv = UiKit.text(this, src.url, 11.5f, p.textSecondary, Typeface.MONOSPACE);
        urlTv.setPadding(0, dp(3), 0, 0);
        texts.addView(urlTv);

        TextView metaTv = UiKit.text(this, metaLine, 12f, p.textTertiary, UiKit.SANS);
        metaTv.setPadding(0, dp(2), 0, 0);
        texts.addView(metaTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(8));
        row.addView(texts, tlp);

        if (official) {
            ImageView refBtn = makeRefreshButton(onRefresh);
            row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> { if (onRefresh != null) onRefresh.run(); });
            row.addView(refBtn);
        } else {
            LinearLayout trailing = new LinearLayout(this);
            trailing.setOrientation(LinearLayout.HORIZONTAL);
            trailing.setGravity(Gravity.CENTER_VERTICAL);
            trailing.addView(makeRefreshButton(onRefresh));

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
            trailing.addView(dots, UiKit.lpWrap(this, 2, 0, 0, 0));
            row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> openMenu.onClick(dots));
            row.addView(trailing);
        }
        return row;
    }

    private void showAddTemplateSourceDialog() {
        List<TemplateSourceLogic.TemplateSourceSpec> curExisting = TemplateStore.listCustomSources(this);
        if (curExisting.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            Toast.makeText(this, I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES),
                Toast.LENGTH_LONG).show();
            return;
        }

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
            boolean dup = TemplatesActivity.officialCatalogUrl().equals(normUrl);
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
                (cancel, progress) -> {
                    TemplatesActivity.AddedTemplateSourceResult added =
                        TemplatesActivity.fetchAndAddTemplateSource(app, rawName, rawUrl, cancel);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    return added;
                },
                added -> {
                    tplCounts.put(added.source.id, added.refresh.count);
                    tplUpdatedMs.put(added.source.id, added.refresh.updatedAtMs);
                    render();
                    reloadStatusesAsync();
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

    private void refreshSingleTemplateSource(TemplateSourceLogic.TemplateSourceSpec src) {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.tpl_refreshing_title),
            I18n.t(S.tpl_refreshing_source, src.name), true, I18n.t(S.tpl_refresh_failed),
            (cancel, progress) -> {
                TemplateStore.RefreshResult res = TemplatesActivity.refreshTemplateSource(app, src, cancel);
                if (src.isOfficial()) AppCompatStore.refreshBestEffort(app, cancel);
                UpdateHubStore.refreshSnapshotAsync(app);
                return res;
            },
            res -> {
                if (!res.notModified) {
                    tplCounts.put(src.id, res.count);
                    if (res.updatedAtMs > 0L) tplUpdatedMs.put(src.id, res.updatedAtMs);
                }
                render();
                reloadStatusesAsync();
                Toast.makeText(this, res.notModified
                    ? I18n.t(S.tpl_src_refresh_up_to_date, src.name)
                    : I18n.p(S.tpl_src_refresh_updated_one, S.tpl_src_refresh_updated_other,
                        res.count, src.name, res.count), Toast.LENGTH_SHORT).show();
            },
            () -> {},
            e -> {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_refresh_failed), msg,
                    I18n.t(S.common_ok), false, null);
            });
    }

    private void confirmDeleteTemplateSource(TemplateSourceLogic.TemplateSourceSpec src) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.tpl_src_del_title, src.name),
            I18n.t(S.tpl_src_del_msg, src.url), I18n.t(S.common_delete), true, () -> {
                Context app = getApplicationContext();
                AsyncActionRunner.runAsync(this, () -> {
                    TemplatesActivity.removeTemplateSource(app, src.id);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    return Boolean.TRUE;
                }, ok -> {
                    tplCounts.remove(src.id);
                    tplUpdatedMs.remove(src.id);
                    render();
                    reloadStatusesAsync();
                    Toast.makeText(this, I18n.t(S.tpl_src_deleted_toast, src.name), Toast.LENGTH_SHORT).show();
                }, null);
            });
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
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
