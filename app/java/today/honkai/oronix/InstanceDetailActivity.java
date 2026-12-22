package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

public final class InstanceDetailActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int FILTER_ALL = 0;
    private static final int FILTER_GUI = 1;
    private static final int FILTER_TERM = 2;
    private static final int REQ_IMPORT_TURNIP = 304;
    private static final int REQ_STORAGE = 305;
    private static final int REQ_EXPORT_TEMPLATE = 306;

    private UiKit.Palette p;
    private int i18nVer;
    private String instanceId;
    private int lastCols = 1;
    private boolean pendingStorageCheck;
    private TemplateLogic.TemplateSpec pendingExportTemplate;
    private int filterMode = FILTER_ALL;
    private boolean showHidden = false;
    private String searchQuery = "";

    private TextView collapsedTitle;
    private TextView bigTitle;
    private TextView bigSub;
    private LinearLayout heroHost;
    private TextView appsHeader;
    private LinearLayout appsContainer;
    private ImageView clearSearchBtn;

    private List<AppCatalog.LinuxApp> allApps = new ArrayList<>();
    private final Map<String, Bitmap> iconMap = new HashMap<>();
    private final Runnable stateListener = this::refreshHero;
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshHero();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();
        lastCols = UiKit.gridColumns(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        /* --- Top App Bar --- */
        FrameLayout topBar = new FrameLayout(this);
        topBar.setMinimumHeight(dp(52));

        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START | Gravity.CENTER_VERTICAL);
        blp.setMarginStart(dp(8));
        back.setOnClickListener(v -> finish());
        topBar.addView(back, blp);

        collapsedTitle = UiKit.text(this, inst.name, 17f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(collapsedTitle);
        collapsedTitle.setAlpha(0f);
        FrameLayout.LayoutParams ctlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        ctlp.setMarginStart(dp(56));
        ctlp.setMarginEnd(dp(100));
        topBar.addView(collapsedTitle, ctlp);

        LinearLayout rightActs = new LinearLayout(this);
        rightActs.setOrientation(LinearLayout.HORIZONTAL);
        rightActs.setGravity(Gravity.CENTER_VERTICAL);
        ImageView gear = UiKit.iconButton(this, p, R.drawable.ic_settings, p.textPrimary, I18n.t(S.inst_cd_settings));
        gear.setOnClickListener(v -> showInstanceSettings());
        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, I18n.t(S.inst_cd_more));
        more.setOnClickListener(this::showOverflowMenu);
        rightActs.addView(gear);
        rightActs.addView(more, UiKit.lpWrap(this, 2, 0, 0, 0));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL);
        rlp.setMarginEnd(dp(8));
        topBar.addView(rightActs, rlp);

        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- Scroll Body --- */
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            float start = dp(32), end = dp(84);
            float a = Math.max(0f, Math.min(1f, (sy - start) / (end - start)));
            collapsedTitle.setAlpha(a);
            float inv = 1f - a * 0.65f;
            if (bigTitle != null) bigTitle.setAlpha(inv);
            if (bigSub != null) bigSub.setAlpha(inv);
        });

        LinearLayout col = UiKit.centeredColumn(this, true);

        bigTitle = UiKit.text(this, inst.name, 28f, p.textPrimary, UiKit.SANS_BOLD);
        bigTitle.setPadding(dp(2), dp(8), dp(2), dp(2));
        col.addView(bigTitle);

        bigSub = UiKit.text(this, inst.distroLabel() + "  ·  " + inst.id, 13.5f, p.textSecondary, UiKit.SANS);
        bigSub.setPadding(dp(2), 0, dp(2), dp(16));
        col.addView(bigSub);

        heroHost = new LinearLayout(this);
        heroHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(heroHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Apps Section Header */
        LinearLayout appHdr = new LinearLayout(this);
        appHdr.setOrientation(LinearLayout.HORIZONTAL);
        appHdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ahlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ahlp.topMargin = dp(20);
        ahlp.bottomMargin = dp(10);

        appsHeader = UiKit.text(this, I18n.t(S.inst_apps_header), 13.5f, p.textSecondary, UiKit.SANS_MED);
        appsHeader.setPadding(dp(4), 0, 0, 0);
        appHdr.addView(appsHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView storeBtn = UiKit.iconButton(this, p, R.drawable.ic_box, p.textPrimary, I18n.t(S.inst_cd_store));
        storeBtn.setOnClickListener(v -> StoreActivity.open(this, inst.id));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) storeBtn.setVisibility(View.GONE);
        ImageView tuneBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.inst_cd_filter));
        tuneBtn.setOnClickListener(this::showFilterMenu);
        ImageView refBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.inst_cd_refresh_apps));
        refBtn.setOnClickListener(v -> scanApps(true));
        ImageView addAppBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.inst_cd_add_app));
        addAppBtn.setOnClickListener(v -> showAddCustomAppDialog(null));
        appHdr.addView(storeBtn);
        appHdr.addView(tuneBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(refBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(addAppBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        col.addView(appHdr, ahlp);

        /* Search Pill */
        LinearLayout searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(UiKit.roundRect(this, p.surfaceMuted, 16f));
        searchBar.setMinimumHeight(dp(46));
        searchBar.setPadding(dp(14), dp(4), dp(8), dp(4));

        ImageView sIcon = new ImageView(this);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        searchBar.addView(sIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        EditText searchEt = new EditText(this);
        searchEt.setBackground(null);
        searchEt.setSingleLine(true);
        searchEt.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchEt.setHint(I18n.t(S.inst_search_hint));
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14.5f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(I18n.currentLocale()) : "";
                clearSearchBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                renderApps();
            }
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearSearchBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, I18n.t(S.inst_cd_clear_search));
        clearSearchBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearSearchBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearSearchBtn);

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.bottomMargin = dp(12);
        col.addView(searchBar, sblp);

        appsContainer = new LinearLayout(this);
        appsContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(appsContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(l, t + dp(4), r, dp(4));
            scroll.setPadding(l, 0, r, b + dp(12));
        });

        refreshHero();
        scanApps(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (Distro.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        refreshHero();
        if (!AppCatalog.isCached(instanceId)) scanApps(false);
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer || UiKit.gridColumns(this) != lastCols) {
            recreate();
        }
    }

    private void refreshHero() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) { finish(); return; }
        bigTitle.setText(inst.name);
        collapsedTitle.setText(inst.name);
        String scaleSub = inst.scale120 > 0 ? ("  ·  " + DesktopLogic.formatScale(inst.scale120)) : "";
        bigSub.setText(inst.distroLabel() + "  ·  " + inst.id + scaleSub);

        boolean running = LinuxService.isRunning(inst.id);
        heroHost.removeAllViews();

        FrameLayout card = running
            ? UiKit.watermarkCard(this, p.greenBgStart, p.greenBgEnd, 22f, R.drawable.ic_check_badge, 0, 128, 18, 28)
            : UiKit.watermarkCard(this, p.surface, p.surface, 22f, R.drawable.ic_power, p.watermarkMuted, 132, 20, 32);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(20), dp(18), dp(20), dp(18));

        TextView st = UiKit.text(this, running ? I18n.t(S.common_running) : I18n.t(S.common_stopped), 20f,
            running ? p.greenBtnText : p.textPrimary, UiKit.SANS_BOLD);
        inner.addView(st);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        TurnipLogic.GpuState gpuState = Distro.classifyInstanceGpu(this, inst);
        chips.addView(UiKit.metaChip(this, p,
            TurnipLogic.gpuBadgeLabel(gpuState),
            R.drawable.ic_gpu, running));
        String effUser = inst.effectiveUsername();
        chips.addView(UiKit.metaChip(this, p,
            inst.fakeRoot ? "fake-root" : (effUser.isEmpty() ? I18n.t(S.inst_user_normal_chip) : effUser), R.drawable.ic_shield, running),
            UiKit.lpWrap(this, 6, 0, 0, 0));
        if (running) {
            int ac = RunningTasksDialog.activeItemCount(inst.id);
            chips.addView(UiKit.clickableMetaChip(this, p,
                DesktopLogic.formatInstanceChipLabel(ac, true), R.drawable.ic_apps, true,
                v -> RunningTasksDialog.show(this, inst.id)),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        inner.addView(chips, clp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        if (running) {
            LinearLayout stopBtn = UiKit.tonalButton(this, I18n.t(S.inst_btn_shutdown), R.drawable.ic_power, p.greenBtnBg, p.greenBtnText, p.greenPill);
            stopBtn.setOnClickListener(v -> LinuxService.stopInstance(this, inst.id));
            LinearLayout restartBtn = UiKit.tonalButton(this, I18n.t(S.main_restart_btn), R.drawable.ic_refresh, p.greenBtnBg, p.greenBtnText, p.greenPill);
            restartBtn.setOnClickListener(v -> LinuxService.restartInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, I18n.t(S.tasks_term_title), R.drawable.ic_terminal, p.greenBtnBg, p.greenBtnText, p.greenPill);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(stopBtn);
            btns.addView(restartBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        } else {
            LinearLayout startBtn = UiKit.tonalButton(this, I18n.t(S.common_start), R.drawable.ic_play, p.accentSoft, p.accentText, p.accentPressed);
            startBtn.setOnClickListener(v -> LinuxService.startInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, I18n.t(S.tasks_term_title), R.drawable.ic_terminal, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(startBtn);
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btlp.topMargin = dp(16);
        inner.addView(btns, btlp);

        card.addView(inner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        heroHost.addView(card, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!Distro.hasAllFilesAccess(this) && !Distro.isStorageHintDismissed(this)
                && Distro.usesExternalStorageBinds(this, inst)) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.roundRect(this, p.surface, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.addView(UiKit.text(this, I18n.t(S.inst_storage_banner_title), 14f, p.textPrimary, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this, I18n.t(S.inst_storage_banner_sub),
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(4), 0, dp(10));
            banner.addView(sub);
            LinearLayout bRow = new LinearLayout(this);
            bRow.setOrientation(LinearLayout.HORIZONTAL);
            bRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout go = UiKit.tonalButton(this, I18n.t(S.main_go_enable),
                R.drawable.ic_shield, p.accentSoft, p.accentText, p.accentPressed);
            go.setOnClickListener(v -> openStoragePermissionSettings());
            bRow.addView(go);
            LinearLayout skip = UiKit.tonalButton(this, I18n.t(S.main_not_now), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            skip.setOnClickListener(v -> {
                Distro.setStorageHintDismissed(this, true);
                refreshHero();
            });
            bRow.addView(skip, UiKit.lpWrap(this, 8, 0, 0, 0));
            banner.addView(bRow);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(10);
            heroHost.addView(banner, slp);
        }

        TurnipLogic.TurnipSyncState turnipSync = Distro.checkGuestTurnipSyncState(this, inst);
        if (turnipSync.isDirty()) {
            int titleId;
            int subId;
            if (turnipSync == TurnipLogic.TurnipSyncState.NEED_REMOVE) {
                titleId = S.inst_turnip_sync_remove_title;
                subId = S.inst_turnip_sync_remove_sub;
            } else if (turnipSync == TurnipLogic.TurnipSyncState.NEED_UPDATE) {
                titleId = S.inst_turnip_sync_update_title;
                subId = S.inst_turnip_sync_update_sub;
            } else {
                titleId = S.inst_turnip_sync_add_title;
                subId = S.inst_turnip_sync_add_sub;
            }
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.addView(UiKit.text(this, I18n.t(titleId), 14f, p.accentText, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this, I18n.t(subId), 12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(2), 0, 0);
            banner.addView(sub);
            banner.setOnClickListener(v -> syncOpenGlDriver(inst));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(10);
            heroHost.addView(banner, tlp);
        }

        int flakeSt = Distro.checkFlakeTemplateStatus(this, inst);
        if (flakeSt != MirrorLogic.FLAKE_OK) {
            boolean custom = flakeSt == MirrorLogic.FLAKE_CUSTOM_AVAILABLE;
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.addView(UiKit.text(this,
                custom ? I18n.t(S.inst_flake_custom_title) : I18n.t(S.inst_flake_updated_title),
                14f, p.accentText, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this,
                custom ? I18n.t(S.inst_flake_custom_sub) : I18n.t(S.inst_flake_updated_sub),
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(2), 0, 0);
            banner.addView(sub);
            banner.setOnClickListener(v -> {
                if (custom) showCustomFlakeUpdateDialog(inst);
                else installRuntimeBase(inst);
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(10);
            heroHost.addView(banner, blp);
        }
    }

    private void showCustomFlakeUpdateDialog(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.inst_flake_dlg_title))
            .setMessage(I18n.t(S.inst_flake_dlg_msg))
            .setPositiveButton(I18n.t(S.inst_flake_dlg_replace), (d, w) -> {
                try {
                    Distro.applyBundledFlakeTemplate(this, inst);
                    installRuntimeBase(inst);
                } catch (IOException e) {
                    Toast.makeText(this, I18n.t(S.inst_flake_update_failed, e.getMessage()), Toast.LENGTH_LONG).show();
                }
            })
            .setNeutralButton(I18n.t(S.inst_flake_dlg_edit), (d, w) ->
                ConfigEditorActivity.open(this, inst.id, MirrorLogic.FLAKE_NIX_PATH))
            .setNegativeButton(I18n.t(S.inst_flake_dlg_ignore), (d, w) -> {
                Distro.dismissFlakeTemplateUpdate(this, inst);
                refreshHero();
            })
            .show();
    }

    private void scanApps(boolean force) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        new Thread(() -> {
            List<AppCatalog.LinuxApp> list = AppCatalog.scan(inst, force);
            int visCount = 0;
            for (AppCatalog.LinuxApp a : list) {
                if (AppCatalog.isVisible(inst, a)) visCount++;
            }
            if (inst.cachedAppCount != visCount) {
                inst.cachedAppCount = visCount;
                InstanceStore.save(getApplicationContext());
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                allApps = list;
                renderApps();
                if (force) Toast.makeText(this,
                    I18n.p(S.inst_scanned_apps_one, S.inst_scanned_apps_other, list.size()), Toast.LENGTH_SHORT).show();
            });
        }, "ScanApps").start();
    }

    private void renderApps() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        List<AppCatalog.LinuxApp> filtered = new ArrayList<>();
        for (AppCatalog.LinuxApp a : allApps) {
            boolean visible = AppCatalog.isVisible(inst, a);
            if (!showHidden && !visible) continue;
            if (filterMode == FILTER_GUI && a.terminal) continue;
            if (filterMode == FILTER_TERM && !a.terminal) continue;
            if (!searchQuery.isEmpty()) {
                String hay = (a.name + " " + a.execBase + " " + a.key + " " + a.execClean).toLowerCase(I18n.currentLocale());
                if (!hay.contains(searchQuery)) continue;
            }
            filtered.add(a);
        }
        appsHeader.setText(filtered.isEmpty()
            ? I18n.t(S.inst_apps_header) : I18n.t(S.inst_apps_header_count, filtered.size()));
        appsContainer.removeAllViews();

        if (filtered.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(UiKit.roundRect(this, p.surface, 20f));
            empty.setPadding(dp(24), dp(36), dp(24), dp(32));

            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_apps);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(dp(36), dp(36)));

            TextView t = UiKit.text(this, searchQuery.isEmpty() ? I18n.t(S.inst_empty_apps_title) : I18n.t(S.inst_empty_search_title),
                15.5f, p.textPrimary, UiKit.SANS_BOLD);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(12), 0, dp(4));
            empty.addView(t);

            TextView s = UiKit.text(this,
                searchQuery.isEmpty() ? I18n.t(S.inst_empty_apps_sub) : I18n.t(S.inst_empty_search_sub),
                13f, p.textSecondary, UiKit.SANS);
            s.setGravity(Gravity.CENTER);
            empty.addView(s);

            appsContainer.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return;
        }

        List<View> cards = new ArrayList<>(filtered.size());
        for (AppCatalog.LinuxApp app : filtered) cards.add(buildAppCard(inst, app));
        UiKit.addToGrid(this, appsContainer, cards, UiKit.gridColumns(this), 10);
    }

    private View buildAppCard(Instance inst, AppCatalog.LinuxApp app) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 18f));
        card.setClickable(true);
        card.setFocusable(true);
        card.setPadding(dp(14), dp(12), dp(8), dp(12));
        card.setOnClickListener(v -> launchApp(inst, app));
        card.setOnLongClickListener(v -> { showAppMenu(v, inst, app); return true; });

        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        UiKit.clipRounded(icon, dp(10));
        Bitmap existing = iconMap.get(app.key);
        if (existing != null) {
            icon.setImageBitmap(existing);
        } else {
            icon.setImageBitmap(AppCatalog.makeMonogram(app.name, 96));
            icon.setTag(app.key);
            AppCatalog.loadIconAsync(this, inst, app, bmp -> {
                if (bmp != null) {
                    iconMap.put(app.key, bmp);
                    if (app.key.equals(icon.getTag())) icon.setImageBitmap(bmp);
                }
            });
        }
        card.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView name = UiKit.text(this, app.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(name);
        info.addView(name);

        String subTxt = !app.execBase.isEmpty() ? app.execBase : app.key;
        if (app.key.endsWith(".desktop") && !app.key.equalsIgnoreCase(app.execBase + ".desktop")) {
            subTxt = app.key.substring(0, app.key.length() - 8);
        }
        TextView sub = UiKit.text(this, subTxt, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(sub);
        sub.setPadding(0, dp(2), 0, 0);
        info.addView(sub);

        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.setMarginStart(dp(12));
        ilp.setMarginEnd(dp(8));
        card.addView(info, ilp);

        Instance.AppOverride ov = inst.appOverrides.get(app.key);
        boolean hasOv = ov != null && !ov.isEmpty();
        String tag;
        int tagBg = p.surfaceMuted, tagFg = p.textSecondary;
        if (!AppCatalog.isVisible(inst, app)) {
            tag = I18n.t(S.inst_tag_hidden);
        } else if (hasOv) {
            boolean hasSc = ov.scale120 > 0;
            String wsShort = DesktopLogic.formatWindowSizeShort(ov.windowSize);
            String oLbl = DesktopLogic.ORIENT_LANDSCAPE.equals(ov.orientation) ? I18n.t(S.inst_orient_landscape)
                : (DesktopLogic.ORIENT_PORTRAIT.equals(ov.orientation) ? I18n.t(S.inst_orient_portrait) : "");
            String oShort = DesktopLogic.ORIENT_LANDSCAPE.equals(ov.orientation) ? I18n.t(S.inst_orient_landscape_short)
                : (DesktopLogic.ORIENT_PORTRAIT.equals(ov.orientation) ? I18n.t(S.inst_orient_portrait_short) : "");
            List<String> tagParts = new ArrayList<>(3);
            if (!wsShort.isEmpty()) tagParts.add(wsShort);
            if (hasSc) tagParts.add(DesktopLogic.formatScale(ov.scale120));
            if (!oShort.isEmpty()) tagParts.add(tagParts.isEmpty() ? oLbl : oShort);
            if (!tagParts.isEmpty()) {
                StringBuilder tb = new StringBuilder();
                for (int ti = 0; ti < tagParts.size(); ti++) {
                    if (ti > 0) tb.append(' ');
                    tb.append(tagParts.get(ti));
                }
                tag = tb.toString();
            } else {
                tag = I18n.t(S.inst_tag_customized);
            }
            tagBg = p.accentSoft; tagFg = p.accentText;
        } else if (app.custom) {
            tag = I18n.t(S.common_custom);
        } else if (app.terminal) {
            tag = I18n.t(S.tasks_term_title);
        } else {
            tag = "GUI";
        }
        card.addView(UiKit.pill(this, tag, tagBg, tagFg, 0, 24, 11f, 999f));

        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.inst_cd_actions));
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(v -> showAppMenu(v, inst, app));
        card.addView(dots, UiKit.lpWrap(this, 2, 0, 0, 0));
        return card;
    }

    private void launchApp(Instance inst, AppCatalog.LinuxApp app) {
        Intent i = new Intent(this, ShortcutLaunchActivity.class);
        i.setAction(ShortcutLaunchActivity.ACTION_LAUNCH);
        i.putExtra(ShortcutLaunchActivity.EXTRA_INSTANCE_ID, inst.id);
        i.putExtra(ShortcutLaunchActivity.EXTRA_APP_KEY, app.key);
        startActivity(i);
    }

    private void openTerminal(String instId) {
        Intent i = new Intent(this, TerminalActivity.class);
        i.putExtra(TerminalActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    /* ======================== MENUS & DIALOGS ======================== */

    private void showOverflowMenu(View anchor) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.tasks_open_terminal));
        boolean hasNix = new File(inst.rootfsDir(), "usr/bin/nix").exists();
        if (hasNix) {
            pm.getMenu().add(0, 6, 1, I18n.t(S.inst_cd_store));
            pm.getMenu().add(0, 10, 2, I18n.t(S.inst_menu_apply_tpl));
            pm.getMenu().add(0, 11, 3, I18n.t(S.inst_menu_export_tpl));
        }
        pm.getMenu().add(0, 9, 4, I18n.t(S.inst_menu_update_runtime));
        pm.getMenu().add(0, 8, 5, I18n.t(S.inst_menu_edit_config));
        pm.getMenu().add(0, 12, 6, I18n.t(S.inst_menu_ssh_keys));
        pm.getMenu().add(0, 2, 7, I18n.t(S.tasks_menu_logs));
        pm.getMenu().add(0, 3, 8, I18n.t(S.inst_menu_shortcut_perm));
        pm.getMenu().add(0, 4, 9, I18n.t(S.inst_menu_reset));
        pm.getMenu().add(0, 5, 10, I18n.t(S.inst_menu_delete));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) openTerminal(inst.id);
            else if (id == 6) StoreActivity.open(this, inst.id);
            else if (id == 10) showApplyTemplateDialog(inst);
            else if (id == 11) showExportTemplateDialog(inst);
            else if (id == 9) installRuntimeBase(inst);
            else if (id == 8) ConfigEditorActivity.open(this, inst.id, null);
            else if (id == 12) showSshKeysDialog(inst);
            else if (id == 2) {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, inst.id);
                startActivity(i);
            } else if (id == 3) {
                openAppDetailsSettings();
            } else if (id == 4) {
                confirmReset(inst);
            } else if (id == 5) {
                confirmDelete(inst);
            }
            return true;
        });
        pm.show();
    }

    private void showFilterMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, (filterMode == FILTER_ALL ? "✓ " : "") + I18n.t(S.inst_filter_all));
        pm.getMenu().add(0, 2, 1, (filterMode == FILTER_GUI ? "✓ " : "") + I18n.t(S.inst_filter_gui));
        pm.getMenu().add(0, 3, 2, (filterMode == FILTER_TERM ? "✓ " : "") + I18n.t(S.inst_filter_term));
        pm.getMenu().add(0, 4, 3, (showHidden ? "✓ " : "") + I18n.t(S.inst_filter_show_hidden));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) filterMode = FILTER_ALL;
            else if (id == 2) filterMode = FILTER_GUI;
            else if (id == 3) filterMode = FILTER_TERM;
            else if (id == 4) showHidden = !showHidden;
            renderApps();
            return true;
        });
        pm.show();
    }

    private void showAppMenu(View anchor, Instance inst, AppCatalog.LinuxApp app) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_start));
        pm.getMenu().add(0, 2, 1, I18n.t(S.inst_app_menu_pin));
        pm.getMenu().add(0, 3, 2, I18n.t(S.inst_app_menu_edit));
        boolean hidden = !AppCatalog.isVisible(inst, app);
        if (!app.hiddenByDefault) pm.getMenu().add(0, 4, 3, hidden ? I18n.t(S.inst_app_menu_unhide) : I18n.t(S.inst_app_menu_hide));
        if (app.custom) pm.getMenu().add(0, 5, 4, I18n.t(S.inst_app_menu_del_custom));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchApp(inst, app);
            } else if (id == 2) {
                Bitmap bmp = iconMap.get(app.key);
                if (bmp == null) bmp = AppCatalog.getCachedIcon(this, inst, app);
                boolean ok = AppCatalog.pinShortcut(this, inst, app, bmp);
                if (!ok) {
                    new AlertDialog.Builder(this)
                        .setTitle(I18n.t(S.inst_pin_failed_title))
                        .setMessage(I18n.t(S.inst_pin_failed_msg))
                        .setPositiveButton(I18n.t(S.inst_pin_go_settings), (d, w) -> openAppDetailsSettings())
                        .setNegativeButton(I18n.t(S.common_cancel), null)
                        .show();
                }
            } else if (id == 3) {
                showEditAppDialog(inst, app);
            } else if (id == 4) {
                Instance.AppOverride ov = inst.appOverrides.computeIfAbsent(app.key, k -> new Instance.AppOverride());
                ov.hidden = !ov.hidden;
                if (ov.isEmpty()) inst.appOverrides.remove(app.key);
                InstanceStore.save(this);
                renderApps();
            } else if (id == 5) {
                inst.customApps.removeIf(c -> c.key.equals(app.key));
                inst.appOverrides.remove(app.key);
                InstanceStore.save(this);
                AppCatalog.invalidate(inst.id);
                scanApps(true);
            }
            return true;
        });
        pm.show();
    }

    private void showEditAppDialog(Instance inst, AppCatalog.LinuxApp app) {
        Instance.AppOverride cur = inst.appOverrides.get(app.key);
        if (cur == null) cur = new Instance.AppOverride();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        TextView note = UiKit.text(this, recipeDescription(app, cur.recipe), 12f, p.textSecondary, UiKit.SANS);
        note.setBackground(UiKit.roundRect(this, p.bg, 10f));
        note.setPadding(dp(10), dp(8), dp(10), dp(8));
        box.addView(note);

        Spinner recipeSpin = null;
        if (!app.terminal || app.recipe != DesktopLogic.RECIPE_NONE || !cur.recipe.isEmpty()) {
            box.addView(fieldLabel(I18n.t(S.inst_app_recipe)));
            recipeSpin = recipeSpinner(cur.recipe, app);
            recipeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                    note.setText(recipeDescription(app, recipeValue(pos)));
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            box.addView(recipeSpin);
        }

        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int inheritedS120 = inst.scale120 > 0 ? inst.scale120 : sysS120;
        String inhLabel = inst.scale120 > 0
            ? I18n.t(S.inst_scale_follow_inst, DesktopLogic.formatScale(inst.scale120))
            : I18n.t(S.inst_scale_follow_sys, DesktopLogic.formatScale(sysS120));
        int[] scaleVals = buildScaleValues(cur.scale120);
        Spinner scaleSpin = null;
        Spinner winSizeSpin = null;
        LinearLayout customWinBox = null;
        EditText customWinW = null;
        EditText customWinH = null;
        CheckBox customWinFit = null;
        int customWsIdx = DesktopLogic.WIN_SIZE_PRESETS.length;
        if (!app.terminal) {
            box.addView(fieldLabel(I18n.t(S.inst_app_scale_label)));
            scaleSpin = scaleSpinner(scaleVals, cur.scale120, inhLabel);
            box.addView(scaleSpin);

            box.addView(fieldLabel(I18n.t(S.inst_app_window_size)));
            String curWs = DesktopLogic.normalizeWindowSize(cur.windowSize);
            String[] wsOpts = new String[customWsIdx + 1];
            int wsSel = -1;
            for (int i = 0; i < customWsIdx; i++) {
                wsOpts[i] = DesktopLogic.formatWindowSizeLabel(DesktopLogic.WIN_SIZE_PRESETS[i]);
                if (DesktopLogic.WIN_SIZE_PRESETS[i].equals(curWs)) wsSel = i;
            }
            wsOpts[customWsIdx] = I18n.t(S.inst_winsize_custom_opt);
            if (wsSel < 0) wsSel = curWs.isEmpty() ? 0 : customWsIdx;
            winSizeSpin = makeSpinner(wsOpts, wsSel);
            box.addView(winSizeSpin);

            customWinBox = new LinearLayout(this);
            customWinBox.setOrientation(LinearLayout.VERTICAL);
            customWinBox.setPadding(0, dp(4), 0, dp(2));
            LinearLayout dimRow = new LinearLayout(this);
            dimRow.setOrientation(LinearLayout.HORIZONTAL);
            dimRow.setGravity(Gravity.CENTER_VERTICAL);
            customWinW = new EditText(this);
            customWinW.setInputType(InputType.TYPE_CLASS_NUMBER);
            customWinW.setSingleLine(true);
            customWinW.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
            customWinW.setHint(I18n.t(S.tasks_win_size_width_hint));
            customWinH = new EditText(this);
            customWinH.setInputType(InputType.TYPE_CLASS_NUMBER);
            customWinH.setSingleLine(true);
            customWinH.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
            customWinH.setHint(I18n.t(S.tasks_win_size_height_hint));
            TextView timesTv = UiKit.text(this, "\u00d7", 15f, p.textSecondary, UiKit.SANS_MED);
            timesTv.setPadding(dp(8), 0, dp(8), 0);
            dimRow.addView(customWinW, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dimRow.addView(timesTv);
            dimRow.addView(customWinH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            customWinBox.addView(dimRow);
            customWinFit = new CheckBox(this);
            customWinFit.setText(I18n.t(S.tasks_win_size_aspect_fit));
            customWinBox.addView(customWinFit);
            if (wsSel == customWsIdx) {
                DesktopLogic.ViewportSpec curSpec = DesktopLogic.parseWindowSize(curWs);
                if (curSpec.mode == DesktopLogic.ViewportSpec.MODE_FIXED) {
                    customWinW.setText(Integer.toString(curSpec.width));
                    customWinH.setText(Integer.toString(curSpec.height));
                    customWinFit.setChecked(curSpec.aspectFit);
                }
            }
            customWinBox.setVisibility(wsSel == customWsIdx ? View.VISIBLE : View.GONE);
            box.addView(customWinBox);
        }

        box.addView(fieldLabel(I18n.t(S.inst_app_orient_label)));
        Spinner orientSpin = orientationSpinner(cur.orientation);
        box.addView(orientSpin);

        Spinner finalWinSizeSpin = winSizeSpin;
        EditText finalCustomW = customWinW;
        EditText finalCustomH = customWinH;
        CheckBox finalCustomFit = customWinFit;
        Supplier<String> resolveWindowSize = () -> {
            if (finalWinSizeSpin == null) return "";
            int pos = finalWinSizeSpin.getSelectedItemPosition();
            if (pos >= 0 && pos < customWsIdx) return DesktopLogic.WIN_SIZE_PRESETS[pos];
            String raw = finalCustomW.getText().toString().trim() + "x" + finalCustomH.getText().toString().trim()
                + (finalCustomFit.isChecked() ? "@fit" : "");
            String norm = DesktopLogic.normalizeWindowSize(raw);
            return norm.isEmpty() ? null : norm;
        };

        if (scaleSpin != null) {
            TextView previewTv = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
            previewTv.setPadding(dp(2), dp(2), dp(2), dp(4));
            box.addView(previewTv);
            Spinner scRef = scaleSpin;
            LinearLayout cwBoxRef = customWinBox;
            Runnable updatePreview = () -> {
                if (cwBoxRef != null && finalWinSizeSpin != null) {
                    cwBoxRef.setVisibility(finalWinSizeSpin.getSelectedItemPosition() == customWsIdx ? View.VISIBLE : View.GONE);
                }
                int selS = scaleVals[scRef.getSelectedItemPosition()];
                String selO = orientationValue(orientSpin.getSelectedItemPosition());
                String selWs = resolveWindowSize.get();
                if (selWs == null) {
                    previewTv.setText(I18n.t(S.tasks_win_size_err_invalid,
                        DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX));
                    return;
                }
                int[] wh = physicalScreenSize();
                previewTv.setText(DesktopLogic.formatViewportPreview(wh[0], wh[1], selS, inheritedS120, selO, selWs));
            };
            AdapterView.OnItemSelectedListener l = new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updatePreview.run(); }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            };
            scaleSpin.setOnItemSelectedListener(l);
            if (winSizeSpin != null) winSizeSpin.setOnItemSelectedListener(l);
            orientSpin.setOnItemSelectedListener(l);
            if (customWinFit != null) customWinFit.setOnCheckedChangeListener((b, ch) -> updatePreview.run());
            if (customWinW != null && customWinH != null) {
                TextWatcher tw = new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void afterTextChanged(Editable s) { updatePreview.run(); }
                };
                customWinW.addTextChangedListener(tw);
                customWinH.addTextChangedListener(tw);
            }
            updatePreview.run();
        }

        Spinner imeModeSpin = null;
        Spinner autoImeSpin = null;
        Spinner backModeSpin = null;
        if (!app.terminal) {
            box.addView(fieldLabel(I18n.t(S.inst_app_ime_layout)));
            imeModeSpin = imeModeSpinner(cur.imeMode);
            box.addView(imeModeSpin);

            box.addView(fieldLabel(I18n.t(S.inst_app_auto_ime)));
            autoImeSpin = autoImeSpinner(cur.disableAutoIme);
            box.addView(autoImeSpin);

            box.addView(fieldLabel(I18n.t(S.inst_app_back_mode)));
            backModeSpin = backModeSpinner(cur.backMode);
            box.addView(backModeSpin);
        }

        box.addView(fieldLabel(I18n.t(S.inst_app_extra_args)));
        EditText argsEt = new EditText(this);
        argsEt.setSingleLine(true);
        argsEt.setHint(I18n.t(S.inst_app_extra_args_hint));
        argsEt.setText(cur.extraArgs);
        box.addView(argsEt);

        box.addView(fieldLabel(I18n.t(S.inst_app_extra_env)));
        EditText envEt = new EditText(this);
        envEt.setMinLines(2);
        envEt.setMaxLines(5);
        envEt.setHint(I18n.t(S.inst_app_extra_env_hint));
        envEt.setTypeface(Typeface.MONOSPACE);
        envEt.setTextSize(13f);
        envEt.setText(cur.extraEnv);
        box.addView(envEt);

        box.addView(fieldLabel(I18n.t(S.main_set_glycin)));
        Spinner gSpin = triSpinner(cur.compatGlycin, inst.effectiveCompatGlycin(this));
        box.addView(gSpin);

        box.addView(fieldLabel(I18n.t(S.main_set_sandbox)));
        Spinner sSpin = triSpinner(cur.compatSandbox, inst.effectiveCompatSandbox(this));
        box.addView(sSpin);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        Instance.AppOverride base = cur;
        Spinner finalScaleSpin = scaleSpin;
        Spinner finalRecipeSpin = recipeSpin;
        Spinner finalImeModeSpin = imeModeSpin;
        Spinner finalAutoImeSpin = autoImeSpin;
        Spinner finalBackModeSpin = backModeSpin;
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(app.name)
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), null)
            .setNeutralButton(I18n.t(S.inst_app_preview_btn), (d, w) -> {
                String rKey = finalRecipeSpin != null ? recipeValue(finalRecipeSpin.getSelectedItemPosition()) : base.recipe;
                int effRecipe = DesktopLogic.resolveRecipe(app.recipe, rKey);
                String preview = DesktopLogic.buildLaunchScript(
                    app.execClean, app.execBase, app.wmClass, app.key, effRecipe, app.workDir, inst.fakeRoot,
                    triValue(gSpin.getSelectedItemPosition()) != null ? triValue(gSpin.getSelectedItemPosition()) : inst.effectiveCompatGlycin(this),
                    triValue(sSpin.getSelectedItemPosition()) != null ? triValue(sSpin.getSelectedItemPosition()) : inst.effectiveCompatSandbox(this),
                    argsEt.getText().toString().trim(), envEt.getText().toString());
                new AlertDialog.Builder(this)
                    .setTitle(I18n.t(S.inst_app_preview_title))
                    .setMessage(preview)
                    .setPositiveButton(I18n.t(S.common_ok), null)
                    .show();
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .create();
        dlg.setOnShowListener(di -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String resolvedWs = "";
            if (finalWinSizeSpin != null) {
                resolvedWs = resolveWindowSize.get();
                if (resolvedWs == null) {
                    Toast.makeText(this, I18n.t(S.tasks_win_size_err_invalid,
                        DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX), Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            if (finalScaleSpin != null) base.scale120 = scaleVals[finalScaleSpin.getSelectedItemPosition()];
            if (finalWinSizeSpin != null) base.windowSize = resolvedWs;
            if (finalRecipeSpin != null) base.recipe = recipeValue(finalRecipeSpin.getSelectedItemPosition());
            base.orientation = orientationValue(orientSpin.getSelectedItemPosition());
            if (finalImeModeSpin != null) base.imeMode = imeModeValue(finalImeModeSpin.getSelectedItemPosition());
            if (finalAutoImeSpin != null) base.disableAutoIme = finalAutoImeSpin.getSelectedItemPosition() == 1;
            if (finalBackModeSpin != null) base.backMode = backModeValue(finalBackModeSpin.getSelectedItemPosition());
            base.extraArgs = argsEt.getText().toString().trim();
            base.extraEnv = envEt.getText().toString();
            base.compatGlycin = triValue(gSpin.getSelectedItemPosition());
            base.compatSandbox = triValue(sSpin.getSelectedItemPosition());
            if (base.isEmpty()) inst.appOverrides.remove(app.key);
            else inst.appOverrides.put(app.key, base);
            InstanceStore.save(this);
            WaylandServer.refreshAppOverrides(inst);
            renderApps();
            dlg.dismiss();
        }));
        dlg.show();
    }

    private void showAddCustomAppDialog(Instance.CustomApp edit) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        box.addView(fieldLabel(I18n.t(S.inst_custom_display_name)));
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setHint(I18n.t(S.inst_custom_name_hint));
        if (edit != null) nameEt.setText(edit.name);
        box.addView(nameEt);

        box.addView(fieldLabel(I18n.t(S.inst_custom_exec_label)));
        EditText execEt = new EditText(this);
        execEt.setSingleLine(true);
        execEt.setHint(I18n.t(S.inst_custom_exec_hint));
        if (edit != null) execEt.setText(edit.exec);
        box.addView(execEt);

        CheckBox termCb = new CheckBox(this);
        termCb.setText(I18n.t(S.inst_custom_in_term));
        if (edit != null) termCb.setChecked(edit.terminal);
        box.addView(termCb);

        new AlertDialog.Builder(this)
            .setTitle(edit == null ? I18n.t(S.inst_cd_add_app) : I18n.t(S.inst_custom_edit_title))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                String n = nameEt.getText().toString().trim();
                String e = execEt.getText().toString().trim();
                if (n.isEmpty() || e.isEmpty()) {
                    Toast.makeText(this, I18n.t(S.inst_custom_err_empty), Toast.LENGTH_SHORT).show();
                    return;
                }
                Instance.CustomApp ca = edit != null ? edit : new Instance.CustomApp();
                if (edit == null) {
                    ca.key = "custom:" + InstanceStore.sanitizeId(n) + "-" + (System.currentTimeMillis() % 10000);
                    inst.customApps.add(ca);
                }
                ca.name = n;
                ca.exec = e;
                ca.terminal = termCb.isChecked();
                InstanceStore.save(this);
                AppCatalog.invalidate(inst.id);
                scanApps(true);
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private void showInstanceSettings() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        box.addView(fieldLabel(I18n.t(S.create_name_label)));
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setText(inst.name);
        box.addView(nameEt);

        box.addView(fieldLabel(I18n.t(S.inst_set_proxy_label,
            Distro.getProxy(this).isEmpty() ? I18n.t(S.main_net_direct) : Distro.getProxy(this))));
        EditText proxyEt = new EditText(this);
        proxyEt.setSingleLine(true);
        proxyEt.setHint(I18n.t(S.common_follow_global));
        if (inst.proxy != null) proxyEt.setText(inst.proxy);
        box.addView(proxyEt);

        String globalLang = Distro.getLang(this);
        String globalLangLbl = globalLang.isEmpty() ? I18n.t(S.inst_set_lang_default, DesktopLogic.DEFAULT_LANG) : globalLang;
        box.addView(fieldLabel(I18n.t(S.inst_set_lang_label, globalLangLbl)));
        EditText langEt = new EditText(this);
        langEt.setSingleLine(true);
        langEt.setHint(I18n.t(S.inst_set_lang_hint));
        if (inst.lang != null) langEt.setText(inst.lang);
        box.addView(langEt);

        box.addView(fieldLabel(I18n.t(S.inst_set_mirror_label)));
        List<String> mirrorIds = new ArrayList<>();
        List<String> mirrorLabels = new ArrayList<>();
        mirrorIds.add("");
        mirrorLabels.add(I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(Distro.activeMirror(this))));
        mirrorIds.add(MirrorLogic.MIRROR_MANUAL);
        mirrorLabels.add(I18n.t(S.inst_set_mirror_manual));
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(MirrorLogic.displayName(ms));
        }
        for (MirrorLogic.MirrorSpec ms : Distro.getCustomMirrors(this)) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(I18n.t(S.inst_set_mirror_custom_tag, ms.name));
        }
        int mSel = 0;
        if (inst.mirrorId != null) {
            int idx = mirrorIds.indexOf(inst.mirrorId);
            if (idx >= 0) mSel = idx;
        }
        Spinner mirrorSpin = makeSpinner(mirrorLabels.toArray(new String[0]), mSel);
        box.addView(mirrorSpin);

        AlertDialog[] dlgRef = new AlertDialog[1];
        TextView cfgBtn = UiKit.text(this, I18n.t(S.inst_set_edit_nix_btn), 13.5f, p.accentText, UiKit.SANS_MED);
        cfgBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        cfgBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        cfgBtn.setClickable(true);
        cfgBtn.setFocusable(true);
        cfgBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            ConfigEditorActivity.open(this, inst.id, null);
        });
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cblp.topMargin = dp(8);
        box.addView(cfgBtn, cblp);

        int injectedCount = inst.sshKeyIds.size();
        String sshBtnSub = injectedCount == 0 ? I18n.t(S.inst_set_ssh_none)
            : I18n.p(S.inst_set_ssh_injected_one, S.inst_set_ssh_injected_other, injectedCount, injectedCount, inst.effectiveHome());
        TextView sshBtn = UiKit.text(this, I18n.t(S.inst_menu_ssh_keys) + "\n" + sshBtnSub, 13f, p.accentText, UiKit.SANS_MED);
        sshBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        sshBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        sshBtn.setClickable(true);
        sshBtn.setFocusable(true);
        sshBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            showSshKeysDialog(inst);
        });
        LinearLayout.LayoutParams sklp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sklp.topMargin = dp(8);
        box.addView(sshBtn, sklp);

        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            LinearLayout tplRow = new LinearLayout(this);
            tplRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView applyTplBtn = UiKit.text(this, I18n.t(S.inst_menu_apply_tpl), 13f, p.accentText, UiKit.SANS_MED);
            applyTplBtn.setGravity(Gravity.CENTER);
            applyTplBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            applyTplBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
            applyTplBtn.setClickable(true);
            applyTplBtn.setFocusable(true);
            applyTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showApplyTemplateDialog(inst);
            });
            TextView exportTplBtn = UiKit.text(this, I18n.t(S.inst_menu_export_tpl), 13f, p.accentText, UiKit.SANS_MED);
            exportTplBtn.setGravity(Gravity.CENTER);
            exportTplBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            exportTplBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
            exportTplBtn.setClickable(true);
            exportTplBtn.setFocusable(true);
            exportTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showExportTemplateDialog(inst);
            });
            LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            LinearLayout.LayoutParams t2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            t2.setMarginStart(dp(8));
            tplRow.addView(applyTplBtn, t1);
            tplRow.addView(exportTplBtn, t2);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.topMargin = dp(8);
            box.addView(tplRow, trlp);
        }

        box.addView(fieldLabel(I18n.t(S.inst_set_binds_label)));
        EditText bindsEt = new EditText(this);
        bindsEt.setMinLines(2);
        bindsEt.setMaxLines(5);
        bindsEt.setHint(I18n.t(S.common_follow_global));
        if (inst.binds != null) bindsEt.setText(inst.binds);
        box.addView(bindsEt);
        if (!Distro.hasAllFilesAccess(this) && Distro.usesExternalStorageBinds(this, inst)) {
            TextView permBtn = UiKit.text(this, I18n.t(S.inst_set_binds_perm_btn),
                12.5f, p.accentText, UiKit.SANS_MED);
            permBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            permBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
            permBtn.setClickable(true);
            permBtn.setFocusable(true);
            permBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openStoragePermissionSettings();
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = dp(6);
            box.addView(permBtn, plp);
        }

        box.addView(fieldLabel(I18n.t(S.inst_set_vk_label)));
        EditText vkEt = new EditText(this);
        vkEt.setSingleLine(true);
        if (inst.vkIcd != null) vkEt.setText(inst.vkIcd);
        box.addView(vkEt);

        String instTurnip = Distro.turnipSummaryWithMeta(this, Distro.instanceTurnipFile(inst),
            Distro.turnipSlot(false, inst));
        String sharedTurnip = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
            Distro.turnipSlot(false, null));
        String turnipSub = !instTurnip.isEmpty() ? I18n.t(S.inst_set_turnip_inst, instTurnip)
            : (!sharedTurnip.isEmpty() ? I18n.t(S.inst_set_turnip_shared, sharedTurnip) : I18n.t(S.main_set_guest_turnip_empty));
        TextView turnipBtn = UiKit.text(this, I18n.t(S.inst_set_turnip_btn) + "\n" + turnipSub, 13f, p.accentText, UiKit.SANS_MED);
        turnipBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        turnipBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        turnipBtn.setClickable(true);
        turnipBtn.setFocusable(true);
        turnipBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            openInstanceTurnip(inst);
        });
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.topMargin = dp(8);
        box.addView(turnipBtn, tblp);

        box.addView(fieldLabel(I18n.t(S.inst_set_scale_label)));
        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int[] scaleVals = buildScaleValues(inst.scale120);
        Spinner scaleSpin = scaleSpinner(scaleVals, inst.scale120,
            I18n.t(S.inst_scale_follow_sys, DesktopLogic.formatScale(sysS120)));
        box.addView(scaleSpin);
        TextView scalePreview = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
        scalePreview.setPadding(dp(2), dp(2), dp(2), dp(4));
        box.addView(scalePreview);
        Runnable updateInstPreview = () -> {
            int sel = scaleVals[scaleSpin.getSelectedItemPosition()];
            int[] wh = physicalScreenSize();
            scalePreview.setText(DesktopLogic.formatLogicalPreview(wh[0], wh[1], sel > 0 ? sel : sysS120, ""));
        };
        scaleSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updateInstPreview.run(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        updateInstPreview.run();

        box.addView(fieldLabel(I18n.t(S.inst_set_zink_label)));
        Spinner zSpin = triSpinner(inst.zink, Distro.isZinkEnabled(this));
        box.addView(zSpin);

        box.addView(fieldLabel(I18n.t(S.main_set_glycin)));
        Spinner gSpin = triSpinner(inst.compatGlycin, Distro.isCompatGlycin(this));
        box.addView(gSpin);

        box.addView(fieldLabel(I18n.t(S.main_set_sandbox)));
        Spinner sSpin = triSpinner(inst.compatSandbox, Distro.isCompatSandbox(this));
        box.addView(sSpin);

        boolean running = LinuxService.isRunning(inst.id);
        String initUser = inst.effectiveUsername();
        box.addView(fieldLabel(running ? I18n.t(S.inst_set_user_running) : I18n.t(S.inst_set_user_stopped)));
        EditText userEt = new EditText(this);
        userEt.setSingleLine(true);
        userEt.setHint(DesktopLogic.DEFAULT_USERNAME);
        userEt.setText(initUser);
        userEt.setEnabled(!running);
        box.addView(userEt);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        dlgRef[0] = new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.inst_cd_settings))
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                String n = nameEt.getText().toString().trim();
                if (!n.isEmpty()) inst.name = n;
                String pr = proxyEt.getText().toString().trim();
                inst.proxy = pr.isEmpty() ? null : pr;
                String lgRaw = langEt.getText().toString().trim();
                String lg = DesktopLogic.sanitizeLang(lgRaw);
                boolean langInvalid = !lgRaw.isEmpty() && lg.isEmpty();
                if (!langInvalid) inst.lang = lg.isEmpty() ? null : lg;
                String selMirror = mirrorIds.get(mirrorSpin.getSelectedItemPosition());
                inst.mirrorId = selMirror.isEmpty() ? null : selMirror;
                String bd = bindsEt.getText().toString();
                inst.binds = bd.trim().isEmpty() ? null : bd;
                String vk = vkEt.getText().toString().trim();
                inst.vkIcd = vk.isEmpty() ? null : vk;
                inst.scale120 = scaleVals[scaleSpin.getSelectedItemPosition()];
                inst.zink = triValue(zSpin.getSelectedItemPosition());
                inst.compatGlycin = triValue(gSpin.getSelectedItemPosition());
                inst.compatSandbox = triValue(sSpin.getSelectedItemPosition());
                String userRaw = userEt.getText().toString().trim();
                String user = DesktopLogic.sanitizeUsername(userRaw);
                String oldUser = inst.effectiveUsername();
                String oldHomePath = inst.effectiveHome();
                String userErr = null;
                boolean userChanged = false;
                if (LinuxService.isRunning(inst.id)) {
                    if (!userRaw.equals(initUser)) userErr = I18n.t(S.inst_set_user_err_running);
                } else if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                    userErr = I18n.t(S.inst_set_user_err_invalid);
                } else if (!user.isEmpty() && !user.equals(oldUser)
                        && !Distro.syncGuestUser(inst.rootfsDir(), user, inst.shell, false)) {
                    userErr = I18n.t(S.inst_set_user_err_conflict);
                } else if (!user.equals(oldUser) || ("root".equals(userRaw) && !inst.fakeRoot)) {
                    if (!oldUser.isEmpty() && !user.isEmpty()) {
                        File oldHome = new File(inst.rootfsDir(), "home/" + oldUser);
                        File newHome = new File(inst.rootfsDir(), "home/" + user);
                        if (oldHome.isDirectory() && !newHome.exists()) oldHome.renameTo(newHome);
                    }
                    inst.username = user;
                    inst.fakeRoot = user.isEmpty();
                    userChanged = true;
                }
                InstanceStore.save(this);
                Distro.syncRuntimeConfig(this, inst);
                if (userChanged) {
                    if (!oldHomePath.equals(inst.effectiveHome())) {
                        try { SshKeyStore.cleanupManagedKeysInHome(inst.rootfsDir(), oldHomePath); } catch (IOException ignored) {}
                    }
                    if (!inst.sshKeyIds.isEmpty()) {
                        try { SshKeyStore.syncInstanceSshKeys(this, inst); } catch (IOException ignored) {}
                    }
                    AppCatalog.invalidate(inst.id);
                    scanApps(true);
                }
                WaylandServer.refreshAppOverrides(inst);
                refreshHero();

                if (userErr != null) {
                    Toast.makeText(this, I18n.t(S.inst_set_saved_with_warn, userErr), Toast.LENGTH_LONG).show();
                } else if (langInvalid) {
                    Toast.makeText(this, I18n.t(S.inst_set_saved_lang_invalid), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private void installRuntimeBase(Instance inst) {
        runProgress(I18n.t(S.inst_runtime_updating), l -> Distro.installRuntimeBase(getApplicationContext(), inst, l), () -> {
            AppCatalog.invalidate(inst.id);
            iconMap.clear();
            refreshHero();
            scanApps(true);
            Toast.makeText(this, I18n.t(S.inst_runtime_updated), Toast.LENGTH_SHORT).show();
        });
    }

    private void syncOpenGlDriver(Instance inst) {
        runProgress(I18n.t(S.inst_turnip_syncing), l -> Distro.syncOpenGlDriver(getApplicationContext(), inst, l), () -> {
            refreshHero();
            boolean isRunning = LinuxService.isRunning(inst.id);
            Toast.makeText(this,
                I18n.t(isRunning ? S.inst_turnip_synced_running : S.inst_turnip_synced),
                isRunning ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
        });
    }

    private void showSshKeysDialog(Instance inst) {
        List<SshKeyStore.SshKeyMeta> allKeys = SshKeyStore.list(this);
        List<String> draft = new ArrayList<>();
        for (String kid : inst.sshKeyIds) {
            for (SshKeyStore.SshKeyMeta k : allKeys) {
                if (k.id.equals(kid) && !draft.contains(kid)) {
                    draft.add(kid);
                    break;
                }
            }
        }

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView intro = UiKit.text(this,
            I18n.t(S.inst_ssh_dlg_intro, inst.effectiveHome()),
            12.5f, p.textSecondary, UiKit.SANS);
        intro.setPadding(dp(2), 0, dp(2), dp(10));
        body.addView(intro);

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        boolean hasSsh = Distro.hasOpensshClient(inst);
        if (!hasSsh) {
            LinearLayout sshWarn = new LinearLayout(this);
            sshWarn.setOrientation(LinearLayout.VERTICAL);
            sshWarn.setBackground(UiKit.roundRect(this, p.bg, 14f));
            sshWarn.setPadding(dp(12), dp(10), dp(12), dp(10));
            sshWarn.addView(UiKit.text(this, I18n.t(S.inst_ssh_missing_warn),
                12.5f, p.textPrimary, UiKit.SANS_MED));
            LinearLayout installBtn = UiKit.tonalButton(this, I18n.t(S.inst_ssh_install_btn),
                R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
            installBtn.setMinimumHeight(dp(34));
            installBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
            installBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                installOpensshClient(inst, () -> showSshKeysDialog(inst));
            });
            sshWarn.addView(installBtn, UiKit.lpWrap(this, 0, 8, 0, 0));
            body.addView(sshWarn, UiKit.lpMatchWrap(this, 0, 10));
        }

        LinearLayout listHost = new LinearLayout(this);
        listHost.setOrientation(LinearLayout.VERTICAL);
        body.addView(listHost, UiKit.lpMatchWrap(this, 0, 0));

        TextView warnTv = UiKit.text(this, "", 12f, p.danger, UiKit.SANS);
        warnTv.setPadding(dp(2), dp(8), dp(2), 0);
        warnTv.setVisibility(View.GONE);
        body.addView(warnTv);

        TextView riskTv = UiKit.text(this,
            I18n.t(S.inst_ssh_unenc_tip),
            11.5f, p.textTertiary, UiKit.SANS);
        riskTv.setPadding(dp(2), dp(6), dp(2), 0);
        riskTv.setVisibility(View.GONE);
        body.addView(riskTv);

        Runnable[] renderRows = new Runnable[1];
        renderRows[0] = () -> {
            listHost.removeAllViews();
            if (allKeys.isEmpty()) {
                LinearLayout emptyBox = new LinearLayout(this);
                emptyBox.setOrientation(LinearLayout.VERTICAL);
                emptyBox.setBackground(UiKit.roundRect(this, p.bg, 14f));
                emptyBox.setPadding(dp(14), dp(14), dp(14), dp(14));
                emptyBox.addView(UiKit.text(this, I18n.t(S.inst_ssh_empty_msg),
                    13f, p.textSecondary, UiKit.SANS));
                LinearLayout goManage = UiKit.tonalButton(this, I18n.t(S.inst_ssh_go_manage), R.drawable.ic_key,
                    p.accentSoft, p.accentText, p.accentPressed);
                goManage.setOnClickListener(v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    startActivity(new Intent(this, SshKeysActivity.class));
                });
                emptyBox.addView(goManage, UiKit.lpWrap(this, 0, 10, 0, 0));
                listHost.addView(emptyBox, UiKit.lpMatchWrap(this, 0, 0));
                warnTv.setVisibility(View.GONE);
                riskTv.setVisibility(View.GONE);
                return;
            }

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
            UiKit.clipRounded(card, dp(14));
            List<SshKeyLogic.ManagedEntry> selectedManaged = new ArrayList<>();
            boolean hasUnenc = false;
            for (int i = 0; i < allKeys.size(); i++) {
                SshKeyStore.SshKeyMeta k = allKeys.get(i);
                boolean sel = draft.contains(k.id);
                if (sel) {
                    selectedManaged.add(new SshKeyLogic.ManagedEntry(k.id, k.hostPattern));
                    if (!k.encrypted) hasUnenc = true;
                }
                if (i > 0) card.addView(UiKit.hairline(this, p, 14));
                String sub = SshKeyLogic.algorithmBadge(k.algorithm)
                    + " · " + (k.encrypted ? I18n.t(S.create_ssh_encrypted) : I18n.t(S.create_ssh_unencrypted))
                    + " · Host " + k.hostPattern;
                card.addView(UiKit.optionRow(this, p, k.name, sub, sel, () -> {
                    if (draft.contains(k.id)) draft.remove(k.id);
                    else draft.add(k.id);
                    renderRows[0].run();
                }));
            }
            listHost.addView(card, UiKit.lpMatchWrap(this, 0, 0));

            int wc = SshKeyLogic.countWildcardKeys(selectedManaged);
            if (wc > SshKeyLogic.WILDCARD_KEY_WARN_THRESHOLD) {
                warnTv.setText(I18n.t(S.create_ssh_wildcard_warn, wc));
                warnTv.setVisibility(View.VISIBLE);
            } else {
                warnTv.setVisibility(View.GONE);
            }
            riskTv.setVisibility(hasUnenc ? View.VISIBLE : View.GONE);
        };
        renderRows[0].run();

        if (!allKeys.isEmpty()) {
            LinearLayout manageLink = UiKit.tonalButton(this, I18n.t(S.inst_ssh_manage_global), R.drawable.ic_key,
                p.surfaceMuted, p.textSecondary, p.surfacePressed);
            manageLink.setMinimumHeight(dp(34));
            manageLink.setPadding(dp(12), dp(6), dp(14), dp(6));
            manageLink.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(new Intent(this, SshKeysActivity.class));
            });
            body.addView(manageLink, UiKit.lpWrap(this, 0, 10, 0, 0));
        }

        ScrollView sv = UiKit.cappedScrollView(this, 0.65f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_menu_ssh_keys), sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        if (!allKeys.isEmpty() || !inst.sshKeyIds.isEmpty()) {
            sd.addAction(I18n.t(S.inst_ssh_save_sync), p.accentSoft, p.accentText, p.accentPressed, () -> {
                List<String> prevIds = new ArrayList<>(inst.sshKeyIds);
                inst.sshKeyIds.clear();
                inst.sshKeyIds.addAll(draft);
                try {
                    SshKeyStore.syncInstanceSshKeys(this, inst);
                    InstanceStore.save(this);
                    sd.dismiss();
                    Toast.makeText(this,
                        draft.isEmpty()
                            ? I18n.t(S.inst_ssh_cleaned, inst.effectiveHome())
                            : I18n.p(S.inst_ssh_synced_one, S.inst_ssh_synced_other, draft.size(), draft.size(), inst.effectiveHome()),
                        Toast.LENGTH_SHORT).show();
                    if (!draft.isEmpty() && !Distro.hasOpensshClient(inst)) {
                        UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_ssh_no_client_title),
                            I18n.t(S.inst_ssh_no_client_msg),
                            I18n.t(S.inst_ssh_install_now), false, () -> installOpensshClient(inst, null));
                    }
                } catch (IOException e) {
                    inst.sshKeyIds.clear();
                    inst.sshKeyIds.addAll(prevIds);
                    Toast.makeText(this, I18n.t(S.inst_ssh_sync_failed, e.getMessage()), Toast.LENGTH_LONG).show();
                }
            });
        }
        sd.show();
    }

    private void installOpensshClient(Instance inst, Runnable onDone) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.inst_ssh_installing_title),
            I18n.t(S.inst_ssh_installing_msg), null);
        Thread t = new Thread(() -> {
            try {
                Distro.ensureOpensshClient(getApplicationContext(), inst, line -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && pd.isShowing() && line != null && !line.trim().isEmpty()) {
                        pd.update(line.trim(), 0);
                    }
                }));
                runOnUiThread(() -> {
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, I18n.t(S.inst_ssh_installed_toast), Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(this, p, I18n.t(S.inst_ssh_install_failed), e, null);
                    }
                });
            }
        }, "InstallOpenssh");
        t.setDaemon(true);
        t.start();
    }

    private void confirmReset(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.inst_reset_title, inst.name))
            .setMessage(I18n.t(S.inst_reset_msg))
            .setPositiveButton(I18n.t(S.common_reset), (d, w) -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_resetting), l -> {
                    waitStopped(inst.id);
                    Distro.reinstallInstance(getApplicationContext(), inst, l);
                }, () -> {
                    AppCatalog.invalidate(inst.id);
                    iconMap.clear();
                    refreshHero();
                    scanApps(true);
                });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private void confirmDelete(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.inst_delete_title, inst.name))
            .setMessage(I18n.t(S.inst_delete_msg))
            .setPositiveButton(I18n.t(S.common_delete), (d, w) -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_deleting), l -> {
                    l.onStage(I18n.t(S.inst_deleting_stage), 30);
                    waitStopped(inst.id);
                    Distro.removeInstanceNixRoots(getApplicationContext(), inst.id);
                    Distro.deleteRecursive(inst.rootfsDir());
                    InstanceStore.remove(getApplicationContext(), inst.id);
                    AppCatalog.invalidate(inst.id);
                    l.onStage(I18n.t(S.inst_deleted_stage), 100);
                }, () -> {
                    ReliabilityMonitor.markPendingPostDeleteGc(inst.name);
                    finish();
                });
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static void waitStopped(String instId) {
        for (int i = 0; i < 30 && LinuxService.isRunning(instId); i++) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
    }

    private interface TaskBody { void run(Distro.InstallListener l) throws Exception; }

    private void runProgress(String title, TaskBody body, Runnable onDone) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView msg = UiKit.text(this, I18n.t(S.common_preparing), 13.5f, p.textSecondary, UiKit.SANS);
        box.addView(msg);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(12);
        box.addView(pb, plp);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle(title).setView(box).setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            try {
                body.run((t, pct) -> runOnUiThread(() -> {
                    msg.setText(t);
                    pb.setIndeterminate(pct <= 0);
                    if (pct > 0) pb.setProgress(Math.min(100, pct));
                }));
                runOnUiThread(() -> { if (dlg.isShowing()) dlg.dismiss(); onDone.run(); });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(this, p, I18n.t(S.inst_op_failed_short), t, null);
                    }
                });
            }
        }, "InstOp").start();
    }

    private void showApplyTemplateDialog(Instance inst) {
        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            TemplateLogic.TemplateSpec spec = all.get(i);
            String title = spec.name + (spec.builtin ? ""
                : (spec.isRemote() ? I18n.t(S.create_tpl_remote_tag) : I18n.t(S.create_tpl_local_tag)));
            String sub = TemplatesActivity.formatPackageSummary(spec)
                + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
            card.addView(UiKit.settingsRow(this, p, title, sub, UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                TemplateApplyHelper.applyWithResult(this, p, inst, spec, false, applied -> {
                    if (!applied) return;
                    AppCatalog.invalidate(inst.id);
                    iconMap.clear();
                    refreshHero();
                    scanApps(true);
                });
            }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.56f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_menu_apply_tpl), sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.inst_manage_templates), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
            sd.dismiss();
            startActivity(new Intent(this, TemplatesActivity.class));
        });
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void showExportTemplateDialog(Instance inst) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.inst_export_scanning_title),
            I18n.t(S.inst_export_scanning_msg), null);
        Thread t = new Thread(() -> {
            TemplateLogic.ExportReport report = TemplateStore.exportInstanceToSpec(
                getApplicationContext(), inst, I18n.t(S.tplstore_export_inst_name, inst.name), "", "");
            runOnUiThread(() -> {
                pd.dismiss();
                if (isFinishing() || isDestroyed()) return;
                showExportTemplateConfirmDialog(inst, report);
            });
        }, "ExportInstanceTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showExportTemplateConfirmDialog(Instance inst, TemplateLogic.ExportReport report) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder summary = new StringBuilder();
        summary.append(I18n.p(S.inst_export_pkg_one, S.inst_export_pkg_other, report.exportedPkgCount));
        if (!report.template.sources.isEmpty()) {
            summary.append(" · ").append(I18n.p(S.inst_export_src_one, S.inst_export_src_other, report.template.sources.size()));
        }
        if (!report.template.extraCaches.isEmpty()) {
            summary.append(" · ").append(I18n.p(S.inst_export_cache_one, S.inst_export_cache_other, report.template.extraCaches.size()));
        }
        String cfg = TemplateApplyHelper.describePortableSettings(report.template);
        if (!cfg.isEmpty()) summary.append("\n").append(I18n.t(S.inst_export_portable_cfg, cfg));
        summary.append("\n").append(I18n.t(S.inst_export_sanitized_note));
        TextView sumTv = UiKit.text(this, summary.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        sumTv.setLineSpacing(dp(2), 1f);
        body.addView(sumTv);

        if (!report.skippedItems.isEmpty()) {
            StringBuilder sk = new StringBuilder(I18n.t(S.inst_export_skipped_hdr, report.skippedItems.size()));
            for (String s : report.skippedItems) sk.append("\n• ").append(s);
            TextView skTv = UiKit.text(this, sk.toString(), 12f, p.danger, UiKit.SANS);
            skTv.setBackground(UiKit.roundRect(this, p.dangerSoft, 10f));
            skTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(skTv, UiKit.lpMatchWrap(this, 8, 0));
        }

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.inst_export_name_label), I18n.t(S.inst_export_name_hint),
            report.template.name, false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 10, 8));

        UiKit.InputField descField = UiKit.inputField(this, p, I18n.t(S.inst_export_desc_label), I18n.t(S.inst_export_desc_hint),
            report.template.description, false);
        body.addView(descField.root, UiKit.lpMatchWrap(this, 0, 12));

        LinearLayout destCard = UiKit.groupedCard(this, p);
        destCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        Runnable prepareSpec = () -> {
            String nm = nameField.getTrimmed();
            if (!nm.isEmpty()) report.template.name = nm;
            report.template.description = descField.getTrimmed();
            report.template.updatedAtMs = System.currentTimeMillis();
        };

        destCard.addView(UiKit.settingsRow(this, p, I18n.t(S.inst_export_dest_local),
            I18n.t(S.inst_export_dest_local_sub),
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError(I18n.t(S.inst_export_name_err)); return; }
                prepareSpec.run();
                try {
                    report.template.id = TemplateStore.uniqueId(this, report.template.name);
                    TemplateStore.save(this, report.template);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    Toast.makeText(this, I18n.t(S.inst_export_saved_local, report.template.name), Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Toast.makeText(this, I18n.t(S.inst_export_save_failed, t.getMessage()), Toast.LENGTH_LONG).show();
                }
            }));
        destCard.addView(UiKit.hairline(this, p, 16));
        destCard.addView(UiKit.settingsRow(this, p, I18n.t(S.inst_export_dest_saf),
            I18n.t(S.inst_export_dest_saf_sub),
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError(I18n.t(S.inst_export_name_err)); return; }
                prepareSpec.run();
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                exportTemplateToSaf(report.template);
            }));
        destCard.addView(UiKit.hairline(this, p, 16));
        destCard.addView(UiKit.settingsRow(this, p, I18n.t(S.inst_export_dest_guest),
            I18n.t(S.inst_export_dest_guest_sub, inst.effectiveHome()),
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError(I18n.t(S.inst_export_name_err)); return; }
                prepareSpec.run();
                try {
                    String path = TemplateStore.writeSnapshotToInstance(inst, report.template);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_export_written_title),
                        I18n.t(S.inst_export_written_msg, path),
                        I18n.t(S.common_ok), false, null);
                } catch (Throwable t) {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_export_write_failed), t.getMessage(), I18n.t(S.common_ok), false, null);
                }
            }));
        body.addView(destCard, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_export_dlg_title), sv);
        dlgRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void exportTemplateToSaf(TemplateLogic.TemplateSpec spec) {
        pendingExportTemplate = spec;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        String safe = TemplateLogic.safeTemplateId(spec.name);
        if (safe.isEmpty()) safe = "oronix-template";
        i.putExtra(Intent.EXTRA_TITLE, safe + ".oronix-template.json");
        try {
            startActivityForResult(i, REQ_EXPORT_TEMPLATE);
        } catch (Throwable t) {
            pendingExportTemplate = null;
            Toast.makeText(this, I18n.t(S.inst_err_open_picker), Toast.LENGTH_SHORT).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void openInstanceTurnip(Instance inst) {
        startActivityForResult(TurnipActivity.intent(this, false, inst.id), REQ_IMPORT_TURNIP);
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_EXPORT_TEMPLATE) {
            TemplateLogic.TemplateSpec spec = pendingExportTemplate;
            pendingExportTemplate = null;
            if (res == RESULT_OK && data != null && data.getData() != null && spec != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os == null) throw new IOException(I18n.t(S.inst_err_write_target));
                    os.write(TemplateLogic.serializeTemplateJson(spec, false).getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, I18n.t(S.inst_export_done_toast, spec.name), Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_export_failed_title), t.getMessage(), I18n.t(S.common_ok), false, null);
                }
            }
            return;
        }
        if (req != REQ_IMPORT_TURNIP || res != RESULT_OK) return;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.inst_turnip_changed_title))
            .setMessage(I18n.t(S.inst_turnip_changed_msg))
            .setPositiveButton(I18n.t(S.inst_turnip_sync_now), (d, w) -> syncOpenGlDriver(inst))
            .setNegativeButton(I18n.t(S.inst_turnip_later), (d, w) -> refreshHero())
            .show();
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !Distro.hasAllFilesAccess(this);
        Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                if (Distro.hasAllFilesAccess(this)) {
                    Toast.makeText(this, I18n.t(S.main_storage_granted_legacy), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, I18n.t(S.main_storage_denied_legacy), Toast.LENGTH_LONG).show();
                }
            }
            refreshHero();
        }
    }

    private void openAppDetailsSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        } catch (Throwable ignored) {}
    }

    private TextView fieldLabel(String text) {
        TextView tv = UiKit.text(this, text, 12.5f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, dp(12), 0, dp(2));
        return tv;
    }

    private static int[] buildScaleValues(int cur) {
        int[] base = DesktopLogic.SCALE_PRESETS_120;
        boolean extra = cur > 0;
        if (extra) {
            for (int v : base) { if (v == cur) { extra = false; break; } }
        }
        int[] out = new int[1 + base.length + (extra ? 1 : 0)];
        out[0] = 0;
        System.arraycopy(base, 0, out, 1, base.length);
        if (extra) out[out.length - 1] = cur;
        return out;
    }

    private Spinner scaleSpinner(int[] values, int cur, String inheritLabel) {
        String[] opts = new String[values.length];
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            opts[i] = values[i] == 0 ? inheritLabel : DesktopLogic.formatScale(values[i]);
            if (values[i] == cur) sel = i;
        }
        return makeSpinner(opts, sel);
    }

    private Spinner orientationSpinner(String cur) {
        String[] opts = { I18n.t(S.common_follow_system), I18n.t(S.inst_orient_opt_land), I18n.t(S.inst_orient_opt_port) };
        int sel = DesktopLogic.ORIENT_LANDSCAPE.equals(cur) ? 1
            : (DesktopLogic.ORIENT_PORTRAIT.equals(cur) ? 2 : 0);
        return makeSpinner(opts, sel);
    }

    private static String orientationValue(int pos) {
        if (pos == 1) return DesktopLogic.ORIENT_LANDSCAPE;
        if (pos == 2) return DesktopLogic.ORIENT_PORTRAIT;
        return "";
    }

    private Spinner imeModeSpinner(String cur) {
        String[] opts = {
            I18n.t(S.inst_ime_opt_follow, Distro.imeModeLabel(Distro.getImeMode(this))),
            I18n.t(S.inst_ime_opt_resize),
            I18n.t(S.inst_ime_opt_overlay)
        };
        int sel = DesktopLogic.IME_MODE_RESIZE.equals(cur) ? 1
            : (DesktopLogic.IME_MODE_OVERLAY.equals(cur) ? 2 : 0);
        return makeSpinner(opts, sel);
    }

    private static String imeModeValue(int pos) {
        if (pos == 1) return DesktopLogic.IME_MODE_RESIZE;
        if (pos == 2) return DesktopLogic.IME_MODE_OVERLAY;
        return "";
    }

    private Spinner autoImeSpinner(boolean disableAutoIme) {
        String[] opts = { I18n.t(S.inst_auto_ime_on), I18n.t(S.inst_auto_ime_off) };
        return makeSpinner(opts, disableAutoIme ? 1 : 0);
    }

    private static final String[] BACK_MODE_KEYS = {
        "", DesktopLogic.BACK_MODE_ESC, DesktopLogic.BACK_MODE_NAV_BACK,
        DesktopLogic.BACK_MODE_BACKGROUND, DesktopLogic.BACK_MODE_DOUBLE_CLOSE, DesktopLogic.BACK_MODE_IGNORE
    };

    private Spinner backModeSpinner(String cur) {
        String[] opts = {
            I18n.t(S.inst_ime_opt_follow, Distro.backModeLabel(Distro.getBackMode(this))),
            I18n.t(S.inst_back_opt_esc),
            I18n.t(S.distro_back_nav_back),
            I18n.t(S.inst_back_opt_bg),
            I18n.t(S.distro_back_double_close),
            I18n.t(S.inst_back_opt_ignore)
        };
        int sel = 0;
        for (int i = 1; i < BACK_MODE_KEYS.length; i++) {
            if (BACK_MODE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(opts, sel);
    }

    private static String backModeValue(int pos) {
        return (pos >= 0 && pos < BACK_MODE_KEYS.length) ? BACK_MODE_KEYS[pos] : "";
    }

    private static final String[] RECIPE_KEYS = {
        "", DesktopLogic.RECIPE_KEY_NONE, DesktopLogic.RECIPE_KEY_ELECTRON,
        DesktopLogic.RECIPE_KEY_FIREFOX, DesktopLogic.RECIPE_KEY_ZED, DesktopLogic.RECIPE_KEY_X11
    };

    private static String recipeShortName(int recipe) {
        if (recipe == DesktopLogic.RECIPE_ELECTRON) return "Electron";
        if (recipe == DesktopLogic.RECIPE_FIREFOX) return "Firefox";
        if (recipe == DesktopLogic.RECIPE_ZED) return "Zed";
        if (recipe == DesktopLogic.RECIPE_X11) return "X11";
        return I18n.t(S.common_none);
    }

    private static String recipeDescription(AppCatalog.LinuxApp app, String overrideKey) {
        boolean manual = overrideKey != null && !overrideKey.isEmpty();
        int r = DesktopLogic.resolveRecipe(app.recipe, overrideKey);
        if (r == DesktopLogic.RECIPE_NONE) {
            return manual ? I18n.t(S.inst_recipe_disabled_cmd, app.execClean) : I18n.t(S.inst_recipe_raw_cmd, app.execClean);
        }
        String src = manual ? I18n.t(S.inst_recipe_src_manual)
            : (app.recipeAutoDetected ? I18n.t(S.inst_recipe_src_auto) : I18n.t(S.inst_recipe_src_builtin));
        if (r == DesktopLogic.RECIPE_FIREFOX) {
            return I18n.t(S.inst_recipe_desc_firefox, src);
        }
        if (r == DesktopLogic.RECIPE_ELECTRON) {
            return DesktopLogic.isPaseoApp(app.execBase, app.wmClass, app.key)
                ? I18n.t(S.inst_recipe_desc_paseo, src)
                : I18n.t(S.inst_recipe_desc_electron, src);
        }
        if (r == DesktopLogic.RECIPE_ZED) {
            return I18n.t(S.inst_recipe_desc_zed, src);
        }
        return I18n.t(S.inst_recipe_desc_x11, src);
    }

    private Spinner recipeSpinner(String cur, AppCatalog.LinuxApp app) {
        String rName = recipeShortName(app.recipe);
        String auto = (app.recipe != DesktopLogic.RECIPE_NONE && app.recipeAutoDetected)
            ? I18n.t(S.inst_recipe_auto_detected_opt, rName)
            : I18n.t(S.inst_recipe_auto_opt, rName);
        String[] opts = { auto, I18n.t(S.inst_recipe_disable_opt), "Electron / Chromium", "Firefox", "Zed", I18n.t(S.inst_recipe_x11_opt) };
        int sel = 0;
        for (int i = 1; i < RECIPE_KEYS.length; i++) {
            if (RECIPE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(opts, sel);
    }

    private static String recipeValue(int pos) {
        return (pos >= 0 && pos < RECIPE_KEYS.length) ? RECIPE_KEYS[pos] : "";
    }

    private int[] physicalScreenSize() {
        if (Build.VERSION.SDK_INT >= 30 && getWindowManager() != null) {
            Rect b = getWindowManager().getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{ b.width(), b.height() };
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    private Spinner makeSpinner(String[] opts, int sel) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, opts);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(a);
        sp.setSelection(sel);
        return sp;
    }

    private Spinner triSpinner(Boolean cur, boolean inherited) {
        String[] opts = {
            inherited ? I18n.t(S.inst_tri_follow_on) : I18n.t(S.inst_tri_follow_off),
            I18n.t(S.inst_tri_on), I18n.t(S.inst_tri_off)
        };
        return makeSpinner(opts, cur == null ? 0 : (cur ? 1 : 2));
    }

    private static Boolean triValue(int pos) {
        if (pos == 1) return Boolean.TRUE;
        if (pos == 2) return Boolean.FALSE;
        return null;
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
