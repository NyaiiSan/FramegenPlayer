// SPDX-License-Identifier: GPL-3.0-or-later
// Local Android smoke test. No model data is exported.
#include "../anvil/filter/lsfg_gpu.h"
#include "lsfg_four.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <vector>

// Withhold intermediate frames and compare against their actual RGB values.
// Reference input: exactly 33 consecutive 1920x1080 RGBA8 frames.
static int compare(const char* dll, const char* path, bool bench, bool verify) {
    constexpr int w = 1920, h = 1080, bytes = w*h*4;
    std::unique_ptr<FILE, decltype(&fclose)> file(fopen(path, "rb"), fclose);
    if (!file) return 2;
    std::vector<unsigned char> pixels(bytes*33);
    if (fread(pixels.data(), bytes, 33, file.get()) != 33 || fgetc(file.get()) != EOF) return 2;
    for (int version : {4, 3}) for (int mult : {2, 3, 4}) {
        if (bench && verify && version != 4) continue;
        auto open = version == 4 ? lsfg_gpu_open_fourth : lsfg_gpu_open;
        std::unique_ptr<lsfg_gpu, decltype(&lsfg_gpu_close)> gpu(
            open(dll, w, h, mult, 1280), lsfg_gpu_close);
        if (!gpu) return 4;
        if (bench) {
            // Keep the GPU busy. RGB comparisons between submissions can idle
            // the device long enough to change its clock rate.
            constexpr unsigned warm = 12, samples = 100;
            std::vector<double> times;
            double total = 0;
            for (unsigned frame = 0; frame <= warm + samples; ++frame) {
                const unsigned pos = frame * mult % 64;
                memcpy(lsfg_gpu_pixels(gpu.get(), 0),
                       pixels.data() + std::min(pos, 64-pos)*bytes, bytes);
                const auto t = std::chrono::steady_clock::now();
                int n = lsfg_gpu_run(gpu.get(), frame);
                const auto dt = std::chrono::duration<double,std::milli>(
                    std::chrono::steady_clock::now()-t).count();
                if (n != (frame ? mult-1 : 0)) return 5;
                if (frame <= warm) continue;
                total += dt;
                times.push_back(dt);
            }
            std::sort(times.begin(), times.end());
            printf("LSFG%d x%d groups=%u ms mean=%.3f p50=%.3f p95=%.3f min=%.3f under3=%zu\n",
                   version, mult, samples, total/samples, times[samples/2-1], times[samples*95/100-1], times.front(),
                   size_t(std::lower_bound(times.begin(), times.end(), 3.)-times.begin()));
            if (!verify) continue;
        }
        int count = 0;
        double elapsed = 0;
        uint64_t mae = 0, blend = 0, repeat = 0, hash = 0;
        for (int frame = 0; frame*mult < 33; ++frame) {
            const auto* next = pixels.data() + frame*mult*bytes;
            memcpy(lsfg_gpu_pixels(gpu.get(), 0), next, bytes);
            const auto t = std::chrono::steady_clock::now();
            int n = lsfg_gpu_run(gpu.get(), frame);
            if (n != (frame ? mult-1 : 0)) return 5;
            if (!frame) continue;
            elapsed += std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-t).count();
            const int pitch = lsfg_gpu_output_pitch(gpu.get());
            const auto* prev = next - mult*bytes;
            for (int i = 1; i <= n; ++i) {
                const auto* gen = lsfg_gpu_pixels(gpu.get(), i);
                const auto* ref = prev + i*bytes;
                for (int y = 0; y < h; ++y) for (int x = 0; x < w*4; ++x) {
                    if ((x & 3) == 3) continue;
                    int k = y*w*4+x;
                    int mix = (prev[k]*(mult-i) + next[k]*i + mult/2)/mult;
                    hash = (hash ^ gen[y*pitch+x]) * 1099511628211ull;
                    mae += std::abs(gen[y*pitch+x]-ref[k]);
                    blend += std::abs(mix-ref[k]);
                    repeat += std::abs(prev[k]-ref[k]);
                }
                ++count;
            }
        }
        const double scale = 1.0/(w*h*3.*count);
        printf("LSFG%d x%d frames=%d referenceRGB_MAE=%.3f blend=%.3f repeat=%.3f GPU_ms=%.2f RGB=%016llx\n",
               version, mult, count, mae*scale, blend*scale, repeat*scale, elapsed*(mult-1)/count,
               static_cast<unsigned long long>(hash));
    }
    return 0;
}

int main(int argc, char** argv) {
    if (argc < 2) return 2;
    setbuf(stdout, nullptr);
    if (argc == 4 && !strcmp(argv[2], "--reference")) return compare(argv[1], argv[3], false, true);
    if (argc == 4 && !strcmp(argv[2], "--bench")) return compare(argv[1], argv[3], true, false);
    // Also covers a seek back to frame zero after sustained playback.
    if (argc == 4 && !strcmp(argv[2], "--verify4")) return compare(argv[1], argv[3], true, true);
    lsfg::ModuleSet set;
    auto status = lsfg::loadFourth(argv[1], set);
    printf("LSFG 4 %s: %zu modules\n", lsfg::statusName(status), set.modules.size());
    if (status != lsfg::DllStatus::Ok) return 3;
    int w = argc > 2 ? atoi(argv[2]) : 1280;
    int h = w * 9 / 16;
    int mult = argc > 3 ? atoi(argv[3]) : 4;
    int flow = argc > 4 ? atoi(argv[4]) : 1024;
    auto* gpu = lsfg_gpu_open_fourth(argv[1], w,h,mult,flow);
    if (!gpu) { puts("init failed"); return 4; }
    bool ok = true;
    const auto pitch = lsfg_gpu_output_pitch(gpu);
    for (unsigned step = 0; step < 28; ++step) {
        // Reset the stream halfway through to exercise seeks and cached command buffers.
        const unsigned frame = step % 14;
        const int delta = step < 14 ? 24 : -24;
        const int x0 = (delta > 0 ? w/3 : w*2/3) + delta * int(frame);
        auto* in = lsfg_gpu_pixels(gpu, 0);
        for (int y=0; y<h; ++y) for (int x=0; x<w; ++x) {
            const int dx = x-x0, dy = y-h/2;
            const bool inside = std::abs(dx) <= 84 && std::abs(dy) <= 84;
            in[0] = inside ? 235 : 12;
            in[1] = inside ? ((dx ^ dy) & 32 ? 215 : 55) : 24;
            in[2] = inside ? 80 : 48;
            in[3] = 255;
            in += 4;
        }
        auto start = std::chrono::steady_clock::now();
        int n = lsfg_gpu_run(gpu,frame);
        double ms = std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
        if (n != (frame ? mult-1 : 0)) { ok=false; break; }
        printf("frame %u %.2f ms",frame,ms);
        for (int slot=1; slot<=n; ++slot) {
            auto* img = lsfg_gpu_pixels(gpu,slot);
            double mass=0, center=0;
            unsigned err=0;
            const double target = x0-delta+double(delta)*slot/mult;
            for (int y=0; y<h; ++y) for (int x=0; x<w; ++x) {
                int r=img[y*pitch+4*x];
                if (r>128) { ++mass; center+=x; }
                err+=std::abs(r-((std::abs(x-target)<=84 && std::abs(y-h/2)<=84)?235:12));
            }
            double offset = mass ? center/mass-target : 999;
            printf("  %+5.2fpx mae=%.2f",offset,double(err)/(w*h));
            if (std::abs(offset)>3 || err > 2u*w*h) ok=false;
        }
        puts("");
    }
    lsfg_gpu_close(gpu);
    return ok ? 0 : 5;
}
