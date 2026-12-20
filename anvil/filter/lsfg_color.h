// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <stdint.h>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>

// BT.709 limited range, Q8. Process two rows together: one interleaved
// load per pixel produces both luma and the 2x2 mean for chroma.
static inline uint8x8_t lsfg_luma(uint8x8_t r, uint8x8_t g, uint8x8_t b)
{
    uint16x8_t y = vmull_u8(r, vdup_n_u8(47));
    y = vmlal_u8(y, g, vdup_n_u8(157));
    y = vmlal_u8(y, b, vdup_n_u8(16));
    return vadd_u8(vrshrn_n_u16(y, 8), vdup_n_u8(16));
}

static inline uint8x16_t lsfg_luma16(uint8x16x4_t rgb)
{
    return vcombine_u8(
        lsfg_luma(vget_low_u8(rgb.val[0]), vget_low_u8(rgb.val[1]), vget_low_u8(rgb.val[2])),
        lsfg_luma(vget_high_u8(rgb.val[0]), vget_high_u8(rgb.val[1]), vget_high_u8(rgb.val[2])));
}

static inline int16x8_t lsfg_mean(uint8x16_t a, uint8x16_t b)
{
    return vreinterpretq_s16_u16(vrshrq_n_u16(vpadalq_u8(vpaddlq_u8(a), b), 2));
}

// Both supported video widths are multiples of 16 and heights are even.
static void lsfg_rgba420(const uint8_t *src, int pitch, uint8_t *const *dst,
                         const int *stride, int w, int h)
{
    for (int y = 0; y < h; y += 2) {
        uint8_t *luma = dst[0] + y * stride[0];
        uint8_t *u = dst[1] + y / 2 * stride[1];
        uint8_t *v = dst[2] + y / 2 * stride[2];
        for (int x = 0; x < w; x += 16) {
            uint8x16x4_t a = vld4q_u8(src + x * 4);
            uint8x16x4_t b = vld4q_u8(src + pitch + x * 4);
            vst1q_u8(luma + x, lsfg_luma16(a));
            vst1q_u8(luma + stride[0] + x, lsfg_luma16(b));
            int16x8_t r = lsfg_mean(a.val[0], b.val[0]);
            int16x8_t g = lsfg_mean(a.val[1], b.val[1]);
            int16x8_t blue = lsfg_mean(a.val[2], b.val[2]);
            int16x8_t cb = vmlsq_n_s16(vmlsq_n_s16(vmulq_n_s16(blue, 112), g, 86), r, 26);
            int16x8_t cr = vmlsq_n_s16(vmlsq_n_s16(vmulq_n_s16(r, 112), g, 102), blue, 10);
            vst1_u8(u + x/2, vadd_u8(vreinterpret_u8_s8(vrshrn_n_s16(cb, 8)), vdup_n_u8(128)));
            vst1_u8(v + x/2, vadd_u8(vreinterpret_u8_s8(vrshrn_n_s16(cr, 8)), vdup_n_u8(128)));
        }
        src += 2 * pitch;
    }
}
#endif
