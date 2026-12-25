package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.ui.LogActivity;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

/**
 * UI components for rc=137 SIGKILL diagnosis, battery whitelist guidance,
 * operation error diagnosis routing, and the Settings -> Reliability section.
 */
public final class ReliabilityUi {
    private ReliabilityUi() {}

    public static String verdictTitle(ReliabilityLogic.Diagnosis diag, ReliabilityLogic.AppExitHint hint) {
        if (hint == ReliabilityLogic.AppExitHint.OOM) {
            return I18n.t(S.rel_verdict_app_oom);
        }
        if (hint == ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER) {
            return I18n.t(S.rel_verdict_app_battery);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_BG_KILL) {
            return I18n.t(S.rel_verdict_app_oem_bg);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL) {
            return I18n.t(S.rel_verdict_app_oem_wakelock);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP) {
            return I18n.t(S.rel_verdict_app_oem_swipe);
        }
        if (diag == null) return I18n.t(S.rel_verdict_unknown);
        switch (diag.verdict) {
            case PHANTOM_PROCESS_LIKELY: return I18n.t(S.rel_verdict_phantom);
            case OOM_LMKD_LIKELY: return I18n.t(S.rel_verdict_oom);
            case OEM_BG_KILL: return I18n.t(S.rel_verdict_app_oem_bg);
            case OEM_WAKELOCK_KILL: return I18n.t(S.rel_verdict_app_oem_wakelock);
            case OEM_SWIPE_FORCE_STOP: return I18n.t(S.rel_verdict_app_oem_swipe);
            default: return I18n.t(S.rel_verdict_unknown);
        }
    }

    static String terminalBannerText(ReliabilityMonitor.Incident inc) {
        if (inc == null || inc.diagnosis == null) return I18n.t(S.rel_banner_term_unknown);
        switch (inc.diagnosis.verdict) {
            case PHANTOM_PROCESS_LIKELY: return I18n.t(S.rel_banner_term_phantom);
            case OOM_LMKD_LIKELY: return I18n.t(S.rel_banner_term_oom);
            default: return I18n.t(S.rel_banner_term_unknown);
        }
    }

    public static String phantomShortStatusLabel(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) {
            return computeHealthBadgeLabel(ReliabilityMonitor.sampleComputeHealth(ctx));
        }
        int st = ReliabilityMonitor.readPhantomMonitorSetting(ctx);
        if (st == ReliabilityLogic.PHANTOM_SETTING_DISABLED) return I18n.t(S.rel_phantom_status_off);
        if (st == ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT) return I18n.t(S.rel_phantom_status_on);
        return I18n.t(S.rel_phantom_status_unknown, Build.VERSION.SDK_INT);
    }

    static String thermalStatusLabel(int thermalStatus) {
        switch (thermalStatus) {
            case ReliabilityLogic.THERMAL_NONE: return I18n.t(S.rel_thermal_none);
            case ReliabilityLogic.THERMAL_LIGHT: return I18n.t(S.rel_thermal_light);
            case ReliabilityLogic.THERMAL_MODERATE: return I18n.t(S.rel_thermal_moderate);
            case ReliabilityLogic.THERMAL_SEVERE: return I18n.t(S.rel_thermal_severe);
            case ReliabilityLogic.THERMAL_CRITICAL:
            case ReliabilityLogic.THERMAL_EMERGENCY:
            case ReliabilityLogic.THERMAL_SHUTDOWN: return I18n.t(S.rel_thermal_critical);
            default: return I18n.t(S.rel_thermal_unknown);
        }
    }

    static String computeHealthBadgeLabel(ReliabilityLogic.ComputeStatus st) {
        ReliabilityLogic.ComputeHealth lvl = st != null ? st.level : ReliabilityLogic.ComputeHealth.OK;
        switch (lvl) {
            case LOW_RAM: return I18n.t(S.rel_health_low_ram);
            case THROTTLING: return I18n.t(S.rel_health_throttling);
            case WARM: return I18n.t(S.rel_health_warm);
            default: return I18n.t(S.rel_health_ok);
        }
    }

    public static LinearLayout computeHealthPill(Context ctx, UiKit.Palette p, ReliabilityLogic.ComputeStatus st) {
        ReliabilityLogic.ComputeHealth lvl = st != null ? st.level : ReliabilityLogic.ComputeHealth.OK;
        int bg, fg;
        if (lvl == ReliabilityLogic.ComputeHealth.LOW_RAM || lvl == ReliabilityLogic.ComputeHealth.THROTTLING) {
            bg = p.dangerSoft;
            fg = p.danger;
        } else if (lvl == ReliabilityLogic.ComputeHealth.WARM) {
            bg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
            fg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        } else {
            bg = p.greenPill;
            fg = p.greenPillText;
        }
        return UiKit.pill(ctx, computeHealthBadgeLabel(st), bg, fg, 0, 22, 11f, 999f);
    }

    public static String formatComputeHealthSummary(ReliabilityLogic.ComputeStatus st, boolean compact) {
        String ramPart;
        if (st != null && st.availMemBytes > 0L) {
            if (!compact && st.totalMemBytes > 0L) {
                ramPart = I18n.t(S.rel_health_ram_of_total,
                    InstanceStore.formatBytes(st.availMemBytes),
                    InstanceStore.formatBytes(st.totalMemBytes));
            } else {
                ramPart = I18n.t(S.rel_health_ram_free, InstanceStore.formatBytes(st.availMemBytes));
            }
        } else {
            ramPart = I18n.t(S.rel_health_ram_unknown);
        }
        if (st != null && st.thermalStatus >= 0) {
            return ramPart + " · " + I18n.t(S.rel_health_thermal, thermalStatusLabel(st.thermalStatus));
        }
        return ramPart;
    }

    public static String wakeLockShortStatus(boolean enabled, boolean held) {
        if (!enabled) return I18n.t(S.rel_wakelock_short_off);
        return I18n.t(held ? S.rel_wakelock_short_active : S.rel_wakelock_short_standby);
    }

    public static GuestCommandRunner.GuestCommandException findGuestCommandException(Throwable t) {
        int depth = 0;
        Throwable cur = t;
        while (cur != null && depth++ < 8) {
            if (cur instanceof GuestCommandRunner.GuestCommandException) {
                return (GuestCommandRunner.GuestCommandException) cur;
            }
            cur = cur.getCause();
        }
        return null;
    }

    /* ======================== HOME CARDS ======================== */

    public static boolean maybeAddIncidentCard(Activity act, UiKit.Palette p, LinearLayout col, Runnable onChanged) {
        ReliabilityMonitor.Incident inc = ReliabilityMonitor.latestIncident();
        if (inc == null || inc.diagnosis == null
                || inc.diagnosis.verdict == ReliabilityLogic.Verdict.USER_STOPPED) {
            return false;
        }
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRectStroke(act, p.surface, p.danger, 1f, 20f));
        card.setPadding(dp(act, 16), dp(act, 14), dp(act, 16), dp(act, 14));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(act, verdictTitle(inc.diagnosis, inc.appExitHint),
            15f, p.textPrimary, UiKit.SANS_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(act, 8));
        head.addView(title, tlp);
        head.addView(UiKit.pill(act,
            I18n.t(inc.isAppPostMortem() ? S.rel_home_postmortem_badge : S.rel_home_incident_badge),
            p.dangerSoft, p.danger, 0, 22, 11f, 999f));
        card.addView(head);

        String subTxt = I18n.t(S.rel_home_incident_sub, inc.sourceLabel, inc.diagnosis.telemetrySummary);
        TextView sub = UiKit.text(act, subTxt, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(act, 6), 0, dp(act, 12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout fixBtn = UiKit.tonalButton(act, I18n.t(S.rel_btn_diagnose_fix), R.drawable.ic_shield,
            p.accentSoft, p.accentText, p.accentPressed);
        fixBtn.setOnClickListener(v -> showSigkillDialog(act, p, inc, onChanged));
        btns.addView(fixBtn);

        LinearLayout dismissBtn = UiKit.tonalButton(act, I18n.t(S.rel_btn_dismiss), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        dismissBtn.setOnClickListener(v -> {
            ReliabilityMonitor.acknowledgeIncident(inc.id);
            if (onChanged != null) onChanged.run();
        });
        btns.addView(dismissBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        card.addView(btns);

        col.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    public static boolean maybeAddBatteryGuide(Activity act, UiKit.Palette p, LinearLayout col,
                                        int instanceCount, int runningCount,
                                        boolean hasStorageGuide, boolean hasTurnipGuide,
                                        Runnable onOpenSettings, Runnable onDismissed) {
        boolean ignored = SystemSettingsIntents.isIgnoringBatteryOptimizations(act);
        boolean dismissed = PrefsStore.isBatteryHintDismissed(act);
        if (!ReliabilityLogic.shouldShowBatteryGuide(
                ignored, dismissed, instanceCount, runningCount, hasStorageGuide, hasTurnipGuide)) {
            return false;
        }
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(act, p.surface, 20f));
        card.setPadding(dp(act, 16), dp(act, 14), dp(act, 16), dp(act, 14));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(act, I18n.t(S.rel_battery_guide_title), 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(act, I18n.t(S.rel_battery_guide_badge),
            p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        TextView sub = UiKit.text(act, I18n.t(S.rel_battery_guide_msg), 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(act, 6), 0, dp(act, 12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout go = UiKit.tonalButton(act, I18n.t(S.main_go_enable), R.drawable.ic_shield,
            p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> {
            if (onOpenSettings != null) onOpenSettings.run();
            else SystemSettingsIntents.openBatteryOptimizationSettings(act);
        });
        btns.addView(go);

        LinearLayout skip = UiKit.tonalButton(act, I18n.t(S.main_not_now), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        skip.setOnClickListener(v -> {
            PrefsStore.setBatteryHintDismissed(act, true);
            if (onDismissed != null) onDismissed.run();
        });
        btns.addView(skip, UiKit.lpWrap(act, 8, 0, 0, 0));
        card.addView(btns);

        col.addView(card, UiKit.lpMatchWrap(act, 12, 0));
        return true;
    }

    /* ======================== DIAGNOSIS & ERROR DIALOGS ======================== */

    public static void showSigkillDialog(Activity act, UiKit.Palette p, ReliabilityMonitor.Incident inc) {
        showSigkillDialog(act, p, inc, null);
    }

    static void showSigkillDialog(Activity act, UiKit.Palette p, ReliabilityMonitor.Incident inc,
                                  Runnable onDismiss) {
        if (act == null || act.isFinishing() || act.isDestroyed() || inc == null) return;
        ReliabilityLogic.Diagnosis diag = inc.diagnosis;
        if (diag == null) return;

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        /* Verdict & confidence header */
        LinearLayout verdictBox = new LinearLayout(act);
        verdictBox.setOrientation(LinearLayout.VERTICAL);
        verdictBox.setBackground(UiKit.roundRect(act, p.bg, 14f));
        verdictBox.setPadding(dp(act, 12), dp(act, 12), dp(act, 12), dp(act, 12));

        LinearLayout vHead = new LinearLayout(act);
        vHead.setOrientation(LinearLayout.HORIZONTAL);
        vHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView vTitle = UiKit.text(act, verdictTitle(diag, inc.appExitHint),
            14.5f, p.textPrimary, UiKit.SANS_BOLD);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vlp.setMarginEnd(dp(act, 6));
        vHead.addView(vTitle, vlp);

        int confBg, confFg;
        String confLbl;
        if (diag.confidence == ReliabilityLogic.Confidence.HIGH) {
            confBg = p.dangerSoft; confFg = p.danger; confLbl = I18n.t(S.rel_confidence_high);
        } else if (diag.confidence == ReliabilityLogic.Confidence.MEDIUM) {
            confBg = p.accentSoft; confFg = p.accentText; confLbl = I18n.t(S.rel_confidence_medium);
        } else {
            confBg = p.surfaceMuted; confFg = p.textSecondary; confLbl = I18n.t(S.rel_confidence_low);
        }
        vHead.addView(UiKit.pill(act, confLbl, confBg, confFg, 0, 20, 10.5f, 999f));
        verdictBox.addView(vHead);

        if (!inc.sourceLabel.isEmpty()) {
            TextView srcTv = UiKit.text(act, I18n.t(S.rel_diag_sub_source, inc.sourceLabel),
                12f, p.textTertiary, UiKit.SANS_MED);
            srcTv.setPadding(0, dp(act, 4), 0, 0);
            verdictBox.addView(srcTv);
        }

        TextView expTv = UiKit.text(act, explainText(diag, inc.appExitHint), 13f, p.textSecondary, UiKit.SANS);
        expTv.setLineSpacing(dp(act, 2), 1f);
        expTv.setPadding(0, dp(act, 6), 0, 0);
        verdictBox.addView(expTv);
        body.addView(verdictBox, UiKit.lpMatchWrap(act, 0, 10));

        /* Actionable Fixes (decoupled from verdict) */
        boolean showOemBgFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_BG_KILL
            || diag.verdict == ReliabilityLogic.Verdict.OEM_BG_KILL;
        boolean showOemWakeLockFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL
            || diag.verdict == ReliabilityLogic.Verdict.OEM_WAKELOCK_KILL;
        boolean showOemSwipeFix = inc.appExitHint == ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP
            || diag.verdict == ReliabilityLogic.Verdict.OEM_SWIPE_FORCE_STOP;
        boolean hasAnyAction = showOemBgFix || showOemWakeLockFix || showOemSwipeFix
            || diag.showPhantomFix || diag.showBatteryOptFix || diag.showOomTips;
        if (hasAnyAction) {
            TextView secAct = UiKit.text(act, I18n.t(S.rel_diag_sec_actions),
                12.5f, p.textSecondary, UiKit.SANS_BOLD);
            secAct.setPadding(dp(act, 2), dp(act, 2), dp(act, 2), dp(act, 6));
            body.addView(secAct);
        }

        if (showOemBgFix) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_oem_bg_title),
                I18n.t(S.rel_diag_fix_oem_bg_sub));
            LinearLayout appInfoBtn = compactButton(act, I18n.t(S.rel_btn_open_app_info),
                p.accentSoft, p.accentText, p.accentPressed);
            appInfoBtn.setOnClickListener(v -> openAppInfoSettings(act));
            card.addView(appInfoBtn, UiKit.lpWrap(act, 0, 10, 0, 0));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        if (showOemWakeLockFix) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_oem_wakelock_title),
                I18n.t(S.rel_diag_fix_oem_wakelock_sub));
            LinearLayout appInfoBtn = compactButton(act, I18n.t(S.rel_btn_open_app_info),
                p.accentSoft, p.accentText, p.accentPressed);
            appInfoBtn.setOnClickListener(v -> openAppInfoSettings(act));
            card.addView(appInfoBtn, UiKit.lpWrap(act, 0, 10, 0, 0));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        if (showOemSwipeFix) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_oem_swipe_title),
                I18n.t(S.rel_diag_fix_oem_swipe_sub));
            LinearLayout appInfoBtn = compactButton(act, I18n.t(S.rel_btn_open_app_info),
                p.accentSoft, p.accentText, p.accentPressed);
            appInfoBtn.setOnClickListener(v -> openAppInfoSettings(act));
            card.addView(appInfoBtn, UiKit.lpWrap(act, 0, 10, 0, 0));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        if (diag.showPhantomFix) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_phantom_title),
                I18n.t(diag.useLegacyApi31Adb ? S.rel_diag_fix_phantom_sub_31 : S.rel_diag_fix_phantom_sub_32));
            String adbCmd = ReliabilityLogic.adbPhantomFixCommand(Build.VERSION.SDK_INT >= 31 ? Build.VERSION.SDK_INT : 32);
            if (!adbCmd.isEmpty()) {
                TextView cmdTv = UiKit.text(act, adbCmd, 11.5f, p.textPrimary, Typeface.MONOSPACE);
                cmdTv.setBackground(UiKit.roundRect(act, p.surface, 8f));
                cmdTv.setPadding(dp(act, 8), dp(act, 6), dp(act, 8), dp(act, 6));
                card.addView(cmdTv, UiKit.lpMatchWrap(act, 8, 0));
            }
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (!diag.useLegacyApi31Adb) {
                LinearLayout devBtn = compactButton(act, I18n.t(S.rel_btn_open_dev_opts),
                    p.accentSoft, p.accentText, p.accentPressed);
                devBtn.setOnClickListener(v -> openDeveloperOptionsOrGuide(act, p));
                row.addView(devBtn);
            }
            LinearLayout copyBtn = compactButton(act, I18n.t(S.rel_btn_copy_adb),
                p.surfaceMuted, p.textPrimary, p.surfacePressed);
            copyBtn.setOnClickListener(v -> copyAdbCommand(act, Build.VERSION.SDK_INT >= 31 ? Build.VERSION.SDK_INT : 32));
            row.addView(copyBtn, UiKit.lpWrap(act, row.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
            card.addView(row, UiKit.lpMatchWrap(act, 10, 0));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        if (diag.showBatteryOptFix) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_battery_title),
                I18n.t(S.rel_diag_fix_battery_sub));
            LinearLayout batBtn = compactButton(act, I18n.t(S.rel_btn_open_battery),
                p.accentSoft, p.accentText, p.accentPressed);
            batBtn.setOnClickListener(v -> SystemSettingsIntents.openBatteryOptimizationSettings(act));
            card.addView(batBtn, UiKit.lpWrap(act, 0, 10, 0, 0));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        if (diag.showOomTips) {
            LinearLayout card = actionCard(act, p, I18n.t(S.rel_diag_fix_oom_title),
                I18n.t(S.rel_diag_fix_oom_sub));
            body.addView(card, UiKit.lpMatchWrap(act, 0, 8));
        }

        /* Telemetry footer */
        TextView telHdr = UiKit.text(act, I18n.t(S.rel_diag_sec_telemetry),
            12f, p.textTertiary, UiKit.SANS_MED);
        telHdr.setPadding(dp(act, 2), dp(act, 4), dp(act, 2), dp(act, 4));
        body.addView(telHdr);

        StringBuilder tel = new StringBuilder(diag.telemetrySummary);
        if (!inc.detailNote.isEmpty()) {
            if (tel.length() > 0) tel.append("\n\n");
            tel.append(inc.detailNote);
        }
        TextView telTv = UiKit.text(act, tel.toString(), 11f, p.textSecondary, Typeface.MONOSPACE);
        telTv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        telTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        body.addView(telTv, UiKit.lpMatchWrap(act, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(act, 0.65f);
        sv.addView(body);

        String dlgTitle = I18n.t(inc.isAppPostMortem() ? S.rel_diag_postmortem_title : S.rel_diag_dialog_title);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, dlgTitle, sv);
        sd.addAction(I18n.t(S.rel_btn_open_reliability), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
            sd.dismiss();
            act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_RELIABILITY));
        });
        sd.addAction(I18n.t(S.common_close), p.accentSoft, p.accentText, p.accentPressed, () -> {
            ReliabilityMonitor.acknowledgeIncident(inc.id);
            sd.dismiss();
            if (onDismiss != null) onDismiss.run();
        });
        sd.show();
    }

    public static void showOperationErrorDialog(Activity act, UiKit.Palette p, String title,
                                         Throwable error, Runnable onDismiss) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String msg = (error != null && error.getMessage() != null && !error.getMessage().isEmpty())
            ? error.getMessage()
            : (error != null ? error.toString() : I18n.t(S.tapply_unknown_error));

        GuestCommandRunner.GuestCommandException gce = findGuestCommandException(error);
        boolean isSigkill = gce != null && gce.exitCode == 137
            && (gce.diagnosis == null || gce.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED);

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView msgTv = UiKit.text(act, msg, 13.5f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(act, 2.5f), 1f);
        body.addView(msgTv);

        ReliabilityMonitor.Incident sigInc = null;
        if (isSigkill) {
            sigInc = gce.incident;
            if (sigInc == null && gce.diagnosis != null) {
                sigInc = new ReliabilityMonitor.Incident(0L, System.currentTimeMillis(),
                    "guest", "", 137, true, gce.diagnosis, ReliabilityLogic.AppExitHint.NONE, msg);
            }
            if (sigInc == null) {
                sigInc = ReliabilityMonitor.findRecentIncident(null, 15_000L);
            }
            if (sigInc != null) {
                TextView hintTv = UiKit.text(act,
                    I18n.t(S.rel_op_err_sigkill_hint, verdictTitle(sigInc.diagnosis, sigInc.appExitHint)),
                    13f, p.danger, UiKit.SANS_MED);
                hintTv.setBackground(UiKit.roundRect(act, p.dangerSoft, 10f));
                hintTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
                body.addView(hintTv, UiKit.lpMatchWrap(act, 10, 0));
            }
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.55f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, title, sv);
        if (onDismiss != null) sd.dialog.setCancelable(false);
        final ReliabilityMonitor.Incident finalInc = sigInc;
        if (finalInc != null) {
            sd.addAction(I18n.t(S.rel_btn_diagnose_fix), p.dangerSoft, p.danger, p.surfacePressed, () -> {
                sd.dismiss();
                showSigkillDialog(act, p, finalInc, onDismiss);
            });
        }
        sd.addAction(I18n.t(S.common_ok), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            if (onDismiss != null) onDismiss.run();
        });
        sd.show();
    }

    /* ======================== SETTINGS -> RELIABILITY SECTION ======================== */

    public static void renderReliabilitySection(Activity act, UiKit.Palette p, UiKit.SubPage page, Runnable onRefresh) {
        page.setTitle(I18n.t(S.rel_page_title));
        page.setSubtitle(I18n.t(S.rel_page_sub));

        /* 1. Phantom Process Limit & Live Process Count */
        page.col.addView(UiKit.sectionHeader(act, p, I18n.t(S.rel_sec_phantom)));
        LinearLayout phantomCard = UiKit.groupedCard(act, p);

        int sdk = Build.VERSION.SDK_INT;
        int setting = ReliabilityMonitor.readPhantomMonitorSetting(act);
        String stLabel;
        String stSub;
        int pillBg, pillFg;
        if (sdk < 31) {
            stLabel = I18n.t(S.rel_phantom_status_off);
            stSub = I18n.t(S.rel_phantom_status_sub_legacy);
            pillBg = p.greenPill; pillFg = p.greenPillText;
        } else if (setting == ReliabilityLogic.PHANTOM_SETTING_DISABLED) {
            stLabel = I18n.t(S.rel_phantom_status_off);
            stSub = I18n.t(S.rel_phantom_status_sub_off);
            pillBg = p.greenPill; pillFg = p.greenPillText;
        } else if (sdk == 31) {
            stLabel = I18n.t(S.rel_phantom_status_unknown, sdk);
            stSub = I18n.t(S.rel_phantom_status_sub_api31);
            pillBg = p.dangerSoft; pillFg = p.danger;
        } else if (setting == ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT) {
            stLabel = I18n.t(S.rel_phantom_status_on);
            stSub = I18n.t(S.rel_phantom_status_sub_on);
            pillBg = p.dangerSoft; pillFg = p.danger;
        } else {
            stLabel = I18n.t(S.rel_phantom_status_unknown, sdk);
            stSub = I18n.t(S.rel_phantom_status_sub_on);
            pillBg = p.surfaceMuted; pillFg = p.textSecondary;
        }
        phantomCard.addView(UiKit.settingsRow(act, p, I18n.t(S.rel_phantom_status_title), stSub,
            UiKit.pill(act, stLabel, pillBg, pillFg, 0, 24, 11.5f, 999f), null));

        phantomCard.addView(UiKit.hairline(act, p, 18));
        final boolean capActive = ReliabilityLogic.isPhantomCapEnforced(sdk, setting);
        int liveProcs = ReliabilityMonitor.latestChildProcessCount();
        int peakProcs = Math.max(liveProcs, ReliabilityMonitor.recentPeakChildProcs());
        String liveStr = liveProcs >= 0 ? Integer.toString(liveProcs) : "?";
        String peakStr = peakProcs >= 0 ? Integer.toString(peakProcs) : "?";
        int procBg = capActive
            ? (peakProcs >= 24 ? p.dangerSoft : (peakProcs >= 16 ? p.accentSoft : p.surfaceMuted))
            : p.surfaceMuted;
        int procFg = capActive
            ? (peakProcs >= 24 ? p.danger : (peakProcs >= 16 ? p.accentText : p.textSecondary))
            : p.textSecondary;
        String pillText = capActive ? (liveStr + " / " + ReliabilityLogic.PHANTOM_PROCESS_LIMIT) : liveStr;
        LinearLayout procPill = UiKit.pill(act, pillText, procBg, procFg, 0, 24, 11.5f, 999f);
        LinearLayout procRow = UiKit.settingsRow(act, p, I18n.t(S.rel_procs_live_title),
            I18n.t(capActive ? S.rel_procs_live_sub : S.rel_procs_live_sub_uncapped, liveStr, peakStr), procPill, null);
        phantomCard.addView(procRow);
        ReliabilityMonitor.sampleChildProcessCountAsync(act, (freshLive, freshPeak) -> {
            if (act.isFinishing() || act.isDestroyed()) return;
            String fLive = freshLive >= 0 ? Integer.toString(freshLive) : "?";
            String fPeak = freshPeak >= 0 ? Integer.toString(freshPeak) : "?";
            int fBg = capActive
                ? (freshPeak >= 24 ? p.dangerSoft : (freshPeak >= 16 ? p.accentSoft : p.surfaceMuted))
                : p.surfaceMuted;
            int fFg = capActive
                ? (freshPeak >= 24 ? p.danger : (freshPeak >= 16 ? p.accentText : p.textSecondary))
                : p.textSecondary;
            if (procRow.getChildAt(0) instanceof LinearLayout) {
                LinearLayout texts = (LinearLayout) procRow.getChildAt(0);
                if (texts.getChildCount() > 1 && texts.getChildAt(1) instanceof TextView) {
                    ((TextView) texts.getChildAt(1)).setText(
                        I18n.t(capActive ? S.rel_procs_live_sub : S.rel_procs_live_sub_uncapped, fLive, fPeak));
                }
            }
            procPill.setBackground(UiKit.roundRect(act, fBg, 999f));
            if (procPill.getChildCount() > 0 && procPill.getChildAt(0) instanceof TextView) {
                TextView ptv = (TextView) procPill.getChildAt(0);
                ptv.setText(capActive ? (fLive + " / " + ReliabilityLogic.PHANTOM_PROCESS_LIMIT) : fLive);
                ptv.setTextColor(fFg);
            }
        });

        if (sdk >= 31) {
            phantomCard.addView(UiKit.hairline(act, p, 18));
            LinearLayout actionsBox = new LinearLayout(act);
            actionsBox.setOrientation(LinearLayout.VERTICAL);
            actionsBox.setPadding(dp(act, 18), dp(act, 12), dp(act, 16), dp(act, 14));

            TextView cmdLbl = UiKit.text(act, I18n.t(S.rel_adb_cmd_label, sdk),
                12f, p.textSecondary, UiKit.SANS_MED);
            actionsBox.addView(cmdLbl);

            String adbCmd = ReliabilityLogic.adbPhantomFixCommand(sdk);
            TextView cmdTv = UiKit.text(act, adbCmd, 12f, p.textPrimary, Typeface.MONOSPACE);
            cmdTv.setBackground(UiKit.roundRect(act, p.bg, 10f));
            cmdTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
            actionsBox.addView(cmdTv, UiKit.lpMatchWrap(act, 6, 12));

            LinearLayout btnRow = new LinearLayout(act);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            if (sdk >= 32) {
                LinearLayout devBtn = UiKit.tonalButton(act, I18n.t(S.rel_btn_open_dev_opts), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                devBtn.setOnClickListener(v -> openDeveloperOptionsOrGuide(act, p));
                btnRow.addView(devBtn);
            }
            LinearLayout copyBtn = UiKit.tonalButton(act, I18n.t(S.rel_btn_copy_adb), R.drawable.ic_copy,
                sdk >= 32 ? p.surfaceMuted : p.accentSoft,
                sdk >= 32 ? p.textPrimary : p.accentText,
                sdk >= 32 ? p.surfacePressed : p.accentPressed);
            copyBtn.setOnClickListener(v -> copyAdbCommand(act, sdk));
            btnRow.addView(copyBtn, UiKit.lpWrap(act, btnRow.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
            actionsBox.addView(btnRow);
            phantomCard.addView(actionsBox);
        }
        page.col.addView(phantomCard, UiKit.lpMatchWrap(act, 0, 0));

        /* 2. Battery Optimization & OEM Autostart */
        page.col.addView(UiKit.sectionHeader(act, p, I18n.t(S.rel_sec_battery)));
        LinearLayout battCard = UiKit.groupedCard(act, p);
        boolean battIgnored = SystemSettingsIntents.isIgnoringBatteryOptimizations(act);
        LinearLayout battPill = UiKit.pill(act,
            I18n.t(battIgnored ? S.rel_battery_unrestricted : S.rel_battery_optimized),
            battIgnored ? p.greenPill : p.dangerSoft,
            battIgnored ? p.greenPillText : p.danger, 0, 24, 11.5f, 999f);
        battCard.addView(UiKit.settingsRow(act, p, I18n.t(S.rel_set_battery_title),
            I18n.t(battIgnored ? S.rel_set_battery_on : S.rel_set_battery_off),
            battPill, v -> SystemSettingsIntents.openBatteryOptimizationSettings(act)));

        battCard.addView(UiKit.hairline(act, p, 18));
        boolean keepAwake = PrefsStore.isKeepCpuAwakeEnabled(act);
        boolean wakeHeld = LinuxService.isCpuWakeLockHeld();
        String wakeSub = !keepAwake
            ? I18n.t(S.rel_wakelock_sub_off)
            : I18n.t(wakeHeld ? S.rel_wakelock_sub_active : S.rel_wakelock_sub_standby);
        Switch wakeSw = new Switch(act);
        wakeSw.setChecked(keepAwake);
        wakeSw.setOnCheckedChangeListener((b, on) -> {
            PrefsStore.setKeepCpuAwakeEnabled(act, on);
            if (onRefresh != null) onRefresh.run();
        });
        battCard.addView(UiKit.settingsRow(act, p, I18n.t(S.rel_wakelock_title),
            wakeSub, wakeSw, v -> wakeSw.toggle()));

        battCard.addView(UiKit.hairline(act, p, 18));
        ReliabilityLogic.ComputeStatus health = ReliabilityMonitor.sampleComputeHealth(act);
        battCard.addView(UiKit.settingsRow(act, p, I18n.t(S.rel_health_title),
            formatComputeHealthSummary(health, false),
            computeHealthPill(act, p, health),
            v -> { if (onRefresh != null) onRefresh.run(); }));

        page.col.addView(battCard, UiKit.lpMatchWrap(act, 0, 0));

        TextView oemNote = UiKit.text(act, I18n.t(S.rel_oem_footer), 12f, p.textTertiary, UiKit.SANS);
        oemNote.setLineSpacing(dp(act, 2.5f), 1f);
        oemNote.setPadding(dp(act, 4), dp(act, 12), dp(act, 4), dp(act, 4));
        page.col.addView(oemNote);

        /* 3. Diagnostics Report */
        page.col.addView(UiKit.sectionHeader(act, p, I18n.t(S.rel_sec_diagnostics)));
        LinearLayout diagCard = UiKit.groupedCard(act, p);
        LinearLayout diagBox = new LinearLayout(act);
        diagBox.setOrientation(LinearLayout.VERTICAL);
        diagBox.setPadding(dp(act, 18), dp(act, 14), dp(act, 16), dp(act, 14));
        diagBox.addView(UiKit.text(act, I18n.t(S.rel_diag_card_title), 15f, p.textPrimary, UiKit.SANS_BOLD));
        TextView diagSub = UiKit.text(act, I18n.t(S.rel_diag_card_sub), 12.5f, p.textSecondary, UiKit.SANS);
        diagSub.setLineSpacing(dp(act, 2), 1f);
        diagSub.setPadding(0, dp(act, 5), 0, dp(act, 12));
        diagBox.addView(diagSub);

        HorizontalScrollView diagScroll = new HorizontalScrollView(act);
        diagScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout diagBtns = new LinearLayout(act);
        diagBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout copyDiagBtn = UiKit.tonalButton(act, I18n.t(S.rel_diag_btn_copy), R.drawable.ic_copy,
            p.accentSoft, p.accentText, p.accentPressed);
        copyDiagBtn.setOnClickListener(v -> DiagnosticsCollector.copyToClipboardAsync(act));
        LinearLayout exportDiagBtn = UiKit.tonalButton(act, I18n.t(S.rel_diag_btn_export), R.drawable.ic_download,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        exportDiagBtn.setOnClickListener(v -> act.startActivity(LogActivity.exportDiagnosticsIntent(act)));
        diagBtns.addView(copyDiagBtn);
        diagBtns.addView(exportDiagBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        diagScroll.addView(diagBtns);
        diagBox.addView(diagScroll);
        diagCard.addView(diagBox);
        page.col.addView(diagCard, UiKit.lpMatchWrap(act, 0, 0));

        /* 4. Latest Kill Incident (if any) */
        ReliabilityMonitor.Incident latest = ReliabilityMonitor.latestIncident();
        if (latest != null && latest.diagnosis != null
                && latest.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
            page.col.addView(UiKit.sectionHeader(act, p, I18n.t(S.rel_sec_latest_incident)));
            LinearLayout incCard = UiKit.groupedCard(act, p);
            incCard.addView(UiKit.settingsRow(act, p,
                verdictTitle(latest.diagnosis, latest.appExitHint),
                I18n.t(S.rel_latest_incident_row_sub),
                UiKit.chevron(act, p),
                v -> showSigkillDialog(act, p, latest, onRefresh)));
            page.col.addView(incCard, UiKit.lpMatchWrap(act, 0, 0));
        }
    }

    static void openDeveloperOptionsOrGuide(Activity act, UiKit.Palette p) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (ReliabilityMonitor.isDeveloperOptionsEnabled(act)) {
            try {
                act.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                return;
            } catch (Throwable ignored) {}
        }
        TextView msg = UiKit.text(act, I18n.t(S.rel_dev_opts_disabled_msg), 14f, p.textSecondary, UiKit.SANS);
        msg.setLineSpacing(dp(act, 3), 1f);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.rel_dev_opts_disabled_title), msg);
        sd.addAction(I18n.t(S.common_close), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.addAction(I18n.t(S.rel_dev_opts_open_about), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            try {
                act.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
            } catch (Throwable t) {
                try {
                    act.startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (Throwable ignored) {
                    Toast.makeText(act, I18n.t(S.rel_dev_opts_open_failed), Toast.LENGTH_LONG).show();
                }
            }
        });
        sd.show();
    }

    static void copyAdbCommand(Activity act, int sdkInt) {
        if (act == null) return;
        String cmd = ReliabilityLogic.adbPhantomFixCommand(sdkInt);
        if (cmd.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Oronix ADB", cmd));
            Toast.makeText(act, I18n.t(S.rel_adb_copied_toast), Toast.LENGTH_SHORT).show();
        }
    }

    private static void openAppInfoSettings(Activity act) {
        if (act == null) return;
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + act.getPackageName())));
            return;
        } catch (Throwable ignored) {}
        SystemSettingsIntents.openBatteryOptimizationSettings(act);
    }

    private static String explainText(ReliabilityLogic.Diagnosis diag, ReliabilityLogic.AppExitHint hint) {
        if (hint == ReliabilityLogic.AppExitHint.OOM) {
            return I18n.t(S.rel_diag_explain_app_oom);
        }
        if (hint == ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER) {
            return I18n.t(S.rel_diag_explain_app_battery);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_BG_KILL) {
            return I18n.t(S.rel_diag_explain_app_oem_bg);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL) {
            return I18n.t(S.rel_diag_explain_app_oem_wakelock);
        }
        if (hint == ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP) {
            return I18n.t(S.rel_diag_explain_app_oem_swipe);
        }
        if (diag.verdict == ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY) {
            return I18n.t(S.rel_diag_explain_phantom);
        }
        if (diag.verdict == ReliabilityLogic.Verdict.OOM_LMKD_LIKELY) {
            return I18n.t(S.rel_diag_explain_oom);
        }
        if (diag.verdict == ReliabilityLogic.Verdict.OEM_BG_KILL) {
            return I18n.t(S.rel_diag_explain_app_oem_bg);
        }
        if (diag.verdict == ReliabilityLogic.Verdict.OEM_WAKELOCK_KILL) {
            return I18n.t(S.rel_diag_explain_app_oem_wakelock);
        }
        if (diag.verdict == ReliabilityLogic.Verdict.OEM_SWIPE_FORCE_STOP) {
            return I18n.t(S.rel_diag_explain_app_oem_swipe);
        }
        return I18n.t(S.rel_diag_explain_unknown);
    }

    private static LinearLayout actionCard(Activity act, UiKit.Palette p, String title, String desc) {
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(act, p.bg, 12f));
        card.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        card.addView(UiKit.text(act, title, 13.5f, p.textPrimary, UiKit.SANS_BOLD));
        TextView tv = UiKit.text(act, desc, 12.5f, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(act, 2), 1f);
        tv.setPadding(0, dp(act, 4), 0, 0);
        card.addView(tv);
        return card;
    }

    private static LinearLayout compactButton(Activity act, String label, int bg, int fg, int ripple) {
        LinearLayout btn = UiKit.tonalButton(act, label, 0, bg, fg, ripple);
        btn.setMinimumHeight(dp(act, 34));
        btn.setPadding(dp(act, 12), dp(act, 6), dp(act, 12), dp(act, 6));
        return btn;
    }

    private static int dp(Context ctx, float v) {
        return UiKit.dp(ctx, v);
    }
}
