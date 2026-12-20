// SPDX-License-Identifier: GPL-3.0-or-later
// mpv video adapter for lsfg-hexagon's in-process Tier 2 service.
#pragma once
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <time.h>
#include <libswscale/swscale.h>
#include "lsfg_pipeline.h"
#include "lsfg_color.h"
#include "lsfg_gpu.h"
#include "lsfg/lsfg_npu_local.h"

struct lsfg_video {
    struct lsfg_gpu *gpu;
    lsfg_npu *client;
    const lsfg_npu_rpc *rpc;
    struct SwsContext *to_rgb, *to_yuv;
    struct mp_image_pool *outputs;
    int width, height, stride, flow_width;
    uint8_t *pixels[LSFG_SLOTS]; // two inputs alternating, two overlapped outputs
    int fd[LSFG_SLOTS], slot[LSFG_SLOTS];
    uint32_t seq, history;
    double opened;
    // Latest timings, milliseconds. output includes all generated-frame
    // conversions; rpc is host time blocked in send/recv; dsp is reported by
    // the service for its actual gamma/delta work.
    double last_input_ms, last_output_ms, last_rpc_ms, last_dsp_ms;
    int last_overlaps;
    double sum_ms, peak_ms;
    int samples;
};

static void lsfg_release(struct lsfg_video *v)
{
    // Closing the socket also retires all mappings on the service side.
    lsfg_gpu_close(v->gpu);
    lsfg_npu_close(v->client);
    for (int i = 0; i < LSFG_SLOTS; i++)
        if (v->pixels[i]) v->rpc->mem_free(v->pixels[i]);
    sws_freeContext(v->to_rgb);
    sws_freeContext(v->to_yuv);
    talloc_free(v->outputs);
    *v = (struct lsfg_video){0};
}

static bool lsfg_color_setup(struct lsfg_video *v);

static bool lsfg_buffers(struct lsfg_video *v)
{
    int w = v->width, h = v->height;
    v->stride = (w * 4 + 127) & ~127;
    int bytes = v->stride * h;
    for (int i = 0; i < LSFG_SLOTS; i++) {
        v->pixels[i] = v->rpc->mem_alloc(LSFG_NPU_RPCMEM_HEAP_SYSTEM,
                                        LSFG_NPU_RPCMEM_DEFAULT_FLAGS, bytes);
        if (!v->pixels[i]) return false;
        v->fd[i] = v->rpc->mem_to_fd(v->pixels[i]);
        if (v->fd[i] < 0) return false;
        v->slot[i] = lsfg_npu_t2_map(v->client, v->fd[i], bytes, 500);
        if (v->slot[i] < 1) return false;
    }
    return lsfg_color_setup(v);
}

static bool lsfg_color_setup(struct lsfg_video *v)
{
    int w = v->width, h = v->height;
    v->outputs = mp_image_pool_new(NULL);
    v->to_rgb = sws_getContext(w, h, AV_PIX_FMT_YUV420P, w, h, AV_PIX_FMT_RGBA,
                               SWS_FAST_BILINEAR, NULL, NULL, NULL);
    v->to_yuv = sws_getContext(w, h, AV_PIX_FMT_RGBA, w, h, AV_PIX_FMT_YUV420P,
                               SWS_FAST_BILINEAR, NULL, NULL, NULL);
    const int *matrix = sws_getCoefficients(SWS_CS_ITU709);
    return v->to_rgb && v->to_yuv &&
        sws_setColorspaceDetails(v->to_rgb, matrix, 0, matrix, 1, 0, 65536, 65536) >= 0 &&
        sws_setColorspaceDetails(v->to_yuv, matrix, 1, matrix, 0, 0, 65536, 65536) >= 0;
}

static int lsfg_read_rgba(struct lsfg_video *v, struct mp_image *img,
                          const uint8_t *src, int pitch)
{
#if defined(__aarch64__) && defined(__ARM_NEON)
    if (!(v->width % 16) && !(v->height % 2)) {
        lsfg_rgba420(src, pitch, img->planes, img->stride, v->width, v->height);
        return v->height;
    }
#endif
    const uint8_t *rgba[4] = {src};
    int stride[4] = {pitch};
    return sws_scale(v->to_yuv, rgba, stride, 0, v->height, img->planes, img->stride);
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
        : lsfg_read_rgba(v, img, rgba[0], stride[0]);
    sync.flags |= DMA_BUF_SYNC_END;
    return ioctl(v->fd[index], DMA_BUF_IOCTL_SYNC, &sync) == 0 && rows == v->height;
}

static void lsfg_discontinuity(struct lsfg_video *v)
{
    v->history = 0;
    v->seq++; // non-consecutive service sequence resets its previous-frame features
}

static double lsfg_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

// GPU staging buffers are coherent and owned by the Vulkan adapter. They
// never enter the FastRPC allocator or its DMA-BUF synchronization path.
static int lsfg_generate_gpu(struct lsfg_video *v, struct mp_image *img,
                             int mult, struct mp_image **out, int flow)
{
    double start = lsfg_now_ms();
    if (v->gpu && (v->width != img->w || v->height != img->h)) lsfg_release(v);
    if (!v->gpu) {
        v->width = img->w;
        v->height = img->h;
        v->flow_width = flow;
        v->gpu = lsfg_gpu_open(getenv("FRAMEGEN_LSFG_DLL"), img->w, img->h, mult, flow);
        if (!v->gpu || !lsfg_color_setup(v)) return -1;
    }
    int stride[4] = {img->w * 4};
    uint8_t *input[4] = {lsfg_gpu_pixels(v->gpu, 0)};
    if (sws_scale(v->to_rgb, (const uint8_t *const *)img->planes, img->stride,
                  0, img->h, input, stride) != img->h) return -1;
    double submit = lsfg_now_ms();
    int n = lsfg_gpu_run(v->gpu, v->history++);
    double complete = lsfg_now_ms();
    v->last_input_ms = submit - start;
    v->last_rpc_ms = complete - submit;
    for (int i = 0; i < n; ++i) {
        const uint8_t *rgba = lsfg_gpu_pixels(v->gpu, i + 1);
        out[i] = mp_image_pool_get(v->outputs, img->imgfmt, img->w, img->h);
        if (!out[i] || lsfg_read_rgba(v, out[i], rgba, stride[0]) != img->h) return -1;
        mp_image_copy_attributes(out[i], img);
    }
    v->last_output_ms = lsfg_now_ms() - complete;
    return n;
}

// Returns -1 on refusal, 0 during asynchronous preparation or history warmup.
// The caller owns every populated output, also on partial failure.
static int lsfg_generate(struct lsfg_video *v, struct mp_image *img,
                         int mult, struct mp_image **out, int flow)
{
    double now = lsfg_now_ms();
    v->last_input_ms = v->last_output_ms = v->last_rpc_ms = v->last_dsp_ms = 0;
    v->last_overlaps = 0;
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
        v->flow_width = flow;
        v->client = lsfg_npu_local_open(&cfg, flow, flow * 9 / 16);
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
    double mark = lsfg_now_ms();
    if (!lsfg_convert(v, cur, img, true)) return -1;
    v->last_input_ms = lsfg_now_ms() - mark;
    bool generate = v->history >= 2;
    int32_t args[TFG_ARGS_N] = {
        [TFG_ARG_PREV_SLOT] = generate ? v->slot[1-cur] : -1,
        [TFG_ARG_CUR_SLOT] = v->slot[cur],
        [TFG_ARG_OUT_SLOT] = generate ? v->slot[lsfg_output_slot(1)] : -1,
        [TFG_ARG_PREV_STRIDE] = v->stride, [TFG_ARG_CUR_STRIDE] = v->stride,
        [TFG_ARG_OUT_STRIDE] = generate ? v->stride : 0,
        [TFG_ARG_IMG_W] = img->w, [TFG_ARG_IMG_H] = img->h,
        [TFG_ARG_REAL_ROT_SLOT] = -1,
    };
    float ris = (float)img->w / v->flow_width;
    memcpy(&args[TFG_ARG_RIS_F32], &ris, sizeof(ris));

    int pending_slot = -1;
    int pending_k = -1;
    for (int k = 1; k < mult; k++) {
        uint32_t ts = generate && mult > 2 ? LSFG_NPU_TS(k, mult) : 0;
        args[TFG_ARG_FLAGS] = k == 1 ? TFG_DO_MIPMAPS | TFG_CACHE_INV_CUR : 0;
        int out_slot = lsfg_output_slot(k);
        args[TFG_ARG_OUT_SLOT] = generate ? v->slot[out_slot] : -1;
        args[TFG_ARG_OUT_STRIDE] = generate ? v->stride : 0;
        if (generate) {
            args[TFG_ARG_FLAGS] |= TFG_DO_GENERATE | TFG_CACHE_FLUSH_OUT;
        }
        lsfg_npu_msg done = {0};
        int plan = k == 1 ? LSFG_NPU_PLAN_MOTION : LSFG_NPU_PLAN_AGAIN;
        mark = lsfg_now_ms();
        if (!lsfg_npu_t2_send(v->client, plan, v->seq, ts, args, 0, 0)) return -1;
        v->last_rpc_ms += lsfg_now_ms() - mark;

        // Hexagon is now executing timestamp k. Convert the previous RGBA
        // result from its own output slot while the DSP writes the other.
        // Slot k-1 is free after this copy and can be reused at k+1.
        if (pending_k >= 0) {
            double tc = lsfg_now_ms();
            struct mp_image *converted = mp_image_pool_get(v->outputs, img->imgfmt, img->w, img->h);
            if (!converted || !lsfg_convert(v, pending_slot, converted, false)) {
                mp_image_unrefp(&converted);
                return -1;
            }
            mp_image_copy_attributes(converted, img);
            out[pending_k - 1] = converted;
            v->last_output_ms += lsfg_now_ms() - tc;
            v->last_overlaps++;
        }

        mark = lsfg_now_ms();
        if (!lsfg_npu_recv(v->client, 250, &done) || done.status != ts) return -1;
        v->last_rpc_ms += lsfg_now_ms() - mark;
        v->last_dsp_ms += (done.exec_us[0] + done.exec_us[1]) / 1000.0;
        v->history = done.history;
        if (!generate) return 0;
        if (!done.has_motion || done.history < 3) return -1;
        pending_k = k;
        pending_slot = out_slot;
    }

    // The last timestamp has no following RUN to overlap with, so convert it
    // after its DONE arrives.
    if (pending_k >= 0) {
        double tc = lsfg_now_ms();
        struct mp_image *converted = mp_image_pool_get(v->outputs, img->imgfmt, img->w, img->h);
        if (!converted || !lsfg_convert(v, pending_slot, converted, false)) {
            mp_image_unrefp(&converted);
            return -1;
        }
        mp_image_copy_attributes(converted, img);
        out[pending_k - 1] = converted;
        v->last_output_ms += lsfg_now_ms() - tc;
    }
    return mult - 1;
}
