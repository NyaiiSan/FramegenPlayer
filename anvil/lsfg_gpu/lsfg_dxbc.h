// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>
#include <vector>

namespace lsfg {
struct DxbcLayout {
    unsigned constants, samplers, sampled, storage;
    bool operator==(const DxbcLayout&) const = default;
};
bool isComputeDxbc(const uint8_t* data, uint32_t size, unsigned expectedTile = 0,
                   unsigned expectedHeight = 0);
bool translateDxbc(const uint8_t* data, uint32_t size, std::vector<uint32_t>& words,
                   DxbcLayout* layout = nullptr);
}
