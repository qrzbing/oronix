package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Decoupled Turnip driver page:
 * - Host mode (Android Bionic): static drivers.json catalog + SHA-256 verified downloads + local .so/.zip import + crash breaker.
 * - Guest mode (Linux glibc): pure Nix Flake (github:qrzbing/oronix-packages#opengl-driver-turnip-*) + GC-root status + Reset to Mesa.
 */
public final class TurnipActivity extends Activity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final int REQ_PICK_FILE = 401;

    private static final int HOST_IDLE = 1, HOST_RESTARTED_OK = 2, HOST_RESTART_FAILED = 3, HOST_WINDOWS_OPEN = 4;

    static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        return i;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();

    private UiKit.Palette p;
    private int i18nVer;
    private LinearLayout col;
    private boolean isHost, isArm64, loading, fromCache, variantInitialized;
    private String instanceId, gpuRenderer = "", recommendedVariant = "", loadError = "", selectedVariant = "";
    private String lastNetSig = "";
    private TurnipLogic.DriverCatalog catalog;
    private Distro.CancelToken fetchCancel, activeOpCancel;
    private AlertDialog progressDlg;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);
        Intent in = getIntent();
        isHost = in != null && in.getBooleanExtra(EXTRA_IS_HOST, false);
        instanceId = (!isHost && in != null) ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        if (instanceId != null && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        isArm64 = "arm64-v8a".equals(Distro.deviceAbi());
        if (isArm64) {
            gpuRenderer = GpuDeviceProbe.cachedGpuRenderer();
            recommendedVariant = GpuDeviceProbe.recommendForCurrentDevice(this, gpuRenderer);
        }
        lastNetSig = currentNetSig();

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
            net.setOnClickListener(v -> openNetworkSettings());
            topBar.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.turnip_refresh_list_cd));
            refresh.setOnClickListener(v -> fetchCatalog(true));
            topBar.addView(refresh);
        }
        root.addView(topBar, matchWrap());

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
        if (isArm64) fetchCatalog(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if ((UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) && activeOpCancel == null) {
            recreate();
            return;
        }
        String sig = currentNetSig();
        if (isArm64 && !sig.equals(lastNetSig)) {
            lastNetSig = sig;
            fetchCatalog(true);
        } else {
            render();
        }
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

    private Instance currentInstance() { return instanceId != null ? InstanceStore.find(this, instanceId) : null; }
    private TurnipLogic.DeviceRules activeRules() { return catalog != null ? catalog.deviceRules : null; }
    private String currentNetSig() {
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        return effProxy + "|" + Distro.getGithubMirrorMode(this) + "|" + Distro.getGithubCustomMirror(this);
    }
    private void openNetworkSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
    }

    private void render() {
        col.removeAllViews();
        Instance inst = currentInstance();
        if (instanceId != null && inst == null) { finish(); return; }

        TextView title = UiKit.text(this, I18n.t(isHost ? S.turnip_title_host : S.turnip_title_guest),
            28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        String subtitle = isHost ? I18n.t(S.turnip_sub_host)
            : (inst != null ? I18n.t(S.turnip_sub_guest_flake_inst, inst.name) : I18n.t(S.turnip_sub_guest_flake_global));
        if (isArm64) {
            String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
            if (!recommendedVariant.isEmpty() && !hw.isEmpty()) subtitle += "\n" + I18n.t(S.turnip_device_rec, hw, recommendedVariant);
        }
        TextView sub = UiKit.text(this, subtitle, 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        if (TurnipLogic.isDetectedNonAdrenoGpu(activeRules(), isArm64, gpuRenderer, recommendedVariant)) {
            TextView notice = UiKit.text(this, I18n.t(S.turnip_device_non_adreno, gpuRenderer), 13f, p.danger, UiKit.SANS_MED);
            notice.setBackground(UiKit.roundRect(this, p.dangerSoft, 14f));
            notice.setPadding(dp(14), dp(12), dp(14), dp(12));
            LinearLayout.LayoutParams lp = matchWrap();
            lp.topMargin = dp(4); lp.bottomMargin = dp(6);
            col.addView(notice, lp);
        }

        if (isHost) renderHostSections();
        else renderGuestSections(inst);
    }

    /* ======================== HOST TURNIP UI (ANDROID BIONIC) ======================== */

    private void renderHostSections() {
        File file = Distro.hostTurnipFile(this);
        String summary = Distro.hostTurnipSummary(file);
        boolean hasFile = !summary.isEmpty();
        Distro.TurnipMeta meta = hasFile ? Distro.getHostTurnipMeta(this, file) : null;
        String blockedErr = Distro.hostTurnipBlockedError(this);

        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.turnip_sec_status)));
        LinearLayout statusCard = UiKit.groupedCard(this, p);
        String label = (meta != null && !meta.displayName().isEmpty()) ? meta.displayName() : "";
        if (hasFile && !blockedErr.isEmpty()) {
            statusCard.addView(UiKit.settingsRow(this, p,
                label.isEmpty() ? I18n.t(S.turnip_imported_custom) : label,
                I18n.t(S.turnip_tripped_sub, blockedErr, summary),
                UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f), null));
        } else if (hasFile) {
            statusCard.addView(UiKit.settingsRow(this, p,
                label.isEmpty() ? I18n.t(S.turnip_installed_custom) : label,
                summary + (WaylandServer.isRunning() ? ("\n" + WaylandServer.gpuStatusLabel(this)) : ""),
                UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 22, 11f, 999f), null));
        } else {
            statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_not_configured), I18n.t(S.turnip_using_shm),
                UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f), null));
        }

        TurnipLogic.DriverAsset updateAsset = (catalog != null && meta != null)
            ? catalog.findHostUpdate(meta.repo, meta.tag, meta.variant) : null;
        if (updateAsset != null) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_update_available, updateAsset.tag),
                I18n.t(S.turnip_update_sub, meta.tag, updateAsset.variant, formatSize(updateAsset.size)),
                UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                v -> confirmDownloadHost(updateAsset)));
        }

        statusCard.addView(UiKit.hairline(this, p, 18));
        statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_import_custom),
            I18n.t(S.turnip_import_custom_sub), UiKit.chevron(this, p), v -> openFilePicker()));

        if (hasFile && !blockedErr.isEmpty()) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_reset_breaker),
                I18n.t(S.turnip_reset_breaker_sub), UiKit.chevron(this, p), v -> {
                    Distro.resetHostTurnipBreaker(getApplicationContext());
                    WaylandServer.clearCachedGpuFlags();
                    render();
                    Toast.makeText(this, I18n.t(S.turnip_breaker_reset_toast), Toast.LENGTH_SHORT).show();
                }));
        }
        if (hasFile) addDangerRow(statusCard, I18n.t(S.turnip_rm_host), I18n.t(S.turnip_rm_host_sub), v -> confirmRemoveHost());
        col.addView(statusCard, matchWrap());

        addCatalogHeader(I18n.t(S.turnip_sec_online), "drivers.json");
        if (!ensureCatalogReadyCard()) return;

        List<String> variants = catalog.hostVariantNames();
        if (!variantInitialized) {
            variantInitialized = true;
            selectedVariant = TurnipLogic.pickDefaultVariant(catalog, meta != null ? meta.variant : "", recommendedVariant, variants);
        }
        if (!selectedVariant.isEmpty() && !variants.contains(selectedVariant)) selectedVariant = "";

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(10));
        chips.addView(variantChip(I18n.t(S.turnip_chip_all), ""));
        for (String v : variants) {
            chips.addView(variantChip(v.equals(recommendedVariant) ? I18n.t(S.turnip_chip_rec, v) : v, v),
                UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        col.addView(hsv, matchWrap());

        if (selectedVariant.isEmpty()) {
            TurnipLogic.ReleaseEntry newest = catalog.releases.isEmpty() ? null : catalog.releases.get(0);
            if (newest != null && !newest.hostAssets.isEmpty()) {
                col.addView(miniHeader(newest.date.isEmpty()
                    ? I18n.t(S.turnip_latest_hdr, newest.tag)
                    : I18n.t(S.turnip_latest_hdr_date, newest.tag, newest.date), 4));
                LinearLayout latestCard = UiKit.groupedCard(this, p);
                for (int i = 0; i < newest.hostAssets.size(); i++) {
                    if (i > 0) latestCard.addView(UiKit.hairline(this, p, 18));
                    TurnipLogic.DriverAsset a = newest.hostAssets.get(i);
                    String desc = catalog.variantDescription(a.variant)
                        + (a.variant.equals(recommendedVariant) ? I18n.t(S.turnip_rec_suffix) : "")
                        + " · " + formatSize(a.size);
                    latestCard.addView(buildHostAssetRow(a, a.variant, desc, meta));
                }
                col.addView(latestCard, matchWrap());
            }
            if (catalog.releases.size() > 1) {
                col.addView(miniHeader(I18n.t(S.turnip_history_hdr), 14));
                LinearLayout histCard = UiKit.groupedCard(this, p);
                int shown = 0;
                for (int i = 1; i < catalog.releases.size(); i++) {
                    TurnipLogic.ReleaseEntry r = catalog.releases.get(i);
                    if (r.hostAssets.isEmpty()) continue;
                    if (shown++ > 0) histCard.addView(UiKit.hairline(this, p, 18));
                    boolean cur = meta != null && isCatalogRepo(meta.repo) && r.tag.equals(meta.tag);
                    int vn = r.hostAssets.size();
                    String rSub = (r.date.isEmpty() ? "" : (r.date + " · "))
                        + I18n.p(S.turnip_variants_one, S.turnip_variants_other, vn, vn)
                        + (cur ? I18n.t(S.turnip_installed_variant, meta.variant) : "");
                    histCard.addView(UiKit.settingsRow(this, p, r.tag, rSub,
                        UiKit.chevron(this, p), v -> showHostReleaseVariantsDialog(r)));
                }
                if (shown > 0) col.addView(histCard, matchWrap());
            }
        } else {
            String vDesc = catalog.variantDescription(selectedVariant);
            col.addView(miniHeader(vDesc.isEmpty() ? selectedVariant : (selectedVariant + " · " + vDesc), 4));
            LinearLayout listCard = UiKit.groupedCard(this, p);
            int shown = 0;
            for (TurnipLogic.ReleaseEntry r : catalog.releases) {
                TurnipLogic.DriverAsset a = r.findHostAsset(selectedVariant);
                if (a == null) continue;
                if (shown > 0) listCard.addView(UiKit.hairline(this, p, 18));
                String rSub = (shown++ == 0 ? I18n.t(S.turnip_latest_prefix) : "")
                    + (r.date.isEmpty() ? "" : (r.date + " · ")) + formatSize(a.size);
                listCard.addView(buildHostAssetRow(a, r.tag, rSub, meta));
            }
            col.addView(listCard, matchWrap());
        }

        String repo = catalog != null ? catalog.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;
        addFooterNote(I18n.t(S.turnip_footer_base, repo, I18n.t(S.turnip_footer_proxy_global))
            + "\n" + I18n.t(S.turnip_footer_host));
    }

    private boolean isCatalogRepo(String repo) {
        return repo != null && !repo.isEmpty()
            && (TurnipLogic.TURNIP_DEFAULT_REPO.equals(repo) || (catalog != null && catalog.upstreamRepo.equals(repo)));
    }

    private View buildHostAssetRow(TurnipLogic.DriverAsset asset, String title, String subtitle, Distro.TurnipMeta meta) {
        boolean installed = meta != null && isCatalogRepo(meta.repo)
            && asset.tag.equals(meta.tag) && asset.variant.equals(meta.variant);
        View trailing = installed
            ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
            : downloadIcon();
        return UiKit.settingsRow(this, p, title, subtitle, trailing, v -> confirmDownloadHost(asset));
    }

    private void showHostReleaseVariantsDialog(TurnipLogic.ReleaseEntry rel) {
        String[] items = new String[rel.hostAssets.size()];
        for (int i = 0; i < rel.hostAssets.size(); i++) {
            TurnipLogic.DriverAsset a = rel.hostAssets.get(i);
            String desc = catalog != null ? catalog.variantDescription(a.variant) : "";
            items[i] = a.variant + (a.variant.equals(recommendedVariant) ? I18n.t(S.turnip_rec_bracket) : "")
                + (desc.isEmpty() ? "" : (" — " + desc)) + " (" + formatSize(a.size) + ")";
        }
        new AlertDialog.Builder(this)
            .setTitle(rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date))
            .setItems(items, (d, which) -> confirmDownloadHost(rel.hostAssets.get(which)))
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
    }

    /* ======================== GUEST TURNIP UI (NIX FLAKE) ======================== */

    private void renderGuestSections(Instance inst) {
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.turnip_sec_status)));
        LinearLayout statusCard = UiKit.groupedCard(this, p);
        TurnipLogic.InstalledGuestInfo installed = inst != null ? Distro.readInstalledGuestTurnip(this, inst) : null;

        if (inst != null) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : Distro.getVkIcd(this)).trim();
            if (!customIcd.isEmpty()) {
                String subTxt = I18n.t(S.turnip_guest_custom_icd_sub, customIcd)
                    + (installed != null ? ("\n" + I18n.t(S.turnip_guest_flake_pinned, installed.displayName(catalog))) : "");
                statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_guest_custom_icd_title), subTxt,
                    UiKit.pill(this, I18n.t(S.turnip_pill_custom_icd), p.accentSoft, p.accentText, 0, 22, 11f, 999f), null));
            } else if (installed != null) {
                String disp = installed.isFlakeTurnip ? installed.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local);
                String attrNote = installed.isFlakeTurnip && !installed.slug.isEmpty()
                    ? ("oronix-packages#opengl-driver-turnip-" + installed.slug) : "/run/opengl-driver";
                statusCard.addView(UiKit.settingsRow(this, p, disp, I18n.t(S.turnip_guest_flake_pinned, attrNote),
                    UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 22, 11f, 999f), null));
            } else {
                statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_not_configured), I18n.t(S.turnip_using_mesa),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f), null));
            }
            if (installed != null && installed.isFlakeTurnip && catalog != null) {
                TurnipLogic.VariantRelease vr = catalog.latestFor(installed.variantName(catalog));
                if (vr != null && vr.guest != null && TurnipLogic.isValidOpenGlDriverAttr(vr.openglDriverAttr)
                        && !vr.tag.isEmpty() && !vr.tag.equals(installed.tag)) {
                    statusCard.addView(UiKit.hairline(this, p, 18));
                    statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_update_available, vr.tag),
                        I18n.t(S.turnip_update_sub, installed.tag, vr.variant, vr.openglDriverAttr),
                        UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                        v -> confirmInstallGuestFlake(inst, vr)));
                }
            }
            if (installed != null) {
                addDangerRow(statusCard, I18n.t(S.turnip_reset_mesa), I18n.t(S.turnip_reset_mesa_sub),
                    v -> confirmResetGuestToMesa(inst));
            }
        } else {
            List<Instance> nixInsts = listNixInstances();
            int activeCount = Distro.countInstancesWithGuestTurnip(this, nixInsts);
            if (nixInsts.isEmpty()) {
                statusCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_guest_global_no_instances),
                    I18n.t(S.turnip_guest_global_no_instances_sub),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f), null));
            } else {
                statusCard.addView(UiKit.settingsRow(this, p,
                    I18n.t(S.turnip_guest_global_count, activeCount, nixInsts.size()),
                    I18n.t(S.turnip_sub_guest_flake_global),
                    UiKit.pill(this, activeCount + "/" + nixInsts.size(),
                        activeCount > 0 ? p.greenPill : p.surfaceMuted,
                        activeCount > 0 ? p.greenPillText : p.textSecondary, 0, 22, 11f, 999f), null));
                for (Instance item : nixInsts) {
                    statusCard.addView(UiKit.hairline(this, p, 18));
                    TurnipLogic.InstalledGuestInfo gi = Distro.readInstalledGuestTurnip(this, item);
                    String customIcd = (item.vkIcd != null ? item.vkIcd : Distro.getVkIcd(this)).trim();
                    String itemSub = !customIcd.isEmpty() ? I18n.t(S.inst_set_turnip_custom_icd, customIcd)
                        : (gi != null ? (gi.isFlakeTurnip ? gi.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local))
                            : I18n.t(S.turnip_using_mesa));
                    statusCard.addView(UiKit.settingsRow(this, p, item.name, itemSub,
                        UiKit.chevron(this, p), v -> startActivity(TurnipActivity.intent(this, false, item.id))));
                }
            }
        }
        col.addView(statusCard, matchWrap());

        addCatalogHeader(I18n.t(S.turnip_sec_guest_catalog), "oronix-packages");
        if (!ensureCatalogReadyCard()) return;

        List<TurnipLogic.VariantRelease> guestVars = catalog.guestVariants();
        LinearLayout listCard = UiKit.groupedCard(this, p);
        if (guestVars.isEmpty()) {
            listCard.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_no_matching_releases), null, null, null));
        } else {
            for (int i = 0; i < guestVars.size(); i++) {
                if (i > 0) listCard.addView(UiKit.hairline(this, p, 18));
                TurnipLogic.VariantRelease vr = guestVars.get(i);
                String rowTitle = vr.variant.equals(recommendedVariant) ? I18n.t(S.turnip_chip_rec, vr.variant) : vr.variant;
                String desc = catalog.variantDescription(vr.variant);
                String tagDate = vr.date.isEmpty() ? vr.tag : I18n.t(S.turnip_tag_date, vr.tag, vr.date);
                String rowSub = (desc.isEmpty() ? "" : (desc + "\n")) + tagDate + " · oronix-packages#" + vr.openglDriverAttr;
                boolean sameSlug = inst != null && installed != null && installed.isFlakeTurnip && vr.slug.equals(installed.slug);
                View trailing = (sameSlug && vr.tag.equals(installed.tag))
                    ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
                    : (sameSlug
                        ? UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 26, 11.5f, 999f)
                        : downloadIcon());
                listCard.addView(UiKit.settingsRow(this, p, rowTitle, rowSub, trailing, v -> {
                    if (inst != null) confirmInstallGuestFlake(inst, vr);
                    else openGuestInstancePicker(vr);
                }));
            }
        }
        col.addView(listCard, matchWrap());
        addFooterNote(I18n.t(S.turnip_footer_guest_flake));
    }

    private List<Instance> listNixInstances() {
        List<Instance> out = new ArrayList<>();
        for (Instance i : InstanceStore.list(this)) if (new File(i.rootfsDir(), "usr/bin/nix").exists()) out.add(i);
        return out;
    }

    /* ======================== SHARED UI HELPERS ======================== */

    private ImageView downloadIcon() {
        ImageView dl = new ImageView(this);
        dl.setImageResource(R.drawable.ic_download);
        dl.setImageTintList(ColorStateList.valueOf(p.accentText));
        dl.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
        return dl;
    }

    private void addDangerRow(LinearLayout card, String title, String sub, View.OnClickListener onClick) {
        card.addView(UiKit.hairline(this, p, 18));
        LinearLayout row = UiKit.settingsRow(this, p, title, sub, null, onClick);
        ((TextView) ((LinearLayout) row.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
        card.addView(row);
    }

    private void addCatalogHeader(String sectionTitle, String sourceLabel) {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = matchWrap();
        hlp.setMargins(dp(4), dp(18), dp(4), dp(8));
        hdr.addView(UiKit.text(this, sectionTitle, 13f, p.textSecondary, UiKit.SANS_MED),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        StringBuilder tagSb = new StringBuilder(sourceLabel);
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        String mirrorMode = Distro.getGithubMirrorMode(this);
        if (!effProxy.isEmpty()) tagSb.append(I18n.t(S.turnip_tag_proxy));
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) tagSb.append(I18n.t(S.turnip_tag_mirror));
        else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) tagSb.append(I18n.t(S.turnip_tag_auto_mirror));
        if (loading) tagSb.append(I18n.t(S.turnip_tag_fetching));
        else if (fromCache) tagSb.append(I18n.t(S.turnip_tag_cached));
        hdr.addView(UiKit.text(this, tagSb.toString(), 11.5f, p.textTertiary, UiKit.SANS));
        col.addView(hdr, hlp);
    }

    private boolean ensureCatalogReadyCard() {
        if (!isArm64) {
            LinearLayout card = UiKit.groupedCard(this, p);
            card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_unsupported_arch),
                I18n.t(S.turnip_unsupported_arch_sub, Distro.deviceAbi()), null, null));
            col.addView(card, matchWrap());
            return false;
        }
        if (catalog != null) return true;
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
            card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_fetch_failed),
                loadError.isEmpty() ? I18n.t(S.turnip_no_matching_releases) : loadError, null, null));
            card.addView(UiKit.hairline(this, p, 18));
            LinearLayout retry = UiKit.settingsRow(this, p, I18n.t(S.common_retry), null,
                UiKit.chevron(this, p), v -> fetchCatalog(true));
            ((TextView) ((LinearLayout) retry.getChildAt(0)).getChildAt(0)).setTextColor(p.accentText);
            card.addView(retry);
            card.addView(UiKit.hairline(this, p, 18));
            card.addView(UiKit.settingsRow(this, p, I18n.t(S.turnip_net_settings), null,
                UiKit.chevron(this, p), v -> openNetworkSettings()));
        }
        col.addView(card, matchWrap());
        return false;
    }

    private LinearLayout variantChip(String label, String value) {
        boolean sel = value.equals(selectedVariant);
        LinearLayout chip = UiKit.pill(this, label, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
        chip.setBackground(UiKit.rippleRound(this, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentPressed : p.surfacePressed, 999f));
        chip.setPadding(dp(12), dp(4), dp(12), dp(4));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> { if (!sel) { selectedVariant = value; render(); } });
        return chip;
    }

    private TextView miniHeader(String text, int topDp) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS_MED);
        tv.setPadding(dp(4), dp(topDp), dp(4), dp(6));
        return tv;
    }

    private void addFooterNote(String text) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS);
        tv.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(tv);
    }

    /* ======================== CATALOG FETCHING ======================== */

    private void fetchCatalog(boolean force) {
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

        Thread t = new Thread(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            TurnipRepo.CachedCatalog cached = TurnipRepo.readCachedCatalog(app);
            String recCached = recFor(cached != null ? cached.catalog.deviceRules : null, gpu);
            if (!force && cached != null && cached.fresh) {
                applyFetchResult(gen, gpu, recCached, cached.catalog, true, false, "");
                return;
            }
            if (cached != null) applyFetchResult(gen, gpu, recCached, cached.catalog, true, true, "");
            try {
                TurnipLogic.DriverCatalog online = TurnipRepo.fetchCatalogOnline(app, effProxy, cached, cancel);
                applyFetchResult(gen, gpu, recFor(online.deviceRules, gpu), online, false, false, "");
            } catch (Throwable e) {
                if (e instanceof Distro.CancelledException || cancel.isCancelled()) return;
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                applyFetchResult(gen, gpu, recCached, null, fromCache, false, msg);
            }
        }, "TurnipCatalogFetch");
        t.setDaemon(true);
        t.start();
    }

    private String recFor(TurnipLogic.DeviceRules rules, String gpu) {
        return TurnipLogic.recommendTurnipVariant(rules, gpu, GpuDeviceProbe.deviceSocModel(),
            GpuDeviceProbe.deviceManufacturer(), GpuDeviceProbe.deviceBrand(), GpuDeviceProbe.isSamsungOneUi());
    }

    private void applyFetchResult(int gen, String gpu, String rec, TurnipLogic.DriverCatalog cat,
                                  boolean cached, boolean stillLoading, String err) {
        main.post(() -> {
            if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
            gpuRenderer = gpu;
            recommendedVariant = rec;
            if (cat != null) { catalog = cat; fromCache = cached; }
            loading = stillLoading;
            if (!err.isEmpty()) {
                if (catalog != null) Toast.makeText(this, I18n.t(S.turnip_refresh_failed_cached, err), Toast.LENGTH_LONG).show();
                else loadError = err;
            } else {
                loadError = "";
            }
            render();
        });
    }

    /* ======================== HOST ACTIONS (DOWNLOAD / IMPORT / REMOVE) ======================== */

    private void confirmDownloadHost(TurnipLogic.DriverAsset asset) {
        String effProxy = Distro.getProxy(this);
        String mirrorMode = Distro.getGithubMirrorMode(this);
        String customMirror = Distro.getGithubCustomMirror(this);
        String repo = catalog != null ? catalog.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;
        String desc = catalog != null ? catalog.variantDescription(asset.variant) : "";
        StringBuilder msg = new StringBuilder();
        if (TurnipLogic.isDetectedNonAdrenoGpu(activeRules(), isArm64, gpuRenderer, recommendedVariant)) {
            msg.append(I18n.t(S.turnip_device_non_adreno, gpuRenderer)).append("\n\n");
        }
        msg.append(I18n.t(S.turnip_dl_target, I18n.t(S.turnip_side_host))).append('\n')
            .append(I18n.t(S.turnip_dl_version, asset.tag)).append('\n')
            .append(I18n.t(S.turnip_dl_variant, asset.variant, desc)).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, formatSize(asset.size))).append('\n');
        if (asset.sha256.length() >= 12) msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("…\n");
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
        msg.append('\n').append(I18n.t(S.turnip_dl_disclaimer_host, repo));

        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_dl_title))
            .setMessage(msg.toString())
            .setPositiveButton(I18n.t(S.turnip_dl_btn), (d, w) -> {
                Context app = getApplicationContext();
                Distro.CancelToken cancel = new Distro.CancelToken();
                AtomicInteger hs = new AtomicInteger(HOST_IDLE);
                AtomicReference<String> lg = new AtomicReference<>("");
                runOp(I18n.t(S.turnip_op_dl_host), cancel, progress -> {
                    TurnipRepo.downloadAndInstallHost(app, repo, asset, Distro.getProxy(app), cancel,
                        (text, pct) -> progress.onStage(text, Math.min(96, pct)));
                    hs.set(evaluateAndMaybeRestartWayland(app, progress));
                    lg.set(WaylandServer.gpuStatusLabel(app));
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    selectedVariant = asset.variant;
                    onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_installed_toast, asset.tag, asset.variant));
                });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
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
        if (!isHost || req != REQ_PICK_FILE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String displayName = "";
        try (Cursor c = getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) displayName = c.getString(0).trim();
        } catch (Throwable ignored) {}
        String finalName = displayName;
        Context app = getApplicationContext();
        AtomicInteger hs = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> lg = new AtomicReference<>("");
        runOp(I18n.t(S.turnip_op_imp_host), null, progress -> {
            progress.onStage(I18n.t(S.turnip_stage_verify_save), 40);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Distro.importHostTurnipStream(app, in, finalName);
            }
            WaylandServer.clearCachedGpuFlags();
            hs.set(evaluateAndMaybeRestartWayland(app, progress));
            lg.set(WaylandServer.gpuStatusLabel(app));
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_imported_host)));
    }

    private void confirmRemoveHost() {
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_confirm_rm_host_title))
            .setMessage(I18n.t(S.turnip_confirm_rm_host_msg))
            .setPositiveButton(I18n.t(S.common_remove), (d, w) -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_rm), null, progress -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    Distro.removeHostTurnip(app);
                    WaylandServer.clearCachedGpuFlags();
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    render();
                    if (WaylandServer.isRunning()) promptRestartWayland(I18n.t(S.turnip_removed_host_title), I18n.t(S.turnip_removed_host_msg));
                    else Toast.makeText(this, I18n.t(S.turnip_removed_host_toast), Toast.LENGTH_SHORT).show();
                });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
    }

    private void onHostDriverChanged(int hostState, String liveGpu, String toast) {
        setResult(RESULT_OK);
        render();
        if (hostState == HOST_RESTARTED_OK) {
            Toast.makeText(this, I18n.t(S.turnip_host_live_toast, liveGpu), Toast.LENGTH_LONG).show();
        } else if (hostState == HOST_WINDOWS_OPEN || hostState == HOST_RESTART_FAILED) {
            promptRestartWayland(I18n.t(S.turnip_updated_host_title), I18n.t(S.turnip_updated_host_msg));
        } else {
            Toast.makeText(this, I18n.t(S.turnip_installed_host_next, toast), Toast.LENGTH_LONG).show();
        }
    }

    private static int evaluateAndMaybeRestartWayland(Context app, Distro.InstallListener progress) {
        if (!WaylandServer.isRunning()) return HOST_IDLE;
        if (WaylandServer.windowCount() == 0 && LinuxService.listRunningApps(null).isEmpty()) {
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_restart_wl), 98);
            return WaylandServer.restart(app) ? HOST_RESTARTED_OK : HOST_RESTART_FAILED;
        }
        return HOST_WINDOWS_OPEN;
    }

    private void promptRestartWayland(String title, String message) {
        new AlertDialog.Builder(this)
            .setTitle(title).setMessage(message)
            .setPositiveButton(I18n.t(S.turnip_restart_wayland_now), (d, w) -> {
                Context app = getApplicationContext();
                AtomicReference<String> st = new AtomicReference<>("");
                runOp(I18n.t(S.turnip_restarting_wl), null, progress -> {
                    progress.onStage(I18n.t(S.turnip_stage_restart_wl), 50);
                    WaylandServer.restart(app);
                    st.set(WaylandServer.gpuStatusLabel(app));
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    render();
                    String lbl = st.get();
                    Toast.makeText(this, (lbl == null || lbl.isEmpty()) ? WaylandServer.gpuStatusLabel(this) : lbl, Toast.LENGTH_LONG).show();
                });
            })
            .setNegativeButton(I18n.t(S.turnip_later), null).show();
    }

    /* ======================== GUEST ACTIONS (FLAKE INSTALL & RESET TO MESA) ======================== */

    private void confirmInstallGuestFlake(Instance inst, TurnipLogic.VariantRelease vr) {
        StringBuilder msg = new StringBuilder();
        if (TurnipLogic.isDetectedNonAdrenoGpu(activeRules(), isArm64, gpuRenderer, recommendedVariant)) {
            msg.append(I18n.t(S.turnip_device_non_adreno, gpuRenderer)).append("\n\n");
        }
        String desc = catalog != null ? catalog.variantDescription(vr.variant) : "";
        String varLabel = desc.isEmpty() ? vr.variant : (vr.variant + " (" + desc + ")");
        String tagDate = vr.date.isEmpty() ? vr.tag : I18n.t(S.turnip_tag_date, vr.tag, vr.date);
        msg.append(I18n.t(S.turnip_flake_confirm_msg, inst.name, tagDate, varLabel,
            NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL + "#" + vr.openglDriverAttr));

        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_flake_confirm_title))
            .setMessage(msg.toString())
            .setPositiveButton(I18n.t(S.common_install), (d, w) -> runGuestFlakeInstall(Collections.singletonList(inst), vr))
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
    }

    private void openGuestInstancePicker(TurnipLogic.VariantRelease vr) {
        List<Instance> nixInsts = listNixInstances();
        if (nixInsts.isEmpty()) {
            new AlertDialog.Builder(this)
                .setTitle(I18n.t(S.turnip_guest_global_no_instances))
                .setMessage(I18n.t(S.turnip_guest_global_no_instances_sub))
                .setPositiveButton(I18n.t(S.common_ok), null).show();
            return;
        }
        if (nixInsts.size() == 1) { confirmInstallGuestFlake(nixInsts.get(0), vr); return; }
        String[] labels = new String[nixInsts.size()];
        boolean[] checked = new boolean[nixInsts.size()];
        for (int i = 0; i < nixInsts.size(); i++) {
            Instance inst = nixInsts.get(i);
            TurnipLogic.InstalledGuestInfo gi = Distro.readInstalledGuestTurnip(this, inst);
            labels[i] = inst.name + " (" + (gi != null ? gi.displayName(catalog) : I18n.t(S.turnip_using_mesa)) + ")";
            checked[i] = true;
        }
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_flake_pick_instances_title, vr.variant))
            .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
            .setPositiveButton(I18n.t(S.common_install), (d, w) -> {
                List<Instance> chosen = new ArrayList<>();
                for (int i = 0; i < nixInsts.size(); i++) if (checked[i]) chosen.add(nixInsts.get(i));
                if (!chosen.isEmpty()) runGuestFlakeInstall(chosen, vr);
            })
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
    }

    private void runGuestFlakeInstall(List<Instance> targets, TurnipLogic.VariantRelease vr) {
        Context app = getApplicationContext();
        Distro.CancelToken cancel = new Distro.CancelToken();
        List<Instance> okList = new ArrayList<>();
        List<String> errs = new ArrayList<>();
        int total = targets.size();

        runOp(I18n.t(S.turnip_op_flake_install), cancel, progress -> {
            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) throw new Distro.CancelledException();
                Instance inst = targets.get(i);
                int idx = i, basePct = (i * 100) / total, span = Math.max(1, 100 / total);
                try {
                    Distro.installGuestTurnipFromFlake(app, inst, vr.openglDriverAttr, cancel, (stage, subPct) -> {
                        int overall = Math.min(99, basePct + (Math.max(0, subPct) * span) / 100);
                        progress.onStage(total == 1 ? stage : I18n.t(S.turnip_flake_batch_progress, idx + 1, total, inst.name, stage),
                            Math.max(1, overall));
                    });
                    okList.add(inst);
                } catch (Distro.CancelledException ce) {
                    throw ce;
                } catch (Throwable e) {
                    String em = e.getMessage() != null ? e.getMessage() : e.toString();
                    if (total == 1) throw (e instanceof Exception) ? (Exception) e : new Exception(em, e);
                    errs.add("• " + inst.name + ": " + em);
                }
            }
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> {
            setResult(RESULT_OK);
            render();
            if (errs.isEmpty()) {
                Toast.makeText(this, total == 1
                    ? I18n.t(S.turnip_flake_installed_toast, vr.variant + " · " + vr.tag)
                    : I18n.t(S.turnip_flake_batch_done, vr.variant, okList.size()), Toast.LENGTH_LONG).show();
            } else {
                new AlertDialog.Builder(this)
                    .setTitle(I18n.t(S.turnip_op_failed))
                    .setMessage(I18n.t(S.turnip_flake_batch_partial, okList.size(), errs.size(), String.join("\n", errs)))
                    .setPositiveButton(I18n.t(S.common_ok), null).show();
            }
        });
    }

    private void confirmResetGuestToMesa(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.turnip_confirm_reset_mesa_title))
            .setMessage(I18n.t(S.turnip_confirm_reset_mesa_msg, inst.name))
            .setPositiveButton(I18n.t(S.common_reset), (d, w) -> {
                Context app = getApplicationContext();
                Distro.CancelToken cancel = new Distro.CancelToken();
                runOp(I18n.t(S.turnip_op_reset_mesa), cancel,
                    progress -> Distro.resetGuestTurnipToMesa(app, inst, cancel, progress),
                    () -> {
                        setResult(RESULT_OK);
                        render();
                        Toast.makeText(this, I18n.t(S.turnip_reset_mesa_toast, inst.name), Toast.LENGTH_LONG).show();
                    });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null).show();
    }

    /* ======================== PROGRESS DIALOG ======================== */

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

        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(title).setView(box).setCancelable(false);
        if (cancel != null) b.setNegativeButton(I18n.t(S.common_cancel), (d, w) -> cancel.cancel());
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
                    if (cancelled) Toast.makeText(this, I18n.t(S.turnip_op_cancelled), Toast.LENGTH_SHORT).show();
                    else new AlertDialog.Builder(this).setTitle(I18n.t(S.turnip_op_failed)).setMessage(errMsg)
                        .setPositiveButton(I18n.t(S.common_ok), null).show();
                });
            }
        }, "TurnipOp");
        t.setDaemon(true);
        t.start();
    }

    private static String formatSize(long bytes) { return TurnipRepo.formatSize(bytes); }
    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private int dp(float v) { return UiKit.dp(this, v); }
}
