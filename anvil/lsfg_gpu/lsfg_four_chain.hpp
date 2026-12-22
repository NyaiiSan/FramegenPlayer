// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "lsfg_common.hpp"
#include "lsfg_four.h"

namespace lsfg {
class FourthChain {
public:
    explicit FourthChain(const Device& device) : dev(device), resources(device, 1.f) {}
    ~FourthChain();
    bool Init(const LsfgShaders& shaders, VkExtent2D extent, VkExtent2D flow,
              const std::array<LsfgImage, 3>& targets, unsigned generations);
    LsfgImage& Input() { return input; }
    void Dispatch(VkCommandBuffer cmd, unsigned history, unsigned generations,
                  const std::array<LsfgImage, 3>& targets);

private:
    struct Step {
        unsigned index;
        VkDescriptorSet set;
        unsigned x, y, phase;
    };
    using Images = std::vector<const LsfgImage*>;
    bool Schedule(unsigned parity, const std::array<LsfgImage, 3>& targets, unsigned generations);
    void Add(unsigned id, Images src, Images dst, const Buffer* params = nullptr);
    const Device& dev;
    LsfgResources resources;
    VkDescriptorPool pool{};
    std::array<LsfgPass, fourthCount> passes;
    std::array<Buffer, 3> constants;
    LsfgImage input;
    LsfgImagePair source;
    LsfgImage zero, mask, recurrent;
    std::array<LsfgImage, 2> extraMips, warped;
    struct Level {
        LsfgImage color;
        std::array<std::array<LsfgImage, 4>, 2> features;
        LsfgImagePair flow, refined, weight, occlusion;
    };
    std::array<Level, 8> levels;
    std::array<LsfgImagePair, 2> fine;
    std::array<LsfgImage, 4> halfTemp;
    using Bank = std::array<LsfgImage, 8>;
    struct Workspace {
        std::array<Bank, 9> primary;
        std::array<Bank, 4> secondary;
        std::array<std::array<LsfgImage, 4>, 9> confidence;
    };
    std::array<Workspace, 2> work;
    std::vector<VkImageMemoryBarrier> initial;
    std::array<std::vector<Step>, 2> commands;
    unsigned building{}, warmup{}, phase{};
    bool failed{};
};
}
