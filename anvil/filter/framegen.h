// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

static inline double fg_time(double a, double b, int k, int mult)
{
    return a + (b - a) * k / mult;
}

// Map a synthetic timestamp to the half-interval available from an NPU
// midpoint. Before the midpoint the endpoints are prev->mid, afterwards
// mid->curr. The returned local t is in (0,1), and the original-flow scale is
// 0.5 because each half covers only half of the input interval.
static inline bool fg_midpoint_span(int k, int mult, float *t, float *flow_scale)
{
    if (k <= 0 || k >= mult || 2 * k == mult) return false;
    *flow_scale = 0.5f;
    *t = 2 * k < mult ? (float)(2 * k) / mult
                      : (float)(2 * k - mult) / mult;
    return true;
}

// Sample luma changes and histogram distance together to avoid treating a
// camera pan as a cut simply because corresponding pixels changed.
static bool fg_cut(const uint8_t *a, int sa, const uint8_t *b, int sb, int w, int h)
{
    int hist[32] = {0}, count = 0, sad = 0, diff = 0;
    for (int y = 4; y < h; y += 12)
        for (int x = 4; x < w; x += 12) {
            int p = a[y*sa+x], q = b[y*sb+x];
            hist[p >> 3]++;
            hist[q >> 3]--;
            sad += abs(p-q);
            count++;
        }
    for (int i = 0; i < 32; i++) diff += abs(hist[i]);
    return sad > count * 28 && (diff > count / 2 || sad > count * 75);
}

// Estimate forward displacements from decoded pictures when the bitstream's
// motion refers to a different frame (B frames) or is missing. Each 24x24
// block searches a sparse grid at decreasing radii, preferring small motion.
static void fg_motion(const uint8_t *a, int sa, const uint8_t *b, int sb,
                      int w, int h, float *fx, float *fy, int spacing)
{
    for (int y = 0; y < h; y += 24) {
        for (int x = 0; x < w; x += 24) {
            int bx = 0, by = 0, best = 0x7fffffff;
            for (int step = 8; step; step /= 2) {
                int cx = bx, cy = by;
                for (int dy = cy-step; dy <= cy+step; dy += step)
                    for (int dx = cx-step; dx <= cx+step; dx += step) {
                        if (x-dx < 0 || x+24-dx > w || y-dy < 0 || y+24-dy > h)
                            continue;
                        // The previous winner was already scored. Ties never replace it.
                        if (step < 8 && dx == cx && dy == cy) continue;
                        int score = abs(dx) + abs(dy);
                        for (int j = 2; j < 24; j += 5) {
                            const uint8_t *src = a + (y+j-dy)*sa+x-dx;
                            const uint8_t *dst = b + (y+j)*sb+x;
                            for (int i = 2; i < 24; i += 5)
                                score += abs(src[i] - dst[i]);
                            if (score >= best) break;
                        }
                        if (score < best) { best = score; bx = dx; by = dy; }
                    }
                if (best == 0) break;
            }
            // The 24-pixel blocks align to both the dense and 1-in-4 grids.
            for (int j = y; j < y+24 && j < h; j += spacing)
                for (int i = x; i < x+24 && i < w; i += spacing) {
                    int pos = (j / spacing) * (w / spacing) + i / spacing;
                    fx[pos] = bx;
                    fy[pos] = by;
                }
        }
    }
}

static inline int fg_offset(int pos, int size, int span, float shift)
{
    int x = pos + (int)lrintf(shift);
    return x < 0 ? 0 : x > size-span ? size-span : x;
}

// Transport the nearest original and the ANVIL midpoint to time t using
// Vulkan's smoothed quarter-resolution flow. Both are already in YUV.
// Contiguous row fragments allow the ARM compiler to vectorize the mix.
static void fg_warp(uint8_t *out, int so, const uint8_t *real, int sr,
                    const uint8_t *mid, int sm, int w, int h, int scale,
                    const float *fx, const float *fy, float t)
{
    const int tile = 16 / scale, pitch = w * scale / 4;
    const float real_dt = (t < 0.5f ? -t : 1.f-t) / scale;
    const float mid_dt = (0.5f-t) / scale;
    const int weight = (int)lrintf(512.f * fminf(t, 1.f-t));
    for (int y = 0; y < h; y += tile) {
        int rows = h-y < tile ? h-y : tile;
        for (int x = 0; x < w; x += tile) {
            int cols = w-x < tile ? w-x : tile;
            int idx = ((y+rows/2)*scale/4)*pitch + (x+cols/2)*scale/4;
            int ax = fg_offset(x,w,cols,fx[idx]*real_dt);
            int ay = fg_offset(y,h,rows,fy[idx]*real_dt);
            int mx = fg_offset(x,w,cols,fx[idx]*mid_dt);
            int my = fg_offset(y,h,rows,fy[idx]*mid_dt);
            for (int j = 0; j < rows; j++) {
                const uint8_t *a = real + (ay+j)*sr + ax;
                const uint8_t *m = mid + (my+j)*sm + mx;
                uint8_t *d = out + (y+j)*so + x;
                for (int i = 0; i < cols; i++)
                    d[i] = (a[i]*(256-weight) + m[i]*weight + 128) >> 8;
            }
        }
    }
}
