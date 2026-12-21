// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <string.h>

// Both backends use alpha features at n-2, n-1 and n, and the two latest
// source images. Cache only a fully stationary three-frame history. Leaving
// the backend's sequence untouched on a hit keeps both rings valid on resume.
struct lsfg_hold {
    int equal_pairs, count;
    struct mp_image *frames[3];
};

static void lsfg_hold_clear(struct lsfg_hold *h)
{
    for (int i = 0; i < h->count; ++i) mp_image_unrefp(&h->frames[i]);
    *h = (struct lsfg_hold){0};
}

// Called only on prepared 420P pairs of equal dimensions. Reject motion
// cheaply even on letterboxed sources. Never accept based on a sample/hash.
static bool lsfg_identical(struct mp_image *a, struct mp_image *b)
{
    int mid = a->h / 2;
    if (memcmp(a->planes[0] + mid * a->stride[0],
               b->planes[0] + mid * b->stride[0], a->w)) return false;
    for (int i = 0; i < 3; ++i) {
        int w = a->w >> (i != 0), rows = a->h >> (i != 0);
        for (int y = 0; y < rows; ++y) {
            if (memcmp(a->planes[i] + y * a->stride[i],
                       b->planes[i] + y * b->stride[i], w)) return false;
        }
    }
    return true;
}

static bool lsfg_hold_get(struct lsfg_hold *h, struct mp_image *prev,
                          struct mp_image *cur, int count, struct mp_image **out)
{
    if (!lsfg_identical(prev, cur) || (h->count && h->count != count)) {
        lsfg_hold_clear(h);
        return false;
    }
    if (h->equal_pairs < 2) h->equal_pairs++;
    if (!h->count) return false;
    for (int i = 0; i < count; ++i) {
        out[i] = mp_image_new_ref(h->frames[i]);
        if (!out[i]) {
            while (i) mp_image_unrefp(&out[--i]);
            lsfg_hold_clear(h);
            return false;
        }
        mp_image_copy_attributes(out[i], cur);
    }
    return true;
}

static void lsfg_hold_save(struct lsfg_hold *h, int count, struct mp_image **out)
{
    if (h->equal_pairs != 2 || h->count) return;
    for (int i = 0; i < count; ++i) {
        h->frames[i] = mp_image_new_ref(out[i]);
        if (!h->frames[i]) {
            lsfg_hold_clear(h);
            return;
        }
        h->count++;
    }
}
