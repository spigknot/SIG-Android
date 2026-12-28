# UPDATE.md — Procedimento completo de geração de nova versão (SIG Android)

> Este documento é a FONTE DA VERDADE para gerar e publicar uma nova versão do SIG Android.
> Siga EXATAMENTE esta ordem. Cada passo tem comandos literais, verificações e os
> pitfalls já vividos. Se um passo falhar, NÃO pule — pare, registre o comando e a
> mensagem exata e resolva conforme a seção "Pitfalls e resolução".
>
> **Auditoria INT-15 (28/12/2026):** o fluxo foi reordenado e reescrito em PowerShell 7 —
> a worktree de preparação nasce de `origin/main` ANTES do bump; a worktree de build
> limpo é outra, criada depois do CI da `main`; o único `sig.apk` sai dela e é o mesmo
> arquivo no emulador, no GitHub e na cópia opcional para `O:\` (depois da publicação).
> Trechos marcados como **histórico** não fazem parte do fluxo atual.
>
> **Auditoria INT-16 (28/12/2026):** três endurecimentos. (a) os pacotes externos são
> comparados com a **última release publicada** (commit real da tag × base candidata),
> não com o diff do bump, e a prova remota é exigida antes do bump; preparação nativa
> é fluxo próprio, fora do PR de versão. (b) o hash do **candidato**
> (`shaCandidato`), a **auditoria do APK** (`auditoria`) e o **aceite do emulador**
> (`aceite`) são registros separados; o aceite só existe depois de todos os testes e
> é exigido no §6.1 e revalidado no §6.2. (c) os blocos carregam estado e usam
> `git -C $repo` (inclusive `ls-remote`), validam serial/alvo virtual antes de todo
> comando de teste e separam logcat do antigo e do novo.
>
> **Auditoria INT-17 (28/12/2026):** o validador do §1.1 passou a exigir **ao menos um
> pacote** provado e a validar **cada arquivo do manifesto** (nome não vazio, bytes > 0,
> SHA-256 de 64 hexadecimais); a lista de declarantes externos ganhou os catálogos e
> origens de Whisper (ggml no R2, ONNX no HF, contratos NPU por modelo).
>
> **Auditoria INT-18 (28/12/2026):** o §1 virou três etapas: **§1.1** detecta e classifica
> (grava `pendente`, invalidando o aceite anterior, ou `sem-mudanca`, ou `revisar`);
> **§1.2** só então coleta a prova remota; **§1.3** valida o recibo contra um inventário
> esperado conferido na base candidata (independente do recibo) e só então grava `aceita`.
> Cobertura exata por identidade (falta, duplicata ou objeto alheio bloqueiam), bytes,
> SHA-256 e, em ZIP, membros contra o manifesto real. O §2.1 recusa classificação
> ausente, pendente, falha, revisar ou de outra base. A linha histórica da INT-17 foi
> corrigida: na INT-16 só `pacotes: []` passava; `pacotes` ausente já falhava.

> **Auditoria INT-19 (28/12/2026):** a retomada depois do aceite nativo ganhou a classe
> `nativo-coberto`. Fonte/script de build nativo já coberto por pacote aceito da base candidata
> deixa de ser `preparacao-nativa`, mas só com o registro independente `aceite-nativo.json`
> conferido contra o inventário, a base e o contrato (§1.1). Ela grava `pendente` sem autorizar
> geração; §§1.2–1.3 e §2.1 continuam obrigatórios. Fonte nova ou cobertura não comprovada
> continua em `revisar` + `preparacaoNativa=true` (§3.1, autorização separada).

---

## 0. Visão geral do fluxo

```text
fetch de origin/main e conferencia da base (esperada = $baseEsperada)
 -> §1.1 detectar mudancas desde o commit real da tag publicada e classificar por ggml/R2, ONNX/HF (revisao fixada), NPU/QAIRT, pacote nativo por ABI e fonte/script nativo ja coberto por pacote aceito da base candidata (nativo-coberto + aceite-nativo.json); gravar pendencia invalidando aceite anterior (ou sem-mudanca, ou revisar)
    -> §1.2, so com classificacao pendente: coletar a prova remota de cada objeto esperado (HEAD/tamanho, download/SHA-256, manifesto real do ZIP)
    -> §1.3 validar o recibo contra o inventario esperado conferido na base (identidade/bytes/SHA/membros); so entao gravar aceita
    -> §2.1 so libera com classificacao sem-mudanca ou aceita da base candidata; ausente/pendente/falha/revisar/outra base = PARAR
    -> preparacao nativa necessaria (classificacao revisar + preparacaoNativa=true): §3.1 somente com autorizacao explicita e separada; ggml/ONNX nao geram nativo
 -> worktree de PREPARACAO (nova, de origin/main; local.properties, hook, limpa)
 -> bump da versao (3 lugares: APP_VERSION, versionCode, versionName)
 -> gate na preparacao: testDebugUnitTest --rerun + lintDebug --rerun + assembleDebug --rerun
 -> commit da versao = $commitVersao -> branch release/<versao> -> PR + CI verde no mesmo SHA
 -> reconferencia da base + push direto sem forca de $commitVersao para a main
 -> PR integrado (fast-forward, sem merge commit/squash) + CI de push da main verde no mesmo SHA
 -> worktree de BUILD LIMPO (outra worktree, em $commitVersao) -> clean :app:assembleDebug
 -> conferencia do APK -> UMA copia sig.apk com caminho absoluto, a partir desse build limpo -> $shaCandidato (hash do candidato, NAO e aceite)
 -> auditoria do APK (versao/pacote, assinatura, DEX) -> registro $estado.auditoria = ok
 -> teste no emulador (alvo explicito verificado como virtual) por cima do antigo, com preferencia
    -> confirmacao manual explicita + logcat do novo -> registro $estado.aceite (versao+commit+hash)
 -> autorizacao explicita + tag ainda inexistente + main ainda no SHA aprovado
    + ACEITE revalidado (versao+commit+hash) + hash do arquivo ainda igual ao aceite
 -> release GitHub (tag no $commitVersao, UNICO asset sig.apk)
 -> conferir tag, versao mais recente (Latest), historico e asset unico
 -> baixar de novo em destino separado e comparar SHA-256 com o hash aceito (divergiu = erro)
 -> O:\sig.apk (opcional, DEPOIS da publicacao verificada: revalidar a origem antes, conferir o destino depois)
 -> oferta de atualizacao no emulador: antigo do zero oferece; novo instalado por install -r nao oferece
```

- **Distribuição do APK**: GitHub Releases (`spigknot/SIG-Android`), asset `sig.apk` — cada versão vira uma release nova e o histórico é preservado (NUNCA deletar releases anteriores). A mais recente fica marcada `Latest` e é a que o update checker oferece.
- **Dependências nativas** (ffmpeg/whisper/silero/**onnxruntime do Granite**, baixadas na 1ª execução): Cloudflare R2, SEMPRE no bucket `sig-android`. A versão, URL, SHA-256 e tamanho vigentes de cada ABI ficam no contrato de `NativeDependencyManager.kt` (`COMPONENT_VERSION`, URLs e `PackageSpec`) — este texto não fixa a versão do dia; não copie URL/versão antigas (`v2`, `v13→v14`) como instrução. Os ZIPs são versionados separadamente e NÃO são regenerados a cada release somente do APK. **O APK NÃO embute o ONNX Runtime** (o `app/build.gradle` exclui `libonnxruntime*.so` via `packaging.jniLibs.excludes`) — o `NativeDependencyManager.activateIfInstalled` seta `onnxruntime.native.path` para o `libDir` do pacote, e o loader do ONNX carrega as duas libs de lá. O Google Drive está APOSENTADO para o app novo (APKs antigos ainda usam o Drive — não mexer nos arquivos de lá enquanto houver APKs antigos em campo).
- **Credenciais R2**: usar um `release/r2_config.json` local e ignorado pelo Git (modelo em `release/r2_config.example.json`), com `endpoint`, `access_key_id`, `secret_access_key` da chave dedicada ao bucket `sig-android` E TAMBÉM `bucket: "sig-android"` + `public_base: "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev"` (completar com esses campos — o SIG Android usa SOMENTE o bucket `sig-android`; NUNCA usar o `r2_config.json` do SIG Windows, que aponta para o bucket `sig` de outro projeto). Não gravar tokens `cfat...` no projeto, não imprimir credenciais em exemplos/logs e não passar token em linha de comando.
- **Verificação de atualização**: o app consulta `releases/latest` do GitHub na abertura (silencioso) e compara com o `APP_VERSION` embutido — por isso o bump do `APP_VERSION` é OBRIGATÓRIO a cada versão.

## 0.1 Contexto essencial

- **Ambiente dos exemplos: PowerShell 7 (`pwsh`).** Todos os blocos de código estão em PowerShell 7, com caminhos absolutos e `throw` em toda verificação crítica (inclusive `$LASTEXITCODE` de executáveis e chamadas `gh`). Não há exemplos em bash/MSYS neste fluxo.
- **Duas worktrees com papéis separados:**
  - **Worktree de preparação** (`$prep`, ex. `E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\preparacao\arvore`): nova, criada a partir da `origin/main` **conferida**, recebe o bump, o gate de verificação e o commit. **O APK do primeiro gate não sai da preparação** — não vá para o emulador, GitHub ou `O:\`.
  - **Worktree de build limpo** (`$build`, ex. `E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\build-limpo\arvore`): outra worktree, criada **depois** do CI verde da `main`, no commit exato `$commitVersao`. É dela que sai o APK, a única cópia `sig.apk`, o teste no emulador e a publicação.
  - O checkout de trabalho `D:\Projetos\SIG` (WIP) **não** é usado para lançar; nunca use o `HEAD` de outra worktree no lugar de `$commitVersao`.
- **Sessão e transporte de estado:** cada bloco pode ser colado em um processo `pwsh` 7 novo. No fim do §1 o estado é gravado em `$estadoArquivo` (JSON, dentro da pasta da rodada); os blocos seguintes começam carregando `$estadoArquivo` e revalidando os valores (base, commit, versão, hash). Não dependa de variável de um processo em outro: transporte e revalide explicitamente. Os caminhos `$rodada`/`$estadoArquivo` dos exemplos usam `LANCAMENTO-AAAAMMDD`; troque `AAAAMMDD` pela data local do lançamento (mesma data de `$dia`).
- **Branch**: `main` é a publicada. O commit da versão vai primeiro para a branch `release/<versão>` (`git push origin HEAD:refs/heads/release/<versão>`), com PR e CI verde no mesmo SHA; só então o MESMO commit avança a `main` por push direto **sem `--force`** (`git push origin "${commitVersao}:refs/heads/main"`), e o CI verde da `main` nesse SHA vem antes do build limpo e da release. `git push origin main` NÃO é alternativa: use sempre o SHA fixado em `$commitVersao`.
- **Versão nova**: a versão atual está em TRÊS lugares (todos precisam subir juntos, dentro da worktree de preparação):
  1. `app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt` → `const val APP_VERSION = "YYYYMMDD_NNN"`
  2. `app/build.gradle` → `versionCode` (incrementar em 1)
  3. `app/build.gradle` → `versionName` (incrementar em 1)
- **Formato da versão**: `YYYYMMDD_NNN`. Se a última versão for do MESMO dia, é o número sequencial seguinte (ex.: `20260823_001` → `20260823_002`); se o dia MUDOU, reinicie em `_001` com a data de hoje (ex.: `20260911_001` → `20260914_001`) — nunca continue a numeração do dia anterior. O `APP_VERSION` usa underscore; a comparação do checker ignora `_`/`-` (tags antigas como `20260817-002` continuam válidas).
- **APK de saída**: o build limpo (§5) gera `app\build\outputs\apk\debug\app-debug.apk` na **worktree de build limpo**; dela sai **uma única cópia** `sig.apk` (caminho absoluto `$apkSig`, ex. `...\entrega\sig.apk`). O mesmo arquivo `$apkSig` é usado no emulador, no GitHub e na cópia opcional para `O:\sig.apk`.
- **Destino O:\\**: `O:\sig.apk` (MESMO nome sempre), copiado do `$apkSig` **depois** da publicação verificada. Se `O:\` estiver desmontado ou a cópia falhar, registre que a cópia opcional não foi feita — isso **não invalida** a publicação já verificada no GitHub.
- **Trabalho alheio**: se a worktree de preparação não estiver limpa (alteração rastreada inesperada, não rastreado, WIP de outra sessão), **pare e relate**. Não restaure, mova, esconda nem "arrume" trabalho alheio como etapa do lançamento (procedimentos antigos estão marcados como histórico nos pitfalls).

## 0.2 Regras obrigatórias (não negociáveis)

1. **Preparação antes do bump:** a worktree de preparação é criada a partir de `origin/main` conferida **antes** de editar os três campos. Bump só na worktree de preparação.
2. **Gate completo na preparação**: `.\gradlew.bat :app:testDebugUnitTest --rerun :app:lintDebug --rerun :app:assembleDebug --rerun --console=plain` — os TRÊS juntos, com `--rerun` depois de CADA tarefa (assembleDebug sozinho prova só compilação; `--rerun` só no fim deixa teste/lint em UP-TO-DATE). Critério: `BUILD SUCCESSFUL` e código de saída 0. NUNCA publicar com FAIL. O APK desse gate é só de verificação e fica na preparação.
3. **Bump em 3 lugares** (§2) — esquecer o `APP_VERSION` quebra o update checker (o app novo se ofereceria a própria versão como atualização).
4. **APK no GitHub SEMPRE**: asset com o nome exato `sig.apk`, tag = `YYYYMMDD_NNN`. Histórico preservado — NUNCA deletar releases anteriores nem mover/apagar tags; a nova vira `Latest` automaticamente (não usar `--draft`, `--prerelease` nem `--latest=false`, senão o update checker não a oferece).
5. **APK no O:\\ (opcional, depois)**: copiar `$apkSig` para `O:\sig.apk` depois da publicação verificada; falha/ausência da unidade → registrar sem invalidar a publicação verificada; nunca usar outro arquivo.
6. **Verificar o SHA-256 do asset publicado** contra o hash do arquivo aceito no emulador (`$estado.aceite.sha` = `$shaCandidato`): baixar de novo em destino separado e comparar; divergência tem de interromper com erro (`throw`), não apenas imprimir aviso (lição: o GitHub já serviu APK velho — nunca confiar em data/aparência).
7. **PR + CI verde antes da main, e CI verde da main antes da release**: o commit da versão vai primeiro para `release/<versão>`; só depois de o PR e o CI de push da `main` passarem no mesmo commit a release é criada. Só o commit aprovado (`$commitVersao`) pode ir à `main`, por push direto sem força.
8. **NUNCA embutir chaves de API** no código/APK (campos nascem vazios; o usuário digita nas configurações). Não commitar `local.properties`, `release/r2_config.json` nem `app/src/main/assets` com segredos. Não expor credenciais em exemplos, saídas ou logs.
9. **NUNCA `System.load` manual** das libs do pacote nativo (SIGSEGV) — o FFmpegKit carrega via `sig.native.library.dir`. `smart-exception-java 0.2.1` é OBRIGATÓRIO no build.gradle (vacina `FfmpegKitClasspathTest`).
10. **Pacote externo é condicional e classificado contra o commit real da última release publicada.** Antes do bump, o §1.1 detecta mudanças desde a tag publicada e classifica cada mudança relevante por família — `ggml-r2` (arquivos ggml avulsos), `onnx-hf` (revisão HF fixada), `npu-qairt` (ZIPs NPU/QAIRT) e `nativo-abi` (ZIP do pacote nativo por ABI) — usando o inventário esperado preparado e revisado a partir dos contratos da base candidata. `preparacao-nativa` é só para fonte/script de build nativo que exija pacote novo: registra `revisar` + `preparacaoNativa=true` e encaminha ao §3.1 apenas com autorização explícita e separada; `revisar` é impacto não delimitado, sem prova. `nativo-coberto` é a retomada do §1.1: fonte/script nativo já coberto pelo pacote aceito da base candidata, comprovado pelo registro independente `aceite-nativo.json`; grava `pendente` sem autorizar nova geração e não dispensa §§1.2–1.3. Os dados exigem prova remota exata de cada objeto (identidade, bytes, SHA-256; ZIP também contra o manifesto real e membros) antes do bump; cobertura exata, sem faltante, duplicata ou objeto alheio. `sem-mudanca` não exige prova nem download. O §1.3 só aceita o recibo contra o inventário e o §2.1 só permite bump com `sem-mudanca` ou `aceita` da base candidata. Este roteiro não gera, não aceita e não envia pacote; o PR somente de versão contém só os arquivos do bump.
11. Não inventar resultados nem números: tudo que for reportado deve vir da saída real dos comandos.
12. Se QUALQUER etapa executada falhar: PARE imediatamente e reporte o erro exato (mensagem + o comando que falhou), registrando o estado; não contorne por conta própria fora deste documento. Em caso de release com rascunho/upload interrompido, não publique às cegas (§6.2).
13. Nunca use `--force`, `--no-verify`, merge commit, squash ou reescrita; o hook (`core.hooksPath = .githooks`) roda normal. Não realinhe nem mova branch local.
14. Ao terminar, revise e atualize este documento se algo divergiu (seção 9 — Manutenção do documento).
15. **Prova do teste separada e obrigatória (§5, §5.1):** `$shaCandidato` é só o hash do candidato (cópia única `sig.apk` do build limpo); `$estado.auditoria` é o resultado da auditoria do APK (versão/pacote, assinatura, DEX); `$estado.aceite` é o aceite do emulador. O aceite SÓ é gravado depois de verificar instalação por cima (`install -r`), preferência preservada, telas e logcat do pacote, com **confirmação manual explícita** das verificações visuais. O aceite é vinculado a **versão + commit + hash**, é invalidado ao reiniciar ou falhar o teste e é **relido e exigido** nas pré-condições (§6.1) e imediatamente antes da release (§6.2). Sem teste, estado incompleto ou divergência = parar. `$autorizacao` é autorização humana, separada do aceite e nunca derivada dele.
16. **Blocos independentes:** cada bloco carrega o estado do JSON e usa `git -C $repo` (inclusive `ls-remote`, com o `origin` do SIG confirmado), nunca um `git` implícito no diretório corrente. Depois de todo executável crítico (inclusive `git status`, abertura do app, leitura e limpeza de logs/dumps) confira `$LASTEXITCODE` imediatamente. Antes de qualquer comando de teste, valide `$serial` esperado (`emulator-...`) e alvo virtual (`get-state == device`, `ro.kernel.qemu == 1`), inclusive no bloco isolado do logcat. `has died` de outro processo NÃO é queda do SIG; separe logcat do antigo e do novo.

## 1. Preparação — worktree de preparação (antes do bump)

Pré-requisitos: `gh auth status` autenticado como `spigknot` (escopos `repo` e `workflow`; se falhar: `gh auth login`); Java/Gradle OK (o build usa o wrapper `.\gradlew.bat`); notas da versão num arquivo absoluto existente (`$notas`); credenciais R2 locais somente quando houver publicação nativa (§3.1) — uma release somente do APK não exige upload R2.

Antes de começar, confira a `origin/main` no remoto (`git -C $repo ls-remote origin refs/heads/main`) e compare com o SHA base esperado da rodada (`$baseEsperada`). Se a base mudou, pare e relate. O bloco abaixo faz `git fetch origin main`, confere `origin/main == $baseEsperada`, cria a worktree de preparação a partir dela, copia `local.properties`, confere o hook e exige a árvore limpa. Se `core.hooksPath` não for `.githooks`, ajuste o checkout existente (`git -C $repo config core.hooksPath .githooks`) e repita; nunca `--no-verify`.

```powershell
$ErrorActionPreference = 'Stop'

# Caminhos absolutos da rodada (troque AAAAMMDD pela data local do lancamento).
$rodada        = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD'
$repo          = 'E:\SIG-whisper-testes\ASW4-PORTE\arvore'
$prep          = Join-Path $rodada 'preparacao\arvore'
$estadoArquivo = Join-Path $rodada 'estado-lancamento.json'
$notas         = Join-Path $rodada 'notas\NOTAS-DA-VERSAO.md'
$baseEsperada  = '144e56e726e4adbe70c686f75ff98b1c4d4e7f00'   # SHA da origin/main conferida para esta rodada; substitua pelo SHA conferido na sua

if (-not (Test-Path -LiteralPath $notas -PathType Leaf)) { throw "Notas da versao ausentes: $notas" }
if (-not (Test-Path -LiteralPath (Join-Path $repo '.git'))) { throw "Checkout existente nao encontrado: $repo" }

git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch origin main falhou' }
$baseMain = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main falhou' }
if ($baseMain -ne $baseEsperada) { throw "origin/main mudou: $baseMain (esperado $baseEsperada). Pare." }

if (Test-Path -LiteralPath $prep) { throw "Worktree de preparacao ja existe: $prep. Pare; nao reutilize nem apague." }
New-Item -ItemType Directory -Path $rodada -Force | Out-Null
git -C $repo worktree add --detach $prep $baseMain
if ($LASTEXITCODE -ne 0) { throw 'git worktree add da preparacao falhou' }

Set-Location -LiteralPath $prep
Copy-Item -LiteralPath (Join-Path $repo 'local.properties') -Destination (Join-Path $prep 'local.properties') -Force
$localProps = Join-Path $prep 'local.properties'
if (-not (Select-String -LiteralPath $localProps -Pattern '^sdk\.dir=' -Quiet)) { throw 'local.properties sem sdk.dir' }

$hooksPath = (git config --get core.hooksPath | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $hooksPath -ne '.githooks') { throw 'core.hooksPath nao e .githooks; ajuste o checkout existente e repita' }
if (-not (Test-Path -LiteralPath (Join-Path $prep '.githooks\pre-commit') -PathType Leaf)) { throw '.githooks/pre-commit ausente' }
$headPrep = (git rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou na preparacao' }
if ($headPrep -ne $baseMain) { throw 'HEAD da preparacao difere da base' }
$alteracoes = @(git status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status falhou' }
if ($alteracoes.Count -gt 0) { throw "Trabalho alheio ou sujeira na preparacao; pare e relate: $($alteracoes -join ' | ')" }

$estado = [ordered]@{
    rodada = $rodada; repo = $repo; prep = $prep; baseMain = $baseMain
    notas = $notas; estadoArquivo = $estadoArquivo
}
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"PREPARACAO OK: $prep (base $baseMain)"
```

## 1.1 Detecção e classificação — última release publicada × base candidata (ANTES do bump)

A classificação **não** se decide pelo diff do bump (`$baseMain..HEAD`, que só tem os arquivos de versão). Identifique a **release publicada anterior** (`isLatest` antes desta rodada) e o **commit real da tag** dela (a linha `^{}` quando a tag é anotada; a linha direta quando é leve, como no remoto atual). Compare esse commit com a base candidata (`$baseMain`) nos **contratos, fontes nativas e artefatos relevantes**.

A ordem é obrigatória: **§1.1 detecta e classifica** (grava `pendente` e invalida qualquer aceite anterior, ou grava `sem-mudanca`, ou para em `revisar`); **§1.2** só então coleta a prova remota; **§1.3** valida o recibo e só então grava `aceita`. O **§2.1** recusa classificação ausente, `pendente`, `falha`, `revisar` ou de outra base. Sem mudança relevante não há download nem prova.

**Retomada após o aceite nativo.** Mudança em fonte/script de build nativo (`$caminhosPreparacaoNativa`) não é classe de dado: não se resolve apagando caminho do diff, trocando a tag de referência ou baixando a versão do contrato. Para a retomada, o inventário declarado à mão marca cada fonte/script já coberto pelo pacote aceito da base candidata como `nativo-coberto` (com `objetos: []`) e `$rodada\aceite-nativo.json` traz o registro independente desse aceite. O §1.1 confere mecanicamente: (i) o registro é da mesma base e aponta o SHA-256 do próprio `inventario-esperado.json` desta rodada; (ii) `origemEvidencia` foi preenchida, e o mérito/autenticidade dessa evidência (quem aceitou, quando e com qual recibo) é revisão humana; (iii) `contratoVersao` é igual ao `COMPONENT_VERSION` lido do `NativeDependencyManager.kt` da base; (iv) os `pacotes` do registro cobrem exatamente as ABIs declaradas por `PackageSpec` no contrato da base e batem, por ABI, com a URL, os bytes e o SHA-256 dos objetos `nativo-abi` do inventário (que também precisam existir literalmente no contrato); (v) `fontes` cobre exatamente as mudanças `nativo-coberto`, e cada `sha256` é o SHA-256 dos bytes UTF-8 do conteúdo textual de `git show "<base>:<caminho>"` com linhas unidas por LF e sem a quebra final. Ausente, divergente ou com sobra = `revisar` + `preparacaoNativa=true`. Válido, grava `pendente` com `retomadaNativa=true` e `aceiteNativoSha256`, sem autorizar nem disparar geração; §§1.2–1.3 continuam obrigatórios e só o aceite deles libera o §2.1. `autorizacaoNativa` é removida em toda nova detecção; o §3.1 segue exigindo `preparacaoNativa=true` + autorização explícita e separada. Qualquer falha posterior invalida o aceite anterior.

### Inventário esperado (preparado e revisado à mão, independente do recibo)

Quando houver mudança relevante, crie em `$rodada\inventario-esperado.json` a tabela **esperada** — preparada por revisão humana a partir dos contratos da **base candidata**, com referência ao arquivo/símbolo, à base e à tag anterior. Ela **não** é derivada do recibo e não é produzida por parser de Kotlin. O §1.1 confere que o inventário cobre exatamente os caminhos relevantes e que cada `contrato.trecho` existe literalmente no arquivo da base; a ligação símbolo → objeto e a delimitação do impacto são **conferência humana** (declarada em `revisaoHumana`). O validador não parseia Kotlin nem descobre objetos sozinho.

| classe | objeto esperado | identidade (origem + …) | prova | gera nativo? |
|---|---|---|---|---|
| `ggml-r2` | cada arquivo ggml avulso no R2 (ex.: `ggml-tiny.bin`) | origem = base URL do R2 + `caminho` = nome do arquivo | bytes/SHA do arquivo externo; `manifesto.arquivos` com **um** registro igual ao arquivo | **não** |
| `onnx-hf` | cada arquivo ONNX/tokenizer/config do modelo | origem = URL do repositório HF + `revisao` = commit fixado de 40 hex + `caminho` no repo (`onnx/…` ou raiz) | URL exata `/resolve/<revisão>/<caminho>`, bytes/SHA; `manifesto.arquivos` com **um** registro igual ao arquivo | **não** |
| `npu-qairt` | cada ZIP de pacote NPU/QAIRT referenciado pelo contrato (por família/modelo/versão) | origem + `caminho` do ZIP | bytes/SHA do ZIP + membros contra o `manifest.json` real | **não** |
| `nativo-abi` | cada ZIP do pacote nativo por ABI (`arm64-v8a`, `x86_64`) já publicado e referenciado pelo contrato | origem + `caminho` do ZIP + `abi` | bytes/SHA do ZIP + membros contra o `manifest.json` real | **não** (contrato de pacote já publicado) |
| `preparacao-nativa` | mudança em fonte/script de build nativo que exige **novo** pacote (ex.: `app/src/main/cpp/…`, `scripts/build-android-native-dependencies.ps1`, `scripts/build-whisper-native-update.py`) | caminho da mudança; **não** lista objetos de prova | não há prova de pacote publicado que cubra fonte nova: §1.1 grava `revisar` + `preparacaoNativa=true` e bloqueia | **sim, só §3.1** (autorização explícita e separada) |
| `nativo-coberto` | fonte/script de build nativo já coberto por pacote aceito da base candidata (exige `$rodada\aceite-nativo.json`; não é classe de dado) | `caminho` em `$caminhosPreparacaoNativa`; `objetos: []` | registro independente do aceite (base, SHA do inventário, origem da evidência, versão do contrato, conteúdo dos fontes e ZIPs das ABIs), conferido no §1.1; ausente ou divergente = `revisar` + `preparacaoNativa=true` | **não** gera; §1.1 grava `pendente` e §§1.2–1.3 continuam obrigatórios |
| `revisar` | impacto não delimitável, contrato ambíguo ou pacote novo de NPU/QAIRT ainda não aceito | — | **pare para revisão humana**; não aceite pacote genérico nem invente objeto | não automaticamente |

- **Cobertura exata:** cada `mudancas[].caminho` é um dos caminhos relevantes (os mesmos padrões de `$caminhosExternos` do bloco); para cada `caminho`, declare `classe` e `objetos` (ids do inventário) que a mudança pode alterar naquele contrato. Monte o inventário comparando o contrato da base candidata com o da tag anterior (`git diff $commitAnterior $baseMain -- <arquivo>`): o que mudou de endereço, revisão, bytes ou SHA-256 precisa estar em `objetos`. Liste todos os objetos afetados — na dúvida sobre o impacto, use `classe: "revisar"` e pare. Objeto esperado sem mudança relacionada, mudança sem objeto, classe divergente, id duplicado ou objeto fora da lista = revisão (não aceite).
- **Evidência na base:** cada `objetos[]` tem `id`, `classe`, `origem`, `caminho`, `bytes`, `sha256` (64 hex minúsculos) e, quando couber, `revisao` (ONNX, 40 hex fixados) ou `abi` (só `nativo-abi`). `contrato.arquivo` é relativo à raiz do repositório; `contrato.simbolo` é o símbolo/constante que declara o objeto; `contrato.trecho` são as linhas desse arquivo na **base candidata** que carregam a identidade, os bytes e o SHA-256 (copie literalmente, inclusive quebras de linha e indentação). O bloco exige que `trecho` exista em `git show "$baseMain:$arquivo"`, que `simbolo` apareça no arquivo e que o trecho (sem `_`) contenha os `bytes`, o `sha256` e, para ONNX, a `revisao`; para ggml, o nome do arquivo. Referências de leitura (não fixam valores aqui): `WhisperLocalCatalog.kt` (`ggmlFileName/ggmlBytes/ggmlSha256`), `WhisperOrtModelCatalog.kt` (`REVISION*`, `Entry`) e `WhisperOrtModelDownload.kt` (`basePara`, `caminhoRemoto`), `WhisperNpuModelos.kt` (`Contrato.zipBytes/zipSha256`), `NativeDependencyManager.kt` (`packages`, `PackageSpec`) e `QairtDependencyManager.kt` (`PACKAGE_URL/PACKAGE_SHA256/PACKAGE_BYTES`).

Forma do inventário (placeholders entre `< >`; **não** use valores fictícios como reais):

```json
{
  "base": "<$baseMain>",
  "releaseAnterior": "<$commitAnterior>",
  "revisaoHumana": "<quem> conferiu em <data>, na base e na tag anterior: <arquivo:símbolo> -> <objeto>; confere também <o que depende de conferência humana>",
  "mudancas": [
    { "caminho": "app/src/main/java/br/gov/sp/pcsp/launcher/WhisperLocalInstall.kt",
      "classe": "ggml-r2", "objetos": ["ggml:<arquivo>.bin"] }
  ],
  "objetos": [
    { "id": "ggml:<arquivo>.bin", "classe": "ggml-r2",
      "origem": "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/models/whisper",
      "caminho": "<arquivo>.bin", "bytes": 1234, "sha256": "<64 hex>",
      "contrato": { "arquivo": "app/src/main/java/br/gov/sp/pcsp/launcher/WhisperLocalCatalog.kt",
        "simbolo": "ggmlSha256",
        "trecho": "<linhas literais do contrato na base, com ggmlFileName, ggmlBytes e ggmlSha256>" } }
  ]
}
```

Para `onnx-hf` acrescente `"revisao": "<40 hex>"` ao objeto; para `nativo-abi`, `"abi": "arm64-v8a"` ou `"x86_64"`. Para `preparacao-nativa` ou `revisar`, `objetos: []` na mudança e nenhum objeto correspondente.

Forma do registro independente da retomada (`$rodada\aceite-nativo.json`; `fontes` tem uma entrada por mudança `nativo-coberto`, `pacotes` uma por ABI exigida no contrato):

```json
{
  "base": "<$baseMain>",
  "inventarioSha256": "<64 hex do inventario-esperado.json desta rodada>",
  "origemEvidencia": "<relatorio/recibo/URL/data/quem aceitou o pacote nativo da base; evidencia independente, nao autorizacao de geracao>",
  "contratoVersao": "<COMPONENT_VERSION literal do NativeDependencyManager.kt na base>",
  "fontes": [
    { "caminho": "app/src/main/cpp/<arquivo>.h", "sha256": "<SHA-256 do conteudo da fonte na base: linhas unidas por LF, sem quebra final>" }
  ],
  "pacotes": [
    { "abi": "arm64-v8a", "url": "https://.../<pacote>-arm64-v8a.zip", "bytes": 1234, "sha256": "<64 hex do ZIP>" },
    { "abi": "x86_64", "url": "https://.../<pacote>-x86_64.zip", "bytes": 1234, "sha256": "<64 hex do ZIP>" }
  ]
}
```

### Bloco do §1.1 — detectar, invalidar o aceite anterior e classificar

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $baseMain = $estado.baseMain
if (-not $rodada -or -not $repo -or $baseMain -notmatch '^[0-9a-f]{40}$') { throw 'estado sem rodada/repo/baseMain validos' }

# Invalida qualquer aceite anterior ANTES de revalidar; falha posterior nao o restaura.
$estado.pacotes = [ordered]@{
    classificacao = 'pendente'; base = $baseMain; releaseAnterior = $null; commitAnterior = $null
    arquivos = @(); objetos = @(); preparacaoNativa = $false; provaOk = $false; motivo = 'deteccao em andamento'
    retomadaNativa = $false; aceiteNativoSha256 = $null
}
# Autorizacao nativa e por rodada/base: uma nova deteccao exige autorizacao nova, a parte.
if ($estado.ContainsKey('autorizacaoNativa')) { $estado.Remove('autorizacaoNativa') }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

$remoto = (git -C $repo remote get-url origin | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $remoto -notmatch '^https://github\.com/spigknot/SIG-Android(\.git)?$') { throw "origin nao e o repositorio do SIG: $remoto" }
$ultima = @(gh release list --repo spigknot/SIG-Android --limit 1 --json tagName,isLatest | ConvertFrom-Json)
if ($LASTEXITCODE -ne 0 -or $ultima.Count -ne 1 -or -not $ultima[0].isLatest) { throw 'nao foi possivel ler a release publicada anterior (isLatest)' }
$versaoAnterior = [string]$ultima[0].tagName
$refsTag = @(git -C $repo ls-remote origin "refs/tags/$versaoAnterior" "refs/tags/$versaoAnterior^{}")
if ($LASTEXITCODE -ne 0 -or $refsTag.Count -lt 1) { throw "nao foi possivel ler a tag publicada $versaoAnterior no remoto" }
$tagPeel = @($refsTag | Where-Object { $_ -match '\^\{\}$' }) | Select-Object -First 1
if ($tagPeel) { $commitAnterior = ($tagPeel -split '\s+')[0] } else { $commitAnterior = ($refsTag[0] -split '\s+')[0] }
if ($commitAnterior -notmatch '^[0-9a-f]{40}$') { throw "commit real da tag $versaoAnterior invalido: $commitAnterior" }
git -C $repo cat-file -e "$commitAnterior^{commit}"
if ($LASTEXITCODE -ne 0) { throw "commit $commitAnterior da tag $versaoAnterior nao existe localmente; fetch da tag e repita" }
$arquivosDaBase = @(git -C $repo diff --name-only $commitAnterior $baseMain)
if ($LASTEXITCODE -ne 0) { throw "git diff $commitAnterior $baseMain falhou" }

$caminhosExternos = @(
    '^app/src/main/cpp/',
    '^tools/qairt/',
    '^tools/npu/',
    '^scripts/build-android-native-dependencies\.ps1$',
    '^scripts/build-whisper-native-update\.py$',
    '^scripts/verify-native-dependencies\.ps1$',
    '^\.github/r2-models\.sha256$',
    '^app/src/main/assets/local_asr/catalog-v1\.json$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/NativeDependencyManager\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/QairtDependencyManager\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperLocalInstall\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperLocalCatalog\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperNpuModelos\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperOrtModelDownload\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperOrtModelCatalog\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperOrtNpuPacote\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/WhisperNpuPacoteQuant\.kt$',
    '^app/src/main/java/br/gov/sp/pcsp/launcher/ModelIdentityGate\.kt$'
)
$caminhosPreparacaoNativa = @(
    '^app/src/main/cpp/',
    '^scripts/build-android-native-dependencies\.ps1$',
    '^scripts/build-whisper-native-update\.py$'
)
$relevantes = New-Object System.Collections.Generic.List[string]
foreach ($arquivo in $arquivosDaBase) {
    foreach ($padrao in $caminhosExternos) {
        if ($arquivo -match $padrao) { $relevantes.Add([string]$arquivo); break }
    }
}
$relevantes = @($relevantes | Sort-Object -Unique)
$estado.pacotes.releaseAnterior = $versaoAnterior
$estado.pacotes.commitAnterior = $commitAnterior
$estado.pacotes.arquivos = @($relevantes)

if ($relevantes.Count -eq 0) {
    $estado.pacotes.classificacao = 'sem-mudanca'
    $estado.pacotes.motivo = 'nenhuma mudanca relevante desde a tag publicada'
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    'PACOTES: sem mudanca relevante desde a release publicada; §2.1 liberado sem prova nem download'
    return
}

$inventarioArquivo = Join-Path $rodada 'inventario-esperado.json'
$inventarioSha = $null
$inventario = $null
try {
    # Inventario manual, preparado a partir dos contratos da BASE CANDIDATA (nunca do recibo).
    if (-not (Test-Path -LiteralPath $inventarioArquivo -PathType Leaf)) { throw "inventario esperado ausente: $inventarioArquivo" }
    $inventarioSha = (Get-FileHash -LiteralPath $inventarioArquivo -Algorithm SHA256).Hash.ToLowerInvariant()
    $inventario = Get-Content -LiteralPath $inventarioArquivo -Raw | ConvertFrom-Json -AsHashtable
    if ($inventario.base -ne $baseMain -or $inventario.releaseAnterior -ne $commitAnterior) { throw 'inventario esperado nao corresponde a base/tag anteriores' }
    if (-not ([string]$inventario.revisaoHumana).Trim()) { throw 'inventario sem revisaoHumana declarada' }
    $classesDados = @('ggml-r2', 'onnx-hf', 'npu-qairt', 'nativo-abi')
    $classesMudanca = @('ggml-r2', 'onnx-hf', 'npu-qairt', 'nativo-abi', 'nativo-coberto', 'preparacao-nativa', 'revisar')
    $mudInv = @($inventario.mudancas | Where-Object { $null -ne $_ })
    $objInv = @($inventario.objetos | Where-Object { $null -ne $_ })
    $chavesMud = @($mudInv | ForEach-Object { [string]$_.caminho })
    if ($chavesMud.Count -ne $relevantes.Count -or (Compare-Object -ReferenceObject @($chavesMud | Sort-Object -Unique) -DifferenceObject @($relevantes | Sort-Object))) { throw 'inventario nao cobre exatamente as mudancas relevantes da base' }
    if (@($chavesMud | Sort-Object -Unique).Count -ne $chavesMud.Count) { throw 'inventario com mudanca duplicada' }

    $idsInv = New-Object System.Collections.Generic.List[string]
    foreach ($o in $objInv) {
        $idObjeto = [string]$o.id
        if (-not $idObjeto.Trim() -or $idObjeto -ne $idObjeto.Trim()) { throw 'objeto do inventario sem id valido' }
        if ($idsInv -contains $idObjeto) { throw "objeto duplicado no inventario: $idObjeto" }
        $idsInv.Add($idObjeto)
        $classe = [string]$o.classe
        if ($classe -notin $classesDados) { throw "classe invalida no inventario: $idObjeto ($classe)" }
        $origem = [string]$o.origem
        $caminho = [string]$o.caminho
        if ($origem -notmatch '^https://[^\s]+$' -or $origem.EndsWith('/')) { throw "origem invalida no inventario: $idObjeto" }
        if ($caminho -notmatch '^[A-Za-z0-9][A-Za-z0-9._\-/]*$' -or $caminho -match '\.\.|//|\\') { throw "caminho invalido no inventario: $idObjeto" }
        if ($o.bytes -eq $null -or $o.bytes -is [string] -or -not ($o.bytes -is [long] -or $o.bytes -is [int]) -or [long]$o.bytes -le 0) { throw "bytes invalidos no inventario: $idObjeto" }
        if ([string]$o.sha256 -notmatch '^[0-9a-f]{64}$') { throw "sha256 invalido no inventario: $idObjeto" }
        if ($classe -eq 'onnx-hf' -and [string]$o.revisao -notmatch '^[0-9a-f]{40}$') { throw "revisao congelada invalida no inventario: $idObjeto" }
        if ($classe -ne 'onnx-hf' -and $null -ne $o.revisao -and [string]$o.revisao) { throw "revisao so existe em onnx-hf: $idObjeto" }
        if ($classe -eq 'nativo-abi' -and -not ([string]$o.abi).Trim()) { throw "abi ausente no inventario: $idObjeto" }
        if ($classe -ne 'nativo-abi' -and $null -ne $o.abi -and [string]$o.abi) { throw "abi so existe em nativo-abi: $idObjeto" }
        $c = $o.contrato
        if (-not $c -or -not ([string]$c.arquivo).Trim() -or -not ([string]$c.simbolo).Trim() -or -not ([string]$c.trecho).Trim()) { throw "objeto sem contrato (arquivo/simbolo/trecho): $idObjeto" }
    }
    foreach ($m in $mudInv) {
        $caminhoMud = [string]$m.caminho
        $classeMud = [string]$m.classe
        if ($classeMud -notin $classesMudanca) { throw "classe de mudanca invalida: $caminhoMud ($classeMud)" }
        $objsMud = @($m.objetos | Where-Object { $null -ne $_ } | ForEach-Object { [string]$_ })
        if ($classeMud -in $classesDados) {
            foreach ($padrao in $caminhosPreparacaoNativa) {
                if ($caminhoMud -match $padrao) { throw "fonte de build nativo nao pode ser classificada como dado ($classeMud): $caminhoMud" }
            }
            if ($objsMud.Count -eq 0) { throw "mudanca sem objeto esperado: $caminhoMud" }
            if (@($objsMud | Sort-Object -Unique).Count -ne $objsMud.Count) { throw "mudanca com objeto duplicado: $caminhoMud" }
            foreach ($idObj in $objsMud) {
                $obj = @($objInv | Where-Object { [string]$_.id -eq $idObj })
                if ($obj.Count -ne 1) { throw "mudanca referencia objeto inexistente ou ambiguo: $caminhoMud -> $idObj" }
                if ([string]$obj[0].classe -ne $classeMud) { throw "mudanca e objeto tem classes diferentes: $caminhoMud -> $idObj" }
            }
        } else {
            if ($objsMud.Count -ne 0) { throw "mudanca $classeMud nao pode listar objetos: $caminhoMud" }
            if ($classeMud -eq 'preparacao-nativa') {
                $bateNativo = $false
                foreach ($padrao in $caminhosPreparacaoNativa) { if ($caminhoMud -match $padrao) { $bateNativo = $true; break } }
                if (-not $bateNativo) { throw "preparacao-nativa sem fonte de build nativo correspondente: $caminhoMud" }
            }
            if ($classeMud -eq 'nativo-coberto') {
                $bateNativo = $false
                foreach ($padrao in $caminhosPreparacaoNativa) { if ($caminhoMud -match $padrao) { $bateNativo = $true; break } }
                if (-not $bateNativo) { throw "nativo-coberto sem fonte de build nativo correspondente: $caminhoMud" }
            }
        }
    }
    foreach ($o in $objInv) {
        if (@($mudInv | Where-Object { @($_.objetos) -contains $o.id }).Count -eq 0) { throw "objeto esperado sem mudanca relacionada: $($o.id)" }
    }

    # Confere o inventario contra a BASE CANDIDATA (independente do recibo). Nao existe parser de Kotlin:
    # o trecho e copiado literalmente do contrato e a ligacao simbolo->objeto e revisada por humano.
    foreach ($o in $objInv) {
        $c = $o.contrato
        $linhasBase = @(git -C $repo show "${baseMain}:$($c.arquivo)")
        if ($LASTEXITCODE -ne 0 -or $linhasBase.Count -eq 0) { throw "contrato nao existe na base candidata: $($o.id) -> $($c.arquivo)" }
        $conteudoBase = $linhasBase -join "`n"
        if (-not $conteudoBase.Contains([string]$c.simbolo)) { throw "simbolo do contrato ausente na base: $($o.id) -> $($c.simbolo)" }
        if (-not $conteudoBase.Contains([string]$c.trecho)) { throw "trecho do contrato nao confere com a base: $($o.id) -> $($c.arquivo)" }
        $norm = ([string]$c.trecho) -replace '_', ''
        if ($norm -notmatch "(?<![0-9])$([regex]::Escape([string][long]$o.bytes))(?![0-9])") { throw "bytes do inventario nao aparecem no contrato da base: $($o.id)" }
        if (-not $norm.Contains([string]$o.sha256)) { throw "sha256 do inventario nao aparece no contrato da base: $($o.id)" }
        if ([string]$o.classe -eq 'onnx-hf' -and -not $norm.Contains([string]$o.revisao)) { throw "revisao do inventario nao aparece no contrato da base: $($o.id)" }
        if ([string]$o.classe -eq 'ggml-r2' -and -not $norm.Contains([string]$o.caminho)) { throw "nome ggml do inventario nao aparece no contrato da base: $($o.id)" }
    }

    # Retomada nativa: fonte ja coberta por pacote aceito. O registro e independente do recibo
    # de §1.2/§1.3 e so leva §1.1 a pendente; nao autoriza nem dispara geracao.
    $mudCobertas = @($mudInv | Where-Object { [string]$_.classe -eq 'nativo-coberto' })
    $aceiteNativoSha = $null
    if ($mudCobertas.Count -gt 0) {
        try {
            $aceiteNativoArquivo = Join-Path $rodada 'aceite-nativo.json'
            if (-not (Test-Path -LiteralPath $aceiteNativoArquivo -PathType Leaf)) { throw 'aceite nativo ausente: aceite-nativo.json; fonte sem cobertura comprovada segue preparacao nativa' }
            $aceiteNativoSha = (Get-FileHash -LiteralPath $aceiteNativoArquivo -Algorithm SHA256).Hash.ToLowerInvariant()
            $aceiteNativo = Get-Content -LiteralPath $aceiteNativoArquivo -Raw | ConvertFrom-Json -AsHashtable
            if ($null -eq $aceiteNativo) { throw 'aceite nativo invalido: JSON vazio' }
            if (-not ([string]$aceiteNativo.base).Trim() -or -not ([string]$aceiteNativo.inventarioSha256).Trim() -or -not ([string]$aceiteNativo.contratoVersao).Trim() -or $null -eq $aceiteNativo.fontes -or $null -eq $aceiteNativo.pacotes) { throw 'aceite nativo sem campos obrigatorios (base/inventarioSha256/origemEvidencia/contratoVersao/fontes/pacotes)' }
            if ([string]$aceiteNativo.base -ne $baseMain) { throw 'aceite nativo e de outra base' }
            if ([string]$aceiteNativo.inventarioSha256 -ne $inventarioSha) { throw 'aceite nativo nao corresponde ao inventario desta rodada' }
            if (-not ([string]$aceiteNativo.origemEvidencia).Trim()) { throw 'aceite nativo sem origemEvidencia da evidencia' }
            if (-not ($arquivosDaBase -contains 'app/src/main/java/br/gov/sp/pcsp/launcher/NativeDependencyManager.kt')) { throw 'retomada nativa exige NativeDependencyManager.kt alterado desde a tag publicada' }

            $contratoNativoArquivo = 'app/src/main/java/br/gov/sp/pcsp/launcher/NativeDependencyManager.kt'
            $textoContratoNativo = (@(git -C $repo show "${baseMain}:$contratoNativoArquivo") -join "`n")
            if ($LASTEXITCODE -ne 0 -or -not $textoContratoNativo.Trim()) { throw "contrato nativo ausente na base: $contratoNativoArquivo" }
            $mVersaoNativa = [regex]::Match($textoContratoNativo, 'COMPONENT_VERSION\s*=\s*"([^"]+)"')
            if (-not $mVersaoNativa.Success) { throw 'COMPONENT_VERSION ausente no contrato nativo da base' }
            $versaoContratoBase = $mVersaoNativa.Groups[1].Value
            if ([string]$aceiteNativo.contratoVersao -ne $versaoContratoBase) { throw "aceite nativo nao corresponde a versao do contrato da base ($versaoContratoBase)" }

            $abisContrato = New-Object System.Collections.Generic.List[string]
            foreach ($mAba in [regex]::Matches($textoContratoNativo, '"([A-Za-z0-9_-]+)"\s+to\s+PackageSpec\s*\(')) {
                $abiAchada = $mAba.Groups[1].Value
                if (-not $abisContrato.Contains($abiAchada)) { $abisContrato.Add($abiAchada) }
            }
            if ($abisContrato.Count -eq 0) { throw 'contrato nativo nao declara ABIs (PackageSpec) na base' }
            $objsNativosInv = @($objInv | Where-Object { [string]$_.classe -eq 'nativo-abi' })
            if ($objsNativosInv.Count -eq 0) { throw 'retomada nativa exige objetos nativo-abi no inventario (ZIPs das ABIs)' }
            $abisObjetosInv = @($objsNativosInv | ForEach-Object { [string]$_.abi })
            if (@($abisObjetosInv | Sort-Object -Unique).Count -ne $abisObjetosInv.Count) { throw 'inventario com mais de um objeto nativo-abi para a mesma ABI' }
            if (Compare-Object -ReferenceObject @($abisContrato | Sort-Object) -DifferenceObject @($abisObjetosInv | Sort-Object)) { throw 'objetos nativo-abi do inventario nao cobrem exatamente as ABIs exigidas pelo contrato da base' }
            foreach ($objNativo in $objsNativosInv) {
                if (-not $textoContratoNativo.Contains("$($objNativo.origem)/$($objNativo.caminho)")) { throw "url do objeto nativo-abi nao aparece no contrato da base: $($objNativo.id)" }
            }

            $pacotesAceite = @($aceiteNativo.pacotes | Where-Object { $null -ne $_ })
            $abisVistasAceite = @{}
            foreach ($pacoteAceite in $pacotesAceite) {
                $abiAceite = [string]$pacoteAceite.abi
                if (-not $abiAceite.Trim() -or $abisVistasAceite.ContainsKey($abiAceite)) { throw "aceite nativo com ABI vazia ou duplicada: $abiAceite" }
                $abisVistasAceite[$abiAceite] = $true
                $objsDaAbi = @($objsNativosInv | Where-Object { [string]$_.abi -eq $abiAceite })
                if ($objsDaAbi.Count -ne 1) { throw "aceite nativo cita ABI nao exigida pelo inventario/contrato: $abiAceite" }
                $objDaAbi = $objsDaAbi[0]
                if ([string]$pacoteAceite.url -ne "$($objDaAbi.origem)/$($objDaAbi.caminho)") { throw "URL do ZIP do aceite nativo diverge do contrato para $abiAceite" }
                if ($null -eq $pacoteAceite.bytes -or $pacoteAceite.bytes -is [string] -or -not ($pacoteAceite.bytes -is [long] -or $pacoteAceite.bytes -is [int]) -or [long]$pacoteAceite.bytes -ne [long]$objDaAbi.bytes) { throw "bytes do ZIP do aceite nativo divergem do contrato para $abiAceite" }
                if ([string]$pacoteAceite.sha256 -ne [string]$objDaAbi.sha256) { throw "sha256 do ZIP do aceite nativo diverge do contrato para $abiAceite" }
            }
            foreach ($abiExigida in $abisContrato) { if (-not $abisVistasAceite.ContainsKey($abiExigida)) { throw "aceite nativo sem ZIP da ABI exigida: $abiExigida" } }

            $fontesAceite = @($aceiteNativo.fontes | Where-Object { $null -ne $_ })
            $chavesFontesAceite = @($fontesAceite | ForEach-Object { [string]$_.caminho })
            $caminhosCobertos = @($mudCobertas | ForEach-Object { [string]$_.caminho } | Sort-Object)
            if ($chavesFontesAceite.Count -ne $caminhosCobertos.Count -or (Compare-Object -ReferenceObject @($chavesFontesAceite | Sort-Object -Unique) -DifferenceObject $caminhosCobertos)) { throw 'aceite nativo nao cobre exatamente as mudancas nativo-coberto do inventario' }
            if (@($chavesFontesAceite | Sort-Object -Unique).Count -ne $chavesFontesAceite.Count) { throw 'aceite nativo com fonte duplicada' }
            foreach ($fonteAceite in $fontesAceite) {
                $caminhoFonte = [string]$fonteAceite.caminho
                $linhasFonte = @(git -C $repo show "${baseMain}:$caminhoFonte")
                if ($LASTEXITCODE -ne 0 -or $linhasFonte.Count -eq 0) { throw "fonte coberta nao existe na base candidata: $caminhoFonte" }
                $textoFonte = $linhasFonte -join "`n"
                if (-not $textoFonte) { throw "fonte coberta vazia na base candidata: $caminhoFonte" }
                $shaFonte = [System.Security.Cryptography.SHA256]::Create()
                try { $hashFonte = $shaFonte.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($textoFonte)) } finally { $shaFonte.Dispose() }
                $shaFonteCalc = [System.BitConverter]::ToString($hashFonte).Replace('-', '').ToLowerInvariant()
                if ([string]$fonteAceite.sha256 -notmatch '^[0-9a-f]{64}$' -or [string]$fonteAceite.sha256 -ne $shaFonteCalc) { throw "conteudo da fonte coberta diverge do aceite nativo: $caminhoFonte" }
            }
        } catch {
            $estado.pacotes.preparacaoNativa = $true
            throw
        }
    }
} catch {
    $estado.pacotes.classificacao = 'revisar'
    $estado.pacotes.provaOk = $false
    $estado.pacotes.motivo = [string]$_.Exception.Message
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    throw
}

if (@($inventario.mudancas | Where-Object { [string]$_.classe -eq 'preparacao-nativa' }).Count -gt 0) {
    $estado.pacotes.classificacao = 'revisar'
    $estado.pacotes.preparacaoNativa = $true
    $estado.pacotes.provaOk = $false
    $estado.pacotes.motivo = 'preparacao nativa necessaria: §3.1 somente com autorizacao explicita e separada; o §2.1 permanece bloqueado'
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    throw 'preparacao nativa necessaria (classificacao=revisar, preparacaoNativa=true): §2.1 bloqueado; §3.1 so com autorizacao explicita e separada'
}
if (@($inventario.mudancas | Where-Object { [string]$_.classe -eq 'revisar' }).Count -gt 0) {
    $estado.pacotes.classificacao = 'revisar'
    $estado.pacotes.preparacaoNativa = $false
    $estado.pacotes.provaOk = $false
    $estado.pacotes.motivo = 'mudanca sem impacto delimitado: parar para revisao humana; nao aceitar pacote generico'
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    throw 'revisao humana necessaria (classificacao=revisar): impacto nao delimitado; §2.1 bloqueado'
}

$estado.pacotes.classificacao = 'pendente'
$estado.pacotes.provaOk = $false
$estado.pacotes.objetos = @($inventario.objetos | ForEach-Object { [string]$_.id })
$estado.pacotes.inventarioSha256 = $inventarioSha
$estado.pacotes.motivo = 'aguardando prova remota (§1.2) e validacao (§1.3)'
if ($mudCobertas.Count -gt 0) {
    $estado.pacotes.retomadaNativa = $true
    $estado.pacotes.aceiteNativoSha256 = $aceiteNativoSha
}
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"PACOTES PENDENTES: $($estado.pacotes.objetos.Count) objeto(s) esperado(s) de $versaoAnterior..$baseMain; colete a prova (§1.2) e valide (§1.3); §2.1 bloqueado ate o aceite"
```

- Resultado: `sem-mudanca` (final; §2.1 liberado sem prova/download), `pendente` (só §1.2 e depois §1.3 liberam o §2.1) ou `revisar` (`motivo` registrado; bloqueia). O bloco sobrescreve `$estado.pacotes` **antes** de qualquer consulta e grava `pendente` já no início: uma falha posterior nunca preserva um aceite antigo. Também remove `autorizacaoNativa`: nova detecção exige autorização nativa nova, dada à parte. `preparacaoNativa=true` só sai de `preparacao-nativa` ou de cobertura `nativo-coberto` não comprovada; nunca de classe de dado. `nativo-coberto` válido grava `pendente` com `retomadaNativa=true` e `aceiteNativoSha256` (sem `preparacaoNativa`, sem autorizar geração); §§1.2–1.3 continuam obrigatórios.

### 1.2 Coleta da prova remota (somente com `classificacao = pendente`)

Com `$estado.pacotes.classificacao = 'pendente'`, **antes do bump**, colete a prova de **cada objeto do inventário** e grave `$rodada\pacotes-externos-provados.json` (`ok = true` só depois de tudo medido):

1. **Tamanho remoto:** faça `HEAD` (ou `GET` com `Content-Length`) na URL exata do objeto e compare com os `bytes` do inventário. Sem `Content-Length` legível = prova ausente: pare. Para `onnx-hf` a URL é `origem/resolve/revisao/caminho` (revisão fixada; `main` ou outra revisão não é prova). Para `ggml-r2`, `npu-qairt` e `nativo-abi` é `origem/caminho`.
2. **Download e SHA-256:** baixe para um arquivo NOVO dentro de `$rodada` (ex.: `prova-artefatos\...`), calcule o SHA-256 e o tamanho do arquivo baixado e compare com `bytes`/`sha256` do inventário. Use User-Agent de navegador no R2, conforme o pitfall. Diferente = pare; não grave `ok=true`.
3. **Prova do conteúdo:** para **arquivo avulso** (`ggml-r2`, `onnx-hf`), o artefato é o próprio arquivo externo: `manifesto.ok=true` e `manifesto.arquivos` com **exatamente um** registro `{ nome = caminho, bytes, sha256 }` igual ao arquivo baixado. Para **ZIP** (`npu-qairt`, `nativo-abi`), abra o ZIP real, leia o `manifest.json` de dentro dele e confira **cada membro** contra o manifesto: existência, tamanho descompactado e SHA-256 do membro. Arquivo no ZIP fora do manifesto (exceto o próprio `manifest.json`) ou membro listado ausente/divergente = pare. `manifesto.arquivos` do recibo copia essas entradas (`nome`, `bytes`, `sha256`, normalizando `path`/`size` para `nome`/`bytes` quando o manifesto usar `files`); **nunca** compare o SHA-256 de um membro com o SHA-256 do ZIP — o do ZIP vale só para o arquivo `.zip` inteiro contra o contrato.
4. **Recibo:** cada pacote/arquivo provado tem `classe`, `origem`, `caminho` e (quando couber) `revisao`/`abi` exatamente como no inventário, mais `url`, `bytes`, `sha256`, `arquivo` (caminho local do download; relativo é resolvido em `$rodada` ou use absoluto) e `manifesto`. Um único objeto esperado = um único registro; não junte vários arquivos avulsos num pacote, não repita objetos e não inclua objeto fora do inventário.

Forma mínima do recibo (placeholders entre `< >`):

```json
{
  "ok": true,
  "base": "<$baseMain>",
  "releaseAnterior": "<$commitAnterior>",
  "pacotes": [
    { "classe": "ggml-r2", "origem": "https://.../models/whisper", "caminho": "<arquivo>.bin",
      "url": "https://.../models/whisper/<arquivo>.bin", "bytes": 1234, "sha256": "<64 hex do arquivo>",
      "arquivo": "prova-artefatos/<arquivo>.bin",
      "manifesto": { "ok": true, "arquivos": [ { "nome": "<arquivo>.bin", "bytes": 1234, "sha256": "<64 hex do arquivo>" } ] } },
    { "classe": "onnx-hf", "origem": "https://huggingface.co/onnx-community/<repo>", "revisao": "<40 hex>",
      "caminho": "onnx/<arquivo>.onnx", "url": "https://huggingface.co/onnx-community/<repo>/resolve/<40 hex>/onnx/<arquivo>.onnx",
      "bytes": 1234, "sha256": "<64 hex do arquivo>", "arquivo": "prova-artefatos/<arquivo>.onnx",
      "manifesto": { "ok": true, "arquivos": [ { "nome": "onnx/<arquivo>.onnx", "bytes": 1234, "sha256": "<64 hex do arquivo>" } ] } },
    { "classe": "nativo-abi", "origem": "https://...r2.dev", "abi": "arm64-v8a", "caminho": "<pacote>-arm64-v8a.zip",
      "url": "https://...r2.dev/<pacote>-arm64-v8a.zip", "bytes": 1234, "sha256": "<64 hex do ZIP>",
      "arquivo": "prova-artefatos/<pacote>-arm64-v8a.zip",
      "manifesto": { "ok": true, "arquivos": [ { "nome": "lib/<membro>.so", "bytes": 10, "sha256": "<64 hex do membro>" } ] } }
  ]
}
```

`npu-qairt` usa a mesma forma de ZIP de `nativo-abi`, sem `abi`. O **§1.3 só valida o recibo e o artefato local**; ele não acessa a rede. HEAD/GET, download, leitura do `manifest.json` real e conferência dos membros são a verificação remota desta etapa e precisam ter sido feitos de verdade; validar o recibo não substitui isso. Sem prova real (objeto ainda não publicado/aceito, contrato divergente ou dúvida de impacto), não grave `ok=true`: pare; se for pacote nativo novo, só o §3.1 com autorização explícita e separada.

### 1.3 Validação do recibo e aceite (somente com `classificacao = pendente`, `aceita` ou `falha`)

O bloco a seguir recarrega o estado, grava imediatamente `falha` (invalida qualquer aceite anterior) e só grava `aceita` + `provaOk=true` se **tudo** conferir: base/tag do recibo; ao menos um pacote; cobertura exata por identidade contra o inventário (falta, duplicata e objeto alheio são recusados); URL/revisão, bytes e SHA-256 do arquivo; arquivo local real; e, para ZIP, o `manifest.json` real e cada membro (tamanho descompactado e SHA-256), sem comparar hash de membro com o do ZIP. O inventário precisa ser o mesmo do §1.1 (o estado guarda o SHA-256 dele). Falha em qualquer ponto = `falha` persistido, sem aceite.

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $baseMain = $estado.baseMain
if (-not $estado.pacotes -or $estado.pacotes.base -ne $baseMain) { throw '§1.3: estado sem deteccao do §1.1 para esta base' }
$classificacaoAtual = [string]$estado.pacotes.classificacao
if ($classificacaoAtual -notin @('pendente', 'aceita', 'falha')) { throw "§1.3: classificacao $classificacaoAtual nao admite validacao de prova (rode o §1.1)" }

# Toda tentativa comeca invalidada: um aceite anterior nao sobrevive a esta execucao.
$estado.pacotes.classificacao = 'falha'
$estado.pacotes.provaOk = $false
$estado.pacotes.motivo = 'validacao da prova em andamento'
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
$classesDados = @('ggml-r2', 'onnx-hf', 'npu-qairt', 'nativo-abi')

function Get-ChaveEsperada {
    param($o)
    if ($null -eq $o) { throw 'objeto nulo' }
    $cls = [string]$o.classe
    if ($cls -notin $classesDados) { throw "classe invalida: $cls" }
    if (-not ([string]$o.origem).Trim() -or -not ([string]$o.caminho).Trim()) { throw "origem/caminho ausente na classe $cls" }
    $rev = if ($cls -eq 'onnx-hf') { [string]$o.revisao } else { '' }
    if ($cls -eq 'onnx-hf' -and $rev -notmatch '^[0-9a-f]{40}$') { throw "revisao invalida em onnx-hf: $($o.caminho)" }
    $abi = if ($cls -eq 'nativo-abi') { [string]$o.abi } else { '' }
    if ($cls -eq 'nativo-abi' -and -not $abi.Trim()) { throw "abi ausente em nativo-abi: $($o.caminho)" }
    return (@($cls, [string]$o.origem, [string]$o.caminho, $rev, $abi) -join '|')
}
function Test-InteiroPositivo {
    param($v)
    return ($null -ne $v -and -not ($v -is [string]) -and ($v -is [long] -or $v -is [int]) -and [long]$v -gt 0)
}
function Get-MembroSha256 {
    param($entrada)
    $fluxo = $entrada.Open()
    try {
        $sha = [System.Security.Cryptography.SHA256]::Create()
        try { $hash = $sha.ComputeHash($fluxo) } finally { $sha.Dispose() }
        return ([System.BitConverter]::ToString($hash).Replace('-', '').ToLowerInvariant())
    } finally { $fluxo.Dispose() }
}

try {
    $inventarioArquivo = Join-Path $rodada 'inventario-esperado.json'
    $provaArquivo = Join-Path $rodada 'pacotes-externos-provados.json'
    if (-not (Test-Path -LiteralPath $inventarioArquivo -PathType Leaf)) { throw "inventario esperado ausente: $inventarioArquivo" }
    if (-not (Test-Path -LiteralPath $provaArquivo -PathType Leaf)) { throw "prova ausente: $provaArquivo" }
    $inventarioSha = (Get-FileHash -LiteralPath $inventarioArquivo -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($estado.pacotes.inventarioSha256 -ne $inventarioSha) { throw 'inventario mudou depois do §1.1; refaca a deteccao/classificacao' }
    if ($estado.pacotes.retomadaNativa -eq $true) {
        $aceiteRetomadaArquivo = Join-Path $rodada 'aceite-nativo.json'
        if (-not (Test-Path -LiteralPath $aceiteRetomadaArquivo -PathType Leaf)) { throw 'aceite nativo da retomada ausente depois do §1.1; refaca a deteccao' }
        $aceiteRetomadaSha = (Get-FileHash -LiteralPath $aceiteRetomadaArquivo -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($aceiteRetomadaSha -ne [string]$estado.pacotes.aceiteNativoSha256) { throw 'aceite nativo da retomada mudou depois do §1.1; refaca a deteccao' }
    }
    $inventario = Get-Content -LiteralPath $inventarioArquivo -Raw | ConvertFrom-Json -AsHashtable
    if ($inventario.base -ne $baseMain -or $inventario.releaseAnterior -ne $estado.pacotes.commitAnterior) { throw 'inventario nao corresponde a base/tag anteriores' }
    $objetosInv = @($inventario.objetos | Where-Object { $null -ne $_ })
    if ($objetosInv.Count -eq 0) { throw 'inventario sem objetos esperados' }
    $prova = Get-Content -LiteralPath $provaArquivo -Raw | ConvertFrom-Json -AsHashtable
    if ($null -eq $prova -or $prova.ok -ne $true) { throw 'prova nao declara ok=true (nao concluida)' }
    if ($prova.base -ne $baseMain -or $prova.releaseAnterior -ne $estado.pacotes.commitAnterior) { throw 'prova nao corresponde a base/tag anteriores' }
    $pacotesProva = @($prova.pacotes | Where-Object { $null -ne $_ })
    if ($pacotesProva.Count -eq 0) { throw 'prova vazia: nenhum pacote/arquivo provado' }

    $esperados = @{}
    foreach ($o in $objetosInv) {
        $k = Get-ChaveEsperada $o
        if ($esperados.ContainsKey($k)) { throw "objeto esperado duplicado: $k" }
        if (-not (Test-InteiroPositivo $o.bytes)) { throw "bytes invalidos no inventario: $($o.id)" }
        if ([string]$o.sha256 -notmatch '^[0-9a-f]{64}$') { throw "sha256 invalido no inventario: $($o.id)" }
        $esperados[$k] = $o
    }
    $vistos = @{}
    foreach ($p in $pacotesProva) {
        $k = Get-ChaveEsperada $p
        if ($vistos.ContainsKey($k)) { throw "duplicata na prova: $k" }
        if (-not $esperados.ContainsKey($k)) { throw "objeto alheio na prova (nao esperado pelo inventario): $k" }
        $vistos[$k] = $p
    }
    foreach ($k in @($esperados.Keys | Sort-Object)) {
        if (-not $vistos.ContainsKey($k)) { throw "objeto esperado sem prova (faltante): $k" }
    }
    if ($pacotesProva.Count -ne $esperados.Count) { throw 'cobertura da prova difere do inventario' }

    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    foreach ($k in @($esperados.Keys | Sort-Object)) {
        $o = $esperados[$k]; $p = $vistos[$k]
        $classe = [string]$o.classe
        if ($classe -eq 'onnx-hf') { $urlEsperada = "$($o.origem)/resolve/$($o.revisao)/$($o.caminho)" }
        else { $urlEsperada = "$($o.origem)/$($o.caminho)" }
        if ([string]$p.url -ne $urlEsperada) { throw "url divergente para $k : $($p.url)" }
        if (-not (Test-InteiroPositivo $p.bytes) -or [long]$p.bytes -ne [long]$o.bytes) { throw "bytes divergentes para $k" }
        if ([string]$p.sha256 -ne [string]$o.sha256) { throw "sha256 divergente para $k" }

        $arquivoLocal = [string]$p.arquivo
        if (-not $arquivoLocal) { throw "prova sem arquivo local para $k" }
        if (-not [System.IO.Path]::IsPathRooted($arquivoLocal)) { $arquivoLocal = Join-Path $rodada $arquivoLocal }
        if (-not (Test-Path -LiteralPath $arquivoLocal -PathType Leaf)) { throw "arquivo provado ausente no disco: $k -> $arquivoLocal" }
        $tamanhoReal = (Get-Item -LiteralPath $arquivoLocal).Length
        if ($tamanhoReal -ne [long]$o.bytes) { throw "tamanho do arquivo provado difere do contrato: $k" }
        $shaReal = (Get-FileHash -LiteralPath $arquivoLocal -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($shaReal -ne [string]$o.sha256) { throw "sha256 do arquivo provado difere do contrato: $k" }

        if (-not $p.manifesto -or $p.manifesto.ok -ne $true) { throw "manifesto nao conferido: $k" }
        $arqMan = @($p.manifesto.arquivos | Where-Object { $null -ne $_ })
        if ($arqMan.Count -eq 0) { throw "manifesto sem arquivos conferidos: $k" }

        if ($classe -in @('ggml-r2', 'onnx-hf')) {
            if ($arqMan.Count -ne 1) { throw "arquivo avulso exige exatamente um registro de manifesto: $k" }
            $um = $arqMan[0]
            if ([string]$um.nome -ne [string]$o.caminho) { throw "registro do arquivo avulso nao identifica o arquivo externo: $k" }
            if (-not (Test-InteiroPositivo $um.bytes) -or [long]$um.bytes -ne [long]$o.bytes -or [string]$um.sha256 -ne [string]$o.sha256) { throw "registro do arquivo avulso diverge do arquivo externo: $k" }
            continue
        }

        # ZIP: o hash do ZIP e o do contrato; os membros sao conferidos contra o manifest.json REAL do ZIP.
        try { $zip = [System.IO.Compression.ZipFile]::OpenRead($arquivoLocal) }
        catch { throw "arquivo provado nao e ZIP valido: $k" }
        try {
            $mapaZ = @{}
            foreach ($e in @($zip.Entries)) {
                $nomeZ = $e.FullName -replace '\\', '/'
                if ($mapaZ.ContainsKey($nomeZ)) { throw "entrada duplicada no ZIP: $k -> $nomeZ" }
                $mapaZ[$nomeZ] = $e
            }
            if (-not $mapaZ.ContainsKey('manifest.json')) { throw "ZIP sem manifest.json: $k" }
            $leitor = New-Object System.IO.StreamReader($mapaZ['manifest.json'].Open())
            try { $txtMan = $leitor.ReadToEnd() } finally { $leitor.Dispose() }
            $manReal = $txtMan | ConvertFrom-Json -AsHashtable
            $itensReais = New-Object System.Collections.Generic.List[object]
            if ($null -ne $manReal.files) {
                foreach ($a in @($manReal.files)) { $itensReais.Add([ordered]@{ nome = [string]$a.path; bytes = $a.size; sha256 = [string]$a.sha256 }) }
            } elseif ($null -ne $manReal.arquivos) {
                foreach ($a in @($manReal.arquivos)) { $itensReais.Add([ordered]@{ nome = [string]$a.nome; bytes = $a.bytes; sha256 = [string]$a.sha256 }) }
            } else { throw "manifest.json sem files/arquivos: $k" }
            if ($itensReais.Count -eq 0) { throw "manifest.json sem membros: $k" }
            $nomesMan = @{}
            foreach ($a in $itensReais) {
                $nm = ([string]$a.nome) -replace '\\', '/'
                if (-not $nm -or $nomesMan.ContainsKey($nm)) { throw "membro invalido/duplicado no manifesto real: $k -> $nm" }
                if (-not (Test-InteiroPositivo $a.bytes) -or [string]$a.sha256 -notmatch '^[0-9a-f]{64}$') { throw "membro incompleto no manifesto real: $k -> $nm" }
                $nomesMan[$nm] = $a
                if (-not $mapaZ.ContainsKey($nm)) { throw "membro do manifesto ausente no ZIP: $k -> $nm" }
                $zEntry = $mapaZ[$nm]
                if ([long]$zEntry.Length -ne [long]$a.bytes) { throw "tamanho de membro diverge do manifesto real: $k -> $nm" }
                $shaMem = Get-MembroSha256 $zEntry
                if ($shaMem -ne [string]$a.sha256) { throw "sha256 de membro diverge do manifesto real: $k -> $nm" }
            }
            foreach ($nomeZ in $mapaZ.Keys) {
                if ($nomeZ -eq 'manifest.json') { continue }
                if (-not $nomesMan.ContainsKey($nomeZ)) { throw "arquivo no ZIP fora do manifesto real: $k -> $nomeZ" }
            }
            if ($arqMan.Count -ne $itensReais.Count) { throw "manifesto.arquivos do recibo nao tem a mesma quantidade do manifesto real: $k" }
            $nomesRec = @{}
            foreach ($r in $arqMan) {
                $nr = ([string]$r.nome) -replace '\\', '/'
                if ($nomesRec.ContainsKey($nr)) { throw "arquivo duplicado em manifesto.arquivos: $k -> $nr" }
                if (-not $nomesMan.ContainsKey($nr)) { throw "manifesto.arquivos lista membro alheio: $k -> $nr" }
                $real = $nomesMan[$nr]
                if (-not (Test-InteiroPositivo $r.bytes) -or [long]$r.bytes -ne [long]$real.bytes -or [string]$r.sha256 -ne [string]$real.sha256) { throw "manifesto.arquivos diverge do manifesto real: $k -> $nr" }
                $nomesRec[$nr] = $true
            }
        } finally { $zip.Dispose() }
    }

    $estado.pacotes.classificacao = 'aceita'
    $estado.pacotes.provaOk = $true
    $estado.pacotes.provaSha256 = (Get-FileHash -LiteralPath $provaArquivo -Algorithm SHA256).Hash.ToLowerInvariant()
    $estado.pacotes.motivo = ''
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    "PACOTES ACEITOS: $($esperados.Count) objeto(s) esperado(s) coberto(s) por prova exata da base; §2.1 liberado"
} catch {
    $estado.pacotes.classificacao = 'falha'
    $estado.pacotes.provaOk = $false
    $estado.pacotes.motivo = [string]$_.Exception.Message
    $estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
    throw
}
```

> **Escopo da prova:** `classificacao = 'aceita'` atesta que o recibo e o artefato baixado correspondem exatamente ao inventário esperado conferido na base. Ela não repete a verificação remota (feita no §1.2), não autoriza release e não substitui os controles de aceite do APK (§§5–6). Se o inventário ou o contrato mudou, `§1.3` recusa e é preciso refazer a partir do §1.1. O `aceite-nativo.json` da retomada só leva o §1.1 a `pendente`; não substitui esta prova nem libera o §2.1.

## 2. Bump da versão (3 lugares, SEMPRE juntos) — na worktree de preparação

### 2.1 Calcular a versão do dia e registrar no estado

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain; $notas = $estado.notas
if (-not $estado.pacotes -or -not $estado.pacotes.classificacao) { throw '§2.1: classificacao de pacotes ausente; rode o §1 antes do bump' }
if ($estado.pacotes.base -ne $baseMain) { throw "§2.1: classificacao de pacotes e de outra base ($($estado.pacotes.base) <> $baseMain); rode o §1" }
$classePacotes = [string]$estado.pacotes.classificacao
if ($classePacotes -notin @('sem-mudanca', 'aceita')) { throw "§2.1: classificacao de pacotes nao permite bump ($classePacotes); pendente/falha/revisar bloqueiam" }
if ($classePacotes -eq 'aceita' -and $estado.pacotes.provaOk -ne $true) { throw '§2.1: aceite de prova sem provaOk=true' }
if ($classePacotes -eq 'sem-mudanca' -and $estado.pacotes.provaOk -eq $true) { throw '§2.1: estado incoerente: sem-mudanca com provaOk=true' }
$headBump = (git -C $prep rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou antes do bump' }
if ($headBump -ne $baseMain) { throw 'preparacao nao esta na base' }
$statusBump = @(git -C $prep status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status falhou antes do bump' }
if ($statusBump.Count -ne 0) { throw 'preparacao suja antes do bump' }
if ($estado.versao) { throw "bump ja registrado em estado.versao=$($estado.versao); pare" }

$dia = Get-Date -Format 'yyyyMMdd'
$tags = @(gh release list --repo spigknot/SIG-Android --limit 100 --json tagName --jq '.[].tagName')
if ($LASTEXITCODE -ne 0) { throw 'gh release list falhou' }
$n = 1
while ($tags -contains ('{0}_{1:000}' -f $dia, $n)) { $n++ }
$versao = '{0}_{1:000}' -f $dia, $n

$estado.versao = $versao
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"VERSAO A CRIAR: $versao (tags de release conferidas: $($tags.Count))"
```

Se o dia local virar antes do commit da versão, recalcule `$dia`/`$versao` e refaça o bump.

### 2.2 Editar os três campos (na worktree de preparação) e conferir

Edite **somente** estes três campos, agora que a worktree de preparação já existe e está em `$baseMain`:

| Onde | Campo | Como |
|---|---|---|
| `app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt` | `APP_VERSION` | `const val APP_VERSION = "<$versao>"` — igual ao `$versao` calculado |
| `app/build.gradle` | `versionCode` | valor da base **+ 1** |
| `app/build.gradle` | `versionName` | último componente da base **+ 1** (ex.: `"1.522"` → `"1.523"`) |

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain; $versao = $estado.versao
Set-Location -LiteralPath $prep
if (-not $versao) { throw 'estado sem versao; rode o calculo da versao antes' }

$appVersionFile = Join-Path $prep 'app\src\main\java\br\gov\sp\pcsp\launcher\AppUpdateChecker.kt'
$gradleFile = Join-Path $prep 'app\build.gradle'
$textoApp = Get-Content -LiteralPath $appVersionFile -Raw
if ($textoApp -notmatch 'const val APP_VERSION = "([^"]+)"') { throw 'APP_VERSION nao encontrado' }
$appVersion = $Matches[1]
$textoGradle = Get-Content -LiteralPath $gradleFile -Raw
if ($textoGradle -notmatch '(?m)^\s*versionCode\s+(\d+)\s*$') { throw 'versionCode nao encontrado' }
$versionCodeNovo = [int]$Matches[1]
if ($textoGradle -notmatch '(?m)^\s*versionName\s+"([^"]+)"\s*$') { throw 'versionName nao encontrado' }
$versionNameNovo = $Matches[1]
if ($appVersion -ne $versao) { throw "APP_VERSION=$appVersion difere de $versao" }

$textoBase = (git show "${baseMain}:app/build.gradle" | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'git show da base falhou' }
if ($textoBase -notmatch '(?m)^\s*versionCode\s+(\d+)\s*$') { throw 'versionCode base nao encontrado' }
$versionCodeBase = [int]$Matches[1]
if ($textoBase -notmatch '(?m)^\s*versionName\s+"([^"]+)"\s*$') { throw 'versionName base nao encontrado' }
$versionNameBase = $Matches[1]
$partes = $versionNameBase.Split('.')
$partes[-1] = [string]([int]$partes[-1] + 1)
$versionNameEsperado = $partes -join '.'
if ($versionCodeNovo -ne $versionCodeBase + 1) { throw "versionCode $versionCodeNovo deveria ser $($versionCodeBase + 1)" }
if ($versionNameNovo -ne $versionNameEsperado) { throw "versionName $versionNameNovo deveria ser $versionNameEsperado" }

$esperados = @('app/build.gradle', 'app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt')
$alterados = @(git diff --name-only $baseMain -- | Sort-Object)
if ($LASTEXITCODE -ne 0) { throw 'git diff falhou' }
if (Compare-Object -ReferenceObject ($esperados | Sort-Object) -DifferenceObject $alterados) { throw "diff fora dos dois arquivos: $($alterados -join ', ')" }
$statusBump2 = @(git status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status falhou depois do bump' }
if ($statusBump2.Count -ne 2) { throw 'a preparacao tem alteracoes alem dos dois arquivos do bump; pare' }

$estado.versionCode = $versionCodeNovo
$estado.versionName = $versionNameNovo
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"BUMP OK: $versao | versionCode $versionCodeNovo | versionName $versionNameNovo"
```

## 3. Gate na worktree de preparação (o APK daqui é só de verificação)

Antes do gate, **revisão semântica do mapa**: este fluxo altera recurso (tela, ferramenta, contrato ou dono de regra)? Então a linha da rota afetada em `MODULE-MAP.md#rotas-por-tarefa` precisa apontar para o arquivo e a prova ainda válidos. Se mudou, atualize a linha e rode os verificadores. `check-code-map.ps1 -Sync` é o único comando que escreve no `AGENTS.md` (só o bloco entre `code-map:begin`/`code-map:end`, ≤ 900 caracteres) e é idempotente; o gate nunca autoedita o mapa. Falha de rota ou drift do espelho bloqueia o commit: corrija a origem, nunca o espelho à mão. Se a mudança afetar instruções ou busca, o `check-context-budget.ps1` também precisa sair 0 (limite `AGENTS.md` ≤ 5.000 bytes e cobertura do `.ignore`).

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain; $versao = $estado.versao
Set-Location -LiteralPath $prep
if (-not $versao) { throw 'estado sem versao; conclua o bump antes' }

& pwsh -NoProfile -File (Join-Path $prep 'scripts\check-code-map.ps1') -Quiet
if ($LASTEXITCODE -ne 0) { throw 'check-code-map falhou' }
& pwsh -NoProfile -File (Join-Path $prep 'scripts\check-module-map.ps1') -Quiet
if ($LASTEXITCODE -ne 0) { throw 'check-module-map falhou' }
& pwsh -NoProfile -File (Join-Path $prep 'scripts\check-context-budget.ps1') -Quiet
if ($LASTEXITCODE -ne 0) { throw 'check-context-budget falhou' }

# Gate completo NA WORKTREE DE PREPARACAO. O APK gerado aqui e so de verificacao:
# NAO e copiado para O:\, NAO vai para o emulador e NAO e publicado.
& (Join-Path $prep 'gradlew.bat') :app:testDebugUnitTest --rerun :app:lintDebug --rerun :app:assembleDebug --rerun --console=plain
if ($LASTEXITCODE -ne 0) { throw "gate falhou (rc=$LASTEXITCODE). Pare e leia a saida." }

$alteracoes = @(git status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status falhou depois do gate' }
if ($alteracoes.Count -ne 2) { throw "apos o gate, esperados so os dois arquivos do bump: $($alteracoes -join ' | ')" }
'GATE OK na preparacao: BUILD SUCCESSFUL, rc=0; APK daqui NAO sera publicado'
```

- **Critério de sucesso**: `BUILD SUCCESSFUL` no final e código de saída 0. NÃO é sucesso se houver qualquer `FAIL`/`e:` (erro de compilação Kotlin aparece como `e: file:///...kt:NNN`).
- ⚠️ **Nunca encadear** `cp`/`commit` com um pipeline que engole o exit code (`... | grep | head` retorna 0 mesmo com build quebrado). O bloco usa `$LASTEXITCODE` + `throw`; confira a saída antes de prosseguir.
- O APK gerado em `$prep\app\build\outputs\apk\debug\app-debug.apk` é **apenas** da verificação do gate. O APK que será testado e publicado é outro: o do build limpo do §5, em outra worktree.
- Este fluxo é de release somente do APK. A geração e a aceitação dos ZIPs nativos ficam no fluxo nativo próprio (§3.1); só há encaminhamento quando o §1.1 registrar `preparacaoNativa = true` (fonte/script de build nativo) e houver autorização explícita e separada. As classes de dados (ggml/ONNX/NPU/QAIRT/pacote nativo já publicado) seguem a prova do §1.2/§1.3 e não geram nativo.

### 3.1 Mudança nativa: fluxo próprio, fora do PR somente de versão (regras preservadas)

A geração/aceitação de pacote nativo é preparação **separada** e não faz parte do PR somente de versão. O §3.1 só se aplica quando o §1.1 registrou `classificacao = 'revisar'` e `preparacaoNativa = true` (mudança em fonte/script de build nativo que exige pacote novo) **e** existe autorização explícita e separada do dono para preparar nativos nesta rodada: grave `$estado.autorizacaoNativa = $true` somente nesse caso (nunca a derive do aceite de prova nem de `ggml-r2`, `onnx-hf`, `npu-qairt` ou `nativo-abi`). O §1.1 remove essa chave a cada nova detecção; a autorização vale só para a base/rodada em que foi dada. Sem essa autorização, pare o roteiro de versão e informe. Com o pacote novo aceito e o contrato na base, a classificação é refeita do §1.1 como `nativo-coberto` + `aceite-nativo.json` (ver §1.1): isso zera `preparacaoNativa` e não recria a autorização; a prova remota do §1.2/§1.3 continua obrigatória antes do bump. Este roteiro não autoriza gerar nem enviar pacote por conta própria.

Quando somente o Whisper muda, preservar por conteúdo todos os demais componentes do último pacote publicado, inclusive o SKEL Hexagon da ferramenta Texto. A versão base vem do contrato vigente e a versão do pacote focal é a seguinte — **não há número fixo neste roteiro; não copie `v13→v14` de exemplo antigo**:

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep
if (-not $estado.pacotes -or $estado.pacotes.preparacaoNativa -ne $true) { throw '3.1 so com preparacao nativa registrada no 1.1 (ggml/ONNX/outros dados nao disparam geracao nativa)' }
if ($estado.pacotes.base -ne $estado.baseMain) { throw '3.1: preparacao nativa registrada para outra base' }
if ($estado.autorizacaoNativa -ne $true) { throw '3.1 exige autorizacao nativa explicita e separada para esta rodada; o fluxo de versao nao a concede' }
$ktNativo = Join-Path $prep 'app\src\main\java\br\gov\sp\pcsp\launcher\NativeDependencyManager.kt'
$versaoNativaBase = [int]([regex]::Match((Get-Content -LiteralPath $ktNativo -Raw), 'COMPONENT_VERSION\s*=\s*"(\d+)"').Groups[1].Value)
if ($versaoNativaBase -lt 1) { throw 'COMPONENT_VERSION atual nao encontrada' }
$versaoNativaNova = $versaoNativaBase + 1
Set-Location -LiteralPath $prep
& (Join-Path $prep 'gradlew.bat') :app:assembleDebug -PbuildNativeComponents=true -PsigWhisperDiag=false --console=plain
if ($LASTEXITCODE -ne 0) { throw 'build nativo da preparacao falhou' }
& (Join-Path $prep 'scripts\build-android-native-dependencies.ps1') -Version $versaoNativaNova -WhisperOnlyBaseVersion $versaoNativaBase -OutputDirectory (Join-Path $prep "native-dependencies\build\v$versaoNativaNova-candidate")
if ($LASTEXITCODE -ne 0) { throw 'geracao do pacote focal falhou' }
```

O modo focal autentica os ZIPs base pelo SHA do `NativeDependencyManager`, verifica cada arquivo do manifesto e substitui apenas `lib/libsig_whisper.so` por ABI, além do manifesto de versão. Não sobrescreve ZIP preparado nem reconstrói o llama. Atualizar `COMPONENT_VERSION`/URLs/SHA/tamanhos e o detalhamento por ABI a partir dos ZIPs finais; executar `verify-native-dependencies` para a nova versão e depois repetir o gate completo **sem** `buildNativeComponents` para o APK distribuído. Não publicar o APK intermediário que embute as bibliotecas do build nativo. Usar sempre números de versão novos e verificar que os objetos remotos ainda não existem antes do upload; conservar os pacotes publicados anteriores. Nesta auditoria (INT-18) nenhuma dessas etapas foi executada — são regras preservadas para o fluxo nativo próprio; o PR somente de versão não as contém.

## 4. Commit, branch de versão, PR, CI e avanço da `main`

### 4.1 Commit pelo hook, branch `release/<versão>`, PR e CI verde no SHA

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain; $versao = $estado.versao
Set-Location -LiteralPath $prep
if (-not $versao) { throw 'estado sem versao' }
$headAntesCommit = (git rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou antes do commit' }
if ($headAntesCommit -ne $baseMain) { throw 'preparacao nao esta na base antes do commit' }

$esperados = @('app/build.gradle', 'app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt')
$foraDoEsperado = @(git status --porcelain=v1 | Where-Object { $_ -notmatch 'app/build\.gradle$|AppUpdateChecker\.kt$' })
if ($LASTEXITCODE -ne 0) { throw 'git status falhou antes do commit' }
if ($foraDoEsperado.Count -gt 0) { throw "trabalho alheio na preparacao; pare: $($foraDoEsperado -join ' | ')" }
$modificados = @(git diff --name-only -- $esperados | Sort-Object)
if ($LASTEXITCODE -ne 0) { throw 'git diff dos arquivos do bump falhou' }
if ($modificados.Count -ne 2) { throw "os dois arquivos do bump nao estao modificados: $($modificados -join ', ')" }

git add -- app/build.gradle app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt
if ($LASTEXITCODE -ne 0) { throw 'git add falhou' }
$staged = @(git diff --cached --name-only | Sort-Object)
if ($LASTEXITCODE -ne 0) { throw 'git diff --cached falhou' }
if (Compare-Object -ReferenceObject ($esperados | Sort-Object) -DifferenceObject $staged) { throw "staged inesperado: $($staged -join ', ')" }

git commit -m "Versao $versao - <descricao curta>"
if ($LASTEXITCODE -ne 0) { throw 'git commit falhou (hook/gate); pare e leia a saida' }
$commitVersao = (git rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou' }
if ($commitVersao -eq $baseMain) { throw 'o commit da versao nao avancou sobre a base' }
$statusPosCommit = @(git status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status pos-commit falhou' }
if ($statusPosCommit.Count -ne 0) { throw 'arvore suja depois do commit; pare' }
$qtdCommits = [int](git rev-list --count "$baseMain..$commitVersao")
if ($LASTEXITCODE -ne 0 -or $qtdCommits -ne 1) { throw "esperado exatamente 1 commit novo; obtido $qtdCommits" }

git push origin "HEAD:refs/heads/release/$versao"
if ($LASTEXITCODE -ne 0) { throw 'push da branch release falhou' }

gh pr create --repo spigknot/SIG-Android --base main --head "release/$versao" --title "Versao $versao" --body "Bump dos tres campos de versao para $versao."
if ($LASTEXITCODE -ne 0) { throw 'gh pr create falhou' }

$pr = (gh pr view "release/$versao" --repo spigknot/SIG-Android --json number,url,headRefOid,state) | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'gh pr view falhou' }
if ($pr.headRefOid -ne $commitVersao) { throw "PR head $($pr.headRefOid) difere de $commitVersao" }

gh pr checks "release/$versao" --repo spigknot/SIG-Android --watch --interval 15
if ($LASTEXITCODE -ne 0) { throw 'checks do PR nao estao verdes; pare' }

$checksSaida = gh pr checks "release/$versao" --repo spigknot/SIG-Android --json name,state,link
if ($LASTEXITCODE -ne 0) { throw 'gh pr checks json falhou' }
$checks = @($checksSaida | ConvertFrom-Json)
$checkValidation = @($checks | Where-Object { $_.name -eq 'validation' }) | Select-Object -First 1
if (-not $checkValidation -or $checkValidation.state -ne 'SUCCESS') { throw 'check validation do PR nao esta SUCCESS' }
if ($checkValidation.link -notmatch 'actions/runs/(\d+)') { throw "link do check sem run id: $($checkValidation.link)" }
$prRunId = [long]$Matches[1]

$runPr = (gh run view $prRunId --repo spigknot/SIG-Android --json databaseId,headSha,status,conclusion,workflowName,url,event) | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'gh run view do PR falhou' }
if ($runPr.headSha -ne $commitVersao -or $runPr.status -ne 'completed' -or $runPr.conclusion -ne 'success' -or $runPr.workflowName -ne 'SIG validation' -or $runPr.event -ne 'pull_request') { throw 'run do PR nao confere com o commit aprovado' }

$estado.commitVersao = $commitVersao
$estado.prNumero = $pr.number
$estado.prUrl = $pr.url
$estado.prRunId = $runPr.databaseId
$estado.prRunUrl = $runPr.url
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"COMMIT/PR OK: $commitVersao | PR $($pr.number) | run PR $($runPr.databaseId) success"
```

- O PR tem **só a troca de versão**: `git diff --name-only $baseMain...$commitVersao` devolve apenas os dois arquivos do bump. Qualquer outro arquivo: pare.
- O commit é feito **pelo hook** (`core.hooksPath = .githooks`, sem `--no-verify`). Se o hook bloquear, leia a saída e pare — não contorne.
- `$commitVersao` é fixado **logo depois do commit, dentro da worktree de preparação**; é ele (não o `HEAD` de outra worktree, nem `origin/main`) que vai nas conferências, no push, na comparação com o CI e no `--target` da release.
- Espere o workflow `SIG validation` verde com `headSha == $commitVersao` e `event == pull_request`. Só siga depois de `validation` em `SUCCESS`.

### 4.2 Reconferir a base, push direto na `main` (sem força), PR integrado e CI da `main`

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain
$versao = $estado.versao; $commitVersao = $estado.commitVersao
Set-Location -LiteralPath $prep
if (-not $commitVersao) { throw 'estado sem commitVersao; conclua o PR/CI antes' }
$headVersao = (git rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou antes da main' }
if ($headVersao -ne $commitVersao) { throw 'preparacao nao esta no commit da versao' }

git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch origin main falhou' }
$mainAntes = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main falhou' }
if ($mainAntes -ne $baseMain) { throw "origin/main mudou: $mainAntes (era $baseMain). Pare; reavalie a partir da nova base." }
git -C $repo merge-base --is-ancestor $mainAntes $commitVersao
if ($LASTEXITCODE -ne 0) { throw "origin/main $mainAntes nao e ancestral de $commitVersao" }

git push origin "${commitVersao}:refs/heads/main"
if ($LASTEXITCODE -ne 0) { throw 'push direto da main falhou (sem --force); pare e registre o estado' }

git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch pos-push falhou' }
$mainSha = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main pos-push falhou' }
if ($mainSha -ne $commitVersao) { throw "origin/main=$mainSha difere do commit aprovado $commitVersao" }
$pais = @(((git -C $repo rev-list --parents -n 1 $mainSha).Trim() -split '\s+'))
if ($LASTEXITCODE -ne 0) { throw 'git rev-list --parents falhou' }
if ($pais.Count -ne 2 -or $pais[0] -ne $commitVersao -or $pais[1] -ne $baseMain) { throw "commit da versao nao e o unico commit sobre a base: $($pais -join ' ')" }

$prFinal = (gh pr view "release/$versao" --repo spigknot/SIG-Android --json number,state,url,mergeCommit,headRefOid) | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'gh pr view pos-main falhou' }
if ($prFinal.state -ne 'MERGED') { throw "PR nao esta MERGED: $($prFinal.state)" }
if ($prFinal.mergeCommit.oid -ne $commitVersao) { throw "mergeCommit $($prFinal.mergeCommit.oid) difere de $commitVersao (sem merge commit/squash)" }

$runMain = $null
$limite = (Get-Date).AddMinutes(45)
while (-not $runMain) {
    if ((Get-Date) -gt $limite) { throw 'timeout aguardando o CI de push da main' }
    $runsMain = @(gh run list --repo spigknot/SIG-Android --branch main --event push --limit 20 --json databaseId,headSha,status,conclusion,workflowName,url | ConvertFrom-Json)
    if ($LASTEXITCODE -ne 0) { throw 'gh run list da main falhou' }
    $candidato = @($runsMain | Where-Object { $_.headSha -eq $commitVersao -and $_.workflowName -eq 'SIG validation' }) | Select-Object -First 1
    if ($candidato -and $candidato.status -eq 'completed') {
        if ($candidato.conclusion -ne 'success') { throw "CI de push da main $($candidato.conclusion) em $commitVersao; pare (nao crie release)" }
        $runMain = $candidato
    } else {
        Start-Sleep -Seconds 30
    }
}

$estado.mainSha = $mainSha
$estado.mainRunId = $runMain.databaseId
$estado.mainRunUrl = $runMain.url
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"MAIN OK: $mainSha | PR $($prFinal.url) MERGED (fast-forward) | run main $($runMain.databaseId) success"
```

- **Só então avance a `main`**: depois do CI verde do PR e de reconferir que `origin/main` continua em `$baseMain` e é ancestral de `$commitVersao`, faça `git push origin "${commitVersao}:refs/heads/main"` (sem `--force`). `git push origin main` não é alternativa. Sem merge commit, sem squash, sem `gh pr merge`: o PR passa a `MERGED` por fast-forward (`mergeCommit.oid == $commitVersao`).
- Espere o **CI de push da `main`** verde no mesmo `$commitVersao`. Se estiver vermelho ou pendente, não compile o build limpo nem crie release; pare e relate.

## 5. Worktree de build limpo em `$commitVersao`, conferência do APK e única cópia `sig.apk`

A worktree de build limpo é **outra** worktree (`$build`), separada da preparação (`$prep`). Só é criada depois do CI verde da `main`, no commit exato `$commitVersao`. O APK do primeiro gate **não** é usado aqui nem sai da preparação. Desta worktree sai **uma única cópia** `sig.apk` (`$apkSig`, caminho absoluto), que será o mesmo arquivo no emulador, no GitHub e na cópia opcional para `O:\`.

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $prep = $estado.prep; $baseMain = $estado.baseMain
$versao = $estado.versao; $commitVersao = $estado.commitVersao; $mainSha = $estado.mainSha
if (-not $commitVersao -or $mainSha -ne $commitVersao) { throw 'estado sem main aprovada; conclua o §4 antes' }

$build = Join-Path $rodada 'build-limpo\arvore'
$entrega = Join-Path $rodada 'entrega'
$apkLimpo = Join-Path $build 'app\build\outputs\apk\debug\app-debug.apk'
$apkSig = Join-Path $entrega 'sig.apk'
if ($build -eq $prep) { throw 'a worktree de build limpo tem de ser outra, separada da preparacao' }
if (Test-Path -LiteralPath $build) { throw "Worktree de build limpo ja existe: $build. Pare; nao reutilize nem apague." }
if (Test-Path -LiteralPath $apkSig) { throw "sig.apk ja existe: $apkSig" }

git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch origin main falhou' }
$mainNoRemoto = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main falhou' }
if ($mainNoRemoto -ne $commitVersao) { throw 'origin/main nao esta mais no commit aprovado; pare' }
git -C $repo worktree add --detach $build $commitVersao
if ($LASTEXITCODE -ne 0) { throw 'git worktree add do build limpo falhou' }
Copy-Item -LiteralPath (Join-Path $repo 'local.properties') -Destination (Join-Path $build 'local.properties') -Force
if (-not (Select-String -LiteralPath (Join-Path $build 'local.properties') -Pattern '^sdk\.dir=' -Quiet)) { throw 'local.properties sem sdk.dir' }
Set-Location -LiteralPath $build
$headBuild = (git rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse HEAD falhou no build limpo' }
if ($headBuild -ne $commitVersao) { throw 'build limpo nao esta no commitVersao' }
$statusBuild = @(git status --porcelain=v1)
if ($LASTEXITCODE -ne 0) { throw 'git status falhou no build limpo' }
if ($statusBuild.Count -ne 0) { throw 'build limpo sujo; pare' }

& (Join-Path $build 'gradlew.bat') clean :app:assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw "build limpo falhou rc=$LASTEXITCODE" }
if (-not (Test-Path -LiteralPath $apkLimpo -PathType Leaf)) { throw "APK do build limpo ausente: $apkLimpo" }

New-Item -ItemType Directory -Path $entrega -Force | Out-Null
Copy-Item -LiteralPath $apkLimpo -Destination $apkSig
$shaLimpo = (Get-FileHash -LiteralPath $apkLimpo -Algorithm SHA256).Hash.ToLower()
$shaCandidato = (Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower()
if ($shaCandidato -ne $shaLimpo) { throw 'a copia sig.apk difere do APK do build limpo' }

$estado.build = $build; $estado.entrega = $entrega; $estado.apkSig = $apkSig; $estado.shaCandidato = $shaCandidato
$estado.auditoria = $null; $estado.aceite = $null     # novo candidato invalida auditoria/aceite anteriores
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"APK LIMPO OK: $apkSig | SHA-256 $shaCandidato | $versao"
```

Agora confira o `$apkSig`: versão e pacote (aapt), certificado (apksigner), ausência de classes de teste e presença da versão nova no DEX, e o SHA-256 já registrado em `$shaCandidato` (hash do candidato — ainda NÃO é aceite de teste). Só depois de tudo passar este bloco grava `$estado.auditoria`.

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$versao = $estado.versao; $commitVersao = $estado.commitVersao; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato
$versionCode = [string]$estado.versionCode; $versionName = [string]$estado.versionName
if (-not $commitVersao) { throw 'estado sem commitVersao' }
$estado.aceite = $null; $estado.auditoria = $null     # reauditar invalida aceite anterior
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

$aapt = 'C:\Users\Gustavo\AppData\Local\Android\Sdk\build-tools\36.0.0\aapt.exe'
$apksigner = 'C:\Users\Gustavo\AppData\Local\Android\Sdk\build-tools\36.0.0\apksigner.bat'
$certificadoEsperado = '19d6bd8f6c8aff54db060026d58011308bd3123c71603daf38dab65e90678b08'

$badging = (& $aapt dump badging $apkSig | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'aapt dump badging falhou' }
if ($badging -notmatch "package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'") { throw 'aapt: pacote/versao nao encontrados' }
$pacoteApk = $Matches[1]
if ($pacoteApk -ne 'br.gov.sp.pcsp.launcher') { throw "pacote do APK difere: $pacoteApk" }
if ($Matches[2] -ne $versionCode -or $Matches[3] -ne $versionName) { throw "versionCode/versionName do APK diferem do bump: $($Matches[2]) / $($Matches[3])" }

$certSaida = (& $apksigner verify --print-certs $apkSig 2>&1 | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify falhou' }
if ($certSaida -notmatch ([regex]::Escape($certificadoEsperado))) { throw 'certificado do APK difere do esperado' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($apkSig)
try {
    $dexEntries = @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
    if ($dexEntries.Count -lt 1) { throw 'APK sem classes*.dex' }
    $textoDex = ''
    foreach ($entrada in $dexEntries) {
        $ms = New-Object System.IO.MemoryStream
        $fluxo = $entrada.Open()
        try { $fluxo.CopyTo($ms) } finally { $fluxo.Dispose() }
        $textoDex += [System.Text.Encoding]::ASCII.GetString($ms.ToArray())
    }
} finally { $zip.Dispose() }
foreach ($marca in @('Lorg/junit/', 'Landroidx/test/')) {
    if ($textoDex.Contains($marca)) { throw "classe de teste no APK: $marca" }
}
if (-not $textoDex.Contains($versao)) { throw "APP_VERSION $versao ausente do DEX" }

$shaAgora = (Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower()
if ($shaAgora -ne $shaCandidato) { throw "sig.apk mudou desde a copia: $shaAgora <> $shaCandidato" }
$estado.auditoria = [ordered]@{ ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato; versionCode = $versionCode; versionName = $versionName }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"APK AUDITADO: $pacoteApk $versionCode $versionName | certificado OK | sem classes de teste | SHA-256 $shaCandidato"
```

- **`sig.apk` é uma cópia única**: crie só `$apkSig = ...\entrega\sig.apk` a partir de `$apkLimpo`. Não faça novas cópias para o emulador, GitHub ou `O:\` — os três usam `$apkSig`.
- Se `aapt`/`apksigner` não existirem nesse caminho, use os do `build-tools` instalado pelo SDK (mesmo executável); não troque a versão conferida nem o certificado esperado.
- Zero classes de teste: `Lorg/junit/` e `Landroidx/test/` ausentes do DEX, e a versão nova presente. Qualquer divergência: pare.
- `$estado.auditoria` é a prova de versão/pacote, assinatura e DEX; ela não substitui o aceite do emulador nem autoriza publicar.

### 5.1 Teste no emulador ANTES de publicar (upgrade por cima, preferência mantida)

**Alvo explícito e virtual:** o teste só roda no emulador Android do PC escolhido para a rodada (ex.: AVD `Pixel_9`, serial `emulator-5554`, headless com `-no-snapshot -no-boot-anim -no-audio -no-window -gpu swiftshader_indirect`). Antes de qualquer comando de teste, **selecione o serial explicitamente** (`-s $serial` em todo `adb`) e **prove que é virtual** com `adb -s $serial shell getprop ro.kernel.qemu == 1`. Nunca use `adb` sem `-s`; nunca consulte um telefone (PJA110/CPH2747 etc.) para descobrir se é emulador. Se o alvo não for emulador confirmado, pare.

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $commitVersao = $estado.commitVersao
$apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato; $mainSha = $estado.mainSha
if ($mainSha -ne $commitVersao) { throw 'a main ainda nao foi aprovada no commit da versao' }
$auditoria = $estado.auditoria
if (-not $auditoria -or -not $auditoria.ok -or $auditoria.versao -ne $versao -or $auditoria.commit -ne $commitVersao -or $auditoria.sha -ne $shaCandidato) { throw 'auditoria do APK ausente/invalida; conclua o §5 antes do teste' }
if (-not (Test-Path -LiteralPath $apkSig -PathType Leaf)) { throw "sig.apk ausente: $apkSig" }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou desde o build limpo; pare' }

$adb = 'C:\adb\adb.exe'
$serialEsperado = 'emulator-5554'         # alvo explicito esperado: SEMPRE -s $serial
$serial = $serialEsperado
$pkg = 'br.gov.sp.pcsp.launcher'
$apkAntigoDir = Join-Path $rodada 'apk-anterior'
$apkAntigo = Join-Path $apkAntigoDir 'sig.apk'

# Iniciar/reiniciar o teste INVALIDA aceite e logs de qualquer tentativa anterior.
$estado.aceite = $null; $estado.logcatAntigo = $null; $estado.logcatNovo = $null
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

$ultimas = @(gh release list --repo spigknot/SIG-Android --limit 1 --json tagName,isLatest | ConvertFrom-Json)
if ($LASTEXITCODE -ne 0 -or $ultimas.Count -ne 1 -or -not $ultimas[0].isLatest) { throw 'nao foi possivel ler a release atual (anterior)' }
$versaoAnterior = $ultimas[0].tagName
if ($versaoAnterior -eq $versao) { throw 'a versao nova ja e a Latest; pare e revise' }
if (Test-Path -LiteralPath $apkAntigoDir) { throw "pasta do APK anterior ja existe: $apkAntigoDir" }
New-Item -ItemType Directory -Path $apkAntigoDir -Force | Out-Null
gh release download $versaoAnterior --repo spigknot/SIG-Android --pattern sig.apk --dir $apkAntigoDir
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $apkAntigo -PathType Leaf)) { throw 'download do APK anterior falhou' }

# Prova de alvo virtual ANTES de qualquer comando de teste (todo adb com -s).
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo). Pare." }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu). Pare." }

$estado.serial = $serial
$estado.versaoAnterior = $versaoAnterior
$estado.apkAntigo = $apkAntigo
$estado | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"EMULADOR SELECIONADO E VIRTUAL: $serial (ro.kernel.qemu=1) | versao anterior: $versaoAnterior"
```

**Passo A — instalar o antigo do zero, abrir, alterar uma preferência e fechar:**

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'; $pkg = 'br.gov.sp.pcsp.launcher'; $apkAntigo = $estado.apkAntigo
$serialEsperado = 'emulator-5554'
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }

$estado.aceite = $null; $estado.logcatAntigo = $null; $estado.logcatNovo = $null
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

if (-not (Test-Path -LiteralPath $apkAntigo -PathType Leaf)) { throw "APK antigo ausente: $apkAntigo" }
$instalado = (& $adb -s $serial shell pm list packages $pkg | Out-String).Trim()
if ($LASTEXITCODE -ne 0) { throw 'pm list packages falhou' }
if ($instalado -eq "package:$pkg") {
    & $adb -s $serial uninstall $pkg | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'uninstall do pacote falhou' }
}
& $adb -s $serial install $apkAntigo
if ($LASTEXITCODE -ne 0) { throw 'instalacao do APK antigo falhou' }
& $adb -s $serial logcat -c
if ($LASTEXITCODE -ne 0) { throw 'logcat -c inicial (antigo) falhou' }
& $adb -s $serial shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'abertura do app antigo (monkey) falhou' }
'AGORA (MANUAL, ainda com o APK ANTIGO): abra o app, confira a versao antiga; mude UMA preferencia visivel (ex.: Modelos locais -> CPU -> Threads: 1 -> + -> 2); feche o app.'
```

- No app antigo aberto: confira a versão antiga na tela, abra **Configurações** e altere uma preferência visível pela UI (ex.: cartão do modelo local → `Threads: 1` → `+` → `Threads: 2`, que grava `stt.qualcomm.cpu.threads=2`). Feche o app (`am force-stop` ou botão). Anote qual preferência foi alterada.

**Passo B — subir o APK novo por cima com `install -r` (mantendo dados/preferências) e conferir:**

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $commitVersao = $estado.commitVersao
$apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato
$versionCode = [string]$estado.versionCode; $versionName = [string]$estado.versionName
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'; $pkg = 'br.gov.sp.pcsp.launcher'
$serialEsperado = 'emulator-5554'
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }

# Reexecutar o Passo B (ou falhar) INVALIDA aceite e logs de qualquer tentativa anterior.
$estado.aceite = $null; $estado.logcatAntigo = $null; $estado.logcatNovo = $null
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou desde o build limpo; pare' }

# Separa as fases: fecha o logcat da fase ANTIGA antes de instalar a NOVA.
$logcatAntigo = (& $adb -s $serial logcat -d | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'logcat da fase antiga falhou' }
$crashPacote = 'ANR in br\.gov\.sp\.pcsp\.launcher|Process: br\.gov\.sp\.pcsp\.launcher|Force finishing activity br\.gov\.sp\.pcsp\.launcher|br\.gov\.sp\.pcsp\.launcher.*has died'
if ($logcatAntigo -match $crashPacote) { throw 'logcat da fase antiga registrou crash/ANR do SIG; pare' }
Set-Content -LiteralPath (Join-Path $rodada 'logcat-5.1-antigo.txt') -Value $logcatAntigo -Encoding utf8
$estado.logcatAntigo = [ordered]@{ ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8

& $adb -s $serial logcat -c
if ($LASTEXITCODE -ne 0) { throw 'logcat -c antes do APK novo falhou' }
& $adb -s $serial install -r $apkSig
if ($LASTEXITCODE -ne 0) { throw 'install -r do APK novo falhou' }
$pacoteDump = (& $adb -s $serial shell dumpsys package $pkg | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'dumpsys package falhou' }
if ($pacoteDump -notmatch 'versionCode=(\d+)' -or $Matches[1] -ne $versionCode) { throw "versionCode instalado difere do esperado $versionCode" }
if ($pacoteDump -notmatch 'versionName=([^\s]+)' -or $Matches[1] -ne $versionName) { throw "versionName instalado difere do esperado $versionName" }
& $adb -s $serial shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'abertura do app novo (monkey) falhou' }
'AGORA (MANUAL, com o APK NOVO): confira na tela a versao nova; a preferencia alterada continua; abra Configuracoes, Modelos locais, Ocorrencia e Transcricao; depois rode a checagem de logcat.'
```

- Confira na tela a versão nova (`$versao`) e em `dumpsys package` `versionCode=$versionCode` e `versionName=$versionName`.
- Confira que a preferência alterada no antigo continua (ex.: `Threads: 2` em Modelos locais, ou o valor lido no `model_api_settings.xml`).
- Abra Configurações, Modelos locais, Ocorrência e Transcrição. Depois de abrir, rode a checagem de logcat:

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $commitVersao = $estado.commitVersao; $shaCandidato = $estado.shaCandidato
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'
$serialEsperado = 'emulator-5554'
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
$estado.aceite = $null; $estado.logcatNovo = $null
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }
if ((Get-FileHash -LiteralPath $estado.apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou desde o build limpo; pare' }
$logcat = (& $adb -s $serial logcat -d | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'logcat falhou' }
$crashPacote = 'ANR in br\.gov\.sp\.pcsp\.launcher|Process: br\.gov\.sp\.pcsp\.launcher|Force finishing activity br\.gov\.sp\.pcsp\.launcher|br\.gov\.sp\.pcsp\.launcher.*has died'
if ($logcat -match $crashPacote) { throw 'logcat registrou crash/ANR do SIG; pare' }
Set-Content -LiteralPath (Join-Path $rodada 'logcat-5.1-novo.txt') -Value $logcat -Encoding utf8
$estado.logcatNovo = [ordered]@{ ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
'LOGCAT NOVO (fase do APK novo, apos logcat -c) SEM CRASH/ANR do SIG'
```

Só com auditoria, logcat e confirmações manuais em dia o aceite do emulador é registrado:

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$versao = $estado.versao; $commitVersao = $estado.commitVersao; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato
$serial = $estado.serial
$auditoria = $estado.auditoria
$logcatNovo = $estado.logcatNovo
$estado.aceite = $null
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
if (-not $auditoria -or -not $auditoria.ok -or $auditoria.versao -ne $versao -or $auditoria.commit -ne $commitVersao -or $auditoria.sha -ne $shaCandidato) { throw 'auditoria do APK ausente/invalida para este aceite' }
if (-not $logcatNovo -or -not $logcatNovo.ok -or $logcatNovo.versao -ne $versao -or $logcatNovo.commit -ne $commitVersao -or $logcatNovo.sha -ne $shaCandidato) { throw 'logcat novo do SIG nao confirmado para este candidato' }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou depois do build limpo; aceite recusado' }

# CONFIRMACAO MANUAL EXPLICITA: troque para $true SO depois de conferir na tela.
# Reiniciar o teste, mudar o APK ou falhar qualquer etapa invalida o aceite (§5.1 do inicio).
$confirmaVersaoTela = $false   # a tela do app novo mostra $versao
$confirmaPreferencia = $false  # a preferencia alterada no antigo continua (ex.: Threads: 2)
$confirmaTelas = $false        # Configuracoes, Modelos locais, Ocorrencia e Transcricao abriram
$confirmaLog = $false          # logcatNovo sem crash/ANR do SIG (bloco anterior)
if (-not ($confirmaVersaoTela -and $confirmaPreferencia -and $confirmaTelas -and $confirmaLog)) { throw 'confirmacao manual ausente; aceite NAO registrado' }

$estado.aceite = [ordered]@{
    ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato; serial = $serial
    confirmacoes = [ordered]@{ versaoTela = $confirmaVersaoTela; preferencia = $confirmaPreferencia; telas = $confirmaTelas; logcat = $confirmaLog }
}
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"ACEITE REGISTRADO: $versao | commit $commitVersao | sha $shaCandidato | serial $serial"
```

Não publique nada antes de este teste passar. Se algo falhar, pare: a release não sai. O aceite fica vinculado a `$versao`, `$commitVersao` e `$shaCandidato`; outro commit/hash, troca do arquivo ou reinício do teste o invalidam.

## 6. Release no GitHub (asset `sig.apk`) — só depois da autorização e das pré-condições

### 6.1 Pré-condições (aceite válido, autorização explícita, tag inexistente, `main` ainda no SHA aprovado, hash ainda igual ao aceito)

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $versao = $estado.versao; $commitVersao = $estado.commitVersao
$mainSha = $estado.mainSha; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato; $notas = $estado.notas

# 0) Aceite do emulador (reldo do estado): vinculado a versao + commit + hash. Nao e autorizacao.
$aceite = $estado.aceite
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $commitVersao -or $aceite.sha -ne $shaCandidato -or $aceite.serial -ne $estado.serial) { throw 'sem aceite valido do emulador para esta versao/commit/hash; pare (§5.1)' }
$conf = $aceite.confirmacoes
if (-not $conf -or -not $conf.versaoTela -or -not $conf.preferencia -or -not $conf.telas -or -not $conf.logcat) { throw 'aceite sem confirmacao manual/log completa; pare' }
$auditoria = $estado.auditoria
if (-not $auditoria -or -not $auditoria.ok -or $auditoria.versao -ne $versao -or $auditoria.commit -ne $commitVersao -or $auditoria.sha -ne $shaCandidato) { throw 'auditoria do APK ausente/invalida; pare' }

# 1) Autorizacao explicita para publicar ESTA versao (informada pelo dono; nao presuma).
$autorizacao = 'PREENCHER-AUTORIZACAO-EXPLICITA'     # informe: AUTORIZADO-AAAAMMDD_NNN
if ($autorizacao -ne "AUTORIZADO-$versao") { throw "sem autorizacao explicita para publicar $versao; pare" }

# 2) Tag ainda inexistente.
$origem = (git -C $repo remote get-url origin | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $origem -notmatch '^https://github\.com/spigknot/SIG-Android(\.git)?$') { throw "origin nao e o repositorio do SIG: $origem" }
$tag = @(git -C $repo ls-remote --tags origin "refs/tags/$versao")
if ($LASTEXITCODE -ne 0) { throw 'git ls-remote das tags falhou' }
if ($tag.Count -gt 0) { throw "tag $versao ja existe; pare (nunca mova nem apague tag)" }

# 3) main ainda no SHA aprovado.
git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch origin main falhou' }
$mainAgora = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main falhou' }
if ($mainAgora -ne $commitVersao -or $mainAgora -ne $mainSha) { throw "origin/main mudou: $mainAgora (aprovado: $commitVersao)" }

# 4) Hash do arquivo ainda igual ao aceito no emulador.
if (-not (Test-Path -LiteralPath $apkSig -PathType Leaf)) { throw "sig.apk ausente: $apkSig" }
$shaAgora = (Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower()
if ($shaAgora -ne $aceite.sha) { throw "sig.apk mudou desde o aceite: $shaAgora <> $($aceite.sha)" }
if (-not (Test-Path -LiteralPath $notas -PathType Leaf)) { throw "notas da versao ausentes: $notas" }

# 5) Historico que tem de continuar existindo depois.
$listaAntes = @(gh release list --repo spigknot/SIG-Android --limit 100 --json tagName,isLatest | ConvertFrom-Json)
if ($LASTEXITCODE -ne 0) { throw 'gh release list antes falhou' }
$tagsAntes = @($listaAntes | ForEach-Object { $_.tagName })
$versaoAnteriorAntes = @($listaAntes | Where-Object { $_.isLatest } | Select-Object -First 1).tagName
if (-not $versaoAnteriorAntes) { throw 'nao foi possivel identificar a release atual (isLatest)' }

$estado.tagsAntes = $tagsAntes
$estado.autorizacao = $autorizacao
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"AUTORIZADO a publicar ${versao}: tag inexistente, main=$mainAgora, sha=$shaAgora, latest=$versaoAnteriorAntes"
```

- O aceite (§5.1) e a autorização humana (`$autorizacao`) são provas separadas: uma não substitui a outra. Sem aceite válido para **esta versão + este commit + este hash**, pare — não crie release.

### 6.2 Criar a release (tag no `$commitVersao`, único asset `sig.apk`)

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$repo = $estado.repo; $versao = $estado.versao; $commitVersao = $estado.commitVersao; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato; $notas = $estado.notas

# Revalidacao imediata antes do create: aceite/auditoria, autorizacao, tag ainda ausente, main e hash.
$aceite = $estado.aceite
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $commitVersao -or $aceite.sha -ne $shaCandidato -or $aceite.serial -ne $estado.serial) { throw 'sem aceite valido do emulador antes do create; pare' }
$conf = $aceite.confirmacoes
if (-not $conf -or -not $conf.versaoTela -or -not $conf.preferencia -or -not $conf.telas -or -not $conf.logcat) { throw 'aceite sem confirmacao manual/log completa antes do create; pare' }
$auditoria = $estado.auditoria
if (-not $auditoria -or -not $auditoria.ok -or $auditoria.versao -ne $versao -or $auditoria.commit -ne $commitVersao -or $auditoria.sha -ne $shaCandidato) { throw 'auditoria do APK ausente/invalida antes do create; pare' }
if ($estado.autorizacao -ne "AUTORIZADO-$versao") { throw 'pre-condicoes do §6.1 nao cumpridas (autorizacao)' }
$origem = (git -C $repo remote get-url origin | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $origem -notmatch '^https://github\.com/spigknot/SIG-Android(\.git)?$') { throw "origin nao e o repositorio do SIG: $origem" }
$tagAgora = @(git -C $repo ls-remote --tags origin "refs/tags/$versao")
if ($LASTEXITCODE -ne 0) { throw 'git ls-remote das tags falhou' }
if ($tagAgora.Count -gt 0) { throw "tag $versao apareceu antes do create; pare" }
git -C $repo fetch origin main
if ($LASTEXITCODE -ne 0) { throw 'git fetch origin main falhou' }
$mainAntesCreate = (git -C $repo rev-parse origin/main).Trim()
if ($LASTEXITCODE -ne 0) { throw 'git rev-parse origin/main falhou' }
if ($mainAntesCreate -ne $commitVersao) { throw 'origin/main mudou antes do create; pare' }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $aceite.sha) { throw 'sig.apk mudou antes do create; pare' }
if (-not (Test-Path -LiteralPath $notas -PathType Leaf)) { throw "notas ausentes: $notas" }

gh release create $versao $apkSig --repo spigknot/SIG-Android --title "SIG Android $versao" --notes-file $notas --target $commitVersao
if ($LASTEXITCODE -ne 0) { throw 'gh release create falhou; registre o estado e pare (nao publique rascunho as cegas)' }
"RELEASE CRIADA: $versao — rode a conferencia do §6.3 antes de anunciar"
```

- `--target $commitVersao` amarra a tag ao mesmo commit que teve PR, CI da `main` e teste no emulador verdes — nunca use o `HEAD` de outro checkout.
- **O nome do asset é o nome do arquivo local**: por isso o upload é `$apkSig` (`sig.apk`), a única cópia do build limpo. Subir `app-debug.apk` criaria um asset com nome errado.
- **Rascunho/upload interrompido não se publica às cegas:** se `gh release create` falhar ou a release ficar em draft, **pare e registre o estado exato** (não rode `gh release edit --draft=false` automaticamente nem apague a release). Confira depois, com o dono, o estado da tag/asset antes de qualquer decisão; o fluxo normal não continua sozinho a partir de um rascunho.
- **Histórico preservado (desde 2026-09-07)**: NUNCA deletar releases anteriores nem mover/apagar tags — cada `gh release create` adiciona uma release nova e a mais recente vira `Latest` automaticamente. Não usar `gh release delete` no fluxo normal (só em caso excepcional, ex.: vazamento de chave, com aprovação explícita).

### 6.3 Conferência obrigatória depois de publicar: tag, versão mais recente, histórico, asset único e download reconferido

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $repo = $estado.repo; $versao = $estado.versao; $commitVersao = $estado.commitVersao
$aceite = $estado.aceite
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $commitVersao -or $aceite.sha -ne $estado.shaCandidato) { throw 'aceite do emulador ausente/divergente; pare' }
$shaAceito = $aceite.sha
$tagsAntes = @($estado.tagsAntes)
$verificacaoDir = Join-Path $rodada 'verificacao-download'
$baixado = Join-Path $verificacaoDir 'sig.apk'

$release = (gh release view $versao --repo spigknot/SIG-Android --json tagName,name,isDraft,isPrerelease,publishedAt,targetCommitish,url,assets) | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'gh release view falhou' }
if ($release.tagName -ne $versao -or $release.isDraft -or $release.isPrerelease) { throw 'release nao esta publicada como final' }
$assets = @($release.assets)
if ($assets.Count -ne 1 -or $assets[0].name -ne 'sig.apk') { throw "a release tem de ter o unico asset sig.apk; achei: $(($assets | ForEach-Object { $_.name }) -join ', ')" }

$lista = @(gh release list --repo spigknot/SIG-Android --limit 100 --json tagName,isLatest,isDraft,isPrerelease | ConvertFrom-Json)
if ($LASTEXITCODE -ne 0) { throw 'gh release list falhou' }
$latest = @($lista | Where-Object { $_.isLatest })
if ($latest.Count -ne 1 -or $latest[0].tagName -ne $versao -or $latest[0].isDraft -or $latest[0].isPrerelease) { throw 'a nova versao nao e a Latest publicada' }
$tagsDepois = @($lista | ForEach-Object { $_.tagName })
$sumiram = @($tagsAntes | Where-Object { $tagsDepois -notcontains $_ })
if ($sumiram.Count -gt 0) { throw "releases anteriores sumiram: $($sumiram -join ', ')" }
if ($tagsDepois.Count -ne ($tagsAntes.Count + 1)) { throw "historico inesperado: antes $($tagsAntes.Count), depois $($tagsDepois.Count)" }

$origem = (git -C $repo remote get-url origin | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $origem -notmatch '^https://github\.com/spigknot/SIG-Android(\.git)?$') { throw "origin nao e o repositorio do SIG: $origem" }
$refsMain = @(git -C $repo ls-remote origin refs/heads/main)
if ($LASTEXITCODE -ne 0 -or $refsMain.Count -ne 1) { throw 'git ls-remote da main falhou' }
$mainRemoto = ($refsMain[0] -split '\s+')[0]
if ($mainRemoto -ne $commitVersao) { throw "main remota $mainRemoto difere de $commitVersao" }

$refsTag = @(git -C $repo ls-remote origin "refs/tags/$versao" "refs/tags/$versao^{}")
if ($LASTEXITCODE -ne 0) { throw 'git ls-remote da tag falhou' }
if ($refsTag.Count -lt 1) { throw "tag $versao nao esta no remoto" }
$tagLinha = @($refsTag | Where-Object { $_ -match '\^\{\}$' }) | Select-Object -First 1
if (-not $tagLinha) { $tagLinha = @($refsTag)[0] }
$tagSha = ($tagLinha -split '\s+')[0]
if ($tagSha -ne $commitVersao) { throw "tag $versao aponta para $tagSha (esperado $commitVersao)" }

if (Test-Path -LiteralPath $baixado) { throw "download de verificacao ja existe: $baixado; use destino novo" }
New-Item -ItemType Directory -Path $verificacaoDir -Force | Out-Null
gh release download $versao --repo spigknot/SIG-Android --pattern sig.apk --dir $verificacaoDir
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $baixado -PathType Leaf)) { throw 'download de verificacao falhou' }
$shaBaixado = (Get-FileHash -LiteralPath $baixado -Algorithm SHA256).Hash.ToLower()
if ($shaBaixado -ne $shaAceito) { throw "SHA-256 DIVERGENTE: baixado=$shaBaixado aceito=$shaAceito. Pare; nao anuncie." }

$estado.shaBaixado = $shaBaixado
$estado.releaseUrl = $release.url
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
"RELEASE VERIFICADA: $($release.url) | asset unico sig.apk | baixado=$shaBaixado = aceito (OK)"
```

- Não depende do diretório corrente: o bloco recarrega `$repo` do estado e todo `git` usa `-C $repo` (o `origin` é conferido como o do SIG); os demais caminhos são absolutos (`$rodada`/`$estadoArquivo` em `$estado`, `$verificacaoDir`, `$baixado`). O download é feito **em destino separado** (`verificacao-download\sig.apk`), nunca sobre o arquivo aceito.
- **Digest divergente interrompe com erro** (`throw`, processo com código de saída ≠ 0); não basta imprimir `DIVERGE!`. Confira também `git -C $repo ls-remote` (main e tag no mesmo `$commitVersao`), `isLatest=true` **em `gh release list`** (o `gh release view --json` não aceita `isLatest`), histórico (`$tagsAntes` + a nova) e o único asset `sig.apk`.

### 6.4 Cópia opcional para `O:\sig.apk` — somente depois da publicação verificada

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato; $versao = $estado.versao
$repo = $estado.repo; $commitVersao = $estado.commitVersao
$aceite = $estado.aceite
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $commitVersao -or $aceite.sha -ne $shaCandidato) { throw 'aceite do emulador ausente/divergente; nao copie para O:' }
$shaAceito = $aceite.sha
if (-not $estado.shaBaixado -or $estado.shaBaixado -ne $shaAceito) { throw 'publicacao ainda nao verificada (§6.3); nao copie para O:' }

# Revalida a ORIGEM antes de sobrescrever O: (o arquivo pode ter mudado apos o download verificado).
if (-not (Test-Path -LiteralPath $apkSig -PathType Leaf)) { throw "origem ausente antes de O:: $apkSig" }
$origemSha = (Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower()
if ($origemSha -ne $shaAceito) { throw "origem mudou antes de O:: $origemSha <> $shaAceito; nenhuma copia feita" }

$copiou = $false
if (Test-Path -LiteralPath 'O:\') {
    try {
        Copy-Item -LiteralPath $apkSig -Destination 'O:\sig.apk' -Force -ErrorAction Stop
        $copiou = $true
    } catch {
        "O:\ falhou na copia (opcional; registre, nao invalida a publicacao GitHub verificada): $($_.Exception.Message)"
    }
} else {
    'O:\ indisponivel (copia opcional; registre, nao invalida a publicacao GitHub verificada).'
}
if ($copiou) {
    $shaO = (Get-FileHash -LiteralPath 'O:\sig.apk' -Algorithm SHA256 -ErrorAction Stop).Hash.ToLower()
    if ($shaO -ne $shaAceito) { throw "O:\sig.apk divergente do arquivo aceito: $shaO" }
    "O:\sig.apk OK: $shaO (mesmo arquivo aceito e publicado)"
}
```

- O `O:\sig.apk` é opcional e **depois** da release verificada; usa `$apkSig`, o mesmo arquivo. **Antes** de sobrescrever O: o bloco revalida a origem (aceite válido + SHA-256 do `$apkSig` = hash aceito/publicado) e **depois** confere o destino pelo SHA-256. Unidade desmontada ou falha de cópia → registre na entrega sem invalidar a publicação já verificada. Se a origem tiver mudado antes da cópia, pare sem copiar; se o destino divergir, pare e relate.

## 7. Verificação final e oferta de atualização no emulador (depois de publicar)

1. `gh release list --repo spigknot/SIG-Android --limit 5 --json tagName,isLatest,isDraft,isPrerelease` → versão nova no topo, `isLatest=true`, as anteriores preservadas abaixo.
2. `gh release view $versao --repo spigknot/SIG-Android --json assets` → único asset `sig.apk`; `shaBaixado == $estado.aceite.sha` (hash aceito; feito no §6.3).
3. `git -C $repo ls-remote origin refs/heads/main refs/tags/$versao` (com `$repo = $estado.repo` e `origin` do SIG confirmado como no §6.1) → mesmo SHA (`$commitVersao`) para a `main`, a tag e o commit aprovado; o `APP_VERSION` do APK novo == a tag.
4. `git -C $estado.build status --porcelain=v1` limpo no build limpo e `git -C $estado.prep rev-parse HEAD` igual a `$commitVersao` no worktree de preparação.
5. **Oferta de atualização conferida no emulador (depois de publicar) — antes/depois:** com o **antigo do zero** (pacote desinstalado antes) o app oferece a versão nova ao abrir; com o **novo instalado por `install -r`** (não pelo botão da oferta) ele NÃO oferece atualização depois de alguns segundos. Detecte a oferta **pelo texto** (ex.: `Uma nova versão do SIG está disponível (<versão>)`), não pelo rótulo do botão; a oferta é só um aviso — **não clique em ATUALIZAR nem confunda oferta com instalação pelo botão**. Use `AGORA NÃO`/voltar e feche o app. Logcat esperado: `AppUpdateChecker: release_check outcome=update_available` na fase antiga e `outcome=no_update_not_newer` na fase nova, sem crash/ANR nas duas fases.

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'; $pkg = 'br.gov.sp.pcsp.launcher'
$serialEsperado = 'emulator-5554'
$aceite = $estado.aceite
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $estado.commitVersao -or $aceite.sha -ne $shaCandidato) { throw 'aceite do emulador ausente/divergente' }
$apkAntigo = Join-Path (Join-Path $rodada 'apk-anterior') 'sig.apk'

# Revalidar o alvo virtual antes de qualquer comando de teste (SEMPRE -s $serial).
$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou apos a publicacao' }

# (A) Antes: o antigo instalado do zero deve oferecer a versao nova.
$instalado = (& $adb -s $serial shell pm list packages $pkg | Out-String).Trim()
if ($LASTEXITCODE -ne 0) { throw 'pm list packages falhou' }
if ($instalado -eq "package:$pkg") {
    & $adb -s $serial uninstall $pkg | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'uninstall do pacote falhou' }
}
& $adb -s $serial install $apkAntigo
if ($LASTEXITCODE -ne 0) { throw 'instalacao do APK antigo falhou' }
& $adb -s $serial logcat -c
if ($LASTEXITCODE -ne 0) { throw 'logcat -c da oferta antiga falhou' }
& $adb -s $serial shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'abertura do app antigo (monkey) falhou' }
'AGORA (MANUAL): aguarde a tela abrir e confira a OFERTA pelo TEXTO: "Uma nova versao do SIG esta disponivel (' + $versao + ')". NAO clique em ATUALIZAR: a oferta nao e instalacao pelo botao. Use AGORA NAO / voltar e feche o app.'
```

Feche o app antigo (sem instalar pelo botão). Antes de instalar o novo, leia e valide o logcat **só da fase antiga** e limpe o buffer para separar a fase nova:

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $commitVersao = $estado.commitVersao; $shaCandidato = $estado.shaCandidato
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'
$serialEsperado = 'emulator-5554'
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }
$logcatAntigo = (& $adb -s $serial logcat -d | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'logcat da oferta antiga falhou' }
if ($logcatAntigo -notmatch 'release_check outcome=update_available') { throw 'logcat da fase antiga sem update_available' }
$crashPacote = 'ANR in br\.gov\.sp\.pcsp\.launcher|Process: br\.gov\.sp\.pcsp\.launcher|Force finishing activity br\.gov\.sp\.pcsp\.launcher|br\.gov\.sp\.pcsp\.launcher.*has died'
if ($logcatAntigo -match $crashPacote) { throw 'logcat da oferta antiga registrou crash/ANR do SIG' }
Set-Content -LiteralPath (Join-Path $rodada 'logcat-7-oferta-antiga.txt') -Value $logcatAntigo -Encoding utf8
$estado.logcatOfertaAntigo = [ordered]@{ ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
& $adb -s $serial logcat -c
if ($LASTEXITCODE -ne 0) { throw 'logcat -c depois da fase antiga falhou' }
'LOGCAT ANTIGO CONFERIDO (update_available) E LIMPO para a fase nova'
```

Instale o novo **por cima**, com `install -r`, usando o mesmo `$apkSig`, e confira que não há oferta:

```powershell
$ErrorActionPreference = 'Stop'
$estadoArquivo = 'E:\SIG-whisper-testes\LANCAMENTO-AAAAMMDD\estado-lancamento.json'
$estado = Get-Content -LiteralPath $estadoArquivo -Raw | ConvertFrom-Json -AsHashtable
$rodada = $estado.rodada; $versao = $estado.versao; $commitVersao = $estado.commitVersao; $apkSig = $estado.apkSig; $shaCandidato = $estado.shaCandidato
$serial = $estado.serial; $adb = 'C:\adb\adb.exe'; $pkg = 'br.gov.sp.pcsp.launcher'
$versionCode = [string]$estado.versionCode; $versionName = [string]$estado.versionName
$serialEsperado = 'emulator-5554'
$aceite = $estado.aceite
if ($serial -ne $serialEsperado) { throw "serial $serial difere do emulador esperado $serialEsperado" }
if (-not $aceite -or -not $aceite.ok -or $aceite.versao -ne $versao -or $aceite.commit -ne $commitVersao -or $aceite.sha -ne $shaCandidato) { throw 'aceite do emulador ausente/divergente' }

$estadoAlvo = (& $adb -s $serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $estadoAlvo -ne 'device') { throw "alvo $serial nao esta pronto (estado=$estadoAlvo)" }
$qemu = (& $adb -s $serial shell getprop ro.kernel.qemu | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $qemu -ne '1') { throw "alvo $serial nao e emulador confirmado (ro.kernel.qemu=$qemu)" }
if ((Get-FileHash -LiteralPath $apkSig -Algorithm SHA256).Hash.ToLower() -ne $shaCandidato) { throw 'sig.apk mudou apos a publicacao' }

& $adb -s $serial install -r $apkSig
if ($LASTEXITCODE -ne 0) { throw 'install -r do APK novo falhou' }
$pacoteDump = (& $adb -s $serial shell dumpsys package $pkg | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'dumpsys package falhou' }
if ($pacoteDump -notmatch 'versionCode=(\d+)' -or $Matches[1] -ne $versionCode) { throw "versionCode instalado difere do esperado $versionCode" }
if ($pacoteDump -notmatch 'versionName=([^\s]+)' -or $Matches[1] -ne $versionName) { throw "versionName instalado difere do esperado $versionName" }
& $adb -s $serial shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'abertura do app novo (monkey) falhou' }
Start-Sleep -Seconds 12
$logcat = (& $adb -s $serial logcat -d | Out-String)
if ($LASTEXITCODE -ne 0) { throw 'logcat falhou' }
if ($logcat -notmatch 'release_check outcome=no_update_not_newer') { throw 'logcat sem no_update_not_newer na fase nova' }
if ($logcat -match 'release_check outcome=update_available') { throw 'logcat da fase nova ainda tem update_available (oferta nao conferida)' }
$crashPacote = 'ANR in br\.gov\.sp\.pcsp\.launcher|Process: br\.gov\.sp\.pcsp\.launcher|Force finishing activity br\.gov\.sp\.pcsp\.launcher|br\.gov\.sp\.pcsp\.launcher.*has died'
if ($logcat -match $crashPacote) { throw 'logcat da fase nova registrou crash/ANR do SIG' }
Set-Content -LiteralPath (Join-Path $rodada 'logcat-7-oferta-nova.txt') -Value $logcat -Encoding utf8
$estado.logcatOfertaNovo = [ordered]@{ ok = $true; versao = $versao; commit = $commitVersao; sha = $shaCandidato }
$estado | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $estadoArquivo -Encoding utf8
'OFERTA CONFERIDA: antigo oferece a nova (log da fase antiga); novo (install -r) nao oferece (log da fase nova, apos logcat -c); sem crash/ANR do SIG'
```

- Complemente com a tela: após abrir o novo, aguarde ~12 s e confirme que nenhum nó/texto de oferta (`Uma nova versão do SIG está disponível`) aparece na tela; na fase antiga, confirme que ele aparece. Nada de clicar em `ATUALIZAR` — o teste não instala pelo botão.

## 8. Entrega (relatório final obrigatório)

Ao concluir, reportar APENAS valores reais das saídas dos comandos:

1. A versão publicada (`YYYYMMDD_NNN`) e o commit `$commitVersao`.
2. O resultado do gate na preparação (`BUILD SUCCESSFUL` + testes/lint OK) e do build limpo (`BUILD SUCCESSFUL`).
3. O link da release do GitHub e o número/link do PR.
4. O CI do PR e o CI de push da `main` (run/SHA/conclusion) no mesmo `$commitVersao`.
5. O SHA-256 do arquivo aceito (versão + commit + hash do aceite) vs o baixado de novo (`OK`; qualquer divergência é erro, não `DIVERGE!`), e a classificação/prova de pacotes do §1 (classificação no §1.1, prova remota no §1.2, aceite no §1.3) quando houve mudança relevante.
6. Se o APK foi copiado para `O:\sig.apk` ou se a cópia foi registrada como não feita (unidade indisponível/falha).
7. O resultado do teste de atualização por cima (versão nova na tela/dumpsys, preferência mantida, telas abrindo, logcat sem crash) e do teste de oferta (antigo oferece; novo não oferece; sem instalar pelo botão).

Se QUALQUER etapa falhar: PARE imediatamente e reporte o erro exato (mensagem + o comando que falhou), sem tentar contornar por conta própria fora deste documento.

## 9. Manutenção do documento (obrigatório)

Ao terminar, revise este `UPDATE.md`: se QUALQUER passo divergir do que foi documentado, ou se você encontrou um pitfall novo (erro, atalho, detalhe de ambiente), ATUALIZE este documento para refletir a realidade e inclua o pitfall na tabela de resolução — no mesmo commit da versão (ou em commit de documentação aprovado). Este documento é a fonte da verdade e deve evoluir com a prática.

---

## Pitfalls e resolução (já vividos — não repetir)

> As linhas marcadas **HISTÓRICO** registram práticas antigas; **não** fazem parte do fluxo atual. No fluxo atual, trabalho alheio ou sujeira na worktree de preparação = **parar e relatar**; nunca restaurar, mover ou esconder WIP como etapa do lançamento.

| Sintoma | Causa | Resolução |
|---|---|---|
| Gate falha em `code-map-consistency` | item novo/renomeado no app sem atualizar a rota, ou bloco do `AGENTS.md` editado à mão | corrigir a linha da rota em `MODULE-MAP.md#rotas-por-tarefa` e rodar `pwsh -File scripts/check-code-map.ps1 -Sync`; nunca editar o bloco do AGENTS à mão |
| `code-map` passa no disco mas o commit falha | o gate lê o índice/working tree, e o `AGENTS.md` sincronizado ficou fora do stage | conferir `git status` do `AGENTS.md` e do `MODULE-MAP.md` antes do commit |
| NativeDepsOfficialFixturesTest acusa fixtures de OUTRA versão | COMPONENT_VERSION avançou, mas os ZIPs ignorados de teste/classpath ainda são da versão anterior | Preservar ZIPs antigos fora do diretório de fixtures e dos recursos de build; copiar os ZIPs novos aceitos para app/src/test/resources/native-deps e repetir os três gates. Nunca desativar o teste/Assume nem publicar com a falha. |
| Build nativo falha no embed_kernel.py com UnicodeDecodeError/charmap/cp1252 | Python no Windows usou a codificação local para kernels UTF-8 | Abrir entrada e saída explicitamente com encoding="utf-8" no gerador; saída newline="\n". Repetir build NORMAL e gates antes da publicação; não remover kernels nem mudar a pausa OpenCL para contornar o erro. |
| `'return' is prohibited here` no Kotlin | `return` não-local dentro de lambda de `use { }` | usar `return@use` (retorno local ao lambda) |
| `Thread { }` não executa | faltou o `.start()` (build passa, bloco nunca roda) | `Thread { ... }.start()` sempre |
| Asset na release com nome errado (`app-debug.apk`) | `gh release upload` usa o NOME DO ARQUIVO LOCAL | subir sempre `$apkSig` (`sig.apk`), a única cópia do build limpo (§5) |
| APK da release "antigo" (usuário baixou versão velha) | upload substituiu? não — criou asset novo; ou subiu build velho | conferir SEMPRE o SHA-256 do asset baixado de novo vs `$estado.aceite.sha` (§6.3); divergência = `throw` |
| APK publicado não é o testado (ou veio do primeiro gate) | usou o `app-debug.apk` da preparação, outra cópia renomeada ou arquivo de outro diretório | somente `$apkSig`, único, criado do build limpo (§5); emulador, GitHub e O:\ usam o MESMO `$apkSig`; hash reconferido antes de publicar (§6.1) |
| Release criada sem autorização, com tag já existente ou com `main` fora do SHA aprovado | pulou as pré-condições | §6.1 exige `$autorizacao` explícita, tag inexistente, `main == $commitVersao == $mainSha`, aceite válido e hash igual ao aceite; falhou = pare |
| Release em rascunho após upload interrompido | fluxo antigo mandava `gh release edit --draft=false` às cegas | **não publique às cegas**: registre o estado exato e pare (§6.2); não apague a release; só o dono decide o próximo passo conferindo tag/assets |
| Passo seguinte não executava em exemplos antigos com `&&`/`;` | cadeia larga cortava ou ignorava o erro | histórico (exemplos bash); o fluxo atual é PowerShell 7 com `if ($LASTEXITCODE -ne 0) { throw ... }` depois de cada executável crítico |
| Build "passou" mas commit saiu quebrado | pipeline `... | grep | head` engole o exit code | checar `BUILD SUCCESSFUL` e `$LASTEXITCODE` na saída ANTES de cp/commit (o bloco §3 já lança `throw`) |
| App se oferece a própria versão como atualização | `APP_VERSION` do `AppUpdateChecker.kt` não foi bumpado | bump nos 3 lugares (§2) |
| Ferramentas ffmpeg falham no aparelho | pacote nativo ausente/corrompido; ou `smart-exception-java` removido do build.gradle (NoClassDefFoundError em runtime, build passa) | manter `com.arthenica:smart-exception-java:0.2.1`; ver logcat `SigNative`; o download nativo vem do R2 na 1ª exec |
| `AccessDenied` no bucket R2 `sig-android` | credencial de outro projeto ou escopo incorreto | usar a chave dedicada ao bucket `sig-android`; as credenciais do SIG Windows e do SIG Android são diferentes |
| Upload aparece no bucket errado | configuração compartilhada trouxe `bucket`/`public_base` de outro projeto | usar somente as credenciais S3 e forçar `bucket = sig-android` e a URL `pub-6476622beda24c82875cb84f11f660ea.r2.dev` |
| `RequestTimeTooSkewed` no R2 | relógio do Windows dessincronizado (w32time parado; >15 min de diferença) | `powershell -c "Start-Service w32time; w32tm /resync"` (elevação); conferir `date -u` vs `curl -sI https://api.cloudflare.com \| grep -i ^date:` |
| ZIPs de dependências locais ausentes ou com SHA diferente | a release é somente do APK, ou há reconstruções locais; os ZIPs nativos são versionados separadamente | em release somente do APK, reutilizar os ZIPs já publicados no R2; se o pacote nativo mudou, gerar e aceitar os arquivos que batem com `NativeDependencyManager.kt` antes de publicar |
| `O:\` desmontada durante a cópia | unidade de rede indisponível | registrar como cópia opcional não feita; a publicação GitHub verificada continua válida (§6.4). Não falha a release |
| `ls -la /o/sig.apk` mostra tamanho MENOR que o local (ex.: 8.020.385 × local igual, ou valor velho) e dá susto | cache de diretório do SMB — o `ls` pode ler tamanho desatualizado mesmo com a cópia íntegra | conferir SEMPRE por conteúdo: SHA-256 (`Get-FileHash`) do arquivo em `O:\sig.apk` contra `$estado.aceite.sha` (§6.4); nunca julgar pela coluna de tamanho |
| `git add -A` puxa logs/byproducts da raiz (`*.log`, `.args`, dumps) | sessões deixam artefatos untracked na raiz | `git add` nominal dos dois arquivos do bump (§4.1); conferir `git status` antes |
| Build falha com `Gradle build daemon has been stopped ... garbage collector is thrashing` | daemon reaproveitado estourou o heap (512 MiB) em builds seguidos; falha de ambiente, não de código | `./gradlew --stop` e rodar o mesmo gate de novo; só vale como retry se o gate já passou verde antes |
| Gate interrompido com `Gradle build daemon has been stopped: stop command received`, inclusive com `--no-daemon` | uma ordem de parada alcançou o daemon de uso único no registro compartilhado; `--no-daemon` sozinho ainda pode criar uma JVM auxiliar | após autorização para retomar, usar `GRADLE_USER_HOME` privado no scratch, tanto no gate quanto no commit/hook, e `GRADLE_OPTS=-Dorg.gradle.daemon=false`; repetir os três gates com `--no-daemon`. Para reutilizar downloads no Windows, junctions somente de `caches` e `wrapper` para o cache existente; NUNCA compartilhar a pasta `daemon` nem copiar credenciais/configuração de usuário. Não parar processos de outras sessões, não usar resultados parciais; exigir exit 0 e `BUILD SUCCESSFUL` |
| `SmartInsertNativeTest` falha com `invalid block size: 1` no FLAC usando FFmpeg 9.0.1 do PATH do Hermes | o executável host injetado tem comportamento diferente do FFmpeg 8.0.1 já distribuído no SIG Windows; a mesma invocação/fixtures falha no 9.0.1 e passa no 8.0.1 | conferir `ffmpeg -version` e `ffprobe -version`, registrar a comparação sem alterar o app, e usar `D:/Projetos/SIG Windows/dist` no início do PATH tanto no gate quanto no processo de commit/hook. Reexecutar TODOS os testes/lint/assemble; não desativar testes nem ocultar a falha. Isso fixa apenas o ambiente de teste host, não troca os binários Android/nativos publicados |
| `D:/Projetos/SIG Windows/dist` no PATH não faz o `ffmpeg` NATIVO resolver 8.0.1 | o MSYS quebra a entrada na conversão para processos nativos (`D:/` vira `D` + resto; `cmd /c "echo %PATH%"` mostra o lixo) | copiar `ffmpeg.exe`+`ffprobe.exe` 8.0.1 para dir SEM espaços e prefixar em forma POSIX (`export PATH=/c/.../ff801:$PATH`); conferir com `cmd /c "ffmpeg -version"` (8.0.1) antes do gate; usar o mesmo PATH no commit/hook |
| Commit bloqueado: "commit bloqueado: N arquivo(s) tracked fora do índice" | pre-commit do harness (`check-staged-snapshot.ps1`) exige working tree == índice para inputs de build | **HISTÓRICO**: o procedimento antigo era `git add` só dos arquivos da versão + backup + `git restore -- <arquivo>` + commit + copiar de volta. **FLUXO ATUAL**: a worktree de preparação nasce limpa; se houver trabalho alheio/arquivo fora do índice ou sujeira, **pare e relate** (§1/§4.1). NUNCA `--no-verify` |
| `git stash push -- <path>` levou TODA a árvore (e o commit morreu por timeout) | pathspec vazio/errado no stash não limita o escopo; timeout de shell mata o hook no meio e deixa stash + índice sujos | **HISTÓRICO**: a recuperação envolvia `git show 'stash@{0}:<arquivo>'`, `git restore --staged`, `git stash drop`; o fluxo atual não usa stash — trabalho alheio = pare e relate |
| `cp /o/sig.apk` falha (ex.: release 20261005_001) | `O:\` = SMB do celular (`\\100.108.27.64\Celular`) caiu — tailnet/adaptador desmonta a unidade sem aviso | registrar cópia opcional não feita; a publicação GitHub verificada continua válida (§6.4). Não rodar `cp` antes da publicação (o fluxo atual copia só depois, a partir de `$apkSig`, §6.4) |
| `assembleDebug` "UP-TO-DATE" após commit que só mudou docs/relatório | o APK já reflete o código (build anterior ao commit de doc-only) — Gradle não reempacota sem mudança de fonte | o fluxo atual publica APK do **build limpo** em worktree separada (`clean :app:assembleDebug`, §5); para provar que um APK corresponde ao commit, usar sempre o build limpo |
| Dependência nativa baixando do Drive | `NativeDependencyManager.kt` com URL antiga | usar a URL/versão/SHA/tamanho declarados no contrato vigente de `NativeDependencyManager.kt` (`COMPONENT_VERSION`, `PackageSpec`) — não copie URL v2/versão antiga como instrução |
| HEAD/GET no `pub-*.r2.dev` devolve 403 só para o script de verificação | Cloudflare recusa o UA padrão `Python-urllib/3.x`; `curl` e o app passam | enviar `User-Agent` de navegador (ou usar `curl`); conferir `Content-Length` por HEAD, baixar e comparar SHA-256, e validar `manifest.json` (bytes+SHA por arquivo) quando o ZIP tiver um |
| Transcrição no emulador morre em segundos com `UnknownHostException: Unable to resolve host "servidor"` | o nome `servidor` só existe no arquivo hosts do PC (`100.70.207.12`); o emulador tem resolução própria e não enxerga esse arquivo (e não dá para editar `/system/etc/hosts`: build de produção) | subir o emulador com `-dns-server 100.100.100.100` (o MagicDNS responde o nome curto E o FQDN) e conferir com `adb -s $serial shell ping -c 2 -W 3 servidor` antes de testar o APK |
| `EPERM` ao salvar TXT do Whisper/Ocorrência ou ao enviar texto para gerenciador de arquivos | Android com armazenamento segmentado: a pasta pública `SIG` não está autorizada e `ACTION_SEND` recebeu somente `EXTRA_TEXT` | usar o diretório externo privado como fallback e compartilhar um `.txt` real por `FileProvider`/`EXTRA_STREAM`; exportar para a pasta escolhida via SAF |
| Commit saiu com a MENSAGEM de outra mudança (conteúdo correto) | script de commit reaproveitado de uma mudança anterior sem reescrever a mensagem | escrever a mensagem `Versao YYYYMMDD_NNN: ...` NOVO padrão no script a cada uso — corrigir depois exige force push (proibido) |
| Versão gerada de madrugada com a data do DIA ANTERIOR (ex.: `20260924_004` publicada 01:29 local do dia 25) | a regra usa a data LOCAL (`America/Sao_Paulo`), mas o carimbo do GitHub Releases é UTC — de madrugada os dois divergem (04:29 UTC = 01:29 local) | conferir `Get-Date -Format 'yyyyMMdd'` (local) antes do bump: se o dia local mudou, reiniciar em `_001` com a data de HOJE — nunca continuar a numeração do dia anterior |
| `git push` trava vários minutos sem imprimir nada e `origin/main` não muda | o credential helper (GCM) fica esperando prompt de credencial invisível nesta sessão não interativa | garantir `gh auth status` = `spigknot` e o credential helper do ambiente; **não** passe token em linha de comando, URL, exemplo ou log. Se o prompt invisível travar, interrompa, ajuste o credential helper (ex.: `gh auth setup-git`) e repita; nunca imprima credenciais |
| `gh release create --notes-file /tmp/...` falha com "arquivo não encontrado" | HISTÓRICO (bash/MSYS): o `gh` é binário NATIVO e não entende caminho MSYS (`/tmp/...`) | o fluxo atual usa PowerShell 7 e `$notas` com caminho absoluto do Windows (`E:\...`), conferido por `Test-Path` |
| `rg` devolve "IO error / Arquivo não encontrado" em arquivo que o `ls` mostra | HISTÓRICO: `rg` é nativo e caminho MSYS (`/tmp/x.log`) não é traduzido | no fluxo atual use caminhos absolutos do Windows e `Select-String`/`Get-Content` em PowerShell 7 |
| `taskkill //F //IM git.exe` → "Argumento/opção inválido" | HISTÓRICO (MSYS converte `//F` em `/F`) | no PowerShell 7 use `Stop-Process` pelo Id do processo; não matar processos de outras sessões |
| Tela com WIP de outra sessão no mesmo repo: o pre-commit exige árvore limpa, mas o WIP alheio mistura no mesmo arquivo | **HISTÓRICO**: prática antiga de backup+restore/mv do WIP alheio para conseguir commitar | **FLUXO ATUAL**: a worktree de preparação nasce nova e limpa a partir de `origin/main` (§1); se aparecer trabalho alheio (rastreado ou não) ou sujeira, **pare e relate**; não faça stash/restore/movimentação como etapa do lançamento |
| Mudança de outra sessão no CONTRATO do pacote nativo (`COMPONENT_VERSION`) misturada com o WIP | **HISTÓRICO**: decidir com o dono; reversão manual do contrato | **FLUXO ATUAL**: worktree de preparação limpa e sem diff no contrato para release somente-APK (§0.2/§1); achou mudança alheia no contrato → **pare**, não reverta por conta própria |
| `build-android-native-dependencies.ps1` RE-LINKA o `libsig_llama.so` a cada execução (e o link sai UNSTRIPPED, ~96 MB) | o script roda `cmake -S -B` (reconfigure) + `cmake --build` incondicionalmente; o link refaz o `.so` sem strip e usa essa versão no ZIP | se a release exige libs strippadas: stripar DEPOIS de rodar o script e RECONSTRUIR o ZIP substituindo a entry `lib/libsig_llama.so` + atualizar o `manifest.json` interno — o verify compara com o `NativeDependencyManager.kt`, então os tamanhos/SHA do manifest precisam ser os FINAIS |
| ZIP do pacote sai ~14 MB maior que o necessário (o script usa `CompressionLevel::Fastest`) | `CreateFromDirectory` do .NET com Fastest comprime mal libs de código | re-zipar com deflate nível 6 (Python `zipfile compresslevel=6`) mantendo as MESMAS entries/ordem — v11: 58,5 MB (Fastest) → 43,9 MB (nível 6) no arm64, menor até que o v10 |
| Build/release morre no meio com exit `1073807364` e log sem `BUILD SUCCESSFUL`/`BUILD_RC` | Windows Update reiniciou o PC no meio do gate (event 1074 `MoUsoCoreWorker.exe`/`MoNotificationUx.exe`, motivo "planejado"; 6006 logo antes do boot) — não é falha do Gradle | conferir os eventos 1074/6006/6008/41 antes de acusar o build; refazer o gate completo (o APK parcial em `outputs` pode ter mtime do build morto); pausar as atualizações do Windows pelas Configurações durante janelas de release |
| APK em `app/build/outputs` com mtime POSTERIOR ao log do último gate verde (origem não rastreada — outra sessão/rebuild) | nunca publicar APK cuja origem não é o gate verde | o fluxo atual publica somente o APK do build limpo em worktree separada no `$commitVersao` (§5); nunca copie um `outputs` de outra worktree para publicar |
| `LiveStreamReferenceSuiteTest` falha em worktree nova com `core.autocrlf=false`: `ComparisonFailure` esperado `ceb614b5…` (36.320 B, CRLF), observado `185b6f80…` (34.930 B, LF) em `app/src/test/resources/asw0b/resultados-asw0b.json` | o teste confere o SHA-256 dos BYTES do recurso e o selo só vale em CRLF; sem regra no `.gitattributes` o checkout depende do `core.autocrlf` | **corrigido na INT-14**: `.gitattributes` fixa `app/src/test/resources/asw0b/resultados-asw0b.json text eol=crlf`; selo/conteúdo/teste intocados, sem conversão manual. Se reaparecer, pare e confira o atributo |
| CI da `main` falha em `Asw7e4PreviaFalaTest > sondaNaoPassaNaFrenteDeBlocoFechado` com `ConcurrentModificationException` em `gate.keys.mapIndexed` (o PR e o gate local podem passar antes) | `gate.keys` é `Collections.synchronizedList`; o teste iterava a lista sem segurar o lock enquanto a thread da porta ainda acrescenta sondas | **corrigido na INT-14**: cópia sob lock `synchronized(gate.keys) { gate.keys.toList() }` em `Asw7e4PreviaFalaTest`, `Asw7e2SessaoInteiraTest` e `GeminiSttRealApiTest`. Se reaparecer, pare e relate (não é para contornar com rerun silencioso nem mudar asserção/espera) |
| Estado logo depois de copiar o APK passava pelo §6.1 sem teste | o hash do "testado" era gravado na cópia, antes da auditoria e do emulador; o §6.1 só comparava esse hash | **INT-16**: `$shaCandidato` (hash do candidato), `$estado.auditoria` (versão/assinatura/DEX) e `$estado.aceite` (teste no emulador + confirmação manual) são separados; §6.1 e §6.2 exigem o aceite ligado a versão+commit+hash; novo candidato, reinício ou falha invalidam |
| `has died` de outro processo reprovava o SIG no logcat | filtro genérico casava com qualquer processo do log | use só linhas do pacote: `Process: br.gov.sp.pcsp.launcher`, `ANR in br.gov.sp.pcsp.launcher`, `Force finishing activity br.gov.sp.pcsp.launcher`, `br.gov.sp.pcsp.launcher.*has died`; separe logcat antigo e novo com `logcat -c` entre as fases |
| `git ls-remote origin` consulta o repositório errado quando o bloco roda fora do checkout | `origin` implícito depende do diretório corrente | cada bloco recarrega `$repo` do estado, confirma o `origin` do SIG e usa `git -C $repo ls-remote ...`; confira `$LASTEXITCODE` de todo `git status`, abertura do app, leitura e limpeza de logs/dumps |
| Diff do bump (dois arquivos) sem mudança nativa, mas a base já tinha mudança nativa desde a última release | classificação só olhava o diff do bump/`$baseMain` | §1.1 compara o **commit real da tag da última release publicada** com a base candidata nos contratos/fontes/artefatos e grava `sem-mudanca`, `pendente` ou `revisar`; §1.2 coleta a prova remota e §1.3 só aceita cobertura exata do inventário esperado |
| APK publicado referencia pacote nativo/R2/modelo divergente | a prova local (`verify-native-dependencies`) não confirma objeto remoto nem manifesto | §1.2 exige HEAD+tamanho, download+SHA-256 e manifesto real do ZIP por arquivo; §1.3 valida o recibo contra o inventário esperado e o artefato local; divergência/faltante/duplicata/alheio = `falha` e §2.1 bloqueado |
| Prova de pacote com `pacotes: []` passava pelo §1.1 da INT-16 | `foreach` sobre lista vazia não executava nenhuma checagem e `provaOk = $true` era gravado; a propriedade `pacotes` **ausente** já falhava na INT-16 (o `@($null)` virava pacote incompleto). Corrigido na INT-17 | desde a INT-18 o §1.1 classifica por família e o §1.3 exige cobertura exata por identidade (sem falta, duplicata ou objeto alheio), bytes/SHA-256 e membros reais do ZIP; `provaOk` só é gravado no aceite do §1.3 |
| Mudança em `WhisperLocalInstall.kt` (URL ggml) coberta por um ZIP genérico com `lib/x.so` | o §1.1 da INT-17 aceitava qualquer pacote com manifesto válido, sem ligar as mudanças aos objetos que a base espera | classifique como `ggml-r2` e prove o(s) arquivo(s) esperado(s) do inventário; objeto alheio, URL/revisão/bytes/SHA errados ou arquivo avulso sem registro único = `falha`; ggml/ONNX não disparam §3.1 |
| Nova tentativa de prova falha depois de um aceite | o aceite anterior podia sobreviver e o §2.1 não relia a classificação | §1.3 grava `falha` e `provaOk=false` antes de revalidar; §2.1 exige `sem-mudanca` ou `aceita` da base candidata e recusa ausente/pendente/falha/revisar/outra base |

---

## Contexto da transição (histórico)

- `20260817-002`: última versão com numeração antiga (`YYYYMMDD-NNN` com hífen) e dependências no Google Drive.
- `20260823_001`: primeira com a numeração do Windows (`YYYYMMDD_NNN`), dependências nativas no Cloudflare R2 (bucket `sig-android`), verificação de atualização via GitHub (`AppUpdateChecker`), e publicação "commit + push + APK no GitHub + O:\\" como regra permanente.
- O Drive mantém os ZIPs de dependências por um tempo (APKs antigos ainda apontam para lá); quando não houver mais APKs antigos em campo, os arquivos do Drive podem ser removidos.
- Um APK antigo (sem o update checker) só atualiza manualmente; um APK novo (com o checker) avisa na abertura quando `releases/latest` for maior que o `APP_VERSION` dele.
- `20260907`: fim da regra "só a versão atual" — releases passam a ser cumulativas (histórico preservado, nunca deletar a anterior; a nova vira `Latest` automaticamente).
- Procedimentos antigos citados na tabela (backup/restore/stash de WIP, `cp` para `O:\` antes da publicação, `--draft=false` automático, token de gh em linha de comando) são **histórico** e não fazem parte do fluxo atual.
