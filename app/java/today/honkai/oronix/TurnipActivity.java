package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Dedicated page for downloading, updating, or importing host (Android) or guest (Linux) Turnip drivers. */
public final class TurnipActivity extends Activity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_AUTO_DUAL = "auto_dual";
    private static final String STATE_AUTO_DUAL_SHOWN = "auto_dual_shown";
    private static final int REQ_PICK_FILE = 401;

    private static final int HOST_STATE_NOT_TOUCHED = 0;
    private static final int HOST_STATE_IDLE = 1;
    private static final int HOST_STATE_RESTARTED_OK = 2;
    private static final int HOST_STATE_RESTART_FAILED = 3;
    private static final int HOST_STATE_WINDOWS_OPEN = 4;

    static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) {
            i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        }
        return i;
    }

    static Intent dualSetupIntent(Context ctx) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, true);
        i.putExtra(EXTRA_AUTO_DUAL, true);
        return i;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();

    private UiKit.Palette p;
    private int i18nVer;
    private LinearLayout col;
    private boolean isHost;
    private String instanceId;
    private boolean isArm64;

    private List<TurnipLogic.TurnipRelease> releases = new ArrayList<>();
    private List<TurnipLogic.TurnipRelease> otherReleases = new ArrayList<>();
    private String gpuRenderer = "";
    private String recommendedVariant = "";
    private boolean loading;
    private boolean fromCache;
    private boolean fromAtom;
    private String loadError = "";
    private String selectedVariant = "";
    private boolean variantInitialized;
    private boolean userPickedVariant;
    private boolean autoDual;
    private boolean autoDualShown;

    private Distro.CancelToken fetchCancel;
    private Distro.CancelToken activeOpCancel;
    private AlertDialog progressDlg;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);
        Intent in = getIntent();
        isHost = in != null && in.getBooleanExtra(EXTRA_IS_HOST, false);
        instanceId = (!isHost && in != null) ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        autoDual = (instanceId == null) && in != null && in.getBooleanExtra(EXTRA_AUTO_DUAL, false);
        if (savedInstanceState != null) {
            autoDualShown = savedInstanceState.getBoolean(STATE_AUTO_DUAL_SHOWN, false);
        }
        if (instanceId != null && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        isArm64 = "arm64-v8a".equals(Distro.deviceAbi());
        if (isArm64) {
            gpuRenderer = GpuDeviceProbe.cachedGpuRenderer();
            recommendedVariant = GpuDeviceProbe.recommendForCurrentDevice(gpuRenderer);
        }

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
        if (isArm64) {
            ImageView net = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.turnip_net_settings));
            net.setOnClickListener(v -> showNetworkDialog());
            topBar.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.turnip_refresh_list_cd));
            refresh.setOnClickListener(v -> fetchReleases(true));
            topBar.addView(refresh);
        }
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
        if (isArm64) fetchReleases(false);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(STATE_AUTO_DUAL_SHOWN, autoDualShown);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if ((UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) && activeOpCancel == null) {
            recreate();
            return;
        }
        render();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if ((UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) && activeOpCancel == null) recreate();
    }

    @Override
    protected void onDestroy() {
        fetchGen.incrementAndGet();
        if (fetchCancel != null) fetchCancel.cancel();
        if (activeOpCancel != null) activeOpCancel.cancel();
        if (progressDlg != null && progressDlg.isShowing()) progressDlg.dismiss();
        super.onDestroy();
    }

    private Instance currentInstance() {
        return instanceId != null ? InstanceStore.find(this, instanceId) : null;
    }

    private File targetFile(Instance inst) {
        if (isHost) return Distro.hostTurnipFile(this);
        return inst != null ? Distro.instanceTurnipFile(inst) : Distro.sharedTurnipFile(this);
    }

    private void render() {
        col.removeAllViews();
        Instance inst = currentInstance();
        if (instanceId != null && inst == null) {
            finish();
            return;
        }
        String slot = Distro.turnipSlot(isHost, inst);
        File file = targetFile(inst);
        String summary = Distro.turnipSummary(file);
        boolean hasFile = !summary.isEmpty();
        Distro.TurnipMeta meta = hasFile ? Distro.getTurnipMeta(this, file, slot) : null;
        String blockedErr = isHost ? Distro.hostTurnipBlockedError(this) : "";

        TextView title = UiKit.text(this, I18n.t(isHost ? S.turnip_title_host : S.turnip_title_guest),
            28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        String subtitle = isHost
            ? I18n.t(S.turnip_sub_host)
            : (inst != null
                ? I18n.t(S.turnip_sub_guest_inst, inst.name)
                : I18n.t(S.turnip_sub_guest_shared));
        boolean nonAdreno = TurnipLogic.isDetectedNonAdrenoGpu(isArm64, gpuRenderer, recommendedVariant);
        if (isArm64) {
            String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
            if (!recommendedVariant.isEmpty() && !hw.isEmpty()) {
                subtitle += "\n" + I18n.t(S.turnip_device_rec, hw, recommendedVariant);
            }
        }
        TextView sub = UiKit.text(this, subtitle, 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        if (nonAdreno) {
            addNonAdrenoNoticeCard();
        }

        if (!releases.isEmpty() && !variantInitialized) {
            variantInitialized = true;
            selectedVariant = TurnipLogic.pickDefaultVariant(
                meta != null ? meta.variant : "", recommendedVariant, collectVariants());
        }

        /* One-Tap Dual Setup (Host + Guest) card in global arm64 mode */
        if (instanceId == null && isArm64) {
            addDualSetupCard();
        }

        /* Current status & local actions */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.turnip_sec_status)));
        LinearLayout statusCard = UiKit.groupedCard(this, p);
        addStatusRow(statusCard, inst, hasFile, summary, meta, blockedErr);

        TurnipLogic.TurnipRelease latest = releases.isEmpty() ? null : releases.get(0);
        TurnipLogic.TurnipAsset updateAsset = null;
        if (latest != null && meta != null) {
            String updTag = MirrorLogic.pickTurnipUpdateTag(
                meta.repo, meta.tag, meta.variant, latest.tag, latest.variantNames());
            if (!updTag.isEmpty()) {
                updateAsset = meta.variant.isEmpty() ? latest.assets.get(0) : latest.findVariant(meta.variant);
            }
        }
        if (updateAsset != null) {
            TurnipLogic.TurnipAsset chosen = updateAsset;
            statusCard.addView(UiKit.hairline(this, p, 18));
            LinearLayout updBtn = UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText,
                R.drawable.ic_download, 28, 12f, 999f);
            statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_update_available, latest.tag),
                I18n.t(S.turnip_update_sub, meta.tag, chosen.variant, formatSize(chosen.size)),
                updBtn, v -> confirmDownload(latest, chosen, isHost, inst)));
        }
        addSyncOtherRow(statusCard, inst, meta, updateAsset != null);

        statusCard.addView(UiKit.hairline(this, p, 18));
        statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_import_custom),
            I18n.t(S.turnip_import_custom_sub),
            UiKit.chevron(this, p), v -> openFilePicker()));

        if (isHost && hasFile && !blockedErr.isEmpty()) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_reset_breaker),
                I18n.t(S.turnip_reset_breaker_sub),
                UiKit.chevron(this, p), v -> {
                    Distro.resetHostTurnipBreaker(getApplicationContext());
                    WaylandServer.clearCachedGpuFlags();
                    render();
                    Toast.makeText(this, I18n.t(S.turnip_breaker_reset_toast), Toast.LENGTH_SHORT).show();
                }));
        }

        if (hasFile) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            String rmTitle = I18n.t(isHost ? S.turnip_rm_host : (inst != null ? S.turnip_rm_inst : S.turnip_rm_shared));
            String rmSub = I18n.t(isHost ? S.turnip_rm_host_sub : (inst != null ? S.turnip_rm_inst_sub : S.turnip_rm_shared_sub));
            LinearLayout rmRow = UiKit.settingsRow(this, p, rmTitle, rmSub, null, v -> confirmRemove(inst));
            ((TextView) ((LinearLayout) rmRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            statusCard.addView(rmRow);
        }
        col.addView(statusCard, matchWrap());

        /* Online releases */
        addOnlineSection(meta);

        String footer = I18n.t(S.turnip_footer_base, MirrorLogic.TURNIP_DEFAULT_REPO,
                I18n.t(inst != null ? S.turnip_footer_proxy_inst : S.turnip_footer_proxy_global))
            + "\n" + I18n.t(isHost ? S.turnip_footer_host : S.turnip_footer_guest);
        TextView noteTv = UiKit.text(this, footer, 12f, p.textTertiary, UiKit.SANS);
        noteTv.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(noteTv);
    }

    private void addStatusRow(LinearLayout card, Instance inst, boolean hasFile, String summary,
                              Distro.TurnipMeta meta, String blockedErr) {
        String label = (meta != null && !meta.displayName().isEmpty()) ? meta.displayName() : "";
        String rowTitle;
        String rowSub;
        String pillText;
        int pillBg;
        int pillFg;

        if (isHost) {
            if (hasFile && !blockedErr.isEmpty()) {
                rowTitle = label.isEmpty() ? I18n.t(S.turnip_imported_custom) : label;
                rowSub = I18n.t(S.turnip_tripped_sub, blockedErr, summary);
                pillText = I18n.t(S.turnip_pill_tripped); pillBg = p.dangerSoft; pillFg = p.danger;
            } else if (hasFile) {
                rowTitle = label.isEmpty() ? I18n.t(S.turnip_installed_custom) : label;
                rowSub = summary
                    + (WaylandServer.isRunning() ? ("\n" + WaylandServer.gpuStatusLabel(this)) : "");
                pillText = I18n.t(S.turnip_pill_installed); pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                rowTitle = I18n.t(S.turnip_not_configured);
                rowSub = I18n.t(S.turnip_using_shm);
                pillText = I18n.t(S.turnip_pill_not_installed); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            }
        } else if (inst != null) {
            if (hasFile) {
                rowTitle = label.isEmpty() ? I18n.t(S.turnip_inst_override_title) : label;
                rowSub = summary + "\n" + I18n.t(S.turnip_inst_rebuild_note);
                pillText = I18n.t(S.turnip_pill_override); pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                String shared = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
                    Distro.turnipSlot(false, null));
                if (!shared.isEmpty()) {
                    rowTitle = I18n.t(S.turnip_inherit_shared);
                    rowSub = shared;
                    pillText = I18n.t(S.turnip_pill_inherited); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
                } else {
                    rowTitle = I18n.t(S.turnip_not_configured);
                    rowSub = I18n.t(S.turnip_using_mesa);
                    pillText = I18n.t(S.turnip_pill_not_installed); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
                }
            }
        } else {
            if (hasFile) {
                rowTitle = label.isEmpty() ? I18n.t(S.turnip_imported_custom) : label;
                rowSub = summary + "\n" + I18n.t(S.turnip_shared_rebuild_note);
                pillText = I18n.t(S.turnip_pill_installed); pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                rowTitle = I18n.t(S.turnip_not_configured);
                rowSub = I18n.t(S.turnip_using_mesa);
                pillText = I18n.t(S.turnip_pill_not_installed); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            }
        }

        LinearLayout badge = UiKit.pill(this, pillText, pillBg, pillFg, 0, 22, 11f, 999f);
        card.addView(UiKit.settingsRow(this, p, rowTitle, rowSub, badge, null));
    }

    private void addOnlineSection(Distro.TurnipMeta meta) {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = matchWrap();
        hlp.setMargins(dp(4), dp(18), dp(4), dp(8));
        TextView hTitle = UiKit.text(this, I18n.t(S.turnip_sec_online), 13f, p.textSecondary, UiKit.SANS_MED);
        hdr.addView(hTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        StringBuilder tagSb = new StringBuilder("Banners-Turnip");
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        String mirrorMode = Distro.getGithubMirrorMode(this);
        if (!effProxy.isEmpty()) tagSb.append(I18n.t(S.turnip_tag_proxy));
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) {
            tagSb.append(I18n.t(S.turnip_tag_mirror));
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            tagSb.append(I18n.t(S.turnip_tag_auto_mirror));
        }
        if (loading) tagSb.append(I18n.t(S.turnip_tag_fetching));
        else {
            if (fromAtom) tagSb.append(I18n.t(S.turnip_tag_atom));
            if (fromCache) tagSb.append(I18n.t(S.turnip_tag_cached));
        }
        hdr.addView(UiKit.text(this, tagSb.toString(), 11.5f, p.textTertiary, UiKit.SANS));
        col.addView(hdr, hlp);

        if (!isArm64) {
            LinearLayout card = UiKit.groupedCard(this, p);
            card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_unsupported_arch),
                I18n.t(S.turnip_unsupported_arch_sub, Distro.deviceAbi()),
                null, null));
            col.addView(card, matchWrap());
            return;
        }

        if (releases.isEmpty()) {
            LinearLayout card = UiKit.groupedCard(this, p);
            if (loading) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(18), dp(16), dp(18), dp(16));
                ProgressBar pb = new ProgressBar(this);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(20), dp(20));
                plp.setMarginEnd(dp(12));
                row.addView(pb, plp);
                row.addView(UiKit.text(this, I18n.t(S.turnip_fetching_releases), 14f, p.textSecondary, UiKit.SANS));
                card.addView(row);
            } else {
                String err = loadError.isEmpty() ? I18n.t(S.turnip_no_matching_releases) : loadError;
                card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_fetch_failed), err, null, null));
                card.addView(UiKit.hairline(this, p, 18));
                LinearLayout retry = UiKit.settingsRow(this, p, I18n.t(S.common_retry), null,
                    UiKit.chevron(this, p), v -> fetchReleases(true));
                ((TextView) ((LinearLayout) retry.getChildAt(0)).getChildAt(0)).setTextColor(p.accentText);
                card.addView(retry);
                card.addView(UiKit.hairline(this, p, 18));
                card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_net_settings), networkSummary(inst),
                    UiKit.chevron(this, p), v -> showNetworkDialog()));
            }
            col.addView(card, matchWrap());
            return;
        }

        List<String> variants = collectVariants();
        if (!variantInitialized) {
            variantInitialized = true;
            selectedVariant = TurnipLogic.pickDefaultVariant(
                meta != null ? meta.variant : "", recommendedVariant, variants);
        }
        if (!selectedVariant.isEmpty() && !variants.contains(selectedVariant)) {
            selectedVariant = "";
        }

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(10));
        chips.addView(variantChip(I18n.t(S.turnip_chip_all), ""));
        for (String v : variants) {
            String lbl = v.equals(recommendedVariant) ? I18n.t(S.turnip_chip_rec, v) : v;
            LinearLayout chip = variantChip(lbl, v);
            chips.addView(chip, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        col.addView(hsv, matchWrap());

        if (selectedVariant.isEmpty()) {
            TurnipLogic.TurnipRelease latest = releases.get(0);
            String latestLbl = latest.date.isEmpty()
                ? I18n.t(S.turnip_latest_hdr, latest.tag)
                : I18n.t(S.turnip_latest_hdr_date, latest.tag, latest.date);
            col.addView(miniHeader(latestLbl, 4));
            LinearLayout latestCard = UiKit.groupedCard(this, p);
            for (int i = 0; i < latest.assets.size(); i++) {
                if (i > 0) latestCard.addView(UiKit.hairline(this, p, 18));
                TurnipLogic.TurnipAsset a = latest.assets.get(i);
                String desc = MirrorLogic.turnipVariantDesc(a.variant)
                    + (a.variant.equals(recommendedVariant) ? I18n.t(S.turnip_rec_suffix) : "")
                    + " · " + formatSize(a.size);
                latestCard.addView(buildAssetRow(latest, a, a.variant, desc, meta));
            }
            col.addView(latestCard, matchWrap());

            if (releases.size() > 1) {
                col.addView(miniHeader(I18n.t(S.turnip_history_hdr), 14));
                LinearLayout histCard = UiKit.groupedCard(this, p);
                for (int i = 1; i < releases.size(); i++) {
                    if (i > 1) histCard.addView(UiKit.hairline(this, p, 18));
                    TurnipLogic.TurnipRelease r = releases.get(i);
                    boolean isCurTag = meta != null && MirrorLogic.TURNIP_DEFAULT_REPO.equals(meta.repo)
                        && r.tag.equals(meta.tag);
                    int vn = r.assets.size();
                    String rSub = (r.date.isEmpty() ? "" : (r.date + " · "))
                        + I18n.p(S.turnip_variants_one, S.turnip_variants_other, vn, vn)
                        + (isCurTag ? I18n.t(S.turnip_installed_variant, meta.variant) : "");
                    histCard.addView(UiKit.settingsRow(this, p, r.tag, rSub,
                        UiKit.chevron(this, p), v -> showReleaseVariantsDialog(r)));
                }
                col.addView(histCard, matchWrap());
            }
        } else {
            col.addView(miniHeader(selectedVariant + " · " + MirrorLogic.turnipVariantDesc(selectedVariant), 4));
            LinearLayout listCard = UiKit.groupedCard(this, p);
            int shown = 0;
            for (int i = 0; i < releases.size(); i++) {
                TurnipLogic.TurnipRelease r = releases.get(i);
                TurnipLogic.TurnipAsset a = r.findVariant(selectedVariant);
                if (a == null) continue;
                if (shown > 0) listCard.addView(UiKit.hairline(this, p, 18));
                String rSub = (i == 0 ? I18n.t(S.turnip_latest_prefix) : "")
                    + (r.date.isEmpty() ? "" : (r.date + " · "))
                    + formatSize(a.size);
                listCard.addView(buildAssetRow(r, a, r.tag, rSub, meta));
                shown++;
            }
            col.addView(listCard, matchWrap());
        }
    }

    private View buildAssetRow(TurnipLogic.TurnipRelease rel, TurnipLogic.TurnipAsset asset,
                               String title, String subtitle, Distro.TurnipMeta meta) {
        boolean installed = meta != null
            && MirrorLogic.TURNIP_DEFAULT_REPO.equals(meta.repo)
            && rel.tag.equals(meta.tag)
            && asset.variant.equals(meta.variant);
        View trailing;
        if (installed) {
            trailing = UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
        } else {
            ImageView dl = new ImageView(this);
            dl.setImageResource(R.drawable.ic_download);
            dl.setImageTintList(ColorStateList.valueOf(p.accentText));
            dl.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
            trailing = dl;
        }
        return UiKit.settingsRow(this, p, title, subtitle, trailing,
            v -> confirmDownload(rel, asset, isHost, currentInstance()));
    }

    private LinearLayout variantChip(String label, String value) {
        boolean sel = value.equals(selectedVariant);
        LinearLayout chip = UiKit.pill(this, label,
            sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentText : p.textSecondary,
            0, 30, 12.5f, 999f);
        chip.setBackground(UiKit.rippleRound(this,
            sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentPressed : p.surfacePressed, 999f));
        chip.setPadding(dp(12), dp(4), dp(12), dp(4));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> {
            if (!sel) {
                userPickedVariant = true;
                selectedVariant = value;
                render();
            }
        });
        return chip;
    }

    private TextView miniHeader(String text, int topDp) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS_MED);
        tv.setPadding(dp(4), dp(topDp), dp(4), dp(6));
        return tv;
    }

    private List<String> collectVariants() {
        Set<String> set = new LinkedHashSet<>();
        for (TurnipLogic.TurnipRelease r : releases) {
            for (TurnipLogic.TurnipAsset a : r.assets) set.add(a.variant);
        }
        List<String> out = new ArrayList<>(set);
        out.sort(Comparator.comparingInt(MirrorLogic::turnipVariantRank)
            .thenComparing(String::compareToIgnoreCase));
        return out;
    }

    private void showReleaseVariantsDialog(TurnipLogic.TurnipRelease rel) {
        String[] items = new String[rel.assets.size()];
        for (int i = 0; i < rel.assets.size(); i++) {
            TurnipLogic.TurnipAsset a = rel.assets.get(i);
            items[i] = a.variant + (a.variant.equals(recommendedVariant) ? I18n.t(S.turnip_rec_bracket) : "")
                + " — " + MirrorLogic.turnipVariantDesc(a.variant) + " (" + formatSize(a.size) + ")";
        }
        new AlertDialog.Builder(this)
            .setTitle(rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date))
            .setItems(items, (d, which) -> confirmDownload(rel, rel.assets.get(which), isHost, currentInstance()))
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private void fetchReleases(boolean force) {
        if (fetchCancel != null) fetchCancel.cancel();
        int gen = fetchGen.incrementAndGet();
        Distro.CancelToken cancel = new Distro.CancelToken();
        fetchCancel = cancel;
        loading = true;
        loadError = "";
        render();

        Context app = getApplicationContext();
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(app) : Distro.getProxy(app);
        boolean hostSide = isHost;

        Thread t = new Thread(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            String rec = GpuDeviceProbe.recommendForCurrentDevice(gpu);
            TurnipRepo.CachedReleases cached = TurnipRepo.readCachedReleases(app, hostSide);
            if (!force && cached != null && cached.fresh) {
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = cached.target;
                    otherReleases = cached.other;
                    fromCache = true;
                    loading = false;
                    loadError = "";
                    render();
                    maybeTriggerAutoDual();
                });
                return;
            }
            if (cached != null) {
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = cached.target;
                    otherReleases = cached.other;
                    fromCache = true;
                    render();
                });
            }
            try {
                TurnipRepo.FetchBundle bundle = TurnipRepo.fetchReleasesOnline(
                    app, effProxy, hostSide, cached, cancel);
                List<TurnipLogic.TurnipRelease> finalParsed = bundle.target;
                List<TurnipLogic.TurnipRelease> finalOther = bundle.other;
                boolean viaAtom = bundle.viaAtom;
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = finalParsed;
                    otherReleases = finalOther;
                    fromCache = false;
                    fromAtom = viaAtom;
                    loading = false;
                    loadError = "";
                    render();
                    maybeTriggerAutoDual();
                });
            } catch (Throwable e) {
                if (e instanceof Distro.CancelledException || cancel.isCancelled()) return;
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    loading = false;
                    if (!releases.isEmpty()) {
                        Toast.makeText(this, I18n.t(S.turnip_refresh_failed_cached, msg), Toast.LENGTH_LONG).show();
                    } else {
                        loadError = msg;
                    }
                    render();
                    maybeTriggerAutoDual();
                });
            }
        }, "TurnipFetch");
        t.setDaemon(true);
        t.start();
    }

    private void confirmDownload(TurnipLogic.TurnipRelease rel, TurnipLogic.TurnipAsset asset,
                                 boolean targetIsHost, Instance targetInst) {
        String sideLabel = targetIsHost ? I18n.t(S.turnip_side_host)
            : (targetInst != null ? I18n.t(S.turnip_side_guest_inst, targetInst.name) : I18n.t(S.turnip_side_guest_shared));
        Instance curInst = currentInstance();
        String effProxy = curInst != null ? curInst.effectiveProxy(this) : Distro.getProxy(this);
        String mirrorMode = Distro.getGithubMirrorMode(this);
        String customMirror = Distro.getGithubCustomMirror(this);
        StringBuilder msg = new StringBuilder();
        if (TurnipLogic.isDetectedNonAdrenoGpu(isArm64, gpuRenderer, recommendedVariant)) {
            msg.append(I18n.t(S.turnip_device_non_adreno, gpuRenderer)).append("\n\n");
        }
        msg.append(I18n.t(S.turnip_dl_target, sideLabel)).append('\n')
            .append(I18n.t(S.turnip_dl_version, rel.tag)).append('\n')
            .append(I18n.t(S.turnip_dl_variant, asset.variant, MirrorLogic.turnipVariantDesc(asset.variant))).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, formatSize(asset.size))).append('\n');
        if (!asset.sha256.isEmpty()) {
            msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("…\n");
        }
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
        msg.append('\n').append(I18n.t(targetIsHost ? S.turnip_dl_disclaimer_host : S.turnip_dl_disclaimer_guest,
            MirrorLogic.TURNIP_DEFAULT_REPO));
        new AlertDialog.Builder(this)
            .setTitle(targetIsHost == isHost ? I18n.t(S.turnip_dl_title) : I18n.t(S.turnip_dl_sync_title, sideLabel))
            .setMessage(msg.toString())
            .setPositiveButton(I18n.t(S.turnip_dl_btn), (d, w) -> downloadAndInstall(rel, asset, targetIsHost, targetInst))
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static final class DualState {
        final TurnipLogic.DualTurnipPair pair;
        final TurnipLogic.DualInstallAction action;
        final boolean hostInstalled;
        final boolean guestInstalled;
        final Distro.TurnipMeta hostMeta;
        final Distro.TurnipMeta guestMeta;

        DualState(TurnipLogic.DualTurnipPair pair, TurnipLogic.DualInstallAction action,
                  boolean hostInstalled, boolean guestInstalled,
                  Distro.TurnipMeta hostMeta, Distro.TurnipMeta guestMeta) {
            this.pair = pair;
            this.action = action;
            this.hostInstalled = hostInstalled;
            this.guestInstalled = guestInstalled;
            this.hostMeta = hostMeta;
            this.guestMeta = guestMeta;
        }
    }

    private static final class PostInstallOutcome {
        final int hostState;
        final String liveGpuLabel;
        final List<Instance> staleInstances;

        PostInstallOutcome(int hostState, String liveGpuLabel, List<Instance> staleInstances) {
            this.hostState = hostState;
            this.liveGpuLabel = liveGpuLabel != null ? liveGpuLabel : "";
            this.staleInstances = staleInstances != null ? staleInstances : new ArrayList<>();
        }
    }

    private DualState computeDualState() {
        List<TurnipLogic.TurnipRelease> hostRels = isHost ? releases : otherReleases;
        List<TurnipLogic.TurnipRelease> guestRels = isHost ? otherReleases : releases;
        if (hostRels.isEmpty() || guestRels.isEmpty()) return null;

        File hostFile = Distro.hostTurnipFile(this);
        File guestFile = Distro.sharedTurnipFile(this);
        boolean hostInstalled = hostFile.isFile() && !Distro.isSymlink(hostFile) && hostFile.length() > 0;
        boolean guestInstalled = guestFile.isFile() && !Distro.isSymlink(guestFile) && guestFile.length() > 0;
        boolean explicitVariantChoice = userPickedVariant && !selectedVariant.isEmpty()
            && !TurnipLogic.isDetectedNonAdrenoGpu(isArm64, gpuRenderer, recommendedVariant);
        if (!TurnipLogic.shouldOfferDualSetup(
                isArm64, gpuRenderer, recommendedVariant, hostInstalled, guestInstalled, explicitVariantChoice)) {
            return null;
        }
        Distro.TurnipMeta hostMeta = hostInstalled
            ? Distro.getTurnipMeta(this, hostFile, Distro.turnipSlot(true, null)) : null;
        Distro.TurnipMeta guestMeta = guestInstalled
            ? Distro.getTurnipMeta(this, guestFile, Distro.turnipSlot(false, null)) : null;

        String prefVar;
        if (userPickedVariant) {
            prefVar = selectedVariant;
        } else if (hostMeta != null && !hostMeta.variant.isEmpty()) {
            prefVar = hostMeta.variant;
        } else if (guestMeta != null && !guestMeta.variant.isEmpty()) {
            prefVar = guestMeta.variant;
        } else {
            prefVar = selectedVariant;
        }
        TurnipLogic.DualTurnipPair pair = TurnipLogic.selectDualTurnipPair(
            hostRels, guestRels, prefVar, recommendedVariant);
        if (pair == null) return null;

        TurnipLogic.DualInstallAction action = TurnipLogic.classifyDualInstallAction(
            hostInstalled,
            hostMeta != null ? hostMeta.repo : "",
            hostMeta != null ? hostMeta.tag : "",
            hostMeta != null ? hostMeta.variant : "",
            guestInstalled,
            guestMeta != null ? guestMeta.repo : "",
            guestMeta != null ? guestMeta.tag : "",
            guestMeta != null ? guestMeta.variant : "",
            pair);
        return new DualState(pair, action, hostInstalled, guestInstalled, hostMeta, guestMeta);
    }

    private String dualActionCtaLabel(TurnipLogic.DualInstallAction action) {
        if (action == TurnipLogic.DualInstallAction.UPDATE_BOTH) return I18n.t(S.turnip_dual_cta_update);
        if (action == TurnipLogic.DualInstallAction.ALIGN_PAIR) return I18n.t(S.turnip_dual_cta_align);
        return I18n.t(S.turnip_dual_cta_install);
    }

    private String dualActionConfirmTitle(TurnipLogic.DualInstallAction action) {
        if (action == TurnipLogic.DualInstallAction.UPDATE_BOTH) return I18n.t(S.turnip_dual_confirm_title_update);
        if (action == TurnipLogic.DualInstallAction.ALIGN_PAIR) return I18n.t(S.turnip_dual_confirm_title_align);
        return I18n.t(S.turnip_dual_confirm_title_install);
    }

    private void addNonAdrenoNoticeCard() {
        TextView notice = UiKit.text(this, I18n.t(S.turnip_device_non_adreno, gpuRenderer),
            13f, p.danger, UiKit.SANS_MED);
        notice.setBackground(UiKit.roundRect(this, p.dangerSoft, 14f));
        notice.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(6);
        col.addView(notice, lp);
    }

    private void addDualSetupCard() {
        DualState ds = computeDualState();
        if (ds == null || ds.pair == null || ds.action == TurnipLogic.DualInstallAction.ALREADY_CURRENT) return;
        TurnipLogic.DualTurnipPair pair = ds.pair;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRectStroke(this, p.surface, p.accent, 1f, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(this, I18n.t(S.turnip_dual_card_title), 15.5f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String badgeLbl = pair.variant.equals(recommendedVariant)
            ? I18n.t(S.turnip_chip_rec, pair.variant) : pair.variant;
        head.addView(UiKit.pill(this, badgeLbl, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String hostCur = ds.hostInstalled
            ? ((ds.hostMeta != null && !ds.hostMeta.displayName().isEmpty())
                ? ds.hostMeta.displayName() : I18n.t(S.turnip_custom_build))
            : I18n.t(S.turnip_pill_not_installed);
        String guestCur = ds.guestInstalled
            ? ((ds.guestMeta != null && !ds.guestMeta.displayName().isEmpty())
                ? ds.guestMeta.displayName() : I18n.t(S.turnip_custom_build))
            : I18n.t(S.turnip_pill_not_installed);
        String tagDisplay = pair.date.isEmpty() ? pair.tag : I18n.t(S.turnip_tag_date, pair.tag, pair.date);
        String subTxt = I18n.t(S.turnip_dual_card_sub,
            tagDisplay, pair.variant, formatSize(pair.totalSize()), hostCur, guestCur);
        if (pair.usedFallbackVariant) {
            subTxt += "\n" + I18n.t(S.turnip_dual_card_fallback_note, pair.variant);
        }
        TextView sub = UiKit.text(this, subTxt, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout cta = UiKit.tonalButton(this, dualActionCtaLabel(ds.action), R.drawable.ic_download,
            p.accent, p.dark ? 0xFF0E1013 : Color.WHITE, p.accentPressed);
        cta.setOnClickListener(v -> confirmDualInstall(pair, ds.action));
        card.addView(cta, UiKit.lpWrap(this, 0, 0, 0, 0));

        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(4);
        col.addView(card, lp);
    }

    private void maybeTriggerAutoDual() {
        if (!autoDual || autoDualShown || instanceId != null || loading || activeOpCancel != null
                || !TurnipLogic.shouldAutoTriggerDualSetup(isArm64, recommendedVariant)) {
            return;
        }
        DualState ds = computeDualState();
        if (ds == null || ds.pair == null) return;
        autoDualShown = true;
        if (ds.action != TurnipLogic.DualInstallAction.ALREADY_CURRENT) {
            confirmDualInstall(ds.pair, ds.action);
        }
    }

    private void confirmDualInstall(TurnipLogic.DualTurnipPair pair, TurnipLogic.DualInstallAction action) {
        if (pair == null || pair.hostAsset == null || pair.guestAsset == null) return;
        autoDualShown = true;
        String effProxy = Distro.getProxy(this);
        String mirrorMode = Distro.getGithubMirrorMode(this);
        String customMirror = Distro.getGithubCustomMirror(this);
        String tagDisplay = pair.date.isEmpty() ? pair.tag : I18n.t(S.turnip_tag_date, pair.tag, pair.date);

        StringBuilder msg = new StringBuilder();
        if (TurnipLogic.isDetectedNonAdrenoGpu(isArm64, gpuRenderer, recommendedVariant)) {
            msg.append(I18n.t(S.turnip_device_non_adreno, gpuRenderer)).append("\n\n");
        }
        msg.append(I18n.t(S.turnip_dl_version, tagDisplay)).append('\n')
            .append(I18n.t(S.turnip_dl_variant, pair.variant, MirrorLogic.turnipVariantDesc(pair.variant))).append('\n');
        if (pair.usedFallbackVariant) {
            msg.append(I18n.t(S.turnip_dual_card_fallback_note, pair.variant)).append('\n');
        }
        msg.append(I18n.t(S.turnip_dual_confirm_host_file, pair.hostAsset.name, formatSize(pair.hostAsset.size))).append('\n')
            .append(I18n.t(S.turnip_dual_confirm_guest_file, pair.guestAsset.name, formatSize(pair.guestAsset.size))).append('\n')
            .append(I18n.t(S.turnip_dual_confirm_total, formatSize(pair.totalSize()))).append('\n');
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
        msg.append('\n').append(I18n.t(S.turnip_dual_confirm_disclaimer, MirrorLogic.TURNIP_DEFAULT_REPO));

        new AlertDialog.Builder(this)
            .setTitle(dualActionConfirmTitle(action))
            .setMessage(msg.toString())
            .setPositiveButton(dualActionCtaLabel(action), (d, w) -> downloadAndInstallDual(pair))
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static int evaluateAndMaybeRestartWayland(Context app, Distro.InstallListener progress) {
        if (!WaylandServer.isRunning()) return HOST_STATE_IDLE;
        if (WaylandServer.windowCount() == 0 && LinuxService.listRunningApps(null).isEmpty()) {
            if (progress != null) progress.onStage(I18n.t(S.turnip_dual_stage_restart_wl), 98);
            boolean ok = WaylandServer.restart(app);
            return ok ? HOST_STATE_RESTARTED_OK : HOST_STATE_RESTART_FAILED;
        }
        return HOST_STATE_WINDOWS_OPEN;
    }

    private void downloadAndInstallDual(TurnipLogic.DualTurnipPair pair) {
        Context app = getApplicationContext();
        String effProxy = Distro.getProxy(app);
        Distro.CancelToken cancel = new Distro.CancelToken();
        AtomicReference<PostInstallOutcome> outRef = new AtomicReference<>();
        runOp(I18n.t(S.turnip_dual_op_title), cancel, progress -> {
            TurnipStore.DualInstallResult res = TurnipRepo.downloadAndInstallDual(
                app, pair, effProxy, cancel,
                (text, pct) -> progress.onStage(text, Math.min(96, pct)));
            int hostState = evaluateAndMaybeRestartWayland(app, progress);
            String liveGpu = WaylandServer.gpuStatusLabel(app);
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
            outRef.set(new PostInstallOutcome(hostState, liveGpu, res.staleInstances));
        }, () -> {
            setResult(RESULT_OK);
            selectedVariant = pair.variant;
            render();
            PostInstallOutcome out = outRef.get();
            if (out != null) {
                showInstallCompletionDialog(true, pair.tag + " · " + pair.variant,
                    out.hostState, out.liveGpuLabel, out.staleInstances);
            }
        });
    }

    private void downloadAndInstall(TurnipLogic.TurnipRelease rel, TurnipLogic.TurnipAsset asset,
                                    boolean targetIsHost, Instance targetInst) {
        Context app = getApplicationContext();
        Instance curInst = currentInstance();
        String effProxy = curInst != null ? curInst.effectiveProxy(app) : Distro.getProxy(app);
        Distro.CancelToken cancel = new Distro.CancelToken();
        AtomicReference<PostInstallOutcome> outRef = new AtomicReference<>();
        runOp(I18n.t(targetIsHost ? S.turnip_op_dl_host : S.turnip_op_dl_guest), cancel,
            progress -> {
                TurnipRepo.downloadAndInstall(
                    app, rel, asset, targetIsHost, targetInst, effProxy, cancel,
                    (text, pct) -> progress.onStage(text, Math.min(96, pct)));
                int hostState = targetIsHost
                    ? evaluateAndMaybeRestartWayland(app, progress)
                    : HOST_STATE_NOT_TOUCHED;
                List<Instance> stale = (!targetIsHost && targetInst == null)
                    ? TurnipStore.collectStaleGuestTurnipInstances(app)
                    : new ArrayList<>();
                String liveGpu = WaylandServer.gpuStatusLabel(app);
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
                outRef.set(new PostInstallOutcome(hostState, liveGpu, stale));
            },
            () -> {
                if (targetIsHost == isHost) selectedVariant = asset.variant;
                onDriverInstalled(targetIsHost, targetInst, rel.tag + " · " + asset.variant,
                    I18n.t(S.turnip_installed_toast, rel.tag, asset.variant), outRef.get());
            });
    }

    @SuppressWarnings("deprecation")
    private void openFilePicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK_FILE);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.ssh_err_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK_FILE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String displayName = queryDisplayName(uri);
        Context app = getApplicationContext();
        Instance inst = currentInstance();
        AtomicReference<PostInstallOutcome> outRef = new AtomicReference<>();
        runOp(I18n.t(isHost ? S.turnip_op_imp_host : S.turnip_op_imp_guest), null, progress -> {
            progress.onStage(I18n.t(S.turnip_stage_verify_save), 40);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Distro.importTurnipStream(app, isHost, inst, in, displayName);
            }
            if (isHost) WaylandServer.clearCachedGpuFlags();
            int hostState = isHost
                ? evaluateAndMaybeRestartWayland(app, progress)
                : HOST_STATE_NOT_TOUCHED;
            List<Instance> stale = (!isHost && inst == null)
                ? TurnipStore.collectStaleGuestTurnipInstances(app)
                : new ArrayList<>();
            String liveGpu = WaylandServer.gpuStatusLabel(app);
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
            outRef.set(new PostInstallOutcome(hostState, liveGpu, stale));
        }, () -> onDriverInstalled(isHost, inst,
            !displayName.isEmpty() ? displayName : I18n.t(S.turnip_custom_build),
            I18n.t(isHost ? S.turnip_imported_host : S.turnip_imported_guest), outRef.get()));
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void onDriverInstalled(boolean targetIsHost, Instance targetInst, String versionLabel,
                                   String toast, PostInstallOutcome out) {
        if (targetIsHost == isHost) setResult(RESULT_OK);
        render();
        int hostState = out != null ? out.hostState : HOST_STATE_IDLE;
        String liveGpu = out != null ? out.liveGpuLabel : WaylandServer.gpuStatusLabel(this);
        List<Instance> stale = out != null ? out.staleInstances : new ArrayList<>();
        if (targetIsHost) {
            if (hostState == HOST_STATE_RESTARTED_OK) {
                Toast.makeText(this, I18n.t(S.turnip_dual_done_host_live, liveGpu), Toast.LENGTH_LONG).show();
            } else if (hostState == HOST_STATE_WINDOWS_OPEN || hostState == HOST_STATE_RESTART_FAILED) {
                promptRestartWayland(I18n.t(S.turnip_updated_host_title),
                    I18n.t(S.turnip_updated_host_msg));
            } else {
                Toast.makeText(this, I18n.t(S.turnip_installed_host_next, toast), Toast.LENGTH_LONG).show();
            }
        } else if (targetInst != null) {
            Toast.makeText(this, I18n.t(S.turnip_installed_inst_next, toast), Toast.LENGTH_LONG).show();
        } else {
            showInstallCompletionDialog(false, versionLabel, HOST_STATE_NOT_TOUCHED, liveGpu, stale);
        }
    }

    private void showInstallCompletionDialog(boolean isDual, String versionLabel,
                                             int hostState, String liveGpuLabel,
                                             List<Instance> staleInstances) {
        List<Instance> stale = staleInstances != null ? staleInstances : new ArrayList<>();
        boolean needManualRestart = hostState == HOST_STATE_WINDOWS_OPEN
            || hostState == HOST_STATE_RESTART_FAILED;

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));

        String summary = I18n.t(isDual ? S.turnip_dual_done_summary : S.turnip_dual_done_shared_summary,
            versionLabel);
        box.addView(UiKit.text(this, summary, 14f, p.textPrimary, UiKit.SANS_MED));

        String hostMsg;
        boolean hostWarn = false;
        if (hostState == HOST_STATE_RESTARTED_OK) {
            hostMsg = I18n.t(S.turnip_dual_done_host_live, liveGpuLabel);
        } else if (hostState == HOST_STATE_RESTART_FAILED) {
            hostMsg = I18n.t(S.turnip_dual_done_host_restart_failed, liveGpuLabel);
            hostWarn = true;
        } else if (hostState == HOST_STATE_WINDOWS_OPEN) {
            hostMsg = I18n.t(S.turnip_dual_done_host_windows_open);
            hostWarn = true;
        } else if (hostState == HOST_STATE_IDLE) {
            hostMsg = I18n.t(S.turnip_dual_done_host_idle);
        } else {
            if (WaylandServer.isRunning()) {
                hostMsg = I18n.t(S.turnip_dual_done_host_status, liveGpuLabel);
            } else if (Distro.hostTurnipFile(this).isFile()) {
                hostMsg = I18n.t(S.turnip_dual_done_host_status, I18n.t(S.turnip_pill_installed));
            } else {
                hostMsg = I18n.t(S.turnip_dual_done_host_missing);
            }
        }
        TextView hostTv = UiKit.text(this, hostMsg, 12.5f, hostWarn ? p.danger : p.textSecondary, UiKit.SANS);
        if (hostWarn) {
            hostTv.setBackground(UiKit.roundRect(this, p.dangerSoft, 12f));
            hostTv.setPadding(dp(12), dp(10), dp(12), dp(10));
        }
        LinearLayout.LayoutParams hlp = matchWrap();
        hlp.topMargin = dp(10);
        box.addView(hostTv, hlp);

        List<CheckBox> checkBoxes = new ArrayList<>();
        if (!stale.isEmpty()) {
            TextView staleHdr = UiKit.text(this, I18n.t(S.turnip_dual_stale_hdr),
                12.5f, p.textPrimary, UiKit.SANS_MED);
            LinearLayout.LayoutParams shlp = matchWrap();
            shlp.topMargin = dp(14);
            shlp.bottomMargin = dp(6);
            box.addView(staleHdr, shlp);

            for (Instance inst : stale) {
                TurnipLogic.TurnipSyncState st = Distro.checkGuestTurnipSyncState(this, inst);
                String badgeText;
                if (st == TurnipLogic.TurnipSyncState.NEED_UPDATE) {
                    badgeText = I18n.t(S.turnip_dual_stale_badge_update);
                } else if (st == TurnipLogic.TurnipSyncState.NEED_REMOVE) {
                    badgeText = I18n.t(S.turnip_dual_stale_badge_remove);
                } else {
                    badgeText = I18n.t(S.turnip_dual_stale_badge_add);
                }

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(4), dp(4), dp(4));

                CheckBox cb = new CheckBox(this);
                cb.setChecked(true);
                checkBoxes.add(cb);
                row.addView(cb);

                TextView nameTv = UiKit.text(this, inst.name, 13.5f, p.textPrimary, UiKit.SANS);
                UiKit.ellipsizeSingle(nameTv);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                nlp.setMarginStart(dp(4));
                nlp.setMarginEnd(dp(8));
                row.addView(nameTv, nlp);

                row.addView(UiKit.pill(this, badgeText, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                row.setOnClickListener(v -> cb.toggle());
                box.addView(row, matchWrap());
            }
        } else if (!isDual) {
            TextView note = UiKit.text(this, I18n.t(S.turnip_updated_shared_msg),
                12.5f, p.textSecondary, UiKit.SANS);
            LinearLayout.LayoutParams nlp = matchWrap();
            nlp.topMargin = dp(10);
            box.addView(note, nlp);
        }

        sv.addView(box);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(I18n.t(isDual ? S.turnip_dual_done_title : S.turnip_updated_shared_title))
            .setView(sv);

        if (!stale.isEmpty()) {
            b.setPositiveButton(I18n.t(S.turnip_dual_sync_selected_btn, stale.size()), (d, w) -> {
                List<Instance> chosen = new ArrayList<>();
                for (int i = 0; i < stale.size() && i < checkBoxes.size(); i++) {
                    if (checkBoxes.get(i).isChecked()) chosen.add(stale.get(i));
                }
                if (!chosen.isEmpty()) {
                    runBatchOpenGlSync(chosen, needManualRestart);
                }
            });
            if (needManualRestart) {
                b.setNeutralButton(I18n.t(S.turnip_restart_wayland_now), (d, w) -> restartWaylandOffUiThread());
            }
            b.setNegativeButton(I18n.t(S.turnip_later), null);
        } else if (needManualRestart) {
            b.setPositiveButton(I18n.t(S.turnip_restart_wayland_now), (d, w) -> restartWaylandOffUiThread());
            b.setNegativeButton(I18n.t(S.turnip_later), null);
        } else {
            b.setPositiveButton(I18n.t(S.common_ok), null);
        }

        AlertDialog dlg = b.create();
        dlg.show();

        if (!stale.isEmpty()) {
            Button posBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            if (posBtn != null) {
                Runnable refreshBtn = () -> {
                    int n = 0;
                    for (CheckBox cb : checkBoxes) if (cb.isChecked()) n++;
                    posBtn.setText(I18n.t(S.turnip_dual_sync_selected_btn, n));
                    posBtn.setEnabled(n > 0);
                };
                for (CheckBox cb : checkBoxes) {
                    cb.setOnCheckedChangeListener((btn, isChecked) -> refreshBtn.run());
                }
                refreshBtn.run();
            }
        }
    }

    private void runBatchOpenGlSync(List<Instance> targets, boolean offerWaylandRestartAfter) {
        if (targets == null || targets.isEmpty()) return;
        Context app = getApplicationContext();
        List<Instance> succeeded = new ArrayList<>();
        List<Instance> failed = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int total = targets.size();

        runOp(I18n.t(S.turnip_dual_batch_title, total), null, progress -> {
            for (int i = 0; i < total; i++) {
                Instance inst = targets.get(i);
                int idx = i;
                int basePct = (i * 100) / total;
                int spanPct = Math.max(1, 100 / total);
                progress.onStage(I18n.t(S.turnip_dual_batch_progress, i + 1, total, inst.name),
                    Math.max(1, basePct));
                try {
                    Distro.syncOpenGlDriver(app, inst, (stageText, subPct) -> {
                        int overall = Math.min(99, basePct + (Math.max(0, subPct) * spanPct) / 100);
                        progress.onStage(
                            I18n.t(S.turnip_dual_batch_progress_detail, idx + 1, total, inst.name, stageText),
                            Math.max(1, overall));
                    });
                    succeeded.add(inst);
                } catch (Throwable e) {
                    failed.add(inst);
                    String em = e.getMessage() != null ? e.getMessage() : e.toString();
                    errors.add("• " + inst.name + ": " + em);
                }
            }
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> {
            render();
            if (failed.isEmpty()) {
                String okMsg = I18n.p(S.turnip_dual_batch_all_ok_one, S.turnip_dual_batch_all_ok_other,
                    succeeded.size());
                if (offerWaylandRestartAfter && WaylandServer.isRunning()) {
                    promptRestartWayland(I18n.t(S.turnip_dual_batch_done_title),
                        okMsg + "\n\n" + I18n.t(S.turnip_dual_done_host_windows_open));
                } else {
                    Toast.makeText(this, okMsg, Toast.LENGTH_LONG).show();
                }
                return;
            }
            StringBuilder errBody = new StringBuilder();
            for (int i = 0; i < errors.size(); i++) {
                if (i > 0) errBody.append('\n');
                errBody.append(errors.get(i));
            }
            AlertDialog.Builder sb = new AlertDialog.Builder(this)
                .setTitle(I18n.t(S.turnip_dual_batch_done_title))
                .setMessage(I18n.t(S.turnip_dual_batch_partial_msg,
                    succeeded.size(), failed.size(), errBody.toString()))
                .setPositiveButton(I18n.t(S.common_retry),
                    (d, w) -> runBatchOpenGlSync(new ArrayList<>(failed), offerWaylandRestartAfter))
                .setNegativeButton(I18n.t(S.common_ok), null);
            if (offerWaylandRestartAfter && WaylandServer.isRunning()) {
                sb.setNeutralButton(I18n.t(S.turnip_restart_wayland_now),
                    (d, w) -> restartWaylandOffUiThread());
            }
            sb.show();
        });
    }

    private void confirmRemove(Instance inst) {
        String title = I18n.t(isHost ? S.turnip_confirm_rm_host_title
            : (inst != null ? S.turnip_confirm_rm_inst_title : S.turnip_confirm_rm_shared_title));
        String msg = I18n.t(isHost ? S.turnip_confirm_rm_host_msg
            : (inst != null ? S.turnip_confirm_rm_inst_msg : S.turnip_confirm_rm_shared_msg));
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton(I18n.t(S.common_remove), (d, w) -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_rm), null, progress -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    if (isHost) {
                        Distro.removeHostTurnip(app);
                        WaylandServer.clearCachedGpuFlags();
                    } else {
                        Distro.removeGuestTurnip(app, inst);
                    }
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    render();
                    if (isHost && WaylandServer.isRunning()) {
                        promptRestartWayland(I18n.t(S.turnip_removed_host_title),
                            I18n.t(S.turnip_removed_host_msg));
                    } else if (isHost) {
                        Toast.makeText(this, I18n.t(S.turnip_removed_host_toast), Toast.LENGTH_SHORT).show();
                    } else if (inst != null) {
                        Toast.makeText(this, I18n.t(S.turnip_removed_inst_toast), Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, I18n.t(S.turnip_removed_shared_toast), Toast.LENGTH_LONG).show();
                    }
                });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private void promptRestartWayland(String title, String message) {
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(I18n.t(S.turnip_restart_wayland_now), (d, w) -> restartWaylandOffUiThread())
            .setNegativeButton(I18n.t(S.turnip_later), null)
            .show();
    }

    private void restartWaylandOffUiThread() {
        Context app = getApplicationContext();
        AtomicReference<String> statusRef = new AtomicReference<>("");
        runOp(I18n.t(S.turnip_dual_restarting_wl), null, progress -> {
            progress.onStage(I18n.t(S.turnip_dual_stage_restart_wl), 50);
            WaylandServer.restart(app);
            statusRef.set(WaylandServer.gpuStatusLabel(app));
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> {
            render();
            String lbl = statusRef.get();
            if (lbl == null || lbl.isEmpty()) lbl = WaylandServer.gpuStatusLabel(this);
            Toast.makeText(this, lbl, Toast.LENGTH_LONG).show();
        });
    }

    private interface OpTask { void run(Distro.InstallListener progress) throws Exception; }

    private void runOp(String title, Distro.CancelToken cancel, OpTask task, Runnable onDone) {
        if (activeOpCancel != null) return;
        Distro.CancelToken tok = cancel != null ? cancel : new Distro.CancelToken();
        activeOpCancel = tok;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView msg = UiKit.text(this, I18n.t(S.common_preparing), 13.5f, p.textSecondary, UiKit.SANS);
        box.addView(msg);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = matchWrap();
        plp.topMargin = dp(14);
        box.addView(pb, plp);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setCancelable(false);
        if (cancel != null) {
            b.setNegativeButton(I18n.t(S.common_cancel), (d, w) -> cancel.cancel());
        }
        AlertDialog dlg = b.create();
        progressDlg = dlg;
        dlg.show();

        Thread t = new Thread(() -> {
            try {
                task.run((text, pct) -> main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    msg.setText(text);
                    pb.setIndeterminate(pct <= 0);
                    if (pct > 0) pb.setProgress(Math.min(100, pct));
                }));
                main.post(() -> {
                    if (activeOpCancel == tok) activeOpCancel = null;
                    if (progressDlg == dlg) progressDlg = null;
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!isFinishing() && !isDestroyed() && onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                boolean cancelled = e instanceof Distro.CancelledException;
                String errMsg = e.getMessage() != null ? e.getMessage() : e.toString();
                main.post(() -> {
                    if (activeOpCancel == tok) activeOpCancel = null;
                    if (progressDlg == dlg) progressDlg = null;
                    if (dlg.isShowing()) dlg.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    render();
                    if (cancelled) {
                        Toast.makeText(this, I18n.t(S.turnip_op_cancelled), Toast.LENGTH_SHORT).show();
                    } else {
                        new AlertDialog.Builder(this)
                            .setTitle(I18n.t(S.turnip_op_failed))
                            .setMessage(errMsg)
                            .setPositiveButton(I18n.t(S.common_ok), null)
                            .show();
                    }
                });
            }
        }, "TurnipOp");
        t.setDaemon(true);
        t.start();
    }

    private void addSyncOtherRow(LinearLayout card, Instance inst, Distro.TurnipMeta meta, boolean hasUpdate) {
        if (!isArm64 || meta == null || !MirrorLogic.TURNIP_DEFAULT_REPO.equals(meta.repo)
            || meta.tag.isEmpty() || meta.variant.isEmpty() || otherReleases.isEmpty()) {
            return;
        }
        TurnipLogic.TurnipRelease otherRel = null;
        TurnipLogic.TurnipAsset otherAsset = null;
        for (TurnipLogic.TurnipRelease r : otherReleases) {
            if (meta.tag.equals(r.tag)) {
                otherRel = r;
                otherAsset = r.findVariant(meta.variant);
                break;
            }
        }
        if (otherRel == null || otherAsset == null) return;
        boolean otherIsHost = !isHost;
        File otherFile = otherIsHost ? Distro.hostTurnipFile(this) : Distro.sharedTurnipFile(this);
        Distro.TurnipMeta otherMeta = Distro.getTurnipMeta(this, otherFile, Distro.turnipSlot(otherIsHost, null));
        if (otherMeta != null && MirrorLogic.TURNIP_DEFAULT_REPO.equals(otherMeta.repo)
            && meta.tag.equals(otherMeta.tag) && meta.variant.equals(otherMeta.variant)) {
            return;
        }
        String otherCur = (otherMeta != null && !otherMeta.displayName().isEmpty()) ? otherMeta.displayName()
            : I18n.t(otherFile.isFile() ? S.turnip_custom_build : S.turnip_pill_not_installed);
        String title = I18n.t(otherIsHost ? (inst != null ? S.turnip_sync_host_global : S.turnip_sync_host)
            : S.turnip_sync_guest_shared);
        String sub = I18n.t(S.turnip_sync_align_sub, meta.tag, meta.variant, formatSize(otherAsset.size), otherCur);
        LinearLayout btn = UiKit.pill(this, I18n.t(S.turnip_sync_btn),
            hasUpdate ? p.surfaceMuted : p.accentSoft,
            hasUpdate ? p.textPrimary : p.accentText, 0, 28, 12f, 999f);
        TurnipLogic.TurnipRelease finalRel = otherRel;
        TurnipLogic.TurnipAsset finalAsset = otherAsset;
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.settingsRow(this, p, title, sub, btn,
            v -> confirmDownload(finalRel, finalAsset, otherIsHost, null)));
    }

    private String networkSummary(Instance inst) {
        String proxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        String mode = Distro.getGithubMirrorMode(this);
        String custom = Distro.getGithubCustomMirror(this);
        String pTxt = proxy.isEmpty() ? I18n.t(S.turnip_net_proxy_default) : I18n.t(S.turnip_net_proxy_val, proxy);
        String mTxt;
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode) && !custom.isEmpty()) {
            mTxt = I18n.t(S.turnip_net_mirror_val, custom);
        } else if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) {
            mTxt = I18n.t(S.turnip_net_mirror_direct);
        } else {
            mTxt = GithubMirrorPolicy.shouldPreferCnMirror(mode, I18n.isChinese(), proxy)
                ? I18n.t(S.turnip_net_mirror_auto_cn)
                : I18n.t(S.turnip_net_mirror_auto_direct);
        }
        return pTxt + " · " + mTxt;
    }

    private void showNetworkDialog() {
        Instance inst = currentInstance();
        String globalProxy = Distro.getProxy(this);
        String oldProxy = inst != null ? (inst.proxy != null ? inst.proxy : "") : globalProxy;
        String oldMode = Distro.getGithubMirrorMode(this);
        String oldMirror = Distro.getGithubCustomMirror(this);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        String proxyLbl = inst != null
            ? I18n.t(S.turnip_field_proxy_inst, globalProxy.isEmpty() ? I18n.t(S.turnip_system_default) : globalProxy)
            : I18n.t(S.turnip_field_proxy_global);
        EditText proxyEt = MirrorsActivity.addField(this, p, box, proxyLbl,
            I18n.t(S.turnip_field_proxy_hint), oldProxy, false);

        TextView modeLbl = UiKit.text(this, I18n.t(S.turnip_field_mirror_mode), 12.5f, p.textSecondary, UiKit.SANS_MED);
        modeLbl.setPadding(0, dp(10), 0, dp(2));
        box.addView(modeLbl);

        String[] modeKeys = {
            GithubMirrorPolicy.GH_MIRROR_MODE_AUTO,
            GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT,
            GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM
        };
        String[] modeOpts = {
            I18n.t(S.setsec_net_gh_auto_title),
            I18n.t(S.setsec_net_gh_direct_title),
            I18n.t(S.setsec_net_gh_custom_title)
        };
        int modeSel = 0;
        for (int i = 0; i < modeKeys.length; i++) if (modeKeys[i].equals(oldMode)) modeSel = i;
        Spinner modeSpin = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, modeOpts);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modeSpin.setAdapter(adapter);
        modeSpin.setSelection(modeSel);
        box.addView(modeSpin);

        LinearLayout customBox = new LinearLayout(this);
        customBox.setOrientation(LinearLayout.VERTICAL);
        EditText mirrorEt = MirrorsActivity.addField(this, p, customBox, I18n.t(S.turnip_field_mirror),
            I18n.t(S.turnip_field_mirror_hint), oldMirror, true);
        customBox.setVisibility(GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(oldMode) ? View.VISIBLE : View.GONE);
        box.addView(customBox);

        modeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                customBox.setVisibility(pos == 2 ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        TextView hint = UiKit.text(this, I18n.t(S.turnip_net_hint),
            11.5f, p.textTertiary, UiKit.SANS);
        hint.setPadding(0, dp(8), 0, 0);
        box.addView(hint);

        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_net_settings))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                String newProxy = proxyEt.getText().toString().trim();
                String newMode = modeKeys[Math.max(0, Math.min(modeKeys.length - 1, modeSpin.getSelectedItemPosition()))];
                String rawMirror = mirrorEt.getText().toString().trim();
                String newMirror = "";
                if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(newMode)) {
                    newMirror = MirrorLogic.normalizeUrl(rawMirror);
                    if (rawMirror.isEmpty()) {
                        newMode = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
                    } else if (newMirror.isEmpty()) {
                        Toast.makeText(this, I18n.t(S.turnip_err_mirror_invalid), Toast.LENGTH_LONG).show();
                        return;
                    }
                }
                if (!newProxy.equals(oldProxy)) {
                    if (inst != null) {
                        inst.proxy = newProxy.isEmpty() ? null : newProxy;
                        InstanceStore.save(this);
                        Distro.syncRuntimeConfigAsync(this, inst);
                    } else {
                        Distro.setProxy(this, newProxy);
                        Distro.syncAllInstalledAsync(this);
                    }
                }
                Distro.setGithubMirrorConfig(this, newMode, newMirror);
                if (releases.isEmpty() || !newProxy.equals(oldProxy)
                        || !newMode.equals(oldMode) || !newMirror.equals(oldMirror)) {
                    fetchReleases(true);
                } else {
                    render();
                }
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static String formatSize(long bytes) {
        return TurnipRepo.formatSize(bytes);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
