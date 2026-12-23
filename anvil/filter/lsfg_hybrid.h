// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <string.h>
#include "lsfg_gpu.h"
#include "lsfg/lsfg_npu_local.h"

// The pinned local Tier 1 server exports three complete RGBA16F planes.
// Reject an incompatible service instead of sampling partial or integer motion.
static inline int lsfg_hybrid_run(struct lsfg_gpu *gpu, lsfg_npu *client, unsigned seq,
                                  unsigned history, unsigned mult, unsigned flow)
{
    const lsfg_npu_msg *layout = lsfg_npu_layout(client);
    uint8_t *mem = lsfg_npu_mem(client);
    if (!layout || !mem || layout->nmotion != 3 || layout->w != flow ||
        layout->h != flow*9/16 || !(layout->plan & (1u << LSFG_NPU_PLAN_F16)) ||
        !(layout->plan & (1u << LSFG_NPU_PLAN_MOTION)) ||
        (mult > 2 && (!(layout->plan & (1u << LSFG_NPU_PLAN_AGAIN)) ||
                      !(layout->status & (1u << mult))))) return -1;
    if (!lsfg_gpu_prepare(gpu, history)) return -1;
    for (unsigned i = 0; i < LSFG_NPU_LEVELS; ++i) {
        const lsfg_npu_region *r = &layout->mip[i];
        unsigned pitch;
        const uint8_t *src = lsfg_gpu_mip(gpu, history, i, &pitch);
        if (!src || r->w != (flow >> i) || r->h != (layout->h >> i) ||
            r->bytes != 1 || r->ch != 1 || pitch < r->w ||
            (uint64_t)r->off + r->w*r->h > layout->mem_size) return -1;
        uint8_t *dst = mem + r->off;
        if (pitch == r->w) memcpy(dst, src, r->w*r->h);
        else for (unsigned y = 0; y < r->h; ++y)
            memcpy(dst + y*r->w, src + y*pitch, r->w);
    }

    for (unsigned k = 1; k < mult; ++k) {
        const unsigned ts = history && mult > 2 ? LSFG_NPU_TS(k, mult) : 0;
        const int plan = k == 1 ? LSFG_NPU_PLAN_MOTION : LSFG_NPU_PLAN_AGAIN;
        lsfg_npu_msg done = {0};
        if (!lsfg_npu_send_ts(client, plan, seq, ts, 0, 0) ||
            !lsfg_npu_recv(client, 250, &done) || done.status != ts) return -1;
        if (!history) return 0;
        if (!done.has_motion || done.history < 2) return -1;
        // AGAIN overwrites the service's output. Preserve each timestamp
        // in a different region of the mapped Vulkan transfer buffer.
        static const char *const names[] = {"g0m", "d0o1", "d0_o2"};
        for (unsigned j = 0; j < 3; ++j) {
            const lsfg_npu_region *r = &layout->motion[j];
            uint16_t *dst = lsfg_gpu_motion(gpu, k-1, j);
            if (!dst || strncmp(r->name, names[j], sizeof(r->name)) ||
                r->w != (flow+3)/4 || r->h != (layout->h+3)/4 ||
                r->ch != 4 || r->bytes != 2 ||
                (uint64_t)r->off + r->w*r->h*8 > layout->mem_size) return -1;
            memcpy(dst, mem + r->off, r->w*r->h*8);
        }
    }
    return lsfg_gpu_run(gpu, history);
}
