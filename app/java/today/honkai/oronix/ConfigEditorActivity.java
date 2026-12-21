package today.honkai.oronix;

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

/** Direct text editor for an instance's Nix config files (nix.conf, nix.local.conf, flake.nix, etc.). */
public final class ConfigEditorActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_PATH = "path";
    private static final int MAX_FILE_BYTES = 512 * 1024;

    private UiKit.Palette p;
    private int i18nVer;
    private String instanceId;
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

    static void open(Activity act, String instId, String path) {
        Intent i = new Intent(act, ConfigEditorActivity.class);
        i.putExtra(EXTRA_INSTANCE_ID, instId);
        if (path != null && !path.isEmpty()) i.putExtra(EXTRA_PATH, path);
        act.startActivity(i);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : "";
        String initialPath = getIntent() != null ? getIntent().getStringExtra(EXTRA_PATH) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        tabs.addAll(MirrorLogic.defaultConfigFiles());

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
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
        back.setOnClickListener(v -> confirmDiscard(this::finish));
        topBar.addView(back);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.text(this, I18n.t(S.cfg_title), 17f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(title);
        TextView sub = UiKit.text(this, inst.name, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(sub);
        titleBox.addView(title);
        titleBox.addView(sub);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(6));
        tlp.setMarginEnd(dp(4));
        topBar.addView(titleBox, tlp);

        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, I18n.t(S.cfg_more));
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
        dirtyBadge = UiKit.pill(this, I18n.t(S.cfg_unsaved_badge), p.accentSoft, p.accentText, 0, 22, 11f, 999f);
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

        saveBtn = UiKit.text(this, I18n.t(S.common_save), 14f, Color.WHITE, UiKit.SANS_MED);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinimumHeight(dp(42));
        saveBtn.setBackground(UiKit.rippleRound(this, p.accent, p.accentPressed, 14f));
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setOnClickListener(v -> {
            if (currentPath == null) return;
            if (!dirty) {
                Toast.makeText(this, I18n.t(S.cfg_no_changes), Toast.LENGTH_SHORT).show();
                return;
            }
            saveCurrent(true);
        });
        bottomBar.addView(saveBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
            editor.setHint(I18n.t(S.cfg_empty_hint));
            updateMeta();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!dirty && (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer)) {
            recreate();
            return;
        }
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
        if (!dirty && (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer)) recreate();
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
        TextView other = UiKit.text(this, I18n.t(S.cfg_chip_other), 12.5f, p.textSecondary, UiKit.SANS_MED);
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
        pm.getMenu().add(0, 1, 0, I18n.t(S.cfg_menu_open_other));
        if (currentPath != null) pm.getMenu().add(0, 2, 1, I18n.t(S.cfg_menu_reload));
        pm.getMenu().add(0, 3, 2, (wrapLines ? "✓ " : "") + I18n.t(S.cfg_menu_wrap));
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
        et.setHint("/etc/nix/nix.local.conf");
        if (currentPath != null) {
            et.setText(currentPath);
            et.setSelection(currentPath.length());
        }
        box.addView(et);
        TextView tip = UiKit.text(this, I18n.t(S.cfg_open_tip),
            11.5f, p.textTertiary, UiKit.SANS);
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);
        new AlertDialog.Builder(this)
            .setTitle(I18n.t(S.cfg_open_title))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_open), (d, w) -> {
                String norm = MirrorLogic.normalizeGuestPath(et.getText().toString());
                if (norm.isEmpty()) {
                    Toast.makeText(this, I18n.t(S.cfg_err_invalid_path), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (openFile(norm)) {
                    ensureTab(norm);
                    renderChips();
                }
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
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
            editor.setHint(exists ? "" : I18n.t(S.cfg_new_file_hint));
            editor.setText(text);
            loading = false;
            setDirty(false);
            renderChips();
            updateMeta();
            return true;
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.cfg_err_open, t.getMessage()), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private boolean saveCurrent(boolean showToast) {
        if (currentPath == null) return false;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return false;
        String cur = normalizeLf(editor.getText() != null ? editor.getText().toString() : "");
        try {
            File target = resolveSafeForWrite(inst.rootfsDir(), currentPath);
            writeAtomicUtf8(target, cur);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.cfg_err_save, t.getMessage()), Toast.LENGTH_LONG).show();
            return false;
        }

        boolean switchedManual = false;
        if (MirrorLogic.isManagedMirrorPath(currentPath) && !Distro.isManualMirror(this, inst)) {
            inst.mirrorId = MirrorLogic.MIRROR_MANUAL;
            InstanceStore.save(this);
            switchedManual = true;
        }

        fileExists = true;
        loadedText = cur;
        setDirty(false);
        updateMeta();
        if (showToast) {
            String base = MirrorLogic.baseName(currentPath);
            String msg = switchedManual ? I18n.t(S.cfg_saved_manual, base) : I18n.t(S.cfg_saved, base);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
        return true;
    }

    private void setDirty(boolean d) {
        dirty = d;
        if (dirtyBadge != null) dirtyBadge.setVisibility(d ? View.VISIBLE : View.GONE);
        if (d) registerBackCallback();
        else unregisterBackCallback();
    }

    private void updateMeta() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (currentPath == null) {
            pathTv.setText(I18n.t(S.cfg_no_file));
            noteTv.setVisibility(View.GONE);
            return;
        }
        pathTv.setText(fileExists ? currentPath : I18n.t(S.cfg_path_new, currentPath));
        String note = "";
        if (inst != null && MirrorLogic.isManagedMirrorPath(currentPath)
                && !Distro.isManualMirror(this, inst)) {
            note = I18n.t(S.cfg_note_managed);
        } else if (MirrorLogic.NIX_LOCAL_CONF_PATH.equals(currentPath)) {
            note = I18n.t(S.cfg_note_nix_local);
        } else if (MirrorLogic.FLAKE_NIX_PATH.equals(currentPath)) {
            note = I18n.t(S.cfg_note_flake);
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
            .setTitle(I18n.t(S.cfg_discard_title))
            .setMessage(I18n.t(S.cfg_discard_msg, MirrorLogic.baseName(currentPath)))
            .setPositiveButton(I18n.t(S.cfg_save_continue), (d, w) -> { if (saveCurrent(true)) next.run(); })
            .setNeutralButton(I18n.t(S.cfg_discard), (d, w) -> next.run())
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static boolean isInsideRoot(String canonPath, String canonRoot) {
        return canonPath.equals(canonRoot) || canonPath.startsWith(canonRoot + "/");
    }

    private static File resolveSafeForRead(File rootfs, String normPath) throws IOException {
        File target = AppCatalog.resolveGuestPath(rootfs, normPath);
        if (target == null || target.equals(rootfs)) throw new IOException(I18n.t(S.cfg_err_outside_root));
        StructStat st;
        try {
            st = Os.lstat(target.getPath());
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return null;
            throw new IOException(e.getMessage(), e);
        }
        if (OsConstants.S_ISDIR(st.st_mode)) throw new IOException(I18n.t(S.cfg_err_is_dir));
        if (OsConstants.S_ISLNK(st.st_mode)) throw new IOException(I18n.t(S.cfg_err_symlink));
        if (!OsConstants.S_ISREG(st.st_mode)) throw new IOException(I18n.t(S.cfg_err_special_file));
        if (st.st_size > MAX_FILE_BYTES) throw new IOException(I18n.t(S.cfg_err_too_large));
        String canonRoot = rootfs.getCanonicalPath();
        if (!target.getCanonicalPath().startsWith(canonRoot + "/")) throw new IOException(I18n.t(S.cfg_err_outside_root));
        return target;
    }

    private static File resolveSafeForWrite(File rootfs, String normPath) throws IOException {
        File target = AppCatalog.resolveGuestPath(rootfs, normPath);
        if (target == null || target.equals(rootfs)) throw new IOException(I18n.t(S.cfg_err_outside_root));
        String canonRoot = rootfs.getCanonicalPath();
        File parent = target.getParentFile();
        if (parent == null) throw new IOException(I18n.t(S.cfg_err_invalid_dir));
        File anc = parent;
        while (anc != null && !anc.exists()) anc = anc.getParentFile();
        if (anc == null || !isInsideRoot(anc.getCanonicalPath(), canonRoot)) {
            throw new IOException(I18n.t(S.cfg_err_outside_root));
        }
        if (!parent.exists() && !parent.mkdirs()) throw new IOException(I18n.t(S.cfg_err_mkdir));
        if (!isInsideRoot(parent.getCanonicalPath(), canonRoot)) throw new IOException(I18n.t(S.cfg_err_outside_root));
        try {
            StructStat st = Os.lstat(target.getPath());
            if (OsConstants.S_ISLNK(st.st_mode) || OsConstants.S_ISDIR(st.st_mode) || !OsConstants.S_ISREG(st.st_mode)) {
                throw new IOException(I18n.t(S.cfg_err_not_regular));
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw new IOException(e.getMessage(), e);
        }
        if (!target.getCanonicalPath().startsWith(canonRoot + "/")) throw new IOException(I18n.t(S.cfg_err_outside_root));
        return target;
    }

    private static String readUtf8Text(File f) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] == 0) throw new IOException(I18n.t(S.cfg_err_binary));
                }
                if (out.size() + n > MAX_FILE_BYTES) throw new IOException(I18n.t(S.cfg_err_too_large));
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
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".oronix.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            try { Os.chmod(tmp.getPath(), mode); } catch (Throwable ignored) {}
            if (!tmp.renameTo(target)) throw new IOException(I18n.t(S.cfg_err_replace));
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static String normalizeLf(String s) {
        return s.indexOf('\r') >= 0 ? s.replace("\r\n", "\n").replace("\r", "\n") : s;
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
