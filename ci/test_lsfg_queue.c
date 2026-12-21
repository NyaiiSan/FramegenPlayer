// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the actual worker and pin scheduler without a device or DLL.
#undef NDEBUG
#include <assert.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <stdint.h>
#include <time.h>

enum { MP_FRAME_VIDEO = 1, MP_FRAME_EOF };
struct mp_image {
    int id, pts, w, h, stride[3];
    uint8_t *planes[3];
};
struct mp_frame { int type; struct mp_image *data; };
#define MAKE_FRAME(t, data) ((struct mp_frame){t, data})
struct mp_pin { bool requested; struct mp_frame frame; };
struct mp_filter { struct mp_pin *ppins[2]; int mult; };
static atomic_int live, wakes;

static struct mp_image *image(int id)
{
    struct mp_image *p = malloc(sizeof(*p));
    assert(p);
    *p = (struct mp_image){.id = id};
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
static bool mp_pin_out_request_data(struct mp_pin *p)
{
    p->requested = true;
    return p->frame.type != 0;
}
static struct mp_frame mp_pin_out_read(struct mp_pin *p)
{
    struct mp_frame f = p->frame;
    p->requested = false;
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

static struct mp_image *mp_image_new_ref(struct mp_image *src)
{
    struct mp_image *p = image(src->id);
    *p = *src;
    return p;
}

static void mp_image_copy_attributes(struct mp_image *dst, struct mp_image *src)
{
    dst->pts = src->pts;
}

#include "../anvil/filter/lsfg_hold.h"

static void test_hold(int mult)
{
    uint8_t a[3][8 * 8] = {0}, b[3][12 * 8] = {0};
    struct mp_image prev = {.w=8, .h=8, .stride={8, 8, 8}, .planes={a[0], a[1], a[2]}};
    struct mp_image cur = {.w=8, .h=8, .stride={12, 12, 12}, .planes={b[0], b[1], b[2]}};
    struct lsfg_hold h = {0};
    struct mp_image *out[3] = {0};
    int count = mult - 1;
    for (int plane = 0; plane < 3; ++plane) {
        b[plane][11] = 123; // padding is not a pixel
        for (int frame = 1; frame <= 24; ++frame) {
            cur.pts = frame;
            bool reused = lsfg_hold_get(&h, &prev, &cur, count, out);
            assert(reused == (frame >= 3));
            if (!reused) {
                for (int i = 0; i < count; ++i) out[i] = image(10 * frame + i);
                lsfg_hold_save(&h, count, out);
            }
            for (int i = 0; i < count; ++i) {
                if (reused) assert(out[i]->id == 20 + i && out[i]->pts == frame);
                mp_image_unrefp(&out[i]);
            }
        }
        // Even one changed sample at the far edge (including U/V) must miss.
        int edge = plane ? 3 : 7;
        int last = edge * cur.stride[plane] + edge;
        b[plane][last]++;
        assert(!lsfg_hold_get(&h, &prev, &cur, count, out));
        assert(!h.count && !h.equal_pairs && !atomic_load(&live));
        b[plane][last]--;
    }
    lsfg_hold_clear(&h);
}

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

static struct lsfg_queue *stream;
static atomic_bool finish;
static void generate_stream(struct mp_filter *f, struct lsfg_batch *b)
{
    b->input_number = 42;
    for (int i = 0; i < f->mult - 2; i++) {
        b->out[i] = image(i + 1);
        lsfg_publish(stream, &b->out[i]);
        assert(!b->out[i]);
    }
    while (!atomic_load(&finish)) nanosleep(&(struct timespec){0, 1000000}, NULL);
    if (b->original.data->id < 0) return; // final RUN failed
    b->count = f->mult - 1;
    b->out[b->count - 1] = image(b->count);
}

static void test_stream(int mult)
{
    for (int mode = 0; mode < 3; mode++) {
        struct mp_pin in = {0}, out = {0};
        struct mp_filter f = {{&in, &out}, mult};
        struct lsfg_queue q = {0};
        stream = &q;
        atomic_store(&finish, false);
        int base = atomic_load(&wakes);
        assert(lsfg_queue_start(&q, &f, generate_stream));
        in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(mode == 1 ? -1 : mult));
        out.requested = true;
        lsfg_pump(&q);
        wait_for_work(base + mult - 2);
        assert(lsfg_pump(&q) && out.frame.data->id == 1 && q.emitted_input == 42);
        mp_frame_unref(&out.frame);
        atomic_store(&finish, true);
        if (mode != 2) {
            wait_for_work(base + mult - 1);
            for (int k = 2; k <= mult; k++) {
                if (mode == 1 && k == mult - 1) continue;
                out.requested = true;
                assert(lsfg_pump(&q) == (k < mult));
                assert(out.frame.data->id == (mode == 1 && k == mult ? -1 : k));
                mp_frame_unref(&out.frame);
            }
        }
        lsfg_queue_reset(&q, true);
        assert(!atomic_load(&live));
    }
}

int main(void)
{
    for (int mult = 2; mult <= 4; mult++) {
        test_hold(mult);
        if (mult > 2) test_stream(mult);
        struct mp_pin in = {0}, out = {0};
        struct mp_filter f = {{&in, &out}, mult};
        struct lsfg_queue q = {0};
        assert(lsfg_queue_start(&q, &f, generate));
        int base = atomic_load(&wakes);
        in.frame = MAKE_FRAME(MP_FRAME_VIDEO, image(0));
        out.requested = true;
        lsfg_pump(&q);
        assert(in.requested);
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
        assert(!in.requested);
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
    puts("LSFG: exact holds, bounded lookahead, timestamp order, EOF and seek passed");
}
