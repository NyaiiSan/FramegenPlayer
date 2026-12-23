// SPDX-License-Identifier: GPL-3.0-or-later
// Offscreen video adapter for the DroidDeck LSFG shader chain.
#include "../filter/lsfg_gpu.h"
#include "lsfg_chain.hpp"
#include "lsfg_four_chain.hpp"
#include "lsfg_shaders.hpp"
#include <memory>
#include <numeric>

struct Plane {
    VkBuffer buffer{};
    VkDeviceMemory memory{};
    uint8_t *data{};
};

struct lsfg_gpu {
    VkInstance instance{};
    VkDevice device{};
    VkQueue queue{};
    VkCommandPool pool{};
    // The source images rotate in pairs and the feature history in triples.
    // Only after the first full generation are all scratch layouts initialized.
    static constexpr size_t period = std::lcm(std::tuple_size_v<lsfg::LsfgImagePair>,
                                              lsfg::LSFG_HISTORY_SLOTS);
    std::array<VkCommandBuffer, period + 1> commands{};
    std::array<bool, period> recorded{};
    VkFence fence{};
    VkExtent2D extent{};
    lsfg::Device owner;
    std::unique_ptr<lsfg::LsfgChain> chain;
    std::unique_ptr<lsfg::FourthChain> fourth;
    std::array<lsfg::LsfgImage, 3> targets;
    std::array<Plane, 5> planes{}; // input, three outputs, optional Tier 1 motion upload
    VkDeviceSize motionBytes{};
    unsigned generations{};
    bool direct{};

    ~lsfg_gpu() {
        if (device) {
            vkDeviceWaitIdle(device);
            chain.reset();
            fourth.reset();
            targets = {};
            for (auto &p : planes) {
                if (p.data) vkUnmapMemory(device, p.memory);
                vkDestroyBuffer(device, p.buffer, nullptr);
                vkFreeMemory(device, p.memory, nullptr);
            }
            vkDestroyFence(device, fence, nullptr);
            vkDestroyCommandPool(device, pool, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (instance) vkDestroyInstance(instance, nullptr);
    }

    bool allocate(Plane &p, bool input, VkDeviceSize bytes = 0) {
        VkBufferCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = bytes ? bytes : extent.width * extent.height * 4;
        info.usage = input ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT : VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        if (vkCreateBuffer(device, &info, nullptr, &p.buffer)) return false;
        VkMemoryRequirements req{};
        vkGetBufferMemoryRequirements(device, p.buffer, &req);
        VkMemoryAllocateInfo alloc{};
        alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        alloc.allocationSize = req.size;
        constexpr auto host = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        alloc.memoryTypeIndex = owner.FindMemoryType(req.memoryTypeBits, host | VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
        if (alloc.memoryTypeIndex == UINT32_MAX)
            alloc.memoryTypeIndex = owner.FindMemoryType(req.memoryTypeBits, host);
        if (alloc.memoryTypeIndex == UINT32_MAX ||
            vkAllocateMemory(device, &alloc, nullptr, &p.memory) ||
            vkBindBufferMemory(device, p.buffer, p.memory, 0)) return false;
        void *ptr{};
        if (vkMapMemory(device, p.memory, 0, VK_WHOLE_SIZE, 0, &ptr)) return false;
        p.data = static_cast<uint8_t *>(ptr);
        return true;
    }

    bool mapTargets() {
        // Only coherent, cached storage images qualify. A driver may pad
        // rows. Require one common pitch for the multi-frame converter.
        for (unsigned i = 0; i < generations; ++i) {
            targets[i] = lsfg::LsfgImage::CreateLinearHost(owner, extent, lsfg::LSFG_DEFAULT_FORMAT);
            if (!targets[i].IsLinearHost() ||
                targets[i].LinearRowPitch() != targets[0].LinearRowPitch()) {
                targets = {};
                return false;
            }
        }
        return true;
    }

    bool init(const char *dll, uint32_t flow_width, bool useFourth, bool hybrid) {
        VkApplicationInfo app{};
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.apiVersion = VK_API_VERSION_1_3;
        VkInstanceCreateInfo ici{};
        ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ici.pApplicationInfo = &app;
        if (vkCreateInstance(&ici, nullptr, &instance)) return false;
        VkPhysicalDevice pd{};
        uint32_t count = 1;
        if (vkEnumeratePhysicalDevices(instance, &count, &pd) < 0 || !count) return false;
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(pd, &props);
        if (props.apiVersion < VK_API_VERSION_1_3) return false;
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &count, nullptr);
        std::vector<VkQueueFamilyProperties> families(count);
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &count, families.data());
        uint32_t family = 0;
        constexpr auto flags = VK_QUEUE_COMPUTE_BIT | VK_QUEUE_GRAPHICS_BIT;
        while (family < count && (families[family].queueFlags & flags) != flags) ++family;
        if (family == count) return false;
        VkPhysicalDeviceVulkan13Features f13{};
        f13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
        VkPhysicalDeviceVulkan12Features f12{};
        f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
        f12.pNext = &f13;
        VkPhysicalDeviceVulkan11Features f11{};
        f11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;
        f11.pNext = &f12;
        VkPhysicalDeviceFeatures2 features{};
        features.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        features.pNext = &f11;
        vkGetPhysicalDeviceFeatures2(pd, &features);
        // DXVK emits SPIR-V 1.6 with the Vulkan memory model.
        VkPhysicalDeviceVulkan13Features use13{};
        use13.sType = f13.sType;
        use13.maintenance4 = f13.maintenance4;
        if (useFourth) {
            if (!f13.robustImageAccess || props.limits.maxComputeWorkGroupInvocations < 1024 ||
                props.limits.maxPerStageDescriptorStorageImages < 8) return false;
            use13.robustImageAccess = VK_TRUE;
        }
        VkPhysicalDeviceVulkan12Features use12{};
        use12.sType = f12.sType;
        use12.pNext = &use13;
        use12.shaderFloat16 = f12.shaderFloat16;
        use12.vulkanMemoryModel = f12.vulkanMemoryModel;
        use12.scalarBlockLayout = f12.scalarBlockLayout;
        VkPhysicalDeviceVulkan11Features use11{};
        use11.sType = f11.sType;
        use11.pNext = &use12;
        use11.storageBuffer16BitAccess = f11.storageBuffer16BitAccess;
        use11.uniformAndStorageBuffer16BitAccess = f11.uniformAndStorageBuffer16BitAccess;
        VkPhysicalDeviceFeatures enabled{};
        enabled.shaderInt16 = features.features.shaderInt16;
        enabled.shaderStorageImageExtendedFormats = features.features.shaderStorageImageExtendedFormats;
        enabled.shaderStorageImageWriteWithoutFormat = features.features.shaderStorageImageWriteWithoutFormat;
        enabled.shaderStorageImageReadWithoutFormat = features.features.shaderStorageImageReadWithoutFormat;
        float priority = 1;
        VkDeviceQueueCreateInfo qi{};
        qi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qi.queueFamilyIndex = family;
        qi.queueCount = 1;
        qi.pQueuePriorities = &priority;
        VkDeviceCreateInfo di{};
        di.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        di.pNext = &use11;
        di.pEnabledFeatures = &enabled;
        di.queueCreateInfoCount = 1;
        di.pQueueCreateInfos = &qi;
        if (vkCreateDevice(pd, &di, nullptr, &device)) return false;
        vkGetDeviceQueue(device, family, 0, &queue);
        owner = lsfg::Device(device, pd);
        VkCommandPoolCreateInfo pi{};
        pi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        pi.queueFamilyIndex = family;
        if (vkCreateCommandPool(device, &pi, nullptr, &pool)) return false;
        VkCommandBufferAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        ai.commandPool = pool;
        ai.commandBufferCount = static_cast<uint32_t>(commands.size());
        if (vkAllocateCommandBuffers(device, &ai, commands.data())) return false;
        VkFenceCreateInfo fi{};
        fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        if (vkCreateFence(device, &fi, nullptr, &fence)) return false;

        lsfg::LsfgShaders shaders(owner, dll, f12.shaderFloat16,
            use12.vulkanMemoryModel && enabled.shaderStorageImageWriteWithoutFormat, useFourth);
        if (!shaders.IsValid()) return false;
        const VkExtent2D flow{flow_width, flow_width * 9 / 16};
        if (!useFourth) {
            chain = std::make_unique<lsfg::LsfgChain>(owner, shaders, extent, lsfg::LSFG_DEFAULT_FORMAT,
                                                      float(flow_width) / extent.width, flow, hybrid);
            if (!chain->Valid()) return false;
            if (hybrid) {
                if (!chain->HasLinearMips()) return false;
                const auto dims = chain->Motion(0).Extent();
                motionBytes = VkDeviceSize(dims.width) * dims.height * 8;
                if (!allocate(planes[4], true, motionBytes * 3 * generations)) return false;
            }
        }
        if (!allocate(planes[0], true)) return false;
        direct = mapTargets();
        for (unsigned i = 0; i < generations; ++i) {
            if (!direct) {
                targets[i] = lsfg::LsfgImage(owner, extent);
                if (!targets[i].Valid() || !allocate(planes[i + 1], false)) return false;
            }
            if (chain) chain->SetTarget(owner, generations, i, i, targets[i].View());
        }
        if (useFourth) {
            fourth = std::make_unique<lsfg::FourthChain>(owner);
            return fourth->Init(shaders, extent, flow, targets, generations);
        }
        return true;
    }

    void uploadImage(VkCommandBuffer cmd, lsfg::LsfgImage& input, VkBuffer buffer, VkDeviceSize offset) {
        VkBufferImageCopy region{};
        region.bufferOffset = offset;
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {input.Extent().width, input.Extent().height, 1};
        VkImageMemoryBarrier upload{};
        upload.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        upload.image = input.Handle();
        upload.srcQueueFamilyIndex = upload.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        upload.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        upload.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        upload.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        upload.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        // Finish the preceding synthesis pass before reusing its motion textures.
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, 0, nullptr, 0, nullptr, 1, &upload);
        vkCmdCopyBufferToImage(cmd, buffer, input.Handle(), upload.newLayout, 1, &region);
        upload.oldLayout = upload.newLayout;
        upload.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        upload.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        upload.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                             0, 0, nullptr, 0, nullptr, 1, &upload);
        input.SetLayout(upload.newLayout);
    }

    bool record(VkCommandBuffer cmd, unsigned history, unsigned n, bool prepare) {
        VkCommandBufferBeginInfo begin{};
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        if (vkBeginCommandBuffer(cmd, &begin)) return false;
        if (!motionBytes || prepare)
            uploadImage(cmd, fourth ? fourth->Input() : chain->Input(history), planes[0].buffer, 0);
        if (prepare) {
            chain->DispatchMipmaps(cmd, history);
            VkMemoryBarrier b{};
            b.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
            b.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            b.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                                 0, 1, &b, 0, nullptr, 0, nullptr);
            return vkEndCommandBuffer(cmd) == VK_SUCCESS;
        }
        VkBufferImageCopy region{};
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {extent.width, extent.height, 1};
        // Refill temporal history after seeking or a scene cut before emitting any frames.
        if (fourth) fourth->Dispatch(cmd, history, n, targets);
        else chain->DispatchShared(cmd, history);
        for (unsigned i = 0; i < n; ++i) {
            auto image = targets[i].Handle();
            if (motionBytes) {
                for (unsigned j = 0; j < 3; ++j)
                    uploadImage(cmd, chain->Motion(j), planes[4].buffer, (3*i+j)*motionBytes);
                chain->DispatchGenerate(cmd, history, n, i, i, image, extent);
            } else if (chain) chain->DispatchGeneration(cmd, history, n, i, i, image, extent);
            if (!direct)
                vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_GENERAL, planes[i + 1].buffer, 1, &region);
        }
        VkMemoryBarrier read{};
        read.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        read.srcAccessMask = direct ? VK_ACCESS_SHADER_WRITE_BIT : VK_ACCESS_TRANSFER_WRITE_BIT;
        read.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        auto producer = direct ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT;
        vkCmdPipelineBarrier(cmd, producer, VK_PIPELINE_STAGE_HOST_BIT,
                             0, 1, &read, 0, nullptr, 0, nullptr);
        return vkEndCommandBuffer(cmd) == VK_SUCCESS;
    }

    int run(unsigned history, bool prepare = false) {
        // The fence below completes every use before the next call. Mapped
        // buffer contents change, but their addresses and descriptors do not.
        // Re-record warmup into a spare buffer, including after seeks/cuts.
        const unsigned n = history ? generations : 0;
        const bool warmup = fourth ? !history : history < lsfg::LSFG_HISTORY_SLOTS;
        const size_t slot = motionBytes ? history % 2 + (prepare ? 2 : 0) : history % (fourth ? 2 : period);
        auto cmd = warmup ? commands.back() : commands[slot];
        if (warmup || !recorded[slot]) {
            if (!record(cmd, history, n, prepare)) return -1;
            if (!warmup) recorded[slot] = true;
        }
        if (vkResetFences(device, 1, &fence)) return -1;
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        if (vkQueueSubmit(queue, 1, &submit, fence) ||
            vkWaitForFences(device, 1, &fence, VK_TRUE, UINT64_MAX)) return -1;
        return static_cast<int>(n);
    }
};

static lsfg_gpu *openGpu(const char *dll, int w, int h, int mult, int flow_width, bool fourth,
                         bool hybrid = false) {
    if (!dll || mult < 2 || mult > 4 || !lsfg_video_size(w, h) ||
        flow_width < 1024 || flow_width > w || flow_width % 16)
        return nullptr;
    try {
        auto g = std::make_unique<lsfg_gpu>();
        g->extent = {uint32_t(w), uint32_t(h)};
        g->generations = mult - 1;
        if (g->init(dll, flow_width, fourth, hybrid)) return g.release();
    } catch (...) {}
    return nullptr;
}

lsfg_gpu *lsfg_gpu_open(const char *dll, int w, int h, int mult, int flow_width) {
    return openGpu(dll, w, h, mult, flow_width, false);
}
lsfg_gpu *lsfg_gpu_open_fourth(const char *dll, int w, int h, int mult, int flow_width) {
    return openGpu(dll, w, h, mult, flow_width, true);
}
void lsfg_gpu_close(lsfg_gpu *gpu) { delete gpu; }
lsfg_gpu *lsfg_gpu_open_hybrid(const char *dll, int w, int h, int mult, int flow_width) {
    return openGpu(dll, w, h, mult, flow_width, false, true);
}
int lsfg_gpu_prepare(lsfg_gpu *gpu, unsigned history) {
    try { return gpu->motionBytes && gpu->run(history, true) >= 0; }
    catch (...) { return 0; }
}
const uint8_t *lsfg_gpu_mip(lsfg_gpu *gpu, unsigned history, unsigned level, unsigned *pitch) {
    if (!gpu->motionBytes || level >= lsfg::LSFG_MIP_LEVELS) return nullptr;
    auto& img = gpu->chain->FlowLevel(level, history);
    *pitch = img.LinearRowPitch();
    return img.LinearHostData();
}
uint16_t *lsfg_gpu_motion(lsfg_gpu *gpu, unsigned generation, unsigned image) {
    if (!gpu->motionBytes || generation >= gpu->generations || image >= 3) return nullptr;
    return reinterpret_cast<uint16_t*>(gpu->planes[4].data + (generation*3+image)*gpu->motionBytes);
}
uint8_t *lsfg_gpu_pixels(lsfg_gpu *gpu, int slot) {
    if (slot && gpu->direct) return const_cast<uint8_t *>(gpu->targets[slot-1].LinearHostData());
    return gpu->planes[slot].data;
}
int lsfg_gpu_output_pitch(lsfg_gpu *gpu) {
    return gpu->direct ? gpu->targets[0].LinearRowPitch() : gpu->extent.width * 4;
}
int lsfg_gpu_run(lsfg_gpu *gpu, unsigned history) {
    try {
        return gpu->run(history);
    } catch (...) {
        return -1;
    }
}
