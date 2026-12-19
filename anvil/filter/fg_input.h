#pragma once

#include <stdbool.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>

// Only CPU-readable SDR YUV is accepted. Never pass a MediaCodec surface to swscale.
static inline bool fg_input_supported(enum AVPixelFormat fmt)
{
    switch (fmt) {
    case AV_PIX_FMT_YUV420P:
    case AV_PIX_FMT_YUV422P:
    case AV_PIX_FMT_YUV444P:
    case AV_PIX_FMT_YUV420P10LE:
    case AV_PIX_FMT_YUV422P10LE:
    case AV_PIX_FMT_YUV444P10LE:
    case AV_PIX_FMT_P010LE:
    case AV_PIX_FMT_NV12:
    case AV_PIX_FMT_NV21:
        return true;
    default:
        return false;
    }
}

static inline bool fg_input_valid(enum AVPixelFormat fmt, int w,
                                  uint8_t *const *planes, const int *stride)
{
    int row[4];
    if (!fg_input_supported(fmt) || av_image_fill_linesizes(row, fmt, w) < 0)
        return false;
    for (int i = 0; i < 4; i++) {
        if (row[i] && (!planes[i] || stride[i] < row[i]))
            return false;
    }
    return true;
}

// Keep luma range unchanged. Ordered spatial dithering is stable between frames,
// so it does not inject artificial motion into the interpolation engine.
static inline bool fg_convert_420(SwsContext **cache, enum AVPixelFormat fmt,
                                  int w, int h, bool full,
                                  uint8_t *const *src, const int *src_stride,
                                  uint8_t *const *dst, const int *dst_stride)
{
    SwsContext *s = *cache;
    if (!s || s->src_format != fmt || s->src_w != w || s->src_h != h ||
        s->src_range != full) {
        sws_freeContext(s);
        *cache = s = sws_alloc_context();
        if (!s)
            return false;
        s->src_format = fmt;
        s->dst_format = AV_PIX_FMT_YUV420P;
        s->src_w = s->dst_w = w;
        s->src_h = s->dst_h = h;
        s->src_range = s->dst_range = full;
        s->flags = SWS_BILINEAR;
        s->dither = SWS_DITHER_BAYER;
        if (sws_init_context(s, NULL, NULL) < 0) {
            sws_freeContext(s);
            *cache = NULL;
            return false;
        }
    }
    return sws_scale(s, (const uint8_t *const *)src, src_stride, 0, h,
                     dst, dst_stride) == h;
}
