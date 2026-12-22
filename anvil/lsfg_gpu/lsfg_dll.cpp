// LSFG from Camille LaVey / the Eden Emulator Project, following upstream lsfg-vk (PancakeTAS). Ported to WinNative and DroidDeck by @maxjivi05. GPL-3.0-or-later.

#include "lsfg_dll.h"
#include "lsfg_dxbc.h"
#include "lsfg_four.h"
#include "lsfg_npu_params.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <mutex>

namespace lsfg {
namespace {


constexpr uint16_t kDosMagic       = 0x5A4Du;
constexpr uint32_t kPeSignature    = 0x00004550u;
constexpr uint16_t kPe32Magic      = 0x010Bu;
constexpr uint16_t kPe32PlusMagic  = 0x020Bu;

constexpr size_t kDosLfanewOffset        = 0x3Cu;
constexpr size_t kCoffHeaderSize         = 20u;
constexpr size_t kOptionalHeaderSizeOff  = 16u;
constexpr size_t kDataDirectoryEntrySize = 8u;
constexpr size_t kDataDirectoryOffPe32   = 96u;
constexpr size_t kDataDirectoryOffPe32P  = 112u;
constexpr size_t kResourceDirectoryIndex = 2u;
constexpr size_t kSectionHeaderSize      = 40u;

constexpr size_t   kResourceDirectorySize   = 16u;
constexpr size_t   kResourceNamedCountOff   = 12u;
constexpr size_t   kResourceIdCountOff      = 14u;
constexpr size_t   kResourceEntrySize       = 8u;
constexpr uint32_t kResourceSubdirectoryBit = 0x80000000u;
constexpr uint32_t kResourceTypeRcData      = 10u;

constexpr uint32_t kSpirvMagic          = 0x07230203u;
constexpr size_t   kSpirvHeaderWords    = 5u;
constexpr uint32_t kSpirvWordCountShift = 16u;
constexpr uint32_t kSpirvOpcodeMask     = 0xFFFFu;
constexpr uint32_t kSpirvOpFunction     = 54u;
constexpr uint32_t kSpirvOpDecorate     = 71u;
constexpr uint32_t kDecorationBinding       = 33u;
constexpr uint32_t kDecorationDescriptorSet = 34u;
constexpr size_t   kDecorationLiteralWord   = 3u;

constexpr uint32_t kVariantFp16Offset = 49u;
constexpr uint32_t kVariantFp32Offset = 98u;

constexpr uint32_t kMaxResourceId = 512u;
constexpr size_t   kMaxSpirvWords = 256u * 1024u;

struct PeSection {
    uint32_t virtualAddress = 0;
    uint32_t virtualSize    = 0;
    uint32_t rawAddress     = 0;
    uint32_t rawSize        = 0;
};

class PeImage {
public:
    ~PeImage() { close(); }

    bool open(const std::string& path) {
        fd_ = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd_ < 0) return false;
        struct stat info{};
        if (fstat(fd_, &info) != 0 || info.st_size <= 0 || info.st_size > 64 * 1024 * 1024) {
            close();
            return false;
        }
        size_ = (size_t)info.st_size;
        void* m = mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd_, 0);
        if (m == MAP_FAILED) { close(); return false; }
        data_ = (const uint8_t*)m;
        return true;
    }

    void close() {
        if (data_) { munmap((void*)data_, size_); data_ = nullptr; }
        if (fd_ >= 0) { ::close(fd_); fd_ = -1; }
        size_ = 0;
        sections_.clear();
    }

    const uint8_t* data() const { return data_; }
    size_t size() const { return size_; }

    bool readU16(size_t off, uint16_t& out) const {
        if (off > size_ || size_ - off < sizeof(uint16_t)) return false;
        memcpy(&out, data_ + off, sizeof(uint16_t));
        return true;
    }
    bool readU32(size_t off, uint32_t& out) const {
        if (off > size_ || size_ - off < sizeof(uint32_t)) return false;
        memcpy(&out, data_ + off, sizeof(uint32_t));
        return true;
    }

    bool findPeHeader(size_t& outOffset) const {
        uint16_t dos = 0;
        if (!readU16(0, dos) || dos != kDosMagic) return false;
        uint32_t peOff = 0;
        if (!readU32(kDosLfanewOffset, peOff)) return false;
        uint32_t sig = 0;
        if (!readU32(peOff, sig) || sig != kPeSignature) return false;
        outOffset = (size_t)peOff;
        return true;
    }

    bool readSections(size_t peOffset) {
        uint16_t count = 0, optSize = 0;
        if (!readU16(peOffset + 4 + 2, count) ||
            !readU16(peOffset + 4 + kOptionalHeaderSizeOff, optSize)) return false;
        if (count == 0 || count > 96) return false;

        sections_.assign(count, PeSection{});
        const size_t table = peOffset + 4 + kCoffHeaderSize + optSize;
        for (uint16_t i = 0; i < count; i++) {
            const size_t off = table + (size_t)i * kSectionHeaderSize;
            PeSection& s = sections_[i];
            if (!readU32(off + 8,  s.virtualSize)    ||
                !readU32(off + 12, s.virtualAddress) ||
                !readU32(off + 16, s.rawSize)        ||
                !readU32(off + 20, s.rawAddress)) { sections_.clear(); return false; }
        }
        return true;
    }

    bool rvaToOffset(uint32_t rva, size_t& outOffset) const {
        for (const PeSection& s : sections_) {
            const uint32_t span = s.virtualSize > s.rawSize ? s.virtualSize : s.rawSize;
            if (span == 0 || rva < s.virtualAddress) continue;
            const uint32_t rel = rva - s.virtualAddress;
            if (rel < span) { outOffset = (size_t)s.rawAddress + rel; return true; }
        }
        return false;
    }

private:
    int             fd_   = -1;
    const uint8_t*  data_ = nullptr;
    size_t          size_ = 0;
    std::vector<PeSection> sections_;
};

struct ResourceTable {
    const uint8_t* data[kMaxResourceId] = {};
    uint32_t       size[kMaxResourceId] = {};
};

bool resourceEntryCount(const PeImage& img, size_t dirOffset, size_t& outTotal) {
    uint16_t named = 0, ids = 0;
    if (!img.readU16(dirOffset + kResourceNamedCountOff, named) ||
        !img.readU16(dirOffset + kResourceIdCountOff, ids)) return false;
    outTotal = (size_t)named + (size_t)ids;
    return outTotal <= 4096;
}

bool resourceEntryAt(const PeImage& img, size_t dirOffset, size_t index,
                     uint32_t& outId, uint32_t& outOffset,
                     bool& outIsDirectory, bool& outIsNamed) {
    const size_t off = dirOffset + kResourceDirectorySize + index * kResourceEntrySize;
    uint32_t name = 0, data = 0;
    if (!img.readU32(off, name) || !img.readU32(off + 4, data)) return false;
    outId          = name & ~kResourceSubdirectoryBit;
    outOffset      = data & ~kResourceSubdirectoryBit;
    outIsDirectory = (data & kResourceSubdirectoryBit) != 0;
    outIsNamed     = (name & kResourceSubdirectoryBit) != 0;
    return true;
}

bool resourceReadLeaf(const PeImage& img, size_t leafOffset,
                      const uint8_t*& outData, uint32_t& outSize) {
    uint32_t rva = 0, size = 0;
    if (!img.readU32(leafOffset, rva) || !img.readU32(leafOffset + 4, size) || size == 0)
        return false;
    size_t dataOffset = 0;
    if (!img.rvaToOffset(rva, dataOffset)) return false;
    if (dataOffset > img.size() || img.size() - dataOffset < size) return false;
    outData = img.data() + dataOffset;
    outSize = size;
    return true;
}

bool collectRcData(const PeImage& img, size_t resourceBase, ResourceTable& out) {
    size_t typeTotal = 0;
    if (!resourceEntryCount(img, resourceBase, typeTotal)) return false;

    unsigned budget = 16384;
    for (size_t t = 0; t < typeTotal; t++) {
        uint32_t typeId = 0, typeOffset = 0;
        bool typeIsDir = false, typeIsNamed = false;
        if (!resourceEntryAt(img, resourceBase, t, typeId, typeOffset, typeIsDir, typeIsNamed))
            return false;
        if (typeIsNamed || typeId != kResourceTypeRcData || !typeIsDir) continue;

        const size_t nameBase = resourceBase + typeOffset;
        size_t nameTotal = 0;
        if (!resourceEntryCount(img, nameBase, nameTotal)) return false;

        for (size_t n = 0; n < nameTotal; n++) {
            if (!budget--) return false;
            uint32_t nameId = 0, nameOffset = 0;
            bool nameIsDir = false, nameIsNamed = false;
            if (!resourceEntryAt(img, nameBase, n, nameId, nameOffset, nameIsDir, nameIsNamed))
                return false;
            if (nameIsNamed || !nameIsDir || nameId >= kMaxResourceId) continue;

            const size_t langBase = resourceBase + nameOffset;
            size_t langTotal = 0;
            if (!resourceEntryCount(img, langBase, langTotal)) return false;

            for (size_t l = 0; l < langTotal; l++) {
                if (!budget--) return false;
                uint32_t langId = 0, langOffset = 0;
                bool langIsDir = false, langIsNamed = false;
                if (!resourceEntryAt(img, langBase, l, langId, langOffset, langIsDir, langIsNamed))
                    return false;
                if (langIsDir) continue;

                const uint8_t* blob = nullptr;
                uint32_t blobSize = 0;
                if (!resourceReadLeaf(img, resourceBase + langOffset, blob, blobSize)) continue;
                out.data[nameId] = blob;
                out.size[nameId] = blobSize;
                break;
            }
        }
    }
    return true;
}

DllStatus parseResources(PeImage& img, ResourceTable& table) {
    size_t peOffset = 0;
    if (!img.findPeHeader(peOffset)) return DllStatus::NotPortableExecutable;
    if (!img.readSections(peOffset)) return DllStatus::NotPortableExecutable;

    uint16_t optionalMagic = 0;
    const size_t optionalHeaderOffset = peOffset + 4 + kCoffHeaderSize;
    if (!img.readU16(optionalHeaderOffset, optionalMagic)) return DllStatus::NotPortableExecutable;

    size_t dataDirectory = 0;
    if (optionalMagic == kPe32Magic)          dataDirectory = optionalHeaderOffset + kDataDirectoryOffPe32;
    else if (optionalMagic == kPe32PlusMagic) dataDirectory = optionalHeaderOffset + kDataDirectoryOffPe32P;
    else return DllStatus::NotPortableExecutable;

    uint32_t resourceRva = 0;
    if (!img.readU32(dataDirectory + kResourceDirectoryIndex * kDataDirectoryEntrySize, resourceRva)
        || resourceRva == 0) {
        return DllStatus::MissingShaders;
    }

    size_t resourceBase = 0;
    if (!img.rvaToOffset(resourceRva, resourceBase)) return DllStatus::MissingShaders;
    if (!collectRcData(img, resourceBase, table)) return DllStatus::MissingShaders;
    return DllStatus::Ok;
}


bool isSpirvModule(const uint8_t* blob, uint32_t size) {
    if (!blob || size < kSpirvHeaderWords * sizeof(uint32_t)) return false;
    if (size % sizeof(uint32_t) != 0) return false;
    uint32_t magic = 0;
    memcpy(&magic, blob, sizeof(magic));
    return magic == kSpirvMagic;
}

uint32_t lookupDescriptorSet(const std::vector<uint32_t>& w, uint32_t targetId) {
    size_t off = kSpirvHeaderWords;
    while (off < w.size()) {
        const uint32_t length = w[off] >> kSpirvWordCountShift;
        const uint32_t opcode = w[off] & kSpirvOpcodeMask;
        if (length == 0 || off + length > w.size()) break;
        if (opcode == kSpirvOpFunction) break;
        if (opcode == kSpirvOpDecorate && length >= 4 &&
            w[off + 2] == kDecorationDescriptorSet && w[off + 1] == targetId) {
            return w[off + 3];
        }
        off += length;
    }
    return 0;
}

bool renumberBindingsSetOrder(std::vector<uint32_t>& w) {
    struct Slot { uint32_t set; uint32_t binding; size_t literalOffset; };
    std::vector<Slot> slots;

    size_t off = kSpirvHeaderWords;
    while (off < w.size()) {
        const uint32_t length = w[off] >> kSpirvWordCountShift;
        const uint32_t opcode = w[off] & kSpirvOpcodeMask;
        if (length == 0 || off + length > w.size()) return false;
        if (opcode == kSpirvOpFunction) break;
        if (opcode == kSpirvOpDecorate && length >= 4 && w[off + 2] == kDecorationBinding) {
            if (slots.size() >= 64) return false;
            slots.push_back(Slot{ lookupDescriptorSet(w, w[off + 1]),
                                  w[off + 3],
                                  off + kDecorationLiteralWord });
        }
        off += length;
    }
    if (slots.empty()) return true;

    std::sort(slots.begin(), slots.end(), [](const Slot& a, const Slot& b) {
        return a.set != b.set ? a.set < b.set : a.binding < b.binding;
    });
    for (size_t i = 0; i < slots.size(); i++) w[slots[i].literalOffset] = (uint32_t)i;
    return true;
}

bool prepareSpirv(std::vector<uint32_t>& outWords) {
    const size_t wordCount = outWords.size();
    if (wordCount < kSpirvHeaderWords || wordCount > kMaxSpirvWords ||
        outWords[0] != kSpirvMagic) return false;
    // Bound walking and require a compute entry point before passing the
    // imported resource to Vulkan. This is a format check, not a sandbox.
    if (outWords[1] < 0x10000 || outWords[1] > kSpirv16 || outWords[4] ||
        !outWords[3] || outWords[3] > kMaxSpirvWords) return false;
    bool main = false, function = false;
    for (size_t off = kSpirvHeaderWords; off < wordCount;) {
        uint32_t n = outWords[off] >> kSpirvWordCountShift;
        uint32_t op = outWords[off] & kSpirvOpcodeMask;
        if (!n || n > wordCount - off) return false;
        if (op == 15 && n >= 5 && outWords[off + 1] == 5 &&
            std::memcmp(&outWords[off + 3], "main", 5) == 0) main = true;
        if (op == kSpirvOpFunction && n == 5) function = true;
        off += n;
    }
    if (!main || !function || !renumberBindingsSetOrder(outWords)) return false;
    return true;
}

bool hasNativeVariant(const ResourceTable& t, uint32_t variantOffset) {
    for (uint32_t id : shaderIds()) {
        const uint32_t vid = id + variantOffset;
        if (vid >= kMaxResourceId) return false;
        if (!isSpirvModule(t.data[vid], t.size[vid])) return false;
    }
    return true;
}

uint32_t variantOffset(Variant v) {
    return v == Variant::SpirvFp16 ? kVariantFp16Offset : kVariantFp32Offset;
}

} // namespace

const std::vector<uint32_t>& shaderIds() {
    static const std::vector<uint32_t> ids = [] {
        std::vector<uint32_t> v;
        v.reserve(kShaderCount);
        v.push_back(kShaderMipmaps);
        v.push_back(kShaderGenerate);
        for (uint32_t id = kShaderChainFirst; id <= kShaderChainLast; id++) v.push_back(id);
        return v;
    }();
    return ids;
}

const std::vector<uint32_t>* ModuleSet::find(uint32_t id) const {
    for (const Module& m : modules) if (m.id == id) return &m.words;
    return nullptr;
}

bool ModuleSet::complete() const {
    if (modules.size() != kShaderCount) return false;
    for (uint32_t id : shaderIds()) if (!find(id)) return false;
    return true;
}

const char* statusName(DllStatus s) {
    switch (s) {
        case DllStatus::Ok:                    return "ok";
        case DllStatus::NotInstalled:          return "not installed";
        case DllStatus::NotPortableExecutable: return "not a PE file";
        case DllStatus::MissingShaders:        return "missing shaders";
        case DllStatus::TranslationFailed:     return "DXBC translation failed";
    }
    return "unknown";
}

const char* variantName(Variant v) {
    switch (v) {
        case Variant::SpirvFp16:      return "spirv-fp16";
        case Variant::SpirvFp32:      return "spirv-fp32";
        case Variant::DxbcTranslated: return "dxbc-translated";
        case Variant::None:           return "none";
    }
    return "none";
}

namespace {
// One in-memory entry per process. Compare actual input, never paths or mtimes:
// an import replaces the file atomically and the staged path differs from it.
std::mutex cacheMutex;
std::vector<std::vector<uint8_t>> cachedSource;
ModuleSet cachedSet;

// Descriptor order matches DXVK compute binding ranges (CBV, sampler, SRV, UAV)
// after renumberBindingsSetOrder. Reject changed passes before creating pipelines.
DxbcLayout expectedLayout(uint32_t id) {
    if (id == kShaderMipmaps) return {1, 1, 1, 7};
    if (id == kShaderGenerate) return {1, 2, 5, 1};
    constexpr DxbcLayout passes[] = {
        {1,2,5,3}, {1,2,6,1}, {0,1,3,2}, {0,1,2,2}, {0,1,2,2}, // 280
        {1,2,4,1}, {0,1,3,2}, {0,1,2,2}, {0,1,2,2}, {1,2,4,1},
        {0,1,1,1}, {0,1,1,1}, {0,1,1,2}, {0,1,2,2}, {0,1,1,1}, // 290
        {0,1,1,1}, {0,1,1,1}, {1,2,2,1}, {0,1,6,2}, {0,1,2,2},
        {0,1,2,2}, {0,1,2,2}, {1,1,2,6},
    };
    static_assert(sizeof(passes) / sizeof(*passes) + 2 == kShaderCount);
    return passes[id - kShaderChainFirst];
}

bool nativeSet(const ResourceTable& t, Variant variant, ModuleSet& out) {
    const auto offset = variantOffset(variant);
    if (!hasNativeVariant(t, offset)) return false;
    ModuleSet result;
    result.variant = variant;
    for (auto id : shaderIds()) {
        const auto index = id + offset;
        if (t.size[index] / 4 > kMaxSpirvWords) return false;
        Module m{id, std::vector<uint32_t>(t.size[index] / 4)};
        memcpy(m.words.data(), t.data[index], t.size[index]);
        if (!prepareSpirv(m.words)) return false;
        result.modules.push_back(std::move(m));
    }
    out = std::move(result);
    return true;
}

DllStatus buildSet(const ResourceTable& t, ModuleSet& out, bool fp16) {
    if ((fp16 && nativeSet(t, Variant::SpirvFp16, out)) ||
        nativeSet(t, Variant::SpirvFp32, out)) return DllStatus::Ok;

    std::lock_guard<std::mutex> lock(cacheMutex);
    bool hit = cachedSource.size() == shaderIds().size();
    size_t total = 0, i = 0;
    for (auto id : shaderIds()) {
        total += t.size[id];
        // The video dispatchers use fixed group counts. A shader with the right
        // descriptors but a different workgroup would leave part of the image unwritten.
        unsigned tile = id == kShaderMipmaps || id == kShaderChainLast ? 32 :
                        id == kShaderGenerate ? 16 : 8;
        if (total > 8 * 1024 * 1024 || !isComputeDxbc(t.data[id], t.size[id], tile))
            return DllStatus::MissingShaders;
        hit = hit && cachedSource[i].size() == t.size[id] &&
              !memcmp(cachedSource[i].data(), t.data[id], t.size[id]);
        ++i;
    }
    if (hit) {
        out = cachedSet;
        return DllStatus::Ok;
    }
    ModuleSet result;
    result.variant = Variant::DxbcTranslated;
    std::vector<std::vector<uint8_t>> source;
    for (auto id : shaderIds()) {
        Module m{id, {}};
        DxbcLayout layout{};
        if (!translateDxbc(t.data[id], t.size[id], m.words, &layout) ||
            layout != expectedLayout(id) || !prepareSpirv(m.words))
            return DllStatus::TranslationFailed;
        result.modules.push_back(std::move(m));
        source.emplace_back(t.data[id], t.data[id] + t.size[id]);
    }
    cachedSet = std::move(result);
    cachedSource = std::move(source);
    out = cachedSet;
    return DllStatus::Ok;
}
}

void clearTranslationCache() {
    std::lock_guard<std::mutex> lock(cacheMutex);
    cachedSource.clear();
    cachedSet = {};
}

DllStatus loadModules(const std::string& dllPath, ModuleSet& set, bool fp16) {
    set = {};
    PeImage img;
    if (!img.open(dllPath)) return DllStatus::NotInstalled;
    ResourceTable t{};
    const auto status = parseResources(img, t);
    return status == DllStatus::Ok ? buildSet(t, set, fp16) : status;
}

DllStatus loadFourth(const std::string& path, ModuleSet& out) {
    out = {};
    PeImage img;
    ResourceTable t{};
    if (!img.open(path)) return DllStatus::NotInstalled;
    const auto status = parseResources(img, t);
    if (status != DllStatus::Ok) return status;
    ModuleSet result;
    result.variant = Variant::DxbcTranslated;
    size_t total = 0;
    for (unsigned i = 0; i < fourthCount; ++i) {
        const auto& pass = fourthPasses[i];
        const unsigned id = 401 + i;
        total += t.size[id];
        if (total > 8 * 1024 * 1024 ||
            !isComputeDxbc(t.data[id], t.size[id], pass.x, pass.y))
            return DllStatus::MissingShaders;
        Module m{id, {}};
        DxbcLayout layout{};
        if (!translateDxbc(t.data[id], t.size[id], m.words, &layout) ||
            layout != pass.layout || !prepareSpirv(m.words))
            return DllStatus::TranslationFailed;
        result.modules.push_back(std::move(m));
    }
    out = std::move(result);
    return DllStatus::Ok;
}

unsigned inspectDll(const std::string& path) {
    PeImage img;
    ResourceTable t{};
    if (!img.open(path) || parseResources(img, t) != DllStatus::Ok) return 0;
    unsigned bits = 0;
    bool fourth = true;
    for (unsigned i = 401; i <= 432 && fourth; ++i)
        fourth = isComputeDxbc(t.data[i], t.size[i]);
    if (fourth) bits |= FourthGenerationCandidate;
    ModuleSet set;
    if (buildSet(t, set, true) == DllStatus::Ok) {
        bits |= Gpu;
        if (set.variant == Variant::DxbcTranslated) bits |= Translated;
    }
    // Tier 2 has its own mipmap and synthesis kernels. Its 23 passes can be
    // decoded even if the two GPU-only passes or the Vulkan compiler fail.
    lsfg_npu_model* model = nullptr;
    char reason[192] = {};
    if (!lsfg_npu_model_decode(img.data(), img.size(), LSFG_NPU_PARAMS_NEAREST,
                               &model, reason, sizeof(reason))) bits |= NpuCandidate;
    lsfg_npu_model_free(model);
    return bits;
}
}
