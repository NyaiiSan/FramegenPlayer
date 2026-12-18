// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "fg_counters.h"
#include <string.h>

struct fg_display {
    bool tried, active, collecting;
    PFNEGLGETNEXTFRAMEIDANDROIDPROC next;
    PFNEGLGETFRAMETIMESTAMPSANDROIDPROC timestamps;
    EGLuint64KHR ids[16];
    unsigned head, count;
    EGLnsecsANDROID last_present;
};

static void fg_swap(struct fg_display *s, EGLDisplay d, EGLSurface surface)
{
    if (mp_time_ns() >= atomic_load_explicit(&fg_stats.until, memory_order_relaxed)) {
        if (s->collecting) eglSurfaceAttrib(d, surface, EGL_TIMESTAMPS_ANDROID, EGL_FALSE);
        if (s->tried) *s = (struct fg_display){0};
        atomic_store(&fg_stats.verified, false);
        eglSwapBuffers(d, surface);
        return;
    }

    const EGLint event = EGL_DISPLAY_PRESENT_TIME_ANDROID;
    if (!s->tried) {
        s->tried = true;
        const char *extensions = eglQueryString(d, EGL_EXTENSIONS);
        if (extensions && strstr(extensions, "EGL_ANDROID_get_frame_timestamps")) {
            s->next = (PFNEGLGETNEXTFRAMEIDANDROIDPROC)eglGetProcAddress("eglGetNextFrameIdANDROID");
            s->timestamps = (PFNEGLGETFRAMETIMESTAMPSANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampsANDROID");
            PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC supported =
                (PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampSupportedANDROID");
            s->active = s->next && s->timestamps && supported && supported(d, surface, event)
                && eglSurfaceAttrib(d, surface, EGL_TIMESTAMPS_ANDROID, EGL_TRUE);
            s->collecting = s->active;
        }
    }

    // Never block the renderer waiting for the compositor. Invalid timestamps
    // indicate a frame which did not reach the display.
    while (s->active && s->count) {
        EGLnsecsANDROID ns;
        if (!s->timestamps(d, surface, s->ids[s->head], 1, &event, &ns)) {
            s->active = false;
            break;
        }
        if (ns == EGL_TIMESTAMP_PENDING_ANDROID) {
            if (s->count == 16) s->active = false;
            break;
        }
        s->head = (s->head + 1) % 16;
        s->count--;
        if (ns > s->last_present) {
            s->last_present = ns;
            atomic_fetch_add_explicit(&fg_stats.presented, 1, memory_order_relaxed);
        }
    }
    EGLuint64KHR id = 0;
    if (s->active && !s->next(d, surface, &id)) s->active = false;
    if (!s->active && s->collecting) {
        eglSurfaceAttrib(d, surface, EGL_TIMESTAMPS_ANDROID, EGL_FALSE);
        s->collecting = false;
    }
    atomic_store(&fg_stats.verified, s->active && s->last_present > 0);
    if (eglSwapBuffers(d, surface)) {
        atomic_fetch_add_explicit(&fg_stats.submitted, 1, memory_order_relaxed);
        if (s->active) {
            s->ids[(s->head + s->count) % 16] = id;
            s->count++;
        }
    }
}
