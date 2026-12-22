// SPDX-License-Identifier: GPL-3.0-or-later
// DXVK standalone compiler, as used by DroidDeck. No graphics context needed.
#include "lsfg_dxbc.h"
#include <dxbc_module.h>
#include <bit>
#include <cstring>

namespace lsfg {
namespace {
uint32_t read32(const uint8_t* p) {
    uint32_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}
}

// Limit the compiler input to the compute containers used by LSFG. This is a
// structural preflight, not a sandbox for arbitrary untrusted shader programs.
bool isComputeDxbc(const uint8_t* p, uint32_t size, unsigned expectedTile, unsigned expectedHeight) {
    if (!expectedHeight) expectedHeight = expectedTile;
    if (!p || size < 36 || size > (1u << 20) || std::memcmp(p, "DXBC", 4) ||
        read32(p + 24) != size) return false;
    const uint32_t count = read32(p + 28);
    if (!count || count > 32 || count > (size - 32) / 4) return false;
    bool found = false, group = false;
    for (uint32_t i = 0; i < count; ++i) {
        const uint32_t off = read32(p + 32 + 4 * i);
        if (off < 32 + 4 * count || off > size - 8) return false;
        const auto chunk = p + off;
        const uint32_t bytes = read32(chunk + 4);
        if (bytes > size - off - 8) return false;
        if (std::memcmp(chunk, "SHEX", 4) && std::memcmp(chunk, "SHDR", 4)) continue;
        if (found || bytes < 12 || bytes % 4 || read32(chunk + 8) != 0x50050 ||
            read32(chunk + 12) != bytes / 4) return false;
        found = true;
        for (uint32_t j = 8; j < bytes;) {
            const auto inst = chunk + 8 + j;
            const uint32_t token = read32(inst);
            uint32_t n = (token >> 24) & 127;
            if ((token & 2047) == 53) { // CUSTOMDATA has a separate size word.
                if (bytes - j < 8 || (n = read32(inst + 4)) < 2) return false;
            }
            if (!n || n > (bytes - j) / 4) return false;
            if (expectedTile && (token & 2047) == 155) { // dcl_thread_group
                if (group || n != 4 || read32(inst + 4) != expectedTile ||
                    read32(inst + 8) != expectedHeight || read32(inst + 12) != 1) return false;
                group = true;
            }
            j += n * 4;
        }
    }
    return found && (!expectedTile || group);
}

bool translateDxbc(const uint8_t* data, uint32_t size, std::vector<uint32_t>& words,
                   DxbcLayout* layout) {
    words.clear();
    if (!isComputeDxbc(data, size)) return false;
    try {
        dxvk::DxbcReader reader(reinterpret_cast<const char*>(data), size);
        dxvk::DxbcModule module(reader);
        auto code = module.compile(dxvk::DxbcModuleInfo{}, "CS");
        if (!code.size() || code.size() % 4 || code.size() > (1u << 20) ||
            module.icbInfo().size) return false;
        if (layout) {
            const auto mask = module.bindings().value();
            *layout = {unsigned(std::popcount(mask.cbvMask)), unsigned(std::popcount(mask.samplerMask)),
                       unsigned(std::popcount(mask.srvMask[0]) + std::popcount(mask.srvMask[1])),
                       unsigned(std::popcount(mask.uavMask))};
        }
        words.assign(code.data(), code.data() + code.size() / 4);
        return true;
    } catch (...) {
        return false;
    }
}
}
