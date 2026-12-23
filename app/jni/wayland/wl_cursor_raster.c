/*
 * Pure CPU 4x4 SSAA cursor rasterizer and refcounted premultiplied-RGBA8888
 * cursor pixel buffer helpers (zero Vulkan/Binder/libm dependencies).
 */
#include "wlbridge_priv.h"

struct cursor_pix *cursor_pix_alloc(uint32_t w, uint32_t h) {
    if (w == 0 || h == 0 || w > MAX_CURSOR_DIM || h > MAX_CURSOR_DIM) return NULL;
    size_t npix = (size_t)w * (size_t)h;
    struct cursor_pix *p = malloc(sizeof(*p) + npix * sizeof(uint32_t));
    if (!p) return NULL;
    p->refs = 1;
    p->w = w;
    p->h = h;
    return p;
}

void cursor_pix_ref(struct cursor_pix *p) {
    if (p) __atomic_fetch_add(&p->refs, 1, __ATOMIC_RELAXED);
}

void cursor_pix_unref(struct cursor_pix *p) {
    if (!p) return;
    if (__atomic_sub_fetch(&p->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        free(p);
    }
}

int32_t round_f32(float v) {
    return (int32_t)(v >= 0.0f ? (v + 0.5f) : (v - 0.5f));
}

float clamp_f32(float v, float lo, float hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

int32_t cursor_default_size_px(const struct wl_win *win, int32_t eff_s120) {
    int32_t sz = win_v2d_x(win, log_to_phys(24, eff_s120));
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    return sz;
}

int32_t cursor_default_hotspot(int32_t sz) {
    int32_t m = sz / 16;
    return m >= 2 ? m : 2;
}

static int point_in_poly(float x, float y, const float *vx, const float *vy, int n) {
    int inside = 0;
    for (int i = 0, j = n - 1; i < n; j = i++) {
        if (((vy[i] > y) != (vy[j] > y)) &&
            (x < (vx[j] - vx[i]) * (y - vy[i]) / (vy[j] - vy[i]) + vx[i])) {
            inside = !inside;
        }
    }
    return inside;
}

static float seg_dist_sq(float px, float py, float ax, float ay, float bx, float by) {
    float abx = bx - ax, aby = by - ay;
    float apx = px - ax, apy = py - ay;
    float denom = abx * abx + aby * aby;
    float t = denom > 0.0f ? (apx * abx + apy * aby) / denom : 0.0f;
    if (t < 0.0f) t = 0.0f;
    else if (t > 1.0f) t = 1.0f;
    float dx = px - (ax + t * abx);
    float dy = py - (ay + t * aby);
    return dx * dx + dy * dy;
}

struct cursor_pix *cursor_rasterize_default_arrow(int32_t sz) {
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    struct cursor_pix *pix = cursor_pix_alloc((uint32_t)sz, (uint32_t)sz);
    if (!pix) return NULL;

    static const float nx[7] = { 0.00f, 0.00f, 0.21f, 0.36f, 0.49f, 0.34f, 0.59f };
    static const float ny[7] = { 0.00f, 0.78f, 0.60f, 0.90f, 0.84f, 0.54f, 0.54f };
    int32_t margin = cursor_default_hotspot(sz);
    float sc = (float)(sz - 2 * margin);
    float vx[7], vy[7];
    for (int i = 0; i < 7; i++) {
        vx[i] = (float)margin + nx[i] * sc;
        vy[i] = (float)margin + ny[i] * sc;
    }
    float bw = (float)sz * 0.055f;
    if (bw < 1.25f) bw = 1.25f;
    float bw2 = bw * bw;

    for (int32_t y = 0; y < sz; y++) {
        uint32_t *row = pix->rgba + (size_t)y * (size_t)sz;
        for (int32_t x = 0; x < sz; x++) {
            uint32_t sum_rgb = 0, sum_a = 0;
            for (int sy = 0; sy < 4; sy++) {
                float py = (float)y + ((float)sy + 0.5f) * 0.25f;
                for (int sx = 0; sx < 4; sx++) {
                    float px = (float)x + ((float)sx + 0.5f) * 0.25f;
                    if (point_in_poly(px, py, vx, vy, 7)) {
                        sum_rgb += 255U;
                        sum_a += 255U;
                    } else {
                        float md2 = bw2 + 1.0f;
                        for (int i = 0, j = 6; i < 7; j = i++) {
                            float d2 = seg_dist_sq(px, py, vx[j], vy[j], vx[i], vy[i]);
                            if (d2 < md2) md2 = d2;
                        }
                        if (md2 <= bw2) {
                            sum_a += 255U; /* opaque black outline */
                        }
                    }
                }
            }
            uint32_t c = (sum_rgb + 8U) >> 4;
            uint32_t a = (sum_a + 8U) >> 4;
            if (c > a) c = a; /* guarantee valid premultiplied alpha */
            row[x] = (a << 24) | (c << 16) | (c << 8) | c;
        }
    }
    return pix;
}

struct cursor_pix *cursor_rasterize_tablet_reticle(int32_t sz) {
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    struct cursor_pix *pix = cursor_pix_alloc((uint32_t)sz, (uint32_t)sz);
    if (!pix) return NULL;

    float half = (float)(sz / 2);
    float cx = half + 0.5f;
    float cy = half + 0.5f;
    float stroke_half = (float)sz * 0.032f;
    if (stroke_half < 0.75f) stroke_half = 0.75f;
    float halo = (float)sz * 0.042f;
    if (halo < 1.0f) halo = 1.0f;
    float dot_r = stroke_half * 1.25f;
    float dot_r2 = dot_r * dot_r;
    float dot_halo_r = dot_r + halo;
    float dot_halo_r2 = dot_halo_r * dot_halo_r;
    float halo2 = halo * halo;
    float arm_in = half * 0.36f;
    if (arm_in < dot_halo_r + 1.2f) arm_in = dot_halo_r + 1.2f;
    float arm_out = half * 0.82f;
    if (arm_out + halo > half - 1.5f) arm_out = half - 1.5f - halo;
    if (arm_out < arm_in + 2.0f) arm_out = arm_in + 2.0f;

    for (int32_t y = 0; y < sz; y++) {
        uint32_t *row = pix->rgba + (size_t)y * (size_t)sz;
        for (int32_t x = 0; x < sz; x++) {
            uint32_t sum_rgb = 0, sum_a = 0;
            for (int sy = 0; sy < 4; sy++) {
                float py = (float)y + ((float)sy + 0.5f) * 0.25f;
                float dy = py - cy;
                float ady = dy >= 0.0f ? dy : -dy;
                for (int sx = 0; sx < 4; sx++) {
                    float px = (float)x + ((float)sx + 0.5f) * 0.25f;
                    float dx = px - cx;
                    float adx = dx >= 0.0f ? dx : -dx;
                    float r2 = dx * dx + dy * dy;
                    int in_white = (r2 <= dot_r2) ||
                                   (ady <= stroke_half && adx >= arm_in && adx <= arm_out) ||
                                   (adx <= stroke_half && ady >= arm_in && ady <= arm_out);
                    if (in_white) {
                        sum_rgb += 255U;
                        sum_a += 255U;
                    } else {
                        int in_halo = (r2 <= dot_halo_r2);
                        if (!in_halo) {
                            float qx = adx < arm_in ? (arm_in - adx)
                                                    : (adx > arm_out ? (adx - arm_out) : 0.0f);
                            float qy = ady > stroke_half ? (ady - stroke_half) : 0.0f;
                            if (qx * qx + qy * qy <= halo2) in_halo = 1;
                        }
                        if (!in_halo) {
                            float vx = adx > stroke_half ? (adx - stroke_half) : 0.0f;
                            float vy = ady < arm_in ? (arm_in - ady)
                                                    : (ady > arm_out ? (ady - arm_out) : 0.0f);
                            if (vx * vx + vy * vy <= halo2) in_halo = 1;
                        }
                        if (in_halo) {
                            sum_a += 255U; /* opaque black outline */
                        }
                    }
                }
            }
            uint32_t c = (sum_rgb + 8U) >> 4;
            uint32_t a = (sum_a + 8U) >> 4;
            if (c > a) c = a; /* guarantee valid premultiplied alpha */
            row[x] = (a << 24) | (c << 16) | (c << 8) | c;
        }
    }
    return pix;
}
