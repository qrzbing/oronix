package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.TouchpadControllerActivity;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.platform.CastProtocolLogic;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.UpdateHubStore;

/**
 * Shared reusable guide and live status banner cards for All-Files Storage Permission,
 * Turnip driver setup, and External Display projection.
 */
public final class GuideBanners {
    private GuideBanners() {}

    static LinearLayout guideCard(Context ctx, UiKit.Palette p,
                                  int leadingIconRes, int leadingIconTint,
                                  String title, String badgeText, int badgeBg, int badgeFg,
                                  String message,
                                  String primaryLabel, int primaryIconRes, Runnable onPrimary,
                                  String secondaryLabel, Runnable onSecondary) {
        LinearLayout card = UiKit.surfaceCard(ctx, p, 20f, 16, 14);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        if (leadingIconRes != 0) {
            ImageView icon = new ImageView(ctx);
            icon.setImageResource(leadingIconRes);
            if (leadingIconTint != 0) icon.setImageTintList(ColorStateList.valueOf(leadingIconTint));
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(UiKit.dp(ctx, 18), UiKit.dp(ctx, 18));
            icLp.setMarginEnd(UiKit.dp(ctx, 8));
            head.addView(icon, icLp);
        }
        TextView titleTv = UiKit.text(ctx, title != null ? title : "", 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (badgeText != null && !badgeText.isEmpty()) {
            head.addView(UiKit.pill(ctx, badgeText,
                badgeBg != 0 ? badgeBg : p.accentSoft,
                badgeFg != 0 ? badgeFg : p.accentText,
                0, 22, 11f, 999f));
        }
        card.addView(head);

        boolean hasPrimary = primaryLabel != null && !primaryLabel.isEmpty() && onPrimary != null;
        boolean hasSecondary = secondaryLabel != null && !secondaryLabel.isEmpty() && onSecondary != null;
        boolean hasButtons = hasPrimary || hasSecondary;

        if (message != null && !message.isEmpty()) {
            TextView sub = UiKit.text(ctx, message, 12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, UiKit.dp(ctx, 6), 0, hasButtons ? UiKit.dp(ctx, 12) : 0);
            card.addView(sub);
        }

        if (hasButtons) {
            LinearLayout btns = UiKit.buttonRow(ctx);
            if (hasPrimary) {
                LinearLayout pri = UiKit.tonalButton(
                    ctx, primaryLabel, primaryIconRes, p.accentSoft, p.accentText, p.accentPressed);
                pri.setOnClickListener(v -> onPrimary.run());
                btns.addView(pri);
            }
            if (hasSecondary) {
                LinearLayout sec = UiKit.tonalButton(
                    ctx, secondaryLabel, 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
                sec.setOnClickListener(v -> onSecondary.run());
                btns.addView(sec, UiKit.lpWrap(ctx, hasPrimary ? 8 : 0, 0, 0, 0));
            }
            card.addView(btns);
        }
        return card;
    }

    static LinearLayout storagePermissionCard(Activity act, UiKit.Palette p,
                                              String title, String message, boolean showBadge,
                                              Runnable onEnable, Runnable onDismiss) {
        return guideCard(act, p, 0, 0,
            title != null ? title : I18n.t(S.main_storage_guide_title),
            showBadge ? I18n.t(S.main_not_granted) : null, p.accentSoft, p.accentText,
            message,
            I18n.t(S.main_go_enable), R.drawable.ic_shield, onEnable,
            onDismiss != null ? I18n.t(S.main_not_now) : null, onDismiss);
    }

    public static boolean maybeAddUnsupportedAbiBanner(Activity act, UiKit.Palette p, LinearLayout parent) {
        MirrorLogic.RuntimeAbiStatus abi = InstanceProvisioner.runtimeAbiStatus(act);
        if (abi.isSupported()) return false;
        String badge = abi.isTranslatedMismatch()
            ? (abi.effectiveAbi + " ≠ " + abi.packagedJanuxAbi)
            : abi.effectiveAbi;
        LinearLayout card = guideCard(act, p,
            R.drawable.ic_shield, p.danger,
            I18n.t(S.main_abi_unsupported_title),
            badge, p.dangerSoft, p.danger,
            InstanceProvisioner.unsupportedAbiMessage(act),
            I18n.t(S.launch_view_logs), 0,
            () -> act.startActivity(new Intent(act, LogActivity.class)),
            null, null);
        card.setBackground(UiKit.roundRectStroke(act, p.surface, p.danger, 1.5f, 20f));
        parent.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddStorageGuide(Activity act, UiKit.Palette p, LinearLayout parent,
                                        Instance instOrNull, Runnable onEnable, Runnable onDismissed) {
        if (SystemSettingsIntents.hasAllFilesAccess(act) || PrefsStore.isStorageHintDismissed(act)
                || !PrefsStore.usesExternalStorageBinds(act, instOrNull)) {
            return false;
        }
        boolean isGlobal = instOrNull == null;
        LinearLayout card = storagePermissionCard(act, p,
            I18n.t(isGlobal ? S.main_storage_guide_title : S.inst_storage_banner_title),
            I18n.t(isGlobal ? S.main_storage_guide_msg : S.inst_storage_banner_sub),
            isGlobal,
            onEnable,
            () -> {
                PrefsStore.setStorageHintDismissed(act, true);
                if (onDismissed != null) onDismissed.run();
            });
        parent.addView(card, UiKit.lpMatchWrap(act, isGlobal ? 12 : 10, 0));
        return true;
    }

    static LinearLayout turnipGuideCard(Activity act, UiKit.Palette p, String recommendedVariant,
                                        boolean hasHost, Runnable onDismiss) {
        return turnipGuideCardV2(act, p, recommendedVariant, "", hasHost, onDismiss);
    }

    static LinearLayout turnipGuideCardV2(Activity act, UiKit.Palette p,
                                          String channelLabel, String quirkNotice,
                                          boolean hasHost, Runnable onDismiss) {
        String safeChannel = (channelLabel != null && !channelLabel.trim().isEmpty())
            ? channelLabel.trim() : "GPU";
        String msg = hasHost
            ? I18n.t(S.turnip_guide_guest_v2_msg)
            : I18n.t(S.turnip_guide_host_v2_msg, safeChannel);
        if (quirkNotice != null && !quirkNotice.trim().isEmpty()) {
            msg = msg + "\n\n" + I18n.t(S.turnip_guide_quirk_notice_prefix, quirkNotice.trim());
        }
        String badge = (channelLabel != null && !channelLabel.trim().isEmpty())
            ? I18n.t(S.main_recommended_badge, channelLabel.trim()) : null;
        return guideCard(act, p, 0, 0,
            I18n.t(S.main_turnip_guide_title),
            badge, p.accentSoft, p.accentText,
            msg,
            I18n.t(hasHost ? S.main_turnip_guide_guest_btn : S.main_turnip_guide_host_btn),
            R.drawable.ic_download,
            () -> act.startActivity(TurnipActivity.intent(act, !hasHost, null)),
            onDismiss != null ? I18n.t(S.main_not_now) : null,
            onDismiss);
    }

    public static boolean maybeAddTurnipGuide(Activity act, UiKit.Palette p, LinearLayout parent,
                                              GpuCatalogLogic.DeviceMatchResult match, List<Instance> instances,
                                              Runnable onDismissed) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())
                || match == null || !match.supported
                || PrefsStore.isTurnipHintDismissed(act)) {
            return false;
        }
        TurnipLogic.HostGpuState hostState = TurnipStore.probeHostGpuState(act);
        boolean hasHost = hostState == TurnipLogic.HostGpuState.READY_IDLE
            || hostState == TurnipLogic.HostGpuState.ACTIVE_DMABUF;
        if (hasHost) {
            if (instances == null || instances.isEmpty()) return false;
            boolean hasGuestConsumer = false;
            for (Instance inst : instances) {
                if (inst == null) continue;
                String explicitMode = GuestConfigLogic.normalizeExplicitGuestGpuMode(inst.guestGpuMode);
                boolean hasPinnedPack = inst.guestGpuPackId != null
                    && GpuCatalogLogic.isValidPackId(inst.guestGpuPackId.trim());
                String mode = !explicitMode.isEmpty()
                    ? explicitMode
                    : GuestConfigLogic.resolveLegacyGuestGpuMode("", inst.effectiveBaseProfile(), hasPinnedPack);
                if (!GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
                    hasGuestConsumer = true;
                    break;
                }
            }
            if (!hasGuestConsumer) return false;
            if (GuestGpuStore.readCurrentPack(act) != null
                    || !PrefsStore.getVkIcd(act).isEmpty()
                    || TurnipStore.countInstancesWithGuestTurnip(act, instances) > 0) {
                return false;
            }
        }
        GpuCatalogLogic.CatalogV2 cat = TurnipRepo.peekCachedCatalogV2(act);
        String chLabel = GpuCatalogLogic.channelDisplayName(cat, match.channelId);
        List<String> notices = match.notices(I18n.isChinese());
        String firstNotice = !notices.isEmpty() ? notices.get(0) : "";
        LinearLayout card = turnipGuideCardV2(act, p, chLabel, firstNotice, hasHost, () -> {
            PrefsStore.setTurnipHintDismissed(act, true);
            if (onDismissed != null) onDismissed.run();
        });
        parent.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddWsiMissingBanner(Activity act, UiKit.Palette p, LinearLayout parent,
                                                   UpdateHubStore.HubSnapshot snap) {
        if (snap == null || snap.gpuSummary == null || snap.gpuSummary.missingWsiInstanceCount <= 0) {
            return false;
        }
        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        int amberStroke = p.dark ? 0xFFD97706 : 0xFFF59E0B;
        int count = snap.gpuSummary.missingWsiInstanceCount;
        LinearLayout card = guideCard(act, p,
            R.drawable.ic_shield, amberFg,
            I18n.t(S.turnip_wsi_missing_title),
            I18n.t(S.turnip_wsi_missing_pill), amberBg, amberFg,
            I18n.t(S.turnip_wsi_missing_banner_home, count),
            I18n.t(S.turnip_wsi_update_base_btn), R.drawable.ic_refresh,
            () -> act.startActivity(ComponentsActivity.intent(act)),
            I18n.t(S.main_set_gpu_drivers),
            () -> act.startActivity(TurnipActivity.intent(act, false, null)));
        card.setBackground(UiKit.roundRectStroke(act, p.surface, amberStroke, 1.5f, 20f));
        parent.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddExternalDisplayBanner(Activity act, UiKit.Palette p, LinearLayout parent) {
        ExternalDisplayController edc = ExternalDisplayController.getInstance();
        boolean projecting = ExternalDisplayController.isProjecting();
        boolean connected = edc.hasAvailableDisplay();
        if (!projecting && !connected) return false;

        String dispLabel = edc.connectedDisplayLabel();
        if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);

        LinearLayout card = guideCard(act, p,
            R.drawable.ic_display, projecting ? p.greenPillText : p.accentText,
            I18n.t(S.ext_banner_title),
            I18n.t(projecting ? S.ext_status_projecting : S.ext_status_connected),
            projecting ? p.greenPill : p.accentSoft,
            projecting ? p.greenPillText : p.accentText,
            projecting ? I18n.t(S.ext_banner_projecting_sub, dispLabel) : I18n.t(S.ext_banner_idle_sub, dispLabel),
            null, 0, null, null, null);
        card.addView(externalDisplayButtons(act, p, edc, projecting, true), UiKit.lpMatchWrap(act, 12, 0));
        parent.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddAquicastBanner(Activity act, UiKit.Palette p, LinearLayout parent) {
        boolean running = CastServer.isRunning();
        boolean lan = CastServer.isLanHttpActive();
        int clientCount = CastServer.connectedClientCount();
        boolean connected = clientCount > 0;
        String peer = CastServer.connectedPeerAddress();
        int state = CastProtocolLogic.classifyBannerState(running, lan, connected, peer);
        if (state == CastProtocolLogic.BANNER_HIDDEN) return false;

        int port = CastServer.activePort();
        int wins = CastServer.activeWindowCount();
        String lanIp = CastServer.cachedLanIp();
        String lanHost = !lanIp.isEmpty() ? lanIp : "0.0.0.0";
        String peerLabel = !peer.isEmpty() ? peer : lanHost;

        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        int amberStroke = p.dark ? 0xFFD97706 : 0xFFF59E0B;

        int iconTint;
        String badge;
        int badgeBg, badgeFg;
        String msg;
        int borderStroke = 0;

        switch (state) {
            case CastProtocolLogic.BANNER_REMOTE_CONNECTED:
                iconTint = p.danger;
                badge = clientCount > 1
                    ? I18n.t(S.main_cast_badge_remote_warn_multi, clientCount)
                    : I18n.t(S.main_cast_badge_remote_warn);
                badgeBg = p.dangerSoft;
                badgeFg = p.danger;
                borderStroke = p.danger;
                if (clientCount > 1) {
                    msg = lan
                        ? I18n.t(S.main_cast_banner_remote_connected_multi, clientCount, peerLabel, wins)
                        : I18n.t(S.main_cast_banner_remote_peer_connected_multi, clientCount, port, peerLabel, wins);
                } else {
                    msg = lan
                        ? I18n.t(S.main_cast_banner_remote_connected, peerLabel, wins)
                        : I18n.t(S.main_cast_banner_remote_peer_connected, peerLabel, port, wins);
                }
                break;
            case CastProtocolLogic.BANNER_LAN_LISTENING:
                iconTint = amberFg;
                badge = I18n.t(S.main_cast_badge_lan_warn);
                badgeBg = amberBg;
                badgeFg = amberFg;
                borderStroke = amberStroke;
                msg = I18n.t(S.main_cast_banner_lan_listening, lanHost, port);
                break;
            case CastProtocolLogic.BANNER_LOOPBACK_CONNECTED:
                iconTint = p.greenPillText;
                badge = clientCount > 1
                    ? I18n.t(S.main_cast_badge_connected_multi, clientCount)
                    : I18n.t(S.main_cast_badge_connected);
                badgeBg = p.greenPill;
                badgeFg = p.greenPillText;
                msg = clientCount > 1
                    ? I18n.t(S.main_cast_banner_local_connected_multi, clientCount, port, wins)
                    : I18n.t(S.main_cast_banner_local_connected, port, wins);
                break;
            default:
                iconTint = p.accentText;
                badge = I18n.t(S.main_cast_badge_local, port);
                badgeBg = p.accentSoft;
                badgeFg = p.accentText;
                msg = I18n.t(S.main_cast_banner_local_listening, port);
                break;
        }

        LinearLayout card = guideCard(act, p,
            R.drawable.ic_display, iconTint,
            I18n.t(S.main_cast_banner_title),
            badge, badgeBg, badgeFg,
            msg,
            null, 0, null, null, null);
        if (borderStroke != 0) {
            card.setBackground(UiKit.roundRectStroke(act, p.surface, borderStroke, 1.5f, 20f));
        }

        LinearLayout btns = UiKit.buttonRow(act);
        LinearLayout stopBtn = UiKit.tonalButton(act, I18n.t(S.main_cast_banner_btn_stop),
            R.drawable.ic_close, p.dangerSoft, p.danger, p.surfacePressed);
        stopBtn.setOnClickListener(v -> LinuxService.stopCast(act));
        btns.addView(stopBtn);

        String copyTarget = (lan && CastServer.lanLaunchUrl() != null)
            ? CastServer.lanLaunchUrl() : CastServer.launchUrl();
        String copyToast = (lan && CastServer.lanLaunchUrl() != null)
            ? I18n.t(S.setsec_cast_copied_lan_url) : I18n.t(S.setsec_cast_copied_url);
        if (copyTarget != null && !copyTarget.isEmpty()) {
            LinearLayout copyBtn = UiKit.tonalButton(act, I18n.t(S.main_cast_banner_btn_copy),
                R.drawable.ic_copy, p.accentSoft, p.accentText, p.accentPressed);
            copyBtn.setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Aquicast URL", copyTarget));
                    Toast.makeText(act, copyToast, Toast.LENGTH_SHORT).show();
                }
            });
            btns.addView(copyBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        }

        LinearLayout cfgBtn = UiKit.tonalButton(act, I18n.t(S.main_tab_settings),
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        cfgBtn.setOnClickListener(v -> act.startActivity(
            SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_AQUICAST)));
        btns.addView(cfgBtn, UiKit.lpWrap(act, 8, 0, 0, 0));

        card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
        parent.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    static LinearLayout externalDisplayStatusCard(Activity act, UiKit.Palette p) {
        ExternalDisplayController edc = ExternalDisplayController.getInstance();
        boolean projecting = ExternalDisplayController.isProjecting();
        boolean connected = edc.hasAvailableDisplay();
        ExternalDisplayLogic.DisplaySpec disp = projecting
            ? edc.getActiveDisplay()
            : edc.getPrimaryAvailableDisplay();
        ExternalDisplayLogic.ExternalViewport vp = projecting ? edc.getActiveViewport() : null;

        String badge = projecting
            ? I18n.t(S.ext_status_projecting)
            : (connected ? I18n.t(S.ext_status_connected) : I18n.t(S.setsec_ext_status_none));
        int badgeBg = projecting ? p.greenPill : (connected ? p.accentSoft : p.surfaceMuted);
        int badgeFg = projecting ? p.greenPillText : (connected ? p.accentText : p.textSecondary);

        String bodyTxt;
        if (projecting) {
            String dispLabel = (disp != null && disp.physW > 0) ? disp.shortLabel() : edc.connectedDisplayLabel();
            if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);
            if (vp != null && vp.effectivePhysW() > 0 && vp.effectivePhysH() > 0) {
                bodyTxt = dispLabel + "\n" + I18n.t(S.setsec_ext_status_viewport,
                    vp.effectivePhysW(), vp.effectivePhysH(), vp.logicalW(), vp.logicalH());
            } else {
                bodyTxt = dispLabel;
            }
        } else if (connected) {
            String dispLabel = (disp != null && disp.physW > 0) ? disp.shortLabel() : edc.connectedDisplayLabel();
            if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);
            bodyTxt = dispLabel + "\n" + I18n.t(S.setsec_ext_status_ready_sub);
        } else {
            bodyTxt = I18n.t(S.setsec_ext_status_none_sub);
        }

        LinearLayout card = UiKit.surfaceCard(act, p);
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(act, I18n.t(S.setsec_ext_status_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(act, badge, badgeBg, badgeFg, 0, 24, 11.5f, 999f));
        card.addView(head);

        TextView bodyTv = UiKit.text(act, bodyTxt, 13f, p.textSecondary, UiKit.SANS);
        bodyTv.setPadding(0, UiKit.dp(act, 6), 0, (projecting || connected) ? UiKit.dp(act, 12) : 0);
        card.addView(bodyTv);

        if (projecting || connected) {
            card.addView(externalDisplayButtons(act, p, edc, projecting, false));
        }
        return card;
    }

    private static LinearLayout externalDisplayButtons(Activity act, UiKit.Palette p,
                                                       ExternalDisplayController edc,
                                                       boolean projecting, boolean showSettingsButton) {
        LinearLayout btns = UiKit.buttonRow(act);
        if (projecting) {
            LinearLayout openPad = UiKit.tonalButton(act, I18n.t(S.ext_btn_open_touchpad),
                R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
            openPad.setOnClickListener(v -> {
                Intent i = new Intent(act, TouchpadControllerActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                act.startActivity(i);
            });
            btns.addView(openPad);
            LinearLayout stopBtn = UiKit.tonalButton(act, I18n.t(S.ext_btn_return_phone),
                0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            stopBtn.setOnClickListener(v -> edc.stopProjection(true));
            btns.addView(stopBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        } else {
            LinearLayout startBtn = UiKit.tonalButton(act, I18n.t(S.ext_btn_project),
                R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
            startBtn.setOnClickListener(v -> edc.startProjection(act, 0, 0));
            btns.addView(startBtn);
            if (showSettingsButton) {
                LinearLayout cfgBtn = UiKit.tonalButton(act, I18n.t(S.main_tab_settings),
                    0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
                cfgBtn.setOnClickListener(v -> act.startActivity(
                    SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_EXT_DISPLAY)));
                btns.addView(cfgBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
            }
        }
        return btns;
    }
}
