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

int main(void) {
    test_empty_and_basic_order();
    test_wraparound_and_clamping();
    test_truncation_and_sanitization();
    test_concurrent_stress_and_glock_safety();
    printf("wl_log_test: all tests passed\n");
    return 0;
}
