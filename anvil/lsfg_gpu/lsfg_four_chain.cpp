// SPDX-License-Identifier: GPL-3.0-or-later
#include "lsfg_four_chain.hpp"
#include "lsfg_shaders.hpp"
#include <algorithm>

namespace lsfg {
namespace {
struct Params {
    uint32_t x, y, color, hdr;
    float inverseScale, timestamp, reserved[2];
};
static_assert(sizeof(Params) == 32);
VkExtent2D half(VkExtent2D v) { return {(v.width + 1)/2, (v.height + 1)/2}; }
void sync(VkCommandBuffer cmd) {
    VkMemoryBarrier b{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    b.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
    b.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT |
                      VK_ACCESS_TRANSFER_READ_BIT;
    constexpr auto stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
    vkCmdPipelineBarrier(cmd, stages, stages, 0, 1, &b, 0, nullptr, 0, nullptr);
}
}

FourthChain::~FourthChain() {
    if (pool) vkDestroyDescriptorPool(dev.Handle(), pool, nullptr);
}

bool FourthChain::Init(const LsfgShaders& shaders, VkExtent2D extent, VkExtent2D flow,
                       const std::array<LsfgImage, 3>& targets, unsigned generations) {
    if (generations < 1 || generations > 3 || flow.height < 512 || flow.height > 2160 ||
        flow.width > extent.width || flow.height * extent.width != flow.width * extent.height)
        return false;
    for (unsigned i = 0; i < fourthCount; ++i) {
        const auto l = fourthPasses[i].layout;
        passes[i] = LsfgPass(dev, shaders, i + 401, {
            {l.constants, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER},
            {l.samplers, VK_DESCRIPTOR_TYPE_SAMPLER},
            {l.sampled, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE},
            {l.storage, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE}});
        if (!passes[i].Valid()) return false;
    }
    pool = CreateLsfgDescriptorPool(dev, 640);
    if (!pool) return false;
    for (unsigned i = 0; i < generations; ++i) {
        const Params p{0, 0, 0, 0, float(extent.width)/flow.width, LsfgTimestamp(i, generations), {}};
        constants[i] = Buffer(dev, sizeof(p));
        if (!constants[i].Valid()) return false;
        constants[i].Upload(&p, sizeof(p));
    }
    input = LsfgImage(dev, extent);
    if (!input.Valid()) return false;
    auto make = [&](LsfgImage& img, VkExtent2D size, VkFormat format = LSFG_DEFAULT_FORMAT) {
        if (failed) return;
        img = LsfgImage(dev, size, format);
        if (!img.Valid()) { failed = true; return; }
        VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        b.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT;
        b.image = img.Handle();
        initial.push_back(b);
        img.SetLayout(b.newLayout);
    };
    // A missing D3D input reads zero. Never bind an uninitialized Vulkan image.
    make(zero, {1,1}, LSFG_MOTION_FORMAT);
    for (auto& img : source) make(img, extent);
    make(mask, half(flow), VK_FORMAT_R8_UNORM);
    make(recurrent, half(flow), VK_FORMAT_R16_SFLOAT);
    for (auto& img : halfTemp) make(img, half(flow));
    for (auto& pair : fine) for (auto& img : pair) make(img, half(flow));
    for (auto& img : warped) make(img, half(half(flow)), VK_FORMAT_R16_SFLOAT);
    auto size = flow;
    for (unsigned i = 0; i < levels.size(); ++i) {
        auto& level = levels[i];
        make(level.color, size);
        auto f = half(half(size));
        for (auto& frame : level.features) for (auto& img : frame) make(img, f);
        for (auto& img : level.flow) make(img, f, VK_FORMAT_R16G16_SFLOAT);
        if (i < 3) for (auto& img : level.refined) make(img, f, VK_FORMAT_R16G16_SFLOAT);
        for (auto& img : level.weight) make(img, f, VK_FORMAT_R16_SFLOAT);
        for (auto& img : level.occlusion) make(img, f, VK_FORMAT_R16_SFLOAT);
        size = half(size);
    }
    for (auto& img : extraMips) { make(img, size); size = half(size); }
    auto allocate = [&](auto& banks) {
        auto dims = half(half(flow));
        for (auto& bank : banks) {
            for (auto& img : bank) make(img, dims);
            dims = half(dims);
        }
    };
    for (auto& w : work) {
        allocate(w.primary);
        allocate(w.secondary);
        allocate(w.confidence);
    }
    return !failed && Schedule(0, targets, generations) && Schedule(1, targets, generations);
}

void FourthChain::Add(unsigned id, Images src, Images dst, const Buffer* params) {
    if (failed) return;
    const auto idx = id - 401;
    const auto& spec = fourthPasses[idx];
    const auto layout = spec.layout;
    if (layout.sampled != src.size() || layout.storage != dst.size() ||
        layout.constants != (params != nullptr)) { failed = true; return; }
    auto sets = AllocateLsfgDescriptorSets(dev, pool, passes[idx].SetLayout(), 1);
    if (sets.empty()) { failed = true; return; }
    LsfgDescriptorWriter writer(sets[0]);
    if (params) writer.AddUniformBuffer(params->Handle(), sizeof(Params));
    for (unsigned i = 0; i < layout.samplers; ++i) {
        auto s = resources.GetSampler((spec.edgeOnly || i) ? VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE :
                                                            VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER);
        if (!s) { failed = true; return; }
        writer.AddSampler(s);
    }
    for (auto img : src) writer.AddSampledImage(*img);
    for (auto img : dst) writer.AddStorageImage(*img);
    writer.Build(dev);
    auto size = dst.front()->Extent();
    if (id == 401) size = half(size);
    if (id == 402) size = src.front()->Extent();
    commands[building].push_back({idx, sets[0], (size.width + spec.x - 1)/spec.x,
                                               (size.height + spec.y - 1)/spec.y, phase++});
}

bool FourthChain::Schedule(unsigned cur, const std::array<LsfgImage, 3>& targets, unsigned n) {
    building = cur;
    phase = 0;
    const unsigned prev = 1 - cur;
    auto range = [](const auto& imgs, unsigned count, unsigned start = 0) {
        Images out;
        for (unsigned i = 0; i < count; ++i) out.push_back(&imgs[start+i]);
        return out;
    };
    Images mip{&source[cur]};
    for (unsigned i = 0; i < 7; ++i) mip.push_back(&levels[i].color);
    Add(401, {&input}, mip, &constants[0]);
    Add(402, {&levels[6].color}, {&levels[7].color, &extraMips[0], &extraMips[1]});
    // Encode all levels in six waves. Keep 418's results separate from
    // 420's outputs at the adjacent level until all their readers finish.
    auto& scratch = work[0].primary;
    const unsigned encode = phase;
    for (int i = 7; i >= 0; --i) {
        phase = encode;
        auto& l = levels[i];
        auto& tmp = scratch[i];
        auto& h = i ? scratch[i-1] : scratch[0];
        auto a = i ? range(h,2) : range(halfTemp,2);
        auto b = i ? range(h,2,2) : range(halfTemp,2,2);
        auto c = i ? range(work[1].primary[i-1],2) : range(fine[cur],2);
        // At the finest scale 418 retains both half-resolution feature pairs.
        Add(416, {&l.color}, a);
        Add(417, a, b);
        Add(418, {a[0],a[1],b[0],b[1]}, c);
        Add(419, c, range(tmp,4));
        Add(420, {c[0],c[1],&tmp[0],&tmp[1],&tmp[2],&tmp[3]}, range(tmp,4,4));
        Add(421, range(tmp,4,4), range(l.features[cur],4));
    }
    warmup = commands[cur].size();
    auto& t = scratch[0];
    Add(427, {&fine[prev][0],&fine[prev][1],&fine[cur][0],&fine[cur][1]}, range(halfTemp,2));
    Add(428, {&halfTemp[0],&halfTemp[1],&recurrent}, range(t,2,2));
    Add(429, range(t,2,2), range(t,2));
    Add(430, range(t,2), range(t,2,2));
    Add(431, range(t,2,2), {&mask,&recurrent});

    // Bidirectional coarse-to-fine estimation. Only the finest three levels
    // have a second motion field. The occlusion pass uses both fields.
    const unsigned motion = phase;
    constexpr unsigned primarySteps = 7; // 405–409, 432, 410
    for (int i = 7; i >= 0; --i) {
        auto& l = levels[i];
        auto* coarser = i < 7 ? &levels[i+1] : nullptr;
        // Both directions and the two fields are independent. Pipeline
        // confidence for this level with motion for the next finer one.
        const unsigned start = motion + (levels.size()-1-i)*primarySteps;
        for (unsigned dir = 0; dir < 2; ++dir) {
            auto& w = work[dir];
            auto pair = range(l.features[prev ^ dir],4);
            auto other = range(l.features[cur ^ dir],4);
            pair.insert(pair.end(), other.begin(), other.end());
            for (unsigned second = 0; second <= unsigned(i < 3); ++second) {
                phase = start;
                auto& a = second ? w.secondary[i] : w.primary[i];
                auto& b = second ? w.secondary[i+1] : w.primary[i+1];
                auto* prior = second ? (i < 2 ? &coarser->refined[dir] : &zero)
                                     : (coarser ? &coarser->flow[dir] : &zero);
                auto inputs = pair;
                inputs.push_back(prior);
                const unsigned first = second ? 411 : 405;
                Add(first, inputs, range(a, second ? 4 : 3));
                Add(first+1, range(a, second ? 4 : 3), range(b,4));
                Add(first+2, range(b,4), range(b,4,4));
                Add(first+3, range(b,4,4), range(b,4));
                if (!second) Add(409, range(b,4), range(b,4,4));
                Add(432, range(b,4,second ? 0 : 4), range(a,4));
                Add(second ? 415 : 410, {&a[0],&a[1],&a[2],&a[3],prior},
                    {second ? &l.refined[dir] : &l.flow[dir]});
            }
            phase = start + primarySteps;
            auto& a = w.confidence[i];
            auto& b = w.confidence[i+1];
            pair.push_back(&l.flow[dir]);
            pair.push_back(i < 3 ? &l.refined[dir] : &zero);
            Add(422, pair, range(a,2));
            Add(423, range(a,2), range(b,2));
            Add(424, range(b,2), range(b,2,2));
            Add(425, range(b,2,2), range(b,2));
            Add(432, {&b[0],&b[1],&zero,&zero}, range(a,4));
            Add(426, {&a[0],&a[1],coarser ? &coarser->weight[dir] : &zero,
                     coarser ? &coarser->occlusion[dir] : &zero}, {&l.weight[dir],&l.occlusion[dir]});
        }
    }
    auto& base = levels[0];
    Add(403, {&base.refined[0],&base.refined[1],&base.occlusion[0],&base.occlusion[1]},
        range(warped,2));
    const unsigned output = phase;
    for (unsigned i = 0; i < n; ++i) {
        phase = output;
        Add(404, {&source[prev],&source[cur],&base.flow[0],&base.flow[1],
                  &base.refined[0],&base.refined[1],&base.weight[0],&base.weight[1],
                  &base.occlusion[0],&base.occlusion[1],&warped[0],&warped[1],&mask},
                  {&targets[i]}, &constants[i]);
    }
    auto& list = commands[cur];
    std::stable_sort(list.begin(), list.end(), [](const Step& a, const Step& b) {
        return a.phase != b.phase ? a.phase < b.phase : a.index < b.index;
    });
    return !failed;
}

void FourthChain::Dispatch(VkCommandBuffer cmd, unsigned history, unsigned n,
                           const std::array<LsfgImage, 3>& targets) {
    if (!history) {
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0,
            0, nullptr, 0, nullptr, uint32_t(initial.size()), initial.data());
        VkClearColorValue black{};
        for (const auto* img : {&zero, &recurrent})
            vkCmdClearColorImage(cmd, img->Handle(), VK_IMAGE_LAYOUT_GENERAL, &black,
                                 1, &initial.front().subresourceRange);
    }
    LsfgBarriers targetsReady(cmd);
    for (unsigned i = 0; i < n; ++i) targetsReady.DiscardToWrite(targets[i].Handle());
    if (n) targetsReady.Build();
    const auto& list = commands[history % 2];
    const auto count = history ? list.size() : warmup;
    for (size_t i = 0; i < count; ++i) {
        const auto& step = list[i];
        if (!i || step.phase != list[i-1].phase) sync(cmd);
        if (!i || step.index != list[i-1].index) passes[step.index].BindPipeline(cmd);
        passes[step.index].BindSet(cmd, step.set);
        vkCmdDispatch(cmd, step.x, step.y, 1);
    }
    sync(cmd);
}
} // namespace lsfg
