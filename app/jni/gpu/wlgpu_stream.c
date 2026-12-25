/*
 * Shared multi-window AHardwareBuffer -> EGL/GLES2 compositor sink supporting:
 *   1) WLGPU_SINK_MODE_ATLAS   — Aquicast v1.3 4-window encoder atlas (server_loop driven)
 *   2) WLGPU_SINK_MODE_DESKTOP — Stage 1A dumb GLES2 desktop compositor (up to 16 windows,
 *      128 input SPI layers / 192 expanded layers, SDF rounded rects/gradients/borders,
 *      analytic hollow/solid drop shadows, 64-slot / 32 MiB RGBA8888 overlay texture pool,
 *      dedicated wl-comp thread with 0 Hz idle sleep, and 3-layer anti-ANR bounded close
 *      backed by a singleton wl-sink-reaper thread).
 *
 * Zero-tax when off: libEGL.so and libGLESv2.so are loaded ONLY via dlopen()
 * inside wlgpu_stream_sink_open_ex(). Never linked at build time (zero DT_NEEDED).
 *
 * Lock hierarchy (strictly acyclic per D2 §2.2):
 *   L0 g_lifecycle_lock -> L1 g_stream_ctl_lock -> (L2 ctx->op_lock || L3 g_lock) -> L6 leaf locks
 *   (g_active_ctx_mu, ctx->sched_lock, ctx->overlay_lock, ctx->cursor_lock, ctx->meta_lock, gw->lock).
 */
#define WLGPU_NO_VULKAN
#include "wlgpu_priv.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <sys/prctl.h>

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
#define STREAM_SYNC_TIMEOUT_NS 100000000ULL /* Hard cap <= 100 ms; NEVER EGL_FOREVER_KHR */
#define STREAM_SYNC_TIMEOUT_MS 100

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
    void (*glUniform1f)(GLint, GLfloat);
    void (*glUniform2f)(GLint, GLfloat, GLfloat);
    void (*glUniform4f)(GLint, GLfloat, GLfloat, GLfloat, GLfloat);
    void (*glActiveTexture)(GLenum);
    void (*glGenTextures)(GLsizei, GLuint *);
    void (*glDeleteTextures)(GLsizei, const GLuint *);
    void (*glBindTexture)(GLenum, GLuint);
    void (*glTexParameteri)(GLenum, GLenum, GLint);
    void (*glTexImage2D)(GLenum, GLint, GLint, GLsizei, GLsizei, GLint, GLenum, GLenum, const void *);
    void (*glTexSubImage2D)(GLenum, GLint, GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, const void *);
    void (*glPixelStorei)(GLenum, GLint);
    GLenum (*glGetError)(void);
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
    GLuint tex;
    uint64_t last_frame;
};

struct desktop_overlay_slot {
    int allocated;
    int32_t width, height;
    uint8_t *cpu_rgba;
    size_t cpu_bytes;
    int dirty_full;
    int dirty_sub;
    int32_t dx0, dy0, dx1, dy1;
    int pending_delete;
    /* GL thread only (guarded by op_lock) */
    GLuint gl_tex;
    int32_t gl_w, gl_h;
};

struct desk_prog_solid {
    GLuint prog;
    GLint u_half_size, u_radius, u_border_width, u_grad_horiz, u_alpha;
    GLint u_color0, u_color1, u_border_color;
};

struct desk_prog_win {
    GLuint prog;
    GLint u_tex, u_half_size, u_radii, u_border_width, u_alpha;
    GLint u_force_opaque, u_premult, u_border_color;
};

struct desk_prog_overlay {
    GLuint prog;
    GLint u_tex, u_half_size, u_radius, u_alpha;
    GLint u_force_opaque, u_premult, u_tint;
};

struct desk_prog_shadow {
    GLuint prog;
    GLint u_half_size, u_radius, u_sigma, u_alpha, u_color;
};

struct wlgpu_sink_ctx {
    int refcnt; /* atomic */
    int mode;
    pthread_mutex_t op_lock;      /* L2 */
    pthread_mutex_t meta_lock;    /* L6 leaf */
    pthread_mutex_t sched_lock;   /* L6 leaf */
    pthread_cond_t  comp_cv;
    pthread_cond_t  comp_done_cv;
    pthread_mutex_t overlay_lock; /* L6 leaf */
    pthread_mutex_t cursor_lock;  /* L6 leaf */

    int open;                     /* atomic */
    int dirty;                    /* atomic */
    int content_dirty;            /* atomic: desktop client AHB/tree updated since last composite */
    int force_resubmit;           /* atomic */
    uint32_t layout_epoch;        /* atomic */
    int64_t next_submit_ns;       /* atomic */
    uint64_t submitted_count;     /* atomic */

    void *host_ref;
    void (*retire_host_ref)(void *);
    wlgpu_desktop_expand_fn expand_fn;
    void *expand_user;

    /* Desktop wl-comp scheduling (under sched_lock) */
    pthread_t comp_thread;
    int comp_started;
    int comp_stop;
    int comp_done;
    int comp_paused;
    int resize_pending;
    int32_t pending_w, pending_h;
    int has_scene;
    int scene_dirty;
    uint32_t scene_epoch;
    uint32_t scene_clear_argb;
    int scene_ncmds;
    int32_t scene_ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   scene_floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];

    /* Desktop 64-slot overlay pool (CPU staging under overlay_lock, GL tex under op_lock) */
    struct desktop_overlay_slot overlays[WLGPU_OVERLAY_MAX_SLOTS];
    size_t overlay_total_bytes;

    /* Optional soft-cursor fallback (under cursor_lock; NEVER wakes comp_cv) */
    int soft_cur_vis;
    int soft_cur_dirty;
    float soft_cur_x, soft_cur_y;
    int32_t soft_cur_hx, soft_cur_hy;
    uint32_t soft_cur_w, soft_cur_h;
    uint32_t *soft_cur_rgba;
    GLuint soft_cur_tex;
    uint32_t soft_cur_tex_w, soft_cur_tex_h;

    /* EGL / GLES2 state (under op_lock / wl-comp) */
    ANativeWindow *enc_nw;
    int32_t enc_w, enc_h, fps;
    EGLDisplay dpy;
    EGLConfig  cfg;
    EGLContext ctx;
    EGLSurface surf;
    int has_native_fence;
    int has_dup_fence;
    int64_t last_pts_ns;
    int err_logged;
    uint64_t cache_frame_seq;
    struct stream_img_entry img_cache[STREAM_IMG_CACHE_CAP];
    struct wlgpu_stream_meta_ring meta;

    GLuint prog_opaque;
    GLint  uni_tex_opaque;
    GLuint prog_alpha;
    GLint  uni_tex_alpha;
    GLuint tex;

    struct desk_prog_solid   p_solid;
    struct desk_prog_win     p_win;
    struct desk_prog_overlay p_overlay;
    struct desk_prog_shadow  p_shadow;

    /* Intrusive link for wl-sink-reaper queue */
    struct wlgpu_sink_ctx *reap_next;
};

static pthread_mutex_t g_active_ctx_mu = PTHREAD_MUTEX_INITIALIZER;
static struct wlgpu_sink_ctx *g_active_ctx = NULL;

static pthread_mutex_t g_reaper_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_reaper_cv = PTHREAD_COND_INITIALIZER;
static struct wlgpu_sink_ctx *g_reaper_head = NULL;
static struct wlgpu_sink_ctx *g_reaper_tail = NULL;
static int g_reaper_started = 0;

static struct wlgpu_sink_ctx *sink_ctx_acquire_active(void) {
    pthread_mutex_lock(&g_active_ctx_mu);
    struct wlgpu_sink_ctx *ctx = g_active_ctx;
    if (ctx) __atomic_add_fetch(&ctx->refcnt, 1, __ATOMIC_ACQ_REL);
    pthread_mutex_unlock(&g_active_ctx_mu);
    return ctx;
}

static void sink_ctx_unref(struct wlgpu_sink_ctx *ctx) {
    if (!ctx) return;
    if (__atomic_sub_fetch(&ctx->refcnt, 1, __ATOMIC_ACQ_REL) != 0) return;
    for (int i = 0; i < WLGPU_OVERLAY_MAX_SLOTS; i++) {
        free(ctx->overlays[i].cpu_rgba);
        ctx->overlays[i].cpu_rgba = NULL;
    }
    free(ctx->soft_cur_rgba);
    ctx->soft_cur_rgba = NULL;
    if (ctx->enc_nw) {
        ANativeWindow_release(ctx->enc_nw);
        ctx->enc_nw = NULL;
    }
    pthread_mutex_destroy(&ctx->cursor_lock);
    pthread_mutex_destroy(&ctx->overlay_lock);
    pthread_cond_destroy(&ctx->comp_done_cv);
    pthread_cond_destroy(&ctx->comp_cv);
    pthread_mutex_destroy(&ctx->sched_lock);
    pthread_mutex_destroy(&ctx->meta_lock);
    pthread_mutex_destroy(&ctx->op_lock);
    free(ctx);
}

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
    LOAD_SYM(g_egl.gles_lib, glUniform1f, "glUniform1f");
    LOAD_SYM(g_egl.gles_lib, glUniform2f, "glUniform2f");
    LOAD_SYM(g_egl.gles_lib, glUniform4f, "glUniform4f");
    LOAD_SYM(g_egl.gles_lib, glActiveTexture, "glActiveTexture");
    LOAD_SYM(g_egl.gles_lib, glGenTextures, "glGenTextures");
    LOAD_SYM(g_egl.gles_lib, glDeleteTextures, "glDeleteTextures");
    LOAD_SYM(g_egl.gles_lib, glBindTexture, "glBindTexture");
    LOAD_SYM(g_egl.gles_lib, glTexParameteri, "glTexParameteri");
    LOAD_SYM(g_egl.gles_lib, glTexImage2D, "glTexImage2D");
    LOAD_SYM(g_egl.gles_lib, glTexSubImage2D, "glTexSubImage2D");
    LOAD_SYM(g_egl.gles_lib, glPixelStorei, "glPixelStorei");
    LOAD_SYM(g_egl.gles_lib, glGetError, "glGetError");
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

static GLuint link_program_attribs(const char *vs_src, const char *fs_src,
                                   const char *a0, const char *a1, const char *a2) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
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
    if (a0) g_egl.glBindAttribLocation(prog, 0, a0);
    if (a1) g_egl.glBindAttribLocation(prog, 1, a1);
    if (a2) g_egl.glBindAttribLocation(prog, 2, a2);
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

static GLuint build_blit_program(int opaque, GLint *out_uni_tex) {
    static const char *VS =
        "attribute vec2 aPos;\n"
        "attribute vec2 aUv;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  vUv = aUv;\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "}\n";
    static const char *FS_OPAQUE =
        "#extension GL_OES_EGL_image_external : require\n"
        "precision mediump float;\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);\n"
        "}\n";
    static const char *FS_ALPHA =
        "#extension GL_OES_EGL_image_external : require\n"
        "precision mediump float;\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "void main() {\n"
        "  gl_FragColor = texture2D(uTex, vUv);\n"
        "}\n";

    GLuint prog = link_program_attribs(VS, opaque ? FS_OPAQUE : FS_ALPHA, "aPos", "aUv", NULL);
    if (!prog) return 0;
    GLint utex = g_egl.glGetUniformLocation(prog, "uTex");
    if (utex < 0) {
        g_egl.glDeleteProgram(prog);
        return 0;
    }
    if (out_uni_tex) *out_uni_tex = utex;
    return prog;
}

static int build_desktop_programs_locked(struct wlgpu_sink_ctx *sk) {
    static const char *VS_QUAD =
        "attribute vec2 aPos;\n"
        "attribute vec2 aUv;\n"
        "attribute vec2 aLocal;\n"
        "varying vec2 vUv;\n"
        "varying vec2 vLocal;\n"
        "void main() {\n"
        "  vUv = aUv;\n"
        "  vLocal = aLocal;\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "}\n";

    static const char *FS_SOLID =
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
        "precision highp float;\n"
        "#else\n"
        "precision mediump float;\n"
        "#endif\n"
        "varying vec2 vUv;\n"
        "varying vec2 vLocal;\n"
        "uniform vec2 uHalfSize;\n"
        "uniform float uRadius;\n"
        "uniform float uBorderWidth;\n"
        "uniform float uGradHoriz;\n"
        "uniform float uAlpha;\n"
        "uniform vec4 uColor0;\n"
        "uniform vec4 uColor1;\n"
        "uniform vec4 uBorderColor;\n"
        "float sdRoundBox(vec2 p, vec2 b, float r) {\n"
        "  vec2 q = abs(p) - b + vec2(r);\n"
        "  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n"
        "}\n"
        "void main() {\n"
        "  float r = min(uRadius, min(uHalfSize.x, uHalfSize.y));\n"
        "  float d = sdRoundBox(vLocal, uHalfSize, r);\n"
        "  float outerCov = clamp(0.5 - d, 0.0, 1.0);\n"
        "  if (outerCov <= 0.001) discard;\n"
        "  float t = mix(vUv.y, vUv.x, uGradHoriz);\n"
        "  vec4 fill = mix(uColor0, uColor1, clamp(t, 0.0, 1.0));\n"
        "  if (uBorderWidth > 0.001) {\n"
        "    float innerMask = clamp(0.5 - (d + uBorderWidth), 0.0, 1.0);\n"
        "    float bf = 1.0 - innerMask;\n"
        "    vec3 fRgb = fill.rgb * fill.a;\n"
        "    vec3 bRgb = uBorderColor.rgb * uBorderColor.a;\n"
        "    vec3 outRgb = mix(fRgb, bRgb, bf);\n"
        "    float outA = mix(fill.a, uBorderColor.a, bf);\n"
        "    gl_FragColor = vec4(outRgb, outA) * (outerCov * uAlpha);\n"
        "  } else {\n"
        "    float a = fill.a * outerCov * uAlpha;\n"
        "    gl_FragColor = vec4(fill.rgb * a, a);\n"
        "  }\n"
        "}\n";

    static const char *FS_WIN =
        "#extension GL_OES_EGL_image_external : require\n"
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
        "precision highp float;\n"
        "#else\n"
        "precision mediump float;\n"
        "#endif\n"
        "uniform samplerExternalOES uTex;\n"
        "varying vec2 vUv;\n"
        "varying vec2 vLocal;\n"
        "uniform vec2 uHalfSize;\n"
        "uniform vec2 uRadii;\n"
        "uniform float uBorderWidth;\n"
        "uniform float uAlpha;\n"
        "uniform float uForceOpaque;\n"
        "uniform float uPremult;\n"
        "uniform vec4 uBorderColor;\n"
        "float sdRoundBox(vec2 p, vec2 b, float r) {\n"
        "  vec2 q = abs(p) - b + vec2(r);\n"
        "  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n"
        "}\n"
        "void main() {\n"
        "  float outerCov = 1.0;\n"
        "  float d = -1000.0;\n"
        "  float maxR = max(uRadii.x, uRadii.y);\n"
        "  if (maxR > 0.001 || uBorderWidth > 0.001) {\n"
        "    float rawR = (vLocal.y < 0.0) ? uRadii.x : uRadii.y;\n"
        "    float r = min(rawR, min(uHalfSize.x, uHalfSize.y));\n"
        "    d = sdRoundBox(vLocal, uHalfSize, r);\n"
        "    outerCov = clamp(0.5 - d, 0.0, 1.0);\n"
        "    if (outerCov <= 0.001) discard;\n"
        "  }\n"
        "  vec4 s = texture2D(uTex, vUv);\n"
        "  float srcA = mix(s.a, 1.0, uForceOpaque);\n"
        "  vec3 srcRgb = mix(s.rgb * srcA, s.rgb, max(uPremult, uForceOpaque));\n"
        "  vec4 baseCol = vec4(srcRgb, srcA);\n"
        "  if (uBorderWidth > 0.001) {\n"
        "    float innerMask = clamp(0.5 - (d + uBorderWidth), 0.0, 1.0);\n"
        "    float bf = 1.0 - innerMask;\n"
        "    vec4 bCol = vec4(uBorderColor.rgb * uBorderColor.a, uBorderColor.a);\n"
        "    vec4 over = bCol + baseCol * (1.0 - bCol.a);\n"
        "    baseCol = mix(baseCol, over, bf);\n"
        "  }\n"
        "  gl_FragColor = baseCol * (outerCov * uAlpha);\n"
        "}\n";

    static const char *FS_OVERLAY =
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
        "precision highp float;\n"
        "#else\n"
        "precision mediump float;\n"
        "#endif\n"
        "uniform sampler2D uTex;\n"
        "varying vec2 vUv;\n"
        "varying vec2 vLocal;\n"
        "uniform vec2 uHalfSize;\n"
        "uniform float uRadius;\n"
        "uniform float uAlpha;\n"
        "uniform float uForceOpaque;\n"
        "uniform float uPremult;\n"
        "uniform vec4 uTint;\n"
        "float sdRoundBox(vec2 p, vec2 b, float r) {\n"
        "  vec2 q = abs(p) - b + vec2(r);\n"
        "  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n"
        "}\n"
        "void main() {\n"
        "  float outerCov = 1.0;\n"
        "  if (uRadius > 0.001) {\n"
        "    float r = min(uRadius, min(uHalfSize.x, uHalfSize.y));\n"
        "    float d = sdRoundBox(vLocal, uHalfSize, r);\n"
        "    outerCov = clamp(0.5 - d, 0.0, 1.0);\n"
        "    if (outerCov <= 0.001) discard;\n"
        "  }\n"
        "  vec4 s = texture2D(uTex, vUv);\n"
        "  float srcA = mix(s.a, 1.0, uForceOpaque);\n"
        "  vec3 srcRgb = mix(s.rgb * srcA, s.rgb, max(uPremult, uForceOpaque));\n"
        "  gl_FragColor = vec4(srcRgb * uTint.rgb, srcA) * (uTint.a * outerCov * uAlpha);\n"
        "}\n";

    static const char *VS_SHADOW =
        "attribute vec2 aPos;\n"
        "attribute vec2 aLocal;\n"
        "varying vec2 vLocal;\n"
        "void main() {\n"
        "  vLocal = aLocal;\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "}\n";

    static const char *FS_SHADOW =
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
        "precision highp float;\n"
        "#else\n"
        "precision mediump float;\n"
        "#endif\n"
        "varying vec2 vLocal;\n"
        "uniform vec2 uHalfSize;\n"
        "uniform float uRadius;\n"
        "uniform float uSigma;\n"
        "uniform float uAlpha;\n"
        "uniform vec4 uColor;\n"
        "float erfApprox(float x) {\n"
        "  float s = sign(x);\n"
        "  float a = abs(x);\n"
        "  float y = 1.0 + (0.278393 + (0.230389 + 0.078108 * (a * a)) * a) * a;\n"
        "  y = y * y;\n"
        "  return s - s / (y * y);\n"
        "}\n"
        "float sdRoundBox(vec2 p, vec2 b, float r) {\n"
        "  vec2 q = abs(p) - b + vec2(r);\n"
        "  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n"
        "}\n"
        "void main() {\n"
        "  float sig = max(uSigma, 0.5);\n"
        "  float r = min(uRadius, min(uHalfSize.x, uHalfSize.y));\n"
        "  float d = sdRoundBox(vLocal, uHalfSize, r);\n"
        "  float k = 0.5 * (1.0 - erfApprox(d / (1.41421356 * sig)));\n"
        "  float a = uColor.a * uAlpha * clamp(k, 0.0, 1.0);\n"
        "  if (a <= 0.001) discard;\n"
        "  gl_FragColor = vec4(uColor.rgb * a, a);\n"
        "}\n";

    sk->p_solid.prog = link_program_attribs(VS_QUAD, FS_SOLID, "aPos", "aUv", "aLocal");
    sk->p_win.prog = link_program_attribs(VS_QUAD, FS_WIN, "aPos", "aUv", "aLocal");
    sk->p_overlay.prog = link_program_attribs(VS_QUAD, FS_OVERLAY, "aPos", "aUv", "aLocal");
    sk->p_shadow.prog = link_program_attribs(VS_SHADOW, FS_SHADOW, "aPos", "aLocal", NULL);
    if (!sk->p_solid.prog || !sk->p_win.prog || !sk->p_overlay.prog || !sk->p_shadow.prog) {
        return 0;
    }

    sk->p_solid.u_half_size    = g_egl.glGetUniformLocation(sk->p_solid.prog, "uHalfSize");
    sk->p_solid.u_radius       = g_egl.glGetUniformLocation(sk->p_solid.prog, "uRadius");
    sk->p_solid.u_border_width = g_egl.glGetUniformLocation(sk->p_solid.prog, "uBorderWidth");
    sk->p_solid.u_grad_horiz   = g_egl.glGetUniformLocation(sk->p_solid.prog, "uGradHoriz");
    sk->p_solid.u_alpha        = g_egl.glGetUniformLocation(sk->p_solid.prog, "uAlpha");
    sk->p_solid.u_color0       = g_egl.glGetUniformLocation(sk->p_solid.prog, "uColor0");
    sk->p_solid.u_color1       = g_egl.glGetUniformLocation(sk->p_solid.prog, "uColor1");
    sk->p_solid.u_border_color = g_egl.glGetUniformLocation(sk->p_solid.prog, "uBorderColor");

    sk->p_win.u_tex          = g_egl.glGetUniformLocation(sk->p_win.prog, "uTex");
    sk->p_win.u_half_size    = g_egl.glGetUniformLocation(sk->p_win.prog, "uHalfSize");
    sk->p_win.u_radii        = g_egl.glGetUniformLocation(sk->p_win.prog, "uRadii");
    sk->p_win.u_border_width = g_egl.glGetUniformLocation(sk->p_win.prog, "uBorderWidth");
    sk->p_win.u_alpha        = g_egl.glGetUniformLocation(sk->p_win.prog, "uAlpha");
    sk->p_win.u_force_opaque = g_egl.glGetUniformLocation(sk->p_win.prog, "uForceOpaque");
    sk->p_win.u_premult      = g_egl.glGetUniformLocation(sk->p_win.prog, "uPremult");
    sk->p_win.u_border_color = g_egl.glGetUniformLocation(sk->p_win.prog, "uBorderColor");

    sk->p_overlay.u_tex          = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uTex");
    sk->p_overlay.u_half_size    = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uHalfSize");
    sk->p_overlay.u_radius       = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uRadius");
    sk->p_overlay.u_alpha        = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uAlpha");
    sk->p_overlay.u_force_opaque = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uForceOpaque");
    sk->p_overlay.u_premult      = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uPremult");
    sk->p_overlay.u_tint         = g_egl.glGetUniformLocation(sk->p_overlay.prog, "uTint");

    sk->p_shadow.u_half_size = g_egl.glGetUniformLocation(sk->p_shadow.prog, "uHalfSize");
    sk->p_shadow.u_radius    = g_egl.glGetUniformLocation(sk->p_shadow.prog, "uRadius");
    sk->p_shadow.u_sigma     = g_egl.glGetUniformLocation(sk->p_shadow.prog, "uSigma");
    sk->p_shadow.u_alpha     = g_egl.glGetUniformLocation(sk->p_shadow.prog, "uAlpha");
    sk->p_shadow.u_color     = g_egl.glGetUniformLocation(sk->p_shadow.prog, "uColor");

    return 1;
}

static void sink_clear_img_cache_locked(struct wlgpu_sink_ctx *sk, int gl_current) {
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        if (gl_current && sk->img_cache[i].tex && g_egl.glDeleteTextures) {
            g_egl.glDeleteTextures(1, &sk->img_cache[i].tex);
        }
        sk->img_cache[i].tex = 0;
        if (sk->img_cache[i].img != EGL_NO_IMAGE_KHR && sk->dpy != EGL_NO_DISPLAY && g_egl.destroyImageKHR) {
            g_egl.destroyImageKHR(sk->dpy, sk->img_cache[i].img);
        }
        sk->img_cache[i].ahb = NULL;
        sk->img_cache[i].ahb_uid = 0;
        sk->img_cache[i].img = EGL_NO_IMAGE_KHR;
        sk->img_cache[i].last_frame = 0;
    }
}

static void sink_prune_img_cache_locked(struct wlgpu_sink_ctx *sk) {
    if (sk->dpy == EGL_NO_DISPLAY || !g_egl.destroyImageKHR) return;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        struct stream_img_entry *e = &sk->img_cache[i];
        if (e->img != EGL_NO_IMAGE_KHR && sk->cache_frame_seq > e->last_frame + STREAM_IMG_PRUNE_AGE) {
            if (e->tex && g_egl.glDeleteTextures) {
                g_egl.glDeleteTextures(1, &e->tex);
            }
            g_egl.destroyImageKHR(sk->dpy, e->img);
            e->ahb = NULL;
            e->ahb_uid = 0;
            e->img = EGL_NO_IMAGE_KHR;
            e->tex = 0;
            e->last_frame = 0;
        }
    }
}

/* Mali SysVk 64x64 GPU-only AHB startup AFBC self-test (caller holds op_lock & current EGL). */
static void sink_probe_sysvk_afbc_locked(struct wlgpu_sink_ctx *sk) {
    if (wlgpu_driver_mode() != WLGPU_MODE_SYSVK) return;
    if (wlgpu_ahb_is_linear_forced()) return;

    AHardwareBuffer *ahb = NULL;
    AHardwareBuffer_Desc desc = {
        .width = 64,
        .height = 64,
        .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY,
    };
    if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) return;

    int ok = 0;
    EGLClientBuffer cbuf = g_egl.getNativeClientBufferANDROID(ahb);
    const EGLint img_attr[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
    EGLImageKHR img = cbuf ? g_egl.createImageKHR(sk->dpy, EGL_NO_CONTEXT,
                                                  EGL_NATIVE_BUFFER_ANDROID, cbuf, img_attr)
                           : EGL_NO_IMAGE_KHR;
    if (img != EGL_NO_IMAGE_KHR) {
        while (g_egl.glGetError() != GL_NO_ERROR) {}
        g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, sk->tex);
        g_egl.glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, img);
        GLenum err = g_egl.glGetError();
        g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
        g_egl.destroyImageKHR(sk->dpy, img);
        if (err == GL_NO_ERROR) ok = 1;
    }
    AHardwareBuffer_release(ahb);

    if (!ok) {
        LOGW("wlgpu_stream: SysVk 64x64 GPU-only AHB EGL probe failed; falling back to linear AHB");
        wlgpu_force_linear_ahb();
    }
}

static EGLImageKHR sink_get_cached_image_locked(struct wlgpu_sink_ctx *sk,
                                                AHardwareBuffer *ahb, uint64_t ahb_uid,
                                                GLuint *out_tex) {
    if (out_tex) *out_tex = 0;
    if (!ahb || ahb_uid == 0) return EGL_NO_IMAGE_KHR;
    int empty_idx = -1;
    int lru_idx = 0;
    uint64_t lru_frame = UINT64_MAX;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) {
        struct stream_img_entry *e = &sk->img_cache[i];
        if (e->img != EGL_NO_IMAGE_KHR && e->ahb == ahb && e->ahb_uid == ahb_uid) {
            e->last_frame = sk->cache_frame_seq;
            if (!e->tex) {
                g_egl.glGenTextures(1, &e->tex);
                if (e->tex) {
                    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, e->tex);
                    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
                }
            }
            if (out_tex) *out_tex = e->tex ? e->tex : sk->tex;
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
        if (wlgpu_driver_mode() == WLGPU_MODE_SYSVK && !wlgpu_ahb_is_linear_forced()) {
            wlgpu_force_linear_ahb();
        }
        return EGL_NO_IMAGE_KHR;
    }

    int slot = (empty_idx >= 0) ? empty_idx : lru_idx;
    GLuint tex = sk->img_cache[slot].tex;
    if (sk->img_cache[slot].img != EGL_NO_IMAGE_KHR) {
        g_egl.destroyImageKHR(sk->dpy, sk->img_cache[slot].img);
    }
    if (!tex) {
        g_egl.glGenTextures(1, &tex);
        if (tex) {
            g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
        }
    }
    sk->img_cache[slot] = (struct stream_img_entry){
        .ahb = ahb,
        .ahb_uid = ahb_uid,
        .img = img,
        .tex = tex,
        .last_frame = sk->cache_frame_seq,
    };
    if (out_tex) *out_tex = tex ? tex : sk->tex;
    return img;
}

/* Caller holds sk->op_lock (never g_lock). Idempotent EGL/GL teardown. */
static void sink_destroy_egl_locked(struct wlgpu_sink_ctx *sk, int release_nw) {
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
            if (sk->soft_cur_tex) {
                g_egl.glBindTexture(GL_TEXTURE_2D, 0);
                g_egl.glDeleteTextures(1, &sk->soft_cur_tex);
                sk->soft_cur_tex = 0;
            }
            for (int i = 0; i < WLGPU_OVERLAY_MAX_SLOTS; i++) {
                if (sk->overlays[i].gl_tex) {
                    g_egl.glDeleteTextures(1, &sk->overlays[i].gl_tex);
                    sk->overlays[i].gl_tex = 0;
                    sk->overlays[i].gl_w = 0;
                    sk->overlays[i].gl_h = 0;
                }
            }
            if (sk->prog_opaque) { g_egl.glDeleteProgram(sk->prog_opaque); sk->prog_opaque = 0; }
            if (sk->prog_alpha)  { g_egl.glDeleteProgram(sk->prog_alpha);  sk->prog_alpha = 0; }
            if (sk->p_solid.prog)   { g_egl.glDeleteProgram(sk->p_solid.prog);   sk->p_solid.prog = 0; }
            if (sk->p_win.prog)     { g_egl.glDeleteProgram(sk->p_win.prog);     sk->p_win.prog = 0; }
            if (sk->p_overlay.prog) { g_egl.glDeleteProgram(sk->p_overlay.prog); sk->p_overlay.prog = 0; }
            if (sk->p_shadow.prog)  { g_egl.glDeleteProgram(sk->p_shadow.prog);  sk->p_shadow.prog = 0; }
            sink_clear_img_cache_locked(sk, 1);
            g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        sink_clear_img_cache_locked(sk, 0);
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
        sink_clear_img_cache_locked(sk, 0);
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
    if (release_nw && sk->enc_nw) {
        ANativeWindow_release(sk->enc_nw);
        sk->enc_nw = NULL;
    }
}

static inline void argb_to_vec4(uint32_t argb, float out[4]) {
    out[0] = (float)((argb >> 16) & 0xFFU) / 255.0f;
    out[1] = (float)((argb >>  8) & 0xFFU) / 255.0f;
    out[2] = (float)((argb >>  0) & 0xFFU) / 255.0f;
    out[3] = (float)((argb >> 24) & 0xFFU) / 255.0f;
}

static void build_quad_verts(int32_t cw, int32_t ch,
                             float x, float y, float w, float h,
                             float u0, float v0, float u1, float v1,
                             float out[24]) {
    float inv_cw = 1.0f / (float)cw;
    float inv_ch = 1.0f / (float)ch;
    float x0 = x * inv_cw * 2.0f - 1.0f;
    float x1 = (x + w) * inv_cw * 2.0f - 1.0f;
    float y_top = 1.0f - y * inv_ch * 2.0f;
    float y_bot = 1.0f - (y + h) * inv_ch * 2.0f;
    float hw = w * 0.5f;
    float hh = h * 0.5f;
    /* GL_TRIANGLE_STRIP: BL, BR, TL, TR — 6 floats/vert: (ndc_x, ndc_y, u, v, local_x, local_y) */
    const float v[24] = {
        x0, y_bot, u0, v1, -hw,  hh,
        x1, y_bot, u1, v1,  hw,  hh,
        x0, y_top, u0, v0, -hw, -hh,
        x1, y_top, u1, v0,  hw, -hh,
    };
    memcpy(out, v, sizeof(v));
}

/* Synchronize CPU-staged overlay updates & deletes to GL_TEXTURE_2D (caller holds op_lock & current EGL). */
static void sink_sync_overlays_locked(struct wlgpu_sink_ctx *sk) {
    g_egl.glActiveTexture(GL_TEXTURE0);
    g_egl.glPixelStorei(GL_UNPACK_ALIGNMENT, 4);

    for (int i = 0; i < WLGPU_OVERLAY_MAX_SLOTS; i++) {
        struct desktop_overlay_slot *slot = &sk->overlays[i];
        pthread_mutex_lock(&sk->overlay_lock);
        if (slot->pending_delete && !slot->allocated) {
            slot->pending_delete = 0;
            GLuint old_tex = slot->gl_tex;
            slot->gl_tex = 0;
            slot->gl_w = 0;
            slot->gl_h = 0;
            pthread_mutex_unlock(&sk->overlay_lock);
            if (old_tex) g_egl.glDeleteTextures(1, &old_tex);
            continue;
        }
        if (!slot->allocated || !slot->cpu_rgba || (!slot->dirty_full && !slot->dirty_sub && slot->gl_tex != 0)) {
            pthread_mutex_unlock(&sk->overlay_lock);
            continue;
        }
        int32_t w = slot->width;
        int32_t h = slot->height;
        int need_full = (slot->dirty_full || slot->gl_tex == 0 || slot->gl_w != w || slot->gl_h != h);
        if (!slot->gl_tex) {
            g_egl.glGenTextures(1, &slot->gl_tex);
            g_egl.glBindTexture(GL_TEXTURE_2D, slot->gl_tex);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        } else {
            g_egl.glBindTexture(GL_TEXTURE_2D, slot->gl_tex);
        }
        if (need_full) {
            g_egl.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0,
                               GL_RGBA, GL_UNSIGNED_BYTE, slot->cpu_rgba);
            slot->gl_w = w;
            slot->gl_h = h;
            slot->dirty_full = 0;
            slot->dirty_sub = 0;
        } else if (slot->dirty_sub) {
            int32_t x0 = slot->dx0, y0 = slot->dy0;
            int32_t dw = slot->dx1 - x0;
            int32_t dh = slot->dy1 - y0;
            if (x0 >= 0 && y0 >= 0 && dw > 0 && dh > 0 && x0 + dw <= w && y0 + dh <= h) {
                if (x0 == 0 && dw == w) {
                    g_egl.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, y0, w, dh,
                                          GL_RGBA, GL_UNSIGNED_BYTE,
                                          slot->cpu_rgba + (size_t)y0 * (size_t)w * 4U);
                } else {
                    size_t row_b = (size_t)dw * 4U;
                    uint8_t *tmp = malloc(row_b * (size_t)dh);
                    if (tmp) {
                        for (int32_t r = 0; r < dh; r++) {
                            memcpy(tmp + (size_t)r * row_b,
                                   slot->cpu_rgba + ((size_t)(y0 + r) * (size_t)w + (size_t)x0) * 4U,
                                   row_b);
                        }
                        g_egl.glTexSubImage2D(GL_TEXTURE_2D, 0, x0, y0, dw, dh,
                                              GL_RGBA, GL_UNSIGNED_BYTE, tmp);
                        free(tmp);
                    } else {
                        for (int32_t r = 0; r < dh; r++) {
                            g_egl.glTexSubImage2D(GL_TEXTURE_2D, 0, x0, y0 + r, dw, 1,
                                                  GL_RGBA, GL_UNSIGNED_BYTE,
                                                  slot->cpu_rgba + ((size_t)(y0 + r) * (size_t)w + (size_t)x0) * 4U);
                        }
                    }
                }
            }
            slot->dirty_sub = 0;
        }
        pthread_mutex_unlock(&sk->overlay_lock);
    }
    g_egl.glBindTexture(GL_TEXTURE_2D, 0);
}

static void sink_sync_soft_cursor_locked(struct wlgpu_sink_ctx *sk,
                                         struct wlgpu_comp_layer *out_cur, int *has_cur) {
    *has_cur = 0;
    pthread_mutex_lock(&sk->cursor_lock);
    if (!sk->soft_cur_vis || !sk->soft_cur_rgba || sk->soft_cur_w == 0 || sk->soft_cur_h == 0) {
        pthread_mutex_unlock(&sk->cursor_lock);
        return;
    }
    if (sk->soft_cur_dirty || !sk->soft_cur_tex ||
        sk->soft_cur_tex_w != sk->soft_cur_w || sk->soft_cur_tex_h != sk->soft_cur_h) {
        if (!sk->soft_cur_tex) {
            g_egl.glGenTextures(1, &sk->soft_cur_tex);
            g_egl.glBindTexture(GL_TEXTURE_2D, sk->soft_cur_tex);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        } else {
            g_egl.glBindTexture(GL_TEXTURE_2D, sk->soft_cur_tex);
        }
        g_egl.glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        g_egl.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA,
                           (GLsizei)sk->soft_cur_w, (GLsizei)sk->soft_cur_h, 0,
                           GL_RGBA, GL_UNSIGNED_BYTE, sk->soft_cur_rgba);
        g_egl.glBindTexture(GL_TEXTURE_2D, 0);
        sk->soft_cur_tex_w = sk->soft_cur_w;
        sk->soft_cur_tex_h = sk->soft_cur_h;
        sk->soft_cur_dirty = 0;
    }
    memset(out_cur, 0, sizeof(*out_cur));
    out_cur->kind = WLGPU_LAYER_CURSOR_TEX;
    out_cur->flags = WLGPU_LAYER_FLAG_PREMULT_SRC;
    out_cur->dst_x = sk->soft_cur_x - (float)sk->soft_cur_hx;
    out_cur->dst_y = sk->soft_cur_y - (float)sk->soft_cur_hy;
    out_cur->dst_w = (float)sk->soft_cur_w;
    out_cur->dst_h = (float)sk->soft_cur_h;
    out_cur->uv_u1 = 1.0f;
    out_cur->uv_v1 = 1.0f;
    out_cur->alpha = 1.0f;
    out_cur->color0 = 0xFFFFFFFFU;
    *has_cur = 1;
    pthread_mutex_unlock(&sk->cursor_lock);
}

static void sink_wait_acq_fd(struct wlgpu_sink_ctx *sk, int *acq_fd_p) {
    if (!acq_fd_p || *acq_fd_p < 0) return;
    if (sk->has_native_fence) {
        EGLint sync_attr[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, *acq_fd_p, EGL_NONE };
        EGLSyncKHR sync = g_egl.createSyncKHR(sk->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, sync_attr);
        if (sync != EGL_NO_SYNC_KHR) {
            *acq_fd_p = -1; /* EGL took ownership */
            if (g_egl.waitSyncKHR(sk->dpy, sync, 0) != EGL_TRUE && g_egl.clientWaitSyncKHR) {
                g_egl.clientWaitSyncKHR(sk->dpy, sync, 0, STREAM_SYNC_TIMEOUT_NS);
            }
            g_egl.destroySyncKHR(sk->dpy, sync);
            return;
        }
    }
    wait_sync_fd(*acq_fd_p, STREAM_SYNC_TIMEOUT_MS);
    close_fd_p(acq_fd_p);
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

static void desktop_apply_clip(int32_t cw, int32_t ch, const struct wlgpu_comp_layer *L) {
    if (L->flags & WLGPU_LAYER_FLAG_CLIP_RECT) {
        int32_t sx = L->clip_x;
        int32_t sy_top = L->clip_y;
        int32_t sw = L->clip_w;
        int32_t sh = L->clip_h;
        if (sx < 0) { sw += sx; sx = 0; }
        if (sy_top < 0) { sh += sy_top; sy_top = 0; }
        if (sx + sw > cw) sw = cw - sx;
        if (sy_top + sh > ch) sh = ch - sy_top;
        if (sw <= 0 || sh <= 0) {
            g_egl.glEnable(GL_SCISSOR_TEST);
            g_egl.glScissor(0, 0, 0, 0);
            return;
        }
        int32_t gl_y = ch - (sy_top + sh);
        g_egl.glEnable(GL_SCISSOR_TEST);
        g_egl.glScissor(sx, gl_y, sw, sh);
    } else {
        g_egl.glDisable(GL_SCISSOR_TEST);
    }
}

/* Desktop Phase 2 render pass (called by wl-comp; acquires op_lock -> brief L6 leaf locks). */
static void desktop_composite_layers(struct wlgpu_sink_ctx *sk,
                                     const struct wlgpu_comp_layer *layers, int nlayers,
                                     uint32_t clear_argb, uint32_t layout_epoch) {
    if (nlayers < 0) nlayers = 0;
    if (nlayers > WLGPU_STREAM_MAX_LAYERS) nlayers = WLGPU_STREAM_MAX_LAYERS;

    struct layer_snap snaps[WLGPU_STREAM_MAX_LAYERS];
    memset(snaps, 0, sizeof(snaps));
    for (int i = 0; i < nlayers; i++) snaps[i].acq_fd = -1;

    pthread_mutex_lock(&sk->op_lock);
    if (!__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) ||
        sk->dpy == EGL_NO_DISPLAY || sk->surf == EGL_NO_SURFACE || sk->ctx == EGL_NO_CONTEXT) {
        pthread_mutex_unlock(&sk->op_lock);
        return;
    }

    int32_t cw = sk->enc_w;
    int32_t ch = sk->enc_h;
    if (cw <= 0 || ch <= 0) {
        pthread_mutex_unlock(&sk->op_lock);
        return;
    }

    for (int i = 0; i < nlayers; i++) {
        if (layers[i].kind != WLGPU_LAYER_WAYLAND_AHB || !layers[i].gw) continue;
        if (!(layers[i].dst_w > 0.0f && layers[i].dst_h > 0.0f) || layers[i].alpha <= 0.0005f) continue;
        struct wlgpu_win *gw = layers[i].gw;
        pthread_mutex_lock(&gw->lock);
        if (!gw->destroyed && gw->last_slot >= 0 && gw->last_slot < GPU_SLOTS) {
            struct gpu_slot *s = &gw->slots[gw->last_slot];
            if (s->ahb && s->w > 0 && s->h > 0) {
                AHardwareBuffer_acquire(s->ahb);
                s->stream_in_use++;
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
            }
        }
        pthread_mutex_unlock(&gw->lock);
    }

    sink_sync_overlays_locked(sk);
    struct wlgpu_comp_layer soft_cur;
    int has_soft_cur = 0;
    sink_sync_soft_cursor_locked(sk, &soft_cur, &has_soft_cur);

    float cc[4];
    argb_to_vec4(clear_argb, cc);
    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_BLEND);
    g_egl.glViewport(0, 0, cw, ch);
    g_egl.glClearColor(cc[0], cc[1], cc[2], 1.0f);
    g_egl.glClear(GL_COLOR_BUFFER_BIT);

    sk->cache_frame_seq++;
    int ndrawn_ahb = 0;
    int rel_fd = -1;
    int total_pass = nlayers + (has_soft_cur ? 1 : 0);

    for (int i = 0; i < total_pass; i++) {
        const struct wlgpu_comp_layer *L = (i < nlayers) ? &layers[i] : &soft_cur;
        if (!(L->dst_w > 0.0f && L->dst_h > 0.0f) || L->alpha <= 0.0005f) continue;

        desktop_apply_clip(cw, ch, L);

        switch (L->kind) {
        case WLGPU_LAYER_SOLID_RECT: {
            float verts[24];
            build_quad_verts(cw, ch, L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                             0.0f, 0.0f, 1.0f, 1.0f, verts);
            float c0[4], c1[4], bc[4];
            argb_to_vec4(L->color0, c0);
            argb_to_vec4(L->color1, c1);
            argb_to_vec4(L->border_color, bc);

            if (L->opaque && c0[3] >= 0.999f && c1[3] >= 0.999f &&
                L->corner_radius <= 0.0f && L->border_width <= 0.0f && L->alpha >= 0.999f) {
                g_egl.glDisable(GL_BLEND);
            } else {
                g_egl.glEnable(GL_BLEND);
                g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            }

            g_egl.glUseProgram(sk->p_solid.prog);
            g_egl.glUniform2f(sk->p_solid.u_half_size, L->dst_w * 0.5f, L->dst_h * 0.5f);
            g_egl.glUniform1f(sk->p_solid.u_radius, L->corner_radius);
            g_egl.glUniform1f(sk->p_solid.u_border_width, L->border_width);
            g_egl.glUniform1f(sk->p_solid.u_grad_horiz,
                              (L->flags & WLGPU_LAYER_FLAG_GRAD_HORIZ) ? 1.0f : 0.0f);
            g_egl.glUniform1f(sk->p_solid.u_alpha, L->alpha);
            g_egl.glUniform4f(sk->p_solid.u_color0, c0[0], c0[1], c0[2], c0[3]);
            g_egl.glUniform4f(sk->p_solid.u_color1, c1[0], c1[1], c1[2], c1[3]);
            g_egl.glUniform4f(sk->p_solid.u_border_color, bc[0], bc[1], bc[2], bc[3]);

            g_egl.glEnableVertexAttribArray(0);
            g_egl.glEnableVertexAttribArray(1);
            g_egl.glEnableVertexAttribArray(2);
            g_egl.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[0]);
            g_egl.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[2]);
            g_egl.glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[4]);
            g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            g_egl.glDisableVertexAttribArray(2);
            g_egl.glDisableVertexAttribArray(1);
            g_egl.glDisableVertexAttribArray(0);
            break;
        }

        case WLGPU_LAYER_SHADOW: {
            float sverts[40];
            int hollow = (L->flags & WLGPU_LAYER_FLAG_SHADOW_HOLLOW) ? 1 : 0;
            int nverts = wlgpu_shadow_build_vertices(cw, ch, L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                                                     L->corner_radius, L->shadow_blur,
                                                     L->shadow_spread, hollow, sverts);
            if (nverts <= 0) break;
            float sc[4];
            argb_to_vec4(L->color0, sc);
            float hw = L->dst_w * 0.5f + L->shadow_spread;
            float hh = L->dst_h * 0.5f + L->shadow_spread;
            if (hw < 0.5f) hw = 0.5f;
            if (hh < 0.5f) hh = 0.5f;

            g_egl.glEnable(GL_BLEND);
            g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            g_egl.glUseProgram(sk->p_shadow.prog);
            g_egl.glUniform2f(sk->p_shadow.u_half_size, hw, hh);
            g_egl.glUniform1f(sk->p_shadow.u_radius, L->corner_radius);
            g_egl.glUniform1f(sk->p_shadow.u_sigma, L->shadow_blur);
            g_egl.glUniform1f(sk->p_shadow.u_alpha, L->alpha);
            g_egl.glUniform4f(sk->p_shadow.u_color, sc[0], sc[1], sc[2], sc[3]);

            g_egl.glEnableVertexAttribArray(0);
            g_egl.glEnableVertexAttribArray(1);
            g_egl.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &sverts[0]);
            g_egl.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), &sverts[2]);
            g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, nverts);
            g_egl.glDisableVertexAttribArray(1);
            g_egl.glDisableVertexAttribArray(0);
            break;
        }

        case WLGPU_LAYER_OVERLAY_TEX:
        case WLGPU_LAYER_CURSOR_TEX: {
            GLuint tex = 0;
            if (L->kind == WLGPU_LAYER_CURSOR_TEX) {
                tex = sk->soft_cur_tex;
            } else if (L->tex_id >= 1 && L->tex_id <= WLGPU_OVERLAY_MAX_SLOTS) {
                tex = sk->overlays[L->tex_id - 1].gl_tex;
            }
            if (!tex) break;

            float u0 = (L->flags & WLGPU_LAYER_FLAG_UV_CROP) ? L->uv_u0 : 0.0f;
            float v0 = (L->flags & WLGPU_LAYER_FLAG_UV_CROP) ? L->uv_v0 : 0.0f;
            float u1 = (L->flags & WLGPU_LAYER_FLAG_UV_CROP) ? L->uv_u1 : 1.0f;
            float v1 = (L->flags & WLGPU_LAYER_FLAG_UV_CROP) ? L->uv_v1 : 1.0f;
            float verts[24];
            build_quad_verts(cw, ch, L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                             u0, v0, u1, v1, verts);

            float tint[4];
            argb_to_vec4(L->color0 ? L->color0 : 0xFFFFFFFFU, tint);
            int force_opaque = (L->opaque != 0);
            int use_blend = !(force_opaque && L->alpha >= 0.999f && L->corner_radius <= 0.0f &&
                              tint[3] >= 0.999f);
            if (use_blend) {
                g_egl.glEnable(GL_BLEND);
                g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            } else {
                g_egl.glDisable(GL_BLEND);
            }

            GLint filt = (L->flags & WLGPU_LAYER_FLAG_NEAREST) ? GL_NEAREST : GL_LINEAR;
            g_egl.glActiveTexture(GL_TEXTURE0);
            g_egl.glBindTexture(GL_TEXTURE_2D, tex);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filt);
            g_egl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filt);

            g_egl.glUseProgram(sk->p_overlay.prog);
            g_egl.glUniform1i(sk->p_overlay.u_tex, 0);
            g_egl.glUniform2f(sk->p_overlay.u_half_size, L->dst_w * 0.5f, L->dst_h * 0.5f);
            g_egl.glUniform1f(sk->p_overlay.u_radius, L->corner_radius);
            g_egl.glUniform1f(sk->p_overlay.u_alpha, L->alpha);
            g_egl.glUniform1f(sk->p_overlay.u_force_opaque, force_opaque ? 1.0f : 0.0f);
            g_egl.glUniform1f(sk->p_overlay.u_premult,
                              (L->flags & WLGPU_LAYER_FLAG_PREMULT_SRC) ? 1.0f : 0.0f);
            g_egl.glUniform4f(sk->p_overlay.u_tint, tint[0], tint[1], tint[2], tint[3]);

            g_egl.glEnableVertexAttribArray(0);
            g_egl.glEnableVertexAttribArray(1);
            g_egl.glEnableVertexAttribArray(2);
            g_egl.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[0]);
            g_egl.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[2]);
            g_egl.glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[4]);
            g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            g_egl.glDisableVertexAttribArray(2);
            g_egl.glDisableVertexAttribArray(1);
            g_egl.glDisableVertexAttribArray(0);
            g_egl.glBindTexture(GL_TEXTURE_2D, 0);
            break;
        }

        case WLGPU_LAYER_WAYLAND_AHB: {
            if (i >= nlayers || !snaps[i].valid) break;
            sink_wait_acq_fd(sk, &snaps[i].acq_fd);
            GLuint layer_tex = 0;
            EGLImageKHR img = sink_get_cached_image_locked(sk, snaps[i].ahb, snaps[i].ahb_uid, &layer_tex);
            if (img == EGL_NO_IMAGE_KHR || !layer_tex) break;

            float aw = snaps[i].w > 0 ? (float)snaps[i].w : 1.0f;
            float ah = snaps[i].h > 0 ? (float)snaps[i].h : 1.0f;
            float su0 = (float)snaps[i].sr.left / aw;
            float sv0 = (float)snaps[i].sr.top / ah;
            float su1 = (float)snaps[i].sr.right / aw;
            float sv1 = (float)snaps[i].sr.bottom / ah;
            if (su1 <= su0) { su0 = 0.0f; su1 = 1.0f; }
            if (sv1 <= sv0) { sv0 = 0.0f; sv1 = 1.0f; }
            float u0 = su0, v0 = sv0, u1 = su1, v1 = sv1;
            if (L->flags & WLGPU_LAYER_FLAG_UV_CROP) {
                float span_u = su1 - su0;
                float span_v = sv1 - sv0;
                u0 = su0 + L->uv_u0 * span_u;
                v0 = sv0 + L->uv_v0 * span_v;
                u1 = su0 + L->uv_u1 * span_u;
                v1 = sv0 + L->uv_v1 * span_v;
            }

            float verts[24];
            build_quad_verts(cw, ch, L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                             u0, v0, u1, v1, verts);
            float bc[4];
            argb_to_vec4(L->border_color, bc);
            /* Respect real AHB slot opacity (never hardcoded opaque=1 on Desktop roots). */
            int slot_opaque = snaps[i].slot_opaque ? 1 : 0;
            int fast_opaque = (slot_opaque && L->alpha >= 0.999f &&
                               L->corner_radius <= 0.0f && L->border_width <= 0.0f);
            if (fast_opaque) {
                g_egl.glDisable(GL_BLEND);
            } else {
                g_egl.glEnable(GL_BLEND);
                g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            }

            GLint filt = (L->flags & WLGPU_LAYER_FLAG_NEAREST) ? GL_NEAREST : GL_LINEAR;
            g_egl.glActiveTexture(GL_TEXTURE0);
            g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, layer_tex);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, filt);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, filt);
            g_egl.glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, img);

            if (wlgpu_driver_mode() == WLGPU_MODE_SYSVK && !wlgpu_ahb_is_linear_forced()) {
                if (g_egl.glGetError() != GL_NO_ERROR) {
                    wlgpu_force_linear_ahb();
                    sink_clear_img_cache_locked(sk, 1);
                    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
                    break;
                }
            }

            float top_r = (L->border_width > 0.0f && !(L->flags & WLGPU_LAYER_FLAG_CSD_CROP))
                              ? 0.0f : L->corner_radius;
            g_egl.glUseProgram(sk->p_win.prog);
            g_egl.glUniform1i(sk->p_win.u_tex, 0);
            g_egl.glUniform2f(sk->p_win.u_half_size, L->dst_w * 0.5f, L->dst_h * 0.5f);
            g_egl.glUniform2f(sk->p_win.u_radii, top_r, L->corner_radius);
            g_egl.glUniform1f(sk->p_win.u_border_width, L->border_width);
            g_egl.glUniform1f(sk->p_win.u_alpha, L->alpha);
            g_egl.glUniform1f(sk->p_win.u_force_opaque, slot_opaque ? 1.0f : 0.0f);
            g_egl.glUniform1f(sk->p_win.u_premult, 1.0f); /* Wayland buffers are premultiplied */
            g_egl.glUniform4f(sk->p_win.u_border_color, bc[0], bc[1], bc[2], bc[3]);

            g_egl.glEnableVertexAttribArray(0);
            g_egl.glEnableVertexAttribArray(1);
            g_egl.glEnableVertexAttribArray(2);
            g_egl.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[0]);
            g_egl.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[2]);
            g_egl.glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, 6 * sizeof(float), &verts[4]);
            g_egl.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            g_egl.glDisableVertexAttribArray(2);
            g_egl.glDisableVertexAttribArray(1);
            g_egl.glDisableVertexAttribArray(0);
            g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

            snaps[i].drawn = 1;
            ndrawn_ahb++;
            break;
        }
        }
    }

    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_BLEND);

    if (ndrawn_ahb > 0) {
        if (sk->has_dup_fence) {
            EGLSyncKHR rsync = g_egl.createSyncKHR(sk->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
            if (rsync != EGL_NO_SYNC_KHR) {
                g_egl.glFlush();
                int fd = g_egl.dupNativeFenceFDANDROID(sk->dpy, rsync);
                g_egl.destroySyncKHR(sk->dpy, rsync);
                if (fd >= 0) rel_fd = fd;
            }
        }
        if (rel_fd < 0) {
            g_egl.glFinish();
        }
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t mono_ns = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    int64_t submit_mono_us = mono_ns / 1000LL;
    int64_t pts_us = submit_mono_us;
    if (pts_us * 1000LL <= sk->last_pts_ns) {
        pts_us = (sk->last_pts_ns / 1000LL) + 1LL;
    }
    int64_t pts_ns = pts_us * 1000LL;
    sk->last_pts_ns = pts_ns;

    if (g_egl.presentationTimeANDROID) {
        g_egl.presentationTimeANDROID(sk->dpy, sk->surf, (EGLnsecsANDROID)pts_ns);
    }
    int ok = (g_egl.swapBuffers(sk->dpy, sk->surf) == EGL_TRUE);
    if (!ok && !sk->err_logged) {
        sk->err_logged = 1;
        LOGW("wlgpu_stream: desktop eglSwapBuffers failed (err=0x%x)", g_egl.getError());
    }
    sink_prune_img_cache_locked(sk);

    if (ok) {
        pthread_mutex_lock(&sk->meta_lock);
        wlgpu_stream_meta_record(&sk->meta, pts_us, layout_epoch, submit_mono_us);
        pthread_mutex_unlock(&sk->meta_lock);
        __atomic_fetch_add(&sk->submitted_count, 1ULL, __ATOMIC_RELEASE);
    }

    int do_wake = 0;
    int rem_drawn = ndrawn_ahb;
    for (int i = 0; i < nlayers; i++) {
        close_fd_p(&snaps[i].acq_fd);
        if (!snaps[i].valid) continue;
        struct wlgpu_win *gw = layers[i].gw;
        if (gw) {
            int layer_rel = -1;
            if (snaps[i].drawn && rel_fd >= 0) {
                if (rem_drawn > 1) layer_rel = fcntl(rel_fd, F_DUPFD_CLOEXEC, 0);
                else { layer_rel = rel_fd; rel_fd = -1; }
                rem_drawn--;
            }
            pthread_mutex_lock(&gw->lock);
            if (snaps[i].slot_idx >= 0 && snaps[i].slot_idx < GPU_SLOTS) {
                struct gpu_slot *s = &gw->slots[snaps[i].slot_idx];
                if (s->stream_in_use > 0) s->stream_in_use--;
                if (!gw->destroyed && s->ahb == snaps[i].ahb && s->ahb_uid == snaps[i].ahb_uid &&
                    layer_rel >= 0) {
                    close_fd_p(&s->sf_rel_fd);
                    s->sf_rel_fd = layer_rel;
                    layer_rel = -1;
                }
                if (!gw->destroyed && ok) {
                    gw->tx_done_us = (uint64_t)pts_us;
                    gw->tx_done_seq++;
                    if (gw->ext_wake) { gw->ext_wake = 0; do_wake = 1; }
                }
                if (!gw->destroyed && s->stream_in_use == 0) {
                    if (gw->want_wake) { gw->want_wake = 0; do_wake = 1; }
                    pthread_cond_signal(&gw->cond);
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
    pthread_mutex_unlock(&sk->op_lock);

    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
}

static void desktop_handle_resize(struct wlgpu_sink_ctx *sk, int32_t nw, int32_t nh) {
    pthread_mutex_lock(&sk->op_lock);
    if (sk->dpy != EGL_NO_DISPLAY && sk->ctx != EGL_NO_CONTEXT && sk->enc_nw && nw > 0 && nh > 0) {
        g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (sk->surf != EGL_NO_SURFACE) {
            g_egl.destroySurface(sk->dpy, sk->surf);
            sk->surf = EGL_NO_SURFACE;
        }
        sk->surf = g_egl.createWindowSurface(sk->dpy, sk->cfg, (EGLNativeWindowType)sk->enc_nw, NULL);
        if (sk->surf != EGL_NO_SURFACE &&
            g_egl.makeCurrent(sk->dpy, sk->surf, sk->surf, sk->ctx) == EGL_TRUE) {
            g_egl.swapInterval(sk->dpy, 0);
            sk->enc_w = nw;
            sk->enc_h = nh;
        } else {
            LOGW("wlgpu_stream: desktop resize eglCreateWindowSurface/makeCurrent failed (err=0x%x)",
                 g_egl.getError());
        }
    }
    pthread_mutex_unlock(&sk->op_lock);
}

static void *desktop_comp_thread_main(void *arg) {
    struct wlgpu_sink_ctx *sk = (struct wlgpu_sink_ctx *)arg;
    prctl(PR_SET_NAME, "oronix-wl-comp", 0, 0, 0);

    pthread_mutex_lock(&sk->op_lock);
    int bound = (sk->dpy != EGL_NO_DISPLAY && sk->surf != EGL_NO_SURFACE &&
                 sk->ctx != EGL_NO_CONTEXT &&
                 g_egl.makeCurrent(sk->dpy, sk->surf, sk->surf, sk->ctx) == EGL_TRUE);
    if (bound) {
        g_egl.swapInterval(sk->dpy, 0);
    }
    pthread_mutex_unlock(&sk->op_lock);

    int32_t local_ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   local_floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    struct wlgpu_comp_layer expanded[WLGPU_STREAM_MAX_LAYERS];

    for (;;) {
        int do_resize = 0;
        int32_t rw = 0, rh = 0;
        int do_draw = 0;
        int ncmds = 0;
        uint32_t clear_argb = 0xFF000000U;
        uint32_t epoch = 0;

        pthread_mutex_lock(&sk->sched_lock);
        while (!sk->comp_stop &&
               !sk->resize_pending &&
               (sk->comp_paused || !sk->scene_dirty)) {
            pthread_cond_wait(&sk->comp_cv, &sk->sched_lock);
        }
        if (sk->comp_stop) {
            pthread_mutex_unlock(&sk->sched_lock);
            break;
        }
        if (sk->resize_pending) {
            do_resize = 1;
            rw = sk->pending_w;
            rh = sk->pending_h;
            sk->resize_pending = 0;
        }
        if (!sk->comp_paused && sk->scene_dirty) {
            do_draw = 1;
            ncmds = sk->scene_ncmds;
            clear_argb = sk->scene_clear_argb;
            epoch = sk->scene_epoch;
            if (ncmds > 0) {
                memcpy(local_ints, sk->scene_ints,
                       (size_t)ncmds * WLGPU_SCENE_INT_STRIDE * sizeof(int32_t));
                memcpy(local_floats, sk->scene_floats,
                       (size_t)ncmds * WLGPU_SCENE_FLOAT_STRIDE * sizeof(float));
            }
            sk->scene_dirty = 0;
            __atomic_store_n(&sk->content_dirty, 0, __ATOMIC_RELEASE);
        }
        pthread_mutex_unlock(&sk->sched_lock);

        if (do_resize) {
            desktop_handle_resize(sk, rw, rh);
        }
        if (do_draw && bound) {
            /* Phase 1: expand 8i/16f scene OUTSIDE op_lock (acquires L3 g_lock briefly). */
            int32_t cw = __atomic_load_n(&sk->enc_w, __ATOMIC_ACQUIRE);
            int32_t ch = __atomic_load_n(&sk->enc_h, __ATOMIC_ACQUIRE);
            int nlayers = 0;
            if (sk->expand_fn && ncmds > 0) {
                nlayers = sk->expand_fn(local_ints, local_floats, ncmds,
                                        expanded, WLGPU_STREAM_MAX_LAYERS,
                                        cw, ch, sk->expand_user);
            }
            /* Phase 2: draw & swap under op_lock. */
            desktop_composite_layers(sk, expanded, nlayers, clear_argb, epoch);
            for (int i = 0; i < nlayers; i++) {
                if (expanded[i].gw) wlgpu_win_unref(expanded[i].gw);
            }
        }
    }

    /* Tear down EGL on the owning thread before signaling comp_done_cv. */
    pthread_mutex_lock(&sk->op_lock);
    sink_destroy_egl_locked(sk, 0);
    pthread_mutex_unlock(&sk->op_lock);

    pthread_mutex_lock(&sk->sched_lock);
    sk->comp_done = 1;
    pthread_cond_broadcast(&sk->comp_done_cv);
    pthread_mutex_unlock(&sk->sched_lock);
    return NULL;
}

/* Singleton background reaper thread: joins timed-out wl-comp, frees EGL/ANativeWindow, retires host_ref. */
static void *sink_reaper_thread_main(void *arg) {
    (void)arg;
    prctl(PR_SET_NAME, "oronix-wl-reap", 0, 0, 0);
    for (;;) {
        pthread_mutex_lock(&g_reaper_mu);
        while (!g_reaper_head) {
            pthread_cond_wait(&g_reaper_cv, &g_reaper_mu);
        }
        struct wlgpu_sink_ctx *sk = g_reaper_head;
        g_reaper_head = sk->reap_next;
        if (!g_reaper_head) g_reaper_tail = NULL;
        sk->reap_next = NULL;
        pthread_mutex_unlock(&g_reaper_mu);

        if (sk->comp_started) {
            pthread_join(sk->comp_thread, NULL);
            sk->comp_started = 0;
        }
        pthread_mutex_lock(&sk->op_lock);
        sink_destroy_egl_locked(sk, 1);
        pthread_mutex_unlock(&sk->op_lock);

        void *href = sk->host_ref;
        void (*retire_fn)(void *) = sk->retire_host_ref;
        sk->host_ref = NULL;
        if (href && retire_fn) retire_fn(href);
        sink_ctx_unref(sk);
    }
    return NULL;
}

static void sink_reaper_enqueue(struct wlgpu_sink_ctx *sk) {
    pthread_mutex_lock(&g_reaper_mu);
    if (!g_reaper_started) {
        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&tid, &attr, sink_reaper_thread_main, NULL) == 0) {
            g_reaper_started = 1;
        }
        pthread_attr_destroy(&attr);
    }
    sk->reap_next = NULL;
    if (g_reaper_tail) {
        g_reaper_tail->reap_next = sk;
        g_reaper_tail = sk;
    } else {
        g_reaper_head = g_reaper_tail = sk;
    }
    pthread_cond_signal(&g_reaper_cv);
    pthread_mutex_unlock(&g_reaper_mu);
}

static struct wlgpu_sink_ctx *sink_ctx_alloc(int mode) {
    struct wlgpu_sink_ctx *sk = calloc(1, sizeof(*sk));
    if (!sk) return NULL;
    sk->refcnt = 1;
    sk->mode = mode;
    pthread_mutex_init(&sk->op_lock, NULL);
    pthread_mutex_init(&sk->meta_lock, NULL);
    pthread_mutex_init(&sk->sched_lock, NULL);
    pthread_mutex_init(&sk->overlay_lock, NULL);
    pthread_mutex_init(&sk->cursor_lock, NULL);

    pthread_condattr_t ca;
    pthread_condattr_init(&ca);
    pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
    pthread_cond_init(&sk->comp_cv, &ca);
    pthread_cond_init(&sk->comp_done_cv, &ca);
    pthread_condattr_destroy(&ca);

    sk->dpy = EGL_NO_DISPLAY;
    sk->ctx = EGL_NO_CONTEXT;
    sk->surf = EGL_NO_SURFACE;
    sk->uni_tex_opaque = -1;
    sk->uni_tex_alpha = -1;
    for (int i = 0; i < STREAM_IMG_CACHE_CAP; i++) sk->img_cache[i].img = EGL_NO_IMAGE_KHR;
    return sk;
}

int wlgpu_stream_sink_open_ex(ANativeWindow *enc_nw, int32_t width, int32_t height,
                              int32_t fps, int mode,
                              void *host_ref, void (*retire_host_ref)(void *),
                              wlgpu_desktop_expand_fn expand_fn, void *expand_user) {
    if (!enc_nw || width <= 0 || height <= 0 || fps <= 0) return 0;
    if (mode != WLGPU_SINK_MODE_ATLAS && mode != WLGPU_SINK_MODE_DESKTOP) return 0;
    if (!ensure_egl_loaded()) return 0;

    /* Close any prior sink cleanly before opening a new one. */
    wlgpu_stream_sink_close();

    struct wlgpu_sink_ctx *sk = sink_ctx_alloc(mode);
    if (!sk) return 0;

    ANativeWindow_acquire(enc_nw);
    sk->enc_nw = enc_nw;
    sk->enc_w = width;
    sk->enc_h = height;
    sk->fps = fps;
    sk->host_ref = host_ref;
    sk->retire_host_ref = retire_host_ref;
    sk->expand_fn = expand_fn;
    sk->expand_user = expand_user;

    pthread_mutex_lock(&sk->op_lock);
    sk->dpy = g_egl.getDisplay(EGL_DEFAULT_DISPLAY);
    if (sk->dpy == EGL_NO_DISPLAY || !g_egl.initialize(sk->dpy, NULL, NULL)) {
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
    if (mode == WLGPU_SINK_MODE_ATLAS) {
        if (!g_egl.chooseConfig(sk->dpy, cfg_rec, &cfg, 1, &ncfg) || ncfg < 1) {
            if (!g_egl.chooseConfig(sk->dpy, cfg_fb, &cfg, 1, &ncfg) || ncfg < 1) {
                LOGW("wlgpu_stream: eglChooseConfig failed (err=0x%x)", g_egl.getError());
                goto fail;
            }
        }
    } else {
        if (!g_egl.chooseConfig(sk->dpy, cfg_fb, &cfg, 1, &ncfg) || ncfg < 1) {
            LOGW("wlgpu_stream: desktop eglChooseConfig failed (err=0x%x)", g_egl.getError());
            goto fail;
        }
    }
    sk->cfg = cfg;

    const EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    sk->ctx = g_egl.createContext(sk->dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    if (sk->ctx == EGL_NO_CONTEXT) {
        LOGW("wlgpu_stream: eglCreateContext failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    sk->surf = g_egl.createWindowSurface(sk->dpy, cfg, (EGLNativeWindowType)enc_nw, NULL);
    if (sk->surf == EGL_NO_SURFACE) {
        LOGW("wlgpu_stream: eglCreateWindowSurface failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    if (!g_egl.makeCurrent(sk->dpy, sk->surf, sk->surf, sk->ctx)) {
        LOGW("wlgpu_stream: eglMakeCurrent failed (err=0x%x)", g_egl.getError());
        goto fail;
    }

    g_egl.swapInterval(sk->dpy, 0);
    g_egl.glDisable(GL_DEPTH_TEST);
    g_egl.glDisable(GL_CULL_FACE);
    g_egl.glDisable(GL_BLEND);
    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_DITHER);

    sk->prog_opaque = build_blit_program(1, &sk->uni_tex_opaque);
    sk->prog_alpha = build_blit_program(0, &sk->uni_tex_alpha);
    if (!sk->prog_opaque || !sk->prog_alpha) {
        LOGW("wlgpu_stream: GLES2 blit shader compile/link failed");
        g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        goto fail;
    }
    if (mode == WLGPU_SINK_MODE_DESKTOP && !build_desktop_programs_locked(sk)) {
        LOGW("wlgpu_stream: Desktop SDF shader compile/link failed");
        g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        goto fail;
    }

    g_egl.glGenTextures(1, &sk->tex);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, sk->tex);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    sink_probe_sysvk_afbc_locked(sk);

    const char *exts = g_egl.queryString(sk->dpy, EGL_EXTENSIONS);
    int has_nf = has_ext(exts, "EGL_ANDROID_native_fence_sync");
    sk->has_native_fence = (has_nf && has_ext(exts, "EGL_KHR_wait_sync") &&
                            g_egl.createSyncKHR && g_egl.destroySyncKHR && g_egl.waitSyncKHR);
    sk->has_dup_fence = (has_nf && g_egl.createSyncKHR && g_egl.destroySyncKHR &&
                         g_egl.dupNativeFenceFDANDROID);

    /* Unbind before releasing op_lock so server_loop (ATLAS) or wl-comp (DESKTOP) can bind cleanly. */
    g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    pthread_mutex_unlock(&sk->op_lock);

    __atomic_store_n(&sk->open, 1, __ATOMIC_RELEASE);
    wlgpu_stream_set_sink_nw(enc_nw);

    if (mode == WLGPU_SINK_MODE_DESKTOP) {
        if (pthread_create(&sk->comp_thread, NULL, desktop_comp_thread_main, sk) != 0) {
            LOGW("wlgpu_stream: failed to spawn wl-comp thread");
            __atomic_store_n(&sk->open, 0, __ATOMIC_RELEASE);
            wlgpu_stream_set_sink_nw(NULL);
            pthread_mutex_lock(&sk->op_lock);
            sink_destroy_egl_locked(sk, 1);
            pthread_mutex_unlock(&sk->op_lock);
            sk->host_ref = NULL;
            sink_ctx_unref(sk);
            return 0;
        }
        sk->comp_started = 1;
    }

    pthread_mutex_lock(&g_active_ctx_mu);
    g_active_ctx = sk;
    pthread_mutex_unlock(&g_active_ctx_mu);

    LOGI("wlgpu_stream: opened %s sink %dx%d@%dfps (native_fence=%d dup_fence=%d pts=%d)",
         mode == WLGPU_SINK_MODE_DESKTOP ? "desktop" : "atlas",
         width, height, fps, sk->has_native_fence, sk->has_dup_fence,
         g_egl.presentationTimeANDROID != NULL);
    return 1;

fail:
    sink_destroy_egl_locked(sk, 1);
    pthread_mutex_unlock(&sk->op_lock);
    sk->host_ref = NULL; /* caller still owns host_ref on open failure */
    sink_ctx_unref(sk);
    return 0;
}

int wlgpu_stream_sink_open(ANativeWindow *enc_nw, int32_t width, int32_t height, int32_t fps) {
    return wlgpu_stream_sink_open_ex(enc_nw, width, height, fps, WLGPU_SINK_MODE_ATLAS,
                                     NULL, NULL, NULL, NULL);
}

int wlgpu_stream_sink_close_bounded(int max_wait_ms, void **out_host_ref) {
    if (out_host_ref) *out_host_ref = NULL;

    pthread_mutex_lock(&g_active_ctx_mu);
    struct wlgpu_sink_ctx *sk = g_active_ctx;
    g_active_ctx = NULL;
    pthread_mutex_unlock(&g_active_ctx_mu);

    wlgpu_stream_set_sink_nw(NULL);
    if (!sk) return 1;

    int was_open = __atomic_exchange_n(&sk->open, 0, __ATOMIC_ACQ_REL);
    __atomic_store_n(&sk->dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sk->content_dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sk->force_resubmit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&sk->next_submit_ns, 0LL, __ATOMIC_RELEASE);

    if (sk->mode == WLGPU_SINK_MODE_DESKTOP && sk->comp_started) {
        pthread_mutex_lock(&sk->sched_lock);
        sk->comp_stop = 1;
        pthread_cond_broadcast(&sk->comp_cv);
        int done = sk->comp_done;
        if (!done) {
            if (max_wait_ms < 0) {
                while (!sk->comp_done) {
                    pthread_cond_wait(&sk->comp_done_cv, &sk->sched_lock);
                }
                done = 1;
            } else if (max_wait_ms > 0) {
                struct timespec ts;
                clock_gettime(CLOCK_MONOTONIC, &ts);
                int64_t add_ns = (int64_t)max_wait_ms * 1000000LL;
                ts.tv_sec += (time_t)(add_ns / 1000000000LL);
                ts.tv_nsec += (long)(add_ns % 1000000000LL);
                if (ts.tv_nsec >= 1000000000L) {
                    ts.tv_sec += 1;
                    ts.tv_nsec -= 1000000000L;
                }
                while (!sk->comp_done) {
                    int wr = pthread_cond_timedwait(&sk->comp_done_cv, &sk->sched_lock, &ts);
                    if (wr == ETIMEDOUT) break;
                }
                done = sk->comp_done;
            }
        }
        pthread_mutex_unlock(&sk->sched_lock);

        if (!done) {
            LOGW("wlgpu_stream: desktop close timed out after %d ms; handing off to wl-sink-reaper",
                 max_wait_ms);
            sink_reaper_enqueue(sk); /* transfers active ref + host_ref ownership to reaper */
            return 0;
        }
        pthread_join(sk->comp_thread, NULL);
        sk->comp_started = 0;
    }

    pthread_mutex_lock(&sk->op_lock);
    sink_destroy_egl_locked(sk, 1);
    pthread_mutex_unlock(&sk->op_lock);

    void *href = sk->host_ref;
    void (*retire_fn)(void *) = sk->retire_host_ref;
    sk->host_ref = NULL;
    if (out_host_ref) {
        *out_host_ref = href;
    } else if (href && retire_fn) {
        retire_fn(href);
    }

    sink_ctx_unref(sk);
    if (was_open) {
        LOGI("wlgpu_stream: closed shared sink synchronously");
    }
    return 1;
}

void wlgpu_stream_sink_close(void) {
    (void)wlgpu_stream_sink_close_bounded(-1, NULL);
}

int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        if (out_nw) *out_nw = NULL;
        if (out_w) *out_w = 0;
        if (out_h) *out_h = 0;
        if (out_fps) *out_fps = 0;
        return 0;
    }
    if (out_nw) *out_nw = sk->enc_nw;
    if (out_w) *out_w = __atomic_load_n(&sk->enc_w, __ATOMIC_ACQUIRE);
    if (out_h) *out_h = __atomic_load_n(&sk->enc_h, __ATOMIC_ACQUIRE);
    if (out_fps) *out_fps = sk->fps;
    sink_ctx_unref(sk);
    return 1;
}

int wlgpu_stream_sink_mode(void) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        return -1;
    }
    int mode = sk->mode;
    sink_ctx_unref(sk);
    return mode;
}

int wlgpu_desktop_resize_sink(int32_t width, int32_t height) {
    if (width <= 0 || height <= 0) return 0;
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    pthread_mutex_lock(&sk->sched_lock);
    sk->pending_w = width;
    sk->pending_h = height;
    sk->resize_pending = 1;
    pthread_cond_signal(&sk->comp_cv);
    pthread_mutex_unlock(&sk->sched_lock);
    sink_ctx_unref(sk);
    return 1;
}

void wlgpu_desktop_set_paused(int paused) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return;
    }
    int p = paused ? 1 : 0;
    pthread_mutex_lock(&sk->sched_lock);
    int prev = sk->comp_paused;
    sk->comp_paused = p;
    if (prev && !p) {
        if (sk->has_scene && __atomic_exchange_n(&sk->content_dirty, 0, __ATOMIC_ACQ_REL)) {
            sk->scene_dirty = 1;
        }
        if (sk->scene_dirty || sk->resize_pending) {
            pthread_cond_signal(&sk->comp_cv);
        }
    }
    pthread_mutex_unlock(&sk->sched_lock);
    sink_ctx_unref(sk);
}

int wlgpu_desktop_submit_scene(const int32_t *ints, const float *floats, int ncmds,
                               uint32_t clear_argb, uint32_t layout_epoch) {
    if (ncmds < 0 || ncmds > WLGPU_SCENE_MAX_INPUT_LAYERS) return 0;
    if (ncmds > 0 && (!ints || !floats)) return 0;
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    pthread_mutex_lock(&sk->sched_lock);
    if (ncmds > 0) {
        memcpy(sk->scene_ints, ints, (size_t)ncmds * WLGPU_SCENE_INT_STRIDE * sizeof(int32_t));
        memcpy(sk->scene_floats, floats, (size_t)ncmds * WLGPU_SCENE_FLOAT_STRIDE * sizeof(float));
    }
    sk->scene_ncmds = ncmds;
    sk->scene_clear_argb = clear_argb;
    sk->scene_epoch = layout_epoch;
    sk->has_scene = 1;
    sk->scene_dirty = 1;
    __atomic_store_n(&sk->layout_epoch, layout_epoch, __ATOMIC_RELEASE);
    if (!sk->comp_paused) {
        pthread_cond_signal(&sk->comp_cv);
    }
    pthread_mutex_unlock(&sk->sched_lock);
    sink_ctx_unref(sk);
    return 1;
}

int wlgpu_desktop_recomposite_if_dirty(void) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    if (!__atomic_exchange_n(&sk->content_dirty, 0, __ATOMIC_ACQ_REL)) {
        sink_ctx_unref(sk);
        return 0;
    }
    int woke = 0;
    pthread_mutex_lock(&sk->sched_lock);
    if (sk->has_scene && !sk->comp_stop) {
        sk->scene_dirty = 1;
        if (!sk->comp_paused) {
            pthread_cond_signal(&sk->comp_cv);
            woke = 1;
        }
    }
    pthread_mutex_unlock(&sk->sched_lock);
    sink_ctx_unref(sk);
    return woke;
}

int wlgpu_desktop_upload_overlay(int32_t tex_id, int32_t width, int32_t height,
                                 int32_t dirty_x, int32_t dirty_y, int32_t dirty_w, int32_t dirty_h,
                                 const uint8_t *rgba_base, size_t buf_cap,
                                 size_t byte_offset, int32_t stride_bytes) {
    if (!rgba_base) return 0;
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    int ok = 0;
    pthread_mutex_lock(&sk->overlay_lock);
    if (tex_id >= 1 && tex_id <= WLGPU_OVERLAY_MAX_SLOTS) {
        struct desktop_overlay_slot *slot = &sk->overlays[tex_id - 1];
        int32_t dx = 0, dy = 0, dw = 0, dh = 0;
        size_t new_bytes = 0;
        if (wlgpu_overlay_validate_upload(tex_id, width, height, dirty_x, dirty_y, dirty_w, dirty_h,
                                          buf_cap, byte_offset, stride_bytes,
                                          slot->cpu_bytes, sk->overlay_total_bytes,
                                          &dx, &dy, &dw, &dh, &new_bytes)) {
            int is_partial = (dx != 0 || dy != 0 || dw != width || dh != height);
            if (is_partial && (!slot->allocated || slot->width != width || slot->height != height)) {
                ok = 0;
            } else {
                if (!slot->allocated || slot->width != width || slot->height != height) {
                    uint8_t *nb = malloc(new_bytes);
                    if (nb) {
                        sk->overlay_total_bytes = sk->overlay_total_bytes - slot->cpu_bytes + new_bytes;
                        free(slot->cpu_rgba);
                        slot->cpu_rgba = nb;
                        slot->cpu_bytes = new_bytes;
                        slot->allocated = 1;
                        slot->width = width;
                        slot->height = height;
                        slot->pending_delete = 0;
                        slot->dirty_full = 1;
                        slot->dirty_sub = 0;
                        for (int32_t r = 0; r < height; r++) {
                            memcpy(slot->cpu_rgba + (size_t)r * (size_t)width * 4U,
                                   rgba_base + byte_offset + (size_t)r * (size_t)stride_bytes,
                                   (size_t)width * 4U);
                        }
                        ok = 1;
                    }
                } else {
                    for (int32_t r = 0; r < dh; r++) {
                        memcpy(slot->cpu_rgba + ((size_t)(dy + r) * (size_t)width + (size_t)dx) * 4U,
                               rgba_base + byte_offset + (size_t)r * (size_t)stride_bytes,
                               (size_t)dw * 4U);
                    }
                    if (!is_partial) {
                        slot->dirty_full = 1;
                        slot->dirty_sub = 0;
                    } else if (!slot->dirty_full) {
                        int32_t nx1 = dx + dw;
                        int32_t ny1 = dy + dh;
                        if (slot->dirty_sub) {
                            if (dx < slot->dx0) slot->dx0 = dx;
                            if (dy < slot->dy0) slot->dy0 = dy;
                            if (nx1 > slot->dx1) slot->dx1 = nx1;
                            if (ny1 > slot->dy1) slot->dy1 = ny1;
                        } else {
                            slot->dx0 = dx; slot->dy0 = dy;
                            slot->dx1 = nx1; slot->dy1 = ny1;
                            slot->dirty_sub = 1;
                        }
                    }
                    ok = 1;
                }
            }
        }
    }
    pthread_mutex_unlock(&sk->overlay_lock);
    sink_ctx_unref(sk);
    return ok;
}

void wlgpu_desktop_free_overlay(int32_t tex_id) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return;
    }
    pthread_mutex_lock(&sk->overlay_lock);
    if (tex_id == 0) {
        for (int i = 0; i < WLGPU_OVERLAY_MAX_SLOTS; i++) {
            struct desktop_overlay_slot *slot = &sk->overlays[i];
            free(slot->cpu_rgba);
            slot->cpu_rgba = NULL;
            slot->cpu_bytes = 0;
            slot->allocated = 0;
            slot->dirty_full = 0;
            slot->dirty_sub = 0;
            slot->pending_delete = 1;
        }
        sk->overlay_total_bytes = 0;
    } else if (tex_id >= 1 && tex_id <= WLGPU_OVERLAY_MAX_SLOTS) {
        struct desktop_overlay_slot *slot = &sk->overlays[tex_id - 1];
        if (sk->overlay_total_bytes >= slot->cpu_bytes) {
            sk->overlay_total_bytes -= slot->cpu_bytes;
        } else {
            sk->overlay_total_bytes = 0;
        }
        free(slot->cpu_rgba);
        slot->cpu_rgba = NULL;
        slot->cpu_bytes = 0;
        slot->allocated = 0;
        slot->dirty_full = 0;
        slot->dirty_sub = 0;
        slot->pending_delete = 1;
    }
    pthread_mutex_unlock(&sk->overlay_lock);
    sink_ctx_unref(sk);
}

/* Updates optional soft-cursor fallback state; NEVER signals comp_cv. */
void wlgpu_desktop_set_soft_cursor(float canvas_x, float canvas_y, int32_t hx, int32_t hy,
                                   const uint32_t *rgba, uint32_t w_px, uint32_t h_px, int visible) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_DESKTOP) {
        if (sk) sink_ctx_unref(sk);
        return;
    }
    pthread_mutex_lock(&sk->cursor_lock);
    sk->soft_cur_x = canvas_x;
    sk->soft_cur_y = canvas_y;
    sk->soft_cur_hx = hx;
    sk->soft_cur_hy = hy;
    sk->soft_cur_vis = visible ? 1 : 0;
    if (visible && rgba && w_px > 0 && h_px > 0 && w_px <= 256 && h_px <= 256) {
        size_t bytes = (size_t)w_px * (size_t)h_px * sizeof(uint32_t);
        int same = (sk->soft_cur_rgba && sk->soft_cur_w == w_px && sk->soft_cur_h == h_px &&
                    memcmp(sk->soft_cur_rgba, rgba, bytes) == 0);
        if (!same) {
            uint32_t *cp = malloc(bytes);
            if (cp) {
                memcpy(cp, rgba, bytes);
                free(sk->soft_cur_rgba);
                sk->soft_cur_rgba = cp;
                sk->soft_cur_w = w_px;
                sk->soft_cur_h = h_px;
                sk->soft_cur_dirty = 1;
            }
        }
    }
    pthread_mutex_unlock(&sk->cursor_lock);
    sink_ctx_unref(sk);
}

void wlgpu_stream_sink_set_layout_epoch(uint32_t epoch) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk) return;
    __atomic_store_n(&sk->layout_epoch, epoch, __ATOMIC_RELEASE);
    __atomic_store_n(&sk->force_resubmit, 1, __ATOMIC_RELEASE);
    sink_ctx_unref(sk);
}

int wlgpu_stream_sink_request_resubmit(void) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    int is_atlas = (sk->mode == WLGPU_SINK_MODE_ATLAS);
    if (is_atlas) {
        __atomic_store_n(&sk->force_resubmit, 1, __ATOMIC_RELEASE);
    }
    sink_ctx_unref(sk);
    return is_atlas;
}

void wlgpu_stream_sink_mark_dirty(void) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk) return;
    if (__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk->mode == WLGPU_SINK_MODE_ATLAS) {
            __atomic_store_n(&sk->dirty, 1, __ATOMIC_RELEASE);
        } else if (sk->mode == WLGPU_SINK_MODE_DESKTOP) {
            __atomic_store_n(&sk->content_dirty, 1, __ATOMIC_RELEASE);
        }
    }
    sink_ctx_unref(sk);
}

uint64_t wlgpu_stream_sink_submitted_count(void) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        return 0ULL;
    }
    uint64_t c = __atomic_load_n(&sk->submitted_count, __ATOMIC_ACQUIRE);
    sink_ctx_unref(sk);
    return c;
}

int wlgpu_stream_sink_lookup_meta(int64_t pts_us, uint32_t *out_epoch, int64_t *out_submit_mono_us) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    pthread_mutex_lock(&sk->meta_lock);
    int hit = wlgpu_stream_meta_lookup(&sk->meta, pts_us, out_epoch, out_submit_mono_us);
    pthread_mutex_unlock(&sk->meta_lock);
    sink_ctx_unref(sk);
    return hit;
}

int wlgpu_stream_sink_poll_timeout_ms(int64_t now_ns) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_ATLAS) {
        if (sk) sink_ctx_unref(sk);
        return -1;
    }
    int open = __atomic_load_n(&sk->open, __ATOMIC_ACQUIRE);
    int dirty = __atomic_load_n(&sk->dirty, __ATOMIC_ACQUIRE);
    int forced = __atomic_load_n(&sk->force_resubmit, __ATOMIC_ACQUIRE);
    int64_t next_ns = __atomic_load_n(&sk->next_submit_ns, __ATOMIC_ACQUIRE);
    sink_ctx_unref(sk);
    return wlgpu_stream_pace_poll_ms(open, dirty, forced, next_ns, now_ns);
}

int wlgpu_stream_sink_take_due(int64_t now_ns, uint32_t *out_epoch, int *out_was_forced) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_ATLAS || !__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE)) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    int dirty = __atomic_load_n(&sk->dirty, __ATOMIC_ACQUIRE);
    int forced = __atomic_load_n(&sk->force_resubmit, __ATOMIC_ACQUIRE);
    if (!dirty && !forced) { sink_ctx_unref(sk); return 0; }
    int64_t next_ns = __atomic_load_n(&sk->next_submit_ns, __ATOMIC_ACQUIRE);
    if (next_ns > 0 && now_ns < next_ns) { sink_ctx_unref(sk); return 0; }

    int got_d = __atomic_exchange_n(&sk->dirty, 0, __ATOMIC_ACQ_REL);
    int got_f = __atomic_exchange_n(&sk->force_resubmit, 0, __ATOMIC_ACQ_REL);
    if (!got_d && !got_f) { sink_ctx_unref(sk); return 0; }

    if (out_epoch) *out_epoch = __atomic_load_n(&sk->layout_epoch, __ATOMIC_ACQUIRE);
    if (out_was_forced) *out_was_forced = got_f ? 1 : 0;
    sink_ctx_unref(sk);
    return 1;
}

int wlgpu_stream_sink_composite(const struct wlgpu_stream_layer *layers, int nlayers,
                                uint32_t layout_epoch, int force_resubmit, int64_t now_ns) {
    struct wlgpu_sink_ctx *sk = sink_ctx_acquire_active();
    if (!sk || sk->mode != WLGPU_SINK_MODE_ATLAS) {
        if (sk) sink_ctx_unref(sk);
        return 0;
    }
    if (nlayers < 0) nlayers = 0;
    if (nlayers > WLGPU_STREAM_MAX_LAYERS) nlayers = WLGPU_STREAM_MAX_LAYERS;

    struct layer_snap snaps[WLGPU_STREAM_MAX_LAYERS];
    memset(snaps, 0, sizeof(snaps));
    for (int i = 0; i < nlayers; i++) snaps[i].acq_fd = -1;

    pthread_mutex_lock(&sk->op_lock);
    if (!__atomic_load_n(&sk->open, __ATOMIC_ACQUIRE) || sk->dpy == EGL_NO_DISPLAY) {
        pthread_mutex_unlock(&sk->op_lock);
        sink_ctx_unref(sk);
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
                s->stream_in_use++;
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

    uint64_t submitted = __atomic_load_n(&sk->submitted_count, __ATOMIC_ACQUIRE);
    if (nready == 0 && (submitted == 0ULL || !force_resubmit)) {
        pthread_mutex_unlock(&sk->op_lock);
        sink_ctx_unref(sk);
        return 0;
    }

    int64_t prev_next = __atomic_load_n(&sk->next_submit_ns, __ATOMIC_ACQUIRE);
    int64_t next_ns = wlgpu_stream_pace_next_ns(prev_next, now_ns, sk->fps);
    __atomic_store_n(&sk->next_submit_ns, next_ns, __ATOMIC_RELEASE);

    int ok = 0;
    int rel_fd = -1;
    int ndrawn = 0;
    int64_t pts_us = 0;
    int64_t submit_mono_us = 0;

    if (!g_egl.makeCurrent(sk->dpy, sk->surf, sk->surf, sk->ctx)) {
        if (!sk->err_logged) {
            sk->err_logged = 1;
            LOGW("wlgpu_stream: eglMakeCurrent failed on composite (err=0x%x)", g_egl.getError());
        }
        goto cleanup;
    }

    g_egl.glDisable(GL_SCISSOR_TEST);
    g_egl.glDisable(GL_BLEND);
    g_egl.glViewport(0, 0, sk->enc_w, sk->enc_h);
    g_egl.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    g_egl.glClear(GL_COLOR_BUFFER_BIT);

    if (nready > 0) {
        sk->cache_frame_seq++;
        g_egl.glEnable(GL_SCISSOR_TEST);
        g_egl.glActiveTexture(GL_TEXTURE0);
        g_egl.glEnableVertexAttribArray(0);
        g_egl.glEnableVertexAttribArray(1);

        for (int i = 0; i < nlayers; i++) {
            if (!snaps[i].valid) continue;
            const struct wlgpu_stream_layer *L = &layers[i];
            int32_t sc_x, sc_y, sc_w, sc_h, vp_x, vp_y, vp_w, vp_h;
            if (!wlgpu_stream_calc_gl_rects(sk->enc_w, sk->enc_h,
                                            L->tile_x, L->tile_y, L->tile_w, L->tile_h,
                                            L->dst_x, L->dst_y, L->dst_w, L->dst_h,
                                            &sc_x, &sc_y, &sc_w, &sc_h,
                                            &vp_x, &vp_y, &vp_w, &vp_h)) {
                continue;
            }

            sink_wait_acq_fd(sk, &snaps[i].acq_fd);

            GLuint layer_tex = 0;
            EGLImageKHR img = sink_get_cached_image_locked(sk, snaps[i].ahb, snaps[i].ahb_uid, &layer_tex);
            if (img == EGL_NO_IMAGE_KHR || !layer_tex) continue;

            int use_opaque = (L->opaque || snaps[i].slot_opaque);
            if (use_opaque) {
                g_egl.glDisable(GL_BLEND);
                g_egl.glUseProgram(sk->prog_opaque);
                g_egl.glUniform1i(sk->uni_tex_opaque, 0);
            } else {
                g_egl.glEnable(GL_BLEND);
                g_egl.glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                g_egl.glUseProgram(sk->prog_alpha);
                g_egl.glUniform1i(sk->uni_tex_alpha, 0);
            }

            float aw = snaps[i].w > 0 ? (float)snaps[i].w : 1.0f;
            float ah = snaps[i].h > 0 ? (float)snaps[i].h : 1.0f;
            float u0 = (float)snaps[i].sr.left / aw;
            float v0 = (float)snaps[i].sr.top / ah;
            float u1 = (float)snaps[i].sr.right / aw;
            float v1 = (float)snaps[i].sr.bottom / ah;
            if (u1 <= u0) { u0 = 0.0f; u1 = 1.0f; }
            if (v1 <= v0) { v0 = 0.0f; v1 = 1.0f; }

            const float verts[16] = {
                -1.0f, -1.0f, u0, v1,
                 1.0f, -1.0f, u1, v1,
                -1.0f,  1.0f, u0, v0,
                 1.0f,  1.0f, u1, v0,
            };

            g_egl.glScissor(sc_x, sc_y, sc_w, sc_h);
            g_egl.glViewport(vp_x, vp_y, vp_w, vp_h);
            g_egl.glBindTexture(GL_TEXTURE_EXTERNAL_OES, layer_tex);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            g_egl.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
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

        if (ndrawn > 0) {
            if (sk->has_dup_fence) {
                EGLSyncKHR rsync = g_egl.createSyncKHR(sk->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
                if (rsync != EGL_NO_SYNC_KHR) {
                    g_egl.glFlush();
                    int fd = g_egl.dupNativeFenceFDANDROID(sk->dpy, rsync);
                    g_egl.destroySyncKHR(sk->dpy, rsync);
                    if (fd >= 0) rel_fd = fd;
                }
            }
            if (rel_fd < 0) {
                g_egl.glFinish();
            }
        }
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t mono_ns = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    submit_mono_us = mono_ns / 1000LL;
    pts_us = submit_mono_us;
    if (pts_us * 1000LL <= sk->last_pts_ns) {
        pts_us = (sk->last_pts_ns / 1000LL) + 1LL;
    }
    int64_t pts_ns = pts_us * 1000LL;
    sk->last_pts_ns = pts_ns;

    if (g_egl.presentationTimeANDROID) {
        g_egl.presentationTimeANDROID(sk->dpy, sk->surf, (EGLnsecsANDROID)pts_ns);
    }
    ok = (g_egl.swapBuffers(sk->dpy, sk->surf) == EGL_TRUE);
    if (!ok && !sk->err_logged) {
        sk->err_logged = 1;
        LOGW("wlgpu_stream: eglSwapBuffers failed (err=0x%x)", g_egl.getError());
    }

    sink_prune_img_cache_locked(sk);
    g_egl.makeCurrent(sk->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    if (ok) {
        pthread_mutex_lock(&sk->meta_lock);
        wlgpu_stream_meta_record(&sk->meta, pts_us, layout_epoch, submit_mono_us);
        pthread_mutex_unlock(&sk->meta_lock);
        __atomic_fetch_add(&sk->submitted_count, 1ULL, __ATOMIC_RELEASE);
    }

cleanup:
    {
        int do_wake = 0;
        int rem_drawn = ndrawn;
        for (int i = 0; i < nlayers; i++) {
            close_fd_p(&snaps[i].acq_fd);
            if (!snaps[i].valid) continue;
            struct wlgpu_win *gw = layers[i].gw;
            if (gw) {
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
                if (snaps[i].slot_idx >= 0 && snaps[i].slot_idx < GPU_SLOTS) {
                    struct gpu_slot *s = &gw->slots[snaps[i].slot_idx];
                    if (s->stream_in_use > 0) s->stream_in_use--;
                    if (!gw->destroyed && s->ahb == snaps[i].ahb && s->ahb_uid == snaps[i].ahb_uid &&
                        layer_rel >= 0) {
                        close_fd_p(&s->sf_rel_fd);
                        s->sf_rel_fd = layer_rel;
                        layer_rel = -1;
                    }
                    if (!gw->destroyed && ok) {
                        gw->tx_done_us = (uint64_t)pts_us;
                        gw->tx_done_seq++;
                        if (gw->ext_wake) { gw->ext_wake = 0; do_wake = 1; }
                    }
                    if (!gw->destroyed && s->stream_in_use == 0) {
                        if (gw->want_wake) { gw->want_wake = 0; do_wake = 1; }
                        pthread_cond_signal(&gw->cond);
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
        pthread_mutex_unlock(&sk->op_lock);
        sink_ctx_unref(sk);
        if (do_wake) {
            void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
            if (cb) cb();
        }
    }
    return ok ? 1 : 0;
}
