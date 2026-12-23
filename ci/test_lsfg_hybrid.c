// SPDX-License-Identifier: GPL-3.0-or-later
// Android device test. Args: local DLL, DSP dir, private params dir, backend
// (hybrid/gpu/fourth), source width, flow width, multiplier. No model export.
#include "lsfg_hybrid.h"
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>
#include <math.h>

static void report(void *ctx, const char *line) { (void)ctx; fprintf(stderr, "%s\n", line); }
static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec*1000. + t.tv_nsec*1e-6;
}

int main(int argc, char **argv) {
    if (argc != 8) return 2;
    const int w = atoi(argv[5]), h = w*9/16, flow = atoi(argv[6]), m = atoi(argv[7]);
    const int hybrid = !strcmp(argv[4], "hybrid"), fourth = !strcmp(argv[4], "fourth");
    if (!hybrid && !fourth && strcmp(argv[4],"gpu")) return 2;
    setbuf(stdout, NULL);
    lsfg_npu_local_config cfg;
    lsfg_npu_local_config_init(&cfg);
    cfg.dll_path = argv[1]; cfg.dsp_dir = argv[2]; cfg.params_dir = argv[3];
    cfg.hold_hvx = m >= 3; cfg.log = report;
    char why[256];
    if (hybrid && !lsfg_npu_local_check_dll(&cfg, why, sizeof why)) {
        fprintf(stderr, "%s\n", why);
        return 3;
    }
    struct lsfg_gpu *gpu = (hybrid ? lsfg_gpu_open_hybrid :
                            fourth ? lsfg_gpu_open_fourth : lsfg_gpu_open)(argv[1], w,h,m,flow);
    if (!gpu) { puts("Vulkan init failed"); return 4; }
    lsfg_npu *client = NULL;
    int rc = 5;
    if (hybrid) {
        client = lsfg_npu_local_open(&cfg, flow, flow*9/16);
        if (!client) goto finish;
        for (int i = 0; i < 6000 && !lsfg_npu_ready(client); ++i) usleep(10000);
        if (lsfg_npu_ready(client) != 1) goto finish;
    }
    double total = 0, worst = 0;
    const int pitch = lsfg_gpu_output_pitch(gpu);
    for (int step = 0; step < 28; ++step) {
        int frame = step%14, dx = step < 14 ? 24 : -24;
        int center = (dx > 0 ? w/3 : w*2/3) + dx*frame;
        uint8_t *p = lsfg_gpu_pixels(gpu,0);
        for (int y=0; y<h; y++) for (int x=0; x<w; x++,p+=4) {
            int inside = abs(x-center)<=84 && abs(y-h/2)<=84;
            p[0] = inside ? 235 : 12;
            p[1] = inside ? (((x-center)^(y-h/2))&32 ? 215 : 55) : 24;
            p[2] = inside ? 80 : 48;
            p[3] = 255;
        }
        double start = now_ms();
        int n = hybrid ? lsfg_hybrid_run(gpu, client, step+1+step/14, frame, m, flow)
                       : lsfg_gpu_run(gpu, frame);
        if (n != (frame ? m-1 : 0)) { printf("failed step=%d n=%d\n",step,n); goto finish; }
        if (!frame) continue;
        total += now_ms()-start;
        for (int k=1; k<=n; ++k) {
            const uint8_t *img = lsfg_gpu_pixels(gpu,k);
            double mass=0, moment=0;
            for (int y=0; y<h; ++y) for (int x=0; x<w; ++x)
                if (img[y*pitch+x*4]>128) { ++mass; moment+=x; }
            if (!mass) goto finish;
            double error = fabs(moment/mass - (center-dx+dx*k/(double)m));
            if (error>worst) worst=error;
        }
    }
    printf("%s width=%d flow=%d x%d mean=%.2fms worst_offset=%.2fpx\n",
           argv[4],w,flow,m,total/26,worst);
    rc = worst > 3 ? 6 : 0;
finish:
    if (client) lsfg_npu_close(client);
    lsfg_gpu_close(gpu);
    return rc;
}
