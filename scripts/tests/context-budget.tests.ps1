# Contrato do orçamento de contexto: AGENTS.md <= 5000 bytes, .ignore presente e
# cobrindo o que a busca não deve varrer, e nenhum padrão obsoleto no .ignore.
# Tudo em fixture de repo git temporário; nunca toca o repositório real.
# Dono: gate-final. Correções registradas no histórico do arquivo:
# - 2026-12-07 parcial: árvore mínima exige .ignore mínimo válido (cada padrão
#   vivo no universo daquele checkout); sem bypass por escopo ausente.
# - 2026-12-07 negação: .gitignore NÃO vence o .ignore na busca (precedência do
#   .ignore é maior no ripgrep; verificado via `rg --files` em
#   E:\sig\gate-final-20261206-2356-logs\80/81/82-rg-precedencia*.log). A forma
#   fraca (`!docs/...` sob `docs/**`) é ineficaz até no próprio git (regra do
#   diretório-pai excluído; verbose real devolve `.gitignore:87`, nunca `:88:`).
#   O gate avalia o .ignore puro (scratch sem .gitignore), igual à busca.
# - 2026-12-07 matriz: binário apenas local NÃO mascara obsolescência (só
#   alvo versionável existente mantém o padrão vivo); rastreado conta mesmo
#   sob .gitignore; entrada só no índice sem arquivo em disco não conta.
param([switch]$Quiet)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$checker = Join-Path $root "scripts\check-context-budget.ps1"
$scriptHost = (Get-Command pwsh.exe -ErrorAction SilentlyContinue).Source
if (-not $scriptHost) { $scriptHost = (Get-Command powershell.exe -ErrorAction Stop).Source }
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Invoke-Budget {
    param([string]$RepositoryRoot, [switch]$Json)
    $arguments = @("-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $checker, "-RepositoryRoot", $RepositoryRoot)
    if ($Json) { $arguments += @("-Json") } else { $arguments += @("-Quiet") }
    $output = (& $scriptHost @arguments 2>&1 | Out-String).Trim()
    [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

function Write-File {
    param([string]$Path, [string]$Text)
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Path) | Out-Null
    [IO.File]::WriteAllText($Path, $Text, $utf8)
}

$agentsOk = "# AGENTS`n`nRegra curta.`n"
$ignoreOk = @'
docs/**/*.py
docs/**/*.ps1
docs/**/AGENTS.md
app/src/main/cpp/whisper.cpp
build/
'@ -replace "`r`n", "`n"

function New-Fixture {
    param(
        [string]$Root,
        [string]$Agents = $agentsOk,
        [AllowNull()][string]$Ignore = $ignoreOk,
        [switch]$NoGit
    )
    $null = New-Item -ItemType Directory -Force -Path $Root
    if ($null -ne $Agents) { Write-File -Path (Join-Path $Root "AGENTS.md") -Text $Agents }
    if ($null -ne $Ignore) { Write-File -Path (Join-Path $Root ".ignore") -Text $Ignore }
    # fontes que o .ignore deve cobrir
    Write-File -Path (Join-Path $Root "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    Write-File -Path (Join-Path $Root "docs/especialista/rodada1/gerar.ps1") -Text "Write-Output 1`n"
    Write-File -Path (Join-Path $Root "docs/especialista/rodada1/AGENTS.md") -Text "# aninhado`n"
    Write-File -Path (Join-Path $Root "app/src/main/cpp/whisper.cpp/src/whisper.cpp") -Text "int main(){}`n"
    # fonte própria legítima: NÃO pode ser exigida cobertura
    Write-File -Path (Join-Path $Root "app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt") -Text "/** A. */`nclass A`n"
    if (-not $NoGit) {
        & git -C $Root init -q *> $null
        & git -C $Root add --all *> $null
    }
}

$fixture = Join-Path ([IO.Path]::GetTempPath()) ("sig-budget-test-" + [Guid]::NewGuid().ToString("N"))
try {
    # --- caso base: passa em silêncio ---
    $okRoot = Join-Path $fixture "ok"
    New-Fixture -Root $okRoot
    $ok = Invoke-Budget -RepositoryRoot $okRoot
    if ($ok.ExitCode -ne 0 -or $ok.Output) { throw "caso base deveria passar em silêncio: $($ok.Output)" }
    $okResult = (Invoke-Budget -RepositoryRoot $okRoot -Json).Output | ConvertFrom-Json
    if ($okResult.status -ne "pass" -or $okResult.agentsBytes -gt 5000) { throw "envelope do caso base inválido" }

    # --- (a) AGENTS.md acima de 5000 bytes falha ---
    $bigRoot = Join-Path $fixture "agents-grande"
    New-Fixture -Root $bigRoot -Agents ("# AGENTS`n`n" + ("x" * 5100))
    $big = Invoke-Budget -RepositoryRoot $bigRoot -Json
    if ($big.ExitCode -ne 2) { throw "AGENTS.md > 5000 bytes não foi bloqueado" }
    if ((($big.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'AGENTS\.md') { throw "diagnóstico não citou AGENTS.md" }

    # fronteira: exatamente 5000 passa
    $edgeRoot = Join-Path $fixture "agents-limite"
    $edge = "# AGENTS`n" + ("y" * (5000 - $utf8.GetByteCount("# AGENTS`n")))
    if ($utf8.GetByteCount($edge) -ne 5000) { throw "fixture de fronteira mal montada" }
    New-Fixture -Root $edgeRoot -Agents $edge
    if ((Invoke-Budget -RepositoryRoot $edgeRoot -Json).ExitCode -ne 0) { throw "AGENTS.md com exatamente 5000 bytes deveria passar" }

    # --- (b) .ignore ausente falha ---
    $noIgnoreRoot = Join-Path $fixture "sem-ignore"
    New-Fixture -Root $noIgnoreRoot -Ignore $null
    $noIgnore = Invoke-Budget -RepositoryRoot $noIgnoreRoot -Json
    if ($noIgnore.ExitCode -ne 2) { throw ".ignore ausente não foi bloqueado" }
    if ((($noIgnore.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch '\.ignore') { throw "diagnóstico não citou .ignore" }

    # --- (c) código sob docs/ não coberto falha ---
    $gapsRoot = Join-Path $fixture "codigo-descoberto"
    New-Fixture -Root $gapsRoot -Ignore "build/`n"
    $gaps = Invoke-Budget -RepositoryRoot $gapsRoot -Json
    if ($gaps.ExitCode -ne 2) { throw "código sob docs/ descoberto não foi bloqueado" }
    $gapsText = ($gaps.Output | ConvertFrom-Json).diagnostics -join " "
    if ($gapsText -notmatch 'gerar\.py') { throw "diagnóstico não nomeou o arquivo descoberto" }
    if ($gapsText -match 'Alpha\.kt') { throw "fonte própria de app/src não pode ser exigida" }

    # AGENTS.md aninhado descoberto falha
    $nestedRoot = Join-Path $fixture "nested-descoberto"
    New-Fixture -Root $nestedRoot -Ignore "docs/**/*.py`n"
    $nested = Invoke-Budget -RepositoryRoot $nestedRoot -Json
    $nestedText = ($nested.Output | ConvertFrom-Json).diagnostics -join " "
    if ($nested.ExitCode -ne 2 -or $nestedText -notmatch 'AGENTS\.md') { throw "AGENTS.md aninhado descoberto não foi bloqueado" }

    # texto grande fora da allowlist falha; dentro da allowlist passa
    $bigTextRoot = Join-Path $fixture "texto-grande"
    New-Fixture -Root $bigTextRoot -Ignore "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`n"
    Write-File -Path (Join-Path $bigTextRoot "docs/relatorio/muito-grande.txt") -Text ("z" * 210000)
    & git -C $bigTextRoot add --all *> $null
    $bigText = Invoke-Budget -RepositoryRoot $bigTextRoot -Json
    if ($bigText.ExitCode -ne 2) { throw "texto >=200KB fora da allowlist não foi bloqueado" }
    if ((($bigText.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'muito-grande\.txt') { throw "diagnóstico não nomeou o texto grande" }

    $allowRoot = Join-Path $fixture "texto-allowlist"
    New-Fixture -Root $allowRoot -Ignore "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`n"
    Write-File -Path (Join-Path $allowRoot "app/src/main/assets/prompts/oitiva.txt") -Text ("w" * 210000)
    & git -C $allowRoot add --all *> $null
    if ((Invoke-Budget -RepositoryRoot $allowRoot -Json).ExitCode -ne 0) { throw "texto grande em allowlist de fontes próprias não deveria bloquear" }

    # TDD: padrão morto ao lado de padrão vivo (falso verde de prefixo).
    # `docs/**/*.morta` tem o mesmo prefixo literal `docs/` que `docs/**/*.kt`
    # vivo: o gate precisa acusar SÓ o morto como obsoleto.
    $deadRoot = Join-Path $fixture "padrao-morto"
    New-Fixture -Root $deadRoot -Ignore "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`ndocs/**/*.kt`ndocs/**/*.morta`nbuild/`n"
    Write-File -Path (Join-Path $deadRoot "docs/especialista/rodada1/vivo.kt") -Text "class V`n"
    & git -C $deadRoot add --all *> $null
    $dead = Invoke-Budget -RepositoryRoot $deadRoot -Json
    if ($dead.ExitCode -ne 2) { throw "padrão morto docs/**/*.morta não foi acusado de obsoleto" }
    $deadText = ($dead.Output | ConvertFrom-Json).diagnostics -join " "
    if ($deadText -notmatch 'docs/\*\*/\*\.morta') { throw "diagnóstico não nomeou o padrão morto" }
    if ($deadText -match 'docs/\*\*/\*\.kt') { throw "padrão vivo docs/**/*.kt foi acusado por engano" }

    # TDD: caminho unicode coberto pelo glob.
    $uniRoot = Join-Path $fixture "caminho-unicode"
    New-Fixture -Root $uniRoot
    Write-File -Path (Join-Path $uniRoot "docs/especialista/rodada-decisões/gerar.py") -Text "print(1)`n"
    & git -C $uniRoot add --all *> $null
    if ((Invoke-Budget -RepositoryRoot $uniRoot -Json).ExitCode -ne 0) { throw "caminho unicode coberto foi bloqueado" }

    # TDD: guia aninhado mesmo sob prefixo permitido (app/src é allowlist,
    # mas instrução aninhada continua exigindo cobertura).
    $guideRoot = Join-Path $fixture "guia-prefixo-permitido"
    New-Fixture -Root $guideRoot
    Write-File -Path (Join-Path $guideRoot "app/src/main/java/br/gov/sp/pcsp/launcher/AGENTS.md") -Text "# aninhado`n"
    & git -C $guideRoot add --all *> $null
    $guide = Invoke-Budget -RepositoryRoot $guideRoot -Json
    if ($guide.ExitCode -ne 2) { throw "guia aninhado sob prefixo permitido não foi bloqueado (falso verde)" }
    if ((($guide.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'AGENTS\.md') { throw "diagnóstico não citou o guia aninhado" }

    # TDD: padrão sombreado por outro posterior continua vivo (o `-v`
    # atribui ao último que casa; o ponto fixo retesta o restante).
    $shadowRoot = Join-Path $fixture "padrao-sombreado"
    New-Fixture -Root $shadowRoot -Ignore "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`ndocs/especialista/**`ndocs/especialista/rodada1/*.py`nbuild/`n"
    $shadow = Invoke-Budget -RepositoryRoot $shadowRoot -Json
    if ($shadow.ExitCode -ne 0) { throw "padrão sombreado foi acusado de obsoleto por engano: $((($shadow.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    # TDD: arquivo git-ignorado presente no disco NÃO impede obsolescência.
    # Matriz: só alvo versionável (rastreado ou não-ignorado existente) mantém
    # o padrão vivo. Binário apenas local não mascara regra morta.
    $matrixRoot = Join-Path $fixture "bin-matriz"
    $matrixBase = "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`nbuild/`n"
    New-Fixture -Root $matrixRoot -Ignore ($matrixBase + "docs/**/*.bin`n")
    # Estado 1: regra sem alvo versionável → falha 2 nomeando o padrão.
    $matrix1 = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix1.ExitCode -ne 2) { throw "matriz estado 1: regra sem alvo versionável não foi acusada" }
    $matrix1Text = ($matrix1.Output | ConvertFrom-Json).diagnostics -join " "
    if ($matrix1Text -notmatch 'docs/\*\*/\*\.bin') { throw "matriz estado 1: diagnóstico não nomeou docs/**/*.bin" }
    # Estado 2: adicionar dump.bin IGNORADO → MESMA falha, mesmo padrão.
    Write-File -Path (Join-Path $matrixRoot ".gitignore") -Text "*.bin`n"
    Write-File -Path (Join-Path $matrixRoot "docs/rodada/dump.bin") -Text "BINARIO`n"
    & git -C $matrixRoot add --all *> $null
    $matrix2 = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix2.ExitCode -ne 2) { throw "matriz estado 2: binário só local mascarou obsolescência (falso verde)" }
    $matrix2Text = ($matrix2.Output | ConvertFrom-Json).diagnostics -join " "
    if ($matrix2Text -notmatch 'docs/\*\*/\*\.bin') { throw "matriz estado 2: diagnóstico não nomeou docs/**/*.bin" }
    # Estado 3: remover o padrão desnecessário → passa com e sem o binário.
    Write-File -Path (Join-Path $matrixRoot ".ignore") -Text ($matrixBase -replace "`r`n", "`n")
    $matrix3a = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix3a.ExitCode -ne 0) { throw "matriz estado 3a: sem o padrão morto deveria passar com o binário local: $((($matrix3a.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    Remove-Item -LiteralPath (Join-Path $matrixRoot "docs/rodada/dump.bin") -Force
    $matrix3b = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix3b.ExitCode -ne 0) { throw "matriz estado 3b: sem o padrão morto deveria passar sem o binário local" }
    # Estado 4: reintroduzir o padrão e rastrear o binário só na fixture →
    # passa (rastreado conta mesmo que o nome case com o .gitignore).
    Write-File -Path (Join-Path $matrixRoot ".ignore") -Text (($matrixBase + "docs/**/*.bin`n") -replace "`r`n", "`n")
    Write-File -Path (Join-Path $matrixRoot "docs/rodada/dump.bin") -Text "BINARIO`n"
    & git -C $matrixRoot add -f -- "docs/rodada/dump.bin" *> $null
    $matrix4 = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix4.ExitCode -ne 0) { throw "matriz estado 4: binário rastreado deveria manter o padrão vivo: $((($matrix4.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    # Estado 5: apagar do disco o rastreado (sem stage) → volta a falhar.
    Remove-Item -LiteralPath (Join-Path $matrixRoot "docs/rodada/dump.bin") -Force
    $matrix5 = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix5.ExitCode -ne 2) { throw "matriz estado 5: entrada só no índice não é arquivo existente" }
    if ((($matrix5.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'docs/\*\*/\*\.bin') { throw "matriz estado 5: diagnóstico não nomeou docs/**/*.bin" }
    # Estado 6: arquivo novo não-ignorado que casa com outro padrão → passa
    # antes de qualquer git add (não-rastreado conta sem stage).
    Write-File -Path (Join-Path $matrixRoot ".ignore") -Text (($matrixBase + "docs/**/*.trace`n") -replace "`r`n", "`n")
    & git -C $matrixRoot rm --cached --quiet -- "docs/rodada/dump.bin" *> $null
    Write-File -Path (Join-Path $matrixRoot "docs/rodada/novo.trace") -Text "TRACE`n"
    $matrix6 = Invoke-Budget -RepositoryRoot $matrixRoot -Json
    if ($matrix6.ExitCode -ne 0) { throw "matriz estado 6: novo arquivo não-ignorado deveria validar o padrão sem git add: $((($matrix6.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # --- (d) padrão obsoleto no .ignore falha ---
    $staleRoot = Join-Path $fixture "padrao-obsoleto"
    New-Fixture -Root $staleRoot -Ignore ("docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`nbuild/`nnao-existe-em-lugar-nenhum/**`n")
    $stale = Invoke-Budget -RepositoryRoot $staleRoot -Json
    if ($stale.ExitCode -ne 2) { throw "padrão obsoleto no .ignore não foi bloqueado" }
    if ((($stale.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'nao-existe-em-lugar-nenhum') { throw "diagnóstico não nomeou o padrão obsoleto" }

    # Árvore mínima carrega .ignore mínimo e válido: cada padrão precisa estar
    # vivo no universo daquele checkout (R4 só é verde com padrão vivo; sem
    # bypass para padrões de outro contexto — esses pertencem ao repo cheio).
    $partialRoot = Join-Path $fixture "arvore-minima"
    $null = New-Item -ItemType Directory -Force -Path $partialRoot
    Write-File -Path (Join-Path $partialRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $partialRoot ".ignore") -Text ("scripts/**/*.ps1`nbuild/`n")
    Write-File -Path (Join-Path $partialRoot "scripts/x.ps1") -Text "# x`n"
    & git -C $partialRoot init -q *> $null
    & git -C $partialRoot add --all *> $null
    $partial = Invoke-Budget -RepositoryRoot $partialRoot -Json
    if ($partial.ExitCode -ne 0) { throw "árvore mínima com .ignore mínimo válido deveria passar: $((($partial.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # Negação do .gitignore NÃO vence o .ignore na busca (precedência do
    # .ignore é maior no ripgrep). Fixture com negação EFETIVA no git
    # (re-inclui dirs + arquivo: `git status` mostra `A gerar.py` e o
    # check-ignore puro diz não-ignorado), mas `rg --files` omite o arquivo
    # (evidência: 82-rg-precedencia3.log; 80/81 para a forma fraca, onde a
    # negação é ineficaz até no próprio git pela regra do diretório-pai
    # excluído). O gate avalia o .ignore puro (scratch sem .gitignore),
    # igual à busca: passa. (Com a semântica antiga do excludesFile avulso
    # no repo, este caso falhava: falso positivo contra a busca.)
    $negRoot = Join-Path $fixture "negacao-gitignore"
    New-Fixture -Root $negRoot -Ignore "docs/**/*.py`ndocs/**/*.ps1`ndocs/**/AGENTS.md`napp/src/main/cpp/whisper.cpp`n"
    Write-File -Path (Join-Path $negRoot ".gitignore") -Text "docs/**`n!docs/especialista/`n!docs/especialista/rodada1/`n!docs/especialista/rodada1/gerar.py`n"
    & git -C $negRoot add --all *> $null
    $neg = Invoke-Budget -RepositoryRoot $negRoot -Json
    if ($neg.ExitCode -ne 0) { throw "negação do .gitignore não reabre o que o .ignore cobre: $((($neg.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # TDD basename sem barra em subdir (pré-filtro top==head = falso obsoleto).
    # `gerar.py` casa basename em qualquer profundidade (git: sem "/" não ancora).
    # O gate deve reconhecer como vivo quando o único match está em subdir.
    $baseRoot = Join-Path $fixture "basename-subdir"
    $null = New-Item -ItemType Directory -Force -Path $baseRoot
    Write-File -Path (Join-Path $baseRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $baseRoot ".ignore") -Text "gerar.py`nbuild/`n"
    Write-File -Path (Join-Path $baseRoot "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    Write-File -Path (Join-Path $baseRoot "build/foo.txt") -Text "x`n"
    & git -C $baseRoot init -q *> $null
    & git -C $baseRoot add --all *> $null
    $base = Invoke-Budget -RepositoryRoot $baseRoot -Json
    if ($base.ExitCode -ne 0) { throw "basename sem barra em subdir foi acusado de obsoleto por engano: $((($base.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # TDD basename com "/" só trailing (ex.: `evidencias/`) também casa em qualquer
    # profundidade (trailing não ancora). Só o 1º componente fixo E ancorado pode pré-filtrar.
    $trailRoot = Join-Path $fixture "basename-trailing"
    $null = New-Item -ItemType Directory -Force -Path $trailRoot
    Write-File -Path (Join-Path $trailRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $trailRoot ".ignore") -Text "evidencias/`n"
    Write-File -Path (Join-Path $trailRoot "docs/especialista/rodada1/evidencias/foo.txt") -Text "x`n"
    & git -C $trailRoot init -q *> $null
    & git -C $trailRoot add --all *> $null
    $trail = Invoke-Budget -RepositoryRoot $trailRoot -Json
    if ($trail.ExitCode -ne 0) { throw "basename com trailing slash em subdir foi acusado de obsoleto: $((($trail.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # TDD glob parcial no topo e escape: não podem pré-filtrar por top.
    # `buil*/` (head com *) casa em qualquer profundidade; `\#hash/` (escape de #)
    # também. O gate só pré-filtra com 1º componente fixo, ancorado, sem negação/escape.
    $globRoot = Join-Path $fixture "glob-escape-top"
    $null = New-Item -ItemType Directory -Force -Path $globRoot
    Write-File -Path (Join-Path $globRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $globRoot ".ignore") -Text "buil*/`n\#hash/`n"
    Write-File -Path (Join-Path $globRoot "docs/out/build-1/foo.txt") -Text "x`n"
    Write-File -Path (Join-Path $globRoot "docs/especialista/rodada1/#hash/foo.txt") -Text "x`n"
    & git -C $globRoot init -q *> $null
    & git -C $globRoot add --all *> $null
    $glob = Invoke-Budget -RepositoryRoot $globRoot -Json
    if ($glob.ExitCode -ne 0) { throw "glob parcial/escape no topo foi acusado de obsoleto por engano: $((($glob.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }

    # TDD guia efetivamente visível (reabertura por .ignore filho).
    # Busca efetiva rg em lote, só com candidatos guia. Exit 1 = vazio válido,
    # >=2 = erro. Diagnóstico cita o caminho do guia.
    # Controles que devem PASSAR: sem filho; filho `!outro.txt`;
    # filho `!AGENTS.md`+`AGENTS.md` (re-ignora). Só `!AGENTS.md` sozinho FAILHA.
    $ctlRoot = Join-Path $fixture "guia-controle-oculto"
    $null = New-Item -ItemType Directory -Force -Path $ctlRoot
    Write-File -Path (Join-Path $ctlRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $ctlRoot ".ignore") -Text "docs/**/*.py`ndocs/**/AGENTS.md`nbuild/`n"
    Write-File -Path (Join-Path $ctlRoot "docs/especialista/rodada1/AGENTS.md") -Text "# aninhado`n"
    Write-File -Path (Join-Path $ctlRoot "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    & git -C $ctlRoot init -q *> $null
    & git -C $ctlRoot add --all *> $null
    $ctl = Invoke-Budget -RepositoryRoot $ctlRoot -Json
    if ($ctl.ExitCode -ne 0) { throw "controle de guia oculto sem filho deveria passar: $((($ctl.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    $outroRoot = Join-Path $fixture "guia-filho-outro"
    $null = New-Item -ItemType Directory -Force -Path $outroRoot
    Write-File -Path (Join-Path $outroRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $outroRoot ".ignore") -Text "docs/**/*.py`ndocs/**/AGENTS.md`nbuild/`n"
    Write-File -Path (Join-Path $outroRoot "docs/especialista/rodada1/AGENTS.md") -Text "# aninhado`n"
    Write-File -Path (Join-Path $outroRoot "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    Write-File -Path (Join-Path $outroRoot "docs/especialista/rodada1/.ignore") -Text "!outro.txt`n"
    & git -C $outroRoot init -q *> $null
    & git -C $outroRoot add --all *> $null
    $outro = Invoke-Budget -RepositoryRoot $outroRoot -Json
    if ($outro.ExitCode -ne 0) { throw "filho !outro.txt não reabre guia e deveria passar: $((($outro.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    $reignoreRoot = Join-Path $fixture "guia-filho-reignora"
    $null = New-Item -ItemType Directory -Force -Path $reignoreRoot
    Write-File -Path (Join-Path $reignoreRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $reignoreRoot ".ignore") -Text "docs/**/*.py`ndocs/**/AGENTS.md`nbuild/`n"
    Write-File -Path (Join-Path $reignoreRoot "docs/especialista/rodada1/AGENTS.md") -Text "# aninhado`n"
    Write-File -Path (Join-Path $reignoreRoot "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    Write-File -Path (Join-Path $reignoreRoot "docs/especialista/rodada1/.ignore") -Text "!AGENTS.md`nAGENTS.md`n"
    & git -C $reignoreRoot init -q *> $null
    & git -C $reignoreRoot add --all *> $null
    $reignore = Invoke-Budget -RepositoryRoot $reignoreRoot -Json
    if ($reignore.ExitCode -ne 0) { throw "filho '!AGENTS.md'+'AGENTS.md' re-ignora e deveria passar: $((($reignore.Output | ConvertFrom-Json).diagnostics) -join ' | ')" }
    $reopenRoot = Join-Path $fixture "guia-reaberto-filho"
    $null = New-Item -ItemType Directory -Force -Path $reopenRoot
    Write-File -Path (Join-Path $reopenRoot "AGENTS.md") -Text "# AGENTS`n"
    Write-File -Path (Join-Path $reopenRoot ".ignore") -Text "docs/**/*.py`ndocs/**/AGENTS.md`nbuild/`n"
    Write-File -Path (Join-Path $reopenRoot "docs/especialista/rodada1/AGENTS.md") -Text "# aninhado`n"
    Write-File -Path (Join-Path $reopenRoot "docs/especialista/rodada1/gerar.py") -Text "print(1)`n"
    Write-File -Path (Join-Path $reopenRoot "docs/especialista/rodada1/.ignore") -Text "!AGENTS.md`n"
    & git -C $reopenRoot init -q *> $null
    & git -C $reopenRoot add --all *> $null
    $reopen = Invoke-Budget -RepositoryRoot $reopenRoot -Json
    if ($reopen.ExitCode -ne 2) { throw "guia reaberto por .ignore filho deveria falhar (falso verde)" }
    if ((($reopen.Output | ConvertFrom-Json).diagnostics -join " ") -notmatch 'rodada1/AGENTS\.md') { throw "diagnóstico não citou o caminho do guia" }

    # Configuração pessoal do rg não pode mascarar um guia que o projeto reabriu.
    $oldConfig = [Environment]::GetEnvironmentVariable('RIPGREP_CONFIG_PATH')
    try {
        $cfg = Join-Path $fixture 'rg-pessoal.conf'
        Write-File -Path $cfg -Text "--glob=!**/AGENTS.md`n"
        $env:RIPGREP_CONFIG_PATH = $cfg
        $configured = Invoke-Budget -RepositoryRoot $reopenRoot -Json
        if ($configured.ExitCode -ne 2 -or (($configured.Output | ConvertFrom-Json).diagnostics -join ' ') -notmatch 'rodada1/AGENTS\.md') {
            throw 'configuração pessoal do rg mascarou o guia reaberto'
        }
    } finally {
        [Environment]::SetEnvironmentVariable('RIPGREP_CONFIG_PATH', $oldConfig)
    }

    # check nunca escreve
    $before = (Get-FileHash -LiteralPath (Join-Path $gapsRoot ".ignore") -Algorithm SHA256).Hash
    $null = Invoke-Budget -RepositoryRoot $gapsRoot -Json
    if ($before -ne (Get-FileHash -LiteralPath (Join-Path $gapsRoot ".ignore") -Algorithm SHA256).Hash) { throw "check escreveu no .ignore (deve ser somente leitura)" }
} finally {
    Remove-Item -LiteralPath $fixture -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $Quiet) { Write-Output "OK: orçamento de AGENTS, presença/cobertura do .ignore e padrão obsoleto" }
exit 0
