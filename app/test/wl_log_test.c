/*
 * Host unit test for the in-process libwlbridge.so native log ring buffer
 * (app/jni/wayland/wl_log.c + Java_today_honkai_oronix_WaylandServer_nativeRecentLogs).
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <ctype.h>
#include <pthread.h>

static int is_valid_prefix(const char *line) {
    /* Expect "HH:MM:SS.mmm X/..." */
    if (!line || strlen(line) < 16) return 0;
    if (!isdigit((unsigned char)line[0]) || !isdigit((unsigned char)line[1]) || line[2] != ':') return 0;
    if (!isdigit((unsigned char)line[3]) || !isdigit((unsigned char)line[4]) || line[5] != ':') return 0;
    if (!isdigit((unsigned char)line[6]) || !isdigit((unsigned char)line[7]) || line[8] != '.') return 0;
    if (!isdigit((unsigned char)line[9]) || !isdigit((unsigned char)line[10]) || !isdigit((unsigned char)line[11])) return 0;
    if (line[12] != ' ') return 0;
    char p = line[13];
    if (p != 'I' && p != 'W' && p != 'E' && p != 'D') return 0;
    if (line[14] != '/') return 0;
    return 1;
}

static void test_empty_and_basic_order(void) {
    wl_log_reset();

    char lines[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
    assert(wl_log_snapshot(lines, WL_LOG_RING_CAP) == 0);
    assert(wl_log_snapshot(lines, 0) == 0);
    assert(wl_log_snapshot(lines, -5) == 0);
    assert(wl_log_snapshot(NULL, 10) == 0);

    char buf[1024];
    buf[0] = 'X';
    assert(wl_log_format_recent(buf, sizeof(buf), 10) == 0);
    assert(buf[0] == '\0');

    jstring js = Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(&g_wl_jni_env, NULL, 10);
    assert(strcmp((const char *)js, "") == 0);

    LOGI("compositor ready %d", 1);
    LOGW("dmabuf fallback %s", "linear");
    LOGE("fatal test %d", 42);

    int n = wl_log_snapshot(lines, WL_LOG_RING_CAP);
    assert(n == 3);
    for (int i = 0; i < n; i++) {
        assert(is_valid_prefix(lines[i]));
        assert(strchr(lines[i], '\n') == NULL);
    }
    assert(strstr(lines[0], "I/OronixWL: compositor ready 1") != NULL);
    assert(strstr(lines[1], "W/OronixWL: dmabuf fallback linear") != NULL);
    assert(strstr(lines[2], "E/OronixWL: fatal test 42") != NULL);

    /* maxLines clamping to most recent subset in chronological order */
    int n2 = wl_log_snapshot(lines, 2);
    assert(n2 == 2);
    assert(strstr(lines[0], "W/OronixWL: dmabuf fallback linear") != NULL);
    assert(strstr(lines[1], "E/OronixWL: fatal test 42") != NULL);

    /* JNI export returns newline-joined lines and handles <= 0 */
    js = Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(&g_wl_jni_env, NULL, 2);
    const char *jstr = (const char *)js;
    const char *nl = strchr(jstr, '\n');
    assert(nl != NULL);
    assert(strchr(nl + 1, '\n') == NULL);
    assert(strstr(jstr, "dmabuf fallback linear") != NULL);
    assert(strstr(nl + 1, "fatal test 42") != NULL);

    js = Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(&g_wl_jni_env, NULL, 0);
    assert(strcmp((const char *)js, "") == 0);
    js = Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(&g_wl_jni_env, NULL, -1);
    assert(strcmp((const char *)js, "") == 0);
}

static void test_wraparound_and_clamping(void) {
    wl_log_reset();

    const int total = 300;
    for (int i = 0; i < total; i++) {
        LOGI("seq-%04d", i);
    }

    char lines[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
    /* Request more than WL_LOG_RING_CAP -> clamped to WL_LOG_RING_CAP */
    int n = wl_log_snapshot(lines, WL_LOG_RING_CAP + 50);
    assert(n == WL_LOG_RING_CAP);

    int first_expected = total - WL_LOG_RING_CAP;
    for (int i = 0; i < n; i++) {
        char expect[32];
        snprintf(expect, sizeof(expect), "I/OronixWL: seq-%04d", first_expected + i);
        assert(strstr(lines[i], expect) != NULL);
    }

    /* Request last 5 lines */
    int n5 = wl_log_snapshot(lines, 5);
    assert(n5 == 5);
    for (int i = 0; i < 5; i++) {
        char expect[32];
        snprintf(expect, sizeof(expect), "I/OronixWL: seq-%04d", total - 5 + i);
        assert(strstr(lines[i], expect) != NULL);
    }

    /* Full formatted output fits in WL_LOG_RING_CAP * WL_LOG_LINE_MAX + 1 */
    char big[WL_LOG_RING_CAP * WL_LOG_LINE_MAX + 1];
    size_t written = wl_log_format_recent(big, sizeof(big), WL_LOG_RING_CAP);
    assert(written > 0 && written < sizeof(big));
    assert(big[written] == '\0');
    int newlines = 0;
    for (size_t i = 0; i < written; i++) {
        if (big[i] == '\n') newlines++;
    }
    assert(newlines == WL_LOG_RING_CAP - 1);

    /* Tight buffer cap stops on clean line boundary */
    char tiny[64];
    size_t tw = wl_log_format_recent(tiny, sizeof(tiny), WL_LOG_RING_CAP);
    assert(tw < sizeof(tiny) && tiny[tw] == '\0');
    assert(strchr(tiny, '\n') == NULL); /* Only 1 line fits in 64 bytes */
    assert(strstr(tiny, "seq-0172") != NULL);

    wl_log_reset();
    assert(wl_log_snapshot(lines, WL_LOG_RING_CAP) == 0);
}

static void test_truncation_and_sanitization(void) {
    wl_log_reset();

    /* Very long ASCII line */
    char long_msg[600];
    memset(long_msg, 'A', sizeof(long_msg) - 1);
    long_msg[sizeof(long_msg) - 1] = '\0';
    LOGW("%s", long_msg);

    /* Embedded newlines, CR, TAB, bell, DEL */
    LOGI("line1\nline2\r\nline3\tbell\x07""del\x7f""end   ");

    /* Valid BMP UTF-8 + invalid bytes + 4-byte emoji (unsafe for JNI NewStringUTF) */
    LOGI("ok-中文-\xFF\xFE-emoji-\xF0\x9F\x98\x80-tail");

    /* Long 3-byte UTF-8 sequence truncated at WL_LOG_LINE_MAX boundary */
    char utf8_long[400];
    size_t u = 0;
    while (u + 3 < sizeof(utf8_long)) {
        utf8_long[u++] = (char)0xE4;
        utf8_long[u++] = (char)0xB8;
        utf8_long[u++] = (char)0xAD; /* '中' */
    }
    utf8_long[u] = '\0';
    LOGI("%s", utf8_long);

    char lines[8][WL_LOG_LINE_MAX];
    int n = wl_log_snapshot(lines, 8);
    assert(n == 4);

    /* Line 0: truncated cleanly, NUL-terminated */
    assert(is_valid_prefix(lines[0]));
    assert(strlen(lines[0]) == WL_LOG_LINE_MAX - 1);

    /* Line 1: no control characters or embedded newlines, trailing spaces trimmed */
    assert(is_valid_prefix(lines[1]));
    for (size_t i = 0; lines[1][i] != '\0'; i++) {
        unsigned char c = (unsigned char)lines[1][i];
        assert(c >= 0x20 && c != 0x7f);
    }
    assert(strstr(lines[1], "line1 line2  line3 bell del end") != NULL);
    assert(lines[1][strlen(lines[1]) - 1] != ' ');

    /* Line 2: valid BMP UTF-8 kept, invalid & 4-byte replaced with '?' */
    assert(strstr(lines[2], "ok-中文-?\?-emoji-?-tail") != NULL);

    /* Line 3: truncated UTF-8 contains zero orphan lead/continuation bytes */
    size_t l3 = strlen(lines[3]);
    assert(l3 < WL_LOG_LINE_MAX);
    for (size_t i = 0; i < l3; ) {
        unsigned char c = (unsigned char)lines[3][i];
        if (c < 0x80) {
            i++;
        } else if (c >= 0xE0 && c <= 0xEF) {
            assert(i + 2 < l3);
            assert(((unsigned char)lines[3][i + 1] & 0xC0) == 0x80);
            assert(((unsigned char)lines[3][i + 2] & 0xC0) == 0x80);
            i += 3;
        } else {
            assert(0 && "unexpected UTF-8 lead/continuation byte after sanitization");
        }
    }
}

struct stress_arg {
    int tid;
    volatile int *stop_readers;
};

static void *writer_thread(void *arg) {
    struct stress_arg *sa = (struct stress_arg *)arg;
    for (int i = 0; i < 200; i++) {
        if (i % 3 == 0) LOGW("t%d-warn-%d", sa->tid, i);
        else LOGI("t%d-info-%d", sa->tid, i);
    }
    return NULL;
}

static void *reader_thread(void *arg) {
    struct stress_arg *sa = (struct stress_arg *)arg;
    char snap[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
    char fmt[WL_LOG_RING_CAP * WL_LOG_LINE_MAX + 1];
    while (!__atomic_load_n(sa->stop_readers, __ATOMIC_ACQUIRE)) {
        int n = wl_log_snapshot(snap, WL_LOG_RING_CAP);
        assert(n >= 0 && n <= WL_LOG_RING_CAP);
        for (int i = 0; i < n; i++) {
            assert(is_valid_prefix(snap[i]));
            assert(strchr(snap[i], '\n') == NULL);
        }
        size_t len = wl_log_format_recent(fmt, sizeof(fmt), 32);
        assert(len < sizeof(fmt) && fmt[len] == '\0');
    }
    return NULL;
}

static void test_concurrent_stress_and_glock_safety(void) {
    wl_log_reset();

    /* Logging while holding g_lock must remain deadlock-free (g_wl_log_lock is pure leaf). */
    pthread_mutex_lock(&g_lock);
    LOGW("logged while g_lock held");
    pthread_mutex_unlock(&g_lock);

    char single[4][WL_LOG_LINE_MAX];
    assert(wl_log_snapshot(single, 4) == 1);
    assert(strstr(single[0], "logged while g_lock held") != NULL);

    volatile int stop_readers = 0;
    pthread_t writers[4];
    pthread_t readers[2];
    struct stress_arg wargs[4];
    struct stress_arg rargs[2];

    for (int i = 0; i < 2; i++) {
        rargs[i].tid = i;
        rargs[i].stop_readers = &stop_readers;
        assert(pthread_create(&readers[i], NULL, reader_thread, &rargs[i]) == 0);
    }
    for (int i = 0; i < 4; i++) {
        wargs[i].tid = i;
        wargs[i].stop_readers = &stop_readers;
        assert(pthread_create(&writers[i], NULL, writer_thread, &wargs[i]) == 0);
    }
    for (int i = 0; i < 4; i++) {
        assert(pthread_join(writers[i], NULL) == 0);
    }
    __atomic_store_n(&stop_readers, 1, __ATOMIC_RELEASE);
    for (int i = 0; i < 2; i++) {
        assert(pthread_join(readers[i], NULL) == 0);
    }

    char final_lines[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
    int n = wl_log_snapshot(final_lines, WL_LOG_RING_CAP);
    assert(n == WL_LOG_RING_CAP);
    for (int i = 0; i < n; i++) {
        assert(is_valid_prefix(final_lines[i]));
        assert(strstr(final_lines[i], "/OronixWL: t") != NULL);
    }
}

static void test_send_error_and_first_frame_logging(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    wl_log_reset();

    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);

    /* 1. Protocol error via dispatch_msg -> send_error() logs into wl_log ring */
    wl_test_send_req(cidx, 9999, 0, NULL); /* invalid object id */
    assert(g_clients[cidx].dead == 1);
    char lines[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
    int n = wl_log_snapshot(lines, WL_LOG_RING_CAP);
    int found_err = 0;
    for (int i = 0; i < n; i++) {
        if (strstr(lines[i], "W/OronixWL: wl_display.error client=0 obj=1 code=0: invalid object") != NULL) {
            found_err++;
        }
    }
    assert(found_err == 1);
    wl_test_teardown_client(cidx, peer);

    /* 2. First-frame summary: strictly once per mapped window lifecycle, reset on destroy/reuse */
    wl_log_reset();
    cidx = wl_test_setup_client(0, &peer);
    wl_test_send_u32_1(cidx, 1, 1, 2); /* get_registry */
    wl_test_send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx, 2, G_SHM, "wl_shm", 1, 4);
    wl_test_send_bind(cidx, 2, G_XDG_BASE, "xdg_wm_base", 3, 5);
    wl_test_send_bind(cidx, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 3, 6);

    /* Window 1: wl_shm ARGB8888 with full opaque region */
    wl_test_send_u32_1(cidx, 3, 0, 20);      /* create_surface */
    wl_test_send_u32_2(cidx, 5, 2, 21, 20);  /* get_xdg_surface */
    wl_test_send_u32_1(cidx, 21, 1, 22);     /* get_toplevel */
    wl_test_send_req(cidx, 20, 6, NULL);     /* initial commit */
    struct wl_surf *s1 = surf_get(&g_clients[cidx], 20);
    assert(s1 && s1->win_idx >= 0);
    int wid1 = g_wins[s1->win_idx].win_id;
    ANativeWindow nw1 = { .dummy = 10 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&nw1, 320, 240, 320, 240, 120, 0) == JNI_TRUE);

    wl_test_create_shm_buf(cidx, 4, 100, 101, 320, 240, 0, 0x00112233U, 1, 1);
    wl_test_send_u32_1(cidx, 3, 1, 40); /* create_region(40) */
    {
        struct msg_buf rm = {.n = 0};
        mb_i32(&rm, 0); mb_i32(&rm, 0); mb_i32(&rm, 320); mb_i32(&rm, 240);
        wl_test_send_req(cidx, 40, 1, &rm); /* wl_region.add */
    }
    wl_test_send_u32_1(cidx, 20, 4, 40); /* set_opaque_region(40) */
    wl_test_send_req(cidx, 40, 0, NULL); /* destroy region */

    /* Commit 3 frames -> must log exactly ONE first-frame summary for win 1 */
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);

    n = wl_log_snapshot(lines, WL_LOG_RING_CAP);
    char expect1[128];
    snprintf(expect1, sizeof(expect1), "I/OronixWL: win %d first frame: wl_shm 320x240 fmt=0 opaque=1", wid1);
    int ff1 = 0;
    for (int i = 0; i < n; i++) {
        if (strstr(lines[i], "first frame:") != NULL) {
            assert(strstr(lines[i], expect1) != NULL);
            ff1++;
        }
    }
    assert(ff1 == 1);

    /* Destroy window 1 and create window 2 (reuses g_wins[0] slot) -> dmabuf ARGB8888 via mailbox */
    wl_test_send_req(cidx, 22, 0, NULL); /* xdg_toplevel.destroy */
    wl_test_send_req(cidx, 21, 0, NULL); /* xdg_surface.destroy */
    wl_test_send_req(cidx, 20, 0, NULL); /* wl_surface.destroy */

    wl_test_send_u32_1(cidx, 3, 0, 30);      /* create_surface */
    wl_test_send_u32_2(cidx, 5, 2, 31, 30);  /* get_xdg_surface */
    wl_test_send_u32_1(cidx, 31, 1, 32);     /* get_toplevel */
    wl_test_send_req(cidx, 30, 6, NULL);     /* initial commit */
    struct wl_surf *s2 = surf_get(&g_clients[cidx], 30);
    assert(s2 && s2->win_idx == 0); /* reused slot 0 */
    int wid2 = g_wins[s2->win_idx].win_id;
    assert(wid2 != wid1);
    ANativeWindow nw2 = { .dummy = 11 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid2, (jobject)&nw2, 640, 480, 640, 480, 120, 0) == JNI_TRUE);

    wl_test_create_dmabuf(cidx, 6, 110, 111, 640, 480, 0x34325241U /* ARGB8888 */, 1, 1);
    /* Force first frame through mailbox drain to verify deferred path also logs once */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    wl_test_attach_commit(cidx, 30, 111, 0, 0, 1);
    g_wl_gpu.present_try_rc = 1;
    wl_test_run_pending();
    /* Second frame must NOT log again */
    wl_test_attach_commit(cidx, 30, 111, 0, 0, 1);

    n = wl_log_snapshot(lines, WL_LOG_RING_CAP);
    char expect2[128];
    snprintf(expect2, sizeof(expect2), "I/OronixWL: win %d first frame: dmabuf 640x480 fmt=0x%x opaque=0",
             wid2, 0x34325241U);
    int ff2 = 0, total_ff = 0;
    for (int i = 0; i < n; i++) {
        if (strstr(lines[i], "first frame:") != NULL) {
            total_ff++;
            if (strstr(lines[i], expect2) != NULL) ff2++;
        }
    }
    assert(ff2 == 1);
    assert(total_ff == 2);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
}

int main(void) {
    test_empty_and_basic_order();
    test_wraparound_and_clamping();
    test_truncation_and_sanitization();
    test_concurrent_stress_and_glock_safety();
    test_send_error_and_first_frame_logging();
    printf("wl_log_test: all tests passed\n");
    return 0;
}
