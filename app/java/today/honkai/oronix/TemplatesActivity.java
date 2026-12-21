package today.honkai.oronix;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Dedicated sub-page for browsing, editing, importing, syncing, exporting, and applying install templates. */
public final class TemplatesActivity extends Activity {
    private static final int REQ_IMPORT_SAF = 501;
    private static final int REQ_EXPORT_SAF = 502;

    private UiKit.Palette p;
    private UiKit.SubPage page;
    private TemplateLogic.TemplateSpec pendingExportSpec;
    private Distro.CancelToken activeCancel;
    private UiKit.ProgressDialog activeProgress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);

        page = UiKit.subPageScaffold(this, p, "安装模板",
            "声明式软件包与实例配置预设，支持本地编辑、安全导出与只读远程同步", false);

        ImageView importBtn = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, "导入模板");
        importBtn.setOnClickListener(v -> showImportChooser());
        ImageView addBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "新建模板");
        addBtn.setOnClickListener(v -> showEditDialog(null));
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
        if (activeCancel != null) activeCancel.cancel();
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
    }

    private void render() {
        page.col.removeAllViews();

        /* Top quick action buttons */
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout newBtn = UiKit.tonalButton(this, "新建模板", R.drawable.ic_add,
            p.accentSoft, p.accentText, p.accentPressed);
        newBtn.setOnClickListener(v -> showEditDialog(null));
        LinearLayout impBtn = UiKit.tonalButton(this, "导入模板", R.drawable.ic_download,
            p.surface, p.textPrimary, p.surfacePressed);
        impBtn.setOnClickListener(v -> showImportChooser());

        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.setMarginStart(dp(10));
        quickRow.addView(newBtn, b1);
        quickRow.addView(impBtn, b2);
        page.col.addView(quickRow, UiKit.lpMatchWrap(this, 4, 4));

        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        List<TemplateLogic.TemplateSpec> builtins = new ArrayList<>();
        List<TemplateLogic.TemplateSpec> locals = new ArrayList<>();
        List<TemplateLogic.TemplateSpec> remotes = new ArrayList<>();
        for (TemplateLogic.TemplateSpec s : all) {
            if (s.builtin) builtins.add(s);
            else if (s.isRemote()) remotes.add(s);
            else locals.add(s);
        }

        /* 1. Built-in templates */
        page.col.addView(UiKit.sectionHeader(this, p, "内置模板 · " + builtins.size()));
        LinearLayout builtCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < builtins.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            builtCard.addView(buildTemplateRow(builtins.get(i)));
        }
        page.col.addView(builtCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2. Local custom templates */
        page.col.addView(UiKit.sectionHeader(this, p,
            locals.isEmpty() ? "本地模板" : ("本地模板 · " + locals.size())));
        LinearLayout localCard = UiKit.groupedCard(this, p);
        if (locals.isEmpty()) {
            localCard.addView(UiKit.settingsRow(this, p, "暂无本地自定义模板",
                "可新建模板、复制内置模板，或在实例详情页点击「导出为模板」",
                UiKit.chevron(this, p), v -> showEditDialog(null)));
        } else {
            for (int i = 0; i < locals.size(); i++) {
                if (i > 0) localCard.addView(UiKit.hairline(this, p, 18));
                localCard.addView(buildTemplateRow(locals.get(i)));
            }
        }
        page.col.addView(localCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Remote templates */
        page.col.addView(UiKit.sectionHeader(this, p,
            remotes.isEmpty() ? "远程模板" : ("远程模板 · " + remotes.size())));
        LinearLayout remoteCard = UiKit.groupedCard(this, p);
        if (remotes.isEmpty()) {
            remoteCard.addView(UiKit.settingsRow(this, p, "从远程 URL 或 Git 仓库导入",
                "支持单文件 JSON 及 GitHub / GitLab / Gitea 仓库只读归档（0 实例可用）",
                UiKit.chevron(this, p), v -> showRemoteImportDialog()));
        } else {
            for (int i = 0; i < remotes.size(); i++) {
                if (i > 0) remoteCard.addView(UiKit.hairline(this, p, 18));
                remoteCard.addView(buildTemplateRow(remotes.get(i)));
            }
        }
        page.col.addView(remoteCard, UiKit.lpMatchWrap(this, 0, 0));

        TextView note = UiKit.text(this,
            "模板为纯声明式 JSON（schemaVersion: 1），不包含任意执行脚本，也不会覆写 /etc/oronix/flake/flake.nix。"
                + "模板库保存在宿主私有目录中；如需 Git 版本管理，可将模板导出写入实例 ~/.config/oronix/template.json 后在终端提交推送。",
            12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(14), dp(4), dp(8));
        page.col.addView(note);
    }

    private View buildTemplateRow(TemplateLogic.TemplateSpec spec) {
        StringBuilder sub = new StringBuilder();
        sub.append(formatPackageSummary(spec));
        if (spec.isRemote()) {
            sub.append('\n').append(shortenUrl(spec.remoteUrl));
            if (spec.updatedAtMs > 0) sub.append(" · 同步于 ").append(formatTime(spec.updatedAtMs));
        } else if (!spec.description.isEmpty()) {
            sub.append('\n').append(spec.description);
        }

        View trailing;
        if (spec.isRemote()) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.CENTER_VERTICAL);
            ImageView syncBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.accentText, "同步更新");
            syncBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
            syncBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
            syncBtn.setOnClickListener(v -> syncRemote(spec));
            box.addView(syncBtn);
            box.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 2, 0, 0, 0));
            trailing = box;
        } else {
            trailing = UiKit.chevron(this, p);
        }

        return UiKit.settingsRow(this, p, spec.name, sub.toString(), trailing, v -> showTemplateDetail(spec));
    }

    /* ======================== TEMPLATE DETAIL & ACTIONS ======================== */

    private void showTemplateDetail(TemplateLogic.TemplateSpec spec) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        /* Source & meta badges */
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        String srcLabel = spec.builtin ? "内置模板" : (spec.isRemote() ? "远程模板" : "本地模板");
        metaRow.addView(UiKit.pill(this, srcLabel, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        metaRow.addView(UiKit.pill(this, spec.packages.size() + " 个包", p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
            UiKit.lpWrap(this, 6, 0, 0, 0));
        if (!spec.author.isEmpty()) {
            metaRow.addView(UiKit.pill(this, spec.author, p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        body.addView(metaRow);

        if (!spec.description.isEmpty()) {
            TextView desc = UiKit.text(this, spec.description, 13.5f, p.textSecondary, UiKit.SANS);
            desc.setPadding(dp(2), dp(10), dp(2), 0);
            body.addView(desc);
        }

        if (spec.isRemote()) {
            String remoteInfo = "来源：" + spec.remoteUrl
                + (!spec.remoteEntryPath.isEmpty() ? ("\n归档路径：" + spec.remoteEntryPath) : "")
                + (spec.updatedAtMs > 0 ? ("\n上次同步：" + formatTime(spec.updatedAtMs)) : "");
            TextView rtv = UiKit.text(this, remoteInfo, 11.5f, p.textTertiary, Typeface.MONOSPACE);
            rtv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            rtv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(rtv, UiKit.lpMatchWrap(this, 10, 0));
        }

        /* Package list */
        TextView pkgHdr = UiKit.text(this, "软件包清单", 12.5f, p.textSecondary, UiKit.SANS_MED);
        pkgHdr.setPadding(dp(2), dp(12), dp(2), dp(6));
        body.addView(pkgHdr);
        if (spec.packages.isEmpty()) {
            TextView emptyPkg = UiKit.text(this, "无额外安装包（仅纯 Nix 图形底座）", 12.5f, p.textTertiary, UiKit.SANS);
            emptyPkg.setBackground(UiKit.roundRect(this, p.bg, 10f));
            emptyPkg.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(emptyPkg, UiKit.lpMatchWrap(this, 0, 0));
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spec.packages.size(); i++) {
                TemplateLogic.TemplatePkg pkg = spec.packages.get(i);
                if (i > 0) sb.append('\n');
                sb.append("• ");
                if (!NixStoreLogic.DEFAULT_SOURCE_ID.equals(pkg.sourceId)) {
                    sb.append(pkg.sourceId).append('#');
                }
                sb.append(pkg.attr);
                if (pkg.allowUnfree) sb.append(" [unfree]");
                if (!pkg.systems.isEmpty()) sb.append(" [").append(String.join(",", pkg.systems)).append(']');
            }
            TextView ptv = UiKit.text(this, sb.toString(), 12f, p.textPrimary, Typeface.MONOSPACE);
            ptv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            ptv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(ptv, UiKit.lpMatchWrap(this, 0, 0));
        }

        if (!spec.sources.isEmpty() || !spec.extraCaches.isEmpty()) {
            TextView sh = UiKit.text(this, "自定义软件源与缓存", 12.5f, p.textSecondary, UiKit.SANS_MED);
            sh.setPadding(dp(2), dp(10), dp(2), dp(6));
            body.addView(sh);
            StringBuilder sb = new StringBuilder();
            for (TemplateLogic.TemplateSource s : spec.sources) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("源 ").append(s.id).append(" -> ").append(s.flakeUrl);
            }
            for (TemplateLogic.TemplateCache c : spec.extraCaches) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("缓存 ").append(c.url).append('\n').append("  公钥: ").append(c.publicKey);
            }
            TextView stv = UiKit.text(this, sb.toString(), 11.5f, p.textSecondary, Typeface.MONOSPACE);
            stv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            stv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(stv, UiKit.lpMatchWrap(this, 0, 0));
        }

        String settingsDesc = describeAllSettings(spec);
        if (!settingsDesc.isEmpty()) {
            TextView cfgHdr = UiKit.text(this, "实例参数与覆写", 12.5f, p.textSecondary, UiKit.SANS_MED);
            cfgHdr.setPadding(dp(2), dp(10), dp(2), dp(6));
            body.addView(cfgHdr);
            TextView ctv = UiKit.text(this, settingsDesc, 12.5f, p.textSecondary, UiKit.SANS);
            ctv.setBackground(UiKit.roundRect(this, p.bg, 10f));
            ctv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(ctv, UiKit.lpMatchWrap(this, 0, 0));
        }

        /* Action menu card */
        LinearLayout actions = UiKit.groupedCard(this, p);
        actions.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        boolean firstAct = true;

        if (spec.hasAnythingToApply()) {
            actions.addView(UiKit.settingsRow(this, p, "应用到已有实例",
                "增量安装缺失软件包并按需合入配置（绝不卸载已有软件）",
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    pickInstanceAndApply(spec);
                }));
            firstAct = false;
        }
        if (spec.isRemote()) {
            if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, "立即同步远程更新",
                "检查远程 ETag / Last-Modified 并更新本地副本",
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    syncRemote(spec);
                }));
            firstAct = false;
        }
        if (!spec.builtin && !spec.isRemote()) {
            if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
            actions.addView(UiKit.settingsRow(this, p, "编辑模板",
                "修改名称、描述、软件包清单与实例基础参数",
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    showEditDialog(spec);
                }));
            firstAct = false;
        }
        if (!firstAct) actions.addView(UiKit.hairline(this, p, 16));
        actions.addView(UiKit.settingsRow(this, p, "复制为自定义模板",
            spec.builtin ? "基于内置预设创建可自由编辑的本地副本" : "复制一份可独立修改的本地模板",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                promptDuplicate(spec);
            }));

        actions.addView(UiKit.hairline(this, p, 16));
        actions.addView(UiKit.settingsRow(this, p, "导出模板",
            "保存到文件 (SAF)、分享 JSON 文本，或写入实例 ~/.config/oronix/template.json",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showExportChooser(spec);
            }));

        if (!spec.builtin) {
            actions.addView(UiKit.hairline(this, p, 16));
            LinearLayout delRow = UiKit.settingsRow(this, p, "删除模板",
                "仅移除此模板定义，不影响已创建的实例与已装软件", null, v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    UiKit.styledConfirmDialog(this, p, "删除模板「" + spec.name + "」？",
                        "删除后无法撤销，但不会影响已创建的实例。",
                        "删除", true, () -> {
                            TemplateStore.delete(this, spec.id);
                            Toast.makeText(this, "已删除模板", Toast.LENGTH_SHORT).show();
                            render();
                        });
                });
            ((TextView) ((LinearLayout) delRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            actions.addView(delRow);
        }

        body.addView(actions, UiKit.lpMatchWrap(this, 14, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.64f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, spec.name, sv);
        dlgRef[0] = sd;
        sd.addAction("关闭", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void pickInstanceAndApply(TemplateLogic.TemplateSpec spec) {
        List<Instance> instances = InstanceStore.list(this);
        if (instances.isEmpty()) {
            Toast.makeText(this, "暂无可用实例，请先在主页创建实例", Toast.LENGTH_LONG).show();
            return;
        }
        if (instances.size() == 1) {
            TemplateApplyHelper.apply(this, p, instances.get(0), spec, false, null);
            return;
        }
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < instances.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            Instance inst = instances.get(i);
            card.addView(UiKit.settingsRow(this, p, inst.name,
                inst.id + " · " + inst.effectiveHome(), UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    TemplateApplyHelper.apply(this, p, inst, spec, false, null);
                }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.5f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "选择目标实例", sv);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void promptDuplicate(TemplateLogic.TemplateSpec src) {
        UiKit.InputField nameField = UiKit.inputField(this, p, "新模板名称", "输入自定义名称",
            src.name + " 副本", false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "复制为自定义模板", nameField.root);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("创建副本", p.accentSoft, p.accentText, p.accentPressed, () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError("请输入模板名称");
                return;
            }
            try {
                TemplateStore.duplicate(this, src, name);
                sd.dismiss();
                Toast.makeText(this, "已创建本地模板「" + name + "」", Toast.LENGTH_SHORT).show();
                render();
            } catch (Throwable t) {
                nameField.setError(t.getMessage());
            }
        });
        sd.show();
    }

    /* ======================== CREATE / EDIT LOCAL TEMPLATE ======================== */

    private void showEditDialog(TemplateLogic.TemplateSpec editing) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(this, p, "模板名称", "例如：KDE 办公环境",
            editing != null ? editing.name : "", false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField descField = UiKit.inputField(this, p, "描述（可选）", "简要说明模板用途",
            editing != null ? editing.description : "", false);
        body.addView(descField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField authorField = UiKit.inputField(this, p, "作者（可选）", "例如：你的昵称",
            editing != null ? editing.author : "", false);
        body.addView(authorField.root, UiKit.lpMatchWrap(this, 0, 10));

        StringBuilder pkgInit = new StringBuilder();
        Map<String, TemplateLogic.TemplatePkg> existingPkgMap = new HashMap<>();
        if (editing != null) {
            for (TemplateLogic.TemplatePkg pk : editing.packages) {
                existingPkgMap.put(pk.sourceId + "#" + pk.attr, pk);
                if (pkgInit.length() > 0) pkgInit.append('\n');
                if (!NixStoreLogic.DEFAULT_SOURCE_ID.equals(pk.sourceId)) pkgInit.append(pk.sourceId).append('#');
                pkgInit.append(pk.attr);
                if (pk.allowUnfree) pkgInit.append(" [unfree]");
            }
        }
        UiKit.InputField pkgsField = UiKit.inputField(this, p, "软件包列表（每行一个 Nix 属性名）",
            "kdePackages.dolphin\nripgrep\nqrzbing-nur-packages#wechat [unfree]",
            pkgInit.toString(), true);
        pkgsField.setMonospace();
        body.addView(pkgsField.root, UiKit.lpMatchWrap(this, 0, 4));

        TextView pkgHint = UiKit.text(this,
            "格式：attr 或 sourceId#attr（默认 nixos-unstable）；行尾加 [unfree] 表示非自由软件；# 开头为注释。",
            11.5f, p.textTertiary, UiKit.SANS);
        pkgHint.setPadding(dp(2), 0, dp(2), dp(10));
        body.addView(pkgHint);

        UiKit.InputField langField = UiKit.inputField(this, p, "语言环境 LANG（可选）",
            "例如 zh_CN.UTF-8（留空继承）", editing != null ? editing.lang : "", false);
        langField.setMonospace();
        body.addView(langField.root, UiKit.lpMatchWrap(this, 0, 10));

        UiKit.InputField userField = UiKit.inputField(this, p, "建议用户名（可选，仅新建实例参考）",
            "留空不指定，填 root 建议 fake-root",
            editing == null ? "" : (Boolean.TRUE.equals(editing.fakeRoot) ? "root" : editing.username), false);
        userField.setMonospace();
        body.addView(userField.root, UiKit.lpMatchWrap(this, 0, 10));

        final Boolean[] zinkVal = { editing != null ? editing.zink : null };
        final Boolean[] glycinVal = { editing != null ? editing.compatGlycin : null };
        final Boolean[] sandboxVal = { editing != null ? editing.compatSandbox : null };

        LinearLayout togglesCard = UiKit.groupedCard(this, p);
        togglesCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        Runnable[] rebuildToggles = new Runnable[1];
        rebuildToggles[0] = () -> {
            togglesCard.removeAllViews();
            String[] triLabels = { "继承", "开", "关" };
            togglesCard.addView(UiKit.segmentedRow(this, p, "Zink 加速", triLabels, triIdx(zinkVal[0]), idx -> {
                zinkVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
            togglesCard.addView(UiKit.hairline(this, p, 14));
            togglesCard.addView(UiKit.segmentedRow(this, p, "禁用 Glycin 沙盒", triLabels, triIdx(glycinVal[0]), idx -> {
                glycinVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
            togglesCard.addView(UiKit.hairline(this, p, 14));
            togglesCard.addView(UiKit.segmentedRow(this, p, "禁用浏览器沙盒", triLabels, triIdx(sandboxVal[0]), idx -> {
                sandboxVal[0] = idxToTri(idx);
                rebuildToggles[0].run();
            }));
        };
        rebuildToggles[0].run();
        body.addView(togglesCard, UiKit.lpMatchWrap(this, 0, 4));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, editing != null ? "编辑模板" : "新建模板", sv);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("保存", p.accentSoft, p.accentText, p.accentPressed, () -> {
            String name = nameField.getTrimmed();
            if (name.isEmpty()) {
                nameField.setError("请输入模板名称");
                return;
            }
            String langRaw = langField.getTrimmed();
            String lang = DesktopLogic.sanitizeLang(langRaw);
            if (!langRaw.isEmpty() && lang.isEmpty()) {
                langField.setError("LANG 格式无效（例如 zh_CN.UTF-8）");
                return;
            }
            String userRaw = userField.getTrimmed();
            Boolean fakeRoot = null;
            String username = "";
            if ("root".equalsIgnoreCase(userRaw)) {
                fakeRoot = Boolean.TRUE;
            } else if (!userRaw.isEmpty()) {
                String cleanU = DesktopLogic.sanitizeUsername(userRaw);
                if (cleanU.isEmpty()) {
                    userField.setError("用户名格式无效或为系统保留名");
                    return;
                }
                fakeRoot = Boolean.FALSE;
                username = cleanU;
            }

            List<TemplateLogic.TemplatePkg> parsedPkgs = new ArrayList<>();
            java.util.Set<String> seenPkgs = new java.util.HashSet<>();
            String rawPkgs = pkgsField.getText();
            for (String rawLine : rawPkgs.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                boolean unfree = false;
                if (line.endsWith("[unfree]")) {
                    unfree = true;
                    line = line.substring(0, line.length() - 8).trim();
                }
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                String attr = line;
                int hash = line.indexOf('#');
                if (hash > 0 && hash + 1 < line.length()) {
                    sid = line.substring(0, hash).trim();
                    attr = line.substring(hash + 1).trim();
                }
                if (!NixStoreLogic.isValidSourceId(sid)) {
                    pkgsField.setError("无效软件源 ID：" + sid);
                    return;
                }
                TemplateLogic.TemplatePkg prev = existingPkgMap.get(sid + "#" + NixStoreLogic.stripSystemAttrPrefix(attr));
                TemplateLogic.TemplatePkg pkg = new TemplateLogic.TemplatePkg(
                    sid, attr, unfree, prev != null && prev.allowLocalBuild, prev != null ? prev.systems : null);
                if (!pkg.isValid()) {
                    pkgsField.setError("无效包属性名：" + attr);
                    return;
                }
                if (seenPkgs.add(pkg.sourceId + "#" + pkg.attr)) parsedPkgs.add(pkg);
            }

            TemplateLogic.TemplateSpec next = new TemplateLogic.TemplateSpec();
            next.id = editing != null ? editing.id : TemplateStore.uniqueId(this, name);
            next.name = name;
            next.description = descField.getTrimmed();
            next.author = authorField.getTrimmed();
            next.updatedAtMs = System.currentTimeMillis();
            next.packages.addAll(parsedPkgs);
            if (editing != null) {
                next.sources.addAll(editing.sources);
                next.extraCaches.addAll(editing.extraCaches);
                next.shell = editing.shell;
                next.scale120 = editing.scale120;
                next.appOverrides.putAll(editing.appOverrides);
                next.customApps.addAll(editing.customApps);
            }
            next.lang = lang;
            next.fakeRoot = fakeRoot;
            next.username = username;
            next.zink = zinkVal[0];
            next.compatGlycin = glycinVal[0];
            next.compatSandbox = sandboxVal[0];

            try {
                TemplateStore.save(this, next);
                sd.dismiss();
                Toast.makeText(this, "已保存模板「" + next.name + "」", Toast.LENGTH_SHORT).show();
                render();
            } catch (Throwable t) {
                Toast.makeText(this, "保存失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        sd.show();
    }

    private static int triIdx(Boolean v) {
        return v == null ? 0 : (v ? 1 : 2);
    }

    private static Boolean idxToTri(int idx) {
        if (idx == 1) return Boolean.TRUE;
        if (idx == 2) return Boolean.FALSE;
        return null;
    }

    /* ======================== IMPORT & REMOTE SYNC ======================== */

    private void showImportChooser() {
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        card.addView(UiKit.settingsRow(this, p, "从远程 URL / Git 仓库导入",
            "单文件 JSON 链接，或 GitHub / GitLab / Gitea 仓库（只读归档，支持一键同步）",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showRemoteImportDialog();
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, "从本地 JSON 文件导入",
            "使用系统文件选择器导入 .json 模板文件",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openImportFilePicker();
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, "粘贴 JSON 文本导入",
            "直接粘贴纯声明式模板 JSON（schemaVersion: 1）",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showPasteJsonDialog();
            }));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "导入安装模板", card);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void showRemoteImportDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField urlField = UiKit.inputField(this, p, "远程地址",
            "https://github.com/owner/repo 或 https://.../template.json", "", false);
        urlField.setMonospace();
        box.addView(urlField.root, UiKit.lpMatchWrap(this, 0, 8));

        String proxy = Distro.getProxy(this);
        String gh = Distro.getGithubMirror(this);
        TextView tip = UiKit.text(this,
            "使用宿主纯 Java HTTP 拉取（0 实例可用，零 git 依赖）。\n"
                + "代理：" + (proxy.isEmpty() ? "跟随系统" : proxy)
                + " · GitHub 镜像：" + (gh.isEmpty() ? "直连" : gh)
                + "\n仓库归档自动查找 oronix-template.json、*.oronix-template.json 或 templates/*.json，严格在内存中校验读取，不落盘软链接。",
            12f, p.textSecondary, UiKit.SANS);
        tip.setLineSpacing(dp(2), 1f);
        box.addView(tip);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "导入远程模板", box);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("拉取并导入", p.accentSoft, p.accentText, p.accentPressed, () -> {
            String raw = urlField.getTrimmed();
            if (TemplateLogic.resolveRemoteUrl(raw, Distro.getGithubMirror(this)) == null) {
                urlField.setError("请输入有效的 http:// 或 https:// 模板链接或 Git 仓库地址");
                return;
            }
            sd.dismiss();
            fetchAndImportRemote(raw);
        });
        sd.show();
    }

    private void fetchAndImportRemote(String rawUrl) {
        if (activeCancel != null) activeCancel.cancel();
        Distro.CancelToken cancel = new Distro.CancelToken();
        activeCancel = cancel;
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, "正在获取远程模板",
            "连接远程地址并安全校验...", cancel::cancel);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                TemplateStore.FetchResult res = TemplateStore.fetchRemoteTemplates(
                    getApplicationContext(), rawUrl, null, null, cancel);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    if (res.templates.size() == 1) {
                        saveImportedTemplates(res.templates);
                    } else {
                        showMultiTemplateImportPicker(res.templates);
                    }
                });
            } catch (Distro.CancelledException ignored) {
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, "导入远程模板失败", msg, "确定", false, null);
                    }
                });
            }
        }, "FetchRemoteTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showMultiTemplateImportPicker(List<TemplateLogic.TemplateSpec> list) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(UiKit.text(this, "在远程仓库中找到 " + list.size() + " 个模板，勾选需要导入的项目：",
            13f, p.textSecondary, UiKit.SANS));

        List<CheckBox> boxes = new ArrayList<>(list.size());
        for (TemplateLogic.TemplateSpec s : list) {
            CheckBox cb = new CheckBox(this);
            cb.setText(s.name + "（" + s.packages.size() + " 个包"
                + (!s.remoteEntryPath.isEmpty() ? (" · " + MirrorLogic.baseName(s.remoteEntryPath)) : "") + "）");
            cb.setTextColor(p.textPrimary);
            cb.setTextSize(13.5f);
            cb.setChecked(true);
            body.addView(cb, UiKit.lpMatchWrap(this, 6, 0));
            boxes.add(cb);
        }

        ScrollView sv = UiKit.cappedScrollView(this, 0.52f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "选择导入模板", sv);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("导入所选", p.accentSoft, p.accentText, p.accentPressed, () -> {
            List<TemplateLogic.TemplateSpec> chosen = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                if (boxes.get(i).isChecked()) chosen.add(list.get(i));
            }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "请至少选择一个模板", Toast.LENGTH_SHORT).show();
                return;
            }
            sd.dismiss();
            saveImportedTemplates(chosen);
        });
        sd.show();
    }

    private void saveImportedTemplates(List<TemplateLogic.TemplateSpec> list) {
        int saved = 0;
        String lastErr = "";
        for (TemplateLogic.TemplateSpec s : list) {
            try {
                s.id = TemplateStore.uniqueId(this, !s.id.isEmpty() ? s.id : s.name);
                TemplateStore.save(this, s);
                saved++;
            } catch (Throwable t) {
                lastErr = t.getMessage() != null ? t.getMessage() : t.toString();
            }
        }
        render();
        if (saved > 0) {
            Toast.makeText(this, saved == 1 ? ("已导入模板「" + list.get(0).name + "」") : ("已导入 " + saved + " 个模板"),
                Toast.LENGTH_SHORT).show();
        } else {
            UiKit.styledConfirmDialog(this, p, "保存模板失败", lastErr, "确定", false, null);
        }
    }

    private void syncRemote(TemplateLogic.TemplateSpec spec) {
        if (activeCancel != null) activeCancel.cancel();
        Distro.CancelToken cancel = new Distro.CancelToken();
        activeCancel = cancel;
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, "同步远程模板",
            "正在检查 " + spec.name + " 是否有更新...", cancel::cancel);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                TemplateStore.SyncResult res = TemplateStore.syncRemoteTemplate(getApplicationContext(), spec, cancel);
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    if (res.notModified) {
                        Toast.makeText(this, "「" + spec.name + "」已是最新（304）", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "已更新模板「" + res.template.name + "」", Toast.LENGTH_SHORT).show();
                        render();
                    }
                });
            } catch (Distro.CancelledException ignored) {
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, "同步失败", msg, "确定", false, null);
                    }
                });
            }
        }, "SyncRemoteTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showPasteJsonDialog() {
        UiKit.InputField jsonField = UiKit.inputField(this, p, "模板 JSON 内容",
            "{\n  \"schemaVersion\": 1,\n  \"name\": \"我的模板\",\n  \"packages\": [\"ripgrep\"]\n}", "", true);
        jsonField.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "粘贴 JSON 导入", jsonField.root);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction("导入", p.accentSoft, p.accentText, p.accentPressed, () -> {
            try {
                TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(jsonField.getText());
                spec.remoteUrl = "";
                spec.remoteKind = "";
                spec.remoteEtag = "";
                spec.remoteLastModified = "";
                spec.updatedAtMs = System.currentTimeMillis();
                sd.dismiss();
                saveImportedTemplates(java.util.Collections.singletonList(spec));
            } catch (Throwable t) {
                jsonField.setError("解析失败：" + t.getMessage());
            }
        });
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void openImportFilePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "application/json", "text/plain" });
        try {
            startActivityForResult(i, REQ_IMPORT_SAF);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    /* ======================== EXPORT ======================== */

    private void showExportChooser(TemplateLogic.TemplateSpec spec) {
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        card.addView(UiKit.settingsRow(this, p, "保存到本地文件 (SAF)",
            "导出为标准 JSON 文件（" + spec.id + ".oronix-template.json）",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                exportToSaf(spec);
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, "分享 JSON 文本",
            "通过系统分享面板发送或复制声明式模板 JSON",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                shareTemplateJson(spec);
            }));
        card.addView(UiKit.hairline(this, p, 16));
        card.addView(UiKit.settingsRow(this, p, "写入实例 ~/.config/oronix/template.json",
            "写入普通文件，方便在实例终端执行 git diff / git commit && git push",
            UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                pickInstanceAndWriteSnapshot(spec);
            }));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "导出模板「" + spec.name + "」", card);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void exportToSaf(TemplateLogic.TemplateSpec spec) {
        pendingExportSpec = spec;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        String fname = (spec.id != null && !spec.id.isEmpty() ? spec.id : "template") + ".oronix-template.json";
        i.putExtra(Intent.EXTRA_TITLE, fname);
        try {
            startActivityForResult(i, REQ_EXPORT_SAF);
        } catch (Throwable t) {
            pendingExportSpec = null;
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareTemplateJson(TemplateLogic.TemplateSpec spec) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Oronix 模板：" + spec.name);
        send.putExtra(Intent.EXTRA_TEXT, TemplateLogic.serializeTemplateJson(spec, false));
        try {
            startActivity(Intent.createChooser(send, "分享模板 JSON"));
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开分享面板", Toast.LENGTH_SHORT).show();
        }
    }

    private void pickInstanceAndWriteSnapshot(TemplateLogic.TemplateSpec spec) {
        List<Instance> instances = InstanceStore.list(this);
        if (instances.isEmpty()) {
            Toast.makeText(this, "暂无可用实例", Toast.LENGTH_SHORT).show();
            return;
        }
        if (instances.size() == 1) {
            writeSnapshotWithNotice(instances.get(0), spec);
            return;
        }
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < instances.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            Instance inst = instances.get(i);
            card.addView(UiKit.settingsRow(this, p, inst.name,
                inst.effectiveHome() + "/.config/oronix/template.json",
                UiKit.chevron(this, p), v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    writeSnapshotWithNotice(inst, spec);
                }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.5f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "选择写入目标实例", sv);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void writeSnapshotWithNotice(Instance inst, TemplateLogic.TemplateSpec spec) {
        try {
            String path = TemplateStore.writeSnapshotToInstance(inst, spec);
            UiKit.styledConfirmDialog(this, p, "已写入实例",
                "已导出到 " + inst.name + "：\n" + path + "\n\n可在终端进入对应目录执行 git diff / git commit && git push。",
                "确定", false, null);
        } catch (Throwable t) {
            UiKit.styledConfirmDialog(this, p, "写入失败", t.getMessage(), "确定", false, null);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) {
            if (req == REQ_EXPORT_SAF) pendingExportSpec = null;
            return;
        }
        Uri uri = data.getData();
        if (req == REQ_IMPORT_SAF) {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("无法读取所选文件");
                String txt = TemplateStore.readCappedUtf8(in, TemplateLogic.MAX_TEMPLATE_JSON_BYTES, null);
                TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(txt);
                spec.remoteUrl = "";
                spec.remoteKind = "";
                spec.remoteEtag = "";
                spec.remoteLastModified = "";
                spec.updatedAtMs = System.currentTimeMillis();
                saveImportedTemplates(java.util.Collections.singletonList(spec));
            } catch (Throwable t) {
                UiKit.styledConfirmDialog(this, p, "导入文件失败", t.getMessage(), "确定", false, null);
            }
        } else if (req == REQ_EXPORT_SAF && pendingExportSpec != null) {
            TemplateLogic.TemplateSpec spec = pendingExportSpec;
            pendingExportSpec = null;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new java.io.IOException("无法写入目标文件");
                os.write(TemplateLogic.serializeTemplateJson(spec, false).getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "已导出模板「" + spec.name + "」", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                UiKit.styledConfirmDialog(this, p, "导出失败", t.getMessage(), "确定", false, null);
            }
        }
    }

    /* ======================== FORMATTING HELPERS ======================== */

    static String formatPackageSummary(TemplateLogic.TemplateSpec spec) {
        int n = spec.packages.size();
        if (n == 0) return "0 个额外包 · 纯 Nix 图形底座";
        StringBuilder sb = new StringBuilder();
        sb.append(n).append(" 个包（");
        int show = Math.min(3, n);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(", ");
            sb.append(spec.packages.get(i).attr);
        }
        if (n > show) sb.append(" 等");
        sb.append('）');
        return sb.toString();
    }

    private static String describeAllSettings(TemplateLogic.TemplateSpec spec) {
        List<String> parts = new ArrayList<>();
        if (Boolean.TRUE.equals(spec.fakeRoot)) parts.add("建议用户：root (fake-root)");
        else if (spec.username != null && !spec.username.isEmpty()) parts.add("建议用户：" + spec.username);
        String portable = TemplateApplyHelper.describePortableSettings(spec);
        if (!portable.isEmpty()) parts.add(portable);
        return String.join(" · ", parts);
    }

    private static String shortenUrl(String url) {
        if (url == null) return "";
        String s = url.replaceFirst("^https?://", "");
        return s.length() > 48 ? (s.substring(0, 47) + "…") : s;
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
