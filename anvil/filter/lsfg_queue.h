// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <pthread.h>

// Only the filter thread touches pins. While it drains the front batch, the
// worker exclusively owns the next batch and all temporal backend state.
struct lsfg_batch {
    struct mp_frame original;
    struct mp_image *out[3];
    int count, next, input_number;
};

struct lsfg_queue {
    struct lsfg_batch front, work;
    // A completed prefix of work, owned by the queue under lock. Never
    // expose the worker's image array while the DSP is still producing it.
    struct mp_image *early[2];
    int published, consumed, emitted_input;
    pthread_t thread;
    pthread_mutex_t lock;
    pthread_cond_t changed;
    bool started, busy, stop;
    void (*run)(struct mp_filter *, struct lsfg_batch *);
    struct mp_filter *filter;
};

static void lsfg_publish(struct lsfg_queue *q, struct mp_image **image)
{
    pthread_mutex_lock(&q->lock);
    q->early[q->published++] = *image;
    *image = NULL;
    pthread_mutex_unlock(&q->lock);
    mp_filter_wakeup(q->filter);
}

static void lsfg_batch_clear(struct lsfg_batch *b)
{
    mp_frame_unref(&b->original);
    for (int i = 0; i < 3; i++) mp_image_unrefp(&b->out[i]);
    *b = (struct lsfg_batch){0};
}

static void *lsfg_worker(void *arg)
{
    struct lsfg_queue *q = arg;
    pthread_mutex_lock(&q->lock);
    while (!q->stop) {
        while (!q->busy && !q->stop) pthread_cond_wait(&q->changed, &q->lock);
        if (q->stop) break;
        pthread_mutex_unlock(&q->lock);
        q->run(q->filter, &q->work);
        pthread_mutex_lock(&q->lock);
        // Retain the completed prefix even if a later timestamp failed.
        for (int i = q->consumed; i < q->published; ++i) {
            q->work.out[i] = q->early[i];
            q->early[i] = NULL;
        }
        if (q->work.count < q->published) q->work.count = q->published;
        q->work.next = q->consumed;
        q->published = q->consumed = 0;
        q->busy = false;
        pthread_cond_signal(&q->changed);
        pthread_mutex_unlock(&q->lock);
        mp_filter_wakeup(q->filter);
        pthread_mutex_lock(&q->lock);
    }
    pthread_mutex_unlock(&q->lock);
    return NULL;
}

static bool lsfg_queue_start(struct lsfg_queue *q, struct mp_filter *f,
                             void (*run)(struct mp_filter *, struct lsfg_batch *))
{
    q->filter = f;
    q->run = run;
    if (pthread_mutex_init(&q->lock, NULL)) return false;
    if (pthread_cond_init(&q->changed, NULL)) {
        pthread_mutex_destroy(&q->lock);
        return false;
    }
    if (pthread_create(&q->thread, NULL, lsfg_worker, q)) {
        pthread_cond_destroy(&q->changed);
        pthread_mutex_destroy(&q->lock);
        return false;
    }
    q->started = true;
    return true;
}

static void lsfg_queue_reset(struct lsfg_queue *q, bool stop)
{
    if (!q->started) return;
    pthread_mutex_lock(&q->lock);
    while (q->busy) pthread_cond_wait(&q->changed, &q->lock);
    q->stop = stop;
    pthread_cond_signal(&q->changed);
    pthread_mutex_unlock(&q->lock);
    if (stop) {
        pthread_join(q->thread, NULL);
        pthread_cond_destroy(&q->changed);
        pthread_mutex_destroy(&q->lock);
        q->started = false;
    }
    lsfg_batch_clear(&q->front);
    lsfg_batch_clear(&q->work);
}

// True only when a synthetic image has actually left the filter.
static bool lsfg_pump(struct lsfg_queue *q)
{
    struct mp_filter *f = q->filter;
    struct lsfg_batch *b = &q->front;
    bool need = mp_pin_in_needs_data(f->ppins[1]);
    pthread_mutex_lock(&q->lock);
    if (need && !b->original.type && q->busy && q->consumed < q->published) {
        struct mp_image *out = q->early[q->consumed];
        q->early[q->consumed++] = NULL;
        q->emitted_input = q->work.input_number;
        pthread_mutex_unlock(&q->lock);
        mp_pin_in_write(f->ppins[1], MAKE_FRAME(MP_FRAME_VIDEO, out));
        return true;
    }
    if (!q->busy && !b->original.type && q->work.original.type) {
        *b = q->work;
        q->work = (struct lsfg_batch){0};
    }
    bool empty = !q->busy && !q->work.original.type;
    pthread_mutex_unlock(&q->lock);

    // Never read past EOF or another control frame. During pause at most
    // one future frame can be in flight behind the current output batch.
    if (empty && (b->original.type == MP_FRAME_VIDEO || (!b->original.type && need))) {
        struct mp_frame frame = mp_pin_out_read(f->ppins[0]);
        if (frame.type) {
            pthread_mutex_lock(&q->lock);
            q->work.original = frame;
            q->busy = true;
            pthread_cond_signal(&q->changed);
            pthread_mutex_unlock(&q->lock);
            // Start decoding into the upstream pin during inference. Leave
            // ownership there until the existing one-batch slot is free.
            if (frame.type == MP_FRAME_VIDEO) mp_pin_out_request_data(f->ppins[0]);
        }
    }
    if (!need || !b->original.type) return false;
    if (b->next < b->count) {
        q->emitted_input = b->input_number;
        struct mp_image *out = b->out[b->next];
        b->out[b->next++] = NULL;
        mp_pin_in_write(f->ppins[1], MAKE_FRAME(MP_FRAME_VIDEO, out));
        return true;
    }
    mp_pin_in_write(f->ppins[1], b->original);
    *b = (struct lsfg_batch){0};
    return false;
}
