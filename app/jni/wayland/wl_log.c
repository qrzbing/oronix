/*
 * In-process ring buffer for libwlbridge.so native logs (OronixWL).
 * Zero dynamic allocation; pure leaf mutex g_wl_log_lock.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "wl_log.h"

#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

static pthread_mutex_t g_wl_log_lock = PTHREAD_MUTEX_INITIALIZER;
static char g_wl_log_ring[WL_LOG_RING_CAP][WL_LOG_LINE_MAX];
static uint32_t g_wl_log_head = 0;
static uint32_t g_wl_log_count = 0;

static char prio_to_char(int prio) {
    if (prio >= ANDROID_LOG_ERROR) return 'E';
    if (prio == ANDROID_LOG_WARN) return 'W';
    if (prio == ANDROID_LOG_INFO) return 'I';
    return 'D';
}

/*
 * Sanitize buf in-place to a single line safe for JNI NewStringUTF (Modified UTF-8):
 * - Control chars (< 0x20, 0x7f), CR, LF, TAB -> ' '
 * - Valid 2-byte and 3-byte BMP non-surrogate UTF-8 preserved
 * - Invalid, truncated, or 4-byte UTF-8 replaced with '?'
 */
static size_t sanitize_line_inplace(char *buf, size_t buf_cap) {
    if (!buf || buf_cap == 0) return 0;
    buf[buf_cap - 1] = '\0';
    size_t cap = buf_cap - 1;
    size_t r = 0, w = 0;
    while (buf[r] != '\0' && w < cap) {
        unsigned char c = (unsigned char)buf[r];
        if (c < 0x20 || c == 0x7f) {
            buf[w++] = ' ';
            r++;
        } else if (c < 0x80) {
            buf[w++] = (char)c;
            r++;
        } else if (c >= 0xC2 && c <= 0xDF) {
            unsigned char c1 = (unsigned char)buf[r + 1];
            if ((c1 & 0xC0) == 0x80 && w + 2 <= cap) {
                buf[w++] = (char)c;
                buf[w++] = (char)c1;
                r += 2;
            } else {
                buf[w++] = '?';
                r++;
            }
        } else if (c >= 0xE0 && c <= 0xEF) {
            unsigned char c1 = (unsigned char)buf[r + 1];
            unsigned char c2 = (c1 != '\0') ? (unsigned char)buf[r + 2] : 0;
            int valid = ((c1 & 0xC0) == 0x80) && ((c2 & 0xC0) == 0x80);
            if (valid) {
                if (c == 0xE0 && c1 < 0xA0) valid = 0;
                else if (c == 0xED && c1 >= 0xA0) valid = 0;
            }
            if (valid && w + 3 <= cap) {
                buf[w++] = (char)c;
                buf[w++] = (char)c1;
                buf[w++] = (char)c2;
                r += 3;
            } else {
                buf[w++] = '?';
                r++;
            }
        } else if (c >= 0xF0 && c <= 0xF4) {
            buf[w++] = '?';
            r++;
            int extra = 0;
            while (extra < 3 && ((unsigned char)buf[r] & 0xC0) == 0x80) {
                r++;
                extra++;
            }
        } else {
            buf[w++] = '?';
            r++;
        }
    }
    while (w > 0 && buf[w - 1] == ' ') w--;
    buf[w] = '\0';
    return w;
}

void wl_log_write(int prio, const char *tag, const char *fmt, ...) {
    const char *safe_tag = (tag && tag[0]) ? tag : "OronixWL";

    char msg[WL_LOG_LINE_MAX];
    if (fmt) {
        va_list ap;
        va_start(ap, fmt);
        int mn = vsnprintf(msg, sizeof(msg), fmt, ap);
        va_end(ap);
        if (mn < 0) msg[0] = '\0';
        msg[sizeof(msg) - 1] = '\0';
    } else {
        msg[0] = '\0';
    }

    struct timespec ts;
    struct tm tm_buf;
    int hh = 0, mm = 0, ss = 0, ms = 0;
    if (clock_gettime(CLOCK_REALTIME, &ts) == 0) {
        ms = (int)(ts.tv_nsec / 1000000L);
        if (ms < 0) ms = 0;
        if (ms > 999) ms = 999;
        if (localtime_r(&ts.tv_sec, &tm_buf) != NULL || gmtime_r(&ts.tv_sec, &tm_buf) != NULL) {
            hh = tm_buf.tm_hour;
            mm = tm_buf.tm_min;
            ss = tm_buf.tm_sec;
        }
    }

    char entry[WL_LOG_LINE_MAX];
    int en = snprintf(entry, sizeof(entry), "%02d:%02d:%02d.%03d %c/%s: %s",
                      hh, mm, ss, ms, prio_to_char(prio), safe_tag, msg);
    if (en < 0) entry[0] = '\0';
    entry[sizeof(entry) - 1] = '\0';
    size_t entry_len = sanitize_line_inplace(entry, sizeof(entry));

    pthread_mutex_lock(&g_wl_log_lock);
    memcpy(g_wl_log_ring[g_wl_log_head], entry, entry_len + 1U);
    g_wl_log_head = (g_wl_log_head + 1U) % WL_LOG_RING_CAP;
    if (g_wl_log_count < WL_LOG_RING_CAP) g_wl_log_count++;
    pthread_mutex_unlock(&g_wl_log_lock);

    __android_log_print(prio, safe_tag, "%s", msg);
}

int wl_log_snapshot(char (*out_lines)[WL_LOG_LINE_MAX], int max_lines) {
    if (!out_lines || max_lines <= 0) return 0;
    if (max_lines > WL_LOG_RING_CAP) max_lines = WL_LOG_RING_CAP;

    pthread_mutex_lock(&g_wl_log_lock);
    uint32_t avail = g_wl_log_count;
    uint32_t take = avail < (uint32_t)max_lines ? avail : (uint32_t)max_lines;
    uint32_t start = (g_wl_log_head + WL_LOG_RING_CAP - take) % WL_LOG_RING_CAP;
    for (uint32_t i = 0; i < take; i++) {
        memcpy(out_lines[i], g_wl_log_ring[(start + i) % WL_LOG_RING_CAP], WL_LOG_LINE_MAX);
        out_lines[i][WL_LOG_LINE_MAX - 1] = '\0';
    }
    pthread_mutex_unlock(&g_wl_log_lock);
    return (int)take;
}

size_t wl_log_format_recent(char *out_buf, size_t cap, int max_lines) {
    if (!out_buf || cap == 0) return 0;
    out_buf[0] = '\0';
    if (max_lines <= 0) return 0;
    if (max_lines > WL_LOG_RING_CAP) max_lines = WL_LOG_RING_CAP;

    size_t pos = 0;
    pthread_mutex_lock(&g_wl_log_lock);
    uint32_t avail = g_wl_log_count;
    uint32_t take = avail < (uint32_t)max_lines ? avail : (uint32_t)max_lines;
    uint32_t start = (g_wl_log_head + WL_LOG_RING_CAP - take) % WL_LOG_RING_CAP;
    for (uint32_t i = 0; i < take; i++) {
        const char *line = g_wl_log_ring[(start + i) % WL_LOG_RING_CAP];
        size_t len = strnlen(line, WL_LOG_LINE_MAX - 1);
        size_t need = len + (pos > 0 ? 1U : 0U);
        if (pos + need >= cap) break;
        if (pos > 0) out_buf[pos++] = '\n';
        if (len > 0) {
            memcpy(out_buf + pos, line, len);
            pos += len;
        }
    }
    pthread_mutex_unlock(&g_wl_log_lock);

    out_buf[pos] = '\0';
    return pos;
}

void wl_log_reset(void) {
    pthread_mutex_lock(&g_wl_log_lock);
    g_wl_log_head = 0;
    g_wl_log_count = 0;
    pthread_mutex_unlock(&g_wl_log_lock);
}
