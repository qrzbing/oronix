package today.honkai.oronix;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Dedicated sub-page wizard for creating a new Nix instance. */
public final class CreateInstanceActivity extends Activity {
    private static final String STATE_NAME = "inst_name";
    private static final String STATE_USE_ROOT = "use_root";
    private static final String STATE_USERNAME = "username";
    private static final String STATE_SSH_KEYS = "ssh_key_ids";
    private static final String STATE_TEMPLATE_ID = "template_id";

    private UiKit.Palette p;
    private int i18nVer;
    private UiKit.SubPage page;
    private LinearLayout turnipGuideHost;
    private UiKit.InputField nameField;
    private LinearLayout userModeCard;
    private LinearLayout usernameBox;
    private UiKit.InputField usernameField;
    private LinearLayout extraSectionsHost;
    private LinearLayout templateCard;
    private LinearLayout sshKeysSectionHost;
    private LinearLayout createBtn;

    private boolean useRoot;
    private boolean userEditedUserMode;
    private boolean programmaticUserSync;
    private String selectedTemplateId = TemplateLogic.BUILTIN_ID_MINIMAL;
    private List<TemplateLogic.TemplateSpec> templates = Collections.emptyList();
    private final ArrayList<String> selectedSshKeyIds = new ArrayList<>();
    private String recommendedTurnip = "";
    private boolean gpuProbeStarted;
    private boolean creating;
    private UiKit.ProgressDialog activeProgress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();

        if (!Distro.isSupportedAbi()) {
            Toast.makeText(this, I18n.t(S.distro_err_unsupported_abi, Distro.deviceAbi()), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        String initName = "";
        String initUsername = DesktopLogic.DEFAULT_USERNAME;
        if (savedInstanceState != null) {
            initName = savedInstanceState.getString(STATE_NAME, "");
            useRoot = savedInstanceState.getBoolean(STATE_USE_ROOT, false);
            initUsername = savedInstanceState.getString(STATE_USERNAME, DesktopLogic.DEFAULT_USERNAME);
            ArrayList<String> savedKeys = savedInstanceState.getStringArrayList(STATE_SSH_KEYS);
            if (savedKeys != null) selectedSshKeyIds.addAll(savedKeys);
            selectedTemplateId = savedInstanceState.getString(STATE_TEMPLATE_ID, TemplateLogic.BUILTIN_ID_MINIMAL);
        }

        page = UiKit.subPageScaffold(this, p, I18n.t(S.create_title), I18n.t(S.create_subtitle), false);

        /* Conditional Turnip guide host (refreshed in onResume without disturbing form state) */
        turnipGuideHost = new LinearLayout(this);
        turnipGuideHost.setOrientation(LinearLayout.VERTICAL);
        page.col.addView(turnipGuideHost, UiKit.lpMatchWrap(this, 0, 0));

        /* Basic Info Card */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.create_sec_basic)));
        LinearLayout infoCard = new LinearLayout(this);
        infoCard.setOrientation(LinearLayout.VERTICAL);
        infoCard.setBackground(UiKit.roundRect(this, p.surface, 20f));
        infoCard.setPadding(dp(16), dp(16), dp(16), dp(16));

        nameField = UiKit.inputField(this, p, I18n.t(S.create_name_label), I18n.t(S.create_name_hint), initName, false);
        infoCard.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 0));

        TextView nameHint = UiKit.text(this, I18n.t(S.create_name_note),
            12f, p.textTertiary, UiKit.SANS);
        nameHint.setPadding(dp(2), dp(8), dp(2), 0);
        infoCard.addView(nameHint);
        page.col.addView(infoCard, UiKit.lpMatchWrap(this, 0, 0));

        /* User Mode Card */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.create_sec_user)));
        userModeCard = UiKit.groupedCard(this, p);
        usernameBox = new LinearLayout(this);
        usernameBox.setOrientation(LinearLayout.VERTICAL);
        usernameBox.addView(UiKit.hairline(this, p, 18));
        LinearLayout usernamePad = new LinearLayout(this);
        usernamePad.setOrientation(LinearLayout.VERTICAL);
        usernamePad.setPadding(dp(16), dp(14), dp(16), dp(16));
        usernameField = UiKit.inputField(this, p, I18n.t(S.create_username_label), DesktopLogic.DEFAULT_USERNAME, initUsername, false);
        usernameField.setMonospace();
        usernameField.edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (!programmaticUserSync) userEditedUserMode = true;
                validateUsernameInline(false);
            }
        });
        usernamePad.addView(usernameField.root, UiKit.lpMatchWrap(this, 0, 0));
        TextView userHint = UiKit.text(this, I18n.t(S.create_username_note),
            11.5f, p.textTertiary, UiKit.SANS);
        userHint.setPadding(dp(2), dp(6), dp(2), 0);
        usernamePad.addView(userHint);
        usernameBox.addView(usernamePad, UiKit.lpMatchWrap(this, 0, 0));

        renderUserModeOptions();
        page.col.addView(userModeCard, UiKit.lpMatchWrap(this, 0, 0));

        extraSectionsHost = new LinearLayout(this);
        extraSectionsHost.setOrientation(LinearLayout.VERTICAL);
        buildTemplateSection();
        sshKeysSectionHost = new LinearLayout(this);
        sshKeysSectionHost.setOrientation(LinearLayout.VERTICAL);
        extraSectionsHost.addView(sshKeysSectionHost, UiKit.lpMatchWrap(this, 0, 0));
        page.col.addView(extraSectionsHost, UiKit.lpMatchWrap(this, 0, 0));

        /* Sticky bottom CTA bar */
        createBtn = UiKit.tonalButton(this, I18n.t(S.main_create_instance), R.drawable.ic_add,
            p.accent, p.dark ? 0xFF0E1013 : Color.WHITE, p.accentPressed);
        createBtn.setMinimumHeight(dp(46));
        createBtn.setOnClickListener(v -> submitCreate());
        page.bottomBar.addView(createBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.setBottomBarVisible(true);

        syncRecommendedTurnip(true);
        refreshTurnipGuide();
        refreshSshKeysSection();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (nameField != null) out.putString(STATE_NAME, nameField.getText());
        out.putBoolean(STATE_USE_ROOT, useRoot);
        if (usernameField != null) out.putString(STATE_USERNAME, usernameField.getText());
        out.putStringArrayList(STATE_SSH_KEYS, new ArrayList<>(selectedSshKeyIds));
        out.putString(STATE_TEMPLATE_ID, selectedTemplateId);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        syncRecommendedTurnip(false);
        refreshTurnipGuide();
        refreshTemplatesSection();
        refreshSshKeysSection();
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
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        page.refreshHorizontalPadding();
    }

    private void renderUserModeOptions() {
        /* Detach usernameBox before rebuilding option rows so EditText text/focus stays intact. */
        if (usernameBox.getParent() == userModeCard) userModeCard.removeView(usernameBox);
        userModeCard.removeAllViews();

        userModeCard.addView(UiKit.optionRow(this, p, I18n.t(S.create_user_normal),
            I18n.t(S.create_user_normal_sub), !useRoot, () -> {
                userEditedUserMode = true;
                if (useRoot) {
                    useRoot = false;
                    renderUserModeOptions();
                }
            }));
        userModeCard.addView(UiKit.hairline(this, p, 18));
        userModeCard.addView(UiKit.optionRow(this, p, "root (fake-root)",
            I18n.t(S.create_user_root_sub), useRoot, () -> {
                userEditedUserMode = true;
                if (!useRoot) {
                    useRoot = true;
                    usernameField.setError(null);
                    renderUserModeOptions();
                }
            }));

        usernameBox.setVisibility(useRoot ? View.GONE : View.VISIBLE);
        userModeCard.addView(usernameBox, UiKit.lpMatchWrap(this, 0, 0));
    }

    private boolean validateUsernameInline(boolean requireNonEmpty) {
        if (useRoot) {
            usernameField.setError(null);
            return true;
        }
        String raw = usernameField.getTrimmed();
        if (raw.isEmpty()) {
            if (requireNonEmpty) {
                usernameField.setError(I18n.t(S.create_err_username_empty));
                return false;
            }
            usernameField.setError(null);
            return true;
        }
        if (DesktopLogic.sanitizeUsername(raw).isEmpty()) {
            usernameField.setError(I18n.t(S.create_err_username_invalid));
            return false;
        }
        usernameField.setError(null);
        return true;
    }

    private boolean isArm64() {
        return "arm64-v8a".equals(Distro.deviceAbi());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { recommendedTurnip = ""; return; }
        recommendedTurnip = GpuDeviceProbe.recommendForCurrentDevice(GpuDeviceProbe.cachedGpuRenderer());
        if (!allowAsyncProbe || gpuProbeStarted || GpuDeviceProbe.isGpuProbed()
            || (Distro.hostTurnipFile(this).isFile() && Distro.sharedTurnipFile(this).isFile())) {
            return;
        }
        gpuProbeStarted = true;
        Thread t = new Thread(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            String rec = GpuDeviceProbe.recommendForCurrentDevice(gpu);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!rec.equals(recommendedTurnip)) {
                    recommendedTurnip = rec;
                    refreshTurnipGuide();
                }
            });
        }, "CreateInstGpuProbe");
        t.setDaemon(true);
        t.start();
    }

    private void refreshTurnipGuide() {
        turnipGuideHost.removeAllViews();
        boolean hasHost = Distro.hostTurnipFile(this).isFile();
        boolean hasGuest = Distro.sharedTurnipFile(this).isFile();
        if (!isArm64() || recommendedTurnip.isEmpty() || (hasHost && hasGuest)) {
            return;
        }

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(this, I18n.t(S.main_turnip_dual_create_title), 15f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, I18n.t(S.main_recommended_badge, recommendedTurnip), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String msg = I18n.t(S.main_turnip_dual_create_msg,
            hasHost ? I18n.t(S.main_installed) : I18n.t(S.main_not_installed),
            hasGuest ? I18n.t(S.main_installed) : I18n.t(S.main_not_installed));
        TextView sub = UiKit.text(this, msg, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout go = UiKit.tonalButton(this, I18n.t(S.main_turnip_dual_setup_btn), R.drawable.ic_download,
            p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> startActivity(TurnipActivity.dualSetupIntent(this)));
        card.addView(go, UiKit.lpWrap(this, 0, 0, 0, 0));

        turnipGuideHost.addView(card, UiKit.lpMatchWrap(this, 6, 0));
    }

    private void refreshSshKeysSection() {
        if (sshKeysSectionHost == null) return;
        sshKeysSectionHost.removeAllViews();
        List<SshKeyStore.SshKeyMeta> keys = SshKeyStore.list(this);

        /* Prune any deleted key IDs from current selection. */
        selectedSshKeyIds.removeIf(id -> {
            for (SshKeyStore.SshKeyMeta k : keys) {
                if (k.id.equals(id)) return false;
            }
            return true;
        });

        String hdr = selectedSshKeyIds.isEmpty()
            ? I18n.t(S.create_ssh_hdr_opt)
            : I18n.p(S.create_ssh_hdr_sel_one, S.create_ssh_hdr_sel_other, selectedSshKeyIds.size());
        sshKeysSectionHost.addView(UiKit.sectionHeader(this, p, hdr));

        LinearLayout card = UiKit.groupedCard(this, p);
        if (keys.isEmpty()) {
            card.addView(UiKit.settingsRow(this, p, I18n.t(S.create_ssh_add_row),
                I18n.t(S.create_ssh_add_sub),
                UiKit.chevron(this, p),
                v -> startActivity(new Intent(this, SshKeysActivity.class))));
            sshKeysSectionHost.addView(card, UiKit.lpMatchWrap(this, 0, 0));
            return;
        }

        List<SshKeyLogic.ManagedEntry> selectedManaged = new ArrayList<>();
        boolean hasUnencryptedSelected = false;
        for (int i = 0; i < keys.size(); i++) {
            SshKeyStore.SshKeyMeta k = keys.get(i);
            boolean sel = selectedSshKeyIds.contains(k.id);
            if (sel) {
                selectedManaged.add(new SshKeyLogic.ManagedEntry(k.id, k.hostPattern));
                if (!k.encrypted) hasUnencryptedSelected = true;
            }
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String sub = SshKeyLogic.algorithmBadge(k.algorithm)
                + " · " + (k.encrypted ? I18n.t(S.create_ssh_encrypted) : I18n.t(S.create_ssh_unencrypted))
                + " · Host " + k.hostPattern;
            card.addView(UiKit.optionRow(this, p, k.name, sub, sel, () -> {
                if (selectedSshKeyIds.contains(k.id)) selectedSshKeyIds.remove(k.id);
                else selectedSshKeyIds.add(k.id);
                refreshSshKeysSection();
            }));
        }
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.settingsRow(this, p, I18n.t(S.create_ssh_manage),
            I18n.t(S.create_ssh_manage_sub), UiKit.chevron(this, p),
            v -> startActivity(new Intent(this, SshKeysActivity.class))));
        sshKeysSectionHost.addView(card, UiKit.lpMatchWrap(this, 0, 0));

        int wildcardCount = SshKeyLogic.countWildcardKeys(selectedManaged);
        if (wildcardCount > SshKeyLogic.WILDCARD_KEY_WARN_THRESHOLD) {
            TextView warn = UiKit.text(this,
                I18n.t(S.create_ssh_wildcard_warn, wildcardCount),
                12f, p.danger, UiKit.SANS);
            warn.setPadding(dp(4), dp(8), dp(4), 0);
            sshKeysSectionHost.addView(warn);
        }
        if (hasUnencryptedSelected) {
            TextView risk = UiKit.text(this,
                I18n.t(S.create_ssh_unencrypted_warn),
                11.5f, p.textTertiary, UiKit.SANS);
            risk.setPadding(dp(4), dp(6), dp(4), 0);
            sshKeysSectionHost.addView(risk);
        }
    }

    private void buildTemplateSection() {
        LinearLayout hdrRow = new LinearLayout(this);
        hdrRow.setOrientation(LinearLayout.HORIZONTAL);
        hdrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(dp(4), dp(18), dp(2), dp(8));

        TextView hdr = UiKit.text(this, I18n.t(S.main_set_templates), 13f, p.textSecondary, UiKit.SANS_MED);
        hdrRow.addView(hdr, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView manageBtn = UiKit.text(this, I18n.t(S.create_tpl_manage), 12.5f, p.accentText, UiKit.SANS_MED);
        manageBtn.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 8f));
        manageBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        manageBtn.setClickable(true);
        manageBtn.setFocusable(true);
        manageBtn.setOnClickListener(v -> startActivity(new Intent(this, TemplatesActivity.class)));
        hdrRow.addView(manageBtn);

        extraSectionsHost.addView(hdrRow, hlp);
        templateCard = UiKit.groupedCard(this, p);
        extraSectionsHost.addView(templateCard, UiKit.lpMatchWrap(this, 0, 0));
        refreshTemplatesSection();
    }

    private void refreshTemplatesSection() {
        if (templateCard == null) return;
        templates = TemplateStore.listAll(this);
        boolean found = false;
        for (TemplateLogic.TemplateSpec s : templates) {
            if (s.id.equals(selectedTemplateId)) { found = true; break; }
        }
        if (!found) selectedTemplateId = TemplateLogic.BUILTIN_ID_MINIMAL;

        templateCard.removeAllViews();
        for (int i = 0; i < templates.size(); i++) {
            if (i > 0) templateCard.addView(UiKit.hairline(this, p, 18));
            TemplateLogic.TemplateSpec spec = templates.get(i);
            String title = spec.name + (spec.builtin ? ""
                : (spec.isRemote() ? I18n.t(S.create_tpl_remote_tag) : I18n.t(S.create_tpl_local_tag)));
            String sub = TemplatesActivity.formatPackageSummary(spec)
                + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
            boolean sel = spec.id.equals(selectedTemplateId);
            templateCard.addView(UiKit.optionRow(this, p, title, sub, sel, () -> {
                if (!spec.id.equals(selectedTemplateId)) {
                    selectedTemplateId = spec.id;
                    applyTemplateUserSuggestion(spec);
                    refreshTemplatesSection();
                }
            }));
        }
    }

    private void applyTemplateUserSuggestion(TemplateLogic.TemplateSpec spec) {
        if (userEditedUserMode || spec == null) return;
        if (spec.fakeRoot == null && (spec.username == null || spec.username.isEmpty())) return;
        programmaticUserSync = true;
        try {
            if (Boolean.TRUE.equals(spec.fakeRoot)) {
                useRoot = true;
                usernameField.setError(null);
                renderUserModeOptions();
                Toast.makeText(this, I18n.t(S.create_tpl_suggest_root), Toast.LENGTH_SHORT).show();
            } else if (spec.username != null && !spec.username.isEmpty()) {
                useRoot = false;
                usernameField.setText(spec.username);
                renderUserModeOptions();
                Toast.makeText(this, I18n.t(S.create_tpl_suggest_user, spec.username), Toast.LENGTH_SHORT).show();
            }
        } finally {
            programmaticUserSync = false;
        }
    }

    private void submitCreate() {
        if (creating) return;
        if (!validateUsernameInline(true)) {
            usernameField.edit.requestFocus();
            return;
        }
        String name = nameField.getTrimmed();
        String user = useRoot ? "" : DesktopLogic.sanitizeUsername(usernameField.getTrimmed());
        List<String> sshKeyIds = new ArrayList<>(selectedSshKeyIds);
        TemplateLogic.TemplateSpec chosenTemplate = TemplateStore.find(getApplicationContext(), selectedTemplateId);

        creating = true;
        createBtn.setEnabled(false);
        createBtn.setAlpha(0.6f);

        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, I18n.t(S.create_progress_title), I18n.t(S.common_preparing), null);
        activeProgress = pd;

        Thread t = new Thread(() -> {
            try {
                Instance created = Distro.createInstance(getApplicationContext(), name, user, sshKeyIds,
                    (text, pct) -> runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed() && pd.isShowing()) pd.update(text, pct);
                    }));
                /* Phase 2 hook: apply selected template onto `created` here. */
                runOnUiThread(() -> {
                    creating = false;
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    Runnable openDetail = () -> {
                        if (isFinishing() || isDestroyed()) return;
                        Intent detail = new Intent(this, InstanceDetailActivity.class);
                        detail.putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, created.id);
                        startActivity(detail);
                        finish();
                    };
                    if (chosenTemplate != null && chosenTemplate.hasAnythingToApply()) {
                        TemplateApplyHelper.apply(this, p, created, chosenTemplate, true, openDetail);
                    } else {
                        openDetail.run();
                    }
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    creating = false;
                    createBtn.setEnabled(true);
                    createBtn.setAlpha(1f);
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(this, p, I18n.t(S.create_failed_title), e, null);
                    }
                });
            }
        }, "OronixCreateInstance");
        t.setDaemon(true);
        t.start();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
