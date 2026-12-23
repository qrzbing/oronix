package today.honkai.oronix.display;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.ui.UiKit;

/**
 * 4-orientation (bottom/top/left/right) frosted-glass floating dock capsule for
 * TouchpadControllerActivity, hosting the pinned All Apps launcher tile and active Linux windows.
 */
final class TouchpadDockView extends DimWakeContainer {
    interface Host {
        boolean isActivityAlive();
        boolean isStartMenuOpen();
        boolean shouldHideDockForTablet();
        boolean isLandscape();
        boolean isWideLandscape();
        boolean isImeVisible();

        void onLauncherTileClicked();
        void onWindowTileClicked(int winId);
        void onWindowTileLongPressed(View anchor, WaylandServer.WindowSnapshot w,
                                     ExternalDisplayLogic.DockWindowInfo info);
        void onDockPositionApplied(String normPos, boolean changed);
        void onDockWindowsRefreshed(boolean empty);
        void onDockBoundsChanged();
        void onDockVisibilityChanged(boolean visible, boolean changed);
    }

    private final Host host;
    private final LinearLayout dockContainer;
    private final LinearLayout dockLauncherTile;
    private final View dockLauncherDivider;
    private final FrameLayout dockScrollHost;
    private final HorizontalScrollView dockHScroll;
    private final ScrollView dockVScroll;
    private final LinearLayout dockItems;

    private String dockPos = ExternalDisplayLogic.DEFAULT_DOCK_POS;
    private boolean dockLayoutInitialized = false;
    private int lastScrolledActiveWinId = 0;

    TouchpadDockView(Context ctx, DimHost dimHost, Host host) {
        super(ctx, dimHost, true, true);
        this.host = host;

        setBackground(makeRoundBg(ctx, 0xCC141821, 0x33FFFFFF, 18));
        setElevation(dp(ctx, 6));
        UiKit.clipRounded(this, dp(ctx, 18));
        setClickable(true);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setVisibility(View.GONE);
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            updateGestureExclusion();
            host.onDockBoundsChanged();
        });

        dockContainer = new LinearLayout(ctx);
        dockContainer.setGravity(Gravity.CENTER);
        dockContainer.setFocusable(false);
        dockContainer.setFocusableInTouchMode(false);
        addView(dockContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockLauncherTile = new LinearLayout(ctx);
        dockLauncherTile.setGravity(Gravity.CENTER);
        dockLauncherTile.setClickable(true);
        dockLauncherTile.setFocusable(false);
        dockLauncherTile.setFocusableInTouchMode(false);
        dockLauncherTile.setContentDescription(I18n.t(S.ext_dock_apps_title));
        dockLauncherTile.setOnClickListener(v -> host.onLauncherTileClicked());
        dockContainer.addView(dockLauncherTile, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockLauncherDivider = new View(ctx);
        dockLauncherDivider.setBackgroundColor(0x2EFFFFFF);
        dockLauncherDivider.setFocusable(false);
        dockLauncherDivider.setVisibility(View.GONE);
        dockContainer.addView(dockLauncherDivider);

        dockScrollHost = new FrameLayout(ctx);
        dockScrollHost.setFocusable(false);
        dockScrollHost.setFocusableInTouchMode(false);
        dockScrollHost.setVisibility(View.GONE);
        dockContainer.addView(dockScrollHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockHScroll = new HorizontalScrollView(ctx);
        dockHScroll.setHorizontalScrollBarEnabled(false);
        dockHScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        dockHScroll.setFillViewport(false);
        dockHScroll.setFocusable(false);
        dockHScroll.setFocusableInTouchMode(false);
        dockScrollHost.addView(dockHScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockVScroll = new ScrollView(ctx);
        dockVScroll.setVerticalScrollBarEnabled(false);
        dockVScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        dockVScroll.setFillViewport(false);
        dockVScroll.setFocusable(false);
        dockVScroll.setFocusableInTouchMode(false);
        dockVScroll.setVisibility(View.GONE);
        dockScrollHost.addView(dockVScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockItems = new LinearLayout(ctx);
        dockItems.setFocusable(false);
        dockItems.setFocusableInTouchMode(false);
    }

    String getDockPos() {
        return dockPos;
    }

    int computeClearancePx() {
        if (getVisibility() != View.VISIBLE) return 0;
        boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        int size = vert ? getWidth() : getHeight();
        return size > 0 ? (size + dp(getContext(), 8)) : 0;
    }

    void applyPosition(String newPos, boolean forceRebuild, boolean attachedToController, int activeWinId) {
        String norm = ExternalDisplayLogic.normalizeDockPos(newPos);
        boolean changed = !dockLayoutInitialized || !norm.equals(dockPos);
        if (!changed && !forceRebuild) return;
        dockPos = norm;
        dockLayoutInitialized = true;

        Context ctx = getContext();
        boolean vert = ExternalDisplayLogic.isVerticalDock(norm);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(norm)) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(norm)) {
            lp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
            lp.setMargins(dp(ctx, 8), dp(ctx, 12), dp(ctx, 8), dp(ctx, 12));
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(norm)) {
            lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            lp.setMargins(dp(ctx, 8), dp(ctx, 12), dp(ctx, 8), dp(ctx, 12));
        } else {
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));
        }
        setLayoutParams(lp);

        dockContainer.setOrientation(vert ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        dockContainer.setPadding(
            vert ? dp(ctx, 5) : dp(ctx, 7),
            vert ? dp(ctx, 7) : dp(ctx, 5),
            vert ? dp(ctx, 5) : dp(ctx, 7),
            vert ? dp(ctx, 7) : dp(ctx, 5));

        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            vert ? dp(ctx, 28) : Math.max(1, dp(ctx, 1)),
            vert ? Math.max(1, dp(ctx, 1)) : dp(ctx, 28));
        if (vert) dlp.setMargins(0, dp(ctx, 4), 0, dp(ctx, 4));
        else dlp.setMargins(dp(ctx, 4), 0, dp(ctx, 4), 0);
        dockLauncherDivider.setLayoutParams(dlp);

        rebuildLauncherTile();

        ViewGroup wantScroll = vert ? dockVScroll : dockHScroll;
        if (dockItems.getParent() != wantScroll) {
            if (dockItems.getParent() instanceof ViewGroup) {
                ((ViewGroup) dockItems.getParent()).removeView(dockItems);
            }
            dockItems.setOrientation(vert ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            dockItems.setGravity(Gravity.CENTER);
            dockItems.setPadding(0, 0, 0, 0);
            wantScroll.addView(dockItems, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        dockHScroll.setVisibility(vert ? View.GONE : View.VISIBLE);
        dockVScroll.setVisibility(vert ? View.VISIBLE : View.GONE);

        host.onDockPositionApplied(norm, changed);

        if (attachedToController) {
            refreshWindows(activeWinId);
        } else {
            updateVisibility();
        }
    }

    void rebuildLauncherTile() {
        Context ctx = getContext();
        boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        boolean active = host.isStartMenuOpen();
        dockLauncherTile.removeAllViews();
        dockLauncherTile.setOrientation(vert ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        dockLauncherTile.setGravity(Gravity.CENTER);
        if (vert) {
            dockLauncherTile.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            dockLauncherTile.setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
        } else {
            dockLauncherTile.setPadding(dp(ctx, 5), dp(ctx, 4), dp(ctx, 5), dp(ctx, 4));
        }
        dockLauncherTile.setBackground(makeDockTileBg(ctx, active));

        View activeDot = new View(ctx);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.RECTANGLE);
        dotBg.setCornerRadius(dp(ctx, 999));
        dotBg.setColor(0xFF60A5FA);
        activeDot.setBackground(dotBg);
        activeDot.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        activeDot.setFocusable(false);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
            vert ? dp(ctx, 3) : dp(ctx, 10),
            vert ? dp(ctx, 10) : dp(ctx, 3));

        LinearLayout contentCol = new LinearLayout(ctx);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setGravity(Gravity.CENTER_HORIZONTAL);
        contentCol.setFocusable(false);
        contentCol.setFocusableInTouchMode(false);

        int iconSize = dp(ctx, 38);
        int iconBoxSize = dp(ctx, 40);
        int iconStrokePx = Math.max(1, Math.round(0.5f * getResources().getDisplayMetrics().density));

        FrameLayout iconBox = new FrameLayout(ctx);
        iconBox.setFocusable(false);

        FrameLayout iconFrame = new FrameLayout(ctx);
        GradientDrawable frameBg = new GradientDrawable();
        frameBg.setShape(GradientDrawable.RECTANGLE);
        frameBg.setCornerRadius(dp(ctx, 9));
        frameBg.setColor(active ? 0x383B82F6 : 0x1EFFFFFF);
        frameBg.setStroke(iconStrokePx, active ? 0x8060A5FA : 0x30FFFFFF);
        iconFrame.setBackground(frameBg);
        iconFrame.setFocusable(false);

        ImageView iv = new ImageView(ctx);
        iv.setImageResource(R.drawable.ic_apps);
        iv.setImageTintList(ColorStateList.valueOf(active ? Color.WHITE : 0xFFE5E7EB));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(ctx, 9), dp(ctx, 9), dp(ctx, 9), dp(ctx, 9));
        iv.setFocusable(false);
        iconFrame.addView(iv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        iconBox.addView(iconFrame, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));
        contentCol.addView(iconBox, new LinearLayout.LayoutParams(iconBoxSize, iconBoxSize));

        TextView tv = new TextView(ctx);
        tv.setText(I18n.t(S.ext_dock_apps));
        tv.setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(ctx, 50));
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setFocusable(false);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tvLp.topMargin = dp(ctx, 2);
        contentCol.addView(tv, tvLp);

        addTileWithEdgeDot(ctx, dockLauncherTile, contentCol, activeDot, dotLp);
    }

    void refreshWindows(int activeWinId) {
        Context ctx = getContext();
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(null);
        wins.sort((a, b) -> Integer.compare(a.winId, b.winId));

        boolean empty = wins.isEmpty();
        host.onDockWindowsRefreshed(empty);
        dockLauncherDivider.setVisibility(empty ? View.GONE : View.VISIBLE);
        dockScrollHost.setVisibility(empty ? View.GONE : View.VISIBLE);

        final boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        final int prevScrollX = dockHScroll.getScrollX();
        final int prevScrollY = dockVScroll.getScrollY();
        final boolean activeChanged = activeWinId > 0 && activeWinId != lastScrolledActiveWinId;
        lastScrolledActiveWinId = activeWinId;

        List<ExternalDisplayLogic.DockWindowInfo> dockInfos = new ArrayList<>(wins.size());
        for (int i = 0; i < wins.size(); i++) {
            WaylandServer.WindowSnapshot w = wins.get(i);
            dockInfos.add(new ExternalDisplayLogic.DockWindowInfo(
                w.winId,
                w.title,
                w.appId,
                w.appKey,
                w.parentWinId,
                w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE,
                w.winId == activeWinId));
        }
        List<String> labels = ExternalDisplayLogic.computeDockLabels(dockInfos);

        dockItems.removeAllViews();
        View activeTile = null;
        int monoSize = dp(ctx, 40);
        int iconSize = dp(ctx, 38);
        int iconBoxSize = dp(ctx, 40);
        int iconStrokePx = Math.max(1, Math.round(0.5f * getResources().getDisplayMetrics().density));

        for (int i = 0; i < wins.size(); i++) {
            final WaylandServer.WindowSnapshot w = wins.get(i);
            final ExternalDisplayLogic.DockWindowInfo info = dockInfos.get(i);
            final boolean active = info.isActive;
            final String shortLabel = i < labels.size() ? labels.get(i) : ("#" + w.winId);
            final String fullTitle = !w.title.isEmpty() ? w.title
                : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));

            LinearLayout tile = new LinearLayout(ctx);
            tile.setOrientation(vert ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            if (vert) {
                tile.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
                tile.setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
            } else {
                tile.setPadding(dp(ctx, 5), dp(ctx, 4), dp(ctx, 5), dp(ctx, 4));
            }
            tile.setBackground(makeDockTileBg(ctx, active));
            tile.setAlpha(w.closeRequested ? 0.5f : 1.0f);
            tile.setClickable(true);
            tile.setLongClickable(true);
            tile.setFocusable(false);
            tile.setFocusableInTouchMode(false);
            tile.setContentDescription(fullTitle);

            /* macOS outer-edge active pill dot (space-reserved via VISIBLE/INVISIBLE) */
            View activeDot = new View(ctx);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.RECTANGLE);
            dotBg.setCornerRadius(dp(ctx, 999));
            dotBg.setColor(0xFF60A5FA);
            activeDot.setBackground(dotBg);
            activeDot.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            activeDot.setFocusable(false);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                vert ? dp(ctx, 3) : dp(ctx, 10),
                vert ? dp(ctx, 10) : dp(ctx, 3));

            LinearLayout contentCol = new LinearLayout(ctx);
            contentCol.setOrientation(LinearLayout.VERTICAL);
            contentCol.setGravity(Gravity.CENTER_HORIZONTAL);
            contentCol.setFocusable(false);
            contentCol.setFocusableInTouchMode(false);

            FrameLayout iconBox = new FrameLayout(ctx);
            iconBox.setFocusable(false);
            iconBox.setFocusableInTouchMode(false);

            FrameLayout iconFrame = new FrameLayout(ctx);
            GradientDrawable frameBg = new GradientDrawable();
            frameBg.setShape(GradientDrawable.RECTANGLE);
            frameBg.setCornerRadius(dp(ctx, 9));
            frameBg.setColor(0x12FFFFFF);
            frameBg.setStroke(iconStrokePx, 0x24FFFFFF);
            iconFrame.setBackground(frameBg);
            iconFrame.setFocusable(false);

            ImageView iv = new ImageView(ctx);
            Bitmap bmp = w.icon != null
                ? w.icon
                : AppCatalog.getOrMakeMonogram(ExternalDisplayLogic.dockMonogramSeed(info), monoSize);
            iv.setImageBitmap(bmp);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            UiKit.clipRounded(iv, dp(ctx, 9));
            iv.setFocusable(false);
            iconFrame.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            iconBox.addView(iconFrame, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));

            if (w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE) {
                View modalDot = new View(ctx);
                GradientDrawable mdBg = new GradientDrawable();
                mdBg.setShape(GradientDrawable.OVAL);
                mdBg.setColor(0xFFA78BFA);
                mdBg.setStroke(dp(ctx, 1), 0xFF141821);
                modalDot.setBackground(mdBg);
                modalDot.setFocusable(false);
                iconBox.addView(modalDot, new FrameLayout.LayoutParams(
                    dp(ctx, 8), dp(ctx, 8), Gravity.TOP | Gravity.END));
            }

            contentCol.addView(iconBox, new LinearLayout.LayoutParams(iconBoxSize, iconBoxSize));

            TextView tv = new TextView(ctx);
            tv.setText(shortLabel);
            tv.setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(ctx, 50));
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setFocusable(false);
            LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tvLp.topMargin = dp(ctx, 2);
            contentCol.addView(tv, tvLp);

            addTileWithEdgeDot(ctx, tile, contentCol, activeDot, dotLp);

            final int wid = w.winId;
            tile.setOnClickListener(v -> host.onWindowTileClicked(wid));
            tile.setOnLongClickListener(v -> {
                host.onWindowTileLongPressed(v, w, info);
                return true;
            });

            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                if (vert) tlp.topMargin = dp(ctx, 4);
                else tlp.setMarginStart(dp(ctx, 4));
            }
            dockItems.addView(tile, tlp);
            if (active) activeTile = tile;
        }

        updateVisibility();

        final View targetActiveTile = activeChanged ? activeTile : null;
        final View scroller = vert ? dockVScroll : dockHScroll;
        if (dockItems.getChildCount() > 0) {
            scroller.post(() -> {
                if (!host.isActivityAlive()) return;
                if (vert) {
                    dockVScroll.scrollTo(0, prevScrollY);
                    if (targetActiveTile != null && targetActiveTile.getParent() == dockItems) {
                        int viewH = dockVScroll.getHeight();
                        int curY = dockVScroll.getScrollY();
                        int top = targetActiveTile.getTop();
                        int bot = targetActiveTile.getBottom();
                        if (viewH > 0) {
                            if (top < curY) {
                                dockVScroll.smoothScrollTo(0, Math.max(0, top - dp(ctx, 8)));
                            } else if (bot > curY + viewH) {
                                dockVScroll.smoothScrollTo(0, Math.max(0, bot - viewH + dp(ctx, 8)));
                            }
                        }
                    }
                } else {
                    dockHScroll.scrollTo(prevScrollX, 0);
                    if (targetActiveTile != null && targetActiveTile.getParent() == dockItems) {
                        int viewW = dockHScroll.getWidth();
                        int curX = dockHScroll.getScrollX();
                        int left = targetActiveTile.getLeft();
                        int right = targetActiveTile.getRight();
                        if (viewW > 0) {
                            if (left < curX) {
                                dockHScroll.smoothScrollTo(Math.max(0, left - dp(ctx, 8)), 0);
                            } else if (right > curX + viewW) {
                                dockHScroll.smoothScrollTo(Math.max(0, right - viewW + dp(ctx, 8)), 0);
                            }
                        }
                    }
                }
            });
        }
    }

    void updateVisibility() {
        /* Always includes the pinned All Apps launcher tile (1 + open windows). */
        boolean hideForTablet = host.shouldHideDockForTablet();
        boolean show = !hideForTablet && ExternalDisplayLogic.shouldShowDock(
            1 + dockItems.getChildCount(), dockPos, host.isLandscape(), host.isWideLandscape(), host.isImeVisible());
        int want = show ? View.VISIBLE : View.GONE;
        boolean visChanged = getVisibility() != want;
        setVisibility(want);
        updateGestureExclusion();
        host.onDockVisibilityChanged(show, visChanged);
    }

    void updateGestureExclusion() {
        if (!ExternalDisplayLogic.isVerticalDock(dockPos) || getVisibility() != View.VISIBLE) {
            setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int maxH = dp(getContext(), 200);
        int top = h > maxH ? (h - maxH) / 2 : 0;
        int bottom = Math.min(h, top + maxH);
        setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, top, w, bottom)));
    }

    private void addTileWithEdgeDot(Context ctx, LinearLayout tile, LinearLayout contentCol,
                                    View activeDot, LinearLayout.LayoutParams dotLp) {
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(dockPos)) {
            dotLp.bottomMargin = dp(ctx, 3);
            tile.addView(activeDot, dotLp);
            tile.addView(contentCol, colLp);
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(dockPos)) {
            dotLp.rightMargin = dp(ctx, 3);
            tile.addView(activeDot, dotLp);
            tile.addView(contentCol, colLp);
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(dockPos)) {
            dotLp.leftMargin = dp(ctx, 3);
            tile.addView(contentCol, colLp);
            tile.addView(activeDot, dotLp);
        } else {
            dotLp.topMargin = dp(ctx, 3);
            tile.addView(contentCol, colLp);
            tile.addView(activeDot, dotLp);
        }
    }

    private static Drawable makeDockTileBg(Context ctx, boolean active) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setCornerRadius(dp(ctx, 12));
        mask.setColor(Color.WHITE);
        Drawable content = active ? makeRoundBg(ctx, 0x2E3B82F6, 0x8060A5FA, 12) : null;
        return new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), content, mask);
    }

    static LinearLayout buildEmptyOverlay(Context ctx, Runnable onOpenOronix, Runnable onReturnPhone) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(ctx, 24), dp(ctx, 20), dp(ctx, 24), dp(ctx, 20));
        box.setFocusable(false);
        box.setFocusableInTouchMode(false);

        ImageView icon = new ImageView(ctx);
        icon.setImageResource(R.drawable.ic_display);
        icon.setImageTintList(ColorStateList.valueOf(0xFF6B7280));
        icon.setFocusable(false);
        box.addView(icon, new LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)));

        TextView t = new TextView(ctx);
        t.setText(I18n.t(S.ext_empty_title));
        t.setTextColor(0xFFF3F4F6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(ctx, 12), 0, dp(ctx, 4));
        t.setFocusable(false);
        box.addView(t);

        TextView s = new TextView(ctx);
        s.setText(I18n.t(S.ext_empty_sub));
        s.setTextColor(0xFF9CA3AF);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, 0, 0, dp(ctx, 18));
        s.setFocusable(false);
        box.addView(s);

        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER);
        btns.setFocusable(false);

        TextView openBtn = TouchpadTopBarView.buildPill(
            ctx, I18n.t(S.ext_empty_open_oronix), 0xFF1D3461, 0xFF3B82F6, 0xFFDBEAFE);
        openBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        openBtn.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8));
        openBtn.setOnClickListener(v -> onOpenOronix.run());
        btns.addView(openBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView retBtn = TouchpadTopBarView.buildPill(
            ctx, I18n.t(S.ext_empty_return_phone), 0xFF1F242E, 0xFF374151, 0xFFE5E7EB);
        retBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        retBtn.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8));
        retBtn.setOnClickListener(v -> onReturnPhone.run());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMarginStart(dp(ctx, 10));
        btns.addView(retBtn, rlp);

        box.addView(btns);
        return box;
    }

    static void updateEmptyOverlayPadding(View emptyOverlay, String normPos) {
        if (emptyOverlay == null) return;
        Context ctx = emptyOverlay.getContext();
        int baseH = dp(ctx, 24), baseV = dp(ctx, 20), reserve = dp(ctx, 76);
        emptyOverlay.setPadding(
            ExternalDisplayLogic.DOCK_POS_LEFT.equals(normPos) ? baseH + reserve : baseH,
            ExternalDisplayLogic.DOCK_POS_TOP.equals(normPos) ? baseV + reserve : baseV,
            ExternalDisplayLogic.DOCK_POS_RIGHT.equals(normPos) ? baseH + reserve : baseH,
            ExternalDisplayLogic.DOCK_POS_BOTTOM.equals(normPos) ? baseV + reserve : baseV);
    }
}
