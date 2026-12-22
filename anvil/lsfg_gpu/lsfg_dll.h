// LSFG from Camille LaVey / the Eden Emulator Project, following upstream lsfg-vk (PancakeTAS). Ported to WinNative and DroidDeck by @maxjivi05. GPL-3.0-or-later.

#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace lsfg {

enum class DllStatus {
    Ok = 0,
    NotInstalled,
    NotPortableExecutable,
    MissingShaders,
    TranslationFailed,
};

constexpr uint32_t kSpirv16 = 0x00010600u;

enum class Variant {
    None = 0,
    SpirvFp16,
    SpirvFp32,
    DxbcTranslated,
};

constexpr uint32_t kShaderMipmaps   = 255u;
constexpr uint32_t kShaderGenerate  = 256u;
constexpr uint32_t kShaderChainFirst= 280u;
constexpr uint32_t kShaderChainLast = 302u;
constexpr uint32_t kShaderCount     = 25u;

constexpr uint32_t LSFG_SHADER_MIPMAPS  = kShaderMipmaps;
constexpr uint32_t LSFG_SHADER_GENERATE = kShaderGenerate;

struct Module {
    uint32_t              id = 0;
    std::vector<uint32_t> words;
};

struct ModuleSet {
    std::vector<Module> modules;
    Variant             variant = Variant::None;

    const std::vector<uint32_t>* find(uint32_t id) const;
    bool complete() const;
};

const std::vector<uint32_t>& shaderIds();

const char* statusName(DllStatus s);
const char* variantName(Variant v);

DllStatus loadModules(const std::string& dllPath, ModuleSet& set, bool fp16);
// Import flags. A candidate fourth-generation set is never dispatched as LSFG 3.
enum DllFeatures {
    Gpu = 1, NpuCandidate = 2, FourthGenerationCandidate = 4, Translated = 8,
    GpuInitFailed = 16, NpuInitFailed = 32,
    FourthGpu = 64, FourthInitFailed = 128,
};
unsigned inspectDll(const std::string& path);
void clearTranslationCache();
}
