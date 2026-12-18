#pragma once
#include "fast/renderer/spirv_cache.h"
#include <map>
#include <utility>

namespace Fast::Oot3d { class PicaAotShaderPack; }

namespace Fast::Renderer {
// Hashes the loaded compiler and its shader-tool dependencies once per process.
// Empty means provenance was unavailable: compile normally, without disk reuse.
const std::string& ShadercCompilerContract();
std::vector<uint32_t> CompileShadercSpirv(std::string_view source, SpirvStage stage, const char* name);

using ShaderDefines = std::vector<std::pair<std::string, std::string>>;

// Explicit render-context owner; the same service prepares fixed pass shaders
// in Forge. Vulkan 1.2, performance/main, with exact ordered macro identity.
class CachedPassShaderCompiler {
  public:
    void Configure(std::filesystem::path directory);
    // Optional offline AOT corpus. Checked before the persistent SPIR-V cache
    // and shaderc; owned by the renderer for the lifetime of this compiler.
    void SetAotShaderPack(const Oot3d::PicaAotShaderPack* pack);
    std::vector<uint32_t> Resolve(std::string_view source, SpirvStage stage,
                                  const char* name, const ShaderDefines& defines = {});
    SpirvCacheStats Stats() const;
    bool Enabled() const;
  private:
    std::filesystem::path mDirectory;
    std::map<std::string, SpirvCache> mVariants;
    const Oot3d::PicaAotShaderPack* mAotShaderPack = nullptr;
    uint64_t mAotHits = 0;
    uint64_t mAotMisses = 0;
    uint64_t mAotFallbacks = 0;
};
}
