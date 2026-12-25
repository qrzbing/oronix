package today.honkai.oronix.desktop.spi;

import java.nio.ByteBuffer;

public final class DesktopSpiContractTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkFloat(float actual, float expected, String msg) {
        if (Float.compare(actual, expected) != 0) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testVersionAndQuotaConstants() {
        check(DesktopSpiVersion.SPI_VERSION == 1, "SPI_VERSION == 1");
        check(DesktopSpiVersion.MIN_SUPPORTED_PLUGIN_SPI_VERSION == 1, "MIN_SUPPORTED_PLUGIN_SPI_VERSION == 1");

        check("today.honkai.oronix.desktop".equals(DesktopSpiVersion.PLUGIN_PACKAGE), "PLUGIN_PACKAGE");
        check("today.honkai.oronix.desktop.".equals(DesktopSpiVersion.PLUGIN_CLASS_PREFIX), "PLUGIN_CLASS_PREFIX");
        check("today.honkai.oronix.desktop.SPI_VERSION".equals(DesktopSpiVersion.META_SPI_VERSION), "META_SPI_VERSION");
        check("today.honkai.oronix.desktop.MIN_HOST_SPI_VERSION".equals(DesktopSpiVersion.META_MIN_HOST_SPI_VERSION),
            "META_MIN_HOST_SPI_VERSION");
        check("today.honkai.oronix.desktop.MAX_HOST_SPI_VERSION".equals(DesktopSpiVersion.META_MAX_HOST_SPI_VERSION),
            "META_MAX_HOST_SPI_VERSION");
        check("today.honkai.oronix.desktop.FACTORY_CLASS".equals(DesktopSpiVersion.META_FACTORY_CLASS),
            "META_FACTORY_CLASS");
        check("today.honkai.oronix.desktop.CAPABILITIES".equals(DesktopSpiVersion.META_CAPABILITIES),
            "META_CAPABILITIES");

        long[] hostCaps = {
            DesktopSpiVersion.HOST_CAP_OVERLAY_TEXTURES,
            DesktopSpiVersion.HOST_CAP_SOLID_GRAD_RECT,
            DesktopSpiVersion.HOST_CAP_ROUNDED_CORNERS,
            DesktopSpiVersion.HOST_CAP_DROP_SHADOW_HOLLOW,
            DesktopSpiVersion.HOST_CAP_POPUP_LAYERING,
            DesktopSpiVersion.HOST_CAP_FRACTIONAL_SCALE,
            DesktopSpiVersion.HOST_CAP_EXTERNAL_DISPLAY,
            DesktopSpiVersion.HOST_CAP_STYLUS_TABLET,
            DesktopSpiVersion.HOST_CAP_POINTER_LOCK,
            DesktopSpiVersion.HOST_CAP_POINTER_GESTURES,
            DesktopSpiVersion.HOST_CAP_KEYBRIDGE,
            DesktopSpiVersion.HOST_CAP_IME_OVERLAY,
            DesktopSpiVersion.HOST_CAP_IME_CURSOR_RECT,
            DesktopSpiVersion.HOST_CAP_DND_ROUTING,
            DesktopSpiVersion.HOST_CAP_APP_CATALOG,
            DesktopSpiVersion.HOST_CAP_HW_CURSOR
        };
        long seenHost = 0L;
        for (int i = 0; i < hostCaps.length; i++) {
            check(hostCaps[i] == (1L << i), "HOST_CAP bit " + i);
            check((seenHost & hostCaps[i]) == 0L, "HOST_CAP distinct bit " + i);
            seenHost |= hostCaps[i];
        }

        long[] pluginCaps = {
            DesktopSpiVersion.PLUGIN_CAP_TABLET_WM,
            DesktopSpiVersion.PLUGIN_CAP_AR_NIRI_32_9,
            DesktopSpiVersion.PLUGIN_CAP_MULTI_WORKSPACE,
            DesktopSpiVersion.PLUGIN_CAP_SERVER_DECO,
            DesktopSpiVersion.PLUGIN_CAP_SOFT_CURSOR,
            DesktopSpiVersion.PLUGIN_CAP_INTEGRATED_DOCK
        };
        long seenPlugin = 0L;
        for (int i = 0; i < pluginCaps.length; i++) {
            check(pluginCaps[i] == (1L << i), "PLUGIN_CAP bit " + i);
            check((seenPlugin & pluginCaps[i]) == 0L, "PLUGIN_CAP distinct bit " + i);
            seenPlugin |= pluginCaps[i];
        }

        check(DesktopSpiVersion.DISPLAY_TYPE_PHONE == 1, "DISPLAY_TYPE_PHONE");
        check(DesktopSpiVersion.DISPLAY_TYPE_TABLET == 2, "DISPLAY_TYPE_TABLET");
        check(DesktopSpiVersion.DISPLAY_TYPE_EXTERNAL_DISPLAY == 3, "DISPLAY_TYPE_EXTERNAL_DISPLAY");
        check(DesktopSpiVersion.DISPLAY_TYPE_AR_GLASSES == 4, "DISPLAY_TYPE_AR_GLASSES");

        check(DesktopSpiVersion.MOD_SHIFT == 0x01, "MOD_SHIFT");
        check(DesktopSpiVersion.MOD_CTRL == 0x04, "MOD_CTRL");
        check(DesktopSpiVersion.MOD_ALT == 0x08, "MOD_ALT");
        check(DesktopSpiVersion.MOD_SUPER == 0x40, "MOD_SUPER");
        check(DesktopSpiVersion.MOD_MASK == 0x4D, "MOD_MASK == 0x4D");

        check(DesktopSpiVersion.MAX_FRAME_LAYERS == 128, "MAX_FRAME_LAYERS == 128");
        check(DesktopSpiVersion.MAX_DESKTOP_WINDOWS == 16, "MAX_DESKTOP_WINDOWS == 16");
        check(DesktopSpiVersion.MAX_TOUCH_POINTERS == 16, "MAX_TOUCH_POINTERS == 16");
        check(DesktopSpiVersion.MAX_OVERLAY_TEXTURES == 64, "MAX_OVERLAY_TEXTURES == 64");
        check(DesktopSpiVersion.MAX_OVERLAY_TEX_DIM_PX == 4096, "MAX_OVERLAY_TEX_DIM_PX == 4096");
        check(DesktopSpiVersion.MAX_OVERLAY_SINGLE_BYTES == 16L * 1024L * 1024L, "MAX_OVERLAY_SINGLE_BYTES == 16 MiB");
        check(DesktopSpiVersion.MAX_OVERLAY_VRAM_BYTES == 32L * 1024L * 1024L, "MAX_OVERLAY_VRAM_BYTES == 32 MiB");
        check(DesktopSpiVersion.MAX_PREF_KEYS == 256, "MAX_PREF_KEYS == 256");
        check(DesktopSpiVersion.MAX_PREF_VALUE_BYTES == 16 * 1024, "MAX_PREF_VALUE_BYTES == 16 KiB");
    }

    private static void testLayerSpecConstantsAndZOrder() {
        check(DesktopLayerSpec.TYPE_SOLID_RECT == 1, "TYPE_SOLID_RECT");
        check(DesktopLayerSpec.TYPE_WAYLAND_WINDOW == 2, "TYPE_WAYLAND_WINDOW");
        check(DesktopLayerSpec.TYPE_WAYLAND_POPUP == 3, "TYPE_WAYLAND_POPUP");
        check(DesktopLayerSpec.TYPE_OVERLAY_TEXTURE == 4, "TYPE_OVERLAY_TEXTURE");
        check(DesktopLayerSpec.TYPE_SHADOW_RECT == 5, "TYPE_SHADOW_RECT");

        int[] flags = {
            DesktopLayerSpec.FLAG_OPAQUE,
            DesktopLayerSpec.FLAG_CLIP_RECT,
            DesktopLayerSpec.FLAG_CLIP_ROUNDED,
            DesktopLayerSpec.FLAG_INCLUDE_POPUPS,
            DesktopLayerSpec.FLAG_FILTER_NEAREST,
            DesktopLayerSpec.FLAG_PREMULTIPLIED,
            DesktopLayerSpec.FLAG_UV_CROP,
            DesktopLayerSpec.FLAG_GRAD_HORIZ,
            DesktopLayerSpec.FLAG_SHADOW_HOLLOW,
            DesktopLayerSpec.FLAG_CSD_CROP
        };
        int seenFlags = 0;
        for (int i = 0; i < flags.length; i++) {
            check(flags[i] == (1 << i), "FLAG bit " + i);
            check((seenFlags & flags[i]) == 0, "FLAG distinct bit " + i);
            seenFlags |= flags[i];
        }

        check(DesktopLayerSpec.Z_WALLPAPER_BASE == 0, "Z_WALLPAPER_BASE == 0");
        check(DesktopLayerSpec.Z_WINDOW_BASE == 1000, "Z_WINDOW_BASE == 1000");
        check(DesktopLayerSpec.Z_CHROME_BASE == 2000, "Z_CHROME_BASE == 2000");
        check(DesktopLayerSpec.Z_FLOATING_BASE == 3000, "Z_FLOATING_BASE == 3000");
        check(DesktopLayerSpec.Z_TASKBAR_BASE == 4000, "Z_TASKBAR_BASE == 4000");
        check(DesktopLayerSpec.Z_POPUP_BASE == 5000, "Z_POPUP_BASE == 5000");
        check(DesktopLayerSpec.Z_OSD_BASE == 6000, "Z_OSD_BASE == 6000");
        check(DesktopLayerSpec.Z_CURSOR_BASE == 7000, "Z_CURSOR_BASE == 7000");
        check(DesktopLayerSpec.Z_WALLPAPER_BASE < DesktopLayerSpec.Z_WINDOW_BASE, "WALLPAPER < WINDOW");
        check(DesktopLayerSpec.Z_WINDOW_BASE < DesktopLayerSpec.Z_CHROME_BASE, "WINDOW < CHROME");
        check(DesktopLayerSpec.Z_CHROME_BASE < DesktopLayerSpec.Z_FLOATING_BASE, "CHROME < FLOATING");
        check(DesktopLayerSpec.Z_FLOATING_BASE < DesktopLayerSpec.Z_TASKBAR_BASE, "FLOATING < TASKBAR");
        check(DesktopLayerSpec.Z_TASKBAR_BASE < DesktopLayerSpec.Z_POPUP_BASE, "TASKBAR < POPUP (D2 Z-order fix)");
        check(DesktopLayerSpec.Z_POPUP_BASE < DesktopLayerSpec.Z_OSD_BASE, "POPUP < OSD");
        check(DesktopLayerSpec.Z_OSD_BASE < DesktopLayerSpec.Z_CURSOR_BASE, "OSD < CURSOR");

        DesktopLayerSpec spec = new DesktopLayerSpec();
        check(spec.type == 0 && spec.color0Argb == 0xFFFFFFFF && spec.color1Argb == 0 && spec.borderColorArgb == 0,
            "DesktopLayerSpec default ints");
        checkFloat(spec.uvL, 0f, "default uvL");
        checkFloat(spec.uvT, 0f, "default uvT");
        checkFloat(spec.uvR, 1f, "default uvR");
        checkFloat(spec.uvB, 1f, "default uvB");
        checkFloat(spec.alpha, 1f, "default alpha");
        checkFloat(spec.borderWidthOrSpreadPx, 0f, "default borderWidthOrSpreadPx");
        checkFloat(spec.shadowBlurPx, 0f, "default shadowBlurPx");

        spec.type = 5;
        spec.targetId = 9;
        spec.subTargetId = 2;
        spec.zOrder = 123;
        spec.flags = 7;
        spec.color0Argb = 0x11223344;
        spec.color1Argb = 0x55667788;
        spec.borderColorArgb = 0x99AABBCC;
        spec.dstX = 1f;
        spec.uvR = 0.5f;
        spec.alpha = 0.25f;
        spec.borderWidthOrSpreadPx = 4f;
        spec.shadowBlurPx = 12f;
        spec.reset();
        check(spec.type == 0 && spec.targetId == 0 && spec.subTargetId == 0 && spec.zOrder == 0 && spec.flags == 0,
            "reset zeroes metadata");
        check(spec.color0Argb == 0xFFFFFFFF && spec.color1Argb == 0 && spec.borderColorArgb == 0,
            "reset restores colors");
        checkFloat(spec.dstX, 0f, "reset dstX");
        checkFloat(spec.uvR, 1f, "reset uvR");
        checkFloat(spec.alpha, 1f, "reset alpha");
        checkFloat(spec.borderWidthOrSpreadPx, 0f, "reset borderWidthOrSpreadPx");
        checkFloat(spec.shadowBlurPx, 0f, "reset shadowBlurPx");
    }

    private static void testFrameOutStridesAndPushReadReset() {
        check(DesktopFrameOut.INT_STRIDE == 8, "INT_STRIDE == 8");
        check(DesktopFrameOut.FLOAT_STRIDE == 16, "FLOAT_STRIDE == 16");
        check(DesktopFrameOut.I_TYPE == 0 && DesktopFrameOut.I_TARGET_ID == 1 && DesktopFrameOut.I_SUB_TARGET == 2
            && DesktopFrameOut.I_Z_ORDER == 3 && DesktopFrameOut.I_FLAGS == 4
            && DesktopFrameOut.I_COLOR0_ARGB == 5 && DesktopFrameOut.I_COLOR1_ARGB == 6
            && DesktopFrameOut.I_BORDER_ARGB == 7, "intData slot offsets");
        check(DesktopFrameOut.F_DST_X == 0 && DesktopFrameOut.F_DST_H == 3
            && DesktopFrameOut.F_CLIP_X == 4 && DesktopFrameOut.F_CLIP_H == 7
            && DesktopFrameOut.F_UV_L == 8 && DesktopFrameOut.F_UV_B == 11
            && DesktopFrameOut.F_CORNER_RADIUS == 12 && DesktopFrameOut.F_ALPHA == 13
            && DesktopFrameOut.F_BORDER_WIDTH == 14 && DesktopFrameOut.F_SHADOW_SPREAD == 14
            && DesktopFrameOut.F_SHADOW_BLUR == 15, "floatData slot offsets");

        DesktopFrameOut defOut = new DesktopFrameOut();
        check(defOut.capacity == DesktopSpiVersion.MAX_FRAME_LAYERS, "default capacity == 128");
        check(defOut.intData.length == 128 * 8, "default intData length");
        check(defOut.floatData.length == 128 * 16, "default floatData length");
        check(defOut.clearColorArgb == 0xFF000000, "default clearColorArgb");

        DesktopFrameOut clampedLow = new DesktopFrameOut(0);
        check(clampedLow.capacity == 1, "capacity <= 0 clamped to 1");
        DesktopFrameOut clampedHigh = new DesktopFrameOut(999);
        check(clampedHigh.capacity == DesktopSpiVersion.MAX_FRAME_LAYERS, "capacity > MAX clamped to MAX");

        DesktopFrameOut out = new DesktopFrameOut(10);
        DesktopLayerSpec tmp = new DesktopLayerSpec();

        /* 0: pushSolidRect pure color */
        int i0 = out.pushSolidRect(
            DesktopLayerSpec.Z_WALLPAPER_BASE, DesktopLayerSpec.FLAG_OPAQUE,
            0xFF102030, 0xFF405060, 2f,
            0f, 0f, 2560f, 1600f, 0f, 0f, 0f, 0f, 0f, 1f);
        check(i0 == 0, "pushSolidRect pure idx 0");
        check(out.readLayer(0, tmp), "readLayer 0");
        check(tmp.type == DesktopLayerSpec.TYPE_SOLID_RECT, "solid pure type");
        check(tmp.color0Argb == 0xFF102030 && tmp.color1Argb == 0xFF102030, "solid pure sets color1 == color0");
        check(tmp.borderColorArgb == 0xFF405060, "solid pure borderColor");
        checkFloat(tmp.borderWidthOrSpreadPx, 2f, "solid pure borderWidth");
        checkFloat(tmp.dstW, 2560f, "solid pure dstW");

        /* 1: pushSolidRect 2-color gradient */
        int i1 = out.pushSolidRect(
            DesktopLayerSpec.Z_WALLPAPER_BASE + 1, DesktopLayerSpec.FLAG_GRAD_HORIZ | DesktopLayerSpec.FLAG_CLIP_ROUNDED,
            0xFF112233, 0xFF445566, 0xFF778899, 1.5f,
            10f, 20f, 300f, 400f, 5f, 6f, 290f, 390f, 16f, 0.9f);
        check(i1 == 1, "pushSolidRect grad idx 1");
        check(out.readLayer(1, tmp), "readLayer 1");
        check(tmp.type == DesktopLayerSpec.TYPE_SOLID_RECT, "solid grad type");
        check(tmp.color0Argb == 0xFF112233 && tmp.color1Argb == 0xFF445566, "solid grad color0/color1");
        check((tmp.flags & DesktopLayerSpec.FLAG_GRAD_HORIZ) != 0, "solid grad horiz flag");
        checkFloat(tmp.cornerRadiusPx, 16f, "solid grad cornerRadius");
        checkFloat(tmp.alpha, 0.9f, "solid grad alpha");

        /* 2: pushShadowRect 14-arg compat */
        int i2 = out.pushShadowRect(
            DesktopLayerSpec.Z_WINDOW_BASE - 1, DesktopLayerSpec.FLAG_SHADOW_HOLLOW,
            0x80000000,
            100f, 120f, 800f, 600f, 0f, 0f, 0f, 0f,
            18f, 24f, 0.8f);
        check(i2 == 2, "pushShadowRect 14-arg idx 2");
        check(out.readLayer(2, tmp), "readLayer 2");
        check(tmp.type == DesktopLayerSpec.TYPE_SHADOW_RECT, "shadow14 type");
        check((tmp.flags & DesktopLayerSpec.FLAG_SHADOW_HOLLOW) != 0, "shadow14 hollow flag");
        checkFloat(tmp.borderWidthOrSpreadPx, 0f, "shadow14 spread 0");
        checkFloat(tmp.shadowBlurPx, 24f, "shadow14 blur 24");

        /* 3: pushShadowRect 15-arg with spread */
        int i3 = out.pushShadowRect(
            DesktopLayerSpec.Z_WINDOW_BASE - 1, 0,
            0x66000000,
            100f, 120f, 800f, 600f, 10f, 20f, 780f, 580f,
            18f, 28f, 6.5f, 0.75f);
        check(i3 == 3, "pushShadowRect 15-arg idx 3");
        check(out.readLayer(3, tmp), "readLayer 3");
        checkFloat(tmp.borderWidthOrSpreadPx, 6.5f, "shadow15 spread 6.5");
        checkFloat(tmp.shadowBlurPx, 28f, "shadow15 blur 28");
        check((tmp.flags & DesktopLayerSpec.FLAG_SHADOW_HOLLOW) == 0, "shadow15 hollow clear");

        /* 4: pushShadowRect 16-arg explicit hollow true/false */
        int i4 = out.pushShadowRect(
            DesktopLayerSpec.Z_WINDOW_BASE - 1, 0,
            0x77000000,
            50f, 60f, 400f, 300f, 0f, 0f, 0f, 0f,
            12f, 20f, -2f, 0.6f, true);
        check(i4 == 4, "pushShadowRect 16-arg hollow=true idx 4");
        check(out.readLayer(4, tmp), "readLayer 4");
        check((tmp.flags & DesktopLayerSpec.FLAG_SHADOW_HOLLOW) != 0, "shadow16 hollow=true sets flag");
        checkFloat(tmp.borderWidthOrSpreadPx, -2f, "shadow16 negative spread");

        int i5 = out.pushShadowRect(
            DesktopLayerSpec.Z_WINDOW_BASE - 1, DesktopLayerSpec.FLAG_SHADOW_HOLLOW,
            0x77000000,
            50f, 60f, 400f, 300f, 0f, 0f, 0f, 0f,
            12f, 20f, 3f, 0.6f, false);
        check(i5 == 5, "pushShadowRect 16-arg hollow=false idx 5");
        check(out.readLayer(5, tmp), "readLayer 5");
        check((tmp.flags & DesktopLayerSpec.FLAG_SHADOW_HOLLOW) == 0, "shadow16 hollow=false clears flag");

        /* 6: pushWindow */
        int i6 = out.pushWindow(
            42, DesktopLayerSpec.Z_WINDOW_BASE,
            DesktopLayerSpec.FLAG_CLIP_ROUNDED | DesktopLayerSpec.FLAG_CSD_CROP,
            100f, 120f, 800f, 600f, 0f, 0f, 2560f, 1600f,
            14f, 0.95f, 0xFF3399FF, 2.5f);
        check(i6 == 6, "pushWindow idx 6");
        check(out.readLayer(6, tmp), "readLayer 6");
        check(tmp.type == DesktopLayerSpec.TYPE_WAYLAND_WINDOW && tmp.targetId == 42 && tmp.subTargetId == 0,
            "window identity");
        check((tmp.flags & DesktopLayerSpec.FLAG_CSD_CROP) != 0, "window CSD_CROP flag");
        check(tmp.color0Argb == 0xFFFFFFFF && tmp.color1Argb == 0 && tmp.borderColorArgb == 0xFF3399FF,
            "window colors");
        checkFloat(tmp.borderWidthOrSpreadPx, 2.5f, "window borderWidth");

        /* 7: pushOverlayTexture with sub-UV auto FLAG_UV_CROP */
        int i7 = out.pushOverlayTexture(
            7, DesktopLayerSpec.Z_TASKBAR_BASE, DesktopLayerSpec.FLAG_FILTER_NEAREST,
            200f, 1500f, 600f, 80f,
            0.25f, 0.0f, 0.75f, 0.5f,
            0f, 0f, 2560f, 1600f,
            20f, 0.88f, 0xFFEEDDCC);
        check(i7 == 7, "pushOverlayTexture idx 7");
        check(out.readLayer(7, tmp), "readLayer 7");
        check(tmp.type == DesktopLayerSpec.TYPE_OVERLAY_TEXTURE && tmp.targetId == 7, "overlay identity");
        check((tmp.flags & DesktopLayerSpec.FLAG_PREMULTIPLIED) != 0, "overlay sets FLAG_PREMULTIPLIED");
        check((tmp.flags & DesktopLayerSpec.FLAG_UV_CROP) != 0, "overlay sub-UV sets FLAG_UV_CROP");
        check((tmp.flags & DesktopLayerSpec.FLAG_FILTER_NEAREST) != 0, "overlay preserves caller flags");
        check(tmp.color0Argb == 0xFFEEDDCC, "overlay tintArgb");
        checkFloat(tmp.uvL, 0.25f, "overlay uvL");
        checkFloat(tmp.uvR, 0.75f, "overlay uvR");
        checkFloat(tmp.uvB, 0.5f, "overlay uvB");

        /* 8: pushWindowPopups */
        int i8 = out.pushWindowPopups(
            42, 99, DesktopLayerSpec.Z_POPUP_BASE, DesktopLayerSpec.FLAG_PREMULTIPLIED,
            100f, 120f, 1.0f, 1.0f, 1.0f);
        check(i8 == 8, "pushWindowPopups idx 8");
        check(out.readLayer(8, tmp), "readLayer 8");
        check(tmp.type == DesktopLayerSpec.TYPE_WAYLAND_POPUP && tmp.targetId == 42 && tmp.subTargetId == 99,
            "popup identity");
        check(tmp.zOrder == DesktopLayerSpec.Z_POPUP_BASE, "popup zOrder > taskbar");

        /* 9: pushLayer from reusable DesktopLayerSpec */
        DesktopLayerSpec custom = new DesktopLayerSpec();
        custom.type = DesktopLayerSpec.TYPE_OVERLAY_TEXTURE;
        custom.targetId = 12;
        custom.subTargetId = 3;
        custom.zOrder = DesktopLayerSpec.Z_OSD_BASE;
        custom.flags = DesktopLayerSpec.FLAG_CLIP_RECT | DesktopLayerSpec.FLAG_PREMULTIPLIED;
        custom.color0Argb = 0xAABBCCDD;
        custom.color1Argb = 0x11223344;
        custom.borderColorArgb = 0x55667788;
        custom.dstX = 11f;
        custom.dstY = 22f;
        custom.dstW = 33f;
        custom.dstH = 44f;
        custom.clipX = 1f;
        custom.clipY = 2f;
        custom.clipW = 30f;
        custom.clipH = 40f;
        custom.uvL = 0.1f;
        custom.uvT = 0.2f;
        custom.uvR = 0.8f;
        custom.uvB = 0.9f;
        custom.cornerRadiusPx = 5f;
        custom.alpha = 0.7f;
        custom.borderWidthOrSpreadPx = 1.25f;
        custom.shadowBlurPx = 3.5f;
        int i9 = out.pushLayer(custom);
        check(i9 == 9, "pushLayer idx 9");
        check(out.layerCount == 10, "layerCount == 10 (at capacity)");
        check(out.readLayer(9, tmp), "readLayer 9");
        check(tmp.type == custom.type && tmp.targetId == 12 && tmp.subTargetId == 3
            && tmp.zOrder == DesktopLayerSpec.Z_OSD_BASE && tmp.flags == custom.flags
            && tmp.color0Argb == 0xAABBCCDD && tmp.color1Argb == 0x11223344
            && tmp.borderColorArgb == 0x55667788, "pushLayer int roundtrip");
        checkFloat(tmp.dstX, 11f, "pushLayer dstX");
        checkFloat(tmp.clipH, 40f, "pushLayer clipH");
        checkFloat(tmp.uvT, 0.2f, "pushLayer uvT");
        checkFloat(tmp.borderWidthOrSpreadPx, 1.25f, "pushLayer borderWidthOrSpreadPx");
        checkFloat(tmp.shadowBlurPx, 3.5f, "pushLayer shadowBlurPx");

        /* Overflow & null/bounds safety */
        check(out.pushLayer(null) == -1, "pushLayer(null) returns -1");
        check(out.pushLayer(custom) == -1, "pushLayer overflow returns -1");
        check(out.pushWindow(1, 0, 0, 0f, 0f, 10f, 10f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f) == -1,
            "pushWindow overflow returns -1");
        check(out.pushSolidRect(0, 0, 0, 0, 0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f) == -1,
            "pushSolidRect overflow returns -1");
        check(out.pushShadowRect(0, 0, 0, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f) == -1,
            "pushShadowRect overflow returns -1");
        check(out.layerCount == 10, "layerCount unchanged on overflow");
        check(!out.readLayer(-1, tmp), "readLayer(-1) returns false");
        check(!out.readLayer(10, tmp), "readLayer(layerCount) returns false");
        check(!out.readLayer(0, null), "readLayer(0, null) returns false");

        /* Reset */
        out.clearColorArgb = 0xFF123456;
        out.needsNextFrame = true;
        out.skipComposite = true;
        out.focusedWinId = 42;
        out.reset();
        check(out.layerCount == 0, "reset layerCount == 0");
        check(out.clearColorArgb == 0xFF000000, "reset clearColorArgb");
        check(!out.needsNextFrame, "reset needsNextFrame");
        check(!out.skipComposite, "reset skipComposite");
        check(out.focusedWinId == 0, "reset focusedWinId");
        check(!out.readLayer(0, tmp), "readLayer(0) false after reset");

        /* Full-UV overlay texture does not auto-add FLAG_UV_CROP */
        int fullUvIdx = out.pushOverlayTexture(
            1, 0, 0, 0f, 0f, 100f, 50f,
            0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0xFFFFFFFF);
        check(fullUvIdx == 0, "pushOverlayTexture full-UV after reset");
        check(out.readLayer(0, tmp), "readLayer full-UV");
        check((tmp.flags & DesktopLayerSpec.FLAG_PREMULTIPLIED) != 0, "full-UV has FLAG_PREMULTIPLIED");
        check((tmp.flags & DesktopLayerSpec.FLAG_UV_CROP) == 0, "full-UV does not auto-set FLAG_UV_CROP");
    }

    private static void testValueObjectsNullAndBoundsSafety() {
        DesktopPluginDescriptor desc = new DesktopPluginDescriptor(
            null, null, null, 7L, 1, 1, 0, DesktopSpiVersion.PLUGIN_CAP_TABLET_WM);
        check("".equals(desc.pluginId) && "".equals(desc.displayName) && "".equals(desc.pluginVersionName),
            "DesktopPluginDescriptor null strings -> empty");
        check(desc.pluginVersionCode == 7L && desc.spiVersion == 1 && desc.minHostSpiVersion == 1
            && desc.maxHostSpiVersion == 0 && desc.pluginCapabilities == DesktopSpiVersion.PLUGIN_CAP_TABLET_WM,
            "DesktopPluginDescriptor scalar fields");

        DesktopHostInfo hostBad = new DesktopHostInfo(
            1, 24L, null, DesktopSpiVersion.HOST_CAP_HW_CURSOR,
            DesktopSpiVersion.DISPLAY_TYPE_TABLET, 0,
            -100, -50, Float.NaN, 0f, Float.POSITIVE_INFINITY, -60f,
            -1, -2, -3, -4, true, null);
        check("".equals(hostBad.hostVersionName), "DesktopHostInfo null versionName");
        check(hostBad.widthPx == 0 && hostBad.heightPx == 0, "DesktopHostInfo clamps negative size");
        checkFloat(hostBad.density, 1f, "DesktopHostInfo NaN density -> 1f");
        checkFloat(hostBad.xdpi, 160f, "DesktopHostInfo 0 xdpi -> density*160");
        checkFloat(hostBad.ydpi, 160f, "DesktopHostInfo Inf ydpi -> density*160");
        checkFloat(hostBad.refreshHz, 60f, "DesktopHostInfo negative refreshHz -> 60f");
        check(hostBad.safeInsetLeftPx == 0 && hostBad.safeInsetTopPx == 0
            && hostBad.safeInsetRightPx == 0 && hostBad.safeInsetBottomPx == 0,
            "DesktopHostInfo clamps negative insets");
        check("en".equals(hostBad.localeTag), "DesktopHostInfo null localeTag -> en");

        DesktopWindowMeta wm12 = new DesktopWindowMeta(
            5, 0, DesktopWindowMeta.MODAL_UNKNOWN, 1234, false,
            -10, -20, null, null, null, null, false);
        check(wm12.winId == 5 && wm12.clientW == 0 && wm12.clientH == 0, "DesktopWindowMeta 12-arg clamps size");
        check("".equals(wm12.title) && "".equals(wm12.appId) && "".equals(wm12.appKey) && "".equals(wm12.instanceId),
            "DesktopWindowMeta 12-arg null strings -> empty");
        check(wm12.iconGen == 0 && wm12.decoMode == DesktopSession.DECO_MODE_UNSET
            && wm12.minWLog == 0 && wm12.minHLog == 0 && wm12.maxWLog == 0 && wm12.maxHLog == 0,
            "DesktopWindowMeta 12-arg defaults new fields");

        DesktopWindowMeta wm18 = new DesktopWindowMeta(
            6, 5, DesktopWindowMeta.MODAL_TRUE, 4321, true,
            1280, 720, "Firefox", "firefox", "inst:firefox", "inst1", true,
            3, DesktopSession.DECO_MODE_SERVER, 320, 240, 3840, 2160);
        check(wm18.iconGen == 3 && wm18.decoMode == DesktopSession.DECO_MODE_SERVER
            && wm18.minWLog == 320 && wm18.minHLog == 240
            && wm18.maxWLog == 3840 && wm18.maxHLog == 2160,
            "DesktopWindowMeta 18-arg stores D2 fields");

        DesktopWindowMeta wmNeg = new DesktopWindowMeta(
            7, 0, DesktopWindowMeta.MODAL_FALSE, 1, false,
            100, 100, "T", "A", "K", "I", false,
            -5, DesktopSession.DECO_MODE_CLIENT, -1, -2, -3, -4);
        check(wmNeg.iconGen == 0 && wmNeg.minWLog == 0 && wmNeg.minHLog == 0
            && wmNeg.maxWLog == 0 && wmNeg.maxHLog == 0,
            "DesktopWindowMeta 18-arg clamps negative iconGen/limits");

        DesktopAppEntry app = new DesktopAppEntry(null, null, null, null, null, null, true);
        check("".equals(app.instanceId) && "".equals(app.instanceName) && "".equals(app.appKey)
            && "".equals(app.name) && "".equals(app.execBase) && "".equals(app.wmClass) && app.terminal,
            "DesktopAppEntry null strings -> empty");
    }

    private static void testSessionAndHostContractDefaults() {
        check(DesktopSession.DECO_MODE_UNSET == 0 && DesktopSession.DECO_MODE_CLIENT == 1
            && DesktopSession.DECO_MODE_SERVER == 2, "DECO_MODE constants");
        check(DesktopSession.TOPLEVEL_REQ_MOVE == 1 && DesktopSession.TOPLEVEL_REQ_RESIZE == 2
            && DesktopSession.TOPLEVEL_REQ_SHOW_MENU == 3 && DesktopSession.TOPLEVEL_REQ_SET_MAXIMIZED == 4
            && DesktopSession.TOPLEVEL_REQ_UNSET_MAXIMIZED == 5 && DesktopSession.TOPLEVEL_REQ_SET_FULLSCREEN == 6
            && DesktopSession.TOPLEVEL_REQ_UNSET_FULLSCREEN == 7 && DesktopSession.TOPLEVEL_REQ_SET_MINIMIZED == 8,
            "TOPLEVEL_REQ constants");
        check(DesktopHost.WIN_STATE_ACTIVATED == (1 << 0) && DesktopHost.WIN_STATE_CULLED == (1 << 8)
            && DesktopHost.WIN_STATE_CSD_CROP == (1 << 9), "WIN_STATE constants");
        check(DesktopHost.CURSOR_CLIENT == 0 && DesktopHost.CURSOR_ARROW == 1
            && DesktopHost.CURSOR_RESIZE_EW == 2 && DesktopHost.CURSOR_RESIZE_NS == 3
            && DesktopHost.CURSOR_RESIZE_NWSE == 4 && DesktopHost.CURSOR_RESIZE_NESW == 5
            && DesktopHost.CURSOR_GRAB == 6, "CURSOR constants");

        DesktopSession session = new DesktopSession() {
            @Override public void onDisplayChanged(DesktopHostInfo info) {}
            @Override public void onInsetsChanged(int l, int t, int r, int b, int imeB, boolean imeV) {}
            @Override public void onWindowOpened(DesktopWindowMeta meta) {}
            @Override public void onWindowMetaChanged(DesktopWindowMeta meta) {}
            @Override public void onWindowClientSizeChanged(int winId, int clientW, int clientH) {}
            @Override public void onWindowClosed(int winId) {}
            @Override public void onFrame(long nowNs, DesktopFrameOut out) {}
            @Override public boolean onTouchEvent(int action, int actionIndex, int pointerCount,
                                                  int[] pointerIds, float[] xs, float[] ys, long eventTimeMs) {
                return false;
            }
            @Override public boolean onPointerEvent(int kind, long eventTimeMs, float x, float y,
                                                    float dx, float dy, int buttonOrFlags, int buttonState,
                                                    int metaState) {
                return false;
            }
            @Override public boolean onKeyEvent(int action, int evdevKey, int effMods, int lockedMods,
                                                int repeatCount, long eventTimeMs, boolean fromKeyBridge,
                                                boolean syntheticRelease) {
                return false;
            }
            @Override public void onDestroy() {}
        };
        session.onThemeChanged(true, "zh-CN");
        session.onTrimMemory(15);
        session.onWindowActivateRequested(1);
        session.onWindowDecorationChanged(1, true, DesktopSession.DECO_MODE_CLIENT, DesktopSession.DECO_MODE_SERVER);
        session.onWindowToplevelRequest(1, DesktopSession.TOPLEVEL_REQ_MOVE, 0, 0);
        session.onWindowLimitsChanged(1, 320, 240, 1920, 1080);
        session.onPopupOpened(1, 2, 10, 20, 200, 100);
        session.onPopupClosed(1, 2);
        session.onImeStateChanged(1, true, 0, 0);
        session.onImeCursorChanged(1, 10, 20, 2, 24);
        session.onPointerLockChanged(1, true);
        session.onAppCatalogChanged();
        session.onResume();
        session.onPause();
        check(!session.onPointerGesture(1, 0, 0L, 2, 0f, 0f, 0f, 0f, 1f, 0f), "default onPointerGesture false");
        check(!session.onStylusEvent(0, 0, 0L, 0f, 0f, 0f, 0f, 0f, 0f, 0), "default onStylusEvent false");
        check(!session.onBackRequested(), "default onBackRequested false");
        check(session.onDragHitTest(DesktopSession.DND_ENTER, 0f, 0f, new float[2]) == 0, "default onDragHitTest 0");

        DesktopHost host = new DesktopHost() {
            @Override public void configureWindow(int winId, int logicalW, int logicalH, int scale120, int stateFlags) {}
            @Override public void setWindowFocus(int winId, boolean focused) {}
            @Override public void requestCloseWindow(int winId) {}
            @Override public boolean dismissPopups(int winId) { return false; }
            @Override public void routePointer(int winId, int popupId, int kind, int timeMs, float localX, float localY, int arg) {}
            @Override public void routePointerRelative(int winId, float dx, float dy, long timeUs) {}
            @Override public void routePointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                                                      float localX, float localY, float dx, float dy, float scale, float rotation) {}
            @Override public void unlockPointer(int winId) {}
            @Override public void routeTouch(int winId, int popupId, int kind, int timeMs, int pointerId, float localX, float localY) {}
            @Override public void routeStylus(int winId, int popupId, int kind, int toolKind, int timeMs,
                                              float localX, float localY, float pressure, float distance,
                                              float tiltXDeg, float tiltYDeg, int buttons) {}
            @Override public void routeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {}
            @Override public void setVirtualModifiers(int winId, int virtMask) {}
            @Override public void setImeTargetWindow(int winId) {}
            @Override public void requestShowIme(int winId) {}
            @Override public void requestHideIme() {}
            @Override public int uploadOverlayTexture(int texId, int width, int height, ByteBuffer rgbaPremul, int strideBytes) { return 0; }
            @Override public boolean updateOverlayTextureRect(int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                                                              ByteBuffer rgbaPremul, int strideBytes) { return false; }
            @Override public void releaseOverlayTexture(int texId) {}
            @Override public void openAppLauncher() {}
            @Override public void requestFrame() {}
            @Override public void log(int level, String tag, String message) {}
            @Override public void requestExitDesktop(int reason, String detail) {}
        };
        host.setWindowRefreshRate(1, 120f);
        host.updateCursor(1, 100f, 200f, DesktopHost.CURSOR_ARROW, true);
        host.setPreferredRefreshRate(120f);
        host.performHapticFeedback(DesktopHost.HAPTIC_SNAP);
        host.putPluginPref("k", "v");
        host.removePluginPref("k");
        check(host.uploadOverlayTextureInts(0, 1, 1, new int[1], 0, 1, DesktopHost.PIXEL_FORMAT_RGBA_8888_PREMUL) == 0,
            "default uploadOverlayTextureInts 0");
        check(host.listLaunchableApps().length == 0, "default listLaunchableApps empty");
        check(!host.launchApp("inst", "app"), "default launchApp false");
        check(!host.readWindowIconRgba(1, ByteBuffer.allocate(16), 2, 2, new int[2]), "default readWindowIconRgba false");
        check("fallback".equals(host.getPluginPref("k", "fallback")), "default getPluginPref returns default");

        DesktopPluginFactory factory = new DesktopPluginFactory() {
            @Override public DesktopPluginDescriptor getDescriptor() {
                return new DesktopPluginDescriptor("today.honkai.oronix.desktop", "Test", "0.1.0", 1L, 1, 1, 1, 0L);
            }
            @Override public DesktopSession createSession(DesktopHost h, DesktopHostInfo info) {
                return session;
            }
        };
        check(factory.createSession(host, null) == session, "DesktopPluginFactory creates session");
    }

    public static void main(String[] args) {
        testVersionAndQuotaConstants();
        testLayerSpecConstantsAndZOrder();
        testFrameOutStridesAndPushReadReset();
        testValueObjectsNullAndBoundsSafety();
        testSessionAndHostContractDefaults();
        System.out.println("DesktopSpiContractTest: " + passed + " checks passed");
    }
}
