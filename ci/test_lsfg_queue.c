// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the actual worker and pin scheduler without a device or DLL.
#undef NDEBUG
#include <assert.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <time.h>

enum { MP_FRAME_VIDEO = 1, MP_FRAME_EOF };
struct mp_image { int id; };
struct mp_frame { int type; struct mp_image *data; };
#define MAKE_FRAME(t, data) ((struct mp_frame){t, data})
struct mp_pin { bool requested; struct mp_frame frame; };
struct mp_filter { struct mp_pin *ppins[2]; int mult; };
static atomic_int live, wakes;

static struct mp_image *image(int id)
{
    struct mp_image *p = malloc(sizeof(*p));
    assert(p);
    p->id = id;
    atomic_fetch_add(&live, 1);
    return p;
}
static void mp_image_unrefp(struct mp_image **p)
{
    if (*p) atomic_fetch_sub(&live, 1);
    free(*p);
    *p = NULL;
}
static void mp_frame_unref(struct mp_frame *f)
{
    mp_image_unrefp(&f->data);
    f->type = 0;
}
static void mp_filter_wakeup(struct mp_filter *f)
{
    (void)f;
    atomic_fetch_add(&wakes, 1);
}
static bool mp_pin_in_needs_data(struct mp_pin *p) { return p->requested; }
static struct mp_frame mp_pin_out_read(struct mp_pin *p)
{
    struct mp_frame f = p->frame;
    p->frame = (struct mp_frame){0};
    return f;
}
static void mp_pin_in_write(struct mp_pin *p, struct mp_frame frame)
{
    assert(p->requested && !p->frame.type);
    p->requested = false;
    p->frame = frame;
}

#include "../anvil/filter/lsfg_queue.h"

static void generate(struct mp_filter *f, struct lsfg_batch *b)
{
    if (b->original.type != MP_FRAME_VIDEO) return;
    int n = b->original.data->id;
    if (!n) return; // warm-up
    for (int k = 1; k < f->mult; ++k)
        b->out[b->count++] = image(n - f->mult + k);
}

static void wait_for_work(int target)
{
    for (int i = 0; i < 2000 && atomic_load(&wakes) < target; ++i)
        nanosleep(&(struct timespec){0, 1000000}, NULL);
    assert(atomic_load(&wakes) >= target);
}

int main(void)
{
    for (int mult = 2; mult <= 4; mult++) {
        struct mp_pin in = {0}, out = {0};
        struct mp_filter f = {{&in, &out}, mult};
        struct lsfg_queue q = {0};
        assert(lsfg_queue_start(&q, &f, generate));
        int base = atomic_load(&wakes);
        in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(0));
        out.requested = true;
        lsfg_pump(&q);
        wait_for_work(base + 1);
        in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(mult));
        lsfg_pump(&q);
        assert(out.frame.data && out.frame.data->id == 0);
        mp_frame_unref(&out.frame);
        wait_for_work(base + 2);
        // Backpressure: process one more batch while the first waits for VO.
        in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(2 * mult));
        lsfg_pump(&q);
        wait_for_work(base + 3);
        in.frame = MAKE_FRAME(MP_FRAME_EOF, NULL);
        lsfg_pump(&q);
        assert(in.frame.type == MP_FRAME_EOF && !out.frame.type);
        for (int i = 1; i <= 2 * mult; ++i) {
            out.requested = true;
            assert(lsfg_pump(&q) == (i % mult != 0));
            assert(out.frame.data && out.frame.data->id == i);
            mp_frame_unref(&out.frame);
        }
        wait_for_work(base + 4);
        out.requested = true;
        lsfg_pump(&q);
        assert(out.frame.type == MP_FRAME_EOF && !atomic_load(&live));
        mp_frame_unref(&out.frame);

        // A seek can occur during either computation or partial presentation.
        int target = base + 4;
        for (int i = 0; i < 100; i++) {
            out.requested = true;
            in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(mult));
            target++;
            lsfg_pump(&q);
            if (i % 2) {
                wait_for_work(target);
                in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(2 * mult));
                lsfg_pump(&q);
                target++;
                assert(out.frame.data && out.frame.data->id == 1);
                mp_frame_unref(&out.frame);
            }
            lsfg_queue_reset(&q, false);
            assert(!atomic_load(&live));
        }
        lsfg_queue_reset(&q, true);
    }
    puts("LSFG queue: bounded lookahead, timestamp order, EOF and seek passed");
}
