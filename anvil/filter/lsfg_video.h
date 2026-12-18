// SPDX-License-Identifier: GPL-3.0-or-later
// mpv video adapter for lsfg-hexagon's in-process Tier 2 service.
#pragma once
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <libswscale/swscale.h>
#include "lsfg/lsfg_npu_local.h"

struct lsfg_video {
    lsfg_npu *client;
    const lsfg_npu_rpc *rpc;
    struct SwsContext *to_rgb, *to_yuv;
    int width, height, stride, flow_width;
    uint8_t *pixels[3]; // alternating real frames plus one synchronous output
    int fd[3], slot[3];
    uint32_t seq, history;
    double opened;
};

static void lsfg_release(struct lsfg_video *v)
{
    // Closing the socket also retires all mappings on the service side.
    lsfg_npu_close(v->client);
    for (int i = 0; i < 3; i++)
        if (v->pixels[i]) v->rpc->mem_free(v->pixels[i]);
    sws_freeContext(v->to_rgb);
    sws_freeContext(v->to_yuv);
    *v = (struct lsfg_video){0};
}

static bool lsfg_buffers(struct lsfg_video *v)
{
    int w = v->width, h = v->height;
    v->stride = (w * 4 + 127) & ~127;
    int bytes = v->stride * h;
    for (int i = 0; i < 3; i++) {
        v->pixels[i] = v->rpc->mem_alloc(LSFG_NPU_RPCMEM_HEAP_SYSTEM,
                                        LSFG_NPU_RPCMEM_DEFAULT_FLAGS, bytes);
        if (!v->pixels[i]) return false;
        v->fd[i] = v->rpc->mem_to_fd(v->pixels[i]);
        if (v->fd[i] < 0) return false;
        v->slot[i] = lsfg_npu_t2_map(v->client, v->fd[i], bytes, 500);
        if (v->slot[i] < 1) return false;
    }
    v->to_rgb = sws_getContext(w, h, AV_PIX_FMT_YUV420P, w, h, AV_PIX_FMT_RGBA,
                               SWS_FAST_BILINEAR, NULL, NULL, NULL);
    v->to_yuv = sws_getContext(w, h, AV_PIX_FMT_RGBA, w, h, AV_PIX_FMT_YUV420P,
                               SWS_FAST_BILINEAR, NULL, NULL, NULL);
    const int *matrix = sws_getCoefficients(SWS_CS_ITU709);
    return v->to_rgb && v->to_yuv &&
        sws_setColorspaceDetails(v->to_rgb, matrix, 0, matrix, 1, 0, 65536, 65536) >= 0 &&
        sws_setColorspaceDetails(v->to_yuv, matrix, 1, matrix, 0, 0, 65536, 65536) >= 0;
}

static bool lsfg_convert(struct lsfg_video *v, int index, struct mp_image *img, bool input)
{
    struct dma_buf_sync sync = { .flags = input ? DMA_BUF_SYNC_WRITE : DMA_BUF_SYNC_READ };
    if (ioctl(v->fd[index], DMA_BUF_IOCTL_SYNC, &sync) < 0) return false;
    uint8_t *rgba[4] = {v->pixels[index]};
    int stride[4] = {v->stride};
    int rows = input
        ? sws_scale(v->to_rgb, (const uint8_t *const *)img->planes, img->stride,
                    0, v->height, rgba, stride)
        : sws_scale(v->to_yuv, (const uint8_t *const *)rgba, stride,
                    0, v->height, img->planes, img->stride);
    sync.flags |= DMA_BUF_SYNC_END;
    return ioctl(v->fd[index], DMA_BUF_IOCTL_SYNC, &sync) == 0 && rows == v->height;
}

static void lsfg_discontinuity(struct lsfg_video *v)
{
    v->history = 0;
    v->seq++; // non-consecutive service sequence resets its previous-frame features
}

// Returns -1 on refusal, 0 during asynchronous preparation or history warmup.
// The caller owns every populated output, also on partial failure.
static int lsfg_generate(struct lsfg_video *v, struct mp_image *img,
                         int mult, struct mp_image **out, double now)
{
    if (!v->client) {
        lsfg_npu_local_config cfg;
        lsfg_npu_local_config_init(&cfg);
        cfg.dsp_dir = getenv("QNN_DIR");
        cfg.params_dir = getenv("FRAMEGEN_LSFG_PARAMS");
        cfg.dll_path = getenv("FRAMEGEN_LSFG_DLL");
        char why[192];
        v->rpc = lsfg_npu_rpc_get(why, sizeof(why));
        if (!cfg.dsp_dir || !cfg.params_dir || !cfg.dll_path || !v->rpc) return -1;
        v->width = img->w;
        v->height = img->h;
        // Limit the working set on devices with smaller VTCM leases.
        v->flow_width = img->w * 4 / 5;
        v->client = lsfg_npu_local_open(&cfg, v->flow_width, img->h * 4 / 5);
        v->opened = now;
        if (!v->client) return -1;
    }
    if (v->width != img->w || v->height != img->h) return -1;
    if (!v->pixels[0]) {
        int ready = lsfg_npu_ready(v->client);
        if (!ready && now - v->opened < 30000) return 0;
        if (ready != 1 || !(lsfg_npu_layout(v->client)->plan & (1u << LSFG_NPU_PLAN_TIER2))
            || !lsfg_buffers(v)) return -1;
    }

    int cur = ++v->seq & 1;
    if (!lsfg_convert(v, cur, img, true)) return -1;
    bool generate = v->history >= 2;
    int32_t args[TFG_ARGS_N] = {
        [TFG_ARG_PREV_SLOT] = generate ? v->slot[1-cur] : -1,
        [TFG_ARG_CUR_SLOT] = v->slot[cur],
        [TFG_ARG_OUT_SLOT] = generate ? v->slot[2] : -1,
        [TFG_ARG_PREV_STRIDE] = v->stride, [TFG_ARG_CUR_STRIDE] = v->stride,
        [TFG_ARG_OUT_STRIDE] = generate ? v->stride : 0,
        [TFG_ARG_IMG_W] = img->w, [TFG_ARG_IMG_H] = img->h,
        [TFG_ARG_REAL_ROT_SLOT] = -1,
    };
    float ris = (float)img->w / v->flow_width;
    memcpy(&args[TFG_ARG_RIS_F32], &ris, sizeof(ris));
    for (int k = 1; k < mult; k++) {
        uint32_t ts = generate && mult > 2 ? LSFG_NPU_TS(k, mult) : 0;
        args[TFG_ARG_FLAGS] = k == 1 ? TFG_DO_MIPMAPS | TFG_CACHE_INV_CUR : 0;
        if (generate) args[TFG_ARG_FLAGS] |= TFG_DO_GENERATE | TFG_CACHE_FLUSH_OUT;
        lsfg_npu_msg done = {0};
        int plan = k == 1 ? LSFG_NPU_PLAN_MOTION : LSFG_NPU_PLAN_AGAIN;
        if (!lsfg_npu_t2_send(v->client, plan, v->seq, ts, args, 0, 0) ||
            !lsfg_npu_recv(v->client, 250, &done) || done.status != ts) return -1;
        v->history = done.history;
        if (!generate) return 0;
        if (!done.has_motion || done.history < 3) return -1;
        out[k-1] = mp_image_alloc(img->imgfmt, img->w, img->h);
        if (!out[k-1] || !lsfg_convert(v, 2, out[k-1], false)) return -1;
        mp_image_copy_attributes(out[k-1], img);
    }
    return mult - 1;
}
