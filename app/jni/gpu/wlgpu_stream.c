/*
 * On-demand single-window AHardwareBuffer -> EGL/GLES2 flattener into a generic
 * ANativeWindow* (MediaCodec.createInputSurface() for W7 Cast Probe; P3' ready).
 *
 * Zero-tax when off: libEGL.so and libGLESv2.so are loaded ONLY via dlopen()
 * inside wlgpu_win_attach_stream(). Never linked at build time.
 *
 * Thread safety: always invoked under gw->op_lock (never holding Wayland g_lock).
 * Unbinds EGL context before returning from every op so attach, submit (server_loop),
 * and detach (UI/service thread) never hit EGL_BAD_ACCESS across threads.
 */
#define WLGPU_NO_VULKAN
#include "wlgpu_priv.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>

#ifndef EGL_RECORDABLE_ANDROID
#define EGL_RECORDABLE_ANDROID 0x3142
#endif
#ifndef EGL_NATIVE_BUFFER_ANDROID
#define EGL_NATIVE_BUFFER_ANDROID 0x3140
#endif
#ifndef EGL_SYNC_NATIVE_FENCE_ANDROID
#define EGL_SYNC_NATIVE_FENCE_ANDROID 0x3144
#endif
#ifndef EGL_SYNC_NATIVE_FENCE_FD_ANDROID
#define EGL_SYNC_NATIVE_FENCE_FD_ANDROID 0x3145
#endif
#ifndef EGL_NO_NATIVE_FENCE_FD_ANDROID
#define EGL_NO_NATIVE_FENCE_FD_ANDROID (-1)
#endif

struct wlgpu_egl_api {
    void *egl_lib;
    void *gles_lib;
    /* Core EGL */
    EGLDisplay (*getDisplay)(EGLNativeDisplayType);
    EGLBoolean (*initialize)(EGLDisplay, EGLint *, EGLint *);
    EGLint (*getError)(void);
    const char *(*queryString)(EGLDisplay, EGLint);
    EGLBoolean (*chooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
    EGLContext (*createContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
    EGLBoolean (*destroyContext)(EGLDisplay, EGLContext);
    EGLSurface (*createWindowSurface)(EGLDisplay, EGLConfig, EGLNativeWindowType, const EGLint *);
    EGLBoolean (*destroySurface)(EGLDisplay, EGLSurface);
    EGLBoolean (*makeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
    EGLBoolean (*swapBuffers)(EGLDisplay, EGLSurface);
    EGLBoolean (*swapInterval)(EGLDisplay, EGLint);
    void *(*getProcAddress)(const char *);
    /* EGL extensions */
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getNativeClientBufferANDROID;
    PFNEGLCREATEIMAGEKHRPROC createImageKHR;
    PFNEGLDESTROYIMAGEKHRPROC destroyImageKHR;
    PFNEGLCREATESYNCKHRPROC createSyncKHR;
    PFNEGLDESTROYSYNCKHRPROC destroySyncKHR;
    PFNEGLWAITSYNCKHRPROC waitSyncKHR;
    PFNEGLCLIENTWAITSYNCKHRPROC clientWaitSyncKHR;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC dupNativeFenceFDANDROID;
    PFNEGLPRESENTATIONTIMEANDROIDPROC presentationTimeANDROID;
    /* Core GLES2 + OES external image */
    void (*glViewport)(GLint, GLint, GLsizei, GLsizei);
    void (*glClearColor)(GLclampf, GLclampf, GLclampf, GLclampf);
    void (*glClear)(GLbitfield);
    void (*glDisable)(GLenum);
    GLuint (*glCreateShader)(GLenum);
    void (*glShaderSource)(GLuint, GLsizei, const GLchar *const *, const GLint *);
    void (*glCompileShader)(GLuint);
    void (*glGetShaderiv)(GLuint, GLenum, GLint *);
    void (*glDeleteShader)(GLuint);
    GLuint (*glCreateProgram)(void);
    void (*glAttachShader)(GLuint, GLuint);
    void (*glLinkProgram)(GLuint);
    void (*glGetProgramiv)(GLuint, GLenum, GLint *);
    void (*glDeleteProgram)(GLuint);
    void (*glUseProgram)(GLuint);
    GLint (*glGetAttribLocation)(GLuint, const GLchar *);
    GLint (*glGetUniformLocation)(GLuint, const GLchar *);
    void (*glEnableVertexAttribArray)(GLuint);
    void (*glVertexAttribPointer)(GLuint, GLint, GLenum, GLboolean, GLsizei, const void *);
    void (*glUniform1i)(GLint, GLint);
    void (*glActiveTexture)(GLenum);
    void (*glGenTextures)(GLsizei, GLuint *);
    void (*glDeleteTextures)(GLsizei, const GLuint *);
    void (*glBindTexture)(GLenum, GLuint);
    void (*glTexParameteri)(GLenum, GLenum, GLint);
    void (*glDrawArrays)(GLenum, GLint, GLsizei);
    void (*glFlush)(void);
    void (*glFinish)(void);
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC glEGLImageTargetTexture2DOES;
};

static pthread_mutex_t g_egl_load_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_egl_load_state = 0; /* 0=unloaded, 1=ok, -1=failed */
static struct wlgpu_egl_api g_egl;

struct wlgpu_stream {
    ANativeWindow *enc_nw;
    int32_t enc_w;
    int32_t enc_h;
    int32_t fps;
    EGLDisplay dpy;
    EGLContext ctx;
    EGLSurface surf;
    GLuint prog;
    GLuint tex;
    GLint attr_pos;
    GLint attr_uv;
    GLint uni_tex;
    int has_native_fence;
    int has_dup_fence;
    int64_t last_pts_ns;
    int err_logged;
    AHardwareBuffer *slot_ahb[GPU_SLOTS];
    uint32_t slot_ahb_gen[GPU_SLOTS];
    EGLImageKHR slot_img[GPU_SLOTS];
};

static int has_ext(const char *exts, const char *name) {
    if (!exts || !name) return 0;
    size_t nlen = strlen(name);
    const char *p = exts;
    while ((p = strstr(p, name)) != NULL) {
        if ((p == exts || p[-1] == ' ') && (p[nlen] == '\0' || p[nlen] == ' ')) {
            return 1;
        }
        p += nlen;
    }
    return 0;
}

static void *load_egl_ext(const char *name) {
    void *p = g_egl.getProcAddress ? g_egl.getProcAddress(name) : NULL;
    if (!p && g_egl.egl_lib) p = dlsym(g_egl.egl_lib, name);
    if (!p && g_egl.gles_lib) p = dlsym(g_egl.gles_lib, name);
    return p;
}

#define LOAD_SYM(lib, field, sym) do { \
    *(void **)(&g_egl.field) = dlsym((lib), (sym)); \
    if (!g_egl.field) { LOGW("wlgpu_stream: missing symbol %s", (sym)); goto fail; } \
} while (0)

static int ensure_egl_loaded(void) {
    int st = __atomic_load_n(&g_egl_load_state, __ATOMIC_ACQUIRE);
    if (st != 0) return st > 0;

    pthread_mutex_lock(&g_egl_load_mu);
    st = __atomic_load_n(&g_egl_load_state, __ATOMIC_ACQUIRE);
    if (st != 0) {
        pthread_mutex_unlock(&g_egl_load_mu);
        return st > 0;
    }

    g_egl.egl_lib = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    g_egl.gles_lib = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_egl.egl_lib || !g_egl.gles_lib) {
        LOGW("wlgpu_stream: dlopen libEGL/libGLESv2 failed: %s", dlerror());
        goto fail;
    }

    LOAD_SYM(g_egl.egl_lib, getDisplay, "eglGetDisplay");
    LOAD_SYM(g_egl.egl_lib, initialize, "eglInitialize");
    LOAD_SYM(g_egl.egl_lib, getError, "eglGetError");
    LOAD_SYM(g_egl.egl_lib, queryString, "eglQueryString");
    LOAD_SYM(g_egl.egl_lib, chooseConfig, "eglChooseConfig");
    LOAD_SYM(g_egl.egl_lib, createContext, "eglCreateContext");
    LOAD_SYM(g_egl.egl_lib, destroyContext, "eglDestroyContext");
    LOAD_SYM(g_egl.egl_lib, createWindowSurface, "eglCreateWindowSurface");
    LOAD_SYM(g_egl.egl_lib, destroySurface, "eglDestroySurface");
    LOAD_SYM(g_egl.egl_lib, makeCurrent, "eglMakeCurrent");
    LOAD_SYM(g_egl.egl_lib, swapBuffers, "eglSwapBuffers");
    LOAD_SYM(g_egl.egl_lib, swapInterval, "eglSwapInterval");
    LOAD_SYM(g_egl.egl_lib, getProcAddress, "eglGetProcAddress");

    *(void **)(&g_egl.getNativeClientBufferANDROID) = load_egl_ext("eglGetNativeClientBufferANDROID");
    *(void **)(&g_egl.createImageKHR) = load_egl_ext("eglCreateImageKHR");
    *(void **)(&g_egl.destroyImageKHR) = load_egl_ext("eglDestroyImageKHR");
    *(void **)(&g_egl.createSyncKHR) = load_egl_ext("eglCreateSyncKHR");
    *(void **)(&g_egl.destroySyncKHR) = load_egl_ext("eglDestroySyncKHR");
    *(void **)(&g_egl.waitSyncKHR) = load_egl_ext("eglWaitSyncKHR");
    *(void **)(&g_egl.clientWaitSyncKHR) = load_egl_ext("eglClientWaitSyncKHR");
    *(void **)(&g_egl.dupNativeFenceFDANDROID) = load_egl_ext("eglDupNativeFenceFDANDROID");
    *(void **)(&g_egl.presentationTimeANDROID) = load_egl_ext("eglPresentationTimeANDROID");
    *(void **)(&g_egl.glEGLImageTargetTexture2DOES) = load_egl_ext("glEGLImageTargetTexture2DOES");

    if (!g_egl.getNativeClientBufferANDROID || !g_egl.createImageKHR ||
        !g_egl.destroyImageKHR || !g_egl.glEGLImageTargetTexture2DOES) {
        LOGW("wlgpu_stream: missing required EGLImage/AHB extension symbols");
        goto fail;
    }

    LOAD_SYM(g_egl.gles_lib, glViewport, "glViewport");
    LOAD_SYM(g_egl.gles_lib, glClearColor, "glClearColor");
    LOAD_SYM(g_egl.gles_lib, glClear, "glClear");
    LOAD_SYM(g_egl.gles_lib, glDisable, "glDisable");
    LOAD_SYM(g_egl.gles_lib, glCreateShader, "glCreateShader");
    LOAD_SYM(g_egl.gles_lib, glShaderSource, "glShaderSource");
    LOAD_SYM(g_egl.gles_lib, glCompileShader, "glCompileShader");
    LOAD_SYM(g_egl.gles_lib, glGetShaderiv, "glGetShaderiv");
    LOAD_SYM(g_egl.gles_lib, glDeleteShader, "glDeleteShader");
    LOAD_SYM(g_egl.gles_lib, glCreateProgram, "glCreateProgram");
    LOAD_SYM(g_egl.gles_lib, glAttachShader, "glAttachShader");
    LOAD_SYM(g_egl.gles_lib, glLinkProgram, "glLinkProgram");
    LOAD_SYM(g_egl.gles_lib, glGetProgramiv, "glGetProgramiv");
    LOAD_SYM(g_egl.gles_lib, glDeleteProgram, "glDeleteProgram");
    LOAD_SYM(g_egl.gles_lib, glUseProgram, "glUseProgram");
    LOAD_SYM(g_egl.gles_lib, glGetAttribLocation, "glGetAttribLocation");
    LOAD_SYM(g_egl.gles_lib, glGetUniformLocation, "glGetUniformLocation");
    LOAD_SYM(g_egl.gles_lib, glEnableVertexAttribArray, "glEnableVertexAttribArray");
    LOAD_SYM(g_egl.gles_lib, glVertexAttribPointer, "glVertexAttribPointer");
    LOAD_SYM(g_egl.gles_lib, glUniform1i, "glUniform1i");
    LOAD_SYM(g_egl.gles_lib, glActiveTexture, "glActiveTexture");
    LOAD_SYM(g_egl.gles_lib, glGenTextures, "glGenTextures");
    LOAD_SYM(g_egl.gles_lib, glDeleteTextures, "glDeleteTextures");
    LOAD_SYM(g_egl.gles_lib, glBindTexture, "glBindTexture");
    LOAD_SYM(g_egl.gles_lib, glTexParameteri, "glTexParameteri");
    LOAD_SYM(g_egl.gles_lib, glDrawArrays, "glDrawArrays");
    LOAD_SYM(g_egl.gles_lib, glFlush, "glFlush");
    LOAD_SYM(g_egl.gles_lib, glFinish, "glFinish");

    __atomic_store_n(&g_egl_load_state, 1, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_egl_load_mu);
    LOGI("wlgpu_stream: lazy-loaded libEGL.so + libGLESv2.so");
    return 1;

fail:
    __atomic_store_n(&g_egl_load_state, -1, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_egl_load_mu);
    return 0;
}

#undef LOAD_SYM

static GLuint compile_shader(GLenum type, const char *src) {
    GLuint s = g_egl.glCreateShader(type);
    if (!s) return 0;
    g_egl.glShaderSource(s, 1, &src, NULL);
    g_egl.glCompileShader(s);
    GLint ok = 0;
    g_egl.glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        g_egl.glDeleteShader(s);
        return 0;
    }
    return s;
}

static GLuint build_blit_program(void) {
    static const char *VS =
        "attribute vec2 aPos;\n"
        "attribute vec2 aUv;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  vUv = aUv;\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "}\n";
    /* Wayland ARGB8888 is premultiplied; over black letterbox output rgb with opaque alpha. */
    static const char *FS =
        "#extension GL_OES_EGL_image_external : require\n"
        "precision mediump float;\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);\n"
        "}\n";

    GLuint vs = compile_shader(GL_VERTEX_SHADER, VS);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, FS);
    if (!vs || !fs) {
        if (vs) g_egl.glDeleteShader(vs);
        if (fs) g_egl.glDeleteShader(fs);
        return 0;
    }
    GLuint prog = g_egl.glCreateProgram();
    if (!prog) {
        g_egl.glDeleteShader(vs);
        g_egl.glDeleteShader(fs);
        return 0;
    }
    g_egl.glAttachShader(prog, vs);
    g_egl.glAttachShader(prog, fs);
    g_egl.glLinkProgram(prog);
    g_egl.glDeleteShader(vs);
    g_egl.glDeleteShader(fs);
    GLint ok = 0;
    g_egl.glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        g_egl.glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

static void stream_destroy_locked_op(struct wlgpu_stream *st) {
    if (!st) return;
    if (st->dpy != EGL_NO_DISPLAY) {
        int made = 0;
        if (st->ctx != EGL_NO_CONTEXT && st->surf != EGL_NO_SURFACE) {
            made = g_egl.makeCurrent(st->dpy, st->surf, st->surf, st->ctx) == EGL_TRUE;
        }
        if (made) {
            if (st->tex) {
                g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
                g_egl.glDeleteTextures(1, &st->tex);
                st->tex = 0;
            }
            if (st->prog) {
                g_egl.glDeleteProgram(st->prog);
                st->prog = 0;
            }
            g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        for (int i = 0; i < GPU_SLOTS; i++) {
            if (st->slot_img[i] != EGL_NO_IMAGE_KHR) {
                g_egl.destroyImageKHR(st->dpy, st->slot_img[i]);
                st->slot_img[i] = EGL_NO_IMAGE_KHR;
            }
            st->slot_ahb[i] = NULL;
            st->slot_ahb_gen[i] = 0;
        }
        if (st->surf != EGL_NO_SURFACE) {
            g_egl.destroySurface(st->dpy, st->surf);
            st->surf = EGL_NO_SURFACE;
        }
        if (st->ctx != EGL_NO_CONTEXT) {
            g_egl.destroyContext(st->dpy, st->ctx);
            st->ctx = EGL_NO_CONTEXT;
        }
        /* Never call eglTerminate(EGL_DEFAULT_DISPLAY): Android HWUI shares the default display. */
    }
    if (st->enc_nw) {
        ANativeWindow_release(st->enc_nw);
        st->enc_nw = NULL;
    }
    free(st);
}

/* Caller holds gw->op_lock (never g_lock). */
void wlgpu_stream_detach_op(struct wlgpu_win *gw) {
    if (!gw || !gw->stream) return;
    struct wlgpu_stream *st = gw->stream;
    gw->stream = NULL;
    __atomic_store_n(&gw->stream_active, 0, __ATOMIC_RELEASE);
    stream_destroy_locked_op(st);
}

int wlgpu_win_attach_stream(struct wlgpu_win *gw, ANativeWindow *enc_nw,
                            int32_t width, int32_t height, int32_t fps) {
    if (!gw || !enc_nw || width <= 0 || height <= 0 || fps <= 0) return 0;
    if (!ensure_egl_loaded()) return 0;

    wlgpu_win_lock_op(gw);
    if (__atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE)) {
        wlgpu_win_unlock_op(gw);
        return 0;
    }
    detach_sc_op(gw);
    wlgpu_stream_detach_op(gw);

    struct wlgpu_stream *st = calloc(1, sizeof(*st));
    if (!st) {
        wlgpu_win_unlock_op(gw);
        return 0;
    }
    st->dpy = EGL_NO_DISPLAY;
    st->ctx = EGL_NO_CONTEXT;
    st->surf = EGL_NO_SURFACE;
    for (int i = 0; i < GPU_SLOTS; i++) st->slot_img[i] = EGL_NO_IMAGE_KHR;

    ANativeWindow_acquire(enc_nw);
    st->enc_nw = enc_nw;
    st->enc_w = width;
    st->enc_h = height;
    st->fps = fps;

    st->dpy = g_egl.getDisplay(EGL_DEFAULT_DISPLAY);
    if (st->dpy == EGL_NO_DISPLAY || !g_egl.initialize(st->dpy, NULL, NULL)) {
        LOGW("wlgpu_stream: eglInitialize failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    const EGLint cfg_rec[] = {
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RECORDABLE_ANDROID, 1,
        EGL_NONE
    };
    const EGLint cfg_fb[] = {
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_NONE
    };
    EGLConfig cfg = NULL;
    EGLint ncfg = 0;
    if (!g_egl.chooseConfig(st->dpy, cfg_rec, &cfg, 1, &ncfg) || ncfg < 1) {
        if (!g_egl.chooseConfig(st->dpy, cfg_fb, &cfg, 1, &ncfg) || ncfg < 1) {
            LOGW("wlgpu_stream: eglChooseConfig failed (err=0x%x)", g_egl.getError());
            goto fail;
        }
    }

    const EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    st->ctx = g_egl.createContext(st->dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    if (st->ctx == EGL_NO_CONTEXT) {
        LOGW("wlgpu_stream: eglCreateContext failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    st->surf = g_egl.createWindowSurface(st->dpy, cfg, (EGLNativeWindowType)enc_nw, NULL);
    if (st->surf == EGL_NO_SURFACE) {
        LOGW("wlgpu_stream: eglCreateWindowSurface failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    if (!g_egl.makeCurrent(st->dpy, st->surf, st->surf, st->ctx)) {
        LOGW("wlgpu_stream: eglMakeCurrent failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    g_egl.swapInterval(st->dpy, 0);
    g_egl.glDisable(GL_DEPTH_TEST);
    g_egl.glDisable(GL_CULL_FACE);
    g_egl.glDisable(GL_BLEND);
    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_DITHER);

    st->prog = build_blit_program();
    if (!st->prog) {
        LOGW("wlgpu_stream: GLES2 blit shader compile/link failed");
        g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        goto fail;
    }
    st->attr_pos = g_egl.glGetAttribLocation(st->prog, "aPos");
    st->attr_uv = g_egl.glGetAttribLocation(st->prog, "aUv");
    st->uni_tex = g_egl.glGetUniformLocation(st->prog, "uTex");
    if (st->attr_pos < 0 || st->attr_uv < 0 || st->uni_tex < 0) {
        LOGW("wlgpu_stream: shader attribute/uniform lookup failed");
        g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        goto fail;
    }

    g_egl.glGenTextures(1, &st->tex);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, st->tex);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    const char *exts = g_egl.queryString(st->dpy, EGL_EXTENSIONS);
    int has_nf = has_ext(exts, "EGL_ANDROID_native_fence_sync");
    st->has_native_fence = (has_nf && has_ext(exts, "EGL_KHR_wait_sync") &&
                            g_egl.createSyncKHR && g_egl.destroySyncKHR && g_egl.waitSyncKHR);
    st->has_dup_fence = (has_nf && g_egl.createSyncKHR && g_egl.destroySyncKHR &&
                         g_egl.dupNativeFenceFDANDROID);

    /* Unbind before dropping op_lock so server_loop can bind cleanly on first frame. */
    g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    gw->stream = st;
    __atomic_store_n(&gw->stream_submitted, 0ULL, __ATOMIC_RELEASE);
    __atomic_store_n(&gw->stream_active, 1, __ATOMIC_RELEASE);
    pthread_mutex_lock(&gw->lock);
    gw->detached = 0;
    pthread_mutex_unlock(&gw->lock);
    wlgpu_win_unlock_op(gw);
    LOGI("wlgpu_stream: attached %dx%d@%dfps (native_fence=%d dup_fence=%d pts=%d)",
         width, height, fps, st->has_native_fence, st->has_dup_fence,
         g_egl.presentationTimeANDROID != NULL);
    return 1;

fail:
    stream_destroy_locked_op(st);
    wlgpu_win_unlock_op(gw);
    return 0;
}

void wlgpu_win_detach_stream(struct wlgpu_win *gw) {
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    wlgpu_win_lock_op(gw);
    wlgpu_stream_detach_op(gw);
    wlgpu_win_unlock_op(gw);
}

uint64_t wlgpu_win_stream_submitted(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->stream_submitted, __ATOMIC_RELAXED) : 0ULL;
}

/* Caller holds gw->op_lock (never g_lock). Always takes ownership of acq_fd (closes/consumes). */
int wlgpu_stream_submit_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd,
                             int opaque, const ARect *sr) {
    int rel_fd = -1;
    int ok = 0;
    uint64_t pts_us = 0;
    struct gpu_slot *s = (gw && slot_idx >= 0 && slot_idx < GPU_SLOTS) ? &gw->slots[slot_idx] : NULL;
    struct wlgpu_stream *st = gw ? gw->stream : NULL;

    if (!gw || !s || !s->ahb || !st || !sr) {
        close_fd_p(&acq_fd);
        if (gw && s) release_picked_slot(gw, s);
        return 0;
    }

    /* Rate-limit encoder input to target fps so swap-interval-0 apps (e.g. 240fps glmark2)
     * do not flood MediaCodec's BufferQueue and inflate latency. */
    if (st->fps > 0 && st->last_pts_ns > 0) {
        struct timespec now_ts;
        clock_gettime(CLOCK_MONOTONIC, &now_ts);
        int64_t now_ns = (int64_t)now_ts.tv_sec * 1000000000LL + (int64_t)now_ts.tv_nsec;
        int64_t min_interval_ns = (1000000000LL / (int64_t)st->fps) - 1000000LL;
        if (now_ns - st->last_pts_ns < min_interval_ns) {
            gw->cur_slot = slot_idx;
            gw->last_slot = slot_idx;
            gw->last_sr = *sr;
            gw->last_opaque = opaque;
            pthread_mutex_lock(&gw->lock);
            close_fd_p(&s->sf_rel_fd);
            s->sf_rel_fd = acq_fd;
            s->sf_busy = 0;
            pthread_cond_signal(&gw->cond);
            pthread_mutex_unlock(&gw->lock);
            return 1;
        }
    }

    if (!g_egl.makeCurrent(st->dpy, st->surf, st->surf, st->ctx)) {
        if (!st->err_logged) {
            st->err_logged = 1;
            LOGW("wlgpu_stream: eglMakeCurrent failed on submit (err=0x%x)", g_egl.getError());
        }
        close_fd_p(&acq_fd);
        release_picked_slot(gw, s);
        return 0;
    }

    /* Synchronize Vulkan blit completion on GPU via EGL_ANDROID_native_fence_sync when available. */
    if (acq_fd >= 0) {
        if (st->has_native_fence) {
            EGLint sync_attr[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, acq_fd, EGL_NONE };
            EGLSyncKHR sync = g_egl.createSyncKHR(st->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, sync_attr);
            if (sync != EGL_NO_SYNC_KHR) {
                acq_fd = -1; /* EGL took ownership of acq_fd */
                if (g_egl.waitSyncKHR(st->dpy, sync, 0) != EGL_TRUE && g_egl.clientWaitSyncKHR) {
                    g_egl.clientWaitSyncKHR(st->dpy, sync, 0, 200000000ULL);
                }
                g_egl.destroySyncKHR(st->dpy, sync);
            } else {
                wait_sync_fd(acq_fd, 200);
                close_fd_p(&acq_fd);
            }
        } else {
            wait_sync_fd(acq_fd, 200);
            close_fd_p(&acq_fd);
        }
    }

    /* Cache per-slot EGLImageKHR keyed by (AHardwareBuffer*, ahb_gen) to prevent ABA leaks. */
    if (st->slot_ahb[slot_idx] != s->ahb || st->slot_ahb_gen[slot_idx] != s->ahb_gen ||
        st->slot_img[slot_idx] == EGL_NO_IMAGE_KHR) {
        if (st->slot_img[slot_idx] != EGL_NO_IMAGE_KHR) {
            g_egl.destroyImageKHR(st->dpy, st->slot_img[slot_idx]);
            st->slot_img[slot_idx] = EGL_NO_IMAGE_KHR;
        }
        EGLClientBuffer cbuf = g_egl.getNativeClientBufferANDROID(s->ahb);
        const EGLint img_attr[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
        EGLImageKHR img = cbuf ? g_egl.createImageKHR(st->dpy, EGL_NO_CONTEXT,
                                                      EGL_NATIVE_BUFFER_ANDROID, cbuf, img_attr)
                               : EGL_NO_IMAGE_KHR;
        if (img == EGL_NO_IMAGE_KHR) {
            if (!st->err_logged) {
                st->err_logged = 1;
                LOGW("wlgpu_stream: eglCreateImageKHR failed (err=0x%x)", g_egl.getError());
            }
            g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            release_picked_slot(gw, s);
            return 0;
        }
        st->slot_img[slot_idx] = img;
        st->slot_ahb[slot_idx] = s->ahb;
        st->slot_ahb_gen[slot_idx] = s->ahb_gen;
    }

    int32_t sw = sr->right - sr->left;
    int32_t sh = sr->bottom - sr->top;
    if (sw <= 0) sw = (int32_t)s->w;
    if (sh <= 0) sh = (int32_t)s->h;

    int32_t vx = 0, vy = 0, vw = st->enc_w, vh = st->enc_h;
    wlgpu_stream_calc_aspect_fit(sw, sh, st->enc_w, st->enc_h, &vx, &vy, &vw, &vh);

    float aw = s->w > 0 ? (float)s->w : 1.0f;
    float ah = s->h > 0 ? (float)s->h : 1.0f;
    float u0 = (float)sr->left / aw;
    float v0 = (float)sr->top / ah;
    float u1 = (float)sr->right / aw;
    float v1 = (float)sr->bottom / ah;
    if (u1 <= u0) { u0 = 0.0f; u1 = 1.0f; }
    if (v1 <= v0) { v0 = 0.0f; v1 = 1.0f; }

    /* AHB row 0 (top) maps to UV v=0; EGL window surface NDC y=+1 is top of video frame. */
    const float verts[16] = {
        -1.0f, -1.0f, u0, v1,
         1.0f, -1.0f, u1, v1,
        -1.0f,  1.0f, u0, v0,
         1.0f,  1.0f, u1, v0,
    };

    g_egl.glViewport(0, 0, st->enc_w, st->enc_h);
    g_egl.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    g_egl.glClear(GL_COLOR_BUFFER_BIT);

    g_egl.glViewport(vx, vy, vw, vh);
    g_egl.glUseProgram(st->prog);
    g_egl.glActiveTexture(GL_TEXTURE0);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, st->tex);
    g_egl.glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, st->slot_img[slot_idx]);
    g_egl.glUniform1i(st->uni_tex, 0);

    g_egl.glEnableVertexAttribArray((GLuint)st->attr_pos);
    g_egl.glEnableVertexAttribArray((GLuint)st->attr_uv);
    g_egl.glVertexAttribPointer((GLuint)st->attr_pos, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &verts[0]);
    g_egl.glVertexAttribPointer((GLuint)st->attr_uv, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &verts[2]);
    g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    /* Export a GPU release fence so Vulkan/SHM will not overwrite this slot while GLES2 reads it. */
    if (st->has_dup_fence) {
        EGLSyncKHR rsync = g_egl.createSyncKHR(st->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
        if (rsync != EGL_NO_SYNC_KHR) {
            g_egl.glFlush();
            int fd = g_egl.dupNativeFenceFDANDROID(st->dpy, rsync);
            g_egl.destroySyncKHR(st->dpy, rsync);
            if (fd >= 0) rel_fd = fd;
        }
    } else {
        g_egl.glFinish();
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t pts_ns = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    if (pts_ns <= st->last_pts_ns) pts_ns = st->last_pts_ns + 1000LL;
    st->last_pts_ns = pts_ns;
    pts_us = (uint64_t)(pts_ns / 1000LL);

    if (g_egl.presentationTimeANDROID) {
        g_egl.presentationTimeANDROID(st->dpy, st->surf, (EGLnsecsANDROID)pts_ns);
    }
    ok = (g_egl.swapBuffers(st->dpy, st->surf) == EGL_TRUE);
    if (!ok && !st->err_logged) {
        st->err_logged = 1;
        LOGW("wlgpu_stream: eglSwapBuffers failed (err=0x%x)", g_egl.getError());
    }

    g_egl.makeCurrent(st->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    gw->cur_slot = slot_idx;
    gw->last_slot = slot_idx;
    gw->last_sr = *sr;
    gw->last_opaque = opaque;

    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    close_fd_p(&s->sf_rel_fd);
    s->sf_rel_fd = rel_fd;
    s->sf_busy = 0;
    if (ok && !gw->destroyed) {
        gw->tx_done_us = pts_us;
        gw->tx_done_seq++;
        if (gw->want_wake) { gw->want_wake = 0; do_wake = 1; }
        if (gw->ext_wake) { gw->ext_wake = 0; do_wake = 1; }
    }
    pthread_cond_signal(&gw->cond);
    pthread_mutex_unlock(&gw->lock);

    if (ok) {
        __atomic_fetch_add(&gw->stream_submitted, 1ULL, __ATOMIC_RELAXED);
    }
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
    return ok;
}
