/*
 * Aquicast v1 P2-Lite shared multi-window AHardwareBuffer -> EGL/GLES2 atlas sink
 * targeting a generic ANativeWindow* (MediaCodec input Surface; P3' Binder-ready).
 *
 * Zero-tax when off: libEGL.so and libGLESv2.so are loaded ONLY via dlopen()
 * inside wlgpu_stream_sink_open(). Never linked at build time (zero DT_NEEDED).
 *
 * Lock hierarchy (deadlock-free, g_lock decoupled):
 *   - NEVER called while holding Wayland g_lock.
 *   - wlgpu_stream_sink_composite acquires g_sink.op_lock -> brief leaf gw->lock
 *     (never acquires gw->op_lock or g_vk_lock).
 *   - Unbinds EGL context before returning from every op so open/close (JNI/service
 *     thread) and composite (server_loop thread) never hit EGL_BAD_ACCESS.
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

#define STREAM_IMG_CACHE_CAP   64
#define STREAM_IMG_PRUNE_AGE   16ULL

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
    void (*glScissor)(GLint, GLint, GLsizei, GLsizei);
    void (*glClearColor)(GLclampf, GLclampf, GLclampf, GLclampf);
    void (*glClear)(GLbitfield);
    void (*glEnable)(GLenum);
    void (*glDisable)(GLenum);
    void (*glBlendFunc)(GLenum, GLenum);
    GLuint (*glCreateShader)(GLenum);
    void (*glShaderSource)(GLuint, GLsizei, const GLchar *const *, const GLint *);
    void (*glCompileShader)(GLuint);
    void (*glGetShaderiv)(GLuint, GLenum, GLint *);
    void (*glDeleteShader)(GLuint);
    GLuint (*glCreateProgram)(void);
    void (*glAttachShader)(GLuint, GLuint);
    void (*glBindAttribLocation)(GLuint, GLuint, const GLchar *);
    void (*glLinkProgram)(GLuint);
    void (*glGetProgramiv)(GLuint, GLenum, GLint *);
    void (*glDeleteProgram)(GLuint);
    void (*glUseProgram)(GLuint);
    GLint (*glGetUniformLocation)(GLuint, const GLchar *);
    void (*glEnableVertexAttribArray)(GLuint);
    void (*glDisableVertexAttribArray)(GLuint);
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

struct stream_img_entry {
    AHardwareBuffer *ahb;
    uint64_t ahb_uid;
    EGLImageKHR img;
    uint64_t last_frame;
};

struct wlgpu_stream_sink {
    pthread_mutex_t op_lock;   /* serializes open/close/composite; NEVER acquired under g_lock */
    pthread_mutex_t meta_lock; /* leaf lock for 64-entry PTS -> (epoch, mono_us) ring */
    int open;                  /* atomic */
    int dirty;                 /* atomic */
    int force_resubmit;        /* atomic */
    uint32_t layout_epoch;     /* atomic */
    int64_t next_submit_ns;    /* atomic */
    uint64_t submitted_count;  /* atomic */

    ANativeWindow *enc_nw;
    int32_t enc_w;
    int32_t enc_h;
    int32_t fps;
    EGLDisplay dpy;
    EGLContext ctx;
    EGLSurface surf;
    GLuint prog_opaque;
    GLint uni_tex_opaque;
    GLuint prog_alpha;
    GLint uni_tex_alpha;
    GLuint tex;
    int has_native_fence;
    int has_dup_fence;
    int64_t last_pts_ns;
    int err_logged;
    uint64_t cache_frame_seq;
    struct stream_img_entry img_cache[STREAM_IMG_CACHE_CAP];
    struct wlgpu_stream_meta_ring meta;
};

static struct wlgpu_stream_sink g_sink = {
    .op_lock = PTHREAD_MUTEX_INITIALIZER,
    .meta_lock = PTHREAD_MUTEX_INITIALIZER,
    .dpy = EGL_NO_DISPLAY,
    .ctx = EGL_NO_CONTEXT,
    .surf = EGL_NO_SURFACE,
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
    LOAD_SYM(g_egl.gles_lib, glScissor, "glScissor");
    LOAD_SYM(g_egl.gles_lib, glClearColor, "glClearColor");
    LOAD_SYM(g_egl.gles_lib, glClear, "glClear");
    LOAD_SYM(g_egl.gles_lib, glEnable, "glEnable");
    LOAD_SYM(g_egl.gles_lib, glDisable, "glDisable");
    LOAD_SYM(g_egl.gles_lib, glBlendFunc, "glBlendFunc");
    LOAD_SYM(g_egl.gles_lib, glCreateShader, "glCreateShader");
    LOAD_SYM(g_egl.gles_lib, glShaderSource, "glShaderSource");
    LOAD_SYM(g_egl.gles_lib, glCompileShader, "glCompileShader");
    LOAD_SYM(g_egl.gles_lib, glGetShaderiv, "glGetShaderiv");
    LOAD_SYM(g_egl.gles_lib, glDeleteShader, "glDeleteShader");
    LOAD_SYM(g_egl.gles_lib, glCreateProgram, "glCreateProgram");
    LOAD_SYM(g_egl.gles_lib, glAttachShader, "glAttachShader");
    LOAD_SYM(g_egl.gles_lib, glBindAttribLocation, "glBindAttribLocation");
    LOAD_SYM(g_egl.gles_lib, glLinkProgram, "glLinkProgram");
    LOAD_SYM(g_egl.gles_lib, glGetProgramiv, "glGetProgramiv");
    LOAD_SYM(g_egl.gles_lib, glDeleteProgram, "glDeleteProgram");
    LOAD_SYM(g_egl.gles_lib, glUseProgram, "glUseProgram");
    LOAD_SYM(g_egl.gles_lib, glGetUniformLocation, "glGetUniformLocation");
    LOAD_SYM(g_egl.gles_lib, glEnableVertexAttribArray, "glEnableVertexAttribArray");
    LOAD_SYM(g_egl.gles_lib, glDisableVertexAttribArray, "glDisableVertexAttribArray");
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

static GLuint build_blit_program(int opaque, GLint *out_uni_tex) {
    static const char *VS =
        "attribute vec2 aPos;\n"
        "attribute vec2 aUv;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  vUv = aUv;\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "}\n";
    /* Opaque variant forces alpha=1.0 (ignores garbage X channel on XRGB8888 / premul over black). */
    static const char *FS_OPAQUE =
        "#extension GL_OES_EGL_image_external : require\n"
        "precision mediump float;\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);\n"
        "}\n";
    /* Alpha-preserving variant for premultiplied wl_subsurface / xdg_popup blending. */
    static const char *FS_ALPHA =
        "#extension GL_OES_EGL_image_external : require\n"
        "precision mediump float;\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  gl_FragColor = texture2D(uTex, vUv);\n"
        "}\n";

    GLuint vs = compile_shader(GL_VERTEX_SHADER, VS);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, opaque ? FS_OPAQUE : FS_ALPHA);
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
    g_egl.glBindAttribLocation(prog, 0, "aPos");
    g_egl.glBindAttribLocation(prog, 1, "aUv");
    g_egl.glLinkProgram(prog);
    g_egl.glDeleteShader(vs);
    g_egl.glDeleteShader(fs);
    GLint ok = 0;
    g_egl.glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        g_egl.glDeleteProgram(prog);
        return 0;
    }
    GLint utex = g_egl.glGetUniformLocation(prog, "uTex");
    if (utex < 0) {
        g_egl.glDeleteProgram(prog);
        return 0;
    }
    if (out_uni_tex) *out_uni_tex = utex;
    return prog;
}

static void sink_clear_img_cache_locked(struct wlgpu_stream_sink *sk) {
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        if (sk->img_cache[i].img != EGL_NO_IMAGE_KHR && sk->dpy != EGL_NO_DISPLAY && g_egl.destroyImageKHR) {
            g_egl.destroyImageKHR(sk->dpy, sk->img_cache[i].img);
        }
        sk->img_cache[i].ahb = NULL;
        sk->img_cache[i].ahb_uid = 0;
        sk->img_cache[i].img = EGL_NO_IMAGE_KHR;
        sk->img_cache[i].last_frame = 0;
    }
}

static void sink_prune_img_cache_locked(struct wlgpu_stream_sink *sk) {
    if (sk->dpy == EGL_NO_DISPLAY || !g_egl.destroyImageKHR) return;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        struct stream_img_entry *e = &sk->img_cache[i];
        if (e->img != EGL_NO_IMAGE_KHR && sk->cache_frame_seq > e->last_frame + STREAM_IMG_PRUNE_AGE) {
            g_egl.destroyImageKHR(sk->dpy, e->img);
            e->ahb = NULL;
            e->ahb_uid = 0;
            e->img = EGL_NO_IMAGE_KHR;
            e->last_frame = 0;
        }
    }
}

static EGLImageKHR sink_get_cached_image_locked(struct wlgpu_stream_sink *sk,
                                                AHardwareBuffer *ahb, uint64_t ahb_uid) {
    if (!ahb || ahb_uid == 0) return EGL_NO_IMAGE_KHR;
    int empty_idx = -1;
    int lru_idx = 0;
    uint64_t lru_frame = UINT64_MAX;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        struct stream_img_entry *e = &sk->img_cache[i];
        if (e->img != EGL_NO_IMAGE_KHR && e->ahb == ahb && e->ahb_uid == ahb_uid) {
            e->last_frame = sk->cache_frame_seq;
            return e->img;
        }
        if (e->img == EGL_NO_IMAGE_KHR && empty_idx < 0) {
            empty_idx = i;
        } else if (e->img != EGL_NO_IMAGE_KHR && e->last_frame < lru_frame) {
            lru_frame = e->last_frame;
            lru_idx = i;
        }
    }

    EGLClientBuffer cbuf = g_egl.getNativeClientBufferANDROID(ahb);
    const EGLint img_attr[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
    EGLImageKHR img = cbuf ? g_egl.createImageKHR(sk->dpy, EGL_NO_CONTEXT,
                                                  EGL_NATIVE_BUFFER_ANDROID, cbuf, img_attr)
                           : EGL_NO_IMAGE_KHR;
    if (img == EGL_NO_IMAGE_KHR) {
        if (!sk->err_logged) {
            sk->err_logged = 1;
            LOGW("wlgpu_stream: eglCreateImageKHR failed (err=0x%x)", g_egl.getError());
        }
        return EGL_NO_IMAGE_KHR;
    }

    int slot = (empty_idx >= 0) ? empty_idx : lru_idx;
    if (sk->img_cache[slot].img != EGL_NO_IMAGE_KHR) {
        g_egl.destroyImageKHR(sk->dpy, sk->img_cache[slot].img);
    }
    sk->img_cache[slot] = (struct stream_img_entry){
        .ahb = ahb,
        .ahb_uid = ahb_uid,
        .img = img,
        .last_frame = sk->cache_frame_seq,
    };
    return img;
}

/* Caller holds g_sink.op_lock (never g_lock). */
static void sink_destroy_egl_locked(struct wlgpu_stream_sink *sk) {
    if (sk->dpy != EGL_NO_DISPLAY) {
        int made = 0;
        if (sk->ctx != EGL_NO_CONTEXT && sk->surf != EGL_NO_SURFACE && g_egl.makeCurrent) {
            made = (g_egl.makeCurrent(sk->dpy, sk->surf, sk->surf, sk->ctx) == EGL_TRUE);
        }
        if (made) {
            if (sk->tex) {
                g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
                g_egl.glDeleteTextures(1, &sk->tex);
                sk->tex = 0;
            }
            if (sk->prog_opaque) {
                g_egl.glDeleteProgram(sk->prog_opaque);
                sk->prog_opaque = 0;
            }
            if (sk->prog_alpha) {
                g_egl.glDeleteProgram(sk->prog_alpha);
                sk->prog_alpha = 0;
            }
            g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        sink_clear_img_cache_locked(sk);
        if (sk->surf != EGL_NO_SURFACE && g_egl.destroySurface) {
            g_egl.destroySurface(sk->dpy, sk->surf);
            sk->surf = EGL_NO_SURFACE;
        }
        if (sk->ctx != EGL_NO_CONTEXT && g_egl.destroyContext) {
            g_egl.destroyContext(sk->dpy, sk->ctx);
            sk->ctx = EGL_NO_CONTEXT;
        }
        /* Never call eglTerminate(EGL_DEFAULT_DISPLAY): Android HWUI shares the default display. */
        sk->dpy = EGL_NO_DISPLAY;
    } else {
        sink_clear_img_cache_locked(sk);
    }
    sk->tex = 0;
    sk->prog_opaque = 0;
    sk->prog_alpha = 0;
    sk->uni_tex_opaque = -1;
    sk->uni_tex_alpha = -1;
    sk->has_native_fence = 0;
    sk->has_dup_fence = 0;
    sk->last_pts_ns = 0;
    sk->err_logged = 0;
    sk->cache_frame_seq = 0;
    sk->enc_w = sk->enc_h = sk->fps = 0;
    if (sk->enc_nw) {
        ANativeWindow_release(sk->enc_nw);
        sk->enc_nw = NULL;
    }
}

int wlgpu_stream_sink_open(ANativeWindow *enc_nw, int32_t width, int32_t height, int32_t fps) {
    if (!enc_nw || width <= 0 || height <= 0 || fps <= 0) return 0;
    if (!ensure_egl_loaded()) return 0;

    pthread_mutex_lock(&g_sink.op_lock);
    __atomic_store_n(&g_sink.open, 0, __ATOMIC_RELEASE);
    wlgpu_stream_set_sink_nw(NULL);
    sink_destroy_egl_locked(&g_sink);

    pthread_mutex_lock(&g_sink.meta_lock);
    memset(&g_sink.meta, 0, sizeof(g_sink.meta));
    pthread_mutex_unlock(&g_sink.meta_lock);

    ANativeWindow_acquire(enc_nw);
    g_sink.enc_nw = enc_nw;
    g_sink.enc_w = width;
    g_sink.enc_h = height;
    g_sink.fps = fps;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) g_sink.img_cache[i].img = EGL_NO_IMAGE_KHR;

    g_sink.dpy = g_egl.getDisplay(EGL_DEFAULT_DISPLAY);
    if (g_sink.dpy == EGL_NO_DISPLAY || !g_egl.initialize(g_sink.dpy, NULL, NULL)) {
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
    if (!g_egl.chooseConfig(g_sink.dpy, cfg_rec, &cfg, 1, &ncfg) || ncfg < 1) {
        if (!g_egl.chooseConfig(g_sink.dpy, cfg_fb, &cfg, 1, &ncfg) || ncfg < 1) {
            LOGW("wlgpu_stream: eglChooseConfig failed (err=0x%x)", g_egl.getError());
            goto fail;
        }
    }

    const EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    g_sink.ctx = g_egl.createContext(g_sink.dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    if (g_sink.ctx == EGL_NO_CONTEXT) {
        LOGW("wlgpu_stream: eglCreateContext failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    g_sink.surf = g_egl.createWindowSurface(g_sink.dpy, cfg, (EGLNativeWindowType)enc_nw, NULL);
    if (g_sink.surf == EGL_NO_SURFACE) {
        LOGW("wlgpu_stream: eglCreateWindowSurface failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    if (!g_egl.makeCurrent(g_sink.dpy, g_sink.surf, g_sink.surf, g_sink.ctx)) {
        LOGW("wlgpu_stream: eglMakeCurrent failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    g_egl.swapInterval(g_sink.dpy, 0);
    g_egl.glDisable(GL_DEPTH_TEST);
    g_egl.glDisable(GL_CULL_FACE);
    g_egl.glDisable(GL_BLEND);
    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_DITHER);

    g_sink.prog_opaque = build_blit_program(1, &g_sink.uni_tex_opaque);
    g_sink.prog_alpha = build_blit_program(0, &g_sink.uni_tex_alpha);
    if (!g_sink.prog_opaque || !g_sink.prog_alpha) {
        LOGW("wlgpu_stream: GLES2 blit shader compile/link failed");
        g_egl.makeCurrent(g_sink.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        goto fail;
    }

    g_egl.glGenTextures(1, &g_sink.tex);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, g_sink.tex);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    const char *exts = g_egl.queryString(g_sink.dpy, EGL_EXTENSIONS);
    int has_nf = has_ext(exts, "EGL_ANDROID_native_fence_sync");
    g_sink.has_native_fence = (has_nf && has_ext(exts, "EGL_KHR_wait_sync") &&
                               g_egl.createSyncKHR && g_egl.destroySyncKHR && g_egl.waitSyncKHR);
    g_sink.has_dup_fence = (has_nf && g_egl.createSyncKHR && g_egl.destroySyncKHR &&
                            g_egl.dupNativeFenceFDANDROID);

    /* Unbind before releasing op_lock so server_loop can bind cleanly on first composite. */
    g_egl.makeCurrent(g_sink.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    __atomic_store_n(&g_sink.dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.force_resubmit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.layout_epoch, 0U, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.next_submit_ns, 0LL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.submitted_count, 0ULL, __ATOMIC_RELEASE);
    wlgpu_stream_set_sink_nw(enc_nw);
    __atomic_store_n(&g_sink.open, 1, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_sink.op_lock);

    LOGI("wlgpu_stream: opened shared atlas sink %dx%d@%dfps (native_fence=%d dup_fence=%d pts=%d)",
         width, height, fps, g_sink.has_native_fence, g_sink.has_dup_fence,
         g_egl.presentationTimeANDROID != NULL);
    return 1;

fail:
    sink_destroy_egl_locked(&g_sink);
    pthread_mutex_unlock(&g_sink.op_lock);
    return 0;
}

void wlgpu_stream_sink_close(void) {
    pthread_mutex_lock(&g_sink.op_lock);
    int was_open = __atomic_exchange_n(&g_sink.open, 0, __ATOMIC_ACQ_REL);
    __atomic_store_n(&g_sink.dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.force_resubmit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.next_submit_ns, 0LL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.submitted_count, 0ULL, __ATOMIC_RELEASE);
    wlgpu_stream_set_sink_nw(NULL);
    pthread_mutex_lock(&g_sink.meta_lock);
    memset(&g_sink.meta, 0, sizeof(g_sink.meta));
    pthread_mutex_unlock(&g_sink.meta_lock);
    sink_destroy_egl_locked(&g_sink);
    pthread_mutex_unlock(&g_sink.op_lock);
    if (was_open) {
        LOGI("wlgpu_stream: closed shared atlas sink");
    }
}

int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps) {
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) {
        if (out_nw) *out_nw = NULL;
        if (out_w) *out_w = 0;
        if (out_h) *out_h = 0;
        if (out_fps) *out_fps = 0;
        return 0;
    }
    if (out_nw) *out_nw = g_sink.enc_nw;
    if (out_w) *out_w = g_sink.enc_w;
    if (out_h) *out_h = g_sink.enc_h;
    if (out_fps) *out_fps = g_sink.fps;
    return 1;
}

void wlgpu_stream_sink_set_layout_epoch(uint32_t epoch) {
    __atomic_store_n(&g_sink.layout_epoch, epoch, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink.force_resubmit, 1, __ATOMIC_RELEASE);
}

int wlgpu_stream_sink_request_resubmit(void) {
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) return 0;
    __atomic_store_n(&g_sink.force_resubmit, 1, __ATOMIC_RELEASE);
    return 1;
}

void wlgpu_stream_sink_mark_dirty(void) {
    if (__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) {
        __atomic_store_n(&g_sink.dirty, 1, __ATOMIC_RELEASE);
    }
}

uint64_t wlgpu_stream_sink_submitted_count(void) {
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) return 0ULL;
    return __atomic_load_n(&g_sink.submitted_count, __ATOMIC_ACQUIRE);
}

int wlgpu_stream_sink_lookup_meta(int64_t pts_us, uint32_t *out_epoch, int64_t *out_submit_mono_us) {
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) return 0;
    pthread_mutex_lock(&g_sink.meta_lock);
    int hit = wlgpu_stream_meta_lookup(&g_sink.meta, pts_us, out_epoch, out_submit_mono_us);
    pthread_mutex_unlock(&g_sink.meta_lock);
    return hit;
}

int wlgpu_stream_sink_poll_timeout_ms(int64_t now_ns) {
    int open = __atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE);
    int dirty = __atomic_load_n(&g_sink.dirty, __ATOMIC_ACQUIRE);
    int forced = __atomic_load_n(&g_sink.force_resubmit, __ATOMIC_ACQUIRE);
    int64_t next_ns = __atomic_load_n(&g_sink.next_submit_ns, __ATOMIC_ACQUIRE);
    return wlgpu_stream_pace_poll_ms(open, dirty, forced, next_ns, now_ns);
}

int wlgpu_stream_sink_take_due(int64_t now_ns, uint32_t *out_epoch, int *out_was_forced) {
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE)) return 0;
    int dirty = __atomic_load_n(&g_sink.dirty, __ATOMIC_ACQUIRE);
    int forced = __atomic_load_n(&g_sink.force_resubmit, __ATOMIC_ACQUIRE);
    if (!dirty && !forced) return 0;
    int64_t next_ns = __atomic_load_n(&g_sink.next_submit_ns, __ATOMIC_ACQUIRE);
    if (next_ns > 0 && now_ns < next_ns) return 0;

    /* Consume flags BEFORE Phase 1 so concurrent resubmit/dirty during Phase 2 is never lost. */
    int got_d = __atomic_exchange_n(&g_sink.dirty, 0, __ATOMIC_ACQ_REL);
    int got_f = __atomic_exchange_n(&g_sink.force_resubmit, 0, __ATOMIC_ACQ_REL);
    if (!got_d && !got_f) return 0;

    if (out_epoch) *out_epoch = __atomic_load_n(&g_sink.layout_epoch, __ATOMIC_ACQUIRE);
    if (out_was_forced) *out_was_forced = got_f ? 1 : 0;
    return 1;
}

struct layer_snap {
    int valid;
    int drawn;
    int slot_idx;
    AHardwareBuffer *ahb;
    uint64_t ahb_uid;
    uint32_t w, h;
    ARect sr;
    int slot_opaque;
    int acq_fd;
};

int wlgpu_stream_sink_composite(const struct wlgpu_stream_layer *layers, int nlayers,
                                uint32_t layout_epoch, int force_resubmit, int64_t now_ns) {
    if (nlayers < 0) nlayers = 0;
    if (nlayers > WLGPU_STREAM_MAX_LAYERS) nlayers = WLGPU_STREAM_MAX_LAYERS;

    struct layer_snap snaps[WLGPU_STREAM_MAX_LAYERS];
    memset(snaps, 0, sizeof(snaps));
    for (int i = 0; i < nlayers; i++) snaps[i].acq_fd = -1;

    pthread_mutex_lock(&g_sink.op_lock);
    if (!__atomic_load_n(&g_sink.open, __ATOMIC_ACQUIRE) || g_sink.dpy == EGL_NO_DISPLAY) {
        pthread_mutex_unlock(&g_sink.op_lock);
        return 0;
    }

    int nready = 0;
    for (int i = 0; i < nlayers; i++) {
        struct wlgpu_win *gw = layers[i].gw;
        if (!gw) continue;
        pthread_mutex_lock(&gw->lock);
        if (!gw->destroyed && gw->last_slot >= 0 && gw->last_slot < GPU_SLOTS) {
            struct gpu_slot *s = &gw->slots[gw->last_slot];
            if (s->ahb && s->w > 0 && s->h > 0) {
                AHardwareBuffer_acquire(s->ahb);
                snaps[i].valid = 1;
                snaps[i].slot_idx = gw->last_slot;
                snaps[i].ahb = s->ahb;
                snaps[i].ahb_uid = s->ahb_uid;
                snaps[i].w = s->w;
                snaps[i].h = s->h;
                snaps[i].sr = gw->last_sr;
                snaps[i].slot_opaque = gw->last_opaque;
                snaps[i].acq_fd = s->stream_acq_fd;
                s->stream_acq_fd = -1;
                nready++;
            }
        }
        pthread_mutex_unlock(&gw->lock);
    }

    uint64_t submitted = __atomic_load_n(&g_sink.submitted_count, __ATOMIC_ACQUIRE);
    if (nready == 0 && (submitted == 0ULL || !force_resubmit)) {
        pthread_mutex_unlock(&g_sink.op_lock);
        return 0;
    }

    int64_t prev_next = __atomic_load_n(&g_sink.next_submit_ns, __ATOMIC_ACQUIRE);
    int64_t next_ns = wlgpu_stream_pace_next_ns(prev_next, now_ns, g_sink.fps);
    __atomic_store_n(&g_sink.next_submit_ns, next_ns, __ATOMIC_RELEASE);

    int ok = 0;
    int rel_fd = -1;
    int ndrawn = 0;
    int64_t pts_us = 0;
    int64_t submit_mono_us = 0;

    if (!g_egl.makeCurrent(g_sink.dpy, g_sink.surf, g_sink.surf, g_sink.ctx)) {
        if (!g_sink.err_logged) {
            g_sink.err_logged = 1;
            LOGW("wlgpu_stream: eglMakeCurrent failed on composite (err=0x%x)", g_egl.getError());
        }
        goto cleanup;
    }

    /* Full-canvas black clear: Android BufferQueue does not preserve prior frames. */
    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_BLEND);
    g_egl.glViewport(0, 0, g_sink.enc_w, g_sink.enc_h);
    g_egl.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    g_egl.glClear(GL_COLOR_BUFFER_BIT);

    if (nready > 0) {
        g_sink.cache_frame_seq++;
        g_egl.glEnable(GL_SCISSOR_TEST);
        g_egl.glActiveTexture(GL_TEXTURE0);
        g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, g_sink.tex);
        g_egl.glEnableVertexAttribArray(0);
        g_egl.glEnableVertexAttribArray(1);

        for (int i = 0; i < nlayers; i++) {
            if (!snaps[i].valid) continue;
            const struct wlgpu_stream_layer *L = &layers[i];
            int32_t sc_x, sc_y, sc_w, sc_h, vp_x, vp_y, vp_w, vp_h;
            if (!wlgpu_stream_calc_gl_rects(g_sink.enc_w, g_sink.enc_h,
                                            L->tile_x, L->tile_y, L->tile_w, L->tile_h,
                                            L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                                            &sc_x, &sc_y, &sc_w, &sc_h,
                                            &vp_x, &vp_y, &vp_w, &vp_h)) {
                continue;
            }

            /* Synchronize Vulkan blit completion on GPU via native fence when available. */
            if (snaps[i].acq_fd >= 0) {
                if (g_sink.has_native_fence) {
                    EGLint sync_attr[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, snaps[i].acq_fd, EGL_NONE };
                    EGLSyncKHR sync = g_egl.createSyncKHR(g_sink.dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, sync_attr);
                    if (sync != EGL_NO_SYNC_KHR) {
                        snaps[i].acq_fd = -1; /* EGL took ownership */
                        if (g_egl.waitSyncKHR(g_sink.dpy, sync, 0) != EGL_TRUE && g_egl.clientWaitSyncKHR) {
                            g_egl.clientWaitSyncKHR(g_sink.dpy, sync, 0, 200000000ULL);
                        }
                        g_egl.destroySyncKHR(g_sink.dpy, sync);
                    } else {
                        wait_sync_fd(snaps[i].acq_fd, 200);
                        close_fd_p(&snaps[i].acq_fd);
                    }
                } else {
                    wait_sync_fd(snaps[i].acq_fd, 200);
                    close_fd_p(&snaps[i].acq_fd);
                }
            }

            EGLImageKHR img = sink_get_cached_image_locked(&g_sink, snaps[i].ahb, snaps[i].ahb_uid);
            if (img == EGL_NO_IMAGE_KHR) continue;

            int use_opaque = (L->opaque || snaps[i].slot_opaque);
            if (use_opaque) {
                g_egl.glDisable(GL_BLEND);
                g_egl.glUseProgram(g_sink.prog_opaque);
                g_egl.glUniform1i(g_sink.uni_tex_opaque, 0);
            } else {
                g_egl.glEnable(GL_BLEND);
                g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                g_egl.glUseProgram(g_sink.prog_alpha);
                g_egl.glUniform1i(g_sink.uni_tex_alpha, 0);
            }

            float aw = snaps[i].w > 0 ? (float)snaps[i].w : 1.0f;
            float ah = snaps[i].h > 0 ? (float)snaps[i].h : 1.0f;
            float u0 = (float)snaps[i].sr.left / aw;
            float v0 = (float)snaps[i].sr.top / ah;
            float u1 = (float)snaps[i].sr.right / aw;
            float v1 = (float)snaps[i].sr.bottom / ah;
            if (u1 <= u0) { u0 = 0.0f; u1 = 1.0f; }
            if (v1 <= v0) { v0 = 0.0f; v1 = 1.0f; }

            /* AHB row 0 (top) maps to UV v=0; EGL window surface NDC y=+1 is top of video frame. */
            const float verts[16] = {
                -1.0f, -1.0f, u0, v1,
                 1.0f, -1.0f, u1, v1,
                -1.0f,  1.0f, u0, v0,
                 1.0f,  1.0f, u1, v0,
            };

            g_egl.glScissor(sc_x, sc_y, sc_w, sc_h);
            g_egl.glViewport(vp_x, vp_y, vp_w, vp_h);
            g_egl.glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, img);
            g_egl.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &verts[0]);
            g_egl.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &verts[2]);
            g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            snaps[i].drawn = 1;
            ndrawn++;
        }

        g_egl.glDisableVertexAttribArray(0);
        g_egl.glDisableVertexAttribArray(1);
        g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
        g_egl.glDisable(GL_SCISSOR_TEST);
        g_egl.glDisable(GL_BLEND);

        /* Export one GPU release fence covering all layers drawn in this pass. */
        if (ndrawn > 0) {
            if (g_sink.has_dup_fence) {
                EGLSyncKHR rsync = g_egl.createSyncKHR(g_sink.dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
                if (rsync != EGL_NO_SYNC_KHR) {
                    g_egl.glFlush();
                    int fd = g_egl.dupNativeFenceFDANDROID(g_sink.dpy, rsync);
                    g_egl.destroySyncKHR(g_sink.dpy, rsync);
                    if (fd >= 0) rel_fd = fd;
                }
            } else {
                g_egl.glFinish();
            }
        }
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t mono_ns = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    submit_mono_us = mono_ns / 1000LL;
    pts_us = submit_mono_us;
    if (pts_us * 1000LL <= g_sink.last_pts_ns) {
        pts_us = (g_sink.last_pts_ns / 1000LL) + 1LL;
    }
    int64_t pts_ns = pts_us * 1000LL;
    g_sink.last_pts_ns = pts_ns;

    if (g_egl.presentationTimeANDROID) {
        g_egl.presentationTimeANDROID(g_sink.dpy, g_sink.surf, (EGLnsecsANDROID)pts_ns);
    }
    ok = (g_egl.swapBuffers(g_sink.dpy, g_sink.surf) == EGL_TRUE);
    if (!ok && !g_sink.err_logged) {
        g_sink.err_logged = 1;
        LOGW("wlgpu_stream: eglSwapBuffers failed (err=0x%x)", g_egl.getError());
    }

    sink_prune_img_cache_locked(&g_sink);
    g_egl.makeCurrent(g_sink.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    if (ok) {
        pthread_mutex_lock(&g_sink.meta_lock);
        wlgpu_stream_meta_record(&g_sink.meta, pts_us, layout_epoch, submit_mono_us);
        pthread_mutex_unlock(&g_sink.meta_lock);
        __atomic_fetch_add(&g_sink.submitted_count, 1ULL, __ATOMIC_RELEASE);
    }

cleanup:
    {
        int do_wake = 0;
        int rem_drawn = ndrawn;
        for (int i = 0; i < nlayers; i++) {
            close_fd_p(&snaps[i].acq_fd);
            if (!snaps[i].valid) continue;
            struct wlgpu_win *gw = layers[i].gw;
            if (gw && (snaps[i].drawn || ok)) {
                int layer_rel = -1;
                if (snaps[i].drawn && rel_fd >= 0) {
                    if (rem_drawn > 1) {
                        layer_rel = fcntl(rel_fd, F_DUPFD_CLOEXEC, 0);
                    } else {
                        layer_rel = rel_fd;
                        rel_fd = -1;
                    }
                    rem_drawn--;
                }
                pthread_mutex_lock(&gw->lock);
                if (!gw->destroyed && snaps[i].slot_idx >= 0 && snaps[i].slot_idx < GPU_SLOTS) {
                    struct gpu_slot *s = &gw->slots[snaps[i].slot_idx];
                    if (s->ahb == snaps[i].ahb && s->ahb_uid == snaps[i].ahb_uid && layer_rel >= 0) {
                        close_fd_p(&s->sf_rel_fd);
                        s->sf_rel_fd = layer_rel;
                        layer_rel = -1;
                    }
                    if (ok) {
                        gw->tx_done_us = (uint64_t)pts_us;
                        gw->tx_done_seq++;
                        if (gw->want_wake) { gw->want_wake = 0; do_wake = 1; }
                        if (gw->ext_wake) { gw->ext_wake = 0; do_wake = 1; }
                    }
                }
                pthread_mutex_unlock(&gw->lock);
                close_fd_p(&layer_rel);
            }
            if (snaps[i].ahb) {
                AHardwareBuffer_release(snaps[i].ahb);
                snaps[i].ahb = NULL;
            }
        }
        close_fd_p(&rel_fd);
        pthread_mutex_unlock(&g_sink.op_lock);
        if (do_wake) {
            void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
            if (cb) cb();
        }
    }
    return ok ? 1 : 0;
}
