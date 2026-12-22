package today.honkai.oronix;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Live-updating dialog listing running Wayland/X11 windows, built-in terminals, and windowless
 * background app processes, allowing one-tap focus/restore or closing.
 */
final class RunningTasksDialog {
    static final class Snapshot {
        final List<WaylandServer.WindowSnapshot> windows;
        final int[] windowLinkedToken;
        final int[] windowLinkedPid;
        final List<LinuxService.SharedTerminalInfo> sharedTerminals;
        final List<TerminalActivity.DedicatedTerminalInfo> dedicatedTerminals;
        final List<LinuxService.RunningAppInfo> backgroundApps;

        Snapshot(List<WaylandServer.WindowSnapshot> windows, int[] windowLinkedToken, int[] windowLinkedPid,
                 List<LinuxService.SharedTerminalInfo> sharedTerminals,
                 List<TerminalActivity.DedicatedTerminalInfo> dedicatedTerminals,
                 List<LinuxService.RunningAppInfo> backgroundApps) {
            this.windows = windows;
            this.windowLinkedToken = windowLinkedToken;
            this.windowLinkedPid = windowLinkedPid;
            this.sharedTerminals = sharedTerminals;
            this.dedicatedTerminals = dedicatedTerminals;
            this.backgroundApps = backgroundApps;
        }

        int terminalCount() {
            return sharedTerminals.size() + dedicatedTerminals.size();
        }

        int totalCount() {
            return DesktopLogic.countActiveItems(windows.size(), terminalCount(), backgroundApps.size());
        }
    }

    /** Must be called on the main thread. Returns unified running-item snapshot matching UI badges. */
    static Snapshot collectSnapshot(String instIdFilter) {
        String filter = (instIdFilter != null && !instIdFilter.isEmpty()) ? instIdFilter : null;
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(filter);
        List<LinuxService.SharedTerminalInfo> shared = LinuxService.listSharedTerminals(filter);
        List<TerminalActivity.DedicatedTerminalInfo> dedicated = TerminalActivity.listDedicatedTerminals(filter);
        List<LinuxService.RunningAppInfo> apps = LinuxService.listRunningApps(filter);

        int wn = wins.size();
        int an = apps.size();
        DesktopLogic.WindowMatchInput[] winInputs = new DesktopLogic.WindowMatchInput[wn];
        for (int i = 0; i < wn; i++) {
            WaylandServer.WindowSnapshot w = wins.get(i);
            winInputs[i] = new DesktopLogic.WindowMatchInput(
                w.winId, w.instanceId, w.appKey, w.appId, w.clientPid, w.clientPgid, w.clientSid, w.isX11);
        }
        DesktopLogic.AppMatchInput[] appInputs = new DesktopLogic.AppMatchInput[an];
        for (int i = 0; i < an; i++) {
            LinuxService.RunningAppInfo a = apps.get(i);
            appInputs[i] = new DesktopLogic.AppMatchInput(
                a.token, a.pid, a.instanceId, a.appKey, a.wmClass, a.execBase, a.startTimeMs);
        }

        DesktopLogic.TaskMatchResult match = DesktopLogic.matchWindowsToApps(winInputs, appInputs);
        int[] linkedTokens = new int[wn];
        int[] linkedPids = new int[wn];
        for (int i = 0; i < wn; i++) {
            int ai = match.windowToApp[i];
            if (ai >= 0 && ai < an) {
                LinuxService.RunningAppInfo ra = apps.get(ai);
                linkedTokens[i] = ra.token;
                linkedPids[i] = ra.pid;
            }
        }
        List<LinuxService.RunningAppInfo> bgApps = new ArrayList<>();
        for (int i = 0; i < an; i++) {
            if (!match.appHasWindow[i]) bgApps.add(apps.get(i));
        }
        bgApps.sort((a, b) -> Long.compare(b.startTimeMs, a.startTimeMs));
        return new Snapshot(wins, linkedTokens, linkedPids, shared, dedicated, bgApps);
    }

    static int activeItemCount(String instIdFilter) {
        return collectSnapshot(instIdFilter).totalCount();
    }

    static void show(Activity act, String instIdFilter) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final String filter = (instIdFilter != null && !instIdFilter.isEmpty()) ? instIdFilter : null;
        final UiKit.Palette p = new UiKit.Palette(UiKit.isDark(act));

        LinearLayout bodyRoot = new LinearLayout(act);
        bodyRoot.setOrientation(LinearLayout.VERTICAL);

        /* Compact rounded Compute Health & WakeLock header card */
        LinearLayout healthCard = new LinearLayout(act);
        healthCard.setOrientation(LinearLayout.VERTICAL);
        healthCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
        healthCard.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 9), UiKit.dp(act, 12), UiKit.dp(act, 9));

        LinearLayout healthRow = new LinearLayout(act);
        healthRow.setOrientation(LinearLayout.HORIZONTAL);
        healthRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView healthMetricsTv = UiKit.text(act, "", 12.5f, p.textSecondary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(healthMetricsTv);
        LinearLayout.LayoutParams hmlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hmlp.setMarginEnd(UiKit.dp(act, 8));
        healthRow.addView(healthMetricsTv, hmlp);
        FrameLayout healthPillHost = new FrameLayout(act);
        healthRow.addView(healthPillHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        healthCard.addView(healthRow);

        View healthDiv = new View(act);
        healthDiv.setBackgroundColor(p.divider);
        LinearLayout.LayoutParams hdlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiKit.dp(act, 0.7f)));
        hdlp.topMargin = UiKit.dp(act, 7);
        hdlp.bottomMargin = UiKit.dp(act, 6);
        healthCard.addView(healthDiv, hdlp);

        LinearLayout wakeRow = new LinearLayout(act);
        wakeRow.setOrientation(LinearLayout.HORIZONTAL);
        wakeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout wakeTexts = new LinearLayout(act);
        wakeTexts.setOrientation(LinearLayout.VERTICAL);
        wakeTexts.addView(UiKit.text(act, I18n.t(S.rel_wakelock_title), 13.5f, p.textPrimary, UiKit.SANS_MED));
        TextView wakeStateTv = UiKit.text(act, "", 11.5f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(wakeStateTv);
        wakeTexts.addView(wakeStateTv);
        LinearLayout.LayoutParams wtlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        wtlp.setMarginEnd(UiKit.dp(act, 8));
        wakeRow.addView(wakeTexts, wtlp);
        Switch wakeSw = new Switch(act);
        wakeRow.addView(wakeSw);
        wakeRow.setOnClickListener(v -> wakeSw.toggle());
        healthCard.addView(wakeRow);

        bodyRoot.addView(healthCard, UiKit.lpMatchWrap(act, 0, 8));

        /* Live External Display card (visible only while connected or projecting) */
        LinearLayout extCard = new LinearLayout(act);
        extCard.setOrientation(LinearLayout.VERTICAL);
        extCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
        extCard.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 9), UiKit.dp(act, 12), UiKit.dp(act, 9));
        extCard.setVisibility(View.GONE);
        bodyRoot.addView(extCard, UiKit.lpMatchWrap(act, 0, 8));

        ScrollView scroll = UiKit.cappedScrollView(act, 0.56f);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, UiKit.dp(act, 2), 0, UiKit.dp(act, 2));
        scroll.addView(list, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bodyRoot.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        UiKit.StyledDialog styled = UiKit.styledDialog(act, p, buildTitle(act, filter, 0), bodyRoot);
        if (filter != null) {
            styled.addAction(I18n.t(S.tasks_open_terminal), p.surfaceMuted, p.textPrimary, p.surfacePressed, () -> {
                styled.dismiss();
                TerminalActivity.bringTerminalToFront(act, filter, 0);
            });
        }
        styled.addAction(I18n.t(S.common_close), p.accentSoft, p.accentText, p.accentPressed, styled::dismiss);
        Dialog dialog = styled.dialog;

        final Handler healthHandler = new Handler(Looper.getMainLooper());
        final long healthRefreshMs = 3000L;
        final boolean[] syncingSwitch = { false };
        final Runnable updateHealthHeader = () -> {
            if (act.isFinishing() || act.isDestroyed() || !dialog.isShowing()) return;
            ReliabilityLogic.ComputeStatus st = ReliabilityMonitor.sampleComputeHealth(act);
            healthMetricsTv.setText(ReliabilityUi.formatComputeHealthSummary(st, true));
            healthPillHost.removeAllViews();
            healthPillHost.addView(ReliabilityUi.computeHealthPill(act, p, st));
            boolean awake = Distro.isKeepCpuAwakeEnabled(act);
            syncingSwitch[0] = true;
            if (wakeSw.isChecked() != awake) wakeSw.setChecked(awake);
            syncingSwitch[0] = false;
            wakeStateTv.setText(ReliabilityUi.wakeLockShortStatus(awake, LinuxService.isCpuWakeLockHeld()));
        };
        wakeSw.setOnCheckedChangeListener((b, on) -> {
            if (syncingSwitch[0]) return;
            Distro.setKeepCpuAwakeEnabled(act, on);
            updateHealthHeader.run();
        });

        final Runnable[] healthTickRef = new Runnable[1];
        healthTickRef[0] = () -> {
            if (act.isFinishing() || act.isDestroyed() || !dialog.isShowing()) return;
            updateHealthHeader.run();
            healthHandler.postDelayed(healthTickRef[0], healthRefreshMs);
        };

        final Runnable[] refreshRef = new Runnable[1];
        final WaylandServer.WindowListener[] winRef = new WaylandServer.WindowListener[1];
        final ExternalDisplayController.ExternalDisplayListener[] extRef = new ExternalDisplayController.ExternalDisplayListener[1];
        final Runnable stateListener = () -> {
            if (refreshRef[0] != null) refreshRef[0].run();
        };
        final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
            @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
            @Override public void onWindowClosed(int winId) {}
            @Override public void onWindowChanged(int winId) {
                if (refreshRef[0] != null) refreshRef[0].run();
            }
        };
        winRef[0] = winListener;
        final ExternalDisplayController.ExternalDisplayListener extListener = () -> {
            if (refreshRef[0] != null) refreshRef[0].run();
        };
        extRef[0] = extListener;

        final Runnable updateExtCard = () -> {
            ExternalDisplayController edc = ExternalDisplayController.getInstance();
            boolean projecting = ExternalDisplayController.isProjecting();
            boolean connected = edc.hasAvailableDisplay();
            if (!projecting && !connected) {
                extCard.setVisibility(View.GONE);
                return;
            }
            extCard.setVisibility(View.VISIBLE);
            extCard.removeAllViews();

            String dispLabel = edc.connectedDisplayLabel();
            if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);

            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = UiKit.text(act, dispLabel, 13f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(tv);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.setMarginEnd(UiKit.dp(act, 8));
            head.addView(tv, tlp);
            head.addView(UiKit.pill(act,
                I18n.t(projecting ? S.ext_status_projecting : S.ext_status_connected),
                projecting ? p.greenPill : p.accentSoft,
                projecting ? p.greenPillText : p.accentText,
                0, 20, 10.5f, 999f));
            extCard.addView(head);

            LinearLayout btns = new LinearLayout(act);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = UiKit.dp(act, 8);
            if (projecting) {
                if (!ExternalDisplayController.isControllerActivity(act)) {
                    LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.ext_btn_open_touchpad),
                        0, p.accentSoft, p.accentText, p.accentPressed);
                    openBtn.setMinimumHeight(UiKit.dp(act, 34));
                    openBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
                    openBtn.setOnClickListener(v -> {
                        dialog.dismiss();
                        openTouchpad(act);
                    });
                    btns.addView(openBtn);
                }
                LinearLayout retBtn = UiKit.tonalButton(act, I18n.t(S.ext_btn_return_phone),
                    0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
                retBtn.setMinimumHeight(UiKit.dp(act, 34));
                retBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
                retBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    edc.stopProjection(true);
                });
                btns.addView(retBtn, UiKit.lpWrap(act, btns.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
            } else {
                LinearLayout projBtn = UiKit.tonalButton(act, I18n.t(S.ext_btn_project),
                    R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
                projBtn.setMinimumHeight(UiKit.dp(act, 34));
                projBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
                projBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    edc.startProjection(act, 0, 0);
                });
                btns.addView(projBtn);
                LinearLayout cfgBtn = UiKit.tonalButton(act, I18n.t(S.main_tab_settings),
                    0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
                cfgBtn.setMinimumHeight(UiKit.dp(act, 34));
                cfgBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
                cfgBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_EXT_DISPLAY));
                });
                btns.addView(cfgBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
            }
            extCard.addView(btns, blp);
        };

        refreshRef[0] = () -> {
            if (act.isFinishing() || act.isDestroyed()) {
                healthHandler.removeCallbacks(healthTickRef[0]);
                LinuxService.removeStateListener(stateListener);
                WaylandServer.removeWindowListener(winRef[0]);
                ExternalDisplayController.getInstance().removeListener(extRef[0]);
                return;
            }
            if (!dialog.isShowing()) return;
            Snapshot snap = collectSnapshot(filter);
            styled.setTitle(buildTitle(act, filter, snap.totalCount()));
            updateHealthHeader.run();
            updateExtCard.run();
            renderList(act, p, dialog, list, filter, snap);
        };

        dialog.setOnDismissListener(d -> {
            healthHandler.removeCallbacks(healthTickRef[0]);
            LinuxService.removeStateListener(stateListener);
            WaylandServer.removeWindowListener(winListener);
            ExternalDisplayController.getInstance().removeListener(extListener);
        });

        styled.show();
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        ExternalDisplayController.getInstance().ensureMonitoring(act);
        ExternalDisplayController.getInstance().addListener(extListener);
        refreshRef[0].run();
        healthHandler.postDelayed(healthTickRef[0], healthRefreshMs);
    }

    private static String buildTitle(Context ctx, String filter, int total) {
        if (filter != null) {
            Instance inst = InstanceStore.find(ctx, filter);
            String name = inst != null ? inst.name : filter;
            return I18n.t(S.tasks_title_inst, name, total);
        }
        return I18n.t(S.tasks_title_global, total);
    }

    private static void renderList(Activity act, UiKit.Palette p, Dialog dialog,
                                   LinearLayout list, String filter, Snapshot snap) {
        list.removeAllViews();
        boolean global = filter == null;
        if (snap.totalCount() == 0) {
            LinearLayout empty = new LinearLayout(act);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 24), UiKit.dp(act, 12), UiKit.dp(act, 20));

            ImageView iv = new ImageView(act);
            iv.setImageResource(R.drawable.ic_apps);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(UiKit.dp(act, 34), UiKit.dp(act, 34)));

            TextView t = UiKit.text(act, I18n.t(S.tasks_empty_title), 15f, p.textPrimary, UiKit.SANS_MED);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, UiKit.dp(act, 10), 0, UiKit.dp(act, 4));
            empty.addView(t);

            TextView s = UiKit.text(act, I18n.t(S.tasks_empty_sub),
                12.5f, p.textSecondary, UiKit.SANS);
            s.setGravity(Gravity.CENTER);
            empty.addView(s);
            list.addView(empty);
            return;
        }

        Map<String, String> instNames = new HashMap<>();
        for (Instance inst : InstanceStore.list(act)) instNames.put(inst.id, inst.name);

        int count = 0;
        /* 1. Graphical windows (already sorted by lastActiveSeq descending) */
        for (int i = 0; i < snap.windows.size(); i++) {
            if (count++ > 0) list.addView(UiKit.hairline(act, p, 52));
            list.addView(buildWindowRow(act, p, dialog, snap.windows.get(i),
                snap.windowLinkedToken[i], snap.windowLinkedPid[i], global, instNames));
        }
        /* 2. Built-in terminals (shared + dedicated) */
        for (LinuxService.SharedTerminalInfo st : snap.sharedTerminals) {
            if (count++ > 0) list.addView(UiKit.hairline(act, p, 52));
            list.addView(buildSharedTerminalRow(act, p, dialog, st, global, instNames));
        }
        for (TerminalActivity.DedicatedTerminalInfo dt : snap.dedicatedTerminals) {
            if (count++ > 0) list.addView(UiKit.hairline(act, p, 52));
            list.addView(buildDedicatedTerminalRow(act, p, dialog, dt, global, instNames));
        }
        /* 3. Windowless background apps */
        for (LinuxService.RunningAppInfo ra : snap.backgroundApps) {
            if (count++ > 0) list.addView(UiKit.hairline(act, p, 52));
            list.addView(buildBackgroundAppRow(act, p, dialog, ra, global, instNames));
        }
    }

    private static View buildWindowRow(Activity act, UiKit.Palette p, Dialog dialog,
                                       WaylandServer.WindowSnapshot w, int linkedToken, int linkedPid,
                                       boolean global, Map<String, String> instNames) {
        String title = !w.title.isEmpty() ? w.title : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));
        String badge;
        int badgeBg, badgeFg;
        if (w.projected) {
            badge = I18n.t(S.tasks_badge_ext_win);
            badgeBg = p.greenPill;
            badgeFg = p.greenPillText;
        } else if (!w.hasActivity) {
            badge = I18n.t(S.tasks_badge_bg_win);
            badgeBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
            badgeFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        } else if (w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE) {
            badge = I18n.t(S.tasks_badge_modal_win);
            badgeBg = p.dark ? 0xFF2E1E4A : 0xFFEDE9FE;
            badgeFg = p.dark ? 0xFFC4B5FD : 0xFF6D28D9;
        } else if (w.parentWinId > 0) {
            badge = I18n.t(S.tasks_badge_child_win);
            badgeBg = p.accentSoft;
            badgeFg = p.accentText;
        } else {
            badge = I18n.t(S.tasks_badge_win);
            badgeBg = p.accentSoft;
            badgeFg = p.accentText;
        }

        List<String> subParts = new ArrayList<>(4);
        if (global) {
            String instName = resolveInstName(instNames, w.instanceId);
            if (!instName.isEmpty()) subParts.add(instName);
        }
        if (w.projected) subParts.add(I18n.t(S.tasks_projected_sub));
        else if (!w.hasActivity) subParts.add(I18n.t(S.tasks_tap_restore));
        if (w.closeRequested) subParts.add(I18n.t(S.tasks_close_requested));
        String wsShort = DesktopLogic.formatWindowSizeShort(w.windowSize);
        if (!wsShort.isEmpty()) {
            if (DesktopLogic.parseWindowSize(w.windowSize).isClientSize() && w.clientW > 0 && w.clientH > 0) {
                subParts.add(wsShort + " (" + w.clientW + "\u00d7" + w.clientH + ")");
            } else {
                subParts.add(wsShort);
            }
        }
        if (w.isX11) subParts.add("X11");
        if (!w.appId.isEmpty() && !w.appId.equalsIgnoreCase(title)) subParts.add(w.appId);
        if (!w.isX11 && w.clientPid > 0) subParts.add("PID " + w.clientPid);
        else if (linkedPid > 0) subParts.add("PID " + linkedPid);

        Bitmap bmp = w.icon != null ? w.icon : AppCatalog.makeMonogram(title, 96);
        View iconView = buildBitmapIcon(act, bmp);
        View[] closeBtnOut = new View[1];
        LinearLayout row = buildRowShell(act, p, iconView, title, badge, badgeBg, badgeFg,
            joinDots(subParts), I18n.t(S.tasks_close_win), closeBtnOut);

        ImageView sizeBtn = UiKit.iconButton(act, p, R.drawable.ic_tune,
            !w.windowSize.isEmpty() ? p.accent : p.textSecondary, I18n.t(S.tasks_win_size_cd));
        sizeBtn.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(act, 36), UiKit.dp(act, 36)));
        int pad = UiKit.dp(act, 8);
        sizeBtn.setPadding(pad, pad, pad, pad);
        sizeBtn.setOnClickListener(v -> showWindowSizeDialog(act, dialog, w));
        row.addView(sizeBtn, row.getChildCount() - 1);

        row.setOnClickListener(v -> {
            dialog.dismiss();
            if (ExternalDisplayController.isProjecting()) {
                if (!ExternalDisplayController.getInstance().switchToWindow(w.winId)) {
                    Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
                } else if (!ExternalDisplayController.isControllerActivity(act)) {
                    openTouchpad(act);
                }
                return;
            }
            if (!WaylandServer.bringToFront(act, w.winId, true)) {
                Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
            }
        });
        row.setOnLongClickListener(v -> {
            showWindowMenu(act, dialog, v, w, linkedToken);
            return true;
        });
        closeBtnOut[0].setOnClickListener(v -> {
            if (!w.closeRequested) {
                WaylandServer.requestClose(w.winId);
            } else {
                showWindowMenu(act, dialog, v, w, linkedToken);
            }
        });
        return row;
    }

    private static View buildSharedTerminalRow(Activity act, UiKit.Palette p, Dialog dialog,
                                               LinuxService.SharedTerminalInfo st,
                                               boolean global, Map<String, String> instNames) {
        String instName = !st.instanceName.isEmpty() ? st.instanceName : resolveInstName(instNames, st.instanceId);
        String title = global && !instName.isEmpty() ? I18n.t(S.tasks_term_title_inst, instName) : I18n.t(S.tasks_term_title);
        List<String> subParts = new ArrayList<>(3);
        subParts.add(I18n.t(S.tasks_term_shared));
        if (st.pid > 0) subParts.add("PID " + st.pid);

        View iconView = buildTerminalIcon(act, p);
        View[] closeBtnOut = new View[1];
        LinearLayout row = buildRowShell(act, p, iconView, title, I18n.t(S.tasks_term_title), p.greenPill, p.greenPillText,
            joinDots(subParts), I18n.t(S.tasks_close_term), closeBtnOut);

        row.setOnClickListener(v -> {
            dialog.dismiss();
            TerminalActivity.bringTerminalToFront(act, st.instanceId, 0);
        });
        row.setOnLongClickListener(v -> {
            showTerminalMenu(act, dialog, v, st.instanceId, 0);
            return true;
        });
        closeBtnOut[0].setOnClickListener(v -> LinuxService.closeTerminal(st.instanceId));
        return row;
    }

    private static View buildDedicatedTerminalRow(Activity act, UiKit.Palette p, Dialog dialog,
                                                  TerminalActivity.DedicatedTerminalInfo dt,
                                                  boolean global, Map<String, String> instNames) {
        String title = !dt.title.isEmpty() ? dt.title : dt.appKey;
        List<String> subParts = new ArrayList<>(3);
        if (global) {
            String instName = resolveInstName(instNames, dt.instanceId);
            if (!instName.isEmpty()) subParts.add(instName);
        }
        subParts.add(I18n.t(S.tasks_term_dedicated));
        if (dt.pid > 0) subParts.add("PID " + dt.pid);

        Bitmap cached = loadCachedAppIcon(act, dt.instanceId, dt.appKey);
        View iconView = cached != null ? buildBitmapIcon(act, cached) : buildTerminalIcon(act, p);
        View[] closeBtnOut = new View[1];
        LinearLayout row = buildRowShell(act, p, iconView, title, I18n.t(S.tasks_term_title), p.greenPill, p.greenPillText,
            joinDots(subParts), I18n.t(S.tasks_close_term), closeBtnOut);

        row.setOnClickListener(v -> {
            dialog.dismiss();
            TerminalActivity.bringTerminalToFront(act, dt.instanceId, dt.termId);
        });
        row.setOnLongClickListener(v -> {
            showTerminalMenu(act, dialog, v, dt.instanceId, dt.termId);
            return true;
        });
        closeBtnOut[0].setOnClickListener(v -> TerminalActivity.closeDedicatedTerminal(dt.termId));
        return row;
    }

    private static View buildBackgroundAppRow(Activity act, UiKit.Palette p, Dialog dialog,
                                              LinuxService.RunningAppInfo ra,
                                              boolean global, Map<String, String> instNames) {
        String title = !ra.name.isEmpty() ? ra.name : (!ra.execBase.isEmpty() ? ra.execBase : ra.appKey);
        List<String> subParts = new ArrayList<>(3);
        if (global) {
            String instName = !ra.instanceName.isEmpty() ? ra.instanceName : resolveInstName(instNames, ra.instanceId);
            if (!instName.isEmpty()) subParts.add(instName);
        }
        if (!ra.execBase.isEmpty() && !ra.execBase.equalsIgnoreCase(title)) subParts.add(ra.execBase);
        if (ra.pid > 0) subParts.add("PID " + ra.pid);

        Bitmap bmp = loadCachedAppIcon(act, ra.instanceId, ra.appKey);
        if (bmp == null) bmp = AppCatalog.makeMonogram(title, 96);
        View iconView = buildBitmapIcon(act, bmp);
        View[] closeBtnOut = new View[1];
        LinearLayout row = buildRowShell(act, p, iconView, title, I18n.t(S.tasks_badge_bg_proc), p.surfaceMuted, p.textSecondary,
            joinDots(subParts), I18n.t(S.tasks_stop_proc), closeBtnOut);

        View.OnClickListener showMenu = v -> showBackgroundAppMenu(act, dialog, v, ra);
        row.setOnClickListener(showMenu);
        row.setOnLongClickListener(v -> {
            showBackgroundAppMenu(act, dialog, v, ra);
            return true;
        });
        closeBtnOut[0].setOnClickListener(v -> LinuxService.stopApp(ra.token));
        return row;
    }

    private static LinearLayout buildRowShell(Activity act, UiKit.Palette p, View iconView,
                                              String title, String badge, int badgeBg, int badgeFg,
                                              String subtitle, String closeDesc, View[] closeBtnOut) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(UiKit.rippleRound(act, Color.TRANSPARENT, p.surfacePressed, 12f));
        row.setClickable(true);
        row.setFocusable(true);
        row.setMinimumHeight(UiKit.dp(act, 56));
        row.setPadding(UiKit.dp(act, 8), UiKit.dp(act, 8), UiKit.dp(act, 4), UiKit.dp(act, 8));

        row.addView(iconView, new LinearLayout.LayoutParams(UiKit.dp(act, 36), UiKit.dp(act, 36)));

        LinearLayout center = new LinearLayout(act);
        center.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvTitle = UiKit.text(act, title, 14.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(tvTitle);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(UiKit.dp(act, 6));
        top.addView(tvTitle, tlp);
        top.addView(UiKit.pill(act, badge, badgeBg, badgeFg, 0, 20, 10.5f, 999f));
        center.addView(top);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = UiKit.text(act, subtitle, 12f, p.textSecondary, UiKit.SANS);
            UiKit.ellipsizeSingle(tvSub);
            tvSub.setPadding(0, UiKit.dp(act, 2), 0, 0);
            center.addView(tvSub);
        }

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(UiKit.dp(act, 10));
        clp.setMarginEnd(UiKit.dp(act, 4));
        row.addView(center, clp);

        ImageView closeBtn = UiKit.iconButton(act, p, R.drawable.ic_close, p.textSecondary, closeDesc);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(act, 36), UiKit.dp(act, 36)));
        int pad = UiKit.dp(act, 8);
        closeBtn.setPadding(pad, pad, pad, pad);
        row.addView(closeBtn);
        closeBtnOut[0] = closeBtn;
        return row;
    }

    private static View buildBitmapIcon(Context ctx, Bitmap bmp) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setImageBitmap(bmp);
        UiKit.clipRounded(iv, UiKit.dp(ctx, 8));
        return iv;
    }

    private static View buildTerminalIcon(Context ctx, UiKit.Palette p) {
        FrameLayout box = new FrameLayout(ctx);
        box.setBackground(UiKit.roundRect(ctx, p.greenPill, 8f));
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(R.drawable.ic_terminal);
        iv.setImageTintList(ColorStateList.valueOf(p.greenPillText));
        int sz = UiKit.dp(ctx, 18);
        box.addView(iv, new FrameLayout.LayoutParams(sz, sz, Gravity.CENTER));
        return box;
    }

    private static void showWindowMenu(Activity act, Dialog dialog, View anchor,
                                       WaylandServer.WindowSnapshot w, int linkedToken) {
        int selfPid = Process.myPid();
        int[] protectedPids = LinuxService.protectedPids();
        boolean canForceKill = DesktopLogic.canForceKillWindow(
            w.isX11, w.clientPid, linkedToken, selfPid, protectedPids);

        boolean hudOn = Distro.isHudEnabled(act);
        boolean trackpadOn = Distro.isTrackpadMode(act);
        boolean railOn = Distro.isModRailEnabled(act);
        ExternalDisplayController edc = ExternalDisplayController.getInstance();
        boolean extProjecting = ExternalDisplayController.isProjecting();
        boolean extConnected = edc.hasAvailableDisplay();
        PopupMenu pm = new PopupMenu(act, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.tasks_menu_front));
        if (extProjecting && w.projected) {
            pm.getMenu().add(0, 9, 1, I18n.t(S.tasks_menu_return_phone));
        } else if (extProjecting || extConnected) {
            pm.getMenu().add(0, 9, 1, I18n.t(S.tasks_menu_project_ext));
        }
        pm.getMenu().add(0, 5, 2, I18n.t(S.tasks_menu_window_size));
        pm.getMenu().add(0, 6, 3, I18n.t(hudOn ? S.tasks_menu_hud_hide : S.tasks_menu_hud_show));
        pm.getMenu().add(0, 7, 4, I18n.t(trackpadOn ? S.tasks_menu_touch_direct : S.tasks_menu_touch_trackpad));
        pm.getMenu().add(0, 8, 5, I18n.t(railOn ? S.tasks_menu_rail_hide : S.tasks_menu_rail_show));
        pm.getMenu().add(0, 2, 6, I18n.t(S.tasks_close_win));
        if (canForceKill) pm.getMenu().add(0, 3, 7, I18n.t(S.tasks_menu_force_kill));
        pm.getMenu().add(0, 4, 8, I18n.t(S.tasks_menu_logs));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                dialog.dismiss();
                if (extProjecting) {
                    if (!edc.switchToWindow(w.winId)) {
                        Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
                    } else if (!ExternalDisplayController.isControllerActivity(act)) {
                        openTouchpad(act);
                    }
                } else if (!WaylandServer.bringToFront(act, w.winId, true)) {
                    Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
                }
            } else if (id == 9) {
                dialog.dismiss();
                if (extProjecting && w.projected) {
                    edc.stopProjection(true);
                } else if (extProjecting) {
                    if (!edc.switchToWindow(w.winId)) {
                        Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
                    } else if (!ExternalDisplayController.isControllerActivity(act)) {
                        openTouchpad(act);
                    }
                } else {
                    edc.startProjection(act, 0, w.winId);
                }
            } else if (id == 5) {
                showWindowSizeDialog(act, dialog, w);
            } else if (id == 6) {
                Distro.setHudEnabled(act, !Distro.isHudEnabled(act));
                WaylandServer.refreshDisplaySettings();
            } else if (id == 7) {
                boolean next = !Distro.isTrackpadMode(act);
                Distro.setTrackpadMode(act, next);
                WaylandServer.refreshDisplaySettings();
                Toast.makeText(act, I18n.t(next ? S.wayland_trackpad_on : S.wayland_trackpad_off), Toast.LENGTH_SHORT).show();
            } else if (id == 8) {
                Distro.setModRailEnabled(act, !Distro.isModRailEnabled(act));
                WaylandServer.refreshDisplaySettings();
            } else if (id == 2) {
                WaylandServer.requestClose(w.winId);
            } else if (id == 3) {
                boolean killed = false;
                if (linkedToken > 0) killed = LinuxService.stopApp(linkedToken);
                int[] freshProtected = LinuxService.protectedPids();
                if (DesktopLogic.canForceKillWindowPid(w.isX11, w.clientPid, Process.myPid(), freshProtected)) {
                    forceKillPidAsync(w.clientPid);
                    killed = true;
                }
                if (!killed) Toast.makeText(act, I18n.t(S.tasks_err_kill_unsafe), Toast.LENGTH_SHORT).show();
            } else if (id == 4) {
                dialog.dismiss();
                openLogs(act, w.instanceId);
            }
            return true;
        });
        pm.show();
    }

    private static void showWindowSizeDialog(Activity act, Dialog parentDialog, WaylandServer.WindowSnapshot w) {
        if (act == null || act.isFinishing() || act.isDestroyed() || w == null) return;
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(act));
        String curSpec = DesktopLogic.normalizeWindowSize(w.windowSize);
        DesktopLogic.ViewportSpec curParsed = DesktopLogic.parseWindowSize(curSpec);

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        String winTitle = !w.title.isEmpty() ? w.title : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));
        String subTxt = (w.clientW > 0 && w.clientH > 0)
            ? I18n.t(S.tasks_win_size_sub_client, winTitle, w.clientW, w.clientH) : winTitle;
        TextView subTv = UiKit.text(act, subTxt, 12.5f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(subTv);
        subTv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 10));
        body.addView(subTv);

        UiKit.StyledDialog[] pickerRef = new UiKit.StyledDialog[1];
        LinearLayout presetsCard = new LinearLayout(act);
        presetsCard.setOrientation(LinearLayout.VERTICAL);
        presetsCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
        UiKit.clipRounded(presetsCard, UiKit.dp(act, 14));

        boolean isPreset = false;
        for (int i = 0; i < DesktopLogic.WIN_SIZE_PRESETS.length; i++) {
            String preset = DesktopLogic.WIN_SIZE_PRESETS[i];
            boolean selected = preset.equals(curSpec);
            if (selected) isPreset = true;
            if (i > 0) presetsCard.addView(UiKit.hairline(act, p, 14));
            LinearLayout opt = UiKit.optionRow(act, p, DesktopLogic.formatWindowSizeLabel(preset), null, selected,
                () -> applyLiveWindowSize(act, pickerRef[0], parentDialog, w.winId, preset));
            opt.setMinimumHeight(UiKit.dp(act, 46));
            opt.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 9), UiKit.dp(act, 14), UiKit.dp(act, 9));
            presetsCard.addView(opt);
        }
        body.addView(presetsCard, UiKit.lpMatchWrap(act, 0, 12));

        TextView customLbl = UiKit.text(act,
            I18n.t(S.tasks_win_size_custom_label, DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX),
            12.5f, p.textSecondary, UiKit.SANS_MED);
        customLbl.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 6));
        body.addView(customLbl);

        LinearLayout dimRow = new LinearLayout(act);
        dimRow.setOrientation(LinearLayout.HORIZONTAL);
        dimRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText wEt = makeSizeInput(act, p, I18n.t(S.tasks_win_size_width_hint));
        EditText hEt = makeSizeInput(act, p, I18n.t(S.tasks_win_size_height_hint));
        TextView timesTv = UiKit.text(act, "\u00d7", 15f, p.textSecondary, UiKit.SANS_MED);
        timesTv.setPadding(UiKit.dp(act, 8), 0, UiKit.dp(act, 8), 0);
        dimRow.addView(wEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dimRow.addView(timesTv);
        dimRow.addView(hEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(dimRow, UiKit.lpMatchWrap(act, 0, 8));

        LinearLayout actRow = new LinearLayout(act);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox fitCb = new CheckBox(act);
        fitCb.setText(I18n.t(S.tasks_win_size_aspect_fit));
        fitCb.setTextColor(p.textPrimary);
        fitCb.setTextSize(13.5f);
        actRow.addView(fitCb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!isPreset && curParsed.mode == DesktopLogic.ViewportSpec.MODE_FIXED) {
            wEt.setText(Integer.toString(curParsed.width));
            hEt.setText(Integer.toString(curParsed.height));
            fitCb.setChecked(curParsed.aspectFit);
        }

        LinearLayout applyBtn = UiKit.tonalButton(act, I18n.t(S.common_apply), 0, p.accentSoft, p.accentText, p.accentPressed);
        applyBtn.setMinimumHeight(UiKit.dp(act, 36));
        applyBtn.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 6), UiKit.dp(act, 16), UiKit.dp(act, 6));
        applyBtn.setOnClickListener(v -> {
            String raw = wEt.getText().toString().trim() + "x" + hEt.getText().toString().trim()
                + (fitCb.isChecked() ? "@fit" : "");
            String norm = DesktopLogic.normalizeWindowSize(raw);
            if (norm.isEmpty()) {
                Toast.makeText(act, I18n.t(S.tasks_win_size_err_invalid,
                    DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX), Toast.LENGTH_SHORT).show();
                return;
            }
            applyLiveWindowSize(act, pickerRef[0], parentDialog, w.winId, norm);
        });
        actRow.addView(applyBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        body.addView(actRow, UiKit.lpMatchWrap(act, 0, 2));

        ScrollView scroll = UiKit.cappedScrollView(act, 0.65f);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(body, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tasks_win_size_title), scroll);
        pickerRef[0] = sd;
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private static EditText makeSizeInput(Context ctx, UiKit.Palette p, String hint) {
        EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
        et.setGravity(Gravity.CENTER);
        et.setHint(hint);
        et.setTextColor(p.textPrimary);
        et.setHintTextColor(p.textTertiary);
        et.setTextSize(14f);
        et.setTypeface(UiKit.SANS);
        et.setBackground(UiKit.roundRectStroke(ctx, p.bg, p.stroke, 1f, 10f));
        et.setMinimumHeight(UiKit.dp(ctx, 40));
        et.setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 6), UiKit.dp(ctx, 10), UiKit.dp(ctx, 6));
        return et;
    }

    private static void applyLiveWindowSize(Activity act, UiKit.StyledDialog picker, Dialog parentDialog,
                                            int winId, String spec) {
        WaylandServer.setLiveWindowSize(winId, spec);
        if (picker != null) picker.dismiss();
        if (parentDialog != null && parentDialog.isShowing()) parentDialog.dismiss();
        if (!WaylandServer.bringToFront(act, winId, true)) {
            Toast.makeText(act, I18n.t(S.tasks_err_switch_win), Toast.LENGTH_SHORT).show();
        }
    }

    private static void showTerminalMenu(Activity act, Dialog dialog, View anchor,
                                         String instId, int termId) {
        PopupMenu pm = new PopupMenu(act, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.tasks_menu_switch_term));
        pm.getMenu().add(0, 2, 1, I18n.t(S.tasks_menu_logs));
        pm.getMenu().add(0, 3, 2, I18n.t(S.tasks_close_term));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                dialog.dismiss();
                TerminalActivity.bringTerminalToFront(act, instId, termId);
            } else if (id == 2) {
                dialog.dismiss();
                openLogs(act, instId);
            } else if (id == 3) {
                if (termId > 0) TerminalActivity.closeDedicatedTerminal(termId);
                else LinuxService.closeTerminal(instId);
            }
            return true;
        });
        pm.show();
    }

    private static void showBackgroundAppMenu(Activity act, Dialog dialog, View anchor,
                                              LinuxService.RunningAppInfo ra) {
        PopupMenu pm = new PopupMenu(act, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.tasks_menu_logs));
        pm.getMenu().add(0, 2, 1, I18n.t(S.tasks_open_terminal));
        pm.getMenu().add(0, 3, 2, I18n.t(S.tasks_stop_proc));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                dialog.dismiss();
                openLogs(act, ra.instanceId);
            } else if (id == 2) {
                dialog.dismiss();
                TerminalActivity.bringTerminalToFront(act, ra.instanceId, 0);
            } else if (id == 3) {
                LinuxService.stopApp(ra.token);
            }
            return true;
        });
        pm.show();
    }

    private static void forceKillPidAsync(int pid) {
        ReliabilityMonitor.markUserKilledPid(pid);
        Thread t = new Thread(() -> {
            try { Os.kill(pid, OsConstants.SIGTERM); } catch (Throwable ignored) {}
            try { Thread.sleep(50L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            try { Os.kill(pid, OsConstants.SIGKILL); } catch (Throwable ignored) {}
        }, "ForceKill-" + pid);
        t.setDaemon(true);
        t.start();
    }

    private static void openTouchpad(Activity act) {
        Intent i = new Intent(act, TouchpadControllerActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        act.startActivity(i);
    }

    private static void openLogs(Activity act, String instId) {
        Intent i = new Intent(act, LogActivity.class);
        i.putExtra(LogActivity.EXTRA_INSTANCE_ID, instId != null ? instId : "");
        i.putExtra(LogActivity.EXTRA_CATEGORY, AppLogStore.CAT_APP);
        act.startActivity(i);
    }

    private static Bitmap loadCachedAppIcon(Context ctx, String instId, String appKey) {
        if (instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) return null;
        AppCatalog.LinuxApp app = AppCatalog.findCachedApp(instId, appKey);
        if (app == null) return null;
        Instance inst = InstanceStore.find(ctx, instId);
        return inst != null ? AppCatalog.getCachedIcon(ctx, inst, app) : null;
    }

    private static String resolveInstName(Map<String, String> instNames, String instId) {
        if (instId == null || instId.isEmpty()) return "";
        String name = instNames.get(instId);
        return name != null && !name.isEmpty() ? name : instId;
    }

    private static String joinDots(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String s : parts) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(s);
        }
        return sb.toString();
    }
}
