package today.honkai.oronix.display;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.HashSet;

import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * Unobtrusive in-window hint offered when the resize keyboard layout keeps bouncing for an app
 * ({@link ImePolicyLogic#isResizeLayoutBounce}): a translucent card naming the app (with its
 * icon) and two actions — switch this app to the Pan layout, or stop hinting for this
 * session. Mounted inside the root FrameLayout (no PopupWindow, so no window-focus loss), never
 * focusable, and gone by itself after {@link #SHOW_MS}.
 */
final class ImeLayoutHint {
    /** Long enough to read two short lines and decide; the card does not block anything meanwhile. */
    private static final long SHOW_MS = 10000L;

    /* Session state: lives as long as the app process. */
    private static boolean sessionMuted;
    private static final HashSet<String> SHOWN_APPS = new HashSet<>();
    private static final HashMap<String, Integer> BOUNCES = new HashMap<>();

    private final WaylandActivity act;
    private View card;
    private final Runnable autoDismiss = this::dismiss;

    ImeLayoutHint(WaylandActivity act) {
        this.act = act;
    }

    void onResizeBounce(int winId) {
        String app = WaylandServer.windowAppIdentity(winId);
        Integer prev = BOUNCES.get(app);
        int count = (prev != null ? prev : 0) + 1;
        BOUNCES.put(app, count);
        if (!ImePolicyLogic.shouldShowLayoutHint(sessionMuted, SHOWN_APPS.contains(app),
                card != null, !app.isEmpty(), count)) {
            return;
        }
        if (act.root == null || act.isFinishing() || act.isDestroyed()) return;
        SHOWN_APPS.add(app);
        show(winId);
    }

    private void show(int winId) {
        String label = WaylandServer.windowAppLabel(winId);
        Bitmap icon = WaylandServer.getWindowIcon(winId);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(act.dp(14), act.dp(12), act.dp(14), act.dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC1B1C1F);
        bg.setCornerRadius(act.dp(16));
        bg.setStroke(Math.max(1, act.dp(1)), 0x33FFFFFF);
        box.setBackground(bg);

        if (icon != null) {
            ImageView iv = new ImageView(act);
            iv.setImageBitmap(icon);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(act.dp(40), act.dp(40));
            ilp.rightMargin = act.dp(12);
            box.addView(iv, ilp);
        }

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(I18n.t(S.setsec_ime_layout_hint_title), 15f, 0xFFFFFFFF, true);
        TextView body = text(I18n.t(S.setsec_ime_layout_hint_body, label), 13f, 0xD9FFFFFF, false);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(title);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = act.dp(2);
        col.addView(body, blp);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        TextView enable = button(I18n.t(S.setsec_ime_layout_hint_enable), true);
        enable.setOnClickListener(v -> {
            boolean ok = WaylandServer.setWindowAppImeMode(act, winId, ImePolicyLogic.IME_MODE_PAN);
            if (ok) {
                Toast.makeText(act, I18n.t(S.setsec_ime_layout_hint_done, label), Toast.LENGTH_SHORT).show();
            }
            dismiss();
        });
        TextView mute = button(I18n.t(S.setsec_ime_layout_hint_mute), false);
        mute.setOnClickListener(v -> {
            sessionMuted = true;
            dismiss();
        });
        btns.addView(enable);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = act.dp(8);
        btns.addView(mute, mlp);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = act.dp(8);
        col.addView(btns, rlp);
        box.addView(col, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = act.dp(12);
        lp.leftMargin = act.dp(12);
        lp.rightMargin = act.dp(12);
        box.setFocusable(false);
        box.setAlpha(0f);
        act.root.addView(box, lp);
        box.animate().alpha(1f).setDuration(180L).start();
        card = box;
        box.postDelayed(autoDismiss, SHOW_MS);
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(act);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView button(String s, boolean primary) {
        TextView tv = text(s, 13f, primary ? 0xFF0B1B33 : 0xE6FFFFFF, primary);
        tv.setPadding(act.dp(12), act.dp(7), act.dp(12), act.dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(14));
        bg.setColor(primary ? 0xFF8AB4F8 : 0x26FFFFFF);
        tv.setBackground(bg);
        tv.setFocusable(false);
        return tv;
    }

    void dismiss() {
        final View v = card;
        if (v == null) return;
        card = null;
        v.removeCallbacks(autoDismiss);
        v.animate().alpha(0f).setDuration(180L).withEndAction(() -> detach(v)).start();
    }

    void dismissNow() {
        View v = card;
        if (v == null) return;
        card = null;
        v.removeCallbacks(autoDismiss);
        detach(v);
    }

    private static void detach(View v) {
        ViewParent p = v.getParent();
        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(v);
    }
}
