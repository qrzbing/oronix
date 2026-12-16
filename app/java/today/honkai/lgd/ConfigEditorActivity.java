package today.honkai.lgd;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Direct text editor for an instance's real config files (pacman.conf, mirrorlist, apt, apk, nix, etc.). */
public final class ConfigEditorActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_PATH = "path";
    private static final int MAX_FILE_BYTES = 512 * 1024;

    private UiKit.Palette p;
    private String instanceId;
    private String syncKey = "";
    private final List<MirrorLogic.ConfigFileSpec> tabs = new ArrayList<>();
    private String currentPath;
    private String loadedText = "";
    private boolean fileExists;
    private boolean dirty;
    private boolean loading;
    private boolean wrapLines = true;
    private Object backCb;

    private LinearLayout chipRow;
    private TextView pathTv;
    private View dirtyBadge;
    private TextView noteTv;
    private EditText editor;
    private TextView saveBtn;
    private TextView syncBtn;

    static void open(Activity act, String instId, String path) {
        Intent i = new Intent(act, ConfigEditorActivity.class);
        i.putExtra(EXTRA_INSTANCE_ID, instId);
        if (path != null && !path.isEmpty()) i.putExtra(EXTRA_PATH, path);
        act.startActivity(i);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : "";
        String initialPath = getIntent() != null ? getIntent().getStringExtra(EXTRA_PATH) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        File rootfs = inst.rootfsDir();
        boolean hasPacman = isGuestFile(rootfs, "/usr/bin/pacman") || isGuestFile(rootfs, "/etc/pacman.conf");
        boolean hasApt = isGuestDir(rootfs, "/etc/apt");
        boolean hasApk = isGuestFile(rootfs, "/etc/apk/repositories");
        syncKey = PackagesActivity.syncKeyFor(inst);
        tabs.addAll(MirrorLogic.defaultConfigFiles(inst.distroId, hasPacman, hasApt, hasApk));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets ins = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(ins.left, ins.top, ins.right, ins.bottom);
                return WindowInsets.CONSUMED;
            });
        } else {
            root.setFitsSystemWindows(true);
        }

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(6), dp(10), dp(4));
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, "返回");
        back.setOnClickListener(v -> confirmDiscard(this::finish));
        topBar.addView(back);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.text(this, "配置文件", 17f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(title);
        TextView sub = UiKit.text(this, inst.name, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(sub);
        titleBox.addView(title);
        titleBox.addView(sub);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(6));
        tlp.setMarginEnd(dp(4));
        topBar.addView(titleBox, tlp);

        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, "更多");
        more.setOnClickListener(this::showMenu);
        topBar.addView(more);
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setPadding(dp(14), dp(4), dp(14), dp(6));
        chipScroll.addView(chipRow);
        root.addView(chipScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setPadding(dp(16), dp(2), dp(16), dp(6));
        pathTv = UiKit.text(this, "", 12f, p.textSecondary, Typeface.MONOSPACE);
        UiKit.ellipsizeSingle(pathTv);
        metaRow.addView(pathTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dirtyBadge = UiKit.pill(this, "未保存", p.accentSoft, p.accentText, 0, 22, 11f, 999f);
        dirtyBadge.setVisibility(View.GONE);
        metaRow.addView(dirtyBadge, UiKit.lpWrap(this, 8, 0, 0, 0));
        root.addView(metaRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        noteTv = UiKit.text(this, "", 11.5f, p.textSecondary, UiKit.SANS);
        noteTv.setBackground(UiKit.roundRect(this, p.surfaceMuted, 10f));
        noteTv.setPadding(dp(12), dp(7), dp(12), dp(7));
        noteTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.setMargins(dp(14), 0, dp(14), dp(8));
        root.addView(noteTv, nlp);

        editor = new EditText(this);
        editor.setBackground(UiKit.roundRectStroke(this, p.surface, p.stroke, 1f, 14f));
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextSize(12.5f);
        editor.setTextColor(p.textPrimary);
        editor.setHintTextColor(p.textTertiary);
        editor.setLineSpacing(dp(2.5f), 1f);
        editor.setPadding(dp(12), dp(10), dp(12), dp(10));
        editor.setVerticalScrollBarEnabled(true);
        editor.setHorizontallyScrolling(!wrapLines);
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (loading || currentPath == null) return;
                String cur = normalizeLf(s != null ? s.toString() : "");
                setDirty(!cur.equals(loadedText));
            }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        elp.setMargins(dp(14), 0, dp(14), dp(8));
        root.addView(editor, elp);

        View div = new View(this);
        div.setBackgroundColor(p.divider);
        root.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(dp(14), dp(8), dp(14), dp(10));

        saveBtn = UiKit.text(this, "保存", 14f, p.textPrimary, UiKit.SANS_MED);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinimumHeight(dp(42));
        saveBtn.setBackground(UiKit.rippleRound(this, p.surfaceMuted, p.surfacePressed, 14f));
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setOnClickListener(v -> {
            if (currentPath == null) return;
            if (!dirty) {
                Toast.makeText(this, "没有未保存的修改", Toast.LENGTH_SHORT).show();
                return;
            }
            saveCurrent(true);
        });
        bottomBar.addView(saveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!syncKey.isEmpty()) {
            syncBtn = UiKit.text(this, "同步更新源", 14f, Color.WHITE, UiKit.SANS_MED);
            syncBtn.setGravity(Gravity.CENTER);
            syncBtn.setMinimumHeight(dp(42));
            syncBtn.setBackground(UiKit.rippleRound(this, p.accent, p.accentPressed, 14f));
            syncBtn.setClickable(true);
            syncBtn.setFocusable(true);
            syncBtn.setOnClickListener(v -> saveAndSync());
            LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sblp.setMarginStart(dp(10));
            bottomBar.addView(syncBtn, sblp);
        }
        root.addView(bottomBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        String normInit = MirrorLogic.normalizeGuestPath(initialPath);
        if (!normInit.isEmpty()) {
            ensureTab(normInit);
            openFile(normInit);
        } else if (!tabs.isEmpty()) {
            openFile(tabs.get(0).path);
        } else {
            renderChips();
            editor.setEnabled(false);
            editor.setHint("点击上方「+ 其他」输入实例内文件路径（如 /etc/pacman.conf）");
            updateMeta();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        WaylandServer.setForeground(this, true);
        if (InstanceStore.find(this, instanceId) == null) { finish(); return; }
        updateMeta();
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        unregisterBackCallback();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!dirty && UiKit.isDark(this) != p.dark) recreate();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        confirmDiscard(super::onBackPressed);
    }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null) return;
        OnBackInvokedCallback cb = () -> confirmDiscard(this::finish);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        backCb = cb;
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb == null) return;
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb);
        backCb = null;
    }

    private void renderChips() {
        chipRow.removeAllViews();
        for (int i = 0; i < tabs.size(); i++) {
            MirrorLogic.ConfigFileSpec spec = tabs.get(i);
            boolean sel = spec.path.equals(currentPath);
            TextView tv = UiKit.text(this, spec.label, 12.5f,
                sel ? p.accentText : p.textSecondary, sel ? UiKit.SANS_BOLD : UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(12), dp(7), dp(12), dp(7));
            tv.setBackground(sel
                ? UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 999f)
                : UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 999f));
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setOnClickListener(v -> {
                if (!spec.path.equals(currentPath)) confirmDiscard(() -> openFile(spec.path));
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.setMarginStart(dp(8));
            chipRow.addView(tv, lp);
        }
        TextView other = UiKit.text(this, "+ 其他", 12.5f, p.textSecondary, UiKit.SANS_MED);
        other.setGravity(Gravity.CENTER);
        other.setPadding(dp(12), dp(7), dp(12), dp(7));
        other.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 999f));
        other.setClickable(true);
        other.setFocusable(true);
        other.setOnClickListener(v -> confirmDiscard(this::promptOpenPath));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (!tabs.isEmpty()) olp.setMarginStart(dp(8));
        chipRow.addView(other, olp);
    }

    private void ensureTab(String normPath) {
        for (MirrorLogic.ConfigFileSpec s : tabs) {
            if (s.path.equals(normPath)) return;
        }
        tabs.add(new MirrorLogic.ConfigFileSpec(MirrorLogic.baseName(normPath), normPath));
    }

    private void showMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "打开其他路径...");
        if (currentPath != null) pm.getMenu().add(0, 2, 1, "重新加载");
        pm.getMenu().add(0, 3, 2, (wrapLines ? "✓ " : "") + "自动换行");
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) confirmDiscard(this::promptOpenPath);
            else if (id == 2 && currentPath != null) confirmDiscard(() -> openFile(currentPath));
            else if (id == 3) {
                wrapLines = !wrapLines;
                editor.setHorizontallyScrolling(!wrapLines);
            }
            return true;
        });
        pm.show();
    }

    private void promptOpenPath() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTypeface(Typeface.MONOSPACE);
        et.setTextSize(13.5f);
        et.setHint("/etc/pacman.d/mirrorlist");
        if (currentPath != null) {
            et.setText(currentPath);
            et.setSelection(currentPath.length());
        }
        box.addView(et);
        TextView tip = UiKit.text(this, "请输入实例内的绝对路径（如 /etc/locale.gen、/root/.bashrc）；仅允许编辑文本文件（≤ 512 KB）。",
            11.5f, p.textTertiary, UiKit.SANS);
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);
        new AlertDialog.Builder(this)
            .setTitle("打开其他文件")
            .setView(box)
            .setPositiveButton("打开", (d, w) -> {
                String norm = MirrorLogic.normalizeGuestPath(et.getText().toString());
                if (norm.isEmpty()) {
                    Toast.makeText(this, "路径无效", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (openFile(norm)) {
                    ensureTab(norm);
                    renderChips();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private boolean openFile(String normPath) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return false;
        try {
            File target = resolveSafeForRead(inst.rootfsDir(), normPath);
            String text;
            boolean exists;
            if (target == null) {
                text = "";
                exists = false;
            } else {
                text = readUtf8Text(target);
                exists = true;
            }
            currentPath = normPath;
            loadedText = text;
            fileExists = exists;
            loading = true;
            editor.setEnabled(true);
            editor.setHint(exists ? "" : "文件尚不存在，输入内容并点「保存」将自动创建");
            editor.setText(text);
            loading = false;
            setDirty(false);
            renderChips();
            updateMeta();
            return true;
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开：" + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private boolean saveCurrent(boolean showToast) {
        if (currentPath == null) return false;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return false;
        String cur = normalizeLf(editor.getText() != null ? editor.getText().toString() : "");
        String toWrite = cur;
        boolean turnedOffArchCn = false;
        if ("/etc/pacman.conf".equals(currentPath) && inst.archlinuxcn) {
            String expected = MirrorLogic.buildPacmanManagedBlock(Distro.effectiveMirror(this, inst), true);
            if (!MirrorLogic.hasExactManagedBlock(cur, expected)) {
                toWrite = MirrorLogic.stripManagedMarkers(cur);
                turnedOffArchCn = true;
            }
        }
        try {
            File target = resolveSafeForWrite(inst.rootfsDir(), currentPath);
            writeAtomicUtf8(target, toWrite);
        } catch (Throwable t) {
            Toast.makeText(this, "保存失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }

        boolean instChanged = false;
        boolean switchedManual = false;
        if (turnedOffArchCn) {
            inst.archlinuxcn = false;
            instChanged = true;
        }
        if (MirrorLogic.isManagedMirrorPath(inst.distroId, currentPath) && !Distro.isManualMirror(this, inst)) {
            inst.mirrorId = MirrorLogic.MIRROR_MANUAL;
            instChanged = true;
            switchedManual = true;
        }
        if (instChanged) InstanceStore.save(this);

        fileExists = true;
        loadedText = toWrite;
        if (!toWrite.equals(cur)) {
            int pos = Math.min(Math.max(0, editor.getSelectionStart()), toWrite.length());
            loading = true;
            editor.setText(toWrite);
            editor.setSelection(pos);
            loading = false;
        }
        setDirty(false);
        updateMeta();
        if (showToast) {
            String msg = "已保存 " + MirrorLogic.baseName(currentPath);
            if (switchedManual) msg += "（已将此实例镜像源切为「手动维护」）";
            else if (turnedOffArchCn) msg += "（已关闭 [archlinuxcn] 托管开关以保留你的修改）";
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
        return true;
    }

    private void saveAndSync() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null || syncKey.isEmpty()) return;
        if (currentPath != null && dirty && !saveCurrent(false)) return;
        PackagesActivity.launchSyncSources(this, InstanceStore.find(this, instanceId), syncKey, null);
    }

    private void setDirty(boolean d) {
        dirty = d;
        if (dirtyBadge != null) dirtyBadge.setVisibility(d ? View.VISIBLE : View.GONE);
        if (syncBtn != null) syncBtn.setText(d ? "保存并更新源" : "同步更新源");
        if (d) registerBackCallback();
        else unregisterBackCallback();
    }

    private void updateMeta() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (currentPath == null) {
            pathTv.setText("未打开文件");
            noteTv.setVisibility(View.GONE);
            return;
        }
        pathTv.setText(fileExists ? currentPath : (currentPath + "  ·  新建"));
        String note = "";
        if (inst != null && MirrorLogic.isManagedMirrorPath(inst.distroId, currentPath)
                && !Distro.isManualMirror(this, inst)) {
            note = "当前由「镜像源」自动管理；保存后此实例将自动切换为「手动维护」，避免下次启动被覆盖。";
        } else if (inst != null && "/etc/pacman.conf".equals(currentPath)) {
            note = inst.archlinuxcn
                ? "编辑或删除 # LGD-REPOS-BEGIN/END 区块时会自动关闭 [archlinuxcn] 托管开关以保留你的修改。启动时会保留 DisableSandbox 并注释 DownloadUser / CheckSpace。"
                : "启动时会保留 DisableSandbox 并注释 DownloadUser / CheckSpace（lkernel 兼容所需），其余内容均可自由编辑。";
        }
        if (note.isEmpty()) {
            noteTv.setVisibility(View.GONE);
        } else {
            noteTv.setText(note);
            noteTv.setVisibility(View.VISIBLE);
        }
    }

    private void confirmDiscard(Runnable next) {
        if (!dirty) { next.run(); return; }
        new AlertDialog.Builder(this)
            .setTitle("有未保存的修改")
            .setMessage("是否放弃对 " + MirrorLogic.baseName(currentPath) + " 的修改？")
            .setPositiveButton("保存并继续", (d, w) -> { if (saveCurrent(true)) next.run(); })
            .setNeutralButton("放弃", (d, w) -> next.run())
            .setNegativeButton("取消", null)
            .show();
    }

    private static boolean isInsideRoot(String canonPath, String canonRoot) {
        return canonPath.equals(canonRoot) || canonPath.startsWith(canonRoot + "/");
    }

    private static File resolveSafeForRead(File rootfs, String normPath) throws IOException {
        File target = AppCatalog.resolveGuestPath(rootfs, normPath);
        if (target == null || target.equals(rootfs)) throw new IOException("路径超出实例目录范围");
        StructStat st;
        try {
            st = Os.lstat(target.getPath());
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return null;
            throw new IOException(e.getMessage(), e);
        }
        if (OsConstants.S_ISDIR(st.st_mode)) throw new IOException("这是一个目录，无法作为文本编辑");
        if (OsConstants.S_ISLNK(st.st_mode)) throw new IOException("不支持打开无法解析的符号链接");
        if (!OsConstants.S_ISREG(st.st_mode)) throw new IOException("不支持编辑特殊文件");
        if (st.st_size > MAX_FILE_BYTES) throw new IOException("文件超过 512 KB，暂不支持在此编辑");
        String canonRoot = rootfs.getCanonicalPath();
        if (!target.getCanonicalPath().startsWith(canonRoot + "/")) throw new IOException("路径超出实例目录范围");
        return target;
    }

    private static File resolveSafeForWrite(File rootfs, String normPath) throws IOException {
        File target = AppCatalog.resolveGuestPath(rootfs, normPath);
        if (target == null || target.equals(rootfs)) throw new IOException("路径超出实例目录范围");
        String canonRoot = rootfs.getCanonicalPath();
        File parent = target.getParentFile();
        if (parent == null) throw new IOException("无效目标目录");
        File anc = parent;
        while (anc != null && !anc.exists()) anc = anc.getParentFile();
        if (anc == null || !isInsideRoot(anc.getCanonicalPath(), canonRoot)) {
            throw new IOException("路径超出实例目录范围");
        }
        if (!parent.exists() && !parent.mkdirs()) throw new IOException("无法创建父目录");
        if (!isInsideRoot(parent.getCanonicalPath(), canonRoot)) throw new IOException("路径超出实例目录范围");
        try {
            StructStat st = Os.lstat(target.getPath());
            if (OsConstants.S_ISLNK(st.st_mode) || OsConstants.S_ISDIR(st.st_mode) || !OsConstants.S_ISREG(st.st_mode)) {
                throw new IOException("目标不是普通文件，已拒绝写入");
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw new IOException(e.getMessage(), e);
        }
        if (!target.getCanonicalPath().startsWith(canonRoot + "/")) throw new IOException("路径超出实例目录范围");
        return target;
    }

    private static String readUtf8Text(File f) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] == 0) throw new IOException("检测到二进制文件，暂不支持在此编辑");
                }
                if (out.size() + n > MAX_FILE_BYTES) throw new IOException("文件超过 512 KB，暂不支持在此编辑");
                out.write(buf, 0, n);
            }
        }
        return normalizeLf(new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    private static void writeAtomicUtf8(File target, String content) throws IOException {
        int mode = 0644;
        try {
            mode = (Os.lstat(target.getPath()).st_mode & 0777) | 0600;
        } catch (ErrnoException ignored) {}
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".lgd.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            try { Os.chmod(tmp.getPath(), mode); } catch (Throwable ignored) {}
            if (!tmp.renameTo(target)) throw new IOException("替换目标文件失败");
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static String normalizeLf(String s) {
        return s.indexOf('\r') >= 0 ? s.replace("\r\n", "\n").replace("\r", "\n") : s;
    }

    private static boolean isGuestFile(File rootfs, String vp) {
        File f = AppCatalog.resolveGuestPath(rootfs, vp);
        return f != null && f.isFile();
    }

    private static boolean isGuestDir(File rootfs, String vp) {
        File f = AppCatalog.resolveGuestPath(rootfs, vp);
        return f != null && f.isDirectory();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
