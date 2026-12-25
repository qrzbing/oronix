package today.honkai.oronix.desktop;

import today.honkai.oronix.desktop.spi.DesktopFrameOut;
import today.honkai.oronix.desktop.spi.DesktopLayerSpec;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

/**
 * Pure-JVM frame validation, zero-copy monotonic Z-order check, zero-GC stable insertion sorting,
 * and host-managed overlay texture pool / VRAM quota ledger for Oronix Desktop SPI v1.
 * Zero {@code android.*} dependencies so it runs directly under host JVM tests.
 */
public final class DesktopSpiLogic {
    public static final int MAX_FRAME_LAYERS = DesktopSpiVersion.MAX_FRAME_LAYERS;
    public static final int MAX_DESKTOP_WINDOWS = DesktopSpiVersion.MAX_DESKTOP_WINDOWS;
    public static final int MAX_OVERLAY_TEXTURES = DesktopSpiVersion.MAX_OVERLAY_TEXTURES;
    public static final int MAX_OVERLAY_TEX_DIM_PX = DesktopSpiVersion.MAX_OVERLAY_TEX_DIM_PX;
    public static final long MAX_OVERLAY_SINGLE_BYTES = DesktopSpiVersion.MAX_OVERLAY_SINGLE_BYTES;
    public static final long MAX_OVERLAY_VRAM_BYTES = DesktopSpiVersion.MAX_OVERLAY_VRAM_BYTES;

    public static final int VALID_LAYER_FLAGS_MASK =
        DesktopLayerSpec.FLAG_OPAQUE
        | DesktopLayerSpec.FLAG_CLIP_RECT
        | DesktopLayerSpec.FLAG_CLIP_ROUNDED
        | DesktopLayerSpec.FLAG_INCLUDE_POPUPS
        | DesktopLayerSpec.FLAG_FILTER_NEAREST
        | DesktopLayerSpec.FLAG_PREMULTIPLIED
        | DesktopLayerSpec.FLAG_UV_CROP
        | DesktopLayerSpec.FLAG_GRAD_HORIZ
        | DesktopLayerSpec.FLAG_SHADOW_HOLLOW
        | DesktopLayerSpec.FLAG_CSD_CROP;

    private static final float MAX_SHADOW_BLUR_PX = 256f;
    private static final float MAX_SHADOW_SPREAD_PX = 256f;

    private DesktopSpiLogic() {}

    public static boolean isValidLayerType(int type) {
        return type >= DesktopLayerSpec.TYPE_SOLID_RECT
            && type <= DesktopLayerSpec.TYPE_SHADOW_RECT;
    }

    /**
     * Checks in O(N) with zero allocations whether emitted layers are already sorted by
     * non-decreasing {@code zOrder}, enabling direct zero-copy JNI submission.
     */
    public static boolean isZOrderMonotonic(DesktopFrameOut out) {
        if (out == null) return true;
        int n = Math.max(0, Math.min(out.layerCount, Math.min(out.capacity, MAX_FRAME_LAYERS)));
        return isZOrderMonotonic(out.intData, n);
    }

    public static boolean isZOrderMonotonic(int[] intData, int layerCount) {
        if (intData == null || layerCount <= 1) return true;
        int limit = Math.min(layerCount, intData.length / DesktopFrameOut.INT_STRIDE);
        if (limit <= 1) return true;
        int prevZ = intData[DesktopFrameOut.I_Z_ORDER];
        for (int i = 1; i < limit; i++) {
            int z = intData[i * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_Z_ORDER];
            if (z < prevZ) return false;
            prevZ = z;
        }
        return true;
    }

    public static boolean validatePixelBufferBounds(
            int bufferRemainingBytes, int rowWidthPx, int rowCount, int strideBytes) {
        if (bufferRemainingBytes <= 0 || rowWidthPx <= 0 || rowCount <= 0 || strideBytes <= 0) {
            return false;
        }
        long rowBytes = (long) rowWidthPx * 4L;
        if ((long) strideBytes < rowBytes) return false;
        long required = (long) (rowCount - 1) * (long) strideBytes + rowBytes;
        return required > 0L && (long) bufferRemainingBytes >= required;
    }

    public static long computeTextureBytes(int width, int height) {
        if (width <= 0 || height <= 0
                || width > MAX_OVERLAY_TEX_DIM_PX || height > MAX_OVERLAY_TEX_DIM_PX) {
            return -1L;
        }
        long bytes = (long) width * (long) height * 4L;
        return bytes <= MAX_OVERLAY_SINGLE_BYTES ? bytes : -1L;
    }

    /**
     * Host-managed overlay texture handle allocator ({@code 1..64}) and VRAM quota ledger
     * ({@code <= 16 MiB} single texture, {@code <= 4096 px} dimension, {@code <= 32 MiB} total).
     */
    public static final class OverlayTexturePool {
        private final boolean[] allocated = new boolean[MAX_OVERLAY_TEXTURES];
        private final int[] widths = new int[MAX_OVERLAY_TEXTURES];
        private final int[] heights = new int[MAX_OVERLAY_TEXTURES];
        private final long[] bytesBySlot = new long[MAX_OVERLAY_TEXTURES];
        private int allocatedCount = 0;
        private long totalVramBytes = 0L;

        public int allocateOrReplace(
                int requestedTexId, int width, int height,
                int strideBytes, int bufferRemainingBytes) {
            long bytes = computeTextureBytes(width, height);
            if (bytes <= 0L) return 0;
            if (!validatePixelBufferBounds(bufferRemainingBytes, width, height, strideBytes)) {
                return 0;
            }
            if (requestedTexId == 0) {
                if (totalVramBytes + bytes > MAX_OVERLAY_VRAM_BYTES) return 0;
                int slot = findFreeSlot();
                if (slot < 0) return 0;
                allocated[slot] = true;
                widths[slot] = width;
                heights[slot] = height;
                bytesBySlot[slot] = bytes;
                allocatedCount++;
                totalVramBytes += bytes;
                return slot + 1;
            }
            if (requestedTexId < 1 || requestedTexId > MAX_OVERLAY_TEXTURES) return 0;
            int slot = requestedTexId - 1;
            if (!allocated[slot]) return 0;
            long nextTotal = totalVramBytes - bytesBySlot[slot] + bytes;
            if (nextTotal > MAX_OVERLAY_VRAM_BYTES) return 0;
            widths[slot] = width;
            heights[slot] = height;
            bytesBySlot[slot] = bytes;
            totalVramBytes = nextTotal;
            return requestedTexId;
        }

        public boolean validateDirtyRectUpdate(
                int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                int strideBytes, int bufferRemainingBytes) {
            if (texId < 1 || texId > MAX_OVERLAY_TEXTURES) return false;
            int slot = texId - 1;
            if (!allocated[slot]) return false;
            if (dirtyX < 0 || dirtyY < 0 || dirtyW <= 0 || dirtyH <= 0) return false;
            if ((long) dirtyX + (long) dirtyW > (long) widths[slot]) return false;
            if ((long) dirtyY + (long) dirtyH > (long) heights[slot]) return false;
            return validatePixelBufferBounds(bufferRemainingBytes, dirtyW, dirtyH, strideBytes);
        }

        public boolean release(int texId) {
            if (texId < 1 || texId > MAX_OVERLAY_TEXTURES) return false;
            int slot = texId - 1;
            if (!allocated[slot]) return false;
            allocated[slot] = false;
            totalVramBytes -= bytesBySlot[slot];
            bytesBySlot[slot] = 0L;
            widths[slot] = 0;
            heights[slot] = 0;
            allocatedCount--;
            return true;
        }

        public void releaseAll() {
            for (int i = 0; i < MAX_OVERLAY_TEXTURES; i++) {
                allocated[i] = false;
                widths[i] = 0;
                heights[i] = 0;
                bytesBySlot[i] = 0L;
            }
            allocatedCount = 0;
            totalVramBytes = 0L;
        }

        public boolean isAllocated(int texId) {
            return texId >= 1 && texId <= MAX_OVERLAY_TEXTURES && allocated[texId - 1];
        }

        public int getWidth(int texId) {
            return isAllocated(texId) ? widths[texId - 1] : 0;
        }

        public int getHeight(int texId) {
            return isAllocated(texId) ? heights[texId - 1] : 0;
        }

        public int getAllocatedCount() {
            return allocatedCount;
        }

        public long getTotalVramBytes() {
            return totalVramBytes;
        }

        private int findFreeSlot() {
            for (int i = 0; i < MAX_OVERLAY_TEXTURES; i++) {
                if (!allocated[i]) return i;
            }
            return -1;
        }
    }

    /**
     * Reusable 120Hz zero-GC frame validator and Z-order normalizer.
     *
     * <p>When all emitted layers are valid and already monotonically sorted by {@code zOrder},
     * {@link #prepareFrame(DesktopFrameOut, int, int, OverlayTexturePool)} sets
     * {@link #usedZeroCopyFastPath()} to {@code true} and exposes {@code out.intData} /
     * {@code out.floatData} directly for zero-copy JNI submission. Otherwise it performs a
     * zero-allocation stable insertion sort into its pre-allocated scratch buffers.</p>
     */
    public static final class FrameNormalizer {
        private final int[] orderIdx = new int[MAX_FRAME_LAYERS];
        private final int[] sortedInts = new int[MAX_FRAME_LAYERS * DesktopFrameOut.INT_STRIDE];
        private final float[] sortedFloats = new float[MAX_FRAME_LAYERS * DesktopFrameOut.FLOAT_STRIDE];
        private final int[] seenWinIds = new int[MAX_DESKTOP_WINDOWS];

        private int[] activeInts = sortedInts;
        private float[] activeFloats = sortedFloats;
        private int activeLayerCount = 0;
        private int droppedLayerCount = 0;
        private boolean zeroCopyFastPath = true;

        public int prepareFrame(
                DesktopFrameOut out, int canvasW, int canvasH, OverlayTexturePool overlayPool) {
            activeLayerCount = 0;
            droppedLayerCount = 0;
            zeroCopyFastPath = true;
            if (out == null) {
                activeInts = sortedInts;
                activeFloats = sortedFloats;
                return 0;
            }
            int maxCap = Math.min(out.capacity, MAX_FRAME_LAYERS);
            int rawCount = out.layerCount;
            if (rawCount < 0) {
                rawCount = 0;
                out.layerCount = 0;
            } else if (rawCount > maxCap) {
                droppedLayerCount += (rawCount - maxCap);
                rawCount = maxCap;
                out.layerCount = maxCap;
            }
            if (rawCount == 0) {
                activeInts = out.intData;
                activeFloats = out.floatData;
                return 0;
            }

            int[] ints = out.intData;
            float[] floats = out.floatData;
            int validCount = 0;
            int seenWinCount = 0;
            boolean monotonic = true;
            int prevZ = Integer.MIN_VALUE;

            for (int i = 0; i < rawCount; i++) {
                int ib = i * DesktopFrameOut.INT_STRIDE;
                int fb = i * DesktopFrameOut.FLOAT_STRIDE;
                int type = ints[ib + DesktopFrameOut.I_TYPE];
                if (!isValidLayerType(type)) {
                    droppedLayerCount++;
                    continue;
                }
                int targetId = ints[ib + DesktopFrameOut.I_TARGET_ID];
                int subTarget = ints[ib + DesktopFrameOut.I_SUB_TARGET];
                if (type == DesktopLayerSpec.TYPE_WAYLAND_WINDOW
                        || type == DesktopLayerSpec.TYPE_WAYLAND_POPUP) {
                    if (targetId <= 0 || subTarget < 0) {
                        droppedLayerCount++;
                        continue;
                    }
                    int winPos = indexOfWin(seenWinCount, targetId);
                    if (winPos < 0) {
                        if (seenWinCount >= MAX_DESKTOP_WINDOWS) {
                            droppedLayerCount++;
                            continue;
                        }
                        seenWinIds[seenWinCount++] = targetId;
                    }
                } else if (type == DesktopLayerSpec.TYPE_OVERLAY_TEXTURE) {
                    if (targetId < 1 || targetId > MAX_OVERLAY_TEXTURES) {
                        droppedLayerCount++;
                        continue;
                    }
                    if (overlayPool != null && !overlayPool.isAllocated(targetId)) {
                        droppedLayerCount++;
                        continue;
                    }
                }

                float dstX = floats[fb + DesktopFrameOut.F_DST_X];
                float dstY = floats[fb + DesktopFrameOut.F_DST_Y];
                float dstW = floats[fb + DesktopFrameOut.F_DST_W];
                float dstH = floats[fb + DesktopFrameOut.F_DST_H];
                if (!Float.isFinite(dstX) || !Float.isFinite(dstY)
                        || !Float.isFinite(dstW) || !Float.isFinite(dstH)
                        || dstW <= 0f || dstH <= 0f) {
                    droppedLayerCount++;
                    continue;
                }

                int flags = ints[ib + DesktopFrameOut.I_FLAGS] & VALID_LAYER_FLAGS_MASK;
                if ((flags & DesktopLayerSpec.FLAG_CLIP_RECT) != 0) {
                    float cx = floats[fb + DesktopFrameOut.F_CLIP_X];
                    float cy = floats[fb + DesktopFrameOut.F_CLIP_Y];
                    float cw = floats[fb + DesktopFrameOut.F_CLIP_W];
                    float ch = floats[fb + DesktopFrameOut.F_CLIP_H];
                    if (!Float.isFinite(cx) || !Float.isFinite(cy)
                            || !Float.isFinite(cw) || !Float.isFinite(ch)
                            || cw <= 0f || ch <= 0f) {
                        droppedLayerCount++;
                        continue;
                    }
                    if (canvasW > 0 && canvasH > 0) {
                        float x0 = Math.max(0f, cx);
                        float y0 = Math.max(0f, cy);
                        float x1 = Math.min((float) canvasW, cx + cw);
                        float y1 = Math.min((float) canvasH, cy + ch);
                        if (x1 <= x0 || y1 <= y0) {
                            droppedLayerCount++;
                            continue;
                        }
                        floats[fb + DesktopFrameOut.F_CLIP_X] = x0;
                        floats[fb + DesktopFrameOut.F_CLIP_Y] = y0;
                        floats[fb + DesktopFrameOut.F_CLIP_W] = x1 - x0;
                        floats[fb + DesktopFrameOut.F_CLIP_H] = y1 - y0;
                    }
                }
                ints[ib + DesktopFrameOut.I_FLAGS] = flags;

                /* Normalize UV bounds to [0..1] with uvL <= uvR and uvT <= uvB. */
                float uvL = floats[fb + DesktopFrameOut.F_UV_L];
                float uvT = floats[fb + DesktopFrameOut.F_UV_T];
                float uvR = floats[fb + DesktopFrameOut.F_UV_R];
                float uvB = floats[fb + DesktopFrameOut.F_UV_B];
                if (!Float.isFinite(uvL) || !Float.isFinite(uvT)
                        || !Float.isFinite(uvR) || !Float.isFinite(uvB)) {
                    uvL = 0f; uvT = 0f; uvR = 1f; uvB = 1f;
                } else {
                    uvL = clamp01(uvL);
                    uvT = clamp01(uvT);
                    uvR = clamp01(uvR);
                    uvB = clamp01(uvB);
                    if (uvR < uvL) uvR = uvL;
                    if (uvB < uvT) uvB = uvT;
                }
                floats[fb + DesktopFrameOut.F_UV_L] = uvL;
                floats[fb + DesktopFrameOut.F_UV_T] = uvT;
                floats[fb + DesktopFrameOut.F_UV_R] = uvR;
                floats[fb + DesktopFrameOut.F_UV_B] = uvB;

                /* Clamp cornerRadius, alpha, borderWidth/shadowSpread, and shadowBlur. */
                float cr = floats[fb + DesktopFrameOut.F_CORNER_RADIUS];
                floats[fb + DesktopFrameOut.F_CORNER_RADIUS] = Float.isFinite(cr) ? Math.max(0f, cr) : 0f;

                float alpha = floats[fb + DesktopFrameOut.F_ALPHA];
                floats[fb + DesktopFrameOut.F_ALPHA] = Float.isFinite(alpha) ? clamp01(alpha) : 0f;

                float bwOrSpread = floats[fb + DesktopFrameOut.F_BORDER_WIDTH];
                if (!Float.isFinite(bwOrSpread)) {
                    bwOrSpread = 0f;
                } else if (type == DesktopLayerSpec.TYPE_SHADOW_RECT) {
                    bwOrSpread = Math.max(-MAX_SHADOW_SPREAD_PX, Math.min(MAX_SHADOW_SPREAD_PX, bwOrSpread));
                } else {
                    bwOrSpread = Math.max(0f, bwOrSpread);
                }
                floats[fb + DesktopFrameOut.F_BORDER_WIDTH] = bwOrSpread;

                float blur = floats[fb + DesktopFrameOut.F_SHADOW_BLUR];
                floats[fb + DesktopFrameOut.F_SHADOW_BLUR] = Float.isFinite(blur)
                    ? Math.max(0f, Math.min(MAX_SHADOW_BLUR_PX, blur))
                    : 0f;

                int z = ints[ib + DesktopFrameOut.I_Z_ORDER];
                if (validCount > 0 && z < prevZ) {
                    monotonic = false;
                }
                prevZ = z;
                orderIdx[validCount++] = i;
            }

            activeLayerCount = validCount;
            if (droppedLayerCount == 0 && monotonic) {
                zeroCopyFastPath = true;
                activeInts = ints;
                activeFloats = floats;
                return validCount;
            }

            /* Stable insertion sort over orderIdx[0..validCount-1] by zOrder (zero allocation). */
            if (!monotonic) {
                for (int i = 1; i < validCount; i++) {
                    int keyIdx = orderIdx[i];
                    int keyZ = ints[keyIdx * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_Z_ORDER];
                    int j = i - 1;
                    while (j >= 0) {
                        int prevIdx = orderIdx[j];
                        int cmpZ = ints[prevIdx * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_Z_ORDER];
                        if (cmpZ <= keyZ) break;
                        orderIdx[j + 1] = prevIdx;
                        j--;
                    }
                    orderIdx[j + 1] = keyIdx;
                }
            }

            for (int dst = 0; dst < validCount; dst++) {
                int src = orderIdx[dst];
                System.arraycopy(
                    ints, src * DesktopFrameOut.INT_STRIDE,
                    sortedInts, dst * DesktopFrameOut.INT_STRIDE,
                    DesktopFrameOut.INT_STRIDE);
                System.arraycopy(
                    floats, src * DesktopFrameOut.FLOAT_STRIDE,
                    sortedFloats, dst * DesktopFrameOut.FLOAT_STRIDE,
                    DesktopFrameOut.FLOAT_STRIDE);
            }
            zeroCopyFastPath = false;
            activeInts = sortedInts;
            activeFloats = sortedFloats;
            return validCount;
        }

        public int[] activeIntData() {
            return activeInts;
        }

        public float[] activeFloatData() {
            return activeFloats;
        }

        public int activeLayerCount() {
            return activeLayerCount;
        }

        public int droppedLayerCount() {
            return droppedLayerCount;
        }

        public boolean usedZeroCopyFastPath() {
            return zeroCopyFastPath;
        }

        private int indexOfWin(int count, int winId) {
            for (int i = 0; i < count; i++) {
                if (seenWinIds[i] == winId) return i;
            }
            return -1;
        }

        private static float clamp01(float v) {
            return v < 0f ? 0f : (v > 1f ? 1f : v);
        }
    }
}
