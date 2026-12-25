/*
 * Host unit tests for app/jni/gpu/wlgpu_sc.c (Vulkan-free ASurfaceControl
 * lifecycle, 4-slot AHB scheduler, ext_vsync tx completion, geometry/scale
 * math, and refcounted detach/destroy teardown).
 */
#define WLGPU_NO_VULKAN
#include "wlgpu_priv.h"

#include <assert.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/* ---- Mock Android objects & recorder ---- */

struct AHardwareBuffer {
    int id;
    int released;
};

struct ASurfaceControl {
    int id;
    ANativeWindow *parent;
    char name[64];
    int reparented_null;
    int released;
};

struct ASurfaceTransaction {
    int applied;
    int set_buf_calls;
    int set_geom_calls;
    int set_pos_calls;
    int set_scale_calls;
    int set_crop_calls;
    int set_xform_calls;
    int set_z_calls;
    int set_vis_calls;
    int set_fr_calls;
    int set_fr_strat_calls;
    int reparent_null_calls;
    int8_t last_vis;
    int32_t last_z;
    int32_t last_px, last_py;
    float last_xs, last_ys;
    ARect last_crop;
    ARect last_geom_src, last_geom_dst;
    int last_acq_fd;
    AHardwareBuffer *last_ahb;
    float last_hz;
    int8_t last_fr_compat;
    int8_t last_fr_strat;
    void *on_complete_ctx;
    ASurfaceTransaction_OnComplete on_complete_fn;
};

struct ASurfaceTransactionStats {
    int prev_rel_fd;
};

#define MAX_PENDING_TX 64

struct pending_tx {
    void *ctx;
    ASurfaceTransaction_OnComplete fn;
    ASurfaceControl *sc;
};

static struct {
    int live_sc;
    int live_tx;
    int live_ahb;
    int next_sc_id;
    int total_tx_applied;
    int total_vk_slot_destroys;
    int fail_next_sc_create;
    int total_set_pos;
    int total_set_scale;
    int total_set_crop;
    int total_set_xform;
    int total_set_geom;
    int total_set_z;
    int total_set_vis;
    int total_set_buf;
    int total_set_fr;
    int total_set_fr_strat;
    int total_reparent_null;
    int total_stream_dirty_marks;
    int8_t last_vis;
    int32_t last_z;
    int32_t last_px, last_py;
    float last_xs, last_ys;
    ARect last_crop;
    ARect last_geom_src, last_geom_dst;
    int last_acq_fd;
    AHardwareBuffer *last_ahb;
    float last_hz;
    int8_t last_fr_compat;
    int8_t last_fr_strat;
    pthread_mutex_t mu;
    struct pending_tx pending[MAX_PENDING_TX];
    int pending_head;
    int pending_tail;
} g_mock = { .mu = PTHREAD_MUTEX_INITIALIZER };

static void mock_reset_stats(void) {
    pthread_mutex_lock(&g_mock.mu);
    g_mock.total_tx_applied = 0;
    g_mock.total_vk_slot_destroys = 0;
    g_mock.fail_next_sc_create = 0;
    g_mock.total_set_pos = 0;
    g_mock.total_set_scale = 0;
    g_mock.total_set_crop = 0;
    g_mock.total_set_xform = 0;
    g_mock.total_set_geom = 0;
    g_mock.total_set_z = 0;
    g_mock.total_set_vis = 0;
    g_mock.total_set_buf = 0;
    g_mock.total_set_fr = 0;
    g_mock.total_set_fr_strat = 0;
    g_mock.total_reparent_null = 0;
    g_mock.total_stream_dirty_marks = 0;
    g_mock.last_vis = -1;
    g_mock.last_z = 0;
    g_mock.last_px = g_mock.last_py = 0;
    g_mock.last_xs = g_mock.last_ys = 0.0f;
    memset(&g_mock.last_crop, 0, sizeof(g_mock.last_crop));
    memset(&g_mock.last_geom_src, 0, sizeof(g_mock.last_geom_src));
    memset(&g_mock.last_geom_dst, 0, sizeof(g_mock.last_geom_dst));
    g_mock.last_acq_fd = -1;
    g_mock.last_ahb = NULL;
    g_mock.last_hz = 0.0f;
    g_mock.last_fr_compat = -1;
    g_mock.last_fr_strat = -1;
    pthread_mutex_unlock(&g_mock.mu);
}

static void mock_reset_all(void) {
    pthread_mutex_lock(&g_mock.mu);
    assert(g_mock.live_sc == 0);
    assert(g_mock.live_tx == 0);
    assert(g_mock.live_ahb == 0);
    assert(g_mock.pending_head == g_mock.pending_tail);
    g_mock.pending_head = g_mock.pending_tail = 0;
    pthread_mutex_unlock(&g_mock.mu);
    mock_reset_stats();
    memset(&g_sc, 0, sizeof(g_sc));
    wlgpu_stream_set_sink_nw(NULL);
    wlgpu_set_wake_cb(NULL);
}

static int mock_pending_count(void) {
    pthread_mutex_lock(&g_mock.mu);
    int n = g_mock.pending_tail - g_mock.pending_head;
    pthread_mutex_unlock(&g_mock.mu);
    return n;
}

static int mock_fire_tx_complete_at(int offset, int prev_rel_fd) {
    struct pending_tx item;
    pthread_mutex_lock(&g_mock.mu);
    int n = g_mock.pending_tail - g_mock.pending_head;
    if (offset < 0 || offset >= n) {
        pthread_mutex_unlock(&g_mock.mu);
        return 0;
    }
    item = g_mock.pending[(g_mock.pending_head + offset) % MAX_PENDING_TX];
    for (int i = offset; i < n - 1; i++) {
        g_mock.pending[(g_mock.pending_head + i) % MAX_PENDING_TX] =
            g_mock.pending[(g_mock.pending_head + i + 1) % MAX_PENDING_TX];
    }
    g_mock.pending_tail--;
    pthread_mutex_unlock(&g_mock.mu);

    ASurfaceTransactionStats stats = { .prev_rel_fd = prev_rel_fd };
    item.fn(item.ctx, &stats);
    return 1;
}

static int mock_fire_next_tx_complete(int prev_rel_fd) {
    return mock_fire_tx_complete_at(0, prev_rel_fd);
}

static AHardwareBuffer *mock_ahb_new(int id) {
    AHardwareBuffer *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->id = id;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.live_ahb++;
    pthread_mutex_unlock(&g_mock.mu);
    return b;
}

void AHardwareBuffer_release(AHardwareBuffer *buffer) {
    if (!buffer) return;
    assert(!buffer->released);
    buffer->released = 1;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.live_ahb--;
    pthread_mutex_unlock(&g_mock.mu);
    free(buffer);
}

void wlgpu_slot_destroy_vk(struct gpu_slot *s) {
    assert(s != NULL);
    pthread_mutex_lock(&g_mock.mu);
    g_mock.total_vk_slot_destroys++;
    pthread_mutex_unlock(&g_mock.mu);
}

void wlgpu_stream_sink_mark_dirty(void) {
    pthread_mutex_lock(&g_mock.mu);
    g_mock.total_stream_dirty_marks++;
    pthread_mutex_unlock(&g_mock.mu);
}

ASurfaceControl *ASurfaceControl_createFromWindow(ANativeWindow *parent, const char *debug_name) {
    pthread_mutex_lock(&g_mock.mu);
    if (g_mock.fail_next_sc_create) {
        g_mock.fail_next_sc_create = 0;
        pthread_mutex_unlock(&g_mock.mu);
        return NULL;
    }
    ASurfaceControl *sc = calloc(1, sizeof(*sc));
    assert(sc != NULL);
    sc->id = ++g_mock.next_sc_id;
    sc->parent = parent;
    if (debug_name) snprintf(sc->name, sizeof(sc->name), "%s", debug_name);
    g_mock.live_sc++;
    pthread_mutex_unlock(&g_mock.mu);
    return sc;
}

void ASurfaceControl_release(ASurfaceControl *sc) {
    if (!sc) return;
    assert(!sc->released);
    sc->released = 1;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.live_sc--;
    pthread_mutex_unlock(&g_mock.mu);
    free(sc);
}

ASurfaceTransaction *ASurfaceTransaction_create(void) {
    ASurfaceTransaction *tx = calloc(1, sizeof(*tx));
    assert(tx != NULL);
    tx->last_acq_fd = -1;
    tx->last_vis = -1;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.live_tx++;
    pthread_mutex_unlock(&g_mock.mu);
    return tx;
}

void ASurfaceTransaction_delete(ASurfaceTransaction *tx) {
    if (!tx) return;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.live_tx--;
    pthread_mutex_unlock(&g_mock.mu);
    free(tx);
}

void ASurfaceTransaction_apply(ASurfaceTransaction *tx) {
    assert(tx != NULL);
    tx->applied = 1;
    pthread_mutex_lock(&g_mock.mu);
    g_mock.total_tx_applied++;
    g_mock.total_set_pos += tx->set_pos_calls;
    g_mock.total_set_scale += tx->set_scale_calls;
    g_mock.total_set_crop += tx->set_crop_calls;
    g_mock.total_set_xform += tx->set_xform_calls;
    g_mock.total_set_geom += tx->set_geom_calls;
    g_mock.total_set_z += tx->set_z_calls;
    g_mock.total_set_vis += tx->set_vis_calls;
    g_mock.total_set_buf += tx->set_buf_calls;
    g_mock.total_set_fr += tx->set_fr_calls;
    g_mock.total_set_fr_strat += tx->set_fr_strat_calls;
    g_mock.total_reparent_null += tx->reparent_null_calls;
    if (tx->set_vis_calls) g_mock.last_vis = tx->last_vis;
    if (tx->set_z_calls) g_mock.last_z = tx->last_z;
    if (tx->set_pos_calls) { g_mock.last_px = tx->last_px; g_mock.last_py = tx->last_py; }
    if (tx->set_scale_calls) { g_mock.last_xs = tx->last_xs; g_mock.last_ys = tx->last_ys; }
    if (tx->set_crop_calls) g_mock.last_crop = tx->last_crop;
    if (tx->set_geom_calls) { g_mock.last_geom_src = tx->last_geom_src; g_mock.last_geom_dst = tx->last_geom_dst; }
    if (tx->set_buf_calls) { g_mock.last_acq_fd = tx->last_acq_fd; g_mock.last_ahb = tx->last_ahb; }
    if (tx->set_fr_calls || tx->set_fr_strat_calls) {
        g_mock.last_hz = tx->last_hz;
        g_mock.last_fr_compat = tx->last_fr_compat;
        g_mock.last_fr_strat = tx->last_fr_strat;
    }
    if (tx->on_complete_fn) {
        assert(g_mock.pending_tail - g_mock.pending_head < MAX_PENDING_TX);
        g_mock.pending[g_mock.pending_tail % MAX_PENDING_TX] = (struct pending_tx){
            .ctx = tx->on_complete_ctx,
            .fn = tx->on_complete_fn,
        };
        g_mock.pending_tail++;
    }
    pthread_mutex_unlock(&g_mock.mu);
    /* ASurfaceTransaction_setBuffer takes ownership of acquire_fence_fd */
    if (tx->last_acq_fd >= 0) {
        close(tx->last_acq_fd);
        tx->last_acq_fd = -1;
    }
}

void ASurfaceTransaction_reparent(ASurfaceTransaction *tx, ASurfaceControl *sc, ASurfaceControl *new_parent) {
    assert(tx && sc);
    if (!new_parent) {
        sc->reparented_null = 1;
        tx->reparent_null_calls++;
    }
}

void ASurfaceTransaction_setVisibility(ASurfaceTransaction *tx, ASurfaceControl *sc, int8_t vis) {
    assert(tx && sc);
    tx->set_vis_calls++;
    tx->last_vis = vis;
}

void ASurfaceTransaction_setZOrder(ASurfaceTransaction *tx, ASurfaceControl *sc, int32_t z) {
    assert(tx && sc);
    tx->set_z_calls++;
    tx->last_z = z;
}

void ASurfaceTransaction_setBuffer(ASurfaceTransaction *tx, ASurfaceControl *sc, AHardwareBuffer *buf, int acq_fd) {
    assert(tx && sc);
    tx->set_buf_calls++;
    tx->last_ahb = buf;
    tx->last_acq_fd = acq_fd;
}

void ASurfaceTransaction_setGeometry(ASurfaceTransaction *tx, ASurfaceControl *sc,
                                     const ARect *src, const ARect *dst, int32_t transform) {
    assert(tx && sc && src && dst);
    (void)transform;
    tx->set_geom_calls++;
    tx->last_geom_src = *src;
    tx->last_geom_dst = *dst;
}

void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction *tx, ASurfaceControl *sc, int8_t tr) {
    assert(tx && sc);
    (void)tr;
}

void ASurfaceTransaction_setOnComplete(ASurfaceTransaction *tx, void *ctx, ASurfaceTransaction_OnComplete fn) {
    assert(tx && fn);
    tx->on_complete_ctx = ctx;
    tx->on_complete_fn = fn;
}

int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats *stats, ASurfaceControl *sc) {
    assert(stats && sc);
    int fd = stats->prev_rel_fd;
    stats->prev_rel_fd = -1;
    return fd;
}

/* Mock API 30/31 extension functions for g_sc */
static void mock_tx_set_crop(ASurfaceTransaction *tx, ASurfaceControl *sc, const ARect *r) {
    assert(tx && sc && r);
    tx->set_crop_calls++;
    tx->last_crop = *r;
}
static void mock_tx_set_pos(ASurfaceTransaction *tx, ASurfaceControl *sc, int32_t x, int32_t y) {
    assert(tx && sc);
    tx->set_pos_calls++;
    tx->last_px = x;
    tx->last_py = y;
}
static void mock_tx_set_scale(ASurfaceTransaction *tx, ASurfaceControl *sc, float xs, float ys) {
    assert(tx && sc);
    tx->set_scale_calls++;
    tx->last_xs = xs;
    tx->last_ys = ys;
}
static void mock_tx_set_xform(ASurfaceTransaction *tx, ASurfaceControl *sc, int32_t xform) {
    assert(tx && sc);
    (void)xform;
    tx->set_xform_calls++;
}
static void mock_tx_set_fr(ASurfaceTransaction *tx, ASurfaceControl *sc, float hz, int8_t compat) {
    assert(tx && sc);
    tx->set_fr_calls++;
    tx->last_hz = hz;
    tx->last_fr_compat = compat;
    tx->last_fr_strat = -1;
}
static void mock_tx_set_fr_strat(ASurfaceTransaction *tx, ASurfaceControl *sc, float hz, int8_t compat, int8_t strat) {
    assert(tx && sc);
    tx->set_fr_strat_calls++;
    tx->last_hz = hz;
    tx->last_fr_compat = compat;
    tx->last_fr_strat = strat;
}

static void install_api31_sc_ext(void) {
    g_sc.txSetCrop = mock_tx_set_crop;
    g_sc.txSetPosition = mock_tx_set_pos;
    g_sc.txSetScale = mock_tx_set_scale;
    g_sc.txSetBufferTransform = mock_tx_set_xform;
    g_sc.txSetFrameRate = mock_tx_set_fr;
    g_sc.txSetFrameRateStrategy = mock_tx_set_fr_strat;
}

/* Helper: make a pipe fd that is either signaled (readable) or unsignaled. */
static void make_sync_pipe(int signaled, int *out_read_fd, int *out_write_fd) {
    int fds[2];
    assert(pipe(fds) == 0);
    if (signaled) {
        char b = 1;
        assert(write(fds[1], &b, 1) == 1);
    }
    *out_read_fd = fds[0];
    *out_write_fd = fds[1];
}

static int fd_is_closed(int fd) {
    return fcntl(fd, F_GETFD) < 0 && errno == EBADF;
}

/* ---- Global wake callback probe ---- */
static struct wlgpu_win *g_wake_check_gw;
static int g_wake_calls;
static int g_wake_lock_was_free;

static void test_wake_cb(void) {
    __atomic_fetch_add(&g_wake_calls, 1, __ATOMIC_SEQ_CST);
    if (g_wake_check_gw) {
        /* Prove gw->lock is NOT held during wake_cb! */
        int rc = pthread_mutex_trylock(&g_wake_check_gw->lock);
        if (rc == 0) {
            __atomic_fetch_add(&g_wake_lock_was_free, 1, __ATOMIC_SEQ_CST);
            pthread_mutex_unlock(&g_wake_check_gw->lock);
        }
    }
}

static int g_tests_passed;

#define RUN_TEST(fn) do { \
    mock_reset_all(); \
    fn(); \
    mock_reset_all(); \
    g_tests_passed++; \
    printf("  PASS: %s\n", #fn); \
} while (0)

/* ---- Test 1: 4-slot allocation, exhaustion, max_busy, release & wakeup ---- */
static void test_slot_allocation_exhaustion_and_wakeup(void) {
    install_api31_sc_ext();
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    assert(wlgpu_win_ensure(&gw) == gw); /* idempotent */

    g_wake_check_gw = gw;
    g_wake_calls = 0;
    g_wake_lock_was_free = 0;
    wlgpu_set_wake_cb(test_wake_cb);

    ANativeWindow nw = { 1 };
    uint32_t gen = wlgpu_win_detach_gen(gw);
    ARect sr = { 0, 0, 100, 100 };

    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw, "test-gpu") == 1);

    /* Allocate and commit all 4 slots sequentially */
    for (int i = 0; i < GPU_SLOTS; i++) {
        int rfd = -99;
        int idx = try_pick_slot(gw, gen, 0, &rfd);
        assert(idx == i);
        assert(rfd == -1);
        gw->slots[idx].ahb = mock_ahb_new(i + 1);
        commit_sc_slot(gw, idx, -1, 1, &sr, 0, 0, 100, 100, 0, 0.0f);
    }
    /* Slot 0 had prev=-1 (no cb), slots 1,2,3 each registered on_tx_complete for prev 0,1,2 */
    assert(mock_pending_count() == 3);

    /* 5th try_pick_slot must see exhaustion and arm want_wake */
    int rfd = -99;
    assert(try_pick_slot(gw, gen, 0, &rfd) == SLOT_BUSY);
    assert(gw->want_wake == 1);

    /* Stale detach_gen returns SLOT_ABORTED (-2) */
    assert(try_pick_slot(gw, gen + 1, 0, &rfd) == SLOT_ABORTED);

    /* Fire completion for slot 0 with a real signaled release fence pipe */
    int rel_r, rel_w;
    make_sync_pipe(1, &rel_r, &rel_w);
    assert(mock_fire_next_tx_complete(rel_r) == 1);
    assert(g_wake_calls == 1);
    assert(g_wake_lock_was_free == 1);
    assert(gw->want_wake == 0);
    assert(gw->slots[0].sf_busy == 0);
    assert(gw->slots[0].sf_rel_fd == rel_r);

    /* max_busy=3 must still return SLOT_BUSY because 3 slots (1,2,3) remain busy */
    assert(try_pick_slot(gw, gen, 3, &rfd) == SLOT_BUSY);
    assert(gw->want_wake == 1);

    /* Unlimited max_busy picks slot 0 and transfers rel_r to caller */
    int picked = try_pick_slot(gw, gen, 0, &rfd);
    assert(picked == 0);
    assert(rfd == rel_r);
    assert(gw->slots[0].sf_rel_fd == -1);
    close(rel_r);
    close(rel_w);

    /* release_picked_slot frees slot 0 cleanly */
    release_picked_slot(gw, &gw->slots[0]);
    assert(gw->slots[0].sf_busy == 0);

    /* Unsignaled blit_done_fd makes try_pick_slot return SLOT_BUSY, while pick_slot allows pass-2 */
    int blit_r, blit_w;
    make_sync_pipe(0, &blit_r, &blit_w);
    gw->slots[0].blit_done_fd = blit_r;
    assert(try_pick_slot(gw, gen, 0, &rfd) == SLOT_BUSY);
    assert(pick_slot(gw, gen, 0, 40, &rfd) == 0);
    release_picked_slot(gw, &gw->slots[0]);
    close(blit_w);

    wlgpu_win_unlock_op(gw);

    /* Drain remaining pending callbacks, then destroy */
    while (mock_fire_next_tx_complete(-1)) {}
    wlgpu_win_destroy(&gw);
    assert(gw == NULL);
    assert(g_mock.total_vk_slot_destroys == GPU_SLOTS);
    assert(fd_is_closed(blit_r));
}

/* ---- Test 2: cancel_wait / detach_gen aborts blocked pick_slot promptly ---- */
struct pick_wait_arg {
    struct wlgpu_win *gw;
    uint32_t expected_gen;
    int wait_ms;
    int result;
    int rel_fd;
};

static void *pick_slot_thread(void *vp) {
    struct pick_wait_arg *a = (struct pick_wait_arg *)vp;
    a->rel_fd = -99;
    a->result = pick_slot(a->gw, a->expected_gen, 0, a->wait_ms, &a->rel_fd);
    return NULL;
}

static void *delayed_tx_complete_thread(void *vp) {
    (void)vp;
    struct timespec ts = { 0, 5000000L }; /* 5 ms */
    nanosleep(&ts, NULL);
    mock_fire_next_tx_complete(-1);
    return NULL;
}

static void test_cancel_wait_and_pick_slot_races(void) {
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    ANativeWindow nw = { 2 };
    uint32_t gen = wlgpu_win_detach_gen(gw);
    ARect sr = { 0, 0, 64, 64 };

    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw, "test-race") == 1);
    for (int i = 0; i < GPU_SLOTS; i++) {
        int rfd = -1;
        int idx = try_pick_slot(gw, gen, 0, &rfd);
        assert(idx == i);
        gw->slots[idx].ahb = mock_ahb_new(10 + i);
        commit_sc_slot(gw, idx, -1, 1, &sr, 0, 0, 64, 64, 0, 0.0f);
    }

    /* 2a: Blocked pick_slot woken by on_tx_complete returns freed slot 0 */
    struct pick_wait_arg arg1 = { .gw = gw, .expected_gen = gen, .wait_ms = 40, .result = -99 };
    pthread_t t_pick, t_wake;
    assert(pthread_create(&t_pick, NULL, pick_slot_thread, &arg1) == 0);
    assert(pthread_create(&t_wake, NULL, delayed_tx_complete_thread, NULL) == 0);
    pthread_join(t_wake, NULL);
    pthread_join(t_pick, NULL);
    assert(arg1.result == 0);
    /* Slot 0 is now busy again -> all 4 slots busy again */

    /* 2b: Blocked pick_slot aborted promptly by wlgpu_win_cancel_wait() */
    struct pick_wait_arg arg2 = { .gw = gw, .expected_gen = gen, .wait_ms = 40, .result = -99 };
    assert(pthread_create(&t_pick, NULL, pick_slot_thread, &arg2) == 0);
    struct timespec ts = { 0, 4000000L }; /* 4 ms */
    nanosleep(&ts, NULL);
    uint32_t new_gen = wlgpu_win_cancel_wait(gw);
    assert(new_gen == gen + 1);
    pthread_join(t_pick, NULL);
    assert(arg2.result == SLOT_ABORTED);

    /* 2c: Fallback slot stealing on timeout never deadlocks and never picks cur_slot */
    assert(gw->cur_slot == 3);
    gw->next_slot = 3; /* force next_slot == cur_slot to exercise wrap-around */
    int rfd = -1;
    int stolen = pick_slot(gw, new_gen, 0, 40, &rfd);
    assert(stolen >= 0 && stolen < GPU_SLOTS);
    assert(stolen != gw->cur_slot);
    assert(stolen == 0);

    /* 2d: Explicit short wait_ms (10 ms) returns promptly without #ifdef divergence */
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    int stolen10 = pick_slot(gw, new_gen, 0, 10, &rfd);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    int64_t elapsed_ms = (int64_t)(t1.tv_sec - t0.tv_sec) * 1000LL +
                         (int64_t)(t1.tv_nsec - t0.tv_nsec) / 1000000LL;
    assert(stolen10 >= 0 && stolen10 < GPU_SLOTS && stolen10 != gw->cur_slot);
    assert(elapsed_ms >= 5 && elapsed_ms < 150);

    /* 2e: wait_ms <= 0 skips timedwait and falls back immediately */
    clock_gettime(CLOCK_MONOTONIC, &t0);
    int stolen0 = pick_slot(gw, new_gen, 0, 0, &rfd);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    elapsed_ms = (int64_t)(t1.tv_sec - t0.tv_sec) * 1000LL +
                 (int64_t)(t1.tv_nsec - t0.tv_nsec) / 1000000LL;
    assert(stolen0 >= 0 && stolen0 < GPU_SLOTS && stolen0 != gw->cur_slot);
    assert(elapsed_ms < 20);

    wlgpu_win_unlock_op(gw);

    while (mock_fire_next_tx_complete(-1)) {}
    wlgpu_win_destroy(&gw);
}

/* ---- Test 3: ext_vsync + tx_done_seq/us + wake_cb outside gw->lock ---- */
static void test_ext_vsync_tx_done_and_wake_outside_lock(void) {
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    ANativeWindow nw = { 3 };
    uint32_t gen = wlgpu_win_detach_gen(gw);
    ARect sr = { 0, 0, 128, 128 };

    g_wake_check_gw = gw;
    g_wake_calls = 0;
    g_wake_lock_was_free = 0;
    wlgpu_set_wake_cb(test_wake_cb);

    /* Null safety */
    uint64_t null_us = 12345;
    assert(wlgpu_win_tx_done_seq(NULL, &null_us) == 0);
    assert(null_us == 0);

    /* Enable ext_vsync before first attach; detach_sc_op clears stale ext_wake while keeping ext_vsync=1 */
    wlgpu_win_set_tx_wake(gw, 1, 1);

    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw, "test-ext") == 1);
    /* Arm ext_wake on the live SurfaceControl before first commit (prev == -1) */
    wlgpu_win_set_tx_wake(gw, 1, 1);
    int rfd = -1;
    int s0 = try_pick_slot(gw, gen, 0, &rfd);
    assert(s0 == 0);
    gw->slots[s0].ahb = mock_ahb_new(20);
    commit_sc_slot(gw, s0, -1, 1, &sr, 0, 0, 128, 128, 0, 60.0f);
    /* Even on first frame (has_prev == 0), ext_vsync registers on_tx_complete */
    assert(mock_pending_count() == 1);

    uint64_t us1 = 0;
    assert(wlgpu_win_tx_done_seq(gw, &us1) == 0);
    assert(mock_fire_next_tx_complete(-1) == 1);
    assert(wlgpu_win_tx_done_seq(gw, &us1) == 1);
    assert(us1 > 0);
    assert(g_wake_calls == 1);
    assert(g_wake_lock_was_free == 1);

    /* Second frame without re-arming ext_wake increments tx_done_seq but does NOT fire wake_cb */
    int s1 = try_pick_slot(gw, gen, 0, &rfd);
    assert(s1 == 1);
    gw->slots[s1].ahb = mock_ahb_new(21);
    commit_sc_slot(gw, s1, -1, 1, &sr, 0, 0, 128, 128, 0, 60.0f);
    assert(mock_pending_count() == 1);
    assert(mock_fire_next_tx_complete(-1) == 1);
    uint64_t us2 = 0;
    assert(wlgpu_win_tx_done_seq(gw, &us2) == 2);
    assert(us2 >= us1);
    assert(g_wake_calls == 1);

    /* Completion arriving AFTER detach must NOT increment tx_done_seq or fire wake_cb */
    wlgpu_win_set_tx_wake(gw, 1, 1);
    int s2 = try_pick_slot(gw, gen, 0, &rfd);
    assert(s2 == 2);
    gw->slots[s2].ahb = mock_ahb_new(22);
    commit_sc_slot(gw, s2, -1, 1, &sr, 0, 0, 128, 128, 0, 60.0f);
    assert(mock_pending_count() == 1);
    wlgpu_win_unlock_op(gw);

    wlgpu_win_detach(gw);
    assert(mock_fire_next_tx_complete(-1) == 1);
    assert(wlgpu_win_tx_done_seq(gw, NULL) == 2);
    assert(g_wake_calls == 1);

    wlgpu_win_destroy(&gw);
}

static int fnear(float a, float b) {
    float d = a - b;
    return d >= -1e-6f && d <= 1e-6f;
}

/* ---- Test 4: calc_sc_pos_scale, cursor_move, win_set_rect, visibility & API 29 fallback ---- */
static void test_geometry_cursor_move_and_set_rect(void) {
    /* 4a: Direct calc_sc_pos_scale math */
    int32_t px, py;
    float xs, ys;

    ARect sr1 = { 0, 0, 64, 64 };
    calc_sc_pos_scale(&sr1, 10, 20, 64, 64, &px, &py, &xs, &ys);
    assert(px == 10 && py == 20 && fnear(xs, 1.0f) && fnear(ys, 1.0f));

    ARect sr2 = { 10, 20, 110, 70 }; /* sw=100, sh=50 */
    calc_sc_pos_scale(&sr2, 100, 200, 200, 150, &px, &py, &xs, &ys);
    assert(fnear(xs, 2.0f) && fnear(ys, 3.0f));
    assert(px == 80 && py == 140);

    ARect sr3 = { 3, 5, 13, 15 }; /* sw=10, sh=10; xs=1.5, ys=2.5 -> floor(4.5+0.5)=5, floor(12.5+0.5)=13 */
    calc_sc_pos_scale(&sr3, 50, 60, 15, 25, &px, &py, &xs, &ys);
    assert(fnear(xs, 1.5f) && fnear(ys, 2.5f));
    assert(px == 45 && py == 47);

    ARect sr_empty = { 5, 5, 5, 5 };
    calc_sc_pos_scale(&sr_empty, 12, 34, 64, 64, &px, &py, &xs, &ys);
    assert(fnear(xs, 1.0f) && fnear(ys, 1.0f));
    assert(px == 7 && py == 29);

    /* 4a2: Stream aspect-fit letterbox math */
    int32_t vx, vy, vw, vh;
    wlgpu_stream_calc_aspect_fit(1920, 1080, 1920, 1080, &vx, &vy, &vw, &vh);
    assert(vx == 0 && vy == 0 && vw == 1920 && vh == 1080);
    wlgpu_stream_calc_aspect_fit(1280, 720, 1920, 1080, &vx, &vy, &vw, &vh);
    assert(vx == 0 && vy == 0 && vw == 1920 && vh == 1080);
    /* Portrait phone 1080x2400 -> 1920x1080 pillarbox: vw = round(1080*1080/2400) = 486 */
    wlgpu_stream_calc_aspect_fit(1080, 2400, 1920, 1080, &vx, &vy, &vw, &vh);
    assert(vw == 486 && vh == 1080 && vx == (1920 - 486) / 2 && vy == 0);
    /* Ultrawide 2560x1080 -> 1920x1080 letterbox: vh = round(1920*1080/2560) = 810 */
    wlgpu_stream_calc_aspect_fit(2560, 1080, 1920, 1080, &vx, &vy, &vw, &vh);
    assert(vw == 1920 && vh == 810 && vx == 0 && vy == (1080 - 810) / 2);
    /* Degenerate zero source falls back to full destination */
    wlgpu_stream_calc_aspect_fit(0, 0, 1920, 1080, &vx, &vy, &vw, &vh);
    assert(vx == 0 && vy == 0 && vw == 1920 && vh == 1080);

    /* 4b: API 31+ split path + pos_only_fast + dedup + visibility + reparent */
    install_api31_sc_ext();
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    ANativeWindow nw1 = { 10 }, nw2 = { 20 };
    uint32_t gen = wlgpu_win_detach_gen(gw);

    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw1, "oronix-wl-cursor") == 1);
    int rfd = -1;
    int s0 = try_pick_slot(gw, gen, 0, &rfd);
    gw->slots[s0].ahb = mock_ahb_new(30);
    ARect crop = { 10, 20, 110, 70 };
    commit_sc_slot(gw, s0, -1, 0, &crop, 100, 200, 200, 150, 5, 120.0f);
    assert(g_mock.total_set_crop == 1);
    assert(g_mock.total_set_scale == 1);
    assert(g_mock.total_set_pos == 1);
    assert(g_mock.total_set_xform == 1);
    assert(g_mock.total_set_fr_strat == 1);
    assert(g_mock.last_px == 80 && g_mock.last_py == 140);
    assert(fnear(g_mock.last_xs, 2.0f) && fnear(g_mock.last_ys, 3.0f));
    assert(g_mock.last_z == 5 && g_mock.last_vis == ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    assert(fnear(g_mock.last_hz, 120.0f));
    assert(g_mock.last_fr_compat == 0 && g_mock.last_fr_strat == 0);

    /* Second commit at same 120Hz must NOT call setFrameRateStrategy again */
    int s1 = try_pick_slot(gw, gen, 0, &rfd);
    gw->slots[s1].ahb = mock_ahb_new(31);
    commit_sc_slot(gw, s1, -1, 0, &crop, 100, 200, 200, 150, 5, 120.0f);
    assert(g_mock.total_set_fr_strat == 1);
    wlgpu_win_unlock_op(gw);

    /* Identical cursor_move is a no-op */
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 100, 200, 200, 150, 5, 1);
    assert(g_mock.total_tx_applied == 0);

    /* Position-only cursor_move hits pos_only_fast (ONLY txSetPosition) */
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 150, 260, 200, 150, 5, 1);
    assert(g_mock.total_tx_applied == 1);
    assert(g_mock.total_set_pos == 1);
    assert(g_mock.total_set_crop == 0);
    assert(g_mock.total_set_scale == 0);
    assert(g_mock.total_set_z == 0);
    assert(g_mock.total_set_vis == 0);
    assert(g_mock.last_px == 130 && g_mock.last_py == 200);

    /* Size/Z change via cursor_move uses full geometry update */
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 150, 260, 300, 150, 7, 1);
    assert(g_mock.total_tx_applied == 1);
    assert(g_mock.total_set_crop == 1 && g_mock.total_set_scale == 1 && g_mock.total_set_pos == 1);
    assert(g_mock.total_set_z == 1 && g_mock.last_z == 7);
    assert(g_mock.total_set_vis == 1 && g_mock.last_vis == ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    assert(g_mock.last_px == 120 && g_mock.last_py == 200);

    /* wlgpu_win_set_rect (pos_only_fast=0) always uses full geometry update */
    mock_reset_stats();
    wlgpu_win_set_rect(gw, gen, &nw1, 160, 270, 300, 150, 7, 1);
    assert(g_mock.total_tx_applied == 1);
    assert(g_mock.total_set_crop == 1 && g_mock.total_set_scale == 1 && g_mock.total_set_pos == 1);
    assert(g_mock.total_set_z == 1 && g_mock.total_set_vis == 1);

    /* Hide, repeated hide (no-op), then show again */
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 160, 270, 300, 150, 7, 0);
    assert(g_mock.total_tx_applied == 1 && g_mock.last_vis == ASURFACE_TRANSACTION_VISIBILITY_HIDE);
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 160, 270, 300, 150, 7, 0);
    assert(g_mock.total_tx_applied == 0);
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw1, 160, 270, 300, 150, 7, 1);
    assert(g_mock.total_tx_applied == 1 && g_mock.last_vis == ASURFACE_TRANSACTION_VISIBILITY_SHOW);

    /* Stale gen is ignored cleanly */
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen + 99, &nw1, 0, 0, 100, 100, 1, 1);
    assert(g_mock.total_tx_applied == 0);

    /* Switching parent ANativeWindow reattaches last_slot and dups blit_done_fd */
    int b_r, b_w;
    make_sync_pipe(1, &b_r, &b_w);
    gw->slots[gw->last_slot].blit_done_fd = b_r;
    mock_reset_stats();
    wlgpu_win_set_rect(gw, gen, &nw2, 5, 6, 300, 150, 9, 1);
    assert(g_mock.total_reparent_null == 1);
    assert(g_mock.total_set_buf == 1);
    assert(g_mock.last_ahb == gw->slots[gw->last_slot].ahb);
    assert(g_mock.last_acq_fd >= 0 && g_mock.last_acq_fd != b_r);
    assert(gw->parent_nw == &nw2);
    assert(gw->slots[gw->last_slot].sf_busy == 1);
    close(b_w);

    /* 4c: API 29 fallback path (g_sc split symbols cleared, only txSetFrameRate) */
    memset(&g_sc, 0, sizeof(g_sc));
    g_sc.txSetFrameRate = mock_tx_set_fr;
    mock_reset_stats();
    wlgpu_cursor_move(gw, gen, &nw2, 20, 30, 300, 150, 9, 1);
    assert(g_mock.total_set_geom == 1);
    assert(g_mock.total_set_pos == 0);
    assert(g_mock.last_geom_dst.left == 20 && g_mock.last_geom_dst.top == 30 &&
           g_mock.last_geom_dst.right == 320 && g_mock.last_geom_dst.bottom == 180);

    wlgpu_win_lock_op(gw);
    commit_sc_slot(gw, gw->last_slot, -1, 1, &sr1, 0, 0, 64, 64, 1, 90.0f);
    assert(g_mock.total_set_fr == 1 && fnear(g_mock.last_hz, 90.0f) && g_mock.last_fr_compat == 0);
    wlgpu_win_unlock_op(gw);

    while (mock_fire_next_tx_complete(-1)) {}
    wlgpu_win_destroy(&gw);
    assert(fd_is_closed(b_r));
}

/* ---- Test 5: Detach & destroy refcount lifecycle with zero slot/window/fd leaks ---- */
static void test_detach_destroy_refcount_zero_leaks(void) {
    install_api31_sc_ext();
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    ANativeWindow nw1 = { 40 }, nw2 = { 41 };
    ARect sr = { 0, 0, 32, 32 };

    g_wake_check_gw = gw;
    g_wake_calls = 0;
    wlgpu_set_wake_cb(test_wake_cb);

    /* Hold an extra external ref to inspect post-destroy state safely */
    struct wlgpu_win *extra_ref = gw;
    wlgpu_win_ref(extra_ref);
    assert(extra_ref->refs == 2);

    uint32_t gen = wlgpu_win_detach_gen(gw);
    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw1, "test-life") == 1);

    int blit_r[GPU_SLOTS], blit_w[GPU_SLOTS];
    int rel_r[GPU_SLOTS], rel_w[GPU_SLOTS];
    for (int i = 0; i < GPU_SLOTS; i++) {
        int rfd = -1;
        int idx = try_pick_slot(gw, gen, 0, &rfd);
        assert(idx == i);
        gw->slots[idx].ahb = mock_ahb_new(100 + i);
        make_sync_pipe(1, &blit_r[i], &blit_w[i]);
        make_sync_pipe(1, &rel_r[i], &rel_w[i]);
        gw->slots[idx].blit_done_fd = blit_r[i];
        gw->slots[idx].sf_rel_fd = rel_r[i];
        commit_sc_slot(gw, idx, -1, 1, &sr, 0, 0, 32, 32, 0, 0.0f);
    }
    wlgpu_win_unlock_op(gw);
    /* 3 pending callbacks hold 3 refs + owner ref + extra_ref = 5 */
    assert(extra_ref->refs == 5);
    assert(g_mock.live_ahb == GPU_SLOTS);
    assert(g_mock.live_sc == 1);

    /* Detach clears SC, frees sf_rel_fd, clears sf_busy, bumps sc_gen & detach_gen */
    wlgpu_win_detach(gw);
    assert(extra_ref->detached == 1);
    assert(extra_ref->sc == NULL);
    assert(g_mock.live_sc == 0);
    for (int i = 0; i < GPU_SLOTS; i++) {
        assert(extra_ref->slots[i].sf_busy == 0);
        assert(extra_ref->slots[i].sf_rel_fd == -1);
        assert(fd_is_closed(rel_r[i]));
        close(rel_w[i]);
    }

    /* Reattach on nw2, commit 2 frames so 1 new callback is pending when destroy runs */
    uint32_t gen2 = wlgpu_win_detach_gen(gw);
    assert(gen2 > gen);
    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen2, &nw2, "test-life-2") == 1);
    int rfd = -1;
    int a = try_pick_slot(gw, gen2, 0, &rfd);
    commit_sc_slot(gw, a, -1, 1, &sr, 0, 0, 32, 32, 0, 0.0f);
    int b = try_pick_slot(gw, gen2, 0, &rfd);
    commit_sc_slot(gw, b, -1, 1, &sr, 0, 0, 32, 32, 0, 0.0f);
    wlgpu_win_unlock_op(gw);
    assert(mock_pending_count() == 4);
    assert(extra_ref->refs == 6);

    /* Destroy releases owner ref, SC, all 4 AHBs, all 4 blit_done_fds, calls slot_destroy_vk x4 */
    wlgpu_win_destroy(&gw);
    assert(gw == NULL);
    assert(extra_ref->destroyed == 1);
    assert(g_mock.live_sc == 0);
    assert(g_mock.live_ahb == 0);
    assert(g_mock.total_vk_slot_destroys == GPU_SLOTS);
    for (int i = 0; i < GPU_SLOTS; i++) {
        assert(fd_is_closed(blit_r[i]));
        close(blit_w[i]);
    }
    /* Remaining refs: extra_ref (1) + 4 pending callbacks */
    assert(extra_ref->refs == 5);

    /* Late on_tx_complete callbacks after destroy safely drop refs without waking */
    while (mock_fire_next_tx_complete(-1)) {}
    assert(g_wake_calls == 0);
    assert(extra_ref->refs == 1);

    /* Drop final ref -> frees struct wlgpu_win cleanly */
    wlgpu_win_unref(extra_ref);
    assert(g_mock.live_sc == 0);
    assert(g_mock.live_tx == 0);
    assert(g_mock.live_ahb == 0);
    assert(mock_pending_count() == 0);
}

/* ---- Test 6: Aquicast stream stage_slot, zero fd leaks, meta ring, pacing & GL rects ---- */
static void test_stream_stage_meta_pacing_and_gl_rects(void) {
    /* 6a: sink_nw guard prevents ASurfaceControl creation & preserves last_slot across detach */
    install_api31_sc_ext();
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);
    ANativeWindow enc_nw = { 77 }, local_nw = { 78 };
    wlgpu_stream_set_sink_nw(&enc_nw);
    assert(wlgpu_stream_is_sink_nw(&enc_nw) == 1);
    assert(wlgpu_stream_is_sink_nw(&local_nw) == 0);
    assert(wlgpu_stream_is_sink_nw(NULL) == 0);

    uint32_t gen = wlgpu_win_detach_gen(gw);
    ARect sr = { 0, 0, 1248, 688 };
    int acq1_r, acq1_w, acq2_r, acq2_w;
    make_sync_pipe(1, &acq1_r, &acq1_w);
    make_sync_pipe(1, &acq2_r, &acq2_w);

    wlgpu_win_lock_op(gw);
    int rfd = -1;
    int s0 = try_pick_slot(gw, gen, 0, &rfd);
    assert(s0 == 0);
    gw->slots[s0].ahb = mock_ahb_new(200);
    assert(wlgpu_stream_stage_slot(gw, s0, acq1_r, 1, &sr) == 1);
    /* Live staged front buffer stays sf_busy=1 so concurrent pick_slot(prefer_reuse=1) never clobbers last_slot */
    assert(gw->slots[s0].sf_busy == 1);
    assert(gw->slots[s0].stream_acq_fd == acq1_r);
    assert(gw->cur_slot == s0 && gw->last_slot == s0 && gw->last_opaque == 1);
    assert(g_mock.total_stream_dirty_marks == 1);
    assert(wlgpu_win_tx_done_seq(gw, NULL) == 1);

    /* Overwriting same slot's stream_acq_fd closes prior fd without leak */
    assert(wlgpu_stream_stage_slot(gw, s0, acq2_r, 0, &sr) == 1);
    assert(fd_is_closed(acq1_r));
    assert(gw->slots[s0].sf_busy == 1);
    assert(gw->slots[s0].stream_acq_fd == acq2_r);
    assert(gw->last_opaque == 0);
    assert(g_mock.total_stream_dirty_marks == 2);

    /* SHM double-buffering (prefer_reuse=1) MUST pick slot 1 while slot 0 is the live staged front buffer */
    int s1 = pick_slot(gw, gen, 1, 40, &rfd);
    assert(s1 == 1 && gw->last_slot == s0);
    gw->slots[s1].ahb = mock_ahb_new(201);
    /* Simulate wl-comp actively sampling slot 0 while slot 1 finishes staging */
    gw->slots[s0].stream_in_use = 1;
    assert(wlgpu_stream_stage_slot(gw, s1, -1, 1, &sr) == 1);
    assert(gw->slots[s0].sf_busy == 0); /* superseded prev slot released from front-buffer ownership */
    assert(gw->slots[s1].sf_busy == 1 && gw->cur_slot == s1 && gw->last_slot == s1);
    assert(gw->slots[s0].stream_acq_fd == acq2_r); /* still owned by active wl-comp pass until released */

    /* While slot 0 has stream_in_use > 0 and slot 1 is live front buffer, prefer_reuse=1 MUST pick slot 2! */
    int s2 = pick_slot(gw, gen, 1, 40, &rfd);
    assert(s2 == 2 && gw->last_slot == s1);
    release_picked_slot(gw, &gw->slots[s2]);

    /* Once wl-comp finishes sampling slot 0, prefer_reuse=1 cleanly ping-pongs back to slot 0! */
    gw->slots[s0].stream_in_use = 0;
    int s0_again = pick_slot(gw, gen, 1, 40, &rfd);
    assert(s0_again == 0 && fd_is_closed(acq2_r));
    assert(wlgpu_stream_stage_slot(gw, s0_again, -1, 1, &sr) == 1);
    assert(gw->slots[s1].sf_busy == 0 && gw->slots[s0_again].sf_busy == 1 && gw->last_slot == 0);
    wlgpu_win_unlock_op(gw);

    /* wlgpu_win_set_rect with enc_nw must be a no-op (zero ASurfaceControl created) */
    wlgpu_win_set_rect(gw, gen, &enc_nw, 0, 0, 1248, 688, 1000, 1);
    assert(g_mock.live_sc == 0 && g_mock.total_tx_applied == 0);

    /* wlgpu_win_detach clears sf_busy/stream_acq_fd AND preserves last_slot for zero-black-screen switchback */
    int acq3_r, acq3_w;
    make_sync_pipe(1, &acq3_r, &acq3_w);
    wlgpu_win_lock_op(gw);
    assert(wlgpu_stream_stage_slot(gw, s0, acq3_r, 1, &sr) == 1);
    wlgpu_win_unlock_op(gw);
    wlgpu_win_detach(gw);
    assert(fd_is_closed(acq3_r));
    assert(gw->slots[s0].stream_acq_fd == -1 && gw->slots[s0].sf_busy == 0);
    assert(gw->last_slot == s0 && gw->slots[s0].ahb != NULL);
    close(acq1_w);
    close(acq2_w);
    close(acq3_w);

    /* First pick_slot(prefer_reuse=1) after detach_sc_op MUST NOT clobber preserved last_slot! */
    uint32_t gen2 = wlgpu_win_detach_gen(gw);
    wlgpu_win_lock_op(gw);
    int post_det = pick_slot(gw, gen2, 1, 40, &rfd);
    assert(post_det == 1 && gw->last_slot == s0);
    release_picked_slot(gw, &gw->slots[post_det]);
    wlgpu_win_unlock_op(gw);

    /* Hot switchback to local_nw immediately reattaches preserved last_slot! */
    wlgpu_win_set_rect(gw, gen2, &local_nw, 0, 0, 1080, 2400, 1000, 1);
    assert(g_mock.live_sc == 1 && g_mock.total_set_buf == 1 && g_mock.last_ahb == gw->slots[s0].ahb);

    while (mock_fire_next_tx_complete(-1)) {}
    wlgpu_win_destroy(&gw);
    wlgpu_stream_set_sink_nw(NULL);

    /* 6b: 64-entry PTS metadata ring wraparound + exact + <=16us tolerance + miss */
    struct wlgpu_stream_meta_ring ring;
    memset(&ring, 0, sizeof(ring));
    uint32_t ep = 0;
    int64_t mono = 0;
    assert(wlgpu_stream_meta_lookup(&ring, 1000, &ep, &mono) == 0);

    for (int i = 0; i < 80; i++) {
        wlgpu_stream_meta_record(&ring, 100000LL + (int64_t)i * 16667LL, (uint32_t)(i + 1), 200000LL + i);
    }
    /* First 16 entries (0..15) were evicted by wraparound; entries 16..79 remain */
    assert(wlgpu_stream_meta_lookup(&ring, 100000LL, &ep, &mono) == 0);
    int64_t pts79 = 100000LL + 79LL * 16667LL;
    assert(wlgpu_stream_meta_lookup(&ring, pts79, &ep, &mono) == 1);
    assert(ep == 80 && mono == 200079LL);
    /* Tolerance <= 16 us (both +16 and -16 hit; +/-17 misses) */
    assert(wlgpu_stream_meta_lookup(&ring, pts79 + 16LL, &ep, &mono) == 1 && ep == 80);
    assert(wlgpu_stream_meta_lookup(&ring, pts79 - 16LL, &ep, &mono) == 1 && ep == 80);
    assert(wlgpu_stream_meta_lookup(&ring, pts79 + 17LL, &ep, &mono) == 0);
    assert(wlgpu_stream_meta_lookup(&ring, pts79 - 17LL, &ep, &mono) == 0);

    /* 6c: Tail-frame coalescing timer pacing math */
    const int64_t MS = 1000000LL;
    assert(wlgpu_stream_pace_poll_ms(0, 1, 1, 0, 100 * MS) == -1);
    assert(wlgpu_stream_pace_poll_ms(1, 0, 0, 200 * MS, 100 * MS) == -1); /* idle -> strict 0 FPS */
    assert(wlgpu_stream_pace_poll_ms(1, 1, 0, 0, 100 * MS) == 0);
    assert(wlgpu_stream_pace_poll_ms(1, 0, 1, 100 * MS, 100 * MS) == 0);
    /* Ceil rounding: 1ns remaining -> 1ms; 8.3ms remaining -> 9ms */
    assert(wlgpu_stream_pace_poll_ms(1, 1, 0, 100 * MS + 1, 100 * MS) == 1);
    assert(wlgpu_stream_pace_poll_ms(1, 1, 0, 108 * MS + 300000LL, 100 * MS) == 9);
    /* Phase-locked advance vs stale clamp */
    int64_t p60 = 1000000000LL / 60LL;
    int64_t n1 = wlgpu_stream_pace_next_ns(0, 100 * MS, 60);
    assert(n1 == 100 * MS + p60);
    int64_t n2 = wlgpu_stream_pace_next_ns(n1, n1 + 500000LL, 60); /* 0.5ms jitter -> phase-locked */
    assert(n2 == n1 + p60);
    int64_t n3 = wlgpu_stream_pace_next_ns(n2, n2 + 5 * p60, 60);  /* stale -> snapped to now + period */
    assert(n3 == n2 + 6 * p60);

    /* 6d: OpenGL bottom-left Y-origin scissor & viewport conversion on 2560x1440 2x2 atlas */
    int32_t sc_x, sc_y, sc_w, sc_h, vp_x, vp_y, vp_w, vp_h;
    /* Top-left tile (0, 0, 1248, 688) -> GL scissor y = 1440 - 688 = 752 */
    assert(wlgpu_stream_calc_gl_rects(2560, 1440, 0, 0, 1248, 688, 0, 0, 1248, 688,
                                      &sc_x, &sc_y, &sc_w, &sc_h, &vp_x, &vp_y, &vp_w, &vp_h) == 1);
    assert(sc_x == 0 && sc_y == 752 && sc_w == 1248 && sc_h == 688);
    assert(vp_x == 0 && vp_y == 752 && vp_w == 1248 && vp_h == 688);
    /* Bottom-right tile (1312, 752, 1248, 688) -> GL scissor y = 0; 64px gutter strictly untouched */
    assert(wlgpu_stream_calc_gl_rects(2560, 1440, 1312, 752, 1248, 688, 1312, 752, 1248, 688,
                                      &sc_x, &sc_y, &sc_w, &sc_h, &vp_x, &vp_y, &vp_w, &vp_h) == 1);
    assert(sc_x == 1312 && sc_y == 0 && sc_w == 1248 && sc_h == 688);
    assert(vp_x == 1312 && vp_y == 0 && vp_w == 1248 && vp_h == 688);
    /* Out-of-bounds popup in top-left tile gets exact viewport but scissor stays clipped to tile */
    assert(wlgpu_stream_calc_gl_rects(2560, 1440, 0, 0, 1248, 688, 1100, 500, 300, 300,
                                      &sc_x, &sc_y, &sc_w, &sc_h, &vp_x, &vp_y, &vp_w, &vp_h) == 1);
    assert(sc_x == 0 && sc_y == 752 && sc_w == 1248 && sc_h == 688);
    assert(vp_x == 1100 && vp_y == 640 && vp_w == 300 && vp_h == 300);
    /* Degenerate/off-canvas rect rejected */
    assert(wlgpu_stream_calc_gl_rects(2560, 1440, 2600, 0, 100, 100, 2600, 0, 100, 100,
                                      &sc_x, &sc_y, &sc_w, &sc_h, &vp_x, &vp_y, &vp_w, &vp_h) == 0);
}

/* ---- Test 7: Pipelined max_busy=3 (2 pending tx + cur_slot), out-of-order completion & wake ---- */
static void test_pipelined_max_busy_3_and_coalesce_wakeup(void) {
    install_api31_sc_ext();
    struct wlgpu_win *gw = NULL;
    assert(wlgpu_win_ensure(&gw) == gw);

    g_wake_check_gw = gw;
    g_wake_calls = 0;
    g_wake_lock_was_free = 0;
    wlgpu_set_wake_cb(test_wake_cb);

    ANativeWindow nw = { 91 };
    uint32_t gen = wlgpu_win_detach_gen(gw);
    ARect sr = { 0, 0, 1920, 1080 };

    wlgpu_win_lock_op(gw);
    assert(ensure_sc_op(gw, gen, &nw, "test-pipe-144hz") == 1);

    /* Frame 1 -> slot 0 (on screen, busy=1, pending=0) */
    int rfd = -99;
    int s0 = try_pick_slot(gw, gen, 3, &rfd);
    assert(s0 == 0 && rfd == -1);
    gw->slots[s0].ahb = mock_ahb_new(300);
    commit_sc_slot(gw, s0, -1, 1, &sr, 0, 0, 1920, 1080, 0, 144.0f);
    assert(gw->cur_slot == 0 && mock_pending_count() == 0);
    assert(g_mock.total_set_fr_strat == 1 && fnear(g_mock.last_hz, 144.0f));
    assert(g_mock.last_fr_compat == 0 && g_mock.last_fr_strat == 0);

    /* Frame 2 -> slot 1 (1st pending tx, prev=0, busy=2, pending=1) */
    int s1 = try_pick_slot(gw, gen, 3, &rfd);
    assert(s1 == 1 && rfd == -1);
    gw->slots[s1].ahb = mock_ahb_new(301);
    commit_sc_slot(gw, s1, -1, 1, &sr, 0, 0, 1920, 1080, 0, 144.0f);
    assert(gw->cur_slot == 1 && mock_pending_count() == 1);

    /* Frame 3 -> slot 2 MUST succeed with max_busy=3 (2nd pipelined tx, prev=1, slot 3 spare) */
    int s2 = try_pick_slot(gw, gen, 3, &rfd);
    assert(s2 == 2 && rfd == -1);
    gw->slots[s2].ahb = mock_ahb_new(302);
    commit_sc_slot(gw, s2, -1, 1, &sr, 0, 0, 1920, 1080, 0, 144.0f);
    assert(gw->cur_slot == 2 && mock_pending_count() == 2);
    assert(gw->slots[0].sf_busy == 1 && gw->slots[1].sf_busy == 1 &&
           gw->slots[2].sf_busy == 1 && gw->slots[3].sf_busy == 0);

    /* Frame 4 -> busy == 3 >= max_busy(3): returns SLOT_BUSY and arms want_wake for mailbox */
    assert(try_pick_slot(gw, gen, 3, &rfd) == SLOT_BUSY);
    assert(gw->want_wake == 1);

    /* Fire 1st pipelined tx completion (prev=0): frees slot 0, stores rel0_r, wakes mailbox drain */
    int rel0_r, rel0_w;
    make_sync_pipe(1, &rel0_r, &rel0_w);
    assert(mock_fire_next_tx_complete(rel0_r) == 1);
    assert(gw->slots[0].sf_busy == 0 && gw->slots[0].sf_rel_fd == rel0_r);
    assert(gw->slots[1].sf_busy == 1 && gw->slots[2].sf_busy == 1);
    assert(gw->cur_slot == 2 && gw->want_wake == 0);
    assert(g_wake_calls == 1 && g_wake_lock_was_free == 1);

    /* Mailbox drain submits Frame 4 into spare slot 3 (zero HWC release wait, rfd==-1) */
    int s3 = try_pick_slot(gw, gen, 3, &rfd);
    assert(s3 == 3 && rfd == -1);
    gw->slots[s3].ahb = mock_ahb_new(303);
    commit_sc_slot(gw, s3, -1, 1, &sr, 0, 0, 1920, 1080, 0, 144.0f);
    assert(gw->cur_slot == 3 && mock_pending_count() == 2); /* pending: [tx2(prev=1), tx3(prev=2)] */

    /* Frame 5 hits busy==3 -> SLOT_BUSY + want_wake */
    assert(try_pick_slot(gw, gen, 3, &rfd) == SLOT_BUSY);
    assert(gw->want_wake == 1);

    /* Out-of-order completion: tx3 (offset=1, prev=2) completes BEFORE tx2 (offset=0, prev=1) */
    int rel2_r, rel2_w;
    make_sync_pipe(1, &rel2_r, &rel2_w);
    assert(mock_fire_tx_complete_at(1, rel2_r) == 1);
    assert(gw->slots[2].sf_busy == 0 && gw->slots[2].sf_rel_fd == rel2_r);
    assert(gw->slots[1].sf_busy == 1 && gw->slots[3].sf_busy == 1);
    assert(gw->cur_slot == 3 && gw->want_wake == 0);
    assert(g_wake_calls == 2 && g_wake_lock_was_free == 2);

    /* Next pick wraps to slot 0 (next_slot==0) and transfers rel0_r cleanly */
    uint32_t seq0_before = gw->slots[0].use_seq;
    int s4 = try_pick_slot(gw, gen, 3, &rfd);
    assert(s4 == 0 && rfd == rel0_r);
    assert(gw->slots[0].use_seq == seq0_before + 1);
    assert(gw->slots[0].sf_rel_fd == -1);
    close(rel0_r);
    close(rel0_w);
    commit_sc_slot(gw, s4, -1, 1, &sr, 0, 0, 1920, 1080, 0, 144.0f);
    assert(gw->cur_slot == 0 && mock_pending_count() == 2); /* pending: [tx2(prev=1), tx4(prev=3)] */

    /* Now tx2 (prev=1) arrives: releases slot 1 cleanly without disturbing slots 0 or 3 */
    int rel1_r, rel1_w;
    make_sync_pipe(1, &rel1_r, &rel1_w);
    assert(mock_fire_next_tx_complete(rel1_r) == 1);
    assert(gw->slots[1].sf_busy == 0 && gw->slots[1].sf_rel_fd == rel1_r);
    assert(gw->slots[0].sf_busy == 1 && gw->slots[3].sf_busy == 1 && gw->cur_slot == 0);

    /* Drain remaining tx4 (prev=3) */
    assert(mock_fire_next_tx_complete(-1) == 1);
    assert(gw->slots[3].sf_busy == 0 && gw->slots[0].sf_busy == 1 && gw->cur_slot == 0);
    assert(mock_pending_count() == 0);

    wlgpu_win_unlock_op(gw);
    wlgpu_win_destroy(&gw);
    assert(gw == NULL);
    assert(fd_is_closed(rel1_r) && fd_is_closed(rel2_r));
    close(rel1_w);
    close(rel2_w);
}

static void test_overlay_validate_and_shadow_hollow_verts(void) {
    /* 1. Overlay validation: slot bounds, dim cap, 16 MiB single cap, 32 MiB total cap, stride & offset */
    int32_t dx = 0, dy = 0, dw = 0, dh = 0;
    size_t nb = 0;

    /* Valid full upload (100x50 RGBA8888, tight stride) */
    assert(wlgpu_overlay_validate_upload(1, 100, 50, 0, 0, 0, 0,
                                         100 * 50 * 4, 0, 100 * 4,
                                         0, 0, &dx, &dy, &dw, &dh, &nb) == 1);
    assert(dx == 0 && dy == 0 && dw == 100 && dh == 50 && nb == 20000);

    /* Reject out-of-range tex_id (0, 65) and dim (>4096 or 0) */
    assert(wlgpu_overlay_validate_upload(0, 16, 16, 0, 0, 0, 0, 1024, 0, 64, 0, 0, &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(65, 16, 16, 0, 0, 0, 0, 1024, 0, 64, 0, 0, &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(1, 4097, 1, 0, 0, 0, 0, 4097 * 4, 0, 4097 * 4, 0, 0, &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(1, 0, 16, 0, 0, 0, 0, 1024, 0, 64, 0, 0, &dx, &dy, &dw, &dh, &nb) == 0);

    /* Reject single texture > 16 MiB (2048x2049x4 > 16 MiB) while allowing exact 2048x2048x4 (16 MiB) */
    assert(wlgpu_overlay_validate_upload(1, 2048, 2048, 0, 0, 0, 0,
                                         16U * 1024U * 1024U, 0, 2048 * 4,
                                         0, 0, &dx, &dy, &dw, &dh, &nb) == 1);
    assert(nb == 16U * 1024U * 1024U);
    assert(wlgpu_overlay_validate_upload(1, 2048, 2049, 0, 0, 0, 0,
                                         20U * 1024U * 1024U, 0, 2048 * 4,
                                         0, 0, &dx, &dy, &dw, &dh, &nb) == 0);

    /* Reject total > 32 MiB, allow in-place replacement of existing 16 MiB slot at 32 MiB cap */
    assert(wlgpu_overlay_validate_upload(3, 16, 16, 0, 0, 0, 0,
                                         1024, 0, 64, 0, 32U * 1024U * 1024U,
                                         &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(1, 2048, 2048, 0, 0, 0, 0,
                                         16U * 1024U * 1024U, 0, 2048 * 4,
                                         16U * 1024U * 1024U, 32U * 1024U * 1024U,
                                         &dx, &dy, &dw, &dh, &nb) == 1);

    /* Partial dirty-rect update with full-texture stride & non-zero byteOffset */
    size_t full_cap = 128U * 64U * 4U;
    size_t off = (10U * 128U + 20U) * 4U;
    assert(wlgpu_overlay_validate_upload(2, 128, 64, 20, 10, 30, 15,
                                         full_cap, off, 128 * 4,
                                         full_cap, full_cap, &dx, &dy, &dw, &dh, &nb) == 1);
    assert(dx == 20 && dy == 10 && dw == 30 && dh == 15);
    /* Dirty rect overflowing right/bottom or stride < dw*4 or short buffer rejected */
    assert(wlgpu_overlay_validate_upload(2, 128, 64, 100, 10, 30, 15, full_cap, 0, 128 * 4, full_cap, full_cap, &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(2, 128, 64, 20, 10, 30, 15, full_cap, 0, 30 * 4 - 4, full_cap, full_cap, &dx, &dy, &dw, &dh, &nb) == 0);
    assert(wlgpu_overlay_validate_upload(2, 128, 64, 20, 10, 30, 15, off + 100, off, 128 * 4, full_cap, full_cap, &dx, &dy, &dw, &dh, &nb) == 0);

    /* 2. Analytic shadow vertex builder: 10-vertex hollow strip vs 4-vertex solid quad */
    float verts[40];
    int nv_hollow = wlgpu_shadow_build_vertices(1920, 1080, 100.0f, 100.0f, 600.0f, 400.0f,
                                                16.0f, 20.0f, 0.0f, 1, verts);
    assert(nv_hollow == 10);
    /* Closed ring wraps v8==v0 and v9==v1, with outer |local_x| == 300+50 = 350 and inner |local_x| == 300-16-1 = 283 */
    assert(verts[0 * 4 + 2] == -350.0f && verts[0 * 4 + 3] == -250.0f);
    assert(verts[1 * 4 + 2] == -283.0f && verts[1 * 4 + 3] == -183.0f);
    assert(verts[8 * 4 + 0] == verts[0 * 4 + 0] && verts[8 * 4 + 1] == verts[0 * 4 + 1]);
    assert(verts[9 * 4 + 0] == verts[1 * 4 + 0] && verts[9 * 4 + 1] == verts[1 * 4 + 1]);

    /* Solid mode or tiny window (inner <= 2px) gracefully returns 4-vertex solid quad */
    int nv_solid = wlgpu_shadow_build_vertices(1920, 1080, 100.0f, 100.0f, 600.0f, 400.0f,
                                               16.0f, 20.0f, 0.0f, 0, verts);
    assert(nv_solid == 4);
    int nv_tiny = wlgpu_shadow_build_vertices(1920, 1080, 100.0f, 100.0f, 30.0f, 30.0f,
                                              14.0f, 12.0f, 0.0f, 1, verts);
    assert(nv_tiny == 4);
    assert(wlgpu_shadow_build_vertices(0, 1080, 0, 0, 100, 100, 0, 10, 0, 1, verts) == 0);
}

int main(void) {
    printf("Running wlgpu_sc_test...\n");
    RUN_TEST(test_slot_allocation_exhaustion_and_wakeup);
    RUN_TEST(test_cancel_wait_and_pick_slot_races);
    RUN_TEST(test_ext_vsync_tx_done_and_wake_outside_lock);
    RUN_TEST(test_geometry_cursor_move_and_set_rect);
    RUN_TEST(test_detach_destroy_refcount_zero_leaks);
    RUN_TEST(test_stream_stage_meta_pacing_and_gl_rects);
    RUN_TEST(test_pipelined_max_busy_3_and_coalesce_wakeup);
    RUN_TEST(test_overlay_validate_and_shadow_hollow_verts);
    printf("wlgpu_sc_test: %d/%d tests passed.\n", g_tests_passed, g_tests_passed);
    return 0;
}
