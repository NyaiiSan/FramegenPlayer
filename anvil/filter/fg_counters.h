// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdatomic.h>
#include "osdep/timer.h"

// libmpv has a single playback instance in this app. Snapshots are read from
// the player thread, decoded images and EGL swaps are counted on other threads.
struct fg_counters {
    atomic_uint decoded, submitted, presented;
    atomic_bool verified;
    atomic_int fast; // 0 for normal playback, otherwise the hold-to-scan stride
    atomic_int_fast64_t until;
};
extern struct fg_counters fg_stats;
