/*
 * Minimal zero-dependency rootless Wayland server for Oronix.
 * Shared system headers, compat macros, capacities, enums, and structs.
 *
 * shortcut: wl_data_device cancels guest-initiated start_drag (host-to-guest DnD v3 COPY-only
 * is supported, up to MAX_DND_DROPS in-flight drops); clipboard bridges plain UTF-8 with Android
 * ClipboardManager (client-to-client supports arbitrary MIME types); all surface layers
 * present via API 29+ ASurfaceControl.
 */
#ifndef ORONIX_WL_TYPES_H
#define ORONIX_WL_TYPES_H

#define _GNU_SOURCE
#include "wlgpu.h"
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#elif defined(__x86_64__)
#define __NR_memfd_create 319
#endif
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002U
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#define F_SEAL_SEAL 0x0001
#define F_SEAL_SHRINK 0x0002
#define F_SEAL_GROW 0x0004
#define F_SEAL_WRITE 0x0008
#endif
#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x0010
#endif
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

#include "wl_log.h"
#define LOGI(...) wl_log_write(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) wl_log_write(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)
#define LOGE(...) wl_log_write(ANDROID_LOG_ERROR, "OronixWL", __VA_ARGS__)

#define MAX_CLIENTS      32
#define MAX_WINS         64
#define MAX_POPUPS       32
#define MAX_OBJS         65536
#define MAX_SRV_OBJS     128
#define WL_SERVER_ID_START 0xff000000U
#define MAX_FDS          128
#define MAX_PENDING_RELS 128
#define MAX_IN_BUF       (4 * 1024 * 1024)
#define MAX_OUT_BUF      (4 * 1024 * 1024)
#define MAX_MIMES        16
#define MAX_CLIP_MIMES   64
#define MAX_HOST_CLIP_FILES 4
#define MAX_MIME_LEN     96
#define MAX_CLIP_BYTES   (1024 * 1024)
#define MAX_CLIP_IMG_BYTES (16 * 1024 * 1024)
#define CLIP_READ_BUDGET (256 * 1024)
#define CLIP_READ_IDLE_MS 5000U
#define CLIP_READ_TOTAL_MS 15000U
#define MAX_CLIP_WRITES  16
#define CLIP_FILE_CHUNK  32768
#define MAX_DND_DROPS    4
#define MAX_DND_MEM_BYTES (4 * 1024 * 1024)
#define MAX_TOUCH_PTS    16
#define MAX_ACT_TOKENS   16
#define MAX_SUB_DEPTH    32
#define DMABUF_BASE_Z    1000
#define POPUP_BASE_Z     20000
#define POPUP_Z_STRIDE   512
#define CURSOR_Z         100000
#define MAX_CURSOR_DIM   256
#define WL_CURSOR_UNSET  0
#define WL_CURSOR_CUSTOM 1
#define WL_CURSOR_HIDDEN 2
#define WL_CURSOR_SRC_POINTER 0
#define WL_CURSOR_SRC_TABLET  1
#define WL_TABLET_CURSOR_AUTO    0
#define WL_TABLET_CURSOR_RETICLE 1
#define WIN_FLAG_UNMAXIMIZED 1
#define WIN_FLAG_EXTERNAL_VSYNC 2
#define WL_MODAL_LEGACY_UNKNOWN 0
#define WL_MODAL_EXPLICIT_FALSE 1
#define WL_MODAL_EXPLICIT_TRUE  2
#define WL_HUD_MODE_NONE        0U
#define WL_HUD_MODE_DMABUF      1U
#define WL_HUD_MODE_SC_SHM      2U
#define WL_HUD_TOP_MODE_SHIFT   0
#define WL_HUD_SUB_MODE_SHIFT   2
#define WL_VIRT_MOD_SHIFT 0x01U
#define WL_VIRT_MOD_CTRL  0x04U
#define WL_VIRT_MOD_ALT   0x08U
#define WL_VIRT_MOD_SUPER 0x40U
#define WL_VIRT_MOD_MASK  (WL_VIRT_MOD_SHIFT | WL_VIRT_MOD_CTRL | WL_VIRT_MOD_ALT | WL_VIRT_MOD_SUPER)
#define WL_VIRT_MOD_COUNT 4

#define WL_DECO_MODE_UNSET   0U
#define WL_DECO_MODE_CLIENT  1U
#define WL_DECO_MODE_SERVER  2U

#define WL_TOPLEVEL_REQ_MOVE             1
#define WL_TOPLEVEL_REQ_RESIZE           2
#define WL_TOPLEVEL_REQ_SHOW_MENU        3
#define WL_TOPLEVEL_REQ_SET_MAXIMIZED    4
#define WL_TOPLEVEL_REQ_UNSET_MAXIMIZED  5
#define WL_TOPLEVEL_REQ_SET_FULLSCREEN   6
#define WL_TOPLEVEL_REQ_UNSET_FULLSCREEN 7
#define WL_TOPLEVEL_REQ_SET_MINIMIZED    8

/* Aligned with DesktopHost.WIN_STATE_* (frozen SPI v1) */
#define WL_DESK_STATE_ACTIVATED    (1U << 0)
#define WL_DESK_STATE_MAXIMIZED    (1U << 1)
#define WL_DESK_STATE_FULLSCREEN   (1U << 2)
#define WL_DESK_STATE_RESIZING     (1U << 3)
#define WL_DESK_STATE_TILED_LEFT   (1U << 4)
#define WL_DESK_STATE_TILED_RIGHT  (1U << 5)
#define WL_DESK_STATE_TILED_TOP    (1U << 6)
#define WL_DESK_STATE_TILED_BOTTOM (1U << 7)
#define WL_DESK_STATE_CULLED       (1U << 8)
#define WL_DESK_STATE_CSD_CROP     (1U << 9)

/* Aligned with DesktopHost.CURSOR_* (frozen SPI v1) */
#define WL_DESK_CURSOR_CLIENT      0
#define WL_DESK_CURSOR_ARROW       1
#define WL_DESK_CURSOR_RESIZE_EW   2
#define WL_DESK_CURSOR_RESIZE_NS   3
#define WL_DESK_CURSOR_RESIZE_NWSE 4
#define WL_DESK_CURSOR_RESIZE_NESW 5
#define WL_DESK_CURSOR_GRAB        6

enum global_name {
    G_COMPOSITOR = 1,
    G_SHM        = 2,
    G_XDG_BASE   = 3,
    G_SEAT       = 4,
    G_OUTPUT     = 5,
    G_DECO_MGR   = 6,
    G_SUBCOMP    = 7,
    G_DATA_MGR   = 8,
    G_DMABUF     = 9,
    G_FRAC_SCALE = 10,
    G_VIEWPORTER = 11,
    G_TEXT_INPUT = 12,
    G_DATA_CTRL  = 13,
    G_ACTIVATION = 14,
    G_TABLET_MGR = 15,
    G_REL_PTR    = 16,
    G_PTR_CONSTR = 17,
    G_XDG_DIALOG = 18,
    G_PTR_GESTURES = 19,
    G_WLR_DATA_CTRL = 20,
    G_PRIM_SEL   = 21,
    G_PRESENTATION = 22,
};

enum obj_type {
    OBJ_NONE = 0,
    OBJ_DISPLAY,
    OBJ_REGISTRY,
    OBJ_COMPOSITOR,
    OBJ_SURFACE,
    OBJ_REGION,
    OBJ_SHM,
    OBJ_SHM_POOL,
    OBJ_BUFFER,
    OBJ_XDG_BASE,
    OBJ_XDG_POS,
    OBJ_XDG_SURFACE,
    OBJ_XDG_TOPLEVEL,
    OBJ_XDG_POPUP,
    OBJ_XDG_DIALOG_MGR,
    OBJ_XDG_DIALOG,
    OBJ_SEAT,
    OBJ_POINTER,
    OBJ_KEYBOARD,
    OBJ_TOUCH,
    OBJ_OUTPUT,
    OBJ_DECO_MGR,
    OBJ_DECO,
    OBJ_SUBCOMP,
    OBJ_SUBSURFACE,
    OBJ_DATA_MGR,
    OBJ_DATA_DEV,
    OBJ_DATA_SRC,
    OBJ_DATA_OFFER,
    OBJ_DC_OFFER,
    OBJ_DND_OFFER,
    OBJ_PRIM_MGR,
    OBJ_PRIM_DEV,
    OBJ_PRIM_SRC,
    OBJ_PRIM_OFFER,
    OBJ_DC_PRIM_OFFER,
    OBJ_DMABUF,
    OBJ_DMABUF_PARAMS,
    OBJ_FRAC_SCALE_MGR,
    OBJ_FRAC_SCALE,
    OBJ_VIEWPORTER,
    OBJ_VIEWPORT,
    OBJ_TEXT_INPUT_MGR,
    OBJ_TEXT_INPUT,
    OBJ_ACTIVATION,
    OBJ_ACTIVATION_TOKEN,
    OBJ_TABLET_MGR,
    OBJ_TABLET_SEAT,
    OBJ_TABLET,
    OBJ_TABLET_TOOL,
    OBJ_REL_PTR_MGR,
    OBJ_REL_PTR,
    OBJ_PTR_CONSTR,
    OBJ_LOCKED_PTR,
    OBJ_CONFINED_PTR,
    OBJ_PTR_GESTURE_MGR,
    OBJ_PTR_GESTURE_SWIPE,
    OBJ_PTR_GESTURE_PINCH,
    OBJ_PTR_GESTURE_HOLD,
    OBJ_PRESENTATION,
};

#define MAX_PRES_FBS 4
#define WL_MAX_FRAME_CBS 16

/* Standard Wayland core protocol error codes (wayland.xml) */
#define WL_SHM_ERROR_INVALID_FORMAT    0U
#define WL_SHM_ERROR_INVALID_STRIDE    1U
#define WL_SHM_ERROR_INVALID_FD        2U
#define WL_SURFACE_ERROR_INVALID_SCALE 0U

struct wl_pres_info {
    uint32_t output_id;
    uint64_t sec;
    uint32_t nsec;
    uint32_t refresh_ns;
    uint64_t seq;
    uint32_t flags;
};

struct shm_map {
    int refs;
    uint8_t *data;
    size_t size;
};

struct shm_pool {
    int refs;
    int fd;
    struct shm_map *map;
};

struct shm_buf {
    int refs;
    int is_dmabuf;
    struct wlgpu_buf *gpu;
    struct shm_pool *pool;
    uint32_t offset;
    uint32_t w, h, stride;
    uint32_t format; /* wl_shm: 0=ARGB8888, 1=XRGB8888; dmabuf: DRM fourcc */
};

struct cursor_pix {
    int refs; /* atomic refcount */
    uint32_t w, h;
    uint32_t rgba[]; /* premultiplied RGBA8888, w * h pixels */
};

struct dmabuf_params {
    int fd;
    uint32_t offset, stride;
    uint64_t modifier;
    int bad;
};

struct wl_region {
    int empty;
    int exact_rect; /* 1 iff region is provably exact single rect [x, x+w) x [y, y+h) */
    int64_t x, y, w, h;
};

#define PTR_CONSTR_LOCK         1
#define PTR_CONSTR_CONFINE      2
#define PTR_LIFETIME_ONESHOT    1
#define PTR_LIFETIME_PERSISTENT 2

#define PTR_GESTURE_NONE        0
#define PTR_GESTURE_SWIPE       1
#define PTR_GESTURE_PINCH       2
#define PTR_GESTURE_HOLD        3

struct wl_ptr_constraint {
    uint32_t id;
    uint32_t surf_id;
    uint32_t ptr_id;
    uint8_t kind;
    uint8_t lifetime;
    uint8_t active;
    uint8_t defunct;
    int has_region;
    struct wl_region region;
    int has_pending_region;
    int p_has_region;
    struct wl_region p_region;
    int has_hint;
    int32_t hint_fx, hint_fy;
    int has_pending_hint;
    int32_t p_hint_fx, p_hint_fy;
};

struct xdg_pos {
    int32_t w, h;
    int32_t ax, ay, aw, ah;
    int32_t ox, oy;
    uint32_t anchor, gravity, constraint;
};

struct wl_sub_list {
    uint32_t *ids;
    int n, cap;
};

struct wl_sub {
    uint32_t id;
    uint32_t surf_id;
    uint32_t parent_id;
    int sync;
    int32_t p_x, p_y, c_x, c_y;
    int has_p_pos;
    int has_cached;
    int has_sync_cached;
    int has_cached_buf;
    struct shm_buf *cached_buf;
    uint32_t cached_buf_id;
    uint32_t cached_frame_cbs[WL_MAX_FRAME_CBS];
    int cached_frame_cb_n;
    uint32_t cached_pres_fb[MAX_PRES_FBS];
    int cached_pres_n;
    int has_cached_src;
    int32_t ch_sx, ch_sy, ch_sw, ch_sh;
    int has_cached_dst;
    int32_t ch_dw, ch_dh;
    int has_cached_scale;
    int32_t ch_scale;
    int has_cached_input;
    int ch_input_empty;
    int has_cached_opaque;
    struct wl_region ch_opaque_reg;
    int32_t z_order;
    struct shm_buf *mb_buf;
    uint32_t mb_buf_id;
    int32_t mb_sx, mb_sy, mb_sw, mb_sh;
    uint32_t mb_ts_ms;
    uint32_t mb_pres_fb[MAX_PRES_FBS];
    int mb_pres_n;
};

struct wl_surf {
    uint32_t id;
    int win_idx;   /* -1 if no toplevel */
    int popup_idx; /* -1 if no popup */
    struct wl_sub *sub;
    struct wlgpu_win *sub_layer;
    int sub_mapped;
    uint32_t c_bw, c_bh;
    int has_pending_buf;
    struct shm_buf *pending_buf;
    uint32_t pending_buf_id;
    uint32_t pending_frame_cbs[WL_MAX_FRAME_CBS];
    int pending_frame_cb_n;
    uint32_t committed_frame_cbs[WL_MAX_FRAME_CBS];
    int committed_frame_cb_n;
    uint32_t p_pres_fb[MAX_PRES_FBS];
    int p_pres_n;
    uint32_t c_pres_fb[MAX_PRES_FBS];
    int c_pres_n;
    uint32_t frac_scale_id;
    int32_t last_frac_scale;
    int32_t last_pref_scale;
    int pref_transform_sent;
    uint32_t viewport_id;
    int has_pending_src;
    int32_t p_sx, p_sy, p_sw, p_sh;
    int32_t c_sx, c_sy, c_sw, c_sh;
    int has_pending_dst;
    int32_t p_dw, p_dh;
    int32_t c_dw, c_dh;
    int has_pending_geom;
    int32_t p_gx, p_gy, p_gw, p_gh;
    int32_t c_gx, c_gy, c_gw, c_gh;
    int has_pending_input;
    int p_input_empty, c_input_empty;
    int has_pending_opaque;
    struct wl_region p_opaque_reg;
    struct wl_region c_opaque_reg;
    int32_t scale;
    int has_pending_scale;
    int32_t p_scale;
    struct wl_sub_list p_stack, c_stack;
    int stack_dirty;
    int has_role;
    uint8_t is_cursor;
    uint8_t cursor_output_entered;
    uint8_t cursor_has_buf;
    int32_t p_off_x, p_off_y;
    struct cursor_pix *cursor_pix;
    struct shm_buf *cursor_dmabuf;
    uint32_t cursor_dmabuf_id;
    uint32_t cursor_buf_ver;
};

struct touch_pt {
    int active;
    int32_t pid;
    uint32_t surf_id;
    float ox, oy; /* target surface origin in virtual pixels */
    int popup_id;
    uint8_t on_popup; /* 1 when touch down targeted an inline/separate popup (raw tile coords) */
};

struct wl_win {
    int in_use;
    int win_id;
    int parent_win_id;
    int client_idx;
    uint32_t surf_id;
    uint32_t xdg_surf_id;
    uint32_t toplevel_id;
    uint32_t deco_id;
    uint32_t dialog_id;
    uint8_t dialog_modal;
    int mapped;      /* initial commit received, Activity requested */
    int configured;  /* first xdg_surface.configure sent */
    int focused;
    int ptr_locked;           /* active zwp_locked_pointer_v1 targeting this window */
    int ptr_lock_reported;    /* last state emitted via CB_PTR_LOCK */
    int stream_ptr_locked;    /* host (Aquicast browser) confirmed DOM Pointer Lock active */
    int ptr_constrained;      /* active locked or confined pointer constraint targeting this window */
    int ptr_constr_inhibited; /* host forced escape (Ctrl+Alt+G); blocks auto re-lock until click or refocus */
    uint32_t saved_ptr_surf;
    int32_t saved_ptr_fx, saved_ptr_fy;
    int has_saved_ptr;
    float last_ptr_x, last_ptr_y;
    uint8_t has_last_ptr;
    ANativeWindow *nw;
    struct wlgpu_win *gpu;
    uint32_t geom_gen;
    uint32_t attach_seq;
    int attach_pending;
    int needs_attach_flush;
    int needs_resync;
    struct shm_buf *mb_buf;
    uint32_t mb_buf_id;
    int32_t mb_sx, mb_sy, mb_sw, mb_sh;
    uint32_t mb_ts_ms;
    uint32_t mb_pres_fb[MAX_PRES_FBS];
    int mb_pres_n;
    int32_t phys_w, phys_h;
    int32_t disp_w, disp_h;
    int32_t scale120; /* 120 = 1.0x (wp_fractional_scale_v1 units) */
    float refresh_hz; /* per-window target refresh rate; <=0 falls back to g_disp_refresh_mhz */
    int external_vsync;
    int ext_vsync_armed;
    uint64_t ext_vsync_last_us;
    uint64_t ext_vsync_next_us;
    uint32_t ext_tx_seen_seq;
    int stream_active;
    int stream_culled;
    int stream_slot;
    int32_t stream_tile_x, stream_tile_y, stream_tile_w, stream_tile_h;
    int stream_fit_active;
    int32_t stream_fit_x, stream_fit_y, stream_fit_w, stream_fit_h;
    int32_t stream_fit_src_w, stream_fit_src_h;
    int stream_saved_valid;
    int32_t stream_saved_disp_w, stream_saved_disp_h;
    int32_t stream_saved_phys_w, stream_saved_phys_h;
    int32_t stream_saved_scale120;
    int stream_saved_unmaximized;
    float stream_saved_refresh_hz;
    int unmaximized;
    int32_t last_client_w, last_client_h;
    uint32_t last_dnd_drop_ms;
    int has_dnd_drop;
    char title[256];
    char app_id[128];
    struct touch_pt touches[MAX_TOUCH_PTS];
    uint32_t hud_top_frames;
    uint32_t hud_sub_frames;
    uint32_t hud_mode_flags;
    uint8_t  deco_bound;        /* 1=client bound zxdg_toplevel_decoration_v1 */
    uint8_t  deco_client_req;   /* 0=unset, 1=CLIENT_SIDE, 2=SERVER_SIDE */
    uint8_t  deco_mode_sent;    /* negotiated decoration mode sent: 1=CSD, 2=SSD */
    uint8_t  stream_is_desktop; /* 1=Desktop compositor mode, 0=Aquicast Atlas */
    uint32_t wm_states;         /* Desktop state bitmask (WL_DESK_STATE_*) */
    int32_t  min_w, min_h;      /* xdg_toplevel.set_min_size (logical px, 0=unbounded) */
    int32_t  max_w, max_h;      /* xdg_toplevel.set_max_size (logical px, 0=unbounded) */
    int32_t  desk_x, desk_y;    /* Desktop canvas physical origin (synced by SubmitScene) */
    int32_t  desk_w, desk_h;    /* Desktop canvas physical size */
    uint8_t  first_frame_logged; /* 1 after one-shot first presented frame diagnostic logged */
};

struct wl_popup {
    int in_use;
    int popup_id;
    int client_idx;
    int win_idx;
    int parent_popup_idx;
    uint32_t surf_id;
    uint32_t xdg_surf_id;
    uint32_t popup_obj_id;
    int mapped;
    int done_sent;
    int grabbed;
    uint32_t order;
    int32_t z_base;
    int32_t rel_x, rel_y;
    int32_t abs_x, abs_y;
    int32_t log_w, log_h;
    int32_t phys_x, phys_y, phys_w, phys_h;
    struct wlgpu_win *gpu;
    uint32_t geom_gen;
    int needs_attach_flush;
    int needs_resync;
    int has_held;
    struct shm_buf *held_buf;
    uint32_t held_buf_id;
    int32_t held_sx, held_sy, held_sw, held_sh;
    uint32_t held_pres_fb[MAX_PRES_FBS];
    int held_pres_n;
};

struct wl_data_src {
    char mimes[MAX_CLIP_MIMES][MAX_MIME_LEN];
    int nmimes;
};

struct wl_host_clip_file {
    char mime[MAX_MIME_LEN];
    char path[256];
};

struct wl_tablet_tool {
    uint32_t tool_id;
    uint32_t tablet_id;
    uint8_t tool_kind; /* 0=pen, 1=eraser */
    uint32_t focused_surf;
    uint32_t prox_in_serial;
    uint32_t cursor_surf_id;
    int32_t cursor_hx, cursor_hy;
    uint8_t cursor_mode; /* WL_CURSOR_UNSET / WL_CURSOR_CUSTOM / WL_CURSOR_HIDDEN */
    int tip_down;
    uint32_t btns; /* bit0=BTN_STYLUS, bit1=BTN_STYLUS2 */
    uint32_t grab_surf;
    float grab_ox, grab_oy;
    int grab_popup;
};

struct srv_obj {
    uint32_t id;
    uint8_t type;
    uint8_t ver;
    uint32_t gen;
    int is_host;
    int src_cidx;
    uint32_t src_id;
    struct wl_tablet_tool *tool;
};

struct wl_sel {
    int kind; /* 0=none, 1=client, 2=host */
    uint32_t gen;
    int src_cidx;
    uint32_t src_id;
    char mimes[MAX_CLIP_MIMES][MAX_MIME_LEN];
    int nmimes;
    int sync_started;
};

struct clip_read {
    int fd;
    int is_file;
    int out_fd;
    uint32_t gen;
    uint8_t aborted;
    uint8_t *buf;
    size_t len, cap;
    char mime[MAX_MIME_LEN];
    char tmp_path[256];
    char final_path[256];
    uint64_t start_ms;
    uint64_t last_rx_ms;
};

struct clip_write {
    int fd;
    int src_fd; /* -1 for in-memory writes, >= 0 for streaming from host file */
    uint8_t *buf;
    size_t len, off, cap;
};

struct wl_dnd_hover {
    int active;
    int win_idx;
    int win_id;
    int client_idx;
    uint32_t target_surf;
    uint32_t data_dev_id;
    uint8_t data_dev_ver;
    uint32_t offer_id;
    uint32_t enter_serial;
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    int nmimes;
    int accepted;
    int rejected;
    int received_during_hover;
    char accepted_mime[MAX_MIME_LEN];
    uint32_t client_dnd_actions;
    uint32_t selected_action;
    float ox_px, oy_px;
    int32_t last_fx, last_fy;
};

struct wl_dnd_entry {
    char mime[MAX_MIME_LEN];
    uint8_t *data;
    size_t len;
    char *file_path;
};

struct wl_dnd_drop {
    int in_use;
    int finished;
    uint32_t gen;
    uint32_t seq;
    int client_idx;
    uint32_t offer_id;
    struct wl_dnd_entry entries[MAX_MIMES];
    int nentries;
};

struct wl_text_input {
    uint32_t id;
    uint32_t focused_surf;
    uint32_t serial;
    int p_state; /* 0=none, 1=enable, -1=disable */
    int enabled;
    int has_preedit;
    int has_p_content;
    uint32_t p_hint, p_purpose;
    uint32_t hint, purpose;
    int has_p_surr;
    uint8_t *p_surr;
    size_t p_surr_len;
    int32_t p_cursor, p_anchor;
    uint32_t p_cause;
    int has_p_cur, has_cur;
    int32_t p_cx, p_cy, p_cw, p_ch;
    int32_t cx, cy, cw, ch;
};

struct pending_rel {
    int fd;
    int cidx; /* -1 after owning client disconnects; keeps buf ref alive until GPU read finishes */
    uint32_t buf_id;
    struct shm_buf *buf;
};

struct wl_obj {
    uint8_t type;
    uint8_t ver;
    void *ptr;
    uint32_t aux; /* linked object id */
};

struct out_fd_entry {
    size_t pos;
    int fd;
};

struct wl_client {
    int in_use;
    int fd;
    int dead;
    pid_t pid;
    uint8_t *in_buf;
    size_t in_len, in_cap;
    int in_fds[MAX_FDS];
    int in_nfds;

    uint8_t *out_buf;
    size_t out_len, out_cap;
    struct out_fd_entry out_fds[MAX_FDS];
    int out_nfds;

    struct wl_obj *objs;
    uint32_t objs_cap;
    uint32_t objs_hi;
    struct srv_obj *srv_objs;
    uint32_t next_srv_id;

    uint32_t focused_kb_surf;
    uint32_t focused_ptr_surf;
    uint32_t ptr_enter_serial;
    uint32_t cursor_surf_id;
    int32_t cursor_hx, cursor_hy;
    uint8_t cursor_mode; /* WL_CURSOR_UNSET / CUSTOM / HIDDEN */
    int ptr_grab_popup_id;
    int ptr_pos_valid;
    int32_t ptr_fx, ptr_fy;
    int ptr_view_valid;
    float ptr_view_x, ptr_view_y;
    int ptr_view_win_id;
    int ptr_view_popup_id;
    uint8_t ptr_view_fit;
    uint32_t mods_depressed;
    uint32_t phys_mods_depressed;
    uint32_t virt_mods_depressed;
    uint32_t virt_keys_down;
    uint32_t virt_wire_keys[WL_VIRT_MOD_COUNT];
    uint32_t mods_locked;
    uint32_t keys_down[32];
    int nkeys_down;
    uint32_t ptr_btns[8];
    int nptr_btns;
    uint8_t gesture_kind;
    uint32_t gesture_surf;
    uint32_t gesture_fingers;
    uint32_t last_sel_gen;
    int sel_sent_focused;
    uint32_t last_prim_sel_gen;
    int prim_sel_sent_focused;
    int32_t last_output_scale;
    uint32_t primary_output_id;
    int pres_fb_inflight;
    uint8_t has_xdg_dialog_mgr;
    uint8_t is_box64; /* Box64 0.4.4 omits zwlr/ext data-control, primary-selection & wl_data_source listeners */
};

/* Pending callbacks emitted after dropping g_lock */
enum cb_kind {
    CB_OPEN = 1, CB_CLOSE = 2, CB_TITLE = 3, CB_VSYNC = 4, CB_APP_ID = 13, CB_ACTIVATE = 14,
    CB_PARENT = 15, CB_CLIENT_SIZE = 16,
    CB_POPUP_OPEN = 5, CB_POPUP_CLOSE = 6,
    CB_CLIP_SET = 8, CB_IME_STATE = 9, CB_IME_SURR = 10, CB_IME_CURSOR = 11,
    CB_PTR_LOCK = 17,
    CB_MODAL = 18,
    CB_CLIP_FILE = 19,
    CB_DECO_MODE = 20,
    CB_TOPLEVEL_REQ = 21,
    CB_TOPLEVEL_LIMITS = 22,
    CB_DESKTOP_VSYNC = 23,
    CB_WM_CLIENT_STATE = 24,
    CB_WM_FOCUSED_WIN = 25,
    CB_WM_WIN_ACTION = 26,
    CB_WM_HOST_ACTION = 27,
};
struct java_cb {
    enum cb_kind kind;
    int win_id;
    int32_t i0, i1, i2, i3, i4;
    char a[256];
    char b[128];
    uint8_t *bytes;
    size_t blen;
};
#define MAX_CBS 128

struct msg_buf {
    uint8_t b[1024];
    size_t n;
};

struct surf_host {
    struct wl_surf *root;
    struct wl_win *win;
    ANativeWindow *nw;
    int32_t s120;
    int32_t raw_s120;
    int win_id;
    int32_t ox, oy; /* cumulative logical offset from root */
    int32_t disp_ox, disp_oy; /* Display-px host origin (popup->phys_x/y for popups, 0 for toplevels) */
    int32_t base_z;
    int mapped;
};

struct wl_soft_cursor {
    int enabled;
    int win_id;
    int pos_init;
    float x, y;
    uint32_t pos_seq;
    int visible;
    int needs_sync;
    int needs_move;
    int active_src;          /* WL_CURSOR_SRC_POINTER or WL_CURSOR_SRC_TABLET */
    uint32_t active_tool_id; /* server-allocated OBJ_TABLET_TOOL id when active_src == TABLET */
    int tablet_cursor_mode;  /* 0=AUTO, 1=FORCE_RETICLE (persists across setSoftCursor toggles; cleared on cursor_reset_on_stop) */
    struct wlgpu_win *gpu;
    ANativeWindow *attached_nw;
    int uploaded_kind; /* 0=none, 1=default, 2=custom_pix, 3=custom_dmabuf, 4=tablet_reticle */
    int uploaded_cidx;
    uint32_t uploaded_surf_id;
    uint32_t uploaded_ver;
    int32_t uploaded_dw, uploaded_dh;
    int32_t uploaded_hx_d, uploaded_hy_d;
    struct cursor_pix *def_pix;
    int32_t def_size_px;
    struct cursor_pix *reticle_pix;
    int32_t reticle_size_px;
};

struct gw_list {
    struct wlgpu_win *inline_buf[64];
    struct wlgpu_win **items;
    int n, cap;
};

#endif
