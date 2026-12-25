package today.honkai.oronix.desktop.spi;

/**
 * Zero-GC pre-allocated 120Hz frame output buffer reused across {@link DesktopSession#onFrame(long, DesktopFrameOut)}
 * invocations.
 *
 * <p>The interleaved primitive strides ({@link #INT_STRIDE} = 8 ints / 32 B and
 * {@link #FLOAT_STRIDE} = 16 floats / 64 B) pass directly to native
 * {@code nativeDesktopSubmitScene(...)} without secondary packing.</p>
 */
public final class DesktopFrameOut {
    public static final int INT_STRIDE   = 8;
    public static final int FLOAT_STRIDE = 16;

    /* intData slot offsets */
    public static final int I_TYPE        = 0;
    public static final int I_TARGET_ID   = 1;
    public static final int I_SUB_TARGET  = 2;
    public static final int I_Z_ORDER     = 3;
    public static final int I_FLAGS       = 4;
    public static final int I_COLOR0_ARGB = 5;
    public static final int I_COLOR1_ARGB = 6;
    public static final int I_BORDER_ARGB = 7;

    /* floatData slot offsets */
    public static final int F_DST_X         = 0;
    public static final int F_DST_Y         = 1;
    public static final int F_DST_W         = 2;
    public static final int F_DST_H         = 3;
    public static final int F_CLIP_X        = 4;
    public static final int F_CLIP_Y        = 5;
    public static final int F_CLIP_W        = 6;
    public static final int F_CLIP_H        = 7;
    public static final int F_UV_L          = 8;
    public static final int F_UV_T          = 9;
    public static final int F_UV_R          = 10;
    public static final int F_UV_B          = 11;
    public static final int F_CORNER_RADIUS = 12;
    public static final int F_ALPHA         = 13;
    public static final int F_BORDER_WIDTH  = 14;
    public static final int F_SHADOW_SPREAD = 14;
    public static final int F_SHADOW_BLUR   = 15;

    public final int capacity;
    public final int[] intData;
    public final float[] floatData;

    public int layerCount;
    public int clearColorArgb;     /* Canvas clear color ARGB, default 0xFF000000 */
    public boolean needsNextFrame; /* true = keep 120Hz Choreographer ticking; false = idle power save */
    public boolean skipComposite;  /* true = visually unchanged frame, host may skip glSwap */
    public int focusedWinId;       /* Active focused window ID for host/HUD/IME reference */

    public DesktopFrameOut() {
        this(DesktopSpiVersion.MAX_FRAME_LAYERS);
    }

    public DesktopFrameOut(int capacity) {
        int cap = Math.max(1, Math.min(capacity, DesktopSpiVersion.MAX_FRAME_LAYERS));
        this.capacity = cap;
        this.intData = new int[cap * INT_STRIDE];
        this.floatData = new float[cap * FLOAT_STRIDE];
        reset();
    }

    /** Resets per-frame output state before {@link DesktopSession#onFrame(long, DesktopFrameOut)}, zero allocation. */
    public void reset() {
        layerCount = 0;
        clearColorArgb = 0xFF000000;
        needsNextFrame = false;
        skipComposite = false;
        focusedWinId = 0;
    }

    /** Emits a Wayland toplevel window layer. Returns layer index or -1 if full. */
    public int pushWindow(
            int winId, int zOrder, int flags,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float alpha, int borderColorArgb, float borderWidthPx) {
        return pushRaw(DesktopLayerSpec.TYPE_WAYLAND_WINDOW, winId, 0, zOrder, flags,
            0xFFFFFFFF, 0, borderColorArgb,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            0f, 0f, 1f, 1f, cornerRadiusPx, alpha, borderWidthPx, 0f);
    }

    /** Emits a detached Wayland popup layer (elevated above windows and dock). Returns layer index or -1 if full. */
    public int pushWindowPopups(
            int winId, int popupId, int zOrder, int flags,
            float anchorX, float anchorY, float scaleX, float scaleY, float alpha) {
        return pushRaw(DesktopLayerSpec.TYPE_WAYLAND_POPUP, winId, popupId, zOrder, flags,
            0xFFFFFFFF, 0, 0,
            anchorX, anchorY, scaleX, scaleY, 0f, 0f, 0f, 0f,
            0f, 0f, 1f, 1f, 0f, alpha, 0f, 0f);
    }

    /**
     * Emits a host-allocated premultiplied RGBA8888 overlay texture/atlas layer.
     * Automatically sets {@link DesktopLayerSpec#FLAG_PREMULTIPLIED}, and sets
     * {@link DesktopLayerSpec#FLAG_UV_CROP} when UV bounds differ from {@code [0, 0, 1, 1]}.
     * Returns layer index or -1 if full.
     */
    public int pushOverlayTexture(
            int texId, int zOrder, int flags,
            float dstX, float dstY, float dstW, float dstH,
            float uvL, float uvT, float uvR, float uvB,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float alpha, int tintArgb) {
        int effFlags = flags | DesktopLayerSpec.FLAG_PREMULTIPLIED;
        if (uvL != 0f || uvT != 0f || uvR != 1f || uvB != 1f) {
            effFlags |= DesktopLayerSpec.FLAG_UV_CROP;
        }
        return pushRaw(DesktopLayerSpec.TYPE_OVERLAY_TEXTURE, texId, 0, zOrder,
            effFlags, tintArgb, 0, 0,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            uvL, uvT, uvR, uvB, cornerRadiusPx, alpha, 0f, 0f);
    }

    /** Emits a solid-color (optionally rounded/bordered) rectangle with {@code color1Argb == colorArgb}. */
    public int pushSolidRect(
            int zOrder, int flags, int colorArgb, int borderColorArgb, float borderWidthPx,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float alpha) {
        return pushRaw(DesktopLayerSpec.TYPE_SOLID_RECT, 0, 0, zOrder, flags,
            colorArgb, colorArgb, borderColorArgb,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            0f, 0f, 1f, 1f, cornerRadiusPx, alpha, borderWidthPx, 0f);
    }

    /**
     * Emits a two-color linear-gradient (optionally rounded/bordered) rectangle.
     * Vertical gradient by default; set {@link DesktopLayerSpec#FLAG_GRAD_HORIZ} for horizontal.
     */
    public int pushSolidRect(
            int zOrder, int flags, int color0Argb, int color1Argb,
            int borderColorArgb, float borderWidthPx,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float alpha) {
        return pushRaw(DesktopLayerSpec.TYPE_SOLID_RECT, 0, 0, zOrder, flags,
            color0Argb, color1Argb, borderColorArgb,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            0f, 0f, 1f, 1f, cornerRadiusPx, alpha, borderWidthPx, 0f);
    }

    /** Emits an analytic soft drop shadow rectangle with {@code shadowSpreadPx = 0}. */
    public int pushShadowRect(
            int zOrder, int flags, int shadowColorArgb,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float shadowBlurPx, float alpha) {
        return pushShadowRect(zOrder, flags, shadowColorArgb,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            cornerRadiusPx, shadowBlurPx, 0f, alpha);
    }

    /**
     * Emits an analytic soft drop shadow rectangle with explicit {@code shadowSpreadPx}.
     * Set {@link DesktopLayerSpec#FLAG_SHADOW_HOLLOW} in {@code flags} for the 10-vertex hollow ring fast path.
     */
    public int pushShadowRect(
            int zOrder, int flags, int shadowColorArgb,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float shadowBlurPx, float shadowSpreadPx, float alpha) {
        return pushRaw(DesktopLayerSpec.TYPE_SHADOW_RECT, 0, 0, zOrder, flags,
            shadowColorArgb, 0, 0,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            0f, 0f, 1f, 1f, cornerRadiusPx, alpha, shadowSpreadPx, shadowBlurPx);
    }

    /**
     * Emits an analytic soft drop shadow rectangle with explicit {@code shadowSpreadPx} and
     * {@code hollow} toggle controlling {@link DesktopLayerSpec#FLAG_SHADOW_HOLLOW}.
     */
    public int pushShadowRect(
            int zOrder, int flags, int shadowColorArgb,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float cornerRadiusPx, float shadowBlurPx, float shadowSpreadPx,
            float alpha, boolean hollow) {
        int effFlags = hollow
            ? (flags | DesktopLayerSpec.FLAG_SHADOW_HOLLOW)
            : (flags & ~DesktopLayerSpec.FLAG_SHADOW_HOLLOW);
        return pushShadowRect(zOrder, effFlags, shadowColorArgb,
            dstX, dstY, dstW, dstH, clipX, clipY, clipW, clipH,
            cornerRadiusPx, shadowBlurPx, shadowSpreadPx, alpha);
    }

    /** Writes a single layer from a reusable {@link DesktopLayerSpec}. Returns layer index or -1 if null/full. */
    public int pushLayer(DesktopLayerSpec s) {
        if (s == null) return -1;
        return pushRaw(s.type, s.targetId, s.subTargetId, s.zOrder, s.flags,
            s.color0Argb, s.color1Argb, s.borderColorArgb,
            s.dstX, s.dstY, s.dstW, s.dstH, s.clipX, s.clipY, s.clipW, s.clipH,
            s.uvL, s.uvT, s.uvR, s.uvB, s.cornerRadiusPx, s.alpha,
            s.borderWidthOrSpreadPx, s.shadowBlurPx);
    }

    /** Reads layer {@code idx} into a reusable {@link DesktopLayerSpec}. Returns false if out of range or null. */
    public boolean readLayer(int idx, DesktopLayerSpec out) {
        if (out == null || idx < 0 || idx >= layerCount) return false;
        int ib = idx * INT_STRIDE;
        int fb = idx * FLOAT_STRIDE;
        out.type = intData[ib + I_TYPE];
        out.targetId = intData[ib + I_TARGET_ID];
        out.subTargetId = intData[ib + I_SUB_TARGET];
        out.zOrder = intData[ib + I_Z_ORDER];
        out.flags = intData[ib + I_FLAGS];
        out.color0Argb = intData[ib + I_COLOR0_ARGB];
        out.color1Argb = intData[ib + I_COLOR1_ARGB];
        out.borderColorArgb = intData[ib + I_BORDER_ARGB];
        out.dstX = floatData[fb + F_DST_X];
        out.dstY = floatData[fb + F_DST_Y];
        out.dstW = floatData[fb + F_DST_W];
        out.dstH = floatData[fb + F_DST_H];
        out.clipX = floatData[fb + F_CLIP_X];
        out.clipY = floatData[fb + F_CLIP_Y];
        out.clipW = floatData[fb + F_CLIP_W];
        out.clipH = floatData[fb + F_CLIP_H];
        out.uvL = floatData[fb + F_UV_L];
        out.uvT = floatData[fb + F_UV_T];
        out.uvR = floatData[fb + F_UV_R];
        out.uvB = floatData[fb + F_UV_B];
        out.cornerRadiusPx = floatData[fb + F_CORNER_RADIUS];
        out.alpha = floatData[fb + F_ALPHA];
        out.borderWidthOrSpreadPx = floatData[fb + F_BORDER_WIDTH];
        out.shadowBlurPx = floatData[fb + F_SHADOW_BLUR];
        return true;
    }

    private int pushRaw(
            int type, int targetId, int subTargetId, int zOrder, int flags,
            int color0Argb, int color1Argb, int borderColorArgb,
            float dstX, float dstY, float dstW, float dstH,
            float clipX, float clipY, float clipW, float clipH,
            float uvL, float uvT, float uvR, float uvB,
            float cornerRadiusPx, float alpha, float borderWidthOrSpreadPx, float shadowBlurPx) {
        if (layerCount >= capacity) return -1;
        int idx = layerCount++;
        int ib = idx * INT_STRIDE;
        int fb = idx * FLOAT_STRIDE;
        intData[ib + I_TYPE]        = type;
        intData[ib + I_TARGET_ID]   = targetId;
        intData[ib + I_SUB_TARGET]  = subTargetId;
        intData[ib + I_Z_ORDER]     = zOrder;
        intData[ib + I_FLAGS]       = flags;
        intData[ib + I_COLOR0_ARGB] = color0Argb;
        intData[ib + I_COLOR1_ARGB] = color1Argb;
        intData[ib + I_BORDER_ARGB] = borderColorArgb;
        floatData[fb + F_DST_X]         = dstX;
        floatData[fb + F_DST_Y]         = dstY;
        floatData[fb + F_DST_W]         = dstW;
        floatData[fb + F_DST_H]         = dstH;
        floatData[fb + F_CLIP_X]        = clipX;
        floatData[fb + F_CLIP_Y]        = clipY;
        floatData[fb + F_CLIP_W]        = clipW;
        floatData[fb + F_CLIP_H]        = clipH;
        floatData[fb + F_UV_L]          = uvL;
        floatData[fb + F_UV_T]          = uvT;
        floatData[fb + F_UV_R]          = uvR;
        floatData[fb + F_UV_B]          = uvB;
        floatData[fb + F_CORNER_RADIUS] = cornerRadiusPx;
        floatData[fb + F_ALPHA]         = alpha;
        floatData[fb + F_BORDER_WIDTH]  = borderWidthOrSpreadPx;
        floatData[fb + F_SHADOW_BLUR]   = shadowBlurPx;
        return idx;
    }
}
