# Validação do harness e do app

## Suíte contratual do harness

A suíte abaixo é obrigatória antes dos gates Android e deve ser executada em
modo silencioso:

    & .\scripts\tests\validate-agent-harness.tests.ps1 -Quiet

Ela verifica o bootstrap do gate, a segurança do caminho de evidência, o
snapshot staged, a instalação idempotente do hook e a execução real do
pre-commit em um repositório temporário. O teste do instalador nunca deve
alterar a configuração local do clone de desenvolvimento.

## Roteador de código (rotas + bloco canônico)

O mapa de rotas fica em `MODULE-MAP.md` e o bloco curado é espelhado no
`AGENTS.md`; o gate compara os dois:

    & .\scripts\tests\code-map.tests.ps1 -Quiet   # contrato do adaptador
    & .\scripts\check-code-map.ps1 -Quiet          # rotas + espelho (somente leitura)

Só `-Sync` escreve no `AGENTS.md`, e apenas o bloco entre `code-map:begin` e
`code-map:end`; ele é idempotente. O check e o hook nunca autoeditam o mapa.

## Gates Android

    & .\scripts\validate-agent-harness.ps1 -RunAndroidGates -Quiet -Json -EvidencePath build\harness-validation.json

O arquivo de evidência só é aceito em caminho dentro da raiz e ignorado pelo
Git. Falhas devem preservar exit code não-zero e diagnóstico redigido.

O gate roda, nesta ordem: `staged-snapshot-consistency` (só com `-Staged`),
`repo-hygiene`, `git-diff-check`, `module-map-consistency`,
`code-map-consistency`, `context-budget`, `harness-self-tests` (só com `-Staged` e mudança em
`scripts/`/`.githooks/`) e, com `-RunAndroidGates`, `android-gates`
(`testDebugUnitTest`, `lintDebug`, `assembleDebug`; com `-AffectedOnly -Staged`
só quando `app/`, `gradle/`, `MODULE-MAP.md` ou build files entram no índice).
`git-diff-check` reprova **qualquer** arquivo do working tree com espaço em
branco ruim, inclusive WIP alheio: isole o trabalho alheio, nunca edite o que
não é seu para "limpar" a árvore.

## Atualizador do APK

O AppUpdateChecker possui teste focal em
app/src/test/java/br/gov/sp/pcsp/launcher/AppUpdateCheckerTest.kt.
Use o teste focal para mudanças no contrato HTTP, comparação de versão, asset
sig.apk, download ou retry:

    & .\gradlew.bat --quiet :app:testDebugUnitTest --tests "br.gov.sp.pcsp.launcher.AppUpdateCheckerTest" --console=plain
