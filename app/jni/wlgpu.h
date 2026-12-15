#ifndef ARCHDROID_WLGPU_H
#define ARCHDROID_WLGPU_H

#include <android/native_window.h>
#include <stdint.h>

struct wlgpu_buf;
struct wlgpu_win;

/* Try to initialize host Turnip Vulkan ICD + ASurfaceControl (API 29+). Returns 1 if ready. */
int wlgpu_init(void);
void wlgpu_shutdown(void);
int wlgpu_available(void);

/* Takes ownership of dmabuf fd on both success and failure (closes on failure). */
struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier);
void wlgpu_free_dmabuf(struct wlgpu_buf *b);

/* Blit imported dmabuf into a 3-buffered AHardwareBuffer and present via child ASurfaceControl. */
int wlgpu_present(struct wlgpu_win **winp, ANativeWindow *nw,
                  int32_t phys_w, int32_t phys_h, struct wlgpu_buf *b);
void wlgpu_win_detach(struct wlgpu_win *w);
void wlgpu_win_destroy(struct wlgpu_win **winp);

#endif
