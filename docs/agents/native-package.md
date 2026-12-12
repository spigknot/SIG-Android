# Pacote nativo do SIG Android (release apenas)

Detalhe operacional do bloco "Pacote nativo" do [AGENTS.md](../../AGENTS.md). A
regra em uma linha: o build rápido não compila nativos, release só-APK reutiliza os
ZIPs publicados, e ZIPs + APK só são promovidos juntos depois de
`verify-native-dependencies` aceitar. Nunca publicar/assinar sem aprovação.

## Fontes de verdade

`NativeDependencyManager.kt` (versão, URLs, tamanhos e SHA-256 por ABI) é o
contrato; o app valida o SHA-256 do ZIP baixado antes de instalar os componentes.

## Rotas

| Rota | Verificador |
|---|---|
| Release somente do APK | confirmar que não há mudança em `NativeDependencyManager.kt` nem no contrato dos pacotes |
| Release do pacote nativo | `.\scripts\build-android-native-dependencies.ps1 -Version <N>` (ver [native-dependencies/README.md](../../native-dependencies/README.md)) |
| Aceitação do pacote nativo | `.\scripts\verify-native-dependencies.ps1 -Version <N> -OutputDir native-dependencies\build` |

## Regras

- Sem mudança nativa: não gerar, não aceitar e não republicar ZIPs; os pacotes do R2
  continuam sendo reutilizados.
- Com mudança nativa: gerar núcleo novo, aceitar pelo verificador e só então promover
  APK e ZIPs juntos. Pacote publicado é imutável — correção é versão nova.
- O fluxo focal do Whisper e o passo a passo completo estão no
  [UPDATE.md](../../UPDATE.md) §3.1.
- Espelhamento e verificação SHA-256 de modelos GGUF/VAD no R2 usam o manifesto
  único [.github/r2-models.sha256](../../.github/r2-models.sha256).
