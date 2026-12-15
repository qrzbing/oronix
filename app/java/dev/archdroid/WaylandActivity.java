package dev.archdroid;

import android.app.Activity;
import android.app.ActivityManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.SparseIntArray;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * Hosts a single Linux xdg_toplevel surface as a native Android multi-window Activity.
 * Finger/stylus input emits native wl_touch; mouse/trackpad emits wl_pointer.
 */
public final class WaylandActivity extends Activity implements SurfaceHolder.Callback {
    static final String EXTRA_WIN_ID = "win_id";

    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;

    private static final SparseIntArray KEYMAP = new SparseIntArray();
    static {
        KEYMAP.put(KeyEvent.KEYCODE_ESCAPE, 1);
        KEYMAP.put(KeyEvent.KEYCODE_1, 2);  KEYMAP.put(KeyEvent.KEYCODE_2, 3);
        KEYMAP.put(KeyEvent.KEYCODE_3, 4);  KEYMAP.put(KeyEvent.KEYCODE_4, 5);
        KEYMAP.put(KeyEvent.KEYCODE_5, 6);  KEYMAP.put(KeyEvent.KEYCODE_6, 7);
        KEYMAP.put(KeyEvent.KEYCODE_7, 8);  KEYMAP.put(KeyEvent.KEYCODE_8, 9);
        KEYMAP.put(KeyEvent.KEYCODE_9, 10); KEYMAP.put(KeyEvent.KEYCODE_0, 11);
        KEYMAP.put(KeyEvent.KEYCODE_MINUS, 12); KEYMAP.put(KeyEvent.KEYCODE_EQUALS, 13);
        KEYMAP.put(KeyEvent.KEYCODE_DEL, 14);   KEYMAP.put(KeyEvent.KEYCODE_TAB, 15);
        KEYMAP.put(KeyEvent.KEYCODE_Q, 16); KEYMAP.put(KeyEvent.KEYCODE_W, 17);
        KEYMAP.put(KeyEvent.KEYCODE_E, 18); KEYMAP.put(KeyEvent.KEYCODE_R, 19);
        KEYMAP.put(KeyEvent.KEYCODE_T, 20); KEYMAP.put(KeyEvent.KEYCODE_Y, 21);
        KEYMAP.put(KeyEvent.KEYCODE_U, 22); KEYMAP.put(KeyEvent.KEYCODE_I, 23);
        KEYMAP.put(KeyEvent.KEYCODE_O, 24); KEYMAP.put(KeyEvent.KEYCODE_P, 25);
        KEYMAP.put(KeyEvent.KEYCODE_LEFT_BRACKET, 26); KEYMAP.put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27);
        KEYMAP.put(KeyEvent.KEYCODE_ENTER, 28); KEYMAP.put(KeyEvent.KEYCODE_CTRL_LEFT, 29);
        KEYMAP.put(KeyEvent.KEYCODE_A, 30); KEYMAP.put(KeyEvent.KEYCODE_S, 31);
        KEYMAP.put(KeyEvent.KEYCODE_D, 32); KEYMAP.put(KeyEvent.KEYCODE_F, 33);
        KEYMAP.put(KeyEvent.KEYCODE_G, 34); KEYMAP.put(KeyEvent.KEYCODE_H, 35);
        KEYMAP.put(KeyEvent.KEYCODE_J, 36); KEYMAP.put(KeyEvent.KEYCODE_K, 37);
        KEYMAP.put(KeyEvent.KEYCODE_L, 38); KEYMAP.put(KeyEvent.KEYCODE_SEMICOLON, 39);
        KEYMAP.put(KeyEvent.KEYCODE_APOSTROPHE, 40); KEYMAP.put(KeyEvent.KEYCODE_GRAVE, 41);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_LEFT, 42); KEYMAP.put(KeyEvent.KEYCODE_BACKSLASH, 43);
        KEYMAP.put(KeyEvent.KEYCODE_Z, 44); KEYMAP.put(KeyEvent.KEYCODE_X, 45);
        KEYMAP.put(KeyEvent.KEYCODE_C, 46); KEYMAP.put(KeyEvent.KEYCODE_V, 47);
        KEYMAP.put(KeyEvent.KEYCODE_B, 48); KEYMAP.put(KeyEvent.KEYCODE_N, 49);
        KEYMAP.put(KeyEvent.KEYCODE_M, 50); KEYMAP.put(KeyEvent.KEYCODE_COMMA, 51);
        KEYMAP.put(KeyEvent.KEYCODE_PERIOD, 52); KEYMAP.put(KeyEvent.KEYCODE_SLASH, 53);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54); KEYMAP.put(KeyEvent.KEYCODE_ALT_LEFT, 56);
        KEYMAP.put(KeyEvent.KEYCODE_SPACE, 57); KEYMAP.put(KeyEvent.KEYCODE_CAPS_LOCK, 58);
        KEYMAP.put(KeyEvent.KEYCODE_F1, 59); KEYMAP.put(KeyEvent.KEYCODE_F2, 60);
        KEYMAP.put(KeyEvent.KEYCODE_F3, 61); KEYMAP.put(KeyEvent.KEYCODE_F4, 62);
        KEYMAP.put(KeyEvent.KEYCODE_F5, 63); KEYMAP.put(KeyEvent.KEYCODE_F6, 64);
        KEYMAP.put(KeyEvent.KEYCODE_F7, 65); KEYMAP.put(KeyEvent.KEYCODE_F8, 66);
        KEYMAP.put(KeyEvent.KEYCODE_F9, 67); KEYMAP.put(KeyEvent.KEYCODE_F10, 68);
        KEYMAP.put(KeyEvent.KEYCODE_F11, 87); KEYMAP.put(KeyEvent.KEYCODE_F12, 88);
        KEYMAP.put(KeyEvent.KEYCODE_CTRL_RIGHT, 97); KEYMAP.put(KeyEvent.KEYCODE_ALT_RIGHT, 100);
        KEYMAP.put(KeyEvent.KEYCODE_MOVE_HOME, 102); KEYMAP.put(KeyEvent.KEYCODE_DPAD_UP, 103);
        KEYMAP.put(KeyEvent.KEYCODE_PAGE_UP, 104); KEYMAP.put(KeyEvent.KEYCODE_DPAD_LEFT, 105);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_RIGHT, 106); KEYMAP.put(KeyEvent.KEYCODE_MOVE_END, 107);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_DOWN, 108); KEYMAP.put(KeyEvent.KEYCODE_PAGE_DOWN, 109);
        KEYMAP.put(KeyEvent.KEYCODE_INSERT, 110); KEYMAP.put(KeyEvent.KEYCODE_FORWARD_DEL, 111);
        KEYMAP.put(KeyEvent.KEYCODE_META_LEFT, 125); KEYMAP.put(KeyEvent.KEYCODE_META_RIGHT, 126);
    }

    private int winId = -1;
    private boolean closedByServer = false;
    private boolean vsyncScheduled = false;
    private int lastButtonState = 0;

    private final Choreographer.FrameCallback frameCb = frameTimeNanos -> {
        vsyncScheduled = false;
        if (winId > 0) WaylandServer.onVsync(winId, (int) (frameTimeNanos / 1_000_000L));
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        winId = getIntent() != null ? getIntent().getIntExtra(EXTRA_WIN_ID, -1) : -1;
        String title = winId > 0 ? WaylandServer.registerActivity(winId, this) : null;
        if (title == null) {
            closedByServer = true;
            finishAndRemoveTask();
            return;
        }
        updateTitle(title);
        requestHighRefreshRate();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        SurfaceView sv = new SurfaceView(this);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, ev) -> handleTouchOrMouse(ev));
        sv.setOnGenericMotionListener((v, ev) -> handleGenericMotion(ev));
        root.addView(sv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        requestHighRefreshRate();
        WaylandServer.setForeground(this, true);
    }

    private void requestHighRefreshRate() {
        Window win = getWindow();
        if (win == null) return;
        float hz = WaylandServer.targetRefreshHz();
        int modeId = WaylandServer.preferredModeId();
        WindowManager.LayoutParams lp = win.getAttributes();
        boolean changed = false;
        if (modeId > 0 && lp.preferredDisplayModeId != modeId) {
            lp.preferredDisplayModeId = modeId;
            changed = true;
        }
        if (hz > 0f && Math.abs(lp.preferredRefreshRate - hz) > 0.5f) {
            lp.preferredRefreshRate = hz;
            changed = true;
        }
        if (changed) win.setAttributes(lp);
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (winId > 0) WaylandServer.setFocus(winId, hasFocus);
    }

    @Override
    protected void onDestroy() {
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        if (winId > 0) {
            WaylandServer.unregisterActivity(winId, this);
            if (!closedByServer && isFinishing()) WaylandServer.requestClose(winId);
        }
        super.onDestroy();
    }

    void closeFromServer() {
        closedByServer = true;
        finishAndRemoveTask();
    }

    @SuppressWarnings("deprecation")
    void updateTitle(String title) {
        setTitle(title);
        setTaskDescription(new ActivityManager.TaskDescription(title));
    }

    void scheduleVsync() {
        if (!vsyncScheduled && !isFinishing() && !isDestroyed()) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (winId > 0 && width > 0 && height > 0) {
            Surface s = holder.getSurface();
            float hz = WaylandServer.targetRefreshHz();
            if (s != null && hz > 0f) {
                if (Build.VERSION.SDK_INT >= 31) {
                    s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                                   Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
                } else if (Build.VERSION.SDK_INT >= 30) {
                    s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                }
            }
            float density = getResources().getDisplayMetrics().density;
            WaylandServer.attachSurface(winId, s, width, height, density);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (winId > 0) WaylandServer.detachSurface(winId);
    }

    private static boolean isPointerEvent(MotionEvent ev) {
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private void syncMouseButtons(int t, int state, float x, float y) {
        int diff = state ^ lastButtonState;
        if (diff == 0) return;
        if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
            WaylandServer.pointer(winId, (state & MotionEvent.BUTTON_PRIMARY) != 0 ? 1 : 2, t, x, y, BTN_LEFT);
        }
        if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
            WaylandServer.pointer(winId, (state & MotionEvent.BUTTON_SECONDARY) != 0 ? 1 : 2, t, x, y, BTN_RIGHT);
        }
        if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
            WaylandServer.pointer(winId, (state & MotionEvent.BUTTON_TERTIARY) != 0 ? 1 : 2, t, x, y, BTN_MIDDLE);
        }
        lastButtonState = state;
    }

    private boolean handleTouchOrMouse(MotionEvent ev) {
        if (winId <= 0) return false;
        int t = (int) ev.getEventTime();
        if (isPointerEvent(ev)) {
            float x = ev.getX(), y = ev.getY();
            WaylandServer.pointer(winId, 0, t, x, y, 0);
            int act = ev.getActionMasked();
            int bs = ev.getButtonState();
            if (bs == 0 && act == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) bs = 0;
            syncMouseButtons(t, bs, x, y);
            return true;
        }
        int act = ev.getActionMasked();
        int idx = ev.getActionIndex();
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                WaylandServer.touch(winId, 0, t, ev.getPointerId(idx), ev.getX(idx), ev.getY(idx));
                WaylandServer.touch(winId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < ev.getPointerCount(); i++) {
                    WaylandServer.touch(winId, 1, t, ev.getPointerId(i), ev.getX(i), ev.getY(i));
                }
                WaylandServer.touch(winId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                WaylandServer.touch(winId, 2, t, ev.getPointerId(idx), 0f, 0f);
                WaylandServer.touch(winId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_CANCEL:
                WaylandServer.touch(winId, 4, t, 0, 0f, 0f);
                return true;
            default:
                return false;
        }
    }

    private boolean handleGenericMotion(MotionEvent ev) {
        if (winId <= 0 || !isPointerEvent(ev)) return false;
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                WaylandServer.pointer(winId, 0, t, x, y, 0);
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                WaylandServer.pointer(winId, 4, t, 0f, 0f, 0);
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                syncMouseButtons(t, ev.getButtonState(), x, y);
                return true;
            case MotionEvent.ACTION_SCROLL:
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointer(winId, 3, t, vs, hs, 0);
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH) {
            return super.dispatchKeyEvent(ev);
        }
        int action = ev.getAction();
        if ((action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) || winId <= 0) {
            return super.dispatchKeyEvent(ev);
        }
        if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) return true; /* client repeats via repeat_info */

        int scan = ev.getScanCode();
        int evdev = (scan > 0 && scan < 256) ? scan : KEYMAP.get(kc, 0);
        if (evdev == 0) return super.dispatchKeyEvent(ev);

        int meta = ev.getMetaState();
        int dep = 0;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0) dep |= 1;
        if ((meta & KeyEvent.META_CTRL_ON) != 0)  dep |= 4;
        if ((meta & KeyEvent.META_ALT_ON) != 0)   dep |= 8;
        if ((meta & KeyEvent.META_META_ON) != 0)  dep |= 64;
        int lock = (meta & KeyEvent.META_CAPS_LOCK_ON) != 0 ? 2 : 0;
        int t = (int) (ev.getEventTime() > 0 ? ev.getEventTime() : SystemClock.uptimeMillis());
        WaylandServer.key(winId, t, evdev, action == KeyEvent.ACTION_DOWN ? 1 : 0, dep, lock);
        return true;
    }
}
