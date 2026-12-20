// SPDX-License-Identifier: GPL-3.0-or-later
// Offscreen video adapter for the DroidDeck LSFG shader chain.
#include "../filter/lsfg_gpu.h"
#include "lsfg_chain.hpp"
#include "lsfg_shaders.hpp"
#include <memory>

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
    VkCommandBuffer cmd{};
    VkFence fence{};
    VkExtent2D extent{};
    lsfg::Device owner;
    std::unique_ptr<lsfg::LsfgChain> chain;
    std::array<lsfg::LsfgImage, 3> targets;
    std::array<Plane, 4> planes{};
    unsigned generations{};

    ~lsfg_gpu() {
        if (device) {
            vkDeviceWaitIdle(device);
            chain.reset();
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

    bool allocate(Plane &p, bool input) {
        VkBufferCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = extent.width * extent.height * 4;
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

    bool init(const char *dll, uint32_t flow_width) {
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
        pi.queueFamilyIndex = family;
        if (vkCreateCommandPool(device, &pi, nullptr, &pool)) return false;
        VkCommandBufferAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        ai.commandPool = pool;
        ai.commandBufferCount = 1;
        if (vkAllocateCommandBuffers(device, &ai, &cmd)) return false;
        VkFenceCreateInfo fi{};
        fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        if (vkCreateFence(device, &fi, nullptr, &fence)) return false;

        lsfg::LsfgShaders shaders(owner, dll, f12.shaderFloat16,
            use12.vulkanMemoryModel && enabled.shaderStorageImageWriteWithoutFormat);
        if (!shaders.IsValid()) return false;
        const VkExtent2D flow{flow_width, flow_width * 9 / 16};
        chain = std::make_unique<lsfg::LsfgChain>(owner, shaders, extent, lsfg::LSFG_DEFAULT_FORMAT,
                                                  float(flow_width) / extent.width, flow);
        if (!chain->Valid() || !allocate(planes[0], true)) return false;
        for (unsigned i = 0; i < generations; ++i) {
            targets[i] = lsfg::LsfgImage(owner, extent);
            if (!targets[i].Valid() || !allocate(planes[i + 1], false)) return false;
            chain->SetTarget(owner, generations, i, i, targets[i].View());
        }
        return true;
    }

    int run(unsigned history) {
        if (vkResetCommandPool(device, pool, 0) || vkResetFences(device, 1, &fence)) return -1;
        VkCommandBufferBeginInfo begin{};
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vkBeginCommandBuffer(cmd, &begin)) return -1;
        auto &input = chain->Input(history);
        VkBufferImageCopy region{};
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {extent.width, extent.height, 1};
        VkImageMemoryBarrier upload{};
        upload.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        upload.image = input.Handle();
        upload.srcQueueFamilyIndex = upload.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        upload.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        upload.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        upload.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        upload.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, 0, nullptr, 0, nullptr, 1, &upload);
        vkCmdCopyBufferToImage(cmd, planes[0].buffer, input.Handle(), upload.newLayout, 1, &region);
        upload.oldLayout = upload.newLayout;
        upload.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        upload.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        upload.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                             0, 0, nullptr, 0, nullptr, 1, &upload);
        input.SetLayout(upload.newLayout);
        // Refill temporal history after seeking or a scene cut before emitting any frames.
        chain->DispatchShared(cmd, history);
        unsigned n = history >= 2 ? generations : 0;
        for (unsigned i = 0; i < n; ++i) {
            auto image = targets[i].Handle();
            chain->DispatchGeneration(cmd, history, n, i, i, image, extent);
            vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_GENERAL, planes[i + 1].buffer, 1, &region);
        }
        VkMemoryBarrier read{};
        read.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        read.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        read.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                             0, 1, &read, 0, nullptr, 0, nullptr);
        if (vkEndCommandBuffer(cmd)) return -1;
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &cmd;
        if (vkQueueSubmit(queue, 1, &submit, fence) ||
            vkWaitForFences(device, 1, &fence, VK_TRUE, UINT64_MAX)) return -1;
        return static_cast<int>(n);
    }
};

lsfg_gpu *lsfg_gpu_open(const char *dll, int w, int h, int mult, int flow_width) {
    if (!dll || mult < 2 || mult > 4 || !((w == 1280 && h == 720) || (w == 1920 && h == 1080)))
        return nullptr;
    try {
        auto g = std::make_unique<lsfg_gpu>();
        g->extent = {uint32_t(w), uint32_t(h)};
        g->generations = mult - 1;
        if (g->init(dll, flow_width)) return g.release();
    } catch (...) {}
    return nullptr;
}

void lsfg_gpu_close(lsfg_gpu *gpu) { delete gpu; }
uint8_t *lsfg_gpu_pixels(lsfg_gpu *gpu, int slot) { return gpu->planes[slot].data; }
int lsfg_gpu_run(lsfg_gpu *gpu, unsigned history) {
    try {
        return gpu->run(history);
    } catch (...) {
        return -1;
    }
}
