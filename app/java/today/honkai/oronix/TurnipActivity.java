package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** Dedicated page for downloading, updating, or importing host (Android) or guest (Linux) Turnip drivers. */
public final class TurnipActivity extends Activity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final int REQ_PICK_FILE = 401;
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_RELEASES_JSON = 4 * 1024 * 1024;
    private static final String CACHE_FILE = "turnip-releases-banners.json";

    static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) {
            i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        }
        return i;
    }

    private static final class Asset {
        final String name;
        final String variant;
        final String downloadUrl;
        final String sha256;
        final long size;

        Asset(String name, String variant, String downloadUrl, String sha256, long size) {
            this.name = name;
            this.variant = variant;
            this.downloadUrl = downloadUrl;
            this.sha256 = sha256;
            this.size = size;
        }
    }

    private static final class Release {
        final String tag;
        final String date;
        final List<Asset> assets;

        Release(String tag, String date, List<Asset> assets) {
            this.tag = tag;
            this.date = date;
            this.assets = assets;
        }

        Asset findVariant(String variant) {
            for (Asset a : assets) if (a.variant.equals(variant)) return a;
            return null;
        }

        List<String> variantNames() {
            List<String> out = new ArrayList<>(assets.size());
            for (Asset a : assets) out.add(a.variant);
            return out;
        }
    }

    private static volatile boolean gpuProbed;
    private static volatile String cachedGpuRenderer = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();

    private UiKit.Palette p;
    private LinearLayout col;
    private boolean isHost;
    private String instanceId;
    private boolean isArm64;

    private List<Release> releases = new ArrayList<>();
    private List<Release> otherReleases = new ArrayList<>();
    private String gpuRenderer = "";
    private String recommendedVariant = "";
    private boolean loading;
    private boolean fromCache;
    private String loadError = "";
    private String selectedVariant = "";
    private boolean variantInitialized;

    private Distro.CancelToken fetchCancel;
    private Distro.CancelToken activeOpCancel;
    private AlertDialog progressDlg;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        Intent in = getIntent();
        isHost = in != null && in.getBooleanExtra(EXTRA_IS_HOST, false);
        instanceId = (!isHost && in != null) ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        if (instanceId != null && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        isArm64 = "arm64-v8a".equals(Distro.deviceAbi());
        if (isArm64) {
            gpuRenderer = cachedGpuRenderer;
            recommendedVariant = MirrorLogic.recommendTurnipVariant(gpuRenderer, deviceSocModel());
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, "返回");
        back.setOnClickListener(v -> finish());
        topBar.addView(back);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        if (isArm64) {
            ImageView net = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, "代理与 GitHub 镜像");
            net.setOnClickListener(v -> showNetworkDialog());
            topBar.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, "刷新版本列表");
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
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        render();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark) recreate();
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

        TextView title = UiKit.text(this, isHost ? "宿主 Turnip 驱动" : "客体 Turnip 驱动",
            28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        String subtitle = isHost
            ? "Android Bionic 版 · 供 Wayland 合成器硬件呈现（arm64-v8a）"
            : (inst != null
                ? ("Linux glibc 版 · 仅覆写实例「" + inst.name + "」（aarch64-linux）")
                : "Linux glibc 版 · 所有未独享配置的实例共享（aarch64-linux）");
        if (isArm64) {
            String hw = !gpuRenderer.isEmpty() ? gpuRenderer : deviceSocModel();
            if (!recommendedVariant.isEmpty() && !hw.isEmpty()) {
                subtitle += "\n当前设备：" + hw + " · 推荐 " + recommendedVariant;
            } else if (!gpuRenderer.isEmpty() && !gpuRenderer.toLowerCase(Locale.US).contains("adreno")) {
                subtitle += "\n当前设备：" + gpuRenderer + "（Turnip 仅支持高通 Adreno）";
            }
        }
        TextView sub = UiKit.text(this, subtitle, 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        /* Current status & local actions */
        col.addView(UiKit.sectionHeader(this, p, "当前状态"));
        LinearLayout statusCard = MirrorsActivity.groupedCard(this, p);
        addStatusRow(statusCard, inst, hasFile, summary, meta, blockedErr);

        Release latest = releases.isEmpty() ? null : releases.get(0);
        Asset updateAsset = null;
        if (latest != null && meta != null) {
            String updTag = MirrorLogic.pickTurnipUpdateTag(
                meta.repo, meta.tag, meta.variant, latest.tag, latest.variantNames());
            if (!updTag.isEmpty()) {
                updateAsset = meta.variant.isEmpty() ? latest.assets.get(0) : latest.findVariant(meta.variant);
            }
        }
        if (updateAsset != null) {
            Asset chosen = updateAsset;
            statusCard.addView(UiKit.hairline(this, p, 18));
            LinearLayout updBtn = UiKit.pill(this, "更新", p.accentSoft, p.accentText,
                R.drawable.ic_download, 28, 12f, 999f);
            statusCard.addView(UiKit.settingsRow(this, p, "发现新版本 " + latest.tag,
                "当前：" + meta.tag + " · " + chosen.variant + " · " + formatSize(chosen.size),
                updBtn, v -> confirmDownload(latest, chosen, isHost, inst)));
        }
        addSyncOtherRow(statusCard, inst, meta, updateAsset != null);

        statusCard.addView(UiKit.hairline(this, p, 18));
        statusCard.addView(UiKit.settingsRow(this, p, "导入自定义驱动",
            "选择本地 .so 或 .zip 驱动包（自动解压并校验 ELF）",
            UiKit.chevron(this, p), v -> openFilePicker()));

        if (isHost && hasFile && !blockedErr.isEmpty()) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            statusCard.addView(UiKit.settingsRow(this, p, "重置熔断标记",
                "清除失败记录，下次启动 Wayland 时重试当前驱动",
                UiKit.chevron(this, p), v -> {
                    Distro.resetHostTurnipBreaker(getApplicationContext());
                    WaylandServer.clearCachedGpuFlags();
                    render();
                    Toast.makeText(this, "已重置熔断，下次启动 Wayland 将重试", Toast.LENGTH_SHORT).show();
                }));
        }

        if (hasFile) {
            statusCard.addView(UiKit.hairline(this, p, 18));
            String rmTitle = isHost ? "移除已导入驱动" : (inst != null ? "移除实例独享驱动" : "移除共享驱动");
            String rmSub = isHost
                ? (WaylandServer.hasBundledTurnip(this) ? "移除后将回退到 APK 内置驱动" : "移除后将回退到 wl_shm 软件呈现")
                : (inst != null ? "移除后将回退到全局共享驱动或纯 Mesa" : "移除后未独享的实例将回退到纯 Mesa");
            LinearLayout rmRow = UiKit.settingsRow(this, p, rmTitle, rmSub, null, v -> confirmRemove(inst));
            ((TextView) ((LinearLayout) rmRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            statusCard.addView(rmRow);
        }
        col.addView(statusCard, matchWrap());

        /* Online releases */
        addOnlineSection(meta);

        StringBuilder note = new StringBuilder();
        note.append("在线列表来自 GitHub 仓库 ").append(MirrorLogic.TURNIP_DEFAULT_REPO)
            .append("（Mesa main 自动构建，发布前未经真机逐一测试），仅展示与当前侧匹配的构建（已自动过滤 Wayland 专用包与调试符号）。")
            .append("列表本地缓存 10 分钟，点右上角可配置代理 / GitHub 镜像或强制刷新；下载自动遵循")
            .append(inst != null ? "此实例或全局代理" : "全局或系统代理")
            .append("，并核验 GitHub 提供的 SHA-256 摘要。");
        if (isHost) {
            note.append("\n宿主驱动加载失败或崩溃时，Oronix 会在下次启动自动熔断并回退，避免闪退循环。");
        } else {
            note.append("\n客体驱动变更后，需在实例菜单执行「更新/修复图形底座」以重新修补依赖并生效。");
        }
        TextView noteTv = UiKit.text(this, note.toString(), 12f, p.textTertiary, UiKit.SANS);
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
                rowTitle = label.isEmpty() ? "已导入自定义驱动" : label;
                rowSub = "已自动熔断并回退：" + blockedErr + "\n" + summary;
                pillText = "已熔断"; pillBg = p.dangerSoft; pillFg = p.danger;
            } else if (hasFile) {
                rowTitle = label.isEmpty() ? "已导入自定义驱动" : label;
                rowSub = "优先于内置 · " + summary
                    + (WaylandServer.isRunning() ? ("\n" + WaylandServer.gpuStatusLabel(this)) : "");
                pillText = "已安装"; pillBg = p.greenPill; pillFg = p.greenPillText;
            } else if (WaylandServer.hasBundledTurnip(this)) {
                rowTitle = "APK 内置驱动";
                rowSub = "可直接下载或导入新版覆盖"
                    + (WaylandServer.isRunning() ? ("\n" + WaylandServer.gpuStatusLabel(this)) : "");
                pillText = "内置"; pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            } else {
                rowTitle = "未配置";
                rowSub = "当前将使用 wl_shm 软件呈现";
                pillText = "未安装"; pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            }
        } else if (inst != null) {
            if (hasFile) {
                rowTitle = label.isEmpty() ? "实例独享驱动" : label;
                rowSub = summary + "\n变更后需重建此实例图形底座";
                pillText = "独享"; pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                String shared = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
                    Distro.turnipSlot(false, null));
                if (!shared.isEmpty()) {
                    rowTitle = "继承全局共享";
                    rowSub = shared;
                    pillText = "继承"; pillBg = p.surfaceMuted; pillFg = p.textSecondary;
                } else {
                    rowTitle = "未配置";
                    rowSub = "当前仅使用 Mesa 底座";
                    pillText = "未安装"; pillBg = p.surfaceMuted; pillFg = p.textSecondary;
                }
            }
        } else {
            if (hasFile) {
                rowTitle = label.isEmpty() ? "已导入自定义驱动" : label;
                rowSub = summary + "\n变更后请在各实例菜单点击「更新/修复图形底座」";
                pillText = "已安装"; pillBg = p.greenPill; pillFg = p.greenPillText;
            } else {
                rowTitle = "未配置";
                rowSub = "当前仅使用 Mesa 底座";
                pillText = "未安装"; pillBg = p.surfaceMuted; pillFg = p.textSecondary;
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
        TextView hTitle = UiKit.text(this, "在线下载与更新", 13f, p.textSecondary, UiKit.SANS_MED);
        hdr.addView(hTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        StringBuilder tagSb = new StringBuilder("Banners-Turnip");
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        String mirror = Distro.getGithubMirror(this);
        if (!effProxy.isEmpty()) tagSb.append(" · 代理");
        if (!mirror.isEmpty()) tagSb.append(" · 镜像");
        if (loading) tagSb.append(" · 获取中");
        else if (fromCache) tagSb.append(" · 缓存");
        hdr.addView(UiKit.text(this, tagSb.toString(), 11.5f, p.textTertiary, UiKit.SANS));
        col.addView(hdr, hlp);

        if (!isArm64) {
            LinearLayout card = MirrorsActivity.groupedCard(this, p);
            card.addView(UiKit.settingsRow(this, p, "当前架构不支持 Turnip",
                "设备 ABI 为 " + Distro.deviceAbi() + "，Turnip 仅支持 arm64-v8a 高通 Adreno 设备。",
                null, null));
            col.addView(card, matchWrap());
            return;
        }

        if (releases.isEmpty()) {
            LinearLayout card = MirrorsActivity.groupedCard(this, p);
            if (loading) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(18), dp(16), dp(18), dp(16));
                ProgressBar pb = new ProgressBar(this);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(20), dp(20));
                plp.setMarginEnd(dp(12));
                row.addView(pb, plp);
                row.addView(UiKit.text(this, "正在从 GitHub 获取发布列表...", 14f, p.textSecondary, UiKit.SANS));
                card.addView(row);
            } else {
                String err = loadError.isEmpty() ? "未找到匹配的发布版本。" : loadError;
                card.addView(UiKit.settingsRow(this, p, "获取发布列表失败", err, null, null));
                card.addView(UiKit.hairline(this, p, 18));
                LinearLayout retry = UiKit.settingsRow(this, p, "重试", null,
                    UiKit.chevron(this, p), v -> fetchReleases(true));
                ((TextView) ((LinearLayout) retry.getChildAt(0)).getChildAt(0)).setTextColor(p.accentText);
                card.addView(retry);
                card.addView(UiKit.hairline(this, p, 18));
                card.addView(UiKit.settingsRow(this, p, "代理与 GitHub 镜像", networkSummary(inst),
                    UiKit.chevron(this, p), v -> showNetworkDialog()));
            }
            col.addView(card, matchWrap());
            return;
        }

        List<String> variants = collectVariants();
        if (!variantInitialized) {
            variantInitialized = true;
            if (meta != null && !meta.variant.isEmpty() && variants.contains(meta.variant)) {
                selectedVariant = meta.variant;
            } else if (!recommendedVariant.isEmpty() && variants.contains(recommendedVariant)) {
                selectedVariant = recommendedVariant;
            }
        }
        if (!selectedVariant.isEmpty() && !variants.contains(selectedVariant)) {
            selectedVariant = "";
        }

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(10));
        chips.addView(variantChip("全部", ""));
        for (String v : variants) {
            String lbl = v.equals(recommendedVariant) ? (v + " · 推荐") : v;
            LinearLayout chip = variantChip(lbl, v);
            chips.addView(chip, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        col.addView(hsv, matchWrap());

        if (selectedVariant.isEmpty()) {
            Release latest = releases.get(0);
            String latestLbl = "最新 · " + latest.tag + (latest.date.isEmpty() ? "" : ("（" + latest.date + "）"));
            col.addView(miniHeader(latestLbl, 4));
            LinearLayout latestCard = MirrorsActivity.groupedCard(this, p);
            for (int i = 0; i < latest.assets.size(); i++) {
                if (i > 0) latestCard.addView(UiKit.hairline(this, p, 18));
                Asset a = latest.assets.get(i);
                String desc = MirrorLogic.turnipVariantDesc(a.variant)
                    + (a.variant.equals(recommendedVariant) ? " · 推荐" : "")
                    + " · " + formatSize(a.size);
                latestCard.addView(buildAssetRow(latest, a, a.variant, desc, meta));
            }
            col.addView(latestCard, matchWrap());

            if (releases.size() > 1) {
                col.addView(miniHeader("历史版本", 14));
                LinearLayout histCard = MirrorsActivity.groupedCard(this, p);
                for (int i = 1; i < releases.size(); i++) {
                    if (i > 1) histCard.addView(UiKit.hairline(this, p, 18));
                    Release r = releases.get(i);
                    boolean isCurTag = meta != null && MirrorLogic.TURNIP_DEFAULT_REPO.equals(meta.repo)
                        && r.tag.equals(meta.tag);
                    String rSub = (r.date.isEmpty() ? "" : (r.date + " · "))
                        + r.assets.size() + " 个变体" + (isCurTag ? (" · 已安装 " + meta.variant) : "");
                    histCard.addView(UiKit.settingsRow(this, p, r.tag, rSub,
                        UiKit.chevron(this, p), v -> showReleaseVariantsDialog(r)));
                }
                col.addView(histCard, matchWrap());
            }
        } else {
            col.addView(miniHeader(selectedVariant + " · " + MirrorLogic.turnipVariantDesc(selectedVariant), 4));
            LinearLayout listCard = MirrorsActivity.groupedCard(this, p);
            int shown = 0;
            for (int i = 0; i < releases.size(); i++) {
                Release r = releases.get(i);
                Asset a = r.findVariant(selectedVariant);
                if (a == null) continue;
                if (shown > 0) listCard.addView(UiKit.hairline(this, p, 18));
                String rSub = (i == 0 ? "最新 · " : "")
                    + (r.date.isEmpty() ? "" : (r.date + " · "))
                    + formatSize(a.size);
                listCard.addView(buildAssetRow(r, a, r.tag, rSub, meta));
                shown++;
            }
            col.addView(listCard, matchWrap());
        }
    }

    private View buildAssetRow(Release rel, Asset asset, String title, String subtitle, Distro.TurnipMeta meta) {
        boolean installed = meta != null
            && MirrorLogic.TURNIP_DEFAULT_REPO.equals(meta.repo)
            && rel.tag.equals(meta.tag)
            && asset.variant.equals(meta.variant);
        View trailing;
        if (installed) {
            trailing = UiKit.pill(this, "已安装", p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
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
        for (Release r : releases) {
            for (Asset a : r.assets) set.add(a.variant);
        }
        List<String> out = new ArrayList<>(set);
        out.sort(Comparator.comparingInt(MirrorLogic::turnipVariantRank)
            .thenComparing(String::compareToIgnoreCase));
        return out;
    }

    private void showReleaseVariantsDialog(Release rel) {
        String[] items = new String[rel.assets.size()];
        for (int i = 0; i < rel.assets.size(); i++) {
            Asset a = rel.assets.get(i);
            items[i] = a.variant + (a.variant.equals(recommendedVariant) ? " [推荐]" : "")
                + " — " + MirrorLogic.turnipVariantDesc(a.variant) + " (" + formatSize(a.size) + ")";
        }
        new AlertDialog.Builder(this)
            .setTitle(rel.tag + (rel.date.isEmpty() ? "" : ("（" + rel.date + "）")))
            .setItems(items, (d, which) -> confirmDownload(rel, rel.assets.get(which), isHost, currentInstance()))
            .setNegativeButton("取消", null)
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
        Proxy proxy = Distro.parseProxy(inst != null ? inst.effectiveProxy(app) : Distro.getProxy(app));
        String mirror = Distro.getGithubMirror(app);
        boolean hostSide = isHost;

        Thread t = new Thread(() -> {
            String gpu = probeGpuRenderer();
            String rec = MirrorLogic.recommendTurnipVariant(gpu, deviceSocModel());
            File cache = new File(app.getCacheDir(), CACHE_FILE);
            List<Release> cached = null;
            List<Release> cachedOther = null;
            if (cache.isFile() && cache.length() <= MAX_RELEASES_JSON) {
                try {
                    String raw = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
                    cached = parseReleases(raw, hostSide);
                    cachedOther = parseReleases(raw, !hostSide);
                } catch (Throwable ignored) {}
            }
            if (!force && cached != null && !cached.isEmpty()
                && (System.currentTimeMillis() - cache.lastModified()) < CACHE_TTL_MS) {
                List<Release> hit = cached;
                List<Release> hitOther = cachedOther != null ? cachedOther : new ArrayList<>();
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = hit;
                    otherReleases = hitOther;
                    fromCache = true;
                    loading = false;
                    loadError = "";
                    render();
                });
                return;
            }
            if (cached != null && !cached.isEmpty()) {
                List<Release> stale = cached;
                List<Release> staleOther = cachedOther != null ? cachedOther : new ArrayList<>();
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = stale;
                    otherReleases = staleOther;
                    fromCache = true;
                    render();
                });
            }
            try {
                String body = null;
                List<Release> parsed = null;
                List<Release> parsedOther = null;
                if (!mirror.isEmpty()) {
                    try {
                        String mUrl = MirrorLogic.applyGithubMirror(MirrorLogic.TURNIP_RELEASES_URL, mirror);
                        String mBody = Distro.fetchSmallText(app, mUrl, proxy,
                            "application/vnd.github+json", MAX_RELEASES_JSON, cancel);
                        List<Release> mp = parseReleases(mBody, hostSide);
                        if (!mp.isEmpty()) {
                            body = mBody;
                            parsed = mp;
                            parsedOther = parseReleases(mBody, !hostSide);
                        }
                    } catch (Throwable me) {
                        if (me instanceof Distro.CancelledException || cancel.isCancelled()) throw me;
                    }
                }
                if (body == null) {
                    body = Distro.fetchSmallText(app, MirrorLogic.TURNIP_RELEASES_URL, proxy,
                        "application/vnd.github+json", MAX_RELEASES_JSON, cancel);
                    parsed = parseReleases(body, hostSide);
                    parsedOther = parseReleases(body, !hostSide);
                }
                File tmp = new File(app.getCacheDir(), CACHE_FILE + ".tmp");
                try {
                    Files.write(tmp.toPath(), body.getBytes(StandardCharsets.UTF_8));
                    if (!tmp.renameTo(cache)) tmp.delete();
                } catch (Throwable ignored) {
                    tmp.delete();
                }
                List<Release> finalParsed = parsed;
                List<Release> finalOther = parsedOther;
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != fetchGen.get()) return;
                    gpuRenderer = gpu;
                    recommendedVariant = rec;
                    releases = finalParsed;
                    otherReleases = finalOther;
                    fromCache = false;
                    loading = false;
                    loadError = "";
                    render();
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
                        Toast.makeText(this, "刷新失败（已显示缓存）：" + msg, Toast.LENGTH_LONG).show();
                    } else {
                        loadError = msg;
                    }
                    render();
                });
            }
        }, "TurnipFetch");
        t.setDaemon(true);
        t.start();
    }

    private static List<Release> parseReleases(String json, boolean host) throws Exception {
        JSONArray arr = new JSONArray(json);
        List<Release> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null || r.optBoolean("draft", false)) continue;
            String tag = r.optString("tag_name", "").trim();
            if (tag.isEmpty()) continue;
            String pub = r.optString("published_at", "");
            String date = pub.length() >= 10 ? pub.substring(0, 10) : "";
            JSONArray assetsArr = r.optJSONArray("assets");
            if (assetsArr == null) continue;
            List<Asset> assets = new ArrayList<>();
            for (int j = 0; j < assetsArr.length(); j++) {
                JSONObject a = assetsArr.optJSONObject(j);
                if (a == null) continue;
                String name = a.optString("name", "").trim();
                String variant = MirrorLogic.classifyTurnipVariant(name, tag, host);
                if (variant == null) continue;
                String url = MirrorLogic.normalizeUrl(a.optString("browser_download_url", ""));
                if (!url.startsWith("https://")) continue;
                String sha = MirrorLogic.normalizeSha256Digest(a.optString("digest", ""));
                long size = Math.max(0L, a.optLong("size", 0L));
                assets.add(new Asset(name, variant, url, sha, size));
            }
            if (assets.isEmpty()) continue;
            assets.sort(Comparator.comparingInt((Asset a) -> MirrorLogic.turnipVariantRank(a.variant))
                .thenComparing(a -> a.variant, String.CASE_INSENSITIVE_ORDER));
            out.add(new Release(tag, date, assets));
        }
        return out;
    }

    private void confirmDownload(Release rel, Asset asset, boolean targetIsHost, Instance targetInst) {
        String sideLabel = targetIsHost ? "宿主（Android）"
            : (targetInst != null ? ("客体（实例「" + targetInst.name + "」）") : "客体（共享）");
        String mirror = Distro.getGithubMirror(this);
        StringBuilder msg = new StringBuilder();
        msg.append("目标：").append(sideLabel).append('\n')
            .append("版本：").append(rel.tag).append('\n')
            .append("变体：").append(asset.variant).append("（").append(MirrorLogic.turnipVariantDesc(asset.variant)).append("）\n")
            .append("文件：").append(asset.name).append("（").append(formatSize(asset.size)).append("）\n");
        if (!asset.sha256.isEmpty()) {
            msg.append("SHA-256：").append(asset.sha256.substring(0, 12)).append("…\n");
        }
        if (!mirror.isEmpty()) {
            msg.append("镜像：").append(mirror).append('\n');
        }
        msg.append("\n来自 ").append(MirrorLogic.TURNIP_DEFAULT_REPO)
            .append(" 的 Mesa main 自动构建（未经真机逐一测试）。下载完成后将自动校验并替换当前")
            .append(targetIsHost ? "宿主" : "客体").append("驱动。");
        new AlertDialog.Builder(this)
            .setTitle(targetIsHost == isHost ? "下载并安装 Turnip" : ("同步安装" + sideLabel))
            .setMessage(msg.toString())
            .setPositiveButton("下载并安装", (d, w) -> downloadAndInstall(rel, asset, targetIsHost, targetInst))
            .setNegativeButton("取消", null)
            .show();
    }

    private void downloadAndInstall(Release rel, Asset asset, boolean targetIsHost, Instance targetInst) {
        Context app = getApplicationContext();
        Instance curInst = currentInstance();
        Proxy proxy = Distro.parseProxy(curInst != null ? curInst.effectiveProxy(app) : Distro.getProxy(app));
        String mirror = Distro.getGithubMirror(app);
        String dlUrl = MirrorLogic.applyGithubMirror(asset.downloadUrl, mirror);
        Distro.CancelToken cancel = new Distro.CancelToken();
        runOp(targetIsHost ? "下载宿主 Turnip 驱动" : "下载客体 Turnip 驱动", cancel, progress -> {
            File tmpZip = new File(app.getCacheDir(), "turnip-dl-" + System.currentTimeMillis() + ".zip");
            try {
                progress.onStage(mirror.isEmpty() ? "正在连接 GitHub..." : "正在连接 GitHub 镜像...", 0);
                if (asset.size > MirrorLogic.TURNIP_MAX_BYTES) {
                    throw new IOException("下载文件超过 64 MiB 上限");
                }
                final boolean[] tooLarge = { false };
                try {
                    Distro.downloadWithRedirects(app, dlUrl, tmpZip, proxy, cancel, (done, total) -> {
                        if (done > MirrorLogic.TURNIP_MAX_BYTES) {
                            tooLarge[0] = true;
                            cancel.cancel();
                            return;
                        }
                        long denom = total > 0 ? total : asset.size;
                        int pct = denom > 0 ? (int) Math.min(80L, (done * 80L) / denom) : 0;
                        String text = "正在下载 " + asset.name + "\n" + formatSize(done)
                            + (denom > 0 ? (" / " + formatSize(denom)) : "");
                        progress.onStage(text, pct);
                    });
                } catch (Distro.CancelledException ce) {
                    if (tooLarge[0]) throw new IOException("下载文件超过 64 MiB 上限");
                    throw ce;
                }
                if (tooLarge[0] || tmpZip.length() > MirrorLogic.TURNIP_MAX_BYTES) {
                    throw new IOException("下载文件超过 64 MiB 上限");
                }
                if (!asset.sha256.isEmpty()) {
                    progress.onStage("正在校验 SHA-256...", 86);
                    String got = Distro.fileSha256(tmpZip);
                    if (!asset.sha256.equals(got)) {
                        throw new IOException("下载文件 SHA-256 校验失败，请重试");
                    }
                }
                progress.onStage("正在解压并校验 ELF...", 94);
                Distro.TurnipMeta meta = new Distro.TurnipMeta(
                    MirrorLogic.TURNIP_DEFAULT_REPO, rel.tag, asset.name, asset.variant, "", "");
                Distro.importTurnipZip(app, targetIsHost, targetInst, tmpZip, meta);
                if (targetIsHost) WaylandServer.clearCachedGpuFlags();
                progress.onStage("已完成", 100);
            } finally {
                tmpZip.delete();
            }
        }, () -> {
            if (targetIsHost == isHost) selectedVariant = asset.variant;
            onDriverInstalled(targetIsHost, targetInst, "已安装 " + rel.tag + " · " + asset.variant);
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
            Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_LONG).show();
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
        runOp(isHost ? "导入宿主 Turnip" : "导入客体 Turnip", null, progress -> {
            progress.onStage("正在校验并保存驱动...", 40);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Distro.importTurnipStream(app, isHost, inst, in, displayName);
            }
            if (isHost) WaylandServer.clearCachedGpuFlags();
            progress.onStage("已完成", 100);
        }, () -> onDriverInstalled(isHost, inst, isHost ? "已导入宿主 Turnip" : "已导入客体 Turnip"));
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

    private void onDriverInstalled(boolean targetIsHost, Instance targetInst, String toast) {
        if (targetIsHost == isHost) setResult(RESULT_OK);
        render();
        if (targetIsHost) {
            if (WaylandServer.isRunning()) {
                promptRestartWayland("已更新宿主 Turnip",
                    "已保存到宿主驱动目录并清除熔断记录。是否立即重启 Wayland 服务以生效？（若系统链接器仍缓存旧版，重启 Oronix 即可）");
            } else {
                Toast.makeText(this, toast + "，将在下次启动图形窗口时加载", Toast.LENGTH_LONG).show();
            }
        } else if (targetInst != null) {
            Toast.makeText(this, toast + "，返回后可立即重建图形底座", Toast.LENGTH_LONG).show();
        } else {
            new AlertDialog.Builder(this)
                .setTitle("已更新共享 Turnip")
                .setMessage("已保存到共享目录并同步到未单独配置驱动的实例。请在对应实例详情页菜单点击「更新/修复图形底座」以生效。")
                .setPositiveButton("确定", null)
                .show();
        }
    }

    private void confirmRemove(Instance inst) {
        String title = isHost ? "移除宿主 Turnip？" : (inst != null ? "移除实例独享 Turnip？" : "移除共享 Turnip？");
        String msg = isHost
            ? "将删除已导入的宿主驱动并清除熔断记录。"
            : (inst != null
                ? "将删除此实例独享的 /opt/turnip/libvulkan_freedreno.so 并同步配置。"
                : "将删除共享目录中的客体驱动并同步到未独享的实例。");
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("移除", (d, w) -> {
                Context app = getApplicationContext();
                runOp("移除 Turnip 驱动", null, progress -> {
                    progress.onStage("正在移除并同步配置...", 50);
                    if (isHost) {
                        Distro.removeHostTurnip(app);
                        WaylandServer.clearCachedGpuFlags();
                    } else {
                        Distro.removeGuestTurnip(app, inst);
                    }
                    progress.onStage("已完成", 100);
                }, () -> {
                    setResult(RESULT_OK);
                    render();
                    if (isHost && WaylandServer.isRunning()) {
                        promptRestartWayland("已移除宿主 Turnip",
                            "已删除导入的驱动。是否立即重启 Wayland 服务以切换？（将关闭当前 Linux 窗口）");
                    } else if (isHost) {
                        Toast.makeText(this, "已移除已导入的宿主 Turnip 驱动", Toast.LENGTH_SHORT).show();
                    } else if (inst != null) {
                        Toast.makeText(this, "已移除实例独享驱动，返回后可重建图形底座", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, "已移除共享驱动，请在各实例重建图形底座", Toast.LENGTH_LONG).show();
                    }
                });
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void promptRestartWayland(String title, String message) {
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("立即重启 Wayland", (d, w) -> {
                WaylandServer.restart(this);
                render();
                Toast.makeText(this, WaylandServer.gpuStatusLabel(this), Toast.LENGTH_LONG).show();
            })
            .setNegativeButton("稍后", null)
            .show();
    }

    private interface OpTask { void run(Distro.InstallListener progress) throws Exception; }

    private void runOp(String title, Distro.CancelToken cancel, OpTask task, Runnable onDone) {
        if (activeOpCancel != null) return;
        Distro.CancelToken tok = cancel != null ? cancel : new Distro.CancelToken();
        activeOpCancel = tok;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView msg = UiKit.text(this, "准备中...", 13.5f, p.textSecondary, UiKit.SANS);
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
            b.setNegativeButton("取消", (d, w) -> cancel.cancel());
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
                        Toast.makeText(this, "已取消操作", Toast.LENGTH_SHORT).show();
                    } else {
                        new AlertDialog.Builder(this)
                            .setTitle("操作失败")
                            .setMessage(errMsg)
                            .setPositiveButton("确定", null)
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
        Release otherRel = null;
        Asset otherAsset = null;
        for (Release r : otherReleases) {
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
            : (otherFile.isFile() ? "自定义版" : "未安装");
        String title = otherIsHost ? (inst != null ? "同步更新宿主驱动（全局）" : "同步更新宿主驱动")
            : "同步更新客体驱动（共享）";
        String sub = "对齐到 " + meta.tag + " · " + meta.variant + " · " + formatSize(otherAsset.size)
            + "（当前：" + otherCur + "）";
        LinearLayout btn = UiKit.pill(this, "同步",
            hasUpdate ? p.surfaceMuted : p.accentSoft,
            hasUpdate ? p.textPrimary : p.accentText, 0, 28, 12f, 999f);
        Release finalRel = otherRel;
        Asset finalAsset = otherAsset;
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.settingsRow(this, p, title, sub, btn,
            v -> confirmDownload(finalRel, finalAsset, otherIsHost, null)));
    }

    private String networkSummary(Instance inst) {
        String proxy = inst != null ? inst.effectiveProxy(this) : Distro.getProxy(this);
        String mirror = Distro.getGithubMirror(this);
        String pTxt = proxy.isEmpty() ? "代理：默认" : ("代理：" + proxy);
        String mTxt = mirror.isEmpty() ? "镜像：直连" : ("镜像：" + mirror);
        return pTxt + " · " + mTxt;
    }

    private void showNetworkDialog() {
        Instance inst = currentInstance();
        String globalProxy = Distro.getProxy(this);
        String oldProxy = inst != null ? (inst.proxy != null ? inst.proxy : "") : globalProxy;
        String oldMirror = Distro.getGithubMirror(this);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        String proxyLbl = inst != null
            ? ("此实例 HTTP 代理（留空跟随全局：" + (globalProxy.isEmpty() ? "系统默认" : globalProxy) + "）")
            : "全局 HTTP 代理（留空跟随系统）";
        EditText proxyEt = MirrorsActivity.addField(this, p, box, proxyLbl,
            "例如 127.0.0.1:7890", oldProxy, false);
        EditText mirrorEt = MirrorsActivity.addField(this, p, box, "GitHub 镜像前缀（全局，留空直连）",
            "例如 https://gh.example.com", oldMirror, true);
        TextView hint = UiKit.text(this,
            "镜像会将下载链接改写为 <前缀>/https://... 并仍核验 SHA-256；获取发布列表时优先尝试镜像，失败自动回退直连。请仅填写可信镜像。",
            11.5f, p.textTertiary, UiKit.SANS);
        hint.setPadding(0, dp(8), 0, 0);
        box.addView(hint);

        new AlertDialog.Builder(this)
            .setTitle("代理与 GitHub 镜像")
            .setView(box)
            .setPositiveButton("保存", (d, w) -> {
                String newProxy = proxyEt.getText().toString().trim();
                String rawMirror = mirrorEt.getText().toString().trim();
                String newMirror = MirrorLogic.normalizeUrl(rawMirror);
                if (!rawMirror.isEmpty() && newMirror.isEmpty()) {
                    Toast.makeText(this, "镜像前缀无效，请以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show();
                    return;
                }
                if (!newProxy.equals(oldProxy)) {
                    if (inst != null) {
                        inst.proxy = newProxy.isEmpty() ? null : newProxy;
                        InstanceStore.save(this);
                        Distro.syncRuntimeConfig(this, inst);
                    } else {
                        Distro.setProxy(this, newProxy);
                        Distro.syncAllInstalled(this);
                    }
                }
                Distro.setGithubMirror(this, newMirror);
                if (releases.isEmpty() || !newProxy.equals(oldProxy) || !newMirror.equals(oldMirror)) {
                    fetchReleases(true);
                } else {
                    render();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private static String deviceSocModel() {
        return Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null ? Build.SOC_MODEL.trim() : "";
    }

    private static String probeGpuRenderer() {
        if (gpuProbed) return cachedGpuRenderer;
        String r = "";
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (dpy != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
                int[] cfgAttr = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
                };
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] n = new int[1];
                if (EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, n, 0) && n[0] > 0) {
                    ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{ EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
                    surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0],
                        new int[]{ EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE }, 0);
                    if (ctx != EGL14.EGL_NO_CONTEXT && surf != EGL14.EGL_NO_SURFACE
                        && EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                        String s = GLES20.glGetString(GLES20.GL_RENDERER);
                        if (s != null) r = s.trim();
                        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
        }
        cachedGpuRenderer = r;
        gpuProbed = true;
        return r;
    }

    private static String formatSize(long bytes) {
        return bytes > 0 ? InstanceStore.formatBytes(bytes) : "大小未知";
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
