#ifndef ARCHDROID_WLGPU_H
#define ARCHDROID_WLGPU_H

#include <android/native_window.h>
#include <stdint.h>

#define WLGPU_MOD_LINEAR 0ULL
#define WLGPU_MOD_QCOM_COMPRESSED 0x0500000000000001ULL

struct wlgpu_buf;
struct wlgpu_win;

/* Try to initialize host Turnip Vulkan ICD + ASurfaceControl (API 29+). Returns 1 if ready. */
int wlgpu_init(void);
void wlgpu_shutdown(void);
void wlgpu_wait_idle(void);
int wlgpu_available(void);
int wlgpu_has_ubwc(void);
int wlgpu_has_sync_fd(void);

/* Takes ownership of dmabuf fd on both success and failure (closes on failure). */
struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier);
void wlgpu_free_dmabuf(struct wlgpu_buf *b);

/* Blit imported dmabuf (optional src crop when sw>0 && sh>0) into a pooled AHardwareBuffer
 * and present via child ASurfaceControl. When async sync_fd is active and the blit is still
 * in flight, *out_done_fd receives a sync_file fd (caller closes) signaling read completion;
 * otherwise *out_done_fd is set to -1. */
int wlgpu_present(struct wlgpu_win **winp, ANativeWindow *nw,
                  int32_t phys_w, int32_t phys_h, float target_hz,
                  int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                  struct wlgpu_buf *b, int *out_done_fd);
void wlgpu_win_detach(struct wlgpu_win *w);
void wlgpu_win_destroy(struct wlgpu_win **winp);

#endif
