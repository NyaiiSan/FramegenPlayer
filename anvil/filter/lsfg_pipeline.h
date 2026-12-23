// SPDX-License-Identifier: GPL-3.0-or-later
// Slot schedule shared by the LSFG Tier 2 adapter and host timing tests.
#pragma once
#include <stdbool.h>

// Count complete source intervals, not individual generated timestamps.
// Require the NPU path itself to miss the source deadline repeatedly.
// A slow output queue, conversion or presentation cannot qualify a batch.
struct lsfg_budget {
    int samples, late;
    double work, available, wait;
    bool previous_slow;
};

static inline bool lsfg_over_budget(struct lsfg_budget *b, double ms, double wait, double interval)
{
    if (!(interval > 0 && ms >= 0 && wait >= 0 && wait <= ms)) {
        *b = (struct lsfg_budget){0};
        return false;
    }
    b->work += ms;
    b->wait += wait;
    b->available += interval;
    b->late += wait > interval;
    if (++b->samples < 6) return false;
    bool slow = b->late >= 3 && b->wait > b->available * 1.03 && b->wait > b->work * 0.6;
    bool switch_gpu = slow && b->previous_slow;
    *b = (struct lsfg_budget){.previous_slow = slow && !switch_gpu};
    return switch_gpu;
}

// -1 uses the source grid. Keep the existing 80% grid for 720p presets.
static inline int lsfg_flow_width(int width, int requested)
{
    if (requested == -1) return width;
    if (width == 1280 || requested == 1024) return 1024;
    return requested == 1536 ? 1536 : 1280;
}

// Slots 0/1 alternate as current/previous RGBA inputs. Generated RGBA frames
// use two separate output slots so the next Hexagon RUN can write one slot
// while the CPU converts the previous result from the other.
enum {
    LSFG_INPUT_SLOTS = 2,
    LSFG_OUTPUT_SLOTS = 2,
    LSFG_SLOTS = LSFG_INPUT_SLOTS + LSFG_OUTPUT_SLOTS,
};

// k is the one-based synthetic frame number: 1 .. multiplier - 1.
static inline int lsfg_output_slot(int k)
{
    return LSFG_INPUT_SLOTS + (k - 1) % LSFG_OUTPUT_SLOTS;
}
