#undef NDEBUG
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "../anvil/filter/framegen.h"
#include "../anvil/filter/lsfg_pipeline.h"

enum { W = 96, H = 72 };
int main(void)
{
    struct lsfg_budget budget = {0};
    for (int i = 0; i < 12; ++i)
        assert(!lsfg_over_budget(&budget, i == 3 ? 192.6 : 11.8, i == 3 ? 186 : 6.3, 1000.0/24));
    for (int i = 0; i < 12; ++i)
        assert(!lsfg_over_budget(&budget, 59.2, 15, 1000.0/24));
    // 24 fps at 4x with a 60 Hz output: total time may exceed one source
    // interval even when the device finishes within its 41.67 ms budget.
    for (int i = 0; i < 24; ++i)
        assert(!lsfg_over_budget(&budget, 52, 36, 1000.0/24));
    for (int i = 0; i < 12; ++i)
        assert(!lsfg_over_budget(&budget, 68, i % 6 ? 40 : 65, 1000.0/24));
    for (int i = 0; i < 6; ++i)
        assert(!lsfg_over_budget(&budget, 59.2, 53.2, 1000.0/24));
    assert(!lsfg_over_budget(&budget, 59.2, 53.2, 0));
    for (int i = 0; i < 12; ++i)
        assert(lsfg_over_budget(&budget, 59.2, 53.2, 1000.0/24) == (i == 11));
    for (int i = 0; i < 12; ++i)
        assert(!lsfg_over_budget(&budget, 59.2, 53.2, 1000.0/15));
    for (int width = 1024; width <= 1536; width += 256) {
        assert(lsfg_flow_width(1280, width) == 1024);
        assert(lsfg_flow_width(1920, width) == width);
    }
    assert(lsfg_flow_width(1920, 0) == 1280);
    assert(lsfg_flow_width(1280, -1) == 1280);
    assert(lsfg_flow_width(1920, -1) == 1920);
    assert(lsfg_flow_width(2560, -1) == 2560);
    assert(lsfg_flow_width(3840, -1) == 3840);
    assert(lsfg_flow_width(3840, 1280) == 1280);
    uint8_t a[W*H], b[W*H], mid[W*H], out[W*H];
    float fx[W*H], fy[W*H];
    memset(a, 16, sizeof(a));
    memset(b, 235, sizeof(b));
    assert(fg_cut(a, W, b, W, W, H));
    assert(!fg_cut(a, W, a, W, W, H));
    for (int y = 0; y < H; y++) {
        for (int x = 0; x < W; x++) {
            int i = y*W + x;
            a[i] = x*2;
            b[i] = x < 12 ? 0 : (x-12)*2;
            mid[i] = x < 6 ? 0 : (x-6)*2;
        }
    }
    assert(!fg_cut(a, W, b, W, W, H));
    fg_motion(a, W, b, W, W, H, fx, fy, 1);
    float gx[W*H/16], gy[W*H/16];
    fg_motion(a, W, b, W, W, H, gx, gy, 4);
    for (int y = 0; y < H; y += 4)
        for (int x = 0; x < W; x += 4) {
            int i = (y / 4) * (W / 4) + x / 4;
            assert(gx[i] == fx[y * W + x] && gy[i] == fy[y * W + x]);
        }
    assert(fx[32*W+32] == 12 && fy[32*W+32] == 0);
    for (int i = 0; i < W*H/16; i++) { fx[i] = 12; fy[i] = 0; }
    for (int n = 2; n <= 4; n++) {
        double prior = 10;
        for (int k = 1; k < n; k++) {
            double t = fg_time(10, 10.04, k, n);
            assert(t > prior && t < 10.04);
            assert(fabs(t-prior-0.04/n) < 1e-12);
            prior = t;
            float local_t, flow_scale;
            if (2 * k == n) {
                assert(!fg_midpoint_span(k, n, &local_t, &flow_scale));
            } else {
                assert(fg_midpoint_span(k, n, &local_t, &flow_scale));
                assert(flow_scale == 0.5f && local_t > 0.0f && local_t < 1.0f);
                // prev->mid covers t*2 of the first half, mid->curr the second half.
                float expected = k < n / 2.0f ? (float)(2 * k) / n
                                             : (float)(2 * k - n) / n;
                assert(fabsf(local_t - expected) < 1e-6f);
            }
            fg_warp(out, W, 2*k < n ? a : b, W, mid, W, W, H, 1, fx, fy, (float)k/n);
            assert(out[32*W+32] == (32-12*k/n)*2);
            fg_warp(out, W/2, a, W/2, mid, W/2, W/2, H/2, 2, fx, fy, (float)k/n);
        }
    }
    for (int n = 2; n <= 4; n++) {
        for (int k = 1; k < n; k++) {
            int slot = lsfg_output_slot(k);
            assert(slot >= LSFG_INPUT_SLOTS && slot < LSFG_SLOTS);
            // Sending timestamp k while converting k-1 is safe only when the
            // two results use distinct output mappings.
            if (k > 1) assert(slot != lsfg_output_slot(k - 1));
        }
    }
    puts("Motion, scene cut, 2x/3x/4x timing and LSFG overlapped output slots passed");
}
