package today.honkai.oronix.gpu;

import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.distro.InstanceProvisioner;

/** Android GPU/SoC/OneUI/kernel-node hardware probes shared by MainActivity, CreateInstanceActivity, and TurnipActivity. */
public final class GpuDeviceProbe {
    private static final String[] SOC_SYSPROP_FALLBACKS = {
        "ro.soc.model",
        "ro.board.platform",
        "ro.hardware",
        "ro.boot.hardware"
    };

    private static volatile boolean gpuProbed;
    private static volatile String cachedGpuRenderer = "";
    private static volatile String cachedSocModel;
    private static volatile boolean ptyBridgeUnavailable;
    private static volatile int oneUiCached = -1; /* -1 = unknown, 0 = false, 1 = true */

    private GpuDeviceProbe() {}

    public static boolean isGpuProbed() {
        return gpuProbed;
    }

    public static String cachedGpuRenderer() {
        return cachedGpuRenderer;
    }

    private static boolean isMeaningfulSocValue(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return !s.isEmpty()
            && !"unknown".equalsIgnoreCase(s)
            && !"default".equalsIgnoreCase(s);
    }

    private static String readSystemPropertySafe(String key) {
        if (ptyBridgeUnavailable || key == null || key.isEmpty()) return "";
        try {
            String val = PtyBridge.getSystemProperty(key);
            return val != null ? val.trim() : "";
        } catch (UnsatisfiedLinkError | NoClassDefFoundError e) {
            ptyBridgeUnavailable = true;
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Resolves the device SoC identifier: uses {@link Build#SOC_MODEL} on Android 12+ (API 31+),
     * falling back to NDK {@code __system_property_get} ({@code ro.soc.model}, {@code ro.board.platform},
     * {@code ro.hardware}, {@code ro.boot.hardware}) and {@link Build#HARDWARE} on older Android releases
     * or when {@code Build.SOC_MODEL} is blank/unknown.
     */
    public static String deviceSocModel() {
        String cached = cachedSocModel;
        if (cached != null) return cached;

        String resolved = "";
        if (Build.VERSION.SDK_INT >= 31 && isMeaningfulSocValue(Build.SOC_MODEL)) {
            resolved = Build.SOC_MODEL.trim();
        }
        if (resolved.isEmpty()) {
            for (String key : SOC_SYSPROP_FALLBACKS) {
                String v = readSystemPropertySafe(key);
                if (isMeaningfulSocValue(v)) {
                    resolved = v;
                    break;
                }
            }
        }
        if (resolved.isEmpty() && isMeaningfulSocValue(Build.HARDWARE)) {
            resolved = Build.HARDWARE.trim();
        }
        cachedSocModel = resolved;
        return resolved;
    }

    public static String deviceManufacturer() {
        return Build.MANUFACTURER != null ? Build.MANUFACTURER.trim() : "";
    }

    public static String deviceBrand() {
        return Build.BRAND != null ? Build.BRAND.trim() : "";
    }

    /** Detects Samsung One UI via Build.VERSION.SEM_PLATFORM_INT with ro.build.version.oneui fallback. */
    public static boolean isSamsungOneUi() {
        int cached = oneUiCached;
        if (cached >= 0) return cached == 1;
        boolean detected = false;
        try {
            Field f = Build.VERSION.class.getField("SEM_PLATFORM_INT");
            int val = f.getInt(null);
            if (val > 0) detected = true;
        } catch (Throwable ignored) {}
        if (!detected) {
            String propVal = readSystemPropertySafe("ro.build.version.oneui");
            if (!propVal.isEmpty()) {
                try {
                    if (Integer.parseInt(propVal) > 0) detected = true;
                } catch (NumberFormatException ignored) {}
            }
        }
        if (!detected) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Method get = sp.getMethod("get", String.class, String.class);
                Object res = get.invoke(null, "ro.build.version.oneui", "");
                if (res instanceof String) {
                    String s = ((String) res).trim();
                    if (!s.isEmpty() && Integer.parseInt(s) > 0) detected = true;
                }
            } catch (Throwable ignored) {}
        }
        oneUiCached = detected ? 1 : 0;
        return detected;
    }

    /** Probes kernel GPU device nodes ({@code /dev/kgsl-3d0}, {@code /dev/mali0}) safely without crashing. */
    public static List<String> probeKernelDevices() {
        List<String> out = new ArrayList<>(2);
        try {
            File kgsl = new File("/dev/kgsl-3d0");
            if (kgsl.exists()) out.add("/dev/kgsl-3d0");
        } catch (Throwable ignored) {}
        try {
            File mali = new File("/dev/mali0");
            if (mali.exists()) out.add("/dev/mali0");
        } catch (Throwable ignored) {}
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    /** Builds a {@link GpuCatalogLogic.DeviceProbeInput} snapshot for the current Android device. */
    public static GpuCatalogLogic.DeviceProbeInput probeV2Input(String gpuRenderer) {
        boolean isArm64 = "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
        return new GpuCatalogLogic.DeviceProbeInput(
            isArm64,
            gpuRenderer != null ? gpuRenderer : "",
            deviceSocModel(),
            deviceManufacturer(),
            deviceBrand(),
            isSamsungOneUi(),
            probeKernelDevices());
    }

    /**
     * Evaluates the current device against the verified cached Catalog v2 (falling back to the
     * bundled offline {@code assets/gpu/rules-seed.json} when no verified online catalog is cached).
     */
    public static GpuCatalogLogic.DeviceMatchResult probeMatch(Context ctx, String gpuRenderer) {
        GpuCatalogLogic.CatalogV2 catalog = ctx != null ? TurnipRepo.readCachedCatalogV2(ctx) : null;
        return GpuCatalogLogic.matchDevice(catalog, probeV2Input(gpuRenderer));
    }

    static String recommendForCurrentDevice(String gpuRenderer) {
        return recommendForCurrentDevice(null, gpuRenderer);
    }

    public static String recommendForCurrentDevice(Context ctx, String gpuRenderer) {
        TurnipLogic.DeviceRules rules = ctx != null ? TurnipRepo.readCachedDeviceRules(ctx) : null;
        return TurnipLogic.recommendTurnipVariant(
            rules, gpuRenderer, deviceSocModel(), deviceManufacturer(), deviceBrand(), isSamsungOneUi());
    }

    public static TurnipLogic.DeviceRecommendation probeRecommendation(Context ctx, String gpuRenderer) {
        boolean isArm64 = "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
        TurnipLogic.DeviceRules rules = ctx != null ? TurnipRepo.readCachedDeviceRules(ctx) : null;
        return TurnipLogic.recommendDevice(rules, isArm64, gpuRenderer,
            deviceSocModel(), deviceManufacturer(), deviceBrand(), isSamsungOneUi(), I18n.isChinese());
    }

    public static String probeGpuRenderer() {
        if (gpuProbed) return cachedGpuRenderer;
        String r = "";
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (dpy != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
                int[] cfgAttr = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
                };
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] n = new int[1];
                if (EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, n, 0) && n[0] > 0) {
                    ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{ EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
                    surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0],
                        new int[]{ EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE }, 0);
                    if (ctx != EGL14.EGL_NO_CONTEXT && surf != EGL14.EGL_NO_SURFACE
                            && EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                        String s = GLES20.glGetString(GLES20.GL_RENDERER);
                        if (s != null) r = s.trim();
                        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
        }
        cachedGpuRenderer = r;
        gpuProbed = true;
        return r;
    }
}
