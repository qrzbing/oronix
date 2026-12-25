package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.input.WaylandKeyboardController;
import today.honkai.oronix.ui.UiKit;

/**
 * Dark OLED Start-Menu style app launcher overlay mounted inside TouchpadControllerActivity.
 * Lets users switch across Linux instances (defaulting to the active running instance), search
 * and launch apps directly onto the external display, or jump to Oronix / Display Settings.
 */
final class TouchpadStartMenu {
    interface Host {
        Activity getActivity();
        String getActiveWindowInstanceId();
        String getDockPos();
        int getDockClearancePx();
        boolean isHardwareKeyboardActive();
        boolean onStartMenuPreImeKeyEvent(KeyEvent ev);
        void onStartMenuVisibilityChanged(boolean open);
        void onLaunchApp(Instance inst, AppCatalog.LinuxApp app);
        void onOpenOronix();
        void onOpenExternalDisplaySettings();
        default boolean includeDesktopWmApps() { return false; }
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx = Integer.MAX_VALUE;

        MaxHeightScrollView(Context ctx) {
            super(ctx);
        }

        void setMaxHeightPx(int px) {
            int clamped = Math.max(1, px);
            if (maxHeightPx != clamped) {
                maxHeightPx = clamped;
                requestLayout();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            if (mode == MeasureSpec.UNSPECIFIED || size > maxHeightPx) {
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    private final Activity act;
    private final Host host;
    private final FrameLayout scrim;
    private final LinearLayout card;
    private final TextView countTv;
    private final HorizontalScrollView instScroll;
    private final LinearLayout instRow;
    private final LinearLayout searchBox;
    private final EditText searchEt;
    private final ImageView clearSearchBtn;
    private final TextView stoppedHintTv;
    private final MaxHeightScrollView gridScroll;
    private final LinearLayout gridHost;

    private boolean showing = false;
    private int loadGen = 0;
    private int lastGridCols = 4;
    private int lastCardW = 0;
    private String selectedInstId = "";
    private String lastSelectedInstId = "";
    private String searchQuery = "";
    private boolean loadingApps = false;
    private List<ExternalDisplayLogic.LauncherInstanceInfo> orderedInstances = Collections.emptyList();
    private List<AppCatalog.LinuxApp> loadedApps = Collections.emptyList();
    private Instance firstShownInst = null;
    private AppCatalog.LinuxApp firstShownApp = null;
    private boolean pendingEnterKeyLaunch = false;
    private int pendingEscDismissKey = 0;

    TouchpadStartMenu(Host host) {
        this.host = host;
        this.act = host.getActivity();

        scrim = new FrameLayout(act);
        scrim.setBackgroundColor(0x8A000000);
        scrim.setElevation(dp(12));
        scrim.setClickable(true);
        scrim.setFocusable(false);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> dismiss());
        scrim.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if (!showing) return;
            int w = r - l;
            int h = b - t;
            if (w != (or2 - ol) || h != (ob - ot)) {
                updateCardDimensions(w, h, true);
            }
        });

        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundBg(0xF5121620, 0x36FFFFFF, 20));
        card.setElevation(dp(14));
        UiKit.clipRounded(card, dp(20));
        card.setClickable(true);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);

        /* 1. Header */
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(11), dp(8), dp(8));

        ImageView hIcon = new ImageView(act);
        hIcon.setImageResource(R.drawable.ic_apps);
        hIcon.setImageTintList(ColorStateList.valueOf(0xFF60A5FA));
        LinearLayout.LayoutParams hilp = new LinearLayout.LayoutParams(dp(18), dp(18));
        hilp.setMarginEnd(dp(8));
        header.addView(hIcon, hilp);

        TextView titleTv = new TextView(act);
        titleTv.setText(I18n.t(S.ext_dock_apps_title));
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setIncludeFontPadding(false);
        header.addView(titleTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        countTv = new TextView(act);
        countTv.setTextColor(0xFF94A3B8);
        countTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        countTv.setSingleLine(true);
        countTv.setIncludeFontPadding(false);
        LinearLayout.LayoutParams ctlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ctlp.setMarginStart(dp(6));
        header.addView(countTv, ctlp);

        ImageView refreshBtn = buildHeaderIconBtn(R.drawable.ic_refresh, I18n.t(S.inst_cd_refresh_apps));
        refreshBtn.setOnClickListener(v -> loadSelectedInstanceApps(true));
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(dp(32), dp(32));
        rblp.setMarginEnd(dp(2));
        header.addView(refreshBtn, rblp);

        ImageView closeBtn = buildHeaderIconBtn(R.drawable.ic_close, I18n.t(S.common_close));
        closeBtn.setOnClickListener(v -> dismiss());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));

        card.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 2. Instance Switcher Row */
        instScroll = new HorizontalScrollView(act);
        instScroll.setHorizontalScrollBarEnabled(false);
        instScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        instScroll.setPadding(dp(12), dp(0), dp(12), dp(8));
        instScroll.setClipToPadding(false);

        instRow = new LinearLayout(act);
        instRow.setOrientation(LinearLayout.HORIZONTAL);
        instRow.setGravity(Gravity.CENTER_VERTICAL);
        instScroll.addView(instRow, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(instScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 3. Search Bar */
        searchBox = new LinearLayout(act);
        searchBox.setOrientation(LinearLayout.HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setBackground(makeRoundBg(0xFF0B0E15, 0x29FFFFFF, 12));
        searchBox.setPadding(dp(10), 0, dp(6), 0);

        ImageView sIcon = new ImageView(act);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(0xFF6B7280));
        LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(dp(15), dp(15));
        silp.setMarginEnd(dp(8));
        searchBox.addView(sIcon, silp);

        searchEt = new EditText(act) {
            @Override
            public boolean onKeyPreIme(int keyCode, KeyEvent event) {
                if (showing && event != null) {
                    if (host.onStartMenuPreImeKeyEvent(event)) return true;
                    Editable txt = getText();
                    boolean composing = txt != null && BaseInputConnection.getComposingSpanStart(txt) >= 0;
                    if (!composing && handleEscDismissKeyEvent(event)) return true;
                }
                return super.onKeyPreIme(keyCode, event);
            }
        };
        searchEt.setBackground(null);
        searchEt.setSingleLine(true);
        searchEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchEt.setHint(I18n.t(S.inst_search_hint));
        searchEt.setHintTextColor(0xFF6B7280);
        searchEt.setTextColor(Color.WHITE);
        searchEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        searchEt.setPadding(0, dp(6), dp(4), dp(6));
        searchEt.setOnTouchListener((v, ev) -> {
            if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                searchEt.setShowSoftInputOnFocus(true);
            }
            return false;
        });
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(I18n.currentLocale()) : "";
                pendingEnterKeyLaunch = false;
                clearSearchBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                if (showing) renderAppGrid();
            }
        });
        searchEt.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) pendingEnterKeyLaunch = false;
        });
        searchEt.setOnEditorActionListener((v, actionId, event) -> {
            if (event != null) return false;
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_NULL) {
                pendingEnterKeyLaunch = false;
                if (!launchFirstShownApp()) hideSearchIme();
                return true;
            }
            return false;
        });
        searchEt.setOnKeyListener((v, keyCode, event) -> handleEnterLaunchKeyEvent(event));
        searchBox.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearSearchBtn = buildHeaderIconBtn(R.drawable.ic_close, I18n.t(S.inst_cd_clear_search));
        clearSearchBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBox.addView(clearSearchBtn, new LinearLayout.LayoutParams(dp(26), dp(26)));

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        sblp.setMargins(dp(12), 0, dp(12), dp(8));
        card.addView(searchBox, sblp);

        /* 4. Stopped-instance subtle hint */
        stoppedHintTv = new TextView(act);
        stoppedHintTv.setText(I18n.t(S.ext_launcher_stopped_hint));
        stoppedHintTv.setTextColor(0xFF94A3B8);
        stoppedHintTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        stoppedHintTv.setSingleLine(true);
        stoppedHintTv.setEllipsize(TextUtils.TruncateAt.END);
        stoppedHintTv.setIncludeFontPadding(false);
        stoppedHintTv.setPadding(dp(14), 0, dp(14), dp(6));
        stoppedHintTv.setVisibility(View.GONE);
        card.addView(stoppedHintTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 5. Scrollable App Grid */
        gridScroll = new MaxHeightScrollView(act);
        gridScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        gridScroll.setVerticalScrollBarEnabled(false);
        gridScroll.setVerticalFadingEdgeEnabled(true);
        gridScroll.setFadingEdgeLength(dp(14));

        gridHost = new LinearLayout(act);
        gridHost.setOrientation(LinearLayout.VERTICAL);
        gridHost.setPadding(dp(8), dp(2), dp(8), dp(8));
        gridScroll.addView(gridHost, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(gridScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 6. Footer Quick Actions: Open Oronix & External Display Settings */
        View div = new View(act);
        div.setBackgroundColor(0x22FFFFFF);
        card.addView(div, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        LinearLayout footer = new LinearLayout(act);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(12), dp(9), dp(12), dp(10));

        LinearLayout openOronixBtn = buildFooterActionButton(
            R.drawable.ic_home, I18n.t(S.ext_empty_open_oronix),
            0x18FFFFFF, 0x2BFFFFFF, 0xFFE5E7EB);
        openOronixBtn.setOnClickListener(v -> {
            dismiss();
            host.onOpenOronix();
        });
        LinearLayout.LayoutParams f1 = new LinearLayout.LayoutParams(0, dp(36), 1f);
        f1.setMarginEnd(dp(8));
        footer.addView(openOronixBtn, f1);

        LinearLayout extSetBtn = buildFooterActionButton(
            R.drawable.ic_settings, I18n.t(S.ext_launcher_display_settings),
            0x263B82F6, 0x6660A5FA, 0xFFDBEAFE);
        extSetBtn.setOnClickListener(v -> {
            dismiss();
            host.onOpenExternalDisplaySettings();
        });
        footer.addView(extSetBtn, new LinearLayout.LayoutParams(0, dp(36), 1f));

        card.addView(footer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
            dp(360), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        clp.setMargins(dp(12), dp(12), dp(12), dp(12));
        scrim.addView(card, clp);
    }

    View getRootView() {
        return scrim;
    }

    boolean isShowing() {
        return showing;
    }

    void toggle() {
        if (showing) dismiss();
        else show();
    }

    void show() {
        if (act.isFinishing() || act.isDestroyed()) return;
        showing = true;
        searchQuery = "";
        firstShownInst = null;
        firstShownApp = null;
        pendingEnterKeyLaunch = false;
        if (searchEt.getText() != null && searchEt.getText().length() > 0) {
            searchEt.setText("");
        }
        clearSearchBtn.setVisibility(View.GONE);
        applyDockPosition(host.getDockPos());
        updateCardDimensions(scrim.getWidth(), scrim.getHeight(), false);

        refreshInstances(true);
        scrim.setVisibility(View.VISIBLE);
        pendingEscDismissKey = 0;
        if (ExternalDisplayLogic.shouldStartMenuPreFocusSearch(
                searchBox.getVisibility() == View.VISIBLE, host.isHardwareKeyboardActive())) {
            searchEt.setShowSoftInputOnFocus(false);
            searchEt.requestFocus();
        } else {
            /* Hold focus on the card (not searchEt) so opening never pops the soft keyboard. */
            searchEt.setShowSoftInputOnFocus(true);
            card.requestFocus();
        }
        host.onStartMenuVisibilityChanged(true);
        loadSelectedInstanceApps(false);
    }

    void dismiss() {
        if (!showing && scrim.getVisibility() != View.VISIBLE) return;
        showing = false;
        loadGen++;
        firstShownInst = null;
        firstShownApp = null;
        pendingEnterKeyLaunch = false;
        pendingEscDismissKey = 0;
        hideSearchIme();
        searchEt.clearFocus();
        searchEt.setShowSoftInputOnFocus(true);
        scrim.setVisibility(View.GONE);
        host.onStartMenuVisibilityChanged(false);
    }

    private boolean handleEnterLaunchKeyEvent(KeyEvent event) {
        if (!showing || event == null) return false;
        int keyCode = event.getKeyCode();
        if (keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return false;
        }
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN) {
            if (event.isAltPressed() || event.isCtrlPressed() || event.isMetaPressed()) {
                pendingEnterKeyLaunch = false;
                return false;
            }
            if (event.getRepeatCount() == 0) {
                pendingEnterKeyLaunch = canLaunchFirstShownApp();
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            if (!pendingEnterKeyLaunch
                    && (event.isAltPressed() || event.isCtrlPressed() || event.isMetaPressed())) {
                return false;
            }
            boolean launch = pendingEnterKeyLaunch && !event.isCanceled();
            pendingEnterKeyLaunch = false;
            if (launch) {
                if (!launchFirstShownApp()) hideSearchIme();
            } else if (!event.isCanceled() && !searchQuery.isEmpty() && firstShownApp == null) {
                hideSearchIme();
            }
            return true;
        }
        return false;
    }

    private boolean handleEscDismissKeyEvent(KeyEvent ev) {
        if (!showing || ev == null) return false;
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        boolean isVirtual = ev.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD;
        int rawEvdev = isVirtual ? 0 : WaylandKeyboardController.resolveRawEvdev(ev);
        KeybindingLogic.Config cfg = PrefsStore.getKeybindings(act);
        boolean isEffectiveEsc = (isVirtual || rawEvdev <= 0)
            ? (kc == KeyEvent.KEYCODE_ESCAPE)
            : (cfg.remapFor(rawEvdev) == KeybindingLogic.EVDEV_ESC);
        if (!isEffectiveEsc) return false;

        int escKeyToken = rawEvdev > 0 ? rawEvdev : (0x10000 | kc);
        int rawMods = WaylandKeyboardController.extractRawSideMods(ev);
        if (!isVirtual && rawEvdev == KeybindingLogic.EVDEV_ALT_R) {
            rawMods &= ~KeybindingLogic.RAW_ALT_R;
        }
        boolean hasBlockingMods = (rawMods & (KeybindingLogic.RAW_CTRL_L | KeybindingLogic.RAW_CTRL_R
            | KeybindingLogic.RAW_ALT_L | KeybindingLogic.RAW_ALT_R
            | KeybindingLogic.RAW_SUPER_L | KeybindingLogic.RAW_SUPER_R)) != 0;
        if (action == KeyEvent.ACTION_DOWN) {
            if (hasBlockingMods) {
                if (pendingEscDismissKey == escKeyToken) pendingEscDismissKey = 0;
                return false;
            }
            if (ev.getRepeatCount() == 0) {
                pendingEscDismissKey = escKeyToken;
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            if (pendingEscDismissKey != escKeyToken) {
                if (hasBlockingMods) return false;
                return true;
            }
            boolean doDismiss = !ev.isCanceled();
            pendingEscDismissKey = 0;
            if (doDismiss) dismiss();
            return true;
        }
        return false;
    }

    boolean dispatchKeyEvent(KeyEvent ev) {
        if (!showing || ev == null) return false;
        if (handleEscDismissKeyEvent(ev)) return true;
        if (!searchEt.hasFocus() && handleEnterLaunchKeyEvent(ev)) return true;

        int kc = ev.getKeyCode();
        int action = ev.getAction();
        boolean isVirtual = ev.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD;
        int meta = ev.getMetaState();
        boolean hasDisallowedMods = (meta & (KeyEvent.META_CTRL_MASK
            | KeyEvent.META_ALT_MASK
            | KeyEvent.META_META_MASK
            | KeyEvent.META_SYM_ON
            | KeyEvent.META_FUNCTION_ON)) != 0;
        boolean isBackspace = kc == KeyEvent.KEYCODE_DEL;
        int uni = ev.getUnicodeChar();
        boolean isCombining = (uni & KeyCharacterMap.COMBINING_ACCENT) != 0;
        boolean isPrintableNonSpace = !isCombining && uni > 0x20
            && kc != KeyEvent.KEYCODE_SPACE && !Character.isISOControl(uni);
        if (ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                showing, searchBox.getVisibility() == View.VISIBLE, searchEt.hasFocus(),
                isVirtual, action == KeyEvent.ACTION_DOWN, hasDisallowedMods,
                isBackspace, isPrintableNonSpace, isCombining)) {
            searchEt.setShowSoftInputOnFocus(false);
            searchEt.requestFocus();
            searchEt.setSelection(searchEt.length());
            searchEt.dispatchKeyEvent(ev);
            return true;
        }
        return false;
    }

    void applyDockPosition(String dockPos) {
        String norm = ExternalDisplayLogic.normalizeDockPos(dockPos);
        int clearance = Math.max(0, host.getDockClearancePx());
        int m = dp(12);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(norm)) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(m, m + clearance, m, m);
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(norm)) {
            lp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
            lp.setMargins(m + clearance, m, m, m);
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(norm)) {
            lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            lp.setMargins(m, m, m + clearance, m);
        } else {
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(m, m, m, m + clearance);
        }
        card.setLayoutParams(lp);
    }

    void onConfigurationChanged() {
        if (!showing) return;
        applyDockPosition(host.getDockPos());
        updateCardDimensions(scrim.getWidth(), scrim.getHeight(), true);
    }

    void onInstanceStateChanged() {
        if (!showing || act.isFinishing() || act.isDestroyed()) return;
        refreshInstances(false);
    }

    private void hideSearchIme() {
        try {
            InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && searchEt.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(searchEt.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    private void updateCardDimensions(int scrimW, int scrimH, boolean rerenderIfColsChanged) {
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        String norm = ExternalDisplayLogic.normalizeDockPos(host.getDockPos());
        boolean vertDock = ExternalDisplayLogic.isVerticalDock(norm);
        int clearance = Math.max(0, host.getDockClearancePx());
        int availW = (scrimW > 0 ? scrimW : dm.widthPixels) - (vertDock ? clearance : 0);
        int availH = (scrimH > 0 ? scrimH : Math.max(dp(300), dm.heightPixels - dp(120)))
            - (vertDock ? 0 : clearance);
        int cardW = Math.min(dp(440), Math.max(dp(248), availW - dp(24)));
        int cols = Math.max(3, Math.min(5, cardW / dp(84)));
        int maxCardH = Math.max(dp(200), availH - dp(24));
        int chromeReserve = dp(stoppedHintTv.getVisibility() == View.VISIBLE ? 218 : 194);
        int maxGridH = Math.max(dp(72), Math.min(dp(380), maxCardH - chromeReserve));

        applyDockPosition(norm);
        if (cardW != lastCardW) {
            lastCardW = cardW;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
            if (lp != null && lp.width != cardW) {
                lp.width = cardW;
                card.setLayoutParams(lp);
            }
        }
        gridScroll.setMaxHeightPx(maxGridH);
        if (cols != lastGridCols) {
            lastGridCols = cols;
            if (rerenderIfColsChanged && !loadingApps) renderAppGrid();
        }
    }

    private void refreshInstances(boolean pickDefault) {
        List<Instance> all = InstanceStore.list(act);
        List<ExternalDisplayLogic.LauncherInstanceInfo> raw = new ArrayList<>(all.size());
        for (Instance inst : all) {
            if (inst == null || inst.id == null || inst.id.isEmpty()) continue;
            raw.add(new ExternalDisplayLogic.LauncherInstanceInfo(
                inst.id, inst.name != null ? inst.name : inst.id, LinuxService.isRunning(inst.id)));
        }
        orderedInstances = ExternalDisplayLogic.orderLauncherInstances(raw);

        String prevSelected = selectedInstId;
        if (pickDefault || !hasInstanceId(orderedInstances, selectedInstId)) {
            selectedInstId = ExternalDisplayLogic.selectDefaultLauncherInstanceId(
                orderedInstances, host.getActiveWindowInstanceId(), lastSelectedInstId);
        }
        if (!selectedInstId.isEmpty()) lastSelectedInstId = selectedInstId;

        renderInstanceChips();
        updateStoppedHint();
        if (!pickDefault && !selectedInstId.equals(prevSelected)) {
            loadSelectedInstanceApps(false);
        }
    }

    private static boolean hasInstanceId(List<ExternalDisplayLogic.LauncherInstanceInfo> list, String id) {
        if (id == null || id.isEmpty()) return false;
        for (ExternalDisplayLogic.LauncherInstanceInfo info : list) {
            if (id.equals(info.id)) return true;
        }
        return false;
    }

    private void renderInstanceChips() {
        instRow.removeAllViews();
        if (orderedInstances.isEmpty()) {
            instScroll.setVisibility(View.GONE);
            searchBox.setVisibility(View.GONE);
            return;
        }
        instScroll.setVisibility(View.VISIBLE);
        searchBox.setVisibility(View.VISIBLE);

        View selectedChip = null;
        for (int i = 0; i < orderedInstances.size(); i++) {
            final ExternalDisplayLogic.LauncherInstanceInfo info = orderedInstances.get(i);
            final boolean sel = info.id.equals(selectedInstId);

            LinearLayout chip = new LinearLayout(act);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(10), dp(6), dp(11), dp(6));
            chip.setBackground(makePillRipple(
                sel ? 0x333B82F6 : 0x14FFFFFF,
                sel ? 0x9960A5FA : 0x24FFFFFF,
                0x33FFFFFF, 999));
            chip.setClickable(true);
            chip.setFocusable(false);

            View dot = new View(act);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(info.running ? 0xFF4ADE80 : 0xFF64748B);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(6), dp(6));
            dlp.setMarginEnd(dp(6));
            chip.addView(dot, dlp);

            TextView tv = new TextView(act);
            tv.setText(info.name);
            tv.setTextColor(sel ? Color.WHITE : 0xFFCBD5E1);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(140));
            tv.setIncludeFontPadding(false);
            chip.addView(tv);

            chip.setOnClickListener(v -> {
                if (!info.id.equals(selectedInstId)) {
                    selectedInstId = info.id;
                    lastSelectedInstId = info.id;
                    renderInstanceChips();
                    updateStoppedHint();
                    loadSelectedInstanceApps(false);
                }
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.setMarginStart(dp(6));
            instRow.addView(chip, clp);
            if (sel) selectedChip = chip;
        }

        final View targetChip = selectedChip;
        if (targetChip != null) {
            instScroll.post(() -> {
                if (!showing || targetChip.getParent() != instRow) return;
                int vw = instScroll.getWidth();
                int sx = instScroll.getScrollX();
                if (vw > 0) {
                    if (targetChip.getLeft() < sx) {
                        instScroll.smoothScrollTo(Math.max(0, targetChip.getLeft() - dp(12)), 0);
                    } else if (targetChip.getRight() > sx + vw) {
                        instScroll.smoothScrollTo(Math.max(0, targetChip.getRight() - vw + dp(12)), 0);
                    }
                }
            });
        }
    }

    private void updateStoppedHint() {
        boolean showHint = false;
        if (!selectedInstId.isEmpty()) {
            for (ExternalDisplayLogic.LauncherInstanceInfo info : orderedInstances) {
                if (selectedInstId.equals(info.id)) {
                    showHint = !info.running;
                    break;
                }
            }
        }
        int want = showHint ? View.VISIBLE : View.GONE;
        if (stoppedHintTv.getVisibility() != want) {
            stoppedHintTv.setVisibility(want);
            if (showing) updateCardDimensions(scrim.getWidth(), scrim.getHeight(), false);
        }
    }

    private void loadSelectedInstanceApps(boolean forceRefresh) {
        final int gen = ++loadGen;
        if (selectedInstId.isEmpty()) {
            loadingApps = false;
            loadedApps = Collections.emptyList();
            countTv.setText("");
            renderAppGrid();
            return;
        }
        final Instance inst = InstanceStore.find(act, selectedInstId);
        if (inst == null) {
            loadingApps = false;
            loadedApps = Collections.emptyList();
            countTv.setText("");
            renderAppGrid();
            return;
        }
        if (!forceRefresh && AppCatalog.isCached(inst.id)) {
            loadingApps = false;
            loadedApps = filterVisibleApps(inst, AppCatalog.scan(inst, false));
            renderAppGrid();
            return;
        }

        loadingApps = true;
        loadedApps = Collections.emptyList();
        countTv.setText("");
        renderLoadingState();

        Thread t = new Thread(() -> {
            List<AppCatalog.LinuxApp> scanned = AppCatalog.scan(inst, forceRefresh);
            List<AppCatalog.LinuxApp> visible = filterVisibleApps(inst, scanned);
            act.runOnUiThread(() -> {
                if (!showing || gen != loadGen || act.isFinishing() || act.isDestroyed()) return;
                loadingApps = false;
                loadedApps = visible;
                renderAppGrid();
                if (forceRefresh) {
                    Toast.makeText(act,
                        I18n.p(S.inst_scanned_apps_one, S.inst_scanned_apps_other, scanned.size()),
                        Toast.LENGTH_SHORT).show();
                }
            });
        }, "StartMenuScan");
        t.setDaemon(true);
        t.start();
    }

    private List<AppCatalog.LinuxApp> filterVisibleApps(Instance inst, List<AppCatalog.LinuxApp> all) {
        if (all == null || all.isEmpty()) return Collections.emptyList();
        boolean allowDesktopWm = host.includeDesktopWmApps();
        List<AppCatalog.LinuxApp> out = new ArrayList<>(all.size());
        for (AppCatalog.LinuxApp app : all) {
            if (app != null && AppCatalog.isVisible(inst, app) && (allowDesktopWm || !app.desktopWm)) {
                out.add(app);
            }
        }
        return out;
    }

    private void renderLoadingState() {
        firstShownInst = null;
        firstShownApp = null;
        pendingEnterKeyLaunch = false;
        gridHost.removeAllViews();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(16), dp(28), dp(16), dp(28));

        ProgressBar pb = new ProgressBar(act);
        box.addView(pb, new LinearLayout.LayoutParams(dp(24), dp(24)));

        TextView tv = new TextView(act);
        tv.setText(I18n.t(S.ext_launcher_loading));
        tv.setTextColor(0xFF94A3B8);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setPadding(0, dp(10), 0, 0);
        box.addView(tv);

        gridHost.addView(box, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private boolean canLaunchFirstShownApp() {
        return showing && !loadingApps && !searchQuery.isEmpty()
            && firstShownInst != null && firstShownApp != null
            && selectedInstId.equals(firstShownInst.id);
    }

    private boolean launchFirstShownApp() {
        if (!canLaunchFirstShownApp()) {
            return false;
        }
        Instance inst = firstShownInst;
        AppCatalog.LinuxApp app = firstShownApp;
        dismiss();
        host.onLaunchApp(inst, app);
        return true;
    }

    private void renderAppGrid() {
        firstShownInst = null;
        firstShownApp = null;
        gridHost.removeAllViews();
        if (orderedInstances.isEmpty()) {
            countTv.setText("");
            renderEmptyState(I18n.t(S.ext_launcher_empty_instances));
            return;
        }
        final Instance inst = InstanceStore.find(act, selectedInstId);
        if (inst == null) {
            countTv.setText("");
            renderEmptyState(I18n.t(S.ext_launcher_empty_instances));
            return;
        }

        List<AppCatalog.LinuxApp> shown = new ArrayList<>(loadedApps.size());
        for (AppCatalog.LinuxApp a : loadedApps) {
            if (!searchQuery.isEmpty()) {
                String hay = (a.name + " " + a.execBase + " " + a.key + " " + a.execClean)
                    .toLowerCase(I18n.currentLocale());
                if (!hay.contains(searchQuery)) continue;
            }
            shown.add(a);
        }

        countTv.setText(shown.isEmpty() ? "" : ("\u00b7 " + shown.size()));
        if (shown.isEmpty()) {
            renderEmptyState(I18n.t(searchQuery.isEmpty()
                ? S.ext_launcher_empty_apps : S.ext_launcher_empty_search));
            return;
        }
        firstShownInst = inst;
        firstShownApp = shown.get(0);

        int cols = Math.max(3, lastGridCols);
        int iconSize = dp(44);
        int iconBoxSize = dp(46);
        int monoSize = dp(44);
        int strokePx = Math.max(1, Math.round(0.5f * act.getResources().getDisplayMetrics().density));

        for (int i = 0; i < shown.size(); i += cols) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (idx < shown.size()) {
                    boolean primaryMatch = (idx == 0 && !searchQuery.isEmpty());
                    row.addView(buildAppTile(inst, shown.get(idx), iconBoxSize, iconSize, monoSize, strokePx, primaryMatch), lp);
                } else {
                    row.addView(new View(act), lp);
                }
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = dp(2);
            gridHost.addView(row, rlp);
        }
        gridScroll.scrollTo(0, 0);
    }

    private void renderEmptyState(String msg) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(20), dp(28), dp(20), dp(28));

        ImageView iv = new ImageView(act);
        iv.setImageResource(R.drawable.ic_apps);
        iv.setImageTintList(ColorStateList.valueOf(0xFF4B5563));
        box.addView(iv, new LinearLayout.LayoutParams(dp(30), dp(30)));

        TextView tv = new TextView(act);
        tv.setText(msg);
        tv.setTextColor(0xFF94A3B8);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(10), 0, 0);
        box.addView(tv);

        gridHost.addView(box, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private View buildAppTile(Instance inst, AppCatalog.LinuxApp app,
                              int iconBoxSize, int iconSize, int monoSize, int strokePx,
                              boolean primaryMatch) {
        LinearLayout tile = new LinearLayout(act);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(4), dp(8), dp(4), dp(6));
        tile.setBackground(primaryMatch
            ? makePillRipple(0x243B82F6, 0x6660A5FA, 0x33FFFFFF, 12)
            : UiKit.rippleRound(act, Color.TRANSPARENT, 0x26FFFFFF, 12f));
        tile.setClickable(true);
        tile.setFocusable(false);

        FrameLayout iconBox = new FrameLayout(act);
        FrameLayout iconFrame = new FrameLayout(act);
        GradientDrawable frameBg = new GradientDrawable();
        frameBg.setShape(GradientDrawable.RECTANGLE);
        frameBg.setCornerRadius(dp(10));
        frameBg.setColor(0x12FFFFFF);
        frameBg.setStroke(strokePx, 0x24FFFFFF);
        iconFrame.setBackground(frameBg);

        ImageView iv = new ImageView(act);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        UiKit.clipRounded(iv, dp(10));
        Bitmap cached = AppCatalog.getMemCachedIcon(inst.id, app.iconName);
        if (cached != null) {
            iv.setImageBitmap(cached);
        } else {
            iv.setImageBitmap(AppCatalog.getOrMakeMonogram(app.name, monoSize));
            final String tag = inst.id + "|" + app.key;
            iv.setTag(tag);
            AppCatalog.loadIconAsync(act, inst, app, bmp -> {
                if (bmp != null && showing && tag.equals(iv.getTag())
                        && !act.isFinishing() && !act.isDestroyed()) {
                    iv.setImageBitmap(bmp);
                }
            });
        }
        iconFrame.addView(iv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        iconBox.addView(iconFrame, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));

        if (app.terminal || app.desktopWm) {
            TextView badge = new TextView(act);
            badge.setText(app.terminal ? ">_" : "WM");
            badge.setTextColor(app.terminal ? 0xFF93C5FD : 0xFFA5B4FC);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f);
            badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            badge.setIncludeFontPadding(false);
            badge.setPadding(dp(3), dp(1), dp(3), dp(1));
            badge.setBackground(makeRoundBg(0xE60F172A, app.terminal ? 0x8060A5FA : 0x80818CF8, 4));
            iconBox.addView(badge, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END));
        }
        tile.addView(iconBox, new LinearLayout.LayoutParams(iconBoxSize, iconBoxSize));

        TextView label = new TextView(act);
        label.setText(app.name);
        label.setTextColor(0xFFE5E7EB);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setLineSpacing(0f, 1.05f);
        label.setIncludeFontPadding(false);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(5);
        tile.addView(label, llp);

        tile.setOnClickListener(v -> {
            dismiss();
            host.onLaunchApp(inst, app);
        });
        return tile;
    }

    private ImageView buildHeaderIconBtn(int iconRes, String desc) {
        ImageView iv = new ImageView(act);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(0xFFCBD5E1));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(7), dp(7), dp(7), dp(7));
        iv.setBackground(UiKit.rippleRound(act, Color.TRANSPARENT, 0x26FFFFFF, 10f));
        iv.setClickable(true);
        iv.setFocusable(false);
        iv.setContentDescription(desc);
        return iv;
    }

    private LinearLayout buildFooterActionButton(int iconRes, String label,
                                                 int fillColor, int strokeColor, int fgColor) {
        LinearLayout btn = new LinearLayout(act);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(10), 0, dp(10), 0);
        btn.setBackground(makePillRipple(fillColor, strokeColor, 0x33FFFFFF, 10));
        btn.setClickable(true);
        btn.setFocusable(false);

        ImageView iv = new ImageView(act);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(fgColor));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(15), dp(15));
        ilp.setMarginEnd(dp(6));
        btn.addView(iv, ilp);

        TextView tv = new TextView(act);
        tv.setText(label);
        tv.setTextColor(fgColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setIncludeFontPadding(false);
        btn.addView(tv);
        return btn;
    }

    private GradientDrawable makeRoundBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(radiusDp));
        bg.setColor(fillColor);
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private Drawable makePillRipple(int fillColor, int strokeColor, int rippleColor, int radiusDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setCornerRadius(dp(radiusDp));
        mask.setColor(Color.WHITE);
        GradientDrawable content = makeRoundBg(fillColor, strokeColor, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * act.getResources().getDisplayMetrics().density));
    }
}
