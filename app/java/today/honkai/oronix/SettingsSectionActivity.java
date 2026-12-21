package today.honkai.oronix;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.List;

/** Unified secondary page for lightweight global settings, bind mounts, and storage management. */
public final class SettingsSectionActivity extends Activity {
    static final String EXTRA_SECTION = "section";
    static final String EXTRA_INSTANCE_ID = "instance_id";

    static final String SECTION_STATUS_BAR = "status_bar";
    static final String SECTION_CUTOUT = "cutout";
    static final String SECTION_IME_MODE = "ime_mode";
    static final String SECTION_BACK_MODE = "back_mode";
    static final String SECTION_NETWORK = "network";
    static final String SECTION_LANG = "lang";
    static final String SECTION_BINDS = "binds";
    static final String SECTION_VK_ICD = "vk_icd";
    static final String SECTION_STORAGE = "storage";
    static final String SECTION_ABOUT = "about";
    static final String SECTION_SPONSOR = "sponsor";

    private static final String URL_TELEGRAM = "https://t.me/oro_nix";
    private static final String URL_GITHUB = "https://github.com/qrzbing/oronix";
    private static final String URL_AFDIAN = "https://afdian.com/a/qrzbing";
    private static final String URL_ALIPAY_QR = "https://qr.alipay.com/fkx18110zkzbgh6rypcmw45";

    private static final int REQ_STORAGE = 310;
    private static final int MAX_BINDS = 16;

    static volatile long lastSharedNixSizeBytes = -1L;

    static Intent intent(Context ctx, String section) {
        Intent i = new Intent(ctx, SettingsSectionActivity.class);
        i.putExtra(EXTRA_SECTION, section);
        return i;
    }

    static Intent intentForInstance(Context ctx, String section, String instanceId) {
        Intent i = intent(ctx, section);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        return i;
    }

    private UiKit.Palette p;
    private UiKit.SubPage page;
    private String section = SECTION_STATUS_BAR;
    private String instanceId;

    /* Per-section UI state kept across re-renders so user drafts are never lost */
    private TextView cutoutDetectTv;
    private String cutoutDraft = "";
    private boolean proxyCustomMode;
    private String proxyDraft = "";
    private String mirrorDraft = "";
    private boolean langCustomMode;
    private String langDraft = "";
    private boolean vkCustomMode;
    private String vkDraft = "";
    private boolean bindsRawMode;
    private String bindsRawDraft = "";
    private String bindHostDraft = "";
    private String bindGuestDraft = "";
    private boolean pendingStorageCheck;
    private boolean lastStorageGranted;
    private boolean calculatingNix;
    private UiKit.ProgressDialog activeProgress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);

        Intent in = getIntent();
        String s = in != null ? in.getStringExtra(EXTRA_SECTION) : null;
        section = (s != null && !s.isEmpty()) ? s : SECTION_STATUS_BAR;
        instanceId = in != null ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        if (instanceId != null && !instanceId.isEmpty() && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        initDrafts();
        lastStorageGranted = Distro.hasAllFilesAccess(this);

        page = UiKit.subPageScaffold(this, p, "", "", false);
        render();
        if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    private void initDrafts() {
        int cut = Distro.getCutoutMaxDp(this);
        if (cut > 0 && cut != 36 && cut != 48 && cut != 64) {
            cutoutDraft = Integer.toString(cut);
        }
        String proxy = Distro.getProxy(this);
        proxyCustomMode = !proxy.isEmpty();
        proxyDraft = proxy;
        mirrorDraft = Distro.getGithubMirror(this);

        String lang = Distro.getLang(this);
        langCustomMode = !lang.isEmpty() && !"zh_CN.UTF-8".equals(lang) && !"en_US.UTF-8".equals(lang);
        langDraft = lang;

        String vk = Distro.getVkIcd(this);
        vkCustomMode = !vk.isEmpty();
        vkDraft = vk;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (Distro.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? "已开启全部文件访问权限；若运行中实例仍看不到 /mnt/sdcard 文件，请重启 Oronix"
                    : "已开启全部文件访问权限";
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        boolean grantedNow = Distro.hasAllFilesAccess(this);
        if (SECTION_BINDS.equals(section) && grantedNow != lastStorageGranted) {
            lastStorageGranted = grantedNow;
            render();
        } else if (SECTION_STORAGE.equals(section)) {
            render();
        } else if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeProgress != null && activeProgress.isShowing()) activeProgress.dismiss();
        activeProgress = null;
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        page.refreshHorizontalPadding();
        if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                Toast.makeText(this,
                    Distro.hasAllFilesAccess(this) ? "已开启存储访问权限" : "未授予存储权限，可在系统应用设置中手动开启",
                    Toast.LENGTH_LONG).show();
            }
            lastStorageGranted = Distro.hasAllFilesAccess(this);
            if (SECTION_BINDS.equals(section)) render();
        }
    }

    private void render() {
        page.col.removeAllViews();
        cutoutDetectTv = null;
        switch (section) {
            case SECTION_STATUS_BAR: renderStatusBar(); break;
            case SECTION_CUTOUT: renderCutout(); break;
            case SECTION_IME_MODE: renderImeMode(); break;
            case SECTION_BACK_MODE: renderBackMode(); break;
            case SECTION_NETWORK: renderNetwork(); break;
            case SECTION_LANG: renderLang(); break;
            case SECTION_BINDS: renderBinds(); break;
            case SECTION_VK_ICD: renderVkIcd(); break;
            case SECTION_STORAGE: renderStorage(); break;
            case SECTION_ABOUT: renderAbout(); break;
            case SECTION_SPONSOR: renderSponsor(); break;
            default: renderStatusBar(); break;
        }
    }

    /* ======================== 1. STATUS BAR ======================== */

    private void renderStatusBar() {
        page.setTitle("窗口状态栏");
        page.setSubtitle("控制 Linux 图形窗口中顶部系统状态栏的显示方式");

        String cur = Distro.getStatusBarMode(this);
        String[][] opts = {
            { DesktopLogic.STATUS_BAR_LANDSCAPE, "仅横屏隐藏（默认）", "横屏全屏体验更好，竖屏与分屏模式保持显示" },
            { DesktopLogic.STATUS_BAR_HIDE, "始终隐藏", "横竖屏均隐藏顶部状态栏（下拉可临时显示，分屏时仍保持显示）" },
            { DesktopLogic.STATUS_BAR_SHOW, "始终显示", "始终保留系统状态栏，画面从状态栏下方开始" }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setStatusBarMode(this, key);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
    }

    /* ======================== 2. DISPLAY CUTOUT ======================== */

    private void renderCutout() {
        page.setTitle("屏幕挖孔避让");
        page.setSubtitle("控制 Linux 图形窗口是否延伸到摄像头挖孔或刘海区域");

        int cur = Distro.getCutoutMaxDp(this);

        /* Top detection status card */
        LinearLayout infoCard = surfaceCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(this, "当前方向挖孔检测", 14.5f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, Distro.cutoutMaxDpLabel(cur), p.accentSoft, p.accentText, 0, 24, 11.5f, 999f));
        infoCard.addView(head);

        cutoutDetectTv = UiKit.text(this, formatCutoutDetectText(), 13f, p.textSecondary, UiKit.SANS);
        cutoutDetectTv.setPadding(0, dp(6), 0, 0);
        infoCard.addView(cutoutDetectTv);
        page.col.addView(infoCard, UiKit.lpMatchWrap(this, 6, 0));

        /* Preset options */
        page.col.addView(UiKit.sectionHeader(this, p, "预设规则"));
        int[] vals = { 0, 36, 48, 64, DesktopLogic.CUTOUT_IGNORE_ALL };
        String[] titles = {
            "始终避让",
            "挖孔 ≤ 36 dp 时铺满",
            "挖孔 ≤ 48 dp 时铺满",
            "挖孔 ≤ 64 dp 时铺满",
            "始终铺满"
        };
        String[] subs = {
            "始终避开挖孔与刘海，确保界面元素完全不被遮挡",
            "适合单边小孔径打孔屏，超过 36 dp 仍自动避让",
            "适合大多数常见打孔屏，超过 48 dp 仍自动避让",
            "适合较深挖孔或药丸区域，超过 64 dp 仍自动避让",
            "忽略全部挖孔与刘海避让，画面强制铺满整块屏幕"
        };
        LinearLayout presetCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < vals.length; i++) {
            if (i > 0) presetCard.addView(UiKit.hairline(this, p, 18));
            int val = vals[i];
            presetCard.addView(UiKit.optionRow(this, p, titles[i], subs[i], cur == val, () -> {
                Distro.setCutoutMaxDp(this, val);
                WaylandServer.refreshDisplaySettings();
                render();
            }));
        }
        page.col.addView(presetCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Inline custom threshold */
        page.col.addView(UiKit.sectionHeader(this, p, "自定义阈值"));
        LinearLayout customCard = surfaceCard();
        UiKit.InputField field = UiKit.inputField(this, p, "自定义阈值 (dp)",
            "0–" + DesktopLogic.CUTOUT_MAX_DP_LIMIT + "（0 表示始终避让）", cutoutDraft, false);
        field.edit.setInputType(InputType.TYPE_CLASS_NUMBER);
        watchDraft(field, v -> cutoutDraft = v);
        customCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

        TextView tip = UiKit.text(this, "当单边挖孔/刘海深度 ≤ 此值时忽略避让，允许画面铺入该边。",
            12f, p.textSecondary, UiKit.SANS);
        tip.setPadding(dp(2), dp(8), dp(2), dp(12));
        customCard.addView(tip);

        LinearLayout applyBtn = UiKit.tonalButton(this, "应用阈值", 0, p.accentSoft, p.accentText, p.accentPressed);
        applyBtn.setOnClickListener(v -> {
            String raw = field.getTrimmed();
            if (raw.isEmpty()) {
                field.setError("请输入 0 到 " + DesktopLogic.CUTOUT_MAX_DP_LIMIT + " 之间的整数");
                return;
            }
            int parsed;
            try {
                parsed = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                field.setError("请输入有效的整数（0–" + DesktopLogic.CUTOUT_MAX_DP_LIMIT + "）");
                return;
            }
            if (parsed < 0 || parsed > DesktopLogic.CUTOUT_MAX_DP_LIMIT) {
                field.setError("阈值需在 0 到 " + DesktopLogic.CUTOUT_MAX_DP_LIMIT + " dp 之间");
                return;
            }
            cutoutDraft = Integer.toString(parsed);
            Distro.setCutoutMaxDp(this, parsed);
            WaylandServer.refreshDisplaySettings();
            Toast.makeText(this, "已应用：" + Distro.cutoutMaxDpLabel(parsed), Toast.LENGTH_SHORT).show();
            render();
        });
        customCard.addView(applyBtn, UiKit.lpWrap(this, 0, 0, 0, 0));
        page.col.addView(customCard, UiKit.lpMatchWrap(this, 0, 0));
    }

    private void refreshCutoutHint() {
        if (cutoutDetectTv != null && !isFinishing() && !isDestroyed()) {
            cutoutDetectTv.setText(formatCutoutDetectText());
        }
    }

    private String formatCutoutDetectText() {
        String hint = UiKit.detectCutoutHint(this);
        return hint.isEmpty() ? "当前方向未检测到挖孔或刘海区域（旋转屏幕可分别检测横竖屏）"
            : ("检测到安全边距：" + hint);
    }

    /* ======================== 3. IME MODE ======================== */

    private void renderImeMode() {
        page.setTitle("窗口软键盘模式");
        page.setSubtitle("控制软键盘弹出时 Linux 图形窗口的布局调整方式");

        String cur = Distro.getImeMode(this);
        String[][] opts = {
            { DesktopLogic.IME_MODE_RESIZE, "压缩窗口（默认）", "软键盘弹出时缩小窗口高度以避让键盘，确保输入框不被遮挡，适合办公与终端" },
            { DesktopLogic.IME_MODE_OVERLAY, "悬浮覆盖", "软键盘直接覆盖在画面上方，不触发窗口尺寸重排，适合游戏与全屏应用" }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setImeMode(this, key);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
        page.col.addView(footerNote("此为全局默认行为；如需为个别应用单独设置，可在实例详情页长按对应应用进入「编辑显示与启动设置」覆盖。"));
    }

    /* ======================== 4. BACK MODE ======================== */

    private void renderBackMode() {
        page.setTitle("窗口返回行为");
        page.setSubtitle("设置在 Linux 图形窗口中触发系统返回手势或返回键时的动作");

        String cur = Distro.getBackMode(this);
        String[][] opts = {
            { DesktopLogic.BACK_MODE_ESC, "发送 Esc（默认）", "取消当前操作、关闭浮层对话框或呼出游戏菜单" },
            { DesktopLogic.BACK_MODE_NAV_BACK, "页面后退 (XF86Back)", "向应用发送浏览器/文件管理器常用的后退导航键" },
            { DesktopLogic.BACK_MODE_BACKGROUND, "退回后台", "隐藏当前窗口并保持应用继续在后台运行" },
            { DesktopLogic.BACK_MODE_DOUBLE_CLOSE, "双击关闭窗口", "主窗口连续两次返回关闭，子窗口单击直接关闭" },
            { DesktopLogic.BACK_MODE_IGNORE, "仅关菜单 / 忽略", "不发送任何按键，防止绘画或游戏边缘手势误触" }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setBackMode(this, key);
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
        page.col.addView(footerNote("无论选择何种模式，若应用正显示弹出菜单（右键菜单/下拉列表），系统返回均会优先关闭弹出菜单。此设置也可在单个应用中覆盖。"));
    }

    /* ======================== 5. NETWORK & PROXY ======================== */

    private void renderNetwork() {
        page.setTitle("网络与代理");
        page.setSubtitle("配置全局 HTTP 代理与 GitHub 下载镜像前缀");

        /* HTTP Proxy */
        page.col.addView(UiKit.sectionHeader(this, p, "HTTP 代理"));
        LinearLayout modeCard = UiKit.groupedCard(this, p);
        modeCard.addView(UiKit.optionRow(this, p, "跟随系统代理（默认）",
            "自动使用 Android 当前 Wi-Fi / VPN 系统代理", !proxyCustomMode, () -> {
                if (proxyCustomMode || !Distro.getProxy(this).isEmpty()) {
                    proxyCustomMode = false;
                    Distro.setProxy(this, "");
                    syncAllAsync();
                    Toast.makeText(this, "已切换为跟随系统代理", Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        modeCard.addView(UiKit.hairline(this, p, 18));
        String savedProxy = Distro.getProxy(this);
        modeCard.addView(UiKit.optionRow(this, p, "自定义 HTTP 代理",
            savedProxy.isEmpty() ? "手动指定代理主机与端口，并同步至所有实例" : ("当前已生效：" + savedProxy),
            proxyCustomMode, () -> {
                if (!proxyCustomMode) {
                    proxyCustomMode = true;
                    render();
                }
            }));
        page.col.addView(modeCard, UiKit.lpMatchWrap(this, 0, 0));

        if (proxyCustomMode) {
            LinearLayout proxyCard = surfaceCard();
            UiKit.InputField proxyField = UiKit.inputField(this, p, "代理地址",
                "例如 127.0.0.1:7890 或 http://127.0.0.1:7890", proxyDraft, false);
            proxyField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            proxyField.edit.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {
                    proxyDraft = s != null ? s.toString() : "";
                    String t = proxyDraft.trim();
                    if (!t.isEmpty() && (t.contains(" ") || t.contains("\t")
                            || (t.contains("://") && !t.toLowerCase(java.util.Locale.US).startsWith("http://")
                                && !t.toLowerCase(java.util.Locale.US).startsWith("https://")))) {
                        proxyField.setError("仅支持 host:port 或 http(s)://host:port（不含空格）");
                    }
                }
            });
            proxyCard.addView(proxyField.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, "保存代理", 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = proxyField.getTrimmed();
                if (raw.isEmpty()) {
                    proxyDraft = "";
                    proxyCustomMode = false;
                    Distro.setProxy(this, "");
                    syncAllAsync();
                    Toast.makeText(this, "已清除自定义代理，改为跟随系统", Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                String norm = DesktopLogic.normalizeProxySpec(raw);
                if (norm == null) {
                    proxyField.setError("格式无效，请输入 host:port（如 127.0.0.1:7890，端口 1–65535）");
                    return;
                }
                proxyDraft = norm;
                Distro.setProxy(this, norm);
                syncAllAsync();
                Toast.makeText(this, "已保存代理：" + norm, Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout clearBtn = UiKit.tonalButton(this, "清除", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            clearBtn.setOnClickListener(v -> {
                proxyDraft = "";
                proxyCustomMode = false;
                Distro.setProxy(this, "");
                syncAllAsync();
                Toast.makeText(this, "已清除自定义代理", Toast.LENGTH_SHORT).show();
                render();
            });
            btns.addView(saveBtn);
            btns.addView(clearBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            proxyCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(proxyCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        /* GitHub Mirror Prefix */
        page.col.addView(UiKit.sectionHeader(this, p, "GitHub 镜像前缀"));
        LinearLayout mirrorCard = surfaceCard();
        UiKit.InputField mirrorField = UiKit.inputField(this, p, "镜像前缀地址（可选）",
            "例如 https://gh.example.com（留空直连）", mirrorDraft, false);
        mirrorField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        watchDraft(mirrorField, v -> mirrorDraft = v);
        mirrorCard.addView(mirrorField.root, UiKit.lpMatchWrap(this, 0, 0));

        LinearLayout mBtns = buttonRow();
        LinearLayout mSave = UiKit.tonalButton(this, "保存", 0, p.accentSoft, p.accentText, p.accentPressed);
        mSave.setOnClickListener(v -> {
            String raw = mirrorField.getTrimmed();
            if (raw.isEmpty()) {
                mirrorDraft = "";
                Distro.setGithubMirror(this, "");
                Toast.makeText(this, "已恢复 GitHub 直连", Toast.LENGTH_SHORT).show();
                return;
            }
            String norm = MirrorLogic.normalizeUrl(raw);
            if (norm.isEmpty()) {
                mirrorField.setError("镜像前缀无效，请以 http:// 或 https:// 开头且不含空格、引号或 #");
                return;
            }
            mirrorDraft = norm;
            Distro.setGithubMirror(this, norm);
            mirrorField.setText(norm);
            Toast.makeText(this, "已保存 GitHub 镜像前缀", Toast.LENGTH_SHORT).show();
        });
        LinearLayout mReset = UiKit.tonalButton(this, "恢复默认", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        mReset.setOnClickListener(v -> {
            mirrorDraft = "";
            Distro.setGithubMirror(this, "");
            mirrorField.setText("");
            mirrorField.setError(null);
            Toast.makeText(this, "已恢复 GitHub 直连", Toast.LENGTH_SHORT).show();
        });
        mBtns.addView(mSave);
        mBtns.addView(mReset, UiKit.lpWrap(this, 8, 0, 0, 0));
        mirrorCard.addView(mBtns, UiKit.lpMatchWrap(this, 12, 0));
        page.col.addView(mirrorCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(
            "HTTP 代理将同步写入所有实例的 /etc/profile.d/oronix-proxy.sh（也可在单个实例设置中覆盖）。\n"
                + "GitHub 镜像前缀用于 Turnip 在线列表与下载加速：改写为 <前缀>/https://... 并继续核验 SHA-256；获取发布列表时失败自动回退直连，请仅填写可信镜像。"));
    }

    /* ======================== 6. LOCALE (LANG) ======================== */

    private void renderLang() {
        page.setTitle("语言环境 (LANG)");
        page.setSubtitle("设置实例终端与图形应用的默认区域与界面语言");

        String cur = Distro.getLang(this);
        boolean isDefault = !langCustomMode && cur.isEmpty();
        boolean isZh = !langCustomMode && "zh_CN.UTF-8".equals(cur);
        boolean isEn = !langCustomMode && "en_US.UTF-8".equals(cur);
        boolean isCustom = langCustomMode || (!cur.isEmpty() && !"zh_CN.UTF-8".equals(cur) && !"en_US.UTF-8".equals(cur));

        LinearLayout card = UiKit.groupedCard(this, p);
        card.addView(UiKit.optionRow(this, p, "默认 (" + DesktopLogic.DEFAULT_LANG + ")",
            "标准 UTF-8 英文环境，无需额外 locale 数据包", isDefault, () -> applyLangPreset("")));
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.optionRow(this, p, "简体中文 (zh_CN.UTF-8)",
            "界面与终端优先显示简体中文（需实例中安装 glibcLocales）", isZh, () -> applyLangPreset("zh_CN.UTF-8")));
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.optionRow(this, p, "English (en_US.UTF-8)",
            "美式英语 UTF-8 环境（需实例中安装 glibcLocales）", isEn, () -> applyLangPreset("en_US.UTF-8")));
        card.addView(UiKit.hairline(this, p, 18));
        String customSub = (!cur.isEmpty() && !"zh_CN.UTF-8".equals(cur) && !"en_US.UTF-8".equals(cur))
            ? ("当前：" + cur)
            : "手动输入其他 POSIX locale（如 ja_JP.UTF-8、zh_TW.UTF-8）";
        card.addView(UiKit.optionRow(this, p, "自定义", customSub, isCustom, () -> {
            if (!langCustomMode) {
                langCustomMode = true;
                render();
            }
        }));
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));

        if (isCustom) {
            LinearLayout customCard = surfaceCard();
            UiKit.InputField field = UiKit.inputField(this, p, "自定义 LANG 值",
                "例如 zh_TW.UTF-8 或 ja_JP.UTF-8", langDraft, false);
            field.setMonospace();
            watchDraft(field, v -> langDraft = v);
            customCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, "保存", 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = field.getTrimmed();
                if (raw.isEmpty()) {
                    applyLangPreset("");
                    return;
                }
                String clean = DesktopLogic.sanitizeLang(raw);
                if (clean.isEmpty()) {
                    field.setError("语言环境格式无效，例如 zh_CN.UTF-8 或 C.UTF-8（仅支持字母、数字及 ._@-）");
                    return;
                }
                langDraft = clean;
                langCustomMode = !"zh_CN.UTF-8".equals(clean) && !"en_US.UTF-8".equals(clean);
                Distro.setLang(this, clean);
                syncAllAsync();
                Toast.makeText(this, "已保存 LANG=" + clean, Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout resetBtn = UiKit.tonalButton(this, "恢复默认", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            resetBtn.setOnClickListener(v -> applyLangPreset(""));
            btns.addView(saveBtn);
            btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            customCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(customCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        page.col.addView(footerNote(
            "修改将同步写入实例的 /etc/profile.d/oronix-locale.sh（重启实例或新开会话生效）。\n"
                + "使用非 C.UTF-8 语言环境（如 zh_CN.UTF-8）需要实例内安装 glibcLocales（内置图形底座已自动包含，如自行精简过 flake.nix 请保留）。"));
    }

    private void applyLangPreset(String val) {
        langCustomMode = false;
        langDraft = val;
        Distro.setLang(this, val);
        syncAllAsync();
        Toast.makeText(this, val.isEmpty() ? ("已设为默认 " + DesktopLogic.DEFAULT_LANG) : ("已设为 " + val),
            Toast.LENGTH_SHORT).show();
        render();
    }

    /* ======================== 7. BIND MOUNTS ======================== */

    private Instance currentInstance() {
        return (instanceId != null && !instanceId.isEmpty()) ? InstanceStore.find(this, instanceId) : null;
    }

    private String readEffectiveBindsRaw() {
        Instance inst = currentInstance();
        if (inst != null && inst.binds != null) return inst.binds;
        return Distro.getBindsRaw(this);
    }

    private void persistBindsRaw(String raw, boolean resetToInheritForInstance) {
        Instance inst = currentInstance();
        if (inst != null) {
            inst.binds = resetToInheritForInstance ? null : raw;
            InstanceStore.save(this);
            Context app = getApplicationContext();
            Thread t = new Thread(() -> Distro.syncRuntimeConfig(app, inst), "SyncBinds");
            t.setDaemon(true);
            t.start();
        } else {
            Distro.setBindsRaw(this, raw);
            syncAllAsync();
        }
    }

    private void renderBinds() {
        Instance inst = currentInstance();
        if (instanceId != null && !instanceId.isEmpty() && inst == null) {
            finish();
            return;
        }
        page.setTitle(inst != null ? "实例绑定挂载" : "默认绑定挂载");
        page.setSubtitle(inst != null
            ? ("实例「" + inst.name + "」的宿主机目录映射（host:guest）")
            : "新实例与未单独覆盖的实例共享的目录映射（host:guest）");

        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        String effectiveRaw = readEffectiveBindsRaw();
        String[] parsed = Distro.parseBinds(effectiveRaw);
        boolean granted = Distro.hasAllFilesAccess(this);
        boolean usesExt = DesktopLogic.usesExternalStorageBind(parsed, extRoot);

        /* Storage permission guide card */
        if (!granted && usesExt) {
            LinearLayout permCard = surfaceCard();
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(this, "开启全部文件访问权限", 15f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(this, "未授权", p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            permCard.addView(head);

            TextView msg = UiKit.text(this,
                "当前挂载包含 Android 外置存储；未授权时容器内仅可见文件夹、看不到文件，且分屏拖放本地文件无法零拷贝直通。",
                12.5f, p.textSecondary, UiKit.SANS);
            msg.setPadding(0, dp(6), 0, dp(12));
            permCard.addView(msg);

            LinearLayout go = UiKit.tonalButton(this, "前往开启", R.drawable.ic_shield,
                p.accentSoft, p.accentText, p.accentPressed);
            go.setOnClickListener(v -> {
                pendingStorageCheck = true;
                Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
            });
            permCard.addView(go, UiKit.lpWrap(this, 0, 0, 0, 0));
            page.col.addView(permCard, UiKit.lpMatchWrap(this, 6, 6));
        }

        if (inst != null && inst.binds == null && !bindsRawMode) {
            TextView inh = UiKit.text(this, "当前跟随全局默认配置；添加或删除任意条目将转为本实例独立覆盖。",
                12.5f, p.accentText, UiKit.SANS_MED);
            inh.setBackground(UiKit.roundRect(this, p.accentSoft, 12f));
            inh.setPadding(dp(14), dp(10), dp(14), dp(10));
            page.col.addView(inh, UiKit.lpMatchWrap(this, 6, 4));
        }

        if (bindsRawMode) {
            renderBindsRawEditor(inst);
            return;
        }

        List<DesktopLogic.BindEntry> entries = DesktopLogic.parseBindEntries(effectiveRaw);
        page.col.addView(UiKit.sectionHeader(this, p,
            entries.isEmpty() ? "已配置挂载" : ("已配置挂载 · " + entries.size())));

        LinearLayout listCard = UiKit.groupedCard(this, p);
        if (entries.isEmpty()) {
            listCard.addView(UiKit.settingsRow(this, p, "暂无绑定挂载",
                "可点击下方预设快速添加，或在手动表单中输入宿主机与容器路径", null, null));
        } else {
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) listCard.addView(UiKit.hairline(this, p, 18));
                final int idx = i;
                DesktopLogic.BindEntry e = entries.get(i);
                String pair = e.host + ":" + e.guest;
                String sub = null;
                if (!granted && DesktopLogic.usesExternalStorageBind(new String[]{ pair }, extRoot)) {
                    sub = "外置存储 · 需开启全部文件访问权限";
                } else if (Distro.DEFAULT_FONTS_BIND.equals(pair)) {
                    sub = "Android 系统字体（推荐保留）";
                }
                ImageView rm = UiKit.iconButton(this, p, R.drawable.ic_close, p.textSecondary, "删除挂载");
                rm.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
                rm.setPadding(dp(8), dp(8), dp(8), dp(8));
                rm.setOnClickListener(v -> {
                    entries.remove(idx);
                    String next = DesktopLogic.formatBindEntries(entries);
                    if (inst != null && next.isEmpty()) next = "# none";
                    persistBindsRaw(next, false);
                    render();
                });
                LinearLayout row = UiKit.settingsRow(this, p, e.host + "  →  " + e.guest, sub, rm, null);
                TextView titleTv = (TextView) ((LinearLayout) row.getChildAt(0)).getChildAt(0);
                titleTv.setTextSize(14f);
                listCard.addView(row);
            }
        }
        page.col.addView(listCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Quick presets */
        page.col.addView(UiKit.sectionHeader(this, p, "快速添加预设"));
        HorizontalScrollView presetScroll = new HorizontalScrollView(this);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(dp(2), dp(2), dp(2), dp(2));
        String[][] presets = {
            { "内部存储 → /mnt/sdcard", extRoot, "/mnt/sdcard" },
            { "Downloads → /mnt/downloads", extRoot + "/Download", "/mnt/downloads" },
            { "系统字体 → /usr/share/fonts/android", "/system/fonts", "/usr/share/fonts/android" }
        };
        for (int i = 0; i < presets.length; i++) {
            String label = presets[i][0];
            String host = presets[i][1];
            String guest = presets[i][2];
            boolean exists = DesktopLogic.containsBind(entries, host, guest);
            LinearLayout chip = UiKit.tonalButton(this, label, exists ? R.drawable.ic_check : R.drawable.ic_add,
                exists ? p.surfaceMuted : p.accentSoft,
                exists ? p.textTertiary : p.accentText,
                exists ? p.surfacePressed : p.accentPressed);
            chip.setOnClickListener(v -> {
                if (exists) {
                    Toast.makeText(this, "已存在该挂载条目", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (entries.size() >= MAX_BINDS) {
                    Toast.makeText(this, "最多支持 " + MAX_BINDS + " 条绑定挂载", Toast.LENGTH_SHORT).show();
                    return;
                }
                entries.add(new DesktopLogic.BindEntry(host, guest));
                persistBindsRaw(DesktopLogic.formatBindEntries(entries), false);
                Toast.makeText(this, "已添加：" + guest, Toast.LENGTH_SHORT).show();
                render();
            });
            presetRow.addView(chip, UiKit.lpWrap(this, i > 0 ? 8 : 0, 0, 0, 0));
        }
        presetScroll.addView(presetRow);
        page.col.addView(presetScroll, UiKit.lpMatchWrap(this, 0, 0));

        /* Manual add form */
        page.col.addView(UiKit.sectionHeader(this, p, "手动添加挂载"));
        LinearLayout addCard = surfaceCard();
        UiKit.InputField hostField = UiKit.inputField(this, p, "宿主机路径 (Android)",
            extRoot + "/Documents", bindHostDraft, false);
        hostField.setMonospace();
        watchDraft(hostField, v -> bindHostDraft = v);
        addCard.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.InputField guestField = UiKit.inputField(this, p, "容器路径 (Linux)",
            "/mnt/documents", bindGuestDraft, false);
        guestField.setMonospace();
        watchDraft(guestField, v -> bindGuestDraft = v);
        addCard.addView(guestField.root, UiKit.lpMatchWrap(this, 12, 0));

        LinearLayout addBtn = UiKit.tonalButton(this, "添加挂载", R.drawable.ic_add,
            p.accentSoft, p.accentText, p.accentPressed);
        addBtn.setOnClickListener(v -> {
            String host = hostField.getTrimmed();
            String guest = guestField.getTrimmed();
            String err = DesktopLogic.validateBindPair(host, guest);
            if (err != null) {
                if (err.contains("宿主机")) hostField.setError(err);
                else guestField.setError(err);
                return;
            }
            if (DesktopLogic.containsBind(entries, host, guest)) {
                guestField.setError("列表中已存在相同的路径映射");
                return;
            }
            if (entries.size() >= MAX_BINDS) {
                guestField.setError("最多支持 " + MAX_BINDS + " 条绑定挂载");
                return;
            }
            entries.add(new DesktopLogic.BindEntry(host, guest));
            bindHostDraft = "";
            bindGuestDraft = "";
            persistBindsRaw(DesktopLogic.formatBindEntries(entries), false);
            Toast.makeText(this, "已添加挂载", Toast.LENGTH_SHORT).show();
            render();
        });
        addCard.addView(addBtn, UiKit.lpWrap(this, 0, 14, 0, 0));
        page.col.addView(addCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Bottom utility row: Raw text & Reset default */
        LinearLayout utilRow = buttonRow();
        LinearLayout rawBtn = UiKit.tonalButton(this, "原始文本编辑", 0, p.surface, p.textPrimary, p.surfacePressed);
        rawBtn.setOnClickListener(v -> {
            bindsRawDraft = inst != null ? (inst.binds != null ? inst.binds : "") : Distro.getBindsRaw(this);
            bindsRawMode = true;
            render();
        });
        LinearLayout resetBtn = UiKit.tonalButton(this, inst != null ? "恢复跟随全局" : "恢复默认",
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        resetBtn.setOnClickListener(v -> {
            if (inst != null) {
                persistBindsRaw(null, true);
                Toast.makeText(this, "已恢复跟随全局默认挂载", Toast.LENGTH_SHORT).show();
            } else {
                persistBindsRaw(Distro.defaultBinds(), false);
                Toast.makeText(this, "已恢复默认绑定挂载", Toast.LENGTH_SHORT).show();
            }
            render();
        });
        utilRow.addView(rawBtn);
        utilRow.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        page.col.addView(utilRow, UiKit.lpMatchWrap(this, 16, 0));

        page.col.addView(footerNote("挂载变更在实例下次启动或重新打开会话时生效；最多支持 " + MAX_BINDS + " 条目录映射。"));
    }

    private void renderBindsRawEditor(Instance inst) {
        page.col.addView(UiKit.sectionHeader(this, p, "原始文本编辑"));
        LinearLayout rawCard = surfaceCard();
        String label = inst != null
            ? "每行 host:guest（留空跟随全局，填 # none 禁用全部挂载）"
            : "每行 host:guest（# 开头为注释）";
        UiKit.InputField rawField = UiKit.inputField(this, p, label, Distro.defaultBinds(), bindsRawDraft, true);
        rawField.setMonospace();
        rawField.edit.setMinLines(5);
        watchDraft(rawField, v -> bindsRawDraft = v);
        rawCard.addView(rawField.root, UiKit.lpMatchWrap(this, 0, 0));

        LinearLayout btns = buttonRow();
        LinearLayout saveBtn = UiKit.tonalButton(this, "保存", 0, p.accentSoft, p.accentText, p.accentPressed);
        saveBtn.setOnClickListener(v -> {
            String raw = rawField.getText();
            bindsRawDraft = raw;
            if (inst != null && raw.trim().isEmpty()) {
                persistBindsRaw(null, true);
            } else {
                persistBindsRaw(raw, false);
            }
            bindsRawMode = false;
            Toast.makeText(this, "已保存绑定挂载", Toast.LENGTH_SHORT).show();
            render();
        });
        LinearLayout backListBtn = UiKit.tonalButton(this, "列表视图", 0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
        backListBtn.setOnClickListener(v -> {
            bindsRawMode = false;
            render();
        });
        LinearLayout resetBtn = UiKit.tonalButton(this, inst != null ? "跟随全局" : "恢复默认",
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        resetBtn.setOnClickListener(v -> {
            String def = inst != null ? "" : Distro.defaultBinds();
            bindsRawDraft = def;
            rawField.setText(def);
        });
        btns.addView(saveBtn);
        btns.addView(backListBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        rawCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
        page.col.addView(rawCard, UiKit.lpMatchWrap(this, 0, 0));
    }

    /* ======================== 8. VULKAN ICD JSON ======================== */

    private void renderVkIcd() {
        page.setTitle("Vulkan ICD JSON");
        page.setSubtitle("指定容器内 Vulkan 驱动配置文件路径（VK_DRIVER_FILES）");

        String saved = Distro.getVkIcd(this);
        LinearLayout modeCard = UiKit.groupedCard(this, p);
        modeCard.addView(UiKit.optionRow(this, p, "自动探测默认路径（推荐）",
            "优先使用 " + Distro.DEFAULT_VK_ICD + "，否则回退 " + Distro.FALLBACK_VK_ICD,
            !vkCustomMode, () -> {
                if (vkCustomMode || !saved.isEmpty()) {
                    vkCustomMode = false;
                    Distro.setVkIcd(this, "");
                    syncAllAsync();
                    Toast.makeText(this, "已恢复自动探测 Vulkan ICD", Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        modeCard.addView(UiKit.hairline(this, p, 18));
        modeCard.addView(UiKit.optionRow(this, p, "自定义路径",
            saved.isEmpty() ? "手动指定容器内 ICD JSON 文件绝对路径" : ("当前：" + saved),
            vkCustomMode, () -> {
                if (!vkCustomMode) {
                    vkCustomMode = true;
                    render();
                }
            }));
        page.col.addView(modeCard, UiKit.lpMatchWrap(this, 6, 0));

        if (vkCustomMode) {
            LinearLayout inputCard = surfaceCard();
            UiKit.InputField field = UiKit.inputField(this, p, "ICD JSON 容器内路径",
                Distro.DEFAULT_VK_ICD, vkDraft, false);
            field.setMonospace();
            watchDraft(field, v -> vkDraft = v);
            inputCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, "保存", 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = field.getTrimmed();
                if (raw.isEmpty()) {
                    vkDraft = "";
                    vkCustomMode = false;
                    Distro.setVkIcd(this, "");
                    syncAllAsync();
                    Toast.makeText(this, "已恢复自动探测 Vulkan ICD", Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                String norm = DesktopLogic.normalizeVkIcdSpec(raw);
                if (norm == null) {
                    field.setError("路径无效，须为容器内绝对文件路径（以 / 开头，不含空格，不以 / 结尾）");
                    return;
                }
                vkDraft = norm;
                Distro.setVkIcd(this, norm);
                syncAllAsync();
                Toast.makeText(this, "已保存 Vulkan ICD 路径", Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout resetBtn = UiKit.tonalButton(this, "恢复自动", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            resetBtn.setOnClickListener(v -> {
                vkDraft = "";
                vkCustomMode = false;
                Distro.setVkIcd(this, "");
                syncAllAsync();
                Toast.makeText(this, "已恢复自动探测 Vulkan ICD", Toast.LENGTH_SHORT).show();
                render();
            });
            btns.addView(saveBtn);
            btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            inputCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(inputCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        page.col.addView(footerNote(
            "修改将同步写入所有实例的 /etc/profile.d/oronix-gpu.sh（也可在单个实例设置中单独覆盖）。支持使用冒号分隔多个 JSON 路径。"));
    }

    /* ======================== 9. STORAGE & CACHE ======================== */

    private void renderStorage() {
        page.setTitle("存储与缓存");
        page.setSubtitle("管理 Stage-0 引导环境缓存与全局共享 /nix 存储");

        boolean bsCached = Distro.isBootstrapCached(this);
        File bsFile = Distro.cachedBootstrapTar(this);
        File nixDir = Distro.sharedNixDir(this);

        /* Top summary card */
        LinearLayout sumCard = UiKit.groupedCard(this, p);
        String bsSub = bsCached
            ? ("大小：" + InstanceStore.formatBytes(bsFile.length()) + " · " + bsFile.getName())
            : "未下载（创建实例时自动获取）";
        LinearLayout bsPill = UiKit.pill(this, bsCached ? "已缓存" : "未缓存",
            bsCached ? p.greenPill : p.surfaceMuted,
            bsCached ? p.greenPillText : p.textSecondary, 0, 24, 11.5f, 999f);
        sumCard.addView(UiKit.settingsRow(this, p, "引导环境缓存", bsSub, bsPill, null));

        sumCard.addView(UiKit.hairline(this, p, 18));

        String nixSub = nixDir.getAbsolutePath() + "\n" + (calculatingNix
            ? "正在异步扫描计算占用..."
            : (lastSharedNixSizeBytes >= 0
                ? ("当前占用：" + InstanceStore.formatBytes(lastSharedNixSizeBytes))
                : "点击右侧按钮计算当前占用大小"));
        LinearLayout calcBtn = UiKit.tonalButton(this, calculatingNix ? "计算中..." : "计算占用",
            0, calculatingNix ? p.surfaceMuted : p.accentSoft,
            calculatingNix ? p.textTertiary : p.accentText,
            calculatingNix ? p.surfacePressed : p.accentPressed);
        calcBtn.setMinimumHeight(dp(34));
        calcBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        calcBtn.setEnabled(!calculatingNix);
        calcBtn.setOnClickListener(v -> calculateSharedNixSizeAsync());
        sumCard.addView(UiKit.settingsRow(this, p, "共享 /nix 存储", nixSub, calcBtn, null));
        page.col.addView(sumCard, UiKit.lpMatchWrap(this, 6, 0));

        /* Storage operations */
        page.col.addView(UiKit.sectionHeader(this, p, "存储操作"));
        LinearLayout opCard = UiKit.groupedCard(this, p);
        opCard.addView(UiKit.settingsRow(this, p,
            bsCached ? "重新下载引导环境缓存" : "下载引导环境缓存",
            "从当前镜像源（" + Distro.mirrorLabel(this) + "）下载 Stage-0 引导包",
            UiKit.chevron(this, p), v -> downloadBootstrapCache()));

        if (bsCached) {
            opCard.addView(UiKit.hairline(this, p, 18));
            LinearLayout delRow = UiKit.settingsRow(this, p, "删除引导环境缓存",
                "释放 " + InstanceStore.formatBytes(bsFile.length()) + "；下次创建或重置实例时将重新下载",
                null, v -> UiKit.styledConfirmDialog(this, p, "删除引导环境缓存？",
                    "将删除本地缓存的 " + bsFile.getName() + "（" + InstanceStore.formatBytes(bsFile.length())
                        + "），不影响已创建的实例。",
                    "删除", true, () -> {
                        Distro.deleteBootstrapCache(this);
                        Toast.makeText(this, "已删除引导环境缓存", Toast.LENGTH_SHORT).show();
                        render();
                    }));
            ((TextView) ((LinearLayout) delRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            opCard.addView(delRow);
        }

        opCard.addView(UiKit.hairline(this, p, 18));
        LinearLayout gcRow = UiKit.settingsRow(this, p, "清理闲置 Nix 依赖 (GC)",
            "执行 nix-collect-garbage -d，删除旧代次与未被引用的共享包",
            null, v -> UiKit.styledConfirmDialog(this, p, "清理闲置依赖？",
                "将执行 nix-collect-garbage -d，删除旧的 profile 代次、未钉住的历史软件源及孤立 TSV 索引，以及未被任何实例 profile / GC root 引用的共享包（清理后旧版源与旧版 App 将无法离线回滚；手动在 /root 下创建的 result 间接链接无法跨实例保护）。",
                "开始清理", true, this::runNixGc));
        ((TextView) ((LinearLayout) gcRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
        opCard.addView(gcRow);
        page.col.addView(opCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(
            "所有 Nix 实例共享同一份宿主 /nix/store 目录，公共依赖与软件只会下载并保存一次；"
                + "每个实例在 /nix/var/nix/profiles/oronix 与 gcroots/oronix 下维护独立引用，删除或重置单个实例不会破坏其他实例已安装的软件。"));
    }

    private void calculateSharedNixSizeAsync() {
        if (calculatingNix) return;
        calculatingNix = true;
        render();
        Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            long bytes = Distro.sharedNixSizeBytes(app);
            runOnUiThread(() -> {
                calculatingNix = false;
                lastSharedNixSizeBytes = bytes;
                if (!isFinishing() && !isDestroyed()) render();
            });
        }, "CalcNixSize");
        t.setDaemon(true);
        t.start();
    }

    private void downloadBootstrapCache() {
        runProgressTask("下载引导环境", l -> {
            Distro.ensureBootstrapTar(getApplicationContext(), true, l);
            l.onStage("下载完成", 100);
        }, () -> {
            Toast.makeText(this, "引导环境缓存已更新", Toast.LENGTH_SHORT).show();
            render();
        });
    }

    private void runNixGc() {
        runProgressTask("清理闲置依赖", l -> {
            Distro.collectGarbage(getApplicationContext(), l);
            lastSharedNixSizeBytes = -1L;
        }, () -> {
            Toast.makeText(this, "清理完成", Toast.LENGTH_SHORT).show();
            render();
        });
    }

    private interface ProgressTask {
        void run(Distro.InstallListener listener) throws Exception;
    }

    private void runProgressTask(String title, ProgressTask task, Runnable onDone) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, title, "准备中...", null);
        activeProgress = pd;
        Thread t = new Thread(() -> {
            try {
                task.run((text, pct) -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && pd.isShowing()) pd.update(text, pct);
                }));
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed() && onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        render();
                        UiKit.styledConfirmDialog(this, p, "操作失败", msg, "确定", false, null);
                    }
                });
            }
        }, "SettingsStorageOp");
        t.setDaemon(true);
        t.start();
    }

    /* ======================== 10. ABOUT & SPONSOR ======================== */

    private void renderAbout() {
        page.setTitle("关于 Oronix");
        page.setSubtitle("v" + appVersionName() + " · " + getPackageName()
            + "\n免 Root 运行原生 Linux 图形应用（Nix · Wayland · Turnip）");

        page.col.addView(UiKit.sectionHeader(this, p, "反馈与下载"));
        LinearLayout linksCard = UiKit.groupedCard(this, p);
        linksCard.addView(aboutLinkRow("Telegram 频道", URL_TELEGRAM));
        linksCard.addView(UiKit.hairline(this, p, 18));
        linksCard.addView(aboutLinkRow("GitHub 仓库", URL_GITHUB));
        page.col.addView(linksCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(UiKit.sectionHeader(this, p, "支持"));
        LinearLayout supportCard = UiKit.groupedCard(this, p);
        supportCard.addView(UiKit.settingsRow(this, p, "赞助与打赏",
            "如果 Oronix 对你有帮助，欢迎请作者喝杯咖啡",
            UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SECTION_SPONSOR))));
        page.col.addView(supportCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote("长按链接行可快速复制地址。"));
    }

    private void renderSponsor() {
        page.setTitle("赞助与打赏");
        page.setSubtitle("Oronix 免费开源，感谢支持项目的持续开发与维护");

        page.col.addView(UiKit.sectionHeader(this, p, "爱发电"));
        LinearLayout afdianCard = UiKit.groupedCard(this, p);
        afdianCard.addView(aboutLinkRow("爱发电主页", URL_AFDIAN));
        page.col.addView(afdianCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(UiKit.sectionHeader(this, p, "扫码打赏"));
        LinearLayout qrRow = new LinearLayout(this);
        qrRow.setOrientation(LinearLayout.HORIZONTAL);
        qrRow.setBaselineAligned(false);
        LinearLayout wechatCard = buildQrCard("微信赞赏", R.drawable.qr_wechat, null);
        LinearLayout alipayCard = buildQrCard("支付宝", R.drawable.qr_alipay, URL_ALIPAY_QR);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(dp(12));
        qrRow.addView(wechatCard, lp1);
        qrRow.addView(alipayCard, lp2);
        page.col.addView(qrRow, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote("长按链接可复制地址；点击二维码可放大查看。"));
    }

    private View aboutLinkRow(String title, String url) {
        View row = UiKit.settingsRow(this, p, title, url, UiKit.chevron(this, p), v -> openExternalUrl(url));
        row.setOnLongClickListener(v -> {
            copyLink(title, url);
            return true;
        });
        return row;
    }

    private LinearLayout buildQrCard(String label, int drawableRes, String directUrl) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 20f));
        card.setPadding(dp(14), dp(16), dp(14), dp(14));
        card.setClickable(true);
        card.setFocusable(true);

        /* Pure white quiet-zone pad keeps vector QR codes reliably scannable in dark mode. */
        LinearLayout pad = new LinearLayout(this);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(this, Color.WHITE, 14f));
        pad.setPadding(dp(10), dp(10), dp(10), dp(10));
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int colW = Math.min(dp(660), getResources().getDisplayMetrics().widthPixels) - dp(32);
        int qrPx = Math.min(dp(160), Math.max(dp(96), (colW - dp(12)) / 2 - dp(48)));
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        card.addView(pad, UiKit.lpWrap(this, 0, 0, 0, 0));

        TextView titleTv = UiKit.text(this, label, 15f, p.textPrimary, UiKit.SANS_MED);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, dp(10), 0, 0);
        card.addView(titleTv, UiKit.lpWrap(this, 0, 0, 0, 0));

        TextView hintTv = UiKit.text(this, "点击放大扫码", 11.5f, p.textTertiary, UiKit.SANS);
        hintTv.setGravity(Gravity.CENTER);
        hintTv.setPadding(0, dp(2), 0, 0);
        card.addView(hintTv, UiKit.lpWrap(this, 0, 0, 0, 0));

        card.setOnClickListener(v -> showEnlargedQr(label, drawableRes, directUrl));
        return card;
    }

    private void showEnlargedQr(String label, int drawableRes, String directUrl) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout pad = new LinearLayout(this);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(this, Color.WHITE, 16f));
        pad.setPadding(dp(14), dp(14), dp(14), dp(14));
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int qrPx = dp(236);
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        body.addView(pad, UiKit.lpWrap(this, 0, 4, 0, 0));

        TextView note = UiKit.text(this,
            directUrl != null ? "请使用支付宝扫一扫，或点击下方按钮直接打开" : "请使用微信扫一扫赞赏支持",
            12.5f, p.textSecondary, UiKit.SANS);
        note.setGravity(Gravity.CENTER);
        note.setPadding(dp(4), dp(12), dp(4), 0);
        body.addView(note);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, label, body);
        if (directUrl != null) {
            sd.addAction("打开支付宝", p.accentSoft, p.accentText, p.accentPressed, () -> {
                sd.dismiss();
                openExternalUrl(directUrl);
            });
        }
        sd.addAction("关闭", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void openExternalUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable e) {
            copyLink("链接", url);
            Toast.makeText(this, "未找到可打开链接的应用，已复制地址到剪贴板", Toast.LENGTH_LONG).show();
        }
    }

    private void copyLink(String label, String url) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, url));
            Toast.makeText(this, "已复制" + label + "地址", Toast.LENGTH_SHORT).show();
        }
    }

    private String appVersionName() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Throwable ignored) {}
        return "0.2.4";
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getPackageInfoLegacy(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(getPackageName(), 0);
    }

    /* ======================== HELPERS ======================== */

    private LinearLayout surfaceCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        return card;
    }

    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView footerNote(String text) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS);
        tv.setLineSpacing(dp(2.5f), 1f);
        tv.setPadding(dp(4), dp(14), dp(4), dp(8));
        return tv;
    }

    private void watchDraft(UiKit.InputField field, java.util.function.Consumer<String> onText) {
        field.edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                onText.accept(s != null ? s.toString() : "");
            }
        });
    }

    private void syncAllAsync() {
        Context app = getApplicationContext();
        Thread t = new Thread(() -> Distro.syncAllInstalled(app), "SyncSettings");
        t.setDaemon(true);
        t.start();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
