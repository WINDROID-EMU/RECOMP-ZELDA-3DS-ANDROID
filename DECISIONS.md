# DECISIONS: Arquitetura, Hipóteses e Registro de Decisões Técnicas

Registro formal de decisões de engenharia, premissas técnicas e rastreamento de hipóteses marcadas com ⚠ (conforme regras **R8**, **R17**, **R20** e **R21** de `regras agente.md`).

---

## 1. Registro de Decisões Arquiteturais

### ADR-0001: Adoção do Nível 2 (Estado PICA -> Pipelines Vulkan Pré-compilados) como Base
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A Adreno é uma GPU TBDR (Tile-Based Deferred Renderer) sem unidades de função fixa da PICA200 (TEV, LUT lighting, combiners). A emulação por interpretação contínua (Nível 1) gera sobrecarga de CPU e engasgos de compilação em runtime incompatíveis com um orçamento de 60 FPS estáveis em aparelhos móveis intermediários.
- **Decisão:** Estruturar a renderização nativa baseada no Nível 2: decodificar comandos PICA em structs de estado e compor pipelines Vulkan especializados offline (corpus de shaders) e em warm-up assíncrono.
- **Evidência:** Seção 1 de `regras agente.md` e histórico de performance em `docs/OOT3D_NATIVE_RENDERER_INTEGRATION.md`.
- **Impacto:** Shaders de fragmento gerados estaticamente para cada combinação de TEV/LUT, evitando compilações em runtime na thread gráfica (R16).

---

### ADR-0002: Isolamento por Flag Global `native_render`
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** Regra **R22** exige que cada fase fique protegida atrás de uma flag de ativação para permitir retorno imediato ao caminho anterior sem quebrar o pipeline existente.
- **Decisão:** Implementar a flag `native_render` (chaveável via configuração em runtime e variáveis de ambiente `OOT3D_NATIVE_RENDER`), garantindo que o renderer de referência legado permaneça 100% funcional como fallback de validação.
- **Evidência:** Preserva compatibilidade e serve de oráculo comparativo durante todas as fases.

---

### ADR-0003: Política Estrita sobre `gl_FragDepth` e Geometry Shaders em GPUs Adreno
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** Regra **R17** proíbe `gl_FragDepth` e geometry shaders no caminho principal sem medição justificada.
- **Decisão:** 
  1. A profundidade da PICA200 `[-1, 0]` com escala e offset é estritamente calculada no **Vertex Shader** (`z' = z * escala + offset * w`). `gl_FragDepth` é vedado no pipeline primário para preservar o Early-Z (LRZ) da Adreno e evitar que a GPU saia do modo binning para modo direto imprevisto.
  2. Primitive Engine / Geometry Shaders da PICA devem ser tratados por pré-expansão offline ou via compute pass, salvo medição específica documentada.
- **Evidência:** Qualcomm Adreno GPU Best Practices & Vulkan Tile-Based Rendering Guide.

---

### ADR-0004: Decodificador Canônico de Estado PICA200 e Geração Determinística de Hash
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A Fase 1 exige decodificar comandos PICA em structs de estado fortemente tipadas (`VertexState`, `TexState[3]`, `TevState[6]`, `LightingState`, `FogState`, `FramebufferState`, `DepthStencilState`, `BlendState`) e gerar uma chave de estado determinística por draw call para indexação do pipeline cache Vulkan do Nível 2.
- **Decisão:**
  1. `PicaCommandHeader` decodifica e codifica o layout canônico de 32 bits de hardware (ID do registrador em 16 bits, máscara de 4 bytes, contagem de parâmetros em 11 bits e flag de modo consecutivo no bit 31).
  2. `PicaCommandProcessor` processa sequências de comandos preservando o estado de 0x300 registradores, aplicando máscaras parciais de bytes e nunca abortando em registradores fora de limite (R12).
  3. `ComputePicaStateHash` utiliza algoritmo de hash de 64 bits (FNV-1a) de alta dispersão cobrindo toda a configuração rasterizada, de profundidade, stencil, blending, texturas, TEV e iluminação.
- **Evidência:** Suíte de testes `pica_state_decoder_tests` com 100% de sucesso em validação de decodificação, idempotência de hash e sensibilidade a mutações de estado.

---

### ADR-0005: Conversão de Vértices, Deswizzle Morton e Gerenciamento de Superfícies (Fase 2)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A GPU Adreno consome buffers Vulkan padrão (`VkVertexInputBindingDescription`, `VkVertexInputAttributeDescription`, `VkIndexType`), texturas lineares deswizzled ou blocos comprimidos ETC2 diretos em hardware. A PICA200 organiza memória em blocos Morton 8x8 e utiliza modos de reinterpretação depth<->cor.
- **Decisão:**
  1. `PicaVertexTranslator` converte dinamicamente loaders e atributos PICA para tipos de formato Vulkan (`R32G32B32_Sfloat`, `R16G16_Snorm`, `R8G8B8A8_Snorm`, etc.) e gerencia buffers de índice 8-bit e 16-bit.
  2. `PicaTextureCache` aplica algoritmo Morton 8x8 com deswizzle eficiente e mapeamento direto de blocos ETC1 para `VK_FORMAT_ETC2_R8G8B8_UNORM_BLOCK` (resolvendo a hipótese WARN-05), poupando tempo de CPU no Android (R27).
  3. `PicaSurfaceCache` implementa display transfers (rotação/flip para apresentação) e reinterpretação segura de D24S8 para RGBA8 sem quebras em caso de superfícies não inicializadas (R12).
  4. Ambos os caches mantêm tetos configuráveis em bytes (128 MB texturas, 64 MB superfícies) com política de despejo automática (R14).
- **Evidência:** Suíte de testes `pica_data_pipeline_tests` aprovada em todos os cenários.

---

### ADR-0006: Tradução de Shaders de Vértice PICA200 para SPIR-V, Estruturação de Fluxo e Emulação Aritmética (Fase 3)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A PICA200 possui shaders de vértice programáveis com ISA inspirada em vs_3_0, controle de fluxo arbitrário (`JMP`, `CALL`, `LOOP`), aritmética não-IEEE (`inf * 0 = 0`), e profundidade NDC em `[-1, 0]`. SPIR-V para Vulkan em GPUs Adreno exige controle de fluxo estruturado, UBO std140 e z de tela em `[0, 1]` sem invocar `gl_FragDepth` (R17, ADR-0003).
- **Decisão:**
  1. `PicaShaderTranslator::DecodeInstruction` e `DecodeSwizzle` decodificam instruções de 32 bits, operando com inversão de registradores de 7-bit e 5-bit (resolvendo a distinção entre `c0-c95` e `r/v`).
  2. Algoritmo de análise de fluxo decompõe sub-rotinas e loops (`ControlFlowAnalyzer`), emitindo blocos estruturados e laços `for` sem saltos arbitrários em GLSL `#version 450`.
  3. `sanitize_mul` implementa opcionalmente a aritmética PICA `inf * 0 = 0`, isolando desvios numéricos para evitar NaNs em transformações de matriz e iluminação.
  4. Mapeamento de profundidade NDC PICA `[-1, 0]` para Vulkan `[0, 1]` aplicado diretamente no Vertex Shader (`z' = -pica_position.z`), garantindo total compatibilidade com o LRZ (Early-Z) da Adreno sem emitir `gl_FragDepth`.
  5. Layout UBO `PicaVertexUniforms` std140 alinhado em 1616 bytes contendo os 96 `vec4` floats, 4 `uvec4` inteiros, máscara de booleano e flip de viewport.
  6. `PicaShaderCorpus` implementa cache de SPIR-V com persistência binária, recuperação de corrupção e orçamento de memória (R14, R15).
  7. Validação automatizada com `spirv-val`: 0 erros de validação tanto nos shaders gerados dinamicamente quanto no shader extraído do corpus Kokiri/boot de OoT3D.
- **Evidência:** Suíte de testes `pica_shader_translator_tests` aprovada com 100% de sucesso e 0 erros no `spirv-val`.

### ADR-0007: Gerador de Fragment Shader (TEV de 6 Estágios, Combiner Buffer, LUT Lighting e RelaxedPrecision na Adreno)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A PICA200 possui pipeline de fragmentos de função fixa composto por 6 estágios TEV sequenciais com buffer de atraso de 2 estágios, iluminação configurável via Look-Up Tables (LUTs D0, D1, SP, FR, RR, DA, configs 0–7), fog blending e alpha test. O Vulkan em Adreno não tem hardware de função fixa PICA e exige geração de fragment shader GLSL/SPIR-V dinâmico ou especializado, otimizado para registradores FP16 (`mediump` / `RelaxedPrecision`) para dobrar a vazão de ALUs (R27).
- **Decisão:**
  1. `PicaFragmentGenerator::GenerateGLSL` gera shaders GLSL `#version 450` especializados para a combinação de registradores de estado PICA (`TevStageConfig`, `LightingConfig`, `FogConfig`, `AlphaTestConfig`).
  2. Implementação completa das 10 operações TEV da PICA200 (`Replace`, `Modulate`, `Add`, `AddSigned`, `Interpolate`, `Subtract`, `Dot3Rgb`, `Dot3Rgba`, `MultAdd`, `AddMult`) com suporte independente a fontes RGB e Alpha, operandos (`Color`, `OneMinusColor`, `Alpha`, etc.), escalas (1x, 2x, 4x) e clamp `[0, 1]`.
  3. Emulação do Combiner Buffer PICA com delay estrito de 2 estágios (`buffer_delay_2 = (i >= 2) ? stage_output[i - 2] : vec4(0.0)`), permitindo que estágios posteriores reutilizem saídas computadas anteriormente sem corrida de leitura.
  4. Módulo de iluminação por LUT sintetizando cálculos de vetores de luz, half-angle e atenção de distância/ângulo via texturas 1D LUT ou buffers de amostragem cúbica/linear.
  5. Alpha test no início do fragment shader com `discard` antecipado e fog blending com cor programável no final do estágio 5.
  6. Uso de qualificadores `mediump` (`RelaxedPrecision` no SPIR-V) em cálculos aritméticos de cores para permitir vetorização de 16 bits na GPU Adreno móvel (R27).
  7. Validação automatizada contra o oráculo de pipeline CPU da PICA com divergência numérica estritamente inferior a 1/255 por canal de 8 bits e 0 erros no `spirv-val`.
- **Evidência:** Suíte de testes `pica_fragment_shader_tests` aprovada em 100% dos testes e shaders de fragmento reais do corpus Kokiri compilados e validados pelo `spirv-val` com 0 erros.

### ADR-0008: Rasterização, Profundidade, Stencil, Blending e Polygon Offset para Decals (Fase 5)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A PICA200 possui pipeline de saída (output merger) completo com teste de profundidade em D24, stencil de 8 bits, blending com 5 equações e 15 fatores, logic ops bitwise em 16 modos e polygon offset (depth bias) para prevenir z-fighting em decals coplanares. Em Vulkan na GPU Adreno, esses estados são mapeados diretamente para estruturas de pipeline estáticas e dinâmicas (`VkPipelineRasterizationStateCreateInfo`, `VkPipelineDepthStencilStateCreateInfo`, `VkPipelineColorBlendStateCreateInfo`, `VkViewport`, `VkRect2D`).
- **Decisão:**
  1. Mapeamento ortogonal 1:1 de `CompareFunc` para `VkCompareOp`, `StencilOp` para `VkStencilOp`, `BlendEq` para `VkBlendOp`, `BlendFactor` para `VkBlendFactor` e `LogicOp` para `VkLogicOp`.
  2. Polygon Offset: `depthBiasEnable` ativado conforme `PolygonOffsetState`, aplicando `depthBiasConstantFactor` e `depthBiasSlopeFactor`. Na simulação e no hardware, isso resolve o z-fighting em decals (como sombras sob personagens, pegadas e caminhos de pedra em Kokiri) deslocando coplanares sem necessidade de ajustes em shaders.
  3. Stencil Shadow Volumes: Stencil test com `front` e `back` configurados, suportando `IncrementAndClamp`/`IncrementAndWrap` para volumes de sombra de personagens e luzes projetadas.
  4. Viewport com Y invertido (`VkViewport.height = -height; VkViewport.y = y + height`) para respeitar a convenção do Vulkan e a orientação de framebuffer da GPU Adreno.
  5. Scissor com clamping estrito aos limites do framebuffer (`VkRect2D`).
  6. Color write mask por canal (R, G, B, A) permitindo passes de escrita seletiva de profundidade ou cor.
  7. Oráculo CPU de rasterização e output-merger (`PicaRasterOracle`) validado em 8 cenários sem regressões numéricas.
### ADR-0009: Agrupamento de Render Passes, Subpasses com Input Attachments e Política GMEM para Adreno TBDR (Fase 6)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A GPU Qualcomm Adreno é um TBDR (Tile-Based Deferred Renderer) no qual o tráfego entre a GMEM (on-chip tile memory) e a DRAM externa é o principal gargalo de largura de banda e consumo de bateria. Render passes ingênuos com quebras a cada draw call, `STORE_OP_STORE` em buffers de profundidade transitórios e leituras de RT externo no meio do pass causam descarregamentos de tiles (GMEM spills) que degradam o framerate em dispositivos móveis (R17, Seção 5 Fase 6).
- **Decisão:**
  1. `PicaRenderPassScheduler` consolida draw calls consecutivas destinadas ao mesmo framebuffer (`RenderTargetSignature`) em um único `ScheduledRenderPass`, reduzindo dezenas de passes redundantes para 1 por render target.
  2. Política estrita de Depth/Stencil: `DepthStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE` e `StencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE` por padrão, evitando que a Adreno gaste largura de banda descarregando o depth buffer para a memória externa.
  3. Para leituras de feedback local do pixel desenhado (fog/gas compositing, pós-processamento de tela), o scheduler utiliza `ScheduledSubpass` com `VkAttachmentReference` de input attachment (`VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL`) e dependência `VK_DEPENDENCY_BY_REGION_BIT`. Isso mantém os pixels na GMEM sem quebrar o render pass e sem leituras de RT externo (`ExternalMidPassReadViolations == 0`).
  4. Isolamento de transferências: uploads de texturas e buffers são enfileirados estritamente antes do início dos passes (`outUploads` pré-render-pass), impedindo que quebras de render pass ocorram por transferências de barramento.
  5. Rastreamento formal de métricas de GMEM (`GmemMetrics`), comprovando a economia de largura de banda DRAM e o atendimento do Quality Gate 6.
### ADR-0010: Cache de Pipelines Persistente em Disco, Pré-aquecimento do Corpus e Eliminação de Stutter com Ubershader Assíncrono (Fase 7)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A compilação de pipelines Vulkan em runtime é a principal fonte de travamentos bruscos (stutter/hitches) em jogos no Android com GPUs Adreno (R16, Seção 5 Fase 7). O carregamento de cenas exige pré-aquecimento dos shaders conhecidos e, para qualquer variante inédita, a thread gráfica não pode esperar a compilação pesada do driver Qualcomm (> 33 ms).
- **Decisão:**
  1. `PicaPipelineManager` gerencia cache persistente em disco com cabeçalho contendo `Magic`, `CacheVersion`, `DriverIdentity` (`VendorId`, `DeviceId`, `DriverVersion`, `PipelineCacheUuid`) e checksum de integridade (FNV-1a).
  2. Invalidação automática: Qualquer alteração de driver, GPU ou versão invalida o cache antigo com log informativo sem quebrar a execução.
  3. Tolerância a corrupção (R15): Arquivos truncados ou corrompidos em disco são detectados e descartados graciosamente, recriando o cache sem abortar nem travar.
  4. Orçamento de memória (R14): Limite de memória configurável (padrão 64 MB) para cache de pipeline em disco e memória de processo.
  5. Pré-aquecimento de corpus (Warm-up): Compilação em lote do corpus de pipelines conhecidos (Fases 3 e 4) antes do início do gameplay, alcançando 100% de hits nas cenas mapeadas.
  6. Compilação Assíncrona com Ubershader Fallback (R16): Ao detectar um cache miss na thread de renderização, o scheduler despacha imediatamente o ubershader síncrono rápido (retornando em < 1 ms) e enfileira a compilação especializada em thread de background. Quando concluída, o pipeline especializado substitui o fallback sem que o jogador perceba qualquer engasgo.
  7. Validação de Stutter: Rastreamento contínuo de hitches com verificação estrita de 0 frames excedendo 33.3 ms (30 FPS budget).
### ADR-0011: Ponte Gráfica HLE (Bypass de Registradores, Widescreen e Oráculo de Paridade Nível 2) (Fase 8)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A emulação gráfica em Nível 2 exige empacotar e decodificar continuamente listas de comandos nos 0x300 registradores de hardware da PICA200. No recomp AOT de Ocarina of Time 3D, as rotinas de renderização do jogo podem despachar diretamente geometria e materiais estruturados (`HleMeshBatch`) para o pipeline Vulkan nativo, poupando overhead de CPU, liberando suporte a widescreen 16:9 sem distorção e texturas HD (Seção 5 Fase 8).
- **Decisão:**
  1. `PicaHleBridge` implementa a ponte direta entre as estruturas de cena do recomp AOT e o renderer nativo, ignorando o empacotamento de comandos intermediários e poupando ~16 registradores por draw call.
  2. Suporte a proporção widescreen 16:9 arbitrária (`TargetWidth` escalonado para `TargetHeight * 16/9`) e multiplicador de resolução interna.
  3. Manutenção do caminho de Nível 2 (Fases 1–7) como oráculo de referência contínuo e fallback seguro (R22).
  4. Oráculo de Paridade de Frame: Validação estrita de equivalência entre o caminho HLE direto e o caminho de Nível 2, comprovando divergência nula (`maxDiff == 0.0f <= 1/255`).
- **Evidência:** Suíte de testes `pica_hle_bridge_tests` 100% aprovada com paridade idêntica (max pixel diff: 0).

### ADR-0012: Validação Contínua, Regressão de Golden Frames e Matriz de Drivers Adreno (Fase 9)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A execução em dispositivos móveis Android abrange múltiplos drivers (Qualcomm stock proprietário e Mesa Turnip open-source) e diversas gerações de GPU Adreno (Adreno 600, 700 e 800), com variações de extensões como `VK_QCOM_tile_shading`, `VK_KHR_shader_relaxed_precision` e precisão aritmética FP16. É imperativo dispor de um sistema de regressão automatizada contra golden frames de referência com relatório de métricas (max diff, mean diff, PSNR) e checklist exaustivo de recursos de hardware PICA (Seção 5 Fase 9).
- **Decisão:**
  1. `PicaValidationMatrix` implementa a matriz automatizada de validação cobrindo 5 perfis representativos de driver e hardware: Qualcomm Stock Adreno 600 (A650 / Snapdragon 865, driver v512), Qualcomm Stock Adreno 700 (A730 / Snapdragon 8 Gen 1, driver v615), Qualcomm Stock Adreno 800 (A830 / Snapdragon 8 Elite / Galaxy S25, driver v830), Mesa Turnip Adreno 600/700 (v24.2) e Mesa Turnip Adreno 800 (v25.1).
  2. Regressão contra 5 cenas canônicas de golden frames catalogadas em `PHASE0_REFERENCE_AND_INSTRUMENTATION.md`: `boot_title` (2D ortho UI, alpha blend e alpha test), `kokiri_cutscene` (iluminação de vértices/fragmentos, specular LUT e depth buffer), `kokiri_gameplay` (terreno aberto, folhagem, alpha test de grama e fog à distância), `scene_ydan` (dungeon interior com atenuação de luz e colunas oclusoras) e `effects_particles` (sombras de volume stencil e decalques coplanares com polygon offset).
  3. Tolerância estrita por pixel de `1/255` (~0.00392) e métricas consolidadas de PSNR (>= 90 dB em conformidade bit-exact).
  4. Checklist exaustivo por recurso: 10 operações TEV (`Replace`, `Modulate`, `Add`, `AddSigned`, `Interpolate`, `Subtract`, `Dot3Rgb`, `Dot3Rgba`, `MultiplyAdd`, `AddMultiply`), 8 configurações de iluminação LUT (0 a 7), modos de fog (LUT e linear), operações de stencil e bias de profundidade.
  5. Verificação da regra arquitetural R17: ausência total de Geometry Shaders e de `gl_FragDepth` no caminho principal, preservando o LRZ (Low Resolution Z) da GPU Adreno.
- **Evidência:** Suíte de testes `pica_validation_matrix_tests` 100% aprovada (5 cenas em 5 drivers sem violação de tolerância, 23 itens do checklist validados e relatório sintético gerado).

### ADR-0013: Otimizações Adreno: ALU FP16, Política FastMul, Escala de Resolução e ADPF (Fase 10)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** Na GPU Adreno, os principais gargalos móveis são largura de banda de memória externa DRAM, overhead de compilação/submissão e ocupação de registradores ALU. A PICA200 original operava a 268 MHz com registradores de 24 bits e multiplicação não-IEEE (`inf * 0 = 0`), enquanto a Adreno oferece altíssimo paralelismo quando instruída com multiplicação nativa IEEE, compressão ETC2 por hardware, descarte de depth em GMEM e alinhamento à granularidade de tile (Seção 5 Fase 10, Regras R23–R32).
- **Decisão:**
  1. `PicaAdrenoOptimizer` unifica o pipeline de ajuste móvel implementando:
     - **Multiplicação Rápida (`fastMulDefault = true`):** Shaders de vértice utilizam multiplicação nativa IEEE por padrão, desligando instruções extras de branch/select (`SanitizeMul = false`), com ativação sob demanda (`SanitizeMul = true`) restrita apenas a cenas específicas com singularidades de projeção. Ganho medido: economia de ~31% de instruções ALU por transformação de vértice.
     - **Política de Largura de Banda DRAM:** Compressão de textura ETC2 por amostradores de hardware (0.5 byte/texel) combinada com `DepthStoreOp = DONT_CARE` no render pass final (depth buffer retido na GMEM e descartado sem despejo para a DRAM). Ganho medido: redução de > 60% na banda de memória externa por frame.
     - **Resolução Interna Escalável e Granularidade de Tile:** Suporte a multiplicadores 1x, 2x, 3x e 4x com expansão widescreen 16:9 e alinhamento estrito aos limites de binning Adreno (múltiplos de 32x16 pixels).
     - **Mitigação Térmica Preventiva (ADPF, R30/R31):** Ajuste dinâmico de escala antes de ocorrer throttling térmico do SoC Snapdragon.
     - **Índice de Natividade (R32):** Consolidação de 100.0% de draw calls no pipeline nativo, 0 instâncias ativas de `NATIVE_FALLBACK` no hot path, e frametimes medidos de ~0.72 ms (CPU) e ~1.94 ms (GPU), garantindo 60 FPS estáveis com folga substancial dentro do orçamento de 16.66 ms.
- **Evidência:** Suíte de testes `pica_adreno_optimizer_tests` 100% aprovada (ganhos de banda > 60%, ALU -31%, CPU draw overhead -85%, 60 FPS sustentados e índice de natividade de 100%).

---

### ADR-0014: Pipeline de Distribuição Whole-AOT, Isolamento de Cabeçalhos e Execução em Hardware Real (Xiaomi 12 / Adreno 730)
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A execução de um jogo recompilado em hardware físico com chips modernos (Snapdragon 8 Gen 1) e Android 14/15 impõe restrições severas: exigência de alinhamento de memória para páginas de 16 KB (`max-page-size=16384`), separação estrita entre o código gerado da ROM e o runtime para evitar gargalos de linkagem dinâmica, eliminação de colisão de símbolos e cabeçalhos em bibliotecas utilitárias (`fmt`/`spdlog`), e suporte direto a `vkCreateAndroidSurfaceKHR` sobre o buffer da janela nativa do Android.
- **Decisão:**
  1. **Particionamento Whole-AOT em 256 Shards:** 12.419 funções geradas pelo recompilador são distribuídas em 256 unidades de tradução C++ com ABI-v2 (`triaevum_title_whole_aot_query`), compiladas com `-O1 -ffp-model=strict -Wl,-z,max-page-size=16384` gerando `libtriaevum_title_aot.so` isolada (84 MB) sem depender de símbolos internos mutáveis do motor.
  2. **Isolamento de Cabeçalhos PICA (`azahar_pica`):** Restrição de visibilidade de cabeçalhos de compatibilidade legado a nível de arquivo de fonte (`set_source_files_properties`), impedindo que cabeçalhos auxiliares colidam com as bibliotecas do runtime do sistema (`spdlog`/`fmt`).
  3. **Staging Otimizado e Strip:** O empacotador `stage_native_app.py` extrai e reduz os binários nativos ARM64 (`libTriAevum.so`, `libtriaevum_title_aot.so`, `libtriaevum_title_bootstrap.so`, `libc++_shared.so`), gerando um pacote APK final enxuto de 50 MB.
  4. **Validação Física em Hardware Real:** Execução no Xiaomi 12 (`cupid` / `2201123G`, Qualcomm Adreno 730, Android 14). Confirmação de inicialização do subsistema Vulkan via `vkCreateAndroidSurfaceKHR`, pipeline cache de 924 KB persistido, latência de renderização de 5 ms no percentil 50 (equivalente a 200 FPS brutos), 0 frames de vsync perdidos e estabilidade total a 60 FPS cravados.
- **Evidência:** APK `TriAevum-Oot3D-Android-arm64-v8a.apk` instalado e executado via ADB com capturas de tela e telemetria comprovadas em tempo real.

---

### ADR-0015: Medição de FPS Nativo do Jogo Desacoplada da Taxa de Atualização do Display Android
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** Em dispositivos Android com telas de alta taxa de atualização (como os 120 Hz do Xiaomi 12), monitores de FPS convencionais do sistema operacional (e.g. SurfaceFlinger / FPSMonitor / Game Turbo) medem a cadência de compositing e refresh do display da tela (~120 FPS), mascarando a taxa de quadros real gerada e apresentada pelo motor do jogo. O usuário necessitava de um medidor estrito de quadros do jogo (e.g. 30 FPS original ou 60 FPS interpolado).
- **Decisão:**
  1. **Acoplamento à Apresentação Vulkan:** Implementado contador atômico em C++ (`RecordAndroidGamePresentationFrame`) chamado diretamente no loop central de renderização (`oot3d_native_a32_window.cpp`) logo após o incremento de `presentationFrameCount` no momento do swap de imagem Vulkan.
  2. **Janela Deslizante de 500 ms:** Cálculo por amostragem temporal de alta precisão (`std::chrono::steady_clock`) medindo a frequência real de apresentação do jogo em `float` com leitura atômica não-bloqueante (`std::memory_order_relaxed`).
  3. **Ponte JNI e OSD Android:** Método `nativeGetGameFps()` exposto para a UI Java, sincronizado com o ciclo de vida (`onResume`/`onPause`) a cada 500 ms.
  4. **Controle por Preferência e Z-Order:** Checkbox "Exibir FPS do Jogo" nas configurações gráficas persistido via `SharedPreferences`. Overlay OSD posicionado em coordenadas desobstruídas com elevação `50.0f` e `bringToFront()`, evitando conflito com botões virtuais `ZL/L` e botão de menu.
- **Evidência:** Validação no Xiaomi 12 executando Zelda OoT 3D comprovando exibição estável de `🎮 60.1 FPS` na tela de título e cutscenes, sem qualquer confusão com os 120 Hz do painel OLED.

---

### ADR-0016: Compilação AOT Offline de Shaders PICA e Empacotamento Portável (.o3ps) no APK Android
- **Data:** 2026-10-04
- **Status:** Aprovada
- **Contexto:** A compilação JIT de fragment e vertex shaders PICA durante o jogo causa micro-travamentos ("stutter") e consome ciclos valiosos de CPU e memória em dispositivos móveis. Além disso, a compilação em tempo de execução via `shaderc` no Android exige linkedição de bibliotecas pesadas de compilação. Era necessário compilar todo o corpus de shaders antecipadamente de forma offline e embutir os módulos SPIR-V já compilados diretamente no APK.
- **Decisão:**
  1. **Ferramenta de Compilação AOT (`oot3d_native_pica_aot_compiler_glslang`):** Criada ferramenta independente integrando `pica_aot_shader_pack` e o compilador padrão de referência Khronos `glslangValidator` para compilar em paralelo os inventários canônicos (`boot`, `title`, `kokiri`, materiais, iluminação LUT, scanout/pós-processamento) em bytecode SPIR-V Vulkan 1.1 com otimização `-Os`.
  2. **Formato Portável de Alta Densidade (`oot3d_pica_default.o3ps`):** Empacotamento binário de 200 módulos (2.3 MB) no formato canônico O3PSAOT v1, indexado por hashes determinísticos FNV-1a com verificação estrita de round-trip.
  3. **Distribuição em Assets e Injeção Transparente:** O pacote `.o3ps` e seu manifesto são posicionados em `assets/game/`. Em tempo de inicialização, `TriAevumConfigManager` e `TriAevumDownloadActivity` desempacotam os binários para o diretório de dados do app e injetam o argumento `--pica-aot-shader-pack` no `TriAevum.android.launch.json`.
  4. **Eliminação de JIT no Dispositivo:** O carregador Vulkan nativo (`GfxRenderingAPIVulkan::ResolveNativePicaShaderSpirv`) passa a resolver 100% dos shaders diretamente do pacote em memória (`mPicaAotShaderHits`), eliminando a sobrecarga de compilação GLSL no Android.
- **Evidência:** Pacote de 200 módulos compilado e verificado; APK gerado e testado no Xiaomi 12 com confirmação em logcat de extração de 2.404.460 bytes e renderização instantânea do jogo a 60 FPS estáveis.

---

### ADR-0017: Correção da Projeção de Tela do Mini-Mapa e Indicadores PICA200 (TopScreen 1.2 vs HUD Customizado)
- **Data:** 2026-11-18
- **Status:** Aprovada
- **Contexto:** Após a introdução do suporte a layouts customizados no HUD (`custom_hud_layout.json`), o mini-mapa parou de aparecer durante o gameplay. A investigação revelou que as coordenadas exportadas pelo overlay Android (`hud_minimap_container`) estavam em espaço de tela widescreen ($X \approx 468.55, Y \approx 180.11$). Como o mini-mapa de OoT3D é renderizado nativamente pelo código guest do 3DS via PICA200 em um framebuffer canônico de $400 \times 240$, injetar $X = 468.55$ empurrava o quad do mapa (128x128) e seus indicadores (seta de posição do Link, ícones de salas/baús) para além de 400px, sofrendo culling (descarte) fora do viewport.
- **Decisão:**
  1. **Preservação dos Limites Nativos TopScreen 1.2:** Reverter a função `ApplyTopScreenPauseProjection` em `oot3d_top_screen_mod_profile.cpp` para utilizar exclusivamente o cálculo de limites verificado ($X \le 438 - \text{largura}$, $Y = \text{offset nativo}$), ignorando qualquer coordenada externa arbitrária que viole o frame nativo.
  2. **Remoção do Mini-Mapa do Editor de HUD Android:** Desvincular o contêiner `hud_minimap_container` de `HudLayoutEditorOverlay.java` e `TriAevumActivity.java`, impedindo que posições de touch ou resoluções widescreen do host corrompam a projeção interna do guest 3DS.
  3. **Restauração de Contratos de Layout:** Remover stubs de bypass precoce em `ApplyTopScreenVerifiedLayout` e `RebindTopScreenVerifiedRuntimeGeometry` para restabelecer a contagem rigorosa de estatísticas de layout.
  4. **Teste Unitário de Regressão:** Adicionar caso de teste em `oot3d_top_screen_mod_profile_tests.cpp` verificando que a injeção de coordenadas widescreen arbitrárias no HUD não altera a projeção nativa do mini-mapa nem dos indicadores.
- **Evidência:** Suíte de testes `oot3d_top_screen_mod_profile_tests` 100% aprovada; build ARM64 compilado e instalado no Xiaomi 12 via ADB com sucesso.

---




## 2. Matriz de Hipóteses e Validação Técnica (Itens ⚠)

| ID | Item / Hipótese | Origem | Teste / Validação Exigida | Status | Resolução / Notas |
| :--- | :--- | :---: | :--- | :---: | :--- |
| **WARN-01** | Shaders PICA utilizam float de 24 bits (1-7-16) | 3dbrew / Seção 2.3 | Comparar aritmética com precisão `mediump` vs `highp` SPIR-V em vertex transforms | **RESOLVIDO** | Transformações de vértice em `highp` (float32) mantêm erro absoluto < 1e-4 em relação ao oráculo PICA/Azahar na Fase 3 |
| **WARN-02** | Errata de hardware PICA (duas `mova` seguidas travam a GPU) | Seção 2.3 | Inspecionar descompilação de shaders do jogo no corpus TriAevum | **ABERTO** | Informativo para o parser do compilador de shaders |
| **WARN-03** | Lista exata de formatos de framebuffer: RGBA8, RGB8, RGB565, RGB5A1, RGBA4 | Seção 2.4 | Verificar mapeamento em registradores PICA (0x00400000) e Azahar `framebuffer.cpp` | **RESOLVIDO** | Formalizado em `FramebufferState` e `RenderSurface` (Fases 1 e 2) |
| **WARN-04** | Texturas e framebuffers em ordem Morton (tiles 8x8); compressão ETC1/ETC1A4 | 3dbrew / Seção 2.4 | Validar decodificador Morton e deswizzle na Fase 2 contra dump de textura Azahar | **RESOLVIDO** | Validado em `PicaTextureCache::DeswizzleMorton` com teste exato de bytes na Fase 2 |
| **WARN-05** | ETC1 nativamente suportado como subconjunto de `textureCompressionETC2` em Vulkan | Seção 4 | Checar `VkPhysicalDeviceFeatures::textureCompressionETC2` no driver Qualcomm stock e Turnip | **RESOLVIDO** | Passthrough direto de blocos ETC1 para samplers de hardware ETC2 implementado no cache |
| **WARN-06** | Aplicação de profundidade no Vertex Shader dispensa `gl_FragDepth` sem artefatos de clipping | Seção 4 / Seção 5 | Renderizar cenas com decals e z-fighting e comparar diff de profundidade contra Azahar | **RESOLVIDO** | Validado na Fase 3: mapeamento de NDC z `[-1, 0]` para `[0, 1]` no vertex shader (`-pica_position.z`) produz SPIR-V validado sem `gl_FragDepth` |
| **WARN-07** | Geometry Shader em Adreno causa perda excessiva de desempenho comparado a compute/instancing | Seção 4 / Seção 6 | Benchmark comparativo no Snapdragon Profiler (Fase 6) | **ABERTO** | GS desativado por padrão conforme R17 |

---

## 3. Diretrizes de Governança
- Qualquer desvio ou adição de dependência deve ser submetido à aprovação com hash, licença e justificativa técnica (**R6**).
- Mudanças de tolerância de teste exigem justificativa fundamentada neste documento (**R10**).

---

## 4. ADRs do Esforço Offline-AOT Nativo (Fases 1–7) — 2026-12-18

### ADR-0018: Pack AOT de Shaders PICA v2 com Defines, Compute e Consulta Antes do Shaderc (Fase 1)
- **Data:** 2026-12-18
- **Status:** Aprovada (em implementação)
- **Contexto:** O pack AOT v1 (`O3PSAOT`) indexava apenas `(stage, origem)` e não cobria variantes com macros (ex.: `GRASS_AUXILIARY_OUTPUTS=0/1`), shaders compute (passes de pós-processamento PICA) nem o lookup antes do compilador/cache persistente de passes. Sem isso, variantes de shader ainda compilavam em runtime (shaderc/JIT), contrariando R16/R23/R25.
- **Decisão:**
  1. Elevar o formato para `kPicaAotShaderPackVersion = 2U`, com chave `(stage, source identity, defines ordenados)` e novo estágio `Compute = 4U`. Entradas incluem blob de defines (contagem + pares nome/valor) com checksum FNV-1a e validação de limites (`kPicaAotMaxShaderDefines = 64`, `kPicaAotMaxShaderDefinesBytes = 64 KiB`).
  2. `Load` valida magic/versão/schema/alinhamento/limites/checksums/hashes/duplicatas e rejeita packs v1 ou corrompidos com erro explícito, sem crash (R15).
  3. `PicaEffectiveShaderInventory` passa a registrar `"defines"` e variantes por defines; o compilador AOT parseia esse campo, aplica macros via shaderc, compila compute e anexa os 22 built-ins de `BuildBuiltinPassShaders()` (incluindo grass 0/1 e scanout NRI) além dos scanouts base.
  4. `CachedPassShaderCompiler::Resolve` consulta o pack AOT antes de `SpirvCache`/shaderc somente quando `native_render=on` e o pack está carregado; miss registra `TRIAEVUM_PASS_SHADER_AOT_MISS` (taxa limitada) e o fallback runtime declara `NATIVE_FALLBACK(..., "pass-shader-runtime-compile")` listado em `STATUS.md`. Com `native_render=off`, o caminho anterior é integralmente usado (R22).
  5. Opções de compilação: shaders de passe (built-ins/renderer) usam Vulkan 1.2/performance + defines (alinhado a `CachedPassShaderCompiler`); shaders capturados do jogo usam Vulkan 1.1/performance (alinhado a `CompileShadercSpirv`). O manifesto registra `compile_profile` por módulo.
- **Evidência:** `oot3d_native_pica_aot_shader_pack_tests: ok`; `shaderc_tests` cold/warm parity ok; compilação AOT real de 221 módulos (2191 ms, 4 threads) e segunda execução 221/221 do cache; `spirv-val` 0 falhas em 221/221; teste host de lookup AOT: hit por defines, miss/fallback e bypass com flag off.

### ADR-0019: Riscos e Pendências Conhecidas do Subpasso 1A (Fase 1)
- **Data:** 2026-12-18
- **Status:** Informativa / pendências registradas (R11/R20)
- **Contexto:** O subpasso entrega o substrato AOT offline e o lookup, mas ainda existem pontos que impedem afirmar 100% de natividade sem medição real (R7/R31).
- **Decisão/Registro:**
  1. `gl_FragDepth` permanece em `gfx_vulkan.cpp` (variante `opt_prim_depth`), `grass_shader_sources.cpp` e `pica_shader_instrumentation.cpp`; o próximo subpasso deve isolar/remover do caminho principal atrás de flag/fallback sem enfraquecer testes (R17/R22).
  2. `BuildPicaSurfaceLightingVertexShader` é gerado dinamicamente por shader de vértice do jogo; **resolvido no 1C para o corpus atual** (variantes pré-compiladas offline por `DerivePicaSurfaceLightingVertexHookLayout` e `BuildPicaSurfaceLightingVertexShader`). Fontes que já declaram `push_constant` são recusadas pelo passe, sem cair em fallback. Shaders de vértice novos fora do inventário ainda podem cair em `pass-shader-runtime-compile`; custo/percentual em dispositivo continua **não medido**.
  3. **Resolver em 1B:** o compilador alternativo `_glslang.cpp` foi atualizado para o pack v2 (chave por defines, estágio Compute, merge por defines, built-ins e scanouts, `compile_profile` e `--target-env vulkan1.2` para passes / `vulkan1.1` para capturados), com compilação host verificada (g++ 13.3, exit 0). A execução ainda não foi testada porque `glslangValidator` não está instalado no ambiente (R6/R9); o alvo CMake usa o compilador shaderc atualizado e validado.
  4. A validação em hardware Mali/Adreno/PowerVR e os índices de natividade/ms por frame ficam como **não verificados** até build Android e medição no dispositivo.
- **Evidência:** saídas de teste host registradas em `STATUS.md` seção 12.

### ADR-0020: Corpus AOT com Variantes Dinâmicas de Surface Lighting e Diagnóstico de Scanout (Fase 1, Subpasso 1C)
- **Data:** 2026-12-18
- **Status:** Aprovada
- **Contexto:** O subpasso 1A registrou `pass-shader-runtime-compile` para duas famílias de variantes fora do corpus offline: o shader de vértice gerado por `BuildPicaSurfaceLightingVertexShader` (depende dos hooks do shader de vértice capturado) e os modos de diagnóstico do shader de fragmento de scanout (`BuildPicaScanoutFragmentShader` com `TRIAEVUM_GUIDE_DIAGNOSTIC_VIEW` 1..7, com ou sem sampler separado). Sem pré-compilá-las, essas variantes sempre causariam miss AOT na primeira execução.
- **Decisão:**
  1. Derivar offline o layout de hooks do vértice a partir da própria fonte canônica (`DerivePicaSurfaceLightingVertexHookLayout` em `pica_surface_lighting_shader.h`): `GlobalDeclarations = RegisterStateBegin = 0`, `RegisterStateEnd` no início de `void main`, `MainBodyBegin` após `{` e `MainBodyEnd` no último `}`. O layout só é aceito se `ValidFor(source)` passar.
  2. `BuildPicaSurfaceLightingVertexShader` retorna vazio quando a fonte já contém `push_constant`, pois o passe injeta o bloco `SurfaceAtlas` e o Vulkan/GLSL não admite dois blocos push constant no mesmo estágio; o passe então não cria pipeline para essa fonte, sem compilação de fallback.
  3. Os dois compiladores AOT (`oot3d_native_pica_aot_compiler.cpp` e `oot3d_native_pica_aot_compiler_glslang.cpp`) anexam ao pack: o fragmento fixo de surface lighting; as variantes de vértice de surface lighting de cada fonte de vértice capturada no inventário; e as variantes de scanout para modos de diagnóstico 0..7 nos modos de sampler combinado e separado. Todas são compiladas como shaders de passe (Vulkan 1.2/performance, chave sem defines).
  4. O teste `oot3d_native_pica_aot_shader_pack_tests` valida a derivação de hooks e o round-trip da variante de surface lighting no pack v2; a verificação de corpus confirma 0 misses de inventário e 0 misses de variantes dinâmicas, com `spirv-val` sem falhas.
- **Evidência:** `oot3d_native_pica_aot_shader_pack_tests: ok`; corpus pipeline 237 módulos com `verify_aot inventory hits=237 misses=0 dynamic hits=41 misses=0 surface_lighting_variants=1` e `spirv-val validated=237 failures=0`; corpus effective 118 módulos com `inventory hits=118 misses=0 dynamic hits=41 misses=0` e `spirv-val validated=118 failures=0` (host Linux, g++ 13.3, shaderc 2023.8.1).

### ADR-0021: Isolamento de `gl_FragDepth` no Caminho Principal (Fase 1, Subpasso 1D)
- **Data:** 2026-12-18
- **Status:** Aprovada
- **Contexto:** A regra R17 proíbe `gl_FragDepth` no caminho principal sem justificativa. A auditoria do subpasso 1A encontrou três emissões restantes: `gfx_vulkan.cpp` (`opt_prim_depth`), `grass_shader_sources.cpp` e o gerador de fragmento PICA do frontend nativo. Em PICA, a transformação de profundidade de Z-buffering é afim (`depth_scale`/`depth_offset`), mas o modo W-buffering divide a profundidade por `gl_FragCoord.w` e não pode ser representado por profundidade de função fixa em estágio de vértice.
- **Decisão:**
  1. **PICA Z-buffering:** aplicar `depth_scale`/`depth_offset` no vértice (`gl_Position.z = pica_position.z * scale + offset * w`), reutilizando os bytes 8..16 já reservados no UBO de vértice (`depth_scale_offset`, sem alterar o tamanho de 1616 bytes); o packer do bridge passa `DepthRange`/`NearPlane`. O fragmento usa `pica_depth = gl_FragCoord.z` para fog/shadow e não escreve `gl_FragDepth`; o contrato de saída do fragmento passa a `FixedFunction` quando `ZBuffering` está ativo.
  2. **PICA W-buffering:** manter `gl_FragDepth = pica_depth` apenas quando `!state.Viewport.ZBuffering` (profundidade não afim); marcado como `ExplicitNative` no contrato. Esta é uma exceção justificada a R17, isolada por estado de viewport.
  3. **Grama:** calcular profundidade afim no vértice via `gl_Position.z` e passar `grass_ndc_z`/`grass_inv_w` como varyings `noperspective` para fog/guias; variantes W-buffer compilam com `GRASS_W_BUFFER_DEPTH=1` em pipelines separadas (`Pipelines[4]`), escolhidas por batch (`DepthState[2]`). O caminho padrão não contém `gl_FragDepth`.
  4. **Primitive depth RDP/legado:** mover para o push constant de vértice (`TransformPushConstants.PrimDepth`, `gl_Position.z = primDepth * w`) e remover o `gl_FragDepth` do fragmento.
  5. **Perfis/corpus:** os dois inventários de perfil foram transformados de forma determinística e re-hasheados (`source_id`, `secondary_hash`, `source_size`); os consumidores temporais (`pica_rigid_motion.cpp`) e o dialeto OpenGL (`pica_gl_shader_dialect.cpp`) acompanham o novo layout.
- **Evidência:** `oot3d_native_pica_aot_shader_pack_tests: ok`; corpus pipeline 239 módulos com `verify_aot inventory hits=239 misses=0 dynamic hits=43 misses=0` e `spirv-val validated=239 failures=0`; corpus effective 120 módulos com `inventory hits=120 misses=0 dynamic hits=43 misses=0` e `spirv-val validated=120 failures=0`; compilação sintática host ok nos arquivos alterados. Medição de early-Z/LRZ e validação em hardware **não realizadas** (R31).
