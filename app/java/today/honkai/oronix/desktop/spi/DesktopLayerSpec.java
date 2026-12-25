package today.honkai.oronix.desktop.spi;

/**
 * Reusable single-layer descriptor aligned with {@link DesktopFrameOut}'s flat 8-int / 16-float
 * JNI layout. All geometry coordinates are in physical canvas pixels with origin at top-left (0, 0).
 */
public final class DesktopLayerSpec {
    /* Layer types */
    public static final int TYPE_SOLID_RECT      = 1; /* Solid / linear-gradient / bordered rounded rect */
    public static final int TYPE_WAYLAND_WINDOW  = 2; /* Linux xdg_toplevel + wl_subsurface DFS tree */
    public static final int TYPE_WAYLAND_POPUP   = 3; /* Linux xdg_popup (subTargetId=0 means all popups of winId) */
    public static final int TYPE_OVERLAY_TEXTURE = 4; /* Host-allocated GLES2 premultiplied RGBA8888 overlay texture */
    public static final int TYPE_SHADOW_RECT     = 5; /* Analytic soft drop shadow rect (0 blur FBO) */

    /* Layer flags */
    public static final int FLAG_OPAQUE          = 1 << 0; /* Force alpha=1, disable GL_BLEND */
    public static final int FLAG_CLIP_RECT       = 1 << 1; /* Enable clipX/Y/W/H scissor/fragment clip */
    public static final int FLAG_CLIP_ROUNDED    = 1 << 2; /* Enable cornerRadiusPx SDF rounded clip */
    public static final int FLAG_INCLUDE_POPUPS  = 1 << 3; /* TYPE_WAYLAND_WINDOW only: inline popups with window */
    public static final int FLAG_FILTER_NEAREST  = 1 << 4; /* GL_NEAREST sampling (default GL_LINEAR) */
    public static final int FLAG_PREMULTIPLIED   = 1 << 5; /* Premultiplied alpha (GL_ONE, GL_ONE_MINUS_SRC_ALPHA) */
    public static final int FLAG_UV_CROP         = 1 << 6; /* Apply uvL/T/R/B sub-rect crop */
    public static final int FLAG_GRAD_HORIZ      = 1 << 7; /* TYPE_SOLID_RECT only: 0=vertical, 1=horizontal gradient */
    public static final int FLAG_SHADOW_HOLLOW   = 1 << 8; /* TYPE_SHADOW_RECT only: 10-vertex hollow ring fast path */
    public static final int FLAG_CSD_CROP        = 1 << 9; /* TYPE_WAYLAND_WINDOW only: crop transparent CSD shadow margins */

    /* Frozen Z-order base layers (POPUP strictly above TASKBAR/Dock) */
    public static final int Z_WALLPAPER_BASE     = 0;
    public static final int Z_WINDOW_BASE        = 1000;
    public static final int Z_CHROME_BASE        = 2000;
    public static final int Z_FLOATING_BASE      = 3000;
    public static final int Z_TASKBAR_BASE       = 4000;
    public static final int Z_POPUP_BASE         = 5000;
    public static final int Z_OSD_BASE           = 6000;
    public static final int Z_CURSOR_BASE        = 7000;

    /* Integer fields (stride 8) */
    public int type;
    public int targetId;
    public int subTargetId;
    public int zOrder;
    public int flags;
    public int color0Argb;
    public int color1Argb;
    public int borderColorArgb;

    /* Floating-point fields (stride 16; physical canvas pixels) */
    public float dstX;
    public float dstY;
    public float dstW;
    public float dstH;
    public float clipX;
    public float clipY;
    public float clipW;
    public float clipH;
    public float uvL;
    public float uvT;
    public float uvR;
    public float uvB;
    public float cornerRadiusPx;
    public float alpha;
    public float borderWidthOrSpreadPx; /* Border width for SOLID/WINDOW; shadow spread for SHADOW_RECT */
    public float shadowBlurPx;          /* Gaussian equivalent sigma (px) for TYPE_SHADOW_RECT */

    public DesktopLayerSpec() {
        reset();
    }

    /** Resets fields to defaults: uv=(0,0,1,1), color0=0xFFFFFFFF, color1=0, border=0, alpha=1f, others 0. */
    public void reset() {
        type = 0;
        targetId = 0;
        subTargetId = 0;
        zOrder = 0;
        flags = 0;
        color0Argb = 0xFFFFFFFF;
        color1Argb = 0;
        borderColorArgb = 0;
        dstX = 0f;
        dstY = 0f;
        dstW = 0f;
        dstH = 0f;
        clipX = 0f;
        clipY = 0f;
        clipW = 0f;
        clipH = 0f;
        uvL = 0f;
        uvT = 0f;
        uvR = 1f;
        uvB = 1f;
        cornerRadiusPx = 0f;
        alpha = 1f;
        borderWidthOrSpreadPx = 0f;
        shadowBlurPx = 0f;
    }
}
