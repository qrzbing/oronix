/*
 * Minimal zero-dependency rootless Wayland server for Oronix.
 * Maps each xdg_toplevel 1:1 to a native Android Activity Surface (ANativeWindow),
 * xdg_popup to non-focusable PopupWindow, and wl_subsurface to child ASurfaceControl.
 *
 * shortcut: wl_data_device cancels guest-initiated start_drag (host-to-guest DnD v3 COPY-only
 * is supported, up to MAX_DND_DROPS in-flight drops); clipboard bridges plain UTF-8 with Android
 * ClipboardManager (client-to-client supports arbitrary MIME types); wl_subsurface rendering
 * requires API 29+ ASurfaceControl.
 */
#ifndef ORONIX_WLBRIDGE_PRIV_H
#define ORONIX_WLBRIDGE_PRIV_H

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
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)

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
#define MAX_MIME_LEN     96
#define MAX_CLIP_BYTES   (1024 * 1024)
#define MAX_CLIP_WRITES  16
#define CLIP_FILE_CHUNK  32768
#define MAX_DND_DROPS    4
#define MAX_DND_MEM_BYTES (4 * 1024 * 1024)
#define MAX_TOUCH_PTS    16
#define MAX_ACT_TOKENS   16
#define MAX_SUB_DEPTH    32
#define DMABUF_BASE_Z    1000
#define WIN_FLAG_UNMAXIMIZED 1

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
};

struct shm_pool {
    int refs;
    int fd;
    size_t size;
    uint8_t *data;
};

struct shm_buf {
    int refs;
    int is_dmabuf;
    struct wlgpu_buf *gpu;
    struct shm_pool *pool;
    uint32_t offset;
    uint32_t w, h, stride;
    uint32_t format; /* 0 = ARGB8888, 1 = XRGB8888 */
};

struct dmabuf_params {
    int fd;
    uint32_t offset, stride;
    uint64_t modifier;
    int bad;
};

struct wl_region {
    int empty;
    int32_t x, y, w, h;
};

#define PTR_CONSTR_LOCK         1
#define PTR_CONSTR_CONFINE      2
#define PTR_LIFETIME_ONESHOT    1
#define PTR_LIFETIME_PERSISTENT 2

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
    int has_cached_buf;
    struct shm_buf *cached_buf;
    uint32_t cached_buf_id;
    uint32_t cached_frame_cb;
    int has_cached_src;
    int32_t ch_sx, ch_sy, ch_sw, ch_sh;
    int has_cached_dst;
    int32_t ch_dw, ch_dh;
    int has_cached_scale;
    int32_t ch_scale;
    int has_cached_input;
    int ch_input_empty;
    int32_t z_order;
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
    uint32_t pending_frame_cb;
    uint32_t committed_frame_cb;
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
    int32_t scale;
    int has_pending_scale;
    int32_t p_scale;
    struct wl_sub_list p_stack, c_stack;
    int stack_dirty;
    int has_role;
};

struct touch_pt {
    int active;
    int32_t pid;
    uint32_t surf_id;
    float ox, oy; /* target surface origin in virtual pixels */
    int popup_id;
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
    int mapped;      /* initial commit received, Activity requested */
    int configured;  /* first xdg_surface.configure sent */
    int focused;
    int ptr_locked;  /* active zwp_locked_pointer_v1 targeting this window */
    ANativeWindow *nw;
    struct wlgpu_win *gpu;
    struct shm_buf *mb_buf;
    uint32_t mb_buf_id;
    int32_t mb_sx, mb_sy, mb_sw, mb_sh;
    int mb_has_frame_cb;
    uint32_t mb_ts_ms;
    int32_t phys_w, phys_h;
    int32_t disp_w, disp_h;
    int32_t scale120; /* 120 = 1.0x (wp_fractional_scale_v1 units) */
    int unmaximized;
    int32_t last_client_w, last_client_h;
    uint32_t last_dnd_drop_ms;
    int has_dnd_drop;
    char title[256];
    char app_id[128];
    struct touch_pt touches[MAX_TOUCH_PTS];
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
    int32_t rel_x, rel_y;
    int32_t abs_x, abs_y;
    int32_t log_w, log_h;
    int32_t phys_x, phys_y, phys_w, phys_h;
    ANativeWindow *nw;
    struct wlgpu_win *gpu;
    int has_held;
    struct shm_buf *held_buf;
    uint32_t held_buf_id;
    int32_t held_sx, held_sy, held_sw, held_sh;
};

struct wl_data_src {
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    int nmimes;
};

struct wl_tablet_tool {
    uint32_t tool_id;
    uint32_t tablet_id;
    uint8_t tool_kind; /* 0=pen, 1=eraser */
    uint32_t focused_surf;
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
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    int nmimes;
    int sync_started;
};

struct clip_read {
    int fd;
    uint32_t gen;
    int aborted;
    uint8_t *buf;
    size_t len, cap;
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
    int ptr_pos_valid;
    int32_t ptr_fx, ptr_fy;
    int ptr_view_valid;
    float ptr_view_x, ptr_view_y;
    int ptr_view_win_id;
    int ptr_view_popup_id;
    uint32_t mods_depressed;
    uint32_t mods_locked;
    uint32_t last_sel_gen;
    int sel_sent_focused;
    int32_t last_output_scale;
};

/* Pending callbacks emitted after dropping g_lock */
enum cb_kind {
    CB_OPEN = 1, CB_CLOSE = 2, CB_TITLE = 3, CB_VSYNC = 4, CB_APP_ID = 13, CB_ACTIVATE = 14,
    CB_PARENT = 15, CB_CLIENT_SIZE = 16,
    CB_POPUP_OPEN = 5, CB_POPUP_CLOSE = 6, CB_POPUP_UPDATE = 7, CB_POPUP_RAISE = 12,
    CB_CLIP_SET = 8, CB_IME_STATE = 9, CB_IME_SURR = 10, CB_IME_CURSOR = 11,
    CB_PTR_LOCK = 17,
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
    int32_t base_z;
    int mapped;
};

#pragma GCC visibility push(hidden)

extern const char MIN_XKB_KEYMAP[];
extern const size_t MIN_XKB_KEYMAP_SIZE;
extern const char *const HOST_CLIP_MIMES[4];
extern pthread_mutex_t g_lock;
extern JavaVM *g_jvm;
extern jclass g_cls;
extern jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
extern jmethodID g_mid_popup_open, g_mid_popup_close, g_mid_popup_update, g_mid_popup_raise;
extern jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;
extern int g_running;
extern int g_listen_fd;
extern int g_wake_fd;
extern pthread_t g_thread;
extern char g_sock_path[256];
extern int32_t g_disp_w, g_disp_h, g_disp_mm_w, g_disp_mm_h;
extern int32_t g_disp_scale120, g_disp_refresh_mhz;
extern int g_next_win_id;
extern int g_next_popup_id;
extern uint32_t g_popup_order;
extern char g_act_tokens[MAX_ACT_TOKENS][32];
extern int g_act_tok_next;
extern uint32_t g_act_tok_seq;
extern int g_keymap_fd;
extern struct wl_client g_clients[MAX_CLIENTS];
extern struct wl_win g_wins[MAX_WINS];
extern struct wl_popup g_popups[MAX_POPUPS];
extern struct java_cb g_cbs[MAX_CBS];
extern int g_ncbs;
extern struct pending_rel g_rels[MAX_PENDING_RELS];
extern int g_nrels;
extern struct wl_sel g_sel;
extern uint8_t *g_host_clip;
extern size_t g_host_clip_len;
extern uint32_t g_host_clip_gen;
extern struct clip_read g_clip_read;
extern struct clip_write g_clip_writes[MAX_CLIP_WRITES];
extern int g_nclip_writes;
extern struct wl_dnd_hover g_dnd;
extern struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];

/* wlbridge.c */
int32_t log_to_phys(int32_t v, int32_t s120);
int32_t phys_to_log(int32_t v, int32_t s120);
int32_t ceil_int_scale(int32_t s120);
uint32_t now_ms(void);
uint64_t now_us(void);
uint32_t next_serial(void);
size_t align4(size_t n);
void wake_server(void);
void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b);
void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4);
void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len, int32_t i0, int32_t i1, int32_t i2);
void drain_cbs(JNIEnv *env);
void pool_unref(struct shm_pool *p);
void buf_unref(struct shm_buf *b);
void client_flush(struct wl_client *c);
void wl_send_raw(struct wl_client *c, uint32_t obj, uint16_t op, const void *payload, size_t plen, int fd_to_dup);
void mb_u32(struct msg_buf *m, uint32_t v);
void mb_i32(struct msg_buf *m, int32_t v);
void mb_str(struct msg_buf *m, const char *s);
void mb_arr(struct msg_buf *m, const void *d, uint32_t len);
void send_callback_done(struct wl_client *c, uint32_t cb_id, uint32_t data);
void send_error(struct wl_client *c, uint32_t obj, uint32_t code, const char *msg);
struct wl_obj *obj_get(struct wl_client *c, uint32_t id);
struct wl_obj *obj_set(struct wl_client *c, uint32_t id, uint8_t type, uint8_t ver, void *ptr, uint32_t aux);
void obj_del(struct wl_client *c, uint32_t id, int notify);
void flush_or_wake(struct wl_client *c);
struct srv_obj *srv_obj_get(struct wl_client *c, uint32_t id);
uint32_t srv_offer_new(struct wl_client *c, uint32_t gen, int is_host, int src_cidx, uint32_t src_id, uint8_t type);
struct wl_surf *surf_get(struct wl_client *c, uint32_t id);
void release_buf_if_live(struct wl_client *c, uint32_t buf_id, struct shm_buf *buf);
void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw, int32_t dx, int32_t dy, int32_t dw, int32_t dh, int32_t z_order, float hz, struct shm_buf *b, int32_t sx, int32_t sy, int32_t sw, int32_t sh, int allow_nw_fallback);
int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf);
void client_destroy(int cidx);
void *server_loop(void *arg);

/* wl_shell.c */
struct wl_win *find_win(int win_id);
struct wl_popup *find_popup(int popup_id);
int find_win_idx_for_surf(struct wl_client *c, uint32_t sid);
void slist_remove(struct wl_sub_list *l, uint32_t id);
int slist_find(const struct wl_sub_list *l, uint32_t id);
int slist_insert(struct wl_sub_list *l, int pos, uint32_t id);
int sub_is_eff_sync(struct wl_client *c, struct wl_surf *s);
int32_t win_eff_scale120(struct wl_client *c, const struct wl_win *w);
int32_t win_v2d_x(const struct wl_win *w, int32_t v);
int32_t win_v2d_y(const struct wl_win *w, int32_t v);
void win_rect_v2d(const struct wl_win *w, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
float win_d2v_x(const struct wl_win *w, float d);
float win_d2v_y(const struct wl_win *w, float d);
int win_root_disp_rect(struct wl_client *c, const struct wl_win *w, const struct wl_surf *s, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
int32_t client_agreed_output_scale(struct wl_client *c);
void sync_client_output_scale(struct wl_client *c);
void sync_win_popups_scale(struct wl_client *c, struct wl_win *w, int send_scale);
void on_win_eff_scale_changed(struct wl_client *c, struct wl_win *w, struct wl_surf *root);
int find_surf_host(struct wl_client *c, struct wl_surf *s, struct surf_host *h);
int surf_log_size(const struct wl_surf *s, int32_t *lw, int32_t *lh);
int root_phys_rect(const struct wl_surf *s, int32_t s120, int32_t host_w, int32_t host_h, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
void send_frac_scale(struct wl_client *c, struct wl_surf *s);
void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale);
void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth);
void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms, int depth);
void sub_detach_and_free(struct wl_client *c, struct wl_sub *sub);
void present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s, struct shm_buf *buf, uint32_t buf_id);
void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void place_popup(struct wl_popup *p, const struct xdg_pos *pos);
void popup_release_held(struct wl_client *c, struct wl_popup *p);
void dismiss_popup_tree(int pidx);
void send_popup_configure(struct wl_client *c, struct wl_popup *p);
int dismiss_win_grabbed_popups(int win_idx, int keep_pidx);
void raise_popup_if_occluded(int pidx);
void destroy_popup(struct wl_popup *p, int notify_java);
void present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p, struct shm_buf *buf, uint32_t buf_id, int32_t sx, int32_t sy, int32_t sw, int32_t sh);
void send_win_configure(struct wl_win *w);
void win_mailbox_discard(struct wl_client *c, struct wl_win *w, int send_release);
void destroy_win(struct wl_win *w, int notify_java);
int blit_shm_to_window(ANativeWindow *nw, struct shm_buf *b, int32_t sx, int32_t sy, int32_t sw, int32_t sh);
void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver);

/* wl_seat.c */
int is_host_text_mime(const char *m);
void clip_read_abort(void);
int cancel_data_src(struct wl_client *c, uint32_t src_id);
void cancel_client_selection_source(void);
int send_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc);
void send_selection_to_client(struct wl_client *c, int force);
void broadcast_selection_to_focused(void);
void maybe_start_clip_sync(void);
void start_clip_write(int fd, const uint8_t *data, size_t len);
void start_clip_write_file(int fd, const char *path);
int clip_write_step(struct clip_write *cw);
void clip_write_close(struct clip_write *cw);
uint32_t find_client_data_dev(struct wl_client *c, uint8_t *out_ver);
struct wl_dnd_drop *dnd_drop_find(int cidx, uint32_t offer_id, uint32_t gen);
struct wl_dnd_drop *dnd_drop_alloc(void);
void dnd_drop_release(int cidx, uint32_t offer_id, uint32_t gen);
uint32_t dnd_send_offer_and_enter(struct wl_client *c, uint32_t dev_id, uint8_t dev_ver,
                                  uint32_t surf_id, int32_t fx, int32_t fy,
                                  const char *const *mimes, int nmimes,
                                  uint32_t gen, uint32_t *out_serial);
void dnd_send_motion(struct wl_client *c, uint32_t dev_id, uint32_t time_ms, int32_t fx, int32_t fy);
void dnd_hover_cancel(int send_leave);
void dnd_on_client_destroy(int cidx);
void dnd_on_win_destroy(int win_idx, int send_leave);
void dnd_on_surface_destroy(int cidx, uint32_t surf_id, int send_leave);
void dnd_reset_all(void);
void on_data_source_gone(int cidx, uint32_t src_id);
size_t utf8_clamp(const uint8_t *s, size_t len, size_t max);
void send_ti_str(struct wl_client *c, uint32_t ti_id, uint16_t op, const uint8_t *s, size_t len, int has_cursor, int32_t cb, int32_t ce);
void send_keyboard_leave(struct wl_client *c, uint32_t surf_id);
void focus_win_keyboard(struct wl_win *win);
void send_pointer_frame(struct wl_client *c);
void send_pointer_leave(struct wl_client *c, uint32_t surf_id);
void ensure_pointer_enter(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy);
void send_relative_motion(struct wl_client *c, uint64_t time_us,
                          int32_t dx, int32_t dy, int32_t dx_unaccel, int32_t dy_unaccel);
struct wl_ptr_constraint *ptr_constraint_find_for_surf(struct wl_client *c, uint32_t surf_id);
struct wl_ptr_constraint *ptr_active_lock_for_win(struct wl_client *c, int win_idx);
struct wl_ptr_constraint *ptr_active_confine_for_win(struct wl_client *c, int win_idx);
void ptr_constraint_clamp_pos(struct wl_client *c, const struct wl_ptr_constraint *pc, int32_t *fx, int32_t *fy);
void ptr_constraint_maybe_activate(struct wl_client *c, struct wl_ptr_constraint *pc);
void ptr_constraints_maybe_activate_for_surf(struct wl_client *c, uint32_t surf_id);
void ptr_constraint_deactivate(struct wl_client *c, struct wl_ptr_constraint *pc, int send_event, int keep_focus);
void ptr_constraints_deactivate_surf(struct wl_client *c, uint32_t surf_id, int send_event, int keep_focus);
void ptr_constraints_deactivate_root(struct wl_client *c, uint32_t root_id, int send_event);
void ptr_constraints_unlock_win(struct wl_client *c, int win_idx, int send_event, int keep_focus);
void ptr_constraints_on_surface_commit(struct wl_client *c, uint32_t surf_id);
void ptr_constraints_on_surface_destroy(struct wl_client *c, uint32_t surf_id);
void ptr_on_pointer_release(struct wl_client *c, uint32_t ptr_id);
void sync_client_ptr_locks(struct wl_client *c);
int surf_in_root(struct wl_client *c, uint32_t sid, uint32_t root_id);
uint32_t hit_test_root(struct wl_client *c, uint32_t root_id, int32_t s120, float px, float py, float *out_ox_px, float *out_oy_px);
int find_popup_at(int win_idx, float px, float py);
void tablet_seat_announce(struct wl_client *c, uint32_t seat_obj_id);
void tablet_tool_leave(struct wl_client *c, struct wl_tablet_tool *t, uint32_t time_ms, int send_events);
void tablet_leave_surface(struct wl_client *c, uint32_t surf_id, int send_events);
void tablet_leave_root(struct wl_client *c, uint32_t root_id, int send_events);
int client_has_tablet(struct wl_client *c);

/* wl_dispatch.c */
void dispatch_msg(int cidx, uint32_t oid, uint16_t op, const uint8_t *payload, size_t plen);

#pragma GCC visibility pop

#endif
