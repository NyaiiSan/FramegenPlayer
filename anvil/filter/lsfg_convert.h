// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdatomic.h>
#include "misc/thread_pool.h"
#include "misc/thread_tools.h"
#include "lsfg_color.h"

// The LSFG worker participates. Keep the other three threads across frames.
// All four supported heights divide into 12 stripes of complete 4:2:0 row pairs.
enum { LSFG_LANES = 4, LSFG_STRIPES = 12 };

struct lsfg_converter {
    struct mp_thread_pool *pool;
    struct SwsContext *rgb[LSFG_LANES], *yuv;
    int w, h, stripes;
};

static void lsfg_converter_close(struct lsfg_converter *c)
{
    talloc_free(c->pool);
    for (int i = 0; i < LSFG_LANES; ++i) sws_freeContext(c->rgb[i]);
    sws_freeContext(c->yuv);
    *c = (struct lsfg_converter){0};
}

static bool lsfg_converter_open(struct lsfg_converter *c, int w, int h)
{
    const int *matrix = sws_getCoefficients(SWS_CS_ITU709);
    c->w = w;
    c->h = h;
#if defined(__aarch64__) && defined(__ARM_NEON)
    if (!(w % 16) && !(h % (2 * LSFG_STRIPES)))
        c->pool = mp_thread_pool_create(NULL, LSFG_LANES-1, LSFG_LANES-1, LSFG_LANES-1);
#endif
    c->stripes = c->pool ? LSFG_STRIPES : 1;
    int rows = h / c->stripes;
    for (int i = 0; i < (c->pool ? LSFG_LANES : 1); ++i) {
        c->rgb[i] = sws_getContext(w, rows, AV_PIX_FMT_YUV420P, w, rows, AV_PIX_FMT_RGBA,
                                   SWS_FAST_BILINEAR, NULL, NULL, NULL);
        if (!c->rgb[i] ||
            sws_setColorspaceDetails(c->rgb[i], matrix, 0, matrix, 1, 0, 65536, 65536) < 0)
            return false;
    }
    if (c->pool) return true;
    c->yuv = sws_getContext(w, h, AV_PIX_FMT_RGBA, w, h, AV_PIX_FMT_YUV420P,
                            SWS_FAST_BILINEAR, NULL, NULL, NULL);
    return c->yuv && sws_setColorspaceDetails(c->yuv, matrix, 1, matrix, 0, 0, 65536, 65536) >= 0;
}

struct lsfg_pixels {
    struct lsfg_converter *converter;
    struct mp_image **images;
    uint8_t **rgba;
    int count, pitch;
    bool input;
    atomic_int next;
};

struct lsfg_lane {
    struct lsfg_pixels *pixels;
    int index;
    struct mp_waiter done;
};

static bool lsfg_convert_lane(struct lsfg_pixels *p, int lane)
{
    struct lsfg_converter *c = p->converter;
    const int rows = c->h / c->stripes;
    for (;;) {
        int task = atomic_fetch_add_explicit(&p->next, 1, memory_order_relaxed);
        if (task >= p->count * c->stripes) return true;
        int index = task / c->stripes;
        int y = (task % c->stripes) * rows;
        struct mp_image *img = p->images[index];
        uint8_t *planes[4] = {img->planes[0] + y * img->stride[0],
                              img->planes[1] + y / 2 * img->stride[1],
                              img->planes[2] + y / 2 * img->stride[2]};
        uint8_t *rgba[4] = {p->rgba[index] + y * p->pitch};
        int stride[4] = {p->pitch};
        if (p->input) {
            if (sws_scale(c->rgb[lane], (const uint8_t *const *)planes, img->stride,
                          0, rows, rgba, stride) != rows) return false;
        } else {
#if defined(__aarch64__) && defined(__ARM_NEON)
            if (!(c->w % 16) && !(rows % 2)) {
                lsfg_rgba420(rgba[0], p->pitch, planes, img->stride, c->w, rows);
                continue;
            }
#endif
            if (sws_scale(c->yuv, (const uint8_t *const *)rgba, stride, 0, rows,
                          planes, img->stride) != rows) return false;
        }
    }
}

static void lsfg_convert_worker(void *arg)
{
    struct lsfg_lane *lane = arg;
    bool ok = lsfg_convert_lane(lane->pixels, lane->index);
    mp_waiter_wakeup(&lane->done, ok);
}

static bool lsfg_convert_pixels(struct lsfg_converter *c, struct mp_image **images,
                                uint8_t **rgba, int count, int pitch, bool input)
{
    struct lsfg_pixels pixels = {c, images, rgba, count, pitch, input, 0};
    if (!c->pool) return lsfg_convert_lane(&pixels, 0);
    struct lsfg_lane lanes[LSFG_LANES - 1];
    int queued = 0;
    for (; queued < LSFG_LANES - 1; ++queued) {
        lanes[queued] = (struct lsfg_lane){&pixels, queued + 1, MP_WAITER_INITIALIZER};
        if (!mp_thread_pool_queue(c->pool, lsfg_convert_worker, &lanes[queued])) break;
    }
    bool ok = lsfg_convert_lane(&pixels, 0);
    // No worker may access a staging buffer after DMA_BUF_SYNC_END or submit.
    for (int i = 0; i < queued; ++i)
        if (!mp_waiter_wait(&lanes[i].done)) ok = false;
    return ok;
}
