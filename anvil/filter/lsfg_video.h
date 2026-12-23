// SPDX-License-Identifier: GPL-3.0-or-later
// mpv video adapter for lsfg-hexagon's in-process Tier 2 service.
#pragma once
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <time.h>
#include <libswscale/swscale.h>
#include "lsfg_pipeline.h"
#include "lsfg_convert.h"
#include "lsfg_hold.h"
#include "lsfg_queue.h"
#include "lsfg_gpu.h"
#include "lsfg_hybrid.h"
#include "lsfg/lsfg_npu_local.h"

struct lsfg_video {
    struct lsfg_gpu *gpu;
    lsfg_npu *client;
    const lsfg_npu_rpc *rpc;
    struct lsfg_converter converter;
    struct lsfg_hold hold;
    struct lsfg_budget budget;
    struct mp_image_pool *outputs;
    int width, height, stride, flow_width;
    uint8_t *pixels[LSFG_SLOTS]; // two inputs alternating, two overlapped outputs
    int fd[LSFG_SLOTS], slot[LSFG_SLOTS];
    uint32_t seq, history;
    double opened;
    // Host waits exclude the output conversion overlapped with Hexagon.
    // DSP time from the service can therefore overlap the conversion time.
    double last_input_ms, last_output_ms, last_rpc_ms, last_dsp_ms;
    int last_overlaps;
    double sum_ms, peak_ms, input_ms, output_ms, wait_ms, dsp_ms;
    int samples, hits, overlaps, cuts;
    double flow_ms, synth_ms, cache_ms, mip_ms;
};

static void lsfg_reset_timings(struct lsfg_video *v)
{
    v->sum_ms = v->peak_ms = 0;
    v->input_ms = v->output_ms = v->wait_ms = v->dsp_ms = 0;
    v->samples = v->hits = v->overlaps = v->cuts = 0;
    v->flow_ms = v->synth_ms = v->cache_ms = v->mip_ms = 0;
}

static void lsfg_release(struct lsfg_video *v)
{
    // Closing the socket also retires all mappings on the service side.
    lsfg_gpu_close(v->gpu);
    lsfg_npu_close(v->client);
    for (int i = 0; i < LSFG_SLOTS; i++)
        if (v->pixels[i]) v->rpc->mem_free(v->pixels[i]);
    lsfg_converter_close(&v->converter);
    lsfg_hold_clear(&v->hold);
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
    return lsfg_converter_open(&v->converter, w, h);
}

static bool lsfg_convert(struct lsfg_video *v, int index, struct mp_image *img, bool input)
{
    struct dma_buf_sync sync = { .flags = input ? DMA_BUF_SYNC_WRITE : DMA_BUF_SYNC_READ };
    if (ioctl(v->fd[index], DMA_BUF_IOCTL_SYNC, &sync) < 0) return false;
    // Bracket the entire parallel operation with just one START/END pair.
    bool ok = lsfg_convert_pixels(&v->converter, &img, &v->pixels[index], 1, v->stride, input);
    sync.flags |= DMA_BUF_SYNC_END;
    return ioctl(v->fd[index], DMA_BUF_IOCTL_SYNC, &sync) == 0 && ok;
}

static void lsfg_discontinuity(struct lsfg_video *v)
{
    lsfg_hold_clear(&v->hold);
    v->history = 0;
    v->seq++; // non-consecutive service sequence resets its previous-frame features
}

static double lsfg_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

// GPU mappings are coherent and owned by the Vulkan adapter. They
// never enter the FastRPC allocator or its DMA-BUF synchronization path.
static int lsfg_generate_gpu(struct lsfg_video *v, struct mp_image *img,
                             int mult, struct mp_image **out, int flow, bool fourth, bool hybrid)
{
    double start = lsfg_now_ms();
    if (v->gpu && (v->width != img->w || v->height != img->h)) lsfg_release(v);
    if (!v->gpu) {
        v->width = img->w;
        v->height = img->h;
        v->flow_width = flow;
        v->gpu = (hybrid ? lsfg_gpu_open_hybrid : fourth ? lsfg_gpu_open_fourth : lsfg_gpu_open)(
            getenv("FRAMEGEN_LSFG_DLL"), img->w, img->h, mult, flow);
        if (!v->gpu || !lsfg_color_setup(v)) return -1;
        if (hybrid) {
            lsfg_npu_local_config cfg;
            lsfg_npu_local_config_init(&cfg);
            cfg.dsp_dir = getenv("QNN_DIR");
            cfg.params_dir = getenv("FRAMEGEN_LSFG_PARAMS");
            cfg.dll_path = getenv("FRAMEGEN_LSFG_DLL");
            cfg.hold_hvx = mult >= 3;
            if (!cfg.dsp_dir || !cfg.params_dir || !cfg.dll_path) return -1;
            v->client = lsfg_npu_local_open(&cfg, flow, flow * 9 / 16);
            if (!v->client) return -1;
            v->opened = lsfg_now_ms();
        }
    }
    if (hybrid) {
        int ready = lsfg_npu_ready(v->client);
        if (!ready && lsfg_now_ms() - v->opened < 30000) return 0;
        if (ready != 1) return -1;
    }
    uint8_t *input = lsfg_gpu_pixels(v->gpu, 0);
    if (!lsfg_convert_pixels(&v->converter, &img, &input, 1, img->w * 4, true)) return -1;
    double submit = lsfg_now_ms();
    int n = hybrid ? lsfg_hybrid_run(v->gpu, v->client, ++v->seq, v->history, mult, flow)
                   : lsfg_gpu_run(v->gpu, v->history);
    if (n < 0) return -1;
    ++v->history;
    double complete = lsfg_now_ms();
    v->last_input_ms = submit - start;
    v->last_rpc_ms = complete - submit;
    uint8_t *rgba[3];
    for (int i = 0; i < n; ++i) {
        rgba[i] = lsfg_gpu_pixels(v->gpu, i + 1);
        out[i] = mp_image_pool_get(v->outputs, img->imgfmt, img->w, img->h);
        if (!out[i]) return -1;
        mp_image_copy_attributes(out[i], img);
    }
    if (n > 0 && !lsfg_convert_pixels(&v->converter, out, rgba, n,
                                      lsfg_gpu_output_pitch(v->gpu), false)) return -1;
    v->last_output_ms = lsfg_now_ms() - complete;
    return n;
}

static void lsfg_timestamp(struct mp_image *out, struct mp_image *prev,
                           struct mp_image *cur, int k, int mult)
{
    out->pts = fg_time(prev->pts, cur->pts, k, mult);
    out->pkt_duration = (cur->pts - prev->pts) / mult;
    out->nominal_fps = cur->nominal_fps;
}

// Returns -1 on refusal, 0 during asynchronous preparation or history warmup.
// The caller owns every populated output, also on partial failure.
static int lsfg_generate(struct lsfg_video *v, struct mp_image *img,
                         int mult, struct mp_image **out, int flow,
                         struct lsfg_queue *queue, struct mp_image *prev)
{
    double now = lsfg_now_ms();
    v->last_input_ms = v->last_output_ms = v->last_rpc_ms = v->last_dsp_ms = 0;
    v->last_overlaps = 0;
    if (!v->client) {
        lsfg_npu_local_config cfg;
        lsfg_npu_local_config_init(&cfg);
        cfg.hold_hvx = mult >= 3;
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
    bool generate = v->history >= 1;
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
            // For a stationary triple the cache needs the complete batch.
            // Otherwise hand off k-1 while Hexagon is still generating k.
            if (prev && v->hold.equal_pairs < 2) {
                lsfg_timestamp(converted, prev, img, pending_k, mult);
                lsfg_publish(queue, &out[pending_k - 1]);
            }
            v->last_output_ms += lsfg_now_ms() - tc;
            v->last_overlaps++;
        }

        mark = lsfg_now_ms();
        if (!lsfg_npu_recv(v->client, 250, &done) || done.status != ts) return -1;
        v->last_rpc_ms += lsfg_now_ms() - mark;
        v->last_dsp_ms += (done.exec_us[0] + done.exec_us[1]) / 1000.0;
        v->history = done.history;
        if (!generate) return 0;
        if (!done.has_motion || done.history < 2) return -1;
        v->flow_ms += done.t2[0] / 19200.0;
        v->synth_ms += done.t2[1] / 19200.0;
        v->cache_ms += done.t2[2] / 19200.0;
        v->mip_ms += done.t2[3] / 19200.0;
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
