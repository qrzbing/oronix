/*
 * In-process ring buffer for libwlbridge.so native logs (OronixWL).
 * Mirrors LOGI/LOGW/LOGE into a fixed 32 KiB static BSS ring before calling
 * __android_log_print so native compositor/GPU diagnostics remain available
 * on OEM ROMs (e.g. Honor MagicOS) that suppress logcat/logd by default.
 *
 * Lock safety invariant: g_wl_log_lock is a pure leaf mutex protecting only
 * fixed-size memcpy + index updates (no malloc, no I/O, no formatting, no
 * __android_log_print, and never nested with g_lock/g_vk_lock/g_lifecycle_lock).
 */
#ifndef ORONIX_WL_LOG_H
#define ORONIX_WL_LOG_H

#include <android/log.h>
#include <stddef.h>

#define WL_LOG_RING_CAP 128
#define WL_LOG_LINE_MAX 256

#pragma GCC visibility push(hidden)

void wl_log_write(int prio, const char *tag, const char *fmt, ...)
    __attribute__((format(printf, 3, 4)));

/* Copy up to max_lines most recent entries in chronological order into out_lines
 * (each slot WL_LOG_LINE_MAX bytes). Returns count copied (0..WL_LOG_RING_CAP). */
int wl_log_snapshot(char (*out_lines)[WL_LOG_LINE_MAX], int max_lines);

/* Format up to max_lines most recent entries joined by '\n' into out_buf.
 * Returns bytes written (excluding NUL). Always NUL-terminates when cap > 0. */
size_t wl_log_format_recent(char *out_buf, size_t cap, int max_lines);

/* Reset ring buffer state (used by unit tests). */
void wl_log_reset(void);

#pragma GCC visibility pop

#endif
