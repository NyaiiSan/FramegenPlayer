// Host-only, no Vulkan device. Never writes user shaders to disk.
#include "lsfg_dll.cpp"
#include "lsfg_common.hpp"
#include <cassert>
#include <set>

int main(int argc, char** argv) {
    using namespace lsfg;
    for (size_t mult = 2; mult <= 4; ++mult) {
        for (size_t i = 0; i < mult - 1; ++i) {
            auto slot = LsfgGenerationSlot(mult - 1, i);
            assert(slot < LSFG_GENERATION_SLOTS);
            assert(LsfgSlotTimestamp(slot) == float(i + 1) / float(mult));
        }
    }
    uint8_t invalid[64]{};
    assert(!isComputeDxbc(nullptr, 0));
    assert(!isComputeDxbc(invalid, sizeof invalid));
    memcpy(invalid, "DXBC", 4);
    invalid[24] = sizeof invalid;
    invalid[28] = 1;
    invalid[32] = 36;
    memcpy(invalid + 36, "SHEX", 4);
    invalid[40] = 12;
    invalid[44] = 0x50;
    invalid[46] = 5;
    invalid[48] = 3;
    assert(!isComputeDxbc(invalid, sizeof invalid)); // zero-length instruction
    invalid[55] = 1;
    assert(isComputeDxbc(invalid, sizeof invalid));
    invalid[55] = 2;
    assert(!isComputeDxbc(invalid, sizeof invalid));
    invalid[32] = 63;
    assert(!isComputeDxbc(invalid, sizeof invalid));
    // Minimal synthetic cs_5_0 program: declare an 8x8x1 workgroup, then return.
    const uint32_t cs[] = {0x43425844, 0,0,0,0, 1, 72, 1, 36, 0x58454853,
                           28, 0x50050, 7, 0x0400009b, 8,8,1, 0x0100003e};
    std::vector<uint32_t> compiled;
    assert(isComputeDxbc(reinterpret_cast<const uint8_t*>(cs), sizeof(cs), 8));
    assert(!isComputeDxbc(reinterpret_cast<const uint8_t*>(cs), sizeof(cs), 16));
    assert(!isComputeDxbc(reinterpret_cast<const uint8_t*>(cs), sizeof(cs), 8, 4));
    auto rectangular = std::vector<uint32_t>(std::begin(cs), std::end(cs));
    rectangular[15] = 4;
    const auto* rect = reinterpret_cast<const uint8_t*>(rectangular.data());
    assert(isComputeDxbc(rect, sizeof(cs), 8, 4));
    assert(!isComputeDxbc(rect, sizeof(cs), 8));
    assert(translateDxbc(reinterpret_cast<const uint8_t*>(cs), sizeof(cs), compiled));
    assert(prepareSpirv(compiled));
    ModuleSet set;
    ResourceTable table{};
    for (auto id : shaderIds()) {
        table.data[id + kVariantFp16Offset] = reinterpret_cast<const uint8_t*>(compiled.data());
        table.size[id + kVariantFp16Offset] = uint32_t(compiled.size() * 4);
        table.data[id] = reinterpret_cast<const uint8_t*>(cs);
        table.size[id] = sizeof(cs);
    }
    assert(buildSet(table, set, true) == DllStatus::Ok);
    assert(set.variant == Variant::SpirvFp16 && set.complete());
    set = {};
    // Complete DXBC IDs alone must not authorize an incompatible pipeline.
    assert(buildSet(table, set, false) == DllStatus::MissingShaders);
    assert(!set.complete());
    table.size[kShaderMipmaps] = 0;
    assert(buildSet(table, set, false) == DllStatus::MissingShaders);
    assert(loadModules("", set, true) == DllStatus::NotInstalled);
    assert(loadFourth("", set) == DllStatus::NotInstalled && set.modules.empty());
    if (argc != 2) return 0;
    // Optional developer check, local file only. CI uses synthetic data only.
    const auto flags = inspectDll(argv[1]);
    const auto status = loadModules(argv[1], set, true);
    printf("LSFG 3: NPU=%s GPU=%s variant=%s modules=%zu\n",
           flags & NpuCandidate ? "decoded" : "unavailable",
           statusName(status), variantName(set.variant), set.modules.size());
    std::set<uint32_t> caps;
    for (const auto& module : set.modules) {
        const auto& w = module.words;
        for (size_t j = 5; j < w.size(); j += w[j] >> 16)
            if ((w[j] & 65535) == 17 && w[j] >> 16 == 2) caps.insert(w[j+1]);
    }
    printf("SPIR-V capabilities:");
    for (auto c : caps) printf(" %u", c);
    puts("");
    if (flags & FourthGenerationCandidate) {
        ModuleSet fourth;
        const auto fourthStatus = loadFourth(argv[1], fourth);
        printf("LSFG 4 layout: %s, modules=%zu\n", statusName(fourthStatus), fourth.modules.size());
        if (fourthStatus == DllStatus::Ok)
            assert(fourth.modules.size() == fourthCount && !fourth.complete() && fourth.find(404));
        PeImage img;
        ResourceTable t{};
        if (!img.open(argv[1]) || parseResources(img, t) != DllStatus::Ok) return 2;
        unsigned ok = 0, inputs = 0, outputs = 0, uniforms = 0;
        for (unsigned i = 401; i <= 432; ++i) {
            std::vector<uint32_t> words;
            DxbcLayout layout{};
            if (!translateDxbc(t.data[i], t.size[i], words, &layout) || !prepareSpirv(words)) continue;
            ++ok;
            inputs = std::max(inputs, layout.sampled);
            outputs = std::max(outputs, layout.storage);
            uniforms += layout.constants != 0;
        }
        printf("LSFG 4 candidates: %u/32 converted, max inputs=%u outputs=%u, "
               "passes with uniforms=%u (no dispatch)\n", ok, inputs, outputs, uniforms);
    }
    clearTranslationCache();
    return status == DllStatus::Ok && set.complete() ? 0 : 1;
}
