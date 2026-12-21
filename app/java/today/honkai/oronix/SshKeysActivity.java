package today.honkai.oronix;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Global SSH key management page (generate Ed25519/RSA, import OpenSSH/PEM, copy public key). */
public final class SshKeysActivity extends Activity {
    private static final int REQ_PICK_PRIV = 320;
    private static final int REQ_PICK_PUB = 321;
    private static final int MAX_PICK_BYTES = 256 * 1024;

    private UiKit.Palette p;
    private UiKit.SubPage page;
    private UiKit.ProgressDialog activeProgress;

    /* Active import dialog references so SAF file picker can populate them directly */
    private UiKit.StyledDialog activeImportDialog;
    private UiKit.InputField importNameField;
    private UiKit.InputField importPemField;
    private UiKit.InputField importPubField;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        page = UiKit.subPageScaffold(this, p, "SSH 密钥",
            "管理全局 SSH 密钥库并按需注入各实例的 ~/.ssh/", false);

        ImageView importBtn = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, "导入私钥");
        importBtn.setOnClickListener(v -> showImportDialog());
        ImageView addBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "新建密钥");
        addBtn.setOnClickListener(v -> showCreateDialog());
        page.rightActions.addView(importBtn);
        page.rightActions.addView(addBtn, UiKit.lpWrap(this, 2, 0, 0, 0));

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        render();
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
        if (activeImportDialog != null && activeImportDialog.isShowing()) activeImportDialog.dismiss();
        clearImportRefs();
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
    }

    private void render() {
        page.col.removeAllViews();
        List<SshKeyStore.SshKeyMeta> keys = SshKeyStore.list(this);

        /* Top action bar */
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout newBtn = UiKit.tonalButton(this, "新建密钥", R.drawable.ic_add,
            p.accent, p.dark ? 0xFF0E1013 : Color.WHITE, p.accentPressed);
        newBtn.setOnClickListener(v -> showCreateDialog());
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(newBtn, nlp);

        LinearLayout impBtn = UiKit.tonalButton(this, "导入私钥", R.drawable.ic_download,
            p.surface, p.textPrimary, p.surfacePressed);
        impBtn.setOnClickListener(v -> showImportDialog());
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.setMarginStart(dp(10));
        actions.addView(impBtn, ilp);
        page.col.addView(actions, UiKit.lpMatchWrap(this, 4, 0));

        /* Security notice */
        LinearLayout notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.VERTICAL);
        notice.setBackground(UiKit.roundRect(this, p.surface, 16f));
        notice.setPadding(dp(14), dp(12), dp(14), dp(12));
        notice.addView(UiKit.text(this,
            "新建密钥默认无口令保护，私钥仅以 0600 权限保存在本应用私有目录（已排除云备份与换机迁移）。"
                + "请勿将敏感密钥注入不信任或启用无沙盒浏览器的实例；外部带口令的 OpenSSH 私钥可直接导入并原样保存。",
            12f, p.textSecondary, UiKit.SANS));
        page.col.addView(notice, UiKit.lpMatchWrap(this, 12, 0));

        page.col.addView(UiKit.sectionHeader(this, p, keys.isEmpty() ? "密钥列表" : ("密钥列表 · " + keys.size())));

        if (keys.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(UiKit.roundRect(this, p.surface, 20f));
            empty.setPadding(dp(24), dp(34), dp(24), dp(30));

            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_key);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(dp(38), dp(38)));

            TextView et = UiKit.text(this, "暂无 SSH 密钥", 16f, p.textPrimary, UiKit.SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(12), 0, dp(4));
            empty.addView(et);

            TextView es = UiKit.text(this, "支持本地生成 Ed25519 / RSA 密钥，或导入外部 OpenSSH（含带口令）私钥。",
                13f, p.textSecondary, UiKit.SANS);
            es.setGravity(Gravity.CENTER);
            empty.addView(es);

            page.col.addView(empty, UiKit.lpMatchWrap(this, 0, 0));
            return;
        }

        LinearLayout listCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) listCard.addView(UiKit.hairline(this, p, 18));
            listCard.addView(buildKeyRow(keys.get(i)));
        }
        page.col.addView(listCard, UiKit.lpMatchWrap(this, 0, 0));
    }

    private View buildKeyRow(SshKeyStore.SshKeyMeta k) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(14), dp(12), dp(14));

        /* Row 1: name + pills + overflow */
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = UiKit.text(this, k.name, 15.5f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(nameTv);
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nLp.setMarginEnd(dp(8));
        top.addView(nameTv, nLp);

        top.addView(UiKit.pill(this, SshKeyLogic.algorithmBadge(k.algorithm),
            p.accentSoft, p.accentText, 0, 22, 11f, 999f));

        if (k.encrypted) {
            top.addView(UiKit.pill(this, "已加密", p.greenPill, p.greenPillText, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        } else {
            top.addView(UiKit.pill(this, "无口令", p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }

        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, "操作");
        more.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        more.setPadding(dp(7), dp(7), dp(7), dp(7));
        more.setOnClickListener(v -> showKeyMenu(v, k));
        top.addView(more, UiKit.lpWrap(this, 4, 0, 0, 0));
        box.addView(top);

        /* Row 2: Host tag & comment */
        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.HORIZONTAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.addView(UiKit.pill(this, "Host: " + k.hostPattern, p.bg, p.textSecondary, 0, 22, 11f, 8f));
        if (k.comment != null && !k.comment.isEmpty()) {
            TextView cmtTv = UiKit.text(this, k.comment, 12f, p.textTertiary, UiKit.SANS);
            UiKit.ellipsizeSingle(cmtTv);
            meta.addView(cmtTv, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        box.addView(meta, UiKit.lpMatchWrap(this, 6, 0));

        /* Row 3: SHA-256 fingerprint */
        String fpText = (k.fingerprint != null && !k.fingerprint.isEmpty())
            ? k.fingerprint : "仅私钥（未附带 .pub 公钥）";
        TextView fpTv = UiKit.text(this, fpText, 12f, p.textSecondary, Typeface.MONOSPACE);
        UiKit.ellipsizeSingle(fpTv);
        fpTv.setPadding(dp(2), dp(6), dp(4), 0);
        box.addView(fpTv);

        /* Row 4: Actions (public key copy ONLY; never copy private key) */
        LinearLayout rowBtns = new LinearLayout(this);
        rowBtns.setOrientation(LinearLayout.HORIZONTAL);
        rowBtns.setGravity(Gravity.CENTER_VERTICAL);
        boolean hasPub = k.publicKey != null && !k.publicKey.isEmpty();
        if (hasPub) {
            LinearLayout copyPub = UiKit.tonalButton(this, "复制公钥", R.drawable.ic_copy,
                p.accentSoft, p.accentText, p.accentPressed);
            copyPub.setMinimumHeight(dp(34));
            copyPub.setPadding(dp(12), dp(6), dp(14), dp(6));
            copyPub.setOnClickListener(v -> copyPublicKey(k));
            rowBtns.addView(copyPub);
        }
        LinearLayout editBtn = UiKit.tonalButton(this, "编辑", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        editBtn.setMinimumHeight(dp(34));
        editBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        editBtn.setOnClickListener(v -> showEditDialog(k));
        rowBtns.addView(editBtn, hasPub ? UiKit.lpWrap(this, 8, 0, 0, 0) : UiKit.lpWrap(this, 0, 0, 0, 0));

        LinearLayout delBtn = UiKit.tonalButton(this, "删除", 0, p.dangerSoft, p.danger, p.surfacePressed);
        delBtn.setMinimumHeight(dp(34));
        delBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        delBtn.setOnClickListener(v -> confirmDelete(k));
        rowBtns.addView(delBtn, UiKit.lpWrap(this, 8, 0, 0, 0));

        box.addView(rowBtns, UiKit.lpMatchWrap(this, 10, 0));
        return box;
    }

    private void showKeyMenu(View anchor, SshKeyStore.SshKeyMeta k) {
        PopupMenu pm = new PopupMenu(this, anchor);
        if (k.publicKey != null && !k.publicKey.isEmpty()) {
            pm.getMenu().add(0, 1, 0, "复制公钥");
            pm.getMenu().add(0, 2, 1, "查看公钥");
        }
        pm.getMenu().add(0, 3, 2, "编辑名称与 Host");
        pm.getMenu().add(0, 4, 3, "删除密钥");
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) copyPublicKey(k);
            else if (id == 2) showPublicKeyDialog(k);
            else if (id == 3) showEditDialog(k);
            else if (id == 4) confirmDelete(k);
            return true;
        });
        pm.show();
    }

    private void copyPublicKey(SshKeyStore.SshKeyMeta k) {
        if (k.publicKey == null || k.publicKey.isEmpty()) {
            Toast.makeText(this, "此条目未包含公钥", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("SSH Public Key", k.publicKey));
            Toast.makeText(this, "已复制公钥：" + k.name, Toast.LENGTH_SHORT).show();
        }
    }

    private void showPublicKeyDialog(SshKeyStore.SshKeyMeta k) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView fp = UiKit.text(this, k.fingerprint, 12f, p.textSecondary, Typeface.MONOSPACE);
        fp.setPadding(dp(2), 0, dp(2), dp(8));
        body.addView(fp);

        TextView pub = UiKit.text(this, k.publicKey, 12f, p.textPrimary, Typeface.MONOSPACE);
        pub.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 12f));
        pub.setPadding(dp(12), dp(10), dp(12), dp(10));
        pub.setTextIsSelectable(true);
        body.addView(pub, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.55f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, k.name + " 公钥", sv);
        sd.addAction("关闭", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("复制公钥", p.accentSoft, p.accentText, p.accentPressed, () -> {
            copyPublicKey(k);
            sd.dismiss();
        });
        sd.show();
    }

    /* ======================== Create Key Dialog ======================== */

    private void showCreateDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, "密钥名称", "例如 GitHub / 个人开发（留空自动命名）", "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        TextView algLbl = UiKit.text(this, "密钥算法", 12.5f, p.textSecondary, UiKit.SANS_MED);
        algLbl.setPadding(dp(2), 0, dp(2), dp(6));
        body.addView(algLbl);

        final String[] algs = { SshKeyLogic.ALG_ED25519, SshKeyLogic.ALG_RSA_4096, SshKeyLogic.ALG_RSA_2048 };
        final String[] titles = { "Ed25519（推荐）", "RSA 4096", "RSA 2048" };
        final String[] subs = {
            "256 位现代椭圆曲线，体积小、速度快且安全性高",
            "高兼容性传统算法（生成需数秒）",
            "兼容旧服务器（生成较快）"
        };
        final int[] selectedAlg = { 0 };
        LinearLayout algCard = new LinearLayout(this);
        algCard.setOrientation(LinearLayout.VERTICAL);
        algCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        UiKit.clipRounded(algCard, dp(14));
        Runnable[] renderAlgs = new Runnable[1];
        renderAlgs[0] = () -> {
            algCard.removeAllViews();
            for (int i = 0; i < algs.length; i++) {
                final int idx = i;
                if (i > 0) algCard.addView(UiKit.hairline(this, p, 14));
                algCard.addView(UiKit.optionRow(this, p, titles[i], subs[i], selectedAlg[0] == i, () -> {
                    if (selectedAlg[0] != idx) {
                        selectedAlg[0] = idx;
                        renderAlgs[0].run();
                    }
                }));
            }
        };
        renderAlgs[0].run();
        body.addView(algCard, UiKit.lpMatchWrap(this, 0, 12));

        UiKit.InputField commentField = UiKit.inputField(this, p, "注释（可选）", "oronix", "oronix", false);
        body.addView(commentField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, "Host 匹配模式（可选）", "留空默认 *，如 github.com", "", false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 12));

        TextView warn = UiKit.text(this,
            "风险提示：新建密钥默认无口令保护；请勿注入到不信任或启用无沙盒浏览器的实例。",
            12f, p.danger, UiKit.SANS_MED);
        warn.setBackground(UiKit.roundRect(this, p.dangerSoft, 12f));
        warn.setPadding(dp(12), dp(9), dp(12), dp(9));
        body.addView(warn, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "新建 SSH 密钥", sv);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("生成", p.accentSoft, p.accentText, p.accentPressed, () -> {
            String name = nameField.getTrimmed();
            String alg = algs[selectedAlg[0]];
            String comment = commentField.getTrimmed();
            String host = hostField.getTrimmed();
            sd.dismiss();
            runGenerateKey(name, alg, comment, host);
        });
        sd.show();
    }

    private void runGenerateKey(String name, String alg, String comment, String host) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, "正在生成 SSH 密钥",
            SshKeyLogic.ALG_RSA_4096.equals(alg) ? "正在生成 RSA 4096 密钥，请稍候..." : "正在生成密钥...", null);
        activeProgress = pd;
        Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                SshKeyStore.SshKeyMeta created = SshKeyStore.createGenerated(app, name, alg, comment, host);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    render();
                    Toast.makeText(this, "已生成密钥：" + created.name, Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, "生成密钥失败", msg, "确定", false, null);
                    }
                });
            }
        }, "SshKeyGen");
        t.setDaemon(true);
        t.start();
    }

    /* ======================== Import Private Key Dialog ======================== */

    private void showImportDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, "密钥名称", "留空则自动命名", "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        LinearLayout pickRow = new LinearLayout(this);
        pickRow.setOrientation(LinearLayout.HORIZONTAL);
        pickRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout pickPriv = UiKit.tonalButton(this, "选择私钥文件", R.drawable.ic_download,
            p.accentSoft, p.accentText, p.accentPressed);
        pickPriv.setMinimumHeight(dp(36));
        pickPriv.setPadding(dp(12), dp(6), dp(14), dp(6));
        pickPriv.setOnClickListener(v -> openFilePicker(REQ_PICK_PRIV));
        pickRow.addView(pickPriv);

        LinearLayout pickPub = UiKit.tonalButton(this, "选择 .pub（可选）", 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        pickPub.setMinimumHeight(dp(36));
        pickPub.setPadding(dp(12), dp(6), dp(12), dp(6));
        pickPub.setOnClickListener(v -> openFilePicker(REQ_PICK_PUB));
        pickRow.addView(pickPub, UiKit.lpWrap(this, 8, 0, 0, 0));
        body.addView(pickRow, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField pemField = UiKit.inputField(this, p, "私钥内容（支持带口令的 OpenSSH 私钥）",
            "-----BEGIN OPENSSH PRIVATE KEY-----\n...", "", true);
        pemField.setMonospace();
        pemField.edit.setMinLines(4);
        pemField.edit.setMaxLines(7);
        pemField.edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        body.addView(pemField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField pubField = UiKit.inputField(this, p, "对应 .pub 公钥（可选）",
            "OpenSSH 私钥会自动提取；传统加密 PEM 可选填", "", false);
        pubField.setMonospace();
        pubField.edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        body.addView(pubField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, "Host 匹配模式（可选）",
            "留空默认 *，如 github.com", "", false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 10));

        TextView tip = UiKit.text(this,
            "导入外部加密 OpenSSH 私钥无需输入口令：Oronix 会校验格式并提取明文公钥与指纹，私钥字节将原样 0600 保存。",
            12f, p.textSecondary, UiKit.SANS);
        tip.setBackground(UiKit.roundRect(this, p.bg, 12f));
        tip.setPadding(dp(12), dp(8), dp(12), dp(8));
        body.addView(tip, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "导入 OpenSSH 私钥", sv);
        Window dw = sd.dialog.getWindow();
        if (dw != null) dw.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setActivitySecureFlag(true);

        activeImportDialog = sd;
        importNameField = nameField;
        importPemField = pemField;
        importPubField = pubField;
        sd.dialog.setOnDismissListener(d -> {
            if (importPemField != null) importPemField.setText("");
            clearImportRefs();
            setActivitySecureFlag(false);
        });

        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("导入", p.accentSoft, p.accentText, p.accentPressed, () -> {
            pemField.setError(null);
            pubField.setError(null);
            String pem = pemField.getText();
            String pub = pubField.getTrimmed();
            if (pem.trim().isEmpty()) {
                pemField.setError("请选择文件或粘贴私钥内容");
                return;
            }
            try {
                SshKeyStore.SshKeyMeta saved = SshKeyStore.importPrivateKey(
                    getApplicationContext(), nameField.getTrimmed(), pem, pub, hostField.getTrimmed());
                pemField.setText("");
                sd.dismiss();
                render();
                Toast.makeText(this, "已导入密钥：" + saved.name, Toast.LENGTH_SHORT).show();
            } catch (IllegalArgumentException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "私钥格式无效";
                if (msg.contains(".pub") || msg.startsWith("公钥")) {
                    pubField.setError(msg);
                } else {
                    pemField.setError(msg);
                }
            } catch (IOException e) {
                pemField.setError("保存失败：" + e.getMessage());
            }
        });
        sd.show();
    }

    private void clearImportRefs() {
        activeImportDialog = null;
        importNameField = null;
        importPemField = null;
        importPubField = null;
    }

    private void setActivitySecureFlag(boolean secure) {
        Window w = getWindow();
        if (w == null) return;
        if (secure) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else w.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    @SuppressWarnings("deprecation")
    private void openFilePicker(int reqCode) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, reqCode);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if ((req != REQ_PICK_PRIV && req != REQ_PICK_PUB) || res != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        try {
            String text = readUriUtf8(uri, MAX_PICK_BYTES);
            if (req == REQ_PICK_PRIV && importPemField != null) {
                importPemField.setText(text);
                importPemField.setError(null);
                if (importNameField != null && importNameField.getTrimmed().isEmpty()) {
                    String dn = queryDisplayName(uri);
                    if (!dn.isEmpty()) importNameField.setText(stripKeyExtension(dn));
                }
            } else if (req == REQ_PICK_PUB && importPubField != null) {
                importPubField.setText(text.trim());
                importPubField.setError(null);
            }
        } catch (Throwable t) {
            Toast.makeText(this, "读取文件失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private String readUriUtf8(Uri uri, int maxBytes) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开所选文件");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) throw new IOException("文件超过 256 KB，请确认选择的是密钥文本文件");
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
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

    private static String stripKeyExtension(String filename) {
        String s = filename;
        if (s.endsWith(".pem") || s.endsWith(".key") || s.endsWith(".pub")) {
            s = s.substring(0, s.length() - 4);
        }
        return s.trim();
    }

    /* ======================== Edit & Delete ======================== */

    private void showEditDialog(SshKeyStore.SshKeyMeta k) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, "密钥名称", "输入显示名称", k.name, false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, "Host 匹配模式",
            "留空默认 *，如 github.com", "*".equals(k.hostPattern) ? "" : k.hostPattern, false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 6));

        TextView hint = UiKit.text(this, "修改 Host 模式后将自动更新已关联实例的 ~/.ssh/config 托管块。",
            12f, p.textTertiary, UiKit.SANS);
        hint.setPadding(dp(2), 0, dp(2), 0);
        body.addView(hint);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "编辑 SSH 密钥", body);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("保存", p.accentSoft, p.accentText, p.accentPressed, () -> {
            String newName = nameField.getTrimmed();
            if (newName.isEmpty()) {
                nameField.setError("名称不能为空");
                return;
            }
            try {
                SshKeyStore.updateMeta(getApplicationContext(), k.id, newName, hostField.getTrimmed());
                sd.dismiss();
                render();
                Toast.makeText(this, "已更新 SSH 密钥", Toast.LENGTH_SHORT).show();
            } catch (IOException e) {
                nameField.setError("保存失败：" + e.getMessage());
            }
        });
        sd.show();
    }

    private void confirmDelete(SshKeyStore.SshKeyMeta k) {
        int refs = SshKeyStore.countInstancesUsingKey(this, k.id);
        String msg = refs > 0
            ? ("确定永久删除密钥「" + k.name + "」？将同时从 " + refs + " 个已关联实例的 ~/.ssh/ 与托管配置中移除。")
            : ("确定永久删除密钥「" + k.name + "」？删除后无法恢复。");
        UiKit.styledConfirmDialog(this, p, "删除 SSH 密钥", msg, "删除", true, () -> {
            try {
                SshKeyStore.delete(getApplicationContext(), k.id);
                render();
                Toast.makeText(this, "已删除密钥：" + k.name, Toast.LENGTH_SHORT).show();
            } catch (IOException e) {
                Toast.makeText(this, "删除失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
