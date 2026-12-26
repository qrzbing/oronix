package today.honkai.oronix.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.store.NixStoreRepo;
import today.honkai.oronix.template.BuiltinTemplates;
import today.honkai.oronix.template.TemplateApplyHelper;
import today.honkai.oronix.template.TemplateLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;

/** Dedicated sub-page wizard for creating a new Nix instance. */
public final class CreateInstanceActivity extends OronixActivity {
    public static final String EXTRA_PRESET_ID = "preset_id";
    static final String EXTRA_TEMPLATE_ID = "template_id";

    private static final String STATE_NAME = "inst_name";
    private static final String STATE_USE_ROOT = "use_root";
    private static final String STATE_USERNAME = "username";
    private static final String STATE_SHARED_SSH = "shared_ssh";
    private static final String STATE_TEMPLATE_ID = "template_id";
    private static final String STATE_USER_EDITED_NAME = "user_edited_name";
    private static final String STATE_LAST_SUGGESTED_NAME = "last_suggested_name";
    private static final String STATE_USER_EDITED_USER_MODE = "user_edited_user_mode";
    private static final String STATE_USER_APPLIED_FROM_TPL = "user_applied_from_tpl";
    private static final String STATE_BASE_PROFILE = "base_profile";
    private static final String STATE_USER_EDITED_BASE_PROFILE = "user_edited_base_profile";
    private static final String STATE_BASE_APPLIED_FROM_TPL = "base_applied_from_tpl";
    private static final String STATE_ADVANCED_EXPANDED = "advanced_expanded";

    public static Intent intentWithPreset(Context ctx, String presetId) {
        Intent i = new Intent(ctx, CreateInstanceActivity.class);
        if (presetId != null && !presetId.trim().isEmpty()) {
            i.putExtra(EXTRA_PRESET_ID, presetId.trim());
        }
        return i;
    }

    private LinearLayout turnipGuideHost;
    private LinearLayout templateCard;
    private UiKit.InputField nameField;
    private UiKit.SettingsRowViews advancedHeaderRow;
    private ImageView advancedChevron;
    private LinearLayout advancedBody;
    private LinearLayout baseProfileHost;
    private LinearLayout userModeHost;
    private LinearLayout usernameBox;
    private UiKit.InputField usernameField;
    private LinearLayout createBtn;

    private boolean useRoot;
    private boolean sharedSsh;
    private boolean advancedExpanded;
    private boolean userEditedName;
    private boolean programmaticNameSync;
    private String lastSuggestedName = "";
    private boolean userEditedUserMode;
    private boolean programmaticUserSync;
    private boolean userAppliedFromTemplate;
    private String baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
    private boolean userEditedBaseProfile;
    private boolean baseAppliedFromTemplate;
    private String selectedTemplateId = TemplateLogic.BUILTIN_ID_MINIMAL;
    private List<TemplateLogic.TemplateSpec> templates = Collections.emptyList();
    private GpuCatalogLogic.DeviceMatchResult deviceMatch;
    private boolean gpuProbeStarted;
    private boolean creating;

    @Override
    protected boolean canAutoRecreate() {
        return !creating && !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!InstanceProvisioner.isSupportedAbi(this)) {
            InstanceProvisioner.logDistroEvent("", "Closed CreateInstanceActivity on unsupported runtime ABI: "
                + InstanceProvisioner.runtimeAbiStatus(this).diagnosticWarning());
            Toast.makeText(this, InstanceProvisioner.unsupportedAbiMessage(this), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        String initName = "";
        String initUsername = GuestConfigLogic.DEFAULT_USERNAME;
        if (savedInstanceState != null) {
            initName = savedInstanceState.getString(STATE_NAME, "");
            useRoot = savedInstanceState.getBoolean(STATE_USE_ROOT, false);
            initUsername = savedInstanceState.getString(STATE_USERNAME, GuestConfigLogic.DEFAULT_USERNAME);
            sharedSsh = savedInstanceState.getBoolean(STATE_SHARED_SSH, false);
            advancedExpanded = savedInstanceState.getBoolean(STATE_ADVANCED_EXPANDED, false);
            selectedTemplateId = savedInstanceState.getString(STATE_TEMPLATE_ID, TemplateStore.defaultPresetId(this));
            userEditedName = savedInstanceState.getBoolean(STATE_USER_EDITED_NAME, false);
            lastSuggestedName = savedInstanceState.getString(STATE_LAST_SUGGESTED_NAME, "");
            userEditedUserMode = savedInstanceState.getBoolean(STATE_USER_EDITED_USER_MODE, false);
            userAppliedFromTemplate = savedInstanceState.getBoolean(STATE_USER_APPLIED_FROM_TPL, false);
            baseProfile = GuestConfigLogic.normalizeBaseProfile(
                savedInstanceState.getString(STATE_BASE_PROFILE, GuestConfigLogic.BASE_PROFILE_DESKTOP));
            userEditedBaseProfile = savedInstanceState.getBoolean(STATE_USER_EDITED_BASE_PROFILE, false);
            baseAppliedFromTemplate = savedInstanceState.getBoolean(STATE_BASE_APPLIED_FROM_TPL, false);
        } else {
            Intent intent = getIntent();
            String extraTpl = intent != null ? intent.getStringExtra(EXTRA_PRESET_ID) : null;
            if (extraTpl == null || extraTpl.trim().isEmpty()) {
                extraTpl = intent != null ? intent.getStringExtra(EXTRA_TEMPLATE_ID) : null;
            }
            if (extraTpl != null && !extraTpl.trim().isEmpty()) {
                selectedTemplateId = extraTpl.trim();
            } else {
                selectedTemplateId = TemplateStore.defaultPresetId(this);
            }
        }

        initSubPage(I18n.t(S.create_title), I18n.t(S.create_subtitle), false);

        /* Conditional Turnip guide host (refreshed in onResume without disturbing form state) */
        turnipGuideHost = new LinearLayout(this);
        turnipGuideHost.setOrientation(LinearLayout.VERTICAL);
        page.col.addView(turnipGuideHost, UiKit.lpMatchWrap(this, 0, 0));

        /* Section 1 (Top): Official Presets */
        buildTemplateSection();

        /* Section 2: Instance Name */
        final String startName = initName;
        FormBuilder.into(this, p, page.col)
            .header(I18n.t(S.create_sec_basic))
            .surfaceCard(0, infoCard -> {
                nameField = UiKit.inputField(this, p, I18n.t(S.create_name_label), I18n.t(S.create_name_hint), startName, false);
                nameField.onTextChanged(s -> {
                    if (programmaticNameSync) return;
                    String cur = s.trim();
                    if (cur.isEmpty()) {
                        userEditedName = false;
                        lastSuggestedName = "";
                    } else {
                        userEditedName = true;
                    }
                });
                infoCard.addView(nameField.root, UiKit.lpMatchWrap(this, 0, 0));

                TextView nameHint = UiKit.text(this, I18n.t(S.create_name_note), 12f, p.textTertiary, UiKit.SANS);
                nameHint.setPadding(dp(2), dp(8), dp(2), 0);
                infoCard.addView(nameHint);
            });

        /* Section 3: Expandable Advanced Options (User Mode + Shared SSH) */
        buildAdvancedSection(initUsername);

        if (savedInstanceState == null) {
            TemplateLogic.TemplateSpec initialSpec = findLoadedTemplate(selectedTemplateId);
            if (initialSpec != null && !TemplateLogic.BUILTIN_ID_MINIMAL.equals(initialSpec.id)) {
                applyTemplateNameSuggestion(initialSpec);
                applyTemplateUserSuggestion(initialSpec, false);
                applyTemplateBaseSuggestion(initialSpec, false);
            }
        }
        updateAdvancedSummary();

        /* Sticky bottom CTA bar */
        createBtn = UiKit.tonalButton(this, I18n.t(S.main_create_instance), R.drawable.ic_add,
            p.accent, p.dark ? 0xFF0E1013 : Color.WHITE, p.accentPressed);
        createBtn.setMinimumHeight(dp(46));
        createBtn.setOnClickListener(v -> submitCreate());
        page.bottomBar.addView(createBtn, UiKit.lpMatchWrap(this, 0, 0));
        page.setBottomBarVisible(true);

        syncRecommendedTurnip(true);
        refreshTurnipGuide();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (nameField != null) out.putString(STATE_NAME, nameField.getText());
        out.putBoolean(STATE_USE_ROOT, useRoot);
        if (usernameField != null) out.putString(STATE_USERNAME, usernameField.getText());
        out.putBoolean(STATE_SHARED_SSH, sharedSsh);
        out.putBoolean(STATE_ADVANCED_EXPANDED, advancedExpanded);
        out.putString(STATE_TEMPLATE_ID, selectedTemplateId);
        out.putBoolean(STATE_USER_EDITED_NAME, userEditedName);
        out.putString(STATE_LAST_SUGGESTED_NAME, lastSuggestedName);
        out.putBoolean(STATE_USER_EDITED_USER_MODE, userEditedUserMode);
        out.putBoolean(STATE_USER_APPLIED_FROM_TPL, userAppliedFromTemplate);
        out.putString(STATE_BASE_PROFILE, baseProfile);
        out.putBoolean(STATE_USER_EDITED_BASE_PROFILE, userEditedBaseProfile);
        out.putBoolean(STATE_BASE_APPLIED_FROM_TPL, baseAppliedFromTemplate);
    }

    @Override
    protected void onOronixResume() {
        syncRecommendedTurnip(false);
        refreshTurnipGuide();
        refreshTemplatesSection();
    }

    private void buildAdvancedSection(String initUsername) {
        LinearLayout advancedCard = UiKit.groupedCard(this, p);
        advancedChevron = UiKit.chevron(this, p);
        advancedChevron.setRotation(advancedExpanded ? 90f : 0f);
        advancedHeaderRow = UiKit.settingsRowViews(this, p,
            I18n.t(S.create_advanced_title), formatAdvancedSummary(), advancedChevron,
            v -> setAdvancedExpanded(!advancedExpanded));
        advancedCard.addView(advancedHeaderRow.row);

        advancedBody = new LinearLayout(this);
        advancedBody.setOrientation(LinearLayout.VERTICAL);
        advancedBody.setVisibility(advancedExpanded ? View.VISIBLE : View.GONE);
        advancedBody.addView(UiKit.hairline(this, p, 0));

        TextView baseSubHdr = UiKit.text(this, I18n.t(S.create_sec_base), 12.5f, p.textSecondary, UiKit.SANS_MED);
        baseSubHdr.setPadding(dp(18), dp(12), dp(16), dp(4));
        advancedBody.addView(baseSubHdr);

        baseProfileHost = new LinearLayout(this);
        baseProfileHost.setOrientation(LinearLayout.VERTICAL);
        renderBaseProfileOptions();
        advancedBody.addView(baseProfileHost, UiKit.lpMatchWrap(this, 0, 0));

        advancedBody.addView(UiKit.hairline(this, p, 18));

        TextView userSubHdr = UiKit.text(this, I18n.t(S.create_sec_user), 12.5f, p.textSecondary, UiKit.SANS_MED);
        userSubHdr.setPadding(dp(18), dp(12), dp(16), dp(4));
        advancedBody.addView(userSubHdr);

        userModeHost = new LinearLayout(this);
        userModeHost.setOrientation(LinearLayout.VERTICAL);
        usernameBox = new LinearLayout(this);
        usernameBox.setOrientation(LinearLayout.VERTICAL);
        usernameBox.addView(UiKit.hairline(this, p, 18));
        LinearLayout usernamePad = new LinearLayout(this);
        usernamePad.setOrientation(LinearLayout.VERTICAL);
        usernamePad.setPadding(dp(16), dp(14), dp(16), dp(16));
        usernameField = UiKit.inputField(this, p, I18n.t(S.create_username_label), GuestConfigLogic.DEFAULT_USERNAME, initUsername, false);
        usernameField.setMonospace();
        usernameField.onTextChanged(s -> {
            if (!programmaticUserSync) userEditedUserMode = true;
            validateUsernameInline(false);
            updateAdvancedSummary();
        });
        usernamePad.addView(usernameField.root, UiKit.lpMatchWrap(this, 0, 0));
        TextView userHint = UiKit.text(this, I18n.t(S.create_username_note), 11.5f, p.textTertiary, UiKit.SANS);
        userHint.setPadding(dp(2), dp(6), dp(2), 0);
        usernamePad.addView(userHint);
        usernameBox.addView(usernamePad, UiKit.lpMatchWrap(this, 0, 0));

        renderUserModeOptions();
        advancedBody.addView(userModeHost, UiKit.lpMatchWrap(this, 0, 0));

        advancedBody.addView(UiKit.hairline(this, p, 18));
        LinearLayout sshBox = new LinearLayout(this);
        sshBox.setOrientation(LinearLayout.VERTICAL);
        new FormBuilder.CardBuilder(this, p, sshBox)
            .toggle(I18n.t(S.ssh_shared_title), I18n.t(S.ssh_shared_sub), sharedSsh, on -> {
                sharedSsh = on;
                updateAdvancedSummary();
            });
        advancedBody.addView(sshBox, UiKit.lpMatchWrap(this, 0, 0));

        advancedCard.addView(advancedBody, UiKit.lpMatchWrap(this, 0, 0));
        page.col.addView(advancedCard, UiKit.lpMatchWrap(this, 16, 0));
    }

    private void setAdvancedExpanded(boolean expanded) {
        advancedExpanded = expanded;
        if (advancedBody != null) advancedBody.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (advancedChevron != null) advancedChevron.setRotation(expanded ? 90f : 0f);
    }

    private String formatAdvancedSummary() {
        String basePart = GuestConfigLogic.BASE_PROFILE_CLI.equals(baseProfile)
            ? I18n.t(S.create_adv_summary_base_cli)
            : I18n.t(S.create_adv_summary_base_desktop);
        String userPart;
        if (useRoot) {
            userPart = I18n.t(S.create_adv_summary_root);
        } else {
            String u = usernameField != null ? usernameField.getTrimmed() : "";
            if (u.isEmpty()) u = GuestConfigLogic.DEFAULT_USERNAME;
            userPart = I18n.t(S.create_adv_summary_user, u);
        }
        String sshPart = sharedSsh
            ? I18n.t(S.create_adv_summary_ssh_on)
            : I18n.t(S.create_adv_summary_ssh_off);
        return basePart + " · " + userPart + " · " + sshPart;
    }

    private void renderBaseProfileOptions() {
        if (baseProfileHost == null) return;
        baseProfileHost.removeAllViews();
        boolean isCli = GuestConfigLogic.BASE_PROFILE_CLI.equals(baseProfile);
        new FormBuilder.CardBuilder(this, p, baseProfileHost)
            .option(I18n.t(S.create_base_desktop), I18n.t(S.create_base_desktop_sub), !isCli, () -> {
                userEditedBaseProfile = true;
                if (isCli) {
                    baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
                    renderBaseProfileOptions();
                    refreshTurnipGuide();
                }
            })
            .option(I18n.t(S.create_base_cli), I18n.t(S.create_base_cli_sub), isCli, () -> {
                userEditedBaseProfile = true;
                if (!isCli) {
                    baseProfile = GuestConfigLogic.BASE_PROFILE_CLI;
                    renderBaseProfileOptions();
                    refreshTurnipGuide();
                }
            });
        updateAdvancedSummary();
    }

    private void updateAdvancedSummary() {
        if (advancedHeaderRow != null) {
            advancedHeaderRow.setSubtitle(formatAdvancedSummary());
        }
    }

    private void renderUserModeOptions() {
        /* Detach usernameBox before rebuilding option rows so EditText text/focus stays intact. */
        if (usernameBox.getParent() == userModeHost) userModeHost.removeView(usernameBox);
        userModeHost.removeAllViews();

        new FormBuilder.CardBuilder(this, p, userModeHost)
            .option(I18n.t(S.create_user_normal), I18n.t(S.create_user_normal_sub), !useRoot, () -> {
                userEditedUserMode = true;
                if (useRoot) {
                    useRoot = false;
                    renderUserModeOptions();
                }
            })
            .option("root (fake-root)", I18n.t(S.create_user_root_sub), useRoot, () -> {
                userEditedUserMode = true;
                if (!useRoot) {
                    useRoot = true;
                    usernameField.setError(null);
                    renderUserModeOptions();
                }
            });

        usernameBox.setVisibility(useRoot ? View.GONE : View.VISIBLE);
        userModeHost.addView(usernameBox, UiKit.lpMatchWrap(this, 0, 0));
        updateAdvancedSummary();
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
        if (GuestConfigLogic.sanitizeUsername(raw).isEmpty()) {
            usernameField.setError(I18n.t(S.create_err_username_invalid));
            return false;
        }
        usernameField.setError(null);
        return true;
    }

    private boolean isArm64() {
        return "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { deviceMatch = null; return; }
        deviceMatch = GpuDeviceProbe.probeMatchFast(this, GpuDeviceProbe.cachedGpuRenderer());
        TurnipLogic.HostGpuState hostState = TurnipStore.probeHostGpuState(this);
        boolean hostReady = hostState == TurnipLogic.HostGpuState.READY_IDLE
            || hostState == TurnipLogic.HostGpuState.ACTIVE_DMABUF;
        boolean guestReady = GuestGpuStore.readCurrentPack(this) != null
            || !PrefsStore.getVkIcd(this).isEmpty();
        if (!allowAsyncProbe || gpuProbeStarted
                || (GpuDeviceProbe.isGpuProbed() && TurnipRepo.isVerifiedCatalogMemoWarm())
                || (hostReady && guestReady)) {
            return;
        }
        gpuProbeStarted = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            return GpuDeviceProbe.probeMatch(app, gpu);
        }, match -> {
            if (match != null && (deviceMatch == null
                    || match.supported != deviceMatch.supported
                    || !match.familyId.equals(deviceMatch.familyId)
                    || !match.channelId.equals(deviceMatch.channelId)
                    || !match.quirkIds.equals(deviceMatch.quirkIds))) {
                deviceMatch = match;
                refreshTurnipGuide();
            }
        }, null);
    }

    private void refreshTurnipGuide() {
        turnipGuideHost.removeAllViews();
        if (!isArm64() || deviceMatch == null || !deviceMatch.supported) {
            return;
        }
        TurnipLogic.HostGpuState hostState = TurnipStore.probeHostGpuState(this);
        boolean hostReady = hostState == TurnipLogic.HostGpuState.READY_IDLE
            || hostState == TurnipLogic.HostGpuState.ACTIVE_DMABUF;
        boolean guestReady = GuestGpuStore.readCurrentPack(this) != null
            || !PrefsStore.getVkIcd(this).isEmpty();
        if (hostReady && (guestReady || GuestConfigLogic.BASE_PROFILE_CLI.equals(baseProfile))) {
            return;
        }
        GpuCatalogLogic.CatalogV2 cat = TurnipRepo.peekCachedCatalogV2(this);
        String chLabel = GpuCatalogLogic.channelDisplayName(cat, deviceMatch.channelId);
        List<String> notices = deviceMatch.notices(I18n.isChinese());
        String firstNotice = !notices.isEmpty() ? notices.get(0) : "";
        turnipGuideHost.addView(
            GuideBanners.turnipGuideCardV2(this, p, chLabel, firstNotice, hostReady, null),
            UiKit.lpMatchWrap(this, 6, 0));
    }

    private void buildTemplateSection() {
        LinearLayout hdrRow = new LinearLayout(this);
        hdrRow.setOrientation(LinearLayout.HORIZONTAL);
        hdrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(dp(4), dp(8), dp(2), dp(8));

        TextView hdr = UiKit.text(this, I18n.t(S.main_set_templates), 13f, p.textSecondary, UiKit.SANS_MED);
        hdrRow.addView(hdr, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView manageBtn = UiKit.text(this, I18n.t(S.create_tpl_manage), 12.5f, p.accentText, UiKit.SANS_MED);
        manageBtn.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 8f));
        manageBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        manageBtn.setClickable(true);
        manageBtn.setFocusable(true);
        manageBtn.setOnClickListener(v -> startActivity(new Intent(this, TemplatesActivity.class)));
        hdrRow.addView(manageBtn);

        page.col.addView(hdrRow, hlp);
        templateCard = UiKit.groupedCard(this, p);
        page.col.addView(templateCard, UiKit.lpMatchWrap(this, 0, 0));
        refreshTemplatesSection();
    }

    private void refreshTemplatesSection() {
        if (templateCard == null) return;
        templates = TemplateStore.listAll(this);
        boolean found = false;
        for (TemplateLogic.TemplateSpec s : templates) {
            if (s.id.equals(selectedTemplateId)) { found = true; break; }
        }
        if (!found) {
            selectedTemplateId = TemplateStore.defaultPresetId(this);
            boolean defFound = false;
            for (TemplateLogic.TemplateSpec s : templates) {
                if (s.id.equals(selectedTemplateId)) { defFound = true; break; }
            }
            if (!defFound) selectedTemplateId = TemplateLogic.BUILTIN_ID_MINIMAL;
        }

        templateCard.removeAllViews();
        FormBuilder.CardBuilder card = new FormBuilder.CardBuilder(this, p, templateCard);
        for (TemplateLogic.TemplateSpec spec : templates) {
            card.custom(buildTemplateOptionRow(spec, spec.id.equals(selectedTemplateId)));
        }
    }

    private TemplateLogic.TemplateSpec findLoadedTemplate(String id) {
        if (id == null || id.isEmpty()) return null;
        for (TemplateLogic.TemplateSpec s : templates) {
            if (id.equals(s.id)) return s;
        }
        return null;
    }

    private View buildTemplateOptionRow(TemplateLogic.TemplateSpec spec, boolean selected) {
        String tier = TemplateLogic.formatSizeTierLabel(spec.sizeTier);
        String sourceTag = !spec.official
            ? ((spec.sourceName != null && !spec.sourceName.isEmpty()) ? spec.sourceName : I18n.t(S.tpl_badge_third_party))
            : "";
        String meta = (!sourceTag.isEmpty() ? (sourceTag + " · ") : "")
            + (!tier.isEmpty() ? (tier + " · ") : "")
            + TemplateLogic.formatPackageSummary(spec);
        String sub = meta + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
        Runnable onPick = () -> {
            if (!spec.id.equals(selectedTemplateId)) {
                selectedTemplateId = spec.id;
                applyTemplateNameSuggestion(spec);
                applyTemplateUserSuggestion(spec, true);
                applyTemplateBaseSuggestion(spec, true);
                refreshTemplatesSection();
            }
        };

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(18), dp(12), dp(16), dp(12));
        row.setBackground(selected
            ? UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 0)
            : UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> onPick.run());

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, spec.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginEnd(dp(8));
        titleRow.addView(titleTv, titleLp);
        String currentSys = NixStoreRepo.currentSystem();
        boolean arm64Only = spec.systems.size() == 1 && "aarch64-linux".equals(spec.systems.get(0));
        if (!spec.official) {
            int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
            int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_third_party),
                amberBg, amberFg, 0, 20, 10.5f, 999f));
            if (!spec.supportsSystem(currentSys)) {
                titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_unsupported_arch),
                    p.dangerSoft, p.danger, 0, 20, 10.5f, 999f), UiKit.lpWrap(this, 4, 0, 0, 0));
            }
        } else if (!spec.supportsSystem(currentSys)) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_unsupported_arch),
                p.dangerSoft, p.danger, 0, 20, 10.5f, 999f));
        } else if (arm64Only) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_arm64_only),
                p.surfaceMuted, p.textSecondary, 0, 20, 10.5f, 999f));
        } else if (TemplateLogic.PRESET_ID_STARTER.equals(spec.id)) {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_recommended),
                selected ? p.accentPressed : p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        } else {
            titleRow.addView(UiKit.pill(this, I18n.t(S.tpl_badge_official),
                selected ? p.accentPressed : p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        }
        texts.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, sub, 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(3), 0, 0);
        texts.addView(subTv);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(12));
        row.addView(texts, tlp);

        if (selected) row.addView(UiKit.checkmark(this, p));
        return row;
    }

    private void applyTemplateNameSuggestion(TemplateLogic.TemplateSpec spec) {
        if (nameField == null || spec == null) return;
        String cur = nameField.getTrimmed();
        boolean canReplace = !userEditedName || cur.isEmpty()
            || (!lastSuggestedName.isEmpty() && cur.equals(lastSuggestedName));
        if (!canReplace) return;
        String base = spec.suggestedName != null ? spec.suggestedName.trim() : "";
        String next = base.isEmpty() ? "" : deduplicateSuggestedName(base);
        if (next.equals(nameField.getText())) {
            lastSuggestedName = next;
            return;
        }
        programmaticNameSync = true;
        try {
            nameField.setText(next);
            lastSuggestedName = next;
            userEditedName = false;
        } finally {
            programmaticNameSync = false;
        }
    }

    private String deduplicateSuggestedName(String base) {
        List<Instance> existing = InstanceStore.list(this);
        List<String> names = new ArrayList<>(existing.size());
        for (Instance inst : existing) {
            if (inst != null && inst.name != null) names.add(inst.name);
        }
        return BuiltinTemplates.deduplicateInstanceName(base, names);
    }

    private void applyTemplateUserSuggestion(TemplateLogic.TemplateSpec spec, boolean showToast) {
        if (userEditedUserMode || spec == null) return;
        boolean hasSuggestion = spec.fakeRoot != null || (spec.username != null && !spec.username.isEmpty());
        if (!hasSuggestion) {
            if (!userAppliedFromTemplate) return;
            programmaticUserSync = true;
            try {
                useRoot = false;
                usernameField.setText(GuestConfigLogic.DEFAULT_USERNAME);
                usernameField.setError(null);
                userAppliedFromTemplate = false;
                renderUserModeOptions();
            } finally {
                programmaticUserSync = false;
            }
            return;
        }
        programmaticUserSync = true;
        try {
            if (Boolean.TRUE.equals(spec.fakeRoot)) {
                useRoot = true;
                usernameField.setError(null);
                userAppliedFromTemplate = true;
                renderUserModeOptions();
                if (showToast) Toast.makeText(this, I18n.t(S.create_tpl_suggest_root), Toast.LENGTH_SHORT).show();
            } else if (spec.username != null && !spec.username.isEmpty()) {
                useRoot = false;
                usernameField.setText(spec.username);
                userAppliedFromTemplate = true;
                renderUserModeOptions();
                if (showToast) Toast.makeText(this, I18n.t(S.create_tpl_suggest_user, spec.username), Toast.LENGTH_SHORT).show();
            } else if (Boolean.FALSE.equals(spec.fakeRoot)) {
                useRoot = false;
                usernameField.setText(GuestConfigLogic.DEFAULT_USERNAME);
                usernameField.setError(null);
                userAppliedFromTemplate = true;
                renderUserModeOptions();
            }
        } finally {
            programmaticUserSync = false;
        }
    }

    private void applyTemplateBaseSuggestion(TemplateLogic.TemplateSpec spec, boolean showToast) {
        if (userEditedBaseProfile || spec == null) return;
        String suggested = spec.baseProfile != null ? spec.baseProfile : "";
        if (suggested.isEmpty()) {
            if (!baseAppliedFromTemplate) return;
            baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
            baseAppliedFromTemplate = false;
            renderBaseProfileOptions();
            return;
        }
        String norm = GuestConfigLogic.normalizeBaseProfile(suggested);
        boolean changed = !norm.equals(baseProfile);
        baseProfile = norm;
        baseAppliedFromTemplate = true;
        renderBaseProfileOptions();
        refreshTurnipGuide();
        if (showToast && changed) {
            Toast.makeText(this,
                GuestConfigLogic.BASE_PROFILE_CLI.equals(norm)
                    ? I18n.t(S.create_tpl_suggest_base_cli)
                    : I18n.t(S.create_tpl_suggest_base_desktop),
                Toast.LENGTH_SHORT).show();
        }
    }

    private void submitCreate() {
        if (creating) return;
        if (!validateUsernameInline(true)) {
            if (!advancedExpanded) setAdvancedExpanded(true);
            usernameField.edit.requestFocus();
            return;
        }
        String name = nameField.getTrimmed();
        String user = useRoot ? "" : GuestConfigLogic.sanitizeUsername(usernameField.getTrimmed());
        boolean mountSharedSsh = sharedSsh;
        String chosenBase = GuestConfigLogic.normalizeBaseProfile(baseProfile);
        TemplateLogic.TemplateSpec chosenTemplate = TemplateStore.find(getApplicationContext(), selectedTemplateId);

        creating = true;
        createBtn.setEnabled(false);
        createBtn.setAlpha(0.6f);

        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.create_progress_title),
            I18n.t(S.common_preparing), false, I18n.t(S.create_failed_title),
            (cancel, progress) -> InstanceProvisioner.createInstance(app, name, user, mountSharedSsh, chosenBase, progress),
            created -> {
                creating = false;
                Runnable openDetail = () -> {
                    if (!isAlive()) return;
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
            },
            null,
            e -> {
                creating = false;
                createBtn.setEnabled(true);
                createBtn.setAlpha(1f);
                AsyncActionRunner.showError(this, p, I18n.t(S.create_failed_title), e);
            });
    }
}
