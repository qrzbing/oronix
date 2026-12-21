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
    private int i18nVer;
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
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);
        page = UiKit.subPageScaffold(this, p, I18n.t(S.ssh_title),
            I18n.t(S.ssh_subtitle), false);

        ImageView importBtn = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, I18n.t(S.ssh_import_priv));
        importBtn.setOnClickListener(v -> showImportDialog());
        ImageView addBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.ssh_new_key));
        addBtn.setOnClickListener(v -> showCreateDialog());
        page.rightActions.addView(importBtn);
        page.rightActions.addView(addBtn, UiKit.lpWrap(this, 2, 0, 0, 0));

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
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
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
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

        LinearLayout newBtn = UiKit.tonalButton(this, I18n.t(S.ssh_new_key), R.drawable.ic_add,
            p.accent, p.dark ? 0xFF0E1013 : Color.WHITE, p.accentPressed);
        newBtn.setOnClickListener(v -> showCreateDialog());
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(newBtn, nlp);

        LinearLayout impBtn = UiKit.tonalButton(this, I18n.t(S.ssh_import_priv), R.drawable.ic_download,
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
        notice.addView(UiKit.text(this, I18n.t(S.ssh_security_notice), 12f, p.textSecondary, UiKit.SANS));
        page.col.addView(notice, UiKit.lpMatchWrap(this, 12, 0));

        page.col.addView(UiKit.sectionHeader(this, p, keys.isEmpty() ? I18n.t(S.ssh_sec_list) : I18n.t(S.ssh_sec_list_count, keys.size())));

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

            TextView et = UiKit.text(this, I18n.t(S.ssh_empty_title), 16f, p.textPrimary, UiKit.SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(12), 0, dp(4));
            empty.addView(et);

            TextView es = UiKit.text(this, I18n.t(S.ssh_empty_sub),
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
            top.addView(UiKit.pill(this, I18n.t(S.ssh_badge_encrypted), p.greenPill, p.greenPillText, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        } else {
            top.addView(UiKit.pill(this, I18n.t(S.ssh_badge_no_passphrase), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }

        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.mirror_actions));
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
            ? k.fingerprint : I18n.t(S.ssh_priv_only_fp);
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
            LinearLayout copyPub = UiKit.tonalButton(this, I18n.t(S.ssh_copy_pub), R.drawable.ic_copy,
                p.accentSoft, p.accentText, p.accentPressed);
            copyPub.setMinimumHeight(dp(34));
            copyPub.setPadding(dp(12), dp(6), dp(14), dp(6));
            copyPub.setOnClickListener(v -> copyPublicKey(k));
            rowBtns.addView(copyPub);
        }
        LinearLayout editBtn = UiKit.tonalButton(this, I18n.t(S.common_edit), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        editBtn.setMinimumHeight(dp(34));
        editBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        editBtn.setOnClickListener(v -> showEditDialog(k));
        rowBtns.addView(editBtn, hasPub ? UiKit.lpWrap(this, 8, 0, 0, 0) : UiKit.lpWrap(this, 0, 0, 0, 0));

        LinearLayout delBtn = UiKit.tonalButton(this, I18n.t(S.common_delete), 0, p.dangerSoft, p.danger, p.surfacePressed);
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
            pm.getMenu().add(0, 1, 0, I18n.t(S.ssh_copy_pub));
            pm.getMenu().add(0, 2, 1, I18n.t(S.ssh_view_pub));
        }
        pm.getMenu().add(0, 3, 2, I18n.t(S.ssh_edit_name_host));
        pm.getMenu().add(0, 4, 3, I18n.t(S.ssh_delete_key));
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
            Toast.makeText(this, I18n.t(S.ssh_no_pub_key), Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("SSH Public Key", k.publicKey));
            Toast.makeText(this, I18n.t(S.ssh_copied_pub, k.name), Toast.LENGTH_SHORT).show();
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
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.ssh_pub_dialog_title, k.name), sv);
        sd.addAction(I18n.t(S.common_close), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.ssh_copy_pub), p.accentSoft, p.accentText, p.accentPressed, () -> {
            copyPublicKey(k);
            sd.dismiss();
        });
        sd.show();
    }

    /* ======================== Create Key Dialog ======================== */

    private void showCreateDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.ssh_field_name), I18n.t(S.ssh_field_name_create_hint), "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        TextView algLbl = UiKit.text(this, I18n.t(S.ssh_field_alg), 12.5f, p.textSecondary, UiKit.SANS_MED);
        algLbl.setPadding(dp(2), 0, dp(2), dp(6));
        body.addView(algLbl);

        final String[] algs = { SshKeyLogic.ALG_ED25519, SshKeyLogic.ALG_RSA_4096, SshKeyLogic.ALG_RSA_2048 };
        final String[] titles = { I18n.t(S.ssh_alg_ed25519), "RSA 4096", "RSA 2048" };
        final String[] subs = {
            I18n.t(S.ssh_alg_ed25519_sub),
            I18n.t(S.ssh_alg_rsa4096_sub),
            I18n.t(S.ssh_alg_rsa2048_sub)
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

        UiKit.InputField commentField = UiKit.inputField(this, p, I18n.t(S.ssh_label_comment), "oronix", "oronix", false);
        body.addView(commentField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, I18n.t(S.ssh_field_host_opt), I18n.t(S.ssh_field_host_hint), "", false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 12));

        TextView warn = UiKit.text(this, I18n.t(S.ssh_create_warn), 12f, p.danger, UiKit.SANS_MED);
        warn.setBackground(UiKit.roundRect(this, p.dangerSoft, 12f));
        warn.setPadding(dp(12), dp(9), dp(12), dp(9));
        body.addView(warn, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.ssh_create_title), sv);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.ssh_generate), p.accentSoft, p.accentText, p.accentPressed, () -> {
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
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.ssh_generating_title),
            I18n.t(SshKeyLogic.ALG_RSA_4096.equals(alg) ? S.ssh_generating_rsa4096 : S.ssh_generating_msg), null);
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
                    Toast.makeText(this, I18n.t(S.ssh_generated, created.name), Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, I18n.t(S.ssh_generate_failed), msg, I18n.t(S.common_ok), false, null);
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

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.ssh_field_name), I18n.t(S.ssh_field_name_import_hint), "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        LinearLayout pickRow = new LinearLayout(this);
        pickRow.setOrientation(LinearLayout.HORIZONTAL);
        pickRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout pickPriv = UiKit.tonalButton(this, I18n.t(S.ssh_pick_priv), R.drawable.ic_download,
            p.accentSoft, p.accentText, p.accentPressed);
        pickPriv.setMinimumHeight(dp(36));
        pickPriv.setPadding(dp(10), dp(6), dp(12), dp(6));
        pickPriv.setOnClickListener(v -> openFilePicker(REQ_PICK_PRIV));
        pickRow.addView(pickPriv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout pickPub = UiKit.tonalButton(this, I18n.t(S.ssh_pick_pub), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        pickPub.setMinimumHeight(dp(36));
        pickPub.setPadding(dp(10), dp(6), dp(10), dp(6));
        pickPub.setOnClickListener(v -> openFilePicker(REQ_PICK_PUB));
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ppLp.setMarginStart(dp(8));
        pickRow.addView(pickPub, ppLp);
        body.addView(pickRow, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField pemField = UiKit.inputField(this, p, I18n.t(S.ssh_field_pem),
            "-----BEGIN OPENSSH PRIVATE KEY-----\n...", "", true);
        pemField.setMonospace();
        pemField.edit.setMinLines(4);
        pemField.edit.setMaxLines(7);
        pemField.edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        body.addView(pemField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField pubField = UiKit.inputField(this, p, I18n.t(S.ssh_field_pub),
            I18n.t(S.ssh_field_pub_hint), "", false);
        pubField.setMonospace();
        pubField.edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        body.addView(pubField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, I18n.t(S.ssh_field_host_opt),
            I18n.t(S.ssh_field_host_hint), "", false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 10));

        TextView tip = UiKit.text(this, I18n.t(S.ssh_import_tip), 12f, p.textSecondary, UiKit.SANS);
        tip.setBackground(UiKit.roundRect(this, p.bg, 12f));
        tip.setPadding(dp(12), dp(8), dp(12), dp(8));
        body.addView(tip, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.ssh_import_title), sv);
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

        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.common_import), p.accentSoft, p.accentText, p.accentPressed, () -> {
            pemField.setError(null);
            pubField.setError(null);
            String pem = pemField.getText();
            String pub = pubField.getTrimmed();
            if (pem.trim().isEmpty()) {
                pemField.setError(I18n.t(S.ssh_err_import_empty));
                return;
            }
            try {
                SshKeyStore.SshKeyMeta saved = SshKeyStore.importPrivateKey(
                    getApplicationContext(), nameField.getTrimmed(), pem, pub, hostField.getTrimmed());
                pemField.setText("");
                sd.dismiss();
                render();
                Toast.makeText(this, I18n.t(S.ssh_imported, saved.name), Toast.LENGTH_SHORT).show();
            } catch (IllegalArgumentException e) {
                String msg = e.getMessage() != null ? e.getMessage() : I18n.t(S.ssh_err_priv_invalid);
                if (e instanceof SshKeyLogic.PublicKeyFormatException) {
                    pubField.setError(msg);
                } else {
                    pemField.setError(msg);
                }
            } catch (IOException e) {
                pemField.setError(I18n.t(S.ssh_err_save, e.getMessage()));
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
            Toast.makeText(this, I18n.t(S.ssh_err_picker), Toast.LENGTH_LONG).show();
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
            Toast.makeText(this, I18n.t(S.ssh_err_read_file, t.getMessage()), Toast.LENGTH_LONG).show();
        }
    }

    private String readUriUtf8(Uri uri, int maxBytes) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException(I18n.t(S.ssh_err_open_file));
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) throw new IOException(I18n.t(S.ssh_err_file_too_large));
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

        UiKit.InputField nameField = UiKit.inputField(this, p, I18n.t(S.ssh_field_name), I18n.t(S.ssh_field_name_edit_hint), k.name, false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField hostField = UiKit.inputField(this, p, I18n.t(S.ssh_field_host),
            I18n.t(S.ssh_field_host_hint), "*".equals(k.hostPattern) ? "" : k.hostPattern, false);
        hostField.setMonospace();
        body.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 6));

        TextView hint = UiKit.text(this, I18n.t(S.ssh_edit_host_hint),
            12f, p.textTertiary, UiKit.SANS);
        hint.setPadding(dp(2), 0, dp(2), 0);
        body.addView(hint);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.ssh_edit_title), body);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.common_save), p.accentSoft, p.accentText, p.accentPressed, () -> {
            String newName = nameField.getTrimmed();
            if (newName.isEmpty()) {
                nameField.setError(I18n.t(S.ssh_err_name_empty));
                return;
            }
            try {
                SshKeyStore.updateMeta(getApplicationContext(), k.id, newName, hostField.getTrimmed());
                sd.dismiss();
                render();
                Toast.makeText(this, I18n.t(S.ssh_updated), Toast.LENGTH_SHORT).show();
            } catch (IOException e) {
                nameField.setError(I18n.t(S.ssh_err_save, e.getMessage()));
            }
        });
        sd.show();
    }

    private void confirmDelete(SshKeyStore.SshKeyMeta k) {
        int refs = SshKeyStore.countInstancesUsingKey(this, k.id);
        String msg = refs > 0
            ? I18n.p(S.ssh_del_msg_refs_one, S.ssh_del_msg_refs_other, refs, k.name, refs)
            : I18n.t(S.ssh_del_msg_norefs, k.name);
        UiKit.styledConfirmDialog(this, p, I18n.t(S.ssh_del_title), msg, I18n.t(S.common_delete), true, () -> {
            try {
                SshKeyStore.delete(getApplicationContext(), k.id);
                render();
                Toast.makeText(this, I18n.t(S.ssh_deleted, k.name), Toast.LENGTH_SHORT).show();
            } catch (IOException e) {
                Toast.makeText(this, I18n.t(S.ssh_err_delete, e.getMessage()), Toast.LENGTH_LONG).show();
            }
        });
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
