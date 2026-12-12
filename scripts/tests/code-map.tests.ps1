# Contrato do roteador de código: tabela "Rotas por tarefa" no MODULE-MAP.md e
# bloco canônico espelhado no AGENTS.md. Check nunca escreve; -Sync só troca o
# miolo de um par ÚNICO de marcadores e preserva prefixo/sufixo byte a byte
# (BOM e EOL mistos). Toda mutação roda em fixture temporária.
param([switch]$Quiet)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$checker = Join-Path $root "scripts\check-code-map.ps1"
$scriptHost = (Get-Command pwsh.exe -ErrorAction SilentlyContinue).Source
if (-not $scriptHost) { $scriptHost = (Get-Command powershell.exe -ErrorAction Stop).Source }
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Invoke-CodeMap {
    param([string]$RepositoryRoot, [switch]$Json, [switch]$Sync)
    $arguments = @("-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $checker, "-RepositoryRoot", $RepositoryRoot)
    if ($Json) { $arguments += @("-Json") } else { $arguments += @("-Quiet") }
    if ($Sync) { $arguments += @("-Sync") }
    $output = (& $scriptHost @arguments 2>&1 | Out-String).Trim()
    [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

function Get-BlockInnerForTest {
    param([string]$Block)
    $lines = @($Block -split "`r?`n")
    return (($lines[1..($lines.Count - 2)]) -join "`n")
}

function Read-Bytes {
    param([string]$Path)
    return [Convert]::ToBase64String([IO.File]::ReadAllBytes($Path))
}

function Write-Raw {
    param([string]$Path, [string]$Text, [switch]$Bom)
    $prefix = if ($Bom) { [byte[]](0xEF, 0xBB, 0xBF) } else { [byte[]]@() }
    [IO.File]::WriteAllBytes($Path, ($prefix + $utf8.GetBytes($Text)))
}

$blockLines = @(
    '<!-- code-map:begin -->'
    '**Mapa de código (roteador curado).** Tabela: [Rotas por tarefa](MODULE-MAP.md#rotas-por-tarefa); leia só o começo dela.'
    ''
    '- Ache a rota pelo pedido; abra só o arquivo e a prova da linha.'
    '- Sem rota? grep pelo heading ou termo.'
    '- Manutenção: `pwsh -File scripts/check-code-map.ps1 -Sync`.'
    '<!-- code-map:end -->'
)
$blockText = ($blockLines -join "`r`n")

$routeHeader = @(
    '| id | pedido (sinônimos) | primeiro arquivo | prova/teste ou guia |'
    '|---|---|---|---|'
)
$validRoute = '| async-flow | transcrição assíncrona, polling | [Alpha.kt](app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt) | [AlphaTest.kt](app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt) |'

function New-Fixture {
    param(
        [string]$Root,
        [string[]]$Routes = @(),
        [string]$Block = $blockText,
        [string]$AgentsBlock = "",
        [string]$AgentsSuffix = "## Regras alheias`r`n`r`nnao remover`r`n",
        [switch]$Bom,
        [switch]$NoAgents,
        [switch]$NoMap
    )
    New-Item -ItemType Directory -Force -Path (Join-Path $Root "app/src/main/java/br/gov/sp/pcsp/launcher") | Out-Null
    New-Item -ItemType Directory -Force -Path (Join-Path $Root "app/src/test/java/br/gov/sp/pcsp/launcher") | Out-Null
    Set-Content -LiteralPath (Join-Path $Root "app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt") -Value "/** Alpha. */", "class Alpha" -Encoding utf8
    Set-Content -LiteralPath (Join-Path $Root "app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt") -Value "/** AlphaTest. */", "class AlphaTest" -Encoding utf8
    if (-not $NoMap) {
        $routeLines = if ($Routes.Count -gt 0) { $Routes } else { $routeHeader + $validRoute }
        $mapLines = @("# MODULE-MAP.md — fixture", "", "## Rotas por tarefa", "") + $routeLines + @("", "## Manutenção do roteador", "") + @($Block -split "`r`n") + @("")
        Write-Raw -Path (Join-Path $Root "MODULE-MAP.md") -Text ($mapLines -join "`r`n") -Bom:$Bom
    }
    if (-not $NoAgents) {
        $mirror = if ($AgentsBlock) { $AgentsBlock } else { $Block }
        $agents = "# AGENTS fixture`r`n`r`n" + $mirror + "`r`n`r`n" + $AgentsSuffix
        Write-Raw -Path (Join-Path $Root "AGENTS.md") -Text $agents -Bom:$Bom
    }
}

$fixture = Join-Path ([IO.Path]::GetTempPath()) ("sig-codemap-test-" + [Guid]::NewGuid().ToString("N"))
try {
    # --- invariante vazia: fixture sem fontes e sem mapa (protege hook) ---
    $vacuous = Join-Path $fixture "vazio"
    New-Item -ItemType Directory -Force -Path $vacuous | Out-Null
    & git -C $vacuous init -q *> $null
    $vacuousRun = Invoke-CodeMap -RepositoryRoot $vacuous -Json
    if ($vacuousRun.ExitCode -ne 0) { throw "fixture sem fontes e sem mapa deveria passar: $($vacuousRun.Output)" }

    # --- mapa ausente em repositório COM fontes de produção => falha ---
    $noMapRoot = Join-Path $fixture "mapa-ausente"
    New-Fixture -Root $noMapRoot -NoMap -NoAgents
    & git -C $noMapRoot init -q *> $null
    $noMap = Invoke-CodeMap -RepositoryRoot $noMapRoot -Json
    if ($noMap.ExitCode -ne 2) { throw "MODULE-MAP ausente com fontes de produção não foi bloqueado" }

    # --- caso base: passa em silêncio e reporta rotas ---
    $okRoot = Join-Path $fixture "ok"
    New-Fixture -Root $okRoot
    $silent = Invoke-CodeMap -RepositoryRoot $okRoot
    if ($silent.ExitCode -ne 0 -or $silent.Output) { throw "caso base deveria passar em silêncio: $($silent.Output)" }
    $okResult = (Invoke-CodeMap -RepositoryRoot $okRoot -Json).Output | ConvertFrom-Json
    if ($okResult.status -ne "pass" -or $okResult.routeCount -ne 1 -or $okResult.routeIds[0] -ne "async-flow" -or $okResult.agentMirror -ne "ok") { throw "envelope do caso base inválido" }

    # --- check em drift NÃO escreve ---
    $driftRoot = Join-Path $fixture "drift"
    New-Fixture -Root $driftRoot -AgentsBlock "<!-- code-map:begin -->`r`nbloco velho`r`n<!-- code-map:end -->" -Bom
    $agentsPath = Join-Path $driftRoot "AGENTS.md"
    $before = Read-Bytes $agentsPath
    $drift = Invoke-CodeMap -RepositoryRoot $driftRoot -Json
    if ($drift.ExitCode -ne 2) { throw "espelho divergente não foi bloqueado" }
    if ($before -ne (Read-Bytes $agentsPath)) { throw "check escreveu no AGENTS (deve ser somente leitura)" }
    if ((($drift.Output | ConvertFrom-Json).agentMirror) -ne "drift") { throw "diagnóstico de drift ausente" }

    # --- -Sync preserva BOM, CRLF do documento e conteúdo vizinho; idempotente ---
    $sync = Invoke-CodeMap -RepositoryRoot $driftRoot -Json -Sync
    if ($sync.ExitCode -ne 0) { throw "-Sync deveria reparar o drift: $($sync.Output)" }
    $bytes = [IO.File]::ReadAllBytes($agentsPath)
    if (-not ($bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)) { throw "-Sync perdeu o BOM do AGENTS.md" }
    $syncedText = $utf8.GetString($bytes, 3, $bytes.Length - 3)
    if (-not $syncedText.StartsWith("# AGENTS fixture`r`n`r`n")) { throw "-Sync alterou o prefixo do AGENTS.md" }
    if (-not $syncedText.EndsWith("## Regras alheias`r`n`r`nnao remover`r`n")) { throw "-Sync alterou o sufixo do AGENTS.md" }
    if (-not $syncedText.Contains("Manutenção: ``pwsh -File scripts/check-code-map.ps1 -Sync``.")) { throw "bloco não foi espelhado no AGENTS.md" }
    if ($syncedText.Contains("bloco velho")) { throw "-Sync manteve o bloco antigo" }
    $hash = (Get-FileHash -LiteralPath $agentsPath -Algorithm SHA256).Hash
    $again = (Invoke-CodeMap -RepositoryRoot $driftRoot -Json -Sync).Output | ConvertFrom-Json
    if ($again.synced) { throw "-Sync não foi idempotente" }
    if ((Get-FileHash -LiteralPath $agentsPath -Algorithm SHA256).Hash -ne $hash) { throw "-Sync reescreveu arquivo sem necessidade" }
    if ((Invoke-CodeMap -RepositoryRoot $driftRoot -Json).ExitCode -ne 0) { throw "após -Sync o check deveria passar" }

    # --- REGRESSÃO: mapa e AGENTS com convenções de EOL OPOSTAS precisam convergir ---
    # (parecer independente r1: check comparava bytes crus e -Sync gravava o EOL do
    # AGENTS, então o 2º sync regravava e o check ficava em drift para sempre)
    foreach ($direction in @(
        @{ Name = "mapa-lf-agents-crlf"; MapEol = "`n"; AgentsEol = "`r`n" },
        @{ Name = "mapa-crlf-agents-lf"; MapEol = "`r`n"; AgentsEol = "`n" }
    )) {
        $eolRoot = Join-Path $fixture $direction.Name
        $inner = Get-BlockInnerForTest -Block $blockText
        $mapVariant = (@('<!-- code-map:begin -->') + ($inner -split "`r?`n") + @('<!-- code-map:end -->')) -join $direction.MapEol
        $agentsVariant = $mapVariant -replace "`r`n", "`n"
        if ($direction.AgentsEol -eq "`r`n") { $agentsVariant = $agentsVariant -replace "`n", "`r`n" }
        New-Fixture -Root $eolRoot -Block $mapVariant -AgentsBlock $agentsVariant
        $cp = Invoke-CodeMap -RepositoryRoot $eolRoot -Json
        if ($cp.ExitCode -ne 0) { throw ("EOL oposto deveria passar já no check ({0}): {1}" -f $direction.Name, $cp.Output) }
        $cpResult = $cp.Output | ConvertFrom-Json
        if ($cpResult.agentMirror -ne "ok") { throw ("check não reconheceu espelho equivalente em EOL oposto ({0})" -f $direction.Name) }
        $syncRoot = Join-Path $fixture ($direction.Name + "-sync")
        New-Fixture -Root $syncRoot -Block $mapVariant -AgentsBlock (($mapVariant -replace "`r`n", "`n") -replace "`n", "`r`n")
        $first = (Invoke-CodeMap -RepositoryRoot $syncRoot -Json -Sync).Output | ConvertFrom-Json
        $hash1 = (Get-FileHash -LiteralPath (Join-Path $syncRoot "AGENTS.md") -Algorithm SHA256).Hash
        $second = (Invoke-CodeMap -RepositoryRoot $syncRoot -Json -Sync).Output | ConvertFrom-Json
        $hash2 = (Get-FileHash -LiteralPath (Join-Path $syncRoot "AGENTS.md") -Algorithm SHA256).Hash
        if ($second.synced) { throw ("2º -Sync regravou bytes iguais em EOL oposto ({0})" -f $direction.Name) }
        if ($hash1 -ne $hash2) { throw ("2º -Sync alterou o arquivo em EOL oposto ({0})" -f $direction.Name) }
        if ((Invoke-CodeMap -RepositoryRoot $syncRoot -Json).ExitCode -ne 0) { throw ("após -Sync o check diverge em EOL oposto ({0})" -f $direction.Name) }
        if (-not $first.synced -and $first.agentMirror -ne "ok") { throw ("1º -Sync não relatou convergência em EOL oposto ({0})" -f $direction.Name) }
    }

    # --- EOL misto: o bloco assume o EOL do próprio bloco, vizinho fica intacto ---
    $mixedRoot = Join-Path $fixture "eol-misto"
    New-Fixture -Root $mixedRoot -AgentsBlock "<!-- code-map:begin -->`nbloco velho`n<!-- code-map:end -->" -AgentsSuffix "## Regras alheias`r`n`r`nnao remover`r`n"
    if ((Invoke-CodeMap -RepositoryRoot $mixedRoot -Sync -Json).ExitCode -ne 0) { throw "sync em EOL misto falhou" }
    $mixedText = $utf8.GetString([IO.File]::ReadAllBytes((Join-Path $mixedRoot "AGENTS.md")), 0, (Get-Item (Join-Path $mixedRoot "AGENTS.md")).Length)
    if (-not $mixedText.EndsWith("## Regras alheias`r`n`r`nnao remover`r`n")) { throw "sync em EOL misto alterou o sufixo" }
    if ((Invoke-CodeMap -RepositoryRoot $mixedRoot -Quiet).ExitCode -ne 0) { throw "check após sync em EOL misto falhou" }

    # --- marcador no MEIO da linha: fail-closed, Sync não escreve ---
    $inlineRoot = Join-Path $fixture "marcador-inline"
    New-Fixture -Root $inlineRoot -Block ("texto antes <!-- code-map:begin -->`r`n" + (($blockLines[1..($blockLines.Count - 2)]) -join "`r`n") + "`r`n<!-- code-map:end -->")
    $inlineBefore = Read-Bytes (Join-Path $inlineRoot "AGENTS.md")
    $inline = Invoke-CodeMap -RepositoryRoot $inlineRoot -Json -Sync
    if ($inline.ExitCode -ne 2) { throw "marcador no meio da linha não foi bloqueado" }
    if ($inlineBefore -ne (Read-Bytes (Join-Path $inlineRoot "AGENTS.md"))) { throw "-Sync escreveu com marcador inválido" }

    # --- marcadores duplicados: fail-closed e sem escrita ---
    $dupRoot = Join-Path $fixture "duplicado"
    New-Fixture -Root $dupRoot -AgentsBlock ($blockText + "`r`n`r`n" + $blockText)
    $dupBefore = Read-Bytes (Join-Path $dupRoot "AGENTS.md")
    $dup = Invoke-CodeMap -RepositoryRoot $dupRoot -Json -Sync
    if ($dup.ExitCode -ne 2) { throw "marcadores duplicados não foram bloqueados" }
    if ($dupBefore -ne (Read-Bytes (Join-Path $dupRoot "AGENTS.md"))) { throw "-Sync escreveu com marcadores duplicados" }

    # --- mapa inválido: Sync recusa e não toca AGENTS nem cria arquivo ---
    $badMapRoot = Join-Path $fixture "mapa-invalido-sync"
    New-Fixture -Root $badMapRoot -Routes @($routeHeader + '| rota-x | pedido | [Alpha.kt](app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt) |') -AgentsBlock "<!-- code-map:begin -->`r`nvelho`r`n<!-- code-map:end -->"
    $badBefore = Read-Bytes (Join-Path $badMapRoot "AGENTS.md")
    $badSync = Invoke-CodeMap -RepositoryRoot $badMapRoot -Json -Sync
    if ($badSync.ExitCode -ne 2) { throw "sync com rota inválida deveria falhar" }
    if ($badBefore -ne (Read-Bytes (Join-Path $badMapRoot "AGENTS.md"))) { throw "sync com mapa inválido escreveu no AGENTS" }

    $missingAgentsRoot = Join-Path $fixture "sem-agents"
    New-Fixture -Root $missingAgentsRoot -NoAgents
    $missingSync = Invoke-CodeMap -RepositoryRoot $missingAgentsRoot -Json -Sync
    if ($missingSync.ExitCode -ne 2) { throw "sync sem AGENTS.md deveria falhar" }
    if (Test-Path -LiteralPath (Join-Path $missingAgentsRoot "AGENTS.md")) { throw "-Sync criou AGENTS.md (proibido)" }

    # --- bloco ausente, rota com coluna a menos e id inválido ---
    $noBlockRoot = Join-Path $fixture "sem-bloco"
    New-Fixture -Root $noBlockRoot -Block "linha sem marcador"
    if ((Invoke-CodeMap -RepositoryRoot $noBlockRoot -Json).ExitCode -ne 2) { throw "bloco canônico ausente não foi bloqueado" }

    $shortRoot = Join-Path $fixture "coluna-curta"
    New-Fixture -Root $shortRoot -Routes @($routeHeader + '| rota-curta | pedido | [Alpha.kt](app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt) |')
    $short = Invoke-CodeMap -RepositoryRoot $shortRoot -Json
    if ($short.ExitCode -ne 2) { throw "rota com coluna a menos não foi bloqueada" }
    $shortResult = $short.Output | ConvertFrom-Json
    if (@($shortResult.routeIds) -notcontains "rota-curta") { throw "envelope de falha não listou as rotas parseadas" }

    # PowerShell -match e case-insensitive: id MAIUSCULO precisa ser bloqueado de verdade.
    $upperRoot = Join-Path $fixture "id-maiusculo"
    New-Fixture -Root $upperRoot -Routes @($routeHeader + '| Rota-Upper | pedido | [Alpha.kt](app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt) | [AlphaTest.kt](app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt) |')
    if ((Invoke-CodeMap -RepositoryRoot $upperRoot -Json).ExitCode -ne 2) { throw "id com maiusculas não foi bloqueado" }

    # Cabecalho com 'ID' maiusculo tambem não e o cabecalho canônico.
    $upperHeaderRoot = Join-Path $fixture "cabecalho-maiusculo"
    $upperHeader = @('| ID | pedido (sinônimos) | primeiro arquivo | prova/teste ou guia |', '|---|---|---|---|', $validRoute)
    New-Fixture -Root $upperHeaderRoot -Routes $upperHeader
    if ((Invoke-CodeMap -RepositoryRoot $upperHeaderRoot -Json).ExitCode -ne 2) { throw "cabecalho com ID maiusculo não foi bloqueado" }

    $badIdRoot = Join-Path $fixture "id-invalido"
    New-Fixture -Root $badIdRoot -Routes @($routeHeader + '| `Async_Flow` | pedido | [Alpha.kt](app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt) | [AlphaTest.kt](app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt) |')
    if ((Invoke-CodeMap -RepositoryRoot $badIdRoot -Json).ExitCode -ne 2) { throw "id fora do kebab-case não foi bloqueado" }

    # --- destinos proibidos: absoluto, traversal (inclusive backslash e %), âncora ---
    $badTargets = @(
        @{ Name = "absoluto"; Link = "D:/Projetos/SIG/app/src/main/java/br/gov/sp/pcsp/launcher/Alpha.kt" },
        @{ Name = "traversal"; Link = "docs/../AGENTS.md" },
        @{ Name = "backslash"; Link = "docs\AGENTS.md" },
        @{ Name = "percent"; Link = "%2e%2e/AGENTS.md" },
        @{ Name = "inexistente"; Link = "docs/nao-existe.md" },
        @{ Name = "ancora"; Link = "MODULE-MAP.md#secao-inexistente" },
        # âncora em alvo NAO-Markdown nao e suportada: rejeitar, nunca ignorar
        @{ Name = "ancora-em-kt"; Link = "app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt#nao-existe" }
    )
    foreach ($case in $badTargets) {
        $targetRoot = Join-Path $fixture ("alvo-" + $case.Name)
        $routeLine = ('| rota-x | pedido | [Alpha.kt](' + $case.Link + ') | [AlphaTest.kt](app/src/test/java/br/gov/sp/pcsp/launcher/AlphaTest.kt) |')
        New-Fixture -Root $targetRoot -Routes @($routeHeader + $routeLine)
        $targetRun = Invoke-CodeMap -RepositoryRoot $targetRoot -Json
        if ($targetRun.ExitCode -ne 2) { throw ("destino proibido não foi bloqueado: {0}" -f $case.Name) }
    }

    # --- curadoria do bloco: link canônico ausente e teto de tamanho ---
    $noPointerRoot = Join-Path $fixture "sem-ponteiro"
    $noPointerBlock = @('<!-- code-map:begin -->', 'bloco sem link para o mapa', '<!-- code-map:end -->') -join "`r`n"
    New-Fixture -Root $noPointerRoot -Block $noPointerBlock
    if ((Invoke-CodeMap -RepositoryRoot $noPointerRoot -Json).ExitCode -ne 2) { throw "bloco sem ponteiro para #rotas-por-tarefa não foi bloqueado" }

    $longRoot = Join-Path $fixture "bloco-longo"
    $longInner = ('x' * 901)
    $longBlock = @('<!-- code-map:begin -->', $longInner, '<!-- code-map:end -->') -join "`r`n"
    New-Fixture -Root $longRoot -Block $longBlock
    if ((Invoke-CodeMap -RepositoryRoot $longRoot -Json).ExitCode -ne 2) { throw "conteúdo entre marcadores acima de 900 não foi bloqueado" }

    # Fronteira: 900 caracteres entre marcadores passa a curadoria de tamanho (mas falha por falta dos links exigidos).
    $edgeRoot = Join-Path $fixture "bloco-limite"
    $edgeInner = ('y' * 900)
    $edgeBlock = @('<!-- code-map:begin -->', $edgeInner, '<!-- code-map:end -->') -join "`r`n"
    New-Fixture -Root $edgeRoot -Block $edgeBlock
    $edge = Invoke-CodeMap -RepositoryRoot $edgeRoot -Json
    $edgeResult = $edge.Output | ConvertFrom-Json
    if (@($edgeResult.diagnostics | Where-Object { $_ -match 'teto' }).Count -ne 0) { throw "teto de 900 reprovou o caso de fronteira" }
} finally {
    Remove-Item -LiteralPath $fixture -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $Quiet) { Write-Output "OK: roteador de código fail-closed e sync explícito só do bloco" }
exit 0
