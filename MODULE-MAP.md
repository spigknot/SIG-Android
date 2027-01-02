# MODULE-MAP — inventário de arquivos do SIG Android

## Rotas por tarefa

| id | Pedido/sinônimos | Primeiro arquivo | Prova/teste ou guia |
|---|---|---|---|
| stt | Microfones, gravação, REST, WebSocket, lote | [RemoteSttActivity](app/src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt) | [Guia](docs/validation/STT_ACCEPTANCE.md) |
| modelos | Seletores e configuração dos modelos | [ModelSettingsActivity](app/src/main/java/br/gov/sp/pcsp/launcher/ModelSettingsActivity.kt) | [Guia](docs/validation/STT_ACCEPTANCE.md) |
| provedores | Idioma, chaves e provedores | [TranscriptionModelStore](app/src/main/java/br/gov/sp/pcsp/launcher/TranscriptionModelStore.kt) | [Guia](docs/validation/STT_ACCEPTANCE.md) |
| relatorio | Exportação HTML e TXT | [TranscriptionReport](app/src/main/java/br/gov/sp/pcsp/launcher/TranscriptionReport.kt) | [Guia](docs/validation/STT_ACCEPTANCE.md) |
| whisper | Whisper, áudio ao vivo, ORT, NPU | [RemoteSttActivity](app/src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt) | [Guia](docs/agents/native-package.md) |
| granite | Granite e NAR | [GraniteActivity](app/src/main/java/br/gov/sp/pcsp/launcher/GraniteActivity.kt) | [Guia](docs/agents/native-package.md) |
| texto | Tradução e Hy-MT2 | [TextoActivity](app/src/main/java/br/gov/sp/pcsp/launcher/TextoActivity.kt) | [Guia](docs/agents/native-package.md) |
| ffmpeg | Conversão de mídia | [FfmpegActivity](app/src/main/java/br/gov/sp/pcsp/launcher/FfmpegActivity.kt) | [Guia](docs/agents/native-package.md) |
| nativos | Pacotes nativos, QAIRT e R2 | [NativeDependencyManager](app/src/main/java/br/gov/sp/pcsp/launcher/NativeDependencyManager.kt) | [Guia](docs/agents/native-package.md) |
| versao | Versão, atualização e release | [AppUpdateChecker](app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt) | [Guia](UPDATE.md) |
| harness | Mapas, testes e validação | [Gate](scripts/validate-agent-harness.ps1) | [Contrato](docs/agents/validation.md) |

## Manutenção do roteador

<!-- code-map:begin -->
**Mapa de código (roteador curado).** Tabela completa: [Rotas por tarefa](MODULE-MAP.md#rotas-por-tarefa). Leia só ela: heading e primeiras ~40 linhas — nunca o `MODULE-MAP.md` inteiro.

- Ache a rota pelo pedido/sinônimo; abra só o primeiro arquivo e a fatia do dono/teste.
- Confirme pelo símbolo e pela prova/teste citados na própria linha.
- Sem rota? Inventário por área (`#a`–`#f`) e grep pelo heading ou termo, nesta ordem.
- Manutenção: `pwsh -File scripts/check-code-map.ps1 -Sync`; o gate bloqueia drift.
<!-- code-map:end -->

Bússola do pacote `app/src/main/java/br/gov/sp/pcsp/launcher/`. O projeto é um
**pacote plano** (sem subpastas), então o nome do arquivo é a única pista de onde
mora o quê — este mapa é o índice que o código não tem.

**Como usar:** ache o arquivo pelo nome; a área diz o papel dele e as regras
transversais dizem o que **não** pode entrar. Antes de criar arquivo novo, veja
"Adicionar arquivo novo" no fim.

**Fonte da verdade:** o índice do Git (`git ls-files`). **Verificador:**
`scripts/check-module-map.ps1`, executado pelo gate
(`scripts/validate-agent-harness.ps1`) e pelo pre-commit. Arquivo de produção
fora deste mapa **bloqueia o commit**, e todo fonte listado precisa de um bloco
KDoc (`/** ... */`) acima da primeira declaração de topo — sem ele, o commit
também é bloqueado.

## Regras transversais (valem para todo arquivo)

1. **Segredo nunca no código.** Chave de API é digitada pelo usuário e fica em
   prefs (`ApiKeyStore`, `GrokApiSettings`, `ImeiApiSettings`). Nada de chave em
   fonte, teste, log ou relatório.
2. **Seam puro (área C) não tem Android.** Não importa `Context`, não abre
   Activity, não faz HTTP: recebe tudo por parâmetro e devolve valor. É o que
   permite testar sem aparelho.
3. **Activity (área A) = UI + estado de tela + chamada externa.** Regra testável
   vai para um seam (área C) — ver `AGENTS.md`.
4. **Store (área E) só lê/escreve estado persistido.** Não contém UI nem regra de
   transcrição/FFmpeg.
5. **Sem arquivo genérico.** `Utils.kt`, `Helpers.kt`, `Common.kt` não entram: se
   a responsabilidade não cabe em uma linha, o arquivo está mal desenhado.

<a id="a"></a>
## A. Telas (Activities) — UI

| Arquivo | Responsabilidade |
|---|---|
| `MainActivity.kt` | Tela inicial: menu de ferramentas, compartilhar localização, atalhos. |
| `ToolsActivity.kt` | Lista de ferramentas e limpeza de cache temporário. |
| `CalculatorToolsActivity.kt` | Hub das calculadoras (RG, IMEI). |
| `RgCalculatorActivity.kt` | Calculadora de dígitos RG/CPF. |
| `ImeiCalculatorActivity.kt` | Calculadora/consulta de IMEI (Luhn, API, histórico). |
| `ImeiSettingsActivity.kt` | Configuração da consulta de IMEI. |
| `ApiKeysSettingsActivity.kt` | Chaves de API: digitação, máscara, importação. |
| `AdvancedSettingsActivity.kt` | Configurações avançadas: paralelismo e tabela de keywords. |
| `ModelSettingsActivity.kt` | Servidores/modelos de texto e transcrição. |
| `LocalAsrModelsActivity.kt` | Tela de modelos locais por categoria: downloads simultâneos, instalação, threads por modelo e tabela de testes. Cards vêm de `LocalAsrModelCards` (Whisper só com a trava ligada por parâmetro). INT-4A §3.1: cartões Whisper por runtimeEnabled, estado de WhisperLocalRouteFacts, Rotas no lugar de Threads, sem baixar/excluir/recomendar; progresso pela chave do modelo. INT-26: fatos de NPU/turbo/float e aviso do cartão passam o SoC do aparelho (SM8550 × SM8850). |
| `ModelControls.kt` | Estilo compartilhado de botões e opções de modelos no instalador, configurações e lote. |
| `PromptsSettingsActivity.kt` | PROMPTS: abas Histórico/Oitiva, editores System/User independentes, criação por +, importação e atualização R2. |
| `RemoteSttActivity.kt` | **HOTSPOT**: transcrição remota REST + ao vivo (WS) e Ocorrência; UI e orquestração. INT-4A §2.1: indicador do Whisper só vale para a sessão do Whisper; outra tarefa o limpa. INT-40: também agenda a checagem de fala para o definitivo com texto (4 s, fora da thread principal), entrega veredito/tempo/intervalo ao recibo e informa trechos para conferir no status final sem esconder falha ou falta de texto. INT-41: antes de Histórico, Oitiva e Partes, o texto atual da caixa passa por `TranscriptReviewWarnings`; com aviso, diálogo com "Conferir" (foca o primeiro trecho) e "Gerar assim mesmo" (segue o fluxo de hoje); um diálogo por token, pergunta restaurada na recriação e descartada na saída, sem alterar texto ou prompts. |
| `GraniteActivity.kt` | Transcrição/geração local com Granite (STT/TTS) + assistente. |
| `LocalVad.kt` | Menus e filtro PCM local compartilhados por Transcrição e Whisper. |
| `WhisperSelectors.kt` | Política de seleção de motor e hardware do Whisper: sem escolha salva vale a melhor rota pronta (`NPU` com o v3 → `NPU→CPU` com o v2/v3 → `CPU`); com escolha salva, a escolha se pronta, senão `CPU`. O hardware de um job sai do modelo **efetivo** (`effectiveParaModelo`/`modeloEfetivoDoBotao`), nunca do modelo do botão (R124). |
| `WhisperNpuModelos.kt` | R129/T03: contrato unificado de admissão da NPU por **modelo** (tiny/base FP16 80 mel com K/V cruzadas no encoder; small W8A16 80 mel com projetor; turbo W8A16 128 mel v2/v3), rotas por SoC (menores só CPU ou NPU; `NPU→CPU` só no turbo), leitura de manifesto por papel **e** extensão (recusa duplicata/ausência/troca de modelo/hash), semântica 198/199/200 do cache, chave de sessão por modelo/versão/hash/rota e plano de download com bytes reais. Puro: sem Android, sem I/O. INT-26: contrato pelo par modelo × SoC (`ArtefatoSoc`: arquitetura, versão, ZIP, SHA, arquivos e rotas próprios; SM8850/81 oferece NPU em Tiny/Base/Small 2G/Turbo; o híbrido do Turbo só existe no SM8550). Manifesto SM8850 exige `soc` e `htp_arch` contra o contrato; legado SM8550 sem esses campos continua aceito só no SM8550; URL/chave/plano por SoC. |
| `WhisperNpuInstalador.kt` | R129/T03b: instalação do pacote NPU por **modelo** em regra pura — plano/URL/SHA do ZIP pelo contrato, verificação de transporte, manifesto e conteúdo, destino e staging por chave `modelo|versão` (uma sessão nunca abre o pacote de outro modelo). Não baixa, não extrai, não escreve: o chamador Android faz I/O. |
| `WhisperNpuFloatPacote.kt` | R129/T03c: manifesto do pacote NPU **float** (tiny/base) no produto — descritores de tensor/grafo (`NpuTensor`, `NpuGrafo`, `NpuArquivo`) e `PacoteFloat`, porte do laboratório da R128. A política continua em `WhisperNpuModelos`; aqui só se lê o contrato de tensores que o backend monta. |
| `WhisperNpuFloatQuant.kt` | R129/T03c: conversão float16/float32/int32 e máscara causal do pacote float (porte da R128, sem escalas — o pacote float não é quantizado). |
| `WhisperOrtHtpFloatBackend.kt` | R129/T03c: backend **float** da rota NPU do produto — encoder EPContext entrega as K/V cruzadas ao decoder (sem projetor), cache self 200/199, realimentação direta e `melBinsDetectados` do manifesto. Sem rota `NPU→CPU` nos menores: o guarda de fim de cache falha com motivo em vez de trocar de rota em silêncio. |
| `WhisperNpuFloatPacotes.kt` | R130/T03: pacote NPU **instalado por modelo** (FP16 do tiny/base em `<no_backup>/whisper-npu-float/<modelo>/<versão>`, W8A16 do small em `<no_backup>/whisper-npu-w8a16/<modelo>/<versão>`) — responde `Pronto`/`Ausente`/`Invalido` com manifesto do contrato, bytes e SHA-256 (hash uma vez por processo). É o que o despacho consulta para escolher CPU ou NPU; não baixa, não extrai, não apaga. INT-26: raiz e memo por modelo × SoC (`<TIPO>/SM8850/<modelo>/<versão>`; SM8550 inalterado), estado/pronto/bytes resolvidos por artefato do SoC. |
| `WhisperNpuFloatInstalador.kt` | R130/T02: instalação do pacote NPU **por modelo** — trava por pacote, reserva de espaço (ZIP + conteúdo do diretório central + margem) **antes** do download, cancelamento cooperativo, extração em staging com guarda de zip-slip/limite de entradas/deduplicação de nomes, manifesto e conteúdo por papel/tamanho/SHA, derivados `-i16` do `small`, e promoção atômica por `WhisperNpuPromocao` com rollback verificado. CPU explícita nunca inicia download. INT-26: instala pelo artefato do SoC (URL/tamanho/SHA/arquivos próprios) com seam sem Android `instalarEm(cacheDir,noBackupDir,modelo,soc,zipLocal)` para o teste JVM dos quatro ZIPs reais; derivados pelos papéis dos grafos do manifesto (2 no Small 2G). |
| `WhisperNpuFalha.kt` | R133/T02 (B4): classificação da falha da rota NPU por **fase** (`CARREGAR_RUNTIME`, `ABRIR_GRAFO`, `RODAR_GRAFO`) e por **tipo** do `Throwable` — nunca por substring da mensagem. Falha de runtime vai para a chave própria `falhas:runtime` (não desliga modelo); falha de grafo continua sendo do pacote, mesmo com caminho do QAIRT na mensagem. |
| `WhisperNpuPromocao.kt` | R130/T02: promoção atômica do pacote em regra PURA (porta de disco injetável) — rename do anterior para backup, rename do staging para destino, verificação completa com o anterior ainda presente, rollback verificado e descarte do backup só depois da aprovação; nunca apaga o anterior para vencer falha de rename nem copia para o destino ativo. Traz a conta de espaço (ZIP + extração + backup + margem). |
| `WhisperNpuIdentidade.kt` | R130/T02: identidade do artefato **NPU** (`modelo|SoC|versão|SHA do ZIP`), separada da identidade do pacote ORT (tokenizer/vocab/config e arquivos da CPU). É a chave da sessão em cache, da memória de falhas e do recibo; identidade incompleta não abre HTP. |
| `WhisperNpuPacoteQuant.kt` | R130/T03: manifesto do pacote **W8A16** (`sig-whisper-npu-pacote/v1`) no produto, com os **três grafos** do `small` (encoder, projetor, decoder) — 80 mel, cache self e K/V cruzadas `UFIXED_POINT_8` com offset publicado −128, máscara `UFIXED_POINT_16` com offset −65535, passagem direta onde o encoding coincide e requantização declarada onde não coincide. Recusa com motivo estável (`RecusaManifesto`). INT-26: variante de DOIS grafos (`cruzadasNoEncoder`, SM8850 Small: o encoder devolve as 24 K/V cruzadas direto ao decoder, sem projetor; recusa `projetor_indevido`/variante divergente), lê escala/offset dos tensores do manifesto; três grafos do SM8550 intactos; wrapper localizado por extensão `.onnx` e contexto por `.bin`. |
| `WhisperNpuQuant.kt` | R130/T03: (des)quantização pelos encodings do manifesto — faixas QNN (unsigned 0..255/0..65535, signed), os dois sinais do offset (+31745 do produto x −31745 do contexto), ida e volta por tensor. Puro: sem Android, sem I/O. |
| `WhisperNpuWrapperI16.kt` | R130/T03: reescreve o wrapper EPContext do pacote publicado (`UINT16` → `INT16`, mesmo padrão de bits, mesmo tamanho) porque o ORT 1.29 Java não tem `OnnxJavaType.UINT16`. Só o campo `elem_type` de `graph.input`/`graph.output` muda; leitor de protobuf mínimo e nomes de IO para conferência. |
| `WhisperNpuDerivados.kt` | R130/T03: gera e confere os wrappers `-i16` derivados em `.i16/`, dentro do diretório do pacote e **sem** tocar nos bytes originais; marcador com SHA do original e do derivado, ativação por rename e conferência barata usada pela rota antes de abrir HTP. INT-26: papéis dos wrappers vêm dos grafos do pacote (2 no Small 2G, 3 no SM8550); versão lida do manifesto (`PacoteQuant.versao`). |
| `WhisperNpuSnapshot.kt` | R132/T02: SNAPSHOT verificado do diretório de um pacote NPU — congela a geração do diretório (caminho, mtime, contagem de arquivos), o manifesto do contrato, o SHA-256 **inteiro** de cada item e o SHA de cada derivado `-i16`, e relê a geração no fim: diretório que muda durante a leitura é recusado com causa tipada (`GERACAO`). Traz `IdentidadeArtefato`, com o SHA completo na chave interna (a forma curta é só apresentação), usada por admissão, abertura, lease e contador de falhas. INT-26: identidade com `variante` (`modelo|SoC|vversão|variante|SHA`) e snapshot guarda variante/htp_arch; verifica manifesto/arquivos pelo artefato do SoC (SM8850/81 × SM8550/73). |
| `WhisperOrtHtpSmallBackend.kt` | R130/T03: backend NPU do `small` — encoder → projetor → decoder (24 K/V cruzadas), 80 mel, cache `UFIXED_POINT_8`, realimentação direta com ping-pong de reserva e logits pelo encoding do manifesto. No fim das 199 posições lança `WhisperOrtCapacidadeExcedida` (capacidade esperada, não falha de HTP). INT-26: suporta a variante de dois grafos do SM8850 (saídas do encoder por nome → 24 K/V cruzadas direto no decoder, sem sessão de projetor), preservando o caminho de três grafos do SM8550. |
| `FfmpegActivity.kt` | Hub das ferramentas FFmpeg. |
| `FfmpegConvertVideoActivity.kt` | Seleção, presets, estimativa e exportação do conversor de vídeos. |
| `VideoConversion.kt` | Regras puras de conversão: geometria, bitrate, presets, estimativas e argumentos. |
| `VideoConversionEngine.kt` | Sondagem e conversão assíncrona por sessão FFmpeg, cancelamento e saída temporária. |
| `FfmpegCutActivity.kt` | Cortar vídeo. |
| `FfmpegJoinVideosActivity.kt` | Juntar vídeos. |
| `FfmpegExtractAudioActivity.kt` | Extrair áudio. |
| `FfmpegInsertAudioActivity.kt` | Inserir áudio em áudio, seleção de faixas e prévia com os efeitos escolhidos. |
| `FfmpegRotateVideoActivity.kt` | Girar vídeo. |
| `FfmpegCleanAudioActivity.kt` | Limpar/melhorar áudio. |
| `TextoActivity.kt` | Ferramenta Texto: tradução Hy-MT2 no aparelho (modelos, backend, log). |

<a id="b"></a>
## B. Views customizadas

| Arquivo | Responsabilidade |
|---|---|
| `FfmpegRangeSlider.kt` | Slider de intervalo (início/fim) do corte. |
| `FfmpegWaveformView.kt` | Forma de onda + seleção de trecho. |
| `FfmpegJoinTimelineView.kt` | Timeline da junção (clipes + miniaturas). |
| `FfmpegJoinPlaybackTimelineView.kt` | Timeline de reprodução do preview da junção. |
| `FfmpegInsertAudioTimelineView.kt` | Timeline da inserção de áudio. |
| `FfmpegPreviewOverlayView.kt` | Seleção de área e gestos (zoom/arrasto) do player FFmpeg. |
| `FfmpegPreviewSeeker.kt` | Buscas precisas agrupadas no MediaPlayer e descarte de callbacks do player. |
| `AppVersionTextView.kt` | TextView com a versão do app. |
| `SystemBars.kt` | Extensão para system bars / edge-to-edge. |

<a id="c"></a>
## C. Regra pura (seams sem UI/Activity)

| Arquivo | Responsabilidade |
|---|---|
| `FfmpegPreviewSeekQueue.kt` | Destino mais recente, debounce e serialização das buscas da prévia. |
| `WhisperPartialText.kt` | INT-12 §3: regra única do texto visível de resultado parcial do Whisper (`classificar`/`resultado`/`falhaDoMotor`) — faltou texto, só não confirmadas, desconhecido e a frase de "Refinar gravação" só quando o botão é oferecido; o detalhe técnico fica no outcome/recibo/log. |
| `TranscriptReviewWarnings.kt` | INT-41: seam puro do aviso antes de gerar documento — reconhece por linha inteira a marca da INT-40 e os intervalos sem transcrição do ao vivo pelo servidor e do Whisper, conta os trechos, devolve o offset do primeiro e a mensagem (geral × só intervalo); também é o dono dos formatadores que os criadores usam. Sem estado/preferência: apagar a linha conta como conferido. |
| `WhisperRetomadaDedupe.kt` | INT-34: junção da retomada após repetição — corta do texto novo a reescuta do maior sufixo de ≥4 palavras dentro dos primeiros 16 tokens e 8,0 s; estima tempos de palavra dos segmentos fechados do ORT; puro, sem texto em log. |
| `SttResponseParsers.kt` | Parsing das respostas STT (REST, SSE e WS). |
| `GeminiSttProtocol.kt` | Contratos puros Files/Interactions/Live do Gemini Transcribe. |
| `SttRequestBuilders.kt` | Contratos de requisição REST/WS por provedor (URL, header, form). |
| `SttLanguageSettings.kt` | Regras de idioma por provedor STT. |
| `SttDiarization.kt` | Regras de diarização por provedor/modo. |
| `LocalAsrCatalog.kt` | Catálogo fechado ASR local/remoto por finalidade: IDs da matriz, títulos e descritores offline/online instalados. INT-1: 8 IDs do Whisper local (4 modelos × branco/vermelho) atrás da única trava `WHISPER_PRODUCT_ENABLED=false` (Só testes ligam por parâmetro); `local.*` desconhecido falha fechado (`UNKNOWN_LOCAL`, backend `unknown-local`, nunca API/servidor/nemotron). |
| `WhisperLocalCatalog.kt` | INT-1: modelos Whisper local (Tiny/Base/Small/Large V3 Turbo), IDs `local.whisper-*` e `-stream`, títulos iguais nas duas listas, modelo ORT/ggml correspondente e mapeamento ID→modelo. INT-9 §3: `WhisperTinyPrecisionWarning` (texto e regra do aviso de precisão, só no Tiny, em qualquer rota; as duas telas usam o mesmo seam). |
| `WhisperModelWarnings.kt` | INT-11 §4: avisos vermelhos do Whisper em um lugar só e regra pura (`card`/`detailHeader`, por modelo e NPU compatível; `routeWarning`, linhas de rota com limitação importante e `null` para rota sem limitação). Só texto/visibilidade: não bloqueia, não troca rota nem preferência. INT-26: `cardSm8850`/`routeWarningSm8850` — avisos sem números de velocidade medidos no SM8550; cartão vermelho continua nos quatro modelos. |
| `WhisperLocalRoutes.kt` | INT-1 §3.3: regra pura das 4 rotas (whisper.cpp/ORT CPU/ORT NPU/ORT HYBRID) por modelo, estados pronta/não instalada/incompatível com motivo, pacotes e compartilhados (QAIRT/Silero/ORT/nativos), escolha sem eleição e sem troca silenciosa. INT-4 §4: `WhisperInstallPlanner` (plano de instalação deduplicado, pacote compartilhado uma vez, rota incompatível sem download) e `WhisperRemovalPlanner` (remoção de rota/modelo com compartilhado em uso mantido, modelo em uso recusado e aviso dos dois microfones). INT-4A §2.2: remoção só segura por rota instalada, nativos/Silero nunca saem, QAIRT só sem rota NPU instalada, `allowed=false` com motivo quando nada libera. INT-26: rota ORT HYBRID fica INCOMPATIVEL no SM8850 (só HTP de ponta a ponta no Turbo). |
| `WhisperLocalInstall.kt` | INT-4 §4.3: download do ggml retomável/cancelável com SHA-256 conferido antes de ativar (`WhisperGgmlDownload`) e motivos claros das falhas de instalação (`WhisperInstallFailure`). |
| `WhisperLocalRouteFacts.kt` | INT-1: coleta Android dos fatos das rotas via conferências rápidas (`estadoRapido`/`instalado`/`conferenciaRapida`/`prontoRapido`, ggml por tamanho, QAIRT/nativos/Silero); nunca abre nem altera `active`. INT-4A §3: `packageFactsWithSizes` com tamanhos reais para a tela/planos. INT-26: estado do pacote NPU e bytes do plano resolvidos pelo SoC do aparelho (`facts.socModel`). |
| `WhisperLocalInstallOrchestrator.kt` | INT-4A §3.3: orquestrador único do plano de instalação — um instalador por tipo (nativos/Silero, ggml, ORT+install, QAIRT, NPU Turbo, NPU FP16/W8A16), cancela entre pacotes mantendo os concluídos, falha para a fila com motivo e confere os fatos de novo no fim. |
| `WhisperLocalAndroid.kt` | INT-4A §3.3/§3.4: ponte Android dos instaladores reais e da remoção (ggml, versões ORT por `removerVersao`, NPU, QAIRT; nunca nativos/Silero), fatos com tamanhos, espaço e QAIRT de outro motor/página antiga. INT-4B §2.4: `needByVolume`/`spaceFor` com as contas dos instaladores (nativos ZIP+extração, cópia do ORT, NPU Turbo) e `startInstallJob` compartilhado pelo detalhe/cartão. INT-26: espaço, instalação e remoção NPU pelo SoC do aparelho (raiz `SM8850` própria; SM8550 inalterado). |
| `WhisperBenchmark.kt` | INT-4B §5.2: benchmark do Whisper com os motores do produto — `WhisperOfflineEngines` offline e o decodificador da sessão ao vivo num bloco de 20 s (amostra repetida), threads por rota (NPU só atual; CPU atual, 2/4/6/8), aquecimento+medida, limite de 3 min por rota e térmica grave. |
| `WhisperLocalModelActivity.kt` | INT-4A §3.2: detalhe do Whisper local — uma linha por rota com estado/motivo/falta, Instalar/Usar/Remover, Remover modelo, Detalhes (SHA/ABI/arquivos), progresso em LocalAsrOperations e reserva antes de remover. INT-26: aviso do modelo escolhido pelo SoC e, nos detalhes, pacote NPU do aparelho (nome, tamanho real e estado). |
| `LocalAsrModelCards.kt` | INT-1 §3.1/§4.2: lista pura de cartões de Modelos locais na matriz base e os 4 itens Whisper por categoria atrás da trava. |
| `StreamingEmuladoOption.kt` | INT-1 §3.6: estado puro da opção "Streaming emulado" no vermelho (aparece/habilitada/marcada/motivo/texto do "?"), reutilizando `StreamingEmuladoDecision`/`StreamingEmuladoHelp`. |
| `WhisperSelectorPolicy.kt` | INT-3 §3.1/§3.4: regra pura dos seletores Whisper — modelos com ao menos uma rota pronta nos dois seletores, rota única usada, várias sem escolha pedem escolha sem sugestão, gravada indisponível com motivo nunca é trocada, rota por modelo para os dois usos, IDs do inventário rápido e retry de NPU na CPU só com confirmação (0/1/2 rotas). Também `WhisperLanguages` (pt/en/es aceitos nas quatro rotas). |
| `WhisperPrefsMigration.kt` | INT-1 §3.5/INT-5 §4: migração pura das chaves antigas `SharedPreferences("whisper")` (`selected_model`, `ort_hardware`, motor, `live_preview_blocks_enabled`) para rota por modelo/emulado e os dois seletores (`plan` devolve só o que falta; escolha nova vence). |
| `WhisperPrefsMigrationRunner.kt` | INT-5 §4: execução única da migração na abertura do app (`SigApplication`), fora da tela, com versão própria (`stt.whisper.migration.version`), sem apagar o arquivo antigo; `runCatching` para nunca derrubar o app. |
| `SttRoutePolicy.kt` | Elegibilidade branco/vermelho/lote sem ping: locais instalados na ordem da matriz + remotos por chave; local nunca exige `/health`. INT-1: Whisper só com `includeWhisper=true` (trava única desligada; default idêntico à base). |
| `SttRunPlan.kt` | Plano imutável por execução: geração, IDs branco/vermelho/lote, idioma, diarização, keywords; local sem URL. |
| `LocalAsrManifest.kt` | Manifesto R2 v1 verificado contra a âncora do APK: arquivos/pacotes com bytes Long e SHA-256, chaves hostis recusadas. |
| `LocalAsrDownloadPolicy.kt` | Plano de download sem dupla contagem (compartilhados uma vez), decisões de retomada HTTP e redirecionamento só para a base pública. |
| `LocalAsrHardwarePolicy.kt` | Elegibilidade NPU do Qualcomm: arm64-v8a + API 31 + SM8850 + contexto HTP v81 válido; troca sempre exige confirmação. |
| `LocalAsrRecommendation.kt` | Estimativa sem instalados (espaço/RAM/C/ABI) e comparação medida: empates de 5%, prioridades streaming e aplicação só no canal de origem. |
| `WhisperThreadSuggestion.kt` | INT-6A §2.2: sugestão global de threads do Whisper em seam puro — só pontos válidos, exclui valor que falhou em qualquer rota medida, a mesma nas tabelas ao vivo/salva e no "Aplicar". |
| `WhisperJobWiring.kt` | INT-6A §3: encanamento puro do job FGS dos fluxos novos do Whisper — terminal por desfecho (ao vivo/lote) e aceite do cancelamento da notificação com chamada real do trabalho. |
| `LocalAsrBenchmark.kt` | Benchmark no aparelho: varredura de threads até C+4, velocidade e latência do primeiro texto offline e streaming. |
| `LocalAsrBenchmarkStore.kt` | Grava e restaura a última rodada concluída de cada modo sem alterar a configuração aplicada. |
| `AsrPerformanceTable.kt` | Tabela rolável de desempenho por modelo, com destaque das threads recomendadas. INT-5 §2.3: `sectionTitle(title, thirdColumn)` permite "Bloco de 20 s" na seção do Whisper em streaming. |
| `BenchmarkTableText.kt` | INT-5 §2: textos puros da tabela do benchmark — uma sugestão só para o Whisper (vale para todas as rotas) e rótulo da 3ª coluna streaming ("Bloco de 20 s" no Whisper). |
| `SttControlPolicy.kt` | Canal por microfone (branco/vermelho), painel padrão branco/seguindo o ativo e opções ocultas nos locais sem apagar preferências. |
| `SttBatchPlan.kt` | Matriz A×M do lote: chave `(runId, entrada, modelo)`, resultados por célula e motivos exatos de problema do relatório. INT-3: `Success(partial, note)` preserva resultado parcial com a marca `[PARCIAL: motivo]` no TXT/HTML, nunca vira completo. |
| `SttBatchHtml.kt` | HTML do lote idêntico ao Windows (`html_document`/`write_html_report`), com estatísticas no formato `_batch_report_stats`; sem PDF. INT-3: célula parcial mostra texto, marca `[PARCIAL: motivo]` e motivo. |
| `SttBatchRunner.kt` | Execução A×M: serial por coluna reusando sessão ou no máximo 2 workers com exclusão entre locais; falha de célula não interrompe o lote. |
| `ParakeetTdt.kt` | Núcleo TDT (blank/duração/guarda de progresso/argmax estrito/NaN limpo) sobre stepper injetável de decoder+joint. |
| `NemotronWordStabilizer.kt` | Prefixo estável/cauda do Nemotron: palavra confirmada só em duas parciais seguidas fora da última posição; nunca retrai. |
| `LocalAsrEngine.kt` | Contratos dos motores locais: resultado tipado (sucesso/sem fala/cancelado/falha por fase) e interfaces offline/streaming idempotentes. INT-2A: `TranscriptionOutcome.partial` e `pendingConclusion` carregam o estado honesto do ao vivo. |
| `LocalAsrPcm.kt` | PCM16 LE ↔ float (`/32768f`), WAV 16 kHz mono e leitura por faixa sem carregar o arquivo inteiro. |
| `SttKeywords.kt` | Keywords do STT: normalização, limites e parâmetro por provedor. |
| `SttKeywordProfiles.kt` | Perfis de keywords (listas nomeadas) e a seleção ativa do app. |
| `SttKeywordsHelp.kt` | Texto da ajuda das keywords (o que faz e o limite de cada modelo). |
| `AssemblyAiAsyncFlow.kt` | Decisão sync/async + polling da AssemblyAI. |
| `GrokSttRequestPolicy.kt` | Grok STT na Transcrição: pacing compartilhado, cooldown, Retry-After, backoff, métricas e aviso de limite. |
| `GeminiSttRequestPolicy.kt` | Cota REST Gemini: pacing 8/min, teto 100/dia no Pacifico, backoff e estatisticas locais. |
| `LiveDiagnosticContext.kt` | Correlação de diagnóstico da sessão ao vivo. |
| `SttLiveAudioFlow.kt` | Cadência PCM, pausa com silêncio e política de replay por provedor ao vivo. |
| `SttRefinement.kt` | Ocorrência: captura temporária do microfone vermelho e refinamento reversível offline/REST. INT-1: qualquer `local.*` (inclusive desconhecido/Whisper) vai pelo caminho offline, nunca REST. INT-3: `RefinementEdit` recusa resultado parcial sem substituir o texto existente. |
| `TranscriptionReport.kt` | Relatório HTML, log de terminal, nomes e tamanhos. |
| `DownloadSizeFormat.kt` | Tamanhos de download: base decimal, plano por arquivo e log do download. |
| `DownloadFileStorage.kt` | Validação de tamanho e ativação de downloads com preservação do arquivo anterior. |
| `TranscriptionRunTimings.kt` | Tempos da rodada: preparação, janela de rede e processamento do servidor. |
| `SttAudioProbe.kt` | Sondagem FFmpeg + interpretação da saída (codec/Hz/canais). |
| `MediaTypeRules.kt` | `isVideo`/`isAudio`/MIME por extensão. |
| `MediaUriSupport.kt` | Nome de arquivo de URI + permissões de pasta. |
| `SharedMediaIntents.kt` | Regras de intent de compartilhamento (vídeo/áudio/URI). |
| `ApiKeysImportParser.kt` | Parser do arquivo de importação de chaves (uma linha por serviço). |
| `PromptStoreCore.kt` | Prompts da Ocorrência: slots, migração, prompt ativo e validação do download do R2. |
| `SttOutputStorage.kt` | Escolha/criação da pasta de saída. |
| `FfmpegOutputRemuxer.kt` | Remux da saída para o contêiner original (HEVC). |
| `FfmpegProgressText.kt` | Texto de encoder/duração nas etapas FFmpeg. |
| `FfmpegCommandPresenter.kt` | Prévia do comando FFmpeg exibida ao usuário. |
| `FfmpegMediaPolicies.kt` | Políticas de stream-copy/trim/junção por codec. |
| `FfmpegVideoEncoderRegistry.kt` | Registro dos encoders de vídeo disponíveis. |
| `FfmpegVideoEncoders.kt` | Catálogo de encoders do aparelho + escolha por tarefa (hardware/CPU). |
| `FfmpegCutModes.kt` | Modos de corte (SmartCut/Reencode/Cópia) e despacho com motivo. |
| `FfmpegPreviewSelection.kt` | Geometria do player: zoom, deslocamento e seleção de área (crop). |
| `FfmpegVideoQuality.kt` | Modelos de qualidade/bitrate de vídeo e áudio. |
| `SmartJoinPlanner.kt` | Plano da junção inteligente, GOP aberto, contagem de quadros e validação temporal. |
| `SmartInsertPlanner.kt` | Plano por amostras, fronteiras de pacotes e filtros da inserção/prévia de áudio. |
| `SmartInsertPipeline.kt` | Cópia parcial PCM/ALAC/FLAC, compatibilização e validação da inserção. |
| `SmartInsertWave.kt` | Montagem WAV/RF64 em limites de amostras por cópia de bytes PCM. |
| `SmartInsertFlac.kt` | Remontagem de headers, CRCs e metadados FLAC sem recodificar subframes copiados. |
| `RequestModelLabel.kt` | Rótulo curto do modelo usado numa requisição. |
| `TextModelStream.kt` | Parsing incremental SSE/NDJSON dos modelos de texto, com prévias e validação de término. |
| `LocalTextModel.kt` | Identificador e nome legível do modelo anunciado em /v1/models. |
| `LocalGraniteModel.kt` | Identificador do modelo Granite NAR anunciado em /health. |
| `ServiceEndpoints.kt` | Endpoints oficiais embutidos no app. |
| `LittleEndianIo.kt` | Leitura/escrita little-endian (WAV/pacotes). |
| `GraniteBinarySupport.kt` | Byte↔codepoint, cadeia de erro, WAV 16k mono, floats. |
| `HyMt2Translator.kt` | Tradução Hy-MT2: prompt oficial e template de chat do modelo. |
| `HyMt2ModelSupport.kt` | Política de backend por modelo do Hy-MT2 (1.25bit sem GPU). |
| `HyMt2BackendPolicy.kt` | Capabilities/política das rotas do menu Hy-MT2: seis entradas, ids estáveis e motivo de indisponibilidade. |
| `HyMt2Native.kt` | Ponte JNI do Hy-MT2 (carregar modelo, traduzir, liberar). |
| `HyMt2RequestIsolation.kt` | Isolamento de pedidos Hy-MT2: reset antes de cada prefill (contrato testável). |
| `WhisperSessionController.kt` | Sessão do Whisper: geração/ownership, release assíncrono e descarte de callbacks obsoletos. INT-2B: `releaseAsync(onComplete)` e `releaseAndAwait` com teto para devolver a reserva só depois de o modelo sair. |
| `WhisperProductNative.kt` | INT-2B §4: porta única do `whisper.cpp` no produto — `open` pela sessão nativa única (`WhisperSessions.shared`, ggml em CPU sem FA), `release` com invalidação por geração e espera limitada, `cancel(gen)` e o decodificador ao vivo (`WhisperCppLiveDecoder`, contexto completo no texto final (INT-3)).; INT-3 §2.1: texto final usa contexto completo (`audio_ctx` default); INT-3A: medido nas variantes B/C (Sem prévia escolhida) |
| `WhisperPcm16Wav.kt` | INT-2B §3: leitura/escrita STREAMING de WAV PCM16 mono 16 kHz (info, offsets, amostras e conversão PCM16/float); valida o formato sem converter nem aplicar VAD. |
| `WhisperOfflineEngine.kt` | INT-2B §3: motor de arquivos atrás de `OfflineEngine` (4 rotas; WAV PCM16 sem VAD/conversão; sem reserva; blocos ORT de até 20 min cortados no silêncio; `progress`/`onFirstText`/`onPartialText`/`cancel`/`close` idempotente; `lastReport` sem texto/áudio) e `WhisperOfflineEngines.open` por rota explícita/`openVersion`, com falha HTP e `Replanejado` sem replay automático. INT-41: as notas de intervalo sem transcrição vêm de `TranscriptReviewWarnings.whisperMissingRangeNote` (mesmo formato do detector). |
| `WhisperResultParser.kt` | Resultado da transcrição: status estruturado vs prefixo legado (Ok/Cancelado/Erro/Sem fala). |
| `LiveJobSupport.kt` | Portão só-zero-digital, resultados tipados/contadores do job ao vivo (R7/E2: `LiveSegmentTime` = tempos reais de segmento do JNI no `Success`) e retrato terminal. |
| `LivePcmPipeline.kt` | Pipeline leitor→spool→worker do caminho ao vivo (spool, contabilidade de amostras); R8/C: com planejador, o prefixo de contexto de cada chunk é ÁUDIO REAL imediatamente anterior no fluxo aceito (anel próprio), inclusive lacunas puladas — nunca tail distante colado como adjacente; R03/Frente B: prévia *latest-only* fora do spool (`PreviewRequest`/`PreviewRunner`/`PreviewConfig`, preempção dedicada, prioridade estrita da fila, contabilidade intacta). |
| `LiveVadSegmenter.kt` | Estratégia de janela do caminho ao vivo (`LiveStrategy`) e VAD por energia (frame 20 ms, histerese, corte de silêncio) + `FixedWindowPlanner`; R8/C: pico com memória LIMITADA (2 s) — fala baixa após pico não é suprimida — e preservação do incerto: só zero-digital é pulado; trecho não nulo vira pré-roll absorvido ou janela `uncertain` agrupada (decode), nunca silêncio; R03/Frente B: `LiveOpenSpeechSnapshot` read-only do segmento aberto + `isInSpeech()`. |
| `LivePreviewPolicy.kt` | R03/Frente A — política pura da prévia adaptativa `C2` (EMA, disjuntor com histerese, guardas de teto/fala nova, `SkipReason`) + `LivePreviewTextStabilizer` (recorte de contexto, sufixo e LocalAgreement-2 leve); R06a — anti-spin (`recordPreviewFailure` avança cooldown/fala nova, `PREVIEW_FAILURES` a 3+ falhas), `ema_rtf` ignora janela curta/fria (`MIN_DEFINITIVE_MS_FOR_RTF`, `windowIndex`). |
| `LiveTextCommitter.kt` | Commit de texto do job ao vivo: provisório × comprometido por janela; R7: thread-safe (leitura da UI × mutação do worker no mesmo lock); R7/E2: reconciliação por INTERVALO de áudio (tempos reais de palavra/segmento quando válidos; sem alinhamento → hipóteses RETIDAS + dreno terminal tipado; fence de geração); R04/Frente A: `displayParts()` atômico (`committed` × `reviewable`, invariante `join == displayText()`); O1-R3/B2 (`DEF-WCPP-011`): reparo/dreno de região ATRÁS do prefixo `COMMITTED` é recusado tipado (`REPAIR_COMMITTED_PROTECTED`, `RegionOutcome.rejectedCommittedProtected`) — o confirmado só cresce por sufixo. |
| `LiveTransientPartial.kt` | R02/Frente B — junção pura da parcial intra-decode (cauda transitória) com o texto oficial, sem reescrever COMMITTED e sem duplicar a fronteira. |
| `LiveAudioCtxWindow.kt` | R06b — `audio_ctx` PROPORCIONAL À JANELA no `Whisper.cpp` ao vivo: amostras PCM16 → pedido `win=window;win_samples` (pedido explícito do lab vence), espelho puro de `sig_audio_ctx_de_janela` (`ctxDeJanela`/`posicoes`, recusa acima do modelo) e `semJanela`/`somenteJanela` para a lib sem `transcribeOwnedReq` cair no default SEM falhar a transcrição. |
| `WhisperJobLifecycle.kt` | R11/D4: contrato puro de vida do job (tipo de FGS por rota, posse por geração, teto do wake lock). |
| `LoggerTeardownCoordinator.kt` | R56/F01-F02: coordena o dreno do logger no teardown — espera os produtores, conserva o writer enquanto houver produtor em voo, declara PERDA em vez de sucesso quando o teto vence e só então fecha o writer (uma vez), com pendência observável via `isAlive`. |
| `TranscriptionJobResult.kt` | R12/A2: resultado por job (job_id/owner/input_id/attempt_id, terminal, origem decode/parcial/none), ledger que recusa callback atrasado e export que NUNCA herda texto de outro job — sem decode o export é vazio/sem resultado e inelegível a WER. |
| `WhisperJobService.kt` | R11/D4: foreground service tipado (dataSync/microphone) + wake lock com teto e terminal por job — dono do lifecycle do job. |
| `CancelStageGate.kt` | R16/D2: porta pura do estágio de cancelamento lido do terminal (`progress N%`/`calling_full`) com limiar de meio/fim; separa "estágio observado" de "clique disparado". |
| `CaptureLog.kt` | R16/C1: leitor estrito do log de captura append-only do committer — `PASS`/`INCOMPLETE`/`FAIL` com o primeiro problema (truncada, buraco, ordem, campo, fase de reparo). |
| `PcmBalance.kt` | R16/C1: balanço de PCM da captura (lido == único + reenvio); overlap de contexto nunca conta como áudio novo. |
| `SessionBudget.kt` | R17/A2: orçamento ÚNICO da observação de ensaio — watcher do Drive e espera externa leem o MESMO valor, com origem (`extra`/`default`/`clamp`) registrada no JSONL. |
| `JobProtection.kt` | R17/B1: política pura de proteção do worker — só término provado (ack) libera; quarentena esgotada sem ack e canal ausente viram CONTENÇÃO (lock/owner mantidos, admissão bloqueada). |
| `WorkerReservation.kt` | R19/C1: RESERVA do worker antes do primeiro passo bloqueante — `reserve` idempotente por geração, `adopt` do serviço para a MESMA geração, `release` só pelo dono; recusa de admissão a outra geração e ACK atrasado não derruba o dono corrente. Store thread-safe compartilhado entre Activity e Service. |
| `AudioCtxSeam.kt` | R18/E1: seam de `audio_ctx` do job — publica o valor vinculado ao dono/tentativa e recusa dono ausente (chamada legada vira no-op), sem canal global entre jobs. |
| `AttemptRequest.kt` | R25/REQ: fotografia da tentativa (token/owner/gen/job/attempt, contexto, janela, submit/serial/K, captura, produtor) com `toWire`/`validate` — única fonte enviada NA chamada `transcribeOwnedReq`; `null`/ausente é DEFAULT explícito. |
| `CommitCapture.kt` | R16/C1: captura do committer para replay — abre/fecha por job, grava PCM e diário de commits com `capture_id`, e fecha no terminal tipado. |
| `LiveStreamContract.kt` | ASW4: núcleo normativo do contrato ao vivo portado VERBATIM da linha PC (ASW1ZB + C1/C2 da ASW3F + C3 da ASW3G; `core-fix2`): `Word`/`StreamState`/`onPass`/`finalize`/`reuseInflightDecision`, sem Android e sem I/O; caminho novo atrás da chave de laboratório. |
| `LiveStreamCommitter.kt` | ASW4: fachada tipada do contrato (`LiveStreamCommitter`), decodificador de janela agnóstico ao motor (`LiveWindowDecoder`), terminal `JobTerminalState` (SUCCESS/PARTIAL/NO_SPEECH/CANCELLED/ERROR), recibo do Parar e regra dos 250 ms da passada em voo (`planStopClick`). |
| `LiveRollingAudioBuffer.kt` | ASW4: contabilidade PCM do núcleo (`Pcm`/`RingBuffer`/`Spool`/`CoverageLedger`/`Governor.stepSeconds`), cópia verbatim do `core-fix2`. |
| `LiveRollingAudioBufferFacade.kt` | ASW4/ASW5F §1/ASW5G §2.1: fachada `LiveRollingAudioBuffer` — anel de 30 s, spool contábil + spool em arquivo (`PcmSpoolFile`, 256 MiB declarados) que retém o que saiu do anel e permite ler janelas de 32 s (catch-up/teto/final) inteiras; cobertura/lacunas, perda contada só por I/O/saturação e fim da passada final (+300 ms de silêncio digital); `LiveSpoolOrphans` remove só o arquivo `sig-live-pcm-<n>.bin` órfão de crash no `cacheDir`. |
| `LiveEngineAdapters.kt` | ASW4: adaptadores do núcleo (perfil efetivo, teto de tokens, guarda de loop, nível de sinal), cópia verbatim do `core-fix2`. |
| `LiveStreamingGovernor.kt` | ASW4: perfis de cadência (Rápido/Equilibrado/Longo), disponibilidade por rota com motivo, leitura térmica tipada e proteção térmica acima do perfil, recibo de cadência por passada. |
| `LiveStreamingLab.kt` | ASW4: chave de laboratório do caminho novo do contrato ao vivo (desligada por padrão; caminho antigo intacto). |
| `LivePassStallGuard.kt` | INT-3 §2.2: orçamento adaptativo por passada do streaming direto — modelo calibrado no PC (`4,5 s + 0,36 × janela`) ajustado pela EWMA da razão medida (alfa 0,35, rota/aparelho), margem 1,5×; a passada final do Parar nunca é interrompida. Puro, sem Android. |
| `LiveStreamSession.kt` | ASW5E §2.1/§2.2 + ASW5F §2.2 + ASW7E3 §2.1: dono único da sessão ao vivo — captura no anel de 30 s + spool em arquivo, agenda/governador, suporte opt-in a teto de janela e final encadeada (política de 12 s abandonada; sem teto por padrão), passada final nunca descartada pelo Parar, dreno de EOF, falha PCM tipada com pedido/entregue/origem/alinhamento, recibo por passada com `loop_abortado`/`loop_motivo`/`loop_tokens_descartados`/`voltas_cpu_limite_sem_loop`/`truncado` e terminal tipado; libera o spool no fecho; `previewStepMs()` expõe o passo do MESMO governador térmico ao motor da prévia do bloco aberto. |
| `LiveStreamOwnership.kt` | ASW4B: dono único do caminho ao vivo (pipeline antigo × sessão do contrato) e trava de exclusividade do decodificador — com a chave ligada o pipeline antigo não inicia (sem sombra/dois decoders). |
| `PreviewBlockSegmenter.kt` | ASW7E §2.1 + ASW7A §2.2 + ASW7E3 §2.2 + ASW7E4 §2.1: segmentador causal (quadros de 320, p10 de até 600, partição contígua, contexto 0, streaming em qualquer pedaço). Regra efetiva `CORTE_NO_SILENCIO`: pausa por energia `p10+8 dB`, histerese 4 dB, 12 quadros quietos, pausa mínima 800 ms, piso 2 s, sem gate de início; teto de 20 s com corte no início da corrida mais recente de ≥ 15 quadros quietos (300 ms) nos últimos 10 s, caindo no quadro de menor energia dos últimos 2 s se não houver; `hasSpeech` sempre true (a porta por bloco decide). Exponencia o relógio de fala (`speechMsConsumed`), `speechFramesIn(ws,we)` e `energyFramesProcessed` (quadros de 20 ms; a sonda da prévia só pede com quadro novo). `ASW7A2_LEGACY` é o controle das 36 geometrias (limiar `min(p10+3,-48)`, pausa 400 ms, teto nos últimos 2 s) e nunca é selecionável no app. |
| `LiveServerLiveSession.kt` | INT-35/36/37: estado puro do ao vivo pelo servidor local — corte 30 s/pausa 20 s, uploads de definitivo/prévia, retry, `CANCELLED`, retirada de PCM, `connectionWarning`; `EMPTY_RESPONSE_REASON` ("o servidor não devolveu texto") para vazio e `FAILURE_REASON` só para erro real. INT-38: `EmptySpeech`/`EmptyNoSpeech`/`EmptyDoubt`; só `SPEECH` liga `speechSuspected` — dúvida→`NoSpeech` confirma vazio sem aviso, dúvida→fala e duas dúvidas mantêm o aviso, fala→`NoSpeech` mantém o aviso, prévia com texto continua bloqueando o vazio silencioso. INT-40: definitivo com texto é confirmado na hora; o veredito `NO_SPEECH` acrescenta na linha seguinte a marca `(confira: o app não detectou fala entre MM:SS e MM:SS)` (H:MM:SS a partir de 1 h) sem alterar o texto do servidor; parar espera os vereditos pendentes e cancelar os descarta. INT-41: marca, relógio e aviso de intervalo vêm de `TranscriptReviewWarnings` (mesmo formato do detector). |
| `LiveServerSpeechProbe.kt` | INT-37/38: porta de fala por bloco (`PreviewBlockSpeechGate`, Silero CPU modo 1 nível 1) depois de resposta vazia do definitivo; `LiveServerSpeechVerdict` separa `SPEECH`, `NO_SPEECH` e `DOUBT`. INT-40: a mesma checagem assíncrona também roda para o definitivo com texto, sem atrasar o envio do próximo trecho. INT-38: `submit` assíncrono em `ThreadPoolExecutor` fixo de 2 threads + timeout agendado (sem thread por checagem); prazo de 4 s completa `DOUBT`, a chamada física segue ocupando a vaga e o mesmo trecho não inicia outra checagem simultânea (`inFlight`); pool lotado devolve `false` = dúvida. Não decide envio nem descarta áudio. |
| `LocalServerLiveUpload.kt` | INT-35: transporte HTTP puro do ao vivo pelo servidor local — WAV PCM16 16 kHz mono do trecho inteiro, multipart do `SttRequestSpec` (Granite `/transcribe` campo `files`; Nemotron `/v1/audio/transcriptions` campo `file`), parse pelo mesmo parser por motor; 200 → texto, 500 → `LocalServerUnavailableException`, outro não-2xx → `IllegalStateException("servidor respondeu N")`, rede/timeout → IOException. Usado pela Activity e pelos testes com MockWebServer. |
| `PreviewBlockFinalTrack.kt` | ASW7A §2.3/§2.6 + ASW7A2 §2.1/§2.4 + ASW7E §2.1 + ASW7E2 §3.1: trilha final em blocos — uma decodificação por bloco (retentativa só de I/O), bloco sem fala vira `NO_SPEECH` sem decode, `markGateNoSpeech` resolve o bloco rejeitado pela porta (também fatias `CONCLUDING`), loop/truncamento→PARCIAL, terminal honesto (SUCCESS/NO_SPEECH/PARTIAL/CANCELLED/ERROR), Parar com aberto→PARTIAL e conclusão devida (`CONCLUDING`/`markStopRequested`/`takeFinalComplete`), turnos fatiados com texto acumulado; a cauda do Parar começa mesmo com fila anterior PENDING (que fica para a conclusão); exportação/cópia só da trilha final com marcador `[PARCIAL mm:ss-mm:ss]`; nunca passa pelo LocalAgreement/COMMITTED da prévia. INT-2B: `terminal(end, stopPending)` também devolve PARTIAL quando o Parar ainda está em conclusão, sem cachear. |
| `PreviewBlockOrchestrator.kt` | ASW7E2 §3.2 + ASW7E3 §2.1: laço puro do modo blocos — escolhe bloco × prévia (guarda de atraso), T1 do Parar com a cauda independente da fila anterior, EOF e conclusão T2; motores de prévia/bloco e relógio entram por parâmetro (no Streaming emulado o motor é `PreviewBlockOpenPreview`, sem adaptador do contrato ASW-LA2); agenda sempre liberada em `finally`, exceção de decode vira `IO_FAILED` com retentativa, esperas da porta limitadas (1 s no Parar/5 s na conclusão) e cancelamento/saída da tela interrompem em qualquer ponto.; INT-3A §2.1: `previewEnabled=false` (variante C: só blocos) e `previewOnlyWhenIdle=true` (variante B: bloco fechado esperando bloqueia a prévia) INT-4A §2.3: passada de prévia pulada dorme no mesmo ócio, sem girar sem pausa. |
| `PreviewBlockOpenPreview.kt` | ASW7E3 §2.1 + ASW7E4 §2.1: motor da prévia do BLOCO ABERTO atrás de `PreviewBlockPreviewEngine` — janela `[início do bloco aberto, áudio atual)` limitada a 20 s e sem áudio de bloco fechado; **trava por bloco**: com a porta Silero ativa a prévia só roda depois que a sonda confirma fala NAQUELE bloco (falha/demora de 1 s conta como fala), a trava fica aberta até o bloco fechar e o bloco seguinte nasce travado; hipótese só com pontuação é tratada como vazia e não aparece; sem `LocalAgreement`/`COMMITTED`/`FORCED`/recuperação de atraso; cada passada aceita substitui a hipótese do mesmo bloco (chave = início em amostras); passada ruim (loop, truncada, vazia com fala ou falha) mantém a hipótese anterior e entra em `passInfos`; conta `avoidedPassCount` (oportunidades barradas pela trava); bloco novo roda sem esperar a cadência; expõe `composeDisplay` para a Activity. Captura/leitura/Parar/governador continuam no `LiveStreamSession` (`previewStepMs`). |
| `PreviewBlockStopPolicy.kt` | ASW7A §2.5: estimador `max(R1 máx, 500+53*w)` ms e regra do Parar — se (em voo + último) > 2,5 s, divide o bloco aberto nos quadros de menor energia em partes que cabem; a cauda que não cabe fica PARCIAL marcada (T1 ≤ 3 s). |
| `PreviewBlockAgenda.kt` | ASW7A §2.4 + ASW7E3 §2.2: agenda de um motor — recusa dois decodes simultâneos, conta prévias puladas em favor do bloco, fila máxima; `intervalo_max_tela_ms` só em mudança do texto visível, `intervalo_max_tela_com_fala_ms` pelo relógio de fala (critério ≤ 5 s), número e duração dos encolhimentos; baseline da tela no início da sessão. |
| `PreviewBlockAdmission.kt` | INT-1 §3.4 (ASW7E4/ASW7E3): admissão por rota PURA (modelo × rota × custo medido → disponível/indisponível com motivo e fonte; `custo(20 s) ≤ 0,5×20 s` e `≤ 2,5 s`; 16 pares = 10 medidos/6 `NAO_MEDIDO`; disponíveis: Tiny/Base ORT CPU+NPU, Small ORT NPU, Turbo ORT NPU+HYBRID; indisponíveis: Small CPU 3,442 s, Turbo cpp 68,31 s e CPU 9,299 s); só Turbo×ORT NPU declara sessão inteira, os demais disponíveis dizem "medido só por bloco"; HYBRID anota aquecimento de 7,5 s.; INT-3A §2: rota `whisper.cpp` usa orçamento do T2 (custo(20 s) ≤ 10 s, Parar "em conclusão") sem alterar as outras rotas; Base×cpp = 6,38 s (sessão inteira, 3×N1-A + 3×LONG-300S, variante C) e Tiny×cpp = 5,77 s (só por bloco) medidos no PC; 12 medidos/4 `NAO_MEDIDO`; Small×cpp e Turbo continuam fora |
| `PreviewBlockSpeechGate.kt` | ASW7E §2.1: porta de fala por bloco já fechado — `PreviewBlockSpeechGate`/`PreviewBlockFilterVadGate` chamam `WhisperNative.filterVad` (modo 1 Silero CPU, nível 1), interpretam `OK|…|N|…`/`ERRO|Silero VAD não encontrou fala` (`NoSpeech` sem decode), qualquer outro erro é `Failure` (conta como fala, texto no recibo) e os WAVs temporários são apagados sempre; `PreviewBlockFilterVadReply` é a leitura pura da resposta. |
| `PreviewBlockLagGuard.kt` | ASW7A2 §2.3: guarda de atraso PURA (dispara com > 2 blocos abertos ou > 40 s atrás; alterna bloco e prévia; em rota forçada limita o turno a 2,0 s de áudio; contadores de episódios/atraso máximo/prévias por alternância/turnos fatiados para o recibo). |
| `PreviewBlockPreviewAdmission.kt` | INT-6C §3: política candidata E de admissão da prévia — mediana dos últimos 3 blocos fechados por PAUSE/CEILING × custo estimado/observado da prévia × margem de 500 ms; sem folga (`restante <= custo + margem`) retorna `atrasaria_bloco` e não inicia a prévia cara; sem histórico permite (D). Pura, sem Android. |
| `LiveJson.kt` | ASW4: `asw2JsonEscape` do harness da linha PC, usada pelo diagnóstico do núcleo (`LoopDiag`). |
| `LiveAudioEvidence.kt` | ASW4: evidências de VAD de pausa e silêncio absoluto no app (mesmas fórmulas do harness: quadros 20 ms, dBFS, corrida 240 ms) — entram no `PassInput` como fato do chamador. |
| `LiveStreamBridge.kt` | ASW4: ponte pura do pipeline ao vivo (texto + `LiveSegmentTime` + PCM do chunk) para o `LiveStreamCommitter`, com recibo de cadência e terminal tipado; usada só com a chave de laboratório ligada. |
| `LiveCadenceSettings.kt` | ASW4: perfil de cadência persistido (padrão de fábrica `Equilibrado`, provisório) e opções com disponibilidade por rota. |
| `LiveCadencePrefs.kt` | ASW4: persistência Android do perfil de cadência em `model_api_settings` (mesma preferência dos modelos locais) e roda Rápido→Equilibrado→Longo. |
| `LiveThermalAndroid.kt` | ASW4: leitura térmica sem permissão nova — `currentThermalStatus` (API 29+) e `getThermalHeadroom` (API 30+), com `source` tipada e aviso quando indisponível. |
| `LivePublicationOrder.kt` | ASW5E §2.3: espinha dorsal `COMMITTED` imutável; forçadas/provisórias só entram em lacuna inteira entre confirmadas, e ambiguidade (sobreposição/salto) vai para o ponto seguro após a última confirmada que termina antes, sem entrar em sequência contínua; classes marcadas. |
| `LiveReuseClickTiming.kt` | ASW5E §2.6: escolhe o instante do clique de reuso pela duração do recibo — a passada em voo termina depois do clique e em até 250 ms. |
| `LiveStreamFailures.kt` | ASW5B §2.4 + ASW5F §2.2: fato tipado da falha de decode (`LiveDecodeFailure`: tipo, fase carga/encoder/decoder/QNN, rota, janela, `thermalStatus`, `headroom`, recuperável), `MAX_DECODE_ATTEMPTS` do teto de retentativa e `LiveDecodeTelemetry` com `loopAbortado`/`loopMotivo`/`loopTokensDescartados`/`voltasCpuLimiteSemLoop`/`truncado`. |
| `LiveRouteReferenceCost.kt` | ASW5B §2.6 + ASW5E §2.1: custo de referência versionado por rota/modelo (R1 da ASW3C/ASW3D, `small` NPU ~2,7 s em 12 s da ASW3C) com origem declarada e `NAO_MEDIDO` fora da tabela; benchmark medido substitui a referência. O teto de 12 s foi abandonado pelo critério de qualidade e **não** é herdado; `maxWindowMs` fica só para experimento explícito. INT-2A: consulta por `modelKey`/`routeKey` (nome de tela não é identidade) e `benchmarkMatches` só aceita benchmark do mesmo modelo e da mesma rota. |
| `ModelIdentityGate.kt` | R18/A2: gate de identidade do modelo — exige SHA-256/bytes/arquitetura do arquivo realmente aberto antes do compute; divergência recusa a célula. |
| `SubmissionFenceProfile.kt` | R17/D2: perfil de submissão Vulkan — quantum real por grafo (`submits`, nós despachados) e limites observados, sem decidir política. |

| `sig_nodes_select.h` | R24/CAP: seleção explícita de intervalo `[begin,end)` para captura por nó (end exclusivo, step relativo ao begin, teto em capturas, parâmetro inválido recusado) — substitui a semântica de prefixo que nunca teve offset. |
| `sig_attempt_opts.h` | R24/REQ: fotografia imutável por tentativa (owner/attempt → janela, submit_mb, k, serial) com publicação única, conflito recusado e `take` de uso único — substitui o `g_audio_ctx_window_samples` global. |
| `sig_attempt_request.h` | R25/REQ: parser/validador puro do pedido da tentativa (`v=1;k=v;…`), com INVALID vs UNSUPPORTED, chave desconhecida/repetida recusada e identidade de 64 bits — validado antes de qualquer compute. |
| `sig_vk_ledger.h` | R25/GPU-K1: ledger por unidade de submissão (fila, fence, geração, estado) com admissão K antes do `queue.submit`, conclusão só em SUCESSO e fence reciclada marcada STALE — em `whisper.cpp/ggml/src/ggml-vulkan/`. |

<a id="d"></a>
## D. Motores locais (inferência)

| Arquivo | Responsabilidade |
|---|---|
| `GraniteEngine.kt` | Motor Granite: frontend ONNX, AGC e execução. |
| `GraniteNarEngine.kt` | Motor Granite NAR: CTC, half-float, frontend. |
| `ParakeetFrontend.kt` | Frontend do Parakeet: mel slaney, pre-emphasis, STFT Hann e normalização por janela (porte do extractor). |
| `ParakeetTokenizer.kt` | Vocab 8193 + especiais do Parakeet-TDT; `▁` vira espaço, IDs fora do vocab são erro. |
| `ParakeetStitch.kt` | Janelas K1 (passo/contextos/fronteiras) + costura W2 por palavra com normalização N3; sem segunda passada. |
| `QualcommParakeetEngine.kt` | Qualcomm CPU/HTP por janelas K1+W2: encoder por caminho, threads na CPU (auxiliar no NPU), tensores fechados por passo. |
| `TagarelaEngine.kt` | TAGARELA Sherpa CPU em blocos ≤30 s com contexto de 1 s e corte no silêncio; palavras por timestamp ao núcleo dono, sem carregar o áudio inteiro. |
| `ParakeetOnnxTdtEngine.kt` | Parakeet TDT v3 PT-BR 30s (onnx-asr INT8) em ORT CPU: `nemo128` + encoder + `decoder_joint` fundido, blocos ≤30 s por `TagarelaBlocks`, palavras por frame absoluto de 80 ms; loop TDT puro em `ParakeetTdt`. |
| `NemotronEngine.kt` | Nemotron online isolado: `/32768f`, dreno sem polling, `pt-BR` todo stream, final nativo único e reset só do stream. |
| `LocalAsrLiveSession.kt` | Sessão ao vivo local: produtor sem inferência, fila limitada com spool em disco, pausa sem contar fala e final nativo único no stop. INT-2: implementa `LocalAsrLive` sem mudar comportamento (Nemotron). INT-2A: `finally` com `catch (Throwable)` libera motor, reserva, arquivos e acorda `stop`/`cancel`/`close`; `requestCancel()` não bloqueante. |
| `LocalAsrLive.kt` | INT-2: contrato da sessão ao vivo comum (`offer`/`setPaused`/`stop` T1/`cancel`/`setPreviewSink`/`close`), `PreviewSink` (texto da tela, bloco final, T1 e T2) e `BlockTerminal`. INT-2A: `requestCancel()` não bloqueante; T1/T2 levam `partial`/`pendingConclusion`; sink tardio recebe o texto atual e os terminais já emitidos. INT-2B: `stop`/`close` podem esperar (não são para a thread da tela); `PreviewSink.onRouteFailure` opcional avisa falha HTP. INT-3: `producerFailed`/`producerClose` na interface comum e `WhisperRedLivePolicy` (retorno do Parar só avisa; T2 é a única fonte do texto final). INT-4A §2.1: `WhisperIndicatorOwnership` (limpeza por outra tarefa; render só com posse do Whisper). INT-9 §2: `AssistantTaskState` (era privado da Activity), `AssistantTaskProgress` (linha do indicador; ERROR vira "ERRO …") e `LocalLiveOpenFailure` (regra única das três falhas ao abrir o modelo local no ao vivo: ERROR, sem transcrição e sem carga). |
| `WhisperLiveController.kt` | INT-2: controlador ao vivo do Whisper extraído de `runLiveStreamLabPath` (sem Activity/View/Toast): fonte/relógio/térmica/decodificadores/porta/pasta por parâmetro; bancada e produto usam a mesma peça; T1/T2, blocos e recibos na ordem do caminho atual. INT-2A: conclusão lê o WAV da sessão (`ORT/sessao-wav`/`cpp/arquivo`), Parar pendente aplicado ao nascer, saída de tela encerra (inclusive na conclusão), `PARTIAL` não vira `SUCCESS`, logs do original injetados. INT-2B: T1 lento devolve o texto pronto em conclusão (não erro), `t2Ms` do Parar, Parar no streaming direto devolve o texto da tela, falha HTP avisa `PreviewSink.onRouteFailure`, cancelamento chama `preemptNative`.; INT-3A §2.1: `blockPreviewEnabled`/`blockPreviewOnlyWhenIdle` — variante B (prévia só sem bloco esperando) e C (só blocos, sem sonda de prévia); default preserva o caminho ASW7 INT-4A §2.3: bloco cancelado sem pedido do usuário é refeito uma vez (corrida do preempt tardio); prévia pulada marcada. |
| `WhisperLiveSession.kt` | INT-2: sessão do produto atrás de `LocalAsrLive` (fila `OfferPcmSource` sem perda, pausa, T1/T2 no sink, reserva até o T2) + `WhisperLiveSessions.resolveRoute/open` pela rota explícita e `openVersion` (ORT CPU/NPU/HYBRID); `whisper.cpp` no produto pendente (INT-2B). INT-2A: `WhisperLiveOpenPlan` (admissão do Streaming emulado + custo por modelo/rota), `ReservationGuard` (lease devolvido em toda saída de `open`), limite do T1 não cancela, sink tardio, `requestCancel()`; admissão e custo também no produto. INT-2B: `whisper.cpp` no produto (geração nativa, agendador de pré-empt e cancelamento por dono), `closeResources` ANTES do lease, `awaitFinished`, Parar marcado antes de fechar a fonte e esperando o áudio aceito, `close()` da própria thread não espera.; INT-3A §2.2/§2.3: `WhisperLiveOpenPlan.blockPreviewEnabled` (false para `whisper.cpp` = variante C escolhida; true nas demais rotas) INT-4A §2.3: plano do whisper.cpp passa `blockPreviewOnlyWhenIdle`/`preemptPreviewOnBlockClose` (variante D); demais rotas inalteradas. |
| `WhisperAcceptanceEventLog.kt` | INT-6C §3: JSONL estrito da variante de aceite — cada linha é objeto `{run,seq,t_ms,name,index,fields}` com `fields` objeto (fragmento histórico ou objeto JSON, inclusive `live_stream_pass_receipt`), bufferizado (64 KiB/close), arquivo próprio por execução (`eventos-live-<run>.jsonl`), sem conteúdo do usuário; nulo no APK normal. |
| `WhisperNative.kt` | Ponte JNI do Whisper (load/transcribe/cancel) + Silero VAD (`filterVad` por arquivo, modo 1 = Silero CPU) + ASW7D §2: Silero VAD streaming (`vadStreamOpen/Feed/Reset/Close`, janela de 512 amostras; a ASW7D2 não elegeu regra nova e mantém o adaptador; a sonda de admissão usa caminho vazio). |
| `TranscriptAssistantClient.kt` | Cliente do assistente de texto (histórico, nomes). |

<a id="e"></a>
## E. Estado e preferências

| Arquivo | Responsabilidade |
|---|---|
| `ModelServerStore.kt` | Servidores/modelos configurados (texto e transcrição). |
| `TranscriptionModelStore.kt` | Modelos de transcrição selecionados e cache em memória do modelo Granite NAR anunciado. |
| `LocalAsrSettings.kt` | Persistência das escolhas STT separadas (branco/vermelho/lote) e migração transacional do legado; threads 1..64 e fórmula Nemotron `max(1,C-1)`. INT-1 §3.5: lê/grava `stt.whisper.<modelo>.route` (uma rota por modelo) e `stt.whisper.emulated` (default true). |
| `LocalAsrInstallStore.kt` | Estados por pacote do ASR local em JSON atômico (ausente → instalado/inválido), sem UI nem download. |
| `PromptTemplateStore.kt` | Prompts em uso da ferramenta Ocorrência + prompts legados de partes/qualificação. |
| `GrokApiSettings.kt` | Preferências e chaves das integrações de API. |
| `GeminiSttQuotaStore.kt` | Persistencia privada da cota Gemini por hash da chave, sem segredos. |
| `ApiKeyStore.kt` | Armazenamento cifrado das chaves digitadas. |
| `ImeiApiSettings.kt` | Chave da consulta de IMEI. |
| `PartsExtractionSettings.kt` | Método/modelo/config da extração de partes. |
| `GraniteParallelismSettings.kt` | Paralelismo do Granite. |
| `GraniteNarLlmSettings.kt` | Variante do LLM do NAR escolhida pelo usuário (prefs). |
| `GraniteNarManifest.kt` | Integridade do pacote NAR: parse do manifesto e verificação SHA-256. |
| `ConversionParallelismSettings.kt` | Paralelismo das conversões. |
| `NameDatabaseStore.kt` | Banco local de nomes (load/add/remove). |
| `AppCacheManager.kt` | Limpeza de caches por idade e tamanho; ASW7A expõe os núcleos puros de limpeza (inclui `whisper_sessoes/`). |
| `WhisperSessionAudio.kt` | ASW7A §2.7 + ASW7A2 §2.4: WAV PCM 16 kHz mono incremental da sessão em `cacheDir/whisper_sessoes/<sessao>/` (nome próprio), fechado no terminal; leitura de faixa (`readPcm16`) para a conclusão pós-terminal; a varredura do spool não o remove e a retenção segue `AppCacheManager`. |
| `WhisperPreviewModeSettings.kt` | ASW7A §2.1 + ADENDOS ASW7D-01/02: chave `live_preview_blocks_enabled` (default **true**), rótulo "Streaming emulado", texto de ajuda e predicado de visibilidade (Whisper local selecionado). |
| `StreamingEmuladoDecision.kt` | ADENDOS ASW7D-01 §2.2/02: decisão pura preferência × modelo × admissão (pedido/liberado/bloqueado pela rota/motivo + campos do recibo), sem troca silenciosa de rota. |
| `StreamingEmuladoHelp.kt` | ADENDO ASW7D-02 §2.3 + ASW7E §2.2: texto do botão "?" em seam puro (`text(admissao)`) com números de fonte declarada (ASW7B P2b, ASW6B5, ASW7C P3, T1); a redação do teto é "ou, no máximo, a cada 20 s de fala contínua".; INT-3A §2.3: texto verdadeiro da rota `whisper.cpp` (CPP_BASE_TEXT: texto a cada 23–24 s, T2 6,0–7,6 s, WER 16–20 % no PC; CPP_BLOCK_ONLY_TEXT para Tiny só por bloco), constantes medidas e `directModeWarning` (aviso antes de gravar quando a rota bloqueia o emulado) |
| `PreviewSpeechRuleSettings.kt` | ASW7E §2.1: regra selecionada do modo (**CORTE_NO_SILENCIO**: pausa por energia + teto no silêncio + porta Silero por bloco) e `usesBlockGate`; único ponto de ligação ao `PreviewBlockSession`; `ASW7A2_LEGACY` só existe para os testes das 36 geometrias. |
| `PreviewDetectorReceipt.kt` | ASW7E §2.1: campos aditivos do recibo das falhas da porta (`detector_falhas`, `detector_falhas_trechos` em ms, `detector_falhas_motivos`) — todo trecho com erro real da porta conta como fala e é decodificado. |
| `PreviewModeDisplay.kt` | ASW7E3 §2.1/§2.4: composição visual do Streaming emulado por ESTADO DE BLOCO, sem contagem de palavras — texto final dos blocos resolvidos, última hipótese dos blocos fechados que esperam transcrição e hipótese do bloco aberto; em conclusão (T2) devolve o aviso `texto final em conclusão` com os trechos marcados; a prévia nunca é exportada. |
| `PreviewBlockSession.kt` | ASW7A §2.2-§2.7 + ASW7A2 §2.1/§2.4 + ASW7E §2.1 + ASW7E2 §3.1 + ASW7E3 §2.1/§2.2 + ASW7E4 §2.1: sessão pura do modo prévia — captura→segmentador (`CORTE_NO_SILENCIO`)→trilha final, WAV incremental, porta de fala por bloco em thread própria com fila de prioridade `PriorityBlockingQueue` (cauda do Parar < bloco fechado < sonda da prévia; sem `wait/notify` manual e sem `interrupt`; `close()` idempotente), sonda Silero do bloco aberto agendada pela captura (últimos 4 s, a cada 500 ms, só com quadro de energia novo, nunca antes do início do bloco; timeout/falha de 1 s confirma como fala; recebe `previewProbeInfos`/`previewConfirmations`); `readyPendingCount`/`nextPending` com a mesma regra do primeiro bloco aberto, `NoSpeech` vira `NO_SPEECH` sem decode, falha conta como fala e vai ao recibo, esperas limitadas (1 s no Parar/5 s na conclusão) com timeout registrado como falha e resultado atrasado ignorado; Parar com a regra do orçamento (cauda `CONCLUDING`, cauda do T1 via `nextStopTailPending` e `awaitGateOutcome` — porta e decode em paralelo; fila/fatias restantes para a conclusão) e EOF sem pad; regra efetiva sem fallback; expõe o início do bloco aberto (`openBlockStartSample`) e o relógio/quadros de fala para a prévia e a medida da tela.; INT-3A §2.1: `previewProbesEnabled=false` (variante C) desliga a sonda Silero da prévia; a porta dos blocos fechados continua |
| `FfmpegRecoveryStore.kt` | Registro persistente de entradas e etapas concluídas das ferramentas FFmpeg. |
| `FfmpegTaskTracker.kt` | Estado das tarefas FFmpeg (progresso, encoder). |

<a id="f"></a>
## F. Sistema e dependências

| Arquivo | Responsabilidade |
|---|---|
| `SigApplication.kt` | `Application`: bootstrap do app. |
| `GrokSttHttpClient.kt` | Transporte Grok STT do lote: pacing nos headers e bloqueio de retentativas HTTP implícitas. |
| `GeminiSttHttpClient.kt` | Transporte Gemini: pacing nos headers da inferencia e tentativas explicitas. |
| `FfmpegPreviewSource.kt` | Abertura e liberação serializadas das fontes do MediaPlayer fora da UI. |
| `FfmpegRecoveryUi.kt` | Oferta de retomada, opções da tela e integração dos checkpoints com FFmpegKit. |
| `CancelExitGuard.kt` | Extensão: confirmar saída durante tarefa. |
| `AppUpdateChecker.kt` | Atualização via GitHub (release, parse, download). |
| `NativeDependencyManager.kt` | Pacote nativo: versão/URL/SHA-256 por ABI e ativação. |
| `QairtDependencyManager.kt` | Dependência QAIRT (Qualcomm NPU): detecção/instalação. |
| `WhisperOrtNpuPacote.kt` | R100 §2.3 + R115 §T02: pacote R2 da aceleração NPU do SM8550 — v3 (encoder + projetor + decoder W8A16) com contrato de tipos no manifesto, v2 aceito até o v3 verificar, remoção atômica do v2, ZIP validado por SHA-256, staging/ativação atômica e download só por ação do usuário. INT-26: `EspecSoc` (SM8550 v3/v2 intacto; SM8850 v3/81 com SHA, bytes e URL próprios), raiz `whisper-npu/SM8850`, `lerManifesto(texto,soc)`, estado/conferência/plano/espaço/instalação por SoC, seam `zipLocal`; contrato v81 aceita a escala de logits do próprio manifesto (~6e-9 do pino v73). |
| `WhisperNpuAceiteReceipt.kt` | R102 §T01: recibo do harness de aceite (roteada/efetiva, versões, tempos, três instantes do cancelamento) com texto restrito ao arquivo do EV. |
| `NativeDependencyPrompt.kt` | Diálogo de download do pacote nativo. |
| `DownloadPlanDialog.kt` | Diálogo de download com lista rolável e log que acumula (todas as telas). |
| `LocalAsrDownloader.kt` | Download HTTPS retomável do ASR local: `.part`+metadados, Range/If-Range, SHA integral, cancelamento e redirects só para a base pública. |
| `LocalAsrInstaller.kt` | Instalação transacional por blocos compartilhados: staging validado, motor provado antes da promoção, rename com backup/rollback e GC adiada de runtime mapeado. |
| `LocalAsrRuntime.kt` | Raízes privadas `asr-local/v1` (downloads/staging/installed/state/benchmark) e marcadores de coleta adiada. |
| `LocalAsrOperations.kt` | Escopo de aplicação: um job por chave com registro atômico, estado observável e reconexão de tela sem cancelar operações. INT-4A §3: `tryReserve` (recusa sem espera), progresso/mensagem de trabalhos multi-pacote. |
| `LocalAsrEngines.kt` | Fábrica dos motores sobre blocos instalados, registro do JNI Sherpa, opções HTP/QAIRT e validador real de bloco em staging. INT-1: `refusalFor` recusa ID do Whisper com mensagem clara até a INT-2. |
| `LocalAsrHost.kt` | Fiação em escopo de aplicação: runtime/installer/manifesto/operations únicos, download sem instalar e fábrica de benchmark do produto. |

## Adicionar arquivo novo

1. Escolha a área (A–F). Se não couber em nenhuma, discuta o desenho antes.
2. Adicione a linha de tabela com o nome do arquivo e a responsabilidade em uma
   linha (mesmo formato das tabelas acima).
3. Rode `powershell -File scripts\check-module-map.ps1 -Quiet` — sem isso o
   pre-commit bloqueia.

Mapa deliberadamente **grosso** (uma linha por arquivo). Detalhe de comportamento
mora no KDoc do arquivo e nos testes, não aqui.

| `WhisperOrtFrontend.kt` | ORT1/C03-C07: frontend Whisper do motor ORT — STFT 400/hop 160, pad reflect, potência sem a última coluna, `[128][3000]` log-mel e planejamento de janelas de 30 s com cauda parcial preservada. |
| `WhisperOrtMelFilters.kt` | ORT1/C04: banco mel Slaney (128×201) CALCULADO e conferido contra o `mel_filters.npz` oficial do openai/whisper. |
| `WhisperOrtPcm.kt` | ORT1/C01/C02: contrato de PCM (16 kHz mono, int16↔float por 32768, duração/SHA, pico/RMS, silêncio digital) e recusa tipada de taxa/canais diferentes. |
| `WhisperOrtWav.kt` | Adendo 17 §3: leitura de WAV PCM em decisão pura (RIFF/WAVE, fmt 16+, pula LIST e ancilares, lê só `tamDados` do `data`, truncado é corrupção, float/estéreo vai para conversão) para prova JVM com RIFF real. |
| `WhisperResumo.kt` | Adendo R10 §5: resumo final da transcrição (modelo/hardware efetivos, fontes concluídas, áudio processado, tempo e eficiência) em regra pura e formatável — `null` vira "indisponível", nunca número inventado; a Activity só exibe. O1-R3/B3.2: `comporHardware` ordena pela rota DOMINANTE com contagem de trechos (`NPU (HTP FP16) · 32 trechos + CPU · 1 trecho`), fallback nunca escondido e rótulos WCPP inalterados. O1-R4/B2 (DEF-ORT-009): `hardwareDoCartao` recebe o efetivo JÁ composto e não o re-normaliza (contagem preservada, rótulo fora do contrato vira "indisponível", nunca eco). |
| `WhisperOrtTokenizer.kt` | ORT1/D05: decodificação byte-level BPE do Whisper (concatena bytes e decodifica UTF-8 uma vez; acentos e multi-byte íntegros; especiais descartados). |
| `WhisperOrtPrompt.kt` | ORT1/D02: ids reais do prefixo (sot/idioma/tarefa/notimestamps) do export congelado e validação que recusa prefixo sem idioma. |
| `WhisperOrtHtpAdmissao.kt` | R100 §2.2: tabela PURA de SoC da rota HTP (SM8550 ligado, SM8850 presente e desligado até a M4, resto CPU) e política de falhas consecutivas entre processos. INT-26: SM8850 habilitado (HTP v81); a memória de falhas lê também a identidade com variante (5 campos) e migra a legada de 4. |
| `WhisperOrtHtpConversao.kt` | R100 §2.3: dtype do encoder W8A16 do produto — quantização/dequantização INT16 com as constantes da R97 e conversão F16 portátil, sem Android. |
| `WhisperOrtHtpContrato.kt` | R115 §T02: contrato numérico da rota HTP de ponta a ponta — escala/offset dos logits (R111), máscara de 200 alinhada à direita, hidden do encoder e janela de 199 posições antes da volta para a CPU. INT-26: `logitsParaFloat(bytes, escala, offset)` usa os valores do contrato do manifesto verificado (defaults do SM8550). |
| `WhisperOrtFeedbackDireto.kt` | R115 §T02.1: realimentação direta entre passos do decoder HTP — saídas viram entradas, zeros no primeiro passo, resultado anterior fechado só DEPOIS do run, com recusa registrada e queda para cópia. |
| `WhisperOrtHtpLoopBackend.kt` | R115 §T02 + ASW5F §2.2: backend HTP de ponta a ponta (encoder → projetor → decoder O3 no cache fixo), prompt token a token, logits pelo contrato e volta da janela inteira para o decoder CPU INT8 na posição 199 ou em falha da HTP, com decoders CPU preguiçosos; telemetria por janela inclui `voltasCpuLimiteSemLoop` (estouro sem loop detectado, contagem própria). INT-26: recebe escala/offset dos logits do manifesto (defaults v73). |
| `WhisperOrtHtpSessoesOrt.kt` | R115 §T02.1: as três sessões EPContext da rota de ponta a ponta em ORT (opções QNN únicas), projetor 1→8 K/V e decoder 19→9 com realimentação direta e modo cópia de reserva. |
| `WhisperOrtGeneration.kt` | ORT1/D03/D04/D06 + ASW5F §2.2: laço greedy sobre backend injetável, supressão de tokens de controle e terminal tipado (EOS/MAX_TOKENS/CANCELLED/LOOP_ABORTED/RECOVERABLE/ERROR), recusando logits não finitos e fora do vocabulário; no modo ao vivo aplica o teto por duração e o detector de repetição do `WhisperOrtLiveLoop`, devolvendo o texto até o início da repetição sem chamar a CPU. |
| `WhisperOrtGenerationConfig.kt` | ORT1/D04: configuração efetiva do export (suppress_tokens, begin_suppress_tokens, max_length TOTAL e ids de eos/start) lida do `generation_config.json`, com orçamento de tokens que desconta o prefixo. |
| `WhisperOrtLiveLoop.kt` | ASW5F §2.2: seam puro do caminho ao vivo — teto dinâmico de tokens `min(195, max(40, ceil(dur_s × 7,5)))` (2,05× a maior taxa natural medida do R1; prompt+gerados <199 posições) e detector de ciclos de 2–6 tokens de texto repetidos ≥4× consecutivas; flags de teste para vermelho/mutante. |
| `WhisperOrtStagePolicy.kt` | R16/§5 (GPU-3): seam PURO de política de estágio do ORT — decide `CPU_INTEGRAL` (default) × `HIBRIDO_QNN_GPU_ENC_CPU_DEC` por modelo/SoC/runtime/segmentos, com motivo tipado por recusa, fallback só com consentimento explícito, rótulo de hardware por estágio e chave de cache que distingue modo/modelo/threads/versões/hash dos segmentos. |
| `WhisperOrtHybridBackend.kt` | R15/§1.2 (GPU-2): backend HÍBRIDO do laboratório — sobrescreve só `encode` para rodar o encoder QNN GPU em 6 segmentos FP32 compensados (peso externo `encoder_f32_r5.data`, checagem de cancelamento antes de cada segmento, NaN/Inf aborta) e delega `start`/`step`/`close`/`reopen` aos decoders INT8 em CPU; rótulo honesto `GPU (QNN enc) + CPU (dec)`. |
| `WhisperOrtTextMerge.kt` | ORT1/D07/G04: junção de janelas com sobreposição — remove a maior repetição exata de palavras na fronteira e NUNCA apaga por semelhança aproximada. |
| `WhisperOrtTranscriber.kt` | ORT1/D07/E01/F06 + ASW5F §2.2: orquestra janelas→log-mel→geração, junção de texto e agregação do desfecho (SUCCESS/NO_SPEECH/PARTIAL/CANCELLED/ERROR/NO_AUDIO); com `aoVivo=true` liga o teto por duração da janela e o detector de loop, e agrega `loopAbortado`/`loopMotivo`/`loopTokensDescartados` no transcript (modo arquivo default fica igual). |
| `WhisperOrtModelPackage.kt` | ORT1/B03/B04/B07: identidade do pacote, validação tipada (ausente/tamanho/SHA/external data/caminho), detecção de external data e promoção atômica que não sobrescreve pacote ativo. |
| `WhisperOrtSegments.kt` | ORT1-M2: segmentação por timestamp interno do Whisper (início/fim em segundos por janela) e junção por TEMPO ABSOLUTO — preserva falas iguais em instantes distintos e descarta só a sobreposição. |
| `WhisperOrtLiveSegments.kt` | R01/Frente B: conversor puro ORT→live — `WhisperOrtTranscript` (segmentos com `startSeconds`/`endSeconds` absolutos no chunk) vira `LiveSegmentTime` (ms relativos) com sanitização (branco/inválido/fora de ordem/limite+100ms); vazio = caminho estimado (`KIND_EST`). |
| `WhisperOrtTranscriptionProducer.kt` | R130/T02: `Request.identidadeNpu` compõe a chave da sessão; limite de cache vira `Outcome.Capacidade` e o MESMO pedido é refeito na CPU (`replay=limite:<pos>`) sem chamar o callback de falha HTP; Done carrega `replay` e identidade.  ORT1-M4: produtor COMUM — recebe pacote validado, deriva a chave do cache, adquire lease, exige compute exclusivo, transcreve e libera no finally; devolve Done/BUSY/Failed com job/attempt. ASW5F §2.2: `Request.aoVivo` (default false) liga teto/detector só no caminho ao vivo e a telemetria do Done ganha `loopAbortado`/`loopMotivo`/`loopTokensDescartados`/`truncado`. INT-2B §2.7: `Request.permitirReplayCpuPorFalhaHtp`/`permitirReplayCpuPorReplanejado` (default true na página antiga; false no produto) impedem a troca silenciosa de rota; `Capacidade` continua marcando replay. |
| `WhisperOrtSessionCache.kt` | R130/T02: a `Key` inclui a identidade NPU (`/npu<chave>`), separada da versão do pacote ORT.  ORT1-M3: cache de sessões com chave engine/provider/runtime/modelo/revisão/config/threads, hits/misses, custo de load e posse serializada; invalidate recusa fechar sessão em uso. |
| `WhisperOrtHtpBackend.kt` | R100 §2.4: backend HTP do produto — encoder EPContext W8A16/INT16 no QNN HTP + decoders INT8 do produto em CPU; falha do encoder é TIPADA (`WhisperOrtHtpFalha`) para o dono do pedido trocar de rota. |
| `WhisperOrtHtpRota.kt` | R100 §2.4: rota HTP de produção — admissão por SoC, carga ORT/QNN do pacote verificado, abertura da sessão QNN, fallback sem exceção e desligamento por falha (processo e 3 processos até nova versão). INT-26: estado, snapshot, identidade e abertura usam o SoC (SM8550/v73 × SM8850/v81); `abrirSmall` escolhe 2G/3G pelo artefato do SoC; híbrido recusado fora do SM8550; escala/offset dos logits do manifesto seguem ao loop backend. |
| `WhisperOrtRoute.kt` | ORT1-M4: rota PADRÃO de ARQUIVO/CPU na ferramenta normal — resolve a URI, converte mídia para 16 kHz mono, valida o pacote pelo marcador e despacha no produtor comum com cache de processo; áudio longo é janelado (30 s/hop 26 s); falha ORT nunca cai para CPP sem perguntar. INT-2: `prepareLiveDecoder` recebe o pacote já aberto (`Validated`); bancada abre por `open`/`ativar`, produto por `openVersion`. INT-2B §3/§4: `fecharSessoesOrt`/`fecharSessoesOrtComEspera` e `criarProdutorParaArquivo` servem ao motor de arquivos e à ordem modelo→registro. INT-26: `rotaParaModelo` recusa o híbrido do Turbo fora do SM8550 (log + CPU; preferência não é regravada). |
| `WhisperOrtMediaConverter.kt` | ORT1-C02: conversão FFmpeg para PCM 16 kHz mono (o mesmo comando do fluxo CPP), síncrona e com erro tipado; é o que permite MP3, estéreo e 44,1 kHz entrarem na rota ORT. |
| `WhisperOrtTerminalSink.kt` | ORT1-M4/§3: sink de terminais com recibo — arquivo atômico por job/geração, fila de reentrega (`pendentes`), ack vinculado ao SHA do conteúdo; o JSONL é só índice. |
| `WhisperOrtModelDownload.kt` | ORT1-B03/§2: entrega gerenciada do pacote (origem HF congelada, espaço, progresso, cancelamento, SHA por arquivo); a ativação continua no install atômico. |
| `WhisperOrtPorta.kt` | ORT1-M4/§2.6: porta de admissão pura (decidir → só então enfileirar); é o ponto que garante recusa ANTES de a tarefa entrar no executor, verificável sem Android. |
| `WhisperOrtPackageFlow.kt` | ORT1-M4/§4: estado do pacote para a UI (Pronto/Ausente/Inválido) usando a MESMA validação da rota; explica a recusa em linguagem de tela sem prometer transcrição. |
| `WhisperOrtSelecao.kt` | ORT1-M4/§4: precedência pura seleção-da-tela > intent e consentimento de fallback por entrada; torna as duas regras verificáveis em teste JVM em vez de só por clique. |
| `WhisperOrtPackageInstaller.kt` | ORT1-B04/M3: fronteira ÚNICA de pacote validado — mede tamanho e SHA-256 reais (ninguém fornece hash), confere dependências, grava marcador com identidade e promove atomicamente preservando o pacote anterior;  é o caminho quente sem rehash. INT-2: `openVersion` abre a versão pela identidade/chave sem ler/publicar/recuperar `active`; registro de uso (`inUseCount`/`inUseVersions`) e `retire` recusa versão em uso. INT-4A §3: `install(publicarAtivo=false)` não troca o `active` da página antiga; `versoesDoModelo` para remover por `removerVersao`. |
| `WhisperOrtModelCatalog.kt` | ORT1-B03/M3: catálogo RESTRITO do export congelado (nome/tamanho/SHA-256/papel dos 3 grafos, tokenizer e config, com licença MIT) — recusa import fora do export em vez de tentar validar grafo desconhecido. |
| `WhisperOrtSelection.kt` | ORT1/A03/A08/F05: matriz motor×provider×rota (CPP default; ORT só CPU/arquivo) e motivos explícitos dos knobs não suportados, sem renumerar `backendKind`. |
| `WhisperOrtSession.kt` | ORT1/D01/D03/F01: sessões ORT/CPU reais do Whisper (assinaturas conferidas no grafo), decoder merged com `use_cache_branch`, posse de `Result`/tensores e environment compartilhado que nunca é fechado. |
| `WhisperOrtAdmission.kt` | Admissão single-flight, identidade e terminal da rota ORT. |
| `WhisperOrtAtomicFileStore.kt` | Gravação atômica e recuperação de arquivos ORT. |

## Hotspots e detalhe técnico

### Hotspot principal: STT (`RemoteSttActivity.kt`)
| Rota | Onde | Risco | Verificador |
|---|---|---|---|
| Decisão sync/async + polling AssemblyAI | `AssemblyAiAsyncFlow.kt` (seam puro) + `sendAssemblyaiAsyncTranscription` | loop sem término, perda de diagnóstico | `.\gradlew.bat :app:testDebugUnitTest` (AssemblyAiAsyncFlowTest) |
| Parâmetros de idioma por provedor | `SttLanguageSettings.kt` | vazamento de parâmetro entre provedores | testes unitários (SttLanguageSettings/SttDiarizationTest) |
| Diarização por provedor | `SttDiarization.kt` | parâmetro errado por provedor/modo | testes unitários (SttDiarizationTest) |
| Contratos de requisição REST/WS | `SttRequestBuilders.kt` + `send*ApiTranscription` | erro de URL/form/header por provedor | `SttRequestBuildersTest` + gates completos |
| Fluxo REST (arquivos) | `send*ApiTranscription` + `transcription_form_fields` | erro de form/header por provedor | testes de contrato + teste real com chave |
| Fluxo WebSocket (ao vivo) | handlers `handleGrokLiveEvent`/Deepgram/AssemblyAI/Scribe | finalização travada, reconexão | testes de contrato + teste em campo |
| Correlação de diagnóstico live | `LiveDiagnosticContext.kt` + `emitGrokConnectionEvent` | estado sem vínculo com resultado/diagnóstico | `LiveDiagnosticContextTest` + cenário de reconexão |
| Regras de idioma/diarização na UI | `refreshGrokApiControls` / `showLiveLanguageMenu` | checkbox/idioma sumindo por modo | testes unitários + `.\gradlew.bat :app:lintDebug` |

### Whisper e ORT

Consulte RemoteSttActivity/WhisperLiveSessions para a sessão do produto (a página antiga WhisperActivity é só do laboratório, em src/whisperlab), WhisperOrtPackageInstaller para a instalação e WhisperOrtHtpAdmissao para a compatibilidade. Preserve diagnóstico e provas de backend. Valide o pacote por ABI conforme docs/agents/native-package.md.

### Seams puros (regra de negócio fora da Activity)
| Seam | O que contém | Verificador |
|---|---|---|
| Classe `SttResponseParsers.kt` | leitura das respostas REST/SSE/WS (Granite/Grok/Metamuse/Alibaba, timestamps, diarização) | Classe `SttResponseParsersTest` |
| Classe `TranscriptionReport.kt` | relatório HTML, log, nomes de arquivo, tamanhos | Classe `TranscriptionReportTest` |
| Classe `SttAudioProbe.kt` | sondagem FFmpeg + parse da saída | Classe `SttAudioProbeTest` |
| Classe `LittleEndianIo.kt` | leitura/escrita little-endian (WAV/pacotes) | Classe `LittleEndianIoTest` |
| Classe `GraniteBinarySupport.kt` | byte↔codepoint, cadeia de erro, WAV 16k mono, floats | Classe `GraniteBinarySupportTest` |
| Classe `MediaUriSupport.kt` | nome de arquivo de URI, permissão de pasta | usada por 8 Activities |
| Classe `MediaTypeRules.kt` | isVideo/isAudio/isSupportedMedia/guessMime/contentMimeForUpload | Classe `MediaTypeRulesTest` |

### Aceite de transcrição

| Prova | Entrada controlada | Resultado obrigatório | Evidência de falha |
|---|---|---|---|
| REST (arquivos) | Áudio curto aprovado + provedor/chave de teste autorizados | Resposta HTTP esperada e transcrição não vazia, com form/header conforme a rota | Classe `terminal.txt`, `log.txt` e `correlation.txt` redigidos; nunca chave ou áudio |
| WebSocket (ao vivo) | Dispositivo aprovado + microfone autorizado + provedor live | sequência de conexão, parcial/final, finalização e desconexão sem travamento; reconexão deve ser observável quando provocada | estados `RECONNECTING`, `RECONNECTED`, `RECONNECT_FAILED`, `AUDIO_LOST` e diagnóstico redigido |

### Entrega de pacotes

| Rota | Verificador |
|---|---|
| Release somente do APK | confirmar que não há mudança em `NativeDependencyManager.kt` nem no contrato dos pacotes |
| Release do pacote nativo | Classe `.\scripts\build-android-native-dependencies.ps1 -Version <N>` (ver `native-dependencies/README.md`) |
| Aceitação do pacote nativo | Classe `.\scripts\verify-native-dependencies.ps1 -Version <N> -OutputDir native-dependencies\build` |
