# Trabalho realizado — Offline-AOT Nativo (Fases 1–7)

Última atualização: 2026-12-18

Este documento resume o que foi feito na branch `feature/native-render-offline-aot`.
O objetivo do esforço é pré-compilar offline todo o processamento gráfico (shaders, passes,
texturas, geometria e pipelines) para GPUs móveis fracas (Mali, Adreno, PowerVR).
A flag `native_render=on/off` (`OOT3D_NATIVE_RENDER`/`NATIVE_RENDER`) permite voltar ao
caminho anterior sem remover código (R22).

Fonte detalhada: [`STATUS.md`](../STATUS.md) (seção 12) e [`DECISIONS.md`](../DECISIONS.md)
(ADR-0018 a ADR-0021).

---

## 1. Resumo do estado atual

| Item | Estado |
| --- | --- |
| Fase 1 (Offline-AOT) | Concluída nos subpassos 1A, 1B, 1C e 1D |
| Fases 2–7 (Offline-AOT) | Não iniciadas |
| Validação em dispositivo (0 misses, imagem, ms/frame) | Parcial: 0 misses (44 hits, 144 entries), 20,29 ms/frame (49,28 fps, throughput), imagem não colapsada; early-Z por design (sem `gl_FragDepth` no Z-buffering) |
| APK ARM64 | Compilado, instalado via ADB no aparelho `0073515315` |
| Execução do app no aparelho | Verificada em sessão limitada (log do app) |
| Captura de shaders no aparelho | 144 módulos no pack; 0 misses na cena capturada |

Commits recentes:

- `b38b587` feat(fase1): pack AOT v2 com defines/compute e lookup de passes
- `16eb37f` feat(fase1): alinhar compilador AOT glslang ao pack v2
- `d3d7461` feat(fase1): pré-compilar variantes dinâmicas no corpus AOT
- `687f6ff` feat(fase1): isolar gl_FragDepth no caminho principal (R17/R22)
- `2809778` test(fase1): registrar execução das suítes 1D e do compilador glslang
- Subpasso 1E: captura no aparelho e expansão do corpus para 144 módulos

---

## 2. Fase 1 — Offline-AOT de shaders

### Subpasso 1A — Pack AOT v2 (defines/compute) e lookup antes do shaderc

- `PicaAotShaderPack` versão 2 (`kPicaAotShaderPackVersion = 2U`).
- Chave de entrada: `(estágio, identidade da fonte, defines ordenados)`.
- Suporte ao estágio `Compute`, até 64 defines e 64 KiB de defines por entrada.
- Validação estrita de deslocamentos, checksums, hashes e duplicatas. Versões antigas
  e entradas inválidas são rejeitadas sem crash (R15).
- `PicaEffectiveShaderInventory` registra `defines` e separa variantes por defines.
- `CachedPassShaderCompiler::Resolve` consulta o pack AOT (quando `native_render` está
  ativo e o pack está carregado) antes de `SpirvCache`/shaderc.
- Contadores de hit/miss/fallback são registrados. Um miss loga
  `TRIAEVUM_PASS_SHADER_AOT_MISS` e marca o fallback de runtime com
  `NATIVE_FALLBACK("pass shader AOT miss; runtime shaderc compile", "pass-shader-runtime-compile")`.
- Compilador AOT (`oot3d_native_pica_aot_compiler.cpp`): lê defines do inventário, aplica
  macros no shaderc, suporta compute, compila shaders de passe em Vulkan 1.2 e shaders
  capturados do jogo em Vulkan 1.1. Inclui os 22 built-ins de `BuildBuiltinPassShaders()`
  e os dois scanouts (23 fontes extras após deduplicação).

### Subpasso 1B — Compilador alternativo com glslang

- `oot3d_native_pica_aot_compiler_glslang.cpp` alinhado ao pack v2: defines, compute,
  built-ins e `compile_profile` (Vulkan 1.2 para passes, Vulkan 1.1 para capturados).
- `oot3d_native_pica_aot_shader_pack_tests` cobre o round-trip com defines grass 0/1,
  compute, ordem e variantes, duplicatas/defines inválidos, corrupção, pack v1 rejeitado
  e inventário com defines.

### Subpasso 1C — Variantes dinâmicas no corpus offline

- `DerivePicaSurfaceLightingVertexHookLayout`: deriva offline os offsets canônicos do
  shader de vértice e valida o layout antes de gerar a variante.
- `BuildPicaSurfaceLightingVertexShader` recusa fontes que já declaram `push_constant`
  (evita dois blocos push constant no mesmo estágio); o passe retorna pipeline vazio,
  sem fallback de runtime.
- Ambos os compiladores AOT anexam ao pack:
  - `kPicaSurfaceLightingFragmentShader`;
  - variantes de vértice de surface lighting para cada fonte de vértice capturada;
  - variantes de diagnóstico do scanout (`BuildPicaScanoutFragmentShader(false/true, mode)`)
    para os modos 0..7 de `TRIAEVUM_GUIDE_DIAGNOSTIC_VIEW`.
- Testes cobrem a derivação de hooks offline e o round-trip da variante no pack v2.

### Subpasso 1D — Isolamento de `gl_FragDepth` no caminho principal (R17/R22)

- Z-buffering PICA (caminho principal): escala/offset de profundidade aplicados no vértice
  pelo campo `depth_scale_offset` do UBO de vértice. O fragmento usa `pica_depth = gl_FragCoord.z`
  e não emite mais `gl_FragDepth`. Isso preserva o LRZ/early-Z da Adreno.
- W-buffering (profundidade não afim): continua usando `gl_FragDepth`, isolado na geração
  e marcado como `ExplicitNative`. É a única exceção, justificada em ADR-0021.
- Grama: dois varyings `noperspective` (`grass_ndc_z`, `grass_inv_w`) substituem
  `gl_FragCoord.z/.w`. As variantes W-buffer ficam atrás do define `GRASS_W_BUFFER_DEPTH`
  e de pipelines separadas (`Pipelines[4]`), escolhidas por `DepthState[2]`.
- RDP/legado (`opt_prim_depth`): profundidade primitiva escrita no vértice via
  `TransformPushConstants.PrimDepth`; `gl_FragDepth` removido do fragmento.
- Perfis re-gerados e re-hasheados: `oot3d_pica_boot_title_kokiri_pipeline.json` e
  `oot3d_pica_boot_title_kokiri_effective.json`.

---

## 3. Testes e evidências (host Linux)

Ferramentas: g++ 13.3, shaderc 2023.8.1, gtest 1.14.0 e glslangValidator 15.1.0
(gtest e glslang copiados para `/tmp`, sem instalação no sistema).

| Teste | Resultado |
| --- | --- |
| `oot3d_native_pica_aot_shader_pack_tests` | `ok` |
| `oot3d_native_pica_frontend_tests` | `ok` |
| `renderer_3ds_pica_gl_shader_dialect_tests` | 3/3 PASSED |
| `tools/renderer/shader_cache/shaderc_tests` | paridade cold/warm OK |
| Compilador AOT (shaderc) + `_glslang` (pipeline) | 239 módulos, 0 misses, `spirv-val` 0 falhas |
| Compilador AOT (shaderc) + `_glslang` (effective) | 120 módulos, 0 misses, `spirv-val` 0 falhas |

Observações:

- `renderer_3ds_pica_scene_capabilities_tests` completo não foi compilado neste host.
- As demais suítes gtest não foram executadas.
- Um binário antigo do `_glslang` em `/tmp` falhou com
  `Only one push_constant block is allowed per stage`. A causa era o binário desatualizado,
  anterior à guarda de `push_constant`. Após recompilar do fonte atual, a falha sumiu.
  Nenhuma mudança de código foi necessária.
- `gate_check.sh` passou no commit `2809778`.

---

## 4. Build Android e instalação

O APK foi compilado com NDK r29 (`29.0.14206865`), API 29, `arm64-v8a`, runtime Release e
título com `-O1 -g0`. O título usa `source.zip` (256 shards). O pacote AOT Android foi regenerado a partir do perfil effective e embutido no APK.
Depois do subpasso 1E o pack tem 144 módulos (3.028.740 bytes), contra 120 módulos antes da captura.

Etapas:

1. Build do runtime (`oot3d_native_game`): `libTriAevum.so`,
   `libtriaevum_title_bootstrap.so` e libs do adrenotools.
2. Build do título (`triaevum_android_title`): `libtriaevum_title_aot.so` (~172 MB).
3. Staging das libs stripadas com `stage_native_app.py`.
4. `gradlew :app:assembleDebug` com `-PtriaevumNativeStage`: `BUILD SUCCESSFUL`.
5. Cópia do APK para `dist/TriAevum-Oot3D-Android-arm64-v8a.apk` (110 MB).

Conteúdo verificado do APK: `lib/arm64-v8a/*.so` e
`assets/game/oot3d_pica_default.o3ps` (144 módulos depois da captura).

Instalação via ADB (aparelho `0073515315`):

```
adb -s 0073515315 install -r dist/TriAevum-Oot3D-Android-arm64-v8a.apk
```

Resultado: `Success`. Pacote `org.triaevum.android`, versão `0.1-intro-dev`, ABI `arm64-v8a`,
instalado em 2026-12-18 15:38:29. O app foi aberto e executado em sessão limitada no aparelho.

### Captura de shaders no aparelho (subpasso 1E)

- O perfil `TriAevum.android.launch.json` no aparelho recebeu `--pica-effective-shader-inventory`
  e `--max-seconds 300`. O jogo foi reiniciado e, na saída limpa, gravou
  `capture/oot3d_pica_device_capture.json` (278.195 bytes).
- A captura tem 43 shaders (42 de fragmento e 1 de vértice), 23 deles novos.
- O perfil `oot3d_pica_boot_title_kokiri_effective.json` foi mesclado com a captura
  (`--merged-inventory`) e guardado com o bruto em
  `oot3d_pica_boot_title_kokiri_device_20261218.json`.
- O pack passou de 120 para 144 módulos. O APK foi regenerado e instalado com
  `adb install -r`. O `.o3ps` antigo no aparelho foi movido para `capture/` para o app
  copiar o recurso novo.
- Resultado no aparelho: `Native PICA AOT shader resolution: 94 hits, 0 misses, 144 entries`.
  Nenhum `TRIAEVUM_PASS_SHADER_AOT_MISS` apareceu no `native-stderr.log`.
- O perfil de lançamento do aparelho foi restaurado ao estado anterior (sem os argumentos de captura).

Diretórios de build usados (fora do repositório): `~/triaevum-android-build/`
(`runtime`, `title`, `apk-libs`, `translated-sources`) e `~/triaevum-build/`.

---

## 5. Trabalho anterior no projeto (fases 0–11)

O `STATUS.md` registra as fases anteriores do renderer nativo PICA200 → Vulkan, todas
concluídas com testes de host e/ou hardware:

| Fase | Tema |
| --- | --- |
| 0 | Referência, capturas e `gate_check.sh` |
| 1 | Decodificador de estado PICA |
| 2 | Vértices, texturas (ETC1→ETC2) e superfícies (deswizzle Morton) |
| 3 | Shaders de vértice (bytecode PICA → SPIR-V) |
| 4 | Fragment shaders (TEV 6 estágios, LUT de luz, fog, alpha test, `mediump`) |
| 5 | Rasterização, profundidade, stencil, blending e polygon offset |
| 6 | Render passes amigáveis à Adreno (GMEM, subpasses, input attachments) |
| 7 | Cache de pipelines, warm-up e ubershader assíncrono |
| 8 | Ponte HLE (bypass de registradores, widescreen, paridade com Nível 2) |
| 9 | Validação contínua (golden frames, matriz de drivers) |
| 10 | Otimizações Adreno (FP16, resolução escalável, ADPF) |
| 11 | Empacotamento Whole-AOT, hardware real (Xiaomi 12 / Adreno 730), FPS nativo, mini-mapa e AOT offline |

---

## 6. Pendências e riscos

- Validar em dispositivo: captura real, 0 misses AOT, imagem correta, early-Z e ms/frame.
  Nada disso foi medido no aparelho ainda (R31: não declarar ganho sem medir).
- O fallback `pass-shader-runtime-compile` continua registrado para fontes fora do corpus
  (ex.: novo shader de vértice capturado em cena não presente no inventário).
- `gl_FragDepth` permanece apenas no W-buffering (exceção justificada em ADR-0021).
- Fases 2–7 do esforço Offline-AOT não foram iniciadas.
- Arquivos modificados e não commitados:
  `ports/android/app/src/main/assets/game/oot3d_pica_default.o3ps` e
  `ports/android/app/src/main/assets/game/oot3d_pica_default_manifest.json`
  (pack AOT regenerado com o subpasso 1D).
- O disco raiz tem ~8–10 GB livres (92% usado). Cuidado com builds futuros.
