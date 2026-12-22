// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "lsfg_dxbc.h"
#include "lsfg_dll.h"

namespace lsfg {
struct FourthPass {
    unsigned x, y;
    DxbcLayout layout;
    bool edgeOnly = false;
};

// Ordered by resource ID. Sampler 0 uses a transparent border, sampler 1
// clamps to the edge. Single-sampler programs don't all use the same slot.
inline constexpr FourthPass fourthPasses[] = {
    {32,32,{1,1,1,8},true}, {8,8,{0,1,1,3},true},
    {16,16,{0,2,4,2}}, {16,16,{1,2,13,1}},
    {8,4,{0,2,9,3}}, {8,4,{0,1,3,4}}, {8,4,{0,1,4,4}},
    {8,4,{0,1,4,4}}, {8,4,{0,1,4,4}}, {8,4,{0,2,5,1}},
    {8,4,{0,2,9,4}}, {8,4,{0,1,4,4}}, {8,4,{0,1,4,4}},
    {8,4,{0,1,4,4}}, {8,4,{0,2,5,1}},
    {8,8,{0,1,1,2}}, {8,8,{0,1,2,2}}, {8,8,{0,1,4,2}},
    {8,8,{0,1,2,4}}, {8,8,{0,1,6,4}}, {8,8,{0,1,4,4}},
    {8,4,{0,2,10,2}}, {8,4,{0,1,2,2}}, {8,4,{0,1,2,2}},
    {8,4,{0,1,2,2}}, {8,4,{0,2,4,2}},
    {8,8,{0,1,4,2}}, {8,8,{0,1,3,2}}, {8,8,{0,1,2,2}},
    {8,8,{0,1,2,2}}, {8,8,{0,1,2,2}}, {8,4,{0,1,4,4},true}
};
inline constexpr unsigned fourthCount = sizeof(fourthPasses) / sizeof(FourthPass);
static_assert(fourthCount == 32);
DllStatus loadFourth(const std::string& path, ModuleSet& out);
}
