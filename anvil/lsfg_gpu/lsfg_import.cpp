// SPDX-License-Identifier: GPL-3.0-or-later
#include "lsfg_dll.h"
#include "../filter/lsfg_gpu.h"
#include "../filter/lsfg_pipeline.h"
// lsfg_npu.h declares client functions outside the local service's C linkage guard.
extern "C" {
#include "lsfg_npu_local.h"
}
#include <chrono>
#include <jni.h>
#include <thread>

namespace {
// Same flow resolution as the 1080p video adapter. Opening the local
// service also fits and caches the model under its content key, not its path.
bool prepareNpu(const char *dll, const char *dsp, const char *params, int flow) {
    if (!dsp || !params) return false;
    lsfg_npu_local_config cfg;
    lsfg_npu_local_config_init(&cfg);
    cfg.dsp_dir = dsp;
    cfg.params_dir = params;
    cfg.dll_path = dll;
    auto *client = lsfg_npu_local_open(&cfg, flow, flow * 9 / 16);
    if (!client) return false;
    using namespace std::chrono;
    const auto deadline = steady_clock::now() + seconds(60);
    int ready;
    while ((ready = lsfg_npu_ready(client)) == 0 && steady_clock::now() < deadline)
        std::this_thread::sleep_for(milliseconds(30));
    const bool ok = ready == 1 &&
        (lsfg_npu_layout(client)->plan & (1u << LSFG_NPU_PLAN_TIER2));
    lsfg_npu_close(client);
    return ok;
}
}

// Import worker only. Validate both backends before replacing the private DLL.
// Create pipelines but never execute DLL code or dispatch shaders during import.
extern "C" JNIEXPORT jint JNICALL
Java_is_xyz_mpv_MPVLib_probeLsfg(JNIEnv* env, jobject, jstring path, jstring dsp, jstring params,
                                jint requestedWidth) {
    if (!path) {
        lsfg::clearTranslationCache();
        return 0;
    }
    const auto* name = env->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    const auto* dir = dsp ? env->GetStringUTFChars(dsp, nullptr) : nullptr;
    const auto* cache = dir && params ? env->GetStringUTFChars(params, nullptr) : nullptr;
    jint result = 0;
    try {
        result = lsfg::inspectDll(name);
        const int flow = lsfg_flow_width(1920, requestedWidth);
        if ((result & lsfg::NpuCandidate) && !prepareNpu(name, dir, cache, flow))
            result = (result & ~lsfg::NpuCandidate) | lsfg::NpuInitFailed;
        if (result & lsfg::Gpu) {
            auto* gpu = lsfg_gpu_open(name, 1920, 1080, 2, flow);
            if (!gpu) result = (result & ~lsfg::Gpu) | lsfg::GpuInitFailed;
            lsfg_gpu_close(gpu);
        }
        if (result & lsfg::FourthGenerationCandidate) {
            auto* gpu = lsfg_gpu_open_fourth(name, 1920, 1080, 2, flow);
            result |= gpu ? lsfg::FourthGpu : lsfg::FourthInitFailed;
            lsfg_gpu_close(gpu);
        }
    } catch (...) {
        result = 0;
    }
    if (cache) env->ReleaseStringUTFChars(params, cache);
    if (dir) env->ReleaseStringUTFChars(dsp, dir);
    env->ReleaseStringUTFChars(path, name);
    return result;
}
