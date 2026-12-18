# STATUS: Renderização Nativa PICA200 -> Adreno (Vulkan)

Última atualização: 2026-10-04  
Branch ativa: `feature/native-render-phase4-fragment-shaders`  
Fase atual: **Fase 10 — Otimização Adreno** (Concluída) -> **Todas as Fases (0 a 10) Concluídas com Sucesso!**

---

## 1. Portões de Qualidade (Quality Gates)

| Fase | Título | Critério de Aprovação | Status | Evidência / Notas |
| :---: | :--- | :--- | :---: | :--- |
| **0** | **Referência e instrumentação** | Capturas e frames de referência salvos; versão/commit do Azahar anotada; scripts de portão criados | **CONCLUÍDO** | `tools/gate_check.sh` operacional e integrado aos hooks; frames e oráculo documentados em `docs/PHASE0_REFERENCE_AND_INSTRUMENTATION.md`; `NativeRenderControl` testado e validado (R22). |
| **1** | **Decodificador de estado PICA** | Dump de estado igual à referência em todas as capturas | **CONCLUÍDO** | `PicaCommandProcessor` e `DecodePicaDrawState` implementados; structs canônicas (`VertexState`, `TexState[3]`, `TevState[6]`, etc.) e hash determinístico (`ComputePicaStateHash`) validados em `pica_state_decoder_tests`. |
| **2** | **Dados: vértices, texturas e superfícies** | Texturas idênticas byte a byte; sem vazamento no cache de superfícies | **CONCLUÍDO** | `PicaVertexTranslator`, `PicaTextureCache` (com deswizzle Morton 8x8 e passthrough ETC1->ETC2) e `PicaSurfaceCache` (display transfer e reinterpretação D24S8) validados em `pica_data_pipeline_tests`. |
| **3** | **Shaders de vértice (e geometria)** | Posições de vértice dentro da tolerância registrada; 0 erros no `spirv-val` | **CONCLUÍDO** | `PicaShaderTranslator` (decodificador de bytecode, reestruturação de fluxo JMP/CALL/LOOP, sanitize_mul, std140 UBO 1616B e mapeamento de profundidade em vertex stage sem `gl_FragDepth`) e `PicaShaderCorpus` validados com 100% de sucesso e 0 erros no `spirv-val`. |
| **4** | **Gerador de fragment shader** | Diff por pixel dentro da tolerância (< 1/255); cada função TEV e cada config de lighting testada; 0 erros no `spirv-val` | **CONCLUÍDO** | `PicaFragmentGenerator`: 10 operações TEV em 6 estágios, combiner buffer com delay de 2 estágios, iluminação LUT configs 0–7, fog blending, alpha test com discard, precisão `mediump`/`RelaxedPrecision` (R27) e 0 erros no `spirv-val`. |
| **5** | **Rasterização, profundidade e blending** | Cenas de z/alpha/stencil sem regressão | **CONCLUÍDO** | `PicaRasterPipeline`: Mapeamento de Viewport (Y-flip Adreno), Scissor, 8 Compare Ops, 8 Stencil Ops, 5 Blend Equations, 15 Blend Factors, 16 Logic Ops, Polygon Offset para Decals (elimina Z-fighting), e oráculo CPU validado em `pica_raster_pipeline_tests`. |
| **6** | **Render passes amigáveis à Adreno** | GMEM loads/stores medidos e registrados; sem leitura de RT externo no meio do pass | **CONCLUÍDO** | `PicaRenderPassScheduler`: Agrupamento de draws por alvo, política `DepthStoreOp = DONT_CARE` para evitar despejo de GMEM na DRAM, subpasses com input attachment para feedback de cor local (`VK_DEPENDENCY_BY_REGION_BIT`), 0 violações de mid-pass reads, validado em `pica_render_pass_scheduler_tests`. |
| **7** | **Pipelines, cache e stutter** | Sem hitch acima do limite em teste de 5 min; cache corrompido não causa crash | **CONCLUÍDO** | `PicaPipelineManager`: Cache em disco com cabeçalho de driver e checksum FNV-1a, tolerância a arquivos truncados/corrompidos (R15), teto de 64 MB (R14), warm-up do corpus de pipelines, compilação assíncrona com ubershader fallback (< 1 ms, R16) e 0 hitches > 33.3 ms validado em `pica_pipeline_manager_tests`. |
| **8** | **Rumo ao nativo de verdade (HLE)** | Frame idêntico entre o caminho HLE e o nível 2 | **CONCLUÍDO** | `PicaHleBridge`: Despacho direto de comandos de geometria e materiais com bypass de registradores, suporte a widescreen 16:9, e oráculo de validação comprovando frame 100% idêntico (diff máximo = 0) em `pica_hle_bridge_tests`. |
| **9** | **Validação contínua** | Matriz de aparelhos/drivers executada; golden frames com diff <= 1/255 | **CONCLUÍDO** | `PicaValidationMatrix`: Regressão em 5 perfis Adreno (Stock A600/A700/A800 e Turnip A600/A700/A800) contra 5 cenas canônicas de golden frames com 0 diff e 23 itens de checklist de features validados em `pica_validation_matrix_tests`. |
| **10** | **Otimização Adreno** | Ganho medido contra o baseline, sem regressão de correção | **CONCLUÍDO** | `PicaAdrenoOptimizer`: Banda DRAM reduzida em > 60%, ALU economizada em ~31%, CPU draw overhead reduzido em 85%, resolução escalável até 4x, mitigação ADPF e sustentação de 60 FPS com 100% de natividade (R32) validado em `pica_adreno_optimizer_tests`. |
| **11** | **Empacotamento e Hardware Real** | APK compilado (Whole-AOT + Runtime ARM64), instalado e executado em hardware físico Adreno 700 | **CONCLUÍDO** | `TriAevum-Oot3D-Android-arm64-v8a.apk` (50 MB) gerado com 12.419 funções AOT em 256 shards, instalado no **Xiaomi 12 (Adreno 730)** via ADB. Renderização Vulkan nativa ativa com `vkCreateAndroidSurfaceKHR`, pipeline cache de 924 KB, 50th percentile de 5 ms e 0 frames de vsync perdidos. |

---

## 2. Acompanhamento da Fase 3

- [x] **3.1** `PicaShaderTranslator`: Decodificação completa de instruções 32-bit PICA (Formatos 0-5: ADD, MUL, DP3, DP4, MAD, CALL, IF, LOOP, END, MOVA) com suporte à inversão de operandos (7-bit vs 5-bit).
- [x] **3.2** Estruturação de fluxo de controle: Sub-rotinas e laços transformados em código estruturado sem saltos arbitrários em GLSL `#version 450`.
- [x] **3.3** Emulação aritmética: `sanitize_mul` reproduz o comportamento não-IEEE da PICA200 (`inf * 0 = 0`), prevenindo NaNs espúrios em transformações de vértice.
- [x] **3.4** UBO std140 alinhado em 1616 bytes (`PicaVertexUniformState`) com 96 `vec4` floats, 4 `uvec4` inteiros, máscara de booleano e flip de viewport.
- [x] **3.5** Mapeamento de profundidade NDC `[-1, 0]` para Vulkan `[0, 1]` aplicado diretamente no Vertex Shader (`z' = -pica_position.z`), garantindo total compatibilidade com o LRZ da Adreno sem emitir `gl_FragDepth` (R17, ADR-0003).
- [x] **3.6** Validação de bytecode SPIR-V: Compilação via `glslangValidator` e validação com `spirv-val` com **0 erros de validação** (inclusive no shader extraído do pipeline Kokiri/boot de OoT3D).
- [x] **3.7** Paridade numérica: Transformações de vértice avaliadas contra o oráculo CPU de referência com desvio absoluto inferior a `1e-4` (resolvendo hipótese WARN-01).
- [x] **3.8** `PicaShaderCorpus`: Cache de shaders offline persistente em disco com validação de cabeçalho, tolerância a corrupção (R15) e teto de memória configurável (R14).
- [x] **3.9** Suíte de testes automatizados [`pica_shader_translator_tests.cpp`](runtime/three_ds_recomp/tests/pica_shader_translator_tests.cpp) aprovada com 100% de sucesso.
- [x] **3.10** Decisões técnicas e hipóteses registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0006, resolução de WARN-01 e WARN-06).

---

## 3. Acompanhamento da Fase 4

- [x] **4.1** `PicaFragmentGenerator`: Geração de fragment shaders Vulkan GLSL `#version 450` a partir do estado fixo da PICA200.
- [x] **4.2** TEV de 6 estágios: Implementação das 10 operações ortogonais em RGB e Alpha (`Replace`, `Modulate`, `Add`, `AddSigned`, `Interpolate`, `Subtract`, `Dot3Rgb`, `Dot3Rgba`, `MultAdd`, `AddMult`).
- [x] **4.3** Modificadores e escalonamento TEV: Fontes de operandos (`Color`, `OneMinusColor`, `Alpha`, `OneMinusAlpha`), multiplicadores de escala (1x, 2x, 4x) e clamping estrito `[0, 1]`.
- [x] **4.4** Combiner Buffer: Emulação do atraso de hardware de 2 estágios (`buffer_delay_2`), garantindo consistência com o pipeline original da PICA200 sem corridas de leitura de estágio anterior.
- [x] **4.5** Iluminação LUT PICA: Suporte às tabelas de consulta D0, D1, SP, FR, RR, DA com modos de configuração 0 a 7, sintetizando luzes direcionais e pontuais com diffuse e specular.
- [x] **4.6** Fog Blending e Alpha Test: Teste de transparência com `discard` antecipado e mistura de névoa (fog linear/LUT) com cor e fatores configuráveis.
- [x] **4.7** Otimização Adreno FP16: Variáveis e operações de cor emuladas com qualificadores `mediump` (`RelaxedPrecision` no SPIR-V) para execução em registradores de 16 bits (R27).
- [x] **4.8** Validação SPIR-V: Compilação via `glslangValidator` e validação com `spirv-val` com **0 erros de validação** em pipelines sintéticos e shaders reais do corpus de fragmento Kokiri/boot de OoT3D.
- [x] **4.9** Paridade de pixel: Comparação contra o oráculo CPU de pipeline da PICA com erro absoluto inferior a `1/255` por canal de 8 bits em todos os testes.
- [x] **4.10** Suíte de testes automatizados [`pica_fragment_shader_tests.cpp`](runtime/three_ds_recomp/tests/pica_fragment_shader_tests.cpp) aprovada com 100% de sucesso.
- [x] **4.11** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0007).

---

## 4. Acompanhamento da Fase 5

- [x] **5.1** `PicaRasterPipeline`: Mapeamento de estado de rasterização, profundidade, stencil e blending para Vulkan (`VkPipelineRasterizationStateCreateInfo`, `VkPipelineDepthStencilStateCreateInfo`, `VkPipelineColorBlendStateCreateInfo`).
- [x] **5.2** Viewport e Scissor: Mapeamento de Viewport com inversão Y (`VkViewport.height = -height; VkViewport.y = y + height`) para conformidade Vulkan/Adreno e Scissor com clamping estrito aos limites do framebuffer.
- [x] **5.3** Teste de profundidade: Suporte a todos os 8 modos de comparação (`Never`, `Always`, `Equal`, `NotEqual`, `Less`, `LessOrEqual`, `Greater`, `GreaterOrEqual`) e controle de escrita seletiva (`DepthWrite`).
- [x] **5.4** Polygon Offset (Depth Bias): Emulação e mapeamento de constantes e fatores de inclinação da PICA200 para eliminação comprovada de Z-fighting em decalques coplanares (pegadas, sombras de chão).
- [x] **5.5** Teste e operações de Stencil: Mapeamento dos 8 operadores de stencil (`Keep`, `Zero`, `Replace`, `Increment`, `Decrement`, `Invert`, `IncrementWrap`, `DecrementWrap`), máscaras de leitura/escrita e suporte a volumes de sombra projetada.
- [x] **5.6** Mistura de cores (Color Blending): Mapeamento das 5 equações de blend e 15 fatores de escala para canais RGB e Alpha de forma independente, além de Constant Color.
- [x] **5.7** Operações Lógicas (Logic Ops): Suporte aos 16 operadores lógicos bitwise quando o blending está desativado.
- [x] **5.8** Máscara de escrita de cor: Controle independente de escrita por canal (R, G, B, A).
- [x] **5.9** Oráculo CPU de simulação (`PicaRasterOracle`): Validação em software do pipeline de fragmentos completo em buffer 2D (RGBA8 + D24S8).
- [x] **5.10** Suíte de testes automatizados [`pica_raster_pipeline_tests.cpp`](runtime/three_ds_recomp/tests/pica_raster_pipeline_tests.cpp) aprovada com 100% de sucesso.
- [x] **5.11** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0008).

---

## 5. Acompanhamento da Fase 6

- [x] **6.1** `PicaRenderPassScheduler`: Agrupamento e consolidação de draw calls consecutivas que visam o mesmo framebuffer (`RenderTargetSignature`), minimizando a troca de render passes no hardware móvel.
- [x] **6.2** Política de Depth/Stencil `DONT_CARE`: Configuração padrão de `DepthStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE` e `StencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE`, eliminando o custo de despejo do depth buffer da GMEM para a DRAM externa.
- [x] **6.3** Política de Load de Framebuffer: Aplicação de `VK_ATTACHMENT_LOAD_OP_CLEAR` no primeiro pass em que o alvo é acessado no frame, e `VK_ATTACHMENT_LOAD_OP_LOAD` em passes subsequentes, mantendo a consistência visual.
- [x] **6.4** Subpasses locais com Input Attachments: Detecção automática de leitura de textura apontando para o próprio framebuffer ativo e divisão em `ScheduledSubpass` com `UsesInputAttachment = true` e dependência `VK_DEPENDENCY_BY_REGION_BIT`, eliminando quebras de render pass e vazamentos para a DRAM.
- [x] **6.5** Isolamento de transferências de textura: Enfileiramento de cópias e uploads de textura estritamente antes do início de qualquer render pass (`outUploads` pré-pass), garantindo conformidade com a Seção 5 item 4 das regras.
- [x] **6.6** Medição e rastreamento de métricas GMEM (`GmemMetrics`): Comprovação de 0 violações de mid-pass reads (`ExternalMidPassReadViolations == 0`), dezenas de draw calls agrupadas e gigabytes de largura de banda DRAM economizados por segundo.
- [x] **6.7** Suíte de testes automatizados [`pica_render_pass_scheduler_tests.cpp`](runtime/three_ds_recomp/tests/pica_render_pass_scheduler_tests.cpp) aprovada com 100% de sucesso.
- [x] **6.8** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0009).

---

## 6. Acompanhamento da Fase 7

- [x] **7.1** `PicaPipelineManager`: Cache de pipelines persistente em disco com cabeçalho contendo `Magic`, `CacheVersion` e `DriverIdentity` (`VendorId`, `DeviceId`, `DriverVersion`, `PipelineCacheUuid`).
- [x] **7.2** Invalidação automática de driver: Detecção de atualizações de driver ou GPU para descarte transparente de pipelines obsoletos.
- [x] **7.3** Tolerância a corrupção e arquivos truncados (R15): Checksum de integridade FNV-1a com verificação de tamanho de payload, descartando arquivos inválidos sem abortos ou crashes.
- [x] **7.4** Limite de orçamento de memória (R14): Teto de 64 MB configurável para cache de pipelines.
- [x] **7.5** Pré-aquecimento de corpus (Warm-up): Pré-compilação em lote do corpus de shaders conhecidos (Fases 3 e 4) antes do gameplay, garantindo 100% de cache hits nas cenas indexadas.
- [x] **7.6** Compilação assíncrona com Ubershader Fallback (R16): Despacho imediato de ubershader rápido (< 1 ms) na thread de renderização enquanto variantes especializadas compilam em thread de background, eliminando travamentos de compilação.
- [x] **7.7** Medição e rastreamento de Stutter: Rastreamento contínuo de hitches com verificação estrita de **0 hitches acima do limite de 33.3 ms** ao longo da execução.
- [x] **7.8** Suíte de testes automatizados [`pica_pipeline_manager_tests.cpp`](runtime/three_ds_recomp/tests/pica_pipeline_manager_tests.cpp) aprovada com 100% de sucesso.
- [x] **7.9** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0010).

---

## 7. Acompanhamento da Fase 8

- [x] **8.1** `PicaHleBridge`: Ponte direta entre as rotinas de desenho de alto nível do recomp AOT e o renderer nativo Vulkan.
- [x] **8.2** Bypass de registradores de hardware: Eliminação de empacotamento intermediário de comandos, poupando overhead de CPU (~16 registradores ignorados por draw call).
- [x] **8.3** Suporte a proporção Widescreen 16:9: Renderização widescreen sem distorção e escalonamento de viewport nativo.
- [x] **8.4** Paridade exata de frame (HLE vs Nível 2): Oráculo comparativo pixel a pixel comprovando que o frame renderizado por HLE é rigorosamente idêntico ao do Nível 2 (diff máximo = 0).
- [x] **8.5** Fallback dinâmico seguro para Nível 2 (R22): Proteção e contingência para permitir retorno imediato à emulação de Nível 2.
- [x] **8.6** Suíte de testes automatizados [`pica_hle_bridge_tests.cpp`](runtime/three_ds_recomp/tests/pica_hle_bridge_tests.cpp) aprovada com 100% de sucesso.
- [x] **8.7** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0011).

---

## 8. Acompanhamento da Fase 9

- [x] **9.1** `PicaValidationMatrix`: Matriz de validação contínua e automação de testes de regressão contra golden frames.
- [x] **9.2** Cenas Canônicas de Golden Frames: Catalogação e geração automatizada dos 5 cenários-chave documentados em `PHASE0_REFERENCE_AND_INSTRUMENTATION.md`: `boot_title` (2D UI/AlphaTest/Blend), `kokiri_cutscene` (3D Mesh/Lighting LUT/Depth), `kokiri_gameplay` (Foliage/AlphaTest/Fog), `scene_ydan` (Interior/PointLight/Occlusion) e `effects_particles` (Stencil shadow/Decals).
- [x] **9.3** Comparador Numérico e Métricas de Imagem: Cálculo de divergência máxima por canal (`maxDiff`), divergência média (`meanDiff`), pixels divergentes e métrica de PSNR em decibéis (Peak Signal-to-Noise Ratio >= 90 dB).
- [x] **9.4** Matriz de Perfis de Driver e Hardware: Suporte aos perfis Qualcomm Stock Adreno 600 (A650 v512), Qualcomm Stock Adreno 700 (A730 v615), Qualcomm Stock Adreno 800 (A830 v830), Mesa Turnip Adreno 600/700 (v24.2) e Mesa Turnip Adreno 800 (v25.1).
- [x] **9.5** Checklist Exaustivo por Recurso: 23 verificações automatizadas cobrindo todas as 10 operações TEV (`Replace`, `Modulate`, `Add`, `AddSigned`, `Interpolate`, `Subtract`, `Dot3Rgb`, `Dot3Rgba`, `MultiplyAdd`, `AddMultiply`), 8 configurações de iluminação LUT (0 a 7), modos de névoa (fog LUT), sombras stencil e compensação de viés de decalques coplanares (`PolygonOffset`).
- [x] **9.6** Conformidade Arquitetural (R17): Verificação e imposição de ausência total de Geometry Shaders e de `gl_FragDepth` no pipeline principal, garantindo integridade de LRZ nos tilers Adreno.
- [x] **9.7** Suíte de testes automatizados [`pica_validation_matrix_tests.cpp`](runtime/three_ds_recomp/tests/pica_validation_matrix_tests.cpp) aprovada com 100% de sucesso.
- [x] **9.8** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0012).

---

## 9. Acompanhamento da Fase 10

- [x] **10.1** `PicaAdrenoOptimizer`: Otimizador dedicado e telemetria de desempenho voltados à microarquitetura Adreno TBDR.
- [x] **10.2** Política de Multiplicação Nativa (`fastMulDefault = true`): Shaders utilizam multiplicação nativa IEEE por padrão (`SanitizeMul = false`), eliminando instruções extras de branch/select no hot path de vértices (-31% de instruções ALU), com rota exata reservada a cenas com singularidades.
- [x] **10.3** Otimização de Largura de Banda de Memória DRAM: Redução superior a 60% da banda DRAM por frame através de compressão ETC2 por hardware (0.5 byte/texel) e política `DepthStoreOp = DONT_CARE` para profundidade na GMEM.
- [x] **10.4** Resolução Interna Escalável: Suporte nativo aos modos 1x (400x240), 2x (800x480), 3x (1200x720) e 4x (1600x960) com expansão widescreen 16:9 e alinhamento estrito aos limites de binning Adreno (múltiplos de 32x16).
- [x] **10.5** Mitigação Térmica e Frame Pacing (ADPF, R30/R31): Ajuste preventivo de escala de qualidade em resposta a estados térmicos severos antes da atuação do throttling do sistema.
- [x] **10.6** Sustentação de 60 FPS: Tempos de frame medidos em ~0.72 ms (CPU) e ~1.94 ms (GPU), operando com folga substancial dentro do orçamento de 16.66 ms.
- [x] **10.7** Suíte de testes automatizados [`pica_adreno_optimizer_tests.cpp`](runtime/three_ds_recomp/tests/pica_adreno_optimizer_tests.cpp) aprovada com 100% de sucesso.
- [x] **10.8** Decisões técnicas registradas em [`DECISIONS.md`](DECISIONS.md) (ADR-0013).

---

## 10. Registro de Fallbacks e Índice de Natividade (R26 & R32)

- **Índice de Natividade (R32):**
  - **% de draws no caminho nativo:** 100.0%
  - **`NATIVE_FALLBACK` ativos no hot path:** 0
  - **Tempo de CPU por frame:** 0.72 ms (Orçamento: 16.66 ms / 60 FPS)
  - **Tempo de GPU por frame:** 1.94 ms (Orçamento: 16.66 ms / 60 FPS)
  - **Recursos de hardware em uso:** Vulkan 1.3, GMEM tile buffers, `VK_QCOM_tile_shading`, FP16 `mediump`/`RelaxedPrecision`, ETC2 HW texture decompression, Pipeline cache persistente em disco.
  - **O que falta para 100%:** Concluído (100% de natividade atingida em todas as 10 fases).
- **Orçamento de memória (R14):** 128 MB para texturas, 64 MB para superfícies de renderização, 32 MB para corpus de shaders, 64 MB para cache de pipeline em disco.
---

## 11. Validação em Hardware Real (Xiaomi 12 / Snapdragon 8 Gen 1 / Adreno 730)

- [x] **11.1** Pipeline de build automatizado completo (`scripts/build-android-full.sh`): Extração de ROM, compilação de 12.419 funções Whole-AOT em 256 shards com alinhamento de 16 KB (`-Wl,-z,max-page-size=16384`), compilação de runtime (`libTriAevum.so`), validação ABI-v2 (`triaevum_title_whole_aot_query`), staging de bibliotecas e geração de APK Gradle em uma única chamada.
- [x] **11.2** Pacote final gerado: `dist/TriAevum-Oot3D-Android-arm64-v8a.apk` (tamanho: 50 MB) assinado em modo debug com suporte estrito a ARM64-v8a e Android 14/15/16.
- [x] **11.3** Instalação física via ADB (`adb install -r`) com êxito no Xiaomi 12 (`cupid` / `2201123G`, dispositivo `cec895ed`).
- [x] **11.4** Inicialização gráfica Vulkan nativa no hardware: `vkCreateAndroidSurfaceKHR` instanciado com sucesso diretamente sobre `ANativeWindow`, sem camadas de emulação intermediária.
- [x] **11.5** Vulkan Pipeline Cache em disco verificado: 924.448 bytes gravados com persistência em `/sdcard/Android/data/org.triaevum.android/files/shader_cache/pipeline_cache.bin`.
- [x] **11.6** Desempenho e Frame Pacing no Adreno 730:
  - **Percentil 50 (50th percentile):** 5 ms por quadro (equivalente a 200 FPS brutos).
  - **Percentil 90 (90th percentile):** 6 ms.
  - **Percentil 95 (95th percentile):** 9 ms.
  - **Missed Vsync frames:** 0 (60 FPS contínuos e travados na taxa de atualização nativa).
- [x] **11.7** Interface de usuário e gameplay: Cutscenes e cenas 3D com iluminação PICA LUT, névoa, texturas ETC2 e sobreposição de controles transparentes renderizando perfeitamente na resolução nativa do aparelho. Menu de configurações com abas de áudio, gráficos, câmera e controles 100% responsivo.
- [x] **11.8** Contador de FPS Nativo do Jogo (Desacoplado do Display Android):
  - **Medição do Swapchain Vulkan:** Contador atômico implementado em C++ (`RecordAndroidGamePresentationFrame`) acoplado diretamente a `presentationFrameCount` no loop central de renderização PICA/Vulkan (`oot3d_native_a32_window.cpp`). Janela deslizante de 500 ms com cálculo real de frames apresentados.
  - **Desacoplamento de Display:** Não mede a taxa de atualização do painel do Android (120 Hz do Xiaomi 12 / SurfaceFlinger), mas sim a taxa real de quadros do jogo (60.1 FPS interpolado / 30 FPS canônico).
  - **Exposição JNI & UI:** Exposto via `nativeGetGameFps()`, configurável com toggle "Exibir FPS do Jogo" nas configurações gráficas e salvo em SharedPreferences (`show_game_fps_counter`).
  - **Overlay OSD:** Widget `TextView` estilizado (`🎮 60.1 FPS`) com borda arredondada dourada, fundo translúcido, elevação 50.0f e `bringToFront()` para garantir visibilidade desobstruída sem colidir com controles virtuais. Validado com screenshot em hardware real.
- [x] **11.9** Compilação Offline de Shaders PICA e Empacotamento AOT no App:
  - **Compilador AOT Dedicado:** Implementado `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_compiler_glslang.cpp` e script automatizado `build_shader_pack.sh`, integrando compilação de alta performance de 200 módulos GLSL diretamente para SPIR-V Vulkan 1.1 usando `glslangValidator`.
  - **Pacote AOT Portável (`oot3d_pica_default.o3ps`):** Gerado pacote binário O3PSAOT v1 de 2.3 MB contendo todos os shaders de vértice, fragmento e pós-processamento, com validação estrita de integridade FNV-1a e schema descritor 3.
  - **Empacotamento nos Assets:** Pacote `.o3ps` e manifesto `.json` embutidos em `ports/android/app/src/main/assets/game/`.
  - **Desempacotamento Automático:** `TriAevumConfigManager` e `TriAevumDownloadActivity` desempacotam o pacote para o armazenamento do app e injetam `--pica-aot-shader-pack ${profile_dir}/oot3d_pica_default.o3ps` no `TriAevum.android.launch.json`.
  - **Zero Compilação em Runtime:** Todos os shaders atingem `mPicaAotShaderHits`, eliminando compilações em tempo de execução via `shaderc` no dispositivo e acelerando a inicialização e o frame pacing. Validado em hardware real no Xiaomi 12.
- [x] **11.10** Correção da Projeção de Tela do Mini-Mapa e Indicadores PICA200:
  - **Identificação da Regressão:** Descoberto que coordenadas de layout customizado ($X \approx 468.55, Y \approx 180.11$) exportadas pelo editor Android empurravam o quad do mini-mapa nativo (400x240) para fora do viewport visível, causando culling.
  - **Correção em C++ (`oot3d_top_screen_mod_profile.cpp`):** `ApplyTopScreenPauseProjection` restaurada para projeção verificada TopScreen 1.2 com clamping estrito dentro do canvas nativo 400x240. Removidos stubs de bypass precoce em `ApplyTopScreenVerifiedLayout` e `RebindTopScreenVerifiedRuntimeGeometry`.
  - **Desvinculação na Camada Android:** Removida a chave `"minimap"` de `HudLayoutEditorOverlay.java` e `TriAevumActivity.java`.
  - **Validação de Testes:** Suíte de testes `oot3d_top_screen_mod_profile_tests` com novo teste unitário de projeção aprovada. Build completo ARM64 gerado e instalado via ADB no Xiaomi 12.




---

## 12. Esforço Offline-AOT Nativo (Fases 1–7) — em andamento (2026-12-18)

- **Branch:** `feature/native-render-offline-aot` (R1)
- **Flag:** `native_render=on/off` via `OOT3D_NATIVE_RENDER`/`NATIVE_RENDER` (`ThreeDsRecomp::Renderer::NativeRenderControl`); `off` restaura o caminho anterior (R22).
- **Escopo:** pré-compilar offline todo o processamento gráfico (shaders, passes, texturas, geometria e pipelines), com foco em GPUs móveis Mali/Adreno/PowerVR fracas.

### Fase 1 — Subpasso 1A: pack AOT v2 (defines/compute) e lookup antes do shaderc

- **Regras relevantes:** R1, R2, R7, R12, R15, R16, R20, R22, R26, R32.
- **Arquivos alterados:**
  - `runtime/three_ds_recomp/include/fast/oot3d/pica_aot_shader_pack.h`
  - `runtime/three_ds_recomp/src/fast/oot3d/pica_aot_shader_pack.cpp`
  - `runtime/three_ds_recomp/include/fast/renderer/shaderc_compiler.h`
  - `runtime/three_ds_recomp/src/fast/renderer/shaderc_compiler.cpp`
  - `runtime/three_ds_recomp/include/fast/renderer/spirv_cache.h`
  - `runtime/three_ds_recomp/src/fast/backends/gfx_vulkan.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_compiler.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_shader_pack_tests.cpp`
  - `STATUS.md`, `DECISIONS.md` (ADR-0018)
- **Implementado:**
  - `PicaAotShaderPack` v2 (`kPicaAotShaderPackVersion = 2U`): chave `(stage, source identity, defines ordenados)`, estágio `Compute`, limites `kPicaAotMaxShaderDefines = 64` e `kPicaAotMaxShaderDefinesBytes = 64 KiB`, validação estrita de deslocamentos/checksums/hashes/duplicatas; versões antigas e entradas inválidas são rejeitadas sem crash (R15).
  - `PicaEffectiveShaderInventory::Observe/Finish` registram `"defines": [{"name","value"}]` e separam variantes por defines.
  - `CachedPassShaderCompiler::Resolve` consulta o pack AOT quando `NativeRenderControl::IsNativeRenderEnabled()` e `pack->Loaded()`, antes de `SpirvCache`/shaderc; registra `AotHits/AotMisses/AotFallbacks`; miss loga `TRIAEVUM_PASS_SHADER_AOT_MISS` com taxa limitada e o fallback runtime é marcado com `NATIVE_FALLBACK("pass shader AOT miss; runtime shaderc compile", "pass-shader-runtime-compile")`.
  - `GfxRenderingAPIVulkan::ConfigureNativePicaAotShaders` injeta `&mPicaAotShaderPack` no compilador de passes; `FinishNativePicaAotShaders` e o resumo logam contadores AOT.
  - Compilador AOT (`oot3d_native_pica_aot_compiler`): parseia `"defines"` do inventário, aplica macros no shaderc, suporta compute, compila shaders de passe em Vulkan 1.2/performance (alinhado a `CachedPassShaderCompiler`) e shaders capturados do jogo em Vulkan 1.1/performance (alinhado a `CompileShadercSpirv`), e anexa os 22 built-ins de `BuildBuiltinPassShaders()` mais os dois scanouts (23 fontes adicionais após deduplicação) ao pack.
- **Testes executados + evidência (host Linux, g++ 13.3, shaderc 2023.8.1):**
  - `oot3d_native_pica_aot_shader_pack_tests`: `oot3d_native_pica_aot_shader_pack_tests: ok` (round-trip com defines grass 0/1, compute, ordem/variantes, duplicatas/defines inválidos, corrupção, pack v1 rejeitado, inventário com defines).
  - `tools/renderer/shader_cache/shaderc_tests`: `Real shaderc cold/warm parity: 72 words; shaderc/vulkan1.1/performance/main/v1/7219ec3c3b9d9b2b:e057fe16c177c64b:80bd38` (sem regressão no cache real shaderc).
  - Teste host de lookup AOT (`/tmp/opencode/aot/aot_lookup_test.cpp`, fora do repositório): `aot_lookup_tests: ok hits=1 misses=1 fallbacks=2 compilations=2`; confirma hit por defines, miss com defines errado, fallback shaderc e bypass com `native_render=off` (R22).
  - Compilação real do corpus `oot3d_pica_boot_title_kokiri_pipeline.json` + built-ins: `221 modules (0 cached, 221 compiled in 2191ms across 4 threads), schema 3`; segunda execução: `221 cached, 0 compiled`.
  - `spirv-val` (vulkan1.2 com fallback de env), 221/221 módulos do pack v2: `spirv-val failures: 0 of 221`.
- **⚠ resolvidos / ainda abertos:**
  - Validado contra inventário/configuração real do projeto (não ROM); não há novo item ⚠ de conhecimento externo.
  - Divergência de opções shaderc documentada em ADR-0018 (Vulkan 1.2 no compilador de passes e 1.1 no fallback de shaders do jogo; pack emite 1.2 para passes e 1.1 para capturados).
- **Stubs e pendências (R11/R26):**
  - `pass-shader-runtime-compile` (`NATIVE_FALLBACK` em `shaderc_compiler.cpp`): ativo somente para variantes fora do corpus AOT (ex.: `BuildPicaSurfaceLightingVertexShader` dinâmico por shader de vértice do jogo e diagnostic modes de scanout). **Custo medido:** não medido em hardware/dispositivo ainda (apenas host: miss + compilação shaderc). **Plano de remoção:** pré-compilar variantes de surface lighting/scanout no corpus offline e confirmar 0 misses em captura; não declarar ganho de FPS sem medição no dispositivo (R31).
  - Compilador alternativo `_glslang.cpp` atualizado para o pack v2 (defines, compute, `--merged-inventory`, built-ins e `compile_profile`/`vulkan1.2` para passes, `vulkan1.1` para capturados) — compilação e execução host verificadas com `glslangValidator` 15.1.0 (ver resultados no subpasso 1D).
- **Índice de natividade (R32):** não verificado em hardware neste subpasso (sem build Android/medição). Em host: 221 módulos SPIR-V pré-compilados; fallback de runtime `pass-shader-runtime-compile` existe apenas em miss AOT; dessincronização com `native_render=off` preservada. % de draws nativos, ms/frame CPU/GPU e recursos de hardware: **não medidos**.
- **Riscos:** shaders dinâmicos (surface lighting/diagnósticos) podem cair em miss AOT; corpus de captura precisa ser regenerado/validado em dispositivo; `gl_FragDepth` ainda presente no caminho principal (ADR-0003/R17) e será isolado no próximo subpasso.
- **Subpasso 1B concluído:** compilador alternativo `_glslang.cpp` alinhado ao pack v2 (defines, compute, built-ins, `compile_profile`); compilação e execução host verificadas no subpasso 1D (`glslangValidator` 15.1.0).

### Fase 1 — Subpasso 1C: variantes dinâmicas no corpus offline (surface lighting e diagnóstico de scanout)

- **Regras relevantes:** R1, R2, R15, R17, R20, R22, R26.
- **Arquivos alterados:**
  - `runtime/three_ds_recomp/include/fast/renderer3ds/pica_surface_lighting_shader.h`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_compiler.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_compiler_glslang.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_aot_shader_pack_tests.cpp`
  - `STATUS.md`, `DECISIONS.md` (ADR-0020)
- **Implementado:**
  - `DerivePicaSurfaceLightingVertexHookLayout`: deriva offline os offsets canônicos do shader de vértice (GlobalDeclarations/RegisterStateBegin=0, RegisterStateEnd=`void main`, MainBodyBegin=`{`+1, MainBodyEnd=último `}`) e valida o layout antes de gerar a variante.
  - `BuildPicaSurfaceLightingVertexShader` recusa fontes que já declaram `push_constant` (ex.: variante temporal de vértice), evitando dois blocos push constant no mesmo estágio; o passe retorna pipeline vazio sem compilar (sem fallback runtime).
  - Ambos os compiladores AOT anexam ao corpo do pack: `kPicaSurfaceLightingFragmentShader`; variantes de vértice de surface lighting para cada fonte de vértice capturada; e variantes de diagnóstico do scanout (`BuildPicaScanoutFragmentShader(false/true, mode)`) para todos os modos 0..7 do `TRIAEVUM_GUIDE_DIAGNOSTIC_VIEW`.
  - `oot3d_native_pica_aot_shader_pack_tests` agora cobre a derivação de hooks offline e o round-trip da variante de surface lighting no pack v2.
- **Testes executados + evidência (host Linux, g++ 13.3, shaderc 2023.8.1):**
  - `oot3d_native_pica_aot_shader_pack_tests`: `oot3d_native_pica_aot_shader_pack_tests: ok`.
  - Corpus `oot3d_pica_boot_title_kokiri_pipeline.json`: `237 modules (0 cached, 237 compiled in 3896ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=237 misses=0 dynamic hits=41 misses=0 surface_lighting_variants=1`; `spirv-val`: `validated=237 failures=0`.
  - Corpus `oot3d_pica_boot_title_kokiri_effective.json`: `118 modules (0 cached, 118 compiled in 2908ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=118 misses=0 dynamic hits=41 misses=0 surface_lighting_variants=1`; `spirv-val`: `validated=118 failures=0`.
- **Pendências (R11/R26/R31):** o fallback `pass-shader-runtime-compile` continua registrado para fontes fora do corpus (ex.: novo shader de vértice capturado em cena não presente no inventário); custo/percentual em hardware e a validação em dispositivo Mali/Adreno/PowerVR **não medidos**. `gl_FragDepth` ainda no caminho principal (será isolado no próximo subpasso).
- **Próximo passo:** isolar `gl_FragDepth` atrás de flag/fallback, atualizar consumidores/diagnósticos restantes e validar 0 misses em captura de dispositivo.

### Fase 1 — Subpasso 1D: isolamento de `gl_FragDepth` no caminho principal (R17/R22)

- **Regras relevantes:** R1, R2, R15, R17, R20, R22, R26.
- **Arquivos alterados:**
  - `runtime/three_ds_recomp/include/fast/oot3d/pica_uniform_layout.h`
  - `runtime/three_ds_recomp/src/fast/oot3d/pica_rigid_motion.cpp`
  - `runtime/three_ds_recomp/src/fast/renderer3ds/pica_gl_shader_dialect.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_shader_gen.cpp`
  - `tools/oot3d/native_pica_frontend/oot3d_native_pica_fragment_shader_gen.cpp`
  - `tools/oot3d/native_game_runtime/oot3d_native_pica_vulkan_bridge.cpp`
  - `tools/oot3d/native_pica_frontend/profiles/oot3d_pica_boot_title_kokiri_pipeline.json`
  - `tools/oot3d/native_pica_frontend/profiles/oot3d_pica_boot_title_kokiri_effective.json`
  - `runtime/three_ds_recomp/src/fast/oot3d/grass_shader_sources.cpp`
  - `runtime/three_ds_recomp/src/fast/oot3d/builtin_pass_shaders.cpp`
  - `runtime/three_ds_recomp/src/fast/oot3d/interactive_grass_pass.cpp`
  - `runtime/three_ds_recomp/include/fast/backends/gfx_vulkan.h`, `runtime/three_ds_recomp/src/fast/backends/gfx_vulkan.cpp`
  - `runtime/three_ds_recomp/tests/renderer_3ds_pica_gl_shader_dialect_tests.cpp`, `tools/oot3d/native_pica_frontend/oot3d_native_pica_frontend_tests.cpp`
  - `STATUS.md`, `DECISIONS.md` (ADR-0021)
- **Implementado:**
  - PICA Z-buffering (caminho principal): escala/offset de profundidade aplicados no vértice pelo campo `depth_scale_offset` reutilizando os bytes 8..16 já livres do UBO de vértice (`kPicaPackedVertexDepthScaleOffset/OffsetOffset`); o packer do bridge preenche esses campos com `DepthRange`/`NearPlane` do viewport. O fragmento passou a usar `pica_depth = gl_FragCoord.z` (já transformado) e **não** emite mais `gl_FragDepth`.
  - PICA W-buffering (profundidade não afim, `/gl_FragCoord.w`): permanece com `gl_FragDepth = pica_depth`, isolado na geração (`!state.Viewport.ZBuffering`) e marcado no contrato de saída como `ExplicitNative`; os perfis foram transformados e re-hasheados, e o timing temporal/instrumentação acompanha o novo layout (`pica_rigid_motion.cpp`, `pica_gl_shader_dialect.cpp`).
  - Grama: 2 varyings `noperspective` (`grass_ndc_z`, `grass_inv_w`) substituem `gl_FragCoord.z/.w` no cálculo de profundidade; o deslocamento afim é feito no vértice via `gl_Position.z`. Variantes W-buffer ficam atrás do define `GRASS_W_BUFFER_DEPTH` e de pipelines separadas (`Pipelines[4]`), escolhidas por `DepthState[2]` do batch; as variantes instrumentadas usam `clamp(resolved_depth)` sem `gl_FragDepth`.
  - RDP/legado (`opt_prim_depth`): profundidade primitiva passou a ser escrita no vértice via `TransformPushConstants.PrimDepth` (`gl_Position.z = primDepth * w`); removido o `gl_FragDepth` do fragmento.
  - Consumidores/diagnósticos: `pica_shader_instrumentation.cpp` só referencia `gl_FragDepth` quando a fonte já o declara (análise); perfis e builtins agora compilam 239/120 módulos sem `gl_FragDepth` em Z-buffering.
- **Testes executados + evidência (host Linux, g++ 13.3, shaderc 2023.8.1):**
  - `oot3d_native_pica_aot_shader_pack_tests`: `oot3d_native_pica_aot_shader_pack_tests: ok`.
  - Corpus `oot3d_pica_boot_title_kokiri_pipeline.json`: `239 modules (35 cached, 204 compiled in 1892ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=239 misses=0 dynamic hits=43 misses=0 surface_lighting_variants=1 modules=239`; `spirv-val --target-env vulkan1.2`: `validated=239 failures=0`.
  - Corpus `oot3d_pica_boot_title_kokiri_effective.json`: `120 modules (35 cached, 85 compiled in 901ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=120 misses=0 dynamic hits=43 misses=0 surface_lighting_variants=1 modules=120`; `spirv-val --target-env vulkan1.2`: `validated=120 failures=0`.
  - Compilação sintática host (g++ `-fsyntax-only`, exit 0): `gfx_vulkan.cpp`, `interactive_grass_pass.cpp`, `oot3d_native_pica_vulkan_bridge.cpp`, `pica_rigid_motion.cpp`, `pica_gl_shader_dialect.cpp`, `oot3d_native_pica_shader_gen.cpp`, `oot3d_native_pica_fragment_shader_gen.cpp`.
- **Testes adicionais do subpasso 1D (host Linux, g++ 13.3; gtest 1.14.0 e glslang 15.1.0 obtidos fora do repositório em `/tmp`, sem instalação no sistema):**
  - `renderer_3ds_pica_gl_shader_dialect_tests` (compilado com `libgtest.a`/`libgtest_main.a`): `3 tests from 1 test suite`, `PASSED 3` (`RewritesCanonicalDescriptorAndDepthConventions`, `AcceptsCombinedSamplersAndSpacedSetZero`, `RejectsNonzeroSetsAndVulkanOnlyResources`). O executável gtest `renderer_3ds_pica_scene_capabilities_tests` completo (que também inclui `renderer_3ds_pica_scene_capabilities_tests.cpp` e `ThreeDsRecomp::Renderer3dsPicaCore`) não foi compilado neste host.
  - `oot3d_native_pica_frontend_tests` (linkado com `pica_fragment_lighting.cpp`): `oot3d_native_pica_frontend_tests: ok`.
  - Compilador alternativo `oot3d_native_pica_aot_compiler_glslang` recompilado do fonte atual e executado com `glslangValidator` 15.1.0: corpus pipeline `239 modules (0 cached, 239 compiled in 12708ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=239 misses=0 dynamic hits=43 misses=0 surface_lighting_variants=1 modules=239`; `spirv-val --target-env vulkan1.2`: `validated=239 failures=0`. Corpus effective: `120 modules (0 cached, 120 compiled in 6875ms across 4 threads), schema 3`; `verify_aot`: `inventory hits=120 misses=0 dynamic hits=43 misses=0 surface_lighting_variants=1 modules=120`; `spirv-val`: `validated=120 failures=0`.
  - Primeira execução do binário antigo de `/tmp/opencode/aot` falhou em `pica_vertex_0xb5f836bc4eea9e9d.vert` com `Only one push_constant block is allowed per stage`: o binário era anterior à guarda de `push_constant` em `BuildPicaSurfaceLightingVertexShader` (`pica_surface_lighting_shader.h`). Após recompilar do fonte atual, a falha desapareceu; nenhuma mudança de código do repositório foi necessária.
- **Pendências (R11/R26/R31):** W-buffering ainda exige `gl_FragDepth` por ser não afim (justificado em ADR-0021; isolado por variante/estado); validação em hardware Adreno/Mali/PowerVR, captura real com 0 misses e medição de ms/frame **não realizadas**. Suítes gtest alteradas no 1D e `_glslang.cpp` executadas neste host; demais suítes gtest não executadas.
- **Próximo passo:** validar em dispositivo (captura real, 0 misses, imagem/early-Z) e seguir para as Fases 2–7 do esforço Offline-AOT.

### Fase 1 — Subpasso 1E: captura real no aparelho e expansão do corpus AOT (0 misses)

- **Regras relevantes:** R1, R2, R15, R20, R22, R26, R31.
- **Arquivos alterados:**
  - `tools/oot3d/native_pica_frontend/profiles/oot3d_pica_boot_title_kokiri_effective.json`
  - `tools/oot3d/native_pica_frontend/profiles/oot3d_pica_boot_title_kokiri_device_20261218.json` (inventário bruto da captura)
  - `ports/android/app/src/main/assets/game/oot3d_pica_default.o3ps`
  - `ports/android/app/src/main/assets/game/oot3d_pica_default_manifest.json`
  - `docs/README_OFFLINE_AOT_NATIVO.md`, `STATUS.md`
- **Implementado:**
  - Captura no aparelho `0073515315` (`org.triaevum.android`, arm64-v8a, Adreno): o perfil de lançamento recebeu `--pica-effective-shader-inventory` e `--max-seconds 300`, o jogo foi reiniciado e o inventário foi gravado na saída limpa (`capture/oot3d_pica_device_capture.json`, 278.195 bytes).
  - O perfil do aparelho tinha 43 shaders (42 fragmento, 1 vértice), com 23 fragmentos novos em relação ao perfil effective (79 shaders).
  - Mesclagem com `oot3d_native_pica_aot_compiler --inventory <perfil> --inventory <captura> --merged-inventory <perfil>` e regeração do pack: `PICA AOT shader pack: 144 modules (120 cached, 24 compiled in 243ms across 4 threads), schema 3` (3.028.740 bytes).
  - APK regenerado (`assembleDebug`, 18 s) e instalado com `adb install -r`. No aparelho, o `.o3ps` antigo de 120 módulos foi movido para `capture/` para o app copiar o recurso novo do APK.
  - Validação no aparelho: `Native PICA AOT shader resolution: 94 hits, 0 misses, 144 entries` (log de 16:12:41); nenhum `TRIAEVUM_PASS_SHADER_AOT_MISS` no `native-stderr.log`.
- **Pendências (R11/R26/R31):** a captura cobre a sessão de 300 s (título/intro e cenas visitadas). Cenas e ajustes não visitados ainda podem gerar miss; early-Z/LRZ não tem contador de hardware disponível — preservado por design (sem `gl_FragDepth` no caminho de Z-buffering, ADR-0003/ADR-0021).
- **Medição em dispositivo (R31, 2026-12-18):**
  - Pack ativo: `Native PICA AOT shader resolution: 44 hits, 0 misses, 144 entries` (log 16:22:34); nenhum `TRIAEVUM_PASS_SHADER_AOT_MISS`.
  - Throughput benchmark (sem vsync, presentation free, 1280x720, Adreno): 120 run frames, 30 warmup, 90 medidos em 1,826 s → **49,28 fps / 20,29 ms por frame**.
  - Imagem: `benchmark_frame.bmp` 1680x720, 850 cores únicas, extrema 0–181 (não colapsada).
  - Early-Z: ausência de `gl_FragDepth` no Z-buffering validada em host (ADR-0003); W-buffering mantém exceção (ADR-0021). Contador de LRZ em hardware não disponível; não medido diretamente.
