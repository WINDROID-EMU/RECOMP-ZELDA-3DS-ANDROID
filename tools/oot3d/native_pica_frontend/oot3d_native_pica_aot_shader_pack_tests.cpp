#include "fast/oot3d/pica_aot_shader_pack.h"
#include "fast/renderer3ds/pica_surface_lighting_shader.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

namespace {

void Require(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "oot3d_native_pica_aot_shader_pack_tests: "
                  << message << '\n';
        std::exit(1);
    }
}

void RequireSuccess(bool condition, const std::string& error) {
    Require(condition, error.c_str());
}

std::vector<uint8_t> ReadFile(const std::filesystem::path& path) {
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    Require(static_cast<bool>(input), "could not open test fixture");
    const auto size = input.tellg();
    input.seekg(0);
    std::vector<uint8_t> bytes(static_cast<size_t>(size));
    input.read(reinterpret_cast<char*>(bytes.data()), size);
    return bytes;
}

void WriteFile(const std::filesystem::path& path,
               const std::vector<uint8_t>& bytes) {
    std::ofstream output(path, std::ios::binary | std::ios::trunc);
    output.write(reinterpret_cast<const char*>(bytes.data()),
                 static_cast<std::streamsize>(bytes.size()));
    output.close();
    Require(static_cast<bool>(output), "could not write test fixture");
}

} // namespace

int main() {
    try {
    using namespace Fast::Oot3d;
    const auto suffix = std::to_string(
        std::chrono::steady_clock::now().time_since_epoch().count());
    const auto directory = std::filesystem::temp_directory_path() /
                           ("oot3d-pica-aot-tests-" + suffix);
    const auto packPath = directory / "test.o3ps";
    const auto corruptPath = directory / "corrupt.o3ps";
    const auto oldVersionPath = directory / "v1.o3ps";
    const auto inventoryPath = directory / "inventory.json";
    std::filesystem::create_directories(directory);

    const std::string vertexSource = "#version 450\nvoid main(){}\n";
    const std::string fragmentSource =
        "#version 450\nlayout(location=0) out vec4 c;"
        "void main(){c=vec4(1);}\n";
    const std::string computeSource =
        "#version 450\nlayout(local_size_x=1) in;"
        "void main(){}\n";
    const std::vector<uint32_t> vertexSpirv{
        0x07230203U, 0x00010000U, 0U, 1U, 0U};
    const std::vector<uint32_t> fragmentSpirv{
        0x07230203U, 0x00010000U, 0U, 2U, 0U};
    const std::vector<uint32_t> grass0Spirv{
        0x07230203U, 0x00010000U, 0U, 3U, 0U};
    const std::vector<uint32_t> grass1Spirv{
        0x07230203U, 0x00010000U, 0U, 4U, 0U};
    const std::vector<uint32_t> computeSpirv{
        0x07230203U, 0x00010000U, 0U, 5U, 0U};
    const PicaAotShaderDefines grass0{{"GRASS_AUXILIARY_OUTPUTS", "0"}};
    const PicaAotShaderDefines grass1{{"GRASS_AUXILIARY_OUTPUTS", "1"}};
    const PicaAotShaderDefines orderedA{{"FIRST", "1"}, {"SECOND", "2"}};
    const PicaAotShaderDefines orderedB{{"SECOND", "2"}, {"FIRST", "1"}};

    const std::vector<PicaAotShaderBinary> shaders{
        {PicaAotShaderStage::Vertex,
         IdentifyPicaAotShaderSource(vertexSource), vertexSpirv, {}},
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), fragmentSpirv, {}},
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), grass0Spirv, grass0},
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), grass1Spirv, grass1},
        {PicaAotShaderStage::Compute,
         IdentifyPicaAotShaderSource(computeSource), computeSpirv, orderedA},
    };
    std::string error;
    RequireSuccess(WritePicaAotShaderPack(packPath, 2U, shaders, &error),
                   error);

    PicaAotShaderPack pack;
    RequireSuccess(pack.Load(packPath, &error), error);
    Require(pack.Loaded() && pack.EntryCount() == 5U &&
                pack.DescriptorSchemaVersion() == 2U,
            "loaded pack metadata or entry count is wrong");
    const auto vertex =
        pack.Find(PicaAotShaderStage::Vertex, vertexSource);
    Require(std::vector<uint32_t>(vertex.begin(), vertex.end()) ==
                vertexSpirv,
            "vertex SPIR-V did not survive the pack round trip");
    const auto plainFragment =
        pack.Find(PicaAotShaderStage::Fragment, fragmentSource);
    Require(std::vector<uint32_t>(plainFragment.begin(),
                                  plainFragment.end()) == fragmentSpirv,
            "fragment SPIR-V without defines did not survive");
    const auto grass0Found =
        pack.Find(PicaAotShaderStage::Fragment, fragmentSource, grass0);
    Require(std::vector<uint32_t>(grass0Found.begin(), grass0Found.end()) ==
                grass0Spirv,
            "fragment variant 0 did not survive");
    const auto grass1Found =
        pack.Find(PicaAotShaderStage::Fragment, fragmentSource, grass1);
    Require(std::vector<uint32_t>(grass1Found.begin(), grass1Found.end()) ==
                grass1Spirv,
            "fragment variant 1 did not survive");
    const auto identity = IdentifyPicaAotShaderSource(fragmentSource);
    const auto grass1Identity =
        pack.Find(PicaAotShaderStage::Fragment, identity, grass1);
    Require(std::vector<uint32_t>(grass1Identity.begin(),
                                  grass1Identity.end()) == grass1Spirv,
            "defines-specific identity lookup failed");
    Require(pack.Find(PicaAotShaderStage::Fragment, fragmentSource,
                      {{"GRASS_AUXILIARY_OUTPUTS", "2"}})
                .empty(),
            "lookup accepted a different define value");
    Require(pack.Find(PicaAotShaderStage::Vertex, vertexSource, grass0)
                .empty(),
            "lookup accepted defines for a module compiled without them");
    Require(pack.Find(PicaAotShaderStage::Fragment, vertexSource).empty(),
            "stage-specific lookup accepted the wrong stage");
    Require(pack.Find(PicaAotShaderStage::Vertex, "different").empty(),
            "source-specific lookup accepted the wrong source");
    const auto computeFound =
        pack.Find(PicaAotShaderStage::Compute, computeSource, orderedA);
    Require(std::vector<uint32_t>(computeFound.begin(), computeFound.end()) ==
                computeSpirv,
            "compute module did not survive the pack round trip");
    Require(pack.Find(PicaAotShaderStage::Compute, computeSource, orderedB)
                .empty(),
            "define order was not part of the variant key");
    PicaAotShaderStage parsedStage{};
    Require(ParsePicaAotShaderStage("compute", parsedStage) &&
                parsedStage == PicaAotShaderStage::Compute &&
                PicaAotShaderStageName(parsedStage) == "compute",
            "compute stage name parsing failed");

    // The same source with a different define order remains a distinct
    // variant when both are present.
    const PicaAotShaderDefines orderedC{{"FIRST", "1"}, {"SECOND", "3"}};
    const PicaAotShaderBinary orderedBinary{
        PicaAotShaderStage::Compute,
        IdentifyPicaAotShaderSource(computeSource), computeSpirv, orderedC};
    std::vector<PicaAotShaderBinary> orderedPack = shaders;
    orderedPack.push_back(orderedBinary);
    RequireSuccess(WritePicaAotShaderPack(packPath, 2U, orderedPack, &error),
                   error);
    RequireSuccess(pack.Load(packPath, &error), error);
    Require(!pack.Find(PicaAotShaderStage::Compute, computeSource, orderedC)
                 .empty() &&
                !pack.Find(PicaAotShaderStage::Compute, computeSource,
                           orderedA)
                     .empty(),
            "multiple define variants of one source were not preserved");

    // Invalid inputs are rejected without publishing a pack.
    auto duplicateDefines = shaders;
    duplicateDefines.push_back(
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), grass0Spirv, grass0});
    Require(!WritePicaAotShaderPack(corruptPath, 2U, duplicateDefines,
                                    &error),
            "duplicate variant key was accepted");
    auto invalidDefines = shaders;
    invalidDefines.push_back(
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), grass0Spirv,
         {{"", "1"}}});
    Require(!WritePicaAotShaderPack(corruptPath, 2U, invalidDefines,
                                    &error),
            "empty define name was accepted");
    auto duplicateNames = shaders;
    duplicateNames.push_back(
        {PicaAotShaderStage::Fragment,
         IdentifyPicaAotShaderSource(fragmentSource), grass0Spirv,
         {{"A", "1"}, {"A", "2"}}});
    Require(!WritePicaAotShaderPack(corruptPath, 2U, duplicateNames, &error),
            "duplicate define name was accepted");

    // Corruption anywhere in the defines blob or binary must be rejected.
    PicaAotShaderPack verifier;
    const auto publishedPack = ReadFile(packPath);
    RequireSuccess(verifier.Load(packPath, &error), error);
    const std::string marker = "GRASS_AUXILIARY_OUTPUTS";
    auto modified = publishedPack;
    const auto foundMarker = std::search(modified.begin(), modified.end(),
                                         marker.begin(), marker.end());
    Require(foundMarker != modified.end(), "defines marker missing from pack");
    *foundMarker ^= 0x01U;
    WriteFile(corruptPath, modified);
    Require(!verifier.Load(corruptPath, &error),
            "defines corruption was not detected");
    modified = publishedPack;
    modified.back() ^= 0x5aU;
    WriteFile(corruptPath, modified);
    Require(!verifier.Load(corruptPath, &error),
            "binary corruption was not detected");
    modified = publishedPack;
    modified[8] = 1U;
    modified[9] = modified[10] = modified[11] = 0U;
    WriteFile(oldVersionPath, modified);
    Require(!verifier.Load(oldVersionPath, &error),
            "legacy pack version was not rejected");

    {
        using namespace Fast::Renderer3ds;
        const std::string canonicalVertex =
            "#version 450\nvoid main() {\n    gl_Position = vec4(0.0);\n}\n";
        const auto hooks =
            DerivePicaSurfaceLightingVertexHookLayout(canonicalVertex);
        Require(hooks.ValidFor(canonicalVertex),
                "derived surface lighting vertex hooks are invalid");
        const auto surfaceLighting =
            BuildPicaSurfaceLightingVertexShader(canonicalVertex, hooks);
        Require(!surfaceLighting.empty() &&
                    surfaceLighting.find("surface_atlas") !=
                        std::string::npos,
                "surface lighting vertex variant was not generated");
        Require(!DerivePicaSurfaceLightingVertexHookLayout("no main here")
                     .Valid(),
                "invalid vertex source derived hooks");
        const std::vector<uint32_t> lightingSpirv{
            0x07230203U, 0x00010000U, 0U, 6U, 0U};
        std::vector<PicaAotShaderBinary> dynamicShaders = shaders;
        dynamicShaders.push_back({PicaAotShaderStage::Vertex,
                                  IdentifyPicaAotShaderSource(surfaceLighting),
                                  lightingSpirv, {}});
        RequireSuccess(
            WritePicaAotShaderPack(packPath, 2U, dynamicShaders, &error),
            error);
        RequireSuccess(pack.Load(packPath, &error), error);
        const auto lightingFound =
            pack.Find(PicaAotShaderStage::Vertex, surfaceLighting);
        Require(std::vector<uint32_t>(lightingFound.begin(),
                                      lightingFound.end()) == lightingSpirv,
                "surface lighting variant did not survive pack round trip");
    }

    PicaEffectiveShaderInventory inventory;
    RequireSuccess(inventory.Configure(inventoryPath, &error), error);
    inventory.Observe(PicaAotShaderStage::Vertex, vertexSource,
                      2U, 0x1234U, 0x5678U, 9U);
    inventory.Observe(PicaAotShaderStage::Vertex, vertexSource,
                      2U, 0x1234U, 0x5678U, 9U);
    inventory.Observe(PicaAotShaderStage::Fragment, fragmentSource,
                      2U, 0x2234U, 0x6678U, 9U, grass0);
    inventory.Observe(PicaAotShaderStage::Fragment, fragmentSource,
                      2U, 0x3234U, 0x7678U, 9U, grass1);
    RequireSuccess(inventory.EntryCount() == 3U &&
                       inventory.Finish(&error),
                   error);
    std::ifstream inventoryInput(inventoryPath);
    const auto inventoryJson = nlohmann::json::parse(inventoryInput);
    inventoryInput.close();
    Require(inventoryJson.at("descriptor_schema_version") == 2U &&
                inventoryJson.at("shader_count") == 3U,
            "effective shader inventory count or schema is wrong");
    size_t variantEntries = 0;
    for (const auto& shader : inventoryJson.at("shaders")) {
        if (shader.at("stage") == "fragment") {
            ++variantEntries;
            Require(shader.at("defines").is_array() &&
                        shader.at("defines").size() == 1U &&
                        shader.at("defines").at(0).at("name") ==
                            "GRASS_AUXILIARY_OUTPUTS",
                    "inventory define metadata is missing");
        }
    }
    Require(variantEntries == 2U,
            "inventory did not keep define variants separate");

    std::filesystem::remove_all(directory);
    std::cout << "oot3d_native_pica_aot_shader_pack_tests: ok\n";
    return 0;
    } catch (const std::exception& exception) {
        std::cerr << "oot3d_native_pica_aot_shader_pack_tests: exception: "
                  << exception.what() << '\n';
        return 1;
    }
}
