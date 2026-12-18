#include "fast/oot3d/pica_aot_shader_pack.h"
#include "fast/oot3d/pica_scanout_effects.h"
#include "fast/oot3d/builtin_pass_shaders.h"
#include "fast/renderer3ds/pica_surface_lighting_shader.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <limits>
#include <map>
#include <mutex>
#include <set>
#include <span>
#include <stdexcept>
#include <string>
#include <string_view>
#include <thread>
#include <tuple>
#include <vector>

#include <nlohmann/json.hpp>
#include <shaderc/shaderc.hpp>

namespace {

struct Options {
    std::vector<std::filesystem::path> Inventories;
    std::filesystem::path Pack;
    std::filesystem::path Manifest;
    std::filesystem::path MergedInventory;
    std::filesystem::path RendererCache;
    uint32_t Threads = 0;
};

void PrintUsage() {
    std::cerr
        << "usage: oot3d_native_pica_aot_compiler "
           "--inventory <file> [--inventory <file> ...] "
           "--pack <file> --manifest <file> "
           "[--merged-inventory <file>] [--threads <count>]\n"
        << "or: --prepare-renderer-cache <directory> --manifest <file>\n";
}

bool ParseOptions(int argc, char** argv, Options& options) {
    for (int index = 1; index < argc; ++index) {
        const std::string_view argument = argv[index];
        if (index + 1 >= argc)
            return false;
        const std::filesystem::path value = argv[++index];
        if (argument == "--inventory")
            options.Inventories.push_back(value);
        else if (argument == "--pack")
            options.Pack = value;
        else if (argument == "--manifest")
            options.Manifest = value;
        else if (argument == "--merged-inventory")
            options.MergedInventory = value;
        else if (argument == "--prepare-renderer-cache")
            options.RendererCache = value;
        else if (argument == "--threads") {
            try {
                options.Threads = static_cast<uint32_t>(std::stoul(value.string()));
            } catch (...) {
                return false;
            }
        } else
            return false;
    }
    if (!options.RendererCache.empty())
        return options.Inventories.empty() && options.Pack.empty() &&
               options.MergedInventory.empty() && !options.Manifest.empty();
    return !options.Inventories.empty() && !options.Pack.empty() &&
           !options.Manifest.empty();
}

nlohmann::json ReadJson(const std::filesystem::path& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input)
        throw std::runtime_error("could not open inventory: " +
                                 path.string());
    return nlohmann::json::parse(input);
}

uint64_t HashWords(std::span<const uint32_t> words) {
    constexpr uint64_t kOffset = 1469598103934665603ULL;
    constexpr uint64_t kPrime = 1099511628211ULL;
    uint64_t hash = kOffset;
    for (const uint32_t word : words) {
        for (uint32_t shift = 0; shift < 32U; shift += 8U)
            hash = (hash ^ static_cast<uint8_t>(word >> shift)) * kPrime;
    }
    return hash == 0U ? 1U : hash;
}

void CheckDefines(const Fast::Oot3d::PicaAotShaderDefines& defines) {
    using namespace Fast::Oot3d;
    if (defines.size() > kPicaAotMaxShaderDefines)
        throw std::runtime_error("shader has too many defines");
    size_t total = 4U;
    std::set<std::string_view> names;
    for (const auto& [name, value] : defines) {
        if (name.empty() || name.size() > 1024U || value.size() > 65536U ||
            name.find('\0') != std::string::npos ||
            value.find('\0') != std::string::npos ||
            !names.insert(name).second)
            throw std::runtime_error("shader define is invalid");
        total += 8U + name.size() + value.size();
        if (total > kPicaAotMaxShaderDefinesBytes)
            throw std::runtime_error("shader defines exceed size limit");
    }
}

Fast::Oot3d::PicaAotShaderDefines ParseInventoryDefines(
    const nlohmann::json& input, const std::filesystem::path& path) {
    using namespace Fast::Oot3d;
    PicaAotShaderDefines defines;
    const auto iterator = input.find("defines");
    if (iterator == input.end()) return defines;
    if (!iterator->is_array())
        throw std::runtime_error("shader defines are not an array: " + path.string());
    for (const auto& entry : *iterator) {
        if (!entry.is_object() || !entry.contains("name") ||
            !entry.contains("value") || !entry.at("name").is_string() ||
            !entry.at("value").is_string())
            throw std::runtime_error("shader define entry is invalid: " + path.string());
        defines.emplace_back(entry.at("name").get<std::string>(),
                             entry.at("value").get<std::string>());
    }
    try {
        CheckDefines(defines);
    } catch (const std::exception& exception) {
        throw std::runtime_error(std::string("inventory ") + exception.what() + ": " +
                                 path.string());
    }
    return defines;
}

nlohmann::json EncodeDefines(const Fast::Oot3d::PicaAotShaderDefines& defines) {
    nlohmann::json result = nlohmann::json::array();
    for (const auto& [name, value] : defines)
        result.push_back({{"name", name}, {"value", value}});
    return result;
}

Fast::Oot3d::PicaAotShaderStage AotStageFromSpirv(
    Fast::Renderer::SpirvStage stage) {
    switch (stage) {
        case Fast::Renderer::SpirvStage::Vertex:
            return Fast::Oot3d::PicaAotShaderStage::Vertex;
        case Fast::Renderer::SpirvStage::Fragment:
            return Fast::Oot3d::PicaAotShaderStage::Fragment;
        case Fast::Renderer::SpirvStage::Compute:
            return Fast::Oot3d::PicaAotShaderStage::Compute;
    }
    throw std::runtime_error("unsupported renderer shader stage");
}

std::vector<uint32_t> CompileShader(
    shaderc::Compiler& compiler, const std::string& source,
    Fast::Oot3d::PicaAotShaderStage stage, const std::string& sourceName,
    const Fast::Oot3d::PicaAotShaderDefines& defines, bool passShader) {
    shaderc::CompileOptions options;
    options.SetTargetEnvironment(
        shaderc_target_env_vulkan,
        passShader ? shaderc_env_version_vulkan_1_2
                   : shaderc_env_version_vulkan_1_1);
    options.SetOptimizationLevel(shaderc_optimization_level_performance);
    for (const auto& [name, value] : defines)
        options.AddMacroDefinition(name, value);
    shaderc_shader_kind kind = shaderc_fragment_shader;
    switch (stage) {
        case Fast::Oot3d::PicaAotShaderStage::Vertex:
            kind = shaderc_vertex_shader;
            break;
        case Fast::Oot3d::PicaAotShaderStage::Compute:
            kind = shaderc_compute_shader;
            break;
        case Fast::Oot3d::PicaAotShaderStage::Fragment:
        case Fast::Oot3d::PicaAotShaderStage::NriFragment:
            kind = shaderc_fragment_shader;
            break;
    }
    const auto result = compiler.CompileGlslToSpv(
        source, kind, sourceName.c_str(), "main", options);
    if (result.GetCompilationStatus() !=
        shaderc_compilation_status_success) {
        throw std::runtime_error("shaderc failed for " + sourceName +
                                 ": " + result.GetErrorMessage());
    }
    return {result.cbegin(), result.cend()};
}

void WriteJsonAtomically(const std::filesystem::path& path,
                         const nlohmann::json& value) {
    std::error_code error;
    if (!path.parent_path().empty())
        std::filesystem::create_directories(path.parent_path(), error);
    if (error)
        throw std::runtime_error("could not create manifest directory: " +
                                 error.message());
    const auto temporary = path.string() + ".tmp";
    {
        std::ofstream output(temporary,
                             std::ios::binary | std::ios::trunc);
        output << value.dump(2) << '\n';
        if (!output)
            throw std::runtime_error("could not write AOT manifest");
    }
    std::filesystem::remove(path, error);
    error.clear();
    std::filesystem::rename(temporary, path, error);
    if (error)
        throw std::runtime_error("could not publish AOT manifest: " +
                                 error.message());
}

} // namespace

int main(int argc, char** argv) {
    using namespace Fast::Oot3d;
    try {
        Options options;
        if (!ParseOptions(argc, argv, options)) {
            PrintUsage();
            return 2;
        }
        if (!options.RendererCache.empty()) {
            Fast::Renderer::CachedPassShaderCompiler compiler;
            compiler.Configure(options.RendererCache);
            if (!compiler.Enabled())
                throw std::runtime_error("renderer shader cache has no compiler identity");
            const auto shaders = BuildBuiltinPassShaders();
            for (const auto& shader : shaders)
                compiler.Resolve(shader.Source, shader.Stage, shader.Name, shader.Defines);
            const auto stats = compiler.Stats();
            WriteJsonAtomically(options.Manifest, {
                {"format", "triaevum_renderer_shader_preparation_v1"},
                {"modules", shaders.size()}, {"hits", stats.Hits}, {"compiled", stats.Compilations},
                {"compile_failed", stats.CompilationFailures}, {"writes", stats.Writes},
                {"write_failed", stats.WriteFailures}, {"compile_ms", stats.CompileNanoseconds / 1e6},
                {"cache_directory", std::filesystem::absolute(options.RendererCache).string()},
                {"game_booted", false}});
            if (stats.WriteFailures)
                throw std::runtime_error("renderer shader cache could not persist every module");
            return 0;
        }
        uint32_t schema = 0U;
        nlohmann::json inputs = nlohmann::json::array();
        using SourceKey =
            std::tuple<std::string, std::string, PicaAotShaderDefines>;
        std::map<SourceKey, std::string> uniqueSources;
        std::map<SourceKey, bool> rendererPassSources;
        for (const auto& inventoryPath : options.Inventories) {
            const auto inventory = ReadJson(inventoryPath);
            if (inventory.value("format", std::string{}) !=
                    "oot3d_pica_effective_shader_inventory_v1" ||
                !inventory.contains("shaders") ||
                !inventory.at("shaders").is_array()) {
                throw std::runtime_error(
                    "effective shader inventory format is invalid: " +
                    inventoryPath.string());
            }
            const uint32_t inventorySchema =
                inventory.value("descriptor_schema_version", 0U);
            if (inventorySchema == 0U) {
                throw std::runtime_error(
                    "effective shader inventory has no descriptor schema: " +
                    inventoryPath.string());
            }
            if (schema == 0U)
                schema = inventorySchema;
            else if (schema != inventorySchema)
                throw std::runtime_error(
                    "effective shader inventories use different descriptor schemas");

            for (const auto& input : inventory.at("shaders")) {
                if (!input.is_object() || !input.contains("stage") ||
                    !input.contains("source_id") ||
                    !input.contains("source") || !input.at("stage").is_string() ||
                    !input.at("source_id").is_string() ||
                    !input.at("source").is_string()) {
                    throw std::runtime_error(
                        "effective shader inventory entry is invalid: " +
                        inventoryPath.string());
                }
                const std::string stage = input.at("stage").get<std::string>();
                const std::string sourceId = input.at("source_id").get<std::string>();
                const std::string source = input.at("source").get<std::string>();
                const auto defines = ParseInventoryDefines(input, inventoryPath);
                const auto key = std::make_tuple(stage, sourceId, defines);
                const auto [found, inserted] =
                    uniqueSources.emplace(key, source);
                if (!inserted && found->second != source) {
                    throw std::runtime_error(
                        "shader source identity collision while merging inventories: " +
                        stage + ":" + sourceId);
                }
                if (inserted) {
                    nlohmann::json normalized = input;
                    normalized["defines"] = EncodeDefines(defines);
                    inputs.push_back(std::move(normalized));
                    rendererPassSources[key] = false;
                }
            }
        }
        if (inputs.empty() ||
            inputs.size() > std::numeric_limits<uint32_t>::max())
            throw std::runtime_error(
                "effective shader inventory merge is empty or too large");

        // Renderer-owned sources accompany every seed, without needing a game
        // capture. Explicit scanout diagnostic modes 0..7 cover the optional
        // TRIAEVUM_GUIDE_DIAGNOSTIC_VIEW runtime variants.
        std::vector<std::string> capturedVertexSources;
        for (const auto& input : inputs)
            if (input.at("stage").get<std::string>() == "vertex")
                capturedVertexSources.push_back(input.at("source").get<std::string>());
        const size_t capturedSources = inputs.size();
        const auto appendRendererSource = [&](PicaAotShaderStage stage,
                                              const std::string& source,
                                              const Fast::Renderer::ShaderDefines& defines) {
            const auto identity = IdentifyPicaAotShaderSource(source);
            const std::string stageName(PicaAotShaderStageName(stage));
            const auto sourceId = FormatPicaAotShaderId(identity.Id);
            PicaAotShaderDefines aotDefines(defines.begin(), defines.end());
            CheckDefines(aotDefines);
            const auto key = std::make_tuple(stageName, sourceId, aotDefines);
            const auto [found, inserted] = uniqueSources.emplace(key, source);
            if (!inserted && found->second != source)
                throw std::runtime_error("renderer shader source identity collision");
            rendererPassSources[key] = true;
            if (inserted)
                inputs.push_back({{"stage", stageName}, {"source_id", sourceId},
                    {"secondary_hash", FormatPicaAotShaderId(identity.SecondaryHash)},
                    {"source_size", identity.Size},
                    {"defines", EncodeDefines(aotDefines)}, {"source", source}});
        };
        appendRendererSource(PicaAotShaderStage::Vertex, BuildPicaScanoutVertexShader(), {});
        for (int mode = 0; mode <= 7; ++mode) {
            appendRendererSource(PicaAotShaderStage::Fragment,
                                 BuildPicaScanoutFragmentShader(false, mode), {});
            appendRendererSource(PicaAotShaderStage::Fragment,
                                 BuildPicaScanoutFragmentShader(true, mode), {});
        }
        appendRendererSource(PicaAotShaderStage::Fragment,
                             Fast::Renderer3ds::kPicaSurfaceLightingFragmentShader, {});
        for (const auto& vertexSource : capturedVertexSources) {
            const auto hooks =
                Fast::Renderer3ds::DerivePicaSurfaceLightingVertexHookLayout(vertexSource);
            if (!hooks.ValidFor(vertexSource)) continue;
            const auto variant =
                Fast::Renderer3ds::BuildPicaSurfaceLightingVertexShader(vertexSource, hooks);
            if (!variant.empty())
                appendRendererSource(PicaAotShaderStage::Vertex, variant, {});
        }
        for (const auto& shader : BuildBuiltinPassShaders()) {
            appendRendererSource(AotStageFromSpirv(shader.Stage), shader.Source,
                                 shader.Defines);
        }
        const size_t rendererSourcesAdded = inputs.size() - capturedSources;

        const auto definesKey = [](const nlohmann::json& entry) {
            return entry.contains("defines")
                       ? entry.at("defines").dump()
                       : std::string{};
        };
        std::sort(inputs.begin(), inputs.end(),
                  [&](const nlohmann::json& left, const nlohmann::json& right) {
            return std::make_tuple(left.at("stage").get<std::string>(),
                                   left.at("source_id").get<std::string>(),
                                   definesKey(left)) <
                   std::make_tuple(right.at("stage").get<std::string>(),
                                   right.at("source_id").get<std::string>(),
                                   definesKey(right));
        });
        if (!options.MergedInventory.empty()) {
            const nlohmann::json merged = {
                {"format", "oot3d_pica_effective_shader_inventory_v1"},
                {"descriptor_schema_version", schema},
                {"shader_count", inputs.size()},
                {"shaders", inputs},
            };
            WriteJsonAtomically(options.MergedInventory, merged);
        }

        PicaAotShaderPack existingPack;
        bool hasCache = false;
        std::string existingError;
        if (std::filesystem::exists(options.Pack)) {
            if (existingPack.Load(options.Pack, &existingError) &&
                existingPack.DescriptorSchemaVersion() == schema) {
                hasCache = true;
            }
        }

        struct ShaderTask {
            PicaAotShaderStage Stage = PicaAotShaderStage::Vertex;
            std::string StageName;
            std::string Source;
            std::string SourceName;
            PicaAotShaderSourceIdentity Identity;
            PicaAotShaderDefines Defines;
            bool PassShader = false;
            std::vector<uint32_t> Spirv;
            bool FromCache = false;
        };

        std::vector<ShaderTask> tasks(inputs.size());
        size_t cachedCount = 0;
        std::vector<size_t> compilationIndices;
        compilationIndices.reserve(inputs.size());

        for (size_t i = 0; i < inputs.size(); ++i) {
            const auto& input = inputs[i];
            auto& task = tasks[i];
            task.StageName = input.at("stage").get<std::string>();
            if (!ParsePicaAotShaderStage(task.StageName, task.Stage))
                throw std::runtime_error("unknown shader stage: " +
                                         task.StageName);
            task.Source = input.at("source").get<std::string>();
            task.Defines = ParseInventoryDefines(input, "<merged>");
            task.Identity = IdentifyPicaAotShaderSource(task.Source);
            if (input.value("source_id", std::string{}) !=
                    FormatPicaAotShaderId(task.Identity.Id) ||
                input.value("secondary_hash", std::string{}) !=
                    FormatPicaAotShaderId(task.Identity.SecondaryHash) ||
                input.value("source_size", uint64_t{0}) != task.Identity.Size) {
                throw std::runtime_error(
                    "shader source identity does not match inventory");
            }
            const SourceKey key{task.StageName,
                                FormatPicaAotShaderId(task.Identity.Id),
                                task.Defines};
            task.PassShader = rendererPassSources[key];
            const auto extension =
                task.Stage == PicaAotShaderStage::Vertex ? ".vert" :
                task.Stage == PicaAotShaderStage::Compute ? ".comp" : ".frag";
            task.SourceName =
                "pica_" + task.StageName + "_" +
                FormatPicaAotShaderId(task.Identity.Id) + extension;

            if (hasCache) {
                const auto cachedSpirv = existingPack.Find(
                    task.Stage, task.Identity, task.Defines);
                if (!cachedSpirv.empty()) {
                    task.Spirv.assign(cachedSpirv.begin(), cachedSpirv.end());
                    task.FromCache = true;
                    ++cachedCount;
                    continue;
                }
            }
            compilationIndices.push_back(i);
        }

        const auto compileStart = std::chrono::steady_clock::now();
        const uint32_t hardwareThreads = std::max(1u, std::thread::hardware_concurrency());
        const uint32_t threadCount = options.Threads > 0
            ? options.Threads
            : std::min(hardwareThreads,
                       static_cast<uint32_t>(compilationIndices.empty() ? 1u : compilationIndices.size()));

        if (!compilationIndices.empty()) {
            std::atomic<size_t> nextJob{0};
            std::atomic<bool> compilationFailed{false};
            std::string firstError;
            std::mutex errorMutex;

            auto worker = [&]() {
                shaderc::Compiler compiler;
                while (true) {
                    if (compilationFailed.load(std::memory_order_relaxed))
                        break;
                    const size_t job = nextJob.fetch_add(1, std::memory_order_relaxed);
                    if (job >= compilationIndices.size())
                        break;
                    const size_t taskIndex = compilationIndices[job];
                    auto& task = tasks[taskIndex];
                    try {
                        task.Spirv = CompileShader(compiler, task.Source,
                                                   task.Stage, task.SourceName,
                                                   task.Defines,
                                                   task.PassShader);
                    } catch (const std::exception& exception) {
                        std::lock_guard<std::mutex> lock(errorMutex);
                        if (!compilationFailed.load(std::memory_order_relaxed)) {
                            compilationFailed.store(true, std::memory_order_relaxed);
                            firstError = exception.what();
                        }
                        break;
                    }
                }
            };

            if (threadCount <= 1 || compilationIndices.size() <= 1) {
                worker();
            } else {
                std::vector<std::thread> workers;
                workers.reserve(threadCount);
                for (uint32_t t = 0; t < threadCount; ++t)
                    workers.emplace_back(worker);
                for (auto& workerThread : workers) {
                    if (workerThread.joinable())
                        workerThread.join();
                }
            }

            if (compilationFailed.load(std::memory_order_relaxed))
                throw std::runtime_error(firstError);
        }
        const auto compileEnd = std::chrono::steady_clock::now();
        const auto compileMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            compileEnd - compileStart).count();

        std::vector<PicaAotShaderBinary> binaries;
        binaries.reserve(tasks.size());
        nlohmann::json manifestEntries = nlohmann::json::array();
        for (auto& task : tasks) {
            const uint64_t spirvHash = HashWords(task.Spirv);
            manifestEntries.push_back({
                {"stage", task.StageName},
                {"source_id", FormatPicaAotShaderId(task.Identity.Id)},
                {"secondary_hash",
                 FormatPicaAotShaderId(task.Identity.SecondaryHash)},
                {"source_size", task.Identity.Size},
                {"defines", EncodeDefines(task.Defines)},
                {"compile_profile", task.PassShader ? "vulkan1.2/performance"
                                                    : "vulkan1.1/performance"},
                {"spirv_words", task.Spirv.size()},
                {"spirv_hash", FormatPicaAotShaderId(spirvHash)},
            });
            binaries.push_back({task.Stage, task.Identity,
                                std::move(task.Spirv), std::move(task.Defines)});
        }

        std::string error;
        if (!WritePicaAotShaderPack(options.Pack, schema, binaries,
                                    &error)) {
            throw std::runtime_error(error);
        }
        PicaAotShaderPack verification;
        if (!verification.Load(options.Pack, &error) ||
            verification.EntryCount() != binaries.size() ||
            verification.DescriptorSchemaVersion() != schema) {
            throw std::runtime_error(
                "published AOT shader pack failed verification: " + error);
        }
        for (const auto& binary : binaries) {
            const auto found = verification.Find(binary.Stage,
                                                 binary.Source,
                                                 binary.Defines);
            if (found.size() != binary.Spirv.size() ||
                !std::equal(found.begin(), found.end(),
                            binary.Spirv.begin())) {
                throw std::runtime_error(
                    "published AOT shader binary failed round-trip");
            }
        }

        nlohmann::json inventoryPaths = nlohmann::json::array();
        for (const auto& inventoryPath : options.Inventories)
            inventoryPaths.push_back(inventoryPath.string());
        const nlohmann::json manifest = {
            {"format", "oot3d_pica_aot_shader_pack_manifest_v1"},
            {"pack_format_version", kPicaAotShaderPackVersion},
            {"descriptor_schema_version", schema},
            {"inventories", std::move(inventoryPaths)},
            {"merged_inventory",
             options.MergedInventory.empty()
                 ? nlohmann::json(nullptr)
                 : nlohmann::json(options.MergedInventory.string())},
            {"pack", options.Pack.string()},
            {"shader_count", binaries.size()},
            {"renderer_sources_added", rendererSourcesAdded},
            {"shaders", std::move(manifestEntries)},
        };
        WriteJsonAtomically(options.Manifest, manifest);
        std::cout << "PICA AOT shader pack: " << binaries.size()
                  << " modules (" << cachedCount << " cached, "
                  << compilationIndices.size() << " compiled in "
                  << compileMs << "ms across " << threadCount << " threads), schema "
                  << schema << ", " << options.Pack.string() << '\n';
        return 0;
    } catch (const std::exception& exception) {
        std::cerr << "oot3d_native_pica_aot_compiler: "
                  << exception.what() << '\n';
        return 1;
    }
}
