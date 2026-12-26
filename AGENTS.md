# SIG Android — guia de rotas críticas (F4 do Better Harness)

<!-- code-map:begin -->
**Mapa de código (roteador curado).** Tabela completa: [Rotas por tarefa](MODULE-MAP.md#rotas-por-tarefa). Leia só ela: heading e primeiras ~40 linhas — nunca o `MODULE-MAP.md` inteiro.

- Ache a rota pelo pedido/sinônimo; abra só o primeiro arquivo e a fatia do dono/teste.
- Confirme pelo símbolo e pela prova/teste citados na própria linha.
- Sem rota? Inventário por área (`#a`–`#f`) e grep pelo heading ou termo, nesta ordem.
- Manutenção: `pwsh -File scripts/check-code-map.ps1 -Sync`; o gate bloqueia drift.
<!-- code-map:end -->


Mapa curto de ownership, riscos e verificadores. Não duplica o README; aponta
para os comandos que já existem.

## Mapa do código (invariantes)

O contrato do mapa está no bloco acima e em [MODULE-MAP.md](MODULE-MAP.md): todo
fonte de produção precisa de linha no mapa e de KDoc acima da primeira declaração,
senão o commit bloqueia. O gate roda as etapas `module-map-consistency`
([scripts/check-module-map.ps1](scripts/check-module-map.ps1)) e
`code-map-consistency` ([scripts/check-code-map.ps1](scripts/check-code-map.ps1):
rotas com link real e bloco canônico idêntico ao do AGENTS).

## Hotspot principal: STT (`RemoteSttActivity.kt`)

`app/src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt` é um dos dois
hotspots principais do app (milhares de linhas; ferramentas Transcrição e
Ocorrência na mesma Activity via `EXTRA_MODE`). Mudanças aqui exigem a prova
funcional completa antes de aceitar; o detalhe por rota (sync/async, idioma,
diarização, contratos, live, diagnóstico) está em
[MODULE-MAP.md](MODULE-MAP.md#hotspots-e-detalhe-técnico).

Antes de aceitar QUALQUER mudança no hotspot: `.\gradlew.bat :app:testDebugUnitTest`,
`.\gradlew.bat :app:lintDebug` e `.\gradlew.bat :app:assembleDebug`. Uma mudança
no fluxo assíncrono sem teste novo no `AssemblyAiAsyncFlowTest` não está pronta.

## Hotspot local: Whisper / ORT / NPU (`RemoteSttActivity.kt`)

`RemoteSttActivity` roda o Whisper local (CPU/GPU/ORT/NPU) no produto; rota e
seletores ficam em `WhisperLocalModelActivity`/`ModelSettingsActivity`. Regras
testáveis moram em seams puros; tabela por rota em
[MODULE-MAP.md](MODULE-MAP.md#hotspots-e-detalhe-técnico). A página antiga
(`WhisperActivity`) é só do laboratório (`src/whisperlab`).

## Seams puros (regra de negócio fora da Activity)

A regra do STT/mídia mora em arquivos com nome explícito; a Activity mantém UI,
estado e chamada externa. Quem abre uma funcionalidade começa pelo seam — o
catálogo e as divergências deliberadas estão em
[MODULE-MAP.md](MODULE-MAP.md#hotspots-e-detalhe-técnico).

## Aceitação REST e WebSocket

O roteiro executável e os limites de credencial estão em
[docs/validation/STT_ACCEPTANCE.md](docs/validation/STT_ACCEPTANCE.md); o quadro de
prova (entrada controlada, resultado obrigatório, evidência de falha) está em
[MODULE-MAP.md](MODULE-MAP.md#hotspots-e-detalhe-técnico).

Antes de prova real, executar os testes focais. Depois de qualquer mudança no
hotspot, o gate completo. Testes de campo não recebem chaves no repositório, não
usam dados de produção e não promovem APK ou pacote nativo sem aprovação.

## Pacote nativo (release apenas)

`NativeDependencyManager.kt` publica versão/URLs/tamanhos/SHA-256 por ABI; o build
rápido (`assembleDebug`) NÃO compila nativos por desenho. Release só-APK reutiliza os
ZIPs publicados (o app valida o SHA-256 antes de instalar); com mudança nativa, ZIPs
e APK só são promovidos juntos depois de `verify-native-dependencies` aceitar. Nunca
publicar/assinar artefatos sem aprovação explícita. Passo a passo e tabela de rotas:
[UPDATE.md](UPDATE.md) §3.1 e [docs/agents/native-package.md](docs/agents/native-package.md);
manifesto SHA-256 dos modelos no R2: [.github/r2-models.sha256](.github/r2-models.sha256).

## Harness, ambiente e validação de mudanças

**Ambiente:** Windows + PowerShell (`pwsh`) + JDK 21 (alinhado com
[gradle/gradle-daemon-jvm.properties](gradle/gradle-daemon-jvm.properties) e
[.github/workflows/validation.yml](.github/workflows/validation.yml)).

O gate central é [scripts/validate-agent-harness.ps1](scripts/validate-agent-harness.ps1);
o [.githooks/pre-commit](.githooks/pre-commit) roda
`-Staged -RunAndroidGates -AffectedOnly -Quiet`. Etapas, suíte contratual,
diagnóstico e evidência: [docs/agents/validation.md](docs/agents/validation.md).

- Focal: `.\gradlew.bat :app:testDebugUnitTest --tests "br.gov.sp.pcsp.launcher.<ClasseTest>" --console=plain`
- Gate completo (espelho do CI): `.\scripts\validate-agent-harness.ps1 -RunAndroidGates -Json -EvidencePath build\harness-validation.json`

**Fechamento de tarefa:** registre no resumo final o escopo alterado, o comando de
validação executado (focal ou gate `sig-agent-gate/v1`) e o resultado obtido.
